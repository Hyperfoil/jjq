package io.hyperfoil.tools.jjq.vm;

import io.hyperfoil.tools.jjq.ast.JqExpr;
import io.hyperfoil.tools.jjq.ast.JqExpr.*;
import io.hyperfoil.tools.jjq.value.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.hyperfoil.tools.jjq.vm.Opcode.*;

public final class Compiler {
    private final List<Bytecode.Instruction> code = new ArrayList<>();
    private final List<JqValue> constants = new ArrayList<>();
    private final List<String> names = new ArrayList<>();
    private final Map<String, Integer> nameIndex = new HashMap<>();
    private final List<JqExpr> subExprs = new ArrayList<>();
    private final List<Bytecode.CallInfo> callInfos = new ArrayList<>();
    private final List<int[]> objectLayouts = new ArrayList<>();
    // Indexed variable slots (replaces HashMap access for compiler-known variables)
    private final Map<String, Integer> varSlots = new HashMap<>();
    private int nextVarSlot = 0;

    public static Bytecode compile(JqExpr expr) {
        var compiler = new Compiler();
        compiler.compileExpr(expr);
        compiler.emit(OUTPUT);
        compiler.emit(HALT);
        compiler.peepholeOptimize();
        return compiler.build();
    }

    private Bytecode build() {
        return new Bytecode(
                code.toArray(new Bytecode.Instruction[0]),
                constants.toArray(new JqValue[0]),
                names.toArray(new String[0]),
                subExprs.toArray(new JqExpr[0]),
                callInfos.toArray(new Bytecode.CallInfo[0]),
                objectLayouts.toArray(new int[0][]),
                nextVarSlot
        );
    }

    private int addObjectLayout(int[] nameIndices) {
        objectLayouts.add(nameIndices);
        return objectLayouts.size() - 1;
    }

    private int addConstant(JqValue value) {
        int idx = constants.indexOf(value);
        if (idx >= 0) return idx;
        constants.add(value);
        return constants.size() - 1;
    }

    private int addName(String name) {
        // Intern the name so compiled programs use the same String references
        // as parsed documents — enables reference equality in JqObject.get()
        String interned = JqValues.internFieldName(name);
        return nameIndex.computeIfAbsent(interned, n -> {
            names.add(n);
            return names.size() - 1;
        });
    }

    private int addSubExpr(JqExpr expr) {
        subExprs.add(expr);
        return subExprs.size() - 1;
    }

    private int addCallInfo(String name, int arity, List<JqExpr> args) {
        callInfos.add(new Bytecode.CallInfo(name, arity, args));
        return callInfos.size() - 1;
    }

    private void emit(int op) {
        code.add(new Bytecode.Instruction(op));
    }

    private void emit(int op, int arg1) {
        code.add(new Bytecode.Instruction(op, arg1));
    }

    private void emit(int op, int arg1, int arg2) {
        code.add(new Bytecode.Instruction(op, arg1, arg2));
    }

    private int emitPlaceholder(int op) {
        int pc = currentPc();
        code.add(new Bytecode.Instruction(op, 0));
        return pc;
    }

    private void patch(int pc, int target) {
        var old = code.get(pc);
        code.set(pc, new Bytecode.Instruction(old.op(), target, old.arg2()));
    }

    private int currentPc() {
        return code.size();
    }

    private void compileExpr(JqExpr expr) {
        switch (expr) {
            case IdentityExpr _ -> emit(LOAD_INPUT);

            case LiteralExpr lit -> {
                JqValue v = lit.value();
                if (v instanceof JqNull) emit(PUSH_NULL);
                else if (v.equals(JqBoolean.TRUE)) emit(PUSH_TRUE);
                else if (v.equals(JqBoolean.FALSE)) emit(PUSH_FALSE);
                else emit(PUSH_CONST, addConstant(v));
            }

            case DotFieldExpr df -> {
                emit(LOAD_INPUT);
                emit(DOT_FIELD, addName(df.field()));
            }

            case PipeExpr pipe -> {
                // Optimization: .a.b -> DOT_FIELD2 (single instruction, preserves input)
                if (pipe.left() instanceof DotFieldExpr df1 && pipe.right() instanceof DotFieldExpr df2) {
                    emit(LOAD_INPUT);
                    emit(Opcode.DOT_FIELD2, addName(df1.field()), addName(df2.field()));
                    break;
                }
                // Stack-piped RHS (does not read input register — avoids SET_INPUT):
                if (pipe.right() instanceof DotFieldExpr df) {
                    compileExpr(pipe.left());
                    emit(DOT_FIELD, addName(df.field()));
                    break;
                }
                if (pipe.right() instanceof FuncCallExpr fc) {
                    if (fc.args().isEmpty()) {
                        int inlined = inlineBuiltin(fc.name());
                        if (inlined >= 0) {
                            compileExpr(pipe.left());
                            emit(inlined);
                            break;
                        }
                    } else if (fc.args().size() == 1 && fc.args().getFirst() instanceof LiteralExpr) {
                        int inlined1 = inlineBuiltin1(fc.name());
                        if (inlined1 >= 0) {
                            compileExpr(pipe.left());
                            emitBuiltin1Arg(inlined1, fc.args().getFirst());
                            emit(inlined1);
                            break;
                        }
                    }
                }
                compileExpr(pipe.left());
                emit(SET_INPUT);
                compileExpr(pipe.right());
            }

            case CommaExpr comma -> {
                int forkPc = emitPlaceholder(FORK);
                compileExpr(comma.left());
                int jumpPc = emitPlaceholder(JUMP);
                patch(forkPc, currentPc());
                compileExpr(comma.right());
                patch(jumpPc, currentPc());
            }

            case IterateExpr iter -> {
                compileExpr(iter.expr());
                emit(EACH);
            }

            case IndexExpr idx -> {
                if (idx.optional()) {
                    emitEvalAst(expr);
                    break;
                }
                // Relax guard for literal indices: LiteralExpr never reads the input
                // register, so it's safe even when idx.expr() modifies input (e.g.,
                // .data[0] where .data is compiled as a PipeExpr that sets input).
                boolean indexIsLiteral = idx.index() instanceof LiteralExpr;
                if ((indexIsLiteral || (!modifiesInput(idx.expr()) && !modifiesInput(idx.index())))
                        && !containsGenerator(idx.index())) {
                    compileExpr(idx.expr());
                    compileExpr(idx.index());
                    emit(INDEX);
                } else {
                    emitEvalAst(expr);
                }
            }

            case ArrayConstructExpr arr -> {
                if (arr.body() == null) {
                    emit(PUSH_CONST, addConstant(io.hyperfoil.tools.jjq.value.JqArray.EMPTY));
                } else if (tryEmitCollectSelectIterate(arr)) {
                    // Fused collect-select-iterate emitted
                } else if (tryEmitCollectIterate(arr)) {
                    // Fused collect-iterate emitted
                } else {
                    emit(COLLECT_BEGIN);
                    int forkPc = emitPlaceholder(FORK);
                    compileExpr(arr.body());
                    emit(COLLECT_ADD);
                    patch(forkPc, currentPc());
                    emit(COLLECT_END);
                }
            }

            case NegateExpr neg -> {
                compileExpr(neg.expr());
                emit(NEGATE);
            }

            case ArithmeticExpr arith -> {
                // Constant folding: if both sides are literals, compute at compile time
                JqValue folded = tryFoldArithmetic(arith);
                if (folded != null) {
                    emit(PUSH_CONST, addConstant(folded));
                } else if (!modifiesInput(arith.left())
                        && !containsGenerator(arith.left()) && !containsGenerator(arith.right())) {
                    compileExpr(arith.left());
                    compileExpr(arith.right());
                    emit(switch (arith.op()) {
                        case ADD -> ADD;
                        case SUB -> SUB;
                        case MUL -> MUL;
                        case DIV -> DIV;
                        case MOD -> MOD;
                    });
                } else {
                    emitEvalAst(expr);
                }
            }

            case ComparisonExpr comp -> {
                JqValue folded = tryFoldComparison(comp);
                if (folded != null) {
                    if (folded.equals(JqBoolean.TRUE)) emit(PUSH_TRUE);
                    else emit(PUSH_FALSE);
                } else if (!modifiesInput(comp.left())
                        && !containsGenerator(comp.left()) && !containsGenerator(comp.right())) {
                    compileExpr(comp.left());
                    compileExpr(comp.right());
                    emit(switch (comp.op()) {
                        case EQ -> Opcode.EQ;
                        case NEQ -> Opcode.NEQ;
                        case LT -> Opcode.LT;
                        case GT -> Opcode.GT;
                        case LE -> Opcode.LE;
                        case GE -> Opcode.GE;
                    });
                } else {
                    emitEvalAst(expr);
                }
            }

            case LogicalExpr log -> {
                if (!modifiesInput(log.left()) && !modifiesInput(log.right())
                        && !containsGenerator(log.left()) && !containsGenerator(log.right())) {
                    if (log.op() == JqExpr.LogicalExpr.Op.AND) {
                        compileExpr(log.left());
                        int jumpFalse1 = emitPlaceholder(JUMP_IF_FALSE);
                        compileExpr(log.right());
                        int jumpFalse2 = emitPlaceholder(JUMP_IF_FALSE);
                        emit(PUSH_TRUE);
                        int jumpEnd = emitPlaceholder(JUMP);
                        int falsePc = currentPc();
                        patch(jumpFalse1, falsePc);
                        patch(jumpFalse2, falsePc);
                        emit(PUSH_FALSE);
                        patch(jumpEnd, currentPc());
                    } else { // OR
                        compileExpr(log.left());
                        int jumpTrue1 = emitPlaceholder(JUMP_IF_TRUE);
                        compileExpr(log.right());
                        int jumpTrue2 = emitPlaceholder(JUMP_IF_TRUE);
                        emit(PUSH_FALSE);
                        int jumpEnd = emitPlaceholder(JUMP);
                        int truePc = currentPc();
                        patch(jumpTrue1, truePc);
                        patch(jumpTrue2, truePc);
                        emit(PUSH_TRUE);
                        patch(jumpEnd, currentPc());
                    }
                } else {
                    emitEvalAst(expr);
                }
            }

            case NotExpr notExpr -> {
                compileExpr(notExpr.expr());
                emit(NOT);
            }

            case IfExpr ifExpr -> {
                var endJumps = new ArrayList<Integer>();
                compileExpr(ifExpr.condition());
                int jumpFalse = emitPlaceholder(JUMP_IF_FALSE);
                compileExpr(ifExpr.thenBranch());
                endJumps.add(emitPlaceholder(JUMP));
                patch(jumpFalse, currentPc());

                for (var elif : ifExpr.elifs()) {
                    compileExpr(elif.condition());
                    jumpFalse = emitPlaceholder(JUMP_IF_FALSE);
                    compileExpr(elif.body());
                    endJumps.add(emitPlaceholder(JUMP));
                    patch(jumpFalse, currentPc());
                }

                if (ifExpr.elseBranch() != null) {
                    compileExpr(ifExpr.elseBranch());
                } else {
                    emit(LOAD_INPUT);
                }

                int endPc = currentPc();
                for (int jp : endJumps) patch(jp, endPc);
            }

            case TryCatchExpr tc -> {
                int tryBeginPc = emitPlaceholder(TRY_BEGIN);
                compileExpr(tc.tryExpr());
                emit(TRY_END);
                int jumpEnd = emitPlaceholder(JUMP);
                patch(tryBeginPc, currentPc());
                if (tc.catchExpr() != null) {
                    // Error message is on stack, set as input for catch
                    emit(SET_INPUT);
                    compileExpr(tc.catchExpr());
                } else {
                    emit(POP); // discard error, produce nothing
                    emit(BACKTRACK);
                }
                patch(jumpEnd, currentPc());
            }

            case VariableRefExpr vr -> {
                Integer slot = varSlots.get(vr.name());
                if (slot != null) {
                    emit(LOAD_SLOT, slot);
                } else {
                    emit(LOAD_VAR, addName(vr.name()));
                }
            }

            case VariableBindExpr vb -> {
                boolean exprModifiesInput = modifiesInput(vb.expr());
                if (exprModifiesInput) {
                    emit(LOAD_INPUT); // save current input on stack
                }
                compileExpr(vb.expr());
                int slot = nextVarSlot++;
                boolean needsEnv = bodyUsesTreeWalker(vb.body());
                if (needsEnv) {
                    emit(PUSH_SCOPE);
                    emit(DUP);
                    emit(STORE_SLOT, slot);
                    emit(STORE_VAR, addName(vb.variable()));
                } else {
                    emit(STORE_SLOT, slot);
                }
                if (exprModifiesInput) {
                    // saved input is now on top of stack (expr result was consumed by STORE_SLOT/STORE_VAR)
                    emit(SET_INPUT); // restore original input
                }
                Integer prevSlot = varSlots.put(vb.variable(), slot);
                try {
                    compileExpr(vb.body());
                } finally {
                    if (prevSlot != null) {
                        varSlots.put(vb.variable(), prevSlot);
                    } else {
                        varSlots.remove(vb.variable());
                    }
                }
                if (needsEnv) {
                    emit(POP_SCOPE);
                }
            }

            case ReduceExpr red -> {
                // Try fused reduce for simple patterns: reduce .[] as $x (INIT; . OP $x)
                if (tryEmitFusedReduce(red)) break;

                // reduce .source as $x (init; update)
                int accSlot = nextVarSlot++;
                int origSlot = nextVarSlot++;
                int varSlot = nextVarSlot++;
                emit(LOAD_INPUT);
                emit(STORE_SLOT, origSlot); // save original input
                compileExpr(red.init());
                emit(STORE_SLOT, accSlot);
                int forkPc = emitPlaceholder(FORK); // catch source exhaustion
                // Restore original input for source evaluation
                emit(LOAD_SLOT, origSlot);
                emit(SET_INPUT);
                compileExpr(red.source());
                boolean needsEnv = bodyUsesTreeWalker(red.update());
                if (needsEnv) {
                    emit(DUP);
                    emit(STORE_SLOT, varSlot);
                    emit(PUSH_SCOPE);
                    emit(STORE_VAR, addName(red.variable()));
                } else {
                    emit(STORE_SLOT, varSlot);
                }
                // Set input = accumulator for update expression
                emit(LOAD_SLOT, accSlot);
                emit(SET_INPUT);
                Integer prevSlot = varSlots.put(red.variable(), varSlot);
                try {
                    compileExpr(red.update());
                } finally {
                    if (prevSlot != null) {
                        varSlots.put(red.variable(), prevSlot);
                    } else {
                        varSlots.remove(red.variable());
                    }
                }
                if (needsEnv) {
                    emit(POP_SCOPE);
                }
                emit(STORE_SLOT, accSlot);
                emit(BACKTRACK); // get next source value
                patch(forkPc, currentPc());
                emit(LOAD_SLOT, accSlot);
            }

            case FuncCallExpr fc -> {
                // Inline common zero-arg builtins
                if (fc.args().isEmpty()) {
                    int inlined = inlineBuiltin(fc.name());
                    if (inlined >= 0) {
                        emit(LOAD_INPUT);
                        emit(inlined);
                        break;
                    }
                }
                // Inline common 1-arg builtins (has, startswith, endswith) and native select(cond)
                if (fc.args().size() == 1) {
                    int inlined1 = inlineBuiltin1(fc.name());
                    if (inlined1 >= 0) {
                        JqExpr arg = fc.args().getFirst();
                        if (!modifiesInput(arg) && !containsGenerator(arg)) {
                            emit(LOAD_INPUT);
                            emitBuiltin1Arg(inlined1, arg);
                            emit(inlined1);
                            break;
                        }
                    }
                    // Native select(cond): condition ? pass-through : backtrack
                    if ("select".equals(fc.name())) {
                        JqExpr cond = fc.args().getFirst();
                        if (!modifiesInput(cond)) {
                            compileExpr(cond);
                            int jumpTrue = emitPlaceholder(JUMP_IF_TRUE);
                            emit(BACKTRACK);
                            patch(jumpTrue, currentPc());
                            emit(LOAD_INPUT);
                            break;
                        } else if (!bodyUsesTreeWalker(cond)) {
                            int origSlot = nextVarSlot++;
                            emit(LOAD_INPUT);
                            emit(STORE_SLOT, origSlot);
                            compileExpr(cond);
                            int jumpTrue = emitPlaceholder(JUMP_IF_TRUE);
                            emit(BACKTRACK);
                            patch(jumpTrue, currentPc());
                            emit(LOAD_SLOT, origSlot);
                            emit(SET_INPUT_PEEK);
                            break;
                        }
                    }
                }
                int ci = addCallInfo(fc.name(), fc.args().size(), fc.args());
                emit(CALL_FUNC, ci);
            }

            case FuncDefExpr _ -> emitEvalAst(expr);

            case StringInterpolationExpr si -> {
                boolean canCompile = true;
                for (var part : si.parts()) {
                    if (containsGenerator(part)) {
                        canCompile = false;
                        break;
                    }
                }
                if (canCompile) {
                    int n = si.parts().size();
                    // Check if any part (except last) modifies input
                    boolean needsInputSave = false;
                    if (n > 1) {
                        for (int i = 0; i < n - 1; i++) {
                            if (modifiesInput(si.parts().get(i))) {
                                needsInputSave = true;
                                break;
                            }
                        }
                    }
                    for (int i = 0; i < n; i++) {
                        boolean isLast = (i == n - 1);
                        if (needsInputSave && !isLast) {
                            emit(LOAD_INPUT);
                        }
                        compileExpr(si.parts().get(i));
                        if (needsInputSave && !isLast) {
                            emit(SWAP);
                            emit(SET_INPUT);
                        }
                    }
                    emit(STRING_CONCAT, n);
                } else {
                    emitEvalAst(expr);
                }
            }

            case AlternativeExpr alt -> {
                if (isSingleOutputExpr(alt.left()) && isSingleOutputExpr(alt.right())
                        && !modifiesInput(alt.left()) && !modifiesInput(alt.right())) {
                    compileExpr(alt.left());
                    emit(DUP);
                    int jumpTrue = emitPlaceholder(JUMP_IF_TRUE);
                    emit(POP);
                    compileExpr(alt.right());
                    patch(jumpTrue, currentPc());
                } else {
                    emitEvalAst(expr);
                }
            }

            case RecurseExpr _ -> emitEvalAst(expr);

            case SliceExpr _ -> emitEvalAst(expr);

            case ObjectConstructExpr obj -> {
                // Check if all entries have literal string keys and no generators
                boolean canCompile = true;
                for (var entry : obj.entries()) {
                    if (!(entry.key() instanceof LiteralExpr lit && lit.value() instanceof JqString)) {
                        canCompile = false;
                        break;
                    }
                    if (containsGenerator(entry.value())) {
                        canCompile = false;
                        break;
                    }
                }
                if (canCompile && !obj.entries().isEmpty()) {
                    // Check if any value expression (except the last) modifies input
                    boolean needsInputSave = false;
                    if (obj.entries().size() > 1) {
                        for (int i = 0; i < obj.entries().size() - 1; i++) {
                            if (modifiesInput(obj.entries().get(i).value())) {
                                needsInputSave = true;
                                break;
                            }
                        }
                    }
                    // Compile each value expression
                    int n = obj.entries().size();
                    for (int i = 0; i < n; i++) {
                        boolean isLast = (i == n - 1);
                        if (needsInputSave && !isLast) {
                            emit(LOAD_INPUT);  // save input on stack
                        }
                        compileExpr(obj.entries().get(i).value());
                        if (needsInputSave && !isLast) {
                            emit(SWAP);        // move saved input above value
                            emit(SET_INPUT);   // restore input, pop saved copy
                        }
                    }
                    // Build the name layout
                    int[] nameIndices = new int[obj.entries().size()];
                    for (int i = 0; i < obj.entries().size(); i++) {
                        String key = ((JqString) ((LiteralExpr) obj.entries().get(i).key()).value()).stringValue();
                        nameIndices[i] = addName(key);
                    }
                    int layoutIdx = addObjectLayout(nameIndices);
                    emit(BUILD_OBJECT, obj.entries().size(), layoutIdx);
                } else {
                    emitEvalAst(expr);
                }
            }

            case UpdateExpr _ -> emitEvalAst(expr);
            case AssignExpr _ -> emitEvalAst(expr);
            case AddAssignExpr _ -> emitEvalAst(expr);
            case SubAssignExpr _ -> emitEvalAst(expr);
            case MulAssignExpr _ -> emitEvalAst(expr);
            case DivAssignExpr _ -> emitEvalAst(expr);
            case ModAssignExpr _ -> emitEvalAst(expr);
            case AlternativeAssignExpr _ -> emitEvalAst(expr);

            case LabelExpr _ -> emitEvalAst(expr);
            case BreakExpr _ -> emitEvalAst(expr);
            case FormatExpr _ -> emitEvalAst(expr);
            case PathExpr _ -> emitEvalAst(expr);
            case ForeachExpr _ -> emitEvalAst(expr);
            case OptionalExpr _ -> emitEvalAst(expr);
        }
    }

    /**
     * Try to emit a fused COLLECT_ITERATE for [.[] | simple-expr], [.field[] | simple-expr],
     * or [.field[].a.b...] (left-associative pipe chain with iterate at the root).
     * <p>
     * Walks left through the pipe chain to find the IterateExpr, then treats everything
     * to the right as the body. Handles both:
     * <ul>
     *   <li>{@code PipeExpr(IterateExpr(source), body)} — direct</li>
     *   <li>{@code PipeExpr(PipeExpr(...IterateExpr(source), a), b)} — left-associative chain</li>
     * </ul>
     */
    private static void flattenPipe(JqExpr expr, List<JqExpr> out) {
        if (expr instanceof PipeExpr pipe) {
            flattenPipe(pipe.left(), out);
            flattenPipe(pipe.right(), out);
        } else {
            out.add(expr);
        }
    }

    private boolean tryEmitCollectIterate(ArrayConstructExpr arr) {
        JqExpr body = arr.body();
        if (!(body instanceof PipeExpr)) return false;

        // Flatten left- and right-associative pipe chains so both [.[] | a | b]
        // and [.field[].a.b] find the root IterateExpr.
        var stages = new ArrayList<JqExpr>();
        flattenPipe(body, stages);
        if (stages.size() < 2 || !(stages.getFirst() instanceof IterateExpr iter)) return false;
        JqExpr iterSource = iter.expr();
        List<JqExpr> bodyParts = stages.subList(1, stages.size());

        // Source must be single-output and not contain generators
        if (!isSingleOutputExpr(iterSource) || containsGenerator(iterSource)) return false;
        // All body parts must be single-output and bytecode-only
        for (var part : bodyParts) {
            if (!isSingleOutputExpr(part) || bodyUsesTreeWalker(part)) return false;
        }

        // Single field-access body: [.src[] | .field] or [.src[] | .["field"]]
        // compiles to COLLECT_FIELD with resolve-once positional access.
        if (bodyParts.size() == 1) {
            JqExpr part = bodyParts.getFirst();
            if (part instanceof DotFieldExpr df) {
                compileExpr(iterSource);
                emit(COLLECT_FIELD, addName(df.field()), 0);
                return true;
            }
            if (part instanceof IndexExpr idx && !idx.optional() && idx.expr() instanceof IdentityExpr
                    && idx.index() instanceof LiteralExpr lit && lit.value() instanceof JqString s) {
                compileExpr(iterSource);
                emit(COLLECT_FIELD, addName(s.stringValue()), 1);
                return true;
            }
        }

        // Emit: <source bytecode>, COLLECT_ITERATE <bodyLen>, <body bytecode>
        compileExpr(iterSource);
        int collectPc = currentPc();
        emitPlaceholder(COLLECT_ITERATE); // will patch with body length
        int bodyStart = currentPc();
        // Reconstruct and compile the body as a left-associative pipe chain so
        // (.a, .b) collapses into DOT_FIELD2 (.a.b).
        JqExpr mapBody = bodyParts.getFirst();
        for (int i = 1; i < bodyParts.size(); i++) {
            mapBody = new PipeExpr(mapBody, bodyParts.get(i), null);
        }
        compileExpr(mapBody);
        int bodyLen = currentPc() - bodyStart;
        patch(collectPc, bodyLen);
        return true;
    }

    /**
     * Try to emit a fused COLLECT_SELECT_ITERATE for [.[] | select(cond) | expr]
     * or [.field[] | select(cond) | expr].
     * <p>
     * Flattens the pipe chain to find the IterateExpr, then locates the
     * select() call and treats everything after it as the map expression.
     */
    private boolean tryEmitCollectSelectIterate(ArrayConstructExpr arr) {
        JqExpr body = arr.body();
        if (!(body instanceof PipeExpr)) return false;

        // Flatten left- and right-associative pipe chains
        var stages = new ArrayList<JqExpr>();
        flattenPipe(body, stages);
        if (stages.size() < 3 || !(stages.getFirst() instanceof IterateExpr iter)) return false;
        JqExpr iterSource = iter.expr();

        // Source must be single-output and not contain generators
        if (!isSingleOutputExpr(iterSource) || containsGenerator(iterSource)) return false;

        // First stage after IterateExpr must be select(cond)
        JqExpr firstPart = stages.get(1);
        if (!(firstPart instanceof FuncCallExpr selectCall)
                || !"select".equals(selectCall.name()) || selectCall.args().size() != 1) {
            return false;
        }
        JqExpr cond = selectCall.args().getFirst();

        // Everything after select is the map expression
        JqExpr mapExpr = stages.get(2);
        for (int i = 3; i < stages.size(); i++) {
            mapExpr = new PipeExpr(mapExpr, stages.get(i), null);
        }

        // Both condition and map expression must be single-output and bytecode-only
        if (!isSingleOutputExpr(cond) || bodyUsesTreeWalker(cond)) return false;
        if (!isSingleOutputExpr(mapExpr) || modifiesInput(mapExpr) || bodyUsesTreeWalker(mapExpr)) return false;

        boolean condModifiesInput = modifiesInput(cond);

        // Emit: <source bytecode>, COLLECT_SELECT_ITERATE <bodyLen>, [save input], <cond bytecode>, JUMP_IF_FALSE <skip>, [restore input], <mapExpr bytecode>
        compileExpr(iterSource);
        int collectPc = currentPc();
        emitPlaceholder(COLLECT_SELECT_ITERATE);
        int bodyStart = currentPc();
        int origSlot = -1;
        if (condModifiesInput) {
            origSlot = nextVarSlot++;
            emit(LOAD_INPUT);
            emit(STORE_SLOT, origSlot);
        }
        // Compile condition
        compileExpr(cond);
        int jumpFalsePc = emitPlaceholder(JUMP_IF_FALSE);
        if (condModifiesInput) {
            emit(LOAD_SLOT, origSlot);
            emit(SET_INPUT);
        }
        // Compile map expression
        compileExpr(mapExpr);
        int bodyLen = currentPc() - bodyStart;
        patch(collectPc, bodyLen);
        // Patch JUMP_IF_FALSE to point to end of body (bodyStart + bodyLen)
        patch(jumpFalsePc, bodyStart + bodyLen);
        return true;
    }

    /**
     * Try to emit a fused REDUCE_ITERATE for reduce .[] as $x (INIT; . OP $x)
     * or reduce .field[] as $x (INIT; . OP $x)
     * where INIT is a literal and OP is +, -, or *.
     */
    private boolean tryEmitFusedReduce(ReduceExpr red) {
        if (!(red.source() instanceof IterateExpr iter)) return false;
        JqExpr iterSource = iter.expr();
        // Source must be single-output and not contain generators
        if (!isSingleOutputExpr(iterSource) || containsGenerator(iterSource)) return false;
        if (!(red.init() instanceof LiteralExpr initLit)) return false;
        if (!(red.update() instanceof ArithmeticExpr arith)) return false;
        // update must be: . OP $x
        if (!(arith.left() instanceof IdentityExpr)) return false;
        if (!(arith.right() instanceof VariableRefExpr vr)) return false;
        if (!vr.name().equals(red.variable())) return false;
        int opCode = switch (arith.op()) {
            case ADD -> 0;
            case SUB -> 1;
            case MUL -> 2;
            default -> -1;
        };
        if (opCode < 0) return false;

        int initIdx = addConstant(initLit.value());
        compileExpr(iterSource);
        emit(REDUCE_ITERATE, initIdx, opCode);
        return true;
    }

    /**
     * Check if an expression produces exactly one output per input
     * (no generators, no backtracking, no pipes that change input).
     */
    private boolean isSingleOutputExpr(JqExpr expr) {
        return switch (expr) {
            case IdentityExpr _ -> true;
            case LiteralExpr _ -> true;
            case VariableRefExpr _ -> true;
            case DotFieldExpr _ -> true;
            case NegateExpr n -> isSingleOutputExpr(n.expr());
            case ArithmeticExpr a -> isSingleOutputExpr(a.left()) && isSingleOutputExpr(a.right());
            case ComparisonExpr c -> isSingleOutputExpr(c.left()) && isSingleOutputExpr(c.right());
            case LogicalExpr l -> isSingleOutputExpr(l.left()) && isSingleOutputExpr(l.right());
            case NotExpr n -> isSingleOutputExpr(n.expr());
            case FuncCallExpr fc -> (fc.args().isEmpty() && inlineBuiltin(fc.name()) >= 0
                    && !isFilterBuiltin(fc.name()))
                    || (fc.args().size() == 1 && inlineBuiltin1(fc.name()) >= 0
                    && !modifiesInput(fc.args().getFirst())
                    && isSingleOutputExpr(fc.args().getFirst()));
            case ObjectConstructExpr obj -> {
                boolean allSingle = true;
                for (var entry : obj.entries()) {
                    if (!(entry.key() instanceof LiteralExpr lit && lit.value() instanceof JqString)) {
                        allSingle = false; break;
                    }
                    if (!isSingleOutputExpr(entry.value())) {
                        allSingle = false; break;
                    }
                }
                yield allSingle;
            }
            case StringInterpolationExpr si -> {
                boolean allSingle = true;
                for (var part : si.parts()) {
                    if (!isSingleOutputExpr(part)) { allSingle = false; break; }
                }
                yield allSingle;
            }
            case PipeExpr p -> isSingleOutputExpr(p.left()) && isSingleOutputExpr(p.right());
            case IndexExpr i -> !i.optional() && isSingleOutputExpr(i.expr()) && isSingleOutputExpr(i.index());
            case IfExpr ifE -> {
                if (!isSingleOutputExpr(ifE.condition()) || !isSingleOutputExpr(ifE.thenBranch())
                        || (ifE.elseBranch() != null && !isSingleOutputExpr(ifE.elseBranch()))) {
                    yield false;
                }
                boolean allSingle = true;
                for (var elif : ifE.elifs()) {
                    if (!isSingleOutputExpr(elif.condition()) || !isSingleOutputExpr(elif.body())) {
                        allSingle = false;
                        break;
                    }
                }
                yield allSingle;
            }
            default -> false;
        };
    }

    private boolean bodyUsesTreeWalker(JqExpr expr) {
        return switch (expr) {
            case IdentityExpr _ -> false;
            case LiteralExpr _ -> false;
            case VariableRefExpr _ -> false;
            case DotFieldExpr _ -> false;
            case NegateExpr n -> bodyUsesTreeWalker(n.expr());
            case ArithmeticExpr a -> modifiesInput(a.left()) || modifiesInput(a.right())
                    || containsGenerator(a.left()) || containsGenerator(a.right())
                    || bodyUsesTreeWalker(a.left()) || bodyUsesTreeWalker(a.right());
            case ComparisonExpr c -> modifiesInput(c.left()) || modifiesInput(c.right())
                    || containsGenerator(c.left()) || containsGenerator(c.right())
                    || bodyUsesTreeWalker(c.left()) || bodyUsesTreeWalker(c.right());
            case PipeExpr p -> bodyUsesTreeWalker(p.left()) || bodyUsesTreeWalker(p.right());
            case ArrayConstructExpr a -> a.body() != null && bodyUsesTreeWalker(a.body());
            case IterateExpr i -> bodyUsesTreeWalker(i.expr());
            case CommaExpr c -> bodyUsesTreeWalker(c.left()) || bodyUsesTreeWalker(c.right());
            case IfExpr i -> {
                if (bodyUsesTreeWalker(i.condition()) || bodyUsesTreeWalker(i.thenBranch())
                        || (i.elseBranch() != null && bodyUsesTreeWalker(i.elseBranch()))) {
                    yield true;
                }
                boolean uses = false;
                for (var elif : i.elifs()) {
                    if (bodyUsesTreeWalker(elif.condition()) || bodyUsesTreeWalker(elif.body())) {
                        uses = true;
                        break;
                    }
                }
                yield uses;
            }
            case NotExpr n -> bodyUsesTreeWalker(n.expr());
            case LogicalExpr l -> modifiesInput(l.left()) || modifiesInput(l.right())
                    || containsGenerator(l.left()) || containsGenerator(l.right())
                    || bodyUsesTreeWalker(l.left()) || bodyUsesTreeWalker(l.right());
            case ReduceExpr r -> bodyUsesTreeWalker(r.source()) || bodyUsesTreeWalker(r.init()) || bodyUsesTreeWalker(r.update());
            case VariableBindExpr vb -> bodyUsesTreeWalker(vb.expr()) || bodyUsesTreeWalker(vb.body());
            case FuncCallExpr fc -> {
                if (fc.args().isEmpty() && inlineBuiltin(fc.name()) >= 0) yield false;
                if (fc.args().size() == 1) {
                    JqExpr arg = fc.args().getFirst();
                    if (inlineBuiltin1(fc.name()) >= 0 && !modifiesInput(arg) && !containsGenerator(arg)) {
                        yield bodyUsesTreeWalker(arg);
                    }
                    if ("select".equals(fc.name())) {
                        yield bodyUsesTreeWalker(arg);
                    }
                }
                yield true;
            }
            case TryCatchExpr tc -> bodyUsesTreeWalker(tc.tryExpr()) || (tc.catchExpr() != null && bodyUsesTreeWalker(tc.catchExpr()));
            case AlternativeExpr a -> !isSingleOutputExpr(a.left()) || !isSingleOutputExpr(a.right())
                    || modifiesInput(a.left()) || modifiesInput(a.right())
                    || bodyUsesTreeWalker(a.left()) || bodyUsesTreeWalker(a.right());
            case IndexExpr i -> i.optional() || containsGenerator(i.index())
                    || modifiesInput(i.expr()) || modifiesInput(i.index())
                    || bodyUsesTreeWalker(i.expr()) || bodyUsesTreeWalker(i.index());
            case ObjectConstructExpr obj -> {
                boolean usesTreeWalker = false;
                for (var entry : obj.entries()) {
                    if (!(entry.key() instanceof LiteralExpr lit && lit.value() instanceof JqString)) {
                        usesTreeWalker = true; break;
                    }
                    if (containsGenerator(entry.value()) || bodyUsesTreeWalker(entry.value())) {
                        usesTreeWalker = true; break;
                    }
                }
                yield usesTreeWalker;
            }
            case StringInterpolationExpr si -> {
                boolean usesTreeWalker = false;
                for (var part : si.parts()) {
                    if (containsGenerator(part) || bodyUsesTreeWalker(part)) {
                        usesTreeWalker = true; break;
                    }
                }
                yield usesTreeWalker;
            }
            default -> true; // EVAL_AST, CALL_FUNC, etc.
        };
    }

    private void emitEvalAst(JqExpr expr) {
        int idx = addSubExpr(expr);
        emit(EVAL_AST, idx);
    }

    private JqValue tryFoldArithmetic(ArithmeticExpr arith) {
        if (arith.left() instanceof LiteralExpr ll && arith.right() instanceof LiteralExpr rl) {
            try {
                return switch (arith.op()) {
                    case ADD -> ll.value().add(rl.value());
                    case SUB -> ll.value().subtract(rl.value());
                    case MUL -> ll.value().multiply(rl.value());
                    case DIV -> ll.value().divide(rl.value());
                    case MOD -> ll.value().modulo(rl.value());
                };
            } catch (Exception e) {
                return null; // can't fold, compile normally
            }
        }
        return null;
    }

    private JqValue tryFoldComparison(ComparisonExpr comp) {
        if (comp.left() instanceof LiteralExpr ll && comp.right() instanceof LiteralExpr rl) {
            try {
                boolean result = switch (comp.op()) {
                    case EQ -> ll.value().equals(rl.value());
                    case NEQ -> !ll.value().equals(rl.value());
                    case LT -> ll.value().compareTo(rl.value()) < 0;
                    case GT -> ll.value().compareTo(rl.value()) > 0;
                    case LE -> ll.value().compareTo(rl.value()) <= 0;
                    case GE -> ll.value().compareTo(rl.value()) >= 0;
                };
                return JqBoolean.of(result);
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    private void peepholeOptimize() {
        for (int i = 0; i < code.size() - 1; i++) {
            var curr = code.get(i);
            var next = code.get(i + 1);

            // LOAD_INPUT followed by SET_INPUT is a no-op (sets input to itself)
            if (curr.op() == LOAD_INPUT && next.op() == SET_INPUT) {
                if (!isJumpTarget(i) && !isJumpTarget(i + 1)) {
                    code.set(i, new Bytecode.Instruction(NOP));
                    code.set(i + 1, new Bytecode.Instruction(NOP));
                }
            }

            // SET_INPUT followed by LOAD_INPUT → SET_INPUT_PEEK (value stays on stack)
            if (curr.op() == SET_INPUT && next.op() == LOAD_INPUT) {
                if (!isJumpTarget(i) && !isJumpTarget(i + 1)) {
                    code.set(i, new Bytecode.Instruction(SET_INPUT_PEEK));
                    code.set(i + 1, new Bytecode.Instruction(NOP));
                }
            }
        }
    }

    private boolean isJumpTarget(int pc) {
        for (var inst : code) {
            if ((inst.op() == FORK || inst.op() == JUMP || inst.op() == JUMP_IF_TRUE
                    || inst.op() == JUMP_IF_FALSE || inst.op() == TRY_BEGIN)
                    && inst.arg1() == pc) {
                return true;
            }
        }
        return false;
    }

    private int inlineBuiltin(String name) {
        return switch (name) {
            case "length" -> BUILTIN_LENGTH;
            case "type" -> BUILTIN_TYPE;
            case "keys" -> BUILTIN_KEYS;
            case "values" -> BUILTIN_VALUES;
            case "not" -> BUILTIN_NOT;
            case "empty" -> BUILTIN_EMPTY;
            case "tostring" -> BUILTIN_TOSTRING;
            case "tonumber" -> BUILTIN_TONUMBER;
            case "add" -> BUILTIN_ADD;
            case "reverse" -> BUILTIN_REVERSE;
            case "sort" -> BUILTIN_SORT;
            case "min" -> BUILTIN_MIN;
            case "max" -> BUILTIN_MAX;
            case "flatten" -> BUILTIN_FLATTEN;
            case "unique" -> BUILTIN_UNIQUE;
            case "floor" -> BUILTIN_FLOOR;
            case "ceil" -> BUILTIN_CEIL;
            case "round" -> BUILTIN_ROUND;
            case "abs" -> BUILTIN_ABS;
            case "tojson" -> BUILTIN_TOJSON;
            case "fromjson" -> BUILTIN_FROMJSON;
            default -> -1;
        };
    }

    private int inlineBuiltin1(String name) {
        return switch (name) {
            case "has" -> BUILTIN_HAS;
            case "startswith" -> BUILTIN_STARTSWITH;
            case "endswith" -> BUILTIN_ENDSWITH;
            default -> -1;
        };
    }

    private boolean isStackPipeRight(JqExpr right) {
        if (right instanceof DotFieldExpr) return true;
        if (right instanceof FuncCallExpr fc) {
            if (fc.args().isEmpty() && inlineBuiltin(fc.name()) >= 0) return true;
            if (fc.args().size() == 1 && inlineBuiltin1(fc.name()) >= 0
                    && fc.args().getFirst() instanceof LiteralExpr) return true;
        }
        return false;
    }

    private void emitBuiltin1Arg(int op, JqExpr arg) {
        if (op == BUILTIN_HAS && arg instanceof LiteralExpr lit && lit.value() instanceof JqString s) {
            emit(PUSH_CONST, addConstant(JqString.of(JqValues.internFieldName(s.stringValue()))));
        } else {
            compileExpr(arg);
        }
    }

    /** Builtins that can produce 0 outputs (filters) — not safe for COLLECT_ITERATE single-output path */
    private boolean isFilterBuiltin(String name) {
        return "values".equals(name) || "empty".equals(name);
    }

    private boolean containsGenerator(JqExpr expr) {
        return switch (expr) {
            case CommaExpr _ -> true;
            case IterateExpr _ -> true;
            case NegateExpr n -> containsGenerator(n.expr());
            case ArithmeticExpr a -> containsGenerator(a.left()) || containsGenerator(a.right());
            case ComparisonExpr c -> containsGenerator(c.left()) || containsGenerator(c.right());
            case IndexExpr i -> containsGenerator(i.expr()) || containsGenerator(i.index());
            // Function calls may produce multiple outputs (range, recurse, etc.)
            case FuncCallExpr fc -> {
                if (fc.args().isEmpty()) yield isMultiOutputBuiltin(fc.name());
                if (fc.args().size() == 1 && inlineBuiltin1(fc.name()) >= 0) {
                    JqExpr arg = fc.args().getFirst();
                    yield modifiesInput(arg) || !isSingleOutputExpr(arg) || containsGenerator(arg);
                }
                yield true;
            }
            case PipeExpr p -> containsGenerator(p.left()) || containsGenerator(p.right());
            case IfExpr i -> {
                if (containsGenerator(i.condition()) || containsGenerator(i.thenBranch())
                        || (i.elseBranch() != null && containsGenerator(i.elseBranch()))) {
                    yield true;
                }
                boolean gen = false;
                for (var elif : i.elifs()) {
                    if (containsGenerator(elif.condition()) || containsGenerator(elif.body())) {
                        gen = true;
                        break;
                    }
                }
                yield gen;
            }
            default -> false;
        };
    }

    private boolean isMultiOutputBuiltin(String name) {
        return "recurse".equals(name) || "repeat".equals(name) || "env".equals(name);
    }

    private boolean modifiesInput(JqExpr expr) {
        return switch (expr) {
            case IdentityExpr _ -> false;
            case LiteralExpr _ -> false;
            case VariableRefExpr _ -> false;
            case DotFieldExpr _ -> false;
            case NegateExpr n -> modifiesInput(n.expr());
            case IndexExpr i -> modifiesInput(i.expr()) || modifiesInput(i.index());
            case IterateExpr i -> modifiesInput(i.expr());
            case CommaExpr c -> modifiesInput(c.left()) || modifiesInput(c.right());
            case ArithmeticExpr a -> modifiesInput(a.left()) || modifiesInput(a.right());
            case ComparisonExpr c -> modifiesInput(c.left()) || modifiesInput(c.right());
            case LogicalExpr l -> modifiesInput(l.left()) || modifiesInput(l.right());
            case NotExpr n -> modifiesInput(n.expr());
            case FuncCallExpr fc -> {
                if (fc.args().isEmpty()) yield false;
                if (fc.args().size() == 1) {
                    if ("select".equals(fc.name())) yield false;
                    if (inlineBuiltin1(fc.name()) >= 0) yield modifiesInput(fc.args().getFirst());
                }
                yield true;
            }
            case ArrayConstructExpr a -> a.body() != null && modifiesInput(a.body());
            case ObjectConstructExpr obj -> {
                boolean modifies = false;
                for (var entry : obj.entries()) {
                    if (modifiesInput(entry.key()) || modifiesInput(entry.value())) {
                        modifies = true; break;
                    }
                }
                yield modifies;
            }
            case StringInterpolationExpr si -> {
                boolean modifies = false;
                for (var part : si.parts()) {
                    if (modifiesInput(part)) { modifies = true; break; }
                }
                yield modifies;
            }
            case PipeExpr p -> isStackPipeRight(p.right()) ? modifiesInput(p.left()) : true;
            default -> true;
        };
    }
}
