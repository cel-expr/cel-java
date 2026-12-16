// Copyright 2024 Google LLC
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

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import dev.cel.expr.Decl;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Duration;
import com.google.protobuf.FieldMask;
import com.google.protobuf.Timestamp;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import dev.cel.checker.CelStandardDeclarations.StandardFunction;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.CelContainer;
import dev.cel.common.CelFunctionDecl;
import dev.cel.common.CelOptions;
import dev.cel.common.CelOverloadDecl;
import dev.cel.common.CelSource;
import dev.cel.common.CelValidationException;
import dev.cel.common.CelVarDecl;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.internal.EnvVisitor;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypeProvider;
import dev.cel.common.types.EnumType;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.OpaqueType;
import dev.cel.common.types.ProtoMessageTypeProvider;
import dev.cel.common.types.SimpleType;
import dev.cel.common.types.StructType;
import dev.cel.common.types.StructTypeReference;
import dev.cel.common.types.TypeType;
import dev.cel.compiler.CelCompiler;
import dev.cel.compiler.CelCompilerFactory;
import dev.cel.expr.conformance.proto2.TestAllTypesExtensions;
import dev.cel.expr.conformance.proto2.TestAllTypesProto;
import dev.cel.expr.conformance.proto3.TestAllTypes;
import dev.cel.parser.CelMacro;
import java.util.List;
import java.util.Optional;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(TestParameterInjector.class)
public class CelCheckerLegacyImplTest {

  @Test
  public void getDescriptorPool_findsRegisteredMessageType() {
    CelChecker checker =
        CelCompilerFactory.standardCelCheckerBuilder()
            .addMessageTypes(TestAllTypes.getDescriptor())
            .build();

    Optional<Descriptor> descriptor =
        checker.getDescriptorPool().findDescriptor(TestAllTypes.getDescriptor().getFullName());

    assertThat(descriptor).hasValue(TestAllTypes.getDescriptor());
  }

  @Test
  public void getDescriptorPool_registeredFileType_findsProto2Extension() {
    CelChecker checker =
        CelCompilerFactory.standardCelCheckerBuilder()
            .addFileTypes(TestAllTypesExtensions.getDescriptor())
            .build();
    FieldDescriptor expectedExtension = TestAllTypesExtensions.int32Ext.getDescriptor();

    Optional<FieldDescriptor> extension =
        checker
            .getDescriptorPool()
            .findExtensionDescriptor(
                expectedExtension.getContainingType(), expectedExtension.getFullName());

    assertThat(extension).hasValue(expectedExtension);
  }

  @Test
  public void getDescriptorPool_toCheckerBuilder_keepsAndAddsTypes() {
    CelChecker checker =
        CelCompilerFactory.standardCelCheckerBuilder()
            .addMessageTypes(TestAllTypes.getDescriptor())
            .build()
            .toCheckerBuilder()
            .addFileTypes(TestAllTypesExtensions.getDescriptor())
            .build();
    Descriptor proto2Message = TestAllTypesExtensions.int32Ext.getDescriptor().getContainingType();

    Optional<Descriptor> proto3Type =
        checker.getDescriptorPool().findDescriptor(TestAllTypes.getDescriptor().getFullName());
    Optional<Descriptor> proto2Type =
        checker.getDescriptorPool().findDescriptor(proto2Message.getFullName());

    assertThat(proto3Type).hasValue(TestAllTypes.getDescriptor());
    assertThat(proto2Type).hasValue(proto2Message);
  }

  @Test
  public void getDescriptorPool_noRegisteredTypes_findsOnlyWellKnownTypes() {
    CelChecker checker = CelCompilerFactory.standardCelCheckerBuilder().build();

    Optional<Descriptor> wellKnownType =
        checker.getDescriptorPool().findDescriptor(Timestamp.getDescriptor().getFullName());
    Optional<Descriptor> unregisteredType =
        checker.getDescriptorPool().findDescriptor(TestAllTypes.getDescriptor().getFullName());

    assertThat(wellKnownType).hasValue(Timestamp.getDescriptor());
    assertThat(unregisteredType).isEmpty();
  }

  @Test
  public void toCheckerBuilder_isNewInstance() {
    CelCheckerBuilder celCheckerBuilder = CelCompilerFactory.standardCelCheckerBuilder();
    CelCheckerLegacyImpl celChecker = (CelCheckerLegacyImpl) celCheckerBuilder.build();

    CelCheckerLegacyImpl.Builder newCheckerBuilder =
        (CelCheckerLegacyImpl.Builder) celChecker.toCheckerBuilder();

    assertThat(newCheckerBuilder).isNotEqualTo(celCheckerBuilder);
  }

  @Test
  public void toCheckerBuilder_isImmutable() {
    CelCheckerBuilder originalCheckerBuilder = CelCompilerFactory.standardCelCheckerBuilder();
    CelCheckerLegacyImpl celChecker = (CelCheckerLegacyImpl) originalCheckerBuilder.build();
    originalCheckerBuilder.addLibraries(new CelCheckerLibrary() {});

    CelCheckerLegacyImpl.Builder newCheckerBuilder =
        (CelCheckerLegacyImpl.Builder) celChecker.toCheckerBuilder();

    assertThat(newCheckerBuilder.checkerLibraries().build()).isEmpty();
  }

  @Test
  public void toCheckerBuilder_singularFields_copied() {
    CelStandardDeclarations subsetDecls =
        CelStandardDeclarations.newBuilder().includeFunctions(StandardFunction.BOOL).build();
    CelOptions celOptions = CelOptions.current().build();
    CelContainer celContainer = CelContainer.ofName("foo");
    CelType expectedResultType = SimpleType.BOOL;
    TypeProvider legacyTypeProvider = new DescriptorTypeProvider();
    CelTypeProvider customTypeProvider =
        new CelTypeProvider() {
          @Override
          public ImmutableList<CelType> types() {
            return ImmutableList.of();
          }

          @Override
          public Optional<CelType> findType(String typeName) {
            return Optional.empty();
          }
        };
    CelCheckerBuilder celCheckerBuilder =
        CelCompilerFactory.standardCelCheckerBuilder()
            .setOptions(celOptions)
            .setContainer(celContainer)
            .setResultType(expectedResultType)
            .setTypeProvider(legacyTypeProvider)
            .setTypeProvider(customTypeProvider)
            .setStandardEnvironmentEnabled(false)
            .setStandardDeclarations(subsetDecls);
    CelCheckerLegacyImpl celChecker = (CelCheckerLegacyImpl) celCheckerBuilder.build();

    CelCheckerLegacyImpl.Builder newCheckerBuilder =
        (CelCheckerLegacyImpl.Builder) celChecker.toCheckerBuilder();

    assertThat(newCheckerBuilder.standardDeclarations()).isEqualTo(subsetDecls);
    assertThat(newCheckerBuilder.options()).isEqualTo(celOptions);
    assertThat(newCheckerBuilder.container()).isEqualTo(celContainer);
    assertThat(newCheckerBuilder.customTypeProvider()).isEqualTo(legacyTypeProvider);
    assertThat(newCheckerBuilder.celTypeProviders()).containsExactly(customTypeProvider);
  }

  @Test
  public void toCheckerBuilder_collectionProperties_copied() {
    CelCheckerBuilder celCheckerBuilder =
        CelCompilerFactory.standardCelCheckerBuilder()
            .addFunctionDeclarations(
                CelFunctionDecl.newFunctionDeclaration(
                    "test", CelOverloadDecl.newGlobalOverload("test_id", SimpleType.INT)))
            .addVarDeclarations(CelVarDecl.newVarDeclaration("ident", SimpleType.INT))
            .addMessageTypes(TestAllTypes.getDescriptor())
            .addFileTypes(TestAllTypes.getDescriptor().getFile())
            .addProtoTypeMasks(
                ProtoTypeMask.ofAllFields("cel.expr.conformance.proto3.TestAllTypes"))
            .addLibraries(new CelCheckerLibrary() {});
    CelCheckerLegacyImpl celChecker = (CelCheckerLegacyImpl) celCheckerBuilder.build();

    CelCheckerLegacyImpl.Builder newCheckerBuilder =
        (CelCheckerLegacyImpl.Builder) celChecker.toCheckerBuilder();

    assertThat(newCheckerBuilder.functionDecls().build()).hasSize(1);
    assertThat(newCheckerBuilder.identDecls().build()).hasSize(1);
    assertThat(newCheckerBuilder.protoTypeMasks().build()).hasSize(1);
    assertThat(newCheckerBuilder.fileTypes().build())
        .hasSize(1); // MessageTypes and FileTypes deduped into the same file descriptor
    assertThat(newCheckerBuilder.checkerLibraries().build()).hasSize(1);
  }

  @Test
  public void toCheckerBuilder_collectionProperties_areImmutable() {
    CelCheckerBuilder celCheckerBuilder = CelCompilerFactory.standardCelCheckerBuilder();
    CelCheckerLegacyImpl celChecker = (CelCheckerLegacyImpl) celCheckerBuilder.build();
    CelCheckerLegacyImpl.Builder newCheckerBuilder =
        (CelCheckerLegacyImpl.Builder) celChecker.toCheckerBuilder();

    // Mutate the original builder containing collections
    celCheckerBuilder.addFunctionDeclarations(
        CelFunctionDecl.newFunctionDeclaration(
            "test", CelOverloadDecl.newGlobalOverload("test_id", SimpleType.INT)));
    celCheckerBuilder.addVarDeclarations(CelVarDecl.newVarDeclaration("ident", SimpleType.INT));
    celCheckerBuilder.addMessageTypes(TestAllTypes.getDescriptor());
    celCheckerBuilder.addFileTypes(TestAllTypes.getDescriptor().getFile());
    celCheckerBuilder.addProtoTypeMasks(
        ProtoTypeMask.ofAllFields("cel.expr.conformance.proto3.TestAllTypes"));
    celCheckerBuilder.addLibraries(new CelCheckerLibrary() {});

    assertThat(newCheckerBuilder.functionDecls().build()).isEmpty();
    assertThat(newCheckerBuilder.identDecls().build()).isEmpty();
    assertThat(newCheckerBuilder.protoTypeMasks().build()).isEmpty();
    assertThat(newCheckerBuilder.messageTypes().build()).isEmpty();
    assertThat(newCheckerBuilder.fileTypes().build()).isEmpty();
    assertThat(newCheckerBuilder.checkerLibraries().build()).isEmpty();
  }

  @Test
  public void check_unsignedLongsOption_appliesToStandardScope(@TestParameter boolean enabled)
      throws Exception {
    CelChecker celChecker =
        CelCompilerFactory.standardCelCheckerBuilder()
            .setOptions(CelOptions.current().enableUnsignedLongs(enabled).build())
            .build();
    CelCompiler parser = CelCompilerFactory.standardCelCompilerBuilder().build();

    assertThat(celChecker.check(parser.parse("int(1)").getAst()).hasError()).isEqualTo(!enabled);
  }

  @Test
  public void check_standardDeclarations_onlyDeclaresIncludedFunctions() throws Exception {
    CelChecker celChecker =
        CelCompilerFactory.standardCelCheckerBuilder()
            .setStandardEnvironmentEnabled(false)
            .setStandardDeclarations(
                CelStandardDeclarations.newBuilder().includeFunctions(StandardFunction.ADD).build())
            .build();
    CelCompiler parser = CelCompilerFactory.standardCelCompilerBuilder().build();

    assertThat(celChecker.check(parser.parse("1 + 2").getAst()).hasError()).isFalse();
    assertThat(celChecker.check(parser.parse("1 - 2").getAst()).hasError()).isTrue();
  }

  @Test
  public void check_resolvedTypes_notVisibleToOtherCheckers() throws Exception {
    CelChecker withMessageTypes =
        CelCompilerFactory.standardCelCheckerBuilder()
            .addMessageTypes(TestAllTypes.getDescriptor())
            .build();
    CelChecker withoutMessageTypes = CelCompilerFactory.standardCelCheckerBuilder().build();
    CelCompiler parser = CelCompilerFactory.standardCelCompilerBuilder().build();
    CelAbstractSyntaxTree ast = parser.parse("cel.expr.conformance.proto3.TestAllTypes{}").getAst();

    assertThat(withMessageTypes.check(ast).hasError()).isFalse();
    // Checks again, the first check added the resolved type to its own copy of the root scope.
    assertThat(withMessageTypes.check(ast).hasError()).isFalse();
    assertThat(withoutMessageTypes.check(ast).hasError()).isTrue();
  }

  @Test
  public void check_standardEnvironmentDisabled_resolvedTypesNotAddedToDeclarations()
      throws Exception {
    CelCheckerLegacyImpl celChecker =
        (CelCheckerLegacyImpl)
            CelCompilerFactory.standardCelCheckerBuilder()
                .setStandardEnvironmentEnabled(false)
                .addMessageTypes(TestAllTypes.getDescriptor())
                .addVarDeclarations(CelVarDecl.newVarDeclaration("x", SimpleType.INT))
                .build();
    CelCompiler parser = CelCompilerFactory.standardCelCompilerBuilder().build();
    CelAbstractSyntaxTree ast = parser.parse("cel.expr.conformance.proto3.TestAllTypes{}").getAst();
    ImmutableList<String> declarationNames = declarationNames(celChecker);

    assertThat(celChecker.check(ast).hasError()).isFalse();
    assertThat(celChecker.check(ast).hasError()).isFalse();
    assertThat(declarationNames(celChecker)).isEqualTo(declarationNames);
  }

  private static ImmutableList<String> declarationNames(CelCheckerLegacyImpl celChecker) {
    ImmutableList.Builder<String> names = ImmutableList.builder();
    celChecker.accept(
        new EnvVisitor() {
          @Override
          public void visitDecl(String name, List<Decl> decls) {
            names.add(name);
          }

          @Override
          public void visitMacro(CelMacro macro) {}
        });
    return names.build();
  }

  @Test
  public void check_overlappingUserDeclarations_reportedOnEveryCheck() throws Exception {
    CelChecker celChecker =
        CelCompilerFactory.standardCelCheckerBuilder()
            .addFunctionDeclarations(
                CelFunctionDecl.newFunctionDeclaration(
                    "f",
                    CelOverloadDecl.newGlobalOverload("f_int", SimpleType.INT, SimpleType.INT)),
                CelFunctionDecl.newFunctionDeclaration(
                    "f",
                    CelOverloadDecl.newGlobalOverload("f_dyn", SimpleType.INT, SimpleType.DYN)))
            .build();
    CelCompiler parser = CelCompilerFactory.standardCelCompilerBuilder().build();
    CelAbstractSyntaxTree ast = parser.parse("1").getAst();

    assertThat(celChecker.check(ast).getErrorString())
        .contains("overlapping overload for name 'f'");
    assertThat(celChecker.check(ast).getErrorString())
        .contains("overlapping overload for name 'f'");
  }

  @Test
  public void check_userDeclarationWithStandardSignature_shadowsStandardFunction()
      throws Exception {
    CelChecker celChecker =
        CelCompilerFactory.standardCelCheckerBuilder()
            .addFunctionDeclarations(
                CelFunctionDecl.newFunctionDeclaration(
                    "size",
                    CelOverloadDecl.newMemberOverload(
                        "custom_string_size", SimpleType.DOUBLE, SimpleType.STRING)))
            .build();
    CelCompiler parser = CelCompilerFactory.standardCelCompilerBuilder().build();

    CelAbstractSyntaxTree ast = celChecker.check(parser.parse("'abc'.size()").getAst()).getAst();

    assertThat(ast.getResultType()).isEqualTo(SimpleType.DOUBLE);
  }

  @Test
  public void check_wellKnownTypeStructCreation_withLegacyTypeProvider_success() throws Exception {
    TypeProvider legacyTypeProvider =
        new DescriptorTypeProvider(ImmutableList.of(Duration.getDescriptor()));
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder().setTypeProvider(legacyTypeProvider).build();

    CelAbstractSyntaxTree ast =
        celCompiler.compile("google.protobuf.Duration{seconds: 10, nanos: 20}").getAst();

    assertThat(ast.getResultType()).isEqualTo(SimpleType.DURATION);
  }

  @Test
  public void check_wellKnownTypeTimestampStructCreation_withLegacyTypeProvider_success()
      throws Exception {
    TypeProvider legacyTypeProvider =
        new DescriptorTypeProvider(ImmutableList.of(Timestamp.getDescriptor()));
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder().setTypeProvider(legacyTypeProvider).build();

    CelAbstractSyntaxTree ast =
        celCompiler.compile("google.protobuf.Timestamp{seconds: 100, nanos: 200}").getAst();

    assertThat(ast.getResultType()).isEqualTo(SimpleType.TIMESTAMP);
  }

  @Test
  public void check_protoTypeMask_failsClosedWithLegacyTypeProvider() throws Exception {
    TypeProvider legacyTypeProvider =
        new DescriptorTypeProvider(ImmutableList.of(TestAllTypes.getDescriptor()));
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addMessageTypes(TestAllTypes.getDescriptor())
            .addProtoTypeMasks(
                ProtoTypeMask.of(
                    "cel.expr.conformance.proto3.TestAllTypes",
                    FieldMask.newBuilder().addPaths("single_int32").build()))
            .setTypeProvider(legacyTypeProvider)
            .build();

    CelValidationException e =
        assertThrows(
            CelValidationException.class,
            () ->
                celCompiler
                    .compile(
                        "cel.expr.conformance.proto3.TestAllTypes{single_int32: 1, single_int64:"
                            + " 2}")
                    .getAst());

    assertThat(e).hasMessageThat().contains("undefined field 'single_int64'");
  }

  @Test
  public void check_extensionField_withModernTypeProvider_success() throws Exception {
    CelChecker celChecker =
        CelCompilerFactory.standardCelCheckerBuilder()
            .addFileTypes(TestAllTypesProto.getDescriptor(), TestAllTypesExtensions.getDescriptor())
            .addVarDeclarations(
                CelVarDecl.newVarDeclaration(
                    "msg", StructTypeReference.create("cel.expr.conformance.proto2.TestAllTypes")))
            .build();
    CelAbstractSyntaxTree parsedAst =
        CelAbstractSyntaxTree.newParsedAst(
            CelExpr.ofSelect(
                2L,
                CelExpr.ofIdent(1L, "msg"),
                "cel.expr.conformance.proto2.int32_ext",
                /* isTestOnly= */ false),
            CelSource.newBuilder().build());

    CelAbstractSyntaxTree checkedAst = celChecker.check(parsedAst).getAst();

    assertThat(checkedAst.getResultType()).isEqualTo(SimpleType.INT);
  }

  @Test
  public void check_extensionField_withModernMessageAndLegacyExtensionProvider_success()
      throws Exception {
    TypeProvider legacyExtensionProvider =
        new DescriptorTypeProvider(
            ImmutableList.of(
                TestAllTypesProto.getDescriptor(), TestAllTypesExtensions.getDescriptor()));
    CelChecker celChecker =
        CelCompilerFactory.standardCelCheckerBuilder()
            .addMessageTypes(TestAllTypesExtensions.int32Ext.getDescriptor().getContainingType())
            .setTypeProvider(legacyExtensionProvider)
            .addVarDeclarations(
                CelVarDecl.newVarDeclaration(
                    "msg", StructTypeReference.create("cel.expr.conformance.proto2.TestAllTypes")))
            .build();
    CelAbstractSyntaxTree parsedAst =
        CelAbstractSyntaxTree.newParsedAst(
            CelExpr.ofSelect(
                2L,
                CelExpr.ofIdent(1L, "msg"),
                "cel.expr.conformance.proto2.int32_ext",
                /* isTestOnly= */ false),
            CelSource.newBuilder().build());

    CelAbstractSyntaxTree checkedAst = celChecker.check(parsedAst).getAst();

    assertThat(checkedAst.getResultType()).isEqualTo(SimpleType.INT);
  }

  @Test
  public void check_fieldAndExtensionSelection_withLegacyTypeProviderOnly_success(
      @TestParameter({"single_int64", "cel.expr.conformance.proto2.int32_ext"}) String fieldName)
      throws Exception {
    TypeProvider legacyTypeProvider =
        new DescriptorTypeProvider(
            ImmutableList.of(
                TestAllTypesProto.getDescriptor(), TestAllTypesExtensions.getDescriptor()));
    CelChecker celChecker =
        CelCompilerFactory.standardCelCheckerBuilder()
            .setTypeProvider(legacyTypeProvider)
            .addVarDeclarations(
                CelVarDecl.newVarDeclaration(
                    "msg", StructTypeReference.create("cel.expr.conformance.proto2.TestAllTypes")))
            .build();
    CelAbstractSyntaxTree parsedAst =
        CelAbstractSyntaxTree.newParsedAst(
            CelExpr.ofSelect(2L, CelExpr.ofIdent(1L, "msg"), fieldName, /* isTestOnly= */ false),
            CelSource.newBuilder().build());

    CelAbstractSyntaxTree checkedAst = celChecker.check(parsedAst).getAst();

    assertThat(checkedAst.getResultType()).isEqualTo(SimpleType.INT);
  }

  @Test
  public void check_undefinedFieldSelection_withLegacyTypeProviderOnly_throws() {
    TypeProvider legacyTypeProvider =
        new DescriptorTypeProvider(ImmutableList.of(TestAllTypes.getDescriptor()));
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .setTypeProvider(legacyTypeProvider)
            .addVar("msg", StructTypeReference.create("cel.expr.conformance.proto3.TestAllTypes"))
            .build();

    CelValidationException e =
        assertThrows(
            CelValidationException.class,
            () -> celCompiler.compile("msg.undefined_field").getAst());

    assertThat(e).hasMessageThat().contains("undefined field 'undefined_field'");
  }

  @Test
  public void check_undeclaredMessageTypeFieldSelection_throws() {
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addVar("msg", StructTypeReference.create("cel.expr.conformance.proto3.TestAllTypes"))
            .build();

    CelValidationException e =
        assertThrows(
            CelValidationException.class, () -> celCompiler.compile("msg.single_int64").getAst());

    assertThat(e)
        .hasMessageThat()
        .contains(
            "Message type resolution failure while referencing field 'single_int64'. Ensure that"
                + " the descriptor for type 'cel.expr.conformance.proto3.TestAllTypes' was added to"
                + " the environment");
  }

  @Test
  public void lookupEnumValue_modernTypeProvider_success(
      @TestParameter({
            "cel.expr.conformance.proto3.TestAllTypes.NestedEnum.BAZ == 2",
            ".cel.expr.conformance.proto3.TestAllTypes.NestedEnum.BAZ == 2"
          })
          String expr)
      throws Exception {
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addMessageTypes(TestAllTypes.getDescriptor())
            .build();

    CelAbstractSyntaxTree ast = celCompiler.compile(expr).getAst();

    assertThat(ast.getResultType()).isEqualTo(SimpleType.BOOL);
  }

  @Test
  public void lookupEnumValue_dynamicTypeProviderKeyedByValueName_success() throws Exception {
    CelTypeProvider dynamicEnumProvider =
        new CelTypeProvider() {
          @Override
          public ImmutableList<CelType> types() {
            return ImmutableList.of();
          }

          @Override
          public Optional<CelType> findType(String typeName) {
            if (typeName.equals("custom.Enum.VALUE")) {
              return Optional.of(EnumType.create("custom.Enum", ImmutableMap.of("VALUE", 42)));
            }
            return Optional.empty();
          }
        };
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addMessageTypes(TestAllTypes.getDescriptor())
            .setTypeProvider(dynamicEnumProvider)
            .build();

    CelAbstractSyntaxTree ast = celCompiler.compile("custom.Enum.VALUE == 42").getAst();

    assertThat(ast.getResultType()).isEqualTo(SimpleType.BOOL);
  }

  @Test
  public void check_customTypeProviderReturningPreWrappedType_doesNotDoubleWrap() throws Exception {
    TypeType preWrappedType = TypeType.create(StructTypeReference.create("custom.MyType"));
    CelTypeProvider customTypeProvider =
        new CelTypeProvider() {
          @Override
          public ImmutableList<CelType> types() {
            return ImmutableList.of();
          }

          @Override
          public Optional<CelType> findType(String typeName) {
            return typeName.equals("custom.MyType")
                ? Optional.of(preWrappedType)
                : Optional.empty();
          }
        };
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder().setTypeProvider(customTypeProvider).build();

    CelAbstractSyntaxTree ast = celCompiler.compile("custom.MyType").getAst();

    assertThat(ast.getResultType()).isEqualTo(preWrappedType);
  }

  @Test
  public void check_combinedTypeProviders_protoMessageTakesPrecedenceOverCustom() throws Exception {
    StructType shadowingStructType =
        StructType.create(
            TestAllTypes.getDescriptor().getFullName(),
            ImmutableSet.of("single_int64"),
            fieldName -> Optional.of(SimpleType.STRING));
    StructType customOnlyStructType =
        StructType.create(
            "custom.CustomStruct",
            ImmutableSet.of("custom_field"),
            fieldName -> Optional.of(SimpleType.STRING));
    CelTypeProvider customTypeProvider =
        new CelTypeProvider() {
          @Override
          public ImmutableList<CelType> types() {
            return ImmutableList.of(shadowingStructType, customOnlyStructType);
          }

          @Override
          public Optional<CelType> findType(String typeName) {
            return types().stream().filter(t -> t.name().equals(typeName)).findFirst();
          }
        };
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addMessageTypes(TestAllTypes.getDescriptor())
            .setTypeProvider(customTypeProvider)
            .build();

    CelAbstractSyntaxTree protoAst =
        celCompiler
            .compile("cel.expr.conformance.proto3.TestAllTypes{single_int64: 1}.single_int64")
            .getAst();
    CelAbstractSyntaxTree customAst =
        celCompiler.compile("custom.CustomStruct{custom_field: 'hello'}.custom_field").getAst();

    assertThat(protoAst.getResultType()).isEqualTo(SimpleType.INT);
    assertThat(customAst.getResultType()).isEqualTo(SimpleType.STRING);
  }

  private enum FieldTypeTestCase {
    REPEATED_PRIMITIVE("msg.repeated_int64", ListType.create(SimpleType.INT)),
    MAP_PRIMITIVE("msg.map_string_string", MapType.create(SimpleType.STRING, SimpleType.STRING)),
    SINGLE_ENUM("msg.single_nested_enum", SimpleType.INT),
    REPEATED_ENUM("msg.repeated_nested_enum", ListType.create(SimpleType.INT)),
    MAP_ENUM("msg.map_bool_enum", MapType.create(SimpleType.BOOL, SimpleType.INT)),
    SINGLE_MESSAGE(
        "msg.single_nested_message",
        StructTypeReference.create("cel.expr.conformance.proto3.TestAllTypes.NestedMessage")),
    REPEATED_MESSAGE(
        "msg.repeated_nested_message",
        ListType.create(
            StructTypeReference.create("cel.expr.conformance.proto3.TestAllTypes.NestedMessage"))),
    MAP_MESSAGE(
        "msg.map_bool_message",
        MapType.create(
            SimpleType.BOOL,
            StructTypeReference.create("cel.expr.conformance.proto3.TestAllTypes.NestedMessage")));

    private final String expr;
    private final CelType expectedType;

    FieldTypeTestCase(String expr, CelType expectedType) {
      this.expr = expr;
      this.expectedType = expectedType;
    }
  }

  @Test
  public void check_enumAndMessageFields_retainsIntAndStructTypeReference(
      @TestParameter FieldTypeTestCase testCase) throws Exception {
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addMessageTypes(TestAllTypes.getDescriptor())
            .addVar("msg", StructTypeReference.create("cel.expr.conformance.proto3.TestAllTypes"))
            .build();

    CelAbstractSyntaxTree ast = celCompiler.compile(testCase.expr).getAst();

    assertThat(ast.getResultType()).isEqualTo(testCase.expectedType);
  }

  @Test
  public void build_defaultTypeProvider_returnsEmptyCombinedTypeProvider() {
    CelChecker checker = CelCompilerFactory.standardCelCheckerBuilder().build();

    assertThat(checker.getTypeProvider())
        .isInstanceOf(CelTypeProvider.CombinedCelTypeProvider.class);
    assertThat(checker.getTypeProvider().types()).isEmpty();
  }

  @Test
  public void build_withDescriptorsOnly_returnsProtoMessageTypeProvider() {
    CelChecker checker =
        CelCompilerFactory.standardCelCheckerBuilder()
            .addMessageTypes(TestAllTypes.getDescriptor())
            .build();

    assertThat(checker.getTypeProvider()).isInstanceOf(ProtoMessageTypeProvider.class);
  }

  @Test
  public void build_singleCustomTypeProviderWithoutDescriptors_returnsProviderDirectly() {
    CelTypeProvider provider = typeProvider(OpaqueType.create("custom.A"));

    CelChecker checker =
        CelCompilerFactory.standardCelCheckerBuilder().addTypeProvider(provider).build();

    assertThat(checker.getTypeProvider()).isSameInstanceAs(provider);
  }

  @Test
  public void build_multipleCustomTypeProvidersWithoutDescriptors_combinesWithoutProtoProvider() {
    OpaqueType typeA = OpaqueType.create("custom.A");
    OpaqueType typeB = OpaqueType.create("custom.B");

    CelChecker checker =
        CelCompilerFactory.standardCelCheckerBuilder()
            .addTypeProvider(typeProvider(typeA))
            .addTypeProvider(typeProvider(typeB))
            .build();

    assertThat(checker.getTypeProvider())
        .isInstanceOf(CelTypeProvider.CombinedCelTypeProvider.class);
    assertThat(checker.getTypeProvider().types()).containsExactly(typeA, typeB).inOrder();
  }

  @Test
  public void build_customTypeProviderWithDescriptors_combinesProtoAndCustomProviders() {
    OpaqueType customType = OpaqueType.create("custom.A");

    CelChecker checker =
        CelCompilerFactory.standardCelCheckerBuilder()
            .addMessageTypes(TestAllTypes.getDescriptor())
            .addTypeProvider(typeProvider(customType))
            .build();

    assertThat(checker.getTypeProvider())
        .isInstanceOf(CelTypeProvider.CombinedCelTypeProvider.class);
    assertThat(checker.getTypeProvider().findType(TestAllTypes.getDescriptor().getFullName()))
        .isPresent();
    assertThat(checker.getTypeProvider().findType("custom.A")).hasValue(customType);
  }

  @Test
  @SuppressWarnings("deprecation") // Testing deprecated setTypeProvider behavior.
  public void setTypeProvider_replacesPreviouslyConfiguredProviders() {
    OpaqueType typeA = OpaqueType.create("custom.A");
    OpaqueType typeB = OpaqueType.create("custom.B");

    CelCompiler compiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addTypeProvider(typeProvider(typeA))
            .setTypeProvider(typeProvider(typeB))
            .build();

    assertThat(compiler.getTypeProvider().findType("custom.A")).isEmpty();
    assertThat(compiler.getTypeProvider().findType("custom.B")).hasValue(typeB);
  }

  @Test
  public void addTypeProvider_overlappingTypeName_firstRegisteredWins() {
    OpaqueType firstShared = OpaqueType.create("custom.Shared", SimpleType.INT);
    OpaqueType secondShared = OpaqueType.create("custom.Shared", SimpleType.STRING);
    OpaqueType onlySecond = OpaqueType.create("custom.Second");

    CelCompiler compiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addTypeProvider(typeProvider(firstShared))
            .addTypeProvider(typeProvider(secondShared, onlySecond))
            .build();

    assertThat(compiler.getTypeProvider().findType("custom.Shared")).hasValue(firstShared);
    assertThat(compiler.getTypeProvider().findType("custom.Second")).hasValue(onlySecond);
  }

  @Test
  public void addLibraries_registeredBeforeUserTypeProvider_userProviderTakesPrecedence() {
    OpaqueType userShared = OpaqueType.create("custom.Shared", SimpleType.STRING);
    OpaqueType libAShared = OpaqueType.create("custom.Shared", SimpleType.INT);
    OpaqueType libALibConflict = OpaqueType.create("custom.LibConflict", SimpleType.INT);
    OpaqueType libBLibConflict = OpaqueType.create("custom.LibConflict", SimpleType.STRING);
    OpaqueType libBOnly = OpaqueType.create("custom.LibB");
    CelCheckerLibrary libA =
        new CelCheckerLibrary() {
          @Override
          public void setCheckerOptions(CelCheckerBuilder builder) {
            builder.addTypeProvider(typeProvider(libAShared, libALibConflict));
          }
        };
    CelCheckerLibrary libB =
        new CelCheckerLibrary() {
          @Override
          public void setCheckerOptions(CelCheckerBuilder builder) {
            builder.addTypeProvider(typeProvider(libBLibConflict, libBOnly));
          }
        };

    CelChecker checker =
        CelCompilerFactory.standardCelCheckerBuilder()
            .addLibraries(libA, libB)
            .addTypeProvider(typeProvider(userShared))
            .build();

    assertThat(checker.getTypeProvider().findType("custom.Shared")).hasValue(userShared);
    assertThat(checker.getTypeProvider().findType("custom.LibConflict")).hasValue(libALibConflict);
    assertThat(checker.getTypeProvider().findType("custom.LibB")).hasValue(libBOnly);
  }

  @Test
  public void addLibraries_registeredAfterUserTypeProvider_userProviderTakesPrecedence() {
    OpaqueType userShared = OpaqueType.create("custom.Shared", SimpleType.STRING);
    OpaqueType libAShared = OpaqueType.create("custom.Shared", SimpleType.INT);
    OpaqueType libALibConflict = OpaqueType.create("custom.LibConflict", SimpleType.INT);
    OpaqueType libBLibConflict = OpaqueType.create("custom.LibConflict", SimpleType.STRING);
    OpaqueType libBOnly = OpaqueType.create("custom.LibB");
    CelCheckerLibrary libA =
        new CelCheckerLibrary() {
          @Override
          public void setCheckerOptions(CelCheckerBuilder builder) {
            builder.addTypeProvider(typeProvider(libAShared, libALibConflict));
          }
        };
    CelCheckerLibrary libB =
        new CelCheckerLibrary() {
          @Override
          public void setCheckerOptions(CelCheckerBuilder builder) {
            builder.addTypeProvider(typeProvider(libBLibConflict, libBOnly));
          }
        };

    CelChecker checker =
        CelCompilerFactory.standardCelCheckerBuilder()
            .addTypeProvider(typeProvider(userShared))
            .addLibraries(libA, libB)
            .build();

    assertThat(checker.getTypeProvider().findType("custom.Shared")).hasValue(userShared);
    assertThat(checker.getTypeProvider().findType("custom.LibConflict")).hasValue(libALibConflict);
    assertThat(checker.getTypeProvider().findType("custom.LibB")).hasValue(libBOnly);
  }

  @Test
  public void build_calledTwice_doesNotLeakLibraryTypeProviders() {
    OpaqueType userType = OpaqueType.create("custom.User");
    OpaqueType libType = OpaqueType.create("custom.Lib");
    CelTypeProvider userProvider = typeProvider(userType);
    CelCheckerLibrary lib =
        new CelCheckerLibrary() {
          @Override
          public void setCheckerOptions(CelCheckerBuilder builder) {
            builder.addTypeProvider(typeProvider(libType));
          }
        };
    CelCheckerLegacyImpl.Builder builder =
        (CelCheckerLegacyImpl.Builder)
            CelCompilerFactory.standardCelCheckerBuilder()
                .addLibraries(lib)
                .addTypeProvider(userProvider);

    CelChecker first = builder.build();
    CelChecker second = builder.build();

    assertThat(builder.celTypeProviders()).containsExactly(userProvider).inOrder();
    assertThat(((CelCheckerLegacyImpl.Builder) second.toCheckerBuilder()).celTypeProviders())
        .containsExactly(userProvider)
        .inOrder();
    assertThat(first.getTypeProvider().types()).containsExactly(userType, libType).inOrder();
    assertThat(second.getTypeProvider().types()).containsExactly(userType, libType).inOrder();
  }

  @Test
  public void toCheckerBuilder_preservesUserTypeProvidersAndExcludesLibraryProviders() {
    OpaqueType userTypeA = OpaqueType.create("custom.UserA");
    OpaqueType userTypeB = OpaqueType.create("custom.UserB");
    OpaqueType libType = OpaqueType.create("custom.Lib");
    CelTypeProvider userProviderA = typeProvider(userTypeA);
    CelTypeProvider userProviderB = typeProvider(userTypeB);
    CelCheckerLibrary lib =
        new CelCheckerLibrary() {
          @Override
          public void setCheckerOptions(CelCheckerBuilder builder) {
            builder.addTypeProvider(typeProvider(libType));
          }
        };
    CelChecker original =
        CelCompilerFactory.standardCelCheckerBuilder()
            .addLibraries(lib)
            .addTypeProvider(userProviderA)
            .addTypeProvider(userProviderB)
            .build();

    CelCheckerLegacyImpl.Builder rebuiltBuilder =
        (CelCheckerLegacyImpl.Builder) original.toCheckerBuilder();

    assertThat(original.getTypeProvider().types())
        .containsExactly(userTypeA, userTypeB, libType)
        .inOrder();
    assertThat(rebuiltBuilder.celTypeProviders())
        .containsExactly(userProviderA, userProviderB)
        .inOrder();
  }

  @Test
  public void toCheckerBuilder_addTypeProvider_appendsToPreservedProviders() {
    OpaqueType userA = OpaqueType.create("custom.UserA");
    OpaqueType userB = OpaqueType.create("custom.UserB");
    OpaqueType conflictA = OpaqueType.create("custom.Conflict", SimpleType.INT);
    OpaqueType conflictB = OpaqueType.create("custom.Conflict", SimpleType.STRING);
    CelChecker original =
        CelCompilerFactory.standardCelCheckerBuilder()
            .addTypeProvider(typeProvider(userA, conflictA))
            .build();

    CelChecker withAdded =
        original.toCheckerBuilder().addTypeProvider(typeProvider(userB, conflictB)).build();

    assertThat(withAdded.getTypeProvider().findType("custom.UserA")).hasValue(userA);
    assertThat(withAdded.getTypeProvider().findType("custom.UserB")).hasValue(userB);
    assertThat(withAdded.getTypeProvider().findType("custom.Conflict")).hasValue(conflictA);
  }

  @Test
  @SuppressWarnings("deprecation") // Testing deprecated setTypeProvider behavior.
  public void toCheckerBuilder_setTypeProvider_replacesPreservedProviders() {
    OpaqueType userA = OpaqueType.create("custom.UserA");
    OpaqueType userB = OpaqueType.create("custom.UserB");
    CelChecker original =
        CelCompilerFactory.standardCelCheckerBuilder().addTypeProvider(typeProvider(userA)).build();

    CelChecker withReplaced =
        original.toCheckerBuilder().setTypeProvider(typeProvider(userB)).build();

    assertThat(withReplaced.getTypeProvider().findType("custom.UserA")).isEmpty();
    assertThat(withReplaced.getTypeProvider().findType("custom.UserB")).hasValue(userB);
  }

  private static CelTypeProvider typeProvider(CelType... celTypes) {
    ImmutableList<CelType> types = ImmutableList.copyOf(celTypes);
    return new CelTypeProvider() {
      @Override
      public ImmutableList<CelType> types() {
        return types;
      }

      @Override
      public Optional<CelType> findType(String typeName) {
        return types.stream().filter(t -> t.name().equals(typeName)).findFirst();
      }
    };
  }
}
