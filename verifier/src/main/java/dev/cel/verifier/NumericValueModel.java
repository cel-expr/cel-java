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

import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import com.microsoft.z3.FPExpr;
import com.microsoft.z3.IntExpr;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.ast.CelConstant;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.NullableType;
import java.util.List;
import java.util.Optional;

/** Ints, uints and doubles, which compare numerically across kinds. */
final class NumericValueModel implements ValueModel {
  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final CelZ3TranslationContext context;

  /** Excludes wrappers, whose kind is their value's but which may also be null. */
  @Override
  public boolean hasKind(CelType type) {
    CelKind kind = type.kind();
    return !(type instanceof NullableType)
        && (kind == CelKind.INT || kind == CelKind.UINT || kind == CelKind.DOUBLE);
  }

  @Override
  public BoolExpr is(Expr<?> value) {
    return ctx.mkOr(typeSystem.isInt(value), typeSystem.isUint(value), typeSystem.isDouble(value));
  }

  @Override
  public BoolExpr equal(
      TranslatedValue a,
      TranslatedValue b,
      CelAbstractSyntaxTree ast,
      List<BoolExpr> taints,
      CelZ3Equality equality) {
    return equal(a, b, ast, taints, equality, /* approximateIntDouble= */ false);
  }

  /** Like {@code equal}, but ints and doubles compare approximately if approximateIntDouble. */
  BoolExpr equal(
      TranslatedValue a,
      TranslatedValue b,
      CelAbstractSyntaxTree ast,
      List<BoolExpr> taints,
      CelZ3Equality equality,
      boolean approximateIntDouble) {
    if (a.isNumericConstant()) {
      return equalWithConstant(b.z3Expr(), a.celExpr().get().constant(), b.staticType(ast));
    } else if (b.isNumericConstant()) {
      return equalWithConstant(a.z3Expr(), b.celExpr().get().constant(), a.staticType(ast));
    }
    CelType type0 = a.staticType(ast);
    if (CelZ3OperatorTranslator.isStaticallyKnown(type0)
        && type0.kind() == b.staticType(ast).kind()) {
      return equalSameKind(a.z3Expr(), type0, b.z3Expr());
    }
    return equalDynamic(a.z3Expr(), b.z3Expr(), taints, equality, approximateIntDouble);
  }

  private BoolExpr equalWithConstant(Expr<?> symVal, CelConstant constant, CelType symType) {
    Optional<CelNumericBounds.IntRange> intRange = Optional.empty();
    Optional<CelNumericBounds.UintRange> uintRange = Optional.empty();
    double doubleVal;
    if (constant.getKind() == CelConstant.Kind.INT64_VALUE) {
      long vInt = constant.int64Value();
      intRange = Optional.of(CelNumericBounds.IntRange.of(vInt, vInt));
      if (vInt >= 0) {
        uintRange =
            Optional.of(CelNumericBounds.UintRange.of(Long.toString(vInt), Long.toString(vInt)));
      }
      doubleVal = (double) vInt;
    } else if (constant.getKind() == CelConstant.Kind.UINT64_VALUE) {
      long vUint = constant.uint64Value().longValue();
      if (vUint >= 0) {
        intRange = Optional.of(CelNumericBounds.IntRange.of(vUint, vUint));
      }
      String uStr = constant.uint64Value().toString();
      uintRange = Optional.of(CelNumericBounds.UintRange.of(uStr, uStr));
      doubleVal = constant.uint64Value().doubleValue();
    } else {
      doubleVal = constant.doubleValue();
      intRange = CelNumericBounds.getMatchingIntRange(doubleVal);
      uintRange = CelNumericBounds.getMatchingUintRange(doubleVal);
    }
    switch (symType.kind()) {
      case INT:
        return inIntRange(intRange, typeSystem.getInt(symVal));
      case UINT:
        return inUintRange(uintRange, typeSystem.getUint(symVal));
      case DOUBLE:
        return ctx.mkFPEq(typeSystem.getDouble(symVal), typeSystem.mkFpDouble(doubleVal));
      default:
        return (BoolExpr)
            CelZ3Exprs.SwitchBuilder.newBuilder(ctx)
                .addCase(typeSystem.isInt(symVal), inIntRange(intRange, typeSystem.getInt(symVal)))
                .addCase(
                    typeSystem.isUint(symVal), inUintRange(uintRange, typeSystem.getUint(symVal)))
                .addCase(
                    typeSystem.isDouble(symVal),
                    ctx.mkFPEq(typeSystem.getDouble(symVal), typeSystem.mkFpDouble(doubleVal)))
                .build(ctx.mkFalse());
    }
  }

  private BoolExpr inIntRange(Optional<CelNumericBounds.IntRange> range, IntExpr n) {
    return range
        .map(r -> ctx.mkAnd(ctx.mkGe(n, ctx.mkInt(r.min())), ctx.mkLe(n, ctx.mkInt(r.max()))))
        .orElseGet(ctx::mkFalse);
  }

  private BoolExpr inUintRange(Optional<CelNumericBounds.UintRange> range, IntExpr n) {
    return range
        .map(r -> ctx.mkAnd(ctx.mkGe(n, ctx.mkInt(r.min())), ctx.mkLe(n, ctx.mkInt(r.max()))))
        .orElseGet(ctx::mkFalse);
  }

  private BoolExpr equalSameKind(Expr<?> z3Expr0, CelType type0, Expr<?> z3Expr1) {
    switch (type0.kind()) {
      case INT:
        return ctx.mkEq(typeSystem.getInt(z3Expr0), typeSystem.getInt(z3Expr1));
      case UINT:
        return ctx.mkEq(typeSystem.getUint(z3Expr0), typeSystem.getUint(z3Expr1));
      case DOUBLE:
        return ctx.mkFPEq(typeSystem.getDouble(z3Expr0), typeSystem.getDouble(z3Expr1));
      default:
        return ctx.mkFalse();
    }
  }

  private BoolExpr equalDynamic(
      Expr<?> z3Expr0,
      Expr<?> z3Expr1,
      List<BoolExpr> taints,
      CelZ3Equality equality,
      boolean approximateIntDouble) {
    BoolExpr isIntOrUint0 = ctx.mkOr(typeSystem.isInt(z3Expr0), typeSystem.isUint(z3Expr0));
    BoolExpr isIntOrUint1 = ctx.mkOr(typeSystem.isInt(z3Expr1), typeSystem.isUint(z3Expr1));
    BoolExpr bothIntOrUint = ctx.mkAnd(isIntOrUint0, isIntOrUint1);
    IntExpr val0 = guardedInt(z3Expr0);
    IntExpr val1 = guardedInt(z3Expr1);
    BoolExpr bothDouble = ctx.mkAnd(typeSystem.isDouble(z3Expr0), typeSystem.isDouble(z3Expr1));
    BoolExpr isIntOrUintAndDouble = ctx.mkAnd(isIntOrUint0, typeSystem.isDouble(z3Expr1));
    BoolExpr isDoubleAndIntOrUint = ctx.mkAnd(typeSystem.isDouble(z3Expr0), isIntOrUint1);

    CelZ3Exprs.SwitchBuilder numericEquality =
        CelZ3Exprs.SwitchBuilder.newBuilder(ctx)
            .addCase(bothIntOrUint, ctx.mkEq(val0, val1))
            .addCase(
                bothDouble,
                ctx.mkFPEq(typeSystem.getDouble(z3Expr0), typeSystem.getDouble(z3Expr1)));
    if (approximateIntDouble) {
      return equality.approximateEqualityWhere(
          context.recordApproximation(
              "comparisons of ints with doubles read out of lists and maps",
              ctx.mkOr(isIntOrUintAndDouble, isDoubleAndIntOrUint)),
          z3Expr0,
          z3Expr1,
          /* exact= */ (BoolExpr) numericEquality.build(ctx.mkFalse()),
          taints);
    }
    return (BoolExpr)
        numericEquality
            .addCase(isIntOrUintAndDouble, typeSystem.intEqDouble(val0, guardedDouble(z3Expr1)))
            .addCase(isDoubleAndIntOrUint, typeSystem.intEqDouble(val1, guardedDouble(z3Expr0)))
            .build(ctx.mkFalse());
  }

  // An int or uint's value, else 0: reading a uint out of a double makes the OSS solver incomplete.
  private IntExpr guardedInt(Expr<?> z3Expr) {
    return (IntExpr)
        ctx.mkITE(
            typeSystem.isInt(z3Expr),
            typeSystem.getInt(z3Expr),
            ctx.mkITE(typeSystem.isUint(z3Expr), typeSystem.getUint(z3Expr), ctx.mkInt(0)));
  }

  // A double's value, else 0.0, which the int/double comparisons never need to define.
  private FPExpr guardedDouble(Expr<?> z3Expr) {
    return (FPExpr)
        ctx.mkITE(
            typeSystem.isDouble(z3Expr), typeSystem.getDouble(z3Expr), typeSystem.mkFpDouble(0.0));
  }

  NumericValueModel(CelZ3TranslationContext context) {
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.context = context;
  }
}
