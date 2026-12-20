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

import static dev.cel.verifier.CelZ3TranslationContext.EMPTY_CONVERSION_REASON;

import com.google.common.collect.ImmutableList;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.CharSort;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import com.microsoft.z3.IntExpr;
import com.microsoft.z3.SeqExpr;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.internal.ProtoTimeUtils;
import dev.cel.common.internal.WellKnownProto;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypes;
import dev.cel.common.types.EnumType;
import dev.cel.common.types.NullableType;
import dev.cel.common.types.SimpleType;
import dev.cel.common.types.StructType;
import dev.cel.common.types.StructTypeReference;
import dev.cel.verifier.CelZ3StructTranslator.StructEntry;
import dev.cel.verifier.SelectTranslator.FieldAccess;
import dev.cel.verifier.StructModel.FieldRules;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Translates CEL literals of protobuf well-known types to Z3. */
@SuppressWarnings("unchecked") // Z3 Java API uses raw types.
final class WktTranslator {
  private static final String VALUE_FIELD = "value";
  private static final String SECONDS_FIELD = "seconds";
  private static final String NANOS_FIELD = "nanos";
  private static final String TYPE_URL_FIELD = "type_url";
  private static final String TYPE_URL_JSON_FIELD = "typeUrl";
  private static final String ANY_UNPACK_PREFIX = "!any_unpack";

  private final CelZ3TranslationContext context;
  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final CelZ3TypeConstraintGenerator typeConstraintGenerator;
  private final CelZ3StructTranslator structTranslator;
  private final FieldValidator fieldValidator;
  private final DefaultValues defaultValues;

  static boolean isJsonWkt(String messageName) {
    return messageName.equals(CelTypes.VALUE_MESSAGE)
        || messageName.equals(CelTypes.LIST_VALUE_MESSAGE)
        || messageName.equals(CelTypes.STRUCT_MESSAGE);
  }

  TranslatedValue translate(
      CelExpr celExpr, CelExpr.CelStruct createStruct, CelAbstractSyntaxTree ast) {
    String messageName = createStruct.messageName();
    if (isJsonWkt(messageName)) {
      return translateJsonWktStruct(celExpr, createStruct, ast);
    }
    if (CelTypes.isWrapperType(messageName)) {
      return translateWrapperWktStruct(celExpr, createStruct, ast);
    }
    if (messageName.equals(CelTypes.TIMESTAMP_MESSAGE)) {
      return translateTimestampWktStruct(celExpr, createStruct, ast);
    }
    if (messageName.equals(CelTypes.DURATION_MESSAGE)) {
      return translateDurationWktStruct(celExpr, createStruct, ast);
    }
    if (messageName.equals(CelTypes.ANY_MESSAGE)) {
      return translateAnyWktStruct(celExpr, createStruct, ast);
    }
    if (messageName.equals(WellKnownProto.EMPTY.typeName())) {
      return translateEmptyWktStruct(celExpr);
    }
    throw new AssertionError("Unexpected well-known type: " + messageName);
  }

  private TranslatedValue translateEmptyWktStruct(CelExpr celExpr) {
    Expr<?> emptyVal =
        defaultValues.getDefaultValueForType(
            StructTypeReference.create(WellKnownProto.EMPTY.typeName()));
    return TranslatedValue.create(
        emptyVal,
        celExpr,
        typeSystem,
        context.recordApproximation(EMPTY_CONVERSION_REASON, /* condition= */ ctx.mkTrue()));
  }

  // Concretize JSON WKT unwrapping directly into native Z3 primitives to avoid
  // sort incompatibilities (Message == String) and solver performance penalties (quantifiers).
  private TranslatedValue translateJsonWktStruct(
      CelExpr celExpr, CelExpr.CelStruct createStruct, CelAbstractSyntaxTree ast) {
    Expr<?> fallback =
        defaultValues.getDefaultValueForType(
            CelTypes.getWellKnownCelType(createStruct.messageName()).get());
    StructType wktType = structTranslator.declaredStructType(createStruct.messageName());

    ImmutableList<CelExpr.CelStruct.Entry> entries = createStruct.entries();
    List<TranslatedValue> elementsTv = new ArrayList<>();
    Map<String, FieldAccess> fields = new HashMap<>();
    Map<String, IntExpr> fieldOrder = new HashMap<>();
    Map<String, TranslatedValue> invalidFields = new LinkedHashMap<>();
    for (int i = 0; i < entries.size(); i++) {
      CelExpr.CelStruct.Entry entryExpr = entries.get(i);
      StructEntry entry = structTranslator.translateEntry(entryExpr, ast);
      elementsTv.add(entry.valueTv());

      String key = entryExpr.fieldKey();
      CelType fieldType = CelZ3StructTranslator.declaredFieldType(wktType, key);
      FieldValidation validation =
          fieldValidator.validateStructEntry(fieldType, FieldRules.JSON, entryExpr, entry, ast);
      structTranslator.recordFieldValidity(invalidFields, key, validation, entry);

      Expr<?> unwrappedVal =
          fieldType instanceof EnumType ? typeSystem.mkNull() : validation.value();
      FieldAccess prev = fields.put(key, new FieldAccess(entry.hasValue(), unwrappedVal));
      fieldOrder.put(
          key,
          prev == null
              ? ctx.mkInt(i)
              : (IntExpr) ctx.mkITE(prev.presence, fieldOrder.get(key), ctx.mkInt(i)));
    }
    elementsTv.addAll(invalidFields.values());

    Expr<?> result = fallback;
    for (int i = 0; i < entries.size(); i++) {
      String key = entries.get(i).fieldKey();
      FieldAccess field = fields.get(key);
      result =
          ctx.mkITE(
              ctx.mkAnd(field.presence, ctx.mkEq(fieldOrder.get(key), ctx.mkInt(i))),
              field.value,
              result);
    }
    return TranslatedValue.propagateStrict(ctx, typeSystem, result, celExpr, elementsTv);
  }

  private TranslatedValue translateWrapperWktStruct(
      CelExpr celExpr, CelExpr.CelStruct createStruct, CelAbstractSyntaxTree ast) {
    String typeName = createStruct.messageName();
    CelType wrapperType =
        CelTypes.getWellKnownCelType(typeName)
            .orElseThrow(
                () -> new IllegalArgumentException("Unexpected wrapper type: " + typeName));
    CelType targetType = ((NullableType) wrapperType).targetType();
    List<TranslatedValue> entryTvs = new ArrayList<>();
    Expr<?> currentVal =
        resolveStructFieldValue(
            createStruct,
            defaultValues.getDefaultValueForType(targetType),
            ast,
            entryTvs,
            VALUE_FIELD);
    BoolExpr validValue =
        typeConstraintGenerator.createTypeConstraintForType(currentVal, targetType, ctx.mkTrue());
    if (typeName.equals(CelTypes.INT32_WRAPPER_MESSAGE)) {
      validValue = ctx.mkAnd(validValue, typeSystem.inInt32Range(currentVal));
    } else if (typeName.equals(CelTypes.UINT32_WRAPPER_MESSAGE)) {
      validValue = ctx.mkAnd(validValue, typeSystem.inUint32Range(currentVal));
    } else if (typeName.equals(CelTypes.FLOAT_WRAPPER_MESSAGE)) {
      currentVal =
          typeSystem.wrapDouble(
              typeSystem.narrowToFloat(validValue, typeSystem.getDouble(currentVal)));
    }
    currentVal = typeSystem.withRuntimeError(currentVal, ctx.mkNot(validValue));
    return TranslatedValue.propagateStrict(ctx, typeSystem, currentVal, celExpr, entryTvs);
  }

  @FunctionalInterface
  private interface TimeWktValueFactory {
    Expr<?> create(IntExpr seconds, IntExpr nanos, IntExpr totalNanos);
  }

  private TranslatedValue translateTimestampWktStruct(
      CelExpr celExpr, CelExpr.CelStruct createStruct, CelAbstractSyntaxTree ast) {
    return translateTimeWktStruct(
        celExpr,
        createStruct,
        ast,
        /* minNanos= */ 0,
        (seconds, nanos, totalNanos) ->
            typeSystem.withRuntimeError(
                typeSystem.wrapTimestamp(totalNanos),
                typeSystem.checkTimestampOverflow(totalNanos)));
  }

  private TranslatedValue translateDurationWktStruct(
      CelExpr celExpr, CelExpr.CelStruct createStruct, CelAbstractSyntaxTree ast) {
    return translateTimeWktStruct(
        celExpr,
        createStruct,
        ast,
        -ProtoTimeUtils.MAX_NANOS,
        (seconds, nanos, totalNanos) -> {
          BoolExpr signMismatch =
              ctx.mkOr(
                  ctx.mkAnd(ctx.mkGt(seconds, ctx.mkInt(0)), ctx.mkLt(nanos, ctx.mkInt(0))),
                  ctx.mkAnd(ctx.mkLt(seconds, ctx.mkInt(0)), ctx.mkGt(nanos, ctx.mkInt(0))));
          return typeSystem.withRuntimeError(
              typeSystem.wrapDuration(totalNanos),
              signMismatch,
              typeSystem.checkDurationOverflow(totalNanos));
        });
  }

  private TranslatedValue translateTimeWktStruct(
      CelExpr celExpr,
      CelExpr.CelStruct createStruct,
      CelAbstractSyntaxTree ast,
      int minNanos,
      TimeWktValueFactory valueFactory) {
    List<TranslatedValue> entryTvs = new ArrayList<>();
    Expr<?> secondsVal =
        resolveStructFieldValue(createStruct, typeSystem.mkInt(0), ast, entryTvs, SECONDS_FIELD);
    Expr<?> nanosVal =
        resolveStructFieldValue(createStruct, typeSystem.mkInt(0), ast, entryTvs, NANOS_FIELD);

    IntExpr seconds = typeSystem.getInt(secondsVal);
    IntExpr nanos = typeSystem.getInt(nanosVal);
    IntExpr totalNanos =
        (IntExpr) ctx.mkAdd(ctx.mkMul(seconds, ctx.mkInt(CelZ3TypeSystem.NANOS_PER_SECOND)), nanos);

    BoolExpr typeError =
        ctx.mkOr(ctx.mkNot(typeSystem.isInt(secondsVal)), ctx.mkNot(typeSystem.isInt(nanosVal)));
    BoolExpr nanosOutOfRange =
        ctx.mkOr(
            ctx.mkLt(nanos, ctx.mkInt(minNanos)),
            ctx.mkGe(nanos, ctx.mkInt(CelZ3TypeSystem.NANOS_PER_SECOND)));

    Expr<?> result =
        typeSystem.withRuntimeError(
            valueFactory.create(seconds, nanos, totalNanos), typeError, nanosOutOfRange);
    return TranslatedValue.propagateStrict(ctx, typeSystem, result, celExpr, entryTvs);
  }

  private TranslatedValue translateAnyWktStruct(
      CelExpr celExpr, CelExpr.CelStruct createStruct, CelAbstractSyntaxTree ast) {
    List<TranslatedValue> entryTvs = new ArrayList<>();
    Expr<?> typeUrlVal =
        resolveStructFieldValue(
            createStruct,
            typeSystem.mkString(""),
            ast,
            entryTvs,
            TYPE_URL_FIELD,
            TYPE_URL_JSON_FIELD);
    Expr<?> valueVal =
        resolveStructFieldValue(createStruct, typeSystem.mkBytes(""), ast, entryTvs, VALUE_FIELD);

    SeqExpr<CharSort> typeUrlStr = (SeqExpr<CharSort>) typeSystem.getString(typeUrlVal);
    SeqExpr<CharSort> slash = ctx.mkString("/");
    BoolExpr shouldUnpack =
        ctx.mkAnd(
            typeSystem.isString(typeUrlVal),
            typeSystem.isBytes(valueVal),
            ctx.mkContains(typeUrlStr, slash),
            ctx.mkNot(ctx.mkSuffixOf(slash, typeUrlStr)));

    Expr<?> unpacked = ctx.mkFreshConst(ANY_UNPACK_PREFIX, typeSystem.celValueSort());
    context.addConstraint(
        ctx.mkAnd(
            typeConstraintGenerator.createTypeConstraintForType(
                unpacked, SimpleType.ANY, shouldUnpack),
            ctx.mkNot(typeSystem.isUnknown(unpacked))));
    Expr<?> result = ctx.mkITE(shouldUnpack, unpacked, typeSystem.mkError());
    BoolExpr baseTaint =
        context.recordApproximation("unpacking google.protobuf.Any literals", shouldUnpack);
    return TranslatedValue.propagateStrict(ctx, typeSystem, result, celExpr, baseTaint, entryTvs);
  }

  private Expr<?> resolveStructFieldValue(
      CelExpr.CelStruct createStruct,
      Expr<?> defaultValue,
      CelAbstractSyntaxTree ast,
      List<TranslatedValue> entryTvs,
      String... fieldNames) {
    List<String> names = Arrays.asList(fieldNames);
    Expr<?> currentVal = defaultValue;
    for (CelExpr.CelStruct.Entry entryExpr : createStruct.entries()) {
      if (!names.contains(entryExpr.fieldKey())) {
        continue;
      }
      StructEntry entry = structTranslator.translateEntry(entryExpr, ast);
      entryTvs.add(entry.valueTv());
      currentVal = ctx.mkITE(entry.hasValue(), entry.value(), defaultValue);
    }
    return currentVal;
  }

  WktTranslator(
      CelZ3TranslationContext context,
      CelZ3StructTranslator structTranslator,
      FieldValidator fieldValidator,
      DefaultValues defaultValues) {
    this.context = context;
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.typeConstraintGenerator = context.typeConstraintGenerator();
    this.structTranslator = structTranslator;
    this.fieldValidator = fieldValidator;
    this.defaultValues = defaultValues;
  }
}
