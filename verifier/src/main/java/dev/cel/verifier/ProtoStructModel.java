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
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.OneofDescriptor;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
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

/** Protobuf message semantics: field presence and oneofs. */
final class ProtoStructModel implements StructModel {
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

  ProtoStructModel(
      CelZ3TranslationContext context,
      CelDescriptorPool descriptorPool,
      DefaultValues defaultValues) {
    this.descriptorPool = descriptorPool;
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.defaultValues = defaultValues;
  }
}
