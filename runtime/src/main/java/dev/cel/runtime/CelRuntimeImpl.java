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

package dev.cel.runtime;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.auto.value.AutoValue;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.errorprone.annotations.Immutable;
import com.google.protobuf.DescriptorProtos;
import com.google.protobuf.Descriptors;
import com.google.protobuf.ExtensionRegistry;
import com.google.protobuf.Message;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.CelContainer;
import dev.cel.common.CelDescriptorUtil;
import dev.cel.common.CelDescriptors;
import dev.cel.common.CelOptions;
import dev.cel.common.annotations.Internal;
import dev.cel.common.internal.CelDescriptorPool;
import dev.cel.common.internal.CombinedDescriptorPool;
import dev.cel.common.internal.DefaultDescriptorPool;
import dev.cel.common.internal.DefaultMessageFactory;
import dev.cel.common.internal.DynamicProto;
// CEL-Internal-1
import dev.cel.common.types.CelTypeProvider;
import dev.cel.common.types.DefaultTypeProvider;
import dev.cel.common.types.ProtoMessageTypeProvider;
import dev.cel.common.values.CelValueConverter;
import dev.cel.common.values.CelValueProvider;
import dev.cel.common.values.CombinedCelValueProvider;
import dev.cel.common.values.ProtoMessageValueProvider;
import dev.cel.runtime.planner.PlannedProgram;
import dev.cel.runtime.planner.ProgramPlanner;
import dev.cel.runtime.standard.TypeFunction;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * {@link CelRuntime} implementation based on the {@link ProgramPlanner}.
 *
 * <p>CEL Library Internals. Do Not Use.
 */
@AutoValue
@Internal
@Immutable
public abstract class CelRuntimeImpl implements CelRuntime {

  abstract ProgramPlanner planner();

  abstract CelOptions options();

  abstract CelContainer container();

  abstract ImmutableMap<String, CelFunctionBinding> functionBindings();

  abstract ImmutableSet<Descriptors.FileDescriptor> fileDescriptors();

  // Callers must guarantee that a custom runtime library is immutable. CEL provided ones are
  // immutable by default.
  @SuppressWarnings("Immutable")
  @AutoValue.CopyAnnotations
  abstract ImmutableSet<CelRuntimeLibrary> runtimeLibraries();

  abstract ImmutableSet<String> lateBoundFunctionNames();

  abstract CelStandardFunctions standardFunctions();

  abstract @Nullable CelTypeProvider typeProvider();

  abstract ImmutableSet<CelValueProvider> valueProviders();

  abstract @Nullable CelValueProvider effectiveValueProvider();

  // Extension registry is unmodifiable. Just not marked as such from Protobuf's implementation.
  @SuppressWarnings("Immutable")
  @AutoValue.CopyAnnotations
  abstract @Nullable ExtensionRegistry extensionRegistry();

  // CelAsyncEvaluationOptions is an immutable value object configuring asynchronous evaluation.
  @SuppressWarnings("Immutable")
  @AutoValue.CopyAnnotations
  abstract CelAsyncEvaluationOptions asyncEvaluationOptions();

  // The executor service is an externally managed, thread-safe asynchronous execution pool.
  @SuppressWarnings("Immutable")
  @AutoValue.CopyAnnotations
  abstract Optional<ListeningExecutorService> asyncExecutor();

  @Override
  public Program createProgram(CelAbstractSyntaxTree ast) throws CelEvaluationException {
    return toRuntimeProgram(planner().plan(ast));
  }

  private Program toRuntimeProgram(PlannedProgram program) {
    return new Program() {

      @Override
      public Object eval() throws CelEvaluationException {
        return program.eval();
      }

      @Override
      public Object eval(Map<String, ?> mapValue) throws CelEvaluationException {
        return program.eval(mapValue);
      }

      @Override
      public Object eval(Map<String, ?> mapValue, CelFunctionResolver lateBoundFunctionResolver)
          throws CelEvaluationException {
        return program.eval(mapValue, lateBoundFunctionResolver);
      }

      @Override
      public Object eval(Message message) throws CelEvaluationException {
        return program.evalOrThrow(
            ProtoMessageActivationFactory.fromProto(message, program.options()),
            CelFunctionResolver.EMPTY,
            /* partialVars= */ null,
            /* listener= */ null);
      }

      @Override
      public Object eval(CelVariableResolver resolver) throws CelEvaluationException {
        return program.eval(resolver);
      }

      @Override
      public Object eval(
          CelVariableResolver resolver, CelFunctionResolver lateBoundFunctionResolver)
          throws CelEvaluationException {
        return program.eval(resolver, lateBoundFunctionResolver);
      }

      @Override
      public Object eval(PartialVars partialVars) throws CelEvaluationException {
        return program.eval(partialVars);
      }

      @Override
      public ListenableFuture<Object> evalAsync() {
        return program.evalAsync();
      }

      @Override
      public ListenableFuture<Object> evalAsync(Map<String, ?> mapValue) {
        return program.evalAsync(mapValue);
      }

      @Override
      public ListenableFuture<Object> evalAsync(
          Map<String, ?> mapValue, CelFunctionResolver lateBoundFunctionResolver) {
        return program.evalAsync(mapValue, lateBoundFunctionResolver);
      }

      @Override
      public ListenableFuture<Object> evalAsync(CelVariableResolver resolver) {
        return program.evalAsync(resolver);
      }

      @Override
      public ListenableFuture<Object> evalAsync(
          CelVariableResolver resolver, CelFunctionResolver lateBoundFunctionResolver) {
        return program.evalAsync(resolver, lateBoundFunctionResolver);
      }

      @Override
      public ListenableFuture<Object> evalAsync(PartialVars partialVars) {
        return program.evalAsync(partialVars);
      }

      @Override
      public ListenableFuture<Object> evalAsync(Message message) {
        checkNotNull(message, "message");
        return program.evalAsync(
            ProtoMessageActivationFactory.fromProto(message, program.options()),
            CelFunctionResolver.EMPTY,
            /* partialVars= */ null);
      }

      @Override
      public Object trace(CelEvaluationListener listener) throws CelEvaluationException {
        return program.trace(GlobalResolver.EMPTY, CelFunctionResolver.EMPTY, null, listener);
      }

      @Override
      public Object trace(Map<String, ?> mapValue, CelEvaluationListener listener)
          throws CelEvaluationException {
        return program.trace(
            Activation.copyOf(mapValue), CelFunctionResolver.EMPTY, null, listener);
      }

      @Override
      public Object trace(Message message, CelEvaluationListener listener)
          throws CelEvaluationException {
        return program.evalOrThrow(
            ProtoMessageActivationFactory.fromProto(message, program.options()),
            CelFunctionResolver.EMPTY,
            /* partialVars= */ null,
            listener);
      }

      @Override
      public Object trace(CelVariableResolver resolver, CelEvaluationListener listener)
          throws CelEvaluationException {
        return program.trace(
            (name) -> resolver.find(name).orElse(null), CelFunctionResolver.EMPTY, null, listener);
      }

      @Override
      public Object trace(
          CelVariableResolver resolver,
          CelFunctionResolver lateBoundFunctionResolver,
          CelEvaluationListener listener)
          throws CelEvaluationException {
        return program.trace(
            (name) -> resolver.find(name).orElse(null), lateBoundFunctionResolver, null, listener);
      }

      @Override
      public Object trace(
          Map<String, ?> mapValue,
          CelFunctionResolver lateBoundFunctionResolver,
          CelEvaluationListener listener)
          throws CelEvaluationException {
        return program.trace(
            Activation.copyOf(mapValue), lateBoundFunctionResolver, null, listener);
      }

      @Override
      public Object trace(PartialVars partialVars, CelEvaluationListener listener)
          throws CelEvaluationException {
        return program.trace(
            (name) -> partialVars.resolver().find(name).orElse(null),
            CelFunctionResolver.EMPTY,
            partialVars,
            listener);
      }

      @Override
      public Object advanceEvaluation(UnknownContext context) throws CelEvaluationException {
        return program.eval(context.toPartialVars());
      }
    };
  }

  @Override
  public abstract Builder toRuntimeBuilder();

  /**
   * CEL Library Internals. Do not use. Consumers should use {@code CelRuntimeFactory} instead.
   *
   * <p>TODO: Restrict visibility once factory is introduced
   */
  public static Builder newBuilder() {
    return new AutoValue_CelRuntimeImpl.Builder()
        .setFunctionBindings(ImmutableMap.of())
        .setValueProviders(ImmutableSet.of())
        .setStandardFunctions(CelStandardFunctions.newBuilder().build())
        .setContainer(CelContainer.newBuilder().build())
        .setExtensionRegistry(ExtensionRegistry.getEmptyRegistry())
        .setAsyncEvaluationOptions(CelAsyncEvaluationOptions.defaultOptions());
  }

  /** Builder for {@link CelRuntimeImpl}. */
  @AutoValue.Builder
  public abstract static class Builder implements CelRuntimeBuilder {

    public abstract Builder setPlanner(ProgramPlanner planner);

    @Override
    public abstract Builder setOptions(CelOptions options);

    @Override
    public abstract Builder setStandardFunctions(CelStandardFunctions standardFunctions);

    @Override
    public abstract Builder setExtensionRegistry(ExtensionRegistry extensionRegistry);

    @Override
    public abstract Builder setTypeProvider(CelTypeProvider celTypeProvider);

    @Override
    public abstract Builder setContainer(CelContainer container);

    @Override
    public abstract Builder setAsyncEvaluationOptions(
        CelAsyncEvaluationOptions asyncEvaluationOptions);

    @Override
    public abstract Builder setAsyncExecutor(ListeningExecutorService asyncExecutor);

    abstract CelOptions options();

    abstract CelContainer container();

    abstract CelTypeProvider typeProvider();

    abstract Builder setValueProviders(ImmutableSet<CelValueProvider> valueProviders);

    abstract ImmutableSet<CelValueProvider> valueProviders();

    abstract Builder setEffectiveValueProvider(@Nullable CelValueProvider valueProvider);

    abstract @Nullable CelValueProvider effectiveValueProvider();

    abstract CelAsyncEvaluationOptions asyncEvaluationOptions();

    abstract Optional<ListeningExecutorService> asyncExecutor();

    abstract CelStandardFunctions standardFunctions();

    abstract ExtensionRegistry extensionRegistry();

    abstract ImmutableMap<String, CelFunctionBinding> functionBindings();

    abstract ImmutableSet.Builder<Descriptors.FileDescriptor> fileDescriptorsBuilder();

    abstract ImmutableSet.Builder<CelRuntimeLibrary> runtimeLibrariesBuilder();

    abstract ImmutableSet.Builder<String> lateBoundFunctionNamesBuilder();

    private final Map<String, CelFunctionBinding> mutableFunctionBindings = new HashMap<>();

    @Override
    @Deprecated
    @CanIgnoreReturnValue
    public Builder setValueProvider(CelValueProvider celValueProvider) {
      return setValueProviders(ImmutableSet.of(checkNotNull(celValueProvider)))
          .setEffectiveValueProvider(null);
    }

    @Override
    @CanIgnoreReturnValue
    public Builder addValueProvider(CelValueProvider celValueProvider) {
      return setValueProviders(
              ImmutableSet.<CelValueProvider>builder()
                  .addAll(valueProviders())
                  .add(checkNotNull(celValueProvider))
                  .build())
          .setEffectiveValueProvider(null);
    }

    @Override
    public @Nullable CelValueProvider valueProvider() {
      CelValueProvider effectiveValueProvider = effectiveValueProvider();
      if (effectiveValueProvider != null) {
        return effectiveValueProvider;
      }
      return valueProviders().isEmpty() ? null : combineValueProviders(valueProviders());
    }

    @Override
    @CanIgnoreReturnValue
    public Builder addFunctionBindings(CelFunctionBinding... bindings) {
      checkNotNull(bindings);
      return addFunctionBindings(Arrays.asList(bindings));
    }

    @Override
    @CanIgnoreReturnValue
    public Builder addFunctionBindings(Iterable<CelFunctionBinding> bindings) {
      checkNotNull(bindings);
      bindings.forEach(
          o -> mutableFunctionBindings.merge(o.getOverloadId(), o, FunctionBindingImpl::merge));
      return this;
    }

    @Override
    @CanIgnoreReturnValue
    public Builder addLateBoundFunctions(String... lateBoundFunctionNames) {
      checkNotNull(lateBoundFunctionNames);
      return addLateBoundFunctions(Arrays.asList(lateBoundFunctionNames));
    }

    @Override
    @CanIgnoreReturnValue
    public Builder addLateBoundFunctions(Iterable<String> lateBoundFunctionNames) {
      checkNotNull(lateBoundFunctionNames);
      this.lateBoundFunctionNamesBuilder().addAll(lateBoundFunctionNames);
      return this;
    }

    @Override
    @CanIgnoreReturnValue
    public Builder addMessageTypes(Descriptors.Descriptor... descriptors) {
      checkNotNull(descriptors);
      return addMessageTypes(Arrays.asList(descriptors));
    }

    @Override
    @CanIgnoreReturnValue
    public Builder addMessageTypes(Iterable<Descriptors.Descriptor> descriptors) {
      checkNotNull(descriptors);
      return addFileTypes(CelDescriptorUtil.getFileDescriptorsForDescriptors(descriptors));
    }

    @Override
    @CanIgnoreReturnValue
    public Builder addFileTypes(DescriptorProtos.FileDescriptorSet fileDescriptorSet) {
      checkNotNull(fileDescriptorSet);
      return addFileTypes(
          CelDescriptorUtil.getFileDescriptorsFromFileDescriptorSet(fileDescriptorSet));
    }

    @Override
    @CanIgnoreReturnValue
    public Builder addFileTypes(Descriptors.FileDescriptor... fileDescriptors) {
      checkNotNull(fileDescriptors);
      return addFileTypes(Arrays.asList(fileDescriptors));
    }

    @Override
    @CanIgnoreReturnValue
    public Builder addFileTypes(Iterable<Descriptors.FileDescriptor> fileDescriptors) {
      checkNotNull(fileDescriptors);
      this.fileDescriptorsBuilder().addAll(fileDescriptors);
      return this;
    }

    @Override
    @CanIgnoreReturnValue
    public Builder addLibraries(CelRuntimeLibrary... libraries) {
      checkNotNull(libraries);
      return this.addLibraries(Arrays.asList(libraries));
    }

    @Override
    @CanIgnoreReturnValue
    public Builder addLibraries(Iterable<? extends CelRuntimeLibrary> libraries) {
      checkNotNull(libraries);
      this.runtimeLibrariesBuilder().addAll(libraries);
      return setEffectiveValueProvider(null);
    }

    abstract Builder setFunctionBindings(ImmutableMap<String, CelFunctionBinding> value);

    @Override
    public Builder setTypeFactory(Function<String, Message.Builder> typeFactory) {
      throw new UnsupportedOperationException("Unsupported. Use a custom value provider instead.");
    }

    @Override
    @Deprecated
    public Builder setStandardEnvironmentEnabled(boolean value) {
      throw new UnsupportedOperationException(
          "Unsupported. Subset the environment using setStandardFunctions instead.");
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

    abstract CelRuntimeImpl autoBuild();

    private static DefaultDispatcher newDispatcher(
        CelStandardFunctions standardFunctions,
        Collection<CelFunctionBinding> customFunctionBindings,
        RuntimeEquality runtimeEquality,
        CelOptions options) {
      DefaultDispatcher.Builder builder = DefaultDispatcher.newBuilder();
      for (CelFunctionBinding binding :
          standardFunctions.newFunctionBindings(runtimeEquality, options)) {
        String functionName = binding.getOverloadId();
        if (binding instanceof InternalCelFunctionBinding) {
          functionName = ((InternalCelFunctionBinding) binding).getFunctionName();
        }
        builder.addOverload(
            functionName,
            binding.getOverloadId(),
            binding.getArgTypes(),
            binding.isStrict(),
            binding.getDefinition());
      }

      for (CelFunctionBinding binding : customFunctionBindings) {
        String functionName = binding.getOverloadId();
        if (binding instanceof InternalCelFunctionBinding) {
          functionName = ((InternalCelFunctionBinding) binding).getFunctionName();
        }
        builder.addOverload(
            functionName,
            binding.getOverloadId(),
            binding.getArgTypes(),
            binding.isStrict(),
            binding.getDefinition());
      }

      return builder.build();
    }

    private static CelDescriptorPool newDescriptorPool(
        CelDescriptors celDescriptors,
        ExtensionRegistry extensionRegistry) {
      ImmutableList.Builder<CelDescriptorPool> descriptorPools = new ImmutableList.Builder<>();

      descriptorPools.add(DefaultDescriptorPool.create(celDescriptors, extensionRegistry));

      return CombinedDescriptorPool.create(descriptorPools.build());
    }

    @Override
    public CelRuntime build() {
      CelOptions options = options();
      assertAllowedCelOptions(options);
      CelDescriptors celDescriptors =
          CelDescriptorUtil.getAllDescriptorsFromFileDescriptor(fileDescriptorsBuilder().build());

      CelDescriptorPool descriptorPool =
          newDescriptorPool(
              celDescriptors,
              extensionRegistry());
      DefaultMessageFactory defaultMessageFactory = DefaultMessageFactory.create(descriptorPool);
      DynamicProto dynamicProto = DynamicProto.create(defaultMessageFactory);
      CelValueProvider protoMessageValueProvider =
          ProtoMessageValueProvider.newInstance(options(), dynamicProto);
      RuntimeEquality runtimeEquality = ProtoMessageRuntimeEquality.create(dynamicProto, options());
      functionBindings()
          .forEach((overloadId, baseBinding) ->
              mutableFunctionBindings.merge(
                  overloadId,
                  baseBinding,
                  (newBinding, oldBinding) -> FunctionBindingImpl.merge(oldBinding, newBinding)));
      ImmutableMap<String, CelFunctionBinding> userFunctionBindings =
          ImmutableMap.copyOf(mutableFunctionBindings);
      ImmutableSet<CelValueProvider> userValueProviders = valueProviders();
      CelValueProvider previousEffectiveValueProvider = effectiveValueProvider();
      ImmutableSet<CelRuntimeLibrary> runtimeLibraries = runtimeLibrariesBuilder().build();
      CelValueProvider valueProvider;
      try {
        setEffectiveValueProvider(null);
        // Add libraries, such as extensions
        for (CelRuntimeLibrary celLibrary : runtimeLibraries) {
          if (celLibrary instanceof CelInternalRuntimeLibrary) {
            ((CelInternalRuntimeLibrary) celLibrary)
                .setRuntimeOptions(this, runtimeEquality, options());
          } else {
            celLibrary.setRuntimeOptions(this);
          }
        }
        valueProvider =
            combineValueProviders(
                ImmutableList.<CelValueProvider>builder()
                    .add(protoMessageValueProvider)
                    .addAll(valueProviders())
                    .build());
      } finally {
        setValueProviders(userValueProviders);
        setEffectiveValueProvider(previousEffectiveValueProvider);
      }
      CelValueConverter celValueConverter = valueProvider.celValueConverter();

      CelTypeProvider messageTypeProvider =
          ProtoMessageTypeProvider.newBuilder()
              .setCelDescriptors(celDescriptors)
              .setAllowJsonFieldNames(options().enableJsonFieldNames())
              .build();

      CelTypeProvider combinedTypeProvider =
          new CelTypeProvider.CombinedCelTypeProvider(
              DefaultTypeProvider.getInstance(), messageTypeProvider);
      if (typeProvider() != null) {
        combinedTypeProvider =
            new CelTypeProvider.CombinedCelTypeProvider(combinedTypeProvider, typeProvider());
      }

      for (CelFunctionBinding binding :
          TypeFunction.create()
              .newFunctionBindings(
                  options(), runtimeEquality, combinedTypeProvider, celValueConverter)) {
        mutableFunctionBindings.put(binding.getOverloadId(), binding);
      }

      DefaultDispatcher dispatcher =
          newDispatcher(
              standardFunctions(), mutableFunctionBindings.values(), runtimeEquality, options());

      ProgramPlanner planner =
          ProgramPlanner.newPlanner(
              combinedTypeProvider,
              valueProvider,
              dispatcher,
              celValueConverter,
              container(),
              options(),
              lateBoundFunctionNamesBuilder().build(),
              runtimeEquality,
              asyncEvaluationOptions(),
              asyncExecutor().orElse(null));
      setPlanner(planner);

      setFunctionBindings(userFunctionBindings);
      setEffectiveValueProvider(valueProvider);
      return autoBuild();
    }

    private static CelValueProvider combineValueProviders(Collection<CelValueProvider> providers) {
      if (providers.size() == 1) {
        return Iterables.getOnlyElement(providers);
      }
      return CombinedCelValueProvider.combine(providers.toArray(new CelValueProvider[0]));
    }
  }
}
