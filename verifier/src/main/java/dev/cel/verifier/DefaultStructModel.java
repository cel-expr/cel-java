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
import dev.cel.common.types.CelType;
import dev.cel.common.types.StructType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Default semantics for struct types not handled by a more specific model.
 *
 * <p>Fields are assumed independent (no oneofs), and absent fields read as unset (b/519683720).
 */
final class DefaultStructModel {
  private static final String UNSET_PREFIX = "!unset";
  static final String UNMODELED_PRESENCE_REASON = "field presence of struct types";
  static final StructModel.FieldRules DEFAULT_NULL_RULES =
      new StructModel.FieldRules() {
        @Override
        public boolean approximatesNullField(CelType fieldType) {
          return ProtoStructModel.isNullUnsetField(fieldType);
        }
      };

  private final CelZ3TranslationContext context;
  private final Context ctx;
  private final DefaultValues defaultValues;
  private final Map<ImmutableList<String>, BoolExpr> unsetBools;

  StructModel.StructLiteral newLiteral(StructType structType) {
    return new DefaultLiteral(structType);
  }

  private BoolExpr newUnsetBool() {
    return (BoolExpr) ctx.mkFreshConst(UNSET_PREFIX, ctx.getBoolSort());
  }

  private final class DefaultLiteral implements StructModel.StructLiteral {
    private final StructType structType;
    private final List<BoolExpr> unmodeledPresence;

    @Override
    public BoolExpr unsetCondition(
        String fieldKey, CelType fieldType, Expr<?> value, BoolExpr isValid, BoolExpr hasValue) {
      Optional<BoolExpr> zeroOrEmpty = defaultValues.zeroOrEmptyMatch(fieldType, value, isValid);
      BoolExpr mayBeUnset = zeroOrEmpty.orElse(ctx.mkTrue());
      unmodeledPresence.add(CelZ3Exprs.mkAndFlattened(ctx, hasValue, mayBeUnset));
      // Only a unique zero/empty form identifies a value across literals; fields without one get a
      // fresh symbol per entry so distinct values (e.g. null vs Message{}) do not alias.
      BoolExpr unsetBool =
          zeroOrEmpty.isPresent()
              ? unsetBools.computeIfAbsent(
                  ImmutableList.of(structType.name(), fieldKey), ignored -> newUnsetBool())
              : newUnsetBool();
      return CelZ3Exprs.mkAndFlattened(ctx, mayBeUnset, unsetBool);
    }

    @Override
    public boolean sharesOneof(String fieldKey, String otherFieldKey) {
      return false;
    }

    @Override
    public StructModel.FieldRules fieldRules(String fieldKey) {
      return DEFAULT_NULL_RULES;
    }

    @Override
    public BoolExpr finish() {
      return context.recordApproximation(
          UNMODELED_PRESENCE_REASON, CelZ3Exprs.mkOrFlattened(ctx, unmodeledPresence));
    }

    private DefaultLiteral(StructType structType) {
      this.structType = structType;
      this.unmodeledPresence = new ArrayList<>();
    }
  }

  DefaultStructModel(CelZ3TranslationContext context, DefaultValues defaultValues) {
    this.context = context;
    this.ctx = context.ctx();
    this.defaultValues = defaultValues;
    this.unsetBools = new HashMap<>();
  }
}
