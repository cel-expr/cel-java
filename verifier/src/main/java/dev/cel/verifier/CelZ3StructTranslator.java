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

import static dev.cel.verifier.CelZ3WktTranslator.isJsonWkt;

import com.microsoft.z3.ArrayExpr;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import com.microsoft.z3.SeqExpr;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypeProvider;
import dev.cel.common.types.CelTypes;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.ProtoMessageType;
import dev.cel.common.types.SimpleType;
import dev.cel.common.types.StructType;
import dev.cel.common.types.StructTypeReference;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import org.jspecify.annotations.Nullable;

/** Translates CEL message construction to Z3. */
@SuppressWarnings({"unchecked", "rawtypes"}) // Z3 Java API uses raw types.
final class CelZ3StructTranslator {
  private static final String MSG_REF_PREFIX = "!msg_ref";

  private final CelZ3TranslationContext context;
  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final CelZ3TypeConstraintGenerator typeConstraintGenerator;
  private final CelTypeProvider typeProvider;
  private final BiFunction<CelExpr, CelAbstractSyntaxTree, TranslatedValue> exprTranslator;
  private final CelZ3DefaultValues defaultValues;
  private final CelZ3WktTranslator wktTranslator;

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

    // Bypass SMT when the struct is empty (return the cached SMT default pointer)
    if (createStruct.entries().isEmpty()) {
      return TranslatedValue.create(
          defaultValues.getDefaultValueForType(
              StructTypeReference.create(createStruct.messageName())),
          celExpr,
          typeSystem,
          ctx.mkFalse());
    }

    Expr<?> msgRef = typeSystem.mkMessageRefConst(MSG_REF_PREFIX);

    // Initialize the values array with Unknown. Missing fields, explicit primitive defaults and
    // empty repeated or map fields all bypass the store and fall back to this Unknown base.
    // However, their msgPresence will evaluate to false, allowing translateSelect to properly
    // return the default value.
    ArrayExpr msgValues = ctx.mkConstArray(ctx.getStringSort(), typeSystem.mkUnknown());
    ArrayExpr msgPresence = ctx.mkConstArray(ctx.getStringSort(), ctx.mkFalse());

    List<TranslatedValue> elementsTv = new ArrayList<>();
    Map<String, TranslatedValue> invalidFields = new LinkedHashMap<>();
    Set<String> fields = new HashSet<>();

    for (CelExpr.CelStruct.Entry entryAst : createStruct.entries()) {
      Expr<?> key = ctx.mkString(entryAst.fieldKey());
      StructEntry entry = translateEntry(entryAst, ast);
      TranslatedValue valueTv = entry.valueTv;

      CelType fieldType = findFieldType(createStruct.messageName(), entryAst, ast);
      BoolExpr isValid = fieldKindConstraint(fieldType, entry.value);
      recordFieldValidity(invalidFields, entryAst.fieldKey(), isValid, entry);

      // Canonicalization Trick:
      //
      // We avoid storing explicit default values (e.g. `single_int32: 0`)
      // in `msgValues`, leaving them as `Unknown` (identical to missing fields).
      // This structurally aligns defaults with missing fields, allowing Z3's native array equality
      // (`msg1 == msg2`) to work without using quantifiers (which avoids MBQI loops).
      // Because proto3 singular primitives do not have field presence, we also skip setting
      // `msgPresence`.
      BoolExpr isUnset = ctx.mkFalse();
      if (fieldType.kind().isPrimitive()) {
        isUnset = ctx.mkEq(entry.value, defaultValues.getDefaultValueForType(fieldType));
      } else if (isValid != null) {
        // Empty repeated and map fields are unset too.
        boolean isList = fieldType.kind() == CelKind.LIST;
        SeqExpr<?> elements =
            isList
                ? typeSystem.getSeq(typeSystem.getListRef(entry.value))
                : typeSystem.getMapKeys(typeSystem.getMapRef(entry.value));
        BoolExpr isEmpty = ctx.mkAnd(isValid, ctx.mkEq(ctx.mkLength(elements), ctx.mkInt(0)));
        isUnset = isEmpty;
        // A google.protobuf.ListValue or Struct field has the same type, but is set even if empty,
        // so either may hold.
        if (fieldType.equals(ListType.create(SimpleType.DYN))
            || fieldType.equals(MapType.create(SimpleType.STRING, SimpleType.DYN))) {
          valueTv =
              valueTv.withApproximation(
                  context.recordApproximation(
                      "whether empty `list(dyn)` and `map(string, dyn)` fields are set",
                      CelZ3Exprs.mkAndFlattened(ctx, entry.hasValue, isEmpty)));
          isUnset =
              ctx.mkAnd(
                  isEmpty,
                  ctx.mkBoolConst(
                      "!unset_" + createStruct.messageName() + "." + entryAst.fieldKey()));
        }
      }
      elementsTv.add(valueTv);

      BoolExpr shouldBypass = ctx.mkOr(ctx.mkNot(entry.hasValue), isUnset);
      boolean isRepeatedEntry = !fields.add(entryAst.fieldKey());

      msgValues =
          (ArrayExpr)
              ctx.mkITE(
                  shouldBypass,
                  isRepeatedEntry ? ctx.mkStore(msgValues, key, typeSystem.mkUnknown()) : msgValues,
                  ctx.mkStore(msgValues, key, entry.value));

      msgPresence =
          (ArrayExpr)
              ctx.mkITE(
                  shouldBypass,
                  isRepeatedEntry ? ctx.mkStore(msgPresence, key, ctx.mkFalse()) : msgPresence,
                  ctx.mkStore(msgPresence, key, ctx.mkTrue()));
    }

    context.addConstraint(
        ctx.mkEq(typeSystem.getMsgTypeName(msgRef), ctx.mkString(createStruct.messageName())));
    context.addConstraint(ctx.mkEq(typeSystem.getMsgValues(msgRef), msgValues));
    context.addConstraint(ctx.mkEq(typeSystem.getMsgPresence(msgRef), msgPresence));

    elementsTv.addAll(invalidFields.values());
    return TranslatedValue.propagateStrict(
        ctx, typeSystem, typeSystem.wrapMessage(msgRef), celExpr, elementsTv);
  }

  static final class StructEntry {
    final TranslatedValue valueTv;
    final BoolExpr hasValue;
    final Expr<?> value;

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
    TranslatedValue checkedTv =
        TranslatedValue.create(checkedValue, entry.value(), typeSystem, valueTv.isApproximate());
    Expr<?> optRef = typeSystem.getOptionalRef(checkedValue);
    return new StructEntry(
        checkedTv,
        ctx.mkAnd(isOptional, typeSystem.optHasValue(optRef)),
        typeSystem.getOptionalValue(optRef));
  }

  CelType findFieldType(
      String messageName, CelExpr.CelStruct.Entry entry, CelAbstractSyntaxTree ast) {
    String fieldKey = entry.fieldKey();
    return typeProvider
        .findType(messageName)
        .filter(t -> t instanceof StructType)
        .map(t -> (StructType) t)
        .flatMap(t -> {
          Optional<CelType> field = t.findField(fieldKey).map(StructType.Field::type);
          if (field.isPresent() || !(t instanceof ProtoMessageType)) {
            return field;
          }
          return ((ProtoMessageType) t)
              .findExtension(fieldKey)
              .map(ProtoMessageType.Extension::type);
        })
        .orElseGet(() -> extractAstTypeOrDefault(ast, entry.value().id()));
  }

  @Nullable BoolExpr fieldKindConstraint(CelType fieldType, Expr<?> val) {
    if (fieldType.kind().isPrimitive()) {
      return typeConstraintGenerator.createTypeConstraintForType(val, fieldType);
    }
    if (fieldType.kind() == CelKind.LIST) {
      return typeSystem.isList(val);
    }
    if (fieldType.kind() == CelKind.MAP) {
      return typeSystem.isMap(val);
    }
    return null;
  }

  void recordFieldValidity(
      Map<String, TranslatedValue> invalidFields,
      String fieldKey,
      @Nullable BoolExpr isValid,
      StructEntry entry) {
    if (isValid != null) {
      invalidFields.put(
          fieldKey,
          TranslatedValue.create(
              typeSystem.withRuntimeError(
                  typeSystem.mkNull(),
                  CelZ3Exprs.mkAndFlattened(ctx, entry.hasValue, ctx.mkNot(isValid))),
              typeSystem,
              entry.valueTv.isApproximate()));
    }
  }

  static CelType extractAstTypeOrDefault(CelAbstractSyntaxTree ast, long id) {
    return ast.getType(id).orElse(SimpleType.DYN);
  }

  private TranslatedValue translateExpr(CelExpr expr, CelAbstractSyntaxTree ast) {
    return exprTranslator.apply(expr, ast);
  }

  CelZ3StructTranslator(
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
    this.wktTranslator = new CelZ3WktTranslator(context, this, defaultValues);
  }
}
