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
import java.util.Objects;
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
            if (plan.kind != null) {
                JqValue extracted = plan.execute(json, offset, length);
                if (extracted != null) {
                    return extracted;
                }
            }
            if (plan.hasComposable()) {
                List<JqValue> values = plan.emitValues(json, offset, length, 1);
                if (values != null) {
                    return values.isEmpty() ? JqNull.NULL : values.getFirst();
                }
            }
        }
        return apply(JqValues.parse(json, offset, length));
    }

    /**
     * Execute this program against UTF-8 JSON bytes and return all outputs.
     *
     * <p>Uses the composable on-demand plan for supported shapes, including
     * multi-output filters such as {@code .statuses[] | {id, name: .user.name}}
     * and compound {@code select(...)} projections, without full tree
     * materialization. Unsupported shapes fall back to the VM.</p>
     *
     * @param json UTF-8 encoded JSON bytes
     * @return list of outputs (empty when the filter produces no output)
     */
    public List<JqValue> applyAll(byte[] json) {
        Objects.requireNonNull(json, "json");
        return applyAll(json, 0, json.length);
    }

    /**
     * Slice variant of {@link #applyAll(byte[])}.
     *
     * @param json   UTF-8 encoded JSON buffer
     * @param offset start offset (inclusive)
     * @param length slice length in bytes
     * @return list of outputs
     */
    public List<JqValue> applyAll(byte[] json, int offset, int length) {
        Objects.requireNonNull(json, "json");
        Objects.checkFromIndexSize(offset, length, json.length);
        if (shape == ProgramShape.IDENTITY) {
            return List.of(JqValues.parse(json, offset, length));
        }
        BytePathPlan plan = this.bytePathPlan;
        if (plan != null) {
            if (plan.hasComposable()) {
                List<JqValue> values = plan.emitValues(json, offset, length, 0);
                if (values != null) {
                    return values;
                }
            } else if (plan.kind != null) {
                JqValue extracted = plan.execute(json, offset, length);
                if (extracted != null) {
                    return List.of(extracted);
                }
            }
        }
        return applyAll(JqValues.parse(json, offset, length));
    }

    /**
     * Strict variant of {@link #applyAll(byte[])}.
     *
     * @param json    UTF-8 encoded JSON bytes
     * @param options strict parsing options
     * @return list of outputs
     */
    public List<JqValue> applyAllStrict(byte[] json, io.hyperfoil.tools.jjq.value.ParseOptions options) {
        Objects.requireNonNull(json, "json");
        return applyAllStrict(json, 0, json.length, options);
    }

    /**
     * Slice variant of {@link #applyAllStrict(byte[], io.hyperfoil.tools.jjq.value.ParseOptions)}.
     *
     * @param json    UTF-8 encoded JSON buffer
     * @param offset  start offset (inclusive)
     * @param length  slice length in bytes
     * @param options strict parsing options
     * @return list of outputs
     */
    public List<JqValue> applyAllStrict(byte[] json, int offset, int length,
                                        io.hyperfoil.tools.jjq.value.ParseOptions options) {
        Objects.requireNonNull(json, "json");
        Objects.requireNonNull(options, "options");
        Objects.checkFromIndexSize(offset, length, json.length);
        if (shape == ProgramShape.IDENTITY) {
            return List.of(JqValues.parseStrict(json, offset, length, options));
        }
        BytePathPlan plan = this.bytePathPlan;
        if (plan != null && supportsStrictFastPath(options)) {
            try {
                if (plan.hasStrictExtract()
                        && (options.duplicatePolicy()
                                == io.hyperfoil.tools.jjq.value.ParseOptions.DuplicatePolicy.REJECT
                            || !JqValues.hasActiveStrictKernel())) {
                    JqValue extracted = plan.extractStrict(json, offset, length, options);
                    if (extracted != null) {
                        return List.of(extracted);
                    }
                } else {
                    List<JqValue> values = null;
                    if (plan.hasComposable()) {
                        values = plan.emitValues(json, offset, length, 0);
                    } else if (plan.kind != null) {
                        JqValue extracted = plan.execute(json, offset, length);
                        if (extracted != null) values = List.of(extracted);
                    }
                    if (values != null && JqValues.strictValidate(json, offset, length, options)) {
                        return values;
                    }
                }
            } catch (RuntimeException | StackOverflowError ignored) {
                // fall through to the full strict parse below for exact errors/output
            }
        }
        return applyAll(JqValues.parseStrict(json, offset, length, options));
    }

    // ========================================================================
    //  Direct bytes-to-bytes output (issue #313)
    // ========================================================================

    /**
     * Apply this program to UTF-8 JSON bytes and append compact outputs to
     * {@code out}. Multiple outputs are separated by {@code '\n'}.
     *
     * <p>Supported composable plans emit clean strings and numbers straight
     * from their input slices; on fallback the buffer is restored and the VM
     * path produces the exact jq result/error.</p>
     *
     * @param json UTF-8 encoded JSON bytes
     * @param out  destination byte buffer
     */
    public void applyToBytes(byte[] json, ByteOutput out) {
        Objects.requireNonNull(json, "json");
        applyToBytes(json, 0, json.length, out);
    }

    /**
     * Slice variant of {@link #applyToBytes(byte[], ByteOutput)}.
     *
     * @param json   UTF-8 encoded JSON buffer
     * @param offset start offset (inclusive)
     * @param length slice length in bytes
     * @param out    destination byte buffer
     */
    private static final io.hyperfoil.tools.jjq.value.ParseOptions LENIENT_CANONICAL_OPTIONS =
            io.hyperfoil.tools.jjq.value.ParseOptions.defaults()
                    .withDuplicatePolicy(io.hyperfoil.tools.jjq.value.ParseOptions.DuplicatePolicy.TRUST_UNIQUE)
                    .withMaxDepth(10000)
                    .withMaxNumberLength(Integer.MAX_VALUE)
                    .withMaxNumberScale(Integer.MAX_VALUE)
                    .withMaxStringLength(Integer.MAX_VALUE)
                    .withMaxKeyLength(Integer.MAX_VALUE);

    public void applyToBytes(byte[] json, int offset, int length, ByteOutput out) {
        Objects.requireNonNull(json, "json");
        Objects.requireNonNull(out, "out");
        Objects.checkFromIndexSize(offset, length, json.length);
        if (shape == ProgramShape.IDENTITY) {
            if (JqValues.strictValidateCanonical(json, offset, length, LENIENT_CANONICAL_OPTIONS)) {
                if (out.size() > 0) out.writeByte('\n');
                JqValues.minify(json, offset, length, out);
                return;
            }
            JqDocument doc = JqValues.tryParseDocumentStrictFast(json, offset, length);
            if (doc != null) {
                if (out.size() > 0) out.writeByte('\n');
                doc.appendToBytes(out);
                return;
            }
        }
        BytePathPlan plan = this.bytePathPlan;
        if (shape != ProgramShape.IDENTITY && plan != null && plan.hasComposable()) {
            boolean previousOutput = out.size() > 0;
            if (plan.emitToBytes(json, offset, length, out, previousOutput) >= 0) {
                return;
            }
        }
        List<JqValue> results = applyAll(JqValues.parse(json, offset, length));
        appendResultsToBytes(out, results);
    }

    /**
     * Convenience returning a fresh byte array with the compact outputs
     * (newline-separated for multi-output filters).
     *
     * @param json UTF-8 encoded JSON bytes
     * @return output bytes
     */
    public byte[] applyToBytes(byte[] json) {
        Objects.requireNonNull(json, "json");
        return applyToBytes(json, 0, json.length);
    }

    /**
     * Slice variant returning a fresh output byte array.
     *
     * @param json   UTF-8 encoded JSON buffer
     * @param offset start offset (inclusive)
     * @param length slice length in bytes
     * @return output bytes
     */
    public byte[] applyToBytes(byte[] json, int offset, int length) {
        Objects.requireNonNull(json, "json");
        Objects.checkFromIndexSize(offset, length, json.length);
        ByteOutput out = new ByteOutput(Math.max(32, Math.min(length, 1 << 20)));
        applyToBytes(json, offset, length, out);
        return out.toByteArray();
    }

    /**
     * Strict-mode variant of {@link #applyToBytes(byte[], ByteOutput)}.
     * Fast on-demand emission engages under
     * {@link io.hyperfoil.tools.jjq.value.ParseOptions.DuplicatePolicy#REJECT}
     * (the default, checking duplicate keys without building a tree) and
     * {@link io.hyperfoil.tools.jjq.value.ParseOptions.DuplicatePolicy#TRUST_UNIQUE},
     * gated by whole-document strict validation; otherwise (e.g.
     * {@code KEEP_LAST} or fallback) the full strict parser and VM path run.
     *
     * @param json    UTF-8 encoded JSON bytes
     * @param options strict parsing options
     * @param out     destination byte buffer
     */
    public void applyStrictToBytes(byte[] json, io.hyperfoil.tools.jjq.value.ParseOptions options,
                                   ByteOutput out) {
        Objects.requireNonNull(json, "json");
        applyStrictToBytes(json, 0, json.length, options, out);
    }

    /**
     * Slice variant of {@link #applyStrictToBytes(byte[], io.hyperfoil.tools.jjq.value.ParseOptions, ByteOutput)}.
     *
     * @param json    UTF-8 encoded JSON buffer
     * @param offset  start offset (inclusive)
     * @param length  slice length in bytes
     * @param options strict parsing options
     * @param out     destination byte buffer
     */
    public void applyStrictToBytes(byte[] json, int offset, int length,
                                   io.hyperfoil.tools.jjq.value.ParseOptions options,
                                   ByteOutput out) {
        Objects.requireNonNull(json, "json");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(out, "out");
        Objects.checkFromIndexSize(offset, length, json.length);
        if (shape == ProgramShape.IDENTITY) {
            if (options.duplicatePolicy() == io.hyperfoil.tools.jjq.value.ParseOptions.DuplicatePolicy.TRUST_UNIQUE
                    && JqValues.strictValidateCanonical(json, offset, length, options)) {
                if (out.size() > 0) out.writeByte('\n');
                JqValues.minify(json, offset, length, out);
                return;
            }
            JqDocument doc = JqValues.parseDocumentStrict(json, offset, length, options);
            if (out.size() > 0) out.writeByte('\n');
            doc.appendToBytes(out);
            return;
        }
        BytePathPlan plan = this.bytePathPlan;
        if (shape != ProgramShape.IDENTITY && plan != null) {
            if (supportsStrictFastPath(options)
                    && plan.hasStrictExtract()
                    && (options.duplicatePolicy()
                            == io.hyperfoil.tools.jjq.value.ParseOptions.DuplicatePolicy.REJECT
                        || !JqValues.hasActiveStrictKernel())) {
                if (plan.emitStrictToBytes(json, offset, length, options, out)) {
                    return;
                }
            } else if (plan.hasComposable()) {
                boolean previousOutput = out.size() > 0;
                if (plan.emitToBytesStrict(json, offset, length, out, previousOutput, options) >= 0) {
                    return;
                }
            }
        }
        List<JqValue> results = applyAll(JqValues.parseStrict(json, offset, length, options));
        appendResultsToBytes(out, results);
    }

    /**
     * Convenience strict variant returning a fresh output byte array.
     *
     * @param json    UTF-8 encoded JSON bytes
     * @param options strict parsing options
     * @return output bytes
     */
    public byte[] applyStrictToBytes(byte[] json, io.hyperfoil.tools.jjq.value.ParseOptions options) {
        Objects.requireNonNull(json, "json");
        return applyStrictToBytes(json, 0, json.length, options);
    }

    /**
     * Slice variant returning a fresh output byte array.
     *
     * @param json    UTF-8 encoded JSON buffer
     * @param offset  start offset (inclusive)
     * @param length  slice length in bytes
     * @param options strict parsing options
     * @return output bytes
     */
    public byte[] applyStrictToBytes(byte[] json, int offset, int length,
                                     io.hyperfoil.tools.jjq.value.ParseOptions options) {
        Objects.requireNonNull(json, "json");
        Objects.requireNonNull(options, "options");
        Objects.checkFromIndexSize(offset, length, json.length);
        ByteOutput out = new ByteOutput(Math.max(32, Math.min(length, 1 << 20)));
        applyStrictToBytes(json, offset, length, options, out);
        return out.toByteArray();
    }

    private static void appendResultsToBytes(ByteOutput out, List<JqValue> results) {
        for (JqValue value : results) {
            if (out.size() > 0) out.writeByte('\n');
            value.appendToBytes(out);
        }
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
     * <p>The tree-free on-demand fast path engages under both the default
     * {@link io.hyperfoil.tools.jjq.value.ParseOptions.DuplicatePolicy#REJECT}
     * policy (checking duplicate keys in-place during whole-document strict
     * validation without allocating a parse tree) and
     * {@link io.hyperfoil.tools.jjq.value.ParseOptions.DuplicatePolicy#TRUST_UNIQUE}
     * (which skips duplicate-key tracking and enables the optional
     * {@code jjq-vector} whole-document SIMD validator). Static path and
     * object/array projection queries extract and validate in a single walk.
     * Under {@code KEEP_LAST}, calls compose a full strict parse.</p>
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
                && supportsStrictFastPath(options)) {
            try {
                if (bytePathPlan.hasStrictExtract()
                        && (options.duplicatePolicy()
                                == io.hyperfoil.tools.jjq.value.ParseOptions.DuplicatePolicy.REJECT
                            || !JqValues.hasActiveStrictKernel())) {
                    JqValue extracted = bytePathPlan.extractStrict(json, offset, length, options);
                    if (extracted != null) {
                        return extracted;
                    }
                } else {
                    JqValue extracted = null;
                    if (bytePathPlan.kind != null) {
                        extracted = bytePathPlan.execute(json, offset, length);
                    }
                    if (extracted == null && bytePathPlan.hasComposable()) {
                        List<JqValue> values = bytePathPlan.emitValues(json, offset, length, 1);
                        if (values != null) {
                            extracted = values.isEmpty() ? JqNull.NULL : values.getFirst();
                        }
                    }
                    if (extracted != null
                            && JqValues.strictValidate(json, offset, length, options)) {
                        return extracted;
                    }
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
     * subtree skips and materializes only matched values. Other queries
     * (e.g. {@code group_by}, {@code map}, arithmetic, interpolation,
     * {@code sort_by}, and compound {@code select}) execute against a lazy
     * {@link JqDocument#toLazyJqValue() tape-backed container tree} so only
     * accessed fields and values are materialized instead of the entire
     * document. Results and exceptions match {@code apply(doc.toJqValue())}
     * exactly.</p>
     *
     * @param doc the parsed tape document
     * @return the first result (or {@link JqNull#NULL} if no output)
     */
    public JqValue apply(JqDocument doc) {
        java.util.Objects.requireNonNull(doc, "doc");
        if (shape == ProgramShape.IDENTITY) {
            return doc.toLazyJqValue();
        }
        BytePathPlan plan = this.bytePathPlan;
        if (plan != null) {
            JqValue extracted = plan.execute(doc);
            if (extracted != null) {
                return extracted;
            }
        }
        return apply(doc.toLazyJqValue());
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
            return List.of(doc.toLazyJqValue());
        }
        BytePathPlan plan = this.bytePathPlan;
        if (plan != null) {
            JqValue extracted = plan.execute(doc);
            if (extracted != null) {
                return List.of(extracted);
            }
        }
        return applyAll(doc.toLazyJqValue());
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
                    else if (n.isLongBacked() && n.longValue() != Long.MIN_VALUE) yield JqNumber.of(Math.abs(n.longValue()));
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
                    if (n.isNegativeZero()) yield n;
                    else if (n.isNaN() || n.isInfinite()) yield JqNumber.of(Math.abs(n.doubleValue()));
                    else if (n.isLongBacked() && n.longValue() != Long.MIN_VALUE) yield JqNumber.of(Math.abs(n.longValue()));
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
        applyReader(JqValues.stream(in), null, output, null);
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
        applyReader(JqValues.streamStrict(in, options), options, output, null);
    }

    /**
     * Stream newline-delimited JSON (JSON Lines / NDJSON) records from
     * {@code in}, applying this program to each non-blank line in
     * O(single-line) memory. Does not close {@code in}.
     */
    public void applyLineStream(java.io.InputStream in,
                                Consumer<JqValue> output) throws java.io.IOException {
        applyReader(JqValues.streamLines(in), null, output, null);
    }

    /**
     * Stream newline-delimited JSON (JSON Lines / NDJSON) records from
     * {@code in}, reporting any damaged line to {@code onError} and continuing
     * with subsequent lines unless {@code onError} throws. Does not close {@code in}.
     */
    public void applyLineStream(java.io.InputStream in,
                                Consumer<JqValue> output,
                                io.hyperfoil.tools.jjq.value.JsonStreamReader.LineErrorHandler onError)
            throws java.io.IOException {
        Objects.requireNonNull(onError, "onError");
        applyReader(JqValues.streamLines(in), null, output, onError);
    }

    /**
     * Strict variant of {@link #applyLineStream(java.io.InputStream, Consumer)}
     * honoring full {@link io.hyperfoil.tools.jjq.value.ParseOptions}. Fails on
     * the first damaged line with its 1-based line number. Does not close {@code in}.
     */
    public void applyLineStreamStrict(java.io.InputStream in,
                                      io.hyperfoil.tools.jjq.value.ParseOptions options,
                                      Consumer<JqValue> output) throws java.io.IOException {
        Objects.requireNonNull(options, "options");
        applyReader(JqValues.streamLinesStrict(in, options), options, output, null);
    }

    /**
     * Strict newline-delimited JSON streaming with per-line error recovery:
     * each damaged or truncated line is reported to {@code onError} with its
     * 1-based line number and skipped unless {@code onError} throws (#345).
     * Does not close {@code in}.
     */
    public void applyLineStreamStrict(java.io.InputStream in,
                                      io.hyperfoil.tools.jjq.value.ParseOptions options,
                                      Consumer<JqValue> output,
                                      io.hyperfoil.tools.jjq.value.JsonStreamReader.LineErrorHandler onError)
            throws java.io.IOException {
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(onError, "onError");
        applyReader(JqValues.streamLinesStrict(in, options), options, output, onError);
    }

    /**
     * Stream elements of a single top-level JSON array ({@code [...]}) from
     * {@code in}, applying this program to each element in O(single-element)
     * memory. Does not close {@code in}.
     */
    public void applyArrayStream(java.io.InputStream in, Consumer<JqValue> output) throws java.io.IOException {
        applyReader(JqValues.streamArray(in), null, output, null);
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
        applyReader(JqValues.streamArrayStrict(in, options), options, output, null);
    }

    private void applyReader(io.hyperfoil.tools.jjq.value.JsonStreamReader reader,
                             io.hyperfoil.tools.jjq.value.ParseOptions strictOptions,
                             Consumer<JqValue> output,
                             io.hyperfoil.tools.jjq.value.JsonStreamReader.LineErrorHandler onError)
            throws java.io.IOException {
        Objects.requireNonNull(output, "output");
        io.hyperfoil.tools.jjq.value.ParseOptions recordOptions =
                strictOptions != null ? reader.recordOptions() : null;
        BytePathPlan plan = this.bytePathPlan;
        boolean legacy = shape != ProgramShape.IDENTITY && plan != null && plan.kind != null;
        boolean composable = shape != ProgramShape.IDENTITY && plan != null && plan.hasComposable();
        boolean strictSingleWalk = recordOptions != null
                && shape != ProgramShape.IDENTITY
                && plan != null
                && plan.hasStrictExtract()
                && (recordOptions.duplicatePolicy()
                        == io.hyperfoil.tools.jjq.value.ParseOptions.DuplicatePolicy.REJECT
                    || !JqValues.hasActiveStrictKernel());
        boolean fastLenient = recordOptions == null && (legacy || composable);
        boolean fastStrict = recordOptions != null
                && supportsStrictFastPath(recordOptions)
                && (strictSingleWalk || legacy || composable);
        VirtualMachine vm = null;
        io.hyperfoil.tools.jjq.value.StrictExtractPlan.Session strictSession =
                strictSingleWalk ? plan.newStrictSession() : null;
        try {
            if (!fastLenient && !fastStrict) {
                while (true) {
                    JqValue val;
                    try {
                        val = reader.nextValue();
                    } catch (IllegalArgumentException e) {
                        if (onError != null) {
                            onError.onError(reader.currentLineNumber(), e);
                            continue;
                        }
                        throw e;
                    }
                    if (val == null) return;
                    if (shape == ProgramShape.IDENTITY) {
                        output.accept(val);
                        continue;
                    }
                    if (vm == null) vm = vmPool.acquire();
                    for (JqValue v : vm.execute(val)) {
                        output.accept(v);
                    }
                }
            }
            while (true) {
                byte[] raw;
                try {
                    raw = reader.nextRawBytes();
                } catch (IllegalArgumentException e) {
                    if (onError != null) {
                        onError.onError(reader.currentLineNumber(), e);
                        continue;
                    }
                    throw e;
                }
                if (raw == null) return;
                if (recordOptions == null) {
                    if (legacy) {
                        JqValue extracted;
                        try {
                            extracted = plan.execute(raw, 0, raw.length);
                        } catch (IllegalArgumentException e) {
                            IllegalArgumentException rebased = reader.rebaseCurrentRecordError(e);
                            if (onError != null) {
                                onError.onError(reader.currentLineNumber(), rebased);
                                continue;
                            }
                            throw rebased;
                        }
                        if (extracted != null) {
                            output.accept(extracted);
                            continue;
                        }
                    }
                    if (composable) {
                        List<JqValue> values;
                        try {
                            values = plan.emitValues(raw, 0, raw.length, 0);
                        } catch (IllegalArgumentException e) {
                            IllegalArgumentException rebased = reader.rebaseCurrentRecordError(e);
                            if (onError != null) {
                                onError.onError(reader.currentLineNumber(), rebased);
                                continue;
                            }
                            throw rebased;
                        }
                        if (values != null) {
                            for (JqValue v : values) output.accept(v);
                            continue;
                        }
                    }
                    JqValue val;
                    try {
                        val = JqValues.parse(raw);
                    } catch (IllegalArgumentException e) {
                        IllegalArgumentException rebased = reader.rebaseCurrentRecordError(e);
                        if (onError != null) {
                            onError.onError(reader.currentLineNumber(), rebased);
                            continue;
                        }
                        throw rebased;
                    }
                    if (vm == null) vm = vmPool.acquire();
                    for (JqValue v : vm.execute(val)) {
                        output.accept(v);
                    }
                } else {
                    JqValue extracted = null;
                    List<JqValue> values = null;
                    try {
                        if (strictSingleWalk) {
                            extracted = plan.extractStrict(raw, 0, raw.length, recordOptions, strictSession);
                        } else {
                            if (legacy) {
                                JqValue candidate = plan.execute(raw, 0, raw.length);
                                if (candidate != null
                                        && JqValues.strictValidate(raw, 0, raw.length, recordOptions)) {
                                    extracted = candidate;
                                }
                            }
                            if (extracted == null && composable) {
                                List<JqValue> candidate = plan.emitValues(raw, 0, raw.length, 0);
                                if (candidate != null
                                        && JqValues.strictValidate(raw, 0, raw.length, recordOptions)) {
                                    values = candidate;
                                }
                            }
                        }
                    } catch (RuntimeException | StackOverflowError ignored) {
                        // Fall through to full strict parse for exact error/result.
                    }
                    if (extracted != null) {
                        output.accept(extracted);
                        continue;
                    }
                    if (values != null) {
                        for (JqValue v : values) output.accept(v);
                        continue;
                    }
                    JqValue val;
                    try {
                        val = JqValues.parseStrict(raw, recordOptions);
                    } catch (IllegalArgumentException e) {
                        IllegalArgumentException rebased = reader.rebaseCurrentRecordError(e);
                        if (onError != null) {
                            onError.onError(reader.currentLineNumber(), rebased);
                            continue;
                        }
                        throw rebased;
                    }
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
     * Apply this program to each framed NDJSON/concatenated JSON value from
     * {@code in}, writing compact outputs directly to {@code out}. Outputs are
     * newline-separated; a per-document fast-path attempt restores the output
     * mark and falls back to the VM path on any fallback condition.
     * Does not close {@code in}.
     *
     * @param in  JSON input stream
     * @param out destination byte buffer
     * @throws java.io.IOException if reading the stream fails
     */
    public void applyStreamToBytes(java.io.InputStream in, ByteOutput out) throws java.io.IOException {
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(out, "out");
        BytePathPlan plan = this.bytePathPlan;
        if (shape != ProgramShape.IDENTITY && plan != null && plan.hasComposable()) {
            applyStreamToBytesFast(in, out, plan, null);
            return;
        }
        applyStreamReaderBytes(JqValues.stream(in), null, out, null);
    }

    /**
     * Strict variant of {@link #applyStreamToBytes(java.io.InputStream, ByteOutput)}.
     *
     * @param in      JSON input stream
     * @param options strict parsing options
     * @param out     destination byte buffer
     * @throws java.io.IOException if reading the stream fails
     */
    public void applyStreamStrictToBytes(java.io.InputStream in,
                                         io.hyperfoil.tools.jjq.value.ParseOptions options,
                                         ByteOutput out) throws java.io.IOException {
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(out, "out");
        BytePathPlan plan = this.bytePathPlan;
        if (shape != ProgramShape.IDENTITY && plan != null && plan.hasComposable()
                && supportsStrictFastPath(options)) {
            applyStreamToBytesFast(in, out, plan, options);
            return;
        }
        applyStreamReaderBytes(JqValues.streamStrict(in, options), options, out, null);
    }

    /**
     * Apply this program to each non-blank newline-delimited JSON line from
     * {@code in}, writing newline-separated compact outputs directly to
     * {@code out} without per-line copies. Does not close {@code in}.
     *
     * @param in  newline-delimited JSON input stream
     * @param out destination byte buffer
     * @throws java.io.IOException if reading the stream fails
     */
    public void applyLineStreamToBytes(java.io.InputStream in, ByteOutput out) throws java.io.IOException {
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(out, "out");
        applyStreamReaderBytes(JqValues.streamLines(in), null, out, null);
    }

    /**
     * Apply this program to each non-blank newline-delimited JSON line from
     * {@code in}, writing compact outputs directly to {@code out} and reporting
     * any damaged line to {@code onError} to continue with subsequent lines.
     * Does not close {@code in}.
     *
     * @param in      newline-delimited JSON input stream
     * @param out     destination byte buffer
     * @param onError callback invoked on damaged lines
     * @throws java.io.IOException if reading the stream fails
     */
    public void applyLineStreamToBytes(java.io.InputStream in, ByteOutput out,
                                       io.hyperfoil.tools.jjq.value.JsonStreamReader.LineErrorHandler onError)
            throws java.io.IOException {
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(out, "out");
        Objects.requireNonNull(onError, "onError");
        applyStreamReaderBytes(JqValues.streamLines(in), null, out, onError);
    }

    /**
     * Strict variant of {@link #applyLineStreamToBytes(java.io.InputStream, ByteOutput)}.
     * Runs tree-free and zero-copy for composable plans under both default
     * {@link io.hyperfoil.tools.jjq.value.ParseOptions.DuplicatePolicy#REJECT}
     * and {@code TRUST_UNIQUE}. Does not close {@code in}.
     *
     * @param in      newline-delimited JSON input stream
     * @param options strict parsing options
     * @param out     destination byte buffer
     * @throws java.io.IOException if reading the stream fails
     */
    public void applyLineStreamStrictToBytes(java.io.InputStream in,
                                             io.hyperfoil.tools.jjq.value.ParseOptions options,
                                             ByteOutput out) throws java.io.IOException {
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(out, "out");
        applyStreamReaderBytes(JqValues.streamLinesStrict(in, options), options, out, null);
    }

    /**
     * Strict newline-delimited byte-to-byte streaming with per-line error
     * recovery: damaged or truncated lines are rolled back cleanly, reported to
     * {@code onError} with their 1-based line number, and skipped unless
     * {@code onError} throws (#345). Does not close {@code in}.
     *
     * @param in      newline-delimited JSON input stream
     * @param options strict parsing options
     * @param out     destination byte buffer
     * @param onError callback invoked on damaged lines
     * @throws java.io.IOException if reading the stream fails
     */
    public void applyLineStreamStrictToBytes(java.io.InputStream in,
                                             io.hyperfoil.tools.jjq.value.ParseOptions options,
                                             ByteOutput out,
                                             io.hyperfoil.tools.jjq.value.JsonStreamReader.LineErrorHandler onError)
            throws java.io.IOException {
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(out, "out");
        Objects.requireNonNull(onError, "onError");
        applyStreamReaderBytes(JqValues.streamLinesStrict(in, options), options, out, onError);
    }

    private static boolean supportsStrictFastPath(io.hyperfoil.tools.jjq.value.ParseOptions options) {
        var policy = options.duplicatePolicy();
        return policy == io.hyperfoil.tools.jjq.value.ParseOptions.DuplicatePolicy.TRUST_UNIQUE
                || policy == io.hyperfoil.tools.jjq.value.ParseOptions.DuplicatePolicy.REJECT;
    }

    private static final int STREAM_BUFFER_SIZE = 64 * 1024;
    private static final ThreadLocal<byte[]> STREAM_BUFFER =
            ThreadLocal.withInitial(() -> new byte[STREAM_BUFFER_SIZE]);

    private static int readStreamChunk(java.io.InputStream in, byte[] buf, int off, int len)
            throws java.io.IOException {
        while (true) {
            int n = in.read(buf, off, len);
            if (n != 0) return n;
        }
    }

    private static boolean isJsonWhitespace(byte b) {
        return b == ' ' || b == '\n' || b == '\r' || b == '\t';
    }

    private static final int FRAME_NEED_MORE = -1;

    private static boolean isStreamScalarDelimiter(byte b) {
        return b == ' ' || b == '\n' || b == '\r' || b == '\t'
                || b == '{' || b == '}' || b == '[' || b == ']'
                || b == '"' || b == ',' || b == ':';
    }

    /**
     * Mirror {@link io.hyperfoil.tools.jjq.value.JsonStreamReader} framing on
     * the currently buffered bytes: return the end offset of one complete
     * record, or {@link #FRAME_NEED_MORE} when the buffer ends mid-record.
     * Only used on the slow fallback/boundary path, never on the fast path.
     */
    private static int findStreamRecordEnd(byte[] b, int pos, int limit,
                                           JsonDiagnostics.Position basePosition) {
        byte lead = b[pos];
        if (lead == '{' || lead == '[') {
            int depth = 1;
            boolean inString = false;
            boolean escaped = false;
            for (int p = pos + 1; p < limit; p++) {
                byte c = b[p];
                if (inString) {
                    if (escaped) {
                        escaped = false;
                    } else if (c == '\\') {
                        escaped = true;
                    } else if (c == '"') {
                        inString = false;
                    }
                } else if (c == '"') {
                    inString = true;
                } else if (c == '{' || c == '[') {
                    depth++;
                } else if (c == '}' || c == ']') {
                    if (--depth == 0) return p + 1;
                }
            }
            return FRAME_NEED_MORE;
        }
        if (lead == '"') {
            boolean escaped = false;
            for (int p = pos + 1; p < limit; p++) {
                byte c = b[p];
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    return p + 1;
                }
            }
            return FRAME_NEED_MORE;
        }
        if (lead == '}' || lead == ']' || lead == ',' || lead == ':') {
            throw JsonDiagnostics.error(b, 0, limit, pos,
                    "Invalid JSON value", "a JSON value", basePosition);
        }
        for (int p = pos + 1; p < limit; p++) {
            if (isStreamScalarDelimiter(b[p])) return p;
        }
        return FRAME_NEED_MORE;
    }

    private void processStreamFallbackRecord(byte[] buf, int pos, int end, ByteOutput out,
                                             io.hyperfoil.tools.jjq.value.ParseOptions strictOptions,
                                             JsonDiagnostics.Position bufPosition) {
        JqValue value;
        try {
            value = strictOptions == null
                    ? JqValues.parse(buf, pos, end - pos)
                    : JqValues.parseStrict(buf, pos, end - pos, strictOptions);
        } catch (IllegalArgumentException e) {
            JsonDiagnostics.Position recordStart =
                    JsonDiagnostics.advance(buf, 0, pos, bufPosition);
            throw JsonDiagnostics.rebase(e, recordStart);
        }
        appendResultsToBytes(out, applyAll(value));
    }

    /**
     * Single-pass streaming path for composable plans: evaluates each value
     * directly from a reusable read buffer using the plan-reported root end,
     * avoiding a separate framing scan. Genuine fallbacks process only the
     * affected framed record (VM semantics) and resume the fast path; only a
     * record genuinely cut by the buffer boundary is compacted/retried.
     */
    private void applyStreamToBytesFast(java.io.InputStream in, ByteOutput out,
                                        BytePathPlan plan,
                                        io.hyperfoil.tools.jjq.value.ParseOptions strictOptions)
            throws java.io.IOException {
        io.hyperfoil.tools.jjq.value.OnDemandPlan.Session session = plan.newByteSession();
        byte[] buf = Thread.currentThread().isVirtual()
                ? new byte[STREAM_BUFFER_SIZE] : STREAM_BUFFER.get();
        io.hyperfoil.tools.jjq.value.ParseOptions midStreamOptions = strictOptions != null
                ? strictOptions.withBomPolicy(io.hyperfoil.tools.jjq.value.ParseOptions.BomPolicy.REJECT)
                : null;
        long maxRecordSize = strictOptions != null ? strictOptions.maxRecordSize() : -1L;
        int pos = 0;
        int limit = 0;
        JsonDiagnostics.Position bufPosition = JsonDiagnostics.Position.START;
        boolean eof = false;
        boolean atStart = true;
        int[] endOut = new int[1];
        while (true) {
            while (true) {
                while (pos < limit && isJsonWhitespace(buf[pos])) pos++;
                if (pos < limit) break;
                if (pos > 0) {
                    bufPosition = JsonDiagnostics.advance(buf, 0, pos, bufPosition);
                }
                pos = 0;
                limit = 0;
                if (eof) return;
                int n = readStreamChunk(in, buf, 0, buf.length);
                if (n < 0) {
                    eof = true;
                    return;
                }
                limit = n;
            }
            if (atStart && buf[pos] == (byte) 0xEF) {
                // Leading BOM (possibly split across reads): let the framed
                // reader preserve exact BOM policy handling only at stream byte 0.
                JsonDiagnostics.Position tailPosition =
                        JsonDiagnostics.advance(buf, 0, pos, bufPosition);
                java.io.InputStream tail = new java.io.SequenceInputStream(
                        new java.io.ByteArrayInputStream(buf, pos, limit - pos), in);
                io.hyperfoil.tools.jjq.value.ParseOptions tailOpts =
                        (pos == 0 && bufPosition.line() == 1 && bufPosition.column() == 1)
                                ? strictOptions : midStreamOptions;
                applyBufferedTail(tail, out, tailOpts, tailPosition);
                return;
            }
            boolean midBom = !atStart && buf[pos] == (byte) 0xEF;
            boolean needMore = false;
            if (!midBom) {
                boolean previousOutput = out.size() > 0;
                int count;
                if (strictOptions == null) {
                    count = plan.emitToBytesAndGetEnd(buf, pos, limit - pos, out,
                            previousOutput, session, !eof, endOut);
                } else {
                    count = plan.emitToBytesStrictAndGetEnd(buf, pos, limit - pos, out,
                            previousOutput, midStreamOptions, session, !eof, endOut);
                }
                if (count >= 0) {
                    int end = endOut[0];
                    if (end > pos && end <= limit) {
                        pos = end;
                        atStart = false;
                        continue;
                    }
                } else if (count == io.hyperfoil.tools.jjq.value.OnDemandPlan.INCOMPLETE) {
                    needMore = true;
                }
            }
            int recordEnd = -1;
            if (!needMore) {
                if (eof) {
                    JsonDiagnostics.Position tailPosition =
                            JsonDiagnostics.advance(buf, 0, pos, bufPosition);
                    java.io.InputStream tail = new java.io.ByteArrayInputStream(buf, pos, limit - pos);
                    applyBufferedTail(tail, out, atStart ? strictOptions : midStreamOptions, tailPosition);
                    return;
                }
                recordEnd = findStreamRecordEnd(buf, pos, limit, bufPosition);
                if (recordEnd == FRAME_NEED_MORE) needMore = true;
            }
            if (needMore) {
                if (eof) {
                    JsonDiagnostics.Position tailPosition =
                            JsonDiagnostics.advance(buf, 0, pos, bufPosition);
                    java.io.InputStream tail = new java.io.ByteArrayInputStream(buf, pos, limit - pos);
                    applyBufferedTail(tail, out, atStart ? strictOptions : midStreamOptions, tailPosition);
                    return;
                }
                int rem = limit - pos;
                if (pos > 0) {
                    bufPosition = JsonDiagnostics.advance(buf, 0, pos, bufPosition);
                    if (rem > 0) System.arraycopy(buf, pos, buf, 0, rem);
                    pos = 0;
                    limit = rem;
                }
                if (maxRecordSize >= 0 && limit > maxRecordSize + 1) {
                    throw JsonDiagnostics.error(buf, 0, limit, (int) maxRecordSize,
                            "Record size exceeds maximum " + maxRecordSize,
                            "record size within the configured limit", bufPosition);
                }
                if (limit == buf.length) {
                    int capLimit = maxRecordSize >= 0
                            ? (int) Math.min(Integer.MAX_VALUE - 8,
                                    Math.max((long) buf.length, maxRecordSize + 2))
                            : Integer.MAX_VALUE - 8;
                    int newLen = buf.length <= capLimit / 2 ? buf.length * 2 : capLimit;
                    if (newLen == buf.length) {
                        if (maxRecordSize >= 0) {
                            throw JsonDiagnostics.error(buf, 0, limit,
                                    (int) Math.min(limit, maxRecordSize),
                                    "Record size exceeds maximum " + maxRecordSize,
                                    "record size within the configured limit", bufPosition);
                        }
                        throw new IllegalStateException("JSON record exceeds maximum buffer size");
                    }
                    buf = java.util.Arrays.copyOf(buf, newLen);
                }
                int n = readStreamChunk(in, buf, limit, buf.length - limit);
                if (n < 0) {
                    eof = true;
                } else {
                    limit += n;
                }
                continue;
            }
            processStreamFallbackRecord(buf, pos, recordEnd, out,
                    atStart ? strictOptions : midStreamOptions, bufPosition);
            pos = recordEnd;
            atStart = false;
        }
    }

    /**
     * Apply this program to each element of a top-level JSON array stream from
     * {@code in}, writing compact outputs directly to {@code out}.
     * Does not close {@code in}.
     *
     * @param in  JSON array input stream
     * @param out destination byte buffer
     * @throws java.io.IOException if reading the stream fails
     */
    public void applyArrayStreamToBytes(java.io.InputStream in, ByteOutput out) throws java.io.IOException {
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(out, "out");
        applyStreamReaderBytes(JqValues.streamArray(in), null, out, null);
    }

    /**
     * Strict variant of {@link #applyArrayStreamToBytes(java.io.InputStream, ByteOutput)}.
     *
     * @param in      JSON array input stream
     * @param options strict parsing options
     * @param out     destination byte buffer
     * @throws java.io.IOException if reading the stream fails
     */
    public void applyArrayStreamStrictToBytes(java.io.InputStream in,
                                              io.hyperfoil.tools.jjq.value.ParseOptions options,
                                              ByteOutput out) throws java.io.IOException {
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(out, "out");
        applyStreamReaderBytes(JqValues.streamArrayStrict(in, options), options, out, null);
    }

    private void applyBufferedTail(java.io.InputStream tail, ByteOutput out,
                                   io.hyperfoil.tools.jjq.value.ParseOptions strictOptions,
                                   JsonDiagnostics.Position startPosition)
            throws java.io.IOException {
        io.hyperfoil.tools.jjq.value.JsonStreamReader reader =
                new io.hyperfoil.tools.jjq.value.JsonStreamReader(
                        tail, strictOptions, false, startPosition);
        applyStreamReaderBytes(reader, strictOptions, out, null);
    }

    private void applyStreamReaderBytes(io.hyperfoil.tools.jjq.value.JsonStreamReader reader,
                                        io.hyperfoil.tools.jjq.value.ParseOptions strictOptions,
                                        ByteOutput out,
                                        io.hyperfoil.tools.jjq.value.JsonStreamReader.LineErrorHandler onError)
            throws java.io.IOException {
        Objects.requireNonNull(out, "out");
        io.hyperfoil.tools.jjq.value.ParseOptions recordOptions =
                strictOptions != null ? reader.recordOptions() : null;
        BytePathPlan plan = this.bytePathPlan;
        boolean strictSingleWalk = recordOptions != null
                && shape != ProgramShape.IDENTITY
                && plan != null
                && plan.hasStrictExtract()
                && supportsStrictFastPath(recordOptions)
                && (recordOptions.duplicatePolicy()
                        == io.hyperfoil.tools.jjq.value.ParseOptions.DuplicatePolicy.REJECT
                    || !JqValues.hasActiveStrictKernel());
        boolean fastLenient = recordOptions == null
                && shape != ProgramShape.IDENTITY
                && plan != null && plan.hasComposable();
        boolean fastStrict = recordOptions != null
                && !strictSingleWalk
                && shape != ProgramShape.IDENTITY
                && plan != null && plan.hasComposable()
                && supportsStrictFastPath(recordOptions);
        io.hyperfoil.tools.jjq.value.StrictExtractPlan.Session strictSession =
                strictSingleWalk ? plan.newStrictSession() : null;
        io.hyperfoil.tools.jjq.value.OnDemandPlan.Session session =
                (fastLenient || fastStrict) ? plan.newByteSession() : null;
        io.hyperfoil.tools.jjq.value.JsonStreamReader.SliceConsumer sliceHandler = (data, off, len) -> {
            if (shape == ProgramShape.IDENTITY) {
                if (recordOptions == null) {
                    if (JqValues.strictValidateCanonical(data, off, len, LENIENT_CANONICAL_OPTIONS)) {
                        if (out.size() > 0) out.writeByte('\n');
                        JqValues.minify(data, off, len, out);
                        return;
                    }
                    JqDocument doc = JqValues.tryParseDocumentStrictFast(data, off, len);
                    if (doc != null) {
                        if (out.size() > 0) out.writeByte('\n');
                        doc.appendToBytes(out);
                        return;
                    }
                } else {
                    if (recordOptions.duplicatePolicy()
                            == io.hyperfoil.tools.jjq.value.ParseOptions.DuplicatePolicy.TRUST_UNIQUE
                            && JqValues.strictValidateCanonical(data, off, len, recordOptions)) {
                        if (out.size() > 0) out.writeByte('\n');
                        JqValues.minify(data, off, len, out);
                        return;
                    }
                    JqDocument doc;
                    try {
                        doc = JqValues.parseDocumentStrict(data, off, len, recordOptions);
                    } catch (IllegalArgumentException e) {
                        IllegalArgumentException rebased = reader.rebaseCurrentRecordError(e);
                        if (onError != null) {
                            onError.onError(reader.currentLineNumber(), rebased);
                            return;
                        }
                        throw rebased;
                    }
                    if (out.size() > 0) out.writeByte('\n');
                    doc.appendToBytes(out);
                    return;
                }
            }
            if (strictSingleWalk) {
                if (plan.emitStrictToBytes(data, off, len, recordOptions, out, strictSession)) {
                    return;
                }
            } else if (fastLenient || fastStrict) {
                boolean previousOutput = out.size() > 0;
                int emitted;
                try {
                    emitted = fastLenient
                            ? plan.emitToBytes(data, off, len, out, previousOutput, session)
                            : plan.emitToBytesStrict(data, off, len, out, previousOutput,
                                    recordOptions, session);
                } catch (IllegalArgumentException e) {
                    IllegalArgumentException rebased = reader.rebaseCurrentRecordError(e);
                    if (onError != null) {
                        onError.onError(reader.currentLineNumber(), rebased);
                        return;
                    }
                    throw rebased;
                }
                if (emitted >= 0) return;
            }
            JqValue value;
            try {
                value = recordOptions == null
                        ? JqValues.parse(data, off, len)
                        : JqValues.parseStrict(data, off, len, recordOptions);
            } catch (IllegalArgumentException e) {
                IllegalArgumentException rebased = reader.rebaseCurrentRecordError(e);
                if (onError != null) {
                    onError.onError(reader.currentLineNumber(), rebased);
                    return;
                }
                throw rebased;
            }
            appendResultsToBytes(out, applyAll(value));
        };
        if (onError != null) {
            reader.forEachSlice(sliceHandler, onError);
        } else {
            reader.forEachSlice(sliceHandler);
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
    /** Returns {@code true} when this program is the identity filter ({@code .}). */
    public boolean isIdentity() { return shape == ProgramShape.IDENTITY; }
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
