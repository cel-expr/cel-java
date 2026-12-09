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
import com.microsoft.z3.SeqExpr;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.NullableType;
import dev.cel.common.types.OptionalType;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** Builds the Z3 value a CEL field of a given type reads as when unset. */
final class DefaultValues {
  private static final String EMPTY_MSG_REF_PREFIX = "!empty_msg_ref_";
  private static final String EMPTY_LIST_PREFIX = "!empty_list";
  private static final String EMPTY_MAP_PREFIX = "!empty_map";

  private final CelZ3TranslationContext context;
  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final Map<String, Expr<?>> emptyMessageCache;
  private final Map<CelKind, Expr<?>> emptyContainerCache;

  // TODO: proto2 fields with a custom default read as their type's zero value.
  Expr<?> getDefaultValueForType(CelType type) {
    if (type instanceof NullableType) {
      return typeSystem.mkNull();
    }
    if (type instanceof OptionalType) {
      return typeSystem.mkOptionalNone();
    }
    switch (type.kind()) {
      case INT:
        return typeSystem.mkInt(0);
      case BOOL:
        return typeSystem.mkBool(false);
      case STRING:
        return typeSystem.mkString("");
      case BYTES:
        return typeSystem.mkBytes("");
      case DOUBLE:
        return typeSystem.mkDouble(0.0);
      case UINT:
        return typeSystem.mkUint(0);
      case TIMESTAMP:
        return typeSystem.wrapTimestamp(ctx.mkInt(0));
      case DURATION:
        return typeSystem.wrapDuration(ctx.mkInt(0));
      case DYN:
        return typeSystem.mkNull();
      case ANY:
        return typeSystem.mkError();
      case LIST:
        return typeSystem.wrapList(
            emptyContainerCache.computeIfAbsent(
                CelKind.LIST,
                kind -> {
                  Expr<?> ref = typeSystem.mkListRefConst(EMPTY_LIST_PREFIX);
                  context.addConstraint(
                      ctx.mkEq(
                          typeSystem.getSeq(ref),
                          ctx.mkEmptySeq(ctx.mkSeqSort(typeSystem.celValueSort()))));
                  return ref;
                }));
      case MAP:
        return typeSystem.wrapMap(
            emptyContainerCache.computeIfAbsent(
                CelKind.MAP,
                kind -> {
                  Expr<?> ref = typeSystem.mkMapRefConst(EMPTY_MAP_PREFIX);
                  context.addConstraint(
                      ctx.mkEq(
                          typeSystem.getMapPresence(ref),
                          ctx.mkConstArray(typeSystem.celValueSort(), ctx.mkFalse())));
                  context.addConstraint(
                      ctx.mkEq(
                          typeSystem.getMapValues(ref),
                          ctx.mkConstArray(typeSystem.celValueSort(), typeSystem.mkUnknown())));
                  context.addConstraint(
                      ctx.mkEq(
                          typeSystem.getMapKeys(ref),
                          ctx.mkEmptySeq(ctx.mkSeqSort(typeSystem.celValueSort()))));
                  return ref;
                }));
      case STRUCT:
        Expr<?> msgRef =
            emptyMessageCache.computeIfAbsent(
                type.name(),
                name -> {
                  Expr<?> ref = typeSystem.mkMessageRefConst(EMPTY_MSG_REF_PREFIX + name);
                  context.addConstraint(
                      ctx.mkEq(
                          typeSystem.getMsgPresence(ref),
                          ctx.mkConstArray(ctx.getStringSort(), ctx.mkFalse())));
                  context.addConstraint(
                      ctx.mkEq(
                          typeSystem.getMsgValues(ref),
                          ctx.mkConstArray(ctx.getStringSort(), typeSystem.mkUnknown())));
                  context.addConstraint(
                      ctx.mkEq(typeSystem.getMsgTypeName(ref), ctx.mkString(name)));
                  return ref;
                });
        return typeSystem.wrapMessage(msgRef);
      default:
        return typeSystem.mkUnknown();
    }
  }

  /** Returns when {@code val} (valid per {@code isValid}) is zero or empty. */
  Optional<BoolExpr> zeroOrEmptyMatch(CelType fieldType, Expr<?> val, BoolExpr isValid) {
    if (fieldType.kind().isPrimitive()) {
      return Optional.of(ctx.mkEq(val, getDefaultValueForType(fieldType)));
    }
    if (fieldType.kind() == CelKind.LIST || fieldType.kind() == CelKind.MAP) {
      SeqExpr<?> elements =
          fieldType.kind() == CelKind.LIST
              ? typeSystem.getSeq(typeSystem.getListRef(val))
              : typeSystem.getMapKeys(typeSystem.getMapRef(val));
      return Optional.of(ctx.mkAnd(isValid, ctx.mkEq(ctx.mkLength(elements), ctx.mkInt(0))));
    }
    return Optional.empty();
  }

  DefaultValues(CelZ3TranslationContext context) {
    this.context = context;
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.emptyMessageCache = new HashMap<>();
    this.emptyContainerCache = new HashMap<>();
  }
}
