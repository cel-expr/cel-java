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

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.collect.ImmutableSet.toImmutableSet;

import com.google.auto.value.AutoValue;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.Streams;
import com.microsoft.z3.ArrayExpr;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import com.microsoft.z3.FuncDecl;
import com.microsoft.z3.Model;
import com.microsoft.z3.SeqExpr;
import com.microsoft.z3.Sort;
import dev.cel.checker.CelStandardDeclarations.StandardFunction.Overload.DateTime;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.Operator;
import dev.cel.common.ast.CelBlock;
import dev.cel.common.ast.CelConstant;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.ast.CelExpr.CelList;
import dev.cel.common.ast.CelExpr.ExprKind;
import dev.cel.common.ast.CelReference;
import dev.cel.common.internal.CelDescriptorPool;
import dev.cel.common.internal.WellKnownProto;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypeProvider;
import dev.cel.common.types.CelTypes;
import dev.cel.common.types.DefaultTypeProvider;
import dev.cel.common.types.EnumType;
import dev.cel.common.types.SimpleType;
import dev.cel.common.types.StructType;
import dev.cel.common.types.TypeType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Internal translator from CEL AST to Z3 SMT expressions using a 4-valued logic tagged union.
 *
 * <p><b>Lifetime & Mutability:</b> This translator is stateful and highly mutable. It accumulates
 * constraints and symbol bindings in a shared {@link CelZ3TranslationContext}, and literal caches
 * in itself and its delegate translators.
 *
 * <ul>
 *   <li>It is <b>not thread-safe</b>.
 *   <li>It is strictly bound to the lifecycle of a single Z3 {@link Context}.
 *   <li>It should be instantiated once per verification task.
 *   <li>For equivalence checks involving multiple ASTs, the <b>same</b> translator instance must be
 *       used to translate all ASTs. This ensures that uninterpreted functions (like field accesses)
 *       and type constraints are correctly shared and unified across the expressions.
 * </ul>
 */
@SuppressWarnings({"unchecked", "rawtypes"}) // Z3 Java API uses raw types.
final class CelAstToZ3Translator {
  private static final String MAP_REF_PREFIX = "!mapRef_";
  private static final String LIST_REF_PREFIX = "!listRef_";
  private static final String FUNCTION_PREFIX = "!fn_";
  private static final ImmutableSet<String> FALLIBLE_TIME_OVERLOADS =
      EnumSet.allOf(DateTime.class).stream()
          .map(o -> o.celOverloadDecl().overloadId())
          .collect(toImmutableSet());
  private static final ImmutableSet<String> BUILTIN_NON_MESSAGE_TYPE_NAMES =
      Streams.concat(
              DefaultTypeProvider.getInstance().types().stream().map(CelType::name),
              Stream.of(SimpleType.DYN.name(), "google.protobuf.NullValue"),
              EnumSet.allOf(WellKnownProto.class).stream()
                  .map(WellKnownProto::typeName)
                  .filter(CelTypes::isWellKnownType))
          .collect(toImmutableSet());
  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final CelZ3TranslationContext context;
  private final CelZ3TypeConstraintGenerator typeConstraintGenerator;
  private final CelZ3OperatorTranslator operatorTranslator;
  private final CelZ3ComprehensionTranslator comprehensionTranslator;
  private final CelZ3StructTranslator structTranslator;
  private final CelZ3Equality equality;
  private final SelectTranslator selectTranslator;
  private final ImmutableSet<String> unknownIdentifiers;
  private final Map<SeqExpr<?>, Expr<?>> listLiteralCache;
  private final Set<String> enumTypeNames;
  private final Map<MapLiteralKey, Expr<?>> mapLiteralCache;

  /**
   * Returns all Z3 type constraints accumulated across translated ASTs; call after translating
   * every AST in the query.
   */
  ImmutableSet<BoolExpr> getTypeConstraints() {
    ImmutableSet.Builder<BoolExpr> all =
        ImmutableSet.<BoolExpr>builder().addAll(context.constraints());
    if (context.hasObservedTruncatedTypeConstraint()) {
      all.add(
          ctx.mkEq(
              context.anyTruncatedTypeConstraint(),
              typeConstraintGenerator.anyTruncatedTypeConstraint()));
    }
    if (typeSystem.hasValidStructTypeConstraint()) {
      Streams.concat(BUILTIN_NON_MESSAGE_TYPE_NAMES.stream(), enumTypeNames.stream())
          .map(typeSystem::isNonStructTypeName)
          .forEach(all::add);
    }
    return all.addAll(context.truncatedFieldRulePropagations()).build();
  }

  BoolExpr hasUnmodeledResult() {
    return context.hasUnmodeledResult();
  }

  ImmutableList<String> approximationSources(Model model, BoolExpr taint) {
    return context.approximationSources(model, taint);
  }

  BoolExpr recordApproximation(String description, BoolExpr condition) {
    return context.recordApproximation(description, condition);
  }

  BoolExpr resultsMayDifferInKeyOrders(
      TranslatedValue a,
      CelAbstractSyntaxTree astA,
      TranslatedValue b,
      CelAbstractSyntaxTree astB) {
    return equality.resultsMayDifferInKeyOrders(a, astA, b, astB);
  }

  BoolExpr distinctTruncatedMaps(Expr<?> a, Expr<?> b) {
    return context.distinctTruncatedMaps(a, b);
  }

  CelZ3TypeSystem getTypeSystem() {
    return typeSystem;
  }

  /** Returns the input variables, in order of first appearance. */
  Set<Expr<?>> getInputVariables() {
    return context.inputVariables();
  }

  /**
   * Binds an identifier name in the symbol table to an already-translated value. Used to bind
   * reserved policy symbols such as 'rule.result' to the composed policy graph.
   */
  void bindSymbol(String varName, TranslatedValue value) {
    context.bindSymbol(varName, value);
  }

  ImmutableList<BoolExpr> linkEmptyContainersContradictedBy(Model model) {
    return context.linkEmptyContainersContradictedBy(model);
  }

  ImmutableList<BoolExpr> defineDeepContainersContradictedBy(Model model) {
    return typeConstraintGenerator.defineDeepContainersContradictedBy(model);
  }

  TranslatedValue translate(CelAbstractSyntaxTree ast) {
    ast.getTypeMap().values().forEach(this::collectEnumTypeNames);
    TranslatedValue result;
    CelBlock celBlock = CelBlock.extract(ast).orElse(null);
    if (celBlock != null) {
      result = translateBlock(celBlock.indices(), 0, celBlock.result(), ast);
    } else {
      result = translateExpr(ast.getExpr(), ast);
    }

    Set<Expr<?>> visited = new LinkedHashSet<>();
    Set<Expr<?>> listRefs = new LinkedHashSet<>();
    Set<Expr<?>> mapRefs = new LinkedHashSet<>();
    Set<Expr<?>> msgRefs = new LinkedHashSet<>();
    Set<Expr<?>> optRefs = new LinkedHashSet<>();

    for (Expr<?> constraint : context.constraints()) {
      collectReferences(constraint, visited, listRefs, mapRefs, msgRefs, optRefs);
    }
    collectReferences(result.z3Expr(), visited, listRefs, mapRefs, msgRefs, optRefs);

    CelZ3ExtensionalityAxioms.generateAxioms(ctx, typeSystem, listRefs, msgRefs)
        .forEach(context::addConstraint);
    typeSystem.registerMapRefs(mapRefs);
    // A present optional holds a CEL value, even when the optional is held by a dyn, and is the
    // optional of that value.
    for (Expr<?> ref : optRefs) {
      BoolExpr isPresent =
          ctx.mkAnd(typeSystem.isOptional(ref.getArgs()[0]), typeSystem.optHasValue(ref));
      Expr<?> value = typeSystem.getOptionalValue(ref);
      context.constrainValidValue(isPresent, value);
      context.addConstraint(
          ctx.mkImplies(
              isPresent, ctx.mkEq(ctx.mkApp(typeSystem.optionalOfRefFunc(), value), ref)));
    }

    return result;
  }

  private void collectReferences(
      Expr<?> expr,
      Set<Expr<?>> visited,
      Set<Expr<?>> listRefs,
      Set<Expr<?>> mapRefs,
      Set<Expr<?>> msgRefs,
      Set<Expr<?>> optRefs) {
    if (!visited.add(expr)) {
      return;
    }
    Sort sort = expr.getSort();
    if (sort.equals(typeSystem.listRefSort())) {
      listRefs.add(expr);
    } else if (sort.equals(typeSystem.mapRefSort())) {
      mapRefs.add(expr);
    } else if (sort.equals(typeSystem.messageRefSort())) {
      msgRefs.add(expr);
    }
    if (expr.isApp() && typeSystem.isOptionalRefAccessor(expr.getFuncDecl())) {
      optRefs.add(expr);
    }

    if (expr.isApp()) {
      for (Expr<?> arg : expr.getArgs()) {
        collectReferences(arg, visited, listRefs, mapRefs, msgRefs, optRefs);
      }
    }
  }

  private TranslatedValue translateExpr(CelExpr celExpr, CelAbstractSyntaxTree ast) {
    ExprKind.Kind kind = celExpr.exprKind().getKind();

    switch (kind) {
      case CONSTANT:
        return translateConstant(celExpr);
      case IDENT:
        return translateIdent(celExpr, ast);
      case SELECT:
        return selectTranslator.translateSelect(celExpr, ast);
      case CALL:
        return translateCall(celExpr, ast);
      case LIST:
        return translateList(celExpr, ast);
      case MAP:
        return translateMap(celExpr, ast);
      case STRUCT:
        return structTranslator.translateStruct(celExpr, ast);
      case COMPREHENSION:
        return comprehensionTranslator.translateComprehension(celExpr, ast);
      default:
        throw new IllegalArgumentException("Unsupported expression kind: " + kind);
    }
  }

  private TranslatedValue translateConstant(CelExpr celExpr) {
    CelConstant constant = celExpr.constant();
    Expr<?> val;
    switch (constant.getKind()) {
      case BOOLEAN_VALUE:
        val = typeSystem.mkBool(constant.booleanValue());
        break;
      case INT64_VALUE:
        val = typeSystem.mkInt(constant.int64Value());
        break;
      case UINT64_VALUE:
        val = typeSystem.mkUint(constant.uint64Value().longValue());
        break;
      case DOUBLE_VALUE:
        val = typeSystem.mkDouble(constant.doubleValue());
        break;
      case STRING_VALUE:
        val = typeSystem.mkString(constant.stringValue());
        break;
      case BYTES_VALUE:
        val = typeSystem.mkBytes(constant.bytesValue().toStringUtf8());
        break;
      case NULL_VALUE:
        val = typeSystem.mkNull();
        break;
      default:
        throw new UnsupportedOperationException("Unsupported constant: " + constant.getKind());
    }
    return TranslatedValue.create(val, celExpr, typeSystem, ctx.mkFalse());
  }

  private TranslatedValue translateIdent(CelExpr celExpr, CelAbstractSyntaxTree ast) {
    CelExpr.CelIdent ident = celExpr.ident();
    long exprId = celExpr.id();
    CelConstant refValue = ast.getReference(exprId).flatMap(CelReference::value).orElse(null);
    if (refValue != null) {
      return translateConstant(CelExpr.ofConstant(exprId, refValue));
    }
    String name = ident.name();
    CelType type = ast.getTypeOrThrow(exprId);
    TranslatedValue tv =
        context.computeSymbolIfAbsent(
            name,
            n -> {
              // Nothing binds `n`, so if it's typed type(T), it names T (e.g. `int`).
              if (type instanceof TypeType) {
                TypeType typeType = (TypeType) type;
                if (typeType.type().kind() != CelKind.DYN || n.equals("type")) {
                  return TranslatedValue.create(
                      typeSystem.mkType(typeType.containingTypeName()),
                      typeSystem,
                      /* isApproximate= */ ctx.mkFalse());
                }
              }
              Expr<?> v = ctx.mkConst(n, typeSystem.celValueSort());
              context.addInputVariable(v, type);

              // Variables at rest can never be pre-cooked Errors
              // Basically prevents error being a counterexample of var == var
              context.addConstraint(ctx.mkNot(typeSystem.isError(v)));

              // Keep the disjunction so nested time bounds on top-level vars don't slow the solver.
              BoolExpr constraint =
                  ctx.mkOr(
                      typeSystem.isErrorOrUnknown(v),
                      typeConstraintGenerator.createTypeConstraintForType(
                          v, type, /* boundTimes= */ true));
              if (unknownIdentifiers.contains(n)) {
                context.addConstraint(ctx.mkOr(typeSystem.isUnknown(v), constraint));
              } else {
                context.addConstraint(ctx.mkNot(typeSystem.isUnknown(v)));
                context.addConstraint(constraint);
              }

              context.constrainHoldsEmpty(ctx.mkTrue(), v, type);
              BoolExpr emptyApprox =
                  context.recordEmptyApproximation(
                      CelZ3TypeConstraintGenerator.isEmptyProtoType(type)
                          ? ctx.mkTrue()
                          : ctx.mkNot(typeSystem.isErrorOrUnknown(v)),
                      type,
                      v);
              return TranslatedValue.create(
                  v,
                  CelExpr.newBuilder().setIdent(ident).setId(exprId).build(),
                  typeSystem,
                  emptyApprox);
            });

    return tv.withZ3Expr(tv.z3Expr(), celExpr);
  }

  private TranslatedValue translateList(CelExpr celExpr, CelAbstractSyntaxTree ast) {
    CelList createList = celExpr.list();
    List<TranslatedValue> elementsTv = new ArrayList<>();
    SeqExpr seq = ctx.mkEmptySeq(ctx.mkSeqSort(typeSystem.celValueSort()));
    List<Expr<?>> values = new ArrayList<>();
    ImmutableList<Integer> optionalIndices = createList.optionalIndices();
    ImmutableList<CelExpr> elements = createList.elements();
    for (int i = 0; i < elements.size(); i++) {
      CelExpr element = elements.get(i);
      TranslatedValue elem = translateExpr(element, ast);

      if (optionalIndices.contains(i)) {
        Expr<?> checkedValue =
            typeSystem.withRuntimeError(
                elem.z3Expr(), ctx.mkNot(typeSystem.isOptional(elem.z3Expr())));
        elem = elem.withZ3Expr(checkedValue, element);

        Expr<?> optRef = typeSystem.getOptionalRef(elem.z3Expr());
        Expr<?> value = typeSystem.getOptionalValue(optRef);
        seq =
            (SeqExpr)
                ctx.mkITE(
                    typeSystem.optHasValue(optRef),
                    typeSystem.mkConcatSafe(seq, ctx.mkUnit(value)),
                    seq);
        values.add(value);
      } else {
        seq = typeSystem.mkConcatSafe(seq, ctx.mkUnit(elem.z3Expr()));
        if (CelZ3Equality.mayBeContainer(context.guaranteedType(elem, ast))) {
          values.add(elem.z3Expr());
        }
      }
      elementsTv.add(elem);
    }

    // Reuse the same Z3 ListRef whenever two list constructions yield the exact same sequence term
    // (e.g., identical constant lists or identical unrolled map/filter step lists across ASTs).
    Expr<?> listRef =
        listLiteralCache.computeIfAbsent(
            seq,
            s -> {
              Expr<?> ref = typeSystem.mkListRefConst(LIST_REF_PREFIX);
              context.addConstraint(ctx.mkEq(typeSystem.getSeq(ref), s));
              context.propagateTruncatedTypeConstraint(typeSystem.wrapList(ref), values);
              return ref;
            });

    Expr<?> result = typeSystem.wrapList(listRef);
    return TranslatedValue.propagateStrict(ctx, typeSystem, result, celExpr, elementsTv);
  }

  private TranslatedValue translateMap(CelExpr celExpr, CelAbstractSyntaxTree ast) {
    CelExpr.CelMap createMap = celExpr.map();

    ArrayExpr mapValues = ctx.mkConstArray(typeSystem.celValueSort(), typeSystem.mkUnknown());
    ArrayExpr mapPresence = ctx.mkConstArray(typeSystem.celValueSort(), ctx.mkFalse());
    Expr<?> keysSeq = ctx.mkEmptySeq(ctx.mkSeqSort(typeSystem.celValueSort()));

    List<TranslatedValue> elementsTv = new ArrayList<>();
    List<Expr<?>> values = new ArrayList<>();
    // Keys must be strings, ints, uints or bools, and can't equal an earlier key in the map.
    List<BoolExpr> invalidKeys = new ArrayList<>();
    Map<Expr<?>, BoolExpr> keysSoFar = new LinkedHashMap<>();

    for (CelExpr.CelMap.Entry entryAst : createMap.entries()) {
      TranslatedValue keyTv = translateExpr(entryAst.key(), ast);
      Expr<?> key = keyTv.z3Expr();
      elementsTv.add(keyTv);
      invalidKeys.add(
          ctx.mkNot(
              ctx.mkOr(
                  typeSystem.isString(key),
                  typeSystem.isInt(key),
                  typeSystem.isUint(key),
                  typeSystem.isBool(key))));
      for (CelZ3TypeSystem.EqualKey equalKey : typeSystem.equalKeys(key)) {
        keysSoFar.forEach(
            (earlierKey, isPresent) -> {
              BoolExpr repeats =
                  ctx.mkAnd(
                      isPresent, equalKey.condition(), ctx.mkEq(earlierKey, equalKey.key()));
              // Performance only: skips what distinct constant keys rule out.
              if (!repeats.simplify().isFalse()) {
                invalidKeys.add(repeats);
              }
            });
      }
      TranslatedValue valueTv = translateExpr(entryAst.value(), ast);
      Expr<?> value = valueTv.z3Expr();

      Expr<?> finalValue = value;
      BoolExpr finalPresence = ctx.mkTrue();
      if (entryAst.optionalEntry()) {
        Expr<?> checkedValue =
            typeSystem.withRuntimeError(value, ctx.mkNot(typeSystem.isOptional(value)));
        valueTv = valueTv.withZ3Expr(checkedValue, entryAst.value());
        Expr<?> optRef = typeSystem.getOptionalRef(checkedValue);
        finalPresence = typeSystem.optHasValue(optRef);
        finalValue = typeSystem.getOptionalValue(optRef);
      }
      elementsTv.add(valueTv);
      values.add(finalValue);
      keysSoFar.merge(key, finalPresence, ctx::mkOr);

      BoolExpr keyAlreadyPresent = (BoolExpr) ctx.mkSelect(mapPresence, key);
      BoolExpr shouldInsertKey = ctx.mkAnd(ctx.mkNot(keyAlreadyPresent), finalPresence);
      keysSeq =
          ctx.mkITE(shouldInsertKey, typeSystem.mkConcatSafe(keysSeq, ctx.mkUnit(key)), keysSeq);

      mapValues =
          (ArrayExpr) ctx.mkITE(finalPresence, ctx.mkStore(mapValues, key, finalValue), mapValues);
      mapPresence =
          (ArrayExpr)
              ctx.mkITE(finalPresence, ctx.mkStore(mapPresence, key, ctx.mkTrue()), mapPresence);
    }

    Expr<?> mapRef =
        mapLiteralCache.computeIfAbsent(
            MapLiteralKey.create(mapValues, mapPresence, keysSeq),
            k -> {
              Expr<?> ref = typeSystem.mkMapRefConst(MAP_REF_PREFIX);
              context.addConstraint(ctx.mkEq(typeSystem.getMapValues(ref), k.values()));
              context.addConstraint(ctx.mkEq(typeSystem.getMapPresence(ref), k.presence()));
              context.addConstraint(ctx.mkEq(typeSystem.getMapKeys(ref), k.keys()));
              context.propagateTruncatedTypeConstraint(typeSystem.wrapMap(ref), values);
              return ref;
            });

    Expr<?> result =
        typeSystem.withRuntimeError(
            typeSystem.wrapMap(mapRef), CelZ3Exprs.mkOrFlattened(ctx, invalidKeys));
    return TranslatedValue.propagateStrict(ctx, typeSystem, result, celExpr, elementsTv);
  }

  private void collectEnumTypeNames(CelType type) {
    if (type instanceof EnumType) {
      enumTypeNames.add(type.name());
    }
    type.parameters().forEach(this::collectEnumTypeNames);
  }

  private TranslatedValue translateBlock(
      List<CelExpr> boundExprs, int currentIndex, CelExpr resultExpr, CelAbstractSyntaxTree ast) {
    if (currentIndex >= boundExprs.size()) {
      return translateExpr(resultExpr, ast);
    }

    CelExpr subExprAst = boundExprs.get(currentIndex);
    TranslatedValue subExprVal = translateExpr(subExprAst, ast);
    String varName = CelBlock.INDEX_PREFIX + currentIndex;

    return context.withScope(
        varName, subExprVal, () -> translateBlock(boundExprs, currentIndex + 1, resultExpr, ast));
  }

  private TranslatedValue translateCall(CelExpr expr, CelAbstractSyntaxTree ast) {
    CelExpr.CelCall call = expr.call();
    long exprId = expr.id();
    String functionName = call.function();
    ImmutableList<CelExpr> argsAst = call.args();
    if (functionName.equals(Operator.OPTIONAL_SELECT.getFunction())) {
      checkArgument(
          !call.target().isPresent()
              && argsAst.size() == 2
              && argsAst.get(1).constantOrDefault().getKind() == CelConstant.Kind.STRING_VALUE,
          "Malformed AST: operator %s expects an operand and a field name",
          Operator.OPTIONAL_SELECT);
      return selectTranslator.translateSelect(expr, ast);
    }

    List<TranslatedValue> args = new ArrayList<>();

    if (call.target().isPresent()) {
      CelExpr targetAst = call.target().get();
      args.add(translateExpr(targetAst, ast));
    }

    for (CelExpr argAst : argsAst) {
      args.add(translateExpr(argAst, ast));
    }

    return operatorTranslator
        .translateFunctionCall(functionName, args, exprId, ast)
        .map(tv -> {
          if (mayEmbedArgs(functionName, ast.getTypeOrThrow(exprId))) {
            context.propagateTruncatedTypeConstraint(
                tv.z3Expr(), Iterables.transform(args, TranslatedValue::z3Expr));
          }
          return tv.withZ3Expr(tv.z3Expr(), expr);
        })
        .orElseGet(() -> {
          // Uninterpreted function
          Sort[] argSorts = new Sort[args.size()];
          Arrays.fill(argSorts, 0, args.size(), typeSystem.celValueSort());
          FuncDecl<?> funcDecl =
              typeSystem.internFuncDecl(
                  uninterpretedFunctionSymbol(exprId, ast), argSorts, typeSystem.celValueSort());

          Expr<?>[] exprArgs = args.stream().map(TranslatedValue::z3Expr).toArray(Expr[]::new);
          Expr<?> callRes = ctx.mkApp(funcDecl, exprArgs);
          typeSystem.requireMapExtensionality(ctx.mkTrue());
          context.addConstraint(ctx.mkNot(typeSystem.isUnknown(callRes)));

          // The solver picks the result freely, so a model depending on it is never exact.
          TranslatedValue result =
              TranslatedValue.propagateStrict(
                  ctx,
                  typeSystem,
                  functionName,
                  callRes,
                  Optional.of(expr),
                  /* baseTaint= */ context.recordCallApproximation(functionName, ctx.mkTrue()),
                  args);
          BoolExpr notError =
              ast.getReferenceOrThrow(exprId).overloadIds().stream()
                      .noneMatch(FALLIBLE_TIME_OVERLOADS::contains)
                  ? ctx.mkNot(typeSystem.isError(callRes))
                  : ctx.mkTrue();
          context.addConstraint(
              CelZ3Exprs.mkOrFlattened(
                  ctx,
                  result.mayHaveUnverifiedEntry(),
                  CelZ3Exprs.mkAndFlattened(
                      ctx,
                      notError,
                      typeConstraintGenerator.createTypeConstraint(callRes, exprId, ast))));
          return result;
        });
  }

  /**
   * Returns the Z3 symbol for an uninterpreted call. Each set of candidate overloads gets its own
   * symbol, since distinct overloads may have different implementations even on equal values (e.g.
   * empty lists of different element types). The prefix keeps it apart from variables and internal
   * symbols.
   */
  private static String uninterpretedFunctionSymbol(long exprId, CelAbstractSyntaxTree ast) {
    ImmutableList<String> overloadIds = ast.getReferenceOrThrow(exprId).overloadIds();
    return FUNCTION_PREFIX + String.join("|", ImmutableSortedSet.copyOf(overloadIds));
  }

  /**
   * Whether a call may construct a container that embeds its args (e.g. list concatenation, map
   * insertion or optional.of). Indexing and conditionals return existing values instead, so
   * propagating to them would needlessly taint e.g. an element whenever its container has a
   * truncated type constraint.
   */
  private static boolean mayEmbedArgs(String functionName, CelType resultType) {
    return (!CelZ3OperatorTranslator.isStaticallyKnown(resultType)
            || (!resultType.parameters().isEmpty() && resultType.kind() != CelKind.TYPE))
        && !functionName.equals(Operator.INDEX.getFunction())
        && !functionName.equals(Operator.CONDITIONAL.getFunction());
  }

  @AutoValue
  abstract static class MapLiteralKey {
    abstract Expr<?> values();

    abstract Expr<?> presence();

    abstract Expr<?> keys();

    static MapLiteralKey create(Expr<?> values, Expr<?> presence, Expr<?> keys) {
      return new AutoValue_CelAstToZ3Translator_MapLiteralKey(values, presence, keys);
    }
  }

  CelAstToZ3Translator(
      Context ctx,
      int comprehensionUnrollLimit,
      ImmutableSet<String> unknownIdentifiers,
      CelZ3FunctionRegistry functionRegistry,
      CelTypeProvider typeProvider,
      CelDescriptorPool descriptorPool,
      boolean parameterizeUnknowns) {
    this.ctx = ctx;
    ImmutableSet<String> typeNames =
        Stream.concat(
                DefaultTypeProvider.getInstance().types().stream(),
                typeProvider.types().stream()
                    .filter(t -> t instanceof StructType && !CelTypes.isWellKnownType(t.name())))
            .map(CelType::name)
            .collect(toImmutableSet());
    this.typeSystem = new CelZ3TypeSystem(ctx, parameterizeUnknowns, typeNames);
    this.context =
        new CelZ3TranslationContext(ctx, typeSystem, comprehensionUnrollLimit, typeProvider);
    this.typeConstraintGenerator = context.typeConstraintGenerator();
    DefaultValues defaultValues = new DefaultValues(context);
    FieldValidator fieldValidator = new FieldValidator(context, defaultValues);
    ProtoStructModel protoStructModel =
        new ProtoStructModel(context, descriptorPool, defaultValues);
    this.structTranslator =
        new CelZ3StructTranslator(
            context,
            this::translateExpr,
            fieldValidator,
            defaultValues,
            protoStructModel,
            new DefaultStructModel(context, defaultValues));
    this.equality = new CelZ3Equality(context, protoStructModel);
    this.operatorTranslator = new CelZ3OperatorTranslator(context, functionRegistry, equality);
    this.comprehensionTranslator = new CelZ3ComprehensionTranslator(context, this::translateExpr);
    this.selectTranslator =
        new SelectTranslator(context, this::translateExpr, defaultValues, protoStructModel);
    this.unknownIdentifiers = unknownIdentifiers;
    this.listLiteralCache = new HashMap<>();
    this.enumTypeNames = new LinkedHashSet<>();
    this.mapLiteralCache = new HashMap<>();
  }
}
