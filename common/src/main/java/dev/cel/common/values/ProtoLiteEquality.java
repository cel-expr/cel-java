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

package dev.cel.common.values;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static dev.cel.common.values.ProtoLiteCelValueConverter.MAX_MESSAGE_NESTING_DEPTH;
import static dev.cel.common.values.ProtoLiteCelValueConverter.typeNameOf;

import com.google.common.collect.ImmutableListMultimap;
import com.google.errorprone.annotations.Immutable;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.DoubleValue;
import com.google.protobuf.ExtensionRegistryLite;
import com.google.protobuf.FloatValue;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.ListValue;
import com.google.protobuf.MessageLite;
import com.google.protobuf.Struct;
import com.google.protobuf.Value;
import com.google.protobuf.WireFormat;
import dev.cel.common.internal.CelLiteDescriptorPool;
import dev.cel.protobuf.CelLiteDescriptor.FieldLiteDescriptor;
import dev.cel.protobuf.CelLiteDescriptor.FieldLiteDescriptor.EncodingType;
import dev.cel.protobuf.CelLiteDescriptor.MessageLiteDescriptor;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.IntPredicate;

/**
 * CEL protobuf message equality for {@link MessageLite} instances.
 *
 * <p>Unlike {@code ProtoEquality}, proto2 groups, which CEL doesn't support, compare by their wire
 * bytes, and closed-enum map entries holding unknown values are ignored.
 */
@Immutable
final class ProtoLiteEquality {

  private final CelLiteDescriptorPool descriptorPool;

  /** Returns whether {@code x} and {@code y}, both of {@code descriptor}'s type, are equal. */
  boolean equals(MessageLite x, MessageLite y, MessageLiteDescriptor descriptor) {
    return equals(x, y, descriptor, /* depth= */ 0);
  }

  private boolean equals(
      MessageLite x, MessageLite y, MessageLiteDescriptor descriptor, int depth) {
    checkDepth(depth);
    if (!descriptor.hasGetters()) {
      if (x instanceof Any) {
        Any anyX = (Any) x;
        Any anyY = (Any) y;
        Optional<MessageLiteDescriptor> packed = packedDescriptor(anyX);
        if (packed.isPresent() && packed.equals(packedDescriptor(anyY))) {
          Optional<MessageLite> unpackedX = unpack(anyX, packed.get());
          Optional<MessageLite> unpackedY =
              unpackedX.isPresent() ? unpack(anyY, packed.get()) : Optional.empty();
          if (unpackedY.isPresent()) {
            return equals(unpackedX.get(), unpackedY.get(), packed.get(), depth + 1);
          }
        }
        return anyX.getTypeUrl().equals(anyY.getTypeUrl())
            && anyX.getValue().equals(anyY.getValue())
            && bytesEqual(x, y);
      }
      if (x instanceof Value || x instanceof Struct || x instanceof ListValue) {
        return jsonEquals(x, y, depth) && bytesEqual(x, y, descriptor);
      }
      // A wrapper's -0.0 is set and its 0.0 isn't, so of its doubles only NaN differs from bytes.
      return !isNan(x) && bytesEqual(x, y);
    }
    for (FieldLiteDescriptor field : descriptor.getFieldDescriptors()) {
      if (hasGetter(field)) {
        Object valueX = descriptor.getFieldValue(x, field.getFieldNumber());
        Object valueY = descriptor.getFieldValue(y, field.getFieldNumber());
        if (valueX == null) {
          if (valueY != null) {
            return false;
          }
        } else if (valueY == null || !valueEquals(valueX, valueY, depth)) {
          return false;
        }
      }
    }
    return bytesEqual(x, y, descriptor);
  }

  private boolean valueEquals(Object x, Object y, int depth) {
    if (x instanceof MessageLite) {
      MessageLite messageX = (MessageLite) x;
      MessageLite messageY = (MessageLite) y;
      Optional<MessageLiteDescriptor> descriptor = descriptorPool.findDescriptor(messageX);
      return descriptor.isPresent()
          ? equals(messageX, messageY, descriptor.get(), depth + 1)
          : bytesEqual(messageX, messageY);
    }
    if (x instanceof Float || x instanceof Double) {
      return ((Number) x).doubleValue() == ((Number) y).doubleValue();
    }
    if (x instanceof List) {
      List<?> xList = (List<?>) x;
      List<?> yList = (List<?>) y;
      if (xList.size() != yList.size()) {
        return false;
      }
      for (int i = 0; i < xList.size(); i++) {
        if (!valueEquals(xList.get(i), yList.get(i), depth)) {
          return false;
        }
      }
      return true;
    }
    if (x instanceof Map) {
      Map<?, ?> xMap = (Map<?, ?>) x;
      Map<?, ?> yMap = (Map<?, ?>) y;
      if (xMap.size() != yMap.size()) {
        return false;
      }
      for (Map.Entry<?, ?> entry : xMap.entrySet()) {
        Object valueY = yMap.get(entry.getKey());
        if (valueY == null || !valueEquals(entry.getValue(), valueY, depth)) {
          return false;
        }
      }
      return true;
    }
    return x.equals(y);
  }

  /**
   * Returns a hash code for {@code message}, of {@code descriptor}'s type, consistent with equals.
   */
  int hashCode(MessageLite message, MessageLiteDescriptor descriptor) {
    return hashCode(message, descriptor, /* depth= */ 0);
  }

  private int hashCode(MessageLite message, MessageLiteDescriptor descriptor, int depth) {
    checkDepth(depth);
    int hash = message.getClass().hashCode();
    if (!descriptor.hasGetters()) {
      // NOMUTANTS -- Negating a hash keeps it consistent with equals.
      return 31 * hash + hashCodeWithoutGetters(message, depth);
    }
    for (FieldLiteDescriptor field : descriptor.getFieldDescriptors()) {
      if (hasGetter(field)) {
        Object value = descriptor.getFieldValue(message, field.getFieldNumber());
        hash = 31 * hash + (value == null ? 0 : valueHashCode(value, depth));
      }
    }
    return hash;
  }

  private int hashCodeWithoutGetters(MessageLite message, int depth) {
    if (message instanceof Any) {
      // Equal payloads can be packed into different bytes and type URLs.
      return 0;
    }
    if (message instanceof Struct) {
      return valueHashCode(((Struct) message).getFieldsMap(), depth);
    }
    if (message instanceof ListValue) {
      return valueHashCode(((ListValue) message).getValuesList(), depth);
    }
    if (message instanceof Value) {
      Value value = (Value) message;
      return 31 * value.getKindCase().getNumber() + jsonValueHashCode(value, depth);
    }
    return message.getSerializedSize();
  }

  private int jsonValueHashCode(Value value, int depth) {
    switch (value.getKindCase()) {
      case NUMBER_VALUE:
        return doubleHashCode(value.getNumberValue());
      case STRUCT_VALUE:
        return valueHashCode(value.getStructValue(), depth);
      case LIST_VALUE:
        return valueHashCode(value.getListValue(), depth);
      case STRING_VALUE:
        return value.getStringValue().hashCode();
      case BOOL_VALUE:
        return Boolean.hashCode(value.getBoolValue());
      default:
        // NOMUTANTS -- Null and unset carry no payload, so any constant works.
        return 0;
    }
  }

  private int valueHashCode(Object value, int depth) {
    if (value instanceof MessageLite) {
      MessageLite message = (MessageLite) value;
      Optional<MessageLiteDescriptor> descriptor = descriptorPool.findDescriptor(message);
      return descriptor.isPresent()
          ? hashCode(message, descriptor.get(), depth + 1)
          : message.getClass().hashCode();
    }
    if (value instanceof Float || value instanceof Double) {
      return doubleHashCode(((Number) value).doubleValue());
    }
    if (value instanceof List) {
      int hash = 1;
      for (Object element : (List<?>) value) {
        hash = 31 * hash + valueHashCode(element, depth);
      }
      return hash;
    }
    if (value instanceof Map) {
      int hash = 0;
      for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
        hash += entry.getKey().hashCode() ^ valueHashCode(entry.getValue(), depth);
      }
      return hash;
    }
    return value.hashCode();
  }

  private static int doubleHashCode(double number) {
    return Double.hashCode(number == 0.0 ? 0.0 : number);
  }

  private boolean jsonEquals(MessageLite x, MessageLite y, int depth) {
    if (x instanceof Struct) {
      return valueEquals(((Struct) x).getFieldsMap(), ((Struct) y).getFieldsMap(), depth);
    }
    if (x instanceof ListValue) {
      return valueEquals(((ListValue) x).getValuesList(), ((ListValue) y).getValuesList(), depth);
    }
    Value valueX = (Value) x;
    Value valueY = (Value) y;
    if (valueX.getKindCase() != valueY.getKindCase()) {
      return false;
    }
    switch (valueX.getKindCase()) {
      case NUMBER_VALUE:
        return valueX.getNumberValue() == valueY.getNumberValue();
      case STRUCT_VALUE:
        return valueEquals(valueX.getStructValue(), valueY.getStructValue(), depth);
      case LIST_VALUE:
        return valueEquals(valueX.getListValue(), valueY.getListValue(), depth);
      case STRING_VALUE:
        return valueX.getStringValue().equals(valueY.getStringValue());
      default:
        return true;
    }
  }

  private Optional<MessageLiteDescriptor> packedDescriptor(Any any) {
    return typeNameOf(any.getTypeUrl())
        .flatMap(descriptorPool::findDescriptor)
        .filter(descriptor -> !descriptor.isMapEntry());
  }

  private static Optional<MessageLite> unpack(Any any, MessageLiteDescriptor descriptor) {
    try {
      // Partial, as in C++: a missing required field is no reason not to compare the rest.
      return Optional.of(
          descriptor
              .newMessageBuilder()
              .mergeFrom(any.getValue(), ExtensionRegistryLite.getEmptyRegistry())
              .buildPartial());
    } catch (InvalidProtocolBufferException e) {
      // Includes payloads nested past protobuf's recursion limit, which then compare by bytes.
      return Optional.empty();
    }
  }

  private static void checkDepth(int depth) {
    checkArgument(
        depth <= MAX_MESSAGE_NESTING_DEPTH,
        "Message nesting exceeds %s",
        MAX_MESSAGE_NESTING_DEPTH);
  }

  private static boolean bytesEqual(MessageLite x, MessageLite y) {
    // NOMUTANTS -- Messages equal in protobuf's own sense serialize alike; this saves serializing.
    return x.equals(y) || rawFieldsEqual(x, y, tag -> true);
  }

  // Each ancestor of a field that differs only as its getter allows reserializes its subtree, so a
  // message can cost up to MAX_MESSAGE_NESTING_DEPTH times its size.
  private static boolean bytesEqual(
      MessageLite x, MessageLite y, MessageLiteDescriptor descriptor) {
    // NOMUTANTS -- Messages equal in protobuf's own sense serialize alike; this saves serializing.
    return x.equals(y) || rawFieldsEqual(x, y, tag -> !isComparedOnlyByGetter(descriptor, tag));
  }

  private static boolean rawFieldsEqual(MessageLite x, MessageLite y, IntPredicate isKept) {
    return rawFields(serialize(x), isKept).equals(rawFields(serialize(y), isKept));
  }

  private static ByteString serialize(MessageLite message) {
    byte[] bytes = new byte[message.getSerializedSize()];
    CodedOutputStream output = CodedOutputStream.newInstance(bytes);
    // NOMUTANTS -- Else maps keep insertion order; only groups and lite unknowns reach here.
    output.useDeterministicSerialization();
    try {
      message.writeTo(output);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    return ByteString.copyFrom(bytes);
  }

  private static boolean isNan(MessageLite message) {
    return (message instanceof DoubleValue && Double.isNaN(((DoubleValue) message).getValue()))
        || (message instanceof FloatValue && Float.isNaN(((FloatValue) message).getValue()));
  }

  private static boolean hasGetter(FieldLiteDescriptor field) {
    return field.getProtoFieldType() != FieldLiteDescriptor.Type.GROUP;
  }

  private static boolean isComparedOnlyByGetter(MessageLiteDescriptor descriptor, int tag) {
    FieldLiteDescriptor field = descriptor.findByFieldNumber(WireFormat.getTagFieldNumber(tag));
    if (field == null) {
      return false;
    }
    FieldLiteDescriptor.Type type = field.getProtoFieldType();
    if (type != FieldLiteDescriptor.Type.FLOAT
        && type != FieldLiteDescriptor.Type.DOUBLE
        && type != FieldLiteDescriptor.Type.STRING
        && type != FieldLiteDescriptor.Type.MESSAGE) {
      return false;
    }
    int wireType = WireFormat.getTagWireType(tag);
    // The parser keeps other wire types as unknown fields, and reads repeated floats and doubles
    // whether packed or not.
    return wireType == type.toWireFormatFieldType().getWireType()
        || (wireType == WireFormat.WIRETYPE_LENGTH_DELIMITED
            && field.getEncodingType() == EncodingType.LIST);
  }

  /** Groups a serialized message's fields by tag. */
  static ImmutableListMultimap<Integer, ByteString> rawFields(ByteString bytes) {
    return rawFields(bytes, tag -> true);
  }

  private static ImmutableListMultimap<Integer, ByteString> rawFields(
      ByteString bytes, IntPredicate isKept) {
    ImmutableListMultimap.Builder<Integer, ByteString> fields = ImmutableListMultimap.builder();
    CodedInputStream input = bytes.newCodedInput();
    try {
      for (int tag = input.readTag(); tag != 0; tag = input.readTag()) {
        int start = input.getTotalBytesRead();
        input.skipField(tag);
        if (isKept.test(tag)) {
          fields.put(tag, bytes.substring(start, input.getTotalBytesRead()));
        }
      }
    } catch (IOException e) {
      throw new IllegalArgumentException("Failed to decode proto message", e);
    }
    return fields.build();
  }

  ProtoLiteEquality(CelLiteDescriptorPool descriptorPool) {
    this.descriptorPool = checkNotNull(descriptorPool);
  }
}
