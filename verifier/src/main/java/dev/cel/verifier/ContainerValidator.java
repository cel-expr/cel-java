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

import com.google.common.collect.ImmutableList;
import com.microsoft.z3.ArrayExpr;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import com.microsoft.z3.IntExpr;
import com.microsoft.z3.SeqExpr;
import dev.cel.common.ast.CelConstant;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.ast.CelExpr.ExprKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypes;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.SimpleType;
import dev.cel.verifier.StructModel.FieldRules;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Validates repeated and map field entries and prunes null entries when required. */
@SuppressWarnings({"unchecked", "rawtypes"}) // Z3 Java API uses raw types.
final class ContainerValidator {
  private static final MapType DYN_MAP = MapType.create(SimpleType.DYN, SimpleType.DYN);

  @FunctionalInterface
  interface ElementValidator {
    FieldValidation validate(
        CelType fieldType,
        FieldRules rules,
        Expr<?> val,
        Optional<CelExpr> valExpr,
        BoolExpr guard);
  }

  private final CelZ3TranslationContext context;
  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final ElementValidator elementValidator;

  FieldValidation validateList(
      ListType listType,
      FieldRules rules,
      Expr<?> val,
      Optional<CelExpr> valExpr,
      CelType guaranteed,
      BoolExpr guard) {
    BoolExpr isList = typeSystem.isList(val);
    CelType elemType = listType.elemType();
    FieldRules elemRules = rules.listElement();
    if (FieldValidator.isDirectlyAssignable(guaranteed, listType) && !elemRules.hasScalarRule()) {
      return FieldValidation.exact(ctx, val, isList);
    }

    Optional<CelExpr> listExpr = valExpr.filter(e -> e.getKind() == ExprKind.Kind.LIST);
    ImmutableList<CelExpr> entryExprs =
        listExpr.map(ContainerValidator::extractListElements).orElseGet(ImmutableList::of);
    boolean pruneNulls = rules.prunesNullElements() && !elemType.kind().isDyn();
    int limit =
        listExpr.map(e -> e.list().elements().size()).orElse(context.comprehensionUnrollLimit());

    BoolExpr activeContainer = CelZ3Exprs.mkAndFlattened(ctx, guard, isList);
    // Retain the original list sequence and length to validate entries and rebuild after pruning.
    SeqExpr<?> origSeq = typeSystem.getSeq(typeSystem.getListRef(val));
    IntExpr origLen = ctx.mkLength(origSeq);
    ValidationAccumulator acc = new ValidationAccumulator(isList, activeContainer);
    NullPruner pruner = new NullPruner();

    for (int i = 0; i < limit; i++) {
      BoolExpr inBounds = entryExprs.isEmpty() ? ctx.mkLt(ctx.mkInt(i), origLen) : ctx.mkTrue();
      Expr<?> elem = ctx.mkNth(origSeq, ctx.mkInt(i));
      BoolExpr nonNull = pruneNulls ? nonNullCheck(entryExprs, i, elem) : ctx.mkTrue();
      BoolExpr entryInBounds = CelZ3Exprs.mkAndFlattened(ctx, inBounds, nonNull);
      BoolExpr entryActive = CelZ3Exprs.mkAndFlattened(ctx, activeContainer, entryInBounds);
      FieldValidation entryResult =
          elementValidator.validate(
              elemType, elemRules, elem, entryExprAt(entryExprs, i), entryActive);
      acc.record(entryInBounds, entryResult, elemRules, elem);
      if (pruneNulls) {
        pruner.appendList(entryInBounds, entryResult.value());
      }
    }
    BoolExpr pastLimit = pastLimit(listExpr, origLen);
    Expr<?> resultVal =
        pruneNulls ? pruner.finish(/* isMap= */ false, activeContainer, pastLimit) : val;
    boolean mayHaveUnverifiedEntries = elemRules.unverifiedContainerEntry(val).isPresent();
    return acc.finish(resultVal, pastLimit, mayHaveUnverifiedEntries);
  }

  FieldValidation validateMap(
      MapType mapType,
      FieldRules rules,
      Expr<?> val,
      Optional<CelExpr> valExpr,
      CelType guaranteed,
      BoolExpr guard) {
    BoolExpr isMap = typeSystem.isMap(val);
    CelType keyType = mapType.keyType();
    CelType elemType = mapType.valueType();
    MapType guaranteedMap = guaranteed instanceof MapType ? (MapType) guaranteed : DYN_MAP;
    FieldRules keyRules = rules.mapKey();
    FieldRules valueRules = rules.mapValue();
    boolean needsKeyCheck =
        !FieldValidator.isDirectlyAssignable(guaranteedMap.keyType(), keyType)
            || keyRules.hasScalarRule();
    boolean needsElemCheck =
        !FieldValidator.isDirectlyAssignable(guaranteedMap.valueType(), elemType)
            || valueRules.hasScalarRule();
    if (!needsKeyCheck && !needsElemCheck) {
      return FieldValidation.exact(ctx, val, isMap);
    }

    Optional<CelExpr> mapExpr = valExpr.filter(e -> e.getKind() == ExprKind.Kind.MAP);
    ImmutableList<CelExpr> entryExprs =
        mapExpr.map(ContainerValidator::extractMapValues).orElseGet(ImmutableList::of);
    boolean pruneNulls = needsElemCheck && rules.prunesNullElements() && !elemType.kind().isDyn();
    int limit =
        mapExpr.map(e -> e.map().entries().size()).orElse(context.comprehensionUnrollLimit());

    BoolExpr activeContainer = CelZ3Exprs.mkAndFlattened(ctx, guard, isMap);
    if (!mapExpr.isPresent()) {
      context.addConstraint(
          ctx.mkImplies(
              activeContainer,
              context.typeConstraintGenerator().createTypeConstraintForType(val, DYN_MAP)));
    }

    // Retain the original map structure to validate entries and rebuild the map after pruning.
    Expr<?> origRef = typeSystem.getMapRef(val);
    SeqExpr<?> origSeq = typeSystem.getMapKeys(origRef);
    IntExpr origLen = ctx.mkLength(origSeq);
    ArrayExpr origPresence = (ArrayExpr) typeSystem.getMapPresence(origRef);
    ArrayExpr origValues = (ArrayExpr) typeSystem.getMapValues(origRef);
    ValidationAccumulator acc = new ValidationAccumulator(isMap, activeContainer);
    NullPruner pruner = new NullPruner();

    for (int i = 0; i < limit; i++) {
      BoolExpr inBounds = entryExprs.isEmpty() ? ctx.mkLt(ctx.mkInt(i), origLen) : ctx.mkTrue();
      BoolExpr activeEntry = CelZ3Exprs.mkAndFlattened(ctx, activeContainer, inBounds);
      Expr<?> key = ctx.mkNth(origSeq, ctx.mkInt(i));
      context.addConstraint(ctx.mkImplies(activeEntry, (BoolExpr) ctx.mkSelect(origPresence, key)));
      Expr<?> entryVal = ctx.mkSelect(origValues, key);
      BoolExpr nonNull = pruneNulls ? nonNullCheck(entryExprs, i, entryVal) : ctx.mkTrue();
      BoolExpr entryInBounds = CelZ3Exprs.mkAndFlattened(ctx, inBounds, nonNull);
      BoolExpr entryActive = CelZ3Exprs.mkAndFlattened(ctx, activeContainer, entryInBounds);
      if (needsKeyCheck) {
        FieldValidation keyResult =
            elementValidator.validate(keyType, keyRules, key, Optional.empty(), entryActive);
        acc.record(entryInBounds, keyResult, keyRules, key);
      }
      final Expr<?> storedVal;
      if (needsElemCheck) {
        FieldValidation entryResult =
            elementValidator.validate(
                elemType, valueRules, entryVal, entryExprAt(entryExprs, i), entryActive);
        acc.record(entryInBounds, entryResult, valueRules, entryVal);
        storedVal = entryResult.value();
      } else {
        storedVal = entryVal;
      }
      if (pruneNulls) {
        pruner.appendMap(entryInBounds, key, storedVal);
      }
    }
    BoolExpr pastLimit = pastLimit(mapExpr, origLen);
    Expr<?> resultVal =
        pruneNulls ? pruner.finish(/* isMap= */ true, activeContainer, pastLimit) : val;
    boolean mayHaveUnverifiedEntries =
        (needsKeyCheck && keyRules.unverifiedContainerEntry(val).isPresent())
            || (needsElemCheck && valueRules.unverifiedContainerEntry(val).isPresent());
    return acc.finish(resultVal, pastLimit, mayHaveUnverifiedEntries);
  }

  private BoolExpr pastLimit(Optional<CelExpr> containerExpr, IntExpr origLen) {
    return containerExpr.isPresent()
        ? ctx.mkFalse()
        : ctx.mkGt(origLen, ctx.mkInt(context.comprehensionUnrollLimit()));
  }

  private BoolExpr nonNullCheck(ImmutableList<CelExpr> entryExprs, int index, Expr<?> val) {
    return !entryExprs.isEmpty() && !entryMayBeNull(entryExprs.get(index))
        ? ctx.mkTrue()
        : ctx.mkNot(typeSystem.isNull(val));
  }

  // Assumes list/map translation preserves element/entry index correspondence (no optional
  // entries or duplicate map keys).
  private static Optional<CelExpr> entryExprAt(ImmutableList<CelExpr> entryExprs, int index) {
    return entryExprs.isEmpty() ? Optional.empty() : Optional.of(entryExprs.get(index));
  }

  private static boolean entryMayBeNull(CelExpr expr) {
    switch (expr.getKind()) {
      case CONSTANT:
        return expr.constant().getKind() == CelConstant.Kind.NULL_VALUE;
      case LIST:
      case MAP:
        return false;
      case STRUCT:
        return expr.struct().messageName().equals(CelTypes.VALUE_MESSAGE);
      default:
        return true;
    }
  }

  private static ImmutableList<CelExpr> extractListElements(CelExpr listExpr) {
    CelExpr.CelList list = listExpr.list();
    return list.optionalIndices().isEmpty() ? list.elements() : ImmutableList.of();
  }

  private static ImmutableList<CelExpr> extractMapValues(CelExpr mapExpr) {
    ImmutableList<CelExpr.CelMap.Entry> entries = mapExpr.map().entries();
    return entries.stream().noneMatch(CelExpr.CelMap.Entry::optionalEntry)
        ? entries.stream().map(CelExpr.CelMap.Entry::value).collect(toImmutableList())
        : ImmutableList.of();
  }

  /**
   * Accumulates per-entry validity, approximation, and unverified-conversion terms across a
   * container's unrolled entries before combining them into a single {@link FieldValidation}.
   */
  private final class ValidationAccumulator {
    private final BoolExpr activeContainer;
    private final List<BoolExpr> entryValidChecks;
    private final List<BoolExpr> entryDefinitelyInvalid;
    private final List<BoolExpr> entryApproxTerms;
    private final List<BoolExpr> entryUnverifiedTerms;

    /**
     * Records validation results for a single in-bounds container entry, treating unverified
     * conversion failures as approximated entries when {@code entryRules} permits.
     */
    void record(
        BoolExpr inBounds, FieldValidation result, FieldRules entryRules, Expr<?> entryVal) {
      BoolExpr valid = result.isValid();
      BoolExpr approx = result.isApproximate();
      Optional<BoolExpr> unverifiedCond = entryRules.unverifiedContainerEntry(entryVal);
      if (unverifiedCond.isPresent()) {
        BoolExpr unverified =
            CelZ3Exprs.mkAndFlattened(
                ctx,
                ctx.mkNot(valid),
                CelZ3Exprs.mkNotFlattened(ctx, approx),
                unverifiedCond.get());
        if (!unverified.simplify().isFalse()) {
          BoolExpr recorded =
              context.recordApproximation(
                  "unverified protobuf container entry conversions", unverified);
          approx = CelZ3Exprs.mkOrFlattened(ctx, approx, recorded);
          entryUnverifiedTerms.add(
              CelZ3Exprs.mkAndFlattened(ctx, activeContainer, inBounds, recorded));
          valid =
              ctx.mkOr(
                  valid,
                  ctx.mkAnd(unverified, ctx.mkFreshConst("!valid_entry", ctx.getBoolSort())));
        }
      }
      entryValidChecks.add(ctx.mkImplies(inBounds, valid));
      entryDefinitelyInvalid.add(
          CelZ3Exprs.mkAndFlattened(
              ctx, inBounds, ctx.mkNot(valid), CelZ3Exprs.mkNotFlattened(ctx, approx)));
      entryApproxTerms.add(CelZ3Exprs.mkAndFlattened(ctx, inBounds, approx));
    }

    /**
     * Combines all recorded entry terms with tail truncation ({@code pastLimit}) into the final
     * {@link FieldValidation} for {@code resultVal}.
     */
    FieldValidation finish(
        Expr<?> resultVal, BoolExpr pastLimit, boolean mayHaveUnverifiedEntries) {
      if (!pastLimit.isFalse()) {
        entryValidChecks.add(
            ctx.mkImplies(pastLimit, ctx.mkFreshConst("!valid_tail", ctx.getBoolSort())));
      }
      BoolExpr pastLimitTerm =
          context.recordUnrollLimitApproximation(
              CelZ3Exprs.mkAndFlattened(ctx, activeContainer, pastLimit));
      entryApproxTerms.add(pastLimitTerm);
      if (mayHaveUnverifiedEntries) {
        entryUnverifiedTerms.add(pastLimitTerm);
      }
      BoolExpr isApproximate =
          CelZ3Exprs.mkAndFlattened(
              ctx,
              CelZ3Exprs.mkNotFlattened(ctx, CelZ3Exprs.mkOrFlattened(ctx, entryDefinitelyInvalid)),
              CelZ3Exprs.mkOrFlattened(ctx, entryApproxTerms));
      return new FieldValidation(
          resultVal,
          CelZ3Exprs.mkAndFlattened(ctx, entryValidChecks),
          isApproximate,
          CelZ3Exprs.mkOrFlattened(ctx, entryUnverifiedTerms));
    }

    private ValidationAccumulator(BoolExpr isContainer, BoolExpr activeContainer) {
      this.activeContainer = activeContainer;
      this.entryValidChecks = new ArrayList<>();
      this.entryValidChecks.add(isContainer);
      this.entryDefinitelyInvalid = new ArrayList<>();
      this.entryApproxTerms = new ArrayList<>();
      this.entryUnverifiedTerms = new ArrayList<>();
    }
  }

  private final class NullPruner {
    private Expr<?> rebuiltSeq;
    private ArrayExpr rebuiltPresence;
    private ArrayExpr rebuiltValues;
    private final List<Expr<?>> keptValues;

    void appendList(BoolExpr entryInBounds, Expr<?> elem) {
      BoolExpr simplified = (BoolExpr) entryInBounds.simplify();
      if (!simplified.isFalse()) {
        keptValues.add(elem);
        rebuiltSeq =
            keep(simplified, typeSystem.mkConcatSafe(rebuiltSeq, ctx.mkUnit(elem)), rebuiltSeq);
      }
    }

    void appendMap(BoolExpr entryInBounds, Expr<?> key, Expr<?> val) {
      BoolExpr simplified = (BoolExpr) entryInBounds.simplify();
      if (!simplified.isFalse()) {
        keptValues.add(val);
        rebuiltSeq =
            keep(simplified, typeSystem.mkConcatSafe(rebuiltSeq, ctx.mkUnit(key)), rebuiltSeq);
        rebuiltPresence =
            keep(simplified, ctx.mkStore(rebuiltPresence, key, ctx.mkTrue()), rebuiltPresence);
        rebuiltValues = keep(simplified, ctx.mkStore(rebuiltValues, key, val), rebuiltValues);
      }
    }

    private <T extends Expr> T keep(BoolExpr cond, T whenKept, T current) {
      return cond.isTrue() ? whenKept : (T) ctx.mkITE(cond, whenKept, current);
    }

    Expr<?> finish(boolean isMap, BoolExpr activeContainer, BoolExpr pastLimit) {
      Expr<?> rebuiltRef =
          isMap
              ? typeSystem.mkMapRefConst("!rebuilt_map")
              : typeSystem.mkListRefConst("!rebuilt_list");
      BoolExpr eq =
          isMap
              ? ctx.mkAnd(
                  ctx.mkEq(typeSystem.getMapKeys(rebuiltRef), rebuiltSeq),
                  ctx.mkEq(typeSystem.getMapPresence(rebuiltRef), rebuiltPresence),
                  ctx.mkEq(typeSystem.getMapValues(rebuiltRef), rebuiltValues))
              : ctx.mkEq(typeSystem.getSeq(rebuiltRef), rebuiltSeq);
      context.addConstraint(
          ctx.mkImplies(activeContainer, CelZ3Exprs.mkOrFlattened(ctx, pastLimit, eq)));
      Expr<?> rebuilt = isMap ? typeSystem.wrapMap(rebuiltRef) : typeSystem.wrapList(rebuiltRef);
      context.propagateTruncatedTypeConstraint(rebuilt, keptValues);
      return rebuilt;
    }

    private NullPruner() {
      this.rebuiltSeq = ctx.mkEmptySeq(ctx.mkSeqSort(typeSystem.celValueSort()));
      this.rebuiltPresence = ctx.mkConstArray(typeSystem.celValueSort(), ctx.mkFalse());
      this.rebuiltValues = ctx.mkConstArray(typeSystem.celValueSort(), typeSystem.mkUnknown());
      this.keptValues = new ArrayList<>();
    }
  }

  ContainerValidator(CelZ3TranslationContext context, ElementValidator elementValidator) {
    this.context = context;
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.elementValidator = elementValidator;
  }
}
