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

/** Result, validity, approximation, and unverified-entry conditions of validating a field in Z3. */
final class FieldValidation {
  private final Expr<?> value;
  private final BoolExpr isValid;
  private final BoolExpr isApproximate;
  private final BoolExpr mayHaveUnverifiedEntry;

  static FieldValidation of(Context ctx, Expr<?> value, BoolExpr isValid, BoolExpr isApproximate) {
    return new FieldValidation(
        value, isValid, isApproximate, /* mayHaveUnverifiedEntry= */ ctx.mkFalse());
  }

  static FieldValidation exact(Context ctx, Expr<?> value, BoolExpr isValid) {
    return of(ctx, value, isValid, /* isApproximate= */ ctx.mkFalse());
  }

  static FieldValidation validExact(Context ctx, Expr<?> value) {
    return exact(ctx, value, ctx.mkTrue());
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

  /**
   * Holds when this value may contain a container entry whose conversion to its static type wasn't
   * verified.
   */
  BoolExpr mayHaveUnverifiedEntry() {
    return mayHaveUnverifiedEntry;
  }

  FieldValidation(
      Expr<?> value, BoolExpr isValid, BoolExpr isApproximate, BoolExpr mayHaveUnverifiedEntry) {
    this.value = value;
    this.isValid = isValid;
    this.isApproximate = isApproximate;
    this.mayHaveUnverifiedEntry = mayHaveUnverifiedEntry;
  }
}
