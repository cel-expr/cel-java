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

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static dev.cel.common.values.RawProtoMessageLiteValueTest.encode;
import static java.util.Arrays.stream;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.DoubleValue;
import com.google.protobuf.Duration;
import com.google.protobuf.ExtensionRegistryLite;
import com.google.protobuf.FloatValue;
import com.google.protobuf.Int32Value;
import com.google.protobuf.Int64Value;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.ListValue;
import com.google.protobuf.Message;
import com.google.protobuf.MessageLite;
import com.google.protobuf.NullValue;
import com.google.protobuf.Struct;
import com.google.protobuf.Timestamp;
import com.google.protobuf.Value;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import com.google.testing.junit.testparameterinjector.TestParameterValuesProvider;
import dev.cel.common.CelDescriptorUtil;
import dev.cel.common.internal.CelLiteDescriptorPool;
import dev.cel.common.internal.DefaultDescriptorPool;
import dev.cel.common.internal.DefaultLiteDescriptorPool;
import dev.cel.common.internal.DefaultMessageFactory;
import dev.cel.common.internal.DynamicProto;
import dev.cel.common.internal.ProtoEquality;
import dev.cel.common.values.RawProtoMessageLiteValueTest.WireWriter;
import dev.cel.expr.conformance.proto2.TestAllTypes.NestedGroup;
import dev.cel.expr.conformance.proto2.TestRequired;
import dev.cel.expr.conformance.proto2.TestRequiredCelDescriptor;
import dev.cel.expr.conformance.proto3.NestedTestAllTypes;
import dev.cel.expr.conformance.proto3.NestedTestAllTypesCelDescriptor;
import dev.cel.expr.conformance.proto3.TestAllTypes;
import dev.cel.expr.conformance.proto3.TestAllTypes.NestedEnum;
import dev.cel.expr.conformance.proto3.TestAllTypes.NestedMessage;
import dev.cel.expr.conformance.proto3.TestAllTypesCelDescriptor;
import java.util.Optional;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(TestParameterInjector.class)
public final class ProtoLiteEqualityTest {

  private static final CelLiteDescriptorPool DESCRIPTOR_POOL =
      DefaultLiteDescriptorPool.newInstance(
          TestAllTypesCelDescriptor.getDescriptor(),
          NestedTestAllTypesCelDescriptor.getDescriptor(),
          dev.cel.expr.conformance.proto2.TestAllTypesCelDescriptor.getDescriptor(),
          dev.cel.expr.conformance.proto2.NestedTestAllTypesCelDescriptor.getDescriptor(),
          TestRequiredCelDescriptor.getDescriptor());

  private static final ProtoLiteCelValueConverter CONVERTER =
      ProtoLiteCelValueConverter.newInstance(DESCRIPTOR_POOL);

  private static final ProtoEquality PROTO_EQUALITY =
      new ProtoEquality(
          DynamicProto.create(
              DefaultMessageFactory.create(
                  DefaultDescriptorPool.create(
                      CelDescriptorUtil.getAllDescriptorsFromFileDescriptor(
                          TestAllTypes.getDescriptor().getFile(),
                          dev.cel.expr.conformance.proto2.TestAllTypes.getDescriptor()
                              .getFile())))));

  @Test
  public void equals_matchesProtoEqualityOracle(@TestParameter OracleTestCase testCase) {
    assertThat(CONVERTER.messageEquals(testCase.x, testCase.y)).hasValue(testCase.expected);
    assertThat(CONVERTER.messageEquals(testCase.y, testCase.x)).hasValue(testCase.expected);
    assertThat(PROTO_EQUALITY.equals(testCase.x, testCase.y)).isEqualTo(testCase.expected);
    assertThat(PROTO_EQUALITY.equals(testCase.y, testCase.x)).isEqualTo(testCase.expected);
  }

  @Test
  public void messageHashCode_equalMessages_hashAlike(
      @TestParameter(valuesProvider = EqualOracleTestCases.class) OracleTestCase testCase) {
    Optional<Integer> hashX = CONVERTER.messageHashCode(testCase.x);

    assertThat(hashX).isPresent();
    assertThat(CONVERTER.messageHashCode(testCase.y)).isEqualTo(hashX);
  }

  @Test
  public void equals_closedEnumMapEntryOutOfRange_divergesFromFullProto() {
    dev.cel.expr.conformance.proto2.TestAllTypes withUnknownMapEnum =
        parse(
            dev.cel.expr.conformance.proto2.TestAllTypes.getDefaultInstance(),
            out ->
                out.writeBytes(
                    dev.cel.expr.conformance.proto2.TestAllTypes.MAP_INT32_ENUM_FIELD_NUMBER,
                    encode(entry -> {
                      entry.writeInt32(1, 1);
                      entry.writeEnum(2, 999);
                    })));
    dev.cel.expr.conformance.proto2.TestAllTypes empty =
        dev.cel.expr.conformance.proto2.TestAllTypes.getDefaultInstance();

    assertThat(CONVERTER.messageEquals(withUnknownMapEnum, empty)).hasValue(true);
    assertThat(PROTO_EQUALITY.equals(withUnknownMapEnum, empty)).isFalse();
  }

  @Test
  public void equals_any_divergesFromFullProto(@TestParameter AnyDivergentTestCase testCase) {
    assertThat(CONVERTER.messageEquals(testCase.x, testCase.y)).hasValue(testCase.expected);
    assertThat(CONVERTER.messageEquals(testCase.y, testCase.x)).hasValue(testCase.expected);
  }

  @Test
  public void equals_nestingDepthExceedsLimit_throws(@TestParameter DepthTestCase testCase) {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> CONVERTER.messageEquals(testCase.message, testCase.message));

    assertThat(thrown).hasMessageThat().isEqualTo("Message nesting exceeds 100");
  }

  @Test
  public void messageEquals_partialPool_claimsOnlyKnownTypes() {
    ProtoLiteCelValueConverter converter =
        ProtoLiteCelValueConverter.newInstance(
            DefaultLiteDescriptorPool.newInstance(NestedTestAllTypesCelDescriptor.getDescriptor()));
    NestedTestAllTypes known = NestedTestAllTypes.getDefaultInstance();
    TestAllTypes unknownA = TestAllTypes.getDefaultInstance();
    dev.cel.expr.conformance.proto2.TestAllTypes unknownB =
        dev.cel.expr.conformance.proto2.TestAllTypes.getDefaultInstance();

    assertThat(converter.messageEquals(known, unknownA)).hasValue(false);
    assertThat(converter.messageEquals(unknownA, known)).hasValue(false);
    assertThat(converter.messageEquals(unknownA, unknownB)).isEmpty();
    assertThat(converter.messageEquals(unknownA, unknownA)).isEmpty();
    assertThat(converter.messageHashCode(unknownA)).isEmpty();
  }

  @Test
  public void messageEquals_unregisteredSubmessage_comparesByBytes() {
    ProtoLiteCelValueConverter converter =
        ProtoLiteCelValueConverter.newInstance(
            DefaultLiteDescriptorPool.newInstance(NestedTestAllTypesCelDescriptor.getDescriptor()));
    NestedTestAllTypes x =
        NestedTestAllTypes.newBuilder()
            .setPayload(TestAllTypes.newBuilder().setSingleDouble(Double.NaN))
            .build();
    NestedTestAllTypes y = x;
    NestedTestAllTypes z =
        NestedTestAllTypes.newBuilder()
            .setPayload(TestAllTypes.newBuilder().setSingleDouble(1.0))
            .build();

    assertThat(converter.messageEquals(x, y)).hasValue(true);
    assertThat(converter.messageEquals(x, z)).hasValue(false);
    assertThat(converter.messageHashCode(x)).isEqualTo(converter.messageHashCode(y));
  }

  @Test
  public void hashCode_unequalMessages_hashApart(@TestParameter UnequalHashTestCase testCase) {
    Optional<Integer> hashX = CONVERTER.messageHashCode(testCase.x);
    Optional<Integer> hashY = CONVERTER.messageHashCode(testCase.y);

    assertThat(hashX).isPresent();
    assertThat(hashY).isPresent();
    assertThat(hashX).isNotEqualTo(hashY);
  }

  @Test
  public void hashCode_nestingDepthExceedsLimit_throws(
      @TestParameter({"MESSAGE", "LIST_VALUE"}) DepthTestCase testCase) {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class, () -> CONVERTER.messageHashCode(testCase.message));

    assertThat(thrown).hasMessageThat().isEqualTo("Message nesting exceeds 100");
  }

  @SuppressWarnings("unchecked") // getParserForType parses the prototype's own type.
  private static <T extends MessageLite> T parse(T prototype, WireWriter writer) {
    try {
      return (T)
          prototype
              .getParserForType()
              .parseFrom(encode(writer), ExtensionRegistryLite.getEmptyRegistry());
    } catch (InvalidProtocolBufferException e) {
      throw new AssertionError(e);
    }
  }

  private static dev.cel.expr.conformance.proto2.TestAllTypes proto2Double(double value) {
    return dev.cel.expr.conformance.proto2.TestAllTypes.newBuilder().setSingleDouble(value).build();
  }

  private static Value number(double value) {
    return Value.newBuilder().setNumberValue(value).build();
  }

  private static Any any(String typeUrl, ByteString value) {
    return Any.newBuilder().setTypeUrl(typeUrl).setValue(value).build();
  }

  private static Value nestedListValue(int listDepth, double leaf) {
    Value current = number(leaf);
    for (int i = 0; i < listDepth; i++) {
      current = Value.newBuilder().setListValue(ListValue.newBuilder().addValues(current)).build();
    }
    return current;
  }

  private static Any nestedAny(int anyDepth) {
    Any current = Any.pack(TestAllTypes.newBuilder().setSingleInt32(1).build());
    for (int i = 1; i < anyDepth; i++) {
      current = Any.pack(current);
    }
    return current;
  }

  private static ByteString mapInt32StringEntry(int key, String value) {
    return encode(out -> {
      out.writeInt32(1, key);
      out.writeString(2, value);
    });
  }

  private static NestedTestAllTypes nestedMessage(int childCount) {
    NestedTestAllTypes current =
        NestedTestAllTypes.newBuilder()
            .setPayload(TestAllTypes.newBuilder().setSingleInt32(1))
            .build();
    for (int i = 0; i < childCount; i++) {
      current = NestedTestAllTypes.newBuilder().setChild(current).build();
    }
    return current;
  }

  private static dev.cel.expr.conformance.proto2.NestedTestAllTypes proto2NestedDouble(
      double value) {
    return dev.cel.expr.conformance.proto2.NestedTestAllTypes.newBuilder()
        .setPayload(proto2Double(value))
        .build();
  }

  private static dev.cel.expr.conformance.proto2.TestAllTypes populatedProto2Scalars(
      double signedZero) {
    return proto2Double(signedZero).toBuilder()
        .setSingleInt32(-10)
        .setSingleFloat((float) signedZero)
        .setSingleString("hello")
        .setSingleDuration(Duration.newBuilder().setSeconds(12))
        .build();
  }

  @SuppressWarnings("ImmutableEnumChecker") // Test only
  private enum AnyDivergentTestCase {
    UNKNOWN_TYPE_URLS_DIFFER(
        any("type.googleapis.com/unknown.TypeA", encode(out -> out.writeInt32(1, 7))),
        any("type.googleapis.com/unknown.TypeB", encode(out -> out.writeInt32(1, 7))),
        /* expected= */ false),
    UNPACKABLE_VS_UNKNOWN_TYPE_URL(
        Any.pack(TestAllTypes.newBuilder().setSingleInt32(7).build()),
        any("type.googleapis.com/unknown.TypeA", encode(out -> out.writeInt32(1, 7))),
        /* expected= */ false),
    CORRUPT_PAYLOAD_SAME_BYTES(
        any(
            "type.googleapis.com/cel.expr.conformance.proto3.TestAllTypes",
            ByteString.copyFromUtf8("test")),
        any(
            "type.googleapis.com/cel.expr.conformance.proto3.TestAllTypes",
            ByteString.copyFromUtf8("test")),
        /* expected= */ true),
    CORRUPT_VS_VALID_PAYLOAD(
        Any.pack(TestAllTypes.newBuilder().setSingleInt32(1).build()),
        any(
            "type.googleapis.com/cel.expr.conformance.proto3.TestAllTypes",
            ByteString.copyFromUtf8("test")),
        /* expected= */ false),
    UNINITIALIZED_REQUIRED_FIELD_PARTIAL_UNPACK(
        any(
            "type.googleapis.com/" + TestRequired.getDescriptor().getFullName(),
            encode(out -> {
              out.writeInt32(998, 1);
              out.writeInt32(999, 2);
            })),
        any(
            "type.googleapis.com/" + TestRequired.getDescriptor().getFullName(),
            encode(out -> {
              out.writeInt32(999, 2);
              out.writeInt32(998, 1);
            })),
        /* expected= */ true),
    MAP_ENTRY_TYPE_URL_FALLS_BACK_TO_BYTES(
        any(
            "type.googleapis.com/google.protobuf.Struct.FieldsEntry",
            encode(out -> {
              out.writeString(1, "k");
              out.writeBytes(2, number(-0.0).toByteString());
            })),
        any(
            "type.googleapis.com/google.protobuf.Struct.FieldsEntry",
            encode(out -> {
              out.writeString(1, "k");
              out.writeBytes(2, number(0.0).toByteString());
            })),
        /* expected= */ false),
    PAYLOAD_PAST_RECURSION_LIMIT_FALLS_BACK_TO_BYTES(
        Any.pack(nestedMessage(/* childCount= */ 100)),
        Any.pack(nestedMessage(/* childCount= */ 100)),
        /* expected= */ true),
    UNPAIRED_SURROGATE_TYPE_URLS_UNEQUAL(
        any("\uD800", ByteString.EMPTY), any("?", ByteString.EMPTY), /* expected= */ false),
    FALLBACK_UNKNOWN_FIELDS_DIFFER(
        parse(Any.getDefaultInstance(), out -> out.writeInt32(999, 1)),
        parse(Any.getDefaultInstance(), out -> out.writeInt32(999, 2)),
        /* expected= */ false),
    ;

    private final Any x;
    private final Any y;
    private final boolean expected;

    AnyDivergentTestCase(Any x, Any y, boolean expected) {
      this.x = x;
      this.y = y;
      this.expected = expected;
    }
  }

  @SuppressWarnings("ImmutableEnumChecker") // Test only
  private enum DepthTestCase {
    MESSAGE(nestedMessage(/* childCount= */ 100)),
    LIST_VALUE(nestedListValue(/* listDepth= */ 51, /* leaf= */ 0.0)),
    ANY(nestedAny(/* anyDepth= */ 101)),
    ;

    private final Message message;

    DepthTestCase(Message message) {
      this.message = message;
    }
  }

  private static final class EqualOracleTestCases extends TestParameterValuesProvider {
    @Override
    protected ImmutableList<OracleTestCase> provideValues(Context context) {
      return stream(OracleTestCase.values())
          .filter(testCase -> testCase.expected)
          .collect(toImmutableList());
    }
  }

  @SuppressWarnings("ImmutableEnumChecker") // Test only
  private enum UnequalHashTestCase {
    INT32(
        TestAllTypes.newBuilder().setSingleInt32(1).build(),
        TestAllTypes.newBuilder().setSingleInt32(2).build()),
    PROTO2_DOUBLE(proto2Double(1.0), proto2Double(2.0)),
    TIMESTAMP(
        Timestamp.newBuilder().setSeconds(1).build(),
        Timestamp.newBuilder().setSeconds(1).setNanos(1).build()),
    TIMESTAMP_VS_DURATION(
        Timestamp.newBuilder().setSeconds(1).build(), Duration.newBuilder().setSeconds(1).build()),
    DEFAULT_WRAPPER_VS_UNSET(
        TestAllTypes.newBuilder().setSingleInt64Wrapper(Int64Value.of(0)).build(),
        TestAllTypes.getDefaultInstance()),
    VALUE_STRUCT(
        Value.newBuilder().setStructValue(Struct.newBuilder().putFields("a", number(1.0))).build(),
        Value.newBuilder().setStructValue(Struct.newBuilder().putFields("a", number(2.0))).build()),
    VALUE_LIST(
        Value.newBuilder().setListValue(ListValue.newBuilder().addValues(number(1.0))).build(),
        Value.newBuilder().setListValue(ListValue.newBuilder().addValues(number(2.0))).build()),
    VALUE_STRING(
        Value.newBuilder().setStringValue("a").build(),
        Value.newBuilder().setStringValue("b").build()),
    VALUE_BOOL(
        Value.newBuilder().setBoolValue(true).build(),
        Value.newBuilder().setBoolValue(false).build()),
    VALUE_NUMBER_ZERO_VS_EMPTY_STRING(number(0.0), Value.newBuilder().setStringValue("").build()),
    VALUE_NULL_VS_UNSET(
        Value.newBuilder().setNullValue(NullValue.NULL_VALUE).build(), Value.getDefaultInstance());

    private final MessageLite x;
    private final MessageLite y;

    UnequalHashTestCase(MessageLite x, MessageLite y) {
      this.x = x;
      this.y = y;
    }
  }

  @SuppressWarnings("ImmutableEnumChecker") // Test only
  private enum OracleTestCase {
    NAN_FLOAT(
        TestAllTypes.newBuilder().setSingleFloat(Float.NaN).build(),
        TestAllTypes.newBuilder().setSingleFloat(Float.NaN).build(),
        /* expected= */ false),
    NAN_REPEATED_DOUBLE(
        TestAllTypes.newBuilder().addRepeatedDouble(1.0).addRepeatedDouble(Double.NaN).build(),
        TestAllTypes.newBuilder().addRepeatedDouble(1.0).addRepeatedDouble(Double.NaN).build(),
        /* expected= */ false),
    NAN_MAP_DOUBLE(
        TestAllTypes.newBuilder().putMapStringDouble("k", Double.NaN).build(),
        TestAllTypes.newBuilder().putMapStringDouble("k", Double.NaN).build(),
        /* expected= */ false),
    PROTO2_EXPLICIT_SIGNED_ZERO(proto2Double(-0.0), proto2Double(0.0), /* expected= */ true),
    PROTO2_EXPLICIT_DEFAULT_VS_UNSET(
        dev.cel.expr.conformance.proto2.TestAllTypes.newBuilder().setSingleInt32(-32).build(),
        dev.cel.expr.conformance.proto2.TestAllTypes.getDefaultInstance(),
        /* expected= */ false),
    PROTO3_IMPLICIT_NEGATIVE_ZERO_VS_UNSET(
        TestAllTypes.newBuilder().setSingleDouble(-0.0).build(),
        TestAllTypes.getDefaultInstance(),
        /* expected= */ false),
    PROTO3_OPTIONAL_BOOL_FALSE_VS_UNSET(
        TestAllTypes.newBuilder().setOptionalBool(false).build(),
        TestAllTypes.getDefaultInstance(),
        /* expected= */ false),
    ALL_SCALAR_KINDS_EQUAL(
        populatedProto2Scalars(-0.0), populatedProto2Scalars(0.0), /* expected= */ true),
    SCALAR_ENUM_DIFFERS(
        TestAllTypes.newBuilder().setStandaloneEnum(NestedEnum.BAR).build(),
        TestAllTypes.newBuilder().setStandaloneEnum(NestedEnum.BAZ).build(),
        /* expected= */ false),
    PROTO3_PACKED_REPEATED_SIGNED_ZERO(
        TestAllTypes.newBuilder().addRepeatedDouble(-0.0).addRepeatedDouble(1.5).build(),
        TestAllTypes.newBuilder().addRepeatedDouble(0.0).addRepeatedDouble(1.5).build(),
        /* expected= */ true),
    PROTO3_UNPACKED_WIRE_VS_PACKED_REPEATED_DOUBLE(
        parse(
            TestAllTypes.getDefaultInstance(),
            out -> out.writeDouble(TestAllTypes.REPEATED_DOUBLE_FIELD_NUMBER, -0.0)),
        TestAllTypes.newBuilder().addRepeatedDouble(0.0).build(),
        /* expected= */ true),
    REPEATED_SIZE_DIFFERS(
        TestAllTypes.newBuilder().addRepeatedDouble(1.0).build(),
        TestAllTypes.newBuilder().addRepeatedDouble(1.0).addRepeatedDouble(2.0).build(),
        /* expected= */ false),
    MAP_REORDERED_ENTRIES_EQUAL(
        parse(
            TestAllTypes.getDefaultInstance(),
            out -> {
              out.writeBytes(
                  TestAllTypes.MAP_INT32_STRING_FIELD_NUMBER, mapInt32StringEntry(1, "a"));
              out.writeBytes(
                  TestAllTypes.MAP_INT32_STRING_FIELD_NUMBER, mapInt32StringEntry(2, "b"));
            }),
        parse(
            TestAllTypes.getDefaultInstance(),
            out -> {
              out.writeBytes(
                  TestAllTypes.MAP_INT32_STRING_FIELD_NUMBER, mapInt32StringEntry(2, "b"));
              out.writeBytes(
                  TestAllTypes.MAP_INT32_STRING_FIELD_NUMBER, mapInt32StringEntry(1, "a"));
            }),
        /* expected= */ true),
    MAP_SIGNED_ZERO_VALUES(
        TestAllTypes.newBuilder().putMapStringDouble("k", -0.0).putMapStringDouble("j", 1).build(),
        TestAllTypes.newBuilder().putMapStringDouble("j", 1).putMapStringDouble("k", 0.0).build(),
        /* expected= */ true),
    MAP_KEY_DIFFERS(
        TestAllTypes.newBuilder().putMapStringInt32("k1", 1).build(),
        TestAllTypes.newBuilder().putMapStringInt32("k2", 1).build(),
        /* expected= */ false),
    MAP_VALUE_DIFFERS(
        TestAllTypes.newBuilder().putMapStringInt32("k1", 1).build(),
        TestAllTypes.newBuilder().putMapStringInt32("k1", 2).build(),
        /* expected= */ false),
    MAP_SIZE_DIFFERS(
        TestAllTypes.newBuilder().putMapStringInt32("k1", 1).build(),
        TestAllTypes.newBuilder().putMapStringInt32("k1", 1).putMapStringInt32("k2", 2).build(),
        /* expected= */ false),
    NESTED_MESSAGE_SIGNED_ZERO_EQUAL(
        proto2NestedDouble(-0.0), proto2NestedDouble(0.0), /* expected= */ true),
    NESTED_MESSAGE_PRESENT_VS_ABSENT(
        TestAllTypes.newBuilder()
            .setSingleNestedMessage(NestedMessage.getDefaultInstance())
            .build(),
        TestAllTypes.getDefaultInstance(),
        /* expected= */ false),
    NESTING_AT_DEPTH_LIMIT_EQUAL(
        nestedMessage(/* childCount= */ 99),
        nestedMessage(/* childCount= */ 99),
        /* expected= */ true),
    DOUBLE_VALUE_SIGNED_ZERO_UNEQUAL(
        DoubleValue.of(-0.0), DoubleValue.of(0.0), /* expected= */ false),
    DOUBLE_VALUE_NAN_UNEQUAL(
        DoubleValue.of(Double.NaN), DoubleValue.of(Double.NaN), /* expected= */ false),
    FLOAT_VALUE_NAN_UNEQUAL(
        FloatValue.of(Float.NaN), FloatValue.of(Float.NaN), /* expected= */ false),
    DOUBLE_VALUE_DIFFERENT_UNKNOWN_FIELDS_UNEQUAL(
        parse(
            DoubleValue.getDefaultInstance(),
            out -> {
              out.writeDouble(DoubleValue.VALUE_FIELD_NUMBER, 1.5);
              out.writeInt32(999, 1);
            }),
        parse(
            DoubleValue.getDefaultInstance(),
            out -> {
              out.writeDouble(DoubleValue.VALUE_FIELD_NUMBER, 1.5);
              out.writeInt32(999, 2);
            }),
        /* expected= */ false),
    UNKNOWN_FIELDS_REORDERED_WITHIN_TAG_UNEQUAL(
        parse(
            TestAllTypes.getDefaultInstance(),
            out -> {
              out.writeInt32(999, 1);
              out.writeInt32(999, 2);
            }),
        parse(
            TestAllTypes.getDefaultInstance(),
            out -> {
              out.writeInt32(999, 2);
              out.writeInt32(999, 1);
            }),
        /* expected= */ false),
    CLOSED_ENUM_UNKNOWN_SINGULAR_VS_UNSET(
        parse(
            dev.cel.expr.conformance.proto2.TestAllTypes.getDefaultInstance(),
            out ->
                out.writeEnum(
                    dev.cel.expr.conformance.proto2.TestAllTypes.STANDALONE_ENUM_FIELD_NUMBER,
                    999)),
        dev.cel.expr.conformance.proto2.TestAllTypes.getDefaultInstance(),
        /* expected= */ false),
    CLOSED_ENUM_UNKNOWN_REPEATED_REORDERED_UNEQUAL(
        parse(
            dev.cel.expr.conformance.proto2.TestAllTypes.getDefaultInstance(),
            out -> {
              out.writeEnum(
                  dev.cel.expr.conformance.proto2.TestAllTypes.REPEATED_NESTED_ENUM_FIELD_NUMBER,
                  998);
              out.writeEnum(
                  dev.cel.expr.conformance.proto2.TestAllTypes.REPEATED_NESTED_ENUM_FIELD_NUMBER,
                  999);
            }),
        parse(
            dev.cel.expr.conformance.proto2.TestAllTypes.getDefaultInstance(),
            out -> {
              out.writeEnum(
                  dev.cel.expr.conformance.proto2.TestAllTypes.REPEATED_NESTED_ENUM_FIELD_NUMBER,
                  999);
              out.writeEnum(
                  dev.cel.expr.conformance.proto2.TestAllTypes.REPEATED_NESTED_ENUM_FIELD_NUMBER,
                  998);
            }),
        /* expected= */ false),
    LENGTH_DELIMITED_WIRE_ON_SINGULAR_DOUBLE_VS_EMPTY(
        parse(
            TestAllTypes.getDefaultInstance(),
            out -> out.writeString(TestAllTypes.SINGLE_DOUBLE_FIELD_NUMBER, "x")),
        TestAllTypes.getDefaultInstance(),
        /* expected= */ false),
    VARINT_WIRE_ON_REPEATED_DOUBLE_VS_EMPTY(
        parse(
            TestAllTypes.getDefaultInstance(),
            out -> out.writeInt32(TestAllTypes.REPEATED_DOUBLE_FIELD_NUMBER, 7)),
        TestAllTypes.getDefaultInstance(),
        /* expected= */ false),
    PROTO2_INVALID_UTF8_STRINGS_EQUAL(
        parse(
            dev.cel.expr.conformance.proto2.TestAllTypes.getDefaultInstance(),
            out -> {
              out.writeByteArray(
                  dev.cel.expr.conformance.proto2.TestAllTypes.SINGLE_STRING_FIELD_NUMBER,
                  new byte[] {(byte) 0xFF});
              out.writeDouble(
                  dev.cel.expr.conformance.proto2.TestAllTypes.SINGLE_DOUBLE_FIELD_NUMBER, -0.0);
            }),
        parse(
            dev.cel.expr.conformance.proto2.TestAllTypes.getDefaultInstance(),
            out -> {
              out.writeByteArray(
                  dev.cel.expr.conformance.proto2.TestAllTypes.SINGLE_STRING_FIELD_NUMBER,
                  new byte[] {(byte) 0xFE});
              out.writeDouble(
                  dev.cel.expr.conformance.proto2.TestAllTypes.SINGLE_DOUBLE_FIELD_NUMBER, 0.0);
            }),
        /* expected= */ true),
    PROTO2_GROUP_UNEQUAL(
        dev.cel.expr.conformance.proto2.TestAllTypes.newBuilder()
            .setNestedGroup(NestedGroup.newBuilder().setSingleId(1))
            .build(),
        dev.cel.expr.conformance.proto2.TestAllTypes.newBuilder()
            .setNestedGroup(NestedGroup.newBuilder().setSingleId(2))
            .build(),
        /* expected= */ false),
    DIFFERENT_MESSAGE_CLASSES(
        dev.cel.expr.conformance.proto2.TestAllTypes.getDefaultInstance(),
        TestAllTypes.getDefaultInstance(),
        /* expected= */ false),
    VALUE_NUMBER_VS_STRUCT_UNEQUAL(
        number(1.0),
        Value.newBuilder().setStructValue(Struct.getDefaultInstance()).build(),
        /* expected= */ false),
    VALUE_UNPAIRED_SURROGATE_UNEQUAL(
        Value.newBuilder().setStringValue("\uD800").build(),
        Value.newBuilder().setStringValue("?").build(),
        /* expected= */ false),
    VALUE_BOOL_EQUAL(
        Value.newBuilder().setBoolValue(true).build(),
        Value.newBuilder().setBoolValue(true).build(),
        /* expected= */ true),
    VALUE_STRING_EQUAL(
        Value.newBuilder().setStringValue("a").build(),
        Value.newBuilder().setStringValue("a").build(),
        /* expected= */ true),
    VALUE_STRING_DIFFERS(
        Value.newBuilder().setStringValue("a").build(),
        Value.newBuilder().setStringValue("b").build(),
        /* expected= */ false),
    VALUE_SIGNED_ZERO_EQUAL(number(-0.0), number(0.0), /* expected= */ true),
    VALUE_NAN_UNEQUAL(number(Double.NaN), number(Double.NaN), /* expected= */ false),
    VALUE_NUMBER_DIFFERS(number(1.0), number(2.0), /* expected= */ false),
    VALUE_STRUCT_KEY_DIFFERS(
        Value.newBuilder().setStructValue(Struct.newBuilder().putFields("a", number(1.0))).build(),
        Value.newBuilder().setStructValue(Struct.newBuilder().putFields("b", number(1.0))).build(),
        /* expected= */ false),
    VALUE_STRUCT_SIGNED_ZERO_EQUAL(
        Value.newBuilder().setStructValue(Struct.newBuilder().putFields("a", number(-0.0))).build(),
        Value.newBuilder().setStructValue(Struct.newBuilder().putFields("a", number(0.0))).build(),
        /* expected= */ true),
    LIST_VALUE_AT_DEPTH_LIMIT_EQUAL(
        nestedListValue(/* listDepth= */ 50, /* leaf= */ -0.0),
        nestedListValue(/* listDepth= */ 50, /* leaf= */ 0.0),
        /* expected= */ true),
    ANY_REENCODED_PAYLOAD_EQUAL(
        any("/cel.expr.conformance.proto2.TestAllTypes", proto2Double(-0.0).toByteString()),
        Any.pack(proto2Double(0.0)),
        /* expected= */ true),
    ANY_TYPE_URL_WITHOUT_SLASH_DOES_NOT_UNPACK(
        any("cel.expr.conformance.proto2.TestAllTypes", proto2Double(-0.0).toByteString()),
        any("cel.expr.conformance.proto2.TestAllTypes", proto2Double(0.0).toByteString()),
        /* expected= */ false),
    ANY_NAN_PAYLOAD_UNEQUAL(
        Any.pack(TestAllTypes.newBuilder().setSingleDouble(Double.NaN).build()),
        Any.pack(TestAllTypes.newBuilder().setSingleDouble(Double.NaN).build()),
        /* expected= */ false),
    ANY_VALUE_SIGNED_ZERO_EQUAL(
        Any.pack(number(-0.0)), Any.pack(number(0.0)), /* expected= */ true),
    ANY_DIFFERENT_PACKED_TYPES_UNEQUAL(
        Any.pack(Int32Value.of(1)), Any.pack(Int64Value.of(1)), /* expected= */ false),
    ;

    private final Message x;
    private final Message y;
    private final boolean expected;

    OracleTestCase(Message x, Message y, boolean expected) {
      this.x = x;
      this.y = y;
      this.expected = expected;
    }
  }
}
