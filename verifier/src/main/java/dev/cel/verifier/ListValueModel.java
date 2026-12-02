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
import com.microsoft.z3.IntExpr;
import com.microsoft.z3.SeqExpr;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.ast.CelExpr.ExprKind;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.ListType;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Lists, which compare element-wise. */
final class ListValueModel implements ValueModel {
  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final CelZ3TranslationContext context;

  @Override
  public boolean hasKind(CelType type) {
    return type.kind() == CelKind.LIST;
  }

  @Override
  public BoolExpr is(Expr<?> value) {
    return typeSystem.isList(value);
  }

  @Override
  public BoolExpr equal(
      TranslatedValue a,
      TranslatedValue b,
      CelAbstractSyntaxTree ast,
      List<BoolExpr> taints,
      CelZ3Equality equality) {
    boolean isLiteralA = isFixedLengthListLiteral(a);
    boolean isLiteralB = isFixedLengthListLiteral(b);
    boolean isLiteral = isLiteralA || isLiteralB;
    SeqExpr<?> seq0 = typeSystem.getSeq(typeSystem.getListRef(a.z3Expr()));
    SeqExpr<?> seq1 = typeSystem.getSeq(typeSystem.getListRef(b.z3Expr()));
    IntExpr length = ctx.mkLength(seq0);

    List<BoolExpr> equalities = new ArrayList<>();
    BoolExpr sameLength = ctx.mkEq(length, ctx.mkLength(seq1));
    equalities.add(sameLength);
    int size =
        isLiteral
            ? (isLiteralA ? a : b).celExpr().get().list().elements().size()
            : context.comprehensionUnrollLimit();
    if (!isLiteral) {
      equalities.add(equality.approximatePastUnrollLimit(length, a.z3Expr(), b.z3Expr(), taints));
    } else {
      taints.add(equality.truncatedFieldRuleTaint(a, b, size));
    }
    for (int i = 0; i < size; i++) {
      TranslatedValue elemA = element(a, seq0, i, isLiteralA, ast);
      TranslatedValue elemB = element(b, seq1, i, isLiteralB, ast);
      TranslatedValue elemEquality =
          equality.translate(elemA, elemB, ast, /* isEquals= */ true, /* shallow= */ !isLiteral);
      BoolExpr inBounds = ctx.mkLt(ctx.mkInt(i), length);
      equalities.add(ctx.mkImplies(inBounds, typeSystem.isTrue(elemEquality.z3Expr())));
      taints.add(
          CelZ3Exprs.mkAndFlattened(ctx, sameLength, inBounds, elemEquality.isApproximate()));
    }
    return CelZ3Exprs.mkAndFlattened(ctx, equalities);
  }

  /** A literal with optional elements has as many elements as are present, so no fixed length. */
  static boolean isFixedLengthListLiteral(TranslatedValue list) {
    return list.isLiteral(ExprKind.Kind.LIST)
        && list.celExpr().get().list().optionalIndices().isEmpty();
  }

  /** Element i of list, typed by the literal's element if list is a literal. */
  TranslatedValue element(
      TranslatedValue list, SeqExpr<?> seq, int i, boolean isLiteral, CelAbstractSyntaxTree ast) {
    Expr<?> elem = ctx.mkNth(seq, ctx.mkInt(i));
    // A literal's elements are already CEL values (performance only).
    if (!isLiteral) {
      BoolExpr inBounds = ctx.mkLt(ctx.mkInt(i), ctx.mkLength(seq));
      BoolExpr validElement = ctx.mkAnd(typeSystem.isList(list.z3Expr()), inBounds);
      context.constrainValidValue(validElement, elem);
      CelType listType = context.guaranteedType(list, ast);
      // Type constraints are only unrolled up to the limit.
      if (i >= context.comprehensionUnrollLimit() && listType instanceof ListType) {
        context.addConstraint(
            ctx.mkImplies(
                validElement,
                context
                    .typeConstraintGenerator()
                    .createTypeConstraintForType(
                        elem, ((ListType) listType).elemType(), validElement)));
      }
    }
    return list.withZ3Expr(elem, isLiteral ? list.listElementAt(i) : Optional.empty());
  }

  ListValueModel(CelZ3TranslationContext context) {
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.context = context;
  }
}
