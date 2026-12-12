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

import com.google.common.collect.ImmutableList;
import com.microsoft.z3.ArithExpr;
import com.microsoft.z3.ArrayExpr;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Context;
import com.microsoft.z3.Expr;
import com.microsoft.z3.IntExpr;
import com.microsoft.z3.SeqExpr;
import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.CelFunctionDecl;
import dev.cel.common.CelOverloadDecl;
import dev.cel.common.Operator;
import dev.cel.common.ast.CelExpr.ExprKind;
import dev.cel.common.ast.CelReference;
import dev.cel.common.types.CelKind;
import dev.cel.common.types.CelType;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.OptionalType;
import dev.cel.common.types.SimpleType;
import dev.cel.verifier.axioms.CelZ3OverloadResult;
import dev.cel.verifier.axioms.CelZ3OverloadTranslator;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Handles mapping CEL Operators to Z3 SMT logic. */
@SuppressWarnings({"unchecked", "rawtypes"}) // Z3 Java API uses raw types.
final class CelZ3OperatorTranslator {
  private final Context ctx;
  private final CelZ3TypeSystem typeSystem;
  private final CelZ3TranslationContext context;
  private final CelZ3TypeConstraintGenerator typeConstraintGenerator;
  private final CelZ3FunctionRegistry functionRegistry;
  private final int comprehensionUnrollLimit;
  private final CelZ3Equality equality;

  Optional<TranslatedValue> translateFunctionCall(
      String functionName, List<TranslatedValue> args, long exprId, CelAbstractSyntaxTree ast) {
    ImmutableList<String> overloadIds =
        ast.getReference(exprId).map(CelReference::overloadIds).orElse(ImmutableList.of());
    CelType resultType = ast.getType(exprId).orElse(SimpleType.DYN);
    if (overloadIds.equals(ImmutableList.of("optional_or_optional"))) {
      return Optional.of(
          translateOptionalOr(functionName, args, ast, resultType, /* unwrap= */ false));
    }
    if (overloadIds.equals(ImmutableList.of("optional_orValue_value"))) {
      return Optional.of(
          translateOptionalOr(functionName, args, ast, resultType, /* unwrap= */ true));
    }
    Optional<Operator> opOpt = Operator.findReverse(functionName);
    ImmutableList<Expr<?>> z3Args =
        args.stream().map(TranslatedValue::z3Expr).collect(toImmutableList());
    ImmutableList<BoolExpr> argApproximations =
        args.stream().map(TranslatedValue::isApproximate).collect(toImmutableList());

    TranslatedValue resultChain =
        opOpt
            .map(op -> translateOperatorCall(op, args, ast))
            .orElseGet(() ->
                TranslatedValue.propagateStrict(
                    ctx, typeSystem, functionName, typeSystem.mkError(), args));

    CelReference reference = ast.getReferenceMap().get(exprId);
    CelFunctionDecl decl = functionRegistry.getDeclaration(functionName).orElse(null);

    if (decl == null) {
      return opOpt.isPresent() ? Optional.of(resultChain) : Optional.empty();
    }

    // A candidate overload without an axiom (e.g. a custom overload of a standard operator) is
    // treated as an uninterpreted call, rather than falling through to the type-mismatch error.
    if (reference != null
        && reference.overloadIds().stream()
            .anyMatch(id -> !functionRegistry.getTranslator(id).isPresent())) {
      return Optional.empty();
    }

    // A list literal always has runtime kind list even if an element is unverified.
    boolean hasUnverifiedKind =
        args.stream()
            .anyMatch(arg ->
                !arg.mayHaveUnverifiedEntry().isFalse() && !arg.isLiteral(ExprKind.Kind.LIST));

    boolean matchedAny = false;
    Expr<?> currentZ3Result = resultChain.z3Expr();
    BoolExpr currentApprox = resultChain.isApproximate();
    // Z3 is bottom up, but since we are replacing errors with the next matching overload,
    // we should actually process the overloads in reverse order to build the ITE chain.
    for (CelOverloadDecl overload : decl.overloads().asList().reverse()) {
      // Bypasses the SMT ITE soup for cases where we know the exact function call signature.
      if (!hasUnverifiedKind && reference != null && !reference.overloadIds().isEmpty()) {
        if (!reference.overloadIds().contains(overload.overloadId())) {
          continue;
        }
      }

      if (overload.parameterTypes().size() != args.size()) {
        continue;
      }

      CelZ3OverloadTranslator translator =
          functionRegistry.getTranslator(overload.overloadId()).orElse(null);
      if (translator == null) {
        continue;
      }

      Optional<CelZ3OverloadResult> evaluatedResultOpt =
          translator.translate(ctx, typeSystem, context::addConstraint, z3Args, argApproximations);

      if (!evaluatedResultOpt.isPresent()) {
        continue;
      }

      CelZ3OverloadResult evaluatedResult = evaluatedResultOpt.get();

      matchedAny = true;
      List<BoolExpr> typeGuards = new ArrayList<>();
      for (int i = 0; i < z3Args.size(); i++) {
        typeGuards.add(mkTypeGuard(z3Args.get(i), overload.parameterTypes().get(i)));
      }

      BoolExpr typeGuard = CelZ3Exprs.mkAndFlattened(ctx, typeGuards);
      if (typeGuard.isTrue()
          && z3Args.size() == 1
          && z3Args.get(0).equals(evaluatedResult.z3Expr())) {
        return Optional.of(
            TranslatedValue.create(
                    evaluatedResult.z3Expr(), typeSystem, evaluatedResult.isApproximate())
                .withMayHaveUnverifiedEntry(args.get(0).mayHaveUnverifiedEntry()));
      }
      currentZ3Result = ctx.mkITE(typeGuard, evaluatedResult.z3Expr(), currentZ3Result);
      currentApprox =
          (BoolExpr)
              ctx.mkITE(
                  typeGuard,
                  attributeApproximation(
                      functionName, evaluatedResult.isApproximate(), argApproximations),
                  currentApprox);
    }

    if (!matchedAny) {
      return opOpt.isPresent() ? Optional.of(resultChain) : Optional.empty();
    }

    Operator op = opOpt.orElse(null);
    if (op == Operator.IN) {
      TranslatedValue lhs = args.get(0);
      TranslatedValue list = args.get(1);
      currentApprox =
          CelZ3Exprs.mkOrFlattened(ctx, currentApprox, constrainInWitnessTypes(lhs, list, ast));
      BoolExpr isList = typeSystem.isList(list.z3Expr());
      if (CelZ3Equality.isExact(
          ListType.create(context.guaranteedType(lhs, ast)), context.guaranteedType(list, ast))) {
        // IN_LIST matched by terms, but a miss may be past the unroll limit, where elements aren't
        // constrained to the element type (e.g. `!(false in bool_list)` with a 6th element of 1).
        ArithExpr length = ctx.mkLength(typeSystem.getSeq(typeSystem.getListRef(list.z3Expr())));
        currentApprox =
            CelZ3Exprs.mkOrFlattened(
                ctx,
                currentApprox,
                context.recordUnrollLimitApproximation(
                    CelZ3Exprs.mkAndFlattened(
                        ctx,
                        isList,
                        ctx.mkGt(length, ctx.mkInt(comprehensionUnrollLimit)),
                        ctx.mkNot(typeSystem.isTrue(currentZ3Result)))));
      } else if (list.staticType(ast).kind() != CelKind.MAP) {
        // Performance only: maps never take the list overload.
        List<BoolExpr> taints = new ArrayList<>();
        BoolExpr found = equality.listMembership(lhs, list, ast, taints);
        currentZ3Result = ctx.mkITE(isList, typeSystem.wrapBool(found), currentZ3Result);
        currentApprox =
            CelZ3Exprs.mkOrFlattened(
                ctx, currentApprox, ctx.mkAnd(isList, CelZ3Exprs.mkOrFlattened(ctx, taints)));
      }
    } else if (overloadIds.equals(ImmutableList.of("optional_value"))) {
      currentApprox =
          CelZ3Exprs.mkOrFlattened(
              ctx, currentApprox, optionalEmptyApproximation(z3Args.get(0), resultType));
    } else if (overloadIds.equals(ImmutableList.of("type")) && !z3Args.isEmpty()) {
      currentApprox =
          CelZ3Exprs.mkOrFlattened(
              ctx,
              currentApprox,
              context.recordApproximation(
                  CelZ3TranslationContext.EMPTY_CONVERSION_REASON,
                  typeSystem.isEmptyMessage(z3Args.get(0))));
    }

    return Optional.of(
        TranslatedValue.create(
                typeSystem.propagateErrorAndUnknown(functionName, currentZ3Result, z3Args, z3Args),
                typeSystem,
                currentApprox)
            .withMayHaveUnverifiedEntry(
                CelZ3Exprs.mkOrFlattened(
                    ctx,
                    args.stream()
                        .map(TranslatedValue::mayHaveUnverifiedEntry)
                        .collect(toImmutableList()))));
  }

  // Returns an overload's approximation with the part it adds itself recorded as a call
  // approximation.
  private BoolExpr attributeApproximation(
      String functionName, BoolExpr approx, ImmutableList<BoolExpr> argApproximations) {
    // A literal `true` can't be substituted without also replacing the overload's own `true`.
    ImmutableList<BoolExpr> substitutable =
        argApproximations.stream().filter(a -> !a.isTrue()).collect(toImmutableList());
    // Approximations only grow with their arguments', so approx is equivalent to the overload's own
    // part (its value with exact arguments) or approx under some approximate argument.
    BoolExpr own =
        context.recordCallApproximation(
            functionName,
            (BoolExpr) context.withoutApproximation(approx, substitutable).simplify());
    BoolExpr inherited =
        CelZ3Exprs.mkAndFlattened(ctx, approx, CelZ3Exprs.mkOrFlattened(ctx, argApproximations));
    return CelZ3Exprs.mkOrFlattened(ctx, own, inherited);
  }

  /**
   * Constrains keys that {@code InAxiom} may find in a declared map to its key type, and returns
   * where the result stays approximate.
   */
  private BoolExpr constrainInWitnessTypes(
      TranslatedValue lhsTv, TranslatedValue rhsTv, CelAbstractSyntaxTree ast) {
    Expr<?> lhs = lhsTv.z3Expr();
    Expr<?> rhs = rhsTv.z3Expr();
    CelType rhsType = context.guaranteedType(rhsTv, ast);
    if (rhsType instanceof MapType) {
      // IN_MAP probes lhs and its numeric counterparts, which type constraints unrolled up to the
      // limit don't cover (e.g. a string found in a map with int keys).
      ArrayExpr mapPresence = (ArrayExpr) typeSystem.getMapPresence(typeSystem.getMapRef(rhs));
      for (CelZ3TypeSystem.EqualKey key : typeSystem.equalKeys(lhs)) {
        context.addConstraint(
            ctx.mkImplies(
                ctx.mkAnd(
                    typeSystem.isMap(rhs),
                    key.condition(),
                    (BoolExpr) ctx.mkSelect(mapPresence, key.key())),
                typeConstraintGenerator.createTypeConstraintForType(
                    key.key(), ((MapType) rhsType).keyType())));
      }
      return context.isTruncatedMap(rhs);
    }
    // On lists, IN_LIST is exact (lhs has the element type, which compares by terms), or else
    // listMembership compares by CEL equality.
    return ctx.mkAnd(
        typeSystem.isMap(rhs),
        CelZ3Exprs.mkOrFlattened(
            ctx,
            context.isTruncatedMap(rhs),
            equality.mayObserveTruncatedTypeConstraint(ast, lhsTv, rhsTv)));
  }

  /**
   * Translates {@code receiver.or(alternative)}, or {@code orValue} if {@code unwrap}, which only
   * evaluates the alternative if the receiver is empty.
   */
  private TranslatedValue translateOptionalOr(
      String functionName,
      List<TranslatedValue> args,
      CelAbstractSyntaxTree ast,
      CelType resultType,
      boolean unwrap) {
    TranslatedValue receiver = args.get(0);
    TranslatedValue alternative = args.get(1);
    Expr<?> optRef = typeSystem.getOptionalRef(receiver.z3Expr());
    TranslatedValue hasValue =
        TranslatedValue.propagateStrict(
            ctx,
            typeSystem,
            functionName,
            typeSystem.withRuntimeError(
                typeSystem.wrapBool(typeSystem.optHasValue(optRef)),
                ctx.mkNot(typeSystem.isOptional(receiver.z3Expr()))),
            receiver);
    TranslatedValue present =
        unwrap
            ? receiver
                .withZ3Expr(typeSystem.getOptionalValue(optRef), Optional.empty())
                .withApproximation(optionalEmptyApproximation(receiver.z3Expr(), resultType))
            : receiver;
    Expr<?> alt = alternative.z3Expr();
    // `isUnknown` is untested: a model can't be forced to make an unknown input unknown.
    TranslatedValue absent =
        unwrap
            ? alternative
            : alternative.withZ3Expr(
                ctx.mkITE(
                    ctx.mkOr(typeSystem.isOptional(alt), typeSystem.isUnknown(alt)),
                    alt,
                    typeSystem.mkError()),
                Optional.empty());
    return translateConditional(ImmutableList.of(hasValue, present, absent), ast);
  }

  private BoolExpr optionalEmptyApproximation(Expr<?> optExpr, CelType resultType) {
    Expr<?> optRef = typeSystem.getOptionalRef(optExpr);
    return context.recordEmptyApproximation(
        ctx.mkAnd(typeSystem.isOptional(optExpr), typeSystem.optHasValue(optRef)),
        resultType,
        typeSystem.getOptionalValue(optRef));
  }

  private BoolExpr mkTypeGuard(Expr<?> arg, CelType expectedType) {
    switch (expectedType.kind()) {
      case LIST:
        return typeSystem.isList(arg);
      case MAP:
        return typeSystem.isMap(arg);
      case ANY:
      case TYPE_PARAM:
      case DYN:
        // These match everything structurally type-wise, although we might refine this later.
        return ctx.mkTrue();
      case INT:
        return typeSystem.isInt(arg);
      case TIMESTAMP:
        return typeSystem.isTimestamp(arg);
      case DURATION:
        return typeSystem.isDuration(arg);
      case UINT:
        return typeSystem.isUint(arg);
      case DOUBLE:
        return typeSystem.isDouble(arg);
      case BOOL:
        return typeSystem.isBool(arg);
      case STRING:
        return typeSystem.isString(arg);
      case BYTES:
        return typeSystem.isBytes(arg);
      case STRUCT:
        return typeSystem.isStruct(arg);
      case NULL_TYPE:
        return typeSystem.isNull(arg);
      case TYPE:
        return typeSystem.isType(arg);
      case OPAQUE:
        if (expectedType.name().equals(OptionalType.NAME)) {
          return typeSystem.isOptional(arg);
        }
      // Fallthrough
      default:
        throw new UnsupportedOperationException(
            "Unsupported type for dynamic type guard: " + expectedType.kind());
    }
  }

  private TranslatedValue translateOperatorCall(
      Operator op, List<TranslatedValue> args, CelAbstractSyntaxTree ast) {
    switch (op) {
      case NEGATE:
      case LOGICAL_NOT:
      case NOT_STRICTLY_FALSE:
      case OLD_NOT_STRICTLY_FALSE:
        if (args.size() != 1) {
          throw new IllegalArgumentException(
              String.format(
                  "Malformed AST: operator %s expects 1 argument, got %d", op, args.size()));
        }
        break;
      case CONDITIONAL:
        if (args.size() != 3) {
          throw new IllegalArgumentException(
              String.format(
                  "Malformed AST: operator %s expects 3 arguments, got %d", op, args.size()));
        }
        break;
      case LOGICAL_AND:
      case LOGICAL_OR:
        if (args.size() < 2) {
          throw new IllegalArgumentException(
              String.format(
                  "Malformed AST: operator %s expects at least 2 arguments, got %d",
                  op, args.size()));
        }
        break;
      default:
        // All other supported ops are binary (e.g. EQUALS, LESS, ADD, IN)
        if (args.size() != 2) {
          throw new IllegalArgumentException(
              String.format(
                  "Malformed AST: operator %s expects 2 arguments, got %d", op, args.size()));
        }
        break;
    }

    switch (op) {
      case LOGICAL_AND:
        return translateLogicalAndOr(args, true);
      case LOGICAL_OR:
        return translateLogicalAndOr(args, false);
      case LOGICAL_NOT:
        return translateLogicalNot(args, ast);
      case EQUALS:
      case NOT_EQUALS:
        return equality.translate(
            args.get(0), args.get(1), ast, op == Operator.EQUALS, /* shallow= */ false);
      case NEGATE:
      case LESS:
      case GREATER:
      case LESS_EQUALS:
      case GREATER_EQUALS:
      case ADD:
      case SUBTRACT:
      case MULTIPLY:
      case DIVIDE:
      case MODULO:
      case IN:
        // Indicates a type-mismatch in an operator that's not handled
        // by our axioms
        return TranslatedValue.propagateStrict(
            ctx, typeSystem, op.getFunction(), typeSystem.mkError(), args);
      case INDEX:
      case OPTIONAL_INDEX:
        return translateIndex(args, ast, op);
      case CONDITIONAL:
        return translateConditional(args, ast);
      case NOT_STRICTLY_FALSE:
      case OLD_NOT_STRICTLY_FALSE:
        return translateNotStrictlyFalse(args);
      default:
        // For operators we haven't implemented cleanly, just wrap uninterpreted for now.
        return TranslatedValue.propagateStrict(
                ctx, typeSystem, op.getFunction(), typeSystem.mkUnknown(), args)
            .withApproximation(context.recordCallApproximation(op.getFunction(), ctx.mkTrue()));
    }
  }

  private TranslatedValue translateLogicalAndOr(List<TranslatedValue> args, boolean isAnd) {
    TranslatedValue result = args.get(0);
    for (int i = 1; i < args.size(); i++) {
      result = translateBinaryLogicalAndOr(result, args.get(i), isAnd);
    }
    return result;
  }

  private TranslatedValue translateBinaryLogicalAndOr(
      TranslatedValue a, TranslatedValue b, boolean isAnd) {
    BoolExpr aIsBool = a.isZ3Bool();
    BoolExpr bIsBool = b.isZ3Bool();
    BoolExpr aTrue = ctx.mkAnd(aIsBool, (BoolExpr) a.unwrapZ3Bool());
    BoolExpr bTrue = ctx.mkAnd(bIsBool, (BoolExpr) b.unwrapZ3Bool());
    BoolExpr aFalse = ctx.mkAnd(aIsBool, ctx.mkNot((BoolExpr) a.unwrapZ3Bool()));
    BoolExpr bFalse = ctx.mkAnd(bIsBool, ctx.mkNot((BoolExpr) b.unwrapZ3Bool()));

    BoolExpr hasMatch = isAnd ? ctx.mkOr(aFalse, bFalse) : ctx.mkOr(aTrue, bTrue);
    BoolExpr hasUnknown = ctx.mkOr(a.isZ3Unknown(), b.isZ3Unknown());
    // Non-boolean operands are no-overload errors.
    BoolExpr hasError =
        ctx.mkOr(
            ctx.mkNot(ctx.mkOr(aIsBool, a.isZ3Unknown())),
            ctx.mkNot(ctx.mkOr(bIsBool, b.isZ3Unknown())));

    BoolExpr aMatch = isAnd ? aFalse : aTrue;
    BoolExpr bMatch = isAnd ? bFalse : bTrue;

    BoolExpr hasSafeMatch =
        ctx.mkOr(
            ctx.mkAnd(aMatch, ctx.mkNot(a.isApproximate())),
            ctx.mkAnd(bMatch, ctx.mkNot(b.isApproximate())));

    String opName = isAnd ? Operator.LOGICAL_AND.getFunction() : Operator.LOGICAL_OR.getFunction();
    Expr<?> unknownResult =
        typeSystem.isParameterizingUnknowns()
            ? typeSystem.mkParameterizedUnknown(opName, ImmutableList.of(a.z3Expr(), b.z3Expr()))
            : ctx.mkITE(a.isZ3Unknown(), a.z3Expr(), b.z3Expr());

    Expr<?> resultZ3 =
        CelZ3Exprs.SwitchBuilder.newBuilder(ctx)
            .addCase(hasMatch, typeSystem.mkBool(!isAnd))
            .addCase(hasUnknown, unknownResult)
            .addCase(hasError, typeSystem.mkError())
            .build(typeSystem.mkBool(isAnd));

    // An exact short-circuiting operand alone decides the result. Otherwise, an approximate operand
    // may really be the absorbing value (e.g. `unknown && false` is false).
    BoolExpr resultTaint =
        CelZ3Exprs.mkAndFlattened(
            ctx,
            CelZ3Exprs.mkNotFlattened(ctx, hasSafeMatch),
            CelZ3Exprs.mkOrFlattened(ctx, a.isApproximate(), b.isApproximate()));

    return TranslatedValue.create(resultZ3, typeSystem, resultTaint);
  }

  private TranslatedValue translateLogicalNot(
      List<TranslatedValue> args, CelAbstractSyntaxTree ast) {
    TranslatedValue arg = args.get(0);
    CelType type = arg.staticType(ast);

    Expr<?> baseResult = typeSystem.wrapBool(ctx.mkNot((BoolExpr) arg.unwrapZ3Bool()));
    if (!type.equals(SimpleType.BOOL)) {
      baseResult = typeSystem.withRuntimeError(baseResult, ctx.mkNot(arg.isZ3Bool()));
    }

    return TranslatedValue.propagateStrict(
        ctx, typeSystem, Operator.LOGICAL_NOT.getFunction(), baseResult, args);
  }

  /** A list element or map value, read without regard to optionals. */
  private static final class IndexAccess {
    private final BoolExpr valid;
    private final BoolExpr found;
    private final Expr<?> value;

    private IndexAccess(BoolExpr valid, BoolExpr found, Expr<?> value) {
      this.valid = valid;
      this.found = found;
      this.value = value;
    }
  }

  private IndexAccess listAccess(Expr<?> lhsTrans, Expr<?> rhsTrans) {
    SeqExpr<?> seq = typeSystem.getSeq(typeSystem.getListRef(lhsTrans));
    IntExpr index = typeSystem.getInt(rhsTrans);
    return new IndexAccess(
        ctx.mkAnd(typeSystem.isList(lhsTrans), typeSystem.isInt(rhsTrans)),
        ctx.mkAnd(ctx.mkGe(index, ctx.mkInt(0)), ctx.mkLt(index, ctx.mkLength(seq))),
        ctx.mkNth(seq, index));
  }

  private IndexAccess mapAccess(Expr<?> lhsTrans, Expr<?> rhsTrans) {
    ImmutableList<CelZ3TypeSystem.EqualKey> equalKeys = typeSystem.equalKeys(rhsTrans);
    return new IndexAccess(
        typeSystem.isMap(lhsTrans),
        typeSystem.hasEqualKey(lhsTrans, equalKeys),
        typeSystem.valueAtEqualKey(lhsTrans, equalKeys));
  }

  /**
   * Looks up {@code rhsTrans} in the list or map {@code lhsTrans} of type {@code containerType},
   * skipping element type constraints when {@code lhsUnverified} holds.
   */
  private IndexAccess indexAccess(
      Expr<?> lhsTrans, BoolExpr lhsUnverified, Expr<?> rhsTrans, CelType containerType) {
    IndexAccess list = listAccess(lhsTrans, rhsTrans);
    IndexAccess map = mapAccess(lhsTrans, rhsTrans);
    IndexAccess access =
        new IndexAccess(
            ctx.mkOr(list.valid, map.valid),
            (BoolExpr) ctx.mkITE(list.valid, list.found, map.found),
            ctx.mkITE(list.valid, list.value, map.value));
    BoolExpr isRead = ctx.mkAnd(access.valid, access.found);
    context.constrainValidValue(isRead, access.value);
    if (containerType instanceof MapType || containerType instanceof ListType) {
      CelType elemType =
          containerType instanceof MapType
              ? ((MapType) containerType).valueType()
              : ((ListType) containerType).elemType();
      context.addConstraint(
          ctx.mkImplies(
              CelZ3Exprs.mkAndFlattened(ctx, isRead, CelZ3Exprs.mkNotFlattened(ctx, lhsUnverified)),
              typeConstraintGenerator.createTypeConstraintForType(access.value, elemType)));
    }
    return access;
  }

  /**
   * Translates {@code lhs[rhs]} or {@code lhs[?rhs]}, per {@code op}. An optional lhs is indexed
   * optionally (e.g. {@code optional.of([])[0]} is {@code optional.none()}).
   */
  private TranslatedValue translateIndex(
      List<TranslatedValue> args, CelAbstractSyntaxTree ast, Operator op) {
    TranslatedValue lhs = args.get(0);
    TranslatedValue rhs = args.get(1);
    CelType lhsType =
        lhs.celExpr().map(node -> ast.getTypeOrThrow(node.id())).orElse(SimpleType.DYN);
    CelType containerType = lhsType instanceof OptionalType ? lhsType.parameters().get(0) : lhsType;

    Expr<?> lhsTrans = lhs.z3Expr();
    Expr<?> rhsTrans = rhs.z3Expr();
    BoolExpr isOptionalLhs = typeSystem.isOptional(lhsTrans);
    Expr<?> optRef = typeSystem.getOptionalRef(lhsTrans);
    BoolExpr lhsHasValue = typeSystem.optHasValue(optRef);
    lhsTrans = ctx.mkITE(isOptionalLhs, typeSystem.getOptionalValue(optRef), lhsTrans);
    // An empty optional's value can't be read, so constraining it is harmless.
    IndexAccess access =
        indexAccess(lhsTrans, lhs.mayHaveUnverifiedEntry(), rhsTrans, containerType);
    Expr<?> element =
        ctx.mkITE(ctx.mkAnd(access.valid, access.found), access.value, typeSystem.mkError());
    Expr<?> optionalElement =
        ctx.mkITE(
            access.valid,
            ctx.mkITE(
                access.found, context.mkOptionalOf(access.value), typeSystem.mkOptionalNone()),
            typeSystem.mkError());
    Expr<?> actualValue =
        ctx.mkITE(
            isOptionalLhs,
            ctx.mkITE(lhsHasValue, optionalElement, typeSystem.mkOptionalNone()),
            op == Operator.OPTIONAL_INDEX ? optionalElement : element);

    BoolExpr isListIndexTruncated =
        context.recordUnrollLimitApproximation(
            ctx.mkAnd(
                typeSystem.isList(lhsTrans),
                typeSystem.isInt(rhsTrans),
                ctx.mkGe(typeSystem.getInt(rhsTrans), ctx.mkInt(comprehensionUnrollLimit)),
                ctx.mkLt(
                    typeSystem.getInt(rhsTrans),
                    ctx.mkLength(typeSystem.getSeq(typeSystem.getListRef(lhsTrans))))));
    BoolExpr isMapIndexTruncated = context.isTruncatedMap(lhsTrans);
    CelType elemType =
        containerType instanceof MapType
            ? ((MapType) containerType).valueType()
            : containerType instanceof ListType
                ? ((ListType) containerType).elemType()
                : SimpleType.DYN;
    BoolExpr isEmptyRead =
        context.recordEmptyApproximation(
            CelZ3Exprs.mkAndFlattened(
                ctx,
                (BoolExpr) ctx.mkITE(isOptionalLhs, lhsHasValue, ctx.mkTrue()),
                access.valid,
                access.found),
            elemType,
            access.value);
    return TranslatedValue.propagateStrict(ctx, typeSystem, op.getFunction(), actualValue, args)
        .withApproximation(
            CelZ3Exprs.mkOrFlattened(ctx, isListIndexTruncated, isMapIndexTruncated, isEmptyRead));
  }

  private TranslatedValue translateConditional(
      List<TranslatedValue> args, CelAbstractSyntaxTree ast) {
    TranslatedValue cond = args.get(0);
    TranslatedValue trueBranch = args.get(1);
    TranslatedValue falseBranch = args.get(2);
    CelType condType = cond.staticType(ast);

    BoolExpr condTrue = ctx.mkAnd(cond.isZ3Bool(), (BoolExpr) cond.unwrapZ3Bool());

    BoolExpr hasError = cond.isZ3Error();
    BoolExpr hasUnknown = cond.isZ3Unknown();
    if (!condType.equals(SimpleType.BOOL)) {
      hasError = ctx.mkOr(hasError, ctx.mkNot(cond.isZ3Bool()));
    }

    Expr<?> unknownResult =
        typeSystem.isParameterizingUnknowns()
            ? typeSystem.mkParameterizedUnknown(
                Operator.CONDITIONAL.getFunction(),
                ImmutableList.of(cond.z3Expr(), trueBranch.z3Expr(), falseBranch.z3Expr()))
            : cond.z3Expr();

    Expr<?> resultZ3 =
        CelZ3Exprs.SwitchBuilder.newBuilder(ctx)
            .addCase(hasUnknown, unknownResult)
            .addCase(hasError, typeSystem.mkError())
            .addCase(condTrue, trueBranch.z3Expr())
            .build(falseBranch.z3Expr());

    BoolExpr hasSafeError = ctx.mkAnd(hasError, ctx.mkNot(cond.isApproximate()));
    BoolExpr hasSafeUnknown = ctx.mkAnd(hasUnknown, ctx.mkNot(cond.isApproximate()));

    BoolExpr resultTaint =
        (BoolExpr)
            CelZ3Exprs.SwitchBuilder.newBuilder(ctx)
                .addCase(hasUnknown, ctx.mkNot(hasSafeUnknown))
                .addCase(hasError, ctx.mkNot(hasSafeError))
                .addCase(condTrue, ctx.mkOr(cond.isApproximate(), trueBranch.isApproximate()))
                .build(ctx.mkOr(cond.isApproximate(), falseBranch.isApproximate()));

    BoolExpr resultUnverified =
        (BoolExpr)
            CelZ3Exprs.SwitchBuilder.newBuilder(ctx)
                .addCase(condTrue, trueBranch.mayHaveUnverifiedEntry())
                .build(falseBranch.mayHaveUnverifiedEntry());
    return TranslatedValue.create(resultZ3, typeSystem, resultTaint)
        .withMayHaveUnverifiedEntry(resultUnverified);
  }

  private TranslatedValue translateNotStrictlyFalse(List<TranslatedValue> args) {
    TranslatedValue arg = args.get(0);
    BoolExpr isFalse = ctx.mkAnd(arg.isZ3Bool(), ctx.mkNot((BoolExpr) arg.unwrapZ3Bool()));
    return TranslatedValue.create(
        typeSystem.wrapBool(ctx.mkNot(isFalse)), typeSystem, arg.isApproximate());
  }

  /**
   * Whether {@code type} itself is neither dyn nor a type parameter. Unlike {@link #isConcrete},
   * its type parameters may still be (e.g. {@code list(dyn)}).
   */
  static boolean isStaticallyKnown(CelType type) {
    CelKind kind = type.kind();
    return !kind.isDyn() && !kind.isTypeParam();
  }

  /** Whether {@code type} is a list or map whose elements (or keys) have a concrete type. */
  static boolean hasConcreteElements(CelType type) {
    return (type instanceof ListType || type instanceof MapType)
        && isConcrete(type.parameters().get(0));
  }

  /** Whether {@code type} and its type parameters are statically known non-structs. */
  static boolean isConcrete(CelType type) {
    if (type.kind() == CelKind.TYPE) {
      // A type value holds no value of its parameter.
      return true;
    }
    return isStaticallyKnown(type)
        && type.kind() != CelKind.STRUCT
        && type.parameters().stream().allMatch(CelZ3OperatorTranslator::isConcrete);
  }

  CelZ3OperatorTranslator(
      CelZ3TranslationContext context,
      CelZ3FunctionRegistry functionRegistry,
      CelZ3Equality equality) {
    this.ctx = context.ctx();
    this.typeSystem = context.typeSystem();
    this.context = context;
    this.typeConstraintGenerator = context.typeConstraintGenerator();
    this.functionRegistry = functionRegistry;
    this.comprehensionUnrollLimit = context.comprehensionUnrollLimit();
    this.equality = equality;
  }
}
