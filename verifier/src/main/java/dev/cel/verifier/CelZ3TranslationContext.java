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

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.collect.ImmutableList.toImmutableList;

import com.google.auto.value.AutoValue;
import com.google.common.collect.ImmutableList;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import com.microsoft.z3.Model;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.ast.CelExpr.ExprKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypeProvider;
import dev.cel.common.types.SimpleType;
import dev.cel.common.types.StructType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/** State shared by the translators of a single verification query. */
final class CelZ3TranslationContext {
  static final String EMPTY_CONVERSION_REASON = "whether google.protobuf.Empty converts to {}";

  @AutoValue
  abstract static class MapLiteralEntry {
    abstract Expr<?> key();

    abstract Expr<?> value();

    abstract BoolExpr present();

    static MapLiteralEntry create(Expr<?> key, Expr<?> value, BoolExpr present) {
      return new AutoValue_CelZ3TranslationContext_MapLiteralEntry(key, value, present);
    }
  }

  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final CelZ3TypeConstraintGenerator typeConstraintGenerator;
  private final int comprehensionUnrollLimit;
  private final CelTypeProvider typeProvider;
  private final Set<BoolExpr> constraints;
  private final Map<Expr<?>, CelType> inputVariableTypes;
  private final List<BoolExpr> unmodeledResults;
  private final Map<String, List<BoolExpr>> approximationTerms;
  private final Map<String, TranslatedValue> symbolTable;
  private final Map<String, TranslatedValue> localScope;
  private final BoolExpr anyTruncatedTypeConstraint;
  private boolean hasObservedTruncatedTypeConstraint;
  private final BoolExpr anyUncanonicalizedMap;
  private boolean hasObservedUncanonicalizedMap;
  private boolean hasTruncatedFieldRule;
  private final List<BoolExpr> pendingFieldRulePropagations;
  private final IdentityHashMap<CelExpr, ImmutableList<MapLiteralEntry>> mapLiteralEntries;
  private final Set<Expr<?>> witnessControlled;
  private final Map<EmptyContainerKey, BoolExpr> pendingEmptyContainers;

  @AutoValue
  abstract static class EmptyContainerKey {
    abstract Expr<?> val();

    abstract CelType type();

    static EmptyContainerKey create(Expr<?> val, CelType type) {
      return new AutoValue_CelZ3TranslationContext_EmptyContainerKey(val, type);
    }
  }

  Context ctx() {
    return ctx;
  }

  CelZ3TypeSystem typeSystem() {
    return typeSystem;
  }

  CelZ3TypeConstraintGenerator typeConstraintGenerator() {
    return typeConstraintGenerator;
  }

  int comprehensionUnrollLimit() {
    return comprehensionUnrollLimit;
  }

  CelTypeProvider typeProvider() {
    return typeProvider;
  }

  Optional<StructType> findStructType(String messageName) {
    return typeProvider
        .findType(messageName)
        .filter(StructType.class::isInstance)
        .map(StructType.class::cast);
  }

  BoolExpr anyTruncatedTypeConstraint() {
    hasObservedTruncatedTypeConstraint = true;
    return anyTruncatedTypeConstraint;
  }

  boolean hasObservedTruncatedTypeConstraint() {
    return hasObservedTruncatedTypeConstraint;
  }

  BoolExpr anyUncanonicalizedMap() {
    hasObservedUncanonicalizedMap = true;
    return anyUncanonicalizedMap;
  }

  boolean hasObservedUncanonicalizedMap() {
    return hasObservedUncanonicalizedMap;
  }

  BoolExpr recordEmptyApproximation(BoolExpr guard, CelType type, Expr<?> val) {
    if (!CelZ3TypeConstraintGenerator.mayBeEmptyMessage(type)) {
      return ctx.mkFalse();
    }
    BoolExpr condition;
    if (CelZ3TypeConstraintGenerator.isEmptyProtoType(type)) {
      condition = guard;
    } else {
      typeSystem.trackEmptyMessageCandidate(val);
      condition = CelZ3Exprs.mkAndFlattened(ctx, guard, typeSystem.holdsEmptyMessage(val));
    }
    return recordApproximation(EMPTY_CONVERSION_REASON, condition);
  }

  void constrainHoldsEmpty(BoolExpr guard, Expr<?> val, CelType type) {
    if (CelZ3TypeConstraintGenerator.holdsContainer(type)) {
      if (CelZ3TypeConstraintGenerator.mayBeEmptyMessage(type)) {
        pendingEmptyContainers.merge(
            EmptyContainerKey.create(val, type),
            guard,
            (a, b) -> CelZ3Exprs.mkOrFlattened(ctx, a, b));
      }
    } else if (CelZ3TypeConstraintGenerator.isEmptyProtoType(type)) {
      addConstraint(ctx.mkImplies(guard, typeConstraintGenerator.constrainHoldsEmpty(val, type)));
    }
  }

  ImmutableList<BoolExpr> linkEmptyContainersContradictedBy(Model model) {
    ImmutableList.Builder<BoolExpr> definitions = ImmutableList.builder();
    Set<CelType> triggeredTypes = new LinkedHashSet<>();
    for (Map.Entry<EmptyContainerKey, BoolExpr> entry : pendingEmptyContainers.entrySet()) {
      BoolExpr guard = entry.getValue();
      Expr<?> val = entry.getKey().val();
      CelType type = entry.getKey().type();
      if (!holds(model, guard)) {
        continue;
      }
      if (holds(model, typeSystem.holdsEmptyMessage(val))
          != typeConstraintGenerator.hasEmptyLeafInModel(model, val, type)) {
        triggeredTypes.add(type);
      }
    }
    if (triggeredTypes.isEmpty()) {
      return ImmutableList.of();
    }
    // Link all sibling containers of the same type at once so nested comprehensions take one
    // refinement round instead of one solver push/pop per unrolled element.
    Iterator<Map.Entry<EmptyContainerKey, BoolExpr>> it =
        pendingEmptyContainers.entrySet().iterator();
    while (it.hasNext()) {
      Map.Entry<EmptyContainerKey, BoolExpr> entry = it.next();
      if (triggeredTypes.contains(entry.getKey().type())) {
        it.remove();
        definitions.add(
            ctx.mkImplies(
                entry.getValue(),
                typeConstraintGenerator.constrainHoldsEmpty(
                    entry.getKey().val(), entry.getKey().type())));
      }
    }
    return definitions.build();
  }

  /** Returns the constraints asserted so far, in insertion order. */
  Set<BoolExpr> constraints() {
    return Collections.unmodifiableSet(constraints);
  }

  void addConstraint(BoolExpr constraint) {
    constraints.add(constraint);
  }

  /** Constrains {@code value} to be a CEL value whenever {@code guard} holds. */
  void constrainValidValue(BoolExpr guard, Expr<?> value) {
    addConstraint(ctx.mkImplies(guard, typeSystem.isValidValue(value, guard)));
  }

  void recordTruncatedFieldRule(BoolExpr condition, Expr<?> container) {
    hasTruncatedFieldRule = true;
    addConstraint(ctx.mkImplies(condition, typeSystem.hasTruncatedFieldRule(container)));
  }

  ImmutableList<BoolExpr> truncatedFieldRulePropagations() {
    return hasTruncatedFieldRule
        ? ImmutableList.copyOf(pendingFieldRulePropagations)
        : ImmutableList.of();
  }

  /**
   * Marks {@code container} as having a truncated type constraint or field rule if any of {@code
   * elements} does, unless it is an error or unknown: those are shared terms that hold no elements.
   */
  void propagateTruncatedTypeConstraint(Expr<?> container, Iterable<Expr<?>> elements) {
    BoolExpr isErrorOrUnknown = typeSystem.isErrorOrUnknown(container);
    BoolExpr hasTruncated =
        ctx.mkOr(isErrorOrUnknown, typeSystem.hasTruncatedTypeConstraint(container));
    BoolExpr hasTruncatedRule =
        ctx.mkOr(isErrorOrUnknown, typeSystem.hasTruncatedFieldRule(container));
    for (Expr<?> element : elements) {
      addConstraint(ctx.mkImplies(typeSystem.hasTruncatedTypeConstraint(element), hasTruncated));
      pendingFieldRulePropagations.add(
          ctx.mkImplies(typeSystem.hasTruncatedFieldRule(element), hasTruncatedRule));
    }
  }

  /** Returns an optional holding {@code value}. */
  Expr<?> mkOptionalOf(Expr<?> value) {
    Expr<?> optRef = ctx.mkApp(typeSystem.optionalOfRefFunc(), value);
    addConstraint(ctx.mkEq(typeSystem.getOptionalValue(optRef), value));
    addConstraint(typeSystem.optHasValue(optRef));
    return typeSystem.mkOptionalOf(optRef);
  }

  void addInputVariable(Expr<?> variable, CelType declaredType) {
    inputVariableTypes.put(variable, declaredType);
  }

  /** Returns the input variables, in order of first appearance. */
  Set<Expr<?>> inputVariables() {
    return Collections.unmodifiableSet(inputVariableTypes.keySet());
  }

  /** Returns the declared type of an input variable, or dyn for any other value. */
  CelType guaranteedType(Expr<?> value) {
    return inputVariableTypes.getOrDefault(value, SimpleType.DYN);
  }

  /** Returns a constant's type, or an input variable's declared type, or else dyn. */
  CelType guaranteedType(TranslatedValue val, CelAbstractSyntaxTree ast) {
    return val.isLiteral(ExprKind.Kind.CONSTANT)
        ? val.staticType(ast)
        : guaranteedType(val.z3Expr());
  }

  /**
   * Whether {@code val} is a map with more keys than the unroll limit, beyond which its presence is
   * not linked to its keys.
   */
  BoolExpr isTruncatedMap(Expr<?> val) {
    return isTruncatedMap(val, ctx.mkTrue());
  }

  BoolExpr isTruncatedMap(Expr<?> val, BoolExpr guard) {
    return recordUnrollLimitApproximation(
        CelZ3Exprs.mkAndFlattened(
            ctx,
            guard,
            typeSystem.isMap(val),
            ctx.mkGt(
                typeSystem.getMapLen(typeSystem.getMapRef(val)),
                ctx.mkInt(comprehensionUnrollLimit))));
  }

  BoolExpr recordUncanonicalizedMapTaint(
      CelType type0, CelType type1, Supplier<BoolExpr> condition) {
    if (!CelZ3Equality.mayContainMap(type0) || !CelZ3Equality.mayContainMap(type1)) {
      return ctx.mkFalse();
    }
    typeSystem.requireCanonicalMapValues();
    return recordUnrollLimitApproximation(
        CelZ3Exprs.mkAndFlattened(ctx, condition.get(), anyUncanonicalizedMap()));
  }

  void registerMapLiteralEntries(CelExpr mapExpr, ImmutableList<MapLiteralEntry> entries) {
    mapLiteralEntries.put(mapExpr, entries);
  }

  ImmutableList<MapLiteralEntry> mapLiteralEntries(CelExpr mapExpr) {
    return checkNotNull(mapLiteralEntries.get(mapExpr));
  }

  void registerWitnessControlled(Expr<?> val) {
    witnessControlled.add(val);
  }

  boolean isWitnessControlled(Expr<?> val) {
    return witnessControlled.contains(val);
  }

  /**
   * Records {@code description} as a reason results are approximate where {@code condition} holds,
   * and returns the term to use for {@code condition}, so that it can be told apart in a taint.
   */
  BoolExpr recordApproximation(String description, BoolExpr condition) {
    if (condition.isFalse()) {
      return condition;
    }
    // Bind every condition to a fresh constant so terms never alias subexpressions or
    // get flipped under negation when checking individual approximation sources.
    BoolExpr term = (BoolExpr) ctx.mkFreshConst("!approx", ctx.getBoolSort());
    constraints.add(ctx.mkEq(term, condition));
    approximationTerms.computeIfAbsent(description, k -> new ArrayList<>()).add(term);
    return term;
  }

  BoolExpr recordUnrollLimitApproximation(BoolExpr condition) {
    return recordApproximation(
        "lists and maps longer than the unroll limit (" + comprehensionUnrollLimit + ")",
        condition);
  }

  BoolExpr recordCallApproximation(String functionName, BoolExpr condition) {
    return recordApproximation("calls to `" + functionName + "`", condition);
  }

  /**
   * Returns the descriptions of the approximations that are enough on their own to make {@code
   * taint} hold in {@code model}, which leaves out those in short-circuited operands or untaken
   * branches.
   */
  ImmutableList<String> approximationSources(Model model, BoolExpr taint) {
    return approximationTerms.keySet().stream()
        .filter(description -> holds(model, withoutApproximation(taint, termsExcept(description))))
        .collect(toImmutableList());
  }

  private ImmutableList<BoolExpr> termsExcept(String description) {
    return approximationTerms.entrySet().stream()
        .filter(source -> !source.getKey().equals(description))
        .flatMap(source -> source.getValue().stream())
        .collect(toImmutableList());
  }

  BoolExpr withoutApproximation(BoolExpr expr, List<BoolExpr> terms) {
    BoolExpr[] falses = new BoolExpr[terms.size()];
    Arrays.fill(falses, ctx.mkFalse());
    return (BoolExpr) expr.substitute(terms.toArray(new BoolExpr[0]), falses);
  }

  static boolean holds(Model model, BoolExpr condition) {
    return model.evaluate(condition, /* completion= */ true).isTrue();
  }

  /** Records where a result is an unknown standing in for a value the verifier doesn't compute. */
  void addUnmodeledResult(BoolExpr condition) {
    unmodeledResults.add(condition);
  }

  BoolExpr hasUnmodeledResult() {
    return CelZ3Exprs.mkOrFlattened(ctx, unmodeledResults);
  }

  void bindSymbol(String name, TranslatedValue value) {
    symbolTable.put(name, value);
  }

  Optional<TranslatedValue> lookupSymbol(String name) {
    TranslatedValue local = localScope.get(name);
    return Optional.ofNullable(local != null ? local : symbolTable.get(globalName(name)));
  }

  TranslatedValue computeSymbolIfAbsent(
      String rawName, Function<String, TranslatedValue> mappingFunction) {
    if (localScope.containsKey(rawName)) {
      return localScope.get(rawName);
    }
    return symbolTable.computeIfAbsent(globalName(rawName), mappingFunction);
  }

  private static String globalName(String name) {
    return name.startsWith(".") ? name.substring(1) : name;
  }

  /** Binds {@code varName} to {@code value} while running {@code action}, then restores it. */
  <T> T withScope(String varName, TranslatedValue value, Supplier<T> action) {
    TranslatedValue prev = localScope.put(varName, value);
    try {
      return action.get();
    } finally {
      if (prev != null) {
        localScope.put(varName, prev);
      } else {
        localScope.remove(varName);
      }
    }
  }

  CelZ3TranslationContext(
      Context ctx,
      CelZ3TypeSystem typeSystem,
      int comprehensionUnrollLimit,
      CelTypeProvider typeProvider) {
    this.ctx = ctx;
    this.typeSystem = typeSystem;
    this.typeConstraintGenerator =
        new CelZ3TypeConstraintGenerator(ctx, typeSystem, comprehensionUnrollLimit);
    this.comprehensionUnrollLimit = comprehensionUnrollLimit;
    this.typeProvider = typeProvider;
    this.constraints = new LinkedHashSet<>();
    this.inputVariableTypes = new LinkedHashMap<>();
    this.unmodeledResults = new ArrayList<>();
    this.approximationTerms = new LinkedHashMap<>();
    this.symbolTable = new HashMap<>();
    this.localScope = new HashMap<>();
    this.anyTruncatedTypeConstraint = ctx.mkBoolConst("!any_truncated_type_constraint");
    this.anyUncanonicalizedMap = ctx.mkBoolConst("!any_uncanonicalized_map");
    this.pendingFieldRulePropagations = new ArrayList<>();
    this.mapLiteralEntries = new IdentityHashMap<>();
    this.witnessControlled = new HashSet<>();
    this.pendingEmptyContainers = new LinkedHashMap<>();
  }
}
