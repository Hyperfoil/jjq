package io.hyperfoil.tools.jjq.value;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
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
    static final int TAG_STRING_CLEAN = 3; // (start << 29) | len  (len < 512 MB)
    static final int TAG_STRING_ESC = 4;   // (start << 29) | len  (has backslash escapes)
    static final int TAG_NUMBER = 5;       // (start << 29) | len  (deferred number slice)
    static final int TAG_OBJECT = 6;       // (entryCount << 30) | endIdx
    static final int TAG_ARRAY = 7;        // (elemCount << 30) | endIdx
    static final int TAG_SKIP = 8;         // nextIdx (superseded KEEP_LAST key+value)
    static final int TAG_REDIRECT = 9;     // (targetValIdx << 30) | origEndIdx (KEEP_LAST)
    static final int TAG_LONG_RANGE = 10;  // (subTag << 30) | (idx + 2); tape[idx+1] = (start<<32)|len

    static final long MASK_30 = (1L << 30) - 1;
    static final long MASK_29 = (1L << 29) - 1;
    static final long MASK_31 = (1L << 31) - 1;
    static final long MASK_32 = 0xFFFF_FFFFL;

    final byte[] data;
    final int sourceOffset;
    final int sourceLength;
    final long[] tape;
    final int size;
    final boolean loneReplace;
    final boolean uniqueKeys;

    JqDocument(byte[] data, int sourceOffset, int sourceLength,
               long[] tape, int size, boolean loneReplace, boolean uniqueKeys) {
        this.data = data;
        this.sourceOffset = sourceOffset;
        this.sourceLength = sourceLength;
        this.tape = tape;
        this.size = size;
        this.loneReplace = loneReplace;
        this.uniqueKeys = uniqueKeys;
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
        return new String(toJsonBytes(), StandardCharsets.UTF_8);
    }

    /**
     * Serialize this document directly to compact UTF-8 JSON bytes by walking
     * the tape into a pre-sized byte buffer — no {@link JqObject}/{@link JqArray}
     * or {@link JqString} tree is allocated, and clean string slices copy
     * straight from the source buffer. Output is byte-identical to
     * {@link JqValues#serializeToBytes(JqValue) JqValues.serializeToBytes(toJqValue())}.
     */
    public byte[] toJsonBytes() {
        BytOutput out = BytOutput.forExactSize(Math.max(32, sourceLength));
        var reader = new JqValues.JsonByteReader(data, sourceOffset, sourceOffset + sourceLength);
        appendTapeToBytes(out, reader, 0);
        return out.toByteArray();
    }

    /**
     * Write compact UTF-8 JSON directly to {@code out} without building a
     * {@link JqValue} tree or intermediate {@code String}.
     */
    public void writeTo(OutputStream out) throws IOException {
        Objects.requireNonNull(out, "out");
        BytOutput buf = new BytOutput(new byte[JqValues.withSerializeHeadroom(Math.max(32, sourceLength))]);
        var reader = new JqValues.JsonByteReader(data, sourceOffset, sourceOffset + sourceLength);
        appendTapeToBytes(buf, reader, 0);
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
                case TAG_STRING_ESC -> JqString.deferredBytes(data, start, start + len, true, loneReplace);
                case TAG_NUMBER -> materializeLazyNumber(start, len);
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
            case TAG_STRING_ESC -> {
                int start = (int) ((w >>> 29) & MASK_31);
                int len = (int) (w & MASK_29);
                yield JqString.deferredBytes(data, start, start + len, true, loneReplace);
            }
            case TAG_NUMBER -> {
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
    void appendValueToBytes(BytOutput out, int idx) {
        var reader = lazyReader();
        appendTapeToBytes(out, reader, idx);
    }

    private void appendTapeToBytes(BytOutput out, JqValues.JsonByteReader reader, int idx) {
        int resolved = deref(tape, idx);
        long w = tape[resolved];
        int tag = (int) (w >>> 60);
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
            case TAG_STRING_CLEAN -> {
                int start = (int) ((w >>> 29) & MASK_31);
                int len = (int) (w & MASK_29);
                out.writeByte('"');
                out.writeBytes(data, start, len);
                out.writeByte('"');
            }
            case TAG_STRING_ESC -> {
                int start = (int) ((w >>> 29) & MASK_31);
                int len = (int) (w & MASK_29);
                JqString.deferredBytes(data, start, start + len, true, loneReplace).appendToBytes(out);
            }
            case TAG_NUMBER -> {
                int start = (int) ((w >>> 29) & MASK_31);
                int len = (int) (w & MASK_29);
                materializeNumber(reader, start, len).appendToBytes(out);
            }
            case TAG_OBJECT -> {
                out.writeByte('{');
                int endIdx = (int) (w & MASK_30);
                int i = resolved + 1;
                boolean first = true;
                while (i < endIdx) {
                    long kw = tape[i];
                    if ((int) (kw >>> 60) == TAG_SKIP) {
                        i = (int) (kw & MASK_30);
                        continue;
                    }
                    if (!first) out.writeByte(',');
                    first = false;
                    appendKeyToBytes(out, i);
                    out.writeByte(':');
                    int valIdx = skip(tape, i);
                    appendTapeToBytes(out, reader, valIdx);
                    i = skip(tape, valIdx);
                }
                out.writeByte('}');
            }
            case TAG_ARRAY -> {
                out.writeByte('[');
                int endIdx = (int) (w & MASK_30);
                int i = resolved + 1;
                boolean first = true;
                while (i < endIdx) {
                    if (!first) out.writeByte(',');
                    first = false;
                    appendTapeToBytes(out, reader, i);
                    i = skip(tape, i);
                }
                out.writeByte(']');
            }
            default -> out.writeNull();
        }
    }

    private void appendRangeToBytes(BytOutput out, JqValues.JsonByteReader reader,
                                    int subTag, int start, int len) {
        switch (subTag) {
            case TAG_STRING_CLEAN -> {
                out.writeByte('"');
                out.writeBytes(data, start, len);
                out.writeByte('"');
            }
            case TAG_STRING_ESC ->
                    JqString.deferredBytes(data, start, start + len, true, loneReplace).appendToBytes(out);
            case TAG_NUMBER -> materializeNumber(reader, start, len).appendToBytes(out);
            default -> out.writeNull();
        }
    }

    private void appendKeyToBytes(BytOutput out, int keyIdx) {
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
        if (tag == TAG_STRING_CLEAN && isCleanCopyableKey(start, len)) {
            out.writeByte('"');
            out.writeBytes(data, start, len);
            out.writeByte('"');
            return;
        }
        // Escaped, control-bearing, or invalid-UTF-8 keys canonicalize through
        // the intern/unescape path so byte output matches eager JqObject
        // serialization (and lazy.toJsonString()).
        out.writeJsonString(internKeyAt(keyIdx));
    }

    private boolean isCleanCopyableKey(int start, int len) {
        final byte[] d = data;
        for (int i = start; i < start + len; i++) {
            int b = d[i] & 0xFF;
            if (b < 0x20 || b == '"' || b == '\\') return false;
        }
        return Utf8.validate(d, start, len) < 0;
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
            case TAG_STRING_CLEAN, TAG_STRING_ESC -> JqValue.Type.STRING;
            case TAG_NUMBER -> JqValue.Type.NUMBER;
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
            case TAG_STRING_ESC -> {
                int start = (int) ((w >>> 29) & MASK_31);
                int len = (int) (w & MASK_29);
                yield JqString.deferredBytes(data, start, start + len, true, loneReplace);
            }
            case TAG_NUMBER -> {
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
            case TAG_STRING_ESC -> JqString.deferredBytes(data, start, start + len, true, loneReplace);
            case TAG_NUMBER -> materializeNumber(reader, start, len);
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
        int out = 0;
        int i = objIdx + 1;
        while (i < endIdx) {
            long kw = tape[i];
            int kTag = (int) (kw >>> 60);
            if (kTag == TAG_SKIP) {
                i = (int) (kw & MASK_30);
                continue;
            }
            keys[out] = internKeyAt(i);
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
        if (tag == TAG_STRING_CLEAN) {
            return JqValues.internKeyBytes(data, start, start + len);
        }
        String raw = new String(data, start, len, StandardCharsets.UTF_8);
        return JqValues.internFieldName(JqString.unescapeJson(raw, 0, raw.length()));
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
