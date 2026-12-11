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

/** Result, validity predicate, and approximation condition of validating a field value in Z3. */
final class FieldValidation {
  private final Expr<?> value;
  private final BoolExpr isValid;
  private final BoolExpr isApproximate;

  static FieldValidation validExact(Context ctx, Expr<?> value) {
    return new FieldValidation(
        value, /* isValid= */ ctx.mkTrue(), /* isApproximate= */ ctx.mkFalse());
  }

  Expr<?> value() {
    return value;
  }

  BoolExpr isValid() {
    return isValid;
  }

  BoolExpr isApproximate() {
    return isApproximate;
  }

  FieldValidation(Expr<?> value, BoolExpr isValid, BoolExpr isApproximate) {
    this.value = value;
    this.isValid = isValid;
    this.isApproximate = isApproximate;
  }
}
