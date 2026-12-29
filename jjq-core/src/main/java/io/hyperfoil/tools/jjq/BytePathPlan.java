package io.hyperfoil.tools.jjq;

import io.hyperfoil.tools.jjq.ast.JqExpr;
import io.hyperfoil.tools.jjq.value.JqDocument;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.OnDemandPlan;
import io.hyperfoil.tools.jjq.value.ParseOptions;
import io.hyperfoil.tools.jjq.value.StrictExtractPlan;
import io.hyperfoil.tools.jjq.value.ByteOutput;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/**
 * Compile-time path plan for on-demand {@link JqProgram#apply(byte[])}
 * extraction (issue #211).
 *
 * <p>Recognizes five dominant query shapes from the immutable AST once at
 * {@link JqProgram} construction time:</p>
 * <ul>
 *   <li>{@link Kind#CHAIN}: chained field accesses and non-negative array
 *       indices (e.g. {@code .user}, {@code .a.b[0].c})</li>
 *   <li>{@link Kind#COLLECT_FIELD}: array iteration collecting a field or
 *       chain per element (e.g. {@code [.pcp[] | .["mem.util.used"]]},
 *       {@code [.results[].load.avThroughput]})</li>
 *   <li>{@link Kind#OBJECT_CONSTRUCT}: optional prefix path followed by a
 *       flat object projection of distinct output keys sourced from single
 *       field lookups (e.g. {@code {user, uuid}}, {@code .cfg | {a, b}})</li>
 *   <li>{@link Kind#LENGTH}: optional prefix path followed by {@code length}
 *       (e.g. {@code .items | length}, bare {@code length}) — container
 *       sizes are counted on raw bytes without materializing elements</li>
 *   <li>{@link Kind#KEYS}: optional prefix path followed by {@code keys}
 *       (e.g. {@code .entry | keys}, bare {@code keys}) — object keys are
 *       extracted while values skip; array targets emit their index range</li>
 *   <li>{@link Kind#COLLECT_OBJECT}: array iteration projecting each element
 *       through a flat object construct (e.g.
 *       {@code [.items[] | {id, name}]}) — per element the projection stops
 *       once every field matched and the rest skips structurally</li>
 *   <li>{@link Kind#TYPE}: optional prefix path followed by {@code type}
 *       (e.g. {@code .user | type}, bare {@code type}) — inspects the target's
 *       leading byte with zero allocation</li>
 *   <li>{@link Kind#HAS}: optional prefix path followed by {@code has("k")}
 *       or {@code has(i)} — scans object keys or array slots on raw bytes and
 *       stops at the match without parsing its value</li>
 *   <li>{@link Kind#COLLECT_SELECT}: array iteration filtered by a constant
 *       comparison predicate (e.g.
 *       {@code [.items[] | select(.status == "ok") | .id]} or
 *       {@code [.items[] | select(.x > 0) | {a, b}]}) — rejected elements
 *       skip structurally without materializing</li>
 * </ul>
 * <p>Returns {@code null} from {@link #compile(JqExpr)} for any expression
 * outside these shapes or containing escapable characters in a key name,
 * causing {@code apply(byte[])} to fall back cleanly to full parsing.</p>
 */
final class BytePathPlan {

    private static final byte[][] EMPTY_FIELDS = new byte[0][];
    private static final int[] EMPTY_INDICES = new int[0];

    enum Kind {
        CHAIN, COLLECT_FIELD, OBJECT_CONSTRUCT, LENGTH, KEYS, KEYS_UNSORTED,
        COLLECT_OBJECT, TYPE, HAS, COLLECT_SELECT, COLLECT_REDUCE
    }

    // Encoded comparison/truthiness ops for COLLECT_SELECT / COLLECT_REDUCE
    static final int OP_NONE = -1;
    static final int OP_EQ = 0;
    static final int OP_NEQ = 1;
    static final int OP_LT = 2;
    static final int OP_LE = 3;
    static final int OP_GT = 4;
    static final int OP_GE = 5;
    static final int OP_TRUTHY = 6;
    static final int OP_FALSY = 7;

    // Encoded reduction ops for COLLECT_REDUCE
    static final int REDUCE_NONE = -1;
    static final int REDUCE_ADD = 0;
    static final int REDUCE_MIN = 1;
    static final int REDUCE_MAX = 2;
    static final int REDUCE_COUNT = 3;

    final Kind kind;
    // Primary steps (for CHAIN) or prefix steps (for COLLECT_* / OBJECT_CONSTRUCT / builtins)
    final byte[][] fields;
    final int[] indices;
    // Tail steps for COLLECT_FIELD / COLLECT_SELECT / COLLECT_REDUCE (or single target key/index for HAS)
    final byte[][] tailFields;
    final int[] tailIndices;
    // Output layout and source wire keys for OBJECT_CONSTRUCT / COLLECT_OBJECT / COLLECT_SELECT
    final String[] outKeys;
    final byte[][] srcFields;
    // Predicate fields/op/constant for COLLECT_SELECT / COLLECT_REDUCE
    final byte[][] predFields;
    final int[] predIndices;
    final int predOp;
    final JqValue predConst;
    final byte[] predStringBytes;
    // Reduction op for COLLECT_REDUCE
    final int reduceOp;
    // Composable v2 plan for direct bytes output and wider queries (issue #313).
    private OnDemandPlan composable;
    // Single-walk strict extraction plan for TRUST_UNIQUE on scalar JVMs (issue #341).
    private StrictExtractPlan strictExtract;

    private BytePathPlan(OnDemandPlan composable, StrictExtractPlan strictExtract) {
        this.kind = null;
        this.fields = null;
        this.indices = null;
        this.tailFields = null;
        this.tailIndices = null;
        this.outKeys = null;
        this.srcFields = null;
        this.predFields = null;
        this.predIndices = null;
        this.predOp = OP_NONE;
        this.predConst = null;
        this.predStringBytes = null;
        this.reduceOp = REDUCE_NONE;
        this.composable = composable;
        this.strictExtract = strictExtract;
    }

    private BytePathPlan(Kind kind, byte[][] fields, int[] indices,
                         byte[][] tailFields, int[] tailIndices,
                         String[] outKeys, byte[][] srcFields) {
        this(kind, fields, indices, tailFields, tailIndices, outKeys, srcFields,
                null, null, OP_NONE, null, null, REDUCE_NONE);
    }

    private BytePathPlan(Kind kind, byte[][] fields, int[] indices,
                         byte[][] tailFields, int[] tailIndices,
                         String[] outKeys, byte[][] srcFields,
                         byte[][] predFields, int[] predIndices,
                         int predOp, JqValue predConst, byte[] predStringBytes) {
        this(kind, fields, indices, tailFields, tailIndices, outKeys, srcFields,
                predFields, predIndices, predOp, predConst, predStringBytes, REDUCE_NONE);
    }

    private BytePathPlan(Kind kind, byte[][] fields, int[] indices,
                         byte[][] tailFields, int[] tailIndices,
                         String[] outKeys, byte[][] srcFields,
                         byte[][] predFields, int[] predIndices,
                         int predOp, JqValue predConst, byte[] predStringBytes,
                         int reduceOp) {
        this.kind = kind;
        this.fields = fields;
        this.indices = indices;
        this.tailFields = tailFields;
        this.tailIndices = tailIndices;
        this.outKeys = outKeys;
        this.srcFields = srcFields;
        this.predFields = predFields;
        this.predIndices = predIndices;
        this.predOp = predOp;
        this.predConst = predConst;
        this.predStringBytes = predStringBytes;
        this.reduceOp = reduceOp;
    }

    /** Execute this plan on raw UTF-8 JSON bytes, or return {@code null} to fall back. */
    JqValue execute(byte[] bytes, int offset, int length) {
        if (kind == null) return null;
        return switch (kind) {
            case CHAIN -> JqValues.extractPath(bytes, offset, length, fields, indices);
            case COLLECT_FIELD -> JqValues.extractCollectField(bytes, offset, length,
                    fields, indices, tailFields, tailIndices);
            case OBJECT_CONSTRUCT -> JqValues.extractObjectFields(bytes, offset, length,
                    fields, indices, outKeys, srcFields);
            case COLLECT_OBJECT -> JqValues.extractCollectObject(bytes, offset, length,
                    fields, indices, outKeys, srcFields);
            case LENGTH -> JqValues.lengthFromBytes(bytes, offset, length, fields, indices);
            case KEYS -> JqValues.keysFromBytes(bytes, offset, length, fields, indices);
            case KEYS_UNSORTED -> JqValues.keysUnsortedFromBytes(bytes, offset, length, fields, indices);
            case TYPE -> JqValues.typeFromBytes(bytes, offset, length, fields, indices);
            case HAS -> JqValues.hasFromBytes(bytes, offset, length, fields, indices,
                    tailFields[0], tailIndices[0]);
            case COLLECT_SELECT -> JqValues.extractCollectSelect(bytes, offset, length,
                    fields, indices, predFields, predIndices, predOp, predConst, predStringBytes,
                    tailFields, tailIndices, outKeys, srcFields);
            case COLLECT_REDUCE -> JqValues.extractCollectReduce(bytes, offset, length,
                    fields, indices, predFields, predIndices, predOp, predConst, predStringBytes,
                    tailFields, tailIndices, reduceOp);
        };
    }

    /** Execute this plan directly over a {@link JqDocument} tape, or return {@code null} to fall back. */
    JqValue execute(JqDocument doc) {
        if (kind == null) return null;
        return switch (kind) {
            case CHAIN -> JqValues.extractPath(doc, fields, indices);
            case COLLECT_FIELD -> JqValues.extractCollectField(doc,
                    fields, indices, tailFields, tailIndices);
            case OBJECT_CONSTRUCT -> JqValues.extractObjectFields(doc,
                    fields, indices, outKeys, srcFields);
            case COLLECT_OBJECT -> JqValues.extractCollectObject(doc,
                    fields, indices, outKeys, srcFields);
            case LENGTH -> JqValues.lengthFromDocument(doc, fields, indices);
            case KEYS -> JqValues.keysFromDocument(doc, fields, indices);
            case KEYS_UNSORTED -> JqValues.keysUnsortedFromDocument(doc, fields, indices);
            case TYPE -> JqValues.typeFromDocument(doc, fields, indices);
            case HAS -> JqValues.hasFromDocument(doc, fields, indices,
                    tailFields[0], tailIndices[0]);
            case COLLECT_SELECT -> JqValues.extractCollectSelect(doc,
                    fields, indices, predFields, predIndices, predOp, predConst, predStringBytes,
                    tailFields, tailIndices, outKeys, srcFields);
            case COLLECT_REDUCE -> JqValues.extractCollectReduce(doc,
                    fields, indices, predFields, predIndices, predOp, predConst, predStringBytes,
                    tailFields, tailIndices, reduceOp);
        };
    }

    static BytePathPlan compile(JqExpr ast) {
        BytePathPlan legacy = compileLegacy(ast);
        OnDemandPlan onDemand = OnDemandPlan.compile(ast);
        StrictExtractPlan strictExtract = StrictExtractPlan.compile(ast);
        if (legacy == null) {
            return (onDemand == null && strictExtract == null)
                    ? null : new BytePathPlan(onDemand, strictExtract);
        }
        legacy.composable = onDemand;
        legacy.strictExtract = strictExtract;
        return legacy;
    }

    boolean hasComposable() {
        return composable != null;
    }

    boolean hasStrictExtract() {
        return strictExtract != null;
    }

    StrictExtractPlan.Session newStrictSession() {
        return strictExtract == null ? null : strictExtract.newSession();
    }

    JqValue extractStrict(byte[] json, int offset, int length, ParseOptions options) {
        return strictExtract == null ? null : strictExtract.extract(json, offset, length, options);
    }

    JqValue extractStrict(byte[] json, int offset, int length, ParseOptions options,
                          StrictExtractPlan.Session session) {
        return strictExtract == null ? null
                : strictExtract.extract(json, offset, length, options, session);
    }

    boolean emitStrictToBytes(byte[] json, int offset, int length, ParseOptions options, ByteOutput out) {
        return strictExtract != null && strictExtract.emitToBytes(json, offset, length, options, out);
    }

    boolean emitStrictToBytes(byte[] json, int offset, int length, ParseOptions options, ByteOutput out,
                              StrictExtractPlan.Session session) {
        return strictExtract != null
                && strictExtract.emitToBytes(json, offset, length, options, out, session);
    }

    int emitToBytes(byte[] json, int offset, int length, ByteOutput out, boolean previousOutput) {
        return composable == null ? -1 : composable.emitToBytes(json, offset, length, out, previousOutput);
    }

    int emitToBytes(byte[] json, int offset, int length, ByteOutput out, boolean previousOutput,
                    OnDemandPlan.Session session) {
        return composable == null ? -1
                : composable.emitToBytes(json, offset, length, out, previousOutput, session);
    }

    int emitToBytesStrict(byte[] json, int offset, int length, ByteOutput out,
                          boolean previousOutput,
                          io.hyperfoil.tools.jjq.value.ParseOptions options) {
        return composable == null ? -1
                : composable.emitToBytesStrict(json, offset, length, out, previousOutput, options);
    }

    int emitToBytesStrict(byte[] json, int offset, int length, ByteOutput out,
                          boolean previousOutput,
                          io.hyperfoil.tools.jjq.value.ParseOptions options,
                          OnDemandPlan.Session session) {
        return composable == null ? -1
                : composable.emitToBytesStrict(json, offset, length, out, previousOutput, options, session);
    }

    int emitToBytesAndGetEnd(byte[] json, int offset, int length, ByteOutput out,
                             boolean previousOutput, OnDemandPlan.Session session,
                             boolean requireTerminator, int[] endOut) {
        return composable == null ? -1
                : composable.emitToBytesAndGetEnd(json, offset, length, out, previousOutput,
                        session, requireTerminator, endOut);
    }

    int emitToBytesStrictAndGetEnd(byte[] json, int offset, int length, ByteOutput out,
                                   boolean previousOutput,
                                   io.hyperfoil.tools.jjq.value.ParseOptions options,
                                   OnDemandPlan.Session session, boolean requireTerminator,
                                   int[] endOut) {
        return composable == null ? -1
                : composable.emitToBytesStrictAndGetEnd(json, offset, length, out,
                        previousOutput, options, session, requireTerminator, endOut);
    }

    OnDemandPlan.Session newByteSession() {
        return composable == null ? null : composable.newByteSession();
    }

    List<JqValue> emitValues(byte[] json, int offset, int length, int limit) {
        return composable == null ? null : composable.emitValues(json, offset, length, limit);
    }

    private static BytePathPlan compileLegacy(JqExpr ast) {
        // 1. Try plain field/index chain: .user, .a.b[0].c
        StepList chain = new StepList();
        if (extractChain(ast, chain) && !chain.isEmpty()) {
            return new BytePathPlan(Kind.CHAIN, chain.toFields(), chain.toIndices(),
                    null, null, null, null);
        }

        // 1b. Zero-arg and single-literal builtins over a chain (or the root).
        BytePathPlan length = tryCompileBuiltinTail(ast, "length", Kind.LENGTH);
        if (length != null) return length;
        BytePathPlan keys = tryCompileBuiltinTail(ast, "keys", Kind.KEYS);
        if (keys != null) return keys;
        BytePathPlan keysUnsorted = tryCompileBuiltinTail(ast, "keys_unsorted", Kind.KEYS_UNSORTED);
        if (keysUnsorted != null) return keysUnsorted;
        BytePathPlan type = tryCompileBuiltinTail(ast, "type", Kind.TYPE);
        if (type != null) return type;
        BytePathPlan has = tryCompileHas(ast);
        if (has != null) return has;

        // 1c. Streaming array reductions: add/min/max over an array or collect,
        //     and length over a filtered collect ([... | select(...)] | length).
        BytePathPlan reduce = tryCompileCollectReduce(ast);
        if (reduce != null) return reduce;

        // 2. Try collect shapes: [.prefix[] | ...] and (<prefix> |)? map(...)
        if (ast instanceof JqExpr.ArrayConstructExpr arr && arr.body() != null) {
            BytePathPlan collect = compileArrayBody(arr.body());
            if (collect != null) return collect;
        }
        BytePathPlan mapped = tryCompileMap(ast);
        if (mapped != null) return mapped;

        // 3. Try flat object projection: {a, b} or .prefix | {a, b}
        return tryCompileObjectConstruct(ast);
    }

    private static BytePathPlan compileArrayBody(JqExpr body) {
        BytePathPlan collectSelect = tryCompileCollectSelect(body);
        if (collectSelect != null) return collectSelect;
        BytePathPlan collectObject = tryCompileCollectObject(body);
        if (collectObject != null) return collectObject;
        return tryCompileCollectField(body);
    }

    private static boolean extractChainStages(List<JqExpr> stages, int count, StepList out) {
        for (int i = 0; i < count; i++) {
            JqExpr stage = stages.get(i);
            if (stage instanceof JqExpr.IdentityExpr) continue;
            if (!extractChain(stage, out)) return false;
        }
        return true;
    }

    /**
     * Detect {@code <chain> | <builtin>} or bare {@code <builtin>} for a
     * zero-argument builtin: the prefix is a plain field/index chain
     * (empty for the root document). Scalars at the target fall back so
     * the VM applies the exact jq semantics (numbers take absolute
     * value; booleans error; null has no keys).
     */
    private static BytePathPlan tryCompileBuiltinTail(JqExpr ast, String builtin, Kind kind) {
        List<JqExpr> stages = new ArrayList<>();
        flattenPipe(ast, stages);
        if (stages.isEmpty()) return null;
        if (!(stages.getLast() instanceof JqExpr.FuncCallExpr call)
                || !call.name().equals(builtin) || !call.args().isEmpty()) {
            return null;
        }
        StepList prefix = new StepList();
        if (!extractChainStages(stages, stages.size() - 1, prefix)) return null;
        return new BytePathPlan(kind,
                prefix.isEmpty() ? EMPTY_FIELDS : prefix.toFields(),
                prefix.isEmpty() ? EMPTY_INDICES : prefix.toIndices(),
                null, null, null, null);
    }

    /**
     * Detect {@code <chain> | has(<lit>)} or bare {@code has(<lit>)} where
     * {@code <lit>} is a clean string key or non-negative integer index.
     * Negative indices, floats, non-literal arguments, and escapable key
     * strings decline so the VM path runs unchanged.
     */
    private static BytePathPlan tryCompileHas(JqExpr ast) {
        List<JqExpr> stages = new ArrayList<>();
        flattenPipe(ast, stages);
        if (stages.isEmpty()) return null;
        if (!(stages.getLast() instanceof JqExpr.FuncCallExpr call)
                || !call.name().equals("has") || call.args().size() != 1) {
            return null;
        }
        if (!(call.args().getFirst() instanceof JqExpr.LiteralExpr lit)) {
            return null;
        }
        byte[] targetKey = null;
        int targetIndex = -1;
        JqValue arg = lit.value();
        if (arg instanceof JqString s) {
            targetKey = JqValues.cleanUtf8Key(s.stringValue());
            if (targetKey == null) return null;
        } else if (arg instanceof JqNumber n && n.isLongBacked()) {
            long l = n.longValue();
            if (l < 0 || l > Integer.MAX_VALUE) return null;
            targetIndex = (int) l;
        } else {
            return null;
        }
        StepList prefix = new StepList();
        if (!extractChainStages(stages, stages.size() - 1, prefix)) return null;
        return new BytePathPlan(Kind.HAS,
                prefix.isEmpty() ? EMPTY_FIELDS : prefix.toFields(),
                prefix.isEmpty() ? EMPTY_INDICES : prefix.toIndices(),
                new byte[][]{targetKey}, new int[]{targetIndex}, null, null);
    }

    /**
     * Detect {@code (<chain> |)? map(<body>)} and compile it into the same
     * {@code COLLECT_SELECT} / {@code COLLECT_OBJECT} / {@code COLLECT_FIELD}
     * plan as {@code [<chain>[] | <body>]}. Non-array inputs decline in the
     * executors so the VM throws the exact {@code map requires array input}
     * error.
     */
    private static BytePathPlan tryCompileMap(JqExpr ast) {
        List<JqExpr> stages = new ArrayList<>();
        flattenPipe(ast, stages);
        return compileMapStages(stages, stages.size());
    }

    private static BytePathPlan compileMapStages(List<JqExpr> stages, int count) {
        if (count == 0) return null;
        if (!(stages.get(count - 1) instanceof JqExpr.FuncCallExpr call)
                || !call.name().equals("map") || call.args().size() != 1) {
            return null;
        }
        StepList prefix = new StepList();
        if (!extractChainStages(stages, count - 1, prefix)) return null;
        return compileCollectTarget(prefix, call.args().getFirst());
    }

    private static BytePathPlan compileCollectTarget(StepList prefix, JqExpr elemExpr) {
        List<JqExpr> bodyStages = new ArrayList<>();
        flattenPipe(elemExpr, bodyStages);
        if (bodyStages.isEmpty()) return null;

        byte[][] pFields = prefix.isEmpty() ? EMPTY_FIELDS : prefix.toFields();
        int[] pIndices = prefix.isEmpty() ? EMPTY_INDICES : prefix.toIndices();

        // 1. select(<pred>) [| <tail>]
        if (bodyStages.getFirst() instanceof JqExpr.FuncCallExpr sel
                && sel.name().equals("select") && sel.args().size() == 1) {
            return compileSelectTail(pFields, pIndices, sel.args().getFirst(), bodyStages, 1);
        }

        // 2. Flat object projection: map({a, b})
        if (bodyStages.size() == 1 && bodyStages.getFirst() instanceof JqExpr.ObjectConstructExpr) {
            BytePathPlan proj = tryCompileObjectConstruct(bodyStages.getFirst());
            if (proj == null || proj.kind != Kind.OBJECT_CONSTRUCT) return null;
            return new BytePathPlan(Kind.COLLECT_OBJECT, pFields, pIndices,
                    null, null, proj.outKeys, proj.srcFields);
        }

        // 3. Field/index chain: map(.a.b)
        StepList tail = new StepList();
        if (extractChainStages(bodyStages, bodyStages.size(), tail) && !tail.isEmpty()) {
            return new BytePathPlan(Kind.COLLECT_FIELD, pFields, pIndices,
                    tail.toFields(), tail.toIndices(), null, null);
        }
        return null;
    }

    /**
     * Detect streaming array reductions without building an intermediate
     * {@code JqArray}:
     * <ul>
     *   <li>{@code (<chain> |)? (add|min|max)}</li>
     *   <li>{@code [<chain>[] | <tail>] | (add|min|max)}</li>
     *   <li>{@code (<chain> |)? map(<tail>) | (add|min|max)}</li>
     *   <li>{@code [<chain>[] | select(<pred>) (| <tail>)?] | (add|min|max)}</li>
     *   <li>{@code (<chain> |)? map(select(<pred>) (| <tail>)?) | (add|min|max)}</li>
     *   <li>{@code [<chain>[] | select(<pred>)] | length} and
     *       {@code (<chain> |)? map(select(<pred>)) | length}</li>
     * </ul>
     */
    private static BytePathPlan tryCompileCollectReduce(JqExpr ast) {
        List<JqExpr> stages = new ArrayList<>();
        flattenPipe(ast, stages);
        if (stages.isEmpty()) return null;
        if (!(stages.getLast() instanceof JqExpr.FuncCallExpr call) || !call.args().isEmpty()) {
            return null;
        }
        int reduceOp = switch (call.name()) {
            case "add" -> REDUCE_ADD;
            case "min" -> REDUCE_MIN;
            case "max" -> REDUCE_MAX;
            case "length" -> REDUCE_COUNT;
            default -> REDUCE_NONE;
        };
        if (reduceOp == REDUCE_NONE) return null;

        int leftCount = stages.size() - 1;
        // 1. Bare or plain-chain prefix: add/min/max over the target array directly.
        //    (Plain-chain | length is already handled by Kind.LENGTH.)
        if (reduceOp != REDUCE_COUNT) {
            StepList prefix = new StepList();
            if (extractChainStages(stages, leftCount, prefix)) {
                return new BytePathPlan(Kind.COLLECT_REDUCE,
                        prefix.isEmpty() ? EMPTY_FIELDS : prefix.toFields(),
                        prefix.isEmpty() ? EMPTY_INDICES : prefix.toIndices(),
                        null, null, null, null,
                        EMPTY_FIELDS, EMPTY_INDICES, OP_NONE, null, null, reduceOp);
            }
        }

        // 2. Left side is a single ArrayConstructExpr or a (<chain> |)? map(...) pipeline.
        BytePathPlan inner = null;
        if (leftCount == 1 && stages.getFirst() instanceof JqExpr.ArrayConstructExpr arr && arr.body() != null) {
            inner = compileArrayBody(arr.body());
        } else if (leftCount >= 1) {
            inner = compileMapStages(stages, leftCount);
        }
        if (inner == null) return null;

        if (reduceOp == REDUCE_COUNT) {
            // Only filtered collections without projection/tail can count without
            // materializing or risking tail-indexing errors on scalar elements.
            if (inner.kind == Kind.COLLECT_SELECT && inner.tailFields == null && inner.outKeys == null) {
                return new BytePathPlan(Kind.COLLECT_REDUCE,
                        inner.fields, inner.indices,
                        null, null, null, null,
                        inner.predFields, inner.predIndices, inner.predOp,
                        inner.predConst, inner.predStringBytes, REDUCE_COUNT);
            }
            return null;
        }

        if (inner.kind == Kind.COLLECT_FIELD) {
            return new BytePathPlan(Kind.COLLECT_REDUCE,
                    inner.fields, inner.indices,
                    inner.tailFields, inner.tailIndices, null, null,
                    EMPTY_FIELDS, EMPTY_INDICES, OP_NONE, null, null, reduceOp);
        }
        if (inner.kind == Kind.COLLECT_SELECT && inner.outKeys == null) {
            return new BytePathPlan(Kind.COLLECT_REDUCE,
                    inner.fields, inner.indices,
                    inner.tailFields, inner.tailIndices, null, null,
                    inner.predFields, inner.predIndices, inner.predOp,
                    inner.predConst, inner.predStringBytes, reduceOp);
        }
        return null;
    }

    /**
     * Detect the filtered-collection shape:
     * {@code [.prefix[] | select(<pred>) | <tail>]} where {@code <pred>} is
     * either a comparison against a scalar literal (on either side), a
     * truthiness chain ({@code .active}, {@code .a.b}, {@code .}), or a
     * negated truthiness chain ({@code .active | not}, {@code not}), and
     * {@code <tail>} is absent (identity), a field/index chain, or a flat
     * object projection.
     */
    private static BytePathPlan tryCompileCollectSelect(JqExpr body) {
        // Explicit pipes '|' are right-associative while dot-chains '.a.b'
        // are left-associative, so flatten PipeExpr in-order into stages:
        //   stages[0]   = IterateExpr(prefix)
        //   stages[1]   = select(<predicate>)
        //   stages[2..] = optional tail (empty, flat {a, b}, or field/index chain)
        List<JqExpr> stages = new ArrayList<>();
        flattenPipe(body, stages);
        if (stages.size() < 2 || !(stages.getFirst() instanceof JqExpr.IterateExpr iter)) {
            return null;
        }
        if (!(stages.get(1) instanceof JqExpr.FuncCallExpr sel)
                || !sel.name().equals("select") || sel.args().size() != 1) {
            return null;
        }

        StepList prefix = new StepList();
        if (iter.expr() != null && !(iter.expr() instanceof JqExpr.IdentityExpr)) {
            if (!extractChain(iter.expr(), prefix)) return null;
        }
        return compileSelectTail(
                prefix.isEmpty() ? EMPTY_FIELDS : prefix.toFields(),
                prefix.isEmpty() ? EMPTY_INDICES : prefix.toIndices(),
                sel.args().getFirst(), stages, 2);
    }

    private static BytePathPlan compileSelectTail(byte[][] pFields, int[] pIndices,
                                                  JqExpr predArg, List<JqExpr> stages, int tailStart) {
        StepList predSteps = new StepList();
        JqValue predConst = null;
        int predOp;

        if (predArg instanceof JqExpr.ComparisonExpr cmp) {
            // Normalize comparison so the element chain is on the left and the constant on the right.
            JqExpr predExpr;
            JqValue rightConst = extractLiteralConstant(cmp.right());
            JqValue leftConst = extractLiteralConstant(cmp.left());
            if (rightConst != null && leftConst == null) {
                predExpr = cmp.left();
                predConst = rightConst;
                predOp = encodeOp(cmp.op(), false);
            } else if (leftConst != null && rightConst == null) {
                predExpr = cmp.right();
                predConst = leftConst;
                predOp = encodeOp(cmp.op(), true);
            } else {
                return null; // both literals or neither is a literal
            }
            if (!(predExpr instanceof JqExpr.IdentityExpr)) {
                if (!extractChain(predExpr, predSteps)) return null;
            }
        } else if (predArg instanceof JqExpr.NotExpr notExpr) {
            predOp = OP_FALSY;
            if (!(notExpr.expr() instanceof JqExpr.IdentityExpr)) {
                if (!extractChain(notExpr.expr(), predSteps)) return null;
            }
        } else {
            // Truthiness or negated truthiness: .flag, .a.b, ., .flag | not, not
            List<JqExpr> predStages = new ArrayList<>();
            flattenPipe(predArg, predStages);
            if (predStages.isEmpty()) return null;
            int chainCount = predStages.size();
            if (predStages.getLast() instanceof JqExpr.FuncCallExpr fc
                    && fc.name().equals("not") && fc.args().isEmpty()) {
                predOp = OP_FALSY;
                chainCount--;
            } else {
                predOp = OP_TRUTHY;
            }
            if (!extractChainStages(predStages, chainCount, predSteps)) return null;
        }

        byte[][] tailFields = null;
        int[] tailIndices = null;
        String[] outKeys = null;
        byte[][] srcFields = null;
        int tailCount = stages.size() - tailStart;
        if (tailCount == 1 && stages.get(tailStart) instanceof JqExpr.ObjectConstructExpr) {
            BytePathPlan proj = tryCompileObjectConstruct(stages.get(tailStart));
            if (proj == null || proj.kind != Kind.OBJECT_CONSTRUCT) return null;
            outKeys = proj.outKeys;
            srcFields = proj.srcFields;
        } else if (tailCount > 0) {
            StepList tail = new StepList();
            for (int i = tailStart; i < stages.size(); i++) {
                if (!extractChain(stages.get(i), tail)) return null;
            }
            if (!tail.isEmpty()) {
                tailFields = tail.toFields();
                tailIndices = tail.toIndices();
            }
        }

        byte[] predStringBytes = null;
        if ((predOp == OP_EQ || predOp == OP_NEQ) && predConst instanceof JqString s) {
            predStringBytes = JqValues.cleanUtf8Key(s.stringValue());
        }

        return new BytePathPlan(Kind.COLLECT_SELECT,
                pFields, pIndices,
                tailFields, tailIndices, outKeys, srcFields,
                predSteps.isEmpty() ? EMPTY_FIELDS : predSteps.toFields(),
                predSteps.isEmpty() ? EMPTY_INDICES : predSteps.toIndices(),
                predOp, predConst, predStringBytes);
    }

    private static void flattenPipe(JqExpr expr, List<JqExpr> out) {
        if (expr instanceof JqExpr.PipeExpr p) {
            flattenPipe(p.left(), out);
            flattenPipe(p.right(), out);
        } else {
            out.add(expr);
        }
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
            case EQ -> OP_EQ;
            case NEQ -> OP_NEQ;
            case LT -> flipped ? OP_GT : OP_LT;
            case LE -> flipped ? OP_GE : OP_LE;
            case GT -> flipped ? OP_LT : OP_GT;
            case GE -> flipped ? OP_LE : OP_GE;
        };
    }

    /**
     * Detect the collect-object shape {@code [.prefix[] | {a, b}]}: an
     * iteration over a field/index chain whose single tail part is a flat
     * object projection of single-field lookups. The projection compiles
     * through the same entry as {@code OBJECT_CONSTRUCT} (empty prefix —
     * it applies per element); per-element output objects share the
     * projection's output keys.
     */
    private static BytePathPlan tryCompileCollectObject(JqExpr body) {
        List<JqExpr> rightParts = new ArrayList<>();
        JqExpr cur = body;
        while (cur instanceof JqExpr.PipeExpr p) {
            rightParts.add(p.right());
            cur = p.left();
        }
        if (!(cur instanceof JqExpr.IterateExpr iter)
                || rightParts.size() != 1
                || !(rightParts.get(0) instanceof JqExpr.ObjectConstructExpr)) {
            return null;
        }
        StepList prefix = new StepList();
        if (iter.expr() != null && !(iter.expr() instanceof JqExpr.IdentityExpr)) {
            if (!extractChain(iter.expr(), prefix)) return null;
        }
        BytePathPlan projection = tryCompileObjectConstruct(rightParts.get(0));
        if (projection == null || projection.kind != Kind.OBJECT_CONSTRUCT) return null;
        return new BytePathPlan(Kind.COLLECT_OBJECT,
                prefix.isEmpty() ? EMPTY_FIELDS : prefix.toFields(),
                prefix.isEmpty() ? EMPTY_INDICES : prefix.toIndices(),
                null, null, projection.outKeys, projection.srcFields);
    }

    private static BytePathPlan tryCompileCollectField(JqExpr body) {        // Walk left-associative PipeExpr chain to locate the single IterateExpr:
        //   PipeExpr(PipeExpr(IterateExpr(prefix), step1), step2)
        // Also handle IndexExpr(IterateExpr(prefix), LiteralExpr(JqString))
        List<JqExpr> rightParts = new ArrayList<>();
        JqExpr cur = body;
        while (cur instanceof JqExpr.PipeExpr p) {
            rightParts.add(p.right());
            cur = p.left();
        }
        // Unwrap trailing IndexExpr(base, string/int) wrapping IterateExpr
        while (cur instanceof JqExpr.IndexExpr idx && !idx.optional() && idx.expr() != null) {
            rightParts.add(new JqExpr.IndexExpr(new JqExpr.IdentityExpr(), idx.index(), idx.location()));
            cur = idx.expr();
        }
        if (!(cur instanceof JqExpr.IterateExpr iter)) {
            return null;
        }
        if (rightParts.isEmpty()) {
            return null;
        }

        StepList prefix = new StepList();
        if (iter.expr() != null && !(iter.expr() instanceof JqExpr.IdentityExpr)) {
            if (!extractChain(iter.expr(), prefix)) return null;
        }

        StepList tail = new StepList();
        for (int i = rightParts.size() - 1; i >= 0; i--) {
            if (!extractChain(rightParts.get(i), tail)) return null;
        }
        if (tail.isEmpty()) return null;

        return new BytePathPlan(Kind.COLLECT_FIELD,
                prefix.isEmpty() ? EMPTY_FIELDS : prefix.toFields(),
                prefix.isEmpty() ? EMPTY_INDICES : prefix.toIndices(),
                tail.toFields(), tail.toIndices(), null, null);
    }

    private static BytePathPlan tryCompileObjectConstruct(JqExpr ast) {
        JqExpr prefixExpr = null;
        JqExpr objExpr = ast;
        if (ast instanceof JqExpr.PipeExpr pipe && pipe.right() instanceof JqExpr.ObjectConstructExpr) {
            prefixExpr = pipe.left();
            objExpr = pipe.right();
        }
        if (!(objExpr instanceof JqExpr.ObjectConstructExpr obj) || obj.entries().isEmpty()) {
            return null;
        }

        StepList prefix = new StepList();
        if (prefixExpr != null && !(prefixExpr instanceof JqExpr.IdentityExpr)) {
            if (!extractChain(prefixExpr, prefix)) return null;
        }

        int n = obj.entries().size();
        String[] outKeys = new String[n];
        byte[][] srcFields = new byte[n][];
        var seenOut = new HashSet<String>(n * 2);
        for (int i = 0; i < n; i++) {
            var entry = obj.entries().get(i);
            if (!(entry.key() instanceof JqExpr.LiteralExpr keyLit && keyLit.value() instanceof JqString keyStr)) {
                return null;
            }
            String outKey = JqValues.internFieldName(keyStr.stringValue());
            if (!seenOut.add(outKey)) {
                return null; // duplicate output key: fall back to full VM semantics
            }
            String srcField = extractSingleFieldName(entry.value());
            if (srcField == null) return null;
            byte[] srcBytes = JqValues.cleanUtf8Key(srcField);
            if (srcBytes == null) return null;
            outKeys[i] = outKey;
            srcFields[i] = srcBytes;
        }

        return new BytePathPlan(Kind.OBJECT_CONSTRUCT,
                prefix.isEmpty() ? EMPTY_FIELDS : prefix.toFields(),
                prefix.isEmpty() ? EMPTY_INDICES : prefix.toIndices(),
                null, null, outKeys, srcFields);
    }

    private static String extractSingleFieldName(JqExpr expr) {
        if (expr instanceof JqExpr.DotFieldExpr df) {
            return df.field();
        }
        if (expr instanceof JqExpr.IndexExpr idx
                && !idx.optional()
                && (idx.expr() == null || idx.expr() instanceof JqExpr.IdentityExpr)
                && idx.index() instanceof JqExpr.LiteralExpr lit
                && lit.value() instanceof JqString s) {
            return s.stringValue();
        }
        return null;
    }

    private static boolean extractChain(JqExpr expr, StepList out) {
        if (expr instanceof JqExpr.IdentityExpr) {
            return true;
        }
        if (expr instanceof JqExpr.DotFieldExpr df) {
            byte[] clean = JqValues.cleanUtf8Key(df.field());
            if (clean == null) return false;
            out.addField(clean);
            return true;
        }
        if (expr instanceof JqExpr.PipeExpr pipe) {
            return extractChain(pipe.left(), out) && extractChain(pipe.right(), out);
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
                    out.addField(clean);
                    return true;
                }
                if (v instanceof JqNumber num && num.isLongBacked()) {
                    long l = num.longValue();
                    if (l >= 0 && l <= Integer.MAX_VALUE) {
                        out.addIndex((int) l);
                        return true;
                    }
                }
            }
            return false;
        }
        return false;
    }

    private static final class StepList {
        private final List<byte[]> fields = new ArrayList<>();
        private final List<Integer> indices = new ArrayList<>();

        void addField(byte[] field) {
            fields.add(field);
            indices.add(-1);
        }

        void addIndex(int index) {
            fields.add(null);
            indices.add(index);
        }

        boolean isEmpty() {
            return fields.isEmpty();
        }

        byte[][] toFields() {
            return fields.toArray(new byte[0][]);
        }

        int[] toIndices() {
            int[] arr = new int[indices.size()];
            for (int i = 0; i < arr.length; i++) arr[i] = indices.get(i);
            return arr;
        }
    }
}
