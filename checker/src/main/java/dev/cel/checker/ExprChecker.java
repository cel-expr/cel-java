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

import static com.google.common.base.Preconditions.checkNotNull;

import dev.cel.expr.CheckedExpr;
import dev.cel.expr.ParsedExpr;
import dev.cel.expr.Type;
import com.google.auto.value.AutoValue;
import com.google.common.base.Joiner;
import com.google.common.base.Optional;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.errorprone.annotations.CheckReturnValue;
import dev.cel.checker.Types.TypeComplexityLimitExceededException;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.CelContainer;
import dev.cel.common.CelFunctionDecl;
import dev.cel.common.CelMutableAst;
import dev.cel.common.CelOverloadDecl;
import dev.cel.common.CelProtoAbstractSyntaxTree;
import dev.cel.common.CelSource;
import dev.cel.common.CelVarDecl;
import dev.cel.common.Operator;
import dev.cel.common.annotations.Internal;
import dev.cel.common.ast.CelConstant;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.ast.CelExprVisitor;
import dev.cel.common.ast.CelMutableExpr;
import dev.cel.common.ast.CelMutableExpr.CelMutableCall;
import dev.cel.common.ast.CelMutableExpr.CelMutableComprehension;
import dev.cel.common.ast.CelMutableExpr.CelMutableIdent;
import dev.cel.common.ast.CelMutableExpr.CelMutableList;
import dev.cel.common.ast.CelMutableExpr.CelMutableMap;
import dev.cel.common.ast.CelMutableExpr.CelMutableSelect;
import dev.cel.common.ast.CelMutableExpr.CelMutableStruct;
import dev.cel.common.ast.CelReference;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelProtoTypes;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypeProvider;
import dev.cel.common.types.CelTypes;
import dev.cel.common.types.EnumType;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.OptionalType;
import dev.cel.common.types.ProtoMessageType;
import dev.cel.common.types.SimpleType;
import dev.cel.common.types.StructType;
import dev.cel.common.types.StructTypeReference;
import dev.cel.common.types.TypeType;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;
import org.jspecify.annotations.Nullable;

/**
 * The expression type checker.
 *
 * <p>CEL-Java library internals. Do not use.
 *
 * @deprecated Please migrate to CEL-Java Fluent APIs instead. See {@code CelCompilerFactory}.
 */
@Internal
@Deprecated
public final class ExprChecker {
  private static final CelSource.Extension JSON_NAME_EXTENSION =
      CelSource.Extension.create(
          "json_name",
          CelSource.Extension.Version.of(1, 1),
          CelSource.Extension.Component.COMPONENT_RUNTIME);

  /**
   * Deprecated type-check API.
   *
   * @deprecated Do not use. CEL-Java users should leverage the Fluent APIs instead. See {@code
   *     CelCompilerFactory}.
   */
  @CheckReturnValue
  @Deprecated
  public static CheckedExpr check(Env env, String inContainer, ParsedExpr parsedExpr) {
    return typecheck(env, inContainer, parsedExpr, Optional.absent());
  }

  /**
   * Deprecated type-check API.
   *
   * @deprecated Do not use. CEL-Java users should leverage the Fluent APIs instead. See {@code
   *     CelCompilerFactory}.
   */
  @CheckReturnValue
  @Deprecated
  public static CheckedExpr typecheck(
      Env env, String inContainer, ParsedExpr parsedExpr, Optional<Type> expectedResultType) {
    Optional<CelType> type =
        expectedResultType.isPresent()
            ? Optional.of(CelProtoTypes.typeToCelType(expectedResultType.get()))
            : Optional.absent();
    CelAbstractSyntaxTree ast =
        typecheck(
            env,
            CelContainer.ofName(inContainer),
            CelProtoAbstractSyntaxTree.fromParsedExpr(parsedExpr).getAst(),
            type);

    if (ast.isChecked()) {
      return CelProtoAbstractSyntaxTree.fromCelAst(ast).toCheckedExpr();
    }

    CheckedExpr.Builder checkedExpr =
        CheckedExpr.newBuilder()
            .setExpr(parsedExpr.getExpr())
            .setSourceInfo(parsedExpr.getSourceInfo());
    for (Long exprId : env.getTypeMap().keySet()) {
      checkedExpr.putTypeMap(exprId, CelProtoTypes.ERROR);
    }
    return checkedExpr.build();
  }

  /**
   * Type-checks the parsed expression within the given environment and returns a checked
   * expression. If an expected result type was given, then it verifies that that type matches the
   * actual result type. Conditions for type checking and the constructed {@link CheckedExpr} are
   * described in checked.proto.
   *
   * <p>CEL Library Internals. Do not use. CEL-Java users should use the Fluent APIs instead.
   */
  @CheckReturnValue
  @Internal
  public static CelAbstractSyntaxTree typecheck(
      Env env,
      CelContainer container,
      CelAbstractSyntaxTree ast,
      Optional<CelType> expectedResultType) {
    env.resetTypeAndRefMaps();
    final ExprChecker checker =
        new ExprChecker(
            env,
            container,
            ast.getSource().getPositionsMap(),
            new InferenceContext(),
            env.enableCompileTimeOverloadResolution(),
            env.enableHomogeneousLiterals(),
            env.enableNamespacedDeclarations(),
            env.maxTypeComplexity());

    CelMutableAst mutableAst = CelMutableAst.fromCelAst(ast);
    int initialScopeDepth = env.scopeDepth();
    try {
      checker.visit(mutableAst.expr());
      if (expectedResultType.isPresent()) {
        checker.assertType(mutableAst.expr(), expectedResultType.get());
      }
      // Walk over the final type map substituting any type parameters either by their bound value
      // or by DYN.
      ImmutableMap.Builder<Long, CelType> typeMap =
          ImmutableMap.builderWithExpectedSize(env.getTypeMap().size());
      for (Map.Entry<Long, CelType> entry : env.getTypeMap().entrySet()) {
        long exprId = entry.getKey();
        typeMap.put(
            exprId, checker.finalizeType(exprId, checker.getPosition(exprId), entry.getValue()));
      }

      CelAbstractSyntaxTree parsedAst = mutableAst.toParsedAst(/* retainSourcePositions= */ true);
      return CelAbstractSyntaxTree.newCheckedAst(
          parsedAst.getExpr(),
          parsedAst.getSource().toBuilder().addAllExtensions(checker.extensions).build(),
          env.getRefMap(),
          typeMap.buildOrThrow());
    } catch (TypeComplexityAbortException e) {
      env.resetTypeAndRefMaps();
      populateErrorTypes(env, ast);
      return CelAbstractSyntaxTree.newParsedAst(ast.getExpr(), ast.getSource());
    } finally {
      while (env.scopeDepth() > initialScopeDepth) {
        env.exitScope();
      }
    }
  }

  private static void populateErrorTypes(Env env, CelAbstractSyntaxTree ast) {
    Map<Long, CelType> typeMap = env.getTypeMap();
    new CelExprVisitor() {
      @Override
      public void visit(CelExpr expr) {
        typeMap.put(expr.id(), SimpleType.ERROR);
        if (expr.getKind() != CelExpr.ExprKind.Kind.NOT_SET) {
          super.visit(expr);
        }
      }
    }.visit(ast);
  }

  private final Env env;
  private final CelTypeProvider celTypeProvider;

  private final @Nullable TypeProvider legacyTypeProvider;

  private final CelContainer container;
  private final Map<Long, Integer> positionMap;
  private final InferenceContext inferenceContext;
  private final boolean compileTimeOverloadResolution;
  private final boolean homogeneousLiterals;
  private final boolean namespacedDeclarations;
  private final int maxTypeComplexity;
  private final Set<CelSource.Extension> extensions;

  /** Visit the {@code expr} value, routing to overloads based on the kind of expression. */
  public void visit(CelMutableExpr expr) {
    switch (expr.getKind()) {
      case CONSTANT:
        visit(expr, expr.constant());
        break;
      case IDENT:
        visit(expr, expr.ident());
        break;
      case SELECT:
        visit(expr, expr.select());
        break;
      case CALL:
        visit(expr, expr.call());
        break;
      case LIST:
        visit(expr, expr.list());
        break;
      case STRUCT:
        visit(expr, expr.struct());
        break;
      case MAP:
        visit(expr, expr.map());
        break;
      case COMPREHENSION:
        visit(expr, expr.comprehension());
        break;
      default:
        throw new IllegalArgumentException("unexpected expr kind");
    }
  }

  private void visit(CelMutableExpr expr, CelConstant constant) {
    switch (constant.getKind()) {
      case INT64_VALUE:
        env.setType(expr, SimpleType.INT);
        break;
      case UINT64_VALUE:
        env.setType(expr, SimpleType.UINT);
        break;
      case STRING_VALUE:
        env.setType(expr, SimpleType.STRING);
        break;
      case BYTES_VALUE:
        env.setType(expr, SimpleType.BYTES);
        break;
      case BOOLEAN_VALUE:
        env.setType(expr, SimpleType.BOOL);
        break;
      case NULL_VALUE:
        env.setType(expr, SimpleType.NULL_TYPE);
        break;
      case DOUBLE_VALUE:
        env.setType(expr, SimpleType.DOUBLE);
        break;
      case TIMESTAMP_VALUE:
        env.setType(expr, SimpleType.TIMESTAMP);
        break;
      case DURATION_VALUE:
        env.setType(expr, SimpleType.DURATION);
        break;
      default:
        throw new IllegalArgumentException("unexpected constant case: " + constant.getKind());
    }
  }

  private void visit(CelMutableExpr expr, CelMutableIdent ident) {
    CelVarDecl decl = env.lookupIdent(expr.id(), getPosition(expr), container, ident.name());
    checkNotNull(decl);
    if (decl.equals(Env.ERROR_IDENT_DECL)) {
      // error reported
      env.setType(expr, SimpleType.ERROR);
      env.setRef(expr, makeReference(decl.name(), decl));
      return;
    }

    String refName = maybeDisambiguate(ident.name(), decl.name());

    if (!refName.equals(ident.name())) {
      // Overwrite the identifier with its fully qualified name.
      expr.setIdent(CelMutableIdent.create(refName));
    }
    env.setType(expr, decl.type());
    env.setRef(expr, makeReference(refName, decl));
  }

  private void visit(CelMutableExpr expr, CelMutableSelect select) {
    // Before traversing down the tree, try to interpret as qualified name.
    String qname = asQualifiedName(expr);
    if (qname != null) {
      CelVarDecl decl = env.tryLookupCelIdent(container, qname);
      if (decl != null) {
        if (select.testOnly()) {
          env.reportError(expr.id(), getPosition(expr), "expression does not select a field");
          env.setType(expr, SimpleType.BOOL);
        } else {
          String refName = maybeDisambiguate(qname, decl.name());

          if (namespacedDeclarations) {
            // Rewrite the node to be a variable reference to the resolved fully-qualified
            // variable name.
            expr.setIdent(CelMutableIdent.create(refName));
          }
          env.setType(expr, decl.type());

          env.setRef(expr, makeReference(refName, decl));
        }
        return;
      }
    }
    // Interpret as field selection, first traversing down the operand.
    visit(select.operand());

    CelType resultType = visitSelectField(expr, select.operand(), select.field(), false);

    if (select.testOnly()) {
      resultType = SimpleType.BOOL;
    }
    env.setType(expr, resultType);
  }

  private void visit(CelMutableExpr expr, CelMutableCall call) {
    String functionName = call.function();
    if (Operator.OPTIONAL_SELECT.getFunction().equals(functionName)) {
      visitOptionalCall(expr, call);
      return;
    }
    // Traverse arguments.
    for (CelMutableExpr arg : call.args()) {
      visit(arg);
    }

    int position = getPosition(expr);
    OverloadResolution resolution;

    if (!call.target().isPresent()) {
      // Regular static call with simple name.
      CelFunctionDecl decl = env.lookupFunction(expr.id(), position, container, call.function());
      resolution = resolveOverload(expr.id(), position, decl, null, call.args());

      if (!decl.name().equals(call.function())) {
        if (namespacedDeclarations) {
          // Overwrite the function name with its fully qualified resolved name.
          expr.setCall(CelMutableCall.create(decl.name(), call.args()));
        }
      }
    } else {
      // Check whether the target is actually a qualified name for a static function.
      String qualifiedName = asQualifiedName(call.target().get());
      CelFunctionDecl decl =
          env.tryLookupCelFunction(container, qualifiedName + "." + call.function());
      if (decl != null) {
        resolution = resolveOverload(expr.id(), position, decl, null, call.args());

        if (namespacedDeclarations) {
          // The function name is namespaced and so preserving the target operand would
          // be an inaccurate representation of the desired evaluation behavior.
          // Overwrite with fully-qualified resolved function name sans receiver target.
          expr.setCall(CelMutableCall.create(decl.name(), call.args()));
        }
      } else {
        // Regular instance call.
        CelMutableExpr target = call.target().get();
        visit(target);
        resolution =
            resolveOverload(
                expr.id(),
                position,
                env.lookupFunction(expr.id(), getPosition(expr), container, call.function()),
                target,
                call.args());
      }
    }

    env.setType(expr, resolution.type());
    env.setRef(expr, resolution.reference());
  }

  private void visit(CelMutableExpr expr, CelMutableStruct struct) {
    // Determine the type of the message.
    CelType messageType = SimpleType.ERROR;
    CelVarDecl decl =
        env.lookupIdent(expr.id(), getPosition(expr), container, struct.messageName());
    if (!struct.messageName().equals(decl.name())) {
      struct.setMessageName(decl.name());
    }

    env.setRef(expr, CelReference.newBuilder().setName(decl.name()).build());
    CelType type = decl.type();
    if (!type.kind().equals(CelKind.ERROR)) {
      if (!type.kind().equals(CelKind.TYPE)) {
        // expected type of types
        type = specialize(expr, type);
        env.reportError(expr.id(), getPosition(expr), "'%s' is not a type", CelTypes.format(type));
      } else {
        messageType = ((TypeType) type).type();
        if (!messageType.kind().equals(CelKind.STRUCT)
            && !CelTypes.isWellKnownType(messageType.name())) {
          messageType = specialize(expr, messageType);
          env.reportError(
              expr.id(),
              getPosition(expr),
              "'%s' is not a message type",
              CelTypes.format(messageType));
          messageType = SimpleType.ERROR;
        }
      }
    }

    // When the type is well-known mark the expression with the CEL type rather than the proto type.
    if (Env.isWellKnownType(messageType)) {
      env.setType(expr, Env.getWellKnownType(messageType));
    } else {
      env.setType(expr, messageType);
    }

    // Check the field initializers.
    List<CelMutableStruct.Entry> entriesList = struct.entries();
    for (CelMutableStruct.Entry entry : entriesList) {
      CelMutableExpr value = entry.value();
      visit(value);

      CelType fieldType =
          getFieldType(entry.id(), getPosition(entry), messageType, entry.fieldKey());
      CelType valueType = env.getType(value);
      if (entry.optionalEntry()) {
        if (valueType instanceof OptionalType) {
          valueType = unwrapOptional(valueType);
        } else {
          assertIsAssignable(
              value.id(), getPosition(value), valueType, OptionalType.create(valueType));
        }
      }
      CelType specializedValueType = specialize(entry.id(), getPosition(entry), valueType);
      if (!isAssignable(entry.id(), getPosition(entry), specializedValueType, fieldType)) {
        CelType checkedFieldType = specialize(entry.id(), getPosition(entry), fieldType);
        env.reportError(
            expr.id(),
            getPosition(entry),
            "expected type of field '%s' is '%s' but provided type is '%s'",
            entry.fieldKey(),
            CelTypes.format(checkedFieldType),
            CelTypes.format(specializedValueType));
      }
    }
  }

  private void visit(CelMutableExpr expr, CelMutableMap map) {
    List<CelMutableMap.Entry> entries = map.entries();
    List<CelType> keyTypes = new ArrayList<>();
    List<CelType> valueTypes = new ArrayList<>();
    for (CelMutableMap.Entry entry : entries) {
      CelMutableExpr key = entry.key();
      visit(key);
      keyTypes.add(env.getType(key));

      CelMutableExpr value = entry.value();
      visit(value);

      CelType valueType = env.getType(value);
      if (entry.optionalEntry()) {
        if (valueType instanceof OptionalType) {
          valueType = unwrapOptional(valueType);
        } else {
          assertIsAssignable(
              value.id(), getPosition(value), valueType, OptionalType.create(valueType));
        }
      }

      valueTypes.add(valueType);
    }
    setSubstitutedType(
        expr,
        MapType.create(
            joinTypes(expr, "key", i -> entries.get(i).key(), keyTypes),
            joinTypes(expr, "value", i -> entries.get(i).value(), valueTypes)));
  }

  private void visit(CelMutableExpr expr, CelMutableList list) {
    List<CelMutableExpr> elementsList = list.elements();
    List<CelType> elemTypes = new ArrayList<>();
    HashSet<Integer> optionalIndices = new HashSet<>(list.optionalIndices());
    for (int i = 0; i < elementsList.size(); i++) {
      CelMutableExpr elem = elementsList.get(i);
      visit(elem);

      CelType elemType = env.getType(elem);
      if (optionalIndices.contains(i)) {
        if (elemType instanceof OptionalType) {
          elemType = unwrapOptional(elemType);
        } else {
          assertIsAssignable(elem.id(), getPosition(elem), elemType, OptionalType.create(elemType));
        }
      }

      elemTypes.add(elemType);
    }
    setSubstitutedType(
        expr, ListType.create(joinTypes(expr, "elem", elementsList::get, elemTypes)));
  }

  private void visit(CelMutableExpr expr, CelMutableComprehension compre) {
    visit(compre.iterRange());
    visit(compre.accuInit());
    CelType accuType = env.getType(compre.accuInit());
    CelType rangeType = specialize(compre.iterRange(), env.getType(compre.iterRange()));
    CelType varType;
    CelType varType2 = null;
    switch (rangeType.kind()) {
      case LIST:
        varType = ((ListType) rangeType).elemType();
        if (!Strings.isNullOrEmpty(compre.iterVar2())) {
          varType2 = varType;
          varType = SimpleType.INT;
        }
        break;
      case MAP:
        // Ranges over the keys.
        varType = ((MapType) rangeType).keyType();
        if (!Strings.isNullOrEmpty(compre.iterVar2())) {
          varType2 = ((MapType) rangeType).valueType();
        }
        break;
      case DYN:
      case ERROR:
        varType = SimpleType.DYN;
        varType2 = SimpleType.DYN;
        break;
      case TYPE_PARAM:
        // Mark the range as DYN to avoid its free variable being associated with the wrong type
        // based on an earlier or later use. The isAssignable call will ensure that type
        // substitutions are updated for the type param.
        isAssignable(
            compre.iterRange().id(), getPosition(compre.iterRange()), SimpleType.DYN, rangeType);
        // Mark the variable type as DYN.
        varType = SimpleType.DYN;
        varType2 = SimpleType.DYN;
        break;
      default:
        env.reportError(
            expr.id(),
            getPosition(compre.iterRange()),
            "expression of type '%s' cannot be range of a comprehension "
                + "(must be list, map, or dynamic)",
            CelTypes.format(rangeType));
        varType = SimpleType.DYN;
        varType2 = SimpleType.DYN;
        break;
    }

    // Declare accumulation variable on outer scope.
    env.enterComprehensionScope();
    env.add(CelVarDecl.newVarDeclaration(compre.accuVar(), accuType));
    // Declare iteration variable on inner scope.
    env.enterComprehensionScope();
    env.add(CelVarDecl.newVarDeclaration(compre.iterVar(), varType));
    if (!Strings.isNullOrEmpty(compre.iterVar2())) {
      env.add(CelVarDecl.newVarDeclaration(compre.iterVar2(), varType2));
    }
    visit(compre.loopCondition());
    assertType(compre.loopCondition(), SimpleType.BOOL);
    visit(compre.loopStep());
    assertType(compre.loopStep(), accuType);
    // Forget iteration variable, as result expression must only depend on accu.
    env.exitScope();
    visit(compre.result());
    env.exitScope();

    setSubstitutedType(expr, env.getType(compre.result()));
  }

  private CelReference makeReference(String name, CelVarDecl decl) {
    CelReference.Builder ref = CelReference.newBuilder().setName(name);
    decl.constant().ifPresent(ref::setValue);
    return ref.build();
  }

  /**
   * Returns the reference name, prefixed with a leading dot when a comprehension variable would
   * otherwise shadow the resolved name.
   */
  private String maybeDisambiguate(String originalName, String resolvedName) {
    if (originalName.equals(resolvedName)) {
      return resolvedName;
    }
    int dotIndex = resolvedName.indexOf('.');
    String localName = dotIndex > 0 ? resolvedName.substring(0, dotIndex) : resolvedName;
    return env.tryLookupCelIdentFromLocalScopes(localName) != null
        ? "." + resolvedName
        : resolvedName;
  }

  private OverloadResolution resolveOverload(
      long callExprId,
      int position,
      @Nullable CelFunctionDecl function,
      @Nullable CelMutableExpr target,
      List<CelMutableExpr> args) {
    if (function == null || function.equals(Env.ERROR_FUNCTION_DECL)) {
      // Error reported, just return error value.
      return OverloadResolution.of(CelReference.newBuilder().build(), SimpleType.ERROR);
    }
    List<CelType> argTypes = new ArrayList<>();
    if (target != null) {
      argTypes.add(specialize(target, env.getType(target)));
    }
    for (CelMutableExpr arg : args) {
      argTypes.add(specialize(arg, env.getType(arg)));
    }
    CelType resultType = null; // For most common result type.
    ImmutableList<CelType> firstCandArgTypes = null;
    CelReference.Builder refBuilder = CelReference.newBuilder();
    List<ImmutableList<CelType>> excludedCandArgTypes = new ArrayList<>();
    for (CelOverloadDecl overload : function.overloads()) {
      boolean isInstance = overload.isInstanceFunction();
      if ((target == null && isInstance) || (target != null && !isInstance)) {
        // not a compatible call style.
        continue;
      }
      CelType overloadType =
          CelTypes.createFunctionType(overload.resultType(), overload.parameterTypes());
      if (!overload.typeParameterNames().isEmpty()) {
        // Instantiate overload's type with fresh type variables.
        overloadType = inferenceContext.newInstance(overload.typeParameterNames(), overloadType);
      }
      ImmutableList<CelType> candArgTypes =
          overloadType.parameters().subList(1, overloadType.parameters().size());
      if (isAssignable(callExprId, position, argTypes, candArgTypes)) {
        // Collect overload id.
        refBuilder.addOverloadIds(overload.overloadId());
        CelType fnResultType = specialize(callExprId, position, overloadType.parameters().get(0));
        if (resultType == null) {
          resultType = fnResultType;
          firstCandArgTypes = candArgTypes;
        } else {
          resultType = specialize(callExprId, position, resultType);
          if (!resultType.equals(fnResultType)) {
            // TODO: Consider joining result types of successful candidates when the
            // types are assignable, but not the same. Note, type assignability checks here seem to
            // mutate the type substitutions list in unexpected ways that result in errant results.
            resultType = SimpleType.DYN;
          }
          if (compileTimeOverloadResolution) {
            // In compile-time overload resolution mode report this situation as an error.
            env.reportError(
                callExprId,
                position,
                "found more than one matching overload for '%s' applied to '%s': %s and also %s",
                function.name(),
                TypeFormatter.formatFunction(argTypes, target != null),
                TypeFormatter.formatFunction(firstCandArgTypes, target != null),
                TypeFormatter.formatFunction(candArgTypes, target != null));
          }
        }
      } else {
        excludedCandArgTypes.add(candArgTypes);
      }
    }
    if (resultType == null) {
      // Non-bool operands of the logical operators and non-bool conditions of the conditional
      // operator are reported individually, as this is more precise than reporting that no
      // overload matches.
      boolean reportedBoolOperandsErrors = reportBoolOperandsErrors(function.name(), args);
      if (!reportedBoolOperandsErrors) {
        List<String> excludedCands = new ArrayList<>(excludedCandArgTypes.size());
        for (ImmutableList<CelType> candArgTypes : excludedCandArgTypes) {
          excludedCands.add(TypeFormatter.formatFunction(candArgTypes, target != null));
        }
        env.reportError(
            callExprId,
            position,
            "found no matching overload for '%s' applied to '%s'%s",
            function.name(),
            TypeFormatter.formatFunction(argTypes, target != null),
            excludedCands.isEmpty()
                ? ""
                : " (candidates: " + Joiner.on(',').join(excludedCands) + ")");
      }
      resultType = SimpleType.ERROR;
    }
    return OverloadResolution.of(refBuilder.build(), resultType);
  }

  /**
   * Reports a type mismatch for each operand of a logical operator ({@code _&&_}, {@code _||_}),
   * and for the condition of the conditional operator ({@code _?_:_}), which is not a {@code bool}.
   *
   * @return whether any error was reported.
   */
  private boolean reportBoolOperandsErrors(String functionName, List<CelMutableExpr> args) {
    List<CelMutableExpr> boolArgs;
    if (functionName.equals(Operator.LOGICAL_AND.getFunction())
        || functionName.equals(Operator.LOGICAL_OR.getFunction())) {
      boolArgs = args;
    } else if (functionName.equals(Operator.CONDITIONAL.getFunction())) {
      // Only the condition must be a bool: the branches can have any type.
      boolArgs = args.subList(0, 1);
    } else {
      return false;
    }

    boolean reported = false;
    for (CelMutableExpr arg : boolArgs) {
      CelType argType = env.getType(arg);
      if (!isAssignable(arg.id(), getPosition(arg), argType, SimpleType.BOOL)) {
        env.reportError(
            arg.id(),
            getPosition(arg),
            "expected type '%s' but found '%s'",
            CelTypes.format(SimpleType.BOOL),
            CelTypes.format(specialize(arg, argType)));
        reported = true;
      }
    }
    return reported;
  }

  // Return value from visit is not needed as the subtree is not rewritten here.
  @SuppressWarnings("CheckReturnValue")
  private CelType visitSelectField(
      CelMutableExpr expr, CelMutableExpr operand, String field, boolean isOptional) {
    CelType operandType = specialize(operand, env.getType(operand));
    CelType resultType = SimpleType.ERROR;

    if (operandType instanceof OptionalType) {
      isOptional = true;
      operandType = unwrapOptional(operandType);
    }

    if (!Types.isDynOrError(operandType)) {
      if (operandType.kind().equals(CelKind.STRUCT)) {
        CelType fieldType = getFieldType(expr.id(), getPosition(expr), operandType, field);
        if (!fieldType.equals(SimpleType.ERROR)) {
          ProtoMessageType protoMessageType = resolveProtoMessageType(operandType);
          if (protoMessageType != null && protoMessageType.isJsonName(field)) {
            extensions.add(JSON_NAME_EXTENSION);
          }
        }
        // Type of the field
        resultType = fieldType;
      } else if (operandType.kind().equals(CelKind.MAP)) {
        resultType = ((MapType) operandType).valueType();
      } else if (operandType.kind().equals(CelKind.TYPE_PARAM)) {
        // Mark the operand as type DYN to avoid cases where the free type variable might take on
        // an incorrect type if used in multiple locations.
        //
        // The assignability test will update the type substitutions for the type parameter with the
        // type DYN. This ensures that the operand type is appropriately flagged as DYN even though
        // it has already been assigned a TypeParam type from an earlier call flow.
        isAssignable(operand.id(), getPosition(operand), SimpleType.DYN, operandType);

        // Mark the result type as DYN since no meaningful type inferences can be made from this
        // field selection.
        resultType = SimpleType.DYN;
      } else {
        env.reportError(
            expr.id(),
            getPosition(expr),
            "type '%s' does not support field selection",
            CelTypes.format(operandType));
      }
    } else {
      resultType = SimpleType.DYN;
    }

    // If the target type was optional coming in, then the result must be optional going out.
    if (isOptional) {
      resultType = specialize(expr, OptionalType.create(resultType));
    }
    return resultType;
  }

  private @Nullable ProtoMessageType resolveProtoMessageType(CelType operandType) {
    if (operandType instanceof ProtoMessageType) {
      return (ProtoMessageType) operandType;
    }

    if (operandType.kind().equals(CelKind.STRUCT)) {
      // This is either a StructTypeReference or just a Struct. Attempt to search for
      // ProtoMessageType that may exist in the type provider.
      CelType resolvedType = celTypeProvider.findType(operandType.name()).orElse(null);
      if (resolvedType instanceof ProtoMessageType) {
        return (ProtoMessageType) resolvedType;
      }
    }

    return null;
  }

  private void visitOptionalCall(CelMutableExpr expr, CelMutableCall call) {
    CelMutableExpr operand = call.args().get(0);
    CelMutableExpr field = call.args().get(1);
    if (!field.getKind().equals(CelExpr.ExprKind.Kind.CONSTANT)
        || !field.constant().getKind().equals(CelConstant.Kind.STRING_VALUE)) {

      env.reportError(expr.id(), getPosition(field), "unsupported optional field selection");
      return;
    }

    visit(operand);

    CelType resultType = visitSelectField(expr, operand, field.constant().stringValue(), true);
    env.setType(expr, resultType);
    env.setRef(expr, CelReference.newBuilder().addOverloadIds("select_optional_field").build());
  }

  /**
   * Attempt to interpret an expression as a qualified name. This traverses select and getIdent
   * expression and returns the name they constitute, or null if the expression cannot be
   * interpreted like this.
   */
  private @Nullable String asQualifiedName(CelMutableExpr expr) {
    switch (expr.getKind()) {
      case IDENT:
        return expr.ident().name();
      case SELECT:
        String qname = asQualifiedName(expr.select().operand());
        if (qname != null) {
          return qname + "." + expr.select().field();
        }
        return null;
      default:
        return null;
    }
  }

  /** Returns the field type given a type instance and field name. */
  private CelType getFieldType(long exprId, int position, CelType type, String fieldName) {
    String typeName = type.name();
    CelType resolvedType = celTypeProvider.findType(typeName).orElse(null);
    if (resolvedType instanceof StructType) {
      StructType structType = (StructType) resolvedType;
      StructType.Field field = structType.findField(fieldName).orElse(null);
      if (field != null) {
        return normalizeFieldType(field.type());
      }
      if (structType instanceof ProtoMessageType) {
        ProtoMessageType.Extension extension =
            ((ProtoMessageType) structType).findExtension(fieldName).orElse(null);
        if (extension != null) {
          return normalizeFieldType(extension.type());
        }
      }
      if (legacyTypeProvider != null) {
        Optional<CelType> extensionType =
            lookupLegacyExtensionType(legacyTypeProvider, typeName, fieldName);
        if (extensionType.isPresent()) {
          return extensionType.get();
        }
      }
      env.reportError(exprId, position, "undefined field '%s'", fieldName);
      return SimpleType.ERROR;
    }

    if (legacyTypeProvider != null && legacyTypeProvider.lookupCelType(typeName).isPresent()) {
      Optional<CelType> legacyFieldType =
          lookupLegacyFieldType(legacyTypeProvider, type, fieldName);
      if (legacyFieldType.isPresent()) {
        return legacyFieldType.get();
      }
      env.reportError(exprId, position, "undefined field '%s'", fieldName);
      return SimpleType.ERROR;
    }

    // Message/Struct was added as a variable to the environment but the descriptor was not
    // provided
    String errorMessage =
        String.format("Message type resolution failure while referencing field '%s'.", fieldName);
    if (type.kind().equals(CelKind.STRUCT) || CelTypes.isWellKnownType(typeName)) {
      errorMessage +=
          String.format(
              " Ensure that the descriptor for type '%s' was added to the environment", typeName);
    }
    env.reportError(exprId, position, errorMessage);
    return SimpleType.ERROR;
  }

  private static CelType normalizeFieldType(CelType celType) {
    if (celType instanceof EnumType) {
      return SimpleType.INT;
    }
    if (celType instanceof StructType) {
      return StructTypeReference.create(celType.name());
    }
    if (celType instanceof ListType) {
      ListType listType = (ListType) celType;
      if (listType.hasElemType()) {
        CelType normalizedElemType = normalizeFieldType(listType.elemType());
        if (!normalizedElemType.equals(listType.elemType())) {
          return ListType.create(normalizedElemType);
        }
      }
      return listType;
    }
    if (celType instanceof MapType) {
      MapType mapType = (MapType) celType;
      CelType normalizedKeyType = normalizeFieldType(mapType.keyType());
      CelType normalizedValueType = normalizeFieldType(mapType.valueType());
      if (!normalizedKeyType.equals(mapType.keyType())
          || !normalizedValueType.equals(mapType.valueType())) {
        return MapType.create(normalizedKeyType, normalizedValueType);
      }
      return mapType;
    }
    return celType;
  }

  /** TODO: Remove after cl/984117942 is submitted. */
  private static Optional<CelType> lookupLegacyFieldType(
      TypeProvider legacyTypeProvider, CelType type, String fieldName) {
    Type messageType = CelProtoTypes.createMessage(type.name());
    TypeProvider.FieldType legacyFieldType =
        legacyTypeProvider.lookupFieldType(messageType, fieldName);
    if (legacyFieldType != null) {
      return Optional.of(legacyFieldType.celType());
    }
    return lookupLegacyExtensionType(legacyTypeProvider, type.name(), fieldName);
  }

  private static Optional<CelType> lookupLegacyExtensionType(
      TypeProvider legacyTypeProvider, String typeName, String fieldName) {
    TypeProvider.ExtensionFieldType extensionFieldType =
        legacyTypeProvider.lookupExtensionType(fieldName);
    if (extensionFieldType != null
        && extensionFieldType.messageType().getMessageType().equals(typeName)) {
      return Optional.of(extensionFieldType.fieldType().celType());
    }
    return Optional.absent();
  }

  private CelType joinTypes(
      CelMutableExpr containerExpr,
      String typeVarPrefix,
      IntFunction<CelMutableExpr> exprAt,
      List<CelType> types) {
    if (types.isEmpty()) {
      return inferenceContext.newTypeVar(typeVarPrefix);
    }
    try {
      return inferenceContext
          .join(
              types,
              (precedingJoin, mismatchIndex) -> {
                if (homogeneousLiterals) {
                  CelMutableExpr expr = exprAt.apply(mismatchIndex);
                  reportTypeMismatch(
                      expr.id(),
                      getPosition(expr),
                      specialize(expr, types.get(mismatchIndex)),
                      precedingJoin);
                }
              },
              maxTypeComplexity)
          .orElse(SimpleType.DYN);
    } catch (TypeComplexityLimitExceededException e) {
      throw abortTypeComplexityLimit(containerExpr.id(), getPosition(containerExpr), e);
    }
  }

  private void assertIsAssignable(long exprId, int position, CelType actual, CelType expected) {
    actual = specialize(exprId, position, actual);
    expected = specialize(exprId, position, expected);
    if (!isAssignable(exprId, position, actual, expected)) {
      reportTypeMismatch(exprId, position, actual, expected);
    }
  }

  private void setSubstitutedType(CelMutableExpr expr, CelType type) {
    env.setType(expr, specialize(expr, type));
  }

  private CelType specialize(CelMutableExpr expr, CelType type) {
    return specialize(expr.id(), getPosition(expr), type);
  }

  private CelType specialize(long exprId, int position, CelType type) {
    try {
      return inferenceContext.specialize(type, maxTypeComplexity);
    } catch (TypeComplexityLimitExceededException e) {
      throw abortTypeComplexityLimit(exprId, position, e);
    }
  }

  private CelType finalizeType(long exprId, int position, CelType type) {
    try {
      return inferenceContext.finalize(type, maxTypeComplexity);
    } catch (TypeComplexityLimitExceededException e) {
      throw abortTypeComplexityLimit(exprId, position, e);
    }
  }

  private boolean isAssignable(long exprId, int position, CelType actual, CelType expected) {
    try {
      return inferenceContext.isAssignable(actual, expected, maxTypeComplexity);
    } catch (TypeComplexityLimitExceededException e) {
      throw abortTypeComplexityLimit(exprId, position, e);
    }
  }

  private boolean isAssignable(
      long exprId, int position, List<CelType> actuals, List<CelType> expecteds) {
    try {
      return inferenceContext.isAssignable(actuals, expecteds, maxTypeComplexity);
    } catch (TypeComplexityLimitExceededException e) {
      throw abortTypeComplexityLimit(exprId, position, e);
    }
  }

  private TypeComplexityAbortException abortTypeComplexityLimit(
      long exprId, int position, TypeComplexityLimitExceededException cause) {
    env.reportError(exprId, position, "maximum type complexity exceeded: %d", maxTypeComplexity);
    return new TypeComplexityAbortException(cause);
  }

  private void reportTypeMismatch(long exprId, int position, CelType actual, CelType expected) {
    env.reportError(
        exprId,
        position,
        "expected type '%s' but found '%s'",
        CelTypes.format(expected),
        CelTypes.format(actual));
  }

  private CelType unwrapOptional(CelType type) {
    return type.parameters().get(0);
  }

  private void assertType(CelMutableExpr expr, CelType type) {
    assertIsAssignable(expr.id(), getPosition(expr), env.getType(expr), type);
  }

  private int getPosition(CelMutableExpr expr) {
    return getPosition(expr.id());
  }

  private int getPosition(CelMutableStruct.Entry entry) {
    return getPosition(entry.id());
  }

  private int getPosition(long exprId) {
    Integer pos = positionMap.get(exprId);
    return pos == null ? 0 : pos;
  }

  private ExprChecker(
      Env env,
      CelContainer container,
      Map<Long, Integer> positionMap,
      InferenceContext inferenceContext,
      boolean compileTimeOverloadResolution,
      boolean homogeneousLiterals,
      boolean namespacedDeclarations,
      int maxTypeComplexity) {
    this.env = checkNotNull(env);
    this.celTypeProvider = env.getCelTypeProvider();
    this.legacyTypeProvider = env.getTypeProvider();
    this.positionMap = checkNotNull(positionMap);
    this.container = checkNotNull(container);
    this.inferenceContext = checkNotNull(inferenceContext);
    this.compileTimeOverloadResolution = compileTimeOverloadResolution;
    this.homogeneousLiterals = homogeneousLiterals;
    this.namespacedDeclarations = namespacedDeclarations;
    this.maxTypeComplexity = maxTypeComplexity;
    this.extensions = new HashSet<>();
  }

  private static final class TypeComplexityAbortException extends RuntimeException {
    TypeComplexityAbortException(TypeComplexityLimitExceededException cause) {
      super(cause);
    }
  }

  /** Helper object for holding an overload resolution result. */
  @AutoValue
  protected abstract static class OverloadResolution {

    /** The {@code Reference} to the declaration name and overload id. */
    public abstract CelReference reference();

    /** The {@code Type} of the result associated with the overload. */
    public abstract CelType type();

    /** Construct a new {@code OverloadResolution} from a {@code reference} and {@code type}. */
    public static OverloadResolution of(CelReference reference, CelType type) {
      return new AutoValue_ExprChecker_OverloadResolution(reference, type);
    }
  }
}
