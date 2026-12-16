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

package dev.cel.bundle;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import dev.cel.bundle.CelEnvironment.CanonicalCelExtension;
import dev.cel.bundle.CelEnvironment.ExtensionConfig;
import dev.cel.bundle.CelEnvironment.LibrarySubset;
import dev.cel.bundle.CelEnvironment.LibrarySubset.FunctionSelector;
import dev.cel.bundle.CelEnvironment.TypeDecl;
import dev.cel.bundle.CelEnvironment.VariableDecl;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.CelContainer;
import dev.cel.common.CelOptions;
import dev.cel.common.CelValidationException;
import dev.cel.common.CelValidationResult;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypeProvider;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.NullableType;
import dev.cel.common.types.OpaqueType;
import dev.cel.common.types.OptionalType;
import dev.cel.common.types.SimpleType;
import dev.cel.common.types.TypeParamType;
import dev.cel.common.types.TypeType;
import dev.cel.common.values.OpaqueValue;
import dev.cel.compiler.CelCompiler;
import dev.cel.compiler.CelCompilerFactory;
import dev.cel.parser.CelStandardMacro;
import dev.cel.runtime.CelFunctionBinding;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(TestParameterInjector.class)
public class CelEnvironmentTest {

  private static final CelOptions CEL_OPTIONS = CelOptions.DEFAULT;

  private static final String NETWORK_TYPES_ENV_YAML =
      "name: network-policy\n"
          + "extensions:\n"
          + "- name: network\n"
          + "  version: latest\n"
          + "variables:\n"
          + "- name: client_ip\n"
          + "  type_name: net.IP\n"
          + "- name: allowed_subnet\n"
          + "  type_name: net.CIDR\n"
          + "functions:\n"
          + "- name: defaultSubnet\n"
          + "  overloads:\n"
          + "  - id: ip_default_subnet\n"
          + "    args:\n"
          + "    - net.IP\n"
          + "    return: net.CIDR\n";

  @Test
  public void newBuilder_defaults() {
    CelEnvironment environment = CelEnvironment.newBuilder().build();

    assertThat(environment.source()).isEmpty();
    assertThat(environment.name()).isEmpty();
    assertThat(environment.description()).isEmpty();
    assertThat(environment.container()).isEmpty();
    assertThat(environment.extensions()).isEmpty();
    assertThat(environment.variables()).isEmpty();
    assertThat(environment.functions()).isEmpty();
  }

  @Test
  public void container() {
    CelEnvironment environment =
        CelEnvironment.newBuilder()
            .setContainer(
                CelContainer.newBuilder()
                    .setName("cntr")
                    .addAbbreviations("foo.Bar", "baz.Qux")
                    .addAlias("nm", "user.name")
                    .addAlias("id", "user.id")
                    .build())
            .build();

    CelContainer container = environment.container().get();
    assertThat(container.name()).isEqualTo("cntr");
    assertThat(container.abbreviations()).containsExactly("foo.Bar", "baz.Qux");
    assertThat(container.aliases()).containsExactly("nm", "user.name", "id", "user.id");
  }

  @Test
  public void extend_allExtensions() throws Exception {
    ImmutableSet<ExtensionConfig> extensionConfigs =
        ImmutableSet.of(
            ExtensionConfig.latest("bindings"),
            ExtensionConfig.latest("encoders"),
            ExtensionConfig.latest("lists"),
            ExtensionConfig.latest("math"),
            ExtensionConfig.latest("network"),
            ExtensionConfig.latest("optional"),
            ExtensionConfig.latest("protos"),
            ExtensionConfig.latest("regex"),
            ExtensionConfig.latest("sets"),
            ExtensionConfig.latest("strings"),
            ExtensionConfig.latest("two-var-comprehensions"));
    CelEnvironment environment =
        CelEnvironment.newBuilder().addExtensions(extensionConfigs).build();

    Cel cel = environment.extend(CelFactory.plannerCelBuilder().build(), CEL_OPTIONS);
    CelAbstractSyntaxTree ast =
        cel.compile(
                "cel.bind(x, 10, math.greatest([1,x])) < int(' 11  '.trim()) &&"
                    + " optional.none().orValue(true) && [].flatten() == [] &&"
                    + " cidr('10.0.0.0/8').containsIP(ip('10.0.0.1')) &&"
                    + " type(ip('10.0.0.1')) == net.IP")
            .getAst();
    boolean result = (boolean) cel.createProgram(ast).eval();

    assertThat(extensionConfigs.size()).isEqualTo(CelEnvironment.CEL_EXTENSION_CONFIG_MAP.size());
    assertThat(extensionConfigs.size()).isEqualTo(CanonicalCelExtension.values().length);
    assertThat(result).isTrue();
  }

  @Test
  public void extend_networkTypeDeclarations_variablesAndFunctions_succeeds() throws Exception {
    Cel networkCel =
        CelEnvironment.newBuilder()
            .addExtensions(ExtensionConfig.latest("network"))
            .build()
            .extend(CelFactory.plannerCelBuilder().build(), CEL_OPTIONS);
    OpaqueValue ipValue =
        (OpaqueValue)
            networkCel.createProgram(networkCel.compile("ip('10.1.2.3')").getAst()).eval();
    OpaqueValue subnetValue =
        (OpaqueValue)
            networkCel.createProgram(networkCel.compile("cidr('10.0.0.0/8')").getAst()).eval();
    Cel baseCel =
        CelFactory.plannerCelBuilder()
            .addFunctionBindings(
                CelFunctionBinding.from(
                    "ip_default_subnet", OpaqueValue.class, unused -> subnetValue))
            .build();

    CelEnvironment parsedEnv = CelEnvironmentYamlParser.newInstance().parse(NETWORK_TYPES_ENV_YAML);
    Cel cel = parsedEnv.extend(baseCel, CEL_OPTIONS);
    CelAbstractSyntaxTree ast =
        cel.compile(
                "allowed_subnet.containsIP(client_ip) &&"
                    + " defaultSubnet(client_ip).containsIP(client_ip)")
            .getAst();
    boolean result =
        (boolean)
            cel.createProgram(ast)
                .eval(ImmutableMap.of("client_ip", ipValue, "allowed_subnet", subnetValue));

    assertThat(parsedEnv.variables())
        .containsExactly(
            VariableDecl.create("client_ip", TypeDecl.create("net.IP")),
            VariableDecl.create("allowed_subnet", TypeDecl.create("net.CIDR")));
    assertThat(result).isTrue();
  }

  @Test
  public void extendCompiler_networkExtensionEnabled_resolvesNetworkTypes(
      @TestParameter NetworkDeclarationTestCase testCase) throws Exception {
    CelEnvironment parsedEnv = CelEnvironmentYamlParser.newInstance().parse(testCase.yaml);
    CelCompiler baseCompiler = CelCompilerFactory.standardCelCompilerBuilder().build();

    CelCompiler extendedCompiler = parsedEnv.extend(baseCompiler, CEL_OPTIONS);
    CelAbstractSyntaxTree ast = extendedCompiler.compile(testCase.expr).getAst();

    assertThat(ast.getResultType()).isEqualTo(SimpleType.BOOL);
  }

  @Test
  public void extendCompiler_networkTypesWithoutNetworkExtension_throws(
      @TestParameter({"net.IP", "net.CIDR"}) String typeName) {
    CelEnvironment env =
        CelEnvironment.newBuilder()
            .setVariables(VariableDecl.create("x", TypeDecl.create(typeName)))
            .build();
    CelCompiler baseCompiler = CelCompilerFactory.standardCelCompilerBuilder().build();

    CelEnvironmentException thrown =
        assertThrows(CelEnvironmentException.class, () -> env.extend(baseCompiler, CEL_OPTIONS));

    assertThat(thrown).hasMessageThat().contains("Undefined type name: " + typeName);
  }

  @Test
  public void extendCel_networkTypesWithoutNetworkExtension_throws(
      @TestParameter({"net.IP", "net.CIDR"}) String typeName) {
    CelEnvironment env =
        CelEnvironment.newBuilder()
            .setVariables(VariableDecl.create("x", TypeDecl.create(typeName)))
            .build();
    Cel baseCel = CelFactory.plannerCelBuilder().build();

    CelEnvironmentException thrown =
        assertThrows(CelEnvironmentException.class, () -> env.extend(baseCel, CEL_OPTIONS));

    assertThat(thrown).hasMessageThat().contains("Undefined type name: " + typeName);
  }

  @Test
  public void extend_allFeatureFlags() throws Exception {
    CelEnvironment environment =
        CelEnvironment.newBuilder()
            .setFeatures(
                CelEnvironment.FeatureFlag.create("cel.feature.macro_call_tracking", true),
                CelEnvironment.FeatureFlag.create("cel.feature.backtick_escape_syntax", true),
                CelEnvironment.FeatureFlag.create(
                    "cel.feature.cross_type_numeric_comparisons", true))
            .build();

    Cel cel =
        environment.extend(
            CelFactory.plannerCelBuilder()
                .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
                .build(),
            CelOptions.DEFAULT);
    CelAbstractSyntaxTree ast =
        cel.compile("[{'foo.bar': 1}, {'foo.bar': 2}].all(e, e.`foo.bar` < 2.5)").getAst();
    assertThat(ast.getSource().getMacroCalls()).hasSize(1);
    boolean result = (boolean) cel.createProgram(ast).eval();
    assertThat(result).isTrue();
  }

  @Test
  public void extend_crossTypeNumericComparisonsDisabled_throws() {
    CelEnvironment environment =
        CelEnvironment.newBuilder()
            .setFeatures(
                CelEnvironment.FeatureFlag.create(
                    "cel.feature.cross_type_numeric_comparisons", false))
            .build();
    Cel cel = CelFactory.plannerCelBuilder().build();

    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> environment.extend(cel, CEL_OPTIONS));
    assertThat(e).hasMessageThat().contains("cannot be disabled");
  }

  @Test
  public void extend_allLimits() throws Exception {
    CelEnvironment environment =
        CelEnvironment.newBuilder()
            .setLimits(
                CelEnvironment.Limit.create("cel.limit.expression_code_points", 20),
                CelEnvironment.Limit.create("cel.limit.parse_error_recovery", 10),
                CelEnvironment.Limit.create("cel.limit.parse_recursion_depth", 10),
                CelEnvironment.Limit.create("cel.limit.expression_node_count", 500))
            .build();

    Cel cel =
        environment.extend(
            CelFactory.plannerCelBuilder()
                .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
                .build(),
            CEL_OPTIONS);
    CelOptions checkerOptions = cel.toCheckerBuilder().options();
    assertThat(checkerOptions.maxExpressionCodePointSize()).isEqualTo(20);
    assertThat(checkerOptions.maxParseErrorRecoveryLimit()).isEqualTo(10);
    assertThat(checkerOptions.maxParseRecursionDepth()).isEqualTo(10);
    assertThat(checkerOptions.maxParseExpressionNodeCount()).isEqualTo(500);

    CelAbstractSyntaxTree ast = cel.compile("1 + 2 + 3 + 4 + 5").getAst();
    Long result = (Long) cel.createProgram(ast).eval();
    assertThat(result).isEqualTo(15L);

    CelValidationResult validationResult = cel.compile("1 + 2 + 3 + 4 + 5 + 6");
    assertThat(validationResult.hasError()).isTrue();
    assertThat(validationResult.getErrorString())
        .contains("expression code point size exceeds limit: size: 21, limit 20");
  }

  @Test
  public void extend_expressionNodeCountLimit() throws Exception {
    CelEnvironment environment =
        CelEnvironment.newBuilder()
            .setLimits(CelEnvironment.Limit.create("cel.limit.expression_node_count", 2))
            .build();

    Cel cel =
        environment.extend(
            CelFactory.plannerCelBuilder()
                .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
                .build(),
            CEL_OPTIONS);
    CelOptions checkerOptions = cel.toCheckerBuilder().options();
    assertThat(checkerOptions.maxParseExpressionNodeCount()).isEqualTo(2);

    CelValidationResult validationResult = cel.compile("1 + 2 + 3");
    assertThat(validationResult.hasError()).isTrue();
    assertThat(validationResult.getErrorString()).contains("expression node limit (2) exceeded");
  }

  @Test
  public void extend_unsupportedFeatureFlag_throws() throws Exception {
    CelEnvironment environment =
        CelEnvironment.newBuilder()
            .setFeatures(CelEnvironment.FeatureFlag.create("unknown.feature", true))
            .build();

    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                environment.extend(
                    CelFactory.plannerCelBuilder()
                        .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
                        .build(),
                    CEL_OPTIONS));
    assertThat(e).hasMessageThat().contains("Unknown feature flag: unknown.feature");
  }

  @Test
  public void extend_unsupportedLimit_throws() throws Exception {
    CelEnvironment environment =
        CelEnvironment.newBuilder()
            .setLimits(CelEnvironment.Limit.create("unknown.limit", 5))
            .build();

    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                environment.extend(
                    CelFactory.plannerCelBuilder()
                        .setStandardMacros(CelStandardMacro.STANDARD_MACROS)
                        .build(),
                    CEL_OPTIONS));
    assertThat(e).hasMessageThat().contains("Unknown limit: unknown.limit");
  }

  @Test
  public void extensionVersion_specific() throws Exception {
    CelEnvironment environment =
        CelEnvironment.newBuilder().addExtensions(ExtensionConfig.of("math", 1)).build();

    Cel cel = environment.extend(CelFactory.plannerCelBuilder().build(), CEL_OPTIONS);
    CelAbstractSyntaxTree ast1 = cel.compile("math.abs(-4)").getAst();
    assertThat(cel.createProgram(ast1).eval()).isEqualTo(4);

    // Version 1 of the 'math' extension does not include sqrt
    assertThat(
            assertThrows(
                CelValidationException.class,
                () -> {
                  cel.compile("math.sqrt(4)").getAst();
                }))
        .hasMessageThat()
        .contains("undeclared reference to 'sqrt'");
  }

  @Test
  public void extensionVersion_latest() throws Exception {
    CelEnvironment environment =
        CelEnvironment.newBuilder().addExtensions(ExtensionConfig.latest("math")).build();

    Cel cel = environment.extend(CelFactory.plannerCelBuilder().build(), CEL_OPTIONS);
    CelAbstractSyntaxTree ast = cel.compile("math.sqrt(4)").getAst();
    double result = (double) cel.createProgram(ast).eval();
    assertThat(result).isEqualTo(2.0);
  }

  @Test
  public void extensionVersion_unsupportedVersion_throws() {
    CelEnvironment environment =
        CelEnvironment.newBuilder().addExtensions(ExtensionConfig.of("math", -5)).build();

    assertThat(
            assertThrows(
                CelEnvironmentException.class,
                () -> {
                  environment.extend(CelFactory.plannerCelBuilder().build(), CEL_OPTIONS);
                }))
        .hasMessageThat()
        .contains("Unsupported 'math' extension version -5");
  }

  @Test
  public void stdlibSubset_bothIncludeExcludeSet_throws() {
    assertThat(
            assertThrows(
                IllegalArgumentException.class,
                () ->
                    CelEnvironment.newBuilder()
                        .setStandardLibrarySubset(
                            LibrarySubset.newBuilder()
                                .setDisabled(false)
                                .setIncludedMacros(ImmutableSet.of("foo"))
                                .setExcludedMacros(ImmutableSet.of("bar"))
                                .build())
                        .build()))
        .hasMessageThat()
        .contains("cannot both include and exclude macros");

    assertThat(
            assertThrows(
                IllegalArgumentException.class,
                () ->
                    CelEnvironment.newBuilder()
                        .setStandardLibrarySubset(
                            LibrarySubset.newBuilder()
                                .setDisabled(false)
                                .setIncludedFunctions(
                                    ImmutableSet.of(
                                        FunctionSelector.create("foo", ImmutableSet.of())))
                                .setExcludedFunctions(
                                    ImmutableSet.of(
                                        FunctionSelector.create("bar", ImmutableSet.of())))
                                .build())
                        .build()))
        .hasMessageThat()
        .contains("cannot both include and exclude functions");
  }

  @Test
  public void stdlibSubset_disabled() throws Exception {
    CelEnvironment environment =
        CelEnvironment.newBuilder()
            .setStandardLibrarySubset(LibrarySubset.newBuilder().setDisabled(true).build())
            .build();

    CelCompiler compiler = CelCompilerFactory.standardCelCompilerBuilder().build();
    CelCompiler extendedCompiler = environment.extend(compiler, CelOptions.DEFAULT);
    CelValidationResult result = extendedCompiler.compile("1 != 2");
    assertThat(result.getErrorString()).contains("undeclared reference to '_!=_'");
  }

  @Test
  public void stdlibSubset_macrosDisabled() throws Exception {
    CelEnvironment environment =
        CelEnvironment.newBuilder()
            .setStandardLibrarySubset(
                LibrarySubset.newBuilder().setDisabled(false).setMacrosDisabled(true).build())
            .build();

    CelCompiler compiler = CelCompilerFactory.standardCelCompilerBuilder().build();
    CelCompiler extendedCompiler = environment.extend(compiler, CelOptions.DEFAULT);
    CelValidationResult result =
        extendedCompiler.compile("['hello', 'world'].exists(v, v == 'hello')");
    assertThat(result.getErrorString()).contains("undeclared reference to 'exists'");
  }

  @Test
  public void stdlibSubset_macrosIncluded() throws Exception {
    CelEnvironment environment =
        CelEnvironment.newBuilder()
            .setStandardLibrarySubset(
                LibrarySubset.newBuilder()
                    .setDisabled(false)
                    .setIncludedMacros(ImmutableSet.of(CelStandardMacro.EXISTS.getFunction()))
                    .build())
            .build();

    CelCompiler compiler = CelCompilerFactory.standardCelCompilerBuilder().build();
    CelCompiler extendedCompiler = environment.extend(compiler, CelOptions.DEFAULT);
    CelValidationResult result =
        extendedCompiler.compile("['hello', 'world'].exists(v, v == 'hello')");
    assertThat(result.hasError()).isFalse();

    result = extendedCompiler.compile("['hello', 'world'].exists_one(v, v == 'hello')");
    assertThat(result.getErrorString()).contains("undeclared reference to 'exists_one'");
  }

  @Test
  public void stdlibSubset_macrosExcluded() throws Exception {
    CelEnvironment environment =
        CelEnvironment.newBuilder()
            .setStandardLibrarySubset(
                LibrarySubset.newBuilder()
                    .setDisabled(false)
                    .setExcludedMacros(ImmutableSet.of(CelStandardMacro.EXISTS_ONE.getFunction()))
                    .build())
            .build();

    CelCompiler compiler = CelCompilerFactory.standardCelCompilerBuilder().build();
    CelCompiler extendedCompiler = environment.extend(compiler, CelOptions.DEFAULT);
    CelValidationResult result =
        extendedCompiler.compile("['hello', 'world'].exists(v, v == 'hello')");
    assertThat(result.hasError()).isFalse();

    result = extendedCompiler.compile("['hello', 'world'].exists_one(v, v == 'hello')");
    assertThat(result.getErrorString()).contains("undeclared reference to 'exists_one'");
  }

  @Test
  public void stdlibSubset_functionsIncluded() throws Exception {
    CelEnvironment environment =
        CelEnvironment.newBuilder()
            .setStandardLibrarySubset(
                LibrarySubset.newBuilder()
                    .setDisabled(false)
                    .setIncludedFunctions(
                        ImmutableSet.of(
                            FunctionSelector.create("_==_", ImmutableSet.of()),
                            FunctionSelector.create("_!=_", ImmutableSet.of()),
                            FunctionSelector.create("_&&_", ImmutableSet.of())))
                    .build())
            .build();

    CelCompiler compiler = CelCompilerFactory.standardCelCompilerBuilder().build();
    CelCompiler extendedCompiler = environment.extend(compiler, CelOptions.DEFAULT);
    CelValidationResult result = extendedCompiler.compile("1 == 1 && 1 != 2");
    assertThat(result.hasError()).isFalse();

    result = extendedCompiler.compile("1 == 1 && 1 != 1 + 1");
    assertThat(result.getErrorString()).contains("undeclared reference to '_+_'");
  }

  @Test
  public void stdlibSubset_functionOverloadIncluded() throws Exception {
    CelEnvironment environment =
        CelEnvironment.newBuilder()
            .setStandardLibrarySubset(
                LibrarySubset.newBuilder()
                    .setDisabled(false)
                    .setIncludedFunctions(
                        ImmutableSet.of(
                            FunctionSelector.create("_+_", ImmutableSet.of("add_int64"))))
                    .build())
            .build();

    CelCompiler compiler = CelCompilerFactory.standardCelCompilerBuilder().build();
    CelCompiler extendedCompiler = environment.extend(compiler, CelOptions.DEFAULT);
    CelValidationResult result = extendedCompiler.compile("1 + 2");
    assertThat(result.hasError()).isFalse();

    result = extendedCompiler.compile("1.0 + 2.0");
    assertThat(result.getErrorString())
        .contains("found no matching overload for '_+_' applied to '(double, double)'");
  }

  @Test
  public void stdlibSubset_functionsExcluded() throws Exception {
    CelEnvironment environment =
        CelEnvironment.newBuilder()
            .setStandardLibrarySubset(
                LibrarySubset.newBuilder()
                    .setDisabled(false)
                    .setExcludedFunctions(
                        ImmutableSet.of(FunctionSelector.create("_+_", ImmutableSet.of())))
                    .build())
            .build();

    CelCompiler compiler = CelCompilerFactory.standardCelCompilerBuilder().build();
    CelCompiler extendedCompiler = environment.extend(compiler, CelOptions.DEFAULT);
    CelValidationResult result = extendedCompiler.compile("1 == 1 && 1 != 2");
    assertThat(result.hasError()).isFalse();

    result = extendedCompiler.compile("1 == 1 && 1 != 1 + 1");
    assertThat(result.getErrorString()).contains("undeclared reference to '_+_'");
  }

  @Test
  public void stdlibSubset_functionOverloadExcluded() throws Exception {
    CelEnvironment environment =
        CelEnvironment.newBuilder()
            .setStandardLibrarySubset(
                LibrarySubset.newBuilder()
                    .setDisabled(false)
                    .setExcludedFunctions(
                        ImmutableSet.of(
                            FunctionSelector.create("_+_", ImmutableSet.of("add_int64"))))
                    .build())
            .build();

    CelCompiler compiler = CelCompilerFactory.standardCelCompilerBuilder().build();
    CelCompiler extendedCompiler = environment.extend(compiler, CelOptions.DEFAULT);
    CelValidationResult result = extendedCompiler.compile("1 == 1 && 1 != 2");
    assertThat(result.hasError()).isFalse();

    result = extendedCompiler.compile("1 == 1 && 1 != 1 + 1");
    assertThat(result.getErrorString()).contains("found no matching overload for '_+_'");
  }

  @Test
  public void stdlibSubset_functionOverloadIncludedBySignature() throws Exception {
    CelEnvironment environment =
        CelEnvironment.newBuilder()
            .setStandardLibrarySubset(
                LibrarySubset.newBuilder()
                    .setDisabled(false)
                    .setIncludedFunctions(
                        ImmutableSet.of(
                            FunctionSelector.create("_+_", ImmutableSet.of("_+_(int,int)"))))
                    .build())
            .build();

    CelCompiler compiler = CelCompilerFactory.standardCelCompilerBuilder().build();
    CelCompiler extendedCompiler = environment.extend(compiler, CelOptions.DEFAULT);
    CelValidationResult result = extendedCompiler.compile("1 + 2");
    assertThat(result.hasError()).isFalse();

    result = extendedCompiler.compile("1.0 + 2.0");
    assertThat(result.getErrorString())
        .contains("found no matching overload for '_+_' applied to '(double, double)'");
  }

  @Test
  public void stdlibSubset_functionOverloadExcludedBySignature() throws Exception {
    CelEnvironment environment =
        CelEnvironment.newBuilder()
            .setStandardLibrarySubset(
                LibrarySubset.newBuilder()
                    .setDisabled(false)
                    .setExcludedFunctions(
                        ImmutableSet.of(
                            FunctionSelector.create(
                                "_+_", ImmutableSet.of("_+_(int,int)", "_+_(list<~A>,list<~A>)"))))
                    .build())
            .build();

    CelCompiler compiler = CelCompilerFactory.standardCelCompilerBuilder().build();
    CelCompiler extendedCompiler = environment.extend(compiler, CelOptions.DEFAULT);
    CelValidationResult result = extendedCompiler.compile("'a' + 'b' == 'ab'");
    assertThat(result.hasError()).isFalse();

    result = extendedCompiler.compile("1 + 1");
    assertThat(result.getErrorString()).contains("found no matching overload for '_+_'");

    result = extendedCompiler.compile("[1] + [2]");
    assertThat(result.getErrorString()).contains("found no matching overload for '_+_'");
  }

  @Test
  public void typeDecl_toCelType_type() {
    CelTypeProvider typeProvider =
        CelCompilerFactory.standardCelCompilerBuilder().build().getTypeProvider();
    CelEnvironment.TypeDecl typeDecl =
        CelEnvironment.TypeDecl.newBuilder()
            .setName("type")
            .addParams(CelEnvironment.TypeDecl.create("int"))
            .build();

    CelType celType = typeDecl.toCelType(typeProvider);

    assertThat(celType).isEqualTo(TypeType.create(SimpleType.INT));
  }

  @Test
  public void typeDecl_toCelType_type_wrongParamCount_throws() {
    CelTypeProvider typeProvider =
        CelCompilerFactory.standardCelCompilerBuilder().build().getTypeProvider();
    CelEnvironment.TypeDecl typeDecl = CelEnvironment.TypeDecl.newBuilder().setName("type").build();

    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> typeDecl.toCelType(typeProvider));
    assertThat(e).hasMessageThat().contains("Expected 1 parameter for type, got 0");

    CelEnvironment.TypeDecl optionalDecl =
        CelEnvironment.TypeDecl.newBuilder()
            .setName("optional_type")
            .addParams(CelEnvironment.TypeDecl.create("int"))
            .addParams(CelEnvironment.TypeDecl.create("string"))
            .build();
    IllegalStateException optionalException =
        assertThrows(IllegalStateException.class, () -> optionalDecl.toCelType(typeProvider));
    assertThat(optionalException)
        .hasMessageThat()
        .contains("Optional type must have exactly 1 parameter. Found 2");
  }

  private enum FromAndToCelTypeTestCase {
    INT(SimpleType.INT),
    BOOL_WRAPPER(NullableType.create(SimpleType.BOOL)),
    BYTES_WRAPPER(NullableType.create(SimpleType.BYTES)),
    DOUBLE_WRAPPER(NullableType.create(SimpleType.DOUBLE)),
    INT_WRAPPER(NullableType.create(SimpleType.INT)),
    STRING_WRAPPER(NullableType.create(SimpleType.STRING)),
    UINT_WRAPPER(NullableType.create(SimpleType.UINT)),
    MAP_LIST_TYPE_PARAM(
        MapType.create(SimpleType.STRING, ListType.create(TypeParamType.create("T")))),
    OPTIONAL_INT(OptionalType.create(SimpleType.INT)),
    OPAQUE_WITH_PARAM(OpaqueType.create("my_opaque", SimpleType.INT)),
    ;

    private final CelType celType;

    FromAndToCelTypeTestCase(CelType celType) {
      this.celType = celType;
    }
  }

  @Test
  public void typeDecl_fromCelType_and_toCelType(@TestParameter FromAndToCelTypeTestCase testCase) {
    assertThat(TypeDecl.fromCelType(testCase.celType).toCelType()).isEqualTo(testCase.celType);
  }

  private enum ShorthandTypeDeclToCelTypeTestCase {
    INT_WRAPPER("int_wrapper", NullableType.create(SimpleType.INT)),
    BOOL_WRAPPER("bool_wrapper", NullableType.create(SimpleType.BOOL)),
    UINT_WRAPPER("uint_wrapper", NullableType.create(SimpleType.UINT)),
    DOUBLE_WRAPPER("double_wrapper", NullableType.create(SimpleType.DOUBLE)),
    STRING_WRAPPER("string_wrapper", NullableType.create(SimpleType.STRING)),
    BYTES_WRAPPER("bytes_wrapper", NullableType.create(SimpleType.BYTES)),
    NULL("null", SimpleType.NULL_TYPE),
    ANY("any", SimpleType.ANY),
    TIMESTAMP("timestamp", SimpleType.TIMESTAMP),
    DURATION("duration", SimpleType.DURATION),
    ;

    private final String typeName;
    private final CelType expectedCelType;

    ShorthandTypeDeclToCelTypeTestCase(String typeName, CelType expectedCelType) {
      this.typeName = typeName;
      this.expectedCelType = expectedCelType;
    }
  }

  @Test
  public void typeDecl_shorthandToCelType(
      @TestParameter ShorthandTypeDeclToCelTypeTestCase testCase) {
    CelTypeProvider typeProvider =
        CelCompilerFactory.standardCelCompilerBuilder().build().getTypeProvider();
    assertThat(TypeDecl.create(testCase.typeName).toCelType(typeProvider))
        .isEqualTo(testCase.expectedCelType);
  }

  @Test
  public void typeDecl_invalidTypes_throws() {
    CelTypeProvider typeProvider =
        CelCompilerFactory.standardCelCompilerBuilder().build().getTypeProvider();
    CelType durationWrapperType = NullableType.create(SimpleType.DURATION);
    CelType functionType = OpaqueType.create("function", SimpleType.INT);
    TypeDecl parameterizedTypeParam =
        TypeDecl.newBuilder()
            .setName("T")
            .setIsTypeParam(true)
            .addParams(TypeDecl.create("int"))
            .build();
    TypeDecl errorTypeDecl = TypeDecl.create("*error*");
    TypeDecl parameterizedInt = TypeDecl.parse("int<int>");
    TypeDecl parameterizedDyn = TypeDecl.parse("dyn<string>");
    TypeDecl parameterizedTimestamp = TypeDecl.parse("google.protobuf.Timestamp<bool>");

    assertThrows(IllegalArgumentException.class, () -> TypeDecl.fromCelType(SimpleType.ERROR));
    assertThrows(IllegalArgumentException.class, () -> TypeDecl.fromCelType(durationWrapperType));
    assertThrows(IllegalArgumentException.class, () -> TypeDecl.fromCelType(functionType));
    assertThrows(
        IllegalArgumentException.class, () -> parameterizedTypeParam.toCelType(typeProvider));
    assertThrows(IllegalArgumentException.class, () -> errorTypeDecl.toCelType(typeProvider));
    assertThrows(IllegalArgumentException.class, () -> parameterizedInt.toCelType(typeProvider));
    assertThrows(IllegalArgumentException.class, () -> parameterizedDyn.toCelType(typeProvider));
    assertThrows(
        IllegalArgumentException.class, () -> parameterizedTimestamp.toCelType(typeProvider));
  }

  @Test
  public void typeDecl_networkTypesWithoutNetworkExtension_throws(
      @TestParameter({"net.IP", "net.CIDR"}) String typeName) {
    CelTypeProvider typeProvider =
        CelCompilerFactory.standardCelCompilerBuilder().build().getTypeProvider();
    TypeDecl typeDecl = TypeDecl.create(typeName);

    IllegalArgumentException thrown =
        assertThrows(IllegalArgumentException.class, () -> typeDecl.toCelType(typeProvider));

    assertThat(thrown).hasMessageThat().contains("Undefined type name: " + typeName);
  }

  private enum NetworkDeclarationTestCase {
    VARIABLES_AND_FUNCTIONS(
        NETWORK_TYPES_ENV_YAML,
        "allowed_subnet.containsIP(client_ip) &&"
            + " defaultSubnet(client_ip).containsIP(client_ip)"),
    VARIABLES_ONLY(
        "name: network-variables-only\n"
            + "extensions:\n"
            + "- name: network\n"
            + "  version: latest\n"
            + "variables:\n"
            + "- name: client_ip\n"
            + "  type_name: net.IP\n"
            + "- name: allowed_subnet\n"
            + "  type_name: net.CIDR\n",
        "allowed_subnet.containsIP(client_ip)"),
    FUNCTIONS_ONLY(
        "name: network-functions-only\n"
            + "extensions:\n"
            + "- name: network\n"
            + "  version: latest\n"
            + "functions:\n"
            + "- name: defaultSubnet\n"
            + "  overloads:\n"
            + "  - id: ip_default_subnet\n"
            + "    args:\n"
            + "    - net.IP\n"
            + "    return: net.CIDR\n",
        "defaultSubnet(ip('10.1.2.3')).containsIP('10.1.2.3')");

    private final String yaml;
    private final String expr;

    NetworkDeclarationTestCase(String yaml, String expr) {
      this.yaml = yaml;
      this.expr = expr;
    }
  }
}
