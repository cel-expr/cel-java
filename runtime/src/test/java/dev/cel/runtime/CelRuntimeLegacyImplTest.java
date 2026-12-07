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

package dev.cel.runtime;

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.util.concurrent.MoreExecutors.newDirectExecutorService;
import static dev.cel.common.CelFunctionDecl.newFunctionDeclaration;
import static dev.cel.common.CelOverloadDecl.newGlobalOverload;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.protobuf.Any;
import com.google.protobuf.BoolValue;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.Message;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.CelErrorCode;
import dev.cel.common.CelException;
import dev.cel.common.exceptions.CelDivideByZeroException;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypeProvider;
import dev.cel.common.types.OpaqueType;
import dev.cel.common.types.SimpleType;
import dev.cel.common.types.TypeType;
import dev.cel.common.values.OpaqueValue;
import dev.cel.compiler.CelCompiler;
import dev.cel.compiler.CelCompilerFactory;
import dev.cel.expr.conformance.proto3.TestAllTypes;
import dev.cel.runtime.CelStandardFunctions.StandardFunction;
import java.util.Optional;
import java.util.function.Function;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
@SuppressWarnings("deprecation") // Tests legacy runtime implementation.
public final class CelRuntimeLegacyImplTest {

  @Test
  public void evalException() throws CelException {
    CelCompiler compiler = CelCompilerFactory.standardCelCompilerBuilder().build();
    CelRuntime runtime = CelRuntimeFactory.legacyCelRuntimeBuilder().build();
    CelRuntime.Program program = runtime.createProgram(compiler.compile("1/0").getAst());
    CelEvaluationException e = assertThrows(CelEvaluationException.class, program::eval);
    assertThat(e).hasCauseThat().isInstanceOf(CelDivideByZeroException.class);
  }

  @Test
  public void newWellKnownTypeMessage_inDynamicMessage_withSetTypeFactory() throws Exception {
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addMessageTypes(BoolValue.getDescriptor())
            .build();
    CelRuntime celRuntime =
        CelRuntimeFactory.legacyCelRuntimeBuilder()
            // CEL-Internal-2
            .setTypeFactory(
                (typeName) ->
                    typeName.equals("google.protobuf.BoolValue")
                        ? DynamicMessage.newBuilder(BoolValue.getDescriptor())
                        : null)
            .build();

    CelAbstractSyntaxTree ast =
        celCompiler.compile("google.protobuf.BoolValue{value: false}").getAst();

    assertThat(celRuntime.createProgram(ast).eval()).isEqualTo(false);
  }

  @Test
  public void newWellKnownTypeMessage_inAnyMessage_withSetTypeFactory() throws Exception {
    FileDescriptorSet fds =
        FileDescriptorSet.newBuilder()
            // Copy the WKT descriptors
            .addFile(Any.getDescriptor().getFile().toProto())
            .addFile(BoolValue.getDescriptor().getFile().toProto())
            .build();
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder().addFileTypes(fds).build();
    CelRuntime celRuntime =
        CelRuntimeFactory.legacyCelRuntimeBuilder()
            // CEL-Internal-2
            .addFileTypes(fds)
            .setTypeFactory(
                (typeName) ->
                    typeName.equals("google.protobuf.Any")
                        ? Any.newBuilder().setTypeUrl("google.protobuf.DoubleValue")
                        : null)
            .build();

    CelAbstractSyntaxTree ast =
        celCompiler
            .compile(
                "google.protobuf.Any{type_url: 'types.googleapis.com/google.protobuf.DoubleValue'}")
            .getAst();

    assertThat(celRuntime.createProgram(ast).eval()).isEqualTo(0.0d);
  }

  @Test
  public void standardEnvironmentDisabledForRuntime_throws() throws Exception {
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder().setStandardEnvironmentEnabled(true).build();
    CelRuntime celRuntime =
        CelRuntimeFactory.legacyCelRuntimeBuilder().setStandardEnvironmentEnabled(false).build();
    CelAbstractSyntaxTree ast = celCompiler.compile("size('hello')").getAst();
    CelRuntime.Program program = celRuntime.createProgram(ast);

    CelEvaluationException e = assertThrows(CelEvaluationException.class, program::eval);
    assertThat(e)
        .hasMessageThat()
        .contains("No matching overload for function 'size'. Overload candidates: size_string");
  }

  @Test
  public void toRuntimeBuilder_isNewInstance() {
    CelRuntimeBuilder celRuntimeBuilder = CelRuntimeFactory.legacyCelRuntimeBuilder();
    CelRuntimeLegacyImpl celRuntime = (CelRuntimeLegacyImpl) celRuntimeBuilder.build();

    CelRuntimeLegacyImpl.Builder newRuntimeBuilder =
        (CelRuntimeLegacyImpl.Builder) celRuntime.toRuntimeBuilder();

    assertThat(newRuntimeBuilder).isNotEqualTo(celRuntimeBuilder);
  }

  @Test
  public void toRuntimeBuilder_isImmutable() {
    CelRuntimeBuilder originalRuntimeBuilder = CelRuntimeFactory.legacyCelRuntimeBuilder();
    CelRuntimeLegacyImpl celRuntime = (CelRuntimeLegacyImpl) originalRuntimeBuilder.build();
    originalRuntimeBuilder.addLibraries(runtimeBuilder -> {});

    CelRuntimeLegacyImpl.Builder newRuntimeBuilder =
        (CelRuntimeLegacyImpl.Builder) celRuntime.toRuntimeBuilder();

    assertThat(newRuntimeBuilder.celRuntimeLibraries.build()).isEmpty();
  }

  @Test
  public void toRuntimeBuilder_collectionProperties_copied() {
    CelRuntimeBuilder celRuntimeBuilder = CelRuntimeFactory.legacyCelRuntimeBuilder();
    celRuntimeBuilder.addMessageTypes(TestAllTypes.getDescriptor());
    celRuntimeBuilder.addFileTypes(TestAllTypes.getDescriptor().getFile());
    celRuntimeBuilder.addFunctionBindings(CelFunctionBinding.from("test", Integer.class, arg -> 1));
    celRuntimeBuilder.addLibraries(runtimeBuilder -> {});
    int originalFileTypesSize =
        ((CelRuntimeLegacyImpl.Builder) celRuntimeBuilder).fileTypes.build().size();
    CelRuntimeLegacyImpl celRuntime = (CelRuntimeLegacyImpl) celRuntimeBuilder.build();

    CelRuntimeLegacyImpl.Builder newRuntimeBuilder =
        (CelRuntimeLegacyImpl.Builder) celRuntime.toRuntimeBuilder();

    assertThat(newRuntimeBuilder.customFunctionBindings).hasSize(1);
    assertThat(newRuntimeBuilder.celRuntimeLibraries.build()).hasSize(1);
    assertThat(newRuntimeBuilder.fileTypes.build()).hasSize(originalFileTypesSize);
  }

  @Test
  public void toRuntimeBuilder_collectionProperties_areImmutable() {
    CelRuntimeBuilder celRuntimeBuilder = CelRuntimeFactory.legacyCelRuntimeBuilder();
    CelRuntimeLegacyImpl celRuntime = (CelRuntimeLegacyImpl) celRuntimeBuilder.build();
    CelRuntimeLegacyImpl.Builder newRuntimeBuilder =
        (CelRuntimeLegacyImpl.Builder) celRuntime.toRuntimeBuilder();

    // Mutate the original builder containing collections
    celRuntimeBuilder.addMessageTypes(TestAllTypes.getDescriptor());
    celRuntimeBuilder.addFileTypes(TestAllTypes.getDescriptor().getFile());
    celRuntimeBuilder.addFunctionBindings(CelFunctionBinding.from("test", Integer.class, arg -> 1));
    celRuntimeBuilder.addLibraries(runtimeBuilder -> {});

    assertThat(newRuntimeBuilder.customFunctionBindings).isEmpty();
    assertThat(newRuntimeBuilder.celRuntimeLibraries.build()).isEmpty();
    assertThat(newRuntimeBuilder.fileTypes.build()).isEmpty();
  }

  @Test
  public void toRuntimeBuilder_optionalProperties() {
    Function<String, Message.Builder> customTypeFactory = (typeName) -> TestAllTypes.newBuilder();
    CelStandardFunctions overriddenStandardFunctions =
        CelStandardFunctions.newBuilder().includeFunctions(StandardFunction.ADD).build();
    CelRuntimeBuilder celRuntimeBuilder =
        CelRuntimeFactory.legacyCelRuntimeBuilder()
            .setStandardEnvironmentEnabled(false)
            .setTypeFactory(customTypeFactory)
            .setStandardFunctions(overriddenStandardFunctions);
    CelRuntime celRuntime = celRuntimeBuilder.build();

    CelRuntimeLegacyImpl.Builder newRuntimeBuilder =
        (CelRuntimeLegacyImpl.Builder) celRuntime.toRuntimeBuilder();

    assertThat(newRuntimeBuilder.customTypeFactory).isEqualTo(customTypeFactory);
    assertThat(newRuntimeBuilder.overriddenStandardFunctions)
        .isEqualTo(overriddenStandardFunctions);
  }

  @Test
  public void toRuntimeBuilder_asyncProperties_copied() {
    ListeningExecutorService executor = newDirectExecutorService();
    CelAsyncEvaluationOptions options =
        CelAsyncEvaluationOptions.newBuilder().setMaxConcurrency(5).build();
    CelRuntimeBuilder celRuntimeBuilder =
        CelRuntimeFactory.legacyCelRuntimeBuilder()
            .setAsyncEvaluationOptions(options)
            .setAsyncExecutor(executor);
    CelRuntime celRuntime = celRuntimeBuilder.build();

    CelRuntimeLegacyImpl.Builder newRuntimeBuilder =
        (CelRuntimeLegacyImpl.Builder) celRuntime.toRuntimeBuilder();

    assertThat(newRuntimeBuilder.asyncEvaluationOptions).isEqualTo(options);
    assertThat(newRuntimeBuilder.asyncExecutor).isEqualTo(executor);
  }

  @Test
  public void evalAsync_legacyInterpreter_throwsUnsupportedOperationException() throws Exception {
    CelCompiler compiler = CelCompilerFactory.standardCelCompilerBuilder().build();
    CelRuntime runtime = CelRuntimeFactory.legacyCelRuntimeBuilder().build();
    CelRuntime.Program program = runtime.createProgram(compiler.compile("1 + 1").getAst());
    CelVariableResolver resolver = name -> Optional.of(1L);

    assertThrows(UnsupportedOperationException.class, program::evalAsync);
    assertThrows(UnsupportedOperationException.class, () -> program.evalAsync(ImmutableMap.of()));
    assertThrows(
        UnsupportedOperationException.class,
        () -> program.evalAsync(ImmutableMap.of(), CelFunctionResolver.EMPTY));
    assertThrows(
        UnsupportedOperationException.class,
        () -> program.evalAsync(TestAllTypes.getDefaultInstance()));
    assertThrows(UnsupportedOperationException.class, () -> program.evalAsync(resolver));
    assertThrows(
        UnsupportedOperationException.class,
        () -> program.evalAsync(resolver, CelFunctionResolver.EMPTY));
    assertThrows(UnsupportedOperationException.class, () -> program.evalAsync((PartialVars) null));
  }

  @Test
  public void eval_narrowedDynOverloadFallback_dispatchesByRuntimeValueType() throws Exception {
    CelCompiler compiler = CelCompilerFactory.standardCelCompilerBuilder().build();
    CelRuntime runtime = CelRuntimeFactory.legacyCelRuntimeBuilder().build();
    CelRuntime.Program program =
        runtime.createProgram(compiler.compile("-([1] + dyn([1.5]))[1]").getAst());

    Object result = program.eval();

    assertThat(result).isEqualTo(-1.5d);
  }

  @Test
  public void eval_standaloneBindingsWithDuplicateRuntimeArgTypes_throwsAmbiguousOverload()
      throws Exception {
    CelCompiler compiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addFunctionDeclarations(
                newFunctionDeclaration(
                    "dup",
                    newGlobalOverload("dup_int", SimpleType.INT, SimpleType.INT),
                    newGlobalOverload("dup_str", SimpleType.INT, SimpleType.STRING)))
            .build();
    CelRuntime runtime =
        CelRuntimeFactory.legacyCelRuntimeBuilder()
            .addFunctionBindings(
                CelFunctionBinding.from("dup_int", Long.class, x -> x),
                CelFunctionBinding.from("dup_str", Long.class, x -> x))
            .build();
    CelRuntime.Program program = runtime.createProgram(compiler.compile("dup(dyn(1))").getAst());

    CelEvaluationException e = assertThrows(CelEvaluationException.class, program::eval);

    assertThat(e.getErrorCode()).isEqualTo(CelErrorCode.AMBIGUOUS_OVERLOAD);
  }

  @Test
  public void setTypeProvider_null_throwsNullPointerException() {
    CelRuntimeBuilder runtimeBuilder = CelRuntimeFactory.legacyCelRuntimeBuilder();

    assertThrows(NullPointerException.class, () -> runtimeBuilder.setTypeProvider(null));
  }

  @Test
  public void eval_multipleLibrariesAndUserTypeProvider_userProviderBeforeLibraries_mergesAll()
      throws Exception {
    OpaqueType libTypeA = OpaqueType.create("custom.LibTypeA", SimpleType.DYN);
    OpaqueType libTypeB = OpaqueType.create("custom.LibTypeB", SimpleType.DYN);
    OpaqueType userType = OpaqueType.create("custom.UserType", SimpleType.DYN);
    CelTypeProvider libProviderA = singleTypeProvider(libTypeA);
    CelTypeProvider libProviderB = singleTypeProvider(libTypeB);
    CelTypeProvider userProvider = singleTypeProvider(userType);
    CelRuntimeLibrary runtimeLibA = builder -> builder.setTypeProvider(libProviderA);
    CelRuntimeLibrary runtimeLibNoProvider = builder -> {};
    CelRuntimeLibrary runtimeLibB = builder -> builder.setTypeProvider(libProviderB);
    CelCompiler compiler =
        CelCompilerFactory.standardCelCompilerBuilder().addVar("x", SimpleType.DYN).build();
    CelRuntimeBuilder runtimeBuilder =
        CelRuntimeFactory.legacyCelRuntimeBuilder()
            .setTypeProvider(userProvider)
            .addLibraries(runtimeLibA, runtimeLibNoProvider, runtimeLibB);
    CelRuntime runtime = runtimeBuilder.build();
    CelAbstractSyntaxTree ast = compiler.compile("type(x)").getAst();

    Object resultA =
        runtime
            .createProgram(ast)
            .eval(ImmutableMap.of("x", OpaqueValue.create("custom.LibTypeA", "va")));
    Object resultB =
        runtime
            .createProgram(ast)
            .eval(ImmutableMap.of("x", OpaqueValue.create("custom.LibTypeB", "vb")));
    Object resultU =
        runtime
            .createProgram(ast)
            .eval(ImmutableMap.of("x", OpaqueValue.create("custom.UserType", "vu")));

    assertThat(resultA).isEqualTo(TypeType.create(libTypeA));
    assertThat(resultB).isEqualTo(TypeType.create(libTypeB));
    assertThat(resultU).isEqualTo(TypeType.create(userType));
    assertThat(((CelRuntimeLegacyImpl.Builder) runtimeBuilder).celTypeProvider)
        .isSameInstanceAs(userProvider);
  }

  @Test
  public void eval_multipleLibrariesAndUserTypeProvider_librariesBeforeUserProvider_mergesAll()
      throws Exception {
    OpaqueType libTypeA = OpaqueType.create("custom.LibTypeA", SimpleType.DYN);
    OpaqueType libTypeB = OpaqueType.create("custom.LibTypeB", SimpleType.DYN);
    OpaqueType userType = OpaqueType.create("custom.UserType", SimpleType.DYN);
    CelTypeProvider libProviderA = singleTypeProvider(libTypeA);
    CelTypeProvider libProviderB = singleTypeProvider(libTypeB);
    CelTypeProvider userProvider = singleTypeProvider(userType);
    CelRuntimeLibrary runtimeLibA = builder -> builder.setTypeProvider(libProviderA);
    CelRuntimeLibrary runtimeLibNoProvider = builder -> {};
    CelRuntimeLibrary runtimeLibB = builder -> builder.setTypeProvider(libProviderB);
    CelCompiler compiler =
        CelCompilerFactory.standardCelCompilerBuilder().addVar("x", SimpleType.DYN).build();
    CelRuntimeBuilder runtimeBuilder =
        CelRuntimeFactory.legacyCelRuntimeBuilder()
            .addLibraries(runtimeLibA, runtimeLibNoProvider, runtimeLibB)
            .setTypeProvider(userProvider);
    CelRuntime runtime = runtimeBuilder.build();
    CelAbstractSyntaxTree ast = compiler.compile("type(x)").getAst();

    Object resultA =
        runtime
            .createProgram(ast)
            .eval(ImmutableMap.of("x", OpaqueValue.create("custom.LibTypeA", "va")));
    Object resultB =
        runtime
            .createProgram(ast)
            .eval(ImmutableMap.of("x", OpaqueValue.create("custom.LibTypeB", "vb")));
    Object resultU =
        runtime
            .createProgram(ast)
            .eval(ImmutableMap.of("x", OpaqueValue.create("custom.UserType", "vu")));

    assertThat(resultA).isEqualTo(TypeType.create(libTypeA));
    assertThat(resultB).isEqualTo(TypeType.create(libTypeB));
    assertThat(resultU).isEqualTo(TypeType.create(userType));
    assertThat(((CelRuntimeLegacyImpl.Builder) runtimeBuilder).celTypeProvider)
        .isSameInstanceAs(userProvider);
  }

  @Test
  public void eval_compositeLibraryRegistersMultipleTypeProviders_resolvesAll() throws Exception {
    OpaqueType libTypeA = OpaqueType.create("custom.LibTypeA", SimpleType.DYN);
    OpaqueType libTypeB = OpaqueType.create("custom.LibTypeB", SimpleType.DYN);
    CelRuntimeLibrary compositeLib =
        builder ->
            builder
                .setTypeProvider(singleTypeProvider(libTypeA))
                .setTypeProvider(singleTypeProvider(libTypeB));
    CelCompiler compiler =
        CelCompilerFactory.standardCelCompilerBuilder().addVar("x", SimpleType.DYN).build();
    CelRuntime runtime =
        CelRuntimeFactory.legacyCelRuntimeBuilder().addLibraries(compositeLib).build();
    CelAbstractSyntaxTree ast = compiler.compile("type(x)").getAst();

    Object resultA =
        runtime
            .createProgram(ast)
            .eval(ImmutableMap.of("x", OpaqueValue.create("custom.LibTypeA", "va")));
    Object resultB =
        runtime
            .createProgram(ast)
            .eval(ImmutableMap.of("x", OpaqueValue.create("custom.LibTypeB", "vb")));

    assertThat(resultA).isEqualTo(TypeType.create(libTypeA));
    assertThat(resultB).isEqualTo(TypeType.create(libTypeB));
  }

  @Test
  public void build_libraryThrows_clearsCollectorAndAllowsSubsequentSetTypeProvider() {
    OpaqueType libType = OpaqueType.create("custom.LibType", SimpleType.DYN);
    OpaqueType userType = OpaqueType.create("custom.UserType", SimpleType.DYN);
    OpaqueType otherUserType = OpaqueType.create("custom.OtherUserType", SimpleType.DYN);
    CelTypeProvider userProvider = singleTypeProvider(userType);
    CelTypeProvider otherUserProvider = singleTypeProvider(otherUserType);
    CelRuntimeLibrary throwingLib =
        builder -> {
          builder.setTypeProvider(singleTypeProvider(libType));
          throw new IllegalStateException("library failure");
        };
    CelRuntimeBuilder runtimeBuilder =
        CelRuntimeFactory.legacyCelRuntimeBuilder()
            .setTypeProvider(userProvider)
            .addLibraries(throwingLib);

    assertThrows(IllegalStateException.class, runtimeBuilder::build);
    assertThat(((CelRuntimeLegacyImpl.Builder) runtimeBuilder).celTypeProvider)
        .isSameInstanceAs(userProvider);

    runtimeBuilder.setTypeProvider(otherUserProvider);

    assertThat(((CelRuntimeLegacyImpl.Builder) runtimeBuilder).celTypeProvider)
        .isSameInstanceAs(otherUserProvider);
  }

  @Test
  public void eval_typeProviderPrecedence_firstLibraryWinsOverLaterLibraryAndUser()
      throws Exception {
    OpaqueType firstLibType = OpaqueType.create("custom.Conflict", SimpleType.INT);
    OpaqueType secondLibType = OpaqueType.create("custom.Conflict", SimpleType.STRING);
    OpaqueType userType = OpaqueType.create("custom.Conflict", SimpleType.BOOL);
    CelCompiler compiler =
        CelCompilerFactory.standardCelCompilerBuilder().addVar("x", SimpleType.DYN).build();
    CelRuntime runtime =
        CelRuntimeFactory.legacyCelRuntimeBuilder()
            .setTypeProvider(singleTypeProvider(userType))
            .addLibraries(
                builder -> builder.setTypeProvider(singleTypeProvider(firstLibType)),
                builder -> builder.setTypeProvider(singleTypeProvider(secondLibType)))
            .build();
    CelAbstractSyntaxTree ast = compiler.compile("type(x)").getAst();

    Object result =
        runtime
            .createProgram(ast)
            .eval(ImmutableMap.of("x", OpaqueValue.create("custom.Conflict", "v")));

    assertThat(result).isEqualTo(TypeType.create(firstLibType));
  }

  @Test
  public void toRuntimeBuilder_libraryTypeProviderNotLeaked_userTypeProviderPreserved() {
    OpaqueType libType = OpaqueType.create("custom.LibType", SimpleType.DYN);
    OpaqueType userType = OpaqueType.create("custom.UserType", SimpleType.DYN);
    CelTypeProvider libProvider = singleTypeProvider(libType);
    CelTypeProvider userProvider = singleTypeProvider(userType);
    CelRuntimeLibrary runtimeLib = builder -> builder.setTypeProvider(libProvider);
    CelRuntime runtimeWithLibraryOnly =
        CelRuntimeFactory.legacyCelRuntimeBuilder().addLibraries(runtimeLib).build();
    CelRuntime runtimeWithLibraryAndUser =
        CelRuntimeFactory.legacyCelRuntimeBuilder()
            .addLibraries(runtimeLib)
            .setTypeProvider(userProvider)
            .build();

    CelRuntimeLegacyImpl.Builder rebuiltLibraryOnly =
        (CelRuntimeLegacyImpl.Builder) runtimeWithLibraryOnly.toRuntimeBuilder();
    CelRuntimeLegacyImpl.Builder rebuiltWithUser =
        (CelRuntimeLegacyImpl.Builder) runtimeWithLibraryAndUser.toRuntimeBuilder();

    assertThat(rebuiltLibraryOnly.celTypeProvider).isNull();
    assertThat(rebuiltWithUser.celTypeProvider).isSameInstanceAs(userProvider);
  }

  @Test
  public void toRuntimeBuilder_replaceUserTypeProvider_preservesLibraryAndReplacesUserProvider()
      throws Exception {
    OpaqueType libType = OpaqueType.create("custom.LibType", SimpleType.DYN);
    OpaqueType originalUserType = OpaqueType.create("custom.OriginalUserType", SimpleType.DYN);
    OpaqueType replacementUserType =
        OpaqueType.create("custom.ReplacementUserType", SimpleType.DYN);
    CelCompiler compiler =
        CelCompilerFactory.standardCelCompilerBuilder().addVar("x", SimpleType.DYN).build();
    CelRuntime originalRuntime =
        CelRuntimeFactory.legacyCelRuntimeBuilder()
            .addLibraries(builder -> builder.setTypeProvider(singleTypeProvider(libType)))
            .setTypeProvider(singleTypeProvider(originalUserType))
            .build();
    CelRuntime rebuiltRuntime =
        originalRuntime
            .toRuntimeBuilder()
            .setTypeProvider(singleTypeProvider(replacementUserType))
            .build();
    CelAbstractSyntaxTree ast = compiler.compile("type(x)").getAst();

    Object libResult =
        rebuiltRuntime
            .createProgram(ast)
            .eval(ImmutableMap.of("x", OpaqueValue.create("custom.LibType", "vl")));
    Object replacementResult =
        rebuiltRuntime
            .createProgram(ast)
            .eval(ImmutableMap.of("x", OpaqueValue.create("custom.ReplacementUserType", "vr")));
    Object originalResult =
        rebuiltRuntime
            .createProgram(ast)
            .eval(ImmutableMap.of("x", OpaqueValue.create("custom.OriginalUserType", "vo")));

    assertThat(libResult).isEqualTo(TypeType.create(libType));
    assertThat(replacementResult).isEqualTo(TypeType.create(replacementUserType));
    assertThat(originalResult)
        .isEqualTo(TypeType.create(OpaqueType.create("custom.OriginalUserType")));
  }

  private static CelTypeProvider singleTypeProvider(CelType celType) {
    return new CelTypeProvider() {
      @Override
      public ImmutableList<CelType> types() {
        return ImmutableList.of(celType);
      }

      @Override
      public Optional<CelType> findType(String typeName) {
        return celType.name().equals(typeName) ? Optional.of(celType) : Optional.empty();
      }
    };
  }
}
