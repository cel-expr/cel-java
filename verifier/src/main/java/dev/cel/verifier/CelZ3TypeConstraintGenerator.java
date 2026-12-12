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
import com.microsoft.z3.ArrayExpr;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import com.microsoft.z3.IntExpr;
import com.microsoft.z3.IntNum;
import com.microsoft.z3.Model;
import com.microsoft.z3.SeqExpr;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.internal.WellKnownProto;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.EnumType;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.NullableType;
import dev.cel.common.types.OptionalType;
import dev.cel.common.types.SimpleType;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

/** Generates Z3 constraints restricting a value to the values of a CEL type. */
@SuppressWarnings({"unchecked", "rawtypes"}) // Z3 Java API uses raw types.
final class CelZ3TypeConstraintGenerator {
  private static final class PendingContainer {
    final BoolExpr guard;
    final Expr<?> val;
    final CelType type;
    final boolean boundTimes;
    final BoolExpr nestedTruncated;

    PendingContainer(
        BoolExpr guard, Expr<?> val, CelType type, boolean boundTimes, BoolExpr nestedTruncated) {
      this.guard = guard;
      this.val = val;
      this.type = type;
      this.boundTimes = boundTimes;
      this.nestedTruncated = nestedTruncated;
    }
  }

  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final int comprehensionUnrollLimit;
  private final List<BoolExpr> truncatedConditions;
  private final List<PendingContainer> pendingContainers;

  BoolExpr createTypeConstraint(Expr<?> val, long exprId, CelAbstractSyntaxTree ast) {
    CelType type =
        ast.getType(exprId)
            .orElseThrow(
                () -> new IllegalArgumentException("Type not found for expr ID: " + exprId));
    return ctx.mkOr(typeSystem.isErrorOrUnknown(val), createTypeConstraintForType(val, type));
  }

  BoolExpr createTypeConstraintForType(Expr<?> val, CelType type) {
    return createTypeConstraintForType(val, type, /* boundTimes= */ false);
  }

  BoolExpr createTypeConstraintForType(Expr<?> val, CelType type, boolean boundTimes) {
    return createTypeConstraintForType(
        val,
        type,
        boundTimes,
        /* guard= */ ctx.mkTrue(),
        /* deferElements= */ false,
        truncatedConditions);
  }

  BoolExpr createTypeConstraintForType(Expr<?> val, CelType type, BoolExpr guard) {
    return createTypeConstraintForType(
        val, type, /* boundTimes= */ false, guard, /* deferElements= */ false, truncatedConditions);
  }

  private BoolExpr createTypeConstraintForType(
      Expr<?> val,
      CelType type,
      boolean boundTimes,
      BoolExpr guard,
      boolean deferElements,
      List<BoolExpr> outTruncated) {
    if (type instanceof NullableType) {
      NullableType nullableType = (NullableType) type;
      BoolExpr nonNullGuard =
          CelZ3Exprs.mkAndFlattened(ctx, guard, ctx.mkNot(typeSystem.isNull(val)));
      return ctx.mkOr(
          typeSystem.isNull(val),
          createTypeConstraintForType(
              val,
              nullableType.targetType(),
              boundTimes,
              nonNullGuard,
              deferElements,
              outTruncated));
    }
    if (type instanceof OptionalType) {
      BoolExpr isOpt = typeSystem.isOptional(val);
      CelType paramType = type.parameters().get(0);
      Expr<?> optRef = typeSystem.getOptionalRef(val);
      BoolExpr hasValue = typeSystem.optHasValue(optRef);
      Expr<?> optVal = typeSystem.getOptionalValue(optRef);
      // An input's value is never an error or unknown, even when its type is dyn.
      BoolExpr valConstraint =
          ctx.mkAnd(
              ctx.mkNot(typeSystem.isErrorOrUnknown(optVal)),
              createTypeConstraintForType(
                  optVal,
                  paramType,
                  boundTimes,
                  CelZ3Exprs.mkAndFlattened(ctx, guard, isOpt, hasValue),
                  deferElements,
                  outTruncated));
      if (holdsContainer(paramType)) {
        valConstraint = ctx.mkAnd(valConstraint, truncatedWithin(optVal, val));
      }
      return ctx.mkAnd(isOpt, ctx.mkImplies(hasValue, valConstraint));
    }
    if (type.equals(SimpleType.BOOL)) {
      return typeSystem.isBool(val);
    }
    if (type.equals(SimpleType.INT)) {
      IntExpr unwrapped = typeSystem.getInt(val);
      return ctx.mkAnd(typeSystem.isInt(val), ctx.mkNot(typeSystem.checkIntOverflow(unwrapped)));
    }
    if (type instanceof EnumType) {
      return ctx.mkAnd(typeSystem.isInt(val), typeSystem.inInt32Range(val));
    }
    if (type.equals(SimpleType.UINT)) {
      IntExpr unwrapped = typeSystem.getUint(val);
      return ctx.mkAnd(typeSystem.isUint(val), ctx.mkNot(typeSystem.checkUintOverflow(unwrapped)));
    }
    if (type.equals(SimpleType.DOUBLE)) {
      // Inputs share wrapDouble's canonical NaN.
      return ctx.mkAnd(
          typeSystem.isDouble(val),
          ctx.mkImplies(
              ctx.mkFPIsNaN(typeSystem.getDouble(val)),
              ctx.mkEq(val, typeSystem.wrapDouble(typeSystem.getDouble(val)))));
    }
    if (type.equals(SimpleType.STRING)) {
      return typeSystem.isString(val);
    }
    if (type.equals(SimpleType.BYTES)) {
      return typeSystem.isBytes(val);
    }
    if (type.equals(SimpleType.TIMESTAMP)) {
      return ctx.mkAnd(typeSystem.isTimestamp(val), typeSystem.isValidTimestamp(val, boundTimes));
    }
    if (type.equals(SimpleType.DURATION)) {
      return ctx.mkAnd(typeSystem.isDuration(val), typeSystem.isValidDuration(val, boundTimes));
    }
    if (type.equals(SimpleType.DYN)) {
      return typeSystem.isValidDynamicScalar(val, boundTimes, guard);
    }
    if (type.equals(SimpleType.ANY)) {
      typeSystem.trackScalar(val, guard);
      return ctx.mkAnd(ctx.mkNot(typeSystem.isType(val)), ctx.mkNot(typeSystem.isOptional(val)));
    }

    if (type instanceof ListType) {
      BoolExpr isList = typeSystem.isList(val);
      CelType elemType = ((ListType) type).elemType();
      Expr<?> listRef = typeSystem.getListRef(val);
      SeqExpr seq = typeSystem.getSeq(listRef);
      Expr length = ctx.mkLength(seq);

      List<BoolExpr> base = new ArrayList<>();
      base.add(isList);
      BoolExpr listGuard = CelZ3Exprs.mkAndFlattened(ctx, guard, isList);
      // Elements beyond the limit are unconstrained. That only matters if elemType carries a
      // constraint: dyn elements past it are treated like values nested in a dyn value.
      addTruncationConstraint(
          base, val, length, listGuard, hasTypeConstraint(elemType), outTruncated);
      if (deferElements) {
        deferContainer(listGuard, val, type, boundTimes, outTruncated);
        return CelZ3Exprs.mkAndFlattened(ctx, base);
      }
      base.add(
          listElementConstraints(val, seq, length, elemType, boundTimes, listGuard, outTruncated));
      return CelZ3Exprs.mkAndFlattened(ctx, base);
    }
    if (type instanceof MapType) {
      BoolExpr isMap = typeSystem.isMap(val);
      MapType mapType = (MapType) type;
      CelType keyType = mapType.keyType();
      CelType valType = mapType.valueType();
      Expr<?> mapRef = typeSystem.getMapRef(val);
      SeqExpr seq = typeSystem.getMapKeys(mapRef);
      Expr length = ctx.mkLength(seq);

      List<BoolExpr> base = new ArrayList<>();
      base.add(isMap);
      BoolExpr mapGuard = CelZ3Exprs.mkAndFlattened(ctx, guard, isMap);
      addTruncationConstraint(
          base,
          val,
          length,
          mapGuard,
          hasTypeConstraint(keyType) || hasTypeConstraint(valType),
          outTruncated);
      if (deferElements) {
        base.add(ctx.mkImplies(ctx.mkEq(length, ctx.mkInt(0)), typeSystem.isEmptyMapRef(mapRef)));
        deferContainer(mapGuard, val, type, boundTimes, outTruncated);
        return CelZ3Exprs.mkAndFlattened(ctx, base);
      }
      base.add(
          mapEntryConstraints(
              val, mapRef, seq, length, mapType, boundTimes, mapGuard, outTruncated));
      return CelZ3Exprs.mkAndFlattened(ctx, base);
    }
    if (type.kind() == CelKind.TYPE) {
      typeSystem.trackScalar(val, guard);
      return typeSystem.isType(val);
    }
    if (type.kind() == CelKind.STRUCT) {
      if (isEmptyProtoType(type)) {
        return ctx.mkAnd(
            ctx.mkNot(typeSystem.hasTruncatedTypeConstraint(val)),
            ctx.mkITE(
                typeSystem.emptyAsMap(),
                typeSystem.isEmptyMap(val),
                ctx.mkAnd(
                    typeSystem.emptyMessageDefinition(),
                    ctx.mkEq(val, typeSystem.emptyMessage()))));
      }
      return ctx.mkAnd(
          typeSystem.isMessage(val),
          ctx.mkEq(
              typeSystem.getMsgTypeName(typeSystem.getMessageRef(val)), ctx.mkString(type.name())));
    }
    // Fallback: no type constraint
    return ctx.mkTrue();
  }

  BoolExpr anyTruncatedTypeConstraint() {
    return CelZ3Exprs.mkOrFlattened(ctx, truncatedConditions);
  }

  static boolean isEmptyProtoType(CelType type) {
    return type.name().equals(WellKnownProto.EMPTY.typeName());
  }

  static boolean mayBeEmptyMessage(CelType type) {
    if (isEmptyProtoType(type) || type.kind().isDyn()) {
      return true;
    }
    if (type instanceof OptionalType || type instanceof ListType) {
      return mayBeEmptyMessage(type.parameters().get(0));
    }
    if (type instanceof MapType) {
      return mayBeEmptyMessage(((MapType) type).valueType());
    }
    return false;
  }

  static boolean holdsContainer(CelType type) {
    return type instanceof ListType || type instanceof MapType || type instanceof OptionalType;
  }

  BoolExpr constrainHoldsEmpty(Expr<?> val, CelType type) {
    if (type instanceof OptionalType) {
      Expr<?> optRef = typeSystem.getOptionalRef(val);
      Expr<?> optVal = typeSystem.getOptionalValue(optRef);
      return ctx.mkImplies(
          typeSystem.isOptional(val),
          ctx.mkAnd(
              ctx.mkEq(
                  typeSystem.holdsEmptyMessage(val),
                  ctx.mkAnd(typeSystem.optHasValue(optRef), typeSystem.holdsEmptyMessage(optVal))),
              ctx.mkImplies(
                  typeSystem.optHasValue(optRef),
                  constrainHoldsEmpty(optVal, type.parameters().get(0)))));
    }
    if (type instanceof ListType || type instanceof MapType) {
      boolean isMap = type instanceof MapType;
      CelType itemType = isMap ? ((MapType) type).valueType() : ((ListType) type).elemType();
      Expr<?> ref = isMap ? typeSystem.getMapRef(val) : typeSystem.getListRef(val);
      SeqExpr<?> seq = isMap ? typeSystem.getMapKeys(ref) : typeSystem.getSeq(ref);
      IntExpr length = ctx.mkLength(seq);
      ArrayExpr presence = isMap ? (ArrayExpr) typeSystem.getMapPresence(ref) : null;
      ArrayExpr values = isMap ? (ArrayExpr) typeSystem.getMapValues(ref) : null;
      List<BoolExpr> constraints = new ArrayList<>();
      List<BoolExpr> emptyItems = new ArrayList<>();
      for (int i = 0; i < comprehensionUnrollLimit; i++) {
        Expr<?> entry = ctx.mkNth(seq, ctx.mkInt(i));
        BoolExpr inBounds = ctx.mkLt(ctx.mkInt(i), length);
        BoolExpr valid =
            isMap ? ctx.mkAnd(inBounds, (BoolExpr) ctx.mkSelect(presence, entry)) : inBounds;
        Expr<?> item = isMap ? ctx.mkSelect(values, entry) : entry;
        constraints.add(ctx.mkImplies(valid, constrainHoldsEmpty(item, itemType)));
        emptyItems.add(ctx.mkAnd(valid, typeSystem.holdsEmptyMessage(item)));
      }
      BoolExpr hasEmptyItem = CelZ3Exprs.mkOrFlattened(ctx, emptyItems);
      constraints.add(ctx.mkEq(typeSystem.holdsEmptyMessage(val), hasEmptyItem));
      return ctx.mkImplies(
          isMap ? typeSystem.isMap(val) : typeSystem.isList(val),
          CelZ3Exprs.mkAndFlattened(ctx, constraints));
    }
    return CelZ3Exprs.mkAndFlattened(ctx, typeSystem.linkEmptyMessage(val));
  }

  boolean hasEmptyLeafInModel(Model model, Expr<?> val, CelType type) {
    if (type instanceof OptionalType) {
      Expr<?> optRef = typeSystem.getOptionalRef(val);
      return CelZ3TranslationContext.holds(model, typeSystem.isOptional(val))
          && CelZ3TranslationContext.holds(model, typeSystem.optHasValue(optRef))
          && hasEmptyLeafInModel(
              model, typeSystem.getOptionalValue(optRef), type.parameters().get(0));
    }
    if (type instanceof ListType || type instanceof MapType) {
      boolean isMap = type instanceof MapType;
      CelType itemType = isMap ? ((MapType) type).valueType() : ((ListType) type).elemType();
      Expr<?> ref = isMap ? typeSystem.getMapRef(val) : typeSystem.getListRef(val);
      SeqExpr<?> seq = isMap ? typeSystem.getMapKeys(ref) : typeSystem.getSeq(ref);
      int len =
          ((IntNum) model.evaluate(ctx.mkLength(seq), /* completion= */ true))
              .getBigInteger()
              .min(BigInteger.valueOf(comprehensionUnrollLimit))
              .max(BigInteger.ZERO)
              .intValue();
      ArrayExpr values = isMap ? (ArrayExpr) typeSystem.getMapValues(ref) : null;
      return IntStream.range(0, len)
          .anyMatch(i -> {
            Expr<?> entry = ctx.mkNth(seq, ctx.mkInt(i));
            Expr<?> item = isMap ? ctx.mkSelect(values, entry) : entry;
            return hasEmptyLeafInModel(model, item, itemType);
          });
    }
    return CelZ3TranslationContext.holds(model, typeSystem.isEmptyMessage(val));
  }

  private BoolExpr truncatedWithin(Expr<?> elem, Expr<?> container) {
    return ctx.mkImplies(
        typeSystem.hasTruncatedTypeConstraint(elem),
        typeSystem.hasTruncatedTypeConstraint(container));
  }

  private void addTruncationConstraint(
      List<BoolExpr> constraints,
      Expr<?> val,
      Expr length,
      BoolExpr guard,
      boolean track,
      List<BoolExpr> outTruncated) {
    if (track) {
      BoolExpr truncated =
          CelZ3Exprs.mkAndFlattened(
              ctx, guard, ctx.mkGt(length, ctx.mkInt(comprehensionUnrollLimit)));
      outTruncated.add(truncated);
      constraints.add(ctx.mkImplies(truncated, typeSystem.hasTruncatedTypeConstraint(val)));
    }
  }

  private void deferContainer(
      BoolExpr containerGuard,
      Expr<?> val,
      CelType type,
      boolean boundTimes,
      List<BoolExpr> outTruncated) {
    BoolExpr nestedTruncated = (BoolExpr) ctx.mkFreshConst("!nested_truncated", ctx.getBoolSort());
    outTruncated.add(nestedTruncated);
    pendingContainers.add(
        new PendingContainer(containerGuard, val, type, boundTimes, nestedTruncated));
  }

  private static boolean hasTypeConstraint(CelType type) {
    return CelZ3OperatorTranslator.isStaticallyKnown(type) || type.equals(SimpleType.ANY);
  }

  private BoolExpr listElementConstraints(
      Expr<?> val,
      SeqExpr seq,
      Expr length,
      CelType elemType,
      boolean boundTimes,
      BoolExpr guard,
      List<BoolExpr> outTruncated) {
    // Constrain list elements using bounded unrolling up to comprehensionUnrollLimit rather than
    // Z3 forall quantifiers to prevent MBQI quantifier instantiation loops.
    List<BoolExpr> constraints = new ArrayList<>();
    for (int i = 0; i < comprehensionUnrollLimit; i++) {
      IntExpr idx = ctx.mkInt(i);
      Expr elem = ctx.mkNth(seq, idx);
      BoolExpr validIndex = ctx.mkLt(idx, length);
      constraints.add(ctx.mkImplies(validIndex, ctx.mkNot(typeSystem.isErrorOrUnknown(elem))));
      BoolExpr elemConstraint =
          createTypeConstraintForType(
              elem,
              elemType,
              boundTimes,
              CelZ3Exprs.mkAndFlattened(ctx, guard, validIndex),
              /* deferElements= */ true,
              outTruncated);
      constraints.add(ctx.mkImplies(validIndex, elemConstraint));
      if (holdsContainer(elemType)) {
        constraints.add(ctx.mkImplies(validIndex, truncatedWithin(elem, val)));
      }
    }
    return CelZ3Exprs.mkAndFlattened(ctx, constraints);
  }

  private BoolExpr mapEntryConstraints(
      Expr<?> val,
      Expr<?> mapRef,
      SeqExpr seq,
      Expr length,
      MapType mapType,
      boolean boundTimes,
      BoolExpr guard,
      List<BoolExpr> outTruncated) {
    CelType keyType = mapType.keyType();
    CelType valType = mapType.valueType();
    ArrayExpr mapValues = (ArrayExpr) typeSystem.getMapValues(mapRef);
    ArrayExpr mapPresence = (ArrayExpr) typeSystem.getMapPresence(mapRef);
    List<BoolExpr> constraints = new ArrayList<>();
    constraints.add(typeSystem.getBoundedMapBijection(mapRef, comprehensionUnrollLimit));
    for (int i = 0; i < comprehensionUnrollLimit; i++) {
      IntExpr idx = ctx.mkInt(i);
      Expr key = ctx.mkNth(seq, idx);
      BoolExpr validIndex = ctx.mkLt(idx, length);
      BoolExpr entryGuard = CelZ3Exprs.mkAndFlattened(ctx, guard, validIndex);
      constraints.add(
          ctx.mkImplies(
              validIndex,
              ctx.mkAnd(typeSystem.isPrimitiveKey(key), ctx.mkNot(typeSystem.isError(key)))));
      constraints.add(
          ctx.mkImplies(
              validIndex,
              createTypeConstraintForType(
                  key, keyType, boundTimes, entryGuard, /* deferElements= */ true, outTruncated)));

      BoolExpr presence = (BoolExpr) ctx.mkSelect(mapPresence, key);
      BoolExpr validEntry = ctx.mkAnd(validIndex, presence);
      Expr mapVal = ctx.mkSelect(mapValues, key);
      constraints.add(ctx.mkImplies(validEntry, ctx.mkNot(typeSystem.isErrorOrUnknown(mapVal))));
      constraints.add(
          ctx.mkImplies(
              validEntry,
              createTypeConstraintForType(
                  mapVal,
                  valType,
                  boundTimes,
                  CelZ3Exprs.mkAndFlattened(ctx, guard, validEntry),
                  /* deferElements= */ true,
                  outTruncated)));
      if (holdsContainer(valType)) {
        constraints.add(ctx.mkImplies(validEntry, truncatedWithin(mapVal, val)));
      }
    }
    return CelZ3Exprs.mkAndFlattened(ctx, constraints);
  }

  ImmutableList<BoolExpr> defineDeepContainersContradictedBy(Model model) {
    if (pendingContainers.isEmpty()) {
      return ImmutableList.of();
    }
    ImmutableList.Builder<BoolExpr> definitions = ImmutableList.builder();
    List<PendingContainer> snapshot = new ArrayList<>(pendingContainers);
    pendingContainers.clear();
    for (PendingContainer pending : snapshot) {
      if (!CelZ3TranslationContext.holds(model, pending.guard)) {
        pendingContainers.add(pending);
        continue;
      }
      boolean isMap = pending.type instanceof MapType;
      Expr<?> ref = isMap ? typeSystem.getMapRef(pending.val) : typeSystem.getListRef(pending.val);
      SeqExpr seq = isMap ? typeSystem.getMapKeys(ref) : typeSystem.getSeq(ref);
      Expr length = ctx.mkLength(seq);
      if (CelZ3TranslationContext.holds(model, ctx.mkEq(length, ctx.mkInt(0)))) {
        pendingContainers.add(pending);
        continue;
      }
      List<BoolExpr> childTruncated = new ArrayList<>();
      BoolExpr body =
          isMap
              ? mapEntryConstraints(
                  pending.val,
                  ref,
                  seq,
                  length,
                  (MapType) pending.type,
                  pending.boundTimes,
                  pending.guard,
                  childTruncated)
              : listElementConstraints(
                  pending.val,
                  seq,
                  length,
                  ((ListType) pending.type).elemType(),
                  pending.boundTimes,
                  pending.guard,
                  childTruncated);
      definitions
          .add(ctx.mkImplies(pending.guard, body))
          .add(ctx.mkEq(pending.nestedTruncated, CelZ3Exprs.mkOrFlattened(ctx, childTruncated)));
    }
    return definitions.build();
  }

  CelZ3TypeConstraintGenerator(
      Context ctx, CelZ3TypeSystem typeSystem, int comprehensionUnrollLimit) {
    this.ctx = ctx;
    this.typeSystem = typeSystem;
    this.comprehensionUnrollLimit = comprehensionUnrollLimit;
    this.truncatedConditions = new ArrayList<>();
    this.pendingContainers = new ArrayList<>();
  }
}
