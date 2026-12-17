// Copyright 2023 Google LLC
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

package dev.cel.checker;

import com.google.common.base.Preconditions;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.errorprone.annotations.Immutable;
import dev.cel.checker.Types.TypeComplexityLimitExceededException;
import dev.cel.common.annotations.Internal;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.TypeParamType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.ObjIntConsumer;

/**
 * An object holding a context for type inference.
 *
 * <p>Consists of a type substitution and a generator for free type variables in the context, as
 * well as methods to work with the context.
 *
 * <p>CEL Library Internals. Do Not Use.
 */
@Internal
public class InferenceContext {

  // Identity-distinct scratch type param for joins; it cannot equal any TypeParamType.
  private static final CelType JOIN_VAR = new JoinVar();

  private Map<CelType, CelType> substitution = new HashMap<>();
  private int freeTypeVarCounter;

  /** Creates a fresh type variable in the given context. */
  public CelType newTypeVar(String prefix) {
    // If the prefix ends with a digit, then add an extra % as separator between
    // it and the counter to prevent the two from blending into each other since
    // that can cause accidental name clashes.
    String separator =
        (!prefix.isEmpty() && Character.isDigit(prefix.charAt(prefix.length() - 1))) ? "%" : "";
    return TypeParamType.create("%" + prefix + separator + freeTypeVarCounter++);
  }

  /**
   * Returns an instance of the given type where all given type parameters are replaced by fresh
   * type variables.
   */
  public CelType newInstance(Iterable<String> typeParams, CelType type) {
    Map<CelType, CelType> subs = new HashMap<>();
    for (String typeParam : typeParams) {
      subs.put(TypeParamType.create(typeParam), newTypeVar(typeParam));
    }
    return Types.substitute(subs, type, false);
  }

  /**
   * Checks whether type1 is assignable to type2 under refinement of the type substitution. Returns
   * true on success, and false on failure. The substitution in the type context will not be
   * modified on failure.
   */
  @CanIgnoreReturnValue
  public boolean isAssignable(CelType type1, CelType type2) {
    Map<CelType, CelType> newSubs = Types.isAssignable(substitution, type1, type2);
    if (newSubs != null) {
      substitution = newSubs;
      return true;
    } else {
      return false;
    }
  }

  /**
   * Checks whether type1 is assignable to type2 under refinement of the type substitution, subject
   * to {@code maxTypeComplexity}. Returns true on success, and false on failure. The substitution
   * in the type context is not modified on failure or when the limit is exceeded.
   */
  @CanIgnoreReturnValue
  boolean isAssignable(CelType type1, CelType type2, int maxTypeComplexity)
      throws TypeComplexityLimitExceededException {
    Map<CelType, CelType> newSubs =
        Types.isAssignable(substitution, type1, type2, maxTypeComplexity);
    if (newSubs != null) {
      substitution = newSubs;
      return true;
    } else {
      return false;
    }
  }

  /** Same as {@link #isAssignable(CelType, CelType)} for lists of types. */
  public boolean isAssignable(List<CelType> list1, List<CelType> list2) {
    Map<CelType, CelType> newSubs = Types.isAssignable(substitution, list1, list2);
    if (newSubs != null) {
      substitution = newSubs;
      return true;
    } else {
      return false;
    }
  }

  /**
   * Same as {@link #isAssignable(CelType, CelType, int)} for lists of types, enforcing {@code
   * maxTypeComplexity} per argument pair.
   */
  boolean isAssignable(List<CelType> list1, List<CelType> list2, int maxTypeComplexity)
      throws TypeComplexityLimitExceededException {
    Map<CelType, CelType> newSubs =
        Types.isAssignable(substitution, list1, list2, maxTypeComplexity);
    if (newSubs != null) {
      substitution = newSubs;
      return true;
    } else {
      return false;
    }
  }

  /**
   * Joins non-empty {@code types} subject to {@code maxTypeComplexity}, or reports the preceding
   * join and mismatch index.
   */
  Optional<CelType> join(
      List<CelType> types, ObjIntConsumer<CelType> onMismatch, int maxTypeComplexity)
      throws TypeComplexityLimitExceededException {
    Preconditions.checkArgument(maxTypeComplexity != 0, "maxTypeComplexity cannot be 0");
    Map<CelType, CelType> tentative = new HashMap<>(substitution);
    int unified = unify(tentative, types, maxTypeComplexity);
    if (unified < types.size()) {
      Map<CelType, CelType> preceding = new HashMap<>(substitution);
      unify(preceding, types.subList(0, unified), maxTypeComplexity);
      onMismatch.accept(eliminateJoinVar(preceding, types.get(0), maxTypeComplexity), unified);
      return Optional.empty();
    }
    CelType joined = eliminateJoinVar(tentative, types.get(0), maxTypeComplexity);
    substitution = tentative;
    return Optional.of(joined);
  }

  @CanIgnoreReturnValue
  private int unify(Map<CelType, CelType> subs, List<CelType> types, int maxTypeComplexity)
      throws TypeComplexityLimitExceededException {
    int unified = 0;
    while (unified < types.size()
        && Types.internalIsAssignable(
            subs, substitution.keySet(), types.get(unified), JOIN_VAR, maxTypeComplexity)) {
      unified++;
    }
    return unified;
  }

  private CelType eliminateJoinVar(
      Map<CelType, CelType> subs, CelType firstType, int maxTypeComplexity)
      throws TypeComplexityLimitExceededException {
    CelType joined = subs.remove(JOIN_VAR);
    if (joined == null) {
      joined = specialize(firstType, maxTypeComplexity);
      subs.remove(joined);
    }
    for (Map.Entry<CelType, CelType> entry : subs.entrySet()) {
      if (entry.getValue() == JOIN_VAR) {
        entry.setValue(joined);
      }
    }
    return Types.substituteTypeParams(subs, joined, /* typeParamToDyn= */ false, maxTypeComplexity);
  }

  /** Specializes the given type using the substitution of this context. */
  public CelType specialize(CelType type) {
    try {
      return specialize(type, /* maxTypeComplexity= */ -1);
    } catch (TypeComplexityLimitExceededException e) {
      throw new AssertionError(e);
    }
  }

  /**
   * Specializes the given type using the substitution of this context, throwing if the resulting
   * type exceeds {@code maxTypeComplexity}.
   */
  CelType specialize(CelType type, int maxTypeComplexity)
      throws TypeComplexityLimitExceededException {
    return Types.substituteTypeParams(
        substitution, type, /* typeParamToDyn= */ false, maxTypeComplexity);
  }

  /** Specializes using given type list of types using the substitution of this context. */
  public List<CelType> specialize(List<CelType> types) {
    List<CelType> result = new ArrayList<>();
    for (CelType type : types) {
      result.add(specialize(type));
    }
    return result;
  }

  /**
   * Finalizes the given type by applying the current type substitution and mapping all remaining
   * type parameters to DYN.
   */
  public CelType finalize(CelType type) {
    try {
      return finalize(type, /* maxTypeComplexity= */ -1);
    } catch (TypeComplexityLimitExceededException e) {
      throw new AssertionError(e);
    }
  }

  /**
   * Finalizes the given type subject to {@code maxTypeComplexity} by applying the current type
   * substitution and mapping all remaining type parameters to DYN.
   */
  CelType finalize(CelType type, int maxTypeComplexity)
      throws TypeComplexityLimitExceededException {
    return Types.substituteTypeParams(
        substitution, type, /* typeParamToDyn= */ true, maxTypeComplexity);
  }

  @Immutable
  private static final class JoinVar extends CelType {
    @Override
    public CelKind kind() {
      return CelKind.TYPE_PARAM;
    }

    @Override
    public String name() {
      throw new AssertionError();
    }
  }
}
