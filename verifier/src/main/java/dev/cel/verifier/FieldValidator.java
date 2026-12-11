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

import com.google.common.collect.ImmutableSet;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.ast.CelExpr.ExprKind;
import dev.cel.common.internal.WellKnownProto;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypes;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.SimpleType;
import dev.cel.verifier.StructModel.FieldRules;
import java.util.Optional;

/** Dispatches validation of values stored into CEL message fields in Z3. */
final class FieldValidator {
  private static final ImmutableSet<String> JSON_CONVERTIBLE_MESSAGES =
      ImmutableSet.of(
          CelTypes.VALUE_MESSAGE,
          CelTypes.LIST_VALUE_MESSAGE,
          CelTypes.STRUCT_MESSAGE,
          WellKnownProto.EMPTY.typeName(),
          WellKnownProto.FIELD_MASK.typeName());

  private final CelZ3TranslationContext context;
  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final CelZ3TypeConstraintGenerator typeConstraintGenerator;

  private static final class ValidationTarget {
    private final Expr<?> val;
    private final CelType guaranteedType;
    private final Optional<CelExpr> literalAst;

    Expr<?> val() {
      return val;
    }

    CelType guaranteedType() {
      return guaranteedType;
    }

    Optional<CelExpr> literalAst() {
      return literalAst;
    }

    private ValidationTarget(Expr<?> val, CelType guaranteedType, Optional<CelExpr> literalAst) {
      this.val = val;
      this.guaranteedType = guaranteedType;
      this.literalAst = literalAst;
    }
  }

  /**
   * Returns whether values of {@code actualType} pack cleanly into {@code google.protobuf.Value} or
   * {@code google.protobuf.Any} without runtime conversion or unpacking uncertainty.
   */
  private static boolean isDirectlyPackable(CelType actualType) {
    if (actualType.kind().isPrimitive()) {
      return true;
    }
    if (actualType instanceof ListType) {
      return isDirectlyPackable(((ListType) actualType).elemType());
    }
    if (actualType instanceof MapType) {
      MapType map = (MapType) actualType;
      return map.keyType().equals(SimpleType.STRING) && isDirectlyPackable(map.valueType());
    }
    return false;
  }

  private ValidationTarget targetOf(Expr<?> val) {
    return new ValidationTarget(val, context.guaranteedType(val), Optional.empty());
  }

  private ValidationTarget targetOf(Expr<?> val, CelExpr valAst) {
    return new ValidationTarget(val, context.guaranteedType(val), Optional.of(valAst));
  }

  FieldValidation validateStructEntry(
      CelType fieldType,
      FieldRules rules,
      CelExpr.CelStruct.Entry entryAst,
      CelZ3StructTranslator.StructEntry entry) {
    ValidationTarget target =
        entryAst.optionalEntry()
            ? targetOf(entry.value())
            : targetOf(entry.value(), entryAst.value());
    return validateFieldValue(fieldType, rules, target, entry.hasValue());
  }

  private FieldValidation validateFieldValue(
      CelType fieldType, FieldRules rules, ValidationTarget target, BoolExpr guard) {
    if (fieldType.kind().isDyn()) {
      return validateDynamicValue(
          target, guard, /* allowAnyMessage= */ fieldType.equals(SimpleType.ANY));
    }
    if (fieldType.kind() == CelKind.LIST) {
      return new FieldValidation(
          target.val(), typeSystem.isList(target.val()), /* isApproximate= */ ctx.mkFalse());
    }
    if (fieldType.kind() == CelKind.MAP) {
      return new FieldValidation(
          target.val(), typeSystem.isMap(target.val()), /* isApproximate= */ ctx.mkFalse());
    }
    return validateScalarField(fieldType, rules, target.val(), guard);
  }

  private FieldValidation validateScalarField(
      CelType fieldType, FieldRules rules, Expr<?> val, BoolExpr guard) {
    BoolExpr validType = typeConstraintGenerator.createTypeConstraintForType(val, fieldType);
    if (rules.acceptsNullAsUnset(fieldType)) {
      return new FieldValidation(
          val, ctx.mkOr(typeSystem.isNull(val), validType), /* isApproximate= */ ctx.mkFalse());
    }
    if (rules.approximatesNullField(fieldType)) {
      BoolExpr isNull = typeSystem.isNull(val);
      BoolExpr isValid =
          ctx.mkOr(
              validType, ctx.mkAnd(isNull, ctx.mkFreshConst("!accepts_null", ctx.getBoolSort())));
      BoolExpr isApproximate =
          context.recordApproximation(
              DefaultStructModel.UNMODELED_PRESENCE_REASON,
              CelZ3Exprs.mkAndFlattened(ctx, guard, isNull));
      return new FieldValidation(val, isValid, isApproximate);
    }
    return new FieldValidation(val, validType, /* isApproximate= */ ctx.mkFalse());
  }

  private FieldValidation validateDynamicValue(
      ValidationTarget target, BoolExpr guard, boolean allowAnyMessage) {
    Expr<?> val = target.val();
    if (isDirectlyPackable(target.guaranteedType())) {
      return FieldValidation.validExact(ctx, val);
    }
    Optional<String> messageName = structMessageName(target);
    if (messageName.isPresent()) {
      String name = messageName.get();
      boolean isJsonConvertible = JSON_CONVERTIBLE_MESSAGES.contains(name);
      if (isJsonConvertible || !CelTypes.isWellKnownType(name)) {
        return new FieldValidation(
            val,
            ctx.mkBool(allowAnyMessage || isJsonConvertible),
            /* isApproximate= */ ctx.mkFalse());
      }
    }
    // Matching Empty/FieldMask message type names here times out the solver, so approximate.
    BoolExpr isUnmodeledKind =
        CelZ3Exprs.mkOrFlattened(
            ctx,
            typeSystem.isList(val),
            typeSystem.isMap(val),
            allowAnyMessage ? ctx.mkFalse() : typeSystem.isMessage(val));
    BoolExpr isValid =
        ctx.mkAnd(
            ctx.mkNot(ctx.mkOr(typeSystem.isType(val), typeSystem.isOptional(val))),
            ctx.mkImplies(
                isUnmodeledKind, ctx.mkFreshConst("!valid_dyn_value", ctx.getBoolSort())));
    BoolExpr isApproximate =
        context.recordApproximation(
            "nested lists, maps and messages inside dyn or any fields",
            CelZ3Exprs.mkAndFlattened(ctx, guard, isUnmodeledKind));
    return new FieldValidation(val, isValid, isApproximate);
  }

  private static Optional<String> structMessageName(ValidationTarget target) {
    if (target.literalAst().isPresent()
        && target.literalAst().get().getKind() == ExprKind.Kind.STRUCT) {
      return Optional.of(target.literalAst().get().struct().messageName());
    }
    CelType guaranteed = target.guaranteedType();
    return guaranteed.kind() == CelKind.STRUCT ? Optional.of(guaranteed.name()) : Optional.empty();
  }

  FieldValidator(CelZ3TranslationContext context) {
    this.context = context;
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.typeConstraintGenerator = context.typeConstraintGenerator();
  }
}
