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
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.types.CelType;
import java.util.List;

/** The CEL semantics of one kind of value, like a {@code CelValue} subclass. */
interface ValueModel {
  boolean hasKind(CelType type);

  BoolExpr is(Expr<?> value);

  /**
   * CEL equality of {@code a} and {@code b}, read only where both are of this kind. Approximations
   * may be added to {@code taints} unguarded by kind.
   */
  BoolExpr equal(
      TranslatedValue a,
      TranslatedValue b,
      CelAbstractSyntaxTree ast,
      List<BoolExpr> taints,
      CelZ3Equality equality);
}
