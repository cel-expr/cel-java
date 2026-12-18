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

import static com.google.common.collect.ImmutableList.toImmutableList;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.EnumValueDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.OneofDescriptor;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import com.microsoft.z3.IntExpr;
import dev.cel.common.internal.CelDescriptorPool;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypeProvider;
import dev.cel.common.types.CelTypes;
import dev.cel.common.types.NullableType;
import dev.cel.common.types.ProtoMessageType;
import dev.cel.common.types.StructType;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/** Protobuf message semantics: field presence, oneofs, numeric widths, and closed enums. */
final class ProtoStructModel implements StructModel {
  private static final String CLOSED_ENUM_VALID_PREFIX = "!closed_enum_valid:";
  private static final String CLOSED_ENUM_DEFAULT_PREFIX = "!closed_enum_default:";
  private static final String UNKNOWN_CLOSED_ENUM_REASON =
      "unknown values for closed protobuf enum fields";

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
  private final CelDescriptorPool descriptorPool;
  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final DefaultValues defaultValues;

  static void requireDescriptors(CelTypeProvider typeProvider, CelDescriptorPool descriptorPool) {
    ImmutableList<String> missingTypes =
        typeProvider.types().stream()
            .filter(ProtoMessageType.class::isInstance)
            .map(CelType::name)
            .filter(name -> !descriptorPool.findDescriptor(name).isPresent())
            .sorted()
            .collect(toImmutableList());
    if (!missingTypes.isEmpty()) {
      throw missingDescriptorException(String.join(", ", missingTypes));
    }
  }

  @Override
  public Optional<StructLiteral> newLiteral(StructType structType) {
    if (!(structType instanceof ProtoMessageType)) {
      return Optional.empty();
    }
    ProtoMessageType protoType = (ProtoMessageType) structType;
    Descriptor descriptor =
        descriptorPool
            .findDescriptor(protoType.name())
            .orElseThrow(() -> missingDescriptorException(protoType.name()));
    return Optional.of(new ProtoLiteral(protoType, descriptor));
  }

  private static IllegalArgumentException missingDescriptorException(String typeNames) {
    return new IllegalArgumentException(
        "Missing descriptors for protobuf message types: "
            + typeNames
            + ". Add their descriptors to the compiler (addMessageTypes/addFileTypes); types"
            + " supplied only through setTypeProvider have none.");
  }

  private final class ProtoLiteral implements StructLiteral {
    private final ProtoMessageType protoType;
    private final Descriptor descriptor;
    private final Map<String, FieldDescriptor> fields;

    @Override
    public FieldRules fieldRules(String fieldKey) {
      return new ProtoFieldRules(fieldDescriptor(fieldKey));
    }

    @Override
    public BoolExpr unsetCondition(
        String fieldKey, CelType fieldType, Expr<?> value, BoolExpr isValid, BoolExpr hasValue) {
      if (isNullUnsetField(fieldType)) {
        return ctx.mkEq(value, typeSystem.mkNull());
      }
      return fieldDescriptor(fieldKey).hasPresence()
          ? ctx.mkFalse()
          : defaultValues.zeroOrEmptyMatch(fieldType, value, isValid).orElse(ctx.mkFalse());
    }

    @Override
    public boolean sharesOneof(String fieldKey, String otherFieldKey) {
      OneofDescriptor fieldOneof = containingOneof(fieldKey);
      return fieldOneof != null && fieldOneof.equals(containingOneof(otherFieldKey));
    }

    @Override
    public BoolExpr finish() {
      return ctx.mkFalse();
    }

    private @Nullable OneofDescriptor containingOneof(String fieldKey) {
      return fieldDescriptor(fieldKey).getRealContainingOneof();
    }

    private FieldDescriptor fieldDescriptor(String fieldKey) {
      return fields.computeIfAbsent(fieldKey, this::findFieldDescriptor);
    }

    private FieldDescriptor findFieldDescriptor(String fieldKey) {
      if (protoType.isJsonName(fieldKey)) {
        for (FieldDescriptor fd : descriptor.getFields()) {
          if (fd.getJsonName().equals(fieldKey)) {
            return fd;
          }
        }
      }
      FieldDescriptor fd = descriptor.findFieldByName(fieldKey);
      if (fd != null) {
        return fd;
      }
      return descriptorPool
          .findExtensionDescriptor(descriptor, fieldKey)
          .orElseThrow(() ->
              new IllegalArgumentException(
                  "Missing descriptor for field "
                      + protoType.name()
                      + "."
                      + fieldKey
                      + ". Add its file descriptor with addFileTypes."));
    }

    private ProtoLiteral(ProtoMessageType protoType, Descriptor descriptor) {
      this.protoType = protoType;
      this.descriptor = descriptor;
      this.fields = new HashMap<>();
    }
  }

  private final class ProtoFieldRules implements FieldRules {
    private final FieldDescriptor fd;

    @Override
    public boolean acceptsNullAsUnset(CelType fieldType) {
      return isNullUnsetField(fieldType);
    }

    @Override
    public boolean prunesNullElements() {
      return true;
    }

    @Override
    public boolean convertsToJson() {
      return true;
    }

    @Override
    public FieldRules mapKey() {
      return fd.isMapField()
          ? new ProtoFieldRules(fd.getMessageType().findFieldByNumber(1))
          : FieldRules.JSON;
    }

    @Override
    public FieldRules mapValue() {
      return fd.isMapField()
          ? new ProtoFieldRules(fd.getMessageType().findFieldByNumber(2))
          : FieldRules.JSON;
    }

    @Override
    public FieldRules listElement() {
      return fd.isRepeated() ? this : FieldRules.JSON;
    }

    @Override
    public boolean hasScalarRule() {
      return descriptorRule(fd) != FieldRule.NONE;
    }

    @Override
    public Optional<FieldValidation> applyScalarRule(Expr<?> val, BoolExpr guard) {
      switch (descriptorRule(fd)) {
        case INT32:
          return Optional.of(FieldValidation.exact(ctx, val, typeSystem.inInt32Range(val)));
        case UINT32:
          return Optional.of(FieldValidation.exact(ctx, val, typeSystem.inUint32Range(val)));
        case FLOAT:
          return Optional.of(
              FieldValidation.validExact(ctx, typeSystem.narrowToFloatIfDouble(guard, val)));
        case CLOSED_ENUM:
          return Optional.of(applyClosedEnum(fd, val, guard));
        case NONE:
          return Optional.empty();
      }
      throw new AssertionError();
    }

    @Override
    public Optional<BoolExpr> unverifiedContainerEntry(Expr<?> val) {
      if (fd.getType() == FieldDescriptor.Type.MESSAGE) {
        return CelTypes.isWellKnownType(fd.getMessageType().getFullName())
            ? Optional.empty()
            : Optional.of(typeSystem.isMessage(val));
      }
      if (!fd.getContainingType().getOptions().getMapEntry()) {
        return Optional.empty();
      }
      switch (fd.getType()) {
        case STRING:
        case BOOL:
          return Optional.of(ctx.mkTrue());
        case INT64:
        case SINT64:
        case SFIXED64:
        case DOUBLE:
          // ProtoAdapter's MapEntry path rejects only numbers of the wrong kind.
          return Optional.of(
              ctx.mkNot(
                  CelZ3Exprs.mkOrFlattened(
                      ctx,
                      typeSystem.isInt(val),
                      typeSystem.isUint(val),
                      typeSystem.isDouble(val))));
        default:
          return Optional.empty();
      }
    }

    private ProtoFieldRules(FieldDescriptor fd) {
      this.fd = fd;
    }
  }

  static boolean isNullUnsetField(CelType fieldType) {
    return fieldType instanceof NullableType
        || fieldType.kind() == CelKind.STRUCT
        || fieldType.kind() == CelKind.TIMESTAMP
        || fieldType.kind() == CelKind.DURATION;
  }

  private FieldValidation applyClosedEnum(FieldDescriptor fd, Expr<?> val, BoolExpr guard) {
    BoolExpr inInt32 = typeSystem.inInt32Range(val);
    BoolExpr validInt = ctx.mkAnd(typeSystem.isInt(val), inInt32);
    BoolExpr unknownEnum = ctx.mkNot(isKnownEnumValue(val, fd));
    int defaultNumber =
        fd.isRepeated()
            ? fd.getEnumType().getValues().get(0).getNumber()
            : ((EnumValueDescriptor) fd.getDefaultValue()).getNumber();
    BoolExpr closedEnumValid = ctx.mkBoolConst(CLOSED_ENUM_VALID_PREFIX.concat(fd.getFullName()));
    BoolExpr stripToDefault = ctx.mkBoolConst(CLOSED_ENUM_DEFAULT_PREFIX.concat(fd.getFullName()));
    Expr<?> resultVal =
        ctx.mkITE(
            CelZ3Exprs.mkAndFlattened(ctx, validInt, unknownEnum, stripToDefault),
            typeSystem.mkInt(defaultNumber),
            val);
    return FieldValidation.of(
        ctx,
        resultVal,
        ctx.mkAnd(inInt32, ctx.mkImplies(ctx.mkAnd(validInt, unknownEnum), closedEnumValid)),
        context.recordApproximation(
            UNKNOWN_CLOSED_ENUM_REASON,
            CelZ3Exprs.mkAndFlattened(ctx, guard, validInt, unknownEnum)));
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

  private BoolExpr isKnownEnumValue(Expr<?> val, FieldDescriptor fd) {
    IntExpr intVal = typeSystem.getInt(val);
    return CelZ3Exprs.mkOrFlattened(
        ctx,
        fd.getEnumType().getValues().stream()
            .map(v -> ctx.mkEq(intVal, ctx.mkInt(v.getNumber())))
            .collect(toImmutableList()));
  }

  ProtoStructModel(
      CelZ3TranslationContext context,
      CelDescriptorPool descriptorPool,
      DefaultValues defaultValues) {
    this.context = context;
    this.descriptorPool = descriptorPool;
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.defaultValues = defaultValues;
  }
}
