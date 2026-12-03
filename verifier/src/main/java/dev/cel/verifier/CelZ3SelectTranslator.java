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

import static dev.cel.verifier.CelZ3StructTranslator.extractAstTypeOrDefault;

import com.google.common.collect.ImmutableList;
import com.microsoft.z3.ArrayExpr;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.ast.CelExpr.ExprKind;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypeProvider;
import dev.cel.common.types.CelTypes;
import dev.cel.common.types.MapType;
import dev.cel.common.types.OptionalType;
import dev.cel.common.types.StructType;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;

/** Translates CEL field selection, presence tests and optional field selection to Z3. */
@SuppressWarnings("unchecked") // Z3 Java API uses raw types.
final class CelZ3SelectTranslator {
  private final CelZ3TranslationContext context;
  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final CelZ3TypeConstraintGenerator typeConstraintGenerator;
  private final CelTypeProvider typeProvider;
  private final BiFunction<CelExpr, CelAbstractSyntaxTree, TranslatedValue> exprTranslator;
  private final CelZ3DefaultValues defaultValues;

  static final class FieldAccess {
    final BoolExpr presence;
    final Expr<?> value;

    FieldAccess(BoolExpr presence, Expr<?> value) {
      this.presence = presence;
      this.value = value;
    }
  }

  private FieldAccess getMapAccess(Expr<?> operand, String field, BoolExpr typeGuard) {
    Expr<?> mapRef = typeSystem.getMapRef(operand);
    Expr<?> mapFieldZ3Str = typeSystem.mkString(field);
    BoolExpr presence =
        (BoolExpr) ctx.mkSelect((ArrayExpr) typeSystem.getMapPresence(mapRef), mapFieldZ3Str);
    Expr<?> value = ctx.mkSelect((ArrayExpr) typeSystem.getMapValues(mapRef), mapFieldZ3Str);
    context.constrainValidValue(CelZ3Exprs.mkAndFlattened(ctx, typeGuard, presence), value);
    return new FieldAccess(presence, value);
  }

  private FieldAccess getMsgAccess(Expr<?> operand, String field, BoolExpr typeGuard) {
    Expr<?> msgRef = typeSystem.getMessageRef(operand);
    Expr<?> msgFieldZ3Str = ctx.mkString(field);
    BoolExpr presence =
        (BoolExpr) ctx.mkSelect((ArrayExpr) typeSystem.getMsgPresence(msgRef), msgFieldZ3Str);
    Expr<?> value = ctx.mkSelect((ArrayExpr) typeSystem.getMsgValues(msgRef), msgFieldZ3Str);
    context.constrainValidValue(CelZ3Exprs.mkAndFlattened(ctx, typeGuard, presence), value);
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
    BoolExpr unmodeledMessage = ctx.mkFalse();
    BoolExpr presenceError = ctx.mkFalse();

    if (operandType instanceof MapType) {
      FieldAccess mapAcc = getMapAccess(operand, field, shouldEvaluate);
      presenceResult = mapAcc.presence;
      valueResult = ctx.mkITE(mapAcc.presence, mapAcc.value, typeSystem.mkError());
    } else if (operandType.kind() == CelKind.STRUCT) {
      FieldAccess msgAcc = getMsgAccess(operand, field, shouldEvaluate);
      presenceResult = msgAcc.presence;
      Expr<?> defaultVal =
          defaultValues.getDefaultValueForType(extractAstTypeOrDefault(ast, exprId));
      valueResult = ctx.mkITE(msgAcc.presence, msgAcc.value, defaultVal);
    } else {
      // Dynamic type: generate the full SMT decision tree
      BoolExpr isMap = typeSystem.isMap(operand);
      BoolExpr isMessage = typeSystem.isMessage(operand);

      FieldAccess mapAcc = getMapAccess(operand, field, ctx.mkAnd(shouldEvaluate, isMap));
      FieldAccess msgAcc = getMsgAccess(operand, field, ctx.mkAnd(shouldEvaluate, isMessage));

      presenceResult =
          CelZ3Exprs.SwitchBuilder.newBuilder(ctx)
              .addCase(isMessage, msgAcc.presence)
              .addCase(isMap, mapAcc.presence)
              .build(ctx.mkFalse());

      // A field reads as its value if set, else its default, in the message's runtime type, and is
      // an error if that type doesn't declare it. Well-known types are never messages.
      Expr<?> typeName = typeSystem.getMsgTypeName(typeSystem.getMessageRef(operand));
      CelZ3Exprs.SwitchBuilder msgRead = CelZ3Exprs.SwitchBuilder.newBuilder(ctx);
      List<BoolExpr> isModeledType = new ArrayList<>();
      List<BoolExpr> isUndeclared = new ArrayList<>();
      for (CelType type : typeProvider.types()) {
        if (!(type instanceof StructType) || CelTypes.isWellKnownType(type.name())) {
          continue;
        }
        BoolExpr isType = ctx.mkEq(typeName, ctx.mkString(type.name()));
        isModeledType.add(isType);
        Optional<StructType.Field> declared = ((StructType) type).findField(field);
        if (!declared.isPresent()) {
          isUndeclared.add(isType);
          msgRead.addCase(isType, typeSystem.mkError());
          continue;
        }
        if (testOnly) {
          continue;
        }
        CelType fieldType = declared.get().type();
        context.addConstraint(
            ctx.mkImplies(
                ctx.mkAnd(shouldEvaluate, isMessage, isType, msgAcc.presence),
                typeConstraintGenerator.createTypeConstraintForType(msgAcc.value, fieldType)));
        msgRead.addCase(
            isType,
            ctx.mkITE(
                msgAcc.presence, msgAcc.value, defaultValues.getDefaultValueForType(fieldType)));
      }
      // Messages of other types aren't modeled.
      unmodeledMessage =
          context.recordApproximation(
              "messages of types the type provider doesn't declare",
              ctx.mkAnd(
                  shouldEvaluate,
                  isMessage,
                  ctx.mkNot(CelZ3Exprs.mkOrFlattened(ctx, isModeledType))));
      Expr<?> mapRead = ctx.mkITE(mapAcc.presence, mapAcc.value, typeSystem.mkError());
      // Testing an undeclared field, or a field of something other than a map or message, errors.
      presenceError =
          ctx.mkOr(
              ctx.mkAnd(isMessage, CelZ3Exprs.mkOrFlattened(ctx, isUndeclared)),
              ctx.mkNot(ctx.mkOr(isMap, isMessage)));

      valueResult =
          CelZ3Exprs.SwitchBuilder.newBuilder(ctx)
              .addCase(
                  isMessage,
                  msgRead.build(ctx.mkITE(msgAcc.presence, msgAcc.value, typeSystem.mkUnknown())))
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

    context.addConstraint(typeConstraintGenerator.createTypeConstraint(fieldAccess, exprId, ast));

    TranslatedValue result =
        TranslatedValue.propagateStrict(
            ctx, typeSystem, fieldAccess, celExpr, ImmutableList.of(operandTv));
    // Map presence is only linked to the keys up to the unroll limit.
    return operandType.kind() == CelKind.STRUCT
        ? result
        : result.withApproximation(
            CelZ3Exprs.mkOrFlattened(
                ctx, ctx.mkAnd(shouldEvaluate, context.isTruncatedMap(operand)), unmodeledMessage));
  }

  private TranslatedValue translateExpr(CelExpr expr, CelAbstractSyntaxTree ast) {
    return exprTranslator.apply(expr, ast);
  }

  CelZ3SelectTranslator(
      CelZ3TranslationContext context,
      CelTypeProvider typeProvider,
      BiFunction<CelExpr, CelAbstractSyntaxTree, TranslatedValue> exprTranslator,
      CelZ3DefaultValues defaultValues) {
    this.context = context;
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.typeConstraintGenerator = context.typeConstraintGenerator();
    this.typeProvider = typeProvider;
    this.exprTranslator = exprTranslator;
    this.defaultValues = defaultValues;
  }
}
