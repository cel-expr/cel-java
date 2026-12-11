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

import static dev.cel.verifier.WktTranslator.isJsonWkt;

import com.google.common.collect.ImmutableList;
import com.microsoft.z3.ArrayExpr;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import com.microsoft.z3.IntExpr;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypes;
import dev.cel.common.types.ProtoMessageType;
import dev.cel.common.types.StructType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;

/** Translates CEL message construction to Z3. */
@SuppressWarnings({"unchecked", "rawtypes"}) // Z3 Java API uses raw types.
final class CelZ3StructTranslator {
  private static final String MSG_REF_PREFIX = "!msg_ref";

  private final CelZ3TranslationContext context;
  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final BiFunction<CelExpr, CelAbstractSyntaxTree, TranslatedValue> exprTranslator;
  private final FieldValidator fieldValidator;
  private final StructModel protoStructModel;
  private final DefaultStructModel defaultStructModel;
  private final WktTranslator wktTranslator;

  TranslatedValue translateStruct(CelExpr celExpr, CelAbstractSyntaxTree ast) {
    CelExpr.CelStruct createStruct = celExpr.struct();
    if (isJsonWkt(createStruct.messageName())) {
      return wktTranslator.translateJsonWktStruct(celExpr, createStruct, ast);
    }
    if (CelTypes.isWrapperType(createStruct.messageName())) {
      return wktTranslator.translateWrapperWktStruct(celExpr, createStruct, ast);
    }
    if (createStruct.messageName().equals(CelTypes.TIMESTAMP_MESSAGE)) {
      return wktTranslator.translateTimestampWktStruct(celExpr, createStruct, ast);
    }
    if (createStruct.messageName().equals(CelTypes.DURATION_MESSAGE)) {
      return wktTranslator.translateDurationWktStruct(celExpr, createStruct, ast);
    }

    ImmutableList<CelExpr.CelStruct.Entry> entries = createStruct.entries();
    StructType structType = declaredStructType(createStruct.messageName());
    StructModel.StructLiteral literal = newLiteral(structType);

    Expr<?> msgRef = typeSystem.mkMessageRefConst(MSG_REF_PREFIX);
    ArrayExpr msgValues = ctx.mkConstArray(ctx.getStringSort(), typeSystem.mkUnknown());
    ArrayExpr msgPresence = ctx.mkConstArray(ctx.getStringSort(), ctx.mkFalse());

    List<TranslatedValue> elementsTv = new ArrayList<>();
    List<Expr<?>> fieldValues = new ArrayList<>();
    Map<String, TranslatedValue> invalidFields = new LinkedHashMap<>();
    Set<String> fieldKeys = new LinkedHashSet<>();
    Map<String, BoolExpr> lastHasValue = new HashMap<>();
    Map<String, IntExpr> fieldOrder = new HashMap<>();
    Map<String, BoolExpr> fieldActive = new HashMap<>();

    for (int i = 0; i < entries.size(); i++) {
      CelExpr.CelStruct.Entry entryExpr = entries.get(i);
      String fieldKey = entryExpr.fieldKey();
      Expr<?> key = ctx.mkString(fieldKey);
      StructEntry entry = translateEntry(entryExpr, ast);

      CelType fieldType = declaredFieldType(structType, fieldKey);
      FieldValidation validation =
          fieldValidator.validateStructEntry(
              fieldType, literal.fieldRules(fieldKey), entryExpr, entry);
      // Leave unset fields at Unknown so Z3 compares structs structurally without quantifiers.
      BoolExpr isUnset =
          literal.unsetCondition(
              fieldKey, fieldType, validation.value(), validation.isValid(), entry.hasValue());
      recordFieldValidity(invalidFields, fieldKey, validation, entry);
      elementsTv.add(entry.valueTv());
      // Concrete fields enforce element types statically, so only non-concrete fields can expose
      // a truncated type constraint through struct equality.
      if (!CelZ3OperatorTranslator.isConcrete(fieldType)) {
        fieldValues.add(validation.value());
      }

      BoolExpr shouldBypass = ctx.mkOr(ctx.mkNot(entry.hasValue()), isUnset);
      boolean isRepeatedEntry = !fieldKeys.add(fieldKey);

      msgValues =
          (ArrayExpr)
              ctx.mkITE(
                  shouldBypass,
                  isRepeatedEntry ? ctx.mkStore(msgValues, key, typeSystem.mkUnknown()) : msgValues,
                  ctx.mkStore(msgValues, key, validation.value()));

      msgPresence =
          (ArrayExpr)
              ctx.mkITE(
                  shouldBypass,
                  isRepeatedEntry ? ctx.mkStore(msgPresence, key, ctx.mkFalse()) : msgPresence,
                  ctx.mkStore(msgPresence, key, ctx.mkTrue()));

      BoolExpr prevHasValue = lastHasValue.put(fieldKey, entry.hasValue());
      fieldOrder.put(
          fieldKey,
          prevHasValue == null
              ? ctx.mkInt(i)
              : (IntExpr) ctx.mkITE(prevHasValue, fieldOrder.get(fieldKey), ctx.mkInt(i)));
      fieldActive.put(fieldKey, ctx.mkNot(shouldBypass));
    }

    // Clear an active field when an active same-oneof field ordered later ("successor")
    // overrides it (repeated keys keep their first active position).
    for (String fieldKey : fieldKeys) {
      List<BoolExpr> overriddenBy = new ArrayList<>();
      for (String successorKey : fieldKeys) {
        if (!successorKey.equals(fieldKey) && literal.sharesOneof(fieldKey, successorKey)) {
          overriddenBy.add(
              ctx.mkAnd(
                  fieldActive.get(successorKey),
                  ctx.mkGt(fieldOrder.get(successorKey), fieldOrder.get(fieldKey))));
        }
      }
      if (overriddenBy.isEmpty()) {
        continue;
      }
      BoolExpr overridden = CelZ3Exprs.mkOrFlattened(ctx, overriddenBy);
      Expr<?> keyExpr = ctx.mkString(fieldKey);
      msgValues =
          (ArrayExpr)
              ctx.mkITE(
                  overridden, ctx.mkStore(msgValues, keyExpr, typeSystem.mkUnknown()), msgValues);
      msgPresence =
          (ArrayExpr)
              ctx.mkITE(overridden, ctx.mkStore(msgPresence, keyExpr, ctx.mkFalse()), msgPresence);
    }
    BoolExpr baseTaint = literal.finish();

    context.addConstraint(
        ctx.mkEq(typeSystem.getMsgTypeName(msgRef), ctx.mkString(createStruct.messageName())));
    context.addConstraint(ctx.mkEq(typeSystem.getMsgValues(msgRef), msgValues));
    context.addConstraint(ctx.mkEq(typeSystem.getMsgPresence(msgRef), msgPresence));

    Expr<?> msgVal = typeSystem.wrapMessage(msgRef);
    context.propagateTruncatedTypeConstraint(msgVal, fieldValues);
    elementsTv.addAll(invalidFields.values());
    return TranslatedValue.propagateStrict(ctx, typeSystem, msgVal, celExpr, baseTaint, elementsTv);
  }

  StructType declaredStructType(String messageName) {
    return context
        .typeProvider()
        .findType(messageName)
        .filter(StructType.class::isInstance)
        .map(StructType.class::cast)
        .orElseThrow(() ->
            new IllegalArgumentException(
                "Struct type "
                    + messageName
                    + " is not declared by the type provider. Add it to the verifier's Cel"
                    + " environment."));
  }

  private StructModel.StructLiteral newLiteral(StructType structType) {
    return protoStructModel
        .newLiteral(structType)
        .orElseGet(() -> defaultStructModel.newLiteral(structType));
  }

  static Optional<CelType> findDeclaredFieldType(StructType structType, String fieldKey) {
    Optional<CelType> field = structType.findField(fieldKey).map(StructType.Field::type);
    if (!field.isPresent() && structType instanceof ProtoMessageType) {
      field =
          ((ProtoMessageType) structType)
              .findExtension(fieldKey)
              .map(ProtoMessageType.Extension::type);
    }
    return field;
  }

  static CelType declaredFieldType(StructType structType, String fieldKey) {
    return findDeclaredFieldType(structType, fieldKey)
        .orElseThrow(() ->
            new IllegalArgumentException(
                "Field "
                    + fieldKey
                    + " is not declared by struct type "
                    + structType.name()
                    + ". Declare the verifier with the same struct type as the compiler."));
  }

  static final class StructEntry {
    private final TranslatedValue valueTv;
    private final BoolExpr hasValue;
    private final Expr<?> value;

    TranslatedValue valueTv() {
      return valueTv;
    }

    BoolExpr hasValue() {
      return hasValue;
    }

    Expr<?> value() {
      return value;
    }

    private StructEntry(TranslatedValue valueTv, BoolExpr hasValue, Expr<?> value) {
      this.valueTv = valueTv;
      this.hasValue = hasValue;
      this.value = value;
    }
  }

  StructEntry translateEntry(CelExpr.CelStruct.Entry entry, CelAbstractSyntaxTree ast) {
    TranslatedValue valueTv = translateExpr(entry.value(), ast);
    Expr<?> value = valueTv.z3Expr();
    if (!entry.optionalEntry()) {
      return new StructEntry(valueTv, /* hasValue= */ ctx.mkTrue(), value);
    }
    BoolExpr isOptional = typeSystem.isOptional(value);
    Expr<?> checkedValue =
        typeSystem.withRuntimeError(
            value, ctx.mkAnd(ctx.mkNot(typeSystem.isUnknown(value)), ctx.mkNot(isOptional)));
    TranslatedValue checkedTv = valueTv.withZ3Expr(checkedValue, entry.value());
    Expr<?> optRef = typeSystem.getOptionalRef(checkedValue);
    return new StructEntry(
        checkedTv,
        ctx.mkAnd(isOptional, typeSystem.optHasValue(optRef)),
        typeSystem.getOptionalValue(optRef));
  }

  void recordFieldValidity(
      Map<String, TranslatedValue> invalidFields,
      String fieldKey,
      FieldValidation validation,
      StructEntry entry) {
    BoolExpr isApproximate =
        CelZ3Exprs.mkOrFlattened(
            ctx,
            entry.valueTv().isApproximate(),
            CelZ3Exprs.mkAndFlattened(ctx, entry.hasValue(), validation.isApproximate()));
    invalidFields.put(
        fieldKey,
        TranslatedValue.create(
                typeSystem.withRuntimeError(
                    typeSystem.mkNull(),
                    CelZ3Exprs.mkAndFlattened(
                        ctx, entry.hasValue(), ctx.mkNot(validation.isValid()))),
                typeSystem,
                isApproximate)
            .withMayHaveUnverifiedEntry(
                CelZ3Exprs.mkAndFlattened(
                    ctx, entry.hasValue(), validation.mayHaveUnverifiedEntry())));
  }

  private TranslatedValue translateExpr(CelExpr expr, CelAbstractSyntaxTree ast) {
    return exprTranslator.apply(expr, ast);
  }

  CelZ3StructTranslator(
      CelZ3TranslationContext context,
      BiFunction<CelExpr, CelAbstractSyntaxTree, TranslatedValue> exprTranslator,
      FieldValidator fieldValidator,
      DefaultValues defaultValues,
      StructModel protoStructModel,
      DefaultStructModel defaultStructModel) {
    this.context = context;
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.exprTranslator = exprTranslator;
    this.fieldValidator = fieldValidator;
    this.protoStructModel = protoStructModel;
    this.defaultStructModel = defaultStructModel;
    this.wktTranslator = new WktTranslator(context, this, fieldValidator, defaultValues);
  }
}
