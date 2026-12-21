// Copyright 2023 Google LLC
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
import static java.util.Collections.nCopies;
import static org.junit.Assert.assertThrows;

import dev.cel.expr.Type;
import dev.cel.expr.Type.PrimitiveType;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.protobuf.Duration;
import com.google.protobuf.Timestamp;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import dev.cel.checker.Types.TypeComplexityLimitExceededException;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.CelContainer;
import dev.cel.common.CelFunctionDecl;
import dev.cel.common.CelIssue;
import dev.cel.common.CelOptions;
import dev.cel.common.CelOverloadDecl;
import dev.cel.common.CelSource;
import dev.cel.common.CelValidationException;
import dev.cel.common.Operator;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.ast.CelExprFactory;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelProtoTypes;
import dev.cel.common.types.CelType;
import dev.cel.common.types.EnumType;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.NullableType;
import dev.cel.common.types.OpaqueType;
import dev.cel.common.types.OptionalType;
import dev.cel.common.types.SimpleType;
import dev.cel.common.types.StructType;
import dev.cel.common.types.StructTypeReference;
import dev.cel.common.types.TypeParamType;
import dev.cel.common.types.TypeType;
import dev.cel.compiler.CelCompiler;
import dev.cel.compiler.CelCompilerFactory;
import dev.cel.expr.conformance.proto3.TestAllTypes;
import dev.cel.extensions.CelOptionalLibrary;
import dev.cel.parser.CelStandardMacro;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.FutureTask;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(TestParameterInjector.class)
public class TypesTest {

  private static final CelType CUSTOM_INT =
      new CustomCelType(CelKind.INT, "customInt", SimpleType.INT);
  private static final CelType CUSTOM_TYPE =
      new CustomCelType(CelKind.TYPE, "customType", TypeType.create(SimpleType.INT));
  private static final CelType NULLABLE_INT = NullableType.create(SimpleType.INT);
  private static final CelOverloadDecl OVERLOAD_GENERIC_LIST =
      CelOverloadDecl.newGlobalOverload(
          "f_list_int",
          ListType.create(TypeParamType.create("A")),
          ListType.create(TypeParamType.create("A")),
          SimpleType.INT);
  private static final CelOverloadDecl OVERLOAD_STRING_LIST =
      CelOverloadDecl.newGlobalOverload(
          "f_list_string",
          ListType.create(SimpleType.STRING),
          ListType.create(SimpleType.STRING),
          SimpleType.STRING);
  private static final CelOverloadDecl OVERLOAD_INT_TO_ANY =
      CelOverloadDecl.newGlobalOverload("f_int_to_any", SimpleType.ANY, SimpleType.INT);
  private static final CelOverloadDecl OVERLOAD_STRING_TO_INT =
      CelOverloadDecl.newGlobalOverload("f_string_to_int", SimpleType.INT, SimpleType.STRING);
  private static final CelOverloadDecl OVERLOAD_STRING_TO_ANY =
      CelOverloadDecl.newGlobalOverload("f_string_to_any", SimpleType.ANY, SimpleType.STRING);
  private static final CelCompiler CEL_COMPILER = newCelCompiler();

  @Test
  @SuppressWarnings("deprecation") // Testing deprecated proto Type overload.
  public void isAssignable_usingProtoTypes() {
    Map<Type, Type> subs = new HashMap<>();
    Type typeParamA = CelProtoTypes.createTypeParam("A");
    Type stringType = CelProtoTypes.create(PrimitiveType.STRING);

    Map<Type, Type> result = Types.isAssignable(subs, typeParamA, stringType);

    assertThat(result).containsExactly(typeParamA, stringType);
  }

  @Test
  @SuppressWarnings("deprecation") // Testing deprecated proto Type overload.
  public void isAssignable_usingProtoTypes_incompatible_returnsNull() {
    Map<Type, Type> subs = new HashMap<>();

    Map<Type, Type> result =
        Types.isAssignable(
            subs,
            CelProtoTypes.create(PrimitiveType.STRING),
            CelProtoTypes.create(PrimitiveType.INT64));

    assertThat(result).isNull();
  }

  @Test
  public void isAssignable_usingCustomTypes() {
    Map<CelType, CelType> subs = new HashMap<>();
    CelType intType = SimpleType.INT;

    // A curated example where a CEL's int type can be assigned to a custom type.
    assertThat(Types.isAssignable(subs, intType, CUSTOM_INT)).isEqualTo(subs);
    // But not the other way around.
    assertThat(Types.isAssignable(subs, CUSTOM_INT, intType)).isNull();

    CelType typeOfInt = TypeType.create(SimpleType.INT);
    assertThat(Types.isAssignable(subs, typeOfInt, CUSTOM_TYPE)).isEqualTo(subs);
    assertThat(Types.isAssignable(subs, CUSTOM_TYPE, typeOfInt)).isNull();
  }

  @Test
  public void isAssignable_lists_unbounded() {
    Map<CelType, CelType> subs = new HashMap<>();
    CelType typeParamA = TypeParamType.create("A");

    assertThat(
            Types.isAssignable(
                subs,
                ImmutableList.of(SimpleType.INT, SimpleType.STRING),
                ImmutableList.of(typeParamA, SimpleType.STRING)))
        .containsExactly(typeParamA, SimpleType.INT);
    assertThat(
            Types.isAssignable(
                subs,
                ImmutableList.of(SimpleType.INT, SimpleType.STRING),
                ImmutableList.of(typeParamA, SimpleType.INT)))
        .isNull();
    assertThat(
            Types.isAssignable(
                subs,
                ImmutableList.of(SimpleType.INT),
                ImmutableList.of(typeParamA, SimpleType.INT)))
        .isNull();
  }

  @Test
  public void inferenceContext_unboundedSpecializeAndFinalize() {
    InferenceContext context = new InferenceContext();
    CelType typeParamA = context.newTypeVar("A");
    CelType typeParamB = context.newTypeVar("B");
    assertThat(context.isAssignable(SimpleType.INT, typeParamA)).isTrue();
    CelType mapType = MapType.create(typeParamA, typeParamB);

    assertThat(context.specialize(mapType)).isEqualTo(MapType.create(SimpleType.INT, typeParamB));
    assertThat(context.specialize(ImmutableList.of(mapType)))
        .containsExactly(MapType.create(SimpleType.INT, typeParamB));
    assertThat(context.finalize(mapType)).isEqualTo(MapType.create(SimpleType.INT, SimpleType.DYN));
  }

  @Test
  public void isAssignable_typeType_concreteTypes_legacyCoassignability() {
    Map<CelType, CelType> subs = new HashMap<>();
    CelType intType = TypeType.create(SimpleType.INT);
    CelType stringType = TypeType.create(SimpleType.STRING);

    Map<CelType, CelType> result1 = Types.isAssignable(subs, intType, stringType);
    Map<CelType, CelType> result2 = Types.isAssignable(subs, stringType, intType);

    // Concrete types are coassignable in CEL (e.g. for equality comparison type(1) == type("a"))
    assertThat(result1).isEmpty();
    assertThat(result2).isEmpty();
  }

  @Test
  public void isAssignable_typeType_mapContainerErasure() {
    Map<CelType, CelType> subs = new HashMap<>();
    CelType mapIntUint = TypeType.create(MapType.create(SimpleType.INT, SimpleType.UINT));
    CelType mapDynDyn = TypeType.create(MapType.create(SimpleType.DYN, SimpleType.DYN));

    Map<CelType, CelType> result = Types.isAssignable(subs, mapIntUint, mapDynDyn);

    // type({1: 2u}) == map
    assertThat(result).isEmpty();
  }

  @Test
  public void isAssignable_typeType_listContainerErasure() {
    Map<CelType, CelType> subs = new HashMap<>();
    CelType listInt = TypeType.create(ListType.create(SimpleType.INT));
    CelType listDyn = TypeType.create(ListType.create(SimpleType.DYN));

    Map<CelType, CelType> result = Types.isAssignable(subs, listInt, listDyn);

    // type([1]) == list
    assertThat(result).isEmpty();
  }

  @Test
  public void isAssignable_typeType_typeParamTarget_bindsConcreteType() {
    Map<CelType, CelType> subs = new HashMap<>();
    TypeParamType typeParamT = TypeParamType.create("T");
    CelType fromType = TypeType.create(SimpleType.INT);
    CelType toType = TypeType.create(typeParamT);

    Map<CelType, CelType> result = Types.isAssignable(subs, fromType, toType);

    assertThat(result).containsExactly(typeParamT, SimpleType.INT);
  }

  @Test
  public void isAssignable_typeType_typeParamSource_bindsConcreteType() {
    Map<CelType, CelType> subs = new HashMap<>();
    TypeParamType typeParamT = TypeParamType.create("T");
    CelType fromType = TypeType.create(typeParamT);
    CelType toType = TypeType.create(SimpleType.INT);

    Map<CelType, CelType> result = Types.isAssignable(subs, fromType, toType);

    assertThat(result).containsExactly(typeParamT, SimpleType.INT);
  }

  @Test
  public void isAssignable_typeType_nestedTypeParam_unifies() {
    Map<CelType, CelType> subs = new HashMap<>();
    TypeParamType typeParamT = TypeParamType.create("T");
    TypeParamType typeParamR = TypeParamType.create("R");
    CelType fromType = TypeType.create(typeParamT);
    CelType toType = TypeType.create(TypeType.create(typeParamR));

    // type(T) == type(type(R))
    Map<CelType, CelType> result = Types.isAssignable(subs, fromType, toType);

    assertThat(result).containsExactly(typeParamT, TypeType.create(typeParamR));
  }

  @Test
  public void isAssignable_typeType_deeplyNestedTypeParam_bindsConcreteType() {
    Map<CelType, CelType> subs = new HashMap<>();
    TypeParamType typeParamT = TypeParamType.create("T");
    CelType fromType = TypeType.create(TypeType.create(SimpleType.INT));
    CelType toType = TypeType.create(TypeType.create(typeParamT));

    Map<CelType, CelType> result = Types.isAssignable(subs, fromType, toType);

    assertThat(result).containsExactly(typeParamT, SimpleType.INT);
  }

  @Test
  public void isAssignable_typeType_compositeListTypeParam_bindsConcreteType() {
    Map<CelType, CelType> subs = new HashMap<>();
    TypeParamType typeParamT = TypeParamType.create("T");
    CelType fromType = TypeType.create(ListType.create(SimpleType.INT));
    CelType toType = TypeType.create(ListType.create(typeParamT));

    Map<CelType, CelType> result = Types.isAssignable(subs, fromType, toType);

    assertThat(result).containsExactly(typeParamT, SimpleType.INT);
  }

  @Test
  public void isAssignable_typeType_compositeMapTypeParam_bindsConcreteTypes() {
    Map<CelType, CelType> subs = new HashMap<>();
    TypeParamType typeParamK = TypeParamType.create("K");
    TypeParamType typeParamV = TypeParamType.create("V");
    CelType fromType = TypeType.create(MapType.create(SimpleType.STRING, SimpleType.INT));
    CelType toType = TypeType.create(MapType.create(typeParamK, typeParamV));

    Map<CelType, CelType> result = Types.isAssignable(subs, fromType, toType);

    assertThat(result).containsExactly(typeParamK, SimpleType.STRING, typeParamV, SimpleType.INT);
  }

  @Test
  public void isAssignable_typeType_nullableTypeParam_unifies() {
    Map<CelType, CelType> subs = new HashMap<>();
    TypeParamType typeParamT = TypeParamType.create("T");
    CelType fromType = TypeType.create(NullableType.create(SimpleType.INT));
    CelType toType = TypeType.create(NullableType.create(typeParamT));

    Map<CelType, CelType> result = Types.isAssignable(subs, fromType, toType);

    assertThat(result)
        .containsExactly(NullableType.create(typeParamT), NullableType.create(SimpleType.INT));
  }

  @Test
  public void isAssignable_typeType_optionalTypeParam_unifies() {
    Map<CelType, CelType> subs = new HashMap<>();
    TypeParamType typeParamT = TypeParamType.create("T");
    CelType fromType = TypeType.create(OptionalType.create(SimpleType.INT));
    CelType toType = TypeType.create(OptionalType.create(typeParamT));

    Map<CelType, CelType> result = Types.isAssignable(subs, fromType, toType);

    assertThat(result).containsExactly(typeParamT, SimpleType.INT);
  }

  @Test
  public void isAssignable_typeType_incompatibleTypeParams_returnsNull() {
    Map<CelType, CelType> subs = new HashMap<>();
    TypeParamType typeParamT = TypeParamType.create("T");
    CelType fromType = TypeType.create(ListType.create(typeParamT));
    CelType toType = TypeType.create(SimpleType.INT);

    Map<CelType, CelType> result = Types.isAssignable(subs, fromType, toType);

    assertThat(result).isNull();
  }

  @Test
  public void isAssignable_typeType_conflictingBoundTypeParam_returnsNull() {
    Map<CelType, CelType> subs = new HashMap<>();
    TypeParamType typeParamT = TypeParamType.create("T");
    subs.put(typeParamT, SimpleType.STRING);
    CelType fromType = TypeType.create(typeParamT);
    CelType toType = TypeType.create(SimpleType.INT);

    Map<CelType, CelType> result = Types.isAssignable(subs, fromType, toType);

    assertThat(result).isNull();
  }

  @Test
  public void isAssignable_typeType_occursCheck_failsOnSelfReference() {
    Map<CelType, CelType> subs = new HashMap<>();
    TypeParamType typeParamT = TypeParamType.create("T");
    CelType fromType = TypeType.create(typeParamT);
    CelType toType = TypeType.create(TypeType.create(typeParamT));

    // Occurs check: T = type(T) is cyclic and must fail
    Map<CelType, CelType> result = Types.isAssignable(subs, fromType, toType);

    assertThat(result).isNull();
  }

  @Test
  public void isAssignable_typeType_occursCheck_failsOnTransitiveCycle() {
    Map<CelType, CelType> subs = new HashMap<>();
    TypeParamType typeParamT = TypeParamType.create("T");
    TypeParamType typeParamR = TypeParamType.create("R");
    subs.put(typeParamT, TypeType.create(typeParamR));
    // Trying to assign type(R) to type(T) would produce R = type(R) transitively through T
    CelType fromType = TypeType.create(typeParamR);
    CelType toType = TypeType.create(TypeType.create(typeParamT));

    Map<CelType, CelType> result = Types.isAssignable(subs, fromType, toType);

    assertThat(result).isNull();
  }

  @Test
  public void isAssignable_typeType_occursCheck_mapTypeParam_to_typeParam() {
    Map<CelType, CelType> subs = new HashMap<>();
    TypeParamType typeParamT = TypeParamType.create("T");
    CelType fromType = TypeType.create(MapType.create(SimpleType.STRING, typeParamT));
    CelType toType = TypeType.create(typeParamT);

    Map<CelType, CelType> result = Types.isAssignable(subs, fromType, toType);

    assertThat(result).isNull();
  }

  @Test
  public void isAssignable_typeType_occursCheck_typeParam_to_mapTypeParam() {
    Map<CelType, CelType> subs = new HashMap<>();
    TypeParamType typeParamT = TypeParamType.create("T");
    CelType fromType = TypeType.create(typeParamT);
    CelType toType = TypeType.create(MapType.create(SimpleType.STRING, typeParamT));

    Map<CelType, CelType> result = Types.isAssignable(subs, fromType, toType);

    assertThat(result).isNull();
  }

  @Test
  public void isAssignable_typeType_occursCheck_mapTypeParamInKey_to_typeParam() {
    Map<CelType, CelType> subs = new HashMap<>();
    TypeParamType typeParamT = TypeParamType.create("T");
    CelType fromType = TypeType.create(MapType.create(typeParamT, SimpleType.STRING));
    CelType toType = TypeType.create(typeParamT);

    Map<CelType, CelType> result = Types.isAssignable(subs, fromType, toType);

    assertThat(result).isNull();
  }

  @Test
  public void isAssignable_typeType_occursCheck_listTypeParam_to_typeParam() {
    Map<CelType, CelType> subs = new HashMap<>();
    TypeParamType typeParamT = TypeParamType.create("T");
    CelType fromType = TypeType.create(ListType.create(typeParamT));
    CelType toType = TypeType.create(typeParamT);

    Map<CelType, CelType> result = Types.isAssignable(subs, fromType, toType);

    assertThat(result).isNull();
  }

  @Test
  public void isAssignable_typeType_occursCheck_optionalTypeParam_to_typeParam() {
    Map<CelType, CelType> subs = new HashMap<>();
    TypeParamType typeParamT = TypeParamType.create("T");
    CelType fromType = TypeType.create(OptionalType.create(typeParamT));
    CelType toType = TypeType.create(typeParamT);

    Map<CelType, CelType> result = Types.isAssignable(subs, fromType, toType);

    assertThat(result).isNull();
  }

  @Test
  public void compiler_typeParamInTypeType_resolvesReturnTypeInt() throws Exception {
    TypeParamType typeParamT = TypeParamType.create("T");
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addFunctionDeclarations(
                CelFunctionDecl.newFunctionDeclaration(
                    "cast",
                    CelOverloadDecl.newGlobalOverload(
                        "cast_t", typeParamT, SimpleType.DYN, TypeType.create(typeParamT))))
            .build();

    CelAbstractSyntaxTree ast = celCompiler.compile("cast('hello', int)").getAst();

    assertThat(ast.getResultType()).isEqualTo(SimpleType.INT);
  }

  @Test
  public void compiler_typeParamInTypeType_resolvesReturnTypeString() throws Exception {
    TypeParamType typeParamT = TypeParamType.create("T");
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addFunctionDeclarations(
                CelFunctionDecl.newFunctionDeclaration(
                    "cast",
                    CelOverloadDecl.newGlobalOverload(
                        "cast_t", typeParamT, SimpleType.DYN, TypeType.create(typeParamT))))
            .build();

    CelAbstractSyntaxTree ast = celCompiler.compile("cast(123, string)").getAst();

    assertThat(ast.getResultType()).isEqualTo(SimpleType.STRING);
  }

  private enum WellKnownTypeIdentTestCase {
    DURATION_QUALIFIED("google.protobuf.Duration", TypeType.create(SimpleType.DURATION)),
    DURATION_LEADING_DOT(".google.protobuf.Duration", TypeType.create(SimpleType.DURATION)),
    DURATION_UNQUALIFIED("Duration", TypeType.create(SimpleType.DURATION)),
    TIMESTAMP_QUALIFIED("google.protobuf.Timestamp", TypeType.create(SimpleType.TIMESTAMP)),
    TIMESTAMP_LEADING_DOT(".google.protobuf.Timestamp", TypeType.create(SimpleType.TIMESTAMP)),
    TIMESTAMP_UNQUALIFIED("Timestamp", TypeType.create(SimpleType.TIMESTAMP));

    private final String expression;
    private final CelType expectedType;

    WellKnownTypeIdentTestCase(String expression, CelType expectedType) {
      this.expression = expression;
      this.expectedType = expectedType;
    }
  }

  @Test
  public void compiler_wellKnownProtoTypeIdent_resolvesToSimpleType(
      @TestParameter WellKnownTypeIdentTestCase testCase) throws Exception {
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addMessageTypes(Duration.getDescriptor(), Timestamp.getDescriptor())
            .setContainer(CelContainer.ofName("google.protobuf"))
            .build();

    CelAbstractSyntaxTree ast = celCompiler.compile(testCase.expression).getAst();

    assertThat(ast.getResultType()).isEqualTo(testCase.expectedType);
  }

  private enum WellKnownTypeParamTestCase {
    DURATION_QUALIFIED_CAST("cast('1h', google.protobuf.Duration)", SimpleType.DURATION),
    DURATION_QUALIFIED_EQUALITY(
        "cast('1h', google.protobuf.Duration) == duration('1h')", SimpleType.BOOL),
    DURATION_UNQUALIFIED_COMPARISON("cast('1h', Duration) > duration('0s')", SimpleType.BOOL),
    TIMESTAMP_QUALIFIED_CAST("cast(0, google.protobuf.Timestamp)", SimpleType.TIMESTAMP),
    TIMESTAMP_QUALIFIED_EQUALITY(
        "cast(0, google.protobuf.Timestamp) == timestamp(0)", SimpleType.BOOL),
    TIMESTAMP_UNQUALIFIED_COMPARISON("cast(0, Timestamp) > timestamp(0)", SimpleType.BOOL);

    private final String expression;
    private final CelType expectedType;

    WellKnownTypeParamTestCase(String expression, CelType expectedType) {
      this.expression = expression;
      this.expectedType = expectedType;
    }
  }

  @Test
  public void compiler_typeParamInTypeType_withWellKnownProto_resolvesWellKnownOverloads(
      @TestParameter WellKnownTypeParamTestCase testCase) throws Exception {
    TypeParamType typeParamT = TypeParamType.create("T");
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addMessageTypes(Duration.getDescriptor(), Timestamp.getDescriptor())
            .setContainer(CelContainer.ofName("google.protobuf"))
            .addFunctionDeclarations(
                CelFunctionDecl.newFunctionDeclaration(
                    "cast",
                    CelOverloadDecl.newGlobalOverload(
                        "cast_t", typeParamT, SimpleType.DYN, TypeType.create(typeParamT))))
            .build();

    CelAbstractSyntaxTree ast = celCompiler.compile(testCase.expression).getAst();

    assertThat(ast.getResultType()).isEqualTo(testCase.expectedType);
  }

  @Test
  public void compiler_durationIdent_withoutMessageTypes_resolvesToSimpleType() throws Exception {
    CelCompiler celCompiler = CelCompilerFactory.standardCelCompilerBuilder().build();

    CelAbstractSyntaxTree ast = celCompiler.compile("google.protobuf.Duration").getAst();

    assertThat(ast.getResultType()).isEqualTo(TypeType.create(SimpleType.DURATION));
  }

  @Test
  public void compiler_timestampIdent_withoutMessageTypes_resolvesToSimpleType() throws Exception {
    CelCompiler celCompiler = CelCompilerFactory.standardCelCompilerBuilder().build();

    CelAbstractSyntaxTree ast = celCompiler.compile("google.protobuf.Timestamp").getAst();

    assertThat(ast.getResultType()).isEqualTo(TypeType.create(SimpleType.TIMESTAMP));
  }

  @Test
  public void compiler_durationStructCreation_withDescriptor_success() throws Exception {
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addMessageTypes(Duration.getDescriptor())
            .build();

    CelAbstractSyntaxTree ast =
        celCompiler.compile("google.protobuf.Duration{seconds: 10, nanos: 20}").getAst();

    assertThat(ast.getResultType()).isEqualTo(SimpleType.DURATION);
  }

  @Test
  public void compiler_timestampStructCreation_withDescriptor_success() throws Exception {
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addMessageTypes(Timestamp.getDescriptor())
            .build();

    CelAbstractSyntaxTree ast =
        celCompiler.compile("google.protobuf.Timestamp{seconds: 100, nanos: 200}").getAst();

    assertThat(ast.getResultType()).isEqualTo(SimpleType.TIMESTAMP);
  }

  @Test
  public void compiler_durationStructCreation_emptyFields_success() throws Exception {
    CelCompiler celCompiler = CelCompilerFactory.standardCelCompilerBuilder().build();

    CelAbstractSyntaxTree ast = celCompiler.compile("google.protobuf.Duration{}").getAst();

    assertThat(ast.getResultType()).isEqualTo(SimpleType.DURATION);
  }

  @Test
  public void compiler_timestampStructCreation_emptyFields_success() throws Exception {
    CelCompiler celCompiler = CelCompilerFactory.standardCelCompilerBuilder().build();

    CelAbstractSyntaxTree ast = celCompiler.compile("google.protobuf.Timestamp{}").getAst();

    assertThat(ast.getResultType()).isEqualTo(SimpleType.TIMESTAMP);
  }

  @Test
  public void compiler_durationStructCreation_withoutDescriptor_throws() {
    CelCompiler celCompiler = CelCompilerFactory.standardCelCompilerBuilder().build();

    CelValidationException e =
        assertThrows(
            CelValidationException.class,
            () -> celCompiler.compile("google.protobuf.Duration{seconds: 10}").getAst());

    assertThat(e)
        .hasMessageThat()
        .contains(
            "Message type resolution failure while referencing field 'seconds'."
                + " Ensure that the descriptor for type 'google.protobuf.Duration' was added to the"
                + " environment");
  }

  @Test
  public void compiler_timestampStructCreation_withoutDescriptor_throws() {
    CelCompiler celCompiler = CelCompilerFactory.standardCelCompilerBuilder().build();

    CelValidationException e =
        assertThrows(
            CelValidationException.class,
            () -> celCompiler.compile("google.protobuf.Timestamp{seconds: 10}").getAst());

    assertThat(e)
        .hasMessageThat()
        .contains(
            "Message type resolution failure while referencing field 'seconds'. Ensure that the"
                + " descriptor for type 'google.protobuf.Timestamp' was added to the environment");
  }

  @Test
  public void compiler_durationStructCreation_typeMismatch_throws() {
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addMessageTypes(Duration.getDescriptor())
            .build();

    CelValidationException e =
        assertThrows(
            CelValidationException.class,
            () -> celCompiler.compile("google.protobuf.Duration{seconds: 'bad'}").getAst());

    assertThat(e)
        .hasMessageThat()
        .contains("expected type of field 'seconds' is 'int' but provided type is 'string'");
  }

  @Test
  public void compiler_timestampStructCreation_typeMismatch_throws() {
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addMessageTypes(Timestamp.getDescriptor())
            .build();

    CelValidationException e =
        assertThrows(
            CelValidationException.class,
            () -> celCompiler.compile("google.protobuf.Timestamp{seconds: 'bad'}").getAst());

    assertThat(e)
        .hasMessageThat()
        .contains("expected type of field 'seconds' is 'int' but provided type is 'string'");
  }

  @Test
  public void compiler_structCreation_primitiveType_throws() {
    CelCompiler celCompiler = CelCompilerFactory.standardCelCompilerBuilder().build();

    CelValidationException e =
        assertThrows(CelValidationException.class, () -> celCompiler.compile("int{}").getAst());

    assertThat(e).hasMessageThat().contains("'int' is not a message type");
  }

  @Test
  public void compiler_typeParamInCompositeTypeType_resolvesReturnType() throws Exception {
    CelAbstractSyntaxTree ast = CEL_COMPILER.compile("first_elem_type('data', type([1]))").getAst();

    assertThat(ast.getResultType()).isEqualTo(SimpleType.INT);
  }

  @Test
  public void compiler_typeComparison_mapType_succeeds() throws Exception {
    CelCompiler celCompiler = CelCompilerFactory.standardCelCompilerBuilder().build();

    CelAbstractSyntaxTree ast = celCompiler.compile("type({}) == map").getAst();

    assertThat(ast.getResultType()).isEqualTo(SimpleType.BOOL);
  }

  @Test
  public void compiler_typeComparison_compositeTypes_succeeds() throws Exception {
    CelCompiler celCompiler = CelCompilerFactory.standardCelCompilerBuilder().build();

    CelAbstractSyntaxTree ast =
        celCompiler.compile("list == type([1]) && map == type({1:2u})").getAst();

    assertThat(ast.getResultType()).isEqualTo(SimpleType.BOOL);
  }

  @Test
  public void compiler_typeComparison_differentTypesEqual_succeeds() throws Exception {
    CelCompiler celCompiler = CelCompilerFactory.standardCelCompilerBuilder().build();

    CelAbstractSyntaxTree ast = celCompiler.compile("type(1) == type('a')").getAst();

    assertThat(ast.getResultType()).isEqualTo(SimpleType.BOOL);
  }

  @Test
  public void compiler_typeComparison_differentTypesNotEqual_succeeds() throws Exception {
    CelCompiler celCompiler = CelCompilerFactory.standardCelCompilerBuilder().build();

    CelAbstractSyntaxTree ast = celCompiler.compile("type(1) != uint").getAst();

    assertThat(ast.getResultType()).isEqualTo(SimpleType.BOOL);
  }

  @Test
  public void compiler_typeComparison_type1NotEqualsType1u_succeeds() throws Exception {
    CelCompiler celCompiler = CelCompilerFactory.standardCelCompilerBuilder().build();

    CelAbstractSyntaxTree ast = celCompiler.compile("type(1) != type(1u)").getAst();

    assertThat(ast.getResultType()).isEqualTo(SimpleType.BOOL);
  }

  @Test
  public void compiler_typeParamEquality_unifiesTypeParams() throws Exception {
    TypeParamType typeParamT = TypeParamType.create("T");
    TypeParamType typeParamR = TypeParamType.create("R");
    CelCompiler celCompiler =
        CelCompilerFactory.standardCelCompilerBuilder()
            .addVar("x", TypeType.create(typeParamT))
            .addVar("y", TypeType.create(TypeType.create(typeParamR)))
            .build();

    // type(T) == type(type(R))
    CelAbstractSyntaxTree ast = celCompiler.compile("x == y").getAst();

    assertThat(ast.getResultType()).isEqualTo(SimpleType.BOOL);
  }

  private enum SoundnessTestCase {
    REPL_DYN_OPTIONAL_OR_VALUE("dyn(optional.of('foo')).orValue(1)", SimpleType.DYN),
    DYN_VAR_OR_VALUE("dyn_var.orValue(1)", SimpleType.DYN),
    DYN_VAR_OR_OPTIONAL("dyn_var.or(optional.of(1))", OptionalType.create(SimpleType.DYN)),
    OPTIONAL_OR_DYN_VAR("optional.of(1).or(dyn_var)", OptionalType.create(SimpleType.DYN)),
    OPTIONAL_NONE_OR_DYN_VAR("optional.none().or(dyn_var)", OptionalType.create(SimpleType.DYN)),
    DYN_VAR_VALUE("dyn_var.value()", SimpleType.DYN),
    LIST_CONCAT_DYN_RHS("['a'] + dyn_var", ListType.create(SimpleType.DYN)),
    LIST_CONCAT_DYN_LHS("dyn_var + ['a']", ListType.create(SimpleType.DYN)),
    TERNARY_INT_NULLABLE_INT("b ? 1 : nullable_int", NULLABLE_INT),
    TERNARY_NULLABLE_INT_INT("b ? nullable_int : 1", NULLABLE_INT),
    LIST_INT_NULLABLE_INT("[1, nullable_int]", ListType.create(NULLABLE_INT)),
    LIST_NULLABLE_INT_INT("[nullable_int, 1]", ListType.create(NULLABLE_INT)),
    TERNARY_NULL_NULLABLE_INT("b ? null : nullable_int", NULLABLE_INT),
    TERNARY_NULLABLE_INT_NULL("b ? nullable_int : null", NULLABLE_INT),
    LIST_NULL_NULLABLE_INT("[null, nullable_int]", ListType.create(NULLABLE_INT)),
    LIST_NULLABLE_INT_NULL("[nullable_int, null]", ListType.create(NULLABLE_INT)),
    TERNARY_DYN_NULLABLE_INT("b ? dyn_var : nullable_int", SimpleType.DYN),
    LIST_INT_NULLABLE_DYN("[1, nullable_int, dyn(1)]", ListType.create(SimpleType.DYN)),
    LIST_INT_NULL_WRAPPER("[1, null, msg.single_int64_wrapper]", ListType.create(SimpleType.DYN)),
    LIST_WRAPPER_INT_NULL("[msg.single_int64_wrapper, 1, null]", ListType.create(NULLABLE_INT)),
    LIST_INT_WRAPPER_NULL("[1, msg.single_int64_wrapper, null]", ListType.create(NULLABLE_INT)),
    NESTED_LIST_INT_NULL_WRAPPER(
        "[[1], [null], [msg.single_int64_wrapper]]", ListType.create(SimpleType.DYN)),
    NESTED_LIST_WRAPPER_INT_NULL(
        "[[msg.single_int64_wrapper], [1], [null]]",
        ListType.create(ListType.create(NULLABLE_INT))),
    NESTED_LIST_INT_WRAPPER_NULL(
        "[[1], [msg.single_int64_wrapper], [null]]",
        ListType.create(ListType.create(NULLABLE_INT))),
    LIST_THREE_ASYMMETRIC_MAPS(
        "[dyn_int_map, string_dyn_map, {'a': 1}]",
        ListType.create(MapType.create(SimpleType.DYN, SimpleType.DYN))),
    NARY_TYPE_PARAM_WRAPPER("pick_first(1, msg.single_int64_wrapper, null)", NULLABLE_INT),
    NARY_TYPE_PARAM_DYN("pick_first(msg.single_int64_wrapper, 1, dyn_var)", SimpleType.DYN),
    LIST_ANY_HOMOGENEOUS("[msg.single_any, msg.single_any]", ListType.create(SimpleType.ANY)),
    LIST_ANY_INT("[msg.single_any, 1]", ListType.create(SimpleType.DYN)),
    LIST_INT_ANY("[1, msg.single_any]", ListType.create(SimpleType.DYN)),
    LIST_ANY_DYN("[msg.single_any, dyn_var]", ListType.create(SimpleType.DYN)),
    LIST_DYN_ANY("[dyn_var, msg.single_any]", ListType.create(SimpleType.DYN)),
    TERNARY_ANY_ANY("b ? msg.single_any : msg.single_any", SimpleType.ANY),
    TERNARY_ANY_INT("b ? msg.single_any : 1", SimpleType.DYN),
    TERNARY_INT_ANY("b ? 1 : msg.single_any", SimpleType.DYN),
    ANY_OR_VALUE("msg.single_any.orValue(1)", SimpleType.DYN),
    TERNARY_MSG_NULL("b ? msg : null", SimpleType.DYN),
    TERNARY_NULL_MSG("b ? null : msg", SimpleType.DYN),
    LIST_MSG_NULL("[msg, null]", ListType.create(SimpleType.DYN)),
    LIST_OPTIONAL_NULL("[optional.of(1), null]", ListType.create(SimpleType.DYN)),
    TERNARY_ASYMMETRIC_MAPS_1(
        "b ? dyn_int_map : string_dyn_map", MapType.create(SimpleType.DYN, SimpleType.DYN)),
    TERNARY_ASYMMETRIC_MAPS_2(
        "b ? string_dyn_map : dyn_int_map", MapType.create(SimpleType.DYN, SimpleType.DYN)),
    TERNARY_TYPE_DECAY("b ? int : string", TypeType.create(SimpleType.DYN)),
    LIST_TYPE_DECAY("[int, string]", ListType.create(TypeType.create(SimpleType.DYN))),
    CHAINED_OR_VALUE_MAP_INDEX("dyn(optional.of([2])).orValue({0: 1})[0]", SimpleType.DYN),
    CHAINED_OR_VALUE_OPTIONAL_INDEX(
        "dyn(optional.of([2])).orValue(optional.of([1]))[0]", SimpleType.DYN),
    CHAINED_OR_VALUE_OPTINDEX(
        "dyn(optional.of(optional.of([2]))).orValue([1])[?0]", OptionalType.create(SimpleType.DYN)),
    CONCRETE_SIZE_GLOBAL("size(dyn_var)", SimpleType.INT),
    CONCRETE_SIZE_MEMBER("dyn_var.size()", SimpleType.INT),
    CONCRETE_EQUALS("dyn_var == 1", SimpleType.BOOL),
    CONCRETE_HAS("has(dyn_var.f)", SimpleType.BOOL),
    CONCRETE_HAS_VALUE("dyn_var.hasValue()", SimpleType.BOOL),
    CONCRETE_ADD_INT("dyn_var + 1", SimpleType.INT),
    LIST_OPTIONAL_NONE_AND_OF(
        "[optional.none(), optional.of(1)]", ListType.create(OptionalType.create(SimpleType.INT))),
    LIST_OPTIONAL_OF_AND_NONE(
        "[optional.of(1), optional.none()]", ListType.create(OptionalType.create(SimpleType.INT))),
    TYPE_PARAM_IN_TYPE_TYPE_DYN_ARG("first_elem_type('data', dyn(int))", SimpleType.DYN),
    TYPE_PARAM_IN_TYPE_TYPE_TYPE_DYN_ARG("first_elem_type('data', type(dyn(1)))", SimpleType.DYN),
    DYN_PARAM_UPCAST_PRESERVES_INNER_TYPE(
        "[[], [1]].map(xs, first_elem_type(xs, type(xs)))", ListType.create(SimpleType.INT)),
    TYPE_FREE_PARAM_LIST_CONCAT_REVERSE(
        "[[type([])]] + ([] + [[type(1)]])",
        ListType.create(ListType.create(TypeType.create(SimpleType.DYN)))),
    TYPE_FREE_PARAM_EQ_INT("type([]) == int", SimpleType.BOOL),
    TYPE_FREE_PARAM_EQ_INT_REVERSE("int == type([])", SimpleType.BOOL),
    TYPE_FREE_PARAM_TERNARY("b ? type([]) : type(1)", TypeType.create(SimpleType.DYN)),
    TYPE_FREE_PARAM_TERNARY_REVERSE("b ? type(1) : type([])", TypeType.create(SimpleType.DYN)),
    TYPE_FREE_PARAM_TERNARY_LIST(
        "b ? [type([])] : [type(1u)]", ListType.create(TypeType.create(SimpleType.DYN))),
    TYPE_FREE_PARAM_TERNARY_LIST_REVERSE(
        "b ? [type(1u)] : [type([])]", ListType.create(TypeType.create(SimpleType.DYN))),
    TYPE_FREE_PARAM_MAP_LIST(
        "[{1: type([])}, {1: type(1u)}]",
        ListType.create(MapType.create(SimpleType.INT, TypeType.create(SimpleType.DYN)))),
    TYPE_FREE_PARAM_MAP_LIST_REVERSE(
        "[{1: type(1u)}, {1: type([])}]",
        ListType.create(MapType.create(SimpleType.INT, TypeType.create(SimpleType.DYN)))),
    TYPE_LIST_CONCRETE_DECAY(
        "[type([1]), type(['a'])]", ListType.create(TypeType.create(SimpleType.DYN))),
    TYPE_MAP_CONCRETE_DECAY(
        "[type({1: 'a'}), type({1: 2})]", ListType.create(TypeType.create(SimpleType.DYN))),
    TYPE_OPTIONAL_NESTED_DECAY(
        "[optional.of(type([])), optional.of(int)]",
        ListType.create(OptionalType.create(TypeType.create(SimpleType.DYN)))),
    TYPE_MAP_KEY_DECAY(
        "{type([]): 1, int: 2}", MapType.create(TypeType.create(SimpleType.DYN), SimpleType.INT)),
    TYPE_DEEP_NESTED_DECAY(
        "[[[type([])]], [[int]]]",
        ListType.create(ListType.create(ListType.create(TypeType.create(SimpleType.DYN))))),
    TYPE_TERNARY_MAP_DECAY(
        "b ? {1: type([])} : {1: int}",
        MapType.create(SimpleType.INT, TypeType.create(SimpleType.DYN))),
    TYPE_FREE_PARAM_OCCURS_CHECK(
        "[].map(x, type(x) == type([x]))", ListType.create(SimpleType.BOOL)),
    TYPE_FREE_PARAM_OCCURS_CHECK_REVERSE(
        "[].map(x, type([x]) == type(x))", ListType.create(SimpleType.BOOL)),
    TYPE_FREE_PARAM_ROLLBACK_ON_DECAY(
        "[].map(x, (type({x: 1}) == type({1: 'a'}) && x == 'ok') ? x : x)",
        ListType.create(SimpleType.STRING)),
    JOIN_ROLLBACK_ON_MAP_FAILURE(
        "[].map(x, ([{x: 1}, {1: 'a'}].size() > 0 && x == 'ok') ? x : x)",
        ListType.create(SimpleType.STRING)),
    TYPE_FREE_PARAM_PICK_FIRST_THREE_ARGS(
        "pick_first([type([])], [type([1])], [type(['a'])])",
        ListType.create(TypeType.create(SimpleType.DYN))),
    TYPE_DYN_EQ_AFTER_INFER(
        "[type([])].map(t, (t == type([1]) && t == type(dyn(1))) ? t : t)",
        ListType.create(TypeType.create(ListType.create(SimpleType.INT)))),
    TYPE_DYN_EQ_BEFORE_INFER(
        "[type([])].map(t, (t == type(dyn(1)) && t == type([1])) ? t : t)",
        ListType.create(TypeType.create(ListType.create(SimpleType.INT)))),
    TYPE_DYN_EQ_BEFORE_INFER_REVERSE(
        "[type([])].map(t, (type(dyn(1)) == t && t == type([1])) ? t : t)",
        ListType.create(TypeType.create(ListType.create(SimpleType.INT)))),
    TYPE_DYN_FREE_PARAM_EQ(
        "[].map(x, (type(x) == type(dyn(1)) && x == 1) ? x : x)", ListType.create(SimpleType.INT)),
    TYPE_DYN_FREE_PARAM_EQ_REVERSE(
        "[].map(x, (type(dyn(1)) == type(x) && x == 1) ? x : x)", ListType.create(SimpleType.INT)),
    TYPE_DYN_LIST_BEFORE_INFER(
        "[type([])].map(t, ([type(dyn(1)), t].size() > 0 && t == type([1])) ? t : t)",
        ListType.create(TypeType.create(ListType.create(SimpleType.INT)))),
    TYPE_DYN_LIST_BEFORE_INFER_REVERSE(
        "[type([])].map(t, ([t, type(dyn(1))].size() > 0 && t == type([1])) ? t : t)",
        ListType.create(TypeType.create(ListType.create(SimpleType.INT)))),
    TYPE_ANY_HOMOGENEOUS(
        "[type(msg.single_any), type(msg.single_any)]",
        ListType.create(TypeType.create(SimpleType.ANY))),
    TYPE_ANY_MIXED_INT(
        "[type(msg.single_any), type(1)]", ListType.create(TypeType.create(SimpleType.DYN))),
    TYPE_ANY_MIXED_INT_REVERSE(
        "[type(1), type(msg.single_any)]", ListType.create(TypeType.create(SimpleType.DYN))),
    TYPE_NESTED_WRAPPER_JOIN(
        "[type(null), type(msg.single_int64_wrapper)]",
        ListType.create(TypeType.create(NULLABLE_INT))),
    TYPE_NESTED_WRAPPER_JOIN_REVERSE(
        "[type(msg.single_int64_wrapper), type(null)]",
        ListType.create(TypeType.create(NULLABLE_INT))),
    LIST_CONCAT_EMPTY_AND_ANY("[] + [msg.single_any]", ListType.create(SimpleType.ANY)),
    LIST_CONCAT_ANY_AND_EMPTY("[msg.single_any] + []", ListType.create(SimpleType.ANY)),
    FREE_PARAM_LIST_DYN_BINDS(
        "[].exists(x, [x, dyn_var].size() > 0 && x == 1 && x == 'a')", SimpleType.BOOL),
    FREE_PARAM_LIST_DYN_BINDS_REVERSE(
        "[].exists(x, [dyn_var, x].size() > 0 && x == 1 && x == 'a')", SimpleType.BOOL),
    FREE_PARAM_NESTED_LIST_DYN_BINDS(
        "[[]].exists(xs, [[dyn_var], xs].size() > 0 && xs == [1] && xs[0] == 'bad')",
        SimpleType.BOOL),
    FREE_PARAM_NESTED_LIST_DYN_BINDS_REVERSE(
        "[[]].exists(xs, [xs, [dyn_var]].size() > 0 && xs == [1] && xs[0] == 'bad')",
        SimpleType.BOOL),
    FREE_PARAM_EQ_LIST_DYN_BINDS(
        "[[]].exists(xs, xs == [dyn_var] && xs == [1] && xs[0] == 'bad')", SimpleType.BOOL),
    FREE_PARAM_EQ_LIST_DYN_BINDS_REVERSE(
        "[[]].exists(xs, [dyn_var] == xs && xs == [1] && xs[0] == 'bad')", SimpleType.BOOL),
    FREE_PARAM_LIST_DYN_RESULT(
        "[].map(x, ([x, dyn_var].size() > 0 && x == 1) ? x : x)", ListType.create(SimpleType.DYN)),
    FREE_PARAM_LIST_DYN_RESULT_REVERSE(
        "[].map(x, ([dyn_var, x].size() > 0 && x == 1) ? x : x)", ListType.create(SimpleType.DYN)),
    FREE_PARAM_LIST_ANY_RESULT(
        "[].map(x, ([x, msg.single_any].size() > 0 && x == 1) ? x : x)",
        ListType.create(SimpleType.ANY)),
    FREE_PARAM_EQ_DYN(
        "[].map(x, (x == dyn_var && x == 1) ? x : x)", ListType.create(SimpleType.DYN)),
    FREE_PARAM_EQ_ANY("[].map(x, (x == msg.single_any) ? x : x)", ListType.create(SimpleType.ANY)),
    FREE_PARAM_NESTED_LIST_DYN_RESULT(
        "[[]].map(xs, (xs == [dyn_var] && xs == [1]) ? xs : xs)",
        ListType.create(ListType.create(SimpleType.DYN))),
    FREE_PARAM_DEEP_LIST_DYN_RESULT(
        "[[[]]].map(xss, (xss == [[dyn_var]] && xss == [[1]]) ? xss : xss)",
        ListType.create(ListType.create(ListType.create(SimpleType.DYN)))),
    BOUND_ARG_UPCAST_TO_DYN_PRESERVES_TYPE(
        "[].map(x, takes_int_and_dyn(x, x) ? x : x)", ListType.create(SimpleType.INT)),
    LIST_JOIN_PROPAGATES_TYPE_PARAM_BINDING(
        "[].map(x, [x, 1].size() > 0 ? x : x)", ListType.create(SimpleType.INT)),
    LIST_FREE_PARAMS_JOIN_FIRST_BOUND(
        "[].map(x, [].map(y, ([x, y].size() > 0 && x == 1) ? y : y))",
        ListType.create(ListType.create(SimpleType.INT))),
    LIST_FREE_PARAMS_JOIN_LAST_BOUND(
        "[].map(x, [].map(y, ([x, y].size() > 0 && y == 1) ? x : x))",
        ListType.create(ListType.create(SimpleType.INT))),
    LIST_USER_JOIN_NAMED_PARAM_BINDS(
        "[join_param, 1].size() > 0 ? join_param : join_param", SimpleType.INT),
    NESTED_LIST_USER_JOIN_NAMED_PARAM(
        "[[join_param]]", ListType.create(ListType.create(SimpleType.DYN))),
    USER_JOIN_NAMED_PARAM_BINDING_NOT_LEAKED(
        "join_param == [1] ? [2, 3] : [4]", ListType.create(SimpleType.INT)),
    LIST_FREE_PARAM_FIRST_ROLLBACK(
        "[].map(x, ([x, 1, 'a'].size() > 0 && x == 'ok') ? x : x)",
        ListType.create(SimpleType.STRING)),
    LIST_FREE_PARAM_LAST_ROLLBACK(
        "[].map(x, ([1, 'a', x].size() > 0 && x == 'ok') ? x : x)",
        ListType.create(SimpleType.STRING)),
    LIST_VISITS_ALL_ELEMENTS_BEFORE_JOIN(
        "[].map(x, [x, 1, x == 'a'])", ListType.create(ListType.create(SimpleType.DYN))),
    LIST_NESTED_MAP_ROLLBACK(
        "[].map(x, ([{x: 1}, {1: 2}, 'bad'].size() > 0 && x == 'ok') ? x : x)",
        ListType.create(SimpleType.STRING)),
    MAP_KEY_ROLLBACK(
        "[].map(x, ({x: 1, 1: 2, 'a': 3}.size() > 0 && x == 'ok') ? x : x)",
        ListType.create(SimpleType.STRING)),
    MAP_VALUE_ROLLBACK(
        "[].map(x, ({1: x, 2: 1, 3: 'a'}.size() > 0 && x == 'ok') ? x : x)",
        ListType.create(SimpleType.STRING)),
    LIST_PREBOUND_FREE_PARAM_WIDENS(
        "[].map(x, [x, (x == 1 ? msg.single_int64_wrapper : msg.single_int64_wrapper)])",
        ListType.create(ListType.create(NULLABLE_INT))),
    LIST_OCCURS_CHECK_ROLLBACK(
        "[].map(x, ([x, [x]].size() > 0 && x == 1) ? x : x)", ListType.create(SimpleType.INT)),
    LIST_OCCURS_CHECK_ROLLBACK_REVERSE(
        "[].map(x, ([[x], x].size() > 0 && x == 1) ? x : x)", ListType.create(SimpleType.INT)),
    LIST_FREE_PARAM_WIDENS_TO_WRAPPER(
        "[].map(x, ([x, 1, msg.single_int64_wrapper].size() > 0 && x == null) ? x : x)",
        ListType.create(NULLABLE_INT)),
    LIST_FREE_PARAM_WIDENS_TO_DYN(
        "[].map(x, ([x, 1, dyn_var].size() > 0 && x == 'a') ? x : x)",
        ListType.create(SimpleType.DYN)),
    LIST_FREE_PARAM_TYPE_DECAY(
        "[].map(x, [x, type(1), type('a')].size() > 0 ? x : x)",
        ListType.create(TypeType.create(SimpleType.DYN))),
    LIST_CONCAT_FREE_PARAM_DYN(
        "[[]].map(xs, ((xs + dyn_var).size() > 0 && xs == [1]) ? xs : xs)",
        ListType.create(ListType.create(SimpleType.DYN))),
    LIST_CONCAT_DYN_FREE_PARAM(
        "[[]].map(xs, ((dyn_var + xs).size() > 0 && xs == [1]) ? xs : xs)",
        ListType.create(ListType.create(SimpleType.DYN))),
    OPTIONAL_OR_FREE_PARAM_DYN(
        "[optional.none()].map(o, (o.or(dyn_var).hasValue() && o == optional.of(1)) ? o : o)",
        ListType.create(OptionalType.create(SimpleType.DYN))),
    OPTIONAL_OR_DYN_FREE_PARAM(
        "[optional.none()].map(o, (dyn_var.or(o).hasValue() && o == optional.of(1)) ? o : o)",
        ListType.create(OptionalType.create(SimpleType.DYN))),
    NARY_FREE_PARAM_WIDENS_TO_WRAPPER(
        "[].map(x, (pick_first(x, 1, msg.single_int64_wrapper) == null && x == null) ? x : x)",
        ListType.create(NULLABLE_INT)),
    NARY_FREE_PARAM_WIDENS_TO_DYN(
        "[].map(x, (pick_first(x, 1, dyn_var) == 1 && x == 'a') ? x : x)",
        ListType.create(SimpleType.DYN)),
    NARY_REPEATED_FREE_PARAM(
        "[].map(x, (pick_first(x, x, 1) == 1) ? x : x)", ListType.create(SimpleType.INT)),
    ALIASED_TYPE_PARAMS_WIDEN_TOGETHER(
        "[].map(x, (pick_abab(x, x, 1, msg.single_int64_wrapper) == null && x == null) ? x : x)",
        ListType.create(NULLABLE_INT)),
    ALIASED_TYPE_PARAMS_WIDEN_TOGETHER_REVERSE(
        "[].map(x, (pick_abba(x, x, 1, msg.single_int64_wrapper) == null && x == null) ? x : x)",
        ListType.create(NULLABLE_INT)),
    INCREASINGLY_NESTED_LISTS(
        "[[], [[]], [[[]]], [[[[]]]]]",
        ListType.create(
            ListType.create(ListType.create(ListType.create(ListType.create(SimpleType.DYN)))))),
    PARAMETERLESS_TYPE_JOIN_LEAVES_FREE_PARAM(
        "[].map(x, ([unspecified_type, type(x)].size() > 0 && x == 1) ? x : x)",
        ListType.create(SimpleType.INT)),
    PARAMETERLESS_TYPE_ASSIGNABLE_TO_TYPE_PARAM(
        "first_elem_type('data', unspecified_type)", SimpleType.DYN),
    PARAMETERLESS_TYPE_NESTED_JOIN(
        "[].map(x, ([type(unspecified_type), type(type(x))].size() > 0 && x == 1) ? x : x)",
        ListType.create(SimpleType.INT)),
    BOUND_FREE_PARAM_NOT_WIDENED_BY_LATER_ARG(
        "[].map(x, (x ? x : dyn_var) == 1 ? x : x)", ListType.create(SimpleType.BOOL)),
    LIST_MIDDLE_FREE_PARAM_WIDENS_TO_WRAPPER(
        "[].map(x, ([1, x, msg.single_int64_wrapper].size() > 0 && x == null) ? x : x)",
        ListType.create(NULLABLE_INT)),
    LIST_MIDDLE_FREE_PARAM_WIDENS_TO_DYN(
        "[].map(x, ([1, x, dyn_var].size() > 0 && x == 'a') ? x : x)",
        ListType.create(SimpleType.DYN)),
    LIST_MIDDLE_FREE_PARAM_TYPE_DECAY(
        "[].map(x, [type(1), x, type('a')].size() > 0 ? x : x)",
        ListType.create(TypeType.create(SimpleType.DYN))),
    NARY_MIDDLE_FREE_PARAM_WIDENS_TO_WRAPPER(
        "[].map(x, (pick_first(1, x, msg.single_int64_wrapper) == null && x == null) ? x : x)",
        ListType.create(NULLABLE_INT)),
    SELF_REFERENCING_ALIAS_WIDENS(
        "[].map(x, [{dyn_var: 1}, x, {x: msg.single_int64_wrapper}])",
        ListType.create(ListType.create(MapType.create(SimpleType.DYN, NULLABLE_INT)))),
    PARAMETERLESS_TYPE_LIST(
        "[unspecified_type, unspecified_type]", ListType.create(TypeType.create(SimpleType.DYN))),
    PARAMETERLESS_TYPE_TERNARY(
        "b ? unspecified_type : unspecified_type", TypeType.create(SimpleType.DYN));

    private final String expression;
    private final CelType expectedType;

    SoundnessTestCase(String expression, CelType expectedType) {
      this.expression = expression;
      this.expectedType = expectedType;
    }
  }

  @Test
  public void compiler_typeDeductionSoundness(@TestParameter SoundnessTestCase testCase)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL_COMPILER.compile(testCase.expression).getAst();

    assertThat(ast.getResultType()).isEqualTo(testCase.expectedType);
  }

  @Test
  public void compiler_setResultTypeDyn_preservesInferredElementTypes() throws Exception {
    CelCompiler compilerWithDynResult =
        CEL_COMPILER.toCompilerBuilder().setResultType(SimpleType.DYN).build();

    assertThat(compilerWithDynResult.compile("[[], [1]]").getAst().getResultType())
        .isEqualTo(ListType.create(ListType.create(SimpleType.INT)));
    assertThat(
            compilerWithDynResult
                .compile("[optional.none(), optional.of(1)]")
                .getAst()
                .getResultType())
        .isEqualTo(ListType.create(OptionalType.create(SimpleType.INT)));
  }

  @Test
  public void compiler_longTypeParamAliasChain_doesNotOverflowStack() throws Exception {
    String expression = "[].map(x, [" + String.join(", ", nCopies(1000, "type(x)")) + "])";
    CelAbstractSyntaxTree parsed = CEL_COMPILER.parse(expression).getAst();
    FutureTask<CelAbstractSyntaxTree> check =
        new FutureTask<>(() -> CEL_COMPILER.check(parsed).getAst());
    Thread thread =
        new Thread(/* group= */ null, check, "small-stack", /* stackSize= */ 256 * 1024);

    thread.start();
    thread.join();
    CelAbstractSyntaxTree ast = check.get();

    assertThat(ast.getResultType())
        .isEqualTo(ListType.create(ListType.create(TypeType.create(SimpleType.DYN))));
  }

  @Test
  public void compiler_errorJoinedWithSelfReferencingAlias_doesNotGrowExponentially(
      @TestParameter({
            "[].map(x, [{u: u}, x, %s])",
            "[].map(x, [x, {u: u}, %s])",
            "[].map(y, [].map(x, [{y: y}, (y == u ? x : x), %s]))",
            "[].map(y, [].map(x, [x, {y: y}, (y == u ? x : x), %s]))"
          })
          String expressionTemplate) {
    String expression = String.format(expressionTemplate, String.join(", ", nCopies(32, "{x: x}")));

    CelValidationException thrown =
        assertThrows(CelValidationException.class, () -> CEL_COMPILER.compile(expression).getAst());

    assertThat(thrown).hasMessageThat().contains("undeclared reference to 'u'");
  }

  @Test
  public void compiler_errorContainer_widensSiblingsWithoutSpuriousErrors(
      @TestParameter({
            "(b ? {u: 1} : {u: dyn_var}) == {1: 'a'}",
            "(b ? {u: dyn_var} : {u: 1}) == {1: 'a'}",
            "[{u: 1}, {u: msg.single_int64_wrapper}, {'a': null}]",
            "[{u: msg.single_int64_wrapper}, {u: 1}, {'a': null}]",
            "[].map(x, ([{u: type(1)}, {u: type('a')}, {u: type(x)}].size() > 0 && x == 'a')"
                + " ? x : x)",
            "(b ? {u: 1} : u) + 1",
            "(b ? u : {u: 1}) + 1"
          })
          String expression) {
    CelCompiler homogeneousCompiler = newHomogeneousCompiler();

    CelValidationException thrown =
        assertThrows(
            CelValidationException.class, () -> homogeneousCompiler.compile(expression).getAst());

    assertThat(thrown.getErrors().stream().map(CelIssue::getMessage).distinct())
        .containsExactly("undeclared reference to 'u' (in container '')");
  }

  @Test
  public void compiler_parameterlessProtoResultType_acceptsTypeValue() throws Exception {
    CelCompiler compiler =
        CEL_COMPILER
            .toCompilerBuilder()
            .setProtoResultType(CelProtoTypes.create(Type.getDefaultInstance()))
            .build();

    CelAbstractSyntaxTree ast = compiler.compile("type([])").getAst();

    assertThat(ast.getResultType()).isEqualTo(TypeType.create(ListType.create(SimpleType.DYN)));
  }

  @Test
  public void compiler_dynUpcast_doesNotWidenBoundTypeParams(
      @TestParameter({
            "[[]].exists(xs, cel.expr.conformance.proto3.TestAllTypes{single_value: xs}"
                + " != null && xs == [1] && xs[0] == 'bad')",
            "[[]].exists(xs, xs == [1] && xs == dyn_var && xs[0] == 'bad')",
            "[[]].exists(xs, xs == dyn_var && xs == [1] && xs[0] == 'bad')",
            "[[]].exists(xs, xs == msg.single_any && xs == [1] && xs[0] == 'bad')",
            "[[]].exists(xs, [dyn_var, xs].size() > 0 && xs == [1] && xs[0] == 'bad')",
            "[[]].exists(xs, [msg.single_any, xs].size() > 0 && xs == [1] && xs[0] == 'bad')",
            "[[]].exists(xs, xs == [1] && [[dyn_var], xs].size() > 0 && xs[0] == 'bad')"
          })
          String expression) {
    CelValidationException thrown =
        assertThrows(CelValidationException.class, () -> CEL_COMPILER.compile(expression).getAst());

    assertThat(thrown)
        .hasMessageThat()
        .contains("found no matching overload for '_==_' applied to '(int, string)'");
  }

  @Test
  public void compiler_incompatibleTypeJoins_rejected(
      @TestParameter({
            "first_elem_type('data', int)",
            "b ? type([]) : 1",
            "b ? 1 : type([])",
            "b ? msg.single_int64_wrapper : 'a'",
            "b ? 'a' : msg.single_int64_wrapper",
            "b ? null : 1",
            "b ? 1 : null",
            "[].exists(x, (x ? x : dyn_var) == 1 && x == 'bad')",
            "[].exists(x, (x ? x : msg.single_bool_wrapper) == null && x == null)",
            "[].map(x, [].map(y, ([x, y].size() > 0 && x == 1 && y == 'bad') ? x : x))",
            "join_param == 1 && [1, 2].size() > 0 && join_param == 'bad'"
          })
          String expression) {
    CelValidationException thrown =
        assertThrows(CelValidationException.class, () -> CEL_COMPILER.compile(expression).getAst());

    assertThat(thrown).hasMessageThat().contains("found no matching overload");
  }

  @Test
  public void compiler_homogeneousLiterals_typeDecay_succeeds() throws Exception {
    CelCompiler homogeneousCompiler = newHomogeneousCompiler();

    CelAbstractSyntaxTree ast = homogeneousCompiler.compile("[type([]), int]").getAst();

    assertThat(ast.getResultType()).isEqualTo(ListType.create(TypeType.create(SimpleType.DYN)));
  }

  @Test
  public void compiler_homogeneousLiterals_specializesExpectedTypeInError() {
    CelCompiler homogeneousCompiler = newHomogeneousCompiler();

    CelValidationException thrown =
        assertThrows(
            CelValidationException.class,
            () -> homogeneousCompiler.compile("[].map(x, [x, (x == 1 ? 'bad' : 'bad')])").getAst());

    assertThat(thrown).hasMessageThat().contains("expected type 'int' but found 'string'");
  }

  @Test
  public void compiler_homogeneousLiterals_reportsFirstMismatchAgainstPrecedingJoin(
      @TestParameter({
            "[1, msg.single_int64_wrapper, 'a']",
            "{1: 1, 2: msg.single_int64_wrapper, 3: 'a'}",
            "{1: 1, msg.single_int64_wrapper: 2, 'a': 3}",
            "[].map(x, [x, 1, msg.single_int64_wrapper, 'a'])"
          })
          String expression) {
    CelCompiler homogeneousCompiler = newHomogeneousCompiler();

    CelValidationException thrown =
        assertThrows(
            CelValidationException.class, () -> homogeneousCompiler.compile(expression).getAst());

    assertThat(thrown).hasMessageThat().contains("expected type 'wrapper(int)' but found 'string'");
  }

  @Test
  public void compiler_homogeneousLiterals_specializesActualTypeInError() {
    CelCompiler homogeneousCompiler = newHomogeneousCompiler();

    CelValidationException thrown =
        assertThrows(
            CelValidationException.class,
            () ->
                homogeneousCompiler.compile("[].map(x, ['a', (x == 1 ? 'b' : 'c'), x])").getAst());

    assertThat(thrown).hasMessageThat().contains("expected type 'string' but found 'int'");
  }

  private enum JoinDiagnosticTestCase {
    FREE_PARAMS_FIRST("[].map(x, [].map(y, [x, y] + 1))", "applied to '(list(%elem0), int)'"),
    FREE_PARAMS_FIRST_REVERSE(
        "[].map(x, [].map(y, [y, x] + 1))", "applied to '(list(%elem2), int)'"),
    HOMOGENEOUS_FREE_PARAMS(
        "[].map(x, [].map(y, [x, y, [x]]))", "expected type '%elem0' but found 'list(%elem0)'"),
    HOMOGENEOUS_FREE_PARAMS_REVERSE(
        "[].map(x, [].map(y, [y, x, [x]]))", "expected type '%elem2' but found 'list(%elem0)'"),
    HOMOGENEOUS_PRE_ALIASED_FIRST(
        "[].map(x, x == x ? [x, [x]] : [])", "expected type '%A2' but found 'list(%A2)'"),
    HOMOGENEOUS_COMPOUND_PRECEDING_JOIN(
        "[].map(x, [[x], (x == 1 ? 'bad' : 'bad')])",
        "expected type 'list(int)' but found 'string'");

    private final String expression;
    private final String message;

    JoinDiagnosticTestCase(String expression, String message) {
      this.expression = expression;
      this.message = message;
    }
  }

  @Test
  public void compiler_join_reportsDeterministicTypes(
      @TestParameter JoinDiagnosticTestCase testCase) {
    CelCompiler homogeneousCompiler = newHomogeneousCompiler();

    CelValidationException thrown =
        assertThrows(
            CelValidationException.class,
            () -> homogeneousCompiler.compile(testCase.expression).getAst());

    assertThat(thrown).hasMessageThat().contains(testCase.message);
  }

  @Test
  public void compiler_homogeneousLiterals_reportsPrecedingJoinWithoutRejectedBindings() {
    CelCompiler homogeneousCompiler = newHomogeneousCompiler();

    CelValidationException thrown =
        assertThrows(
            CelValidationException.class,
            () -> homogeneousCompiler.compile("[].map(x, [{x: 1}, {'a': 'b'}])").getAst());

    assertThat(thrown)
        .hasMessageThat()
        .containsMatch("expected type 'map\\(%\\w+, int\\)' but found 'map\\(string, string\\)'");
  }

  @Test
  public void compiler_homogeneousLiterals_mismatchDoesNotLeakBindings() {
    CelCompiler homogeneousCompiler = newHomogeneousCompiler();

    CelValidationException thrown =
        assertThrows(
            CelValidationException.class,
            () -> homogeneousCompiler.compile("[].map(x, {x: 'a', 1: 'b', 'c': x})").getAst());

    assertThat(thrown.getErrors()).hasSize(1);
    assertThat(thrown).hasMessageThat().contains("expected type 'int' but found 'string'");
  }

  @Test
  public void compiler_assertIsAssignable_specializesActualAndExpectedInError() {
    CelValidationException thrown =
        assertThrows(
            CelValidationException.class,
            () -> CEL_COMPILER.compile("[].map(x, x == 1 && [?x].size() > 0)").getAst());

    assertThat(thrown)
        .hasMessageThat()
        .contains("expected type 'optional_type(int)' but found 'int'");
  }

  private enum ResolveOverloadTestCase {
    RE_SPECIALIZE_GENERIC_FIRST(
        "[].map(x, f(x, dyn_var))",
        ListType.create(ListType.create(SimpleType.STRING)),
        OVERLOAD_GENERIC_LIST,
        OVERLOAD_STRING_LIST),
    RE_SPECIALIZE_SPECIFIC_FIRST(
        "[].map(x, f(x, dyn_var))",
        ListType.create(ListType.create(SimpleType.STRING)),
        OVERLOAD_STRING_LIST,
        OVERLOAD_GENERIC_LIST),
    MIXED_ANY_FIRST("f(dyn_var)", SimpleType.DYN, OVERLOAD_INT_TO_ANY, OVERLOAD_STRING_TO_INT),
    MIXED_CONCRETE_FIRST("f(dyn_var)", SimpleType.DYN, OVERLOAD_STRING_TO_INT, OVERLOAD_INT_TO_ANY),
    HOMOGENEOUS_ANY("f(dyn_var)", SimpleType.ANY, OVERLOAD_INT_TO_ANY, OVERLOAD_STRING_TO_ANY);

    private final String expression;
    private final CelType expectedType;
    private final ImmutableList<CelOverloadDecl> overloads;

    ResolveOverloadTestCase(String expression, CelType expectedType, CelOverloadDecl... overloads) {
      this.expression = expression;
      this.expectedType = expectedType;
      this.overloads = ImmutableList.copyOf(overloads);
    }
  }

  @Test
  public void compiler_resolveOverload_multiMatchResultType(
      @TestParameter ResolveOverloadTestCase testCase) throws Exception {
    CelCompiler compiler =
        CEL_COMPILER
            .toCompilerBuilder()
            .addFunctionDeclarations(
                CelFunctionDecl.newFunctionDeclaration("f", testCase.overloads))
            .build();

    CelAbstractSyntaxTree ast = compiler.compile(testCase.expression).getAst();

    assertThat(ast.getResultType()).isEqualTo(testCase.expectedType);
  }

  @Test
  public void compiler_comprehensionLoopStepDyn_preservesBoundAccuType() throws Exception {
    CelExprFactory factory = CelExprFactory.newInstance();
    CelExpr loopStep =
        factory.newGlobalCall(
            Operator.CONDITIONAL.getFunction(),
            factory.newGlobalCall(
                Operator.EQUALS.getFunction(),
                factory.newIdentifier("acc"),
                factory.newList(factory.newIntLiteral(1L))),
            factory.newIdentifier("dyn_var"),
            factory.newIdentifier("dyn_var"));
    CelExpr comprehension =
        factory.fold(
            "x",
            factory.newList(factory.newIntLiteral(1L)),
            "acc",
            factory.newList(),
            factory.newBoolLiteral(true),
            loopStep,
            factory.newIdentifier("acc"));
    CelAbstractSyntaxTree parsedAst =
        CelAbstractSyntaxTree.newParsedAst(comprehension, CelSource.newBuilder().build());

    CelAbstractSyntaxTree checkedAst = CEL_COMPILER.check(parsedAst).getAst();

    assertThat(checkedAst.getResultType()).isEqualTo(ListType.create(SimpleType.INT));
  }

  @Test
  public void isAssignable_dynWithParameterizedType_onlyWidensTargetTypeParam() {
    TypeParamType typeParamT0 = TypeParamType.create("T0");
    TypeParamType typeParamT1 = TypeParamType.create("T1");
    ImmutableMap<CelType, CelType> subs = ImmutableMap.of(typeParamT0, SimpleType.INT);
    ImmutableMap<CelType, CelType> chainedSubs =
        ImmutableMap.of(typeParamT1, typeParamT0, typeParamT0, SimpleType.INT);

    Map<CelType, CelType> dynToTarget =
        Types.isAssignable(
            subs,
            ImmutableList.of(OptionalType.create(typeParamT0), SimpleType.DYN),
            ImmutableList.of(OptionalType.create(typeParamT1), OptionalType.create(typeParamT1)));
    Map<CelType, CelType> upcastToDyn =
        Types.isAssignable(chainedSubs, OptionalType.create(typeParamT1), SimpleType.DYN);

    assertThat(dynToTarget)
        .containsExactly(typeParamT0, SimpleType.INT, typeParamT1, SimpleType.DYN);
    assertThat(upcastToDyn).isEqualTo(chainedSubs);
  }

  @Test
  public void isAssignable_dynToPriorBoundTypeParam_preservesPriorBinding() {
    TypeParamType typeParamT0 = TypeParamType.create("T0");
    ImmutableMap<CelType, CelType> subs = ImmutableMap.of(typeParamT0, SimpleType.INT);

    Map<CelType, CelType> directTarget = Types.isAssignable(subs, SimpleType.DYN, typeParamT0);
    Map<CelType, CelType> parameterizedTarget =
        Types.isAssignable(subs, SimpleType.DYN, OptionalType.create(typeParamT0));

    assertThat(directTarget).containsExactly(typeParamT0, SimpleType.INT);
    assertThat(parameterizedTarget).containsExactly(typeParamT0, SimpleType.INT);
  }

  @Test
  public void isAssignable_boundTypeParamWithError_doesNotCreateCycle() {
    TypeParamType typeParamT = TypeParamType.create("T");

    Map<CelType, CelType> result =
        Types.isAssignable(
            ImmutableMap.of(),
            ImmutableList.of(SimpleType.ERROR, ListType.create(typeParamT)),
            ImmutableList.of(typeParamT, typeParamT));

    assertThat(result).containsExactly(typeParamT, SimpleType.ERROR);
    assertThat(Types.substitute(result, typeParamT, /* typeParamToDyn= */ true))
        .isEqualTo(SimpleType.ERROR);
  }

  private enum JoinTestCase {
    IDENTICAL_STRING(SimpleType.STRING, SimpleType.STRING, Optional.of(SimpleType.STRING)),
    IDENTICAL_ANY(SimpleType.ANY, SimpleType.ANY, Optional.of(SimpleType.ANY)),
    ERROR_RECOVERY(SimpleType.ERROR, SimpleType.INT, Optional.of(SimpleType.INT)),
    ERROR_AND_ANY(SimpleType.ERROR, SimpleType.ANY, Optional.of(SimpleType.ANY)),
    ERROR_AND_CONTAINING_ERROR(
        SimpleType.ERROR,
        MapType.create(SimpleType.INT, SimpleType.ERROR),
        Optional.of(SimpleType.ERROR)),
    DYN_WIDENS(SimpleType.DYN, SimpleType.INT, Optional.of(SimpleType.DYN)),
    ANY_WIDENS(SimpleType.ANY, SimpleType.INT, Optional.of(SimpleType.DYN)),
    ANY_AND_DYN(SimpleType.ANY, SimpleType.DYN, Optional.of(SimpleType.DYN)),
    NULLABLE_AND_PRIMITIVE(NULLABLE_INT, SimpleType.INT, Optional.of(NULLABLE_INT)),
    NULLABLE_AND_NULL(NULLABLE_INT, SimpleType.NULL_TYPE, Optional.of(NULLABLE_INT)),
    NULLABLE_AND_MISMATCHED_PRIMITIVE(NULLABLE_INT, SimpleType.STRING, Optional.empty()),
    NULLABLE_AND_NULLABLE_MISMATCH(
        NULLABLE_INT, NullableType.create(SimpleType.STRING), Optional.empty()),
    NULL_AND_STRUCT(
        SimpleType.NULL_TYPE, StructTypeReference.create("Foo"), Optional.of(SimpleType.DYN)),
    DIFFERENT_KINDS(SimpleType.INT, SimpleType.STRING, Optional.empty()),
    UNPARAMETERIZED_LIST(ListType.create(), ListType.create(SimpleType.INT), Optional.empty()),
    NESTED_LIST_OF_MAPS(
        ListType.create(MapType.create(SimpleType.DYN, SimpleType.INT)),
        ListType.create(MapType.create(SimpleType.STRING, SimpleType.DYN)),
        Optional.of(ListType.create(MapType.create(SimpleType.DYN, SimpleType.DYN)))),
    OPAQUE_AND_OPTIONAL(
        OpaqueType.create(OptionalType.NAME, SimpleType.DYN),
        OptionalType.create(SimpleType.INT),
        Optional.of(OptionalType.create(SimpleType.DYN))),
    OPAQUE_ASYMMETRIC_JOIN(
        OpaqueType.create("pair", SimpleType.DYN, SimpleType.INT),
        OpaqueType.create("pair", SimpleType.STRING, SimpleType.DYN),
        Optional.of(OpaqueType.create("pair", SimpleType.DYN, SimpleType.DYN))),
    OPAQUE_DIFFERENT_NAMES(
        OpaqueType.create("foo", SimpleType.INT),
        OpaqueType.create("bar", SimpleType.INT),
        Optional.empty()),
    OPAQUE_DIFFERENT_ARITY(
        OpaqueType.create("tuple", SimpleType.INT),
        OpaqueType.create("tuple", SimpleType.INT, SimpleType.STRING),
        Optional.empty()),
    OPAQUE_AND_LIST_SAME_NAME(
        OpaqueType.create("list", SimpleType.INT),
        ListType.create(SimpleType.INT),
        Optional.empty()),
    TYPE_DECAY(
        TypeType.create(SimpleType.INT),
        TypeType.create(SimpleType.STRING),
        Optional.of(TypeType.create(SimpleType.DYN))),
    TYPE_AND_INT(TypeType.create(SimpleType.INT), SimpleType.INT, Optional.empty()),
    CUSTOM_TYPE_AND_TYPE_TYPE(
        CUSTOM_TYPE, TypeType.create(SimpleType.INT), Optional.of(CUSTOM_TYPE)),
    STRUCT_AND_STRUCT_REF(
        StructType.create("Foo", ImmutableSet.of(), f -> Optional.empty()),
        StructTypeReference.create("Foo"),
        Optional.of(StructTypeReference.create("Foo"))),
    STRUCT_DIFFERENT_NAMES(
        StructTypeReference.create("Foo"), StructTypeReference.create("Bar"), Optional.empty()),
    ENUM_AND_INT(
        EnumType.create("MyEnum", ImmutableMap.of("A", 1)),
        SimpleType.INT,
        Optional.of(SimpleType.INT)),
    CUSTOM_INT_AND_INT(CUSTOM_INT, SimpleType.INT, Optional.of(CUSTOM_INT)),
    INCOMPATIBLE_CUSTOM_INTS(
        CUSTOM_INT, new CustomCelType(CelKind.INT, "customInt", SimpleType.INT), Optional.empty());

    private final CelType type1;
    private final CelType type2;
    private final Optional<CelType> expected;

    JoinTestCase(CelType type1, CelType type2, Optional<CelType> expected) {
      this.type1 = type1;
      this.type2 = type2;
      this.expected = expected;
    }
  }

  @Test
  public void join_isCommutative(@TestParameter JoinTestCase testCase) {
    Optional<CelType> forward =
        Optional.ofNullable(Types.join(new HashMap<>(), testCase.type1, testCase.type2));
    Optional<CelType> reverse =
        Optional.ofNullable(Types.join(new HashMap<>(), testCase.type2, testCase.type1));

    assertThat(forward).isEqualTo(testCase.expected);
    assertThat(reverse).isEqualTo(testCase.expected);
  }

  @Test
  public void join_followsMultiHopSubstitutionChain() {
    TypeParamType typeParamT1 = TypeParamType.create("T1");
    TypeParamType typeParamT2 = TypeParamType.create("T2");
    ImmutableMap<CelType, CelType> baseSubs =
        ImmutableMap.of(typeParamT2, typeParamT1, typeParamT1, SimpleType.INT);

    CelType mismatch = Types.join(new HashMap<>(baseSubs), typeParamT2, SimpleType.STRING);
    CelType match = Types.join(new HashMap<>(baseSubs), typeParamT2, SimpleType.INT);

    assertThat(mismatch).isNull();
    assertThat(match).isEqualTo(SimpleType.INT);
  }

  @Test
  public void join_typeOfBoundDyn_doesNotConstrainOtherTypeParam() {
    TypeParamType typeParamT1 = TypeParamType.create("T1");
    TypeParamType typeParamT2 = TypeParamType.create("T2");
    Map<CelType, CelType> forwardSubs = new HashMap<>(ImmutableMap.of(typeParamT1, SimpleType.DYN));
    Map<CelType, CelType> reverseSubs = new HashMap<>(ImmutableMap.of(typeParamT1, SimpleType.DYN));

    CelType forward =
        Types.join(forwardSubs, TypeType.create(typeParamT1), TypeType.create(typeParamT2));
    CelType reverse =
        Types.join(reverseSubs, TypeType.create(typeParamT2), TypeType.create(typeParamT1));

    assertThat(forward).isEqualTo(TypeType.create(SimpleType.DYN));
    assertThat(reverse).isEqualTo(TypeType.create(SimpleType.DYN));
    assertThat(forwardSubs).containsExactly(typeParamT1, SimpleType.DYN);
    assertThat(reverseSubs).containsExactly(typeParamT1, SimpleType.DYN);
  }

  @Test
  public void isAssignable_errorWithParameterizedType_preservesUnboundTypeParam() {
    TypeParamType typeParamT = TypeParamType.create("T");

    Map<CelType, CelType> result1 =
        Types.isAssignable(ImmutableMap.of(), SimpleType.ERROR, OptionalType.create(typeParamT));
    Map<CelType, CelType> result2 =
        Types.isAssignable(ImmutableMap.of(), OptionalType.create(typeParamT), SimpleType.ERROR);

    assertThat(result1).isEmpty();
    assertThat(result2).isEmpty();
  }

  @Test
  public void complexityLimit_deeplyNestedSharedMapType_exceedsLimit() {
    CelType deepMap = SimpleType.INT;
    for (int i = 0; i < 25; i++) {
      deepMap = MapType.create(deepMap, deepMap);
    }
    CelType sharedMap = deepMap;

    assertThrows(
        TypeComplexityLimitExceededException.class,
        () -> Types.substituteTypeParams(ImmutableMap.of(), sharedMap, false, 64));
    assertThrows(
        TypeComplexityLimitExceededException.class,
        () -> Types.isAssignable(ImmutableMap.of(), sharedMap, sharedMap, 64));
    assertThrows(
        TypeComplexityLimitExceededException.class,
        () -> Types.join(new HashMap<>(), sharedMap, sharedMap, 64));
  }

  @Test
  public void complexityLimit_deeplyNestedTypeVars_exceedsLimitWithoutStackOverflow() {
    Map<CelType, CelType> deepSubs = new HashMap<>();
    CelType deepLhs = TypeParamType.create("D0");
    CelType curLhs = deepLhs;
    for (int i = 1; i <= 50000; i++) {
      CelType next = TypeParamType.create("D" + i);
      deepSubs.put(curLhs, ListType.create(next));
      curLhs = next;
    }
    CelType deepRhs = TypeParamType.create("E0");
    CelType curRhs = deepRhs;
    for (int i = 1; i <= 50000; i++) {
      CelType next = TypeParamType.create("E" + i);
      deepSubs.put(curRhs, ListType.create(next));
      curRhs = next;
    }
    CelType targetTypeVar = TypeParamType.create("T");

    assertThrows(
        TypeComplexityLimitExceededException.class,
        () -> Types.isAssignable(deepSubs, deepLhs, targetTypeVar, 64));
    assertThrows(
        TypeComplexityLimitExceededException.class,
        () -> Types.isAssignable(deepSubs, deepLhs, deepRhs, 64));
    assertThrows(
        TypeComplexityLimitExceededException.class,
        () -> Types.join(new HashMap<>(deepSubs), deepLhs, deepRhs, 64));
    assertThrows(
        TypeComplexityLimitExceededException.class,
        () -> Types.substituteTypeParams(deepSubs, deepLhs, true, 64));
  }

  @Test
  public void substitute_nonTypeParamKey_substitutesMatchingTypes() {
    OpaqueType placeholder = OpaqueType.create("%tmp");
    ImmutableMap<CelType, CelType> subs = ImmutableMap.of(placeholder, SimpleType.INT);
    CelType target = MapType.create(placeholder, SimpleType.STRING);

    CelType result = Types.substitute(subs, target, /* typeParamToDyn= */ false);

    assertThat(result).isEqualTo(MapType.create(SimpleType.INT, SimpleType.STRING));
  }

  @SuppressWarnings("deprecation") // Testing deprecated enableHomogeneousLiterals option.
  private static CelCompiler newHomogeneousCompiler() {
    return CEL_COMPILER
        .toCompilerBuilder()
        .setOptions(CelOptions.current().enableHomogeneousLiterals(true).build())
        .build();
  }

  private static CelCompiler newCelCompiler() {
    TypeParamType typeParamT = TypeParamType.create("T");
    TypeParamType typeParamU = TypeParamType.create("U");
    return CelCompilerFactory.standardCelCompilerBuilder()
        .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
        .addLibraries(CelOptionalLibrary.INSTANCE)
        .addMessageTypes(TestAllTypes.getDescriptor())
        .addVar("dyn_var", SimpleType.DYN)
        .addVar("nullable_int", NULLABLE_INT)
        .addVar("b", SimpleType.BOOL)
        .addVar("dyn_int_map", MapType.create(SimpleType.DYN, SimpleType.INT))
        .addVar("string_dyn_map", MapType.create(SimpleType.STRING, SimpleType.DYN))
        .addVar("msg", StructTypeReference.create(TestAllTypes.getDescriptor().getFullName()))
        .addVar("join_param", TypeParamType.create("%join"))
        .addVar("unspecified_type", CelProtoTypes.create(Type.getDefaultInstance()))
        .addFunctionDeclarations(
            CelFunctionDecl.newFunctionDeclaration(
                "first_elem_type",
                CelOverloadDecl.newGlobalOverload(
                    "first_elem_type_overload",
                    typeParamT,
                    SimpleType.DYN,
                    TypeType.create(ListType.create(typeParamT)))),
            CelFunctionDecl.newFunctionDeclaration(
                "pick_first",
                CelOverloadDecl.newGlobalOverload(
                    "pick_first_overload",
                    typeParamT,
                    ImmutableList.of(typeParamT, typeParamT, typeParamT))),
            CelFunctionDecl.newFunctionDeclaration(
                "pick_abab",
                CelOverloadDecl.newGlobalOverload(
                    "pick_abab_overload",
                    typeParamT,
                    ImmutableList.of(typeParamT, typeParamU, typeParamT, typeParamU))),
            CelFunctionDecl.newFunctionDeclaration(
                "pick_abba",
                CelOverloadDecl.newGlobalOverload(
                    "pick_abba_overload",
                    typeParamU,
                    ImmutableList.of(typeParamT, typeParamU, typeParamU, typeParamT))),
            CelFunctionDecl.newFunctionDeclaration(
                "takes_int_and_dyn",
                CelOverloadDecl.newGlobalOverload(
                    "takes_int_and_dyn_overload", SimpleType.BOOL, SimpleType.INT, SimpleType.DYN)))
        .build();
  }

  private static final class CustomCelType extends CelType {
    private final CelKind kind;
    private final String name;
    private final CelType assignableFrom;

    @Override
    public CelKind kind() {
      return kind;
    }

    @Override
    public String name() {
      return name;
    }

    @Override
    public boolean isAssignableFrom(CelType other) {
      return super.isAssignableFrom(other) || other.equals(assignableFrom);
    }

    private CustomCelType(CelKind kind, String name, CelType assignableFrom) {
      this.kind = kind;
      this.name = name;
      this.assignableFrom = assignableFrom;
    }
  }
}
