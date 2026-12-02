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

import com.google.common.collect.ImmutableList;
import com.google.common.math.IntMath;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import com.microsoft.z3.FuncDecl;
import com.microsoft.z3.IntExpr;
import com.microsoft.z3.IntNum;
import com.microsoft.z3.SeqExpr;
import com.microsoft.z3.Sort;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.ast.CelConstant;
import dev.cel.common.ast.CelExpr.ExprKind;
import dev.cel.common.internal.WellKnownProto;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypes;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.NullableType;
import dev.cel.common.types.SimpleType;
import dev.cel.verifier.ContainerValidator.ElementValidator;
import dev.cel.verifier.FieldValidator.ValidationTarget;
import dev.cel.verifier.StructModel.FieldRules;
import java.math.BigInteger;
import java.util.Base64;
import java.util.Optional;

/** Converts dynamic and well-known values stored into {@code Value} or {@code Any} fields. */
final class JsonValueConverter {
  static final MapType STRING_DYN_MAP = MapType.create(SimpleType.STRING, SimpleType.DYN);

  private static final int MAX_JSON_DEPTH = 3;
  private static final int MAX_JSON_UNROLL_LEAVES = 20;
  private static final String VALID_DYN_VALUE = "!valid_dyn_value";
  private static final String JSON_VAL_PREFIX = "!json_val";
  private static final String ANY_VAL_PREFIX = "!any_val";
  private static final String JSON_STRING_FUNC = "!json_string";
  private static final String JSON_CONVERSION_REASON = "converting values to JSON";
  private static final String UNMODELED_DYNAMIC_REASON =
      "nested lists, maps and messages inside dyn or any fields";

  private final CelZ3TranslationContext context;
  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final DefaultValues defaultValues;

  static final class JsonContext {
    static final JsonContext ROOT = new JsonContext(/* depth= */ 0, MAX_JSON_UNROLL_LEAVES);

    private final int depth;
    private final int budget;

    int depth() {
      return depth;
    }

    int budget() {
      return budget;
    }

    boolean shouldBail(int leafWork) {
      return depth >= MAX_JSON_DEPTH || leafWork > budget;
    }

    JsonContext child(int childBudget) {
      return new JsonContext(depth + 1, childBudget);
    }

    private JsonContext(int depth, int budget) {
      this.depth = depth;
      this.budget = budget;
    }
  }

  enum AssignabilityMode {
    /** Assignable without conversion or null-element pruning. */
    NATIVE,
    /** Valid when converted to JSON (allows lossless or approximate conversion on bail). */
    VALID_IN_JSON,
    /** Assignable to JSON fields verbatim without conversion or null-element pruning. */
    UNCHANGED_IN_JSON
  }

  static AssignabilityMode assignabilityMode(boolean convertsToJson) {
    return convertsToJson ? AssignabilityMode.UNCHANGED_IN_JSON : AssignabilityMode.NATIVE;
  }

  /**
   * Returns whether every value guaranteed to have {@code actualType} is assignable to a field of
   * {@code targetType} under {@code mode}.
   */
  static boolean isDirectlyAssignable(
      CelType actualType, CelType targetType, AssignabilityMode mode) {
    if (targetType.kind().isDyn()) {
      if (mode == AssignabilityMode.NATIVE) {
        return true;
      }
      boolean exactJsonPrimitive =
          mode == AssignabilityMode.UNCHANGED_IN_JSON && targetType.equals(SimpleType.DYN);
      boolean scalarMatch =
          exactJsonPrimitive
              ? (actualType.equals(SimpleType.BOOL)
                  || actualType.equals(SimpleType.DOUBLE)
                  || actualType.equals(SimpleType.STRING))
              : actualType.kind().isPrimitive();
      return scalarMatch
          || isDirectlyAssignable(actualType, FieldValidator.DYN_LIST, mode)
          || isDirectlyAssignable(actualType, STRING_DYN_MAP, mode);
    }
    if (targetType instanceof NullableType) {
      return isDirectlyAssignable(actualType, ((NullableType) targetType).targetType(), mode);
    }
    if (targetType instanceof ListType) {
      return actualType instanceof ListType
          && isDirectlyAssignable(
              ((ListType) actualType).elemType(), ((ListType) targetType).elemType(), mode);
    }
    if (targetType instanceof MapType) {
      return actualType instanceof MapType
          && isDirectlyAssignable(
              ((MapType) actualType).keyType(), ((MapType) targetType).keyType(), mode)
          && isDirectlyAssignable(
              ((MapType) actualType).valueType(), ((MapType) targetType).valueType(), mode);
    }
    return actualType.equals(targetType);
  }

  static int estimateTypeWork(CelType type, int unrollLimit) {
    if (type instanceof ListType) {
      return IntMath.saturatedMultiply(
          unrollLimit, estimateTypeWork(((ListType) type).elemType(), unrollLimit));
    }
    if (type instanceof MapType) {
      return IntMath.saturatedMultiply(
          unrollLimit, estimateTypeWork(((MapType) type).valueType(), unrollLimit));
    }
    return 1;
  }

  FieldValidation validateAnyValue(
      ValidationTarget target,
      BoolExpr guard,
      JsonContext jsonContext,
      CelAbstractSyntaxTree ast,
      ElementValidator elementValidator) {
    Optional<FieldValidation> handled =
        validateContainerOrMessage(
            target, guard, jsonContext, ast, elementValidator, /* convertJson= */ false);
    if (handled.isPresent()) {
      return handled.get();
    }
    Expr<?> val = target.val();
    BoolExpr isListVal = typeSystem.isList(val);
    BoolExpr isMapVal = typeSystem.isMap(val);
    BoolExpr isUnmodeledKind = CelZ3Exprs.mkOrFlattened(ctx, isListVal, isMapVal);
    BoolExpr isValid = baseDynamicValidity(val, isUnmodeledKind);
    Expr<?> convertedVal = ctx.mkFreshConst(ANY_VAL_PREFIX, typeSystem.celValueSort());
    constrainDynamicShapes(guard, convertedVal, isListVal, isMapVal);
    context.addConstraint(
        ctx.mkImplies(
            CelZ3Exprs.mkAndFlattened(ctx, guard, ctx.mkNot(isUnmodeledKind)),
            ctx.mkEq(convertedVal, val)));
    return FieldValidation.of(
        ctx, convertedVal, isValid, recordUnmodeledApprox(guard, isUnmodeledKind));
  }

  FieldValidation convertJsonValue(
      ValidationTarget target,
      BoolExpr guard,
      JsonContext jsonContext,
      CelAbstractSyntaxTree ast,
      ElementValidator elementValidator) {
    Optional<FieldValidation> handled =
        validateContainerOrMessage(
            target, guard, jsonContext, ast, elementValidator, /* convertJson= */ true);
    if (handled.isPresent()) {
      return handled.get();
    }
    Expr<?> val = target.val();
    Optional<Expr<?>> folded = constantJsonValue(target);
    if (folded.isPresent()) {
      return FieldValidation.validExact(ctx, folded.get());
    }
    BoolExpr isListVal = typeSystem.isList(val);
    BoolExpr isMapVal = typeSystem.isMap(val);
    // Matching Empty/FieldMask message type names here times out the solver, so approximate.
    BoolExpr isMessage = typeSystem.isMessage(val);
    BoolExpr isUnmodeledKind = CelZ3Exprs.mkOrFlattened(ctx, isListVal, isMapVal, isMessage);
    BoolExpr outOfRangeTimestamp =
        ctx.mkAnd(
            typeSystem.isTimestamp(val),
            typeSystem.checkTimestampOverflow(typeSystem.getTimestamp(val)));
    BoolExpr validJsonDuration =
        ctx.mkImplies(
            typeSystem.isDuration(val),
            ctx.mkNot(typeSystem.checkDurationOverflow(typeSystem.getDuration(val))));
    BoolExpr isValid =
        CelZ3Exprs.mkAndFlattened(
            ctx,
            validJsonDuration,
            baseDynamicValidity(
                val, CelZ3Exprs.mkOrFlattened(ctx, isUnmodeledKind, outOfRangeTimestamp)));
    Expr<?> convertedVal = ctx.mkFreshConst(JSON_VAL_PREFIX, typeSystem.celValueSort());
    constrainDynamicShapes(
        guard,
        convertedVal,
        isListVal,
        isMapVal,
        ctx.mkImplies(
            isMessage,
            ctx.mkOr(
                ctx.mkEq(convertedVal, defaultValues.getDefaultValueForType(MapValueModel.DYN_MAP)),
                typeSystem.isString(convertedVal),
                ctx.mkEq(convertedVal, val))));
    BoolExpr jsonApprox =
        constrainJsonScalarValue(
            val,
            convertedVal,
            CelZ3Exprs.mkAndFlattened(ctx, guard, validJsonDuration),
            isUnmodeledKind);
    return FieldValidation.of(
        ctx,
        convertedVal,
        isValid,
        CelZ3Exprs.mkOrFlattened(ctx, recordUnmodeledApprox(guard, isUnmodeledKind), jsonApprox));
  }

  FieldValidation bail(
      CelType containerType,
      ValidationTarget target,
      BoolExpr isContainer,
      BoolExpr activeContainer,
      boolean shouldPruneNulls) {
    boolean isMap = containerType instanceof MapType;
    Expr<?> val = target.val();
    Expr<?> convertedVal =
        ctx.mkFreshConst(
            isMap ? ContainerValidator.REBUILT_MAP_PREFIX : ContainerValidator.REBUILT_LIST_PREFIX,
            typeSystem.celValueSort());
    BoolExpr convertedContainerCheck =
        isMap ? typeSystem.isMap(convertedVal) : typeSystem.isList(convertedVal);
    SeqExpr<?> convertedSeq =
        isMap
            ? typeSystem.getMapKeys(typeSystem.getMapRef(convertedVal))
            : typeSystem.getSeq(typeSystem.getListRef(convertedVal));
    SeqExpr<?> origSeq =
        isMap
            ? typeSystem.getMapKeys(typeSystem.getMapRef(val))
            : typeSystem.getSeq(typeSystem.getListRef(val));
    BoolExpr emptinessCheck =
        shouldPruneNulls
            ? ctx.mkTrue()
            : ctx.mkEq(
                ctx.mkEq(ctx.mkLength(convertedSeq), ctx.mkInt(0)),
                ctx.mkEq(ctx.mkLength(origSeq), ctx.mkInt(0)));
    BoolExpr bailConstraint =
        CelZ3Exprs.mkAndFlattened(
            ctx,
            convertedContainerCheck,
            ctx.mkEq(
                typeSystem.hasTruncatedTypeConstraint(convertedVal),
                typeSystem.hasTruncatedTypeConstraint(val)),
            emptinessCheck);
    context.addConstraint(ctx.mkImplies(activeContainer, bailConstraint));
    BoolExpr isValid =
        isDirectlyAssignable(
                target.guaranteedType(), containerType, AssignabilityMode.VALID_IN_JSON)
            ? isContainer
            : ctx.mkAnd(
                isContainer,
                ctx.mkImplies(
                    activeContainer, ctx.mkFreshConst(VALID_DYN_VALUE, ctx.getBoolSort())));
    return FieldValidation.of(
        ctx,
        convertedVal,
        isValid,
        context.recordApproximation(JSON_CONVERSION_REASON, activeContainer));
  }

  private Optional<FieldValidation> validateContainerOrMessage(
      ValidationTarget target,
      BoolExpr guard,
      JsonContext jsonContext,
      CelAbstractSyntaxTree ast,
      ElementValidator elementValidator,
      boolean convertJson) {
    CelType guaranteed = target.guaranteedType();
    if (guaranteed instanceof ListType || target.hasLiteralKind(ExprKind.Kind.LIST)) {
      return Optional.of(
          elementValidator.validate(
              FieldValidator.DYN_LIST, FieldRules.JSON, target, guard, jsonContext, ast));
    }
    if (guaranteed instanceof MapType || target.hasLiteralKind(ExprKind.Kind.MAP)) {
      return Optional.of(
          elementValidator.validate(
              STRING_DYN_MAP, FieldRules.JSON, target, guard, jsonContext, ast));
    }
    Optional<String> messageName = structMessageName(target);
    if (!messageName.isPresent()) {
      return Optional.empty();
    }
    Expr<?> val = target.val();
    String name = messageName.get();
    if (WktTranslator.isJsonWkt(name)) {
      return Optional.of(FieldValidation.validExact(ctx, val));
    }
    if (name.equals(WellKnownProto.EMPTY.typeName())) {
      Expr<?> emptyVal =
          ctx.mkITE(
              typeSystem.emptyAsMap(),
              defaultValues.getDefaultValueForType(MapValueModel.DYN_MAP),
              val);
      return Optional.of(
          FieldValidation.of(
              ctx,
              emptyVal,
              /* isValid= */ ctx.mkTrue(),
              context.recordApproximation(CelZ3TranslationContext.EMPTY_CONVERSION_REASON, guard)));
    }
    if (convertJson && name.equals(WellKnownProto.FIELD_MASK.typeName())) {
      Expr<?> strVal = jsonStringValue(val);
      context.addConstraint(ctx.mkImplies(guard, typeSystem.isString(strVal)));
      return Optional.of(
          FieldValidation.of(
              ctx,
              strVal,
              /* isValid= */ ctx.mkTrue(),
              context.recordApproximation(JSON_CONVERSION_REASON, guard)));
    }
    if (!CelTypes.isWellKnownType(name)) {
      return Optional.of(
          convertJson
              ? FieldValidation.exact(ctx, val, /* isValid= */ ctx.mkFalse())
              : FieldValidation.validExact(ctx, val));
    }
    return Optional.empty();
  }

  private BoolExpr baseDynamicValidity(Expr<?> val, BoolExpr approxValidTrigger) {
    return CelZ3Exprs.mkAndFlattened(
        ctx,
        ctx.mkNot(ctx.mkOr(typeSystem.isType(val), typeSystem.isOptional(val))),
        ctx.mkImplies(approxValidTrigger, ctx.mkFreshConst(VALID_DYN_VALUE, ctx.getBoolSort())));
  }

  private BoolExpr recordUnmodeledApprox(BoolExpr guard, BoolExpr isUnmodeledKind) {
    return context.recordApproximation(
        UNMODELED_DYNAMIC_REASON, CelZ3Exprs.mkAndFlattened(ctx, guard, isUnmodeledKind));
  }

  private void constrainDynamicShapes(
      BoolExpr guard,
      Expr<?> convertedVal,
      BoolExpr isListVal,
      BoolExpr isMapVal,
      BoolExpr... extraShapes) {
    ImmutableList.Builder<BoolExpr> shapes =
        ImmutableList.<BoolExpr>builder()
            .add(ctx.mkImplies(isListVal, typeSystem.isList(convertedVal)))
            .add(ctx.mkImplies(isMapVal, typeSystem.isMap(convertedVal)))
            .add(extraShapes);
    context.addConstraint(ctx.mkImplies(guard, CelZ3Exprs.mkAndFlattened(ctx, shapes.build())));
  }

  private BoolExpr constrainJsonScalarValue(
      Expr<?> val, Expr<?> convertedVal, BoolExpr guard, BoolExpr isUnmodeledKind) {
    BoolExpr isInt = typeSystem.isInt(val);
    BoolExpr isUint = typeSystem.isUint(val);
    IntExpr intVal = typeSystem.getInt(val);
    IntExpr uintVal = typeSystem.getUint(val);
    BoolExpr inSafeInt =
        ctx.mkAnd(
            ctx.mkGe(intVal, ctx.mkInt(-CelZ3TypeSystem.JSON_MAX_INT)),
            ctx.mkLe(intVal, ctx.mkInt(CelZ3TypeSystem.JSON_MAX_INT)));
    BoolExpr inSafeUint =
        ctx.mkAnd(
            ctx.mkGe(uintVal, ctx.mkInt(0)),
            ctx.mkLe(uintVal, ctx.mkInt(CelZ3TypeSystem.JSON_MAX_INT)));
    BoolExpr isSafeNumeric = ctx.mkOr(ctx.mkAnd(isInt, inSafeInt), ctx.mkAnd(isUint, inSafeUint));
    IntExpr safeNum = (IntExpr) ctx.mkITE(isInt, intVal, uintVal);
    Expr<?> asDouble =
        typeSystem.intToJsonDouble(CelZ3Exprs.mkAndFlattened(ctx, guard, isSafeNumeric), safeNum);
    BoolExpr isBytes = typeSystem.isBytes(val);
    BoolExpr isDeterministicStringConverted =
        CelZ3Exprs.mkOrFlattened(
            ctx,
            ctx.mkAnd(isInt, ctx.mkNot(inSafeInt)),
            ctx.mkAnd(isUint, ctx.mkNot(inSafeUint)),
            typeSystem.isTimestamp(val),
            typeSystem.isDuration(val));
    BoolExpr isStringConverted =
        CelZ3Exprs.mkOrFlattened(ctx, isBytes, isDeterministicStringConverted);
    BoolExpr isIdentity =
        ctx.mkNot(CelZ3Exprs.mkOrFlattened(ctx, isUnmodeledKind, isSafeNumeric, isStringConverted));
    Expr<?> strVal = jsonStringValue(val);
    context.addConstraint(
        ctx.mkImplies(
            guard,
            CelZ3Exprs.mkAndFlattened(
                ctx,
                ctx.mkImplies(
                    isSafeNumeric,
                    ctx.mkAnd(typeSystem.isDouble(asDouble), ctx.mkEq(convertedVal, asDouble))),
                ctx.mkImplies(isBytes, typeSystem.isString(convertedVal)),
                ctx.mkImplies(
                    isDeterministicStringConverted,
                    ctx.mkAnd(typeSystem.isString(strVal), ctx.mkEq(convertedVal, strVal))),
                ctx.mkImplies(isIdentity, ctx.mkEq(convertedVal, val)))));
    return context.recordApproximation(
        JSON_CONVERSION_REASON, CelZ3Exprs.mkAndFlattened(ctx, guard, isStringConverted));
  }

  private Optional<Expr<?>> constantJsonValue(ValidationTarget target) {
    Optional<BigInteger> constInt = Optional.empty();
    if (target.hasLiteralKind(ExprKind.Kind.CONSTANT)) {
      CelConstant constant = target.valExpr().get().constant();
      if (constant.getKind() == CelConstant.Kind.INT64_VALUE) {
        constInt = Optional.of(BigInteger.valueOf(constant.int64Value()));
      } else if (constant.getKind() == CelConstant.Kind.UINT64_VALUE) {
        constInt = Optional.of(constant.uint64Value().bigIntegerValue());
      } else if (constant.getKind() == CelConstant.Kind.BYTES_VALUE) {
        return Optional.of(
            typeSystem.mkString(
                Base64.getEncoder().encodeToString(constant.bytesValue().toByteArray())));
      }
    } else {
      Expr<?> val = target.val();
      Optional<Expr<?>> simplified =
          typeSystem.isInt(val).simplify().isTrue()
              ? Optional.of(typeSystem.getInt(val).simplify())
              : typeSystem.isUint(val).simplify().isTrue()
                  ? Optional.of(typeSystem.getUint(val).simplify())
                  : Optional.empty();
      if (simplified.isPresent() && simplified.get() instanceof IntNum) {
        constInt = Optional.of(((IntNum) simplified.get()).getBigInteger());
      }
    }
    return constInt.map(c ->
        c.abs().compareTo(BigInteger.valueOf(CelZ3TypeSystem.JSON_MAX_INT)) <= 0
            ? typeSystem.mkDouble(c.doubleValue())
            : typeSystem.mkString(c.toString()));
  }

  private Expr<?> jsonStringValue(Expr<?> val) {
    FuncDecl<?> jsonStrFunc =
        typeSystem.internFuncDecl(
            JSON_STRING_FUNC, new Sort[] {typeSystem.celValueSort()}, typeSystem.celValueSort());
    return ctx.mkApp(jsonStrFunc, val);
  }

  private static Optional<String> structMessageName(ValidationTarget target) {
    if (target.hasLiteralKind(ExprKind.Kind.STRUCT)) {
      return Optional.of(target.valExpr().get().struct().messageName());
    }
    CelType guaranteed = target.guaranteedType();
    return guaranteed.kind() == CelKind.STRUCT ? Optional.of(guaranteed.name()) : Optional.empty();
  }

  JsonValueConverter(CelZ3TranslationContext context, DefaultValues defaultValues) {
    this.context = context;
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.defaultValues = defaultValues;
  }
}
