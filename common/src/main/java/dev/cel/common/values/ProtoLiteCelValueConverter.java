// Copyright 2025 Google LLC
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

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.base.Defaults;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.common.primitives.UnsignedLong;
import com.google.errorprone.annotations.Immutable;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.ExtensionRegistryLite;
import com.google.protobuf.Internal.EnumLite;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;
import com.google.protobuf.MessageLiteOrBuilder;
import com.google.protobuf.WireFormat;
import dev.cel.common.annotations.Internal;
import dev.cel.common.internal.CelLiteDescriptorPool;
import dev.cel.common.internal.WellKnownProto;
import dev.cel.protobuf.CelLiteDescriptor.FieldLiteDescriptor;
import dev.cel.protobuf.CelLiteDescriptor.FieldLiteDescriptor.EncodingType;
import dev.cel.protobuf.CelLiteDescriptor.FieldLiteDescriptor.JavaType;
import dev.cel.protobuf.CelLiteDescriptor.MessageLiteDescriptor;
import java.io.IOException;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * {@code ProtoLiteCelValueConverter} handles bidirectional conversion between native Java and
 * protobuf objects to {@link CelValue}. This converter is specifically designed for use with
 * lite-variants of protobuf messages.
 *
 * <p>Protobuf semantics take precedence for conversion. For example, CEL's TimestampValue will be
 * converted into Protobuf's Timestamp instead of java.time.Instant.
 *
 * <p>CEL Library Internals. Do Not Use.
 */
@Immutable
@Internal
public final class ProtoLiteCelValueConverter extends BaseProtoCelValueConverter {
  private static final String MAP_KEY_FIELD_NAME = "key";
  private static final String MAP_VALUE_FIELD_NAME = "value";
  static final int MAP_KEY_FIELD_NUMBER = 1;
  static final int MAP_VALUE_FIELD_NUMBER = 2;
  // Protobuf's default recursion limit, enforced separately where messages are walked outside the
  // parser, such as nested Anys and message equality.
  static final int MAX_MESSAGE_NESTING_DEPTH = 100;

  private final CelLiteDescriptorPool descriptorPool;
  private final ProtoLiteEquality protoLiteEquality;

  public static ProtoLiteCelValueConverter newInstance(
      CelLiteDescriptorPool celLiteDescriptorPool) {
    return new ProtoLiteCelValueConverter(celLiteDescriptorPool);
  }

  private static Object readPrimitiveField(
      CodedInputStream inputStream, FieldLiteDescriptor fieldDescriptor) throws IOException {
    switch (fieldDescriptor.getProtoFieldType()) {
      case SINT32:
        return (long) inputStream.readSInt32();
      case SINT64:
        return inputStream.readSInt64();
      case INT32:
      case ENUM:
        return (long) inputStream.readInt32();
      case INT64:
        return inputStream.readInt64();
      case UINT32:
        return UnsignedLong.fromLongBits(Integer.toUnsignedLong(inputStream.readUInt32()));
      case UINT64:
        return UnsignedLong.fromLongBits(inputStream.readUInt64());
      case BOOL:
        return inputStream.readBool();
      case FLOAT:
        return (double) inputStream.readFloat();
      case FIXED32:
        return UnsignedLong.fromLongBits(
            Integer.toUnsignedLong(inputStream.readRawLittleEndian32()));
      case SFIXED32:
        return (long) inputStream.readRawLittleEndian32();
      case DOUBLE:
        return inputStream.readDouble();
      case FIXED64:
        return UnsignedLong.fromLongBits(inputStream.readRawLittleEndian64());
      case SFIXED64:
        return inputStream.readRawLittleEndian64();
      default:
        throw new IllegalStateException(
            "Unexpected field type: " + fieldDescriptor.getProtoFieldType());
    }
  }

  private Object readLengthDelimitedField(
      CodedInputStream inputStream,
      FieldLiteDescriptor fieldDescriptor,
      @Nullable Object existingValue)
      throws IOException {
    FieldLiteDescriptor.Type fieldType = fieldDescriptor.getProtoFieldType();

    switch (fieldType) {
      case BYTES:
        return CelByteString.of(inputStream.readByteArray());
      case MESSAGE:
        return mergeOrReadMessageField(
            inputStream.readBytes(),
            fieldDescriptor.getFieldProtoTypeName(),
            existingValue,
            /* isView= */ true);
      case STRING:
        return inputStream.readStringRequireUtf8();
      default:
        throw new IllegalStateException("Unexpected field type: " + fieldType);
    }
  }

  // For bytes that don't alias another message's buffer (empty or freshly serialized).
  private Object readMessageField(ByteString bytes, String fieldProtoTypeName) {
    return mergeOrReadMessageField(
        bytes, fieldProtoTypeName, /* existingValue= */ null, /* isView= */ false);
  }

  private Object mergeOrReadMessageField(
      ByteString bytes, String fieldProtoTypeName, @Nullable Object existingValue, boolean isView) {
    MessageLiteDescriptor descriptor =
        descriptorPool.findDescriptor(fieldProtoTypeName).orElse(null);
    // Kept as raw bytes: unknown types have no descriptor, and map entries, which an Any's type URL
    // can name, have no builder.
    if (descriptor == null || descriptor.isMapEntry()) {
      if (existingValue instanceof RawProtoMessageLiteValue) {
        bytes = ((RawProtoMessageLiteValue) existingValue).toByteString().concat(bytes);
      }
      return RawProtoMessageLiteValue.create(bytes, fieldProtoTypeName, this, isView);
    }
    WellKnownProto wellKnownProto = WellKnownProto.getByTypeName(fieldProtoTypeName).orElse(null);
    if (isStructLike(wellKnownProto)) {
      if (existingValue instanceof ProtoMessageLiteValue) {
        bytes = ((ProtoMessageLiteValue) existingValue).toByteString().concat(bytes);
      }
      return ProtoMessageLiteValue.create(bytes, descriptor, this);
    }
    if (existingValue instanceof MessageLite) {
      return mergeMessageLite(((MessageLite) existingValue).toBuilder(), bytes, fieldProtoTypeName);
    }
    return parseMessageLite(bytes, descriptor);
  }

  // Unlike other WellKnownProtos (which unbox to CEL scalars/containers), FieldMask is
  // represented as a standard struct message so field selection (e.g., mask.paths) works.
  static boolean isStructLike(@Nullable WellKnownProto wellKnownProto) {
    return wellKnownProto == null || wellKnownProto == WellKnownProto.FIELD_MASK;
  }

  Object getDefaultCelValue(FieldLiteDescriptor fieldDescriptor) {
    return toRuntimeValue(getDefaultValue(fieldDescriptor));
  }

  // A selected field's default value: the one in the SelectField, else its type's.
  Object getDefaultCelValue(SelectField field, FieldLiteDescriptor fieldDescriptor) {
    return field.defaultValue() != null
        ? field.defaultValue()
        : getDefaultCelValue(fieldDescriptor);
  }

  static MessageLite parseMessageLite(ByteString bytes, MessageLiteDescriptor descriptor) {
    if (bytes.isEmpty()) {
      return descriptor.newMessageBuilder().getDefaultInstanceForType();
    }
    return mergeMessageLite(descriptor.newMessageBuilder(), bytes, descriptor.getProtoTypeName());
  }

  static MessageLite mergeMessageLite(
      MessageLite.Builder builder, ByteString bytes, String protoTypeName) {
    try {
      return builder.mergeFrom(bytes, ExtensionRegistryLite.getEmptyRegistry()).build();
    } catch (IOException e) {
      throw newDecodeException(protoTypeName, e);
    }
  }

  @Override
  public Object toRuntimeValue(Object value) {
    checkNotNull(value);
    if (value instanceof MessageLite) {
      MessageLite msg = (MessageLite) value;

      MessageLiteDescriptor descriptor = descriptorPool.findDescriptor(msg).orElse(null);
      if (descriptor == null) {
        return RawProtoMessageLiteValue.create(msg.toByteString(), this);
      }
      return toRuntimeValue(msg, descriptor);
    }

    return super.toRuntimeValue(value);
  }

  private Object toRuntimeValue(MessageLite msg, MessageLiteDescriptor descriptor) {
    WellKnownProto wellKnownProto =
        WellKnownProto.getByTypeName(descriptor.getProtoTypeName()).orElse(null);
    if (isStructLike(wellKnownProto)) {
      return ProtoMessageLiteValue.create(msg, descriptor, this);
    }

    return fromWellKnownProto(msg, checkNotNull(wellKnownProto));
  }

  /** Returns whether {@code x} and {@code y} are equal in CEL, if they are messages it knows. */
  public Optional<Boolean> messageEquals(MessageLite x, MessageLite y) {
    MessageLiteDescriptor descriptor = descriptorPool.findDescriptor(x).orElse(null);
    if (x.getClass() != y.getClass()) {
      return descriptor != null || descriptorPool.findDescriptor(y).isPresent()
          ? Optional.of(false)
          : Optional.empty();
    }
    return descriptor == null
        ? Optional.empty()
        : Optional.of(protoLiteEquality.equals(x, y, descriptor));
  }

  /** Returns a hash code for {@code message} consistent with {@link #messageEquals}. */
  public Optional<Integer> messageHashCode(MessageLite message) {
    return descriptorPool
        .findDescriptor(message)
        .map(descriptor -> protoLiteEquality.hashCode(message, descriptor));
  }

  @Override
  protected Object fromWellKnownProto(MessageLiteOrBuilder msg, WellKnownProto wellKnownProto) {
    if (wellKnownProto != WellKnownProto.ANY_VALUE) {
      return super.fromWellKnownProto(msg, wellKnownProto);
    }
    Any any = (Any) msg;
    for (int depth = 0; depth < MAX_MESSAGE_NESTING_DEPTH; depth++) {
      String typeUrl = any.getTypeUrl();
      String typeName =
          typeNameOf(typeUrl)
              .orElseThrow(() ->
                  new IllegalArgumentException(
                      "Unpacking failed for message: google.protobuf.Any (malformed type URL: '"
                          + typeUrl
                          + "')"));
      // Same path as a message field.
      Object unpacked = readMessageField(any.getValue(), typeName);
      if (!(unpacked instanceof Any)) {
        return finalizeFieldValue(unpacked);
      }
      any = (Any) unpacked;
    }
    throw new IllegalArgumentException(
        "Unpacking failed for message: google.protobuf.Any (nesting exceeds "
            + MAX_MESSAGE_NESTING_DEPTH
            + ")");
  }

  private Object getDefaultValue(FieldLiteDescriptor fieldDescriptor) {
    EncodingType encodingType = fieldDescriptor.getEncodingType();
    switch (encodingType) {
      case LIST:
        return ImmutableList.of();
      case MAP:
        return ImmutableMap.of();
      case SINGULAR:
        return getScalarDefaultValue(fieldDescriptor);
    }
    throw new IllegalStateException("Unexpected encoding type: " + encodingType);
  }

  private Object getScalarDefaultValue(FieldLiteDescriptor fieldDescriptor) {
    JavaType type = fieldDescriptor.getJavaType();
    switch (type) {
      case INT:
        return (fieldDescriptor.getProtoFieldType().equals(FieldLiteDescriptor.Type.UINT32)
                || fieldDescriptor.getProtoFieldType().equals(FieldLiteDescriptor.Type.FIXED32))
            ? UnsignedLong.ZERO
            : Defaults.defaultValue(long.class);
      case LONG:
        return (fieldDescriptor.getProtoFieldType().equals(FieldLiteDescriptor.Type.UINT64)
                || fieldDescriptor.getProtoFieldType().equals(FieldLiteDescriptor.Type.FIXED64))
            ? UnsignedLong.ZERO
            : Defaults.defaultValue(long.class);
      case ENUM:
        return Defaults.defaultValue(long.class);
      case FLOAT:
        return Defaults.defaultValue(float.class);
      case DOUBLE:
        return Defaults.defaultValue(double.class);
      case BOOLEAN:
        return Defaults.defaultValue(boolean.class);
      case STRING:
        return "";
      case BYTE_STRING:
        return CelByteString.EMPTY;
      case MESSAGE:
        String fieldProtoTypeName = fieldDescriptor.getFieldProtoTypeName();
        if (WellKnownProto.isWrapperType(fieldProtoTypeName)) {
          return NullValue.NULL_VALUE;
        }
        return readMessageField(ByteString.EMPTY, fieldProtoTypeName);
    }
    throw new IllegalStateException("Unexpected java type: " + type);
  }

  private Map.Entry<Object, Object> readSingleMapEntry(
      CodedInputStream inputStream,
      FieldLiteDescriptor keyDescriptor,
      FieldLiteDescriptor valueDescriptor)
      throws IOException {
    int length = inputStream.readInt32();
    int oldLimit = inputStream.pushLimit(length);
    Object key = null;
    Object value = null;
    while (inputStream.getBytesUntilLimit() > 0) {
      int tag = inputStream.readTag();
      int tagWireType = WireFormat.getTagWireType(tag);
      int fieldNumber = WireFormat.getTagFieldNumber(tag);
      if (fieldNumber == keyDescriptor.getFieldNumber()) {
        key = readSingularField(tagWireType, inputStream, keyDescriptor, key);
      } else if (fieldNumber == valueDescriptor.getFieldNumber()) {
        value = readSingularField(tagWireType, inputStream, valueDescriptor, value);
      } else {
        skipWireField(tag, inputStream);
      }
    }
    inputStream.popLimit(oldLimit);
    if (key == null) {
      key = getDefaultCelValue(keyDescriptor);
    }
    if (value == null) {
      // Map values have no presence, so a missing message (even a wrapper) is empty, not null.
      value =
          valueDescriptor.getJavaType().equals(JavaType.MESSAGE)
              ? readMessageField(ByteString.EMPTY, valueDescriptor.getFieldProtoTypeName())
              : getDefaultCelValue(valueDescriptor);
    }

    return new AbstractMap.SimpleImmutableEntry<>(key, value);
  }

  /**
   * Decodes only {@code fieldDescriptor}'s occurrences in {@code bytes} into its CEL value,
   * skipping every other field. Returns null if the field is absent (or a repeated field has only
   * empty packed records on the wire).
   */
  @Nullable Object readField(
      ByteString bytes, String protoTypeName, FieldLiteDescriptor fieldDescriptor) {
    return scanField(bytes, protoTypeName, fieldDescriptor, null, null);
  }

  /** Reads {@code field} using the type information it carries. */
  private @Nullable Object readField(ByteString bytes, String protoTypeName, SelectField field) {
    SelectField.MapEntrySpec mapEntrySpec = field.mapEntrySpec();
    if (mapEntrySpec == null) {
      return readField(bytes, protoTypeName, newFieldDescriptor(field));
    }
    // The map entry type has no descriptor either, so its key and value are described by the spec.
    return scanField(
        bytes,
        protoTypeName,
        newFieldDescriptor(field),
        newFieldDescriptor(
            MAP_KEY_FIELD_NUMBER,
            MAP_KEY_FIELD_NAME,
            EncodingType.SINGULAR,
            mapEntrySpec.keyTypeCode(),
            /* protoTypeName= */ ""),
        newFieldDescriptor(
            MAP_VALUE_FIELD_NUMBER,
            MAP_VALUE_FIELD_NAME,
            EncodingType.SINGULAR,
            mapEntrySpec.valueTypeCode(),
            field.protoTypeName()));
  }

  /** Scans for {@code fieldDescriptor}; null map entry descriptors are looked up in the pool. */
  private @Nullable Object scanField(
      ByteString bytes,
      String protoTypeName,
      FieldLiteDescriptor fieldDescriptor,
      @Nullable FieldLiteDescriptor keyDescriptor,
      @Nullable FieldLiteDescriptor valueDescriptor) {
    if (fieldDescriptor.getProtoFieldType().equals(FieldLiteDescriptor.Type.GROUP)) {
      throw new UnsupportedOperationException("Groups are not supported");
    }
    CodedInputStream inputStream = bytes.newCodedInput();
    // Submessages alias bytes; unwrapping parses or copies them, so no view outlives evaluation.
    inputStream.enableAliasing(true);
    int targetFieldNumber = fieldDescriptor.getFieldNumber();
    Object fieldValue = null;
    try {
      for (int tag = inputStream.readTag(); tag != 0; tag = inputStream.readTag()) {
        if (WireFormat.getTagFieldNumber(tag) != targetFieldNumber) {
          skipWireField(tag, inputStream);
          continue;
        }
        int tagWireType = WireFormat.getTagWireType(tag);
        switch (fieldDescriptor.getEncodingType()) {
          case SINGULAR:
            fieldValue = readSingularField(tagWireType, inputStream, fieldDescriptor, fieldValue);
            break;
          case LIST:
            fieldValue = readRepeatedField(tagWireType, inputStream, fieldDescriptor, fieldValue);
            break;
          case MAP:
            if (keyDescriptor == null) {
              // Looked up at the first entry since an absent map needs no entry descriptor.
              MessageLiteDescriptor entryDescriptor =
                  descriptorPool.getDescriptorOrThrow(fieldDescriptor.getFieldProtoTypeName());
              keyDescriptor = entryDescriptor.getByFieldNumberOrThrow(MAP_KEY_FIELD_NUMBER);
              valueDescriptor = entryDescriptor.getByFieldNumberOrThrow(MAP_VALUE_FIELD_NUMBER);
            }
            fieldValue =
                readMapField(
                    tagWireType,
                    inputStream,
                    fieldDescriptor,
                    keyDescriptor,
                    valueDescriptor,
                    fieldValue);
            break;
        }
      }
    } catch (IOException e) {
      throw newDecodeException(protoTypeName, e);
    }
    return fieldValue == null ? null : finalizeFieldValue(fieldValue);
  }

  /**
   * Selects {@code field}, which its message's descriptor doesn't have, from {@code bytes} by the
   * type information it carries. Returns the field's default value if it's absent.
   */
  Object selectByFieldNumber(ByteString bytes, String protoTypeName, SelectField field) {
    Object fieldValue = readField(bytes, protoTypeName, field);
    return fieldValue != null ? fieldValue : getDefaultCelValue(field, newFieldDescriptor(field));
  }

  /**
   * Finds {@code field}, which its message's descriptor doesn't have, in {@code bytes} by the type
   * information it carries. A field without a type code is decoded as a message.
   */
  Optional<Object> findByFieldNumber(ByteString bytes, String protoTypeName, SelectField field) {
    return Optional.ofNullable(readField(bytes, protoTypeName, field));
  }

  /** Returns whether {@code field}, unknown to its message's descriptor, is in {@code bytes}. */
  boolean hasFieldByNumber(ByteString bytes, String protoTypeName, SelectField field) {
    return hasFieldByNumber(bytes, protoTypeName, field, newFieldDescriptor(field));
  }

  /** Like the overload above, for a field its message's descriptor has. */
  boolean hasFieldByNumber(
      ByteString bytes,
      String protoTypeName,
      SelectField field,
      FieldLiteDescriptor fieldDescriptor) {
    if (fieldDescriptor.getProtoFieldType().equals(FieldLiteDescriptor.Type.GROUP)) {
      throw new UnsupportedOperationException("Groups are not supported");
    }
    boolean isPackableList =
        fieldDescriptor.getEncodingType().equals(EncodingType.LIST) && isPackable(fieldDescriptor);
    CodedInputStream inputStream = bytes.newCodedInput();
    try {
      for (int tag = inputStream.readTag(); tag != 0; tag = inputStream.readTag()) {
        if (WireFormat.getTagFieldNumber(tag) != field.fieldNumber()) {
          skipWireField(tag, inputStream);
          continue;
        }
        int tagWireType = WireFormat.getTagWireType(tag);
        // In protobuf wire format, a zero-length entry for a singular field (e.g. empty string,
        // bytes, or empty submessage) represents explicit presence on the wire. Only packed
        // repeated fields with empty payload represent an empty/absent collection.
        if (isPackableList && tagWireType == WireFormat.WIRETYPE_LENGTH_DELIMITED) {
          int length = inputStream.readInt32();
          inputStream.skipRawBytes(length);
          if (length > 0) {
            return true;
          }
          continue;
        }
        skipWireField(tag, inputStream);
        return true;
      }
    } catch (IOException e) {
      throw newDecodeException(protoTypeName, e);
    }
    return false;
  }

  /**
   * Reads {@code fieldDescriptor} of {@code message} with its generated getter rather than from
   * wire bytes: its CEL value, or null if it's absent.
   */
  @Nullable Object readFieldByGetter(
      ProtoMessageLiteValue message, FieldLiteDescriptor fieldDescriptor) {
    Object value = readGetter(message, fieldDescriptor.getFieldNumber());
    if (value == null) {
      return null;
    }
    switch (fieldDescriptor.getEncodingType()) {
      case LIST:
        List<?> list = (List<?>) value;
        switch (fieldDescriptor.getProtoFieldType()) {
          case INT64:
          case SINT64:
          case SFIXED64:
          case DOUBLE:
          case BOOL:
          case STRING:
            // These elements are their own CEL values, so the immutable list needn't be copied.
            return CelPreAdaptedList.wrap(list);
          default:
            break;
        }
        ImmutableList.Builder<Object> listBuilder =
            ImmutableList.builderWithExpectedSize(list.size());
        for (int i = 0; i < list.size(); i++) {
          listBuilder.add(fromGetterValue(list.get(i), fieldDescriptor));
        }
        return listBuilder.build();
      case MAP:
        Map<?, ?> map = (Map<?, ?>) value;
        MessageLiteDescriptor entryDescriptor =
            descriptorPool.getDescriptorOrThrow(fieldDescriptor.getFieldProtoTypeName());
        FieldLiteDescriptor keyDescriptor =
            entryDescriptor.getByFieldNumberOrThrow(MAP_KEY_FIELD_NUMBER);
        FieldLiteDescriptor valueDescriptor =
            entryDescriptor.getByFieldNumberOrThrow(MAP_VALUE_FIELD_NUMBER);
        ImmutableMap.Builder<Object, Object> mapBuilder =
            ImmutableMap.builderWithExpectedSize(map.size());
        for (Map.Entry<?, ?> entry : map.entrySet()) {
          mapBuilder.put(
              fromGetterValue(entry.getKey(), keyDescriptor),
              fromGetterValue(entry.getValue(), valueDescriptor));
        }
        return mapBuilder.buildOrThrow();
      case SINGULAR:
        return fromGetterValue(value, fieldDescriptor);
    }
    throw new IllegalStateException(
        "Unexpected encoding type: " + fieldDescriptor.getEncodingType());
  }

  /**
   * Like {@link OptimizedSelectable#selectPath}: walks {@code message}'s in-memory submessages
   * through their getters without wrapping them, then selects the rest from the last one reached.
   */
  Object selectPath(ProtoMessageLiteValue message, ImmutableList<SelectField> fields, int from) {
    MessageLite current = message.rawValue();
    MessageLiteDescriptor descriptor = message.descriptor();
    if (current == null || !descriptor.hasGetters()) {
      // Only in-memory messages read through generated getters can be walked.
      return OptimizedSelectTraversal.qualify(
          message.selectByFieldNumber(fields.get(from)), fields, from + 1);
    }
    int i = from;
    // Walks submessages up to the one holding the last field, stopping at one that's unset or has
    // no descriptor with getters, such as well-known types.
    while (i < fields.size() - 1) {
      Object submessage = descriptor.getFieldValue(current, fields.get(i).fieldNumber());
      if (!(submessage instanceof MessageLite)) {
        break;
      }
      Optional<MessageLiteDescriptor> submessageDescriptor =
          descriptorPool
              .findDescriptor((MessageLite) submessage)
              .filter(MessageLiteDescriptor::hasGetters);
      if (!submessageDescriptor.isPresent()) {
        break;
      }
      current = (MessageLite) submessage;
      descriptor = submessageDescriptor.get();
      i++;
    }
    // Selects the next field from the last message reached, or from this one if none was.
    ProtoMessageLiteValue reached = message;
    if (i > from) {
      reached = ProtoMessageLiteValue.create(current, descriptor, this);
    }
    return OptimizedSelectTraversal.qualify(
        reached.selectByFieldNumber(fields.get(i)), fields, i + 1);
  }

  /** Like {@link #hasFieldByNumber}, through the field's generated getter. */
  boolean hasByGetter(ProtoMessageLiteValue message, SelectField field) {
    return readGetter(message, field.fieldNumber()) != null;
  }

  // A field's value as its getter returns it, or null if it's unset or an empty repeated or map.
  private static @Nullable Object readGetter(ProtoMessageLiteValue message, int fieldNumber) {
    Object value =
        message.descriptor().getFieldValue(checkNotNull(message.rawValue()), fieldNumber);
    boolean isEmpty =
        (value instanceof List && ((List<?>) value).isEmpty())
            || (value instanceof Map && ((Map<?, ?>) value).isEmpty());
    return isEmpty ? null : value;
  }

  // Converts a field's (or element's) Java value as returned by its getter to its CEL value.
  private Object fromGetterValue(Object value, FieldLiteDescriptor fieldDescriptor) {
    switch (fieldDescriptor.getProtoFieldType()) {
      case UINT32:
      case FIXED32:
        return UnsignedLong.fromLongBits(Integer.toUnsignedLong((Integer) value));
      case UINT64:
      case FIXED64:
        return UnsignedLong.fromLongBits((Long) value);
      case ENUM:
        // Open enums are read as their numbers; closed ones as enum constants.
        return value instanceof Integer
            ? ((Integer) value).longValue()
            : (long) ((EnumLite) value).getNumber();
      case MESSAGE:
        MessageLite message = (MessageLite) value;
        MessageLiteDescriptor descriptor = descriptorPool.findDescriptor(message).orElse(null);
        // Not a class the pool knows (e.g. another version of its type): read its own bytes.
        return descriptor != null
            ? toRuntimeValue(message, descriptor)
            : readMessageField(message.toByteString(), fieldDescriptor.getFieldProtoTypeName());
      default:
        return super.toRuntimeValue(value);
    }
  }

  /** Describes {@code field} by the type information it carries, built once and kept on it. */
  private static FieldLiteDescriptor newFieldDescriptor(SelectField field) {
    Object cached = field.liteFieldDescriptor();
    if (cached != null) {
      return (FieldLiteDescriptor) cached;
    }
    // Only presence tests omit the type code: their presence check doesn't depend on the type, and
    // the fields they navigate through are messages, as are map entries.
    boolean isMap = field.mapEntrySpec() != null;
    boolean isMessage = isMap || field.typeCode() == SelectField.NO_TYPE_CODE;
    FieldLiteDescriptor fieldDescriptor =
        newFieldDescriptor(
            field.fieldNumber(),
            field.fieldName(),
            isMap
                ? EncodingType.MAP
                : (field.defaultValue() instanceof List
                    ? EncodingType.LIST
                    : EncodingType.SINGULAR),
            isMessage ? SelectField.MESSAGE_TYPE_CODE : field.typeCode(),
            field.protoTypeName());
    field.setLiteFieldDescriptor(fieldDescriptor);
    return fieldDescriptor;
  }

  private static FieldLiteDescriptor newFieldDescriptor(
      int fieldNumber,
      String fieldName,
      EncodingType encodingType,
      int typeCode,
      String protoTypeName) {
    return new FieldLiteDescriptor(
        fieldNumber,
        fieldName,
        encodingType,
        FieldLiteDescriptor.Type.forNumber(typeCode),
        /* isPacked= */ false,
        protoTypeName);
  }

  /**
   * Converts a value accumulated while scanning a field into its final immutable form.
   *
   * <p>Repeated and map fields accumulate into mutable containers, which are copied into immutable
   * ones. Well-known types other than FieldMask (see {@link #isStructLike}) are kept as parsed
   * {@link MessageLite}s until the scan completes, so that split occurrences can be merged and map
   * values replaced by a repeated key are never converted. All other messages are wrapped as CEL
   * values as soon as they are read.
   */
  private Object finalizeFieldValue(Object accumulatedValue) {
    if (accumulatedValue instanceof List) {
      ImmutableList<?> list = ImmutableList.copyOf((List<?>) accumulatedValue);
      return Iterables.any(list, MessageLite.class::isInstance) ? toRuntimeValue(list) : list;
    }
    if (accumulatedValue instanceof Map) {
      ImmutableMap<?, ?> map = ImmutableMap.copyOf((Map<?, ?>) accumulatedValue);
      return Iterables.any(map.values(), MessageLite.class::isInstance) ? toRuntimeValue(map) : map;
    }
    return accumulatedValue instanceof MessageLite
        ? toRuntimeValue(accumulatedValue)
        : accumulatedValue;
  }

  private Object readSingularField(
      int tagWireType,
      CodedInputStream inputStream,
      FieldLiteDescriptor fieldDescriptor,
      @Nullable Object existingValue)
      throws IOException {
    checkWireType(tagWireType, fieldDescriptor);
    if (tagWireType == WireFormat.WIRETYPE_LENGTH_DELIMITED) {
      return readLengthDelimitedField(inputStream, fieldDescriptor, existingValue);
    }
    return readPrimitiveField(inputStream, fieldDescriptor);
  }

  // Safe because LIST fields only ever store an ArrayList as their accumulated value.
  @SuppressWarnings("unchecked")
  private @Nullable List<Object> readRepeatedField(
      int tagWireType,
      CodedInputStream inputStream,
      FieldLiteDescriptor fieldDescriptor,
      @Nullable Object existingValue)
      throws IOException {
    List<Object> repeatedValues = (List<Object>) existingValue;
    // Parsers must accept both packed and unpacked encodings of a packable repeated field,
    // regardless of whether the field is declared as packed.
    if (tagWireType == WireFormat.WIRETYPE_LENGTH_DELIMITED && isPackable(fieldDescriptor)) {
      return readPackedRepeatedFields(inputStream, fieldDescriptor, repeatedValues);
    }
    Object element =
        readSingularField(tagWireType, inputStream, fieldDescriptor, /* existingValue= */ null);
    if (repeatedValues == null) {
      repeatedValues = new ArrayList<>();
    }
    repeatedValues.add(element);
    return repeatedValues;
  }

  private static @Nullable List<Object> readPackedRepeatedFields(
      CodedInputStream inputStream,
      FieldLiteDescriptor fieldDescriptor,
      @Nullable List<Object> repeatedValues)
      throws IOException {
    int length = inputStream.readInt32();
    if (length == 0) {
      return repeatedValues;
    }
    int oldLimit = inputStream.pushLimit(length);
    if (repeatedValues == null) {
      repeatedValues = new ArrayList<>();
    }
    while (inputStream.getBytesUntilLimit() > 0) {
      repeatedValues.add(readPrimitiveField(inputStream, fieldDescriptor));
    }
    inputStream.popLimit(oldLimit);
    return repeatedValues;
  }

  // Safe because MAP fields only ever store a LinkedHashMap as their accumulated value.
  @SuppressWarnings("unchecked")
  private Map<Object, Object> readMapField(
      int tagWireType,
      CodedInputStream inputStream,
      FieldLiteDescriptor fieldDescriptor,
      FieldLiteDescriptor keyDescriptor,
      FieldLiteDescriptor valueDescriptor,
      @Nullable Object existingValue)
      throws IOException {
    checkWireType(tagWireType, fieldDescriptor);
    Map<Object, Object> mapValues =
        existingValue != null ? (Map<Object, Object>) existingValue : new LinkedHashMap<>();
    Map.Entry<Object, Object> mapEntry =
        readSingleMapEntry(inputStream, keyDescriptor, valueDescriptor);
    mapValues.put(mapEntry.getKey(), mapEntry.getValue());
    return mapValues;
  }

  /**
   * Throws if a known field was encoded with a wire type that doesn't match its declared type.
   *
   * <p>This is deliberately stricter than protobuf-java, which parses such a field as an unknown
   * field. A mismatch indicates an incompatible schema change or corrupt bytes, so decoding fails
   * rather than silently dropping or misreading the value.
   */
  private static void checkWireType(int tagWireType, FieldLiteDescriptor fieldDescriptor)
      throws InvalidProtocolBufferException {
    if (tagWireType == WireFormat.WIRETYPE_START_GROUP
        || tagWireType == WireFormat.WIRETYPE_END_GROUP) {
      throw new UnsupportedOperationException("Groups are not supported");
    }
    FieldLiteDescriptor.Type fieldType = fieldDescriptor.getProtoFieldType();
    if (tagWireType != fieldType.toWireFormatFieldType().getWireType()) {
      throw new InvalidProtocolBufferException(
          String.format(
              "Field '%s' (number %d) of type %s has unexpected wire type %d",
              fieldDescriptor.getFieldName(),
              fieldDescriptor.getFieldNumber(),
              fieldType,
              tagWireType));
    }
  }

  private static boolean isPackable(FieldLiteDescriptor fieldDescriptor) {
    return fieldDescriptor.getProtoFieldType().toWireFormatFieldType().isPackable();
  }

  static Optional<String> typeNameOf(String typeUrl) {
    int pos = typeUrl.lastIndexOf('/');
    return pos < 0 || pos == typeUrl.length() - 1
        ? Optional.empty()
        : Optional.of(typeUrl.substring(pos + 1));
  }

  private static void skipWireField(int tag, CodedInputStream inputStream) throws IOException {
    int tagWireType = WireFormat.getTagWireType(tag);
    if (tagWireType == WireFormat.WIRETYPE_START_GROUP
        || tagWireType == WireFormat.WIRETYPE_END_GROUP) {
      throw new UnsupportedOperationException("Groups are not supported");
    }
    inputStream.skipField(tag);
  }

  private static IllegalArgumentException newDecodeException(String protoTypeName, IOException e) {
    return new IllegalArgumentException(
        "Failed to decode proto message of type: " + protoTypeName, e);
  }

  private ProtoLiteCelValueConverter(CelLiteDescriptorPool celLiteDescriptorPool) {
    this.descriptorPool = checkNotNull(celLiteDescriptorPool);
    this.protoLiteEquality = new ProtoLiteEquality(celLiteDescriptorPool);
  }
}
