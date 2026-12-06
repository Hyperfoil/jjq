package io.hyperfoil.tools.jjq;

import io.hyperfoil.tools.jjq.ast.JqExpr;
import io.hyperfoil.tools.jjq.builtin.BuiltinRegistry;
import io.hyperfoil.tools.jjq.evaluator.Environment;
import io.hyperfoil.tools.jjq.evaluator.JqException;

import io.hyperfoil.tools.jjq.parser.Parser;
import io.hyperfoil.tools.jjq.value.*;
import io.hyperfoil.tools.jjq.vm.Bytecode;
import io.hyperfoil.tools.jjq.vm.Compiler;
import io.hyperfoil.tools.jjq.vm.Opcode;
import io.hyperfoil.tools.jjq.vm.VirtualMachine;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * A compiled jq program. Thread-safe: the AST is immutable.
 * Each invocation creates its own evaluator state.
 *
 * <p>The primary API uses the bytecode VM for execution:
 * <ul>
 *   <li>{@link #apply(JqValue)} — returns the first result (zero-allocation for single-output programs)</li>
 *   <li>{@link #applyAll(JqValue)} — returns all results as a list</li>
 * </ul>
 *
 */
public final class JqProgram {

    private enum ProgramShape { IDENTITY, FIELD_ACCESS, FIELD_ACCESS2, BUILTIN, GENERAL }

    private final String expression;
    private final JqExpr ast;
    private final BuiltinRegistry builtins;
    private volatile Bytecode bytecode; // lazily compiled

    // Inlined fast-path fields — bypass ThreadLocal VM lookup for simple programs
    private final ProgramShape shape;
    private final String fastField1; // cached for FIELD_ACCESS / FIELD_ACCESS2
    private final String fastField2; // cached for FIELD_ACCESS2
    private final int builtinOp;     // cached for BUILTIN shape
    // Optional on-demand byte[] extraction plan (null for unsupported shapes)
    private final BytePathPlan bytePathPlan;

    /**
     * Hybrid-pooled VM instance: thread-local on platform threads, bounded
     * striped lock-free pool on virtual threads. Each VM resets all state on
     * execute(), eliminating 67+ object allocations per call without pinning
     * VMs in per-VT ThreadLocalMaps.
     */
    private final HybridPool<VirtualMachine> vmPool;

    JqProgram(String expression, JqExpr ast, BuiltinRegistry builtins) {
        this.expression = expression;
        this.ast = ast;
        this.builtins = builtins;
        this.vmPool = new HybridPool<>(() -> new VirtualMachine(getBytecode(), builtins), vm -> true);

        // Detect simple shapes and cache field names for inlined fast paths
        Bytecode bc = getBytecode();
        if (bc.size() == 3
                && bc.get(0).op() == Opcode.LOAD_INPUT
                && bc.get(1).op() == Opcode.OUTPUT
                && bc.get(2).op() == Opcode.HALT) {
            this.shape = ProgramShape.IDENTITY;
            this.fastField1 = null;
            this.fastField2 = null;
            this.builtinOp = 0;
        } else if (bc.size() == 4
                && bc.get(0).op() == Opcode.LOAD_INPUT
                && bc.get(1).op() == Opcode.DOT_FIELD
                && bc.get(2).op() == Opcode.OUTPUT
                && bc.get(3).op() == Opcode.HALT) {
            this.shape = ProgramShape.FIELD_ACCESS;
            this.fastField1 = bc.name(bc.get(1).arg1());
            this.fastField2 = null;
            this.builtinOp = 0;
        } else if (bc.size() == 4
                && bc.get(0).op() == Opcode.LOAD_INPUT
                && bc.get(1).op() == Opcode.DOT_FIELD2
                && bc.get(2).op() == Opcode.OUTPUT
                && bc.get(3).op() == Opcode.HALT) {
            this.shape = ProgramShape.FIELD_ACCESS2;
            this.fastField1 = bc.name(bc.get(1).arg1());
            this.fastField2 = bc.name(bc.get(1).arg2());
            this.builtinOp = 0;
        } else if (bc.size() == 4
                && bc.get(0).op() == Opcode.LOAD_INPUT
                && isInlinableBuiltin(bc.get(1).op())
                && bc.get(2).op() == Opcode.OUTPUT
                && bc.get(3).op() == Opcode.HALT) {
            this.shape = ProgramShape.BUILTIN;
            this.fastField1 = null;
            this.fastField2 = null;
            this.builtinOp = bc.get(1).op();
        } else {
            this.shape = ProgramShape.GENERAL;
            this.fastField1 = null;
            this.fastField2 = null;
            this.builtinOp = 0;
        }
        this.bytePathPlan = this.shape == ProgramShape.IDENTITY ? null : BytePathPlan.compile(ast);
    }

    public static JqProgram compile(String expression) {
        return compile(expression, BuiltinRegistry.getDefault());
    }

    public static JqProgram compile(String expression, BuiltinRegistry builtins) {
        JqExpr ast = Parser.parse(expression);
        return new JqProgram(expression, ast, builtins);
    }

    // ========================================================================
    //  Primary API — bytecode VM (recommended)
    // ========================================================================

    /**
     * Execute and return the first result.
     * Zero-allocation for single-output programs (identity, field access, arithmetic, reduce, etc.).
     * For IDENTITY and FIELD_ACCESS shapes, bypasses the VM entirely — no ThreadLocal
     * lookup, no stack allocation, just direct field access.
     * Returns {@link io.hyperfoil.tools.jjq.value.JqNull#NULL} if the program produces no output.
     */
    public JqValue apply(JqValue input) {
        return switch (shape) {
            case IDENTITY -> input;
            case FIELD_ACCESS -> fieldAccess(input, fastField1);
            case FIELD_ACCESS2 -> fieldAccess(fieldAccess(input, fastField1), fastField2);
            case BUILTIN -> applyBuiltin(input, builtinOp);
            case GENERAL -> {
                var vm = vmPool.acquire();
                try {
                    yield vm.executeOne(input);
                } finally {
                    vmPool.release(vm);
                }
            }
        };
    }

    public JqValue apply(JqValue input, Environment env) {
        var vm = vmPool.acquire();
        try {
            return vm.executeOne(input, env != null ? env : Environment.EMPTY);
        } finally {
            vmPool.release(vm);
        }
    }

    /**
     * Execute this program directly against UTF-8 JSON bytes using lenient
     * on-demand path extraction when supported, avoiding full tree
     * materialization on skipped subtrees.
     *
     * <p>For supported path shapes (field access, chained field/index paths,
     * array field collection, and flat object projection), unvisited subtrees
     * are skipped structurally and execution stops as soon as the matched
     * value(s) are extracted — trailing bytes after an early match are not
     * validated. Unsupported queries, escaped wire keys, or malformed inputs
     * fall back transparently to {@code apply(JqValues.parse(json))}.</p>
     *
     * @param json UTF-8 encoded JSON bytes
     * @return the first result (or {@link JqNull#NULL} if no output)
     */
    public JqValue apply(byte[] json) {
        java.util.Objects.requireNonNull(json, "json");
        return apply(json, 0, json.length);
    }

    /**
     * Execute this program directly against a UTF-8 JSON byte slice.
     *
     * @param json   UTF-8 encoded JSON buffer
     * @param offset start offset (inclusive)
     * @param length slice length in bytes
     * @return the first result (or {@link JqNull#NULL} if no output)
     * @see #apply(byte[])
     */
    public JqValue apply(byte[] json, int offset, int length) {
        java.util.Objects.requireNonNull(json, "json");
        java.util.Objects.checkFromIndexSize(offset, length, json.length);
        if (shape == ProgramShape.IDENTITY) {
            return JqValues.parse(json, offset, length);
        }
        BytePathPlan plan = this.bytePathPlan;
        if (plan != null) {
            JqValue extracted = plan.execute(json, offset, length);
            if (extracted != null) {
                return extracted;
            }
        }
        return apply(JqValues.parse(json, offset, length));
    }

    /**
     * Execute this program with strict semantics directly against UTF-8
     * JSON bytes, avoiding full tree materialization when possible.
     *
     * <p>Behavior is identical to {@code apply(JqValues.parseStrict(json,
     * options))} — including thrown exceptions — by construction: any
     * input the fast path cannot prove strict-valid falls back to a full
     * strict parse. Unlike the lenient {@link #apply(byte[])}, the whole
     * document is validated (no early stop), so malformed input anywhere
     * still reports the exact strict error.</p>
     *
     * <p>The on-demand fast path (skip subtrees, materialize only matches)
     * engages only when the duplicate-key policy is
     * {@link io.hyperfoil.tools.jjq.value.ParseOptions.DuplicatePolicy#TRUST_UNIQUE}
     * — the caller's guarantee that keys are unique, which the parser itself
     * already treats as lenient-identical. With the default REJECT policy
     * (or KEEP_LAST), every call composes a full strict parse.</p>
     *
     * @param json    UTF-8 encoded JSON bytes
     * @param options strict parsing options
     * @return the first result (or {@link JqNull#NULL} if no output)
     */
    public JqValue applyStrict(byte[] json, io.hyperfoil.tools.jjq.value.ParseOptions options) {
        return applyStrict(json, 0, json.length, options);
    }

    /**
     * Execute with strict semantics against a UTF-8 JSON byte slice.
     *
     * @param json    UTF-8 encoded JSON buffer
     * @param offset  start offset (inclusive)
     * @param length  slice length in bytes
     * @param options strict parsing options
     * @return the first result (or {@link JqNull#NULL} if no output)
     * @see #applyStrict(byte[], io.hyperfoil.tools.jjq.value.ParseOptions)
     */
    public JqValue applyStrict(byte[] json, int offset, int length,
                               io.hyperfoil.tools.jjq.value.ParseOptions options) {
        java.util.Objects.requireNonNull(json, "json");
        java.util.Objects.requireNonNull(options, "options");
        java.util.Objects.checkFromIndexSize(offset, length, json.length);
        if (shape != ProgramShape.IDENTITY
                && bytePathPlan != null
                && options.duplicatePolicy()
                        == io.hyperfoil.tools.jjq.value.ParseOptions.DuplicatePolicy.TRUST_UNIQUE) {
            try {
                JqValue extracted = bytePathPlan.execute(json, offset, length);
                if (extracted != null
                        && JqValues.strictValidate(json, offset, length, options)) {
                    return extracted;
                }
            } catch (RuntimeException | StackOverflowError ignored) {
                // Gate only: the full strict parse below produces the exact
                // result or exception for whatever made the fast path fail.
            }
        }
        return apply(JqValues.parseStrict(json, offset, length, options));
    }

    /**
     * Execute this program directly against a tape-backed {@link JqDocument}.
     *
     * <p>For all compiled {@code BytePathPlan} shapes (field/index chains,
     * array field collection, object projections, filtered {@code select}
     * collections, {@code length}, {@code keys}, {@code type}, and {@code has}),
     * executes directly on the primitive {@code long[]} tape with O(1)
     * subtree skips and materializes only matched values. Unsupported shapes
     * or escaped wire keys fall back transparently to
     * {@code apply(doc.toJqValue())}, guaranteeing identical results and
     * exceptions.</p>
     *
     * @param doc the parsed tape document
     * @return the first result (or {@link JqNull#NULL} if no output)
     */
    public JqValue apply(JqDocument doc) {
        java.util.Objects.requireNonNull(doc, "doc");
        if (shape == ProgramShape.IDENTITY) {
            return doc.toJqValue();
        }
        BytePathPlan plan = this.bytePathPlan;
        if (plan != null) {
            JqValue extracted = plan.execute(doc);
            if (extracted != null) {
                return extracted;
            }
        }
        return apply(doc.toJqValue());
    }

    /**
     * Execute this program against a {@link JqDocument} and return all outputs.
     *
     * @param doc the parsed tape document
     * @return list of output values
     */
    public List<JqValue> applyAll(JqDocument doc) {
        java.util.Objects.requireNonNull(doc, "doc");
        if (shape == ProgramShape.IDENTITY) {
            return List.of(doc.toJqValue());
        }
        BytePathPlan plan = this.bytePathPlan;
        if (plan != null) {
            JqValue extracted = plan.execute(doc);
            if (extracted != null) {
                return List.of(extracted);
            }
        }
        return applyAll(doc.toJqValue());
    }

    /**
     * Execute and return all results as a list.
     * Use this when the program may produce multiple outputs (e.g. {@code .[]}).
     * For IDENTITY and FIELD_ACCESS shapes, bypasses the VM entirely.
     */
    public List<JqValue> applyAll(JqValue input) {
        return switch (shape) {
            case IDENTITY -> List.of(input);
            case FIELD_ACCESS -> List.of(fieldAccess(input, fastField1));
            case FIELD_ACCESS2 -> List.of(fieldAccess(fieldAccess(input, fastField1), fastField2));
            case BUILTIN -> {
                if (builtinOp == Opcode.BUILTIN_EMPTY) yield List.of();
                yield List.of(applyBuiltin(input, builtinOp));
            }
            case GENERAL -> {
                var vm = vmPool.acquire();
                try {
                    yield vm.execute(input);
                } finally {
                    vmPool.release(vm);
                }
            }
        };
    }

    public List<JqValue> applyAll(JqValue input, Environment env) {
        var vm = vmPool.acquire();
        try {
            return vm.execute(input, env != null ? env : Environment.EMPTY);
        } finally {
            vmPool.release(vm);
        }
    }

    private static JqValue fieldAccess(JqValue val, String field) {
        if (val instanceof JqObject obj) return obj.get(field);
        if (val instanceof JqNull) return JqNull.NULL;
        throw new JqException("Cannot index " + val.type().jqName() + " with string (\"" + field + "\")");
    }

    private static boolean isInlinableBuiltin(int op) {
        return op == Opcode.BUILTIN_LENGTH || op == Opcode.BUILTIN_KEYS
                || op == Opcode.BUILTIN_TYPE || op == Opcode.BUILTIN_NOT
                || op == Opcode.BUILTIN_TOSTRING || op == Opcode.BUILTIN_REVERSE
                || op == Opcode.BUILTIN_SORT || op == Opcode.BUILTIN_ABS
                || op == Opcode.BUILTIN_EMPTY;
    }

    /** Execute a single builtin inline — no VM, no ThreadLocal. */
    private static JqValue applyBuiltin(JqValue input, int op) {
        return switch (op) {
            case Opcode.BUILTIN_LENGTH -> {
                if (input instanceof JqNumber n) {
                    if (n.isNaN() || n.isInfinite()) yield JqNumber.of(Math.abs(n.doubleValue()));
                    else if (n.isIntegral()) yield JqNumber.of(Math.abs(n.longValue()));
                    else yield JqNumber.of(n.decimalValue().abs());
                }
                yield JqNumber.of(input.length());
            }
            case Opcode.BUILTIN_KEYS -> {
                if (input instanceof JqObject obj) yield obj.sortedKeysAsArray();
                if (input instanceof JqArray arr) {
                    var keys = new java.util.ArrayList<JqValue>(arr.arrayValue().size());
                    for (int i = 0; i < arr.arrayValue().size(); i++) keys.add(JqNumber.of(i));
                    yield JqArray.of(keys);
                }
                throw new JqException(input.type().jqName() + " has no keys");
            }
            case Opcode.BUILTIN_TYPE -> JqString.of(input.type().jqName());
            case Opcode.BUILTIN_NOT -> JqBoolean.of(!input.isTruthy());
            case Opcode.BUILTIN_TOSTRING -> {
                if (input instanceof JqString) yield input;
                yield JqString.of(input.toJsonString());
            }
            case Opcode.BUILTIN_REVERSE -> {
                if (input instanceof JqArray arr) {
                    var list = new java.util.ArrayList<>(arr.arrayValue());
                    java.util.Collections.reverse(list);
                    yield JqArray.of(list);
                }
                throw new JqException(input.type().jqName() + " cannot be reversed");
            }
            case Opcode.BUILTIN_SORT -> {
                if (input instanceof JqArray arr) {
                    var list = new java.util.ArrayList<>(arr.arrayValue());
                    list.sort(JqValue::compareTo);
                    yield JqArray.of(list);
                }
                throw new JqException(input.type().jqName() + " cannot be sorted");
            }
            case Opcode.BUILTIN_ABS -> {
                if (input instanceof JqNumber n) {
                    if (n.isNaN() || n.isInfinite()) yield JqNumber.of(Math.abs(n.doubleValue()));
                    else if (n.isIntegral()) yield JqNumber.of(Math.abs(n.longValue()));
                    else yield JqNumber.of(n.decimalValue().abs());
                }
                if (input instanceof JqNull) yield JqNull.NULL;
                yield input;
            }
            case Opcode.BUILTIN_EMPTY -> JqNull.NULL; // should not reach here — handled in applyAll
            default -> throw new JqException("Unknown builtin op: " + op);
        };
    }

    // ========================================================================
    //  Null-input API — jq's --null-input mode
    // ========================================================================

    /**
     * Execute with null input, making the given values available via the
     * {@code input} and {@code inputs} builtins. This is equivalent to
     * jq's {@code --null-input} flag when processing multiple files.
     *
     * <pre>{@code
     * var program = JqProgram.compile("[inputs | .name]");
     * List<JqValue> results = program.applyNullInput(List.of(obj1, obj2, obj3));
     * // results: [["alice", "bob", "charlie"]]
     * }</pre>
     */
    public List<JqValue> applyNullInput(List<JqValue> inputs) {
        return applyAll(JqNull.NULL, Environment.withInputs(inputs));
    }

    // ========================================================================
    //  Multi-input API — process a stream of inputs (JSONL-style)
    // ========================================================================

    /**
     * Process multiple inputs through the same filter, like jq processes JSONL.
     * Each input is evaluated independently; results are concatenated in order.
     * Reuses a single VM instance across all inputs for efficiency.
     *
     * <pre>{@code
     * var program = JqProgram.compile(".name");
     * List<JqValue> results = program.applyAll(List.of(obj1, obj2, obj3));
     * }</pre>
     */
    public List<JqValue> applyAll(Iterable<JqValue> inputs) {
        return applyAll(inputs, (Environment) null);
    }

    public List<JqValue> applyAll(Iterable<JqValue> inputs, Environment env) {
        var vm = vmPool.acquire();
        try {
            var results = new ArrayList<JqValue>();
            for (JqValue input : inputs) {
                results.addAll(env != null ? vm.execute(input, env) : vm.execute(input));
            }
            return results;
        } finally {
            vmPool.release(vm);
        }
    }

    /**
     * Process multiple inputs, streaming each result to a consumer.
     * Reuses a single VM instance across all inputs for efficiency.
     */
    public void applyAll(Iterable<JqValue> inputs, Consumer<JqValue> output) {
        var vm = vmPool.acquire();
        try {
            for (JqValue input : inputs) {
                for (JqValue v : vm.execute(input)) {
                    output.accept(v);
                }
            }
        } finally {
            vmPool.release(vm);
        }
    }

    /**
     * Stream NDJSON / concatenated JSON records from {@code in}, applying this
     * program to each record in O(single-record) memory and delivering every
     * output to {@code output}.
     *
     * <p>When this program has a compiled {@code BytePathPlan}, each framed
     * record runs directly on raw bytes without building a full {@link JqValue}
     * tree. Does not close {@code in}.</p>
     */
    public void applyStream(java.io.InputStream in, Consumer<JqValue> output) throws java.io.IOException {
        applyReader(JqValues.stream(in), null, output);
    }

    /**
     * Strict variant of {@link #applyStream(java.io.InputStream, Consumer)}
     * honoring full {@link io.hyperfoil.tools.jjq.value.ParseOptions}.
     * Does not close {@code in}.
     */
    public void applyStreamStrict(java.io.InputStream in,
                                  io.hyperfoil.tools.jjq.value.ParseOptions options,
                                  Consumer<JqValue> output) throws java.io.IOException {
        java.util.Objects.requireNonNull(options, "options");
        applyReader(JqValues.streamStrict(in, options), options, output);
    }

    /**
     * Stream elements of a single top-level JSON array ({@code [...]}) from
     * {@code in}, applying this program to each element in O(single-element)
     * memory. Does not close {@code in}.
     */
    public void applyArrayStream(java.io.InputStream in, Consumer<JqValue> output) throws java.io.IOException {
        applyReader(JqValues.streamArray(in), null, output);
    }

    /**
     * Strict variant of {@link #applyArrayStream(java.io.InputStream, Consumer)}
     * honoring full {@link io.hyperfoil.tools.jjq.value.ParseOptions}.
     * Does not close {@code in}.
     */
    public void applyArrayStreamStrict(java.io.InputStream in,
                                       io.hyperfoil.tools.jjq.value.ParseOptions options,
                                       Consumer<JqValue> output) throws java.io.IOException {
        java.util.Objects.requireNonNull(options, "options");
        applyReader(JqValues.streamArrayStrict(in, options), options, output);
    }

    private void applyReader(io.hyperfoil.tools.jjq.value.JsonStreamReader reader,
                             io.hyperfoil.tools.jjq.value.ParseOptions strictOptions,
                             Consumer<JqValue> output) throws java.io.IOException {
        java.util.Objects.requireNonNull(output, "output");
        BytePathPlan plan = this.bytePathPlan;
        boolean canFastLenient = strictOptions == null && shape != ProgramShape.IDENTITY && plan != null;
        boolean canFastStrict = strictOptions != null
                && shape != ProgramShape.IDENTITY
                && plan != null
                && strictOptions.duplicatePolicy()
                        == io.hyperfoil.tools.jjq.value.ParseOptions.DuplicatePolicy.TRUST_UNIQUE;
        VirtualMachine vm = null;
        try {
            if (!canFastLenient && !canFastStrict) {
                JqValue val;
                while ((val = reader.nextValue()) != null) {
                    if (shape == ProgramShape.IDENTITY) {
                        output.accept(val);
                        continue;
                    }
                    if (vm == null) vm = vmPool.acquire();
                    for (JqValue v : vm.execute(val)) {
                        output.accept(v);
                    }
                }
                return;
            }
            byte[] raw;
            while ((raw = reader.nextRawBytes()) != null) {
                if (strictOptions == null) {
                    JqValue extracted = plan.execute(raw, 0, raw.length);
                    if (extracted != null) {
                        output.accept(extracted);
                        continue;
                    }
                    JqValue val = JqValues.parse(raw);
                    if (vm == null) vm = vmPool.acquire();
                    for (JqValue v : vm.execute(val)) {
                        output.accept(v);
                    }
                } else {
                    try {
                        JqValue extracted = plan.execute(raw, 0, raw.length);
                        if (extracted != null
                                && JqValues.strictValidate(raw, 0, raw.length, strictOptions)) {
                            output.accept(extracted);
                            continue;
                        }
                    } catch (RuntimeException | StackOverflowError ignored) {
                        // Fall through to full strict parse for exact error/result.
                    }
                    JqValue val = JqValues.parseStrict(raw, strictOptions);
                    if (vm == null) vm = vmPool.acquire();
                    for (JqValue v : vm.execute(val)) {
                        output.accept(v);
                    }
                }
            }
        } finally {
            if (vm != null) {
                vmPool.release(vm);
            }
        }
    }

    /**
     * Process a stream of inputs through the same filter.
     * Returns a lazily-evaluated stream of results. Reuses a single VM instance.
     */
    public Stream<JqValue> stream(Iterable<JqValue> inputs) {
        var vm = vmPool.acquire();
        return StreamSupport.stream(inputs.spliterator(), false)
                .flatMap(input -> vm.execute(input).stream())
                .onClose(() -> vmPool.release(vm));
    }

    public Bytecode getBytecode() {
        if (bytecode == null) {
            synchronized (this) {
                if (bytecode == null) {
                    bytecode = Compiler.compile(ast);
                }
            }
        }
        return bytecode;
    }

    /**
     * Returns true if this program references the {@code input} or {@code inputs}
     * builtins, indicating it should be executed in null-input mode
     * (equivalent to jq's {@code --null-input} flag).
     *
     * <p>This is determined by scanning the compiled bytecode for function calls
     * to {@code input/0} or {@code inputs/0}, including any calls within
     * sub-expressions evaluated by the tree-walker fallback.</p>
     *
     * <p>Use this instead of regex-based heuristics on the expression string,
     * which can produce false positives (e.g., {@code "inputs"} inside a string
     * literal) or false negatives.</p>
     */
    public boolean usesNullInput() {
        return referencesBuiltin("input") || referencesBuiltin("inputs");
    }

    /**
     * Returns true if this program references the named builtin function
     * (at any arity) anywhere in its AST, including nested sub-expressions
     * and function arguments.
     *
     * <p>This walks the AST rather than scanning bytecode, so it correctly
     * detects builtins that are inlined to dedicated opcodes (e.g., {@code length},
     * {@code keys}) and builtins passed as function arguments (e.g.,
     * {@code first(inputs)}).</p>
     *
     * @param name the builtin function name (e.g., "input", "inputs", "length", "keys")
     */
    public boolean referencesBuiltin(String name) {
        return astReferencesFuncCall(ast, name);
    }

    /** Recursively walk an AST node checking for FuncCallExpr with the given name. */
    private static boolean astReferencesFuncCall(JqExpr expr, String name) {
        return switch (expr) {
            case JqExpr.FuncCallExpr fc -> {
                if (name.equals(fc.name())) yield true;
                for (JqExpr arg : fc.args()) {
                    if (astReferencesFuncCall(arg, name)) yield true;
                }
                yield false;
            }
            case JqExpr.PipeExpr p -> astReferencesFuncCall(p.left(), name) || astReferencesFuncCall(p.right(), name);
            case JqExpr.CommaExpr c -> astReferencesFuncCall(c.left(), name) || astReferencesFuncCall(c.right(), name);
            case JqExpr.ArrayConstructExpr a -> astReferencesFuncCall(a.body(), name);
            case JqExpr.ObjectConstructExpr o -> {
                for (var entry : o.entries()) {
                    if (astReferencesFuncCall(entry.key(), name) || astReferencesFuncCall(entry.value(), name))
                        yield true;
                }
                yield false;
            }
            case JqExpr.IfExpr i -> {
                if (astReferencesFuncCall(i.condition(), name) || astReferencesFuncCall(i.thenBranch(), name))
                    yield true;
                for (var elif : i.elifs()) {
                    if (astReferencesFuncCall(elif.condition(), name) || astReferencesFuncCall(elif.body(), name))
                        yield true;
                }
                yield i.elseBranch() != null && astReferencesFuncCall(i.elseBranch(), name);
            }
            case JqExpr.TryCatchExpr t -> astReferencesFuncCall(t.tryExpr(), name) || (t.catchExpr() != null && astReferencesFuncCall(t.catchExpr(), name));
            case JqExpr.ReduceExpr r -> astReferencesFuncCall(r.source(), name) || astReferencesFuncCall(r.init(), name) || astReferencesFuncCall(r.update(), name);
            case JqExpr.ForeachExpr f -> astReferencesFuncCall(f.source(), name) || astReferencesFuncCall(f.init(), name) || astReferencesFuncCall(f.update(), name) || (f.extract() != null && astReferencesFuncCall(f.extract(), name));
            case JqExpr.FuncDefExpr fd -> astReferencesFuncCall(fd.body(), name) || astReferencesFuncCall(fd.next(), name);
            case JqExpr.VariableBindExpr v -> astReferencesFuncCall(v.expr(), name) || astReferencesFuncCall(v.body(), name);
            case JqExpr.IndexExpr i -> astReferencesFuncCall(i.expr(), name) || (i.index() != null && astReferencesFuncCall(i.index(), name));
            case JqExpr.SliceExpr s -> astReferencesFuncCall(s.expr(), name) || (s.from() != null && astReferencesFuncCall(s.from(), name)) || (s.to() != null && astReferencesFuncCall(s.to(), name));
            case JqExpr.IterateExpr i -> astReferencesFuncCall(i.expr(), name);
            case JqExpr.NegateExpr n -> astReferencesFuncCall(n.expr(), name);
            case JqExpr.ArithmeticExpr a -> astReferencesFuncCall(a.left(), name) || astReferencesFuncCall(a.right(), name);
            case JqExpr.ComparisonExpr c -> astReferencesFuncCall(c.left(), name) || astReferencesFuncCall(c.right(), name);
            case JqExpr.LogicalExpr l -> astReferencesFuncCall(l.left(), name) || astReferencesFuncCall(l.right(), name);
            case JqExpr.NotExpr n -> astReferencesFuncCall(n.expr(), name);
            case JqExpr.AlternativeExpr a -> astReferencesFuncCall(a.left(), name) || astReferencesFuncCall(a.right(), name);
            case JqExpr.OptionalExpr o -> astReferencesFuncCall(o.expr(), name);
            case JqExpr.StringInterpolationExpr si -> {
                for (JqExpr part : si.parts()) {
                    if (astReferencesFuncCall(part, name)) yield true;
                }
                yield false;
            }
            case JqExpr.UpdateExpr u -> astReferencesFuncCall(u.path(), name) || astReferencesFuncCall(u.update(), name);
            case JqExpr.AssignExpr a -> astReferencesFuncCall(a.path(), name) || astReferencesFuncCall(a.value(), name);
            case JqExpr.AlternativeAssignExpr a -> astReferencesFuncCall(a.path(), name) || astReferencesFuncCall(a.value(), name);
            case JqExpr.AddAssignExpr a -> astReferencesFuncCall(a.path(), name) || astReferencesFuncCall(a.value(), name);
            case JqExpr.SubAssignExpr a -> astReferencesFuncCall(a.path(), name) || astReferencesFuncCall(a.value(), name);
            case JqExpr.MulAssignExpr a -> astReferencesFuncCall(a.path(), name) || astReferencesFuncCall(a.value(), name);
            case JqExpr.DivAssignExpr a -> astReferencesFuncCall(a.path(), name) || astReferencesFuncCall(a.value(), name);
            case JqExpr.ModAssignExpr a -> astReferencesFuncCall(a.path(), name) || astReferencesFuncCall(a.value(), name);
            case JqExpr.LabelExpr l -> astReferencesFuncCall(l.body(), name);
            case JqExpr.PathExpr p -> astReferencesFuncCall(p.expr(), name);
            case JqExpr.FormatExpr f -> astReferencesFuncCall(f.input(), name);
            // Leaf nodes — no sub-expressions to check
            case JqExpr.IdentityExpr ignored -> false;
            case JqExpr.LiteralExpr ignored -> false;
            case JqExpr.DotFieldExpr ignored -> false;
            case JqExpr.RecurseExpr ignored -> false;
            case JqExpr.VariableRefExpr ignored -> false;
            case JqExpr.BreakExpr ignored -> false;
        };
    }

    public String expression() { return expression; }
    public JqExpr ast() { return ast; }
    /**
     * Returns {@code true} when this program compiled to an on-demand
     * {@code BytePathPlan} capable of executing directly against raw UTF-8
     * bytes and {@link JqDocument} tapes without building a full
     * {@link JqValue} tree.
     */
    public boolean supportsOnDemandBytes() { return bytePathPlan != null; }

    /** Package-private alias kept for core tests. */
    boolean hasBytePathPlan() { return bytePathPlan != null; }
}
