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

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.collect.ImmutableList.toImmutableList;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.OneofDescriptor;
import com.microsoft.z3.ArrayExpr;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.BoolSort;
import com.microsoft.z3.CharSort;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import com.microsoft.z3.FuncDecl;
import com.microsoft.z3.IntExpr;
import com.microsoft.z3.SeqExpr;
import com.microsoft.z3.Sort;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.ast.CelExpr.ExprKind;
import dev.cel.common.internal.CelDescriptorPool;
import dev.cel.common.internal.ProtoTimeUtils;
import dev.cel.common.internal.WellKnownProto;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypeProvider;
import dev.cel.common.types.CelTypes;
import dev.cel.common.types.EnumType;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.NullableType;
import dev.cel.common.types.OptionalType;
import dev.cel.common.types.ProtoMessageType;
import dev.cel.common.types.SimpleType;
import dev.cel.common.types.StructType;
import dev.cel.common.types.StructTypeReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;
import org.jspecify.annotations.Nullable;

/** Translates CEL message construction and field selection to Z3. */
@SuppressWarnings({"unchecked", "rawtypes"}) // Z3 Java API uses raw types.
final class CelZ3StructTranslator {
  private static final String MSG_REF_PREFIX = "!msg_ref";
  private static final String EMPTY_MSG_REF_PREFIX = "!empty_msg_ref_";
  private static final String EMPTY_LIST_PREFIX = "!empty_list";
  private static final String EMPTY_MAP_PREFIX = "!empty_map";
  private static final String REBUILT_LIST_PREFIX = "!rebuilt_list";
  private static final String REBUILT_MAP_PREFIX = "!rebuilt_map";
  private static final ListType DYN_LIST = ListType.create(SimpleType.DYN);
  private static final MapType STRING_DYN_MAP = MapType.create(SimpleType.STRING, SimpleType.DYN);
  private static final EnumType NULL_VALUE_ENUM =
      EnumType.create("google.protobuf.NullValue", ImmutableMap.of());
  private static final ImmutableMap<String, CelType> JSON_WKT_FIELD_TYPES =
      ImmutableMap.<String, CelType>builder()
          .put("fields", STRING_DYN_MAP)
          .put("values", DYN_LIST)
          .put("null_value", NULL_VALUE_ENUM)
          .put("nullValue", NULL_VALUE_ENUM)
          .put("number_value", SimpleType.DOUBLE)
          .put("numberValue", SimpleType.DOUBLE)
          .put("string_value", SimpleType.STRING)
          .put("stringValue", SimpleType.STRING)
          .put("bool_value", SimpleType.BOOL)
          .put("boolValue", SimpleType.BOOL)
          .put("struct_value", STRING_DYN_MAP)
          .put("structValue", STRING_DYN_MAP)
          .put("list_value", DYN_LIST)
          .put("listValue", DYN_LIST)
          .buildOrThrow();
  private static final ImmutableSet<String> JSON_CONVERTIBLE_MESSAGES =
      ImmutableSet.of(
          CelTypes.VALUE_MESSAGE,
          CelTypes.LIST_VALUE_MESSAGE,
          CelTypes.STRUCT_MESSAGE,
          WellKnownProto.EMPTY.typeName(),
          WellKnownProto.FIELD_MASK.typeName());
  private static final String VALUE_FIELD = "value";
  private static final String SECONDS_FIELD = "seconds";
  private static final String NANOS_FIELD = "nanos";
  private static final long MAX_UINT32 = 0xFFFFFFFFL;
  private static final String MISSING_DESCRIPTOR_WIDTH_REASON =
      "numeric field widths and closed enums without protobuf descriptors";

  private enum FieldRule {
    NONE,
    INT32,
    UINT32,
    FLOAT,
    CLOSED_ENUM
  }

  private static final ImmutableMap<String, FieldRule> WRAPPER_RULES =
      ImmutableMap.of(
          CelTypes.INT32_WRAPPER_MESSAGE, FieldRule.INT32,
          CelTypes.UINT32_WRAPPER_MESSAGE, FieldRule.UINT32,
          CelTypes.FLOAT_WRAPPER_MESSAGE, FieldRule.FLOAT);

  private final CelZ3TranslationContext context;
  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final CelZ3TypeConstraintGenerator typeConstraintGenerator;
  private final CelTypeProvider typeProvider;
  private final CelDescriptorPool descriptorPool;
  private final BiFunction<CelExpr, CelAbstractSyntaxTree, TranslatedValue> exprTranslator;
  private final Map<String, Expr<?>> emptyMessageCache;
  private final Map<ImmutableList<String>, BoolExpr> schemaConsts;
  private final Map<ImmutableList<String>, FuncDecl<BoolSort>> enumPredicates;
  private @Nullable Expr<?> emptyListCache;
  private @Nullable Expr<?> emptyMapCache;

  TranslatedValue translateStruct(CelExpr celExpr, CelAbstractSyntaxTree ast) {
    CelExpr.CelStruct createStruct = celExpr.struct();
    if (isJsonWkt(createStruct.messageName())) {
      return translateJsonWktStruct(celExpr, createStruct, ast);
    }
    if (CelTypes.isWrapperType(createStruct.messageName())) {
      return translateWrapperWktStruct(celExpr, createStruct, ast);
    }
    if (createStruct.messageName().equals(CelTypes.TIMESTAMP_MESSAGE)) {
      return translateTimestampWktStruct(celExpr, createStruct, ast);
    }
    if (createStruct.messageName().equals(CelTypes.DURATION_MESSAGE)) {
      return translateDurationWktStruct(celExpr, createStruct, ast);
    }
    if (createStruct.messageName().equals(CelTypes.ANY_MESSAGE)) {
      return translateAnyWktStruct(celExpr, createStruct, ast);
    }

    // Bypass SMT when the struct is empty (return the cached SMT default pointer)
    if (createStruct.entries().isEmpty()) {
      return TranslatedValue.create(
          getDefaultValueForType(StructTypeReference.create(createStruct.messageName())),
          celExpr,
          typeSystem,
          ctx.mkFalse());
    }

    Expr<?> msgRef = typeSystem.mkMessageRefConst(MSG_REF_PREFIX);
    ArrayExpr msgValues = ctx.mkConstArray(ctx.getStringSort(), typeSystem.mkUnknown());
    ArrayExpr msgPresence = ctx.mkConstArray(ctx.getStringSort(), ctx.mkFalse());

    ImmutableList<CelExpr.CelStruct.Entry> entries = createStruct.entries();
    StructType structType = findStructType(createStruct.messageName());
    ProtoMessageType protoType =
        structType instanceof ProtoMessageType ? (ProtoMessageType) structType : null;
    Descriptor descriptor =
        protoType != null
            ? descriptorPool.findDescriptor(createStruct.messageName()).orElse(null)
            : null;

    List<TranslatedValue> elementsTv = new ArrayList<>();
    Map<String, TranslatedValue> invalidFields = new LinkedHashMap<>();
    Map<String, @Nullable FieldDescriptor> resolvedFields = new LinkedHashMap<>();
    Map<String, BoolExpr> oneofLastHasValue = new HashMap<>();
    Map<String, IntExpr> oneofOrder = new HashMap<>();
    Map<String, BoolExpr> oneofActive = new HashMap<>();
    List<BoolExpr> unmodeledPresence = new ArrayList<>();

    for (int i = 0; i < entries.size(); i++) {
      CelExpr.CelStruct.Entry entryAst = entries.get(i);
      String fieldKey = entryAst.fieldKey();
      Expr<?> key = ctx.mkString(fieldKey);
      StructEntry entry = translateEntry(entryAst, ast);

      CelType declaredFieldType = findDeclaredFieldType(structType, fieldKey);
      CelType fallbackType = fallbackFieldType(entryAst, ast);
      FieldDescriptor fd =
          descriptor != null
              ? findFieldDescriptor(descriptor, protoType, fieldKey).orElse(null)
              : null;
      ImmutableList<String> schemaKey = ImmutableList.of(createStruct.messageName(), fieldKey);
      FieldValidation validation;
      // Leave unset implicit-presence defaults and null message/wrapper fields at Unknown so Z3
      // compares messages structurally without quantifiers.
      BoolExpr isUnset = ctx.mkFalse();
      if (declaredFieldType == null
          && (!fallbackType.kind().isPrimitive()
              || isNullUnsetField(fallbackType)
              || fallbackType.equals(SimpleType.INT))) {
        isUnset = (BoolExpr) ctx.mkFreshConst("!unset", ctx.getBoolSort());
        validation =
            new FieldValidation(
                ctx.mkFreshConst("!field", typeSystem.celValueSort()),
                (BoolExpr) ctx.mkFreshConst("!valid", ctx.getBoolSort()),
                context.recordApproximation(
                    "whether default field values are set without protobuf descriptors",
                    entry.hasValue));
      } else {
        CelType fieldType = declaredFieldType != null ? declaredFieldType : fallbackType;
        validation =
            validateFieldValue(
                fieldType, fd, schemaKey, entry.value, entryAst.value(), entry.hasValue, ast);
        if (isNullUnsetField(fieldType)) {
          isUnset = ctx.mkEq(validation.value, typeSystem.mkNull());
        } else if ((fieldType.kind().isPrimitive()
                || fieldType.kind() == CelKind.LIST
                || fieldType.kind() == CelKind.MAP)
            && (fd == null || !fd.hasPresence())) {
          BoolExpr isDefault =
              defaultValueCondition(fieldType, validation.value, validation.isValid);
          if (fd == null) {
            unmodeledPresence.add(CelZ3Exprs.mkAndFlattened(ctx, entry.hasValue, isDefault));
            isUnset = ctx.mkAnd(isDefault, schemaConst(schemaKey, "unset"));
          } else {
            isUnset = isDefault;
          }
        }
      }
      Expr<?> fieldValue = validation.value;
      recordFieldValidity(invalidFields, fieldKey, validation, entry);
      elementsTv.add(entry.valueTv);

      BoolExpr shouldBypass = ctx.mkOr(ctx.mkNot(entry.hasValue), isUnset);
      boolean isRepeatedEntry = resolvedFields.containsKey(fieldKey);
      resolvedFields.put(fieldKey, fd);

      msgValues =
          (ArrayExpr)
              ctx.mkITE(
                  shouldBypass,
                  isRepeatedEntry ? ctx.mkStore(msgValues, key, typeSystem.mkUnknown()) : msgValues,
                  ctx.mkStore(msgValues, key, fieldValue));

      msgPresence =
          (ArrayExpr)
              ctx.mkITE(
                  shouldBypass,
                  isRepeatedEntry ? ctx.mkStore(msgPresence, key, ctx.mkFalse()) : msgPresence,
                  ctx.mkStore(msgPresence, key, ctx.mkTrue()));

      recordInsertionOrder(oneofLastHasValue, oneofOrder, fieldKey, entry.hasValue, i);
      oneofActive.put(fieldKey, ctx.mkNot(shouldBypass));
    }

    List<BoolExpr> unknownPairs = new ArrayList<>();
    for (String fieldKey : resolvedFields.keySet()) {
      FieldDescriptor fieldFd = resolvedFields.get(fieldKey);
      OneofDescriptor fieldOneof = fieldFd != null ? fieldFd.getRealContainingOneof() : null;
      List<BoolExpr> overriddenBy = new ArrayList<>();
      for (String other : resolvedFields.keySet()) {
        if (other.equals(fieldKey)) {
          continue;
        }
        FieldDescriptor otherFd = resolvedFields.get(other);
        BoolExpr laterOther =
            ctx.mkAnd(
                oneofActive.get(other), ctx.mkGt(oneofOrder.get(other), oneofOrder.get(fieldKey)));
        if (fieldFd == null || otherFd == null) {
          unknownPairs.add(ctx.mkAnd(oneofActive.get(fieldKey), laterOther));
          overriddenBy.add(
              ctx.mkAnd(laterOther, sameOneofConst(createStruct.messageName(), fieldKey, other)));
        } else if (fieldOneof != null && fieldOneof.equals(otherFd.getRealContainingOneof())) {
          overriddenBy.add(laterOther);
        }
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
    BoolExpr baseTaint =
        CelZ3Exprs.mkOrFlattened(
            ctx,
            context.recordApproximation(
                "whether default field values are set without protobuf descriptors",
                CelZ3Exprs.mkOrFlattened(ctx, unmodeledPresence)),
            context.recordApproximation(
                "whether fields share a oneof without protobuf descriptors",
                CelZ3Exprs.mkOrFlattened(ctx, unknownPairs)));

    context.addConstraint(
        ctx.mkEq(typeSystem.getMsgTypeName(msgRef), ctx.mkString(createStruct.messageName())));
    context.addConstraint(ctx.mkEq(typeSystem.getMsgValues(msgRef), msgValues));
    context.addConstraint(ctx.mkEq(typeSystem.getMsgPresence(msgRef), msgPresence));

    elementsTv.addAll(invalidFields.values());
    return TranslatedValue.propagateStrict(
        ctx, typeSystem, typeSystem.wrapMessage(msgRef), celExpr, baseTaint, elementsTv);
  }

  private static boolean isNullUnsetField(CelType fieldType) {
    return fieldType instanceof NullableType
        || fieldType.kind() == CelKind.STRUCT
        || fieldType.kind() == CelKind.TIMESTAMP
        || fieldType.kind() == CelKind.DURATION;
  }

  private BoolExpr defaultValueCondition(CelType fieldType, Expr<?> val, BoolExpr isValid) {
    if (fieldType.kind().isPrimitive()) {
      return ctx.mkEq(val, getDefaultValueForType(fieldType));
    }
    SeqExpr<?> elements =
        fieldType.kind() == CelKind.LIST
            ? typeSystem.getSeq(typeSystem.getListRef(val))
            : typeSystem.getMapKeys(typeSystem.getMapRef(val));
    return ctx.mkAnd(isValid, ctx.mkEq(ctx.mkLength(elements), ctx.mkInt(0)));
  }

  private @Nullable StructType findStructType(String messageName) {
    CelType type = typeProvider.findType(messageName).orElse(null);
    return type instanceof StructType ? (StructType) type : null;
  }

  private BoolExpr sameOneofConst(String messageName, String first, String second) {
    return schemaConst(
        first.compareTo(second) <= 0
            ? ImmutableList.of(messageName, first, second)
            : ImmutableList.of(messageName, second, first),
        "same_oneof");
  }

  private BoolExpr closedEnumValidConst(FieldDescriptor fd) {
    return schemaConst(ImmutableList.of(fd.getFullName()), "closed_enum_valid");
  }

  private static @Nullable ImmutableList<String> childSchemaKey(
      @Nullable ImmutableList<String> schemaKey, String child) {
    return schemaKey == null
        ? null
        : ImmutableList.<String>builder().addAll(schemaKey).add(child).build();
  }

  private BoolExpr schemaConst(ImmutableList<String> schemaKey, String kind) {
    ImmutableList<String> key = ImmutableList.<String>builder().add(kind).addAll(schemaKey).build();
    return schemaConsts.computeIfAbsent(
        key, ignored -> (BoolExpr) ctx.mkFreshConst("!" + kind, ctx.getBoolSort()));
  }

  private BoolExpr enumValidPred(ImmutableList<String> schemaKey, Expr<?> val) {
    FuncDecl<BoolSort> pred =
        enumPredicates.computeIfAbsent(
            schemaKey,
            ignored ->
                ctx.mkFreshFuncDecl(
                    "!valid_closed_enum", new Sort[] {ctx.getIntSort()}, ctx.getBoolSort()));
    return (BoolExpr) pred.apply(typeSystem.getInt(val));
  }

  private Optional<FieldDescriptor> findFieldDescriptor(
      Descriptor descriptor, ProtoMessageType protoType, String fieldKey) {
    if (protoType.isJsonName(fieldKey)) {
      return descriptor.getFields().stream()
          .filter(fd -> fd.getJsonName().equals(fieldKey))
          .findFirst();
    }
    FieldDescriptor fd = descriptor.findFieldByName(fieldKey);
    return fd != null
        ? Optional.of(fd)
        : descriptorPool.findExtensionDescriptor(descriptor, fieldKey);
  }

  private void recordInsertionOrder(
      Map<String, BoolExpr> lastHasValue,
      Map<String, IntExpr> fieldOrder,
      String key,
      BoolExpr hasValue,
      int index) {
    BoolExpr prevHasValue = lastHasValue.put(key, hasValue);
    fieldOrder.put(
        key,
        prevHasValue == null
            ? ctx.mkInt(index)
            : (IntExpr) ctx.mkITE(prevHasValue, fieldOrder.get(key), ctx.mkInt(index)));
  }

  private static final class StructEntry {
    private final TranslatedValue valueTv;
    private final BoolExpr hasValue;
    private final Expr<?> value;

    private StructEntry(TranslatedValue valueTv, BoolExpr hasValue, Expr<?> value) {
      this.valueTv = valueTv;
      this.hasValue = hasValue;
      this.value = value;
    }
  }

  private StructEntry translateEntry(CelExpr.CelStruct.Entry entry, CelAbstractSyntaxTree ast) {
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

  private static @Nullable CelType findDeclaredFieldType(
      @Nullable StructType structType, String fieldKey) {
    if (structType == null) {
      return null;
    }
    CelType field = structType.findField(fieldKey).map(StructType.Field::type).orElse(null);
    if (field != null || !(structType instanceof ProtoMessageType)) {
      return field;
    }
    return ((ProtoMessageType) structType)
        .findExtension(fieldKey)
        .map(ProtoMessageType.Extension::type)
        .orElse(null);
  }

  private static CelType fallbackFieldType(
      CelExpr.CelStruct.Entry entry, CelAbstractSyntaxTree ast) {
    CelType type = extractAstTypeOrDefault(ast, entry.value().id());
    return entry.optionalEntry() && type instanceof OptionalType ? type.parameters().get(0) : type;
  }

  private static final class FieldValidation {
    private final Expr<?> value;
    private final BoolExpr isValid;
    private final BoolExpr isApproximate;

    private FieldValidation(Expr<?> value, BoolExpr isValid, BoolExpr isApproximate) {
      this.value = value;
      this.isValid = isValid;
      this.isApproximate = isApproximate;
    }
  }

  private static boolean isGuaranteedValidWithoutPruning(CelType actualType, CelType targetType) {
    if (targetType.kind().isDyn()) {
      return actualType.kind().isPrimitive()
          || isGuaranteedValidWithoutPruning(actualType, DYN_LIST)
          || isGuaranteedValidWithoutPruning(actualType, STRING_DYN_MAP);
    }
    if (targetType instanceof NullableType) {
      return isGuaranteedValidWithoutPruning(actualType, ((NullableType) targetType).targetType());
    }
    if (targetType instanceof ListType) {
      return actualType instanceof ListType
          && isGuaranteedValidWithoutPruning(
              ((ListType) actualType).elemType(), ((ListType) targetType).elemType());
    }
    if (targetType instanceof MapType) {
      return actualType instanceof MapType
          && isGuaranteedValidWithoutPruning(
              ((MapType) actualType).keyType(), ((MapType) targetType).keyType())
          && isGuaranteedValidWithoutPruning(
              ((MapType) actualType).valueType(), ((MapType) targetType).valueType());
    }
    return actualType.equals(targetType);
  }

  private static @Nullable CelExpr unwrapDyn(@Nullable CelExpr expr, CelAbstractSyntaxTree ast) {
    while (expr != null
        && ast.getReference(expr.id())
            .map(ref -> ref.overloadIds().equals(ImmutableList.of("to_dyn")))
            .orElse(false)) {
      expr = expr.call().args().get(0);
    }
    return expr;
  }

  private CelType guaranteedType(Expr<?> val, @Nullable CelExpr valAst) {
    return valAst != null && valAst.getKind() == ExprKind.Kind.IDENT
        ? context
            .lookupSymbol(valAst.ident().name())
            .map(tv -> context.guaranteedType(tv.z3Expr()))
            .orElse(SimpleType.DYN)
        : context.guaranteedType(val);
  }

  private static FieldRule descriptorRule(FieldDescriptor fd) {
    switch (fd.getType()) {
      case INT32:
      case SINT32:
      case SFIXED32:
        return FieldRule.INT32;
      case UINT32:
      case FIXED32:
        return FieldRule.UINT32;
      case FLOAT:
        return FieldRule.FLOAT;
      case ENUM:
        return fd.legacyEnumFieldTreatedAsClosed() ? FieldRule.CLOSED_ENUM : FieldRule.INT32;
      case MESSAGE:
        return WRAPPER_RULES.getOrDefault(fd.getMessageType().getFullName(), FieldRule.NONE);
      default:
        return FieldRule.NONE;
    }
  }

  private static FieldRule effectiveRule(
      CelType type, @Nullable FieldDescriptor fd, @Nullable ImmutableList<String> schemaKey) {
    if (fd != null) {
      return descriptorRule(fd);
    }
    if (schemaKey == null) {
      return FieldRule.NONE;
    }
    switch (type.kind()) {
      case INT:
        return type instanceof EnumType ? FieldRule.CLOSED_ENUM : FieldRule.INT32;
      case UINT:
        return FieldRule.UINT32;
      case DOUBLE:
        return FieldRule.FLOAT;
      default:
        return FieldRule.NONE;
    }
  }

  private BoolExpr inWidthRange(FieldRule rule, Expr<?> val) {
    switch (rule) {
      case INT32:
      case CLOSED_ENUM:
        IntExpr intVal = typeSystem.getInt(val);
        return ctx.mkImplies(
            typeSystem.isInt(val),
            ctx.mkAnd(
                ctx.mkGe(intVal, ctx.mkInt(Integer.MIN_VALUE)),
                ctx.mkLe(intVal, ctx.mkInt(Integer.MAX_VALUE))));
      case UINT32:
        return ctx.mkImplies(
            typeSystem.isUint(val), ctx.mkLe(typeSystem.getUint(val), ctx.mkInt(MAX_UINT32)));
      case NONE:
      case FLOAT:
        throw new AssertionError(rule);
    }
    throw new AssertionError(rule);
  }

  private Expr<?> narrowToFloat(BoolExpr guard, Expr<?> val) {
    return typeSystem.wrapDouble(typeSystem.narrowToFloat(guard, typeSystem.getDouble(val)));
  }

  private Expr<?> narrowToFloatIfDouble(BoolExpr guard, Expr<?> val) {
    BoolExpr isDouble = typeSystem.isDouble(val);
    return ctx.mkITE(
        isDouble, narrowToFloat(CelZ3Exprs.mkAndFlattened(ctx, guard, isDouble), val), val);
  }

  private BoolExpr isKnownEnumValue(Expr<?> val, FieldDescriptor fd) {
    IntExpr intVal = typeSystem.getInt(val);
    return CelZ3Exprs.mkOrFlattened(
        ctx,
        fd.getEnumType().getValues().stream()
            .map(v -> ctx.mkEq(intVal, ctx.mkInt(v.getNumber())))
            .collect(toImmutableList()));
  }

  private FieldValidation validateFieldValue(
      CelType fieldType,
      @Nullable FieldDescriptor fd,
      @Nullable ImmutableList<String> schemaKey,
      Expr<?> val,
      @Nullable CelExpr valAst,
      BoolExpr guard,
      CelAbstractSyntaxTree ast) {
    if (fieldType.kind().isPrimitive() || isNullUnsetField(fieldType)) {
      return validateScalarOrNullUnsetField(fieldType, fd, schemaKey, val, guard);
    }
    if (fieldType instanceof ListType || fieldType instanceof MapType) {
      return validateContainerField(fieldType, fd, schemaKey, val, valAst, guard, ast);
    }
    return validateDynamicValue(
        val, valAst, guard, /* allowAnyMessage= */ fieldType.equals(SimpleType.ANY), ast);
  }

  private FieldValidation validateScalarOrNullUnsetField(
      CelType fieldType,
      @Nullable FieldDescriptor fd,
      @Nullable ImmutableList<String> schemaKey,
      Expr<?> val,
      BoolExpr guard) {
    BoolExpr typeConstraint = typeConstraintGenerator.createTypeConstraintForType(val, fieldType);
    BoolExpr baseValid =
        fieldType.kind().isPrimitive()
            ? typeConstraint
            : ctx.mkOr(typeSystem.isNull(val), typeConstraint);
    FieldValidation ruleResult =
        applyScalarFieldRule(fieldType, fd, schemaKey, val, guard, /* narrowFloats= */ true);
    return new FieldValidation(
        ruleResult.value, ctx.mkAnd(baseValid, ruleResult.isValid), ruleResult.isApproximate);
  }

  private FieldValidation applyScalarFieldRule(
      CelType fieldType,
      @Nullable FieldDescriptor fd,
      @Nullable ImmutableList<String> schemaKey,
      Expr<?> val,
      BoolExpr guard,
      boolean narrowFloats) {
    FieldRule rule = effectiveRule(fieldType, fd, schemaKey);
    switch (rule) {
      case INT32:
      case UINT32:
        {
          BoolExpr inRange = inWidthRange(rule, val);
          if (fd != null) {
            return new FieldValidation(val, inRange, /* isApproximate= */ ctx.mkFalse());
          }
          BoolExpr outOfRange = ctx.mkNot(inRange);
          return new FieldValidation(
              val,
              ctx.mkImplies(outOfRange, schemaConst(checkNotNull(schemaKey), "valid_width")),
              context.recordApproximation(
                  MISSING_DESCRIPTOR_WIDTH_REASON,
                  CelZ3Exprs.mkAndFlattened(ctx, guard, outOfRange)));
        }
      case FLOAT:
        {
          Expr<?> narrowed = narrowToFloatIfDouble(guard, val);
          if (fd != null) {
            return new FieldValidation(
                narrowFloats ? narrowed : val,
                narrowFloats ? ctx.mkTrue() : ctx.mkEq(val, narrowed),
                /* isApproximate= */ ctx.mkFalse());
          }
          BoolExpr losesPrecision = ctx.mkNot(ctx.mkEq(val, narrowed));
          BoolExpr isFloatField = schemaConst(checkNotNull(schemaKey), "is_float_field");
          return new FieldValidation(
              narrowFloats ? ctx.mkITE(isFloatField, narrowed, val) : val,
              narrowFloats ? ctx.mkTrue() : ctx.mkImplies(isFloatField, ctx.mkEq(val, narrowed)),
              context.recordApproximation(
                  MISSING_DESCRIPTOR_WIDTH_REASON,
                  CelZ3Exprs.mkAndFlattened(ctx, guard, losesPrecision)));
        }
      case CLOSED_ENUM:
        {
          BoolExpr inInt32 = inWidthRange(rule, val);
          BoolExpr validInt = ctx.mkAnd(typeSystem.isInt(val), inInt32);
          if (fd != null) {
            BoolExpr unknownEnum = ctx.mkNot(isKnownEnumValue(val, fd));
            return new FieldValidation(
                val,
                ctx.mkAnd(
                    inInt32,
                    ctx.mkImplies(ctx.mkAnd(validInt, unknownEnum), closedEnumValidConst(fd))),
                context.recordApproximation(
                    "unknown values for closed protobuf enum fields",
                    CelZ3Exprs.mkAndFlattened(ctx, guard, validInt, unknownEnum)));
          }
          return new FieldValidation(
              val,
              ctx.mkAnd(
                  inInt32, ctx.mkImplies(validInt, enumValidPred(checkNotNull(schemaKey), val))),
              context.recordApproximation(
                  MISSING_DESCRIPTOR_WIDTH_REASON,
                  CelZ3Exprs.mkAndFlattened(ctx, guard, validInt)));
        }
      case NONE:
        return new FieldValidation(
            val, /* isValid= */ ctx.mkTrue(), /* isApproximate= */ ctx.mkFalse());
    }
    throw new AssertionError(rule);
  }

  private FieldValidation validateDynamicValue(
      Expr<?> val,
      @Nullable CelExpr valAst,
      BoolExpr guard,
      boolean allowAnyMessage,
      CelAbstractSyntaxTree ast) {
    CelExpr unwrappedAst = unwrapDyn(valAst, ast);
    if (unwrappedAst != null) {
      if (unwrappedAst.getKind() == ExprKind.Kind.LIST) {
        return validateContainerField(
            DYN_LIST, /* fd= */ null, /* schemaKey= */ null, val, unwrappedAst, guard, ast);
      }
      if (unwrappedAst.getKind() == ExprKind.Kind.MAP) {
        return validateContainerField(
            STRING_DYN_MAP, /* fd= */ null, /* schemaKey= */ null, val, unwrappedAst, guard, ast);
      }
    }
    CelType guaranteed = guaranteedType(val, unwrappedAst);
    if (isGuaranteedValidWithoutPruning(guaranteed, SimpleType.DYN)) {
      return new FieldValidation(
          val, /* isValid= */ ctx.mkTrue(), /* isApproximate= */ ctx.mkFalse());
    }
    String messageName =
        unwrappedAst != null && unwrappedAst.getKind() == ExprKind.Kind.STRUCT
            ? unwrappedAst.struct().messageName()
            : guaranteed.kind() == CelKind.STRUCT ? guaranteed.name() : null;
    // Well-known types such as wrappers, Timestamp and Any are not messages at runtime.
    if (messageName != null
        && (JSON_CONVERTIBLE_MESSAGES.contains(messageName)
            || !CelTypes.isWellKnownType(messageName))) {
      return new FieldValidation(
          val,
          ctx.mkBool(allowAnyMessage || JSON_CONVERTIBLE_MESSAGES.contains(messageName)),
          /* isApproximate= */ ctx.mkFalse());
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

  private FieldValidation validateContainerField(
      CelType containerType,
      @Nullable FieldDescriptor fd,
      @Nullable ImmutableList<String> schemaKey,
      Expr<?> val,
      @Nullable CelExpr valAst,
      BoolExpr guard,
      CelAbstractSyntaxTree ast) {
    boolean isMap = containerType instanceof MapType;
    BoolExpr isContainer = isMap ? typeSystem.isMap(val) : typeSystem.isList(val);
    CelType keyType = isMap ? ((MapType) containerType).keyType() : null;
    CelType elemType =
        isMap ? ((MapType) containerType).valueType() : ((ListType) containerType).elemType();
    Descriptor mapEntry = isMap && fd != null && fd.isMapField() ? fd.getMessageType() : null;
    FieldDescriptor keyFd = mapEntry != null ? mapEntry.findFieldByNumber(1) : null;
    FieldDescriptor elemFd = isMap ? (mapEntry != null ? mapEntry.findFieldByNumber(2) : null) : fd;
    FieldRule elemRule = effectiveRule(elemType, elemFd, schemaKey);
    CelExpr unwrappedAst = unwrapDyn(valAst, ast);
    CelType guaranteed = guaranteedType(val, unwrappedAst);
    boolean needsKeyCheck =
        isMap
            && (effectiveRule(keyType, keyFd, schemaKey) != FieldRule.NONE
                || !(guaranteed instanceof MapType
                    && isGuaranteedValidWithoutPruning(((MapType) guaranteed).keyType(), keyType)));
    boolean needsElemCheck =
        elemRule != FieldRule.NONE
            || !(isMap
                ? guaranteed instanceof MapType
                    && isGuaranteedValidWithoutPruning(((MapType) guaranteed).valueType(), elemType)
                : guaranteed instanceof ListType
                    && isGuaranteedValidWithoutPruning(
                        ((ListType) guaranteed).elemType(), elemType));
    if (!needsKeyCheck && !needsElemCheck) {
      return new FieldValidation(val, isContainer, /* isApproximate= */ ctx.mkFalse());
    }
    boolean shouldRebuild = isNullUnsetField(elemType) || elemRule == FieldRule.FLOAT;

    boolean isLiteral =
        unwrappedAst != null
            && unwrappedAst.getKind() == (isMap ? ExprKind.Kind.MAP : ExprKind.Kind.LIST);
    ImmutableList<CelExpr> literalItemAsts =
        isLiteral ? extractLiteralItemAsts(unwrappedAst) : ImmutableList.of();
    int unrollLimit = context.comprehensionUnrollLimit();
    int limit =
        isLiteral
            ? (isMap ? unwrappedAst.map().entries().size() : unwrappedAst.list().elements().size())
            : unrollLimit;
    if (isMap) {
      context.addConstraint(
          ctx.mkImplies(
              CelZ3Exprs.mkAndFlattened(ctx, guard, isContainer),
              typeConstraintGenerator.createTypeConstraintForType(val, MapValueModel.DYN_MAP)));
    }

    Expr<?> origRef = isMap ? typeSystem.getMapRef(val) : typeSystem.getListRef(val);
    SeqExpr<?> origSeq = isMap ? typeSystem.getMapKeys(origRef) : typeSystem.getSeq(origRef);
    ArrayExpr origPresence = isMap ? (ArrayExpr) typeSystem.getMapPresence(origRef) : null;
    ArrayExpr origValues = isMap ? (ArrayExpr) typeSystem.getMapValues(origRef) : null;
    IntExpr origLen = ctx.mkLength(origSeq);

    List<BoolExpr> itemValidChecks = new ArrayList<>();
    itemValidChecks.add(isContainer);
    List<BoolExpr> itemDefInvalid = new ArrayList<>();
    List<BoolExpr> itemApproxTerms = new ArrayList<>();
    Expr<?> rebuiltSeq = ctx.mkEmptySeq(ctx.mkSeqSort(typeSystem.celValueSort()));
    ArrayExpr rebuiltPresence = ctx.mkConstArray(typeSystem.celValueSort(), ctx.mkFalse());
    ArrayExpr rebuiltValues = ctx.mkConstArray(typeSystem.celValueSort(), typeSystem.mkUnknown());
    ImmutableList<String> keySchemaKey = childSchemaKey(schemaKey, "k");
    ImmutableList<String> elemSchemaKey = childSchemaKey(schemaKey, "v");

    for (int i = 0; i < limit; i++) {
      IntExpr idx = ctx.mkInt(i);
      BoolExpr inBounds = ctx.mkLt(idx, origLen);
      BoolExpr activeItem = CelZ3Exprs.mkAndFlattened(ctx, guard, isContainer, inBounds);
      Expr<?> keyOrElem = ctx.mkNth(origSeq, idx);
      Expr<?> itemVal;
      if (isMap) {
        context.addConstraint(
            ctx.mkImplies(activeItem, (BoolExpr) ctx.mkSelect(origPresence, keyOrElem)));
        if (needsKeyCheck) {
          FieldValidation keyResult =
              validateFieldValue(
                  keyType, keyFd, keySchemaKey, keyOrElem, /* valAst= */ null, activeItem, ast);
          recordItemValidation(
              inBounds, keyResult, itemValidChecks, itemDefInvalid, itemApproxTerms);
        }
        itemVal = ctx.mkSelect(origValues, keyOrElem);
      } else {
        context.constrainValidValue(activeItem, keyOrElem);
        itemVal = keyOrElem;
      }
      Expr<?> storedVal = itemVal;
      if (needsElemCheck) {
        CelExpr itemAst = literalItemAsts.isEmpty() ? null : literalItemAsts.get(i);
        FieldValidation itemResult =
            validateFieldValue(elemType, elemFd, elemSchemaKey, itemVal, itemAst, activeItem, ast);
        storedVal = itemResult.value;
        recordItemValidation(
            inBounds, itemResult, itemValidChecks, itemDefInvalid, itemApproxTerms);
      }
      if (shouldRebuild) {
        BoolExpr keep = ctx.mkAnd(inBounds, ctx.mkNot(typeSystem.isNull(itemVal)));
        Expr<?> seqItem = isMap ? keyOrElem : storedVal;
        rebuiltSeq =
            ctx.mkITE(keep, typeSystem.mkConcatSafe(rebuiltSeq, ctx.mkUnit(seqItem)), rebuiltSeq);
        if (isMap) {
          rebuiltPresence =
              (ArrayExpr)
                  ctx.mkITE(
                      keep, ctx.mkStore(rebuiltPresence, keyOrElem, ctx.mkTrue()), rebuiltPresence);
          rebuiltValues =
              (ArrayExpr)
                  ctx.mkITE(keep, ctx.mkStore(rebuiltValues, keyOrElem, storedVal), rebuiltValues);
        }
      }
    }

    BoolExpr pastLimit = isLiteral ? ctx.mkFalse() : ctx.mkGt(origLen, ctx.mkInt(unrollLimit));
    if (!isLiteral) {
      itemValidChecks.add(
          ctx.mkImplies(pastLimit, ctx.mkFreshConst("!valid_tail", ctx.getBoolSort())));
    }
    BoolExpr isValid = CelZ3Exprs.mkAndFlattened(ctx, itemValidChecks);
    BoolExpr rawApprox =
        CelZ3Exprs.mkOrFlattened(
            ctx,
            context.recordUnrollLimitApproximation(
                CelZ3Exprs.mkAndFlattened(ctx, guard, isContainer, pastLimit)),
            CelZ3Exprs.mkOrFlattened(ctx, itemApproxTerms));
    BoolExpr isApproximate =
        CelZ3Exprs.mkAndFlattened(
            ctx,
            CelZ3Exprs.mkNotFlattened(ctx, CelZ3Exprs.mkOrFlattened(ctx, itemDefInvalid)),
            rawApprox);

    Expr<?> resultVal = val;
    if (shouldRebuild) {
      Expr<?> rebuiltRef =
          isMap
              ? typeSystem.mkMapRefConst(REBUILT_MAP_PREFIX)
              : typeSystem.mkListRefConst(REBUILT_LIST_PREFIX);
      BoolExpr eq =
          isMap
              ? ctx.mkAnd(
                  ctx.mkEq(typeSystem.getMapKeys(rebuiltRef), rebuiltSeq),
                  ctx.mkEq(typeSystem.getMapPresence(rebuiltRef), rebuiltPresence),
                  ctx.mkEq(typeSystem.getMapValues(rebuiltRef), rebuiltValues))
              : ctx.mkEq(typeSystem.getSeq(rebuiltRef), rebuiltSeq);
      context.addConstraint(CelZ3Exprs.mkOrFlattened(ctx, pastLimit, eq));
      resultVal = isMap ? typeSystem.wrapMap(rebuiltRef) : typeSystem.wrapList(rebuiltRef);
    }
    return new FieldValidation(resultVal, isValid, isApproximate);
  }

  private void recordItemValidation(
      BoolExpr inBounds,
      FieldValidation result,
      List<BoolExpr> validChecks,
      List<BoolExpr> defInvalid,
      List<BoolExpr> approxTerms) {
    validChecks.add(ctx.mkImplies(inBounds, result.isValid));
    defInvalid.add(
        CelZ3Exprs.mkAndFlattened(
            ctx,
            inBounds,
            ctx.mkNot(result.isValid),
            CelZ3Exprs.mkNotFlattened(ctx, result.isApproximate)));
    approxTerms.add(CelZ3Exprs.mkAndFlattened(ctx, inBounds, result.isApproximate));
  }

  private static ImmutableList<CelExpr> extractLiteralItemAsts(CelExpr valAst) {
    if (valAst.getKind() == ExprKind.Kind.MAP) {
      ImmutableList<CelExpr.CelMap.Entry> entries = valAst.map().entries();
      return entries.stream().noneMatch(CelExpr.CelMap.Entry::optionalEntry)
          ? entries.stream().map(CelExpr.CelMap.Entry::value).collect(toImmutableList())
          : ImmutableList.of();
    }
    CelExpr.CelList list = valAst.list();
    return list.optionalIndices().isEmpty() ? list.elements() : ImmutableList.of();
  }

  private void recordFieldValidity(
      Map<String, TranslatedValue> invalidFields,
      String fieldKey,
      FieldValidation validation,
      StructEntry entry) {
    BoolExpr isApproximate =
        CelZ3Exprs.mkOrFlattened(
            ctx,
            entry.valueTv.isApproximate(),
            CelZ3Exprs.mkAndFlattened(ctx, entry.hasValue, validation.isApproximate));
    invalidFields.put(
        fieldKey,
        TranslatedValue.create(
            typeSystem.withRuntimeError(
                typeSystem.mkNull(),
                CelZ3Exprs.mkAndFlattened(ctx, entry.hasValue, ctx.mkNot(validation.isValid))),
            typeSystem,
            isApproximate));
  }

  private static boolean isJsonWkt(String messageName) {
    return messageName.equals(CelTypes.VALUE_MESSAGE)
        || messageName.equals(CelTypes.LIST_VALUE_MESSAGE)
        || messageName.equals(CelTypes.STRUCT_MESSAGE);
  }

  // Concretize JSON WKT unwrapping directly into native Z3 primitives to avoid
  // sort incompatibilities (Message == String) and solver performance penalties (quantifiers).
  private TranslatedValue translateJsonWktStruct(
      CelExpr celExpr, CelExpr.CelStruct createStruct, CelAbstractSyntaxTree ast) {
    Expr<?> fallback;
    if (createStruct.messageName().equals(CelTypes.VALUE_MESSAGE)) {
      fallback = typeSystem.mkNull();
    } else if (createStruct.messageName().equals(CelTypes.LIST_VALUE_MESSAGE)) {
      fallback = getDefaultValueForType(DYN_LIST);
    } else {
      fallback = getDefaultValueForType(STRING_DYN_MAP);
    }

    ImmutableList<CelExpr.CelStruct.Entry> entries = createStruct.entries();
    List<TranslatedValue> elementsTv = new ArrayList<>();
    Map<String, Expr<?>> fieldValues = new HashMap<>();
    Map<String, BoolExpr> fieldPresence = new HashMap<>();
    Map<String, IntExpr> fieldOrder = new HashMap<>();
    Map<String, TranslatedValue> invalidFields = new LinkedHashMap<>();
    for (int i = 0; i < entries.size(); i++) {
      CelExpr.CelStruct.Entry entryAst = entries.get(i);
      StructEntry entry = translateEntry(entryAst, ast);
      elementsTv.add(entry.valueTv);

      CelType fieldType = JSON_WKT_FIELD_TYPES.get(entryAst.fieldKey());
      FieldValidation validation =
          validateFieldValue(
              fieldType,
              /* fd= */ null,
              /* schemaKey= */ null,
              entry.value,
              entryAst.value(),
              entry.hasValue,
              ast);
      recordFieldValidity(invalidFields, entryAst.fieldKey(), validation, entry);

      Expr<?> unwrappedVal = fieldType instanceof EnumType ? typeSystem.mkNull() : validation.value;
      String key = entryAst.fieldKey();
      fieldValues.put(key, unwrappedVal);
      recordInsertionOrder(fieldPresence, fieldOrder, key, entry.hasValue, i);
    }
    elementsTv.addAll(invalidFields.values());

    Expr<?> result = fallback;
    for (int i = 0; i < entries.size(); i++) {
      String key = entries.get(i).fieldKey();
      result =
          ctx.mkITE(
              ctx.mkAnd(fieldPresence.get(key), ctx.mkEq(fieldOrder.get(key), ctx.mkInt(i))),
              fieldValues.get(key),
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
            createStruct, getDefaultValueForType(targetType), ast, entryTvs, VALUE_FIELD);
    BoolExpr validValue =
        typeConstraintGenerator.createTypeConstraintForType(currentVal, targetType);
    FieldRule rule = WRAPPER_RULES.getOrDefault(typeName, FieldRule.NONE);
    if (rule == FieldRule.FLOAT) {
      currentVal = narrowToFloat(validValue, currentVal);
    } else if (rule != FieldRule.NONE) {
      validValue = ctx.mkAnd(validValue, inWidthRange(rule, currentVal));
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
            createStruct, typeSystem.mkString(""), ast, entryTvs, "type_url", "typeUrl");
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

    Expr<?> unpacked = ctx.mkFreshConst("!any_unpack", typeSystem.celValueSort());
    context.addConstraint(
        ctx.mkAnd(
            typeSystem.isValidNumericScalar(unpacked),
            ctx.mkNot(typeSystem.isUnknown(unpacked)),
            ctx.mkNot(typeSystem.isType(unpacked)),
            ctx.mkNot(typeSystem.isOptional(unpacked))));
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
    for (CelExpr.CelStruct.Entry entryAst : createStruct.entries()) {
      if (!names.contains(entryAst.fieldKey())) {
        continue;
      }
      StructEntry entry = translateEntry(entryAst, ast);
      entryTvs.add(entry.valueTv);
      currentVal = ctx.mkITE(entry.hasValue, entry.value, defaultValue);
    }
    return currentVal;
  }

  // TODO: proto2 fields with a custom default read as their type's zero value.
  private Expr<?> getDefaultValueForType(CelType type) {
    if (type instanceof NullableType) {
      return typeSystem.mkNull();
    }
    if (type instanceof OptionalType) {
      return typeSystem.mkOptionalNone();
    }
    // Enums too.
    if (type.kind() == CelKind.INT) {
      return typeSystem.mkInt(0);
    }
    if (type.equals(SimpleType.BOOL)) {
      return typeSystem.wrapBool(ctx.mkFalse());
    }
    if (type.equals(SimpleType.STRING)) {
      return typeSystem.mkString("");
    }
    if (type.equals(SimpleType.BYTES)) {
      return typeSystem.mkBytes("");
    }
    if (type.equals(SimpleType.DOUBLE)) {
      return typeSystem.mkDouble(0.0);
    }
    if (type.equals(SimpleType.UINT)) {
      return typeSystem.mkUint(0);
    }
    if (type.equals(SimpleType.TIMESTAMP)) {
      return typeSystem.wrapTimestamp(ctx.mkInt(0));
    }
    if (type.equals(SimpleType.DURATION)) {
      return typeSystem.wrapDuration(ctx.mkInt(0));
    }
    // An unset google.protobuf.Value field reads as null.
    if (type.equals(SimpleType.DYN)) {
      return typeSystem.mkNull();
    }
    // An unset google.protobuf.Any field can't be unpacked.
    if (type.equals(SimpleType.ANY)) {
      return typeSystem.mkError();
    }
    if (type instanceof ListType) {
      if (emptyListCache == null) {
        emptyListCache = typeSystem.mkListRefConst(EMPTY_LIST_PREFIX);
        context.addConstraint(
            ctx.mkEq(
                typeSystem.getSeq(emptyListCache),
                ctx.mkEmptySeq(ctx.mkSeqSort(typeSystem.celValueSort()))));
      }
      return typeSystem.wrapList(emptyListCache);
    }
    if (type instanceof MapType) {
      if (emptyMapCache == null) {
        emptyMapCache = typeSystem.mkMapRefConst(EMPTY_MAP_PREFIX);
        context.addConstraint(
            ctx.mkEq(
                typeSystem.getMapPresence(emptyMapCache),
                ctx.mkConstArray(typeSystem.celValueSort(), ctx.mkFalse())));
        context.addConstraint(
            ctx.mkEq(
                typeSystem.getMapValues(emptyMapCache),
                ctx.mkConstArray(typeSystem.celValueSort(), typeSystem.mkUnknown())));
        context.addConstraint(
            ctx.mkEq(
                typeSystem.getMapKeys(emptyMapCache),
                ctx.mkEmptySeq(ctx.mkSeqSort(typeSystem.celValueSort()))));
      }
      return typeSystem.wrapMap(emptyMapCache);
    }
    if (type.kind() == CelKind.STRUCT) {
      String messageName = type.name();
      Expr<?> msgRef =
          emptyMessageCache.computeIfAbsent(
              messageName,
              name -> {
                Expr<?> ref = typeSystem.mkMessageRefConst(EMPTY_MSG_REF_PREFIX + name);
                context.addConstraint(
                    ctx.mkEq(
                        typeSystem.getMsgPresence(ref),
                        ctx.mkConstArray(ctx.getStringSort(), ctx.mkFalse())));
                context.addConstraint(
                    ctx.mkEq(
                        typeSystem.getMsgValues(ref),
                        ctx.mkConstArray(ctx.getStringSort(), typeSystem.mkUnknown())));
                context.addConstraint(ctx.mkEq(typeSystem.getMsgTypeName(ref), ctx.mkString(name)));
                return ref;
              });
      return typeSystem.wrapMessage(msgRef);
    }
    return typeSystem.mkUnknown();
  }

  private static final class FieldAccess {
    private final BoolExpr presence;
    private final Expr<?> value;

    private FieldAccess(BoolExpr presence, Expr<?> value) {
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

    BoolExpr selectTaint = ctx.mkFalse();
    List<BoolExpr> dynamicSelectTaints = new ArrayList<>();
    if (operandType instanceof MapType) {
      FieldAccess mapAcc = getMapAccess(operand, field, shouldEvaluate);
      presenceResult = mapAcc.presence;
      valueResult = ctx.mkITE(mapAcc.presence, mapAcc.value, typeSystem.mkError());
    } else if (operandType.kind() == CelKind.STRUCT) {
      FieldAccess msgAcc = getMsgAccess(operand, field, shouldEvaluate);
      presenceResult = msgAcc.presence;
      Expr<?> defaultVal = getDefaultValueForType(extractAstTypeOrDefault(ast, exprId));
      valueResult = ctx.mkITE(msgAcc.presence, msgAcc.value, defaultVal);
      if (!testOnly) {
        selectTaint =
            constrainSelectedFieldValue(
                CelZ3Exprs.mkAndFlattened(
                    ctx, shouldEvaluate, typeSystem.isMessage(operand), msgAcc.presence),
                msgAcc.value,
                operandType.name(),
                field);
      }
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
        BoolExpr fieldGuard = ctx.mkAnd(shouldEvaluate, isMessage, isType, msgAcc.presence);
        context.addConstraint(
            ctx.mkImplies(
                fieldGuard,
                typeConstraintGenerator.createTypeConstraintForType(msgAcc.value, fieldType)));
        dynamicSelectTaints.add(
            constrainSelectedFieldValue(fieldGuard, msgAcc.value, type.name(), field));
        msgRead.addCase(
            isType, ctx.mkITE(msgAcc.presence, msgAcc.value, getDefaultValueForType(fieldType)));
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

    TranslatedValue result =
        TranslatedValue.propagateStrict(
            ctx, typeSystem, fieldAccess, celExpr, ImmutableList.of(operandTv));
    context.addConstraint(
        typeConstraintGenerator.createTypeConstraint(result.z3Expr(), exprId, ast));
    // Map presence is only linked to the keys up to the unroll limit.
    return operandType.kind() == CelKind.STRUCT
        ? result.withApproximation(selectTaint)
        : result.withApproximation(
            CelZ3Exprs.mkOrFlattened(
                ctx,
                ctx.mkAnd(shouldEvaluate, context.isTruncatedMap(operand)),
                unmodeledMessage,
                CelZ3Exprs.mkOrFlattened(ctx, dynamicSelectTaints)));
  }

  private BoolExpr constrainSelectedFieldValue(
      BoolExpr guard, Expr<?> val, String messageName, String fieldKey) {
    StructType structType = findStructType(messageName);
    if (!(structType instanceof ProtoMessageType)) {
      return ctx.mkFalse();
    }
    FieldDescriptor fd =
        descriptorPool
            .findDescriptor(messageName)
            .flatMap(d -> findFieldDescriptor(d, (ProtoMessageType) structType, fieldKey))
            .orElse(null);
    CelType fieldType = findDeclaredFieldType(structType, fieldKey);
    ImmutableList<String> schemaKey = ImmutableList.of(messageName, fieldKey);
    if (fd != null ? fd.isMapField() : fieldType instanceof MapType) {
      Descriptor entry = fd != null ? fd.getMessageType() : null;
      FieldDescriptor keyFd = entry != null ? entry.findFieldByNumber(1) : null;
      FieldDescriptor valFd = entry != null ? entry.findFieldByNumber(2) : null;
      CelType keyType =
          fieldType instanceof MapType ? ((MapType) fieldType).keyType() : SimpleType.DYN;
      CelType valType =
          fieldType instanceof MapType ? ((MapType) fieldType).valueType() : SimpleType.DYN;
      if (effectiveRule(keyType, keyFd, schemaKey) == FieldRule.NONE
          && effectiveRule(valType, valFd, schemaKey) == FieldRule.NONE) {
        return ctx.mkFalse();
      }
      Expr<?> mapRef = typeSystem.getMapRef(val);
      ArrayExpr values = (ArrayExpr) typeSystem.getMapValues(mapRef);
      ImmutableList<String> keySchemaKey = ImmutableList.of(messageName, fieldKey, "k");
      ImmutableList<String> valSchemaKey = ImmutableList.of(messageName, fieldKey, "v");
      return constrainSelectedElements(
          guard,
          val,
          typeSystem.getMapKeys(mapRef),
          (elemGuard, k) ->
              CelZ3Exprs.mkOrFlattened(
                  ctx,
                  constrainScalarField(keyType, keyFd, keySchemaKey, k, elemGuard),
                  constrainScalarField(
                      valType, valFd, valSchemaKey, ctx.mkSelect(values, k), elemGuard)));
    }
    if (fd != null ? fd.isRepeated() : fieldType instanceof ListType) {
      CelType elemType =
          fieldType instanceof ListType ? ((ListType) fieldType).elemType() : SimpleType.DYN;
      if (effectiveRule(elemType, fd, schemaKey) == FieldRule.NONE) {
        return ctx.mkFalse();
      }
      ImmutableList<String> elemSchemaKey = ImmutableList.of(messageName, fieldKey, "v");
      return constrainSelectedElements(
          guard,
          val,
          typeSystem.getSeq(typeSystem.getListRef(val)),
          (elemGuard, e) -> constrainScalarField(elemType, fd, elemSchemaKey, e, elemGuard));
    }
    return constrainScalarField(
        fieldType != null ? fieldType : SimpleType.DYN, fd, schemaKey, val, guard);
  }

  private BoolExpr constrainSelectedElements(
      BoolExpr guard,
      Expr<?> containerVal,
      SeqExpr<?> seq,
      BiFunction<BoolExpr, Expr<?>, BoolExpr> elemConstraint) {
    IntExpr len = ctx.mkLength(seq);
    int limit = context.comprehensionUnrollLimit();
    List<BoolExpr> taints = new ArrayList<>();
    for (int i = 0; i < limit; i++) {
      IntExpr idx = ctx.mkInt(i);
      BoolExpr elemGuard = CelZ3Exprs.mkAndFlattened(ctx, guard, ctx.mkLt(idx, len));
      taints.add(elemConstraint.apply(elemGuard, ctx.mkNth(seq, idx)));
    }
    context.addConstraint(
        ctx.mkImplies(
            CelZ3Exprs.mkAndFlattened(ctx, guard, ctx.mkGt(len, ctx.mkInt(limit))),
            typeSystem.hasTruncatedFieldRule(containerVal)));
    return CelZ3Exprs.mkOrFlattened(ctx, taints);
  }

  private BoolExpr constrainScalarField(
      CelType fieldType,
      @Nullable FieldDescriptor fd,
      ImmutableList<String> schemaKey,
      Expr<?> val,
      BoolExpr guard) {
    FieldValidation ruleResult =
        applyScalarFieldRule(fieldType, fd, schemaKey, val, guard, /* narrowFloats= */ false);
    context.addConstraint(ctx.mkImplies(guard, ruleResult.isValid));
    return ruleResult.isApproximate;
  }

  private static CelType extractAstTypeOrDefault(CelAbstractSyntaxTree ast, long id) {
    return ast.getType(id).orElse(SimpleType.DYN);
  }

  private TranslatedValue translateExpr(CelExpr expr, CelAbstractSyntaxTree ast) {
    return exprTranslator.apply(expr, ast);
  }

  CelZ3StructTranslator(
      CelZ3TranslationContext context,
      CelTypeProvider typeProvider,
      CelDescriptorPool descriptorPool,
      BiFunction<CelExpr, CelAbstractSyntaxTree, TranslatedValue> exprTranslator) {
    this.context = context;
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.typeConstraintGenerator = context.typeConstraintGenerator();
    this.typeProvider = typeProvider;
    this.descriptorPool = descriptorPool;
    this.exprTranslator = exprTranslator;
    this.emptyMessageCache = new HashMap<>();
    this.schemaConsts = new HashMap<>();
    this.enumPredicates = new HashMap<>();
  }
}
