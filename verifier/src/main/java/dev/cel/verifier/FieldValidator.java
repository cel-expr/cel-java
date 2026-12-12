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

import com.google.auto.value.AutoValue;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.ast.CelExpr.ExprKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.SimpleType;
import dev.cel.verifier.JsonValueConverter.JsonContext;
import dev.cel.verifier.StructModel.FieldRules;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** Dispatches validation and conversion of values stored into CEL message and container fields. */
final class FieldValidator {
  static final ListType DYN_LIST = ListType.create(SimpleType.DYN);

  private final CelZ3TranslationContext context;
  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final JsonValueConverter jsonValueConverter;
  private final ContainerValidator containerValidator;
  private final Map<ValidationCacheKey, FieldValidation> convertedValidations;

  static final class ValidationTarget {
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

    boolean hasLiteralKind(ExprKind.Kind kind) {
      return valExpr.isPresent() && valExpr.get().getKind() == kind;
    }

    CelType actualType(CelAbstractSyntaxTree ast) {
      return valExpr.map(e -> ast.getTypeOrThrow(e.id())).orElse(guaranteedType);
    }

    static ValidationTarget of(CelZ3TranslationContext context, Expr<?> val) {
      return new ValidationTarget(val, context.guaranteedType(val), Optional.empty());
    }

    static ValidationTarget of(CelZ3TranslationContext context, Expr<?> val, CelExpr valExpr) {
      return new ValidationTarget(
          val, resolveGuaranteedType(context, val, valExpr), Optional.of(valExpr));
    }

    static ValidationTarget of(Expr<?> val, CelType guaranteedType) {
      return new ValidationTarget(val, guaranteedType, Optional.empty());
    }

    private static CelType resolveGuaranteedType(
        CelZ3TranslationContext context, Expr<?> val, CelExpr valExpr) {
      return valExpr.getKind() == ExprKind.Kind.IDENT
          ? context
              .lookupSymbol(valExpr.ident().name())
              .map(tv -> context.guaranteedType(tv.z3Expr()))
              .orElseGet(() -> context.guaranteedType(val))
          : context.guaranteedType(val);
    }

    private ValidationTarget(Expr<?> val, CelType guaranteedType, Optional<CelExpr> valExpr) {
      this.val = val;
      this.guaranteedType = guaranteedType;
      this.valExpr = valExpr;
    }
  }

  /** Returns {@code val} unchanged, approximate if it may hold a container truncated by typing. */
  static FieldValidation keptValue(
      CelZ3TranslationContext context,
      Expr<?> val,
      BoolExpr isValid,
      BoolExpr guard,
      boolean mayHoldContainer) {
    BoolExpr approx =
        mayHoldContainer
            ? context.recordUnrollLimitApproximation(
                CelZ3Exprs.mkAndFlattened(
                    context.ctx(), guard, context.typeSystem().hasTruncatedTypeConstraint(val)))
            : context.ctx().mkFalse();
    return FieldValidation.of(context.ctx(), val, isValid, approx);
  }

  FieldValidation validateStructEntry(
      CelType fieldType,
      FieldRules rules,
      CelExpr.CelStruct.Entry entryExpr,
      CelZ3StructTranslator.StructEntry entry,
      CelAbstractSyntaxTree ast) {
    ValidationTarget target =
        entryExpr.optionalEntry()
            ? ValidationTarget.of(context, entry.value())
            : ValidationTarget.of(context, entry.value(), entryExpr.value());
    return validateFieldValue(fieldType, rules, target, entry.hasValue(), JsonContext.ROOT, ast);
  }

  private FieldValidation validateFieldValue(
      CelType fieldType,
      FieldRules rules,
      ValidationTarget target,
      BoolExpr guard,
      JsonContext jsonContext,
      CelAbstractSyntaxTree ast) {
    // Only an input variable's term identifies its value: e.g. b'\x80' and b'\x81' share one.
    if (context.inputVariables().contains(target.val())) {
      ValidationCacheKey key =
          ValidationCacheKey.create(fieldType, rules, target.val(), guard, jsonContext);
      if (convertedValidations.containsKey(key)) {
        return convertedValidations.get(key);
      }
      FieldValidation result =
          validateFieldValueUncached(fieldType, rules, target, guard, jsonContext, ast);
      convertedValidations.put(key, result);
      return result;
    }
    return validateFieldValueUncached(fieldType, rules, target, guard, jsonContext, ast);
  }

  private FieldValidation validateFieldValueUncached(
      CelType fieldType,
      FieldRules rules,
      ValidationTarget target,
      BoolExpr guard,
      JsonContext jsonContext,
      CelAbstractSyntaxTree ast) {
    if (fieldType.kind().isDyn()) {
      if (!rules.convertsToJson()) {
        return keptValue(
            context,
            target.val(),
            /* isValid= */ ctx.mkTrue(),
            guard,
            CelZ3Equality.mayBeContainer(target.actualType(ast)));
      }
      return fieldType.equals(SimpleType.ANY)
          ? jsonValueConverter.validateAnyValue(
              target, guard, jsonContext, ast, this::validateFieldValue)
          : jsonValueConverter.convertJsonValue(
              target, guard, jsonContext, ast, this::validateFieldValue);
    }
    if (fieldType instanceof ListType) {
      return containerValidator.validateList(
          (ListType) fieldType, rules, target, guard, jsonContext, ast, this::validateFieldValue);
    }
    if (fieldType instanceof MapType) {
      return containerValidator.validateMap(
          (MapType) fieldType, rules, target, guard, jsonContext, ast, this::validateFieldValue);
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

  @AutoValue
  abstract static class ValidationCacheKey {
    abstract CelType fieldType();

    abstract FieldRules rules();

    abstract Expr<?> val();

    abstract BoolExpr guard();

    abstract int jsonDepth();

    abstract int jsonBudget();

    private static ValidationCacheKey create(
        CelType fieldType, FieldRules rules, Expr<?> val, BoolExpr guard, JsonContext jsonContext) {
      return new AutoValue_FieldValidator_ValidationCacheKey(
          fieldType, rules, val, guard, jsonContext.depth(), jsonContext.budget());
    }
  }

  FieldValidator(CelZ3TranslationContext context, DefaultValues defaultValues) {
    this.context = context;
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.jsonValueConverter = new JsonValueConverter(context, defaultValues);
    this.containerValidator = new ContainerValidator(context, jsonValueConverter);
    this.convertedValidations = new HashMap<>();
  }
}
