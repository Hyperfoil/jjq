package io.hyperfoil.tools.jjq.value;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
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

    // Lenient-parser depth ceiling (strict/binding uses the lower
    // ParseOptions.DEFAULT_MAX_DEPTH so untrusted documents cannot exhaust
    // the stack during recursive binding).
    static final int MAX_PARSE_DEPTH = 10000;
    private static final int MAX_SERIALIZE_DEPTH = 10001;
    private static final int SERIALIZE_BUFFER_INIT = 8192;
    static final int SERIALIZE_BUFFER_MAX_RETAINED = 1024 * 1024; // 1MB
    // Cap on extrapolated structural size hints (issue #331) so skewed or
    // adversarial arrays cannot trigger excessive pre-allocation while still
    // sizing typical 1-16 MB programmatic payloads in a single allocation.
    private static final long MAX_EXTRAPOLATED_HINT = 16L * 1024 * 1024;
    private static final int MAX_STRUCTURAL_HINT = Integer.MAX_VALUE - 64;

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
     * All interned data for a single field name slot (64 bytes with compact
     * headers on JDK 27). Stores {@code strHash} ({@code key.hashCode()}) inline
     * so {@link #findJsonKeySlot} rejects hash-mismatch misses with zero
     * {@code String} dereferences, and shares a single {@code ,"key":} byte array
     * for both {@code {"key":} and {@code ,"key":} writes (issue #377).
     */
    static final class InternSlot {
        final String key;
        final byte[] keyBytes;
        final int hash;
        final int strHash;
        final long w0;
        final long w1;
        final long wLast;
        final int qlen;
        volatile String jsonKey;
        volatile byte[] commaJsonKeyBytes;

        InternSlot(String key, byte[] keyBytes, int hash, int strHash,
                   long w0, long w1, long wLast, int qlen) {
            this.key = key;
            this.keyBytes = keyBytes;
            this.hash = hash;
            this.strHash = strHash;
            this.w0 = w0;
            this.w1 = w1;
            this.wLast = wLast;
            this.qlen = qlen;
        }
    }

    /** Lazily computed {@code "\"key\":"} form for String/CharOutput serializers. */
    private static String jsonKeyOf(InternSlot slot) {
        String j = slot.jsonKey;
        return j != null ? j : initJsonKey(slot);
    }

    private static String initJsonKey(InternSlot slot) {
        String j = buildJsonKey(slot.key);
        slot.jsonKey = j;
        return j;
    }

    /** Lazily computed UTF-8 bytes of {@code ,"key":} (also serves {@code {"key":} via first-byte overwrite). */
    private static byte[] commaJsonKeyBytesOf(InternSlot slot) {
        byte[] b = slot.commaJsonKeyBytes;
        return b != null ? b : initCommaJsonKeyBytes(slot);
    }

    private static byte[] initCommaJsonKeyBytes(InternSlot slot) {
        byte[] b = buildCommaJsonKeyBytes(slot.key);
        slot.commaJsonKeyBytes = b;
        return b;
    }

    private static byte[] buildCommaJsonKeyBytes(String name) {
        int len = name.length();
        boolean cleanAscii = true;
        for (int i = 0; i < len; i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c >= 0x80 || c == '"' || c == '\\') {
                cleanAscii = false;
                break;
            }
        }
        if (cleanAscii) {
            byte[] b = new byte[len + 4];
            b[0] = ',';
            b[1] = '"';
            for (int i = 0; i < len; i++) {
                b[2 + i] = (byte) name.charAt(i);
            }
            b[len + 2] = '"';
            b[len + 3] = ':';
            return b;
        }
        ByteOutput tmp = new ByteOutput(len * 3 + 8);
        tmp.writeJsonKey(name, ',');
        return tmp.toByteArray();
    }

    private static final InternSlot[] INTERN_SLOTS = new InternSlot[INTERN_TABLE_SIZE];
    // Secondary 2-way set-associative serialization lookup indexed by String.hashCode()
    // (issues #327, #377). 8192 buckets x 2 adjacent ways (64 KB): both ways share a single
    // 64-byte cache line, read hits are store-free, and inline strHash avoids String
    // dereferences on misses.
    private static final int JSON_KEY_BUCKETS = 8192;
    private static final int JSON_KEY_BUCKET_MASK = JSON_KEY_BUCKETS - 1;
    private static final InternSlot[] JSON_KEY_SLOTS = new InternSlot[JSON_KEY_BUCKETS << 1];

    // Per-thread 2-way set-associative L1 intern cache — eliminates cross-thread
    // eviction (issue #55) and wide-schema thrashing (issue #333). 1024 buckets x 2
    // adjacent ways (8 KB per platform thread, skipped on virtual threads): both ways
    // share one 64-byte cache line and read hits are store-free.
    private static final int L1_BUCKETS = 1024;
    private static final int L1_BUCKET_MASK = L1_BUCKETS - 1;
    private static final int L1_SIZE = L1_BUCKETS << 1;
    private static final ThreadLocal<InternSlot[]> INTERN_L1 =
            ThreadLocal.withInitial(() -> new InternSlot[L1_SIZE]);

    private static void storeL1(InternSlot[] l1, int hash, InternSlot slot) {
        int b = (hash & L1_BUCKET_MASK) << 1;
        InternSlot prev = l1[b];
        if (prev != slot) {
            if (prev != null) l1[b + 1] = prev;
            l1[b] = slot;
        }
    }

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
        if (len == 0) return 0L;
        if (start + 8 <= data.length) {
            return SwarUtil.loadLong(data, start) & (-1L >>> (64 - (len << 3)));
        }
        return packShortBytesTail(data, start, len);
    }

    private static long packShortBytesTail(byte[] data, int start, int len) {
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
    /**
     * Runtime-initialized per-process randomized hash seed for duplicate-key
     * open-addressed tables (breaks offline hash-flooding attacks without
     * affecting deterministic compile-time {@link #hashFieldName} constants;
     * avoids {@code SecureRandom} for GraalVM startup).
     *
     * <p>Isolated in its own holder marked {@code --initialize-at-run-time} in
     * {@code jjq-core}'s {@code native-image.properties} (and Quarkus
     * {@code RuntimeInitializedClassBuildItem}) so build-time initialization of
     * {@link JqValues}, {@link TapeParser}, {@link StrictByteValidator}, or
     * {@link JsonChunkReader} never freezes the seed into the image heap.</p>
     */
    static final class DupHashSeed {
        static final long SEED = new java.util.Random().nextLong() | 1L;
        static final int SEED_32 = (int) (SEED ^ (SEED >>> 32));

        private DupHashSeed() {}
    }
    /** Maximum key length (in bytes/chars) eligible for static INTERN_SLOTS caching. */
    private static final int INTERN_MAX_KEY_LEN = 256;

    public static String internFieldName(String name) {
        return internFieldName(name, internL1());
    }

    static String internFieldName(String name, InternSlot[] l1) {
        if (name.length() > INTERN_MAX_KEY_LEN) return name;
        int hash = hashKeyString(name);
        // L1 lookup (platform thread-local, skipped on virtual threads -> L2 directly)
        if (l1 != null) {
            int b = (hash & L1_BUCKET_MASK) << 1;
            InternSlot c0 = l1[b];
            if (c0 != null && name.equals(c0.key)) return c0.key;
            InternSlot c1 = l1[b + 1];
            if (c1 != null && name.equals(c1.key)) return c1.key;
        }
        // L2 lookup (global, atomic snapshots)
        for (int probe = 0; probe < INTERN_MAX_PROBES; probe++) {
            int s = (hash + probe) & INTERN_MASK;
            InternSlot slot = INTERN_SLOTS[s];
            if (slot == null) {
                InternSlot resolved = reuseOrCreateJsonKeySlot(name, hash);
                INTERN_SLOTS[s] = resolved;
                if (l1 != null) storeL1(l1, hash, resolved); // promote to L1
                return resolved.key;
            }
            if (slot.hash == hash && name.equals(slot.key)) {
                if (l1 != null) storeL1(l1, hash, slot); // promote to L1
                return slot.key;
            }
        }
        // All probes occupied — evict first slot
        int s = hash & INTERN_MASK;
        InternSlot resolved = reuseOrCreateJsonKeySlot(name, hash);
        INTERN_SLOTS[s] = resolved;
        if (l1 != null) storeL1(l1, hash, resolved); // promote to L1
        return resolved.key;
    }

    /**
     * Look up {@code name} in the 16K-slot {@link #JSON_KEY_SLOTS} table before
     * creating a fresh {@link InternSlot}, populating {@link #JSON_KEY_SLOTS} on
     * insert. Reuses canonical {@code String} instances and lazily built serialized
     * key bytes when a key was evicted from the smaller 4K {@link #INTERN_SLOTS}.
     */
    private static InternSlot reuseOrCreateJsonKeySlot(String name, int hash) {
        int hc = name.hashCode();
        int b = (mix(hc) & JSON_KEY_BUCKET_MASK) << 1;
        InternSlot s0 = JSON_KEY_SLOTS[b];
        if (s0 == null) {
            InternSlot created = createInternSlot(name, hash, hc);
            JSON_KEY_SLOTS[b] = created;
            return created;
        }
        if (s0.hash == hash && s0.strHash == hc && s0.key.equals(name)) {
            return s0;
        }
        InternSlot s1 = JSON_KEY_SLOTS[b + 1];
        if (s1 == null) {
            InternSlot created = createInternSlot(name, hash, hc);
            JSON_KEY_SLOTS[b + 1] = created;
            return created;
        }
        if (s1.hash == hash && s1.strHash == hc && s1.key.equals(name)) {
            return s1;
        }
        InternSlot created = createInternSlot(name, hash, hc);
        JSON_KEY_SLOTS[b + (hash & 1)] = created;
        return created;
    }

    static boolean hasUnpairedSurrogate(String name) {
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!Character.isSurrogate(c)) continue;
            if (Character.isLowSurrogate(c) || i + 1 == name.length()
                    || !Character.isLowSurrogate(name.charAt(i + 1))) {
                return true;
            }
            i++;
        }
        return false;
    }

    private static InternSlot createInternSlot(String name, int hash, int strHash) {
        byte[] keyBytes = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int qlen = keyBytes.length;
        // An unpaired surrogate encodes as '?': a length no key has keeps byte lookups off this slot.
        int byteLength = hasUnpairedSurrogate(name) ? -1 : qlen;
        if (qlen < 8) {
            return new InternSlot(name, null, hash, strHash, packShortBytes(keyBytes, 0, qlen), 0L, 0L, byteLength);
        }
        long w0 = SwarUtil.loadLong(keyBytes, 0);
        long w1 = qlen > 16 ? SwarUtil.loadLong(keyBytes, 8) : 0L;
        long wLast = SwarUtil.loadLong(keyBytes, qlen - 8);
        return new InternSlot(name, qlen > 24 ? keyBytes : null, hash, strHash, w0, w1, wLast, byteLength);
    }

    private static void storeJsonKeySlot(int strHash, int hash, InternSlot slot) {
        int jb = (mix(strHash) & JSON_KEY_BUCKET_MASK) << 1;
        if (JSON_KEY_SLOTS[jb] == null) {
            JSON_KEY_SLOTS[jb] = slot;
        } else if (JSON_KEY_SLOTS[jb + 1] == null) {
            JSON_KEY_SLOTS[jb + 1] = slot;
        } else {
            JSON_KEY_SLOTS[jb + (hash & 1)] = slot;
        }
    }

    private static InternSlot findJsonKeySlot(String key) {
        int hc = key.hashCode();
        int b = (mix(hc) & JSON_KEY_BUCKET_MASK) << 1;
        InternSlot s0 = JSON_KEY_SLOTS[b];
        if (s0 == null) return null;
        if (s0.key == key) return s0;
        InternSlot s1 = JSON_KEY_SLOTS[b + 1];
        if (s1 != null && s1.key == key) return s1;
        // Inline strHash filter rejects hash-mismatch misses with zero String dereferences;
        // String.equals stays out-of-line so AVX2 equals loops do not bloat the hot caller.
        if (s0.strHash == hc || (s1 != null && s1.strHash == hc)) {
            return findJsonKeySlotEquals(key, hc, s0, s1);
        }
        return null;
    }

    private static InternSlot findJsonKeySlotEquals(String key, int hc, InternSlot s0, InternSlot s1) {
        if (s0.strHash == hc && s0.key.equals(key)) return s0;
        if (s1 != null && s1.strHash == hc && s1.key.equals(key)) return s1;
        return null;
    }

    /**
     * Fallback for the public {@link #internedJsonKey(String)} API: if an interned
     * key is still live in {@link #INTERN_L1} or {@link #INTERN_SLOTS} after being
     * evicted from {@link #JSON_KEY_SLOTS} by a 3-way bucket collision, recover it
     * and refresh {@link #JSON_KEY_SLOTS}. Internal serializers call
     * {@link #findJsonKeySlot(String)} directly so misses fall back immediately to
     * direct escaping without probing {@link #INTERN_SLOTS}.
     */
    private static InternSlot findJsonKeySlotInIntern(String key) {
        if (key.length() > INTERN_MAX_KEY_LEN) return null;
        int hash = hashKeyString(key);
        InternSlot[] l1 = internL1();
        if (l1 != null) {
            int l1b = (hash & L1_BUCKET_MASK) << 1;
            InternSlot c0 = l1[l1b];
            if (c0 != null && (c0.key == key || c0.key.equals(key))) {
                storeJsonKeySlot(c0.strHash, hash, c0);
                return c0;
            }
            InternSlot c1 = l1[l1b + 1];
            if (c1 != null && (c1.key == key || c1.key.equals(key))) {
                storeJsonKeySlot(c1.strHash, hash, c1);
                return c1;
            }
        }
        for (int probe = 0; probe < INTERN_MAX_PROBES; probe++) {
            int s = (hash + probe) & INTERN_MASK;
            InternSlot slot = INTERN_SLOTS[s];
            if (slot == null) break;
            if (slot.hash == hash && (slot.key == key || slot.key.equals(key))) {
                if (l1 != null) storeL1(l1, hash, slot);
                storeJsonKeySlot(slot.strHash, hash, slot);
                return slot;
            }
        }
        return null;
    }

    /**
     * Look up the pre-computed JSON key form for a field name in the intern cache.
     * Returns {@code "\"key\":"} if the key is cached, or {@code null} if it is
     * not interned or was evicted by a hash collision.
     *
     * <p>Checks identity ({@code ==}) first for interned keys from
     * {@link #internFieldName} or the parsers, falling back to content equality
     * ({@code equals}) so non-interned copies still hit cached entries without
     * mutating the intern table.</p>
     *
     * @param key the field name to look up
     * @return the pre-computed {@code "\"key\":"} string, or {@code null} on miss
     */
    public static String internedJsonKey(String key) {
        InternSlot slot = findJsonKeySlot(key);
        if (slot == null) {
            slot = findJsonKeySlotInIntern(key);
        }
        return slot != null ? jsonKeyOf(slot) : null;
    }

    /**
     * Fast-path lookup of the pre-computed {@code "\"key\":"} form backed solely by
     * {@link #JSON_KEY_SLOTS} (no {@link #INTERN_SLOTS} probe on miss). Used by
     * internal String/char serializers that immediately fall back to direct escaping.
     */
    static String internedJsonKeyFast(String key) {
        InternSlot slot = findJsonKeySlot(key);
        return slot != null ? jsonKeyOf(slot) : null;
    }

    /**
     * Look up the pre-computed JSON key form ({@code "key":}) as UTF-8 bytes.
     * Derived from the shared {@code ,"key":} array on demand; internal hot paths
     * use {@link #internedCommaJsonKeyBytes} + {@link ByteOutput#writeOpenCommaKey}.
     */
    static byte[] internedJsonKeyBytes(String key) {
        byte[] comma = internedCommaJsonKeyBytes(key);
        return comma != null ? java.util.Arrays.copyOfRange(comma, 1, comma.length) : null;
    }

    /**
     * Look up the pre-computed comma-prefixed JSON key form ({@code ,"key":}) as
     * UTF-8 bytes for a cached field name. Returns null on miss.
     */
    static byte[] internedCommaJsonKeyBytes(String key) {
        InternSlot slot = findJsonKeySlot(key);
        return slot != null ? commaJsonKeyBytesOf(slot) : null;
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

    private static final HybridPool<StringBuilder> SERIALIZER_BUFFER = new HybridPool<>(
            () -> new StringBuilder(SERIALIZE_BUFFER_INIT),
            sb -> sb.capacity() <= SERIALIZE_BUFFER_MAX_RETAINED);

    private static final HybridPool<ByteOutput> BYTE_SERIALIZER_BUFFER = new HybridPool<>(
            () -> new ByteOutput(SERIALIZE_BUFFER_INIT),
            // poolCompatible() must be part of the check: an exact-size
            // buffer that spilled and was discarded without a rawBytes()
            // merge holds a multi-MB parked overflowHead behind a small
            // spill buffer, which passes the length check alone — and its
            // park-on-grow behavior would silently truncate the direct
            // buf/pos release paths once pooled.
            out -> out.buf.length <= SERIALIZE_BUFFER_MAX_RETAINED && out.poolCompatible());

    /** Returns the per-thread L1 intern cache on platform threads, or null on virtual threads. */
    static InternSlot[] internL1() {
        return Thread.currentThread().isVirtual() ? null : INTERN_L1.get();
    }

    // Only the uncommon number fallback uses this buffer. Bound retention so
    // one unusually long literal does not enlarge every subsequent parse.
    private static final int MAX_NUMBER_BUFFER_CHARS = 4096;
    static final long NUMBER_EXP_SATURATION = 1L << 40;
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
     * Append a double using Java's standard decimal spelling (preserving
     * {@code .0} on whole numbers for JSON-B parity); non-finite values render
     * as {@code null}.
     *
     * @param sb    the target StringBuilder
     * @param value the double to write
     */
    public static void appendJavaDouble(StringBuilder sb, double value) {
        if (!Double.isFinite(value)) {
            sb.append("null");
        } else {
            sb.append(value);
        }
    }

    /**
     * Append a float using JSON-B's decimal spelling (preserving {@code .0} on
     * whole numbers); non-finite values render as {@code null}.
     *
     * @param sb    the target StringBuilder
     * @param value the float to write
     */
    public static void appendJavaFloat(StringBuilder sb, float value) {
        if (!Float.isFinite(value)) {
            sb.append("null");
        } else {
            float abs = Math.abs(value);
            if (value == 0f || (abs >= 1e-3f && abs < 1e7f)) {
                sb.append(value);
            } else {
                sb.append(new java.math.BigDecimal(Float.toString(value)).toString());
            }
        }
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
     * Append a JSON-quoted, escaped string to a {@link ByteOutput} buffer.
     * Null renders as the JSON literal {@code null} (unquoted).
     *
     * @param out the target byte buffer
     * @param value the string to write (may be null)
     */
    public static void appendJsonString(ByteOutput out, String value) {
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
    public static void appendJsonString(ByteOutput out, Character value) {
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
    public static void appendJsonDouble(ByteOutput out, double value) {
        out.writeDouble(value);
    }

    /**
     * Append a boxed {@link Double} as JSON bytes, rendering null as the
     * JSON literal {@code null}.
     *
     * @param out the target byte buffer
     * @param value the double to write (may be null)
     */
    public static void appendJsonDouble(ByteOutput out, Double value) {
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
    public static void appendJsonDouble(ByteOutput out, float value) {
        out.writeDouble((double) value);
    }

    /**
     * Append a boxed {@link Float} as JSON bytes, rendering null as the
     * JSON literal {@code null}.
     *
     * @param out the target byte buffer
     * @param value the float to write (may be null)
     */
    public static void appendJsonDouble(ByteOutput out, Float value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        out.writeDouble((double) value);
    }

    /**
     * Append a {@link java.math.BigDecimal} as JSON bytes.
     * Null renders as the JSON literal {@code null}. Non-null values use
     * {@link JqNumber} formatting, matching tree serialization exactly without
     * intermediate {@link JqNumber} or {@link String} allocation (issue #351).
     *
     * @param out the target byte buffer
     * @param value the decimal to write (may be null)
     */
    public static void appendJsonDecimal(ByteOutput out, java.math.BigDecimal value) {
        out.writeBigDecimal(value);
    }

    /**
     * Append a {@link java.math.BigDecimal} as JSON bytes preserving its scale
     * (matching {@link java.math.BigDecimal#toString()} for JSON-B parity).
     * Null renders as the JSON literal {@code null}.
     *
     * @param out the target byte buffer
     * @param value the decimal to write (may be null)
     */
    public static void appendJavaDecimal(ByteOutput out, java.math.BigDecimal value) {
        out.writeJavaBigDecimal(value);
    }

    /**
     * Append a {@link java.math.BigInteger} as JSON bytes directly without
     * intermediate {@link String} or {@link JqNumber} allocation (issue #351).
     * Null renders as the JSON literal {@code null}.
     *
     * @param out the target byte buffer
     * @param value the integer to write (may be null)
     */
    public static void appendJsonBigInteger(ByteOutput out, java.math.BigInteger value) {
        out.writeBigInteger(value);
    }

    /**
     * Append a boxed {@link Integer} as JSON bytes, rendering null as the
     * JSON literal {@code null}.
     *
     * @param out the target byte buffer
     * @param value the integer to write (may be null)
     */
    public static void appendJsonLong(ByteOutput out, Integer value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        out.writeInt(value);
    }

    /**
     * Append a boxed {@link Long} as JSON bytes, rendering null as the
     * JSON literal {@code null}.
     *
     * @param out the target byte buffer
     * @param value the long to write (may be null)
     */
    public static void appendJsonLong(ByteOutput out, Long value) {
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
    public static void appendJsonLong(ByteOutput out, Short value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        out.writeInt(value);
    }

    /**
     * Append a boxed {@link Byte} as JSON bytes, rendering null as the
     * JSON literal {@code null}.
     *
     * @param out the target byte buffer
     * @param value the byte to write (may be null)
     */
    public static void appendJsonLong(ByteOutput out, Byte value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        out.writeInt(value);
    }

    /**
     * Append a boxed {@link Boolean} as JSON bytes, rendering null as the
     * JSON literal {@code null}.
     *
     * @param out the target byte buffer
     * @param value the boolean to write (may be null)
     */
    public static void appendJsonBoolean(ByteOutput out, Boolean value) {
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
    public static void appendJqValue(ByteOutput out, JqValue value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        value.appendToBytes(out);
    }

    /**
     * Take a pooled byte buffer for JSON serialization, exclusive to the
     * caller until it is handed, once, to {@link #releaseByteBuffer(ByteOutput)},
     * {@link #writeByteBuffer(ByteOutput, java.io.OutputStream)} or
     * {@link #discardByteBuffer(ByteOutput)}.
     *
     * @return a reset ByteOutput ready for use
     */
    public static ByteOutput acquireByteBuffer() {
        ByteOutput out = BYTE_SERIALIZER_BUFFER.acquireExclusive();
        out.resetPooled(SERIALIZE_BUFFER_INIT);
        return out;
    }

    /**
     * Acquire a byte buffer for serializing a value with a known size
     * estimate (issue #272): pooled and pre-sized when the estimate fits
     * the retention cap (one capacity reservation instead of the
     * {@code 8K -> 16K -> ...} doubling chain), or an exact-size unpooled
     * buffer when the estimate exceeds the cap — where a pooled buffer
     * would grow past retention and be discarded on release, re-paying
     * the full growth chain on every request.
     *
     * <p>Both variants are safe with every release path. The pooled
     * variant re-enters the pool when within retention; the exact-size
     * variant never enters it — if its output expands past the
     * reservation, {@code grow} parks the primary array in an overflow
     * head, which {@link #releaseByteBuffer(ByteOutput)} merges,
     * {@link #writeByteBuffer(ByteOutput, java.io.OutputStream)} drains
     * head-then-tail, and {@link #discardByteBuffer(ByteOutput)} drops
     * whole (its pool check rejects parked buffers).</p>
     *
     * @param estimatedSize the value's {@link JqValue#estimatedSizeInBytes()}
     *                      (values {@code <= 1} mean unknown and take the
     *                      plain pooled path)
     * @return a reset {@code ByteOutput} with room for the estimate
     */
    public static ByteOutput acquireByteBufferFor(int estimatedSize) {
        if (estimatedSize > SERIALIZE_BUFFER_MAX_RETAINED) {
            return ByteOutput.forExactSize(withSerializeHeadroom(estimatedSize));
        }
        ByteOutput out = acquireByteBuffer();
        if (estimatedSize > SERIALIZE_BUFFER_INIT) {
            // reserveReset (not ensureCapacity): an exact-size replacement
            // on the just-reset buffer never doubles a smaller retained
            // buffer past the retention cap and copies no dead bytes.
            out.reserveReset(byteBufferCapacity(estimatedSize));
        }
        return out;
    }

    // CharOutput overloads for generated direct-to-char writers.

    /**
     * Append a JSON-quoted, escaped string to a {@link CharOutput} buffer.
     * Null renders as the JSON literal {@code null} (unquoted).
     *
     * @param out   the target char buffer
     * @param value the string to write (may be null)
     */
    public static void appendJsonString(CharOutput out, String value) {
        out.appendJsonString(value);
    }

    /**
     * Append a boxed {@link Character} as a JSON-quoted, escaped single-char string.
     * Null renders as the JSON literal {@code null}.
     *
     * @param out   the target char buffer
     * @param value the character to write (may be null)
     */
    public static void appendJsonString(CharOutput out, Character value) {
        out.appendJsonString(value == null ? null : String.valueOf((char) value));
    }

    /** Append a primitive {@code double} as JSON into a {@link CharOutput} buffer. */
    public static void appendJsonDouble(CharOutput out, double value) {
        out.appendDouble(value);
    }

    /** Append a primitive {@code float} as JSON into a {@link CharOutput} buffer. */
    public static void appendJsonDouble(CharOutput out, float value) {
        out.appendDouble(value);
    }

    /** Append a boxed {@link Double} as JSON into a {@link CharOutput} buffer, or {@code null}. */
    public static void appendJsonDouble(CharOutput out, Double value) {
        if (value == null) out.append("null");
        else out.appendDouble(value);
    }

    /** Append a boxed {@link Float} as JSON into a {@link CharOutput} buffer, or {@code null}. */
    public static void appendJsonDouble(CharOutput out, Float value) {
        if (value == null) out.append("null");
        else out.appendDouble(value);
    }

    /** Append a {@link java.math.BigDecimal} as JSON using {@link JqNumber} formatting, or {@code null}. */
    public static void appendJsonDecimal(CharOutput out, java.math.BigDecimal value) {
        if (value == null) out.append("null");
        else out.appendValue(JqNumber.of(value));
    }

    /** Append a {@link JqValue} as JSON into a {@link CharOutput} buffer, or {@code null}. */
    public static void appendJqValue(CharOutput out, JqValue value) {
        if (value == null) {
            out.append("null");
            return;
        }
        out.appendValue(value);
    }

    /**
     * Release the thread-local byte buffer, returning its contents as a
     * freshly allocated array (safe ownership transfer — the thread-local
     * buffer is never aliased to the caller). Buffers whose output spilled
     * past an exact-size reservation (issue #272) merge their parked
     * overflow head here.
     *
     * @param out the buffer previously obtained from {@link #acquireByteBuffer()}
     * @return the serialized JSON bytes
     */
    public static byte[] releaseByteBuffer(ByteOutput out) {
        try {
            if (out.isParked()) {
                // toByteArray() assembles head + tail into a fresh array
                // (never aliases the buffer, unlike the rawBytes() merge).
                return out.toByteArray();
            }
            return java.util.Arrays.copyOf(out.buf, out.pos);
        } finally {
            BYTE_SERIALIZER_BUFFER.releaseExclusive(out);
        }
    }

    /**
     * Write the contents of a byte buffer to an OutputStream without copying,
     * then return the buffer to the pool (applying the retention cap),
     * also when the write fails. Buffers whose output spilled past an
     * exact-size reservation (issue #272) drain their parked overflow head
     * first, with no merge copy.
     *
     * @param out the buffer previously obtained from {@link #acquireByteBuffer()}
     * @param os the target stream
     * @throws java.io.IOException if the stream write fails
     */
    public static void writeByteBuffer(ByteOutput out, java.io.OutputStream os) throws java.io.IOException {
        try {
            if (out.isParked()) {
                out.writeParkedTo(os);
            } else {
                os.write(out.buf, 0, out.pos);
            }
        } finally {
            BYTE_SERIALIZER_BUFFER.releaseExclusive(out);
        }
    }

    /**
     * Return the byte buffer to the pool without writing anything, applying
     * the same retention cap as {@link #writeByteBuffer(ByteOutput, java.io.OutputStream)}.
     *
     * @param out the buffer previously obtained from {@link #acquireByteBuffer()}
     */
    public static void discardByteBuffer(ByteOutput out) {
        BYTE_SERIALIZER_BUFFER.releaseExclusive(out);
    }

    /**
     * Take a pooled StringBuilder for JSON serialization, exclusive to the
     * caller until it is handed, once, to {@link #releaseSerializerBuffer(StringBuilder)}
     * or {@link #discardSerializerBuffer(StringBuilder)}.
     *
     * <p>Used by generated mapping classes and JqMapper for direct-to-JSON
     * serialization without allocating a new StringBuilder per call.</p>
     *
     * @return a reset StringBuilder ready for use
     */
    public static StringBuilder acquireSerializerBuffer() {
        StringBuilder sb = SERIALIZER_BUFFER.acquireExclusive();
        sb.setLength(0);
        return sb;
    }

    /**
     * Release the StringBuilder after use, returning its contents as a String.
     * If the buffer grew beyond the retention limit, it is discarded.
     *
     * @param sb the StringBuilder previously obtained from {@link #acquireSerializerBuffer()}
     * @return the serialized JSON string
     */
    public static String releaseSerializerBuffer(StringBuilder sb) {
        try {
            return sb.toString();
        } finally {
            SERIALIZER_BUFFER.releaseExclusive(sb);
        }
    }

    /**
     * Return the StringBuilder to the pool without extracting a String,
     * applying the same retention cap as {@link #releaseSerializerBuffer(StringBuilder)}.
     *
     * @param sb the StringBuilder previously obtained from {@link #acquireSerializerBuffer()}
     */
    public static void discardSerializerBuffer(StringBuilder sb) {
        SERIALIZER_BUFFER.releaseExclusive(sb);
    }

    /**
     * Add bounded headroom to a pre-sized serialization buffer estimate so
     * near-exact expansions (e.g., canonical number formatting or speculative
     * UTF-8 reservations near the end of output) avoid a 2x buffer doubling.
     *
     * <p>Adds {@code max(64, estimate >>> 8)} (+0.39%, minimum 64 bytes),
     * guarding against {@code int} overflow.</p>
     */
    static int withSerializeHeadroom(int estimate) {
        int slack = Math.max(64, estimate >>> 8);
        int cap = estimate + slack;
        return cap > 0 ? cap : estimate;
    }

    /**
     * Add headroom (+6.25%, min 64 B) to a sampled structural size hint so
     * normal sampling variance, double formatting, and speculative string
     * reservations do not trigger a late 2x doubling (issue #331).
     */
    static int withHintHeadroom(int hint) {
        int slack = Math.max(64, hint >>> 4);
        int cap = hint + slack;
        return cap > 0 ? cap : hint;
    }

    private static int pooledHintCapacity(int hint) {
        int cap = withHintHeadroom(hint);
        return cap > SERIALIZE_BUFFER_MAX_RETAINED ? SERIALIZE_BUFFER_MAX_RETAINED : cap;
    }

    /**
     * O(1) allocation-free structural byte estimate for programmatic containers
     * and non-compact subtrees when {@link JqValue#estimatedSizeInBytes()} is
     * unset ({@code <= 1}). Preserves the public {@code estimatedSizeInBytes()}
     * contract while giving internal serialization paths a pre-sizing target
     * (issue #331).
     */
    static int structuralSizeHint(JqValue value) {
        if (!(value instanceof JqArray || value instanceof JqObject)) {
            return 1;
        }
        long est = estimateBytes(value, 3);
        if (est <= 1L) return 1;
        return est > MAX_STRUCTURAL_HINT ? MAX_STRUCTURAL_HINT : (int) est;
    }

    static long estimateBytes(JqValue v, int depth) {
        if (v instanceof JqString s) return s.estimatedSerializedBytes();
        if (v instanceof JqNumber n) return n.estimatedSerializedBytes();
        if (v instanceof JqBoolean b) return b.booleanValue() ? 4L : 5L;
        if (v instanceof JqNull) return 4L;
        if (v instanceof JqArray a) return a.estimateSerializedBytes(depth);
        if (v instanceof JqObject o) return o.estimateSerializedBytes(depth);
        return 1L;
    }

    static long medianOf3(long a, long b, long c) {
        return Math.max(Math.min(a, b), Math.min(Math.max(a, b), c));
    }

    /** Allocation-free 6-compare median of 5 values (exact for all permutations and ties). */
    static long medianOf5(long a, long b, long c, long d, long e) {
        long t;
        if (a > b) { t = a; a = b; b = t; }
        if (c > d) { t = c; c = d; d = t; }
        if (a > c) {
            t = a; a = c; c = t;
            t = b; b = d; d = t;
        }
        // `a` is <= {b, c, d} so it is rank 1 or 2; discard it and take the 2nd smallest of {e, b, c, d}.
        a = e;
        if (a > b) { t = a; a = b; b = t; }
        return a < c ? Math.min(b, c) : Math.min(a, d);
    }

    static long capExtrapolated(int remaining, long perElem, long minPerElem) {
        long floor = remaining * minPerElem;
        long limit = Math.max(floor, MAX_EXTRAPOLATED_HINT);
        if (perElem <= 0L) return floor;
        if (perElem > limit / remaining) return limit;
        return remaining * perElem;
    }

    /**
     * Capacity for pooled {@link StringBuilder} serialization. When
     * {@code estimate <= SERIALIZE_BUFFER_MAX_RETAINED}, headroom is clamped at
     * {@code SERIALIZE_BUFFER_MAX_RETAINED} so exact-1 MB documents stay retained
     * in {@link #SERIALIZER_BUFFER} rather than being evicted on every call.
     */
    private static int stringBuilderCapacity(int estimate) {
        int cap = withSerializeHeadroom(estimate);
        if (estimate <= SERIALIZE_BUFFER_MAX_RETAINED && cap > SERIALIZE_BUFFER_MAX_RETAINED) {
            return SERIALIZE_BUFFER_MAX_RETAINED;
        }
        return cap;
    }

    /**
     * Capacity for pooled {@link ByteOutput} serialization (issue #272):
     * headroom clamped at {@code SERIALIZE_BUFFER_MAX_RETAINED} (mirroring
     * {@link #stringBuilderCapacity}) so estimates just under the cap stay
     * retained in {@link #BYTE_SERIALIZER_BUFFER} rather than being evicted
     * on every call. Callers guarantee {@code estimate <= SERIALIZE_BUFFER_MAX_RETAINED}.
     */
    private static int byteBufferCapacity(int estimate) {
        int cap = withSerializeHeadroom(estimate);
        return cap > SERIALIZE_BUFFER_MAX_RETAINED ? SERIALIZE_BUFFER_MAX_RETAINED : cap;
    }

    /**
     * Serialize a JqValue to a JSON string using a pooled StringBuilder.
     * On platform threads the buffer is thread-local; on virtual threads it
     * is borrowed from a bounded striped lock-free pool.
     */
    public static String serialize(JqValue value) {
        if (value instanceof JqObject obj) {
            JqDocument doc = obj.compactTapeDoc();
            if (doc != null) {
                String compact = doc.serializeCompactToString(obj.compactTapeIdx());
                if (compact != null) return compact;
            }
        } else if (value instanceof JqArray arr) {
            JqDocument doc = arr.compactTapeDoc();
            if (doc != null) {
                String compact = doc.serializeCompactToString(arr.compactTapeIdx());
                if (compact != null) return compact;
            }
        }
        int estimate = value.estimatedSizeInBytes();
        if (estimate > SERIALIZE_BUFFER_MAX_RETAINED) {
            // Exceeds pool retention cap — allocate directly with headroom rather than
            // growing the thread's pooled StringBuilder and discarding it on release.
            StringBuilder sb = new StringBuilder(withSerializeHeadroom(estimate));
            value.appendTo(sb);
            return sb.toString();
        }
        int hint = estimate > 1 ? 0 : structuralSizeHint(value);
        if (hint > SERIALIZE_BUFFER_MAX_RETAINED) {
            StringBuilder sb = new StringBuilder(withHintHeadroom(hint));
            value.appendTo(sb);
            return sb.toString();
        }
        StringBuilder sb = SERIALIZER_BUFFER.acquireExclusive();
        try {
            sb.setLength(0);
            if (estimate > 1) {
                int cap = stringBuilderCapacity(estimate);
                if (cap > sb.capacity()) {
                    sb.ensureCapacity(cap);
                }
            } else if (hint > SERIALIZE_BUFFER_INIT) {
                int cap = pooledHintCapacity(hint);
                if (cap > sb.capacity()) {
                    sb.ensureCapacity(cap);
                }
            }
            value.appendTo(sb);
            return sb.toString();
        } finally {
            SERIALIZER_BUFFER.releaseExclusive(sb);
        }
    }

    /**
     * Serialize a JqValue directly to a {@link Writer} via a pooled segmented
     * {@link CharOutput}, writing {@code char[]} chunks without constructing an
     * intermediate {@link String}. Never closes or flushes the caller's writer.
     *
     * @param value  the value to serialize
     * @param writer the destination writer
     * @throws IOException if writing fails
     */
    public static void serializeTo(JqValue value, Writer writer) throws IOException {
        java.util.Objects.requireNonNull(value, "value");
        java.util.Objects.requireNonNull(writer, "writer");
        try (CharOutput out = CharOutput.acquire()) {
            out.appendValue(value);
            out.writeTo(writer);
        }
    }

    /**
     * Serialize a JqValue directly to an OutputStream as UTF-8 bytes.
     * Uses the direct byte serialization path — no intermediate String or StringBuilder.
     * Deferred-bytes string values are copied as raw bytes (zero encoding overhead).
     */
    public static void serializeTo(JqValue value, OutputStream out) throws IOException {
        if (value instanceof JqObject obj) {
            JqDocument doc = obj.compactTapeDoc();
            if (doc != null && doc.writeCompactTo(obj.compactTapeIdx(), out)) return;
        } else if (value instanceof JqArray arr) {
            JqDocument doc = arr.compactTapeDoc();
            if (doc != null && doc.writeCompactTo(arr.compactTapeIdx(), out)) return;
        }
        int estimate = value.estimatedSizeInBytes();
        byte[] target = null;
        int reserveCap = 0;
        if (estimate > 1) {
            if (estimate > SERIALIZE_BUFFER_MAX_RETAINED) {
                target = new byte[withSerializeHeadroom(estimate)];
            } else if (estimate > SERIALIZE_BUFFER_INIT) {
                reserveCap = byteBufferCapacity(estimate);
            }
        } else {
            int hint = structuralSizeHint(value);
            if (hint > SERIALIZE_BUFFER_MAX_RETAINED) {
                target = new byte[withHintHeadroom(hint)];
            } else if (hint > SERIALIZE_BUFFER_INIT) {
                reserveCap = pooledHintCapacity(hint);
            }
        }
        ByteOutput buf = BYTE_SERIALIZER_BUFFER.acquireExclusive();
        byte[] saved = null;
        try {
            if (target != null) {
                saved = buf.swapBuffer(target);
            } else {
                buf.resetPooled(SERIALIZE_BUFFER_INIT);
                if (reserveCap > 0) {
                    buf.reserveReset(reserveCap);
                }
            }
            value.appendToBytes(buf);
            out.write(buf.buf, 0, buf.pos);
        } finally {
            if (saved != null) {
                buf.restoreBuffer(saved);
            } else if (buf.buf.length > SERIALIZE_BUFFER_MAX_RETAINED) {
                buf.detachBuffer();
            }
            BYTE_SERIALIZER_BUFFER.releaseExclusive(buf);
        }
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
        if (value instanceof JqObject obj) {
            JqDocument doc = obj.compactTapeDoc();
            if (doc != null) {
                byte[] compact = doc.serializeCompactToBytes(obj.compactTapeIdx());
                if (compact != null) return compact;
            }
        } else if (value instanceof JqArray arr) {
            JqDocument doc = arr.compactTapeDoc();
            if (doc != null) {
                byte[] compact = doc.serializeCompactToBytes(arr.compactTapeIdx());
                if (compact != null) return compact;
            }
        }
        int estimate = value.estimatedSizeInBytes();
        if (estimate > 1) {
            // Known size — allocate exact buffer so exact-fit inputs return
            // zero-copy, while borrowing the pooled ByteOutput's warm charScratch.
            // If output expands slightly or a speculative write reservation
            // overshoots, parkOnFirstGrow parks the primary buffer and spills
            // the tail into a small buffer instead of doubling 2x.
            byte[] target = new byte[estimate];
            ByteOutput out = BYTE_SERIALIZER_BUFFER.acquireExclusive();
            byte[] saved = out.swapBufferExact(target);
            try {
                value.appendToBytes(out);
                return out.toByteArray();
            } finally {
                out.restoreBuffer(saved);
                BYTE_SERIALIZER_BUFFER.releaseExclusive(out);
            }
        }
        int hint = structuralSizeHint(value);
        if (hint > SERIALIZE_BUFFER_MAX_RETAINED) {
            // Exceeds pool retention cap — pre-size a transient buffer while
            // reusing the pooled ByteOutput's warm charScratch.
            byte[] target = new byte[withHintHeadroom(hint)];
            ByteOutput out = BYTE_SERIALIZER_BUFFER.acquireExclusive();
            byte[] saved = out.swapBuffer(target);
            try {
                value.appendToBytes(out);
                return out.pos == out.buf.length ? out.buf : java.util.Arrays.copyOf(out.buf, out.pos);
            } finally {
                out.restoreBuffer(saved);
                BYTE_SERIALIZER_BUFFER.releaseExclusive(out);
            }
        }
        // Unknown size — use pooled buffer with defensive copy
        ByteOutput out = BYTE_SERIALIZER_BUFFER.acquireExclusive();
        try {
            out.resetPooled(SERIALIZE_BUFFER_INIT);
            if (hint > SERIALIZE_BUFFER_INIT) {
                out.reserveReset(pooledHintCapacity(hint));
            }
            value.appendToBytes(out);
            if (out.buf.length > SERIALIZE_BUFFER_MAX_RETAINED) {
                byte[] result = out.pos == out.buf.length ? out.buf : java.util.Arrays.copyOf(out.buf, out.pos);
                out.detachBuffer();
                return result;
            }
            return java.util.Arrays.copyOf(out.buf, out.pos);
        } finally {
            BYTE_SERIALIZER_BUFFER.releaseExclusive(out);
        }
    }

    /**
     * Result of serializing a JqValue to bytes without a final array copy.
     * The {@code data} array may be larger than {@code length} and may alias
     * an immutable backing {@link JqDocument} buffer when zero-copy applies —
     * callers MUST treat {@code data} as read-only and only read bytes
     * {@code data[0..length-1]}.
     *
     * <p>Use this to avoid the defensive copy that {@link #serializeToBytes(JqValue)}
     * performs for exact-size trimming. Designed for JDBC {@code setBinaryStream}
     * and streaming I/O where the caller can provide an offset+length.</p>
     *
     * @param data   read-only byte array containing the serialized JSON (may be oversized)
     * @param length the number of valid bytes in {@code data}
     */
    public record SerializedBytes(byte[] data, int length) {}

    /**
     * Serialize a JqValue to a byte buffer without final array copy.
     * Returns a {@link SerializedBytes} containing the raw buffer and valid length.
     *
     * <p>For untouched compact tape-backed root containers starting at offset 0,
     * returns a zero-copy view of the underlying {@link JqDocument} buffer in O(1)
     * without allocating or walking the tape. For values with known size
     * ({@link JqValue#estimatedSizeInBytes()} > 1), allocates a pre-sized buffer
     * with modest headroom to avoid 2x doubling on near-exact expansions. For
     * programmatic containers above {@code 8 KB} or outputs that grow past the
     * pool retention cap ({@code 1 MB}), hands off the backing buffer directly
     * without a final {@code Arrays.copyOf} while keeping the pooled
     * {@link ByteOutput} scratches warm.</p>
     *
     * @param value the JqValue to serialize
     * @return read-only buffer and length — the buffer may be larger than length
     */
    public static SerializedBytes serializeToByteOutput(JqValue value) {
        if (value instanceof JqObject obj) {
            JqDocument doc = obj.compactTapeDoc();
            if (doc != null) {
                SerializedBytes compact = doc.serializeCompactToByteOutput(obj.compactTapeIdx());
                if (compact != null) return compact;
            }
        } else if (value instanceof JqArray arr) {
            JqDocument doc = arr.compactTapeDoc();
            if (doc != null) {
                SerializedBytes compact = doc.serializeCompactToByteOutput(arr.compactTapeIdx());
                if (compact != null) return compact;
            }
        }
        int estimate = value.estimatedSizeInBytes();
        if (estimate > 1) {
            // Known size — allocate buffer with headroom while reusing the pooled
            // ByteOutput's warm charScratch so every parsed-document serialization
            // avoids allocating and zeroing a throwaway 16 KB char[8192].
            byte[] target = new byte[withSerializeHeadroom(estimate)];
            ByteOutput out = BYTE_SERIALIZER_BUFFER.acquireExclusive();
            byte[] saved = out.swapBuffer(target);
            try {
                value.appendToBytes(out);
                return new SerializedBytes(out.buf, out.pos);
            } finally {
                out.restoreBuffer(saved);
                BYTE_SERIALIZER_BUFFER.releaseExclusive(out);
            }
        }
        int hint = structuralSizeHint(value);
        if (hint > SERIALIZE_BUFFER_INIT) {
            // Programmatic container above the default 8 KB pooled size (issue #331):
            // swap in a pre-sized caller-owned array so we reuse the pooled ByteOutput's
            // warm charScratch, skip repeated doublings and the final
            // Arrays.copyOf, and keep the thread's small pooled buffer intact.
            byte[] target = new byte[withHintHeadroom(hint)];
            ByteOutput out = BYTE_SERIALIZER_BUFFER.acquireExclusive();
            byte[] saved = out.swapBuffer(target);
            try {
                value.appendToBytes(out);
                return new SerializedBytes(out.buf, out.pos);
            } finally {
                out.restoreBuffer(saved);
                BYTE_SERIALIZER_BUFFER.releaseExclusive(out);
            }
        }
        // Small unknown-size values (or opaque lazy wrappers): use pooled buffer.
        // If output unexpectedly grows past the retention cap, hand off out.buf
        // zero-copy instead of copying and discarding it on release.
        ByteOutput out = BYTE_SERIALIZER_BUFFER.acquireExclusive();
        try {
            out.resetPooled(SERIALIZE_BUFFER_INIT);
            value.appendToBytes(out);
            if (!out.poolCompatible() || out.buf.length > SERIALIZE_BUFFER_MAX_RETAINED) {
                byte[] data = out.buf;
                int len = out.pos;
                out.detachBuffer();
                return new SerializedBytes(data, len);
            }
            byte[] copy = java.util.Arrays.copyOf(out.buf, out.pos);
            return new SerializedBytes(copy, copy.length);
        } finally {
            BYTE_SERIALIZER_BUFFER.releaseExclusive(out);
        }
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
        StringBuilder sb = SERIALIZER_BUFFER.acquireExclusive();
        try {
            sb.setLength(0);
            appendPretty(value, sb, 0, options);
            return sb.toString();
        } finally {
            SERIALIZER_BUFFER.releaseExclusive(sb);
        }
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
        // Always delegates to the byte path: measured faster for all
        // input sizes (the Latin1 getBytes copy is one arraycopy, and
        // SWAR scanning wins back far more than it costs).
        return parse(json.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Strict parse: requires the entire string to be a single valid JSON value.
     * Unlike {@link #parse(String)}, rejects trailing commas, missing values,
     * truncated input, non-canonical numbers (leading zeros, dangling
     * fraction/exponent parts), unknown literals ({@code NaN},
     * {@code Infinity}), invalid string escapes, and duplicate object keys,
     * with line/column positions. Used by fromjson; suitable for API responses
     * and files that must fail loudly instead of reading as partial values.
     * Empty input yields {@link JqNull#NULL}, matching {@code parse}.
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
     * {@link #parseStrict(String)} (1000 levels, BOMs stripped, NULs
     * allowed); narrowing any of them only rejects more input, never less.
     *
     * @param json    the JSON string to parse
     * @param options the strict-parse options (non-null)
     * @return the parsed value ({@link JqNull#NULL} for empty input)
     * @throws IllegalArgumentException with line/column position on malformed
     *         input or policy violation
     * Every malformed document surfaces exclusively as
     * {@code IllegalArgumentException} (positions included) — adapters map
     * invalid input by catch-umbrella instead of matching messages.
     */
    private static final long QMARK_PATTERN = 0x3F3F_3F3F_3F3F_3F3FL;
    private static final long PRINTABLE_LOW = 0x2020_2020_2020_2020L;
    private static final long PRINTABLE_HIGH = 0x8080_8080_8080_8080L;

    public static JqValue parseStrict(String json, ParseOptions options) {
        java.util.Objects.requireNonNull(json, "json");
        java.util.Objects.requireNonNull(options, "options");
        long maxRec = options.maxRecordSize();
        if (maxRec >= 0 && json.length() > maxRec) {
            throw recordSizeStreamError(maxRec);
        }
        byte[] bytes = encodeStrictUtf8(json, options);
        checkRecordSize(bytes, 0, bytes.length, options);
        return parseStrictBytes(bytes, 0, bytes.length, json, options, null);
    }

    /**
     * Encode a Java {@code String} to UTF-8 while enforcing {@link ParseOptions.LoneSurrogatePolicy}
     * and {@link ParseOptions.NulPolicy} without a scalar {@code charAt} pass over the input.
     *
     * <p>{@code String.getBytes(UTF_8)} maps every unpaired UTF-16 surrogate to {@code 0x3F}
     * ({@code '?'}) and never emits {@code 0x3F} for any other non-ASCII sequence, so
     * {@code count('?' in bytes) == count('?' in json) + count(unpaired surrogates)}. A single
     * 32-byte SWAR scan of {@code bytes} proves zero unpaired surrogates when no {@code '?'}
     * byte appears (or when the {@code '?'} counts match via the intrinsic {@code String.indexOf}),
     * touching {@link #findFirstUnpairedSurrogate} only when an unpaired surrogate is actually
     * present.</p>
     */
    private static byte[] encodeStrictUtf8(String json, ParseOptions options) {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        int qCount = countQuestionMarksSwar(bytes);
        if (qCount > 0 && qCount != countQuestionMarks(json)) {
            bytes = handleUnpairedSurrogates(json, options);
        }
        if (options.nulPolicy() == ParseOptions.NulPolicy.REJECT) {
            int nul = json.indexOf('\0');
            if (nul >= 0) {
                throw nulCharError(json, nul);
            }
        }
        return bytes;
    }

    private static byte[] handleUnpairedSurrogates(String json, ParseOptions options) {
        int badSurr = findFirstUnpairedSurrogate(json);
        if (badSurr >= 0) {
            if (options.loneSurrogatePolicy() == ParseOptions.LoneSurrogatePolicy.REJECT) {
                throw unpairedSurrogateCharError(json, badSurr);
            }
            return replaceUnpairedSurrogates(json, badSurr).getBytes(StandardCharsets.UTF_8);
        }
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private static int countQuestionMarksSwar(byte[] d) {
        return countQuestionMarksSwar(d, 0, d.length);
    }

    private static int countQuestionMarksSwar(byte[] d, int from, int end) {
        int i = from;
        int qCount = 0;
        if (end - i >= 32) {
            java.util.Objects.checkFromToIndex(i, end, d.length);
            int lim32 = end - 32;
            while (i <= lim32) {
                long m0 = SwarUtil.applyPattern(SwarUtil.loadLong(d, i), QMARK_PATTERN);
                long m1 = SwarUtil.applyPattern(SwarUtil.loadLong(d, i + 8), QMARK_PATTERN);
                long m2 = SwarUtil.applyPattern(SwarUtil.loadLong(d, i + 16), QMARK_PATTERN);
                long m3 = SwarUtil.applyPattern(SwarUtil.loadLong(d, i + 24), QMARK_PATTERN);
                if ((m0 | m1 | m2 | m3) != 0) {
                    qCount += Long.bitCount(m0) + Long.bitCount(m1)
                            + Long.bitCount(m2) + Long.bitCount(m3);
                }
                i += 32;
            }
        }
        while (i + 8 <= end) {
            long m = SwarUtil.applyPattern(SwarUtil.loadLong(d, i), QMARK_PATTERN);
            if (m != 0) qCount += Long.bitCount(m);
            i += 8;
        }
        while (i < end) {
            if (d[i] == '?') qCount++;
            i++;
        }
        return qCount;
    }

    /**
     * Single 32-byte SWAR pass over UTF-8 bytes encoded from a {@code String}:
     * counts {@code '?'} ({@code 0x3F}) bytes for unpaired-surrogate detection and
     * simultaneously proves whether the JSON-whitespace-trimmed interior is pure
     * printable ASCII ({@code 0x20..0x7F}), letting {@link TapeParser#parseStrictValidated}
     * skip redundant UTF-8 validation. Once a non-printable byte is seen, drops the
     * printable arithmetic for the remainder of the buffer.
     * Returns {@code ((long) qCount << 1) | (printable ? 1L : 0L)}.
     */
    private static long scanQmarkAndPrintableSwar(byte[] d) {
        int s = 0;
        int e = d.length;
        while (s < e) {
            byte b = d[s];
            if (b != ' ' && b != '\n' && b != '\r' && b != '\t') break;
            s++;
        }
        while (e > s) {
            byte b = d[e - 1];
            if (b != ' ' && b != '\n' && b != '\r' && b != '\t') break;
            e--;
        }
        int i = s;
        int qCount = 0;
        if (e - i >= 32) {
            java.util.Objects.checkFromToIndex(s, e, d.length);
            int lim32 = e - 32;
            while (i <= lim32) {
                long w0 = SwarUtil.loadLong(d, i);
                long w1 = SwarUtil.loadLong(d, i + 8);
                long w2 = SwarUtil.loadLong(d, i + 16);
                long w3 = SwarUtil.loadLong(d, i + 24);
                long nonP = ((w0 | (w0 - PRINTABLE_LOW)) | (w1 | (w1 - PRINTABLE_LOW)))
                          | ((w2 | (w2 - PRINTABLE_LOW)) | (w3 | (w3 - PRINTABLE_LOW)));
                if ((nonP & PRINTABLE_HIGH) != 0) {
                    return (long) (qCount + countQuestionMarksSwar(d, i, e)) << 1;
                }
                long m0 = SwarUtil.applyPattern(w0, QMARK_PATTERN);
                long m1 = SwarUtil.applyPattern(w1, QMARK_PATTERN);
                long m2 = SwarUtil.applyPattern(w2, QMARK_PATTERN);
                long m3 = SwarUtil.applyPattern(w3, QMARK_PATTERN);
                if ((m0 | m1 | m2 | m3) != 0) {
                    qCount += Long.bitCount(m0) + Long.bitCount(m1)
                            + Long.bitCount(m2) + Long.bitCount(m3);
                }
                i += 32;
            }
        }
        while (i + 8 <= e) {
            long w = SwarUtil.loadLong(d, i);
            if (((w | (w - PRINTABLE_LOW)) & PRINTABLE_HIGH) != 0) {
                return (long) (qCount + countQuestionMarksSwar(d, i, e)) << 1;
            }
            long m = SwarUtil.applyPattern(w, QMARK_PATTERN);
            if (m != 0) qCount += Long.bitCount(m);
            i += 8;
        }
        boolean printable = true;
        while (i < e) {
            byte b = d[i];
            if (b < 0x20) printable = false;
            if (b == '?') qCount++;
            i++;
        }
        return ((long) qCount << 1) | (printable ? 1L : 0L);
    }

    private static int countQuestionMarks(String s) {
        int count = 0;
        int p = s.indexOf('?');
        while (p >= 0) {
            count++;
            p = s.indexOf('?', p + 1);
        }
        return count;
    }

    private static int findFirstUnpairedSurrogate(String s) {
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c >= 0xD800 && c <= 0xDFFF) {
                if (c >= 0xDC00 || i + 1 >= len || !Character.isLowSurrogate(s.charAt(i + 1))) {
                    return i;
                }
                i++;
            }
        }
        return -1;
    }

    private static String replaceUnpairedSurrogates(String s, int firstBad) {
        int len = s.length();
        StringBuilder sb = new StringBuilder(len);
        sb.append(s, 0, firstBad);
        for (int i = firstBad; i < len; i++) {
            char c = s.charAt(i);
            if (c >= 0xD800 && c <= 0xDFFF) {
                if (c < 0xDC00 && i + 1 < len && Character.isLowSurrogate(s.charAt(i + 1))) {
                    sb.append(c).append(s.charAt(i + 1));
                    i++;
                } else {
                    sb.append('\uFFFD');
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * Strict parse of a UTF-8 JSON document: requires the entire input to be
     * a single valid JSON value, with no leniency for trailing commas,
     * missing values, truncated input, non-canonical numbers, unknown
     * literals, or invalid string escapes. See {@link #parseStrict(String)}.
     * Malformed UTF-8 is rejected (unlike {@link #parse(byte[])}, which
     * replaces). The returned tree may retain references to {@code bytes}
     * through deferred strings until materialized; callers reusing or pooling
     * the array must not mutate it until after the parsed value is consumed.
     *
     * @param bytes the UTF-8 JSON document
     * @return the parsed value ({@link JqNull#NULL} for empty input)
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
     * Defaults match {@link #parseStrict(byte[])} (1000 levels, BOMs
     * stripped, NULs allowed); narrowing any of them only rejects more
     * input, never less. The returned tree may retain references to
     * {@code bytes} through deferred strings; callers reusing or pooling the
     * array must not mutate it until after the parsed value is consumed.
     *
     * @param bytes   the UTF-8 JSON document
     * @param options the strict-parse options (non-null)
     * @return the parsed value ({@link JqNull#NULL} for empty input)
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
     * Strict-parse a region of a UTF-8 byte array with default options.
     *
     * @param bytes  the UTF-8 JSON byte array
     * @param offset start offset (inclusive)
     * @param length byte length
     * @return the parsed value ({@link JqNull#NULL} for empty input)
     * @throws IllegalArgumentException on malformed input
     */
    public static JqValue parseStrict(byte[] bytes, int offset, int length) {
        return parseStrict(bytes, offset, length, ParseOptions.defaults());
    }

    /**
     * Strict-parse a region of a UTF-8 byte array. Same grammar, options,
     * and upfront checks as {@link #parseStrict(byte[], ParseOptions)} —
     * UTF-8 validity and the raw-NUL policy — with positions reported
     * relative to the region. The returned tree may retain references to
     * {@code bytes} through deferred strings; callers reusing or pooling the
     * array must not mutate it until after the parsed value is consumed.
     */
    public static JqValue parseStrict(byte[] bytes, int offset, int length, ParseOptions options) {
        java.util.Objects.requireNonNull(bytes, "bytes");
        java.util.Objects.requireNonNull(options, "options");
        java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
        checkRecordSize(bytes, offset, length, options);
        validateStrictInput(bytes, offset, length, options);
        return parseStrictBytes(bytes, offset, length, null, options, null);
    }

    /**
     * Strict parse of a UTF-8 JSON document from an {@link InputStream} with
     * default options. Does not close {@code in}.
     *
     * @param in the stream to read UTF-8 JSON from
     * @return the parsed value ({@link JqNull#NULL} for empty input)
     * @throws IOException              if reading from the stream fails
     * @throws IllegalArgumentException on malformed JSON or invalid UTF-8
     */
    public static JqValue parseStrict(InputStream in) throws IOException {
        return parseStrict(in, ParseOptions.defaults());
    }

    /**
     * Strict parse of a UTF-8 JSON document from an {@link InputStream} with
     * explicit options. Does not close {@code in}.
     *
     * @param in      the stream to read UTF-8 JSON from
     * @param options the strict-parse options (non-null)
     * @return the parsed value ({@link JqNull#NULL} for empty input)
     * @throws IOException              if reading from the stream fails
     * @throws IllegalArgumentException on malformed JSON, invalid UTF-8, or policy violation
     */
    public static JqValue parseStrict(InputStream in, ParseOptions options) throws IOException {
        java.util.Objects.requireNonNull(in, "in");
        java.util.Objects.requireNonNull(options, "options");
        byte[] bytes = readBoundedStream(in, options.maxRecordSize());
        return parseStrict(bytes, options);
    }

    /**
     * Strict parse of UTF-8 JSON from a {@link ByteBuffer} with default options.
     * Reads from {@code buf.position()} to {@code buf.limit()} and advances the
     * buffer position to its limit. Copies into an owned array so reusing or
     * compacting {@code buf} never corrupts deferred strings.
     *
     * @param buf buffer containing UTF-8 JSON bytes
     * @return the parsed value ({@link JqNull#NULL} for empty buffer)
     * @throws IllegalArgumentException on malformed JSON, invalid UTF-8, or policy violation
     */
    public static JqValue parseStrict(ByteBuffer buf) {
        return parseStrict(buf, ParseOptions.defaults());
    }

    /**
     * Strict parse of UTF-8 JSON from a {@link ByteBuffer} with explicit options.
     * Reads from {@code buf.position()} to {@code buf.limit()} and advances the
     * buffer position to its limit (enforcing {@link ParseOptions#maxRecordSize()}
     * before copying).
     *
     * @param buf     buffer containing UTF-8 JSON bytes
     * @param options the strict-parse options (non-null)
     * @return the parsed value ({@link JqNull#NULL} for empty buffer)
     * @throws IllegalArgumentException on malformed JSON, invalid UTF-8, or policy violation
     */
    public static JqValue parseStrict(ByteBuffer buf, ParseOptions options) {
        java.util.Objects.requireNonNull(options, "options");
        byte[] bytes = readByteBuffer(buf, options.maxRecordSize());
        return parseStrict(bytes, options);
    }

    private static byte[] readByteBuffer(ByteBuffer buf, long maxRecordSize) {
        java.util.Objects.requireNonNull(buf, "buf");
        int rem = buf.remaining();
        if (maxRecordSize >= 0 && rem > maxRecordSize) {
            throw recordSizeStreamError(maxRecordSize);
        }
        byte[] bytes = new byte[rem];
        buf.get(bytes);
        return bytes;
    }

    /**
     * Validate UTF-8 and (when configured) reject raw NUL bytes in a single
     * pass, preserving UTF-8-before-NUL error precedence.
     */
    static void validateStrictInput(byte[] bytes, int offset, int length, ParseOptions options) {
        if (options.nulPolicy() == ParseOptions.NulPolicy.REJECT) {
            int res = Utf8.validateNoNul(bytes, offset, length);
            if (res == -1) return;
            if (res >= 0) throw utf8Error(bytes, offset, offset + length, res);
            throw JsonDiagnostics.error(bytes, offset, offset + length, -res - 2,
                    "NUL byte rejected", "no raw NUL character");
        }
        int bad = Utf8.validate(bytes, offset, length);
        if (bad >= 0) throw utf8Error(bytes, offset, offset + length, bad);
    }

    /**
     * Like {@link #validateStrictInput}, and returns {@code true} when the
     * JSON-whitespace-trimmed interior was simultaneously proven pure printable
     * ASCII ({@code 0x20..0x7F}) in the same SWAR pass (#344).
     */
    static boolean validateStrictInputCheckPrintable(byte[] bytes, int offset, int length,
                                                     ParseOptions options) {
        if (options.nulPolicy() == ParseOptions.NulPolicy.REJECT) {
            int res = Utf8.validateNoNulCheckPrintable(bytes, offset, length);
            if (res == Utf8.VALID_PRINTABLE_ASCII) return true;
            if (res == -1) return false;
            if (res >= 0) throw utf8Error(bytes, offset, offset + length, res);
            throw JsonDiagnostics.error(bytes, offset, offset + length, -res - 2,
                    "NUL byte rejected", "no raw NUL character");
        }
        int res = Utf8.validateCheckPrintable(bytes, offset, length);
        if (res == Utf8.VALID_PRINTABLE_ASCII) return true;
        if (res >= 0) throw utf8Error(bytes, offset, offset + length, res);
        return false;
    }

    /**
     * Strict parse of a UTF-8 JSON byte array with a caller-compiled key
     * schema: keys matching the schema by bytes reuse its canonical
     * instances with no hash computation and no table probes; any
     * mismatch falls back to the full interning path per key, and
     * duplicate detection runs unchanged. A null schema behaves exactly
     * like {@link #parseStrict(byte[], ParseOptions)}. The returned tree may
     * retain references to {@code bytes} through deferred strings; callers
     * reusing or pooling the array must not mutate it until after the parsed
     * value is consumed.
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
        java.util.Objects.requireNonNull(bytes, "bytes");
        java.util.Objects.requireNonNull(options, "options");
        checkRecordSize(bytes, 0, bytes.length, options);
        validateStrictInput(bytes, 0, bytes.length, options);
        return parseStrictBytes(bytes, 0, bytes.length, null, options, schema);
    }

    /** Malformed-UTF-8 error with line/column for a byte offset (cold path). */
    static IllegalArgumentException utf8Error(byte[] bytes, int base, int end, int badOffset) {
        return JsonDiagnostics.error(bytes, base, end, badOffset, "Invalid UTF-8", "valid UTF-8");
    }

    /** Append ` at line L, column C` for a byte offset into a helper buffer. */
    static void appendPosition(StringBuilder sb, byte[] data, int base, int pos) {
        JsonDiagnostics.appendPosition(sb, data, base, data.length, pos);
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
                throw JsonDiagnostics.error(bytes, docStart, end, offset,
                        "Byte-order mark (BOM) rejected", null);
            }
            offset += 3;
            while (offset < end && isWsByte(bytes[offset])) offset++;
        }
        if (offset >= end) return JqNull.NULL;
        var reader = new JsonByteReader(bytes, offset, end);
        reader.strict = true;
        reader.base = docStart;
        reader.maxDepth = options.maxDepth();
        reader.maxNumberLength = options.maxNumberLength();
        reader.maxNumberScale = options.maxNumberScale();
        reader.maxStringLength = options.maxStringLength();
        reader.maxKeyLength = options.maxKeyLength();
        reader.setDuplicatePolicy(options.duplicatePolicy());
        reader.loneReplace = options.loneSurrogatePolicy() == ParseOptions.LoneSurrogatePolicy.REPLACE;
        if (schema != null && schema.maxKeyByteLength <= options.maxKeyLength()) {
            reader.schema = schema;
            reader.previousShape = schema.shape;
        }
        JqValue result = parseValueBytes(reader, 0);
        reader.skipWs();
        if (reader.pos < reader.end) {
            throw JsonDiagnostics.error(bytes, docStart, end, reader.pos,
                    "Unexpected trailing content after JSON value", "end of input");
        }
        setSourceLength(result, length);
        return result;
    }

    /**
     * Build a strict-mode parse error with line/column position and expected /
     * offending token diagnostics (cold path only; throwing already allocates).
     */
    private static IllegalArgumentException strictError(JsonByteReader r, String msg) {
        return JsonDiagnostics.error(r.data, r.base, r.end, r.pos, msg);
    }

    private static IllegalArgumentException strictError(JsonByteReader r, String msg, String expected) {
        return JsonDiagnostics.error(r.data, r.base, r.end, r.pos, msg, expected);
    }

    private static IllegalArgumentException readerError(JsonByteReader r, String msg) {
        return JsonDiagnostics.error(r.data, r.base, r.end, r.pos, msg);
    }

    /** Append ` at line L, column C` for a byte offset (cold error paths only). */
    private static void appendPosition(StringBuilder sb, JsonByteReader r, int pos) {
        JsonDiagnostics.appendPosition(sb, r.data, r.base, r.end, pos);
    }

    static IllegalArgumentException singleQuoteError(JsonByteReader r) {
        return JsonDiagnostics.error(r.data, r.base, r.end, r.pos,
                "Single-quoted strings are not valid JSON; use double quotes", "'\"'");
    }

    static IllegalArgumentException singleQuoteError(byte[] data, int base, int end, int pos) {
        return JsonDiagnostics.error(data, base, end, pos,
                "Single-quoted strings are not valid JSON; use double quotes", "'\"'");
    }

    /** Structured NUL-character parse error for String entry points (cold path). */
    private static JsonParseException nulCharError(String text, int index) {
        return stringCharError(text, index, "NUL character rejected",
                "no raw NUL character", "0x00");
    }

    /** Structured unpaired-UTF-16-surrogate parse error for String entry points (cold path). */
    private static JsonParseException unpairedSurrogateCharError(String text, int index) {
        return stringCharError(text, index, "Unpaired surrogate character",
                "valid UTF-16", String.format("U+%04X", (int) text.charAt(index)));
    }

    private static JsonParseException stringCharError(String text, int index,
                                                      String reason, String expected, String found) {
        int line = 1;
        int column = 1;
        int stop = Math.min(index, text.length());
        for (int i = 0; i < stop; ) {
            char c = text.charAt(i);
            if (c == '\n') {
                line++;
                column = 1;
                i++;
            } else if (c == '\r') {
                line++;
                column = 1;
                i++;
                if (i < stop && text.charAt(i) == '\n') i++;
            } else {
                int cp = text.codePointAt(i);
                i += Character.charCount(cp);
                column++;
            }
        }
        String msg = reason + " at line " + line + ", column " + column
                + ": expected " + expected + " but found " + found;
        return new JsonParseException(msg, line, column, -1L, reason, expected, null);
    }

    /** Duplicate-key error naming the key and its position (strict mode). */
    private static IllegalArgumentException duplicateKeyError(JsonByteReader r, String key, int keyStart) {
        return JsonDiagnostics.error(r.data, r.base, r.end, keyStart,
                JsonDiagnostics.formatDuplicateKey(key), null);
    }

    /** Require an exact literal at the reader position (strict mode). */
    private static void expectTrue(JsonByteReader r) {
        int p = r.pos;
        if (p + 4 <= r.end && SwarUtil.loadInt(r.data, p) == SwarUtil.TRUE_INT) {
            r.pos = p + 4;
            return;
        }
        throw strictError(r, "Invalid literal", "'true'");
    }

    private static void expectFalse(JsonByteReader r) {
        int p = r.pos;
        // Caller already verified r.data[p] == 'f'; match "alse" in one int load.
        if (p + 5 <= r.end && SwarUtil.loadInt(r.data, p + 1) == SwarUtil.ALSE_INT) {
            r.pos = p + 5;
            return;
        }
        throw strictError(r, "Invalid literal", "'false'");
    }

    private static void expectNull(JsonByteReader r) {
        int p = r.pos;
        if (p + 4 <= r.end && SwarUtil.loadInt(r.data, p) == SwarUtil.NULL_INT) {
            r.pos = p + 4;
            return;
        }
        throw strictError(r, "Invalid literal", "'null'");
    }

    /**
     * Validate one escape sequence with the reader positioned at the escape
     * character (backslash already consumed). Advances past the sequence,
     * mirroring the lenient path's landing positions on valid input.
     */
    private static void validateEscapeBytes(JsonByteReader r) {
        if (r.pos >= r.end) throw strictError(r, "Unterminated escape sequence");
        int e = r.data[r.pos] & 0xFF;
        // Simple escapes: validate only. The caller advances past the escape
        // character with its shared increment (mirrors the lenient landing).
        int escapePos = r.pos;
        switch (e) {
            case '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> { }
            case 'u' -> {
                int hexStart = escapePos + 1;
                if (hexStart + 4 > r.end) {
                    throw JsonDiagnostics.error(r.data, r.base, r.end, r.end,
                            "Invalid \\u escape sequence");
                }
                int unit = HexNibbles.hex4(r.data, hexStart);
                if (unit < 0) {
                    int badHex = HexNibbles.firstBadHex(r.data, hexStart, hexStart + 4);
                    throw JsonDiagnostics.error(r.data, r.base, r.end, badHex,
                            "Invalid \\u escape sequence");
                }
                if (unit >= 0xD800 && unit <= 0xDBFF) {
                    // High surrogate: the low half must follow immediately
                    // (a missing follower is unpaired just as surely as a
                    // truncated document is). It is consumed inline, so a
                    // low escape standing alone below is by definition
                    // unpaired — no cross-call state.
                    int lowBackslash = hexStart + 4;
                    if (lowBackslash + 2 > r.end
                            || (r.data[lowBackslash] & 0xFF) != '\\'
                            || (r.data[lowBackslash + 1] & 0xFF) != 'u') {
                        if (r.loneReplace) {
                            r.pos = hexStart + 3;
                            break; // decode as U+FFFD later
                        }
                        throw JsonDiagnostics.error(r.data, r.base, r.end, escapePos,
                                "Unpaired surrogate escape");
                    }
                    int lowHexStart = lowBackslash + 2;
                    if (lowHexStart + 4 > r.end) {
                        throw JsonDiagnostics.error(r.data, r.base, r.end, r.end,
                                "Invalid \\u escape sequence");
                    }
                    int low = HexNibbles.hex4(r.data, lowHexStart);
                    if (low < 0) {
                        int badLow = HexNibbles.firstBadHex(r.data, lowHexStart, lowHexStart + 4);
                        throw JsonDiagnostics.error(r.data, r.base, r.end, badLow,
                                "Invalid \\u escape sequence");
                    }
                    if (low < 0xDC00 || low > 0xDFFF) {
                        if (r.loneReplace) {
                            r.pos = hexStart + 3;
                            break; // not a pair; decode as U+FFFD later
                        }
                        throw JsonDiagnostics.error(r.data, r.base, r.end, escapePos,
                                "Unpaired surrogate escape");
                    }
                    r.pos = lowHexStart + 3;
                } else if (unit >= 0xDC00 && unit <= 0xDFFF) {
                    if (!r.loneReplace) {
                        throw JsonDiagnostics.error(r.data, r.base, r.end, escapePos,
                                "Unpaired surrogate escape");
                    }
                    r.pos = hexStart + 3;
                } else {
                    r.pos = hexStart + 3;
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
        java.util.Objects.requireNonNull(json, "json");
        return parseAll(json.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Strictly parse a stream of whitespace-separated or concatenated JSON values
     * (NDJSON / JSON stream) from a {@link String} using {@link ParseOptions#defaults()}.
     */
    public static List<JqValue> parseAllStrict(String json) {
        return parseAllStrict(json, ParseOptions.defaults());
    }

    /**
     * Strictly parse a stream of whitespace-separated or concatenated JSON values
     * (NDJSON / JSON stream) from a {@link String} with explicit {@link ParseOptions}.
     * Leading BOM policy applies once at input start; mid-stream BOMs are rejected.
     * {@link ParseOptions#maxRecordSize()} applies to each individual record.
     */
    public static List<JqValue> parseAllStrict(String json, ParseOptions options) {
        java.util.Objects.requireNonNull(json, "json");
        java.util.Objects.requireNonNull(options, "options");
        byte[] bytes = encodeStrictUtf8(json, options);
        return parseAllStrictValidated(bytes, 0, bytes.length, options);
    }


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
        1_000_000_000_000_000L, 10_000_000_000_000_000L,
        100_000_000_000_000_000L, 1_000_000_000_000_000_000L
    };

    // ========================================================================
    //  byte[]-based parser (mirrors the String-based parser above)
    //  In valid UTF-8, bytes 0x22 (") and 0x5C (\) only appear as single-byte
    //  characters -- continuation bytes are 0x80-0xBF. So scanning raw bytes
    //  for quote and backslash is safe.
    // ========================================================================

    /** Mutable parser state for byte[]-based parsing. */
    /**
     * Word-level hash over a byte range: the name hash shared by
     * {@link JqCursor#fieldIndexHashed} and {@link JqCursor#fieldIndexTable}.
     * Pure function of the bytes, so build time (reader constructors) and
     * request time (cursor SWAR scan, which uses the same word hash) agree
     * by construction — pinned by the cursor differential test.
     *
     * @param d     source bytes
     * @param start inclusive start
     * @param end   exclusive end
     * @return the 32-bit hash
     */
    public static int hashFieldName(byte[] d, int start, int end) {
        int len = end - start;
        if (len < 8) {
            return hashFieldShort(packShortBytes(d, start, len), len);
        }
        long w0 = SwarUtil.loadLong(d, start);
        long wLast = SwarUtil.loadLong(d, end - 8);
        long w1 = len > 16 ? SwarUtil.loadLong(d, start + 8) : 0L;
        return hashKeyWords(w0, w1, wLast, len);
    }

    /**
     * Single-multiply hash for {@code < 8}-byte keys (byte 7 is always 0,
     * so every byte 0..6 avalanches into bits 0..31 after {@code h ^ (h >>> 32)}
     * and {@link #mix(int)}).
     */
    private static int hashFieldShort(long w0, int keyLen) {
        long h = (w0 * 0x9E3779B97F4A7C15L) ^ (keyLen * 0x9E3779B1L);
        return (int) (h ^ (h >>> 32));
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
        return strictCursor(bytes, ParseOptions.defaults());
    }

    /**
     * Open a strict token cursor with explicit strict-parse options.
     *
     * @param bytes   the JSON document (buffered by the caller; not retained)
     * @param options the strict-parse options (non-null)
     * @return a cursor positioned before the document
     */
    public static JqCursor strictCursor(byte[] bytes, ParseOptions options) {
        java.util.Objects.requireNonNull(bytes, "bytes");
        java.util.Objects.requireNonNull(options, "options");
        return new JqCursor(bytes, 0, bytes.length, options);
    }

    /**
     * Open a strict token cursor over a byte slice (issue #270): the document
     * occupies {@code bytes[offset, offset + length)}. Identical grammar and
     * options handling to {@link #strictCursor(byte[], ParseOptions)}; error
     * positions are relative to the slice start, matching
     * {@link #parseStrict(byte[], int, int, ParseOptions)}.
     *
     * <p>Lets callers decode documents living inside a larger buffer (e.g. a
     * heap-backed Netty {@code ByteBuf}'s array) without copying the slice
     * first — provided the decode never retains the array (generated
     * {@code DirectReader}s materialize every value; tree parses do not and
     * must receive an owned copy).</p>
     *
     * @param bytes  the buffer holding the document
     * @param offset the slice start
     * @param length the slice length
     * @return a cursor positioned before the slice
     */
    public static JqCursor strictCursor(byte[] bytes, int offset, int length) {
        return strictCursor(bytes, offset, length, ParseOptions.defaults());
    }

    /**
     * Open a strict token cursor over a byte slice with explicit options
     * (see {@link #strictCursor(byte[], int, int)}).
     *
     * @param bytes   the buffer holding the document
     * @param offset  the slice start
     * @param length  the slice length
     * @param options the strict-parse options (non-null)
     * @return a cursor positioned before the slice
     */
    public static JqCursor strictCursor(byte[] bytes, int offset, int length, ParseOptions options) {
        java.util.Objects.requireNonNull(bytes, "bytes");
        java.util.Objects.requireNonNull(options, "options");
        java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
        return new JqCursor(bytes, offset, length, options);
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

        /** Return code from {@link #fieldIndexHashed}/{@link #fieldIndexTable} requesting fallback. */
        public static final int FALLBACK_FIELD = -1;
        /**
         * Return code from {@link #fieldIndexHashed}/{@link #fieldIndexTable}
         * when a clean unescaped key did not match any known field. The cursor
         * is positioned right after the closing quote; call
         * {@link #skipUnknownField()} to skip the key's value under
         * {@code IGNORE_UNKNOWN}, or fall back under {@code FAIL_ON_UNKNOWN}.
         */
        public static final int UNKNOWN_FIELD = -2;

        private final JsonByteReader r;
        private final ParseOptions options;
        /** True once a value was read and the next field needs a comma. */
        private boolean commaRequired;
        /** True once an array element was decoded and a separator must follow. */
        private boolean arrayCommaRequired;
        /** True once a missing delimiter poisoned the cursor for fallback. */
        private boolean malformed;
        private int objectDepth;
        private int arrayDepth;
        private long longHolder;
        private int intHolder;
        private boolean boolHolder;
        double doubleHolder;

        /**
         * Expected field position for the positional fast path in
         * {@link #fieldIndexHashed}: the candidate index the next key is
         * likely to match, advanced on each match and reset by
         * {@link #beginObject()}. A hint past the last candidate simply
         * disables the fast path until the next match resets it.
         */
        private int positionalHint;

        private JqCursor(byte[] bytes, ParseOptions options) {
            this(bytes, 0, bytes.length, options);
        }

        private JqCursor(byte[] bytes, int offset, int length, ParseOptions options) {
            checkRecordSize(bytes, offset, length, options);
            validateStrictInput(bytes, offset, length, options);
            this.options = options;
            JsonByteReader reader = new JsonByteReader(bytes, offset, offset + length);
            reader.strict = true;
            reader.base = offset;
            reader.maxDepth = options.maxDepth();
            reader.maxNumberLength = options.maxNumberLength();
            reader.maxNumberScale = options.maxNumberScale();
            reader.maxStringLength = options.maxStringLength();
            reader.maxKeyLength = options.maxKeyLength();
            reader.setDuplicatePolicy(options.duplicatePolicy());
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
            // Start at the reader's position: zero for whole-buffer cursors,
            // the slice start for strictCursor(bytes, offset, length) (#270).
            int docStart = r.pos;
            int p = docStart;
            while (p < e && isWsByte(d[p])) p++;
            if (p >= e) return false;
            if (e - p >= 3 && (d[p] & 0xFF) == 0xEF
                    && (d[p + 1] & 0xFF) == 0xBB && (d[p + 2] & 0xFF) == 0xBF) {
                if (options.bomPolicy() == ParseOptions.BomPolicy.REJECT) {
                    throw JsonDiagnostics.error(d, docStart, e, p,
                            "Byte-order mark (BOM) rejected", null);
                }
                p += 3;
                while (p < e && isWsByte(d[p])) p++;
                if (p >= e) return false;
            }
            r.pos = p;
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
            if (objectDepth + arrayDepth >= r.maxDepth) return false;
            r.pos++;
            arrayCommaRequired = false;
            arrayDepth++;
            return true;
        }

        /**
         * Advance to the next array element: consumes separators and the
         * closing bracket, mirroring {@link #nextField}'s discipline. Only a
         * consumed {@code ]} returns {@code false}. A missing separator or
         * unclosed array poisons the cursor ({@code pos = end}, {@code malformed = true})
         * and returns {@code true} so the caller's immediate value decode
         * fails and falls back (never falsely closing a nested array and never
         * decoding a following token when a comma is missing).
         *
         * @return false when the closing bracket was consumed, true when an
         *         element may follow (the caller's decode confirms or
         *         falls back)
         */
        public boolean nextElement() {
            JsonByteReader r = this.r;
            skipWsCursor(r);
            if (r.pos < r.end && (r.data[r.pos] & 0xFF) == ']') {
                r.pos++;
                if (arrayDepth > 0) arrayDepth--;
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
                    skipWsCursor(r);
                    return true;
                }
                // Missing ',' or ']': poison cursor so the caller's immediate
                // element decode sees EOF and falls back right here — never
                // return false (which would falsely close a nested array such
                // as {"values":[1}) and never leave a value token readable
                // (which would accept [1 2]).
                r.pos = r.end;
                malformed = true;
                return true;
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
            if (objectDepth + arrayDepth >= r.maxDepth) return false;
            r.pos++;
            commaRequired = false;
            positionalHint = 0;
            objectDepth++;
            return true;
        }

        /**
         * Advance to the next field: consumes separators and the closing
         * brace. Only a consumed {@code }} returns {@code false}. A missing
         * separator or unclosed object poisons the cursor ({@code pos = end},
         * {@code malformed = true}) and returns {@code true} so the caller's
         * immediate {@link #fieldIndex}/{@link #readObjectKey} call sees EOF
         * and falls back before exiting the object (preventing premature
         * constructor or required-field checks on malformed nested objects).
         *
         * @return false when the closing brace was consumed, true when a key
         *         may follow (call {@link #fieldIndex} to confirm)
         */
        public boolean nextField() {
            JsonByteReader r = this.r;
            skipWsCursor(r);
            if (r.pos < r.end && (r.data[r.pos] & 0xFF) == '}') {
                r.pos++;
                if (r.unknown != null) {
                    r.unknown.resetDepth(objectDepth, r.data);
                }
                objectDepth--;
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
                    skipWsCursor(r);
                    return true;
                }
                // Missing ',' or '}': poison cursor so the caller's immediate
                // field-key read sees EOF and falls back right here rather than
                // exiting a nested object without consuming '}'.
                r.pos = r.end;
                malformed = true;
                return true;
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
            int p = r.pos;
            int e = r.end;
            byte[] d = r.data;
            if (p >= e || d[p] != '"') return -1;
            int start = p + 1;
            int hint = positionalHint;
            if (hint >= 0 && hint < known.length) {
                byte[] k = known[hint];
                int len = k.length;
                if (start + len < e && d[start + len] == '"'
                        && (r.maxKeyLength < 0 || len <= r.maxKeyLength)
                        && keyEquals(d, start, k, len)) {
                    r.pos = start + len + 1;
                    positionalHint = hint + 1;
                    return hint;
                }
                // Not the hinted key: the document is not in field order
                // here — stop hinting it and take the SWAR scan below.
                positionalHint = -1;
            }
            return fieldIndexHashedSlow(r, d, start, e, known, hashes, objectDepth);
        }

        /** Out-of-order / unknown-key path kept out of line so the hint fast path stays well under FreqInlineSize. */
        private static int fieldIndexHashedSlow(JsonByteReader r, byte[] d, int start, int e,
                byte[][] known, int[] hashes, int objectDepth) {
            UnknownState u = r.unknown;
            if (u != null && u.uLast != null) {
                int matchedEnd = u.tryMatchUnknownExempt(objectDepth, d, start, e, known);
                if (matchedEnd >= 0) {
                    r.pos = matchedEnd;
                    return UNKNOWN_FIELD;
                }
            }
            long packed = scanAndHashKey(d, start, e);
            if (packed < 0) return -1;
            int p = (int) (packed >>> 32);
            int h = (int) packed;
            int len = p - start;
            if (r.maxKeyLength >= 0 && len > r.maxKeyLength) return -1;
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
            if (r.dupPolicy == JsonByteReader.DUP_REJECT) {
                r.recordUnknownSpan(start, len, h, known);
            }
            r.pos = p + 1;
            return UNKNOWN_FIELD;
        }

        /**
         * Hashed key dispatch for WIDE readers (more keys than the
         * processor's {@code KEY_TABLE_ABOVE_KEYS} threshold): identical to
         * {@link #fieldIndexHashed} — same hint block, same SWAR scan, same
         * fallback contract — but the match probes the reader's
         * open-addressing slot table ({@link JqValues#buildKeySlots})
         * instead of scanning every key hash linearly. The two methods must
         * stay in lockstep (hint rules, scan shape, escape fallback); the
         * cursor differential test pins their agreement.
         */
        public int fieldIndexTable(byte[][] known, int[] hashes, int[] slots) {
            commaRequired = true;
            JsonByteReader r = this.r;
            int p = r.pos;
            int e = r.end;
            byte[] d = r.data;
            if (p >= e || d[p] != '"') return -1;
            int start = p + 1;
            int hint = positionalHint;
            if (hint >= 0 && hint < known.length) {
                byte[] k = known[hint];
                int len = k.length;
                if (start + len < e && d[start + len] == '"'
                        && (r.maxKeyLength < 0 || len <= r.maxKeyLength)
                        && keyEquals(d, start, k, len)) {
                    r.pos = start + len + 1;
                    positionalHint = hint + 1;
                    return hint;
                }
                // Not the hinted key: the document is not in field order
                // here — stop hinting it and take the SWAR scan below.
                positionalHint = -1;
            }
            return fieldIndexTableSlow(r, d, start, e, known, hashes, slots, objectDepth);
        }

        /** Out-of-order / unknown-key table probe kept out of line so the hint fast path inlines for wide readers too. */
        private static int fieldIndexTableSlow(JsonByteReader r, byte[] d, int start, int e,
                byte[][] known, int[] hashes, int[] slots, int objectDepth) {
            UnknownState u = r.unknown;
            if (u != null && u.uLast != null) {
                int matchedEnd = u.tryMatchUnknownExempt(objectDepth, d, start, e, known);
                if (matchedEnd >= 0) {
                    r.pos = matchedEnd;
                    return UNKNOWN_FIELD;
                }
            }
            long packed = scanAndHashKey(d, start, e);
            if (packed < 0) return -1;
            int p = (int) (packed >>> 32);
            int h = (int) packed;
            int len = p - start;
            if (r.maxKeyLength >= 0 && len > r.maxKeyLength) return -1;
            // Hash fast-reject before touching key bytes (the intern-table
            // sizing lesson); the load factor leaves an empty slot for
            // unknown keys, so probing terminates without a count bound.
            int mask = slots.length - 1;
            int slot = mix(h) & mask;
            while (true) {
                int idx = slots[slot];
                if (idx == 0) {
                    if (r.dupPolicy == JsonByteReader.DUP_REJECT) {
                        r.recordUnknownSpan(start, len, h, known);
                    }
                    r.pos = p + 1;
                    return UNKNOWN_FIELD;
                }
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
         * Classify the quoted string at the cursor against candidate enum
         * wire spellings (issue #277): the value-token twin of
         * {@link #fieldIndexHashed(byte[][], int[])} with no positional-hint
         * or comma-state interaction — keys arm those, and value readers
         * must not. On a match the cursor advances past the closing quote
         * and the candidate index is returned; {@code -1} falls back for a
         * non-quote token, escaped content, an unterminated string, or no
         * match — the tree path then binds and reports with its exact
         * attribution (escaped spellings decode and bind there).
         *
         * <p>Candidates must be vetted with {@link JqValues#cleanUtf8Key}:
         * the byte scan stops only at the closing quote and a backslash and
         * does not reject unescaped control characters, so a spelling
         * containing them (or an unpaired surrogate, which encodes as
         * U+FFFD) could otherwise match invalid raw-byte input. Non-clean
         * spellings must stay off the candidate table; their escaped forms
         * fall back to the tree path.</p>
         *
         * @param known  candidate spellings as UTF-8 bytes, lookup
         *               precedence order (wire names first)
         * @param hashes {@link #hashFieldName} of each candidate, same order
         * @return the matched candidate index, or -1 to fall back
         */
        public int indexEnumValue(byte[][] known, int[] hashes) {
            JsonByteReader r = this.r;
            int p = r.pos;
            int e = r.end;
            byte[] d = r.data;
            if (p >= e || d[p] != '"') return -1;
            int start = p + 1;
            long packed = scanAndHashKey(d, start, e);
            if (packed < 0) return -1;
            int end = (int) (packed >>> 32);
            int h = (int) packed;
            int len = end - start;
            if (r.maxStringLength >= 0 && len > r.maxStringLength) return -1;
            int n = Math.min(known.length, hashes.length);
            for (int i = 0; i < n; i++) {
                if (hashes[i] != h) continue;
                if (keyEquals(d, start, known[i], len)) {
                    r.pos = end + 1;
                    return i;
                }
            }
            return -1;
        }

        /**
         * SWAR scan for an unescaped key closing quote starting at {@code start}
         * and compute its word-level {@link #hashFieldName} hash. Returns
         * {@code ((long) quotePos << 32) | (hash & 0xFFFFFFFFL)} ({@code >= 0}),
         * or {@code -1L} on escape or EOF.
         *
         * <p>The {@code >= 8}-byte loop and EOF tail stay out of line so short-key
         * callers keep native code well under HotSpot's {@code InlineSmallCode}.</p>
         */
        private static long scanAndHashKey(byte[] d, int start, int e) {
            if (start + 8 <= e) {
                long w0 = SwarUtil.loadLong(d, start);
                long q = w0 ^ SwarUtil.QUOTE_PATTERN;
                long b = w0 ^ SwarUtil.BACKSLASH_PATTERN;
                long quoteHits = (q - 0x0101010101010101L) & ~q;
                long badHits = ((b - 0x0101010101010101L) & ~b)
                        | ((w0 - 0x2020202020202020L) & ~w0);
                long hit = (quoteHits | badHits) & 0x8080808080808080L;
                if (hit != 0L) {
                    long first = hit & -hit;
                    if ((badHits & first) != 0L) return -1L;
                    // first has bit (8*len + 7) set; (first >>> 7) - 1 masks bytes 0..len-1
                    // in parallel with tzcnt (and yields 0L when len == 0).
                    long masked = w0 & ((first >>> 7) - 1L);
                    int len = SwarUtil.getIndex(hit);
                    int h = hashFieldShort(masked, len);
                    return ((long) (start + len) << 32) | (h & 0xFFFFFFFFL);
                }
                return scanAndHashLongKey(d, start, e, w0);
            }
            return scanAndHashKeyTail(d, start, start, e);
        }

        private static long scanAndHashLongKey(byte[] d, int start, int e, long w0) {
            int p = start + 8;
            while (p + 8 <= e) {
                long word = SwarUtil.loadLong(d, p);
                long q = word ^ SwarUtil.QUOTE_PATTERN;
                long b = word ^ SwarUtil.BACKSLASH_PATTERN;
                long quoteHits = (q - 0x0101010101010101L) & ~q;
                long badHits = ((b - 0x0101010101010101L) & ~b)
                        | ((word - 0x2020202020202020L) & ~word);
                long hit = (quoteHits | badHits) & 0x8080808080808080L;
                if (hit != 0L) {
                    if ((badHits & (hit & -hit)) != 0L) return -1L;
                    p += SwarUtil.getIndex(hit);
                    int len = p - start;
                    long wLast = SwarUtil.loadLong(d, p - 8);
                    long w1 = len > 16 ? SwarUtil.loadLong(d, start + 8) : 0L;
                    int h = hashKeyWords(w0, w1, wLast, len);
                    return ((long) p << 32) | (h & 0xFFFFFFFFL);
                }
                p += 8;
            }
            return scanAndHashKeyTail(d, start, p, e);
        }

        private static long scanAndHashKeyTail(byte[] d, int start, int p, int e) {
            while (p < e) {
                byte b = d[p];
                if (b == '"') {
                    int h = hashFieldName(d, start, p);
                    return ((long) p << 32) | (h & 0xFFFFFFFFL);
                }
                if (b == '\\' || (b & 0xFF) < 0x20) return -1L;
                p++;
            }
            return -1L;
        }

        /**
         * Strictly validate and skip the colon and value of an unknown field
         * just reported as {@link #UNKNOWN_FIELD} by {@link #fieldIndexHashed}
         * or {@link #fieldIndexTable}.
         *
         * <p>Under {@link ParseOptions.DuplicatePolicy#REJECT}, tracks unknown
         * keys per object depth (hash-filtered linear up to 32, then seamlessly
         * promoting to a reusable open-addressing hash table with no field or
         * depth cap beyond {@code maxDepth}) so duplicate unknown keys and
         * malformed or duplicate-bearing nested values decline ({@code false})
         * to the full strict parser for exact positioned error reporting.
         * Under {@link ParseOptions.DuplicatePolicy#TRUST_UNIQUE} and
         * {@link ParseOptions.DuplicatePolicy#KEEP_LAST}, skips duplicate-key
         * tracking completely with zero allocation (issue #378 #7).</p>
         *
         * @return {@code true} if the unknown field and its value were
         *         strictly validated and skipped; {@code false} to fall back
         */
        public boolean skipUnknownField() {
            int depth = this.objectDepth;
            if (depth <= 0) return false;
            JsonByteReader r = this.r;
            if (r.dupPolicy == JsonByteReader.DUP_REJECT) {
                UnknownState u = r.unknown;
                if (u == null) return false;
                if (u.lastLen < 0) {
                    u.commitExemptHit(depth);
                } else if (!u.trackUnknown(depth, r.data)) {
                    return false;
                }
            }
            int p = r.pos;
            if (p < r.end && r.data[p] == ':') {
                r.pos = p + 1;
            } else if (!expectColon()) {
                return false;
            }
            return skipStrictValue(depth + arrayDepth);
        }

        private static boolean sameBytes(byte[] d, int a, int b, int len) {
            if (len >= 8) {
                if (SwarUtil.loadLong(d, a) != SwarUtil.loadLong(d, b)) return false;
                if (len <= 16) {
                    return SwarUtil.loadLong(d, a + len - 8) == SwarUtil.loadLong(d, b + len - 8);
                }
                if (SwarUtil.loadLong(d, a + 8) != SwarUtil.loadLong(d, b + 8)) return false;
                if (len <= 24) {
                    return SwarUtil.loadLong(d, a + len - 8) == SwarUtil.loadLong(d, b + len - 8);
                }
                return sameBytesLong(d, a, b, len);
            }
            if (len >= 4) {
                return SwarUtil.loadIntLE(d, a) == SwarUtil.loadIntLE(d, b)
                        && SwarUtil.loadIntLE(d, a + len - 4) == SwarUtil.loadIntLE(d, b + len - 4);
            }
            if (len == 0) return true;
            if (d[a] != d[b]) return false;
            if (len == 1) return true;
            if (d[a + 1] != d[b + 1]) return false;
            return len == 2 || d[a + 2] == d[b + 2];
        }

        private static boolean sameBytesLong(byte[] d, int a, int b, int len) {
            int off = 16;
            int limit = len - 8;
            while (off < limit) {
                if (SwarUtil.loadLong(d, a + off) != SwarUtil.loadLong(d, b + off)) return false;
                off += 8;
            }
            return SwarUtil.loadLong(d, a + limit) == SwarUtil.loadLong(d, b + limit);
        }

        private static boolean sameSpan(byte[] d, long packed, int start, int len) {
            int prevLen = (int) packed;
            if (prevLen != len) return false;
            return sameBytes(d, (int) (packed >>> 32), start, len);
        }

        static final class ExemptShape {
            final byte[][] ownerKnown;
            final long[] keys;
            final int[] hashes;
            final int count;
            final byte firstByte0;
            final ExemptShape parent;
            final int parentPrefixLen;

            ExemptShape(byte[][] ownerKnown, long[] keys, int[] hashes, int count, byte firstByte0,
                    ExemptShape parent, int parentPrefixLen) {
                this.ownerKnown = ownerKnown;
                this.keys = keys;
                this.hashes = hashes;
                this.count = count;
                this.firstByte0 = firstByte0;
                if (parent != null && parent.parent != null && parentPrefixLen <= parent.parentPrefixLen) {
                    this.parent = parent.parent;
                    this.parentPrefixLen = parentPrefixLen;
                } else {
                    this.parent = parent;
                    this.parentPrefixLen = parentPrefixLen;
                }
            }

            static boolean samePrefix(byte[] d, ExemptShape a, ExemptShape b, int len) {
                if (a.parent == b && len <= a.parentPrefixLen) return true;
                if (b.parent == a && len <= b.parentPrefixLen) return true;
                if (a.parent != null && a.parent == b.parent
                        && len <= a.parentPrefixLen && len <= b.parentPrefixLen) {
                    return true;
                }
                long[] ak = a.keys;
                long[] bk = b.keys;
                int[] ah = a.hashes;
                int[] bh = b.hashes;
                for (int i = 0; i < len; i++) {
                    long pa = ak[i];
                    long pb = bk[i];
                    if (pa == pb) continue;
                    if (ah[i] != bh[i]) return false;
                    int la = (int) pa;
                    if (la != (int) pb) return false;
                    if (!sameBytes(d, (int) (pa >>> 32), (int) (pb >>> 32), la)) return false;
                }
                return true;
            }
        }

        static final class UnknownHashTable {
            long[] keys;
            final int[] hashes;
            long[] slots;
            int size;

            UnknownHashTable(int initialCap) {
                int keyCap = Math.max(64, initialCap >>> 1);
                this.keys = new long[keyCap];
                this.hashes = new int[UnknownState.MAX_EXEMPT_KEYS];
                this.slots = new long[initialCap];
            }

            void reset() {
                if (size > 0) {
                    java.util.Arrays.fill(slots, 0L);
                    size = 0;
                }
            }

            void seedFromLinear(long[] linKeys, int[] linHashes, int count) {
                reset();
                ensureKeyCapacity(count + 1);
                ensureSlotCapacity(count + 1);
                long[] k = this.keys;
                int[] hs = this.hashes;
                long[] s = this.slots;
                int mask = s.length - 1;
                for (int j = 0; j < count; j++) {
                    int hj = linHashes[j];
                    k[j] = linKeys[j];
                    if (j < hs.length) hs[j] = hj;
                    insertUnique(s, mask, hj, j + 1);
                }
                this.size = count;
            }

            void seedFromD1(long k0, int h0, long k1, int h1, long[] more, int[] moreH, int moreCount) {
                reset();
                int total = 2 + moreCount;
                ensureKeyCapacity(total + 1);
                ensureSlotCapacity(total + 1);
                long[] k = this.keys;
                int[] hs = this.hashes;
                long[] s = this.slots;
                int mask = s.length - 1;
                k[0] = k0;
                hs[0] = h0;
                insertUnique(s, mask, h0, 1);
                k[1] = k1;
                hs[1] = h1;
                insertUnique(s, mask, h1, 2);
                for (int j = 0; j < moreCount; j++) {
                    int hj = moreH[j];
                    k[j + 2] = more[j];
                    hs[j + 2] = hj;
                    insertUnique(s, mask, hj, j + 3);
                }
                this.size = total;
            }

            private static void insertUnique(long[] s, int mask, int h, int oneBasedIdx) {
                int slot = mix(h) & mask;
                while (s[slot] != 0L) slot = (slot + 1) & mask;
                s[slot] = ((long) h << 32) | oneBasedIdx;
            }

            boolean addUnique(byte[] d, long packed, int start, int len, int h) {
                int sz = this.size;
                if ((sz + 1) * 4 >= slots.length * 3) {
                    rehash(slots.length << 1);
                }
                long[] s = this.slots;
                long[] k = this.keys;
                int mask = s.length - 1;
                int slot = mix(h) & mask;
                while (true) {
                    long entry = s[slot];
                    if (entry == 0L) {
                        if (sz >= k.length) {
                            k = growKeys();
                        }
                        k[sz] = packed;
                        if (sz < UnknownState.MAX_EXEMPT_KEYS) {
                            this.hashes[sz] = h;
                        }
                        s[slot] = ((long) h << 32) | (sz + 1);
                        this.size = sz + 1;
                        return true;
                    }
                    if ((int) (entry >>> 32) == h && sameSpan(d, k[(int) entry - 1], start, len)) {
                        return false;
                    }
                    slot = (slot + 1) & mask;
                }
            }

            private long[] growKeys() {
                long[] nk = java.util.Arrays.copyOf(this.keys, this.keys.length << 1);
                this.keys = nk;
                return nk;
            }

            private void ensureKeyCapacity(int min) {
                if (keys.length < min) {
                    int cap = keys.length;
                    while (cap < min) cap <<= 1;
                    keys = new long[cap];
                }
            }

            private void ensureSlotCapacity(int minEntries) {
                if (minEntries * 4 >= slots.length * 3) {
                    int cap = slots.length;
                    while (minEntries * 4 >= cap * 3) cap <<= 1;
                    slots = new long[cap];
                }
            }

            private void rehash(int newCap) {
                long[] old = this.slots;
                long[] ns = new long[newCap];
                int mask = newCap - 1;
                for (long entry : old) {
                    if (entry != 0L) {
                        int h = (int) (entry >>> 32);
                        int slot = mix(h) & mask;
                        while (ns[slot] != 0L) slot = (slot + 1) & mask;
                        ns[slot] = entry;
                    }
                }
                this.slots = ns;
            }
        }

        static final class UnknownState {
            static final int SKIP_CACHE_MAX_DEPTH = 64;
            static final int MAX_EXEMPT_KEYS = 256;
            private static final int MIN_UNKNOWN_EXEMPT_KEYS = 3;
            private static final int UNKNOWN_EXEMPT_WAYS = 4;
            private static final int SKIP_EXEMPT_WAYS = 8;

            int lastStart;
            int lastLen; // -1 sentinel when fieldIndexHashedSlow/fieldIndexTableSlow hit an ExemptShape
            int lastHash;
            byte[][] lastKnown;
            ExemptShape pendingExempt;

            int d1Count;
            long d1Key0;
            int d1Hash0;
            long d1Key1;
            int d1Hash1;
            byte[][] d1Owner;
            long[] d1More;
            int[] d1MoreHash;
            UnknownHashTable d1Table;

            int[] deepCounts;
            long[][] deepKeys;
            int[][] deepHashes;
            byte[][][] deepOwners;
            UnknownHashTable[] deepTables;

            // Per-objectDepth exempt schema caches for skipUnknownField()
            ExemptShape[] uLast;
            ExemptShape[] uActive;
            int[] uActiveCount;
            ExemptShape[] uDivParent;
            int[] uDivPrefixLen;
            ExemptShape[][] uCache;
            byte[] uCacheNext;

            // Per-depth tracking scratch & exempt schema caches for skipStrictObject()
            long[][] skipKeys;
            int[][] skipHashes;
            UnknownHashTable[] skipTables;
            ExemptShape[] skipLast;
            ExemptShape[][] skipCache;
            byte[] skipCacheNext;

            private int countAt(int depth) {
                if (depth == 1) return d1Count;
                return (deepCounts != null && depth < deepCounts.length) ? deepCounts[depth] : 0;
            }

            /**
             * Fast O(1) prediction for repeated unknown-key sequences inside
             * {@link #fieldIndexHashedSlow}/{@link #fieldIndexTableSlow}. Kept
             * compact (key-0 cache lookup split out of line) so C2 inlines it.
             */
            int tryMatchUnknownExempt(int depth, byte[] d, int start, int e, byte[][] known) {
                ExemptShape[] activeArr = this.uActive;
                if (depth >= activeArr.length) return -1;
                ExemptShape ex = activeArr[depth];
                if (ex == null) {
                    return findUnknownExemptKey0(depth, d, start, e, known);
                }
                int idx = this.uActiveCount[depth];
                if (ex.ownerKnown != known || idx >= ex.count) return -1;
                long span = ex.keys[idx];
                int len = (int) span;
                int q = start + len;
                if (q < e && d[q] == '"' && sameBytes(d, (int) (span >>> 32), start, len)) {
                    this.lastLen = -1;
                    this.pendingExempt = ex;
                    return q + 1;
                }
                return -1;
            }

            private int findUnknownExemptKey0(int depth, byte[] d, int start, int e, byte[][] known) {
                if (countAt(depth) != 0) return -1;
                ExemptShape cand = this.uLast[depth];
                if (cand != null && cand.ownerKnown == known) {
                    long span = cand.keys[0];
                    int len = (int) span;
                    int q = start + len;
                    if (q < e && d[q] == '"' && (len == 0 || d[start] == cand.firstByte0)
                            && sameBytes(d, (int) (span >>> 32), start, len)) {
                        this.lastLen = -1;
                        this.pendingExempt = cand;
                        return q + 1;
                    }
                }
                ExemptShape[] slots = this.uCache[depth];
                if (slots != null) {
                    for (int i = 0; i < UNKNOWN_EXEMPT_WAYS; i++) {
                        ExemptShape s = slots[i];
                        if (s == null || s == cand || s.ownerKnown != known) continue;
                        long span = s.keys[0];
                        int len = (int) span;
                        int q = start + len;
                        if (q < e && d[q] == '"' && (len == 0 || d[start] == s.firstByte0)
                                && sameBytes(d, (int) (span >>> 32), start, len)) {
                            this.lastLen = -1;
                            this.pendingExempt = s;
                            return q + 1;
                        }
                    }
                }
                return -1;
            }

            void commitExemptHit(int depth) {
                ExemptShape ex = this.pendingExempt;
                this.pendingExempt = null;
                this.lastLen = 0;
                if (this.uActive[depth] == null) {
                    this.uActive[depth] = ex;
                    this.uActiveCount[depth] = 1;
                } else {
                    this.uActiveCount[depth]++;
                }
            }

            boolean trackUnknown(int depth, byte[] d) {
                int uStart = this.lastStart;
                int uLen = this.lastLen;
                int uHash = this.lastHash;
                byte[][] owner = this.lastKnown;
                long packed = ((long) uStart << 32) | (uLen & 0xFFFFFFFFL);
                if (this.uActive != null && depth < this.uActive.length && this.uActive[depth] != null) {
                    return divergeUnknown(depth, d, packed, uStart, uLen, uHash, owner);
                }
                if (depth == 1) {
                    return addD1(d, packed, uStart, uLen, uHash, owner);
                }
                return addDeep(depth, d, packed, uStart, uLen, uHash, owner);
            }

            private boolean divergeUnknown(int depth, byte[] d, long packed,
                    int uStart, int uLen, int uHash, byte[][] owner) {
                ExemptShape ex = this.uActive[depth];
                int c = this.uActiveCount[depth];
                ExemptShape[] slots = this.uCache[depth];
                if (slots != null) {
                    for (int i = 0; i < UNKNOWN_EXEMPT_WAYS; i++) {
                        ExemptShape s2 = slots[i];
                        if (s2 != null && s2 != ex && s2.ownerKnown == owner && s2.count > c
                                && s2.hashes[c] == uHash
                                && sameSpan(d, s2.keys[c], uStart, uLen)
                                && ExemptShape.samePrefix(d, ex, s2, c)) {
                            this.uActive[depth] = s2;
                            this.uActiveCount[depth] = c + 1;
                            this.uLast[depth] = s2;
                            return true;
                        }
                    }
                }
                this.uActive[depth] = null;
                this.uActiveCount[depth] = 0;
                this.uDivParent[depth] = ex;
                this.uDivPrefixLen[depth] = c;
                byte[][] mergedOwner = ex.ownerKnown == owner ? owner : null;
                if (depth == 1) {
                    this.d1Owner = mergedOwner;
                    if (c < 32) {
                        this.d1Key0 = ex.keys[0];
                        this.d1Hash0 = ex.hashes[0];
                        if (c >= 2) {
                            this.d1Key1 = ex.keys[1];
                            this.d1Hash1 = ex.hashes[1];
                        }
                        if (c > 2) {
                            if (this.d1More == null) {
                                this.d1More = new long[30];
                                this.d1MoreHash = new int[30];
                            }
                            System.arraycopy(ex.keys, 2, this.d1More, 0, c - 2);
                            System.arraycopy(ex.hashes, 2, this.d1MoreHash, 0, c - 2);
                        }
                        this.d1Count = c;
                        return addD1(d, packed, uStart, uLen, uHash, mergedOwner);
                    }
                    UnknownHashTable t = this.d1Table;
                    if (t == null) {
                        t = new UnknownHashTable(128);
                        this.d1Table = t;
                    }
                    t.seedFromLinear(ex.keys, ex.hashes, c);
                    this.d1Count = c;
                    if (!t.addUnique(d, packed, uStart, uLen, uHash)) {
                        t.reset();
                        this.d1Count = 0;
                        return false;
                    }
                    this.d1Count = c + 1;
                    return true;
                }
                ensureDeepArrays(depth);
                this.deepOwners[depth] = mergedOwner;
                if (c < 32) {
                    long[] seen = this.deepKeys[depth];
                    int[] hashes = this.deepHashes[depth];
                    if (seen == null) {
                        seen = new long[32];
                        hashes = new int[32];
                        this.deepKeys[depth] = seen;
                        this.deepHashes[depth] = hashes;
                    }
                    System.arraycopy(ex.keys, 0, seen, 0, c);
                    System.arraycopy(ex.hashes, 0, hashes, 0, c);
                    this.deepCounts[depth] = c;
                    return addDeep(depth, d, packed, uStart, uLen, uHash, mergedOwner);
                }
                UnknownHashTable t = deepTableAt(depth);
                t.seedFromLinear(ex.keys, ex.hashes, c);
                this.deepCounts[depth] = c;
                if (!t.addUnique(d, packed, uStart, uLen, uHash)) {
                    t.reset();
                    this.deepCounts[depth] = 0;
                    return false;
                }
                this.deepCounts[depth] = c + 1;
                return true;
            }

            void resetDepth(int depth, byte[] d) {
                ExemptShape divP = null;
                int divLen = 0;
                if (this.uActive != null && depth < this.uActive.length) {
                    ExemptShape active = this.uActive[depth];
                    if (active != null) {
                        this.uLast[depth] = active;
                        this.uActive[depth] = null;
                        this.uActiveCount[depth] = 0;
                        if (depth == 1) this.d1Owner = null;
                        return;
                    }
                    divP = this.uDivParent[depth];
                    if (divP != null) {
                        divLen = this.uDivPrefixLen[depth];
                        this.uDivParent[depth] = null;
                        this.uDivPrefixLen[depth] = 0;
                    }
                }
                if (depth == 1) {
                    int c = this.d1Count;
                    if (c >= MIN_UNKNOWN_EXEMPT_KEYS && c <= MAX_EXEMPT_KEYS) {
                        recordUnknownExemptD1(d, c, divP, divLen);
                    }
                    if (c > 32 && this.d1Table != null) {
                        this.d1Table.reset();
                    }
                    this.d1Count = 0;
                    this.d1Owner = null;
                } else if (this.deepCounts != null && depth < this.deepCounts.length) {
                    int c = this.deepCounts[depth];
                    if (c >= MIN_UNKNOWN_EXEMPT_KEYS && c <= MAX_EXEMPT_KEYS && depth < SKIP_CACHE_MAX_DEPTH) {
                        recordUnknownExemptDeep(depth, d, c, divP, divLen);
                    }
                    if (c > 32 && this.deepTables != null && depth < this.deepTables.length
                            && this.deepTables[depth] != null) {
                        this.deepTables[depth].reset();
                    }
                    this.deepCounts[depth] = 0;
                    if (this.deepOwners != null && depth < this.deepOwners.length) {
                        this.deepOwners[depth] = null;
                    }
                }
            }

            private void ensureUnknownExemptArrays(int depth) {
                if (this.uLast == null) {
                    int len = Math.max(8, depth + 1);
                    this.uLast = new ExemptShape[len];
                    this.uActive = new ExemptShape[len];
                    this.uActiveCount = new int[len];
                    this.uDivParent = new ExemptShape[len];
                    this.uDivPrefixLen = new int[len];
                    this.uCache = new ExemptShape[len][];
                    this.uCacheNext = new byte[len];
                } else if (depth >= this.uLast.length) {
                    int len = Math.min(SKIP_CACHE_MAX_DEPTH, Math.max(depth + 1, this.uLast.length << 1));
                    this.uLast = java.util.Arrays.copyOf(this.uLast, len);
                    this.uActive = java.util.Arrays.copyOf(this.uActive, len);
                    this.uActiveCount = java.util.Arrays.copyOf(this.uActiveCount, len);
                    this.uDivParent = java.util.Arrays.copyOf(this.uDivParent, len);
                    this.uDivPrefixLen = java.util.Arrays.copyOf(this.uDivPrefixLen, len);
                    this.uCache = java.util.Arrays.copyOf(this.uCache, len);
                    this.uCacheNext = java.util.Arrays.copyOf(this.uCacheNext, len);
                }
            }

            private void storeUnknownExempt(int depth, ExemptShape shape) {
                ensureUnknownExemptArrays(depth);
                ExemptShape[] slots = this.uCache[depth];
                if (slots == null) {
                    slots = new ExemptShape[UNKNOWN_EXEMPT_WAYS];
                    this.uCache[depth] = slots;
                }
                int idx = this.uCacheNext[depth] & (UNKNOWN_EXEMPT_WAYS - 1);
                slots[idx] = shape;
                this.uCacheNext[depth] = (byte) ((idx + 1) & (UNKNOWN_EXEMPT_WAYS - 1));
                this.uLast[depth] = shape;
            }

            private void recordUnknownExemptD1(byte[] d, int c, ExemptShape divP, int divLen) {
                long[] ks;
                int[] hs;
                if (c <= 32) {
                    ks = new long[c];
                    hs = new int[c];
                    ks[0] = this.d1Key0;
                    hs[0] = this.d1Hash0;
                    ks[1] = this.d1Key1;
                    hs[1] = this.d1Hash1;
                    System.arraycopy(this.d1More, 0, ks, 2, c - 2);
                    System.arraycopy(this.d1MoreHash, 0, hs, 2, c - 2);
                } else {
                    UnknownHashTable t = this.d1Table;
                    ks = java.util.Arrays.copyOf(t.keys, c);
                    hs = java.util.Arrays.copyOf(t.hashes, c);
                }
                long k0 = ks[0];
                byte fb0 = (int) k0 > 0 ? d[(int) (k0 >>> 32)] : 0;
                storeUnknownExempt(1, new ExemptShape(this.d1Owner, ks, hs, c, fb0, divP, divLen));
            }

            private void recordUnknownExemptDeep(int depth, byte[] d, int c, ExemptShape divP, int divLen) {
                long[] ks;
                int[] hs;
                if (c <= 32) {
                    ks = java.util.Arrays.copyOf(this.deepKeys[depth], c);
                    hs = java.util.Arrays.copyOf(this.deepHashes[depth], c);
                } else {
                    UnknownHashTable t = this.deepTables[depth];
                    ks = java.util.Arrays.copyOf(t.keys, c);
                    hs = java.util.Arrays.copyOf(t.hashes, c);
                }
                long k0 = ks[0];
                byte fb0 = (int) k0 > 0 ? d[(int) (k0 >>> 32)] : 0;
                byte[][] owner = (this.deepOwners != null && depth < this.deepOwners.length)
                        ? this.deepOwners[depth] : null;
                storeUnknownExempt(depth, new ExemptShape(owner, ks, hs, c, fb0, divP, divLen));
            }

            private boolean addD1(byte[] d, long packed, int uStart, int uLen, int uHash, byte[][] owner) {
                int c = this.d1Count;
                if (c == 0) {
                    this.d1Key0 = packed;
                    this.d1Hash0 = uHash;
                    this.d1Owner = owner;
                    this.d1Count = 1;
                    return true;
                }
                if (this.d1Owner != owner) this.d1Owner = null;
                if (c == 1) {
                    if (this.d1Hash0 == uHash && sameSpan(d, this.d1Key0, uStart, uLen)) return false;
                    this.d1Key1 = packed;
                    this.d1Hash1 = uHash;
                    this.d1Count = 2;
                    return true;
                }
                if (c < 32) {
                    if ((this.d1Hash0 == uHash && sameSpan(d, this.d1Key0, uStart, uLen))
                            || (this.d1Hash1 == uHash && sameSpan(d, this.d1Key1, uStart, uLen))) {
                        return false;
                    }
                    long[] more = this.d1More;
                    int[] moreH = this.d1MoreHash;
                    if (more == null) {
                        more = new long[30];
                        moreH = new int[30];
                        this.d1More = more;
                        this.d1MoreHash = moreH;
                    } else {
                        int n = c - 2;
                        for (int j = 0; j < n; j++) {
                            if (moreH[j] == uHash && sameSpan(d, more[j], uStart, uLen)) return false;
                        }
                    }
                    more[c - 2] = packed;
                    moreH[c - 2] = uHash;
                    this.d1Count = c + 1;
                    return true;
                }
                return addD1Wide(d, packed, uStart, uLen, uHash);
            }

            private boolean addD1Wide(byte[] d, long packed, int uStart, int uLen, int uHash) {
                UnknownHashTable t = this.d1Table;
                if (t == null) {
                    t = new UnknownHashTable(128);
                    this.d1Table = t;
                }
                if (d1Count == 32) {
                    t.seedFromD1(d1Key0, d1Hash0, d1Key1, d1Hash1, d1More, d1MoreHash, 30);
                }
                if (!t.addUnique(d, packed, uStart, uLen, uHash)) {
                    return false;
                }
                d1Count++;
                return true;
            }

            private void ensureDeepArrays(int depth) {
                if (deepCounts == null) {
                    int len = Math.max(8, depth + 1);
                    deepCounts = new int[len];
                    deepKeys = new long[len][];
                    deepHashes = new int[len][];
                    deepOwners = new byte[len][][];
                } else if (depth >= deepCounts.length) {
                    int len = Math.max(depth + 1, deepCounts.length << 1);
                    deepCounts = java.util.Arrays.copyOf(deepCounts, len);
                    deepKeys = java.util.Arrays.copyOf(deepKeys, len);
                    deepHashes = java.util.Arrays.copyOf(deepHashes, len);
                    deepOwners = java.util.Arrays.copyOf(deepOwners, len);
                    if (deepTables != null) {
                        deepTables = java.util.Arrays.copyOf(deepTables, len);
                    }
                }
            }

            private UnknownHashTable deepTableAt(int depth) {
                if (deepTables == null) {
                    deepTables = new UnknownHashTable[deepCounts.length];
                } else if (depth >= deepTables.length) {
                    deepTables = java.util.Arrays.copyOf(deepTables, deepCounts.length);
                }
                UnknownHashTable t = deepTables[depth];
                if (t == null) {
                    t = new UnknownHashTable(128);
                    deepTables[depth] = t;
                }
                return t;
            }

            private boolean addDeep(int depth, byte[] d, long packed,
                    int uStart, int uLen, int uHash, byte[][] owner) {
                ensureDeepArrays(depth);
                int count = deepCounts[depth];
                if (count == 0) {
                    deepOwners[depth] = owner;
                } else if (deepOwners[depth] != owner) {
                    deepOwners[depth] = null;
                }
                if (count < 32) {
                    long[] seen = deepKeys[depth];
                    int[] hashes = deepHashes[depth];
                    if (seen == null) {
                        seen = new long[32];
                        hashes = new int[32];
                        deepKeys[depth] = seen;
                        deepHashes[depth] = hashes;
                    } else {
                        for (int j = 0; j < count; j++) {
                            if (hashes[j] == uHash && sameSpan(d, seen[j], uStart, uLen)) return false;
                        }
                    }
                    seen[count] = packed;
                    hashes[count] = uHash;
                    deepCounts[depth] = count + 1;
                    return true;
                }
                UnknownHashTable t = deepTableAt(depth);
                if (count == 32) {
                    t.seedFromLinear(deepKeys[depth], deepHashes[depth], 32);
                }
                if (!t.addUnique(d, packed, uStart, uLen, uHash)) {
                    return false;
                }
                deepCounts[depth] = count + 1;
                return true;
            }

            ExemptShape findSkipExempt(int depth, byte[] d, int start, int end) {
                ExemptShape[] lastArr = this.skipLast;
                if (lastArr == null || depth >= lastArr.length) return null;
                ExemptShape cand = lastArr[depth];
                if (cand != null) {
                    long span = cand.keys[0];
                    int len = (int) span;
                    int q = start + len;
                    if (q < end && d[q] == '"' && (len == 0 || d[start] == cand.firstByte0)
                            && sameBytes(d, (int) (span >>> 32), start, len)) {
                        return cand;
                    }
                }
                ExemptShape[] slots = this.skipCache[depth];
                if (slots != null) {
                    for (int i = 0; i < SKIP_EXEMPT_WAYS; i++) {
                        ExemptShape s = slots[i];
                        if (s == null || s == cand) continue;
                        long span = s.keys[0];
                        int len = (int) span;
                        int q = start + len;
                        if (q < end && d[q] == '"' && (len == 0 || d[start] == s.firstByte0)
                                && sameBytes(d, (int) (span >>> 32), start, len)) {
                            lastArr[depth] = s;
                            return s;
                        }
                    }
                }
                return null;
            }

            ExemptShape pivotSkipExempt(int depth, byte[] d, int start, int end,
                    ExemptShape missed, int kCount) {
                ExemptShape[][] cache = this.skipCache;
                if (cache == null || depth >= cache.length) return null;
                ExemptShape[] slots = cache[depth];
                if (slots == null) return null;
                for (int i = 0; i < SKIP_EXEMPT_WAYS; i++) {
                    ExemptShape s2 = slots[i];
                    if (s2 == null || s2 == missed || s2.count <= kCount) continue;
                    long span = s2.keys[kCount];
                    int len = (int) span;
                    int q = start + len;
                    if (q < end && d[q] == '"'
                            && sameBytes(d, (int) (span >>> 32), start, len)
                            && ExemptShape.samePrefix(d, missed, s2, kCount)) {
                        this.skipLast[depth] = s2;
                        return s2;
                    }
                }
                return null;
            }

            private void storeSkipExempt(int depth, ExemptShape shape) {
                if (this.skipLast == null) {
                    int len = Math.max(8, depth + 1);
                    this.skipLast = new ExemptShape[len];
                    this.skipCache = new ExemptShape[len][];
                    this.skipCacheNext = new byte[len];
                } else if (depth >= this.skipLast.length) {
                    int len = Math.min(SKIP_CACHE_MAX_DEPTH, Math.max(depth + 1, this.skipLast.length << 1));
                    this.skipLast = java.util.Arrays.copyOf(this.skipLast, len);
                    this.skipCache = java.util.Arrays.copyOf(this.skipCache, len);
                    this.skipCacheNext = java.util.Arrays.copyOf(this.skipCacheNext, len);
                }
                ExemptShape[] slots = this.skipCache[depth];
                if (slots == null) {
                    slots = new ExemptShape[SKIP_EXEMPT_WAYS];
                    this.skipCache[depth] = slots;
                }
                int idx = this.skipCacheNext[depth] & (SKIP_EXEMPT_WAYS - 1);
                slots[idx] = shape;
                this.skipCacheNext[depth] = (byte) ((idx + 1) & (SKIP_EXEMPT_WAYS - 1));
                this.skipLast[depth] = shape;
            }

            void recordSkipExempt1(int depth, byte[] d, long k0, int h0) {
                if (depth >= SKIP_CACHE_MAX_DEPTH) return;
                byte fb0 = (int) k0 > 0 ? d[(int) (k0 >>> 32)] : 0;
                storeSkipExempt(depth, new ExemptShape(null, new long[]{k0}, new int[]{h0}, 1, fb0, null, 0));
            }

            void recordSkipExempt(int depth, byte[] d, long[] keysSrc, int[] hashesSrc, int kCount,
                    ExemptShape divP, int divLen) {
                if (depth >= SKIP_CACHE_MAX_DEPTH || kCount < 2 || kCount > MAX_EXEMPT_KEYS) {
                    return;
                }
                long[] ks = java.util.Arrays.copyOf(keysSrc, kCount);
                int[] hs = java.util.Arrays.copyOf(hashesSrc, kCount);
                long k0 = ks[0];
                byte fb0 = (int) k0 > 0 ? d[(int) (k0 >>> 32)] : 0;
                storeSkipExempt(depth, new ExemptShape(null, ks, hs, kCount, fb0, divP, divLen));
            }

            long[] skipKeysAt(int depth) {
                if (depth >= SKIP_CACHE_MAX_DEPTH) return new long[32];
                if (skipKeys == null) {
                    int len = Math.max(8, depth + 1);
                    skipKeys = new long[len][];
                    skipHashes = new int[len][];
                } else if (depth >= skipKeys.length) {
                    int len = Math.min(SKIP_CACHE_MAX_DEPTH, Math.max(depth + 1, skipKeys.length << 1));
                    skipKeys = java.util.Arrays.copyOf(skipKeys, len);
                    skipHashes = java.util.Arrays.copyOf(skipHashes, len);
                }
                long[] arr = skipKeys[depth];
                if (arr == null) {
                    arr = new long[32];
                    skipKeys[depth] = arr;
                    skipHashes[depth] = new int[32];
                }
                return arr;
            }

            int[] skipHashesAt(int depth) {
                if (depth >= SKIP_CACHE_MAX_DEPTH) return new int[32];
                return skipHashes[depth];
            }

            UnknownHashTable skipTableAt(int depth) {
                if (depth >= SKIP_CACHE_MAX_DEPTH) return new UnknownHashTable(128);
                if (skipTables == null) {
                    skipTables = new UnknownHashTable[Math.max(8, depth + 1)];
                } else if (depth >= skipTables.length) {
                    int len = Math.min(SKIP_CACHE_MAX_DEPTH, Math.max(depth + 1, skipTables.length << 1));
                    skipTables = java.util.Arrays.copyOf(skipTables, len);
                }
                UnknownHashTable t = skipTables[depth];
                if (t == null) {
                    t = new UnknownHashTable(128);
                    skipTables[depth] = t;
                }
                return t;
            }
        }

        private static void skipWsCursor(JsonByteReader r) {
            int p = r.pos;
            final byte[] d = r.data;
            final int e = r.end;
            if (p < e && (d[p] & 0xFF) > ' ') return;
            skipWsCursorSlow(r, d, p, e);
        }

        private static void skipWsCursorSlow(JsonByteReader r, byte[] d, int p, int e) {
            if (p < e && d[p] == ' ' && p + 1 < e && (d[p + 1] & 0xFF) > ' ') {
                r.pos = p + 1;
                return;
            }
            while (p < e) {
                byte b = d[p];
                if (b == '\n' || b == '\r' || b == '\t') {
                    p++;
                    while (p + 8 <= e) {
                        long diff = SwarUtil.loadLong(d, p) ^ 0x2020202020202020L;
                        if (diff != 0L) {
                            p += Long.numberOfTrailingZeros(diff) >>> 3;
                            if ((d[p] & 0xFF) > ' ') {
                                r.pos = p;
                                return;
                            }
                            break;
                        }
                        p += 8;
                    }
                } else if (b == ' ') {
                    p++;
                    while (p + 8 <= e) {
                        long diff = SwarUtil.loadLong(d, p) ^ 0x2020202020202020L;
                        if (diff != 0L) {
                            p += Long.numberOfTrailingZeros(diff) >>> 3;
                            if ((d[p] & 0xFF) > ' ') {
                                r.pos = p;
                                return;
                            }
                            break;
                        }
                        p += 8;
                    }
                    while (p < e && d[p] == ' ') p++;
                } else {
                    break;
                }
            }
            r.pos = p;
        }

        private boolean skipStrictValue(int depth) {
            JsonByteReader r = this.r;
            skipWsCursor(r);
            int p = r.pos;
            int end = r.end;
            if (p >= end) return false;
            byte[] d = r.data;
            byte b = d[p];
            return switch (b) {
                case '"' -> skipStrictString(r, r.maxStringLength);
                case 't' -> {
                    if (p + 4 <= end && SwarUtil.loadInt(d, p) == SwarUtil.TRUE_INT) {
                        r.pos = p + 4;
                        yield true;
                    }
                    yield false;
                }
                case 'f' -> {
                    if (p + 5 <= end && SwarUtil.loadInt(d, p + 1) == SwarUtil.ALSE_INT) {
                        r.pos = p + 5;
                        yield true;
                    }
                    yield false;
                }
                case 'n' -> {
                    if (p + 4 <= end && SwarUtil.loadInt(d, p) == SwarUtil.NULL_INT) {
                        r.pos = p + 4;
                        yield true;
                    }
                    yield false;
                }
                case '[' -> skipStrictArray(depth);
                case '{' -> skipStrictObject(depth);
                default -> (b == '-' || (b >= '0' && b <= '9')) && skipStrictNumber(r);
            };
        }

        private static boolean skipStrictString(JsonByteReader r, int maxLen) {
            final byte[] d = r.data;
            final int start = r.pos + 1;
            final int end = r.end;
            int p = start;
            while (p + 8 <= end) {
                long word = SwarUtil.loadLong(d, p);
                long q = word ^ SwarUtil.QUOTE_PATTERN;
                long b = word ^ SwarUtil.BACKSLASH_PATTERN;
                long quoteHits = (q - 0x0101010101010101L) & ~q;
                long badHits = ((b - 0x0101010101010101L) & ~b)
                        | ((word - 0x2020202020202020L) & ~word);
                long hit = (quoteHits | badHits) & 0x8080808080808080L;
                if (hit != 0L) {
                    long first = hit & -hit;
                    p += SwarUtil.getIndex(hit);
                    if ((badHits & first) == 0L) {
                        if (maxLen >= 0 && p - start > maxLen) return false;
                        r.pos = p + 1;
                        return true;
                    }
                    if (d[p] == '\\') {
                        return skipStrictStringEscaped(r, d, start, p, end, maxLen);
                    }
                    return false;
                }
                p += 8;
            }
            while (p < end) {
                byte b = d[p];
                if (b == '"') {
                    if (maxLen >= 0 && p - start > maxLen) return false;
                    r.pos = p + 1;
                    return true;
                }
                if (b == '\\') {
                    return skipStrictStringEscaped(r, d, start, p, end, maxLen);
                }
                if ((b & 0xFF) < 0x20) return false;
                p++;
            }
            return false;
        }

        private static boolean skipStrictStringEscaped(JsonByteReader r, byte[] d,
                int start, int p, int end, int maxLen) {
            while (true) {
                if (p >= end) return false;
                byte b = d[p];
                if (b == '"') {
                    if (maxLen >= 0 && p - start > maxLen && decodedUtf8Length(d, start, p) > maxLen) {
                        return false;
                    }
                    r.pos = p + 1;
                    return true;
                }
                if ((b & 0xFF) < 0x20) return false;
                if (b == '\\') {
                    p++;
                    if (p >= end) return false;
                    byte esc = d[p++];
                    switch (esc) {
                        case '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> {}
                        case 'u' -> {
                            if (p + 4 > end) return false;
                            int code = parseHex4(d, p);
                            if (code < 0) return false;
                            p += 4;
                            if (code >= 0xD800 && code <= 0xDBFF) {
                                if (p + 6 <= end && d[p] == '\\' && d[p + 1] == 'u') {
                                    int low = parseHex4(d, p + 2);
                                    if (low >= 0xDC00 && low <= 0xDFFF) {
                                        p += 6;
                                    } else if (!r.loneReplace) {
                                        return false;
                                    }
                                } else if (!r.loneReplace) {
                                    return false;
                                }
                            } else if (code >= 0xDC00 && code <= 0xDFFF && !r.loneReplace) {
                                return false;
                            }
                        }
                        default -> { return false; }
                    }
                    while (p + 8 <= end) {
                        long word = SwarUtil.loadLong(d, p);
                        long q = word ^ SwarUtil.QUOTE_PATTERN;
                        long bs = word ^ SwarUtil.BACKSLASH_PATTERN;
                        long hit = (((q - 0x0101010101010101L) & ~q)
                                | ((bs - 0x0101010101010101L) & ~bs)
                                | ((word - 0x2020202020202020L) & ~word)) & 0x8080808080808080L;
                        if (hit != 0L) {
                            p += SwarUtil.getIndex(hit);
                            break;
                        }
                        p += 8;
                    }
                } else {
                    p++;
                }
            }
        }

        private static int parseHex4(byte[] d, int p) {
            return HexNibbles.hex4(d, p);
        }

        private static boolean skipStrictNumber(JsonByteReader r) {
            byte[] d = r.data;
            int start = r.pos;
            int p = start;
            int end = r.end;
            if (d[p] == '-') {
                p++;
                if (p >= end) return false;
            }
            byte b = d[p];
            if (b == '0') {
                p++;
                if (p < end && d[p] >= '0' && d[p] <= '9') return false;
            } else if (b >= '1' && b <= '9') {
                p++;
                while (p < end && d[p] >= '0' && d[p] <= '9') p++;
            } else {
                return false;
            }
            int fracDigits = 0;
            if (p < end && d[p] == '.') {
                p++;
                int frac = p;
                while (p < end && d[p] >= '0' && d[p] <= '9') p++;
                fracDigits = p - frac;
                if (fracDigits == 0) return false;
            }
            if (p < end && (d[p] == 'e' || d[p] == 'E')) {
                p++;
                if (p < end && (d[p] == '+' || d[p] == '-')) p++;
                int exp = p;
                while (p < end && d[p] >= '0' && d[p] <= '9') p++;
                if (p == exp) return false;
                if ((r.maxNumberLength >= 0 || r.maxNumberScale >= 0)
                        && JqValues.numberLimitViolation(d, start, p,
                                r.maxNumberLength, r.maxNumberScale) != null) {
                    return false;
                }
            } else {
                if (r.maxNumberLength >= 0 && p - start > r.maxNumberLength) return false;
                if (r.maxNumberScale >= 0 && fracDigits > r.maxNumberScale) return false;
            }
            r.pos = p;
            return true;
        }

        private boolean skipStrictArray(int depth) {
            JsonByteReader r = this.r;
            if (depth + 1 > r.maxDepth) return false;
            r.pos++; // skip '['
            skipWsCursor(r);
            if (r.pos >= r.end) return false;
            if (r.data[r.pos] == ']') {
                r.pos++;
                return true;
            }
            while (true) {
                if (!skipStrictValue(depth + 1)) return false;
                skipWsCursor(r);
                if (r.pos >= r.end) return false;
                byte sep = r.data[r.pos++];
                if (sep == ']') return true;
                if (sep != ',') return false;
            }
        }

        private boolean skipStrictObject(int depth) {
            JsonByteReader r = this.r;
            if (depth + 1 > r.maxDepth) return false;
            byte[] d = r.data;
            int end = r.end;
            r.pos++; // skip '{'
            skipWsCursor(r);
            int p = r.pos;
            if (p >= end) return false;
            if (d[p] == '}') {
                r.pos = p + 1;
                return true;
            }
            if (r.dupPolicy != JsonByteReader.DUP_REJECT) {
                return skipStrictObjectNoDup(depth);
            }
            if (d[p] != '"') return false;
            UnknownState u = r.unknown;
            ExemptShape ex = (u != null && depth < UnknownState.SKIP_CACHE_MAX_DEPTH)
                    ? u.findSkipExempt(depth, d, p + 1, end) : null;
            if (ex == null) {
                return skipStrictObjectTrack(depth, u, null, 0);
            }
            long[] exKeys = ex.keys;
            int exCount = ex.count;
            int kCount = 0;
            int q = p + 1 + (int) exKeys[0];
            while (true) {
                kCount++;
                int after = q + 1;
                if (after < end && d[after] == ':') {
                    r.pos = after + 1;
                } else {
                    r.pos = after;
                    if (!expectColon()) return false;
                }
                if (!skipStrictValue(depth + 1)) return false;
                skipWsCursor(r);
                p = r.pos;
                if (p >= end) return false;
                byte sep = d[p++];
                if (sep == '}') {
                    r.pos = p;
                    return true;
                }
                if (sep != ',') return false;
                r.pos = p;
                skipWsCursor(r);
                p = r.pos;
                if (p >= end || d[p] != '"') return false;
                int start = p + 1;
                if (kCount < exCount) {
                    long expSpan = exKeys[kCount];
                    int expLen = (int) expSpan;
                    q = start + expLen;
                    if (q < end && d[q] == '"' && sameBytes(d, (int) (expSpan >>> 32), start, expLen)) {
                        continue;
                    }
                }
                ExemptShape alt = u.pivotSkipExempt(depth, d, start, end, ex, kCount);
                if (alt != null) {
                    ex = alt;
                    exKeys = alt.keys;
                    exCount = alt.count;
                    q = start + (int) exKeys[kCount];
                    continue;
                }
                return skipStrictObjectTrack(depth, u, ex, kCount);
            }
        }

        private boolean skipStrictObjectTrack(int depth, UnknownState u,
                ExemptShape prefixEx, int prefixCount) {
            JsonByteReader r = this.r;
            byte[] d = r.data;
            int end = r.end;
            long k0 = 0L;
            int h0 = 0;
            long[] seenKeys = null;
            int[] seenHashes = null;
            UnknownHashTable table = null;
            int kCount = prefixCount;
            if (prefixEx != null) {
                if (prefixCount == 1) {
                    k0 = prefixEx.keys[0];
                    h0 = prefixEx.hashes[0];
                } else if (prefixCount < 32) {
                    seenKeys = u != null ? u.skipKeysAt(depth) : new long[32];
                    seenHashes = u != null ? u.skipHashesAt(depth) : new int[32];
                    System.arraycopy(prefixEx.keys, 0, seenKeys, 0, prefixCount);
                    System.arraycopy(prefixEx.hashes, 0, seenHashes, 0, prefixCount);
                } else {
                    table = u != null ? u.skipTableAt(depth) : new UnknownHashTable(128);
                    table.seedFromLinear(prefixEx.keys, prefixEx.hashes, prefixCount);
                }
            }
            while (true) {
                int p = r.pos;
                if (p >= end || d[p] != '"') {
                    if (table != null) table.reset();
                    return false;
                }
                int start = p + 1;
                long keyPacked = scanAndHashKey(d, start, end);
                if (keyPacked < 0L) {
                    if (table != null) table.reset();
                    return false;
                }
                int q = (int) (keyPacked >>> 32);
                int h = (int) keyPacked;
                int len = q - start;
                if (r.maxKeyLength >= 0 && len > r.maxKeyLength) {
                    if (table != null) table.reset();
                    return false;
                }
                long span = ((long) start << 32) | (len & 0xFFFFFFFFL);
                if (kCount == 0) {
                    k0 = span;
                    h0 = h;
                } else if (kCount < 32) {
                    if (seenKeys == null) {
                        if (h0 == h && sameSpan(d, k0, start, len)) return false;
                        seenKeys = u != null ? u.skipKeysAt(depth) : new long[32];
                        seenHashes = u != null ? u.skipHashesAt(depth) : new int[32];
                        seenKeys[0] = k0;
                        seenHashes[0] = h0;
                    } else {
                        for (int j = 0; j < kCount; j++) {
                            if (seenHashes[j] == h && sameSpan(d, seenKeys[j], start, len)) return false;
                        }
                    }
                    seenKeys[kCount] = span;
                    seenHashes[kCount] = h;
                } else {
                    if (table == null) {
                        table = u != null ? u.skipTableAt(depth) : new UnknownHashTable(128);
                        table.seedFromLinear(seenKeys, seenHashes, 32);
                    }
                    if (!table.addUnique(d, span, start, len, h)) {
                        table.reset();
                        return false;
                    }
                }
                kCount++;
                int after = q + 1;
                if (after < end && d[after] == ':') {
                    r.pos = after + 1;
                } else {
                    r.pos = after;
                    if (!expectColon()) {
                        if (table != null) table.reset();
                        return false;
                    }
                }
                if (!skipStrictValue(depth + 1)) {
                    if (table != null) table.reset();
                    return false;
                }
                skipWsCursor(r);
                if (r.pos >= end) {
                    if (table != null) table.reset();
                    return false;
                }
                byte sep = d[r.pos++];
                if (sep == '}') {
                    if (u != null) {
                        if (kCount == 1) {
                            u.recordSkipExempt1(depth, d, k0, h0);
                        } else if (table != null) {
                            u.recordSkipExempt(depth, d, table.keys, table.hashes, kCount, prefixEx, prefixCount);
                            table.reset();
                        } else if (seenKeys != null) {
                            u.recordSkipExempt(depth, d, seenKeys, seenHashes, kCount, prefixEx, prefixCount);
                        }
                    } else if (table != null) {
                        table.reset();
                    }
                    return true;
                }
                if (sep != ',') {
                    if (table != null) table.reset();
                    return false;
                }
                skipWsCursor(r);
            }
        }

        private boolean skipStrictObjectNoDup(int depth) {
            JsonByteReader r = this.r;
            byte[] d = r.data;
            int end = r.end;
            while (true) {
                if (r.pos >= end || d[r.pos] != '"') return false;
                if (!skipStrictString(r, r.maxKeyLength)) return false;
                int p = r.pos;
                if (p < end && d[p] == ':') {
                    r.pos = p + 1;
                } else if (!expectColon()) {
                    return false;
                }
                if (!skipStrictValue(depth + 1)) return false;
                skipWsCursor(r);
                if (r.pos >= end) return false;
                byte sep = d[r.pos++];
                if (sep == '}') return true;
                if (sep != ',') return false;
                skipWsCursor(r);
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
            if (r.maxKeyLength >= 0 && len > r.maxKeyLength) return -1;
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
            String s = parseStringRawBytes(r, r.maxStringLength, false);
            // The shared slow path assumes a closing quote ahead (its
            // object-loop callers always have one, or fail the ':' check
            // next): on truncated input it overruns past the end instead of
            // throwing. Detect the overrun here and fall back — the existing
            // path then throws the shared "Unterminated string".
            if (r.pos > r.end) return null;
            return s;
        }

        /**
         * Decode an arbitrary JSON object key string (used by {@code Map<String, T>}
         * direct readers) and arm the comma requirement for the next entry.
         *
         * @return the decoded key string, or null to fall back
         */
        public String readObjectKey() {
            commaRequired = true;
            JsonByteReader r = this.r;
            if (r.pos >= r.end || (r.data[r.pos] & 0xFF) != '"') return null;
            String key = parseAndInternKeyBytes(r);
            if (r.pos > r.end) return null;
            return key;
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
            String name = parseStringRawBytes(r, r.maxStringLength, false);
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
            return scanInteger(922337203685477580L);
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
            intHolder = (int) longHolder;
            return true;
        }

        /** Decoded value of the last successful {@link #readInt}. */
        public int intValue() { return intHolder; }

        /**
         * Decode a canonical JSON number as an IEEE 754 {@code double},
         * matching {@link Double#parseDouble} bit-for-bit across all finite,
         * subnormal, halfway-tie, overflow ({@code ±Infinity}), and underflow
         * ({@code ±0.0}) inputs that satisfy the active {@link ParseOptions}
         * limits ({@code maxNumberLength}, {@code maxNumberScale}):
         * <ul>
         *   <li>Plain integers of up to 18 digits convert directly from the
         *       accumulated {@code long}; wider integers route through
         *       {@link DoubleParseBytes#parseWideInteger}.</li>
         *   <li>Decimals and scientific notation with exact significand
         *       {@code m10 <= 2^53} and {@code e10 in [-22, 38 - sigDigits]}
         *       use the widened Clinger fast path (including exact two-step
         *       {@code slop} scaling for {@code e10 > 22}).</li>
         *   <li>All remaining 16–19+ digit and wide-exponent literals route
         *       through {@link DoubleParseBytes#toDouble} (the
         *       {@code rust-lexical} Moderate Path with exact
         *       {@link Double#parseDouble} halfway resolution) without
         *       aborting {@code DirectReader}.</li>
         * </ul>
         * Invalid JSON number syntax (leading zeros, bare dot, bare exponent)
         * and {@link ParseOptions} limit violations return {@code false}
         * without advancing the cursor so the fallback path reports identical
         * diagnostics.
         *
         * @return true with {@link #doubleValue} set, false to fall back
         */
        public boolean readDouble() {
            JsonByteReader r = this.r;
            byte[] d = r.data;
            int e = r.end;
            int p = r.pos;
            int start = p;
            if (p >= e) return false;
            boolean negative = false;
            if (d[p] == '-') {
                negative = true;
                if (++p >= e) return false;
            }
            int intStart = p;
            long acc = 0;
            while (p < e) {
                int c = d[p] - '0';
                if (Integer.compareUnsigned(c, 9) > 0) break;
                acc = acc * 10 + c;
                p++;
            }
            int intDigits = p - intStart;
            // Canonical integers never start with a zero digit ("0" alone).
            if (intDigits == 0 || (intDigits > 1 && d[intStart] == '0')) return false;
            // Fast exit for plain integers (no '.', 'e', 'E'): avoids decimal/exponent checks.
            byte sep = p < e ? d[p] : 0;
            if (sep != '.' && sep != 'e' && sep != 'E') {
                if (!withinNumberLimits(r, start, p, 0L)) return false;
                double value = intDigits <= 18
                        ? (double) acc
                        : DoubleParseBytes.parseWideInteger(d, intStart, p);
                doubleHolder = negative ? -value : value;
                r.pos = p;
                return true;
            }
            if (intDigits > 18) {
                return DoubleParseBytes.parseWideDecimalOrExp(this, r, start, intStart, p, negative, sep);
            }
            long m10 = acc;
            int sigDigits = m10 == 0L ? 0 : intDigits;
            int e10 = 0;
            int rawFracCount = 0;
            boolean truncated = false;
            if (sep == '.') {
                p++;
                int fracStart = p;
                if (m10 == 0L) {
                    while (p < e && d[p] == '0') {
                        e10--;
                        p++;
                    }
                    if (p < e) {
                        int c = d[p] - '0';
                        if (Integer.compareUnsigned(c, 9) <= 0) {
                            m10 = c;
                            sigDigits = 1;
                            e10--;
                            p++;
                        }
                    }
                }
                if (m10 != 0L) {
                    while (p + 4 <= e && m10 <= DoubleParseBytes.MAX_M10_BEFORE_MUL10000) {
                        int dec = SwarUtil.loadIntLE(d, p) - 0x30303030;
                        if (!SwarUtil.isFourDigitsDec(dec)) break;
                        m10 = m10 * 10_000L + SwarUtil.parseFourDigitsDec(dec);
                        sigDigits += 4;
                        e10 -= 4;
                        p += 4;
                    }
                }
                while (p < e) {
                    int c = d[p] - '0';
                    if (Integer.compareUnsigned(c, 9) > 0) break;
                    if (m10 < DoubleParseBytes.MAX_M10_BEFORE_MUL10) {
                        m10 = m10 * 10L + c;
                        if (m10 != 0L) sigDigits++;
                        e10--;
                    } else if (c != 0) {
                        truncated = true;
                    }
                    p++;
                }
                rawFracCount = p - fracStart;
                if (rawFracCount == 0) return false;
            }
            long signedExp = 0L;
            if (p < e && (d[p] == 'e' || d[p] == 'E')) {
                p++;
                boolean expNegative = false;
                if (p < e) {
                    byte sign = d[p];
                    if (sign == '-') {
                        expNegative = true;
                        p++;
                    } else if (sign == '+') {
                        p++;
                    }
                }
                // Leading zeros are not significant in an exponent (issue
                // #216, same skip as the parser).
                while (p + 1 < e && d[p] == '0'
                        && Integer.compareUnsigned(d[p + 1] - '0', 9) <= 0) {
                    p++;
                }
                int expStart = p;
                long expMag = 0L;
                while (p < e) {
                    int c = d[p] - '0';
                    if (Integer.compareUnsigned(c, 9) > 0) break;
                    if (expMag < NUMBER_EXP_SATURATION) {
                        expMag = expMag * 10L + c;
                        if (expMag > NUMBER_EXP_SATURATION) expMag = NUMBER_EXP_SATURATION;
                    }
                    p++;
                }
                if (p == expStart) return false;
                signedExp = expNegative ? -expMag : expMag;
            }
            long decimalScale = (long) rawFracCount - signedExp;
            if (!withinNumberLimits(r, start, p, decimalScale)) return false;
            double value;
            if (m10 == 0L) {
                value = 0.0d;
            } else {
                long e10Long = (long) e10 + signedExp;
                int finalE10 = e10Long > Integer.MAX_VALUE ? Integer.MAX_VALUE
                        : (e10Long < Integer.MIN_VALUE ? Integer.MIN_VALUE : (int) e10Long);
                if (!truncated && m10 <= 9_007_199_254_740_992L
                        && finalE10 >= -22 && finalE10 <= 38 - sigDigits) {
                    if (finalE10 < 0) {
                        value = (double) m10 / POW10[-finalE10];
                    } else if (finalE10 <= 22) {
                        value = (double) m10 * POW10[finalE10];
                    } else {
                        int slop = 16 - sigDigits;
                        value = ((double) m10 * POW10[slop]) * POW10[finalE10 - slop];
                    }
                } else {
                    value = DoubleParseBytes.toDouble(m10, finalE10, truncated, d, intStart, p);
                }
            }
            doubleHolder = negative ? -value : value;
            r.pos = p;
            return true;
        }

        private static boolean withinNumberLimits(JsonByteReader r, int start, int end, long scale) {
            int maxLength = r.maxNumberLength;
            if (maxLength >= 0 && end - start > maxLength) return false;
            int maxScale = r.maxNumberScale;
            return maxScale < 0 || (scale <= maxScale && scale >= -maxScale);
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
         * Decode a canonical JSON number as a {@link java.math.BigDecimal},
         * matching {@link JqNumber#decimalValue()} in both value and scale
         * across arbitrary precision (issue #356):
         * <ul>
         *   <li>1–18 total digits (with {@code <= 9}-digit exponent): inline
         *       {@code BigDecimal.valueOf(long, int)}.</li>
         *   <li>19–36 significant digits: 128-bit fast path via
         *       {@link BigNumberBytes}.</li>
         *   <li>37–308 significant digits: 128-byte pooled magnitude buffer.</li>
         *   <li>&gt; 308 significant digits: {@code O(n^1.5)} divide-and-conquer.</li>
         * </ul>
         * Enforces {@link ParseOptions} {@code maxNumberLength} and
         * {@code maxNumberScale} before allocating, returning {@code null}
         * without advancing the cursor on non-canonical or over-limit input.
         *
         * @return the decoded decimal, or null to fall back
         */
        public java.math.BigDecimal readBigDecimal() {
            JsonByteReader r = this.r;
            byte[] d = r.data;
            int e = r.end;
            int start = r.pos;
            int p = start;
            if (p >= e) return null;
            boolean neg = false;
            if (d[p] == '-') {
                neg = true;
                if (++p >= e) return null;
            }
            int intStart = p;
            int fastIntEnd = Math.min(e, intStart + 18);
            long acc = 0;
            while (p < fastIntEnd) {
                int digit = d[p] - '0';
                if (Integer.compareUnsigned(digit, 9) > 0) break;
                acc = acc * 10 + digit;
                p++;
            }
            if (p == fastIntEnd && p < e && Integer.compareUnsigned(d[p] - '0', 9) <= 0) {
                if (d[intStart] == '0') return null;
                return BigNumberBytes.readBigDecimalDigitsSlow(r, start, neg, intStart, -1, p);
            }
            int intDigits = p - intStart;
            if (intDigits == 0 || (intDigits > 1 && d[intStart] == '0')) return null;
            byte sep = p < e ? d[p] : 0;
            if (sep != '.' && sep != 'e' && sep != 'E') {
                if (!withinNumberLimits(r, start, p, 0L)) return null;
                r.pos = p;
                if (neg && acc == 0) return java.math.BigDecimal.valueOf(-0.0);
                return java.math.BigDecimal.valueOf(neg ? -acc : acc);
            }
            int fracCount = 0;
            if (sep == '.') {
                int dotPos = p++;
                int fracStart = p;
                int fastFracEnd = Math.min(e, fracStart + (18 - intDigits));
                while (p < fastFracEnd) {
                    int digit = d[p] - '0';
                    if (Integer.compareUnsigned(digit, 9) > 0) break;
                    acc = acc * 10 + digit;
                    p++;
                }
                if (p == fastFracEnd && p < e && Integer.compareUnsigned(d[p] - '0', 9) <= 0) {
                    return BigNumberBytes.readBigDecimalDigitsSlow(r, start, neg, intStart, dotPos, p);
                }
                fracCount = p - fracStart;
                if (fracCount == 0) return null;
            }
            int expValue = 0;
            if (p < e && (d[p] == 'e' || d[p] == 'E')) {
                p++;
                boolean expNegative = false;
                if (p < e) {
                    byte sign = d[p];
                    if (sign == '-') {
                        expNegative = true;
                        p++;
                    } else if (sign == '+') {
                        p++;
                    }
                }
                while (p + 1 < e && d[p] == '0'
                        && Integer.compareUnsigned(d[p + 1] - '0', 9) <= 0) {
                    p++;
                }
                int expStart = p;
                while (p < e) {
                    int digit = d[p] - '0';
                    if (Integer.compareUnsigned(digit, 9) > 0) break;
                    expValue = expValue * 10 + digit;
                    p++;
                }
                int expDigits = p - expStart;
                if (expDigits == 0) return null;
                if (expDigits > 9) return BigNumberBytes.readBigDecimalSlow(r, start);
                if (expNegative) expValue = -expValue;
            }
            long scaleLong = (long) fracCount - expValue;
            if (!withinNumberLimits(r, start, p, scaleLong)) return null;
            if (scaleLong < Integer.MIN_VALUE || scaleLong > Integer.MAX_VALUE) return null;
            r.pos = p;
            return java.math.BigDecimal.valueOf(neg ? -acc : acc, (int) scaleLong);
        }

        /**
         * Decode a canonical JSON integer directly into a {@link java.math.BigInteger}
         * across arbitrary precision without intermediate {@code char[]}/{@link String}
         * allocation (issue #356):
         * <ul>
         *   <li>1–18 digits: inline {@code BigInteger.valueOf(long)}.</li>
         *   <li>19–36 digits: 128-bit fast path via {@link BigNumberBytes}.</li>
         *   <li>37–308 digits: 128-byte pooled magnitude buffer.</li>
         *   <li>&gt; 308 digits: {@code O(n^1.5)} divide-and-conquer.</li>
         * </ul>
         * Returns {@code null} without advancing the cursor on decimals/exponents
         * (e.g. {@code 3.0}, {@code 1e20}), non-canonical forms, or tokens
         * exceeding {@link ParseOptions#maxNumberLength()}.
         *
         * @return the decoded integer, or null to fall back
         */
        public java.math.BigInteger readBigInteger() {
            JsonByteReader r = this.r;
            byte[] d = r.data;
            int e = r.end;
            int start = r.pos;
            int p = start;
            if (p >= e) return null;
            boolean neg = false;
            if (d[p] == '-') {
                neg = true;
                if (++p >= e) return null;
            }
            int intStart = p;
            int fastEnd = Math.min(e, intStart + 18);
            long acc = 0;
            while (p < fastEnd) {
                int digit = d[p] - '0';
                if (Integer.compareUnsigned(digit, 9) > 0) break;
                acc = acc * 10 + digit;
                p++;
            }
            if (p == fastEnd && p < e && Integer.compareUnsigned(d[p] - '0', 9) <= 0) {
                if (d[intStart] == '0') return null;
                return BigNumberBytes.readBigIntegerSlow(r, start, neg, intStart, p);
            }
            int intDigits = p - intStart;
            if (intDigits == 0 || (intDigits > 1 && d[intStart] == '0')) return null;
            if (p < e) {
                byte sep = d[p];
                if (sep == '.' || sep == 'e' || sep == 'E') return null;
            }
            if (!withinNumberLimits(r, start, p, 0L)) return null;
            r.pos = p;
            return java.math.BigInteger.valueOf(neg ? -acc : acc);
        }

        /**
         * Decode a canonical quoted 36-character {@link java.util.UUID}
         * ({@code "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx"}) directly from UTF-8
         * bytes without intermediate {@link String} allocation (issue #353).
         * Returns {@code null} without advancing the cursor on any non-canonical,
         * padded, escaped, malformed, or over-{@code maxStringLength} input.
         *
         * @return the decoded UUID, or null to fall back
         */
        public java.util.UUID readUuid() {
            return TemporalUuidBytes.readUuid(r);
        }

        /**
         * Decode a canonical quoted ISO-8601 {@link java.time.Instant} directly
         * from UTF-8 bytes without intermediate {@link String} or temporary
         * {@link java.time.LocalDate} allocation (issue #353).
         *
         * @return the decoded Instant, or null to fall back
         */
        public java.time.Instant readInstant() {
            return TemporalUuidBytes.readInstant(r);
        }

        /**
         * Decode a canonical quoted ISO-8601 {@link java.time.LocalDate}
         * ({@code "YYYY-MM-DD"}) directly from UTF-8 bytes without intermediate
         * {@link String} allocation (issue #353).
         *
         * @return the decoded LocalDate, or null to fall back
         */
        public java.time.LocalDate readLocalDate() {
            return TemporalUuidBytes.readLocalDate(r);
        }

        /**
         * Decode a canonical quoted ISO-8601 {@link java.time.LocalTime}
         * ({@code "HH:MM[:SS[.f...]]"}) directly from UTF-8 bytes without
         * intermediate {@link String} allocation (issue #353).
         *
         * @return the decoded LocalTime, or null to fall back
         */
        public java.time.LocalTime readLocalTime() {
            return TemporalUuidBytes.readLocalTime(r);
        }

        /**
         * Decode a canonical quoted ISO-8601 {@link java.time.LocalDateTime}
         * ({@code "YYYY-MM-DDTHH:MM[:SS[.f...]]"}) directly from UTF-8 bytes
         * without intermediate {@link String} allocation (issue #353).
         *
         * @return the decoded LocalDateTime, or null to fall back
         */
        public java.time.LocalDateTime readLocalDateTime() {
            return TemporalUuidBytes.readLocalDateTime(r);
        }

        /**
         * Decode a canonical quoted ISO-8601 {@link java.time.OffsetDateTime}
         * directly from UTF-8 bytes without intermediate {@link String}
         * allocation or {@code DateTimeFormatter} overhead (issue #353).
         *
         * @return the decoded OffsetDateTime, or null to fall back
         */
        public java.time.OffsetDateTime readOffsetDateTime() {
            return TemporalUuidBytes.readOffsetDateTime(r);
        }

        /**
         * Decode a canonical quoted ISO-8601 {@link java.time.ZonedDateTime}
         * (with optional {@code [ZoneId]} suffix) directly from UTF-8 bytes
         * without intermediate {@link String} allocation (issue #353).
         *
         * @return the decoded ZonedDateTime, or null to fall back
         */
        public java.time.ZonedDateTime readZonedDateTime() {
            return TemporalUuidBytes.readZonedDateTime(r);
        }

        /**
         * Decode a canonical quoted ISO-8601 {@link java.time.Duration} directly
         * from UTF-8 bytes without intermediate {@link String} or regex overhead
         * (issue #353).
         *
         * @return the decoded Duration, or null to fall back
         */
        public java.time.Duration readDuration() {
            return TemporalUuidBytes.readDuration(r);
        }

        /**
         * Decode a canonical quoted RFC 4648 Base64 JSON string directly from
         * UTF-8 bytes into an exact-size {@code byte[]} without allocating an
         * intermediate {@link String} (issue #354). Returns {@code null}
         * without advancing the cursor on non-canonical, whitespace-containing,
         * unpadded, escaped, non-string (e.g. legacy JSON number array),
         * invalid, or over-{@code maxStringLength} inputs.
         *
         * @return the decoded bytes, or null to fall back
         */
        public byte[] readBase64() {
            return Base64Bytes.readBase64(r);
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
            int start = r.pos;
            int p = start;
            int e = r.end;
            if (p >= e) return false;
            boolean neg = false;
            if (d[p] == '-') {
                neg = true;
                if (++p >= e) return false;
            }
            int d0 = d[p] - '0';
            long acc;
            if (d0 == 0) {
                acc = 0;
                p++;
                // A digit after a leading zero is not canonical strict
                // input; the fallback path reports "Invalid number".
                if (p < e && Integer.compareUnsigned(d[p] - '0', 9) <= 0) return false;
            } else if (Integer.compareUnsigned(d0, 9) <= 0) {
                acc = 0;
                // SWAR 8-digit / 4-digit fast path: both readInt (cap 214_748_364)
                // and readLong (cap 922_337_203_685_477_580) safely hold 8 digits;
                // readLong safely holds 16 digits (< 10^16 < Long.MAX_VALUE / 100).
                if (p + 8 <= e) {
                    long w = SwarUtil.loadLong(d, p);
                    if (SwarUtil.isEightDigits(w)) {
                        acc = SwarUtil.parseEightDigits(w);
                        p += 8;
                        if (cap > 99_999_999_999_999_99L && p + 4 <= e) {
                            if (p + 8 <= e) {
                                long w2 = SwarUtil.loadLong(d, p);
                                if (SwarUtil.isEightDigits(w2)) {
                                    acc = acc * 100_000_000L + SwarUtil.parseEightDigits(w2);
                                    p += 8;
                                } else {
                                    int dec = (int) w2 - 0x30303030;
                                    if (SwarUtil.isFourDigitsDec(dec)) {
                                        acc = acc * 10_000L + SwarUtil.parseFourDigitsDec(dec);
                                        p += 4;
                                    }
                                }
                            } else {
                                int dec = SwarUtil.loadIntLE(d, p) - 0x30303030;
                                if (SwarUtil.isFourDigitsDec(dec)) {
                                    acc = acc * 10_000L + SwarUtil.parseFourDigitsDec(dec);
                                    p += 4;
                                }
                            }
                        }
                    } else {
                        int dec = (int) w - 0x30303030;
                        if (SwarUtil.isFourDigitsDec(dec)) {
                            acc = SwarUtil.parseFourDigitsDec(dec);
                            p += 4;
                        }
                    }
                } else if (p + 4 <= e) {
                    int dec = SwarUtil.loadIntLE(d, p) - 0x30303030;
                    if (SwarUtil.isFourDigitsDec(dec)) {
                        acc = SwarUtil.parseFourDigitsDec(dec);
                        p += 4;
                    }
                }
                int lastLimit = neg ? 8 : 7;
                while (p < e) {
                    int digit = d[p] - '0';
                    if (Integer.compareUnsigned(digit, 9) > 0) break;
                    // Overflow is not exceptional input: magnitudes past the
                    // cap (plus one unit for negative targets, so Long.MIN
                    // and Integer.MIN still decode) fall back to the tree
                    // path, which reports the range mismatch.
                    if (acc > cap || (acc == cap && digit > lastLimit)) return false;
                    acc = acc * 10 + digit;
                    p++;
                }
            } else {
                return false;
            }
            if (p < e && (d[p] == '.' || d[p] == 'e' || d[p] == 'E')) return false;
            if (!withinNumberLimits(r, start, p, 0L)) return false;
            r.pos = p;
            // Long.MIN accumulates to 9223372036854775808, which wraps to
            // Long.MIN on store; negating wraps back to Long.MIN — the exact
            // right answer by double-wrap (JLS modular arithmetic, no UB).
            longHolder = neg ? -acc : acc;
            return true;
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
            if (p + 4 <= e) {
                int w = SwarUtil.loadInt(d, p);
                if (w == SwarUtil.TRUE_INT) {
                    r.pos = p + 4;
                    boolHolder = true;
                    return true;
                }
                if (w == SwarUtil.FALS_INT && p + 5 <= e && d[p + 4] == 'e') {
                    r.pos = p + 5;
                    boolHolder = false;
                    return true;
                }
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
            if (p + 4 <= e && SwarUtil.loadInt(d, p) == SwarUtil.NULL_INT) {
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
            if (malformed) return false;
            JsonByteReader r = this.r;
            r.skipWs();
            return r.pos >= r.end;
        }
    }

    static final class JsonByteReader {
        byte[] data;
        int end;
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
        // Numeric/string/key resource limits for strict/bounded parsing; -1 = unlimited
        // (lenient parsing keeps its historical tolerance).
        int maxNumberLength = -1;
        int maxNumberScale = -1;
        int maxStringLength = -1;
        int maxKeyLength = -1;
        // Duplicate-key policy for strict objects (0=REJECT, 1=KEEP_LAST, 2=TRUST_UNIQUE).
        // Stored as a byte rather than an enum reference to keep the reader compact.
        private static final byte DUP_REJECT = 0;
        private static final byte DUP_KEEP_LAST = 1;
        private static final byte DUP_TRUST_UNIQUE = 2;
        byte dupPolicy = DUP_REJECT;

        void setDuplicatePolicy(ParseOptions.DuplicatePolicy policy) {
            dupPolicy = switch (policy) {
                case REJECT -> DUP_REJECT;
                case KEEP_LAST -> DUP_KEEP_LAST;
                case TRUST_UNIQUE -> DUP_TRUST_UNIQUE;
            };
        }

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
        private static final int SCHEMA_CACHE_SIZE = 16;
        static final int MAX_SPECULATIVE_KEYS = 256;
        // Speculative key-shape cache: promoted lazily once a schema repeats at
        // least twice (3+ matching objects), so single objects and tiny 2-3 item
        // arrays pay zero setup while larger repeated arrays match expected UTF-8
        // key bytes directly with zero String[] allocation, zero key interning,
        // and zero duplicate-key scans.
        KeyShape previousShape;
        // Cached thread-local L1 intern table: fetched once per reader instead
        // of ThreadLocal.get() on every key (cuts ~8% on wide unique-key objects).
        private InternSlot[] l1Cache;
        private boolean l1Checked;
        // Lazy cold container for multi-object / wide-object tables so JsonByteReader
        // stays at 64 bytes for single-object parses and JqCursor direct readers.
        private ReaderAux aux;

        private static final class ReaderAux {
            String[][] schemaCache;
            KeyShape[] shapeCache;
            byte[] schemaHits;
            Object[][] scratch;
            long[][] dupTables;
            int schemaCacheNext;
            int schemaBound;
            int shapeBound;
            int shapeHotMask;
            int prevSlot;
            boolean scratchDirty;

            void clearScratchValues() {
                scratchDirty = false;
                Object[][] table = scratch;
                if (table == null) return;
                for (int i = 1; i < table.length; i += 2) {
                    Object[] v = table[i];
                    if (v != null) java.util.Arrays.fill(v, null);
                }
            }
        }

        private ReaderAux aux() {
            ReaderAux a = aux;
            if (a == null) {
                a = new ReaderAux();
                aux = a;
            }
            return a;
        }

        InternSlot[] readerL1() {
            if (!l1Checked) {
                l1Checked = true;
                l1Cache = internL1();
            }
            return l1Cache;
        }

        static final class KeyShape {
            final String[] keys;
            final byte[][] rawBytes; // UTF-8 unescaped key bytes; null entry forces full key parse
            // Pre-packed '"'+key+'":' words for fast 1- or 2-long word matching:
            //   totalLen <= 8:  (loadLong(d, p) & mask0[i]) == word0[i]
            //   9..16:          loadLong(d, p) == word0[i] && loadLong(d, p + totalLen - 8) == word1[i]
            //   totalLen < 0:   escaped key (fall back to full key parse)
            final long[] word0;
            final long[] mask0;
            final long[] word1;
            final int[] totalLens; // raw.length + 3 ('"' + raw + '"' + ':'), or -1 if escaped
            // True when another promoted shape in the same reader shares keys[0]
            // (e.g. polymorphic records starting with a discriminator like "type").
            boolean sharedKey0;

            KeyShape(String[] keys, byte[][] rawBytes, long[] word0, long[] mask0,
                     long[] word1, int[] totalLens) {
                this.keys = keys;
                this.rawBytes = rawBytes;
                this.word0 = word0;
                this.mask0 = mask0;
                this.word1 = word1;
                this.totalLens = totalLens;
            }

            private static boolean isPlainKey(String k) {
                for (int j = 0; j < k.length(); j++) {
                    char c = k.charAt(j);
                    if (c < 0x20 || c == '"' || c == '\\') {
                        return false;
                    }
                }
                return !hasUnpairedSurrogate(k);
            }

            private static void packKeyWords(byte[] rb, int i, byte[] framed,
                                             long[] w0, long[] m0, long[] w1, int[] tl) {
                int total = rb.length + 3; // '"' + rb + '"' + ':'
                tl[i] = total;
                if (total <= 16) {
                    framed[0] = '"';
                    System.arraycopy(rb, 0, framed, 1, rb.length);
                    framed[rb.length + 1] = '"';
                    framed[rb.length + 2] = ':';
                    long m = total < 8 ? (-1L >>> (64 - (total << 3))) : -1L;
                    m0[i] = m;
                    w0[i] = SwarUtil.loadLong(framed, 0) & m;
                    if (total > 8) {
                        w1[i] = SwarUtil.loadLong(framed, total - 8);
                    }
                } else {
                    framed[0] = '"';
                    System.arraycopy(rb, 0, framed, 1, 7);
                    m0[i] = -1L;
                    w0[i] = SwarUtil.loadLong(framed, 0);
                }
            }

            static KeyShape of(String[] keys) {
                if (!isPlainKey(keys[0])) {
                    return null;
                }
                int n = keys.length;
                byte[][] raw = new byte[n][];
                long[] w0 = new long[n];
                long[] m0 = new long[n];
                long[] w1 = new long[n];
                int[] tl = new int[n];
                byte[] framed = new byte[16];
                for (int i = 0; i < n; i++) {
                    String k = keys[i];
                    if (i > 0 && !isPlainKey(k)) {
                        tl[i] = -1;
                        continue;
                    }
                    byte[] rb = k.getBytes(StandardCharsets.UTF_8);
                    raw[i] = rb;
                    packKeyWords(rb, i, framed, w0, m0, w1, tl);
                }
                return new KeyShape(keys, raw, w0, m0, w1, tl);
            }

            /** Build an immutable KeyShape from caller-compiled unique keys and pre-validated UTF-8 encodings. */
            static KeyShape of(String[] keys, byte[][] encodings) {
                if (keys.length == 0 || encodings[0] == null) {
                    return null;
                }
                int n = keys.length;
                long[] w0 = new long[n];
                long[] m0 = new long[n];
                long[] w1 = new long[n];
                int[] tl = new int[n];
                byte[] framed = new byte[16];
                for (int i = 0; i < n; i++) {
                    byte[] rb = encodings[i];
                    if (rb == null) {
                        tl[i] = -1;
                        continue;
                    }
                    packKeyWords(rb, i, framed, w0, m0, w1, tl);
                }
                return new KeyShape(keys, encodings, w0, m0, w1, tl);
            }
        }
        // Per-depth scratch buffers for objects with more than 8 members. The member count
        // is unknown until '}', so the arrays must grow; growing them fresh per object is
        // the doubling garbage this avoids. Keys at 2*depth, values at 2*depth+1.
        // A buffer is dropped once its unused slack exceeds MAX_SCRATCH_SLACK, which bounds
        // retained waste per depth without assuming anything about object sizes.
        private static final int MAX_SCRATCH_SLACK = 1024;
        /** Lazy per-depth unknown-key tracker used only by JqCursor when unknown fields appear. */
        JqCursor.UnknownState unknown;

        void recordUnknownSpan(int start, int len, int hash, byte[][] known) {
            JqCursor.UnknownState u = unknown;
            if (u == null) {
                u = new JqCursor.UnknownState();
                unknown = u;
            }
            u.lastStart = start;
            u.lastLen = len;
            u.lastHash = hash;
            u.lastKnown = known;
            u.pendingExempt = null;
        }

        JsonByteReader(byte[] data, int offset, int end) {
            this.data = data;
            this.pos = offset;
            this.end = end;
        }

        void reset(byte[] data, int offset, int end) {
            this.data = data;
            this.pos = offset;
            this.end = end;
            this.base = offset;
        }

        void clearInput() {
            this.data = null;
            ReaderAux a = this.aux;
            if (a != null && a.scratchDirty) {
                a.clearScratchValues();
            }
        }

        String[] growKeys(int depth, String[] keys, int count) {
            ReaderAux a = aux();
            Object[][] table = a.scratch;
            if (table == null) {
                table = new Object[32][];
                a.scratch = table;
            }
            if (2 * depth + 1 >= table.length) {
                table = java.util.Arrays.copyOf(table, Math.max(2 * depth + 2, table.length * 2));
                a.scratch = table;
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
            ReaderAux a = aux();
            Object[][] table = a.scratch;
            if (table == null) {
                table = new Object[32][];
                a.scratch = table;
            }
            JqValue[] v = (JqValue[]) table[2 * depth + 1];
            if (v == null || v.length < count * 2) {
                v = new JqValue[Math.max(count * 2, 32)];
                table[2 * depth + 1] = v;
            }
            System.arraycopy(values, 0, v, 0, count);
            a.scratchDirty = true;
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
            ReaderAux a = aux;
            Object[][] table = a != null ? a.scratch : null;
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
            ReaderAux a = aux;
            long[][] tables = a != null ? a.dupTables : null;
            if (tables == null || depth >= tables.length) return null;
            long[] table = tables[depth];
            tables[depth] = null;
            if (table != null) java.util.Arrays.fill(table, 0);
            return table;
        }

        /** Keep a finished table for the next object at this depth. */
        void retainDupTable(int depth, long[] table, int count) {
            if (table.length - count > MAX_SCRATCH_SLACK) return;
            ReaderAux a = aux();
            long[][] tables = a.dupTables;
            if (tables == null) {
                tables = new long[32][];
                a.dupTables = tables;
            }
            if (depth >= tables.length) {
                tables = java.util.Arrays.copyOf(tables, Math.max(2 * depth + 2, tables.length * 2));
                a.dupTables = tables;
            }
            tables[depth] = table;
        }

        /**
         * Find a cached unique schema matching the first two interned keys.
         * Called only on {@code previousKeys} miss at key 2 when {@code trackDup}
         * is active (in which case every cached {@code String[]} in this reader
         * was completed unique under REJECT or collapsed-unique under KEEP_LAST).
         */
        String[] findExemptInCache(String k0, String k1) {
            ReaderAux a = aux;
            String[][] cache = a != null ? a.schemaCache : null;
            if (cache == null) return null;
            int idx = a.schemaCacheNext;
            int bound = a.schemaBound;
            for (int i = 0; i < bound; i++) {
                idx = (idx - 1) & (SCHEMA_CACHE_SIZE - 1);
                String[] c = cache[idx];
                if (c != null && c.length > 2 && c[0] == k0 && c[1] == k1) {
                    return c;
                }
            }
            return null;
        }

        String[] findSharedKeys(String[] keys, int count) {
            String[] prev = previousKeys;
            if (prev != null && prev.length == count) {
                int i = 0;
                while (i < count && prev[i] == keys[i]) i++;
                if (i == count) {
                    ReaderAux a = aux;
                    if (a != null && a.schemaCache != null && a.schemaCache[a.prevSlot] == prev) {
                        onSchemaSlotHit(a, a.prevSlot, prev);
                    }
                    return prev;
                }
            }
            ReaderAux a = aux;
            String[][] cache = a != null ? a.schemaCache : null;
            if (cache == null) return null;
            int bound = a.schemaBound;
            for (int idx = 0; idx < bound; idx++) {
                String[] c = cache[idx];
                if (c == null || c.length != count) continue;
                int i = 0;
                while (i < count && c[i] == keys[i]) i++;
                if (i == count) {
                    previousKeys = c;
                    a.prevSlot = idx;
                    onSchemaSlotHit(a, idx, c);
                    return c;
                }
            }
            return null;
        }

        private void onSchemaSlotHit(ReaderAux a, int idx, String[] keys) {
            if (keys.length == 0 || keys.length > MAX_SPECULATIVE_KEYS) return;
            KeyShape[] sc = a.shapeCache;
            if (sc != null) {
                KeyShape existing = sc[idx];
                if (existing != null && existing.keys == keys) {
                    a.shapeHotMask |= (1 << idx);
                    previousShape = existing;
                    return;
                }
            }
            byte[] hits = a.schemaHits;
            if (hits == null) {
                hits = new byte[SCHEMA_CACHE_SIZE];
                a.schemaHits = hits;
            }
            int h = hits[idx];
            if (h < 0) return;
            if (++h >= 2) {
                KeyShape shape = KeyShape.of(keys);
                if (shape == null) {
                    hits[idx] = -1;
                    return;
                }
                if (sc == null) {
                    sc = new KeyShape[SCHEMA_CACHE_SIZE];
                    a.shapeCache = sc;
                } else {
                    String k0 = keys[0];
                    int bound = a.shapeBound;
                    for (int i = 0; i < bound; i++) {
                        KeyShape other = sc[i];
                        if (other != null && i != idx && other.keys[0] == k0) {
                            other.sharedKey0 = true;
                            shape.sharedKey0 = true;
                        }
                    }
                }
                sc[idx] = shape;
                if (idx >= a.shapeBound) a.shapeBound = idx + 1;
                a.shapeHotMask |= (1 << idx);
                previousShape = shape;
            } else {
                hits[idx] = (byte) h;
            }
        }

        /**
         * Match key 0 of {@code shape} against {@code d[p..e)} using pre-loaded
         * {@code lead = loadLong(d, p)} (caller guarantees {@code p + 8 <= e} and
         * {@code d[p] == '"'}). Returns the next position ({@code p + tl} when ':'
         * was consumed inline, {@code p + tl - 1} when only the quoted key matched),
         * or {@code -1} on miss.
         */
        private static int matchKey0(KeyShape shape, byte[] d, int p, int e, long lead) {
            int tl = shape.totalLens[0];
            if (tl <= 0) return -1;
            if (tl <= 8) {
                long m = shape.mask0[0];
                long w = shape.word0[0];
                if ((lead & m) == w) return p + tl;
                // Rare: whitespace between closing '"' and ':'
                long mk = m >>> 8;
                return (lead & mk) == (w & mk) ? p + tl - 1 : -1;
            }
            if (lead != shape.word0[0]) return -1;
            if (tl <= 16 && p + tl <= e && SwarUtil.loadLong(d, p + tl - 8) == shape.word1[0]) {
                return p + tl;
            }
            byte[] exp = shape.rawBytes[0];
            int k0 = p + 1;
            int cl = k0 + exp.length;
            if (cl < e && d[cl] == '"'
                    && java.util.Arrays.equals(d, k0, cl, exp, 0, exp.length)) {
                return (cl + 1 < e && d[cl + 1] == ':') ? cl + 2 : cl + 1;
            }
            return -1;
        }

        /** Match key 0 against promoted shapes when previousShape missed (nested/rotating schemas). */
        KeyShape matchShapeAtKey0(byte[] d, int p, int e, KeyShape predicted) {
            if (p + 8 <= e) {
                long lead = SwarUtil.loadLong(d, p);
                int next = matchKey0(predicted, d, p, e, lead);
                if (next >= 0) {
                    pos = next;
                    return predicted;
                }
                ReaderAux a = aux;
                KeyShape[] sc = a != null ? a.shapeCache : null;
                if (sc == null) return null;
                int bound = a.shapeBound;
                for (int i = 0; i < bound; i++) {
                    KeyShape shape = sc[i];
                    if (shape == null || shape == predicted) continue;
                    next = matchKey0(shape, d, p, e, lead);
                    if (next >= 0) {
                        a.shapeHotMask |= (1 << i);
                        pos = next;
                        return shape;
                    }
                }
                return schema != null ? matchCompiledShapeAtKey0(d, p, e, lead, predicted) : null;
            }
            return matchShapeAtKey0Short(d, p, e, predicted);
        }

        private KeyShape matchCompiledShapeAtKey0(byte[] d, int p, int e, long lead, KeyShape predicted) {
            KeyShape cs = schema.shape;
            if (cs == null || cs == predicted) return null;
            int next = matchKey0(cs, d, p, e, lead);
            if (next >= 0) {
                pos = next;
                return cs;
            }
            return null;
        }

        /** Match key 1 of {@code shape} against {@code d[p..e)} using pre-loaded {@code lead}. */
        private static int matchKey1(KeyShape shape, byte[] d, int p, int e, long lead) {
            int tl = shape.totalLens[1];
            if (tl <= 0) return -1;
            if (tl <= 8) {
                long m = shape.mask0[1];
                long w = shape.word0[1];
                if ((lead & m) == w) return p + tl;
                long mk = m >>> 8;
                return (lead & mk) == (w & mk) ? p + tl - 1 : -1;
            }
            if (lead != shape.word0[1]) return -1;
            if (tl <= 16 && p + tl <= e && SwarUtil.loadLong(d, p + tl - 8) == shape.word1[1]) {
                return p + tl;
            }
            byte[] exp = shape.rawBytes[1];
            int k1 = p + 1;
            int cl = k1 + exp.length;
            if (cl < e && d[cl] == '"'
                    && java.util.Arrays.equals(d, k1, cl, exp, 0, exp.length)) {
                return (cl + 1 < e && d[cl + 1] == ':') ? cl + 2 : cl + 1;
            }
            return -1;
        }

        /** Pivot on a key-1 mismatch between promoted shapes sharing key 0 (e.g. "type"). */
        KeyShape matchShapeAtKey1(byte[] d, int p, int e, KeyShape missed) {
            ReaderAux a = aux;
            KeyShape[] sc = a != null ? a.shapeCache : null;
            if (sc == null || p + 8 > e) return null;
            String k0 = missed.keys[0];
            long lead = SwarUtil.loadLong(d, p);
            int bound = a.shapeBound;
            for (int i = 0; i < bound; i++) {
                KeyShape shape = sc[i];
                if (shape == null || shape == missed || shape.keys.length <= 1 || shape.keys[0] != k0) {
                    continue;
                }
                int next = matchKey1(shape, d, p, e, lead);
                if (next >= 0) {
                    a.shapeHotMask |= (1 << i);
                    pos = next;
                    return shape;
                }
            }
            return null;
        }

        /** Tail fallback when fewer than 8 bytes remain at key 0 (cannot load a full long). */
        KeyShape matchShapeAtKey0Short(byte[] d, int p, int e, KeyShape predicted) {
            int k0 = p + 1;
            byte[] exp0 = predicted.rawBytes[0];
            if (exp0 != null) {
                int cl = k0 + exp0.length;
                if (cl < e && d[cl] == '"'
                        && java.util.Arrays.equals(d, k0, cl, exp0, 0, exp0.length)) {
                    pos = cl + 1;
                    return predicted;
                }
            }
            ReaderAux a = aux;
            KeyShape[] sc = a != null ? a.shapeCache : null;
            if (sc == null) return null;
            int bound = a.shapeBound;
            for (int i = 0; i < bound; i++) {
                KeyShape shape = sc[i];
                if (shape == null || shape == predicted) continue;
                byte[] exp = shape.rawBytes[0];
                if (exp == null) continue;
                int cl = k0 + exp.length;
                if (cl < e && d[cl] == '"'
                        && java.util.Arrays.equals(d, k0, cl, exp, 0, exp.length)) {
                    a.shapeHotMask |= (1 << i);
                    pos = cl + 1;
                    return shape;
                }
            }
            return schema != null ? matchCompiledShapeAtKey0Short(d, k0, e, predicted) : null;
        }

        private KeyShape matchCompiledShapeAtKey0Short(byte[] d, int k0, int e, KeyShape predicted) {
            KeyShape cs = schema.shape;
            if (cs == null || cs == predicted) return null;
            byte[] exp = cs.rawBytes[0];
            int cl = k0 + exp.length;
            if (cl < e && d[cl] == '"'
                    && java.util.Arrays.equals(d, k0, cl, exp, 0, exp.length)) {
                pos = cl + 1;
                return cs;
            }
            return null;
        }

        void rememberKeys(String[] exactKeys) {
            previousKeys = exactKeys;
            ReaderAux a = aux();
            String[][] cache = a.schemaCache;
            if (cache == null) {
                cache = new String[SCHEMA_CACHE_SIZE][];
                a.schemaCache = cache;
            }
            int slot = a.schemaCacheNext;
            KeyShape[] sc = a.shapeCache;
            if (sc != null) {
                int hot = a.shapeHotMask;
                KeyShape ps = previousShape;
                for (int i = 0; i < SCHEMA_CACHE_SIZE; i++) {
                    KeyShape s = sc[slot];
                    if (s == null || (s != ps && (hot & (1 << slot)) == 0)) {
                        break;
                    }
                    hot &= ~(1 << slot);
                    slot = (slot + 1) & (SCHEMA_CACHE_SIZE - 1);
                }
                a.shapeHotMask = hot;
                sc[slot] = null;
            }
            cache[slot] = exactKeys;
            if (slot >= a.schemaBound) a.schemaBound = slot + 1;
            if (a.schemaHits != null) a.schemaHits[slot] = 0;
            a.prevSlot = slot;
            a.schemaCacheNext = (slot + 1) & (SCHEMA_CACHE_SIZE - 1);
        }

        /** Visible for tests: number of currently promoted KeyShapes in shapeCache. */
        int promotedShapeCount() {
            ReaderAux a = aux;
            KeyShape[] sc = a != null ? a.shapeCache : null;
            if (sc == null) return 0;
            int n = 0;
            for (int i = 0; i < a.shapeBound; i++) {
                if (sc[i] != null) n++;
            }
            return n;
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
        java.util.Objects.requireNonNull(in, "in");
        return parse(in.readAllBytes());
    }

    /**
     * Leniently parse UTF-8 JSON from a {@link ByteBuffer}. Reads from
     * {@code buf.position()} to {@code buf.limit()} and advances the buffer
     * position to its limit. Copies into an owned array so reusing or
     * compacting {@code buf} never corrupts deferred strings.
     */
    public static JqValue parse(ByteBuffer buf) {
        return parse(readByteBuffer(buf, -1L));
    }

    /**
     * Parse a JSON value from a UTF-8 byte array.
     * Avoids constructing an intermediate String from the entire input.
     * The returned tree may retain references to {@code bytes} through
     * deferred strings until they are materialized; callers reusing or pooling
     * the array must not mutate it until after the parsed value is consumed.
     */
    public static JqValue parse(byte[] bytes) {
        java.util.Objects.requireNonNull(bytes, "bytes");
        return parse(bytes, 0, bytes.length);
    }

    /**
     * Parse a JSON value from a region of a UTF-8 byte array.
     * The returned tree may retain references to {@code bytes} through
     * deferred strings until they are materialized; callers reusing or pooling
     * the array must not mutate it until after the parsed value is consumed.
     */
    public static JqValue parse(byte[] bytes, int offset, int length) {
        java.util.Objects.requireNonNull(bytes, "bytes");
        java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
        int end = offset + length;
        int docStart = offset;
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
        reader.base = docStart;
        JqValue result = parseValueBytes(reader, 0);
        setSourceLength(result, length);
        return result;
    }

    static JsonByteReader newStreamRecordReader(ParseOptions strictOptions) {
        var reader = new JsonByteReader(null, 0, 0);
        if (strictOptions != null) {
            reader.strict = true;
            reader.maxDepth = strictOptions.maxDepth();
            reader.maxNumberLength = strictOptions.maxNumberLength();
            reader.maxNumberScale = strictOptions.maxNumberScale();
            reader.maxStringLength = strictOptions.maxStringLength();
            reader.maxKeyLength = strictOptions.maxKeyLength();
            reader.setDuplicatePolicy(strictOptions.duplicatePolicy());
            reader.loneReplace = strictOptions.loneSurrogatePolicy() == ParseOptions.LoneSurrogatePolicy.REPLACE;
        }
        return reader;
    }

    static JqValue parseStreamRecordLenient(JsonByteReader reader, byte[] bytes) {
        int offset = 0;
        int end = bytes.length;
        while (offset < end && isWsByte(bytes[offset])) offset++;
        if (end - offset >= 3 && (bytes[offset] & 0xFF) == 0xEF
                && (bytes[offset + 1] & 0xFF) == 0xBB && (bytes[offset + 2] & 0xFF) == 0xBF) {
            offset += 3;
            while (offset < end && isWsByte(bytes[offset])) offset++;
        }
        reader.reset(bytes, offset, end);
        reader.base = 0;
        try {
            JqValue result = parseValueBytes(reader, 0);
            setSourceLength(result, bytes.length);
            return result;
        } finally {
            reader.clearInput();
        }
    }

    static JqValue parseStreamRecordStrict(JsonByteReader reader, byte[] bytes, ParseOptions options) {
        checkRecordSize(bytes, 0, bytes.length, options);
        validateStrictInput(bytes, 0, bytes.length, options);
        reader.strict = true;
        reader.maxDepth = options.maxDepth();
        reader.maxNumberLength = options.maxNumberLength();
        reader.maxNumberScale = options.maxNumberScale();
        reader.maxStringLength = options.maxStringLength();
        reader.maxKeyLength = options.maxKeyLength();
        reader.setDuplicatePolicy(options.duplicatePolicy());
        reader.loneReplace = options.loneSurrogatePolicy() == ParseOptions.LoneSurrogatePolicy.REPLACE;
        int offset = 0;
        int end = bytes.length;
        int docStart = 0;
        while (offset < end && isWsByte(bytes[offset])) offset++;
        if (offset >= end) return JqNull.NULL;
        if (end - offset >= 3 && (bytes[offset] & 0xFF) == 0xEF
                && (bytes[offset + 1] & 0xFF) == 0xBB && (bytes[offset + 2] & 0xFF) == 0xBF) {
            if (options.bomPolicy() == ParseOptions.BomPolicy.REJECT) {
                throw JsonDiagnostics.error(bytes, docStart, end, offset,
                        "Byte-order mark (BOM) rejected", null);
            }
            offset += 3;
            while (offset < end && isWsByte(bytes[offset])) offset++;
        }
        if (offset >= end) return JqNull.NULL;
        reader.reset(bytes, offset, end);
        reader.base = 0;
        try {
            JqValue result = parseValueBytes(reader, 0);
            reader.skipWs();
            if (reader.pos < reader.end) {
                throw JsonDiagnostics.error(bytes, 0, end, reader.pos,
                        "Unexpected trailing content after JSON value", "end of input");
            }
            setSourceLength(result, bytes.length);
            return result;
        } finally {
            reader.clearInput();
        }
    }

    /**
     * Parse a stream of whitespace-separated JSON values from an {@link InputStream}
     * without calling {@code readAllBytes()} on the whole stream.
     *
     * <p>Does not close {@code in}. For bounded-memory incremental processing of
     * large streams, use {@link #stream(InputStream)} instead.</p>
     *
     * @throws IOException if reading from the stream fails
     */
    public static List<JqValue> parseAll(InputStream in) throws IOException {
        java.util.Objects.requireNonNull(in, "in");
        var results = new ArrayList<JqValue>();
        var reader = new JsonStreamReader(in, null, false, JsonStreamReader.DEFAULT_BUFFER_SIZE);
        JqValue value;
        while ((value = reader.nextValue()) != null) {
            results.add(value);
        }
        return results;
    }

    /**
     * Strictly parse a stream of whitespace-separated or concatenated JSON values
     * from an {@link InputStream} with {@link ParseOptions#defaults()}.
     * Does not close {@code in}.
     *
     * @throws IOException if reading from the stream fails
     */
    public static List<JqValue> parseAllStrict(InputStream in) throws IOException {
        return parseAllStrict(in, ParseOptions.defaults());
    }

    /**
     * Strictly parse a stream of whitespace-separated or concatenated JSON values
     * from an {@link InputStream} with explicit {@link ParseOptions} without
     * buffering the entire stream via {@code readAllBytes()}. Does not close
     * {@code in}. {@link ParseOptions#maxRecordSize()} applies per record.
     *
     * @throws IOException if reading from the stream fails
     */
    public static List<JqValue> parseAllStrict(InputStream in, ParseOptions options) throws IOException {
        java.util.Objects.requireNonNull(in, "in");
        java.util.Objects.requireNonNull(options, "options");
        var results = new ArrayList<JqValue>();
        var reader = new JsonStreamReader(in, options, false, JsonStreamReader.DEFAULT_BUFFER_SIZE);
        JqValue value;
        while ((value = reader.nextValue()) != null) {
            results.add(value);
        }
        return results;
    }

    /**
     * Open a lenient streaming JSON reader over an {@link InputStream} of
     * NDJSON / whitespace-separated / concatenated JSON values using a
     * reusable sliding buffer (O(single-record) memory, no {@code readAllBytes()}).
     */
    public static JsonStreamReader stream(InputStream in) {
        return new JsonStreamReader(in, null, false, JsonStreamReader.DEFAULT_BUFFER_SIZE);
    }

    /**
     * Open a strict streaming JSON reader over an {@link InputStream} of
     * NDJSON / concatenated JSON values with {@link ParseOptions#defaults()}.
     */
    public static JsonStreamReader streamStrict(InputStream in) {
        return streamStrict(in, ParseOptions.defaults());
    }

    /**
     * Open a strict streaming JSON reader over an {@link InputStream} of
     * NDJSON / concatenated JSON values with explicit {@link ParseOptions}.
     */
    public static JsonStreamReader streamStrict(InputStream in, ParseOptions options) {
        java.util.Objects.requireNonNull(options, "options");
        return new JsonStreamReader(in, options, false, JsonStreamReader.DEFAULT_BUFFER_SIZE);
    }

    /**
     * Open a lenient newline-delimited JSON (JSON Lines / NDJSON) reader over
     * {@code in}. Every raw {@code '\n'} (or {@code "\r\n"}) ends a record and
     * blank lines are skipped; damaged lines are consumed before parsing so
     * subsequent calls continue on the next line (#345).
     */
    public static JsonStreamReader streamLines(InputStream in) {
        return new JsonStreamReader(in, null, JsonStreamReader.MODE_LINES,
                JsonStreamReader.DEFAULT_BUFFER_SIZE);
    }

    /**
     * Open a strict newline-delimited JSON (JSON Lines / NDJSON) reader over
     * {@code in} with {@link ParseOptions#defaults()}. A damaged or truncated
     * line is consumed, reports its own 1-based line number, and the next call
     * resumes cleanly on the following line (#345).
     */
    public static JsonStreamReader streamLinesStrict(InputStream in) {
        return streamLinesStrict(in, ParseOptions.defaults());
    }

    /**
     * Open a strict newline-delimited JSON (JSON Lines / NDJSON) reader over
     * {@code in} with explicit {@link ParseOptions}. A damaged or truncated
     * line is consumed, reports its own 1-based line number, and the next call
     * resumes cleanly on the following line (#345).
     */
    public static JsonStreamReader streamLinesStrict(InputStream in, ParseOptions options) {
        java.util.Objects.requireNonNull(options, "options");
        return new JsonStreamReader(in, options, JsonStreamReader.MODE_LINES,
                JsonStreamReader.DEFAULT_BUFFER_SIZE);
    }

    /**
     * Open a lenient streaming JSON reader over the elements of a single
     * top-level JSON array ({@code [elem0, elem1, ...]}) in O(single-element)
     * memory without buffering the full array.
     */
    public static JsonStreamReader streamArray(InputStream in) {
        return new JsonStreamReader(in, null, true, JsonStreamReader.DEFAULT_BUFFER_SIZE);
    }

    /**
     * Open a strict streaming JSON reader over the elements of a single
     * top-level JSON array with {@link ParseOptions#defaults()}.
     */
    public static JsonStreamReader streamArrayStrict(InputStream in) {
        return streamArrayStrict(in, ParseOptions.defaults());
    }

    /**
     * Open a strict streaming JSON reader over the elements of a single
     * top-level JSON array with explicit {@link ParseOptions}.
     */
    public static JsonStreamReader streamArrayStrict(InputStream in, ParseOptions options) {
        java.util.Objects.requireNonNull(options, "options");
        return new JsonStreamReader(in, options, true, JsonStreamReader.DEFAULT_BUFFER_SIZE);
    }

    /**
     * Parse a stream of whitespace-separated JSON values from a UTF-8 byte array.
     * Returned values may retain references to {@code bytes} through deferred
     * strings; callers reusing or pooling the array must not mutate it until
     * after the parsed values are consumed.
     */
    public static List<JqValue> parseAll(byte[] bytes) {
        java.util.Objects.requireNonNull(bytes, "bytes");
        return parseAll(bytes, 0, bytes.length);
    }

    /**
     * Parse a stream of whitespace-separated JSON values from a region of a UTF-8 byte array.
     * Returned values may retain references to {@code bytes} through deferred
     * strings; callers reusing or pooling the array must not mutate it until
     * after the parsed values are consumed.
     */
    public static List<JqValue> parseAll(byte[] bytes, int offset, int length) {
        java.util.Objects.requireNonNull(bytes, "bytes");
        java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
        var results = new ArrayList<JqValue>();
        int start = offset;
        int end = offset + length;
        if (end - start >= 3 && bytes[start] == (byte) 0xEF
                && bytes[start + 1] == (byte) 0xBB && bytes[start + 2] == (byte) 0xBF) {
            start += 3;
        }
        var reader = new JsonByteReader(bytes, start, end);
        reader.base = start;
        while (true) {
            reader.skipWs();
            if (reader.pos >= reader.end) break;
            int startPos = reader.pos;
            JqValue value = parseValueBytes(reader, 0);
            if (reader.pos == startPos) {
                throw JsonDiagnostics.error(bytes, start, end, startPos,
                        "Invalid JSON value", "a JSON value");
            }
            setSourceLength(value, reader.pos - startPos);
            results.add(value);
        }
        return results;
    }

    /**
     * Strictly parse a stream of whitespace-separated or concatenated UTF-8 JSON
     * values using {@link ParseOptions#defaults()}.
     */
    public static List<JqValue> parseAllStrict(byte[] bytes) {
        return parseAllStrict(bytes, ParseOptions.defaults());
    }

    /**
     * Strictly parse a stream of whitespace-separated or concatenated UTF-8 JSON
     * values with explicit {@link ParseOptions}.
     */
    public static List<JqValue> parseAllStrict(byte[] bytes, ParseOptions options) {
        java.util.Objects.requireNonNull(bytes, "bytes");
        return parseAllStrict(bytes, 0, bytes.length, options);
    }

    /**
     * Strictly parse a stream of whitespace-separated or concatenated UTF-8 JSON
     * values from a byte slice using {@link ParseOptions#defaults()}.
     */
    public static List<JqValue> parseAllStrict(byte[] bytes, int offset, int length) {
        return parseAllStrict(bytes, offset, length, ParseOptions.defaults());
    }

    /**
     * Strictly parse a stream of whitespace-separated or concatenated UTF-8 JSON
     * values from a byte slice with explicit {@link ParseOptions}.
     * Leading BOM policy applies once at slice start; mid-stream BOMs are rejected.
     * {@link ParseOptions#maxRecordSize()} applies per individual record.
     */
    public static List<JqValue> parseAllStrict(byte[] bytes, int offset, int length,
                                               ParseOptions options) {
        java.util.Objects.requireNonNull(bytes, "bytes");
        java.util.Objects.requireNonNull(options, "options");
        java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
        validateStrictInput(bytes, offset, length, options);
        return parseAllStrictValidated(bytes, offset, length, options);
    }

    private static List<JqValue> parseAllStrictValidated(byte[] bytes, int offset, int length,
                                                         ParseOptions options) {
        int end = offset + length;
        int docStart = offset;
        int p = offset;
        while (p < end && isWsByte(bytes[p])) p++;
        if (p >= end) return new ArrayList<>(0);
        if (end - p >= 3 && (bytes[p] & 0xFF) == 0xEF
                && (bytes[p + 1] & 0xFF) == 0xBB && (bytes[p + 2] & 0xFF) == 0xBF) {
            if (options.bomPolicy() == ParseOptions.BomPolicy.REJECT) {
                throw JsonDiagnostics.error(bytes, docStart, end, p,
                        "Byte-order mark (BOM) rejected", null);
            }
            p += 3;
            while (p < end && isWsByte(bytes[p])) p++;
            if (p >= end) return new ArrayList<>(0);
        }
        var reader = new JsonByteReader(bytes, p, end);
        reader.strict = true;
        reader.base = docStart;
        reader.maxDepth = options.maxDepth();
        reader.maxNumberLength = options.maxNumberLength();
        reader.maxNumberScale = options.maxNumberScale();
        reader.maxStringLength = options.maxStringLength();
        reader.maxKeyLength = options.maxKeyLength();
        reader.setDuplicatePolicy(options.duplicatePolicy());
        reader.loneReplace = options.loneSurrogatePolicy() == ParseOptions.LoneSurrogatePolicy.REPLACE;
        long maxRec = options.maxRecordSize();
        var results = new ArrayList<JqValue>();
        while (true) {
            reader.skipWs();
            if (reader.pos >= reader.end) break;
            int startPos = reader.pos;
            byte lead = bytes[startPos];
            JqValue value = parseValueBytes(reader, 0);
            int recLen = reader.pos - startPos;
            if (recLen == 0) {
                throw JsonDiagnostics.error(bytes, docStart, end, startPos,
                        "Invalid JSON value", "a JSON value");
            }
            // Match JsonStreamReader framing: scalars (numbers/booleans/null) cannot run
            // straight into another scalar token without whitespace or a container/string opener.
            if (lead != '{' && lead != '[' && lead != '"' && reader.pos < reader.end) {
                byte next = bytes[reader.pos];
                if (!isWsByte(next) && next != '{' && next != '[' && next != '"') {
                    throw JsonDiagnostics.error(bytes, docStart, end, reader.pos,
                            "Unexpected trailing content after JSON value", "end of input");
                }
            }
            if (maxRec >= 0 && recLen > maxRec) {
                throw JsonDiagnostics.error(bytes, docStart, end, startPos + (int) maxRec,
                        "Record size " + recLen + " exceeds maximum " + maxRec);
            }
            setSourceLength(value, recLen);
            results.add(value);
        }
        return results;
    }

    private static boolean isWsByte(byte b) {
        return b == ' ' || b == '\n' || b == '\r' || b == '\t';
    }

    // tryShareKeys removed — replaced by JsonByteReader.findSharedKeys() with 16-entry schema cache

    /** Set source byte length on root values for cache weighing. No-op for scalars and singletons. */
    private static void setSourceLength(JqValue value, int length) {
        if (value instanceof JqObject obj && obj != JqObject.EMPTY) obj.setSourceLengthBytes(length);
        else if (value instanceof JqArray arr && arr != JqArray.EMPTY) arr.setSourceLengthBytes(length);
    }

    // ========================================================================
    //  JqDocument (primitive long[] tape — parse once, query many)
    // ========================================================================

    /**
     * Leniently parse UTF-8 JSON bytes into a tape-backed {@link JqDocument}
     * without allocating per-node {@link JqValue} objects.
     *
     * <p>Zero-copy over {@code bytes}: the returned document may retain
     * references to the array, and values materialized from it may retain them
     * too, so callers reusing or pooling the array must not mutate it until
     * after the document and any values materialized from it are consumed.
     * Ideal when executing multiple queries via
     * {@link io.hyperfoil.tools.jjq.JqProgram#apply(JqDocument)}.</p>
     */
    public static JqDocument parseDocument(byte[] bytes) {
        java.util.Objects.requireNonNull(bytes, "bytes");
        return TapeParser.parseLenient(bytes, 0, bytes.length);
    }

    /**
     * Leniently parse a UTF-8 JSON byte slice into a {@link JqDocument}.
     * Zero-copy over {@code bytes}: callers reusing or pooling the array must
     * not mutate it until after the document and any values materialized from
     * it are consumed.
     */
    public static JqDocument parseDocument(byte[] bytes, int offset, int length) {
        java.util.Objects.requireNonNull(bytes, "bytes");
        java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
        return TapeParser.parseLenient(bytes, offset, length);
    }

    /** Leniently parse a JSON string into a {@link JqDocument}. */
    public static JqDocument parseDocument(String json) {
        java.util.Objects.requireNonNull(json, "json");
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        return TapeParser.parseLenient(bytes, 0, bytes.length);
    }

    /**
     * Leniently parse UTF-8 JSON from an {@link InputStream} into a {@link JqDocument}.
     * Does not close {@code in}.
     */
    public static JqDocument parseDocument(InputStream in) throws IOException {
        java.util.Objects.requireNonNull(in, "in");
        byte[] bytes = in.readAllBytes();
        return TapeParser.parseLenient(bytes, 0, bytes.length);
    }

    /**
     * Leniently parse UTF-8 JSON from a {@link ByteBuffer} into a {@link JqDocument}.
     * Reads from {@code buf.position()} to {@code buf.limit()} and advances the
     * buffer position to its limit. Copies into an owned array so reusing or
     * compacting {@code buf} never corrupts tape slices.
     */
    public static JqDocument parseDocument(ByteBuffer buf) {
        byte[] bytes = readByteBuffer(buf, -1L);
        return TapeParser.parseLenient(bytes, 0, bytes.length);
    }

    /**
     * Strictly parse UTF-8 JSON bytes into a {@link JqDocument} with default options.
     * Zero-copy over {@code bytes}: callers reusing or pooling the array must
     * not mutate it until after the document and any values materialized from
     * it are consumed.
     */
    public static JqDocument parseDocumentStrict(byte[] bytes) {
        return parseDocumentStrict(bytes, ParseOptions.defaults());
    }

    /**
     * Strictly parse UTF-8 JSON bytes into a {@link JqDocument} with configurable options.
     * Zero-copy over {@code bytes}: callers reusing or pooling the array must
     * not mutate it until after the document and any values materialized from
     * it are consumed.
     */
    public static JqDocument parseDocumentStrict(byte[] bytes, ParseOptions options) {
        java.util.Objects.requireNonNull(bytes, "bytes");
        java.util.Objects.requireNonNull(options, "options");
        checkRecordSize(bytes, 0, bytes.length, options);
        return TapeParser.parseStrict(bytes, 0, bytes.length, options);
    }

    /**
     * Strictly parse a UTF-8 JSON byte slice into a {@link JqDocument} with default options.
     * Zero-copy over {@code bytes}: callers reusing or pooling the array must
     * not mutate it until after the document and any values materialized from
     * it are consumed.
     */
    public static JqDocument parseDocumentStrict(byte[] bytes, int offset, int length) {
        return parseDocumentStrict(bytes, offset, length, ParseOptions.defaults());
    }

    /**
     * Strictly parse a UTF-8 JSON byte slice into a {@link JqDocument}.
     * Zero-copy over {@code bytes}: callers reusing or pooling the array must
     * not mutate it until after the document and any values materialized from
     * it are consumed.
     */
    public static JqDocument parseDocumentStrict(byte[] bytes, int offset, int length,
                                                 ParseOptions options) {
        java.util.Objects.requireNonNull(bytes, "bytes");
        java.util.Objects.requireNonNull(options, "options");
        java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
        checkRecordSize(bytes, offset, length, options);
        return TapeParser.parseStrict(bytes, offset, length, options);
    }

    /** Strictly parse a JSON string into a {@link JqDocument} with default options. */
    public static JqDocument parseDocumentStrict(String json) {
        return parseDocumentStrict(json, ParseOptions.defaults());
    }

    /** Strictly parse a JSON string into a {@link JqDocument}. */
    public static JqDocument parseDocumentStrict(String json, ParseOptions options) {
        java.util.Objects.requireNonNull(json, "json");
        java.util.Objects.requireNonNull(options, "options");
        long maxRec = options.maxRecordSize();
        if (maxRec >= 0 && json.length() > maxRec) {
            throw recordSizeStreamError(maxRec);
        }
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        long scan = scanQmarkAndPrintableSwar(bytes);
        int qCount = (int) (scan >>> 1);
        boolean provenPrintableAscii = (scan & 1L) != 0;
        if (qCount > 0 && qCount != countQuestionMarks(json)) {
            bytes = handleUnpairedSurrogates(json, options);
            provenPrintableAscii = false;
        }
        checkRecordSize(bytes, 0, bytes.length, options);
        if (!provenPrintableAscii && options.nulPolicy() == ParseOptions.NulPolicy.REJECT) {
            int nul = json.indexOf('\0');
            if (nul >= 0) {
                throw nulCharError(json, nul);
            }
        }
        return TapeParser.parseStrictValidated(bytes, options, provenPrintableAscii);
    }

    /**
     * Strictly parse UTF-8 JSON from an {@link InputStream} into a {@link JqDocument}
     * with default options. Does not close {@code in}.
     */
    public static JqDocument parseDocumentStrict(InputStream in) throws IOException {
        return parseDocumentStrict(in, ParseOptions.defaults());
    }

    /**
     * Strictly parse UTF-8 JSON from an {@link InputStream} into a {@link JqDocument}
     * with explicit options. Does not close {@code in}.
     */
    public static JqDocument parseDocumentStrict(InputStream in, ParseOptions options) throws IOException {
        java.util.Objects.requireNonNull(in, "in");
        java.util.Objects.requireNonNull(options, "options");
        byte[] bytes = readBoundedStream(in, options.maxRecordSize());
        return TapeParser.parseStrict(bytes, 0, bytes.length, options);
    }

    /**
     * Strictly parse UTF-8 JSON from a {@link ByteBuffer} into a {@link JqDocument}
     * with default options. Reads from {@code buf.position()} to {@code buf.limit()}
     * and advances the buffer position to its limit.
     */
    public static JqDocument parseDocumentStrict(ByteBuffer buf) {
        return parseDocumentStrict(buf, ParseOptions.defaults());
    }

    /**
     * Strictly parse UTF-8 JSON from a {@link ByteBuffer} into a {@link JqDocument}
     * with explicit options. Reads from {@code buf.position()} to {@code buf.limit()}
     * and advances the buffer position to its limit (enforcing
     * {@link ParseOptions#maxRecordSize()} before copying).
     */
    public static JqDocument parseDocumentStrict(ByteBuffer buf, ParseOptions options) {
        java.util.Objects.requireNonNull(options, "options");
        byte[] bytes = readByteBuffer(buf, options.maxRecordSize());
        return TapeParser.parseStrict(bytes, 0, bytes.length, options);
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
        java.util.Objects.requireNonNull(bytes, "bytes");
        java.util.Objects.requireNonNull(options, "options");
        java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
        return StrictByteValidator.validate(bytes, offset, length, options);
    }

    /** @hidden */
    public static boolean hasActiveStrictKernel() {
        return StrictByteValidator.hasActiveStrictKernel();
    }

    /** @hidden */
    public static boolean hasActiveMinifyKernel() {
        return JsonMinifier.hasActiveKernel();
    }

    /**
     * Strip JSON whitespace ({@code ' '}, {@code '\t'}, {@code '\n'},
     * {@code '\r'}) outside quoted strings, returning a compact UTF-8 byte
     * array.
     *
     * <p>Preserves all string interiors and non-whitespace tokens verbatim
     * without building a parse tree or tape (no number, escape, or
     * duplicate-key rewriting). Accelerates via AVX-512
     * {@code ByteVector.compress} ({@code vpcompressb}) when {@code jjq-vector}
     * is on the classpath.</p>
     *
     * @param json UTF-8 JSON bytes
     * @return minified UTF-8 JSON bytes
     * @throws JsonParseException if the input ends inside an unterminated string
     */
    public static byte[] minify(byte[] json) {
        java.util.Objects.requireNonNull(json, "json");
        return JsonMinifier.minifyToBytes(json, 0, json.length);
    }

    /**
     * Slice variant of {@link #minify(byte[])}.
     *
     * @param json   UTF-8 JSON buffer
     * @param offset start offset (inclusive)
     * @param length slice length in bytes
     * @return minified UTF-8 JSON bytes
     * @throws JsonParseException if the slice ends inside an unterminated string
     */
    public static byte[] minify(byte[] json, int offset, int length) {
        return JsonMinifier.minifyToBytes(json, offset, length);
    }

    /**
     * Zero-allocation byte-to-byte JSON whitespace minifier. Writes minified
     * bytes into {@code dst[dstOffset ..)} and returns the number of bytes
     * written. Supports in-place compaction when {@code src == dst} and
     * {@code dstOffset <= srcOffset}. Bytes in
     * {@code dst[dstOffset + written .. dstOffset + length)} may be overwritten
     * as vector scratch space; bytes outside {@code dst[dstOffset .. dstOffset + length)}
     * are never modified.
     *
     * @param src       input UTF-8 JSON buffer
     * @param srcOffset start offset in {@code src} (inclusive)
     * @param length    slice length in bytes
     * @param dst       destination buffer with at least {@code length} bytes available from {@code dstOffset}
     * @param dstOffset start offset in {@code dst} (inclusive)
     * @return number of bytes written
     * @throws JsonParseException if the slice ends inside an unterminated string
     */
    public static int minify(byte[] src, int srcOffset, int length, byte[] dst, int dstOffset) {
        return JsonMinifier.minify(src, srcOffset, length, dst, dstOffset);
    }

    /**
     * Minify {@code json[offset .. offset + length)} directly into {@code out}
     * without allocating an intermediate byte array.
     *
     * @param json   UTF-8 JSON buffer
     * @param offset start offset (inclusive)
     * @param length slice length in bytes
     * @param out    destination buffer
     * @throws JsonParseException if the slice ends inside an unterminated string
     */
    public static void minify(byte[] json, int offset, int length, ByteOutput out) {
        JsonMinifier.minifyInto(json, offset, length, out);
    }

    /** @hidden */
    public static boolean strictValidateCanonical(byte[] bytes, int offset, int length, ParseOptions options) {
        java.util.Objects.requireNonNull(bytes, "bytes");
        java.util.Objects.requireNonNull(options, "options");
        java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
        return StrictByteValidator.validateCanonical(bytes, offset, length, options);
    }

    /** @hidden */
    public static JqDocument tryParseDocumentStrictFast(byte[] bytes, int offset, int length) {
        return TapeParser.tryParseStrictFast(bytes, offset, length);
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

    /** @hidden */
    public static JqValue keysUnsortedFromBytes(byte[] bytes, int offset, int length,
                                                byte[][] prefixFields, int[] prefixIndices) {
        return JsonByteSkipper.extractKeysUnsorted(bytes, offset, length, prefixFields, prefixIndices);
    }

    /** @hidden */
    public static JqValue typeFromBytes(byte[] bytes, int offset, int length,
                                        byte[][] prefixFields, int[] prefixIndices) {
        return JsonByteSkipper.extractType(bytes, offset, length, prefixFields, prefixIndices);
    }

    /** @hidden */
    public static JqValue hasFromBytes(byte[] bytes, int offset, int length,
                                       byte[][] prefixFields, int[] prefixIndices,
                                       byte[] targetKey, int targetIndex) {
        return JsonByteSkipper.extractHas(bytes, offset, length,
                prefixFields, prefixIndices, targetKey, targetIndex);
    }

    /** @hidden */
    public static JqValue extractCollectSelect(byte[] bytes, int offset, int length,
                                               byte[][] prefixFields, int[] prefixIndices,
                                               byte[][] predFields, int[] predIndices,
                                               int predOp, JqValue predConst, byte[] predStringBytes,
                                               byte[][] tailFields, int[] tailIndices,
                                               String[] outKeys, byte[][] srcFields) {
        return JsonByteSkipper.extractCollectSelect(bytes, offset, length,
                prefixFields, prefixIndices, predFields, predIndices, predOp, predConst, predStringBytes,
                tailFields, tailIndices, outKeys, srcFields);
    }

    /** @hidden */
    public static JqValue extractCollectReduce(byte[] bytes, int offset, int length,
                                               byte[][] prefixFields, int[] prefixIndices,
                                               byte[][] predFields, int[] predIndices,
                                               int predOp, JqValue predConst, byte[] predStringBytes,
                                               byte[][] tailFields, int[] tailIndices,
                                               int reduceOp) {
        return JsonByteSkipper.extractCollectReduce(bytes, offset, length,
                prefixFields, prefixIndices, predFields, predIndices, predOp, predConst, predStringBytes,
                tailFields, tailIndices, reduceOp);
    }

    /** @hidden */
    public static JqValue extractPath(JqDocument doc, byte[][] fieldSteps, int[] indexSteps) {
        return TapeNavigator.extractPath(doc, fieldSteps, indexSteps);
    }

    /** @hidden */
    public static JqValue extractCollectField(JqDocument doc,
                                              byte[][] prefixFields, int[] prefixIndices,
                                              byte[][] tailFields, int[] tailIndices) {
        return TapeNavigator.extractCollectField(doc, prefixFields, prefixIndices, tailFields, tailIndices);
    }

    /** @hidden */
    public static JqValue extractObjectFields(JqDocument doc,
                                              byte[][] prefixFields, int[] prefixIndices,
                                              String[] outKeys, byte[][] srcFields) {
        return TapeNavigator.extractObjectFields(doc, prefixFields, prefixIndices, outKeys, srcFields);
    }

    /** @hidden */
    public static JqValue extractCollectObject(JqDocument doc,
                                               byte[][] prefixFields, int[] prefixIndices,
                                               String[] outKeys, byte[][] srcFields) {
        return TapeNavigator.extractCollectObject(doc, prefixFields, prefixIndices, outKeys, srcFields);
    }

    /** @hidden */
    public static JqValue lengthFromDocument(JqDocument doc, byte[][] prefixFields, int[] prefixIndices) {
        return TapeNavigator.extractLength(doc, prefixFields, prefixIndices);
    }

    /** @hidden */
    public static JqValue keysFromDocument(JqDocument doc, byte[][] prefixFields, int[] prefixIndices) {
        return TapeNavigator.extractKeys(doc, prefixFields, prefixIndices, true);
    }

    /** @hidden */
    public static JqValue keysUnsortedFromDocument(JqDocument doc, byte[][] prefixFields, int[] prefixIndices) {
        return TapeNavigator.extractKeys(doc, prefixFields, prefixIndices, false);
    }

    /** @hidden */
    public static JqValue typeFromDocument(JqDocument doc, byte[][] prefixFields, int[] prefixIndices) {
        return TapeNavigator.extractType(doc, prefixFields, prefixIndices);
    }

    /** @hidden */
    public static JqValue hasFromDocument(JqDocument doc, byte[][] prefixFields, int[] prefixIndices,
                                          byte[] targetKey, int targetIndex) {
        return TapeNavigator.extractHas(doc, prefixFields, prefixIndices, targetKey, targetIndex);
    }

    /** @hidden */
    public static JqValue extractCollectSelect(JqDocument doc,
                                               byte[][] prefixFields, int[] prefixIndices,
                                               byte[][] predFields, int[] predIndices,
                                               int predOp, JqValue predConst, byte[] predStringBytes,
                                               byte[][] tailFields, int[] tailIndices,
                                               String[] outKeys, byte[][] srcFields) {
        return TapeNavigator.extractCollectSelect(doc,
                prefixFields, prefixIndices, predFields, predIndices, predOp, predConst, predStringBytes,
                tailFields, tailIndices, outKeys, srcFields);
    }

    /** @hidden */
    public static JqValue extractCollectReduce(JqDocument doc,
                                               byte[][] prefixFields, int[] prefixIndices,
                                               byte[][] predFields, int[] predIndices,
                                               int predOp, JqValue predConst, byte[] predStringBytes,
                                               byte[][] tailFields, int[] tailIndices,
                                               int reduceOp) {
        return TapeNavigator.extractCollectReduce(doc,
                prefixFields, prefixIndices, predFields, predIndices, predOp, predConst, predStringBytes,
                tailFields, tailIndices, reduceOp);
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
            case '\'' -> throw singleQuoteError(r);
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
            case 't' -> { expectTrue(r); yield JqBoolean.TRUE; }
            case 'f' -> { expectFalse(r); yield JqBoolean.FALSE; }
            case 'n' -> { expectNull(r); yield JqNull.NULL; }
            case 'N' -> throw strictError(r, "NaN is not valid JSON");
            case 'I' -> throw strictError(r, "Infinity is not valid JSON");
            default -> parseNumberBytes(r);
        };
    }

    private static JqValue parseArrayBytes(JsonByteReader r, int depth) {
        depth++;
        if (depth > r.maxDepth) throw readerError(r, "Exceeds depth limit for parsing");
        r.pos++; // skip '['
        r.skipWs();

        if (r.pos < r.end && r.data[r.pos] == ']') {
            r.pos++;
            return JqArray.EMPTY;
        }
        if (r.pos >= r.end) {
            if (r.strict) throw strictError(r, "Unterminated array");
            return JqArray.ofExactRaw(new Object[]{JqNull.NULL});
        }
        if (r.data[r.pos] == '[') {
            return parseNestedArrayBytes(r, depth);
        }

        // Fast path for 1- and 2-element arrays (avoids allocating and discarding Object[8]).
        JqValue v0 = parseValueBytes(r, depth);
        r.skipWs();
        if (r.pos >= r.end || r.data[r.pos] == ']') {
            if (r.pos >= r.end) {
                if (r.strict) throw strictError(r, "Unterminated array");
            } else r.pos++;
            return JqArray.ofExactRaw(new Object[]{v0});
        }
        if (r.strict && r.data[r.pos] != ',') {
            throw strictError(r, "Expected ',' or ']' in array");
        }
        r.pos++;
        JqValue v1 = parseValueBytes(r, depth);
        r.skipWs();
        if (r.pos >= r.end || r.data[r.pos] == ']') {
            if (r.pos >= r.end) {
                if (r.strict) throw strictError(r, "Unterminated array");
            } else r.pos++;
            return JqArray.ofExactRaw(new Object[]{v0, v1});
        }
        return parseArrayRestBytes(r, depth, v0, v1);
    }

    private static JqValue parseArrayRestBytes(JsonByteReader r, int depth, JqValue v0, JqValue v1) {
        Object[] elems = new Object[8];
        elems[0] = v0;
        elems[1] = v1;
        int count = 2;
        while (r.pos < r.end && r.data[r.pos] != ']') {
            if (r.strict && r.data[r.pos] != ',') {
                throw strictError(r, "Expected ',' or ']' in array");
            }
            r.pos++;
            if (count >= elems.length) {
                elems = java.util.Arrays.copyOf(elems, elems.length * 2);
            }
            elems[count++] = parseValueBytes(r, depth);
            r.skipWs();
        }
        if (r.pos >= r.end) {
            if (r.strict) throw strictError(r, "Unterminated array");
        } else r.pos++;
        return JqArray.ofRaw(elems, count);
    }

    /** Iterative handler for directly nested {@code [[...]]} arrays (guards against deep stack recursion). */
    private static JqValue parseNestedArrayBytes(JsonByteReader r, int depth) {
        ArrayDeque<Object[]> stack = new ArrayDeque<>();
        int[] stackCounts = new int[16];
        int stackDepth = 0;
        stack.push(new Object[8]);
        stackCounts[stackDepth++] = 0;

        while (r.pos < r.end && r.data[r.pos] == '[') {
            depth++;
            if (depth > r.maxDepth) throw readerError(r, "Exceeds depth limit for parsing");
            r.pos++;
            r.skipWs();

            if (r.pos < r.end && r.data[r.pos] == ']') {
                r.pos++;
                return unwindArrayStackBytes(stack, stackCounts, stackDepth, JqArray.EMPTY, r, depth);
            }
            if (r.pos >= r.end) {
                if (r.strict) throw strictError(r, "Unterminated array");
                break;
            }
            if (r.data[r.pos] == '[') {
                if (stackDepth >= stackCounts.length) stackCounts = java.util.Arrays.copyOf(stackCounts, stackCounts.length * 2);
                stack.push(new Object[8]);
                stackCounts[stackDepth++] = 0;
                continue;
            }
            break;
        }

        Object[] elems = new Object[8];
        int count = 0;
        elems[count++] = parseValueBytes(r, depth);
        r.skipWs();
        while (r.pos < r.end && r.data[r.pos] != ']') {
            if (r.strict && r.data[r.pos] != ',') {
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
        JqValue result = JqArray.ofRaw(elems, count);
        return unwindArrayStackBytes(stack, stackCounts, stackDepth, result, r, depth);
    }

    private static JqValue unwindArrayStackBytes(ArrayDeque<Object[]> stack, int[] stackCounts,
                                                  int stackDepth, JqValue result,
                                                  JsonByteReader r, int depth) {
        while (stackDepth > 0) {
            depth--;
            stackDepth--;
            Object[] elems = stack.pop();
            int count = stackCounts[stackDepth];
            if (count >= elems.length) elems = java.util.Arrays.copyOf(elems, elems.length * 2);
            elems[count++] = result;
            r.skipWs();
            while (r.pos < r.end && r.data[r.pos] != ']') {
                if (r.strict && r.data[r.pos] != ',') {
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
            result = JqArray.ofRaw(elems, count);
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
        int seed32 = DupHashSeed.SEED_32;
        for (int i = 0; i <= count; i++) {
            int hash = JqObject.mix(keys[i].hashCode() ^ seed32);
            int slot = hash & mask;
            while (grown[slot] != 0) slot = (slot + 1) & mask;
            grown[slot] = ((long) hash << 32) | (i + 1);
        }
        return grown;
    }

    private static JqObject parseObjectBytes(JsonByteReader r, int depth) {
        if (depth > r.maxDepth) throw readerError(r, "Exceeds depth limit for parsing");
        r.pos++;
        r.skipWs();
        if (r.pos < r.end && (r.data[r.pos] & 0xFF) == '}') { r.pos++; return JqObject.EMPTY; }

        JsonByteReader.KeyShape predicted = r.previousShape;
        if (predicted != null) {
            JqObject fast = tryParseObjectWithShape(r, depth, predicted);
            if (fast != null) return fast;
        }
        return parseObjectBytesGeneral(r, depth, null, null, 0);
    }

    /**
     * Speculative fast path for repeated object shapes: matches expected
     * {@code "key":} bytes directly using 1- or 2-long word compares (falling
     * back to {@code Arrays.equals} for keys > 13 bytes or whitespace before
     * {@code :}) with zero {@code String[]} allocation, zero key interning or
     * {@code ThreadLocal} L1 probes, zero duplicate-key scans, and an exact
     * pre-sized {@code JqValue[]}. Returns {@code null} only if key 0 misses
     * all promoted shapes (leaving {@code r.pos} at key 0's quote).
     */
    private static JqObject tryParseObjectWithShape(JsonByteReader r, int depth,
                                                    JsonByteReader.KeyShape predicted) {
        final byte[] d = r.data;
        final int e = r.end;
        int p = r.pos;
        if (p >= e || d[p] != '"') {
            throw readerError(r, "Expected '\"' for object key");
        }
        boolean colonConsumed = false;
        int tl0 = predicted.totalLens[0];
        if (tl0 > 0 && tl0 <= 8 && p + 8 <= e
                && (SwarUtil.loadLong(d, p) & predicted.mask0[0]) == predicted.word0[0]) {
            r.pos = p + tl0;
            colonConsumed = true;
        } else if (tl0 > 8 && tl0 <= 16 && p + tl0 <= e
                && SwarUtil.loadLong(d, p) == predicted.word0[0]
                && SwarUtil.loadLong(d, p + tl0 - 8) == predicted.word1[0]) {
            r.pos = p + tl0;
            colonConsumed = true;
        } else {
            predicted = r.matchShapeAtKey0(d, p, e, predicted);
            if (predicted == null) return null;
            colonConsumed = (r.pos == p + predicted.totalLens[0]);
        }
        final long[] w0 = predicted.word0;
        final long[] m0 = predicted.mask0;
        final long[] w1 = predicted.word1;
        final int[] tls = predicted.totalLens;
        final byte[][] raw = predicted.rawBytes;
        final int expectedLen = raw.length;
        final JqValue[] values = new JqValue[expectedLen];
        int count = 0;
        while (true) {
            if (!colonConsumed) {
                r.skipWs();
                if (r.strict && (r.pos >= e || d[r.pos] != ':')) {
                    throw strictError(r, "Expected ':' in object");
                }
                r.pos++; // skip :
            }
            values[count++] = parseValueBytes(r, depth);
            r.skipWs();
            p = r.pos;
            if (p >= e || d[p] == '}') {
                if (p >= e && r.strict) throw strictError(r, "Unterminated object");
                r.pos = p + 1;
                if (count == expectedLen) {
                    r.previousShape = predicted;
                    return JqObject.ofArrays(predicted.keys, values, count);
                }
                JqValue[] exactVals = java.util.Arrays.copyOf(values, count);
                String[] sharedKeys = r.findSharedKeys(predicted.keys, count);
                if (sharedKeys != null) {
                    return JqObject.ofArrays(sharedKeys, exactVals, count);
                }
                String[] exactKeys = java.util.Arrays.copyOf(predicted.keys, count);
                r.rememberKeys(exactKeys);
                return JqObject.ofArrays(exactKeys, exactVals, count);
            }
            if (r.strict && d[p] != ',') {
                throw strictError(r, "Expected ',' or '}' in object");
            }
            r.pos = ++p; // skip ,
            if (p < e && (d[p] & 0xFF) <= ' ') {
                r.skipWs();
                p = r.pos;
            }
            if (count < expectedLen) {
                int tl = tls[count];
                if (tl > 0) {
                    if (tl <= 8) {
                        if (p + 8 <= e && (SwarUtil.loadLong(d, p) & m0[count]) == w0[count]) {
                            r.pos = p + tl;
                            colonConsumed = true;
                            continue;
                        }
                    } else if (tl <= 16) {
                        if (p + tl <= e && SwarUtil.loadLong(d, p) == w0[count]
                                && SwarUtil.loadLong(d, p + tl - 8) == w1[count]) {
                            r.pos = p + tl;
                            colonConsumed = true;
                            continue;
                        }
                    }
                    // Fallback for >13-byte keys, whitespace before ':', or tail < 8 bytes
                    if (p >= e || d[p] != '"') {
                        throw readerError(r, "Expected '\"' for object key");
                    }
                    byte[] exp = raw[count];
                    int start = p + 1;
                    int close = start + exp.length;
                    if (close < e && d[close] == '"'
                            && java.util.Arrays.equals(d, start, close, exp, 0, exp.length)) {
                        r.pos = close + 1;
                        colonConsumed = false;
                        continue;
                    }
                }
            }
            if (p >= e || d[p] != '"') {
                throw readerError(r, "Expected '\"' for object key");
            }
            if (count == 1 && predicted.sharedKey0) {
                return parseObjectAfterKey1Mismatch(r, depth, predicted, values);
            }
            return parseObjectBytesGeneral(r, depth, predicted.keys, values, count);
        }
    }

    /**
     * Cold pivot when two promoted shapes share key 0 (e.g. polymorphic records
     * discriminated by {@code "type"}) and mismatch at key 1. Kept out of
     * {@link #tryParseObjectWithShape} so its shape/array locals stay loop-invariant.
     */
    private static JqObject parseObjectAfterKey1Mismatch(JsonByteReader r, int depth,
                                                         JsonByteReader.KeyShape missed,
                                                         JqValue[] values) {
        final byte[] d = r.data;
        final int e = r.end;
        int p = r.pos;
        JsonByteReader.KeyShape alt = r.matchShapeAtKey1(d, p, e, missed);
        if (alt == null) {
            return parseObjectBytesGeneral(r, depth, missed.keys, values, 1);
        }
        final int expectedLen = alt.rawBytes.length;
        final JqValue[] target = values.length == expectedLen
                ? values
                : java.util.Arrays.copyOf(values, expectedLen);
        final long[] w0 = alt.word0;
        final long[] m0 = alt.mask0;
        final long[] w1 = alt.word1;
        final int[] tls = alt.totalLens;
        final byte[][] raw = alt.rawBytes;
        int count = 1;
        boolean colonConsumed = (r.pos == p + tls[1]);
        while (true) {
            if (!colonConsumed) {
                r.skipWs();
                if (r.strict && (r.pos >= e || d[r.pos] != ':')) {
                    throw strictError(r, "Expected ':' in object");
                }
                r.pos++; // skip :
            }
            target[count++] = parseValueBytes(r, depth);
            r.skipWs();
            p = r.pos;
            if (p >= e || d[p] == '}') {
                if (p >= e && r.strict) throw strictError(r, "Unterminated object");
                r.pos = p + 1;
                if (count == expectedLen) {
                    r.previousShape = alt;
                    return JqObject.ofArrays(alt.keys, target, count);
                }
                JqValue[] exactVals = java.util.Arrays.copyOf(target, count);
                String[] sharedKeys = r.findSharedKeys(alt.keys, count);
                if (sharedKeys != null) {
                    return JqObject.ofArrays(sharedKeys, exactVals, count);
                }
                String[] exactKeys = java.util.Arrays.copyOf(alt.keys, count);
                r.rememberKeys(exactKeys);
                return JqObject.ofArrays(exactKeys, exactVals, count);
            }
            if (r.strict && d[p] != ',') {
                throw strictError(r, "Expected ',' or '}' in object");
            }
            r.pos = ++p; // skip ,
            if (p < e && (d[p] & 0xFF) <= ' ') {
                r.skipWs();
                p = r.pos;
            }
            if (count < expectedLen) {
                int tl = tls[count];
                if (tl > 0) {
                    if (tl <= 8) {
                        if (p + 8 <= e && (SwarUtil.loadLong(d, p) & m0[count]) == w0[count]) {
                            r.pos = p + tl;
                            colonConsumed = true;
                            continue;
                        }
                    } else if (tl <= 16) {
                        if (p + tl <= e && SwarUtil.loadLong(d, p) == w0[count]
                                && SwarUtil.loadLong(d, p + tl - 8) == w1[count]) {
                            r.pos = p + tl;
                            colonConsumed = true;
                            continue;
                        }
                    }
                    if (p >= e || d[p] != '"') {
                        throw readerError(r, "Expected '\"' for object key");
                    }
                    byte[] exp = raw[count];
                    int start = p + 1;
                    int close = start + exp.length;
                    if (close < e && d[close] == '"'
                            && java.util.Arrays.equals(d, start, close, exp, 0, exp.length)) {
                        r.pos = close + 1;
                        colonConsumed = false;
                        continue;
                    }
                }
            }
            if (p >= e || d[p] != '"') {
                throw readerError(r, "Expected '\"' for object key");
            }
            return parseObjectBytesGeneral(r, depth, alt.keys, target, count);
        }
    }

    private static JqObject parseObjectBytesGeneral(JsonByteReader r, int depth,
                                                    String[] prefixKeys, JqValue[] prefixValues,
                                                    int count) {
        String[] keys;
        JqValue[] values;
        if (prefixKeys == null) {
            keys = new String[8];
            values = new JqValue[8];
        } else {
            int cap = Math.max(8, Math.max(prefixValues.length, count + 1));
            keys = new String[cap];
            System.arraycopy(prefixKeys, 0, keys, 0, count);
            values = (prefixValues.length >= cap) ? prefixValues : java.util.Arrays.copyOf(prefixValues, cap);
        }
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
                && r.dupPolicy != JsonByteReader.DUP_TRUST_UNIQUE;
        // Caller schema hoisted out of the member loop: loop-invariant per
        // parse, so member keys pay only the null test, never a reload.
        CompiledKeys schema = r.schema;
        // Exemption candidate (issue #194): adopted at the third key from
        // previousKeys (1 field read on homogeneous arrays) or the 16-slot
        // schemaCache (for nested/rotating schemas). Because trackDup is
        // invariant per reader, every cached String[] in this reader is
        // already proven unique. One pointer compare per key while it survives.
        String[] exemptShape = null;
        while (true) {
            r.skipWs();
            if (r.pos >= r.end || (r.data[r.pos] & 0xFF) != '"') {
                throw readerError(r, "Expected '\"' for object key");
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
            int dupIdx = -1;
            if (trackDup) {
                String key = keys[count];
                // Adopt a previously validated unique schema once two keys are
                // known; check previousKeys inline first (1 field load), falling
                // back to schemaCache only on miss (rotating/nested schemas).
                if (count == 2) {
                    String[] prev = r.previousKeys;
                    if (prev != null && prev.length > 2 && prev[0] == keys[0]
                            && prev[1] == keys[1]) {
                        exemptShape = prev;
                    } else {
                        exemptShape = r.findExemptInCache(keys[0], keys[1]);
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
                        int hash = JqObject.mix(key.hashCode() ^ DupHashSeed.SEED_32);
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
                                dupIdx = idx;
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
                                dupIdx = i;
                                break;
                            }
                        }
                        if (!dup && count >= DUP_LINEAR_MAX) {
                            // Genuinely past the linear range: take the
                            // retained per-depth table when it fits, else a
                            // fresh one sized for count + 1 at <= 75% load
                            // (a late exempt divergence can have count >= 96).
                            int minCap = 128;
                            while (minCap * 3 <= (count + 1) * 4) minCap <<= 1;
                            dupSlots = r.checkoutDupTable(depth);
                            if (dupSlots == null || dupSlots.length < minCap) {
                                dupSlots = new long[minCap];
                            }
                            int mask = dupSlots.length - 1;
                            int seed32 = DupHashSeed.SEED_32;
                            for (int i = 0; i <= count; i++) {
                                int hash = JqObject.mix(keys[i].hashCode() ^ seed32);
                                int slot = hash & mask;
                                while (dupSlots[slot] != 0) slot = (slot + 1) & mask;
                                dupSlots[slot] = ((long) hash << 32) | (i + 1);
                            }
                            dupSize = count + 1;
                        }
                    }
                }
            }
            if (dup && r.dupPolicy == JsonByteReader.DUP_REJECT) {
                throw duplicateKeyError(r, keys[count], keyStart);
            }
            r.skipWs();
            if (r.strict && (r.pos >= r.end || (r.data[r.pos] & 0xFF) != ':')) {
                if (r.pos > r.end) {
                    r.pos = r.end;
                    throw readerError(r, "Unterminated string");
                }
                throw strictError(r, "Expected ':' in object");
            }
            r.pos++; // skip :
            JqValue parsed = parseValueBytes(r, depth);
            if (dup) {
                // KEEP_LAST (serde): the later value wins at the first-seen
                // key position in O(1) using dupIdx recorded during lookup.
                values[dupIdx] = parsed;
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
            return JqObject.ofArrays(sharedKeys, values, count);
        }
        String[] exactKeys = (scratch || count != keys.length) ? java.util.Arrays.copyOf(keys, count) : keys;
        r.rememberKeys(exactKeys);
        return JqObject.ofArrays(exactKeys, values, count);
    }

    /** Parse a JSON string value from bytes, returning a deferred JqString. */
    private static JqString parseStringBytes(JsonByteReader r) {
        final byte[] d = r.data;
        final int e = r.end;
        int p = r.pos + 1; // skip opening "
        int contentStart = p;

        // SWAR fast path: scan 8 bytes at a time for quote or backslash.
        // In valid UTF-8, 0x22 (") and 0x5C (\) only appear as single-byte
        // characters -- continuation bytes are 0x80-0xBF, so byte scanning is safe.
        while (p + 8 <= e) {
            long word = SwarUtil.loadLong(d, p);
            long quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
            long bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
            long anyHit = quoteHits | bsHits;
            if (anyHit != 0) {
                int idx = SwarUtil.getIndex(anyHit);
                p += idx;
                // Lowest set bit of anyHit marks the first hit; if it is not in bsHits, it is '"'.
                if ((bsHits & (anyHit & -anyHit)) == 0) {
                    if (r.maxStringLength >= 0 && p - contentStart > r.maxStringLength) {
                        throw lengthLimitError(r, contentStart - 1, p - contentStart, r.maxStringLength, false);
                    }
                    r.pos = p + 1;
                    return JqString.deferredBytes(d, contentStart, p, false);
                }
                // Must be backslash
                r.pos = p;
                return parseDeferredWithEscapesBytes(r, contentStart);
            }
            p += 8;
        }
        // Scalar tail for remaining < 8 bytes
        while (p < e) {
            byte b = d[p];
            if (b == '"') {
                if (r.maxStringLength >= 0 && p - contentStart > r.maxStringLength) {
                    throw lengthLimitError(r, contentStart - 1, p - contentStart, r.maxStringLength, false);
                }
                r.pos = p + 1;
                return JqString.deferredBytes(d, contentStart, p, false);
            }
            if (b == '\\') {
                r.pos = p;
                return parseDeferredWithEscapesBytes(r, contentStart);
            }
            p++;
        }
        r.pos = p;
        throw readerError(r, "Unterminated string");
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
            long quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
            long bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
            long anyHit = quoteHits | bsHits;
            if (anyHit == 0) {
                r.pos += 8;
                streak = 0;
                continue;
            }
            streak++;
            r.pos += SwarUtil.getIndex(anyHit);
            if ((bsHits & (anyHit & -anyHit)) == 0) {
                int contentEnd = r.pos;
                checkEscapedStringLength(r, contentStart, contentEnd);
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
                checkEscapedStringLength(r, contentStart, contentEnd);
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
        throw readerError(r, "Unterminated string");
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
                checkEscapedStringLength(r, contentStart, contentEnd);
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

    /**
     * Parse a JSON object key from bytes with fused SWAR quote/backslash scanning
     * and word-based interning ({@code w0}, {@code w1}, {@code wLast}).
     */
    private static String parseAndInternKeyBytes(JsonByteReader r) {
        final byte[] d = r.data;
        final int end = r.end;
        final int start = r.pos + 1;
        int p = start;
        if (p + 8 <= end) {
            long w0 = SwarUtil.loadLong(d, p);
            long quoteHits = SwarUtil.applyPattern(w0, SwarUtil.QUOTE_PATTERN);
            long bsHits = SwarUtil.applyPattern(w0, SwarUtil.BACKSLASH_PATTERN);
            long hit = quoteHits | bsHits;
            if (hit != 0) {
                int len = SwarUtil.getIndex(hit);
                if ((bsHits & (hit & -hit)) == 0) {
                    if (r.maxKeyLength >= 0 && len > r.maxKeyLength) {
                        throw lengthLimitError(r, start - 1, len, r.maxKeyLength, true);
                    }
                    r.pos = start + len + 1;
                    long masked = len == 0 ? 0L : (w0 & (-1L >>> (64 - (len << 3))));
                    return internShortKey(d, start, len, masked, r.readerL1());
                }
                return internKeyEscaped(r, start);
            }
            p += 8;
            while (p + 8 <= end) {
                long word = SwarUtil.loadLong(d, p);
                quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
                bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
                hit = quoteHits | bsHits;
                if (hit != 0) {
                    p += SwarUtil.getIndex(hit);
                    if ((bsHits & (hit & -hit)) == 0) {
                        if (r.maxKeyLength >= 0 && p - start > r.maxKeyLength) {
                            throw lengthLimitError(r, start - 1, p - start, r.maxKeyLength, true);
                        }
                        r.pos = p + 1;
                        return internLongKey(d, start, p, w0, r.readerL1());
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
                    if (r.maxKeyLength >= 0 && p - start > r.maxKeyLength) {
                        throw lengthLimitError(r, start - 1, p - start, r.maxKeyLength, true);
                    }
                    r.pos = p + 1;
                    return internKeyBytes(d, start, p, r.readerL1());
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
        String raw = parseStringRawBytes(r, r.maxKeyLength, true);
        // Never pin unterminated keys into static INTERN_SLOTS before caller reports error.
        if (r.pos > r.end) return raw;
        return internFieldName(raw, r.readerL1());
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
     * Intern a UTF-8 key slice using 64-bit word hashing and verification:
     * <ul>
     *   <li>Keys &lt; 8 bytes: packed {@code w0} + length uniquely identify the key</li>
     *   <li>Keys 8..24 bytes: {@code w0} (0..7), {@code w1} (8..15 if len &gt; 16), and {@code wLast} (len-8..len-1) cover all bytes without reading {@code keyBytes}</li>
     *   <li>Keys &gt; 24 bytes: {@code w0}/{@code w1}/{@code wLast} fast reject followed by {@link #matchMiddleLongs} on bytes {@code [16, len - 8)}</li>
     * </ul>
     */
    static String internKeyBytes(byte[] data, int start, int end) {
        return internKeyBytes(data, start, end, internL1());
    }

    static String internKeyBytes(byte[] data, int start, int end, InternSlot[] l1) {
        int keyLen = end - start;
        if (keyLen < 8) {
            return internShortKey(data, start, keyLen, packShortBytes(data, start, keyLen), l1);
        }
        return internLongKey(data, start, end, SwarUtil.loadLong(data, start), l1);
    }

    /** Fast path for keys < 8 bytes: w0 + keyLen uniquely identify the full key. */
    private static String internShortKey(byte[] data, int start, int keyLen, long w0, InternSlot[] l1) {
        int hash = hashShortWord(w0, keyLen);
        if (l1 != null) {
            int b = (hash & L1_BUCKET_MASK) << 1;
            InternSlot c0 = l1[b];
            if (c0 != null && c0.hash == hash && c0.qlen == keyLen && c0.w0 == w0) {
                return c0.key;
            }
            InternSlot c1 = l1[b + 1];
            if (c1 != null && c1.hash == hash && c1.qlen == keyLen && c1.w0 == w0) {
                return c1.key;
            }
        }
        return internShortKeyMiss(data, start, keyLen, w0, hash, l1);
    }

    private static String internShortKeyMiss(byte[] data, int start, int keyLen, long w0,
                                             int hash, InternSlot[] l1) {
        int firstEmpty = -1;
        for (int probe = 0; probe < INTERN_MAX_PROBES; probe++) {
            int s = (hash + probe) & INTERN_MASK;
            InternSlot slot = INTERN_SLOTS[s];
            if (slot == null) {
                firstEmpty = s;
                break;
            }
            if (slot.hash != hash || slot.qlen != keyLen || slot.w0 != w0) continue;
            if (l1 != null) storeL1(l1, hash, slot);
            return slot.key;
        }
        return insertShortKey(data, start, keyLen, w0, hash, firstEmpty, l1);
    }

    /** Out-of-line allocation/insert path for short-key L2 misses so probe hits avoid String.hashCode bloat. */
    private static String insertShortKey(byte[] data, int start, int keyLen, long w0,
                                         int hash, int firstEmpty, InternSlot[] l1) {
        String result = new String(data, start, keyLen,
                (w0 & 0x8080808080808080L) == 0L ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8);
        int hc = result.hashCode();
        int storeSlot = firstEmpty >= 0 ? firstEmpty : (hash & INTERN_MASK);
        // keyBytes is only ever read for keys > 24 bytes (w0 + keyLen uniquely identify < 8 bytes).
        InternSlot newSlot = new InternSlot(result, null, hash, hc, w0, 0L, 0L, keyLen);
        INTERN_SLOTS[storeSlot] = newSlot;
        storeJsonKeySlot(hc, hash, newSlot);
        if (l1 != null) storeL1(l1, hash, newSlot);
        return result;
    }

    /** Path for keys >= 8 bytes: w0 (0..7), w1 (8..15 if len > 16), wLast (len-8..len-1), and middle if len > 24. */
    private static String internLongKey(byte[] data, int start, int end, long w0, InternSlot[] l1) {
        int keyLen = end - start;
        if (keyLen > INTERN_MAX_KEY_LEN) {
            return new String(data, start, keyLen, java.nio.charset.StandardCharsets.UTF_8);
        }
        long wLast = SwarUtil.loadLong(data, end - 8);
        long w1 = keyLen > 16 ? SwarUtil.loadLong(data, start + 8) : 0L;
        int hash = hashKeyWords(w0, w1, wLast, keyLen);

        if (l1 != null) {
            int b = (hash & L1_BUCKET_MASK) << 1;
            InternSlot cached = l1[b];
            if (cached == null || cached.hash != hash || cached.qlen != keyLen
                    || ((cached.w0 ^ w0) | (cached.w1 ^ w1) | (cached.wLast ^ wLast)) != 0L) {
                cached = l1[b + 1];
                if (cached == null || cached.hash != hash || cached.qlen != keyLen
                        || ((cached.w0 ^ w0) | (cached.w1 ^ w1) | (cached.wLast ^ wLast)) != 0L) {
                    cached = null;
                }
            }
            if (cached != null && (keyLen <= 24 || matchMiddleLongs(cached.keyBytes, data, start, keyLen))) {
                return cached.key;
            }
        }
        return internLongKeyMiss(data, start, keyLen, w0, w1, wLast, hash, l1);
    }

    /**
     * L2 lookup for keys &gt;= 8 bytes on L1 miss. Unrolls probe 0 before the
     * linear probe loop so common first-slot hits avoid loop overhead while
     * keeping bytecode above C2's {@code FreqInlineSize} (325 B) so this slow
     * path never inlines into {@link #internLongKey}'s L1-hit fast path.
     */
    private static String internLongKeyMiss(byte[] data, int start, int keyLen,
                                            long w0, long w1, long wLast, int hash, InternSlot[] l1) {
        if (keyLen > 24 && l1 != null) {
            // Handles the rare case where way 0 matched (hash, keyLen, w0, w1, wLast)
            // but failed middle-byte verification while way 1 holds the matching key.
            InternSlot c1 = l1[((hash & L1_BUCKET_MASK) << 1) + 1];
            if (c1 != null && c1.hash == hash && c1.qlen == keyLen
                    && ((c1.w0 ^ w0) | (c1.w1 ^ w1) | (c1.wLast ^ wLast)) == 0L
                    && matchMiddleLongs(c1.keyBytes, data, start, keyLen)) {
                return c1.key;
            }
        }
        int s0 = hash & INTERN_MASK;
        InternSlot slot0 = INTERN_SLOTS[s0];
        if (slot0 == null) {
            return insertLongKey(data, start, keyLen, w0, w1, wLast, hash, s0, l1);
        }
        if (slot0.hash == hash && slot0.qlen == keyLen
                && ((slot0.w0 ^ w0) | (slot0.w1 ^ w1) | (slot0.wLast ^ wLast)) == 0L
                && (keyLen <= 24 || matchMiddleLongs(slot0.keyBytes, data, start, keyLen))) {
            if (l1 != null) storeL1(l1, hash, slot0);
            return slot0.key;
        }
        int firstEmpty = -1;
        for (int probe = 1; probe < INTERN_MAX_PROBES; probe++) {
            int s = (hash + probe) & INTERN_MASK;
            InternSlot slot = INTERN_SLOTS[s];
            if (slot == null) {
                firstEmpty = s;
                break;
            }
            if (slot.hash != hash || slot.qlen != keyLen) continue;
            if (((slot.w0 ^ w0) | (slot.w1 ^ w1) | (slot.wLast ^ wLast)) != 0L) continue;
            if (keyLen > 24 && !matchMiddleLongs(slot.keyBytes, data, start, keyLen)) continue;
            if (l1 != null) storeL1(l1, hash, slot);
            return slot.key;
        }
        return insertLongKey(data, start, keyLen, w0, w1, wLast, hash, firstEmpty, l1);
    }

    /** Out-of-line allocation/insert path for long-key L2 misses so L2 probe hits stay small and spill-free. */
    private static String insertLongKey(byte[] data, int start, int keyLen,
                                        long w0, long w1, long wLast,
                                        int hash, int firstEmpty, InternSlot[] l1) {
        boolean asciiFast = keyLen <= 24 && ((w0 | w1 | wLast) & 0x8080808080808080L) == 0L;
        String result = new String(data, start, keyLen,
                asciiFast ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8);
        int hc = result.hashCode();
        int storeSlot = firstEmpty >= 0 ? firstEmpty : (hash & INTERN_MASK);
        // keyBytes is only needed for keys > 24 bytes (w0 + w1 + wLast + keyLen uniquely identify 8..24 bytes).
        byte[] storedBytes = keyLen > 24 ? java.util.Arrays.copyOfRange(data, start, start + keyLen) : null;
        InternSlot newSlot = new InternSlot(result, storedBytes, hash, hc, w0, w1, wLast, keyLen);
        INTERN_SLOTS[storeSlot] = newSlot;
        storeJsonKeySlot(hc, hash, newSlot);
        if (l1 != null) storeL1(l1, hash, newSlot);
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
        long w0, w1, wLast;
        int hash;
        if (keyLen < 8) {
            w0 = packShortBytes(data, start, keyLen);
            w1 = 0L;
            wLast = 0L;
            hash = hashShortWord(w0, keyLen);
        } else {
            w0 = SwarUtil.loadLong(data, start);
            wLast = SwarUtil.loadLong(data, end - 8);
            w1 = keyLen > 16 ? SwarUtil.loadLong(data, start + 8) : 0L;
            hash = hashKeyWords(w0, w1, wLast, keyLen);
        }

        InternSlot[] l1 = internL1();
        if (l1 != null) {
            int b = (hash & L1_BUCKET_MASK) << 1;
            InternSlot c0 = l1[b];
            if (c0 != null && c0.hash == hash && c0.qlen == keyLen && c0.w0 == w0
                    && (keyLen < 8 || (((c0.w1 ^ w1) | (c0.wLast ^ wLast)) == 0L
                        && (keyLen <= 24 || matchMiddleLongs(c0.keyBytes, data, start, keyLen))))) {
                return c0.key;
            }
            InternSlot c1 = l1[b + 1];
            if (c1 != null && c1.hash == hash && c1.qlen == keyLen && c1.w0 == w0
                    && (keyLen < 8 || (((c1.w1 ^ w1) | (c1.wLast ^ wLast)) == 0L
                        && (keyLen <= 24 || matchMiddleLongs(c1.keyBytes, data, start, keyLen))))) {
                return c1.key;
            }
        }
        for (int probe = 0; probe < INTERN_MAX_PROBES; probe++) {
            int s = (hash + probe) & INTERN_MASK;
            InternSlot slot = INTERN_SLOTS[s];
            if (slot == null) return null;
            if (slot.hash != hash || slot.qlen != keyLen || slot.w0 != w0) continue;
            if (keyLen >= 8) {
                if (((slot.w1 ^ w1) | (slot.wLast ^ wLast)) != 0L) continue;
                if (keyLen > 24 && !matchMiddleLongs(slot.keyBytes, data, start, keyLen)) continue;
            }
            if (l1 != null) storeL1(l1, hash, slot);
            return slot.key;
        }
        return null;
    }

    /**
     * Variant of {@link #probeFieldName(byte[], int, int)} that writes the
     * computed intern hash to {@code hashOut[0]} on both hits and misses so
     * callers such as the YAML parser's second-sighting admission table can
     * reuse it without hashing the key again. Matching compares the raw bytes
     * against interned slots' UTF-8 key bytes, so non-ASCII ranges can hit too
     * (unlike the three-argument form, which reserves them for String
     * interning). Callers must not mutate the key bytes between the probe and
     * using {@code hashOut[0]}.
     */
    public static String probeFieldName(byte[] data, int start, int end, int[] hashOut) {
        int keyLen = end - start;
        long w0, w1, wLast;
        int hash;
        if (keyLen < 8) {
            w0 = packShortBytes(data, start, keyLen);
            w1 = 0L;
            wLast = 0L;
            hash = hashShortWord(w0, keyLen);
        } else {
            w0 = SwarUtil.loadLong(data, start);
            wLast = SwarUtil.loadLong(data, end - 8);
            w1 = keyLen > 16 ? SwarUtil.loadLong(data, start + 8) : 0L;
            hash = hashKeyWords(w0, w1, wLast, keyLen);
        }
        hashOut[0] = hash;

        InternSlot[] l1 = internL1();
        if (l1 != null) {
            int b = (hash & L1_BUCKET_MASK) << 1;
            InternSlot c0 = l1[b];
            if (c0 != null && c0.hash == hash && c0.qlen == keyLen && c0.w0 == w0
                    && (keyLen < 8 || (((c0.w1 ^ w1) | (c0.wLast ^ wLast)) == 0L
                        && (keyLen <= 24 || matchMiddleLongs(c0.keyBytes, data, start, keyLen))))) {
                return c0.key;
            }
            InternSlot c1 = l1[b + 1];
            if (c1 != null && c1.hash == hash && c1.qlen == keyLen && c1.w0 == w0
                    && (keyLen < 8 || (((c1.w1 ^ w1) | (c1.wLast ^ wLast)) == 0L
                        && (keyLen <= 24 || matchMiddleLongs(c1.keyBytes, data, start, keyLen))))) {
                return c1.key;
            }
        }
        for (int probe = 0; probe < INTERN_MAX_PROBES; probe++) {
            int s = (hash + probe) & INTERN_MASK;
            InternSlot slot = INTERN_SLOTS[s];
            if (slot == null) return null;
            if (slot.hash != hash || slot.qlen != keyLen || slot.w0 != w0) continue;
            if (keyLen >= 8) {
                if (((slot.w1 ^ w1) | (slot.wLast ^ wLast)) != 0L) continue;
                if (keyLen > 24 && !matchMiddleLongs(slot.keyBytes, data, start, keyLen)) continue;
            }
            if (l1 != null) storeL1(l1, hash, slot);
            return slot.key;
        }
        return null;
    }

    /** Compare bytes [16, keyLen - 8) (caller guarantees keyLen > 24; w0, w1, wLast already matched). */
    private static boolean matchMiddleLongs(byte[] cached, byte[] data, int dataStart, int keyLen) {
        if (SwarUtil.loadLong(cached, 16) != SwarUtil.loadLong(data, dataStart + 16)) {
            return false;
        }
        if (keyLen <= 32) return true;
        int tail = keyLen - 16;
        if (SwarUtil.loadLong(cached, tail) != SwarUtil.loadLong(data, dataStart + tail)) {
            return false;
        }
        if (keyLen <= 40) return true;
        return matchMiddleLongsWide(cached, data, dataStart, tail);
    }

    /** Compare remaining bytes [24, tail) for keys > 40 bytes (tail = keyLen - 16, so off + 8 < keyLen). */
    private static boolean matchMiddleLongsWide(byte[] cached, byte[] data, int dataStart, int tail) {
        for (int off = 24; off < tail; off += 8) {
            if (SwarUtil.loadLong(cached, off) != SwarUtil.loadLong(data, dataStart + off)) {
                return false;
            }
        }
        return true;
    }

    // Kept as a single method above C2's FreqInlineSize (325 B): splitting the
    // escaped slow path out shrank the fast path to 226 B, causing C2 to inline
    // it into every readString() switch arm of generated DirectReaders (+3.6%
    // on deser_ids_jjq_generated_fromBytes and breaking EA on SimplePojo).
    private static String parseStringRawBytes(JsonByteReader r, int maxLen, boolean isKey) {
        final byte[] d = r.data;
        final int e = r.end;
        int p = r.pos + 1; // skip opening "
        int start = p;

        // SWAR fast path: scan 8 bytes at a time for quote or backslash
        while (p + 8 <= e) {
            long word = SwarUtil.loadLong(d, p);
            long quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
            long bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
            long anyHit = quoteHits | bsHits;
            if (anyHit != 0) {
                p += SwarUtil.getIndex(anyHit);
                if ((bsHits & (anyHit & -anyHit)) == 0) {
                    if (maxLen >= 0 && p - start > maxLen) {
                        throw lengthLimitError(r, start - 1, p - start, maxLen, isKey);
                    }
                    r.pos = p + 1;
                    return new String(d, start, p - start, StandardCharsets.UTF_8);
                }
                break; // backslash -- fall through to slow path
            }
            p += 8;
        }
        // Scalar tail: scan remaining < 8 bytes (breaks immediately if SWAR hit '\')
        while (p < e) {
            byte b = d[p];
            if (b == '"') {
                if (maxLen >= 0 && p - start > maxLen) {
                    throw lengthLimitError(r, start - 1, p - start, maxLen, isKey);
                }
                r.pos = p + 1;
                return new String(d, start, p - start, StandardCharsets.UTF_8);
            }
            if (b == '\\') break;
            p++;
        }

        // Slow path: string contains escape sequences (or is unterminated).
        // Kept inline (total method > 325 B FreqInlineSize) so C2 does not
        // inline parseStringRawBytes into every readString() switch arm of
        // generated DirectReaders, while SWAR-resuming between sparse escapes
        // and delegating dense-escape bursts to scanRawEscapesScalar.
        int contentEnd = e;
        int streak = 0;
        outer:
        while (p < e) {
            byte b = d[p];
            if (b == '"') {
                contentEnd = p;
                break;
            }
            if (b == '\\') {
                r.pos = p + 1;
                if (r.strict) validateEscapeBytes(r);
                else if (r.pos < e && (d[r.pos] & 0xFF) == 'u') r.pos += 4;
                p = r.pos + 1;
                if (++streak >= 2) {
                    p = scanRawEscapesScalar(r, d, p, Math.min(p + 256, e));
                    if (p < 0) {
                        contentEnd = ~p;
                        break;
                    }
                    streak = 0;
                }
                while (p + 8 <= e) {
                    long word = SwarUtil.loadLong(d, p);
                    long quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
                    long bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
                    long anyHit = quoteHits | bsHits;
                    if (anyHit != 0) {
                        p += SwarUtil.getIndex(anyHit);
                        if ((bsHits & (anyHit & -anyHit)) == 0) {
                            contentEnd = p;
                            break outer;
                        }
                        break;
                    }
                    p += 8;
                    streak = 0;
                }
                continue;
            }
            p++;
        }
        if (maxLen >= 0 && contentEnd < e && contentEnd - start > maxLen) {
            int dec = decodedUtf8Length(d, start, contentEnd);
            if (dec > maxLen) {
                throw lengthLimitError(r, start - 1, dec, maxLen, isKey);
            }
        }
        // On unterminated input, contentEnd == e so r.pos = e + 1 signals
        // overrun to JqCursor callers, which fall back to the shared error path.
        r.pos = contentEnd + 1;
        return JqString.unescapeJsonBytes(d, start, contentEnd, r.loneReplace);
    }

    private static void checkEscapedStringLength(JsonByteReader r, int contentStart, int contentEnd) {
        int max = r.maxStringLength;
        if (max >= 0 && contentEnd - contentStart > max) {
            int dec = decodedUtf8Length(r.data, contentStart, contentEnd);
            if (dec > max) {
                throw lengthLimitError(r, contentStart - 1, dec, max, false);
            }
        }
    }

    private static IllegalArgumentException lengthLimitError(JsonByteReader r, int pos, int len,
                                                             int max, boolean isKey) {
        r.pos = pos;
        return strictError(r, (isKey ? "Object key length " : "String length ")
                + len + " exceeds maximum " + max);
    }

    static void checkRecordSize(byte[] bytes, int offset, int length, ParseOptions options) {
        long max = options.maxRecordSize();
        if (max >= 0 && length > max) {
            int pos = offset + (int) Math.min(length, max);
            throw JsonDiagnostics.error(bytes, offset, offset + length, pos,
                    "Record size " + length + " exceeds maximum " + max);
        }
    }

    static JsonParseException recordSizeStreamError(long max) {
        return new JsonParseException(
                "Record size exceeds maximum " + max + " at byte offset " + max,
                -1, -1, max, "Record size exceeds maximum",
                "record size within the configured limit", null);
    }

    /**
     * Read all bytes from {@code in}, failing fast with {@link JsonParseException}
     * if {@code maxRecordSize >= 0} and the stream yields more than
     * {@code maxRecordSize} bytes (without buffering the rest of the stream).
     *
     * @hidden
     */
    public static byte[] readBoundedStream(InputStream in, long maxRecordSize) throws IOException {
        if (maxRecordSize < 0) {
            return in.readAllBytes();
        }
        int hardCap = (int) Math.min(Integer.MAX_VALUE - 8, maxRecordSize);
        int initCap = Math.min(8192, hardCap);
        byte[] buf = new byte[initCap];
        int total = 0;
        while (true) {
            if (total == hardCap) {
                byte[] probe = new byte[1];
                int n;
                do {
                    n = in.read(probe, 0, 1);
                } while (n == 0);
                if (n < 0) {
                    return total == buf.length ? buf : java.util.Arrays.copyOf(buf, total);
                }
                if (hardCap < maxRecordSize) {
                    throw new OutOfMemoryError("Required array size too large");
                }
                throw recordSizeStreamError(maxRecordSize);
            }
            if (total == buf.length) {
                int newCap = buf.length <= hardCap / 2 ? buf.length * 2 : hardCap;
                buf = java.util.Arrays.copyOf(buf, newCap);
            }
            int n = in.read(buf, total, buf.length - total);
            if (n < 0) {
                return total == buf.length ? buf : java.util.Arrays.copyOf(buf, total);
            }
            total += n;
        }
    }

    /**
     * Compute the exact decoded UTF-8 byte length of a validated JSON string
     * content slice {@code d[start, end)} (excluding quotes). Unescaped bytes
     * (including multi-byte UTF-8) contribute 1:1; escape sequences contribute
     * their decoded UTF-8 byte length. Called only on the cold path when an
     * escaped string's raw byte length exceeds a configured limit.
     *
     * @hidden
     */
    public static int decodedUtf8Length(byte[] d, int start, int end) {
        int p = start;
        int saved = 0;
        while (p < end) {
            if (d[p] != '\\') {
                p++;
                continue;
            }
            if (p + 1 >= end) break;
            byte esc = d[p + 1];
            if (esc != 'u') {
                saved += 1;
                p += 2;
            } else if (p + 6 <= end) {
                int unit = HexNibbles.hex4(d, p + 2);
                if (unit < 0) {
                    p += 2;
                } else if (unit <= 0x7F) {
                    saved += 5;
                    p += 6;
                } else if (unit <= 0x7FF) {
                    saved += 4;
                    p += 6;
                } else if (unit >= 0xD800 && unit <= 0xDBFF
                        && p + 12 <= end && d[p + 6] == '\\' && d[p + 7] == 'u') {
                    int low = HexNibbles.hex4(d, p + 8);
                    if (low >= 0xDC00 && low <= 0xDFFF) {
                        saved += 8;
                        p += 12;
                    } else {
                        saved += 3;
                        p += 6;
                    }
                } else {
                    saved += 3;
                    p += 6;
                }
            } else {
                p += 2;
            }
        }
        return (end - start) - saved;
    }

    /**
     * Dense-escape scalar burst for {@link #parseStringRawBytes}: scans up to
     * {@code bound}, returning {@code ~quotePos} ({@code < 0}) when closed, or
     * the resumed offset at {@code >= bound}.
     */
    private static int scanRawEscapesScalar(JsonByteReader r, byte[] d, int p, int bound) {
        final int e = r.end;
        while (p < bound) {
            byte b = d[p];
            if (b == '"') return ~p;
            if (b == '\\') {
                r.pos = p + 1;
                if (r.strict) validateEscapeBytes(r);
                else if (r.pos < e && (d[r.pos] & 0xFF) == 'u') r.pos += 4;
                p = r.pos;
            }
            p++;
        }
        return p;
    }

    /**
     * Check a complete JSON number token against the configured numeric
     * limits (issue #307). Returns a human-readable violation message, or
     * {@code null} when the token is within both limits. Negative limits
     * disable the corresponding check. Shared with the tape/vector parsers
     * and cursor fast paths; the token must already be syntactically valid.
     *
     * @hidden
     */
    public static String numberLimitViolation(byte[] d, int start, int end,
                                              int maxNumberLength, int maxNumberScale) {
        if (maxNumberLength < 0 && maxNumberScale < 0) return null;
        int length = end - start;
        if (maxNumberLength >= 0 && length > maxNumberLength) {
            return "Number token length " + length + " exceeds maximum " + maxNumberLength;
        }
        if (maxNumberScale < 0) return null;
        int p = start;
        if (p < end && d[p] == '-') p++;
        while (p < end && d[p] >= '0' && d[p] <= '9') p++;
        int frac = 0;
        if (p < end && d[p] == '.') {
            p++;
            int fracStart = p;
            while (p < end && d[p] >= '0' && d[p] <= '9') p++;
            frac = p - fracStart;
        }
        long exp = 0;
        boolean expNegative = false;
        if (p < end && (d[p] == 'e' || d[p] == 'E')) {
            p++;
            if (p < end && (d[p] == '+' || d[p] == '-')) {
                expNegative = d[p] == '-';
                p++;
            }
            while (p < end && d[p] >= '0' && d[p] <= '9') {
                if (exp < NUMBER_EXP_SATURATION) {
                    exp = exp * 10 + (d[p] - '0');
                    if (exp > NUMBER_EXP_SATURATION) exp = NUMBER_EXP_SATURATION;
                }
                p++;
            }
        }
        long scale = (long) frac - (expNegative ? -exp : exp);
        if (scale > maxNumberScale || scale < -maxNumberScale) {
            return "Number scale " + scale + " exceeds maximum absolute scale " + maxNumberScale;
        }
        return null;
    }

    static JqNumber parseNumberBytes(JsonByteReader r) {
        final byte[] d = r.data;
        final int e = r.end;
        final int start = r.pos;
        int p = start;
        boolean negative = false;

        if (p < e && d[p] == '-') {
            negative = true;
            p++;
            if (p < e && (d[p] == 'I' || d[p] == 'N')) {
                return parseNegativeSpecial(r, p);
            }
        }

        if (p + 8 <= e) {
            long w = SwarUtil.loadLong(d, p);
            long nonDigit = SwarUtil.nonDigitMask(w);
            if (nonDigit != 0) {
                int shift = Long.numberOfTrailingZeros(nonDigit) & ~7;
                int intDigitCount = shift >>> 3;
                long acc = shift != 0 ? SwarUtil.parseLeadingDigits(w, shift) : 0L;
                byte sep = (byte) (w >>> shift);
                int endPos = p + intDigitCount;
                if (sep == '.') {
                    return parseDecimalBytes(r, start, endPos, acc, negative);
                }
                if (sep == 'e' || sep == 'E') {
                    return parseExpIntBytes(r, start, endPos, acc, negative);
                }
                r.pos = endPos;
                if (r.strict && (intDigitCount == 0 || (intDigitCount > 1 && (byte) w == '0'))) {
                    throw invalidStrictInt(r, p, intDigitCount);
                }
                checkNumberTokenLength(r, start, endPos);
                if (negative && acc == 0) return JqNumber.of(-0.0, true);
                return JqNumber.of(negative ? -acc : acc);
            }
            return parseWideNumberBytes(r, start, p, w, negative);
        }
        return parseNearEofNumberBytes(r, start, p, negative);
    }

    private static IllegalArgumentException invalidStrictInt(JsonByteReader r, int intStart, int intDigitCount) {
        if (intDigitCount > 1) r.pos = intStart + 1;
        return strictError(r, "Invalid number");
    }

    /**
     * Near-EOF integer path ({@code e - p < 8}, so at most 7 integer digits —
     * never overflows {@code long} or needs BigInteger fallback). Between C2's
     * {@code MaxInlineSize} (35 B) and {@code FreqInlineSize} (325 B): stays
     * out-of-line when cold in large documents so {@link #parseValueBytes}
     * stays compact, and inlines when hot on tiny standalone JSON documents.
     */
    private static JqNumber parseNearEofNumberBytes(JsonByteReader r, int start, int p, boolean negative) {
        final byte[] d = r.data;
        final int e = r.end;
        final int intStart = p;
        long acc = 0;
        while (p < e) {
            int digit = d[p] - '0';
            if (Integer.compareUnsigned(digit, 9) > 0) break;
            acc = acc * 10 + digit;
            p++;
        }
        byte sep = p < e ? d[p] : 0;
        if (sep == '.') {
            return parseDecimalBytes(r, start, p, acc, negative);
        }
        if (sep == 'e' || sep == 'E') {
            return parseExpIntBytes(r, start, p, acc, negative);
        }
        int intDigitCount = p - intStart;
        r.pos = p;
        if (r.strict && (intDigitCount == 0 || (intDigitCount > 1 && d[intStart] == '0'))) {
            throw invalidStrictInt(r, intStart, intDigitCount);
        }
        checkNumberTokenLength(r, start, p);
        if (negative && acc == 0) return JqNumber.of(-0.0, true);
        return JqNumber.of(negative ? -acc : acc);
    }

    /**
     * Wide integer path for >= 8 leading digits (SWAR 8+8 + scalar tail).
     * Sized above C2's {@code FreqInlineSize} (325 B) so its scalar tail loop
     * never inlines into {@link #parseValueBytes} or evicts
     * {@link #parseStringBytes} from {@code parseValueBytes}'s inline budget.
     */
    private static JqNumber parseWideNumberBytes(JsonByteReader r, int start, int p, long w, boolean negative) {
        final byte[] d = r.data;
        final int e = r.end;
        final int intStart = p;
        long acc = SwarUtil.parseEightDigits(w);
        p += 8;
        byte sep = 0;
        boolean haveSep = false;
        if (p + 8 <= e) {
            long w2 = SwarUtil.loadLong(d, p);
            long nd2 = SwarUtil.nonDigitMask(w2);
            if (nd2 != 0) {
                int shift2 = Long.numberOfTrailingZeros(nd2) & ~7;
                int n2 = shift2 >>> 3;
                if (n2 != 0) {
                    acc = acc * POW10_LONG[n2] + SwarUtil.parseLeadingDigits(w2, shift2);
                    p += n2;
                }
                sep = (byte) (w2 >>> shift2);
                haveSep = true;
            } else {
                acc = acc * 100_000_000L + SwarUtil.parseEightDigits(w2);
                p += 8;
            }
        }
        if (!haveSep) {
            while (p < e) {
                int digit = d[p] - '0';
                if (Integer.compareUnsigned(digit, 9) > 0) break;
                acc = acc * 10 + digit;
                p++;
            }
            sep = p < e ? d[p] : 0;
        }
        int intDigitCount = p - intStart;
        if (sep == '.') {
            return parseDecimalBytes(r, start, p, acc, negative);
        }
        if (sep == 'e' || sep == 'E') {
            return parseExpIntBytes(r, start, p, acc, negative);
        }
        r.pos = p;
        if (r.strict && d[intStart] == '0') {
            r.pos = intStart + 1;
            throw strictError(r, "Invalid number");
        }
        checkNumberTokenLength(r, start, p);
        if (intDigitCount <= 18) {
            if (negative && acc == 0) return JqNumber.of(-0.0, true);
            return JqNumber.of(negative ? -acc : acc);
        }
        return parseNumberFallback(d, start, p, false, negative);
    }

    private static void checkNumberTokenLength(JsonByteReader r, int start, int end) {
        int max = r.maxNumberLength;
        if (max >= 0 && end - start > max) {
            throw strictError(r, "Number token length " + (end - start)
                    + " exceeds maximum " + max);
        }
    }

    private static void checkNumberScale(JsonByteReader r, int end, long scale) {
        int max = r.maxNumberScale;
        if (max >= 0 && (scale > max || scale < -max)) {
            r.pos = end;
            throw strictError(r, "Number scale " + scale
                    + " exceeds maximum absolute scale " + max);
        }
    }

    private static JqNumber parseNegativeSpecial(JsonByteReader r, int p) {
        byte next = r.data[p];
        r.pos = p;
        if (next == 'I') {
            if (r.strict) throw strictError(r, "Infinity is not valid JSON");
            r.pos = p + 8;
            return JqNumber.of(Double.NEGATIVE_INFINITY);
        }
        if (r.strict) throw strictError(r, "NaN is not valid JSON");
        r.pos = p + 3;
        return JqNumber.of(Double.NaN);
    }

    /**
     * Loop-free SWAR decimal fast path of {@link #parseNumberBytes} (issue #376).
     * Takes 5 register arguments (zero stack args) and handles plain decimals with
     * 1..15 fraction digits without loops, exponent state, or stack spills.
     */
    private static JqNumber parseDecimalBytes(JsonByteReader r, int start, int p,
                                              long acc, boolean negative) {
        final byte[] d = r.data;
        final int e = r.end;
        final int intStart = start + (negative ? 1 : 0);
        final int intDigitCount = p - intStart;
        if (r.strict && (intDigitCount == 0 || (intDigitCount > 1 && d[intStart] == '0'))) {
            r.pos = intDigitCount == 0 ? intStart : intStart + 1;
            throw strictError(r, "Invalid number");
        }
        int dotPos = p++;
        long fracPart;
        int fracCount;
        byte next;
        if (p + 8 <= e) {
            long w = SwarUtil.loadLong(d, p);
            long nonDigit = SwarUtil.nonDigitMask(w);
            if (nonDigit != 0) {
                int shift = Long.numberOfTrailingZeros(nonDigit) & ~7;
                fracCount = shift >>> 3;
                fracPart = shift != 0 ? SwarUtil.parseLeadingDigits(w, shift) : 0L;
                p += fracCount;
                next = (byte) (w >>> shift);
            } else {
                fracPart = SwarUtil.parseEightDigits(w);
                fracCount = 8;
                p += 8;
                if (p + 8 <= e) {
                    long w2 = SwarUtil.loadLong(d, p);
                    long nd2 = SwarUtil.nonDigitMask(w2);
                    if (nd2 != 0) {
                        int shift2 = Long.numberOfTrailingZeros(nd2) & ~7;
                        int n2 = shift2 >>> 3;
                        if (n2 != 0) {
                            fracPart = fracPart * POW10_LONG[n2] + SwarUtil.parseLeadingDigits(w2, shift2);
                            fracCount += n2;
                            p += n2;
                        }
                        next = (byte) (w2 >>> shift2);
                    } else {
                        return parseTailDecimal(r, start, p + 8, dotPos,
                                acc, fracPart * 100_000_000L + SwarUtil.parseEightDigits(w2), 16, negative);
                    }
                } else {
                    return parseTailDecimal(r, start, p, dotPos, acc, fracPart, 8, negative);
                }
            }
        } else {
            return parseTailDecimal(r, start, p, dotPos, acc, 0L, 0, negative);
        }
        if (r.strict && fracCount == 0) {
            r.pos = p;
            throw strictError(r, "Invalid number");
        }
        if (next != 'e' && next != 'E') {
            return finishPlainDecimal(r, start, p, dotPos, acc, fracPart, fracCount, negative);
        }
        return finishExpDecimal(r, start, p, dotPos, acc, fracPart, fracCount, negative);
    }

    /** Exponent entry for literals with no decimal point (e.g. {@code 1e20}, {@code 42e0}). */
    private static JqNumber parseExpIntBytes(JsonByteReader r, int start, int p,
                                             long acc, boolean negative) {
        int intStart = start + (negative ? 1 : 0);
        int intDigitCount = p - intStart;
        if (r.strict && (intDigitCount == 0 || (intDigitCount > 1 && r.data[intStart] == '0'))) {
            r.pos = intDigitCount == 0 ? intStart : intStart + 1;
            throw strictError(r, "Invalid number");
        }
        return finishExpDecimal(r, start, p, -1, acc, 0L, 0, negative);
    }

    /** Scalar fraction tail for >= 16 fraction digits or near-EOF slices (< 8 bytes remaining). */
    private static JqNumber parseTailDecimal(JsonByteReader r, int start, int p, int dotPos,
                                             long acc, long fracPart, int fracCount, boolean negative) {
        final byte[] d = r.data;
        final int e = r.end;
        while (p < e) {
            int digit = d[p] - '0';
            if (Integer.compareUnsigned(digit, 9) > 0) break;
            if (fracCount < 18) fracPart = fracPart * 10 + digit;
            fracCount++;
            p++;
        }
        if (r.strict && fracCount == 0) {
            r.pos = p;
            throw strictError(r, "Invalid number");
        }
        byte next = p < e ? d[p] : 0;
        if (next != 'e' && next != 'E') {
            return finishPlainDecimal(r, start, p, dotPos, acc, fracPart, fracCount, negative);
        }
        return finishExpDecimal(r, start, p, dotPos, acc, fracPart, fracCount, negative);
    }

    /** Finalize a decimal literal with no exponent. */
    private static JqNumber finishPlainDecimal(JsonByteReader r, int start, int p, int dotPos,
                                               long acc, long fracPart, int fracCount, boolean negative) {
        r.pos = p;
        checkNumberTokenLength(r, start, p);
        checkNumberScale(r, p, fracCount);
        int intStart = start + (negative ? 1 : 0);
        int intDigitCount = dotPos - intStart;
        if (intDigitCount <= 15 && fracCount <= 15 && intDigitCount + fracCount <= 15) {
            if (fracPart != 0) {
                // 1 <= n < 10^15 < 2^53 and 1 <= fracCount <= 15 <= 22:
                // both (double) n and POW10[fracCount] are exact, and
                // the distance to every integer (>= 10^-fracCount) exceeds
                // 0.5 ULP by >= 9x (10^15 / 2^53 < 0.12), so the quotient
                // is guaranteed finite, non-zero, and strictly non-integral.
                long n = acc * POW10_LONG[fracCount] + fracPart;
                double value = (double) n / POW10[fracCount];
                return JqNumber.ofParsedFiniteDouble(negative ? -value : value, fracCount);
            }
            // Integral decimal (e.g. 0.0, -0.0, 100.0): avoid FP divide and classification.
            if (negative && acc == 0) return JqNumber.ofParsedDouble(-0.0, fracCount);
            return JqNumber.ofParsedFloatLong(negative ? -acc : acc, fracCount);
        }
        return finishWidePlainDecimal(r.data, start, p, intStart, dotPos, intDigitCount,
                acc, fracPart, fracCount, negative);
    }

    /** Cold BigDecimal path for plain decimals exceeding the <= 15-digit exact double window. */
    private static JqNumber finishWidePlainDecimal(byte[] d, int start, int p,
                                                   int intStart, int dotPos, int intDigitCount,
                                                   long acc, long fracPart, int fracCount, boolean negative) {
        if (intDigitCount <= 18 && fracCount <= 18 && intDigitCount + fracCount <= 18
                && (intDigitCount > 0 || fracCount > 0)) {
            long n = fracCount > 0 ? acc * POW10_LONG[fracCount] + fracPart : acc;
            if (n != 0L || !negative) {
                BigDecimal bd = BigDecimal.valueOf(negative ? -n : n, fracCount);
                return fracCount > 0 && d[p - 1] != '0'
                        ? JqNumber.ofParsedNonIntegralDecimal(bd)
                        : JqNumber.of(bd, true);
            }
        }
        if (intDigitCount > 0 && (dotPos < 0 || fracCount > 0)) {
            BigDecimal bd = BigNumberBytes.parseBigDecimalRange(d, intStart, dotPos, p, negative, fracCount);
            return fracCount > 0 && d[p - 1] != '0'
                    ? JqNumber.ofParsedNonIntegralDecimal(bd)
                    : JqNumber.of(bd, true);
        }
        return parseNumberFallback(d, start, p, true, negative);
    }

    /** Exponent tail of {@link #parseDecimalBytes}/{@link #parseExpIntBytes}, kept out-of-line from plain decimals. */
    private static JqNumber finishExpDecimal(JsonByteReader r, int start, int p, int dotPos,
                                             long acc, long fracPart, int fracCount, boolean negative) {
        final byte[] d = r.data;
        final int e = r.end;
        final int intStart = start + (negative ? 1 : 0);
        final int intDigitCount = (dotPos >= 0 ? dotPos : p) - intStart;
        final int numEnd = p;
        int expValue = 0;
        int expCount = 0;
        long expMagnitude = 0;
        boolean expNegative = false;
        p++; // skip 'e' / 'E'
        if (p < e) {
            byte sign = d[p];
            if (sign == '-') { expNegative = true; p++; }
            else if (sign == '+') { p++; }
        }
        // Leading zeros are not significant in an exponent (valid JSON
        // per RFC 8259): skip them so the 9-digit accumulation window
        // and the fast-path digit count cover significant digits only.
        // Without this, 10+ digit exponents burned the window on zeros
        // and "1e0000000001" read as 1e0 (issue #216). A lone trailing
        // zero is the exponent's value and stays counted.
        while (p + 1 < e && d[p] == '0'
                && Integer.compareUnsigned(d[p + 1] - '0', 9) <= 0) {
            p++;
        }
        while (p < e) {
            int digit = d[p] - '0';
            if (Integer.compareUnsigned(digit, 9) > 0) break;
            // Past 9 digits the magnitude is decisive (far outside the
            // +-18 fast-path window); keep counting digits for validation
            // but stop accumulating so the int cannot wrap around.
            if (expCount < 9) expValue = expValue * 10 + digit;
            if (expMagnitude < NUMBER_EXP_SATURATION) {
                expMagnitude = expMagnitude * 10 + digit;
                if (expMagnitude > NUMBER_EXP_SATURATION) {
                    expMagnitude = NUMBER_EXP_SATURATION;
                }
            }
            expCount++;
            p++;
        }
        if (r.strict && expCount == 0) {
            r.pos = p;
            throw strictError(r, "Invalid number");
        }
        if (expNegative) expValue = -expValue;

        r.pos = p;

        checkNumberTokenLength(r, start, p);
        long signedExp = expNegative ? -expMagnitude : expMagnitude;
        long decimalScale = (long) fracCount - signedExp;
        checkNumberScale(r, p, decimalScale);

        if (intDigitCount <= 15 && fracCount <= 15) {
            int totalDigits = intDigitCount + fracCount;
            if (totalDigits <= 15 && expValue >= -18 && expValue <= 18) {
                if (expValue == 0) {
                    if (fracPart != 0) {
                        long n = acc * POW10_LONG[fracCount] + fracPart;
                        double value = (double) n / POW10[fracCount];
                        return JqNumber.ofParsedFiniteDouble(negative ? -value : value, fracCount);
                    }
                    if (negative && acc == 0) return JqNumber.ofParsedDouble(-0.0, fracCount);
                    return JqNumber.ofParsedFloatLong(negative ? -acc : acc, fracCount);
                }
                int scale = fracCount - expValue; // value = N / 10^scale
                if (scale >= -22 && scale <= 22
                        && (scale >= 0 || totalDigits - scale <= 15)) {
                    long n = fracCount > 0 ? acc * POW10_LONG[fracCount] + fracPart : acc;
                    double value = scale >= 0
                            ? (double) n / POW10[scale]
                            : (double) n * POW10[-scale];
                    return JqNumber.ofParsedDouble(negative ? -value : value, scale);
                }
            }
        }

        if (intDigitCount <= 18 && fracCount <= 18 && intDigitCount + fracCount <= 18
                && (intDigitCount > 0 || fracCount > 0)
                && expCount > 0 && expCount <= 9
                && decimalScale >= Integer.MIN_VALUE && decimalScale <= Integer.MAX_VALUE) {
            long n = fracCount > 0 ? acc * POW10_LONG[fracCount] + fracPart : acc;
            if (n != 0L || !negative) {
                return JqNumber.of(BigDecimal.valueOf(negative ? -n : n, (int) decimalScale), true);
            }
        }

        if (intDigitCount > 0 && (dotPos < 0 || fracCount > 0)
                && expCount > 0
                && decimalScale >= Integer.MIN_VALUE && decimalScale <= Integer.MAX_VALUE) {
            return JqNumber.of(
                    BigNumberBytes.parseBigDecimalRange(
                            d, intStart, dotPos, numEnd, negative, (int) decimalScale),
                    true);
        }

        return parseNumberFallback(d, start, p, true, negative);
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
        if (Thread.currentThread().isVirtual()) return new char[length];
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
        StringBuilder sb = SERIALIZER_BUFFER.acquireExclusive();
        try {
            sb.setLength(0);
            appendJsonDepthLimited(val, sb, 0);
            return sb.toString();
        } finally {
            SERIALIZER_BUFFER.releaseExclusive(sb);
        }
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
