package io.hyperfoil.tools.jjq.value;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * Immutable, zero-object-per-node parsed JSON document backed by a flat
 * primitive {@code long[]} tape over the original UTF-8 {@code byte[]} buffer.
 *
 * <p>Designed for multi-query workloads where a caller parses a document once
 * and executes multiple {@link io.hyperfoil.tools.jjq.JqProgram#apply(JqDocument)}
 * queries against it. Compared to an eager {@link JqValue} tree:</p>
 * <ul>
 *   <li><b>Zero per-node Java objects</b> during parsing (one {@code long[]}
 *       instead of hundreds of thousands of {@code JqString}/{@code JqNumber}/
 *       {@code JqObject} instances and GC reference write barriers)</li>
 *   <li><b>O(1) subtree skip and container size</b> encoded directly in each
 *       container's tape word</li>
 *   <li><b>Deferred numbers and strings</b> — only matched query targets are
 *       materialized into {@link JqValue} instances</li>
 * </ul>
 *
 * <p><b>Buffer ownership</b>: {@code JqDocument} retains a zero-copy reference
 * to the caller's {@code byte[]} (matching {@link JqValues#parse(byte[])}'s
 * deferred-string contract). Callers must not mutate the array after parsing.</p>
 *
 * <p>Thread-safe: all internal arrays are effectively immutable after
 * construction.</p>
 */
public final class JqDocument {

    // Top 4 bits of each tape word hold the tag (0..15).
    // All tags >= TAG_OBJECT store their exclusive skip target in the lower 30 bits
    // so skip(tape, idx) is a single branchless/one-branch formula.
    static final int TAG_NULL = 0;
    static final int TAG_FALSE = 1;
    static final int TAG_TRUE = 2;
    static final int TAG_STRING_CLEAN = 3;     // (start << 29) | len  (len < 512 MB)
    static final int TAG_STRING_ESC_CANON = 4; // (start << 29) | len  (canonical escapes, valid UTF-8, no < 0x20: verbatim copyable)
    static final int TAG_NUMBER_CANON = 5;     // (start << 29) | len  (canonical number, verbatim copyable)
    static final int TAG_NUMBER = 6;           // (start << 29) | len  (non-canonical/special deferred number)
    static final int TAG_STRING_ESC = 7;       // (start << 29) | len  (non-canonical escaped string, must decode & re-escape)
    static final int TAG_OBJECT = 8;           // (entryCount << 30) | endIdx
    static final int TAG_ARRAY = 9;            // (elemCount << 30) | endIdx
    static final int TAG_SKIP = 10;            // nextIdx (superseded KEEP_LAST key+value)
    static final int TAG_REDIRECT = 11;        // (targetValIdx << 30) | origEndIdx (KEEP_LAST)
    static final int TAG_LONG_RANGE = 12;      // (subTag << 30) | (idx + 2); tape[idx+1] = (start<<32)|len

    static final long MASK_30 = (1L << 30) - 1;
    static final long MASK_29 = (1L << 29) - 1;
    static final long MASK_31 = (1L << 31) - 1;
    static final long MASK_32 = 0xFFFF_FFFFL;
    static final int MASK_29_INT = (1 << 29) - 1;
    static final int MASK_31_INT = Integer.MAX_VALUE;
    private static final VarHandle LONG_NATIVE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.nativeOrder());
    private static final boolean IS_LITTLE_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
    private static final long COLON_NULL_LE = 0x0000_006C_6C75_6E3AL;  // ":null\0\0\0"
    private static final long COLON_TRUE_LE = 0x0000_0065_7572_743AL;  // ":true\0\0\0"
    private static final long COLON_FALSE_LE = 0x0000_6573_6C61_663AL; // ":false\0\0"
    /** Branchless lookup for TAG_NULL (0), TAG_FALSE (1), TAG_TRUE (2) in appendShortScalarFields. */
    private static final long[] COLON_LITERAL_WORDS = {COLON_NULL_LE, COLON_FALSE_LE, COLON_TRUE_LE};
    private static final byte[] COLON_LITERAL_LENS = {5, 6, 5};

    static final byte KEYS_UNKNOWN = 0;
    static final byte KEYS_CLEAN = 1;
    static final byte KEYS_UNCLEAN = 2;

    final byte[] data;
    final int sourceOffset;
    final int sourceLength;
    final long[] tape;
    final int size;
    final boolean loneReplace;
    final boolean uniqueKeys;
    final int valueStart;
    final int valueEnd;
    final boolean compactLayout;
    final boolean canonicalRaw;
    final boolean keysAscii;
    final int[] dirtyTokens; // sorted packed (tapeIdx << 1) | (isKey ? 1 : 0), or null
    final int dirtyCount;
    // Whether every TAG_STRING_CLEAN object key is free of raw < 0x20 and invalid
    // UTF-8: proven in a single pass during TapeParser (non-compact docs, issue #332)
    // and VectorTapeParseKernel; compact docs verify lazily via autovectorized
    // isAllPrintableAscii() / verifyKeysInRange() so compact parse-only pays 0%.
    byte cleanKeysState;

    JqDocument(byte[] data, int sourceOffset, int sourceLength,
               long[] tape, int size, boolean loneReplace, boolean uniqueKeys,
               int valueStart, int valueEnd, boolean compactLayout,
               int[] dirtyTokens, int dirtyCount, byte cleanKeysState,
               boolean allCanonical, boolean keysAscii) {
        this.data = data;
        this.sourceOffset = sourceOffset;
        this.sourceLength = sourceLength;
        this.tape = tape;
        this.size = size;
        this.loneReplace = loneReplace;
        this.uniqueKeys = uniqueKeys;
        this.valueStart = valueStart;
        this.valueEnd = valueEnd;
        this.compactLayout = compactLayout && valueEnd >= valueStart;
        this.canonicalRaw = allCanonical && valueEnd > valueStart;
        this.keysAscii = keysAscii;
        this.dirtyTokens = this.compactLayout && dirtyCount > 0 ? dirtyTokens : null;
        this.dirtyCount = this.compactLayout ? dirtyCount : 0;
        this.cleanKeysState = cleanKeysState;
    }

    /**
     * True when {@code data[valueStart .. valueEnd)} is already strict-valid
     * UTF-8 with canonical {@code jjq} tokens (only outside-string whitespace
     * may differ), so raw SIMD whitespace minification produces output
     * byte-identical to walking the tape.
     */
    boolean canMinifyRoot() {
        return canonicalRaw && !compactLayout;
    }

    /**
     * Confirm once that no {@code TAG_STRING_CLEAN} object key contains raw
     * control bytes ({@code < 0x20}) or invalid UTF-8. Fast-pathed via
     * {@link #isAllPrintableAscii} before falling back to {@link #verifyKeysInRange}.
     */
    boolean canUseCompactFastPath() {
        if (!compactLayout) return false;
        byte state = cleanKeysState;
        if (state == KEYS_CLEAN) return true;
        if (state == KEYS_UNCLEAN) return false;
        boolean ok = isAllPrintableAscii(data, valueStart, valueEnd) || verifyKeysInRange(0);
        cleanKeysState = ok ? KEYS_CLEAN : KEYS_UNCLEAN;
        return ok;
    }

    /**
     * Clean-key check for {@link #appendTapeToBytes} (issues #330, #332):
     * non-compact documents with whitespace already resolve {@link #cleanKeysState}
     * during {@link TapeParser} in a single pass (returning immediately with zero
     * second scan); rare fallback cases (e.g. {@code markDirty} overflow without
     * whitespace) still resolve lazily via {@link #isAllPrintableAscii}.
     */
    boolean ensureCleanKeysForTapeWalk(int idx) {
        byte state = cleanKeysState;
        if (state == KEYS_CLEAN) return true;
        if (state == KEYS_UNCLEAN) return false;
        if (idx != 0 && (skip(tape, idx) - idx) < (size >>> 2)) {
            return false;
        }
        if (valueEnd >= valueStart && isAllPrintableAscii(data, valueStart, valueEnd)) {
            cleanKeysState = KEYS_CLEAN;
            return true;
        }
        if (!compactLayout) {
            cleanKeysState = KEYS_UNCLEAN;
        }
        return false;
    }

    /**
     * Fast printable-ASCII ({@code 0x20..0x7F}) scan over {@code d[start..end)}.
     * Uses a 64-byte scalar head for immediate rejection of pretty-printed JSON
     * ({@code \n}/{@code \t} at byte 1) followed by a 32-byte unrolled SWAR loop
     * with hoisted bounds proof (~30 GB/s consistently across JDK 22–27, #344).
     */
    static boolean isAllPrintableAscii(byte[] d, int start, int end) {
        int p = start;
        int headEnd = end - p > 64 ? p + 64 : end;
        while (p < headEnd) {
            if (d[p++] < 0x20) return false;
        }
        if (end - p >= 32) {
            Objects.checkFromToIndex(p, end, d.length);
            int limit = end - 32;
            while (p <= limit) {
                long w0 = SwarUtil.loadLong(d, p);
                long w1 = SwarUtil.loadLong(d, p + 8);
                long w2 = SwarUtil.loadLong(d, p + 16);
                long w3 = SwarUtil.loadLong(d, p + 24);
                long hit = ((w0 | (w0 - 0x2020_2020_2020_2020L))
                          | (w1 | (w1 - 0x2020_2020_2020_2020L)))
                         | ((w2 | (w2 - 0x2020_2020_2020_2020L))
                          | (w3 | (w3 - 0x2020_2020_2020_2020L)));
                if ((hit & 0x8080_8080_8080_8080L) != 0) return false;
                p += 32;
            }
        }
        int limit8 = end - 8;
        while (p <= limit8) {
            long w = SwarUtil.loadLong(d, p);
            if (((w | (w - 0x2020_2020_2020_2020L)) & 0x8080_8080_8080_8080L) != 0) return false;
            p += 8;
        }
        while (p < end) {
            if (d[p++] < 0x20) return false;
        }
        return true;
    }

    private boolean verifyKeysInRange(int idx) {
        long w = tape[idx];
        int tag = (int) (w >>> 60);
        if (tag == TAG_OBJECT) {
            int endIdx = (int) (w & MASK_30);
            int i = idx + 1;
            while (i < endIdx) {
                long kw = tape[i];
                int kTag = (int) (kw >>> 60);
                int start, len;
                if (kTag == TAG_LONG_RANGE) {
                    kTag = (int) ((kw >>> 30) & MASK_30);
                    start = (int) (tape[i + 1] >>> 32);
                    len = (int) (tape[i + 1] & MASK_32);
                } else {
                    start = (int) ((kw >>> 29) & MASK_31);
                    len = (int) (kw & MASK_29);
                }
                if (kTag == TAG_STRING_CLEAN && !isCleanCopyableKey(start, len)) {
                    return false;
                }
                int valIdx = skip(tape, i);
                int vTag = (int) (tape[valIdx] >>> 60);
                if (vTag == TAG_OBJECT || vTag == TAG_ARRAY) {
                    if (!verifyKeysInRange(valIdx)) return false;
                }
                i = skip(tape, valIdx);
            }
            return true;
        }
        if (tag == TAG_ARRAY) {
            int endIdx = (int) (w & MASK_30);
            int i = idx + 1;
            while (i < endIdx) {
                int eTag = (int) (tape[i] >>> 60);
                if (eTag == TAG_OBJECT || eTag == TAG_ARRAY) {
                    if (!verifyKeysInRange(i)) return false;
                }
                i = skip(tape, i);
            }
        }
        return true;
    }

    /** Root JSON value type in O(1) without materializing any value. */
    public JqValue.Type type() {
        return typeAt(0);
    }

    /** Number of tape words occupied by this document. */
    public int nodeCount() {
        return size;
    }

    /** Original UTF-8 source slice length in bytes (for cache weighing). */
    public int sourceByteLength() {
        return sourceLength;
    }

    /**
     * Materialize the full document eagerly as a {@link JqValue} tree.
     * Container sizes are known from the tape, so arrays and objects allocate
     * exact-sized backing arrays once; strings remain deferred over the source
     * bytes. For query execution that only needs touched subtrees, use
     * {@link #toLazyJqValue()} (used by
     * {@link io.hyperfoil.tools.jjq.JqProgram#apply(JqDocument)}).
     */
    public JqValue toJqValue() {
        var reader = new JqValues.JsonByteReader(data, sourceOffset, sourceOffset + sourceLength);
        JqValue root = materialize(reader, 0);
        if (root instanceof JqObject obj && obj != JqObject.EMPTY) {
            obj.setSourceLengthBytes(sourceLength);
        } else if (root instanceof JqArray arr && arr != JqArray.EMPTY) {
            arr.setSourceLengthBytes(sourceLength);
        }
        return root;
    }

    /** Serialize this document to compact JSON text without building a {@link JqValue} tree. */
    public String toJsonString() {
        if (canUseCompactFastPath() && dirtyCount == 0) {
            return new String(data, valueStart, valueEnd - valueStart, StandardCharsets.UTF_8);
        }
        if (canMinifyRoot()) {
            return JsonMinifier.minifyToString(data, valueStart, valueEnd - valueStart);
        }
        return new String(toJsonBytes(), StandardCharsets.UTF_8);
    }

    /**
     * Append compact UTF-8 JSON for this document directly into {@code out}
     * without building a {@link JqValue} tree or intermediate {@code byte[]}.
     */
    public void appendToBytes(ByteOutput out) {
        Objects.requireNonNull(out, "out");
        if (canUseCompactFastPath()) {
            if (dirtyCount == 0) {
                out.writeBytes(data, valueStart, valueEnd - valueStart);
                return;
            }
            appendCompactPatched(out, valueStart, valueEnd, 0, dirtyCount);
            return;
        }
        if (canMinifyRoot()) {
            JsonMinifier.minifyInto(data, valueStart, valueEnd - valueStart, out);
            return;
        }
        var reader = new JqValues.JsonByteReader(data, sourceOffset, sourceOffset + sourceLength);
        appendTapeToBytes(out, reader, 0, ensureCleanKeysForTapeWalk(0));
    }

    /**
     * Serialize this document directly to compact UTF-8 JSON bytes by copying
     * verbatim compact slices, stripping outside-string whitespace via SIMD
     * minification for canonical pretty-printed/spaced sources, or walking the
     * tape — no {@link JqObject}/{@link JqArray} or {@link JqString} tree is
     * allocated. Output is byte-identical to
     * {@link JqValues#serializeToBytes(JqValue) JqValues.serializeToBytes(toJqValue())}.
     */
    public byte[] toJsonBytes() {
        if (canUseCompactFastPath()) {
            if (dirtyCount == 0) {
                return Arrays.copyOfRange(data, valueStart, valueEnd);
            }
            ByteOutput out = ByteOutput.forExactSize(Math.max(32, valueEnd - valueStart));
            appendCompactPatched(out, valueStart, valueEnd, 0, dirtyCount);
            return out.toByteArray();
        }
        if (canMinifyRoot()) {
            return JsonMinifier.minifyToBytes(data, valueStart, valueEnd - valueStart);
        }
        ByteOutput out = ByteOutput.forExactSize(Math.max(32, sourceLength));
        var reader = new JqValues.JsonByteReader(data, sourceOffset, sourceOffset + sourceLength);
        appendTapeToBytes(out, reader, 0, ensureCleanKeysForTapeWalk(0));
        return out.toByteArray();
    }

    /**
     * Write compact UTF-8 JSON directly to {@code out} without building a
     * {@link JqValue} tree or intermediate {@code String}. When the parsed
     * source is already compact canonical JSON, streams directly from the
     * backing byte array with zero intermediate copies.
     */
    public void writeTo(OutputStream out) throws IOException {
        Objects.requireNonNull(out, "out");
        if (canUseCompactFastPath()) {
            if (dirtyCount == 0) {
                out.write(data, valueStart, valueEnd - valueStart);
                return;
            }
            ByteOutput buf = new ByteOutput(new byte[JqValues.withSerializeHeadroom(Math.max(32, valueEnd - valueStart))]);
            appendCompactPatched(buf, valueStart, valueEnd, 0, dirtyCount);
            out.write(buf.buf, 0, buf.pos);
            return;
        }
        if (canMinifyRoot()) {
            JsonMinifier.minifyTo(data, valueStart, valueEnd - valueStart, out);
            return;
        }
        ByteOutput buf = new ByteOutput(new byte[JqValues.withSerializeHeadroom(Math.max(32, sourceLength))]);
        var reader = new JqValues.JsonByteReader(data, sourceOffset, sourceOffset + sourceLength);
        appendTapeToBytes(buf, reader, 0, ensureCleanKeysForTapeWalk(0));
        out.write(buf.buf, 0, buf.pos);
    }

    /**
     * Materialize this document as a {@link JqValue} tree whose object and
     * array containers are lazily backed by the tape (issue #315). Only the
     * containers and scalars actually touched by a query are allocated;
     * untouched subtrees remain tape indices. The returned containers are
     * ordinary {@link JqObject}/{@link JqArray} instances, so all query
     * semantics, serialization, equality, and error behavior match
     * {@link #toJqValue()} exactly.
     */
    public JqValue toLazyJqValue() {
        JqValue root = materializeLazyAt(0);
        if (root instanceof JqObject obj && obj != JqObject.EMPTY) {
            obj.setSourceLengthBytes(sourceLength);
        } else if (root instanceof JqArray arr && arr != JqArray.EMPTY) {
            arr.setSourceLengthBytes(sourceLength);
        }
        return root;
    }

    /**
     * Materialize a single value at tape index {@code idx}, creating lazy
     * tape-backed containers for non-empty objects/arrays.
     */
    JqValue materializeLazyAt(int idx) {
        int resolved = deref(tape, idx);
        long w = tape[resolved];
        int tag = (int) (w >>> 60);
        if (tag == TAG_LONG_RANGE) {
            int subTag = (int) ((w >>> 30) & MASK_30);
            int start = (int) (tape[resolved + 1] >>> 32);
            int len = (int) (tape[resolved + 1] & MASK_32);
            return switch (subTag) {
                case TAG_STRING_CLEAN -> JqString.deferredBytes(data, start, start + len, false);
                case TAG_STRING_ESC_CANON ->
                        JqString.deferredCanonicalEscapedBytes(data, start, start + len, loneReplace);
                case TAG_STRING_ESC ->
                        JqString.deferredBytes(data, start, start + len, true, loneReplace);
                case TAG_NUMBER_CANON, TAG_NUMBER -> materializeLazyNumber(start, len);
                default -> JqNull.NULL;
            };
        }
        return switch (tag) {
            case TAG_NULL -> JqNull.NULL;
            case TAG_FALSE -> JqBoolean.FALSE;
            case TAG_TRUE -> JqBoolean.TRUE;
            case TAG_STRING_CLEAN -> {
                int start = (int) ((w >>> 29) & MASK_31);
                int len = (int) (w & MASK_29);
                yield JqString.deferredBytes(data, start, start + len, false);
            }
            case TAG_STRING_ESC_CANON -> {
                int start = (int) ((w >>> 29) & MASK_31);
                int len = (int) (w & MASK_29);
                yield JqString.deferredCanonicalEscapedBytes(data, start, start + len, loneReplace);
            }
            case TAG_STRING_ESC -> {
                int start = (int) ((w >>> 29) & MASK_31);
                int len = (int) (w & MASK_29);
                yield JqString.deferredBytes(data, start, start + len, true, loneReplace);
            }
            case TAG_NUMBER_CANON, TAG_NUMBER -> {
                int start = (int) ((w >>> 29) & MASK_31);
                int len = (int) (w & MASK_29);
                yield materializeLazyNumber(start, len);
            }
            case TAG_OBJECT -> {
                int count = (int) ((w >>> 30) & MASK_30);
                if (count == 0) yield JqObject.EMPTY;
                yield JqObject.fromTape(this, resolved, count, (int) (w & MASK_30));
            }
            case TAG_ARRAY -> {
                int count = (int) ((w >>> 30) & MASK_30);
                if (count == 0) yield JqArray.EMPTY;
                yield JqArray.fromTape(this, resolved, count);
            }
            default -> JqNull.NULL;
        };
    }

    private JqValues.JsonByteReader lazyReader() {
        return new JqValues.JsonByteReader(data, sourceOffset, sourceOffset + sourceLength);
    }

    /**
     * Materialize a deferred number, avoiding a per-value {@link
     * JqValues.JsonByteReader} allocation for plain canonical integers.
     */
    private JqNumber materializeLazyNumber(int start, int len) {
        long plain = tryParsePlainLong(data, start, len);
        if (plain != Long.MIN_VALUE) return JqNumber.of(plain);
        return materializeNumber(lazyReader(), start, len);
    }

    /** Parse a canonical plain integer of <= 18 digits, or return {@code Long.MIN_VALUE}. */
    private static long tryParsePlainLong(byte[] d, int start, int len) {
        if (len == 0 || len > 18) return Long.MIN_VALUE;
        int p = start;
        int end = start + len;
        boolean neg = false;
        if (d[p] == '-') {
            neg = true;
            p++;
            if (p >= end) return Long.MIN_VALUE;
        }
        if (d[p] == '0') {
            return !neg && p + 1 == end ? 0L : Long.MIN_VALUE;
        }
        if (d[p] < '1' || d[p] > '9') return Long.MIN_VALUE;
        long acc = 0;
        while (p < end) {
            int digit = d[p++] - '0';
            if (digit < 0 || digit > 9) return Long.MIN_VALUE;
            acc = acc * 10 + digit;
        }
        return neg ? -acc : acc;
    }

    /** Serialize the value/subtree at {@code idx} directly from the tape. */
    void appendValueToBytes(ByteOutput out, int idx) {
        if (idx == 0 && canMinifyRoot()) {
            JsonMinifier.minifyInto(data, valueStart, valueEnd - valueStart, out);
            return;
        }
        if (canUseCompactFastPath()) {
            long span = tryCompactSpan(idx);
            if (span >= 0) {
                int start = (int) (span >>> 32);
                int end = (int) span;
                if (dirtyCount == 0) {
                    out.writeBytes(data, start, end - start);
                    return;
                }
                int lo = dirtyRangeStart(idx);
                int hi = dirtyRangeEnd(idx, lo);
                if (lo == hi) {
                    out.writeBytes(data, start, end - start);
                } else {
                    appendCompactPatched(out, start, end, lo, hi);
                }
                return;
            }
        }
        var reader = lazyReader();
        appendTapeToBytes(out, reader, idx, ensureCleanKeysForTapeWalk(idx));
    }

    /**
     * Serialize a tape-backed {@link JqObject} with an overlay of base-tape
     * overrides/removals and appended keys without materializing untouched
     * fields (issue #334).
     *
     * @param editBaseKeyIdx sorted ascending tape key indices of overridden/removed
     *                       base entries, or {@code null} when none
     * @param editValues     replacement value per edited base entry, or {@code null}
     *                       entry for removal (parallel to {@code editBaseKeyIdx})
     */
    void appendTapeOverlayToBytes(ByteOutput out, int idx,
                                  int[] editBaseKeyIdx, JqValue[] editValues,
                                  String[] addedKeys, JqValue[] addedValues, int addedCount) {
        if (canUseCompactFastPath()) {
            long span = tryCompactSpan(idx);
            if (span >= 0) {
                appendCompactOverlayToBytes(out, idx, (int) (span >>> 32), (int) span,
                        editBaseKeyIdx, editValues, addedKeys, addedValues, addedCount);
                return;
            }
        }
        var reader = lazyReader();
        boolean allKeysClean = ensureCleanKeysForTapeWalk(idx);
        int resolved = deref(tape, idx);
        long header = tape[resolved];
        int endIdx = (int) (header & MASK_30);
        int editCount = editBaseKeyIdx == null ? 0 : editBaseKeyIdx.length;
        if (editCount == 0) {
            appendTapeObjectToBytes(out, reader, resolved, endIdx, allKeysClean);
            if (addedCount > 0) {
                boolean emittedAny = ((int) ((header >>> 30) & MASK_30)) != 0;
                out.pos--; // strip closing '}' emitted by appendTapeObjectToBytes
                for (int a = 0; a < addedCount; a++) {
                    JqObject.appendKeyAndValueBytes(out, addedKeys[a], addedValues[a], emittedAny);
                    emittedAny = true;
                }
                out.writeByte('}');
            }
            return;
        }
        int editPos = 0;
        boolean emittedAny = false;
        out.writeByte('{');
        int i = resolved + 1;
        while (i < endIdx) {
            long kw = tape[i];
            if ((int) (kw >>> 60) == TAG_SKIP) {
                i = (int) (kw & MASK_30);
                continue;
            }
            int valIdx = skip(tape, i);
            if (editPos < editCount && i == editBaseKeyIdx[editPos]) {
                JqValue repl = editValues[editPos++];
                if (repl != null) {
                    appendKeyWithColonToBytes(out, i, emittedAny, allKeysClean);
                    JqObject.appendValueBytes(out, repl);
                    emittedAny = true;
                }
            } else {
                appendKeyWithColonToBytes(out, i, emittedAny, allKeysClean);
                appendTapeToBytes(out, reader, valIdx, allKeysClean);
                emittedAny = true;
            }
            i = skip(tape, valIdx);
        }
        for (int a = 0; a < addedCount; a++) {
            JqObject.appendKeyAndValueBytes(out, addedKeys[a], addedValues[a], emittedAny);
            emittedAny = true;
        }
        out.writeByte('}');
    }

    private void appendCompactOverlayToBytes(ByteOutput out, int idx, int spanStart, int spanEnd,
                                             int[] editBaseKeyIdx, JqValue[] editValues,
                                             String[] addedKeys, JqValue[] addedValues, int addedCount) {
        int lo = dirtyRangeStart(idx);
        int hi = dirtyRangeEnd(idx, lo);
        // Fast path: pure additions (no base overrides or removals) — one bulk
        // copy of the entire base object up to (excluding) its closing '}'.
        if (editBaseKeyIdx == null) {
            int bodyEnd = spanEnd - 1;
            if (lo == hi) {
                out.writeBytes(data, spanStart, bodyEnd - spanStart);
            } else {
                appendCompactPatched(out, spanStart, bodyEnd, lo, hi);
            }
            for (int a = 0; a < addedCount; a++) {
                JqObject.appendKeyAndValueBytes(out, addedKeys[a], addedValues[a], true);
            }
            out.writeByte('}');
            return;
        }
        // Compact span-splicing with overrides and/or removals.
        // Invariant: cursor always points at the opening '"' of the next un-emitted
        // entry, or at spanEnd - 1 (the closing '}').
        final long[] t = this.tape;
        int endIdx = (int) (t[idx] & MASK_30);
        int bodyEnd = spanEnd - 1;
        int cursor = spanStart + 1;
        int dk = lo;
        boolean emittedAny = false;
        out.writeByte('{');
        for (int e = 0; e < editBaseKeyIdx.length; e++) {
            int keyIdx = editBaseKeyIdx[e];
            int valIdx = skip(t, keyIdx);
            int nextIdx = skip(t, valIdx);
            int rStart = rangeStart(t, keyIdx);
            int rLen = rangeLen(t, keyIdx);
            int keyTokStart = rStart - 1;
            int nextStart = nextIdx < endIdx ? rangeStart(t, nextIdx) - 1 : bodyEnd;
            JqValue repl = editValues[e];
            if (repl != null) {
                // Override in place: copy untouched prefix + this key + ':'
                int valTokStart = rStart + rLen + 2;
                if (emittedAny) out.writeByte(',');
                dk = appendCompactRange(out, cursor, valTokStart, dk, hi);
                JqObject.appendValueBytes(out, repl);
                emittedAny = true;
            } else if (keyTokStart > cursor) {
                // Removal: flush untouched entries before this entry (stripping comma at keyTokStart - 1)
                if (emittedAny) out.writeByte(',');
                dk = appendCompactRange(out, cursor, keyTokStart - 1, dk, hi);
                emittedAny = true;
            }
            // Skip any dirty tokens inside the removed/overridden entry
            while (dk < hi && dirtyTokenStart(dk) < nextStart) {
                dk++;
            }
            cursor = nextStart;
        }
        if (cursor < bodyEnd) {
            if (emittedAny) out.writeByte(',');
            appendCompactRange(out, cursor, bodyEnd, dk, hi);
            emittedAny = true;
        }
        for (int a = 0; a < addedCount; a++) {
            JqObject.appendKeyAndValueBytes(out, addedKeys[a], addedValues[a], emittedAny);
            emittedAny = true;
        }
        out.writeByte('}');
    }

    private int dirtyTokenStart(int dirtyIdx) {
        int tIdx = dirtyTokens[dirtyIdx] >>> 1;
        int tag = effectiveTag(tape, tIdx);
        int rStart = rangeStart(tape, tIdx);
        return (tag == TAG_NUMBER || tag == TAG_NUMBER_CANON) ? rStart : rStart - 1;
    }

    /** Copy compact range {@code [from, to)}, patching any dirty tokens in {@code [dk, dirtyHi)}. */
    private int appendCompactRange(ByteOutput out, int from, int to, int dk, int dirtyHi) {
        if (dk >= dirtyHi) {
            if (to > from) out.writeBytes(data, from, to - from);
            return dk;
        }
        int endDk = dk;
        while (endDk < dirtyHi && dirtyTokenStart(endDk) < to) {
            endDk++;
        }
        if (endDk == dk) {
            if (to > from) out.writeBytes(data, from, to - from);
        } else {
            appendCompactPatched(out, from, to, dk, endDk);
        }
        return endDk;
    }

    /**
     * O(1) proportional byte-size estimate for a tape subtree without
     * materializing any child values (issue #331).
     */
    long estimateTapeBytes(int idx) {
        int endIdx = skip(tape, idx);
        int words = endIdx - idx;
        if (words <= 0 || size <= 0) return 2L;
        int span = valueEnd >= valueStart ? (valueEnd - valueStart) : sourceLength;
        if (span <= 0) return words * 2L;
        long scaled = ((long) span * words) / size;
        return Math.max(words * 2L, Math.min(span, scaled));
    }

    /**
     * Fast path for {@link JqValues#serializeToByteOutput(JqValue)} on a
     * compact tape-backed container: returns a zero-copy view of {@code data}
     * for clean zero-offset roots, a single slice copy for clean subtrees or
     * shifted roots, or sparse-patched bytes when few scalars need re-emission.
     * Returns {@code null} when the caller should use the standard path.
     */
    JqValues.SerializedBytes serializeCompactToByteOutput(int idx) {
        if (idx == 0 && canMinifyRoot()) {
            return JsonMinifier.minifyToSerializedBytes(data, valueStart, valueEnd - valueStart);
        }
        if (!canUseCompactFastPath()) return null;
        long span = tryCompactSpan(idx);
        if (span < 0) return null;
        int start = (int) (span >>> 32);
        int end = (int) span;
        int lo = dirtyRangeStart(idx);
        int hi = dirtyRangeEnd(idx, lo);
        if (lo == hi) {
            if (start == 0) {
                return new JqValues.SerializedBytes(data, end);
            }
            byte[] slice = Arrays.copyOfRange(data, start, end);
            return new JqValues.SerializedBytes(slice, slice.length);
        }
        ByteOutput out = new ByteOutput(new byte[JqValues.withSerializeHeadroom(Math.max(32, end - start))]);
        appendCompactPatched(out, start, end, lo, hi);
        return new JqValues.SerializedBytes(out.buf, out.pos);
    }

    /**
     * Fast path for {@link JqValues#serializeToBytes(JqValue)} on a compact
     * tape-backed container. Always returns a fresh caller-owned {@code byte[]},
     * or {@code null} when the caller should fall back.
     */
    byte[] serializeCompactToBytes(int idx) {
        if (idx == 0 && canMinifyRoot()) {
            return JsonMinifier.minifyToBytes(data, valueStart, valueEnd - valueStart);
        }
        if (!canUseCompactFastPath()) return null;
        long span = tryCompactSpan(idx);
        if (span < 0) return null;
        int start = (int) (span >>> 32);
        int end = (int) span;
        int lo = dirtyRangeStart(idx);
        int hi = dirtyRangeEnd(idx, lo);
        if (lo == hi) {
            return Arrays.copyOfRange(data, start, end);
        }
        ByteOutput out = ByteOutput.forExactSize(Math.max(32, end - start));
        appendCompactPatched(out, start, end, lo, hi);
        return out.toByteArray();
    }

    /**
     * Fast path for {@link JqValues#serializeTo(JqValue, OutputStream)} on a
     * compact tape-backed container. Streams clean spans directly with zero
     * intermediate copy even for shifted roots and extracted subtrees.
     */
    boolean writeCompactTo(int idx, OutputStream out) throws IOException {
        if (idx == 0 && canMinifyRoot()) {
            JsonMinifier.minifyTo(data, valueStart, valueEnd - valueStart, out);
            return true;
        }
        if (!canUseCompactFastPath()) return false;
        long span = tryCompactSpan(idx);
        if (span < 0) return false;
        int start = (int) (span >>> 32);
        int end = (int) span;
        int lo = dirtyRangeStart(idx);
        int hi = dirtyRangeEnd(idx, lo);
        if (lo == hi) {
            out.write(data, start, end - start);
            return true;
        }
        ByteOutput buf = new ByteOutput(new byte[JqValues.withSerializeHeadroom(Math.max(32, end - start))]);
        appendCompactPatched(buf, start, end, lo, hi);
        out.write(buf.buf, 0, buf.pos);
        return true;
    }

    /**
     * Fast path for {@link JqValues#serialize(JqValue)} on a compact
     * tape-backed container, returning {@code null} to fall back.
     */
    String serializeCompactToString(int idx) {
        if (idx == 0 && canMinifyRoot()) {
            return JsonMinifier.minifyToString(data, valueStart, valueEnd - valueStart);
        }
        if (!canUseCompactFastPath()) return null;
        long span = tryCompactSpan(idx);
        if (span < 0) return null;
        int start = (int) (span >>> 32);
        int end = (int) span;
        int lo = dirtyRangeStart(idx);
        int hi = dirtyRangeEnd(idx, lo);
        if (lo == hi) {
            return new String(data, start, end - start, StandardCharsets.UTF_8);
        }
        ByteOutput out = ByteOutput.forExactSize(Math.max(32, end - start));
        appendCompactPatched(out, start, end, lo, hi);
        byte[] bytes = out.toByteArray();
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private int dirtyRangeStart(int idx) {
        if (dirtyCount == 0) return 0;
        if (idx == 0) return 0;
        return lowerBound(dirtyTokens, dirtyCount, idx << 1);
    }

    private int dirtyRangeEnd(int idx, int lo) {
        if (dirtyCount == 0 || lo >= dirtyCount) return lo;
        if (idx == 0) return dirtyCount;
        int endTarget = skip(tape, idx) << 1;
        if (dirtyTokens[lo] >= endTarget) return lo;
        return lowerBound(dirtyTokens, lo, dirtyCount, endTarget);
    }

    private static int lowerBound(int[] a, int count, int target) {
        return lowerBound(a, 0, count, target);
    }

    private static int lowerBound(int[] a, int lo, int hi, int target) {
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (a[mid] < target) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    /**
     * Copy clean compact spans between {@code dirtyTokens[dirtyFrom..dirtyTo)}
     * and re-emit only the non-canonical scalar tokens in between.
     */
    private void appendCompactPatched(ByteOutput out, int start, int end,
                                      int dirtyFrom, int dirtyTo) {
        final byte[] d = this.data;
        final long[] t = this.tape;
        final int[] dirty = this.dirtyTokens;
        JqValues.JsonByteReader reader = null;
        int cursor = start;
        for (int k = dirtyFrom; k < dirtyTo; k++) {
            int packed = dirty[k];
            int tIdx = packed >>> 1;
            boolean isKey = (packed & 1) != 0;
            int tag = effectiveTag(t, tIdx);
            int rStart = rangeStart(t, tIdx);
            int rLen = rangeLen(t, tIdx);
            int tokStart;
            int tokEnd;
            if (tag == TAG_NUMBER || tag == TAG_NUMBER_CANON) {
                tokStart = rStart;
                tokEnd = rStart + rLen;
            } else {
                tokStart = rStart - 1;
                tokEnd = rStart + rLen + 1;
            }
            if (tokStart > cursor) {
                out.writeBytes(d, cursor, tokStart - cursor);
            }
            if (isKey) {
                out.writeJsonString(internKeyAt(tIdx));
            } else if (tag == TAG_NUMBER || tag == TAG_NUMBER_CANON) {
                if (reader == null) reader = lazyReader();
                materializeNumber(reader, rStart, rLen).appendToBytes(out);
            } else {
                JqString.deferredBytes(d, rStart, rStart + rLen,
                        tag == TAG_STRING_ESC || tag == TAG_STRING_ESC_CANON, loneReplace)
                        .appendToBytes(out);
            }
            cursor = tokEnd;
        }
        if (end > cursor) {
            out.writeBytes(d, cursor, end - cursor);
        }
    }

    /**
     * Derive the exact {@code [start, end)} byte span of the value at {@code idx}
     * inside {@code data} when {@link #compactLayout} is true, packed as
     * {@code ((long) start << 32) | (end & 0xFFFF_FFFFL)}, or {@code -1L} when
     * the subtree contains only fixed-length literals without any range anchor.
     */
    long tryCompactSpan(int idx) {
        if (!compactLayout) return -1L;
        if (idx == 0) {
            return ((long) valueStart << 32) | (valueEnd & MASK_32);
        }
        int start = spanStart(idx);
        if (start < 0) return -1L;
        int end = spanEnd(idx);
        if (end < 0) return -1L;
        return ((long) start << 32) | (end & MASK_32);
    }

    private int spanStart(int idx) {
        long w = tape[idx];
        int tag = (int) (w >>> 60);
        if (tag == TAG_LONG_RANGE) {
            int subTag = (int) ((w >>> 30) & MASK_30);
            int start = (int) (tape[idx + 1] >>> 32);
            return (subTag == TAG_NUMBER_CANON || subTag == TAG_NUMBER) ? start : start - 1;
        }
        return switch (tag) {
            case TAG_STRING_CLEAN, TAG_STRING_ESC_CANON, TAG_STRING_ESC -> (int) ((w >>> 29) & MASK_31) - 1;
            case TAG_NUMBER_CANON, TAG_NUMBER -> (int) ((w >>> 29) & MASK_31);
            case TAG_OBJECT -> {
                int count = (int) ((w >>> 30) & MASK_30);
                if (count == 0) yield -1;
                // Under compactLayout, no TAG_SKIP exists, so idx + 1 is the first key string.
                yield rangeStart(tape, idx + 1) - 2;
            }
            case TAG_ARRAY -> {
                int count = (int) ((w >>> 30) & MASK_30);
                if (count == 0) yield -1;
                int endIdx = (int) (w & MASK_30);
                int prefix = 1; // opening '['
                int i = idx + 1;
                while (i < endIdx) {
                    int fl = fixedByteLen(i);
                    if (fl < 0) {
                        int childStart = spanStart(i);
                        yield childStart >= 0 ? childStart - prefix : -1;
                    }
                    prefix += fl + 1; // fixed element + ','
                    i = skip(tape, i);
                }
                yield -1;
            }
            default -> -1;
        };
    }

    private int spanEnd(int idx) {
        long w = tape[idx];
        int tag = (int) (w >>> 60);
        if (tag == TAG_LONG_RANGE) {
            int subTag = (int) ((w >>> 30) & MASK_30);
            int start = (int) (tape[idx + 1] >>> 32);
            int len = (int) (tape[idx + 1] & MASK_32);
            return (subTag == TAG_NUMBER_CANON || subTag == TAG_NUMBER) ? start + len : start + len + 1;
        }
        return switch (tag) {
            case TAG_STRING_CLEAN, TAG_STRING_ESC_CANON, TAG_STRING_ESC ->
                    (int) ((w >>> 29) & MASK_31) + (int) (w & MASK_29) + 1;
            case TAG_NUMBER_CANON, TAG_NUMBER ->
                    (int) ((w >>> 29) & MASK_31) + (int) (w & MASK_29);
            case TAG_OBJECT -> {
                int count = (int) ((w >>> 30) & MASK_30);
                if (count == 0) yield -1;
                int endIdx = (int) (w & MASK_30);
                int i = idx + 1;
                int lastKeyIdx = i;
                int lastValIdx = skip(tape, i);
                i = skip(tape, lastValIdx);
                while (i < endIdx) {
                    lastKeyIdx = i;
                    lastValIdx = skip(tape, i);
                    i = skip(tape, lastValIdx);
                }
                int valEnd = spanEnd(lastValIdx);
                if (valEnd >= 0) yield valEnd + 1; // +1 for '}'
                int fl = fixedByteLen(lastValIdx);
                if (fl < 0) yield -1;
                // lastKeyIdx is always a string: keyCloseQuote + ':' + fixedVal + '}'
                yield rangeStart(tape, lastKeyIdx) + rangeLen(tape, lastKeyIdx) + 2 + fl + 1;
            }
            case TAG_ARRAY -> {
                int count = (int) ((w >>> 30) & MASK_30);
                if (count == 0) yield -1;
                int endIdx = (int) (w & MASK_30);
                int i = idx + 1;
                int lastIdx = i;
                i = skip(tape, i);
                while (i < endIdx) {
                    lastIdx = i;
                    i = skip(tape, i);
                }
                int lastEnd = spanEnd(lastIdx);
                if (lastEnd >= 0) yield lastEnd + 1; // +1 for ']'
                int anchorIdx = -1;
                int tailBytes = 0;
                i = idx + 1;
                while (i < endIdx) {
                    int fl = fixedByteLen(i);
                    if (fl < 0) {
                        anchorIdx = i;
                        tailBytes = 0;
                    } else if (anchorIdx >= 0) {
                        tailBytes += 1 + fl; // ',' + fixed element
                    }
                    i = skip(tape, i);
                }
                if (anchorIdx < 0) yield -1;
                int anchorEnd = spanEnd(anchorIdx);
                yield anchorEnd >= 0 ? anchorEnd + tailBytes + 1 : -1;
            }
            default -> -1;
        };
    }

    /**
     * Exact JSON byte length of a fixed-literal scalar or all-fixed container
     * ({@code null}, {@code true}, {@code false}, {@code {}}, {@code []}, or
     * nested arrays containing only those), or {@code -1} if the subtree holds
     * at least one anchored range token.
     */
    private int fixedByteLen(int idx) {
        long w = tape[idx];
        int tag = (int) (w >>> 60);
        return switch (tag) {
            case TAG_NULL, TAG_TRUE -> 4;
            case TAG_FALSE -> 5;
            case TAG_OBJECT -> ((int) ((w >>> 30) & MASK_30)) == 0 ? 2 : -1;
            case TAG_ARRAY -> {
                int count = (int) ((w >>> 30) & MASK_30);
                if (count == 0) yield 2;
                int endIdx = (int) (w & MASK_30);
                int total = 2 + (count - 1); // '[' + ']' + commas
                int i = idx + 1;
                while (i < endIdx) {
                    int fl = fixedByteLen(i);
                    if (fl < 0) yield -1;
                    total += fl;
                    i = skip(tape, i);
                }
                yield total;
            }
            default -> -1;
        };
    }

    private void appendTapeToBytes(ByteOutput out, JqValues.JsonByteReader reader, int idx, boolean allKeysClean) {
        int resolved = deref(tape, idx);
        long w = tape[resolved];
        int tag = (int) (w >>> 60);
        if (tag == TAG_OBJECT) {
            appendTapeObjectToBytes(out, reader, resolved, (int) (w & MASK_30), allKeysClean);
            return;
        }
        if (tag == TAG_ARRAY) {
            appendTapeArrayToBytes(out, reader, resolved, (int) (w & MASK_30), allKeysClean);
            return;
        }
        appendTapeScalarToBytes(out, reader, resolved, w, tag);
    }

    private static byte[] growBuffer(ByteOutput out, int pos, int need) {
        out.pos = pos;
        out.grow(need);
        return out.buf;
    }

    /**
     * Serialize a tape {@code TAG_OBJECT} subtree. When {@code allKeysClean} is
     * proven, runs of clean-key scalar fields execute inside an isolated static
     * helper ({@link #appendShortScalarFields} on little-endian architectures,
     * {@link #appendCleanScalarFields} on big-endian) so C2 keeps the scalar
     * loop free of {@code this}, {@code reader}, {@code allKeysClean}, and
     * recursive container call sites (issues #335, #350, #369, #376). On
     * little-endian, rare fields outside the short/medium bounds (keys &gt; 77 B,
     * values &gt; 79 B, or fields in the final source/destination slack) emit via
     * {@link #appendSingleCleanScalarField} so subsequent fields immediately
     * re-enter {@link #appendShortScalarFields} instead of getting trapped in
     * {@link #appendCleanScalarFields}.
     */
    private void appendTapeObjectToBytes(ByteOutput out, JqValues.JsonByteReader reader,
                                         int objIdx, int endIdx, boolean allKeysClean) {
        final long[] tape = this.tape;
        int i = objIdx + 1;
        if (i >= endIdx) {
            out.writeTwoBytes('{', '}');
            return;
        }
        if (i < 0 || endIdx > tape.length) {
            throw new IndexOutOfBoundsException(endIdx);
        }
        byte sep = '{';
        if (allKeysClean) {
            final byte[] data = this.data;
            while (i < endIdx) {
                long kw = tape[i];
                int kTag = (int) (kw >>> 60);
                if (kTag == TAG_SKIP) {
                    i = (int) (kw & MASK_30);
                    continue;
                }
                if (kTag == TAG_STRING_CLEAN && i + 1 < endIdx) {
                    long vw = tape[i + 1];
                    int vTag = (int) (vw >>> 60);
                    if (vTag <= TAG_NUMBER_CANON) {
                        if (IS_LITTLE_ENDIAN) {
                            if (((int) kw & MASK_29_INT) <= 77
                                    && (vTag <= TAG_TRUE || ((int) vw & MASK_29_INT) <= 79)) {
                                if (out.buf.length - out.pos < 160 && !out.parkOnFirstGrow) {
                                    out.ensureCapacity(160);
                                }
                                int startPos = out.pos;
                                int next = appendShortScalarFields(tape, data, out, i, endIdx);
                                if (next > i) {
                                    out.buf[startPos] = sep;
                                    i = next;
                                    sep = ',';
                                    continue;
                                }
                                if (next < 0) {
                                    out.buf[startPos] = sep;
                                    i = appendTapeFieldSlow(out, reader, ~next, (byte) 0, true);
                                    sep = ',';
                                    continue;
                                }
                            }
                            appendSingleCleanScalarField(tape, data, out, i, sep);
                            i += 2;
                            sep = ',';
                            continue;
                        } else {
                            int next = appendCleanScalarFields(tape, data, out, i, endIdx, sep);
                            if (next > i) {
                                i = next;
                                sep = ',';
                                continue;
                            }
                        }
                    }
                }
                i = appendTapeFieldSlow(out, reader, i, sep, true);
                sep = ',';
            }
        } else {
            while (i < endIdx) {
                long kw = tape[i];
                if ((int) (kw >>> 60) == TAG_SKIP) {
                    i = (int) (kw & MASK_30);
                    continue;
                }
                i = appendTapeFieldSlow(out, reader, i, sep, false);
                sep = ',';
            }
        }
        if (sep == '{') {
            out.writeTwoBytes('{', '}');
            return;
        }
        out.writeByte('}');
    }

    /**
     * Call-free, loop-free, byte-store-free short/medium-scalar fast path for
     * {@link #appendTapeObjectToBytes} on little-endian architectures (issues
     * #350, #369, #376). Handles keys up to 77 content bytes (80 bytes incl.
     * separator and quotes) and values up to 79 bytes (canonical numbers up to
     * 79 bytes, clean strings up to 77 content bytes, and branchless
     * {@code ":null"}/{@code ":false"}/{@code ":true"} literals). Uses a single
     * 8-byte store for very short keys (&le; 5 B) and values (&le; 7 B) to avoid
     * redundant overlapping writes on numeric/short-key workloads, then 16-byte
     * stepped {@link #LONG_NATIVE} copies above that to minimize length-branch
     * mispredictions on mixed-schema corpora.
     *
     * <p>Commits each key copy immediately ({@code pos += 3 + kLen}) before
     * loading {@code vw} so pre-key {@code pos} and {@code kLen} die before the
     * value section (eliminating the loop-carried register spill on {@code i}
     * and {@code data}, issues #378 #6, #381). If {@code vw} is a container,
     * slow scalar, or near-EOF value, writes {@code out.pos = pos} and returns
     * {@code ~i} (negative) so {@link #appendTapeObjectToBytes} patches the
     * initial separator and delegates only {@code ':' + value} to
     * {@link #appendTapeFieldSlow} without re-copying the key.</p>
     */
    private static int appendShortScalarFields(long[] tape, byte[] data, ByteOutput out,
                                               int i, int endIdx) {
        if (i < 0 || endIdx > tape.length) {
            throw new IndexOutOfBoundsException(endIdx);
        }
        final int dataSafe = data.length - 80;
        final byte[] dst = out.buf;
        final int dstSafe = dst.length - 160;
        if (dataSafe < 0 || dstSafe < 0) {
            return i;
        }
        int pos = out.pos;
        final int limit = endIdx - 1;
        while (i < limit) {
            if (Integer.compareUnsigned(pos, dstSafe) > 0) {
                break;
            }
            long kw = tape[i];
            if ((int) (kw >>> 60) != TAG_STRING_CLEAN) {
                break;
            }
            int kLen = (int) kw & MASK_29_INT;
            if (kLen > 77) {
                break;
            }
            int kOff = ((int) (kw >>> 29) & MASK_31_INT) - 1;
            if (Integer.compareUnsigned(kOff, dataSafe) > 0) {
                break;
            }
            long k0 = (long) LONG_NATIVE.get(data, kOff);
            LONG_NATIVE.set(dst, pos, (k0 << 8) | ',');
            if (kLen > 5) {
                LONG_NATIVE.set(dst, pos + 8, (long) LONG_NATIVE.get(data, kOff + 7));
                if (kLen > 13) {
                    LONG_NATIVE.set(dst, pos + 16, (long) LONG_NATIVE.get(data, kOff + 15));
                    LONG_NATIVE.set(dst, pos + 24, (long) LONG_NATIVE.get(data, kOff + 23));
                    if (kLen > 29) {
                        LONG_NATIVE.set(dst, pos + 32, (long) LONG_NATIVE.get(data, kOff + 31));
                        LONG_NATIVE.set(dst, pos + 40, (long) LONG_NATIVE.get(data, kOff + 39));
                        if (kLen > 45) {
                            LONG_NATIVE.set(dst, pos + 48, (long) LONG_NATIVE.get(data, kOff + 47));
                            LONG_NATIVE.set(dst, pos + 56, (long) LONG_NATIVE.get(data, kOff + 55));
                            if (kLen > 61) {
                                LONG_NATIVE.set(dst, pos + 64, (long) LONG_NATIVE.get(data, kOff + 63));
                                LONG_NATIVE.set(dst, pos + 72, (long) LONG_NATIVE.get(data, kOff + 71));
                            }
                        }
                    }
                }
            }
            // Commit the key immediately so pre-key pos and kLen die before the
            // value section; if the value is slow/container, return ~i so the
            // caller emits ':' + value without re-copying the key (#378 #6, #381).
            pos += 3 + kLen;
            long vw = tape[i + 1];
            int vTag = (int) (vw >>> 60);
            if (vTag >= TAG_STRING_CLEAN) {
                if (vTag > TAG_NUMBER_CANON) {
                    out.pos = pos;
                    return ~i;
                }
                int vOff = (int) (vw >>> 29) & MASK_31_INT;
                int vLen = (int) vw & MASK_29_INT;
                if (vTag < TAG_NUMBER_CANON) { // TAG_STRING_CLEAN (3) or TAG_STRING_ESC_CANON (4)
                    vOff--;
                    vLen += 2;
                }
                if (vLen > 79 || Integer.compareUnsigned(vOff, dataSafe) > 0) {
                    out.pos = pos;
                    return ~i;
                }
                long v0 = (long) LONG_NATIVE.get(data, vOff);
                LONG_NATIVE.set(dst, pos, (v0 << 8) | ':');
                if (vLen > 7) {
                    LONG_NATIVE.set(dst, pos + 8, (long) LONG_NATIVE.get(data, vOff + 7));
                    if (vLen > 15) {
                        LONG_NATIVE.set(dst, pos + 16, (long) LONG_NATIVE.get(data, vOff + 15));
                        LONG_NATIVE.set(dst, pos + 24, (long) LONG_NATIVE.get(data, vOff + 23));
                        if (vLen > 31) {
                            LONG_NATIVE.set(dst, pos + 32, (long) LONG_NATIVE.get(data, vOff + 31));
                            LONG_NATIVE.set(dst, pos + 40, (long) LONG_NATIVE.get(data, vOff + 39));
                            if (vLen > 47) {
                                LONG_NATIVE.set(dst, pos + 48, (long) LONG_NATIVE.get(data, vOff + 47));
                                LONG_NATIVE.set(dst, pos + 56, (long) LONG_NATIVE.get(data, vOff + 55));
                                if (vLen > 63) {
                                    LONG_NATIVE.set(dst, pos + 64, (long) LONG_NATIVE.get(data, vOff + 63));
                                    LONG_NATIVE.set(dst, pos + 72, (long) LONG_NATIVE.get(data, vOff + 71));
                                }
                            }
                        }
                    }
                }
                pos += 1 + vLen;
            } else {
                LONG_NATIVE.set(dst, pos, COLON_LITERAL_WORDS[vTag]);
                pos += COLON_LITERAL_LENS[vTag];
            }
            i += 2;
        }
        out.pos = pos;
        return i;
    }

    /**
     * Single-field clean-key scalar emitter for fields exceeding
     * {@link #appendShortScalarFields}'s bounds (keys &gt; 77 B, values &gt; 79 B,
     * or fields in the final source/destination slack). Takes {@code (tape, i)}
     * rather than pre-unpacked words so the caller does not spill {@code kw}/{@code vw}
     * across {@link #appendShortScalarFields}, emits {@code sep + key + ':' + value}
     * with one {@code ensureCapacity} call and no loop, and lets the caller
     * immediately re-enter {@link #appendShortScalarFields} on the next field
     * (issue #376).
     */
    private static void appendSingleCleanScalarField(long[] tape, byte[] data, ByteOutput out,
                                                     int i, byte sep) {
        long kw = tape[i];
        long vw = tape[i + 1];
        int vTag = (int) (vw >>> 60);
        int kBytes = ((int) kw & MASK_29_INT) + 2;
        int vLen = vTag >= TAG_STRING_CLEAN
                ? ((int) vw & MASK_29_INT) + (vTag < TAG_NUMBER_CANON ? 2 : 0)
                : (vTag == TAG_FALSE ? 5 : 4);
        int need = kBytes + vLen + 2;
        out.ensureCapacity(need);
        byte[] dst = out.buf;
        int pos = out.pos;
        dst[pos] = sep;
        int kStart = (int) (kw >>> 29) & MASK_31_INT;
        System.arraycopy(data, kStart - 1, dst, pos + 1, kBytes);
        int vp = pos + 1 + kBytes;
        dst[vp] = ':';
        if (vTag >= TAG_STRING_CLEAN) {
            int vOff = (int) (vw >>> 29) & MASK_31_INT;
            if (vTag < TAG_NUMBER_CANON) {
                vOff--;
            }
            System.arraycopy(data, vOff, dst, vp + 1, vLen);
        } else if (vTag == TAG_NULL) {
            dst[vp + 1] = 'n';
            dst[vp + 2] = 'u';
            dst[vp + 3] = 'l';
            dst[vp + 4] = 'l';
        } else if (vTag == TAG_TRUE) {
            dst[vp + 1] = 't';
            dst[vp + 2] = 'r';
            dst[vp + 3] = 'u';
            dst[vp + 4] = 'e';
        } else {
            dst[vp + 1] = 'f';
            dst[vp + 2] = 'a';
            dst[vp + 3] = 'l';
            dst[vp + 4] = 's';
            dst[vp + 5] = 'e';
        }
        out.pos = vp + 1 + vLen;
    }

    /**
     * Isolated clean-key scalar field loop for {@link #appendTapeObjectToBytes}
     * (issue #350). Kept as a standalone {@code static} method above C2's
     * {@code FreqInlineSize} (325 B) with {@code final} buffer bounds, a counted
     * strip-mined loop ({@code i < endIdx - 1}), and deferred {@code kw}/{@code vw}
     * unpacking using 32-bit masks so C2 does not spill duplicate 64-bit/32-bit
     * length copies across the key copy.
     *
     * @return next unconsumed tape index ({@code > i} if at least one field was
     *         emitted; equal to {@code i} if the buffer needs to grow first)
     */
    private static int appendCleanScalarFields(long[] tape, byte[] data, ByteOutput out,
                                               int i, int endIdx, byte sep) {
        if (i < 0 || endIdx > tape.length) {
            throw new IndexOutOfBoundsException(endIdx);
        }
        final int limit = endIdx - 1;
        final byte[] dst = out.buf;
        final int dstLen = dst.length;
        int pos = out.pos;
        while (i < limit) {
            long kw = tape[i];
            if ((int) (kw >>> 60) != TAG_STRING_CLEAN) {
                break;
            }
            long vw = tape[i + 1];
            int vTag = (int) (vw >>> 60);
            if (vTag > TAG_NUMBER_CANON) {
                break;
            }
            int vLen;
            if (vTag >= TAG_STRING_CLEAN) {
                vLen = ((int) vw & MASK_29_INT) + (vTag < TAG_NUMBER_CANON ? 2 : 0);
            } else {
                vLen = vTag == TAG_FALSE ? 5 : 4;
            }
            int kBytes = ((int) kw & MASK_29_INT) + 2;
            int need = kBytes + vLen + 2;
            if (need > dstLen - pos) {
                break;
            }
            dst[pos] = sep;
            int kStart = (int) (kw >>> 29) & MASK_31_INT;
            int vp = pos + 1 + kBytes;
            System.arraycopy(data, kStart - 1, dst, pos + 1, kBytes);
            dst[vp] = ':';
            pos = vp + 1 + vLen;
            if (vTag >= TAG_STRING_CLEAN) {
                int vOff = (int) (vw >>> 29) & MASK_31_INT;
                if (vTag < TAG_NUMBER_CANON) {
                    vOff--;
                }
                System.arraycopy(data, vOff, dst, vp + 1, vLen);
            } else if (vTag == TAG_NULL) {
                dst[vp + 1] = 'n';
                dst[vp + 2] = 'u';
                dst[vp + 3] = 'l';
                dst[vp + 4] = 'l';
            } else if (vTag == TAG_TRUE) {
                dst[vp + 1] = 't';
                dst[vp + 2] = 'r';
                dst[vp + 3] = 'u';
                dst[vp + 4] = 'e';
            } else {
                dst[vp + 1] = 'f';
                dst[vp + 2] = 'a';
                dst[vp + 3] = 'l';
                dst[vp + 4] = 's';
                dst[vp + 5] = 'e';
            }
            sep = ',';
            i += 2;
        }
        out.pos = pos;
        return i;
    }

    /**
     * Cold / nested-container path for {@link #appendTapeObjectToBytes}, sized
     * above C2's {@code FreqInlineSize} (325 B) so {@code writeQuotedKey} and
     * recursive container calls never inline into {@code appendTapeObjectToBytes}'s
     * outer loop (issue #350).
     */
    private int appendTapeFieldSlow(ByteOutput out, JqValues.JsonByteReader reader,
                                    int keyIdx, byte sep, boolean allKeysClean) {
        final long[] tape = this.tape;
        if (sep == 0) {
            out.writeByte(':');
        } else {
            out.writeByte(sep);
            long kw = tape[keyIdx];
            int kTag = (int) (kw >>> 60);
            int kStart, kLen;
            if (kTag == TAG_LONG_RANGE) {
                kTag = (int) ((kw >>> 30) & MASK_30);
                kStart = (int) (tape[keyIdx + 1] >>> 32);
                kLen = (int) (tape[keyIdx + 1] & MASK_32);
            } else {
                kStart = (int) ((kw >>> 29) & MASK_31);
                kLen = (int) (kw & MASK_29);
            }
            if (kTag == TAG_STRING_ESC_CANON
                    || (kTag == TAG_STRING_CLEAN && (allKeysClean || isCleanCopyableKey(kStart, kLen)))) {
                out.writeQuotedKey(data, kStart - 1, kLen + 2, false);
            } else {
                out.writeJsonString(internKeyAt(keyIdx));
                out.writeByte(':');
            }
        }
        int valIdx = sep == 0 ? keyIdx + 1 : skip(tape, keyIdx);
        int resolved = deref(tape, valIdx);
        long vw = tape[resolved];
        int vTag = (int) (vw >>> 60);
        if (vTag == TAG_OBJECT) {
            appendTapeObjectToBytes(out, reader, resolved, (int) (vw & MASK_30), allKeysClean);
        } else if (vTag == TAG_ARRAY) {
            appendTapeArrayToBytes(out, reader, resolved, (int) (vw & MASK_30), allKeysClean);
        } else if (vTag == TAG_LONG_RANGE) {
            int subTag = (int) ((vw >>> 30) & MASK_30);
            int start = (int) (tape[resolved + 1] >>> 32);
            int len = (int) (tape[resolved + 1] & MASK_32);
            appendRangeToBytes(out, reader, subTag, start, len);
        } else {
            switch (vTag) {
                case TAG_NULL -> out.writeNull();
                case TAG_FALSE -> out.writeFalse();
                case TAG_TRUE -> out.writeTrue();
                case TAG_STRING_CLEAN, TAG_STRING_ESC_CANON -> {
                    int start = (int) ((vw >>> 29) & MASK_31);
                    int len = (int) (vw & MASK_29);
                    out.writeBytes(data, start - 1, len + 2);
                }
                case TAG_STRING_ESC -> {
                    int start = (int) ((vw >>> 29) & MASK_31);
                    int len = (int) (vw & MASK_29);
                    JqString.deferredBytes(data, start, start + len, true, loneReplace).appendToBytes(out);
                }
                case TAG_NUMBER_CANON -> {
                    int start = (int) ((vw >>> 29) & MASK_31);
                    int len = (int) (vw & MASK_29);
                    out.writeBytes(data, start, len);
                }
                case TAG_NUMBER -> {
                    int start = (int) ((vw >>> 29) & MASK_31);
                    int len = (int) (vw & MASK_29);
                    appendSlowNumberToBytes(out, reader, start, len);
                }
                default -> out.writeNull();
            }
        }
        return skip(tape, valIdx);
    }

    /**
     * Serialize a tape {@code TAG_ARRAY} subtree with hot scalar elements inlined
     * directly inside the loop (issue #335).
     */
    private void appendTapeArrayToBytes(ByteOutput out, JqValues.JsonByteReader reader,
                                        int arrIdx, int endIdx, boolean allKeysClean) {
        final long[] tape = this.tape;
        final byte[] data = this.data;
        int i = arrIdx + 1;
        if (i >= endIdx) {
            out.writeTwoBytes('[', ']');
            return;
        }
        if (i < 0 || endIdx > tape.length) {
            throw new IndexOutOfBoundsException(endIdx);
        }
        byte[] dst = out.buf;
        int pos = out.pos;
        byte sep = '[';
        while (i < endIdx) {
            long vw = tape[i];
            int vTag = (int) (vw >>> 60);
            int vOff = -2;
            int vLen = 0;
            if (vTag == TAG_STRING_CLEAN || vTag == TAG_STRING_ESC_CANON) {
                vOff = (int) ((vw >>> 29) & MASK_31) - 1;
                vLen = (int) (vw & MASK_29) + 2;
            } else if (vTag == TAG_NUMBER_CANON) {
                vOff = (int) ((vw >>> 29) & MASK_31);
                vLen = (int) (vw & MASK_29);
            } else if (vTag <= TAG_TRUE) {
                vOff = -1;
                vLen = vTag == TAG_FALSE ? 5 : 4;
            }
            if (vOff >= -1) {
                int need = vLen + 1;
                if (need > dst.length - pos) {
                    dst = growBuffer(out, pos, need);
                    pos = out.pos;
                }
                dst[pos] = sep;
                if (vOff >= 0) {
                    System.arraycopy(data, vOff, dst, pos + 1, vLen);
                } else if (vTag == TAG_NULL) {
                    dst[pos + 1] = 'n';
                    dst[pos + 2] = 'u';
                    dst[pos + 3] = 'l';
                    dst[pos + 4] = 'l';
                } else if (vTag == TAG_TRUE) {
                    dst[pos + 1] = 't';
                    dst[pos + 2] = 'r';
                    dst[pos + 3] = 'u';
                    dst[pos + 4] = 'e';
                } else {
                    dst[pos + 1] = 'f';
                    dst[pos + 2] = 'a';
                    dst[pos + 3] = 'l';
                    dst[pos + 4] = 's';
                    dst[pos + 5] = 'e';
                }
                pos += need;
                sep = ',';
                i++;
                continue;
            }
            out.pos = pos;
            i = appendTapeElementSlow(out, reader, i, sep, allKeysClean);
            dst = out.buf;
            pos = out.pos;
            sep = ',';
        }
        if (1 > dst.length - pos) {
            dst = growBuffer(out, pos, 1);
            pos = out.pos;
        }
        dst[pos] = ']';
        out.pos = pos + 1;
    }

    private int appendTapeElementSlow(ByteOutput out, JqValues.JsonByteReader reader,
                                      int idx, byte sep, boolean allKeysClean) {
        out.writeByte(sep);
        appendTapeToBytes(out, reader, idx, allKeysClean);
        return skip(tape, idx);
    }

    private void appendTapeScalarToBytes(ByteOutput out, JqValues.JsonByteReader reader,
                                         int resolved, long w, int tag) {
        if (tag == TAG_LONG_RANGE) {
            int subTag = (int) ((w >>> 30) & MASK_30);
            int start = (int) (tape[resolved + 1] >>> 32);
            int len = (int) (tape[resolved + 1] & MASK_32);
            appendRangeToBytes(out, reader, subTag, start, len);
            return;
        }
        switch (tag) {
            case TAG_NULL -> out.writeNull();
            case TAG_FALSE -> out.writeFalse();
            case TAG_TRUE -> out.writeTrue();
            case TAG_STRING_CLEAN, TAG_STRING_ESC_CANON -> {
                int start = (int) ((w >>> 29) & MASK_31);
                int len = (int) (w & MASK_29);
                out.writeBytes(data, start - 1, len + 2);
            }
            case TAG_STRING_ESC -> {
                int start = (int) ((w >>> 29) & MASK_31);
                int len = (int) (w & MASK_29);
                JqString.deferredBytes(data, start, start + len, true, loneReplace).appendToBytes(out);
            }
            case TAG_NUMBER_CANON -> {
                int start = (int) ((w >>> 29) & MASK_31);
                int len = (int) (w & MASK_29);
                out.writeBytes(data, start, len);
            }
            case TAG_NUMBER -> {
                int start = (int) ((w >>> 29) & MASK_31);
                int len = (int) (w & MASK_29);
                appendSlowNumberToBytes(out, reader, start, len);
            }
            default -> out.writeNull();
        }
    }

    private void appendSlowNumberToBytes(ByteOutput out, JqValues.JsonByteReader reader, int start, int len) {
        materializeNumber(reader, start, len).appendToBytes(out);
    }

    private void appendRangeToBytes(ByteOutput out, JqValues.JsonByteReader reader,
                                    int subTag, int start, int len) {
        switch (subTag) {
            case TAG_STRING_CLEAN, TAG_STRING_ESC_CANON -> out.writeBytes(data, start - 1, len + 2);
            case TAG_STRING_ESC ->
                    JqString.deferredBytes(data, start, start + len, true, loneReplace).appendToBytes(out);
            case TAG_NUMBER_CANON -> out.writeBytes(data, start, len);
            case TAG_NUMBER -> materializeNumber(reader, start, len).appendToBytes(out);
            default -> out.writeNull();
        }
    }

    private void appendKeyWithColonToBytes(ByteOutput out, int keyIdx, boolean comma, boolean allKeysClean) {
        long kw = tape[keyIdx];
        int tag = (int) (kw >>> 60);
        int start, len;
        if (tag == TAG_LONG_RANGE) {
            tag = (int) ((kw >>> 30) & MASK_30);
            start = (int) (tape[keyIdx + 1] >>> 32);
            len = (int) (tape[keyIdx + 1] & MASK_32);
        } else {
            start = (int) ((kw >>> 29) & MASK_31);
            len = (int) (kw & MASK_29);
        }
        if (tag == TAG_STRING_ESC_CANON
                || (tag == TAG_STRING_CLEAN && (allKeysClean || isCleanCopyableKey(start, len)))) {
            out.writeQuotedKey(data, start - 1, len + 2, comma);
            return;
        }
        // Escaped, control-bearing, or invalid-UTF-8 keys canonicalize through
        // the intern/unescape path so byte output matches eager JqObject
        // serialization (and lazy.toJsonString()).
        if (comma) out.writeByte(',');
        out.writeJsonString(internKeyAt(keyIdx));
        out.writeByte(':');
    }

    /**
     * Check whether a {@code TAG_STRING_CLEAN} key slice (already guaranteed free
     * of {@code '"'} and {@code '\\'}) contains no raw control bytes
     * ({@code < 0x20}) and is valid UTF-8. Printable ASCII keys short-circuit via
     * SWAR + signed {@code b < 0x20} without calling {@link Utf8#validate}.
     */
    private boolean isCleanCopyableKey(int start, int len) {
        final byte[] d = data;
        int lim = start + len;
        int p = start;
        long dirty = 0L;
        while (p + 8 <= lim) {
            long w = SwarUtil.loadLong(d, p);
            dirty |= (w | ~((w & 0x6060_6060_6060_6060L) + 0x6060_6060_6060_6060L))
                    & 0x8080_8080_8080_8080L;
            p += 8;
        }
        while (p < lim) {
            if (d[p++] < 0x20) {
                dirty = 1L;
                break;
            }
        }
        if (dirty == 0L) return true;
        return isCleanNonAsciiKey(start, len);
    }

    private boolean isCleanNonAsciiKey(int start, int len) {
        final byte[] d = data;
        for (int i = start, lim = start + len; i < lim; i++) {
            int b = d[i] & 0xFF;
            if (b < 0x20) return false;
        }
        return uniqueKeys || Utf8.validate(d, start, len) < 0;
    }

    // ==================================================================
    // Package-private tape primitives (shared by TapeParser & TapeNavigator)
    // ==================================================================

    static long packRange(int tag, int start, int len) {
        return ((long) tag << 60) | (((long) start & MASK_31) << 29) | (len & MASK_29);
    }

    static long packContainer(int tag, int count, int endIdx) {
        return ((long) tag << 60) | (((long) count & MASK_30) << 30) | (endIdx & MASK_30);
    }

    static int tagOf(long word) {
        return (int) (word >>> 60);
    }

    /** Advance past the value/subtree at {@code idx} in O(1). */
    static int skip(long[] tape, int idx) {
        long w = tape[idx];
        return ((int) (w >>> 60)) >= TAG_OBJECT ? (int) (w & MASK_30) : idx + 1;
    }

    /** Follow any {@code TAG_REDIRECT} indirection (KEEP_LAST duplicate overwrite). */
    static int deref(long[] tape, int idx) {
        long w = tape[idx];
        if ((int) (w >>> 60) == TAG_REDIRECT) {
            return (int) ((w >>> 30) & MASK_30);
        }
        return idx;
    }

    static int rangeStart(long[] tape, int idx) {
        long w = tape[idx];
        if ((int) (w >>> 60) == TAG_LONG_RANGE) {
            return (int) (tape[idx + 1] >>> 32);
        }
        return (int) ((w >>> 29) & MASK_31);
    }

    static int rangeLen(long[] tape, int idx) {
        long w = tape[idx];
        if ((int) (w >>> 60) == TAG_LONG_RANGE) {
            return (int) (tape[idx + 1] & MASK_32);
        }
        return (int) (w & MASK_29);
    }

    /** Effective tag of the value at {@code idx} (unwrapping LONG_RANGE and REDIRECT). */
    static int effectiveTag(long[] tape, int idx) {
        int resolved = deref(tape, idx);
        long w = tape[resolved];
        int tag = (int) (w >>> 60);
        if (tag == TAG_LONG_RANGE) {
            return (int) ((w >>> 30) & MASK_30);
        }
        return tag;
    }

    JqValue.Type typeAt(int idx) {
        return switch (effectiveTag(tape, idx)) {
            case TAG_NULL -> JqValue.Type.NULL;
            case TAG_FALSE, TAG_TRUE -> JqValue.Type.BOOLEAN;
            case TAG_STRING_CLEAN, TAG_STRING_ESC_CANON, TAG_STRING_ESC -> JqValue.Type.STRING;
            case TAG_NUMBER_CANON, TAG_NUMBER -> JqValue.Type.NUMBER;
            case TAG_OBJECT -> JqValue.Type.OBJECT;
            case TAG_ARRAY -> JqValue.Type.ARRAY;
            default -> JqValue.Type.NULL;
        };
    }

    /** Materialize a single value or subtree starting at tape index {@code idx}. */
    JqValue materialize(int idx) {
        var reader = new JqValues.JsonByteReader(data, sourceOffset, sourceOffset + sourceLength);
        return materialize(reader, idx);
    }

    JqValue materialize(JqValues.JsonByteReader reader, int idx) {
        int resolved = deref(tape, idx);
        long w = tape[resolved];
        int tag = (int) (w >>> 60);
        if (tag == TAG_LONG_RANGE) {
            int subTag = (int) ((w >>> 30) & MASK_30);
            int start = (int) (tape[resolved + 1] >>> 32);
            int len = (int) (tape[resolved + 1] & MASK_32);
            return materializeRange(reader, subTag, start, len);
        }
        return switch (tag) {
            case TAG_NULL -> JqNull.NULL;
            case TAG_FALSE -> JqBoolean.FALSE;
            case TAG_TRUE -> JqBoolean.TRUE;
            case TAG_STRING_CLEAN -> {
                int start = (int) ((w >>> 29) & MASK_31);
                int len = (int) (w & MASK_29);
                yield JqString.deferredBytes(data, start, start + len, false);
            }
            case TAG_STRING_ESC_CANON -> {
                int start = (int) ((w >>> 29) & MASK_31);
                int len = (int) (w & MASK_29);
                yield JqString.deferredCanonicalEscapedBytes(data, start, start + len, loneReplace);
            }
            case TAG_STRING_ESC -> {
                int start = (int) ((w >>> 29) & MASK_31);
                int len = (int) (w & MASK_29);
                yield JqString.deferredBytes(data, start, start + len, true, loneReplace);
            }
            case TAG_NUMBER_CANON, TAG_NUMBER -> {
                int start = (int) ((w >>> 29) & MASK_31);
                int len = (int) (w & MASK_29);
                yield materializeNumber(reader, start, len);
            }
            case TAG_OBJECT -> materializeObject(reader, resolved, w);
            case TAG_ARRAY -> materializeArray(reader, resolved, w);
            default -> JqNull.NULL;
        };
    }

    private JqValue materializeRange(JqValues.JsonByteReader reader, int subTag, int start, int len) {
        return switch (subTag) {
            case TAG_STRING_CLEAN -> JqString.deferredBytes(data, start, start + len, false);
            case TAG_STRING_ESC_CANON ->
                    JqString.deferredCanonicalEscapedBytes(data, start, start + len, loneReplace);
            case TAG_STRING_ESC ->
                    JqString.deferredBytes(data, start, start + len, true, loneReplace);
            case TAG_NUMBER_CANON, TAG_NUMBER -> materializeNumber(reader, start, len);
            default -> JqNull.NULL;
        };
    }

    private JqNumber materializeNumber(JqValues.JsonByteReader reader, int start, int len) {
        if (len == 0) return JqNumber.of(0);
        byte first = data[start];
        if (first == 'N' || (first == 'n' && len == 3 && data[start + 1] == 'a' && data[start + 2] == 'n')) {
            return JqNumber.of(Double.NaN);
        }
        if (first == 'I') return JqNumber.of(Double.POSITIVE_INFINITY);
        // reader.end is sourceOffset + sourceLength; if the tape token ended
        // earlier (e.g. truncated lenient token), parseNumberBytes stops at the
        // delimiter byte right after start + len.
        reader.pos = start;
        reader.strict = false;
        return JqValues.parseNumberBytes(reader);
    }

    private JqObject materializeObject(JqValues.JsonByteReader reader, int objIdx, long header) {
        int count = (int) ((header >>> 30) & MASK_30);
        if (count == 0) return JqObject.EMPTY;
        int endIdx = (int) (header & MASK_30);
        String[] keys = new String[count];
        JqValue[] values = new JqValue[count];
        JqValues.InternSlot[] l1 = reader.readerL1();
        int out = 0;
        int i = objIdx + 1;
        while (i < endIdx) {
            long kw = tape[i];
            int kTag = (int) (kw >>> 60);
            if (kTag == TAG_SKIP) {
                i = (int) (kw & MASK_30);
                continue;
            }
            keys[out] = internKeyAt(i, l1);
            int valIdx = skip(tape, i);
            values[out] = materialize(reader, valIdx);
            out++;
            i = skip(tape, valIdx);
        }
        return JqObject.ofArrays(keys, values, out);
    }

    private JqArray materializeArray(JqValues.JsonByteReader reader, int arrIdx, long header) {
        int count = (int) ((header >>> 30) & MASK_30);
        if (count == 0) return JqArray.EMPTY;
        int endIdx = (int) (header & MASK_30);
        var builder = JqArray.arrayBuilder(count);
        int i = arrIdx + 1;
        for (int idx = 0; idx < count && i < endIdx; idx++) {
            builder.setUnchecked(idx, materialize(reader, i));
            i = skip(tape, i);
        }
        return builder.build(count);
    }

    /** Decode and intern the object key at tape index {@code keyIdx}. */
    String internKeyAt(int keyIdx) {
        return internKeyAt(keyIdx, JqValues.internL1());
    }

    /** Decode and intern the object key at tape index {@code keyIdx} using a hoisted L1 cache. */
    String internKeyAt(int keyIdx, JqValues.InternSlot[] l1) {
        long kw = tape[keyIdx];
        if ((int) (kw >>> 60) == TAG_STRING_CLEAN) {
            int start = (int) ((kw >>> 29) & MASK_31);
            int len = (int) (kw & MASK_29);
            return JqValues.internKeyBytes(data, start, start + len, l1);
        }
        return internKeyAtSlow(keyIdx, kw, l1);
    }

    private String internKeyAtSlow(int keyIdx, long kw, JqValues.InternSlot[] l1) {
        int tag = (int) (kw >>> 60);
        int start, len;
        if (tag == TAG_LONG_RANGE) {
            tag = (int) ((kw >>> 30) & MASK_30);
            start = (int) (tape[keyIdx + 1] >>> 32);
            len = (int) (tape[keyIdx + 1] & MASK_32);
            if (tag == TAG_STRING_CLEAN) {
                return JqValues.internKeyBytes(data, start, start + len, l1);
            }
        } else {
            start = (int) ((kw >>> 29) & MASK_31);
            len = (int) (kw & MASK_29);
        }
        String raw = new String(data, start, len, StandardCharsets.UTF_8);
        return JqValues.internFieldName(JqString.unescapeJson(raw, 0, raw.length(), loneReplace), l1);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof JqDocument other)) return false;
        return toJqValue().equals(other.toJqValue());
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(toJqValue());
    }
}
