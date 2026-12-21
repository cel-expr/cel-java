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

import dev.cel.expr.Type;
import dev.cel.expr.Type.PrimitiveType;
import dev.cel.expr.Type.TypeKindCase;
import dev.cel.expr.Type.WellKnownType;
import com.google.common.base.Preconditions;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.Empty;
import com.google.protobuf.NullValue;
import dev.cel.common.annotations.Internal;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelProtoTypes;
import dev.cel.common.types.CelType;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.NullableType;
import dev.cel.common.types.OpaqueType;
import dev.cel.common.types.OptionalType;
import dev.cel.common.types.SimpleType;
import dev.cel.common.types.StructTypeReference;
import dev.cel.common.types.TypeType;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * Utilities for dealing with the {@link Type} proto.
 *
 * <p>CEL Library Internals. Do Not Use.
 */
@Internal
public final class Types {

  // Message type names with well-known type equivalents or special handling.
  public static final String ANY_MESSAGE = "google.protobuf.Any";
  public static final String DURATION_MESSAGE = "google.protobuf.Duration";
  public static final String LIST_VALUE_MESSAGE = "google.protobuf.ListValue";
  public static final String STRUCT_MESSAGE = "google.protobuf.Struct";
  public static final String TIMESTAMP_MESSAGE = "google.protobuf.Timestamp";
  public static final String VALUE_MESSAGE = "google.protobuf.Value";

  // Message names for wrapper types.
  public static final String BOOL_WRAPPER_MESSAGE = "google.protobuf.BoolValue";
  public static final String BYTES_WRAPPER_MESSAGE = "google.protobuf.BytesValue";
  public static final String DOUBLE_WRAPPER_MESSAGE = "google.protobuf.DoubleValue";
  public static final String FLOAT_WRAPPER_MESSAGE = "google.protobuf.FloatValue";
  public static final String INT32_WRAPPER_MESSAGE = "google.protobuf.Int32Value";
  public static final String INT64_WRAPPER_MESSAGE = "google.protobuf.Int64Value";
  public static final String STRING_WRAPPER_MESSAGE = "google.protobuf.StringValue";
  public static final String UINT32_WRAPPER_MESSAGE = "google.protobuf.UInt32Value";
  public static final String UINT64_WRAPPER_MESSAGE = "google.protobuf.UInt64Value";

  // Static types.
  public static final Type ERROR = Type.newBuilder().setError(Empty.getDefaultInstance()).build();
  public static final Type DYN = Type.newBuilder().setDyn(Empty.getDefaultInstance()).build();
  public static final Type NULL_TYPE = Type.newBuilder().setNull(NullValue.NULL_VALUE).build();
  public static final Type BOOL = create(PrimitiveType.BOOL);
  public static final Type BYTES = create(PrimitiveType.BYTES);
  public static final Type STRING = create(PrimitiveType.STRING);
  public static final Type DOUBLE = create(PrimitiveType.DOUBLE);
  public static final Type UINT64 = create(PrimitiveType.UINT64);
  public static final Type INT64 = create(PrimitiveType.INT64);
  public static final Type ANY = create(WellKnownType.ANY);
  public static final Type TIMESTAMP = create(WellKnownType.TIMESTAMP);
  public static final Type DURATION = create(WellKnownType.DURATION);

  /** Map of well-known proto messages and their CEL {@code Type} equivalents. */
  public static final ImmutableMap<String, Type> WELL_KNOWN_TYPE_MAP =
      ImmutableMap.<String, Type>builder()
          .put(DOUBLE_WRAPPER_MESSAGE, Types.createWrapper(Types.DOUBLE))
          .put(FLOAT_WRAPPER_MESSAGE, Types.createWrapper(Types.DOUBLE))
          .put(INT64_WRAPPER_MESSAGE, Types.createWrapper(Types.INT64))
          .put(INT32_WRAPPER_MESSAGE, Types.createWrapper(Types.INT64))
          .put(UINT64_WRAPPER_MESSAGE, Types.createWrapper(Types.UINT64))
          .put(UINT32_WRAPPER_MESSAGE, Types.createWrapper(Types.UINT64))
          .put(BOOL_WRAPPER_MESSAGE, Types.createWrapper(Types.BOOL))
          .put(STRING_WRAPPER_MESSAGE, Types.createWrapper(Types.STRING))
          .put(BYTES_WRAPPER_MESSAGE, Types.createWrapper(Types.BYTES))
          .put(TIMESTAMP_MESSAGE, Types.TIMESTAMP)
          .put(DURATION_MESSAGE, Types.DURATION)
          .put(STRUCT_MESSAGE, Types.createMap(Types.STRING, Types.DYN))
          .put(VALUE_MESSAGE, Types.DYN)
          .put(LIST_VALUE_MESSAGE, Types.createList(Types.DYN))
          .put(ANY_MESSAGE, Types.ANY)
          .buildOrThrow();

  /** Map of primitive proto types and their CEL {@code Type} equivalents. */
  public static final ImmutableMap<FieldDescriptorProto.Type, Type> PRIMITIVE_TYPE_MAP =
      ImmutableMap.<FieldDescriptorProto.Type, Type>builder()
          .put(FieldDescriptorProto.Type.TYPE_DOUBLE, Types.DOUBLE)
          .put(FieldDescriptorProto.Type.TYPE_FLOAT, Types.DOUBLE)
          .put(FieldDescriptorProto.Type.TYPE_INT32, Types.INT64)
          .put(FieldDescriptorProto.Type.TYPE_INT64, Types.INT64)
          .put(FieldDescriptorProto.Type.TYPE_SINT32, Types.INT64)
          .put(FieldDescriptorProto.Type.TYPE_SINT64, Types.INT64)
          .put(FieldDescriptorProto.Type.TYPE_SFIXED32, Types.INT64)
          .put(FieldDescriptorProto.Type.TYPE_SFIXED64, Types.INT64)
          .put(FieldDescriptorProto.Type.TYPE_UINT32, Types.UINT64)
          .put(FieldDescriptorProto.Type.TYPE_UINT64, Types.UINT64)
          .put(FieldDescriptorProto.Type.TYPE_FIXED32, Types.UINT64)
          .put(FieldDescriptorProto.Type.TYPE_FIXED64, Types.UINT64)
          .put(FieldDescriptorProto.Type.TYPE_BOOL, Types.BOOL)
          .put(FieldDescriptorProto.Type.TYPE_STRING, Types.STRING)
          .put(FieldDescriptorProto.Type.TYPE_BYTES, Types.BYTES)
          .buildOrThrow();

  /** Create a primitive {@code Type}. */
  public static Type create(PrimitiveType type) {
    return Type.newBuilder().setPrimitive(type).build();
  }

  /** Create a well-known {@code Type}. */
  public static Type create(WellKnownType type) {
    return Type.newBuilder().setWellKnown(type).build();
  }

  /** Create a type {@code Type}. */
  public static Type create(Type target) {
    return Type.newBuilder().setType(target).build();
  }

  /** Create a list with {@code elemType}. */
  public static Type createList(Type elemType) {
    return Type.newBuilder().setListType(Type.ListType.newBuilder().setElemType(elemType)).build();
  }

  /** Create a map with {@code keyType} and {@code valueType}. */
  public static Type createMap(Type keyType, Type valueType) {
    return Type.newBuilder()
        .setMapType(Type.MapType.newBuilder().setKeyType(keyType).setValueType(valueType))
        .build();
  }

  /** Create a message {@code Type} for {@code messageName}. */
  public static Type createMessage(String messageName) {
    return Type.newBuilder().setMessageType(messageName).build();
  }

  /** Create a type param {@code Type}. */
  public static Type createTypeParam(String name) {
    return Type.newBuilder().setTypeParam(name).build();
  }

  /** Create a wrapper type for the {@code primitive}. */
  public static Type createWrapper(PrimitiveType primitive) {
    return Type.newBuilder().setWrapper(primitive).build();
  }

  /** Create a wrapper type where the input is a {@code Type} of primitive types. */
  public static Type createWrapper(Type type) {
    Preconditions.checkArgument(type.getTypeKindCase() == TypeKindCase.PRIMITIVE);
    return createWrapper(type.getPrimitive());
  }

  /**
   * Tests whether the type has error or dyn kind. Both have the property to match any type.
   *
   * @deprecated Use {{@link #isDynOrError(CelType)}} instead.
   */
  @Deprecated
  public static boolean isDynOrError(Type type) {
    return isDynOrError(CelProtoTypes.typeToCelType(type));
  }

  /** Tests whether the type has error or dyn kind. Both have the property to match any type. */
  public static boolean isDynOrError(CelType type) {
    switch (type.kind()) {
      case ERROR:
        return true;
      default:
        return isDyn(type);
    }
  }

  public static boolean isDyn(CelType type) {
    switch (type.kind()) {
      case DYN:
      case ANY:
        return true;
      default:
        return false;
    }
  }

  static final class TypeComplexityLimitExceededException extends Exception {
    TypeComplexityLimitExceededException() {}
  }

  private static final class NodeBudget {
    private static final NodeBudget UNBOUNDED = new NodeBudget(-1);

    private final boolean unbounded;
    private int remainingNodes;

    private NodeBudget(int maxNodes) {
      this.unbounded = maxNodes < 0;
      this.remainingNodes = maxNodes;
    }

    private static NodeBudget create(int maxTypeComplexity) {
      Preconditions.checkArgument(maxTypeComplexity != 0, "maxTypeComplexity cannot be 0");
      return maxTypeComplexity < 0 ? UNBOUNDED : new NodeBudget(maxTypeComplexity);
    }

    private void consumeNode() throws TypeComplexityLimitExceededException {
      if (unbounded) {
        return;
      }
      if (remainingNodes <= 0) {
        throw new TypeComplexityLimitExceededException();
      }
      remainingNodes--;
    }
  }

  private static final class ComplexityBudget {
    private static final long STEPS_PER_COMPLEXITY_UNIT = 8L;
    private static final ComplexityBudget UNBOUNDED = new ComplexityBudget(-1);

    private final int maxTypeComplexity;
    private final long maxSteps;
    private long remainingSteps;

    private ComplexityBudget(int maxTypeComplexity) {
      this.maxTypeComplexity = maxTypeComplexity;
      this.maxSteps = maxTypeComplexity < 0 ? -1L : STEPS_PER_COMPLEXITY_UNIT * maxTypeComplexity;
      this.remainingSteps = maxSteps;
    }

    private static ComplexityBudget create(int maxTypeComplexity) {
      Preconditions.checkArgument(maxTypeComplexity != 0, "maxTypeComplexity cannot be 0");
      return maxTypeComplexity < 0 ? UNBOUNDED : new ComplexityBudget(maxTypeComplexity);
    }

    private NodeBudget newNodeBudget() {
      return maxTypeComplexity < 0 ? NodeBudget.UNBOUNDED : new NodeBudget(maxTypeComplexity);
    }

    private void reset() {
      if (maxSteps >= 0) {
        remainingSteps = maxSteps;
      }
    }

    private void consumeStep() throws TypeComplexityLimitExceededException {
      if (maxSteps < 0) {
        return;
      }
      if (remainingSteps <= 0) {
        throw new TypeComplexityLimitExceededException();
      }
      remainingSteps--;
    }
  }

  /** Tests whether the {@code type} is a type param. */
  private static boolean isTypeParam(CelType type) {
    return type.kind().equals(CelKind.TYPE_PARAM);
  }

  /** Tests whether {@code type} has no child type parameters. */
  private static boolean isLeaf(CelType type) {
    switch (type.kind()) {
      case LIST:
      case MAP:
      case OPAQUE:
      case TYPE:
        return type.parameters().isEmpty();
      default:
        return true;
    }
  }

  /** Tests whether the {@code type} contains any type params directly or transitively. */
  private static boolean hasTypeParam(CelType type, NodeBudget budget)
      throws TypeComplexityLimitExceededException {
    budget.consumeNode();
    boolean found = isTypeParam(type);
    for (CelType param : type.parameters()) {
      if (hasTypeParam(param, budget)) {
        found = true;
      }
    }
    return found;
  }

  private static boolean hasError(Map<CelType, CelType> subs, CelType type, ComplexityBudget budget)
      throws TypeComplexityLimitExceededException {
    budget.consumeStep();
    type = resolve(subs, type);
    if (type.kind().isError()) {
      return true;
    }
    for (CelType param : type.parameters()) {
      if (hasError(subs, param, budget)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Returns the most general common type of {@code type1} and {@code type2}, binding free type
   * parameters in {@code subs}, or null if they don't join. {@code subs} may be partially updated
   * when null is returned.
   */
  static @Nullable CelType join(Map<CelType, CelType> subs, CelType type1, CelType type2) {
    try {
      return join(subs, type1, type2, ComplexityBudget.UNBOUNDED);
    } catch (TypeComplexityLimitExceededException e) {
      throw new AssertionError(e);
    }
  }

  static @Nullable CelType join(
      Map<CelType, CelType> subs, CelType type1, CelType type2, int maxTypeComplexity)
      throws TypeComplexityLimitExceededException {
    return join(subs, type1, type2, ComplexityBudget.create(maxTypeComplexity));
  }

  private static @Nullable CelType join(
      Map<CelType, CelType> subs, CelType type1, CelType type2, ComplexityBudget budget)
      throws TypeComplexityLimitExceededException {
    budget.consumeStep();
    CelType t1 = resolve(subs, type1);
    CelType t2 = resolve(subs, type2);
    if (isLeaf(t1) && t1.equals(t2)) {
      return t1;
    }
    if (t1.kind().isError()) {
      return hasError(subs, t2, budget) ? t1 : t2;
    }
    if (t2.kind().isError()) {
      return hasError(subs, t1, budget) ? t2 : t1;
    }
    if (isTypeParam(t2)) {
      if (notReferencedIn(subs, t2, t1, budget)) {
        subs.put(t2, t1);
        return t1;
      }
      return null;
    }
    if (isTypeParam(t1)) {
      if (notReferencedIn(subs, t1, t2, budget)) {
        subs.put(t1, t2);
        return t2;
      }
      return null;
    }
    if (isDyn(t1) || isDyn(t2)) {
      return SimpleType.DYN;
    }
    if (t1 instanceof NullableType) {
      return t1.isAssignableFrom(t2) ? t1 : null;
    }
    if (t2 instanceof NullableType) {
      return t2.isAssignableFrom(t1) ? t2 : null;
    }
    // Legacy-nullable types accept null, but widen to dyn since they cannot hold null at runtime.
    if (t1.kind() == CelKind.NULL_TYPE) {
      return isAssignableFromNull(t2) ? SimpleType.DYN : null;
    }
    if (t2.kind() == CelKind.NULL_TYPE) {
      return isAssignableFromNull(t1) ? SimpleType.DYN : null;
    }
    if (t1.kind() != t2.kind()) {
      return null;
    }
    switch (t1.kind()) {
      case TYPE:
        return joinTypeTypes(subs, t1, t2, budget);
      case OPAQUE:
      case LIST:
      case MAP:
        {
          if (!t1.name().equals(t2.name()) || t1.parameters().size() != t2.parameters().size()) {
            return null;
          }
          ImmutableList.Builder<CelType> params =
              ImmutableList.builderWithExpectedSize(t1.parameters().size());
          for (int i = 0; i < t1.parameters().size(); i++) {
            CelType param = join(subs, t1.parameters().get(i), t2.parameters().get(i), budget);
            if (param == null) {
              return null;
            }
            params.add(param);
          }
          ImmutableList<CelType> joinedParams = params.build();
          return t1 instanceof OptionalType || t2 instanceof OptionalType
              ? OptionalType.create(joinedParams.get(0))
              : t1.withParameters(joinedParams);
        }
      default:
        return joinByAssignability(t1, t2);
    }
  }

  private static @Nullable CelType joinTypeTypes(
      Map<CelType, CelType> subs, CelType t1, CelType t2, ComplexityBudget budget)
      throws TypeComplexityLimitExceededException {
    if (!(t1 instanceof TypeType) || !(t2 instanceof TypeType)) {
      return joinByAssignability(t1, t2);
    }
    CelType inner1 = resolve(subs, ((TypeType) t1).type());
    CelType inner2 = resolve(subs, ((TypeType) t2).type());
    if (inner1.kind() == CelKind.DYN || inner2.kind() == CelKind.DYN) {
      return TypeType.create(SimpleType.DYN);
    }
    Map<CelType, CelType> scratch = new HashMap<>(subs);
    CelType joinedParam = join(scratch, inner1, inner2, budget);
    if (joinedParam == null) {
      return TypeType.create(SimpleType.DYN);
    }
    subs.putAll(scratch);
    return TypeType.create(joinedParam);
  }

  private static @Nullable CelType joinByAssignability(CelType type1, CelType type2) {
    boolean t1FromT2 = type1.isAssignableFrom(type2);
    boolean t2FromT1 = type2.isAssignableFrom(type1);
    if (t1FromT2 && t2FromT1) {
      return type1.kind() == CelKind.INT
          ? SimpleType.INT
          : StructTypeReference.create(type1.name());
    }
    if (t1FromT2) {
      return type1;
    }
    if (t2FromT1) {
      return type2;
    }
    return null;
  }

  private static CelType resolveTypeParam(Map<CelType, CelType> subs, CelType type) {
    while (isTypeParam(type)) {
      CelType bound = subs.get(type);
      if (bound == null) {
        break;
      }
      type = bound;
    }
    return type;
  }

  private static CelType resolve(Map<CelType, CelType> subs, CelType type) {
    return normalize(resolveTypeParam(subs, type));
  }

  private static CelType normalize(CelType type) {
    return type instanceof TypeType && ((TypeType) type).type().kind() == CelKind.UNSPECIFIED
        ? TypeType.create(SimpleType.DYN)
        : type;
  }

  /**
   * Checks whether type1 is assignable to type2, based on the given substitution for type
   * parameters. A new substitution is returned, or null if the check fails. The given substitution
   * is not modified.
   */
  public static @Nullable Map<CelType, CelType> isAssignable(
      Map<CelType, CelType> subs, CelType type1, CelType type2) {
    try {
      return isAssignable(subs, type1, type2, ComplexityBudget.UNBOUNDED);
    } catch (TypeComplexityLimitExceededException e) {
      throw new AssertionError(e);
    }
  }

  static @Nullable Map<CelType, CelType> isAssignable(
      Map<CelType, CelType> subs, CelType type1, CelType type2, int maxTypeComplexity)
      throws TypeComplexityLimitExceededException {
    return isAssignable(subs, type1, type2, ComplexityBudget.create(maxTypeComplexity));
  }

  private static @Nullable Map<CelType, CelType> isAssignable(
      Map<CelType, CelType> subs, CelType type1, CelType type2, ComplexityBudget budget)
      throws TypeComplexityLimitExceededException {
    Map<CelType, CelType> subsCopy = new HashMap<>(subs);
    if (internalIsAssignable(subsCopy, subs.keySet(), type1, type2, budget)) {
      return subsCopy;
    }
    return null;
  }

  /**
   * Checks whether type1 is assignable to type2, based on the given substitution for type
   * parameters. A new substitution is returned, or null if the check fails. The given substitution
   * is not modified.
   *
   * @deprecated Use {@link #isAssignable(Map, CelType, CelType)} instead.
   */
  @Deprecated
  public static @Nullable Map<Type, Type> isAssignable(
      Map<Type, Type> subs, Type type1, Type type2) {
    Map<CelType, CelType> celSubs =
        subs.entrySet().stream()
            .collect(
                Collectors.toMap(
                    k -> CelProtoTypes.typeToCelType(k.getKey()),
                    v -> CelProtoTypes.typeToCelType(v.getValue()),
                    (prev, next) -> next,
                    HashMap::new));

    Map<CelType, CelType> result =
        isAssignable(
            celSubs, CelProtoTypes.typeToCelType(type1), CelProtoTypes.typeToCelType(type2));
    if (result != null) {
      return result.entrySet().stream()
          .collect(
              Collectors.toMap(
                  k -> CelProtoTypes.celTypeToType(k.getKey()),
                  v -> CelProtoTypes.celTypeToType(v.getValue()),
                  (prev, next) -> next,
                  HashMap::new));
    }

    return null;
  }

  /**
   * Same as {@link #isAssignable(Map, Type, Type)} but performs pairwise check on lists of types.
   */
  public static @Nullable Map<CelType, CelType> isAssignable(
      Map<CelType, CelType> subs, List<CelType> list1, List<CelType> list2) {
    try {
      return isAssignable(subs, list1, list2, ComplexityBudget.UNBOUNDED);
    } catch (TypeComplexityLimitExceededException e) {
      throw new AssertionError(e);
    }
  }

  static @Nullable Map<CelType, CelType> isAssignable(
      Map<CelType, CelType> subs, List<CelType> list1, List<CelType> list2, int maxTypeComplexity)
      throws TypeComplexityLimitExceededException {
    return isAssignable(subs, list1, list2, ComplexityBudget.create(maxTypeComplexity));
  }

  private static @Nullable Map<CelType, CelType> isAssignable(
      Map<CelType, CelType> subs, List<CelType> list1, List<CelType> list2, ComplexityBudget budget)
      throws TypeComplexityLimitExceededException {
    if (list1.size() != list2.size()) {
      return null;
    }
    Map<CelType, CelType> subsCopy = new HashMap<>(subs);
    for (int i = 0; i < list1.size(); i++) {
      budget.reset();
      if (!internalIsAssignable(subsCopy, subs.keySet(), list1.get(i), list2.get(i), budget)) {
        return null;
      }
    }
    return subsCopy;
  }

  static boolean internalIsAssignable(
      Map<CelType, CelType> subs,
      Set<CelType> preboundParams,
      CelType type1,
      CelType type2,
      int maxTypeComplexity)
      throws TypeComplexityLimitExceededException {
    return internalIsAssignable(
        subs, preboundParams, type1, type2, ComplexityBudget.create(maxTypeComplexity));
  }

  private static boolean internalIsAssignable(
      Map<CelType, CelType> subs,
      Set<CelType> preboundParams,
      CelType type1,
      CelType type2,
      ComplexityBudget budget)
      throws TypeComplexityLimitExceededException {
    budget.consumeStep();
    type1 = resolve(subs, type1);
    while (isTypeParam(type2)) {
      CelType bound = subs.get(type2);
      if (bound == null || (!preboundParams.contains(type2) && !isTypeParam(bound))) {
        break;
      }
      type2 = bound;
    }
    type2 = normalize(type2);
    // A leaf type is always assignable to itself.
    // Composite types are checked structurally so complexity limits cannot be bypassed.
    if (isLeaf(type1) && type1.equals(type2)) {
      return true;
    }
    // Process type parameters.
    if (isTypeParam(type1) && notReferencedIn(subs, type1, type2, budget)) {
      subs.put(type1, type2);
      return true;
    }
    if (isTypeParam(type2)) {
      CelType bound = subs.get(type2);
      if (bound != null) {
        CelType joined = join(subs, type1, bound, budget);
        if (joined == null) {
          return false;
        }
        subs.put(type2, joined);
        return true;
      }
      if (notReferencedIn(subs, type2, type1, budget)) {
        subs.put(type2, type1);
        return true;
      }
    }
    // Next check for wildcard types.
    if (isDyn(type1)) {
      bindTypeParamsToDyn(subs, preboundParams, type2, budget.newNodeBudget());
      return true;
    }
    if (isDyn(type2) || type1.kind().isError() || type2.kind().isError()) {
      return true;
    }

    // Preserve the nullness checks of the legacy type-checker.
    if (type1.kind() == CelKind.NULL_TYPE) {
      return isAssignableFromNull(type2);
    }
    if (type2.kind() == CelKind.NULL_TYPE) {
      return isAssignableFromNull(type1);
    }

    if (type1.kind() != type2.kind()) {
      return false;
    }

    switch (type1.kind()) {
      case TYPE:
        if (!(type1 instanceof TypeType) || !(type2 instanceof TypeType)) {
          return type2.isAssignableFrom(type1);
        }
        TypeType fromType = (TypeType) type1;
        TypeType toType = (TypeType) type2;
        boolean fromHasTypeParam = hasTypeParam(fromType, budget.newNodeBudget());
        boolean toHasTypeParam = hasTypeParam(toType, budget.newNodeBudget());
        if (fromHasTypeParam || toHasTypeParam) {
          return internalIsAssignable(subs, preboundParams, fromType.type(), toType.type(), budget);
        }
        return true;
      case OPAQUE:
      case LIST:
      case MAP:
        return internalIsCandidateAssignableToTarget(subs, preboundParams, type1, type2, budget);
      default:
        return type2.isAssignableFrom(type1);
    }
  }

  private static boolean internalIsAssignable(
      Map<CelType, CelType> subs,
      Set<CelType> preboundParams,
      List<CelType> list1,
      List<CelType> list2,
      ComplexityBudget budget)
      throws TypeComplexityLimitExceededException {
    if (list1.size() != list2.size()) {
      return false;
    }
    int i = 0;
    for (CelType type : list1) {
      if (!internalIsAssignable(subs, preboundParams, type, list2.get(i++), budget)) {
        return false;
      }
    }
    return true;
  }

  private static void bindTypeParamsToDyn(
      Map<CelType, CelType> subs, Set<CelType> preboundParams, CelType type, NodeBudget budget)
      throws TypeComplexityLimitExceededException {
    budget.consumeNode();
    if (isTypeParam(type) && !preboundParams.contains(type)) {
      subs.put(type, SimpleType.DYN);
    }
    for (CelType param : type.parameters()) {
      bindTypeParamsToDyn(subs, preboundParams, param, budget);
    }
  }

  private static boolean internalIsCandidateAssignableToTarget(
      Map<CelType, CelType> subs,
      Set<CelType> preboundParams,
      CelType candidate,
      CelType target,
      ComplexityBudget budget)
      throws TypeComplexityLimitExceededException {
    return candidate.name().equals(target.name())
        && internalIsAssignable(
            subs, preboundParams, candidate.parameters(), target.parameters(), budget);
  }

  private static boolean isAssignableFromNull(CelType targetType) {
    switch (targetType.kind()) {
      case OPAQUE:
      case STRUCT:
      case DURATION:
      case TIMESTAMP:
        return true;
      default:
        return targetType.isAssignableFrom(SimpleType.NULL_TYPE);
    }
  }

  /**
   * Check whether one type is equal or less specific than the other one. A type is less specific if
   * it matches the other type using the DYN type.
   *
   * @deprecated Do not use. Use {@code CelCheckerBuilder#setResultType(CelType)} to validate an
   *     expression's expected result type.
   */
  @Deprecated
  public static boolean isEqualOrLessSpecific(Type type1, Type type2) {
    return isEqualOrLessSpecific(
        CelProtoTypes.typeToCelType(type1), CelProtoTypes.typeToCelType(type2));
  }

  /**
   * Check whether one type is equal or less specific than the other one. A type is less specific if
   * it matches the other type using the DYN type.
   *
   * @deprecated Do not use. Use {@code CelCheckerBuilder#setResultType(CelType)} to validate an
   *     expression's expected result type.
   */
  @Deprecated
  public static boolean isEqualOrLessSpecific(CelType type1, CelType type2) {
    // The first type is less specific.
    if (isDyn(type1) || isTypeParam(type1)) {
      return true;
    }
    // The first type is not less specific.
    if (isDyn(type2) || isTypeParam(type2)) {
      return false;
    }
    // Types must be of the same kind to be equal.
    if (type1.kind() != type2.kind()) {
      return false;
    }

    // With limited exceptions for ANY and JSON values, the types must agree and be equivalent in
    // order to return true.
    switch (type1.kind()) {
      case OPAQUE:
      case LIST:
      case MAP:
        // Both types must have the same kind and have the same name in order to be equal or less
        // specific.
        if (!type1.kind().equals(type2.kind())) {
          return false;
        }
        if (!type1.name().equals(type2.name())) {
          return false;
        }
        return isEqualOrLessSpecific(type1.parameters(), type2.parameters());
      case TYPE:
        // Type values must have equal or less specific internal types.
        TypeType typeType1 = (TypeType) type1;
        TypeType typeType2 = (TypeType) type2;
        return isEqualOrLessSpecific(typeType1.type(), typeType2.type());

      // Message, primitive, well-known, and wrapper type names must be equal to be equivalent.
      default:
        return type1.equals(type2);
    }
  }

  private static boolean isEqualOrLessSpecific(List<CelType> types1, List<CelType> types2) {
    if (types1.size() != types2.size()) {
      return false;
    }
    for (int i = 0; i < types1.size(); i++) {
      if (!isEqualOrLessSpecific(types1.get(i), types2.get(i))) {
        return false;
      }
    }
    return true;
  }

  /**
   * Check whether the type doesn't appear directly or transitively within other type. This is a
   * standard requirement for type unification, commonly referred to as the "occurs check".
   */
  private static boolean notReferencedIn(
      Map<CelType, CelType> subs, CelType type, CelType withinType, ComplexityBudget budget)
      throws TypeComplexityLimitExceededException {
    budget.consumeStep();
    withinType = resolve(subs, withinType);
    if (type.equals(withinType)) {
      return false;
    }

    if (withinType instanceof NullableType) {
      return notReferencedIn(subs, type, ((NullableType) withinType).targetType(), budget);
    }

    for (CelType param : withinType.parameters()) {
      if (!notReferencedIn(subs, type, param, budget)) {
        return false;
      }
    }
    return true;
  }

  /**
   * Apply substitution to given type, replacing all direct and indirect occurrences of bound type
   * parameters. Unbound type parameters are replaced by DYN if typeParamToDyn is true.
   *
   * @deprecated Use {@link #substitute(Map, CelType, boolean)} instead.
   */
  @Deprecated
  public static Type substitute(Map<Type, Type> subs, Type type, boolean typeParamToDyn) {
    ImmutableMap.Builder<CelType, CelType> subsMap = ImmutableMap.builder();
    for (Map.Entry<Type, Type> sub : subs.entrySet()) {
      subsMap.put(
          CelProtoTypes.typeToCelType(sub.getKey()), CelProtoTypes.typeToCelType(sub.getValue()));
    }
    return CelProtoTypes.celTypeToType(
        substitute(subsMap.buildOrThrow(), CelProtoTypes.typeToCelType(type), typeParamToDyn));
  }

  /**
   * Apply substitution to given type, replacing all direct and indirect occurrences of bound type
   * parameters. Unbound type parameters are replaced by DYN if typeParamToDyn is true.
   */
  public static CelType substitute(
      Map<CelType, CelType> subs, CelType type, boolean typeParamToDyn) {
    try {
      return internalSubstitute(
          subs, type, typeParamToDyn, /* typeParamKeysOnly= */ false, NodeBudget.UNBOUNDED);
    } catch (TypeComplexityLimitExceededException e) {
      throw new AssertionError(e);
    }
  }

  static CelType substituteTypeParams(
      Map<CelType, CelType> subs, CelType type, boolean typeParamToDyn, int maxTypeComplexity)
      throws TypeComplexityLimitExceededException {
    return internalSubstitute(
        subs,
        type,
        typeParamToDyn,
        /* typeParamKeysOnly= */ true,
        NodeBudget.create(maxTypeComplexity));
  }

  private static CelType internalSubstitute(
      Map<CelType, CelType> subs,
      CelType type,
      boolean typeParamToDyn,
      boolean typeParamKeysOnly,
      NodeBudget budget)
      throws TypeComplexityLimitExceededException {
    budget.consumeNode();
    if (typeParamKeysOnly) {
      // Skip hashing composite AutoValue types when subs only binds type-parameter keys.
      type = resolveTypeParam(subs, type);
    } else {
      while (subs.containsKey(type)) {
        type = subs.get(type);
      }
    }
    if (typeParamToDyn && isTypeParam(type)) {
      return SimpleType.DYN;
    }
    if (type instanceof NullableType) {
      return type;
    }
    switch (type.kind()) {
      case OPAQUE:
        if (type.parameters().isEmpty()) {
          return type;
        }
        ImmutableList.Builder<CelType> parameterTypes =
            ImmutableList.builderWithExpectedSize(type.parameters().size());
        for (int i = 0; i < type.parameters().size(); i++) {
          parameterTypes.add(
              internalSubstitute(
                  subs, type.parameters().get(i), typeParamToDyn, typeParamKeysOnly, budget));
        }

        if (type instanceof OptionalType) {
          return OptionalType.create(parameterTypes.build().get(0));
        }
        return OpaqueType.create(type.name(), parameterTypes.build());
      case LIST:
        if (!(type instanceof ListType) || !((ListType) type).hasElemType()) {
          return type;
        }
        ListType listType = (ListType) type;
        return ListType.create(
            internalSubstitute(
                subs, listType.elemType(), typeParamToDyn, typeParamKeysOnly, budget));
      case MAP:
        if (!(type instanceof MapType)) {
          return type;
        }
        MapType mapType = (MapType) type;
        return MapType.create(
            internalSubstitute(subs, mapType.keyType(), typeParamToDyn, typeParamKeysOnly, budget),
            internalSubstitute(
                subs, mapType.valueType(), typeParamToDyn, typeParamKeysOnly, budget));
      case TYPE:
        if (!(type instanceof TypeType)) {
          return type;
        }
        TypeType newType = (TypeType) type;
        return TypeType.create(
            internalSubstitute(subs, newType.type(), typeParamToDyn, typeParamKeysOnly, budget));
      default:
        return type;
    }
  }

  private Types() {}
}
