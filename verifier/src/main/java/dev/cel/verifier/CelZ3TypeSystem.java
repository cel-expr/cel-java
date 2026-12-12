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

import static com.google.common.collect.ImmutableList.toImmutableList;

import com.google.auto.value.AutoValue;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ObjectArrays;
import com.google.common.math.DoubleMath;
import com.google.common.primitives.UnsignedLongs;
import com.microsoft.z3.ArithExpr;
import com.microsoft.z3.ArrayExpr;
import com.microsoft.z3.BitVecNum;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.BoolSort;
import com.microsoft.z3.Constructor;
import com.microsoft.z3.Context;
import com.microsoft.z3.DatatypeSort;
import com.microsoft.z3.Expr;
import com.microsoft.z3.FPExpr;
import com.microsoft.z3.FPNum;
import com.microsoft.z3.FPSort;
import com.microsoft.z3.FuncDecl;
import com.microsoft.z3.IntExpr;
import com.microsoft.z3.IntNum;
import com.microsoft.z3.IntSort;
import com.microsoft.z3.Model;
import com.microsoft.z3.SeqExpr;
import com.microsoft.z3.SeqSort;
import com.microsoft.z3.Sort;
import dev.cel.common.internal.ProtoTimeUtils;
import dev.cel.common.internal.WellKnownProto;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Type system for mapping CEL values to Z3 expressions.
 *
 * <p><b>Thread Safety & Lifetime:</b> This class is <b>NOT thread-safe</b>. Its lifetime is
 * strictly bound to a single Z3 {@link Context} during a single verification run. Instances of this
 * class must <b>never</b> be cached, stored as fields, shared across threads, or reused across
 * multiple verification runs.
 *
 * <p>When implementing custom axioms via {@code CelZ3FunctionAxiom}, only use the instance provided
 * to {@code translateOverload} for the duration of that method call. Do not leak references to this
 * type system or its produced expressions outside of the overload translation.
 */
@SuppressWarnings({"unchecked", "rawtypes", "AvoidObjectArrays"}) // Z3 Java API uses raw types.
public final class CelZ3TypeSystem {

  /** Number of nanoseconds per second. */
  public static final long NANOS_PER_SECOND = 1_000_000_000L;

  private static final long MAX_UINT32 = 0xFFFFFFFFL;

  private static final String MIN_TIMESTAMP_NANOS =
      totalNanosString(ProtoTimeUtils.TIMESTAMP_SECONDS_MIN, 0);
  private static final String MAX_TIMESTAMP_NANOS =
      totalNanosString(ProtoTimeUtils.TIMESTAMP_SECONDS_MAX, ProtoTimeUtils.MAX_NANOS);
  private static final String MIN_INSTANT_NANOS =
      totalNanosString(Instant.MIN.getEpochSecond(), Instant.MIN.getNano());
  private static final String MAX_INSTANT_NANOS =
      totalNanosString(Instant.MAX.getEpochSecond(), Instant.MAX.getNano());
  private static final String MIN_TOTAL_DURATION_NANOS =
      totalNanosString(ProtoTimeUtils.DURATION_SECONDS_MIN, -ProtoTimeUtils.MAX_NANOS);
  private static final String MAX_TOTAL_DURATION_NANOS =
      totalNanosString(ProtoTimeUtils.DURATION_SECONDS_MAX, ProtoTimeUtils.MAX_NANOS);
  private static final String MIN_JAVA_DURATION_NANOS = totalNanosString(Long.MIN_VALUE, 0);
  private static final String MAX_JAVA_DURATION_NANOS =
      totalNanosString(Long.MAX_VALUE, ProtoTimeUtils.MAX_NANOS);
  private static final BigInteger MIN_INT64_BI = new BigInteger(CelNumericBounds.MIN_INT64);
  private static final BigInteger MAX_INT64_BI = new BigInteger(CelNumericBounds.MAX_INT64);
  private static final BigInteger MAX_UINT64_BI = new BigInteger(CelNumericBounds.MAX_UINT64);
  private static final BigInteger MIN_INSTANT_BI = new BigInteger(MIN_INSTANT_NANOS);
  private static final BigInteger MAX_INSTANT_BI = new BigInteger(MAX_INSTANT_NANOS);
  private static final BigInteger MIN_JAVA_DURATION_BI = new BigInteger(MIN_JAVA_DURATION_NANOS);
  private static final BigInteger MAX_JAVA_DURATION_BI = new BigInteger(MAX_JAVA_DURATION_NANOS);

  private static final String TYPE_CEL_VALUE = "CelValue";
  private static final String CONS_BOOL = "Bool";
  private static final String IS_BOOL = "isBool";
  private static final String GET_BOOL = "getBool";

  private static final String CONS_INT = "Int";
  private static final String IS_INT = "isInt";
  private static final String GET_INT = "getInt";

  private static final String CONS_UINT = "Uint";
  private static final String IS_UINT = "isUint";
  private static final String GET_UINT = "getUint";

  private static final String CONS_DOUBLE = "Double";
  private static final String IS_DOUBLE = "isDouble";
  private static final String GET_DOUBLE = "getDouble";

  private static final String CONS_STRING = "String";
  private static final String IS_STRING = "isString";
  private static final String GET_STRING = "getString";

  private static final String CONS_TYPE = "CelType";
  private static final String IS_TYPE = "isType";
  private static final String GET_TYPE = "getType";

  private static final String CONS_BYTES = "Bytes";
  private static final String IS_BYTES = "isBytes";
  private static final String GET_BYTES = "getBytes";

  private static final String CONS_TIMESTAMP = "Timestamp";
  private static final String IS_TIMESTAMP = "isTimestamp";
  private static final String GET_TIMESTAMP = "getTimestamp";

  private static final String CONS_DURATION = "Duration";
  private static final String IS_DURATION = "isDuration";
  private static final String GET_DURATION = "getDuration";

  private static final String CONS_ERROR = "CelError";
  private static final String IS_ERROR = "isError";

  private static final String CONS_UNKNOWN = "CelUnknown";
  private static final String IS_UNKNOWN = "isUnknown";
  private static final String GET_UNKNOWN = "getUnknownId";
  private static final String GENERIC_UNKNOWN_ID = "!generic_unknown";

  private static final String CONS_NULL = "CelNull";
  private static final String IS_NULL = "isNull";

  private static final String CONS_OPTIONAL = "Optional";
  private static final String IS_OPTIONAL = "isOptional";

  private static final String SORT_OPTIONAL_REF = "OptionalRef";
  private static final String GET_OPTIONAL_REF = "getOptionalRef";
  private static final String FUNC_OPT_VALUE = "opt_value";
  private static final String FUNC_OPT_OF_REF = "!optionalOfRef";

  private static final String SORT_LIST_REF = "ListRef";
  private static final String CONS_LIST = "List";
  private static final String IS_LIST = "isList";
  private static final String GET_LIST_REF = "getListRef";
  private static final String FUNC_AS_SEQ = "as_seq";

  private static final String SORT_MAP_REF = "MapRef";
  private static final String CONS_MAP = "Map";
  private static final String IS_MAP = "isMap";
  private static final String GET_MAP_REF = "getMapRef";

  private static final String FUNC_MAP_VALUES = "map_values";
  private static final String FUNC_MAP_KEYS = "map_keys";
  private static final String FUNC_MAP_PRESENCE = "map_presence";

  private static final String SORT_MESSAGE_REF = "MessageRef";
  private static final String CONS_MESSAGE = "Message";
  private static final String IS_MESSAGE = "isMessage";
  private static final String GET_MESSAGE_REF = "getMessageRef";

  private static final String FUNC_MSG_VALUES = "msg_values";
  private static final String FUNC_MSG_PRESENCE = "msg_presence";
  private static final String FUNC_MSG_TYPE_NAME = "msg_type_name";
  private static final String FUNC_NON_STRUCT_TYPE_NAME = "!non_struct_type_name";
  private static final String FUNC_HAS_TRUNCATED_TYPE_CONSTRAINT = "!has_truncated_type_constraint";
  private static final String FUNC_HAS_TRUNCATED_FIELD_RULE = "!has_truncated_field_rule";
  private static final String FUNC_HOLDS_EMPTY_MESSAGE = "!holds_empty_msg";
  private static final String CONST_EMPTY_AS_MAP = "!empty_as_map";
  private static final String FUNC_TRUNCATE_DOUBLE = "!truncate_double";
  private static final String FUNC_HAS_FRACTION = "!has_fraction";
  private static final String FUNC_NARROW_FLOAT = "!narrow_float";
  static final long JSON_MAX_INT = (1L << 53) - 1;
  private static final int MAX_INT_TO_JSON_POINT_REFINEMENTS = 2;
  private static final String FUNC_INT_TO_JSON_DOUBLE = "!int_to_json_double";

  private final Context ctx;
  private final Map<FuncDeclKey, FuncDecl<?>> funcDeclCache;

  private final DatatypeSort celValueSort;
  private final Constructor boolCons;
  private final Constructor intCons;
  private final Constructor uintCons;
  private final Constructor doubleCons;
  private final Constructor stringCons;
  private final Constructor bytesCons;
  private final Constructor typeCons;
  private final Constructor timestampCons;
  private final Constructor durationCons;
  private final Constructor errorCons;
  private final Constructor unknownCons;
  private final Constructor nullCons;
  private final Constructor optionalCons;

  private final Sort unknownIdSort;
  private final Sort optionalRefSort;
  private final FuncDecl<?> optionalValueFunc;
  private final FuncDecl<?> optionalOfRefFunc;

  private final Sort listRefSort;
  private final Constructor listCons;
  private final FuncDecl<?> asSeqFunc;

  private final Sort mapRefSort;
  private final Constructor mapCons;
  private final FuncDecl mapValuesFunc;
  private final FuncDecl mapKeysFunc;
  private final FuncDecl mapPresenceFunc;

  private final Sort messageRefSort;
  private final Constructor messageCons;
  private final FuncDecl msgValuesFunc;
  private final FuncDecl msgPresenceFunc;
  private final FuncDecl msgTypeNameFunc;
  private final FuncDecl<BoolSort> nonStructTypeNameFunc;
  private final FuncDecl<?> hasTruncatedTypeConstraintFunc;
  private final FuncDecl<?> hasTruncatedFieldRuleFunc;
  private final FuncDecl<?> holdsEmptyMessageFunc;
  private final BoolExpr emptyAsMap;
  private final FuncDecl<IntSort> truncateDoubleFunc;
  private final FuncDecl<BoolSort> hasFractionFunc;
  private final FuncDecl<FPSort> narrowFloatFunc;
  private final FuncDecl<?> intToJsonDoubleFunc;
  // Doubles whose truncation and fraction are still uninterpreted, in order of first use.
  private final Set<FPExpr> undefinedDoubles;
  // Doubles that already received one cheap point lemma before escalating to full bv2int/fpa2bv.
  private final Set<FPExpr> pointRefinedDoubles;
  // Doubles whose float32 narrowing is still uninterpreted, mapped to when they are active.
  private final Map<FPExpr, BoolExpr> undefinedFloats;
  // Floats that received one point lemma before escalating to full fpa2bv bit-blasting.
  private final Set<FPExpr> pointRefinedFloats;
  private final Map<IntExpr, BoolExpr> undefinedIntToJsonDoubles;
  private final Map<IntExpr, Integer> pointRefinedIntToJsonDoubles;
  // The names of the runtime types the environment declares.
  private final ImmutableSet<String> typeNames;
  // Valid values that preferKnownTypeNamesOver may still steer away from unknown type names,
  // mapped to when they are active.
  private final Map<Expr<?>, BoolExpr> unrestrictedTypeValues;
  private final Set<Expr<?>> unrestrictedMapValues;
  private final Set<Expr<?>> uncanonicalizedMapValues;
  private final Set<Expr<?>> unrestrictedScalarValues;
  private final Set<Expr<?>> canonicalizedNaNs;
  private final Set<Expr<?>> emptyMessageCandidates;
  private final Set<Expr<?>> emptyMessageChecked;
  private final Set<Expr<?>> mapRefs;
  private final Set<ImmutableList<Expr<?>>> assertedMapExtPairs;
  private final Expr<?> emptyMessageRef;
  private final List<BoolExpr> mapExtensionalityConditions;

  private final boolean parameterizeUnknowns;
  private boolean hasValidStructTypeConstraint;

  public Expr<?> mkListRefConst(String prefix) {
    return ctx.mkFreshConst(prefix, listRefSort);
  }

  public Expr<?> mkMapRefConst(String prefix) {
    return ctx.mkFreshConst(prefix, mapRefSort);
  }

  public Expr<?> mkMessageRefConst(String prefix) {
    return ctx.mkFreshConst(prefix, messageRefSort);
  }

  /**
   * Interns and retrieves a Z3 function declaration by name and signature.
   *
   * <p>Repeated calls with the same name will return the same cached {@link FuncDecl} instance,
   * avoiding redundant JNI calls to Z3.
   */
  public FuncDecl<?> internFuncDecl(String name, Sort[] domain, Sort range) {
    FuncDeclKey cacheKey = FuncDeclKey.create(name, domain, range);
    return funcDeclCache.computeIfAbsent(cacheKey, k -> ctx.mkFuncDecl(name, domain, range));
  }

  /** Gets the underlying Z3 datatype sort representing a CEL value. */
  public DatatypeSort celValueSort() {
    return celValueSort;
  }

  public Context ctx() {
    return ctx;
  }

  /** Gets the uninterpreted sort used as a reference to a list. */
  public Sort listRefSort() {
    return listRefSort;
  }

  Constructor boolCons() {
    return boolCons;
  }

  Constructor intCons() {
    return intCons;
  }

  Constructor uintCons() {
    return uintCons;
  }

  Constructor doubleCons() {
    return doubleCons;
  }

  Constructor stringCons() {
    return stringCons;
  }

  Constructor bytesCons() {
    return bytesCons;
  }

  Constructor typeCons() {
    return typeCons;
  }

  Constructor timestampCons() {
    return timestampCons;
  }

  Constructor durationCons() {
    return durationCons;
  }

  Constructor optionalCons() {
    return optionalCons;
  }

  Constructor errorCons() {
    return errorCons;
  }

  Constructor nullCons() {
    return nullCons;
  }

  Constructor unknownCons() {
    return unknownCons;
  }

  /** Creates a CelValue containing a boolean. */
  public Expr<?> mkBool(boolean val) {
    return ctx.mkApp(boolCons.ConstructorDecl(), ctx.mkBool(val));
  }

  /** Wraps a Z3 boolean expression into a CelValue. */
  public Expr<?> wrapBool(Expr<?> expr) {
    return ctx.mkApp(boolCons.ConstructorDecl(), expr);
  }

  /** Wraps a Z3 integer expression into a CelValue. */
  public Expr<?> wrapInt(IntExpr expr) {
    return ctx.mkApp(intCons.ConstructorDecl(), expr);
  }

  /** Wraps a Z3 string expression into a CelValue. */
  public Expr<?> wrapString(Expr<?> expr) {
    return ctx.mkApp(stringCons.ConstructorDecl(), expr);
  }

  /** Wraps a Z3 unsigned integer expression into a CelValue. */
  public Expr<?> wrapUint(IntExpr expr) {
    return ctx.mkApp(uintCons.ConstructorDecl(), expr);
  }

  /** Wraps a Z3 double (floating-point) expression into a CelValue. */
  public Expr<?> wrapDouble(FPExpr expr) {
    // CEL has a single NaN, but Z3 can model distinct NaN terms as distinct values.
    return ctx.mkApp(
        doubleCons.ConstructorDecl(),
        ctx.mkITE(ctx.mkFPIsNaN(expr), ctx.mkFPNaN(ctx.mkFPSortDouble()), expr));
  }

  /** Wraps a Z3 bytes sequence expression into a CelValue. */
  public Expr<?> wrapBytes(Expr<?> expr) {
    return ctx.mkApp(bytesCons.ConstructorDecl(), expr);
  }

  /** Wraps a Z3 integer expression into a timestamp CelValue. */
  public Expr<?> wrapTimestamp(IntExpr expr) {
    return ctx.mkApp(timestampCons.ConstructorDecl(), expr);
  }

  /** Wraps a Z3 integer expression into a duration CelValue. */
  public Expr<?> wrapDuration(IntExpr expr) {
    return ctx.mkApp(durationCons.ConstructorDecl(), expr);
  }

  /** Creates a CelValue containing an integer. */
  public Expr<?> mkInt(long val) {
    return ctx.mkApp(intCons.ConstructorDecl(), ctx.mkInt(Long.toString(val)));
  }

  /** Creates a CelValue containing an unsigned integer from a string representation. */
  public Expr<?> mkUint(String val) {
    return ctx.mkApp(uintCons.ConstructorDecl(), ctx.mkInt(val));
  }

  /** Creates a CelValue containing an unsigned integer. */
  public Expr<?> mkUint(long val) {
    return mkUint(UnsignedLongs.toString(val));
  }

  /** Creates a CelValue containing a double. */
  public Expr<?> mkDouble(double val) {
    return ctx.mkApp(doubleCons.ConstructorDecl(), mkFpDouble(val));
  }

  public FPExpr mkFpDouble(double val) {
    return ctx.mkFP(val, ctx.mkFPSortDouble());
  }

  /** Whether the given CelValue is the bool true. */
  BoolExpr isTrue(Expr<?> celValue) {
    return ctx.mkAnd(isBool(celValue), (BoolExpr) unwrapBool(celValue));
  }

  /** Checks if the given CelValue is a double. */
  public BoolExpr isDouble(Expr<?> val) {
    return (BoolExpr) ctx.mkApp(doubleCons.getTesterDecl(), val);
  }

  /** Extracts the double reference from a double CelValue. */
  public FPExpr getDouble(Expr<?> val) {
    return (FPExpr) ctx.mkApp(doubleCons.getAccessorDecls()[0], val);
  }

  /**
   * Returns a Z3 boolean expression asserting structural equality between two CEL values.
   *
   * <p>In CEL, equality for collections and messages is structural (comparing contents), whereas Z3
   * models them as uninterpreted references. This method explicitly unrolls the equality check into
   * their underlying Z3 sequences, arrays, and properties, and strictly enforces IEEE-754 semantics
   * for floating-point comparisons.
   */
  public BoolExpr getStructuralEquality(Expr<?> arg0, Expr<?> arg1) {
    // Lists are backed by Z3 Sequences. We assert equality on the underlying Seq objects.
    BoolExpr isListEq = ctx.mkAnd(isList(arg0), isList(arg1));
    BoolExpr seqEq = ctx.mkEq(getSeq(getListRef(arg0)), getSeq(getListRef(arg1)));

    BoolExpr isMapEq = ctx.mkAnd(isMap(arg0), isMap(arg1));

    // Messages are backed by Z3 Arrays for field values and presence, plus a type name.
    // Two messages are equal if their type names, presence arrays, and value arrays match.
    BoolExpr isMsgEq = ctx.mkAnd(isMessage(arg0), isMessage(arg1));
    Expr<?> msgRef0 = getMessageRef(arg0);
    Expr<?> msgRef1 = getMessageRef(arg1);

    BoolExpr msgTypeNameEq = ctx.mkEq(getMsgTypeName(msgRef0), getMsgTypeName(msgRef1));
    BoolExpr msgValuesEq = ctx.mkEq(getMsgValues(msgRef0), getMsgValues(msgRef1));
    BoolExpr msgPresenceEq = ctx.mkEq(getMsgPresence(msgRef0), getMsgPresence(msgRef1));
    // TODO: Model CelOptions.enableProtoDifferencerEquality (IEEE-754 float fields).
    BoolExpr msgEq = ctx.mkAnd(msgTypeNameEq, msgValuesEq, msgPresenceEq);

    // Doubles must be compared using native floating-point equality to follow IEEE-754.
    // Z3's structural mkEq evaluates NaN == NaN as true and 0.0 == -0.0 as false.
    BoolExpr isDoubleEq = ctx.mkAnd(isDouble(arg0), isDouble(arg1));
    BoolExpr doubleEq = ctx.mkFPEq(getDouble(arg0), getDouble(arg1));

    // For primitives, generic equality matches the direct Z3 datatype wrapper.
    BoolExpr genericEq = ctx.mkEq(arg0, arg1);
    return (BoolExpr)
        CelZ3Exprs.SwitchBuilder.newBuilder(ctx)
            .addCase(isListEq, seqEq)
            .addCase(isMapEq, mapEntriesEqual(arg0, arg1))
            .addCase(isMsgEq, msgEq)
            .addCase(isDoubleEq, doubleEq)
            .build(genericEq);
  }

  /** Returns whether two maps have the same presence, values, and size, in any key order. */
  BoolExpr mapEntriesEqual(Expr<?> map0, Expr<?> map1) {
    Expr<?> mapRef0 = getMapRef(map0);
    Expr<?> mapRef1 = getMapRef(map1);
    return ctx.mkAnd(
        ctx.mkEq(getMapPresence(mapRef0), getMapPresence(mapRef1)),
        ctx.mkEq(getMapValues(mapRef0), getMapValues(mapRef1)),
        ctx.mkEq(ctx.mkLength(getMapKeys(mapRef0)), ctx.mkLength(getMapKeys(mapRef1))));
  }

  /** Creates a CelValue containing a string. */
  public Expr<?> mkString(String val) {
    return ctx.mkApp(stringCons.ConstructorDecl(), ctx.mkString(val));
  }

  /** Creates a CelValue for the type named {@code name}. */
  public Expr<?> mkType(String name) {
    return wrapType(ctx.mkString(name));
  }

  /** Wraps a Z3 string type name into a CelValue type. */
  public Expr<?> wrapType(Expr<?> name) {
    return ctx.mkApp(typeCons.ConstructorDecl(), name);
  }

  /** Checks if the given CelValue is a type. */
  public BoolExpr isType(Expr<?> val) {
    return (BoolExpr) ctx.mkApp(typeCons.getTesterDecl(), val);
  }

  /** Creates a CelValue containing bytes. */
  public Expr<?> mkBytes(String val) {
    return ctx.mkApp(bytesCons.ConstructorDecl(), ctx.mkString(val));
  }

  Expr<?> wrap(Constructor cons, Expr<?> expr) {
    return ctx.mkApp(cons.ConstructorDecl(), expr);
  }

  /** Creates a CelValue representing an error. */
  public Expr<?> mkError() {
    return ctx.mkConst(errorCons.ConstructorDecl());
  }

  /** Creates a CelValue representing null. */
  public Expr<?> mkNull() {
    return ctx.mkConst(nullCons.ConstructorDecl());
  }

  /** Creates a CelValue representing an unknown value. */
  public Expr<?> mkUnknown() {
    return mkUnknown(ctx.mkConst(GENERIC_UNKNOWN_ID, unknownIdSort));
  }

  /** Creates a CelValue representing an unknown value with a specific ID. */
  private Expr<?> mkUnknown(Expr<?> unknownId) {
    return ctx.mkApp(unknownCons.ConstructorDecl(), unknownId);
  }

  /**
   * Creates an unknown whose ID is the uninterpreted function {@code name} applied to {@code args},
   * so that EUF only equates unknowns produced by the same operation over the same arguments.
   */
  Expr<?> mkParameterizedUnknown(String name, List<Expr<?>> args) {
    Sort[] domain = new Sort[args.size()];
    Arrays.fill(domain, celValueSort());
    FuncDecl<?> uf = internFuncDecl(name, domain, unknownIdSort);
    return mkUnknown(ctx.mkApp(uf, args.toArray(new Expr<?>[0])));
  }

  boolean isParameterizingUnknowns() {
    return parameterizeUnknowns;
  }

  /**
   * Wraps the result in an ITE expression that short-circuits to Unknown, or else Error, if any of
   * {@code checkArgs} evaluates to Unknown or Error.
   *
   * @param opName names the operation when unknowns are parameterized
   * @param checkArgs the arguments that may evaluate to Unknown or Error
   * @param allArgs the terms keying the parameterized unknown: every operand, including any omitted
   *     from {@code checkArgs}
   */
  Expr<?> propagateErrorAndUnknown(
      String opName, Expr<?> result, List<Expr<?>> checkArgs, List<Expr<?>> allArgs) {
    if (checkArgs.isEmpty()) {
      return result;
    }
    BoolExpr[] errors = new BoolExpr[checkArgs.size()];
    BoolExpr[] unknowns = new BoolExpr[checkArgs.size()];
    for (int i = 0; i < checkArgs.size(); i++) {
      errors[i] = isError(checkArgs.get(i));
      unknowns[i] = isUnknown(checkArgs.get(i));
    }
    // Equivalence checks compare unknowns, which may stand in for truncated values that differ, so
    // they must not equate unknowns derived from different inputs. The other checks only observe
    // whether a value is unknown, so the generic unknown suffices for them.
    Expr<?> unknownResult =
        parameterizeUnknowns ? mkParameterizedUnknown(opName, allArgs) : mkUnknown();
    BoolExpr hasError = ctx.mkOr(errors);
    BoolExpr hasUnknown = ctx.mkOr(unknowns);
    // Unknowns have higher precedence than error
    return CelZ3Exprs.SwitchBuilder.newBuilder(ctx)
        .addCase(hasUnknown, unknownResult)
        .addCase(hasError, mkError())
        .build(result);
  }

  /**
   * Wraps the result in an ITE expression that short-circuits to Error if any of the provided
   * runtime error conditions are true.
   */
  public Expr<?> withRuntimeError(
      Expr<?> result, BoolExpr firstCondition, BoolExpr... remainingConditions) {
    BoolExpr condition =
        remainingConditions.length == 0
            ? firstCondition
            : ctx.mkOr(ObjectArrays.concat(firstCondition, remainingConditions));
    return ctx.mkITE(condition, mkError(), result);
  }

  /** Checks if the given CelValue is an error. */
  public BoolExpr isError(Expr<?> val) {
    return (BoolExpr) ctx.mkApp(errorCons.getTesterDecl(), val);
  }

  /** Checks if the given CelValue is an unknown value. */
  public BoolExpr isUnknown(Expr<?> val) {
    return (BoolExpr) ctx.mkApp(unknownCons.getTesterDecl(), val);
  }

  /** Checks if the given CelValue is either an error or an unknown value. */
  public BoolExpr isErrorOrUnknown(Expr<?> val) {
    return ctx.mkOr(isError(val), isUnknown(val));
  }

  /** Checks if the given CelValue is a boolean. */
  public BoolExpr isBool(Expr<?> val) {
    return (BoolExpr) ctx.mkApp(boolCons.getTesterDecl(), val);
  }

  /** Extracts the Z3 boolean expression from a boolean CelValue. */
  public Expr<?> unwrapBool(Expr<?> val) {
    return ctx.mkApp(boolCons.getAccessorDecls()[0], val);
  }

  /** Creates a CelValue representing optional.none(). */
  public Expr<?> mkOptionalNone() {
    return ctx.mkApp(optionalCons.ConstructorDecl(), mkNoneOptionalRef());
  }

  /** Gets the globally unique constant representing the reference of an empty optional. */
  public Expr<?> mkNoneOptionalRef() {
    return ctx.mkConst("!optionalNoneRef", optionalRefSort);
  }

  /** Creates a CelValue representing optional.of(ref). */
  public Expr<?> mkOptionalOf(Expr<?> ref) {
    return ctx.mkApp(optionalCons.ConstructorDecl(), ref);
  }

  /** Gets the uninterpreted function used to compute the optional reference for a given value. */
  public FuncDecl<?> optionalOfRefFunc() {
    return optionalOfRefFunc;
  }

  /** Checks if the given CelValue is an optional. */
  public BoolExpr isOptional(Expr<?> val) {
    return (BoolExpr) ctx.mkApp(optionalCons.getTesterDecl(), val);
  }

  /** Extracts the OptionalRef expression from an optional CelValue. */
  public Expr<?> getOptionalRef(Expr<?> val) {
    return ctx.mkApp(optionalCons.getAccessorDecls()[0], val);
  }

  /** Whether {@code func} is the accessor {@link #getOptionalRef} applies. */
  boolean isOptionalRefAccessor(FuncDecl<?> func) {
    return func.equals(optionalCons.getAccessorDecls()[0]);
  }

  /** Checks if the given optional reference contains a value. */
  public BoolExpr optHasValue(Expr<?> optRef) {
    return ctx.mkNot(ctx.mkEq(optRef, mkNoneOptionalRef()));
  }

  /** Gets the value of the optional from its reference. */
  public Expr<?> getOptionalValue(Expr<?> optRef) {
    return ctx.mkApp(optionalValueFunc, optRef);
  }

  /** Checks if the given CelValue is an integer. */
  public BoolExpr isInt(Expr<?> val) {
    return (BoolExpr) ctx.mkApp(intCons.getTesterDecl(), val);
  }

  /** Extracts the integer expression from an integer CelValue. */
  public IntExpr getInt(Expr<?> val) {
    return (IntExpr) ctx.mkApp(intCons.getAccessorDecls()[0], val);
  }

  /** Checks if the given CelValue is an unsigned integer. */
  public BoolExpr isUint(Expr<?> val) {
    return (BoolExpr) ctx.mkApp(uintCons.getTesterDecl(), val);
  }

  /** Extracts the integer expression from an unsigned integer CelValue. */
  public IntExpr getUint(Expr<?> val) {
    return (IntExpr) ctx.mkApp(uintCons.getAccessorDecls()[0], val);
  }

  /** Checks if the given CelValue is a timestamp. */
  public BoolExpr isTimestamp(Expr<?> val) {
    return (BoolExpr) ctx.mkApp(timestampCons.getTesterDecl(), val);
  }

  /** Extracts the integer expression from a timestamp CelValue. */
  public IntExpr getTimestamp(Expr<?> val) {
    return (IntExpr) ctx.mkApp(timestampCons.getAccessorDecls()[0], val);
  }

  /** Checks if the given CelValue is a duration. */
  public BoolExpr isDuration(Expr<?> val) {
    return (BoolExpr) ctx.mkApp(durationCons.getTesterDecl(), val);
  }

  /** Extracts the integer expression from a duration CelValue. */
  public IntExpr getDuration(Expr<?> val) {
    return (IntExpr) ctx.mkApp(durationCons.getAccessorDecls()[0], val);
  }

  /** Checks if the given CelValue is a string. */
  public BoolExpr isString(Expr<?> val) {
    return (BoolExpr) ctx.mkApp(stringCons.getTesterDecl(), val);
  }

  /** Checks if the given CelValue is bytes. */
  public BoolExpr isBytes(Expr<?> val) {
    return (BoolExpr) ctx.mkApp(bytesCons.getTesterDecl(), val);
  }

  /** Extracts the Z3 sequence expression from a string CelValue. */
  public Expr<?> getString(Expr<?> val) {
    return ctx.mkApp(stringCons.getAccessorDecls()[0], val);
  }

  /** Extracts the Z3 sequence expression from a bytes CelValue. */
  public Expr<?> getBytes(Expr<?> val) {
    return ctx.mkApp(bytesCons.getAccessorDecls()[0], val);
  }

  /** Checks if the given CelValue is a valid primitive map key type. */
  public BoolExpr isPrimitiveKey(Expr<?> val) {
    return ctx.mkOr(isBool(val), isInt(val), isUint(val), isString(val), isBytes(val));
  }

  /** Checks if the given CelValue is a struct (message). */
  public BoolExpr isStruct(Expr<?> val) {
    return isMessage(val);
  }

  /** Returns whether {@code typeName} is a non-struct runtime type name. */
  BoolExpr isNonStructTypeName(String typeName) {
    return (BoolExpr) ctx.mkApp(nonStructTypeNameFunc, ctx.mkString(typeName));
  }

  boolean hasValidStructTypeConstraint() {
    return hasValidStructTypeConstraint;
  }

  /**
   * Returns a constraint forbidding {@code val} from taking a non-struct runtime type name if it is
   * a struct.
   */
  public BoolExpr isValidStructTypeName(Expr<?> val) {
    hasValidStructTypeConstraint = true;
    return ctx.mkImplies(
        isStruct(val),
        ctx.mkNot(ctx.mkApp(nonStructTypeNameFunc, getMsgTypeName(getMessageRef(val)))));
  }

  /** Checks if the given CelValue is null. */
  public BoolExpr isNull(Expr<?> val) {
    return (BoolExpr) ctx.mkApp(nullCons.getTesterDecl(), val);
  }

  /** Wraps a list reference into a CelValue. */
  public Expr<?> wrapList(Expr<?> listRef) {
    return ctx.mkApp(listCons.ConstructorDecl(), listRef);
  }

  Constructor listCons() {
    return listCons;
  }

  /** Checks if the given CelValue is a list. */
  public BoolExpr isList(Expr<?> val) {
    return (BoolExpr) ctx.mkApp(listCons.getTesterDecl(), val);
  }

  /** Extracts the list reference from a list CelValue. */
  public Expr<?> getListRef(Expr<?> val) {
    return ctx.mkApp(listCons.getAccessorDecls()[0], val);
  }

  /** Gets the sequence expression corresponding to the given list reference. */
  public SeqExpr<?> getSeq(Expr<?> listRef) {
    return (SeqExpr<?>) ctx.mkApp(asSeqFunc, listRef);
  }

  /** Gets the uninterpreted sort used as a reference to a map. */
  public Sort mapRefSort() {
    return mapRefSort;
  }

  Constructor mapCons() {
    return mapCons;
  }

  /** Wraps a map reference into a CelValue. */
  public Expr<?> wrapMap(Expr<?> mapRef) {
    return ctx.mkApp(mapCons.ConstructorDecl(), mapRef);
  }

  /** Checks if the given CelValue is a map. */
  public BoolExpr isMap(Expr<?> val) {
    return (BoolExpr) ctx.mkApp(mapCons.getTesterDecl(), val);
  }

  /** Extracts the map reference from a map CelValue. */
  public Expr<?> getMapRef(Expr<?> val) {
    return ctx.mkApp(mapCons.getAccessorDecls()[0], val);
  }

  /** Gets the array of values corresponding to the given map reference. */
  public Expr<?> getMapValues(Expr<?> mapRef) {
    return ctx.mkApp(mapValuesFunc, mapRef);
  }

  Expr<?> getMapValue(Expr<?> mapRef, Expr<?> key) {
    return ctx.mkSelect((ArrayExpr) getMapValues(mapRef), key);
  }

  /** Gets the sequence of keys corresponding to the given map reference. */
  public SeqExpr<?> getMapKeys(Expr<?> mapRef) {
    return (SeqExpr<?>) ctx.mkApp(mapKeysFunc, mapRef);
  }

  /** Gets the presence array corresponding to the given map reference. */
  public Expr<?> getMapPresence(Expr<?> mapRef) {
    return ctx.mkApp(mapPresenceFunc, mapRef);
  }

  /** Gets the uninterpreted sort used as a reference to a message. */
  public Sort messageRefSort() {
    return messageRefSort;
  }

  Constructor messageCons() {
    return messageCons;
  }

  /** Wraps a message reference into a CelValue. */
  public Expr<?> wrapMessage(Expr<?> msgRef) {
    return ctx.mkApp(messageCons.ConstructorDecl(), msgRef);
  }

  /** Checks if the given CelValue is a message. */
  public BoolExpr isMessage(Expr<?> val) {
    return (BoolExpr) ctx.mkApp(messageCons.getTesterDecl(), val);
  }

  /** Extracts the message reference from a message CelValue. */
  public Expr<?> getMessageRef(Expr<?> val) {
    return ctx.mkApp(messageCons.getAccessorDecls()[0], val);
  }

  /** Gets the array of field values corresponding to the given message reference. */
  public Expr<?> getMsgValues(Expr<?> msgRef) {
    return ctx.mkApp(msgValuesFunc, msgRef);
  }

  Expr<?> getMsgFieldValue(Expr<?> msgRef, String field) {
    return ctx.mkSelect((ArrayExpr) getMsgValues(msgRef), ctx.mkString(field));
  }

  /** Gets the presence array corresponding to the given message reference. */
  public Expr<?> getMsgPresence(Expr<?> msgRef) {
    return ctx.mkApp(msgPresenceFunc, msgRef);
  }

  /** Gets the type name string expression corresponding to the given message reference. */
  public Expr<?> getMsgTypeName(Expr<?> msgRef) {
    return ctx.mkApp(msgTypeNameFunc, msgRef);
  }

  /**
   * Whether {@code val} is, or was built from, a container whose type constraint was truncated at
   * the unroll limit, so it may hold elements that do not conform to their static type. This is
   * uninterpreted, but forced by the type constraints of containers longer than the limit, and
   * propagated to containers built from them.
   */
  BoolExpr hasTruncatedTypeConstraint(Expr<?> val) {
    return (BoolExpr) ctx.mkApp(hasTruncatedTypeConstraintFunc, val);
  }

  /** Whether {@code val} holds or embeds a selected field whose element rule was truncated. */
  BoolExpr hasTruncatedFieldRule(Expr<?> val) {
    return (BoolExpr) ctx.mkApp(hasTruncatedFieldRuleFunc, val);
  }

  BoolExpr emptyAsMap() {
    return emptyAsMap;
  }

  Expr<?> emptyMessage() {
    return wrapMessage(emptyMessageRef);
  }

  BoolExpr emptyMessageDefinition() {
    return ctx.mkAnd(
        ctx.mkEq(
            getMsgPresence(emptyMessageRef), ctx.mkConstArray(ctx.getStringSort(), ctx.mkFalse())),
        ctx.mkEq(getMsgValues(emptyMessageRef), ctx.mkConstArray(ctx.getStringSort(), mkUnknown())),
        ctx.mkEq(getMsgTypeName(emptyMessageRef), ctx.mkString(WellKnownProto.EMPTY.typeName())));
  }

  BoolExpr holdsEmptyMessage(Expr<?> val) {
    return (BoolExpr) ctx.mkApp(holdsEmptyMessageFunc, val);
  }

  BoolExpr isEmptyMapRef(Expr<?> mapRef) {
    return ctx.mkAnd(
        ctx.mkEq(getMapKeys(mapRef), ctx.mkEmptySeq(ctx.mkSeqSort(celValueSort))),
        ctx.mkEq(getMapPresence(mapRef), ctx.mkConstArray(celValueSort, ctx.mkFalse())),
        ctx.mkEq(getMapValues(mapRef), ctx.mkConstArray(celValueSort, mkUnknown())));
  }

  BoolExpr isEmptyMap(Expr<?> val) {
    return ctx.mkAnd(isMap(val), isEmptyMapRef(getMapRef(val)));
  }

  /** Checks if the given arithmetic expression overflows a 64-bit integer. */
  public BoolExpr checkIntOverflow(ArithExpr result) {
    return ctx.mkOr(
        ctx.mkGt(result, ctx.mkInt(CelNumericBounds.MAX_INT64)),
        ctx.mkLt(result, ctx.mkInt(CelNumericBounds.MIN_INT64)));
  }

  /** Returns whether {@code val}, if an int, fits in a signed 32-bit integer. */
  BoolExpr inInt32Range(Expr<?> val) {
    IntExpr intVal = getInt(val);
    return ctx.mkImplies(
        isInt(val),
        ctx.mkAnd(
            ctx.mkGe(intVal, ctx.mkInt(Integer.MIN_VALUE)),
            ctx.mkLe(intVal, ctx.mkInt(Integer.MAX_VALUE))));
  }

  /** Returns whether {@code val}, if a uint, fits in an unsigned 32-bit integer. */
  BoolExpr inUint32Range(Expr<?> val) {
    IntExpr uintVal = getUint(val);
    return ctx.mkImplies(
        isUint(val),
        ctx.mkAnd(ctx.mkGe(uintVal, ctx.mkInt(0)), ctx.mkLe(uintVal, ctx.mkInt(MAX_UINT32))));
  }

  /**
   * Checks if the given nanosecond arithmetic expression overflows CEL Timestamp bounds ({@code
   * [0001-01-01T00:00:00Z, 9999-12-31T23:59:59.999999999Z]}).
   */
  public BoolExpr checkTimestampOverflow(ArithExpr result) {
    return ctx.mkOr(
        ctx.mkGt(result, ctx.mkInt(MAX_TIMESTAMP_NANOS)),
        ctx.mkLt(result, ctx.mkInt(MIN_TIMESTAMP_NANOS)));
  }

  /**
   * Checks if the given nanosecond arithmetic expression overflows CEL Duration bounds ({@code
   * [-315576000000.999999999s, 315576000000.999999999s]}).
   */
  public BoolExpr checkDurationOverflow(ArithExpr result) {
    return ctx.mkOr(
        ctx.mkGt(result, ctx.mkInt(MAX_TOTAL_DURATION_NANOS)),
        ctx.mkLt(result, ctx.mkInt(MIN_TOTAL_DURATION_NANOS)));
  }

  BoolExpr isValidTimestamp(Expr<?> val, boolean boundTimes) {
    IntExpr ts = getTimestamp(val);
    return boundTimes
        ? ctx.mkNot(checkTimestampOverflow(ts))
        : ctx.mkAnd(
            ctx.mkGe(ts, ctx.mkInt(MIN_INSTANT_NANOS)), ctx.mkLe(ts, ctx.mkInt(MAX_INSTANT_NANOS)));
  }

  BoolExpr isValidDuration(Expr<?> val, boolean boundTimes) {
    IntExpr dur = getDuration(val);
    return boundTimes
        ? ctx.mkNot(checkDurationOverflow(dur))
        : ctx.mkAnd(
            ctx.mkGe(dur, ctx.mkInt(MIN_JAVA_DURATION_NANOS)),
            ctx.mkLe(dur, ctx.mkInt(MAX_JAVA_DURATION_NANOS)));
  }

  void trackEmptyMessageCandidate(Expr<?> val) {
    emptyMessageCandidates.add(val);
  }

  private BoolExpr isValidIntAndUint(Expr<?> val) {
    return ctx.mkAnd(
        ctx.mkImplies(isInt(val), ctx.mkNot(checkIntOverflow(getInt(val)))),
        ctx.mkImplies(isUint(val), ctx.mkNot(checkUintOverflow(getUint(val)))));
  }

  /**
   * Returns whether {@code val} holds a value CEL can produce for its kind, deferring unbounded
   * time and NaN canonicalization checks when {@code !boundTimes}.
   */
  BoolExpr isValidDynamicScalar(Expr<?> val, boolean boundTimes, BoolExpr guard) {
    trackScalar(val, guard);
    if (!boundTimes) {
      return isValidIntAndUint(val);
    }
    return ctx.mkAnd(
        isValidIntAndUint(val),
        ctx.mkImplies(
            ctx.mkAnd(isDouble(val), ctx.mkFPIsNaN(getDouble(val))),
            ctx.mkEq(val, wrapDouble(getDouble(val)))),
        ctx.mkImplies(isTimestamp(val), isValidTimestamp(val, /* boundTimes= */ true)),
        ctx.mkImplies(isDuration(val), isValidDuration(val, /* boundTimes= */ true)));
  }

  /** Defers all scalar range and NaN checks on {@code val} until contradicted by a model. */
  void trackScalar(Expr<?> val, BoolExpr guard) {
    unrestrictedTypeValues.merge(val, guard, (a, b) -> CelZ3Exprs.mkOrFlattened(ctx, a, b));
    unrestrictedScalarValues.add(val);
    unrestrictedMapValues.add(val);
    uncanonicalizedMapValues.add(val);
  }

  /**
   * Returns whether {@code val} is a CEL value: neither an error nor unknown, and in range. A
   * timestamp or duration unpacked from a {@code google.protobuf.Any} may lie outside CEL's bounds.
   */
  BoolExpr isValidValue(Expr<?> val, BoolExpr guard) {
    return ctx.mkAnd(
        ctx.mkNot(isErrorOrUnknown(val)),
        isValidDynamicScalar(val, /* boundTimes= */ false, guard));
  }

  /**
   * Returns the keys a lookup of {@code key} (already a valid map key, so never a double) finds:
   * {@code key} itself, and its numeric counterparts across int and uint.
   */
  ImmutableList<EqualKey> equalMapKeys(Expr<?> key) {
    ImmutableList.Builder<EqualKey> keys = ImmutableList.builder();
    keys.add(EqualKey.create(key, ctx.mkTrue()));
    BoolExpr isInt = isInt(key);
    addEqualKey(keys, wrapUint(getInt(key)), ctx.mkAnd(isInt, ctx.mkGe(getInt(key), ctx.mkInt(0))));
    BoolExpr isUint = isUint(key);
    addEqualKey(
        keys,
        wrapInt(getUint(key)),
        ctx.mkAnd(isUint, ctx.mkLe(getUint(key), ctx.mkInt(CelNumericBounds.MAX_INT64))));
    return keys.build();
  }

  /**
   * Returns the keys a lookup of {@code key} in a map finds, as {@code RuntimeEquality.findInMap}
   * does: {@code key} itself, and its numeric counterparts across int, uint, and double.
   */
  ImmutableList<EqualKey> equalKeys(Expr<?> key) {
    ImmutableList.Builder<EqualKey> keys =
        ImmutableList.<EqualKey>builder().addAll(equalMapKeys(key));
    // Performance only: a key that can't be a double needs no truncation.
    BoolExpr isDouble = isDouble(key);
    if (!isDouble.simplify().isFalse()) {
      FPExpr d = (FPExpr) ctx.mkITE(isDouble, getDouble(key), mkFpDouble(0.0));
      IntExpr t = truncateDouble(d);
      BoolExpr isIntegralDouble = ctx.mkAnd(isDouble, isIntegral(d));
      // TODO: -2^63 finds an int key here, but the spec doesn't say whether it should.
      addEqualKey(keys, wrapInt(t), ctx.mkAnd(isIntegralDouble, ctx.mkNot(checkIntOverflow(t))));
      addEqualKey(keys, wrapUint(t), ctx.mkAnd(isIntegralDouble, ctx.mkGe(t, ctx.mkInt(0))));
    }
    return keys.build();
  }

  // Performance only: skips the keys a constant key can't match, and folds the conditions it
  // decides.
  private void addEqualKey(ImmutableList.Builder<EqualKey> keys, Expr<?> key, BoolExpr condition) {
    BoolExpr simplified = (BoolExpr) condition.simplify();
    if (!simplified.isFalse()) {
      keys.add(EqualKey.create(key, simplified.isTrue() ? simplified : condition));
    }
  }

  /** Returns whether {@code map} has a key equal to {@code key}. */
  public BoolExpr hasEqualKey(Expr<?> map, Expr<?> key) {
    return hasEqualKey(map, equalKeys(key));
  }

  BoolExpr hasEqualKey(Expr<?> map, ImmutableList<EqualKey> equalKeys) {
    ArrayExpr presence = (ArrayExpr) getMapPresence(getMapRef(map));
    return CelZ3Exprs.mkOrFlattened(
        ctx, equalKeys.stream().map(k -> isPresent(presence, k)).collect(toImmutableList()));
  }

  /** Returns the value of {@code map} at a key equal to one of {@code equalKeys}, if any. */
  Expr<?> valueAtEqualKey(Expr<?> map, ImmutableList<EqualKey> equalKeys) {
    Expr<?> mapRef = getMapRef(map);
    ArrayExpr presence = (ArrayExpr) getMapPresence(mapRef);
    ArrayExpr values = (ArrayExpr) getMapValues(mapRef);
    CelZ3Exprs.SwitchBuilder value = CelZ3Exprs.SwitchBuilder.newBuilder(ctx);
    for (EqualKey k : equalKeys) {
      value.addCase(isPresent(presence, k), ctx.mkSelect(values, k.key()));
    }
    return value.build(mkUnknown());
  }

  private BoolExpr isPresent(ArrayExpr presence, EqualKey k) {
    return CelZ3Exprs.mkAndFlattened(
        ctx, k.condition(), (BoolExpr) ctx.mkSelect(presence, k.key()));
  }

  /** Checks if the given arithmetic expression overflows a 64-bit unsigned integer. */
  public BoolExpr checkUintOverflow(ArithExpr result) {
    return ctx.mkOr(
        ctx.mkGt(result, ctx.mkInt(CelNumericBounds.MAX_UINT64)), ctx.mkLt(result, ctx.mkInt(0)));
  }

  // Int/double comparisons are exact for |n| < 2^64. A double's truncation and fraction stay
  // uninterpreted until defineDoublesContradictedBy refutes a model that gets them wrong.

  /** Returns whether the integer {@code n} equals the double {@code d}. */
  BoolExpr intEqDouble(IntExpr n, FPExpr d) {
    return ctx.mkAnd(isIntegral(d), ctx.mkEq(n, truncateDouble(d)));
  }

  /** Returns whether the integer {@code n} is less than the double {@code d}. */
  public BoolExpr intLtDouble(IntExpr n, FPExpr d) {
    Optional<FPExpr> exact = asExactDouble(n);
    if (exact.isPresent()) {
      return ctx.mkFPLt(exact.get(), d);
    }
    IntExpr t = truncateDouble(d);
    return ctx.mkOr(
        ctx.mkFPGEq(d, mkFpDouble(CelNumericBounds.TWO_TO_64)),
        ctx.mkAnd(
            isBelowTwoTo64(d),
            ctx.mkOr(
                ctx.mkLt(n, t),
                ctx.mkAnd(ctx.mkEq(n, t), hasFraction(d), ctx.mkNot(ctx.mkFPIsNegative(d))))));
  }

  /** Returns whether the double {@code d} is less than the integer {@code n}. */
  public BoolExpr doubleLtInt(FPExpr d, IntExpr n) {
    Optional<FPExpr> exact = asExactDouble(n);
    if (exact.isPresent()) {
      return ctx.mkFPLt(d, exact.get());
    }
    IntExpr t = truncateDouble(d);
    return ctx.mkOr(
        ctx.mkFPLEq(d, ctx.mkFPNeg(mkFpDouble(CelNumericBounds.TWO_TO_64))),
        ctx.mkAnd(
            isBelowTwoTo64(d),
            ctx.mkOr(
                ctx.mkLt(t, n), ctx.mkAnd(ctx.mkEq(n, t), hasFraction(d), ctx.mkFPIsNegative(d)))));
  }

  /** Returns whether the integer {@code n} is at most the double {@code d}. */
  public BoolExpr intLeDouble(IntExpr n, FPExpr d) {
    return ctx.mkAnd(ctx.mkNot(ctx.mkFPIsNaN(d)), ctx.mkNot(doubleLtInt(d, n)));
  }

  /** Returns whether the double {@code d} is at most the integer {@code n}. */
  public BoolExpr doubleLeInt(FPExpr d, IntExpr n) {
    return ctx.mkAnd(ctx.mkNot(ctx.mkFPIsNaN(d)), ctx.mkNot(intLtDouble(n, d)));
  }

  // Performance only: a constant that a double holds exactly compares as that double, without the
  // uninterpreted truncation.
  private Optional<FPExpr> asExactDouble(IntExpr n) {
    Expr<?> simplified = n.simplify();
    if (!(simplified instanceof IntNum)) {
      return Optional.empty();
    }
    BigInteger value = ((IntNum) simplified).getBigInteger();
    double d = value.doubleValue();
    return Double.isFinite(d)
            && DoubleMath.roundToBigInteger(d, RoundingMode.UNNECESSARY).equals(value)
        ? Optional.of(mkFpDouble(d))
        : Optional.empty();
  }

  /** Returns whether {@code d} is an integer of magnitude below 2^64. */
  BoolExpr isIntegral(FPExpr d) {
    return ctx.mkAnd(isBelowTwoTo64(d), ctx.mkNot(hasFraction(d)));
  }

  /** Returns {@code d} truncated toward zero, if its magnitude is below 2^64. */
  IntExpr truncateDouble(FPExpr d) {
    return (IntExpr)
        ctx.mkITE(ctx.mkFPIsZero(d), ctx.mkInt(0), applyUndefined(truncateDoubleFunc, d));
  }

  /** Returns {@code d} narrowed to single precision and widened back to double. */
  FPExpr narrowToFloat(BoolExpr guard, FPExpr d) {
    undefinedFloats.merge(d, guard, (a, b) -> CelZ3Exprs.mkOrFlattened(ctx, a, b));
    return (FPExpr) ctx.mkApp(narrowFloatFunc, d);
  }

  /** Narrows {@code val} to single precision when it is a double, leaving other kinds unchanged. */
  Expr<?> narrowToFloatIfDouble(BoolExpr guard, Expr<?> val) {
    BoolExpr isDouble = isDouble(val);
    return ctx.mkITE(
        isDouble,
        wrapDouble(narrowToFloat(CelZ3Exprs.mkAndFlattened(ctx, guard, isDouble), getDouble(val))),
        val);
  }

  /** Returns {@code n} (within ±(2^53 - 1) under {@code guard}) as a JSON double value. */
  Expr<?> intToJsonDouble(BoolExpr guard, IntExpr n) {
    undefinedIntToJsonDoubles.merge(n, guard, (a, b) -> CelZ3Exprs.mkOrFlattened(ctx, a, b));
    return ctx.mkApp(intToJsonDoubleFunc, n);
  }

  /** Returns exact definitions for the tracked scalars whose values {@code model} gets wrong. */
  ImmutableList<BoolExpr> defineDoublesContradictedBy(Model model) {
    ImmutableList.Builder<BoolExpr> definitions = ImmutableList.builder();
    defineFloatsContradictedBy(model, definitions);
    defineIntToJsonDoublesContradictedBy(model, definitions);
    defineScalarRangesContradictedBy(model, definitions);
    ImmutableList<BoolExpr> earlyDefinitions = definitions.build();
    if (!earlyDefinitions.isEmpty()) {
      return earlyDefinitions;
    }
    return defineDoubleTruncationsContradictedBy(model);
  }

  private void defineIntToJsonDoublesContradictedBy(
      Model model, ImmutableList.Builder<BoolExpr> definitions) {
    Optional<IntExpr> escalate = Optional.empty();
    for (Map.Entry<IntExpr, BoolExpr> entry : undefinedIntToJsonDoubles.entrySet()) {
      BoolExpr active = entry.getValue();
      if (!model.evaluate(active, /* completion= */ true).isTrue()) {
        continue;
      }
      IntExpr n = entry.getKey();
      long value = ((IntNum) model.evaluate(n, /* completion= */ true)).getInt64();
      FPExpr d = getDouble(ctx.mkApp(intToJsonDoubleFunc, n));
      double actual = evalDouble(model, d);
      if (Double.doubleToLongBits((double) value) == Double.doubleToLongBits(actual)) {
        continue;
      }
      int refinements = pointRefinedIntToJsonDoubles.getOrDefault(n, 0);
      if (refinements < MAX_INT_TO_JSON_POINT_REFINEMENTS) {
        pointRefinedIntToJsonDoubles.put(n, refinements + 1);
        definitions.add(defineIntToJsonDoubleAt(active, n, value, d, actual));
      } else if (!escalate.isPresent()) {
        escalate = Optional.of(n);
      }
    }
    // Escalate once point lemmas stop helping, one slot at a time, so multi-element sequences only
    // bit-blast the active slot.
    if (escalate.isPresent()) {
      IntExpr n = escalate.get();
      FPExpr d = getDouble(ctx.mkApp(intToJsonDoubleFunc, n));
      definitions.add(
          ctx.mkImplies(
              undefinedIntToJsonDoubles.remove(n),
              ctx.mkAnd(intEqDouble(n, d), ctx.mkNot(ctx.mkEq(d, mkFpDouble(-0.0))))));
    }
  }

  private void defineScalarRangesContradictedBy(
      Model model, ImmutableList.Builder<BoolExpr> definitions) {
    for (Expr<?> val : unrestrictedScalarValues) {
      Expr<?> evalVal = model.evaluate(val, /* completion= */ true);
      FuncDecl<?> consDecl = evalVal.getFuncDecl();
      if (consDecl.equals(doubleCons.ConstructorDecl())) {
        if (((FPNum) evalVal.getArgs()[0]).isNaN() && canonicalizedNaNs.add(val)) {
          FPExpr d = getDouble(val);
          definitions.add(
              ctx.mkImplies(
                  ctx.mkAnd(isDouble(val), ctx.mkFPIsNaN(d)), ctx.mkEq(val, wrapDouble(d))));
        }
      } else if (consDecl.equals(intCons.ConstructorDecl())) {
        BigInteger n = ((IntNum) evalVal.getArgs()[0]).getBigInteger();
        if (n.compareTo(MIN_INT64_BI) < 0 || n.compareTo(MAX_INT64_BI) > 0) {
          definitions.add(ctx.mkImplies(isInt(val), ctx.mkNot(checkIntOverflow(getInt(val)))));
        }
      } else if (consDecl.equals(uintCons.ConstructorDecl())) {
        BigInteger n = ((IntNum) evalVal.getArgs()[0]).getBigInteger();
        if (n.signum() < 0 || n.compareTo(MAX_UINT64_BI) > 0) {
          definitions.add(ctx.mkImplies(isUint(val), ctx.mkNot(checkUintOverflow(getUint(val)))));
        }
      } else if (consDecl.equals(timestampCons.ConstructorDecl())) {
        BigInteger nanos = ((IntNum) evalVal.getArgs()[0]).getBigInteger();
        if (nanos.compareTo(MIN_INSTANT_BI) < 0 || nanos.compareTo(MAX_INSTANT_BI) > 0) {
          definitions.add(
              ctx.mkImplies(isTimestamp(val), isValidTimestamp(val, /* boundTimes= */ false)));
        }
      } else if (consDecl.equals(durationCons.ConstructorDecl())) {
        BigInteger nanos = ((IntNum) evalVal.getArgs()[0]).getBigInteger();
        if (nanos.compareTo(MIN_JAVA_DURATION_BI) < 0
            || nanos.compareTo(MAX_JAVA_DURATION_BI) > 0) {
          definitions.add(
              ctx.mkImplies(isDuration(val), isValidDuration(val, /* boundTimes= */ false)));
        }
      }
    }
  }

  private ImmutableList<BoolExpr> defineDoubleTruncationsContradictedBy(Model model) {
    ImmutableList.Builder<BoolExpr> definitions = ImmutableList.builder();
    for (Iterator<FPExpr> it = undefinedDoubles.iterator(); it.hasNext(); ) {
      FPExpr d = it.next();
      double value = evalDouble(model, d);
      // The comparisons don't read the functions at NaN, zero, infinities, or beyond 2^64.
      if (Double.isNaN(value) || value == 0 || Math.abs(value) >= CelNumericBounds.TWO_TO_64) {
        continue;
      }
      BigInteger truncated =
          ((IntNum) model.evaluate(ctx.mkApp(truncateDoubleFunc, d), /* completion= */ true))
              .getBigInteger();
      boolean hasFraction =
          model.evaluate(ctx.mkApp(hasFractionFunc, d), /* completion= */ true).isTrue();
      if (!truncated.equals(DoubleMath.roundToBigInteger(value, RoundingMode.DOWN))
          || hasFraction == DoubleMath.isMathematicalInteger(value)) {
        if (pointRefinedDoubles.add(d)) {
          FPExpr dv = mkFpDouble(value);
          definitions.add(
              ctx.mkAnd(
                  ctx.mkEq(
                      ctx.mkApp(truncateDoubleFunc, dv),
                      ctx.mkInt(DoubleMath.roundToBigInteger(value, RoundingMode.DOWN).toString())),
                  ctx.mkEq(
                      ctx.mkApp(hasFractionFunc, dv),
                      ctx.mkBool(!DoubleMath.isMathematicalInteger(value)))));
        } else {
          it.remove();
          definitions.add(defineDouble(d));
        }
      }
    }
    return definitions.build();
  }

  private void defineFloatsContradictedBy(
      Model model, ImmutableList.Builder<BoolExpr> definitions) {
    Optional<FPExpr> escalate = Optional.empty();
    boolean emittedPoint = false;
    for (Map.Entry<FPExpr, BoolExpr> entry : undefinedFloats.entrySet()) {
      if (!model.evaluate(entry.getValue(), /* completion= */ true).isTrue()) {
        continue;
      }
      FPExpr d = entry.getKey();
      double value = evalDouble(model, d);
      double actual = evalDouble(model, ctx.mkApp(narrowFloatFunc, d));
      if (Double.doubleToLongBits((float) value) == Double.doubleToLongBits(actual)) {
        continue;
      }
      // Point lemma first so concrete checks (e.g. map_bool_float[true] != 0.1) avoid fpa2bv.
      if (pointRefinedFloats.add(d)) {
        definitions.add(defineFloatAtValue(d, value));
        emittedPoint = true;
      } else if (!escalate.isPresent()) {
        escalate = Optional.of(d);
      }
    }
    if (!emittedPoint && escalate.isPresent()) {
      definitions.add(defineFloatNarrowing(escalate.get()));
    }
  }

  void registerMapRefs(Set<Expr<?>> refs) {
    mapRefs.addAll(refs);
  }

  BoolExpr getBoundedMapBijection(Expr<?> mapRef, int unrollLimit) {
    return ctx.mkAnd(
        getBoundedMapKeysAndPresence(mapRef, unrollLimit),
        getBoundedMapValues(mapRef, unrollLimit));
  }

  private BoolExpr getBoundedMapKeysAndPresence(Expr<?> mapRef, int unrollLimit) {
    SeqExpr<?> seq = getMapKeys(mapRef);
    ArithExpr lengthExpr = ctx.mkLength(seq);
    ArrayExpr mapPresence = (ArrayExpr) getMapPresence(mapRef);
    List<BoolExpr> constraints = new ArrayList<>();
    BoolExpr isNotTruncated = ctx.mkLe(lengthExpr, ctx.mkInt(unrollLimit));
    ArrayExpr seqMap = ctx.mkConstArray(celValueSort, ctx.mkFalse());
    for (int i = 0; i < unrollLimit; i++) {
      Expr<?> key = ctx.mkNth(seq, ctx.mkInt(i));
      BoolExpr inBounds = ctx.mkLt(ctx.mkInt(i), lengthExpr);
      for (int prev = 0; prev < i; prev++) {
        constraints.add(
            ctx.mkImplies(inBounds, ctx.mkNot(ctx.mkEq(ctx.mkNth(seq, ctx.mkInt(prev)), key))));
      }
      seqMap = (ArrayExpr) ctx.mkITE(inBounds, ctx.mkStore(seqMap, key, ctx.mkTrue()), seqMap);
    }
    constraints.add(ctx.mkImplies(isNotTruncated, ctx.mkEq(mapPresence, seqMap)));
    return CelZ3Exprs.mkAndFlattened(ctx, constraints);
  }

  private BoolExpr getBoundedMapValues(Expr<?> mapRef, int unrollLimit) {
    SeqExpr<?> seq = getMapKeys(mapRef);
    ArithExpr lengthExpr = ctx.mkLength(seq);
    ArrayExpr mapValues = (ArrayExpr) getMapValues(mapRef);
    ArrayExpr valuesMap = ctx.mkConstArray(celValueSort, mkUnknown());
    for (int i = 0; i < unrollLimit; i++) {
      Expr<?> key = ctx.mkNth(seq, ctx.mkInt(i));
      BoolExpr inBounds = ctx.mkLt(ctx.mkInt(i), lengthExpr);
      valuesMap =
          (ArrayExpr)
              ctx.mkITE(
                  inBounds, ctx.mkStore(valuesMap, key, ctx.mkSelect(mapValues, key)), valuesMap);
    }
    return ctx.mkImplies(
        ctx.mkLe(lengthExpr, ctx.mkInt(unrollLimit)), ctx.mkEq(mapValues, valuesMap));
  }

  ImmutableList<BoolExpr> defineMalformedMapsContradictedBy(Model model, int unrollLimit) {
    return defineMapInvariants(
        model, unrestrictedMapValues, mapRef -> getBoundedMapKeysAndPresence(mapRef, unrollLimit));
  }

  private ImmutableList<BoolExpr> defineMapInvariants(
      Model model, Set<Expr<?>> pending, Function<Expr<?>, BoolExpr> invariant) {
    ImmutableList.Builder<BoolExpr> definitions = ImmutableList.builder();
    for (Iterator<Expr<?>> it = pending.iterator(); it.hasNext(); ) {
      Expr<?> val = it.next();
      if (!model.evaluate(isMap(val), /* completion= */ true).isTrue()) {
        continue;
      }
      BoolExpr expr = invariant.apply(getMapRef(val));
      if (!model.evaluate(expr, /* completion= */ true).isTrue()) {
        it.remove();
        definitions.add(ctx.mkImplies(isMap(val), expr));
      }
    }
    return definitions.build();
  }

  void requireMapExtensionality(BoolExpr condition) {
    mapExtensionalityConditions.add(condition);
  }

  ImmutableList<BoolExpr> defineMapExtensionalityContradictedBy(Model model, int unrollLimit) {
    if (mapExtensionalityConditions.stream()
        .noneMatch(cond -> model.evaluate(cond, /* completion= */ true).isTrue())) {
      return ImmutableList.of();
    }
    ImmutableList.Builder<BoolExpr> lemmas = ImmutableList.builder();
    lemmas.addAll(
        defineMapInvariants(
            model, uncanonicalizedMapValues, mapRef -> getBoundedMapValues(mapRef, unrollLimit)));
    Map<Expr<?>, Map<Expr<?>, Expr<?>>> seenByLength = new LinkedHashMap<>();
    for (Expr<?> ref : mapRefs) {
      if (ref.getFuncDecl().equals(mapCons.getAccessorDecls()[0])
          && !model.evaluate(isMap(ref.getArgs()[0]), /* completion= */ true).isTrue()) {
        continue;
      }
      Expr<?> len = model.evaluate(ctx.mkLength(getMapKeys(ref)), /* completion= */ true);
      Map<Expr<?>, Expr<?>> seen = seenByLength.computeIfAbsent(len, k -> new LinkedHashMap<>());
      Expr<?> val = model.evaluate(ref, /* completion= */ true);
      for (Map.Entry<Expr<?>, Expr<?>> prev : seen.entrySet()) {
        if (val.equals(prev.getValue())) {
          continue;
        }
        Expr<?> r1 = prev.getKey();
        BoolExpr sameFields =
            ctx.mkAnd(
                ctx.mkEq(getMapValues(r1), getMapValues(ref)),
                ctx.mkEq(getMapPresence(r1), getMapPresence(ref)),
                ctx.mkEq(getMapKeys(r1), getMapKeys(ref)));
        if (!model.evaluate(sameFields, /* completion= */ true).isFalse()
            && assertedMapExtPairs.add(ImmutableList.of(r1, ref))) {
          lemmas.add(ctx.mkImplies(sameFields, ctx.mkEq(r1, ref)));
        }
      }
      seen.put(ref, val);
    }
    return lemmas.build();
  }

  private BoolExpr defineIntToJsonDoubleAt(
      BoolExpr active, IntExpr n, long value, FPExpr d, double actual) {
    List<BoolExpr> lemmas = new ArrayList<>();
    lemmas.add(defineIntToJsonDoublePoint(active, n, d, value));
    if (Double.isFinite(actual)) {
      lemmas.add(defineIntToJsonDoubleOrder(active, n, d, Math.floor(actual)));
      lemmas.add(defineIntToJsonDoubleOrder(active, n, d, Math.ceil(actual)));
    }
    return CelZ3Exprs.mkAndFlattened(ctx, lemmas);
  }

  private BoolExpr defineIntToJsonDoublePoint(BoolExpr active, IntExpr n, FPExpr d, long k) {
    IntExpr ik = ctx.mkInt(k);
    FPExpr dk = mkFpDouble((double) k);
    return ctx.mkAnd(
        ctx.mkEq(ctx.mkApp(intToJsonDoubleFunc, ik), mkDouble((double) k)),
        ctx.mkEq(ctx.mkApp(truncateDoubleFunc, dk), ik),
        ctx.mkNot(ctx.mkApp(hasFractionFunc, dk)),
        defineIntToJsonDoubleOrder(active, n, d, ik, dk));
  }

  private BoolExpr defineIntToJsonDoubleOrder(
      BoolExpr active, IntExpr n, FPExpr d, double integral) {
    IntExpr ik =
        ctx.mkInt(DoubleMath.roundToBigInteger(integral, RoundingMode.UNNECESSARY).toString());
    return defineIntToJsonDoubleOrder(active, n, d, ik, mkFpDouble(integral));
  }

  private BoolExpr defineIntToJsonDoubleOrder(
      BoolExpr active, IntExpr n, FPExpr d, IntExpr ik, FPExpr dk) {
    return ctx.mkImplies(
        active,
        ctx.mkAnd(
            ctx.mkEq(ctx.mkLt(n, ik), ctx.mkFPLt(d, dk)),
            ctx.mkEq(ctx.mkGt(n, ik), ctx.mkFPGt(d, dk))));
  }

  /** Returns soft constraints biasing unknown type values toward known type names. */
  ImmutableList<BoolExpr> preferKnownTypeNamesOver(Model model) {
    ImmutableList.Builder<BoolExpr> constraints = ImmutableList.builder();
    for (Iterator<Map.Entry<Expr<?>, BoolExpr>> it = unrestrictedTypeValues.entrySet().iterator();
        it.hasNext(); ) {
      Map.Entry<Expr<?>, BoolExpr> entry = it.next();
      if (!model.evaluate(entry.getValue(), /* completion= */ true).isTrue()) {
        continue;
      }
      Expr<?> val = entry.getKey();
      Expr<?> value = model.evaluate(val, /* completion= */ true);
      if (value.getFuncDecl().equals(typeCons.ConstructorDecl())
          && !typeNames.contains(value.getArgs()[0].getString())) {
        it.remove();
        Expr<?> name = ctx.mkApp(typeCons.getAccessorDecls()[0], val);
        constraints.add(
            ctx.mkOr(
                typeNames.stream()
                    .map(n -> ctx.mkEq(name, ctx.mkString(n)))
                    .toArray(BoolExpr[]::new)));
      }
    }
    return constraints.build();
  }

  /** Links {@link #holdsEmptyMessage} on candidates where {@code model} asserts it holds. */
  ImmutableList<BoolExpr> linkEmptyMessagesContradictedBy(Model model) {
    ImmutableList.Builder<BoolExpr> constraints = ImmutableList.builder();
    for (Expr<?> val : emptyMessageCandidates) {
      if (model.evaluate(holdsEmptyMessage(val), /* completion= */ true).isTrue()) {
        constraints.addAll(linkEmptyMessage(val));
      }
    }
    return constraints.build();
  }

  ImmutableList<BoolExpr> linkEmptyMessage(Expr<?> val) {
    if (!emptyMessageChecked.add(val)) {
      return ImmutableList.of();
    }
    BoolExpr isEmptyMsg = isEmptyMessage(val);
    return ImmutableList.of(
        ctx.mkImplies(isEmptyMsg, ctx.mkNot(emptyAsMap())),
        ctx.mkImplies(
            ctx.mkNot(ctx.mkOr(isList(val), isMap(val), isOptional(val))),
            ctx.mkEq(holdsEmptyMessage(val), isEmptyMsg)));
  }

  BoolExpr isEmptyMessage(Expr<?> val) {
    return ctx.mkAnd(
        isMessage(val),
        ctx.mkEq(
            getMsgTypeName(getMessageRef(val)), ctx.mkString(WellKnownProto.EMPTY.typeName())));
  }

  /** Converts a Z3 double to the Java double with the same IEEE 754 bits (or NaN). */
  double toJavaDouble(FPNum fpNum) {
    // Z3 doesn't simplify the bits of NaN to a numeral.
    return fpNum.isNaN()
        ? Double.NaN
        : Double.longBitsToDouble(
            ((BitVecNum) ctx.mkFPToIEEEBV(fpNum).simplify()).getBigInteger().longValue());
  }

  private BoolExpr hasFraction(FPExpr d) {
    return ctx.mkAnd(ctx.mkNot(ctx.mkFPIsZero(d)), applyUndefined(hasFractionFunc, d));
  }

  // Tracks d so that defineDoublesContradictedBy checks the model's value of func at d.
  private <R extends Sort> Expr<R> applyUndefined(FuncDecl<R> func, FPExpr d) {
    undefinedDoubles.add(d);
    return ctx.mkApp(func, d);
  }

  private BoolExpr defineDouble(FPExpr d) {
    // 65-bit two's complement holds every truncation below 2^64.
    IntExpr truncated =
        ctx.mkBV2Int(
            ctx.mkFPToBV(ctx.mkFPRoundTowardZero(), d, 65, /* signed= */ true), /* signed= */ true);
    BoolExpr hasFraction =
        ctx.mkNot(ctx.mkFPEq(d, ctx.mkFPRoundToIntegral(ctx.mkFPRoundTowardZero(), d)));
    return ctx.mkImplies(
        isBelowTwoTo64(d),
        ctx.mkAnd(
            ctx.mkEq(ctx.mkApp(truncateDoubleFunc, d), truncated),
            ctx.mkEq(ctx.mkApp(hasFractionFunc, d), hasFraction)));
  }

  private double evalDouble(Model model, Expr<FPSort> expr) {
    return toJavaDouble((FPNum) model.evaluate(expr, /* completion= */ true));
  }

  private BoolExpr defineFloatAtValue(FPExpr d, double value) {
    return Double.isNaN(value)
        ? ctx.mkImplies(
            ctx.mkFPIsNaN(d),
            ctx.mkEq(ctx.mkApp(narrowFloatFunc, d), ctx.mkFPNaN(ctx.mkFPSortDouble())))
        : ctx.mkEq(ctx.mkApp(narrowFloatFunc, mkFpDouble(value)), mkFpDouble((float) value));
  }

  private BoolExpr defineFloatNarrowing(FPExpr d) {
    FPExpr narrowed =
        ctx.mkFPToFP(
            ctx.mkFPRoundNearestTiesToEven(),
            ctx.mkFPToFP(ctx.mkFPRoundNearestTiesToEven(), d, ctx.mkFPSortSingle()),
            ctx.mkFPSortDouble());
    return ctx.mkEq(ctx.mkApp(narrowFloatFunc, d), narrowed);
  }

  // False for NaN and infinities.
  private BoolExpr isBelowTwoTo64(FPExpr d) {
    return ctx.mkFPLt(ctx.mkFPAbs(d), mkFpDouble(CelNumericBounds.TWO_TO_64));
  }

  /** Safely concatenates two Z3 sequences. */
  @SuppressWarnings("unchecked") // Callers verify arguments are SeqExprs.
  public <R extends Sort> SeqExpr<R> mkConcatSafe(Expr<?> arg1, Expr<?> arg2) {
    return ctx.mkConcat((Expr<SeqSort<R>>) arg1, (Expr<SeqSort<R>>) arg2);
  }

  private static String totalNanosString(long seconds, int nanos) {
    return BigInteger.valueOf(seconds)
        .multiply(BigInteger.valueOf(NANOS_PER_SECOND))
        .add(BigInteger.valueOf(nanos))
        .toString();
  }

  /** A key a map lookup may find, and when. */
  @AutoValue
  abstract static class EqualKey {
    abstract Expr<?> key();

    abstract BoolExpr condition();

    static EqualKey create(Expr<?> key, BoolExpr condition) {
      return new AutoValue_CelZ3TypeSystem_EqualKey(key, condition);
    }
  }

  @AutoValue
  abstract static class FuncDeclKey {
    abstract String name();

    abstract ImmutableList<Sort> domain();

    abstract Sort range();

    private static FuncDeclKey create(String name, Sort[] domain, Sort range) {
      return new AutoValue_CelZ3TypeSystem_FuncDeclKey(name, ImmutableList.copyOf(domain), range);
    }
  }

  CelZ3TypeSystem(Context ctx, boolean parameterizeUnknowns, ImmutableSet<String> typeNames) {
    this.ctx = ctx;
    this.funcDeclCache = new HashMap<>();
    this.boolCons =
        ctx.mkConstructor(
            CONS_BOOL, IS_BOOL, new String[] {GET_BOOL}, new Sort[] {ctx.getBoolSort()}, null);
    // We use Z3's IntSort instead of BitVecSort(64) for faster arithmetic solving without
    // bit-blasting, explicitly enforcing 64-bit range bounds and overflow errors.
    this.intCons =
        ctx.mkConstructor(
            CONS_INT, IS_INT, new String[] {GET_INT}, new Sort[] {ctx.getIntSort()}, null);
    this.uintCons =
        ctx.mkConstructor(
            CONS_UINT, IS_UINT, new String[] {GET_UINT}, new Sort[] {ctx.getIntSort()}, null);
    this.doubleCons =
        ctx.mkConstructor(
            CONS_DOUBLE,
            IS_DOUBLE,
            new String[] {GET_DOUBLE},
            new Sort[] {ctx.mkFPSortDouble()},
            null);
    this.stringCons =
        ctx.mkConstructor(
            CONS_STRING,
            IS_STRING,
            new String[] {GET_STRING},
            new Sort[] {ctx.getStringSort()},
            null);
    this.bytesCons =
        ctx.mkConstructor(
            CONS_BYTES, IS_BYTES, new String[] {GET_BYTES}, new Sort[] {ctx.getStringSort()}, null);
    this.typeCons =
        ctx.mkConstructor(
            CONS_TYPE, IS_TYPE, new String[] {GET_TYPE}, new Sort[] {ctx.getStringSort()}, null);
    this.timestampCons =
        ctx.mkConstructor(
            CONS_TIMESTAMP,
            IS_TIMESTAMP,
            new String[] {GET_TIMESTAMP},
            new Sort[] {ctx.getIntSort()},
            null);
    this.durationCons =
        ctx.mkConstructor(
            CONS_DURATION,
            IS_DURATION,
            new String[] {GET_DURATION},
            new Sort[] {ctx.getIntSort()},
            null);
    this.errorCons = ctx.mkConstructor(CONS_ERROR, IS_ERROR, null, null, null);

    this.unknownIdSort = ctx.mkUninterpretedSort("UnknownId");
    this.unknownCons =
        ctx.mkConstructor(
            CONS_UNKNOWN, IS_UNKNOWN, new String[] {GET_UNKNOWN}, new Sort[] {unknownIdSort}, null);

    this.nullCons = ctx.mkConstructor(CONS_NULL, IS_NULL, null, null, null);
    this.optionalRefSort = ctx.mkUninterpretedSort(SORT_OPTIONAL_REF);
    this.optionalCons =
        ctx.mkConstructor(
            CONS_OPTIONAL,
            IS_OPTIONAL,
            new String[] {GET_OPTIONAL_REF},
            new Sort[] {optionalRefSort},
            null);

    this.listRefSort = ctx.mkUninterpretedSort(SORT_LIST_REF);
    this.listCons =
        ctx.mkConstructor(
            CONS_LIST, IS_LIST, new String[] {GET_LIST_REF}, new Sort[] {this.listRefSort}, null);

    this.mapRefSort = ctx.mkUninterpretedSort(SORT_MAP_REF);
    this.mapCons =
        ctx.mkConstructor(
            CONS_MAP, IS_MAP, new String[] {GET_MAP_REF}, new Sort[] {this.mapRefSort}, null);

    this.messageRefSort = ctx.mkUninterpretedSort(SORT_MESSAGE_REF);
    this.messageCons =
        ctx.mkConstructor(
            CONS_MESSAGE,
            IS_MESSAGE,
            new String[] {GET_MESSAGE_REF},
            new Sort[] {this.messageRefSort},
            null);

    this.celValueSort =
        ctx.mkDatatypeSort(
            TYPE_CEL_VALUE,
            new Constructor[] {
              this.boolCons,
              this.intCons,
              this.uintCons,
              this.doubleCons,
              this.stringCons,
              this.bytesCons,
              this.typeCons,
              this.timestampCons,
              this.durationCons,
              this.errorCons,
              this.unknownCons,
              this.optionalCons,
              this.listCons,
              this.mapCons,
              this.messageCons,
              this.nullCons
            });

    this.optionalValueFunc =
        ctx.mkFuncDecl(FUNC_OPT_VALUE, new Sort[] {this.optionalRefSort}, this.celValueSort);
    this.optionalOfRefFunc =
        ctx.mkFuncDecl(FUNC_OPT_OF_REF, new Sort[] {this.celValueSort}, this.optionalRefSort);

    // Java specific workaround: Z3 Java API prevents recursive Datatype constructors from taking
    // SeqSort or ArraySort.
    // We wrap an opaque 'ListRef' or 'MapRef' inside the datatype instead, and map them
    // to native Z3 sequences/arrays using these uninterpreted functions.
    this.asSeqFunc =
        ctx.mkFuncDecl(
            FUNC_AS_SEQ, new Sort[] {this.listRefSort}, ctx.mkSeqSort(this.celValueSort));

    this.mapValuesFunc =
        ctx.mkFuncDecl(
            FUNC_MAP_VALUES,
            new Sort[] {this.mapRefSort},
            ctx.mkArraySort(this.celValueSort, this.celValueSort));
    this.mapKeysFunc =
        ctx.mkFuncDecl(
            FUNC_MAP_KEYS, new Sort[] {this.mapRefSort}, ctx.mkSeqSort(this.celValueSort));
    this.mapPresenceFunc =
        ctx.mkFuncDecl(
            FUNC_MAP_PRESENCE,
            new Sort[] {this.mapRefSort},
            ctx.mkArraySort(this.celValueSort, ctx.getBoolSort()));

    this.msgValuesFunc =
        ctx.mkFuncDecl(
            FUNC_MSG_VALUES,
            new Sort[] {this.messageRefSort},
            ctx.mkArraySort(ctx.getStringSort(), this.celValueSort));
    this.msgPresenceFunc =
        ctx.mkFuncDecl(
            FUNC_MSG_PRESENCE,
            new Sort[] {this.messageRefSort},
            ctx.mkArraySort(ctx.getStringSort(), ctx.getBoolSort()));
    this.msgTypeNameFunc =
        ctx.mkFuncDecl(FUNC_MSG_TYPE_NAME, new Sort[] {this.messageRefSort}, ctx.getStringSort());
    this.nonStructTypeNameFunc =
        ctx.mkFuncDecl(FUNC_NON_STRUCT_TYPE_NAME, ctx.getStringSort(), ctx.getBoolSort());
    this.hasTruncatedTypeConstraintFunc =
        ctx.mkFuncDecl(
            FUNC_HAS_TRUNCATED_TYPE_CONSTRAINT, new Sort[] {this.celValueSort}, ctx.getBoolSort());
    this.hasTruncatedFieldRuleFunc =
        ctx.mkFuncDecl(
            FUNC_HAS_TRUNCATED_FIELD_RULE, new Sort[] {this.celValueSort}, ctx.getBoolSort());
    this.holdsEmptyMessageFunc =
        ctx.mkFuncDecl(FUNC_HOLDS_EMPTY_MESSAGE, new Sort[] {this.celValueSort}, ctx.getBoolSort());
    this.emptyAsMap = (BoolExpr) ctx.mkFreshConst(CONST_EMPTY_AS_MAP, ctx.getBoolSort());
    this.truncateDoubleFunc =
        ctx.mkFuncDecl(FUNC_TRUNCATE_DOUBLE, ctx.mkFPSortDouble(), ctx.getIntSort());
    this.hasFractionFunc =
        ctx.mkFuncDecl(FUNC_HAS_FRACTION, ctx.mkFPSortDouble(), ctx.getBoolSort());
    this.narrowFloatFunc =
        ctx.mkFuncDecl(FUNC_NARROW_FLOAT, ctx.mkFPSortDouble(), ctx.mkFPSortDouble());
    this.intToJsonDoubleFunc =
        ctx.mkFuncDecl(FUNC_INT_TO_JSON_DOUBLE, ctx.getIntSort(), this.celValueSort);
    this.undefinedDoubles = new LinkedHashSet<>();
    this.pointRefinedDoubles = new LinkedHashSet<>();
    this.undefinedFloats = new LinkedHashMap<>();
    this.pointRefinedFloats = new LinkedHashSet<>();
    this.undefinedIntToJsonDoubles = new LinkedHashMap<>();
    this.pointRefinedIntToJsonDoubles = new HashMap<>();
    this.typeNames = typeNames;
    this.unrestrictedTypeValues = new LinkedHashMap<>();
    this.unrestrictedMapValues = new LinkedHashSet<>();
    this.uncanonicalizedMapValues = new LinkedHashSet<>();
    this.unrestrictedScalarValues = new LinkedHashSet<>();
    this.canonicalizedNaNs = new HashSet<>();
    this.emptyMessageCandidates = new LinkedHashSet<>();
    this.emptyMessageChecked = new HashSet<>();
    this.mapRefs = new LinkedHashSet<>();
    this.assertedMapExtPairs = new HashSet<>();
    this.emptyMessageRef = mkMessageRefConst("!empty_msg_ref_" + WellKnownProto.EMPTY.typeName());
    this.mapExtensionalityConditions = new ArrayList<>();
    this.parameterizeUnknowns = parameterizeUnknowns;
  }
}
