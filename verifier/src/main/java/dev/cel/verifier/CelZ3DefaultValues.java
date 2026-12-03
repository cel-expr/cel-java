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

import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.NullableType;
import dev.cel.common.types.SimpleType;
import java.util.HashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** Builds the Z3 value a CEL field of a given type reads as when unset. */
final class CelZ3DefaultValues {
  private static final String EMPTY_MSG_REF_PREFIX = "!empty_msg_ref_";
  private static final String EMPTY_LIST_PREFIX = "!empty_list";
  private static final String EMPTY_MAP_PREFIX = "!empty_map";

  private final CelZ3TranslationContext context;
  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final Map<String, Expr<?>> emptyMessageCache;
  private @Nullable Expr<?> emptyListCache;
  private @Nullable Expr<?> emptyMapCache;

  // TODO: proto2 fields with a custom default read as their type's zero value.
  Expr<?> getDefaultValueForType(CelType type) {
    if (type instanceof NullableType) {
      return typeSystem.mkNull();
    }
    // Enums too.
    if (type.kind() == CelKind.INT) {
      return typeSystem.mkInt(0);
    }
    if (type.equals(SimpleType.BOOL)) {
      return typeSystem.wrapBool(ctx.mkFalse());
    }
    if (type.equals(SimpleType.STRING)) {
      return typeSystem.mkString("");
    }
    if (type.equals(SimpleType.BYTES)) {
      return typeSystem.mkBytes("");
    }
    if (type.equals(SimpleType.DOUBLE)) {
      return typeSystem.mkDouble(0.0);
    }
    if (type.equals(SimpleType.UINT)) {
      return typeSystem.mkUint(0);
    }
    if (type.equals(SimpleType.TIMESTAMP)) {
      return typeSystem.wrapTimestamp(ctx.mkInt(0));
    }
    if (type.equals(SimpleType.DURATION)) {
      return typeSystem.wrapDuration(ctx.mkInt(0));
    }
    // An unset google.protobuf.Value field reads as null.
    if (type.equals(SimpleType.DYN)) {
      return typeSystem.mkNull();
    }
    // An unset google.protobuf.Any field can't be unpacked.
    if (type.equals(SimpleType.ANY)) {
      return typeSystem.mkError();
    }
    if (type instanceof ListType) {
      if (emptyListCache == null) {
        emptyListCache = typeSystem.mkListRefConst(EMPTY_LIST_PREFIX);
        context.addConstraint(
            ctx.mkEq(
                typeSystem.getSeq(emptyListCache),
                ctx.mkEmptySeq(ctx.mkSeqSort(typeSystem.celValueSort()))));
      }
      return typeSystem.wrapList(emptyListCache);
    }
    if (type instanceof MapType) {
      if (emptyMapCache == null) {
        emptyMapCache = typeSystem.mkMapRefConst(EMPTY_MAP_PREFIX);
        context.addConstraint(
            ctx.mkEq(
                typeSystem.getMapPresence(emptyMapCache),
                ctx.mkConstArray(typeSystem.celValueSort(), ctx.mkFalse())));
        context.addConstraint(
            ctx.mkEq(
                typeSystem.getMapValues(emptyMapCache),
                ctx.mkConstArray(typeSystem.celValueSort(), typeSystem.mkUnknown())));
        context.addConstraint(
            ctx.mkEq(
                typeSystem.getMapKeys(emptyMapCache),
                ctx.mkEmptySeq(ctx.mkSeqSort(typeSystem.celValueSort()))));
      }
      return typeSystem.wrapMap(emptyMapCache);
    }
    if (type.kind() == CelKind.STRUCT) {
      String messageName = type.name();
      Expr<?> msgRef =
          emptyMessageCache.computeIfAbsent(
              messageName,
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
                context.addConstraint(ctx.mkEq(typeSystem.getMsgTypeName(ref), ctx.mkString(name)));
                return ref;
              });
      return typeSystem.wrapMessage(msgRef);
    }
    return typeSystem.mkUnknown();
  }

  CelZ3DefaultValues(CelZ3TranslationContext context) {
    this.context = context;
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.emptyMessageCache = new HashMap<>();
  }
}
