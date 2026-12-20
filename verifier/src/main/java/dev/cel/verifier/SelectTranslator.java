// Copyright 2026 Google LLC
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//      https://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package dev.cel.verifier;

import static com.google.common.collect.ImmutableList.toImmutableList;

import com.google.common.collect.ImmutableList;
import com.microsoft.z3.ArrayExpr;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import com.microsoft.z3.Sort;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.ast.CelExpr.ExprKind;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypes;
import dev.cel.common.types.MapType;
import dev.cel.common.types.OptionalType;
import dev.cel.common.types.SimpleType;
import dev.cel.common.types.StructType;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;

/** Translates CEL field selection, presence tests and optional field selection to Z3. */
@SuppressWarnings("unchecked") // Z3 Java API uses raw types.
final class SelectTranslator {
  private final CelZ3TranslationContext context;
  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final CelZ3TypeConstraintGenerator typeConstraintGenerator;
  private final BiFunction<CelExpr, CelAbstractSyntaxTree, TranslatedValue> exprTranslator;
  private final DefaultValues defaultValues;
  private final ProtoStructModel protoStructModel;

  static final class FieldAccess {
    final BoolExpr presence;
    final Expr<?> value;

    FieldAccess(BoolExpr presence, Expr<?> value) {
      this.presence = presence;
      this.value = value;
    }
  }

  private static final class DynamicMessageRead {
    private final Expr<?> value;
    private final BoolExpr isUndeclared;
    private final BoolExpr approximation;

    private DynamicMessageRead(Expr<?> value, BoolExpr isUndeclared, BoolExpr approximation) {
      this.value = value;
      this.isUndeclared = isUndeclared;
      this.approximation = approximation;
    }
  }

  private FieldAccess getContainerAccess(
      boolean isMap, Expr<?> operand, String field, BoolExpr typeGuard, boolean constrainValue) {
    Expr<?> ref = isMap ? typeSystem.getMapRef(operand) : typeSystem.getMessageRef(operand);
    Expr<?> key = isMap ? typeSystem.mkString(field) : ctx.mkString(field);
    BoolExpr presence =
        (BoolExpr)
            ctx.mkSelect(
                (ArrayExpr)
                    (isMap ? typeSystem.getMapPresence(ref) : typeSystem.getMsgPresence(ref)),
                key);
    Expr<?> value =
        ctx.mkSelect(
            (ArrayExpr) (isMap ? typeSystem.getMapValues(ref) : typeSystem.getMsgValues(ref)), key);
    if (constrainValue) {
      context.constrainValidValue(CelZ3Exprs.mkAndFlattened(ctx, typeGuard, presence), value);
    } else {
      // Type constraints cover valid typed selects; testOnly discards value.
      context.addConstraint(
          ctx.mkImplies(
              CelZ3Exprs.mkAndFlattened(ctx, typeGuard, presence),
              ctx.mkNot(typeSystem.isErrorOrUnknown(value))));
    }
    return new FieldAccess(presence, value);
  }

  /**
   * Translates {@code e.f}, {@code has(e.f)} or {@code e.?f} (an optional of {@code e.f} if {@code
   * has(e.f)}, else empty).
   */
  TranslatedValue translateSelect(CelExpr celExpr, CelAbstractSyntaxTree ast) {
    boolean isOptional = celExpr.getKind() == ExprKind.Kind.CALL;
    CelExpr operandExpr = isOptional ? celExpr.call().args().get(0) : celExpr.select().operand();
    String field =
        isOptional
            ? celExpr.call().args().get(1).constant().stringValue()
            : celExpr.select().field();
    boolean testOnly = !isOptional && celExpr.select().testOnly();
    long exprId = celExpr.id();
    TranslatedValue operandTv = translateExpr(operandExpr, ast);
    BoolExpr operandVerified = CelZ3Exprs.mkNotFlattened(ctx, operandTv.mayHaveUnverifiedEntry());
    Expr<?> operand = operandTv.z3Expr();
    CelType operandType = extractAstTypeOrDefault(ast, operandExpr.id());
    // Performance only: an operand of a known type other than optional isn't one.
    boolean mayBeOptional =
        operandType instanceof OptionalType
            || !CelZ3OperatorTranslator.isStaticallyKnown(operandType);
    BoolExpr isOptionalOperand = ctx.mkFalse();
    BoolExpr hasValue = ctx.mkFalse();
    BoolExpr shouldEvaluate = ctx.mkTrue();
    if (mayBeOptional) {
      Expr<?> optRef = typeSystem.getOptionalRef(operand);
      isOptionalOperand = typeSystem.isOptional(operand);
      hasValue = typeSystem.optHasValue(optRef);
      shouldEvaluate = (BoolExpr) ctx.mkITE(isOptionalOperand, hasValue, ctx.mkTrue());
      operand = ctx.mkITE(isOptionalOperand, typeSystem.getOptionalValue(optRef), operand);
    }

    Expr<?> presenceResult;
    Expr<?> valueResult;
    BoolExpr approximation = ctx.mkFalse();
    BoolExpr presenceError = ctx.mkFalse();

    CelType selectedType = extractAstTypeOrDefault(ast, exprId);
    CelType payloadType = isOptional ? selectedType.parameters().get(0) : selectedType;
    if (operandType instanceof MapType) {
      FieldAccess mapAcc =
          getContainerAccess(
              /* isMap= */ true, operand, field, shouldEvaluate, /* constrainValue= */ true);
      presenceResult = mapAcc.presence;
      valueResult = ctx.mkITE(mapAcc.presence, mapAcc.value, typeSystem.mkError());
    } else if (operandType.kind() == CelKind.STRUCT) {
      FieldAccess msgAcc =
          getContainerAccess(
              /* isMap= */ false, operand, field, shouldEvaluate, /* constrainValue= */ false);
      presenceResult = msgAcc.presence;
      BoolExpr evaluatedPresentGuard =
          CelZ3Exprs.mkAndFlattened(ctx, shouldEvaluate, msgAcc.presence);
      boolean verified = operandTv.mayHaveUnverifiedEntry().isFalse();
      BoolExpr isMessage = verified ? ctx.mkTrue() : typeSystem.isMessage(operand);
      if (!testOnly && operandExpr.getKind() != ExprKind.Kind.STRUCT) {
        BoolExpr verifiedMsgPresentGuard =
            CelZ3Exprs.mkAndFlattened(
                ctx, typeSystem.isMessage(operand), msgAcc.presence, operandVerified);
        approximation =
            context
                .findStructType(operandType.name())
                .map(st ->
                    protoStructModel.constrainSelectedField(
                        st, field, msgAcc.value, verifiedMsgPresentGuard))
                .orElseGet(ctx::mkFalse);
      }
      if (verified) {
        valueResult =
            (testOnly || isOptional)
                ? msgAcc.value
                : ctx.mkITE(
                    msgAcc.presence,
                    msgAcc.value,
                    defaultValues.getDefaultValueForType(selectedType));
      } else {
        DynamicMessageRead msgRead =
            translateDynamicMessageRead(
                operand,
                msgAcc,
                field,
                testOnly,
                isOptional,
                /* constrainFieldTypes= */ false,
                shouldEvaluate,
                isMessage,
                operandVerified);
        presenceError = ctx.mkOr(ctx.mkNot(isMessage), msgRead.isUndeclared);
        approximation = CelZ3Exprs.mkOrFlattened(ctx, approximation, msgRead.approximation);
        valueResult = ctx.mkITE(isMessage, msgRead.value, typeSystem.mkError());
      }
      BoolExpr evaluatedMsgPresentGuard =
          CelZ3Exprs.mkAndFlattened(ctx, evaluatedPresentGuard, isMessage);
      context.constrainHoldsEmpty(
          CelZ3Exprs.mkAndFlattened(ctx, evaluatedMsgPresentGuard, operandVerified),
          msgAcc.value,
          payloadType);
      BoolExpr emptyGuard =
          isOptional
              ? evaluatedMsgPresentGuard
              : CelZ3Exprs.mkAndFlattened(ctx, shouldEvaluate, isMessage);
      approximation =
          CelZ3Exprs.mkOrFlattened(
              ctx,
              approximation,
              context.recordEmptyApproximation(emptyGuard, msgAcc.value, payloadType));
    } else {
      BoolExpr isMap = typeSystem.isMap(operand);
      BoolExpr isMessage = typeSystem.isMessage(operand);

      FieldAccess mapAcc =
          getContainerAccess(
              /* isMap= */ true,
              operand,
              field,
              ctx.mkAnd(shouldEvaluate, isMap),
              /* constrainValue= */ true);
      FieldAccess msgAcc =
          getContainerAccess(
              /* isMap= */ false,
              operand,
              field,
              ctx.mkAnd(shouldEvaluate, isMessage),
              /* constrainValue= */ true);

      presenceResult =
          CelZ3Exprs.SwitchBuilder.newBuilder(ctx)
              .addCase(isMessage, msgAcc.presence)
              .addCase(isMap, mapAcc.presence)
              .build(ctx.mkFalse());

      DynamicMessageRead msgRead =
          translateDynamicMessageRead(
              operand,
              msgAcc,
              field,
              testOnly,
              isOptional,
              /* constrainFieldTypes= */ true,
              shouldEvaluate,
              isMessage,
              operandVerified);
      approximation =
          CelZ3Exprs.mkOrFlattened(
              ctx,
              msgRead.approximation,
              context.recordEmptyApproximation(
                  CelZ3Exprs.mkAndFlattened(ctx, shouldEvaluate, isMessage, msgAcc.presence),
                  msgAcc.value,
                  payloadType));
      Expr<?> mapRead = ctx.mkITE(mapAcc.presence, mapAcc.value, typeSystem.mkError());
      // Testing an undeclared field, or a field of something other than a map or message, errors.
      presenceError = ctx.mkOr(msgRead.isUndeclared, ctx.mkNot(ctx.mkOr(isMap, isMessage)));

      valueResult =
          CelZ3Exprs.SwitchBuilder.newBuilder(ctx)
              .addCase(isMessage, msgRead.value)
              .addCase(isMap, mapRead)
              .build(typeSystem.mkError());
    }

    Expr<?> fieldAccess =
        testOnly
            ? typeSystem.withRuntimeError(typeSystem.wrapBool(presenceResult), presenceError)
            : valueResult;
    Expr<?> chained = fieldAccess;
    if (!testOnly && (isOptional || mayBeOptional)) {
      chained =
          ctx.mkITE(
              presenceError,
              typeSystem.mkError(),
              ctx.mkITE(
                  (BoolExpr) presenceResult,
                  context.mkOptionalOf(valueResult),
                  typeSystem.mkOptionalNone()));
      fieldAccess = isOptional ? chained : valueResult;
    }
    if (mayBeOptional) {
      Expr<?> empty = testOnly ? typeSystem.mkBool(false) : typeSystem.mkOptionalNone();
      fieldAccess = ctx.mkITE(isOptionalOperand, ctx.mkITE(hasValue, chained, empty), fieldAccess);
    }

    context.addConstraint(
        CelZ3Exprs.mkOrFlattened(
            ctx,
            operandTv.mayHaveUnverifiedEntry(),
            typeConstraintGenerator.createTypeConstraint(fieldAccess, exprId, ast)));

    TranslatedValue result =
        TranslatedValue.propagateStrict(
            ctx, typeSystem, fieldAccess, celExpr, ImmutableList.of(operandTv));
    // Map presence is only linked to the keys up to the unroll limit.
    return operandType.kind() == CelKind.STRUCT
        ? result.withApproximation(approximation)
        : result.withApproximation(
            CelZ3Exprs.mkOrFlattened(
                ctx, context.isTruncatedMap(operand, shouldEvaluate), approximation));
  }

  private DynamicMessageRead translateDynamicMessageRead(
      Expr<?> operand,
      FieldAccess msgAcc,
      String field,
      boolean testOnly,
      boolean isOptional,
      boolean constrainFieldTypes,
      BoolExpr shouldEvaluate,
      BoolExpr isMessage,
      BoolExpr operandVerified) {
    // Well-known types are never messages at runtime.
    Expr<?> typeName = typeSystem.getMsgTypeName(typeSystem.getMessageRef(operand));
    CelZ3Exprs.SwitchBuilder msgRead = CelZ3Exprs.SwitchBuilder.newBuilder(ctx);
    List<BoolExpr> isModeledType = new ArrayList<>();
    List<BoolExpr> isUndeclared = new ArrayList<>();
    List<BoolExpr> selectTaints = new ArrayList<>();
    ImmutableList<StructType> structTypes =
        context.typeProvider().types().stream()
            .filter(t -> t instanceof StructType && !CelTypes.isWellKnownType(t.name()))
            .map(StructType.class::cast)
            .sorted(Comparator.comparing(CelType::name))
            .collect(toImmutableList());
    for (StructType type : structTypes) {
      BoolExpr isType = ctx.mkEq(typeName, ctx.mkString(type.name()));
      isModeledType.add(isType);
      Optional<CelType> fieldType = CelZ3StructTranslator.findDeclaredFieldType(type, field);
      if (!fieldType.isPresent()) {
        isUndeclared.add(isType);
        msgRead.addCase(isType, typeSystem.mkError());
        continue;
      }
      if (testOnly) {
        continue;
      }
      if (constrainFieldTypes) {
        BoolExpr guard =
            CelZ3Exprs.mkAndFlattened(
                ctx, shouldEvaluate, isMessage, isType, msgAcc.presence, operandVerified);
        context.addConstraint(
            ctx.mkImplies(
                guard,
                typeConstraintGenerator.createTypeConstraintForType(
                    msgAcc.value, fieldType.get(), guard)));
        context.constrainHoldsEmpty(guard, msgAcc.value, fieldType.get());
        selectTaints.add(protoStructModel.constrainSelectedField(type, field, msgAcc.value, guard));
      }
      if (!isOptional && CelZ3TypeConstraintGenerator.isEmptyProtoType(fieldType.get())) {
        selectTaints.add(
            context.recordApproximation(
                CelZ3TranslationContext.EMPTY_CONVERSION_REASON,
                CelZ3Exprs.mkAndFlattened(ctx, shouldEvaluate, isMessage, isType)));
      }
      msgRead.addCase(
          isType,
          ctx.mkITE(
              msgAcc.presence,
              msgAcc.value,
              defaultValues.getDefaultValueForType(fieldType.get())));
    }
    BoolExpr isUnmodeledMessage =
        ctx.mkAnd(
            shouldEvaluate, isMessage, ctx.mkNot(CelZ3Exprs.mkOrFlattened(ctx, isModeledType)));
    // Messages of other types aren't modeled.
    BoolExpr unmodeledMessage =
        context.recordApproximation(
            "messages of types the type provider doesn't declare", isUnmodeledMessage);
    Sort[] stringPair = {ctx.getStringSort(), ctx.getStringSort()};
    Expr<?> fieldExpr = ctx.mkString(field);
    BoolExpr isUnmodeledUndeclared =
        ctx.mkAnd(
            isUnmodeledMessage,
            (BoolExpr)
                ctx.mkApp(
                    typeSystem.internFuncDecl("!undeclared_field", stringPair, ctx.getBoolSort()),
                    typeName,
                    fieldExpr));
    isUndeclared.add(isUnmodeledUndeclared);
    Expr<?> unmodeledDefault =
        ctx.mkApp(
            typeSystem.internFuncDecl(
                "!unmodeled_field_default", stringPair, typeSystem.celValueSort()),
            typeName,
            fieldExpr);
    context.constrainValidValue(
        ctx.mkAnd(isUnmodeledMessage, ctx.mkNot(isUnmodeledUndeclared), ctx.mkNot(msgAcc.presence)),
        unmodeledDefault);
    msgRead.addCase(isUnmodeledUndeclared, typeSystem.mkError());
    return new DynamicMessageRead(
        msgRead.build(ctx.mkITE(msgAcc.presence, msgAcc.value, unmodeledDefault)),
        ctx.mkAnd(isMessage, CelZ3Exprs.mkOrFlattened(ctx, isUndeclared)),
        CelZ3Exprs.mkOrFlattened(
            ctx, unmodeledMessage, CelZ3Exprs.mkOrFlattened(ctx, selectTaints)));
  }

  private static CelType extractAstTypeOrDefault(CelAbstractSyntaxTree ast, long id) {
    return ast.getType(id).orElse(SimpleType.DYN);
  }

  private TranslatedValue translateExpr(CelExpr expr, CelAbstractSyntaxTree ast) {
    return exprTranslator.apply(expr, ast);
  }

  SelectTranslator(
      CelZ3TranslationContext context,
      BiFunction<CelExpr, CelAbstractSyntaxTree, TranslatedValue> exprTranslator,
      DefaultValues defaultValues,
      ProtoStructModel protoStructModel) {
    this.context = context;
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.typeConstraintGenerator = context.typeConstraintGenerator();
    this.exprTranslator = exprTranslator;
    this.defaultValues = defaultValues;
    this.protoStructModel = protoStructModel;
  }
}
