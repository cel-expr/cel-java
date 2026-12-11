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
import com.microsoft.z3.Expr;
import dev.cel.common.types.CelType;
import dev.cel.common.types.StructType;
import java.util.Optional;

/** Semantics of one family of CEL struct types. */
interface StructModel {

  /** Returns literal semantics for {@code structType}, or empty if this model does not cover it. */
  Optional<StructLiteral> newLiteral(StructType structType);

  /** Field-level presence and oneof rules for one struct literal. */
  interface StructLiteral {

    /** Returns when this entry leaves {@code fieldKey} unset. */
    BoolExpr unsetCondition(
        String fieldKey, CelType fieldType, Expr<?> value, BoolExpr isValid, BoolExpr hasValue);

    /** Returns validation and null-handling rules applied when writing {@code fieldKey}. */
    FieldRules fieldRules(String fieldKey);

    /** Returns whether {@code fieldKey} and {@code otherFieldKey} belong to the same oneof. */
    boolean sharesOneof(String fieldKey, String otherFieldKey);

    /** Finalizes the literal after all entries and returns any approximation condition. */
    BoolExpr finish();
  }

  /** Null-handling rules for a field, map key or element. */
  interface FieldRules {
    FieldRules NONE = new FieldRules() {};

    default boolean acceptsNullAsUnset(CelType fieldType) {
      return false;
    }

    default boolean approximatesNullField(CelType fieldType) {
      return false;
    }
  }
}
