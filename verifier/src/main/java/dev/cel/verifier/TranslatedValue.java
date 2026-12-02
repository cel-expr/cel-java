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

import com.google.auto.value.AutoValue;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.ast.CelConstant;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.ast.CelExpr.ExprKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.SimpleType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** Encapsulates a Z3 expression and its corresponding CEL AST node. */
@AutoValue
abstract class TranslatedValue {
  abstract Expr<?> z3Expr();

  abstract Optional<CelExpr> celExpr();

  abstract CelZ3TypeSystem typeSystem();

  abstract BoolExpr isApproximate();

  /**
   * Holds when this value may contain a container entry whose conversion to its static type wasn't
   * verified.
   */
  abstract BoolExpr mayHaveUnverifiedEntry();

  /** Safely checks if this is a specific literal type */
  boolean isLiteral(ExprKind.Kind kind) {
    return celExpr().map(node -> node.exprKind().getKind() == kind).orElse(false);
  }

  static boolean isContainerLiteral(CelExpr expr) {
    return expr.getKind() == ExprKind.Kind.LIST || expr.getKind() == ExprKind.Kind.MAP;
  }

  /** The checked type of the AST node, or dyn when missing or entries may be unverified. */
  CelType staticType(CelAbstractSyntaxTree ast) {
    return mayHaveUnverifiedEntry().isFalse()
        ? celExpr().map(node -> ast.getTypeOrThrow(node.id())).orElse(SimpleType.DYN)
        : SimpleType.DYN;
  }

  /** Safely extracts a list element AST if it exists */
  Optional<CelExpr> listElementAt(int index) {
    return celExpr()
        .filter(node -> node.exprKind().getKind() == ExprKind.Kind.LIST)
        .filter(node -> index < node.list().elements().size())
        .map(node -> node.list().elements().get(index));
  }

  boolean isNumericConstant() {
    return celExpr()
        .filter(node -> node.exprKind().getKind() == ExprKind.Kind.CONSTANT)
        .map(node -> node.constant().getKind())
        .map(
            kind ->
                kind == CelConstant.Kind.INT64_VALUE
                    || kind == CelConstant.Kind.UINT64_VALUE
                    || kind == CelConstant.Kind.DOUBLE_VALUE)
        .orElse(false);
  }

  BoolExpr isZ3Bool() {
    return typeSystem().isBool(z3Expr());
  }

  Expr<?> unwrapZ3Bool() {
    return typeSystem().unwrapBool(z3Expr());
  }

  BoolExpr isZ3Error() {
    return typeSystem().isError(z3Expr());
  }

  BoolExpr isZ3Unknown() {
    return typeSystem().isUnknown(z3Expr());
  }

  static TranslatedValue create(
      Expr<?> z3Expr, CelExpr celExpr, CelZ3TypeSystem typeSystem, BoolExpr isApproximate) {
    return create(z3Expr, Optional.of(celExpr), typeSystem, isApproximate);
  }

  static TranslatedValue create(
      Expr<?> z3Expr,
      Optional<CelExpr> celExpr,
      CelZ3TypeSystem typeSystem,
      BoolExpr isApproximate) {
    return new AutoValue_TranslatedValue(
        z3Expr, celExpr, typeSystem, isApproximate, typeSystem.ctx().mkFalse());
  }

  static TranslatedValue create(
      Expr<?> z3Expr, CelZ3TypeSystem typeSystem, BoolExpr isApproximate) {
    return create(z3Expr, Optional.empty(), typeSystem, isApproximate);
  }

  TranslatedValue withZ3Expr(Expr<?> z3Expr, CelExpr celExpr) {
    return withZ3Expr(z3Expr, Optional.of(celExpr));
  }

  TranslatedValue withZ3Expr(Expr<?> z3Expr, Optional<CelExpr> celExpr) {
    return new AutoValue_TranslatedValue(
        z3Expr, celExpr, typeSystem(), isApproximate(), mayHaveUnverifiedEntry());
  }

  TranslatedValue withMayHaveUnverifiedEntry(BoolExpr mayHaveUnverifiedEntry) {
    return new AutoValue_TranslatedValue(
        z3Expr(), celExpr(), typeSystem(), isApproximate(), mayHaveUnverifiedEntry);
  }

  /**
   * Applies strict CEL evaluation semantics.
   *
   * <p>If any argument is an Exact Error, the result safely short-circuits to Error.
   *
   * <p>If any argument is an Exact Unknown (and no Errors exist), it safely short-circuits to
   * Unknown.
   *
   * <p>Otherwise, it computes whether the final result is tainted by any approximate values.
   */
  static TranslatedValue propagateStrict(
      Context ctx,
      CelZ3TypeSystem ts,
      String opName,
      Expr<?> baseResult,
      Collection<TranslatedValue> args) {
    return propagateStrict(ctx, ts, opName, baseResult, Optional.empty(), ctx.mkFalse(), args);
  }

  static TranslatedValue propagateStrict(
      Context ctx, CelZ3TypeSystem ts, String opName, Expr<?> baseResult, TranslatedValue... args) {
    return propagateStrict(
        ctx, ts, opName, baseResult, Optional.empty(), ctx.mkFalse(), Arrays.asList(args));
  }

  static TranslatedValue propagateStrict(
      Context ctx,
      CelZ3TypeSystem ts,
      Expr<?> baseResult,
      CelExpr celExpr,
      Collection<TranslatedValue> args) {
    return propagateStrict(ctx, ts, baseResult, celExpr, /* baseTaint= */ ctx.mkFalse(), args);
  }

  static TranslatedValue propagateStrict(
      Context ctx,
      CelZ3TypeSystem ts,
      Expr<?> baseResult,
      CelExpr celExpr,
      BoolExpr baseTaint,
      Collection<TranslatedValue> args) {
    return propagateStrict(
        ctx, ts, extractOpName(celExpr), baseResult, Optional.of(celExpr), baseTaint, args);
  }

  static TranslatedValue propagateStrict(
      Context ctx,
      CelZ3TypeSystem ts,
      String opName,
      Expr<?> baseResult,
      Optional<CelExpr> celExpr,
      BoolExpr baseTaint,
      Collection<TranslatedValue> args) {
    List<BoolExpr> exactErrors = new ArrayList<>();
    List<BoolExpr> exactUnknowns = new ArrayList<>();
    List<BoolExpr> unknowns = new ArrayList<>();
    List<BoolExpr> taints = new ArrayList<>();
    taints.add(baseTaint);
    List<BoolExpr> unverifieds = new ArrayList<>();
    List<Expr<?>> nonConstZ3Args = new ArrayList<>();
    List<Expr<?>> allZ3Args = new ArrayList<>(args.size());

    for (TranslatedValue arg : args) {
      Expr<?> z3Expr = arg.z3Expr();
      BoolExpr isApprox = arg.isApproximate();
      allZ3Args.add(z3Expr);
      taints.add(isApprox);
      if (arg.isLiteral(ExprKind.Kind.CONSTANT)) {
        continue;
      }
      unverifieds.add(arg.mayHaveUnverifiedEntry());
      nonConstZ3Args.add(z3Expr);

      BoolExpr isError = ts.isError(z3Expr);
      BoolExpr isUnknown = ts.isUnknown(z3Expr);
      BoolExpr isExact = CelZ3Exprs.mkNotFlattened(ctx, isApprox);

      unknowns.add(isUnknown);
      exactErrors.add(CelZ3Exprs.mkAndFlattened(ctx, isError, isExact));
      exactUnknowns.add(CelZ3Exprs.mkAndFlattened(ctx, isUnknown, isExact));
    }

    BoolExpr anyTaint = CelZ3Exprs.mkOrFlattened(ctx, taints);
    if (nonConstZ3Args.isEmpty()) {
      return create(baseResult, celExpr, ts, anyTaint);
    }

    Expr<?> finalResult =
        ts.propagateErrorAndUnknown(opName, baseResult, nonConstZ3Args, allZ3Args);

    BoolExpr hasExactError = CelZ3Exprs.mkOrFlattened(ctx, exactErrors);
    BoolExpr hasExactUnknown = CelZ3Exprs.mkOrFlattened(ctx, exactUnknowns);
    BoolExpr hasUnknown = CelZ3Exprs.mkOrFlattened(ctx, unknowns);

    BoolExpr isSafe =
        CelZ3Exprs.mkOrFlattened(
            ctx,
            hasExactUnknown,
            CelZ3Exprs.mkAndFlattened(
                ctx, hasExactError, CelZ3Exprs.mkNotFlattened(ctx, hasUnknown)),
            CelZ3Exprs.mkNotFlattened(ctx, anyTaint));

    return create(finalResult, celExpr, ts, CelZ3Exprs.mkNotFlattened(ctx, isSafe))
        .withMayHaveUnverifiedEntry(CelZ3Exprs.mkOrFlattened(ctx, unverifieds));
  }

  /**
   * Names the operation performed by {@code expr} for parameterized unknowns. The name encodes the
   * expression's shape so that EUF does not equate unknowns produced by different expressions over
   * the same arguments.
   */
  private static String extractOpName(CelExpr expr) {
    switch (expr.exprKind().getKind()) {
      case SELECT:
        return "select_" + expr.select().field() + "_" + expr.select().testOnly();
      case CALL: // e.?f
        return "optional_select_" + expr.call().args().get(1).constant().stringValue();
      case STRUCT:
        StringBuilder structSb = new StringBuilder("struct_").append(expr.struct().messageName());
        for (CelExpr.CelStruct.Entry entry : expr.struct().entries()) {
          structSb.append('_').append(entry.fieldKey()).append(':').append(entry.optionalEntry());
        }
        return structSb.toString();
      case MAP:
        StringBuilder mapSb = new StringBuilder("MAP");
        for (CelExpr.CelMap.Entry entry : expr.map().entries()) {
          mapSb.append('_').append(entry.optionalEntry());
        }
        return mapSb.toString();
      case LIST:
        return "LIST_" + expr.list().optionalIndices();
      default:
        throw new IllegalArgumentException(
            "Unexpected expression kind: " + expr.exprKind().getKind());
    }
  }

  /**
   * Returns a new TranslatedValue with an additional approximation condition OR'd into the
   * approximation flag.
   */
  TranslatedValue withApproximation(BoolExpr approxCondition) {
    return new AutoValue_TranslatedValue(
        z3Expr(),
        celExpr(),
        typeSystem(),
        CelZ3Exprs.mkOrFlattened(typeSystem().ctx(), isApproximate(), approxCondition),
        mayHaveUnverifiedEntry());
  }
}

