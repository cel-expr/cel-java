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

import com.google.common.collect.ImmutableList;
import com.microsoft.z3.ArithExpr;
import com.microsoft.z3.ArrayExpr;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import com.microsoft.z3.IntExpr;
import com.microsoft.z3.SeqExpr;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.Operator;
import dev.cel.common.ast.CelConstant;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.ast.CelExpr.CelComprehension;
import dev.cel.common.ast.CelExpr.ExprKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.SimpleType;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/** Translates CEL comprehensions to Z3, unrolling them up to the comprehension unroll limit. */
@SuppressWarnings({"unchecked", "rawtypes"}) // Z3 Java API uses raw types.
final class CelZ3ComprehensionTranslator {

  private final CelZ3TranslationContext context;
  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final int comprehensionUnrollLimit;
  private final BiFunction<CelExpr, CelAbstractSyntaxTree, TranslatedValue> exprTranslator;

  TranslatedValue translateComprehension(CelExpr celExpr, CelAbstractSyntaxTree ast) {
    CelComprehension comp = celExpr.comprehension();
    CelExpr iterRangeExpr = comp.iterRange();
    List<IterationElement> iterationElements = new ArrayList<>();
    List<BoolExpr> taints = new ArrayList<>();
    List<Expr<?>> allRangeElems = new ArrayList<>();

    // For statically known list/map literals, unroll them exactly.
    if (iterRangeExpr.exprKind().getKind() == ExprKind.Kind.LIST
        && iterRangeExpr.list().optionalIndices().isEmpty()) {
      ImmutableList<CelExpr> elements = iterRangeExpr.list().elements();
      for (int i = 0; i < elements.size(); i++) {
        TranslatedValue valueTv = translateExpr(elements.get(i), ast);
        taints.add(valueTv.isApproximate());
        iterationElements.add(
            new IterationElement(
                TranslatedValue.create(typeSystem.mkInt(i), typeSystem, ctx.mkFalse()), valueTv));
        allRangeElems.add(valueTv.z3Expr());
      }
    } else if (iterRangeExpr.exprKind().getKind() == ExprKind.Kind.MAP
        && iterRangeExpr.map().entries().stream().noneMatch(CelExpr.CelMap.Entry::optionalEntry)) {
      for (CelExpr.CelMap.Entry entry : iterRangeExpr.map().entries()) {
        TranslatedValue keyTv = translateExpr(entry.key(), ast);
        TranslatedValue valueTv = translateExpr(entry.value(), ast);
        taints.add(keyTv.isApproximate());
        taints.add(valueTv.isApproximate());
        iterationElements.add(new IterationElement(keyTv, valueTv));
      }
      allRangeElems.add(translateExpr(iterRangeExpr, ast).z3Expr());
    } else {
      return translateDynamicComprehension(celExpr, ast);
    }

    TranslatedValue accuTv = translateExpr(comp.accuInit(), ast);
    Expr<?> accu = accuTv.z3Expr();
    taints.add(accuTv.isApproximate());
    List<BoolExpr> unverifieds = new ArrayList<>();
    unverifieds.add(accuTv.mayHaveUnverifiedEntry());
    // Unrolls literal ranges directly (map literals assume CEL-Java insertion order).
    boolean isMap = iterRangeExpr.exprKind().getKind() == ExprKind.Kind.MAP;

    for (IterationElement iterElem : iterationElements) {
      Expr<?> currentAccu = accu;
      accu =
          withIterationScope(
              comp,
              iterElem,
              currentAccu,
              isMap,
              () -> {
                TranslatedValue condTv = translateExpr(comp.loopCondition(), ast);
                TranslatedValue stepTv = translateExpr(comp.loopStep(), ast);
                taints.add(stepTv.isApproximate());
                unverifieds.add(stepTv.mayHaveUnverifiedEntry());
                return ctx.mkITE(
                    (BoolExpr) typeSystem.unwrapBool(condTv.z3Expr()),
                    stepTv.z3Expr(),
                    currentAccu);
              });
    }

    TranslatedValue accuResult =
        iterationElements.isEmpty()
            ? accuTv
            : TranslatedValue.create(accu, typeSystem, CelZ3Exprs.mkOrFlattened(ctx, taints))
                .withMayHaveUnverifiedEntry(CelZ3Exprs.mkOrFlattened(ctx, unverifieds));
    TranslatedValue resultTv =
        context.withScope(comp.accuVar(), accuResult, () -> translateExpr(comp.result(), ast));
    Expr<?> result = resultTv.z3Expr();
    return resultTv.withZ3Expr(
        typeSystem.propagateErrorAndUnknown(
            "comprehension",
            result,
            allRangeElems,
            ImmutableList.<Expr<?>>builder().add(result).addAll(allRangeElems).build()),
        celExpr);
  }

  private static final class BoundedIteration {
    private final BoolExpr inBounds;
    private final TranslatedValue stepResult;

    private BoundedIteration(BoolExpr inBounds, TranslatedValue stepResult) {
      this.inBounds = inBounds;
      this.stepResult = stepResult;
    }
  }

  private TranslatedValue translateDynamicComprehension(
      CelExpr celExpr, CelAbstractSyntaxTree ast) {
    CelComprehension comp = celExpr.comprehension();
    TranslatedValue iterRangeTv = translateExpr(comp.iterRange(), ast);
    Expr<?> iterRange = iterRangeTv.z3Expr();
    CelType rangeType = ast.getType(comp.iterRange().id()).orElse(SimpleType.DYN);

    boolean isList = rangeType instanceof ListType;
    boolean isMap = rangeType instanceof MapType;
    if (!isList && !isMap) {
      BoolExpr isRuntimeListOrMap =
          context.recordApproximation(
              "comprehensions over `dyn` values",
              ctx.mkOr(typeSystem.isList(iterRange), typeSystem.isMap(iterRange)));
      context.addUnmodeledResult(isRuntimeListOrMap);
      // An unknown range (e.g. another unmodeled comprehension) yields an unknown, not an error.
      Expr<?> result =
          ctx.mkITE(
              ctx.mkOr(iterRangeTv.isZ3Unknown(), isRuntimeListOrMap),
              mkParameterizedUnknown(celExpr, ast),
              typeSystem.mkError());
      return TranslatedValue.create(
          result,
          celExpr,
          typeSystem,
          CelZ3Exprs.mkOrFlattened(ctx, iterRangeTv.isApproximate(), isRuntimeListOrMap));
    }

    IntFunction<Expr<?>> elementAt;
    ArithExpr lengthExpr;
    if (isMap) {
      Expr<?> mapRef = typeSystem.getMapRef(iterRange);
      elementAt = i -> typeSystem.getMapKey(mapRef, i);
      lengthExpr = typeSystem.getMapLen(mapRef);
    } else {
      SeqExpr<?> seq = typeSystem.getSeq(typeSystem.getListRef(iterRange));
      elementAt = i -> ctx.mkNth(seq, ctx.mkInt(i));
      lengthExpr = ctx.mkLength(seq);
    }
    ArrayExpr mapPresence =
        isMap ? (ArrayExpr) typeSystem.getMapPresence(typeSystem.getMapRef(iterRange)) : null;

    BoolExpr isValidRange = isMap ? typeSystem.isMap(iterRange) : typeSystem.isList(iterRange);
    int unrollLimit = unrollLimit(comp.iterRange());
    if (isMap) {
      typeSystem.requireMapKeys(iterRange, unrollLimit);
    }
    BoolExpr isTruncated =
        context.recordUnrollLimitApproximation(
            ctx.mkAnd(isValidRange, ctx.mkGt(lengthExpr, ctx.mkInt(unrollLimit))));
    context.addUnmodeledResult(isTruncated);

    if (isAllMacro(comp) || isExistsMacro(comp)) {
      return unrollAllAndExists(
          celExpr, ast, elementAt, lengthExpr, mapPresence, isTruncated, iterRangeTv, unrollLimit);
    } else {
      return unrollMapAndFilter(
          celExpr,
          ast,
          elementAt,
          lengthExpr,
          mapPresence,
          isValidRange,
          isTruncated,
          iterRangeTv,
          unrollLimit);
    }
  }

  /**
   * The size of the literal held by a policy variable or {@code cel.@block} index range, else the
   * unroll limit, so the literal unrolls in full as if written inline.
   */
  private int unrollLimit(CelExpr iterRange) {
    if (iterRange.exprKind().getKind() != ExprKind.Kind.IDENT) {
      return comprehensionUnrollLimit;
    }
    return context
        .lookupSymbol(iterRange.ident().name())
        .flatMap(TranslatedValue::celExpr)
        .map(e ->
            e.exprKind().getKind() == ExprKind.Kind.LIST
                ? e.list().elements().size()
                : e.exprKind().getKind() == ExprKind.Kind.MAP
                    ? e.map().entries().size()
                    : comprehensionUnrollLimit)
        .orElse(comprehensionUnrollLimit);
  }

  private <T> T withIterationScope(
      CelComprehension comp,
      IterationElement iterElem,
      Expr<?> currentAccu,
      boolean isMap,
      Supplier<T> action) {
    // Standard/extension macros never read fields or indices on accuVar inside loopStep.
    Supplier<T> bindAccu =
        () ->
            context.withScope(
                comp.accuVar(),
                TranslatedValue.create(currentAccu, typeSystem, ctx.mkFalse()),
                action);

    boolean isTwoVar = !comp.iterVar2().isEmpty();
    Supplier<T> inner =
        isTwoVar ? () -> context.withScope(comp.iterVar2(), iterElem.valueTv, bindAccu) : bindAccu;
    return context.withScope(
        comp.iterVar(), (isTwoVar || isMap) ? iterElem.keyTv : iterElem.valueTv, inner);
  }

  private IterationElement getIterationElement(
      Expr<?> xVal, IntExpr idx, TranslatedValue iterRangeTv, boolean isMap) {
    if (isMap) {
      Expr<?> mapVal =
          ctx.mkSelect(
              (ArrayExpr) typeSystem.getMapValues(typeSystem.getMapRef(iterRangeTv.z3Expr())),
              xVal);
      return new IterationElement(
          TranslatedValue.create(xVal, typeSystem, ctx.mkFalse())
              .withMayHaveUnverifiedEntry(iterRangeTv.mayHaveUnverifiedEntry()),
          iterRangeTv.withZ3Expr(mapVal, Optional.empty()));
    }
    if (context.isWitnessControlled(iterRangeTv.z3Expr())) {
      context.registerWitnessControlled(xVal);
    }
    return new IterationElement(
        TranslatedValue.create(typeSystem.wrapInt(idx), typeSystem, ctx.mkFalse()),
        iterRangeTv.withZ3Expr(xVal, Optional.empty()));
  }

  private TranslatedValue unrollAllAndExists(
      CelExpr celExpr,
      CelAbstractSyntaxTree ast,
      IntFunction<Expr<?>> elementAt,
      ArithExpr lengthExpr,
      ArrayExpr mapPresence,
      BoolExpr isTruncated,
      TranslatedValue iterRangeTv,
      int unrollLimit) {
    CelComprehension comp = celExpr.comprehension();
    List<BoundedIteration> iterations = new ArrayList<>();
    Expr<?> accuInitExpr = translateExpr(comp.accuInit(), ast).z3Expr();

    boolean isMap = mapPresence != null;

    for (int i = 0; i < unrollLimit; i++) {
      IntExpr idx = ctx.mkInt(i);
      BoolExpr inBounds = ctx.mkLt(idx, lengthExpr);
      Expr<?> xVal = elementAt.apply(i);

      constrainIterationElement(
          idx, lengthExpr, xVal, inBounds, mapPresence, iterRangeTv, comp.iterRange());

      IterationElement iterElem = getIterationElement(xVal, idx, iterRangeTv, isMap);

      TranslatedValue stepTv =
          withIterationScope(
              comp,
              iterElem,
              accuInitExpr,
              isMap,
              () -> translateExpr(comp.loopStep(), ast));
      iterations.add(new BoundedIteration(inBounds, stepTv));
    }

    return reduceAllOrExists(iterations, isTruncated, iterRangeTv, isAllMacro(comp), celExpr, ast);
  }

  private TranslatedValue unrollMapAndFilter(
      CelExpr celExpr,
      CelAbstractSyntaxTree ast,
      IntFunction<Expr<?>> elementAt,
      ArithExpr lengthExpr,
      ArrayExpr mapPresence,
      BoolExpr isValidRange,
      BoolExpr isTruncated,
      TranslatedValue iterRangeTv,
      int unrollLimit) {
    CelComprehension comp = celExpr.comprehension();
    // For macros like map and filter, we must sequentially thread the accumulator through the loop
    TranslatedValue chainedAccuTv = translateExpr(comp.accuInit(), ast);
    Expr<?> chainedAccu = chainedAccuTv.z3Expr();

    boolean isMap = mapPresence != null;

    List<BoolExpr> taints = new ArrayList<>();
    taints.add(chainedAccuTv.isApproximate());
    taints.add(iterRangeTv.isApproximate());
    List<BoolExpr> unverifieds = new ArrayList<>();

    Expr<?>[] iterKeys = null;
    if (isMap) {
      iterKeys = new Expr<?>[unrollLimit];
      List<BoolExpr> perm = new ArrayList<>();
      for (int i = 0; i < unrollLimit; i++) {
        iterKeys[i] = ctx.mkFreshConst("!map_iter_key", typeSystem.celValueSort());
        BoolExpr inBounds = ctx.mkLt(ctx.mkInt(i), lengthExpr);
        List<BoolExpr> matches = new ArrayList<>();
        for (int j = 0; j < unrollLimit; j++) {
          matches.add(
              ctx.mkAnd(
                  ctx.mkLt(ctx.mkInt(j), lengthExpr), ctx.mkEq(iterKeys[i], elementAt.apply(j))));
        }
        perm.add(ctx.mkImplies(inBounds, CelZ3Exprs.mkOrFlattened(ctx, matches)));
        for (int prev = 0; prev < i; prev++) {
          perm.add(ctx.mkImplies(inBounds, ctx.mkNot(ctx.mkEq(iterKeys[prev], iterKeys[i]))));
        }
      }
      BoolExpr withinLimit = ctx.mkLe(lengthExpr, ctx.mkInt(unrollLimit));
      context.addConstraint(
          ctx.mkImplies(
              ctx.mkAnd(isValidRange, withinLimit), CelZ3Exprs.mkAndFlattened(ctx, perm)));
      BoolExpr orderDiffers;
      if (context.isWitnessControlled(iterRangeTv.z3Expr())) {
        List<BoolExpr> diffs = new ArrayList<>();
        for (int i = 0; i < unrollLimit; i++) {
          diffs.add(
              ctx.mkAnd(
                  ctx.mkLt(ctx.mkInt(i), lengthExpr),
                  ctx.mkNot(ctx.mkEq(iterKeys[i], elementAt.apply(i)))));
        }
        orderDiffers = CelZ3Exprs.mkOrFlattened(ctx, diffs);
      } else {
        orderDiffers = ctx.mkGt(lengthExpr, ctx.mkInt(1));
      }
      taints.add(
          context.recordApproximation(
              "map iteration order", ctx.mkAnd(isValidRange, withinLimit, orderDiffers)));
    }

    for (int i = 0; i < unrollLimit; i++) {
      IntExpr idx = ctx.mkInt(i);
      BoolExpr inBounds = ctx.mkAnd(isValidRange, ctx.mkLt(idx, lengthExpr));
      Expr<?> seqVal = elementAt.apply(i);
      constrainIterationElement(
          idx, lengthExpr, seqVal, inBounds, mapPresence, iterRangeTv, comp.iterRange());
      Expr<?> xVal = iterKeys != null ? iterKeys[i] : seqVal;

      Expr<?> currentAccu = chainedAccu;
      IterationElement iterElem = getIterationElement(xVal, idx, iterRangeTv, isMap);

      TranslatedValue stepTv =
          withIterationScope(
              comp,
              iterElem,
              currentAccu,
              isMap,
              () -> translateExpr(comp.loopStep(), ast));

      taints.add(ctx.mkAnd(inBounds, stepTv.isApproximate()));
      unverifieds.add(CelZ3Exprs.mkAndFlattened(ctx, inBounds, stepTv.mayHaveUnverifiedEntry()));
      chainedAccu = ctx.mkITE(inBounds, stepTv.z3Expr(), currentAccu);
    }

    TranslatedValue resultTv =
        context.withScope(
            comp.accuVar(),
            TranslatedValue.create(chainedAccu, typeSystem, CelZ3Exprs.mkOrFlattened(ctx, taints))
                .withMayHaveUnverifiedEntry(CelZ3Exprs.mkOrFlattened(ctx, unverifieds)),
            () -> translateExpr(comp.result(), ast));

    Expr<?> iterRangeExpr = iterRangeTv.z3Expr();
    BoolExpr rangeIsError = typeSystem.isError(iterRangeExpr);
    BoolExpr rangeIsUnknown = typeSystem.isUnknown(iterRangeExpr);

    // TODO: Model the loop condition for custom macros; until then, abstract the
    // result of any non-true condition, since the unrolled value ignores early exits.
    BoolExpr isConditionUnmodeled = ctx.mkFalse();
    if (!isLiteralTrue(comp.loopCondition())) {
      isConditionUnmodeled =
          context.recordApproximation("comprehensions with a loop condition", ctx.mkTrue());
      context.addUnmodeledResult(isConditionUnmodeled);
    }
    BoolExpr isAbstracted =
        CelZ3Exprs.mkOrFlattened(ctx, rangeIsUnknown, isTruncated, isConditionUnmodeled);
    // An error is not final when truncated: an unknown from a later iteration overrides it.
    Expr<?> finalResult =
        CelZ3Exprs.SwitchBuilder.newBuilder(ctx)
            .addCase(rangeIsError, typeSystem.mkError())
            .addCase(isAbstracted, mkParameterizedUnknown(celExpr, ast))
            .build(resultTv.z3Expr());

    BoolExpr finalTaint =
        (BoolExpr)
            ctx.mkITE(
                ctx.mkOr(rangeIsError, rangeIsUnknown),
                iterRangeTv.isApproximate(),
                CelZ3Exprs.mkOrFlattened(
                    ctx, resultTv.isApproximate(), isTruncated, isConditionUnmodeled));

    return TranslatedValue.create(finalResult, celExpr, typeSystem, finalTaint)
        .withMayHaveUnverifiedEntry(resultTv.mayHaveUnverifiedEntry());
  }

  private void constrainIterationElement(
      IntExpr idx,
      ArithExpr lengthExpr,
      Expr<?> xVal,
      BoolExpr inBounds,
      @Nullable ArrayExpr mapPresence,
      TranslatedValue iterRangeTv,
      CelExpr iterRangeExpr) {
    Expr<?> iterRange = iterRangeTv.z3Expr();
    // Constrain out-of-bounds elements to prevent MBQI from infinitely instantiating list/map
    // axioms
    BoolExpr outOfBounds = ctx.mkGe(idx, lengthExpr);
    context.addConstraint(ctx.mkImplies(outOfBounds, ctx.mkEq(xVal, typeSystem.mkUnknown())));

    // If we are iterating over a map, we can optionally bind the sequence elements
    // to the map presence array to ensure the solver knows they correspond.
    if (mapPresence != null) {
      Expr<?> selectExpr = ctx.mkSelect(mapPresence, xVal);
      context.addConstraint(ctx.mkImplies(inBounds, (BoolExpr) selectExpr));
    }

    // SelectTranslator constrains typed selects, and dyn selects return early in
    // translateDynamicComprehension.
    boolean verifiedTypedSelect =
        iterRangeExpr.exprKind().getKind() == ExprKind.Kind.SELECT
            && iterRangeTv.mayHaveUnverifiedEntry().isFalse();
    if (!verifiedTypedSelect
        && !CelZ3OperatorTranslator.hasConcreteElements(context.guaranteedType(iterRange))) {
      context.constrainValidValue(
          ctx.mkAnd(
              mapPresence == null ? typeSystem.isList(iterRange) : typeSystem.isMap(iterRange),
              inBounds),
          xVal);
    }
  }

  private TranslatedValue reduceAllOrExists(
      List<BoundedIteration> iterations,
      BoolExpr isTruncated,
      TranslatedValue iterRangeTv,
      boolean isAll,
      CelExpr compExpr,
      CelAbstractSyntaxTree ast) {
    List<BoolExpr> hasMatchList = new ArrayList<>();
    List<BoolExpr> hasErrorList = new ArrayList<>();
    List<BoolExpr> hasUnknownList = new ArrayList<>();

    List<BoolExpr> hasSafeMatchList = new ArrayList<>();
    List<BoolExpr> activeTaints = new ArrayList<>();

    for (BoundedIteration iter : iterations) {
      TranslatedValue stepTv = iter.stepResult;
      Expr<?> step = stepTv.z3Expr();
      BoolExpr isBool = typeSystem.isBool(step);
      BoolExpr unwrapStep = (BoolExpr) typeSystem.unwrapBool(step);

      // 'all' short-circuits on False, 'exists' short-circuits on True
      BoolExpr matchCond = isAll ? ctx.mkNot(unwrapStep) : unwrapStep;
      BoolExpr isMatch = ctx.mkAnd(isBool, matchCond);

      BoolExpr isU = typeSystem.isUnknown(step);
      BoolExpr isE =
          ctx.mkOr(typeSystem.isError(step), ctx.mkAnd(ctx.mkNot(isBool), ctx.mkNot(isU)));

      BoolExpr isActive = iter.inBounds;

      hasMatchList.add(CelZ3Exprs.mkAndFlattened(ctx, isActive, isMatch));
      hasErrorList.add(CelZ3Exprs.mkAndFlattened(ctx, isActive, isE));
      hasUnknownList.add(CelZ3Exprs.mkAndFlattened(ctx, isActive, isU));

      hasSafeMatchList.add(
          CelZ3Exprs.mkAndFlattened(
              ctx, isActive, isMatch, CelZ3Exprs.mkNotFlattened(ctx, stepTv.isApproximate())));
      activeTaints.add(CelZ3Exprs.mkAndFlattened(ctx, isActive, stepTv.isApproximate()));
    }

    BoolExpr hasMatch = CelZ3Exprs.mkOrFlattened(ctx, hasMatchList);
    BoolExpr hasError = CelZ3Exprs.mkOrFlattened(ctx, hasErrorList);
    BoolExpr hasUnknown = CelZ3Exprs.mkOrFlattened(ctx, hasUnknownList);
    BoolExpr rangeIsError = typeSystem.isError(iterRangeTv.z3Expr());
    BoolExpr rangeIsUnknown = typeSystem.isUnknown(iterRangeTv.z3Expr());

    BoolExpr hasSafeMatch = CelZ3Exprs.mkOrFlattened(ctx, hasSafeMatchList);
    BoolExpr anyActiveTaint = CelZ3Exprs.mkOrFlattened(ctx, activeTaints);

    Expr<?> comprehensionUnknown = mkParameterizedUnknown(compExpr, ast);
    Expr<?> result =
        CelZ3Exprs.SwitchBuilder.newBuilder(ctx)
            .addCase(rangeIsError, typeSystem.mkError())
            .addCase(rangeIsUnknown, comprehensionUnknown)
            .addCase(hasMatch, typeSystem.mkBool(!isAll))
            .addCase(ctx.mkOr(hasUnknown, isTruncated), comprehensionUnknown)
            .addCase(hasError, typeSystem.mkError())
            .build(typeSystem.mkBool(isAll));

    // Only an exact match short-circuits; without one, any approximate step may match at runtime.
    // The cases mirror the result's to keep the formula easy for Z3 (some versions give up on maps
    // with fewer, equivalent cases).
    BoolExpr resultTaint =
        (BoolExpr)
            CelZ3Exprs.SwitchBuilder.newBuilder(ctx)
                .addCase(ctx.mkOr(rangeIsError, rangeIsUnknown), iterRangeTv.isApproximate())
                .addCase(hasMatch, ctx.mkOr(iterRangeTv.isApproximate(), ctx.mkNot(hasSafeMatch)))
                .addCase(
                    ctx.mkOr(hasUnknown, isTruncated),
                    ctx.mkOr(iterRangeTv.isApproximate(), isTruncated, anyActiveTaint))
                .addCase(hasError, ctx.mkOr(iterRangeTv.isApproximate(), anyActiveTaint))
                .build(CelZ3Exprs.mkOrFlattened(ctx, anyActiveTaint, iterRangeTv.isApproximate()));

    return TranslatedValue.create(result, compExpr, typeSystem, resultTaint);
  }

  private static boolean isAllMacro(CelComprehension comp) {
    return isBooleanAccuInit(comp, true)
        && isNotStrictlyFalseLoopCondition(comp, /* expectNot= */ false);
  }

  private static boolean isExistsMacro(CelComprehension comp) {
    return isBooleanAccuInit(comp, false)
        && isNotStrictlyFalseLoopCondition(comp, /* expectNot= */ true);
  }

  private static boolean isBooleanAccuInit(CelComprehension comp, boolean expectedValue) {
    return comp.accuInit().constantOrDefault().getKind() == CelConstant.Kind.BOOLEAN_VALUE
        && comp.accuInit().constant().booleanValue() == expectedValue;
  }

  private static boolean isLiteralTrue(CelExpr expr) {
    CelConstant constant = expr.constantOrDefault();
    return constant.getKind() == CelConstant.Kind.BOOLEAN_VALUE && constant.booleanValue();
  }

  private static boolean isNotStrictlyFalseLoopCondition(CelComprehension comp, boolean expectNot) {
    CelExpr.CelCall call = comp.loopCondition().callOrDefault();
    if (!call.function().equals(Operator.NOT_STRICTLY_FALSE.getFunction())
        && !call.function().equals(Operator.OLD_NOT_STRICTLY_FALSE.getFunction())) {
      return false;
    }
    CelExpr arg = call.args().get(0);
    if (expectNot) {
      CelExpr.CelCall notCall = arg.callOrDefault();
      if (!notCall.function().equals(Operator.LOGICAL_NOT.getFunction())) {
        return false;
      }
      arg = notCall.args().get(0);
    }
    return arg.identOrDefault().name().equals(comp.accuVar());
  }

  private static final class IterationElement {
    private final TranslatedValue keyTv;
    private final TranslatedValue valueTv;

    private IterationElement(TranslatedValue keyTv, TranslatedValue valueTv) {
      this.keyTv = keyTv.withZ3Expr(keyTv.z3Expr(), Optional.empty());
      this.valueTv = valueTv.withZ3Expr(valueTv.z3Expr(), Optional.empty());
    }
  }

  private Expr<?> mkParameterizedUnknown(CelExpr expr, CelAbstractSyntaxTree ast) {
    CelAstAlphaHasher.AlphaSignature sig = CelAstAlphaHasher.computeSignature(expr, ast);

    ImmutableList.Builder<Expr<?>> smtArgs = ImmutableList.builder();
    for (CelExpr freeVar : sig.freeVariables()) {
      smtArgs.add(translateExpr(freeVar, ast).z3Expr());
    }

    return typeSystem.mkParameterizedUnknown(
        "!trunc_" + Long.toHexString(sig.staticHash()), smtArgs.build());
  }

  private TranslatedValue translateExpr(CelExpr expr, CelAbstractSyntaxTree ast) {
    return exprTranslator.apply(expr, ast);
  }

  CelZ3ComprehensionTranslator(
      CelZ3TranslationContext context,
      BiFunction<CelExpr, CelAbstractSyntaxTree, TranslatedValue> exprTranslator) {
    this.context = context;
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.comprehensionUnrollLimit = context.comprehensionUnrollLimit();
    this.exprTranslator = exprTranslator;
  }
}
