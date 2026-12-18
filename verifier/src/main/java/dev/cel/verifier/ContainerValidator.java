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
import com.google.common.math.IntMath;
import com.microsoft.z3.ArrayExpr;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import com.microsoft.z3.IntExpr;
import com.microsoft.z3.SeqExpr;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.ast.CelConstant;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.ast.CelExpr.ExprKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.CelTypes;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.NullableType;
import dev.cel.common.types.SimpleType;
import dev.cel.verifier.CelZ3TranslationContext.MapLiteralEntry;
import dev.cel.verifier.FieldValidator.ValidationTarget;
import dev.cel.verifier.JsonValueConverter.AssignabilityMode;
import dev.cel.verifier.JsonValueConverter.JsonContext;
import dev.cel.verifier.StructModel.FieldRules;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Validates repeated and map field entries and prunes null entries when required. */
@SuppressWarnings({"unchecked", "rawtypes"}) // Z3 Java API uses raw types.
final class ContainerValidator {
  static final String REBUILT_LIST_PREFIX = "!rebuilt_list";
  static final String REBUILT_MAP_PREFIX = "!rebuilt_map";

  @FunctionalInterface
  interface ElementValidator {
    FieldValidation validate(
        CelType fieldType,
        FieldRules rules,
        ValidationTarget target,
        BoolExpr guard,
        JsonContext jsonContext,
        CelAbstractSyntaxTree ast);
  }

  private final CelZ3TranslationContext context;
  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final JsonValueConverter jsonValueConverter;
  private final ElementValidator elementValidator;

  FieldValidation validateList(
      ListType listType,
      FieldRules rules,
      ValidationTarget target,
      BoolExpr guard,
      JsonContext jsonContext,
      CelAbstractSyntaxTree ast) {
    Expr<?> val = target.val();
    BoolExpr isList = typeSystem.isList(val);
    BoolExpr activeContainer = CelZ3Exprs.mkAndFlattened(ctx, guard, isList);
    CelType elemType = listType.elemType();
    FieldRules elemRules = rules.listElement();
    boolean hasScalarRule = elemRules.hasScalarRule();
    boolean convertsToJson = rules.convertsToJson();
    CelType guaranteed = target.guaranteedType();
    CelType knownItemType =
        guaranteed instanceof ListType ? ((ListType) guaranteed).elemType() : SimpleType.DYN;
    AssignabilityMode mode = JsonValueConverter.assignabilityMode(convertsToJson);
    if (!hasScalarRule && JsonValueConverter.isDirectlyAssignable(knownItemType, elemType, mode)) {
      return FieldValidator.keptValue(
          context, val, isList, activeContainer, !CelZ3OperatorTranslator.isConcrete(listType));
    }

    Optional<CelExpr> listExpr = target.valExpr().filter(e -> e.getKind() == ExprKind.Kind.LIST);
    ImmutableList<CelExpr> entryExprs =
        listExpr.map(ContainerValidator::extractListElements).orElseGet(ImmutableList::of);
    boolean pruneNulls = shouldPruneNulls(rules, elemType, knownItemType, entryExprs);
    int unrollLimit = context.comprehensionUnrollLimit();
    int limit = listExpr.map(e -> e.list().elements().size()).orElse(unrollLimit);
    if (convertsToJson
        && isDynamicOrContainer(elemType)
        && jsonContext.shouldBail(estimateLeafWork(listExpr, limit, knownItemType, unrollLimit))) {
      return jsonValueConverter.bail(listType, target, isList, activeContainer, pruneNulls);
    }

    // Retain the original list sequence and length to validate entries and rebuild after pruning.
    SeqExpr<?> origSeq = typeSystem.getSeq(typeSystem.getListRef(val));
    IntExpr origLen = ctx.mkLength(origSeq);
    JsonContext childJson = createChildJsonContext(jsonContext, limit);
    ValidationAccumulator acc = new ValidationAccumulator(isList, activeContainer);
    boolean rebuild = pruneNulls || shouldTransformValues(elemRules, elemType, convertsToJson);
    ContainerRebuilder rebuilder = new ContainerRebuilder(pruneNulls);

    for (int i = 0; i < limit; i++) {
      BoolExpr inBounds = entryExprs.isEmpty() ? ctx.mkLt(ctx.mkInt(i), origLen) : ctx.mkTrue();
      Expr<?> elem = ctx.mkNth(origSeq, ctx.mkInt(i));
      BoolExpr nonNull = pruneNulls ? nonNullCheck(entryExprs, i, elem) : ctx.mkTrue();
      BoolExpr entryInBounds = CelZ3Exprs.mkAndFlattened(ctx, inBounds, nonNull);
      BoolExpr entryActive = CelZ3Exprs.mkAndFlattened(ctx, activeContainer, entryInBounds);
      FieldValidation entryResult =
          elementValidator.validate(
              elemType,
              elemRules,
              elementTarget(elem, knownItemType, entryExprs, i),
              entryActive,
              childJson,
              ast);
      acc.record(entryInBounds, entryResult, elemRules, elem);
      if (rebuild) {
        rebuilder.appendList(entryInBounds, entryResult.value());
      }
    }
    BoolExpr pastLimit = pastLimit(listExpr, origLen);
    Expr<?> resultVal = rebuild ? rebuilder.finishList(activeContainer, pastLimit, origLen) : val;
    boolean validTail =
        hasValidTail(
            /* needsKeyCheck= */ false, hasScalarRule, knownItemType, elemType, convertsToJson);
    boolean mayHaveUnverifiedEntries = elemRules.unverifiedContainerEntry(val).isPresent();
    return acc.finish(resultVal, pastLimit, validTail, mayHaveUnverifiedEntries);
  }

  FieldValidation validateMap(
      MapType mapType,
      FieldRules rules,
      ValidationTarget target,
      BoolExpr guard,
      JsonContext jsonContext,
      CelAbstractSyntaxTree ast) {
    Expr<?> val = target.val();
    BoolExpr isMap = typeSystem.isMap(val);
    BoolExpr activeContainer = CelZ3Exprs.mkAndFlattened(ctx, guard, isMap);
    CelType keyType = mapType.keyType();
    CelType elemType = mapType.valueType();
    FieldRules keyRules = rules.mapKey();
    FieldRules valueRules = rules.mapValue();
    boolean hasValueScalarRule = valueRules.hasScalarRule();
    boolean convertsToJson = rules.convertsToJson();
    CelType guaranteed = target.guaranteedType();
    boolean isGuaranteedMap = guaranteed instanceof MapType;
    CelType knownItemType = isGuaranteedMap ? ((MapType) guaranteed).valueType() : SimpleType.DYN;
    CelType keyActualType = isGuaranteedMap ? ((MapType) guaranteed).keyType() : SimpleType.DYN;
    AssignabilityMode mode = JsonValueConverter.assignabilityMode(convertsToJson);
    boolean needsKeyCheck =
        keyRules.hasScalarRule()
            || !JsonValueConverter.isDirectlyAssignable(keyActualType, keyType, mode);
    boolean needsElemCheck =
        hasValueScalarRule
            || !JsonValueConverter.isDirectlyAssignable(knownItemType, elemType, mode);
    if (!needsKeyCheck && !needsElemCheck) {
      return FieldValidator.keptValue(
          context, val, isMap, activeContainer, !CelZ3OperatorTranslator.isConcrete(mapType));
    }

    Optional<CelExpr> mapExpr = target.valExpr().filter(e -> e.getKind() == ExprKind.Kind.MAP);
    ImmutableList<MapLiteralEntry> literalEntries =
        mapExpr.map(context::mapLiteralEntries).orElseGet(ImmutableList::of);
    ImmutableList<CelExpr> entryExprs =
        mapExpr.map(ContainerValidator::extractMapValues).orElseGet(ImmutableList::of);
    boolean pruneNulls = shouldPruneNulls(rules, elemType, knownItemType, entryExprs);
    int unrollLimit = context.comprehensionUnrollLimit();
    int limit = mapExpr.map(e -> e.map().entries().size()).orElse(unrollLimit);
    if (convertsToJson
        && isDynamicOrContainer(elemType)
        && jsonContext.shouldBail(estimateLeafWork(mapExpr, limit, knownItemType, unrollLimit))) {
      return jsonValueConverter.bail(mapType, target, isMap, activeContainer, pruneNulls);
    }

    if (!mapExpr.isPresent()) {
      typeSystem.requireMapKeys(val);
    }
    // Retain the original map structure to validate entries and rebuild the map after pruning.
    Expr<?> origRef = typeSystem.getMapRef(val);
    IntExpr origLen = typeSystem.getMapLen(origRef);
    ArrayExpr origPresence = (ArrayExpr) typeSystem.getMapPresence(origRef);
    ArrayExpr origValues = (ArrayExpr) typeSystem.getMapValues(origRef);
    JsonContext childJson = createChildJsonContext(jsonContext, limit);
    ValidationAccumulator acc = new ValidationAccumulator(isMap, activeContainer);
    boolean rebuild =
        pruneNulls
            || (needsElemCheck && shouldTransformValues(valueRules, elemType, convertsToJson));
    ContainerRebuilder rebuilder = new ContainerRebuilder(pruneNulls);

    for (int i = 0; i < limit; i++) {
      BoolExpr inBounds;
      Expr<?> key;
      Expr<?> entryVal;
      if (mapExpr.isPresent()) {
        MapLiteralEntry entry = literalEntries.get(i);
        inBounds = entry.present();
        key = entry.key();
        entryVal = entry.value();
      } else {
        inBounds = ctx.mkLt(ctx.mkInt(i), origLen);
        key = typeSystem.getMapKey(origRef, i);
        context.addConstraint(
            ctx.mkImplies(
                CelZ3Exprs.mkAndFlattened(ctx, activeContainer, inBounds),
                (BoolExpr) ctx.mkSelect(origPresence, key)));
        entryVal = ctx.mkSelect(origValues, key);
      }
      BoolExpr nonNull = pruneNulls ? nonNullCheck(entryExprs, i, entryVal) : ctx.mkTrue();
      BoolExpr entryInBounds = CelZ3Exprs.mkAndFlattened(ctx, inBounds, nonNull);
      BoolExpr entryActive = CelZ3Exprs.mkAndFlattened(ctx, activeContainer, entryInBounds);
      if (needsKeyCheck) {
        FieldValidation keyResult =
            elementValidator.validate(
                keyType, keyRules, ValidationTarget.of(context, key), entryActive, childJson, ast);
        acc.record(entryInBounds, keyResult, keyRules, key);
      }
      final Expr<?> storedVal;
      if (needsElemCheck) {
        FieldValidation entryResult =
            elementValidator.validate(
                elemType,
                valueRules,
                elementTarget(entryVal, knownItemType, entryExprs, i),
                entryActive,
                childJson,
                ast);
        acc.record(entryInBounds, entryResult, valueRules, entryVal);
        storedVal = entryResult.value();
      } else {
        storedVal = entryVal;
      }
      if (rebuild) {
        rebuilder.appendMap(entryInBounds, key, storedVal);
      }
    }
    BoolExpr pastLimit = pastLimit(mapExpr, origLen);
    Expr<?> resultVal =
        rebuild ? rebuilder.finishMap(activeContainer, pastLimit, origRef, origLen) : val;
    boolean validTail =
        hasValidTail(needsKeyCheck, hasValueScalarRule, knownItemType, elemType, convertsToJson);
    boolean mayHaveUnverifiedEntries =
        (needsKeyCheck && keyRules.unverifiedContainerEntry(val).isPresent())
            || (needsElemCheck && valueRules.unverifiedContainerEntry(val).isPresent());
    return acc.finish(resultVal, pastLimit, validTail, mayHaveUnverifiedEntries);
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
  private ValidationTarget elementTarget(
      Expr<?> elem, CelType knownItemType, ImmutableList<CelExpr> entryExprs, int index) {
    if (!knownItemType.kind().isDyn()) {
      return ValidationTarget.of(elem, knownItemType);
    }
    return entryExprs.isEmpty()
        ? ValidationTarget.of(context, elem)
        : ValidationTarget.of(context, elem, entryExprs.get(index));
  }

  private static boolean shouldPruneNulls(
      FieldRules rules,
      CelType elemType,
      CelType knownItemType,
      ImmutableList<CelExpr> entryExprs) {
    boolean mayContainNull =
        knownItemType.equals(SimpleType.NULL_TYPE)
            || knownItemType.kind().isDyn()
            || knownItemType instanceof NullableType;
    if (!mayContainNull || !rules.prunesNullElements() || elemType.kind().isDyn()) {
      return false;
    }
    return entryExprs.isEmpty() || entryExprs.stream().anyMatch(ContainerValidator::entryMayBeNull);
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

  private static boolean hasValidTail(
      boolean needsKeyCheck,
      boolean hasScalarRule,
      CelType knownItemType,
      CelType elemType,
      boolean convertsToJson) {
    return !needsKeyCheck
        && !hasScalarRule
        && JsonValueConverter.isDirectlyAssignable(
            knownItemType,
            elemType,
            convertsToJson ? AssignabilityMode.VALID_IN_JSON : AssignabilityMode.NATIVE);
  }

  private static int estimateLeafWork(
      Optional<CelExpr> literalAst, int limit, CelType knownItemType, int unrollLimit) {
    return literalAst.isPresent()
        ? limit
        : IntMath.saturatedMultiply(
            limit, JsonValueConverter.estimateTypeWork(knownItemType, unrollLimit));
  }

  private static JsonContext createChildJsonContext(JsonContext jsonContext, int limit) {
    return jsonContext.child(limit > 0 ? jsonContext.budget() / limit : jsonContext.budget());
  }

  private static boolean isDynamicOrContainer(CelType type) {
    return type.kind().isDyn() || type instanceof ListType || type instanceof MapType;
  }

  private static boolean shouldTransformValues(
      FieldRules elemRules, CelType elemType, boolean convertsToJson) {
    return elemRules.normalizesScalar()
        || elemType.kind().isDyn()
        || (convertsToJson && (elemType instanceof ListType || elemType instanceof MapType));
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
        Expr<?> resultVal,
        BoolExpr pastLimit,
        boolean validTail,
        boolean mayHaveUnverifiedEntries) {
      if (!pastLimit.isFalse() && !validTail) {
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

  private final class ContainerRebuilder {
    private final boolean pruneNulls;
    private Expr<?> rebuiltSeq;
    private IntExpr rebuiltMapLen;
    private ArrayExpr rebuiltPresence;
    private ArrayExpr rebuiltValues;

    void appendList(BoolExpr entryInBounds, Expr<?> elem) {
      BoolExpr simplified = (BoolExpr) entryInBounds.simplify();
      if (!simplified.isFalse()) {
        rebuiltSeq =
            keep(simplified, typeSystem.mkConcatSafe(rebuiltSeq, ctx.mkUnit(elem)), rebuiltSeq);
      }
    }

    void appendMap(BoolExpr entryInBounds, Expr<?> key, Expr<?> val) {
      BoolExpr simplified = (BoolExpr) entryInBounds.simplify();
      if (!simplified.isFalse()) {
        if (pruneNulls) {
          rebuiltMapLen =
              keep(simplified, (IntExpr) ctx.mkAdd(rebuiltMapLen, ctx.mkInt(1)), rebuiltMapLen);
          rebuiltPresence =
              keep(simplified, ctx.mkStore(rebuiltPresence, key, ctx.mkTrue()), rebuiltPresence);
        }
        rebuiltValues = keep(simplified, ctx.mkStore(rebuiltValues, key, val), rebuiltValues);
      }
    }

    private <T extends Expr> T keep(BoolExpr cond, T whenKept, T current) {
      return cond.isTrue() ? whenKept : (T) ctx.mkITE(cond, whenKept, current);
    }

    Expr<?> finishList(BoolExpr activeContainer, BoolExpr pastLimit, IntExpr origLen) {
      Expr<?> rebuiltRef = typeSystem.mkListRefConst(REBUILT_LIST_PREFIX);
      SeqExpr<?> rebuiltTarget = typeSystem.getSeq(rebuiltRef);
      context.addConstraint(
          ctx.mkImplies(
              activeContainer,
              CelZ3Exprs.mkOrFlattened(ctx, pastLimit, ctx.mkEq(rebuiltTarget, rebuiltSeq))));
      if (!pruneNulls) {
        context.addConstraint(
            ctx.mkImplies(
                CelZ3Exprs.mkAndFlattened(ctx, activeContainer, pastLimit),
                ctx.mkEq(ctx.mkLength(rebuiltTarget), origLen)));
      }
      return typeSystem.wrapList(rebuiltRef);
    }

    Expr<?> finishMap(
        BoolExpr activeContainer, BoolExpr pastLimit, Expr<?> origRef, IntExpr origLen) {
      Expr<?> rebuiltRef = typeSystem.mkMapRefConst(REBUILT_MAP_PREFIX);
      BoolExpr body =
          pruneNulls
              ? CelZ3Exprs.mkOrFlattened(
                  ctx,
                  pastLimit,
                  ctx.mkAnd(
                      ctx.mkEq(typeSystem.getMapLen(rebuiltRef), rebuiltMapLen),
                      ctx.mkEq(typeSystem.getMapPresence(rebuiltRef), rebuiltPresence),
                      ctx.mkEq(typeSystem.getMapValues(rebuiltRef), rebuiltValues)))
              : ctx.mkAnd(
                  ctx.mkEq(typeSystem.getMapLen(rebuiltRef), origLen),
                  ctx.mkEq(
                      typeSystem.getMapPresence(rebuiltRef), typeSystem.getMapPresence(origRef)),
                  CelZ3Exprs.mkOrFlattened(
                      ctx,
                      pastLimit,
                      ctx.mkEq(typeSystem.getMapValues(rebuiltRef), rebuiltValues)));
      context.addConstraint(ctx.mkImplies(activeContainer, body));
      return typeSystem.wrapMap(rebuiltRef);
    }

    private ContainerRebuilder(boolean pruneNulls) {
      this.pruneNulls = pruneNulls;
      this.rebuiltSeq = ctx.mkEmptySeq(ctx.mkSeqSort(typeSystem.celValueSort()));
      this.rebuiltMapLen = ctx.mkInt(0);
      this.rebuiltPresence = ctx.mkConstArray(typeSystem.celValueSort(), ctx.mkFalse());
      this.rebuiltValues = ctx.mkConstArray(typeSystem.celValueSort(), typeSystem.mkUnknown());
    }
  }

  ContainerValidator(
      CelZ3TranslationContext context,
      JsonValueConverter jsonValueConverter,
      ElementValidator elementValidator) {
    this.context = context;
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.jsonValueConverter = jsonValueConverter;
    this.elementValidator = elementValidator;
  }
}
