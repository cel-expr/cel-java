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

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableSet.toImmutableSet;

import dev.cel.expr.Decl;
import dev.cel.expr.Type;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Optional;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.errorprone.annotations.CheckReturnValue;
import com.google.errorprone.annotations.Immutable;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.CelContainer;
import dev.cel.common.CelDescriptorUtil;
import dev.cel.common.CelDescriptors;
import dev.cel.common.CelFunctionDecl;
import dev.cel.common.CelIssue;
import dev.cel.common.CelOptions;
import dev.cel.common.CelProtoDeclConverter;
import dev.cel.common.CelSource;
import dev.cel.common.CelSourceLocation;
import dev.cel.common.CelValidationResult;
import dev.cel.common.CelVarDecl;
import dev.cel.common.annotations.Internal;
import dev.cel.common.internal.CelDescriptorPool;
import dev.cel.common.internal.DefaultDescriptorPool;
import dev.cel.common.internal.EnvVisitable;
import dev.cel.common.internal.EnvVisitor;
import dev.cel.common.internal.Errors;
import dev.cel.common.types.CelProtoTypes;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypeProvider;
import dev.cel.common.types.ProtoMessageTypeProvider;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * {@code CelChecker} implementation which uses the original CEL-Java APIs to provide a simple,
 * consistent interface for type-checking.
 *
 * <p>CEL Library Internals. Do Not Use. Consumers should use {@code CelCompilerFactory} to
 * instantiate a type-checker.
 */
@Immutable
@Internal
public final class CelCheckerLegacyImpl implements CelChecker, EnvVisitable {

  private final CelOptions celOptions;
  private final CelContainer container;
  private final ImmutableSet<CelVarDecl> identDeclarations;
  private final ImmutableSet<CelFunctionDecl> functionDeclarations;
  private final Optional<CelType> expectedResultType;

  @SuppressWarnings("Immutable")
  private final @Nullable TypeProvider typeProvider;

  private final CelTypeProvider celTypeProvider;
  private final boolean standardEnvironmentEnabled;

  private final CelStandardDeclarations overriddenStandardDeclarations;

  // This does not affect the type-checking behavior in any manner.
  @SuppressWarnings("Immutable")
  private final ImmutableSet<CelCheckerLibrary> checkerLibraries;

  private final ImmutableSet<FileDescriptor> fileDescriptors;
  private final ImmutableSet<ProtoTypeMask> protoTypeMasks;
  private final CelDescriptorPool descriptorPool;

  // Standard declarations in effect, null when the standard environment is disabled.
  private final @Nullable CelStandardDeclarations standardDeclarations;

  // Identifier and function declarations added on top of the standard declarations, as found in
  // the top-most scope of the environment. Null when adding them reported errors, in which case
  // they are added on every check so that the errors are reported.
  private final @Nullable ImmutableMap<String, CelVarDecl> identDeclarationsByName;
  private final @Nullable ImmutableMap<String, CelFunctionDecl> functionDeclarationsByName;

  @Override
  public CelValidationResult check(CelAbstractSyntaxTree ast) {
    CelSource source = ast.getSource();
    Errors errors = new Errors(source.getDescription(), source.getContent().toString());
    Env env = getEnv(errors);
    if (errors.getErrorCount() > 0) {
      return new CelValidationResult(source, errorsToIssues(errors));
    }

    CelAbstractSyntaxTree checkedAst =
        ExprChecker.typecheck(env, container, ast, expectedResultType);
    if (errors.getErrorCount() > 0) {
      return new CelValidationResult(source, errorsToIssues(errors));
    }
    return new CelValidationResult(checkedAst, ImmutableList.of());
  }

  @Override
  public CelTypeProvider getTypeProvider() {
    return this.celTypeProvider;
  }

  @Override
  public CelDescriptorPool getDescriptorPool() {
    return descriptorPool;
  }

  @Override
  public CelCheckerBuilder toCheckerBuilder() {
    CelCheckerBuilder builder =
        new Builder(this)
            .addVarDeclarations(identDeclarations)
            .setOptions(celOptions)
            .setTypeProvider(celTypeProvider)
            .setContainer(container)
            .setStandardEnvironmentEnabled(standardEnvironmentEnabled)
            .addFunctionDeclarations(functionDeclarations)
            .addLibraries(checkerLibraries)
            .addFileTypes(fileDescriptors)
            .addProtoTypeMasks(protoTypeMasks);

    if (typeProvider != null) {
      builder.setTypeProvider(typeProvider);
    }

    if (expectedResultType.isPresent()) {
      builder.setResultType(expectedResultType.get());
    }

    if (overriddenStandardDeclarations != null) {
      builder.setStandardDeclarations(overriddenStandardDeclarations);
    }

    return builder;
  }

  @Override
  public void accept(EnvVisitor envVisitor) {
    Errors errors = new Errors("", "");
    Env env = getEnv(errors);
    for (int i = env.scopeDepth(); i >= 0; i--) {
      Env.DeclGroup declGroup = env.getDeclGroup(i);
      SortedSet<String> names = new TreeSet<>();
      names.addAll(declGroup.getIdents().keySet());
      names.addAll(declGroup.getFunctions().keySet());
      for (String name : names) {
        CelVarDecl ident = declGroup.getIdent(name);
        CelFunctionDecl func = declGroup.getFunction(name);
        List<Decl> decls = new ArrayList<>();
        if (ident != null) {
          decls.add(CelProtoDeclConverter.celVarDeclToDecl(ident));
        }
        if (func != null) {
          decls.add(CelProtoDeclConverter.celFunctionDeclToDecl(func));
        }
        envVisitor.visitDecl(name, decls);
      }
    }
  }

  private Env getEnv(Errors errors) {
    if (identDeclarationsByName != null && functionDeclarationsByName != null) {
      return Env.withDeclarations(
          standardDeclarations,
          identDeclarationsByName,
          functionDeclarationsByName,
          errors,
          celTypeProvider,
          typeProvider,
          celOptions);
    }
    return newEnv(errors);
  }

  /**
   * Creates an {@code Env} from the declarations of {@code parent}, as found in the top-most scope
   * of its environment, adding the declarations that follow them. The declarations of {@code
   * parent} come first in the ones of this checker, as copied by {@link #toCheckerBuilder}.
   */
  private Env extendEnv(
      CelCheckerLegacyImpl parent,
      ImmutableMap<String, CelVarDecl> parentIdentDeclarationsByName,
      ImmutableMap<String, CelFunctionDecl> parentFunctionDeclarationsByName,
      Errors errors) {
    Env env =
        Env.withDeclarations(
            standardDeclarations,
            parentIdentDeclarationsByName,
            parentFunctionDeclarationsByName,
            errors,
            celTypeProvider,
            typeProvider,
            celOptions);
    identDeclarations
        .asList()
        .subList(parent.identDeclarations.size(), identDeclarations.size())
        .forEach(env::add);
    functionDeclarations
        .asList()
        .subList(parent.functionDeclarations.size(), functionDeclarations.size())
        .forEach(env::add);
    return env;
  }

  /** Creates an {@code Env} adding the identifier and function declarations to it. */
  private Env newEnv(Errors errors) {
    Env env =
        standardDeclarations != null
            ? Env.standard(standardDeclarations, errors, celTypeProvider, typeProvider, celOptions)
            : Env.unconfigured(errors, celTypeProvider, typeProvider, celOptions);
    identDeclarations.forEach(env::add);
    functionDeclarations.forEach(env::add);
    return env;
  }

  /** Create a new builder to construct a {@code CelChecker} instance. */
  public static CelCheckerBuilder newBuilder() {
    return new Builder();
  }

  /** Builder class for the legacy {@code CelChecker} implementation. */
  public static final class Builder implements CelCheckerBuilder {

    private final ImmutableSet.Builder<CelVarDecl> identDeclarations;
    private final ImmutableSet.Builder<CelFunctionDecl> functionDeclarations;
    private final ImmutableSet.Builder<ProtoTypeMask> protoTypeMasks;
    private final ImmutableSet.Builder<Descriptor> messageTypes;
    private final ImmutableSet.Builder<FileDescriptor> fileTypes;
    private final ImmutableSet.Builder<CelCheckerLibrary> celCheckerLibraries;
    private CelContainer container;
    private CelOptions celOptions;
    private CelType expectedResultType;
    private @Nullable TypeProvider customTypeProvider;
    private CelTypeProvider celTypeProvider;
    private boolean standardEnvironmentEnabled;
    private CelStandardDeclarations standardDeclarations;

    // Checker this builder was created from, whose resolved declarations the built checker extends.
    private final @Nullable CelCheckerLegacyImpl parent;

    @Override
    public CelCheckerBuilder setOptions(CelOptions celOptions) {
      this.celOptions = checkNotNull(celOptions);
      return this;
    }

    @Override
    public CelOptions options() {
      return this.celOptions;
    }

    @Override
    public CelCheckerBuilder setContainer(CelContainer container) {
      checkNotNull(container);
      this.container = container;
      return this;
    }

    @Override
    public CelContainer container() {
      return this.container;
    }

    @Override
    public CelCheckerBuilder addDeclarations(Decl... declarations) {
      checkNotNull(declarations);
      return addDeclarations(Arrays.asList(declarations));
    }

    @Override
    public CelCheckerBuilder addDeclarations(Iterable<Decl> declarations) {
      checkNotNull(declarations);
      for (Decl decl : declarations) {
        switch (decl.getDeclKindCase()) {
          case IDENT:
            this.identDeclarations.add(CelProtoDeclConverter.declToCelVarDecl(decl));
            break;
          case FUNCTION:
            addFunctionDeclarations(CelProtoDeclConverter.declToCelFunctionDecl(decl));
            break;
          default:
            throw new IllegalArgumentException("unexpected decl kind: " + decl.getDeclKindCase());
        }
      }
      return this;
    }

    @Override
    @CanIgnoreReturnValue
    public CelCheckerBuilder addFunctionDeclarations(CelFunctionDecl... celFunctionDecls) {
      checkNotNull(celFunctionDecls);
      return addFunctionDeclarations(Arrays.asList(celFunctionDecls));
    }

    @Override
    public CelCheckerBuilder addFunctionDeclarations(Iterable<CelFunctionDecl> celFunctionDecls) {
      checkNotNull(celFunctionDecls);
      this.functionDeclarations.addAll(celFunctionDecls);
      return this;
    }

    @Override
    public CelCheckerBuilder addVarDeclarations(CelVarDecl... celVarDecls) {
      checkNotNull(celVarDecls);
      return addVarDeclarations(Arrays.asList(celVarDecls));
    }

    @Override
    public CelCheckerBuilder addVarDeclarations(Iterable<CelVarDecl> celVarDecls) {
      checkNotNull(celVarDecls);
      this.identDeclarations.addAll(celVarDecls);
      return this;
    }

    @Override
    public CelCheckerBuilder addProtoTypeMasks(ProtoTypeMask... typeMasks) {
      checkNotNull(typeMasks);
      return addProtoTypeMasks(Arrays.asList(typeMasks));
    }

    @Override
    public CelCheckerBuilder addProtoTypeMasks(Iterable<ProtoTypeMask> typeMasks) {
      checkNotNull(typeMasks);
      protoTypeMasks.addAll(typeMasks);
      return this;
    }

    @Override
    public CelCheckerBuilder setResultType(CelType resultType) {
      checkNotNull(resultType);
      this.expectedResultType = resultType;
      return this;
    }

    @Override
    public CelCheckerBuilder setProtoResultType(Type resultType) {
      checkNotNull(resultType);
      return setResultType(CelProtoTypes.typeToCelType(resultType));
    }

    @Override
    @Deprecated
    public CelCheckerBuilder setTypeProvider(TypeProvider typeProvider) {
      this.customTypeProvider = typeProvider;
      return this;
    }

    @Override
    public CelCheckerBuilder setTypeProvider(CelTypeProvider celTypeProvider) {
      this.celTypeProvider = celTypeProvider;
      return this;
    }

    @Override
    public CelCheckerBuilder addMessageTypes(Descriptor... descriptors) {
      return addMessageTypes(Arrays.asList(checkNotNull(descriptors)));
    }

    @Override
    public CelCheckerBuilder addMessageTypes(Iterable<Descriptor> descriptors) {
      this.messageTypes.addAll(checkNotNull(descriptors));
      return this;
    }

    @Override
    public CelCheckerBuilder addFileTypes(FileDescriptor... fileDescriptors) {
      return addFileTypes(Arrays.asList(checkNotNull(fileDescriptors)));
    }

    @Override
    public CelCheckerBuilder addFileTypes(Iterable<FileDescriptor> fileDescriptors) {
      this.fileTypes.addAll(checkNotNull(fileDescriptors));
      return this;
    }

    @Override
    public CelCheckerBuilder addFileTypes(FileDescriptorSet fileDescriptorSet) {
      checkNotNull(fileDescriptorSet);
      return addFileTypes(
          CelDescriptorUtil.getFileDescriptorsFromFileDescriptorSet(fileDescriptorSet));
    }

    @Override
    @Deprecated
    public CelCheckerBuilder setStandardEnvironmentEnabled(boolean value) {
      this.standardEnvironmentEnabled = value;
      return this;
    }

    @Override
    public CelCheckerBuilder setStandardDeclarations(CelStandardDeclarations standardDeclarations) {
      this.standardDeclarations = checkNotNull(standardDeclarations);
      return this;
    }

    @Override
    public CelCheckerBuilder addLibraries(CelCheckerLibrary... libraries) {
      checkNotNull(libraries);
      return this.addLibraries(Arrays.asList(libraries));
    }

    @Override
    public CelCheckerBuilder addLibraries(Iterable<? extends CelCheckerLibrary> libraries) {
      checkNotNull(libraries);
      this.celCheckerLibraries.addAll(libraries);
      return this;
    }

    // The following getters marked @VisibleForTesting exist for testing toCheckerBuilder copies
    // over all properties. Do not expose these to public
    @VisibleForTesting
    ImmutableSet.Builder<CelFunctionDecl> functionDecls() {
      return this.functionDeclarations;
    }

    @VisibleForTesting
    ImmutableSet.Builder<CelVarDecl> identDecls() {
      return this.identDeclarations;
    }

    @VisibleForTesting
    ImmutableSet.Builder<ProtoTypeMask> protoTypeMasks() {
      return this.protoTypeMasks;
    }

    @VisibleForTesting
    ImmutableSet.Builder<Descriptor> messageTypes() {
      return this.messageTypes;
    }

    @VisibleForTesting
    ImmutableSet.Builder<FileDescriptor> fileTypes() {
      return this.fileTypes;
    }

    @VisibleForTesting
    ImmutableSet.Builder<CelCheckerLibrary> checkerLibraries() {
      return this.celCheckerLibraries;
    }

    @VisibleForTesting
    CelStandardDeclarations standardDeclarations() {
      return this.standardDeclarations;
    }

    @VisibleForTesting
    @Nullable TypeProvider customTypeProvider() {
      return this.customTypeProvider;
    }

    @VisibleForTesting
    CelTypeProvider celTypeProvider() {
      return this.celTypeProvider;
    }

    @Override
    @CheckReturnValue
    public CelCheckerLegacyImpl build() {
      // Add libraries, such as extensions
      ImmutableSet<CelCheckerLibrary> checkerLibraries = celCheckerLibraries.build();
      checkerLibraries.forEach(celLibrary -> celLibrary.setCheckerOptions(this));

      // Configure the type provider.
      ImmutableSet<FileDescriptor> fileTypeSet = fileTypes.build();
      ImmutableSet<Descriptor> messageTypeSet = messageTypes.build();
      if (!messageTypeSet.isEmpty()) {
        fileTypeSet =
            new ImmutableSet.Builder<FileDescriptor>()
                .addAll(fileTypeSet)
                .addAll(messageTypeSet.stream().map(Descriptor::getFile).collect(toImmutableSet()))
                .build();
      }

      CelDescriptors celDescriptors =
          CelDescriptorUtil.getAllDescriptorsFromFileDescriptor(fileTypeSet);
      CelTypeProvider messageTypeProvider =
          ProtoMessageTypeProvider.newBuilder()
              .setAllowJsonFieldNames(celOptions.enableJsonFieldNames())
              .setCelDescriptors(celDescriptors)
              .build();

      if (celTypeProvider != null && fileTypeSet.isEmpty()) {
        messageTypeProvider = celTypeProvider;
      } else if (celTypeProvider != null) {
        messageTypeProvider =
            new CelTypeProvider.CombinedCelTypeProvider(
                ImmutableList.of(messageTypeProvider, celTypeProvider));
      }

      // Configure the declaration set, and possibly alter the type provider if ProtoDecl values
      // are provided as they may prevent the use of certain field selection patterns against the
      // proto.
      ImmutableSet<CelVarDecl> identDeclarationSet = identDeclarations.build();
      ImmutableSet<ProtoTypeMask> protoTypeMaskSet = protoTypeMasks.build();
      if (!protoTypeMaskSet.isEmpty()) {
        ProtoTypeMaskTypeProvider protoTypeMaskTypeProvider =
            new ProtoTypeMaskTypeProvider(messageTypeProvider, protoTypeMaskSet);
        ImmutableSet<String> declaredNames =
            identDeclarationSet.stream().map(CelVarDecl::name).collect(toImmutableSet());
        identDeclarationSet =
            ImmutableSet.<CelVarDecl>builder()
                .addAll(identDeclarationSet)
                .addAll(
                    protoTypeMaskTypeProvider.computeDeclsFromProtoTypeMasks().stream()
                        .filter(decl -> !declaredNames.contains(decl.name()))
                        .collect(toImmutableSet()))
                .build();
        messageTypeProvider = protoTypeMaskTypeProvider;
      }

      return new CelCheckerLegacyImpl(
          celOptions,
          container,
          identDeclarationSet,
          functionDeclarations.build(),
          Optional.fromNullable(expectedResultType),
          customTypeProvider,
          messageTypeProvider,
          standardEnvironmentEnabled,
          standardDeclarations,
          checkerLibraries,
          fileTypeSet,
          protoTypeMaskSet,
          DefaultDescriptorPool.create(celDescriptors),
          parent);
    }

    private Builder() {
      this(null);
    }

    private Builder(@Nullable CelCheckerLegacyImpl parent) {
      this.parent = parent;
      this.celOptions = CelOptions.newBuilder().build();
      this.identDeclarations = ImmutableSet.builder();
      this.functionDeclarations = ImmutableSet.builder();
      this.fileTypes = ImmutableSet.builder();
      this.messageTypes = ImmutableSet.builder();
      this.protoTypeMasks = ImmutableSet.builder();
      this.celCheckerLibraries = ImmutableSet.builder();
      this.container = CelContainer.ofName("");
    }
  }

  private CelCheckerLegacyImpl(
      CelOptions celOptions,
      CelContainer container,
      ImmutableSet<CelVarDecl> identDeclarations,
      ImmutableSet<CelFunctionDecl> functionDeclarations,
      Optional<CelType> expectedResultType,
      @Nullable TypeProvider typeProvider,
      CelTypeProvider celTypeProvider,
      boolean standardEnvironmentEnabled,
      @Nullable CelStandardDeclarations overriddenStandardDeclarations,
      ImmutableSet<CelCheckerLibrary> checkerLibraries,
      ImmutableSet<FileDescriptor> fileDescriptors,
      ImmutableSet<ProtoTypeMask> protoTypeMasks,
      CelDescriptorPool descriptorPool,
      @Nullable CelCheckerLegacyImpl parent) {

    this.celOptions = celOptions;
    this.container = container;
    this.identDeclarations = identDeclarations;
    this.functionDeclarations = functionDeclarations;
    this.expectedResultType = expectedResultType;
    this.typeProvider = typeProvider;
    this.celTypeProvider = celTypeProvider;
    this.standardEnvironmentEnabled = standardEnvironmentEnabled;
    this.overriddenStandardDeclarations = overriddenStandardDeclarations;
    this.checkerLibraries = checkerLibraries;
    this.fileDescriptors = fileDescriptors;
    this.protoTypeMasks = protoTypeMasks;
    this.descriptorPool = descriptorPool;
    if (overriddenStandardDeclarations != null) {
      this.standardDeclarations = overriddenStandardDeclarations;
    } else if (standardEnvironmentEnabled) {
      this.standardDeclarations = Env.newStandardDeclarations(celOptions);
    } else {
      this.standardDeclarations = null;
    }

    Errors errors = new Errors("", "");
    Env env =
        parent != null
                && parent.identDeclarationsByName != null
                && parent.functionDeclarationsByName != null
            ? extendEnv(
                parent,
                parent.identDeclarationsByName,
                parent.functionDeclarationsByName,
                errors)
            : newEnv(errors);
    Env.DeclGroup declGroup = env.getDeclGroup();
    boolean valid = errors.getErrorCount() == 0;
    this.identDeclarationsByName = valid ? declGroup.getIdents() : null;
    this.functionDeclarationsByName = valid ? declGroup.getFunctions() : null;
  }

  private static ImmutableList<CelIssue> errorsToIssues(Errors errors) {
    ImmutableList<Errors.Error> errorList = errors.getErrors();
    CelIssue.Builder issueBuilder = CelIssue.newBuilder().setSeverity(CelIssue.Severity.ERROR);
    return errorList.stream()
        .map(
            e -> {
              Errors.SourceLocation loc = errors.getPositionLocation(e.position());
              CelSourceLocation newLoc = CelSourceLocation.of(loc.line(), loc.column() - 1);
              return issueBuilder
                  .setExprId(e.exprId())
                  .setMessage(e.rawMessage())
                  .setSourceLocation(newLoc)
                  .build();
            })
        .collect(toImmutableList());
  }
}
