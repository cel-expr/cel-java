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

package dev.cel.runtime;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import javax.annotation.concurrent.ThreadSafe;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.CelContainer;
import dev.cel.common.CelOptions;
import dev.cel.common.types.CelTypeProvider;
import dev.cel.common.types.DefaultTypeProvider;
import dev.cel.common.values.CelValueProvider;
import dev.cel.common.values.CombinedCelValueProvider;
import dev.cel.runtime.planner.ProgramPlanner;
import dev.cel.runtime.standard.CelStandardFunction;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

@ThreadSafe
final class CelLiteRuntimeImpl implements CelLiteRuntime {
  private final ProgramPlanner planner;
  private final CelOptions celOptions;
  private final ImmutableList<CelFunctionBinding> customFunctionBindings;
  private final ImmutableSet<CelStandardFunction> celStandardFunctions;
  private final ImmutableSet<CelValueProvider> celValueProviders;
  private final CelTypeProvider celTypeProvider;
  private final CelContainer celContainer;
  private final ImmutableSet<CelLiteRuntimeLibrary> runtimeLibraries;

  @Override
  public Program createProgram(CelAbstractSyntaxTree ast) throws CelEvaluationException {
    return planner.plan(ast);
  }

  @Override
  public CelLiteRuntimeBuilder toRuntimeBuilder() {
    CelLiteRuntimeBuilder builder =
        new Builder()
            .setOptions(celOptions)
            .setStandardFunctions(celStandardFunctions)
            .addFunctionBindings(customFunctionBindings)
            .addLibraries(runtimeLibraries)
            .setContainer(celContainer);

    celValueProviders.forEach(builder::addValueProvider);

    if (celTypeProvider != null) {
      builder.setTypeProvider(celTypeProvider);
    }

    return builder;
  }

  static final class Builder implements CelLiteRuntimeBuilder {

    // Following is visible to test `toBuilder`.
    @VisibleForTesting CelOptions celOptions;
    @VisibleForTesting final HashMap<String, CelFunctionBinding> customFunctionBindings;
    @VisibleForTesting final ImmutableSet.Builder<CelLiteRuntimeLibrary> runtimeLibrariesBuilder;
    @VisibleForTesting final ImmutableSet.Builder<CelStandardFunction> standardFunctionBuilder;
    @VisibleForTesting final Set<CelValueProvider> celValueProviders;
    private CelContainer container;
    @VisibleForTesting final ImmutableSet.Builder<String> lateBoundFunctionNamesBuilder;
    @VisibleForTesting CelTypeProvider celTypeProvider;

    @Override
    public CelLiteRuntimeBuilder setOptions(CelOptions celOptions) {
      Preconditions.checkArgument(
          celOptions.enableUnsignedLongs(),
          "CelLiteRuntime requires CelOptions.enableUnsignedLongs(true).");
      Preconditions.checkArgument(
          celOptions.unwrapWellKnownTypesOnFunctionDispatch(),
          "CelLiteRuntime requires CelOptions.unwrapWellKnownTypesOnFunctionDispatch(true).");
      this.celOptions = celOptions;
      return this;
    }

    @Override
    public CelLiteRuntimeBuilder setStandardFunctions(CelStandardFunction... standardFunctions) {
      return setStandardFunctions(Arrays.asList(standardFunctions));
    }

    @Override
    public CelLiteRuntimeBuilder setStandardFunctions(
        Iterable<? extends CelStandardFunction> standardFunctions) {
      standardFunctionBuilder.addAll(standardFunctions);
      return this;
    }

    @Override
    public CelLiteRuntimeBuilder addFunctionBindings(CelFunctionBinding... bindings) {
      return addFunctionBindings(Arrays.asList(bindings));
    }

    @Override
    public CelLiteRuntimeBuilder addFunctionBindings(Iterable<CelFunctionBinding> bindings) {
      bindings.forEach(
          o -> customFunctionBindings.merge(o.getOverloadId(), o, FunctionBindingImpl::merge));
      return this;
    }

    @Override
    @Deprecated
    public CelLiteRuntimeBuilder setValueProvider(CelValueProvider celValueProvider) {
      CelValueProvider provider = checkNotNull(celValueProvider);
      celValueProviders.clear();
      celValueProviders.add(provider);
      return this;
    }

    @Override
    public CelLiteRuntimeBuilder addValueProvider(CelValueProvider celValueProvider) {
      celValueProviders.add(checkNotNull(celValueProvider));
      return this;
    }

    @Override
    public CelLiteRuntimeBuilder addLibraries(CelLiteRuntimeLibrary... libraries) {
      return addLibraries(Arrays.asList(checkNotNull(libraries)));
    }

    @Override
    public CelLiteRuntimeBuilder addLibraries(Iterable<? extends CelLiteRuntimeLibrary> libraries) {
      this.runtimeLibrariesBuilder.addAll(checkNotNull(libraries));
      return this;
    }

    @Override
    public CelLiteRuntimeBuilder addLateBoundFunctions(String... lateBoundFunctionNames) {
      return addLateBoundFunctions(Arrays.asList(lateBoundFunctionNames));
    }

    @Override
    public CelLiteRuntimeBuilder addLateBoundFunctions(Iterable<String> lateBoundFunctionNames) {
      lateBoundFunctionNamesBuilder.addAll(lateBoundFunctionNames);
      return this;
    }

    @Override
    public CelLiteRuntimeBuilder setTypeProvider(CelTypeProvider celTypeProvider) {
      this.celTypeProvider = celTypeProvider;
      return this;
    }

    @Override
    public CelLiteRuntimeBuilder setContainer(CelContainer container) {
      this.container = checkNotNull(container);
      return this;
    }

    /** Throws if an unsupported flag in CelOptions is toggled. */
    private static void assertAllowedCelOptions(CelOptions celOptions) {
      String prefix = "Misconfigured CelOptions: ";
      if (!celOptions.enableUnsignedLongs()) {
        throw new IllegalArgumentException(prefix + "enableUnsignedLongs cannot be disabled.");
      }
      if (!celOptions.unwrapWellKnownTypesOnFunctionDispatch()) {
        throw new IllegalArgumentException(
            prefix + "unwrapWellKnownTypesOnFunctionDispatch cannot be disabled.");
      }
      if (!celOptions.evaluateCanonicalTypesToNativeValues()) {
        throw new IllegalArgumentException(
            prefix + "evaluateCanonicalTypesToNativeValues cannot be disabled.");
      }
    }

    private static void addBindingToDispatcher(
        DefaultDispatcher.Builder dispatcherBuilder, CelFunctionBinding func) {
      String overloadId = func.getOverloadId();
      String functionName = overloadId;
      if (func instanceof InternalCelFunctionBinding) {
        functionName = ((InternalCelFunctionBinding) func).getFunctionName();
      }
      dispatcherBuilder.addOverload(
          functionName, overloadId, func.getArgTypes(), func.isStrict(), func.getDefinition());
    }

    @Override
    public CelLiteRuntime build() {
      assertAllowedCelOptions(celOptions);
      ImmutableList<CelFunctionBinding> userFunctionBindings =
          ImmutableList.copyOf(customFunctionBindings.values());
      ImmutableSet<CelValueProvider> userValueProviders = ImmutableSet.copyOf(celValueProviders);
      ImmutableSet<CelLiteRuntimeLibrary> runtimeLibs = runtimeLibrariesBuilder.build();
      CelValueProvider celValueProvider;
      try {
        for (CelLiteRuntimeLibrary lib : runtimeLibs) {
          if (!(lib instanceof CelInternalLiteRuntimeLibrary)) {
            lib.setRuntimeOptions(this);
          }
        }
        celValueProvider = combineValueProviders(celValueProviders);
      } finally {
        celValueProviders.clear();
        celValueProviders.addAll(userValueProviders);
      }
      // MessageLite.equals compares unknown fields by wire order, unlike full Message.equals, so
      // version-skewed messages with reordered unknown fields would otherwise compare unequal.
      RuntimeEquality runtimeEquality =
          ProtoLiteRuntimeEquality.create(
              celOptions.toBuilder().enableProtoDifferencerEquality(true).build(),
              celValueProvider);
      for (CelLiteRuntimeLibrary lib : runtimeLibs) {
        if (lib instanceof CelInternalLiteRuntimeLibrary) {
          ((CelInternalLiteRuntimeLibrary) lib)
              .setRuntimeOptions(this, runtimeEquality, celOptions);
        }
      }

      CelTypeProvider celTypeProvider = DefaultTypeProvider.getInstance();
      if (this.celTypeProvider != null) {
        celTypeProvider =
            new CelTypeProvider.CombinedCelTypeProvider(celTypeProvider, this.celTypeProvider);
      }

      DefaultDispatcher.Builder dispatcherBuilder = DefaultDispatcher.newBuilder();
      ImmutableSet<CelStandardFunction> standardFunctions = standardFunctionBuilder.build();
      for (CelStandardFunction standardFunction : standardFunctions) {
        for (CelFunctionBinding func :
            standardFunction.newFunctionBindings(
                celOptions,
                runtimeEquality,
                celTypeProvider,
                celValueProvider.celValueConverter())) {
          addBindingToDispatcher(dispatcherBuilder, func);
        }
      }

      for (CelFunctionBinding func : customFunctionBindings.values()) {
        addBindingToDispatcher(dispatcherBuilder, func);
      }

      ProgramPlanner planner =
          ProgramPlanner.newPlanner(
              celTypeProvider,
              celValueProvider,
              dispatcherBuilder.build(),
              celValueProvider.celValueConverter(),
              container,
              celOptions,
              lateBoundFunctionNamesBuilder.build(),
              runtimeEquality,
              // TODO: Support async eval in lite runtime.
              CelAsyncEvaluationOptions.defaultOptions(),
              /* asyncExecutor= */ null);

      return new CelLiteRuntimeImpl(
          planner,
          celOptions,
          userFunctionBindings,
          standardFunctions,
          runtimeLibs,
          userValueProviders,
          celTypeProvider,
          container);
    }

    private static CelValueProvider combineValueProviders(Set<CelValueProvider> providers) {
      if (providers.size() <= 1) {
        return Iterables.getFirst(providers, (structType, fields) -> Optional.empty());
      }
      return CombinedCelValueProvider.combine(providers.toArray(new CelValueProvider[0]));
    }

    private Builder() {
      this.celOptions = CelOptions.DEFAULT;
      this.celValueProviders = new LinkedHashSet<>();
      this.customFunctionBindings = new HashMap<>();
      this.standardFunctionBuilder = ImmutableSet.builder();
      this.runtimeLibrariesBuilder = ImmutableSet.builder();
      this.lateBoundFunctionNamesBuilder = ImmutableSet.builder();
      this.container = CelContainer.newBuilder().build();
    }
  }

  static CelLiteRuntimeBuilder newBuilder() {
    return new Builder();
  }

  private CelLiteRuntimeImpl(
      ProgramPlanner planner,
      CelOptions celOptions,
      ImmutableList<CelFunctionBinding> customFunctionBindings,
      ImmutableSet<CelStandardFunction> celStandardFunctions,
      ImmutableSet<CelLiteRuntimeLibrary> runtimeLibraries,
      ImmutableSet<CelValueProvider> celValueProviders,
      CelTypeProvider celTypeProvider,
      CelContainer celContainer) {
    this.planner = planner;
    this.celOptions = celOptions;
    this.customFunctionBindings = customFunctionBindings;
    this.celStandardFunctions = celStandardFunctions;
    this.runtimeLibraries = runtimeLibraries;
    this.celValueProviders = celValueProviders;
    this.celTypeProvider = celTypeProvider;
    this.celContainer = celContainer;
  }
}
