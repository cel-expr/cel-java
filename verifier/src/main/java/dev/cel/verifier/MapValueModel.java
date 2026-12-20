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
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.ast.CelExpr;
import dev.cel.common.ast.CelExpr.ExprKind;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.SimpleType;
import dev.cel.verifier.CelZ3TranslationContext.MapLiteralEntry;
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
    ArrayExpr values = (ArrayExpr) typeSystem.getMapValues(mapRef);
    IntExpr length = typeSystem.getMapLen(mapRef);
    Expr<?> otherRef = typeSystem.getMapRef(other);

    List<BoolExpr> equalities = new ArrayList<>();
    BoolExpr sameSize = ctx.mkEq(length, typeSystem.getMapLen(otherRef));
    equalities.add(sameSize);
    ImmutableList<CelExpr.CelMap.Entry> entries =
        isLiteral ? map.celExpr().get().map().entries() : ImmutableList.of();
    ImmutableList<MapLiteralEntry> literalEntries =
        isLiteral ? context.mapLiteralEntries(map.celExpr().get()) : ImmutableList.of();
    int size = isLiteral ? entries.size() : context.comprehensionUnrollLimit();
    if (!isLiteral) {
      equalities.add(equality.approximatePastUnrollLimit(length, map.z3Expr(), other, taints));
      // A map that isn't a literal or of a declared map type isn't otherwise known to be
      // well-formed (distinct keys matching its presence, valid keys and values).
      for (TranslatedValue operand : ImmutableList.of(a, b)) {
        if (!(context.guaranteedType(operand, ast) instanceof MapType)) {
          BoolExpr isMap = typeSystem.isMap(operand.z3Expr());
          context.addConstraint(
              ctx.mkImplies(
                  isMap,
                  context
                      .typeConstraintGenerator()
                      .createTypeConstraintForType(operand.z3Expr(), DYN_MAP, isMap)));
        }
      }
    } else {
      taints.add(equality.truncatedFieldRuleTaint(a, b, entries.size()));
      typeSystem.requireMapKeys(other, entries.size());
    }
    for (int i = 0; i < size; i++) {
      BoolExpr inBounds;
      Expr<?> key;
      Expr<?> mapValue;
      Optional<CelExpr> mapValueExpr;
      if (isLiteral) {
        MapLiteralEntry entry = literalEntries.get(i);
        inBounds = entry.present();
        key = entry.key();
        mapValue = entry.value();
        mapValueExpr =
            entries.get(i).optionalEntry() ? Optional.empty() : Optional.of(entries.get(i).value());
      } else {
        inBounds = ctx.mkLt(ctx.mkInt(i), length);
        key = typeSystem.getMapKey(mapRef, i);
        mapValue = ctx.mkSelect(values, key);
        mapValueExpr = Optional.empty();
      }
      ImmutableList<CelZ3TypeSystem.EqualKey> equalKeys =
          typeSystem.equalKeys(key, /* mayBeDouble= */ false);
      BoolExpr hasKey = typeSystem.hasEqualKey(other, equalKeys);
      Expr<?> otherValue = typeSystem.valueAtEqualKey(other, equalKeys);
      context.constrainValidValue(ctx.mkAnd(isOtherMap, inBounds, hasKey), otherValue);
      TranslatedValue valueEquality =
          equality.translate(
              map.withZ3Expr(mapValue, mapValueExpr),
              otherMap.withZ3Expr(otherValue, Optional.empty()),
              ast,
              /* isEquals= */ true,
              /* shallow= */ !isLiteral);
      taints.add(
          CelZ3Exprs.mkAndFlattened(
              ctx, sameSize, inBounds, hasKey, valueEquality.isApproximate()));
      equalities.add(
          ctx.mkImplies(inBounds, ctx.mkAnd(hasKey, typeSystem.isTrue(valueEquality.z3Expr()))));
    }
    return CelZ3Exprs.mkAndFlattened(ctx, equalities);
  }

  // Maps whose keys and values compare by their terms are equal when they have the same keys, and
  // the same values at the literal's keys (performance only).
  private BoolExpr equalAtLiteralKeys(
      TranslatedValue a, TranslatedValue b, List<BoolExpr> taints, CelZ3Equality equality) {
    boolean isLiteralA = a.isLiteral(ExprKind.Kind.MAP);
    TranslatedValue literal = isLiteralA ? a : b;
    Expr<?> literalRef = typeSystem.getMapRef(literal.z3Expr());
    Expr<?> otherRef = typeSystem.getMapRef((isLiteralA ? b : a).z3Expr());
    ArrayExpr otherValues = (ArrayExpr) typeSystem.getMapValues(otherRef);
    ImmutableList<MapLiteralEntry> entries = context.mapLiteralEntries(literal.celExpr().get());
    List<BoolExpr> equalities = new ArrayList<>();
    // Same size and same keys. Past the unroll limit, a map's presence isn't tied to its keys, so
    // matching presence alone doesn't rule out extra keys (e.g. a 6-key map equal to {'a': 1}).
    equalities.add(ctx.mkEq(typeSystem.getMapLen(literalRef), typeSystem.getMapLen(otherRef)));
    equalities.add(
        ctx.mkEq(typeSystem.getMapPresence(literalRef), typeSystem.getMapPresence(otherRef)));
    taints.add(equality.truncatedFieldRuleTaint(a, b, entries.size()));
    for (MapLiteralEntry entry : entries) {
      equalities.add(
          ctx.mkImplies(
              entry.present(),
              typeSystem.getStructuralEquality(
                  entry.value(), ctx.mkSelect(otherValues, entry.key()))));
    }
    return CelZ3Exprs.mkAndFlattened(ctx, equalities);
  }

  MapValueModel(CelZ3TranslationContext context) {
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.context = context;
  }
}
