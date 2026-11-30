package io.hyperfoil.tools.jjq.value;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Utility for parsing JSON strings into JqValue without external dependencies.
 * <p>
 * Parsing uses a lightweight inner class with a mutable position field to avoid
 * array-access overhead on every character.
 */
public final class JqValues {

    // Package-visible for ParseOptions.defaults(): the single canonical depth.
    static final int MAX_PARSE_DEPTH = 10000;
    private static final int MAX_SERIALIZE_DEPTH = 10001;
    private static final int SERIALIZE_BUFFER_INIT = 8192;
    private static final int SERIALIZE_BUFFER_MAX_RETAINED = 1024 * 1024; // 1MB

    // ========================================================================
    //  Field name interning (issue #10)
    //  Open-addressing hash table for deduplicating JSON object key strings.
    //  Reduces allocation for repeated schemas and enables reference equality
    //  in JqObject.get() via String.equals short-circuit (this == other).
    // ========================================================================

    private static final int INTERN_TABLE_SIZE = 4096; // power of 2
    private static final int INTERN_MASK = INTERN_TABLE_SIZE - 1;
    private static final int INTERN_MAX_PROBES = 8; // linear probing depth before eviction

    /**
     * Immutable snapshot of all interned data for a single field name slot.
     * Stored as a single reference in the intern table — atomic writes prevent
     * torn reads under concurrent parsing (see issue #50).
     */
    /**
     * All interned data for a single field name slot. Key identity fields are
     * final (safe publication via the table's atomic reference stores, issue
     * #50); the JSON serialization forms are computed lazily on first
     * {@link #internedJsonKey} use so parse-only workloads never pay for them.
     * Duplicate lazy computation under races is benign (identical content).
     */
    private static final class InternSlot {
        final String key;
        final byte[] keyBytes;
        final int hash;
        final long w0;
        final long wLast;
        final int qlen;
        volatile String jsonKey;
        volatile byte[] jsonKeyBytes;

        InternSlot(String key, byte[] keyBytes, int hash, long w0, long wLast, int qlen) {
            this.key = key;
            this.keyBytes = keyBytes;
            this.hash = hash;
            this.w0 = w0;
            this.wLast = wLast;
            this.qlen = qlen;
        }
    }

    /** Lazily computed {@code ""key":"} form (see class note above). */
    private static String jsonKeyOf(InternSlot slot) {
        String j = slot.jsonKey;
        if (j == null) {
            j = buildJsonKey(slot.key);
            slot.jsonKey = j;
        }
        return j;
    }

    /** Lazily computed UTF-8 bytes of {@link #jsonKeyOf}. */
    private static byte[] jsonKeyBytesOf(InternSlot slot) {
        byte[] b = slot.jsonKeyBytes;
        if (b == null) {
            b = jsonKeyOf(slot).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            slot.jsonKeyBytes = b;
        }
        return b;
    }

    private static final InternSlot[] INTERN_SLOTS = new InternSlot[INTERN_TABLE_SIZE];
    // Secondary serialization lookup indexed by String.hashCode() so
    // internedJsonKey/internedJsonKeyBytes stay O(1) without touching parse paths.
    private static final InternSlot[] JSON_KEY_SLOTS = new InternSlot[INTERN_TABLE_SIZE];

    // Per-thread L1 intern cache — eliminates cross-thread eviction (issue #55).
    // Each thread has its own 256-slot cache with 2-probe linear probing.
    // L1 hits return immediately without touching the shared L2 table.
    private static final int L1_SIZE = 256;
    private static final int L1_MASK = L1_SIZE - 1;
    private static final int L1_MAX_PROBES = 2;
    private static final ThreadLocal<InternSlot[]> INTERN_L1 =
            ThreadLocal.withInitial(() -> new InternSlot[L1_SIZE]);

    private static int hashKeyWords(long w0, long w1, long wLast, int keyLen) {
        long h = (w0 * 0x9E3779B97F4A7C15L)
                ^ (w1 * 0xBF58476D1CE4E5B9L)
                ^ (wLast * 0x94D049BB133111EBL)
                ^ (keyLen * 0x9E3779B1L);
        h ^= h >>> 33;
        h *= 0xFF51AFD7ED558CCDL;
        return (int) (h ^ (h >>> 33));
    }

    private static int hashShortWord(long w0, int keyLen) {
        long h = (w0 * 0x9E3779B97F4A7C15L) ^ (keyLen * 0x9E3779B1L);
        h ^= h >>> 33;
        h *= 0xFF51AFD7ED558CCDL;
        return (int) (h ^ (h >>> 33));
    }

    private static long packShortBytes(byte[] data, int start, int len) {
        long w = 0L;
        for (int i = 0; i < len; i++) {
            w |= (data[start + i] & 0xFFL) << (i << 3);
        }
        return w;
    }

    private static long packStringLong(String s, int off) {
        return (s.charAt(off) & 0xFFL)
                | ((s.charAt(off + 1) & 0xFFL) << 8)
                | ((s.charAt(off + 2) & 0xFFL) << 16)
                | ((s.charAt(off + 3) & 0xFFL) << 24)
                | ((s.charAt(off + 4) & 0xFFL) << 32)
                | ((s.charAt(off + 5) & 0xFFL) << 40)
                | ((s.charAt(off + 6) & 0xFFL) << 48)
                | ((s.charAt(off + 7) & 0xFFL) << 56);
    }

    private static long packStringShort(String s, int off, int len) {
        long w = 0L;
        for (int i = 0; i < len; i++) {
            w |= (s.charAt(off + i) & 0xFFL) << (i << 3);
        }
        return w;
    }

    private static int hashKeyString(String name) {
        int len = name.length();
        for (int i = 0; i < len; i++) {
            if (name.charAt(i) >= 0x80) {
                byte[] utf8 = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                return hashKeyByteArray(utf8, 0, utf8.length);
            }
        }
        if (len < 8) {
            return hashShortWord(packStringShort(name, 0, len), len);
        }
        long w0 = packStringLong(name, 0);
        long wLast = packStringLong(name, len - 8);
        long w1 = len > 16 ? packStringLong(name, 8) : 0L;
        return hashKeyWords(w0, w1, wLast, len);
    }

    private static int hashKeyByteArray(byte[] data, int start, int len) {
        if (len < 8) {
            return hashShortWord(packShortBytes(data, start, len), len);
        }
        long w0 = SwarUtil.loadLong(data, start);
        long wLast = SwarUtil.loadLong(data, start + len - 8);
        long w1 = len > 16 ? SwarUtil.loadLong(data, start + 8) : 0L;
        return hashKeyWords(w0, w1, wLast, len);
    }

    /**
     * Intern a field name from a byte range, without materializing an
     * intermediate String on lookup hits. The range must hold the key's UTF-8
     * bytes (no surrounding quotes or whitespace).
     *
     * <p>ASCII ranges hash inline using a 64-bit word hash; ranges containing
     * non-ASCII bytes fall back to materializing once and delegating to
     * {@link #internFieldName(String)}. Returned instances come from the same
     * shared table in both cases.</p>
     *
     * @param src   source buffer holding the key bytes
     * @param start start offset (inclusive) of the key
     * @param end   end offset (exclusive) of the key
     * @return the interned (canonical) key instance
     */
    public static String internFieldName(byte[] src, int start, int end) {
        int len = end - start;
        if (!SwarUtil.isAscii(src, start, len)) {
            return internFieldName(new String(src, start, len,
                    java.nio.charset.StandardCharsets.UTF_8));
        }
        return internKeyBytes(src, start, end);
    }

    /**
     * Intern a field name string. Returns the cached instance if one exists
     * for this hash slot, or caches and returns the given string.
     * Also pre-computes the JSON key serialization form {@code "\"key\":"}.
     * <p>
     * Thread-safe: each slot is an immutable {@link InternSlot} record written
     * as a single atomic reference. Concurrent writes to the same slot are benign
     * (worst case: one write is lost, no corruption or torn reads).
     */
    public static String internFieldName(String name) {
        int hash = hashKeyString(name);
        // L1 lookup (thread-local, no contention)
        InternSlot[] l1 = INTERN_L1.get();
        for (int p = 0; p < L1_MAX_PROBES; p++) {
            InternSlot cached = l1[(hash + p) & L1_MASK];
            if (cached != null && name.equals(cached.key)) return cached.key;
        }
        // L2 lookup (global, atomic snapshots)
        for (int probe = 0; probe < INTERN_MAX_PROBES; probe++) {
            int s = (hash + probe) & INTERN_MASK;
            InternSlot slot = INTERN_SLOTS[s];
            if (slot == null) {
                InternSlot newSlot = createInternSlot(name, hash);
                INTERN_SLOTS[s] = newSlot;
                l1[hash & L1_MASK] = newSlot; // promote to L1
                return name;
            }
            if (name.equals(slot.key)) {
                l1[hash & L1_MASK] = slot; // promote to L1
                return slot.key;
            }
        }
        // All probes occupied — evict first slot
        int s = hash & INTERN_MASK;
        InternSlot newSlot = createInternSlot(name, hash);
        INTERN_SLOTS[s] = newSlot;
        l1[hash & L1_MASK] = newSlot; // promote to L1
        return name;
    }

    private static InternSlot createInternSlot(String name, int hash) {
        byte[] keyBytes = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int qlen = keyBytes.length;
        if (qlen < 8) {
            return new InternSlot(name, keyBytes, hash, packShortBytes(keyBytes, 0, qlen), 0L, qlen);
        }
        long w0 = SwarUtil.loadLong(keyBytes, 0);
        long wLast = SwarUtil.loadLong(keyBytes, qlen - 8);
        return new InternSlot(name, keyBytes, hash, w0, wLast, qlen);
    }

    private static InternSlot findJsonKeySlot(String key) {
        int strIdx = mix(key.hashCode()) & INTERN_MASK;
        InternSlot fast = JSON_KEY_SLOTS[strIdx];
        if (fast != null && fast.key == key) return fast;

        int hash = hashKeyString(key);
        InternSlot[] l1 = INTERN_L1.get();
        for (int p = 0; p < L1_MAX_PROBES; p++) {
            InternSlot cached = l1[(hash + p) & L1_MASK];
            if (cached != null && cached.key == key) {
                JSON_KEY_SLOTS[strIdx] = cached;
                return cached;
            }
        }
        for (int probe = 0; probe < INTERN_MAX_PROBES; probe++) {
            int s = (hash + probe) & INTERN_MASK;
            InternSlot slot = INTERN_SLOTS[s];
            if (slot == null) break;
            if (slot.key == key) {
                l1[hash & L1_MASK] = slot;
                JSON_KEY_SLOTS[strIdx] = slot;
                return slot;
            }
        }
        return null;
    }

    /**
     * Look up the pre-computed JSON key form for an interned field name.
     * Returns {@code "\"key\":"} if the key is in the intern cache, or null
     * if it's not interned or was evicted by a hash collision.
     * <p>
     * The caller must pass a key that was returned by {@link #internFieldName}
     * or one of the {@code parseAndInternKey} methods. Reference equality
     * is used for the cache check (no content comparison).
     */
    public static String internedJsonKey(String key) {
        InternSlot slot = findJsonKeySlot(key);
        return slot != null ? jsonKeyOf(slot) : null;
    }

    /**
     * Look up the pre-computed JSON key form as UTF-8 bytes for an interned field name.
     * Returns the byte form of {@code "\"key\":"} if interned, or null otherwise.
     */
    static byte[] internedJsonKeyBytes(String key) {
        InternSlot slot = findJsonKeySlot(key);
        return slot != null ? jsonKeyBytesOf(slot) : null;
    }

    /** Build the JSON serialization form for an object key: {@code "\"key\":"}. */
    private static String buildJsonKey(String name) {
        // Check if key needs escaping (rare for field names)
        boolean clean = true;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '"' || c == '\\' || c < 0x20) {
                clean = false;
                break;
            }
        }
        if (clean) {
            return "\"" + name + "\":";
        }
        // Rare: field name needs escaping
        var sb = new StringBuilder(name.length() + 4);
        sb.append('"');
        JqString.escapeJson(name, sb);
        sb.append("\":");
        return sb.toString();
    }

    private static final ThreadLocal<StringBuilder> SERIALIZER_BUFFER =
            ThreadLocal.withInitial(() -> new StringBuilder(SERIALIZE_BUFFER_INIT));

    private static final ThreadLocal<BytOutput> BYTE_SERIALIZER_BUFFER =
            ThreadLocal.withInitial(() -> new BytOutput(SERIALIZE_BUFFER_INIT));

    // Only the uncommon number fallback uses this buffer. Bound retention so
    // one unusually long literal does not enlarge every subsequent parse.
    private static final int MAX_NUMBER_BUFFER_CHARS = 4096;
    private static final ThreadLocal<char[]> NUMBER_BUFFER =
            ThreadLocal.withInitial(() -> new char[64]);

    /**
     * Spread hash bits before masking. Similar field names (e.g. "...-cpu0", "...-cpu1")
     * differ only in low bits of the polynomial hash, which clusters them into adjacent
     * slots and fills linear-probe windows.
     */
    private static int mix(int h) {
        h *= 0x9E3779B1;
        return h ^ (h >>> 16);
    }

    private JqValues() {}

    /**
     * Append a JSON-quoted, escaped string to a StringBuilder.
     * Writes the opening quote, the escaped content, and the closing quote.
     * Null values are written as the JSON literal {@code null} (unquoted).
     *
     * <p>Used by generated mapping classes for direct-to-JSON serialization
     * without building intermediate JqValue objects.</p>
     *
     * @param sb the target StringBuilder
     * @param value the string to write (may be null)
     */
    public static void appendJsonString(StringBuilder sb, String value) {
        if (value == null) {
            sb.append("null");
            return;
        }
        sb.append('"');
        JqString.escapeJson(value, sb);
        sb.append('"');
    }

    /**
     * Append a {@link Character} as JSON to a StringBuilder.
     * Null renders as the JSON literal {@code null} (unquoted),
     * matching JqValue tree serialization.
     *
     * @param sb the target StringBuilder
     * @param value the character to write (may be null)
     */
    public static void appendJsonString(StringBuilder sb, Character value) {
        if (value == null) {
            sb.append("null");
            return;
        }
        appendJsonString(sb, String.valueOf((char) value));
    }

    /**
     * Append a double to a StringBuilder in jq's plain notation.
     * Integral values serialize without a decimal point (3.0 becomes "3"),
     * matching {@link JqNumber} tree serialization exactly.
     *
     * @param sb the target StringBuilder
     * @param value the double to write
     */
    public static void appendJsonDouble(StringBuilder sb, double value) {
        JqNumber.appendDouble(sb, value);
    }

    /**
     * Append a boxed {@link Double} as JSON, rendering null as the
     * JSON literal {@code null}.
     *
     * @param sb the target StringBuilder
     * @param value the double to write (may be null)
     */
    public static void appendJsonDouble(StringBuilder sb, Double value) {
        if (value == null) {
            sb.append("null");
            return;
        }
        JqNumber.appendDouble(sb, (double) value);
    }

    /**
     * Append a float as JSON in jq's plain notation.
     *
     * @param sb the target StringBuilder
     * @param value the float to write
     */
    public static void appendJsonDouble(StringBuilder sb, float value) {
        JqNumber.appendDouble(sb, (double) value);
    }

    /**
     * Append a boxed {@link Float} as JSON, rendering null as the
     * JSON literal {@code null}.
     *
     * @param sb the target StringBuilder
     * @param value the float to write (may be null)
     */
    public static void appendJsonDouble(StringBuilder sb, Float value) {
        if (value == null) {
            sb.append("null");
            return;
        }
        JqNumber.appendDouble(sb, (double) value);
    }

    /**
     * Append a {@link java.math.BigDecimal} as JSON.
     * Null renders as the JSON literal {@code null}. Non-null values use
     * {@link JqNumber} formatting (trailing-zero stripping), matching tree
     * serialization exactly.
     *
     * @param sb the target StringBuilder
     * @param value the decimal to write (may be null)
     */
    public static void appendJsonDecimal(StringBuilder sb, java.math.BigDecimal value) {
        if (value == null) {
            sb.append("null");
            return;
        }
        JqNumber.of(value).appendTo(sb);
    }

    /**
     * Append a {@link JqValue} as JSON, rendering a null reference as the
     * JSON literal {@code null} (record fields of JqValue type may hold null
     * when populated reflectively or via converters).
     *
     * @param sb the target StringBuilder
     * @param value the value to write (may be null)
     */
    public static void appendJqValue(StringBuilder sb, JqValue value) {
        if (value == null) {
            sb.append("null");
            return;
        }
        value.appendTo(sb);
    }

    /**
     * Append a JSON-quoted, escaped string to a {@link BytOutput} buffer.
     * Null renders as the JSON literal {@code null} (unquoted).
     *
     * @param out the target byte buffer
     * @param value the string to write (may be null)
     */
    public static void appendJsonString(BytOutput out, String value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        out.writeJsonString(value);
    }

    /**
     * Append a {@link Character} as JSON bytes.
     * Null renders as the JSON literal {@code null} (unquoted).
     *
     * @param out the target byte buffer
     * @param value the character to write (may be null)
     */
    public static void appendJsonString(BytOutput out, Character value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        out.writeJsonString(String.valueOf((char) value));
    }

    /**
     * Append a double as JSON bytes in jq's plain notation.
     *
     * @param out the target byte buffer
     * @param value the double to write
     */
    public static void appendJsonDouble(BytOutput out, double value) {
        out.writeDouble(value);
    }

    /**
     * Append a boxed {@link Double} as JSON bytes, rendering null as the
     * JSON literal {@code null}.
     *
     * @param out the target byte buffer
     * @param value the double to write (may be null)
     */
    public static void appendJsonDouble(BytOutput out, Double value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        out.writeDouble((double) value);
    }

    /**
     * Append a float as JSON bytes in jq's plain notation.
     *
     * @param out the target byte buffer
     * @param value the float to write
     */
    public static void appendJsonDouble(BytOutput out, float value) {
        out.writeDouble((double) value);
    }

    /**
     * Append a boxed {@link Float} as JSON bytes, rendering null as the
     * JSON literal {@code null}.
     *
     * @param out the target byte buffer
     * @param value the float to write (may be null)
     */
    public static void appendJsonDouble(BytOutput out, Float value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        out.writeDouble((double) value);
    }

    /**
     * Append a {@link java.math.BigDecimal} as JSON bytes.
     * Null renders as the JSON literal {@code null}. Non-null values use
     * {@link JqNumber} formatting, matching tree serialization exactly.
     *
     * @param out the target byte buffer
     * @param value the decimal to write (may be null)
     */
    public static void appendJsonDecimal(BytOutput out, java.math.BigDecimal value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        JqNumber.of(value).appendToBytes(out);
    }

    /**
     * Append a boxed {@link Integer} as JSON bytes, rendering null as the
     * JSON literal {@code null}.
     *
     * @param out the target byte buffer
     * @param value the integer to write (may be null)
     */
    public static void appendJsonLong(BytOutput out, Integer value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        out.writeLong((long) value);
    }

    /**
     * Append a boxed {@link Long} as JSON bytes, rendering null as the
     * JSON literal {@code null}.
     *
     * @param out the target byte buffer
     * @param value the long to write (may be null)
     */
    public static void appendJsonLong(BytOutput out, Long value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        out.writeLong((long) value);
    }

    /**
     * Append a boxed {@link Short} as JSON bytes, rendering null as the
     * JSON literal {@code null}.
     *
     * @param out the target byte buffer
     * @param value the short to write (may be null)
     */
    public static void appendJsonLong(BytOutput out, Short value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        out.writeLong((long) value);
    }

    /**
     * Append a boxed {@link Byte} as JSON bytes, rendering null as the
     * JSON literal {@code null}.
     *
     * @param out the target byte buffer
     * @param value the byte to write (may be null)
     */
    public static void appendJsonLong(BytOutput out, Byte value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        out.writeLong((long) value);
    }

    /**
     * Append a boxed {@link Boolean} as JSON bytes, rendering null as the
     * JSON literal {@code null}.
     *
     * @param out the target byte buffer
     * @param value the boolean to write (may be null)
     */
    public static void appendJsonBoolean(BytOutput out, Boolean value) {
        if (value == null) {
            out.writeNull();
        } else if (value) {
            out.writeTrue();
        } else {
            out.writeFalse();
        }
    }

    /**
     * Append a {@link JqValue} as JSON bytes, rendering a null reference as
     * the JSON literal {@code null}.
     *
     * @param out the target byte buffer
     * @param value the value to write (may be null)
     */
    public static void appendJqValue(BytOutput out, JqValue value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        value.appendToBytes(out);
    }

    /**
     * Return the thread-local byte buffer for JSON serialization.
     * The caller must hand the buffer to {@link #releaseByteBuffer(BytOutput)}
     * or {@link #writeByteBuffer(BytOutput, java.io.OutputStream)} after use.
     *
     * @return a reset BytOutput ready for use
     */
    public static BytOutput acquireByteBuffer() {
        BytOutput out = BYTE_SERIALIZER_BUFFER.get();
        out.reset();
        return out;
    }

    // Provisional #207 overloads for generated char-buffer writers.
    public static void appendJsonString(CharOutput out, String value) {
        out.appendJsonString(value);
    }

    public static void appendJsonString(CharOutput out, Character value) {
        out.appendJsonString(value == null ? null : String.valueOf((char) value));
    }

    public static void appendJsonDouble(CharOutput out, double value) {
        out.appendDouble(value);
    }

    public static void appendJsonDouble(CharOutput out, float value) {
        out.appendDouble(value);
    }

    public static void appendJsonDouble(CharOutput out, Double value) {
        if (value == null) out.append("null");
        else out.appendDouble(value);
    }

    public static void appendJsonDouble(CharOutput out, Float value) {
        if (value == null) out.append("null");
        else out.appendDouble(value);
    }

    public static void appendJsonDecimal(CharOutput out, java.math.BigDecimal value) {
        if (value == null) out.append("null");
        else out.appendValue(JqNumber.of(value));
    }

    public static void appendJqValue(CharOutput out, JqValue value) {
        if (value == null) {
            out.append("null");
            return;
        }
        out.appendValue(value);
    }

    /** Provisional #207 Writer route with exception-safe buffer release. */
    public static void serializeBufferedTo(JqValue value, Writer writer) throws IOException {
        try (CharOutput out = CharOutput.acquire()) {
            out.appendValue(value);
            out.writeTo(writer);
        }
    }

    /**
     * Release the thread-local byte buffer, returning its contents as a
     * freshly allocated array (safe ownership transfer — the thread-local
     * buffer is never aliased to the caller).
     *
     * @param out the buffer previously obtained from {@link #acquireByteBuffer()}
     * @return the serialized JSON bytes
     */
    public static byte[] releaseByteBuffer(BytOutput out) {
        byte[] result = java.util.Arrays.copyOf(out.buf, out.pos);
        if (out.buf.length > SERIALIZE_BUFFER_MAX_RETAINED) {
            BYTE_SERIALIZER_BUFFER.set(new BytOutput(SERIALIZE_BUFFER_INIT));
        }
        return result;
    }

    /**
     * Write the contents of a byte buffer to an OutputStream without copying,
     * then perform the thread-local retention check.
     *
     * @param out the buffer previously obtained from {@link #acquireByteBuffer()}
     * @param os the target stream
     * @throws java.io.IOException if the stream write fails
     */
    public static void writeByteBuffer(BytOutput out, java.io.OutputStream os) throws java.io.IOException {
        os.write(out.buf, 0, out.pos);
        if (out.buf.length > SERIALIZE_BUFFER_MAX_RETAINED) {
            BYTE_SERIALIZER_BUFFER.set(new BytOutput(SERIALIZE_BUFFER_INIT));
        }
    }

    /**
     * Return the thread-local byte buffer without writing anything, applying
     * the same retention cap as {@link #writeByteBuffer(BytOutput, java.io.OutputStream)}.
     * Use when serialization fails mid-buffer: an oversized buffer must not
     * stay retained just because the response never completed.
     *
     * @param out the buffer previously obtained from {@link #acquireByteBuffer()}
     */
    public static void discardByteBuffer(BytOutput out) {
        if (out.buf.length > SERIALIZE_BUFFER_MAX_RETAINED) {
            BYTE_SERIALIZER_BUFFER.set(new BytOutput(SERIALIZE_BUFFER_INIT));
        }
    }

    /**
     * Return the thread-local StringBuilder for JSON serialization.
     * The caller must call {@link #releaseSerializerBuffer(StringBuilder)} after use.
     *
     * <p>Used by generated mapping classes and JqMapper for direct-to-JSON
     * serialization without allocating a new StringBuilder per call.</p>
     *
     * @return a reset StringBuilder ready for use
     */
    public static StringBuilder acquireSerializerBuffer() {
        StringBuilder sb = SERIALIZER_BUFFER.get();
        sb.setLength(0);
        return sb;
    }

    /**
     * Release the thread-local StringBuilder after use.
     * If the buffer grew beyond the retention limit, replaces it with a fresh buffer.
     *
     * @param sb the StringBuilder previously obtained from {@link #acquireSerializerBuffer()}
     * @return the serialized JSON string
     */
    public static String releaseSerializerBuffer(StringBuilder sb) {
        String result = sb.toString();
        if (sb.capacity() > SERIALIZE_BUFFER_MAX_RETAINED) {
            SERIALIZER_BUFFER.set(new StringBuilder(SERIALIZE_BUFFER_INIT));
        }
        return result;
    }

    /**
     * Serialize a JqValue to a JSON string using a thread-local StringBuilder.
     * The buffer is reused across calls on the same thread, eliminating per-call
     * StringBuilder allocation. For nested structures, {@link JqValue#appendTo}
     * writes directly into the shared buffer without intermediate allocations.
     * <p>
     * If the buffer grows beyond 1MB (e.g., for a 14MB document), it is replaced
     * with a fresh buffer after serialization to avoid retaining excessive memory.
     */
    public static String serialize(JqValue value) {
        StringBuilder sb = SERIALIZER_BUFFER.get();
        sb.setLength(0);
        // Pre-size the buffer to avoid repeated doubling during serialization.
        // estimatedSizeInBytes() returns the source byte length for parsed values,
        // which is a good approximation of the serialized output size.
        int estimate = value.estimatedSizeInBytes();
        if (estimate > 1 && estimate > sb.capacity()) {
            sb.ensureCapacity(estimate);
        }
        value.appendTo(sb);
        String result = sb.toString();
        if (sb.capacity() > SERIALIZE_BUFFER_MAX_RETAINED) {
            SERIALIZER_BUFFER.set(new StringBuilder(SERIALIZE_BUFFER_INIT));
        }
        return result;
    }

    /**
     * Serialize a JqValue directly to a Writer without constructing an intermediate String.
     * Uses the thread-local StringBuilder as a buffer, then writes its contents directly
     * to the Writer via {@link Writer#append(CharSequence)}, avoiding the {@code toString()}
     * copy that {@link #serialize(JqValue)} performs.
     */
    public static void serializeTo(JqValue value, Writer writer) throws IOException {
        StringBuilder sb = SERIALIZER_BUFFER.get();
        sb.setLength(0);
        int estimate = value.estimatedSizeInBytes();
        if (estimate > 1 && estimate > sb.capacity()) {
            sb.ensureCapacity(estimate);
        }
        value.appendTo(sb);
        writer.append(sb);
        if (sb.capacity() > SERIALIZE_BUFFER_MAX_RETAINED) {
            SERIALIZER_BUFFER.set(new StringBuilder(SERIALIZE_BUFFER_INIT));
        }
    }

    /**
     * Serialize a JqValue directly to an OutputStream as UTF-8 bytes.
     * Uses the direct byte serialization path — no intermediate String or StringBuilder.
     * Deferred-bytes string values are copied as raw bytes (zero encoding overhead).
     */
    public static void serializeTo(JqValue value, OutputStream out) throws IOException {
        SerializedBytes result = serializeToByteOutput(value);
        out.write(result.data, 0, result.length);
    }

    /**
     * Serialize a JqValue directly to a UTF-8 byte array.
     * This is the most efficient serialization path — no intermediate String allocation.
     *
     * <p>Key optimizations vs {@code toJsonString().getBytes(UTF_8)}:</p>
     * <ul>
     *   <li>Deferred-bytes string values copy raw source bytes (zero UTF-8 encoding)</li>
     *   <li>Interned field names use pre-computed byte forms</li>
     *   <li>Numbers serialize directly to ASCII bytes (no StringBuilder)</li>
     *   <li>Thread-local byte buffer reused across calls</li>
     *   <li>Only one allocation: the final result {@code byte[]}</li>
     * </ul>
     *
     * @param value the JqValue to serialize
     * @return UTF-8 encoded JSON byte array
     */
    public static byte[] serializeToBytes(JqValue value) {
        int estimate = value.estimatedSizeInBytes();
        if (estimate > 1) {
            // Known size — allocate exact buffer, serialize into it.
            // If the estimate is exact (common for parse→serialize pass-through),
            // the buffer IS the result — zero copy.
            BytOutput out = new BytOutput(new byte[estimate]);
            value.appendToBytes(out);
            if (out.pos == out.buf.length) {
                return out.buf; // exact fit — no copy
            }
            return out.toByteArray(); // estimate was off — trim
        }
        // Unknown size — use thread-local with copy
        BytOutput out = BYTE_SERIALIZER_BUFFER.get();
        out.reset();
        value.appendToBytes(out);
        byte[] result = out.toByteArray();
        if (out.buf.length > SERIALIZE_BUFFER_MAX_RETAINED) {
            BYTE_SERIALIZER_BUFFER.set(new BytOutput(SERIALIZE_BUFFER_INIT));
        }
        return result;
    }

    /**
     * Result of serializing a JqValue to bytes without a final array copy.
     * The {@code data} array may be larger than {@code length} — callers must
     * only read bytes {@code data[0..length-1]}.
     *
     * <p>Use this to avoid the defensive copy that {@link #serializeToBytes(JqValue)}
     * performs for exact-size trimming. Designed for JDBC {@code setBinaryStream}
     * and streaming I/O where the caller can provide an offset+length.</p>
     *
     * @param data   the byte array containing the serialized JSON (may be oversized)
     * @param length the number of valid bytes in {@code data}
     */
    public record SerializedBytes(byte[] data, int length) {}

    /**
     * Serialize a JqValue to a byte buffer without final array copy.
     * Returns a {@link SerializedBytes} containing the raw buffer and valid length.
     *
     * <p>For values with known size ({@link JqValue#estimatedSizeInBytes()} > 1),
     * allocates a pre-sized buffer. For others, uses the thread-local buffer and
     * copies (same as {@link #serializeToBytes(JqValue)}).</p>
     *
     * @param value the JqValue to serialize
     * @return buffer and length — the buffer may be larger than length
     */
    public static SerializedBytes serializeToByteOutput(JqValue value) {
        int estimate = value.estimatedSizeInBytes();
        if (estimate > 1) {
            // Known size — allocate exact buffer, serialize into it
            BytOutput out = new BytOutput(new byte[estimate]);
            value.appendToBytes(out);
            return new SerializedBytes(out.buf, out.pos);
        }
        // Unknown size — serialize and copy (can't return thread-local buffer)
        byte[] result = serializeToBytes(value);
        return new SerializedBytes(result, result.length);
    }

    // ========================================================================
    //  Pretty-print serialization
    // ========================================================================

    private static final String INDENT = "  ";

    /**
     * Serialize a JqValue to an indented, human-readable JSON string.
     * Uses 2-space indentation. Scalars produce compact output (same as {@link JqValue#toJsonString()}).
     * Objects and arrays are formatted with newlines and indentation.
     *
     * <p>This method is intended for export files, debugging, and CLI output.
     * For performance-sensitive serialization, use {@link JqValue#toJsonString()} instead.</p>
     */
    public static String toPrettyJsonString(JqValue value) {
        return toPrettyJsonString(value, PrettyPrintOptions.DEFAULT);
    }

    /**
     * Serialize a JqValue to an indented, human-readable JSON string with explicit style control.
     *
     * @param value   the JqValue to serialize
     * @param options the output style (separator, array layout, escaping policy)
     * @return the formatted JSON string
     * @see PrettyPrintOptions
     */
    public static String toPrettyJsonString(JqValue value, PrettyPrintOptions options) {
        java.util.Objects.requireNonNull(options, "options");
        if (value.isScalar()) {
            if (value instanceof JqString s
                    && options.escaping() == PrettyPrintOptions.Escaping.STRICT) {
                StringBuilder sb = new StringBuilder(s.stringValue().length() + 16);
                sb.append('"');
                JqString.escapeJson(s.stringValue(), sb, options.escaping());
                sb.append('"');
                return sb.toString();
            }
            return value.toJsonString();
        }
        StringBuilder sb = SERIALIZER_BUFFER.get();
        sb.setLength(0);
        appendPretty(value, sb, 0, options);
        String result = sb.toString();
        if (sb.capacity() > SERIALIZE_BUFFER_MAX_RETAINED) {
            SERIALIZER_BUFFER.set(new StringBuilder(SERIALIZE_BUFFER_INIT));
        }
        return result;
    }

    private static void appendPretty(JqValue value, StringBuilder sb, int depth, PrettyPrintOptions options) {
        switch (value) {
            case JqObject obj -> {
                if (obj.size() == 0) { sb.append(options.emptyObject()); return; }
                sb.append("{\n");
                boolean first = true;
                for (var entry : obj.objectValue().entrySet()) {
                    if (!first) sb.append(",\n");
                    first = false;
                    appendIndent(sb, depth + 1);
                    sb.append('"');
                    JqString.escapeJson(entry.getKey(), sb, options.escaping());
                    sb.append('"');
                    sb.append(options.separator().text());
                    appendPretty(entry.getValue(), sb, depth + 1, options);
                }
                sb.append('\n');
                appendIndent(sb, depth);
                sb.append('}');
            }
            case JqArray arr -> {
                if (arr.size() == 0) { sb.append(options.emptyArray()); return; }
                if (options.arrayStyle() == PrettyPrintOptions.ArrayStyle.FLOW) {
                    sb.append("[ ");
                    for (int i = 0; i < arr.size(); i++) {
                        if (i > 0) sb.append(", ");
                        // FLOW arrays are transparent to nesting (Jackson parity):
                        // elements render at the array's depth, not depth+1.
                        appendPretty(arr.get(i), sb, depth, options);
                    }
                    sb.append(" ]");
                    return;
                }
                sb.append("[\n");
                for (int i = 0; i < arr.size(); i++) {
                    if (i > 0) sb.append(",\n");
                    appendIndent(sb, depth + 1);
                    appendPretty(arr.get(i), sb, depth + 1, options);
                }
                sb.append('\n');
                appendIndent(sb, depth);
                sb.append(']');
            }
            case JqString s -> {
                sb.append('"');
                JqString.escapeJson(s.stringValue(), sb, options.escaping());
                sb.append('"');
            }
            default -> value.appendTo(sb);
        }
    }

    private static void appendIndent(StringBuilder sb, int depth) {
        for (int i = 0; i < depth; i++) sb.append(INDENT);
    }

    /** Mutable parser state — avoids int[] indirection on every character access. */
    private static final class JsonReader {
        final String json;
        final int len;
        int pos;
        // Maximum tolerated nesting depth (configurable strict option;
        // defaults to MAX_PARSE_DEPTH so lenient parsing is unchanged).
        int maxDepth = MAX_PARSE_DEPTH;
        // Lone-surrogate policy for strict strings (REPLACE opt-in).
        boolean loneReplace;
        // Key sharing: track previous object's keys for schema detection.
        // When consecutive objects have the same interned keys (reference equality),
        // share the keys[] array to reduce heap pressure and improve L1 cache locality.
        String[] previousKeys;
        // Second-level schema cache, checked when previousKeys misses. Objects complete in
        // post-order, so for nested schemas the previous completed object is never the same
        // schema and a one-entry cache never hits. Mirrors JsonByteReader.schemaCache.
        private static final int SCHEMA_CACHE_SIZE = 8;
        // Allocated on first use, not in the constructor: small documents
        // never need either table.
        private String[][] schemaCache;
        private int schemaCacheNext;
        // Per-depth scratch buffers for objects with more than 8 members. The member count
        // is unknown until '}', so the arrays must grow; growing them fresh per object is
        // the doubling garbage this avoids. Keys at 2*depth, values at 2*depth+1.
        // A buffer is dropped once its unused slack exceeds MAX_SCRATCH_SLACK, which bounds
        // retained waste per depth without assuming anything about object sizes.
        private static final int MAX_SCRATCH_SLACK = 1024;
        private Object[][] scratch;

        JsonReader(String json) {
            this.json = json;
            this.len = json.length();
            this.pos = 0;
        }

        char peek() { return json.charAt(pos); }
        char advance() { return json.charAt(pos++); }

        void skipWs() {
            int p = pos;
            final int l = len;
            final String s = json;
            while (p < l) {
                char c = s.charAt(p);
                if (c != ' ' && c != '\n' && c != '\r' && c != '\t') break;
                p++;
            }
            pos = p;
        }

        String[] growKeys(int depth, String[] keys, int count) {
            Object[][] table = scratch;
            if (table == null) {
                table = new Object[32][];
                scratch = table;
            }
            if (2 * depth + 1 >= table.length) {
                table = java.util.Arrays.copyOf(table, Math.max(2 * depth + 2, table.length * 2));
                scratch = table;
            }
            String[] k = (String[]) table[2 * depth];
            if (k == null || k.length < count * 2) {
                k = new String[Math.max(count * 2, 32)];
                table[2 * depth] = k;
            }
            System.arraycopy(keys, 0, k, 0, count);
            return k;
        }

        JqValue[] growValues(int depth, JqValue[] values, int count) {
            // growKeys runs first at the same depth, so the table exists
            // and is already sized; only the null case needs handling.
            Object[][] table = scratch;
            if (table == null) {
                table = new Object[32][];
                scratch = table;
            }
            JqValue[] v = (JqValue[]) table[2 * depth + 1];
            if (v == null || v.length < count * 2) {
                v = new JqValue[Math.max(count * 2, 32)];
                table[2 * depth + 1] = v;
            }
            System.arraycopy(values, 0, v, 0, count);
            return v;
        }

        void releaseScratchIfWasteful(int depth, int capacity, int count) {
            Object[][] table = scratch;
            // Only runs for objects past the small inline capacity, which
            // always grew the table first; the guard is purely defensive.
            if (table == null) return;
            if (capacity - count > MAX_SCRATCH_SLACK) {
                table[2 * depth] = null;
                table[2 * depth + 1] = null;
            }
        }

        String[] findSharedKeys(String[] keys, int count) {
            String[] prev = previousKeys;
            if (prev != null && prev.length == count) {
                int i = 0;
                while (i < count && prev[i] == keys[i]) i++;
                if (i == count) return prev;
            }
            String[][] cache = schemaCache;
            if (cache == null) return null;
            for (String[] c : cache) {
                if (c == null || c.length != count) continue;
                int i = 0;
                while (i < count && c[i] == keys[i]) i++;
                if (i == count) { previousKeys = c; return c; }
            }
            return null;
        }

        void rememberKeys(String[] exactKeys) {
            previousKeys = exactKeys;
            String[][] cache = schemaCache;
            if (cache == null) {
                cache = new String[SCHEMA_CACHE_SIZE][];
                schemaCache = cache;
            }
            cache[schemaCacheNext] = exactKeys;
            schemaCacheNext = (schemaCacheNext + 1) & (SCHEMA_CACHE_SIZE - 1);
        }
    }

    // ========================================================================
    //  Recursive Java type bridge
    // ========================================================================

    /**
     * Recursively convert a plain Java object to a JqValue.
     * <ul>
     *   <li>{@code null} → {@link JqNull#NULL}</li>
     *   <li>{@link JqValue} → returned as-is (passthrough, avoids double-wrapping)</li>
     *   <li>{@link Map} → {@link JqObject} (via builder, insertion order preserved for {@link LinkedHashMap})</li>
     *   <li>{@link List} → {@link JqArray} (recursively converted)</li>
     *   <li>{@link String} → {@link JqString}</li>
     *   <li>{@link Number} → {@link JqNumber} (integral values promoted to long-backed)</li>
     *   <li>{@link Boolean} → {@link JqBoolean}</li>
     *   <li>Other types → {@link JqString} via {@code toString()} (fallback)</li>
     * </ul>
     *
     * <p>This is the inverse of {@link JqValue#toJavaObject()}.</p>
     *
     * @param value the Java object to convert
     * @return the corresponding JqValue, never null ({@code null} input returns {@link JqNull#NULL})
     */
    @SuppressWarnings("unchecked")
    public static JqValue fromJavaObject(Object value) {
        if (value == null) return JqNull.NULL;
        if (value instanceof JqValue jv) return jv;
        if (value instanceof String s) return JqString.of(s);
        if (value instanceof Number n) return JqNumber.of(n);
        if (value instanceof Boolean b) return JqBoolean.of(b);
        if (value instanceof Map<?, ?> map) {
            var builder = JqObject.builder(map.size());
            for (var entry : map.entrySet()) {
                builder.put(String.valueOf(entry.getKey()), fromJavaObject(entry.getValue()));
            }
            return builder.build();
        }
        if (value instanceof List<?> list) {
            JqValue[] elements = new JqValue[list.size()];
            for (int i = 0; i < list.size(); i++) {
                elements[i] = fromJavaObject(list.get(i));
            }
            return JqArray.of(elements);
        }
        // Fallback: serialize to string
        return JqString.of(value.toString());
    }

    // ========================================================================
    //  Type structure (schema inference)
    // ========================================================================

    /**
     * Compute a type-structure schema from a JqValue tree.
     * Replaces leaf values with their type names, preserving the object/array structure.
     *
     * <p>Type mapping:</p>
     * <ul>
     *   <li>{@code null} → {@code "null"}</li>
     *   <li>{@code boolean} → {@code "boolean"}</li>
     *   <li>integral number → {@code "integer"}</li>
     *   <li>floating-point number → {@code "number"}</li>
     *   <li>{@code string} → {@code "string"}</li>
     *   <li>object → recurse, preserving keys</li>
     *   <li>array → recurse, merging element schemas into a single representative</li>
     * </ul>
     *
     * <p>Example: {@code {"name":"Alice","age":30,"scores":[95,87]}}
     * → {@code {"name":"string","age":"integer","scores":["integer"]}}</p>
     *
     * @param value the value to compute the type structure for
     * @return a JqValue tree where all leaf values are replaced by type name strings
     */
    public static JqValue typeStructure(JqValue value) {
        return switch (value) {
            case JqNull ignored -> JqString.of("null");
            case JqBoolean ignored -> JqString.of("boolean");
            case JqNumber n -> JqString.of(n.isIntegral() ? "integer" : "number");
            case JqString ignored -> JqString.of("string");
            case JqArray arr -> {
                if (arr.size() == 0) yield JqArray.EMPTY;
                JqValue elementSchema = typeStructure(arr.get(0));
                for (int i = 1; i < arr.size(); i++) {
                    elementSchema = mergeTypeStructures(elementSchema, typeStructure(arr.get(i)));
                }
                yield JqArray.of(elementSchema);
            }
            case JqObject obj -> {
                var builder = JqObject.builder(obj.size());
                obj.forEach((key, val) -> builder.put(key, typeStructure(val)));
                yield builder.build();
            }
        };
    }

    /**
     * Merge two type-structure schemas into a combined schema.
     * Used to build a unified type structure from multiple JSON documents.
     *
     * <p>Merge rules:</p>
     * <ul>
     *   <li>Identical structures → return as-is</li>
     *   <li>Both objects → merge keys recursively (union of keys)</li>
     *   <li>Both arrays → merge representative element schemas</li>
     *   <li>{@code "integer"} + {@code "number"} → {@code "number"} (widening promotion)</li>
     *   <li>Incompatible leaf types → keep first</li>
     * </ul>
     *
     * @param a the first type structure
     * @param b the second type structure
     * @return the merged type structure
     */
    public static JqValue mergeTypeStructures(JqValue a, JqValue b) {
        if (a.equals(b)) return a;
        // Both objects: merge keys recursively
        if (a instanceof JqObject objA && b instanceof JqObject objB) {
            var builder = JqObject.builder(objA.size() + objB.size());
            objA.forEach((key, val) -> {
                if (objB.has(key)) {
                    builder.put(key, mergeTypeStructures(val, objB.get(key)));
                } else {
                    builder.put(key, val);
                }
            });
            objB.forEach((key, val) -> {
                if (!objA.has(key)) {
                    builder.put(key, val);
                }
            });
            return builder.build();
        }
        // Both arrays: merge representative element schemas
        if (a instanceof JqArray arrA && b instanceof JqArray arrB) {
            if (arrA.size() == 0) return b;
            if (arrB.size() == 0) return a;
            return JqArray.of(mergeTypeStructures(arrA.get(0), arrB.get(0)));
        }
        // Type promotion: "integer" + "number" → "number"
        if (a instanceof JqString sa && b instanceof JqString sb) {
            String ta = sa.stringValue();
            String tb = sb.stringValue();
            if (("integer".equals(ta) && "number".equals(tb)) ||
                    ("number".equals(ta) && "integer".equals(tb))) {
                return JqString.of("number");
            }
        }
        // Incompatible types at same path — keep first
        return a;
    }

    // ========================================================================
    //  JSON parsing
    // ========================================================================

    /**
     * Threshold below which {@code parse(String)} delegates to the byte[]-based
     * parser via {@code getBytes(UTF_8)}. Below this size, the copy cost is
     * negligible and the byte parser's SWAR scanning + deferred-bytes strings
     * provide better overall performance. Above this size, the char-based parser
     * avoids the large byte array allocation.
     *
     * <p>The byte delegation also avoids {@code String.charAt()} calls that are
     * vulnerable to C2 profile pollution (see issue #68, #69).</p>
     */
    private static final int BYTE_DELEGATION_THRESHOLD = Integer.MAX_VALUE; // always delegate to byte path

    /**
     * Parse a JSON value from a String.
     *
     * <p>For strings up to 64 KB, delegates to the byte[]-based parser via
     * {@code getBytes(UTF_8)}. The byte parser uses SWAR scanning, byte-based
     * field name interning, and produces deferred-bytes strings with zero-copy
     * serialization support. This also avoids {@code String.charAt()} calls
     * that are vulnerable to C2 profile pollution (see issue #68, #69).</p>
     *
     * <p>For larger strings, uses the char-based parser directly to avoid
     * allocating a large byte array copy.</p>
     *
     * <p>Lenient contract: duplicate object keys are kept as-is.
     * Use {@link #parseStrict} to reject them.</p>
     */
    public static JqValue parse(String json) {
        if (json.length() <= BYTE_DELEGATION_THRESHOLD) {
            return parse(json.getBytes(StandardCharsets.UTF_8));
        }
        // Large string: use char-based parser to avoid large byte[] allocation
        json = json.trim();
        // Strip UTF-8 BOM if present
        if (!json.isEmpty() && json.charAt(0) == '\uFEFF') {
            json = json.substring(1);
        }
        var reader = new JsonReader(json);
        JqValue result = parseValue(reader, 0);
        setSourceLength(result, json.length());
        return result;
    }

    /**
     * Strict parse: requires the entire string to be a single valid JSON value.
     * Unlike {@link #parse(String)}, rejects trailing commas, missing values,
     * truncated input, non-canonical numbers (leading zeros, dangling
     * fraction/exponent parts), unknown literals ({@code NaN},
     * {@code Infinity}), invalid string escapes, and duplicate object keys,
     * with line/column positions. Used by fromjson; suitable for API responses
     * and files that must fail loudly instead of reading as partial values.
     * Empty input still yields null, matching {@code parse}.
     * Every malformed document surfaces exclusively as
     * {@code IllegalArgumentException} (positions included) — adapters map
     * invalid input by catch-umbrella instead of matching messages.
     */
    public static JqValue parseStrict(String json) {
        return parseStrict(json, ParseOptions.defaults());
    }

    /**
     * Strict parse of a JSON string with configurable options: nesting depth
     * limit, byte-order-mark policy, and raw-NUL policy. Defaults match
     * {@link #parseStrict(String)} (10000 levels, BOMs stripped, NULs
     * allowed); narrowing any of them only rejects more input, never more.
     *
     * @param json    the JSON string to parse
     * @param options the strict-parse options (non-null)
     * @return the parsed value ({@code null} for empty input)
     * @throws IllegalArgumentException with line/column position on malformed
     *         input or policy violation
     * Every malformed document surfaces exclusively as
     * {@code IllegalArgumentException} (positions included) — adapters map
     * invalid input by catch-umbrella instead of matching messages.
     */
    public static JqValue parseStrict(String json, ParseOptions options) {
        if (options.nulPolicy() == ParseOptions.NulPolicy.REJECT) {
            int nul = json.indexOf('\0');
            if (nul >= 0) {
                throw new IllegalArgumentException("NUL character rejected" + lineColOf(json, nul));
            }
        }
        if (json.length() <= BYTE_DELEGATION_THRESHOLD) {
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            return parseStrictBytes(bytes, 0, bytes.length, json, options, null);
        }
        // Large string: use char-based parser
        String trimmed = json.trim();
        if (trimmed.isEmpty()) return JqNull.NULL;
        if (trimmed.charAt(0) == '\uFEFF') {
            if (options.bomPolicy() == ParseOptions.BomPolicy.REJECT) {
                throw new IllegalArgumentException("Byte-order mark (BOM) rejected"
                        + lineColOf(json, firstNonWs(json)));
            }
            trimmed = trimmed.substring(1);
        }
        var reader = new JsonReader(trimmed);
        reader.maxDepth = options.maxDepth();
        reader.loneReplace = options.loneSurrogatePolicy() == ParseOptions.LoneSurrogatePolicy.REPLACE;
        JqValue result = parseValue(reader, 0);
        reader.skipWs();
        if (reader.pos < reader.len) {
            throw new IllegalArgumentException(
                    "Invalid numeric literal at EOF at line 1, column " + reader.len
                            + " (while parsing '" + trimmed + "')");
        }
        return result;
    }

    /**
     * Strict parse of a UTF-8 JSON document: requires the entire input to be
     * a single valid JSON value, with no leniency for trailing commas,
     * missing values, truncated input, non-canonical numbers, unknown
     * literals, or invalid string escapes. See {@link #parseStrict(String)}.
     * Malformed UTF-8 is rejected (unlike {@link #parse(byte[])}, which
     * replaces).
     *
     * @param bytes the UTF-8 JSON document
     * @return the parsed value ({@code null} for empty input)
     * @throws IllegalArgumentException with line/column position on malformed input
     * Every malformed document surfaces exclusively as
     * {@code IllegalArgumentException} (positions included) — adapters map
     * invalid input by catch-umbrella instead of matching messages.
     */
    public static JqValue parseStrict(byte[] bytes) {
        return parseStrict(bytes, ParseOptions.defaults());
    }

    /**
     * Strict parse of a UTF-8 JSON byte array with configurable options:
     * nesting depth limit, byte-order-mark policy, and raw-NUL policy.
     * Defaults match {@link #parseStrict(byte[])} (10000 levels, BOMs
     * stripped, NULs allowed); narrowing any of them only rejects more
     * input, never more.
     *
     * @param bytes   the UTF-8 JSON document
     * @param options the strict-parse options (non-null)
     * @return the parsed value ({@code null} for empty input)
     * @throws IllegalArgumentException with line/column position on malformed
     *         input or policy violation
     * Every malformed document surfaces exclusively as
     * {@code IllegalArgumentException} (positions included) — adapters map
     * invalid input by catch-umbrella instead of matching messages.
     */
    public static JqValue parseStrict(byte[] bytes, ParseOptions options) {
        return parseStrict(bytes, options, null);
    }

    /**
     * Strict-parse a region of a UTF-8 byte array. Same grammar, options,
     * and upfront checks as {@link #parseStrict(byte[], ParseOptions)} —
     * UTF-8 validity and the raw-NUL policy — with positions reported
     * relative to the region.
     */
    public static JqValue parseStrict(byte[] bytes, int offset, int length, ParseOptions options) {
        int bad = Utf8.validate(bytes, offset, length);
        if (bad >= 0) throw utf8Error(bytes, offset, bad);
        if (options.nulPolicy() == ParseOptions.NulPolicy.REJECT) {
            int end = offset + length;
            for (int i = offset; i < end; i++) {
                if (bytes[i] == 0) {
                    StringBuilder sb = new StringBuilder("NUL byte rejected");
                    appendPosition(sb, bytes, offset, i);
                    throw new IllegalArgumentException(sb.toString());
                }
            }
        }
        return parseStrictBytes(bytes, offset, length, null, options, null);
    }

    /**
     * Strict parse of a UTF-8 JSON byte array with a caller-compiled key
     * schema: keys matching the schema by bytes reuse its canonical
     * instances with no hash computation and no table probes; any
     * mismatch falls back to the full interning path per key, and
     * duplicate detection runs unchanged. A null schema behaves exactly
     * like {@link #parseStrict(byte[], ParseOptions)}.
     *
     * @param bytes   the UTF-8 JSON document
     * @param options the strict-parse options (non-null)
     * @param schema  the compiled expected keys, or null for today's behavior
     * @return the parsed value ({@code null} for empty input)
     * @throws IllegalArgumentException with line/column position on malformed
     *         input or policy violation
     * Every malformed document surfaces exclusively as
     * {@code IllegalArgumentException} (positions included) — adapters map
     * invalid input by catch-umbrella instead of matching messages.
     */
    public static JqValue parseStrict(byte[] bytes, ParseOptions options,
                                      CompiledKeys schema) {
        int bad = Utf8.validate(bytes, 0, bytes.length);
        if (bad >= 0) throw utf8Error(bytes, 0, bad);
        if (options.nulPolicy() == ParseOptions.NulPolicy.REJECT) {
            for (int i = 0; i < bytes.length; i++) {
                if (bytes[i] == 0) {
                    StringBuilder sb = new StringBuilder("NUL byte rejected");
                    appendPosition(sb, bytes, 0, i);
                    throw new IllegalArgumentException(sb.toString());
                }
            }
        }
        return parseStrictBytes(bytes, 0, bytes.length, null, options, schema);
    }

    /** Malformed-UTF-8 error with line/column for a byte offset (cold path). */
    private static IllegalArgumentException utf8Error(byte[] bytes, int base, int badOffset) {
        StringBuilder sb = new StringBuilder("Invalid UTF-8");
        appendPosition(sb, bytes, base, badOffset);
        return new IllegalArgumentException(sb.toString());
    }

    /** Append ` at line L, column C` for a byte offset into a helper buffer. */
    private static void appendPosition(StringBuilder sb, byte[] data, int base, int pos) {
        int line = 1;
        int lineStart = Math.max(base, 0);
        int stop = Math.min(pos, data.length);
        for (int i = lineStart; i < stop; i++) {
            if (data[i] == '\n') { line++; lineStart = i + 1; }
        }
        sb.append(" at line ").append(line).append(", column ").append(stop - lineStart + 1);
    }

    /** Byte-based strict parse with trailing content validation. */
    private static JqValue parseStrictBytes(byte[] bytes, int offset, int length,
                                            String originalForError, ParseOptions options,
                                            CompiledKeys schema) {
        int end = offset + length;
        int docStart = offset;
        while (offset < end && isWsByte(bytes[offset])) offset++;
        if (offset >= end) return JqNull.NULL;
        if (end - offset >= 3 && (bytes[offset] & 0xFF) == 0xEF
                && (bytes[offset + 1] & 0xFF) == 0xBB && (bytes[offset + 2] & 0xFF) == 0xBF) {
            if (options.bomPolicy() == ParseOptions.BomPolicy.REJECT) {
                StringBuilder sb = new StringBuilder("Byte-order mark (BOM) rejected");
                appendPosition(sb, bytes, docStart, offset);
                throw new IllegalArgumentException(sb.toString());
            }
            offset += 3;
            while (offset < end && isWsByte(bytes[offset])) offset++;
        }
        if (offset >= end) return JqNull.NULL;
        var reader = new JsonByteReader(bytes, offset, end);
        reader.strict = true;
        reader.base = offset;
        reader.maxDepth = options.maxDepth();
        reader.duplicatePolicy = options.duplicatePolicy();
        reader.loneReplace = options.loneSurrogatePolicy() == ParseOptions.LoneSurrogatePolicy.REPLACE;
        reader.schema = schema;
        JqValue result = parseValueBytes(reader, 0);
        reader.skipWs();
        if (reader.pos < reader.end) {
            String input = originalForError != null ? originalForError.trim() : new String(bytes, StandardCharsets.UTF_8).trim();
            throw new IllegalArgumentException(
                    "Invalid numeric literal at EOF at line 1, column " + input.length()
                            + " (while parsing '" + input + "')");
        }
        return result;
    }

    /**
     * Build a strict-mode parse error with line/column position.
     * Cold path only (throwing already allocates); the backward newline
     * scan costs nothing measurable next to exception construction.
     */
    private static IllegalArgumentException strictError(JsonByteReader r, String msg) {
        StringBuilder sb = new StringBuilder(msg);
        appendPosition(sb, r, r.pos);
        return new IllegalArgumentException(sb.toString());
    }

    /** Append ` at line L, column C` for a byte offset (cold error paths only). */
    private static void appendPosition(StringBuilder sb, JsonByteReader r, int pos) {
        appendPosition(sb, r.data, r.base, Math.min(pos, r.end));
    }

    /**
     * Cold constructor for the single-quote rejection (issue #166): kept
     * out of line so both value dispatches pay only a call-sized arm
     * against the hot-inline budget.
     */
    private static IllegalArgumentException singleQuoteError() {
        return new IllegalArgumentException(
                "Single-quoted strings are not valid JSON; use double quotes");
    }

    /**
     * Cold constructor for the no-progress rejection (issue #182): a value
     * dispatch that consumes no input would loop forever appending junk
     * values until the heap is exhausted (e.g. {@code :}). Kept out of
     * line like {@link #singleQuoteError} so the dispatch loops pay only
     * a compare-sized guard on the hot path.
     */
    private static IllegalArgumentException noProgressError(int offset) {
        return new IllegalArgumentException(
                "Invalid JSON value at offset " + offset);
    }

    /** Index of the first non-whitespace char (cold paths only). */
    private static int firstNonWs(String text) {
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') return i;
            i++;
        }
        return i;
    }

    /** ` at line L, column C` for a char index (cold error paths only). */
    private static String lineColOf(String text, int index) {
        int line = 1;
        int lineStart = 0;
        int stop = Math.min(index, text.length());
        for (int i = 0; i < stop; i++) {
            if (text.charAt(i) == '\n') { line++; lineStart = i + 1; }
        }
        return " at line " + line + ", column " + (stop - lineStart + 1);
    }

    /** Duplicate-key error naming the key and its position (strict mode). */
    private static IllegalArgumentException duplicateKeyError(JsonByteReader r, String key, int keyStart) {
        StringBuilder sb = new StringBuilder("Duplicate key \"");
        sb.append(key.replace("\\", "\\\\").replace("\"", "\\\""));
        sb.append('"');
        appendPosition(sb, r, keyStart);
        return new IllegalArgumentException(sb.toString());
    }

    /** Require an exact literal at the reader position (strict mode). */
    private static void expectLiteral(JsonByteReader r, String literal) {
        for (int i = 0; i < literal.length(); i++) {
            if (r.pos + i >= r.end || (r.data[r.pos + i] & 0xFF) != literal.charAt(i)) {
                throw strictError(r, "Invalid literal, expected '" + literal + "'");
            }
        }
        r.pos += literal.length();
    }

    private static boolean isHexByte(int b) {
        return (b >= '0' && b <= '9') || (b >= 'a' && b <= 'f') || (b >= 'A' && b <= 'F');
    }

    /** Numeric value of an ASCII hex digit (call only after {@link #isHexByte}). */
    private static int hexVal(int b) {
        if (b <= '9') return b - '0';
        if (b <= 'F') return b - 'A' + 10;
        return b - 'a' + 10;
    }

    /**
     * Validate one escape sequence with the reader positioned at the escape
     * character (backslash already consumed). Advances past the sequence,
     * mirroring the lenient path's landing positions on valid input.
     */
    private static void validateEscapeBytes(JsonByteReader r) {
        validateEscapeBytes(r, false);
    }

    /** Strict validation; keys always reject lone surrogates regardless of policy. */
    private static void validateEscapeBytes(JsonByteReader r, boolean forKey) {
        if (r.pos >= r.end) throw strictError(r, "Unterminated escape sequence");
        int e = r.data[r.pos] & 0xFF;
        // Simple escapes: validate only. The caller advances past the escape
        // character with its shared increment (mirrors the lenient landing).
        switch (e) {
            case '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> { }
            case 'u' -> {
                for (int i = 1; i <= 4; i++) {
                    if (r.pos + i >= r.end || !isHexByte(r.data[r.pos + i] & 0xFF)) {
                        throw strictError(r, "Invalid \\u escape sequence");
                    }
                }
                int unit = (hexVal(r.data[r.pos + 1] & 0xFF) << 12)
                        | (hexVal(r.data[r.pos + 2] & 0xFF) << 8)
                        | (hexVal(r.data[r.pos + 3] & 0xFF) << 4)
                        | hexVal(r.data[r.pos + 4] & 0xFF);
                r.pos += 4;
                if (unit >= 0xD800 && unit <= 0xDBFF) {
                    // High surrogate: the low half must follow immediately
                    // (a missing follower is unpaired just as surely as a
                    // truncated document is). It is consumed inline, so a
                    // low escape standing alone below is by definition
                    // unpaired — no cross-call state.
                    if (r.pos + 2 >= r.end
                            || (r.data[r.pos + 1] & 0xFF) != '\\'
                            || (r.data[r.pos + 2] & 0xFF) != 'u') {
                        if (r.loneReplace && !forKey) break; // decode as U+FFFD later
                        throw strictError(r, "Unpaired surrogate escape");
                    }
                    boolean pair = r.pos + 6 < r.end;
                    int low = 0;
                    for (int i = 3; pair && i <= 6; i++) {
                        int h = r.data[r.pos + i] & 0xFF;
                        if (!isHexByte(h)) pair = false;
                        else low = (low << 4) | hexVal(h);
                    }
                    if (!pair) throw strictError(r, "Invalid \\u escape sequence");
                    if (low < 0xDC00 || low > 0xDFFF) {
                        if (r.loneReplace) break; // not a pair; decode as U+FFFD later
                        throw strictError(r, "Unpaired surrogate escape");
                    }
                    r.pos += 6;
                } else if (unit >= 0xDC00 && unit <= 0xDFFF) {
                    if (!r.loneReplace || forKey) throw strictError(r, "Unpaired surrogate escape");
                }
            }
            default -> throw strictError(r, "Invalid escape '\\" + (char) e + "'");
        }
    }

    /**
     * Parse a stream of whitespace-separated JSON values (JSONL / NDJSON / JSON stream).
     * Behaves like jq: each top-level JSON value is parsed independently.
     */
    public static List<JqValue> parseAll(String json) {
        if (json.length() <= BYTE_DELEGATION_THRESHOLD) {
            return parseAll(json.getBytes(StandardCharsets.UTF_8));
        }
        // Large string: use char-based parser
        var results = new ArrayList<JqValue>();
        var reader = new JsonReader(json);
        while (true) {
            reader.skipWs();
            if (reader.pos >= reader.len) break;
            int startPos = reader.pos;
            JqValue value = parseValue(reader, 0);
            if (reader.pos == startPos) throw noProgressError(startPos);
            setSourceLength(value, reader.pos - startPos);
            results.add(value);
        }
        return results;
    }

    private static JqValue parseValue(JsonReader r, int depth) {
        r.skipWs();
        if (r.pos >= r.len) return JqNull.NULL;
        char c = r.json.charAt(r.pos);
        return switch (c) {
            case '{' -> parseObject(r, depth + 1);
            case '[' -> parseArrayIterative(r, depth);
            case '"' -> parseString(r);
            case 't' -> { r.pos += 4; yield JqBoolean.TRUE; }
            case 'f' -> { r.pos += 5; yield JqBoolean.FALSE; }
            case 'n' -> {
                // Distinguish between "null" and "nan"
                if (r.pos + 2 < r.len && r.json.charAt(r.pos + 1) == 'a' && r.json.charAt(r.pos + 2) == 'n') {
                    r.pos += 3;
                    yield JqNumber.of(Double.NaN);
                }
                r.pos += 4;
                yield JqNull.NULL;
            }
            case 'I' -> {
                // Infinity
                r.pos += 8; // "Infinity"
                yield JqNumber.of(Double.POSITIVE_INFINITY);
            }
            case 'N' -> {
                // NaN
                r.pos += 3;
                yield JqNumber.of(Double.NaN);
            }
            case '\'' -> throw singleQuoteError();
            default -> parseNumber(r);
        };
    }

    /**
     * Parse arrays iteratively to avoid stack overflow on deeply nested structures.
     * Uses an explicit stack instead of recursion for nested arrays.
     */
    private static JqValue parseArrayIterative(JsonReader r, int depth) {
        ArrayDeque<JqValue[]> stack = null; // deferred -- only allocated for nested [[...]]
        int[] stackCounts = null;
        int stackDepth = 0;

        // Iterate through consecutive opening brackets
        while (r.pos < r.len && r.json.charAt(r.pos) == '[') {
            depth++;
            if (depth > r.maxDepth) {
                throw new IllegalArgumentException("Exceeds depth limit for parsing");
            }
            r.pos++; // skip [
            r.skipWs();

            // Empty array
            if (r.pos < r.len && r.json.charAt(r.pos) == ']') {
                r.pos++;
                return unwindArrayStack(stack, stackCounts, stackDepth, JqArray.EMPTY, r, depth);
            }

            // If first element is another array, push context and continue iterating
            if (r.json.charAt(r.pos) == '[') {
                if (stack == null) {
                    stack = new ArrayDeque<>();
                    stackCounts = new int[16];
                }
                if (stackDepth >= stackCounts.length) {
                    stackCounts = java.util.Arrays.copyOf(stackCounts, stackCounts.length * 2);
                }
                stack.push(new JqValue[8]);
                stackCounts[stackDepth++] = 0;
                continue;
            }

            // First element is not an array — parse this array normally
            break;
        }

        // Parse the current array elements using raw array
        JqValue[] elems = new JqValue[8];
        int count = 0;
        elems[count++] = parseValue(r, depth);
        r.skipWs();
        while (r.pos < r.len && r.json.charAt(r.pos) != ']') {
            r.pos++; // skip ,
            if (count >= elems.length) elems = java.util.Arrays.copyOf(elems, elems.length * 2);
            elems[count++] = parseValue(r, depth);
            r.skipWs();
        }
        if (r.pos < r.len) r.pos++; // skip ]
        JqValue result = JqArray.ofTrusted(elems, count);
        return unwindArrayStack(stack, stackCounts, stackDepth, result, r, depth);
    }

    /**
     * Unwind the explicit stack of partially-built arrays, completing each level.
     */
    private static JqValue unwindArrayStack(ArrayDeque<JqValue[]> stack, int[] stackCounts,
                                             int stackDepth, JqValue result,
                                             JsonReader r, int depth) {
        if (stack == null) return result;
        while (stackDepth > 0) {
            depth--;
            stackDepth--;
            JqValue[] elems = stack.pop();
            int count = stackCounts[stackDepth];
            if (count >= elems.length) elems = java.util.Arrays.copyOf(elems, elems.length * 2);
            elems[count++] = result;
            r.skipWs();
            while (r.pos < r.len && r.json.charAt(r.pos) != ']') {
                r.pos++; // skip ,
                if (count >= elems.length) elems = java.util.Arrays.copyOf(elems, elems.length * 2);
                elems[count++] = parseValue(r, depth);
                r.skipWs();
            }
            if (r.pos < r.len) r.pos++; // skip ]
            result = JqArray.ofTrusted(elems, count);
        }
        return result;
    }

    private static JqObject parseObject(JsonReader r, int depth) {
        if (depth > r.maxDepth) {
            throw new IllegalArgumentException("Exceeds depth limit for parsing");
        }
        r.pos++; // skip {
        r.skipWs();
        if (r.pos < r.len && r.json.charAt(r.pos) == '}') { r.pos++; return JqObject.EMPTY; }

        String[] keys = new String[8];
        JqValue[] values = new JqValue[8];
        int count = 0;
        while (true) {
            r.skipWs();
            if (r.pos >= r.len || r.json.charAt(r.pos) != '"') {
                char got = r.pos < r.len ? r.json.charAt(r.pos) : '?';
                throw new IllegalArgumentException(
                        "Invalid string literal; expected \", but got " + got
                                + " at line 1, column " + (r.pos + 1)
                                + " (while parsing '" + r.json + "')");
            }
            if (count >= keys.length) {
                // Large object: continue in per-depth scratch buffers, no doubling garbage
                keys = r.growKeys(depth, keys, count);
                values = r.growValues(depth, values, count);
            }
            keys[count] = parseAndInternKey(r);
            r.skipWs();
            r.pos++; // skip :
            values[count] = parseValue(r, depth);
            count++;
            r.skipWs();
            if (r.pos >= r.len || r.json.charAt(r.pos) == '}') { r.pos++; break; }
            r.pos++; // skip ,
        }
        // Objects that overflowed into scratch buffers get exact-size arrays;
        // small objects keep the arrays they were built in.
        boolean scratch = count > 8;
        if (scratch) values = java.util.Arrays.copyOf(values, count);
        if (scratch) r.releaseScratchIfWasteful(depth, keys.length, count);
        // Key sharing: 8-entry schema cache with reference equality on interned keys
        String[] sharedKeys = r.findSharedKeys(keys, count);
        if (sharedKeys != null) {
            return JqObject.ofArrays(sharedKeys, values, count);
        }
        String[] exactKeys = (scratch || count != keys.length) ? java.util.Arrays.copyOf(keys, count) : keys;
        r.rememberKeys(exactKeys);
        return JqObject.ofArrays(exactKeys, values, count);
    }

    /**
     * Fast-path string parser: scans for the closing quote without escape characters.
     * If the string contains no backslash, returns a substring directly (no StringBuilder,
     * no char-by-char copy). Falls back to escape-handling path only when needed.
     */
    /**
     * Parse a JSON string value and return a deferred JqString.
     * Scans for the closing quote without materializing the Java String.
     * Field names (object keys) use {@link #parseStringRaw} instead.
     */
    private static JqString parseString(JsonReader r) {
        r.pos++; // skip opening "
        int contentStart = r.pos;
        final String s = r.json;
        final int len = r.len;

        // Fast path: scan for closing quote, check for backslash
        while (r.pos < len) {
            char c = s.charAt(r.pos);
            if (c == '"') {
                // No escapes -- deferred, zero-copy on serialization
                int contentEnd = r.pos;
                r.pos++; // skip closing "
                return JqString.deferred(s, contentStart, contentEnd, false);
            }
            if (c == '\\') {
                // Has escapes -- scan to end, mark as has-escapes
                return parseDeferredWithEscapes(r, s, contentStart);
            }
            r.pos++;
        }
        throw new IllegalArgumentException("Unterminated string");
    }

    /** Scan to closing quote for a string that contains escape sequences. */
    private static JqString parseDeferredWithEscapes(JsonReader r, String s, int contentStart) {
        final int len = r.len;
        while (r.pos < len) {
            char c = s.charAt(r.pos);
            if (c == '"') {
                int contentEnd = r.pos;
                r.pos++; // skip closing "
                return JqString.deferred(s, contentStart, contentEnd, true, r.loneReplace);
            }
            if (c == '\\') {
                r.pos++; // skip backslash
                // Skip the escaped character (including unicode escapes)
                if (r.pos < len && s.charAt(r.pos) == 'u') {
                    r.pos += 4; // skip 4 hex digits
                }
            }
            r.pos++;
        }
        throw new IllegalArgumentException("Unterminated string");
    }

    /**
     * Parse a JSON object key with intern cache lookup.
     * Two-pass approach: (1) scan to find closing quote, (2) compute hash
     * and do intern lookup over the known range (data in L1 cache from scan).
     * On cache hit, returns cached String instance without substring().
     */
    private static String parseAndInternKey(JsonReader r) {
        r.pos++; // skip opening "
        int start = r.pos;
        final String s = r.json;
        final int len = r.len;

        // Pass 1: scan for closing quote (no hash computation — keep loop tight)
        while (r.pos < len) {
            char c = s.charAt(r.pos);
            if (c == '"') {
                // Found closing quote — pass 2: hash + intern
                return internKeyFromString(s, start, r.pos++);
            }
            if (c == '\\') break; // fall through to slow path
            r.pos++;
        }

        // Slow path: escaped key — parse normally and intern the result
        // Reset pos to start for parseStringRaw to re-parse
        r.pos = start - 1; // back to opening "
        String result = parseStringRaw(r);
        return internFieldName(result);
    }

    /**
     * Compute hash over a known char range and do intern cache lookup.
     * Called after scanning has found the closing quote.
     */
    private static String internKeyFromString(String s, int start, int end) {
        int keyLen = end - start;
        for (int i = start; i < end; i++) {
            if (s.charAt(i) >= 0x80) {
                return internFieldName(s.substring(start, end));
            }
        }
        int hash;
        if (keyLen < 8) {
            hash = hashShortWord(packStringShort(s, start, keyLen), keyLen);
        } else {
            long w0 = packStringLong(s, start);
            long wLast = packStringLong(s, end - 8);
            long w1 = keyLen > 16 ? packStringLong(s, start + 8) : 0L;
            hash = hashKeyWords(w0, w1, wLast, keyLen);
        }
        // L1 lookup (thread-local)
        InternSlot[] l1 = INTERN_L1.get();
        for (int p = 0; p < L1_MAX_PROBES; p++) {
            InternSlot cached = l1[(hash + p) & L1_MASK];
            if (cached != null && cached.key.length() == keyLen) {
                boolean match = true;
                for (int i = 0; i < keyLen; i++) {
                    if (cached.key.charAt(i) != s.charAt(start + i)) { match = false; break; }
                }
                if (match) return cached.key;
            }
        }
        // L2 lookup (global)
        for (int probe = 0; probe < INTERN_MAX_PROBES; probe++) {
            int idx = (hash + probe) & INTERN_MASK;
            InternSlot slot = INTERN_SLOTS[idx];
            if (slot == null) break;
            if (slot.key.length() == keyLen) {
                boolean match = true;
                for (int i = 0; i < keyLen; i++) {
                    if (slot.key.charAt(i) != s.charAt(start + i)) { match = false; break; }
                }
                if (match) {
                    l1[hash & L1_MASK] = slot; // promote to L1
                    return slot.key;
                }
            }
        }
        // Cache miss — internFieldName handles L1+L2 storage
        String result = s.substring(start, end);
        return internFieldName(result);
    }

    /** Parse a JSON string and return the raw Java String value (without wrapping in JqString). */
    private static String parseStringRaw(JsonReader r) {
        r.pos++; // skip opening "
        int start = r.pos;
        final String s = r.json;
        final int len = r.len;

        // Fast path: scan for closing quote, bail on backslash.
        while (r.pos < len) {
            char c = s.charAt(r.pos);
            if (c == '"') {
                // No escapes — direct substring
                String result = s.substring(start, r.pos);
                r.pos++; // skip closing "
                return result;
            }
            if (c == '\\') break; // fall through to slow path
            r.pos++;
        }

        // Slow path: string contains escape sequences
        var sb = new StringBuilder(r.pos - start + 16);
        // Copy the portion already scanned
        sb.append(s, start, r.pos);
        while (r.pos < len && s.charAt(r.pos) != '"') {
            if (s.charAt(r.pos) == '\\') {
                r.pos++;
                char esc = s.charAt(r.pos);
                switch (esc) {
                    case '"', '\\', '/' -> sb.append(esc);
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        int cp = Integer.parseInt(s, r.pos + 1, r.pos + 5, 16);
                        sb.append((char) cp);
                        r.pos += 4;
                    }
                    default -> sb.append(esc);
                }
            } else {
                sb.append(s.charAt(r.pos));
            }
            r.pos++;
        }
        r.pos++; // skip closing "
        return sb.toString();
    }

    /** Precomputed powers of 10 for direct decimal accumulation. */
    private static final double[] POW10 = {
        1e0, 1e1, 1e2, 1e3, 1e4, 1e5, 1e6, 1e7, 1e8, 1e9,
        1e10, 1e11, 1e12, 1e13, 1e14, 1e15, 1e16, 1e17, 1e18,
        1e19, 1e20, 1e21, 1e22
    };

    /** Exact long powers of ten (10^15 < 2^53): fraction folding for the
     * single-conversion decimal fast path. */
    private static final long[] POW10_LONG = {
        1L, 10L, 100L, 1_000L, 10_000L, 100_000L, 1_000_000L, 10_000_000L,
        100_000_000L, 1_000_000_000L, 10_000_000_000L, 100_000_000_000L,
        1_000_000_000_000L, 10_000_000_000_000L, 100_000_000_000_000L,
        1_000_000_000_000_000L
    };

    private static JqNumber parseNumber(JsonReader r) {
        final String s = r.json;
        final int len = r.len;
        int start = r.pos;
        boolean negative = false;

        if (r.pos < len && s.charAt(r.pos) == '-') {
            negative = true;
            r.pos++;
            // Handle -Infinity and -NaN
            if (r.pos < len) {
                if (s.charAt(r.pos) == 'I') {
                    r.pos += 8; // "Infinity"
                    return JqNumber.of(Double.NEGATIVE_INFINITY);
                }
                if (s.charAt(r.pos) == 'N') {
                    r.pos += 3; // "NaN"
                    return JqNumber.of(Double.NaN); // -NaN is same as NaN
                }
            }
        }

        // Fast path: parse integer digits directly into a long accumulator
        long acc = 0;
        boolean overflow = false;
        int digitStart = r.pos;
        int intDigitCount = 0;
        while (r.pos < len) {
            int d = s.charAt(r.pos) - '0';
            if (d < 0 || d > 9) break;
            if (!overflow) {
                long next = acc * 10 + d;
                if (next < acc) overflow = true;
                else acc = next;
            }
            intDigitCount++;
            r.pos++;
        }

        // Parse fractional part with digit accumulation
        boolean isDecimal = false;
        long fracPart = 0;
        int fracCount = 0;
        if (r.pos < len && s.charAt(r.pos) == '.') {
            isDecimal = true;
            r.pos++;
            while (r.pos < len) {
                int d = s.charAt(r.pos) - '0';
                if (d < 0 || d > 9) break;
                if (fracCount < 18) { // avoid long overflow
                    fracPart = fracPart * 10 + d;
                    fracCount++;
                }
                r.pos++;
            }
        }

        // Parse exponent with value accumulation
        int expValue = 0;
        int expCount = 0;
        boolean hasExp = false;
        if (r.pos < len && (s.charAt(r.pos) == 'e' || s.charAt(r.pos) == 'E')) {
            isDecimal = true;
            hasExp = true;
            r.pos++;
            boolean expNegative = false;
            if (r.pos < len && s.charAt(r.pos) == '-') { expNegative = true; r.pos++; }
            else if (r.pos < len && s.charAt(r.pos) == '+') { r.pos++; }
            // Leading zeros are not significant in an exponent (issue #216,
            // same fix as the byte parser): skip so the 9-digit accumulation
            // window covers significant digits only. A lone zero stays.
            while (r.pos + 1 < len && s.charAt(r.pos) == '0'
                    && s.charAt(r.pos + 1) >= '0' && s.charAt(r.pos + 1) <= '9') {
                r.pos++;
            }
            while (r.pos < len) {
                int d = s.charAt(r.pos) - '0';
                if (d < 0 || d > 9) break;
                // Past 9 digits the magnitude is decisive; keep counting for
                // validation but stop accumulating so the int cannot wrap.
                if (expCount < 9) expValue = expValue * 10 + d;
                expCount++;
                r.pos++;
            }
            if (expNegative) expValue = -expValue;
        }

        if (!isDecimal && !overflow && intDigitCount <= 18) {
            // Integer that fits in a long — no string allocation needed
            // Integer-lexed negative zero is a float (serde/jq distinguish -0 from 0).
            if (negative && acc == 0) return JqNumber.of(-0.0, true);
            return JqNumber.of(negative ? -acc : acc);
        }

        // Direct digit accumulation for decimals with <= 15 significant digits
        // and manageable exponents — zero string allocation, zero BigDecimal
        if (isDecimal && !overflow && intDigitCount <= 15 && fracCount <= 15) {
            int totalDigits = intDigitCount + fracCount;
            if (totalDigits <= 15 && expValue >= -18 && expValue <= 18) {
                // Single-conversion form, mirroring the byte parser exactly
                // (see there for the double-rounding analysis).
                int scale = fracCount - expValue;
                if (scale >= -22 && scale <= 22) {
                    long n = fracCount > 0 ? acc * POW10_LONG[fracCount] + fracPart : acc;
                    double value = scale >= 0
                            ? (double) n / POW10[scale]
                            : (double) n * POW10[-scale];
                    return JqNumber.of(negative ? -value : value, isDecimal);
                }
            }
        }

        return parseNumberFallback(s, start, r.pos, isDecimal, negative);
    }

    // ========================================================================
    //  byte[]-based parser (mirrors the String-based parser above)
    //  In valid UTF-8, bytes 0x22 (") and 0x5C (\) only appear as single-byte
    //  characters -- continuation bytes are 0x80-0xBF. So scanning raw bytes
    //  for quote and backslash is safe.
    // ========================================================================

    /** Mutable parser state for byte[]-based parsing. */
    /**
     * FNV-1a hash over a byte range: the single-pass name hash shared by
     * {@link JqCursor#fieldIndexHashed}. Pure function of the bytes, so
     * build time (reader constructors) and request time (cursor scan,
     * which inlines the same arithmetic) agree by construction — pinned
     * by the cursor differential test.
     *
     * @param d     source bytes
     * @param start inclusive start
     * @param end   exclusive end
     * @return the 32-bit hash
     */
    public static int hashFieldName(byte[] d, int start, int end) {
        int h = 0x811c9dc5;
        for (int p = start; p < end; p++) {
            h ^= d[p] & 0xFF;
            h *= 0x01000193;
        }
        return h;
    }

    /**
     * Open-addressing lookup table for wide generated readers: the slot at
     * {@code mix(hash) & (length-1)} holds the 1-based key index (0 means
     * empty), built with linear probing. The cursor's table dispatch probes
     * the same way, so a wide reader's out-of-order keys pay one mixed-hash
     * lookup instead of a linear scan over every key hash.
     *
     * <p>Power-of-two capacity with a load factor of at most 0.5 keeps an
     * empty slot always available, so probing an unknown key terminates
     * without a count bound.</p>
     *
     * @param keys   the reader's wire keys (primaries first, then aliases)
     * @param hashes the precomputed key hashes, same order
     * @return the slot table (never empty)
     */
    public static int[] buildKeySlots(byte[][] keys, int[] hashes) {
        int n = Math.min(keys.length, hashes.length);
        int capacity = 4;
        while (capacity < n * 2) capacity <<= 1;
        int[] slots = new int[capacity];
        int mask = capacity - 1;
        for (int i = 0; i < n; i++) {
            int slot = mix(hashes[i]) & mask;
            while (slots[slot] != 0) slot = (slot + 1) & mask;
            slots[slot] = i + 1;
        }
        return slots;
    }

    /**
     * Open a strict token cursor over an already-buffered UTF-8 document.
     *
     * @param bytes the JSON document (buffered by the caller; not retained)
     * @return a cursor positioned before the document
     * @throws IllegalArgumentException with line/column position on malformed
     *         UTF-8 or NUL/BOM policy violation, exactly as
     *         {@link #parseStrict(byte[])} reports them
     */
    public static JqCursor strictCursor(byte[] bytes) {
        return new JqCursor(bytes, ParseOptions.defaults());
    }

    /**
     * Open a strict token cursor with explicit strict-parse options.
     *
     * @param bytes   the JSON document (buffered by the caller; not retained)
     * @param options the strict-parse options (non-null)
     * @return a cursor positioned before the document
     */
    public static JqCursor strictCursor(byte[] bytes, ParseOptions options) {
        return new JqCursor(bytes, options);
    }

    /**
     * Strict single-object token cursor for generated typed readers
     * (issue #172).
     *
     * <p>Shares the strict grammar with {@link #parseStrict(byte[])} — the
     * same UTF-8 validation, escape/surrogate checks, canonical number
     * rules and trailing-content rejection — but decodes a flat object into
     * plain JDK values without building a {@code JqValue} tree. String
     * decoding reuses {@link #parseStringRawBytes} directly, so escaped
     * values decode identically by shared-site construction.</p>
     *
     * <p>Fallback philosophy: any deviation from the canonical happy path
     * (unknown or escaped field names, nested values, coercible-but-naked
     * forms like strings-for-numbers, overflows, duplicates, malformed
     * separators, trailing content) reports an explicit fallback outcome,
     * and the caller re-runs the existing path over the complete original
     * input. The fallback then reproduces today's exact behavior — accepted
     * coercions, binding errors and syntax errors alike — so fallback is
     * always a legal outcome. Only a fully validated document completes.</p>
     *
     * <p>Protocol (mirrors the {@code parseStrict} object loop):</p>
     * <pre>{@code
     * if (!cursor.beginDocument()) return fallback; // empty input
     * if (!cursor.beginObject()) return fallback;   // non-object top level
     * while (cursor.nextField()) {
     *     int idx = cursor.fieldIndex(knownNames);
     *     if (idx < 0) return fallback;
     *     if (!cursor.expectColon()) return fallback;
     *     ... peekValue + typed read, mismatch means fallback ...
     * }
     * if (!cursor.endInput()) return fallback;
     * }</pre>
     *
     * <p>Duplicate detection stays with the caller (presence bits over the
     * schema's field indexes): a repeated field must fall back, letting the
     * existing path apply the configured duplicate policy. Depth limits need
     * no check here — the top-level object sits at depth 1 (always within
     * the minimum limit of 1) and nested values fall back unconsumed.</p>
     *
     * <p>Single-use and not thread-safe: one cursor decodes one document.</p>
     */
    public static final class JqCursor {

        /** Value shape at the cursor, without consuming input. */
        public enum ValueKind {
            /** {@code "..."} string. */
            STRING,
            /** {@code -}?digits (canonical or not — readers decide). */
            NUMBER,
            /** {@code true} (or a truncated lookalike). */
            TRUE,
            /** {@code false} (or a truncated lookalike). */
            FALSE,
            /** {@code null} (or a truncated lookalike). */
            NULL,
            /** Anything else, including end of input. */
            OTHER
        }

        private final JsonByteReader r;
        private final ParseOptions options;
        /** True once a value was read and the next field needs a comma. */
        private boolean commaRequired;
        /** True once an array element was decoded and a separator must follow. */
        private boolean arrayCommaRequired;
        private long longHolder;
        private int intHolder;
        private boolean boolHolder;
        private double doubleHolder;
        /** Scan state shared by the integer readers (magnitude limit varies). */
        private boolean negated;
        private long negatedAcc;

        /**
         * Expected field position for the positional fast path in
         * {@link #fieldIndexHashed}: the candidate index the next key is
         * likely to match, advanced on each match and reset by
         * {@link #beginObject()}. A hint past the last candidate simply
         * disables the fast path until the next match resets it.
         */
        private int positionalHint;

        private JqCursor(byte[] bytes, ParseOptions options) {
            int bad = Utf8.validate(bytes, 0, bytes.length);
            if (bad >= 0) throw utf8Error(bytes, 0, bad);
            if (options.nulPolicy() == ParseOptions.NulPolicy.REJECT) {
                for (int i = 0; i < bytes.length; i++) {
                    if (bytes[i] == 0) {
                        StringBuilder sb = new StringBuilder("NUL byte rejected");
                        appendPosition(sb, bytes, 0, i);
                        throw new IllegalArgumentException(sb.toString());
                    }
                }
            }
            this.options = options;
            JsonByteReader reader = new JsonByteReader(bytes, 0, bytes.length);
            reader.strict = true;
            reader.maxDepth = options.maxDepth();
            reader.duplicatePolicy = options.duplicatePolicy();
        reader.loneReplace = options.loneSurrogatePolicy() == ParseOptions.LoneSurrogatePolicy.REPLACE;
            this.r = reader;
        }

        /**
         * Skip leading whitespace and a byte-order mark.
         *
         * @return false for empty input (caller falls back and binds exactly
         *         as {@code parseStrict} yields {@code JqNull} there)
         */
        public boolean beginDocument() {
            JsonByteReader r = this.r;
            byte[] d = r.data;
            int e = r.end;
            int p = 0;
            while (p < e && isWsByte(d[p])) p++;
            if (p >= e) return false;
            if (e - p >= 3 && (d[p] & 0xFF) == 0xEF
                    && (d[p + 1] & 0xFF) == 0xBB && (d[p + 2] & 0xFF) == 0xBF) {
                if (options.bomPolicy() == ParseOptions.BomPolicy.REJECT) {
                    StringBuilder sb = new StringBuilder("Byte-order mark (BOM) rejected");
                    appendPosition(sb, d, 0, p);
                    throw new IllegalArgumentException(sb.toString());
                }
                p += 3;
                while (p < e && isWsByte(d[p])) p++;
                if (p >= e) return false;
            }
            r.pos = p;
            r.base = p;
            return true;
        }

        /**
         * Consume the opening bracket of the top-level array. Object state
         * ({@link #beginObject}) resets per element, so array and object
         * separator tracking never interfere.
         *
         * @return false for any non-array top level (caller falls back,
         *         preserving today's shape-mismatch handling)
         */
        public boolean beginArray() {
            JsonByteReader r = this.r;
            r.skipWs();
            if (r.pos >= r.end || (r.data[r.pos] & 0xFF) != '[') return false;
            r.pos++;
            arrayCommaRequired = false;
            return true;
        }

        /**
         * Advance to the next array element: consumes separators and the
         * closing bracket, mirroring {@link #nextField}'s discipline. A
         * missing separator with content remaining reports the end so
         * {@link #endInput} falls back on that content (the existing path
         * reports the separator error); end of input reports an element so
         * the caller's value decode fails and falls back (a truncated
         * array must never look complete — {@code endInput} alone cannot
         * distinguish a consumed {@code ]} from EOF).
         *
         * @return false when the closing bracket was consumed, true when an
         *         element may follow (the caller's decode confirms or
         *         falls back)
         */
        public boolean nextElement() {
            JsonByteReader r = this.r;
            r.skipWs();
            if (r.pos < r.end && (r.data[r.pos] & 0xFF) == ']') {
                r.pos++;
                // A completed array restores the separator expectation an
                // ENCLOSING array loop suspended when it entered this value:
                // nested collection-field decodes run on the same cursor,
                // and the outer loop's next element still needs its comma
                // (an empty nested array leaves no inner element read to
                // set it). Top-level array readers never read the flag
                // again — endInput owns their frame.
                arrayCommaRequired = true;
                return false;
            }
            if (arrayCommaRequired) {
                if (r.pos < r.end && (r.data[r.pos] & 0xFF) == ',') {
                    r.pos++;
                    r.skipWs();
                    return true;
                }
                // Missing separator: with content remaining, report the
                // end so endInput falls back on it; at EOF report an
                // element so the value decode fails instead.
                return r.pos >= r.end;
            }
            arrayCommaRequired = true;
            return true;
        }

        /**
         * Consume the opening brace of the top-level object.
         *
         * @return false for any non-object top level (caller falls back,
         *         preserving today's shape-mismatch and scalar handling)
         */
        public boolean beginObject() {
            JsonByteReader r = this.r;
            r.skipWs();
            if (r.pos >= r.end || (r.data[r.pos] & 0xFF) != '{') return false;
            r.pos++;
            commaRequired = false;
            positionalHint = 0;
            return true;
        }

        /**
         * Advance to the next field: consumes separators and the closing
         * brace. A missing comma reports the end so {@link #endInput} falls
         * back (the existing path then reports the separator error — the
         * position is on the quote, never at EOF, so a real end is
         * unmistakable); anything else reports a field so
         * {@link #fieldIndex} confirms or falls back.
         *
         * @return false when the closing brace was consumed, true when a key
         *         may follow (call {@link #fieldIndex} to confirm)
         */
        public boolean nextField() {
            JsonByteReader r = this.r;
            r.skipWs();
            if (r.pos < r.end && (r.data[r.pos] & 0xFF) == '}') {
                r.pos++;
                // A completed object restores the separator expectation an
                // ENCLOSING object loop suspended when it entered this
                // value: nested element decodes run on the same cursor,
                // and the outer loop's next field still needs its comma
                // (an empty nested object leaves no inner field read to
                // set it). Document and array-element callers never read
                // the flag again — endInput and beginObject's reset own
                // those frames.
                commaRequired = true;
                return false;
            }
            if (commaRequired) {
                if (r.pos < r.end && (r.data[r.pos] & 0xFF) == ',') {
                    r.pos++;
                    r.skipWs();
                    return true;
                }
                // A quote here is a missing comma (never a real end: the
                // brace above would have matched). Anything else — EOF,
                // garbage, brackets — goes to fieldIndex for fallback.
                return r.pos < r.end && (r.data[r.pos] & 0xFF) == '"'
                        ? false : true;
            }
            return true;
        }

        /**
         * Match the field name at the cursor like {@link #fieldIndex}, but
         * prefiltered by a caller-supplied hash per candidate: one scan
         * hashes the input while finding the closing quote, then at most
         * the hash-colliding candidates pay a byte compare. Same contract
         * (first-in-order match, escapes and unknowns fall back, positions
         * untouched on -1) at O(length + matches) instead of O(fields
         * times length).
         *
         * <p>Ordered documents take a positional fast path first: field
         * {@code i} of an in-order document appears at position {@code i},
         * so the hinted candidate is validated by its own terminator —
         * the byte after a candidate-length run must be the closing
         * quote — plus one key compare, with no quote scan and no hash:
         * the FNV-1a recurrence (a serial 3-cycles-per-byte dependency)
         * never runs. The first miss stops hinting for the rest of the
         * document and falls through to the fused scan unchanged, so
         * out-of-order input pays the original cost plus a single failed
         * compare. Unique wire names per reader keep the matched index
         * identical to the table scan by construction.</p>
         *
         * @param known  candidate wire names as UTF-8 bytes, in field order
         * @param hashes {@link #hashFieldName} of each candidate, same order;
         *               typically a build-time constant per reader
         * @return the matched index, or -1 to fall back
         */
        public int fieldIndexHashed(byte[][] known, int[] hashes) {
            commaRequired = true;
            JsonByteReader r = this.r;
            if (r.pos >= r.end || (r.data[r.pos] & 0xFF) != '"') return -1;
            byte[] d = r.data;
            int e = r.end;
            int start = r.pos + 1;
            int hint = positionalHint;
            if (hint >= 0 && hint < known.length) {
                byte[] k = known[hint];
                int len = k.length;
                if (start + len < e && d[start + len] == '"'
                        && keyEquals(d, start, k, len)) {
                    r.pos = start + len + 1;
                    positionalHint = hint + 1;
                    return hint;
                }
                // Not the hinted key: the document is not in field order
                // here — stop hinting it and take the fused scan below.
                positionalHint = -1;
            }
            int h = 0x811c9dc5;
            int p = start;
            while (p < e) {
                int b = d[p] & 0xFF;
                if (b == '"') break;
                if (b == '\\') return -1;
                h ^= b;
                h *= 0x01000193;
                p++;
            }
            if (p >= e) return -1;
            int len = p - start;
            int n = Math.min(known.length, hashes.length);
            for (int i = 0; i < n; i++) {
                if (hashes[i] != h) continue;
                byte[] k = known[i];
                if (keyEquals(d, start, k, len)) {
                    r.pos = p + 1;
                    // No hint update here: a table match means the document
                    // already missed its hint, and re-arming it would make
                    // every later key of an out-of-order document pay a
                    // failed compare again.
                    return i;
                }
            }
            return -1;
        }

        /**
         * Hashed key dispatch for WIDE readers (more keys than the
         * processor's {@code KEY_TABLE_ABOVE_KEYS} threshold): identical to
         * {@link #fieldIndexHashed} — same hint block, same fused scan, same
         * fallback contract — but the match probes the reader's
         * open-addressing slot table ({@link JqValues#buildKeySlots})
         * instead of scanning every key hash linearly. The two methods must
         * stay in lockstep (hint rules, scan shape, escape fallback); the
         * cursor differential test pins their agreement.
         */
        public int fieldIndexTable(byte[][] known, int[] hashes, int[] slots) {
            commaRequired = true;
            JsonByteReader r = this.r;
            if (r.pos >= r.end || (r.data[r.pos] & 0xFF) != '"') return -1;
            byte[] d = r.data;
            int e = r.end;
            int start = r.pos + 1;
            int hint = positionalHint;
            if (hint >= 0 && hint < known.length) {
                byte[] k = known[hint];
                int len = k.length;
                if (start + len < e && d[start + len] == '"'
                        && keyEquals(d, start, k, len)) {
                    r.pos = start + len + 1;
                    positionalHint = hint + 1;
                    return hint;
                }
                // Not the hinted key: the document is not in field order
                // here — stop hinting it and take the fused scan below.
                positionalHint = -1;
            }
            int h = 0x811c9dc5;
            int p = start;
            while (p < e) {
                int b = d[p] & 0xFF;
                if (b == '"') break;
                if (b == '\\') return -1;
                h ^= b;
                h *= 0x01000193;
                p++;
            }
            if (p >= e) return -1;
            int len = p - start;
            // Hash fast-reject before touching key bytes (the intern-table
            // sizing lesson); the load factor leaves an empty slot for
            // unknown keys, so probing terminates without a count bound.
            int mask = slots.length - 1;
            int slot = mix(h) & mask;
            while (true) {
                int idx = slots[slot];
                if (idx == 0) return -1;
                idx--;
                if (hashes[idx] == h && keyEquals(d, start, known[idx], len)) {
                    r.pos = p + 1;
                    // No hint update here (same rule as fieldIndexHashed).
                    return idx;
                }
                slot = (slot + 1) & mask;
            }
        }

        /**
         * Exact key compare of the document range against a candidate.
         * Scalar below the intrinsic crossover — wire names are typically
         * 3-8 bytes, where {@code Arrays.equals} dispatch overhead exceeds
         * the compare itself (measured: two intrinsic calls per key turned
         * the reordered path 33% slower); the vectorized intrinsic wins on
         * longer keys.
         */
        private static boolean keyEquals(byte[] d, int start, byte[] k, int len) {
            if (k.length != len) return false;
            if (len > 8) {
                return java.util.Arrays.equals(d, start, start + len, k, 0, len);
            }
            for (int j = 0; j < len; j++) {
                if (k[j] != d[start + j]) return false;
            }
            return true;
        }

        /**
         * Match the field name at the cursor against known UTF-8 wire names
         * by exact byte equality (hash matches alone are never proof).
         * Names containing escapes report fallback — the existing path
         * decodes and matches them.
         *
         * @param known candidate wire names as UTF-8 bytes, in field order
         * @return the matched index, or -1 to fall back (unknown, escaped or
         *         absent key); positions are untouched on -1
         */
        public int fieldIndex(byte[][] known) {
            commaRequired = true;
            JsonByteReader r = this.r;
            if (r.pos >= r.end || (r.data[r.pos] & 0xFF) != '"') return -1;
            byte[] d = r.data;
            int e = r.end;
            int start = r.pos + 1;
            int p = start;
            while (p < e) {
                int b = d[p] & 0xFF;
                if (b == '"') break;
                if (b == '\\') return -1;
                p++;
            }
            if (p >= e) return -1;
            int len = p - start;
            for (int i = 0; i < known.length; i++) {
                byte[] k = known[i];
                if (k.length != len) continue;
                boolean eq = true;
                for (int j = 0; j < len; j++) {
                    if (k[j] != d[start + j]) { eq = false; break; }
                }
                if (eq) {
                    r.pos = p + 1;
                    return i;
                }
            }
            return -1;
        }

        /**
         * Consume the colon between a matched key and its value.
         *
         * @return false to fall back (the existing path reports the key
         *         separator error)
         */
        public boolean expectColon() {
            JsonByteReader r = this.r;
            r.skipWs();
            if (r.pos >= r.end || (r.data[r.pos] & 0xFF) != ':') return false;
            r.pos++;
            return true;
        }

        /** Classify the value without consuming input. */
        public ValueKind peekValue() {
            JsonByteReader r = this.r;
            r.skipWs();
            if (r.pos >= r.end) return ValueKind.OTHER;
            int b = r.data[r.pos] & 0xFF;
            if (b == '"') return ValueKind.STRING;
            if (b == 't') return ValueKind.TRUE;
            if (b == 'f') return ValueKind.FALSE;
            if (b == 'n') return ValueKind.NULL;
            if (b == '-' || (b >= '0' && b <= '9')) return ValueKind.NUMBER;
            return ValueKind.OTHER;
        }

        /**
         * Decode a string value, sharing the strict string path (escapes and
         * surrogate rules identical by construction).
         *
         * @return the decoded string, or null to fall back
         */
        public String readString() {
            JsonByteReader r = this.r;
            if (r.pos >= r.end || (r.data[r.pos] & 0xFF) != '"') return null;
            String s = parseStringRawBytes(r);
            // The shared slow path assumes a closing quote ahead (its
            // object-loop callers always have one, or fail the ':' check
            // next): on truncated input it overruns past the end instead of
            // throwing. Detect the overrun here and fall back — the existing
            // path then throws the shared "Unterminated string".
            if (r.pos > r.end) return null;
            return s;
        }

        /**
         * Decode an enum constant from its plain wire name (the Java
         * constant name) through the shared strict string path, then
         * {@link Enum#valueOf}. Reader eligibility guarantees the enum
         * carries no wire-name, creator, or leniency machinery and no
         * compiled binding, so the tree path binds exactly this way.
         *
         * @param type the enum type
         * @param <E>  the enum type
         * @return the constant, or null to fall back (non-string value,
         *         truncated input, or unknown constant — the existing path
         *         then reports the error with its exact attribution)
         */
        public <E extends Enum<E>> E readEnum(Class<E> type) {
            JsonByteReader r = this.r;
            if (r.pos >= r.end || (r.data[r.pos] & 0xFF) != '"') return null;
            String name = parseStringRawBytes(r);
            if (r.pos > r.end) return null;
            try {
                return Enum.valueOf(type, name);
            } catch (IllegalArgumentException e) {
                return null; // unknown constant: fall back for the tree's error
            }
        }

        /**
         * Decode a canonical integer ({@code -?(0|[1-9][0-9]*)}) in long
         * range. Fractions, exponents, leading zeros and overflows report
         * fallback — the existing path coerces or rejects them exactly as
         * today.
         *
         * @return true with {@link #longValue} set, false to fall back
         */
        public boolean readLong() {
            if (!scanInteger(922337203685477580L)) return false;
            longHolder = negatedAcc;
            return true;
        }

        /** Decoded value of the last successful {@link #readLong}. */
        public long longValue() { return longHolder; }

        /**
         * Decode a canonical integer in int range (same fallback contract as
         * {@link #readLong}).
         *
         * @return true with {@link #intValue} set, false to fall back
         */
        public boolean readInt() {
            if (!scanInteger(214748364L)) return false;
            longHolder = negatedAcc;
            intHolder = (int) negatedAcc;
            return true;
        }

        /** Decoded value of the last successful {@link #readInt}. */
        public int intValue() { return intHolder; }

        /**
         * Decode a canonical JSON number as a double, replicating the byte
         * parser's fast paths bit-for-bit: integer-lexed tokens of up to 18
         * digits convert from the accumulated long, and decimals with at
         * most 15 total digits and an exponent in [-18, 18] use the same
         * POW10 accumulation. Longer digit runs, larger exponents,
         * exponents of 10 or more digits, and non-canonical forms (leading
         * zeros, bare dot, bare exponent) report fallback — the existing
         * path then produces the identical value or error.
         *
         * @return true with {@link #doubleValue} set, false to fall back
         */
        public boolean readDouble() {
            JsonByteReader r = this.r;
            byte[] d = r.data;
            int e = r.end;
            int p = r.pos;
            if (p >= e) return false;
            boolean negative = false;
            if ((d[p] & 0xFF) == '-') {
                negative = true;
                if (++p >= e) return false;
            }
            long acc = 0;
            int intDigits = 0;
            while (p < e) {
                int c = (d[p] & 0xFF) - '0';
                if (c < 0 || c > 9) break;
                acc = acc * 10 + c;
                intDigits++;
                p++;
            }
            if (intDigits == 0) return false;
            // Canonical integers never start with a zero digit ("0" alone).
            if (intDigits > 1 && (d[r.pos + (negative ? 1 : 0)] & 0xFF) == '0') return false;
            boolean decimal = false;
            long fracPart = 0;
            int fracCount = 0;
            if (p < e && (d[p] & 0xFF) == '.') {
                decimal = true;
                p++;
                while (p < e) {
                    int c = (d[p] & 0xFF) - '0';
                    if (c < 0 || c > 9) break;
                    // Count one digit past the fast-path gate: 16+ fraction
                    // digits always fall back, so accumulation can stop there.
                    if (fracCount < 16) {
                        fracPart = fracPart * 10 + c;
                        fracCount++;
                    }
                    p++;
                }
                if (fracCount == 0) return false;
            }
            int expValue = 0;
            if (p < e && ((d[p] & 0xFF) == 'e' || (d[p] & 0xFF) == 'E')) {
                decimal = true;
                p++;
                boolean expNegative = false;
                if (p < e && (d[p] & 0xFF) == '-') {
                    expNegative = true;
                    p++;
                } else if (p < e && (d[p] & 0xFF) == '+') {
                    p++;
                }
                int expDigits = 0;
                // Leading zeros are not significant in an exponent (issue
                // #216, same skip as the parser): only significant digits
                // count toward the fallback boundary below.
                while (p + 1 < e && (d[p] & 0xFF) == '0'
                        && (d[p + 1] & 0xFF) >= '0' && (d[p + 1] & 0xFF) <= '9') {
                    p++;
                }
                while (p < e) {
                    int c = (d[p] & 0xFF) - '0';
                    if (c < 0 || c > 9) break;
                    expValue = expValue * 10 + c;
                    expDigits++;
                    p++;
                }
                if (expDigits == 0) return false;
                // Exponents of 10+ significant digits sit outside every fast
                // path (int accumulation cannot carry them exactly) — leave
                // them to the existing path, which parses the full literal.
                if (expDigits > 9) return false;
                if (expNegative) expValue = -expValue;
            }
            if (!decimal) {
                if (intDigits > 18) return false;
                // Integer-lexed: the same double the parser's long-backed
                // number yields (negating zero keeps negative zero).
                double value = (double) acc;
                doubleHolder = negative ? -value : value;
                r.pos = p;
                return true;
            }
            // Decimal fast window, mirroring the byte parser exactly.
            if (intDigits > 15 || fracCount > 15 || intDigits + fracCount > 15
                    || expValue < -18 || expValue > 18) {
                return false;
            }
            // Scales beyond +-22 have no exact power-of-ten double —
            // decline so the parser's exact fallback serves the literal.
            int scale = fracCount - expValue;
            if (scale < -22 || scale > 22) return false;
            long n = fracCount > 0 ? acc * POW10_LONG[fracCount] + fracPart : acc;
            double value = scale >= 0 ? (double) n / POW10[scale] : (double) n * POW10[-scale];
            doubleHolder = negative ? -value : value;
            r.pos = p;
            return true;
        }

        /** Decoded value of the last successful {@link #readDouble}. */
        public double doubleValue() {
            return doubleHolder;
        }

        /**
         * The last {@link #readDouble} value narrowed to float — the same
         * Java cast the tree path applies when binding float fields.
         */
        public float floatValue() {
            return (float) doubleHolder;
        }

        /**
         * Scan a canonical integer capped at {@code cap * 10 + 7/8}: the
         * quotient cap keeps the accumulator in range while the final digit
         * limit admits one extra unit for negative targets (so Long.MIN and
         * Integer.MIN still decode instead of falling back).
         */
        private boolean scanInteger(long cap) {
            JsonByteReader r = this.r;
            byte[] d = r.data;
            int p = r.pos;
            int e = r.end;
            if (p >= e) return false;
            negated = false;
            if ((d[p] & 0xFF) == '-') {
                negated = true;
                if (++p >= e) return false;
            }
            int b = d[p] & 0xFF;
            long acc;
            if (b == '0') {
                acc = 0;
                p++;
                // A digit after a leading zero is not canonical strict
                // input; the fallback path reports "Invalid number".
                if (p < e && isDigitByte(d[p])) return false;
            } else if (b >= '0' && b <= '9') {
                acc = 0;
                while (p < e) {
                    int c = d[p] & 0xFF;
                    if (c < '0' || c > '9') break;
                    int digit = c - '0';
                    // Overflow is not exceptional input: magnitudes past the
                    // cap (plus one unit for negative targets, so Long.MIN
                    // and Integer.MIN still decode) fall back to the tree
                    // path, which reports the range mismatch.
                    int lastLimit = negated ? 8 : 7;
                    if (acc > cap || (acc == cap && digit > lastLimit)) return false;
                    acc = acc * 10 + digit;
                    p++;
                }
            } else {
                return false;
            }
            r.pos = p;
            // Long.MIN accumulates to 9223372036854775808, which wraps to
            // Long.MIN on store; negating wraps back to Long.MIN — the exact
            // right answer by double-wrap (JLS modular arithmetic, no UB).
            negatedAcc = negated ? -acc : acc;
            return true;
        }

        private static boolean isDigitByte(byte b) {
            int u = b & 0xFF;
            return u >= '0' && u <= '9';
        }

        /**
         * Decode a {@code true}/{@code false} literal.
         *
         * @return true with {@link #booleanValue} set, false to fall back
         *         (today's lenient boolean coercions live on the fallback path)
         */
        public boolean readBoolean() {
            JsonByteReader r = this.r;
            byte[] d = r.data;
            int p = r.pos;
            int e = r.end;
            if (p < e && (d[p] & 0xFF) == 't') {
                if (p + 4 <= e && d[p + 1] == 'r' && d[p + 2] == 'u' && d[p + 3] == 'e') {
                    r.pos = p + 4;
                    boolHolder = true;
                    return true;
                }
                return false;
            }
            if (p < e && (d[p] & 0xFF) == 'f') {
                if (p + 5 <= e && d[p + 1] == 'a' && d[p + 2] == 'l'
                        && d[p + 3] == 's' && d[p + 4] == 'e') {
                    r.pos = p + 5;
                    boolHolder = false;
                    return true;
                }
                return false;
            }
            return false;
        }

        /** Decoded value of the last successful {@link #readBoolean}. */
        public boolean booleanValue() { return boolHolder; }

        /**
         * Consume a {@code null} literal (presence counts; the field keeps
         * its mapping default).
         *
         * @return true when {@code null} was consumed, false to fall back
         */
        public boolean readNull() {
            JsonByteReader r = this.r;
            byte[] d = r.data;
            int p = r.pos;
            int e = r.end;
            if (p + 4 <= e && (d[p] & 0xFF) == 'n' && d[p + 1] == 'u'
                    && d[p + 2] == 'l' && d[p + 3] == 'l') {
                r.pos = p + 4;
                return true;
            }
            return false;
        }

        /**
         * Validate the end of input after the closing brace.
         *
         * @return true when only whitespace follows, false to fall back (the
         *         existing path then reports the trailing-content error)
         */
        public boolean endInput() {
            JsonByteReader r = this.r;
            r.skipWs();
            return r.pos >= r.end;
        }
    }

    static final class JsonByteReader {
        final byte[] data;
        final int end;
        int pos;
        // Document start for error positions (strict mode); reader pos may
        // begin past leading whitespace/BOM skipping.
        int base;
        // Strict mode (parseStrict): reject malformed input instead of
        // tolerating it. Off for parse/parseAll: zero behavior change there
        // beyond one predictable branch per check site.
        boolean strict;
        // Maximum tolerated nesting depth (configurable strict option;
        // defaults to MAX_PARSE_DEPTH so lenient parsing is unchanged).
        int maxDepth = MAX_PARSE_DEPTH;
        // Duplicate-key policy for strict objects (configurable strict
        // option; defaults to REJECT so lenient parsing is unchanged).
        // Only consulted when a repeated key is actually found.
        ParseOptions.DuplicatePolicy duplicatePolicy = ParseOptions.DuplicatePolicy.REJECT;
        // Lone-surrogate policy for strict strings (REPLACE opt-in):
        // materialization decodes unpaired escapes as U+FFFD.
        boolean loneReplace;
        // Caller-compiled expected keys (opt-in #1 exploration): null
        // unless parseStrict was given a schema. Loop-invariant per parse,
        // so the per-key null test is perfectly predictable.
        CompiledKeys schema;
        // Key sharing: track previous object's keys for schema detection.
        // When consecutive objects have the same interned keys (reference equality),
        // share the keys[] array to reduce heap pressure and improve L1 cache locality.
        String[] previousKeys;
        // Second-level schema cache, checked when previousKeys misses. Objects complete in
        // post-order, so for nested schemas the previous completed object is never the same
        // schema and a one-entry cache never hits.
        private static final int SCHEMA_CACHE_SIZE = 8;
        // Allocated on first use, not in the constructor: small documents
        // never need either table.
        private String[][] schemaCache;
        private int schemaCacheNext;
        // Per-depth scratch buffers for objects with more than 8 members. The member count
        // is unknown until '}', so the arrays must grow; growing them fresh per object is
        // the doubling garbage this avoids. Keys at 2*depth, values at 2*depth+1.
        // A buffer is dropped once its unused slack exceeds MAX_SCRATCH_SLACK, which bounds
        // retained waste per depth without assuming anything about object sizes.
        private static final int MAX_SCRATCH_SLACK = 1024;
        private Object[][] scratch;
        // Per-depth duplicate-tracking tables, retained across sequential
        // objects at the same depth (nested objects use deeper slots, so a
        // table is never live for two objects at once). Filled on checkout,
        // so an exception mid-object cannot poison the next user; dropped
        // when the finished object leaves more slack than MAX_SCRATCH_SLACK.
        private long[][] dupTables;
        // Schema-shape exemption (issue #194): the previous strict-
        // completed object's keys, when the completed object is proven
        // unique (tracked-clean under REJECT, collapsed-unique under
        // KEEP_LAST). Lenient shapes are never admitted, since lenient
        // permits duplicates. A single previous shape only: a ring would
        // charge every non-matching object a scan, regressing varied
        // traffic to fund rotating-schema wins. Holds the same array
        // reference the share cache stores — no new arrays.
        private String[] prevExempt;

        JsonByteReader(byte[] data, int offset, int end) {
            this.data = data;
            this.pos = offset;
            this.end = end;
        }

        String[] growKeys(int depth, String[] keys, int count) {
            Object[][] table = scratch;
            if (table == null) {
                table = new Object[32][];
                scratch = table;
            }
            if (2 * depth + 1 >= table.length) {
                table = java.util.Arrays.copyOf(table, Math.max(2 * depth + 2, table.length * 2));
                scratch = table;
            }
            String[] k = (String[]) table[2 * depth];
            if (k == null || k.length < count * 2) {
                k = new String[Math.max(count * 2, 32)];
                table[2 * depth] = k;
            }
            System.arraycopy(keys, 0, k, 0, count);
            return k;
        }

        JqValue[] growValues(int depth, JqValue[] values, int count) {
            // growKeys runs first at the same depth, so the table exists
            // and is already sized; only the null case needs handling.
            Object[][] table = scratch;
            if (table == null) {
                table = new Object[32][];
                scratch = table;
            }
            JqValue[] v = (JqValue[]) table[2 * depth + 1];
            if (v == null || v.length < count * 2) {
                v = new JqValue[Math.max(count * 2, 32)];
                table[2 * depth + 1] = v;
            }
            System.arraycopy(values, 0, v, 0, count);
            return v;
        }

        /**
         * Drop both buffers at this depth once their unused slack exceeds
         * {@value #MAX_SCRATCH_SLACK} slots, so retained waste is bounded per depth however
         * large an object happened to be.
         * <p>
         * Only the buffers are dropped, never their contents. Clearing the cells would free
         * nothing: every reference in them is also stored in the {@link JqObject} that was just
         * built and handed to the caller. Lifetime is bounded by the reader, which is created
         * inside {@code parse()} and unreachable when it returns; {@link #parseAll} reuses one
         * reader for a whole stream, so there the bound is per stream rather than per document.
         */
        void releaseScratchIfWasteful(int depth, int capacity, int count) {
            Object[][] table = scratch;
            // Only runs for objects past the small inline capacity, which
            // always grew the table first; the guard is purely defensive.
            if (table == null) return;
            if (capacity - count > MAX_SCRATCH_SLACK) {
                table[2 * depth] = null;
                table[2 * depth + 1] = null;
            }
        }

        /**
         * Take the retained duplicate table for this depth, cleared and
         * ready, or null when none was kept. Single-threaded parsing
         * reaches one object per depth at a time, so taking it out cannot
         * alias a live user; filling it here (not on release) keeps
         * exception paths safe.
         */
        long[] checkoutDupTable(int depth) {
            long[][] tables = dupTables;
            if (tables == null || depth >= tables.length) return null;
            long[] table = tables[depth];
            tables[depth] = null;
            if (table != null) java.util.Arrays.fill(table, 0);
            return table;
        }

        /** Keep a finished table for the next object at this depth. */
        void retainDupTable(int depth, long[] table, int count) {
            if (table.length - count > MAX_SCRATCH_SLACK) return;
            long[][] tables = dupTables;
            if (tables == null) {
                tables = new long[32][];
                dupTables = tables;
            }
            if (depth >= tables.length) {
                tables = java.util.Arrays.copyOf(tables, Math.max(2 * depth + 2, tables.length * 2));
                dupTables = tables;
            }
            tables[depth] = table;
        }

        /** Admit a strict-completed object's keys as the exemption shape. */
        void rememberExempt(String[] exactKeys) {
            // Longest wins: shapes of two keys or fewer can never exempt
            // (adoption needs length above two), so tiny objects neither
            // admit nor evict — they keep zero per-object bookkeeping.
            // Equal lengths keep the incumbent for stability.
            String[] prev = prevExempt;
            if (exactKeys.length > 2 && (prev == null || exactKeys.length > prev.length)) {
                prevExempt = exactKeys;
            }
        }

        String[] findSharedKeys(String[] keys, int count) {
            String[] prev = previousKeys;
            if (prev != null && prev.length == count) {
                int i = 0;
                while (i < count && prev[i] == keys[i]) i++;
                if (i == count) return prev;
            }
            String[][] cache = schemaCache;
            if (cache == null) return null;
            for (String[] c : cache) {
                if (c == null || c.length != count) continue;
                int i = 0;
                while (i < count && c[i] == keys[i]) i++;
                if (i == count) { previousKeys = c; return c; }
            }
            return null;
        }

        void rememberKeys(String[] exactKeys, int count, boolean exemptible) {
            previousKeys = exactKeys;
            String[][] cache = schemaCache;
            if (cache == null) {
                cache = new String[SCHEMA_CACHE_SIZE][];
                schemaCache = cache;
            }
            cache[schemaCacheNext] = exactKeys;
            schemaCacheNext = (schemaCacheNext + 1) & (SCHEMA_CACHE_SIZE - 1);
            // Exemption admission rides this existing share call (issue
            // #194): only shapes above two keys can exempt (adoption needs
            // length above two), longest wins for stability. Tiny objects
            // pay no extra call.
            if (exemptible && count > 2) {
                String[] prev = prevExempt;
                if (prev == null || exactKeys.length > prev.length) prevExempt = exactKeys;
            }
        }

        int peek() { return data[pos] & 0xFF; }

        void skipWs() {
            int p = pos;
            final byte[] d = data;
            final int e = end;
            if (p < e && (d[p] & 0xFF) > ' ') return;   // compact JSON: no whitespace at all
            while (p < e) {
                int b = d[p] & 0xFF;
                if (b != ' ' && b != '\n' && b != '\r' && b != '\t') break;
                p++;
            }
            pos = p;
        }
    }

    /**
     * Parse a JSON value from an InputStream. Reads all bytes and delegates
     * to the byte[]-based parser.
     *
     * @throws IOException if reading from the stream fails
     */
    public static JqValue parse(InputStream in) throws IOException {
        return parse(in.readAllBytes());
    }

    /**
     * Parse a JSON value from a UTF-8 byte array.
     * Avoids constructing an intermediate String from the entire input.
     */
    public static JqValue parse(byte[] bytes) {
        return parse(bytes, 0, bytes.length);
    }

    /**
     * Parse a JSON value from a region of a UTF-8 byte array.
     */
    public static JqValue parse(byte[] bytes, int offset, int length) {
        int end = offset + length;
        // Skip leading whitespace
        while (offset < end && isWsByte(bytes[offset])) offset++;
        // Skip UTF-8 BOM (EF BB BF) if present
        if (end - offset >= 3 && (bytes[offset] & 0xFF) == 0xEF
                && (bytes[offset + 1] & 0xFF) == 0xBB && (bytes[offset + 2] & 0xFF) == 0xBF) {
            offset += 3;
        }
        // Skip whitespace after BOM
        while (offset < end && isWsByte(bytes[offset])) offset++;
        var reader = new JsonByteReader(bytes, offset, end);
        JqValue result = parseValueBytes(reader, 0);
        setSourceLength(result, length);
        return result;
    }

    /**
     * Parse a stream of whitespace-separated JSON values from a UTF-8 byte array.
     */
    public static List<JqValue> parseAll(byte[] bytes) {
        return parseAll(bytes, 0, bytes.length);
    }

    /**
     * Parse a stream of whitespace-separated JSON values from a region of a UTF-8 byte array.
     */
    public static List<JqValue> parseAll(byte[] bytes, int offset, int length) {
        var results = new ArrayList<JqValue>();
        int end = offset + length;
        var reader = new JsonByteReader(bytes, offset, end);
        while (true) {
            reader.skipWs();
            if (reader.pos >= reader.end) break;
            int startPos = reader.pos;
            JqValue value = parseValueBytes(reader, 0);
            if (reader.pos == startPos) throw noProgressError(startPos);
            setSourceLength(value, reader.pos - startPos);
            results.add(value);
        }
        return results;
    }

    private static boolean isWsByte(byte b) {
        return b == ' ' || b == '\n' || b == '\r' || b == '\t';
    }

    // tryShareKeys removed — replaced by JsonReader.findSharedKeys() with 8-entry schema cache

    /** Set source byte length on root values for cache weighing. No-op for scalars and singletons. */
    private static void setSourceLength(JqValue value, int length) {
        if (value instanceof JqObject obj && obj != JqObject.EMPTY) obj.setSourceLengthBytes(length);
        else if (value instanceof JqArray arr && arr != JqArray.EMPTY) arr.setSourceLengthBytes(length);
    }

    /** @hidden */
    public static byte[] cleanUtf8Key(String name) {
        return JsonByteSkipper.cleanUtf8Key(name);
    }

    /** @hidden */
    public static JqValue extractPath(byte[] bytes, int offset, int length,
                                      byte[][] fieldSteps, int[] indexSteps) {
        return JsonByteSkipper.extractPath(bytes, offset, length, fieldSteps, indexSteps);
    }

    /** @hidden */
    public static JqValue extractCollectField(byte[] bytes, int offset, int length,
                                              byte[][] prefixFields, int[] prefixIndices,
                                              byte[][] tailFields, int[] tailIndices) {
        return JsonByteSkipper.extractCollectField(bytes, offset, length,
                prefixFields, prefixIndices, tailFields, tailIndices);
    }

    /** @hidden */
    public static JqValue extractObjectFields(byte[] bytes, int offset, int length,
                                              byte[][] prefixFields, int[] prefixIndices,
                                              String[] outKeys, byte[][] srcFields) {
        return JsonByteSkipper.extractObjectFields(bytes, offset, length,
                prefixFields, prefixIndices, outKeys, srcFields);
    }

    /** @hidden */
    public static boolean strictValidate(byte[] bytes, int offset, int length, ParseOptions options) {
        return StrictByteValidator.validate(bytes, offset, length, options);
    }

    /** @hidden */
    public static JqValue lengthFromBytes(byte[] bytes, int offset, int length,
                                          byte[][] prefixFields, int[] prefixIndices) {
        return JsonByteSkipper.extractLength(bytes, offset, length, prefixFields, prefixIndices);
    }

    /** @hidden */
    public static JqValue keysFromBytes(byte[] bytes, int offset, int length,
                                        byte[][] prefixFields, int[] prefixIndices) {
        return JsonByteSkipper.extractKeys(bytes, offset, length, prefixFields, prefixIndices);
    }

    /** @hidden */
    public static JqValue extractCollectObject(byte[] bytes, int offset, int length,
                                               byte[][] prefixFields, int[] prefixIndices,
                                               String[] outKeys, byte[][] srcFields) {
        return JsonByteSkipper.extractCollectObject(bytes, offset, length,
                prefixFields, prefixIndices, outKeys, srcFields);
    }

    static JqValue parseValueBytes(JsonByteReader r, int depth) {
        r.skipWs();
        // Single diversion keeps this hot dispatch at baseline size: the JIT
        // inlines it at element sites (hot budget 325 bytes), which the
        // inline strict arms broke (+99 bytes). Strict bodies live in the
        // cold parseValueStrict below, never on the lenient path.
        if (r.strict) return parseValueStrict(r, depth);
        if (r.pos >= r.end) return JqNull.NULL;
        int b = r.data[r.pos] & 0xFF;
        return switch (b) {
            case '{' -> parseObjectBytes(r, depth + 1);
            case '[' -> parseArrayBytes(r, depth);
            case '"' -> parseStringBytes(r);
            case 't' -> { r.pos += 4; yield JqBoolean.TRUE; }
            case 'f' -> { r.pos += 5; yield JqBoolean.FALSE; }
            case 'n' -> {
                if (r.pos + 2 < r.end && r.data[r.pos + 1] == 'a' && r.data[r.pos + 2] == 'n') {
                    r.pos += 3;
                    yield JqNumber.of(Double.NaN);
                }
                r.pos += 4;
                yield JqNull.NULL;
            }
            case 'I' -> { r.pos += 8; yield JqNumber.of(Double.POSITIVE_INFINITY); }
            case 'N' -> { r.pos += 3; yield JqNumber.of(Double.NaN); }
            // A single quote can never start a value: without this arm it
            // falls into parseNumberBytes, which yields 0 consuming nothing,
            // and the lenient array loop chews the string char-by-char into
            // garbage (issue #166). Other junk keeps lenient tolerance.
            case '\'' -> throw singleQuoteError();
            default -> parseNumberBytes(r);
        };
    }

    /**
     * Strict value dispatch (cold; only reachable with {@code strict} set).
     * Always-strict, so no flag branches inside: literals verified exactly,
     * {@code NaN}/{@code Infinity} rejected, and structural characters or
     * missing digits fall into {@link #parseNumberBytes}, whose digit-count
     * check rejects them.
     */
    private static JqValue parseValueStrict(JsonByteReader r, int depth) {
        if (r.pos >= r.end) throw strictError(r, "Unexpected end of input");
        int b = r.data[r.pos] & 0xFF;
        return switch (b) {
            case '{' -> parseObjectBytes(r, depth + 1);
            case '[' -> parseArrayBytes(r, depth);
            case '"' -> parseStringBytes(r);
            case 't' -> { expectLiteral(r, "true"); yield JqBoolean.TRUE; }
            case 'f' -> { expectLiteral(r, "false"); yield JqBoolean.FALSE; }
            case 'n' -> { expectLiteral(r, "null"); yield JqNull.NULL; }
            case 'N' -> throw strictError(r, "NaN is not valid JSON");
            case 'I' -> throw strictError(r, "Infinity is not valid JSON");
            default -> parseNumberBytes(r);
        };
    }

    private static JqValue parseArrayBytes(JsonByteReader r, int depth) {
        ArrayDeque<JqValue[]> stack = null;
        int[] stackCounts = null;
        int stackDepth = 0;

        while (r.pos < r.end && (r.data[r.pos] & 0xFF) == '[') {
            depth++;
            if (depth > r.maxDepth) throw new IllegalArgumentException("Exceeds depth limit for parsing");
            r.pos++;
            r.skipWs();

            if (r.pos < r.end && (r.data[r.pos] & 0xFF) == ']') {
                r.pos++;
                return unwindArrayStackBytes(stack, stackCounts, stackDepth, JqArray.EMPTY, r, depth);
            }
            if (r.pos >= r.end) {
                if (r.strict) throw strictError(r, "Unterminated array");
                break;
            }
            if ((r.data[r.pos] & 0xFF) == '[') {
                if (stack == null) { stack = new ArrayDeque<>(); stackCounts = new int[16]; }
                if (stackDepth >= stackCounts.length) stackCounts = java.util.Arrays.copyOf(stackCounts, stackCounts.length * 2);
                stack.push(new JqValue[8]);
                stackCounts[stackDepth++] = 0;
                continue;
            }
            break;
        }

        JqValue[] elems = new JqValue[8];
        int count = 0;
        elems[count++] = parseValueBytes(r, depth);
        r.skipWs();
        while (r.pos < r.end && (r.data[r.pos] & 0xFF) != ']') {
            if (r.strict && (r.data[r.pos] & 0xFF) != ',') {
                throw strictError(r, "Expected ',' or ']' in array");
            }
            r.pos++;
            if (count >= elems.length) elems = java.util.Arrays.copyOf(elems, elems.length * 2);
            elems[count++] = parseValueBytes(r, depth);
            r.skipWs();
        }
        if (r.pos >= r.end) {
            if (r.strict) throw strictError(r, "Unterminated array");
        } else r.pos++;
        JqValue result = JqArray.ofTrusted(elems, count);
        return unwindArrayStackBytes(stack, stackCounts, stackDepth, result, r, depth);
    }

    private static JqValue unwindArrayStackBytes(ArrayDeque<JqValue[]> stack, int[] stackCounts,
                                                  int stackDepth, JqValue result,
                                                  JsonByteReader r, int depth) {
        if (stack == null) return result;
        while (stackDepth > 0) {
            depth--;
            stackDepth--;
            JqValue[] elems = stack.pop();
            int count = stackCounts[stackDepth];
            if (count >= elems.length) elems = java.util.Arrays.copyOf(elems, elems.length * 2);
            elems[count++] = result;
            r.skipWs();
            while (r.pos < r.end && (r.data[r.pos] & 0xFF) != ']') {
                if (r.strict && (r.data[r.pos] & 0xFF) != ',') {
                    throw strictError(r, "Expected ',' or ']' in array");
                }
                r.pos++;
                if (count >= elems.length) elems = java.util.Arrays.copyOf(elems, elems.length * 2);
                elems[count++] = parseValueBytes(r, depth);
                r.skipWs();
            }
            if (r.pos >= r.end) {
                if (r.strict) throw strictError(r, "Unterminated array");
            } else r.pos++;
            result = JqArray.ofTrusted(elems, count);
        }
        return result;
    }

    // Linear duplicate-scan range: at most MAX compares per key with no
    // allocation. Past it, promotion builds a presized HashSet once.
    // Aligned above the inline key/value arrays (8) so small objects never
    // promote; wide objects pay a bounded linear head, then a set sized to
    // skip the early doubling resizes.
    private static final int DUP_LINEAR_MAX = 32;

    /**
     * Double a duplicate-tracking table, rehashing stored key indices.
     * Only the long array allocates; entries are positions, never nodes.
     */
    private static long[] dupGrow(long[] slots, String[] keys, int count) {
        long[] grown = new long[slots.length * 2];
        int mask = grown.length - 1;
        for (int i = 0; i <= count; i++) {
            int hash = JqObject.mix(keys[i].hashCode());
            int slot = hash & mask;
            while (grown[slot] != 0) slot = (slot + 1) & mask;
            grown[slot] = ((long) hash << 32) | (i + 1);
        }
        return grown;
    }

    private static JqObject parseObjectBytes(JsonByteReader r, int depth) {
        if (depth > r.maxDepth) throw new IllegalArgumentException("Exceeds depth limit for parsing");
        r.pos++;
        r.skipWs();
        if (r.pos < r.end && (r.data[r.pos] & 0xFF) == '}') { r.pos++; return JqObject.EMPTY; }

        String[] keys = new String[8];
        JqValue[] values = new JqValue[8];
        int count = 0;
        // Whether the arrays ever grew into scratch buffers. KEEP_LAST can
        // leave the final count at or below 8 after growing, so the scratch
        // decision must not be inferred from the count alone — otherwise the
        // finished object would retain a reusable scratch array that a later
        // wide sibling overwrites.
        boolean grew = false;
        // Strict duplicate tracking: linear scan while the object stays
        // small (no set, no per-key nodes), promoted to a flat
        // open-addressed table once past DUP_LINEAR_MAX. Slots pack the
        // mixed hash in the high 32 bits and the 1-based key index in
        // the low 32 (0 = empty), so probes reject on one int compare
        // and only run equals on hash matches. The mix must avalanche:
        // sequential keys hash sequentially, and open addressing merges
        // sequential homes into long runs (HashMap chains tolerate them,
        // linear probing does not) — hence the shared multiplicative
        // mixer, not a bare shift-xor. Indices (not references) are
        // stored, so buffer growth cannot invalidate the table. Lenient
        // parsing skips detection entirely, so it pays one predictable
        // branch per key and nothing else.
        long[] dupSlots = null;
        int dupSize = 0;
        // Duplicate tracking runs on strict REJECT/KEEP_LAST only;
        // TRUST_UNIQUE skips it entirely and lenient never had it.
        boolean trackDup = r.strict
                && r.duplicatePolicy != ParseOptions.DuplicatePolicy.TRUST_UNIQUE;
        // Caller schema hoisted out of the member loop: loop-invariant per
        // parse, so member keys pay only the null test, never a reload.
        CompiledKeys schema = r.schema;
        // Exemption candidate (issue #194): adopted at the third key so
        // smaller objects stay on the exact base path; null means full
        // tracking. One pointer compare per key while it survives.
        String[] exemptShape = null;
        while (true) {
            r.skipWs();
            if (r.pos >= r.end || (r.data[r.pos] & 0xFF) != '"') {
                throw new IllegalArgumentException("Expected '\"' for object key");
            }
            if (count >= keys.length) {
                // Large object: continue in per-depth scratch buffers, no doubling garbage
                keys = r.growKeys(depth, keys, count);
                values = r.growValues(depth, values, count);
                grew = true;
            }
            int keyStart = r.pos;
            // Keys interned for deduplication and reference equality in JqObject.get().
            // With a caller schema, byte-match first (no hash, no probes);
            // anything else takes the full path below. One predictable
            // branch per key; null-schema parses keep the direct call.
            keys[count] = schema != null
                    ? parseKeyWithSchema(r, schema, count)
                    : parseAndInternKeyBytes(r);
            boolean dup = false;
            if (trackDup) {
                String key = keys[count];
                // Adopt the previous shape once two keys are known; inline
                // (not a call) so ≥3-key objects pay branches, not call
                // overhead. Smaller objects never engage and stay on the
                // exact base path.
                if (count == 2) {
                    String[] prev = r.prevExempt;
                    if (prev != null && prev.length > 2 && prev[0] == keys[0]
                            && prev[1] == keys[1]) {
                        exemptShape = prev;
                    }
                }
                // While the key matches the live exempt shape at this
                // position, the prefix is proven unique and no work runs.
                // Escaped keys that decode equal but are not identical
                // instances diverge here into full tracking. Any later
                // divergence resumes tracking below; the linear scan is
                // stateless and the table bulk-loads history on promotion.
                if (exemptShape != null && (count >= exemptShape.length
                        || exemptShape[count] != key)) {
                    exemptShape = null;
                }
                if (exemptShape == null) {
                    if (dupSlots != null) {
                        int hash = JqObject.mix(key.hashCode());
                        int mask = dupSlots.length - 1;
                        int slot = hash & mask;
                        while (true) {
                            long entry = dupSlots[slot];
                            if (entry == 0) {
                                dupSlots[slot] = ((long) hash << 32) | (count + 1);
                                if (++dupSize * 4 >= dupSlots.length * 3) {
                                    dupSlots = dupGrow(dupSlots, keys, count);
                                }
                                break;
                            }
                            int idx = (int) entry - 1;
                            if ((int) (entry >>> 32) == hash
                                    && (keys[idx] == key || keys[idx].equals(key))) {
                                dup = true;
                                break;
                            }
                            slot = (slot + 1) & mask;
                        }
                    } else {
                        // Escaped keys may not be interned, so == needs the
                        // equals fallback (same rule as the KEEP_LAST scan below).
                        // Stateless over all prior keys, so pre-divergence
                        // keys are covered without any insertion history.
                        for (int i = 0; i < count; i++) {
                            if (keys[i] == key || keys[i].equals(key)) {
                                dup = true;
                                break;
                            }
                        }
                        if (!dup && count >= DUP_LINEAR_MAX) {
                            // Genuinely past the linear range: take the
                            // retained per-depth table when it fits, else a
                            // fresh one. A dup at exactly MAX leaves count
                            // frozen, so an always-tracking object can only
                            // reach past MAX here after an exempt prefix
                            // diverged late with no table yet built.
                            dupSlots = r.checkoutDupTable(depth);
                            if (dupSlots == null) dupSlots = new long[128];
                            int mask = dupSlots.length - 1;
                            for (int i = 0; i <= count; i++) {
                                int hash = JqObject.mix(keys[i].hashCode());
                                int slot = hash & mask;
                                while (dupSlots[slot] != 0) slot = (slot + 1) & mask;
                                dupSlots[slot] = ((long) hash << 32) | (i + 1);
                            }
                            dupSize = count + 1;
                        }
                    }
                }
            }
            if (dup && r.duplicatePolicy == ParseOptions.DuplicatePolicy.REJECT) {
                throw duplicateKeyError(r, keys[count], keyStart);
            }
            r.skipWs();
            if (r.strict && (r.pos >= r.end || (r.data[r.pos] & 0xFF) != ':')) {
                throw strictError(r, "Expected ':' in object");
            }
            r.pos++; // skip :
            JqValue parsed = parseValueBytes(r, depth);
            if (dup) {
                // KEEP_LAST (serde): the later value wins at the first-seen
                // key position (LinkedHashMap put semantics). The count stays
                // put, so the trailing slot is simply overwritten next round.
                for (int i = 0; i < count; i++) {
                    if (keys[i] == keys[count] || keys[i].equals(keys[count])) {
                        values[i] = parsed;
                        break;
                    }
                }
            } else {
                values[count] = parsed;
                count++;
            }
            r.skipWs();
            if (r.pos >= r.end || (r.data[r.pos] & 0xFF) == '}') {
                if (r.pos >= r.end && r.strict) throw strictError(r, "Unterminated object");
                r.pos++;
                break;
            }
            if (r.strict && (r.data[r.pos] & 0xFF) != ',') {
                throw strictError(r, "Expected ',' or '}' in object");
            }
            r.pos++; // skip ,
        }
        // Objects that overflowed into the scratch buffers get exact-size arrays; small
        // objects keep the arrays they were built in, as before.
        boolean scratch = grew;
        if (scratch) values = java.util.Arrays.copyOf(values, count);
        if (scratch) r.releaseScratchIfWasteful(depth, keys.length, count);
        if (dupSlots != null) r.retainDupTable(depth, dupSlots, count);
        // Reference equality is safe because all keys are interned.
        String[] sharedKeys = r.findSharedKeys(keys, count);
        if (sharedKeys != null) {
            if (trackDup && count > 2) r.rememberExempt(sharedKeys);
            return JqObject.ofArrays(sharedKeys, values, count);
        }
        String[] exactKeys = (scratch || count != keys.length) ? java.util.Arrays.copyOf(keys, count) : keys;
        r.rememberKeys(exactKeys, count, trackDup);
        return JqObject.ofArrays(exactKeys, values, count);
    }

    /** Parse a JSON string value from bytes, returning a deferred JqString. */
    private static JqString parseStringBytes(JsonByteReader r) {
        r.pos++; // skip opening "
        int contentStart = r.pos;

        // SWAR fast path: scan 8 bytes at a time for quote or backslash.
        // In valid UTF-8, 0x22 (") and 0x5C (\) only appear as single-byte
        // characters -- continuation bytes are 0x80-0xBF, so byte scanning is safe.
        while (r.pos + 8 <= r.end) {
            long word = SwarUtil.loadLong(r.data, r.pos);
            long quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
            long bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
            long anyHit = quoteHits | bsHits;
            if (anyHit != 0) {
                r.pos += SwarUtil.getIndex(anyHit);
                int b = r.data[r.pos] & 0xFF;
                if (b == '"') {
                    int contentEnd = r.pos;
                    r.pos++;
                    return JqString.deferredBytes(r.data, contentStart, contentEnd, false);
                }
                // Must be backslash
                return parseDeferredWithEscapesBytes(r, contentStart);
            }
            r.pos += 8;
        }
        // Scalar tail for remaining < 8 bytes
        while (r.pos < r.end) {
            int b = r.data[r.pos] & 0xFF;
            if (b == '"') {
                int contentEnd = r.pos;
                r.pos++;
                return JqString.deferredBytes(r.data, contentStart, contentEnd, false);
            }
            if (b == '\\') {
                return parseDeferredWithEscapesBytes(r, contentStart);
            }
            r.pos++;
        }
        throw new IllegalArgumentException("Unterminated string");
    }

    private static JqString parseDeferredWithEscapesBytes(JsonByteReader r, int contentStart) {
        // SWAR resume (issue #161): scan 8 bytes at a time for the next
        // quote or backslash, exactly like the clean fast path. An escaped
        // quote still opens with a backslash, so landing on either marker
        // is exact — handle the escape with the identical landing positions
        // as the scalar path, then resume block scanning. UTF-8 safety is
        // the same argument: continuation bytes never match either marker.
        //
        // Density gate: SWAR setup per hit-word is pure overhead when
        // nearly every word hits (escape-dense strings), so after 4
        // consecutive hit-words take one bounded scalar burst (same body as
        // the tail loop, via scanScalar) and re-check. Sparse shapes almost
        // never trip the gate; dense shapes approach scalar parity instead
        // of paying word setup per escape. Both constants are heuristics.
        int streak = 0;
        while (r.pos + 8 <= r.end) {
            if (streak >= 8) {
                JqString burst = scanScalar(r, contentStart, Math.min(r.pos + 256, r.end));
                if (burst != null) return burst;
                streak = 0;
                continue;
            }
            long word = SwarUtil.loadLong(r.data, r.pos);
            long anyHit = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN)
                    | SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
            if (anyHit == 0) {
                r.pos += 8;
                streak = 0;
                continue;
            }
            streak++;
            r.pos += SwarUtil.getIndex(anyHit);
            int b = r.data[r.pos] & 0xFF;
            if (b == '"') {
                int contentEnd = r.pos;
                r.pos++;
                return JqString.deferredBytes(r.data, contentStart, contentEnd, true, r.loneReplace);
            }
            // Must be backslash: same handling as the scalar tail below.
            r.pos++; // skip backslash
            if (r.strict) validateEscapeBytes(r);
            else if (r.pos < r.end && (r.data[r.pos] & 0xFF) == 'u') r.pos += 4;
            r.pos++;
        }
        // Scalar tail for remaining < 8 bytes.
        while (r.pos < r.end) {
            int b = r.data[r.pos] & 0xFF;
            if (b == '"') {
                int contentEnd = r.pos;
                r.pos++;
                return JqString.deferredBytes(r.data, contentStart, contentEnd, true, r.loneReplace);
            }
            if (b == '\\') {
                r.pos++; // skip backslash
                if (r.strict) validateEscapeBytes(r);
                else if (r.pos < r.end && (r.data[r.pos] & 0xFF) == 'u') r.pos += 4;
            }
            r.pos++;
        }
        throw new IllegalArgumentException("Unterminated string");
    }

    /**
     * Scalar quote/backslash scan to {@code bound}, sharing the exact body
     * of the tail loop above (keep the two in sync: quote returns the
     * deferred string, backslash handling lands identically, anything else
     * advances one). Returns null when the bound is reached with no quote
     * so the caller resumes block scanning.
     */
    private static JqString scanScalar(JsonByteReader r, int contentStart, int bound) {
        while (r.pos < bound) {
            int b = r.data[r.pos] & 0xFF;
            if (b == '"') {
                int contentEnd = r.pos;
                r.pos++;
                return JqString.deferredBytes(r.data, contentStart, contentEnd, true, r.loneReplace);
            }
            if (b == '\\') {
                r.pos++; // skip backslash
                if (r.strict) validateEscapeBytes(r);
                else if (r.pos < r.end && (r.data[r.pos] & 0xFF) == 'u') r.pos += 4;
            }
            r.pos++;
        }
        return null;
    }

    /** Parse a JSON string from bytes and return the raw Java String (for object keys). */
    /**
     * Parse a JSON object key from bytes with fused SWAR scanning + hash computation.
     * Single-pass approach: hash is computed during the SWAR scan, eliminating
     * a separate pass over the key bytes. Cache verification uses byte-level
     * comparison via stored key bytes (quad-style, avoids char-by-char crossing).
     */
    private static String parseAndInternKeyBytes(JsonByteReader r) {
        final byte[] d = r.data;
        final int end = r.end;
        final int start = r.pos + 1;
        int p = start;
        if (p + 8 <= end) {
            long w0 = SwarUtil.loadLong(d, p);
            long hit = SwarUtil.applyPattern(w0, SwarUtil.QUOTE_PATTERN)
                     | SwarUtil.applyPattern(w0, SwarUtil.BACKSLASH_PATTERN);
            if (hit != 0) {
                int len = SwarUtil.getIndex(hit);
                if ((d[start + len] & 0xFF) == '"') {
                    r.pos = start + len + 1;
                    long masked = len == 0 ? 0L : (w0 & (-1L >>> (64 - (len << 3))));
                    return internShortKey(d, start, len, masked);
                }
                return internKeyEscaped(r, start);
            }
            p += 8;
            while (p + 8 <= end) {
                long word = SwarUtil.loadLong(d, p);
                hit = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN)
                    | SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
                if (hit != 0) {
                    p += SwarUtil.getIndex(hit);
                    if ((d[p] & 0xFF) == '"') {
                        r.pos = p + 1;
                        return internLongKey(d, start, p, w0);
                    }
                    return internKeyEscaped(r, start);
                }
                p += 8;
            }
        }
        while (p < end) {
            int b = d[p] & 0xFF;
            if ((b == '"') | (b == '\\')) {
                if (b == '"') {
                    r.pos = p + 1;
                    return internKeyBytes(d, start, p);
                }
                return internKeyEscaped(r, start);
            }
            p++;
        }
        return internKeyEscaped(r, start);
    }

    /** Cold path: escape inside the key. Kept out of the scan loop. */
    private static String internKeyEscaped(JsonByteReader r, int start) {
        r.pos = start - 1;
        return internFieldName(parseStringRawBytes(r));
    }

    /**
     * Parse a key against a caller-compiled schema (opt-in #1
     * exploration): scan bytes comparing to the expected spelling with no
     * hash accumulation. A full match returns the canonical instance
     * directly — no probes, no verification re-reads. Any divergence
     * (different order or content, extra keys, escaped spellings, length
     * mismatch, truncated input) falls back to the full path with the
     * reader position untouched, so behavior is identical to unscanned
     * parsing. Only called with a non-null schema.
     */
    private static String parseKeyWithSchema(JsonByteReader r, CompiledKeys schema, int count) {
        if (count >= schema.keys.length) return parseAndInternKeyBytes(r);
        byte[] expected = schema.bytes[count];
        if (expected == null) return parseAndInternKeyBytes(r);
        final byte[] d = r.data;
        final int start = r.pos + 1;
        final int n = expected.length;
        final int close = start + n;
        if (close < r.end && d[close] == '"'
                && java.util.Arrays.equals(d, start, close, expected, 0, n)) {
            r.pos = close + 1;
            return schema.keys[count];
        }
        return parseAndInternKeyBytes(r);
    }

    /**
     * Intern a key using a pre-computed hash and quad-based verification.
     * The hash was computed during the SWAR scan (fused, no separate pass).
     *
     * <p>Verification strategy (Jackson-inspired):</p>
     * <ul>
     *   <li>Fast reject: compare hash (1 int) and length (1 int)</li>
     *   <li>Keys ≤ 12 bytes: compare 1-3 quads (int comparisons, no byte crossing)</li>
     *   <li>Keys &gt; 12 bytes: compare first 3 quads + matchBytes for remainder</li>
     * </ul>
     *
     * <p>Multi-slot linear probing (max 4 probes) replaces single-slot eviction.</p>
     */
    private static String internKeyBytes(byte[] data, int start, int end) {
        int keyLen = end - start;
        if (keyLen < 8) {
            return internShortKey(data, start, keyLen, packShortBytes(data, start, keyLen));
        }
        return internLongKey(data, start, end, SwarUtil.loadLong(data, start));
    }

    /** Fast path for keys < 8 bytes: w0 + keyLen uniquely identify the full key. */
    private static String internShortKey(byte[] data, int start, int keyLen, long w0) {
        int hash = hashShortWord(w0, keyLen);
        InternSlot[] l1 = INTERN_L1.get();
        for (int p = 0; p < L1_MAX_PROBES; p++) {
            InternSlot cached = l1[(hash + p) & L1_MASK];
            if (cached != null && cached.hash == hash && cached.qlen == keyLen && cached.w0 == w0) {
                return cached.key;
            }
        }
        int firstEmpty = -1;
        for (int probe = 0; probe < INTERN_MAX_PROBES; probe++) {
            int s = (hash + probe) & INTERN_MASK;
            InternSlot slot = INTERN_SLOTS[s];
            if (slot == null) {
                if (firstEmpty < 0) firstEmpty = s;
                break;
            }
            if (slot.hash != hash || slot.qlen != keyLen || slot.w0 != w0) continue;
            l1[hash & L1_MASK] = slot;
            return slot.key;
        }
        String result = new String(data, start, keyLen, java.nio.charset.StandardCharsets.UTF_8);
        result.hashCode();
        int storeSlot = firstEmpty >= 0 ? firstEmpty : (hash & INTERN_MASK);
        InternSlot newSlot = new InternSlot(result,
                java.util.Arrays.copyOfRange(data, start, start + keyLen),
                hash, w0, 0L, keyLen);
        INTERN_SLOTS[storeSlot] = newSlot;
        l1[hash & L1_MASK] = newSlot;
        return result;
    }

    /** Path for keys >= 8 bytes: w0 (0..7), wLast (len-8..len-1), and middle longs if len > 16. */
    private static String internLongKey(byte[] data, int start, int end, long w0) {
        int keyLen = end - start;
        long wLast = SwarUtil.loadLong(data, end - 8);
        long w1 = keyLen > 16 ? SwarUtil.loadLong(data, start + 8) : 0L;
        int hash = hashKeyWords(w0, w1, wLast, keyLen);

        InternSlot[] l1 = INTERN_L1.get();
        for (int p = 0; p < L1_MAX_PROBES; p++) {
            InternSlot cached = l1[(hash + p) & L1_MASK];
            if (cached != null && cached.hash == hash && cached.qlen == keyLen
                    && cached.w0 == w0 && cached.wLast == wLast
                    && (keyLen <= 16 || matchMiddleLongs(cached.keyBytes, data, start, keyLen))) {
                return cached.key;
            }
        }

        int firstEmpty = -1;
        for (int probe = 0; probe < INTERN_MAX_PROBES; probe++) {
            int s = (hash + probe) & INTERN_MASK;
            InternSlot slot = INTERN_SLOTS[s];
            if (slot == null) {
                if (firstEmpty < 0) firstEmpty = s;
                break;
            }
            if (slot.hash != hash || slot.qlen != keyLen) continue;
            if (slot.w0 != w0 || slot.wLast != wLast) continue;
            if (keyLen > 16 && !matchMiddleLongs(slot.keyBytes, data, start, keyLen)) continue;
            l1[hash & L1_MASK] = slot;
            return slot.key;
        }

        String result = new String(data, start, keyLen, java.nio.charset.StandardCharsets.UTF_8);
        result.hashCode();
        int storeSlot = firstEmpty >= 0 ? firstEmpty : (hash & INTERN_MASK);
        InternSlot newSlot = new InternSlot(result,
                java.util.Arrays.copyOfRange(data, start, end),
                hash, w0, wLast, keyLen);
        INTERN_SLOTS[storeSlot] = newSlot;
        l1[hash & L1_MASK] = newSlot;
        return result;
    }

    /**
     * Look up a field name in the intern table by byte range without inserting.
     * Returns the cached instance on a hit, or null on a miss (including any
     * range containing non-ASCII bytes, which take the String interning path).
     */
    public static String probeFieldName(byte[] data, int start, int end) {
        int keyLen = end - start;
        if (!SwarUtil.isAscii(data, start, keyLen)) return null;
        long w0, wLast;
        int hash;
        if (keyLen < 8) {
            w0 = packShortBytes(data, start, keyLen);
            wLast = 0L;
            hash = hashShortWord(w0, keyLen);
        } else {
            w0 = SwarUtil.loadLong(data, start);
            wLast = SwarUtil.loadLong(data, end - 8);
            long w1 = keyLen > 16 ? SwarUtil.loadLong(data, start + 8) : 0L;
            hash = hashKeyWords(w0, w1, wLast, keyLen);
        }

        InternSlot[] l1 = INTERN_L1.get();
        for (int p = 0; p < L1_MAX_PROBES; p++) {
            InternSlot cached = l1[(hash + p) & L1_MASK];
            if (cached != null && cached.hash == hash && cached.qlen == keyLen && cached.w0 == w0
                    && (keyLen < 8 || (cached.wLast == wLast
                        && (keyLen <= 16 || matchMiddleLongs(cached.keyBytes, data, start, keyLen))))) {
                return cached.key;
            }
        }
        for (int probe = 0; probe < INTERN_MAX_PROBES; probe++) {
            int s = (hash + probe) & INTERN_MASK;
            InternSlot slot = INTERN_SLOTS[s];
            if (slot == null) return null;
            if (slot.hash != hash || slot.qlen != keyLen || slot.w0 != w0) continue;
            if (keyLen >= 8) {
                if (slot.wLast != wLast) continue;
                if (keyLen > 16 && !matchMiddleLongs(slot.keyBytes, data, start, keyLen)) continue;
            }
            l1[hash & L1_MASK] = slot;
            return slot.key;
        }
        return null;
    }

    /** Compare bytes [8, keyLen - 8) using 8-byte loads (caller guarantees keyLen > 16). */
    private static boolean matchMiddleLongs(byte[] cached, byte[] data, int dataStart, int keyLen) {
        int limit = keyLen - 8;
        for (int i = 8; i + 8 <= limit; i += 8) {
            if (SwarUtil.loadLong(cached, i) != SwarUtil.loadLong(data, dataStart + i)) return false;
        }
        int tail = limit - 8;
        return SwarUtil.loadLong(cached, tail) == SwarUtil.loadLong(data, dataStart + tail);
    }

    private static String parseStringRawBytes(JsonByteReader r) {
        r.pos++; // skip opening "
        int start = r.pos;

        // SWAR fast path: scan 8 bytes at a time for quote or backslash
        while (r.pos + 8 <= r.end) {
            long word = SwarUtil.loadLong(r.data, r.pos);
            long quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
            long bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
            long anyHit = quoteHits | bsHits;
            if (anyHit != 0) {
                r.pos += SwarUtil.getIndex(anyHit);
                if ((r.data[r.pos] & 0xFF) == '"') {
                    String result = new String(r.data, start, r.pos - start, java.nio.charset.StandardCharsets.UTF_8);
                    r.pos++;
                    return result;
                }
                break; // backslash -- fall through to slow path
            }
            r.pos += 8;
        }
        // Scalar tail: scan remaining < 8 bytes
        while (r.pos < r.end) {
            int b = r.data[r.pos] & 0xFF;
            if (b == '"') {
                String result = new String(r.data, start, r.pos - start, java.nio.charset.StandardCharsets.UTF_8);
                r.pos++;
                return result;
            }
            if (b == '\\') break;
            r.pos++;
        }

        // Slow path: string contains escape sequences
        // Convert the byte range to String first, then process escapes
        int scanStart = start;
        // Find closing quote
        int escStart = r.pos;
        while (r.pos < r.end) {
            int b = r.data[r.pos] & 0xFF;
            if (b == '"') break;
            if (b == '\\') {
                r.pos++;
                if (r.strict) validateEscapeBytes(r, true); // keys always strict
                else if (r.pos < r.end && (r.data[r.pos] & 0xFF) == 'u') r.pos += 4;
            }
            r.pos++;
        }
        int contentEnd = r.pos;
        r.pos++; // skip closing "
        String raw = new String(r.data, start, contentEnd - start, java.nio.charset.StandardCharsets.UTF_8);
        return JqString.unescapeJson(raw, 0, raw.length());
    }

    private static JqNumber parseNumberBytes(JsonByteReader r) {
        int start = r.pos;
        boolean negative = false;

        if (r.pos < r.end && (r.data[r.pos] & 0xFF) == '-') {
            negative = true;
            r.pos++;
            if (r.pos < r.end) {
                if ((r.data[r.pos] & 0xFF) == 'I') {
                    if (r.strict) throw strictError(r, "Infinity is not valid JSON");
                    r.pos += 8;
                    return JqNumber.of(Double.NEGATIVE_INFINITY);
                }
                if ((r.data[r.pos] & 0xFF) == 'N') {
                    if (r.strict) throw strictError(r, "NaN is not valid JSON");
                    r.pos += 3;
                    return JqNumber.of(Double.NaN);
                }
            }
        }

        long acc = 0;
        int intDigitCount = 0;
        while (r.pos < r.end) {
            int d = (r.data[r.pos] & 0xFF) - '0';
            if (d < 0 || d > 9) break;
            // No overflow bookkeeping: at most 18 digits reach the fast
            // paths below and 10^18-1 fits in a long, so any wraparound
            // implies 19+ digits, which the count gates reject anyway.
            acc = acc * 10 + d;
            intDigitCount++;
            r.pos++;
        }

        boolean isDecimal = false;
        long fracPart = 0;
        int fracCount = 0;
        if (r.pos < r.end && (r.data[r.pos] & 0xFF) == '.') {
            isDecimal = true;
            r.pos++;
            while (r.pos < r.end) {
                int d = (r.data[r.pos] & 0xFF) - '0';
                if (d < 0 || d > 9) break;
                if (fracCount < 18) { fracPart = fracPart * 10 + d; fracCount++; }
                r.pos++;
            }
            if (r.strict && fracCount == 0) throw strictError(r, "Invalid number");
        }

        int expValue = 0;
        int expCount = 0;
        if (r.pos < r.end && ((r.data[r.pos] & 0xFF) == 'e' || (r.data[r.pos] & 0xFF) == 'E')) {
            isDecimal = true;
            r.pos++;
            boolean expNegative = false;
            if (r.pos < r.end && (r.data[r.pos] & 0xFF) == '-') { expNegative = true; r.pos++; }
            else if (r.pos < r.end && (r.data[r.pos] & 0xFF) == '+') { r.pos++; }
            // Leading zeros are not significant in an exponent (valid JSON
            // per RFC 8259): skip them so the 9-digit accumulation window
            // and the fast-path digit count cover significant digits only.
            // Without this, 10+ digit exponents burned the window on zeros
            // and "1e0000000001" read as 1e0 (issue #216). A lone trailing
            // zero is the exponent's value and stays counted.
            while (r.pos + 1 < r.end && (r.data[r.pos] & 0xFF) == '0'
                    && (r.data[r.pos + 1] & 0xFF) >= '0' && (r.data[r.pos + 1] & 0xFF) <= '9') {
                r.pos++;
            }
            while (r.pos < r.end) {
                int d = (r.data[r.pos] & 0xFF) - '0';
                if (d < 0 || d > 9) break;
                // Past 9 digits the magnitude is decisive (far outside the
                // ±18 fast-path window); keep counting digits for validation
                // but stop accumulating so the int cannot wrap around.
                if (expCount < 9) expValue = expValue * 10 + d;
                expCount++;
                r.pos++;
            }
            if (r.strict && expCount == 0) throw strictError(r, "Invalid number");
            if (expNegative) expValue = -expValue;
        }

        // Single branch when off: canonical numbers short-circuit before any load.
        if (r.strict && (intDigitCount == 0 || (intDigitCount > 1
                && (r.data[negative ? start + 1 : start] & 0xFF) == '0'))) {
            throw strictError(r, "Invalid number");
        }

        if (!isDecimal && intDigitCount <= 18) {
            // Integer-lexed negative zero is a float (serde/jq distinguish -0 from 0).
            if (negative && acc == 0) return JqNumber.of(-0.0, true);
            return JqNumber.of(negative ? -acc : acc);
        }

        if (isDecimal && intDigitCount <= 15 && fracCount <= 15) {
            int totalDigits = intDigitCount + fracCount;
            if (totalDigits <= 15 && expValue >= -18 && expValue <= 18) {
                // Single-conversion decimal fast path: fold all significant
                // digits into one exact long (< 10^15 < 2^53), then ONE
                // correctly-rounded division or multiplication by an exact
                // power of ten. The previous two-step form (fraction
                // divide, add, exponent divide) double-rounded: about 21%
                // of in-domain literals landed 1 ULP off the fallback's
                // correctly-rounded double (3M-case sweep vs
                // Double.parseDouble). Scales beyond +-22 have no exact
                // power-of-ten double, so those literals take the exact
                // BigDecimal fallback below rather than a second rounding.
                int scale = fracCount - expValue; // value = N / 10^scale
                if (scale >= -22 && scale <= 22) {
                    long n = fracCount > 0 ? acc * POW10_LONG[fracCount] + fracPart : acc;
                    double value = scale >= 0
                            ? (double) n / POW10[scale]
                            : (double) n * POW10[-scale];
                    return JqNumber.of(negative ? -value : value, isDecimal);
                }
            }
        }

        return parseNumberFallback(r.data, start, r.pos, isDecimal, negative);
    }

    /** The char parser shares the fallback without allocating a substring. */
    private static JqNumber parseNumberFallback(String source, int start, int end,
                                                 boolean isDecimal, boolean negative) {
        int length = end - start;
        // Only literals longer than a 19-digit long can be beyond-long;
        // shorter ones take the shared path with zero added work.
        if (!isDecimal && length - (negative ? 1 : 0) > 19) {
            int scan = negative ? 1 : 0;
            while (scan < length && source.charAt(start + scan) == '0') scan++;
            int digits = length - scan;
            if (digits > 19 || (digits == 19 && !fitsLongLiteral(source, start + scan, negative))) {
                // Beyond long: slice the normalized digits directly, no buffer copy.
                String literal = source.substring(start + scan, end);
                if (negative) literal = "-" + literal;
                return JqNumber.ofDeferredInteger(literal);
            }
        }
        char[] chars = numberBuffer(length);
        source.getChars(start, end, chars, 0);
        return parseNumberChars(chars, length, isDecimal, negative);
    }

    /** Numeric tokens contain only ASCII; BigDecimal can parse the copied slice directly. */
    private static JqNumber parseNumberFallback(byte[] source, int start, int end,
                                                 boolean isDecimal, boolean negative) {
        int length = end - start;
        if (!isDecimal && length - (negative ? 1 : 0) > 19) {
            int scan = negative ? 1 : 0;
            while (scan < length && source[start + scan] == '0') scan++;
            int digits = length - scan;
            if (digits > 19 || (digits == 19 && !fitsLongLiteral(source, start + scan, negative))) {
                String literal = new String(source, start + scan, digits, java.nio.charset.StandardCharsets.UTF_8);
                if (negative) literal = "-" + literal;
                return JqNumber.ofDeferredInteger(literal);
            }
        }
        char[] chars = numberBuffer(length);
        for (int i = 0; i < length; i++) {
            chars[i] = (char) (source[start + i] & 0xFF);
        }
        return parseNumberChars(chars, length, isDecimal, negative);
    }

    private static char[] numberBuffer(int length) {
        char[] chars = NUMBER_BUFFER.get();
        if (length <= chars.length) return chars;
        char[] expanded = new char[length];
        if (length <= MAX_NUMBER_BUFFER_CHARS) NUMBER_BUFFER.set(expanded);
        return expanded;
    }

    /** Range-check integer literals before conversion: overflow is not an exceptional input. */
    private static JqNumber parseNumberChars(char[] chars, int length,
                                             boolean isDecimal, boolean negative) {
        if (!isDecimal) {
            int first = negative ? 1 : 0;
            while (first < length && chars[first] == '0') first++;
            int digits = length - first;
            if (digits < 19 || (digits == 19 && fitsLongLiteral(chars, first, negative))) {
                // Accumulate negatively so Long.MIN_VALUE is representable too.
                long parsed = 0;
                for (int i = first; i < length; i++) {
                    parsed = parsed * 10 - (chars[i] - '0');
                }
                if (parsed == 0 && negative) return JqNumber.of(-0.0, true);
                return JqNumber.of(negative ? parsed : -parsed);
            }
            // Beyond long: retain the normalized significant digits and defer
            // conversion until first numeric access.
            return parseDeferredInteger(chars, first, digits, negative);
        }
        try {
            return JqNumber.of(new BigDecimal(chars, 0, length), isDecimal);
        } catch (NumberFormatException | ArithmeticException e) {
            // Extreme exponents retain the existing double fallback. Only
            // this exceptional path needs a String.
            return JqNumber.of(Double.parseDouble(new String(chars, 0, length)), isDecimal);
        }
    }

    /**
     * Beyond-long integer literals: at least 20 significant digits (or a
     * 19-digit overflow, proven by the caller). Copies the normalized
     * significant digits (leading zeros were skipped into {@code first})
     * into an owned String and defers conversion — parsing pays only the
     * copy, numeric access materializes the eager-identical value.
     */
    private static JqNumber parseDeferredInteger(char[] chars, int first, int digits, boolean negative) {
        String literal = new String(chars, first, digits);
        if (negative) literal = "-" + literal;
        return JqNumber.ofDeferredInteger(literal);
    }

    /** Compare exactly 19 significant digits against the appropriate signed-long boundary. */
    private static boolean fitsLongLiteral(char[] chars, int first, boolean negative) {
        String limit = negative ? "9223372036854775808" : "9223372036854775807";
        for (int i = 0; i < limit.length(); i++) {
            int difference = chars[first + i] - limit.charAt(i);
            if (difference != 0) return difference < 0;
        }
        return true;
    }

    /** String-slice variant of the 19-digit boundary check, for the pre-gate. */
    private static boolean fitsLongLiteral(String source, int offset, boolean negative) {
        String limit = negative ? "9223372036854775808" : "9223372036854775807";
        for (int i = 0; i < limit.length(); i++) {
            int difference = source.charAt(offset + i) - limit.charAt(i);
            if (difference != 0) return difference < 0;
        }
        return true;
    }

    /** Byte-slice variant (digits are validated ASCII, so masking is exact). */
    private static boolean fitsLongLiteral(byte[] source, int offset, boolean negative) {
        String limit = negative ? "9223372036854775808" : "9223372036854775807";
        for (int i = 0; i < limit.length(); i++) {
            int difference = (source[offset + i] & 0xFF) - limit.charAt(i);
            if (difference != 0) return difference < 0;
        }
        return true;
    }

    /**
     * Index into a JqValue: array[number], object["key"], null[anything] = null.
     * Shared by both the bytecode VM and the tree-walk evaluator.
     */
    public static JqValue indexValue(JqValue base, JqValue index) {
        return switch (base) {
            case JqArray arr when index instanceof JqNumber n -> {
                if (n.isNaN()) yield JqNull.NULL;
                yield arr.get((int) n.longValue());
            }
            case JqObject obj when index instanceof JqString s -> obj.get(s.stringValue());
            case JqNull _ -> JqNull.NULL;
            default -> throw new JqTypeError("Cannot index " + base.type().jqName()
                    + " with " + index.type().jqName() + " (" + index.toJsonString() + ")");
        };
    }

    /**
     * Depth-limited JSON serialization for tojson.
     * Uses iterative array handling to avoid stack overflow on deeply nested structures.
     * At depths exceeding MAX_SERIALIZE_DEPTH, outputs "&lt;skipped: too deep&gt;" instead of
     * recursing further — matching jq's behavior for extremely nested structures.
     */
    public static String toJsonStringDepthLimited(JqValue val) {
        StringBuilder sb = SERIALIZER_BUFFER.get();
        sb.setLength(0);
        appendJsonDepthLimited(val, sb, 0);
        String result = sb.toString();
        if (sb.capacity() > SERIALIZE_BUFFER_MAX_RETAINED) {
            SERIALIZER_BUFFER.set(new StringBuilder(SERIALIZE_BUFFER_INIT));
        }
        return result;
    }

    private static void appendJsonDepthLimited(JqValue val, StringBuilder sb, int depth) {
        // Handle arrays iteratively to avoid stack overflow on deeply nested structures
        int arrayNesting = 0;
        while (val instanceof JqArray arr) {
            depth++;
            if (depth > MAX_SERIALIZE_DEPTH) {
                sb.append("\"<skipped: too deep>\"");
                for (int i = 0; i < arrayNesting; i++) sb.append(']');
                return;
            }
            var elements = arr.arrayValue();
            if (elements.isEmpty()) {
                sb.append("[]");
                for (int i = 0; i < arrayNesting; i++) sb.append(']');
                return;
            }
            sb.append('[');
            arrayNesting++;
            // If single-element array whose element is also an array, continue iteratively
            if (elements.size() == 1) {
                val = elements.get(0);
                continue; // loop back to check if it's another array
            }
            // Multi-element array: serialize first element iteratively, rest recursively
            appendJsonDepthLimited(elements.get(0), sb, depth);
            for (int i = 1; i < elements.size(); i++) {
                sb.append(',');
                appendJsonDepthLimited(elements.get(i), sb, depth);
            }
            for (int i = 0; i < arrayNesting; i++) sb.append(']');
            return;
        }
        // Non-array value: use appendTo for scalars and objects
        if (val instanceof JqObject obj) {
            if (depth > MAX_SERIALIZE_DEPTH) {
                sb.append("\"<skipped: too deep>\"");
            } else {
                sb.append('{');
                boolean first = true;
                for (var e : obj.objectValue().entrySet()) {
                    if (!first) sb.append(',');
                    first = false;
                    sb.append('"');
                    JqString.escapeJson(e.getKey(), sb);
                    sb.append("\":");
                    appendJsonDepthLimited(e.getValue(), sb, depth + 1);
                }
                sb.append('}');
            }
        } else {
            val.appendTo(sb);
        }
        for (int i = 0; i < arrayNesting; i++) sb.append(']');
    }
}
