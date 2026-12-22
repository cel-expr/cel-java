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
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.ast.CelExpr.ExprKind;
import dev.cel.common.ast.CelReference;
import dev.cel.common.types.CelType;
import dev.cel.common.types.OptionalType;
import java.util.List;
import java.util.Optional;

/** Optionals, which are equal when both are empty or both hold CEL-equal values. */
final class OptionalValueModel implements ValueModel {
  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final CelZ3TranslationContext context;

  @Override
  public boolean hasKind(CelType type) {
    return type instanceof OptionalType;
  }

  @Override
  public BoolExpr is(Expr<?> value) {
    return typeSystem.isOptional(value);
  }

  @Override
  public BoolExpr equal(
      TranslatedValue a,
      TranslatedValue b,
      CelAbstractSyntaxTree ast,
      List<BoolExpr> taints,
      CelZ3Equality equality) {
    Expr<?> ref0 = typeSystem.getOptionalRef(a.z3Expr());
    Expr<?> ref1 = typeSystem.getOptionalRef(b.z3Expr());
    BoolExpr hasValue0 = typeSystem.optHasValue(ref0);
    BoolExpr hasValue1 = typeSystem.optHasValue(ref1);
    TranslatedValue valueEquality =
        equality.translate(
            value(a, ref0, ast),
            value(b, ref1, ast),
            ast,
            /* isEquals= */ true,
            /* shallow= */ false);
    taints.add(
        ctx.mkAnd(
            ctx.mkAnd(is(a.z3Expr()), is(b.z3Expr())),
            hasValue0,
            hasValue1,
            valueEquality.isApproximate()));
    return ctx.mkAnd(
        ctx.mkEq(hasValue0, hasValue1),
        ctx.mkImplies(hasValue0, typeSystem.isTrue(valueEquality.z3Expr())));
  }

  // opt's value, typed by its argument if opt is an `optional.of` call.
  private TranslatedValue value(TranslatedValue opt, Expr<?> ref, CelAbstractSyntaxTree ast) {
    Optional<CelExpr> arg =
        opt.celExpr()
            .filter(e ->
                ast.getReference(e.id())
                    .map(CelReference::overloadIds)
                    .equals(Optional.of(ImmutableList.of("optional_of"))))
            .map(e -> e.call().args().get(0));
    // A variable keeps its own term, so its declared type is still trusted.
    Expr<?> value =
        arg.filter(e -> e.getKind() == ExprKind.Kind.IDENT)
            .flatMap(e -> context.lookupSymbol(e.ident().name()))
            .<Expr<?>>map(TranslatedValue::z3Expr)
            .orElseGet(() -> typeSystem.getOptionalValue(ref));
    return TranslatedValue.create(value, arg, typeSystem, /* isApproximate= */ ctx.mkFalse())
        .withMayHaveUnverifiedEntry(opt.mayHaveUnverifiedEntry());
  }

  OptionalValueModel(CelZ3TranslationContext context) {
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.context = context;
  }
}
