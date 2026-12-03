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
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import com.microsoft.z3.FPExpr;
import com.microsoft.z3.IntExpr;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.internal.ProtoTimeUtils;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypes;
import dev.cel.common.types.EnumType;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.NullableType;
import dev.cel.common.types.SimpleType;
import dev.cel.verifier.CelZ3SelectTranslator.FieldAccess;
import dev.cel.verifier.CelZ3StructTranslator.StructEntry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Translates CEL literals of protobuf well-known types to Z3. */
final class CelZ3WktTranslator {
  private static final String VALUE_FIELD = "value";
  private static final String SECONDS_FIELD = "seconds";
  private static final String NANOS_FIELD = "nanos";
  private static final long MAX_UINT32 = 0xFFFFFFFFL;

  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final CelZ3TypeConstraintGenerator typeConstraintGenerator;
  private final CelZ3StructTranslator structTranslator;
  private final CelZ3DefaultValues defaultValues;

  static boolean isJsonWkt(String messageName) {
    return messageName.equals(CelTypes.VALUE_MESSAGE)
        || messageName.equals(CelTypes.LIST_VALUE_MESSAGE)
        || messageName.equals(CelTypes.STRUCT_MESSAGE);
  }

  // Concretize JSON WKT unwrapping directly into native Z3 primitives to avoid
  // sort incompatibilities (Message == String) and solver performance penalties (quantifiers).
  TranslatedValue translateJsonWktStruct(
      CelExpr celExpr, CelExpr.CelStruct createStruct, CelAbstractSyntaxTree ast) {
    Expr<?> fallback;
    if (createStruct.messageName().equals(CelTypes.VALUE_MESSAGE)) {
      fallback = typeSystem.mkNull();
    } else if (createStruct.messageName().equals(CelTypes.LIST_VALUE_MESSAGE)) {
      fallback = defaultValues.getDefaultValueForType(ListType.create(SimpleType.DYN));
    } else {
      fallback =
          defaultValues.getDefaultValueForType(MapType.create(SimpleType.STRING, SimpleType.DYN));
    }

    ImmutableList<CelExpr.CelStruct.Entry> entries = createStruct.entries();
    List<TranslatedValue> elementsTv = new ArrayList<>();
    Map<String, FieldAccess> fields = new HashMap<>();
    Map<String, IntExpr> fieldOrder = new HashMap<>();
    Map<String, TranslatedValue> invalidFields = new LinkedHashMap<>();
    for (int i = 0; i < entries.size(); i++) {
      CelExpr.CelStruct.Entry entryAst = entries.get(i);
      StructEntry entry = structTranslator.translateEntry(entryAst, ast);
      elementsTv.add(entry.valueTv);

      CelType fieldType = structTranslator.findFieldType(createStruct.messageName(), entryAst, ast);
      BoolExpr isValid = structTranslator.fieldKindConstraint(fieldType, entry.value);
      structTranslator.recordFieldValidity(invalidFields, entryAst.fieldKey(), isValid, entry);

      Expr<?> unwrappedVal = fieldType instanceof EnumType ? typeSystem.mkNull() : entry.value;
      String key = entryAst.fieldKey();
      FieldAccess prev = fields.put(key, new FieldAccess(entry.hasValue, unwrappedVal));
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

  TranslatedValue translateWrapperWktStruct(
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
            VALUE_FIELD,
            defaultValues.getDefaultValueForType(targetType),
            ast,
            entryTvs);
    BoolExpr validValue =
        typeConstraintGenerator.createTypeConstraintForType(currentVal, targetType);
    if (typeName.equals(CelTypes.INT32_WRAPPER_MESSAGE)) {
      IntExpr intVal = typeSystem.getInt(currentVal);
      validValue =
          ctx.mkAnd(
              validValue,
              ctx.mkGe(intVal, ctx.mkInt(Integer.MIN_VALUE)),
              ctx.mkLe(intVal, ctx.mkInt(Integer.MAX_VALUE)));
    } else if (typeName.equals(CelTypes.UINT32_WRAPPER_MESSAGE)) {
      IntExpr uintVal = typeSystem.getUint(currentVal);
      validValue =
          ctx.mkAnd(
              validValue,
              ctx.mkGe(uintVal, ctx.mkInt(0)),
              ctx.mkLe(uintVal, ctx.mkInt(MAX_UINT32)));
    } else if (typeName.equals(CelTypes.FLOAT_WRAPPER_MESSAGE)) {
      FPExpr doubleVal = typeSystem.getDouble(currentVal);
      FPExpr narrowedFloat =
          ctx.mkFPToFP(ctx.mkFPRoundNearestTiesToEven(), doubleVal, ctx.mkFPSortSingle());
      FPExpr widenedDouble =
          ctx.mkFPToFP(ctx.mkFPRoundNearestTiesToEven(), narrowedFloat, ctx.mkFPSortDouble());
      currentVal = typeSystem.wrapDouble(widenedDouble);
    }
    currentVal = typeSystem.withRuntimeError(currentVal, ctx.mkNot(validValue));
    return TranslatedValue.propagateStrict(ctx, typeSystem, currentVal, celExpr, entryTvs);
  }

  @FunctionalInterface
  private interface TimeWktValueFactory {
    Expr<?> create(IntExpr seconds, IntExpr nanos, IntExpr totalNanos);
  }

  TranslatedValue translateTimestampWktStruct(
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

  TranslatedValue translateDurationWktStruct(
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
        resolveStructFieldValue(createStruct, SECONDS_FIELD, typeSystem.mkInt(0), ast, entryTvs);
    Expr<?> nanosVal =
        resolveStructFieldValue(createStruct, NANOS_FIELD, typeSystem.mkInt(0), ast, entryTvs);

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

  private Expr<?> resolveStructFieldValue(
      CelExpr.CelStruct createStruct,
      String fieldName,
      Expr<?> defaultValue,
      CelAbstractSyntaxTree ast,
      List<TranslatedValue> entryTvs) {
    Expr<?> currentVal = defaultValue;
    for (CelExpr.CelStruct.Entry entryAst : createStruct.entries()) {
      if (!entryAst.fieldKey().equals(fieldName)) {
        continue;
      }
      StructEntry entry = structTranslator.translateEntry(entryAst, ast);
      entryTvs.add(entry.valueTv);
      currentVal = ctx.mkITE(entry.hasValue, entry.value, defaultValue);
    }
    return currentVal;
  }

  CelZ3WktTranslator(
      CelZ3TranslationContext context,
      CelZ3StructTranslator structTranslator,
      CelZ3DefaultValues defaultValues) {
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.typeConstraintGenerator = context.typeConstraintGenerator();
    this.structTranslator = structTranslator;
    this.defaultValues = defaultValues;
  }
}
