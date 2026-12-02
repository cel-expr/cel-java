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

  /** Width, float, closed-enum, JSON, null-handling, and container rules for a field or entry. */
  interface FieldRules {
    FieldRules NONE = new FieldRules() {};

    /** JSON conversion rules shared by {@code Struct}, {@code Value}, and {@code ListValue}. */
    FieldRules JSON =
        new FieldRules() {
          @Override
          public boolean convertsToJson() {
            return true;
          }
        };

    default boolean acceptsNullAsUnset(CelType fieldType) {
      return false;
    }

    default boolean approximatesNullField(CelType fieldType) {
      return false;
    }

    /** Whether protobuf null-pruning applies to repeated and map entries of this field. */
    default boolean prunesNullElements() {
      return false;
    }

    /** Whether {@code dyn} and {@code any} entries follow protobuf JSON conversion rules. */
    default boolean convertsToJson() {
      return false;
    }

    /** Rules for validating keys of a map stored in this field. */
    default FieldRules mapKey() {
      return NONE;
    }

    /** Rules for validating values of a map stored in this field. */
    default FieldRules mapValue() {
      return convertsToJson() ? JSON : NONE;
    }

    /** Rules for validating elements of a list stored in this field. */
    default FieldRules listElement() {
      return convertsToJson() ? JSON : NONE;
    }

    /** Whether this field applies a width, float narrowing, or closed-enum rule. */
    default boolean hasScalarRule() {
      return false;
    }

    /** Whether the scalar rule may normalize the stored value (e.g. float, closed enum). */
    default boolean normalizesScalar() {
      return false;
    }

    /** Applies any width, float narrowing, or closed-enum rule when writing {@code val}. */
    default Optional<FieldValidation> applyScalarRule(Expr<?> val, BoolExpr guard) {
      return Optional.empty();
    }

    /**
     * Condition under which a rejected container entry may succeed at runtime. Presence depends
     * only on the field, not on {@code val}.
     */
    default Optional<BoolExpr> unverifiedContainerEntry(Expr<?> val) {
      return Optional.empty();
    }
  }
}
