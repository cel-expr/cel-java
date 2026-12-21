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
import static com.google.common.truth.extensions.proto.ProtoTruth.assertThat;
import static org.junit.Assert.assertThrows;

import dev.cel.expr.CheckedExpr;
import dev.cel.expr.Decl;
import dev.cel.expr.Expr;
import dev.cel.expr.ParsedExpr;
import com.google.common.base.Joiner;
import com.google.common.base.Strings;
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
import dev.cel.common.CelIssue;
import dev.cel.common.CelOptions;
import dev.cel.common.CelOverloadDecl;
import dev.cel.common.CelProtoAbstractSyntaxTree;
import dev.cel.common.CelSource;
import dev.cel.common.CelValidationException;
import dev.cel.common.CelValidationResult;
import dev.cel.common.CelVarDecl;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.internal.EnvVisitor;
import dev.cel.common.internal.Errors;
import dev.cel.common.types.CelProtoTypes;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypeProvider;
import dev.cel.common.types.EnumType;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.NullableType;
import dev.cel.common.types.SimpleType;
import dev.cel.common.types.StructType;
import dev.cel.common.types.StructTypeReference;
import dev.cel.common.types.TypeParamType;
import dev.cel.common.types.TypeType;
import dev.cel.compiler.CelCompiler;
import dev.cel.compiler.CelCompilerBuilder;
import dev.cel.compiler.CelCompilerFactory;
import dev.cel.expr.conformance.proto2.TestAllTypesExtensions;
import dev.cel.expr.conformance.proto2.TestAllTypesProto;
import dev.cel.expr.conformance.proto3.TestAllTypes;
import dev.cel.extensions.CelExtensions;
import dev.cel.extensions.CelOptionalLibrary;
import dev.cel.parser.CelMacro;
import dev.cel.parser.CelStandardMacro;
import java.util.ArrayList;
import java.util.Collections;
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
    assertThat(newCheckerBuilder.celTypeProvider()).isEqualTo(customTypeProvider);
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

  private static CelType nestedListType(int depth, CelType leaf) {
    CelType result = leaf;
    for (int i = 0; i < depth; i++) {
      result = ListType.create(result);
    }
    return result;
  }

  private static CelType nestedMapType(int depth, CelType leaf) {
    CelType result = leaf;
    for (int i = 0; i < depth; i++) {
      result = MapType.create(result, result);
    }
    return result;
  }

  private static CelType nestedTypeType(int depth, CelType leaf) {
    CelType result = leaf;
    for (int i = 0; i < depth; i++) {
      result = TypeType.create(result);
    }
    return result;
  }

  private static String nestedMapTypeExpr(int depth, String body) {
    StringBuilder expr = new StringBuilder();
    for (int i = 0; i < depth; i++) {
      expr.append("x")
          .append(i)
          .append(" == {x")
          .append(i + 1)
          .append(": x")
          .append(i + 1)
          .append("} && ");
    }
    expr.append(body);
    String result = expr.toString();
    for (int i = depth; i >= 0; i--) {
      result = "[].all(x" + i + ", " + result + ")";
    }
    return result;
  }

  private static String nestedMapConditions(int count) {
    List<String> conditions = new ArrayList<>();
    StringBuilder operand = new StringBuilder("x0");
    for (int i = 0; i < count; i++) {
      conditions.add(operand + "[" + operand + "[{}]] == {}");
      operand.append("[{}]");
    }
    return Joiner.on(" && ").join(conditions);
  }

  private static String chainedBindExpr(int depth) {
    String result = "x" + depth + " == 1";
    for (int i = depth; i >= 1; i--) {
      result = "cel.bind(x" + i + ", {x" + (i - 1) + ": x" + (i - 1) + "}, " + result + ")";
    }
    return "cel.bind(x0, {1: 1}, " + result + ")";
  }

  private static CelCompilerBuilder baseComplexityCompilerBuilder() {
    TypeParamType typeParamA = TypeParamType.create("A");
    return CelCompilerFactory.standardCelCompilerBuilder()
        .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
        .addLibraries(CelOptionalLibrary.INSTANCE, CelExtensions.bindings())
        .addMessageTypes(TestAllTypes.getDescriptor())
        // 5 nodes.
        .addVar("list_of_int", nestedListType(4, SimpleType.INT))
        // 41 nodes each, nested 40 deep.
        .addVar("deep_list_of_int", nestedListType(40, SimpleType.INT))
        .addVar("deep_list_of_string", nestedListType(40, SimpleType.STRING))
        // 31 nodes each.
        .addVar("map_of_int", nestedMapType(4, SimpleType.INT))
        .addVar("map_of_dyn", nestedMapType(4, SimpleType.DYN))
        // 64 nodes each.
        .addVar("list_64_int", nestedListType(63, SimpleType.INT))
        .addVar("list_64_dyn", nestedListType(63, SimpleType.DYN))
        .addVar("list_64_wrapper", nestedListType(63, NullableType.create(SimpleType.INT)))
        .addVar("wide_64_int", ListType.create(nestedMapType(5, SimpleType.INT)))
        .addVar("wide_64_dyn", ListType.create(nestedMapType(5, SimpleType.DYN)))
        // 47 nodes each.
        .addVar("wide_type_int", nestedMapType(4, TypeType.create(SimpleType.INT)))
        .addVar("wide_type_uint", nestedMapType(4, TypeType.create(SimpleType.UINT)))
        // 64 nodes each.
        .addVar("type_64_int", nestedTypeType(63, SimpleType.INT))
        .addVar("type_64_wrapper", nestedTypeType(63, NullableType.create(SimpleType.INT)))
        .addVar("dyn_var", SimpleType.DYN)
        .addVar("m", StructTypeReference.create(TestAllTypes.getDescriptor().getFullName()))
        .addFunctionDeclarations(
            CelFunctionDecl.newFunctionDeclaration(
                "accept_list_4",
                CelOverloadDecl.newGlobalOverload(
                    "accept_list_4_overload", SimpleType.BOOL, nestedListType(3, typeParamA))),
            CelFunctionDecl.newFunctionDeclaration(
                "accept_list_5",
                CelOverloadDecl.newGlobalOverload(
                    "accept_list_5_overload", SimpleType.BOOL, nestedListType(4, typeParamA))),
            CelFunctionDecl.newFunctionDeclaration(
                "accept_type_4",
                CelOverloadDecl.newGlobalOverload(
                    "accept_type_4_overload",
                    SimpleType.BOOL,
                    TypeType.create(nestedListType(2, SimpleType.STRING)))),
            CelFunctionDecl.newFunctionDeclaration(
                "accept_type_5",
                CelOverloadDecl.newGlobalOverload(
                    "accept_type_5_overload",
                    SimpleType.BOOL,
                    TypeType.create(nestedListType(3, SimpleType.STRING)))),
            CelFunctionDecl.newFunctionDeclaration(
                "take_many",
                CelOverloadDecl.newGlobalOverload(
                    "take_many_overload",
                    SimpleType.BOOL,
                    ImmutableList.copyOf(Collections.nCopies(9, typeParamA)))),
            CelFunctionDecl.newFunctionDeclaration(
                "overloaded_f",
                CelOverloadDecl.newGlobalOverload(
                    "overloaded_f_generic",
                    ListType.create(typeParamA),
                    typeParamA,
                    SimpleType.DYN),
                CelOverloadDecl.newGlobalOverload(
                    "overloaded_f_specific",
                    SimpleType.INT,
                    nestedListType(3, SimpleType.INT),
                    SimpleType.INT)),
            CelFunctionDecl.newFunctionDeclaration(
                "unused_complex_f",
                CelOverloadDecl.newGlobalOverload(
                    "unused_complex_f_complex", SimpleType.INT, nestedListType(10, SimpleType.INT)),
                CelOverloadDecl.newGlobalOverload(
                    "unused_complex_f_simple", SimpleType.INT, SimpleType.INT)));
  }

  private enum DefaultLimitPassCase {
    NESTED_MAP_TYPE_AT_LIMIT(nestedMapTypeExpr(5, "(true ? x0 : x0) == x0 && [x0] == [x0]")),
    NESTED_MAP_CONDITIONS_ALL_AT_LIMIT("[{}].all(x0, " + nestedMapConditions(4) + ")"),
    NESTED_MAP_CONDITIONS_MAP_AT_LIMIT("[{}].map(x0, (" + nestedMapConditions(4) + ") ? x0 : x0)"),
    JOIN_DEEP_LIST_AND_DYN("true ? list_64_int : list_64_dyn"),
    JOIN_DEEP_LIST_AND_WRAPPER("true ? list_64_wrapper : list_64_int"),
    JOIN_WIDE_MAP_AND_DYN("true ? wide_64_int : wide_64_dyn"),
    JOIN_WIDE_MAP_OF_TYPE("true ? wide_type_int : wide_type_uint"),
    JOIN_DEEP_TYPE_OF_TYPE("true ? type_64_int : type_64_wrapper"),
    MULTI_ARG_RESETS_BUDGET(
        "take_many(" + Joiner.on(", ").join(Collections.nCopies(9, "list_64_int")) + ")");

    private final String expr;

    DefaultLimitPassCase(String expr) {
      this.expr = expr;
    }
  }

  @Test
  public void defaultLimit_withinLimit_succeeds(@TestParameter DefaultLimitPassCase testCase)
      throws Exception {
    CelCompiler compiler = baseComplexityCompilerBuilder().build();

    CelValidationResult result = compiler.compile(testCase.expr);

    assertThat(result.hasError()).isFalse();
  }

  private enum DefaultLimitFailCase {
    NESTED_MAP_TYPE_OVER_LIMIT(nestedMapTypeExpr(6, "true")),
    NESTED_MAP_CONDITIONS_ALL_OVER_LIMIT("[{}].all(x0, " + nestedMapConditions(5) + ")"),
    NESTED_MAP_CONDITIONS_MAP_OVER_LIMIT(
        "[{}].map(x0, (" + nestedMapConditions(5) + ") ? x0 : x0)"),
    DEEP_NESTED_MAP_CONDITIONS("[{}].all(x0, " + nestedMapConditions(25) + ")"),
    DEEP_NESTED_MAP_VARS(nestedMapTypeExpr(25, "x0 == 1")),
    DEEP_CHAINED_BINDS(chainedBindExpr(25));

    private final String expr;

    DefaultLimitFailCase(String expr) {
      this.expr = expr;
    }
  }

  @Test
  public void defaultLimit_exceedsLimit_fails(@TestParameter DefaultLimitFailCase testCase)
      throws Exception {
    CelCompiler compiler = baseComplexityCompilerBuilder().build();

    CelValidationResult result = compiler.compile(testCase.expr);

    assertThat(result.hasError()).isTrue();
    assertThat(result.getErrors()).hasSize(1);
    assertThat(result.getErrors().get(0).getMessage())
        .isEqualTo("maximum type complexity exceeded: 64");
  }

  private enum CustomLimitPassCase {
    AT_LIMIT("[[[1]]]", 4),
    DYN_TO_TYPE_AT_LIMIT("accept_list_4(dyn_var)", 4),
    TYPE_OF_TYPE_AT_LIMIT("accept_type_4(type(1))", 4),
    UNUSED_COMPLEX_OVERLOAD("unused_complex_f(1)", 4),
    NEGATIVE_LIMIT_DISABLES_CHECK(nestedMapTypeExpr(6, "true"), -1);

    private final String expr;
    private final int maxTypeComplexity;

    CustomLimitPassCase(String expr, int maxTypeComplexity) {
      this.expr = expr;
      this.maxTypeComplexity = maxTypeComplexity;
    }
  }

  @Test
  public void customLimit_withinLimit_succeeds(@TestParameter CustomLimitPassCase testCase)
      throws Exception {
    CelCompiler compiler =
        baseComplexityCompilerBuilder()
            .setOptions(CelOptions.current().maxTypeComplexity(testCase.maxTypeComplexity).build())
            .build();

    CelValidationResult result = compiler.compile(testCase.expr);

    assertThat(result.hasError()).isFalse();
  }

  private enum CustomLimitFailCase {
    INNERMOST_OVER_LIMIT("[[[[[[1]]]]]]", 4, 2),
    DECLARED_TYPE_OVER_LIMIT("list_of_int", 4, 0),
    LIST_FIRST_ELEM_OVER_LIMIT("[deep_list_of_int] == []", 4, 0),
    LIST_JOIN_OVER_LIMIT("[map_of_int, map_of_dyn] == []", 5, 0),
    MAP_VALUE_JOIN_OVER_LIMIT("{1: map_of_int, 2: map_of_dyn} == {}", 5, 0),
    OPTIONAL_LIST_ELEM("[?[[[1]]], ?1]", 4, 2),
    OPTIONAL_MAP_VALUE("{?1: [[[1]]], ?2: 1}", 4, 5),
    CALL_ARG_OVER_LIMIT("deep_list_of_int == deep_list_of_string", 4, 0),
    DYN_TO_TYPE_OVER_LIMIT("accept_list_5(dyn_var)", 4, 13),
    TYPE_OF_TYPE_OVER_LIMIT("accept_type_5(type(1))", 4, 13),
    EARLIER_OVERLOAD_RESULT_OVER_LIMIT("[].map(x, overloaded_f(x, dyn_var))", 4, 22),
    STRUCT_NON_MESSAGE_TYPE_OVER_LIMIT("type_64_int{}", 4, 11);

    private final String expr;
    private final int maxTypeComplexity;
    private final int errorColumn;

    CustomLimitFailCase(String expr, int maxTypeComplexity, int errorColumn) {
      this.expr = expr;
      this.maxTypeComplexity = maxTypeComplexity;
      this.errorColumn = errorColumn;
    }
  }

  @Test
  public void customLimit_exceedsLimit_fails(@TestParameter CustomLimitFailCase testCase)
      throws Exception {
    CelCompiler compiler =
        baseComplexityCompilerBuilder()
            .setOptions(CelOptions.current().maxTypeComplexity(testCase.maxTypeComplexity).build())
            .build();

    CelValidationResult result = compiler.compile(testCase.expr);

    assertThat(result.hasError()).isTrue();
    assertThat(result.getErrors()).hasSize(1);
    CelIssue issue = result.getErrors().get(0);
    assertThat(issue.getMessage())
        .isEqualTo("maximum type complexity exceeded: " + testCase.maxTypeComplexity);
    assertThat(issue.getSourceLocation().getLine()).isEqualTo(1);
    assertThat(issue.getSourceLocation().getColumn()).isEqualTo(testCase.errorColumn);
  }

  private enum ReportsErrorOnceTestCase {
    CONDITIONAL_RESULT("(true ? x0 : x0) == x0", 8),
    LIST_LITERAL("[x0] == []", 0),
    MAP_LITERAL("{1: x0} == {}", 0),
    COMPREHENSION_RESULT("[1].map(y, x0) == []", 7),
    COMPREHENSION_RANGE("x0.all(y, true)", 0),
    SELECT_OPERAND("x0.foo == 1", 0),
    SELECT_CHAIN_TARGET("x0.f.g.undefined()", 0),
    STRUCT_FIELD("cel.expr.conformance.proto3.TestAllTypes{single_int32: x0} == m", 53),
    OPTIONAL_SELECT_TARGET("x0.?foo.hasValue()", 0);

    private final String body;
    private final int columnOffset;

    ReportsErrorOnceTestCase(String body, int columnOffset) {
      this.body = body;
      this.columnOffset = columnOffset;
    }
  }

  @Test
  public void defaultLimit_reportsErrorOnce(@TestParameter ReportsErrorOnceTestCase testCase)
      throws Exception {
    CelCompiler compiler = baseComplexityCompilerBuilder().build();
    String expr = nestedMapTypeExpr(6, testCase.body);
    int bodyOffset = expr.indexOf(testCase.body);

    CelValidationResult result = compiler.compile(expr);

    assertThat(result.hasError()).isTrue();
    assertThat(result.getErrors()).hasSize(1);
    CelIssue issue = result.getErrors().get(0);
    assertThat(issue.getMessage()).isEqualTo("maximum type complexity exceeded: 64");
    assertThat(issue.getSourceLocation().getLine()).isEqualTo(1);
    assertThat(issue.getSourceLocation().getColumn()).isEqualTo(bodyOffset + testCase.columnOffset);
  }

  private enum ExpectedResultTypeTestCase {
    EXPR_TYPE_OVER_LIMIT_REPLACES_MISMATCH("list_of_int", SimpleType.STRING),
    EXPECTED_TYPE_OVER_LIMIT("[]", nestedListType(17, SimpleType.INT));

    private final String expr;
    private final CelType expectedResultType;

    ExpectedResultTypeTestCase(String expr, CelType expectedResultType) {
      this.expr = expr;
      this.expectedResultType = expectedResultType;
    }
  }

  @Test
  public void expectedResultType_exceedingLimitRejected(
      @TestParameter ExpectedResultTypeTestCase testCase) throws Exception {
    CelCompiler compiler =
        baseComplexityCompilerBuilder()
            .setResultType(testCase.expectedResultType)
            .setOptions(CelOptions.current().maxTypeComplexity(4).build())
            .build();

    CelValidationResult result = compiler.compile(testCase.expr);

    assertThat(result.hasError()).isTrue();
    assertThat(result.getErrors()).hasSize(1);
    assertThat(result.getErrors().get(0).getMessage())
        .isEqualTo("maximum type complexity exceeded: 4");
  }

  @Test
  public void maxTypeComplexity_stopsCheckingPreservingPriorErrors() throws Exception {
    CelCompiler compiler =
        baseComplexityCompilerBuilder()
            .setOptions(CelOptions.current().maxTypeComplexity(4).build())
            .build();

    CelValidationResult result = compiler.compile("[undefined1, [[[[[1]]]]], undefined2]");

    assertThat(result.hasError()).isTrue();
    ImmutableList<CelIssue> errors = result.getErrors();
    assertThat(errors).hasSize(2);
    assertThat(errors.get(0).getMessage()).contains("undeclared reference to 'undefined1'");
    assertThat(errors.get(1).getMessage()).isEqualTo("maximum type complexity exceeded: 4");
    assertThat(errors.get(1).getSourceLocation().getColumn()).isEqualTo(14);
  }

  @Test
  public void check_comprehensionOverTypeParamRange_bindsRangeToDyn() throws Exception {
    CelCompiler compiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
            .build();

    CelValidationResult result =
        compiler.compile("[].all(x, x.all(y, true) && x == 1 && x == 'a')");

    assertThat(result.hasError()).isFalse();
    assertThat(result.getAst().getResultType()).isEqualTo(SimpleType.BOOL);
  }

  @Test
  public void check_instanceCallNoMatchingOverload_formatsReceiverType() throws Exception {
    CelCompiler compiler = CelCompilerFactory.standardCelCompilerBuilder().build();

    CelValidationResult result = compiler.compile("'a'.contains(1)");

    assertThat(result.hasError()).isTrue();
    assertThat(result.getErrors()).hasSize(1);
    assertThat(result.getErrors().get(0).getMessage())
        .contains("found no matching overload for 'contains' applied to 'string.(int)'");
  }

  @Test
  @SuppressWarnings("deprecation") // Testing legacy Env/ExprChecker state cleanup on abort.
  public void legacyExprChecker_abortRestoresEnvScopesAndReturnsUncheckedAst() throws Exception {
    CelCompiler parser = baseComplexityCompilerBuilder().build();
    CelAbstractSyntaxTree badAst =
        parser.parse("a.b == 1 || " + nestedMapTypeExpr(6, "true")).getAst();
    Errors errors = new Errors("<input>", badAst.getSource().getContent().toString());
    Env env = Env.standard(errors, new DescriptorTypeProvider(), CelOptions.DEFAULT);
    env.add(CelVarDecl.newVarDeclaration("a.b", SimpleType.INT));
    int initialScopeDepth = env.scopeDepth();

    CelAbstractSyntaxTree checkedOrParsed =
        ExprChecker.typecheck(
            env, CelContainer.ofName(""), badAst, com.google.common.base.Optional.absent());

    assertThat(checkedOrParsed.isChecked()).isFalse();
    assertThat(checkedOrParsed.getExpr()).isEqualTo(badAst.getExpr());
    assertThat(env.scopeDepth()).isEqualTo(initialScopeDepth);
    assertThat(env.getTypeMap()).containsEntry(badAst.getExpr().id(), SimpleType.ERROR);
    assertThat(env.getTypeMap().size()).isGreaterThan(1);
    assertThat(ImmutableSet.copyOf(env.getTypeMap().values())).containsExactly(SimpleType.ERROR);
    assertThat(env.getRefMap()).isEmpty();
    assertThat(env.tryLookupIdent(CelContainer.ofName(""), "x0")).isNull();
    assertThat(errors.getErrorCount()).isEqualTo(1);
    assertThat(errors.getErrors().get(0).rawMessage())
        .isEqualTo("maximum type complexity exceeded: 64");

    // Reusing the same Env for a subsequent valid expression works cleanly.
    CelAbstractSyntaxTree okAst = parser.parse("1 + 2").getAst();
    CelAbstractSyntaxTree okResult =
        ExprChecker.typecheck(
            env, CelContainer.ofName(""), okAst, com.google.common.base.Optional.absent());
    assertThat(okResult.isChecked()).isTrue();
    assertThat(okResult.getResultType()).isEqualTo(SimpleType.INT);
    assertThat(errors.getErrorCount()).isEqualTo(1);
  }

  @Test
  @SuppressWarnings("deprecation") // Testing deprecated ExprChecker.check ERROR fallback.
  public void legacyExprCheckerCheck_abortPopulatesErrorTypesForAllNodes() throws Exception {
    CelCompiler parser = baseComplexityCompilerBuilder().build();
    String deepNestedList = Strings.repeat("[", 64) + "1" + Strings.repeat("]", 64);
    CelAbstractSyntaxTree badAst = parser.parse("1 + " + deepNestedList).getAst();
    ParsedExpr parsedExpr = CelProtoAbstractSyntaxTree.fromCelAst(badAst).toParsedExpr();
    Errors errors = new Errors("<input>", badAst.getSource().getContent().toString());
    Env env = Env.standard(errors, new DescriptorTypeProvider(), CelOptions.DEFAULT);

    CheckedExpr checkedExpr = ExprChecker.check(env, "", parsedExpr);

    Expr root = checkedExpr.getExpr();
    Expr leftArg = root.getCallExpr().getArgs(0);
    Expr rightArg = root.getCallExpr().getArgs(1);
    assertThat(checkedExpr.getTypeMapMap()).hasSize(env.getTypeMap().size());
    assertThat(ImmutableSet.copyOf(checkedExpr.getTypeMapMap().values()))
        .containsExactly(CelProtoTypes.ERROR);
    assertThat(checkedExpr.getTypeMapMap()).containsEntry(root.getId(), CelProtoTypes.ERROR);
    assertThat(checkedExpr.getTypeMapMap()).containsEntry(leftArg.getId(), CelProtoTypes.ERROR);
    assertThat(checkedExpr.getTypeMapMap()).containsEntry(rightArg.getId(), CelProtoTypes.ERROR);
    assertThat(env.getType(root)).isEqualTo(CelProtoTypes.ERROR);
    assertThat(env.getType(leftArg)).isEqualTo(CelProtoTypes.ERROR);
    assertThat(env.getType(rightArg)).isEqualTo(CelProtoTypes.ERROR);
    assertThat(env.getRefMap()).isEmpty();
    assertThat(errors.getErrorCount()).isEqualTo(1);
    assertThat(errors.getErrors().get(0).rawMessage())
        .isEqualTo("maximum type complexity exceeded: 64");
  }
}
