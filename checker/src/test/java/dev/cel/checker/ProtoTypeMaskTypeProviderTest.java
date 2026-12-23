// Copyright 2022 Google LLC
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

package dev.cel.checker;

import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableSet;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.FieldMask;
import dev.cel.common.CelVarDecl;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypeProvider;
import dev.cel.common.types.MapType;
import dev.cel.common.types.ProtoMessageType;
import dev.cel.common.types.ProtoMessageTypeProvider;
import dev.cel.common.types.SimpleType;
import dev.cel.common.types.StructType.Field;
import dev.cel.expr.conformance.proto3.NestedTestAllTypes;
import dev.cel.expr.conformance.proto3.TestAllTypes;
import java.util.Optional;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class ProtoTypeMaskTypeProviderTest {

  private static final String NESTED_TEST_ALL_TYPES_TYPE =
      "cel.expr.conformance.proto3.NestedTestAllTypes";
  private static final String TEST_ALL_TYPES_TYPE = "cel.expr.conformance.proto3.TestAllTypes";
  private static final String NESTED_MESSAGE_TYPE =
      "cel.expr.conformance.proto3.TestAllTypes.NestedMessage";
  private static final CelTypeProvider CEL_TYPE_PROVIDER =
      ProtoMessageTypeProvider.newBuilder()
          .addFileDescriptors(NestedTestAllTypes.getDescriptor().getFile())
          .build();

  @Test
  public void protoTypeMaskProvider_badFieldMask() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ProtoTypeMaskTypeProvider(
                CEL_TYPE_PROVIDER,
                ImmutableSet.of(
                    ProtoTypeMask.of(
                        NESTED_TEST_ALL_TYPES_TYPE,
                        FieldMask.newBuilder().addPaths("missing").build()))));
  }

  @Test
  public void lookupFieldNames_undeclaredMessageType() {
    ProtoTypeMaskTypeProvider protoTypeMaskProvider =
        new ProtoTypeMaskTypeProvider(
            ProtoMessageTypeProvider.newBuilder().build(), ImmutableSet.of());
    assertThat(protoTypeMaskProvider.findType(NESTED_TEST_ALL_TYPES_TYPE)).isEmpty();
  }

  @Test
  public void lookupFieldNames_noProtoDecls() {
    ProtoTypeMaskTypeProvider protoTypeMaskProvider =
        new ProtoTypeMaskTypeProvider(CEL_TYPE_PROVIDER, ImmutableSet.of());
    ProtoMessageType protoType = assertTypeFound(protoTypeMaskProvider, NESTED_TEST_ALL_TYPES_TYPE);
    assertTypeHasFields(protoType, ImmutableSet.of("child", "payload"));

    ProtoMessageType origProtoType = assertTypeFound(CEL_TYPE_PROVIDER, NESTED_TEST_ALL_TYPES_TYPE);
    assertThat(protoType).isSameInstanceAs(origProtoType);
  }

  @Test
  public void lookupFieldNames_allFieldsHidden() {
    ProtoTypeMaskTypeProvider protoTypeMaskProvider =
        new ProtoTypeMaskTypeProvider(
            CEL_TYPE_PROVIDER,
            ImmutableSet.of(ProtoTypeMask.ofAllFieldsHidden(NESTED_TEST_ALL_TYPES_TYPE)));

    ProtoMessageType protoType = assertTypeFound(protoTypeMaskProvider, NESTED_TEST_ALL_TYPES_TYPE);
    assertThat(protoType.fieldNames()).isEmpty();
    ProtoMessageType origProtoType = assertTypeFound(CEL_TYPE_PROVIDER, NESTED_TEST_ALL_TYPES_TYPE);
    assertThat(protoType).isNotSameInstanceAs(origProtoType);
  }

  @Test
  public void protoTypeMaskProvider_hiddenFieldSentinelCharOnSubPath_throws() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new ProtoTypeMaskTypeProvider(
                    CEL_TYPE_PROVIDER,
                    ImmutableSet.of(
                        ProtoTypeMask.of(
                            NESTED_TEST_ALL_TYPES_TYPE,
                            FieldMask.newBuilder().addPaths("payload.!").build()))));
    assertThat(e)
        .hasMessageThat()
        .contains("message cel.expr.conformance.proto3.TestAllTypes does not declare field: !");
  }

  @Test
  public void lookupFieldNames_fullProtoDecl() {
    ProtoTypeMaskTypeProvider protoTypeMaskProvider =
        new ProtoTypeMaskTypeProvider(
            CEL_TYPE_PROVIDER,
            ImmutableSet.of(ProtoTypeMask.ofAllFields(NESTED_TEST_ALL_TYPES_TYPE)));
    ProtoMessageType protoType = assertTypeFound(protoTypeMaskProvider, NESTED_TEST_ALL_TYPES_TYPE);
    assertTypeHasFields(protoType, ImmutableSet.of("child", "payload"));
    ProtoMessageType origProtoType = assertTypeFound(CEL_TYPE_PROVIDER, NESTED_TEST_ALL_TYPES_TYPE);
    assertThat(protoType).isSameInstanceAs(origProtoType);
  }

  @Test
  public void lookupFieldNames_partialProtoDecl() {
    ProtoTypeMaskTypeProvider protoTypeMaskProvider =
        new ProtoTypeMaskTypeProvider(
            CEL_TYPE_PROVIDER,
            ImmutableSet.of(
                ProtoTypeMask.of(
                    NESTED_TEST_ALL_TYPES_TYPE,
                    FieldMask.newBuilder()
                        .addPaths("payload.single_string")
                        .addPaths("payload.single_int64")
                        .build())));
    ProtoMessageType maskedType =
        assertTypeFound(protoTypeMaskProvider, NESTED_TEST_ALL_TYPES_TYPE);
    assertTypeHasFields(maskedType, ImmutableSet.of("payload"));

    ProtoMessageType fullType = assertTypeFound(CEL_TYPE_PROVIDER, NESTED_TEST_ALL_TYPES_TYPE);
    assertTypeHasFields(fullType, ImmutableSet.of("child", "payload"));

    maskedType = assertTypeFound(protoTypeMaskProvider, TEST_ALL_TYPES_TYPE);
    assertTypeHasFields(maskedType, ImmutableSet.of("single_string", "single_int64"));

    fullType = assertTypeFound(CEL_TYPE_PROVIDER, TEST_ALL_TYPES_TYPE);
    assertTypeHasFields(
        fullType,
        TestAllTypes.getDescriptor().getFields().stream()
            .map(FieldDescriptor::getName)
            .collect(toImmutableSet()));
  }

  @Test
  public void computeDecls() {
    ProtoTypeMaskTypeProvider protoTypeMaskProvider =
        new ProtoTypeMaskTypeProvider(
            CEL_TYPE_PROVIDER,
            ImmutableSet.of(
                ProtoTypeMask.of(
                        TEST_ALL_TYPES_TYPE,
                        FieldMask.newBuilder()
                            .addPaths("oneof_type.payload")
                            .addPaths("oneof_type.child")
                            .addPaths("standalone_message.bb")
                            .build())
                    .withFieldsAsVariableDeclarations()));

    assertThat(protoTypeMaskProvider.computeDeclsFromProtoTypeMasks())
        .containsExactly(
            CelVarDecl.newVarDeclaration(
                "oneof_type", assertTypeFound(CEL_TYPE_PROVIDER, NESTED_TEST_ALL_TYPES_TYPE)),
            CelVarDecl.newVarDeclaration(
                "standalone_message", assertTypeFound(CEL_TYPE_PROVIDER, NESTED_MESSAGE_TYPE)));
  }

  @Test
  public void lookupFieldType() {
    ProtoTypeMaskTypeProvider protoTypeMaskProvider =
        new ProtoTypeMaskTypeProvider(
            CEL_TYPE_PROVIDER,
            ImmutableSet.of(
                ProtoTypeMask.of(
                    NESTED_TEST_ALL_TYPES_TYPE,
                    FieldMask.newBuilder()
                        .addPaths("payload.single_string")
                        .addPaths("payload.single_struct")
                        .addPaths("payload.standalone_message.*")
                        .build())));
    ProtoMessageType nestedType =
        assertTypeFound(protoTypeMaskProvider, NESTED_TEST_ALL_TYPES_TYPE);
    assertTypeHasFieldWithType(nestedType, "payload", TEST_ALL_TYPES_TYPE);

    ProtoMessageType payloadType = (ProtoMessageType) nestedType.findField("payload").get().type();
    assertTypeHasFieldWithType(payloadType, "single_string", "string");
    assertTypeHasFieldWithType(payloadType, "standalone_message", NESTED_MESSAGE_TYPE);
    assertThat(payloadType.findField("single_struct").map(Field::type))
        .hasValue(MapType.create(SimpleType.STRING, SimpleType.DYN));

    ProtoMessageType nestedMessageType =
        (ProtoMessageType) payloadType.findField("standalone_message").get().type();
    assertTypeHasFieldWithType(nestedMessageType, "bb", "int");
  }

  @Test
  public void lookupFieldType_notExposedField() {
    ProtoTypeMaskTypeProvider protoTypeMaskProvider =
        new ProtoTypeMaskTypeProvider(
            CEL_TYPE_PROVIDER,
            ImmutableSet.of(
                ProtoTypeMask.of(
                    NESTED_TEST_ALL_TYPES_TYPE,
                    FieldMask.newBuilder().addPaths("payload.single_string").build())));
    ProtoMessageType payloadType = assertTypeFound(protoTypeMaskProvider, TEST_ALL_TYPES_TYPE);
    assertThat(payloadType.findField("single_int64")).isEmpty();
  }

  @Test
  public void lookupType_notExposed() {
    ProtoTypeMaskTypeProvider protoTypeMaskProvider =
        new ProtoTypeMaskTypeProvider(
            CEL_TYPE_PROVIDER,
            ImmutableSet.of(
                ProtoTypeMask.of(
                    NESTED_TEST_ALL_TYPES_TYPE,
                    FieldMask.newBuilder().addPaths("payload.single_string").build())));
    assertThat(protoTypeMaskProvider.findType(NESTED_MESSAGE_TYPE)).isPresent();
  }

  private ProtoMessageType assertTypeFound(CelTypeProvider celTypeProvider, String typeName) {
    Optional<CelType> foundType = celTypeProvider.findType(typeName);
    assertThat(foundType).isPresent();
    CelType celType = foundType.get();
    assertThat(celType).isInstanceOf(ProtoMessageType.class);
    return (ProtoMessageType) celType;
  }

  private void assertTypeHasFields(ProtoMessageType protoType, ImmutableSet<String> fields) {
    assertThat(protoType.fields().stream().map(Field::name)).containsExactlyElementsIn(fields);
  }

  private void assertTypeHasFieldWithType(
      ProtoMessageType protoType, String fieldName, String typeName) {
    assertThat(protoType.findField(fieldName)).isPresent();
    assertThat(protoType.findField(fieldName).get().type().name()).isEqualTo(typeName);
  }
}
