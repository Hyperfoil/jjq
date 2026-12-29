package io.hyperfoil.tools.jjq.value;

import io.hyperfoil.tools.jjq.ast.JqExpr;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/**
 * Compile-time path trie and output template for single-walk strict extraction
 * under {@link ParseOptions.DuplicatePolicy#REJECT} (default) and
 * {@link ParseOptions.DuplicatePolicy#TRUST_UNIQUE} (issues #341, #342).
 *
 * <p>Compiles static field/index chains, flat or nested object projections
 * (including renamed keys and deep paths like
 * {@code {model, m: .message.model, usage, mu: .message.usage}}), static array
 * projections, and literals into a path trie walked directly inside
 * {@link StrictByteValidator#validateAndExtract}. Matched value offsets are
 * recorded during the single strict validation walk while unmatched subtrees
 * stay on the untouched {@link StrictByteValidator} fast path; matched values
 * materialize only after the entire document passes strict validation.</p>
 *
 * <p>Any strict violation, escaped key at an active trie node, or jq type
 * mismatch declines cleanly so callers fall back to
 * {@code apply(JqValues.parseStrict(...))} for identical results and errors.</p>
 */
public final class StrictExtractPlan {

    private static final int MAX_OBJECT_KEYS_PER_NODE = 64;

    private final TrieNode root;
    private final int slotCount;
    private final OutNode output;
    // Fast-path flags for the two dominant output shapes
    private final int singleSlot;
    private final OutNode.Obj flatObject;

    private StrictExtractPlan(TrieNode root, int slotCount, OutNode output) {
        this.root = root;
        this.slotCount = slotCount;
        this.output = output;
        this.singleSlot = (output instanceof OutNode.Slot s) ? s.slot : -1;
        this.flatObject = (output instanceof OutNode.Obj o && isFlatObject(o)) ? o : null;
    }

    private static boolean isFlatObject(OutNode.Obj obj) {
        for (OutNode v : obj.values) {
            if (!(v instanceof OutNode.Slot || v instanceof OutNode.Lit)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Compile a jq AST into a single-walk strict extraction plan, or return
     * {@code null} when the expression uses constructs outside static path /
     * projection extraction (iteration, select, optional {@code ?}, arithmetic,
     * dynamic keys, etc.).
     */
    public static StrictExtractPlan compile(JqExpr ast) {
        if (ast == null || ast instanceof JqExpr.IdentityExpr) {
            return null;
        }
        Builder builder = new Builder();
        OutNode out = builder.compileExpr(ast, List.of());
        if (out == null) {
            return null;
        }
        TrieNode frozen = builder.root.isEmpty() ? null : builder.root.freeze();
        if (frozen == TrieNode.INVALID) {
            return null;
        }
        return new StrictExtractPlan(frozen, builder.slotCount, out);
    }

    /**
     * Reusable per-stream scratch for {@link #extract} and {@link #emitToBytes}
     * (eliminates per-record duplicate-tracking scratch, offset array, and
     * reader allocations across streaming lines). Confined to one thread.
     */
    public static final class Session {
        final StrictByteValidator.DupScratch dup = new StrictByteValidator.DupScratch();
        final int[] starts;
        final JqValues.JsonByteReader reader = new JqValues.JsonByteReader(null, 0, 0);

        Session(int slotCount) {
            this.starts = slotCount > 0 ? new int[slotCount] : null;
        }
    }

    /** Allocate a reusable session for streaming strict extraction on this plan. */
    public Session newSession() {
        return new Session(slotCount);
    }

    /**
     * Validate the entire JSON slice strictly and extract the projected
     * {@link JqValue} in one walk. Returns {@code null} on any strict failure
     * or fallback condition (callers then run {@code apply(parseStrict(...))}).
     */
    public JqValue extract(byte[] json, int offset, int length, ParseOptions options) {
        return extract(json, offset, length, options, null);
    }

    /** Session variant of {@link #extract} reusing scratch across stream records. */
    public JqValue extract(byte[] json, int offset, int length, ParseOptions options, Session session) {
        Objects.requireNonNull(json, "json");
        Objects.requireNonNull(options, "options");
        Objects.checkFromIndexSize(offset, length, json.length);
        var dupPolicy = options.duplicatePolicy();
        if (dupPolicy != ParseOptions.DuplicatePolicy.TRUST_UNIQUE
                && dupPolicy != ParseOptions.DuplicatePolicy.REJECT) {
            return null;
        }
        StrictByteValidator.DupScratch dup = session != null ? session.dup : null;
        int[] starts;
        if (slotCount == 0) {
            if (!StrictByteValidator.validateAndExtract(json, offset, length, options, root, null, dup)) {
                return null;
            }
            starts = null;
        } else {
            starts = session != null ? session.starts : new int[slotCount];
            Arrays.fill(starts, -1);
            if (!StrictByteValidator.validateAndExtract(json, offset, length, options, root, starts, dup)) {
                return null;
            }
        }
        return materialize(json, offset + length, starts, session != null ? session.reader : null);
    }

    /**
     * Validate the entire JSON slice strictly and emit the projected compact
     * JSON directly into {@code out} in one walk. Returns {@code true} on
     * success, or {@code false} without modifying {@code out} on any failure or
     * fallback condition.
     */
    public boolean emitToBytes(byte[] json, int offset, int length, ParseOptions options,
                               ByteOutput out) {
        return emitToBytes(json, offset, length, options, out, null);
    }

    /** Session variant of {@link #emitToBytes} reusing scratch across stream records. */
    public boolean emitToBytes(byte[] json, int offset, int length, ParseOptions options,
                               ByteOutput out, Session session) {
        Objects.requireNonNull(json, "json");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(out, "out");
        Objects.checkFromIndexSize(offset, length, json.length);
        var dupPolicy = options.duplicatePolicy();
        if (dupPolicy != ParseOptions.DuplicatePolicy.TRUST_UNIQUE
                && dupPolicy != ParseOptions.DuplicatePolicy.REJECT) {
            return false;
        }
        StrictByteValidator.DupScratch dup = session != null ? session.dup : null;
        int[] starts;
        if (slotCount == 0) {
            if (!StrictByteValidator.validateAndExtract(json, offset, length, options, root, null, dup)) {
                return false;
            }
            starts = null;
        } else {
            starts = session != null ? session.starts : new int[slotCount];
            Arrays.fill(starts, -1);
            if (!StrictByteValidator.validateAndExtract(json, offset, length, options, root, starts, dup)) {
                return false;
            }
        }
        byte[] markBuf = out.buf;
        int markPos = out.pos;
        byte[] markHead = out.overflowHead;
        int markHeadLen = out.overflowHeadLen;
        try {
            if (out.size() > 0) {
                out.writeByte('\n');
            }
            emitNode(output, json, offset + length, starts, out);
            return true;
        } catch (RuntimeException | StackOverflowError ignored) {
            out.buf = markBuf;
            out.pos = markPos;
            out.overflowHead = markHead;
            out.overflowHeadLen = markHeadLen;
            return false;
        }
    }

    private JqValue materialize(byte[] json, int end, int[] starts, JqValues.JsonByteReader reusedReader) {
        if (singleSlot >= 0) {
            int pos = starts[singleSlot];
            if (pos < 0) return JqNull.NULL;
            if (reusedReader != null) {
                reusedReader.reset(json, pos, end);
                try {
                    return JqValues.parseValueBytes(reusedReader, 0);
                } finally {
                    reusedReader.clearInput();
                }
            }
            var reader = new JqValues.JsonByteReader(json, pos, end);
            return JqValues.parseValueBytes(reader, 0);
        }
        if (flatObject != null) {
            OutNode[] valueNodes = flatObject.values;
            int n = valueNodes.length;
            JqValue[] vals = new JqValue[n];
            JqValues.JsonByteReader reader = reusedReader;
            boolean usedReused = false;
            try {
                for (int i = 0; i < n; i++) {
                    OutNode node = valueNodes[i];
                    if (node instanceof OutNode.Slot s) {
                        int pos = starts[s.slot];
                        if (pos < 0) {
                            vals[i] = JqNull.NULL;
                        } else {
                            if (reader == null) {
                                reader = new JqValues.JsonByteReader(json, pos, end);
                            } else if (!usedReused && reader == reusedReader) {
                                reader.reset(json, pos, end);
                                usedReused = true;
                            } else {
                                reader.pos = pos;
                            }
                            vals[i] = JqValues.parseValueBytes(reader, 0);
                        }
                    } else {
                        vals[i] = ((OutNode.Lit) node).value;
                    }
                }
            } finally {
                if (usedReused) reusedReader.clearInput();
            }
            return JqObject.ofArrays(flatObject.keys, vals, n);
        }
        JqValue[] slotValues = null;
        if (slotCount > 0) {
            slotValues = new JqValue[slotCount];
            JqValues.JsonByteReader reader = reusedReader;
            boolean usedReused = false;
            try {
                for (int i = 0; i < slotCount; i++) {
                    int pos = starts[i];
                    if (pos < 0) {
                        slotValues[i] = JqNull.NULL;
                    } else {
                        if (reader == null) {
                            reader = new JqValues.JsonByteReader(json, pos, end);
                        } else if (!usedReused && reader == reusedReader) {
                            reader.reset(json, pos, end);
                            usedReused = true;
                        } else {
                            reader.pos = pos;
                        }
                        slotValues[i] = JqValues.parseValueBytes(reader, 0);
                    }
                }
            } finally {
                if (usedReused) reusedReader.clearInput();
            }
        }
        return buildOutput(output, slotValues);
    }

    private static JqValue buildOutput(OutNode node, JqValue[] slotValues) {
        if (node instanceof OutNode.Slot s) {
            return slotValues[s.slot];
        }
        if (node instanceof OutNode.Lit l) {
            return l.value;
        }
        if (node instanceof OutNode.Obj o) {
            int n = o.values.length;
            JqValue[] vals = new JqValue[n];
            for (int i = 0; i < n; i++) {
                vals[i] = buildOutput(o.values[i], slotValues);
            }
            return JqObject.ofArrays(o.keys, vals, n);
        }
        OutNode.Arr a = (OutNode.Arr) node;
        int n = a.elements.length;
        JqValue[] elems = new JqValue[n];
        for (int i = 0; i < n; i++) {
            elems[i] = buildOutput(a.elements[i], slotValues);
        }
        return JqArray.of(elems);
    }

    private static void emitNode(OutNode node, byte[] json, int end, int[] starts, ByteOutput out) {
        if (node instanceof OutNode.Slot s) {
            int pos = starts[s.slot];
            if (pos < 0) {
                out.writeNull();
            } else {
                OnDemandPlan.writeValueAt(json, pos, end, out);
            }
            return;
        }
        if (node instanceof OutNode.Lit l) {
            out.writeBytes(l.jsonBytes);
            return;
        }
        if (node instanceof OutNode.Obj o) {
            out.writeByte('{');
            byte[][] framedKeys = o.framedKeys;
            OutNode[] values = o.values;
            for (int i = 0; i < values.length; i++) {
                out.writeBytes(framedKeys[i]);
                emitNode(values[i], json, end, starts, out);
            }
            out.writeByte('}');
            return;
        }
        OutNode.Arr a = (OutNode.Arr) node;
        out.writeByte('[');
        OutNode[] elems = a.elements;
        for (int i = 0; i < elems.length; i++) {
            if (i > 0) out.writeByte(',');
            emitNode(elems[i], json, end, starts, out);
        }
        out.writeByte(']');
    }

    // ========================================================================
    //  Frozen TrieNode (read by StrictByteValidator during the single walk)
    // ========================================================================

    static final class TrieNode {
        static final int KIND_LEAF = 0;
        static final int KIND_OBJECT = 1;
        static final int KIND_ARRAY = 2;

        static final TrieNode INVALID = new TrieNode(-1, KIND_LEAF, null, null, null, 0L, false, -1);

        final int captureSlot;
        final int kind;
        final byte[][] keys;
        final int[] indices;
        final TrieNode[] children;
        final long lenMask;
        final boolean hasLongKey;
        final int maxIndex;

        TrieNode(int captureSlot, int kind, byte[][] keys, int[] indices, TrieNode[] children,
                 long lenMask, boolean hasLongKey, int maxIndex) {
            this.captureSlot = captureSlot;
            this.kind = kind;
            this.keys = keys;
            this.indices = indices;
            this.children = children;
            this.lenMask = lenMask;
            this.hasLongKey = hasLongKey;
            this.maxIndex = maxIndex;
        }
    }

    // ========================================================================
    //  Output template AST
    // ========================================================================

    private sealed interface OutNode {
        record Slot(int slot) implements OutNode {}
        record Lit(JqValue value, byte[] jsonBytes) implements OutNode {}
        record Obj(String[] keys, byte[][] framedKeys, OutNode[] values) implements OutNode {}
        record Arr(OutNode[] elements) implements OutNode {}
    }

    // ========================================================================
    //  Compile-time builder
    // ========================================================================

    private record Step(byte[] field, int index) {
        static Step field(byte[] bytes) { return new Step(bytes, -1); }
        static Step index(int idx) { return new Step(null, idx); }
    }

    private static final class MutableNode {
        int captureSlot = -1;
        // 0 = unset, 1 = object, 2 = array
        int kind = 0;
        List<byte[]> keys;
        List<Integer> indices;
        List<MutableNode> children;

        boolean isEmpty() {
            return captureSlot < 0 && kind == 0;
        }

        MutableNode childFor(Step step) {
            if (step.field != null) {
                if (kind == TrieNode.KIND_ARRAY) return null; // mixed object + array on same node
                kind = TrieNode.KIND_OBJECT;
                if (keys == null) {
                    keys = new ArrayList<>(4);
                    children = new ArrayList<>(4);
                }
                for (int i = 0; i < keys.size(); i++) {
                    if (Arrays.equals(keys.get(i), step.field)) {
                        return children.get(i);
                    }
                }
                if (keys.size() >= MAX_OBJECT_KEYS_PER_NODE) {
                    return null;
                }
                MutableNode child = new MutableNode();
                keys.add(step.field);
                children.add(child);
                return child;
            } else {
                if (kind == TrieNode.KIND_OBJECT) return null; // mixed object + array on same node
                kind = TrieNode.KIND_ARRAY;
                if (indices == null) {
                    indices = new ArrayList<>(4);
                    children = new ArrayList<>(4);
                }
                for (int i = 0; i < indices.size(); i++) {
                    if (indices.get(i) == step.index) {
                        return children.get(i);
                    }
                }
                MutableNode child = new MutableNode();
                indices.add(step.index);
                children.add(child);
                return child;
            }
        }

        TrieNode freeze() {
            if (kind == 0) {
                return new TrieNode(captureSlot, TrieNode.KIND_LEAF, null, null, null, 0L, false, -1);
            }
            if (kind == TrieNode.KIND_OBJECT) {
                int n = keys.size();
                byte[][] keyArr = new byte[n][];
                TrieNode[] childArr = new TrieNode[n];
                long lenMask = 0L;
                boolean hasLongKey = false;
                for (int i = 0; i < n; i++) {
                    byte[] k = keys.get(i);
                    keyArr[i] = k;
                    if (k.length < 64) {
                        lenMask |= 1L << k.length;
                    } else {
                        hasLongKey = true;
                    }
                    TrieNode c = children.get(i).freeze();
                    if (c == TrieNode.INVALID) return TrieNode.INVALID;
                    childArr[i] = c;
                }
                return new TrieNode(captureSlot, TrieNode.KIND_OBJECT, keyArr, null, childArr,
                        lenMask, hasLongKey, -1);
            }
            // KIND_ARRAY: sort edges ascending by index for O(1) streaming match
            int n = indices.size();
            Integer[] order = new Integer[n];
            for (int i = 0; i < n; i++) order[i] = i;
            Arrays.sort(order, Comparator.comparingInt(i -> indices.get(i)));
            int[] idxArr = new int[n];
            TrieNode[] childArr = new TrieNode[n];
            for (int i = 0; i < n; i++) {
                int src = order[i];
                idxArr[i] = indices.get(src);
                TrieNode c = children.get(src).freeze();
                if (c == TrieNode.INVALID) return TrieNode.INVALID;
                childArr[i] = c;
            }
            return new TrieNode(captureSlot, TrieNode.KIND_ARRAY, null, idxArr, childArr,
                    0L, false, idxArr[n - 1]);
        }
    }

    private static final class Builder {
        final MutableNode root = new MutableNode();
        int slotCount;

        OutNode compileExpr(JqExpr expr, List<Step> prefix) {
            if (expr instanceof JqExpr.LiteralExpr lit) {
                if (!prefix.isEmpty() && ensurePath(prefix) == null) return null;
                JqValue v = lit.value();
                return new OutNode.Lit(v, v.toJsonString().getBytes(StandardCharsets.UTF_8));
            }
            if (expr instanceof JqExpr.IdentityExpr
                    || expr instanceof JqExpr.DotFieldExpr
                    || expr instanceof JqExpr.IndexExpr) {
                List<Step> steps = new ArrayList<>(prefix);
                if (!extractChain(expr, steps)) return null;
                return capturePath(steps);
            }
            if (expr instanceof JqExpr.PipeExpr) {
                List<JqExpr> stages = new ArrayList<>(4);
                flattenPipe(expr, stages);
                List<Step> combined = new ArrayList<>(prefix);
                int idx = 0;
                while (idx < stages.size()) {
                    List<Step> probe = new ArrayList<>(combined);
                    if (extractChain(stages.get(idx), probe)) {
                        combined = probe;
                        idx++;
                    } else {
                        break;
                    }
                }
                if (idx == stages.size()) {
                    return capturePath(combined);
                }
                if (idx == stages.size() - 1) {
                    return compileExpr(stages.get(idx), combined);
                }
                return null;
            }
            if (expr instanceof JqExpr.ObjectConstructExpr obj) {
                List<JqExpr.ObjectConstructExpr.ObjectEntry> entries = obj.entries();
                if (entries.isEmpty()) {
                    if (!prefix.isEmpty() && ensurePath(prefix) == null) return null;
                    return new OutNode.Lit(JqObject.EMPTY, "{}".getBytes(StandardCharsets.US_ASCII));
                }
                int n = entries.size();
                String[] outKeys = new String[n];
                byte[][] framedKeys = new byte[n][];
                OutNode[] values = new OutNode[n];
                var seen = new HashSet<String>(n * 2);
                ByteOutput keyBuf = new ByteOutput(64);
                for (int i = 0; i < n; i++) {
                    var entry = entries.get(i);
                    if (!(entry.key() instanceof JqExpr.LiteralExpr keyLit
                            && keyLit.value() instanceof JqString keyStr)) {
                        return null;
                    }
                    String outKey = JqValues.internFieldName(keyStr.stringValue());
                    if (!seen.add(outKey)) {
                        return null; // duplicate output key: fall back to VM
                    }
                    OutNode valNode = compileExpr(entry.value(), prefix);
                    if (valNode == null) return null;
                    outKeys[i] = outKey;
                    values[i] = valNode;
                    keyBuf.reset();
                    if (i > 0) keyBuf.writeByte(',');
                    keyBuf.writeJsonString(outKey);
                    keyBuf.writeByte(':');
                    framedKeys[i] = keyBuf.toByteArray();
                }
                return new OutNode.Obj(outKeys, framedKeys, values);
            }
            if (expr instanceof JqExpr.ArrayConstructExpr arr) {
                if (arr.body() == null) {
                    if (!prefix.isEmpty() && ensurePath(prefix) == null) return null;
                    return new OutNode.Lit(JqArray.EMPTY, "[]".getBytes(StandardCharsets.US_ASCII));
                }
                List<JqExpr> elems = new ArrayList<>(4);
                flattenComma(arr.body(), elems);
                OutNode[] elemNodes = new OutNode[elems.size()];
                for (int i = 0; i < elems.size(); i++) {
                    OutNode elemNode = compileExpr(elems.get(i), prefix);
                    if (elemNode == null) return null;
                    elemNodes[i] = elemNode;
                }
                return new OutNode.Arr(elemNodes);
            }
            return null;
        }

        private OutNode capturePath(List<Step> steps) {
            MutableNode node = ensurePath(steps);
            if (node == null) return null;
            if (node.captureSlot < 0) {
                node.captureSlot = slotCount++;
            }
            return new OutNode.Slot(node.captureSlot);
        }

        private MutableNode ensurePath(List<Step> steps) {
            MutableNode cur = root;
            for (Step step : steps) {
                cur = cur.childFor(step);
                if (cur == null) return null;
            }
            return cur;
        }

        private static void flattenPipe(JqExpr expr, List<JqExpr> out) {
            if (expr instanceof JqExpr.PipeExpr p) {
                flattenPipe(p.left(), out);
                flattenPipe(p.right(), out);
            } else {
                out.add(expr);
            }
        }

        private static void flattenComma(JqExpr expr, List<JqExpr> out) {
            if (expr instanceof JqExpr.CommaExpr c) {
                flattenComma(c.left(), out);
                flattenComma(c.right(), out);
            } else {
                out.add(expr);
            }
        }

        private static boolean extractChain(JqExpr expr, List<Step> out) {
            if (expr instanceof JqExpr.IdentityExpr) {
                return true;
            }
            if (expr instanceof JqExpr.DotFieldExpr df) {
                byte[] clean = JqValues.cleanUtf8Key(df.field());
                if (clean == null) return false;
                out.add(Step.field(clean));
                return true;
            }
            if (expr instanceof JqExpr.PipeExpr p) {
                return extractChain(p.left(), out) && extractChain(p.right(), out);
            }
            if (expr instanceof JqExpr.IndexExpr idx) {
                if (idx.optional()) return false;
                if (idx.expr() != null && !(idx.expr() instanceof JqExpr.IdentityExpr)) {
                    if (!extractChain(idx.expr(), out)) return false;
                }
                if (idx.index() instanceof JqExpr.LiteralExpr lit) {
                    JqValue v = lit.value();
                    if (v instanceof JqString s) {
                        byte[] clean = JqValues.cleanUtf8Key(s.stringValue());
                        if (clean == null) return false;
                        out.add(Step.field(clean));
                        return true;
                    }
                    if (v instanceof JqNumber num && num.isLongBacked()) {
                        long l = num.longValue();
                        if (l >= 0 && l <= Integer.MAX_VALUE) {
                            out.add(Step.index((int) l));
                            return true;
                        }
                    }
                }
                return false;
            }
            return false;
        }
    }
}
