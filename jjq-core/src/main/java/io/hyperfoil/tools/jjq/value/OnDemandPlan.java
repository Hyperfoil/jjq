package io.hyperfoil.tools.jjq.value;

import io.hyperfoil.tools.jjq.ast.JqExpr;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Composable on-demand query plan for jq filters (issue #313).
 *
 * <p>Compiles a filter into a small tree of navigation, selection, and output
 * nodes and evaluates it directly on raw UTF-8 JSON bytes. Navigation yields
 * byte-slice positions without materializing skipped subtrees; output can be
 * emitted directly to a {@link ByteOutput} (clean strings and canonical integer
 * numbers are copied as raw slices, escaped strings and normalized numbers use
 * only a single-value parse) or materialized into {@link JqValue} results.</p>
 *
 * <p>On any unsupported construct, type error, escaped key, unusual numeric
 * shape, or malformed input the plan throws an internal fallback signal; callers
 * restore the output buffer to its pre-document mark and fall back to the full
 * parse + VM path for exact jq semantics and error reporting.</p>
 */
public final class OnDemandPlan {

    private static final int C_EMPTY = -1;
    private static final int C_FALSE = 0;
    private static final int C_TRUE = 1;
    private static final int NO_VIEW = -2;
    /** Returned by the stream get-end variants when more input may complete the value. */
    public static final int INCOMPLETE = -2;

    private static final Fallback FALLBACK = new Fallback();
    private static final NavType NAV_TYPE = new NavType();
    private static final IncompleteSignal INCOMPLETE_SIGNAL = new IncompleteSignal();
    private static final StopEmission STOP = new StopEmission();

    private final Node root;

    private OnDemandPlan(Node root) {
        this.root = root;
    }

    /**
     * Compile {@code ast} into a composable on-demand plan, or return
     * {@code null} when the expression is outside the supported subset.
     */
    public static OnDemandPlan compile(JqExpr ast) {
        if (ast == null || ast instanceof JqExpr.IdentityExpr) return null;
        Node node = compileNode(ast);
        if (node == null) return null;
        return new OnDemandPlan(node);
    }

    /**
     * Emit all outputs for one JSON document directly into {@code out}.
     *
     * <p>Multiple outputs are newline-separated. If {@code previousOutput} is
     * true, a newline is written before the first output too. On fallback the
     * buffer is restored to its entry mark and {@code -1} is returned.</p>
     *
     * @return number of outputs emitted, or -1 when the caller must fall back
     */
    public int emitToBytes(byte[] data, int offset, int length, ByteOutput out, boolean previousOutput) {
        return emitToBytes(data, offset, length, out, previousOutput, null);
    }

    /** Reusable per-stream emission state (avoids per-record cache/sink allocations). */
    public static final class Session {
        final Eval eval = new Eval();
        final ByteSink sink = new ByteSink();
        final StrictByteValidator.DupScratch dup = new StrictByteValidator.DupScratch();
    }

    /** Allocate a reusable session for streaming emission on this plan. */
    public Session newByteSession() {
        return new Session();
    }

    /**
     * Session variant of {@link #emitToBytes}. The session is confined to the
     * calling thread and reset for each document; the output buffer rollback
     * contract is unchanged.
     */
    public int emitToBytes(byte[] data, int offset, int length, ByteOutput out,
                           boolean previousOutput, Session session) {
        Objects.requireNonNull(data, "data");
        Objects.requireNonNull(out, "out");
        Objects.checkFromIndexSize(offset, length, data.length);
        byte[] markBuf = out.buf;
        int markPos = out.pos;
        byte[] markHead = out.overflowHead;
        int markHeadLen = out.overflowHeadLen;
        try {
            return emitBytesInternal(data, offset, length, out, previousOutput, session, false);
        } catch (RuntimeException | StackOverflowError ignored) {
            restore(out, markBuf, markPos, markHead, markHeadLen);
            return -1;
        }
    }

    /**
     * Session variant that also reports the absolute end offset of the parsed
     * root value in {@code endOut[0]}. Used by the direct streaming path to
     * avoid a separate framing scan; {@code endOut[0] == -1} means the end was
     * not established and the caller must use a framed fallback. When
     * {@code requireTerminator} is true, a root primitive that reaches the end
     * of the supplied slice returns {@link #INCOMPLETE} (rolled back) because
     * more buffered input may extend the token.
     */
    public int emitToBytesAndGetEnd(byte[] data, int offset, int length, ByteOutput out,
                                    boolean previousOutput, Session session,
                                    boolean requireTerminator, int[] endOut) {
        Objects.requireNonNull(data, "data");
        Objects.requireNonNull(out, "out");
        Objects.requireNonNull(session, "session");
        Objects.checkFromIndexSize(offset, length, data.length);
        byte[] markBuf = out.buf;
        int markPos = out.pos;
        byte[] markHead = out.overflowHead;
        int markHeadLen = out.overflowHeadLen;
        try {
            int count = emitBytesInternal(data, offset, length, out, previousOutput, session,
                    requireTerminator);
            endOut[0] = count >= 0 ? session.eval.consumedEnd : -1;
            return count;
        } catch (IncompleteSignal ignored) {
            restore(out, markBuf, markPos, markHead, markHeadLen);
            endOut[0] = -1;
            return INCOMPLETE;
        } catch (RuntimeException | StackOverflowError ignored) {
            restore(out, markBuf, markPos, markHead, markHeadLen);
            endOut[0] = -1;
            return -1;
        }
    }

    /**
     * Strict-validation variant of {@link #emitToBytes}. Fast path is
     * attempted under {@code REJECT} (default) and {@code TRUST_UNIQUE}; the
     * emitted document is then gated by
     * {@link JqValues#strictValidate(byte[], int, int, ParseOptions)}.
     */
    public int emitToBytesStrict(byte[] data, int offset, int length, ByteOutput out,
                                 boolean previousOutput, ParseOptions options) {
        return emitToBytesStrict(data, offset, length, out, previousOutput, options, null);
    }

    /** Session variant of {@link #emitToBytesStrict}. */
    public int emitToBytesStrict(byte[] data, int offset, int length, ByteOutput out,
                                 boolean previousOutput, ParseOptions options, Session session) {
        Objects.requireNonNull(data, "data");
        Objects.requireNonNull(out, "out");
        Objects.requireNonNull(options, "options");
        Objects.checkFromIndexSize(offset, length, data.length);
        var dupPolicy = options.duplicatePolicy();
        if (dupPolicy != ParseOptions.DuplicatePolicy.TRUST_UNIQUE
                && dupPolicy != ParseOptions.DuplicatePolicy.REJECT) {
            return -1;
        }
        byte[] markBuf = out.buf;
        int markPos = out.pos;
        byte[] markHead = out.overflowHead;
        int markHeadLen = out.overflowHeadLen;
        try {
            int count = emitBytesInternal(data, offset, length, out, previousOutput, session, false);
            if (count >= 0 && StrictByteValidator.validate(data, offset, length, options,
                    session != null ? session.dup : null)) {
                return count;
            }
        } catch (RuntimeException | StackOverflowError ignored) {
            // fall through to exact full strict parse fallback
        }
        restore(out, markBuf, markPos, markHead, markHeadLen);
        return -1;
    }

    /**
     * Strict session variant that also reports the consumed root end offset;
     * see {@link #emitToBytesAndGetEnd} for {@code requireTerminator} and
     * {@link #INCOMPLETE} semantics.
     */
    public int emitToBytesStrictAndGetEnd(byte[] data, int offset, int length, ByteOutput out,
                                          boolean previousOutput, ParseOptions options,
                                          Session session, boolean requireTerminator,
                                          int[] endOut) {
        Objects.requireNonNull(data, "data");
        Objects.requireNonNull(out, "out");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(session, "session");
        Objects.checkFromIndexSize(offset, length, data.length);
        var dupPolicy = options.duplicatePolicy();
        if (dupPolicy != ParseOptions.DuplicatePolicy.TRUST_UNIQUE
                && dupPolicy != ParseOptions.DuplicatePolicy.REJECT) {
            endOut[0] = -1;
            return -1;
        }
        byte[] markBuf = out.buf;
        int markPos = out.pos;
        byte[] markHead = out.overflowHead;
        int markHeadLen = out.overflowHeadLen;
        try {
            int count = emitBytesInternal(data, offset, length, out, previousOutput, session,
                    requireTerminator);
            int end = count >= 0 ? session.eval.consumedEnd : -1;
            if (count >= 0 && end > offset
                    && StrictByteValidator.validate(data, offset, end - offset, options, session.dup)) {
                endOut[0] = end;
                return count;
            }
        } catch (IncompleteSignal ignored) {
            restore(out, markBuf, markPos, markHead, markHeadLen);
            endOut[0] = -1;
            return INCOMPLETE;
        } catch (RuntimeException | StackOverflowError ignored) {
            // fall through to exact full strict fallback
        }
        restore(out, markBuf, markPos, markHead, markHeadLen);
        endOut[0] = -1;
        return -1;
    }

    /**
     * Materialize the outputs for one JSON document. Returns {@code null} on
     * fallback so the caller can run the VM path. {@code limit > 0} stops after
     * that many outputs (used for the first-result APIs).
     */
    public List<JqValue> emitValues(byte[] data, int offset, int length, int limit) {
        Objects.requireNonNull(data, "data");
        Objects.checkFromIndexSize(offset, length, data.length);
        int end = offset + length;
        int start;
        try {
            start = JsonByteSkipper.skipLeadingWsAndBom(data, offset, end);
        } catch (RuntimeException | StackOverflowError ignored) {
            return null;
        }
        if (start >= end) return null;
        ValueSink sink = new ValueSink(data, end, limit);
        Eval eval = new Eval(data, end, false);
        try {
            emitRoot(eval, start, sink);
            return sink.results;
        } catch (StopEmission stop) {
            try {
                validateRoot(eval, start);
                return sink.results;
            } catch (RuntimeException | StackOverflowError ignored) {
                return null;
            }
        } catch (RuntimeException | StackOverflowError ignored) {
            return null;
        }
    }

    private static void restore(ByteOutput out, byte[] buf, int pos, byte[] head, int headLen) {
        out.buf = buf;
        out.pos = pos;
        out.overflowHead = head;
        out.overflowHeadLen = headLen;
    }

    private int emitBytesInternal(byte[] data, int offset, int length, ByteOutput out,
                                  boolean previousOutput, Session session,
                                  boolean requireTerminator) {
        int end = offset + length;
        int start = JsonByteSkipper.skipLeadingWsAndBom(data, offset, end);
        if (start >= end) return -1;
        Eval eval;
        ByteSink sink;
        if (session == null) {
            eval = new Eval(data, end, requireTerminator);
            sink = new ByteSink(data, end, out, previousOutput);
        } else {
            eval = session.eval;
            eval.reset(data, end, requireTerminator);
            sink = session.sink;
            sink.reset(data, end, out, previousOutput);
        }
        emitRoot(eval, start, sink);
        return sink.emitted;
    }

    private void emitRoot(Eval eval, int start, Sink sink) {
        eval.rootStart = start;
        Node node = root;
        if (node.isView()) {
            if (node.singleOutput()) {
                int view = eval.singleView(node, start);
                if (view != NO_VIEW) sink.emitView(view);
            } else {
                node.nav(eval, start, sink::emitView);
            }
        } else {
            node.emit(eval, start, sink);
        }
        // If navigation cached a scan of the root object, finish that scan so
        // malformed trailing members (e.g. trailing commas) fall back instead
        // of being masked by an early match. Also expose the consumed end for
        // zero-frame streaming (issue #313).
        validateRoot(eval, start);
    }

    private static void validateRoot(Eval eval, int start) {
        if (start < 0 || start >= eval.end) return;
        byte[] data = eval.data;
        int validated;
        if (data[start] == '{') {
            validated = eval.finishCachedContainer(start);
            if (validated < 0) validated = eval.lookupConsumed(start);
            if (validated < 0) {
                validated = validateValue(data, start, eval.end, 0);
                if (validated < 0) throw FALLBACK;
            }
        } else {
            validated = eval.lookupConsumed(start);
            if (validated < 0) {
                validated = validateValue(data, start, eval.end, 0);
                if (validated < 0) throw FALLBACK;
            }
        }
        if (isRootPrimitive(data[start])) {
            if (validated < eval.end) {
                if (!isScalarDelimiter(data[validated])) throw FALLBACK;
            } else if (eval.requireTerminator) {
                throw INCOMPLETE_SIGNAL;
            }
        }
        eval.consumedEnd = validated;
    }

    private static boolean isRootPrimitive(byte b) {
        return b != '{' && b != '[' && b != '"';
    }

    private static boolean isScalarDelimiter(byte b) {
        return b == ' ' || b == '\n' || b == '\r' || b == '\t'
                || b == '{' || b == '}' || b == '[' || b == ']'
                || b == '"' || b == ',' || b == ':';
    }

    private static void emitAny(Eval eval, Node node, int pos, Sink sink) {
        if (node.isView()) {
            if (node.singleOutput()) {
                int view = eval.singleView(node, pos);
                if (view != NO_VIEW) sink.emitView(view);
            } else {
                node.nav(eval, pos, sink::emitView);
            }
        } else {
            node.emit(eval, pos, sink);
        }
    }

    // ==================================================================
    //  Compilation
    // ==================================================================

    private static Node compileNode(JqExpr expr) {
        if (expr == null || expr instanceof JqExpr.IdentityExpr) {
            return IdentityView.INSTANCE;
        }
        if (expr instanceof JqExpr.DotFieldExpr field) {
            byte[] key = JqValues.cleanUtf8Key(field.field());
            if (key == null) return null;
            return new FieldView(key);
        }
        if (expr instanceof JqExpr.IndexExpr index) {
            Node base = compileNode(index.expr());
            if (base == null || !base.isView()) return null;
            Node step = compileIndexStep(index.index());
            if (step == null) return null;
            if (index.optional()) {
                step = new OptionalView(step);
            }
            return base instanceof IdentityView ? step : new PipeView(base, step);
        }
        if (expr instanceof JqExpr.IterateExpr iter) {
            Node source = compileNode(iter.expr());
            if (source == null || !source.isView()) return null;
            return new IterateView(source);
        }
        if (expr instanceof JqExpr.OptionalExpr opt) {
            Node inner = compileNode(opt.expr());
            if (inner == null || !inner.isView()) return null;
            return new OptionalView(inner);
        }
        if (expr instanceof JqExpr.TryCatchExpr tc) {
            if (tc.catchExpr() != null) return null;
            Node inner = compileNode(tc.tryExpr());
            if (inner == null || !inner.isView()) return null;
            return new OptionalView(inner);
        }
        if (expr instanceof JqExpr.PipeExpr pipe) {
            Node left = compileNode(pipe.left());
            Node right = compileNode(pipe.right());
            if (left == null || right == null || !left.isView()) return null;
            return right.isView() ? new PipeView(left, right) : new PipeEmitter(left, right);
        }
        if (expr instanceof JqExpr.CommaExpr comma) {
            Node left = compileNode(comma.left());
            Node right = compileNode(comma.right());
            if (left == null || right == null) return null;
            return left.isView() && right.isView()
                    ? new CommaView(left, right)
                    : new CommaEmitter(left, right);
        }
        if (expr instanceof JqExpr.LiteralExpr lit) {
            return literalNode(lit.value());
        }
        if (expr instanceof JqExpr.NegateExpr neg
                && neg.expr() instanceof JqExpr.LiteralExpr lit
                && lit.value() instanceof JqNumber num) {
            return literalNode(num.negate());
        }
        if (expr instanceof JqExpr.ArrayConstructExpr arr) {
            Node body = arr.body() == null ? null : compileNode(arr.body());
            if (arr.body() != null && body == null) return null;
            return new ArrayEmitter(body);
        }
        if (expr instanceof JqExpr.ObjectConstructExpr obj) {
            return compileObject(obj);
        }
        if (expr instanceof JqExpr.FuncCallExpr call) {
            if ("length".equals(call.name()) && call.args().isEmpty()) {
                return LengthEmitter.INSTANCE;
            }
            if ("select".equals(call.name()) && call.args().size() == 1) {
                Cond cond = compileCond(call.args().getFirst());
                if (cond == null) return null;
                return new SelectView(cond);
            }
            if ("empty".equals(call.name()) && call.args().isEmpty()) {
                return EmptyEmitter.INSTANCE;
            }
            return null;
        }
        return null;
    }

    private static Node literalNode(JqValue value) {
        if (!(value instanceof JqNull || value instanceof JqBoolean
                || value instanceof JqNumber || value instanceof JqString)) {
            return null;
        }
        byte[] encoded = JqValues.serializeToBytes(value);
        return new LiteralEmitter(value, encoded);
    }

    private static Node compileIndexStep(JqExpr index) {
        if (!(index instanceof JqExpr.LiteralExpr lit)) return null;
        JqValue v = lit.value();
        if (v instanceof JqString s) {
            byte[] key = JqValues.cleanUtf8Key(s.stringValue());
            return key == null ? null : new FieldView(key);
        }
        if (v instanceof JqNumber n && n.isLongBacked()) {
            long idx = n.longValue();
            if (idx < 0 || idx > Integer.MAX_VALUE) return null;
            return new IntIndexView((int) idx);
        }
        return null;
    }

    private static Node compileObject(JqExpr.ObjectConstructExpr obj) {
        if (obj.entries().isEmpty()) return ObjectEmitter.EMPTY;
        int n = obj.entries().size();
        ObjectEmitter.Entry[] entries = new ObjectEmitter.Entry[n];
        Set<String> seen = new HashSet<>(n * 2);
        for (int i = 0; i < n; i++) {
            var entry = obj.entries().get(i);
            if (!(entry.key() instanceof JqExpr.LiteralExpr keyLit
                    && keyLit.value() instanceof JqString keyStr)) {
                return null;
            }
            String key = keyStr.stringValue();
            if (!seen.add(key)) return null;
            Node value = compileNode(entry.value());
            if (value == null || !value.singleOutput()) return null;
            byte[] framed;
            var out = new ByteOutput(key.length() * 3 + 4);
            JqValues.appendJsonString(out, key);
            out.writeByte(':');
            framed = out.toByteArray();
            entries[i] = new ObjectEmitter.Entry(key, framed, value);
        }
        return new ObjectEmitter(entries);
    }

    private static Cond compileCond(JqExpr expr) {
        if (expr == null) return null;
        if (expr instanceof JqExpr.LogicalExpr log) {
            Cond left = compileCond(log.left());
            Cond right = compileCond(log.right());
            if (left == null || right == null) return null;
            return new LogicCond(left, right, log.op() == JqExpr.LogicalExpr.Op.AND);
        }
        if (expr instanceof JqExpr.ComparisonExpr cmp) {
            return compileComparison(cmp);
        }
        if (expr instanceof JqExpr.LiteralExpr lit) {
            return new ConstCond(lit.value().isTruthy());
        }
        if (expr instanceof JqExpr.NotExpr not) {
            Cond inner = compileCond(not.expr());
            return inner == null ? null : new NotCond(inner);
        }
        if (expr instanceof JqExpr.PipeExpr pipe) {
            // Accept the common `.path | not` and `has("k") | not` spellings;
            // do not recurse into nested not-chains so unsupported shapes
            // still fall back.
            if (pipe.right() instanceof JqExpr.FuncCallExpr call
                    && "not".equals(call.name()) && call.args().isEmpty()) {
                if (pipe.left() instanceof JqExpr.FuncCallExpr hasCall
                        && "has".equals(hasCall.name())) {
                    Cond inner = compileCond(hasCall);
                    if (inner == null) return null;
                    return new NotCond(inner);
                }
                Node path = compileNode(pipe.left());
                if (path == null || !path.isView() || !path.singleOutput()) return null;
                return new NotCond(new TruthyCond(path));
            }
            return null;
        }
        if (expr instanceof JqExpr.FuncCallExpr call) {
            if ("not".equals(call.name()) && call.args().isEmpty()) {
                return new NotCond(new TruthyCond(IdentityView.INSTANCE));
            }
            if ("has".equals(call.name()) && call.args().size() == 1
                    && call.args().getFirst() instanceof JqExpr.LiteralExpr lit) {
                JqValue arg = lit.value();
                if (arg instanceof JqString s) {
                    byte[] key = JqValues.cleanUtf8Key(s.stringValue());
                    return key == null ? null : new HasCond(key, -1);
                }
                if (arg instanceof JqNumber n && n.isLongBacked()) {
                    long idx = n.longValue();
                    if (idx >= 0 && idx <= Integer.MAX_VALUE) {
                        return new HasCond(null, (int) idx);
                    }
                }
            }
            return null;
        }
        Node view = compileNode(expr);
        if (view != null && view.isView() && view.singleOutput()) {
            return new TruthyCond(view);
        }
        return null;
    }

    private static Cond compileComparison(JqExpr.ComparisonExpr cmp) {
        JqValue rightConst = extractLiteralConstant(cmp.right());
        JqValue leftConst = extractLiteralConstant(cmp.left());
        Node path;
        JqValue constant;
        int op;
        if (rightConst != null && leftConst == null) {
            path = compileNode(cmp.left());
            constant = rightConst;
            op = encodeOp(cmp.op(), false);
        } else if (leftConst != null && rightConst == null) {
            path = compileNode(cmp.right());
            constant = leftConst;
            op = encodeOp(cmp.op(), true);
        } else {
            return null;
        }
        if (path == null || !path.isView() || !path.singleOutput()) return null;
        if (!(constant instanceof JqNull || constant instanceof JqBoolean
                || constant instanceof JqNumber || constant instanceof JqString)) {
            return null;
        }
        String constString = null;
        byte[] constUtf8 = null;
        if (constant instanceof JqString s) {
            constString = s.stringValue();
            byte[] clean = JqValues.cleanUtf8Key(constString);
            constUtf8 = clean;
        }
        int constRank = typeRank(constant);
        return new CmpCond(path, op, constant, constRank, constString, constUtf8);
    }

    private static JqValue extractLiteralConstant(JqExpr expr) {
        if (expr instanceof JqExpr.LiteralExpr lit) {
            return lit.value();
        }
        if (expr instanceof JqExpr.NegateExpr neg
                && neg.expr() instanceof JqExpr.LiteralExpr lit
                && lit.value() instanceof JqNumber num) {
            return num.negate();
        }
        return null;
    }

    private static int encodeOp(JqExpr.ComparisonExpr.Op op, boolean flipped) {
        return switch (op) {
            case EQ -> 0;
            case NEQ -> 1;
            case LT -> flipped ? 4 : 2;
            case LE -> flipped ? 5 : 3;
            case GT -> flipped ? 2 : 4;
            case GE -> flipped ? 3 : 5;
        };
    }

    private static int typeRank(JqValue value) {
        return value.type().ordinal();
    }

    // ==================================================================
    //  Node model
    // ==================================================================

    private abstract static class Node {
        boolean isView() { return false; }
        boolean singleOutput() { return false; }
        void nav(Eval eval, int pos, ViewConsumer out) { throw FALLBACK; }
        void emit(Eval eval, int pos, Sink sink) { throw FALLBACK; }
    }

    private static final class IdentityView extends Node {
        static final IdentityView INSTANCE = new IdentityView();
        @Override boolean isView() { return true; }
        @Override boolean singleOutput() { return true; }
        @Override void nav(Eval eval, int pos, ViewConsumer out) { out.accept(pos); }
    }

    private static final class FieldView extends Node {
        final byte[] key;
        FieldView(byte[] key) { this.key = key; }
        @Override boolean isView() { return true; }
        @Override boolean singleOutput() { return true; }
        @Override void nav(Eval eval, int pos, ViewConsumer out) {
            if (pos < 0) { out.accept(-1); return; }
            byte[] d = eval.data;
            int p = JsonByteSkipper.skipWs(d, pos, eval.end);
            if (p >= eval.end) throw FALLBACK;
            byte b = d[p];
            if (b == '{') {
                out.accept(eval.findField(p, key));
                return;
            }
            if (b == 'n' && JsonByteSkipper.isNullLiteral(d, p, eval.end)) {
                out.accept(-1);
                return;
            }
            throw NAV_TYPE;
        }
    }

    private static final class IntIndexView extends Node {
        final int index;
        IntIndexView(int index) { this.index = index; }
        @Override boolean isView() { return true; }
        @Override boolean singleOutput() { return true; }
        @Override void nav(Eval eval, int pos, ViewConsumer out) {
            if (pos < 0) { out.accept(-1); return; }
            byte[] d = eval.data;
            int p = JsonByteSkipper.skipWs(d, pos, eval.end);
            if (p >= eval.end) throw FALLBACK;
            byte b = d[p];
            if (b == '[') {
                out.accept(eval.findArrayElement(p, index));
                return;
            }
            if (b == 'n' && JsonByteSkipper.isNullLiteral(d, p, eval.end)) {
                out.accept(-1);
                return;
            }
            throw NAV_TYPE;
        }
    }

    private static final class IterateView extends Node {
        final Node source;
        IterateView(Node source) { this.source = source; }
        @Override boolean isView() { return true; }
        @Override void nav(Eval eval, int pos, ViewConsumer out) {
            source.nav(eval, pos, p -> iterateOne(eval, p, out));
        }
    }

    private static void iterateOne(Eval eval, int pos, ViewConsumer out) {
        if (pos < 0) throw NAV_TYPE;
        byte[] d = eval.data;
        int end = eval.end;
        int p = JsonByteSkipper.skipWs(d, pos, end);
        if (p >= end) throw FALLBACK;
        byte lead = d[p];
        if (lead == '[') {
            int q = JsonByteSkipper.skipWs(d, p + 1, end);
            if (q >= end) throw FALLBACK;
            if (d[q] == ']') {
                eval.recordConsumed(p, q + 1);
                return;
            }
            while (true) {
                out.accept(q);
                int after = eval.finishCachedContainer(q);
                if (after < 0) after = eval.lookupConsumed(q);
                if (after < 0) after = eval.skipValidatedValue(q);
                if (after < 0) throw FALLBACK;
                int s = JsonByteSkipper.skipWs(d, after, end);
                if (s >= end) throw FALLBACK;
                byte sep = d[s];
                if (sep == ']') {
                    eval.recordConsumed(p, s + 1);
                    return;
                }
                if (sep != ',') throw FALLBACK;
                q = JsonByteSkipper.skipWs(d, s + 1, end);
                if (q >= end || d[q] == ']') throw FALLBACK; // trailing comma differs from lenient
            }
        }
        if (lead == '{') {
            int q = JsonByteSkipper.skipWs(d, p + 1, end);
            if (q >= end) throw FALLBACK;
            if (d[q] == '}') {
                eval.recordConsumed(p, q + 1);
                return;
            }
            while (true) {
                if (d[q] != '"') throw FALLBACK;
                int afterKey = validateStringAt(d, q, end);
                if (afterKey < 0) throw FALLBACK;
                int colon = JsonByteSkipper.skipWs(d, afterKey, end);
                if (colon >= end || d[colon] != ':') throw FALLBACK;
                int val = JsonByteSkipper.skipWs(d, colon + 1, end);
                if (val >= end) throw FALLBACK;
                out.accept(val);
                int afterVal = eval.finishCachedContainer(val);
                if (afterVal < 0) afterVal = eval.lookupConsumed(val);
                if (afterVal < 0) afterVal = eval.skipValidatedValue(val);
                if (afterVal < 0) throw FALLBACK;
                int s = JsonByteSkipper.skipWs(d, afterVal, end);
                if (s >= end) throw FALLBACK;
                byte sep = d[s];
                if (sep == '}') {
                    eval.recordConsumed(p, s + 1);
                    return;
                }
                if (sep != ',') throw FALLBACK;
                q = JsonByteSkipper.skipWs(d, s + 1, end);
                if (q >= end || d[q] == '}') throw FALLBACK;
            }
        }
        throw NAV_TYPE;
    }

    private static final class PipeView extends Node {
        final Node left;
        final Node right;
        PipeView(Node left, Node right) { this.left = left; this.right = right; }
        @Override boolean isView() { return true; }
        @Override boolean singleOutput() { return left.singleOutput() && right.singleOutput(); }
        @Override void nav(Eval eval, int pos, ViewConsumer out) {
            left.nav(eval, pos, p -> right.nav(eval, p, out));
        }
    }

    private static final class CommaView extends Node {
        final Node left;
        final Node right;
        CommaView(Node left, Node right) { this.left = left; this.right = right; }
        @Override boolean isView() { return true; }
        @Override void nav(Eval eval, int pos, ViewConsumer out) {
            left.nav(eval, pos, out);
            right.nav(eval, pos, out);
        }
    }

    private static final class OptionalView extends Node {
        final Node inner;
        OptionalView(Node inner) { this.inner = inner; }
        @Override boolean isView() { return true; }
        @Override boolean singleOutput() { return inner.singleOutput(); }
        @Override void nav(Eval eval, int pos, ViewConsumer out) {
            try {
                inner.nav(eval, pos, out);
            } catch (NavType ignored) {
                // jq `?` suppresses indexing/iteration type errors
            }
        }
    }

    private static final class SelectView extends Node {
        final Cond cond;
        SelectView(Cond cond) { this.cond = cond; }
        @Override boolean isView() { return true; }
        @Override void nav(Eval eval, int pos, ViewConsumer out) {
            if (cond.test(eval, pos) == C_TRUE) out.accept(pos);
        }
    }

    private static final class PipeEmitter extends Node {
        final Node left;
        final Node right;
        PipeEmitter(Node left, Node right) { this.left = left; this.right = right; }
        @Override boolean singleOutput() { return left.singleOutput() && right.singleOutput(); }
        @Override void emit(Eval eval, int pos, Sink sink) {
            if (left.singleOutput()) {
                int v = eval.singleView(left, pos);
                if (v != NO_VIEW) emitAny(eval, right, v, sink);
            } else {
                left.nav(eval, pos, v -> emitAny(eval, right, v, sink));
            }
        }
    }

    private static final class CommaEmitter extends Node {
        final Node left;
        final Node right;
        CommaEmitter(Node left, Node right) { this.left = left; this.right = right; }
        @Override void emit(Eval eval, int pos, Sink sink) {
            emitAny(eval, left, pos, sink);
            emitAny(eval, right, pos, sink);
        }
    }

    private static final class LiteralEmitter extends Node {
        final JqValue value;
        final byte[] encoded;
        LiteralEmitter(JqValue value, byte[] encoded) { this.value = value; this.encoded = encoded; }
        @Override boolean singleOutput() { return true; }
        @Override void emit(Eval eval, int pos, Sink sink) { sink.emitLiteral(value, encoded); }
    }

    private static final class EmptyEmitter extends Node {
        static final EmptyEmitter INSTANCE = new EmptyEmitter();
        @Override void emit(Eval eval, int pos, Sink sink) { }
    }

    private static final class LengthEmitter extends Node {
        static final LengthEmitter INSTANCE = new LengthEmitter();
        @Override boolean singleOutput() { return true; }
        @Override void emit(Eval eval, int pos, Sink sink) {
            long length = lengthAt(eval, pos);
            sink.emitNumber(length);
        }
    }

    private static long lengthAt(Eval eval, int pos) {
        if (pos < 0) return 0;
        byte[] d = eval.data;
        int end = eval.end;
        int p = JsonByteSkipper.skipWs(d, pos, end);
        if (p >= end) throw FALLBACK;
        byte b = d[p];
        if (b == '[') {
            long count = countArrayValidated(d, p, end, eval);
            if (count < 0) throw FALLBACK;
            return count;
        }
        if (b == '{') {
            long count = countObjectValidated(d, p, end, eval);
            if (count < 0) throw FALLBACK;
            return count;
        }
        if (b == '"') {
            int after = JsonByteSkipper.skipUnescapedKey(d, p, end);
            if (after >= 0) {
                int start = p + 1;
                int stop = after - 1;
                boolean ascii = true;
                for (int i = start; i < stop; i++) {
                    if (d[i] < 0) { ascii = false; break; }
                }
                if (ascii) return stop - start;
            }
            JqString s = parseStringAt(d, p, end);
            return s.stringValue().length();
        }
        if (b == 'n' && JsonByteSkipper.isNullLiteral(d, p, end)) return 0;
        // numbers take abs, booleans error: let the VM produce exact semantics
        throw FALLBACK;
    }

    private static final class ObjectEmitter extends Node {
        static final ObjectEmitter EMPTY = new ObjectEmitter(new Entry[0]);
        static final class Entry {
            final String key;
            final byte[] framedKey;
            final Node value;
            Entry(String key, byte[] framedKey, Node value) {
                this.key = key;
                this.framedKey = framedKey;
                this.value = value;
            }
        }
        final Entry[] entries;
        ObjectEmitter(Entry[] entries) { this.entries = entries; }
        @Override boolean singleOutput() { return true; }
        @Override void emit(Eval eval, int pos, Sink sink) {
            sink.startObject(entries.length);
            for (Entry entry : entries) {
                sink.fieldName(entry.key, entry.framedKey);
                Node v = entry.value;
                if (v.isView()) {
                    int view = eval.singleView(v, pos);
                    if (view == NO_VIEW) throw FALLBACK;
                    sink.emitView(view);
                } else {
                    v.emit(eval, pos, sink);
                }
            }
            sink.endObject();
        }
    }

    private static final class ArrayEmitter extends Node {
        final Node body;
        ArrayEmitter(Node body) { this.body = body; }
        @Override boolean singleOutput() { return true; }
        @Override void emit(Eval eval, int pos, Sink sink) {
            sink.startArray();
            if (body != null) emitAny(eval, body, pos, sink);
            sink.endArray();
        }
    }

    // ==================================================================
    //  Conditions
    // ==================================================================

    private interface Cond {
        int test(Eval eval, int pos);
    }

    private static final class ConstCond implements Cond {
        final boolean value;
        ConstCond(boolean value) { this.value = value; }
        @Override public int test(Eval eval, int pos) { return value ? C_TRUE : C_FALSE; }
    }

    private static final class NotCond implements Cond {
        final Cond inner;
        NotCond(Cond inner) { this.inner = inner; }
        @Override public int test(Eval eval, int pos) {
            int r = inner.test(eval, pos);
            if (r == C_EMPTY) return C_EMPTY;
            return r == C_TRUE ? C_FALSE : C_TRUE;
        }
    }

    private static final class LogicCond implements Cond {
        final Cond left;
        final Cond right;
        final boolean and;
        LogicCond(Cond left, Cond right, boolean and) {
            this.left = left;
            this.right = right;
            this.and = and;
        }
        @Override public int test(Eval eval, int pos) {
            int l = left.test(eval, pos);
            if (l == C_EMPTY) return C_EMPTY;
            if (and) {
                if (l == C_FALSE) return C_FALSE;
                return right.test(eval, pos);
            }
            if (l == C_TRUE) return C_TRUE;
            return right.test(eval, pos);
        }
    }

    private static final class TruthyCond implements Cond {
        final Node path;
        TruthyCond(Node path) { this.path = path; }
        @Override public int test(Eval eval, int pos) {
            int view = eval.singleView(path, pos);
            if (view == NO_VIEW) return C_EMPTY;
            return isTruthyView(eval, view) ? C_TRUE : C_FALSE;
        }
    }

    private static final class HasCond implements Cond {
        final byte[] key;
        final int index;
        HasCond(byte[] key, int index) { this.key = key; this.index = index; }
        @Override public int test(Eval eval, int pos) {
            if (pos < 0) throw NAV_TYPE;
            byte[] d = eval.data;
            int p = JsonByteSkipper.skipWs(d, pos, eval.end);
            if (p >= eval.end) throw FALLBACK;
            if (key != null) {
                if (d[p] != '{') throw NAV_TYPE;
                int found = eval.findField(p, key);
                return found >= 0 ? C_TRUE : C_FALSE;
            }
            if (d[p] != '[') throw NAV_TYPE;
            return eval.findArrayElement(p, index) >= 0 ? C_TRUE : C_FALSE;
        }
    }

    private static final class CmpCond implements Cond {
        final Node path;
        final int op;
        final JqValue constant;
        final int constRank;
        final String constString;
        final byte[] constUtf8;
        CmpCond(Node path, int op, JqValue constant, int constRank,
                String constString, byte[] constUtf8) {
            this.path = path;
            this.op = op;
            this.constant = constant;
            this.constRank = constRank;
            this.constString = constString;
            this.constUtf8 = constUtf8;
        }
        @Override public int test(Eval eval, int pos) {
            int view = eval.singleView(path, pos);
            if (view == NO_VIEW) return C_EMPTY;
            boolean result;
            if ((op == 0 || op == 1) && constRank == 3) {
                // Fast raw equality for clean wire strings; escaped strings decode
                // through the single-value parser.
                int vrank = typeRankAt(eval, view);
                if (vrank != 3) {
                    result = op == 1;
                } else if (view < 0) {
                    result = op == 1;
                } else {
                    byte[] d = eval.data;
                    int p = JsonByteSkipper.skipWs(d, view, eval.end);
                    int after = JsonByteSkipper.skipUnescapedKey(d, p, eval.end);
                    boolean eq;
                    if (after >= 0 && constUtf8 != null) {
                        int start = p + 1;
                        int len = (after - 1) - start;
                        eq = len == constUtf8.length
                                && Arrays.equals(d, start, start + len, constUtf8, 0, len);
                    } else if (after >= 0) {
                        JqString s = JqString.deferredBytes(d, p + 1, after - 1, false);
                        eq = s.stringValue().equals(constString);
                    } else {
                        JqString s = parseStringAt(d, p, eval.end);
                        eq = s.stringValue().equals(constString);
                    }
                    result = (op == 0) == eq;
                }
                return result ? C_TRUE : C_FALSE;
            }
            int cmp = compareViewToConstant(eval, view, constRank, constant, constString);
            result = switch (op) {
                case 0 -> cmp == 0;
                case 1 -> cmp != 0;
                case 2 -> cmp < 0;
                case 3 -> cmp <= 0;
                case 4 -> cmp > 0;
                case 5 -> cmp >= 0;
                default -> false;
            };
            return result ? C_TRUE : C_FALSE;
        }
    }

    private static int typeRankAt(Eval eval, int pos) {
        if (pos < 0) return 0;
        byte[] d = eval.data;
        int p = JsonByteSkipper.skipWs(d, pos, eval.end);
        if (p >= eval.end) throw FALLBACK;
        return switch (d[p]) {
            case 'n' -> {
                if (!JsonByteSkipper.isNullLiteral(d, p, eval.end)) throw FALLBACK;
                yield 0;
            }
            case 't' -> {
                if (!JsonByteSkipper.isTrueLiteral(d, p, eval.end)) throw FALLBACK;
                yield 1;
            }
            case 'f' -> {
                if (!JsonByteSkipper.isFalseLiteral(d, p, eval.end)) throw FALLBACK;
                yield 1;
            }
            case '"' -> 3;
            case '[' -> 4;
            case '{' -> 5;
            case '-', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9' -> 2;
            default -> throw FALLBACK;
        };
    }

    private static boolean isTruthyView(Eval eval, int view) {
        if (view < 0) return false;
        byte[] d = eval.data;
        int p = JsonByteSkipper.skipWs(d, view, eval.end);
        if (p >= eval.end) throw FALLBACK;
        byte b = d[p];
        if (b == 'n') {
            if (JsonByteSkipper.isNullLiteral(d, p, eval.end)) return false;
            throw FALLBACK;
        }
        if (b == 'f') {
            if (JsonByteSkipper.isFalseLiteral(d, p, eval.end)) return false;
            throw FALLBACK;
        }
        if (b == 't') {
            if (JsonByteSkipper.isTrueLiteral(d, p, eval.end)) return true;
            throw FALLBACK;
        }
        if (b == '"' || b == '{' || b == '[' || b == '-' || (b >= '0' && b <= '9')) {
            return true;
        }
        throw FALLBACK;
    }

    private static int compareViewToConstant(Eval eval, int view, int constRank,
                                             JqValue constant, String constString) {
        int vrank = typeRankAt(eval, view);
        if (vrank != constRank) return Integer.compare(vrank, constRank);
        switch (vrank) {
            case 0:
                return 0;
            case 1: {
                byte[] d = eval.data;
                int p = JsonByteSkipper.skipWs(d, view, eval.end);
                boolean v = d[p] == 't';
                boolean c = ((JqBoolean) constant).booleanValue();
                return Boolean.compare(v, c);
            }
            case 2:
                return compareNumberView(eval, view, (JqNumber) constant);
            case 3: {
                byte[] d = eval.data;
                int p = JsonByteSkipper.skipWs(d, view, eval.end);
                JqString s = parseStringAt(d, p, eval.end);
                return s.stringValue().compareTo(constString);
            }
            default:
                throw FALLBACK;
        }
    }

    private static int compareNumberView(Eval eval, int view, JqNumber constant) {
        byte[] d = eval.data;
        int end = eval.end;
        int start = JsonByteSkipper.skipWs(d, view, end);
        if (start >= end) throw FALLBACK;
        int p = start;
        if (d[p] == '-') {
            p++;
            if (p >= end) throw FALLBACK;
        }
        int intStart = p;
        if (d[p] == '0') {
            p++;
            if (p < end && d[p] >= '0' && d[p] <= '9') throw FALLBACK;
        } else if (d[p] >= '1' && d[p] <= '9') {
            do { p++; } while (p < end && d[p] >= '0' && d[p] <= '9');
        } else {
            throw FALLBACK;
        }
        boolean plain = true;
        if (p < end && d[p] == '.') {
            plain = false;
            p++;
            int frac = p;
            while (p < end && d[p] >= '0' && d[p] <= '9') p++;
            if (p == frac) throw FALLBACK;
        }
        if (p < end && (d[p] == 'e' || d[p] == 'E')) {
            plain = false;
            p++;
            if (p < end && (d[p] == '+' || d[p] == '-')) p++;
            int exp = p;
            while (p < end && d[p] >= '0' && d[p] <= '9') p++;
            if (p == exp) throw FALLBACK;
        }
        int tokenEnd = p;
        if (p < end && !isValueDelimiter(d[p])) throw FALLBACK;
        if (plain && tokenEnd - intStart <= 18) {
            long v = 0;
            for (int i = intStart; i < tokenEnd; i++) {
                v = v * 10 + (d[i] - '0');
            }
            if (d[start] == '-') v = -v;
            if (constant.isLongBacked()) return Long.compare(v, constant.longValue());
            return JqNumber.of(v).compareTo(constant);
        }
        JqNumber n = parseNumberAt(d, start, tokenEnd);
        return n.compareTo(constant);
    }

    private static boolean isValueDelimiter(byte b) {
        return b == ',' || b == '}' || b == ']' || b == ' ' || b == '\n' || b == '\r' || b == '\t';
    }

    private static JqNumber parseNumberAt(byte[] d, int start, int end) {
        try {
            var reader = new JqValues.JsonByteReader(d, start, end);
            reader.strict = false;
            JqNumber n = JqValues.parseNumberBytes(reader);
            if (reader.pos != end) throw FALLBACK;
            return n;
        } catch (RuntimeException ex) {
            throw FALLBACK;
        }
    }

    private static JqString parseStringAt(byte[] d, int pos, int end) {
        try {
            var reader = new JqValues.JsonByteReader(d, pos, end);
            reader.strict = false;
            JqValue v = JqValues.parseValueBytes(reader, 0);
            if (!(v instanceof JqString s)) throw FALLBACK;
            return s;
        } catch (RuntimeException ex) {
            throw FALLBACK;
        }
    }

    // ==================================================================
    //  Lenient-compatible validated skipping (strict syntax gate)
    // ==================================================================

    /**
     * Validate and skip one standard JSON value starting at {@code p}.
     * Returns the offset just past the value, or -1 when the value is not
     * standard JSON (the caller falls back to the lenient full parser, which
     * produces the exact result or error for lenient-only syntax).
     */
    private static int validateValue(byte[] d, int p, int end, int depth) {
        if (p >= end) return -1;
        byte b = d[p];
        switch (b) {
            case '{': return validateObject(d, p, end, depth + 1);
            case '[': return validateArray(d, p, end, depth + 1);
            case '"': return validateStringAt(d, p, end);
            case 't':
                return p + 4 <= end && SwarUtil.loadInt(d, p) == SwarUtil.TRUE_INT ? p + 4 : -1;
            case 'f':
                return p + 5 <= end && SwarUtil.loadInt(d, p + 1) == SwarUtil.ALSE_INT ? p + 5 : -1;
            case 'n':
                return p + 4 <= end && SwarUtil.loadInt(d, p) == SwarUtil.NULL_INT ? p + 4 : -1;
            default:
                return (b == '-' || (b >= '0' && b <= '9'))
                        ? validateNumberAt(d, p, end) : -1;
        }
    }

    private static int validateObject(byte[] d, int p, int end, int depth) {
        if (depth > JqValues.MAX_PARSE_DEPTH) return -1;
        p = JsonByteSkipper.skipWs(d, p + 1, end);
        if (p >= end) return -1;
        if (d[p] == '}') return p + 1;
        while (true) {
            if (d[p] != '"') return -1;
            p = validateStringAt(d, p, end);
            if (p < 0) return -1;
            p = JsonByteSkipper.skipWs(d, p, end);
            if (p >= end || d[p] != ':') return -1;
            p = JsonByteSkipper.skipWs(d, p + 1, end);
            if (p >= end) return -1;
            p = validateValue(d, p, end, depth);
            if (p < 0) return -1;
            p = JsonByteSkipper.skipWs(d, p, end);
            if (p >= end) return -1;
            byte sep = d[p];
            if (sep == '}') return p + 1;
            if (sep != ',') return -1;
            p = JsonByteSkipper.skipWs(d, p + 1, end);
            if (p >= end || d[p] == '}') return -1;
        }
    }

    private static int validateArray(byte[] d, int p, int end, int depth) {
        if (depth > JqValues.MAX_PARSE_DEPTH) return -1;
        p = JsonByteSkipper.skipWs(d, p + 1, end);
        if (p >= end) return -1;
        if (d[p] == ']') return p + 1;
        while (true) {
            p = validateValue(d, p, end, depth);
            if (p < 0) return -1;
            p = JsonByteSkipper.skipWs(d, p, end);
            if (p >= end) return -1;
            byte sep = d[p];
            if (sep == ']') return p + 1;
            if (sep != ',') return -1;
            p = JsonByteSkipper.skipWs(d, p + 1, end);
            if (p >= end || d[p] == ']') return -1;
        }
    }

    private static int validateStringAt(byte[] d, int pos, int end) {
        int p = pos + 1;
        while (p + 8 <= end) {
            long word = SwarUtil.loadLong(d, p);
            long quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
            long bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
            long hit = quoteHits | bsHits;
            if (hit != 0) {
                p += SwarUtil.getIndex(hit);
                if ((bsHits & (hit & -hit)) == 0) return p + 1;
                p = validateEscape(d, p + 1, end);
                if (p < 0) return -1;
                continue;
            }
            p += 8;
        }
        while (p < end) {
            byte b = d[p];
            if (b == '"') return p + 1;
            if (b == '\\') {
                p = validateEscape(d, p + 1, end);
                if (p < 0) return -1;
                continue;
            }
            p++;
        }
        return -1;
    }

    private static int validateEscape(byte[] d, int p, int end) {
        if (p >= end) return -1;
        int e = d[p] & 0xFF;
        switch (e) {
            case '"', '\\', '/', 'b', 'f', 'n', 'r', 't':
                return p + 1;
            case 'u':
                if (p + 5 > end) return -1;
                for (int i = p + 1; i <= p + 4; i++) {
                    int h = d[i] & 0xFF;
                    boolean hex = (h >= '0' && h <= '9')
                            || (h >= 'a' && h <= 'f')
                            || (h >= 'A' && h <= 'F');
                    if (!hex) return -1;
                }
                return p + 5;
            default:
                return -1;
        }
    }

    private static int validateNumberAt(byte[] d, int start, int end) {
        int p = start;
        if (d[p] == '-') {
            p++;
            if (p >= end) return -1;
        }
        if (d[p] == '0') {
            p++;
            if (p < end && d[p] >= '0' && d[p] <= '9') return -1;
        } else if (d[p] >= '1' && d[p] <= '9') {
            do { p++; } while (p < end && d[p] >= '0' && d[p] <= '9');
        } else {
            return -1;
        }
        if (p < end && d[p] == '.') {
            p++;
            int frac = p;
            while (p < end && d[p] >= '0' && d[p] <= '9') p++;
            if (p == frac) return -1;
        }
        if (p < end && (d[p] == 'e' || d[p] == 'E')) {
            p++;
            if (p < end && (d[p] == '+' || d[p] == '-')) p++;
            int exp = p;
            while (p < end && d[p] >= '0' && d[p] <= '9') p++;
            if (p == exp) return -1;
        }
        return p;
    }

    private static long countArrayValidated(byte[] d, int arrPos, int end, Eval eval) {
        int p = JsonByteSkipper.skipWs(d, arrPos + 1, end);
        if (p >= end) return -1;
        if (d[p] == ']') {
            eval.recordConsumed(arrPos, p + 1);
            return 0;
        }
        long count = 0;
        while (true) {
            int after = validateValue(d, p, end, 0);
            if (after < 0) return -1;
            count++;
            if (count > Integer.MAX_VALUE) return -1;
            p = JsonByteSkipper.skipWs(d, after, end);
            if (p >= end) return -1;
            byte sep = d[p];
            if (sep == ']') {
                eval.recordConsumed(arrPos, p + 1);
                return count;
            }
            if (sep != ',') return -1;
            p = JsonByteSkipper.skipWs(d, p + 1, end);
            if (p >= end || d[p] == ']') return -1;
        }
    }

    private static long countObjectValidated(byte[] d, int objPos, int end, Eval eval) {
        int p = JsonByteSkipper.skipWs(d, objPos + 1, end);
        if (p >= end) return -1;
        if (d[p] == '}') {
            eval.recordConsumed(objPos, p + 1);
            return 0;
        }
        long count = 0;
        while (true) {
            if (d[p] != '"') return -1;
            p = validateStringAt(d, p, end);
            if (p < 0) return -1;
            p = JsonByteSkipper.skipWs(d, p, end);
            if (p >= end || d[p] != ':') return -1;
            p = JsonByteSkipper.skipWs(d, p + 1, end);
            if (p >= end) return -1;
            int after = validateValue(d, p, end, 0);
            if (after < 0) return -1;
            count++;
            if (count > Integer.MAX_VALUE) return -1;
            p = JsonByteSkipper.skipWs(d, after, end);
            if (p >= end) return -1;
            byte sep = d[p];
            if (sep == '}') {
                eval.recordConsumed(objPos, p + 1);
                return count;
            }
            if (sep != ',') return -1;
            p = JsonByteSkipper.skipWs(d, p + 1, end);
            if (p >= end || d[p] == '}') return -1;
        }
    }

    // ==================================================================
    //  Output sinks
    // ==================================================================

    private interface Sink {
        void emitView(int pos);
        void emitLiteral(JqValue value, byte[] encoded);
        void emitNumber(long value);
        void startObject(int fieldCount);
        void fieldName(String key, byte[] framedKey);
        void endObject();
        void startArray();
        void endArray();
    }

    private static final class ByteSink implements Sink {
        private static final int OBJ = 1;
        private static final int FIRST = 2;
        private static final int EXPECTING = 4;

        byte[] data;
        int end;
        ByteOutput out;
        boolean hasOutput;
        int emitted;
        int depth;
        int[] flags = new int[16];

        ByteSink() { }

        ByteSink(byte[] data, int end, ByteOutput out, boolean previousOutput) {
            reset(data, end, out, previousOutput);
        }

        void reset(byte[] data, int end, ByteOutput out, boolean previousOutput) {
            this.data = data;
            this.end = end;
            this.out = out;
            this.hasOutput = previousOutput;
            this.emitted = 0;
            this.depth = 0;
        }

        private void push(int flag) {
            if (depth == flags.length) flags = Arrays.copyOf(flags, flags.length * 2);
            flags[depth++] = flag;
        }

        private void beforeValue() {
            if (depth == 0) {
                if (hasOutput) out.writeByte('\n');
                hasOutput = true;
                emitted++;
                return;
            }
            int idx = depth - 1;
            int f = flags[idx];
            if ((f & OBJ) != 0) {
                if ((f & EXPECTING) == 0) throw FALLBACK;
                flags[idx] = f & ~EXPECTING;
            } else {
                if ((f & FIRST) == 0) out.writeByte(',');
                else flags[idx] = f & ~FIRST;
            }
        }

        @Override public void emitView(int pos) {
            beforeValue();
            if (pos < 0) {
                out.writeNull();
            } else {
                writeValueAt(data, pos, end, out);
            }
        }

        @Override public void emitLiteral(JqValue value, byte[] encoded) {
            beforeValue();
            if (encoded != null) out.writeBytes(encoded);
            else value.appendToBytes(out);
        }

        @Override public void emitNumber(long value) {
            beforeValue();
            out.writeLong(value);
        }

        @Override public void startObject(int fieldCount) {
            beforeValue();
            out.writeByte('{');
            push(OBJ | FIRST);
        }

        @Override public void fieldName(String key, byte[] framedKey) {
            if (depth == 0) throw FALLBACK;
            int idx = depth - 1;
            int f = flags[idx];
            if ((f & OBJ) == 0 || (f & EXPECTING) != 0) throw FALLBACK;
            if ((f & FIRST) == 0) out.writeByte(',');
            else f &= ~FIRST;
            out.writeBytes(framedKey);
            flags[idx] = f | EXPECTING;
        }

        @Override public void endObject() {
            if (depth == 0) throw FALLBACK;
            int idx = depth - 1;
            int f = flags[idx];
            if ((f & OBJ) == 0 || (f & EXPECTING) != 0) throw FALLBACK;
            depth--;
            out.writeByte('}');
        }

        @Override public void startArray() {
            beforeValue();
            out.writeByte('[');
            push(FIRST);
        }

        @Override public void endArray() {
            if (depth == 0) throw FALLBACK;
            int f = flags[depth - 1];
            if ((f & OBJ) != 0) throw FALLBACK;
            depth--;
            out.writeByte(']');
        }
    }

    private static final class ValueSink implements Sink {
        static final class Frame {
            final boolean object;
            final String[] keys;
            final JqValue[] values;
            int size;
            final JqArray.ArrayBuilder array;
            String pendingKey;
            Frame(boolean object, int fieldCount) {
                this.object = object;
                if (object) {
                    keys = new String[fieldCount];
                    values = new JqValue[fieldCount];
                    array = null;
                } else {
                    keys = null;
                    values = null;
                    array = JqArray.arrayBuilder(8);
                }
            }
        }

        final byte[] data;
        final int end;
        final int limit;
        final List<JqValue> results = new ArrayList<>();
        final JqValues.JsonByteReader reader;
        Frame[] stack = new Frame[8];
        int depth;

        ValueSink(byte[] data, int end, int limit) {
            this.data = data;
            this.end = end;
            this.limit = limit;
            this.reader = new JqValues.JsonByteReader(data, 0, end);
            this.reader.strict = false;
        }

        private void push(Frame frame) {
            if (depth == stack.length) stack = Arrays.copyOf(stack, stack.length * 2);
            stack[depth++] = frame;
        }

        private void addValue(JqValue value) {
            if (depth == 0) {
                results.add(value);
                if (limit > 0 && results.size() >= limit) throw STOP;
                return;
            }
            Frame frame = stack[depth - 1];
            if (frame.object) {
                if (frame.pendingKey == null) throw FALLBACK;
                frame.keys[frame.size] = frame.pendingKey;
                frame.values[frame.size] = value;
                frame.size++;
                frame.pendingKey = null;
            } else {
                frame.array.add(value);
            }
        }

        @Override public void emitView(int pos) {
            if (pos < 0) {
                addValue(JqNull.NULL);
                return;
            }
            try {
                reader.pos = JsonByteSkipper.skipWs(data, pos, end);
                JqValue v = JqValues.parseValueBytes(reader, 0);
                addValue(v);
            } catch (StopEmission stop) {
                throw stop;
            } catch (RuntimeException ex) {
                throw FALLBACK;
            }
        }

        @Override public void emitLiteral(JqValue value, byte[] encoded) {
            addValue(value);
        }

        @Override public void emitNumber(long value) {
            addValue(JqNumber.of(value));
        }

        @Override public void startObject(int fieldCount) {
            push(new Frame(true, fieldCount));
        }

        @Override public void fieldName(String key, byte[] framedKey) {
            if (depth == 0) throw FALLBACK;
            Frame frame = stack[depth - 1];
            if (!frame.object || frame.pendingKey != null) throw FALLBACK;
            frame.pendingKey = key;
        }

        @Override public void endObject() {
            if (depth == 0) throw FALLBACK;
            Frame frame = stack[depth - 1];
            if (!frame.object || frame.pendingKey != null) throw FALLBACK;
            depth--;
            JqValue value = frame.size == 0
                    ? JqObject.EMPTY
                    : JqObject.ofArrays(frame.keys, frame.values, frame.size);
            addValue(value);
        }

        @Override public void startArray() {
            push(new Frame(false, 0));
        }

        @Override public void endArray() {
            if (depth == 0) throw FALLBACK;
            Frame frame = stack[depth - 1];
            if (frame.object) throw FALLBACK;
            depth--;
            addValue(frame.array.build());
        }
    }

    // ==================================================================
    //  Raw value writer
    // ==================================================================

    /**
     * Write the compact JSON value at {@code pos} to {@code out}, returning the
     * offset just past the value. Clean strings and canonical integers copy
     * their raw input slices without allocating; escaped strings and unusual
     * numbers use the single-value parser/serializer for byte-exact parity.
     */
    static int writeValueAt(byte[] d, int pos, int end, ByteOutput out) {
        if (pos < 0) {
            out.writeNull();
            return pos;
        }
        int p = JsonByteSkipper.skipWs(d, pos, end);
        if (p >= end) throw FALLBACK;
        switch (d[p]) {
            case '"': {
                int after = JsonByteSkipper.skipUnescapedKey(d, p, end);
                if (after >= 0 && isRawCopySafe(d, p + 1, after - 1)) {
                    out.writeBytes(d, p, after - p);
                    return after;
                }
                return writeCanonicalStringAt(d, p, end, out);
            }
            case '{':
                return writeObjectAt(d, p, end, out);
            case '[':
                return writeArrayAt(d, p, end, out);
            case 't':
                if (JsonByteSkipper.isTrueLiteral(d, p, end)) {
                    out.writeTrue();
                    return p + 4;
                }
                throw FALLBACK;
            case 'f':
                if (JsonByteSkipper.isFalseLiteral(d, p, end)) {
                    out.writeFalse();
                    return p + 5;
                }
                throw FALLBACK;
            case 'n':
                if (JsonByteSkipper.isNullLiteral(d, p, end)) {
                    out.writeNull();
                    return p + 4;
                }
                throw FALLBACK;
            case '-', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9':
                return writeNumberAt(d, p, end, out);
            default:
                throw FALLBACK;
        }
    }

    private static int writeCanonicalStringAt(byte[] d, int pos, int end, ByteOutput out) {
        try {
            var reader = new JqValues.JsonByteReader(d, pos, end);
            reader.strict = false;
            JqValue v = JqValues.parseValueBytes(reader, 0);
            if (!(v instanceof JqString s)) throw FALLBACK;
            // Force materialization so deferred raw control bytes and invalid
            // UTF-8 are escaped/replaced exactly like canonical JSON output.
            s.stringValue();
            s.appendToBytes(out);
            return reader.pos;
        } catch (RuntimeException ex) {
            throw FALLBACK;
        }
    }

    private static final long SWAR_HIGH_BITS = 0x8080808080808080L;
    private static final long SWAR_LOW20 = 0x2020202020202020L;

    /**
     * True when the raw UTF-8 string content has no JSON control bytes,
     * no unescaped quote/backslash, and is valid UTF-8, so it can be copied
     * verbatim into JSON output. Invalid/control content falls back to the
     * VM path (which escapes or replacements exactly as the jq evaluator).
     */
    private static boolean isRawCopySafe(byte[] d, int start, int end) {
        int p = start;
        while (p + 8 <= end) {
            long word = SwarUtil.loadLong(d, p);
            if ((word & SWAR_HIGH_BITS) != 0) return isRawCopySafeSlow(d, start, end);
            if (((word - SWAR_LOW20) & ~word & SWAR_HIGH_BITS) != 0) return false;
            p += 8;
        }
        while (p < end) {
            int b = d[p] & 0xFF;
            if (b < 0x20) return false;
            if (b >= 0x80) return isRawCopySafeSlow(d, start, end);
            p++;
        }
        return true;
    }

    private static boolean isRawCopySafeSlow(byte[] d, int start, int end) {
        for (int i = start; i < end; i++) {
            if ((d[i] & 0xFF) < 0x20) return false;
        }
        return Utf8.validate(d, start, end - start) < 0;
    }

    private static int writeNumberAt(byte[] d, int pos, int end, ByteOutput out) {
        int p = pos;
        if (d[p] == '-') {
            p++;
            if (p >= end) throw FALLBACK;
        }
        int intStart = p;
        if (d[p] == '0') {
            p++;
            if (p < end && d[p] >= '0' && d[p] <= '9') throw FALLBACK;
        } else if (d[p] >= '1' && d[p] <= '9') {
            do { p++; } while (p < end && d[p] >= '0' && d[p] <= '9');
        } else {
            throw FALLBACK;
        }
        boolean plain = true;
        if (p < end && d[p] == '.') {
            plain = false;
            p++;
            int frac = p;
            while (p < end && d[p] >= '0' && d[p] <= '9') p++;
            if (p == frac) throw FALLBACK;
        }
        if (p < end && (d[p] == 'e' || d[p] == 'E')) {
            plain = false;
            p++;
            if (p < end && (d[p] == '+' || d[p] == '-')) p++;
            int exp = p;
            while (p < end && d[p] >= '0' && d[p] <= '9') p++;
            if (p == exp) throw FALLBACK;
        }
        int tokenEnd = p;
        if (p < end && !isValueDelimiter(d[p])) throw FALLBACK;
        if (plain && tokenEnd - intStart <= 18) {
            out.writeBytes(d, pos, tokenEnd - pos);
            return tokenEnd;
        }
        JqNumber n = parseNumberAt(d, pos, tokenEnd);
        n.appendToBytes(out);
        return tokenEnd;
    }

    private static int writeObjectAt(byte[] d, int pos, int end, ByteOutput out) {
        out.writeByte('{');
        int p = JsonByteSkipper.skipWs(d, pos + 1, end);
        if (p >= end) throw FALLBACK;
        if (d[p] == '}') {
            out.writeByte('}');
            return p + 1;
        }
        boolean first = true;
        while (true) {
            if (!first) out.writeByte(',');
            first = false;
            if (d[p] != '"') throw FALLBACK;
            int afterKey = JsonByteSkipper.skipUnescapedKey(d, p, end);
            if (afterKey >= 0 && isRawCopySafe(d, p + 1, afterKey - 1)) {
                out.writeBytes(d, p, afterKey - p);
                p = afterKey;
            } else {
                p = writeCanonicalStringAt(d, p, end, out);
            }
            p = JsonByteSkipper.skipWs(d, p, end);
            if (p >= end || d[p] != ':') throw FALLBACK;
            out.writeByte(':');
            p = JsonByteSkipper.skipWs(d, p + 1, end);
            if (p >= end) throw FALLBACK;
            p = writeValueAt(d, p, end, out);
            p = JsonByteSkipper.skipWs(d, p, end);
            if (p >= end) throw FALLBACK;
            byte sep = d[p];
            if (sep == '}') {
                out.writeByte('}');
                return p + 1;
            }
            if (sep != ',') throw FALLBACK;
            p = JsonByteSkipper.skipWs(d, p + 1, end);
            if (p >= end || d[p] == '}') throw FALLBACK; // trailing comma
        }
    }

    private static int writeArrayAt(byte[] d, int pos, int end, ByteOutput out) {
        out.writeByte('[');
        int p = JsonByteSkipper.skipWs(d, pos + 1, end);
        if (p >= end) throw FALLBACK;
        if (d[p] == ']') {
            out.writeByte(']');
            return p + 1;
        }
        boolean first = true;
        while (true) {
            if (!first) out.writeByte(',');
            first = false;
            p = writeValueAt(d, p, end, out);
            p = JsonByteSkipper.skipWs(d, p, end);
            if (p >= end) throw FALLBACK;
            byte sep = d[p];
            if (sep == ']') {
                out.writeByte(']');
                return p + 1;
            }
            if (sep != ',') throw FALLBACK;
            p = JsonByteSkipper.skipWs(d, p + 1, end);
            if (p >= end || d[p] == ']') throw FALLBACK; // trailing comma
        }
    }

    // ==================================================================
    //  Evaluation context and internal signals
    // ==================================================================

    private static final class Eval {
        static final int NO_FIELD = Integer.MIN_VALUE;
        static final int CONSUMED_SLOTS = 16;
        byte[] data;
        int end;
        boolean requireTerminator;
        final ProbeConsumer probe = new ProbeConsumer();
        final FieldCache[] cache = new FieldCache[4];
        final FieldCache rootCache = new FieldCache();
        int rootStart = -1;
        int cacheNext;
        int consumedEnd = -1;
        final int[] consumedStarts = new int[CONSUMED_SLOTS];
        final int[] consumedEnds = new int[CONSUMED_SLOTS];
        int consumedCount;

        Eval() { }

        Eval(byte[] data, int end, boolean requireTerminator) {
            this.data = data;
            this.end = end;
            this.requireTerminator = requireTerminator;
        }

        void reset(byte[] data, int end, boolean requireTerminator) {
            this.data = data;
            this.end = end;
            this.requireTerminator = requireTerminator;
            for (int i = 0; i < cache.length; i++) {
                FieldCache c = cache[i];
                if (c != null) c.objectPos = -1;
            }
            cacheNext = 0;
            consumedEnd = -1;
            consumedCount = 0;
            rootStart = -1;
            rootCache.objectPos = -1;
        }

        int skipValidatedValue(int pos) {
            int p = JsonByteSkipper.skipWs(data, pos, end);
            if (p >= end) return -1;
            int after = validateValue(data, p, end, 0);
            if (after < 0) throw FALLBACK;
            return after;
        }

        /** Find array element target index, validating the entire array. */
        int findArrayElement(int arrPos, int target) {
            byte[] d = data;
            int p = JsonByteSkipper.skipWs(d, arrPos + 1, end);
            if (p >= end) throw FALLBACK;
            if (d[p] == ']') {
                recordConsumed(arrPos, p + 1);
                return -1;
            }
            int idx = 0;
            int found = -1;
            while (true) {
                if (idx == target) found = p;
                int after = skipValidatedValue(p);
                if (after < 0) throw FALLBACK;
                int s = JsonByteSkipper.skipWs(d, after, end);
                if (s >= end) throw FALLBACK;
                byte sep = d[s];
                if (sep == ']') {
                    recordConsumed(arrPos, s + 1);
                    return found;
                }
                if (sep != ',') throw FALLBACK;
                p = JsonByteSkipper.skipWs(d, s + 1, end);
                if (p >= end || d[p] == ']') throw FALLBACK;
                idx++;
            }
        }

        void recordConsumed(int start, int end) {
            int idx = consumedCount & (CONSUMED_SLOTS - 1);
            consumedStarts[idx] = start;
            consumedEnds[idx] = end;
            consumedCount++;
        }

        int lookupConsumed(int start) {
            int n = Math.min(consumedCount, CONSUMED_SLOTS);
            for (int i = 0; i < n; i++) {
                int idx = (consumedCount - 1 - i) & (CONSUMED_SLOTS - 1);
                if (consumedStarts[idx] == start) return consumedEnds[idx];
            }
            return -1;
        }

        int singleView(Node node, int pos) {
            ProbeConsumer p = probe;
            p.pos = 0;
            p.set = false;
            p.multi = false;
            node.nav(this, pos, p);
            if (p.multi) throw FALLBACK;
            return p.set ? p.pos : NO_VIEW;
        }

        private FieldCache slotFor(int objPos) {
            if (objPos == rootStart) {
                if (rootCache.objectPos != objPos) rootCache.begin(data, objPos, end);
                return rootCache;
            }
            for (FieldCache c : cache) {
                if (c != null && c.objectPos == objPos) return c;
            }
            int idx = cacheNext++ & (cache.length - 1);
            FieldCache c = cache[idx];
            if (c == null) {
                c = new FieldCache();
                cache[idx] = c;
            }
            c.begin(data, objPos, end);
            return c;
        }

        FieldCache findSlot(int objPos) {
            if (objPos == rootStart && rootCache.objectPos == objPos) return rootCache;
            for (FieldCache c : cache) {
                if (c != null && c.objectPos == objPos) return c;
            }
            return null;
        }

        int findField(int objPos, byte[] key) {
            FieldCache c = slotFor(objPos);
            int found = c.find(data, key);
            if (found != NO_FIELD) return found;
            while (!c.complete) {
                int before = c.fieldCount;
                c.advance(this);
                if (c.fieldCount != before) {
                    int idx = c.fieldCount - 1;
                    if (c.keyLens[idx] == key.length
                            && Arrays.equals(data, c.keyStarts[idx], c.keyStarts[idx] + key.length,
                                    key, 0, key.length)) {
                        return c.valStarts[idx];
                    }
                }
            }
            return -1;
        }

        /** Continue cached scanning to the end of an already-cached object, or -1 if not cached. */
        int finishCachedContainer(int pos) {
            if (pos < 0 || pos >= end || data[pos] != '{') return -1;
            FieldCache c = findSlot(pos);
            if (c == null) return -1;
            while (!c.complete) {
                c.advance(this);
            }
            return c.endPos;
        }

        static final class FieldCache {
            int objectPos = -1;
            int statePos;
            int fieldCount;
            boolean needSkip;
            boolean complete;
            int endPos;
            int[] keyStarts = new int[8];
            int[] keyLens = new int[8];
            int[] valStarts = new int[8];

            void begin(byte[] data, int objPos, int end) {
                objectPos = objPos;
                statePos = JsonByteSkipper.skipWs(data, objPos + 1, end);
                fieldCount = 0;
                needSkip = false;
                complete = false;
                endPos = -1;
            }

            int find(byte[] data, byte[] key) {
                int n = fieldCount;
                int klen = key.length;
                for (int i = 0; i < n; i++) {
                    if (keyLens[i] == klen
                            && Arrays.equals(data, keyStarts[i], keyStarts[i] + klen, key, 0, klen)) {
                        return valStarts[i];
                    }
                }
                return NO_FIELD;
            }

            void advance(Eval eval) {
                if (complete) return;
                byte[] data = eval.data;
                int end = eval.end;
                if (needSkip) {
                    int after = eval.lookupConsumed(statePos);
                    if (after < 0) after = eval.skipValidatedValue(statePos);
                    if (after < 0) throw FALLBACK;
                    int s = JsonByteSkipper.skipWs(data, after, end);
                    if (s >= end) throw FALLBACK;
                    byte sep = data[s];
                    if (sep == '}') {
                        complete = true;
                        endPos = s + 1;
                        return;
                    }
                    if (sep != ',') throw FALLBACK;
                    int next = JsonByteSkipper.skipWs(data, s + 1, end);
                    if (next >= end || data[next] == '}') throw FALLBACK;
                    statePos = next;
                    needSkip = false;
                }
                if (statePos >= end) throw FALLBACK;
                if (data[statePos] == '}') {
                    complete = true;
                    endPos = statePos + 1;
                    return;
                }
                if (data[statePos] != '"') throw FALLBACK;
                int keyStart = statePos + 1;
                int afterKey = JsonByteSkipper.skipUnescapedKey(data, statePos, end);
                if (afterKey < 0) throw FALLBACK;
                int keyLen = (afterKey - 1) - keyStart;
                int colon = JsonByteSkipper.skipWs(data, afterKey, end);
                if (colon >= end || data[colon] != ':') throw FALLBACK;
                int val = JsonByteSkipper.skipWs(data, colon + 1, end);
                if (val >= end) throw FALLBACK;
                if (fieldCount == keyStarts.length) {
                    int cap = keyStarts.length * 2;
                    keyStarts = Arrays.copyOf(keyStarts, cap);
                    keyLens = Arrays.copyOf(keyLens, cap);
                    valStarts = Arrays.copyOf(valStarts, cap);
                }
                int idx = fieldCount++;
                keyStarts[idx] = keyStart;
                keyLens[idx] = keyLen;
                valStarts[idx] = val;
                statePos = val;
                needSkip = true;
            }
        }
    }

    @FunctionalInterface
    private interface ViewConsumer {
        void accept(int pos);
    }

    private static final class ProbeConsumer implements ViewConsumer {
        int pos;
        boolean set;
        boolean multi;
        @Override public void accept(int p) {
            if (set) multi = true;
            else {
                set = true;
                pos = p;
            }
        }
    }

    private static final class Fallback extends RuntimeException {
        Fallback() { super(null, null, false, false); }
    }

    private static final class IncompleteSignal extends RuntimeException {
        IncompleteSignal() { super(null, null, false, false); }
    }

    private static final class NavType extends RuntimeException {
        NavType() { super(null, null, false, false); }
    }

    private static final class StopEmission extends RuntimeException {
        StopEmission() { super(null, null, false, false); }
    }

}
