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

import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import com.microsoft.z3.Sort;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.ast.CelExpr.ExprKind;
import dev.cel.common.internal.WellKnownProto;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypes;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.NullableType;
import dev.cel.common.types.SimpleType;
import dev.cel.verifier.StructModel.FieldRules;
import java.util.Optional;

/** Dispatches validation of values stored into CEL message, list, and map fields in Z3. */
final class FieldValidator {
  private static final ListType DYN_LIST = ListType.create(SimpleType.DYN);
  private static final MapType STRING_DYN_MAP = MapType.create(SimpleType.STRING, SimpleType.DYN);
  private static final String JSON_CONVERSION_REASON = "converting values to JSON";

  private final CelZ3TranslationContext context;
  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final ContainerValidator containerValidator;

  private static final class ValidationTarget {
    private final Expr<?> val;
    private final CelType guaranteedType;
    private final Optional<CelExpr> valExpr;

    Expr<?> val() {
      return val;
    }

    CelType guaranteedType() {
      return guaranteedType;
    }

    Optional<CelExpr> valExpr() {
      return valExpr;
    }

    private ValidationTarget(Expr<?> val, CelType guaranteedType, Optional<CelExpr> valExpr) {
      this.val = val;
      this.guaranteedType = guaranteedType;
      this.valExpr = valExpr;
    }
  }

  /**
   * Returns whether every value guaranteed to have {@code actualType} is assignable to {@code
   * targetType} without element validation (and without JSON representation conversion when {@code
   * unchangedInJson} is true).
   */
  static boolean isDirectlyAssignable(
      CelType actualType, CelType targetType, boolean unchangedInJson) {
    if (targetType.kind().isDyn()) {
      CelKind actualKind = actualType.kind();
      boolean scalarMatch =
          (unchangedInJson && targetType.equals(SimpleType.DYN))
              ? (actualKind == CelKind.BOOL
                  || actualKind == CelKind.DOUBLE
                  || actualKind == CelKind.STRING)
              : actualKind.isPrimitive();
      return scalarMatch
          || isDirectlyAssignable(actualType, DYN_LIST, unchangedInJson)
          || isDirectlyAssignable(actualType, STRING_DYN_MAP, unchangedInJson);
    }
    if (targetType instanceof NullableType) {
      return actualType.equals(((NullableType) targetType).targetType());
    }
    if (targetType instanceof ListType) {
      return actualType instanceof ListType
          && isDirectlyAssignable(
              ((ListType) actualType).elemType(),
              ((ListType) targetType).elemType(),
              unchangedInJson);
    }
    if (targetType instanceof MapType) {
      return actualType instanceof MapType
          && ((MapType) actualType).keyType().equals(((MapType) targetType).keyType())
          && isDirectlyAssignable(
              ((MapType) actualType).valueType(),
              ((MapType) targetType).valueType(),
              unchangedInJson);
    }
    return actualType.equals(targetType);
  }

  private ValidationTarget targetOf(Expr<?> val, Optional<CelExpr> valExpr, CelType fallbackType) {
    CelType guaranteed =
        valExpr
            .filter(expr -> expr.getKind() == ExprKind.Kind.IDENT)
            .flatMap(expr -> context.lookupSymbol(expr.ident().name()))
            .map(tv -> context.guaranteedType(tv.z3Expr()))
            .orElse(fallbackType);
    return new ValidationTarget(val, guaranteed, valExpr);
  }

  FieldValidation validateStructEntry(
      CelType fieldType,
      FieldRules rules,
      CelExpr.CelStruct.Entry entryExpr,
      CelZ3StructTranslator.StructEntry entry) {
    ValidationTarget target =
        targetOf(
            entry.value(),
            entryExpr.optionalEntry() ? Optional.empty() : Optional.of(entryExpr.value()),
            context.guaranteedType(entry.value()));
    return validateFieldValue(fieldType, rules, target, entry.hasValue());
  }

  private FieldValidation validateFieldValue(
      CelType fieldType, FieldRules rules, ValidationTarget target, BoolExpr guard) {
    if (fieldType.kind().isDyn()) {
      return validateDynamicValue(fieldType, rules, target, guard);
    }
    if (fieldType instanceof ListType) {
      return containerValidator.validateList(
          (ListType) fieldType,
          rules,
          target.val(),
          target.valExpr(),
          target.guaranteedType(),
          guard);
    }
    if (fieldType instanceof MapType) {
      return containerValidator.validateMap(
          (MapType) fieldType,
          rules,
          target.val(),
          target.valExpr(),
          target.guaranteedType(),
          guard);
    }
    return validateScalarField(fieldType, rules, target.val(), guard);
  }

  private FieldValidation validateScalarField(
      CelType fieldType, FieldRules rules, Expr<?> val, BoolExpr guard) {
    BoolExpr validType =
        context.typeConstraintGenerator().createTypeConstraintForType(val, fieldType);
    BoolExpr baseValid = validType;
    BoolExpr nullApprox = ctx.mkFalse();
    if (rules.acceptsNullAsUnset(fieldType)) {
      baseValid = ctx.mkOr(typeSystem.isNull(val), validType);
    } else if (rules.approximatesNullField(fieldType)) {
      BoolExpr isNull = typeSystem.isNull(val);
      baseValid =
          ctx.mkOr(
              validType, ctx.mkAnd(isNull, ctx.mkFreshConst("!accepts_null", ctx.getBoolSort())));
      nullApprox =
          context.recordApproximation(
              DefaultStructModel.UNMODELED_PRESENCE_REASON,
              CelZ3Exprs.mkAndFlattened(ctx, guard, isNull));
    }
    Optional<FieldValidation> ruleResult = rules.applyScalarRule(val, guard);
    if (!ruleResult.isPresent()) {
      return FieldValidation.of(ctx, val, baseValid, nullApprox);
    }
    return FieldValidation.of(
        ctx,
        ruleResult.get().value(),
        CelZ3Exprs.mkAndFlattened(ctx, baseValid, ruleResult.get().isValid()),
        CelZ3Exprs.mkOrFlattened(ctx, nullApprox, ruleResult.get().isApproximate()));
  }

  private FieldValidation validateDynamicValue(
      CelType fieldType, FieldRules rules, ValidationTarget target, BoolExpr guard) {
    boolean convertsToJson = rules.convertsToJson();
    ExprKind.Kind targetKind = target.valExpr().map(CelExpr::getKind).orElse(ExprKind.Kind.NOT_SET);
    if (convertsToJson && (targetKind == ExprKind.Kind.LIST || targetKind == ExprKind.Kind.MAP)) {
      return validateFieldValue(
          targetKind == ExprKind.Kind.LIST ? DYN_LIST : STRING_DYN_MAP,
          FieldRules.JSON,
          target,
          guard);
    }
    Expr<?> val = target.val();
    if (isDirectlyAssignable(target.guaranteedType(), fieldType, convertsToJson)) {
      return FieldValidation.exact(ctx, val, /* isValid= */ ctx.mkTrue());
    }
    boolean allowAnyMessage = fieldType.equals(SimpleType.ANY);
    Optional<String> messageName = structMessageName(target);
    if (messageName.isPresent()) {
      String name = messageName.get();
      boolean isEmpty = name.equals(WellKnownProto.EMPTY.typeName());
      boolean isFieldMask = name.equals(WellKnownProto.FIELD_MASK.typeName());
      boolean isJsonConvertible = WktTranslator.isJsonWkt(name) || isEmpty || isFieldMask;
      if (isJsonConvertible || !CelTypes.isWellKnownType(name)) {
        if (convertsToJson && (isEmpty || (!allowAnyMessage && isFieldMask))) {
          return FieldValidation.of(
              ctx,
              convertedJsonValue(val),
              /* isValid= */ ctx.mkTrue(),
              context.recordApproximation(JSON_CONVERSION_REASON, guard));
        }
        return FieldValidation.exact(ctx, val, ctx.mkBool(allowAnyMessage || isJsonConvertible));
      }
    }
    // Matching Empty/FieldMask message type names here times out the solver, so approximate.
    BoolExpr isUnmodeledKind =
        CelZ3Exprs.mkOrFlattened(
            ctx,
            typeSystem.isList(val),
            typeSystem.isMap(val),
            allowAnyMessage ? ctx.mkFalse() : typeSystem.isMessage(val));
    BoolExpr isConvertedValue = ctx.mkFalse();
    if (convertsToJson) {
      isConvertedValue =
          allowAnyMessage
              ? ctx.mkAnd(
                  typeSystem.isMessage(val),
                  ctx.mkEq(
                      typeSystem.getMsgTypeName(typeSystem.getMessageRef(val)),
                      ctx.mkString(WellKnownProto.EMPTY.typeName())))
              : CelZ3Exprs.mkOrFlattened(
                  ctx,
                  typeSystem.isInt(val),
                  typeSystem.isUint(val),
                  typeSystem.isBytes(val),
                  typeSystem.isTimestamp(val),
                  typeSystem.isDuration(val));
    }
    boolean knownValid =
        isDirectlyAssignable(target.guaranteedType(), fieldType, /* unchangedInJson= */ false);
    BoolExpr isValid =
        knownValid
            ? ctx.mkTrue()
            : ctx.mkAnd(
                ctx.mkNot(ctx.mkOr(typeSystem.isType(val), typeSystem.isOptional(val))),
                ctx.mkImplies(
                    isUnmodeledKind, ctx.mkFreshConst("!valid_dyn_value", ctx.getBoolSort())));
    BoolExpr isApproximate =
        CelZ3Exprs.mkOrFlattened(
            ctx,
            context.recordApproximation(
                "nested lists, maps and messages inside dyn or any fields",
                CelZ3Exprs.mkAndFlattened(ctx, guard, isUnmodeledKind)),
            context.recordApproximation(
                JSON_CONVERSION_REASON, CelZ3Exprs.mkAndFlattened(ctx, guard, isConvertedValue)));
    Expr<?> storedVal = val;
    if (convertsToJson) {
      BoolExpr needsConversion = CelZ3Exprs.mkOrFlattened(ctx, isUnmodeledKind, isConvertedValue);
      // Bind behind a fresh constant under guard so seq.++ does not lift ITE branches across slots.
      storedVal = ctx.mkFreshConst("!json_val", typeSystem.celValueSort());
      context.addConstraint(
          ctx.mkImplies(
              guard,
              ctx.mkEq(storedVal, ctx.mkITE(needsConversion, convertedJsonValue(val), val))));
    }
    return FieldValidation.of(ctx, storedVal, isValid, isApproximate);
  }

  private Expr<?> convertedJsonValue(Expr<?> val) {
    Sort sort = typeSystem.celValueSort();
    Expr<?> converted =
        ctx.mkApp(typeSystem.internFuncDecl("!json_value", new Sort[] {sort}, sort), val);
    context.addConstraint(
        ctx.mkAnd(
            ctx.mkNot(typeSystem.isErrorOrUnknown(converted)),
            ctx.mkNot(typeSystem.isType(converted)),
            ctx.mkNot(typeSystem.isOptional(converted))));
    return converted;
  }

  private static Optional<String> structMessageName(ValidationTarget target) {
    if (target.valExpr().isPresent() && target.valExpr().get().getKind() == ExprKind.Kind.STRUCT) {
      return Optional.of(target.valExpr().get().struct().messageName());
    }
    CelType guaranteed = target.guaranteedType();
    return guaranteed.kind() == CelKind.STRUCT ? Optional.of(guaranteed.name()) : Optional.empty();
  }

  FieldValidator(CelZ3TranslationContext context) {
    this.context = context;
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.containerValidator =
        new ContainerValidator(
            context,
            (fieldType, rules, val, knownType, valExpr, guard) ->
                validateFieldValue(fieldType, rules, targetOf(val, valExpr, knownType), guard));
  }
}
