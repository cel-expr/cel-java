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
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.util.stream.Collectors.joining;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.errorprone.annotations.Immutable;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import com.google.testing.junit.testparameterinjector.TestParameters;
// import com.google.testing.testsize.MediumTest;
import com.microsoft.z3.ArrayExpr;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import com.microsoft.z3.IntExpr;
import com.microsoft.z3.Solver;
import com.microsoft.z3.Status;
import dev.cel.bundle.Cel;
import dev.cel.bundle.CelBuilder;
import dev.cel.bundle.CelFactory;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.CelContainer;
import dev.cel.common.CelFunctionDecl;
import dev.cel.common.CelOptions;
import dev.cel.common.CelOverloadDecl;
import dev.cel.common.CelVarDecl;
import dev.cel.common.Operator;
import dev.cel.common.ast.CelConstant;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.ast.CelExpr.CelCall;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypeProvider;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.NullableType;
import dev.cel.common.types.OptionalType;
import dev.cel.common.types.ProtoMessageType;
import dev.cel.common.types.ProtoMessageTypeProvider;
import dev.cel.common.types.SimpleType;
import dev.cel.common.types.StructType;
import dev.cel.common.types.StructTypeReference;
import dev.cel.common.types.TypeType;
import dev.cel.compiler.CelCompiler;
import dev.cel.expr.conformance.proto2.TestAllTypesExtensions;
import dev.cel.expr.conformance.proto3.TestAllTypes;
import dev.cel.extensions.CelExtensions;
import dev.cel.extensions.CelOptionalLibrary;
import dev.cel.optimizer.CelOptimizer;
import dev.cel.optimizer.CelOptimizerFactory;
import dev.cel.optimizer.optimizers.ConstantFoldingOptimizer;
import dev.cel.optimizer.optimizers.SubexpressionOptimizer;
import dev.cel.parser.CelMacro;
import dev.cel.parser.CelStandardMacro;
import dev.cel.runtime.CelFunctionBinding;
import dev.cel.runtime.CelUnknownSet;
import dev.cel.testing.testdata.proto3.StandaloneGlobalEnum;
import dev.cel.verifier.CelVerificationResult.VerificationStatus;
import dev.cel.verifier.axioms.CelZ3FunctionAxiom;
import dev.cel.verifier.axioms.CelZ3OverloadResult;
import dev.cel.verifier.axioms.CelZ3OverloadTranslator;
import dev.cel.verifier.axioms.CelZ3StandardAxioms;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

// @MediumTest
@RunWith(TestParameterInjector.class)
public final class CelVerifierZ3ImplTest {

  private static final CelType TEST_ALL_TYPES =
      StructTypeReference.create("cel.expr.conformance.proto3.TestAllTypes");

  private static final Cel CEL =
      CelFactory.plannerCelBuilder()
          .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
          .addMacros(firstElemMacro())
          .setContainer(CelContainer.ofName("cel.expr.conformance.proto3"))
          .addCompilerLibraries(
              CelExtensions.bindings(),
              CelOptionalLibrary.INSTANCE,
              CelExtensions.comprehensions(),
              CelExtensions.lists())
          .addRuntimeLibraries(
              CelOptionalLibrary.INSTANCE, CelExtensions.comprehensions(), CelExtensions.lists())
          .addMessageTypes(TestAllTypes.getDescriptor(), TestAllTypes.NestedMessage.getDescriptor())
          .addVar("x", SimpleType.INT)
          .addVar("u", SimpleType.UINT)
          .addVar("u1", SimpleType.UINT)
          .addVar("u2", SimpleType.UINT)
          .addVar("d", SimpleType.DOUBLE)
          .addVar("by", SimpleType.BYTES)
          .addVar("y", SimpleType.INT)
          .addVar("a", SimpleType.BOOL)
          .addVar("b", SimpleType.BOOL)
          .addVar("role", SimpleType.STRING)
          .addVar("country", SimpleType.STRING)
          .addVar("string_var", SimpleType.STRING)
          .addVar("port", SimpleType.INT)
          .addVar("dur", SimpleType.DURATION)
          .addVar("ts", SimpleType.TIMESTAMP)
          .addVar("request", SimpleType.DYN)
          .addVar("unknown_var", SimpleType.DYN)
          .addVar("int_list", ListType.create(SimpleType.INT))
          .addVar("int_list_2", ListType.create(SimpleType.INT))
          .addVar("uint_list", ListType.create(SimpleType.UINT))
          .addVar("double_list", ListType.create(SimpleType.DOUBLE))
          .addVar("int_int_map", MapType.create(SimpleType.INT, SimpleType.INT))
          .addVar("nested_list", ListType.create(ListType.create(SimpleType.INT)))
          .addVar("nested_list_2", ListType.create(ListType.create(SimpleType.INT)))
          .addVar("dyn_list", ListType.create(SimpleType.DYN))
          .addVar("dyn_map", MapType.create(SimpleType.DYN, SimpleType.DYN))
          .addVar("dyn_int_map", MapType.create(SimpleType.DYN, SimpleType.INT))
          .addVar("string_dyn_map", MapType.create(SimpleType.STRING, SimpleType.DYN))
          .addVar("dyn_var", SimpleType.DYN)
          .addVar("dyn_var2", SimpleType.DYN)
          .addVar("type_var", TypeType.create(SimpleType.DYN))
          .addVar("type_list", ListType.create(TypeType.create(SimpleType.DYN)))
          .addVar("opt_var", OptionalType.create(SimpleType.INT))
          .addVar("opt_dyn_var", OptionalType.create(SimpleType.DYN))
          .addVar("nullable_int", NullableType.create(SimpleType.INT))
          .addVar("nullable_int_list", ListType.create(NullableType.create(SimpleType.INT)))
          .addVar(
              "string_nullable_int_map",
              MapType.create(SimpleType.STRING, NullableType.create(SimpleType.INT)))
          .addVar("bool_list", ListType.create(SimpleType.BOOL))
          .addVar("bool_list_2", ListType.create(SimpleType.BOOL))
          .addVar("double_list", ListType.create(SimpleType.DOUBLE))
          .addVar("nested_bool_list", ListType.create(ListType.create(SimpleType.BOOL)))
          .addVar(
              "string_bool_list_map",
              MapType.create(SimpleType.STRING, ListType.create(SimpleType.BOOL)))
          .addVar("string_list", ListType.create(SimpleType.STRING))
          .addVar("string_int_map", MapType.create(SimpleType.STRING, SimpleType.INT))
          .addVar("string_string_map", MapType.create(SimpleType.STRING, SimpleType.STRING))
          .addVar("bytes_val", SimpleType.BYTES)
          .addVar(
              "string_int_list_map",
              MapType.create(SimpleType.STRING, ListType.create(SimpleType.INT)))
          .addVar(
              "struct_int_list", ListType.create(MapType.create(SimpleType.STRING, SimpleType.INT)))
          .addVar(
              "string_struct_int_map",
              MapType.create(SimpleType.STRING, MapType.create(SimpleType.STRING, SimpleType.INT)))
          .addVar("test_all_types", TEST_ALL_TYPES)
          .addVar("msg_list", ListType.create(TEST_ALL_TYPES))
          .addVar("string_msg_map", MapType.create(SimpleType.STRING, TEST_ALL_TYPES))
          .addVar("empty_msg", StructTypeReference.create("google.protobuf.Empty"))
          .addVar(
              "empty_list", ListType.create(StructTypeReference.create("google.protobuf.Empty")))
          .addVar(
              "empty_opt", OptionalType.create(StructTypeReference.create("google.protobuf.Empty")))
          .addVar(
              "empty_map",
              MapType.create(
                  SimpleType.STRING, StructTypeReference.create("google.protobuf.Empty")))
          .addVar("field_mask", StructTypeReference.create("google.protobuf.FieldMask"))
          .addVar("json_val", StructTypeReference.create("google.protobuf.Value"))
          .addVar("json_list", StructTypeReference.create("google.protobuf.ListValue"))
          .addVar("json_struct", StructTypeReference.create("google.protobuf.Struct"))
          .build();

  private static final ProtoMessageTypeProvider TYPE_PROVIDER =
      ProtoMessageTypeProvider.newBuilder()
          .addDescriptors(
              ImmutableList.of(
                  TestAllTypes.getDescriptor(), TestAllTypes.NestedMessage.getDescriptor()))
          .build();

  private static final Duration COVERAGE_TIMEOUT = Duration.ofMinutes(3);

  private static final CelVerifier VERIFIER = checkedVerifier(CEL).build();

  // Doesn't check witnesses with the runtime: for approximate results, which it may confirm, for
  // functions it has no bindings for, and for verifyImplication.
  private static final CelVerifier UNCHECKED_VERIFIER =
      CelVerifierFactory.newVerifier(CEL).setTimeout(COVERAGE_TIMEOUT).build();

  private static final Cel MAP_PAIR_CEL =
      CEL.toCelBuilder()
          .addVar("m1", MapType.create(SimpleType.STRING, SimpleType.INT))
          .addVar("m2", MapType.create(SimpleType.STRING, SimpleType.INT))
          .addVar("l1", ListType.create(MapType.create(SimpleType.STRING, SimpleType.INT)))
          .addVar("l2", ListType.create(MapType.create(SimpleType.STRING, SimpleType.INT)))
          .build();

  private static final CelVerifier MAP_PAIR_VERIFIER = checkedVerifier(MAP_PAIR_CEL).build();

  // Declares the test messages in its type provider without adding their descriptors.
  private static final Cel CEL_WITHOUT_DESCRIPTORS =
      CelFactory.plannerCelBuilder().setTypeProvider(TYPE_PROVIDER).build();

  private static final ImmutableMap<String, CelType> CUSTOM_MSG_FIELDS =
      ImmutableMap.<String, CelType>builder()
          .put("bool_f", SimpleType.BOOL)
          .put("dyn_f", SimpleType.DYN)
          .put("dyn_list_f", ListType.create(SimpleType.DYN))
          .put("dyn_map_f", MapType.create(SimpleType.STRING, SimpleType.DYN))
          .put("msg_f", StructTypeReference.create("custom.Msg"))
          .put("opt", OptionalType.create(SimpleType.INT))
          .buildOrThrow();

  private static final StructType CUSTOM_MSG =
      StructType.create(
          "custom.Msg",
          CUSTOM_MSG_FIELDS.keySet(),
          field -> Optional.ofNullable(CUSTOM_MSG_FIELDS.get(field)));

  private static final Cel CEL_WITH_CUSTOM_MSG =
      CEL.toCelBuilder()
          .setTypeProvider(
              new CelTypeProvider.CombinedCelTypeProvider(
                  ImmutableList.of(CEL.getTypeProvider(), new SingleTypeProvider(CUSTOM_MSG))))
          .build();

  private static final Cel PROTO2_CEL =
      CelFactory.plannerCelBuilder()
          .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
          .setContainer(CelContainer.ofName("cel.expr.conformance.proto2"))
          .addCompilerLibraries(CelExtensions.protos(), CelOptionalLibrary.INSTANCE)
          .addRuntimeLibraries(CelOptionalLibrary.INSTANCE)
          .addFileTypes(TestAllTypesExtensions.getDescriptor())
          .addVar("x", SimpleType.INT)
          .addVar("dyn_var", SimpleType.DYN)
          .addVar(
              "test_all_types",
              StructTypeReference.create("cel.expr.conformance.proto2.TestAllTypes"))
          .build();

  private static final CelVerifier PROTO2_VERIFIER = checkedVerifier(PROTO2_CEL).build();

  private static final CelVerifier UNCHECKED_PROTO2_VERIFIER =
      CelVerifierFactory.newVerifier(PROTO2_CEL).setTimeout(COVERAGE_TIMEOUT).build();

  private static final CelFunctionDecl ZERO_DECL =
      CelFunctionDecl.newFunctionDeclaration(
          "zero", CelOverloadDecl.newGlobalOverload("zero_int", SimpleType.INT, SimpleType.INT));

  private static final Cel UNBOUND_ZERO_CEL =
      CEL.toCelBuilder().addFunctionDeclarations(ZERO_DECL).build();

  // The verifier doesn't model `zero`, but the runtime has a binding for it.
  private static final Cel ZERO_CEL =
      UNBOUND_ZERO_CEL
          .toCelBuilder()
          .addFunctionBindings(CelFunctionBinding.from("zero_int", Long.class, x -> 0L))
          .build();

  private static final Cel NON_PROTO_STRUCT_CEL = nonProtoStructCel();
  private static final CelVerifier NON_PROTO_STRUCT_VERIFIER =
      CelVerifierFactory.newVerifier(NON_PROTO_STRUCT_CEL).build();
  private static final Cel CONTAINER_TRUNCATION_CEL = containerTruncationTestCel();
  private static final CelVerifier CONTAINER_TRUNCATION_VERIFIER =
      CelVerifierFactory.newVerifier(CONTAINER_TRUNCATION_CEL)
          .setComprehensionUnrollLimit(1)
          .build();
  private static final Cel EMPTY_CONTAINERS_CEL = emptyContainersCel();
  private static final CelVerifier EMPTY_CONTAINERS_UNCHECKED_VERIFIER =
      CelVerifierFactory.newVerifier(EMPTY_CONTAINERS_CEL).setTimeout(COVERAGE_TIMEOUT).build();

  // A verifier builder that checks witnesses with the runtime of the same `cel`. Uses
  // COVERAGE_TIMEOUT so multi-pass queries don't flake under coverage instrumentation.
  private static CelVerifierBuilder checkedVerifier(Cel cel) {
    return CelVerifierFactory.newVerifier(cel).enableCegar(true).setTimeout(COVERAGE_TIMEOUT);
  }

  // An exact verdict the runtime didn't refute or fail to check.
  private static void assertExact(CelVerificationResult result, VerificationStatus status) {
    assertWithMessage(result.message()).that(result.status()).isEqualTo(status);
    assertThat(result.message()).doesNotContain("CEL runtime");
  }

  private static void assertRuntimeConfirmed(CelAbstractSyntaxTree ast) throws Exception {
    assertRuntimeConfirmed(VERIFIER.isSatisfiable(ast), VerificationStatus.VERIFIED);
  }

  private static void assertRuntimeConfirmed(
      CelVerificationResult result, VerificationStatus status) {
    assertWithMessage(result.message()).that(result.status()).isEqualTo(status);
    assertThat(result.message()).contains("CEL runtime confirmed");
  }

  @Immutable
  private static final class SingleTypeProvider implements CelTypeProvider {
    private final CelType type;

    @Override
    public ImmutableList<CelType> types() {
      return ImmutableList.of(type);
    }

    @Override
    public Optional<CelType> findType(String typeName) {
      return Optional.of(type).filter(t -> t.name().equals(typeName));
    }

    private SingleTypeProvider(CelType type) {
      this.type = type;
    }
  }

  private static Cel celWithTypes(CelType... types) {
    return CelFactory.plannerCelBuilder()
        .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
        .setTypeProvider(
            new CelTypeProvider.CombinedCelTypeProvider(
                Arrays.stream(types).map(SingleTypeProvider::new).collect(toImmutableList())))
        .build();
  }

  private static void assertInconclusive(
      CelVerificationResult result, String candidate, String expectedSources) {
    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
    assertThat(result.reason())
        .isEqualTo(
            "Inconclusive: "
                + candidate
                + " may exist, but it depends on what the verifier doesn't model exactly: "
                + expectedSources
                + ".");
  }

  @Before
  public void setUp() {
    System.setProperty("z3.skipLibraryLoad", "true");
  }

  private enum IsSatisfiableTestCase {
    JSON_MAP_KEPT_IN_OTHER_KEY_ORDER(
        "string_string_map.map(k, k) == ['b', 'a'] && string_string_map == {'a': 'x', 'b': 'y'}"
            + " && has(TestAllTypes{single_struct: string_string_map}.single_struct)",
        "string_string_map = "),
    SATISFIABLE("x > 5", "x = (?:[6-9]|[1-9]\\d+)"),
    TYPE_VALUE("type_var == int", "type_var = int$"),
    TYPE_VALUE_OF_DECLARED_TYPE(
        "type_var != int && type_var != uint && type_var != double && type_var != bool"
            + " && type_var != string && type_var != bytes && type_var != null_type"
            + " && type_var != list && type_var != map && type_var != type"
            + " && type_var != optional_type && type_var != google.protobuf.Timestamp"
            + " && type_var != google.protobuf.Duration",
        "type_var = (cel\\.expr\\.conformance|google\\.protobuf)\\.[\\w.]+$"),
    TYPE_VALUE_IN_DYN_LIST(
        "type(dyn_var) == list && type(dyn_var[0]) == type",
        "dyn_var = \\[(int|uint|double|bool|string|bytes|null_type|list|map|type|optional_type"
            + "|(cel\\.expr\\.conformance|google\\.protobuf)\\.[\\w.]+)"),
    LIST_OF_MAPS_OTHER_KEY_ORDER(
        "struct_int_list == [{'a': 1, 'b': 2}]"
            + " && struct_int_list.all(m, m.map(k, k) == ['b', 'a'])",
        "struct_int_list = "),
    MAP_OF_MAPS_OTHER_KEY_ORDER(
        "{'k': string_int_map} == {'k': {'a': 1, 'b': 2}}"
            + " && [[string_int_map]] == [[{'a': 1, 'b': 2}]]"
            + " && string_int_map.map(k, k) == ['b', 'a']",
        "string_int_map = "),
    STRUCT_MAP_OTHER_KEY_ORDER(
        "string_int_map.map(k, k) == ['b', 'a'] && string_int_map == {'a': 1, 'b': 2}"
            + " && TestAllTypes{map_string_int64: string_int_map} =="
            + " TestAllTypes{map_string_int64: {'a': 1, 'b': 2}}",
        "string_int_map = "),
    TYPE_OF_TRUNCATED_LIST("size(int_list) == 6 && dyn(type(int_list)) == list", "int_list = "),
    TRUNCATED_TYPE_LIST_EQUALITY("size(type_list) == 6 && type_list == type_list", "type_list = "),
    OPTIONAL_OR_VALUE_SKIPS_APPROXIMATE_ALTERNATIVE(
        "optional.of(x).orValue(int('123')) == 7", "x = 7"),
    DYNAMIC_ARITHMETIC("request == 1 && request + 2 == 3", "request = 1"),
    DYNAMIC_ARITHMETIC_UNARY("request == 1 && -request == -1", "request = 1"),
    GREATER_DOUBLE("d > 1.5", "d = "),
    LESS_EQUALS_UINT64("u <= 5u", "u = [0-5]u"),
    LESS_EQUALS_DOUBLE("d <= 5.5", "d = "),
    LESS_EQUALS_STRING("role <= 'admin'", "role = "),
    LESS_EQUALS_BYTES("by <= b'bytes'", "by = "),
    GREATER_STRING("role > 'admin'", "role = "),
    GREATER_BYTES("by > b'bytes'", "by = "),
    DYNAMIC_LIST_COMPREHENSION_EXISTS("int_list.exists(x, x > 5)", "int_list = "),
    DYNAMIC_MAP_COMPREHENSION_EXISTS("string_int_map.exists(k, k == 'test')", "string_int_map = "),
    NULL_SATISFIABLE("unknown_var == null", "unknown_var = null"),
    DYNAMIC_VAR_NUMERIC_EQUALITY("dyn_var == 1 && dyn_var == 1.0", "dyn_var = 1"),
    // Map equality compares values numerically, so an int value equals 1u.
    MAP_LITERAL_LEFT_EQ_TYPED_MAP_ACROSS_NUMERIC_VALUES(
        "{'a': 1u} == string_dyn_map && type(string_dyn_map['a']) == int",
        "string_dyn_map = \\{\"a\": 1\\}"),
    DYNAMIC_VAR_UNSET_MESSAGE_FIELD(
        "dyn_var == TestAllTypes{} && dyn_var.single_string == ''", "dyn_var = "),
    ANY_NUMERIC_EQUALITY(
        "test_all_types.single_any == 1 && 1.0 == test_all_types.single_any", "test_all_types = "),
    DYNAMIC_LIST_EQUALITY_BEYOND_BMC_LIMIT("dyn_list == [1, 2, 3, 4, 5, 6]", "dyn_list = "),
    CROSS_NUMERIC_EQUALITY_INT_DYN_EXACT("1 == request", "request = 1"),
    MACRO_LIMIT("dyn_list.all(x, x == 1)", "Satisfying input:"),
    STRUCT_FIELD_MISSING_APPROXIMATE_SATISFIABLE("dyn_var.unknown_field", "dyn_var = "),
    // An unset google.protobuf.Value field reads as null.
    UNSET_VALUE_FIELD("TestAllTypes{}.single_value == null"),
    MAP_INDEX_SATISFIABLE("string_int_map['alice'] > 0", "\"alice\": [1-9]\\d*"),
    MAP_SIZE_GREATER_THAN_ONE_WITH_KEY(
        "string_int_map.size() > 1 && string_int_map['foo'] == 42",
        "string_int_map = \\{[^}]*,[^}]*\\}"),
    MAP_SIZE_GREATER_THAN_ONE_WITH_LIST_ELEMENT(
        "string_int_map.size() > 1 && string_int_map['a'] == int_list[0] && int_list.size() == 1",
        "string_int_map = \\{[^}]*,[^}]*\\}"),
    DISTINCT_TRUNCATED_COMPREHENSIONS(
        "dyn_list.all(x, x == 1) != dyn_list.all(x, x == 2)", "dyn_list = "),
    DISTINCT_TRUNCATED_COMPREHENSIONS_FREE_VARS(
        "dyn_list.all(e, x == x) != dyn_list.all(e, x == y)", "dyn_list = "),
    DISTINCT_TRUNCATED_COMPREHENSIONS_STRUCTS(
        "dyn_list.all(e, e == TestAllTypes{single_int64: 1}) !="
            + " dyn_list.all(e, e == TestAllTypes{single_int32: 1})",
        "dyn_list = "),
    DISTINCT_TRUNCATED_COMPREHENSIONS_STRUCT_MESSAGE_NAMES(
        "dyn_list.all(e, e == TestAllTypes{single_int64: 1}) !="
            + " dyn_list.all(e, e == TestAllTypes.NestedMessage{bb: 1})",
        "dyn_list = "),
    MAP_SIZE_GREATER_THAN_CONSTRAINED_KEYS(
        "string_int_map.size() == 5 && string_int_map['a'] == 10", "\"a\": 10"),
    INT_MIN_DOUBLE_EQUALITY(
        "dyn(request) == -9223372036854775808.0",
        "request = (-9223372036854775[2-8]\\d+|-9\\.223372036854776E18)"),
    INT_MIN_TYPED_DOUBLE_EQUALITY(
        "type(request) == int && dyn(request) == -9223372036854775808.0",
        "request = -9223372036854775[2-8]\\d+"),
    INT_MAX_DOUBLE_EQUALITY(
        "dyn(request) == 9223372036854775808.0", "request = 9223372036854775[2-8]\\d+"),
    UINT_MAX_DOUBLE_EQUALITY("dyn(u) == 18446744073709551616.0", "u = 1844674407370955\\d+u"),
    IN_NARROWED_LIST_CONCATENATION("dyn('a') in (int_list + dyn_var)", "dyn_var = "),
    DYN_TYPE_PARAMETER_JOIN(
        "!b && (b ? dyn_int_map : string_dyn_map)['a'] != (b ? dyn_int_map : string_dyn_map)['a']",
        "string_dyn_map = "),
    REPEATED_TIMESTAMP_WITHOUT_CONSTRAINING_SHORT_CIRCUIT_INPUT(
        "dyn_var == 1 && (true || size(TestAllTypes{repeated_timestamp:"
            + " [dyn_var]}.repeated_timestamp) == 0)",
        "dyn_var = 1"),
    OR_VALUE_OF_DYN_NAN(
        "dyn_var.orValue(1) != dyn_var.orValue(1)",
        "dyn_var = optional\\.of\\(double\\(\"NaN\"\\)\\)"),
    OPTIONAL_OF_NAN_NEQ_ITSELF(
        "opt_dyn_var != opt_dyn_var", "opt_dyn_var = optional\\.of\\(double\\(\"NaN\"\\)\\)"),
    OPTIONAL_PAST_UNROLL_LIMIT_NEQ_NONE(
        "size(dyn_list) == 6 && optional.of(dyn_list) != optional.none()", "dyn_list = "),
    // Indexing and conditionals return existing values, so they do not inherit truncated type
    // constraints from their operands.
    DYN_ELEMENT_OF_LONG_NESTED_LIST_EQUALITY(
        "size(nested_list) == 6 && dyn(nested_list[0]) == [1]", "nested_list = \\[\\[1\\]"),
    DYN_CONDITIONAL_EQUALITY_WITH_LONG_LIST_BRANCH(
        "size(int_list) == 6 && dyn(b ? [1] : int_list) == [1]", "b = true"),
    TIMESTAMP_SUBSECOND_SATISFIABLE(
        "ts == google.protobuf.Timestamp{seconds: 10, nanos: 500}",
        "ts = timestamp\\(\"1970-01-01T00:00:10\\.000000500Z\"\\)"),
    TIMESTAMP_NEGATIVE_SUBSECOND_SATISFIABLE(
        "ts == google.protobuf.Timestamp{seconds: -1, nanos: 500}",
        "ts = timestamp\\(\"1969-12-31T23:59:59\\.000000500Z\"\\)"),
    DURATION_SUBSECOND_SATISFIABLE(
        "dur == google.protobuf.Duration{seconds: 1, nanos: 500}",
        "dur = duration\\(\"1\\.000000500s\"\\)"),
    // TODO: Drop the bound once CEL-Java finds uint keys of 2^63 or more by a double.
    INTEGRAL_DOUBLE_MAP_KEY(
        "d > 1.0 && d < 9223372036854775808.0 && dyn_int_map[d] == 1", "d = [1-9]"),
    // An infinite double has no truncation, and the comparisons never need one.
    INFINITE_DOUBLE_ABOVE_INT(
        "x < d && d > 1.7976931348623157e308", "d = double\\(\"Infinity\"\\)"),
    STRUCT_LITERAL_MAP_NULL_PRUNED_PRESERVES_NON_NULL_ENTRY(
        "TestAllTypes{map_bool_int64_wrapper: {true: null, false: x}}.map_bool_int64_wrapper"
            + " == {false: 1}",
        "x = 1"),
    STRUCT_CONCRETE_REPEATED_PAST_LIMIT(
        "TestAllTypes{repeated_int64: int_list} == TestAllTypes{repeated_int64: [1, 2, 3, 4, 5,"
            + " 6]}"),
    STRUCT_CONCRETE_MAP_PAST_LIMIT(
        "TestAllTypes{map_string_int64: string_int_map} == TestAllTypes{map_string_int64: {'a':"
            + " 1, 'b': 2, 'c': 3, 'd': 4, 'e': 5, 'f': 6}}"),
    SELECTED_FLOAT_NAN(
        "test_all_types.single_float != test_all_types.single_float", "test_all_types = "),
    EXACT_LONG_CONTAINER_EQ(
        "size(test_all_types.repeated_int32) == 6 && size(int_list) == 6"
            + " && test_all_types.repeated_int32 != [1, 2, 3, 4, 5]"
            + " && int_list == [1, 2, 3, 4, 5, 6]"
            + " && TestAllTypes{repeated_int32: [1, 2, 3, 4, 5, 6]}.repeated_int32"
            + " == [1, 2, 3, 4, 5, 6]"
            + " && test_all_types.repeated_int64 == [0, 0, 0, 0, 0, 1]"
            + " && test_all_types.map_string_int64 == {'a': 1, 'b': 2, 'c': 3, 'd': 4, 'e': 5,"
            + " 'f': 6}"),
    HAS_LONG_REPEATED_INT32_NO_TRUNCATED_RULE(
        "has(test_all_types.repeated_int32)"
            + " && test_all_types == TestAllTypes{repeated_int32: [1, 2, 3, 4, 5, 6]}"
            + " && int_list == [1, 2, 3, 4, 5, 6]"),
    JSON_STRUCT_INT_CONVERSION(
        "TestAllTypes{single_struct: string_int_map}.single_struct"
            + " == {'a': 1.0, 'b': 2.0, 'c': 3.0, 'd': 4.0, 'e': 5.0}",
        "string_int_map = "),
    JSON_LIST_INT_CONVERSION(
        "size(int_list) == 5 && int_list.all(n, n >= 0 && n <= 10)"
            + " && TestAllTypes{list_value: int_list}.list_value.all(v, v > 5.0)",
        "int_list = "),
    JSON_REPEATED_AND_LIST_INT_CONVERSION(
        "TestAllTypes{list_value: int_list}.list_value == [1.0, 2.0, 3.0, 4.0, 5.0]"
            + " && TestAllTypes{repeated_value: int_list_2}.repeated_value =="
            + " [11.0, 12.0, 13.0, 14.0, 15.0]",
        "int_list = \\[1, 2, 3, 4, 5\\]",
        "int_list_2 = \\[11, 12, 13, 14, 15\\]"),
    JSON_ZERO_INT_IS_POSITIVE_ZERO(
        "x == 0 && 1.0 / dyn(TestAllTypes{single_value: x}.single_value) == 1.0 / 0.0", "x = 0"),
    ;

    private final String expr;
    private final ImmutableList<String> expectedFragments;

    private IsSatisfiableTestCase(String expr, String... expectedFragments) {
      this.expr = expr;
      this.expectedFragments = ImmutableList.copyOf(expectedFragments);
    }
  }

  @Test
  public void isSatisfiable_success(@TestParameter IsSatisfiableTestCase testCase)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(testCase.expr).getAst();

    CelVerificationResult result = VERIFIER.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
    for (String fragment : testCase.expectedFragments) {
      assertThat(result.message()).containsMatch(fragment);
    }
  }

  @Test
  public void isSatisfiable_withVariable_returnsSatisfyingModel() throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile("x > 5").getAst();

    CelVerificationResult result = VERIFIER.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
    assertThat(result.message()).contains("Condition is satisfiable.");
    assertThat(result.message()).contains("Satisfying input:");
    assertThat(result.message()).containsMatch("x = (?:[6-9]|[1-9]\\d+)");
  }

  private enum WitnessTestCase {
    INT_MIN("x == -9223372036854775808", "x", "-9223372036854775808"),
    INT_MAX("x == 9223372036854775807", "x", "9223372036854775807"),
    UINT_MAX("u == 18446744073709551615u", "u", "18446744073709551615u"),
    SUBNORMAL_DOUBLE("d == 4.9e-324", "d", "4.9E-324"),
    POSITIVE_INFINITY("d > 1.7976931348623157e308", "d", "double(\"Infinity\")"),
    NEGATIVE_INFINITY("d < -1.7976931348623157e308", "d", "double(\"-Infinity\")"),
    BOOL("a", "a", "true"),
    UNICODE_STRING("string_var == 'é'", "string_var", "\"é\""),
    ESCAPED_STRING("string_var == '\"\\\\\\n\\x01'", "string_var", "\"\\\"\\\\\\u000a\\u0001\""),
    ESCAPED_BYTES("by == b'a\\x01\"'", "by", "b\"a\\x01\\\"\""),
    DEL_BYTES("by == b'\\x7f'", "by", "b\"\\x7f\""),
    C1_CONTROL_STRING("string_var == '\\u0085'", "string_var", "\"\\u0085\""),
    MIN_TIMESTAMP("ts == timestamp(-62135596800)", "ts", "timestamp(\"0001-01-01T00:00:00Z\")"),
    MAX_TIMESTAMP(
        "ts == google.protobuf.Timestamp{seconds: 253402300799, nanos: 999999999}",
        "ts",
        "timestamp(\"9999-12-31T23:59:59.999999999Z\")"),
    SUBSECOND_TIMESTAMP(
        "ts == google.protobuf.Timestamp{seconds: -1, nanos: 500}",
        "ts",
        "timestamp(\"1969-12-31T23:59:59.000000500Z\")"),
    DURATION("timestamp(100) - timestamp(50) == dur", "dur", "duration(\"50s\")"),
    SUBSECOND_DURATION(
        "dur == google.protobuf.Duration{seconds: -1, nanos: -500}",
        "dur",
        "duration(\"-1.000000500s\")"),
    NEGATIVE_SUBSECOND_DURATION(
        "dur == google.protobuf.Duration{nanos: -500}", "dur", "duration(\"-0.000000500s\")"),
    MIN_DURATION(
        "dur == google.protobuf.Duration{seconds: -315576000000, nanos: -999999999}",
        "dur",
        "duration(\"-315576000000.999999999s\")"),
    MAX_DURATION(
        "dur == google.protobuf.Duration{seconds: 315576000000, nanos: 999999999}",
        "dur",
        "duration(\"315576000000.999999999s\")"),
    NULL("dyn_var == null", "dyn_var", "null"),
    EMPTY_LIST("int_list == []", "int_list", "[]"),
    LIST_WITH_NULL("dyn_list == [true, null]", "dyn_list", "[true, null]"),
    MAP("string_int_map == {'a': 1}", "string_int_map", "{\"a\": 1}"),
    OPTIONAL("opt_var == optional.of(1)", "opt_var", "optional.of(1)"),
    OPTIONAL_NONE("opt_var == optional.none()", "opt_var", "optional.none()");

    private final String expr;
    private final String variableName;
    private final String expectedDisplayValue;

    WitnessTestCase(String expr, String variableName, String expectedDisplayValue) {
      this.expr = expr;
      this.variableName = variableName;
      this.expectedDisplayValue = expectedDisplayValue;
    }
  }

  @Test
  public void isSatisfiable_witnessValueSatisfiesExpressionAndDisplayRoundTrips(
      @TestParameter WitnessTestCase testCase) throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(testCase.expr).getAst();

    CelVerificationResult result = VERIFIER.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
    CelWitness.Variable variable = result.witness().get().variables().get(testCase.variableName);
    assertThat(variable.displayValue()).isEqualTo(testCase.expectedDisplayValue);
    ImmutableMap<String, Object> input =
        ImmutableMap.of(testCase.variableName, variable.value().get());
    assertThat(CEL.createProgram(ast).eval(input)).isEqualTo(true);
    CelAbstractSyntaxTree displayRoundTrip =
        CEL.compile(testCase.variableName + " == " + variable.displayValue()).getAst();
    assertThat(CEL.createProgram(displayRoundTrip).eval(input)).isEqualTo(true);
  }

  private enum InexactWitnessTestCase {
    SURROGATE_STRING(
        "size(string_var) == 1 && string_var > '\\ud7ff' && string_var < '\\ue000'", "string_var"),
    NON_ASCII_BYTES("by == b'\\xc3\\xa9'", "by"),
    LIST_PAST_UNROLL_LIMIT("size(int_list) == 6", "int_list"),
    MAP_PAST_UNROLL_LIMIT("size(string_int_map) == 6", "string_int_map"),
    LIST_WITH_INEXACT_ELEMENT("dyn_list == [b'\\xc3\\xa9']", "dyn_list"),
    MAP_WITH_INEXACT_KEY("b'\\xc3\\xa9' in dyn_int_map", "dyn_int_map"),
    MAP_WITH_INEXACT_VALUE("string_dyn_map == {'a': b'\\xc3\\xa9'}", "string_dyn_map"),
    OPTIONAL_WITH_INEXACT_VALUE("opt_dyn_var == optional.of(b'\\xc3\\xa9')", "opt_dyn_var"),
    TYPE_VALUE("type_var == int", "type_var");

    private final String expr;
    private final String variableName;

    InexactWitnessTestCase(String expr, String variableName) {
      this.expr = expr;
      this.variableName = variableName;
    }
  }

  @Test
  public void isSatisfiable_noExactRuntimeValue_witnessValueEmpty(
      @TestParameter InexactWitnessTestCase testCase) throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(testCase.expr).getAst();

    CelVerificationResult result = VERIFIER.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
    assertThat(result.witness().get().variables().get(testCase.variableName).value()).isEmpty();
  }

  // A map value in the model, as its key sequence and its present keys.
  private enum InexactMapTestCase {
    DUPLICATE_KEY(ImmutableList.of("a", "a"), ImmutableList.of("a")),
    ABSENT_KEY(ImmutableList.of("a", "b"), ImmutableList.of("a")),
    PRESENT_KEY_NOT_IN_SEQUENCE(ImmutableList.of(), ImmutableList.of("a")),
    // Entries past the unroll limit (5) may violate the declared type.
    PAST_UNROLL_LIMIT(
        ImmutableList.of("a", "b", "c", "d", "e", "f"),
        ImmutableList.of("a", "b", "c", "d", "e", "f"));

    private final ImmutableList<String> keySequence;
    private final ImmutableList<String> presentKeys;

    InexactMapTestCase(ImmutableList<String> keySequence, ImmutableList<String> presentKeys) {
      this.keySequence = keySequence;
      this.presentKeys = presentKeys;
    }
  }

  @Test
  @SuppressWarnings({"unchecked", "rawtypes"}) // Z3 Java API uses raw types.
  public void generateWitness_mapWithoutExactValue_valueEmpty(
      @TestParameter InexactMapTestCase testCase) {
    CelWitness.Variable variable =
        generateWitness(
            "map",
            (typeSystem, map) -> {
              Context ctx = typeSystem.ctx();
              Expr<?> mapRef = typeSystem.getMapRef(map);
              List<BoolExpr> constraints = new ArrayList<>();
              constraints.add(typeSystem.isMap(map));
              constraints.add(
                  ctx.mkEq(typeSystem.getMapLen(mapRef), ctx.mkInt(testCase.keySequence.size())));
              for (int i = 0; i < testCase.keySequence.size(); i++) {
                constraints.add(
                    ctx.mkEq(
                        typeSystem.getMapKey(mapRef, i),
                        typeSystem.mkString(testCase.keySequence.get(i))));
              }
              ArrayExpr presence = ctx.mkConstArray(typeSystem.celValueSort(), ctx.mkFalse());
              for (String key : testCase.presentKeys) {
                presence = ctx.mkStore(presence, (Expr) typeSystem.mkString(key), ctx.mkTrue());
              }
              constraints.add(ctx.mkEq(typeSystem.getMapPresence(mapRef), presence));
              return ctx.mkAnd(constraints.toArray(new BoolExpr[0]));
            });

    assertThat(variable.value()).isEmpty();
  }

  @Test
  @TestParameters({
    "{name: 'int', expectedDisplay: 'int'}",
    "{name: 'google.protobuf.Timestamp', expectedDisplay: 'google.protobuf.Timestamp'}",
    "{name: '', expectedDisplay: '<type \"\">'}",
    "{name: 'a b', expectedDisplay: '<type \"a b\">'}",
  })
  public void generate_typeValue_displaysNameOrQuotesIt(String name, String expectedDisplay) {
    CelWitness.Variable variable =
        generateWitness("t", (typeSystem, t) -> typeSystem.ctx().mkEq(t, typeSystem.mkType(name)));

    assertThat(variable.displayValue()).isEqualTo(expectedDisplay);
  }

  @Test
  public void isSatisfiable_typeExcludingAllKnownTypes_remainsSatisfiable() throws Exception {
    Cel cel =
        CelFactory.plannerCelBuilder()
            .addCompilerLibraries(CelOptionalLibrary.INSTANCE)
            .addRuntimeLibraries(CelOptionalLibrary.INSTANCE)
            .addFileTypes(StandaloneGlobalEnum.getDescriptor().getFile())
            .addMessageTypes(
                TestAllTypes.getDescriptor()
                    .findFieldByName("single_int64_wrapper")
                    .getMessageType())
            .addVar("type_var", TypeType.create(SimpleType.DYN))
            .build();
    CelAbstractSyntaxTree ast =
        cel.compile(IsSatisfiableTestCase.TYPE_VALUE_OF_DECLARED_TYPE.expr).getAst();

    CelVerificationResult result = checkedVerifier(cel).build().isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
    assertThat(result.message()).doesNotContain("StandaloneGlobalEnum");
    assertThat(result.message()).doesNotContain("google.protobuf.");
  }

  @Test
  public void isSatisfiable_unknownOptionalEmptyDynListField_returnsViolated() throws Exception {
    CelVerifier verifier = checkedVerifier(CEL).addUnknownIdentifier("opt_dyn_var").build();
    CelAbstractSyntaxTree ast =
        CEL.compile(
                "TestAllTypes{?list_value: opt_dyn_var} == TestAllTypes{single_int64: 1}"
                    + " && (dyn_var.exists(e, e == 1) || true)")
            .getAst();

    CelVerificationResult result = verifier.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VIOLATED);
  }

  @Test
  public void build_protoMessageWithoutDescriptor_throws() {
    CelVerifierBuilder withoutDescriptors = CelVerifierFactory.newVerifier(CEL_WITHOUT_DESCRIPTORS);

    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, withoutDescriptors::build);

    assertThat(e)
        .hasMessageThat()
        .contains(
            "Missing descriptors for protobuf message types:"
                + " cel.expr.conformance.proto3.NestedTestAllTypes,"
                + " cel.expr.conformance.proto3.TestAllTypes,"
                + " cel.expr.conformance.proto3.TestAllTypes.NestedMessage.");
    assertThat(e).hasMessageThat().contains("setTypeProvider");
  }

  @Test
  public void build_partialProtoDescriptors_throwsOnlyMissingType() {
    CelVerifierBuilder partialDescriptors =
        CelVerifierFactory.newVerifier(
            CelFactory.plannerCelBuilder()
                .addMessageTypes(TestAllTypes.getDescriptor())
                .setTypeProvider(
                    ProtoMessageTypeProvider.newBuilder()
                        .addDescriptors(
                            ImmutableList.of(
                                TestAllTypes.getDescriptor(),
                                dev.cel.expr.conformance.proto2.TestAllTypes.getDescriptor()))
                        .build())
                .build());

    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, partialDescriptors::build);

    assertThat(e).hasMessageThat().contains("cel.expr.conformance.proto2.");
    assertThat(e).hasMessageThat().doesNotContain("cel.expr.conformance.proto3.");
  }

  @Test
  public void isAlwaysTrue_lazyProtoTypeProviderWithoutDescriptor_throws() throws Exception {
    @Immutable
    final class LazyTypeProvider implements CelTypeProvider {
      @Override
      public ImmutableList<CelType> types() {
        return ImmutableList.of();
      }

      @Override
      public Optional<CelType> findType(String typeName) {
        return TYPE_PROVIDER.findType(typeName);
      }
    }

    CelVerifier verifier =
        CelVerifierFactory.newVerifier(
                CelFactory.plannerCelBuilder().setTypeProvider(new LazyTypeProvider()).build())
            .build();
    CelAbstractSyntaxTree ast =
        CEL.compile("has(TestAllTypes{single_bool: true}.single_bool)").getAst();

    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> verifier.isAlwaysTrue(ast));

    assertThat(e)
        .hasMessageThat()
        .contains(
            "Missing descriptors for protobuf message types:"
                + " cel.expr.conformance.proto3.TestAllTypes.");
  }

  @Test
  @TestParameters({
    "{exprA: 'a && zero(x) == zero(x)', exprB: 'a'}",
    "{exprA: 'a', exprB: 'a && zero(x) == zero(x)'}",
  })
  public void verifyEquivalence_mixedApproximateAndExactUnknown_omitsUnknownOriginSource(
      String exprA, String exprB) throws Exception {
    CelVerifier verifier =
        CelVerifierFactory.newVerifier(ZERO_CEL).addUnknownIdentifier("a").build();
    CelAbstractSyntaxTree astA = ZERO_CEL.compile(exprA).getAst();
    CelAbstractSyntaxTree astB = ZERO_CEL.compile(exprB).getAst();

    CelVerificationResult result = verifier.verifyEquivalence(astA, astB);

    assertInconclusive(
        result, /* candidate= */ "a divergence", /* expectedSources= */ "calls to `zero`");
  }

  @Test
  public void isSatisfiable_customStructSchemaKeys_doNotCollideAcrossTypes() throws Exception {
    Cel cel =
        celWithTypes(
            StructType.create(
                "custom.Msg", ImmutableSet.of("a.b"), field -> Optional.of(SimpleType.BOOL)),
            StructType.create(
                "custom.Msg.a", ImmutableSet.of("b"), field -> Optional.of(SimpleType.BOOL)));
    CelAbstractSyntaxTree ast =
        cel.compile(
                "(custom.Msg{`a.b`: false} == custom.Msg{})"
                    + " && !(custom.Msg.a{b: false} == custom.Msg.a{})")
            .getAst();

    CelVerificationResult result = CelVerifierFactory.newVerifier(cel).build().isSatisfiable(ast);

    assertInconclusive(
        result,
        /* candidate= */ "a satisfying input",
        /* expectedSources= */ "field presence of struct types");
  }

  private static Cel nonProtoStructCel() {
    ImmutableMap<String, CelType> fields =
        ImmutableMap.<String, CelType>builder()
            .put("f", SimpleType.DYN)
            .put("a", SimpleType.ANY)
            .put("xs", ListType.create(SimpleType.DYN))
            .put("ms", MapType.create(SimpleType.STRING, SimpleType.DYN))
            .put("xss", ListType.create(ListType.create(SimpleType.DYN)))
            .put("sub", StructTypeReference.create("custom.Msg"))
            .put("ts", SimpleType.TIMESTAMP)
            .put("xs_ts", ListType.create(SimpleType.TIMESTAMP))
            .buildOrThrow();
    CelType customStruct =
        StructType.create("custom.Msg", fields.keySet(), f -> Optional.ofNullable(fields.get(f)));
    return celWithTypes(customStruct)
        .toCelBuilder()
        .addMessageTypes(
            CEL.getDescriptorPool().findDescriptor("google.protobuf.Empty").get(),
            CEL.getDescriptorPool().findDescriptor("google.protobuf.FieldMask").get())
        .addCompilerLibraries(CelOptionalLibrary.INSTANCE, CelExtensions.bindings())
        .addRuntimeLibraries(CelOptionalLibrary.INSTANCE)
        .addVar("int_list", ListType.create(SimpleType.INT))
        .addVar("bool_list", ListType.create(SimpleType.BOOL))
        .addVar("string_string_map", MapType.create(SimpleType.STRING, SimpleType.STRING))
        .addVar("dyn_list", ListType.create(SimpleType.DYN))
        .addVar("dyn_var", SimpleType.DYN)
        .addVar("opt_bool_list", OptionalType.create(ListType.create(SimpleType.BOOL)))
        .addVar("flag1", SimpleType.BOOL)
        .addVar("flag2", SimpleType.BOOL)
        .build();
  }

  @Test
  public void isAlwaysTrue_nonProtoStructDynFields_keepValues(
      @TestParameter({
            "cel.bind(m, custom.Msg{f: 1}, !has(m.f) || type(m.f) == int)",
            "cel.bind(m, custom.Msg{f: b'x'}, !has(m.f) || m.f == b'x')",
            "type(custom.Msg{f: custom.Msg{}}) == custom.Msg",
            "cel.bind(m, custom.Msg{f: google.protobuf.FieldMask{paths: ['a_b']}}, !has(m.f)"
                + " || m.f == google.protobuf.FieldMask{paths: ['a_b']})",
            "cel.bind(m, custom.Msg{a: [1]}, !has(m.a) || type(m.a[0]) == int)",
            "type(custom.Msg{a: [custom.Msg{}]}) == custom.Msg",
            "type(custom.Msg{xs: [1]}.xs[0]) == int",
            "custom.Msg{xs: [b'x']}.xs == [b'x']",
            "has(custom.Msg{xs: [custom.Msg{}]}.xs)",
            "type(custom.Msg{ms: {'a': 1}}.ms['a']) == int",
            "has(custom.Msg{ms: {'a': custom.Msg{}}}.ms)",
            "size(dyn_list) == 1 && dyn_list[0] == [1] && type(dyn_list[0][0]) == int"
                + " ? type(custom.Msg{xss: dyn_list}.xss[0][0]) == int : true",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = NON_PROTO_STRUCT_CEL.compile(expr).getAst();

    assertExact(NON_PROTO_STRUCT_VERIFIER.isAlwaysTrue(ast), VerificationStatus.VERIFIED);
  }

  @Test
  public void isSatisfiable_nonProtoStructDynListSizePastUnrollLimit_violated() throws Exception {
    CelAbstractSyntaxTree ast =
        NON_PROTO_STRUCT_CEL
            .compile("size(dyn_list) == 6 && size(custom.Msg{xs: dyn_list}.xs) != 6")
            .getAst();

    assertExact(NON_PROTO_STRUCT_VERIFIER.isSatisfiable(ast), VerificationStatus.VIOLATED);
  }

  @Test
  @TestParameters({
    "{isMap: false, expr: 'custom.Msg{v: [[[[dyn(1)]]]]}.v[0][0][0][0] == 1'}",
    "{isMap: true, expr: \"custom.Msg{v: {'a': {'b': {'c': {'d': dyn(1)}}}}}"
        + ".v['a']['b']['c']['d'] == 1\"}",
  })
  public void isAlwaysTrue_nonProtoStructDeeplyNestedContainer_verified(boolean isMap, String expr)
      throws Exception {
    CelType nested = SimpleType.INT;
    for (int i = 0; i < 4; i++) {
      nested = isMap ? MapType.create(SimpleType.STRING, nested) : ListType.create(nested);
    }
    CelType fieldType = nested;
    Cel cel =
        celWithTypes(
            StructType.create("custom.Msg", ImmutableSet.of("v"), field -> Optional.of(fieldType)));
    CelAbstractSyntaxTree ast = cel.compile(expr).getAst();

    assertExact(
        CelVerifierFactory.newVerifier(cel).build().isAlwaysTrue(ast), VerificationStatus.VERIFIED);
  }

  @Test
  public void isAlwaysTrue_nonProtoStructDynAndListInvalidField_violated(
      @TestParameter({
            "has(custom.Msg{xs: dyn(1)}.xs)",
            "has(custom.Msg{ms: dyn({1: 'a'})}.ms)",
            "has(custom.Msg{xs_ts: [dyn(null)]}.xs_ts)",
            "custom.Msg{xs_ts: [dyn(null)]}.xs_ts == []",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = NON_PROTO_STRUCT_CEL.compile(expr).getAst();

    assertExact(NON_PROTO_STRUCT_VERIFIER.isAlwaysTrue(ast), VerificationStatus.VIOLATED);
  }

  @Test
  public void isAlwaysTrue_nonProtoStructTruncatedContainer_inconclusive(
      @TestParameter({
            "custom.Msg{xs: bool_list} != custom.Msg{xs: [true, true, true, true, true, 'x']}",
            "custom.Msg{f: bool_list} != custom.Msg{f: [true, true, true, true, true, 'x']}",
            "custom.Msg{a: bool_list} != custom.Msg{a: [true, true, true, true, true, 'x']}",
            "custom.Msg{f: [bool_list]} != custom.Msg{f: [[true, true, true, true, true, 'x']]}",
            "custom.Msg{a: [bool_list]} != custom.Msg{a: [[true, true, true, true, true, 'x']]}",
            "custom.Msg{f: bool_list + []} != custom.Msg{f: [true, true, true, true, true, 'x']}",
            "custom.Msg{?f: optional.of(bool_list)} != custom.Msg{f: [true, true, true, true, true,"
                + " 'x']}",
            "custom.Msg{?f: opt_bool_list} != custom.Msg{?f: optional.of([true, true, true, true,"
                + " true, 'x'])}",
            "custom.Msg{f: flag1 ? dyn(bool_list) : dyn(1)} != custom.Msg{f: flag2 ? dyn([true,"
                + " true, true, true, true, 'x']) : dyn(2)}",
            "custom.Msg{ms: string_string_map} != custom.Msg{ms: {'a': '1', 'b': '2', 'c': '3',"
                + " 'd': '4', 'e': '5', 'f': 1}}",
            "custom.Msg{f: string_string_map} != custom.Msg{f: {'a': '1', 'b': '2', 'c': '3',"
                + " 'd': '4', 'e': '5', 'f': 1}}",
            "custom.Msg{f: opt_bool_list} != custom.Msg{f: {'k': [true, true, true, true, true,"
                + " 'x']}.?k}",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = NON_PROTO_STRUCT_CEL.compile(expr).getAst();

    assertThat(NON_PROTO_STRUCT_VERIFIER.isAlwaysTrue(ast).status())
        .isEqualTo(VerificationStatus.INCONCLUSIVE);
  }

  @Test
  public void isSatisfiable_emptyInDynamicMessageSelect_inconclusive() throws Exception {
    CelAbstractSyntaxTree ast =
        NON_PROTO_STRUCT_CEL
            .compile(
                "type(dyn_var) == custom.Msg && dyn_var.?a.hasValue()"
                    + " && type(dyn_var.?a.value()) == google.protobuf.Empty")
            .getAst();

    assertInconclusive(
        NON_PROTO_STRUCT_VERIFIER.isSatisfiable(ast),
        /* candidate= */ "a satisfying input",
        /* expectedSources= */ "whether google.protobuf.Empty converts to {}");
  }

  @Test
  public void isAlwaysTrue_nonProtoStructListPastLimit_verified(
      @TestParameter({"int_list", "dyn_list"}) String list) throws Exception {
    CelAbstractSyntaxTree ast =
        NON_PROTO_STRUCT_CEL
            .compile(String.format("size(%1$s) == 6 ? has(custom.Msg{xs: %1$s}.xs) : true", list))
            .getAst();

    assertExact(NON_PROTO_STRUCT_VERIFIER.isAlwaysTrue(ast), VerificationStatus.VERIFIED);
  }

  @Test
  public void isSatisfiable_customStructAbsentOptionalEntry_skipsPresenceApproximation()
      throws Exception {
    CelAbstractSyntaxTree ast =
        CEL_WITH_CUSTOM_MSG
            .compile("custom.Msg{?bool_f: optional.none()} == custom.Msg{} && int(string_var) == 5")
            .getAst();

    CelVerificationResult result =
        CelVerifierFactory.newVerifier(CEL_WITH_CUSTOM_MSG).build().isSatisfiable(ast);

    assertInconclusive(
        result, /* candidate= */ "a satisfying input", /* expectedSources= */ "calls to `int`");
  }

  @Test
  public void isAlwaysTrue_customStructInProtoEnv_returnsVerified(
      @TestParameter({
            "custom.Msg{bool_f: true} == custom.Msg{bool_f: true}",
            "custom.Msg{bool_f: false} == custom.Msg{bool_f: false}",
            "has(custom.Msg{bool_f: true}.bool_f)",
            "cel.bind(m, custom.Msg{dyn_f: b'a'}, has(m.dyn_f) ? m.dyn_f == b'a' : true)",
            "cel.bind(m, custom.Msg{dyn_list_f: [b'a']}, has(m.dyn_list_f) ? m.dyn_list_f =="
                + " [b'a'] : true)",
            "cel.bind(m, custom.Msg{dyn_map_f: {'a': b'a'}}, has(m.dyn_map_f) ? m.dyn_map_f =="
                + " {'a': b'a'} : true)",
            "cel.bind(m, custom.Msg{dyn_f: google.protobuf.Empty{}}, has(m.dyn_f) ? m.dyn_f =="
                + " google.protobuf.Empty{} : true)",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL_WITH_CUSTOM_MSG.compile(expr).getAst();

    CelVerificationResult result =
        CelVerifierFactory.newVerifier(CEL_WITH_CUSTOM_MSG).build().isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void isSatisfiable_customStructDynListPreserved_returnsViolated() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL_WITH_CUSTOM_MSG
            .compile("cel.bind(m, custom.Msg{dyn_f: [b'a']}, has(m.dyn_f) && m.dyn_f != [b'a'])")
            .getAst();

    CelVerificationResult result =
        CelVerifierFactory.newVerifier(CEL_WITH_CUSTOM_MSG).build().isSatisfiable(ast);

    assertExact(result, VerificationStatus.VIOLATED);
  }

  @Test
  public void undeclaredStructType_throws(
      @TestParameter({
            "has(TestAllTypes{single_bool: true}.single_bool)",
            "TestAllTypes{} == TestAllTypes{}",
          })
          String expr)
      throws Exception {
    CelVerifier verifier =
        CelVerifierFactory.newVerifier(CelFactory.plannerCelBuilder().build()).build();
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    IllegalArgumentException isAlwaysTrueError =
        assertThrows(IllegalArgumentException.class, () -> verifier.isAlwaysTrue(ast));
    IllegalArgumentException verifyEquivalenceError =
        assertThrows(IllegalArgumentException.class, () -> verifier.verifyEquivalence(ast, ast));

    String expectedMessage =
        "Struct type cel.expr.conformance.proto3.TestAllTypes is not declared by the type"
            + " provider. Add it to the verifier's Cel environment.";
    assertThat(isAlwaysTrueError).hasMessageThat().isEqualTo(expectedMessage);
    assertThat(verifyEquivalenceError).hasMessageThat().isEqualTo(expectedMessage);
  }

  @Test
  public void isAlwaysTrue_undeclaredNestedStructType_throws() throws Exception {
    StructType outerType =
        StructType.create(
            "custom.Outer",
            ImmutableSet.of("nested"),
            f ->
                Optional.of(
                    StructTypeReference.create("cel.expr.conformance.proto3.TestAllTypes")));
    Cel compileCel =
        CEL.toCelBuilder()
            .setTypeProvider(
                new CelTypeProvider.CombinedCelTypeProvider(
                    ImmutableList.of(CEL.getTypeProvider(), new SingleTypeProvider(outerType))))
            .build();
    CelAbstractSyntaxTree ast =
        compileCel.compile("has(custom.Outer{nested: TestAllTypes{}}.nested)").getAst();
    CelVerifier verifier = CelVerifierFactory.newVerifier(celWithTypes(outerType)).build();

    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> verifier.isAlwaysTrue(ast));

    assertThat(e)
        .hasMessageThat()
        .isEqualTo(
            "Struct type cel.expr.conformance.proto3.TestAllTypes is not declared by the type"
                + " provider. Add it to the verifier's Cel environment.");
  }

  @Test
  public void isAlwaysTrue_undeclaredField_throws() throws Exception {
    CelVerifier verifier =
        CelVerifierFactory.newVerifier(
                celWithTypes(
                    StructType.create(
                        "cel.expr.conformance.proto3.TestAllTypes",
                        ImmutableSet.of("single_bool"),
                        field -> Optional.of(SimpleType.BOOL))))
            .build();
    CelAbstractSyntaxTree ast =
        CEL.compile("has(TestAllTypes{single_int64: 1}.single_int64)").getAst();

    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> verifier.isAlwaysTrue(ast));

    assertThat(e)
        .hasMessageThat()
        .isEqualTo(
            "Field single_int64 is not declared by struct type"
                + " cel.expr.conformance.proto3.TestAllTypes. Declare the verifier with the same"
                + " struct type as the compiler.");
  }

  @Test
  public void isAlwaysTrue_customStructUnmodeledPresence_inconclusive(
      @TestParameter({
            "!has(custom.Msg{bool_f: false}.bool_f)",
            "custom.Msg{bool_f: false} == custom.Msg{}",
            "custom.Msg{dyn_f: 1} == custom.Msg{dyn_f: 1}",
            "has(custom.Msg{dyn_f: 0}.dyn_f)",
            "has(custom.Msg{dyn_f: dyn(null)}.dyn_f)",
            "has(custom.Msg{msg_f: null}.msg_f)",
            "!has(custom.Msg{msg_f: null}.msg_f)",
            "has(custom.Msg{msg_f: null}.msg_f) || !has(custom.Msg{msg_f: null}.msg_f)",
            "has(custom.Msg{msg_f: null}.msg_f) == has(custom.Msg{msg_f: custom.Msg{}}.msg_f)",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL_WITH_CUSTOM_MSG.compile(expr).getAst();

    CelVerificationResult result =
        CelVerifierFactory.newVerifier(CEL_WITH_CUSTOM_MSG).build().isAlwaysTrue(ast);

    assertInconclusive(
        result,
        /* candidate= */ "a counterexample",
        /* expectedSources= */ "field presence of struct types");
  }

  @Test
  public void isSatisfiable_customStructUnmodeledPresence_inconclusive() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL_WITH_CUSTOM_MSG.compile("has(custom.Msg{bool_f: false}.bool_f)").getAst();

    CelVerificationResult result =
        CelVerifierFactory.newVerifier(CEL_WITH_CUSTOM_MSG).build().isSatisfiable(ast);

    assertInconclusive(
        result,
        /* candidate= */ "a satisfying input",
        /* expectedSources= */ "field presence of struct types");
  }

  @Test
  public void isSatisfiable_customStructNonDefaultScalar_returnsVerified() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL_WITH_CUSTOM_MSG.compile("has(custom.Msg{bool_f: x > 0}.bool_f)").getAst();

    CelVerificationResult result =
        CelVerifierFactory.newVerifier(CEL_WITH_CUSTOM_MSG).build().isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
    Long witnessX =
        result
            .witness()
            .flatMap(w -> Optional.ofNullable(w.variables().get("x")))
            .flatMap(CelWitness.Variable::value)
            .filter(Long.class::isInstance)
            .map(Long.class::cast)
            .orElse(0L);
    assertThat(witnessX).isGreaterThan(0L);
  }

  private enum CompilerOnlyCelConfig {
    PLANNER_LEGACY(
        CelFactory.plannerCelBuilder()
            .setOptions(CelOptions.LEGACY)
            .addMessageTypes(TestAllTypes.getDescriptor())),
    @SuppressWarnings("deprecation") // Explicitly covers compiler-only legacy CelValue config.
    STANDARD_CEL_VALUE(
        CelFactory.standardCelBuilder()
            .setOptions(CelOptions.newBuilder().enableCelValue(true).build())
            .addMessageTypes(TestAllTypes.getDescriptor()));

    private final Cel cel;

    CompilerOnlyCelConfig(CelBuilder builder) {
      this.cel =
          builder
              .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
              .setContainer(CelContainer.ofName("cel.expr.conformance.proto3"))
              .addVar("x", SimpleType.INT)
              .build();
    }
  }

  @Test
  public void isAlwaysTrue_compilerOnlyCelConfigs_returnsVerified(
      @TestParameter CompilerOnlyCelConfig config) throws Exception {
    CelAbstractSyntaxTree ast =
        config
            .cel
            .compile(
                "(x > 0 || x <= 0) && has(TestAllTypes{oneof_bool: false}.oneof_bool)"
                    + " && TestAllTypes{single_int64: 1}.single_int64 == 1")
            .getAst();

    CelVerificationResult result =
        CelVerifierFactory.newVerifier(config.cel).build().isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  @TestParameters({
    "{expr: 'has(TestAllTypes{single_sint64: 0}.single_sint64)', expected: VERIFIED}",
    "{expr: 'TestAllTypes{single_sint64: 0} != TestAllTypes{}', expected: VERIFIED}",
    "{expr: 'has(TestAllTypes{single_bool: false}.single_bool)', expected: VERIFIED}",
    "{expr: 'has(TestAllTypes{standalone_enum: 0}.standalone_enum)', expected: VERIFIED}",
    "{expr: 'TestAllTypes{`cel.expr.conformance.proto2.int32_ext`: 0} != TestAllTypes{}',"
        + " expected: VERIFIED}",
    "{expr: 'TestAllTypes{`cel.expr.conformance.proto2.repeated_test_all_types`: [TestAllTypes{},"
        + " null]}.`cel.expr.conformance.proto2.repeated_test_all_types` == [TestAllTypes{}] &&"
        + " TestAllTypes{`cel.expr.conformance.proto2.repeated_test_all_types`: [null]} =="
        + " TestAllTypes{}', expected: VERIFIED}",
    "{expr: 'dyn_var != 1 ||"
        + " has(TestAllTypes{`cel.expr.conformance.proto2.repeated_test_all_types`:"
        + " [dyn_var]}.`cel.expr.conformance.proto2.repeated_test_all_types`)', expected:"
        + " VIOLATED}",
    "{expr: 'TestAllTypes{standalone_enum: 1}.standalone_enum == 1"
        + " && (x in [0, 1, 2] ? TestAllTypes{standalone_enum: x}.standalone_enum == x : true)"
        + " && TestAllTypes{repeated_nested_enum: [0, 1, 2]}.repeated_nested_enum == [0, 1, 2]"
        + " && TestAllTypes{map_bool_enum: {true: 1}}.map_bool_enum == {true: 1}"
        + " && TestAllTypes{null_value: 0}.null_value == 0"
        + " && test_all_types.standalone_enum != 2147483648', expected: VERIFIED}",
    "{expr: 'TestAllTypes{`cel.expr.conformance.proto2.int32_ext`: 2147483647}"
        + ".`cel.expr.conformance.proto2.int32_ext` == 2147483647"
        + " && TestAllTypes{`cel.expr.conformance.proto2.nested_enum_ext`: 1}"
        + ".`cel.expr.conformance.proto2.nested_enum_ext` == 1"
        + " && TestAllTypes{?standalone_enum: optional.none()} == TestAllTypes{}',"
        + " expected: VERIFIED}",
    "{expr: 'has(TestAllTypes{single_float: 1e-100}.single_float)"
        + " && TestAllTypes{single_float: 1e-100}.single_float == 0.0"
        + " && TestAllTypes{standalone_enum: test_all_types.standalone_enum}.standalone_enum"
        + " == test_all_types.standalone_enum', expected: VERIFIED}",
    "{expr: 'TestAllTypes{standalone_enum: 2147483648}.standalone_enum == 2147483648',"
        + " expected: VIOLATED}",
    "{expr: 'TestAllTypes{repeated_nested_enum: [2147483648]}.repeated_nested_enum =="
        + " [2147483648]', expected: VIOLATED}",
    "{expr: 'TestAllTypes{map_bool_enum: {true: 2147483648}}.map_bool_enum == {true: 2147483648}',"
        + " expected: VIOLATED}",
    "{expr: 'TestAllTypes{`cel.expr.conformance.proto2.int32_ext`: 2147483648}"
        + ".`cel.expr.conformance.proto2.int32_ext` == 2147483648', expected: VIOLATED}",
    "{expr: 'TestAllTypes{map_int32_enum: {2147483648: 99}} == TestAllTypes{}',"
        + " expected: VIOLATED}",
  })
  public void isAlwaysTrue_proto2FieldsAndExtensions_isExact(
      String expr, VerificationStatus expected) throws Exception {
    CelAbstractSyntaxTree ast = PROTO2_CEL.compile(expr).getAst();

    CelVerificationResult result = PROTO2_VERIFIER.isAlwaysTrue(ast);

    assertExact(result, expected);
  }

  @Test
  public void isAlwaysTrue_jsonFieldNamesPresenceAndOneof_returnsVerified(
      @TestParameter({
            "has(TestAllTypes{oneofBool: false}.oneofBool)",
            "!has(TestAllTypes{singleBool: false}.singleBool)",
            "TestAllTypes{oneofBool: false, oneofMsg: TestAllTypes.NestedMessage{}}"
                + " == TestAllTypes{oneofMsg: TestAllTypes.NestedMessage{}}",
            "!has(TestAllTypes{singleFloat: 1e-100}.singleFloat)",
            "TestAllTypes{singleFloat: test_all_types.singleFloat}.singleFloat != 0.1",
          })
          String expr)
      throws Exception {
    Cel cel =
        CelFactory.plannerCelBuilder()
            .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
            .setOptions(CelOptions.current().enableJsonFieldNames(true).build())
            .setContainer(CelContainer.ofName("cel.expr.conformance.proto3"))
            .addMessageTypes(
                TestAllTypes.getDescriptor(), TestAllTypes.NestedMessage.getDescriptor())
            .addVar(
                "test_all_types",
                StructTypeReference.create("cel.expr.conformance.proto3.TestAllTypes"))
            .build();
    CelAbstractSyntaxTree ast = cel.compile(expr).getAst();

    CelVerificationResult result = checkedVerifier(cel).build().isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void isSatisfiable_jsonFieldNamesAnyTypeUrl_approximatesUnpack() throws Exception {
    Cel cel =
        CelFactory.plannerCelBuilder()
            .setOptions(CelOptions.current().enableJsonFieldNames(true).build())
            .addMessageTypes(
                CEL.getDescriptorPool().findDescriptor("google.protobuf.Any").get(),
                CEL.getDescriptorPool().findDescriptor("google.protobuf.Int64Value").get())
            .build();
    CelAbstractSyntaxTree ast =
        cel.compile(
                "google.protobuf.Any{typeUrl: 'type.googleapis.com/google.protobuf.Int64Value'} =="
                    + " 0")
            .getAst();

    CelVerificationResult result = CelVerifierFactory.newVerifier(cel).build().isSatisfiable(ast);

    assertInconclusive(
        result,
        /* candidate= */ "a satisfying input",
        /* expectedSources= */ "unpacking google.protobuf.Any literals");
  }

  @Test
  public void isSatisfiable_anyLiteralJsonTypeUrl_returnsVerified() throws Exception {
    Cel cel =
        CEL.toCelBuilder()
            .setOptions(CelOptions.current().enableJsonFieldNames(true).build())
            .build();
    CelAbstractSyntaxTree ast =
        cel.compile(
                "google.protobuf.Any{typeUrl: 'type.googleapis.com/google.protobuf.Int64Value'}"
                    + " == 0")
            .getAst();

    CelVerificationResult result = checkedVerifier(cel).build().isSatisfiable(ast);

    assertRuntimeConfirmed(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void isSatisfiable_runtimeConfirmed(
      @TestParameter({
            "google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Int64Value'} == 0",
            "google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Int64Value',"
                + " value: b'\\x08\\x2a'} == 42",
            "google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Int64Value',"
                + " value: dyn('x'), ?value: optional.none()} == 0",
            "google.protobuf.Any{?type_url:"
                + " optional.of('type.googleapis.com/google.protobuf.Int64Value'), ?value:"
                + " optional.of(b'\\x08\\x2a')} == 42",
            "google.protobuf.Any{type_url: '/google.protobuf.Int64Value'} == 0",
            "TestAllTypes{single_any: google.protobuf.Any{type_url:"
                + " 'type.googleapis.com/google.protobuf.Int64Value', value:"
                + " b'\\x08\\x2a'}}.single_any == 42",
            "type(google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Int64Value',"
                + " value: b'\\x08\\x80\\x01'}) == int && google.protobuf.Any{type_url:"
                + " 'type.googleapis.com/google.protobuf.Int64Value', value: b'\\x08\\x80\\x01'} !="
                + " google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Int64Value',"
                + " value: b'\\x08\\x81\\x01'}",
            "google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Timestamp', value:"
                + " b'\\x08\\x80\\x80\\x80\\x80\\x80\\x10'} > google.protobuf.Timestamp{seconds:"
                + " 253402300799, nanos: 999999999}",
            "TestAllTypes{single_any: google.protobuf.Any{type_url:"
                + " 'type.googleapis.com/google.protobuf.Duration', value:"
                + " b'\\x08\\x80\\x80\\x80\\x80\\x80\\x10'}}.single_any >"
                + " google.protobuf.Duration{seconds: 315576000000, nanos: 999999999}",
            "dyn(TestAllTypes{single_any: google.protobuf.Any{type_url:"
                + " 'type.googleapis.com/google.protobuf.Duration', value:"
                + " b'\\x08\\x80\\x80\\x80\\x80\\x80\\x10'}}).single_any >"
                + " google.protobuf.Duration{seconds: 315576000000, nanos: 999999999}",
            "[google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Duration', value:"
                + " b'\\x08\\x80\\x80\\x80\\x80\\x80\\x10'}, 1][0] >"
                + " google.protobuf.Duration{seconds: 315576000000, nanos: 999999999}",
            "{'a': google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Duration',"
                + " value: b'\\x08\\x80\\x80\\x80\\x80\\x80\\x10'}, 'b': 1}.a >"
                + " google.protobuf.Duration{seconds: 315576000000, nanos: 999999999}",
            "TestAllTypes{single_duration: google.protobuf.Any{type_url:"
                + " 'type.googleapis.com/google.protobuf.Duration', value:"
                + " b'\\x08\\x80\\x80\\x80\\x80\\x80\\x10'}}.single_duration >"
                + " google.protobuf.Duration{seconds: 315576000000, nanos: 999999999}",
            "TestAllTypes{single_timestamp: google.protobuf.Any{type_url:"
                + " 'type.googleapis.com/google.protobuf.Timestamp', value:"
                + " b'\\x08\\x80\\x80\\x80\\x80\\x80\\x10'}}.single_timestamp >"
                + " google.protobuf.Timestamp{seconds: 253402300799, nanos: 999999999}",
            "[duration(google.protobuf.Any{type_url:"
                + " 'type.googleapis.com/google.protobuf.Duration', value:"
                + " b'\\x08\\x80\\x80\\x80\\x80\\x80\\x10'})][0] >"
                + " google.protobuf.Duration{seconds: 315576000000, nanos: 999999999}",
            "[timestamp(google.protobuf.Any{type_url:"
                + " 'type.googleapis.com/google.protobuf.Timestamp', value:"
                + " b'\\x08\\x80\\x80\\x80\\x80\\x80\\x10'})][0] >"
                + " google.protobuf.Timestamp{seconds: 253402300799, nanos: 999999999}",
            "(google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Timestamp', value:"
                + " b'\\x08\\x80\\x80\\x80\\x80\\x80\\x10'} - google.protobuf.Any{type_url:"
                + " 'type.googleapis.com/google.protobuf.Duration', value:"
                + " b'\\x08\\x80\\x80\\x80\\x80\\x80\\x10'}) == timestamp(0)",
            "(google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Duration', value:"
                + " b'\\x08\\x80\\x80\\x80\\x80\\x80\\x10'} - google.protobuf.Any{type_url:"
                + " 'type.googleapis.com/google.protobuf.Duration', value:"
                + " b'\\x08\\x80\\x80\\x80\\x80\\x80\\x10'}) == duration('0s')",
            "TestAllTypes{single_value: google.protobuf.Empty{}}.single_value == {}",
            "TestAllTypes{single_any: google.protobuf.Empty{}}.single_any == {}",
            "dyn_var == {'a': timestamp(1)} && TestAllTypes{single_value: dyn_var}.single_value !="
                + " {'a': timestamp(1)}",
            "dyn_var == [timestamp(1)] && TestAllTypes{single_any: dyn_var}.single_any !="
                + " [timestamp(1)]",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    CelVerificationResult result = VERIFIER.isSatisfiable(ast);

    assertRuntimeConfirmed(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void isSatisfiable_proto2ExtensionWithMapInOtherKeyOrder_isExact() throws Exception {
    CelAbstractSyntaxTree ast =
        PROTO2_CEL
            .compile(
                "x == 0 && (x == 0 ? TestAllTypes{`cel.expr.conformance.proto2.nested_ext`:"
                    + " TestAllTypes{map_string_string: {'a': 'x', 'b': 'y'}}} :"
                    + " TestAllTypes{single_int32: 1}) == (x == 0 ?"
                    + " TestAllTypes{`cel.expr.conformance.proto2.nested_ext`:"
                    + " TestAllTypes{map_string_string: {'b': 'y', 'a': 'x'}}} :"
                    + " TestAllTypes{single_int32: 2})")
            .getAst();

    CelVerificationResult result = PROTO2_VERIFIER.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void verifyEquivalence_proto2ExtensionWithMapInOtherKeyOrder_isVerified()
      throws Exception {
    CelAbstractSyntaxTree astA =
        PROTO2_CEL
            .compile(
                "TestAllTypes{`cel.expr.conformance.proto2.nested_ext`:"
                    + " TestAllTypes{map_string_string: {'a': 'x', 'b': 'y'}}}")
            .getAst();
    CelAbstractSyntaxTree astB =
        PROTO2_CEL
            .compile(
                "TestAllTypes{`cel.expr.conformance.proto2.nested_ext`:"
                    + " TestAllTypes{map_string_string: {'b': 'y', 'a': 'x'}}}")
            .getAst();

    CelVerificationResult result = UNCHECKED_PROTO2_VERIFIER.verifyEquivalence(astA, astB);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void verifyEquivalence_mapResultDifferingPastUnrollLimit_returnsViolated()
      throws Exception {
    CelAbstractSyntaxTree astA = CEL.compile("{'a': 1, 'b': dyn(2)}").getAst();
    CelAbstractSyntaxTree astB = CEL.compile("{'a': 1, 'b': dyn(3)}").getAst();

    CelVerificationResult result =
        CelVerifierFactory.newVerifier(CEL)
            .setComprehensionUnrollLimit(1)
            .build()
            .verifyEquivalence(astA, astB);

    assertExact(result, VerificationStatus.VIOLATED);
  }

  @Test
  public void isAlwaysTrue_uncanonicalizedMessageMapsPastUnrollLimit_inconclusive()
      throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile(
                "size(string_int_map) == 2 && size(test_all_types.map_string_int64) == 2"
                    + " && 'a' in string_int_map && 'b' in string_int_map"
                    + " && 'a' in test_all_types.map_string_int64"
                    + " && 'b' in test_all_types.map_string_int64"
                    + " && string_int_map['a'] == test_all_types.map_string_int64['a']"
                    + " && string_int_map['b'] == test_all_types.map_string_int64['b']"
                    + " && {'x': 1, 'y': 2} != {}"
                    + " ? TestAllTypes{map_string_int64: string_int_map}"
                    + " == TestAllTypes{map_string_int64: test_all_types.map_string_int64} : true")
            .getAst();

    assertInconclusive(
        checkedVerifier(CEL).setComprehensionUnrollLimit(1).build().isAlwaysTrue(ast),
        /* candidate= */ "a counterexample",
        /* expectedSources= */ "lists and maps longer than the unroll limit (1)");
  }

  @Test
  public void verifyEquivalence_singleEntryMapWithLiteralPastUnrollLimit_returnsViolated()
      throws Exception {
    CelAbstractSyntaxTree astA =
        CEL.compile("size(string_int_map) == 1 ? string_int_map : {}").getAst();
    CelAbstractSyntaxTree astB = CEL.compile("size(string_int_map) == 1 ? {'a': 1} : {}").getAst();

    assertExact(
        checkedVerifier(CEL).setComprehensionUnrollLimit(1).build().verifyEquivalence(astA, astB),
        VerificationStatus.VIOLATED);
  }

  @Test
  public void isAlwaysTrue_anyLiteral_returnsInconclusive(
      @TestParameter({
            "google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Int64Value'} == 0",
            "google.protobuf.Any{type_url: 'type.googleapis.com/does.not.Exist'} !="
                + " optional.of(1)",
            "TestAllTypes{single_value: google.protobuf.Any{type_url:"
                + " 'type.googleapis.com/cel.expr.conformance.proto3.TestAllTypes'}}.single_value"
                + " == 0",
            "google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Int64Value',"
                + " value: b'\\x08'} == 0",
            "by == b'' || google.protobuf.Any{type_url:"
                + " 'type.googleapis.com/google.protobuf.Int64Value', value: by} == 0",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    CelVerificationResult result = VERIFIER.isAlwaysTrue(ast);

    assertWithMessage(result.message())
        .that(result.status())
        .isEqualTo(VerificationStatus.INCONCLUSIVE);
    assertThat(result.reason()).contains("unpacking google.protobuf.Any literals");
  }

  @Test
  public void isAlwaysTrue_anyLiteralMismatchedValue_returnsViolated() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile(
                "google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Int64Value',"
                    + " value: b'\\x08\\x2a'} == 0")
            .getAst();

    CelVerificationResult result = VERIFIER.isAlwaysTrue(ast);

    assertRuntimeConfirmed(result, VerificationStatus.VIOLATED);
  }

  @Test
  public void isAlwaysTrue_jsonConversionChangesValue_runtimeConfirmed(
      @TestParameter({
            "TestAllTypes{single_value: x}.single_value == x",
            "TestAllTypes{single_value: u}.single_value == u",
            "size(int_list) == 1 ? TestAllTypes{single_any: int_list}.single_any == int_list :"
                + " true",
            "TestAllTypes{single_value: google.protobuf.FieldMask{paths: ['a_b']}}.single_value =="
                + " google.protobuf.FieldMask{paths: ['a_b']}",
            "TestAllTypes{single_value: google.protobuf.Empty{}}.single_value !="
                + " google.protobuf.Empty{}",
            "TestAllTypes{single_any: google.protobuf.Empty{}}.single_any != {}",
            "dyn(google.protobuf.Empty{}) != dyn({})",
            "type(empty_msg) == google.protobuf.Empty",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    CelVerificationResult result = VERIFIER.isAlwaysTrue(ast);

    assertRuntimeConfirmed(result, VerificationStatus.VIOLATED);
  }

  @Test
  public void verifyEquivalence_anyLiteralDistinctNonUtf8Payloads_returnsViolated()
      throws Exception {
    CelAbstractSyntaxTree astA =
        CEL.compile(
                "google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Int64Value',"
                    + " value: b'\\x08\\x80\\x01'}")
            .getAst();
    CelAbstractSyntaxTree astB =
        CEL.compile(
                "google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Int64Value',"
                    + " value: b'\\x08\\x81\\x01'}")
            .getAst();

    CelVerificationResult result = VERIFIER.verifyEquivalence(astA, astB);

    assertRuntimeConfirmed(result, VerificationStatus.VIOLATED);
  }

  @Test
  public void verifyEquivalence_emptyMessageVariable_returnsViolated() throws Exception {
    CelAbstractSyntaxTree astA = CEL.compile("empty_msg == empty_msg").getAst();
    CelAbstractSyntaxTree astB = CEL.compile("false").getAst();

    CelVerificationResult result = VERIFIER.verifyEquivalence(astA, astB);

    assertRuntimeConfirmed(result, VerificationStatus.VIOLATED);
  }

  @Test
  public void verifyEquivalence_emptyReferenceOnlyInSecondExpr_returnsInconclusive()
      throws Exception {
    CelAbstractSyntaxTree astA = CEL.compile("dyn_var != 0").getAst();
    CelAbstractSyntaxTree astB =
        CEL.compile("type(dyn_var) == google.protobuf.Empty ? false : dyn_var != 0").getAst();

    CelVerificationResult result = UNCHECKED_VERIFIER.verifyEquivalence(astA, astB);

    assertInconclusive(
        result,
        /* candidate= */ "a divergence",
        /* expectedSources= */ "whether google.protobuf.Empty converts to {}");
  }

  @Test
  public void isSatisfiable_anyLiteralUnpackedMessageSelfInequality_returnsInconclusive()
      throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile(
                "type(google.protobuf.Any{type_url:"
                    + " 'type.googleapis.com/cel.expr.conformance.proto3.TestAllTypes', value: by})"
                    + " == TestAllTypes && google.protobuf.Any{type_url:"
                    + " 'type.googleapis.com/cel.expr.conformance.proto3.TestAllTypes', value: by}"
                    + " != google.protobuf.Any{type_url:"
                    + " 'type.googleapis.com/cel.expr.conformance.proto3.TestAllTypes', value: by}")
            .getAst();

    CelVerificationResult result = UNCHECKED_VERIFIER.isSatisfiable(ast);

    assertInconclusive(
        result, /* candidate= */ "a satisfying input", "unpacking google.protobuf.Any literals");
  }

  @Test
  public void isSatisfiable_anyContainerPastUnrollLimit_returnsInconclusive(
      @TestParameter({
            "test_all_types.repeated_any == [1, 2, 3, 4, 5, optional.of(1)]",
            "dyn_any_map == {'a': 1, 'b': 2, 'c': 3, 'd': 4, 'e': 5, 'f': optional.of(1)}",
          })
          String expr)
      throws Exception {
    Cel cel =
        CEL.toCelBuilder()
            .addVar("dyn_any_map", MapType.create(SimpleType.DYN, SimpleType.ANY))
            .build();
    CelAbstractSyntaxTree ast = cel.compile(expr).getAst();

    // A looser timeout than the default: this takes 2-6 s under coverage and sometimes times out.
    CelVerifier verifier = CelVerifierFactory.newVerifier(cel).setTimeout(COVERAGE_TIMEOUT).build();

    CelVerificationResult result = verifier.isSatisfiable(ast);

    assertInconclusive(
        result,
        /* candidate= */ "a satisfying input",
        "lists and maps longer than the unroll limit (5)");
  }

  @Test
  @TestParameters({
    "{exprA: 'TestAllTypes{?single_int64: opt_dyn_var, single_int64: dyn(1.5)}', exprB:"
        + " 'TestAllTypes{single_int64: dyn(1.5)}'}",
    "{exprA: 'google.protobuf.Any{type_url: unknown_var}', exprB: 'google.protobuf.Any{}'}",
    "{exprA: 'google.protobuf.Any{value: unknown_var}', exprB: 'google.protobuf.Any{}'}",
    "{exprA: 'google.protobuf.Any{type_url: \"type.googleapis.com/google.protobuf.Int64Value\","
        + " value: unknown_var}', exprB: 'google.protobuf.Any{}'}",
  })
  public void verifyEquivalence_unknownStructEntry_notEquivalentToError(String exprA, String exprB)
      throws Exception {
    CelVerifier verifier =
        CelVerifierFactory.newVerifier(CEL)
            .addUnknownIdentifier("opt_dyn_var")
            .addUnknownIdentifier("unknown_var")
            .build();
    CelAbstractSyntaxTree astA = CEL.compile(exprA).getAst();
    CelAbstractSyntaxTree astB = CEL.compile(exprB).getAst();

    CelVerificationResult result = verifier.verifyEquivalence(astA, astB);

    assertExact(result, VerificationStatus.VIOLATED);
  }

  @Test
  public void isAlwaysTrue_proto2ExtensionFieldOfOtherKind_returnsViolated() throws Exception {
    CelAbstractSyntaxTree ast =
        PROTO2_CEL
            .compile(
                "dyn_var != 1.5 || !(TestAllTypes{`cel.expr.conformance.proto2.int32_ext`:"
                    + " dyn_var} == TestAllTypes{})")
            .getAst();

    CelVerificationResult result = PROTO2_VERIFIER.isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VIOLATED);
    assertThat(result.message()).contains("dyn_var = 1.5");
  }

  @Test
  public void isSatisfiable_proto2DynamicAndOptionalExtensionRead_returnsVerified(
      @TestParameter({
            "proto.getExt(dyn(TestAllTypes{`cel.expr.conformance.proto2.int32_ext`: 7}),"
                + " cel.expr.conformance.proto2.int32_ext) == 7",
            "proto.hasExt(dyn(TestAllTypes{`cel.expr.conformance.proto2.int32_ext`: 7}),"
                + " cel.expr.conformance.proto2.int32_ext)",
            "proto.getExt(optional.of(TestAllTypes{`cel.expr.conformance.proto2.int32_ext`: 7}),"
                + " cel.expr.conformance.proto2.int32_ext).orValue(0) == 7",
            "proto.hasExt(optional.of(TestAllTypes{`cel.expr.conformance.proto2.int32_ext`: 7}),"
                + " cel.expr.conformance.proto2.int32_ext)",
            "proto.getExt(TestAllTypes{`cel.expr.conformance.proto2.repeated_test_all_types`:"
                + " [dyn(TestAllTypes{`cel.expr.conformance.proto2.int32_ext`: 7})]}"
                + ".`cel.expr.conformance.proto2.repeated_test_all_types`[?0],"
                + " cel.expr.conformance.proto2.int32_ext).orValue(0) == 7",
            "proto.getExt(TestAllTypes{map_string_string: {'a': dyn('ok')},"
                + " `cel.expr.conformance.proto2.int32_ext`: 7},"
                + " cel.expr.conformance.proto2.int32_ext) == 7",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = PROTO2_CEL.compile(expr).getAst();

    assertExact(PROTO2_VERIFIER.isSatisfiable(ast), VerificationStatus.VERIFIED);
  }

  @Test
  @TestParameters({
    "{exprA: 'proto.getExt(optional.of(TestAllTypes{`cel.expr.conformance.proto2.int32_ext`: 7}),"
        + " cel.expr.conformance.proto2.int32_ext)', exprB: 'optional.of(1 / 0)'}",
    "{exprA: 'dyn(proto.getExt(dyn(TestAllTypes{`cel.expr.conformance.proto2.int32_ext`: 7}),"
        + " cel.expr.conformance.proto2.int32_ext))', exprB: 'dyn(1 / 0)'}",
  })
  public void verifyEquivalence_proto2DynamicOrOptionalExtensionVsError_returnsViolated(
      String exprA, String exprB) throws Exception {
    CelAbstractSyntaxTree astA = PROTO2_CEL.compile(exprA).getAst();
    CelAbstractSyntaxTree astB = PROTO2_CEL.compile(exprB).getAst();

    assertExact(PROTO2_VERIFIER.verifyEquivalence(astA, astB), VerificationStatus.VIOLATED);
  }

  @Test
  public void isAlwaysTrue_unmodeledMessageHasOrOptionalSelect_returnsInconclusive(
      @TestParameter({
            "type(dyn_var) in [int, uint, double, bool, string, bytes, list, map, type, null_type,"
                + " google.protobuf.Timestamp, google.protobuf.Duration, google.protobuf.Empty,"
                + " optional_type] || has(dyn_var.bb) || !has(dyn_var.bb)",
            "type(dyn_var) in [int, uint, double, bool, string, bytes, list, map, type, null_type,"
                + " google.protobuf.Timestamp, google.protobuf.Duration, google.protobuf.Empty,"
                + " optional_type] || type(dyn_var.?bb) == optional_type",
          })
          String expr)
      throws Exception {
    CelVerifier verifier = CelVerifierFactory.newVerifier(celWithTypes()).build();
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    assertInconclusive(
        verifier.isAlwaysTrue(ast),
        /* candidate= */ "a counterexample",
        /* expectedSources= */ "messages of types the type provider doesn't declare");
  }

  @Test
  public void isAlwaysTrue_emptyTypeProviderExcludesUnwrappedWktAndAstEnum_returnsVerified(
      @TestParameter({
            "type(dyn_var) != google.protobuf.Any",
            "type(dyn_var) != google.protobuf.Struct",
            "type(dyn_var) != google.protobuf.ListValue",
            "type(dyn_var) != google.protobuf.Value",
            "type(dyn_var) != google.protobuf.Int64Value",
            "type(dyn_var) != google.protobuf.NullValue",
            "type(dyn_var) != TestAllTypes.NestedEnum",
            "type(dyn_var) != GlobalEnum",
          })
          String expr)
      throws Exception {
    CelVerifier verifier = checkedVerifier(celWithTypes()).build();
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    assertExact(verifier.isAlwaysTrue(ast), VerificationStatus.VERIFIED);
  }

  @Test
  public void isAlwaysTrue_jsonConversionInProtoFields_returnsViolated(
      @TestParameter({
            "TestAllTypes{list_value: [b'a']}.list_value == [b'a']",
            "TestAllTypes{single_value: b'a'}.single_value == b'a'",
            "TestAllTypes{single_value: 9007199254740992}.single_value == 9007199254740992",
            "TestAllTypes{single_value: 9007199254740992u}.single_value == 9007199254740992u",
            "TestAllTypes{single_value: timestamp(0)}.single_value == timestamp(0)",
            "TestAllTypes{single_value: duration('1s')}.single_value == duration('1s')",
            "TestAllTypes{single_value: google.protobuf.FieldMask{paths: ['a']}}.single_value =="
                + " google.protobuf.FieldMask{paths: ['a']}",
            "TestAllTypes{single_struct: {'a': b'a'}}.single_struct == {'a': b'a'}",
            "TestAllTypes{single_any: [b'a']}.single_any == [b'a']",
            "TestAllTypes{single_any: dyn(google.protobuf.Empty{})}.single_any != {}",
            "TestAllTypes{?single_any: optional.of(google.protobuf.Empty{})}.single_any != {}",
            "size(int_list) == 1 && int_list[0] == 9007199254740992 ? TestAllTypes{single_value:"
                + " int_list}.single_value == int_list : true",
            "string_int_map == {'a': 9007199254740992} ? TestAllTypes{single_value:"
                + " string_int_map}.single_value == {'a': 9007199254740992} : true",
            "size(int_list) == 1 && int_list[0] == 9007199254740992 ? TestAllTypes{list_value:"
                + " int_list}.list_value == int_list : true",
            "size(nested_list) == 1 && nested_list[0] == [9007199254740992] ?"
                + " TestAllTypes{repeated_list_value: nested_list}.repeated_list_value[0][0] =="
                + " 9007199254740992 : true",
            "size(string_int_map) == 1 && 'a' in string_int_map"
                + " && string_int_map['a'] == 9007199254740992 ?"
                + " TestAllTypes{single_struct: string_int_map}.single_struct['a'] =="
                + " 9007199254740992 : true",
            "dyn_var == [b'a'] ? TestAllTypes{single_any: dyn_var}.single_any == [b'a'] : true",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    CelVerificationResult result = VERIFIER.isAlwaysTrue(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.VIOLATED);
  }

  @Test
  public void isAlwaysTrue_prunedAndUnprunedMapEqualityAtUnrollLimit_returnsVerified()
      throws Exception {
    CelVerifier verifier = checkedVerifier(CEL).setComprehensionUnrollLimit(1).build();
    CelAbstractSyntaxTree ast =
        CEL.compile(
                "size(dyn_map) == 1 && dyn_map == string_string_map ?"
                    + " TestAllTypes{map_string_string: dyn_map} =="
                    + " TestAllTypes{map_string_string: string_string_map} : true")
            .getAst();

    CelVerificationResult result = verifier.isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void isAlwaysTrue_containerPastZeroUnrollLimit_returnsInconclusive(
      @TestParameter({
            "size(dyn_list) == 1 ? (TestAllTypes{repeated_timestamp: dyn_list} == TestAllTypes{}"
                + " || TestAllTypes{repeated_timestamp: dyn_list} != TestAllTypes{}) : true",
            "size(dyn_map) == 1 ? has(TestAllTypes{repeated_struct: [dyn_map]}.repeated_struct) :"
                + " true",
            "size(dyn_map) == 1 ? has(TestAllTypes{map_string_struct: {'k':"
                + " dyn_map}}.map_string_struct) : true",
            "size(dyn_int_map) == 1 ? has(TestAllTypes{map_string_int64:"
                + " dyn_int_map}.map_string_int64) : true",
            "size(string_dyn_map) == 1 ? has(TestAllTypes{map_string_int64:"
                + " string_dyn_map}.map_string_int64) : true",
            "size(dyn_map) == 1 ? size(google.protobuf.Struct{fields: dyn_map}) == 1 : true",
            "size(int_list) == 1 ? has(TestAllTypes{repeated_nested_enum:"
                + " int_list}.repeated_nested_enum) : true",
            "size(int_list) == 1 ? has(TestAllTypes{repeated_int32: int_list}.repeated_int32)"
                + " : true",
            "size(uint_list) == 1 ? has(TestAllTypes{repeated_uint32: uint_list}.repeated_uint32)"
                + " : true",
            "size(double_list) == 1 ? has(TestAllTypes{repeated_float:"
                + " double_list}.repeated_float) : true",
            "size(int_int_map) == 1 ? has(TestAllTypes{map_int32_int64:"
                + " int_int_map}.map_int32_int64) : true",
            "size(string_int_map) == 1 ? has(TestAllTypes{map_string_int32:"
                + " string_int_map}.map_string_int32) : true",
            "size(nullable_int_list) == 1 ? size(TestAllTypes{repeated_int64_wrapper:"
                + " nullable_int_list}.repeated_int64_wrapper) == 0 : true",
            "size(string_nullable_int_map) == 1 ? size(TestAllTypes{map_string_int64_wrapper:"
                + " string_nullable_int_map}.map_string_int64_wrapper) == 0 : true",
            "size(string_nullable_int_map) == 1 ? (has(TestAllTypes{map_string_int64_wrapper:"
                + " string_nullable_int_map}.map_string_int64_wrapper) ||"
                + " !has(TestAllTypes{map_string_int64_wrapper:"
                + " string_nullable_int_map}.map_string_int64_wrapper)) : true",
          })
          String expr)
      throws Exception {
    CelVerifier verifier =
        CelVerifierFactory.newVerifier(CEL).setComprehensionUnrollLimit(0).build();
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    CelVerificationResult result = verifier.isAlwaysTrue(ast);

    assertInconclusive(
        result,
        /* candidate= */ "a counterexample",
        /* expectedSources= */ "lists and maps longer than the unroll limit (0)");
  }

  @Test
  public void isAlwaysTrue_invalidContainerEntry_returnsExactViolated(
      @TestParameter({
            "size(dyn_list) == 2 && dyn_list[0] == 1.5 ? has(TestAllTypes{repeated_int64:"
                + " dyn_list}.repeated_int64) : true",
            "size(dyn_map) == 2 ? has(TestAllTypes{repeated_struct: [dyn_map,"
                + " dyn(1)]}.repeated_struct) : true",
            "size(dyn_map) == 2 ? has(TestAllTypes{map_string_struct: {'a': dyn_map, 'b':"
                + " dyn(1)}}.map_string_struct) : true",
            "has(TestAllTypes{map_int32_int32: {dyn('a'): 1}}.map_int32_int32)",
            "has(TestAllTypes{map_int64_int64: {1: dyn(1.5)}}.map_int64_int64)",
            "has(TestAllTypes{map_string_double: {'a': dyn(1)}}.map_string_double)",
            "has(TestAllTypes{map_string_float: {'a': dyn('x')}}.map_string_float)",
            "has(TestAllTypes{map_string_enum: {'a': 2147483648}}.map_string_enum)",
            "has(TestAllTypes{map_string_bytes: {'a': dyn(1)}}.map_string_bytes)",
            "has(TestAllTypes{map_string_uint64: {'a': dyn('x')}}.map_string_uint64)",
            "has(TestAllTypes{map_uint32_bool: {dyn('a'): true}}.map_uint32_bool)",
            "has(TestAllTypes{map_string_timestamp: {'a':"
                + " dyn(TestAllTypes{})}}.map_string_timestamp)",
            "has(TestAllTypes{map_string_int64_wrapper: {'a':"
                + " dyn('x')}}.map_string_int64_wrapper)",
            "has(TestAllTypes{map_string_struct: {'a': dyn(1)}}.map_string_struct)",
            "has(TestAllTypes{map_string_enum: {'a': dyn('x')}}.map_string_enum)",
            "has(TestAllTypes{repeated_null_value: [dyn('x')]}.repeated_null_value)",
            "has(TestAllTypes{repeated_string: [dyn(1)]}.repeated_string)",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();
    CelVerifier verifier =
        CelVerifierFactory.newVerifier(CEL).setComprehensionUnrollLimit(1).build();

    CelVerificationResult result = verifier.isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VIOLATED);
  }

  @Test
  public void isAlwaysTrue_unverifiedProtobufContainerEntry_returnsInconclusive(
      @TestParameter({
            "has(TestAllTypes{map_string_string: {dyn(1): 'a'}}.map_string_string)",
            "has(TestAllTypes{map_string_string: {'a': dyn(1)}}.map_string_string)",
            "has(TestAllTypes{map_string_string: {'a': dyn(TestAllTypes{})}}.map_string_string)",
            "has(TestAllTypes{map_int64_int64: {dyn('a'): 2}}.map_int64_int64)",
            "has(TestAllTypes{map_int64_int64: {1: dyn('x')}}.map_int64_int64)",
            "has(TestAllTypes{map_string_int64: {'a': dyn(TestAllTypes{})}}.map_string_int64)",
            "has(TestAllTypes{map_bool_bool: {dyn('x'): true}}.map_bool_bool)",
            "has(TestAllTypes{map_bool_bool: {true: dyn('x')}}.map_bool_bool)",
            "has(TestAllTypes{map_string_double: {'a': dyn('x')}}.map_string_double)",
            "has(TestAllTypes{map_string_any: {dyn(1): null}}.map_string_any)",
            "has(TestAllTypes{map_string_value: {dyn(1): 2}}.map_string_value)",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    assertInconclusive(
        UNCHECKED_VERIFIER.isAlwaysTrue(ast),
        /* candidate= */ "a counterexample",
        /* expectedSources= */ "unverified protobuf container entry conversions");
    assertRuntimeConfirmed(ast);
  }

  @Test
  public void isSatisfiable_unverifiedProtobufContainerValueRead_confirmed(
      @TestParameter({
            "dyn(TestAllTypes{map_string_string: {'a': dyn(1)}}.map_string_string) == {'a': 1}",
            "dyn_var == 1 && size(TestAllTypes{map_string_string: {'a':"
                + " dyn_var}}.map_string_string) == 1",
            "dyn(TestAllTypes{map_string_string: {'a': dyn(1)}}).map_string_string == {'a': 1}",
            "dyn(TestAllTypes{map_string_string: {'a': dyn(1)}}.map_string_string['a']) == 1",
            "dyn('x') in TestAllTypes{map_int64_int64: {dyn('x'): 2}}.map_int64_int64",
            "[TestAllTypes{map_string_string: {'a': dyn(1)}}].exists(t,"
                + " dyn(t.map_string_string) == {'a': 1})",
            "[TestAllTypes{map_string_string: {'a': dyn(1)}}.map_string_string].exists(m,"
                + " dyn(m['a']) == 1)",
            "[TestAllTypes{map_string_string: {'a': dyn(1)}}].all(t,"
                + " dyn(t.map_string_string['a']) == 1)",
            "[TestAllTypes{map_string_string: {'a': dyn(1)}}].map(t,"
                + " dyn(t.map_string_string))[0] == {'a': 1}",
            "[TestAllTypes{map_string_int64: {'a': dyn('str')}}.map_string_int64].exists(m,"
                + " dyn(m) == {'a': 'str'})",
            "[TestAllTypes{map_string_string: {'a': dyn(1)}}].exists(t,"
                + " dyn(t.?map_string_string.orValue({})) == {'a': 1})",
            "[TestAllTypes{map_string_string: {'a': dyn(1)}}].exists(i, t, i == 0 &&"
                + " dyn(t.map_string_string) == {'a': 1})",
            "{'k': TestAllTypes{map_string_string: {'a': dyn(1)}}}.exists(k, v,"
                + " dyn(v.map_string_string) == {'a': 1})",
            "[TestAllTypes{map_string_string: {'a': dyn(1)}}].map(t, t).exists(u,"
                + " dyn(u.map_string_string) == {'a': 1})",
            "(b ? {'k': TestAllTypes{map_string_string: {'a': dyn(1)}}} : {'k':"
                + " TestAllTypes{}}).exists(k, v, dyn(v.map_string_string) == {'a': 1})",
            "[TestAllTypes{map_string_string: {'a': dyn(1)}}].map(t, t).map(u,"
                + " dyn(u.map_string_string))[0] == {'a': 1}",
            "dyn([?optional.of(TestAllTypes{map_string_string: {'a':"
                + " dyn(1)}})][0].map_string_string) == {'a': 1}",
            "dyn({?'k': optional.of(TestAllTypes{map_string_string: {'a':"
                + " dyn(1)}})}['k'].map_string_string) == {'a': 1}",
            "dyn(([TestAllTypes{map_string_string: {'a': dyn(1)}}] + [])[0].map_string_string)"
                + " == {'a': 1}",
            "dyn(optional.of(TestAllTypes{map_string_string: {'a':"
                + " dyn(1)}}).value().map_string_string) == {'a': 1}",
            "dyn(optional.none().or(optional.of(TestAllTypes{map_string_string: {'a':"
                + " dyn(1)}})).value().map_string_string) == {'a': 1}",
            "dyn(optional.of(TestAllTypes{map_string_string: {'a':"
                + " dyn(1)}}).orValue(TestAllTypes{}).map_string_string) == {'a': 1}",
            "dyn((b ? [TestAllTypes{map_string_string: {'a': dyn(1)}}] : []).map(t,"
                + " t)[0].map_string_string) == {'a': 1}",
            "dyn(TestAllTypes{?map_string_string: optional.of({'a':"
                + " dyn(1)})}.map_string_string) == {'a': 1}",
            "dyn(dyn(TestAllTypes{map_string_string: {'a': dyn(1)}}).map_string_string)['a']"
                + " == 1",
            "type(TestAllTypes{map_string_string: {dyn(1): 'a'}}.map_string_string.map(k, k)[0])"
                + " == int",
            "TestAllTypes{map_string_string: {dyn(1): 'a'}}.map_string_string.exists(k,"
                + " type([k][0]) == int)",
            "type(TestAllTypes{map_string_string: {dyn(1): 'a'}}.map_string_string.transformList("
                + "k, v, k)[0]) == int",
            "cel.bind(m, TestAllTypes{map_string_string: {dyn(1): 'a'}}.map_string_string,"
                + " type(m.map(k, k)[0]) == int)",
            "TestAllTypes{map_string_string: {dyn(1): 'a'}}.map_string_string.exists(k, v,"
                + " type({'x': k}['x']) == int)",
            "{dyn(TestAllTypes{map_string_string: {'a': dyn(1)}}.map_string_string['a']): 0}"
                + ".exists(k, type([k][0]) == int)",
            "size(TestAllTypes{map_string_string: {'a': dyn([1, 2])}}.map_string_string['a'])"
                + " == 2",
            "size([TestAllTypes{map_string_string: {'a': dyn(1)}}.map_string_string['a']]) == 1",
            "TestAllTypes{map_string_string: {'a': dyn(1)}}.map_string_string['a'] <"
                + " TestAllTypes{map_string_string: {'a': dyn(2)}}.map_string_string['a']",
            "int(TestAllTypes{map_string_string: {'a': dyn(42)}}.map_string_string['a']) == 42",
            "cel.bind(v, TestAllTypes{map_string_string: {'a': dyn(1)}}.map_string_string['a'],"
                + " dyn(v + v) == 2)",
            "cel.bind(v, TestAllTypes{map_string_string: {'a': dyn(1)}}.map_string_string['a'],"
                + " v == v)",
            "TestAllTypes{map_string_string: {'a': dyn(1.0)}}.map_string_string == {'a': dyn(1)}",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    assertInconclusive(
        UNCHECKED_VERIFIER.isSatisfiable(ast),
        /* candidate= */ "a satisfying input",
        /* expectedSources= */ "unverified protobuf container entry conversions");
    assertRuntimeConfirmed(VERIFIER.isSatisfiable(ast), VerificationStatus.VERIFIED);
  }

  @Test
  @TestParameters({
    "{expr: \"type(TestAllTypes{map_string_string: {dyn(1): 'a'}}.map_string_string.map(k,"
        + " k).sortBy(e, e)[0]) == int\", expectedSources: \"unverified protobuf container entry"
        + " conversions, calls to `@sortByAssociatedKeys`\"}",
    "{expr: \"type([TestAllTypes{map_string_string: {'a':"
        + " dyn(1)}}.map_string_string['a']].sort()[0]) == int\", expectedSources: \"unverified"
        + " protobuf container entry conversions, calls to `sort`\"}",
    "{expr: \"cel.bind(v, TestAllTypes{map_string_int64: {'a':"
        + " dyn([0.0 / 0.0])}}.map_string_int64['a'], v != v)\", expectedSources: \"unverified"
        + " protobuf container entry conversions, comparisons of lists, maps or optionals typed"
        + " dyn\"}",
    "{expr: \"TestAllTypes{map_string_string: {'a': dyn([1])}}.map_string_string['a'] =="
        + " dyn([1u])\", expectedSources: \"unverified protobuf container entry conversions,"
        + " comparisons of lists, maps or optionals typed dyn\"}",
    "{expr: \"TestAllTypes{map_string_string: {'a': dyn(1.0)}}.map_string_string == {'a':"
        + " TestAllTypes{map_string_string: {'a': dyn(1)}}.map_string_string['a']}\","
        + " expectedSources: \"unverified protobuf container entry conversions, comparisons of"
        + " lists, maps or optionals typed dyn\"}",
    "{expr: \"dyn([1]) in [TestAllTypes{map_string_string: {'a':"
        + " dyn([1.0])}}.map_string_string['a']]\", expectedSources: \"unverified protobuf"
        + " container entry conversions, comparisons of lists, maps or optionals typed dyn\"}",
    "{expr: \"optional.of(TestAllTypes{map_string_string: {'a':"
        + " dyn([1.0])}}.map_string_string['a']) == optional.of(dyn([1]))\", expectedSources:"
        + " \"unverified protobuf container entry conversions, comparisons of lists, maps or"
        + " optionals typed dyn\"}",
    "{expr: \"TestAllTypes{map_string_string: {'a': dyn([1.0])}}.map_string_string == {'a':"
        + " dyn([1])}\", expectedSources: \"unverified protobuf container entry conversions,"
        + " comparisons of lists, maps or optionals typed dyn\"}",
    "{expr: \"{'a': TestAllTypes{map_string_string: {'a':"
        + " dyn([1.0])}}.map_string_string['a']} == {'a': dyn([1])}\", expectedSources:"
        + " \"unverified protobuf container entry conversions, comparisons of lists, maps or"
        + " optionals typed dyn\"}",
  })
  public void isSatisfiable_unverifiedProtobufContainerMultipleSources_confirmed(
      String expr, String expectedSources) throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    assertInconclusive(
        UNCHECKED_VERIFIER.isSatisfiable(ast),
        /* candidate= */ "a satisfying input",
        expectedSources);
    assertRuntimeConfirmed(ast);
  }

  @Test
  public void isSatisfiable_unverifiedTailPastUnrollLimit_returnsInconclusive(
      @TestParameter({
            "cel.bind(m, {'a': 'x', 'b': 'x', 'c': 'x', 'd': 'x', 'e': 'x', 'f': dyn(1)},"
                + " type(TestAllTypes{map_string_string: m}.map_string_string['f']) == int)",
            "dyn(TestAllTypes{map_string_string: dyn({'a': 'x', 'b': 'x', 'c': 'x', 'd': 'x',"
                + " 'e': 'x', 'f': 1})}.map_string_string['f']) == 1",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    assertInconclusive(
        UNCHECKED_VERIFIER.isSatisfiable(ast),
        /* candidate= */ "a satisfying input",
        /* expectedSources= */ "unverified protobuf container entry conversions, lists and maps"
            + " longer than the unroll limit (5)");
    assertRuntimeConfirmed(ast);
  }

  @Test
  public void isSatisfiable_unverifiedMapPastZeroUnrollLimit_returnsInconclusive()
      throws Exception {
    CelVerifier verifier =
        CelVerifierFactory.newVerifier(CEL).setComprehensionUnrollLimit(0).build();
    CelAbstractSyntaxTree ast =
        CEL.compile(
                "size(string_dyn_map) == 1 && 'a' in string_dyn_map &&"
                    + " type(TestAllTypes{map_string_string:"
                    + " string_dyn_map}.map_string_string['a']) == int")
            .getAst();

    assertInconclusive(
        verifier.isSatisfiable(ast),
        /* candidate= */ "a satisfying input",
        /* expectedSources= */ "lists and maps longer than the unroll limit (0)");
  }

  @Test
  public void isSatisfiable_exactFieldPastUnrollLimit_returnsViolated(
      @TestParameter({
            "size(dyn_list) > 5 && type(TestAllTypes{repeated_int64:"
                + " dyn_list}.repeated_int64[0]) == string",
            "size(string_dyn_map) > 5 && 'a' in string_dyn_map &&"
                + " type(TestAllTypes{map_string_uint64: string_dyn_map}.map_string_uint64['a'])"
                + " == string",
            "size(dyn_int_map) > 5 && 0 in dyn_int_map && type(TestAllTypes{map_int32_int64:"
                + " dyn_int_map}.map_int32_int64[0]) == string",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    assertExact(UNCHECKED_VERIFIER.isSatisfiable(ast), VerificationStatus.VIOLATED);
  }

  @Test
  public void verifyEquivalence_unverifiedLiteral_symmetricWithExactExpression_returnsVerified()
      throws Exception {
    CelAbstractSyntaxTree exact =
        CEL.compile("!has(string_msg_map.a) || type(string_msg_map.a.single_int64) == int")
            .getAst();
    CelAbstractSyntaxTree disjWithUnverified =
        CEL.compile("test_all_types == TestAllTypes{map_string_string: {'a': dyn(1)}} || true")
            .getAst();

    assertExact(
        UNCHECKED_VERIFIER.verifyEquivalence(exact, disjWithUnverified),
        VerificationStatus.VERIFIED);
    assertExact(
        UNCHECKED_VERIFIER.verifyEquivalence(disjWithUnverified, exact),
        VerificationStatus.VERIFIED);
  }

  @Test
  public void verifyEquivalence_unverifiedProtobufContainerValueRead_returnsInconclusive(
      @TestParameter({
            "dyn(TestAllTypes{map_string_string: {'a': dyn(1)}}.map_string_string)",
            "[TestAllTypes{map_string_string: {'a': dyn(1)}}].exists(t,"
                + " dyn(t.map_string_string) == {'a': 1})",
            "dyn(TestAllTypes{repeated_nested_message:"
                + " [dyn(TestAllTypes{})]}.repeated_nested_message[0])",
            "TestAllTypes{map_string_string: {'a': dyn([1])}}.map_string_string['a'].size()",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    assertInconclusive(
        UNCHECKED_VERIFIER.verifyEquivalence(ast, CEL.compile("dyn(1 / 0)").getAst()),
        /* candidate= */ "a divergence",
        /* expectedSources= */ "unverified protobuf container entry conversions");
  }

  @Test
  public void isAlwaysTrue_linkageDependentContainerEntry_returnsInconclusive(
      @TestParameter({
            "has(TestAllTypes{repeated_nested_message:"
                + " [dyn(TestAllTypes{})]}.repeated_nested_message)",
            "has(TestAllTypes{map_bool_message: {true: dyn(TestAllTypes{})}}.map_bool_message)",
            "dyn(TestAllTypes{repeated_nested_message:"
                + " [dyn(TestAllTypes{})]}.repeated_nested_message[0]) == TestAllTypes{}",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    assertInconclusive(
        UNCHECKED_VERIFIER.isAlwaysTrue(ast),
        /* candidate= */ "a counterexample",
        /* expectedSources= */ "unverified protobuf container entry conversions");
    CelVerificationResult confirmed = VERIFIER.isSatisfiable(ast);
    assertWithMessage(confirmed.message())
        .that(confirmed.status())
        .isEqualTo(VerificationStatus.INCONCLUSIVE);
    assertThat(confirmed.message()).contains("The CEL runtime couldn't check it:");
  }

  @Test
  public void isAlwaysTrue_nullInProtobufContainer_returnsVerified(
      @TestParameter({
            "!(type(dyn_var) == int && dyn_var == 1)"
                + " || TestAllTypes{map_bool_int64_wrapper: {dyn_var: null}} == TestAllTypes{}",
            "TestAllTypes{map_string_int64: {dyn(1): dyn(null)}} == TestAllTypes{}",
            "TestAllTypes{map_int32_int64_wrapper: {2147483648: null}} == TestAllTypes{}",
            "!has(TestAllTypes{repeated_int64: [dyn(null)]}.repeated_int64)",
            "TestAllTypes{repeated_int64: [dyn(null)]} == TestAllTypes{}",
            "!has(TestAllTypes{repeated_nested_enum: [dyn(null)]}.repeated_nested_enum)",
            "!has(TestAllTypes{repeated_struct: [dyn(null)]}.repeated_struct)",
            "!has(TestAllTypes{repeated_list_value: [dyn(null)]}.repeated_list_value)",
            "!has(TestAllTypes{map_bool_string: {true: dyn(null)}}.map_bool_string)",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    assertExact(UNCHECKED_VERIFIER.isAlwaysTrue(ast), VerificationStatus.VERIFIED);
  }

  @Test
  public void verifyEquivalence_nullInProtobufContainer_notEquivalentToError(
      @TestParameter({
            "dyn(TestAllTypes{repeated_int64: dyn([null])})",
            "dyn(TestAllTypes{map_string_int64: dyn({'a': null})})",
            "dyn(TestAllTypes{repeated_struct: dyn([null])})",
            "dyn(TestAllTypes{map_bool_int64_wrapper: {dyn(1): null}})",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree astA = CEL.compile(expr).getAst();
    CelAbstractSyntaxTree astB = CEL.compile("dyn(1 / 0)").getAst();

    CelVerificationResult result = UNCHECKED_VERIFIER.verifyEquivalence(astA, astB);

    assertExact(result, VerificationStatus.VIOLATED);
  }

  @Test
  public void isAlwaysTrue_nonProtoStructInvalidField_violated(
      @TestParameter({
            "custom.Msg{ts: dyn(1)}.ts == timestamp('1970-01-01T00:00:00Z')",
            "custom.Msg{sub: dyn(1)}.sub == custom.Msg{}",
            "has(custom.Msg{xs: [dyn(1.5)]}.xs)",
            "has(custom.Msg{xs: [dyn(null)]}.xs)",
            "custom.Msg{flag: dyn(null)}.flag == false",
          })
          String expr)
      throws Exception {
    StructType msgType =
        StructType.create(
            "custom.Msg",
            ImmutableSet.of("ts", "sub", "xs", "flag"),
            field -> {
              switch (field) {
                case "ts":
                  return Optional.of(SimpleType.TIMESTAMP);
                case "sub":
                  return Optional.of(StructTypeReference.create("custom.Msg"));
                case "xs":
                  return Optional.of(ListType.create(SimpleType.INT));
                case "flag":
                  return Optional.of(SimpleType.BOOL);
                default:
                  return Optional.empty();
              }
            });
    Cel cel = celWithTypes(msgType);
    CelAbstractSyntaxTree ast = cel.compile(expr).getAst();

    CelVerificationResult result = CelVerifierFactory.newVerifier(cel).build().isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VIOLATED);
  }

  @Test
  public void isSatisfiable_truncatedContainerInListOrOptional_inconclusive(
      @TestParameter({
            "size(int_list) == 6 && has(custom.Msg{dyn_f: [int_list]}.dyn_f)",
            "size(list_of_list) == 1 && size(list_of_list[0]) == 6"
                + " && has(custom.Msg{dyn_f: list_of_list}.dyn_f)",
            "opt_list.hasValue() && size(opt_list.value()) == 6"
                + " && has(custom.Msg{dyn_f: opt_list}.dyn_f)",
            "size(map_of_list) == 1 && 'a' in map_of_list && size(map_of_list['a']) == 6"
                + " && has(custom.Msg{dyn_f: map_of_list}.dyn_f)",
          })
          String expr)
      throws Exception {
    Cel cel =
        CEL_WITH_CUSTOM_MSG
            .toCelBuilder()
            .addVar("list_of_list", ListType.create(ListType.create(SimpleType.INT)))
            .addVar("opt_list", OptionalType.create(ListType.create(SimpleType.INT)))
            .addVar(
                "map_of_list", MapType.create(SimpleType.STRING, ListType.create(SimpleType.INT)))
            .build();
    CelAbstractSyntaxTree ast = cel.compile(expr).getAst();

    CelVerificationResult result = CelVerifierFactory.newVerifier(cel).build().isSatisfiable(ast);

    assertInconclusive(
        result,
        /* candidate= */ "a satisfying input",
        /* expectedSources= */ "lists and maps longer than the unroll limit (5), field presence of"
            + " struct types");
  }

  @Test
  public void isSatisfiable_deferredDeepContainerTruncation_inconclusive(
      @TestParameter({
            "dyn(deep_list) == [[[0, 0, 0, 0, 0, 'bad']]]",
            "dyn(deep_map_list) == [{'a': [0, 0, 0, 0, 0, 'bad']}]",
          })
          String expr)
      throws Exception {
    Cel cel =
        CEL.toCelBuilder()
            .addVar("deep_list", ListType.create(ListType.create(ListType.create(SimpleType.INT))))
            .addVar(
                "deep_map_list",
                ListType.create(MapType.create(SimpleType.STRING, ListType.create(SimpleType.INT))))
            .build();
    CelAbstractSyntaxTree ast = cel.compile(expr).getAst();

    CelVerificationResult result = CelVerifierFactory.newVerifier(cel).build().isSatisfiable(ast);

    assertInconclusive(
        result,
        /* candidate= */ "a satisfying input",
        /* expectedSources= */ "lists and maps longer than the unroll limit (5)");
  }

  @Test
  public void customStructDynFieldContainerLiteral_returnsInconclusive(
      @TestParameter({
            "has(custom.Msg{dyn_f: {1: 'a'}}.dyn_f)",
            "has(custom.Msg{dyn_f: [int]}.dyn_f)",
            "has(custom.Msg{dyn_f: [TestAllTypes{}]}.dyn_f)",
          })
          String expr)
      throws Exception {
    CelVerifier verifier = CelVerifierFactory.newVerifier(CEL_WITH_CUSTOM_MSG).build();
    CelAbstractSyntaxTree ast = CEL_WITH_CUSTOM_MSG.compile(expr).getAst();

    assertWithMessage("isAlwaysTrue(%s)", expr)
        .that(verifier.isAlwaysTrue(ast).status())
        .isEqualTo(VerificationStatus.INCONCLUSIVE);
    assertWithMessage("isSatisfiable(%s)", expr)
        .that(verifier.isSatisfiable(ast).status())
        .isEqualTo(VerificationStatus.INCONCLUSIVE);
  }

  @Test
  @TestParameters({
    "{expr: 'TestAllTypes{single_int64: 42}.single_int64 == 42"
        + " && TestAllTypes{single_uint64: 42u}.single_uint64 == 42u"
        + " && TestAllTypes{single_double: 1.5}.single_double == 1.5', expected: VERIFIED}",
    "{expr: 'TestAllTypes{single_int32: 2147483647}.single_int32 == 2147483647"
        + " && TestAllTypes{single_int32: -2147483648}.single_int32 == -2147483648"
        + " && TestAllTypes{single_sint32: 2147483647}.single_sint32 == 2147483647"
        + " && TestAllTypes{single_sfixed32: -2147483648}.single_sfixed32 == -2147483648"
        + " && TestAllTypes{single_int32_wrapper: null} == TestAllTypes{}"
        + " && TestAllTypes{single_int32_wrapper: 2147483647}.single_int32_wrapper == 2147483647',"
        + " expected: VERIFIED}",
    "{expr: 'TestAllTypes{single_int32: 2147483648}.single_int32 == 2147483648',"
        + " expected: VIOLATED}",
    "{expr: 'TestAllTypes{single_int32: -2147483649}.single_int32 == -2147483649',"
        + " expected: VIOLATED}",
    "{expr: 'TestAllTypes{single_sint32: 2147483648}.single_sint32 == 2147483648',"
        + " expected: VIOLATED}",
    "{expr: 'TestAllTypes{single_sfixed32: -2147483649}.single_sfixed32 == -2147483649',"
        + " expected: VIOLATED}",
    "{expr: 'TestAllTypes{single_int32_wrapper: 2147483648}.single_int32_wrapper == 2147483648',"
        + " expected: VIOLATED}",
    "{expr: 'TestAllTypes{single_int32: x}.single_int32 == x', expected: VIOLATED}",
    "{expr: 'TestAllTypes{single_uint32: 4294967295u}.single_uint32 == 4294967295u"
        + " && TestAllTypes{single_fixed32: 4294967295u}.single_fixed32 == 4294967295u"
        + " && TestAllTypes{single_uint32_wrapper: null} == TestAllTypes{}"
        + " && TestAllTypes{single_uint32_wrapper: 4294967295u}.single_uint32_wrapper"
        + " == 4294967295u', expected: VERIFIED}",
    "{expr: 'TestAllTypes{single_uint32: 4294967296u}.single_uint32 == 4294967296u',"
        + " expected: VIOLATED}",
    "{expr: 'TestAllTypes{single_fixed32: 4294967296u}.single_fixed32 == 4294967296u',"
        + " expected: VIOLATED}",
    "{expr: 'TestAllTypes{single_uint32_wrapper: 4294967296u}.single_uint32_wrapper"
        + " == 4294967296u', expected: VIOLATED}",
    "{expr: 'TestAllTypes{single_uint32: u}.single_uint32 == u', expected: VIOLATED}",
    "{expr: 'TestAllTypes{single_float: 1.5}.single_float == 1.5"
        + " && TestAllTypes{single_float: 0.1} == TestAllTypes{single_float: 0.1}"
        + " && has(TestAllTypes{single_float: -0.0}.single_float)"
        + " && TestAllTypes{single_float: -0.0} != TestAllTypes{}"
        + " && TestAllTypes{single_float: 1e-100} == TestAllTypes{}"
        + " && !has(TestAllTypes{single_float: 1e-100}.single_float)"
        + " && has(TestAllTypes{single_float: -1e-100}.single_float)"
        + " && TestAllTypes{single_float: -1e-100} != TestAllTypes{}"
        + " && TestAllTypes{single_float: -1e-100}.single_float == 0.0', expected: VERIFIED}",
    "{expr: 'TestAllTypes{single_float: 1.401298464324817e-45}.single_float != 0.0"
        + " && TestAllTypes{single_float: 7.006492321624085e-46} == TestAllTypes{}"
        + " && TestAllTypes{single_float: -7.006492321624085e-46} != TestAllTypes{}',"
        + " expected: VERIFIED}",
    "{expr: 'TestAllTypes{single_float: 1e300}.single_float == 1.0 / 0.0"
        + " && TestAllTypes{single_float: -1e300}.single_float == -1.0 / 0.0"
        + " && TestAllTypes{single_float: 3.4028235677973362e38}.single_float"
        + " == 3.4028234663852886e38"
        + " && TestAllTypes{single_float: 3.4028235677973366e38}.single_float == 1.0 / 0.0"
        + " && TestAllTypes{single_float: 0.0 / 0.0}.single_float"
        + " != TestAllTypes{single_float: 0.0 / 0.0}.single_float', expected: VERIFIED}",
    "{expr: 'TestAllTypes{single_float_wrapper: null} == TestAllTypes{}"
        + " && has(TestAllTypes{single_float_wrapper: 1e-100}.single_float_wrapper)"
        + " && TestAllTypes{single_float_wrapper: 1e-100}.single_float_wrapper == 0.0',"
        + " expected: VERIFIED}",
    "{expr: 'TestAllTypes{single_float: 0.1}.single_float == 0.1', expected: VIOLATED}",
    "{expr: 'TestAllTypes{single_float_wrapper: 0.1}.single_float_wrapper == 0.1',"
        + " expected: VIOLATED}",
    "{expr: 'TestAllTypes{single_float: d}.single_float == d', expected: VIOLATED}",
    "{expr: 'TestAllTypes{single_float: d}.single_float != 0.1', expected: VERIFIED}",
    "{expr: '!(d != d) || TestAllTypes{single_float: d}.single_float"
        + " != TestAllTypes{single_float: d}.single_float', expected: VERIFIED}",
    "{expr: 'TestAllTypes{repeated_int32: int_list}.repeated_int32 == int_list',"
        + " expected: VIOLATED}",
    "{expr: 'TestAllTypes{repeated_uint32: uint_list}.repeated_uint32 == uint_list',"
        + " expected: VIOLATED}",
    "{expr: 'has(TestAllTypes{map_int32_int64: int_int_map}.map_int32_int64)"
        + " || size(int_int_map) == 0', expected: VIOLATED}",
    "{expr: 'TestAllTypes{repeated_int32_wrapper: [null, 2147483647]}.repeated_int32_wrapper"
        + " == [2147483647]', expected: VERIFIED}",
    "{expr: 'TestAllTypes{repeated_float: [1.5]}.repeated_float == [1.5]"
        + " && cel.bind(l, TestAllTypes{repeated_float: [0.1, 0.1]}.repeated_float,"
        + " l[0] == l[1])', expected: VERIFIED}",
    "{expr: 'TestAllTypes{map_int32_int64: {2147483647: 5000000000}}.map_int32_int64[2147483647]"
        + " == 5000000000', expected: VERIFIED}",
    "{expr: 'TestAllTypes{single_struct: {\"a\": 0.1}}.single_struct[\"a\"] == 0.1"
        + " && TestAllTypes{list_value: [0.1]}.list_value == [0.1]', expected: VERIFIED}",
    "{expr: 'TestAllTypes{repeated_int32_wrapper: [null, 2147483648]}.repeated_int32_wrapper"
        + " == [2147483648]', expected: VIOLATED}",
    "{expr: 'TestAllTypes{repeated_float: [0.1]}.repeated_float == [0.1]', expected: VIOLATED}",
    "{expr: 'TestAllTypes{map_int32_int64: {2147483648: 1}}.map_int32_int64[2147483648] == 1',"
        + " expected: VIOLATED}",
    "{expr: 'TestAllTypes{map_uint32_uint32: {4294967296u: 1u}}.map_uint32_uint32[4294967296u]"
        + " == 1u', expected: VIOLATED}",
    "{expr: 'TestAllTypes{map_uint32_uint32: {1u: 4294967296u}}.map_uint32_uint32[1u]"
        + " == 4294967296u', expected: VIOLATED}",
    "{expr: 'TestAllTypes{map_int32_float: {1: 0.1}}.map_int32_float == {1: 0.1}',"
        + " expected: VIOLATED}",
    "{expr: 'TestAllTypes{standalone_enum: 99}.standalone_enum == 99"
        + " && TestAllTypes{standalone_enum: -1}.standalone_enum == -1"
        + " && TestAllTypes{repeated_nested_enum: [99]}.repeated_nested_enum == [99]',"
        + " expected: VERIFIED}",
    "{expr: 'TestAllTypes{standalone_enum: 2147483648}.standalone_enum == 2147483648',"
        + " expected: VIOLATED}",
    "{expr: 'TestAllTypes{repeated_int32: [1, 2, 3, 4, 5, 6]}.repeated_int32[0] == 0',"
        + " expected: VIOLATED}",
    "{expr: 'TestAllTypes{single_int32: test_all_types.single_int32}.single_int32"
        + " == test_all_types.single_int32"
        + " && TestAllTypes{single_uint32: test_all_types.single_uint32}.single_uint32"
        + " == test_all_types.single_uint32"
        + " && TestAllTypes{single_int32_wrapper:"
        + " test_all_types.single_int32_wrapper}.single_int32_wrapper"
        + " == test_all_types.single_int32_wrapper"
        + " && TestAllTypes{single_uint32_wrapper:"
        + " test_all_types.single_uint32_wrapper}.single_uint32_wrapper"
        + " == test_all_types.single_uint32_wrapper"
        + " && TestAllTypes{single_int32: dyn(test_all_types).single_int32}.single_int32"
        + " == test_all_types.single_int32"
        + " && dyn(test_all_types).single_int32 <= 2147483647', expected: VERIFIED}",
    "{expr: 'test_all_types.single_float == test_all_types.single_float"
        + " ? TestAllTypes{single_float: test_all_types.single_float}.single_float"
        + " == test_all_types.single_float : true', expected: VERIFIED}",
    "{expr: 'test_all_types.single_float_wrapper == null"
        + " || test_all_types.single_float_wrapper == test_all_types.single_float_wrapper"
        + " ? TestAllTypes{single_float_wrapper:"
        + " test_all_types.single_float_wrapper}.single_float_wrapper"
        + " == test_all_types.single_float_wrapper : true', expected: VERIFIED}",
    "{expr: 'size(test_all_types.repeated_int32) <= 2"
        + " ? TestAllTypes{repeated_int32: test_all_types.repeated_int32}.repeated_int32"
        + " == test_all_types.repeated_int32 : true', expected: VERIFIED}",
    "{expr: '!(true in test_all_types.map_bool_float) || test_all_types.map_bool_float[true]"
        + " != 0.1', expected: VERIFIED}",
    "{expr: 'size(test_all_types.repeated_int64_wrapper) <= 2"
        + " ? test_all_types.repeated_int64_wrapper.all(x, x != null) : true', expected: VERIFIED}",
    "{expr: '!(has(test_all_types.single_int64_wrapper)"
        + " && test_all_types.single_int64_wrapper == null)', expected: VERIFIED}",
  })
  public void isAlwaysTrue_numericWidthFloatAndOpenEnum_isExact(
      String expr, VerificationStatus expected) throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    assertExact(VERIFIER.isAlwaysTrue(ast), expected);
  }

  @Test
  @TestParameters({
    "{expr: 'size(test_all_types.repeated_float) <= 2"
        + " && test_all_types.repeated_float.all(f, f == f)"
        + " ? TestAllTypes{repeated_float: test_all_types.repeated_float}.repeated_float"
        + " == test_all_types.repeated_float : true', expected: VERIFIED}",
    "{expr: 'size(test_all_types.map_int32_int64) <= 2"
        + " ? TestAllTypes{map_int32_int64: test_all_types.map_int32_int64}.map_int32_int64"
        + " == test_all_types.map_int32_int64 : true', expected: VERIFIED}",
    "{expr: 'size(test_all_types.map_bool_int32) <= 2"
        + " ? TestAllTypes{map_bool_int32: test_all_types.map_bool_int32}.map_bool_int32"
        + " == test_all_types.map_bool_int32 : true', expected: VERIFIED}",
    "{expr: 'size(test_all_types.map_int32_int64_wrapper) <= 2"
        + " ? !(0 in test_all_types.map_int32_int64_wrapper)"
        + " || test_all_types.map_int32_int64_wrapper[0] != null : true', expected: VERIFIED}",
  })
  public void isAlwaysTrue_selectedContainerRoundTrips_isExact(
      String expr, VerificationStatus expected) throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    assertExact(VERIFIER.isAlwaysTrue(ast), expected);
  }

  @Test
  public void isAlwaysTrue_symbolicRepeatedFloat_returnsExactViolated() throws Exception {
    CelVerifier verifier = checkedVerifier(CEL).setComprehensionUnrollLimit(1).build();
    CelAbstractSyntaxTree ast =
        CEL.compile(
                "size(double_list) == 1"
                    + " ? TestAllTypes{repeated_float: double_list}.repeated_float == double_list"
                    + " : true")
            .getAst();

    CelVerificationResult result = verifier.isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VIOLATED);
  }

  @Test
  public void isAlwaysTrue_proto2UnknownClosedEnumValue_inconclusive(
      @TestParameter({
            "TestAllTypes{standalone_enum: 99}.standalone_enum == 99",
            "x >= -2147483648 && x <= 2147483647"
                + " ? TestAllTypes{standalone_enum: x}.standalone_enum == x : true",
            "TestAllTypes{repeated_nested_enum: [99]}.repeated_nested_enum == [99]",
            "TestAllTypes{map_bool_enum: {true: 99}}.map_bool_enum == {true: 99}",
            "TestAllTypes{null_value: 99}.null_value == 99",
            "TestAllTypes{`cel.expr.conformance.proto2.nested_enum_ext`: 99}"
                + ".`cel.expr.conformance.proto2.nested_enum_ext` == 99",
            "TestAllTypes{standalone_enum:"
                + " test_all_types.`cel.expr.conformance.proto2.nested_enum_ext`}.standalone_enum"
                + " == test_all_types.`cel.expr.conformance.proto2.nested_enum_ext`",
            "test_all_types.standalone_enum in [0, 1, 2]",
            "dyn(test_all_types).standalone_enum in [0, 1, 2]",
            "test_all_types.null_value == 0",
            "size(test_all_types.repeated_nested_enum) == 0"
                + " || test_all_types.repeated_nested_enum[0] in [0, 1, 2]",
            "!(true in test_all_types.map_bool_enum) || test_all_types.map_bool_enum[true] in"
                + " [0, 1, 2]",
            "TestAllTypes{standalone_enum: 99}.standalone_enum != 0",
            "TestAllTypes{repeated_nested_enum: [99]}.repeated_nested_enum != [0]",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = PROTO2_CEL.compile(expr).getAst();

    CelVerificationResult result = UNCHECKED_PROTO2_VERIFIER.isAlwaysTrue(ast);

    assertInconclusive(
        result,
        /* candidate= */ "a counterexample",
        /* expectedSources= */ "unknown values for closed protobuf enum fields");
  }

  @Test
  public void isSatisfiable_proto2UnknownClosedEnumValue_inconclusive(
      @TestParameter({
            "TestAllTypes{standalone_enum: 99}.standalone_enum == 99",
            "TestAllTypes{standalone_enum: 99}.standalone_enum == 0",
            "TestAllTypes{repeated_nested_enum: [99]}.repeated_nested_enum == [0]",
            "test_all_types.standalone_enum == 99",
            "(x == 0 ? test_all_types : TestAllTypes{map_bool_string: {true: dyn_var}})"
                + ".standalone_enum == 99",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = PROTO2_CEL.compile(expr).getAst();

    CelVerificationResult result = UNCHECKED_PROTO2_VERIFIER.isSatisfiable(ast);

    assertInconclusive(
        result,
        /* candidate= */ "a satisfying input",
        /* expectedSources= */ "unknown values for closed protobuf enum fields");
  }

  @Test
  public void isAlwaysTrue_nullableIntListRepeatedWrapper_verified() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile(
                "size(nullable_int_list) <= 5 && nullable_int_list.all(e, e == null)"
                    + " ? TestAllTypes{repeated_int64_wrapper: nullable_int_list} == TestAllTypes{}"
                    + " : true")
            .getAst();

    CelVerificationResult result = VERIFIER.isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void verifyEquivalence_proto2ClosedEnumCrossFieldNotEquivalent_inconclusive()
      throws Exception {
    CelAbstractSyntaxTree astA =
        PROTO2_CEL.compile("has(TestAllTypes{map_bool_enum: {true: 99}}.map_bool_enum)").getAst();
    CelAbstractSyntaxTree astB =
        PROTO2_CEL.compile("has(TestAllTypes{standalone_enum: 99}.standalone_enum)").getAst();

    CelVerificationResult result = UNCHECKED_PROTO2_VERIFIER.verifyEquivalence(astA, astB);

    assertInconclusive(
        result,
        /* candidate= */ "a divergence",
        /* expectedSources= */ "unknown values for closed protobuf enum fields");
  }

  @Test
  public void verifyEquivalence_proto2UnknownClosedEnumSameExpr_returnsVerified() throws Exception {
    CelAbstractSyntaxTree ast = PROTO2_CEL.compile("TestAllTypes{standalone_enum: 99}").getAst();

    CelVerificationResult result = PROTO2_VERIFIER.verifyEquivalence(ast, ast);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void isSatisfiable_proto2KnownClosedEnumSelect_returnsVerified() throws Exception {
    CelAbstractSyntaxTree ast = PROTO2_CEL.compile("test_all_types.standalone_enum == 1").getAst();

    CelVerificationResult result = UNCHECKED_PROTO2_VERIFIER.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void isSatisfiable_selectedContainerPastUnrollLimitLiteral_returnsInconclusive(
      @TestParameter({
            "test_all_types.repeated_int32 == [0, 0, 0, 0, 0, 2147483648]",
            "(test_all_types.repeated_int32 + [1]) == [0, 0, 0, 0, 0, 2147483648, 1]",
            "test_all_types.repeated_float == [0.0, 0.0, 0.0, 0.0, 0.0, 0.1]",
            "test_all_types.map_int32_int64 == {0: 0, 1: 0, 2: 0, 3: 0, 4: 0, 2147483648: 0}",
            "test_all_types.map_string_float == {'a': 0.0, 'b': 0.0, 'c': 0.0, 'd': 0.0, 'e': 0.0,"
                + " 'f': 0.1}",
            "{0: test_all_types.repeated_int32} == {0: [0, 0, 0, 0, 0, 2147483648]}",
            "{0: test_all_types.map_int32_int64} == {0: {0: 0, 1: 0, 2: 0, 3: 0, 4: 0,"
                + " 2147483648: 0}}",
            "{0: [0, 0, 0, 0, 0, 2147483648]} in [{0: test_all_types.repeated_int32}]",
            "[int_list] == [[0, 0, 0, 0, 0, 2147483648]] && int_list =="
                + " test_all_types.repeated_int32",
            "test_all_types.repeated_int64_wrapper == [0, 0, 0, 0, 0, null]",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    CelVerificationResult result = VERIFIER.isSatisfiable(ast);

    assertInconclusive(
        result,
        /* candidate= */ "a satisfying input",
        /* expectedSources= */ "lists and maps longer than the unroll limit (5)");
  }

  @Test
  public void isAlwaysTrue_inSelectedRepeatedFieldPastUnrollLimit_returnsInconclusive(
      @TestParameter({
            "!(2147483648 in test_all_types.repeated_int32)",
            "!(0.1 in test_all_types.repeated_float)",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    CelVerificationResult result = VERIFIER.isAlwaysTrue(ast);

    assertInconclusive(
        result,
        /* candidate= */ "a counterexample",
        /* expectedSources= */ "lists and maps longer than the unroll limit (5)");
  }

  @Test
  public void isAlwaysTrue_inSelectedRepeatedFieldWithinUnrollLimit_returnsVerified(
      @TestParameter({
            "size(test_all_types.repeated_int32) <= 5"
                + " ? !(2147483648 in test_all_types.repeated_int32) : true",
            "size(test_all_types.repeated_float) <= 2"
                + " ? !(0.1 in test_all_types.repeated_float) : true",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    CelVerificationResult result = VERIFIER.isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void isAlwaysTrue_inSelectedProto2ClosedEnumPastUnrollLimit_returnsInconclusive()
      throws Exception {
    CelAbstractSyntaxTree ast =
        PROTO2_CEL.compile("!(2147483648 in test_all_types.repeated_nested_enum)").getAst();

    CelVerificationResult result = PROTO2_VERIFIER.isAlwaysTrue(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
    assertThat(result.reason()).contains("lists and maps longer than the unroll limit (5)");
  }

  @Test
  public void isSatisfiable_customStructTypeSelect_doesNotApplyProtoFieldWidth() throws Exception {
    CelType customStruct =
        StructType.create(
            "custom.Msg", ImmutableSet.of("single_int32"), field -> Optional.of(SimpleType.INT));
    Cel cel =
        celWithTypes(customStruct)
            .toCelBuilder()
            .addVar("custom_msg", StructTypeReference.create("custom.Msg"))
            .build();
    CelVerifier verifier = CelVerifierFactory.newVerifier(cel).build();
    CelAbstractSyntaxTree ast = cel.compile("custom_msg.single_int32 == 2147483648").getAst();

    CelVerificationResult result = verifier.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void isSatisfiable_partialProtoTypeMask_undeclaredFieldDoesNotFail() throws Exception {
    ProtoMessageType baseType =
        (ProtoMessageType) TYPE_PROVIDER.findType("cel.expr.conformance.proto3.TestAllTypes").get();
    ProtoMessageType partialType = baseType.withVisibleFields(ImmutableSet.of("oneof_bool"));
    Cel cel =
        CelFactory.plannerCelBuilder()
            .addMessageTypes(TestAllTypes.getDescriptor())
            .setTypeProvider(new SingleTypeProvider(partialType))
            .addVar("test_all_types", partialType)
            .build();
    CelVerifier verifier = CelVerifierFactory.newVerifier(cel).build();
    CelAbstractSyntaxTree ast = CEL.compile("test_all_types.single_int32 == 1").getAst();

    CelVerificationResult result = verifier.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void isSatisfiable_unverifiedUnmodeledMessageSelect_reportsUnmodeledMessageSource(
      @TestParameter({
            "TestAllTypes{repeated_nested_message: [dyn_var]}"
                + ".repeated_nested_message[0].bb == 2147483648",
            "TestAllTypes{repeated_nested_message: [dyn_var]}"
                + ".repeated_nested_message[0].?bb == optional.of(2147483648)",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    CelVerificationResult result = VERIFIER.isSatisfiable(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
    assertThat(result.reason()).contains("messages of types the type provider doesn't declare");
  }

  @Test
  public void isSatisfiable_knownTypeNamePreservedWithJsonIntConversion() throws Exception {
    Cel cel =
        CelFactory.plannerCelBuilder()
            .addCompilerLibraries(CelOptionalLibrary.INSTANCE)
            .addMessageTypes(
                CEL.getDescriptorPool().findDescriptor("google.protobuf.ListValue").get())
            .addVar("d", SimpleType.DYN)
            .addVar("y", SimpleType.DYN)
            .addVar("x", SimpleType.INT)
            .build();
    CelAbstractSyntaxTree ast =
        cel.compile(
                "d == type(y) && (d in [int, uint, double, bool, string, bytes, null_type, list,"
                    + " map, type, optional_type, google.protobuf.Timestamp,"
                    + " google.protobuf.Duration, google.protobuf.ListValue, google.protobuf.Value,"
                    + " google.protobuf.Struct] ?"
                    + " (google.protobuf.ListValue{values: [x]}[0] > 9007199254740990.0) :"
                    + " (x == -9007199254740992))")
            .getAst();

    CelVerificationResult result = checkedVerifier(cel).build().isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
    assertThat(result.message())
        .containsMatch(
            "d = (int|uint|double|bool|string|bytes|null_type|list|map|type|optional_type"
                + "|google\\.protobuf\\.(Timestamp|Duration|ListValue|Value|Struct))\n");
    assertThat(result.message()).contains("x = 9007199254740991");
  }

  @Test
  public void isSatisfiable_jsonNegativeSafeIntBoundary_returnsVerified() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile("TestAllTypes{single_value: x}.single_value < -9007199254740990.0").getAst();

    CelVerificationResult result = VERIFIER.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
    assertThat(result.message()).contains("x = -9007199254740991");
  }

  @Test
  public void isAlwaysTrue_jsonSafeIntBoundaries_returnsVerified(
      @TestParameter({
            "TestAllTypes{single_value: -9007199254740992}.single_value == '-9007199254740992'",
            "x == -9007199254740991"
                + " ? TestAllTypes{single_value: x}.single_value == -9007199254740991.0 : true",
            "x == 9007199254740991"
                + " ? TestAllTypes{single_value: x}.single_value == 9007199254740991.0 : true",
            "TestAllTypes{single_value: 9007199254740992}.single_value == '9007199254740992'",
            "TestAllTypes{single_value: 18446744073709551615u}.single_value"
                + " == '18446744073709551615'",
            "x != 0 || 1.0 / dyn(TestAllTypes{single_value: x}.single_value) != -1.0 / 0.0",
            "u != 0u || 1.0 / dyn(TestAllTypes{single_value: u}.single_value) != -1.0 / 0.0",
            "y != 0 || 1.0 / dyn(TestAllTypes{list_value: [x, y]}.list_value[1]) != -1.0 / 0.0",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    assertExact(VERIFIER.isAlwaysTrue(ast), VerificationStatus.VERIFIED);
  }

  @Test
  public void isSatisfiable_anyTimestampAtJavaBounds_returnsVerified(
      @TestParameter({
            "type(test_all_types.single_any) == google.protobuf.Timestamp"
                + " && int(test_all_types.single_any) == 31556889864403199",
            "type(test_all_types.single_any) == google.protobuf.Timestamp"
                + " && int(test_all_types.single_any) == -31557014167219200",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    assertExact(UNCHECKED_VERIFIER.isSatisfiable(ast), VerificationStatus.VERIFIED);
  }

  @Test
  public void isSatisfiable_anyDurationBeyondCelRange_returnsVerified(
      @TestParameter({
            "type(test_all_types.single_any) == google.protobuf.Duration"
                + " && test_all_types.single_any > google.protobuf.Duration{seconds: 315576000000,"
                + " nanos: 999999999}",
            "type(test_all_types.single_any) == google.protobuf.Duration"
                + " && test_all_types.single_any < google.protobuf.Duration{seconds: -315576000000,"
                + " nanos: -999999999}",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    assertExact(UNCHECKED_VERIFIER.isSatisfiable(ast), VerificationStatus.VERIFIED);
  }

  @Test
  public void isAlwaysTrue_scalarContainerWithinUnrollLimit_isExact(
      @TestParameter({
            "size(ls) == 1 ? dyn(ls) != ['bad'] : true",
            "size(ms) == 1 && 'a' in ms ? dyn(ms) != {'a': 'bad'} : true",
            "opt.hasValue() ? dyn(opt) != optional.of('bad') : true",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CONTAINER_TRUNCATION_CEL.compile(expr).getAst();

    assertExact(CONTAINER_TRUNCATION_VERIFIER.isAlwaysTrue(ast), VerificationStatus.VERIFIED);
  }

  @Test
  public void isAlwaysTrue_truncatedNestedContainerInDynEquality_inconclusive(
      @TestParameter({
            "size(lls) == 1 && size(lls[0]) == 2 ? dyn(lls) != [[1, 'bad']] : true",
            "size(lms) == 1 && size(lms[0]) == 2 && 'a' in lms[0]"
                + " ? dyn(lms) != [{'a': 1, 'b': 'bad'}] : true",
            "size(mls) == 1 && 'a' in mls && size(mls['a']) == 2"
                + " ? dyn(mls) != {'a': [1, 'bad']} : true",
            "size(mms) == 1 && 'a' in mms && size(mms['a']) == 2 && 'x' in mms['a']"
                + " ? dyn(mms) != {'a': {'x': 1, 'y': 'bad'}} : true",
            "opt_ls.hasValue() && size(opt_ls.value()) == 2"
                + " ? dyn(opt_ls) != optional.of([1, 'bad']) : true",
            "opt_ms.hasValue() && size(opt_ms.value()) == 2 && 'a' in opt_ms.value()"
                + " ? dyn(opt_ms) != optional.of({'a': 1, 'b': 'bad'}) : true",
            "opt_opt_ls.hasValue() && opt_opt_ls.value().hasValue()"
                + " && size(opt_opt_ls.value().value()) == 2"
                + " ? dyn(opt_opt_ls) != optional.of(optional.of([1, 'bad'])) : true",
            "size(bool_list) == 2"
                + " ? dyn(TestAllTypes{repeated_list_value: [bool_list, dyn(null)]}"
                + ".repeated_list_value) != [[true, 'bad']] : true",
            "size(string_string_map) == 2 && 'a' in string_string_map"
                + " ? dyn(TestAllTypes{map_string_struct: {'k': string_string_map,"
                + " 'n': dyn(null)}}.map_string_struct) != {'k': {'a': '1', 'b': 1}} : true",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CONTAINER_TRUNCATION_CEL.compile(expr).getAst();

    CelVerificationResult result = CONTAINER_TRUNCATION_VERIFIER.isAlwaysTrue(ast);

    assertInconclusive(
        result,
        /* candidate= */ "a counterexample",
        "lists and maps longer than the unroll limit (1)");
  }

  private static Cel containerTruncationTestCel() {
    ListType intList = ListType.create(SimpleType.INT);
    MapType intMap = MapType.create(SimpleType.STRING, SimpleType.INT);
    return CEL.toCelBuilder()
        .addVar("ls", intList)
        .addVar("ms", intMap)
        .addVar("opt", OptionalType.create(SimpleType.INT))
        .addVar("lls", ListType.create(intList))
        .addVar("lms", ListType.create(intMap))
        .addVar("mls", MapType.create(SimpleType.STRING, intList))
        .addVar("mms", MapType.create(SimpleType.STRING, intMap))
        .addVar("opt_ls", OptionalType.create(intList))
        .addVar("opt_ms", OptionalType.create(intMap))
        .addVar("opt_opt_ls", OptionalType.create(OptionalType.create(intList)))
        .build();
  }

  @Test
  public void isSatisfiable_nonEmptyContainersWithoutEmptyValue_isExact() throws Exception {
    Cel cel =
        CEL.toCelBuilder()
            .addVar("dyn_key_int_map", MapType.create(SimpleType.DYN, SimpleType.INT))
            .addVar("opt_int", OptionalType.create(SimpleType.INT))
            .build();
    CelAbstractSyntaxTree ast =
        cel.compile("size(dyn_key_int_map) == 1 && !('a' in dyn_key_int_map) && opt_int.hasValue()")
            .getAst();

    CelVerificationResult result = CelVerifierFactory.newVerifier(cel).build().isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  private static CelWitness.Variable generateWitness(
      String name, BiFunction<CelZ3TypeSystem, Expr<?>, BoolExpr> constraint) {
    try (Context ctx = new Context()) {
      CelZ3TypeSystem typeSystem =
          new CelZ3TypeSystem(
              ctx, /* parameterizeUnknowns= */ false, /* typeNames= */ ImmutableSet.of());
      Expr<?> variable = ctx.mkConst(name, typeSystem.celValueSort());
      Solver solver = ctx.mkSolver();
      solver.add(constraint.apply(typeSystem, variable));
      assertThat(solver.check()).isEqualTo(Status.SATISFIABLE);
      return CelZ3CounterexampleGenerator.generate(
              ctx,
              typeSystem,
              solver.getModel(),
              /* comprehensionUnrollLimit= */ 5,
              ImmutableSet.of(variable))
          .variables()
          .get(name);
    }
  }

  @Test
  public void isSatisfiable_listAtDisplayLimit_displaysAllElements() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile("int_list == [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15]").getAst();

    CelVerificationResult result = VERIFIER.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
    assertThat(result.message())
        .endsWith("int_list = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15]");
  }

  @Test
  public void isSatisfiable_listPastDisplayLimit_elidesRemainingElements() throws Exception {
    // Within the unroll limit the whole list is extracted, so the display must still elide it.
    CelVerifier verifier = checkedVerifier(CEL).setComprehensionUnrollLimit(16).build();
    CelAbstractSyntaxTree ast =
        CEL.compile("int_list == [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16]").getAst();

    CelVerificationResult result = verifier.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
    assertThat(result.message())
        .endsWith(
            "int_list = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, ... (1 more"
                + " elements)]");
  }

  @Test
  public void isSatisfiable_mapNoContainerError_returnsSatisfyingModel() throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile("string_int_map.size() == 1").getAst();

    CelVerificationResult result = VERIFIER.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
    assertThat(result.message()).contains("Condition is satisfiable.");
    assertThat(result.message()).contains("Satisfying input:");
    assertThat(result.message()).contains("string_int_map = {");
    assertThat(result.message()).doesNotContain("Error");
  }

  @Test
  public void isSatisfiable_listNoContainerError_returnsSatisfyingModel() throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile("dyn_list.size() == 1").getAst();

    CelVerificationResult result = VERIFIER.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
    assertThat(result.message()).contains("Condition is satisfiable.");
    assertThat(result.message()).contains("Satisfying input:");
    assertThat(result.message()).contains("dyn_list = [");
    assertThat(result.message()).doesNotContain("Error");
  }

  @Test
  public void isSatisfiable_dynMapNoContainerError_returnsSatisfyingModel() throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile("dyn_map.size() == 1").getAst();

    CelVerificationResult result = VERIFIER.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
    assertThat(result.message()).contains("Condition is satisfiable.");
    assertThat(result.message()).contains("Satisfying input:");
    assertThat(result.message()).contains("dyn_map = {");
    assertThat(result.message()).doesNotContain("Error");
  }

  @Test
  public void counterexample_nullValueFormattedAsNull() throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile("unknown_var == 3u && request == null").getAst();

    CelVerificationResult result = VERIFIER.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
    assertThat(result.message()).contains("request = null");
  }

  @Test
  public void counterexample_mapFormattedCorrectly() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile("string_int_map.size() == 2 && string_int_map['a'] == 1").getAst();

    CelVerificationResult result = VERIFIER.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
    assertThat(result.message()).containsMatch("string_int_map = \\{[^}]*,[^}]*\\}");
    assertThat(result.message()).contains("\"a\": 1");
  }

  private enum CounterexampleNeverErrorTestCase {
    DYN_LIST_REFLEXIVITY("dyn_list.size() == 1 ? dyn_list[0] == dyn_list[0] : true"),
    DYN_MAP_REFLEXIVITY("dyn_map.size() == 1 ? dyn_map[1] == dyn_map[1] : true"),
    DYN_LIST_ELEMENT("size(dyn_list) == 1 && dyn_list[0] == 'impossible_value'"),
    DYN_MAP_VALUE("size(dyn_map) == 1 && dyn_map['a'] == 'impossible_value'"),
    STRUCT_FIELD_VALUE("test_all_types.single_int64 == 12345 && false"),
    ;

    final String expr;

    CounterexampleNeverErrorTestCase(String expr) {
      this.expr = expr;
    }
  }

  @Test
  public void isAlwaysTrue_counterexampleNeverContainsError(
      @TestParameter CounterexampleNeverErrorTestCase testCase) throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(testCase.expr).getAst();

    CelVerificationResult result = VERIFIER.isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VIOLATED);
    assertThat(result.message()).doesNotContain("Error");
  }

  @Test
  public void isSatisfiable_unconditional_returnsUnconditionalMessage() throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile("1 + 1 == 2").getAst();

    CelVerificationResult result = VERIFIER.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
    assertThat(result.message())
        .isEqualTo(
            "Condition is satisfiable. (The expression is satisfiable unconditionally, regardless"
                + " of input state)");
  }

  private enum ApproximationSourceTestCase {
    PARTIALLY_MODELED_FUNCTION("int(string_var) == 5", "calls to `int`"),
    // `type` is exact; only its argument is approximate.
    APPROXIMATE_ARGUMENT("type(int(string_var)) == int", "calls to `int`"),
    APPROXIMATE_ARGUMENT_OF_UNCONDITIONAL_SOURCE(
        "type(string_var.matches('a')) == bool", "calls to `matches`"),
    UNROLL_LIMIT(
        "size(int_list) == 7 && int_list[6] == 1",
        "lists and maps longer than the unroll limit (5)"),
    MULTIPLE_SOURCES(
        "int(string_var) == 5 && size(int_list) == 7 && int_list[6] == 1",
        "calls to `int`, lists and maps longer than the unroll limit (5)"),
    // Still approximate within the unroll limit, so `int` is a source of its own.
    APPROXIMATE_FUNCTION_OF_APPROXIMATE_ARGUMENT(
        "size(dyn_list) == 7 && type(dyn_list[6]) == string && int(dyn_list[6]) == 5",
        "lists and maps longer than the unroll limit (5), calls to `int`"),
    SHORT_CIRCUITED_CALL(
        "(false && string_var.matches('a')) || (size(int_list) == 7 && int_list[6] == 1)",
        "lists and maps longer than the unroll limit (5)"),
    SHORT_CIRCUITED_CALL_AMONG_SOURCES(
        "(false && string_var.matches('a'))"
            + " || (size(int_list) == 7 && int_list[6] == 1 && int(string_var) == 5)",
        "lists and maps longer than the unroll limit (5), calls to `int`"),
    UNTAKEN_BRANCH(
        "size(int_list) == 7 && (b ? int_list[6] == 1 : int(string_var) == 5) && !b",
        "calls to `int`"),
    DYN_RANGE_EXISTS("dyn_var.exists(e, e == 1)", "comprehensions over `dyn` values"),
    DYN_RANGE_ALL("dyn_var.all(e, e > 0)", "comprehensions over `dyn` values"),
    DYN_RANGE_MAP("dyn_var.map(e, e) == [1]", "comprehensions over `dyn` values"),
    DYN_LIST_RANGE("dyn(int_list).exists(e, e == 1)", "comprehensions over `dyn` values"),
    DYN_MAP_RANGE("dyn(string_int_map).exists(k, k == 'a')", "comprehensions over `dyn` values"),
    SHORT_CIRCUITED_LOOP_CONDITION(
        "(false && int_list.first_elem() == 1) || dyn_var.exists(e, e == 1)",
        "comprehensions over `dyn` values"),
    CHAINED_DYN_RANGE(
        "dyn(dyn_var.map(e, e)).exists(x, x == 1)", "comprehensions over `dyn` values"),
    CUSTOM_COMPREHENSION_LOOP_CONDITION(
        "int_list == [1, 2] && int_list.first_elem() == 1", "comprehensions with a loop condition"),
    OPTIONAL_SELECT_WITH_AXIOM(
        "(false && string_int_map.?k.hasValue()) || int(string_var) == 5", "calls to `int`"),
    INT_DOUBLE_IN_LISTS(
        "size(dyn_list) == 1 && size(dyn_var) == 1 && dyn_list[0] + 1 == 2"
            + " && dyn_var[0] + 1.0 == 2.0 && dyn_list == dyn_var",
        "comparisons of ints with doubles read out of lists and maps"),
    LISTS_IN_LISTS(
        "size(dyn_list) == 1 && size(dyn_var) == 1 && type(dyn_list[0]) == list"
            + " && dyn_list == dyn_var",
        "comparisons of lists, maps, messages or optionals read out of lists and maps"),
    DYN_LIST_VARIABLES(
        "size(dyn_var) == 1 && dyn_var[0] == 1 && dyn_var == dyn_var2",
        "comparisons of lists, maps or optionals typed dyn"),
    DYN_OPTIONAL_VARIABLES(
        "dyn_var.hasValue() && dyn_var == dyn_var2",
        "comparisons of lists, maps or optionals typed dyn"),
    OPTIONAL_VALUES_TYPED_DYN(
        "size(dyn_var) == 1 && dyn_var[0] == 1 && opt_dyn_var == optional.of(dyn_var)",
        "comparisons of lists, maps or optionals typed dyn"),
    UNVERIFIED_LIST_MAP_TAIL(
        "type(TestAllTypes{repeated_nested_message: [0, 1, 2, 3, 4, 5].map(i,"
            + " i < 5 ? dyn(TestAllTypes.NestedMessage{}) :"
            + " dyn(TestAllTypes{}))}.repeated_nested_message[5]) == TestAllTypes",
        "lists and maps longer than the unroll limit (5)"),
    UNVERIFIED_LIST_VAR_TAIL(
        "size(dyn_list) == 6 && dyn_list.all(i, e, i == 5 || type(e) =="
            + " TestAllTypes.NestedMessage) && type(TestAllTypes{repeated_nested_message:"
            + " dyn_list}.repeated_nested_message[5]) == TestAllTypes",
        "lists and maps longer than the unroll limit (5)"),
    UNMODELED_MESSAGE_ABSENT_FIELD(
        "!has(dyn_var.unknown_field) && dyn_var.unknown_field == 0",
        "messages of types the type provider doesn't declare"),
    STRUCT_TRUNCATED_LIST_VALUE(
        "TestAllTypes{list_value: bool_list} == TestAllTypes{list_value: [true, true, true, true,"
            + " true, 'bad']}",
        "lists and maps longer than the unroll limit (5)"),
    STRUCT_TRUNCATED_SINGLE_VALUE(
        "TestAllTypes{single_value: bool_list} == TestAllTypes{single_value: [true, true, true,"
            + " true, true, 'bad']}",
        "lists and maps longer than the unroll limit (5)"),
    STRUCT_TRUNCATED_SINGLE_STRUCT(
        "TestAllTypes{single_struct: string_string_map} == TestAllTypes{single_struct: {'a': '1',"
            + " 'b': '2', 'c': '3', 'd': '4', 'e': '5', 'f': true}}",
        "lists and maps longer than the unroll limit (5)"),
    STRUCT_TRUNCATED_MAP_LITERAL_VALUE(
        "TestAllTypes{single_struct: {'a': bool_list}} == TestAllTypes{single_struct: {'a': [true,"
            + " true, true, true, true, 'bad']}}",
        "lists and maps longer than the unroll limit (5)"),
    STRUCT_TRUNCATED_NULL_PRUNED_LIST(
        "TestAllTypes{repeated_list_value: [bool_list, dyn(null)]} =="
            + " TestAllTypes{repeated_list_value: [[true, true, true, true, true, 'bad'],"
            + " dyn(null)]}",
        "lists and maps longer than the unroll limit (5)"),
    STRUCT_TRUNCATED_NULL_PRUNED_MAP(
        "TestAllTypes{map_string_struct: {'a': string_string_map, 'b': dyn(null)}} =="
            + " TestAllTypes{map_string_struct: {'a': {'a': '1', 'b': '2', 'c': '3', 'd': '4',"
            + " 'e': '5', 'f': true}, 'b': dyn(null)}}",
        "lists and maps longer than the unroll limit (5)"),
    LIST_OF_STRUCT_TRUNCATED_LIST_VALUE(
        "[TestAllTypes{list_value: bool_list}] == [TestAllTypes{list_value: [true, true, true,"
            + " true, true, 'bad']}]",
        "lists and maps longer than the unroll limit (5)"),
    ANY_LITERAL(
        "google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Int64Value'} == 0",
        "unpacking google.protobuf.Any literals"),
    ESCAPED_MAP_LITERAL_ITERATION_ORDER(
        "cel.bind(m, {'a': 1, 'b': 2}, m.map(k, k) == ['b', 'a'])", "map iteration order"),
    TRUNCATED_MAP_COMPREHENSION_ORDER(
        "size(string_int_map) > 5 && string_int_map.map(k, k) == ['a']",
        "lists and maps longer than the unroll limit (5)"),
    JSON_VALUE_TIMESTAMP(
        "TestAllTypes{single_value: timestamp(1)}.single_value == '1970-01-01T00:00:01Z'",
        "converting values to JSON"),
    JSON_VALUE_FIELD_MASK(
        "TestAllTypes{single_value: google.protobuf.FieldMask{paths: ['a_b']}}.single_value =="
            + " 'aB'",
        "converting values to JSON"),
    JSON_OUT_OF_RANGE_ANY_TIMESTAMP(
        "test_all_types.single_any > google.protobuf.Timestamp{seconds: 253402300799, nanos:"
            + " 999999999} && has(TestAllTypes{single_value: test_all_types.single_any}"
            + ".single_value)",
        "converting values to JSON"),
    JSON_ANY_EMPTY_VAR_EQ_MAP(
        "TestAllTypes{single_any: empty_msg}.single_any == {}",
        "whether google.protobuf.Empty converts to {}"),
    EMPTY_IN_ANY(
        "has(test_all_types.single_any) && type(test_all_types.single_any) =="
            + " google.protobuf.Empty",
        "whether google.protobuf.Empty converts to {}"),
    JSON_VALUE_EMPTY_MAP(
        "size(empty_map) == 1 && TestAllTypes{single_value: empty_map}.single_value == {'a': {}}",
        "whether google.protobuf.Empty converts to {}"),
    EMPTY_IN_STRUCT_MAP(
        "has(test_all_types.single_struct.f) && size(test_all_types.single_struct) <= 5"
            + " && type(test_all_types.single_struct.f) == google.protobuf.Empty",
        "whether google.protobuf.Empty converts to {}"),
    EMPTY_IN_DYN_SELECT(
        "has(test_all_types.single_any) && type(test_all_types.single_any) == map"
            + " && size(test_all_types.single_any) <= 5"
            + " && type(test_all_types.single_any.f) == google.protobuf.Empty",
        "whether google.protobuf.Empty converts to {}"),
    EMPTY_IN_REPEATED_ANY(
        "test_all_types.repeated_any.exists(e, type(e) == google.protobuf.Empty)",
        "whether google.protobuf.Empty converts to {}"),
    EMPTY_IN_DYN_SELECT_REPEATED_ANY(
        "size(dyn(test_all_types).repeated_any) == 1"
            + " && type(dyn(test_all_types).repeated_any[0]) == google.protobuf.Empty",
        "whether google.protobuf.Empty converts to {}"),
    EMPTY_IN_DYN_OPTIONAL_VALUE(
        "type(dyn_var) == optional_type && dyn_var.hasValue()"
            + " && type(dyn_var.value()) == google.protobuf.Empty",
        "whether google.protobuf.Empty converts to {}"),
    EMPTY_IN_DYN_OPTIONAL_OR_VALUE(
        "type(dyn_var) == optional_type && dyn_var.hasValue()"
            + " && type(dyn_var.orValue(1)) == google.protobuf.Empty",
        "whether google.protobuf.Empty converts to {}"),
    EMPTY_IN_DYN_OPTIONAL_OR_CHAIN(
        "type(dyn_var) == optional_type && dyn_var.hasValue()"
            + " && type(dyn_var.or(optional.none()).value()) == google.protobuf.Empty",
        "whether google.protobuf.Empty converts to {}"),
    JSON_DEEP_CONTAINER_DEPTH_CAPPED(
        "TestAllTypes{single_value: [[[[1]]]]}.single_value == [[[[1.0]]]]",
        "converting values to JSON"),
    TRUNCATED_STRUCT_MAP(
        "size(string_string_map) == 6 && TestAllTypes{single_struct: string_string_map} =="
            + " TestAllTypes{single_struct: {'a': '', 'b': '', 'c': '', 'd': '', 'e': '', 'f':"
            + " 1}}",
        "lists and maps longer than the unroll limit (5)"),
    TRUNCATED_STRUCT_NESTED_LIST(
        "size(string_list) == 6 && TestAllTypes{single_struct: {'a': string_list}} =="
            + " TestAllTypes{single_struct: {'a': ['', '', '', '', '', 1]}}",
        "lists and maps longer than the unroll limit (5)"),
    TRUNCATED_REPEATED_LIST_VALUE_WITH_NULL(
        "size(string_list) == 6 && TestAllTypes{repeated_list_value: [string_list, dyn(null)]}"
            + " == TestAllTypes{repeated_list_value: [['', '', '', '', '', 1], dyn(null)]}",
        "lists and maps longer than the unroll limit (5)"),
    TRUNCATED_MAP_STRING_STRUCT_WITH_NULL(
        "size(string_string_map) == 6 && TestAllTypes{map_string_struct: {'a':"
            + " string_string_map, 'b': dyn(null)}} == TestAllTypes{map_string_struct: {'a':"
            + " {'a': '', 'b': '', 'c': '', 'd': '', 'e': '', 'f': 1}, 'b': dyn(null)}}",
        "lists and maps longer than the unroll limit (5)"),
    DYN_SELECT_LIST_COMPREHENSION_OUT_OF_RANGE_INT(
        "type(dyn_var) == map && 'l' in dyn_var"
            + " && dyn_var.l.exists(x, type(x) == int && x > 9223372036854775807)",
        "comprehensions over `dyn` values"),
    ;

    private final String expr;
    private final String expectedSources;

    ApproximationSourceTestCase(String expr, String expectedSources) {
      this.expr = expr;
      this.expectedSources = expectedSources;
    }
  }

  @Test
  public void isSatisfiable_approximate_listsApproximationSources(
      @TestParameter ApproximationSourceTestCase testCase) throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(testCase.expr).getAst();

    CelVerificationResult result = UNCHECKED_VERIFIER.isSatisfiable(ast);

    assertInconclusive(result, /* candidate= */ "a satisfying input", testCase.expectedSources);
  }

  private enum UninterpretedFunctionSourceTestCase {
    TWO_FUNCTIONS("f(x) == 1 && g(y) == 2", "calls to `f`, calls to `g`"),
    SHORT_CIRCUITED_FUNCTION("(false && f(x) == 1) || g(y) == 2", "calls to `g`"),
    SAME_FUNCTION_TWICE("f(x) == 1 && f(y) == 2", "calls to `f`");

    private final String expr;
    private final String expectedSources;

    UninterpretedFunctionSourceTestCase(String expr, String expectedSources) {
      this.expr = expr;
      this.expectedSources = expectedSources;
    }
  }

  @Test
  public void isSatisfiable_uninterpretedFunctions_listsApproximationSources(
      @TestParameter UninterpretedFunctionSourceTestCase testCase) throws Exception {
    CelCompiler celCompiler =
        CEL.toCompilerBuilder()
            .addFunctionDeclarations(
                CelFunctionDecl.newFunctionDeclaration(
                    "f",
                    CelOverloadDecl.newGlobalOverload("f_int", SimpleType.INT, SimpleType.INT)),
                CelFunctionDecl.newFunctionDeclaration(
                    "g",
                    CelOverloadDecl.newGlobalOverload("g_int", SimpleType.INT, SimpleType.INT)))
            .build();
    CelAbstractSyntaxTree ast = celCompiler.compile(testCase.expr).getAst();

    CelVerificationResult result = UNCHECKED_VERIFIER.isSatisfiable(ast);

    assertInconclusive(result, /* candidate= */ "a satisfying input", testCase.expectedSources);
  }

  @Test
  public void isSatisfiable_approximate_returnsPotentialSatisfyingInput() throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile("int('123') == 123 ? x > 5 : false").getAst();

    CelVerificationResult result = UNCHECKED_VERIFIER.isSatisfiable(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
    assertThat(result.message()).contains("Inconclusive: a satisfying input may exist");
    assertThat(result.message()).contains("Potential satisfying input:");
    assertThat(result.message()).containsMatch("x = (?:[6-9]|[1-9]\\d+)");
  }

  private enum IsSatisfiableInconclusiveTestCase {
    STRUCT_LITERAL_OPTIONAL_TRUNCATED_COMPREHENSION(
        "size(int_list) == 6 && TestAllTypes{?single_int64: int_list.map(e, e) == [1, 2, 3, 4, 5,"
            + " 6] ? optional.of(1) : optional.none()} == TestAllTypes{}"),
    JSON_VALUE_OPTIONAL_TRUNCATED_COMPREHENSION(
        "size(int_list) == 6 && google.protobuf.Value{?number_value: int_list.map(e, e) == [1, 2,"
            + " 3, 4, 5, 6] ? optional.of(1.0) : optional.none()} == null"),
    OPTIONAL_OR_VALUE_EMPTY_RECEIVER_APPROXIMATE_ALTERNATIVE(
        "optional.none().orValue(int('123')) == 7"),
    OPTIONAL_OR_VALUE_APPROXIMATE_RECEIVER("optional.of(int('123')).orValue(1) == 7"),
    OPTIONAL_OR_EMPTY_RECEIVER_APPROXIMATE_ALTERNATIVE(
        "optional.none().or(optional.of(int('123'))) == optional.of(7)"),
    // A list of nullable ints may hold null past the unroll limit.
    NULL_IN_NULLABLE_LIST_PAST_UNROLL_LIMIT(
        "size(nullable_int_list) == 6 && nullable_int_list[0] != null && nullable_int_list[1] !="
            + " null && nullable_int_list[2] != null && nullable_int_list[3] != null"
            + " && nullable_int_list[4] != null && null in nullable_int_list"),
    // `in` on a list that isn't a literal is approximate past the unroll limit.
    DYNAMIC_VAR_NOT_IN_LIST("dyn_var == 1.5 && !(dyn_var in dyn_list) && size(dyn_list) == 6"),
    // `in` compares an int with doubles read out of lists that aren't literals approximately.
    DYN_IN_LIST_OUT_OF_RANGE_CROSS_TYPE_CANDIDATE(
        "size(dyn_var + []) == 1"
            + " && ((-1 in dyn_var && dyn_var != ([-1] + []))"
            + " || (18446744073709551615u in dyn_var"
            + " && dyn_var != ([18446744073709551615u] + [])))"),
    // Well-known types are never messages, and other message types may have the field.
    DYN_MESSAGE_FIELD_OF_UNKNOWN_TYPE("type(dyn_var) != map && dyn_var.type_url == ''"),
    MASKED_BY_BMC("int_list == [1, 2, 3, 4, 5, 6] ? int_list.exists(x, x == 42) : false"),
    MASKED_BY_BMC_ALL("int_list == [1, 2, 3, 4, 5, 6] ? int_list.all(x, x > 0) : false"),
    MASKED_BY_BMC_FILTER(
        "int_list == [1, 2, 3, 4, 5, 6] ? size(int_list.filter(x, x > 2)) == 3 : false"),
    MASKED_BY_BMC_MAP(
        "string_int_map == {'a':1, 'b':2, 'c':3, 'd':4, 'e':5, 'f':6} ? string_int_map.exists(k,"
            + " k == 'g') : false"),
    APPROXIMATED_STRING_TO_INT("int('123') == 123"),
    APPROXIMATED_DYN_WRAPPED_CONVERSION("dyn(int('123')) == 123"),
    APPROXIMATED_DOUBLE_TO_INT("int(1.5) == 1"),
    APPROXIMATED_INT_TO_STRING("string(123) == '123'"),
    APPROXIMATED_RANGE("int('123') > 100 && int('123') < 200"),
    APPROXIMATED_BRANCHING("int('123') == 123 ? x > 5 : false"),
    // The exact pass refines its candidate away; its assertions mustn't leak into the next pass.
    APPROXIMATED_AFTER_REFINEMENT("(dyn(x) == d && d == 1.5) || int(string_var) == 5"),
    APPROXIMATED_STRING_TO_INT_CONSTRAINED("string_var == 'abc' && int(string_var) == 5"),
    APPROXIMATED_STRING_TO_DOUBLE_NAN("double('NaN') != double('NaN')"),
    // int('x') errors at runtime, so type() of an approximate argument is approximate too.
    APPROXIMATED_TYPE_OF_CONVERSION("type(int('1')) == int"),
    APPROXIMATED_TYPE_OF_CONSTRAINED_CONVERSION(
        "string_var == 'abc' && type(int(string_var)) == int"),
    // Containers are only type-constrained up to the unroll limit, so observing one through dyn may
    // expose an element beyond it that violates the static type.
    BEYOND_BMC_LIMIT_DYN_LIST_LITERAL_EQUALITY(
        "int_list == dyn([1, 2, 3, 4, 5, dyn('not_an_int')])"),
    BEYOND_BMC_LIMIT_DYN_NESTED_LIST_LITERAL_EQUALITY(
        "nested_list == dyn([[1, 2, 3, 4, 5, dyn('not_an_int')]])"),
    // 1 == 1u holds without the inner lists being equal terms, so the flags aren't tied by EUF.
    BEYOND_BMC_LIMIT_NESTED_LIST_CROSS_TYPE_LITERAL_EQUALITY(
        "size(nested_list) == 1 && dyn(nested_list) == [[1u, 2, 3, 4, 5, dyn('not_an_int')]]"),
    BEYOND_BMC_LIMIT_DYN_MAP_LITERAL_EQUALITY(
        "string_int_map == dyn({'a': 1, 'b': 2, 'c': 3, 'd': 4, 'e': 5, 'f': dyn('not_an_int')})"),
    BEYOND_BMC_LIMIT_DYN_NESTED_MAP_VALUE_EQUALITY(
        "dyn(string_int_list_map) == {'a': [1, 2, 3, 4, 5, dyn('not_an_int')]}"),
    BEYOND_BMC_LIMIT_DYN_LIST_LITERAL_ELEMENT_EQUALITY(
        "dyn([int_list]) == [[1, 2, 3, 4, 5, dyn('not_an_int')]]"),
    BEYOND_BMC_LIMIT_DYN_LIST_LITERAL_OPTIONAL_ELEMENT_EQUALITY(
        "dyn([?optional.of(int_list)]) == [[1, 2, 3, 4, 5, dyn('not_an_int')]]"),
    BEYOND_BMC_LIMIT_OPTIONAL_LIST_LITERAL_EQUALITY_WITH_DYN_LIST(
        "size(int_list) == 6 && dyn([?optional.of(int_list)]) == dyn_list"),
    BEYOND_BMC_LIMIT_DYN_MAP_LITERAL_VALUE_EQUALITY(
        "dyn({'a': int_list}) == {'a': [1, 2, 3, 4, 5, dyn('not_an_int')]}"),
    BEYOND_BMC_LIMIT_DYN_MAP_LITERAL_OPTIONAL_VALUE_EQUALITY(
        "dyn({?'a': optional.of(int_list)}) == {'a': [1, 2, 3, 4, 5, dyn('not_an_int')]}"),
    BEYOND_BMC_LIMIT_EQUALITY_WITH_DYN_LIST(
        "int_list == dyn_list && size(dyn_list) == 6 && 'not_an_int' in dyn_list"),
    BEYOND_BMC_LIMIT_DYN_IN_NESTED_LIST(
        "size(nested_list) == 1 && dyn([1, 2, 3, 4, 5, dyn('not_an_int')]) in nested_list"),
    BEYOND_BMC_LIMIT_IN_DYN_LIST_CONCATENATION("'a' in dyn(int_list + [1])"),
    // A long map's type constraint is truncated even if only its key or its value type is known.
    BEYOND_BMC_LIMIT_DYN_VALUE_MAP_IN_LITERAL(
        "dyn(string_dyn_map) in [{'a': 1, 'b': 2, 'c': 3, 'd': 4, 'e': 5, dyn(6): 6}]"),
    // Map presence is only linked to the keys up to the unroll limit.
    BEYOND_BMC_LIMIT_MAP_KEYS_IN(
        "size(string_int_map) == 6 && ['a', 'b', 'c', 'd', 'e', 'f', 'g'].all(k, k in"
            + " string_int_map)"),
    BEYOND_BMC_LIMIT_MAP_KEYS_HAS(
        "size(string_int_map) == 6 && has(string_int_map.a) && has(string_int_map.b) &&"
            + " has(string_int_map.c) && has(string_int_map.d) && has(string_int_map.e) &&"
            + " has(string_int_map.f) && has(string_int_map.g)"),
    BEYOND_BMC_LIMIT_MAP_KEYS_OPTIONAL_SELECT(
        "size(string_int_map) == 6 && string_int_map.?a.hasValue() &&"
            + " string_int_map.?b.hasValue() && string_int_map.?c.hasValue() &&"
            + " string_int_map.?d.hasValue() && string_int_map.?e.hasValue() &&"
            + " string_int_map.?f.hasValue() && string_int_map.?g.hasValue()"),
    JSON_VALUE_DYN_EMPTY_CONVERTS_TO_MAP(
        "dyn_var == google.protobuf.Empty{} && TestAllTypes{single_value: dyn_var}.single_value =="
            + " {}"),
    JSON_VALUE_DYN_FIELD_MASK_CONVERTS_TO_STRING(
        "dyn_var == google.protobuf.FieldMask{paths: ['a_b']} && type(TestAllTypes{single_value:"
            + " dyn_var}.single_value) == string"),
    JSON_NESTED_LIST_TRUNCATED_TYPE_CONSTRAINT(
        "TestAllTypes{list_value: nested_bool_list} == TestAllTypes{list_value: [[true, true,"
            + " true, true, true, 1]]}"),
    JSON_NESTED_MAP_TRUNCATED_TYPE_CONSTRAINT(
        "TestAllTypes{single_struct: string_bool_list_map} == TestAllTypes{single_struct: {'a':"
            + " [true, true, true, true, true, 1]}}"),
    JSON_MAP_LITERAL_TRUNCATED_TYPE_CONSTRAINT(
        "size(bool_list) == 6 && has(TestAllTypes{single_struct: {'a': bool_list}}.single_struct)"),
    ;

    private final String expr;

    private IsSatisfiableInconclusiveTestCase(String expr) {
      this.expr = expr;
    }
  }

  @Test
  public void isSatisfiable_inconclusive(@TestParameter IsSatisfiableInconclusiveTestCase testCase)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(testCase.expr).getAst();

    CelVerificationResult result = UNCHECKED_VERIFIER.isSatisfiable(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
  }

  private enum JsonBudgetTestCase {
    DEEP_INT_LIST(
        ListType.create(ListType.create(ListType.create(SimpleType.INT))),
        3,
        "TestAllTypes{single_value: val}.single_value == val"),
    DEEP_INT_LIST_BAILS_AT_CONTAINER(
        ListType.create(ListType.create(ListType.create(SimpleType.INT))),
        3,
        "size(val) == 1 ? type(TestAllTypes{single_value: [val]}.single_value[0][0]) =="
            + " list : true"),
    DEEP_INT_MAP(
        MapType.create(
            SimpleType.STRING,
            MapType.create(SimpleType.STRING, MapType.create(SimpleType.STRING, SimpleType.INT))),
        3,
        "TestAllTypes{single_value: val}.single_value == val"),
    DEEP_INT_MAP_BAILS_AT_CONTAINER(
        MapType.create(
            SimpleType.STRING,
            MapType.create(SimpleType.STRING, MapType.create(SimpleType.STRING, SimpleType.INT))),
        3,
        "size(val) == 1 && 'a' in val && size(val['a']) == 0 ? 'a' in"
            + " TestAllTypes{single_value: {'k': val}}.single_value['k'] : true"),
    CHILD_JSON_BUDGET_DIVIDED(
        ListType.create(ListType.create(SimpleType.INT)),
        3,
        "size(val) == 1 && size(val[0]) == 0"
            + " ? TestAllTypes{single_value: [1, 2, val]}.single_value[2][0] == [] : true"),
    LIST_OF_INT_LIST(
        ListType.create(ListType.create(SimpleType.INT)),
        5,
        "TestAllTypes{single_value: val}.single_value == val"),
    MAP_OF_INT_LIST(
        MapType.create(SimpleType.STRING, ListType.create(SimpleType.INT)),
        5,
        "TestAllTypes{single_value: val}.single_value == val"),
    LIST_OF_INT_LIST_LIST(
        ListType.create(ListType.create(ListType.create(SimpleType.INT))),
        5,
        "TestAllTypes{single_value: val}.single_value == val"),
    MAP_OF_INT_MAP(
        MapType.create(SimpleType.STRING, MapType.create(SimpleType.STRING, SimpleType.INT)),
        5,
        "TestAllTypes{single_value: val}.single_value == val");

    private final CelType varType;
    private final int unrollLimit;
    private final String expr;

    JsonBudgetTestCase(CelType varType, int unrollLimit, String expr) {
      this.varType = varType;
      this.unrollLimit = unrollLimit;
      this.expr = expr;
    }
  }

  @Test
  public void isAlwaysTrue_jsonContainersPastBudget_inconclusive(
      @TestParameter JsonBudgetTestCase testCase) throws Exception {
    Cel customCel = CEL.toCelBuilder().addVar("val", testCase.varType).build();
    CelAbstractSyntaxTree ast = customCel.compile(testCase.expr).getAst();

    CelVerificationResult result =
        checkedVerifier(customCel)
            .setComprehensionUnrollLimit(testCase.unrollLimit)
            .build()
            .isAlwaysTrue(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
    assertThat(result.message()).contains("converting values to JSON");
  }

  @Test
  public void isSatisfiable_mismatchedListOrMapWithTruncatedValue_exact(
      @TestParameter({
            "size(int_list) == 2 && size(nested_list) == 0 && [int_list] != nested_list",
            "string_int_map == {'a': 1, 'b': 2} && string_struct_int_map == {'k': {'x': 1}}"
                + " && {'k': string_int_map, 'b': {}} != string_struct_int_map",
            "string_int_map == {'a': 1, 'b': 2} && string_struct_int_map == {'other': {'x': 1}}"
                + " && {'k': string_int_map} != string_struct_int_map",
          })
          String expr)
      throws Exception {
    CelVerifier verifier =
        CelVerifierFactory.newVerifier(CEL).setComprehensionUnrollLimit(1).build();
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    assertExact(verifier.isSatisfiable(ast), VerificationStatus.VERIFIED);
  }

  @Test
  @TestParameters({
    "{expr: 'u3 != [[[dyn(-1)]]]', satisfiable: false}",
    "{expr: \"m2 != {'a': {'c': dyn(-1)}}\", satisfiable: false}",
    "{expr: '!opt_u3.hasValue() && u3 == [[[1u]]]', satisfiable: true}",
  })
  public void deepDeferredContainerConstraints_enforceInnerElementTypes(
      String expr, boolean satisfiable) throws Exception {
    CelType deepList = ListType.create(ListType.create(ListType.create(SimpleType.UINT)));
    CelType nestedMap =
        MapType.create(SimpleType.STRING, MapType.create(SimpleType.STRING, SimpleType.UINT));
    Cel customCel =
        CEL.toCelBuilder()
            .addCompilerLibraries(CelOptionalLibrary.INSTANCE)
            .addRuntimeLibraries(CelOptionalLibrary.INSTANCE)
            .addVar("u3", deepList)
            .addVar("opt_u3", OptionalType.create(deepList))
            .addVar("m2", nestedMap)
            .build();
    CelAbstractSyntaxTree ast = customCel.compile(expr).getAst();
    CelVerifier verifier = CelVerifierFactory.newVerifier(customCel).build();

    CelVerificationResult result =
        satisfiable ? verifier.isSatisfiable(ast) : verifier.isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void isAlwaysTrue_repeatedListValuePruningPastJsonBudget_isInconclusive()
      throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile(
                "has(TestAllTypes{repeated_list_value: ["
                    + String.join(", ", Collections.nCopies(21, "dyn(null)"))
                    + "]}.repeated_list_value)")
            .getAst();

    assertInconclusive(
        UNCHECKED_VERIFIER.isAlwaysTrue(ast),
        /* candidate= */ "a counterexample",
        /* expectedSources= */ "converting values to JSON");
  }

  @Test
  public void isAlwaysTrue_mapStringStructPruningPastJsonBudget_isInconclusive() throws Exception {
    String entries =
        IntStream.range(0, 21).mapToObj(i -> "'k" + i + "': dyn(null)").collect(joining(", "));
    CelAbstractSyntaxTree ast =
        CEL.compile("has(TestAllTypes{map_string_struct: {" + entries + "}}.map_string_struct)")
            .getAst();

    assertInconclusive(
        UNCHECKED_VERIFIER.isAlwaysTrue(ast),
        /* candidate= */ "a counterexample",
        /* expectedSources= */ "converting values to JSON");
  }

  @Test
  public void isSatisfiable_repeatedListValuePruningPastJsonBudget_verified() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile(
                "size(TestAllTypes{repeated_list_value: ["
                    + String.join(", ", Collections.nCopies(21, "dyn(null)"))
                    + "]}.repeated_list_value) == 0")
            .getAst();

    assertRuntimeConfirmed(VERIFIER.isSatisfiable(ast), VerificationStatus.VERIFIED);
  }

  @Test
  public void isSatisfiable_repeatedListValueNonNullPastJsonBudget_violated() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile(
                "size(TestAllTypes{repeated_list_value: ["
                    + String.join(", ", Collections.nCopies(21, "[1]"))
                    + "]}.repeated_list_value) == 0")
            .getAst();

    assertExact(UNCHECKED_VERIFIER.isSatisfiable(ast), VerificationStatus.VIOLATED);
  }

  @Test
  public void isSatisfiable_symbolicNegativeOverJsonMaxInt_inconclusive() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile(
                "x == -9007199254740992"
                    + " && TestAllTypes{single_value: x}.single_value == '-9007199254740992'")
            .getAst();

    assertInconclusive(
        UNCHECKED_VERIFIER.isSatisfiable(ast),
        /* candidate= */ "a satisfying input",
        /* expectedSources= */ "converting values to JSON");
  }

  @Test
  public void isSatisfiable_mapLiteralWithDynMapBeyondBmcLimit_inconclusive(
      @TestParameter({
            "size(int_list) == 2 && dyn({?'a': optional.of(int_list)}) == dyn_map",
            "dyn(dyn_int_map) in [{1: 1, 2: dyn('not_an_int')}]"
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();
    // A small unroll limit keeps the solver fast; the maps are still past it.
    CelVerifier verifier =
        CelVerifierFactory.newVerifier(CEL).setComprehensionUnrollLimit(1).build();

    CelVerificationResult result = verifier.isSatisfiable(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
  }

  @Test
  public void isSatisfiable_maskedByBmcNested_inconclusive() throws Exception {
    String expr =
        "nested_list == [[1, 2, 3, 4, 5, 6]] ? nested_list.exists(row, row.exists(x, x == 42)) :"
            + " false";
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    CelVerifier customVerifier =
        CelVerifierFactory.newVerifier(CEL)
            .setComprehensionUnrollLimit(3)
            .setTimeout(Duration.ofSeconds(60))
            .build();

    CelVerificationResult result = customVerifier.isSatisfiable(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
  }

  @Test
  public void isSatisfiable_comprehensionZeroUnrollLimit_inconclusive() throws Exception {
    String expr = "int_list == [1] ? int_list.exists(x, x == 1) : false";
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    CelVerifier verifier =
        CelVerifierFactory.newVerifier(CEL).setComprehensionUnrollLimit(0).build();
    CelVerificationResult result = verifier.isSatisfiable(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
  }

  private enum IsUnsatisfiableTestCase {
    OPTIONAL_OR_NON_OPTIONAL_ALTERNATIVE("optional.none().or(dyn(x)) == dyn(x)"),
    DYN_MESSAGE_PRESENT_UNDECLARED_FIELD("dyn(test_all_types).unknown_field == 42"),
    NULLABLE_NULL_AND_ONE("nullable_int == null && nullable_int == 1"),
    REPEATED_FIELD_FROM_NON_LIST(
        "dyn_var == 42 && TestAllTypes{repeated_int64: dyn_var} == TestAllTypes{}"),
    ENUM_LITERAL_NON_INT_FIELD(
        "dyn_var == 1.5 && has(TestAllTypes{standalone_enum: dyn_var}.standalone_enum)"),
    JSON_VALUE_DYN_LIST_NOT_INT(
        "type(dyn_var) == list && type(TestAllTypes{single_value: dyn_var}.single_value) == int"),
    JSON_VALUE_DYN_MAP_NOT_INT(
        "type(dyn_var) == map && type(TestAllTypes{single_value: dyn_var}.single_value) == int"),
    JSON_VALUE_DYN_MESSAGE_NOT_INT(
        "type(dyn_var) == TestAllTypes && type(TestAllTypes{single_value: dyn_var}.single_value) =="
            + " int"),
    UNSATISFIABLE("x > 5 && x < 3"),
    DYN_RANGE_COMPREHENSION_MASKED_BY_FALSE("dyn_var.exists(e, e == 1) && false"),
    CONTRADICTORY_TYPES_FOR_DYNAMIC_VARIABLE("unknown_var + 1 == 2 && unknown_var[0] == 1"),
    TYPE_CONVERSION_UNSATISFIABLE_STRING_TO_INT("type(int('1')) == string"),
    TYPE_CONVERSION_UNSATISFIABLE_DOUBLE_TO_STRING("type(string(1.5)) == int"),
    TYPE_CONVERSION_UNSATISFIABLE_INT_TO_DOUBLE_NAN("double(x) != double(x)"),
    EMPTY_MAP_SIZE_NOT_ZERO("size({}) != 0"),
    OPTIONAL_MAP_ENTRY_NONE_PRESENT_MISMATCH("{?'a': optional.none()} == dyn({'a': [1]})"),
    SIX_KEY_MAP_DISJOINT_KEYS_UNSATISFIABLE(
        "string_dyn_map == {'a': 1, 'b': 2, 'c': 3, 'd': 4, 'e': 5, 'f': 6}"
            + " && string_dyn_map == {'b': 2, 'a': 1, 'c': 3, 'd': 4, 'e': 5, 'g': 7}"),
    // An int key never finds a double key of a host map.
    INT_KEY_NOT_FOUND_BUT_LITERAL_FOUND(
        "type(dyn_var) == map && x == 1 && !(x in dyn_var) && 1 in dyn_var"),
    TIMESTAMP_INEQUALITY_CONTRADICTION(
        "timestamp('2023-01-01T00:00:00Z') != timestamp('2023-01-01T00:00:00Z')"),
    TYPE_TIMESTAMP_NOT_INT("type(timestamp('1970-01-01T00:00:00Z')) == int"),
    DYN_INT_NOT_DURATION("dyn(1) == dyn(duration('1s'))"),
    DYNAMIC_MAP_DUPLICATE_KEYS_CONTRADICTION(
        "size(string_int_map) == 2 && string_int_map.all(k, k == 'a')"),
    EMPTY_MAP_WITH_KEY_IN("string_int_map.size() == 0 && 'foo' in string_int_map"),
    KEY_IN_EMPTY_MAP("('x' in string_int_map) && string_int_map.size() == 0"),
    EMPTY_MAP_AND_LIST_WITH_KEY_IN(
        "int_list.size() == string_int_map.size() && int_list.size() == 0 && 'a' in"
            + " string_int_map"),
    MAP_SIZE_ONE_TWO_KEYS(
        "string_int_map.size() == 1 && string_int_map['a'] == 1 && string_int_map['b'] == 2"),
    MAP_SIZE_LESS_THAN_TWO_TWO_KEYS(
        "string_int_map['foo'] == 10 && string_int_map['bar'] == 20 && string_int_map.size() < 2"),
    MAP_SIZE_ONE_SUM_TWO_KEYS(
        "string_int_map['a'] + string_int_map['b'] == 10 && string_int_map.size() == 1"),
    MAP_SIZE_ONE_TWO_EQUAL_KEYS(
        "string_int_map.size() == 1 && string_int_map['foo'] == 10 && string_int_map['bar'] == 10"),
    MAP_SIZE_TWO_THREE_KEYS(
        "string_int_map['k1'] == 1 && string_int_map['k2'] == 2 && string_int_map['k3'] == 3 &&"
            + " string_int_map.size() == 2"),
    EMPTY_MAP_KEY_LOOKUP("string_int_map['a'] > 100 && string_int_map.size() == 0"),
    EMPTY_MAP_DYNAMIC_KEY_LOOKUP("string_int_map[string_var] == 100 && string_int_map.size() == 0"),
    INT_NON_INTEGER_DOUBLE_EQUALITY("dyn(x) == 1.5"),
    INT_OUT_OF_BOUNDS_POS_DOUBLE_EQUALITY("dyn(x) == 9223372036854777856.0"),
    INT_OUT_OF_BOUNDS_NEG_DOUBLE_EQUALITY("dyn(x) == -9223372036854777856.0"),
    UINT_NEGATIVE_DOUBLE_EQUALITY("dyn(u) == -1.0"),
    UINT_NON_INTEGER_DOUBLE_EQUALITY("dyn(u) == 1.5"),
    UINT_OUT_OF_BOUNDS_POS_DOUBLE_EQUALITY("dyn(u) == 18446744073709555712.0"),
    INT_OUT_OF_BOUNDS_LARGE_DOUBLE_EQUALITY("dyn(x) == 1e100"),
    INT_OUT_OF_BOUNDS_LARGE_NEG_DOUBLE_EQUALITY("dyn(x) == -1e100"),
    UINT_OUT_OF_BOUNDS_LARGE_DOUBLE_EQUALITY("dyn(u) == 1e100"),
    BEYOND_BMC_LIMIT_UNCONSTRAINED_LIST_ELEMENT_TYPE(
        "size(int_list) == 6 && dyn('not_an_int') in int_list"),
    BEYOND_BMC_LIMIT_UNCONSTRAINED_MAP_BIJECTION(
        "size(string_int_map) == 6 && string_int_map == {'a': 1}"),
    BEYOND_BMC_LIMIT_CROSS_TYPE_UINT_IN_NESTED_LIST(
        "size(nested_list) == 6 && dyn(1u) in nested_list"),
    BEYOND_BMC_LIMIT_LITERAL_LIST_EQUALITY_TYPE_MISMATCH(
        "int_list == [1, 2, 3, 4, 5, dyn('not_an_int')]"),
    BEYOND_BMC_LIMIT_LITERAL_LIST_EQUALITY_TYPE_MISMATCH_REVERSED(
        "[1, 2, 3, 4, 5, dyn('not_an_int')] == int_list"),
    BEYOND_BMC_LIMIT_UNCONSTRAINED_MAP_KEY_TYPE(
        "size(string_int_map) == 6 && dyn(1) in string_int_map"),
    BEYOND_BMC_LIMIT_IN_DYN_LIST("size(int_list) == 6 && dyn('not_an_int') in dyn(int_list)"),
    BEYOND_BMC_LIMIT_IN_DYN_MAP("size(string_int_map) == 6 && dyn(1) in dyn(string_int_map)"),
    LIST_INDEX_DYN_STRING_KEY("int_list[dyn('0')] == 1"),
    INT_CONVERSION_REJECTS_DYN_LIST("dyn_var == [1] && dyn(int(dyn_var)) == [1]"),
    NON_BOOL_LOGICAL_OPERAND("dyn(1) && true"),
    ENUM_CONSTANTS_DISTINCT("TestAllTypes.NestedEnum.FOO == TestAllTypes.NestedEnum.BAR"),
    LEADING_DOT_GLOBAL_DISAMBIGUATION_CONTRADICTION("x == 5 && [1, 2].all(x, x > .x)"),
    CROSS_TYPE_EQUAL_AND_LESS("dyn(x) == d && x < d"),
    CROSS_TYPE_LESS_BOTH_WAYS("x < d && d < x"),
    CROSS_TYPE_LESS_EQUALS_AND_GREATER("x <= d && d < x"),
    CROSS_TYPE_INTEGRAL_BETWEEN_CONSECUTIVE_INTS("x < d && d < x + 1 && dyn(y) == d"),
    // Runtimes round ints and uints to doubles, so this only holds for those that convert exactly.
    CROSS_TYPE_EQUALITY_TRANSITIVE(
        "-9007199254740992 <= x && x <= 9007199254740992 && u <= 9007199254740992u"
            + " && dyn(x) == d && d == dyn(u) && dyn(x) != dyn(u)"),
    CROSS_TYPE_OUT_OF_INT64_RANGE_DOUBLE_MAP_KEY(
        "size(dyn_int_map) == 1 && dyn_int_map.all(k, type(k) == int)"
            + " && dyn_int_map[9223372036854775808.0] == 1"),
    CROSS_TYPE_FRACTIONAL_MAP_KEY(
        "size(dyn_int_map) == 1 && d > 1.0 && d < 2.0 && dyn_int_map[d] == 1"),
    DYN_INT_OUT_OF_RANGE("type(dyn_var) == int && dyn_var > 9223372036854775807"),
    DYN_UINT_OUT_OF_RANGE("type(dyn_var) == uint && dyn_var > 18446744073709551615u"),
    DYN_NEGATIVE_UINT("type(dyn_var) == uint && dyn_var < 0u"),
    DYN_INDEXED_NEGATIVE_UINT("type(dyn_var[0]) == uint && dyn_var[0] < 0u"),
    DYN_INDEXED_INT_OUT_OF_RANGE("type(dyn_var['k']) == int && dyn_var['k'] > 9223372036854775807"),
    DYN_OPTIONAL_VALUE_OUT_OF_RANGE("type(dyn_var.value()) == uint && dyn_var.value() < 0u"),
    DYN_LIST_COMPREHENSION_ELEMENT_OUT_OF_RANGE(
        "size(dyn_list) == 0 && size(dyn_var) == 1"
            + " && (dyn_list + dyn_var).exists(x, type(x) == uint && x < 0u)"),
    DYN_LIST_FILTER_ELEMENT_OUT_OF_RANGE(
        "size(dyn_list) == 0 && size(dyn_var) == 1"
            + " && size((dyn_list + dyn_var).filter(x, type(x) == uint && x < 0u)) == 1"),
    DYN_OPTIONAL_LIST_COMPREHENSION_ELEMENT_OUT_OF_RANGE(
        "[?dyn_var].exists(x, type(x) == uint && x < 0u)"),
    DYN_MAP_COMPREHENSION_VALUE_OUT_OF_RANGE(
        "{?'a': dyn_var}.exists(k, v, type(v) == uint && v < 0u)"),
    DYN_OPTIONAL_LIST_ELEMENT_OUT_OF_INT_RANGE(
        "d == -9223372036854777856.0 && [?dyn_var.?f] != [d] && ([?dyn_var.?f] + []) == [d]"),
    DYN_LIST_EQUALITY_OUT_OF_RANGE_LEFT_ELEMENT(
        "d == -9223372036854777856.0 && dyn_var == [d] && !(d in dyn_var)"),
    DYN_LIST_EQUALITY_OUT_OF_RANGE_RIGHT_ELEMENT(
        "d == -9223372036854777856.0 && [d] == dyn_var && !(d in dyn_var)"),
    DYN_OPTIONAL_OR_VALUE_OUT_OF_RANGE(
        "type(dyn_var.orValue(1u)) == uint && dyn_var.orValue(1u) < 0u"),
    ANY_NEGATIVE_UINT("type(test_all_types.single_any) == uint && test_all_types.single_any < 0u"),
    ANY_TYPE_VALUE("test_all_types.single_any == type_var"),
    ANY_OPTIONAL_VALUE("test_all_types.single_any == optional.of(1)"),
    ANY_LITERAL_EMPTY("google.protobuf.Any{} == google.protobuf.Any{}"),
    ANY_LITERAL_ONLY_SLASH("google.protobuf.Any{type_url: '/'} == 0"),
    ANY_LITERAL_TRAILING_SLASH("google.protobuf.Any{type_url: 'type.googleapis.com/'} == 0"),
    ANY_LITERAL_NON_STRING_TYPE_URL("google.protobuf.Any{type_url: dyn(1)} == 0"),
    ANY_LITERAL_NON_BYTES_VALUE(
        "google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Int64Value', value:"
            + " dyn('x')} == 0"),
    ANY_LITERAL_NON_OPTIONAL_VALUE(
        "google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Int64Value', ?value:"
            + " dyn(1)} == 0"),
    ANY_LITERAL_ERROR_VALUE_CLEARED_BY_OPTIONAL_NONE(
        "google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Int64Value', value:"
            + " dyn(1 / 0), ?value: optional.none()} == 0"),
    ANY_LITERAL_ABSENT_OPTIONAL_TYPE_URL(
        "google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Int64Value',"
            + " ?type_url: optional.none()} == 0"),
    ANY_LITERAL_OPTIONAL_VALUE(
        "google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Int64Value'} =="
            + " optional.of(1)"),
    ANY_LITERAL_TYPE_VALUE(
        "google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Int64Value'} =="
            + " type_var"),
    ANY_LITERAL_NEGATIVE_UINT(
        "cel.bind(v, google.protobuf.Any{type_url:"
            + " 'type.googleapis.com/google.protobuf.UInt64Value'}, type(v) == uint && v < 0u)"),
    ANY_TIMESTAMP_OUT_OF_INSTANT_RANGE(
        "has(test_all_types.single_any)"
            + " && type(test_all_types.single_any) == google.protobuf.Timestamp"
            + " && (int(test_all_types.single_any) < -31557014167219200"
            + " || int(test_all_types.single_any) > 31556889864403199)"),
    ANY_OUT_OF_RANGE_TIMESTAMP_SUBTRACT(
        "has(test_all_types.single_any)"
            + " && test_all_types.single_any > google.protobuf.Timestamp{seconds: 253402300799,"
            + " nanos: 999999999}"
            + " && ((test_all_types.single_any - timestamp(0)) > google.protobuf.Duration{}"
            + " || (timestamp(0) - test_all_types.single_any) < google.protobuf.Duration{})"),
    DYN_TIMESTAMP_OUT_OF_RANGE(
        "type(dyn_var) == google.protobuf.Timestamp"
            + " && dyn_var < google.protobuf.Timestamp{seconds: -62135596800}"),
    DYN_DURATION_OUT_OF_RANGE(
        "type(dyn_var) == google.protobuf.Duration"
            + " && dyn_var > google.protobuf.Duration{seconds: 315576000000, nanos: 999999999}"),
    DYN_BUILT_IN_MESSAGE_NAME(
        "(type(dyn_var) == int && dyn_var + 0 != dyn_var)"
            + " || type(dyn_var) == cel.expr.conformance.proto3.GlobalEnum"
            + " || type(dyn_var) == google.protobuf.NullValue"
            + " || (size(dyn_list) == 1"
            + " && dyn_list.exists(e, type(e) == cel.expr.conformance.proto3.GlobalEnum))"),
    DYN_WKT_MESSAGE_NAME(
        "type(dyn_var) == google.protobuf.Duration"
            + " && dyn_var + google.protobuf.Duration{} != dyn_var"),
    ANY_BUILT_IN_MESSAGE_NAME(
        "type(test_all_types.single_any) == int"
            + " && test_all_types.single_any + 0 != test_all_types.single_any"),
    DYN_LIST_ELEMENT_OUT_OF_RANGE(
        "size(dyn_list) == 1 && type(dyn_list[0]) == int && dyn_list[0] > 9223372036854775807"),
    JSON_STRUCT_DYN_MAP_BIJECTION(
        "size(dyn_var) == 1 && 'a' in dyn_var && has(google.protobuf.Struct{fields: dyn_var}.b)"),
    REPEATED_ANY_DYN_ELEMENT_OUT_OF_RANGE(
        "size(TestAllTypes{repeated_any: dyn_var}.repeated_any) == 1"
            + " && type(TestAllTypes{repeated_any: dyn_var}.repeated_any[0]) == int"
            + " && TestAllTypes{repeated_any: dyn_var}.repeated_any[0] > 9223372036854775807"),
    MAP_ANY_DYN_VALUE_OUT_OF_RANGE(
        "size(TestAllTypes{map_string_any: dyn_var}.map_string_any) == 1 && 'a' in"
            + " TestAllTypes{map_string_any: dyn_var}.map_string_any &&"
            + " type(TestAllTypes{map_string_any: dyn_var}.map_string_any['a']) == int &&"
            + " TestAllTypes{map_string_any: dyn_var}.map_string_any['a'] > 9223372036854775807"),
    MAP_NON_NULL_VALUES_PAST_LIMIT_PRESERVED(
        "size(dyn_int_map) == 6"
            + " && dyn_int_map == {'a': 1, 'b': 2, 'c': 3, 'd': 4, 'e': 5, 'f': 6}"
            + " && (!('a' in TestAllTypes{map_string_int64: dyn_int_map}.map_string_int64)"
            + " || TestAllTypes{map_string_int64: dyn_int_map}.map_string_int64['a'] == 2)"),
    MAP_MESSAGE_FIELD_TYPE_UNSAT("dyn(string_msg_map.a.single_int64) == 'x'"),
    LIST_MESSAGE_FIELD_TYPE_UNSAT("dyn(msg_list[x].single_int64) == 'x'"),
    UNMODELED_MESSAGE_ABSENT_FIELD_OUT_OF_RANGE_INT(
        "!has(dyn_var.unknown_field) && type(dyn_var.unknown_field) == int &&"
            + " dyn_var.unknown_field > 9223372036854775807"),
    TYPE_EQUALS_STRUCT("type(dyn_var) == google.protobuf.Struct"),
    TYPE_EQUALS_NULL_VALUE("type(dyn_var) == google.protobuf.NullValue"),
    DOUBLE_DEFINITION_CARRIED_ACROSS_PASSES(
        "d > 1.0 && d < 2.0 && dyn(x) == d && (b || int(string_var) == 1)"),
    UNVERIFIED_BRANCH_SELECT_INT32_OUT_OF_RANGE(
        "(b ? test_all_types : TestAllTypes{map_bool_string: {true: dyn_var}}).single_int32"
            + " == 2147483648"),
    JSON_ANY_DYNAMIC_LIST_OR_MAP_NOT_INT(
        "(type(dyn_var) == list || type(dyn_var) == map)"
            + " && TestAllTypes{single_any: dyn_var}.single_any == 1"),
    EQUAL_MAPS_DIFFERENT_SIZES_PAST_LIMIT(
        "'a' in string_struct_int_map && string_int_map == string_struct_int_map['a']"
            + " && size(string_int_map) == 6 && size(string_struct_int_map['a']) == 0"),
    MAPS_WITH_IDENTICAL_SINGLE_ENTRY_AND_INEQUALITY(
        "string_int_map == {'a': 1} && dyn_int_map == {'a': 1}"
            + " && string_int_map != dyn_int_map"),
    JSON_OUT_OF_RANGE_ANY_DURATION(
        "test_all_types.single_any > google.protobuf.Duration{seconds: 315576000000, nanos:"
            + " 999999999} && has(TestAllTypes{single_value: test_all_types.single_any}"
            + ".single_value)"),
    JSON_NEGATIVE_OUT_OF_RANGE_ANY_DURATION(
        "test_all_types.single_any < google.protobuf.Duration{seconds: -315576000000, nanos:"
            + " -999999999} && (has(TestAllTypes{single_value:"
            + " test_all_types.single_any}.single_value)"
            + " || has(TestAllTypes{list_value: [test_all_types.single_any]}.list_value)"
            + " || has(TestAllTypes{single_struct: {'k': test_all_types.single_any}}"
            + ".single_struct))"),
    JSON_LIST_FIVE_INT_INEQUALITY_UNSAT(
        "size(int_list) == 5 && int_list.all(n, n >= 0 && n <= 10)"
            + " && TestAllTypes{list_value: int_list}.list_value.all(v, v > 10.0)"),
    JSON_DYN_EMPTY_NEVER_EQUALS_INT(
        "dyn_var == google.protobuf.Empty{} && TestAllTypes{single_value: dyn_var}.single_value"
            + " == 1"),
    JSON_UNSAFE_INT_NOT_EQUAL_TO_INT(
        "TestAllTypes{single_value: 9007199254740992}.single_value == 9007199254740992"),
    JSON_DEEP_CONTAINERS_PRESERVE_KIND(
        "type(TestAllTypes{single_value: [[[[1]]]]}.single_value[0][0][0]) != list"
            + " || type(TestAllTypes{single_value: {'a': {'b': {'c': {'d': 1}}}}}"
            + ".single_value['a']['b']['c']) != map"),
    ;

    private final String expr;

    private IsUnsatisfiableTestCase(String expr) {
      this.expr = expr;
    }
  }

  @Test
  public void isSatisfiable_failure(@TestParameter IsUnsatisfiableTestCase testCase)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(testCase.expr).getAst();

    CelVerificationResult result = VERIFIER.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VIOLATED);
    assertThat(result.message()).isEqualTo("Condition is not satisfiable.");
  }

  @Test
  public void isSatisfiable_equalMapVariablesSameKeysInequality_violated() throws Exception {
    CelAbstractSyntaxTree ast =
        MAP_PAIR_CEL
            .compile("m1 == {'a': 1, 'b': 2} && m2 == {'b': 2, 'a': 1} && m1 != m2")
            .getAst();

    assertExact(MAP_PAIR_VERIFIER.isSatisfiable(ast), VerificationStatus.VIOLATED);
  }

  @Test
  public void isSatisfiable_timeout_throwsException() throws Exception {
    CelVerifier verifier =
        CelVerifierZ3Impl.newBuilder(CEL).setTimeout(Duration.ofMillis(1)).build();
    String expr = "int_list.all(x, int_list.all(y, int_list.all(z, x + y + z > 0)))";
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    CelVerificationException e =
        assertThrows(CelVerificationException.class, () -> verifier.isSatisfiable(ast));
    assertThat(e).hasMessageThat().contains("timed out");
  }

  @Test
  public void isAlwaysTrue_selectContainerWithDynElementsComprehension_returnsVerified(
      @TestParameter({
            "!('f' in list_dyn_map) || size(list_dyn_map.f) > 5"
                + " || list_dyn_map.f.all(x, x == x || x != x)",
            "!('f' in map_dyn_map) || size(map_dyn_map.f) > 5 || map_dyn_map.f.all(k, k == k)",
          })
          String expr)
      throws Exception {
    Cel cel =
        CEL.toCelBuilder()
            .addVar(
                "list_dyn_map", MapType.create(SimpleType.STRING, ListType.create(SimpleType.DYN)))
            .addVar(
                "map_dyn_map",
                MapType.create(SimpleType.STRING, MapType.create(SimpleType.DYN, SimpleType.DYN)))
            .build();
    CelAbstractSyntaxTree ast = cel.compile(expr).getAst();

    assertExact(checkedVerifier(cel).build().isAlwaysTrue(ast), VerificationStatus.VERIFIED);
  }

  private enum IsAlwaysTrueTestCase {
    PROTO_LIST_VALUE_SELECT_COMPREHENSION_CONSTRAINS_ELEMENTS(
        "size(test_all_types.list_value) <= 5"
            + " ? test_all_types.list_value.all(x, x == x || x != x) : true"),
    JSON_VALUE_BYTES_BASE64("TestAllTypes{single_value: b'\\xff'}.single_value == '/w=='"),
    REPEATED_STRUCT_PRUNES_NULL_VALUE_MESSAGE(
        "size(TestAllTypes{repeated_struct:"
            + " [google.protobuf.Value{null_value: google.protobuf.NullValue.NULL_VALUE},"
            + " {}]}.repeated_struct) == 1"),
    MAP_STRING_VALUE_PRESERVES_NULL(
        "TestAllTypes{map_string_value: {'a': null}}.map_string_value == {'a': null}"),
    SINGLE_ANY_MAP_UNSAFE_INT_TO_STRING(
        "TestAllTypes{single_any: {'a': 9007199254740993}}.single_any['a']"
            + " == '9007199254740993'"),
    JSON_VALUE_SAFE_INT_RANGE_NO_FRACTION_OR_OUT_OF_RANGE(
        "x >= -9007199254740991 && x <= 9007199254740991"
            + " ? TestAllTypes{single_value: x}.single_value != 0.5"
            + " && TestAllTypes{single_value: x}.single_value != 9007199254740992.0"
            + " && TestAllTypes{single_value: x}.single_value != -9007199254740992.0"
            + " && TestAllTypes{single_value: x}.single_value"
            + " == TestAllTypes{single_value: x}.single_value : true"),
    MAP_EQUALITY_CROSS_TYPE_NUMERIC_KEYS("{1: 'a', 2: 'b'} == dyn({2u: 'b', 1u: 'a'})"),
    MAP_EQUALITY_NAN_SELF_NOT_EQUAL("cel.bind(m, {'a': 0.0/0.0}, !(m == m))"),
    EMPTY_MAPS_ALWAYS_EQUAL(
        "size(string_int_map) == 0 && size(dyn_int_map) == 0"
            + " ? string_int_map == dyn_int_map : true"),
    SAME_EXACT_MAP_TERM("string_int_map == string_int_map"),
    DYN_MESSAGE_WITH_DIFFERING_SCALAR_FIELD(
        "type(dyn_var) == TestAllTypes && dyn_var.single_int64 !="
            + " test_all_types.single_int64 ? dyn_var != test_all_types : true"),
    MAP_LITERAL_ABSENT_OPTIONAL_ENTRY(
        "dyn_var == {'b': [1], 'c': 0} ? {?'a': optional.none(), 'b': [1.0], 'c': 0} == dyn_var"
            + " : true"),
    MESSAGES_HOLDING_MAPS_IN_OTHER_KEY_ORDER(
        "TestAllTypes{map_string_string: {'a': 'x', 'b': 'y'}} =="
            + " TestAllTypes{map_string_string: {'b': 'y', 'a': 'x'}}"
            + " && dyn(TestAllTypes{single_struct: {'a': 'x', 'b': 'y'}}) =="
            + " dyn(TestAllTypes{single_struct: {'b': 'y', 'a': 'x'}})"
            + " && TestAllTypes{?map_string_string: optional.of({'a': 'x', 'b': 'y'})} =="
            + " TestAllTypes{map_string_string: {'b': 'y', 'a': 'x'}}"
            + " && TestAllTypes{single_struct: {'a': 1, 'b': 2}} =="
            + " TestAllTypes{single_struct: {'b': 2, 'a': 1}}"
            + " && TestAllTypes{single_value: 1, single_value: {'a': 1, 'b': 2}} =="
            + " TestAllTypes{single_value: {'b': 2, 'a': 1}}"
            + " && TestAllTypes{?single_value: opt_var, single_value: {'a': 1, 'b': 2}} =="
            + " TestAllTypes{single_value: {'b': 2, 'a': 1}}"),
    MAP_FILTER_ORDER_INDEPENDENT(
        "(string_int_map == {'a': 1, 'b': 2} ? string_int_map.filter(k, k == 'a') == ['a'] : true)"
            + " && cel.bind(m, {'a': 1, 'b': 2}, m.filter(k, k == 'a') == ['a'])"),
    ESCAPED_LARGE_MAP_LITERAL_EXISTS(
        "cel.bind(m, {'a': 1, 'b': 2, 'c': 3, 'd': 4, 'e': 5, 'f': 6}, m.exists(k, k == 'f'))"),
    TRANSFORM_MAP_ORDER_INSENSITIVE(
        "{'a': 1, 'b': 2}.transformMap(k, v, v + 1) == {'b': 3, 'a': 2}"),
    NULL_PRUNED_MAP_ORDER_INSENSITIVE(
        "TestAllTypes{map_string_int64_wrapper: {'a': 1, 'b': null, 'c': 2}} =="
            + " TestAllTypes{map_string_int64_wrapper: {'c': 2, 'a': 1}}"),
    DYN_MESSAGE_SELF_EQUALITY("type(dyn_var) == TestAllTypes ? dyn_var == dyn_var : true"),
    EMPTY_NESTED_MAP_HAS_NO_KEYS(
        "size(string_struct_int_map) == 1"
            + " ? string_struct_int_map.all(k, v, size(v) == 0 ? !('b' in v) : true)"
            + " : true"),
    MESSAGES_HOLDING_EQUAL_SYMBOLIC_MAPS_SAME_KEY_ORDER(
        "x == 1 ? TestAllTypes{map_string_int64: {'a': x}} =="
            + " TestAllTypes{map_string_int64: {'a': 1}} : true"),
    EQUAL_MAPS_HAVE_EQUAL_SIZES(
        "'a' in string_struct_int_map && string_int_map == string_struct_int_map['a']"
            + " ? size(string_int_map) == size(string_struct_int_map['a']) : true"),
    STRUCT_LITERAL_DUPLICATE_FIELD_LAST_WINS(
        "TestAllTypes{single_int64: dyn_var, single_int64: 1}.single_int64 == 1"),
    STRUCT_LITERAL_DUPLICATE_LIST_MAP_LAST_WINS(
        "TestAllTypes{repeated_int64: dyn_var, repeated_int64: [1]}.repeated_int64 == [1]"
            + " && TestAllTypes{map_string_string: dyn_var, map_string_string: {'a':"
            + " 'b'}}.map_string_string == {'a': 'b'}"),
    STRUCT_LITERAL_ABSENT_OPTIONAL_CLEARS_INVALID(
        "TestAllTypes{single_int64: dyn_var, ?single_int64: optional.none()} == TestAllTypes{}"),
    STRUCT_LITERAL_ABSENT_OPTIONAL_CLEARS_MESSAGE(
        "TestAllTypes{standalone_message: TestAllTypes.NestedMessage{}, ?standalone_message:"
            + " optional.none()} == TestAllTypes{}"),
    STRUCT_LITERAL_ENUM_INT32_BOUNDS(
        "has(TestAllTypes{standalone_enum: -2147483648}.standalone_enum)"
            + " && has(TestAllTypes{standalone_enum: 2147483647}.standalone_enum)"),
    JSON_VALUE_DUPLICATE_LAST_WINS(
        "google.protobuf.Value{string_value: dyn_var, string_value: 'ok'} == 'ok'"),
    JSON_VALUE_MULTI_FIELD_ABSENT_OPTIONAL(
        "google.protobuf.Value{string_value: 'a', ?number_value: optional.none()} == 'a'"),
    JSON_VALUE_REPEATED_PRESENT_KEEPS_ORDER(
        "google.protobuf.Value{string_value: 'a', number_value: 1.0, string_value: 'b'} == 1.0"),
    JSON_VALUE_ABSENT_OPTIONAL_MOVES_REPEATED_FIELD_TO_TAIL(
        "google.protobuf.Value{string_value: 'a', ?string_value: optional.none(), number_value:"
            + " 1.0, string_value: 'b'} == 'b'"),
    JSON_VALUE_DYNAMIC_OPTIONAL_REPEATED_FIELD_ORDER(
        "(opt_dyn_var == optional.of('a') || opt_dyn_var == optional.none())"
            + " ? google.protobuf.Value{?string_value: opt_dyn_var, number_value: 1.0,"
            + " string_value: 'b'} == (opt_dyn_var.hasValue() ? dyn(1.0) : dyn('b'))"
            + " : true"),
    WRAPPER_ABSENT_OPTIONAL_CLEARS_DUPLICATE(
        "google.protobuf.Int64Value{value: dyn_var, ?value: optional.none()} == 0"),
    STRUCT_LITERAL_ONEOF_DEFAULT_SCALAR_PRESENT(
        "has(TestAllTypes{oneof_bool: false}.oneof_bool)"
            + " && TestAllTypes{oneof_bool: false} != TestAllTypes{}"
            + " && has(TestAllTypes{optional_null_value: 0}.optional_null_value)"
            + " && !has(TestAllTypes{null_value: 0}.null_value)"),
    STRUCT_LITERAL_PROTO3_IMPLICIT_DEFAULT_UNSET(
        "!has(TestAllTypes{single_bool: false}.single_bool)"
            + " && TestAllTypes{single_int64: 0} == TestAllTypes{}"),
    STRUCT_LITERAL_EMPTY_LIST_AND_STRUCT_WKT_PRESENT(
        "has(TestAllTypes{list_value: []}.list_value) && TestAllTypes{list_value: []} !="
            + " TestAllTypes{} && has(TestAllTypes{single_struct: {}}.single_struct)"
            + " && TestAllTypes{single_struct: {}} != TestAllTypes{}"),
    STRUCT_LITERAL_EMPTY_REPEATED_AND_MAP_VALUE_UNSET(
        "!has(TestAllTypes{repeated_value: []}.repeated_value)"
            + " && TestAllTypes{repeated_value: []} == TestAllTypes{}"
            + " && !has(TestAllTypes{map_string_value: {}}.map_string_value)"
            + " && TestAllTypes{map_string_value: {}} == TestAllTypes{}"),
    STRUCT_LITERAL_WRAPPER_AND_MESSAGE_NULL_UNSET(
        "has(TestAllTypes{single_int64_wrapper: 0}.single_int64_wrapper)"
            + " && !has(TestAllTypes{single_int64_wrapper: null}.single_int64_wrapper)"
            + " && TestAllTypes{standalone_message: dyn(null)} == TestAllTypes{}"
            + " && TestAllTypes{single_timestamp: dyn(null)} == TestAllTypes{}"
            + " && TestAllTypes{single_duration: dyn(null)} == TestAllTypes{}"
            + " && has(TestAllTypes{single_value: null}.single_value)"
            + " && has(TestAllTypes{single_any: null}.single_any)"),
    STRUCT_LITERAL_ONEOF_LAST_WINS(
        "TestAllTypes{oneof_bool: false, oneof_msg: TestAllTypes.NestedMessage{}}"
            + " == TestAllTypes{oneof_msg: TestAllTypes.NestedMessage{}}"
            + " && TestAllTypes{oneof_msg: TestAllTypes.NestedMessage{}, oneof_bool: false}"
            + " == TestAllTypes{oneof_bool: false}"
            + " && TestAllTypes{oneof_bool: false, ?oneof_msg: optional.none()}"
            + " == TestAllTypes{oneof_bool: false}"
            + " && TestAllTypes{oneof_bool: true, oneof_msg: dyn(null)}"
            + " == TestAllTypes{oneof_bool: true}"
            + " && TestAllTypes{oneof_msg: dyn(null), oneof_bool: true, oneof_msg:"
            + " TestAllTypes.NestedMessage{}} == TestAllTypes{oneof_bool: true}"
            + " && TestAllTypes{oneof_bool: true, ?oneof_bool: optional.none(), oneof_msg:"
            + " TestAllTypes.NestedMessage{}, oneof_bool: false} == TestAllTypes{oneof_bool:"
            + " false}"
            + " && has(TestAllTypes{oneof_bool: true, oneof_msg: TestAllTypes.NestedMessage{},"
            + " oneof_msg: dyn(null)}.oneof_bool)"),
    STRUCT_LITERAL_INDEPENDENT_ONEOFS(
        "has(TestAllTypes{single_nested_enum: 0, oneof_bool: false}.single_nested_enum)"
            + " && has(TestAllTypes{oneof_bool: false, single_nested_enum: 0}.oneof_bool)"
            + " && has(TestAllTypes{optional_bool: false, optional_string: ''}.optional_bool)"
            + " && has(TestAllTypes{optional_bool: false, optional_string: ''}.optional_string)"),
    STRUCT_LITERAL_ONEOF_DYNAMIC_OPTIONAL_ORDER(
        "(opt_dyn_var == optional.of(true) || opt_dyn_var == optional.none())"
            + " ? TestAllTypes{?oneof_bool: opt_dyn_var, oneof_msg: TestAllTypes.NestedMessage{},"
            + " oneof_bool: false} == (opt_dyn_var.hasValue()"
            + " ? TestAllTypes{oneof_msg: TestAllTypes.NestedMessage{}}"
            + " : TestAllTypes{oneof_bool: false}) : true"),
    STRUCT_LITERAL_ONEOF_DYNAMIC_OPTIONAL_FOUR_ENTRIES(
        "cel.bind(m, TestAllTypes{oneof_msg: TestAllTypes.NestedMessage{}, ?oneof_bool: x > 0 ?"
            + " optional.of(false) : optional.none(), ?oneof_msg: x > 1 ? optional.none() :"
            + " optional.of(TestAllTypes.NestedMessage{}), ?oneof_bool: x > 2 ? optional.none() :"
            + " optional.of(true)}, has(m.oneof_bool) == (x <= 2) && !has(m.oneof_msg))"),
    STRUCT_LITERAL_ONEOF_ERROR_OVERRIDE_SHORT_CIRCUITED(
        "x <= 0 || has(TestAllTypes{oneof_bool: true, oneof_msg: x > 0 ?"
            + " TestAllTypes.NestedMessage{} : dyn(1 / 0)}.oneof_msg)"),
    STRUCT_LITERAL_REPEATED_NULL_PRUNED(
        "TestAllTypes{repeated_int64_wrapper: [1, null]}.repeated_int64_wrapper == [1]"
            + " && TestAllTypes{repeated_int64_wrapper: [null]} == TestAllTypes{}"
            + " && !has(TestAllTypes{repeated_int64_wrapper: [null]}.repeated_int64_wrapper)"
            + " && TestAllTypes{repeated_timestamp: [timestamp(1), null]}.repeated_timestamp =="
            + " [timestamp(1)]"
            + " && TestAllTypes{repeated_timestamp: [null]} == TestAllTypes{}"
            + " && TestAllTypes{repeated_duration: [dur, null]}.repeated_duration == [dur]"
            + " && TestAllTypes{repeated_nested_message: [TestAllTypes.NestedMessage{},"
            + " null]}.repeated_nested_message == [TestAllTypes.NestedMessage{}]"
            + " && TestAllTypes{repeated_nested_message: [null]} == TestAllTypes{}"),
    STRUCT_LITERAL_JSON_VALUE_ACCEPTS_EMPTY_AND_FIELD_MASK(
        "has(TestAllTypes{single_value: google.protobuf.Empty{}}.single_value)"
            + " && has(TestAllTypes{single_value: google.protobuf.FieldMask{paths:"
            + " ['foo']}}.single_value)"
            + " && has(TestAllTypes{repeated_value: [google.protobuf.Empty{}]}.repeated_value)"),
    JSON_EMPTY_NEVER_EQUALS_INT(
        "TestAllTypes{single_value: google.protobuf.Empty{}}.single_value != 1"),
    JSON_SYMBOLIC_SAFE_INT_BOUNDARIES(
        "(x == 9007199254740991 || x == -9007199254740991)"
            + " ? type(TestAllTypes{single_value: x}.single_value) == double"
            + " : ((x == 9007199254740992 || x == -9007199254740992)"
            + " ? type(TestAllTypes{single_value: x}.single_value) == string : true)"),
    DEEP_EMPTY_MAP_EQUALS_EMPTY(
        "size(struct_int_list) == 1 && size(struct_int_list[0]) == 0"
            + " ? struct_int_list[0] == {} && !('a' in struct_int_list[0]) : true"),
    JSON_BAIL_PRESERVES_EMPTINESS(
        "(size(nested_list) == 0 ? TestAllTypes{single_value: nested_list}.single_value == [] :"
            + " true) && (size(nested_list) == 1 ?"
            + " TestAllTypes{single_value: nested_list}.single_value != [] : true)"),
    STRUCT_LITERAL_VALUE_AND_ANY_STATIC_KINDS(
        "has(TestAllTypes{single_value: 1}.single_value) && has(TestAllTypes{single_any:"
            + " 1}.single_any) && has(TestAllTypes{single_any:"
            + " [google.protobuf.Empty{}]}.single_any) && has(TestAllTypes{single_value:"
            + " int_list}.single_value) && has(TestAllTypes{single_value:"
            + " dyn(int_list)}.single_value) && has(TestAllTypes{single_value:"
            + " string_int_map}.single_value) && has(TestAllTypes{single_value:"
            + " google.protobuf.Int64Value{value: 1}}.single_value) && has(TestAllTypes{single_any:"
            + " test_all_types}.single_any) && (type(dyn_var) == TestAllTypes ?"
            + " has(TestAllTypes{single_any: dyn_var}.single_any) : true) && (opt_dyn_var =="
            + " optional.of(1) ? has(TestAllTypes{?single_value: opt_dyn_var}.single_value) :"
            + " true) && has(TestAllTypes{single_value: google.protobuf.Value{list_value:"
            + " [1]}}.single_value) && google.protobuf.Value{list_value: [1.0, 2.0]} == [1.0, 2.0]"
            + " && has(TestAllTypes{single_value: google.protobuf.ListValue{values:"
            + " [1]}}.single_value)"),
    STRUCT_LITERAL_REPEATED_NULL_RETAINED_FOR_ANY_AND_VALUE(
        "TestAllTypes{repeated_any: [1, null]}.repeated_any == [1, null] &&"
            + " has(TestAllTypes{repeated_any: [null]}.repeated_any) &&"
            + " has(TestAllTypes{repeated_any: [dyn(TestAllTypes.NestedMessage{})]}.repeated_any)"
            + " && has(TestAllTypes{repeated_any: [int_list]}.repeated_any)"
            + " && TestAllTypes{repeated_value: [true, null]}.repeated_value == [true, null]"
            + " && size(TestAllTypes{repeated_value: [true, null, nullable_int]}.repeated_value)"
            + " == 3 && has(TestAllTypes{repeated_value: [null]}.repeated_value)"
            + " && size(google.protobuf.ListValue{values: [null, dyn(x)]}) == 2"),
    STRUCT_LITERAL_MAP_NULL_PRUNED(
        "TestAllTypes{map_bool_int64_wrapper: {true: null, false: 1}}.map_bool_int64_wrapper =="
            + " {false: 1}"
            + " && !(true in TestAllTypes{map_bool_int64_wrapper: {true: null, false:"
            + " 1}}.map_bool_int64_wrapper)"
            + " && TestAllTypes{map_bool_int64_wrapper: {true: null}} == TestAllTypes{}"
            + " && !has(TestAllTypes{map_bool_int64_wrapper: {true: null}}.map_bool_int64_wrapper)"
            + " && TestAllTypes{map_bool_timestamp: {true: null, false:"
            + " timestamp(1)}}.map_bool_timestamp == {false: timestamp(1)}"
            + " && TestAllTypes{map_bool_timestamp: {true: null}} == TestAllTypes{}"
            + " && TestAllTypes{map_bool_duration: {true: null, false: dur}}.map_bool_duration =="
            + " {false: dur}"
            + " && TestAllTypes{map_bool_message: {true: null, false:"
            + " TestAllTypes.NestedMessage{}}}.map_bool_message == {false:"
            + " TestAllTypes.NestedMessage{}}"),
    STRUCT_LITERAL_MAP_NULL_RETAINED_FOR_ANY_AND_VALUE(
        "TestAllTypes{map_bool_any: {true: null, false: 1}}.map_bool_any == {true: null, false: 1}"
            + " && has(TestAllTypes{map_bool_any: {true: null}}.map_bool_any)"
            + " && TestAllTypes{map_bool_value: {true: null, false: true}}.map_bool_value =="
            + " {true: null, false: true}"
            + " && has(TestAllTypes{map_bool_value: {true: null}}.map_bool_value)"),
    STRUCT_LITERAL_CONTAINER_NON_NULL_PRESERVES_IDENTITY(
        "(nullable_int != null ? TestAllTypes{repeated_int64_wrapper: [nullable_int]} =="
            + " TestAllTypes{repeated_int64_wrapper: [nullable_int]} : true)"
            + " && (dyn_var == {true: 1} && type(dyn_var[true]) == int ?"
            + " TestAllTypes{map_bool_int64_wrapper: dyn_var} =="
            + " TestAllTypes{map_bool_int64_wrapper: {true: 1, false: null}} : true)"),
    STRUCT_LITERAL_CONCRETE_CONTAINERS_PAST_LIMIT_EXACT(
        "(size(int_list) == 6 ? has(TestAllTypes{repeated_int64: int_list}.repeated_int64)"
            + " && has(TestAllTypes{repeated_int64_wrapper: int_list}.repeated_int64_wrapper)"
            + " && has(TestAllTypes{repeated_any: int_list}.repeated_any)"
            + " : true)"
            + " && (size(nested_list) == 6 ? has(TestAllTypes{repeated_list_value:"
            + " nested_list}.repeated_list_value) : true)"
            + " && (size(string_int_map) == 6 ? has(TestAllTypes{map_string_int64:"
            + " string_int_map}.map_string_int64) && has(TestAllTypes{map_string_int64_wrapper:"
            + " string_int_map}.map_string_int64_wrapper) && has(TestAllTypes{single_struct:"
            + " string_int_map}.single_struct) && size(google.protobuf.Struct{fields:"
            + " string_int_map}) == 6 && has(TestAllTypes{repeated_struct:"
            + " [string_int_map]}.repeated_struct) : true)"
            + " && (size(string_int_list_map) == 6 ? has(TestAllTypes{map_string_list_value:"
            + " string_int_list_map}.map_string_list_value) && has(TestAllTypes{single_struct:"
            + " string_int_list_map}.single_struct) : true)"
            + " && (size(string_int_map) == 1 ? has(TestAllTypes{repeated_value:"
            + " [string_int_map]}.repeated_value) : true)"),
    STRUCT_LITERAL_CONCRETE_STRUCT_CONTAINERS_PAST_LIMIT_EXACT(
        "(size(struct_int_list) == 6 ? has(TestAllTypes{repeated_struct:"
            + " struct_int_list}.repeated_struct) : true)"
            + " && (size(string_struct_int_map) == 6 ? has(TestAllTypes{map_string_struct:"
            + " string_struct_int_map}.map_string_struct) : true)"),
    STRUCT_LITERAL_REPEATED_CONTAINER_EXACT_BOUNDARY(
        "size(nullable_int_list) == 5 ? size(TestAllTypes{repeated_int64_wrapper:"
            + " nullable_int_list}.repeated_int64_wrapper) <= 5 : true"),
    STRUCT_LITERAL_MAP_CONTAINER_EXACT_BOUNDARY(
        "size(string_nullable_int_map) == 5 ? size(TestAllTypes{map_string_int64_wrapper:"
            + " string_nullable_int_map}.map_string_int64_wrapper) <= 5 : true"),
    STRUCT_LITERAL_REPEATED_DOUBLE_CANONICAL_NAN(
        "(size(dyn_list) == 1 && type(dyn_list[0]) == double && dyn_list[0] != dyn_list[0])"
            + " ? has(TestAllTypes{repeated_double: dyn_list}.repeated_double) : true"),
    STRUCT_LITERAL_DUPLICATE_CONTAINERS_LAST_WINS(
        "TestAllTypes{repeated_int64: [dyn_var], repeated_int64: [1]}.repeated_int64 == [1]"
            + " && TestAllTypes{repeated_int64_wrapper: [1], repeated_int64_wrapper: [null]} =="
            + " TestAllTypes{}"
            + " && google.protobuf.Struct{fields: dyn({1: 'a'}), fields: {'ok': 'b'}} =="
            + " {'ok': 'b'}"
            + " && google.protobuf.Struct{fields: dyn({1: 'a'}), ?fields: optional.none()} == {}"
            + " && TestAllTypes{repeated_int64: dyn_list, repeated_int64: [1]}.repeated_int64 =="
            + " [1]"),
    STRUCT_LITERAL_PRUNED_AND_UNPRUNED_WRAPPER_MAP_EQUALITY(
        "size(string_nullable_int_map) == 1 && string_nullable_int_map == string_int_map"
            + " ? TestAllTypes{map_string_int64_wrapper: string_nullable_int_map} =="
            + " TestAllTypes{map_string_int64_wrapper: string_int_map} : true"),
    STRUCT_LITERAL_PRUNED_AND_UNPRUNED_DYN_KEY_MAP_EQUALITY(
        "size(dyn_map) == 1 && dyn_map == dyn_int_map && dyn_map.all(k, type(k) == string"
            + " && type(dyn_map[k]) == int) ? TestAllTypes{map_string_int64: dyn_map} =="
            + " TestAllTypes{map_string_int64: dyn_int_map} : true"),
    STRUCT_LITERAL_VALUE_MAP_EQUALITY(
        "string_string_map == {'a': 'x'} ? TestAllTypes{single_value: string_string_map} =="
            + " TestAllTypes{single_value: {'a': 'x'}} : true"),
    STRUCT_LITERAL_MAP_EQUALITY_PAST_UNROLL_LIMIT(
        "string_int_map == {'a': 1, 'b': 2, 'c': 3, 'd': 4, 'e': 5, 'f': 6} ?"
            + " TestAllTypes{map_string_int64: string_int_map} == TestAllTypes{map_string_int64:"
            + " {'a': 1, 'b': 2, 'c': 3, 'd': 4, 'e': 5, 'f': 6}} : true"),
    STRUCT_LITERAL_UNCHANGED_JSON_AND_ANY(
        "TestAllTypes{list_value: ['a', true, 1.5, null]}.list_value == ['a', true, 1.5, null]"
            + " && TestAllTypes{single_any: b'a'}.single_any == b'a'"
            + " && TestAllTypes{single_any: dyn(TestAllTypes.NestedMessage{})}.single_any =="
            + " TestAllTypes.NestedMessage{}"
            + " && TestAllTypes{single_any: google.protobuf.FieldMask{paths: ['a']}}.single_any =="
            + " google.protobuf.FieldMask{paths: ['a']}"),
    STRUCT_LITERAL_UNCHANGED_JSON_CONTAINERS_PAST_LIMIT(
        "(size(bool_list) == 6 && bool_list[5] ?"
            + " TestAllTypes{list_value: bool_list}.list_value[5] : true)"
            + " && (size(double_list) == 6 && double_list[5] == 1.5 ?"
            + " TestAllTypes{list_value: double_list}.list_value[5] == 1.5 : true)"
            + " && (size(int_list) == 6 && int_list[5] == 7 ?"
            + " TestAllTypes{repeated_any: int_list}.repeated_any[5] == 7 : true)"
            + " && (size(string_string_map) == 6 && 'a' in string_string_map"
            + " && string_string_map['a'] == 'x' ?"
            + " TestAllTypes{single_struct: string_string_map}.single_struct['a'] == 'x' : true)"),
    STRUCT_LITERAL_OPTIONAL_CONTAINER_ENTRIES_PRUNE_NULLS(
        "TestAllTypes{repeated_int64_wrapper: [1, ?optional.of(null),"
            + " ?optional.none()]}.repeated_int64_wrapper == [1]"
            + " && TestAllTypes{map_bool_int64_wrapper: {?true: optional.of(null), false:"
            + " 1}}.map_bool_int64_wrapper == {false: 1}"),
    STRUCT_LITERAL_CONTAINERS_PAST_LIMIT_EXACT(
        "TestAllTypes{repeated_int64_wrapper: [1, 2, 3, 4, 5,"
            + " null]}.repeated_int64_wrapper == [1, 2, 3, 4, 5]"
            + " && TestAllTypes{map_string_int64_wrapper: {'a': 1, 'b': 2, 'c': 3, 'd': 4, 'e': 5,"
            + " 'f': null}}.map_string_int64_wrapper == {'a': 1, 'b': 2, 'c': 3, 'd': 4, 'e': 5}"),
    JSON_STRUCT_NESTED_LIST("google.protobuf.Struct{fields: {'a': [1]}} == {'a': [1]}"),
    JSON_VALUE_SAFE_INT_TO_DOUBLE(
        "x >= -9007199254740991 && x <= 9007199254740991 ?"
            + " TestAllTypes{single_value: x}.single_value == x"
            + " && type(TestAllTypes{single_value: x}.single_value) == double : true"),
    JSON_VALUE_SAFE_UINT_TO_DOUBLE(
        "u <= 9007199254740991u ?"
            + " TestAllTypes{single_value: u}.single_value == u"
            + " && type(TestAllTypes{single_value: u}.single_value) == double : true"),
    JSON_VALUE_UNSAFE_INT_AND_UINT_TO_STRING(
        "(x > 9007199254740991 || x < -9007199254740991 ?"
            + " type(TestAllTypes{single_value: x}.single_value) == string : true)"
            + " && (u > 9007199254740991u ?"
            + " type(TestAllTypes{single_value: u}.single_value) == string : true)"
            + " && TestAllTypes{single_value: x}.single_value =="
            + " TestAllTypes{single_value: x}.single_value"),
    JSON_VALUE_SPECIAL_DOUBLES(
        "1.0 / TestAllTypes{single_value: -0.0}.single_value < 0.0"
            + " && TestAllTypes{single_value: 0.0 / 0.0}.single_value !="
            + " TestAllTypes{single_value: 0.0 / 0.0}.single_value"
            + " && TestAllTypes{single_value: 1.0 / 0.0}.single_value == 1.0 / 0.0"
            + " && TestAllTypes{single_value: -1.0 / 0.0}.single_value == -1.0 / 0.0"),
    JSON_VALUE_STRING_CONVERTED_SCALARS(
        "type(TestAllTypes{single_value: by}.single_value) == string"
            + " && type(TestAllTypes{single_value: ts}.single_value) == string"
            + " && type(TestAllTypes{single_value: dur}.single_value) == string"
            + " && TestAllTypes{single_value: ts}.single_value =="
            + " TestAllTypes{single_value: ts}.single_value"
            + " && TestAllTypes{single_value: dur}.single_value =="
            + " TestAllTypes{single_value: dur}.single_value"),
    JSON_EMPTY_AND_FIELD_MASK_VARS(
        "has(TestAllTypes{single_value: empty_msg}.single_value)"
            + " && type(TestAllTypes{single_value: field_mask}.single_value) == string"
            + " && TestAllTypes{single_value: field_mask}.single_value =="
            + " TestAllTypes{single_value: field_mask}.single_value"
            + " && TestAllTypes{single_any: field_mask}.single_any == field_mask"),
    JSON_VALUE_NULLABLE_AND_ANY_IDENTITY(
        "(nullable_int == null ? TestAllTypes{single_value: nullable_int}.single_value == null"
            + " : (nullable_int == 1 ? type(TestAllTypes{single_value: nullable_int}.single_value)"
            + " == double : true))"
            + " && TestAllTypes{single_any: nullable_int}.single_any == nullable_int"
            + " && TestAllTypes{single_any: ts}.single_any == ts"
            + " && TestAllTypes{single_any: dur}.single_any == dur"
            + " && TestAllTypes{single_any: by}.single_any == by"),
    JSON_VALUE_OPTIONAL_AND_DUPLICATE_ENTRIES(
        "(opt_var == optional.of(1) ? type(TestAllTypes{?single_value: opt_var}.single_value) =="
            + " double && TestAllTypes{list_value: [1, ?opt_var]}.list_value == [1.0, 1.0]"
            + " && TestAllTypes{single_struct: {'a': 1, ?'b': opt_var}}.single_struct == {'a': 1.0,"
            + " 'b': 1.0} : true)"
            + " && TestAllTypes{single_value: TestAllTypes{}, single_value: 1}.single_value == 1.0"
            + " && TestAllTypes{single_value: ts, single_value: 1}.single_value == 1.0"),
    JSON_CONTAINERS_NESTED_LISTS(
        "TestAllTypes{repeated_any: [[1, 9007199254740993]]}.repeated_any == [[1.0,"
            + " '9007199254740993']] && type(TestAllTypes{repeated_value: [ts]}.repeated_value[0])"
            + " == string && type(TestAllTypes{repeated_list_value:"
            + " [[ts]]}.repeated_list_value[0][0]) == string"),
    JSON_CONTAINERS_NESTED_MAP(
        "type(TestAllTypes{map_bool_struct: {true: {'a': ts}}}.map_bool_struct[true]['a']) =="
            + " string"),
    JSON_ANY_TYPED_LIST_CONVERSION(
        "(size(int_list) == 1 && int_list[0] == 9007199254740992 ?"
            + " type(TestAllTypes{single_any: int_list}.single_any[0]) == string : true)"
            + " && (size(int_list) == 1 && int_list[0] == 1 ?"
            + " type(TestAllTypes{single_any: int_list}.single_any[0]) == double : true)"),
    JSON_ANY_TYPED_MAP_CONVERSION(
        "(size(string_int_map) == 1 && 'a' in string_int_map && string_int_map['a'] == 1 ?"
            + " type(TestAllTypes{single_any: string_int_map}.single_any['a']) == double : true)"
            + " && (size(int_int_map) == 0 ? TestAllTypes{single_any: int_int_map}.single_any == {}"
            + " : true)"),
    JSON_STRUCT_TYPED_MAP_EXTENSIONALITY(
        "(size(string_int_map) <= 2 ? TestAllTypes{single_struct: string_int_map} =="
            + " TestAllTypes{single_struct: string_int_map} : true)"),
    JSON_IDENTITY_SCALAR_LISTS_PAST_LIMIT(
        "(size(bool_list) == 6 && bool_list[5] == true ?"
            + " TestAllTypes{list_value: bool_list}.list_value[5] == true"
            + " && TestAllTypes{single_any: bool_list}.single_any[5] == true : true)"
            + " && (size(double_list) == 6 && double_list[5] == 1.0 ?"
            + " TestAllTypes{list_value: double_list}.list_value[5] == 1.0 : true)"
            + " && (size(string_list) == 6 && string_list[5] == 'x' ?"
            + " TestAllTypes{list_value: string_list}.list_value[5] == 'x' : true)"),
    JSON_IDENTITY_INT_LIST_IN_ANY_PAST_LIMIT(
        "size(int_list) == 6 && int_list[5] == 1 ?"
            + " TestAllTypes{repeated_any: int_list}.repeated_any[5] == 1 : true"),
    JSON_IDENTITY_STRUCT_MAP_PAST_LIMIT(
        "size(string_string_map) == 6 ? has(TestAllTypes{single_struct:"
            + " string_string_map}.single_struct) && TestAllTypes{single_struct:"
            + " string_string_map} == TestAllTypes{single_struct: string_string_map} : true"),
    JSON_CHILD_BUDGET_AT_LIMIT(
        "int_list == [0] ? TestAllTypes{single_value: [0, 0, 0, int_list]}.single_value =="
            + " [0.0, 0.0, 0.0, [0.0]] : true"),
    JSON_REBUILT_LIST_PRESERVES_LENGTH_PAST_LIMIT(
        "size(int_list) == 6 ? size(TestAllTypes{list_value: int_list}.list_value) == 6"
            + " && has(TestAllTypes{repeated_value: int_list}.repeated_value) : true"),
    JSON_NESTED_INT_LIST_SELF_EQUALITY(
        "size(nested_list) <= 2 ? TestAllTypes{list_value: nested_list} =="
            + " TestAllTypes{list_value: nested_list} : true"),
    JSON_ANY_KEEPS_WRAPPED_AND_FOLDED_INTS(
        "type(TestAllTypes{single_any: google.protobuf.Int64Value{value: 1}}.single_any) == int"
            + " && type(TestAllTypes{single_any: 1 + 1}.single_any) == int"
            + " && type(TestAllTypes{single_value: 1 + 1}.single_value) == double"),
    JSON_VALUE_SAFE_INT_CONVERSION_INJECTIVE(
        "x >= -9007199254740991 && x <= 9007199254740991 && y >= -9007199254740991"
            + " && y <= 9007199254740991 && TestAllTypes{single_value: x} =="
            + " TestAllTypes{single_value: y} ? x == y : true"),
    JSON_STRUCT_TYPED_MAP_PAST_LIMIT_KEEPS_SIZE(
        "size(string_int_map) == 6 ? has(TestAllTypes{single_struct:"
            + " string_int_map}.single_struct) && size(TestAllTypes{single_struct:"
            + " string_int_map}.single_struct) == 6 : true"),
    JSON_REPEATED_ANY_NESTED_LIST_PAST_LIMIT(
        "(size(nested_list) == 6 ? has(TestAllTypes{repeated_any: nested_list}.repeated_any) :"
            + " true) && (size(struct_int_list) == 6 ? has(TestAllTypes{repeated_value:"
            + " struct_int_list}.repeated_value) : true)"),
    LOGICAL_OR_CONSTANTS("true || false"),
    TYPE_NOT_STRING("dyn('int') != int && type(x) != dyn('int')"),
    TYPE_OF_TYPE(
        "type(type) == type && [int, string].all(t, type(t) == type) && type(type(dyn_var)) =="
            + " type && type(type_var) == type"),
    TYPE_IN_LIST("int in [int, string]"),
    TYPE_LIST_EQUALITY("type_list == type_list"),
    TYPE_OF_MESSAGE("type(TestAllTypes{}) == TestAllTypes"),
    // Elements of `dyn` inputs are never unknown.
    DYN_LIST_ELEMENT_NOT_UNKNOWN(
        "size(dyn_list) == 1 ? (dyn_list.exists(x, x == 1) || !dyn_list.exists(x, x == 1)) : true"),
    DYN_OPTIONAL_VALUE_NOT_UNKNOWN(
        "opt_dyn_var.hasValue() ? (opt_dyn_var.value() == 1 || opt_dyn_var.value() != 1) : true"),
    BOOL_ORDERING(
        "false < true && !(true < false) && false <= true && !(true <= false) && true > false"
            + " && !(false > true) && true >= false && !(false >= true)"),
    BOOL_ORDERING_REFLEXIVE("a <= a && a >= a && !(a < a) && !(a > a)"),
    TIMESTAMP_GREATER_EQUALS("timestamp(200) >= timestamp(100)"),
    DURATION_GREATER_EQUALS(
        "(timestamp(200) - timestamp(100)) >= (timestamp(150) - timestamp(100))"),
    DURATION_GREATER("(timestamp(200) - timestamp(100)) > (timestamp(150) - timestamp(100))"),
    TIMESTAMP_LESS("timestamp(100) < timestamp(200)"),
    DURATION_LESS("(timestamp(150) - timestamp(100)) < (timestamp(200) - timestamp(100))"),
    TIMESTAMP_VARIABLE_TYPE("type(ts) == type(timestamp(0))"),
    DURATION_VARIABLE_TYPE("type(dur) == type(timestamp(1) - timestamp(0))"),
    TIMESTAMP_VARIABLE_BOUNDS(
        "ts >= timestamp(-62135596800) && ts <= google.protobuf.Timestamp{seconds: 253402300799,"
            + " nanos: 999999999}"),
    TIMESTAMP_VARIABLE_SECONDS_BOUNDS("int(ts) >= -62135596800 && int(ts) <= 253402300799"),
    DURATION_VARIABLE_BOUNDS(
        "dur >= google.protobuf.Duration{seconds: -315576000000, nanos: -999999999} && dur <="
            + " google.protobuf.Duration{seconds: 315576000000, nanos: 999999999}"),
    CYCLIC_MACRO_SHADOWING_SAFETY("[1].all(x, [x].all(x, x == 1))"),
    TAUTOLOGY("x > 5 || x <= 5"),
    LIST_VARIABLE_CONSTRAINED("1 in int_list || !(1 in int_list)"),
    // Ints are found in int lists by their terms, past the unroll limit too.
    INT_IN_INT_LIST_PAST_UNROLL_LIMIT(
        "size(int_list) == 6 && int_list[5] == x ? x in int_list : true"),
    LIST_CONCATENATION("[1, 2, 3] == [1] + [2] + [3]"),
    LIST_CONTAINS_LIST("[1] in [[1]]"),
    UINT_MIN_RANGE("u >= 0u"),
    UINT_ARITHMETIC_ZERO("0u + 0u == 0u"),
    MAP_COMPREHENSION("{1: 2, 3: 4}.all(k, k > 0)"),
    NESTED_COMPREHENSIONS("[1, 2].all(x, [3, 4].all(y, x < y || y <= x))"),
    COMPREHENSION_EXISTS_UNKNOWN_INITIAL_STEP("[1, 2].exists(x, x == 1 ? unknown_var > 0 : true)"),
    CYCLIC_BIND_DOES_NOT_HANG("cel.bind(x, x, x) == x"),
    CEL_BIND_SHADOWING("cel.bind(x, 1, cel.bind(x, 2, x) + x) == 3"),
    CEL_BIND_TO_TRUE("cel.bind(x, true, !x) == false"),
    CEL_BIND_TO_FALSE("cel.bind(x, false, !x) == true"),
    STRING_TAUTOLOGY("role == role"),
    BYTES_TAUTOLOGY("by == by"),
    STRING_CONCATENATION("'a' + 'b' == 'ab'"),
    BYTES_CONCATENATION("b'a' + b'b' == b'ab'"),
    STRING_COMPARISON("'a' < 'b' || 'a' >= 'b'"),
    LIST_SIZE("size([1, 2]) == 2"),
    STRING_SIZE("size('abc') == 3"),
    BYTES_SIZE("size(b'abc') == 3"),
    CROSS_NUMERIC_EQUALITY_INT_DYN_TAUTOLOGY("1 == request || true"),
    MAP_SIZE("size({'a': 1, 'b': 2}) == 2"),
    EMPTY_LIST_SIZE("size([]) == 0"),
    EMPTY_MAP_SIZE("size({}) == 0"),
    LIST_CONCATENATION_SIZE("size(int_list + [1]) == size(int_list) + 1"),
    STRING_CONCATENATION_SIZE("size(role + 'a') == size(role) + 1"),
    BYTES_CONCATENATION_SIZE("size(by + b'a') == size(by) + 1"),
    LIST_SIZE_NON_NEGATIVE("size(int_list) >= 0"),
    STRING_SIZE_NON_NEGATIVE("size(role) >= 0"),
    MAP_SIZE_NON_NEGATIVE("size(string_int_map) >= 0"),
    MEMBER_LIST_SIZE("[1, 2].size() == 2"),
    MEMBER_STRING_SIZE("'abc'.size() == 3"),
    MEMBER_BYTES_SIZE("b'abc'.size() == 3"),
    MEMBER_MAP_SIZE("{'a': 1, 'b': 2}.size() == 2"),
    MAP_LOOKUP_EQUALITY("!(x == y) || {x: 1, 'b': 2}[x] == {y: 1, 'b': 2}[y]"),
    MAP_INSERT_SIZE(
        "dyn_map == {'a': 1, 'b': 2} && type(dyn_map['b']) == int ?"
            + " size(dyn_map.transformMap(k, v, v > 1, v * 2)) == 1 : true"),
    UNSET_MAP_FIELD_SIZE("TestAllTypes{}.map_int64_int64.size() == 0"),
    STRING_CONTAINS_SELF("role.contains(role)"),
    STRING_STARTS_WITH_SELF("role.startsWith(role)"),
    STRING_ENDS_WITH_SELF("role.endsWith(role)"),
    STRING_CONTAINS_SUBSTRING("'abcdef'.contains('bcd')"),
    STRING_STARTS_WITH_PREFIX("'abcdef'.startsWith('abc')"),
    STRING_ENDS_WITH_SUFFIX("'abcdef'.endsWith('def')"),
    STRING_CONTAINS_FALSE("!'abcdef'.contains('xyz')"),
    STRING_STARTS_WITH_FALSE("!'abcdef'.startsWith('xyz')"),
    STRING_ENDS_WITH_FALSE("!'abcdef'.endsWith('xyz')"),
    BYTES_COMPARISON("b'a' < b'b' || b'a' >= b'b'"),
    UINT_MUL_ZERO("0u * 0u == 0u"),
    UINT_DIV("1u / 1u == 1u"),
    UINT_MOD("1u % 1u == 0u"),
    INT_MOD("1 % 1 == 0"),
    EXISTS_TRUE_COMPREHENSION("[1].exists(x, true) == true"),
    COMPREHENSION_EXACT_LIMIT("[1, 2, 3].all(x, x > 0) == true"),
    MAP_COMPREHENSION_EXACT_LIMIT("{1: 1, 2: 2, 3: 3}.all(k, k > 0) == true"),
    EMPTY_LIST_ALL("[].all(x, false)"),
    EMPTY_LIST_EXISTS("[].exists(x, true) == false"),
    EMPTY_LIST_MAP("[].map(x, true) == []"),
    EMPTY_LIST_FILTER("[].filter(x, true) == []"),
    COMPREHENSION_NON_STRICT_SHORT_CIRCUIT_ALL("[1, 0].all(x, 1 / x < 0) == false"),
    COMPREHENSION_NON_STRICT_SHORT_CIRCUIT_EXISTS("[1, 0].exists(x, 1 / x > 0) == true"),
    COMPREHENSION_SHADOWING_NON_STRICT_EXISTS(
        "cel.bind(x, 5, [2, 0].exists(x, x == 2 || 1 / x == 10) && x == 5)"),
    COMPREHENSION_SHADOWING_NON_STRICT_ALL(
        "cel.bind(x, 5, [0, 2].all(x, x != 0 && 1 / x == 0) == false && x == 5)"),
    MAP_NESTED_MACROS("{'a': x, 'b': y}.all(k, {'a': x, 'b': y}.exists(k2, k == k2))"),
    MAP_MACRO_ITER_VAR_NOT_REFERENCED(
        "{'a': x, 'b': y}.all(i, {'a': x, 'b': y}.exists(i, i == 'a' || i == 'b'))"),
    MAP_MACRO_SHADOWED_VARIABLE(
        "{'a': x, 'b': y}.all(z, {'a': x, 'b': y}.exists(z, z == 'a' || z == 'b'))"),
    MAP_LITERAL_VARIABLE_VALUE("{'a': x}['a'] == x"),
    HETEROGENEOUS_LARGE_UINT_INT_VARIABLE_NEQ(
        "unknown_var == " + CelNumericBounds.MAX_UINT64 + "u ? unknown_var != -1 : true"),
    MAP_LITERAL_VARIABLE_KEY("x != y ? {x: 1, y: 2}[x] == 1 : true"),
    MAP_MACRO_LIST_RETURN("{'a': 1, 'b': 2}.map(x, x + 'a') == ['aa', 'ba']"),
    MAP_LITERAL_NESTED_LIST("{'a': [1, 2]} == {'a': [1, 2]}"),
    LIST_NESTED_LIST("[[1]] == [[1]]"),
    LIST_DEEPLY_NESTED_LIST("[[[1]]] == [[[1]]]"),
    MAP_DEEPLY_NESTED_MAP("{'a': {'b': {'c': 1}}} == {'a': {'b': {'c': 1}}}"),
    MAP_CONTAINS_LIST_OF_MAPS("{'a': [{'b': 1}]} == {'a': [{'b': 1}]}"),
    LIST_CONTAINS_MAP_OF_LISTS("[{'a': [1]}] == [{'a': [1]}]"),
    MAP_COMPREHENSION_NESTED_STRUCTURE("[1, 2].map(x, {'a': x}) == [{'a': 1}, {'a': 2}]"),
    HETEROGENEOUS_LIST_LITERAL("['string', 1, true] == ['string', 1, true]"),
    HETEROGENEOUS_NUMERIC_LIST_LITERAL("[1, 1.5] == [1.0, 1.5]"),
    HETEROGENEOUS_NUMERIC_LIST_LITERAL_NEQ("[1, 1.5] != [2.0, 1.5]"),
    CROSS_TYPE_NUMERIC_EQUALITY_INT_UINT("[x, u] == [u, x] || [x, u] != [u, x]"),
    CROSS_TYPE_NUMERIC_EQUALITY_INT_DOUBLE("[x, d] == [d, x] || [x, d] != [d, x]"),
    DYNAMIC_LIST_EQUALITY_CROSS_TYPE("dyn_var == [1] ? dyn_var == [1u] : true"),
    HETEROGENEOUS_MAP_LITERAL("{'key': 1, 'key2': 'string'} == {'key': 1, 'key2': 'string'}"),
    DYNAMIC_ELEMENT_LIST_EQUALITY("[port] == [port]"),
    DYNAMIC_ELEMENT_NESTED_LIST_EQUALITY("[[port]] == [[port]]"),
    STATIC_LIST_STATIC_INDEX("[1, 2][0] == 1"),
    ALL_MACRO_SHORT_CIRCUIT_EARLY("[1, 0].all(x, 1 / x == 0) == false"),
    TYPED_LIST_HOMOGENEOUS("(int_list + [1])[0] >= 0 || (int_list + [1])[0] < 0"),
    STATIC_NUMERIC_EQUALITY_INT("x == x"),
    STATIC_NUMERIC_EQUALITY_UINT("u == u"),
    DYNAMIC_MAP_EQUALITY("string_int_map == {'a': 1} || string_int_map != {'a': 1}"),
    // A dyn map equal to a declared map has as many distinct keys.
    DYN_MAP_EQUAL_TO_DECLARED_MAP_KEYS(
        "string_int_map == {'a': 1, 'b': 2} && dyn_var == string_int_map"
            + " ? 'b' in dyn_var && !('c' in dyn_var) : true"),
    DYNAMIC_LIST_COMPREHENSION_ALL_SHORT_CIRCUITS_ERROR(
        "dyn_list == [false, 1] ? (dyn_list.all(x, x) == false) : true"),
    DYNAMIC_LIST_COMPREHENSION_EXISTS_SHORT_CIRCUITS_ERROR(
        "dyn_list == [true, 1] ? (dyn_list.exists(x, x) == true) : true"),
    DYNAMIC_LIST_COMPREHENSION_EMPTY_ALL_IS_TRUE(
        "dyn_list == [] ? dyn_list.all(x, false) == true : true"),
    DYNAMIC_LIST_COMPREHENSION_EMPTY_EXISTS_IS_FALSE(
        "dyn_list == [] ? dyn_list.exists(x, true) == false : true"),
    DYNAMIC_MAP_COMPREHENSION_HETEROGENEOUS_KEYS(
        "dyn_map == {'a': 1, 'b': 2} ? dyn_map.all(k, k != 1) : true"),
    DYNAMIC_LIST_VACUOUS_TRUTH_SWALLOWS_ERROR("dyn_list == [] ? dyn_list.all(x, 1/0 == 1) : true"),
    LARGE_NUMBER_OF_LIST_EQUALITIES(
        IntStream.range(0, 1000)
            .mapToObj(i -> String.format("[%d] == [%d]", i, i))
            .collect(joining(" && "))),
    DYNAMIC_MAP_KEY_EXTENSIONALITY(
        "dyn_map == {'a': 1, 'b': 2} ? dyn_map.all(k, k in {'a': 1, 'b': 2}) : true"),
    DYNAMIC_LIST_MAP_STANDARD("int_list == [1, 2, 3] ? int_list.map(x, x * 2) == [2, 4, 6] : true"),
    DYNAMIC_LIST_FILTER_STANDARD(
        "int_list == [1, 2, 3] ? int_list.filter(x, x % 2 != 0) == [1, 3] : true"),
    DYNAMIC_LIST_MACRO_CHAINING(
        "int_list == [1, 2, 3] ? int_list.filter(x, x > 1).map(y, y * 10) == [20, 30] : true"),
    DYNAMIC_LIST_MAP_NESTED_LISTS(
        "int_list == [1, 2] ? int_list.map(x, [x, x]) == [[1, 1], [2, 2]] : true"),
    DYNAMIC_LIST_MACRO_EMPTY_IDENTITY(
        "int_list == [] ? int_list.map(x, x * 2) == [] && int_list.filter(x, true) == [] : true"),
    DYNAMIC_LIST_NESTED_SHADOWING_COLLISION(
        "int_list == [1, 2] ? int_list.map(x, int_list.filter(x, x > 1)) == [[2], [2]] : true"),
    DYNAMIC_LIST_FILTER_TO_EMPTY("int_list == [1, 2, 3] ? int_list.filter(x, x > 10) == [] : true"),
    DYNAMIC_LIST_MAP_PRESERVES_ACCUMULATOR_OUT_OF_BOUNDS(
        "int_list == [99] ? int_list.map(x, x + 1) == [100] : true"),
    DYNAMIC_LIST_MATRIX_GENERATION(
        "int_list == [1, 2] ? int_list.map(x, [x * 2]) == [[2], [4]] : true"),
    DIVIDE_TRUNCATED("-5 / 3 == -1"),
    MODULO_TRUNCATED("-5 % 3 == -2"),
    EXPLICIT_DEFAULT_READ("TestAllTypes{single_int32: 0}.single_int32 == 0"),
    // Repeated and map fields are unset exactly when empty.
    STRUCT_REPEATED_EQ_UNSET_IFF_EMPTY(
        "(TestAllTypes{repeated_int64: int_list} == TestAllTypes{}) == (int_list == [])"),
    STRUCT_MAP_EQ_UNSET_IFF_EMPTY(
        "(TestAllTypes{map_string_int64: string_int_map} == TestAllTypes{})"
            + " == (size(string_int_map) == 0)"),
    STRUCT_EMPTY_REPEATED_NOT_PRESENT("!has(TestAllTypes{repeated_int64: []}.repeated_int64)"),
    // The last entry for a field wins.
    STRUCT_REPEATED_FIELD_ENTRY_RESET_TO_EMPTY(
        "TestAllTypes{repeated_int64: [1], repeated_int64: []} == TestAllTypes{}"),
    STRUCT_REPEATED_FIELD_ENTRY_RESET_TO_DEFAULT(
        "TestAllTypes{single_int64: 1, single_int64: 0} == TestAllTypes{}"),
    // Unset fields read through dyn are their default in the message's runtime type.
    DYN_MESSAGE_EMPTY_REPEATED_FIELD("dyn(TestAllTypes{repeated_int64: []}).repeated_int64 == []"),
    DYN_MESSAGE_DEFAULT_SCALAR_FIELD("dyn(TestAllTypes{single_int64: 0}).single_int64 == 0"),
    DYN_MESSAGE_UNSET_NESTED_FIELD("dyn(TestAllTypes.NestedMessage{}).bb == 0"),
    DYN_MESSAGE_UNSET_ENUM_FIELD("dyn(TestAllTypes{}).standalone_enum == 0"),
    DYN_MESSAGE_SET_FIELD_TYPE("type(dyn(test_all_types).single_string) == string"),
    STRUCT_DEFAULT_ENUM_EQ_UNSET("TestAllTypes{standalone_enum: 0} == TestAllTypes{}"),
    // An absent optional entry's key may repeat.
    MAP_LITERAL_ABSENT_OPTIONAL_KEY_REPEATED("{?1: optional.none(), 1: 'b'}[1] == 'b'"),
    // Map keys and values compare by CEL equality: numerically across int, uint and double.
    MAP_LITERAL_EQ_ACROSS_NUMERIC_KEYS("dyn({1: 'a'}) == {1u: 'a'}"),
    MAP_LITERAL_EQ_ACROSS_NUMERIC_VALUES("dyn({'a': 1}) == {'a': 1.0}"),
    MAP_LITERAL_NAN_VALUE_NEQ("{'a': 0.0 / 0.0} != {'a': 0.0 / 0.0}"),
    MAP_LITERAL_EQ_ACROSS_NUMERIC_LIST_VALUES("dyn({'a': [1]}) == {'a': [1.0]}"),
    MAP_LITERAL_EQ_ACROSS_NUMERIC_MAP_VALUES("dyn({'a': {1: 'x'}}) == {'a': {1u: 'x'}}"),
    MAP_LITERAL_LEFT_EQ_ACROSS_NUMERIC_KEYS("{1u: 'a'} == dyn({1: 'a'})"),
    MAP_LITERAL_WITH_ABSENT_OPTIONAL_ENTRY_EQ("{?'b': optional.none(), 'a': 1} == dyn({'a': 1.0})"),
    MAP_LITERAL_WITH_VARIABLE_KEY_EQ("x == 1 ? {x: 1} == dyn({1u: 1.0}) : true"),
    MAP_LITERAL_SIZE_NEQ("dyn({1: 'a'}) != {1u: 'a', 2: 'b'}"),
    MAP_VARIABLE_EQ_LITERAL_ACROSS_NUMERIC_VALUES(
        "string_int_map == {'a': 1} ? dyn(string_int_map) == {'a': 1.0} : true"),
    IN_MAP_NUMERIC_KEYS("dyn(1.0) in {1: 'a'} && dyn(1u) in {1: 'a'} && !(dyn(1.5) in {1: 'a'})"),
    IN_TYPED_MAP_NUMERIC_KEYS("!(dyn(1.0) in string_int_map) && !(dyn(1u) in string_int_map)"),
    MAP_LITERAL_SINGLE_VARIABLE_KEY_LIST_VALUE("x == 1 ? {x: [1]} == dyn({1: [1.0]}) : true"),
    MAP_LITERALS_PREFER_LIST_LITERAL_VALUES(
        "int_list == [1] ? {'a': dyn(int_list)} == {'a': [1.0]} : true"),
    MAP_EQ_LITERAL_ABSENT_KEY("dyn_var == {'a': 1} ? !('b' in dyn_var) : true"),
    MAP_EQ_LITERAL_VALID_VALUE("x == -1 && dyn_var == {'a': x} ? dyn_var == {'a': -1} : true"),
    TYPED_MAP_EQ_LITERAL(
        "'a' in string_int_map && size(string_int_map) == 1 && string_int_map['a'] == 1 ?"
            + " string_int_map == {'a': 1} : true"),
    // Lists and maps that aren't literals compare by CEL equality, and so does `in` on lists.
    MAP_VARIABLES_EQ_ACROSS_NUMERIC_KEYS(
        "dyn_map == {1: 'a'} && dyn_var == {1u: 'a'} ? dyn_map == dyn_var : true"),
    IN_LIST_ACROSS_NUMERIC_ELEMENTS(
        "dyn(1) in [dyn(1.0)] && dyn(1.0) in [dyn(1)] && dyn(1u) in [dyn(1.0)]"),
    IN_LIST_ACROSS_NUMERIC_NESTED_ELEMENTS("[1] in [dyn([1.0])]"),
    IN_LIST_AT_UNROLL_LIMIT(
        "!(2 in [0, 0, 0, 0] + [dyn(1.0)]) && !(2 in [0, 0, 0, 0, 0, dyn(1.0)])"),
    DYN_CONTAINER_EQUALITY_SYMMETRIC("(dyn(int_list) == dyn_var) == (dyn_var == dyn(int_list))"),
    LIST_VARIABLES_EQ_WITHIN_LENGTH(
        "size(int_list) == 1 && size(int_list_2) == 1 && int_list[0] == int_list_2[0] ?"
            + " int_list + [] == int_list_2 : true"),
    MAP_VARIABLES_NEQ_SIZE(
        "dyn_map == {1: 'a'} && dyn_var == {1: 'a', 2: 'b'} ? dyn_map != dyn_var : true"),
    // Whether an empty list(dyn) field is set is the same in every literal.
    STRUCT_EMPTY_LIST_DYN_FIELD_PRESENCE_CONSISTENT(
        "has(TestAllTypes{list_value: []}.list_value)"
            + " == has(TestAllTypes{list_value: []}.list_value)"),
    STRUCT_EMPTY_MESSAGE_FIELD_INEQUALITY(
        "TestAllTypes{standalone_message: TestAllTypes.NestedMessage{}} != TestAllTypes{}"),
    IEEE_754_NAN_NEQ_ITSELF("(0.0 / 0.0) != (0.0 / 0.0)"),
    IEEE_754_NAN_RELATIONAL_OPS_FALSE("!((0.0 / 0.0) < 1.0 || (0.0 / 0.0) >= 1.0)"),
    IEEE_754_INFINITY_EQ("(1.0 / 0.0) == (2.0 / 0.0)"),
    IEEE_754_INFINITY_ADD_FINITE_EQ_INFINITY("(1.0 / 0.0) + 9999999.0 == (1.0 / 0.0)"),
    IEEE_754_INFINITY_GT_NEG_INFINITY("(1.0 / 0.0) > (-1.0 / 0.0)"),
    IEEE_754_INFINITY_NEQ_NEG_INFINITY("(1.0 / 0.0) != (1.0 / -0.0)"),
    IEEE_754_NEG_ZERO_EQ("-0.0 == 0.0"),
    OPTIONAL_NONE_EQ_NONE("optional.none() == optional.none()"),
    OPTIONAL_OF_EQ_OF("optional.of(1) == optional.of(1)"),
    OPTIONAL_OF_NEQ_NONE("optional.of(1) != optional.none()"),
    OPTIONAL_OF_NUMERICALLY_EQUAL("dyn(optional.of(1)) == optional.of(1.0)"),
    OPTIONAL_OF_NAN_NEQ_ITSELF("optional.of(0.0 / 0.0) != optional.of(0.0 / 0.0)"),
    OPTIONAL_OF_NEG_ZERO_EQ("optional.of(0.0) == optional.of(-0.0)"),
    OPTIONAL_OF_LIST_NUMERICALLY_EQUAL("optional.of([dyn(1)]) == optional.of([dyn(1.0)])"),
    OPTIONAL_NEQ_NON_OPTIONAL("dyn_var == 1 ? opt_var != dyn_var : true"),
    OPTIONAL_OF_LIST_VAR_EQ_ITSELF("optional.of(int_list) == optional.of(int_list)"),
    OPTIONAL_LIST_IN_LIST_LITERAL_NUMERICALLY_EQUAL(
        "[optional.of([dyn(1)])] == [optional.of([dyn(1.0)])]"),
    OPTIONAL_SELECT_NUMERICALLY_EQUAL("optional.of({'a': dyn(1)}).a == optional.of(1.0)"),
    OPTIONAL_MAP_VAR_IN_MAP_LITERAL(
        "string_int_map == {'k': 1}"
            + " ? {'a': optional.of(string_int_map)} == {'a': optional.of({'k': 1})} : true"),
    // `int_list` holds ints past the unroll limit too.
    OPTIONAL_OF_LIST_VAR_PAST_UNROLL_LIMIT(
        "optional.of(int_list) == optional.of([1, 2, 3, 4, 5, 6]) && int_list_2 == [1, 2, 3, 4, 5,"
            + " 6] ? int_list == int_list_2 : true"),
    OPTIONAL_VALUE("optional.of('test').value() == 'test'"),
    OPTIONAL_HAS_VALUE_TRUE("optional.of(true).hasValue()"),
    OPTIONAL_HAS_VALUE_FALSE("!optional.none().hasValue()"),
    OPTIONAL_OR_VALUE_FALLBACK("optional.none().orValue(5) == 5"),
    OPTIONAL_OR_VALUE_PRIMARY("optional.of(5).orValue(10) == 5"),
    OPTIONAL_OR_FALLBACK("optional.none().or(optional.of(5)) == optional.of(5)"),
    OPTIONAL_OR_PRIMARY("optional.of(5).or(optional.none()) == optional.of(5)"),
    OPTIONAL_OF_EQ_OF_VAR("optional.of(x) == optional.of(x)"),
    OPTIONAL_OF_NEQ_OF_VAR("x != y ? optional.of(x) != optional.of(y) : true"),
    OPTIONAL_OR_VALUE_VAR("optional.of(x).orValue(y) == x"),
    OPTIONAL_OR_VALUE_SKIPS_FAILING_ALTERNATIVE("optional.of(x).orValue(1 / 0) == x"),
    OPTIONAL_OR_SKIPS_FAILING_ALTERNATIVE(
        "optional.of(x).or(optional.of(1 / 0)) == optional.of(x)"),
    NARROWED_MAP_INDEXED_AS_LIST(
        "dyn_var == optional.of([2]) ? dyn_var.orValue({0: 1})[0] == 2 : true"),
    NARROWED_LIST_INDEXED_AS_MAP(
        "dyn_var == optional.of({0: 2}) ? dyn_var.orValue([1])[0] == 2 : true"),
    NARROWED_LIST_GIVEN_OPTIONAL(
        "dyn_var == optional.of(optional.of([2]))"
            + " ? dyn(dyn_var.orValue([1])[0]) == optional.of(2) : true"),
    NARROWED_LIST_GIVEN_OPTIONAL_OPTIONAL_INDEX(
        "dyn_var == optional.of(optional.of([2]))"
            + " ? dyn(dyn_var.orValue([1])[?0]) == optional.of(2) : true"),
    NARROWED_OPTIONAL_INDEX(
        "dyn_var == optional.of(['a'])"
            + " ? dyn(dyn_var.orValue(optional.of([1]))[0]) == 'a' : true"),
    NARROWED_OPTIONAL_OPTIONAL_INDEX(
        "dyn_var == optional.of([2])"
            + " ? dyn_var.orValue(optional.of([1]))[?0] == optional.of(2) : true"),
    NARROWED_OPTIONAL_MAP_INDEX(
        "dyn_var == optional.of({'a': 2})"
            + " ? dyn(dyn_var.orValue(optional.of({'a': 1}))['a']) == 2 : true"),
    // An empty optional gives an empty optional for any key.
    OPTIONAL_LIST_INDEXED_BY_STRING("TestAllTypes{}.?repeated_int64[dyn('a')] == optional.none()"),
    OPTIONAL_LIST_OPTIONALLY_INDEXED_BY_STRING(
        "TestAllTypes{}.?repeated_int64[?dyn('a')] == optional.none()"),
    NARROWED_OPTIONAL_DYN_INDEX(
        "dyn_var == optional.of([2]) ? dyn_var.orValue(optional.of(dyn([1])))[0] == 2 : true"),
    NARROWED_OPTIONAL_DYN_OPTIONAL_INDEX(
        "dyn_var == optional.of([2]) ? dyn_var.orValue(optional.of(dyn([1])))[?0] == optional.of(2)"
            + " : true"),
    OPTIONAL_OR_VALUE_FALLBACK_VAR("optional.none().orValue(x) == x"),
    OPTIONAL_OR_VAR("optional.of(x).or(optional.of(y)) == optional.of(x)"),
    OPTIONAL_OR_FALLBACK_VAR("optional.none().or(optional.of(x)) == optional.of(x)"),
    OPTIONAL_OR_NONE_IS_NONE("optional.none().or(optional.none()) == optional.none()"),
    OPTIONAL_VALUE_VAR("optional.of(x).value() == x"),
    OPTIONAL_HAS_VALUE_VAR("optional.of(x).hasValue()"),
    OPTIONAL_VAR_HAS_VALUE_IMPLIES_INT("opt_var.hasValue() ? type(opt_var.value()) == int : true"),
    OPTIONAL_LIST_INDEX("size(int_list) > 0 ? int_list[?0].value() == int_list[0] : true"),
    OPTIONAL_MAP_INDEX(
        "'a' in string_int_map ? string_int_map[?'a'].value() == string_int_map['a'] : true"),

    IEEE_754_PROTO_NEG_ZERO_NEQ(
        "TestAllTypes{single_double: -0.0} != TestAllTypes{single_double: 0.0}"),
    IEEE_754_ROUND_NEAREST_TIES_TO_EVEN_DOWN("1.0 + 1.1102230246251565e-16 == 1.0"),
    IEEE_754_ROUND_NEAREST_TIES_TO_EVEN_UP(
        "1.0 + 2.220446049250313e-16 + 1.1102230246251565e-16 == 1.0 + 2.0 *"
            + " 2.220446049250313e-16"),
    IEEE_754_NEG_ZERO_IN_LIST("-0.0 in [0.0]"),
    IEEE_754_POS_ZERO_IN_LIST("0.0 in [-0.0]"),
    IEEE_754_NAN_IN_LIST_FALSE("!((0.0/0.0) in [1.0, (0.0/0.0)])"),
    CROSS_TYPE_NUMERIC_LESS_NAN_INT_FALSE("!(x < (0.0 / 0.0))"),
    CROSS_TYPE_NUMERIC_LESS_INT_NAN_FALSE("!((0.0 / 0.0) < x)"),
    CROSS_TYPE_NUMERIC_LESS_EQUALS_NAN_INT_FALSE("!(x <= (0.0 / 0.0))"),
    CROSS_TYPE_NUMERIC_GREATER_NAN_INT_FALSE("!(x > (0.0 / 0.0))"),
    CROSS_TYPE_NUMERIC_GREATER_EQUALS_NAN_INT_FALSE("!(x >= (0.0 / 0.0))"),
    CROSS_TYPE_NUMERIC_LESS_NAN_UINT_FALSE("!(u < (0.0 / 0.0))"),
    CROSS_TYPE_NUMERIC_LESS_UINT_NAN_FALSE("!((0.0 / 0.0) < u)"),
    CROSS_TYPE_NUMERIC_LESS_EQUALS_NAN_UINT_FALSE("!(u <= (0.0 / 0.0))"),
    CROSS_TYPE_NUMERIC_GREATER_NAN_UINT_FALSE("!(u > (0.0 / 0.0))"),
    CROSS_TYPE_NUMERIC_GREATER_EQUALS_NAN_UINT_FALSE("!(u >= (0.0 / 0.0))"),
    CROSS_TYPE_NUMERIC_LESS_POS_INF_INT("x < (1.0 / 0.0)"),
    CROSS_TYPE_NUMERIC_LESS_EQUALS_POS_INF_INT("x <= (1.0 / 0.0)"),
    CROSS_TYPE_NUMERIC_GREATER_POS_INF_INT_FALSE("!(x > (1.0 / 0.0))"),
    CROSS_TYPE_NUMERIC_GREATER_EQUALS_POS_INF_INT_FALSE("!(x >= (1.0 / 0.0))"),
    CROSS_TYPE_NUMERIC_GREATER_POS_INF_DOUBLE_INT("(1.0 / 0.0) > x"),
    CROSS_TYPE_NUMERIC_GREATER_EQUALS_POS_INF_DOUBLE_INT("(1.0 / 0.0) >= x"),
    CROSS_TYPE_NUMERIC_LESS_POS_INF_DOUBLE_INT_FALSE("!((1.0 / 0.0) < x)"),
    CROSS_TYPE_NUMERIC_LESS_EQUALS_POS_INF_DOUBLE_INT_FALSE("!((1.0 / 0.0) <= x)"),
    CROSS_TYPE_NUMERIC_GREATER_NEG_INF_INT("x > (-1.0 / 0.0)"),
    CROSS_TYPE_NUMERIC_GREATER_EQUALS_NEG_INF_INT("x >= (-1.0 / 0.0)"),
    CROSS_TYPE_NUMERIC_LESS_NEG_INF_INT_FALSE("!(x < (-1.0 / 0.0))"),
    CROSS_TYPE_NUMERIC_LESS_EQUALS_NEG_INF_INT_FALSE("!(x <= (-1.0 / 0.0))"),
    CROSS_TYPE_NUMERIC_LESS_NEG_INF_DOUBLE_INT("(-1.0 / 0.0) < x"),
    CROSS_TYPE_NUMERIC_LESS_EQUALS_NEG_INF_DOUBLE_INT("(-1.0 / 0.0) <= x"),
    CROSS_TYPE_NUMERIC_LESS_POS_INF_UINT("u < (1.0 / 0.0)"),
    CROSS_TYPE_NUMERIC_LESS_EQUALS_POS_INF_UINT("u <= (1.0 / 0.0)"),
    CROSS_TYPE_NUMERIC_GREATER_NEG_INF_UINT("u > (-1.0 / 0.0)"),
    CROSS_TYPE_NUMERIC_GREATER_EQUALS_NEG_INF_UINT("u >= (-1.0 / 0.0)"),
    STRING_IN_LIST("'b' in ['a', 'b', 'c']"),
    INT_IN_MAP("1 in {1: 2}"),
    MAP_MISSING_KEY("!(3 in {1: 'a', 2: 'b'})"),
    MAP_VARIABLE_CONSTRAINED("'a' in string_int_map || !('a' in string_int_map)"),
    NESTED_MAP_CONTAINS("1 in {'a': {1: 'b'}}['a']"),
    HETEROGENEOUS_INT_DOUBLE_LT("1 < 2.0"),
    HETEROGENEOUS_DOUBLE_INT_LT("1.0 < 2"),
    HETEROGENEOUS_UINT_DOUBLE_LT("1u < 2.0"),
    HETEROGENEOUS_DOUBLE_UINT_LT("1.0 < 2u"),
    HETEROGENEOUS_INT_UINT_LT("1 < 2u"),
    HETEROGENEOUS_UINT_INT_LT("1u < 2"),
    HETEROGENEOUS_INT_DOUBLE_GT("2 > 1.0"),
    HETEROGENEOUS_DOUBLE_INT_GT("2.0 > 1"),
    HETEROGENEOUS_UINT_DOUBLE_GT("2u > 1.0"),
    HETEROGENEOUS_DOUBLE_UINT_GT("2.0 > 1u"),
    HETEROGENEOUS_INT_UINT_GT("2 > 1u"),
    HETEROGENEOUS_UINT_INT_GT("2u > 1"),
    HETEROGENEOUS_INT_DOUBLE_LE("1 <= 2.0"),
    HETEROGENEOUS_DOUBLE_INT_LE("1.0 <= 2"),
    HETEROGENEOUS_UINT_DOUBLE_LE("1u <= 2.0"),
    HETEROGENEOUS_DOUBLE_UINT_LE("1.0 <= 2u"),
    HETEROGENEOUS_INT_UINT_LE("1 <= 2u"),
    HETEROGENEOUS_UINT_INT_LE("1u <= 2"),
    HETEROGENEOUS_INT_DOUBLE_GE("2 >= 1.0"),
    HETEROGENEOUS_DOUBLE_INT_GE("2.0 >= 1"),
    HETEROGENEOUS_UINT_DOUBLE_GE("2u >= 1.0"),
    HETEROGENEOUS_DOUBLE_UINT_GE("2.0 >= 1u"),
    HETEROGENEOUS_INT_UINT_GE("2 >= 1u"),
    HETEROGENEOUS_UINT_INT_GE("2u >= 1"),
    HETEROGENEOUS_INT_DOUBLE_PRECISION("9007199254740993 > 9007199254740992.0"),
    HETEROGENEOUS_NEGATIVE_INT_DOUBLE_PRECISION("-9007199254740993 < -9007199254740992.0"),
    HETEROGENEOUS_INT_EQ_DOUBLE(
        "type(dyn_var) == int && type(dyn_var2) == double && dyn_var == 1 && dyn_var2 == 1.0 ?"
            + " dyn_var == dyn_var2 : true"),
    HETEROGENEOUS_INT_NEQ_DOUBLE(
        "type(dyn_var) == int && type(dyn_var2) == double && dyn_var == 1 && dyn_var2 == 1.5 ?"
            + " dyn_var != dyn_var2 : true"),
    HETEROGENEOUS_INF_VS_INT("dyn_var == 9223372036854775807 ? dyn_var != 1.0 / 0.0 : true"),
    HETEROGENEOUS_NAN_VS_INT("dyn_var == 1 ? dyn_var != 0.0 / 0.0 : true"),
    HETEROGENEOUS_INT_UINT_VARIABLE_EQ("unknown_var == 1u ? unknown_var == 1 : true"),
    HETEROGENEOUS_INT_UINT_VARIABLE_VARIABLE_EQ(
        "unknown_var == u && x == 1 && u == 1u ? unknown_var == x : true"),
    HETEROGENEOUS_UINT_INT_VARIABLE_VARIABLE_EQ(
        "unknown_var == x && u == 1u && x == 1 ? unknown_var == u : true"),
    HETEROGENEOUS_INT_UINT_VARIABLE_NEQ("unknown_var == 2u ? unknown_var != 1 : true"),
    HETEROGENEOUS_DOUBLE_INT_OVERFLOW(
        "unknown_var == 9223372036854775807 ? unknown_var != 1e100 : true"),
    HETEROGENEOUS_MAX_EXACT_INT("dyn(9007199254740992) == 9007199254740992.0"),
    HETEROGENEOUS_MIN_EXACT_INT("dyn(-9007199254740992) == -9007199254740992.0"),
    HETEROGENEOUS_INT_BELOW_DOUBLE_ABOVE_TWO_TO_63("x < 9223372036854777856.0"),
    HETEROGENEOUS_INT_AT_LEAST_MIN("x >= -9223372036854775808.0"),
    HETEROGENEOUS_INT_ABOVE_MINUS_TWO_TO_64("x > -18446744073709551616.0"),
    // Runtimes round u to a double, so this only holds for uints that convert exactly.
    HETEROGENEOUS_UINT_BELOW_TWO_TO_64(
        "u <= 9007199254740992u ? u < 18446744073709551616.0 : true"),
    HETEROGENEOUS_ZERO_ORDERING("(x < 0.0) == (x < 0) && (x < -0.0) == (x < 0)"),
    HETEROGENEOUS_SUBNORMAL_ORDERING("x > 0 ? dyn(x) > 4.9e-324 : dyn(x) < 4.9e-324"),
    HETEROGENEOUS_INT_PRECISION_LOSS_POS("dyn(9007199254740993) == 9007199254740992.0"),
    HETEROGENEOUS_INT_PRECISION_LOSS_NEG("dyn(-9007199254740993) == -9007199254740992.0"),
    HETEROGENEOUS_UINT_PRECISION_LOSS("dyn(9007199254740993u) == 9007199254740992.0"),
    HETEROGENEOUS_LONG_MAX_VS_DOUBLE("dyn(9223372036854775807) == 9223372036854775808.0"),
    HETEROGENEOUS_STATIC_INT_DOUBLE_EQ("dyn(1) == 1.0"),
    HETEROGENEOUS_STATIC_UINT_DOUBLE_EQ("dyn(1u) == 1.0"),
    HETEROGENEOUS_STATIC_INT_UINT_EQ("dyn(1) == 1u"),
    HETEROGENEOUS_LONG_MIN_VS_DOUBLE(
        "dyn_var == -9223372036854775808.0 ? dyn_var == -9223372036854775808.0 : true"),
    HETEROGENEOUS_UINT_MAX_VS_DOUBLE("dyn(18446744073709551615u) == 18446744073709551616.0"),
    HETEROGENEOUS_UINT_OVERFLOW_VS_DOUBLE("dyn_var == 1e100 ? type(dyn_var) != uint : true"),
    HETEROGENEOUS_UINT_NEG_VS_DOUBLE("dyn_var == -1.0 ? type(dyn_var) != uint : true"),
    HETEROGENEOUS_INT_OVERFLOW_VS_DOUBLE("dyn_var == 1e100 ? type(dyn_var) != int : true"),
    HETEROGENEOUS_INT_UNDERFLOW_VS_DOUBLE(
        "dyn_var == -9223372036854777856.0 ? type(dyn_var) != int : true"),
    HETEROGENEOUS_INT_NON_INTEGER_DOUBLE_INEQUALITY("dyn(x) != 1.5"),
    HETEROGENEOUS_INT_OUT_OF_BOUNDS_POS_DOUBLE_INEQUALITY("dyn(x) != 9223372036854777856.0"),
    HETEROGENEOUS_INT_OUT_OF_BOUNDS_NEG_DOUBLE_INEQUALITY("dyn(x) != -9223372036854777856.0"),
    HETEROGENEOUS_UINT_NON_INTEGER_DOUBLE_INEQUALITY("dyn(u) != 1.5"),
    HETEROGENEOUS_UINT_OUT_OF_BOUNDS_POS_DOUBLE_INEQUALITY("dyn(u) != 18446744073709555712.0"),
    HETEROGENEOUS_UINT_OUT_OF_BOUNDS_NEG_DOUBLE_INEQUALITY("dyn(u) != -1.0"),
    HETEROGENEOUS_DYNAMIC_PRECISION(
        "type(dyn_var) == int && type(dyn_var2) == double && dyn_var == 9007199254740993 &&"
            + " dyn_var2 == 9007199254740992.0 ? dyn_var != dyn_var2 : true"),
    HETEROGENEOUS_DYNAMIC_TRANSITIVITY(
        "type(dyn_var) == int && type(dyn_var2) == double && dyn_var == 1 && dyn_var2 == 1.0 ?"
            + " dyn_var == dyn_var2 : true"),
    HETEROGENEOUS_DYNAMIC_ZERO("type(dyn_var) == double && dyn_var == -0.0 ? dyn_var == 0 : true"),
    HETEROGENEOUS_MAP_INT_KEY_DOUBLE_LOOKUP("{1: 'a'}[dyn(1.0)] == 'a'"),
    HETEROGENEOUS_MAP_UINT_KEY_DOUBLE_LOOKUP("{1u: 'a'}[dyn(1.0)] == 'a'"),
    HETEROGENEOUS_MAP_UINT_KEY_INT_LOOKUP_ZERO("{0u: 'a'}[dyn(0)] == 'a'"),
    HETEROGENEOUS_MAP_UINT_KEY_DOUBLE_LOOKUP_ZERO("{0u: 'a'}[dyn(0.0)] == 'a'"),
    HETEROGENEOUS_MAP_INT_KEY_UINT_LOOKUP_ZERO("{0: 'a'}[dyn(0u)] == 'a'"),
    HETEROGENEOUS_MAP_PRECISION_MISS(
        "{9007199254740993: 'exact', 9007199254740992: 'rounded'}[dyn(9007199254740992.0)] =="
            + " 'rounded'"),
    DYNAMIC_LIST_RESOLVES_QUANTIFIER_LOOPS(
        "int_list == [1] ? !(int_list.all(x, int_list.exists(y, y == x + 1))) : true"),
    DYNAMIC_LIST_RESOLVES_PIGEONHOLE(
        "int_list == [x, y, port] && int_list.all(v, v == 1) ? (x == 1 && y == 1 && port == 1)"
            + " : true"),
    DYNAMIC_LIST_RESOLVES_CORRELATED_NESTING(
        "int_list == [1, 2] && int_list_2 == [2, 3] ? int_list.exists(x, int_list_2.exists(y, x"
            + " == y)) : true"),
    DYNAMIC_LIST_ELEMENT_NEVER_ERROR(
        "size(dyn_list) > 0 ? (dyn_list[0] == 1 || dyn_list[0] != 1) : true"),
    DYNAMIC_MAP_EXISTS(
        "string_int_map == {'a': 1, 'b': 2} ? string_int_map.exists(k, string_int_map[k] == 2)"
            + " : true"),
    DYNAMIC_MAP_ALL("string_int_map == {'a': 1, 'b': 2} ? string_int_map.all(k, k != 'c') : true"),
    DYNAMIC_MAP_MAP("string_int_map == {'a': 1} ? string_int_map.map(k, k) == ['a'] : true"),
    DYNAMIC_MAP_FILTER(
        "string_int_map == {'a': 1, 'b': 2} ? string_int_map.filter(k, k == 'a') == ['a'] : true"),
    DYNAMIC_LIST_EXISTS_ONE("int_list == [1, 2, 3] ? int_list.exists_one(x, x == 2) : true"),
    DYNAMIC_MAP_EXISTS_ONE(
        "string_int_map == {'a': 1, 'b': 2} ? string_int_map.exists_one(k, k == 'a') : true"),
    DYNAMIC_LIST_COMPREHENSION_ITE_SHORT_CIRCUIT_ERROR(
        "dyn_list == [1, 2] ? !(dyn_list.all(x, x == 1 ? (1/0 == 0) : false)) : true"),
    DYNAMIC_MAP_KEYS_EQUIVALENCE(
        "string_int_map == {'a': 1} ? string_int_map.map(k, k) == ['a'] : true"),
    UINT_SUBTRACT("3u - 2u == 1u"),
    DOUBLE_SUBTRACT("3.0 - 2.0 == 1.0"),
    DYNAMIC_LIST_V2_ALL("int_list == [1, 2] ? int_list.all(i, v, v > 0 && i >= 0) : true"),
    DYNAMIC_LIST_V2_EXISTS("int_list == [1, 2] ? int_list.exists(i, v, i == 0 && v == 1) : true"),
    DYNAMIC_MAP_V2_ALL(
        "string_int_map == {'a': 1} ? string_int_map.all(k, v, k == 'a' && v == 1) : true"),
    DYNAMIC_MAP_V2_EXISTS(
        "string_int_map == {'a': 1, 'b': 2} ? string_int_map.exists(k, v, k == 'b' && v == 2) :"
            + " true"),
    LITERAL_LIST_V2_ALL("[1, 2].all(i, v, i >= 0 && v > 0)"),
    LITERAL_MAP_V2_EXISTS("{'a': 1, 'b': 2}.exists(k, v, k == 'b' && v == 2)"),
    LITERAL_LIST_TRANSFORM_LIST_V2_FILTER("[1, 2, 3].transformList(i, v, i < 2, v * 2) == [2, 4]"),
    LITERAL_MAP_TRANSFORM_MAP_V2_FILTER(
        "{'a': 1, 'b': 2}.transformMap(k, v, v > 1, v * 2) == {'b': 4}"),
    TWO_VAR_HETEROGENEOUS_MAP(
        "dyn_map == {'a': 1, 1: 'b'} && type(dyn_map['a']) == int ? dyn_map.exists(k, v, type(k)"
            + " == string && type(v) == int && k == 'a' && v == 1) : true"),
    TYPE_AXIOM_BOOL("type(true) == bool"),
    NULLABLE_INT_IS_NULL_OR_INT("type(nullable_int) == int || type(nullable_int) == null_type"),
    TYPE_AXIOM_INT("type(1) == int"),
    TYPE_AXIOM_UINT("type(1u) == uint"),
    TYPE_AXIOM_DOUBLE("type(1.0) == double"),
    TYPE_AXIOM_STRING("type('a') == string"),
    TYPE_AXIOM_BYTES("type(b'a') == bytes"),
    TYPE_AXIOM_LIST("type([1]) == list"),
    TYPE_AXIOM_MAP("type({'a': 1}) == map"),
    TYPE_CONVERSION_INT_IDENTITY("int(1) == 1"),
    TYPE_CONVERSION_UINT_IDENTITY("uint(1u) == 1u"),
    TYPE_CONVERSION_DOUBLE_IDENTITY("double(1.0) == 1.0"),
    TYPE_CONVERSION_STRING_IDENTITY("string('a') == 'a'"),
    TYPE_CONVERSION_BYTES_IDENTITY("bytes(b'a') == b'a'"),
    TYPE_CONVERSION_BOOL_IDENTITY("bool(true) == true"),
    TYPE_CONVERSION_DYN_IDENTITY("dyn(1) == 1"),
    TYPE_CONVERSION_UINT_TO_INT("int(1u) == 1"),
    TYPE_CONVERSION_INT_TO_UINT("uint(1) == 1u"),
    TYPE_CONVERSION_TIMESTAMP_FROM_INT("timestamp(1) == timestamp(1)"),
    TYPE_CONVERSION_INT_TO_UINT_ZERO("uint(0) == 0u"),

    TYPE_AXIOM_OPTIONAL("type(optional.of(1)) == optional_type"),
    TYPE_AXIOM_STRUCT("type(TestAllTypes{}) == type(TestAllTypes{})"),
    TWO_VAR_TRANSFORM_MAP_DYNAMIC(
        "dyn_map == {'a': 1, 'b': 2} && type(dyn_map['b']) == int ? dyn_map.transformMap(k, v, v >"
            + " 1, v * 2) == {'b': 4} : true"),
    NULL_EQ_NULL("null == null"),
    NULL_NEQ_DYN("request == 1 ? request != null : true"),
    TYPE_AXIOM_NULL("type(null) == null_type"),
    WRAPPER_UNSET_IS_NULL("TestAllTypes{}.single_int64_wrapper == null"),
    WRAPPER_SET_NULL_IS_NULL(
        "TestAllTypes{single_int64_wrapper: null}.single_int64_wrapper == null"),
    WRAPPER_SET_NULL_EQ_UNSET("TestAllTypes{single_int64_wrapper: null} == TestAllTypes{}"),
    WRAPPER_SET_NON_NULL_EQ("TestAllTypes{single_int64_wrapper: 123}.single_int64_wrapper == 123"),
    STRING_CONTAINS_EMPTY("role.contains('')"),
    STRING_STARTS_WITH_EMPTY("role.startsWith('')"),
    STRING_ENDS_WITH_EMPTY("role.endsWith('')"),
    STRING_CONTAINS_CONCAT_LEFT("('prefix_' + role).contains(role)"),
    STRING_CONTAINS_CONCAT_RIGHT("(role + '_suffix').contains(role)"),
    STRING_CONTAINS_CONCAT_BOTH("('prefix_' + role + '_suffix').contains(role)"),
    STRING_STARTS_WITH_CONCAT("(role + '_suffix').startsWith(role)"),
    STRING_ENDS_WITH_CONCAT("('prefix_' + role).endsWith(role)"),
    STRING_CONTAINS_IMPLIES_SIZE("role.contains('abc') ? size(role) >= 3 : true"),
    STRING_STARTS_WITH_IMPLIES_SIZE("role.startsWith('abc') ? size(role) >= 3 : true"),
    STRING_ENDS_WITH_IMPLIES_SIZE("role.endsWith('abc') ? size(role) >= 3 : true"),
    STRING_CANNOT_CONTAIN_LONGER("!role.contains(role + 'a')"),
    STRING_CANNOT_START_WITH_LONGER("!role.startsWith(role + 'a')"),
    STRING_CANNOT_END_WITH_LONGER("!role.endsWith('a' + role)"),
    STRING_PREFIX_TRANSITIVITY(
        "role.startsWith(country) && country.startsWith('US') ? role.startsWith('US') : true"),
    IN_LIST_IEEE_754_POS_NEG_ZERO("dyn_list == [-0.0] ? 0.0 in dyn_list : true"),
    IN_LIST_IEEE_754_NEG_POS_ZERO("dyn_list == [0.0] ? -0.0 in dyn_list : true"),
    IN_LIST_IEEE_754_NAN_NEQ("dyn_list == [0.0/0.0] ? !(0.0/0.0 in dyn_list) : true"),
    DYNAMIC_MAP_LOOKUP_IDENTITY(
        "1 in dyn_map && type(dyn_map[1]) == int ? dyn_map[1] == dyn_map[1] : true"),
    DYNAMIC_LIST_LOOKUP_IDENTITY(
        "size(dyn_list) > 1 && type(dyn_list[1]) == int ? dyn_list[1] == dyn_list[1] : true"),
    DYNAMIC_NESTED_LIST_EQUALITY("dyn_var == [1, 2] ? [dyn_var] == [[1, 2]] : true"),
    DYNAMIC_NESTED_MAP_EQUALITY("dyn_var == {'a': 1} ? [dyn_var] == [{'a': 1}] : true"),
    DYNAMIC_INCLUSION_ENFORCES_EXTENSIONALITY(
        "type(dyn_var) == list && type(dyn_var2) == list && dyn_var == dyn_var2 "
            + "? dyn_var in [dyn_var2] "
            + ": true"),
    DYNAMIC_NESTED_LIST_EQUALITY_NEEDS_EXTENSIONALITY(
        "int_list == [x] && int_list_2 == [y] && x == y ? int_list == int_list_2 : true"),
    LIST_INDEX_TYPE_CONSTRAINT("size(int_list) > 15 ? type(int_list[15]) == int : true"),
    LIST_INDEX_DYN_KEY_TYPE_CONSTRAINT(
        "size(int_list) > 15 ? type(int_list[dyn(15)]) == int : true"),
    MAP_INDEX_TYPE_CONSTRAINT(
        "'key' in string_int_map ? type(string_int_map['key']) == int : true"),
    FIELD_SELECTION_TYPE_CONSTRAINT("type(test_all_types.single_int64) == int"),
    LITERAL_LIST_INDEX("[1, 2][0] == 1"),
    NESTED_LIST_VARIABLES_EQUALITY(
        "nested_list == [[1]] && nested_list_2 == [[1]] ? nested_list == nested_list_2 : true"),
    DYNAMIC_NUMERIC_EQUALITY_CROSS_TYPE_INT_DOUBLE(
        "type(dyn_var) == int && type(dyn_var2) == double && dyn_var == 1 && dyn_var2 == 1.0 ?"
            + " dyn_var == dyn_var2 : true"),
    DYNAMIC_NUMERIC_EQUALITY_CROSS_TYPE_DOUBLE_INT(
        "type(dyn_var) == double && type(dyn_var2) == int && dyn_var == 1.0 && dyn_var2 == 1 ?"
            + " dyn_var == dyn_var2 : true"),
    DYNAMIC_NUMERIC_EQUALITY_CROSS_TYPE_UINT_DOUBLE(
        "type(dyn_var) == uint && type(dyn_var2) == double && dyn_var == 1u && dyn_var2 == 1.0 ?"
            + " dyn_var == dyn_var2 : true"),
    DYNAMIC_EQUALITY_NON_NUMERIC_WITH_DYN(
        "role == 'admin' && dyn_var == 'admin' ? role == dyn_var : true"),
    DYNAMIC_EQUALITY_DYN_WITH_NON_NUMERIC(
        "dyn_var == 'admin' && role == 'admin' ? dyn_var == role : true"),
    DYNAMIC_NUMERIC_EQUALITY_CROSS_TYPE_DOUBLE_UINT(
        "type(dyn_var) == double && type(dyn_var2) == uint && dyn_var == 1.0 && dyn_var2 == 1u ?"
            + " dyn_var == dyn_var2 : true"),
    DYNAMIC_NUMERIC_EQUALITY_CROSS_TYPE_DYN_INT(
        "type(dyn_var) == int && dyn_var == 5 && x == 5 ? dyn_var == x : true"),
    DYNAMIC_NUMERIC_EQUALITY_CROSS_TYPE_DYN_UINT(
        "type(dyn_var) == uint && dyn_var == 5u && u == 5u ? dyn_var == u : true"),
    DYNAMIC_NUMERIC_EQUALITY_CROSS_TYPE_DYN_DOUBLE(
        "type(dyn_var) == double && dyn_var == 5.0 && dyn_var2 == 5.0 && type(dyn_var2) == double ?"
            + " dyn_var == dyn_var2 : true"),
    INT64_BOUNDS_ALWAYS_TRUE("x <= 9223372036854775807 && x >= -9223372036854775808"),
    UINT64_BOUNDS_ALWAYS_TRUE("u <= 18446744073709551615u && u >= 0u"),
    MODULO_INT64_MIN_INT_BY_NEG_ONE_ALWAYS_ZERO(
        "x == -9223372036854775808 && y == -1 ? x % y == 0 : true"),
    DYNAMIC_VAR_TYPE_IDENTITY("type(dyn_var) == type(dyn_var)"),
    DYNAMIC_MAP_KEY_COMPREHENSION_TYPE_IDENTITY(
        "size(dyn_map) > 0 && size(dyn_map) <= 5 ? dyn_map.all(k, type(k) == type(k)) : true"),
    DYNAMIC_MAP_VALUE_NOT_ERROR(
        "size(dyn_map) == 1 && 1 in dyn_map ? dyn_map.all(k, v, v == 1 || v != 1) : true"),
    MAP_KEY_TYPE_CONSTRAINT(
        "size(string_int_map) > 0 && size(string_int_map) <= 5 ?"
            + " string_int_map.all(k, type(k) == string) : true"),
    MAP_VALUE_TYPE_CONSTRAINT(
        "size(string_int_map) > 0 && size(string_int_map) <= 5 ?"
            + " string_int_map.all(k, v, v >= -9223372036854775808 &&"
            + " v <= 9223372036854775807) : true"),
    ENUM_CONSTANT_EQUALITY("TestAllTypes.NestedEnum.BAR == 1"),
    ENUM_CONSTANT_INEQUALITY("TestAllTypes.NestedEnum.FOO != TestAllTypes.NestedEnum.BAR"),
    LEADING_DOT_GLOBAL_DISAMBIGUATION_IN_COMPREHENSION("x == 0 ? [1, 2].all(x, x > .x) : true"),
    MAP_MESSAGE_FIELD_TYPE("!has(string_msg_map.a) || type(string_msg_map.a.single_int64) == int"),
    MAP_MESSAGE_FIELD_BOUNDS(
        "!('a' in string_msg_map) || string_msg_map.a.single_int64 >= 0"
            + " || string_msg_map.a.single_int64 < 0"),
    MAP_INDEX_MESSAGE_FIELD_PRESERVED(
        "!(string_var in string_msg_map) || string_msg_map[string_var].single_int64 + 0 =="
            + " string_msg_map[string_var].single_int64"),
    TRUNCATED_LIST_INDEX_MESSAGE_FIELD(
        "size(msg_list) <= 5 || msg_list[5].single_string.size() >= 0"),
    VALID_MAP_LITERAL_BEFORE_MAP_FIELD_READ(
        "TestAllTypes{map_string_string: {'a': 'b'}}.map_string_string['a'] == 'b'"
            + " && (!has(string_msg_map.a) || type(string_msg_map.a.single_int64) == int)"),
    VALID_MAP_LITERAL_AFTER_MAP_FIELD_READ(
        "(!has(string_msg_map.a) || type(string_msg_map.a.single_int64) == int)"
            + " && TestAllTypes{map_string_string: {'a': 'b'}}.map_string_string['a'] == 'b'"),
    UNVERIFIED_LITERAL_DISJUNCTION_AFTER(
        "(!has(string_msg_map.a) || type(string_msg_map.a.single_int64) == int)"
            + " || test_all_types == TestAllTypes{map_string_string: {'a': dyn(1)}}"),
    UNVERIFIED_LITERAL_DISJUNCTION_BEFORE(
        "test_all_types == TestAllTypes{map_string_string: {'a': dyn(1)}}"
            + " || (!has(string_msg_map.a) || type(string_msg_map.a.single_int64) == int)"),
    UNVERIFIED_LITERAL_BEFORE_TRUNCATED_LIST(
        "test_all_types == TestAllTypes{map_string_string: {'a': dyn(1)}}"
            + " || size(msg_list) <= 5 || msg_list[5].single_string.size() >= 0"),
    CONDITIONAL_UNVERIFIED_BRANCH_ISOLATED(
        "!(!b && type(dyn_var) == TestAllTypes && has(dyn_var.single_int64))"
            + " || type((b ? TestAllTypes{map_string_string: {'a': dyn(1)}} :"
            + " dyn_var).single_int64) == int"),
    EMPTY_MAP_MACRO_RANGE_ISOLATED(
        "!(b && type(dyn_var) == TestAllTypes && has(dyn_var.single_int64))"
            + " || type(((b ? [] : [0]).map(x, TestAllTypes{map_string_string: {'a': dyn(1)}})"
            + " + [dyn_var])[0].single_int64) == int"),
    PRUNED_NULL_MAP_ENTRY_NOT_UNVERIFIED(
        "type(TestAllTypes{map_string_string: {'a': dyn(null)}, single_nested_message:"
            + " test_all_types.single_nested_message}.single_nested_message.bb) == int"),
    ABSENT_OPTIONAL_MAP_ENTRY_NOT_UNVERIFIED(
        "type(dyn([TestAllTypes{?map_string_string: optional.none()},"
            + " test_all_types][1]).single_int64) == int"),
    EMPTY_DYNAMIC_MAP_ENTRY_NOT_UNVERIFIED(
        "dyn_map != {} || type([TestAllTypes{map_string_string: dyn_map},"
            + " test_all_types][1].single_int64) == int"),
    TYPE_EQUALS_FIELD_MASK("type(google.protobuf.FieldMask{}) == google.protobuf.FieldMask"),
    EMPTY_LIST_VALUE_EXACT(
        "size(empty_list) == 0 ? TestAllTypes{single_value: empty_list}.single_value == [] : true"),
    EMPTY_MAP_VALUE_EXACT(
        "size(empty_map) == 0 ? TestAllTypes{single_value: empty_map}.single_value == {} : true"),
    NESTED_JSON_LIST_BOUNDED("TestAllTypes{single_value: [[1]]}.single_value == [[1]]"),
    DYNAMIC_LIST_ELEMENT_CANNOT_BE_UNMODELED_WKT(
        "size(dyn_list) == 1 ? dyn_list.all(x, type(x) != google.protobuf.Value) : true"),
    OPTIONAL_SELECT_INT32_CONSTRAINED(
        "has(test_all_types.single_int32) ? dyn(test_all_types.?single_int32.value()) != 'oops' :"
            + " true"),
    ;

    final String expr;

    IsAlwaysTrueTestCase(String expr) {
      this.expr = expr;
    }
  }

  @Test
  public void isAlwaysTrue_success(@TestParameter IsAlwaysTrueTestCase testCase) throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(testCase.expr).getAst();
    CelVerificationResult result = VERIFIER.isAlwaysTrue(ast);

    assertWithMessage(result.message())
        .that(result.status())
        .isEqualTo(VerificationStatus.VERIFIED);
  }

  @Test
  public void isAlwaysTrue_withUnknownIdentifier_evaluatesToUnknown(
      @TestParameter({
            "x == x",
            "[x] == [x]",
            "{1: x} == {1: x}",
            "size(int_list) == 1 ? int_list.all(i, x == x) : true",
          })
          String expression)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expression).getAst();

    CelVerifier verifierWithUnknown =
        CelVerifierFactory.newVerifier(CEL).addUnknownIdentifier("x").build();

    // 'x == x' is not a tautology if it can be unknown
    // i.e: CelUnknown == CelUnknown is unknown.
    CelVerificationResult result = verifierWithUnknown.isAlwaysTrue(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.VIOLATED);
    assertThat(result.message()).contains("x = Unknown");
    assertThat(result.witness().get().variables().get("x").value()).isEmpty();
  }

  private enum ApproximateBesideUnknownTestCase {
    // The truncated `all` may really be false, which absorbs the unknown, so this is always true.
    APPROXIMATE_OPERAND(
        "!(int_list.all(x, x > 0) && unknown_var) || int_list.all(x, x > 0)",
        "lists and maps longer than the unroll limit (5)"),
    // int('5') == 5 may really be true, which absorbs the unknown in `exists`.
    APPROXIMATE_MATCH(
        "int_list == [1, 0] ? int_list.exists(x, x == 1 ? int('5') == 5 : unknown_var == 1) : true",
        "calls to `int`");

    private final String expr;
    private final String expectedSources;

    ApproximateBesideUnknownTestCase(String expr, String expectedSources) {
      this.expr = expr;
      this.expectedSources = expectedSources;
    }
  }

  @Test
  public void isAlwaysTrue_approximateBesideUnknown_inconclusive(
      @TestParameter ApproximateBesideUnknownTestCase testCase) throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(testCase.expr).getAst();
    CelVerifier verifier =
        CelVerifierFactory.newVerifier(CEL).addUnknownIdentifier("unknown_var").build();

    CelVerificationResult result = verifier.isAlwaysTrue(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
    assertThat(result.message())
        .contains("doesn't model exactly: " + testCase.expectedSources + ".");
  }

  @Test
  public void isAlwaysTrue_dynamicComprehensionNonBoolYieldsError() throws Exception {
    // Testing the path where a comprehension step successfully evaluates but yields a
    // non-boolean result. To bypass standard field access CEL errors, we constrain dyn_list to a
    // map containing an integer value.
    // 'x.not_a_bool' successfully evaluates to 123 (int). Since 'all' strictly expects a bool,
    // this yields a CEL Error. The entire ternary evaluates to Error, so isAlwaysTrue is false.
    String expr =
        "dyn_list == [{'not_a_bool': 123}] ? !(dyn_list.all(x, x.not_a_bool) == true ||"
            + " dyn_list.all(x, x.not_a_bool) == false) : true";
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();
    CelVerificationResult result =
        checkedVerifier(CEL).setComprehensionUnrollLimit(1).build().isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VIOLATED);
    assertThat(result.message())
        .matches(
            "Condition is not always true\\. Counterexample input:\n"
                + "  dyn_list = \\[\\{\"not_a_bool\": 123(u|\\.0)?\\}\\]");
  }

  @Test
  public void isAlwaysTrue_comprehensionExceedsMaxIterations_returnsUnknown() throws Exception {
    String expr = "int_list == [1, 2, 3] ? int_list.all(x, x > 0) : true";
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    CelVerifier verifier =
        CelVerifierFactory.newVerifier(CEL).setComprehensionUnrollLimit(2).build();
    CelVerificationResult verifiedValue = verifier.isAlwaysTrue(ast);

    // Truncated loops return Unknown, which negates to Unknown.
    // Since it's not strictly TRUE, isAlwaysTrue returns false.
    assertThat(verifiedValue.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
  }

  @Test
  public void isAlwaysTrue_comprehensionZeroUnrollLimit_emptyList() throws Exception {
    // Tests that mkOrFlattened and mkAndFlattened gracefully handle empty iteration loops.
    // A limit of 0 means the loop body is never built.
    // For an empty list, length is 0, so isTruncated (0 > 0) is false.
    // Thus an empty list correctly evaluates to true for 'all' even with a 0 unroll limit.
    String expr = "int_list == [] ? int_list.all(x, x > 0) : true";
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    CelVerifier verifier = checkedVerifier(CEL).setComprehensionUnrollLimit(0).build();
    CelVerificationResult verifiedValue = verifier.isAlwaysTrue(ast);

    assertThat(verifiedValue.status()).isEqualTo(VerificationStatus.VERIFIED);
  }

  @Test
  public void isAlwaysTrue_unpopulatedTypes_throwsIllegalArgumentException() throws Exception {
    CelAbstractSyntaxTree parsedAst = CEL.parse("1 == 1").getAst();

    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> VERIFIER.isAlwaysTrue(parsedAst));
    assertThat(e).hasMessageThat().contains("AST must be type-checked");
  }

  @Test
  public void isAlwaysTrue_strictCustomFunction_errorPropagates() throws Exception {
    Cel celWithCustomFunc =
        CelFactory.plannerCelBuilder()
            .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
            .setContainer(CelContainer.ofName("cel.expr.conformance.proto3"))
            .addFunctionDeclarations(
                CelFunctionDecl.newFunctionDeclaration(
                    "custom_func",
                    CelOverloadDecl.newGlobalOverload(
                        "custom_func_overload", SimpleType.INT, SimpleType.INT)))
            .build();
    CelAbstractSyntaxTree ast =
        celWithCustomFunc.compile("custom_func(1 / 0) == 5 || !(custom_func(1 / 0) == 5)").getAst();

    CelVerificationResult result = UNCHECKED_VERIFIER.isAlwaysTrue(ast);

    // Should fail verification because the error propagates through custom_func,
    // so the whole expression evaluates to an error, not true.
    assertThat(result.status()).isEqualTo(VerificationStatus.VIOLATED);
    assertThat(result.message())
        .isEqualTo(
            "Condition is not always true. (The expression fails unconditionally, regardless of"
                + " input state)");
  }

  @Test
  public void verifyEquivalence_unknownPrecedenceOverError() throws Exception {
    Cel celWithCustomFunc =
        CelFactory.plannerCelBuilder()
            .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
            .addVar("unknown_var", SimpleType.DYN)
            .addFunctionDeclarations(
                CelFunctionDecl.newFunctionDeclaration(
                    "custom_func",
                    CelOverloadDecl.newGlobalOverload(
                        "custom_func_overload", SimpleType.INT, SimpleType.INT, SimpleType.DYN)))
            .build();
    CelAbstractSyntaxTree astA =
        celWithCustomFunc.compile("custom_func(1 / 0, unknown_var)").getAst();
    CelAbstractSyntaxTree astB = celWithCustomFunc.compile("1 / 0").getAst();

    CelVerifier verifier =
        CelVerifierFactory.newVerifier(celWithCustomFunc)
            .addUnknownIdentifier("unknown_var")
            .build();

    CelVerificationResult result = verifier.verifyEquivalence(astA, astB);

    // Because Unknown has higher precedence than Error, custom_func evaluates to Unknown
    // when unknown_var is Unknown, whereas `1 / 0` evaluates to Error. Thus they are not
    // equivalent.
    assertThat(result.status()).isEqualTo(VerificationStatus.VIOLATED);
  }

  private enum UnknownIdentifierEquivalenceTestCase {
    // CEL identifies an unknown by its attributes, so both sides may yield the same unknown.
    LOGICAL_AND_IDENTITY("a && true", "a"),
    ADDITION_COMMUTATIVITY("x + 1", "1 + x"),
    // An error is not final beyond the unroll limit: a later unknown step overrides it.
    TRUNCATED_ERROR_THEN_UNKNOWN(
        "int_list.transformList(i, v, i < 5 ? 1 / 0 : unknown_var)",
        "int_list.transformList(i, v, 1 / 0)"),
    ;

    private final String exprA;
    private final String exprB;

    private UnknownIdentifierEquivalenceTestCase(String exprA, String exprB) {
      this.exprA = exprA;
      this.exprB = exprB;
    }
  }

  @Test
  public void verifyEquivalence_withUnknownIdentifiers_inconclusive(
      @TestParameter UnknownIdentifierEquivalenceTestCase testCase) throws Exception {
    CelAbstractSyntaxTree astA = CEL.compile(testCase.exprA).getAst();
    CelAbstractSyntaxTree astB = CEL.compile(testCase.exprB).getAst();
    CelVerifier verifier =
        CelVerifierFactory.newVerifier(CEL)
            .addUnknownIdentifier("a")
            .addUnknownIdentifier("x")
            .addUnknownIdentifier("unknown_var")
            .build();

    CelVerificationResult result = verifier.verifyEquivalence(astA, astB);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
  }

  @Test
  public void verifyEquivalence_orValueOfNonOptionalWithUnknownAlternative_verified()
      throws Exception {
    CelVerifier verifier =
        CelVerifierFactory.newVerifier(CEL).addUnknownIdentifier("unknown_var").build();
    CelAbstractSyntaxTree astA = CEL.compile("dyn(1).orValue(unknown_var)").getAst();
    CelAbstractSyntaxTree astB = CEL.compile("1 / 0").getAst();

    CelVerificationResult result = verifier.verifyEquivalence(astA, astB);

    assertThat(result.status()).isEqualTo(VerificationStatus.VERIFIED);
  }

  @Test
  public void verifyEquivalence_freeVariableIndicesDeduplicated() throws Exception {
    CelAbstractSyntaxTree astA =
        CEL.compile("x == y && y == port ? dyn_list.all(e, x == x) : false").getAst();
    CelAbstractSyntaxTree astB =
        CEL.compile("x == y && y == port ? dyn_list.all(e, y == port) : false").getAst();

    CelVerificationResult result = UNCHECKED_VERIFIER.verifyEquivalence(astA, astB);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
  }

  @Test
  public void isSatisfiable_approximateIterRangeInMap_inconclusive() throws Exception {
    Cel celWithCustomFunc =
        CelFactory.plannerCelBuilder()
            .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
            .setContainer(CelContainer.ofName("cel.expr.conformance.proto3"))
            .addFunctionDeclarations(
                CelFunctionDecl.newFunctionDeclaration(
                    "approx_list",
                    CelOverloadDecl.newGlobalOverload(
                        "approx_list_overload", ListType.create(SimpleType.INT), SimpleType.INT)))
            .build();
    CelAbstractSyntaxTree ast =
        celWithCustomFunc.compile("approx_list(1).map(x, x * 2) == []").getAst();

    CelVerificationResult result = UNCHECKED_VERIFIER.isSatisfiable(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
  }

  @Test
  public void isSatisfiable_mapWithUnusedApproximateIteration_verified() throws Exception {
    Cel celWithCustomFunc =
        CelFactory.plannerCelBuilder()
            .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
            .addVar("y", ListType.create(SimpleType.INT))
            .addFunctionDeclarations(
                CelFunctionDecl.newFunctionDeclaration(
                    "approx_func",
                    CelOverloadDecl.newGlobalOverload(
                        "approx_func_overload", SimpleType.INT, SimpleType.INT)))
            .build();
    CelAbstractSyntaxTree ast =
        celWithCustomFunc.compile("y == [] && y.map(x, approx_func(1)) == y").getAst();

    CelVerificationResult result = UNCHECKED_VERIFIER.isSatisfiable(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.VERIFIED);
  }

  private enum UnconditionalErrorTestCase {
    HAS_UNDECLARED_FIELD_OF_DYN_MESSAGE(
        "has(dyn(TestAllTypes.NestedMessage{}).single_int64)"
            + " || !has(dyn(TestAllTypes.NestedMessage{}).single_int64)"),
    HAS_FIELD_OF_DYN_SCALAR("has(dyn(42).f) || !has(dyn(42).f)"),
    DYN_MESSAGE_UNDECLARED_FIELD(
        "dyn(TestAllTypes.NestedMessage{}).single_int64 == 0"
            + " || dyn(TestAllTypes.NestedMessage{}).single_int64 != 0"),
    MAP_MISSING_KEY("{'a': 1}['b'] == 0 || !({'a': 1}['b'] == 0)"),
    OPTIONAL_SELECT_UNDECLARED_FIELD_OF_DYN_MESSAGE(
        "dyn(TestAllTypes{}).?unknown_field.hasValue()"
            + " || !dyn(TestAllTypes{}).?unknown_field.hasValue()"),
    OPTIONAL_CHAINING_SELECT_UNDECLARED_FIELD(
        "optional.of(dyn(TestAllTypes{})).unknown_field.hasValue()"
            + " || !optional.of(dyn(TestAllTypes{})).unknown_field.hasValue()"),
    // No overload indexes a list with a string, even an empty optional list.
    // A present optional's value must be a map or message to select from.
    OPTIONAL_CHAINING_SELECT_FROM_NULL(
        "{'null_key': dyn(null)}.?null_key.invalid.hasValue()"
            + " || !{'null_key': dyn(null)}.?null_key.invalid.hasValue()"),
    COLLECTION_ERROR("{'a': 1 / 0} == {'a': 1 / 0}"),
    LIST_ERROR("[1 / 0] == [1 / 0]"),
    LIST_VALUE_FIELD_NULL(
        "TestAllTypes{list_value: dyn(null)} == TestAllTypes{list_value: dyn(null)}"),
    STRUCT_FIELD_NULL(
        "TestAllTypes{single_struct: dyn(null)} == TestAllTypes{single_struct: dyn(null)}"),
    MAP_DUPLICATE_KEY_AFTER_INVALID_ENTRY(
        "TestAllTypes{map_int64_int64: {1: 1, 1u: dyn(1.5)}} == TestAllTypes{}"),
    ANY_LIST_NON_JSON_MESSAGE("TestAllTypes{single_any: [TestAllTypes{}]} == TestAllTypes{}"),
    STRICT_LITERAL_ERROR("{'a': 1/0}.exists(k, k == 'a') == {'a': 1/0}.exists(k, k == 'a')"),
    STRICT_LITERAL_ERROR_KEY("{1/0: 'a'}.exists(k, k == 1) == {1/0: 'a'}.exists(k, k == 1)"),
    // TODO: Handle nanos as well (proto)
    TIMESTAMP_INT_CONVERSION_OUT_OF_BOUNDS(
        "timestamp(999999999999999) == timestamp(999999999999999)"),
    TIMESTAMP_INT_CONVERSION_UNDERFLOW(
        "timestamp(-999999999999999) == timestamp(-999999999999999)"),
    TIMESTAMP_DUPLICATE_ENTRY_ERROR(
        "google.protobuf.Timestamp{seconds: 1 / 0, seconds: 1} == timestamp(1)");

    final String expr;

    UnconditionalErrorTestCase(String expr) {
      this.expr = expr;
    }
  }

  @Test
  public void isAlwaysTrue_unconditionalError_failsVerification(
      @TestParameter UnconditionalErrorTestCase testCase) throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(testCase.expr).getAst();

    CelVerificationResult result = VERIFIER.isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VIOLATED);
    assertThat(result.message())
        .isEqualTo(
            "Condition is not always true. (The expression fails unconditionally, regardless of"
                + " input state)");
  }

  @Test
  public void verifyEquivalence_unconditionalError_failsVerification(
      @TestParameter UnconditionalErrorTestCase testCase) throws Exception {
    CelAbstractSyntaxTree astA = CEL.compile(testCase.expr).getAst();
    CelAbstractSyntaxTree astB = CEL.compile("true").getAst();

    CelVerificationResult result = VERIFIER.verifyEquivalence(astA, astB);

    assertExact(result, VerificationStatus.VIOLATED);
    assertThat(result.message())
        .isEqualTo(
            "Equivalence violation detected. (The expression fails unconditionally, regardless of"
                + " input state)");
  }

  @Test
  public void verifyEquivalence_dynamicMapEquality_enforcesExtensionalityOnPresentKeys()
      throws Exception {
    CelAbstractSyntaxTree astA = CEL.compile("string_int_map == {'a': 1}").getAst();
    CelAbstractSyntaxTree astB = CEL.compile("true").getAst();

    CelVerificationResult result = VERIFIER.verifyEquivalence(astA, astB);

    assertExact(result, VerificationStatus.VIOLATED);
    assertThat(result.message()).contains("string_int_map =");
    assertThat(result.message()).doesNotContain("string_int_map = {'a': 1}");
  }

  @Test
  @TestParameters({
    "{exprA: \"string_int_map == {'a': 1, 'b': 2} ? string_int_map : {'b': 2, 'a': 1}\","
        + " exprB: \"{'a': 1, 'b': 2}\"}",
    "{exprA: 'size(string_int_map) == 0 ? string_int_map : {}', exprB: '{}'}",
    "{exprA: 'dyn_var', exprB: 'dyn_var == {} ? {} : dyn_var'}",
    "{exprA: 'test_all_types.single_value',"
        + " exprB: 'type(test_all_types.single_value) == map && size(test_all_types.single_value)"
        + " == 0 ? {} : test_all_types.single_value'}",
  })
  public void verifyEquivalence_boundedMapValuesCanonicalized_isVerified(String exprA, String exprB)
      throws Exception {
    CelAbstractSyntaxTree astA = CEL.compile(exprA).getAst();
    CelAbstractSyntaxTree astB = CEL.compile(exprB).getAst();

    CelVerificationResult result = VERIFIER.verifyEquivalence(astA, astB);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void isAlwaysTrue_truncatedDistinctMapsEquality_isInconclusive(
      @TestParameter({
            "size(m1) > 1 && size(m2) > 1 ? m1 == m2 : true",
            "size(m1) > 1 ? l1 == l2 : true",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = MAP_PAIR_CEL.compile(expr).getAst();

    assertInconclusive(
        checkedVerifier(MAP_PAIR_CEL).setComprehensionUnrollLimit(1).build().isAlwaysTrue(ast),
        /* candidate= */ "a counterexample",
        /* expectedSources= */ "lists and maps longer than the unroll limit (1)");
  }

  @Test
  public void isAlwaysTrue_truncatedMapDoesNotTaintScalarEquality_returnsViolated(
      @TestParameter({
            "size(string_int_map) > 5 ? string_var == 'a' : true",
            "size(string_int_map) > 5 ? dyn_var == 'a' : true",
            "size(string_int_map) > 5 ? 'a' == dyn_var : true",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    assertThat(UNCHECKED_VERIFIER.isAlwaysTrue(ast).status())
        .isEqualTo(VerificationStatus.VIOLATED);
  }

  @Test
  @TestParameters({
    "{exprA: 'size(string_int_map) > 5 ? dyn_var : dyn(\"a\")', exprB: 'size(string_int_map) > 5 ?"
        + " \"b\" : \"a\"'}",
    "{exprA: 'size(string_int_map) > 5 ? \"b\" : \"a\"', exprB: 'size(string_int_map) > 5 ?"
        + " dyn_var : dyn(\"a\")'}",
  })
  public void verifyEquivalence_truncatedMapDoesNotTaintScalarComparison_returnsViolated(
      String exprA, String exprB) throws Exception {
    CelAbstractSyntaxTree astA = CEL.compile(exprA).getAst();
    CelAbstractSyntaxTree astB = CEL.compile(exprB).getAst();

    assertThat(UNCHECKED_VERIFIER.verifyEquivalence(astA, astB).status())
        .isEqualTo(VerificationStatus.VIOLATED);
  }

  @Test
  public void isAlwaysTrue_mapEqualToLiteralPastUnrollLimit_excludesExtraKeys() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile("dyn_var == {'a': 1, 'b': 2} ? !('c' in dyn_var) : true").getAst();

    assertExact(
        checkedVerifier(CEL).setComprehensionUnrollLimit(1).build().isAlwaysTrue(ast),
        VerificationStatus.VERIFIED);
  }

  @Test
  public void isSatisfiable_optionalMapEntryComparedWithDynMap_isVerified(
      @TestParameter({
            "{?'a': optional.of([1.0])} == dyn({'a': [1]})",
            "{?'a': optional.of({'x': 1.0})} == dyn({'a': {'x': 1}})",
          })
          String expr)
      throws Exception {
    assertRuntimeConfirmed(CEL.compile(expr).getAst());
  }

  @Test
  public void isSatisfiable_optionalMapEntryNoneMatchesEmptyDynMap_isVerified() throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile("{?'a': optional.none()} == dyn({})").getAst();

    assertExact(VERIFIER.isSatisfiable(ast), VerificationStatus.VERIFIED);
  }

  @Test
  public void isSatisfiable_optionalMapEntryDynListMismatch_isInconclusive() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile("{?'a': optional.of([1.0])} == dyn({'a': [2]})").getAst();

    assertInconclusive(
        VERIFIER.isSatisfiable(ast),
        /* candidate= */ "a satisfying input",
        /* expectedSources= */ "comparisons of lists, maps or optionals typed dyn");
  }

  @Test
  public void isSatisfiable_conditionalMapInStructField_validatesAllKeys() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile(
                "b && has(TestAllTypes{map_string_int32: b ? {'a': 1, 'b': 2147483648} : {}}."
                    + "map_string_int32)")
            .getAst();

    assertExact(VERIFIER.isSatisfiable(ast), VerificationStatus.VIOLATED);
  }

  @Test
  public void isSatisfiable_nonNormalizingRepeatedInt32PastUnrollLimit_preservesElements()
      throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile(
                "int_list == [1, 2] && TestAllTypes{repeated_int32: int_list}.repeated_int32 =="
                    + " [1, 3]")
            .getAst();

    assertExact(
        checkedVerifier(CEL).setComprehensionUnrollLimit(1).build().isSatisfiable(ast),
        VerificationStatus.VIOLATED);
  }

  @Test
  public void isAlwaysTrue_equalMapsIterationOrder_isInconclusive(
      @TestParameter({
            "size(m1) <= 5 && m1 == m2 ? m1.map(k, k) == m2.map(k, k) : true",
            "size(m1) <= 5 && m1 == m2 ? m1.transformList(k, v, k) == m2.transformList(k, v, k) :"
                + " true",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = MAP_PAIR_CEL.compile(expr).getAst();

    assertInconclusive(
        MAP_PAIR_VERIFIER.isAlwaysTrue(ast),
        /* candidate= */ "a counterexample",
        /* expectedSources= */ "map iteration order");
  }

  @Test
  public void isAlwaysTrue_transformMapOverEqualMaps_isVerified() throws Exception {
    CelAbstractSyntaxTree ast =
        MAP_PAIR_CEL
            .compile(
                "size(m1) == 2 && m1 == {'a': 1, 'b': 2} ?"
                    + " m1.transformMap(k, v, v + 1) == {'a': 2, 'b': 3} : true")
            .getAst();

    assertExact(MAP_PAIR_VERIFIER.isAlwaysTrue(ast), VerificationStatus.VERIFIED);
  }

  @Test
  public void isAlwaysTrue_transformListLiteralOrderMismatch_returnsViolated() throws Exception {
    CelAbstractSyntaxTree ast =
        MAP_PAIR_CEL
            .compile(
                "size(m1) == 2 && m1 == {'a': 1, 'b': 2} ?"
                    + " m1.transformList(k, v, k) == ['a', 'b'] : true")
            .getAst();

    assertExact(MAP_PAIR_VERIFIER.isAlwaysTrue(ast), VerificationStatus.VIOLATED);
  }

  @Test
  public void verifyEquivalence_truncatedDistinctMapsReturned_isInconclusive() throws Exception {
    CelAbstractSyntaxTree astA =
        MAP_PAIR_CEL.compile("size(m1) > 5 && m1 == m2 ? m1 : {}").getAst();
    CelAbstractSyntaxTree astB =
        MAP_PAIR_CEL.compile("size(m1) > 5 && m1 == m2 ? m2 : {}").getAst();

    assertInconclusive(
        MAP_PAIR_VERIFIER.verifyEquivalence(astA, astB),
        /* candidate= */ "a divergence",
        /* expectedSources= */ "lists and maps longer than the unroll limit (5)");
  }

  private enum MalformedAstTestCase {
    LOGICAL_AND(
        Operator.LOGICAL_AND,
        ImmutableList.of(
            CelExpr.newBuilder().setId(2).setConstant(CelConstant.ofValue(true)).build()),
        "expects at least 2 arguments, got 1"),
    NEGATE(Operator.NEGATE, ImmutableList.of(), "expects 1 argument, got 0"),
    CONDITIONAL(
        Operator.CONDITIONAL,
        ImmutableList.of(
            CelExpr.newBuilder().setId(2).setConstant(CelConstant.ofValue(true)).build(),
            CelExpr.newBuilder().setId(3).setConstant(CelConstant.ofValue(1L)).build()),
        "expects 3 arguments, got 2"),
    LESS(
        Operator.LESS,
        ImmutableList.of(
            CelExpr.newBuilder().setId(2).setConstant(CelConstant.ofValue(1L)).build()),
        "expects 2 arguments, got 1"),
    OPTIONAL_SELECT(
        Operator.OPTIONAL_SELECT,
        ImmutableList.of(
            CelExpr.newBuilder().setId(2).setConstant(CelConstant.ofValue(1L)).build()),
        "expects an operand and a field name");

    final Operator operator;
    final ImmutableList<CelExpr> args;
    final String expectedError;

    MalformedAstTestCase(Operator operator, ImmutableList<CelExpr> args, String expectedError) {
      this.operator = operator;
      this.args = args;
      this.expectedError = expectedError;
    }
  }

  @Test
  public void isAlwaysTrue_malformedAst_throwsIllegalArgumentException(
      @TestParameter MalformedAstTestCase testCase) throws Exception {
    CelAbstractSyntaxTree validAst = CEL.compile("1 < 2").getAst();

    CelCall.Builder callBuilder = CelCall.newBuilder().setFunction(testCase.operator.getFunction());
    for (CelExpr arg : testCase.args) {
      callBuilder.addArgs(arg);
    }

    CelExpr malformedExpr = CelExpr.newBuilder().setId(1).setCall(callBuilder.build()).build();

    CelAbstractSyntaxTree malformedAst =
        CelAbstractSyntaxTree.newCheckedAst(
            malformedExpr, validAst.getSource(), validAst.getReferenceMap(), validAst.getTypeMap());

    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> VERIFIER.isAlwaysTrue(malformedAst));
    assertThat(e).hasMessageThat().contains(testCase.expectedError);
  }

  @Test
  public void verifyEquivalence_infinityConstants_notEquivalent() throws Exception {
    CelOptimizer optimizer =
        CelOptimizerFactory.standardCelOptimizerBuilder(CEL)
            .addAstOptimizers(ConstantFoldingOptimizer.getInstance())
            .build();
    CelAbstractSyntaxTree astA =
        optimizer.optimize(CEL.compile("d == double('Infinity')").getAst());
    CelAbstractSyntaxTree astB =
        optimizer.optimize(CEL.compile("d == double('-Infinity')").getAst());

    CelVerificationResult result = VERIFIER.verifyEquivalence(astA, astB);

    assertExact(result, VerificationStatus.VIOLATED);
  }

  private enum IsAlwaysTrueViolationTestCase {
    MAP_LITERALS_IN_OTHER_KEY_ORDER(
        "{'a': 1, 'b': 2} != {'b': 2, 'a': 1}", "Condition is not always true\\."),
    JSON_MAP_IN_OTHER_KEY_ORDER(
        "TestAllTypes{single_struct: {'a': 1, 'b': 2}}.single_struct != {'b': 2.0, 'a': 1.0}",
        "Condition is not always true\\."),
    STRUCT_LITERAL_FIELD_OF_OTHER_KIND(
        "dyn_var != 1.5 || TestAllTypes{single_int64: dyn_var}.single_int64 == 5",
        "dyn_var = 1\\.5"),
    STRUCT_LITERAL_NULL_FIELD(
        "dyn_var != null || TestAllTypes{single_int64: dyn_var}.single_int64 == 0",
        "dyn_var = null"),
    STRUCT_LITERAL_OPTIONAL_FIELD_OF_OTHER_KIND(
        "dyn_var != 1.5 || TestAllTypes{?single_int64: optional.of(dyn_var)}.single_int64 == 5",
        "dyn_var = 1\\.5"),
    STRUCT_LITERAL_WRAPPER_FIELD_OF_OTHER_KIND(
        "dyn_var != 'a' || TestAllTypes{single_int64_wrapper: dyn_var}.single_int64_wrapper == 5",
        "dyn_var = \"a\""),
    STRUCT_LITERAL_ENUM_FIELD_OF_OTHER_KIND(
        "dyn_var != 1.5 || has(TestAllTypes{standalone_enum: dyn_var}.standalone_enum)",
        "dyn_var = 1\\.5"),
    STRUCT_LITERAL_REPEATED_FIELD_OF_OTHER_KIND(
        "dyn_var != 1 || has(TestAllTypes{repeated_int64: dyn_var}.repeated_int64)", "dyn_var = 1"),
    STRUCT_LITERAL_MESSAGE_WRONG_TYPE(
        "dyn_var != TestAllTypes{} || has(TestAllTypes{single_nested_message:"
            + " dyn_var}.single_nested_message)",
        "dyn_var = .*TestAllTypes\\{\\}"),
    STRUCT_LITERAL_MESSAGE_OF_OTHER_KIND(
        "dyn_var != 1 || has(TestAllTypes{single_nested_message: dyn_var}.single_nested_message)",
        "dyn_var = 1"),
    STRUCT_LITERAL_TIMESTAMP_OF_OTHER_KIND(
        "dyn_var != 1 || has(TestAllTypes{single_timestamp: dyn_var}.single_timestamp)",
        "dyn_var = 1"),
    STRUCT_LITERAL_DURATION_OF_OTHER_KIND(
        "dyn_var != 1 || has(TestAllTypes{single_duration: dyn_var}.single_duration)",
        "dyn_var = 1"),
    STRUCT_LITERAL_ANY_TYPE_REJECTED(
        "has(TestAllTypes{single_any: dyn(int)}.single_any)", "Condition is not always true\\."),
    STRUCT_LITERAL_ANY_OPTIONAL_REJECTED(
        "has(TestAllTypes{single_any: dyn(optional.of(1))}.single_any)",
        "Condition is not always true\\."),
    ANY_LITERAL_INVALID_TYPE_URL(
        "string_var != 'invalid' || google.protobuf.Any{type_url: string_var} == 0",
        "string_var = \"invalid\""),
    STRUCT_LITERAL_ENUM_FIELD_OUT_OF_RANGE(
        "x != 2147483648 || has(TestAllTypes{standalone_enum: x}.standalone_enum)",
        "x = 2147483648"),
    STRUCT_LITERAL_ENUM_FIELD_UNDERFLOW(
        "x != -2147483649 || has(TestAllTypes{standalone_enum: x}.standalone_enum)",
        "x = -2147483649"),
    STRUCT_LITERAL_ONEOF_DEFAULT_SCALAR_NOT_UNSET(
        "!has(TestAllTypes{oneof_bool: false}.oneof_bool)", "Condition is not always true\\."),
    STRUCT_LITERAL_ONEOF_DUPLICATE_KEY_KEEPS_FIRST_POSITION(
        "has(TestAllTypes{oneof_bool: true, oneof_msg: TestAllTypes.NestedMessage{}, oneof_bool:"
            + " false}.oneof_bool)",
        "Condition is not always true\\."),
    STRUCT_LITERAL_INVALID_FIELD_OVERRIDES_APPROXIMATION(
        "dyn_var != 1.5 || TestAllTypes{single_int32: int('1'), single_int64: dyn_var} =="
            + " TestAllTypes{}",
        "dyn_var = 1\\.5"),
    STRUCT_LITERAL_DUPLICATE_INVALID_OVERRIDES_APPROXIMATE_FIELD(
        "dyn_var != 1.5 || TestAllTypes{single_int64: int('1'), single_int64: dyn_var} =="
            + " TestAllTypes{}",
        "dyn_var = 1\\.5"),
    JSON_VALUE_SCALAR_FIELD_OF_OTHER_KIND(
        "dyn_var != 1.5 || google.protobuf.Value{string_value: dyn_var} == 1.5", "dyn_var = 1\\.5"),
    JSON_VALUE_OPTIONAL_FIELD_OF_OTHER_KIND(
        "dyn_var != 'a' || google.protobuf.Value{?number_value: optional.of(dyn_var)} == 'a'",
        "dyn_var = \"a\""),
    JSON_VALUE_NULL_VALUE_OF_OTHER_KIND(
        "dyn_var != 'a' || google.protobuf.Value{null_value: dyn_var} == null", "dyn_var = \"a\""),
    JSON_VALUE_NULL_VALUE_OUT_OF_RANGE(
        "x != 2147483648 || google.protobuf.Value{null_value: x} == null", "x = 2147483648"),
    JSON_VALUE_OVERRIDDEN_ONEOF_VALIDATED(
        "dyn_var != 1.5 || google.protobuf.Value{string_value: dyn_var, number_value: 1.0} == 1.0",
        "dyn_var = 1\\.5"),
    JSON_VALUE_DYNAMIC_OPTIONAL_ABSENT_MOVES_TO_TAIL(
        "opt_dyn_var != optional.none()"
            + " || google.protobuf.Value{?string_value: opt_dyn_var, number_value: 1.0,"
            + " string_value: 'b'} == 1.0",
        "opt_dyn_var = optional\\.none\\(\\)"),
    JSON_LIST_VALUE_OF_OTHER_KIND(
        "dyn_var != 1 || google.protobuf.ListValue{values: dyn_var} != []", "dyn_var = 1"),
    JSON_LIST_VALUE_NON_STRING_NESTED_KEY(
        "dyn_var != 1 || google.protobuf.ListValue{values: [{dyn_var: 'bad'}]} == []",
        "dyn_var = 1"),
    JSON_STRUCT_OF_OTHER_KIND(
        "dyn_var != 1 || google.protobuf.Struct{fields: dyn_var} != {}", "dyn_var = 1"),
    JSON_VALUE_MESSAGE_VARIABLE(
        "has(TestAllTypes{single_value: test_all_types}.single_value)", "test_all_types = "),
    JSON_VALUE_DYN_MESSAGE_VARIABLE(
        "has(TestAllTypes{single_value: dyn(test_all_types)}.single_value)", "test_all_types = "),
    JSON_VALUE_NON_JSON_TYPE(
        "has(TestAllTypes{single_value: dyn(int)}.single_value)",
        "Condition is not always true\\."),
    JSON_VALUE_NON_JSON_MESSAGE(
        "has(TestAllTypes{single_value: TestAllTypes.NestedMessage{}}.single_value)",
        "Condition is not always true\\."),
    ANY_FIELD_OPTIONAL_REJECTED(
        "has(TestAllTypes{single_any: dyn(optional.of(1))}.single_any)",
        "Condition is not always true\\."),
    REPEATED_SCALAR_ELEMENT_OF_OTHER_KIND(
        "dyn_var != 1.5 || TestAllTypes{repeated_int64: [dyn_var]}.repeated_int64 == [5]",
        "dyn_var = 1\\.5"),
    REPEATED_SCALAR_TERNARY_DYN_BRANCH(
        "a || dyn_var != [1.5] || has(TestAllTypes{repeated_int64: a ? int_list :"
            + " dyn_var}.repeated_int64)",
        "dyn_var = \\[1\\.5\\]"),
    REPEATED_NUMERIC_CROSS_TYPE_ELEMENT(
        "type(dyn_var) != uint || dyn_var != 1u || TestAllTypes{repeated_int64:"
            + " [dyn_var]}.repeated_int64 == [1]",
        "dyn_var = 1u"),
    REPEATED_ENUM_ELEMENT_OUT_OF_RANGE(
        "x != 2147483648 || has(TestAllTypes{repeated_nested_enum: [x]}.repeated_nested_enum)",
        "x = 2147483648"),
    REPEATED_ENUM_CONSTANT_AND_INVALID_ELEMENT(
        "has(TestAllTypes{repeated_nested_enum: [TestAllTypes.NestedEnum.BAR,"
            + " dyn(2147483648)]}.repeated_nested_enum)",
        "Condition is not always true\\."),
    REPEATED_WRAPPER_ELEMENT_OF_OTHER_KIND(
        "dyn_var != 1.5 || TestAllTypes{repeated_int64_wrapper: [dyn_var]}.repeated_int64_wrapper"
            + " == [5]",
        "dyn_var = 1\\.5"),
    REPEATED_LIST_LITERAL_PAST_UNROLL_LIMIT_INVALID_TAIL(
        "dyn_var != 1.5 || has(TestAllTypes{repeated_int64: [1, 2, 3, 4, 5,"
            + " dyn_var]}.repeated_int64)",
        "dyn_var = 1\\.5"),
    REPEATED_TIMESTAMP_INVALID_ELEMENT(
        "dyn_var != 1 || has(TestAllTypes{repeated_timestamp: [dyn_var]}.repeated_timestamp)",
        "dyn_var = 1"),
    REPEATED_MESSAGE_INVALID_ELEMENT(
        "dyn_var != 1 || has(TestAllTypes{repeated_nested_message:"
            + " [dyn_var]}.repeated_nested_message)",
        "dyn_var = 1"),
    REPEATED_VALUE_NON_JSON_NESTED_KEY(
        "dyn_var != 1 || has(TestAllTypes{repeated_value: [{'a': {dyn_var:"
            + " 'bad'}}]}.repeated_value)",
        "dyn_var = 1"),
    REPEATED_ANY_OPTIONAL_REJECTED(
        "has(TestAllTypes{repeated_any: [dyn(optional.of(1))]}.repeated_any)",
        "Condition is not always true\\."),
    SHADOWED_COMPREHENSION_VAR_INVALID_ELEMENT(
        "[dyn(1.5)].all(x, has(TestAllTypes{repeated_int64: [x]}.repeated_int64))",
        "Condition is not always true\\."),
    SHADOWED_BIND_VAR_INVALID_ELEMENT(
        "cel.bind(x, dyn(1.5), has(TestAllTypes{repeated_int64: [x]}.repeated_int64))",
        "Condition is not always true\\."),
    REPEATED_LIST_VALUE_ELEMENT_OF_OTHER_KIND(
        "dyn_var != 1 || has(TestAllTypes{repeated_list_value: [dyn_var]}.repeated_list_value)",
        "dyn_var = 1"),
    REPEATED_STRUCT_ELEMENT_OF_OTHER_KIND(
        "dyn_var != 1 || has(TestAllTypes{repeated_struct: [dyn_var]}.repeated_struct)",
        "dyn_var = 1"),
    REPEATED_STRUCT_ELEMENT_NON_STRING_KEY(
        "dyn_var != {1: 'a'} || has(TestAllTypes{repeated_struct: [dyn_var]}.repeated_struct)",
        "dyn_var = \\{1u?: \"a\"\\}"),
    REPEATED_STRUCT_OPTIONAL_ELEMENT_SHIFTS_INDEX(
        "dyn_var != {1: 'a'} || has(TestAllTypes{repeated_struct: [?optional.none(), {},"
            + " dyn_var]}.repeated_struct)",
        "dyn_var = \\{1u?: \"a\"\\}"),
    REPEATED_STRUCT_NESTED_MAP_LITERAL_PAST_LIMIT(
        "dyn_var != 6 || has(TestAllTypes{repeated_struct: [{'a': 1, 'b': 2, 'c': 3, 'd': 4,"
            + " 'e': 5, dyn_var: 'bad'}]}.repeated_struct)",
        "dyn_var = 6"),
    MAP_KEY_OF_OTHER_KIND(
        "dyn_var != 1 || TestAllTypes{map_string_string: {dyn_var: 'a'}}.map_string_string =="
            + " {'b': 'c'}",
        "dyn_var = 1"),
    MAP_KEY_NUMERIC_CROSS_TYPE(
        "type(dyn_var) != uint || dyn_var != 1u || TestAllTypes{map_int64_int64: {dyn_var:"
            + " 1}}.map_int64_int64 == {1: 1}",
        "dyn_var = 1u"),
    MAP_VALUE_OF_OTHER_KIND(
        "dyn_var != 1.5 || TestAllTypes{map_string_int64: {'a': dyn_var}}.map_string_int64 =="
            + " {'a': 1}",
        "dyn_var = 1\\.5"),
    MAP_VALUE_TERNARY_DYN_BRANCH(
        "a || dyn_var != {'a': 1.5} || has(TestAllTypes{map_string_int64: a ? string_int_map :"
            + " dyn_var}.map_string_int64)",
        "dyn_var = \\{\"a\": 1\\.5\\}"),
    MAP_ENUM_VALUE_OUT_OF_RANGE(
        "x != 2147483648 || has(TestAllTypes{map_string_enum: {'a': x}}.map_string_enum)",
        "x = 2147483648"),
    MAP_WRAPPER_VALUE_OF_OTHER_KIND(
        "dyn_var != 1.5 || TestAllTypes{map_bool_int64_wrapper: {true:"
            + " dyn_var}}.map_bool_int64_wrapper == {true: 1}",
        "dyn_var = 1\\.5"),
    MAP_MESSAGE_INVALID_VALUE(
        "dyn_var != 1 || has(TestAllTypes{map_bool_message: {true: dyn_var}}.map_bool_message)",
        "dyn_var = 1"),
    MAP_LITERAL_PAST_UNROLL_LIMIT_INVALID_TAIL(
        "dyn_var != 1.5 || has(TestAllTypes{map_string_int64: {'a': 1, 'b': 2, 'c': 3, 'd': 4,"
            + " 'e': 5, 'f': dyn_var}}.map_string_int64)",
        "dyn_var = 1\\.5"),
    MAP_LIST_VALUE_OF_OTHER_KIND(
        "dyn_var != 1 || has(TestAllTypes{map_bool_list_value: {true:"
            + " dyn_var}}.map_bool_list_value)",
        "dyn_var = 1"),
    MAP_STRUCT_VALUE_NON_STRING_KEY(
        "dyn_var != {1: 'a'} || has(TestAllTypes{map_bool_struct: {true:"
            + " dyn_var}}.map_bool_struct)",
        "dyn_var = \\{1u?: \"a\"\\}"),
    MAP_STRUCT_OPTIONAL_ENTRY_SHIFTS_INDEX(
        "dyn_var != {1: 'a'} || has(TestAllTypes{map_string_struct: {?'skip': optional.none(),"
            + " 'ok': {}, 'bad': dyn_var}}.map_string_struct)",
        "dyn_var = \\{1u?: \"a\"\\}"),
    MAP_STRUCT_NESTED_MAP_LITERAL_PAST_LIMIT(
        "dyn_var != 6 || has(TestAllTypes{map_string_struct: {'k': {'a': 1, 'b': 2, 'c': 3,"
            + " 'd': 4, 'e': 5, dyn_var: 'bad'}}}.map_string_struct)",
        "dyn_var = 6"),
    MAP_STRUCT_SYMBOLIC_NON_STRING_KEY(
        "dyn_map != {1: 2} || has(TestAllTypes{map_string_struct: {'k':"
            + " dyn_map}}.map_string_struct)",
        "dyn_map = \\{1u?: 2(?:u|\\.0)?\\}"),
    JSON_STRUCT_NON_STRING_KEY(
        "dyn_var != 1 || google.protobuf.Struct{fields: {dyn_var: 'a'}} == {'b': 'c'}",
        "dyn_var = 1"),
    JSON_STRUCT_DYN_MAP_NON_STRING_KEY(
        "dyn_var != {1: 'a'} || google.protobuf.Struct{fields: dyn_var} == {'b': 'c'}",
        "dyn_var = \\{1u?: \"a\"\\}"),
    JSON_VALUE_OVERRIDDEN_STRUCT_KEY_VALIDATED(
        "dyn_var != 1 || google.protobuf.Value{struct_value: {dyn_var: 'a'}, number_value: 1.0}"
            + " == 1.0",
        "dyn_var = 1"),
    STRING_NAMING_TYPE("!(dyn_var == 'int' && dyn_var != int)", "dyn_var = \"int\""),
    // `[NaN]` differs from itself.
    DYNAMIC_LIST_VARIABLE_EQUALITY("dyn_list == dyn_list", "dyn_list = \\[double\\(\"NaN\"\\)\\]"),
    DYNAMIC_MAP_VARIABLE_EQUALITY(
        "string_dyn_map == string_dyn_map", "Condition is not always true\\."),
    // `[NaN]` is found nowhere, not even by its term.
    IN_LIST_NAN_LIST("[d] in [[d]]", "d = double\\(\"NaN\"\\)"),
    NULLABLE_CONDITIONAL(
        "b || nullable_int != null || dyn({'a': b ? 1 : nullable_int}.a) != null",
        "nullable_int = null"),
    OR_VALUE_OF_DYN_MAP_LITERAL_EQUALITY(
        "dyn_var == optional.of({'a': 1.0}) ? dyn_var.orValue(string_int_map) != {'a': 1} : true",
        "Condition is not always true\\."),
    FIELD_OF_MESSAGE_OR_NULL(
        "b || has((b ? test_all_types : null).single_int64)"
            + " || !has((b ? test_all_types : null).single_int64)",
        "Condition is not always true\\."),
    NARROWED_TYPE_NUMERIC_EQUALITY(
        "dyn_var == optional.of(1) ? optional.ofNonZeroValue('').or(dyn_var).value() != dyn(1.0)"
            + " : true",
        "dyn_var = optional\\.of\\(1(u|\\.0)?\\)"),
    NARROWED_OPTIONAL_INDEX_NOT_CONTAINER(
        "dyn_var == optional.of(42) ? dyn_var.orValue(optional.of([1]))[0] in [42, optional.of(42)]"
            + " : true",
        "dyn_var = optional\\.of\\(42(u|\\.0)?\\)"),
    NARROWED_OPTIONAL_MAP_SELECTED(
        "dyn_var == optional.of(optional.of(42))"
            + " ? (dyn_var.orValue(optional.of({'a': 1})).a.hasValue()"
            + " || !dyn_var.orValue(optional.of({'a': 1})).a.hasValue()) : true",
        "dyn_var = optional\\.of\\(optional\\.of\\(42(u|\\.0)?\\)\\)"),
    // Map literal keys must be strings, ints, uints or bools, and can't repeat.
    MAP_LITERAL_RANGE_REPEATED_KEY("x == 1 ? {x: 'a', 1u: 'b'}.all(k, true) : true", "x = 1"),
    MAP_LITERAL_DOUBLE_KEY("{1.0: 'a'}[dyn(1)] == 'a'", "Condition is not always true\\."),
    MAP_LITERAL_BYTES_KEY("size({b'a': 1}) == 1", "Condition is not always true\\."),
    MAP_LITERAL_REPEATED_KEY("size({1: 'a', 1: 'b'}) == 1", "Condition is not always true\\."),
    MAP_LITERAL_NUMERICALLY_REPEATED_KEY(
        "size({1: 'a', 1u: 'b'}) == 2", "Condition is not always true\\."),
    MAP_LITERAL_PRESENT_OPTIONAL_KEY_REPEATED(
        "size({?1: optional.of('a'), 1: 'b'}) == 1", "Condition is not always true\\."),
    MAP_LITERAL_VARIABLE_KEY_REPEATED(
        "x == 1 ? size({x: 'a', 1u: 'b'}) == 2 : true", "Condition is not always true\\."),
    // The exact error wins over the sibling approximation.
    STRUCT_APPROXIMATE_FIELD_WITH_ERROR(
        "TestAllTypes{single_int32: int('1'), single_int64: 1 / 0} == TestAllTypes{}",
        "Condition is not always true\\."),
    NOT_ALWAYS_TRUE(
        "x > 5", "Condition is not always true\\.", "Counterexample input:", "x = -?\\d+"),
    UNINTERPRETED_CONVERSION_CAN_ERROR_INT(
        "int(request) == int(request)",
        "Condition is not always true\\.",
        "Counterexample input:",
        "request = .*"),
    UNINTERPRETED_CONVERSION_CAN_ERROR_UINT(
        "uint(request) == uint(request)",
        "Condition is not always true\\.",
        "Counterexample input:",
        "request = .*"),
    UNINTERPRETED_CONVERSION_CAN_ERROR_DOUBLE(
        "double(request) == double(request)",
        "Condition is not always true\\.",
        "Counterexample input:",
        "request = .*"),
    UNINTERPRETED_CONVERSION_CAN_ERROR_TIMESTAMP(
        "timestamp(request) == timestamp(request)",
        "Condition is not always true\\.",
        "Counterexample input:",
        "request = .*"),
    UNINTERPRETED_CONVERSION_CAN_ERROR_BOOL(
        "bool(request) == bool(request)",
        "Condition is not always true\\.",
        "Counterexample input:",
        "request = .*"),
    UNINTERPRETED_CONVERSION_CAN_ERROR_STRING(
        "string(request) == string(request)",
        "Condition is not always true\\.",
        "Counterexample input:",
        "request = .*"),
    UNINTERPRETED_CONVERSION_CAN_ERROR_BYTES(
        "bytes(request) == bytes(request)",
        "Condition is not always true\\.",
        "Counterexample input:",
        "request = .*"),
    UNINTERPRETED_CONVERSION_CAN_ERROR_DURATION(
        "duration(request) == duration(request)",
        "Condition is not always true\\.",
        "Counterexample input:",
        "request = .*"),
    DURATION_VARIABLE_COUNTEREXAMPLE(
        "dur != dur",
        "Condition is not always true\\.",
        "Counterexample input:",
        "dur = duration\\(\"-?\\d+s\"\\)"),
    TIMESTAMP_VARIABLE_COUNTEREXAMPLE(
        "ts != ts",
        "Condition is not always true\\.",
        "Counterexample input:",
        "ts = timestamp\\(\"[^\"]+\"\\)"),
    UNINTERPRETED_CONVERSION_NULL_FAILS_WITH_ERRORS(
        "string(null) == string(null)", "Condition is not always true\\."),
    LAW_OF_EXCLUDED_MIDDLE_FAILS_WITH_ERRORS(
        "(1 / 0 == 5) || !(1 / 0 == 5)", "Condition is not always true\\."),
    INTEGER_OVERFLOW_FAILS_WITH_ERRORS(
        "(x + 1) - 1 == x",
        "Condition is not always true\\.",
        "Counterexample input:",
        "x = -?\\d+"),
    UINT_SUBTRACT_UNDERFLOW_FAILS_WITH_ERRORS(
        "(u - 1u) + 1u == u",
        "Condition is not always true\\.",
        "Counterexample input:",
        "u = \\d+u?"),
    CROSS_TYPE_DYNAMIC_EQUALITY_NOT_ALWAYS_UNEQUAL_INT_DOUBLE(
        "!(request == unknown_var && type(request) == int && type(unknown_var) == double)",
        "Condition is not always true\\.",
        "Counterexample input:",
        "unknown_var = -?\\d+\\.\\d+",
        "request = -?\\d+"),
    NEGATE_MIN_INT_FAILS_WITH_ERRORS(
        "-(-x) == x", "Condition is not always true\\.", "Counterexample input:", "x = -?\\d+"),
    HETEROGENEOUS_ARITHMETIC_FAILS("dyn(1) + 1u == 2u", "Condition is not always true\\."),
    CROSS_TYPE_SYMBOLIC_EQUALITY_NOT_ALWAYS_UNEQUAL_INT_UINT(
        "dyn(x) != dyn(u)",
        "Condition is not always true\\.",
        "Counterexample input:",
        "x = -?\\d+",
        "u = \\d+u?"),
    CROSS_TYPE_SYMBOLIC_EQUALITY_NOT_ALWAYS_UNEQUAL_UINT_INT(
        "dyn(u) != dyn(x)",
        "Condition is not always true\\.",
        "Counterexample input:",
        "x = -?\\d+",
        "u = \\d+u?"),
    OPTIONAL_DYN_VAR_HAS_VALUE_NOT_IMPLIES_INT(
        "opt_dyn_var.hasValue() ? type(opt_dyn_var.value()) == int : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "opt_dyn_var = optional\\.of\\((?!Unknown|Error)"),
    OPTIONAL_ENTRY_DYN_VAR_TYPE_MISMATCH(
        "[?dyn_var] == [?dyn_var] ? true : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "dyn_var = .*"),
    OPTIONAL_MAP_ENTRY_DYN_VAR_TYPE_MISMATCH(
        "{?1: dyn_var} == {?1: dyn_var} ? true : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "dyn_var = .*"),
    OPTIONAL_STRUCT_ENTRY_DYN_VAR_TYPE_MISMATCH(
        "cel.expr.conformance.proto3.TestAllTypes{?single_int32: dyn_var} =="
            + " cel.expr.conformance.proto3.TestAllTypes{?single_int32: dyn_var} ? true : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "dyn_var = .*"),
    OPTIONAL_NONE_COUNTEREXAMPLE(
        "opt_dyn_var.hasValue()",
        "Condition is not always true\\.",
        "Counterexample input:",
        "opt_dyn_var = optional\\.none\\(\\)"),
    DYNAMIC_MAP_ALL_VIOLATION(
        "string_int_map == {'a': 1, 'b': 2} ? string_int_map.all(k, k == 'a') : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "string_int_map = \\{",
        "\"a\": 1",
        "\"b\": 2"),
    DYNAMIC_MAP_EXISTS_VIOLATION(
        "string_int_map == {'a': 1, 'b': 2} ? string_int_map.exists(k, k == 'c') : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "string_int_map = \\{",
        "\"a\": 1",
        "\"b\": 2"),
    LITERAL_MAP_KEY_ERROR_PROPAGATES(
        "{1/0: 1}.all(k, true) == true",
        "Condition is not always true\\.",
        "\\(The expression fails unconditionally, regardless of input state\\)"),
    DYNAMIC_LIST_EXISTS_ONE_UNKNOWN_MATH(
        "int_list == [1, 2] ? int_list.exists_one(x, x == 1 || unknown_var) : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "unknown_var = .+",
        "int_list = \\[1, 2\\]"),
    DYNAMIC_LIST_EXISTS_ONE_UNKNOWN_POISONING(
        "int_list == [1, 2] ? !(int_list.exists_one(x, x == 1 || unknown_var) == true ||"
            + " int_list.exists_one(x, x == 1 || unknown_var) == false) : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "unknown_var = .+",
        "int_list = \\[1, 2\\]"),
    DYNAMIC_ITERATION_OVER_SCALAR_RETURNS_UNKNOWN(
        "unknown_var == 1 ? !(unknown_var.all(x, false) == true || unknown_var.all(x, false) =="
            + " false) : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "unknown_var = 1"),
    ERROR_UNKNOWN_PRECEDENCE(
        "[1, 2].all(x, x == 1 ? unknown_var : 1/0 == 0) == true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "unknown_var = (true|false)"),
    LIST_LITERAL_ELEMENT_ERROR_PROPAGATES(
        "[true, 1/0].exists(x, x) == true",
        "Condition is not always true\\.",
        "\\(The expression fails unconditionally, regardless of input state\\)"),
    // The non-negative element can't make the step false, so only an error at 0 violates it.
    DYNAMIC_LIST_ALL_STEP_ERROR_PROPAGATES(
        "size(int_list) == 1 && int_list[0] >= 0 ? int_list.all(x, 10 / x >= 0) : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "int_list = \\[0\\]"),
    DYNAMIC_STRING_MACRO_TYPE_MISMATCH(
        "unknown_var == 1 ? !(unknown_var.contains('a') == true || unknown_var.contains('a') =="
            + " false) : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "unknown_var = \\d+u?"),
    STRING_CONTAINS_IS_NOT_EQUALITY(
        "role.contains('admin') ? role == 'admin' : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "role = \".*admin.*\""),
    STRING_OVERLAP_FALLACY(
        "role.startsWith('A') && role.endsWith('B') ? role == 'AB' : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "role = \"A.*B\""),
    TYPE_CONVERSION_INT_TO_UINT_UNDERFLOW_ERROR(
        "uint(-1) == 1u",
        "Condition is not always true\\.",
        "\\(The expression fails unconditionally, regardless of input state\\)"),
    TYPE_CONVERSION_UINT_TO_INT_OVERFLOW_ERROR(
        "int(9223372036854775808u) == 1",
        "Condition is not always true\\.",
        "\\(The expression fails unconditionally, regardless of input state\\)"),
    STRING_STARTS_VS_ENDS_WITH(
        "role.startsWith('admin') == role.endsWith('admin')",
        "Condition is not always true\\.",
        "Counterexample input:",
        "role = \"(admin.*|.*admin)\""),
    STRING_CONTAINS_VS_STARTS_WITH(
        "role.contains('admin') == role.startsWith('admin')",
        "Condition is not always true\\.",
        "Counterexample input:",
        "role = \".*admin.*\""),
    DYNAMIC_MAP_INDEX_COMPUTATION_VIOLATION(
        "type(dyn_map[1 + 1]) == list && size(dyn_map[1 + 1]) == 0 "
            + "? dyn_map[1 + 1] == [] : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "dyn_map = \\{.*\\}"),
    UNINTERPRETED_EQUALITY_VIOLATION(
        "request == request",
        "Condition is not always true\\.",
        "Counterexample input:",
        "request = double\\(\"NaN\"\\)"),
    CROSS_TYPE_NUMERIC_EQUALITY_APPROXIMATION_VIOLATION(
        "dyn_var == 1.0",
        "Condition is not always true\\.",
        "Counterexample input:",
        "dyn_var = .*"),
    DYNAMIC_NOT_TYPE_MISMATCH(
        "!dyn_var",
        "Condition is not always true\\.",
        "Counterexample input:",
        "dyn_var = (true|false)"),
    DYNAMIC_CONDITIONAL_TYPE_MISMATCH(
        "dyn_var ? true : false",
        "Condition is not always true\\.",
        "Counterexample input:",
        "dyn_var = .*"),
    DYNAMIC_NOT_TYPE_MISMATCH_SURVIVOR(
        "type(dyn_var) == int ? (!dyn_var == !dyn_var) : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "dyn_var = -?\\d+"),
    DYNAMIC_CONDITIONAL_TYPE_MISMATCH_SURVIVOR(
        "type(dyn_var) == int ? (dyn_var ? true : false) == (dyn_var ? true : false) : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "dyn_var = -?\\d+"),
    ADD_INT64_OVERFLOW_FAILS_WITH_ERRORS(
        "x > 0 && y > 0 ? x + y > x : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "x = (1|9223372036854775807)",
        "y = (1|9223372036854775807)"),
    ADD_UINT64_OVERFLOW_FAILS_WITH_ERRORS(
        "u1 > 0u && u2 > 0u ? u1 + u2 >= u1 : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "u1 = (1u|18446744073709551615u)",
        "u2 = (1u|18446744073709551615u)"),
    SUBTRACT_INT64_UNDERFLOW_FAILS_WITH_ERRORS(
        "x < 0 && y > 0 ? x - y < x : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "x = (-2|9223372036854775807)",
        "y = (-2|9223372036854775807)"),
    MULTIPLY_INT64_OVERFLOW_FAILS_WITH_ERRORS(
        "x > 1000000000 && y > 1000000000 ? x * y > 0 : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "x = [0-9]+",
        "y = [0-9]+"),
    MULTIPLY_UINT64_OVERFLOW_FAILS_WITH_ERRORS(
        "u1 > 1000000000u && u2 > 1000000000u ? u1 * u2 > 0u : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "u1 = [0-9]+u",
        "u2 = [0-9]+u"),
    DIVIDE_INT64_OVERFLOW_MIN_INT_BY_NEG_ONE_FAILS_WITH_ERRORS(
        "x == -9223372036854775808 && y == -1 ? x / y == -x : true",
        "Condition is not always true\\.",
        "Counterexample input:",
        "x = -9223372036854775808",
        "y = -1"),
    LIST_INDEX_OUT_OF_BOUNDS_AT_BMC_LIMIT(
        "size(int_list) == 5 ? int_list[5] == 1 : true",
        "Condition is not always true\\.",
        "Counterexample input:"),
    NARROWED_LIST_IN_DOES_NOT_CONSTRAIN_INPUTS(
        "dyn_var != [0] || (false && 'x' in (['guest'] + dyn_var))",
        "Condition is not always true\\.",
        "Counterexample input:",
        "dyn_var = "),
    NARROWED_LIST_INDEX_DOES_NOT_CONSTRAIN_INPUTS(
        "dyn_var != [0] || (false && (['guest'] + dyn_var)[1] == 'x')",
        "Condition is not always true\\.",
        "Counterexample input:",
        "dyn_var = "),
    NARROWED_LIST_EQUALITY_DOES_NOT_CONSTRAIN_INPUTS(
        "dyn_var != [1, 2, 3, 4, 5] ||"
            + " (false && (['a'] + dyn_var) == ['a', 'b', 'c', 'd', 'e', 'f'])",
        "Condition is not always true\\.",
        "Counterexample input:",
        "dyn_var = "),
    NARROWED_ITERATION_VARIABLE_DOES_NOT_CONSTRAIN_INPUTS(
        "dyn_int_map != {1: 1} || (false && [dyn_int_map, string_dyn_map].exists(m, dyn(1) in m))",
        "Condition is not always true\\.",
        "Counterexample input:",
        "dyn_int_map = \\{1u?: 1\\}"),
    CROSS_TYPE_POSITIVE_INT_EQUALS_DOUBLE("!(dyn(x) == d && x > 0)", "x = [1-9]\\d*", "d = [1-9]"),
    CROSS_TYPE_NEGATIVE_DOUBLE_BETWEEN_INTS(
        "!(x < 0 && x < d && d < x + 1)", "d = -\\d+\\.\\d*[1-9]"),
    CROSS_TYPE_NAN_UNORDERED("dyn(x) < d || dyn(x) >= d", "d = double\\(\"NaN\"\\)"),
    STRUCT_CONCRETE_REPEATED_PAST_LIMIT(
        "size(int_list) <= 5 || TestAllTypes{repeated_int64: int_list} !="
            + " TestAllTypes{repeated_int64: [0, 0, 0, 0, 0, 1]}",
        "Condition is not always true\\."),
    STRUCT_CONCRETE_MAP_PAST_LIMIT(
        "size(string_int_map) <= 5 || TestAllTypes{map_string_int64: string_int_map} !="
            + " TestAllTypes{map_string_int64: {'a': 1, 'b': 2, 'c': 3, 'd': 4, 'e': 5, 'f': 6}}",
        "Condition is not always true\\."),
    SINGLE_VALUE_SYMBOLIC_LIST(
        "has(TestAllTypes{single_value: dyn_list}.single_value)", "dyn_list = "),
    SINGLE_VALUE_SYMBOLIC_NON_STRING_KEY_MAP(
        "has(TestAllTypes{single_value: dyn_int_map}.single_value)", "dyn_int_map = "),
    SINGLE_STRUCT_SYMBOLIC_NESTED_MAP(
        "has(TestAllTypes{single_struct: {'a': dyn_map}}.single_struct)", "dyn_map = "),
    SINGLE_ANY_NON_STRING_KEY_MAP(
        "size(int_int_map) == 1 ? has(TestAllTypes{single_any: int_int_map}.single_any) : true",
        "int_int_map = "),
    ;

    private final String expr;
    private final ImmutableList<String> expectedFragments;

    private IsAlwaysTrueViolationTestCase(String expr, String... expectedFragments) {
      this.expr = expr;
      this.expectedFragments = ImmutableList.copyOf(expectedFragments);
    }
  }

  @Test
  public void isAlwaysTrue_violation_returnsFalse(
      @TestParameter IsAlwaysTrueViolationTestCase testCase) throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(testCase.expr).getAst();

    CelVerificationResult result = VERIFIER.isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VIOLATED);
    for (String fragment : testCase.expectedFragments) {
      assertThat(result.message()).containsMatch(fragment);
    }
  }

  @Test
  public void isAlwaysTrue_largeLiteralEndingInNull_verifiedWithinTimeout() throws Exception {
    String wrapperElems = String.join(", ", Collections.nCopies(63, "1"));
    String stringElems = String.join(", ", Collections.nCopies(63, "'a'"));
    CelVerifier verifier = checkedVerifier(CEL).setTimeout(Duration.ofSeconds(5)).build();

    assertExact(
        verifier.isAlwaysTrue(
            CEL.compile(
                    "size(TestAllTypes{repeated_int64_wrapper: ["
                        + wrapperElems
                        + ", null]}.repeated_int64_wrapper) == 63")
                .getAst()),
        VerificationStatus.VERIFIED);
    assertExact(
        verifier.isAlwaysTrue(
            CEL.compile(
                    "size(TestAllTypes{repeated_string: ["
                        + stringElems
                        + ", dyn(null)]}.repeated_string) == 63")
                .getAst()),
        VerificationStatus.VERIFIED);
  }

  @Test
  public void isAlwaysTrue_dynValuesComparedWithIntConstant_verified(
      @TestParameter({
            "dyn_map == {'a': 1, 'b': 2} ? dyn_map.all(k, v, k == 'a' || v > 1) : true",
            "dyn_map == {'a': 1, 'b': 2} ? dyn_map.all(k, v, k == 'b' || v < 2) : true"
          })
          String expression)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expression).getAst();
    // A tighter timeout than the default, so that removing the fast path for comparing doubles with
    // exact integer constants fails as a performance regression (~0.3 s with it, 19-45 s without).
    CelVerifier verifier = checkedVerifier(CEL).setTimeout(Duration.ofSeconds(5)).build();

    CelVerificationResult result = verifier.isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void isAlwaysTrue_dynamicMapComprehensionNestedEquality_violated() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile(
                "cel.bind(r, request, r.l == [[1], [2], [3], [4], [5]] && r.m == {1: [1], 2: [2],"
                    + " 3: [3]} ? r.l.all(x, r.m.exists(k, r.m[k] == x)) : true)")
            .getAst();
    CelVerificationResult result = VERIFIER.isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VIOLATED);
    assertThat(result.message()).contains("request = ");
  }

  @Test
  public void isSatisfiable_nullJsonNumberValue_unsatisfiable() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile("google.protobuf.Value{number_value: dyn(null)} == null").getAst();

    assertExact(VERIFIER.isSatisfiable(ast), VerificationStatus.VIOLATED);
  }

  private enum IsInconclusiveTestCase {
    STRUCT_LITERAL_APPROXIMATE_FIELD_INVALID(
        "TestAllTypes{single_int64: (int('1') == 1 ? dyn(1) : dyn(1.5))}.single_int64 == 1"),
    JSON_VALUE_APPROXIMATE_FIELD_INVALID(
        "google.protobuf.Value{string_value: (int('1') == 1 ? dyn('ok') : dyn(1.5))} == 'ok'"),
    SINGLE_VALUE_DYN_LIST(
        "type(dyn_var) == list ? has(TestAllTypes{single_value: dyn_var}.single_value) : true"),
    SINGLE_VALUE_SYMBOLIC_MESSAGE(
        "type(dyn_var) == TestAllTypes ? has(TestAllTypes{single_value: dyn_var}.single_value) :"
            + " true"),
    TYPED_NULLABLE_LIST_PAST_LIMIT(
        "size(nullable_int_list) == 6 ? size(TestAllTypes{repeated_int64_wrapper:"
            + " nullable_int_list}.repeated_int64_wrapper) <= 6 : true"),
    TYPED_NULLABLE_MAP_PAST_LIMIT(
        "size(string_nullable_int_map) == 6"
            + " ? has(TestAllTypes{map_string_int64: string_nullable_int_map}.map_string_int64)"
            + " : true"),
    SINGLE_VALUE_DYN_MAP(
        "type(dyn_var) == map ? has(TestAllTypes{single_value: dyn_var}.single_value) : true"),
    SINGLE_VALUE_DYN_LIST_CONVERSION(
        "dyn_var == [timestamp(1)] ? TestAllTypes{single_value: dyn_var}.single_value =="
            + " [timestamp(1)] : true"),
    SINGLE_VALUE_DYN_EMPTY_CONVERSION(
        "dyn_var == google.protobuf.Empty{} ? TestAllTypes{single_value: dyn_var}.single_value =="
            + " google.protobuf.Empty{} : true"),
    SINGLE_VALUE_DYN_EMPTY_NEQ_DYN(
        "dyn_var == google.protobuf.Empty{} ? TestAllTypes{single_value: dyn_var}.single_value !="
            + " dyn_var : true"),
    SINGLE_VALUE_EMPTY_NEQ_EMPTY(
        "TestAllTypes{single_value: google.protobuf.Empty{}}.single_value !="
            + " google.protobuf.Empty{}"),
    SINGLE_VALUE_EMPTY_EQ_MAP(
        "TestAllTypes{single_value: google.protobuf.Empty{}}.single_value == {}"),
    EMPTY_VAR_TYPE_IS_NOT_EMPTY("type(empty_msg) == google.protobuf.Empty"),
    EMPTY_LIST_EQUAL_MAPS("size(empty_list) == 1 ? dyn(empty_list) == [{}] : true"),
    EMPTY_LIST_ELEMENT_TYPE_IS_NOT_EMPTY("!empty_list.exists(e, type(e) == google.protobuf.Empty)"),
    EMPTY_OPTIONAL_EQUAL_MAP(
        "empty_opt.hasValue() ? dyn(empty_opt) == dyn(optional.of({})) : true"),
    EMPTY_OPTIONAL_EQUAL_DYN_MAP("empty_opt.hasValue() ? empty_opt == optional.of(dyn({})) : true"),
    EMPTY_OPTIONAL_VALUE_TYPE_IS_NOT_EMPTY(
        "!(empty_opt.hasValue() && type(empty_opt.value()) == google.protobuf.Empty)"),
    EMPTY_MAP_EQUAL_MAPS(
        "size(empty_map) == 1 && 'a' in empty_map ? dyn(empty_map) == {'a': {}} : true"),
    EMPTY_IN_OPTIONAL_STRUCT_MAP(
        "!(test_all_types.single_struct.?f.hasValue()"
            + " && type(test_all_types.single_struct.?f.value()) == google.protobuf.Empty)"),
    EMPTY_IN_ANY_NOT_EXACT(
        "has(test_all_types.single_any) && type(test_all_types.single_any) == google.protobuf.Empty"
            + " ? false : true"),
    EMPTY_IN_REPEATED_ANY_ALL(
        "test_all_types.repeated_any.all(e, type(e) != google.protobuf.Empty)"),
    EMPTY_IN_DYN_MAP_SELECT(
        "type(dyn_var) == map && has(dyn_var.f) && type(dyn_var.f) == google.protobuf.Empty"
            + " ? false : true"),
    SINGLE_VALUE_DURATION_VALUE("TestAllTypes{single_value: duration('1s')}.single_value == '1s'"),
    SINGLE_VALUE_SYMBOLIC_BYTES_VALUE("TestAllTypes{single_value: by}.single_value == ''"),
    SINGLE_VALUE_NON_UTF8_SYMBOLIC_BYTES_NO_COLLISION(
        "TestAllTypes{single_value: b'\\x80' + by}.single_value =="
            + " TestAllTypes{single_value: b'\\x81' + by}.single_value"),
    SINGLE_VALUE_BYTES_WRAPPER_NON_UTF8(
        "TestAllTypes{single_value: google.protobuf.BytesValue{value: b'\\x80'}}.single_value =="
            + " TestAllTypes{single_value: google.protobuf.BytesValue{value:"
            + " b'\\x81'}}.single_value"),
    SINGLE_VALUE_DYN_LIST_PAST_LIMIT(
        "size(dyn_list) == 6 && dyn_list[0] == 1 && dyn_list[1] == 1 && dyn_list[2] == 1"
            + " && dyn_list[3] == 1 && dyn_list[4] == 1 ? has(TestAllTypes{list_value:"
            + " dyn_list}.list_value) : true"),
    SINGLE_VALUE_SYMBOLIC_LARGE_INT_STRING(
        "x == 9007199254740992 ? TestAllTypes{single_value: x}.single_value == '9007199254740992'"
            + " : true"),
    JSON_LIST_VALUE_TRUNCATED_TYPE_CONSTRAINT(
        "TestAllTypes{list_value: bool_list} != TestAllTypes{list_value: [true, true, true, true,"
            + " true, 'x']}"),
    JSON_ANY_TRUNCATED_TYPE_CONSTRAINT(
        "TestAllTypes{single_any: bool_list} != TestAllTypes{single_any: [true, true, true, true,"
            + " true, 'x']}"),
    JSON_STRUCT_TRUNCATED_TYPE_CONSTRAINT(
        "TestAllTypes{single_struct: string_string_map} != TestAllTypes{single_struct: {'a': '',"
            + " 'b': '', 'c': '', 'd': '', 'e': '', 'f': 1}}"),
    JSON_CHILD_BUDGET_EXCEEDED(
        "int_list == [0] ? TestAllTypes{single_value: [0, 0, 0, 0, int_list]}.single_value =="
            + " [0.0, 0.0, 0.0, 0.0, [0.0]] : true"),
    REPEATED_STRUCT_NULL_PRUNE_BAIL(
        "size(TestAllTypes{repeated_struct: [dyn(null), "
            + String.join(", ", Collections.nCopies(20, "{}"))
            + "]}.repeated_struct) == 21"),
    // int('5') == 5 is approximate and may really be true, which absorbs the 1 / 0 error.
    APPROXIMATE_MATCH_BEFORE_ERROR(
        "int_list == [1, 0] ? int_list.exists(x, x == 1 ? int('5') == 5 : 1 / x == 1) : true"),
    // nested_list[5] is past the unroll limit, so it may not be a list.
    APPROXIMATE_DYN_RANGE("size(nested_list) == 6 ? dyn(nested_list)[5].all(e, e == e) : true"),
    // Ints compare with doubles read out of lists and maps that aren't literals approximately.
    LIST_VARIABLES_ACROSS_NUMERIC_ELEMENTS(
        "dyn_list == [1] && type(dyn_list[0]) == int && dyn_var == [1.0] && type(dyn_var[0]) =="
            + " double ? dyn_list != dyn_var : true"),
    DYN_LISTS_PAIRWISE_EQUALITY(
        "int_list == [1] && int_list_2 == [2] && dyn_var == [1.0] && type(dyn_var[0]) == double &&"
            + " dyn_var2 == [2.0] && type(dyn_var2[0]) == double ? !(dyn(int_list) == dyn_var &&"
            + " dyn(int_list_2) == dyn_var2 && dyn(int_list) != dyn_var2 && dyn(int_list_2) !="
            + " dyn_var) : true"),
    MAP_LITERAL_VARIABLE_LIST_VALUE_NEQ(
        "int_list == [1] && dyn_var == {'a': [1.0]} && type(dyn_var['a'][0]) == double ?"
            + " {'a': dyn(int_list)} != dyn_var : true"),
    MAP_LITERAL_VARIABLE_LIST_VALUE(
        "int_list == [1] && dyn_list == [1.0] && dyn_var == {'a': dyn_list} ?"
            + " {'a': dyn(int_list)} == dyn_var : true"),
    // Elements past the unroll limit aren't constrained to bool, so they may differ by their terms.
    NOT_IN_BOOL_LIST_PAST_UNROLL_LIMIT(
        "size(bool_list) == 6 && size(bool_list_2) == 6 && !(false in bool_list)"
            + " && !(false in bool_list_2) ? bool_list == bool_list_2 : true"),
    // Lists that aren't literals compare, and `in` matches, only up to the unroll limit.
    LIST_PAST_UNROLL_LIMIT_EQ("[0, 0, 0, 0, 0] + [dyn(1)] == [0, 0, 0, 0, 0] + [dyn(2)]"),
    IN_LIST_PAST_UNROLL_LIMIT(
        "x == 1 && u == 1u && d == 1.0 ? !(x in [0, 0, 0, 0, 0] + [dyn(1.0)]) || !(u in [0, 0, 0,"
            + " 0, 0] + [dyn(1.0)]) || !(d in [0, 0, 0, 0, 0] + [dyn(1)]) : true"),
    IN_LIST_PAST_UNROLL_LIMIT_STRING("dyn_list == [0, 0, 0, 0, 0, 'a'] ? 'a' in dyn_list : true"),
    IN_LIST_PAST_UNROLL_LIMIT_MISSING("x == 2 ? x in [0, 0, 0, 0, 0] + [dyn(1.0)] : true"),
    IN_LIST_PAST_UNROLL_LIMIT_LIST(
        "nested_list == [[0], [0], [0], [0], [0], [1]] ? !(dyn([1.0]) in nested_list) : true"),
    LIST_PAST_UNROLL_LIMIT_NEQ("[0, 0, 0, 0, 0] + [dyn(1)] != [0, 0, 0, 0, 0] + [dyn(1)]"),
    MAP_PAST_UNROLL_LIMIT_EQ(
        "x == 1 ? (x == 1 ? {'a': 0, 'b': 0, 'c': 0, 'd': 0, 'e': 0, 'f': 1} : {}) == (x == 1 ?"
            + " {'a': 0, 'b': 0, 'c': 0, 'd': 0, 'e': 0, 'f': 2} : {}) : true"),
    // Lists nested in map values past the unroll limit compare approximately.
    MAP_VALUE_LIST_PAST_UNROLL_LIMIT(
        "!(size(int_list) == 6 && {'k': [1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 1.5]} == {'k': [1.0] +"
            + " dyn(int_list)})"),
    // TODO: Implement RFC 3339 spec in conversion
    TIMESTAMP_STRING_CONVERSION_VALID(
        "timestamp('2023-01-01T00:00:00Z') == timestamp('2023-01-01T00:00:00Z')"),
    DURATION_STRING_CONVERSION_VALID("duration('100s') == duration('100s')"),
    BOOL_STRING_UNINTERPRETED("bool('true') == true"),
    TIMESTAMP_ADD_DURATION_OVERFLOW("timestamp(253402300799) + duration('100s') > timestamp(0)"),
    DYNAMIC_EQUALITY_TIMESTAMP_INT_COLLISION(
        "type(dyn_var) == int && dyn_var == 0 ? dyn_var != timestamp('1970-01-01T00:00:00Z') :"
            + " true"),
    // TODO: Implement RFC 3339 spec in conversion
    TIMESTAMP_BOUNDS_VALID("timestamp('2023-01-01T00:00:00Z') <= timestamp(253402300799)"),
    UNINTERPRETED_FUNCTION("request.matches('^[a-z]+$')"),
    INT_STRING_UNINTERPRETED("int('123') == 123"),
    INT_STRING_VAR_UNINTERPRETED("int(string_var) == int(string_var)"),
    INT_CONSTRAINED_STRING_VAR_UNINTERPRETED("string_var != '5' || int(string_var) == 5"),
    LIST_WITH_APPROXIMATE_ELEMENT("[request.matches('a')]"),
    MAP_WITH_APPROXIMATE_KEY("{request.matches('a'): 1}"),
    MAP_WITH_APPROXIMATE_VALUE("{1: request.matches('a')}"),
    COMPREHENSION_APPROXIMATE_CONDITION(
        "size([1, 2, 3].filter(x, request.matches(string(x)))) == 1"),
    ABSTRACT_COMPREHENSION_APPROXIMATE_CONDITION(
        "int_list.all(x, request.matches(string(x)) ? x > 0 : x < 0) == true"),
    ABSTRACT_COMPREHENSION_APPROXIMATE_MAP(
        "int_list.map(x, request.matches(string(x))).size() == 0"),
    COMPREHENSION_APPROXIMATE_STEP("[1, 2, 3].all(x, request.matches(string(x))) == true"),
    STRUCT_FIELD_MISSING_APPROXIMATE_SURVIVOR(
        "TestAllTypes{single_bool: request.matches('a')} == TestAllTypes{}"),
    COMPREHENSION_LITERAL_LIST_APPROXIMATE_SURVIVOR("[request.matches('a')].all(x, x == true)"),
    MAP_INSERT_APPROXIMATE_SURVIVOR("{'a': request.matches('a')} == {'a': true}"),
    MAP_COMPREHENSION_APPROXIMATE_KEY("{request.matches('a') ? 1 : 2 : 'val'}.all(x, x == 1)"),
    MAP_COMPREHENSION_APPROXIMATE_VALUE(
        "{\"key\": request.matches('a') ? 1 : 2}.all(k, v, v == 1)"),
    BIND_APPROXIMATE_ACCU("cel.bind(x, request.matches('a') ? 1 : 2, x == 1)"),
    BIND_APPROXIMATE_BODY("cel.bind(x, 1, x == 1 && request.matches('a'))"),
    // The optionals are typed dyn, and optional.of(1.0) equals optional.of(1).
    OR_WITH_DYN_ALTERNATIVE(
        "dyn_var == optional.of(optional.of(1)) && type(dyn_var.value().value()) == double"
            + " ? optional.ofNonZeroValue('').or(dyn_var).value() != dyn(optional.of(1)) : true"),
    COMPREHENSION_OPTIONAL_MAP_ENTRY(
        "size(int_list) == 6 ? size(int_list.map(x, {? x: optional.of(1)})) == 6 : true"),
    COMPREHENSION_OPTIONAL_STRUCT_ENTRY(
        "size(int_list) == 6 ? size(int_list.map(x, TestAllTypes{?single_int32: optional.of(x)}))"
            + " == 6 : true"),
    COMPREHENSION_NULL_CONSTANT("size(int_list) == 6 ? size(int_list.map(x, null)) == 6 : true"),
    COMPREHENSION_UINT_CONSTANT("size(int_list) == 6 ? size(int_list.map(x, 1u)) == 6 : true"),
    COMPREHENSION_DOUBLE_CONSTANT("size(int_list) == 6 ? size(int_list.map(x, 1.0)) == 6 : true"),
    COMPREHENSION_BYTES_CONSTANT("size(int_list) == 6 ? size(int_list.map(x, b'abc')) == 6 : true"),
    COMPREHENSION_FREE_VAR_INDEX_DEDUPLICATION(
        "x == y && y == port ? dyn_list.all(e, x == x) == dyn_list.all(e, y == port) : true"),
    LIST_INDEX_BEYOND_BMC_LIMIT("size(int_list) == 6 ? int_list[5] == 1 : true"),
    MAP_INDEX_BEYOND_BMC_LIMIT("size(string_int_map) == 6 ? string_int_map['a'] == 1 : true"),
    // The approximate operand may really be false, which absorbs the error.
    LOGICAL_AND_APPROXIMATE_OPERAND_WITH_ERROR(
        "size(int_list) < 6 || !(dyn(int_list)[5] == 'x' && 1 / 0 == 1)"),
    JSON_VALUE_DYN_NON_JSON_MESSAGE(
        "has(TestAllTypes{single_value: dyn(TestAllTypes.NestedMessage{})}.single_value)"),
    JSON_VALUE_EMPTY_CONVERSION(
        "TestAllTypes{single_value: google.protobuf.Empty{}}.single_value == {}"),
    ANY_EMPTY_CONVERSION("TestAllTypes{single_any: dyn(google.protobuf.Empty{})}.single_any == {}"),
    DYN_LIST_SELF_EQUALITY("type(dyn_var) == list ? dyn_var == dyn_var : true"),
    REPEATED_MAP_ITERATION_ORDER("string_int_map.map(k, k) == string_int_map.map(k, k)"),
    ESCAPED_MAP_LITERAL_ITERATION_ORDER("cel.bind(m, {'a': 1, 'b': 2}, m.map(k, k) == ['a', 'b'])"),
    ;

    private final String expr;

    private IsInconclusiveTestCase(String expr) {
      this.expr = expr;
    }
  }

  @Test
  public void isAlwaysTrue_inconclusive(@TestParameter IsInconclusiveTestCase testCase)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(testCase.expr).getAst();

    CelVerificationResult result = UNCHECKED_VERIFIER.isAlwaysTrue(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
  }

  @Test
  public void isAlwaysTrue_validTailRequiresKeyAndElementChecks_inconclusive(
      @TestParameter({
            "size(dyn_int_map) == 2 && 'a' in dyn_int_map"
                + " ? has(TestAllTypes{single_struct: dyn_int_map}.single_struct) : true",
            "size(int_list) == 2 && int_list[0] == 0"
                + " ? has(TestAllTypes{repeated_int32: int_list}.repeated_int32) : true",
          })
          String expr)
      throws Exception {
    CelVerifier verifier =
        CelVerifierFactory.newVerifier(CEL).setComprehensionUnrollLimit(1).build();
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    assertThat(verifier.isAlwaysTrue(ast).status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
  }

  @Test
  public void isAlwaysTrue_inconclusive_containsPotentialCounterexample() throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile("request.matches('^[a-z]+$') == true").getAst();

    CelVerificationResult result = UNCHECKED_VERIFIER.isAlwaysTrue(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
    assertThat(result.message())
        .containsMatch("Potential counterexample input:\\n\\s*request = .*");
  }

  @Test
  public void isAlwaysTrue_largeNullIntWrapperMap_returnsVerified() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile(
                "TestAllTypes{map_string_int64_wrapper: {"
                    + IntStream.range(0, 21)
                        .mapToObj(i -> "'" + i + "': null")
                        .collect(joining(", "))
                    + "}}.map_string_int64_wrapper == {}")
            .getAst();

    assertExact(VERIFIER.isAlwaysTrue(ast), VerificationStatus.VERIFIED);
  }

  @Test
  public void isSatisfiable_mapStructNullPruneBail_returnsInconclusive() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile(
                "TestAllTypes{map_string_struct: {"
                    + IntStream.range(0, 21)
                        .mapToObj(i -> "'" + i + "': dyn(null)")
                        .collect(joining(", "))
                    + "}}.map_string_struct == {}")
            .getAst();

    assertInconclusive(
        UNCHECKED_VERIFIER.isSatisfiable(ast),
        /* candidate= */ "a satisfying input",
        /* expectedSources= */ "converting values to JSON");
  }

  private enum EquivalenceInconclusiveTestCase {
    OPTIONAL_OR_VALUE_OF_TRUNCATED_RECEIVER(
        "size(int_list) > 5 ? int_list.map(n, optional.none())[0].orValue(1) : 0",
        "size(int_list) > 5 ? int_list.map(n, optional.none())[0].orValue(2) : 0"),
    // A list or map typed dyn holding NaN (e.g. `[NaN]`) differs from itself, so these do diverge,
    // but lists and maps typed dyn on both sides compare approximately.
    DYN_NAN_INPUT_AND_LITERAL("dyn_var != dyn_var ? 0.0 / 0.0 : dyn_var", "dyn_var"),
    DYN_INDEXED_NAN_AND_LITERAL("dyn_var[0] != dyn_var[0] ? 0.0 / 0.0 : dyn_var[0]", "dyn_var[0]"),
    DYN_OPTIONAL_NAN_AND_LITERAL(
        "dyn_var.value() != dyn_var.value() ? 0.0 / 0.0 : dyn_var.value()", "dyn_var.value()"),
    ANY_NAN_FIELD_AND_LITERAL(
        "test_all_types.single_any != test_all_types.single_any"
            + " ? 0.0 / 0.0 : test_all_types.single_any",
        "test_all_types.single_any"),
    // The lists nested in literals are compared element-wise up to the unroll limit.
    NESTED_LIST_VARIABLE_EQUALITY(
        "[int_list] == [int_list_2] ? int_list == int_list_2 : true", "true"),
    MASKED_BY_BMC(
        "int_list == [1, 2, 3, 4, 5, 6] ? int_list.all(x, x > 0) : true",
        "int_list == [1, 2, 3, 4, 5, 6] ? (int_list.all(x, x > 0) || size(int_list) == 6) : true"),
    APPROXIMATION_DIVERGENCE("request.matches('a') == true", "request.matches('a') == false"),
    TIMESTAMP_STRING_CONVERSION_NOT_BOUNDED_BY_WHOLE_SECONDS(
        "timestamp(string_var) <= timestamp(253402300799)",
        "timestamp(string_var) == timestamp(string_var)"),
    IDENTITY_ERASURE_INCONGRUENCE(
        "size(int_list) == 6 && size(int_list_2) == 6 ? (int_list.map(x, x + 1) + [1]) : [1]",
        "size(int_list) == 6 && size(int_list_2) == 6 ? (int_list_2.map(x, x + 1) + [1]) : [1]"),
    TRUNCATION_DIVERGENCE_DIFFERENT_CONSTANTS(
        "size(int_list) == 6 ? int_list.map(x, x + 1) : [1]",
        "size(int_list) == 6 ? int_list.map(x, x + 2) : [1]"),
    TRUNCATION_DIVERGENCE_DIFFERENT_VARIABLES(
        "size(int_list) == 6 && size(int_list_2) == 6 ? size(int_list.filter(x, x > 2)) : 0",
        "size(int_list) == 6 && size(int_list_2) == 6 ? size(int_list_2.filter(y, y > 2)) : 0"),
    TRUNCATION_DIVERGENCE_DIFFERENT_UINTS(
        "size(int_list) == 6 ? int_list.map(x, 1u) : [1u]",
        "size(int_list) == 6 ? int_list.map(x, 2u) : [1u]"),
    TRUNCATION_DIVERGENCE_DIFFERENT_DOUBLES(
        "size(int_list) == 6 ? int_list.map(x, 1.0) : [1.0]",
        "size(int_list) == 6 ? int_list.map(x, 2.0) : [1.0]"),
    TRUNCATION_DIVERGENCE_DIFFERENT_BYTES(
        "size(int_list) == 6 ? int_list.map(x, b'a') : [b'a']",
        "size(int_list) == 6 ? int_list.map(x, b'b') : [b'a']"),
    TIMESTAMP_MATH_ADD_DUR_TS("timestamp(100) + duration('100s')", "timestamp(200)"),
    TIMESTAMP_MATH_ADD_TS_DUR("duration('100s') + timestamp(100)", "timestamp(200)"),
    TIMESTAMP_MATH_SUBTRACT_DUR("timestamp(900000) - duration('100s')", "timestamp(899900)"),
    DURATION_MATH_ADD_DUR_DUR("duration('100s') + duration('200s')", "duration('300s')"),
    DURATION_MATH_SUBTRACT_DUR_DUR("duration('300s') - duration('100s')", "duration('200s')"),
    DURATION_MATH_ASSOCIATIVITY(
        "(duration('10s') + duration('20s')) + duration('30s')",
        "duration('10s') + (duration('20s') + duration('30s'))"),
    TIMESTAMP_DURATION_MATH_ASSOCIATIVITY(
        "(timestamp(10) + duration('20s')) + duration('30s')",
        "timestamp(10) + (duration('20s') + duration('30s'))"),
    MAP_SIZE_BOUND_DIVERGENCE("size(int_list.map(x, x)) <= 5", "size(int_list.map(x, x)) <= 6"),
    TRUNCATED_EQUALITY_DIFFERENT_CONSTANT_OPERANDS(
        "size(int_list.map(x, x)) == 6", "size(int_list.map(x, x)) == 7"),
    LITERAL_RANGE_TRUNCATED_ELEMENT_DIFFERENT_RESULTS(
        "[int_list.map(x, x)].all(l, size(l) <= 5)", "[int_list.map(x, x)].all(l, size(l) <= 6)"),
    LITERAL_RANGE_DIFFERENT_TRUNCATED_ELEMENTS(
        "[int_list.transformList(i, v, i < 5 ? v : 1 / 0)].exists(l, true)",
        "[int_list.transformList(i, v, v)].exists(l, true)"),
    CHAINED_MAP_ALL_INDEX_BOUND_DIVERGENCE(
        "int_list.map(x, x).all(i, v, i < 5)", "int_list.map(x, x).all(i, v, i >= 0)"),
    EXISTS_ONE_EQUALITY_MASKING_DIVERGENCE(
        "int_list.exists_one(x, x > 0) == (size(int_list) <= 5)", "int_list.exists_one(x, x > 0)"),
    ALL_GUARDED_OUTER_EQUALITY_DIVERGENCE(
        "int_list.all(x, x > 0) && (int_list.all(x, x > 0) == (size(int_list) <= 5))",
        "int_list.all(x, x > 0)"),
    CONDITIONAL_ON_TRUNCATED_ALL_DIVERGENCE(
        "int_list.all(i, v, i < 5) ? 100 : 200", "int_list.all(i, v, i < 5) ? 100 : 999"),
    STRUCT_DIFFERENT_DEFAULT_FIELDS_WITH_TRUNCATED_VALUE(
        "TestAllTypes{single_int64: int_list.all(i, v, i < 5) ? 0 : 1}",
        "TestAllTypes{single_sint64: int_list.all(i, v, i < 5) ? 0 : 1}"),
    DYN_RANGE_DIFFERENT_COMPREHENSIONS("dyn_var.all(e, e > 0)", "dyn_var.all(e, e < 0)"),
    CHAINED_MAP_ALL_TRUE("int_list.map(x, 1).all(v, v == 1)", "true"),
    UNMODELED_MESSAGE_DISTINCT_ABSENT_FIELDS(
        "(!has(dyn_var.unknown_a) && !has(dyn_var.unknown_b)) ? (dyn_var.unknown_a == 0) : false",
        "(!has(dyn_var.unknown_a) && !has(dyn_var.unknown_b)) ? (dyn_var.unknown_b == 0) : false"),
    ANY_OUT_OF_RANGE_DURATION_GET_MILLISECONDS(
        "(has(test_all_types.single_any) && test_all_types.single_any >"
            + " google.protobuf.Duration{seconds: 315576000000, nanos: 999999999}) ?"
            + " (duration(test_all_types.single_any).getMilliseconds() =="
            + " duration(test_all_types.single_any).getMilliseconds()) : false",
        "has(test_all_types.single_any) && test_all_types.single_any >"
            + " google.protobuf.Duration{seconds: 315576000000, nanos: 999999999}"),
    ANY_OUT_OF_RANGE_TIMESTAMP_GET_FULL_YEAR(
        "(has(test_all_types.single_any) && test_all_types.single_any >"
            + " google.protobuf.Timestamp{seconds: 253402300799, nanos: 999999999}) ?"
            + " (timestamp(test_all_types.single_any).getFullYear() =="
            + " timestamp(test_all_types.single_any).getFullYear()) : false",
        "has(test_all_types.single_any) && test_all_types.single_any >"
            + " google.protobuf.Timestamp{seconds: 253402300799, nanos: 999999999}");

    private final String exprA;
    private final String exprB;

    private EquivalenceInconclusiveTestCase(String exprA, String exprB) {
      this.exprA = exprA;
      this.exprB = exprB;
    }
  }

  @Test
  public void verifyEquivalence_dynComprehensionRange_listedAsApproximationSource()
      throws Exception {
    CelAbstractSyntaxTree astA = CEL.compile("dyn_var.all(e, e > 0)").getAst();
    CelAbstractSyntaxTree astB = CEL.compile("dyn_var.all(e, e < 0)").getAst();

    CelVerificationResult result = UNCHECKED_VERIFIER.verifyEquivalence(astA, astB);

    assertThat(result.reason())
        .isEqualTo(
            "Inconclusive: a divergence may exist, but it depends on what the verifier doesn't"
                + " model exactly: comprehensions over `dyn` values.");
  }

  @Test
  public void verifyEquivalence_unknownResults_listedAsApproximationSource() throws Exception {
    CelAbstractSyntaxTree astA = CEL.compile("unknown_var * 1").getAst();
    CelAbstractSyntaxTree astB = CEL.compile("unknown_var + 0").getAst();
    CelVerifier verifier =
        CelVerifierFactory.newVerifier(CEL).addUnknownIdentifier("unknown_var").build();

    CelVerificationResult result = verifier.verifyEquivalence(astA, astB);

    assertThat(result.reason())
        .isEqualTo(
            "Inconclusive: a divergence may exist, but it depends on what the verifier doesn't"
                + " model exactly: unknown results, which are compared only by their origin.");
  }

  @Test
  public void verifyEquivalence_inconclusive(
      @TestParameter EquivalenceInconclusiveTestCase testCase) throws Exception {
    CelAbstractSyntaxTree astA = CEL.compile(testCase.exprA).getAst();
    CelAbstractSyntaxTree astB = CEL.compile(testCase.exprB).getAst();

    CelVerificationResult result = UNCHECKED_VERIFIER.verifyEquivalence(astA, astB);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
  }

  private enum EquivalenceTestCase {
    DYN_OPTIONAL_JSON_NAN_AND_LITERAL(
        "google.protobuf.Value{?number_value: dyn_var} != google.protobuf.Value{?number_value:"
            + " dyn_var} ? 0.0 / 0.0 : google.protobuf.Value{?number_value: dyn_var}",
        "google.protobuf.Value{?number_value: dyn_var}"),
    OPTIONAL_OR_VALUE_OF_NON_OPTIONAL("dyn(1).orValue(int('123'))", "1 / 0"),
    STRUCT_UNSET_TIMESTAMP_DEFAULT("TestAllTypes{}.single_timestamp", "timestamp(0)"),
    // Both are errors.
    STRUCT_UNSET_ANY_DEFAULT("TestAllTypes{}.single_any == null", "1 / 0 == 1"),
    TRUNCATION_STRICT_PROPAGATION_EQUIVALENT(
        "size(int_list) == 6 ? size(int_list.filter(x, x > 2)) : 0",
        "size(int_list) == 6 ? size(int_list.filter(y, y > 2)) : 0"),
    TRUNCATION_EQUIVALENT(
        "int_list == [1, 2, 3, 4, 5, 6] ? int_list.all(x, x > 0) : true",
        "int_list == [1, 2, 3, 4, 5, 6] ? int_list.all(y, y > 0) : true"),
    DE_MORGANS_LAW("!(a && b)", "!a || !b"),
    CONSTANT_FOLDING("x > 5 + 5", "x > 10"),
    STRING_COMPARISON("role == \"admin\"", "\"admin\" == role"),
    FLATTENED_SELECT(
        "test_all_types.single_string == \"admin\"", "\"admin\" == test_all_types.single_string"),
    MACRO_EXISTS_EQUIVALENT("[1, 2, 3].exists(x, x > 0)", "[1, 2, 3].exists(y, y > 0)"),
    IN_LIST_EQUIVALENT("2 in [1, 2, 3]", "2 in [1, 2, 3] || false"),
    MACRO_ALL_EQUIVALENT("[1, 2, 3].all(x, x > 0)", "1 > 0 && 2 > 0 && 3 > 0"),
    MACRO_EXISTS_ONE_EQUIVALENT(
        "[1, 2, 3].exists_one(x, x == 2)",
        "(1 == 2 ? 1 : 0) + (2 == 2 ? 1 : 0) + (3 == 2 ? 1 : 0) == 1"),
    TIMESTAMP_CONVERSION_OVERFLOW_EQUIVALENCE(
        "timestamp(x) <= timestamp(253402300799)", "timestamp(x) == timestamp(x)"),
    TIMESTAMP_STRING_CONVERSION_OVERFLOW_EQUIVALENCE(
        "timestamp(string_var) <= google.protobuf.Timestamp{seconds: 253402300799, nanos:"
            + " 999999999}",
        "timestamp(string_var) == timestamp(string_var)"),
    TIMESTAMP_MATH_SUBTRACT_TS(
        "timestamp(900000) - timestamp(100)", "timestamp(899900) - timestamp(0)"),
    TIMESTAMP_MATH_COMMUTATIVITY(
        "duration('10s') + timestamp(50)", "timestamp(50) + duration('10s')"),
    DURATION_MATH_COMMUTATIVITY(
        "duration('10s') + duration('20s')", "duration('20s') + duration('10s')"),
    MACRO_MAP_EQUIVALENT("{1: true, 2: true, 3: true}.all(k, k > 0)", "1 > 0 && 2 > 0 && 3 > 0"),
    MACRO_BIND_EQUIVALENT("cel.bind(x, 10, x > 0)", "10 > 0"),
    NESTED_MACRO(
        "[1, 2].all(x, [3, 4].exists(y, x < y))", "[1, 2].all(a, [3, 4].exists(b, a < b))"),
    NESTED_MACRO_SHADOWING(
        "[1, 2].all(x, [3, 4].exists(x, x > 0))", "[1, 2].all(y, [3, 4].exists(z, z > 0))"),
    CONSTANTS_UINT("u > 5u + 5u", "u > 10u"),
    CONSTANTS_DOUBLE("d > 5.5 + 5.5", "d > 11.0"),
    IEEE_754_ZERO_EQUALITY("0.0 == -0.0", "true"),
    IEEE_754_NAN_INEQUALITY("0.0/0.0 == 0.0/0.0", "false"),
    IEEE_754_INFINITY_EQUALITY("1.0/0.0 == 1.0/0.0", "true"),
    IEEE_754_INFINITY_INEQUALITY("-1.0/0.0 == 1.0/0.0", "false"),
    IEEE_754_OVERFLOW_INFINITY("1e300 * 1e300 == 1.0/0.0", "true"),
    CROSS_TYPE_NUMERIC_EQUALITY_INT_DOUBLE("request == 1.0", "request == 1"),
    CROSS_TYPE_NUMERIC_EQUALITY_UINT_DOUBLE("request == 1u", "request == 1.0"),
    CROSS_TYPE_NUMERIC_EQUALITY_INT_UINT("request == 1", "request == 1u"),
    CROSS_TYPE_NUMERIC_NAN_LESS_INT("x < (0.0 / 0.0)", "false"),
    CROSS_TYPE_NUMERIC_NAN_LESS_UINT("u < (0.0 / 0.0)", "false"),
    CROSS_TYPE_NUMERIC_NAN_GREATER_INT("x > (0.0 / 0.0)", "false"),
    CROSS_TYPE_NUMERIC_NAN_GREATER_UINT("u > (0.0 / 0.0)", "false"),
    CROSS_TYPE_NUMERIC_POS_INF_GREATER_INT("(1.0 / 0.0) > x", "true"),
    CROSS_TYPE_NUMERIC_POS_INF_LESS_INT("x < (1.0 / 0.0)", "true"),
    CROSS_TYPE_NUMERIC_NEG_INF_GREATER_INT("x > (-1.0 / 0.0)", "true"),
    CROSS_TYPE_NUMERIC_NEG_INF_LESS_INT("(-1.0 / 0.0) < x", "true"),
    STATIC_DOUBLE_EQUALITY("d + 1.0 == d + 1.0", "d == d"),
    MAP_FIELD_SELECT("string_int_map.my_field > 0", "string_int_map['my_field'] > 0"),
    HETEROGENEOUS_LIST_SIZES_SAFE_FALSE("!([1, 2] == [1, 2, 3])", "true"),
    HETEROGENEOUS_LIST_SIZES_SAFE_FALSE_REVERSE("!([1, 2, 3] == [1, 2])", "true"),
    TRANSITIVE_AST_BINDING_LIST_UNROLLING("cel.bind(x, [1], cel.bind(y, x, y == [1]))", "true"),
    DYNAMIC_VS_STRING_SAFE_BYPASS("request == 'admin' || request != 'admin'", "true"),
    DYNAMIC_MAP_VS_HETEROGENEOUS_LITERAL(
        "request == {'a': 1.0, 'b': 'string'} || request != {'a': 1.0, 'b': 'string'}", "true"),
    DEEP_TRANSITIVE_BIND_NUMERIC("cel.bind(x, 1, cel.bind(y, x, cel.bind(z, y, z))) == 1", "true"),
    DEEP_TRANSITIVE_BIND_COLLECTION("cel.bind(x, [1], cel.bind(y, x, y == [1]))", "true"),
    MACRO_ITER_VAR_SHADOWING_SAFETY("cel.bind(i, 1.0, [1, 2, 3].all(i, i > 0))", "true"),
    MACRO_STRUCTURAL_EQUIVALENCE_PRESERVED(
        "request.auth.claims.groups.all(g, g == 'admin')",
        "request.auth.claims.groups.all(x, x == 'admin')"),

    CONSTANTS_BYTES("by == b\"abc\"", "b\"abc\" == by"),
    STRING_CONCATENATION("\"abc\" + \"def\"", "\"abcdef\""),
    COMPLEX_MESSAGE(
        "test_all_types.single_int32 == 10 && test_all_types.single_int64 > 5",
        "10 == test_all_types.single_int32 && 5 < test_all_types.single_int64"),
    OPTIONAL("optional.of(x).hasValue()", "optional.of(x).hasValue() && true"),
    OPTIONAL_OR_VALUE_EQUIVALENCE("optional.of(x).orValue(y)", "x"),
    OPTIONAL_OR_VALUE_FALLBACK_EQUIVALENCE("optional.none().orValue(y)", "y"),
    OPTIONAL_OR_EQUIVALENCE("optional.of(x).or(optional.of(y))", "optional.of(x)"),
    OPTIONAL_OR_FALLBACK_EQUIVALENCE("optional.none().or(optional.of(y))", "optional.of(y)"),
    OPTIONAL_VALUE_EQUIVALENCE("optional.of(x).value()", "x"),
    OPTIONAL_HAS_VALUE_EQUIVALENCE("optional.of(x).hasValue()", "true"),
    OPTIONAL_NONE_HAS_VALUE_EQUIVALENCE("optional.none().hasValue()", "false"),
    OPTIONAL_OF_NON_ZERO_VALUE_ARITHMETIC_EQUIVALENCE(
        "[optional.ofNonZeroValue(1 + 2 + 3)]", "[optional.of(6)]"),
    OPTIONAL_EQUAL_TO_LITERAL(
        "opt_var == optional.of(1) ? opt_var : optional.of(1)", "optional.of(1)"),
    OPTIONAL_OF_NON_ZERO_VALUE_INT_ZERO_EQUIVALENCE(
        "optional.ofNonZeroValue(0)", "optional.none()"),
    OPTIONAL_OF_NON_ZERO_VALUE_INT_NON_ZERO_EQUIVALENCE(
        "optional.ofNonZeroValue(5)", "optional.of(5)"),
    OPTIONAL_OF_NON_ZERO_VALUE_STRING_EMPTY_EQUIVALENCE(
        "optional.ofNonZeroValue('')", "optional.none()"),
    OPTIONAL_OF_NON_ZERO_VALUE_STRING_NON_EMPTY_EQUIVALENCE(
        "optional.ofNonZeroValue('hi')", "optional.of('hi')"),
    OPTIONAL_OF_NON_ZERO_VALUE_BOOL_FALSE_EQUIVALENCE(
        "optional.ofNonZeroValue(false)", "optional.none()"),
    OPTIONAL_OF_NON_ZERO_VALUE_BOOL_TRUE_EQUIVALENCE(
        "optional.ofNonZeroValue(true)", "optional.of(true)"),
    OPTIONAL_OF_NON_ZERO_VALUE_DOUBLE_ZERO_EQUIVALENCE(
        "optional.ofNonZeroValue(0.0)", "optional.none()"),
    OPTIONAL_OF_NON_ZERO_VALUE_UINT_ZERO_EQUIVALENCE(
        "optional.ofNonZeroValue(0u)", "optional.none()"),
    OPTIONAL_OF_NON_ZERO_VALUE_LIST_EMPTY_EQUIVALENCE(
        "optional.ofNonZeroValue([])", "optional.none()"),
    OPTIONAL_OF_NON_ZERO_VALUE_MAP_EMPTY_EQUIVALENCE(
        "optional.ofNonZeroValue({})", "optional.none()"),
    OPTIONAL_OF_NON_ZERO_VALUE_BYTES_EMPTY_EQUIVALENCE(
        "optional.ofNonZeroValue(b'')", "optional.none()"),
    OPTIONAL_OF_NON_ZERO_VALUE_NULL_EQUIVALENCE("optional.ofNonZeroValue(null)", "optional.none()"),
    FUNCTIONS("size(\"abc\") == size(role)", "size(role) == size(\"abc\")"),
    NOT_EQUALS("x != y", "!(x == y)"),
    LESS("x < y", "y > x"),
    LESS_EQUALS("x <= y", "y >= x"),
    GREATER("x > y", "y < x"),
    GREATER_EQUALS("x >= y", "y <= x"),
    ADD("x + y", "y + x"),
    SUBTRACT("x - y == 5", "5 == x - y"),
    NESTED_SYMBOLIC_LIST_EXTENSIONALITY(
        "size(nested_list) >= 2 && nested_list[0] == nested_list[1] ? [nested_list[0]] =="
            + " [nested_list[1]] : true",
        "true"),
    NESTED_DYNAMIC_MAP_LOOKUP_EXTENSIONALITY(
        "has(dyn_map.a) && type(dyn_map.a) == map && has(dyn_map.a.b) && has(dyn_map.c)"
            + " && type(dyn_map.c) == map && has(dyn_map.c.d) && dyn_map.a.b == dyn_map.c.d"
            + " ? [dyn_map.a.b] == [dyn_map.c.d] : true",
        "true"),
    MULTIPLY("x * y", "y * x"),
    DIVIDE("x / y == 5", "5 == x / y"),
    MODULO("x % y == 5", "5 == x % y"),
    NEGATE("-x == 5", "5 == -x"),
    NEGATE_DOUBLE("-d == 5.0", "5.0 == -d"),
    PRESENCE_TEST("has(test_all_types.single_int32)", "has(test_all_types.single_int32) && true"),
    PRESENCE_TEST_MAP("has(request.headers)", "has(request.headers) && true"),
    PRESENCE_TEST_LIST(
        "has(test_all_types.repeated_int32)", "has(test_all_types.repeated_int32) && true"),
    INVARIANT_LIST_CONTAINS("x in [x, y]", "[x, y][0] == x || [x, y][1] == x"),
    PRESENCE_TEST_TERNARY(
        "has(test_all_types.single_int32) ? test_all_types.single_int32 : 0",
        "has(test_all_types.single_int32) ? test_all_types.single_int32 : 0 * 1"),
    STRUCT_EQUALITY(
        "TestAllTypes{single_int32: 1, single_string: \"abc\"} == TestAllTypes{single_string:"
            + " \"abc\", single_int32: 1}",
        "true"),
    STRUCT_DEEPLY_NESTED_CONTAINER_EQUALITY(
        "TestAllTypes{  single_struct: {'nested_struct': {'map': [1, 2]}}} == TestAllTypes{ "
            + " single_struct: {'nested_struct': {'map': [1, 2]}}}",
        "true"),
    STRUCT_EMPTY_MESSAGE_EQUALITY(
        "TestAllTypes{standalone_message: TestAllTypes.NestedMessage{bb: 1}} =="
            + " TestAllTypes{standalone_message: TestAllTypes.NestedMessage{bb: 1}}",
        "true"),
    STRUCT_INEQUALITY("TestAllTypes{single_int32: 1} != TestAllTypes{single_int32: 2}", "true"),
    STRUCT_FIELD_DEFAULT_PRIMITIVE_INT(
        "test_all_types.single_int32",
        "has(test_all_types.single_int32) ? test_all_types.single_int32 : 0"),
    STRUCT_FIELD_DEFAULT_PRIMITIVE_STRING(
        "test_all_types.single_string",
        "has(test_all_types.single_string) ? test_all_types.single_string : \"\""),
    STRUCT_FIELD_DEFAULT_PRIMITIVE_BOOL(
        "test_all_types.single_bool",
        "has(test_all_types.single_bool) ? test_all_types.single_bool : false"),
    STRUCT_FIELD_DEFAULT_PRIMITIVE_BYTES(
        "test_all_types.single_bytes",
        "has(test_all_types.single_bytes) ? test_all_types.single_bytes : b\"\""),
    STRUCT_FIELD_DEFAULT_PRIMITIVE_DOUBLE(
        "test_all_types.single_double",
        "has(test_all_types.single_double) ? test_all_types.single_double : 0.0"),
    STRUCT_FIELD_DEFAULT_PRIMITIVE_UINT(
        "test_all_types.single_uint32",
        "has(test_all_types.single_uint32) ? test_all_types.single_uint32 : 0u"),
    STRUCT_FIELD_DEFAULT_LIST(
        "test_all_types.repeated_int32",
        "has(test_all_types.repeated_int32) ? test_all_types.repeated_int32 : []"),
    STRUCT_FIELD_DEFAULT_MAP(
        "test_all_types.map_int32_int32",
        "has(test_all_types.map_int32_int32) ? test_all_types.map_int32_int32 : {}"),
    STRUCT_FIELD_DEFAULT_NESTED_PRIMITIVE("TestAllTypes{}.standalone_message.bb", "0"),
    MAP_LITERALS("{'a': 1, 'b': 2} == {'b': 2, 'a': 1}", "true"),
    MAP_LITERALS_IN_OTHER_KEY_ORDER("{'a': 1, 'b': 2}", "{'b': 2, 'a': 1}"),
    NESTED_MAPS_IN_OTHER_KEY_ORDERS("[{'a': 1, 'b': 2}]", "[{'b': 2, 'a': 1}]"),
    MAP_OF_MAPS_IN_OTHER_KEY_ORDERS("{'k': {'a': 1, 'b': 2}}", "{'k': {'b': 2, 'a': 1}}"),
    OPTIONAL_MAP_IN_OTHER_KEY_ORDER(
        "optional.of({'a': 1, 'b': 2})", "optional.of({'b': 2, 'a': 1})"),
    MESSAGES_HOLDING_MAPS_IN_OTHER_KEY_ORDERS(
        "TestAllTypes{map_string_string: {'a': 'x', 'b': 'y'}}",
        "TestAllTypes{map_string_string: {'b': 'y', 'a': 'x'}}"),
    LIST_HOLDING_EQUAL_SYMBOLIC_MAPS_SAME_KEY_ORDER(
        "x == 1 ? [{'a': x}] : []", "x == 1 ? [{'a': 1}] : []"),
    MAP_INDEX_AND_IN("{'a': 1}['a'] == 1 && 'a' in {'a': 1} && !('b' in {'a': 1})", "true"),
    MACRO_MAP_VARIABLE_EQUIVALENCE(
        "{x: y, a: b}.all(i, i == x || i == a)", "{x: y, a: b}.all(j, j == x || j == a)"),
    STRUCT_PROTO3_DEFAULT_EQUALITY("TestAllTypes{single_int32: 0} == TestAllTypes{}", "true"),
    STRUCT_DEFAULT_FALLBACK_EQUALITY(
        "TestAllTypes{}.standalone_message == TestAllTypes.NestedMessage{}", "true"),
    DYNAMIC_OPERATOR_OVERLOAD("dyn(1) < 2 || dyn(1) >= 2", "dyn(1) < 2 || dyn(1) >= 2"),
    DYNAMIC_MAP_SELECT("dyn({'a': 1}).a == 1", "dyn({'a': 1}).a == 1"),
    DYNAMIC_MESSAGE_SELECT(
        "dyn(TestAllTypes{single_int32: 1}).single_int32 == 1",
        "dyn(TestAllTypes{single_int32: 1}).single_int32 == 1"),
    DYNAMIC_SELECT_TEST_ONLY(
        "has(dyn({'a': 1}).a) && has(dyn(TestAllTypes{single_int32: 1}).single_int32)",
        "has(dyn({'a': 1}).a) && has(dyn(TestAllTypes{single_int32: 1}).single_int32)"),
    DYNAMIC_INDEXING_TYPE_MISMATCH(
        "type(request) == type(1) && request[1] == 1 && request[2] == 2",
        "type(request) == type(1) && 1 / 0 == 1 && request[2] == 2"),
    OPTIONAL_PRUNE_LIST_LITERAL("[1, ?optional.of(3)]", "[1,3]"),
    OPTIONAL_PRUNE_LIST_NONE("[?optional.none(), ?opt_var]", "[?opt_var]"),
    OPTIONAL_PRUNE_MAP_NONE("{?1: optional.none()}", "{}"),
    OPTIONAL_PRUNE_STRUCT_LIST(
        "TestAllTypes{?repeated_int32: optional.of([1, 2])}",
        "cel.expr.conformance.proto3.TestAllTypes{repeated_int32: [1, 2]}"),
    OPTIONAL_PRUNE_LIST_EQUALITY("[?optional.none(), 1] == [1]", "true"),
    OPTIONAL_PRUNE_LIST_COMPREHENSION("[1, ?optional.none()].all(x, x > 0)", "true"),
    MAP_COMPREHENSION(
        "{'a': 1, 'b': 2}.exists(k, k == 'a')", "{'a': 1, 'b': 2}.exists(k, k == 'a')"),
    OPTIONAL_FIELD_SELECTION_HAS_EQUIVALENCE(
        "dyn_map.?field.orValue('default')", "has(dyn_map.field) ? dyn_map.field : 'default'"),
    OPTIONAL_FIELD_SELECTION_MACRO_EQUIVALENCE(
        "dyn_map.?field.hasValue() ? dyn_map.?field.value() : 'default'",
        "has(dyn_map.field) ? dyn_map.field : 'default'"),
    OPTIONAL_FIELD_SELECTION_CHAINED("{\"a\": {\"b\": 42}}.?a.?b", "optional.of(42)"),
    OPTIONAL_INDEX_LIST_PRESENT("[1, 2, 3][?0]", "optional.of(1)"),
    OPTIONAL_INDEX_LIST_MISSING("[1, 2, 3][?5]", "optional.none()"),
    OPTIONAL_INDEX_MAP_MISSING("{'a': 1}[?'missing_key']", "optional.none()"),
    OPTIONAL_FIELD_SELECTION_PROTO3_PRIMITIVE_ZERO(
        "TestAllTypes{single_int32: 0}.?single_int32", "optional.none()"),
    OPTIONAL_FIELD_SELECTION_PROTO3_PRIMITIVE_NONZERO(
        "TestAllTypes{single_int32: 5}.?single_int32", "optional.of(5)"),
    OPTIONAL_FIELD_SELECTION_PROTO3_MESSAGE_EMPTY(
        "TestAllTypes{}.?standalone_message", "optional.none()"),
    OPTIONAL_FIELD_SELECTION_PROTO3_MESSAGE_PRESENT(
        "TestAllTypes{standalone_message:"
            + " TestAllTypes.NestedMessage{}}.?standalone_message.hasValue()",
        "true"),
    OPTIONAL_FIELD_SELECTION_PROTO3_WRAPPER_NULL(
        "TestAllTypes{}.?single_int64_wrapper", "optional.none()"),
    OPTIONAL_FIELD_SELECTION_PROTO3_WRAPPER_EXPLICIT_NULL(
        "TestAllTypes{single_int64_wrapper: null}.?single_int64_wrapper", "optional.none()"),
    OPTIONAL_FIELD_SELECTION_PROTO3_WRAPPER_OPTIONAL_NONE(
        "TestAllTypes{?single_int64_wrapper: optional.none()}.?single_int64_wrapper",
        "optional.none()"),
    OPTIONAL_FIELD_SELECTION_PROTO3_WRAPPER_PRESENT(
        "TestAllTypes{single_int64_wrapper: 42}.?single_int64_wrapper", "optional.of(42)"),
    OPTIONAL_FIELD_SELECTION_DYNAMIC_MISS(
        "dyn_map == {'a': 1} ? dyn_map.?b : optional.none()", "optional.none()"),
    OPTIONAL_FIELD_SELECTION_TYPE_GUARDING(
        "type(dyn_var) == map ? dyn_var.?key == optional.none() || dyn_var.?key.hasValue() : true",
        "true"),
    OPTIONAL_FIELD_SELECTION_MAP_COMPREHENSION(
        "{'a': 1, 'b': 2}.transformMap(k, v, v > 1, v).?b", "optional.of(2)"),
    OPTIONAL_FIELD_SELECTION_BINDER("cel.bind(m, {'a': 1}, m.?a)", "optional.of(1)"),
    // Selecting from or indexing an optional does so optionally.
    OPTIONAL_CHAINING_SELECT(
        "optional.of({'c': {'index': 'goodbye'}}).c.index", "optional.of('goodbye')"),
    OPTIONAL_CHAINING_SELECT_MISSING("optional.of({'c': {}}).c.missing", "optional.none()"),
    OPTIONAL_CHAINING_SELECT_NONE("optional.none().c", "optional.none()"),
    OPTIONAL_CHAINING_SELECT_OPTIONAL_VALUE(
        "optional.of({'a': optional.of(1)}).a", "optional.of(optional.of(1))"),
    OPTIONAL_CHAINING_HAS_PRESENT("has(optional.of({'c': 1}).c)", "true"),
    OPTIONAL_CHAINING_HAS_ABSENT("has(optional.of({'c': 1}).d)", "false"),
    OPTIONAL_CHAINING_HAS_NONE("has(optional.none().c)", "false"),
    OPTIONAL_CHAINING_SELECT_PROTO3_ZERO(
        "optional.of(TestAllTypes{single_int64: 0}).single_int64", "optional.none()"),
    OPTIONAL_CHAINING_SELECT_UNSET_WRAPPER(
        "optional.of(TestAllTypes{}).single_int64_wrapper", "optional.none()"),
    OPTIONAL_CHAINING_INDEX("optional.of(['list-value'])[0]", "optional.of('list-value')"),
    OPTIONAL_CHAINING_INDEX_MISSING("optional.of({'c': {}}).c['missing']", "optional.none()"),
    OPTIONAL_CHAINING_INDEX_NONE("optional.none()[0]", "optional.none()"),
    OPTIONAL_CHAINING_INDEX_DYN("dyn(optional.of([1]))[0]", "optional.of(1)"),
    OPTIONAL_INDEX_DYN_OPTIONAL("dyn(optional.of([1]))[?0]", "optional.of(1)"),
    OPTIONAL_SELECT_THEN_INDEX(
        "optional.of(TestAllTypes{repeated_string: ['foo']}).?repeated_string[0]",
        "optional.of('foo')"),
    OPTIONAL_CHAINING_DYN(
        "dyn_var == optional.of({'a': ['x']}) ? dyn_var.a[0] : optional.of('x')",
        "optional.of('x')"),
    OPTIONAL_CHAINING_DYN_NONE(
        "request == optional.none() ? request.l : optional.none()", "optional.none()"),
    JSON_VALUE_BOOL("google.protobuf.Value{bool_value: true}", "true"),
    JSON_VALUE_NUMBER("google.protobuf.Value{number_value: 1.0}", "1.0"),
    JSON_VALUE_NULL("google.protobuf.Value{null_value: 0}", "null"),
    JSON_VALUE_EMPTY("google.protobuf.Value{}", "null"),
    JSON_LIST_VALUE_EMPTY("google.protobuf.ListValue{}", "[]"),
    JSON_STRUCT_EMPTY("google.protobuf.Struct{}", "{}"),
    JSON_LIST_VALUE("google.protobuf.ListValue{values: [1, 2]}", "[1.0, 2.0]"),
    JSON_STRUCT("google.protobuf.Struct{fields: {'a': 1}}", "{'a': 1.0}"),
    JSON_STRUCT_MULTIPLE_FIELDS(
        "google.protobuf.Struct{fields: {'a': 1, 'b': 'hello'}}", "{'a': 1.0, 'b': 'hello'}"),
    JSON_STRUCT_EXPLICIT_VALUES(
        "google.protobuf.Struct{fields: {'a': google.protobuf.Value{number_value: 1.0}, 'b':"
            + " google.protobuf.Value{string_value: 'hello'}}}",
        "{'a': 1.0, 'b': 'hello'}"),
    JSON_STRUCT_OPTIONAL_ENTRIES(
        "google.protobuf.Struct{fields: {'a': 1, ?'b': optional.of(2), ?'c': optional.none()}}",
        "{'a': 1.0, 'b': 2.0}"),
    JSON_VALUE_CONSTANTS_IN_RANGE_AND_BYTES(
        "google.protobuf.ListValue{values: [0, 0u, 9007199254740991, -9007199254740991,"
            + " 9007199254740991u, b'foo', b'\\x80']}",
        "[0.0, 0.0, 9007199254740991.0, -9007199254740991.0, 9007199254740991.0, 'Zm9v', 'gA==']"),
    JSON_VALUE_CONSTANTS_OUT_OF_RANGE(
        "google.protobuf.ListValue{values: [9007199254740992, -9007199254740992,"
            + " -9223372036854775808, 9007199254740992u, 18446744073709551615u]}",
        "['9007199254740992', '-9007199254740992', '-9223372036854775808', '9007199254740992',"
            + " '18446744073709551615']"),
    JSON_WRAPPER_INT64_OUT_OF_RANGE(
        "TestAllTypes{single_value: google.protobuf.Int64Value{value:"
            + " 9223372036854775807}}.single_value",
        "'9223372036854775807'"),
    JSON_WRAPPER_UINT64_OUT_OF_RANGE(
        "TestAllTypes{single_value: google.protobuf.UInt64Value{value:"
            + " 18446744073709551615u}}.single_value",
        "'18446744073709551615'"),
    JSON_ANY_SCALARS_AND_CONTAINERS(
        "TestAllTypes{repeated_any: [9007199254740993, google.protobuf.FieldMask{paths: ['a']},"
            + " [9007199254740993, b'foo'], {'a': 1, 'b': 9007199254740993}]}.repeated_any",
        "[9007199254740993, google.protobuf.FieldMask{paths: ['a']}, ['9007199254740993', 'Zm9v'],"
            + " {'a': 1.0, 'b': '9007199254740993'}]"),
    JSON_CONVERTED_LIST_SELF(
        "TestAllTypes{list_value: int_list}", "TestAllTypes{list_value: int_list}"),
    JSON_CONVERTED_BYTES_SELF("TestAllTypes{single_value: by}", "TestAllTypes{single_value: by}"),
    JSON_VALUE_SYMBOLIC_ZERO_NO_NEGATIVE_ZERO(
        "x >= -1 && x <= 1 ? TestAllTypes{single_value: x}.single_value : 0.0",
        "x >= -1 && x <= 1 ? (x == 0 ? 0.0 : (x == 1 ? 1.0 : -1.0)) : 0.0"),
    JSON_DEEP_NESTING(
        "google.protobuf.ListValue{values: [google.protobuf.Struct{fields: {'a':"
            + " google.protobuf.Value{number_value: 1.0}}}]}",
        "[{'a': 1.0}]"),
    JSON_NUMBER_HETEROGENEOUS_EQUALITY("google.protobuf.Value{number_value: 1.0} == 1", "true"),
    JSON_VALUE_OPTIONAL_NONE("google.protobuf.Value{?string_value: optional.none()}", "null"),
    JSON_LIST_VALUE_OPTIONAL_NONE("google.protobuf.ListValue{?values: optional.none()}", "[]"),
    JSON_STRUCT_OPTIONAL_NONE("google.protobuf.Struct{?fields: optional.none()}", "{}"),
    JSON_VALUE_TYPE_REFLECTION("type(google.protobuf.Value{string_value: 'hi'}) == string", "true"),
    JSON_STRUCT_TYPE_REFLECTION("type(google.protobuf.Struct{fields: {'a': 1}}) == map", "true"),
    JSON_VAR_VALUE_EQUALITY("json_val == 'hi' || json_val != 'hi'", "true"),
    JSON_VAR_LIST_EQUALITY("json_list == [1, 2] || json_list != [1, 2]", "true"),
    JSON_VAR_MAP_EQUALITY("json_struct == {'a': 1} || json_struct != {'a': 1}", "true"),
    JSON_VALUE_OPTIONAL_NULL_VALUE_NONE(
        "google.protobuf.Value{?null_value: optional.none()}", "null"),
    JSON_VALUE_OPTIONAL_NULL_VALUE_OF("google.protobuf.Value{?null_value: optional.of(0)}", "null"),
    WRAPPER_INT64_VALUE("google.protobuf.Int64Value{value: 42}", "42"),
    WRAPPER_INT64_EMPTY("google.protobuf.Int64Value{}", "0"),
    WRAPPER_INT32_VALUE("google.protobuf.Int32Value{value: 42}", "42"),
    WRAPPER_INT32_EMPTY("google.protobuf.Int32Value{}", "0"),
    WRAPPER_UINT64_VALUE("google.protobuf.UInt64Value{value: 42u}", "42u"),
    WRAPPER_UINT64_EMPTY("google.protobuf.UInt64Value{}", "0u"),
    WRAPPER_UINT32_VALUE("google.protobuf.UInt32Value{value: 42u}", "42u"),
    WRAPPER_UINT32_EMPTY("google.protobuf.UInt32Value{}", "0u"),
    WRAPPER_DOUBLE_VALUE("google.protobuf.DoubleValue{value: 1.5}", "1.5"),
    WRAPPER_DOUBLE_EMPTY("google.protobuf.DoubleValue{}", "0.0"),
    WRAPPER_FLOAT_VALUE("google.protobuf.FloatValue{value: 1.5}", "1.5"),
    WRAPPER_FLOAT_EMPTY("google.protobuf.FloatValue{}", "0.0"),
    WRAPPER_BOOL_VALUE("google.protobuf.BoolValue{value: true}", "true"),
    WRAPPER_BOOL_EMPTY("google.protobuf.BoolValue{}", "false"),
    WRAPPER_STRING_VALUE("google.protobuf.StringValue{value: 'hello'}", "'hello'"),
    WRAPPER_STRING_EMPTY("google.protobuf.StringValue{}", "''"),
    WRAPPER_BYTES_VALUE("google.protobuf.BytesValue{value: b'abc'}", "b'abc'"),
    WRAPPER_BYTES_EMPTY("google.protobuf.BytesValue{}", "b''"),
    WRAPPER_INT64_OPTIONAL_NONE("google.protobuf.Int64Value{?value: optional.none()}", "0"),
    WRAPPER_INT64_OPTIONAL_OF("google.protobuf.Int64Value{?value: optional.of(7)}", "7"),
    WRAPPER_INT64_VARIABLE("google.protobuf.Int64Value{value: x}", "x"),
    WRAPPER_INT32_BOUNDED_VARIABLE(
        "x >= -2147483648 && x <= 2147483647 ? google.protobuf.Int32Value{value: x} == x : true",
        "true"),
    WRAPPER_UINT32_BOUNDED_VARIABLE(
        "u <= 4294967295u ? google.protobuf.UInt32Value{value: u} == u : true", "true"),
    WRAPPER_FLOAT_EXACT_MAX_VALUE(
        "google.protobuf.FloatValue{value: 3.4028234663852886e38}", "3.4028234663852886e38"),
    WRAPPER_FLOAT_EXACT_MIN_VALUE(
        "google.protobuf.FloatValue{value: -3.4028234663852886e38}", "-3.4028234663852886e38"),
    WRAPPER_FLOAT_PRECISION_LOSS_WIDENED(
        "google.protobuf.FloatValue{value: 0.1}", "0.10000000149011612"),
    WRAPPER_FLOAT_PRECISION_LOSS_NOT_EQUAL_ORIGINAL(
        "google.protobuf.FloatValue{value: 0.1} == 0.1", "false"),
    WRAPPER_FLOAT_NAN("d != d ? google.protobuf.FloatValue{value: d} : 0.0", "d != d ? d : 0.0"),
    DOUBLE_NAN_ARITHMETIC("d != d ? d + 1.0 : 0.0", "d != d ? d : 0.0"),
    DOUBLE_NAN_INPUT_AND_LITERAL("d != d ? d : 0.0", "d != d ? 0.0 / 0.0 : 0.0"),
    DOUBLE_NAN_IN_LIST("d != d ? [d] : []", "d != d ? [-d] : []"),
    WRAPPER_FLOAT_IDEMPOTENT_LITERAL(
        "google.protobuf.FloatValue{value: google.protobuf.FloatValue{value: 0.1}}",
        "google.protobuf.FloatValue{value: 0.1}"),
    WRAPPER_FLOAT_SYMBOLIC_EXACT_VALUE(
        "d == 1.5 ? google.protobuf.FloatValue{value: d} == d : true", "true"),
    WRAPPER_FLOAT_OVERFLOW_TO_POSITIVE_INFINITY(
        "google.protobuf.FloatValue{value: 1.0e39} == 1.0e39", "false"),
    WRAPPER_FLOAT_OVERFLOW_TO_NEGATIVE_INFINITY(
        "google.protobuf.FloatValue{value: -1.0e39} == -1.0e39", "false"),
    WRAPPER_FLOAT_UNDERFLOW_TO_ZERO("google.protobuf.FloatValue{value: 1.0e-46} == 0.0", "true"),
    TIMESTAMP_STRUCT_EMPTY("google.protobuf.Timestamp{}", "timestamp(0)"),
    TIMESTAMP_STRUCT_SECONDS("google.protobuf.Timestamp{seconds: 100}", "timestamp(100)"),
    TIMESTAMP_STRUCT_DUPLICATE_SECONDS_LAST_WINS(
        "google.protobuf.Timestamp{seconds: 10, seconds: 100}", "timestamp(100)"),
    TIMESTAMP_STRUCT_SECONDS_AND_ZERO_NANOS(
        "google.protobuf.Timestamp{seconds: 100, nanos: 0}", "timestamp(100)"),
    TIMESTAMP_STRUCT_VARIABLE("google.protobuf.Timestamp{seconds: x}", "timestamp(x)"),
    TIMESTAMP_STRUCT_OPTIONAL_NONE(
        "google.protobuf.Timestamp{?seconds: optional.none()}", "timestamp(0)"),
    TIMESTAMP_STRUCT_OPTIONAL_OF(
        "google.protobuf.Timestamp{?seconds: optional.of(100)}", "timestamp(100)"),
    TIMESTAMP_STRUCT_OPTIONAL_NANOS_NONE(
        "google.protobuf.Timestamp{seconds: 100, ?nanos: optional.none()}", "timestamp(100)"),
    DURATION_STRUCT_EMPTY("google.protobuf.Duration{}", "timestamp(0) - timestamp(0)"),
    DURATION_STRUCT_SECONDS(
        "google.protobuf.Duration{seconds: 100}", "timestamp(200) - timestamp(100)"),
    DURATION_STRUCT_SECONDS_AND_ZERO_NANOS(
        "google.protobuf.Duration{seconds: 100, nanos: 0}", "timestamp(200) - timestamp(100)"),
    DURATION_STRUCT_OPTIONAL_NONE(
        "google.protobuf.Duration{?seconds: optional.none()}", "google.protobuf.Duration{}"),
    DURATION_STRUCT_OPTIONAL_OF(
        "google.protobuf.Duration{?seconds: optional.of(50)}",
        "google.protobuf.Duration{seconds: 50}"),
    TIMESTAMP_STRUCT_NANOS_ADD_DURATION(
        "google.protobuf.Timestamp{seconds: 100, nanos: 500} + google.protobuf.Duration{nanos:"
            + " 500}",
        "google.protobuf.Timestamp{seconds: 100, nanos: 1000}"),
    TIMESTAMP_STRUCT_NANOS_CARRY_SECOND(
        "google.protobuf.Timestamp{seconds: 100, nanos: 600000000} +"
            + " google.protobuf.Duration{nanos: 400000000}",
        "timestamp(101)"),
    TIMESTAMP_STRUCT_SUBTRACT_NANOS(
        "google.protobuf.Timestamp{seconds: 10, nanos: 500} - timestamp(10)",
        "google.protobuf.Duration{nanos: 500}"),
    TIMESTAMP_STRUCT_TO_INT_TRUNCATES_POSITIVE_MIN_NANOS(
        "int(google.protobuf.Timestamp{seconds: 100, nanos: 1})", "100"),
    TIMESTAMP_STRUCT_TO_INT_TRUNCATES_POSITIVE_NANOS(
        "int(google.protobuf.Timestamp{seconds: 100, nanos: 999999999})", "100"),
    TIMESTAMP_STRUCT_TO_INT_POSITIVE_NANOS_ROLLOVER(
        "int(google.protobuf.Timestamp{seconds: 100, nanos: 999999999} +"
            + " google.protobuf.Duration{nanos: 1})",
        "101"),
    TIMESTAMP_STRUCT_TO_INT_NEGATIVE_SECONDS_ZERO_NANOS(
        "int(google.protobuf.Timestamp{seconds: -1, nanos: 0})", "-1"),
    TIMESTAMP_STRUCT_TO_INT_NEGATIVE_SECONDS_MIN_POSITIVE_NANOS(
        "int(google.protobuf.Timestamp{seconds: -1, nanos: 1})", "-1"),
    TIMESTAMP_STRUCT_TO_INT_FLOORS_NEGATIVE_SECONDS(
        "int(google.protobuf.Timestamp{seconds: -1, nanos: 500000000})", "-1"),
    TIMESTAMP_STRUCT_TO_INT_NEGATIVE_SECONDS_MAX_NANOS(
        "int(google.protobuf.Timestamp{seconds: -1, nanos: 999999999})", "-1"),
    TIMESTAMP_STRUCT_TO_INT_NEGATIVE_SECONDS_NANOS_ROLLOVER_TO_ZERO(
        "int(google.protobuf.Timestamp{seconds: -1, nanos: 999999999} +"
            + " google.protobuf.Duration{nanos: 1})",
        "0"),
    TIMESTAMP_STRUCT_TO_INT_ZERO_SECONDS_SUBTRACT_ONE_NANO_FLOORS_TO_NEGATIVE_ONE(
        "int(google.protobuf.Timestamp{seconds: 0, nanos: 0} -"
            + " google.protobuf.Duration{nanos: 1})",
        "-1"),
    DURATION_STRUCT_MAX_VALID(
        "google.protobuf.Duration{seconds: 315576000000, nanos: 999999999} >"
            + " google.protobuf.Duration{}",
        "true"),
    DURATION_STRUCT_MIN_VALID(
        "google.protobuf.Duration{seconds: -315576000000, nanos: -999999999} <"
            + " google.protobuf.Duration{}",
        "true"),
    TIMESTAMP_SUBTRACT_MAX_RANGE_VALID(
        "(timestamp(253402300799) - timestamp(-62135596800)) =="
            + " google.protobuf.Duration{seconds: 315537897599}",
        "true"),
    TIMESTAMP_STRUCT_MIN_VALID(
        "google.protobuf.Timestamp{seconds: -62135596800, nanos: 0}", "timestamp(-62135596800)"),
    TIMESTAMP_STRUCT_MAX_VALID(
        "google.protobuf.Timestamp{seconds: 253402300799, nanos: 999999999} >"
            + " timestamp(253402300799)",
        "true"),
    DURATION_STRUCT_MIN_NANOS_VALID(
        "google.protobuf.Duration{seconds: -1, nanos: -999999999} <"
            + " google.protobuf.Duration{seconds: -1}",
        "true"),
    DURATION_STRUCT_MAX_NANOS_VALID(
        "google.protobuf.Duration{seconds: 1, nanos: 999999999} >"
            + " google.protobuf.Duration{seconds: 1}",
        "true"),
    DURATION_STRUCT_ZERO_SECONDS_NEGATIVE_NANOS_VALID(
        "google.protobuf.Duration{seconds: 0, nanos: -1} < google.protobuf.Duration{}", "true"),
    DURATION_STRUCT_NEGATIVE_SECONDS_ZERO_NANOS_VALID(
        "google.protobuf.Duration{seconds: -1, nanos: 0} < google.protobuf.Duration{}", "true"),
    ANY_LITERAL_EMPTY_EQUIVALENT_TO_INVALID(
        "google.protobuf.Any{}", "google.protobuf.Any{type_url: 'invalid'}"),
    ANY_LITERAL_NOT_UNKNOWN_ERROR_PRECEDENCE(
        "google.protobuf.Any{type_url: 'type.googleapis.com/google.protobuf.Int64Value'} =="
            + " dyn(1 / 0)",
        "1 / 0 == 0"),
    OPTIONAL_OF_NON_ZERO_VALUE_TIMESTAMP_ZERO(
        "optional.ofNonZeroValue(google.protobuf.Timestamp{})", "optional.none()"),
    OPTIONAL_OF_NON_ZERO_VALUE_TIMESTAMP_NANOS(
        "optional.ofNonZeroValue(google.protobuf.Timestamp{nanos: 1})",
        "optional.of(google.protobuf.Timestamp{nanos: 1})"),
    OPTIONAL_OF_NON_ZERO_VALUE_DURATION_ZERO(
        "optional.ofNonZeroValue(google.protobuf.Duration{})", "optional.none()"),
    OPTIONAL_OF_NON_ZERO_VALUE_DURATION_NANOS(
        "optional.ofNonZeroValue(google.protobuf.Duration{nanos: 1})",
        "optional.of(google.protobuf.Duration{nanos: 1})"),
    JSON_VALUE_OPTIONAL_DYN_NON_OPTIONAL_ERROR(
        "google.protobuf.Value{?string_value: dyn('hello')} == null", "1 / 0 == 1"),
    WRAPPER_OPTIONAL_DYN_NON_OPTIONAL_ERROR(
        "google.protobuf.Int64Value{?value: dyn(42)} == 0", "1 / 0 == 1"),
    TIMESTAMP_STRUCT_OPTIONAL_DYN_NON_OPTIONAL_ERROR(
        "google.protobuf.Timestamp{?seconds: dyn(100)} == timestamp(0)", "1 / 0 == 1"),
    OPTIONAL_INDEX_LIST_UNWRAPPING("optional.of([1, 2, 3])[?0]", "optional.of(1)"),
    OPTIONAL_INDEX_MAP_UNWRAPPING("optional.of({'a': 1})[?'a']", "optional.of(1)"),
    OPTIONAL_INDEX_UNWRAPPING_NONE("optional.none()[?0]", "optional.none()"),
    INT_IN_LIST_IDENTITY_EQUIVALENT("x in [1, 2, x]", "true"),
    HETEROGENEOUS_INT_NON_INTEGER_DOUBLE_EQUIVALENCE("dyn(x) == 1.5", "false"),
    HETEROGENEOUS_INT_OUT_OF_BOUNDS_DOUBLE_EQUIVALENCE("dyn(x) == 9223372036854777856.0", "false"),
    HETEROGENEOUS_UINT_NON_INTEGER_DOUBLE_EQUIVALENCE("dyn(u) == 1.5", "false"),
    HETEROGENEOUS_UINT_OUT_OF_BOUNDS_DOUBLE_EQUIVALENCE(
        "dyn(u) == 18446744073709555712.0", "false"),
    HETEROGENEOUS_UINT_NEGATIVE_DOUBLE_EQUIVALENCE("dyn(u) == -1.0", "false"),
    HETEROGENEOUS_UINT_ZERO_DOUBLE_EQUIVALENCE("dyn(u) == 0.0", "u == 0u"),
    DYNAMIC_LIST_ELEMENT_NEVER_ERROR_EQUIVALENCE(
        "size(dyn_list) > 0 ? (dyn_list[0] == 1 || dyn_list[0] != 1) : true", "true"),
    CANONICALIZE_MAP_TWO_VAR_PREDICATE_ORDER(
        "string_int_map.exists(k, v, k == 'foo' && v == 1)",
        "string_int_map.exists(k, v, v == 1 && k == 'foo')"),
    CANONICALIZE_MAP_TWO_VAR_ALPHA_RENAME(
        "string_int_map.exists(k, v, k == 'foo' && v == 1)",
        "string_int_map.exists(key, val, key == 'foo' && val == 1)"),
    CANONICALIZE_MAP_TWO_VAR_ALPHA_RENAME_INVERTED_ORDER(
        "string_int_map.exists(k, v, k == 'foo' && v == 1)",
        "string_int_map.exists(z_key, a_val, a_val == 1 && z_key == 'foo')"),
    CANONICALIZE_MAP_TWO_VAR_ALL_ALPHA_RENAME_PREDICATE_ORDER(
        "string_int_map.all(k, v, k == 'foo' || v == 1)",
        "string_int_map.all(z_key, a_val, a_val == 1 || z_key == 'foo')"),
    CANONICALIZE_MAP_TWO_VAR_DE_MORGAN(
        "!string_int_map.exists(k, v, !(v > 0))", "string_int_map.all(k, v, v > 0)"),
    CANONICALIZE_LIST_PREDICATE_ORDER(
        "int_list.all(e, e > 0 && e < 100)", "int_list.all(e, e < 100 && e > 0)"),
    CANONICALIZE_LIST_ALPHA_RENAME("int_list.all(e, e > 0)", "int_list.all(elem, elem > 0)"),
    CANONICALIZE_LIST_TWO_VAR_PREDICATE_ORDER(
        "int_list.exists(i, v, i == 0 && v == 100)", "int_list.exists(i, v, v == 100 && i == 0)"),
    CANONICALIZE_LIST_TWO_VAR_ALPHA_RENAME_INVERTED_ORDER(
        "int_list.all(i, v, i == 0 || v == 100)", "int_list.all(row, col, col == 100 || row == 0)"),
    CANONICALIZE_NESTED_TWO_VAR_COMPREHENSIONS(
        "string_int_map.exists(k, v, k == 'foo' && [1, 2].all(i, e, e == v && i == 0))",
        "string_int_map.exists(z_key, a_val, [1, 2].all(idx, elem, idx == 0 && elem == a_val)"
            + " && z_key == 'foo')"),
    CANONICALIZE_CEL_BIND_ALPHA_RENAME_PREDICATE_ORDER(
        "cel.bind(a, x + 10, cel.bind(b, x + 20, 2 == b && 1 == a))",
        "cel.bind(c, x + 10, cel.bind(d, x + 20, c == 1 && d == 2))"),
    ENUM_FIELD_COMPARE_VS_INT_LITERAL(
        "test_all_types.single_nested_enum == TestAllTypes.NestedEnum.BAR",
        "test_all_types.single_nested_enum == 1"),
    LEADING_DOT_GLOBAL_DISAMBIGUATION("[1, 2].all(x, x > .x) && x == 0", "x == 0"),
    TRUNCATED_COMPREHENSION_ENUM_VS_INT_LITERAL(
        "dyn_list.all(e, e == TestAllTypes.NestedEnum.BAR)", "dyn_list.all(e, e == 1)"),
    TRUNCATED_COMPREHENSION_LEADING_DOT_VS_UNSHADOWED(
        "int_list.all(y, (.y == x) && y > 0 && [1].all(x, .x > 0 && .y > 0))",
        "int_list.all(z, (y == x) && z > 0 && [1].all(w, x > 0 && y > 0))"),
    TRUNCATED_COMPREHENSION_SHADOWED_CEL_BIND(
        "cel.bind(x, x + 1, int_list.all(e, e > x && a))",
        "cel.bind(x, x + 1, int_list.all(v, a && v > x))"),
    UNMODELED_MESSAGE_SELECT_MATCHES_HAS_GUARDED_SELECT(
        "dyn_var.bb", "has(dyn_var.bb) ? dyn_var.bb : dyn_var.bb"),
    UNMODELED_MESSAGE_ABSENT_FIELD_DEFAULT_IS_VALID_VALUE(
        "(type(dyn_var) == map || has(dyn_var.bb)) ? true : type(dyn_var.bb) == type(dyn_var.bb)",
        "(type(dyn_var) == map || has(dyn_var.bb)) ? true : true"),
    ANY_OUT_OF_RANGE_DURATION_PRESERVED(
        "test_all_types.single_any > google.protobuf.Duration{seconds: 315576000000, nanos:"
            + " 999999999} && has(TestAllTypes{single_any: test_all_types.single_any}.single_any)",
        "test_all_types.single_any > google.protobuf.Duration{seconds: 315576000000, nanos:"
            + " 999999999}");

    private final String exprA;
    private final String exprB;

    EquivalenceTestCase(String exprA, String exprB) {
      this.exprA = exprA;
      this.exprB = exprB;
    }
  }

  @Test
  public void verifyEquivalence_success(@TestParameter EquivalenceTestCase testCase)
      throws Exception {
    CelAbstractSyntaxTree astA = CEL.compile(testCase.exprA).getAst();
    CelAbstractSyntaxTree astB = CEL.compile(testCase.exprB).getAst();

    CelVerificationResult result = VERIFIER.verifyEquivalence(astA, astB);

    assertWithMessage(result.message())
        .that(result.status())
        .isEqualTo(VerificationStatus.VERIFIED);
  }

  private enum EquivalenceViolationTestCase {
    INT("x > 10", "x > 5"),
    UINT("u > 10u", "u > 5u"),
    DOUBLE("d > 10.0", "d > 5.0"),
    STRING("role == \"admin\"", "role == \"user\""),
    BYTES("by == b\"abc\"", "by == b\"def\""),
    STRING_CONCATENATION_NOT_COMMUTATIVE("\"def\" + \"abc\"", "\"abcdef\""),
    PRESENCE("has(test_all_types.single_int32)", "test_all_types.single_int32 == 1"),
    MAP_INDEX_MISSING("{'a': 1}['b'] == 1", "true"),
    MESSAGE_TYPE_MISMATCH(
        "dyn(TestAllTypes{single_int32: 1}) == dyn(TestAllTypes.NestedMessage{bb: 1})", "true"),
    HETEROGENEOUS_FIELD_SELECTION(
        "test_all_types.single_int32 == 10", "test_all_types.single_int64 == 10"),
    STRUCT_VARIABLE_NOT_EQUIVALENT_TO_DEFAULT("test_all_types == TestAllTypes{}", "true"),
    OPTIONAL_INVALID_PRUNE_OPT_VAR("[1, ?opt_var]", "[1]"),
    CROSS_TYPE_NUMERIC_INEQUALITY_INT_DOUBLE("request == 1.0", "request == 2.0 || request == 1"),
    CROSS_TYPE_SYMBOLIC_INEQUALITY_INT_UINT("dyn(x) == dyn(u)", "false"),
    CROSS_TYPE_SYMBOLIC_INEQUALITY_UINT_INT("dyn(u) == dyn(x)", "false"),
    OPTIONAL_OR_VALUE_VIOLATION("optional.of(x).orValue(y)", "y"),
    OPTIONAL_OR_VALUE_FAILING_ALTERNATIVE(
        "optional.of(x).orValue(1 / 0)", "optional.of(y).orValue(1 / 0)"),
    OPTIONAL_VALUE_VIOLATION("optional.of(x).value()", "y"),
    LIST_OPTIONAL_ELEMENTS_COLLISION("[1, ?opt_var]", "[1, opt_var]"),
    CROSS_NUMERIC_EQUALITY_INT_DYN_VIOLATION("1 == request", "false"),
    DYN_IN_LIST_NOT_EQUIVALENT_TO_TRUE("dyn_var in [1, 2, dyn_var]", "true"),
    OPTIONAL_SELECTION_VS_DIRECT_ERROR(
        "{'a': 1}.?missing_key", "optional.of({'a': 1}.missing_key)"),
    OPTIONAL_NESTED_NONE_VS_FLAT_NONE("{'a': optional.none()}.?a", "optional.none()"),
    OPTIONAL_NULL_VALUE_VS_MISSING("{'a': null}.?a", "optional.none()"),
    OPTIONAL_PROTO3_PRIMITIVE_ZERO_VS_OF_ZERO(
        "TestAllTypes{single_int32: 0}.?single_int32", "optional.of(0)"),
    OPTIONAL_PROTO3_WRAPPER_ZERO_VS_UNSET(
        "TestAllTypes{single_int64_wrapper: 0}.?single_int64_wrapper",
        "TestAllTypes{}.?single_int64_wrapper"),
    OPTIONAL_PROTO3_WRAPPER_ZERO_VS_NONE(
        "TestAllTypes{single_int64_wrapper: 0}.?single_int64_wrapper", "optional.none()"),
    OPTIONAL_DYNAMIC_TARGET_TYPE_MISMATCH("dyn_var.?a == optional.none()", "false"),
    OPTIONAL_NESTED_NONE_VS_MISSING(
        "{'a': optional.none()}.?a.orValue(optional.of(1))", "optional.of(1)"),
    WRAPPER_INT32_UNBOUNDED_OVERFLOW("google.protobuf.Int32Value{value: x}", "x"),
    WRAPPER_UINT32_UNBOUNDED_OVERFLOW("google.protobuf.UInt32Value{value: u}", "u"),
    WRAPPER_FLOAT_UNBOUNDED_OVERFLOW("google.protobuf.FloatValue{value: d}", "d"),
    WRAPPER_FLOAT_PRECISION_LOSS_VIOLATION("google.protobuf.FloatValue{value: 0.1}", "0.1"),
    WRAPPER_FLOAT_BOUNDED_VARIABLE_PRECISION_LOSS(
        "d >= -3.4028234663852886e38 && d <= 3.4028234663852886e38 ?"
            + " google.protobuf.FloatValue{value: d} == d : true",
        "true"),
    WRAPPER_FLOAT_DYN_NON_DOUBLE_FAILS(
        "google.protobuf.FloatValue{value: dyn('bad')} == 0.0", "false"),
    WRAPPER_INT64_DYN_NULL_FAILS("google.protobuf.Int64Value{value: dyn(null)} == null", "true"),
    TIMESTAMP_STRUCT_DYN_NON_INT_FAILS(
        "google.protobuf.Timestamp{seconds: dyn('bad')} == timestamp(0)", "false"),
    TIMESTAMP_STRUCT_NANOS_DYN_NON_INT_FAILS(
        "google.protobuf.Timestamp{seconds: 0, nanos: dyn('bad')} == timestamp(0)", "false"),
    TIMESTAMP_STRUCT_NANOS_NEGATIVE_FAILS(
        "google.protobuf.Timestamp{seconds: 0, nanos: -1} == timestamp(0)", "false"),
    TIMESTAMP_STRUCT_NANOS_TOO_LARGE_FAILS(
        "google.protobuf.Timestamp{seconds: 0, nanos: 1000000000} == timestamp(0)", "false"),
    DURATION_STRUCT_SECONDS_OVERFLOW_FAILS(
        "google.protobuf.Duration{seconds: 315576000001} == google.protobuf.Duration{}", "false"),
    DURATION_STRUCT_NANOS_TOO_SMALL_FAILS(
        "google.protobuf.Duration{seconds: 0, nanos: -1000000000} == google.protobuf.Duration{}",
        "false"),
    DURATION_STRUCT_NANOS_TOO_LARGE_FAILS(
        "google.protobuf.Duration{seconds: 0, nanos: 1000000000} == google.protobuf.Duration{}",
        "false"),
    DURATION_STRUCT_SIGN_MISMATCH_POS_NEG_FAILS(
        "google.protobuf.Duration{seconds: 1, nanos: -1} == google.protobuf.Duration{}", "false"),
    DURATION_STRUCT_SIGN_MISMATCH_NEG_POS_FAILS(
        "google.protobuf.Duration{seconds: -1, nanos: 1} == google.protobuf.Duration{}", "false"),
    TIMESTAMP_STRUCT_NONZERO_NANOS(
        "google.protobuf.Timestamp{seconds: 100, nanos: 500}", "timestamp(100)"),
    DURATION_STRUCT_NONZERO_NANOS(
        "google.protobuf.Duration{seconds: 100, nanos: 500}",
        "google.protobuf.Duration{seconds: 100}"),
    TIMESTAMP_VARIABLE_NOT_BOUNDED_BY_WHOLE_SECONDS("ts <= timestamp(253402300799)", "true"),
    TIMESTAMP_STRUCT_TO_INT_NEGATIVE_SECONDS_NEGATIVE_NANOS_FAILS(
        "int(google.protobuf.Timestamp{seconds: -1, nanos: -1}) == -1", "false"),
    TIMESTAMP_STRUCT_TO_INT_NEGATIVE_SECONDS_NANOS_TOO_LARGE_FAILS(
        "int(google.protobuf.Timestamp{seconds: -1, nanos: 1000000000}) == 0", "false"),
    TIMESTAMP_STRUCT_BELOW_MIN_FAILS(
        "google.protobuf.Timestamp{seconds: -62135596801, nanos: 999999999} == timestamp(0)",
        "false"),
    TIMESTAMP_STRUCT_ABOVE_MAX_FAILS(
        "google.protobuf.Timestamp{seconds: 253402300800, nanos: 0} == timestamp(0)", "false"),
    DURATION_STRUCT_SECONDS_UNDERFLOW_FAILS(
        "google.protobuf.Duration{seconds: -315576000001} == google.protobuf.Duration{}", "false"),
    DURATION_ADD_EXCEEDS_MAX_FAILS(
        "(google.protobuf.Duration{seconds: 315576000000, nanos: 999999999} +"
            + " google.protobuf.Duration{nanos: 1}) == google.protobuf.Duration{}",
        "false"),
    DURATION_SUBTRACT_EXCEEDS_MIN_FAILS(
        "(google.protobuf.Duration{seconds: -315576000000, nanos: -999999999} -"
            + " google.protobuf.Duration{nanos: 1}) == google.protobuf.Duration{}",
        "false"),
    JSON_OUT_OF_RANGE_ANY_DURATION(
        "test_all_types.single_any > google.protobuf.Duration{seconds: 315576000000, nanos:"
            + " 999999999} && has(TestAllTypes{single_value: test_all_types.single_any}"
            + ".single_value)",
        "test_all_types.single_any > google.protobuf.Duration{seconds: 315576000000, nanos:"
            + " 999999999}");

    final String exprA;
    final String exprB;

    EquivalenceViolationTestCase(String exprA, String exprB) {
      this.exprA = exprA;
      this.exprB = exprB;
    }
  }

  @Test
  public void verifyEquivalence_violation_returnsFalse(
      @TestParameter EquivalenceViolationTestCase testCase) throws Exception {
    CelAbstractSyntaxTree astA = CEL.compile(testCase.exprA).getAst();
    CelAbstractSyntaxTree astB = CEL.compile(testCase.exprB).getAst();

    CelVerificationResult result = VERIFIER.verifyEquivalence(astA, astB);

    assertExact(result, VerificationStatus.VIOLATED);
    assertThat(result.message()).contains("Equivalence violation detected.");
  }

  @Test
  public void verifyEquivalence_violation_hasCounterexampleMessage() throws Exception {
    CelAbstractSyntaxTree astA = CEL.compile("x > y").getAst();
    CelAbstractSyntaxTree astB = CEL.compile("x > 5").getAst();

    CelVerificationResult result = VERIFIER.verifyEquivalence(astA, astB);

    assertExact(result, VerificationStatus.VIOLATED);
    String message = result.message();
    assertThat(message).contains("Equivalence violation detected. Counterexample input:");
    assertThat(message).containsMatch(" {2}x = -?\\d+");
    assertThat(message).containsMatch(" {2}y = -?\\d+");
  }

  @Test
  public void verifyEquivalence_divergesOnTernaryErrorSemantics() throws Exception {
    // astA: Always True
    // astB: Evaluates to Error
    CelAbstractSyntaxTree astA = CEL.compile("true").getAst();
    CelAbstractSyntaxTree astB = CEL.compile("(1 / 0 == 1) ? true : true").getAst();

    CelVerificationResult result = VERIFIER.verifyEquivalence(astA, astB);

    assertExact(result, VerificationStatus.VIOLATED);
  }

  @Test
  public void verifyEquivalence_dynamicIndexingWithExplicitMap_hydratesMap() throws Exception {
    CelAbstractSyntaxTree astA =
        CEL.compile("string_int_list_map == {\"a\": [1, 2], \"b\": [3, 4]}").getAst();
    CelAbstractSyntaxTree astB =
        CEL.compile("string_int_list_map == {\"a\": [1, 2], \"b\": [3, 5]}").getAst();

    CelVerificationResult result = VERIFIER.verifyEquivalence(astA, astB);

    assertExact(result, VerificationStatus.VIOLATED);
    assertThat(result.message()).contains("string_int_list_map = {");
    assertThat(result.message()).contains("\"a\": [1, 2]");
    assertThat(result.message()).containsMatch("\"b\": \\[3, [45]]");
  }

  @Test
  public void verifyEquivalence_logicalAndShortCircuitError_isVerified() throws Exception {
    CelAbstractSyntaxTree astA = CEL.compile("false && (1 / 0 == 0)").getAst();
    CelAbstractSyntaxTree astB = CEL.compile("false").getAst();
    CelVerificationResult result = VERIFIER.verifyEquivalence(astA, astB);
    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void verifyEquivalence_logicalOrShortCircuitUnknown_isVerified() throws Exception {
    CelAbstractSyntaxTree astA = CEL.compile("true || unknown_var").getAst();
    CelAbstractSyntaxTree astB = CEL.compile("true").getAst();
    CelVerificationResult result = VERIFIER.verifyEquivalence(astA, astB);
    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void verifyEquivalence_deepListExtensionality_isVerified() throws Exception {
    CelAbstractSyntaxTree astA = CEL.compile("[[[[1]]]] == [[[[1]]]]").getAst();
    CelAbstractSyntaxTree astB = CEL.compile("true").getAst();
    CelVerificationResult result = VERIFIER.verifyEquivalence(astA, astB);
    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void verifyEquivalence_stringConcatenationExplosion_isVerified() throws Exception {
    CelAbstractSyntaxTree astA =
        CEL.compile("(\"a\" + \"b\" + \"c\" + \"d\" + \"e\") == \"abcde\"").getAst();
    CelAbstractSyntaxTree astB = CEL.compile("true").getAst();
    CelVerificationResult result = VERIFIER.verifyEquivalence(astA, astB);
    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void verifyEquivalence_divergesOnShortCircuitingErrors() throws Exception {
    // astA: Short-circuits to True (Error is ignored)
    // astB: A naive restructuring that might trigger an Error depending on evaluation order.
    CelAbstractSyntaxTree astA = CEL.compile("true || (role == \"admin\" && 1 / 0 == 1)").getAst();
    CelAbstractSyntaxTree astB = CEL.compile("(role == \"admin\" && 1 / 0 == 1) || true").getAst();

    CelVerificationResult result = VERIFIER.verifyEquivalence(astA, astB);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void verifyEquivalence_distinctErrorEquivalence_failsVerification() throws Exception {
    // If error-collapsing is present, this will falsely pass because both sides yield CelError.
    // It MUST fail verification.
    CelAbstractSyntaxTree astA = CEL.compile("5u + 5u == 10u").getAst();
    CelAbstractSyntaxTree astB = CEL.compile("role + role == \"abc\"").getAst();
    CelVerificationResult result = VERIFIER.verifyEquivalence(astA, astB);

    assertExact(result, VerificationStatus.VIOLATED);
  }

  private enum CounterexampleFormatTestCase {
    STRING(
        "role == \"admin\"",
        "role == \"user\"",
        ImmutableList.of("role = \"admin\"", "role = \"user\"")),
    DOUBLE("d == 1.5", "d == 2.5", ImmutableList.of("d = 1\\.5", "d = 2\\.5")),
    DOUBLE_NAN("d != d", "false", ImmutableList.of("d = double\\(\"NaN\"\\)")),
    DOUBLE_INF("d == (1.0 / 0.0)", "false", ImmutableList.of("d = double\\(\"Infinity\"\\)")),
    DOUBLE_NEG_INF("d == (-1.0 / 0.0)", "false", ImmutableList.of("d = double\\(\"-Infinity\"\\)")),
    DOUBLE_NEG_ZERO("d == 0.0 && 1.0 / d == (-1.0 / 0.0)", "false", ImmutableList.of("d = -0\\.0")),
    DOUBLE_POS_ZERO("d == 0.0 && 1.0 / d == (1.0 / 0.0)", "false", ImmutableList.of("d = 0\\.0")),
    UINT("u == 443u", "u == 80u", ImmutableList.of("u = 443u", "u = 80u")),
    BOOL("a == true", "a == false", ImmutableList.of("a = true", "a = false")),
    EMPTY_MAP(
        "string_int_map == {}",
        "string_int_map == {\"a\": 1}",
        ImmutableList.of("string_int_map = \\{\\}", "string_int_map = \\{\"a\": 1\\}")),
    LIST(
        "int_list == [1, 2]",
        "int_list == [3, 4]",
        ImmutableList.of("int_list = \\[1, 2\\]", "int_list = \\[3, 4\\]")),
    MAP(
        "string_int_map == {'a': 1}",
        "string_int_map == {'b': 2}",
        ImmutableList.of("string_int_map = \\{\"a\": 1\\}", "string_int_map = \\{\"b\": 2\\}")),
    BYTES(
        "bytes_val == b'foo'",
        "bytes_val == b'bar'",
        ImmutableList.of("bytes_val = b\"foo\"", "bytes_val = b\"bar\"")),
    NESTED_COLLECTION(
        "string_int_list_map == {\"a\": [1, 2]}",
        "string_int_list_map == {\"a\": [3, 4]}",
        ImmutableList.of(
            "string_int_list_map = \\{\"a\": \\[1, 2\\]\\}",
            "string_int_list_map = \\{\"a\": \\[3, 4\\]\\}")),
    LIST_UNCONSTRAINED(
        "int_list == int_list", "false", ImmutableList.of("int_list = \\[-?\\d*\\]")),
    MAP_UNCONSTRAINED(
        "string_int_map == string_int_map",
        "false",
        ImmutableList.of("string_int_map = \\{(\".*\": -?\\d+)?\\}")),
    STRUCT_FIELD_MISSING_INT_NOT_EQUAL_TO_NONDEFAULT(
        "test_all_types.single_int32",
        "has(test_all_types.single_int32) ? test_all_types.single_int32 : 1",
        ImmutableList.of(
            "test_all_types = cel\\.expr\\.conformance\\.proto3\\.TestAllTypes\\{\\}")),
    STRUCT_FIELD_MISSING_STRING_NOT_EQUAL_TO_NONDEFAULT(
        "test_all_types.single_string",
        "has(test_all_types.single_string) ? test_all_types.single_string : \"foo\"",
        ImmutableList.of(
            "test_all_types = cel\\.expr\\.conformance\\.proto3\\.TestAllTypes\\{\\}")),
    STRUCT_FIELD_MISSING_BOOL_NOT_EQUAL_TO_NONDEFAULT(
        "test_all_types.single_bool",
        "has(test_all_types.single_bool) ? test_all_types.single_bool : true",
        ImmutableList.of(
            "test_all_types = cel\\.expr\\.conformance\\.proto3\\.TestAllTypes\\{\\}")),
    STRUCT_FIELD_MISSING_UINT_NOT_EQUAL_TO_NONDEFAULT(
        "test_all_types.single_uint32",
        "has(test_all_types.single_uint32) ? test_all_types.single_uint32 : 1u",
        ImmutableList.of(
            "test_all_types = cel\\.expr\\.conformance\\.proto3\\.TestAllTypes\\{\\}")),
    STRUCT_FIELD_MISSING_DOUBLE_NOT_EQUAL_TO_NONDEFAULT(
        "test_all_types.single_double",
        "has(test_all_types.single_double) ? test_all_types.single_double : 1.0",
        ImmutableList.of(
            "test_all_types = cel\\.expr\\.conformance\\.proto3\\.TestAllTypes\\{\\}")),
    STRUCT_FIELD_MISSING_BYTES_NOT_EQUAL_TO_NONDEFAULT(
        "test_all_types.single_bytes",
        "has(test_all_types.single_bytes) ? test_all_types.single_bytes : b\"foo\"",
        ImmutableList.of(
            "test_all_types = cel\\.expr\\.conformance\\.proto3\\.TestAllTypes\\{\\}")),
    STRUCT_FIELD_MISSING_LIST_NOT_EQUAL_TO_NONDEFAULT(
        "test_all_types.repeated_int32",
        "has(test_all_types.repeated_int32) ? test_all_types.repeated_int32 : [1]",
        ImmutableList.of(
            "test_all_types = cel\\.expr\\.conformance\\.proto3\\.TestAllTypes\\{\\}")),
    STRUCT_FIELD_MISSING_MAP_NOT_EQUAL_TO_NONDEFAULT(
        "test_all_types.map_int32_int32",
        "has(test_all_types.map_int32_int32) ? test_all_types.map_int32_int32 : {1: 2}",
        ImmutableList.of(
            "test_all_types = cel\\.expr\\.conformance\\.proto3\\.TestAllTypes\\{\\}")),
    STRUCT_FIELD_MISSING_MESSAGE_NOT_EQUAL_TO_NONDEFAULT(
        "test_all_types.standalone_message",
        "has(test_all_types.standalone_message) ? test_all_types.standalone_message :"
            + " TestAllTypes.NestedMessage{bb: 1}",
        ImmutableList.of(
            "test_all_types = cel\\.expr\\.conformance\\.proto3\\.TestAllTypes\\{.*\\}"));

    final String exprA;
    final String exprB;
    final ImmutableList<String> expectedFragments;

    CounterexampleFormatTestCase(
        String exprA, String exprB, ImmutableList<String> expectedFragments) {
      this.exprA = exprA;
      this.exprB = exprB;
      this.expectedFragments = expectedFragments;
    }
  }

  @Test
  public void verifyEquivalence_counterexampleFormat(
      @TestParameter CounterexampleFormatTestCase testCase) throws Exception {
    CelAbstractSyntaxTree astA = CEL.compile(testCase.exprA).getAst();
    CelAbstractSyntaxTree astB = CEL.compile(testCase.exprB).getAst();
    CelVerificationResult result = VERIFIER.verifyEquivalence(astA, astB);

    assertExact(result, VerificationStatus.VIOLATED);
    boolean matched =
        testCase.expectedFragments.stream()
            .anyMatch(f ->
                result
                    .message()
                    .matches(
                        "(?s).*Equivalence violation detected\\. Counterexample input:\n"
                            + " {2}"
                            + f
                            + ".*"));
    assertWithMessage(result.message()).that(matched).isTrue();
  }

  @Test
  public void verifyEquivalence_structCounterexampleFormat() throws Exception {
    CelAbstractSyntaxTree astA =
        CEL.compile("test_all_types == TestAllTypes{single_int32: 1}").getAst();
    CelAbstractSyntaxTree astB =
        CEL.compile("test_all_types == TestAllTypes{single_int32: 2}").getAst();
    CelVerificationResult result = VERIFIER.verifyEquivalence(astA, astB);

    assertExact(result, VerificationStatus.VIOLATED);
    assertThat(result.message())
        .isAnyOf(
            "Equivalence violation detected. Counterexample input:\n"
                + "  test_all_types = cel.expr.conformance.proto3.TestAllTypes{single_int32: 1}",
            "Equivalence violation detected. Counterexample input:\n"
                + "  test_all_types = cel.expr.conformance.proto3.TestAllTypes{single_int32: 2}");
  }

  @Test
  public void isAlwaysTrue_operationError_counterexampleFormat() throws Exception {
    // x / x == x / x looks like a tautology, but if x = 0, 0 / 0 throws an Error.
    // Error == Error evaluates to Error, which is not true.
    // Thus, x = 0 is the only valid counterexample.
    CelAbstractSyntaxTree ast = CEL.compile("x / x == x / x").getAst();
    CelVerificationResult result = VERIFIER.isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VIOLATED);
    assertThat(result.message()).contains("x = 0");
  }

  @Test
  public void isAlwaysTrue_dynamicFunction_inconclusive() throws Exception {
    // request() == request() fails only if request() returns NaN. The solver may pick NaN for an
    // uninterpreted function, but the actual function may never return it.
    CelCompiler celCompiler =
        CEL.toCompilerBuilder()
            .setContainer(CelContainer.ofName("cel.expr.conformance.proto3"))
            .addFunctionDeclarations(
                CelFunctionDecl.newFunctionDeclaration(
                    "request",
                    CelOverloadDecl.newGlobalOverload("request_overload", SimpleType.DYN)))
            .build();
    CelAbstractSyntaxTree ast = celCompiler.compile("request() == request()").getAst();
    CelVerificationResult result = UNCHECKED_VERIFIER.isAlwaysTrue(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
    assertThat(result.message()).contains("doesn't model exactly: calls to `request`");
  }

  @Test
  public void isAlwaysTrue_dynamicFunctionShortCircuited_violated() throws Exception {
    // x == 0 falsifies the condition regardless of request()'s value.
    CelCompiler celCompiler =
        CEL.toCompilerBuilder()
            .setContainer(CelContainer.ofName("cel.expr.conformance.proto3"))
            .addFunctionDeclarations(
                CelFunctionDecl.newFunctionDeclaration(
                    "request",
                    CelOverloadDecl.newGlobalOverload("request_overload", SimpleType.DYN)))
            .build();
    CelAbstractSyntaxTree ast = celCompiler.compile("x != 0 && request() == 1").getAst();

    CelVerificationResult result = UNCHECKED_VERIFIER.isAlwaysTrue(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.VIOLATED);
    assertThat(result.message()).contains("x = 0");
  }

  @Test
  public void isAlwaysTrue_boolFunction_verified() throws Exception {
    CelCompiler celCompiler =
        CEL.toCompilerBuilder()
            .setContainer(CelContainer.ofName("cel.expr.conformance.proto3"))
            .addFunctionDeclarations(
                CelFunctionDecl.newFunctionDeclaration(
                    "bool_func",
                    CelOverloadDecl.newGlobalOverload("bool_func_overload", SimpleType.BOOL),
                    CelOverloadDecl.newGlobalOverload(
                        "bool_func_map",
                        SimpleType.BOOL,
                        MapType.create(SimpleType.STRING, SimpleType.INT))),
                CelFunctionDecl.newFunctionDeclaration(
                    "bool_func_dyn",
                    CelOverloadDecl.newGlobalOverload(
                        "bool_func_dyn_overload", SimpleType.BOOL, SimpleType.DYN)))
            .build();
    CelAbstractSyntaxTree ast =
        celCompiler
            .compile(
                "bool_func() == bool_func() && (x == 1 ? bool_func({'a': x}) == bool_func({'a':"
                    + " 1}) : true) && (type(dyn_var) == map && size(dyn_var) == 1 && 'a' in"
                    + " dyn_var && dyn_var['a'] == 'x' ? bool_func_dyn(dyn_var) =="
                    + " bool_func_dyn(dyn({'a': 'x'})) : true)")
            .getAst();
    CelVerificationResult result = UNCHECKED_VERIFIER.isAlwaysTrue(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.VERIFIED);
  }

  @Test
  public void isAlwaysTrue_dynMapEqualToLiteral_canonicalizesAbsentKeys() throws Exception {
    CelCompiler celCompiler =
        CEL.toCompilerBuilder()
            .addFunctionDeclarations(
                CelFunctionDecl.newFunctionDeclaration(
                    "f",
                    CelOverloadDecl.newGlobalOverload("f_dyn", SimpleType.STRING, SimpleType.DYN)))
            .build();
    CelAbstractSyntaxTree ast =
        celCompiler.compile("dyn_var == {'a': 'x'} ? f(dyn_var) == f({'a': 'x'}) : true").getAst();

    CelVerificationResult result = UNCHECKED_VERIFIER.isAlwaysTrue(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.VERIFIED);
  }

  // Each pair of calls looks alike but may have different implementations, so equating them would
  // be a false VERIFIED. Any counterexample depends on the values the functions return.
  @Test
  public void isAlwaysTrue_distinctFunctionSymbols_inconclusive(
      @TestParameter({
            // Member and global overloads of the same name.
            "fx(role, country) == role.fx(country)",
            // Overloads whose argument values coincide (empty lists of different element types).
            "size(int_list) == 0 && size(string_list) == 0 ? f(int_list) == f(string_list) : true"
          })
          String expression)
      throws Exception {
    CelCompiler celCompiler =
        CEL.toCompilerBuilder()
            .addVar("string_list", ListType.create(SimpleType.STRING))
            .addFunctionDeclarations(
                CelFunctionDecl.newFunctionDeclaration(
                    "fx",
                    CelOverloadDecl.newGlobalOverload(
                        "fx_global", SimpleType.BOOL, SimpleType.STRING, SimpleType.STRING),
                    CelOverloadDecl.newMemberOverload(
                        "fx_member", SimpleType.BOOL, SimpleType.STRING, SimpleType.STRING)),
                CelFunctionDecl.newFunctionDeclaration(
                    "f",
                    CelOverloadDecl.newGlobalOverload(
                        "f_list_int", SimpleType.INT, ListType.create(SimpleType.INT)),
                    CelOverloadDecl.newGlobalOverload(
                        "f_list_string", SimpleType.INT, ListType.create(SimpleType.STRING))))
            .build();
    CelAbstractSyntaxTree ast = celCompiler.compile(expression).getAst();
    CelVerificationResult result = UNCHECKED_VERIFIER.isAlwaysTrue(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
  }

  @Test
  public void isAlwaysTrue_zeroArityFunctionAndSameNamedVariable_inconclusive() throws Exception {
    CelCompiler celCompiler =
        CEL.toCompilerBuilder()
            .addVar("g", SimpleType.INT)
            .addFunctionDeclarations(
                CelFunctionDecl.newFunctionDeclaration(
                    "g", CelOverloadDecl.newGlobalOverload("g_zero", SimpleType.INT)))
            .build();
    CelAbstractSyntaxTree ast = celCompiler.compile("g() == g").getAst();

    CelVerificationResult result = UNCHECKED_VERIFIER.isAlwaysTrue(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
  }

  @Test
  public void verifyEquivalence_identicalFunctionCalls_equivalent() throws Exception {
    // Identical calls to an uninterpreted function always produce identical results.
    CelCompiler celCompiler =
        CEL.toCompilerBuilder()
            .setContainer(CelContainer.ofName("cel.expr.conformance.proto3"))
            .addFunctionDeclarations(
                CelFunctionDecl.newFunctionDeclaration(
                    "request",
                    CelOverloadDecl.newGlobalOverload("request_overload", SimpleType.DYN)))
            .build();
    CelAbstractSyntaxTree astA = celCompiler.compile("request()").getAst();
    CelAbstractSyntaxTree astB = celCompiler.compile("request()").getAst();
    CelVerificationResult result = UNCHECKED_VERIFIER.verifyEquivalence(astA, astB);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void isSatisfiable_customOperatorOverload_inconclusive() throws Exception {
    // The custom overload has no axiom, so it must not fall through to the type-mismatch error.
    CelCompiler celCompiler =
        CEL.toCompilerBuilder()
            .addFunctionDeclarations(
                CelFunctionDecl.newFunctionDeclaration(
                    Operator.LESS.getFunction(),
                    CelOverloadDecl.newGlobalOverload(
                        "less_list_int",
                        SimpleType.BOOL,
                        ListType.create(SimpleType.INT),
                        ListType.create(SimpleType.INT))))
            .build();
    CelAbstractSyntaxTree ast = celCompiler.compile("!(int_list < int_list_2)").getAst();

    CelVerificationResult result = UNCHECKED_VERIFIER.isSatisfiable(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
  }

  @Test
  @SuppressWarnings("GoodTime-ApiWithNumericTimeUnit") // Test only
  public void setTimeout_invalidDuration_throws(@TestParameter({"0", "-1"}) long timeoutSeconds) {
    CelVerifierBuilder builder = CelVerifierFactory.newVerifier(CEL);
    IllegalArgumentException exception =
        assertThrows(
            IllegalArgumentException.class,
            () -> builder.setTimeout(Duration.ofSeconds(timeoutSeconds)));
    assertThat(exception).hasMessageThat().contains("Timeout must be strictly positive");
  }

  @Test
  public void isAlwaysTrue_expiredDeadline_throwsTimeout() throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile("true").getAst();
    CelVerifier verifier = checkedVerifier(CEL).setTimeout(Duration.ofNanos(1)).build();

    CelVerificationException thrown =
        assertThrows(CelVerificationException.class, () -> verifier.isAlwaysTrue(ast));

    assertThat(thrown).hasMessageThat().contains("Verification timed out");
  }

  @Test
  public void isSatisfiable_divisionByZero_failsInCelWithErrors() throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile("1 / 0 == 5").getAst();

    CelVerificationResult result = VERIFIER.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VIOLATED);
  }

  @Test
  public void isSatisfiable_timeoutReached_throwsCelVerificationException() throws Exception {
    Cel customCel =
        CelFactory.plannerCelBuilder()
            .addVar("d1", SimpleType.DOUBLE)
            .addVar("d2", SimpleType.DOUBLE)
            .addVar("d3", SimpleType.DOUBLE)
            .addVar("d4", SimpleType.DOUBLE)
            .build();
    // Long enough for translation to finish so Z3's solver timeout parameter is exercised.
    CelVerifier timeoutVerifier =
        checkedVerifier(customCel).setTimeout(Duration.ofMillis(150)).build();

    // An overly complex double multiplication to guarantee Z3 FPA theory solver timeouts.
    CelAbstractSyntaxTree ast =
        customCel
            .compile(
                "d1 * d2 * d3 * d4 * d1 * d2 * d3 * d4 * d1 * d2 * d3 * d4 * d1 * d2 * d3 * d4 =="
                    + " 9429185123491285.0 && d1 > 1.0 && d2 > 1.0 && d3 > 1.0 && d4 > 1.0")
            .getAst();

    CelVerificationException e =
        assertThrows(CelVerificationException.class, () -> timeoutVerifier.isSatisfiable(ast));
    assertThat(e).hasMessageThat().containsMatch("timeout|canceled");
  }

  @Test
  public void addFunctionAxioms_iterable_addsToAxioms() throws Exception {
    CelFunctionDecl dummyFunctionDecl =
        CelFunctionDecl.newFunctionDeclaration(
            "dummy", CelOverloadDecl.newGlobalOverload("dummy_overload", SimpleType.INT));
    CelCompiler celCompiler =
        CEL.toCompilerBuilder()
            .setContainer(CelContainer.ofName("cel.expr.conformance.proto3"))
            .addFunctionDeclarations(dummyFunctionDecl)
            .build();
    CelZ3FunctionAxiom dummyAxiom =
        CelZ3FunctionAxiom.newBuilder(dummyFunctionDecl)
            .addOverloadTranslator(
                "dummy_overload",
                (ctx, typeSystem, constraintSink, unwrappedArgs, argApproximations) ->
                    Optional.of(
                        CelZ3OverloadResult.create(
                            typeSystem.wrap(typeSystem.intCons(), ctx.mkInt(42)), ctx.mkFalse())))
            .build();
    CelVerifier verifier =
        CelVerifierZ3Impl.newBuilder(CEL).addFunctionAxioms(ImmutableList.of(dummyAxiom)).build();
    CelAbstractSyntaxTree ast = celCompiler.compile("dummy() == 42").getAst();
    CelVerificationResult result = verifier.isAlwaysTrue(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.VERIFIED);
  }

  @Test
  public void isAlwaysTrue_functionAxiomWithErrorArgument_bubblesUpError() throws Exception {
    CelFunctionDecl dummyFunctionDecl =
        CelFunctionDecl.newFunctionDeclaration(
            "dummy",
            CelOverloadDecl.newGlobalOverload("dummy_overload", SimpleType.DYN, SimpleType.DYN));
    CelZ3FunctionAxiom dummyAxiom =
        CelZ3FunctionAxiom.newBuilder(dummyFunctionDecl)
            .addUnaryOverloadTranslator(
                "dummy_overload",
                (ctx, typeSystem, constraintSink, arg) -> Optional.of(typeSystem.mkInt(42)))
            .build();
    CelVerifier verifier =
        CelVerifierZ3Impl.newBuilder(CEL).addFunctionAxioms(ImmutableList.of(dummyAxiom)).build();
    CelCompiler celCompiler =
        CEL.toCompilerBuilder()
            .setContainer(CelContainer.ofName("cel.expr.conformance.proto3"))
            .addFunctionDeclarations(dummyFunctionDecl)
            .build();

    // dummy(x / x) == 42. If x == 0, x / x is Error.
    // If the axiom bubbling works, dummy(Error) evaluates to Error, so the whole expression is
    // Error (not always true).
    // If the axiom bubbling is missing, dummy(Error) evaluates to 42, so 42 == 42 is always true.
    CelAbstractSyntaxTree ast = celCompiler.compile("dummy(x / x) == 42").getAst();
    CelVerificationResult result = verifier.isAlwaysTrue(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.VIOLATED);
    assertThat(result.message()).contains("x = 0");
  }

  @Test
  public void addFunctionAxioms_axiomHandlesNothing_fallsBackToUninterpretedFunction()
      throws Exception {
    CelFunctionDecl dummyAddDecl =
        CelFunctionDecl.newFunctionDeclaration(
            "dummy_add",
            CelOverloadDecl.newGlobalOverload(
                "dummy_add_overload", SimpleType.INT, SimpleType.INT, SimpleType.INT));
    CelZ3FunctionAxiom dummyAxiom =
        CelZ3FunctionAxiom.newBuilder(dummyAddDecl)
            .addBinaryOverloadTranslator(
                "dummy_add_overload",
                (ctx, typeSystem, constraintSink, arg1, arg2) -> Optional.empty())
            .build();
    Cel cel = CelFactory.plannerCelBuilder().addFunctionDeclarations(dummyAddDecl).build();
    CelVerifier verifier =
        CelVerifierZ3Impl.newBuilder(cel).addFunctionAxioms(ImmutableList.of(dummyAxiom)).build();

    CelAbstractSyntaxTree ast = cel.compile("dummy_add(1, 1) == 2").getAst();
    CelVerificationResult result = verifier.isAlwaysTrue(ast);

    // Falls back to an uninterpreted function since it was not translated
    // (thus comes back as inconclusive due to being an approximation)
    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
  }

  private enum TernaryApproxTestCase {
    APPROX_FIRST("dummy_ternary(uninterpreted_int(), 0, 0) == 99"),
    APPROX_SECOND("dummy_ternary(0, uninterpreted_int(), 0) == 99"),
    APPROX_THIRD("dummy_ternary(0, 0, uninterpreted_int()) == 99");

    final String expr;

    TernaryApproxTestCase(String expr) {
      this.expr = expr;
    }
  }

  @Test
  public void addFunctionAxioms_ternaryOverload_approximation_inconclusive(
      @TestParameter TernaryApproxTestCase testCase) throws Exception {
    CelFunctionDecl dummyDecl =
        CelFunctionDecl.newFunctionDeclaration(
            "dummy_ternary",
            CelOverloadDecl.newGlobalOverload(
                "dummy_ternary_overload",
                SimpleType.INT,
                SimpleType.INT,
                SimpleType.INT,
                SimpleType.INT));
    CelZ3FunctionAxiom dummyAxiom =
        CelZ3FunctionAxiom.newBuilder(dummyDecl)
            .addTernaryOverloadTranslator(
                "dummy_ternary_overload",
                (ctx, ts, sink, arg1, arg2, arg3) ->
                    Optional.of(
                        ts.wrapInt(
                            (IntExpr)
                                ctx.mkAdd(ts.getInt(arg1), ts.getInt(arg2), ts.getInt(arg3)))))
            .build();

    CelFunctionDecl uninterpretedIntDecl =
        CelFunctionDecl.newFunctionDeclaration(
            "uninterpreted_int",
            CelOverloadDecl.newGlobalOverload("uninterpreted_int_overload", SimpleType.INT));
    Cel cel =
        CelFactory.plannerCelBuilder()
            .addFunctionDeclarations(dummyDecl)
            .addFunctionDeclarations(uninterpretedIntDecl)
            .build();
    CelVerifier verifier =
        CelVerifierZ3Impl.newBuilder(cel).addFunctionAxioms(ImmutableList.of(dummyAxiom)).build();

    CelAbstractSyntaxTree ast = cel.compile(testCase.expr).getAst();
    CelVerificationResult result = verifier.isAlwaysTrue(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
  }

  @Test
  public void addFunctionAxioms_heterogeneousArguments_checksAllTypes() throws Exception {
    // Tests that the typeGuard is applied correctly to all arguments (including index 0).
    CelFunctionDecl dummyDecl =
        CelFunctionDecl.newFunctionDeclaration(
            "dummy_func",
            CelOverloadDecl.newGlobalOverload(
                "dummy_func_list",
                SimpleType.INT,
                ListType.create(SimpleType.DYN),
                ListType.create(SimpleType.DYN)),
            CelOverloadDecl.newGlobalOverload(
                "dummy_func_int", SimpleType.INT, SimpleType.INT, ListType.create(SimpleType.DYN)));
    CelZ3FunctionAxiom dummyAxiom =
        CelZ3FunctionAxiom.newBuilder(dummyDecl)
            .addBinaryOverloadTranslator(
                "dummy_func_list",
                (ctx, typeSystem, constraintSink, arg1, arg2) ->
                    Optional.of(typeSystem.wrap(typeSystem.intCons(), ctx.mkInt(1))))
            .addBinaryOverloadTranslator(
                "dummy_func_int",
                (ctx, typeSystem, constraintSink, arg1, arg2) ->
                    Optional.of(typeSystem.wrap(typeSystem.intCons(), ctx.mkInt(2))))
            .build();
    Cel cel =
        CelFactory.plannerCelBuilder()
            .addVar("int_var", SimpleType.INT)
            .addFunctionDeclarations(dummyDecl)
            .build();
    CelVerifier verifier =
        CelVerifierZ3Impl.newBuilder(cel).addFunctionAxioms(ImmutableList.of(dummyAxiom)).build();
    // The call dummy_func(int_var, [1]) should match dummy_func_int, returning 2.
    // If index 0 type check is skipped, it will match dummy_func_list, returning 1.
    CelAbstractSyntaxTree ast =
        cel.compile("int_var == 1 ? dummy_func(int_var, [1]) == 2 : true").getAst();

    CelVerificationResult result = verifier.isAlwaysTrue(ast);

    assertWithMessage(result.message())
        .that(result.status())
        .isEqualTo(VerificationStatus.VERIFIED);
  }

  @Test
  public void addFunctionAxioms_duplicateFunctionNames_throwsException() throws Exception {
    CelFunctionDecl dummyDecl1 =
        CelFunctionDecl.newFunctionDeclaration(
            "dummy_func",
            CelOverloadDecl.newGlobalOverload("dummy_func_int", SimpleType.INT, SimpleType.INT));
    CelFunctionDecl dummyDecl2 =
        CelFunctionDecl.newFunctionDeclaration(
            "dummy_func",
            CelOverloadDecl.newGlobalOverload(
                "dummy_func_list", SimpleType.INT, ListType.create(SimpleType.DYN)));

    CelZ3FunctionAxiom dummyAxiom1 =
        CelZ3FunctionAxiom.newBuilder(dummyDecl1)
            .addUnaryOverloadTranslator(
                "dummy_func_int",
                (ctx, typeSystem, constraintSink, arg) ->
                    Optional.of(typeSystem.wrap(typeSystem.intCons(), ctx.mkInt(1))))
            .build();
    CelZ3FunctionAxiom dummyAxiom2 =
        CelZ3FunctionAxiom.newBuilder(dummyDecl2)
            .addUnaryOverloadTranslator(
                "dummy_func_list",
                (ctx, typeSystem, constraintSink, arg) ->
                    Optional.of(typeSystem.wrap(typeSystem.intCons(), ctx.mkInt(2))))
            .build();

    CelVerifierZ3Impl.Builder builder =
        CelVerifierZ3Impl.newBuilder(CEL)
            .addFunctionAxioms(ImmutableList.of(dummyAxiom1, dummyAxiom2));

    IllegalArgumentException exception =
        assertThrows(IllegalArgumentException.class, builder::build);

    assertThat(exception).hasMessageThat().contains("dummy_func");
  }

  @Test
  public void addFunctionAxioms_allPrimitiveTypes_checksAllTypes() throws Exception {
    CelFunctionDecl dummyDecl =
        CelFunctionDecl.newFunctionDeclaration(
            "dummy_all_types",
            CelOverloadDecl.newGlobalOverload(
                "dummy_all_types_overload",
                SimpleType.BOOL,
                SimpleType.UINT,
                SimpleType.DOUBLE,
                SimpleType.BOOL,
                SimpleType.STRING,
                SimpleType.BYTES,
                StructTypeReference.create("test.Message"),
                TypeType.create(SimpleType.DYN)));
    CelZ3FunctionAxiom dummyAxiom =
        CelZ3FunctionAxiom.newBuilder(dummyDecl)
            .addOverloadTranslator(
                "dummy_all_types_overload",
                (ctx, typeSystem, constraintSink, unwrappedArgs, argApproximations) ->
                    Optional.of(
                        CelZ3OverloadResult.create(
                            typeSystem.wrap(typeSystem.boolCons(), ctx.mkTrue()), ctx.mkFalse())))
            .build();
    Cel cel =
        CelFactory.plannerCelBuilder()
            .addVar("uint_var", SimpleType.UINT)
            .addVar("double_var", SimpleType.DOUBLE)
            .addVar("bool_var", SimpleType.BOOL)
            .addVar("string_var", SimpleType.STRING)
            .addVar("bytes_var", SimpleType.BYTES)
            .addVar("msg_var", StructTypeReference.create("test.Message"))
            .addVar("type_var", TypeType.create(SimpleType.DYN))
            .addFunctionDeclarations(dummyDecl)
            .build();
    CelVerifier verifier =
        CelVerifierZ3Impl.newBuilder(cel).addFunctionAxioms(ImmutableList.of(dummyAxiom)).build();
    CelAbstractSyntaxTree ast =
        cel.compile(
                "dummy_all_types(uint_var, double_var, bool_var, string_var, bytes_var, msg_var,"
                    + " type_var) == true")
            .getAst();

    CelVerificationResult result = verifier.isAlwaysTrue(ast);
    assertWithMessage(result.message())
        .that(result.status())
        .isEqualTo(VerificationStatus.VERIFIED);
    CelAbstractSyntaxTree badTypeAst =
        cel.compile(
                "dummy_all_types(uint_var, double_var, bool_var, string_var, bytes_var, msg_var,"
                    + " dyn('int')) == true")
            .getAst();
    assertThat(verifier.isAlwaysTrue(badTypeAst).status()).isEqualTo(VerificationStatus.VIOLATED);
  }

  @Test
  public void isAlwaysTrue_nanAndInfinityConstants_isFalse(
      @TestParameter({
            "request.single_double == double('NaN')",
            "request.single_double == double('Infinity')",
            "request.single_double == double('-Infinity')"
          })
          String expr)
      throws Exception {
    // There are no string literals for NaN or Infinity in CEL. We constant fold these expressions
    // to produce the constant values in the optimized AST.
    CelOptimizer optimizer =
        CelOptimizerFactory.standardCelOptimizerBuilder(CEL)
            .addAstOptimizers(ConstantFoldingOptimizer.getInstance())
            .build();
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();
    CelAbstractSyntaxTree optimizedAst = optimizer.optimize(ast);

    assertExact(VERIFIER.isAlwaysTrue(optimizedAst), VerificationStatus.VIOLATED);
  }

  @Test
  public void isAlwaysTrue_nanAndInfinityConstants_tautology(
      @TestParameter({
            "double('Infinity') == double('Infinity')",
            "double('-Infinity') == double('-Infinity')",
            "double('Infinity') > double('-Infinity')",
            "double('NaN') != double('NaN')"
          })
          String expr)
      throws Exception {
    CelOptimizer optimizer =
        CelOptimizerFactory.standardCelOptimizerBuilder(CEL)
            .addAstOptimizers(ConstantFoldingOptimizer.getInstance())
            .build();
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();
    CelAbstractSyntaxTree optimizedAst = optimizer.optimize(ast);

    assertThat(VERIFIER.isAlwaysTrue(optimizedAst).status()).isEqualTo(VerificationStatus.VERIFIED);
  }

  @Test
  public void isSatisfiable_typeVariable_mayHoldAnyType() throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile("type_var == int").getAst();

    // The planner can't evaluate a variable typed type(dyn), so the runtime can't check witnesses.
    CelVerificationResult result = UNCHECKED_VERIFIER.isSatisfiable(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.VERIFIED);
  }

  @Test
  public void isAlwaysTrue_blockIndexLiteralPastUnrollLimit_verified(
      @TestParameter({
            "[1, 2, 3, 4, 5, 6].all(x, x > 0) && [1, 2, 3, 4, 5, 6].exists(x, x == 6)",
            "{1: 0, 2: 0, 3: 0, 4: 0, 5: 0, 6: 0}.all(k, k > 0)"
                + " && {1: 0, 2: 0, 3: 0, 4: 0, 5: 0, 6: 0}.exists(k, k == 6)"
          })
          String expr)
      throws Exception {
    CelOptimizer optimizer =
        CelOptimizerFactory.standardCelOptimizerBuilder(CEL)
            .addAstOptimizers(SubexpressionOptimizer.getInstance())
            .build();
    CelAbstractSyntaxTree ast = optimizer.optimize(CEL.compile(expr).getAst());

    CelVerificationResult result = UNCHECKED_VERIFIER.isAlwaysTrue(ast);

    assertThat(result.status()).isEqualTo(VerificationStatus.VERIFIED);
  }

  @FunctionalInterface
  @Immutable
  private interface VerifierCall {
    CelVerificationResult call(CelVerifier verifier) throws Exception;
  }

  private static VerifierCall alwaysTrue(String expr) {
    return v -> v.isAlwaysTrue(ZERO_CEL.compile(expr).getAst());
  }

  private static VerifierCall satisfiable(String expr) {
    return v -> v.isSatisfiable(ZERO_CEL.compile(expr).getAst());
  }

  // Models `zero(x)` as `value`.
  private static CelZ3FunctionAxiom zeroAxiom(long value) {
    return CelZ3FunctionAxiom.newBuilder(ZERO_DECL)
        .addUnaryOverloadTranslator(
            "zero_int",
            (ctx, typeSystem, constraintSink, arg) -> Optional.of(typeSystem.mkInt(value)))
        .build();
  }

  private static VerifierCall equivalent(String exprA, String exprB) {
    return v ->
        v.verifyEquivalence(ZERO_CEL.compile(exprA).getAst(), ZERO_CEL.compile(exprB).getAst());
  }

  private enum CegarTestCase {
    COUNTEREXAMPLE_CONFIRMED(
        alwaysTrue("zero(x) == 1"),
        VerificationStatus.VIOLATED,
        "Condition is not always true. The CEL runtime confirmed a counterexample the verifier"
            + " approximated. Counterexample input:"),
    ERROR_COUNTEREXAMPLE_CONFIRMED(
        alwaysTrue("zero(x) / zero(x) == 1"),
        VerificationStatus.VIOLATED,
        "The CEL runtime confirmed a counterexample the verifier approximated."),
    // `0 + 'a'` has no overload at runtime.
    DISPATCH_ERROR_COUNTEREXAMPLE_CONFIRMED(
        alwaysTrue("dyn(zero(x)) + 'a' == 'a'"),
        VerificationStatus.VIOLATED,
        "The CEL runtime confirmed a counterexample the verifier approximated."),
    BAD_FORMAT_COUNTEREXAMPLE_CONFIRMED(
        alwaysTrue("int('abc') == zero(x)"),
        VerificationStatus.VIOLATED,
        "The CEL runtime confirmed a counterexample the verifier approximated."),
    EXACT_COUNTEREXAMPLE(
        alwaysTrue("x != 1"),
        VerificationStatus.VIOLATED,
        "Condition is not always true. Counterexample input:"),
    SATISFYING_INPUT_CONFIRMED(
        satisfiable("zero(x) == 0"),
        VerificationStatus.VERIFIED,
        "Condition is satisfiable. The CEL runtime confirmed a satisfying input the verifier"
            + " approximated. Satisfying input:"),
    DIVERGENCE_CONFIRMED(
        equivalent("zero(x)", "1"),
        VerificationStatus.VIOLATED,
        "Equivalence violation detected. The CEL runtime confirmed a divergence the verifier"
            + " approximated. Counterexample input:"),
    // Maps can't have numerically equal keys, or bytes keys.
    NUMERICALLY_EQUAL_KEYS(
        satisfiable(
            "zero(x) == 0 && 0 in dyn_int_map && 0u in dyn_int_map"
                + " && dyn_int_map[0] != dyn_int_map[0u]"),
        VerificationStatus.INCONCLUSIVE,
        "Potential satisfying input:"),
    BYTES_KEY(
        satisfiable("zero(x) == 0 && b'a' in dyn_int_map"),
        VerificationStatus.INCONCLUSIVE,
        "Potential satisfying input:"),
    NEGATIVE_KEY(
        satisfiable("zero(x) == 0 && -1 in dyn_int_map"),
        VerificationStatus.VERIFIED,
        "The CEL runtime confirmed a satisfying input the verifier approximated."),
    // Proto message inputs aren't exact witness values yet.
    INEXACT_WITNESS(
        alwaysTrue("zero(test_all_types.single_int64) == 1"),
        VerificationStatus.INCONCLUSIVE,
        "Potential counterexample input:");

    private final VerifierCall call;
    private final VerificationStatus status;
    private final String message;

    CegarTestCase(VerifierCall call, VerificationStatus status, String message) {
      this.call = call;
      this.status = status;
      this.message = message;
    }
  }

  @Test
  public void cegar_checksWitnessWithRuntime(@TestParameter CegarTestCase testCase)
      throws Exception {
    CelVerifier verifier = checkedVerifier(ZERO_CEL).build();

    CelVerificationResult result = testCase.call.call(verifier);

    assertThat(result.status()).isEqualTo(testCase.status);
    assertThat(result.message()).contains(testCase.message);
  }

  private enum RefutedCegarTestCase {
    COUNTEREXAMPLE(alwaysTrue("zero(x) == 0")),
    SATISFYING_INPUT(satisfiable("zero(x) == 1")),
    DIVERGENCE(equivalent("zero(x)", "0")),
    // Both sides divide by zero at runtime, and all errors are one value.
    ERROR_DIVERGENCE(equivalent("zero(x) / zero(x)", "1 / zero(x)"));

    private final VerifierCall call;

    RefutedCegarTestCase(VerifierCall call) {
      this.call = call;
    }
  }

  @Test
  public void cegar_runtimeRefutesWitness_omitsIt(@TestParameter RefutedCegarTestCase testCase)
      throws Exception {
    CelVerifier verifier = checkedVerifier(ZERO_CEL).build();

    CelVerificationResult result = testCase.call.call(verifier);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
    assertThat(result.message()).endsWith("doesn't model exactly: calls to `zero`.");
    assertThat(result.witness()).isEmpty();
  }

  private static final CelFunctionDecl MAYBE_DECL =
      CelFunctionDecl.newFunctionDeclaration(
          "maybe", CelOverloadDecl.newGlobalOverload("maybe_int", SimpleType.BOOL, SimpleType.INT));

  private enum NotAttemptedCegarTestCase {
    OFF(CelVerifierFactory.newVerifier(ZERO_CEL).build()),
    UNKNOWN_IDENTIFIERS(checkedVerifier(ZERO_CEL).addUnknownIdentifier("unknown_var").build());

    private final CelVerifier verifier;

    NotAttemptedCegarTestCase(CelVerifier verifier) {
      this.verifier = verifier;
    }
  }

  @Test
  public void cegar_notAttempted_staysInconclusive(
      @TestParameter NotAttemptedCegarTestCase testCase) throws Exception {
    CelVerificationResult result =
        testCase.verifier.isAlwaysTrue(ZERO_CEL.compile("zero(x) == 1").getAst());

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
    assertThat(result.message()).doesNotContain("CEL runtime");
  }

  private enum CantEvaluateCegarTestCase {
    UNBOUND_FUNCTION(UNBOUND_ZERO_CEL, "zero(x) == 1", "No matching overload for function 'zero'"),
    LATE_BOUND_FUNCTION(
        UNBOUND_ZERO_CEL.toCelBuilder().addLateBoundFunctions("zero").build(),
        "zero(x) == 1",
        "No matching overload for function 'zero'"),
    // The runtime's iteration limit isn't a CEL error.
    ITERATION_LIMIT(
        ZERO_CEL
            .toCelBuilder()
            .setOptions(CelOptions.current().comprehensionMaxIterations(0).build())
            .build(),
        "[1].all(i, zero(i) == 0)",
        "Iteration budget exceeded"),
    // Async bindings fail with an internal error when evaluated synchronously.
    ASYNC_FUNCTION(
        UNBOUND_ZERO_CEL
            .toCelBuilder()
            .addFunctionBindings(CelFunctionBinding.fromAsync("zero_int", Long.class, x -> null))
            .build(),
        "zero(x) == 1",
        "evaluated in synchronous mode"),
    NULL_RESULT(
        CEL.toCelBuilder()
            .addFunctionDeclarations(MAYBE_DECL)
            .addFunctionBindings(CelFunctionBinding.from("maybe_int", Long.class, x -> null))
            .build(),
        "maybe(x)",
        "a function returned null"),
    UNKNOWN_RESULT(
        CEL.toCelBuilder()
            .addFunctionDeclarations(MAYBE_DECL)
            .addFunctionBindings(
                CelFunctionBinding.from("maybe_int", Long.class, x -> CelUnknownSet.create(1L)))
            .build(),
        "maybe(x)",
        "it evaluated to unknowns");

    private final Cel cel;
    private final String expr;
    private final String reason;

    CantEvaluateCegarTestCase(Cel cel, String expr, String reason) {
      this.cel = cel;
      this.expr = expr;
      this.reason = reason;
    }
  }

  @Test
  public void cegar_cantEvaluate_saysWhy(@TestParameter CantEvaluateCegarTestCase testCase)
      throws Exception {
    CelVerifier verifier = checkedVerifier(testCase.cel).build();

    CelVerificationResult result =
        verifier.isAlwaysTrue(testCase.cel.compile(testCase.expr).getAst());

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
    assertThat(result.message())
        .containsMatch(
            "The CEL runtime couldn't check it: .*\\. (Potential counterexample input:|\\(The)");
    assertThat(result.message()).contains(testCase.reason);
  }

  @Test
  public void cegar_exactMatchCantEvaluate_saysWhy() throws Exception {
    // Models `zero(x)` as 0, but the runtime has no binding for it.
    CelVerifier verifier =
        CelVerifierZ3Impl.newBuilder(UNBOUND_ZERO_CEL)
            .addFunctionAxioms(zeroAxiom(0))
            .enableCegar(true)
            .build();

    CelVerificationResult result =
        verifier.isAlwaysTrue(UNBOUND_ZERO_CEL.compile("zero(x) == 1").getAst());

    assertThat(result.status()).isEqualTo(VerificationStatus.VIOLATED);
    assertThat(result.message())
        .containsMatch(
            "Condition is not always true\\. The CEL runtime couldn't check it: .*No matching"
                + " overload for function 'zero'.*\\. Counterexample input:");
  }

  private enum RefutedExactMatchTestCase {
    COUNTEREXAMPLE(alwaysTrue("zero(x) == 0"), "a counterexample the verifier found."),
    SATISFYING_INPUT(satisfiable("zero(x) == 1"), "a satisfying input the verifier found."),
    DIVERGENCE(equivalent("zero(x)", "0"), "a divergence the verifier found.");

    private final VerifierCall call;
    private final String message;

    RefutedExactMatchTestCase(VerifierCall call, String message) {
      this.call = call;
      this.message = message;
    }
  }

  @Test
  public void cegar_runtimeDisagreesWithExactMatch_inconclusive(
      @TestParameter RefutedExactMatchTestCase testCase) throws Exception {
    // Models `zero(x)` as 1, which the runtime disagrees with.
    CelVerifier verifier =
        CelVerifierZ3Impl.newBuilder(ZERO_CEL)
            .addFunctionAxioms(zeroAxiom(1))
            .enableCegar(true)
            .build();

    CelVerificationResult result = testCase.call.call(verifier);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
    assertThat(result.message())
        .isEqualTo("Inconclusive: the CEL runtime disagrees with " + testCase.message);
    assertThat(result.witness()).isEmpty();
  }

  @Test
  public void translateFunctionCall_staticallyResolved_skipsDeadOverloads() throws Exception {
    CelFunctionDecl spyFuncDecl =
        CelFunctionDecl.newFunctionDeclaration(
            "spy_func",
            CelOverloadDecl.newGlobalOverload("spy_func_int", SimpleType.BOOL, SimpleType.INT),
            CelOverloadDecl.newGlobalOverload(
                "spy_func_string", SimpleType.BOOL, SimpleType.STRING));

    List<String> requestedTranslations = new ArrayList<>();
    @SuppressWarnings("Immutable") // test only
    class SpyTranslator implements CelZ3OverloadTranslator {
      private final String overloadId;

      SpyTranslator(String overloadId) {
        this.overloadId = overloadId;
      }

      @Override
      public Optional<CelZ3OverloadResult> translate(
          Context ctx,
          CelZ3TypeSystem typeSystem,
          Consumer<BoolExpr> constraintSink,
          List<Expr<?>> unwrappedArgs,
          List<BoolExpr> argApproximations) {
        requestedTranslations.add(overloadId);
        return Optional.of(
            CelZ3OverloadResult.create(typeSystem.wrapBool(ctx.mkTrue()), ctx.mkFalse()));
      }
    }

    CelZ3FunctionAxiom spyAxiom =
        CelZ3FunctionAxiom.newBuilder(spyFuncDecl)
            .addOverloadTranslator("spy_func_int", new SpyTranslator("spy_func_int"))
            .addOverloadTranslator("spy_func_string", new SpyTranslator("spy_func_string"))
            .build();

    Cel cel = CelFactory.plannerCelBuilder().addFunctionDeclarations(spyFuncDecl).build();
    CelVerifier verifier = CelVerifierZ3Impl.newBuilder(cel).addFunctionAxioms(spyAxiom).build();

    CelAbstractSyntaxTree ast = cel.compile("spy_func(42) == true").getAst();

    verifier.isSatisfiable(ast);

    assertThat(requestedTranslations).containsExactly("spy_func_int");
  }

  private static CelAstToZ3Translator newTranslator(Context ctx) {
    return new CelAstToZ3Translator(
        ctx,
        /* comprehensionUnrollLimit= */ 3,
        /* unknownIdentifiers= */ ImmutableSet.of(),
        CelZ3FunctionRegistry.create(CelZ3StandardAxioms.functionAxioms()),
        /* typeProvider= */ CEL.getTypeProvider(),
        /* descriptorPool= */ CEL.getDescriptorPool(),
        /* parameterizeUnknowns= */ false);
  }

  @Test
  public void getNumericEqualityWithConstant_skipsIntForDouble() throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile("d == 5.0").getAst();
    try (Context ctx = new Context()) {
      CelAstToZ3Translator translator = newTranslator(ctx);

      Expr<?> result = translator.translate(ast).z3Expr();
      String resultString = result.toString();

      assertThat(resultString).doesNotContain("getInt");
      assertThat(resultString).doesNotContain("getUint");
      assertThat(resultString).contains("getDouble");
    }
  }

  @Test
  public void getNumericEqualityWithConstant_skipsDoubleForInt() throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile("x == 5").getAst();
    try (Context ctx = new Context()) {
      CelAstToZ3Translator translator = newTranslator(ctx);

      Expr<?> result = translator.translate(ast).z3Expr();
      String resultString = result.toString();

      assertThat(resultString).contains("getInt");
    }
  }

  @Test
  public void recordApproximation_falseCondition_returnsFalseDirectly() {
    try (Context ctx = new Context()) {
      CelAstToZ3Translator translator = newTranslator(ctx);

      BoolExpr term = translator.recordApproximation("test", ctx.mkFalse());

      assertThat(term.isFalse()).isTrue();
      assertThat(translator.getTypeConstraints()).isEmpty();
    }
  }

  @Test
  public void isAlwaysTrue_listLiteralWithinUnrollLimitWithExactElements_isExact(
      @TestParameter({
            "dyn([1, 2, 3]) != ['bad', 2, 3]",
            "dyn([1, 2, 3, 4]) != [1, 2, 3, 'bad']",
            "dyn([x == 1]) != ['bad']",
            "dyn([dyn(x)]) != [{'k': 1}]",
            "size(int_list) <= 3 ? dyn([int_list]) != [[1, 2, 'bad']] : true",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    CelVerificationResult result =
        CelVerifierFactory.newVerifier(CEL)
            .setComprehensionUnrollLimit(3)
            .build()
            .isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void isAlwaysTrue_listLiteralHoldingTruncatedList_inconclusive() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile("size(int_list) == 4 ? dyn([int_list]) != [[1, 2, 3, 'bad']] : true").getAst();

    CelVerificationResult result =
        CelVerifierFactory.newVerifier(CEL)
            .setComprehensionUnrollLimit(3)
            .build()
            .isAlwaysTrue(ast);

    assertInconclusive(
        result,
        /* candidate= */ "a counterexample",
        "lists and maps longer than the unroll limit (3)");
  }

  @Test
  public void isAlwaysTrue_largeListCounterexample_truncatesOutput() throws Exception {
    Cel cel =
        CelFactory.plannerCelBuilder()
            .addVar("large_list", ListType.create(SimpleType.INT))
            .build();
    StringBuilder listLiteral = new StringBuilder("[");
    for (int i = 0; i < 20; i++) {
      listLiteral.append("1");
      if (i < 19) {
        listLiteral.append(", ");
      }
    }
    listLiteral.append("]");

    CelAbstractSyntaxTree ast = cel.compile("!(large_list == " + listLiteral + ")").getAst();
    CelVerifier verifier = checkedVerifier(cel).setTimeout(Duration.ofSeconds(10)).build();

    CelVerificationResult result = verifier.isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VIOLATED);
    assertThat(result.message()).contains("... (5 more elements)");
  }

  @Test
  public void isAlwaysTrue_largeMapCounterexample_truncatesOutput() throws Exception {
    Cel cel =
        CelFactory.plannerCelBuilder()
            .addVar("large_map", MapType.create(SimpleType.INT, SimpleType.INT))
            .build();
    StringBuilder mapLiteral = new StringBuilder("{");
    for (int i = 0; i < 20; i++) {
      mapLiteral.append(i).append(": 1");
      if (i < 19) {
        mapLiteral.append(", ");
      }
    }
    mapLiteral.append("}");

    CelAbstractSyntaxTree ast = cel.compile("!(large_map == " + mapLiteral + ")").getAst();
    CelVerifier verifier = checkedVerifier(cel).setTimeout(Duration.ofSeconds(10)).build();

    CelVerificationResult result = verifier.isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VIOLATED);
    assertThat(result.message()).contains("... (5 more entries)");
  }

  @Test
  public void counterexample_messageTwoFieldsFormatted() throws Exception {
    Cel cel =
        CelFactory.plannerCelBuilder()
            .setContainer(CelContainer.ofName("cel.expr.conformance.proto3"))
            .addMessageTypes(TestAllTypes.getDescriptor())
            .addVar("msg", StructTypeReference.create("cel.expr.conformance.proto3.TestAllTypes"))
            .setTypeProvider(TYPE_PROVIDER)
            .build();
    CelAbstractSyntaxTree ast =
        cel.compile("!(msg == TestAllTypes{single_int32: 1, single_int64: 2})").getAst();

    CelVerificationResult result = checkedVerifier(cel).build().isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VIOLATED);
    assertThat(result.message()).contains("single_int32: 1");
    assertThat(result.message()).contains("single_int64: 2");
  }

  @Test
  public void isAlwaysTrue_customComprehensionWithTrueAccuInit() throws Exception {
    Cel cel =
        CelFactory.plannerCelBuilder()
            .addVar("dyn_list", ListType.create(SimpleType.DYN))
            .addMacros(
                CelMacro.newReceiverMacro(
                    "custom_fold",
                    1,
                    (exprFactory, target, arguments) ->
                        Optional.of(
                            exprFactory.fold(
                                "x",
                                target,
                                "accu",
                                exprFactory.newBoolLiteral(true),
                                exprFactory.newBoolLiteral(true),
                                exprFactory.newGlobalCall(
                                    Operator.LOGICAL_NOT.getFunction(),
                                    exprFactory.newIdentifier("accu")),
                                exprFactory.newIdentifier("accu")))))
            .build();
    CelAbstractSyntaxTree ast =
        cel.compile("dyn_list == [1, 2] ? dyn_list.custom_fold(x) == true : true").getAst();
    CelVerifier verifier = checkedVerifier(cel).build();

    CelVerificationResult result = verifier.isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void isAlwaysTrue_customComprehensionWithLoopCondition_inconclusive() throws Exception {
    // first_elem() stops folding once the accumulator is set, so it returns 1 for [1, 2]. The loop
    // condition over a non-literal range is not modeled, so the verifier must not claim that the
    // result is the last element.
    CelAbstractSyntaxTree ast =
        CEL.compile("int_list == [1, 2] ? int_list.first_elem() == 2 : true").getAst();

    CelVerificationResult result = UNCHECKED_VERIFIER.isAlwaysTrue(ast);

    assertThat(result.reason())
        .isEqualTo(
            "Inconclusive: a counterexample may exist, but it depends on what the verifier doesn't"
                + " model exactly: comprehensions with a loop condition.");
  }

  @Test
  public void verifyImplication_dynRangeComprehensionInAssumption_inconclusive() throws Exception {
    CelVerificationResult result = verifyImplication(CEL, "dyn_var.exists(e, e == 1)", "x > 0");

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
    assertThat(result.reason())
        .isEqualTo(
            "Inconclusive: a counterexample may exist, but it depends on what the verifier doesn't"
                + " model exactly: comprehensions over `dyn` values.");
  }

  @Test
  public void verifyImplication_approximateAssertionUnderDynRangeComprehension_inconclusive()
      throws Exception {
    // f(x) == f(x) holds for the uninterpreted f, but the real f may error once the assumption
    // holds.
    CelCompiler celCompiler =
        CEL.toCompilerBuilder()
            .addFunctionDeclarations(
                CelFunctionDecl.newFunctionDeclaration(
                    "f",
                    CelOverloadDecl.newGlobalOverload("f_int", SimpleType.INT, SimpleType.INT)))
            .build();

    CelVerificationResult result =
        verifyImplication(celCompiler, "dyn_var.exists(e, e == 1)", "f(x) == f(x)");

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
    assertThat(result.reason())
        .isEqualTo(
            "Inconclusive: a counterexample may exist, but it depends on what the verifier doesn't"
                + " model exactly: comprehensions over `dyn` values, calls to `f`.");
  }

  @Test
  public void verifyImplication_loopExceedsLimit_inconclusive() throws Exception {
    CelAbstractSyntaxTree assumeAst = CEL.compile("int_list.all(x, x > 0)").getAst();
    CelAbstractSyntaxTree assertAst = CEL.compile("size(int_list) < 3 || int_list[2] > 0").getAst();
    CelVerifier verifier =
        CelVerifierFactory.newVerifier(CEL).setComprehensionUnrollLimit(2).build();

    CelVerificationResult result =
        ((CelVerifierZ3Impl) verifier)
            .verifyImplication(assumeAst, assertAst, ImmutableMap.of(), "Implication");

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
    assertThat(result.reason())
        .isEqualTo(
            "Inconclusive: a counterexample may exist, but it depends on what the verifier doesn't"
                + " model exactly: lists and maps longer than the unroll limit (2).");
  }

  @Test
  public void verifyImplication_emptyVariableInBoundSymbol_returnsViolated() throws Exception {
    CelAbstractSyntaxTree boundEmptyAst = CEL.compile("dyn(empty_msg)").getAst();
    CelAbstractSyntaxTree assumeAst = CEL.compile("x == 0").getAst();
    CelAbstractSyntaxTree assertAst = CEL.compile("x == 1").getAst();

    CelVerificationResult result =
        ((CelVerifierZ3Impl) UNCHECKED_VERIFIER)
            .verifyImplication(
                assumeAst, assertAst, ImmutableMap.of("bound_empty", boundEmptyAst), "Implication");

    assertWithMessage(result.message())
        .that(result.status())
        .isEqualTo(VerificationStatus.VIOLATED);
  }

  @Test
  public void verifyImplication_emptyReferenceOnlyInAssertion_returnsInconclusive()
      throws Exception {
    CelAbstractSyntaxTree boundAst = CEL.compile("dyn_var != 0").getAst();
    CelAbstractSyntaxTree assumeAst = CEL.compile("dyn_var != 0").getAst();
    CelAbstractSyntaxTree assertAst =
        CEL.compile("type(dyn_var) != google.protobuf.Empty").getAst();

    CelVerificationResult result =
        ((CelVerifierZ3Impl) UNCHECKED_VERIFIER)
            .verifyImplication(
                assumeAst, assertAst, ImmutableMap.of("bound_x", boundAst), "Implication");

    assertInconclusive(
        result,
        /* candidate= */ "a counterexample",
        /* expectedSources= */ "whether google.protobuf.Empty converts to {}");
  }

  @Test
  public void verifyImplication_exactUnknownAssumption_verified() throws Exception {
    // b && !b is never true; with b unknown it is an exact unknown, not an unmodeled result.
    CelVerifierZ3Impl verifier =
        (CelVerifierZ3Impl) CelVerifierFactory.newVerifier(CEL).addUnknownIdentifier("b").build();

    CelVerificationResult result =
        verifier.verifyImplication(
            CEL.compile("b && !b").getAst(),
            CEL.compile("dyn_var.exists(e, e == 1)").getAst(),
            ImmutableMap.of(),
            "Implication");

    assertWithMessage(result.message())
        .that(result.status())
        .isEqualTo(VerificationStatus.VERIFIED);
  }

  @Test
  public void isSatisfiable_exactUnknownBesideUnmodeledComprehension_violated() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile("(false && int_list.first_elem() == 1) || (b && !b)").getAst();
    CelVerifier verifier = CelVerifierFactory.newVerifier(CEL).addUnknownIdentifier("b").build();

    CelVerificationResult result = verifier.isSatisfiable(ast);

    assertWithMessage(result.message())
        .that(result.status())
        .isEqualTo(VerificationStatus.VIOLATED);
  }

  private enum HoldingImplicationTestCase {
    ASSERTION_ALWAYS_TRUE("dyn_var.exists(e, e == 1)", "true"),
    ASSUMPTION_NEVER_TRUE("x > 0 && x < 0", "dyn_var.exists(e, e == 1)"),
    ASSERTION_IMPLIED_BY_REST_OF_ASSUMPTION("dyn_var.exists(e, e == 1) && x > 0", "x > 0"),
    // x < d is false when d is NaN.
    SYMBOLIC_NAN_CROSS_NUMERIC_COMPARISON("d != d", "!(x < d)");

    private final String assume;
    private final String assertion;

    HoldingImplicationTestCase(String assume, String assertion) {
      this.assume = assume;
      this.assertion = assertion;
    }
  }

  @Test
  public void verifyImplication_verified(@TestParameter HoldingImplicationTestCase testCase)
      throws Exception {
    CelVerificationResult result = verifyImplication(CEL, testCase.assume, testCase.assertion);

    assertWithMessage(result.message())
        .that(result.status())
        .isEqualTo(VerificationStatus.VERIFIED);
  }

  @Test
  public void isSatisfiable_maskedByBmcButAlwaysFalse_returnsFailed() throws Exception {
    // The expression is false regardless of what the comprehension evaluates to.
    // The verifier should not be pessimistic and should return FAILED (not INCONCLUSIVE)
    // even though a loop is truncated.
    String expr = "int_list == [1, 2, 3, 4] ? int_list.exists(x, x == 42) && false : false";
    CelAbstractSyntaxTree ast = CEL.compile(expr).getAst();

    CelVerifier verifier = checkedVerifier(CEL).setComprehensionUnrollLimit(3).build();
    CelVerificationResult result = verifier.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VIOLATED);
  }

  @Test
  public void verifyEquivalence_maskedByBmcButAlwaysEqual_returnsVerified() throws Exception {
    // Both expressions are always equal (false) regardless of the comprehensions.
    // The verifier should return VERIFIED (not INCONCLUSIVE) even with truncation.
    String exprA = "int_list == [1, 2, 3, 4] ? int_list.all(x, x > 0) && false : false";
    String exprB = "int_list == [1, 2, 3, 4] ? int_list.all(x, x > 1) && false : false";
    CelAbstractSyntaxTree astA = CEL.compile(exprA).getAst();
    CelAbstractSyntaxTree astB = CEL.compile(exprB).getAst();

    CelVerifier verifier = checkedVerifier(CEL).setComprehensionUnrollLimit(3).build();
    CelVerificationResult result = verifier.verifyEquivalence(astA, astB);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  private enum EquivalenceZeroUnrollLimitTestCase {
    DIFFERENT_CONSTANT_KINDS("dyn_list.exists(i, i == 0)", "dyn_list.exists(i, i == 0.0)"),
    DIFFERENT_COLLECTION_KINDS("dyn_list.exists(i, i == [])", "dyn_list.exists(i, i == {})"),
    DIFFERENT_CONSTANTS("dyn_list.exists(i, i == 1)", "dyn_list.exists(i, i == 2)"),
    DIFFERENT_VARIABLES("dyn_list.exists(i, i == x)", "dyn_list.exists(i, i == y)");

    private final String exprA;
    private final String exprB;

    EquivalenceZeroUnrollLimitTestCase(String exprA, String exprB) {
      this.exprA = exprA;
      this.exprB = exprB;
    }
  }

  @Test
  public void verifyEquivalence_zeroUnrollLimit_returnsInconclusive(
      @TestParameter EquivalenceZeroUnrollLimitTestCase testCase) throws Exception {
    CelAbstractSyntaxTree astA = CEL.compile(testCase.exprA).getAst();
    CelAbstractSyntaxTree astB = CEL.compile(testCase.exprB).getAst();
    CelVerifier verifier =
        CelVerifierFactory.newVerifier(CEL).setComprehensionUnrollLimit(0).build();

    CelVerificationResult result = verifier.verifyEquivalence(astA, astB);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
  }

  private enum EquivalenceZeroUnrollLimitVerifiedTestCase {
    MAP_TWO_VAR_EXISTS_BRANCH_ORDER(
        "string_int_map.exists(k, v, k == 'foo' && v == 1)",
        "string_int_map.exists(k, v, v == 1 && k == 'foo')"),
    MAP_TWO_VAR_EXISTS_RENAME_INVERTED(
        "string_int_map.exists(k, v, k == 'foo' && v == 1)",
        "string_int_map.exists(z_key, a_val, a_val == 1 && z_key == 'foo')"),
    MAP_TWO_VAR_ALL_RENAME_INVERTED(
        "string_int_map.all(k, v, k == 'foo' || v == 1)",
        "string_int_map.all(z_key, a_val, a_val == 1 || z_key == 'foo')"),
    LIST_TWO_VAR_ALL_RENAME_INVERTED(
        "int_list.all(i, v, i == 0 || v == 100)", "int_list.all(row, col, col == 100 || row == 0)"),
    NESTED_TWO_VAR_DYNAMIC(
        "string_int_map.exists(k, v, k == 'foo' && int_list.all(i, e, e == v && i == 0))",
        "string_int_map.exists(z_key, a_val, int_list.all(idx, elem, idx == 0 && elem == a_val)"
            + " && z_key == 'foo')");

    private final String exprA;
    private final String exprB;

    EquivalenceZeroUnrollLimitVerifiedTestCase(String exprA, String exprB) {
      this.exprA = exprA;
      this.exprB = exprB;
    }
  }

  @Test
  public void verifyEquivalence_zeroUnrollLimit_twoVarComprehensions_returnsVerified(
      @TestParameter EquivalenceZeroUnrollLimitVerifiedTestCase testCase) throws Exception {
    CelAbstractSyntaxTree astA = CEL.compile(testCase.exprA).getAst();
    CelAbstractSyntaxTree astB = CEL.compile(testCase.exprB).getAst();
    CelVerifier verifier = checkedVerifier(CEL).setComprehensionUnrollLimit(0).build();

    CelVerificationResult result = verifier.verifyEquivalence(astA, astB);

    assertWithMessage(result.message())
        .that(result.status())
        .isEqualTo(VerificationStatus.VERIFIED);
  }

  @Test
  public void verifyEquivalence_comprehensionScopeShadowing_returnsInconclusive() throws Exception {
    CelMacro macro1 =
        CelMacro.newReceiverMacro(
            "my_macro_1",
            1,
            (exprFactory, target, arguments) ->
                Optional.of(
                    exprFactory.fold(
                        "unused",
                        "x",
                        target,
                        "x",
                        arguments.get(0),
                        exprFactory.newBoolLiteral(true),
                        /* step= */ exprFactory.newIdentifier("x"),
                        /* result= */ exprFactory.newIdentifier("x"))));
    CelMacro macro2 =
        CelMacro.newReceiverMacro(
            "my_macro_2",
            1,
            (exprFactory, target, arguments) ->
                Optional.of(
                    exprFactory.fold(
                        "unused",
                        "y",
                        target,
                        "x",
                        arguments.get(0),
                        exprFactory.newBoolLiteral(true),
                        /* step= */ exprFactory.newIdentifier("y"),
                        /* result= */ exprFactory.newIdentifier("x"))));
    Cel customCel =
        CelFactory.plannerCelBuilder()
            .addVar("dyn_list", ListType.create(SimpleType.DYN))
            .addMacros(macro1, macro2)
            .build();
    CelAbstractSyntaxTree astA = customCel.compile("dyn_list.my_macro_1(true)").getAst();
    CelAbstractSyntaxTree astB = customCel.compile("dyn_list.my_macro_2(true)").getAst();
    CelVerifier verifier =
        CelVerifierFactory.newVerifier(customCel).setComprehensionUnrollLimit(0).build();

    CelVerificationResult result = verifier.verifyEquivalence(astA, astB);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
  }

  @Test
  public void verifyEquivalence_comprehensionResultScopeIsolation_returnsInconclusive()
      throws Exception {
    CelMacro macro =
        CelMacro.newReceiverMacro(
            "my_macro",
            1,
            (exprFactory, target, arguments) ->
                Optional.of(
                    exprFactory.fold(
                        /* iterVar= */ "x",
                        /* iterRange= */ target,
                        /* accuVar= */ "accu",
                        /* accuInit= */ arguments.get(0),
                        /* condition= */ exprFactory.newBoolLiteral(true),
                        /* step= */ exprFactory.newIdentifier("accu"),
                        /* result= */ exprFactory.newGlobalCall(
                            Operator.CONDITIONAL.getFunction(),
                            exprFactory.newGlobalCall(
                                Operator.EQUALS.getFunction(),
                                exprFactory.newGlobalCall("size", target),
                                exprFactory.newIntLiteral(0L)),
                            exprFactory.newIntLiteral(0L),
                            exprFactory.newIdentifier("x")))));
    Cel customCel =
        CelFactory.plannerCelBuilder()
            .addVar("dyn_list", ListType.create(SimpleType.DYN))
            .addVar("x", SimpleType.INT)
            .addMacros(macro)
            .addCompilerLibraries(CelExtensions.bindings())
            .build();
    CelAbstractSyntaxTree astA =
        customCel.compile("cel.bind(x, 10, dyn_list.my_macro(1))").getAst();
    CelAbstractSyntaxTree astB =
        customCel.compile("cel.bind(x, 20, dyn_list.my_macro(1))").getAst();
    CelVerifier verifier =
        CelVerifierFactory.newVerifier(customCel).setComprehensionUnrollLimit(0).build();

    CelVerificationResult result = verifier.verifyEquivalence(astA, astB);

    assertThat(result.status()).isEqualTo(VerificationStatus.INCONCLUSIVE);
  }

  @Test
  public void verifyEquivalence_timeoutReached_throwsCelVerificationException() throws Exception {
    Cel customCel =
        CelFactory.plannerCelBuilder()
            .addVar("d1", SimpleType.DOUBLE)
            .addVar("d2", SimpleType.DOUBLE)
            .addVar("d3", SimpleType.DOUBLE)
            .addVar("d4", SimpleType.DOUBLE)
            .build();
    CelVerifier timeoutVerifier =
        checkedVerifier(customCel).setTimeout(Duration.ofMillis(1)).build();
    CelAbstractSyntaxTree astA =
        customCel
            .compile(
                "d1 * d2 * d3 * d4 * d1 * d2 * d3 * d4 == 9429185123491285.0 && d1 > 100000.0 &&"
                    + " d2 > 100000.0 && d3 > 100000.0 && d4 > 100000.0")
            .getAst();
    CelAbstractSyntaxTree astB = customCel.compile("false").getAst();

    CelVerificationException e =
        assertThrows(
            CelVerificationException.class, () -> timeoutVerifier.verifyEquivalence(astA, astB));

    assertThat(e).hasMessageThat().containsMatch("timeout|canceled");
  }

  @Test
  public void isAlwaysTrue_constantVarDecl_verified() throws Exception {
    Cel celWithConstVar =
        CelFactory.plannerCelBuilder()
            .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
            .addVarDeclarations(
                CelVarDecl.newBuilder()
                    .setName("CONST_INT")
                    .setType(SimpleType.INT)
                    .setConstant(CelConstant.ofValue(42L))
                    .build())
            .build();
    CelVerifier verifier = checkedVerifier(celWithConstVar).build();
    CelAbstractSyntaxTree ast =
        celWithConstVar
            .compile("CONST_INT == 42 && [1, 2].all(x, .CONST_INT == 42 && x > 0)")
            .getAst();

    CelVerificationResult result = verifier.isAlwaysTrue(ast);

    assertWithMessage(result.message())
        .that(result.status())
        .isEqualTo(VerificationStatus.VERIFIED);
  }

  @Test
  public void isAlwaysTrue_customStructOptionalFieldUnset_readsAsOptionalNone() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL_WITH_CUSTOM_MSG.compile("custom.Msg{}.opt == optional.none()").getAst();

    CelVerificationResult result = checkedVerifier(CEL_WITH_CUSTOM_MSG).build().isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  private static Cel emptyContainersCel() {
    CelType emptyType = StructTypeReference.create("google.protobuf.Empty");
    CelType selfRef = StructTypeReference.create("custom.Msg");
    ImmutableMap<String, CelType> fields =
        ImmutableMap.of(
            "e", emptyType,
            "opt", OptionalType.create(emptyType),
            "empties", ListType.create(emptyType),
            "map_empty", MapType.create(SimpleType.STRING, emptyType),
            "ps", ListType.create(selfRef),
            "anys", ListType.create(SimpleType.ANY));
    CelType customStruct =
        StructType.create("custom.Msg", fields.keySet(), f -> Optional.ofNullable(fields.get(f)));
    return CEL.toCelBuilder()
        .setTypeProvider(
            new CelTypeProvider.CombinedCelTypeProvider(
                ImmutableList.of(CEL.getTypeProvider(), new SingleTypeProvider(customStruct))))
        .addVar("m", StructTypeReference.create("custom.Msg"))
        .addVar("ll", ListType.create(ListType.create(emptyType)))
        .build();
  }

  @Test
  public void isAlwaysTrue_unsetEmptyAndOptionalFields_isExact(
      @TestParameter({
            "!has(m.e) ? m.?e == optional.none() : true",
            "!has(m.e) ? dyn(m).?e == optional.none() : true",
            "!has(m.opt) ? m.opt == optional.none() : true",
            "size(m.empties) == 0 ? dyn(m.empties) == [] : true",
            "has(m.e)"
                + " ? type(m.e) == type(TestAllTypes{single_value: google.protobuf.Empty{}}"
                + ".single_value)"
                + " : true",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = EMPTY_CONTAINERS_CEL.compile(expr).getAst();

    CelVerificationResult result = EMPTY_CONTAINERS_UNCHECKED_VERIFIER.isAlwaysTrue(ast);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void isAlwaysTrue_selectedEmptyFieldAndContainers_inconclusive(
      @TestParameter({
            "!has(m.e) ? dyn(m.e) == {} : true",
            "!has(m.e) ? dyn(m).e == {} : true",
            "!has(m.e) ? type(dyn(m).e) != google.protobuf.Empty : true",
            "has(m.e) ? dyn(m).?e == optional.of({}) : true",
            "has(dyn(m).e) ? dyn(m).e == {} : true",
            "size(m.empties) == 1 ? m.empties.all(e, type(e) != google.protobuf.Empty) : true",
            "size(m.empties) == 6 ? dyn(m.empties[0]) == {} : true",
            "size(dyn(m).empties) == 1 ? dyn(m).empties == [{}] : true",
            "m.opt.hasValue() ? dyn(m.opt.value()) == {} : true",
            "!(size(m.map_empty) == 1 && 'a' in m.map_empty"
                + " && type(m.map_empty['a']) == google.protobuf.Empty)",
            "size(ll) == 0 || size(ll[0]) == 0 || type(ll[0][0]) == google.protobuf.Empty",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = EMPTY_CONTAINERS_CEL.compile(expr).getAst();

    CelVerificationResult result = EMPTY_CONTAINERS_UNCHECKED_VERIFIER.isAlwaysTrue(ast);

    assertInconclusive(
        result,
        /* candidate= */ "a counterexample",
        /* expectedSources= */ "whether google.protobuf.Empty converts to {}");
  }

  @Test
  public void isSatisfiable_nestedEmptyMessageComprehensions_inconclusive(
      @TestParameter({
            "m.ps.exists(q, q.ps.exists(r, r.e == google.protobuf.Empty{}))",
            "m.ps.exists(q, q.anys.exists(e, type(e) == google.protobuf.Empty))",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = EMPTY_CONTAINERS_CEL.compile(expr).getAst();

    CelVerificationResult result = EMPTY_CONTAINERS_UNCHECKED_VERIFIER.isSatisfiable(ast);

    assertInconclusive(
        result,
        /* candidate= */ "a satisfying input",
        /* expectedSources= */ "whether google.protobuf.Empty converts to {}");
  }

  @Test
  public void isSatisfiable_nestedNonEmptyAnyComprehensions_returnsVerified(
      @TestParameter({
            "m.ps.exists(q, q.ps.exists(r, size(r.anys) == 1))",
            "size(m.ps) == 2 && m.ps.all(q, size(q.ps) == 2 && q.ps.all(r, size(r.anys) >= 0))",
          })
          String expr)
      throws Exception {
    CelAbstractSyntaxTree ast = EMPTY_CONTAINERS_CEL.compile(expr).getAst();

    CelVerificationResult result = EMPTY_CONTAINERS_UNCHECKED_VERIFIER.isSatisfiable(ast);

    assertExact(result, VerificationStatus.VERIFIED);
  }

  @Test
  public void verifyEquivalence_selectedRepeatedEmptyComprehension_inconclusive() throws Exception {
    CelAbstractSyntaxTree astA =
        EMPTY_CONTAINERS_CEL
            .compile("size(m.empties) == 1 ? m.empties.map(e, dyn(e)) : []")
            .getAst();
    CelAbstractSyntaxTree astB =
        EMPTY_CONTAINERS_CEL.compile("size(m.empties) == 1 ? m.empties.map(e, {}) : []").getAst();

    CelVerificationResult result =
        EMPTY_CONTAINERS_UNCHECKED_VERIFIER.verifyEquivalence(astA, astB);

    assertInconclusive(
        result,
        /* candidate= */ "a divergence",
        /* expectedSources= */ "whether google.protobuf.Empty converts to {}");
  }

  @Test
  public void isSatisfiable_repeatedEmptyPastUnrollLimitWithEmptyItem_inconclusive()
      throws Exception {
    CelAbstractSyntaxTree ast =
        EMPTY_CONTAINERS_CEL
            .compile(
                "size(m.empties) == 2 && m.empties.exists(e, type(e) == google.protobuf.Empty)")
            .getAst();

    CelVerificationResult result =
        CelVerifierFactory.newVerifier(EMPTY_CONTAINERS_CEL)
            .setComprehensionUnrollLimit(1)
            .build()
            .isSatisfiable(ast);

    assertInconclusive(
        result,
        /* candidate= */ "a satisfying input",
        /* expectedSources= */ "whether google.protobuf.Empty converts to {}");
  }

  @Test
  public void isSatisfiable_nonJsonStringMapFromDynPastLimit_preservesValues() throws Exception {
    CelType msgType =
        StructType.create(
            "custom.Msg",
            ImmutableSet.of("ms"),
            f -> Optional.of(MapType.create(SimpleType.STRING, SimpleType.STRING)));
    Cel cel = celWithTypes(msgType).toCelBuilder().addVar("dyn_var", SimpleType.DYN).build();
    CelAbstractSyntaxTree ast =
        cel.compile(
                "size(dyn_var) == 6 && 'a' in dyn_var && dyn_var['a'] == 'y'"
                    + " && has(custom.Msg{ms: dyn_var}.ms)"
                    + " && custom.Msg{ms: dyn_var}.ms['a'] != 'y'")
            .getAst();

    assertExact(
        CelVerifierFactory.newVerifier(cel).build().isSatisfiable(ast),
        VerificationStatus.VIOLATED);
  }

  @Test
  public void isSatisfiable_emptyDynOptionalReceiverOrValue_verified() throws Exception {
    CelAbstractSyntaxTree ast =
        CEL.compile(
                "type(dyn_var) == optional_type && !dyn_var.hasValue() && dyn_var.orValue(1) == 1")
            .getAst();

    assertExact(UNCHECKED_VERIFIER.isSatisfiable(ast), VerificationStatus.VERIFIED);
  }

  @Test
  public void isSatisfiable_selectedNonEmptyAnyWithUnknown_violated() throws Exception {
    CelVerifier verifier = CelVerifierFactory.newVerifier(CEL).addUnknownIdentifier("a").build();
    CelAbstractSyntaxTree ast =
        CEL.compile(
                "(x == 0 && int_list.all(v, true) && false)"
                    + " || (has(test_all_types.single_any)"
                    + " && type(test_all_types.single_any) == TestAllTypes.NestedMessage"
                    + " && a && !a)")
            .getAst();

    assertExact(verifier.isSatisfiable(ast), VerificationStatus.VIOLATED);
  }

  @Test
  public void isAlwaysTrue_deepNestedMapAndEmptyDeferredMap_returnsVerified() throws Exception {
    CelType deepMapType =
        MapType.create(
            SimpleType.STRING,
            MapType.create(
                SimpleType.STRING,
                MapType.create(
                    SimpleType.STRING, MapType.create(SimpleType.STRING, SimpleType.INT))));
    Cel customCel =
        CEL.toCelBuilder()
            .addVar("deep_map", deepMapType)
            .addVar(
                "list_of_maps", ListType.create(MapType.create(SimpleType.STRING, SimpleType.INT)))
            .build();
    CelVerifier verifier = checkedVerifier(customCel).build();
    CelAbstractSyntaxTree ast =
        customCel
            .compile(
                "('a' in deep_map ? size(deep_map['a']) >= 0 : true)"
                    + " && !(size(list_of_maps) == 1 && size(list_of_maps[0]) == 0"
                    + " && 'a' in list_of_maps[0])")
            .getAst();

    assertExact(verifier.isAlwaysTrue(ast), VerificationStatus.VERIFIED);
    assertExact(
        verifier.isAlwaysTrue(customCel.compile("dyn(list_of_maps) != [{'a': 'x'}]").getAst()),
        VerificationStatus.VERIFIED);
  }

  // `list.first_elem()` folds with a loop condition that stops once the accumulator is set.
  private static CelMacro firstElemMacro() {
    return CelMacro.newReceiverMacro(
        "first_elem",
        0,
        (exprFactory, target, arguments) ->
            Optional.of(
                exprFactory.fold(
                    "x",
                    target,
                    "accu",
                    exprFactory.newIntLiteral(-1),
                    exprFactory.newGlobalCall(
                        Operator.EQUALS.getFunction(),
                        exprFactory.newIdentifier("accu"),
                        exprFactory.newIntLiteral(-1)),
                    exprFactory.newIdentifier("x"),
                    exprFactory.newIdentifier("accu"))));
  }

  // verifyImplication isn't part of CelVerifier.
  private static CelVerificationResult verifyImplication(
      CelCompiler compiler, String assume, String assertion) throws Exception {
    return ((CelVerifierZ3Impl) UNCHECKED_VERIFIER)
        .verifyImplication(
            compiler.compile(assume).getAst(),
            compiler.compile(assertion).getAst(),
            ImmutableMap.of(),
            "Implication");
  }
}
