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
import com.microsoft.z3.SeqExpr;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.ast.CelExpr.ExprKind;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.SimpleType;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Maps, which compare by their keys and the values at them. */
@SuppressWarnings({"unchecked", "rawtypes"}) // Z3 Java API uses raw types.
final class MapValueModel implements ValueModel {
  static final MapType DYN_MAP = MapType.create(SimpleType.DYN, SimpleType.DYN);

  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final CelZ3TranslationContext context;

  @Override
  public boolean hasKind(CelType type) {
    return type.kind() == CelKind.MAP;
  }

  @Override
  public BoolExpr is(Expr<?> value) {
    return typeSystem.isMap(value);
  }

  @Override
  public BoolExpr equal(
      TranslatedValue a,
      TranslatedValue b,
      CelAbstractSyntaxTree ast,
      List<BoolExpr> taints,
      CelZ3Equality equality) {
    CelType typeA = a.staticType(ast);
    return CelZ3Equality.isExact(typeA, b.staticType(ast))
            && hasScalarValues((MapType) typeA)
            && (a.isLiteral(ExprKind.Kind.MAP) || b.isLiteral(ExprKind.Kind.MAP))
        ? equalAtLiteralKeys(a, b, taints, equality)
        : unrolledEqual(a, b, ast, taints, equality);
  }

  private static boolean hasScalarValues(MapType type) {
    CelKind valueKind = type.valueType().kind();
    return valueKind != CelKind.LIST && valueKind != CelKind.MAP;
  }

  // Unrolled over a map literal's keys, or else a's up to the unroll limit: the other map has as
  // many keys, and an equal key and value for each.
  private BoolExpr unrolledEqual(
      TranslatedValue a,
      TranslatedValue b,
      CelAbstractSyntaxTree ast,
      List<BoolExpr> taints,
      CelZ3Equality equality) {
    boolean isLiteral = a.isLiteral(ExprKind.Kind.MAP) || b.isLiteral(ExprKind.Kind.MAP);
    // Prefer a literal whose values are list or map literals, which compare element-wise.
    boolean isMapA =
        !b.isLiteral(ExprKind.Kind.MAP)
            || (a.isLiteral(ExprKind.Kind.MAP)
                && b.celExpr().get().map().entries().stream()
                    .noneMatch(e -> TranslatedValue.isContainerLiteral(e.value())));
    TranslatedValue map = isMapA ? a : b;
    TranslatedValue otherMap = isMapA ? b : a;
    Expr<?> other = otherMap.z3Expr();
    BoolExpr isOtherMap = typeSystem.isMap(other);
    Expr<?> mapRef = typeSystem.getMapRef(map.z3Expr());
    SeqExpr<?> keys = typeSystem.getMapKeys(mapRef);
    ArrayExpr values = (ArrayExpr) typeSystem.getMapValues(mapRef);
    IntExpr length = ctx.mkLength(keys);
    Expr<?> otherRef = typeSystem.getMapRef(other);
    SeqExpr<?> otherKeys = typeSystem.getMapKeys(otherRef);

    List<BoolExpr> equalities = new ArrayList<>();
    equalities.add(ctx.mkEq(length, ctx.mkLength(otherKeys)));
    ImmutableList<CelExpr.CelMap.Entry> entries =
        isLiteral ? map.celExpr().get().map().entries() : ImmutableList.of();
    // The keys are in entry order unless an optional entry is absent (repeated keys are errors).
    boolean inEntryOrder =
        isLiteral && entries.stream().noneMatch(CelExpr.CelMap.Entry::optionalEntry);
    int size = isLiteral ? entries.size() : context.comprehensionUnrollLimit();
    if (!isLiteral) {
      equalities.add(equality.approximatePastUnrollLimit(length, map.z3Expr(), other, taints));
      // A map that isn't a literal or of a declared map type isn't otherwise known to be
      // well-formed (distinct keys matching its presence, valid keys and values).
      for (TranslatedValue operand : ImmutableList.of(a, b)) {
        if (!(context.guaranteedType(operand, ast) instanceof MapType)) {
          context.addConstraint(
              ctx.mkImplies(
                  typeSystem.isMap(operand.z3Expr()),
                  context
                      .typeConstraintGenerator()
                      .createTypeConstraintForType(operand.z3Expr(), DYN_MAP)));
        }
      }
    } else {
      taints.add(equality.truncatedFieldRuleTaint(a, b, entries.size()));
    }
    for (int i = 0; i < size; i++) {
      BoolExpr inBounds = ctx.mkLt(ctx.mkInt(i), length);
      Expr<?> key = ctx.mkNth(keys, ctx.mkInt(i)).simplify();
      ImmutableList<CelZ3TypeSystem.EqualKey> equalKeys = typeSystem.equalKeys(key);
      BoolExpr hasKey = typeSystem.hasEqualKey(other, equalKeys);
      Expr<?> otherValue = typeSystem.valueAtEqualKey(other, equalKeys);
      context.constrainValidValue(ctx.mkAnd(isOtherMap, inBounds, hasKey), otherValue);
      TranslatedValue valueEquality =
          equality.translate(
              TranslatedValue.create(
                  ctx.mkSelect(values, key),
                  inEntryOrder ? Optional.of(entries.get(i).value()) : Optional.empty(),
                  typeSystem,
                  map.isApproximate()),
              TranslatedValue.create(otherValue, typeSystem, otherMap.isApproximate()),
              ast,
              /* isEquals= */ true,
              /* shallow= */ !isLiteral);
      taints.add(ctx.mkAnd(inBounds, valueEquality.isApproximate()));
      equalities.add(
          ctx.mkImplies(inBounds, ctx.mkAnd(hasKey, typeSystem.isTrue(valueEquality.z3Expr()))));
    }
    if (isLiteral) {
      // The other map's keys are exactly the present ones, so each equals a literal key: as many
      // as the literal's, which are all present.
      ArrayExpr presence = ctx.mkConstArray(typeSystem.celValueSort(), ctx.mkFalse());
      for (int j = 0; j < entries.size(); j++) {
        Expr<?> otherKey = ctx.mkNth(otherKeys, ctx.mkInt(j));
        presence =
            (ArrayExpr)
                ctx.mkITE(
                    ctx.mkLt(ctx.mkInt(j), length),
                    ctx.mkStore(presence, otherKey, ctx.mkTrue()),
                    presence);
      }
      equalities.add(ctx.mkEq(typeSystem.getMapPresence(otherRef), presence));
    }
    return CelZ3Exprs.mkAndFlattened(ctx, equalities);
  }

  // Maps whose keys and values compare by their terms are equal when they have the same keys, and
  // the same values at the literal's keys (performance only).
  private BoolExpr equalAtLiteralKeys(
      TranslatedValue a, TranslatedValue b, List<BoolExpr> taints, CelZ3Equality equality) {
    boolean isLiteralA = a.isLiteral(ExprKind.Kind.MAP);
    Expr<?> literalRef = typeSystem.getMapRef((isLiteralA ? a : b).z3Expr());
    Expr<?> otherRef = typeSystem.getMapRef((isLiteralA ? b : a).z3Expr());
    SeqExpr<?> keys = typeSystem.getMapKeys(literalRef);
    ArrayExpr values = (ArrayExpr) typeSystem.getMapValues(literalRef);
    ArrayExpr otherValues = (ArrayExpr) typeSystem.getMapValues(otherRef);
    List<BoolExpr> equalities = new ArrayList<>();
    // Same size and same keys. Past the unroll limit, a map's presence isn't tied to its keys, so
    // matching presence alone doesn't rule out extra keys (e.g. a 6-key map equal to {'a': 1}).
    equalities.add(ctx.mkEq(ctx.mkLength(keys), ctx.mkLength(typeSystem.getMapKeys(otherRef))));
    equalities.add(
        ctx.mkEq(typeSystem.getMapPresence(literalRef), typeSystem.getMapPresence(otherRef)));
    int size = (isLiteralA ? a : b).celExpr().get().map().entries().size();
    taints.add(equality.truncatedFieldRuleTaint(a, b, size));
    for (int i = 0; i < size; i++) {
      Expr<?> key = ctx.mkNth(keys, ctx.mkInt(i));
      equalities.add(
          ctx.mkImplies(
              ctx.mkLt(ctx.mkInt(i), ctx.mkLength(keys)),
              typeSystem.getStructuralEquality(
                  ctx.mkSelect(values, key), ctx.mkSelect(otherValues, key))));
    }
    return CelZ3Exprs.mkAndFlattened(ctx, equalities);
  }

  MapValueModel(CelZ3TranslationContext context) {
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.context = context;
  }
}
