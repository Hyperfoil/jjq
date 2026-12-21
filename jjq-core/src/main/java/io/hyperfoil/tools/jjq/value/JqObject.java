package io.hyperfoil.tools.jjq.value;

import java.util.*;

/**
 * Immutable JSON object value. Internally uses one of two representations:
 * <ul>
 *   <li><b>Array-backed</b> (parser, builtins, VM): parallel {@code String[] keys}
 *       + {@code JqValue[] values} arrays for cache-friendly access and low allocation.</li>
 *   <li><b>Map-backed</b> (lazy adapter wrappers): external {@code Map<String, JqValue>}
 *       preserves lazy conversion benefit from Jackson/fastjson2 adapters.</li>
 *   <li><b>Tape-backed</b> (lazy {@link JqDocument} views): a tape index
 *       ({@code (doc, tapeIdx)} in cold state) materializes fields on demand
 *       without allocating eager arrays for untouched document nodes.</li>
 * </ul>
 */
public final class JqObject implements JqValue {
    private static final long serialVersionUID = 1L;

    public static final JqObject EMPTY = new JqObject(new String[0], new JqValue[0], 0);

    // Array-backed representation (null when map-backed; invariant: keys == null <=> map-backed)
    private final String[] keys;
    private final JqValue[] values;
    private final int size;

    /**
     * Threshold above which array-backed objects build a hash index for
     * O(1) {@code get()} / {@code has()} lookups instead of linear scan.
     * Below this size, linear scan with {@code String.equals()} is faster
     * due to cache locality and no hash computation overhead.
     * <p>
     * Set to 32 based on profiling: the 17-key production root object
     * was slower with HashMap (hashCode + getNode + equals) than with
     * linear scan. The 127-key PCP time series objects clearly benefit
     * from hash lookup. The crossover point is somewhere around 20-30 keys.
     */
    static final int HASH_THRESHOLD = 32;

    /**
     * Number of field lookups on a wide tape object before building the lazy
     * offset/hash index. Keeps single-field queries on wide objects (e.g.
     * extracting one metric from 127-key time-series entries) on an early-stop
     * tape scan, while repeated lookups/compare/equality become O(1) after the
     * index is built.
     */
    private static final int TAPE_INDEX_THRESHOLD = 3;

    // Open-addressing hash index for O(1) key lookup on large objects (> HASH_THRESHOLD).
    // hashSlots[hash & (hashSlots.length - 1)] = key index into keys[]/values[], or -1 if empty.
    // Always power-of-2 length; collisions use linear probing.
    private transient volatile int[] hashSlots;

    // Cold/lazy state (externalMap for map-backed adapters, sorted key caches, mapView,
    // sourceLengthBytes). Null on nearly every parsed object to keep JqObject at 32 B.
    private transient ColdState cold;

    private static final class ColdState {
        final Map<String, JqValue> externalMap;
        // Tape-backed lazy view state (issue #315); null for normal/map-backed objects.
        final JqDocument tapeDoc;
        final int tapeIdx;
        final int tapeCount;
        final int tapeEnd;
        // Lazy tape lookup caches (issue #315 review): entry offsets in insertion
        // order and an open-addressing ordinal index for wide objects (>32 keys).
        volatile int[] tapeKeyOffsets;
        volatile int[] tapeHashSlots;
        volatile int tapeLookups;
        volatile String[] sortedKeysCache;
        volatile JqArray cachedKeysArray; // lazy, sorted JqArray of JqString keys for `keys` builtin
        volatile Map<String, JqValue> mapView;
        // Source byte length — set by JqValues.parse() on root values for cache weighing.
        // 0 = not set (Java default), getter returns 1 for unset values.
        int sourceLengthBytes;

        ColdState(Map<String, JqValue> externalMap) {
            this.externalMap = externalMap;
            this.tapeDoc = null;
            this.tapeIdx = 0;
            this.tapeCount = 0;
            this.tapeEnd = 0;
        }

        ColdState(JqDocument tapeDoc, int tapeIdx, int tapeCount, int tapeEnd) {
            this.externalMap = null;
            this.tapeDoc = tapeDoc;
            this.tapeIdx = tapeIdx;
            this.tapeCount = tapeCount;
            this.tapeEnd = tapeEnd;
        }
    }

    private JqObject(String[] keys, JqValue[] values, int size) {
        this.keys = keys;
        this.values = values;
        this.size = size;
    }

    private JqObject(Map<String, JqValue> externalMap) {
        this.keys = null;
        this.values = null;
        this.size = externalMap.size();
        this.cold = new ColdState(externalMap);
    }

    private JqObject(JqDocument doc, int resolvedIdx, int count, int endIdx) {
        this.keys = null;
        this.values = null;
        this.size = count;
        this.cold = new ColdState(doc, resolvedIdx, count, endIdx);
    }

    /** Create a tape-backed lazy object view (issue #315). */
    static JqObject fromTape(JqDocument doc, int resolvedIdx, int count, int endIdx) {
        if (count == 0) return EMPTY;
        return new JqObject(doc, resolvedIdx, count, endIdx);
    }

    private boolean isTapeBacked() {
        return keys == null && cold != null && cold.tapeDoc != null;
    }

    /** Convert a tape-backed lazy object to a one-level array-backed object. */
    private JqObject toArrayBacked() {
        ColdState c = this.cold;
        JqDocument doc = c.tapeDoc;
        long[] tape = doc.tape;
        int[] keyOffsets = tapeKeyOffsets(c);
        int n = keyOffsets.length;
        String[] ks = new String[n];
        JqValue[] vs = new JqValue[n];
        JqValues.InternSlot[] l1 = JqValues.internL1();
        for (int i = 0; i < n; i++) {
            int keyIdx = keyOffsets[i];
            ks[i] = doc.internKeyAt(keyIdx, l1);
            vs[i] = doc.materializeLazyAt(JqDocument.skip(tape, keyIdx));
        }
        return JqObject.ofArrays(ks, vs, n);
    }

    /** Resolve live tape key offsets once (TAG_SKIP entries excluded). */
    private int[] tapeKeyOffsets(ColdState c) {
        int[] offs = c.tapeKeyOffsets;
        if (offs != null) return offs;
        JqDocument doc = c.tapeDoc;
        long[] tape = doc.tape;
        int end = c.tapeEnd;
        int[] tmp = new int[c.tapeCount];
        int out = 0;
        int i = c.tapeIdx + 1;
        while (i < end && out < tmp.length) {
            long kw = tape[i];
            if (JqDocument.tagOf(kw) == JqDocument.TAG_SKIP) {
                i = (int) (kw & JqDocument.MASK_30);
                continue;
            }
            tmp[out++] = i;
            int valIdx = JqDocument.skip(tape, i);
            i = JqDocument.skip(tape, valIdx);
        }
        if (out != tmp.length) tmp = Arrays.copyOf(tmp, out);
        c.tapeKeyOffsets = tmp;
        return tmp;
    }

    /**
     * Compare a tape key against {@code key}. Clean ASCII keys are matched
     * directly against source UTF-8 bytes so skipped keys are never interned
     * or decoded; escaped or non-ASCII keys use the canonical intern path so
     * replacement/unescape behavior matches eager materialization.
     */
    private static boolean tapeKeyEquals(JqDocument doc, int keyIdx, String key) {
        long[] tape = doc.tape;
        long kw = tape[keyIdx];
        int tag = (int) (kw >>> 60);
        int start, len;
        if (tag == JqDocument.TAG_LONG_RANGE) {
            tag = (int) ((kw >>> 30) & JqDocument.MASK_30);
            start = (int) (tape[keyIdx + 1] >>> 32);
            len = (int) (tape[keyIdx + 1] & JqDocument.MASK_32);
        } else {
            start = (int) ((kw >>> 29) & JqDocument.MASK_31);
            len = (int) (kw & JqDocument.MASK_29);
        }
        if (tag == JqDocument.TAG_STRING_CLEAN) {
            int klen = key.length();
            boolean ascii = true;
            for (int j = 0; j < klen; j++) {
                if (key.charAt(j) >= 0x80) {
                    ascii = false;
                    break;
                }
            }
            if (ascii) {
                if (klen != len) return false;
                byte[] d = doc.data;
                for (int j = 0; j < klen; j++) {
                    if ((byte) key.charAt(j) != d[start + j]) return false;
                }
                return true;
            }
        }
        String k = doc.internKeyAt(keyIdx);
        return key == k || key.equals(k);
    }

    private int[] tapeHashSlots(ColdState c, int[] keyOffsets) {
        int[] slots = c.tapeHashSlots;
        if (slots != null) return slots;
        int count = keyOffsets.length;
        int capacity = Integer.highestOneBit(count * 2 - 1) << 1;
        int mask = capacity - 1;
        int[] tmp = new int[capacity];
        Arrays.fill(tmp, -1);
        JqDocument doc = c.tapeDoc;
        JqValues.InternSlot[] l1 = JqValues.internL1();
        for (int ord = 0; ord < count; ord++) {
            String k = doc.internKeyAt(keyOffsets[ord], l1);
            int slot = mix(k.hashCode()) & mask;
            while (tmp[slot] >= 0) slot = (slot + 1) & mask;
            tmp[slot] = ord;
        }
        c.tapeHashSlots = tmp;
        return tmp;
    }

    private int findTapeKeyIdxLinear(String key, ColdState c) {
        JqDocument doc = c.tapeDoc;
        long[] tape = doc.tape;
        int end = c.tapeEnd;
        int i = c.tapeIdx + 1;
        while (i < end) {
            long kw = tape[i];
            if (JqDocument.tagOf(kw) == JqDocument.TAG_SKIP) {
                i = (int) (kw & JqDocument.MASK_30);
                continue;
            }
            if (tapeKeyEquals(doc, i, key)) return i;
            int valIdx = JqDocument.skip(tape, i);
            i = JqDocument.skip(tape, valIdx);
        }
        return -1;
    }

    private int findTapeOrdinalLinear(String key, ColdState c) {
        JqDocument doc = c.tapeDoc;
        long[] tape = doc.tape;
        int end = c.tapeEnd;
        int i = c.tapeIdx + 1;
        int ord = 0;
        while (i < end) {
            long kw = tape[i];
            if (JqDocument.tagOf(kw) == JqDocument.TAG_SKIP) {
                i = (int) (kw & JqDocument.MASK_30);
                continue;
            }
            if (tapeKeyEquals(doc, i, key)) return ord;
            int valIdx = JqDocument.skip(tape, i);
            i = JqDocument.skip(tape, valIdx);
            ord++;
        }
        return -1;
    }

    private int findTapeKeyIdxIndexed(String key, ColdState c, int[] keyOffsets, int[] slots) {
        int mask = slots.length - 1;
        int slot = mix(key.hashCode()) & mask;
        while (true) {
            int ord = slots[slot];
            if (ord < 0) return -1;
            int keyIdx = keyOffsets[ord];
            if (tapeKeyEquals(c.tapeDoc, keyIdx, key)) return keyIdx;
            slot = (slot + 1) & mask;
        }
    }

    private int findTapeKeyIdx(String key, ColdState c) {
        if (c.tapeCount <= HASH_THRESHOLD) return findTapeKeyIdxLinear(key, c);
        if (c.tapeHashSlots == null) {
            int lookups = c.tapeLookups;
            if (lookups < TAPE_INDEX_THRESHOLD) {
                c.tapeLookups = lookups + 1;
                return findTapeKeyIdxLinear(key, c);
            }
        }
        int[] keyOffsets = tapeKeyOffsets(c);
        int[] slots = tapeHashSlots(c, keyOffsets);
        return findTapeKeyIdxIndexed(key, c, keyOffsets, slots);
    }

    private int findTapeOrdinal(String key, ColdState c) {
        if (c.tapeCount <= HASH_THRESHOLD) return findTapeOrdinalLinear(key, c);
        if (c.tapeHashSlots == null) {
            int lookups = c.tapeLookups;
            if (lookups < TAPE_INDEX_THRESHOLD) {
                c.tapeLookups = lookups + 1;
                return findTapeOrdinalLinear(key, c);
            }
        }
        int[] keyOffsets = tapeKeyOffsets(c);
        int[] slots = tapeHashSlots(c, keyOffsets);
        int mask = slots.length - 1;
        int slot = mix(key.hashCode()) & mask;
        while (true) {
            int ord = slots[slot];
            if (ord < 0) return -1;
            if (tapeKeyEquals(c.tapeDoc, keyOffsets[ord], key)) return ord;
            slot = (slot + 1) & mask;
        }
    }

    private int findTapeValueIdx(String key, ColdState c) {
        int keyIdx = findTapeKeyIdx(key, c);
        return keyIdx < 0 ? -1 : JqDocument.skip(c.tapeDoc.tape, keyIdx);
    }

    private JqValue tapeGet(String key, ColdState c) {
        int idx = findTapeValueIdx(key, c);
        return idx >= 0 ? c.tapeDoc.materializeLazyAt(idx) : JqNull.NULL;
    }

    private int findTapeEntryIndex(String key, ColdState c) {
        return findTapeOrdinal(key, c);
    }

    private ColdState ensureCold() {
        ColdState c = this.cold;
        if (c == null) {
            c = new ColdState(null);
            this.cold = c;
        }
        return c;
    }

    // ========================================================================
    //  Factory methods
    // ========================================================================

    /** Create from a Map with defensive copy. */
    public static JqObject of(Map<String, JqValue> fields) {
        if (fields.isEmpty()) return EMPTY;
        // Copy into arrays preserving insertion order
        int n = fields.size();
        String[] keys = new String[n];
        JqValue[] vals = new JqValue[n];
        int i = 0;
        for (var entry : fields.entrySet()) {
            keys[i] = entry.getKey();
            vals[i] = entry.getValue();
            i++;
        }
        return new JqObject(keys, vals, n);
    }

    /**
     * Create from a LinkedHashMap without copying the map contents.
     * Converts to parallel arrays for cache-friendly access.
     * The caller must not modify the map after this call.
     */
    public static JqObject ofTrusted(LinkedHashMap<String, JqValue> fields) {
        if (fields.isEmpty()) return EMPTY;
        int n = fields.size();
        String[] keys = new String[n];
        JqValue[] vals = new JqValue[n];
        int i = 0;
        for (var entry : fields.entrySet()) {
            keys[i] = entry.getKey();
            vals[i] = entry.getValue();
            i++;
        }
        return new JqObject(keys, vals, n);
    }

    /**
     * Create wrapping an external Map without copying.
     * Used by lazy adapter wrappers (Jackson LazyObjectMap, fastjson2 LazyObjectMap).
     * The caller must guarantee the map is not modified after this call.
     */
    public static JqObject ofTrusted(Map<String, JqValue> fields) {
        if (fields.isEmpty()) return EMPTY;
        if (fields instanceof LinkedHashMap<String, JqValue> lhm) {
            return ofTrusted(lhm);
        }
        // External map mode (lazy adapters)
        return new JqObject(fields);
    }

    /**
     * Create directly from parallel arrays. The caller must guarantee
     * the arrays are not modified after this call.
     */
    public static JqObject ofArrays(String[] keys, JqValue[] values, int size) {
        if (size == 0) return EMPTY;
        return new JqObject(keys, values, size);
        // Hash index built lazily on first get()/has() call for objects > HASH_THRESHOLD
    }

    /**
     * Return an equal object sharing the given key array (which must hold the
     * same keys in the same order). Used by parsers to share identical key
     * sets across documents with repeated schemas: the values array is reused
     * as-is, so callers must also treat it as immutable afterwards.
     */
    public JqObject withSharedKeys(String[] sharedKeys) {
        if (size == 0) return EMPTY;
        return new JqObject(sharedKeys, values, size);
    }

    public static JqObject of(String key, JqValue value) {
        return new JqObject(new String[]{key}, new JqValue[]{value}, 1);
    }

    /**
     * Create a JqObject from key-value pairs, preserving insertion order.
     *
     * @throws IllegalArgumentException if the number of rest arguments is odd
     */
    public static JqObject of(String key1, JqValue value1, String key2, JqValue value2, Object... rest) {
        if (rest.length % 2 != 0) {
            throw new IllegalArgumentException("Arguments must be key-value pairs");
        }
        int n = 2 + rest.length / 2;
        String[] keys = new String[n];
        JqValue[] vals = new JqValue[n];
        keys[0] = key1; vals[0] = value1;
        keys[1] = key2; vals[1] = value2;
        for (int i = 0; i < rest.length; i += 2) {
            keys[2 + i / 2] = (String) rest[i];
            vals[2 + i / 2] = (JqValue) rest[i + 1];
        }
        return new JqObject(keys, vals, n);
    }

    // ========================================================================
    //  Convenience factories with primitive values
    // ========================================================================

    /** Create a single-field object with a String value. */
    public static JqObject of(String key, String value) {
        return of(key, JqString.of(value));
    }

    /** Create a single-field object with a long value. */
    public static JqObject of(String key, long value) {
        return of(key, JqNumber.of(value));
    }

    /** Create a single-field object with a double value. */
    public static JqObject of(String key, double value) {
        return of(key, JqNumber.of(value));
    }

    /**
     * Create a JqObject from key-value pairs with automatic value wrapping.
     * Keys must be {@code String}. Values are auto-wrapped:
     * <ul>
     *   <li>{@code null} → {@link JqNull#NULL}</li>
     *   <li>{@link JqValue} → used as-is</li>
     *   <li>{@link String} → {@link JqString#of(String)}</li>
     *   <li>{@link Number} → {@link JqNumber#of(Number)}</li>
     *   <li>{@link Boolean} → {@link JqBoolean#of(boolean)}</li>
     * </ul>
     *
     * <p>This enables concise object construction without explicit wrapping:</p>
     * <pre>{@code
     * JqObject obj = JqObject.ofEntries(
     *     "type", "header",
     *     "text", "Hello world",
     *     "count", 42,
     *     "active", true,
     *     "nested", someJqValue
     * );
     * }</pre>
     *
     * @throws IllegalArgumentException if the number of arguments is odd or a key is not a String
     */
    public static JqObject ofEntries(Object... keysAndValues) {
        if (keysAndValues.length == 0) return EMPTY;
        if (keysAndValues.length % 2 != 0) {
            throw new IllegalArgumentException("Arguments must be key-value pairs (got " + keysAndValues.length + " arguments)");
        }
        int n = keysAndValues.length / 2;
        String[] keys = new String[n];
        JqValue[] vals = new JqValue[n];
        for (int i = 0; i < n; i++) {
            Object key = keysAndValues[i * 2];
            if (!(key instanceof String k)) {
                throw new IllegalArgumentException("Key at position " + (i * 2) + " must be a String, got: " + (key == null ? "null" : key.getClass().getName()));
            }
            keys[i] = k;
            vals[i] = coerceToJqValue(keysAndValues[i * 2 + 1]);
        }
        return new JqObject(keys, vals, n);
    }

    /** Coerce a Java object to a JqValue for the auto-wrapping factory methods. */
    private static JqValue coerceToJqValue(Object value) {
        if (value == null) return JqNull.NULL;
        if (value instanceof JqValue jv) return jv;
        if (value instanceof String s) return JqString.of(s);
        if (value instanceof Number n) return JqNumber.of(n);
        if (value instanceof Boolean b) return JqBoolean.of(b);
        throw new IllegalArgumentException("Cannot coerce " + value.getClass().getName() + " to JqValue. " +
                "Supported types: null, JqValue, String, Number, Boolean");
    }

    // ========================================================================
    //  Copy-on-write mutation methods
    // ========================================================================

    /**
     * Returns a new JqObject with the field added or replaced.
     * If the key already exists, the value is replaced at its current position
     * (preserving insertion order). If the key is new, it is appended.
     */
    public JqObject with(String key, JqValue value) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        if (isTapeBacked()) return toArrayBacked().with(key, value);
        if (keys == null) {
            var map = new LinkedHashMap<>(cold.externalMap);
            map.put(key, value);
            return JqObject.ofTrusted(map);
        }
        // Check if key exists (replace in place)
        for (int i = 0; i < size; i++) {
            if (key.equals(keys[i])) {
                JqValue[] newValues = Arrays.copyOf(values, size);
                newValues[i] = value;
                return new JqObject(Arrays.copyOf(keys, size), newValues, size);
            }
        }
        // New key: extend arrays by 1
        String[] newKeys = Arrays.copyOf(keys, size + 1);
        JqValue[] newValues = Arrays.copyOf(values, size + 1);
        newKeys[size] = key;
        newValues[size] = value;
        return new JqObject(newKeys, newValues, size + 1);
    }

    /**
     * Returns a new JqObject with the field removed.
     * No-op (returns this) if the key doesn't exist.
     *
     * <p>For bulk removal of multiple keys, prefer building a new object
     * with selective inclusion via {@link Builder} instead of chaining
     * {@code without()} calls (each call copies arrays).</p>
     */
    public JqObject without(String key) {
        Objects.requireNonNull(key, "key");
        if (isTapeBacked()) return toArrayBacked().without(key);
        if (keys == null) {
            Map<String, JqValue> ext = cold.externalMap;
            if (!ext.containsKey(key)) return this;
            var map = new LinkedHashMap<>(ext);
            map.remove(key);
            return map.isEmpty() ? EMPTY : JqObject.ofTrusted(map);
        }
        // Find key index
        int idx = -1;
        for (int i = 0; i < size; i++) {
            if (key.equals(keys[i])) { idx = i; break; }
        }
        if (idx < 0) return this; // key not found
        if (size == 1) return EMPTY;
        // Create new arrays without the entry at idx
        String[] newKeys = new String[size - 1];
        JqValue[] newValues = new JqValue[size - 1];
        System.arraycopy(keys, 0, newKeys, 0, idx);
        System.arraycopy(keys, idx + 1, newKeys, idx, size - idx - 1);
        System.arraycopy(values, 0, newValues, 0, idx);
        System.arraycopy(values, idx + 1, newValues, idx, size - idx - 1);
        return new JqObject(newKeys, newValues, size - 1);
    }

    /**
     * Returns a new JqObject with all fields from {@code other} merged in.
     * Shallow merge: overlapping keys take the value from {@code other},
     * preserving their position from {@code this}. New keys from {@code other}
     * are appended at the end.
     *
     * <p>Matches jq {@code +} operator semantics:
     * {@code {"a":1,"b":2} + {"b":3,"c":4} = {"a":1,"b":3,"c":4}}</p>
     *
     * <p>For deep recursive merge, use the {@code *} operator
     * ({@link JqValue#multiply}).</p>
     */
    public JqObject merge(JqObject other) {
        if (isTapeBacked()) return toArrayBacked().merge(other);
        if (other.isTapeBacked()) other = other.toArrayBacked();
        if (other.keys != null ? other.size == 0 : other.cold.externalMap.isEmpty()) return this;
        if (this.keys != null ? this.size == 0 : this.cold.externalMap.isEmpty()) return other;

        // Use builder for clean construction
        int thisSize = keys == null ? cold.externalMap.size() : size;
        int otherSize = other.keys == null ? other.cold.externalMap.size() : other.size;
        var builder = new Builder(thisSize + otherSize);

        // Add all entries from this
        if (keys == null) {
            for (var e : cold.externalMap.entrySet()) builder.put(e.getKey(), e.getValue());
        } else {
            for (int i = 0; i < size; i++) builder.put(keys[i], values[i]);
        }

        // Merge entries from other (replaces in place for existing keys, appends new)
        if (other.keys == null) {
            for (var e : other.cold.externalMap.entrySet()) builder.put(e.getKey(), e.getValue());
        } else {
            for (int i = 0; i < other.size; i++) builder.put(other.keys[i], other.values[i]);
        }

        return builder.build();
    }

    // ========================================================================
    //  Builder for incremental construction
    // ========================================================================

    /** Create a builder for constructing a JqObject incrementally. */
    public static Builder builder() {
        return new Builder(8);
    }

    /** Create a builder with a hint for the expected number of fields. */
    public static Builder builder(int expectedSize) {
        return new Builder(expectedSize);
    }

    /**
     * Builder for constructing a JqObject incrementally using direct array
     * construction (no LinkedHashMap intermediate).
     *
     * <p>{@code put()} performs scan-and-replace for duplicate keys:
     * {@code builder.put("x", 1).put("x", 2).build()} produces {@code {"x": 2}}.</p>
     */
    public static final class Builder {
        private String[] keys;
        private JqValue[] values;
        private int size;
        // Duplicate-check index, created lazily once the builder outgrows
        // linear-scan range. Null for small builders — the common case — so
        // they pay no allocation. Threshold mirrors the lookup cutoff: linear
        // scan at or below 32 keys, hash above. Slots pack the mixed hash in
        // the high 32 bits and the 1-based position in the low 32 bits
        // (0 = empty), matching the flat duplicate tables in JqValues: no
        // per-key HashMap nodes and no resize pointer chasing.
        private long[] index;
        private static final int INDEX_THRESHOLD = 32;
        private static final int INDEX_INITIAL_CAPACITY = 64;

        Builder(int expectedSize) {
            keys = new String[Math.max(expectedSize, 4)];
            values = new JqValue[keys.length];
        }

        /**
         * Probe a live index. Returns the key's position when present, or the
         * bitwise complement of the empty slot to insert into when absent.
         */
        private int findIndexed(String key, int hash) {
            long[] slots = index;
            int mask = slots.length - 1;
            int slot = hash & mask;
            while (true) {
                long entry = slots[slot];
                if (entry == 0) return ~slot;
                int pos = (int) entry - 1;
                if ((int) (entry >>> 32) == hash
                        && (keys[pos] == key || key.equals(keys[pos]))) {
                    return pos;
                }
                slot = (slot + 1) & mask;
            }
        }

        private static void insertIndexSlot(long[] slots, int mask, String key, int pos,
                int hash) {
            int slot = hash & mask;
            while (slots[slot] != 0) slot = (slot + 1) & mask;
            slots[slot] = ((long) hash << 32) | (pos + 1);
        }

        private static void insertIndexSlot(long[] slots, int mask, String key, int pos) {
            insertIndexSlot(slots, mask, key, pos, mix(key.hashCode()));
        }

        private static long[] buildIndex(String[] keys, int count) {
            int cap = INDEX_INITIAL_CAPACITY;
            // The caller inserts one more key immediately after promotion.
            while (cap * 3 <= (count + 1) * 4) cap <<= 1;
            long[] slots = new long[cap];
            int mask = cap - 1;
            for (int i = 0; i < count; i++) insertIndexSlot(slots, mask, keys[i], i);
            return slots;
        }

        private static long[] growIndex(long[] slots) {
            long[] grown = new long[slots.length << 1];
            int mask = grown.length - 1;
            for (long entry : slots) {
                if (entry == 0) continue;
                int slot = (int) (entry >>> 32) & mask;
                while (grown[slot] != 0) slot = (slot + 1) & mask;
                grown[slot] = entry;
            }
            return grown;
        }

        /** Add or replace a field with a JqValue. Java {@code null} is treated as {@link JqNull#NULL}. */
        public Builder put(String key, JqValue value) {
            Objects.requireNonNull(key, "key");
            if (value == null) value = JqNull.NULL;
            if (index != null) {
                int hash = mix(key.hashCode());
                int found = findIndexed(key, hash);
                if (found >= 0) {
                    values[found] = value;
                    return this;
                }
                int emptySlot = ~found;
                if (size >= keys.length) {
                    keys = Arrays.copyOf(keys, keys.length * 2);
                    values = Arrays.copyOf(values, values.length * 2);
                }
                if ((size + 1) * 4 >= index.length * 3) {
                    index = growIndex(index);
                    insertIndexSlot(index, index.length - 1, key, size, hash);
                } else {
                    index[emptySlot] = ((long) hash << 32) | (size + 1);
                }
                keys[size] = key;
                values[size] = value;
                size++;
                return this;
            }
            // Small builder: scan for existing key (replace in place)
            for (int i = 0; i < size; i++) {
                if (key == keys[i] || key.equals(keys[i])) {
                    values[i] = value;
                    return this;
                }
            }
            if (size >= INDEX_THRESHOLD) {
                index = buildIndex(keys, size);
            }
            // New key: append
            if (size >= keys.length) {
                keys = Arrays.copyOf(keys, keys.length * 2);
                values = Arrays.copyOf(values, values.length * 2);
            }
            if (index != null) {
                insertIndexSlot(index, index.length - 1, key, size);
            }
            keys[size] = key;
            values[size] = value;
            size++;
            return this;
        }

        /** Add or replace a field with a String value. */
        public Builder put(String key, String value) { return put(key, JqString.of(value)); }

        /** Add or replace a field with a long value. */
        public Builder put(String key, long value) { return put(key, JqNumber.of(value)); }

        /** Add or replace a field with a double value. */
        public Builder put(String key, double value) { return put(key, JqNumber.of(value)); }

        /** Add or replace a field with a boolean value. */
        public Builder put(String key, boolean value) { return put(key, JqBoolean.of(value)); }

        /** Add a null-valued field. */
        public Builder putNull(String key) { return put(key, JqNull.NULL); }

        /**
         * Append a field only when {@code key} is not already present.
         * Returns {@code true} if the entry was inserted, or {@code false} without
         * modifying the builder when {@code key} already exists. Uses the builder's
         * flat duplicate index above 32 keys (no per-key nodes).
         *
         * @param key   field name (non-null)
         * @param value field value ({@code null} coerced to {@link JqNull#NULL})
         * @return {@code true} if inserted, {@code false} if {@code key} already existed
         */
        public boolean putIfAbsent(String key, JqValue value) {
            Objects.requireNonNull(key, "key");
            if (value == null) value = JqNull.NULL;
            if (index != null) {
                int hash = mix(key.hashCode());
                int found = findIndexed(key, hash);
                if (found >= 0) return false;
                int emptySlot = ~found;
                if (size >= keys.length) {
                    keys = Arrays.copyOf(keys, keys.length * 2);
                    values = Arrays.copyOf(values, values.length * 2);
                }
                if ((size + 1) * 4 >= index.length * 3) {
                    index = growIndex(index);
                    insertIndexSlot(index, index.length - 1, key, size, hash);
                } else {
                    index[emptySlot] = ((long) hash << 32) | (size + 1);
                }
                keys[size] = key;
                values[size] = value;
                size++;
                return true;
            }
            for (int i = 0; i < size; i++) {
                if (key == keys[i] || key.equals(keys[i])) return false;
            }
            if (size >= INDEX_THRESHOLD) {
                index = buildIndex(keys, size);
            }
            if (size >= keys.length) {
                keys = Arrays.copyOf(keys, keys.length * 2);
                values = Arrays.copyOf(values, values.length * 2);
            }
            if (index != null) {
                insertIndexSlot(index, index.length - 1, key, size);
            }
            keys[size] = key;
            values[size] = value;
            size++;
            return true;
        }

        /** Return the number of fields currently in this builder. */
        public int size() {
            return size;
        }

        /** Return the key at the given insertion-order index. */
        public String keyAt(int index) {
            return keys[index];
        }

        /**
         * True when {@code sharedKeys} has the same length as this builder and
         * holds reference-identical key instances in the same order.
         *
         * @param sharedKeys candidate shared key array
         * @return {@code true} if every key matches by reference
         */
        public boolean keysMatchReference(String[] sharedKeys) {
            if (sharedKeys.length != size) return false;
            for (int i = 0; i < size; i++) {
                if (keys[i] != sharedKeys[i]) return false;
            }
            return true;
        }

        /** Return an exact-length snapshot copy of the keys currently in this builder. */
        public String[] copyKeys() {
            return Arrays.copyOf(keys, size);
        }

        /**
         * Append a field without checking for duplicates.
         * The caller must guarantee the key is not already present in the builder.
         * Java {@code null} is treated as {@link JqNull#NULL}, mirroring {@link #put}.
         * Used by the VM for {@code BUILD_OBJECT} with compile-time-known unique keys.
         */
        public Builder putUnchecked(String key, JqValue value) {
            if (value == null) value = JqNull.NULL;
            if (size >= keys.length) {
                keys = Arrays.copyOf(keys, keys.length * 2);
                values = Arrays.copyOf(values, values.length * 2);
            }
            // The contract guarantees absence, but the index (if live) must
            // still learn the key so a later put() finds it for replace.
            if (index != null) {
                if ((size + 1) * 4 >= index.length * 3) {
                    index = growIndex(index);
                }
                insertIndexSlot(index, index.length - 1, key, size);
            }
            keys[size] = key;
            values[size] = value;
            size++;
            return this;
        }

        /** Append a String-valued field without checking for duplicates. */
        public Builder putUnchecked(String key, String value) {
            return putUnchecked(key, JqString.of(value));
        }

        /** Append a long-valued field without checking for duplicates. */
        public Builder putUnchecked(String key, long value) {
            return putUnchecked(key, JqNumber.of(value));
        }

        /** Append a double-valued field without checking for duplicates. */
        public Builder putUnchecked(String key, double value) {
            return putUnchecked(key, JqNumber.of(value));
        }

        /** Append a boolean-valued field without checking for duplicates. */
        public Builder putUnchecked(String key, boolean value) {
            return putUnchecked(key, JqBoolean.of(value));
        }

        /**
         * Build a nested object and add it as a field.
         * The consumer populates the child builder; the result is frozen and added.
         *
         * <pre>{@code
         * // Jackson:  var child = root.putObject("attribution"); child.put("commit", "...");
         * // jjq:
         * builder.putObject("attribution", child -> {
         *     child.put("commit", "...");
         * });
         * }</pre>
         */
        public Builder putObject(String key, java.util.function.Consumer<Builder> populate) {
            Builder child = new Builder(4);
            populate.accept(child);
            return put(key, child.build());
        }

        /**
         * Build a nested array and add it as a field.
         * The consumer populates the child array builder; the result is frozen and added.
         *
         * <pre>{@code
         * // Jackson:  var profiles = putBody.putArray("profiles"); items.forEach(p -> profiles.add(p));
         * // jjq:
         * builder.putArray("profiles", arr -> items.forEach(p -> arr.add(p)));
         * }</pre>
         */
        public Builder putArray(String key, java.util.function.Consumer<JqArray.ArrayBuilder> populate) {
            JqArray.ArrayBuilder child = JqArray.arrayBuilder();
            populate.accept(child);
            return put(key, child.build());
        }

        /** Add all entries from a Map. Duplicate keys are replaced (last wins). */
        public Builder putAll(java.util.Map<String, JqValue> map) {
            for (var entry : map.entrySet()) {
                put(entry.getKey(), entry.getValue());
            }
            return this;
        }

        /**
         * Add all fields from a JqObject. Uses zero-allocation iteration
         * over parallel arrays for array-backed objects. Duplicate keys are replaced.
         */
        public Builder putAll(JqObject obj) {
            obj.forEach(this::put);
            return this;
        }

        /** Build the JqObject. The builder should not be used after this call. */
        public JqObject build() {
            return size == 0 ? EMPTY : JqObject.ofArrays(keys, values, size);
        }

        /**
         * Build the JqObject adopting {@code sharedKeys} directly instead of the
         * builder's own key array (avoids allocating a second {@link JqObject}
         * wrapper). Callers must ensure {@code sharedKeys} matches this builder's
         * keys in order and treat both arrays as immutable afterwards.
         *
         * @param sharedKeys immutable shared key array matching this builder's keys
         * @return the built JqObject
         */
        public JqObject buildWithSharedKeys(String[] sharedKeys) {
            return size == 0 ? EMPTY : JqObject.ofArrays(sharedKeys, values, size);
        }
    }

    // ========================================================================
    //  Core accessors
    // ========================================================================

    @Override
    public Type type() { return Type.OBJECT; }

    /** Return the number of fields. */
    @Override
    public int size() {
        if (keys != null) return size;
        ColdState c = cold;
        return c.tapeDoc != null ? c.tapeCount : c.externalMap.size();
    }

    /**
     * Return the key at the given index (insertion order).
     * For array-backed objects this is O(1) with no allocation.
     * For map-backed objects, falls back to map iteration.
     *
     * @throws IndexOutOfBoundsException if index is out of range
     */
    public String keyAt(int index) {
        if (keys != null) return keys[index];
        ColdState c = cold;
        if (c.tapeDoc != null) {
            int[] keyOffsets = tapeKeyOffsets(c);
            if (index < 0 || index >= keyOffsets.length) throw new IndexOutOfBoundsException(index);
            return c.tapeDoc.internKeyAt(keyOffsets[index]);
        }
        // Map-backed: iterate to index (rare path — only for adapter-wrapped objects)
        int i = 0;
        for (String key : c.externalMap.keySet()) {
            if (i == index) return key;
            i++;
        }
        throw new IndexOutOfBoundsException(index);
    }

    /**
     * Return the value at the given index (insertion order).
     * For array-backed objects this is O(1) with no allocation.
     * For map-backed objects, falls back to map iteration.
     *
     * @throws IndexOutOfBoundsException if index is out of range
     */
    public JqValue valueAt(int index) {
        if (values != null) return values[index];
        ColdState c = cold;
        if (c.tapeDoc != null) {
            int[] keyOffsets = tapeKeyOffsets(c);
            if (index < 0 || index >= keyOffsets.length) throw new IndexOutOfBoundsException(index);
            long[] tape = c.tapeDoc.tape;
            return c.tapeDoc.materializeLazyAt(JqDocument.skip(tape, keyOffsets[index]));
        }
        // Map-backed: iterate to index (rare path — only for adapter-wrapped objects)
        int i = 0;
        for (JqValue value : c.externalMap.values()) {
            if (i == index) return value;
            i++;
        }
        throw new IndexOutOfBoundsException(index);
    }

    @Override
    public int estimatedSizeInBytes() {
        ColdState c = this.cold;
        return c != null && c.sourceLengthBytes > 0 ? c.sourceLengthBytes : 1;
    }

    /** Package-private — called by JqValues.parse() to set source byte length on root values. */
    void setSourceLengthBytes(int len) { ensureCold().sourceLengthBytes = len; }

    /**
     * O(1) allocation-free structural byte estimate for serialization buffer
     * pre-sizing when {@link #estimatedSizeInBytes()} is unset (issue #331).
     */
    long estimateSerializedBytes(int depth) {
        ColdState c = this.cold;
        if (c != null && c.sourceLengthBytes > 0) return c.sourceLengthBytes;
        if (keys == null) {
            if (c != null && c.tapeDoc != null) {
                return c.tapeDoc.estimateTapeBytes(c.tapeIdx);
            }
            int n = c != null && c.externalMap != null ? c.externalMap.size() : size;
            return n == 0 ? 2L : 2L + n * 6L;
        }
        int n = size;
        if (n == 0) return 2L;
        if (depth <= 0) return 2L + n * 8L;
        int exactLimit = depth >= 2 ? 16 : 4;
        if (n <= exactLimit) {
            long sum = 2L + (n - 1);
            for (int i = 0; i < n; i++) {
                sum += keys[i].length() + 3L + JqValues.estimateBytes(values[i], depth - 1);
            }
            return sum;
        }
        if (depth == 1) {
            int mid = n >>> 1;
            long e0 = keys[0].length() + 4L + JqValues.estimateBytes(values[0], 0);
            long e1 = keys[mid].length() + 4L + JqValues.estimateBytes(values[mid], 0);
            long e2 = keys[n - 1].length() + 4L + JqValues.estimateBytes(values[n - 1], 0);
            long med = JqValues.medianOf3(e0, e1, e2);
            return 1L + e0 + e1 + e2 + JqValues.capExtrapolated(n - 3, med, 6L);
        }
        int q1 = n >>> 2;
        int q2 = n >>> 1;
        int q3 = n - 1 - q1;
        long e0 = keys[0].length() + 4L + JqValues.estimateBytes(values[0], depth - 1);
        long e1 = keys[q1].length() + 4L + JqValues.estimateBytes(values[q1], depth - 1);
        long e2 = keys[q2].length() + 4L + JqValues.estimateBytes(values[q2], depth - 1);
        long e3 = keys[q3].length() + 4L + JqValues.estimateBytes(values[q3], depth - 1);
        long e4 = keys[n - 1].length() + 4L + JqValues.estimateBytes(values[n - 1], depth - 1);
        long med = JqValues.medianOf5(e0, e1, e2, e3, e4);
        return 1L + e0 + e1 + e2 + e3 + e4 + JqValues.capExtrapolated(n - 5, med, 6L);
    }

    /** Package-private: backing document when tape-backed and compact-serializable, else null. */
    JqDocument compactTapeDoc() {
        if (keys != null) return null;
        ColdState c = cold;
        return c != null && c.tapeDoc != null && c.tapeDoc.compactLayout ? c.tapeDoc : null;
    }

    /** Package-private: tape index when {@link #compactTapeDoc()} is non-null. */
    int compactTapeIdx() {
        return cold.tapeIdx;
    }

    /**
     * Iterate all fields with zero allocation for array-backed objects.
     * Avoids {@link java.util.Map.Entry} creation that {@link #entries()} requires.
     */
    public void forEach(java.util.function.BiConsumer<String, JqValue> action) {
        if (keys == null) {
            ColdState c = cold;
            if (c.tapeDoc != null) {
                JqDocument doc = c.tapeDoc;
                long[] tape = doc.tape;
                JqValues.InternSlot[] l1 = JqValues.internL1();
                for (int keyIdx : tapeKeyOffsets(c)) {
                    String key = doc.internKeyAt(keyIdx, l1);
                    action.accept(key, doc.materializeLazyAt(JqDocument.skip(tape, keyIdx)));
                }
            } else {
                c.externalMap.forEach(action);
            }
        } else {
            for (int i = 0; i < size; i++) action.accept(keys[i], values[i]);
        }
    }

    /** Return the field names as a Set (insertion order preserved). */
    public java.util.Set<String> keys() { return objectValue().keySet(); }

    /** Return the field values as a Collection (insertion order preserved). */
    public java.util.Collection<JqValue> values() { return objectValue().values(); }

    /**
     * Return field values as a List (zero-copy for array-backed objects).
     * For array-backed objects, returns a lightweight wrapper over the internal values array.
     * For map-backed objects, copies values into a new ArrayList.
     * Used by the VM's EACH opcode to avoid ArrayList copy on every {@code .[]}.
     */
    public java.util.List<JqValue> valuesAsList() {
        if (keys == null) {
            ColdState c = cold;
            if (c.tapeDoc != null) {
                int[] keyOffsets = tapeKeyOffsets(c);
                var list = new java.util.ArrayList<JqValue>(keyOffsets.length);
                JqDocument doc = c.tapeDoc;
                long[] tape = doc.tape;
                for (int keyIdx : keyOffsets) {
                    list.add(doc.materializeLazyAt(JqDocument.skip(tape, keyIdx)));
                }
                return list;
            }
            return new java.util.ArrayList<>(c.externalMap.values());
        }
        if (size == 0) return java.util.List.of();
        return java.util.Arrays.asList(values).subList(0, size);
    }

    /** Return the field entries as a Set (insertion order preserved). */
    public java.util.Set<Map.Entry<String, JqValue>> entries() { return objectValue().entrySet(); }

    @Override
    public Map<String, JqValue> objectValue() {
        if (keys == null) {
            ColdState c = cold;
            if (c.tapeDoc != null) {
                Map<String, JqValue> mv = c.mapView;
                if (mv != null) return mv;
                mv = new TapeBackedMap();
                c.mapView = mv;
                return mv;
            }
            return c.externalMap;
        }
        ColdState c = this.cold;
        if (c != null) {
            Map<String, JqValue> mv = c.mapView;
            if (mv != null) return mv;
        }
        return buildMapView();
    }

    private Map<String, JqValue> buildMapView() {
        ColdState c = ensureCold();
        Map<String, JqValue> mv = new ArrayBackedMap();
        c.mapView = mv;
        return mv;
    }



    /**
     * Get a field value by key. Returns {@link JqNull#NULL} for missing keys.
     *
     * <p>This method requires the caller to already have a {@code JqObject} reference.
     * For null-safe chaining across values of unknown type, use
     * {@link JqValue#getField(String)} instead — it accepts any {@code JqValue} and
     * returns {@link JqNull#NULL} for non-objects without throwing.</p>
     *
     * <p>Lookup strategy (following SwissTable/IndexMap patterns):</p>
     * <ul>
     *   <li>Size 0: immediate return</li>
     *   <li>Size 1: direct identity-then-equals check (no loop, no hash)</li>
     *   <li>Size 2-{@value #HASH_THRESHOLD}: linear scan with identity-then-equals</li>
     *   <li>Size &gt; {@value #HASH_THRESHOLD}: open-addressing hash index (int[] with linear probing)</li>
     * </ul>
     * Identity is checked before equality throughout, so canonical keys
     * (see {@link JqValues#internFieldName}) skip character comparison.
     */
    public JqValue get(String key) {
        String[] ks = this.keys;
        if (ks == null) {
            ColdState c = cold;
            if (c.tapeDoc != null) return tapeGet(key, c);
            JqValue v = c.externalMap.get(key);
            return v != null ? v : JqNull.NULL;
        }
        if (size == 0) return JqNull.NULL;
        if (size == 1) return key == ks[0] || key.equals(ks[0]) ? values[0] : JqNull.NULL;
        if (size <= HASH_THRESHOLD) {
            for (int i = 0; i < size; i++) {
                if (key == ks[i]) return values[i];
            }
            int idx = linearScanEquals(key);
            return idx >= 0 ? values[idx] : JqNull.NULL;
        }
        int idx = hashLookup(key);
        return idx >= 0 ? values[idx] : JqNull.NULL;
    }

    /**
     * Get a field value if the key exists, returning an {@link java.util.Optional}.
     * Returns an empty Optional for missing keys, {@code Optional.of(value)} for
     * present keys — including {@code Optional.of(JqNull.NULL)} when the key is
     * present with a JSON null value.
     *
     * <p>This distinguishes between "key missing" and "key present with null value",
     * unlike {@link #get(String)} which returns {@link JqNull#NULL} for both cases.</p>
     *
     * @param key the field name to look up
     * @return Optional containing the value, or empty if the key is missing
     * @see #get(String)
     * @see #has(String)
     */
    public Optional<JqValue> tryGet(String key) {
        String[] ks = this.keys;
        if (ks == null) {
            ColdState c = cold;
            if (c.tapeDoc != null) {
                int idx = findTapeValueIdx(key, c);
                return idx >= 0 ? Optional.of(c.tapeDoc.materializeLazyAt(idx)) : Optional.empty();
            }
            // External maps (lazy adapters) never store Java null — JqNull.NULL is used instead.
            // If get() returns null, the key does not exist.
            JqValue v = c.externalMap.get(key);
            return v != null ? Optional.of(v) : Optional.empty();
        }
        if (size == 0) return Optional.empty();
        if (size == 1) return key == ks[0] || key.equals(ks[0]) ? Optional.of(values[0]) : Optional.empty();
        int idx = size <= HASH_THRESHOLD ? linearScan(key) : hashLookup(key);
        return idx >= 0 ? Optional.of(values[idx]) : Optional.empty();
    }


    public boolean has(String key) {
        String[] ks = this.keys;
        if (ks == null) {
            ColdState c = cold;
            if (c.tapeDoc != null) return findTapeValueIdx(key, c) >= 0;
            return c.externalMap.containsKey(key);
        }
        if (size == 0) return false;
        if (size == 1) return key == ks[0] || key.equals(ks[0]);
        return (size <= HASH_THRESHOLD ? linearScan(key) : hashLookup(key)) >= 0;
    }

    /**
     * Two-pass linear scan for small objects ({@code size <= HASH_THRESHOLD}):
     * check reference identity across all slots first so interned hits never
     * chase {@code String.equals} on non-matching keys, then fall back to
     * {@code equals} for non-interned caller strings.
     */
    private int linearScan(String key) {
        for (int i = 0; i < size; i++) {
            if (key == keys[i]) return i;
        }
        return linearScanEquals(key);
    }

    private int linearScanEquals(String key) {
        for (int i = 0; i < size; i++) {
            if (key.equals(keys[i])) return i;
        }
        return -1;
    }


    /**
     * Look up a key in the hash index. Returns the index into keys[]/values[],
     * or -1 if not found. Uses open-addressing with linear probing.
     */
    /**
     * Spread hash bits before masking. Multiplicative hashing with the golden ratio
     * constant avoids clustering from String.hashCode() low-bit collisions.
     * Same function as in {@link JqValues} intern table.
     * @see <a href="https://lemire.me/blog/2015/10/22/faster-hashing-without-effort/">Lemire: Faster hashing without effort</a>
     */
    static int mix(int h) {
        h *= 0x9E3779B1;
        return h ^ (h >>> 16);
    }

    private int hashLookup(String key) {
        int[] slots = hashSlots;
        if (slots == null) {
            slots = buildHashSlots();
        }
        int mask = slots.length - 1;
        int slot = mix(key.hashCode()) & mask;
        while (true) {
            int idx = slots[slot];
            if (idx < 0) return -1; // empty slot
            if (key == keys[idx] || key.equals(keys[idx])) return idx;
            slot = (slot + 1) & mask; // linear probe
        }
    }

    /**
     * Return the positional index of a key (insertion order), or -1 if absent.
     * Same lookup strategy as {@link #get(String)} but returns the index
     * instead of the value, enabling resolve-once iteration over uniform
     * object arrays (see the VM's fused field-collection path).
     * For map-backed objects this scans in iteration order (O(n)),
     * consistent with {@link #keyAt(int)} and {@link #valueAt(int)}.
     */
    public int indexOfKey(String key) {
        String[] ks = this.keys;
        if (ks == null) {
            ColdState c = cold;
            if (c.tapeDoc != null) return findTapeEntryIndex(key, c);
            int i = 0;
            for (String k : c.externalMap.keySet()) {
                if (key == k || key.equals(k)) return i;
                i++;
            }
            return -1;
        }
        if (size == 0) return -1;
        if (size == 1) return (key == ks[0] || key.equals(ks[0])) ? 0 : -1;
        return size <= HASH_THRESHOLD ? linearScan(key) : hashLookup(key);
    }

    /**
     * True if this object shares its keys array with another object
     * (same reference — same layout, so positional indices are interchangeable).
     * Only array-backed objects with an identical keys reference share;
     * map-backed objects never share. Used by the VM to skip repeated hash
     * lookups when iterating uniform object arrays.
     */
    public boolean sharesKeysWith(JqObject other) {
        return this.keys != null && this.keys == other.keys;
    }

    /**
     * True if this object is array-backed, meaning positional access via
     * {@link #valueAt(int)} is O(1).
     */
    public boolean isArrayBacked() {
        return keys != null;
    }

    /**
     * Build the open-addressing hash index. Uses a power-of-2 sized int[] array
     * with load factor ~50% for fast probing. No Node/Integer allocation —
     * just a flat int array mapping hash slots to key indices.
     */
    private int[] buildHashSlots() {
        // Size to next power of 2, at least 2x the number of keys for ~50% load
        int capacity = Integer.highestOneBit(size * 2 - 1) << 1;
        int mask = capacity - 1;
        int[] slots = new int[capacity];
        java.util.Arrays.fill(slots, -1);
        for (int i = 0; i < size; i++) {
            // Mix hash bits before masking to avoid clustering from String.hashCode()
            // low-bit collisions (e.g., PCP metric keys sharing low 12 bits).
            // See https://lemire.me/blog/2015/10/22/faster-hashing-without-effort/
            int slot = mix(keys[i].hashCode()) & mask;
            while (slots[slot] >= 0) {
                slot = (slot + 1) & mask; // linear probe
            }
            slots[slot] = i;
        }
        this.hashSlots = slots;
        return slots;
    }

    /**
     * Deep merge: for overlapping keys where both values are JqObject,
     * recursively merge them. For all other overlapping keys, {@code other}'s
     * value wins. Matches jq {@code *} operator semantics for objects.
     *
     * <p>Unlike {@link #merge(JqObject)} which is shallow (jq {@code +}),
     * this method recurses into nested objects.</p>
     *
     * @throws JqTypeError if recursion exceeds {@link JqValue#MAX_MERGE_DEPTH}
     */
    public JqObject deepMerge(JqObject other) {
        return deepMerge(other, 0);
    }

    private JqObject deepMerge(JqObject other, int depth) {
        // Use iterative approach with explicit stack to avoid StackOverflowError
        // on deeply nested structures (e.g., reduce range(10000) as $_ ({}; {a: .}) * .)
        record MergeFrame(Builder builder, String key) {}
        var frames = new java.util.ArrayDeque<MergeFrame>();
        JqObject left = this, right = other;

        while (true) {
            if (depth + frames.size() > JqValue.MAX_MERGE_DEPTH) {
                throw new JqTypeError("Object merge too deep");
            }
            if (left.isTapeBacked()) left = left.toArrayBacked();
            if (right.isTapeBacked()) right = right.toArrayBacked();
            if (right.keys != null ? right.size == 0 : right.cold.externalMap.isEmpty()) break;
            if (left.keys != null ? left.size == 0 : left.cold.externalMap.isEmpty()) { left = right; break; }

            int leftSize = left.keys == null ? left.cold.externalMap.size() : left.size;
            int rightSize = right.keys == null ? right.cold.externalMap.size() : right.size;
            var builder = new Builder(leftSize + rightSize);

            // Add all from left
            if (left.keys == null) {
                for (var e : left.cold.externalMap.entrySet()) builder.put(e.getKey(), e.getValue());
            } else {
                for (int i = 0; i < left.size; i++) builder.put(left.keys[i], left.values[i]);
            }

            // Merge from right — find at most one key to tail-recurse on
            String tailKey = null;
            JqObject tailLeft = null, tailRight = null;
            if (right.keys == null) {
                for (var e : right.cold.externalMap.entrySet()) {
                    JqValue existing = left.get(e.getKey());
                    if (existing instanceof JqObject eo && e.getValue() instanceof JqObject ov) {
                        if (tailKey == null) {
                            tailKey = e.getKey();
                            tailLeft = eo;
                            tailRight = ov;
                        } else {
                            builder.put(e.getKey(), eo.deepMerge(ov, depth + frames.size() + 1));
                        }
                    } else {
                        builder.put(e.getKey(), e.getValue());
                    }
                }
            } else {
                for (int i = 0; i < right.size; i++) {
                    JqValue existing = left.get(right.keys[i]);
                    if (existing instanceof JqObject eo && right.values[i] instanceof JqObject ov) {
                        if (tailKey == null) {
                            tailKey = right.keys[i];
                            tailLeft = eo;
                            tailRight = ov;
                        } else {
                            builder.put(right.keys[i], eo.deepMerge(ov, depth + frames.size() + 1));
                        }
                    } else {
                        builder.put(right.keys[i], right.values[i]);
                    }
                }
            }

            if (tailKey == null) {
                // No recursive merge needed — build and unwind
                left = builder.build();
                break;
            }

            // Push this level and iterate deeper on the tail key
            frames.push(new MergeFrame(builder, tailKey));
            left = tailLeft;
            right = tailRight;
        }

        // Unwind the stack
        JqObject result = left;
        while (!frames.isEmpty()) {
            var frame = frames.pop();
            frame.builder.put(frame.key, result);
            result = frame.builder.build();
        }
        return result;
    }

    /**
     * Returns a cached JqArray of sorted JqString-wrapped keys.
     * Used by the {@code keys} builtin to avoid re-sorting and
     * re-wrapping key strings on repeated calls on the same object.
     */
    public JqArray sortedKeysAsArray() {
        ColdState c = this.cold;
        if (c != null) {
            JqArray cached = c.cachedKeysArray;
            if (cached != null) return cached;
        }
        return buildSortedKeysArray();
    }

    private JqArray buildSortedKeysArray() {
        ColdState c = ensureCold();
        String[] sorted = sortedKeys(c);
        JqValue[] wrapped = new JqValue[sorted.length];
        for (int i = 0; i < sorted.length; i++) {
            wrapped[i] = JqString.of(sorted[i]);
        }
        JqArray cached = JqArray.ofTrusted(wrapped);
        c.cachedKeysArray = cached;
        return cached;
    }

    /** Returns sorted keys, cached for reuse in compareTo. */
    String[] sortedKeys() {
        ColdState c = this.cold;
        if (c != null) {
            String[] cached = c.sortedKeysCache;
            if (cached != null) return cached;
        }
        return sortedKeys(ensureCold());
    }

    private String[] sortedKeys(ColdState c) {
        String[] cached = c.sortedKeysCache;
        if (cached == null) {
            if (keys == null) {
                ColdState tc = this.cold;
                if (tc != null && tc.tapeDoc != null) {
                    int[] keyOffsets = tapeKeyOffsets(tc);
                    String[] arr = new String[keyOffsets.length];
                    JqDocument doc = tc.tapeDoc;
                    JqValues.InternSlot[] l1 = JqValues.internL1();
                    for (int k = 0; k < keyOffsets.length; k++) {
                        arr[k] = doc.internKeyAt(keyOffsets[k], l1);
                    }
                    cached = arr;
                } else {
                    cached = c.externalMap.keySet().toArray(new String[0]);
                }
            } else {
                cached = java.util.Arrays.copyOf(keys, size);
            }
            java.util.Arrays.sort(cached);
            c.sortedKeysCache = cached;
        }
        return cached;
    }

    // ========================================================================
    //  Serialization
    // ========================================================================

    @Override
    public String toJsonString() {
        if (keys != null ? size == 0
                : (cold.tapeDoc != null ? cold.tapeCount == 0 : cold.externalMap.isEmpty())) return "{}";
        return JqValues.serialize(this);
    }

    @Override
    public void appendTo(StringBuilder sb) {
        if (keys == null) {
            ColdState c = cold;
            if (c.tapeDoc != null) {
                appendTapeTo(sb, c);
            } else {
                appendFromMap(sb);
            }
            return;
        }
        if (size == 0) { sb.append("{}"); return; }
        sb.append('{');
        for (int i = 0; i < size; i++) {
            if (i > 0) sb.append(',');
            // Try pre-computed JSON key form from intern cache (e.g., "\"user\":")
            // Eliminates escapeJson scan + 3 separate appends for interned keys
            String jsonKey = JqValues.internedJsonKey(keys[i]);
            if (jsonKey != null) {
                sb.append(jsonKey);
            } else {
                sb.append('"');
                JqString.escapeJson(keys[i], sb);
                sb.append("\":");
            }
            // Type-specialize dispatch to help JIT devirtualize the common cases
            // (avoids itable stub overhead for interface method dispatch)
            JqValue v = values[i];
            if (v instanceof JqString s) s.appendTo(sb);
            else if (v instanceof JqNumber n) n.appendTo(sb);
            else if (v instanceof JqBoolean b) sb.append(b.booleanValue() ? "true" : "false");
            else if (v instanceof JqNull) sb.append("null");
            else v.appendTo(sb); // JqObject, JqArray — recurse
        }
        sb.append('}');
    }

    @Override
    public void appendToBytes(BytOutput out) {
        if (keys == null) {
            ColdState c = cold;
            if (c.tapeDoc != null) {
                c.tapeDoc.appendValueToBytes(out, c.tapeIdx);
            } else {
                appendFromMapBytes(out);
            }
            return;
        }
        if (size == 0) { out.writeByte('{'); out.writeByte('}'); return; }
        BytOutput.KeyPrefixes prefixes = null;
        if (keys == out.hotKeys) {
            prefixes = out.hotPrefixes;
            if (prefixes != null) {
                if (prefixes.ends.length == size) {
                    appendWithKeyPrefixes(out, prefixes);
                    return;
                }
                prefixes = out.lookupKeyPrefixes(keys, size);
            } else if (keys.length == size) {
                prefixes = out.promoteHotKeys(keys, size);
            } else {
                prefixes = out.lookupKeyPrefixes(keys, size);
            }
        } else if (out.hotKeys == null && keys.length == size) {
            out.hotKeys = keys;
        } else {
            prefixes = out.lookupKeyPrefixes(keys, size);
        }
        if (prefixes != null) {
            appendWithKeyPrefixes(out, prefixes);
            return;
        }
        appendUncachedToBytes(out);
    }

    private void appendWithKeyPrefixes(BytOutput out, BytOutput.KeyPrefixes prefixes) {
        byte[] blob = prefixes.bytes;
        int[] ends = prefixes.ends;
        int off = 0;
        for (int i = 0; i < size; i++) {
            int end = ends[i];
            out.writeKeySlice(blob, off, end - off);
            off = end;
            appendValueBytes(out, values[i]);
        }
        out.writeByte('}');
    }

    private void appendUncachedToBytes(BytOutput out) {
        out.writeByte('{');
        byte[] k0 = JqValues.internedJsonKeyBytes(keys[0]);
        if (k0 != null) {
            out.writeKey(k0);
        } else {
            out.writeByte('"');
            out.escapeJsonToBytes(keys[0]);
            out.writeByte('"');
            out.writeByte(':');
        }
        appendValueBytes(out, values[0]);
        for (int i = 1; i < size; i++) {
            byte[] ki = JqValues.internedCommaJsonKeyBytes(keys[i]);
            if (ki != null) {
                out.writeKey(ki);
            } else {
                out.writeByte(',');
                out.writeByte('"');
                out.escapeJsonToBytes(keys[i]);
                out.writeByte('"');
                out.writeByte(':');
            }
            appendValueBytes(out, values[i]);
        }
        out.writeByte('}');
    }

    private static void appendValueBytes(BytOutput out, JqValue v) {
        // Type-specialized dispatch (same pattern as appendTo)
        if (v instanceof JqString s) s.appendToBytes(out);
        else if (v instanceof JqNumber n) n.appendToBytes(out);
        else if (v instanceof JqBoolean b) { if (b.booleanValue()) out.writeTrue(); else out.writeFalse(); }
        else if (v instanceof JqNull) out.writeNull();
        else v.appendToBytes(out);
    }

    private void appendTapeTo(StringBuilder sb, ColdState c) {
        sb.append('{');
        JqDocument doc = c.tapeDoc;
        long[] tape = doc.tape;
        int end = c.tapeEnd;
        JqValues.InternSlot[] l1 = JqValues.internL1();
        boolean first = true;
        int i = c.tapeIdx + 1;
        while (i < end) {
            long kw = tape[i];
            if (JqDocument.tagOf(kw) == JqDocument.TAG_SKIP) {
                i = (int) (kw & JqDocument.MASK_30);
                continue;
            }
            if (!first) sb.append(',');
            first = false;
            String key = doc.internKeyAt(i, l1);
            String jsonKey = JqValues.internedJsonKey(key);
            if (jsonKey != null) {
                sb.append(jsonKey);
            } else {
                sb.append('"');
                JqString.escapeJson(key, sb);
                sb.append("\":");
            }
            int valIdx = JqDocument.skip(tape, i);
            doc.materializeLazyAt(valIdx).appendTo(sb);
            i = JqDocument.skip(tape, valIdx);
        }
        sb.append('}');
    }

    private void appendFromMapBytes(BytOutput out) {
        Map<String, JqValue> ext = cold.externalMap;
        if (ext.isEmpty()) { out.writeByte('{'); out.writeByte('}'); return; }
        out.writeByte('{');
        boolean first = true;
        for (var e : ext.entrySet()) {
            if (first) {
                first = false;
                byte[] keyBytes = JqValues.internedJsonKeyBytes(e.getKey());
                if (keyBytes != null) {
                    out.writeKey(keyBytes);
                } else {
                    out.writeByte('"');
                    out.escapeJsonToBytes(e.getKey());
                    out.writeByte('"');
                    out.writeByte(':');
                }
            } else {
                byte[] keyBytes = JqValues.internedCommaJsonKeyBytes(e.getKey());
                if (keyBytes != null) {
                    out.writeKey(keyBytes);
                } else {
                    out.writeByte(',');
                    out.writeByte('"');
                    out.escapeJsonToBytes(e.getKey());
                    out.writeByte('"');
                    out.writeByte(':');
                }
            }
            e.getValue().appendToBytes(out);
        }
        out.writeByte('}');
    }

    private void appendFromMap(StringBuilder sb) {
        Map<String, JqValue> ext = cold.externalMap;
        if (ext.isEmpty()) { sb.append("{}"); return; }
        sb.append('{');
        boolean first = true;
        for (var e : ext.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            String jsonKey = JqValues.internedJsonKey(e.getKey());
            if (jsonKey != null) {
                sb.append(jsonKey);
            } else {
                sb.append('"');
                JqString.escapeJson(e.getKey(), sb);
                sb.append("\":");
            }
            e.getValue().appendTo(sb);
        }
        sb.append('}');
    }

    @Override
    public String toString() { return toJsonString(); }

    // ========================================================================
    //  Equality and hashing
    // ========================================================================

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof JqObject obj)) return false;
        return equalsDepth(this, obj, 0);
    }

    static boolean equalsDepth(JqObject a, JqObject b, int depth) {
        while (true) {
            if (depth > JqValue.MAX_MERGE_DEPTH) {
                throw new JqTypeError("Equality check too deep");
            }
            int aSize = a.size();
            int bSize = b.size();
            if (aSize != bSize) return false;
            if (aSize == 0) return true;

            // Delegate to map-based comparison if either is map-backed
            if (a.keys == null || b.keys == null) {
                var aMap = a.objectValue();
                var bMap = b.objectValue();
                var iter = aMap.entrySet().iterator();
                Map.Entry<String, JqValue> lastEntry = null;
                while (iter.hasNext()) {
                    var entry = iter.next();
                    if (!iter.hasNext()) { lastEntry = entry; break; }
                    JqValue bv = bMap.get(entry.getKey());
                    if (bv == null) return false;
                    JqValue av = entry.getValue();
                    if (av instanceof JqArray aa && bv instanceof JqArray ba) {
                        if (!JqArray.equalsDepth(aa, ba, depth + 1)) return false;
                    } else if (av instanceof JqObject ao && bv instanceof JqObject bo) {
                        if (!equalsDepth(ao, bo, depth + 1)) return false;
                    } else {
                        if (!av.equals(bv)) return false;
                    }
                }
                JqValue bv = bMap.get(lastEntry.getKey());
                if (bv == null) return false;
                JqValue av = lastEntry.getValue();
                if (av instanceof JqObject ao && bv instanceof JqObject bo) {
                    a = ao; b = bo; depth++; continue;
                } else if (av instanceof JqArray aa && bv instanceof JqArray ba) {
                    return JqArray.equalsDepth(aa, ba, depth + 1);
                } else {
                    return av.equals(bv);
                }
            }

            // Both array-backed: iterate directly using tryGet() to avoid
            // the double-lookup pattern (get() then has() for null distinction).
            // tryGet() also uses the hash index for objects > 32 keys.
            for (int i = 0; i < a.size - 1; i++) {
                Optional<JqValue> opt = b.tryGet(a.keys[i]);
                if (opt.isEmpty()) return false;
                JqValue bv = opt.get();
                JqValue av = a.values[i];
                if (av instanceof JqArray aa && bv instanceof JqArray ba) {
                    if (!JqArray.equalsDepth(aa, ba, depth + 1)) return false;
                } else if (av instanceof JqObject ao && bv instanceof JqObject bo) {
                    if (!equalsDepth(ao, bo, depth + 1)) return false;
                } else {
                    if (!av.equals(bv)) return false;
                }
            }
            // Tail-iterate on last entry
            String lastKey = a.keys[a.size - 1];
            Optional<JqValue> lastOpt = b.tryGet(lastKey);
            if (lastOpt.isEmpty()) return false;
            JqValue bv = lastOpt.get();
            JqValue av = a.values[a.size - 1];
            if (av instanceof JqObject ao && bv instanceof JqObject bo) {
                a = ao; b = bo; depth++; continue;
            } else if (av instanceof JqArray aa && bv instanceof JqArray ba) {
                return JqArray.equalsDepth(aa, ba, depth + 1);
            } else {
                return av.equals(bv);
            }
        }
    }

    @Override
    public int hashCode() {
        if (keys == null) {
            ColdState c = cold;
            return c.tapeDoc != null ? objectValue().hashCode() : c.externalMap.hashCode();
        }
        // Match AbstractMap.hashCode(): sum of (key.hashCode() ^ value.hashCode())
        int h = 0;
        for (int i = 0; i < size; i++) {
            h += keys[i].hashCode() ^ values[i].hashCode();
        }
        return h;
    }

    // ========================================================================
    //  TapeBackedMap: Map view over a lazy tape-backed object
    // ========================================================================

    private final class TapeBackedMap extends AbstractMap<String, JqValue> {
        @Override
        public JqValue get(Object key) {
            if (key instanceof String k) {
                int idx = findTapeValueIdx(k, cold);
                if (idx >= 0) return cold.tapeDoc.materializeLazyAt(idx);
            }
            return null; // Map contract: null for missing, not JqNull
        }

        @Override
        public boolean containsKey(Object key) {
            return key instanceof String k && findTapeValueIdx(k, cold) >= 0;
        }

        @Override
        public int size() { return cold.tapeCount; }

        @Override
        public boolean isEmpty() { return cold.tapeCount == 0; }

        @Override
        public void forEach(java.util.function.BiConsumer<? super String, ? super JqValue> action) {
            java.util.Objects.requireNonNull(action);
            JqObject.this.forEach(action::accept);
        }

        private static int skipDead(long[] tape, int pos, int end) {
            while (pos < end && JqDocument.tagOf(tape[pos]) == JqDocument.TAG_SKIP) {
                pos = (int) (tape[pos] & JqDocument.MASK_30);
            }
            return pos;
        }

        @Override
        public Set<Entry<String, JqValue>> entrySet() {
            return new AbstractSet<>() {
                @Override
                public Iterator<Entry<String, JqValue>> iterator() {
                    return new Iterator<>() {
                        final JqDocument doc = cold.tapeDoc;
                        final long[] tape = doc.tape;
                        final int end = cold.tapeEnd;
                        final JqValues.InternSlot[] l1 = JqValues.internL1();
                        int pos = skipDead(doc.tape, cold.tapeIdx + 1, cold.tapeEnd);

                        @Override public boolean hasNext() {
                            return pos < end;
                        }

                        @Override public Entry<String, JqValue> next() {
                            int p = pos;
                            if (p >= end) throw new java.util.NoSuchElementException();
                            String key = doc.internKeyAt(p, l1);
                            int valIdx = JqDocument.skip(tape, p);
                            JqValue value = doc.materializeLazyAt(valIdx);
                            int next = JqDocument.skip(tape, valIdx);
                            pos = (next < end && JqDocument.tagOf(tape[next]) == JqDocument.TAG_SKIP)
                                    ? skipDead(tape, next, end) : next;
                            return Map.entry(key, value);
                        }
                    };
                }

                @Override public int size() { return cold.tapeCount; }
            };
        }

        @Override
        public Set<String> keySet() {
            return new AbstractSet<>() {
                @Override
                public Iterator<String> iterator() {
                    return new Iterator<>() {
                        final JqDocument doc = cold.tapeDoc;
                        final long[] tape = doc.tape;
                        final int end = cold.tapeEnd;
                        final JqValues.InternSlot[] l1 = JqValues.internL1();
                        int pos = skipDead(doc.tape, cold.tapeIdx + 1, cold.tapeEnd);

                        @Override public boolean hasNext() {
                            return pos < end;
                        }

                        @Override public String next() {
                            int p = pos;
                            if (p >= end) throw new java.util.NoSuchElementException();
                            String key = doc.internKeyAt(p, l1);
                            int valIdx = JqDocument.skip(tape, p);
                            int next = JqDocument.skip(tape, valIdx);
                            pos = (next < end && JqDocument.tagOf(tape[next]) == JqDocument.TAG_SKIP)
                                    ? skipDead(tape, next, end) : next;
                            return key;
                        }
                    };
                }

                @Override public int size() { return cold.tapeCount; }
                @Override public boolean contains(Object o) { return o instanceof String k && findTapeValueIdx(k, cold) >= 0; }
            };
        }

        @Override
        public Collection<JqValue> values() {
            return new AbstractCollection<>() {
                @Override
                public Iterator<JqValue> iterator() {
                    return new Iterator<>() {
                        final JqDocument doc = cold.tapeDoc;
                        final long[] tape = doc.tape;
                        final int end = cold.tapeEnd;
                        int pos = skipDead(doc.tape, cold.tapeIdx + 1, cold.tapeEnd);

                        @Override public boolean hasNext() {
                            return pos < end;
                        }

                        @Override public JqValue next() {
                            int p = pos;
                            if (p >= end) throw new java.util.NoSuchElementException();
                            int valIdx = JqDocument.skip(tape, p);
                            JqValue value = doc.materializeLazyAt(valIdx);
                            int next = JqDocument.skip(tape, valIdx);
                            pos = (next < end && JqDocument.tagOf(tape[next]) == JqDocument.TAG_SKIP)
                                    ? skipDead(tape, next, end) : next;
                            return value;
                        }
                    };
                }

                @Override public int size() { return cold.tapeCount; }
            };
        }
    }

    // ========================================================================
    //  ArrayBackedMap: Map view over parallel arrays
    // ========================================================================

    private final class ArrayBackedMap extends AbstractMap<String, JqValue> {
        @Override
        public JqValue get(Object key) {
            if (key instanceof String k) {
                for (int i = 0; i < size; i++) {
                    if (k.equals(keys[i])) return values[i];
                }
            }
            return null; // Map contract: null for missing, not JqNull
        }

        @Override
        public boolean containsKey(Object key) {
            if (key instanceof String k) {
                for (int i = 0; i < size; i++) {
                    if (k.equals(keys[i])) return true;
                }
            }
            return false;
        }

        @Override
        public int size() { return size; }

        @Override
        public boolean isEmpty() { return size == 0; }

        @Override
        public Set<Entry<String, JqValue>> entrySet() {
            return new AbstractSet<>() {
                @Override
                public Iterator<Entry<String, JqValue>> iterator() {
                    return new Iterator<>() {
                        int pos = 0;
                        @Override public boolean hasNext() { return pos < size; }
                        @Override public Entry<String, JqValue> next() {
                            var e = Map.entry(keys[pos], values[pos]);
                            pos++;
                            return e;
                        }
                    };
                }
                @Override public int size() { return size; }
            };
        }

        @Override
        public Set<String> keySet() {
            return new AbstractSet<>() {
                @Override
                public Iterator<String> iterator() {
                    return new Iterator<>() {
                        int pos = 0;
                        @Override public boolean hasNext() { return pos < size; }
                        @Override public String next() { return keys[pos++]; }
                    };
                }
                @Override public int size() { return size; }
                @Override public boolean contains(Object o) { return containsKey(o); }
            };
        }

        @Override
        public Collection<JqValue> values() {
            return new AbstractCollection<>() {
                @Override
                public Iterator<JqValue> iterator() {
                    return new Iterator<>() {
                        int pos = 0;
                        @Override public boolean hasNext() { return pos < size; }
                        @Override public JqValue next() { return values[pos++]; }
                    };
                }
                @Override public int size() { return size; }
            };
        }
    }

    /**
     * Serialization proxy: converts map-backed objects to array-backed and
     * serializes the parallel arrays. Transient caches (hash index, sorted keys,
     * map view) are rebuilt lazily after deserialization via ofArrays().
     */
    private Object writeReplace() {
        if (keys == null) {
            ColdState c = cold;
            if (c.tapeDoc != null) {
                JqObject arr = toArrayBacked();
                int n = arr.size;
                return new SerializedForm(
                        java.util.Arrays.copyOf(arr.keys, n),
                        java.util.Arrays.copyOf(arr.values, n),
                        n);
            }
            // Convert map-backed to array-backed for serialization
            Map<String, JqValue> ext = c.externalMap;
            int n = ext.size();
            String[] k = new String[n];
            JqValue[] v = new JqValue[n];
            int i = 0;
            for (var entry : ext.entrySet()) {
                k[i] = entry.getKey();
                v[i] = entry.getValue();
                i++;
            }
            return new SerializedForm(k, v, n);
        }
        return new SerializedForm(
                java.util.Arrays.copyOf(keys, size),
                java.util.Arrays.copyOf(values, size),
                size);
    }

    private static class SerializedForm implements java.io.Serializable {
        private static final long serialVersionUID = 1L;
        private final String[] keys;
        private final JqValue[] values;
        private final int size;
        SerializedForm(String[] keys, JqValue[] values, int size) {
            this.keys = keys;
            this.values = values;
            this.size = size;
        }
        private Object readResolve() {
            if (size == 0) return EMPTY;
            return JqObject.ofArrays(keys, values, size);
        }
    }
}
