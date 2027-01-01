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

    private static final class TapeOverlay {
        // Base tape entries that are overridden (editValues[i] != null) or removed
        // (editValues[i] == null), sorted strictly ascending by editBaseKeyIdx.
        // All three arrays are null when no base tape entry is edited or removed.
        final int[] editBaseKeyIdx;
        final String[] editKeys;
        final JqValue[] editValues;
        final int removedCount;

        // Newly added keys (not present as live base-tape entries), in insertion order.
        // Both arrays are null when addedCount == 0.
        final String[] addedKeys;
        final JqValue[] addedValues;
        final int addedCount;

        // Lazy caches built only on indexed access (when removedCount > 0) or
        // lookup on large overlays (> HASH_THRESHOLD keys).
        volatile int[] liveBaseKeyOffsets;
        volatile int[] editHashSlots;
        volatile int[] addedHashSlots;

        TapeOverlay(int[] editBaseKeyIdx, String[] editKeys, JqValue[] editValues, int removedCount,
                    String[] addedKeys, JqValue[] addedValues, int addedCount) {
            this.editBaseKeyIdx = editBaseKeyIdx;
            this.editKeys = editKeys;
            this.editValues = editValues;
            this.removedCount = removedCount;
            this.addedKeys = addedKeys;
            this.addedValues = addedValues;
            this.addedCount = addedCount;
        }

        int editCount() {
            return editBaseKeyIdx == null ? 0 : editBaseKeyIdx.length;
        }

        int findAdded(String key) {
            int n = addedCount;
            if (n == 0) return -1;
            String[] ks = addedKeys;
            if (n <= HASH_THRESHOLD) {
                for (int i = 0; i < n; i++) {
                    if (key == ks[i]) return i;
                }
                for (int i = 0; i < n; i++) {
                    if (key.equals(ks[i])) return i;
                }
                return -1;
            }
            int[] slots = addedHashSlots;
            if (slots == null) {
                slots = buildOverlayHashSlots(ks, n);
                addedHashSlots = slots;
            }
            return lookupOverlayHashSlots(slots, ks, key);
        }

        int findEdit(String key) {
            int n = editCount();
            if (n == 0) return -1;
            String[] ks = editKeys;
            if (n <= HASH_THRESHOLD) {
                for (int i = 0; i < n; i++) {
                    if (key == ks[i]) return i;
                }
                for (int i = 0; i < n; i++) {
                    if (key.equals(ks[i])) return i;
                }
                return -1;
            }
            int[] slots = editHashSlots;
            if (slots == null) {
                slots = buildOverlayHashSlots(ks, n);
                editHashSlots = slots;
            }
            return lookupOverlayHashSlots(slots, ks, key);
        }

        int findEditByBaseKeyIdx(int keyIdx) {
            int[] idxs = editBaseKeyIdx;
            if (idxs == null) return -1;
            int n = idxs.length;
            if (n <= 8) {
                for (int i = 0; i < n; i++) {
                    int v = idxs[i];
                    if (v == keyIdx) return i;
                    if (v > keyIdx) return -1;
                }
                return -1;
            }
            int pos = Arrays.binarySearch(idxs, keyIdx);
            return pos >= 0 ? pos : -1;
        }

        private static int[] buildOverlayHashSlots(String[] ks, int n) {
            int capacity = Integer.highestOneBit(n * 2 - 1) << 1;
            int mask = capacity - 1;
            int[] slots = new int[capacity];
            Arrays.fill(slots, -1);
            for (int i = 0; i < n; i++) {
                int slot = mix(ks[i].hashCode()) & mask;
                while (slots[slot] >= 0) slot = (slot + 1) & mask;
                slots[slot] = i;
            }
            return slots;
        }

        private static int lookupOverlayHashSlots(int[] slots, String[] ks, String key) {
            int mask = slots.length - 1;
            int slot = mix(key.hashCode()) & mask;
            while (true) {
                int idx = slots[slot];
                if (idx < 0) return -1;
                if (key == ks[idx] || key.equals(ks[idx])) return idx;
                slot = (slot + 1) & mask;
            }
        }
    }

    private static final class ColdState {
        final Map<String, JqValue> externalMap;
        // Tape-backed lazy view state (issue #315); null for normal/map-backed objects.
        final JqDocument tapeDoc;
        final int tapeIdx;
        final int tapeCount;
        final int tapeEnd;
        // Tape-preserving copy-on-write overlay (issue #334); null for plain tape views.
        final TapeOverlay overlay;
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
            this.overlay = null;
        }

        ColdState(JqDocument tapeDoc, int tapeIdx, int tapeCount, int tapeEnd) {
            this(tapeDoc, tapeIdx, tapeCount, tapeEnd, null);
        }

        ColdState(JqDocument tapeDoc, int tapeIdx, int tapeCount, int tapeEnd, TapeOverlay overlay) {
            this.externalMap = null;
            this.tapeDoc = tapeDoc;
            this.tapeIdx = tapeIdx;
            this.tapeCount = tapeCount;
            this.tapeEnd = tapeEnd;
            this.overlay = overlay;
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

    private JqObject(int visibleSize, ColdState tapeCold) {
        this.keys = null;
        this.values = null;
        this.size = visibleSize;
        this.cold = tapeCold;
    }

    /** Create a tape-backed lazy object view (issue #315). */
    static JqObject fromTape(JqDocument doc, int resolvedIdx, int count, int endIdx) {
        if (count == 0) return EMPTY;
        return new JqObject(doc, resolvedIdx, count, endIdx);
    }

    private boolean isTapeBacked() {
        return keys == null && cold != null && cold.tapeDoc != null;
    }

    /** Convert a tape-backed lazy object (plain or overlaid) to a one-level array-backed object. */
    private JqObject toArrayBacked() {
        ColdState c = this.cold;
        JqDocument doc = c.tapeDoc;
        long[] tape = doc.tape;
        TapeOverlay ov = c.overlay;
        if (ov == null) {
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
        int total = this.size;
        if (total == 0) return EMPTY;
        String[] ks = new String[total];
        JqValue[] vs = new JqValue[total];
        JqValues.InternSlot[] l1 = JqValues.internL1();
        int[] editIdxs = ov.editBaseKeyIdx;
        int editCount = editIdxs == null ? 0 : editIdxs.length;
        int editPos = 0;
        int out = 0;
        int i = c.tapeIdx + 1;
        int end = c.tapeEnd;
        while (i < end) {
            long kw = tape[i];
            if (JqDocument.tagOf(kw) == JqDocument.TAG_SKIP) {
                i = (int) (kw & JqDocument.MASK_30);
                continue;
            }
            int valIdx = JqDocument.skip(tape, i);
            if (editPos < editCount && i == editIdxs[editPos]) {
                JqValue repl = ov.editValues[editPos];
                if (repl != null) {
                    ks[out] = ov.editKeys[editPos];
                    vs[out] = repl;
                    out++;
                }
                editPos++;
            } else {
                ks[out] = doc.internKeyAt(i, l1);
                vs[out] = doc.materializeLazyAt(valIdx);
                out++;
            }
            i = JqDocument.skip(tape, valIdx);
        }
        for (int a = 0; a < ov.addedCount; a++) {
            ks[out] = ov.addedKeys[a];
            vs[out] = ov.addedValues[a];
            out++;
        }
        return JqObject.ofArrays(ks, vs, out);
    }

    /** Resolve live base-tape key offsets excluding any removed overlay keys. */
    private int[] liveBaseKeyOffsets(ColdState c, TapeOverlay ov) {
        if (ov.removedCount == 0) return tapeKeyOffsets(c);
        int[] live = ov.liveBaseKeyOffsets;
        if (live != null) return live;
        int[] all = tapeKeyOffsets(c);
        int[] editIdxs = ov.editBaseKeyIdx;
        JqValue[] editVals = ov.editValues;
        int editCount = editIdxs.length;
        int editPos = 0;
        int[] filtered = new int[all.length - ov.removedCount];
        int out = 0;
        for (int keyIdx : all) {
            while (editPos < editCount && editIdxs[editPos] < keyIdx) editPos++;
            if (editPos < editCount && editIdxs[editPos] == keyIdx && editVals[editPos] == null) {
                editPos++;
                continue;
            }
            filtered[out++] = keyIdx;
        }
        ov.liveBaseKeyOffsets = filtered;
        return filtered;
    }

    /** Resolve live tape key offsets once (TAG_SKIP entries excluded). */
    private static int[] tapeKeyOffsets(ColdState c) {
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

    private static boolean isAscii(String s) {
        int len = s.length();
        for (int i = 0; i < len; i++) {
            if (s.charAt(i) >= 0x80) return false;
        }
        return true;
    }

    private static boolean tapeKeyEqualsSlow(JqDocument doc, int keyIdx, String key) {
        String k = doc.internKeyAt(keyIdx);
        return key == k || key.equals(k);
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
            // For unescaped UTF-8 (valid or lenient U+FFFD-replaced), every decoded
            // UTF-16 char consumes >= 1 UTF-8 byte, so klen > len can never match.
            if (klen == len) {
                if (klen == 0) return true;
                byte[] d = doc.data;
                if (asciiKeyEqual(key, d, start, klen)) {
                    return true;
                }
                if (doc.keysAscii || isAscii(key)) return false;
                return tapeKeyEqualsSlow(doc, keyIdx, key);
            }
            if (klen > len || doc.keysAscii || isAscii(key)) return false;
        }
        return tapeKeyEqualsSlow(doc, keyIdx, key);
    }

    private static int[] tapeHashSlots(ColdState c, int[] keyOffsets) {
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

    /**
     * Call-free linear tape lookup for clean ASCII keys (issue #382): skips the
     * upfront {@link #isAscii} scan on {@code KEYS_CLEAN} documents (every
     * {@code TAG_STRING_CLEAN} key is already proven ASCII, so {@code char == byte}
     * is exact for all {@code String} keys), hoists {@code key.charAt(0)} for
     * 1-byte length-collision rejection, and keeps the hot tape-walk loop free of
     * {@code tapeKeyEqualsSlow} calls and {@code ColdState}/{@code JqDocument}
     * locals so C2 avoids stack spilling.
     */
    private static int findTapeKeyIdxLinear(String key, ColdState c) {
        JqDocument doc = c.tapeDoc;
        int startIdx = c.tapeIdx + 1;
        if (doc.keysAscii || isAscii(key)) {
            int res = findTapeKeyIdxCleanAscii(doc.tape, doc.data, startIdx, c.tapeEnd, key);
            return res >= -1 ? res : findTapeKeyIdxSlow(key, c, ~res);
        }
        return findTapeKeyIdxSlow(key, c, startIdx);
    }

    private static int findTapeKeyIdxCleanAscii(long[] tape, byte[] data, int i, int end,
                                                String key) {
        int klen = key.length();
        if (klen == 0) {
            return findTapeKeyIdxEmpty(tape, i, end);
        }
        char firstChar = key.charAt(0);
        while (i < end) {
            long kw = tape[i];
            int tag = (int) (kw >>> 60);
            if (tag == JqDocument.TAG_STRING_CLEAN) {
                if (((int) kw & JqDocument.MASK_29_INT) == klen) {
                    int start = (int) (kw >>> 29) & JqDocument.MASK_31_INT;
                    if (data[start] == firstChar && asciiTailEqual(key, data, start, klen)) {
                        return i;
                    }
                }
                long vw = tape[i + 1];
                i = ((int) (vw >>> 60)) >= JqDocument.TAG_OBJECT
                        ? (int) (vw & JqDocument.MASK_30) : i + 2;
                continue;
            }
            if (tag == JqDocument.TAG_SKIP) {
                i = (int) (kw & JqDocument.MASK_30);
                continue;
            }
            return ~i;
        }
        return -1;
    }

    private static int findTapeKeyIdxEmpty(long[] tape, int i, int end) {
        while (i < end) {
            long kw = tape[i];
            int tag = (int) (kw >>> 60);
            if (tag == JqDocument.TAG_STRING_CLEAN) {
                if (((int) kw & JqDocument.MASK_29_INT) == 0) return i;
                long vw = tape[i + 1];
                i = ((int) (vw >>> 60)) >= JqDocument.TAG_OBJECT
                        ? (int) (vw & JqDocument.MASK_30) : i + 2;
                continue;
            }
            if (tag == JqDocument.TAG_SKIP) {
                i = (int) (kw & JqDocument.MASK_30);
                continue;
            }
            return ~i;
        }
        return -1;
    }

    private static boolean asciiTailEqual(String key, byte[] data, int start, int klen) {
        if (klen <= 1) return true;
        int last = klen - 1;
        if (data[start + last] != key.charAt(last)) return false;
        for (int j = 1; j < last; j++) {
            if (key.charAt(j) != data[start + j]) return false;
        }
        return true;
    }

    private static boolean asciiKeyEqual(String key, byte[] data, int start, int klen) {
        return klen == 0 || (data[start] == key.charAt(0) && asciiTailEqual(key, data, start, klen));
    }

    private static int findTapeKeyIdxSlow(String key, ColdState c, int i) {
        JqDocument doc = c.tapeDoc;
        long[] tape = doc.tape;
        byte[] data = doc.data;
        int end = c.tapeEnd;
        int klen = key.length();
        boolean keyAscii = isAscii(key);
        while (i < end) {
            long kw = tape[i];
            int tag = (int) (kw >>> 60);
            if (tag == JqDocument.TAG_STRING_CLEAN) {
                int len = (int) (kw & JqDocument.MASK_29);
                if (keyAscii) {
                    if (len == klen && asciiKeyEqual(key, data, (int) ((kw >>> 29) & JqDocument.MASK_31), klen)) {
                        return i;
                    }
                } else if (klen <= len && tapeKeyEqualsSlow(doc, i, key)) {
                    return i;
                }
                i = JqDocument.skip(tape, i + 1);
                continue;
            }
            if (tag == JqDocument.TAG_SKIP) {
                i = (int) (kw & JqDocument.MASK_30);
                continue;
            }
            if (tapeKeyEqualsSlow(doc, i, key)) return i;
            int valIdx = JqDocument.skip(tape, i);
            i = JqDocument.skip(tape, valIdx);
        }
        return -1;
    }

    private static int findTapeOrdinalLinear(String key, ColdState c) {
        JqDocument doc = c.tapeDoc;
        int startIdx = c.tapeIdx + 1;
        if (doc.keysAscii || isAscii(key)) {
            long res = findTapeOrdinalCleanAscii(doc.tape, doc.data, startIdx, c.tapeEnd, key);
            if (res >= -1L) return (int) res;
            return findTapeOrdinalSlow(key, c, (int) (~res), (int) ((~res) >>> 32));
        }
        return findTapeOrdinalSlow(key, c, startIdx, 0);
    }

    private static long findTapeOrdinalCleanAscii(long[] tape, byte[] data, int i, int end,
                                                  String key) {
        int klen = key.length();
        int ord = 0;
        while (i < end) {
            long kw = tape[i];
            int tag = (int) (kw >>> 60);
            if (tag == JqDocument.TAG_STRING_CLEAN) {
                if (((int) kw & JqDocument.MASK_29_INT) == klen) {
                    int start = (int) (kw >>> 29) & JqDocument.MASK_31_INT;
                    if (asciiKeyEqual(key, data, start, klen)) {
                        return ord;
                    }
                }
                long vw = tape[i + 1];
                i = ((int) (vw >>> 60)) >= JqDocument.TAG_OBJECT
                        ? (int) (vw & JqDocument.MASK_30) : i + 2;
                ord++;
                continue;
            }
            if (tag == JqDocument.TAG_SKIP) {
                i = (int) (kw & JqDocument.MASK_30);
                continue;
            }
            return ~(((long) ord << 32) | (i & 0xFFFF_FFFFL));
        }
        return -1L;
    }

    private static int findTapeOrdinalSlow(String key, ColdState c, int i, int ord) {
        JqDocument doc = c.tapeDoc;
        long[] tape = doc.tape;
        byte[] data = doc.data;
        int end = c.tapeEnd;
        int klen = key.length();
        boolean keyAscii = isAscii(key);
        while (i < end) {
            long kw = tape[i];
            int tag = (int) (kw >>> 60);
            if (tag == JqDocument.TAG_STRING_CLEAN) {
                int len = (int) (kw & JqDocument.MASK_29);
                if (keyAscii) {
                    if (len == klen && asciiKeyEqual(key, data, (int) ((kw >>> 29) & JqDocument.MASK_31), klen)) {
                        return ord;
                    }
                } else if (klen <= len && tapeKeyEqualsSlow(doc, i, key)) {
                    return ord;
                }
                i = JqDocument.skip(tape, i + 1);
                ord++;
                continue;
            }
            if (tag == JqDocument.TAG_SKIP) {
                i = (int) (kw & JqDocument.MASK_30);
                continue;
            }
            if (tapeKeyEqualsSlow(doc, i, key)) return ord;
            int valIdx = JqDocument.skip(tape, i);
            i = JqDocument.skip(tape, valIdx);
            ord++;
        }
        return -1;
    }

    private static int findTapeKeyIdxIndexed(String key, ColdState c, int[] keyOffsets, int[] slots) {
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

    private static int findTapeKeyIdx(String key, ColdState c) {
        if (c.tapeCount <= HASH_THRESHOLD || useLinearPreIndex(c)) {
            return findTapeKeyIdxLinear(key, c);
        }
        return findTapeKeyIdxIndexedCold(key, c);
    }

    private static boolean useLinearPreIndex(ColdState c) {
        if (c.tapeHashSlots != null) return false;
        int lookups = c.tapeLookups;
        if (lookups < TAPE_INDEX_THRESHOLD) {
            c.tapeLookups = lookups + 1;
            return true;
        }
        return false;
    }

    /**
     * Indexed lookup path for wide tape objects (&gt; {@link #HASH_THRESHOLD} keys),
     * kept out-of-line (&gt; 325 B bytecode) from {@link #findTapeKeyIdx} so C2 does
     * not merge index-building and hash-probing register pressure into the linear
     * fast path (issue #382).
     */
    private static int findTapeKeyIdxIndexedCold(String key, ColdState c) {
        int[] keyOffsets = c.tapeKeyOffsets;
        if (keyOffsets == null) {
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
            keyOffsets = tmp;
        }
        int[] slots = c.tapeHashSlots;
        if (slots == null) {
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
            slots = tmp;
        }
        int mask = slots.length - 1;
        int slot = mix(key.hashCode()) & mask;
        JqDocument doc = c.tapeDoc;
        while (true) {
            int ord = slots[slot];
            if (ord < 0) return -1;
            int keyIdx = keyOffsets[ord];
            if (tapeKeyEquals(doc, keyIdx, key)) return keyIdx;
            slot = (slot + 1) & mask;
        }
    }

    private static int findTapeOrdinal(String key, ColdState c) {
        if (c.tapeCount <= HASH_THRESHOLD || useLinearPreIndex(c)) {
            return findTapeOrdinalLinear(key, c);
        }
        return findTapeOrdinalIndexedCold(key, c);
    }

    private static int findTapeOrdinalIndexedCold(String key, ColdState c) {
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

    private JqValue tapeGetOrNull(String key, ColdState c) {
        TapeOverlay ov = c.overlay;
        if (ov != null) {
            int a = ov.findAdded(key);
            if (a >= 0) return ov.addedValues[a];
            int e = ov.findEdit(key);
            if (e >= 0) return ov.editValues[e]; // null if removed, replacement if overridden
        }
        int idx = findTapeValueIdx(key, c);
        return idx >= 0 ? c.tapeDoc.materializeLazyAt(idx) : null;
    }

    private JqValue tapeGet(String key, ColdState c) {
        JqValue v = tapeGetOrNull(key, c);
        return v != null ? v : JqNull.NULL;
    }

    private boolean tapeHas(String key, ColdState c) {
        TapeOverlay ov = c.overlay;
        if (ov != null) {
            if (ov.findAdded(key) >= 0) return true;
            int e = ov.findEdit(key);
            if (e >= 0) return ov.editValues[e] != null;
        }
        return findTapeValueIdx(key, c) >= 0;
    }

    private int findTapeEntryIndex(String key, ColdState c) {
        TapeOverlay ov = c.overlay;
        if (ov == null) return findTapeOrdinal(key, c);
        int a = ov.findAdded(key);
        if (a >= 0) return (c.tapeCount - ov.removedCount) + a;
        int e = ov.findEdit(key);
        if (e >= 0) {
            if (ov.editValues[e] == null) return -1;
            int baseKeyIdx = ov.editBaseKeyIdx[e];
            int[] live = liveBaseKeyOffsets(c, ov);
            return Arrays.binarySearch(live, baseKeyIdx);
        }
        int baseOrd = findTapeOrdinal(key, c);
        if (baseOrd < 0 || ov.removedCount == 0) return baseOrd;
        int baseKeyIdx = tapeKeyOffsets(c)[baseOrd];
        return Arrays.binarySearch(liveBaseKeyOffsets(c, ov), baseKeyIdx);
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
     *
     * <p>For tape-backed objects, preserves the underlying tape via a lightweight
     * copy-on-write overlay without materializing unchanged fields (issue #334).</p>
     */
    public JqObject with(String key, JqValue value) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        if (isTapeBacked()) {
            ColdState c = this.cold;
            return c.overlay == null
                    ? withOnPlainTape(c, key, value)
                    : withOnOverlaidTape(c, key, value);
        }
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
     * <p>For tape-backed objects, preserves the underlying tape via a lightweight
     * copy-on-write overlay without materializing unchanged fields (issue #334).</p>
     *
     * <p>For bulk removal of multiple keys, prefer {@link #withOverlay} or building
     * a new object with selective inclusion via {@link Builder} instead of chaining
     * {@code without()} calls.</p>
     */
    public JqObject without(String key) {
        Objects.requireNonNull(key, "key");
        if (isTapeBacked()) {
            ColdState c = this.cold;
            return c.overlay == null
                    ? withoutOnPlainTape(c, key)
                    : withoutOnOverlaidTape(c, key);
        }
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
     * Return a new {@code JqObject} applying the given key additions/overrides
     * and removals on top of this object (issue #334).
     *
     * <p>When this object is tape-backed (from {@link JqDocument#toLazyJqValue()}),
     * untouched fields stay on the {@link JqDocument} tape with no key interning or
     * value materialization, and {@link #appendToBytes(ByteOutput)} streams untouched
     * spans directly from the tape. Caller-supplied arrays and sets are defensively
     * copied so subsequent caller mutation never affects the returned object.</p>
     *
     * <p>Insertion order matches {@link #with(String, JqValue)} / {@link #without(String)}:
     * keys already present in this object are updated in place, removed keys are
     * omitted, and new keys are appended in overlay order. If {@code overlayKeys}
     * contains duplicates, the last value wins at the first-seen position; if a key
     * appears in both {@code overlayKeys} and {@code removedKeys}, {@code overlayKeys}
     * takes precedence.</p>
     *
     * @param overlayKeys   added or overridden field names (may be {@code null} when {@code overlayCount == 0})
     * @param overlayValues corresponding values (non-null elements; may be {@code null} when {@code overlayCount == 0})
     * @param overlayCount  number of valid entries in {@code overlayKeys}/{@code overlayValues} ({@code >= 0})
     * @param removedKeys   field names to remove (may be {@code null} or empty)
     * @return an immutable {@code JqObject} reflecting the updates (may return {@code this} on no-op or {@link #EMPTY})
     */
    public JqObject withOverlay(String[] overlayKeys, JqValue[] overlayValues,
                                int overlayCount, Set<String> removedKeys) {
        if (overlayCount < 0) {
            throw new IllegalArgumentException("overlayCount must be >= 0: " + overlayCount);
        }
        if (overlayCount > 0) {
            Objects.requireNonNull(overlayKeys, "overlayKeys");
            Objects.requireNonNull(overlayValues, "overlayValues");
            if (overlayKeys.length < overlayCount || overlayValues.length < overlayCount) {
                throw new IllegalArgumentException(
                        "overlay arrays shorter than overlayCount (" + overlayCount + ")");
            }
            for (int i = 0; i < overlayCount; i++) {
                Objects.requireNonNull(overlayKeys[i], "overlayKeys element");
                Objects.requireNonNull(overlayValues[i], "overlayValues element");
            }
        }
        boolean hasRem = removedKeys != null && !removedKeys.isEmpty();
        if (overlayCount == 0 && !hasRem) return this;
        if (isTapeBacked()) {
            if (overlayCount == 1 && !hasRem) {
                return with(overlayKeys[0], overlayValues[0]);
            }
            if (overlayCount == 0 && removedKeys.size() == 1) {
                String rk = removedKeys.iterator().next();
                Objects.requireNonNull(rk, "removedKeys element");
                return without(rk);
            }
        }

        // Deduplicate overlayKeys (last value wins, first-seen position preserved)
        String[] uKeys = null;
        JqValue[] uVals = null;
        int uCount = 0;
        if (overlayCount == 1) {
            uKeys = new String[]{overlayKeys[0]};
            uVals = new JqValue[]{overlayValues[0]};
            uCount = 1;
        } else if (overlayCount == 2) {
            String k0 = overlayKeys[0], k1 = overlayKeys[1];
            if (k0 == k1 || k0.equals(k1)) {
                uKeys = new String[]{k0};
                uVals = new JqValue[]{overlayValues[1]};
                uCount = 1;
            } else {
                uKeys = new String[]{k0, k1};
                uVals = new JqValue[]{overlayValues[0], overlayValues[1]};
                uCount = 2;
            }
        } else if (overlayCount > 2) {
            uKeys = new String[overlayCount];
            uVals = new JqValue[overlayCount];
            if (overlayCount <= HASH_THRESHOLD) {
                for (int i = 0; i < overlayCount; i++) {
                    String k = overlayKeys[i];
                    JqValue v = overlayValues[i];
                    int dup = -1;
                    for (int j = 0; j < uCount; j++) {
                        if (k == uKeys[j] || k.equals(uKeys[j])) { dup = j; break; }
                    }
                    if (dup >= 0) {
                        uVals[dup] = v;
                    } else {
                        uKeys[uCount] = k;
                        uVals[uCount] = v;
                        uCount++;
                    }
                }
            } else {
                var dedup = new LinkedHashMap<String, JqValue>(overlayCount * 2);
                for (int i = 0; i < overlayCount; i++) {
                    dedup.put(overlayKeys[i], overlayValues[i]);
                }
                for (var e : dedup.entrySet()) {
                    uKeys[uCount] = e.getKey();
                    uVals[uCount] = e.getValue();
                    uCount++;
                }
            }
        }

        // Collect effective removals (overlayKeys take precedence over removedKeys)
        String[] remKeys = null;
        int remCount = 0;
        if (hasRem) {
            remKeys = new String[removedKeys.size()];
            Set<String> uKeySet = null;
            if (uCount > HASH_THRESHOLD) {
                uKeySet = new HashSet<>(uCount * 2);
                for (int i = 0; i < uCount; i++) uKeySet.add(uKeys[i]);
            }
            for (String rk : removedKeys) {
                Objects.requireNonNull(rk, "removedKeys element");
                boolean overridden = false;
                if (uKeySet != null) {
                    overridden = uKeySet.contains(rk);
                } else {
                    for (int i = 0; i < uCount; i++) {
                        if (rk == uKeys[i] || rk.equals(uKeys[i])) {
                            overridden = true;
                            break;
                        }
                    }
                }
                if (!overridden) {
                    remKeys[remCount++] = rk;
                }
            }
        }

        if (uCount == 0 && remCount == 0) return this;
        return withOverlayResolved(uKeys, uVals, uCount, remKeys, remCount);
    }

    /** Apply already-validated, deduplicated, disjoint updates and removals. */
    private JqObject withOverlayResolved(String[] uKeys, JqValue[] uVals, int uCount,
                                         String[] remKeys, int remCount) {
        if (isTapeBacked()) {
            ColdState c = this.cold;
            return c.overlay == null
                    ? withOverlayOnPlainTape(c, uKeys, uVals, uCount, remKeys, remCount)
                    : withOverlayOnOverlaidTape(c, uKeys, uVals, uCount, remKeys, remCount);
        }
        return withOverlayNonTape(uKeys, uVals, uCount, remKeys, remCount);
    }

    private JqObject withOverlayNonTape(String[] uKeys, JqValue[] uVals, int uCount,
                                        String[] remKeys, int remCount) {
        if (keys != null && size == 0) {
            if (uCount == 0) return EMPTY;
            return JqObject.ofArrays(Arrays.copyOf(uKeys, uCount), Arrays.copyOf(uVals, uCount), uCount);
        }
        Set<String> remSet = null;
        if (remCount > 4) {
            remSet = new HashSet<>(remCount * 2);
            for (int i = 0; i < remCount; i++) remSet.add(remKeys[i]);
        }
        Map<String, Integer> updMap = null;
        if (uCount > 8) {
            updMap = new HashMap<>(uCount * 2);
            for (int i = 0; i < uCount; i++) updMap.put(uKeys[i], i);
        }
        boolean[] updUsed = uCount > 0 ? new boolean[uCount] : null;
        int origSize = size();
        String[] outKeys = new String[origSize + uCount];
        JqValue[] outVals = new JqValue[origSize + uCount];
        int outPos = 0;
        boolean anyRemoved = false;

        if (keys != null) {
            for (int i = 0; i < size; i++) {
                String k = keys[i];
                if (containsKey(remKeys, remCount, remSet, k)) {
                    anyRemoved = true;
                    continue;
                }
                int ui = findKeyIndex(uKeys, uCount, updMap, k);
                outKeys[outPos] = k;
                if (ui >= 0) {
                    updUsed[ui] = true;
                    outVals[outPos] = uVals[ui];
                } else {
                    outVals[outPos] = values[i];
                }
                outPos++;
            }
        } else {
            for (var entry : cold.externalMap.entrySet()) {
                String k = entry.getKey();
                if (containsKey(remKeys, remCount, remSet, k)) {
                    anyRemoved = true;
                    continue;
                }
                int ui = findKeyIndex(uKeys, uCount, updMap, k);
                outKeys[outPos] = k;
                if (ui >= 0) {
                    updUsed[ui] = true;
                    outVals[outPos] = uVals[ui];
                } else {
                    outVals[outPos] = entry.getValue();
                }
                outPos++;
            }
        }
        if (uCount == 0 && !anyRemoved) return this;
        for (int i = 0; i < uCount; i++) {
            if (!updUsed[i]) {
                outKeys[outPos] = uKeys[i];
                outVals[outPos] = uVals[i];
                outPos++;
            }
        }
        if (outPos == 0) return EMPTY;
        if (outPos != outKeys.length) {
            outKeys = Arrays.copyOf(outKeys, outPos);
            outVals = Arrays.copyOf(outVals, outPos);
        }
        return JqObject.ofArrays(outKeys, outVals, outPos);
    }

    private static boolean containsKey(String[] arr, int count, Set<String> set, String key) {
        if (count == 0) return false;
        if (set != null) return set.contains(key);
        for (int i = 0; i < count; i++) {
            if (key == arr[i] || key.equals(arr[i])) return true;
        }
        return false;
    }

    private static int findKeyIndex(String[] arr, int count, Map<String, Integer> map, String key) {
        if (count == 0) return -1;
        if (map != null) {
            Integer idx = map.get(key);
            return idx != null ? idx : -1;
        }
        for (int i = 0; i < count; i++) {
            if (key == arr[i] || key.equals(arr[i])) return i;
        }
        return -1;
    }

    private static JqObject withOnPlainTape(ColdState c, String key, JqValue value) {
        int baseIdx = findTapeKeyIdx(key, c);
        if (baseIdx >= 0) {
            if (c.tapeCount == 1) {
                return JqObject.ofArrays(new String[]{key}, new JqValue[]{value}, 1);
            }
            var ov = new TapeOverlay(new int[]{baseIdx}, new String[]{key}, new JqValue[]{value},
                    0, null, null, 0);
            return createOverlaidTapeObject(c, ov, c.tapeCount);
        }
        if (c.tapeCount == 0) {
            return JqObject.ofArrays(new String[]{key}, new JqValue[]{value}, 1);
        }
        var ov = new TapeOverlay(null, null, null, 0, new String[]{key}, new JqValue[]{value}, 1);
        return createOverlaidTapeObject(c, ov, c.tapeCount + 1);
    }

    private JqObject withoutOnPlainTape(ColdState c, String key) {
        int baseIdx = findTapeKeyIdx(key, c);
        if (baseIdx < 0) return this;
        if (c.tapeCount <= 1) return EMPTY;
        var ov = new TapeOverlay(new int[]{baseIdx}, new String[]{key}, new JqValue[]{null},
                1, null, null, 0);
        return createOverlaidTapeObject(c, ov, c.tapeCount - 1);
    }

    private static JqObject withOnOverlaidTape(ColdState c, String key, JqValue value) {
        TapeOverlay prev = c.overlay;
        int prevAdded = prev.addedCount;
        int ai = prev.findAdded(key);
        if (ai >= 0) {
            JqValue[] nextAddVs = Arrays.copyOf(prev.addedValues, prevAdded);
            nextAddVs[ai] = value;
            var ov = new TapeOverlay(prev.editBaseKeyIdx, prev.editKeys, prev.editValues,
                    prev.removedCount, prev.addedKeys, nextAddVs, prevAdded);
            return createOverlaidTapeObject(c, ov, (c.tapeCount - prev.removedCount) + prevAdded);
        }
        int prevEdits = prev.editCount();
        int ei = prev.findEdit(key);
        if (ei >= 0) {
            if (prev.editValues[ei] != null) {
                JqValue[] nextEditVs = Arrays.copyOf(prev.editValues, prevEdits);
                nextEditVs[ei] = value;
                var ov = new TapeOverlay(prev.editBaseKeyIdx, prev.editKeys, nextEditVs,
                        prev.removedCount, prev.addedKeys, prev.addedValues, prevAdded);
                return createOverlaidTapeObject(c, ov, (c.tapeCount - prev.removedCount) + prevAdded);
            }
            // Previously removed from base: keep suppressed at old base position and append at end
            return appendOverlayAddition(c, prev, key, value);
        }
        int baseIdx = findTapeKeyIdx(key, c);
        if (baseIdx < 0) {
            return appendOverlayAddition(c, prev, key, value);
        }
        return insertOverlayEdit(c, prev, baseIdx, key, value, prev.removedCount);
    }

    private JqObject withoutOnOverlaidTape(ColdState c, String key) {
        TapeOverlay prev = c.overlay;
        int prevEdits = prev.editCount();
        int prevAdded = prev.addedCount;
        int ai = prev.findAdded(key);
        if (ai >= 0) {
            int nextAdded = prevAdded - 1;
            int visibleSize = (c.tapeCount - prev.removedCount) + nextAdded;
            if (visibleSize == 0) return EMPTY;
            if (prevEdits == 0 && nextAdded == 0) {
                return createOverlaidTapeObject(c, null, visibleSize);
            }
            String[] nextAddKs = null;
            JqValue[] nextAddVs = null;
            if (nextAdded > 0) {
                nextAddKs = new String[nextAdded];
                nextAddVs = new JqValue[nextAdded];
                System.arraycopy(prev.addedKeys, 0, nextAddKs, 0, ai);
                System.arraycopy(prev.addedKeys, ai + 1, nextAddKs, ai, nextAdded - ai);
                System.arraycopy(prev.addedValues, 0, nextAddVs, 0, ai);
                System.arraycopy(prev.addedValues, ai + 1, nextAddVs, ai, nextAdded - ai);
            }
            var ov = new TapeOverlay(prev.editBaseKeyIdx, prev.editKeys, prev.editValues,
                    prev.removedCount, nextAddKs, nextAddVs, nextAdded);
            return createOverlaidTapeObject(c, ov, visibleSize);
        }
        int ei = prev.findEdit(key);
        if (ei >= 0) {
            if (prev.editValues[ei] == null) return this; // already removed from base
            int nextRemoved = prev.removedCount + 1;
            int visibleSize = (c.tapeCount - nextRemoved) + prevAdded;
            if (visibleSize == 0) return EMPTY;
            JqValue[] nextEditVs = Arrays.copyOf(prev.editValues, prevEdits);
            nextEditVs[ei] = null;
            var ov = new TapeOverlay(prev.editBaseKeyIdx, prev.editKeys, nextEditVs,
                    nextRemoved, prev.addedKeys, prev.addedValues, prevAdded);
            return createOverlaidTapeObject(c, ov, visibleSize);
        }
        int baseIdx = findTapeKeyIdx(key, c);
        if (baseIdx < 0) return this;
        return insertOverlayEdit(c, prev, baseIdx, key, null, prev.removedCount + 1);
    }

    private static JqObject appendOverlayAddition(ColdState c, TapeOverlay prev, String key, JqValue value) {
        int prevAdded = prev.addedCount;
        int nextAdded = prevAdded + 1;
        String[] nextAddKs = prevAdded > 0 ? Arrays.copyOf(prev.addedKeys, nextAdded) : new String[1];
        JqValue[] nextAddVs = prevAdded > 0 ? Arrays.copyOf(prev.addedValues, nextAdded) : new JqValue[1];
        nextAddKs[prevAdded] = key;
        nextAddVs[prevAdded] = value;
        var ov = new TapeOverlay(prev.editBaseKeyIdx, prev.editKeys, prev.editValues,
                prev.removedCount, nextAddKs, nextAddVs, nextAdded);
        return createOverlaidTapeObject(c, ov, (c.tapeCount - prev.removedCount) + nextAdded);
    }

    private static JqObject insertOverlayEdit(ColdState c, TapeOverlay prev,
                                              int baseIdx, String key, JqValue value, int nextRemoved) {
        int prevAdded = prev.addedCount;
        int visibleSize = (c.tapeCount - nextRemoved) + prevAdded;
        if (visibleSize == 0) return EMPTY;
        int prevEdits = prev.editCount();
        int totalEdits = prevEdits + 1;
        int[] nextEditIdxs = new int[totalEdits];
        String[] nextEditKs = new String[totalEdits];
        JqValue[] nextEditVs = new JqValue[totalEdits];
        int ins = 0;
        while (ins < prevEdits && prev.editBaseKeyIdx[ins] < baseIdx) {
            nextEditIdxs[ins] = prev.editBaseKeyIdx[ins];
            nextEditKs[ins] = prev.editKeys[ins];
            nextEditVs[ins] = prev.editValues[ins];
            ins++;
        }
        nextEditIdxs[ins] = baseIdx;
        nextEditKs[ins] = key;
        nextEditVs[ins] = value;
        for (int j = ins; j < prevEdits; j++) {
            nextEditIdxs[j + 1] = prev.editBaseKeyIdx[j];
            nextEditKs[j + 1] = prev.editKeys[j];
            nextEditVs[j + 1] = prev.editValues[j];
        }
        if (totalEdits == c.tapeCount) {
            return buildArrayFromFullEdits(nextEditKs, nextEditVs, totalEdits,
                    prev.addedKeys, prev.addedValues, prevAdded, visibleSize);
        }
        var ov = new TapeOverlay(nextEditIdxs, nextEditKs, nextEditVs,
                nextRemoved, prev.addedKeys, prev.addedValues, prevAdded);
        return createOverlaidTapeObject(c, ov, visibleSize);
    }

    private JqObject withOverlayOnPlainTape(ColdState c, String[] uKeys, JqValue[] uVals, int uCount,
                                            String[] remKeys, int remCount) {
        int[] uBaseIdx = uCount > 0 ? new int[uCount] : null;
        int[] rBaseIdx = remCount > 0 ? new int[remCount] : null;
        if (remCount == 0) {
            resolveSingleKeysOnTape(c, uKeys, uCount, uBaseIdx);
        } else if (uCount == 0) {
            resolveSingleKeysOnTape(c, remKeys, remCount, rBaseIdx);
        } else {
            resolveDualKeysOnTape(c, uKeys, uCount, uBaseIdx, remKeys, remCount, rBaseIdx);
        }

        int matchedUpd = 0;
        for (int i = 0; i < uCount; i++) {
            if (uBaseIdx[i] >= 0) matchedUpd++;
        }
        int matchedRem = 0;
        for (int i = 0; i < remCount; i++) {
            if (rBaseIdx[i] >= 0) matchedRem++;
        }
        if (uCount == 0 && matchedRem == 0) return this;

        int editCount = matchedUpd + matchedRem;
        int addedCount = uCount - matchedUpd;
        int visibleSize = (c.tapeCount - matchedRem) + addedCount;
        if (visibleSize == 0) return EMPTY;

        int[] editIdxs = null;
        String[] editKs = null;
        JqValue[] editVs = null;
        if (editCount > 0) {
            editIdxs = new int[editCount];
            editKs = new String[editCount];
            editVs = new JqValue[editCount];
            int ep = 0;
            for (int i = 0; i < uCount; i++) {
                if (uBaseIdx[i] >= 0) {
                    editIdxs[ep] = uBaseIdx[i];
                    editKs[ep] = uKeys[i];
                    editVs[ep] = uVals[i];
                    ep++;
                }
            }
            for (int i = 0; i < remCount; i++) {
                if (rBaseIdx[i] >= 0) {
                    editIdxs[ep] = rBaseIdx[i];
                    editKs[ep] = remKeys[i];
                    editVs[ep] = null;
                    ep++;
                }
            }
            sortEditsByBaseKeyIdx(editIdxs, editKs, editVs, editCount);
        }

        String[] addedKs = null;
        JqValue[] addedVs = null;
        if (addedCount > 0) {
            addedKs = new String[addedCount];
            addedVs = new JqValue[addedCount];
            int ap = 0;
            for (int i = 0; i < uCount; i++) {
                if (uBaseIdx[i] < 0) {
                    addedKs[ap] = uKeys[i];
                    addedVs[ap] = uVals[i];
                    ap++;
                }
            }
        }

        // If every base tape key was overridden or removed, materialize cleanly so
        // the backing JqDocument can be garbage-collected.
        if (editCount == c.tapeCount) {
            return buildArrayFromFullEdits(editKs, editVs, editCount, addedKs, addedVs, addedCount, visibleSize);
        }

        var ov = new TapeOverlay(editIdxs, editKs, editVs, matchedRem, addedKs, addedVs, addedCount);
        return createOverlaidTapeObject(c, ov, visibleSize);
    }

    private JqObject withOverlayOnOverlaidTape(ColdState c, String[] uKeys, JqValue[] uVals, int uCount,
                                               String[] remKeys, int remCount) {
        TapeOverlay prev = c.overlay;
        int prevEditCount = prev.editCount();
        int prevAddedCount = prev.addedCount;

        // Mutable working copies of previous edits and additions (small)
        int[] wEditIdxs = prevEditCount > 0 ? Arrays.copyOf(prev.editBaseKeyIdx, prevEditCount) : null;
        String[] wEditKs = prevEditCount > 0 ? Arrays.copyOf(prev.editKeys, prevEditCount) : null;
        JqValue[] wEditVs = prevEditCount > 0 ? Arrays.copyOf(prev.editValues, prevEditCount) : null;

        String[] wAddKs = prevAddedCount > 0 ? Arrays.copyOf(prev.addedKeys, prevAddedCount) : null;
        JqValue[] wAddVs = prevAddedCount > 0 ? Arrays.copyOf(prev.addedValues, prevAddedCount) : null;
        boolean[] wAddDeleted = prevAddedCount > 0 ? new boolean[prevAddedCount] : null;
        int survivingPrevAdded = prevAddedCount;

        // Pending keys that were not already tracked in prev and must be checked against base tape
        String[] pendRemKs = null;
        int pendRemCount = 0;
        String[] pendUpdKs = null;
        JqValue[] pendUpdVs = null;
        int pendUpdCount = 0;
        // New keys appended because they were previously removed from base (preserve remove-then-add order)
        String[] reAddKs = null;
        JqValue[] reAddVs = null;
        int reAddCount = 0;

        boolean changed = false;

        // Apply removals against prev overlay first
        for (int i = 0; i < remCount; i++) {
            String k = remKeys[i];
            int ai = prev.findAdded(k);
            if (ai >= 0 && !wAddDeleted[ai]) {
                wAddDeleted[ai] = true;
                survivingPrevAdded--;
                changed = true;
                continue;
            }
            int ei = prev.findEdit(k);
            if (ei >= 0) {
                if (wEditVs[ei] != null) {
                    wEditVs[ei] = null;
                    changed = true;
                }
                // Already removed from base — no-op
                continue;
            }
            if (pendRemKs == null) pendRemKs = new String[remCount - i];
            pendRemKs[pendRemCount++] = k;
        }

        // Apply updates against prev overlay
        for (int i = 0; i < uCount; i++) {
            String k = uKeys[i];
            JqValue v = uVals[i];
            int ai = prev.findAdded(k);
            if (ai >= 0 && !wAddDeleted[ai]) {
                wAddVs[ai] = v;
                changed = true;
                continue;
            }
            int ei = prev.findEdit(k);
            if (ei >= 0) {
                if (wEditVs[ei] != null) {
                    // Already overridden in place — update value in place
                    wEditVs[ei] = v;
                    changed = true;
                } else {
                    // Previously removed from base: keep suppressed at old base position
                    // and append at the end (matches array-backed without(k).with(k, v)).
                    if (reAddKs == null) {
                        reAddKs = new String[uCount - i];
                        reAddVs = new JqValue[uCount - i];
                    }
                    reAddKs[reAddCount] = k;
                    reAddVs[reAddCount] = v;
                    reAddCount++;
                    changed = true;
                }
                continue;
            }
            if (pendUpdKs == null) {
                pendUpdKs = new String[uCount - i];
                pendUpdVs = new JqValue[uCount - i];
            }
            pendUpdKs[pendUpdCount] = k;
            pendUpdVs[pendUpdCount] = v;
            pendUpdCount++;
        }

        // Resolve only pending keys against base tape
        int[] pUpdIdx = pendUpdCount > 0 ? new int[pendUpdCount] : null;
        int[] pRemIdx = pendRemCount > 0 ? new int[pendRemCount] : null;
        if (pendUpdCount > 0 && pendRemCount == 0) {
            resolveSingleKeysOnTape(c, pendUpdKs, pendUpdCount, pUpdIdx);
        } else if (pendRemCount > 0 && pendUpdCount == 0) {
            resolveSingleKeysOnTape(c, pendRemKs, pendRemCount, pRemIdx);
        } else if (pendUpdCount > 0) {
            resolveDualKeysOnTape(c, pendUpdKs, pendUpdCount, pUpdIdx, pendRemKs, pendRemCount, pRemIdx);
        }

        int newBaseUpd = 0;
        for (int i = 0; i < pendUpdCount; i++) {
            if (pUpdIdx[i] >= 0) newBaseUpd++;
        }
        int newBaseRem = 0;
        for (int i = 0; i < pendRemCount; i++) {
            if (pRemIdx[i] >= 0) newBaseRem++;
        }
        int newAdded = pendUpdCount - newBaseUpd;
        if (!changed && newBaseUpd == 0 && newBaseRem == 0 && newAdded == 0) {
            return this;
        }

        // Merge edits (prev + new base overrides + new base removals)
        int totalEdits = prevEditCount + newBaseUpd + newBaseRem;
        int[] mergedEditIdxs = null;
        String[] mergedEditKs = null;
        JqValue[] mergedEditVs = null;
        int totalRemoved = 0;
        if (totalEdits > 0) {
            mergedEditIdxs = new int[totalEdits];
            mergedEditKs = new String[totalEdits];
            mergedEditVs = new JqValue[totalEdits];
            int ep = 0;
            for (int i = 0; i < prevEditCount; i++) {
                mergedEditIdxs[ep] = wEditIdxs[i];
                mergedEditKs[ep] = wEditKs[i];
                mergedEditVs[ep] = wEditVs[i];
                if (wEditVs[i] == null) totalRemoved++;
                ep++;
            }
            for (int i = 0; i < pendUpdCount; i++) {
                if (pUpdIdx[i] >= 0) {
                    mergedEditIdxs[ep] = pUpdIdx[i];
                    mergedEditKs[ep] = pendUpdKs[i];
                    mergedEditVs[ep] = pendUpdVs[i];
                    ep++;
                }
            }
            for (int i = 0; i < pendRemCount; i++) {
                if (pRemIdx[i] >= 0) {
                    mergedEditIdxs[ep] = pRemIdx[i];
                    mergedEditKs[ep] = pendRemKs[i];
                    mergedEditVs[ep] = null;
                    totalRemoved++;
                    ep++;
                }
            }
            sortEditsByBaseKeyIdx(mergedEditIdxs, mergedEditKs, mergedEditVs, totalEdits);
        }

        // Merge additions (surviving prev additions + re-added removed base keys + newly added keys)
        int totalAdded = survivingPrevAdded + reAddCount + newAdded;
        String[] mergedAddKs = null;
        JqValue[] mergedAddVs = null;
        if (totalAdded > 0) {
            mergedAddKs = new String[totalAdded];
            mergedAddVs = new JqValue[totalAdded];
            int ap = 0;
            for (int i = 0; i < prevAddedCount; i++) {
                if (!wAddDeleted[i]) {
                    mergedAddKs[ap] = wAddKs[i];
                    mergedAddVs[ap] = wAddVs[i];
                    ap++;
                }
            }
            // Emit re-added and new keys in their original uKeys order?
            // Notice reAddKs and unmatched pendUpdKs are disjoint subsets of uKeys; if both are
            // non-empty, preserve caller order in uKeys so insertion order matches sequential puts.
            if (reAddCount > 0 && newAdded > 0) {
                for (int i = 0; i < uCount; i++) {
                    String k = uKeys[i];
                    boolean added = false;
                    for (int r = 0; r < reAddCount; r++) {
                        if (reAddKs[r] == k) {
                            mergedAddKs[ap] = k;
                            mergedAddVs[ap] = uVals[i];
                            ap++;
                            added = true;
                            break;
                        }
                    }
                    if (!added) {
                        for (int p = 0; p < pendUpdCount; p++) {
                            if (pUpdIdx[p] < 0 && pendUpdKs[p] == k) {
                                mergedAddKs[ap] = k;
                                mergedAddVs[ap] = uVals[i];
                                ap++;
                                break;
                            }
                        }
                    }
                }
            } else {
                for (int r = 0; r < reAddCount; r++) {
                    mergedAddKs[ap] = reAddKs[r];
                    mergedAddVs[ap] = reAddVs[r];
                    ap++;
                }
                for (int p = 0; p < pendUpdCount; p++) {
                    if (pUpdIdx[p] < 0) {
                        mergedAddKs[ap] = pendUpdKs[p];
                        mergedAddVs[ap] = pendUpdVs[p];
                        ap++;
                    }
                }
            }
        }

        int visibleSize = (c.tapeCount - totalRemoved) + totalAdded;
        if (visibleSize == 0) return EMPTY;
        if (totalEdits == 0 && totalAdded == 0) {
            // All overlays cancelled out — restore un-overlaid tape view (compact zero-copy eligible)
            return createOverlaidTapeObject(c, null, visibleSize);
        }
        if (totalEdits == c.tapeCount) {
            return buildArrayFromFullEdits(mergedEditKs, mergedEditVs, totalEdits,
                    mergedAddKs, mergedAddVs, totalAdded, visibleSize);
        }
        var ov = new TapeOverlay(mergedEditIdxs, mergedEditKs, mergedEditVs, totalRemoved,
                mergedAddKs, mergedAddVs, totalAdded);
        return createOverlaidTapeObject(c, ov, visibleSize);
    }

    private static JqObject createOverlaidTapeObject(ColdState baseCold, TapeOverlay ov, int visibleSize) {
        ColdState next = new ColdState(baseCold.tapeDoc, baseCold.tapeIdx, baseCold.tapeCount, baseCold.tapeEnd, ov);
        next.sourceLengthBytes = baseCold.sourceLengthBytes;
        // Share immutable base tape offset/hash caches when already computed
        next.tapeKeyOffsets = baseCold.tapeKeyOffsets;
        next.tapeHashSlots = baseCold.tapeHashSlots;
        return new JqObject(visibleSize, next);
    }

    private static JqObject buildArrayFromFullEdits(String[] editKs, JqValue[] editVs, int editCount,
                                                    String[] addKs, JqValue[] addVs, int addCount,
                                                    int visibleSize) {
        String[] ks = new String[visibleSize];
        JqValue[] vs = new JqValue[visibleSize];
        int out = 0;
        for (int i = 0; i < editCount; i++) {
            if (editVs[i] != null) {
                ks[out] = editKs[i];
                vs[out] = editVs[i];
                out++;
            }
        }
        for (int i = 0; i < addCount; i++) {
            ks[out] = addKs[i];
            vs[out] = addVs[i];
            out++;
        }
        return out == 0 ? EMPTY : JqObject.ofArrays(ks, vs, out);
    }

    /** Insertion-sort small edit arrays in place by ascending {@code idxs}. */
    private static void sortEditsByBaseKeyIdx(int[] idxs, String[] ks, JqValue[] vs, int n) {
        for (int i = 1; i < n; i++) {
            int idx = idxs[i];
            String k = ks[i];
            JqValue v = vs[i];
            int j = i - 1;
            while (j >= 0 && idxs[j] > idx) {
                idxs[j + 1] = idxs[j];
                ks[j + 1] = ks[j];
                vs[j + 1] = vs[j];
                j--;
            }
            idxs[j + 1] = idx;
            ks[j + 1] = k;
            vs[j + 1] = v;
        }
    }

    /**
     * Resolve a single array of query keys (pure updates or pure removals) against
     * a base tape object without interning or materializing untouched entries.
     * Kept separate from {@link #resolveDualKeysOnTape} so C2 compiles each linear
     * scan with only its own minimal register set (issue #384).
     */
    private static void resolveSingleKeysOnTape(ColdState c, String[] keys, int count, int[] out) {
        if (count == 0) return;
        if (count == 1) {
            out[0] = findTapeKeyIdx(keys[0], c);
            return;
        }
        if (c.tapeHashSlots != null || (count > 16 && c.tapeCount > 128)) {
            resolveSingleKeysIndexed(c, keys, count, out);
            return;
        }
        if (count == 2) {
            resolveTwoKeysOnTape(c, keys, out);
            return;
        }
        long lenMask = 0L;
        for (int i = 0; i < count; i++) {
            out[i] = -1;
            lenMask |= 1L << Math.min(keys[i].length(), 63);
        }
        JqDocument doc = c.tapeDoc;
        int startIdx = c.tapeIdx + 1;
        if (!doc.keysAscii && !allKeysAscii(keys, count)) {
            resolveKeysOnTapeSlow(c, startIdx, keys, count, out, null, 0, null, count);
            return;
        }
        long resume = resolveSingleCleanAscii(doc.tape, doc.data, startIdx, c.tapeEnd,
                keys, count, out, lenMask);
        if (resume >= 0L) {
            resolveKeysOnTapeSlow(c, (int) resume, keys, count, out, null, 0, null, (int) (resume >>> 32));
        }
    }

    private static void resolveTwoKeysOnTape(ColdState c, String[] keys, int[] out) {
        JqDocument doc = c.tapeDoc;
        int startIdx = c.tapeIdx + 1;
        String k0 = keys[0];
        String k1 = keys[1];
        if (!doc.keysAscii && (!isAscii(k0) || !isAscii(k1))) {
            out[0] = -1;
            out[1] = -1;
            resolveKeysOnTapeSlow(c, startIdx, keys, 2, out, null, 0, null, 2);
            return;
        }
        long resume = resolveTwoCleanAscii(doc.tape, doc.data, startIdx, c.tapeEnd, k0, k1, out);
        if (resume >= 0L) {
            resolveKeysOnTapeSlow(c, (int) resume, keys, 2, out, null, 0, null, (int) (resume >>> 32));
        }
    }

    /**
     * Resolve both update and removal key arrays in one pass against a base tape object.
     */
    private static void resolveDualKeysOnTape(ColdState c,
                                              String[] uKeys, int uCount, int[] uOut,
                                              String[] rKeys, int rCount, int[] rOut) {
        int totalQueries = uCount + rCount;
        if (c.tapeHashSlots != null || (totalQueries > 16 && c.tapeCount > 128)) {
            resolveDualKeysIndexed(c, uKeys, uCount, uOut, rKeys, rCount, rOut);
            return;
        }
        long lenMask = 0L;
        for (int i = 0; i < uCount; i++) {
            uOut[i] = -1;
            lenMask |= 1L << Math.min(uKeys[i].length(), 63);
        }
        for (int i = 0; i < rCount; i++) {
            rOut[i] = -1;
            lenMask |= 1L << Math.min(rKeys[i].length(), 63);
        }
        JqDocument doc = c.tapeDoc;
        int startIdx = c.tapeIdx + 1;
        if (!doc.keysAscii && (!allKeysAscii(uKeys, uCount) || !allKeysAscii(rKeys, rCount))) {
            resolveKeysOnTapeSlow(c, startIdx, uKeys, uCount, uOut, rKeys, rCount, rOut, totalQueries);
            return;
        }
        long resume = resolveDualCleanAscii(doc.tape, doc.data, startIdx, c.tapeEnd,
                uKeys, uCount, uOut, rKeys, rCount, rOut, lenMask);
        if (resume >= 0L) {
            resolveKeysOnTapeSlow(c, (int) resume, uKeys, uCount, uOut,
                    rKeys, rCount, rOut, (int) (resume >>> 32));
        }
    }

    private static boolean allKeysAscii(String[] keys, int count) {
        for (int i = 0; i < count; i++) {
            if (!isAscii(keys[i])) return false;
        }
        return true;
    }

    private static void resolveSingleKeysIndexed(ColdState c, String[] keys, int count, int[] out) {
        int[] keyOffsets = tapeKeyOffsets(c);
        int[] slots = tapeHashSlots(c, keyOffsets);
        for (int i = 0; i < count; i++) {
            out[i] = findTapeKeyIdxIndexed(keys[i], c, keyOffsets, slots);
        }
    }

    private static void resolveDualKeysIndexed(ColdState c,
                                               String[] uKeys, int uCount, int[] uOut,
                                               String[] rKeys, int rCount, int[] rOut) {
        int[] keyOffsets = tapeKeyOffsets(c);
        int[] slots = tapeHashSlots(c, keyOffsets);
        for (int i = 0; i < uCount; i++) {
            uOut[i] = findTapeKeyIdxIndexed(uKeys[i], c, keyOffsets, slots);
        }
        for (int i = 0; i < rCount; i++) {
            rOut[i] = findTapeKeyIdxIndexed(rKeys[i], c, keyOffsets, slots);
        }
    }

    /**
     * Call-free 2-key clean-ASCII linear tape scan: keeps all loop state in GPRs
     * without lenMask shifts, out[] loads, or slow-path calls. Returns {@code -1L}
     * when finished, or {@code (remaining << 32) | resumeIdx} on an escaped/long key.
     */
    private static long resolveTwoCleanAscii(long[] tape, byte[] data, int i, int end,
                                             String k0, String k1, int[] out) {
        int l0 = k0.length();
        int l1 = k1.length();
        int idx0 = -1;
        int idx1 = -1;
        int remaining = 2;
        while (i < end) {
            long kw = tape[i];
            int tag = (int) (kw >>> 60);
            if (tag == JqDocument.TAG_STRING_CLEAN) {
                int len = (int) kw & JqDocument.MASK_29_INT;
                if (len == l0 || len == l1) {
                    int start = (int) (kw >>> 29) & JqDocument.MASK_31_INT;
                    if (len == l0 && idx0 < 0 && asciiKeyEqual(k0, data, start, len)) {
                        idx0 = i;
                        if (--remaining == 0) break;
                    } else if (len == l1 && idx1 < 0 && asciiKeyEqual(k1, data, start, len)) {
                        idx1 = i;
                        if (--remaining == 0) break;
                    }
                }
                long vw = tape[i + 1];
                i = ((int) (vw >>> 60)) >= JqDocument.TAG_OBJECT
                        ? (int) (vw & JqDocument.MASK_30) : i + 2;
                continue;
            }
            if (tag == JqDocument.TAG_SKIP) {
                i = (int) (kw & JqDocument.MASK_30);
                continue;
            }
            out[0] = idx0;
            out[1] = idx1;
            return (((long) remaining) << 32) | (i & 0xFFFF_FFFFL);
        }
        out[0] = idx0;
        out[1] = idx1;
        return -1L;
    }

    /** Call-free single-array clean-ASCII linear tape scan (zero slow-path calls). */
    private static long resolveSingleCleanAscii(long[] tape, byte[] data, int i, int end,
                                                String[] keys, int count, int[] out, long lenMask) {
        int remaining = count;
        while (i < end) {
            long kw = tape[i];
            int tag = (int) (kw >>> 60);
            if (tag == JqDocument.TAG_STRING_CLEAN) {
                int len = (int) kw & JqDocument.MASK_29_INT;
                if (((lenMask >>> Math.min(len, 63)) & 1L) != 0L) {
                    int start = (int) (kw >>> 29) & JqDocument.MASK_31_INT;
                    if (matchCleanKey(keys, count, out, data, start, len, i)) {
                        if (--remaining == 0) return -1L;
                    }
                }
                long vw = tape[i + 1];
                i = ((int) (vw >>> 60)) >= JqDocument.TAG_OBJECT
                        ? (int) (vw & JqDocument.MASK_30) : i + 2;
                continue;
            }
            if (tag == JqDocument.TAG_SKIP) {
                i = (int) (kw & JqDocument.MASK_30);
                continue;
            }
            return (((long) remaining) << 32) | (i & 0xFFFF_FFFFL);
        }
        return -1L;
    }

    /** Call-free dual-array (updates + removals) clean-ASCII linear tape scan. */
    private static long resolveDualCleanAscii(long[] tape, byte[] data, int i, int end,
                                              String[] uKeys, int uCount, int[] uOut,
                                              String[] rKeys, int rCount, int[] rOut,
                                              long lenMask) {
        int remaining = uCount + rCount;
        while (i < end) {
            long kw = tape[i];
            int tag = (int) (kw >>> 60);
            if (tag == JqDocument.TAG_STRING_CLEAN) {
                int len = (int) kw & JqDocument.MASK_29_INT;
                if (((lenMask >>> Math.min(len, 63)) & 1L) != 0L) {
                    int start = (int) (kw >>> 29) & JqDocument.MASK_31_INT;
                    if (matchCleanKey(uKeys, uCount, uOut, data, start, len, i)
                            || matchCleanKey(rKeys, rCount, rOut, data, start, len, i)) {
                        if (--remaining == 0) return -1L;
                    }
                }
                long vw = tape[i + 1];
                i = ((int) (vw >>> 60)) >= JqDocument.TAG_OBJECT
                        ? (int) (vw & JqDocument.MASK_30) : i + 2;
                continue;
            }
            if (tag == JqDocument.TAG_SKIP) {
                i = (int) (kw & JqDocument.MASK_30);
                continue;
            }
            return (((long) remaining) << 32) | (i & 0xFFFF_FFFFL);
        }
        return -1L;
    }

    private static boolean matchCleanKey(String[] keys, int count, int[] out,
                                         byte[] data, int start, int len, int tapeIdx) {
        if (len == 0) {
            for (int q = 0; q < count; q++) {
                if (out[q] < 0 && keys[q].isEmpty()) {
                    out[q] = tapeIdx;
                    return true;
                }
            }
            return false;
        }
        byte first = data[start];
        int last = len - 1;
        byte lastByte = data[start + last];
        for (int q = 0; q < count; q++) {
            if (out[q] < 0) {
                String k = keys[q];
                if (k.length() == len && k.charAt(0) == first && k.charAt(last) == lastByte
                        && asciiMiddleEqual(k, data, start, last)) {
                    out[q] = tapeIdx;
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean asciiMiddleEqual(String key, byte[] data, int start, int last) {
        for (int j = 1; j < last; j++) {
            if (key.charAt(j) != data[start + j]) return false;
        }
        return true;
    }

    /** Slow fallback for escaped keys, TAG_LONG_RANGE, or non-ASCII queries on non-ASCII docs. */
    private static void resolveKeysOnTapeSlow(ColdState c, int i,
                                              String[] uKeys, int uCount, int[] uOut,
                                              String[] rKeys, int rCount, int[] rOut,
                                              int remaining) {
        JqDocument doc = c.tapeDoc;
        long[] tape = doc.tape;
        int end = c.tapeEnd;
        JqValues.InternSlot[] l1 = JqValues.internL1();
        while (i < end && remaining > 0) {
            long kw = tape[i];
            int tag = (int) (kw >>> 60);
            if (tag == JqDocument.TAG_SKIP) {
                i = (int) (kw & JqDocument.MASK_30);
                continue;
            }
            String tk = doc.internKeyAt(i, l1);
            boolean matched = false;
            for (int q = 0; q < uCount; q++) {
                if (uOut[q] < 0 && (tk == uKeys[q] || tk.equals(uKeys[q]))) {
                    uOut[q] = i;
                    remaining--;
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                for (int q = 0; q < rCount; q++) {
                    if (rOut[q] < 0 && (tk == rKeys[q] || tk.equals(rKeys[q]))) {
                        rOut[q] = i;
                        remaining--;
                        break;
                    }
                }
            }
            int valIdx = JqDocument.skip(tape, i);
            i = JqDocument.skip(tape, valIdx);
        }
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
        if (isTapeBacked()) {
            if (other.size() == 0) return this;
            if (other.keys != null) {
                return withOverlay(other.keys, other.values, other.size, null);
            }
            if (other.isTapeBacked()) {
                JqObject arr = other.toArrayBacked();
                return withOverlay(arr.keys, arr.values, arr.size, null);
            }
            Map<String, JqValue> ext = other.cold.externalMap;
            int n = ext.size();
            String[] ks = new String[n];
            JqValue[] vs = new JqValue[n];
            int idx = 0;
            for (var e : ext.entrySet()) {
                ks[idx] = e.getKey();
                vs[idx] = e.getValue();
                idx++;
            }
            return withOverlay(ks, vs, n, null);
        }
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
        return c.tapeDoc != null ? size : c.externalMap.size();
    }

    /**
     * Return the key at the given index (insertion order).
     * For array-backed objects this is O(1) with no allocation.
     * For map-backed objects, falls back to map iteration.
     *
     * @throws IndexOutOfBoundsException if index is out of range
     */
    public String keyAt(int index) {
        if (keys != null) return keys[Objects.checkIndex(index, size)];
        ColdState c = cold;
        if (c.tapeDoc != null) {
            if (index < 0 || index >= size) throw new IndexOutOfBoundsException(index);
            TapeOverlay ov = c.overlay;
            if (ov == null) {
                return c.tapeDoc.internKeyAt(tapeKeyOffsets(c)[index]);
            }
            int liveBase = c.tapeCount - ov.removedCount;
            if (index >= liveBase) return ov.addedKeys[index - liveBase];
            int keyIdx = liveBaseKeyOffsets(c, ov)[index];
            int e = ov.findEditByBaseKeyIdx(keyIdx);
            return e >= 0 ? ov.editKeys[e] : c.tapeDoc.internKeyAt(keyIdx);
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
        if (values != null) return values[Objects.checkIndex(index, size)];
        ColdState c = cold;
        if (c.tapeDoc != null) {
            if (index < 0 || index >= size) throw new IndexOutOfBoundsException(index);
            TapeOverlay ov = c.overlay;
            if (ov == null) {
                int keyIdx = tapeKeyOffsets(c)[index];
                return c.tapeDoc.materializeLazyAt(JqDocument.skip(c.tapeDoc.tape, keyIdx));
            }
            int liveBase = c.tapeCount - ov.removedCount;
            if (index >= liveBase) return ov.addedValues[index - liveBase];
            int keyIdx = liveBaseKeyOffsets(c, ov)[index];
            int e = ov.findEditByBaseKeyIdx(keyIdx);
            if (e >= 0) return ov.editValues[e];
            return c.tapeDoc.materializeLazyAt(JqDocument.skip(c.tapeDoc.tape, keyIdx));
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
        if (c != null && c.tapeDoc != null && c.overlay != null) {
            long baseEst = c.sourceLengthBytes > 0
                    ? c.sourceLengthBytes : c.tapeDoc.estimateTapeBytes(c.tapeIdx);
            TapeOverlay ov = c.overlay;
            long delta = 0L;
            int nextDepth = depth > 0 ? depth - 1 : 0;
            for (int i = 0; i < ov.addedCount; i++) {
                delta += ov.addedKeys[i].length() + 4L + JqValues.estimateBytes(ov.addedValues[i], nextDepth);
            }
            if (ov.editBaseKeyIdx != null) {
                long[] tape = c.tapeDoc.tape;
                for (int i = 0; i < ov.editBaseKeyIdx.length; i++) {
                    int keyIdx = ov.editBaseKeyIdx[i];
                    long oldEst = c.tapeDoc.estimateTapeBytes(JqDocument.skip(tape, keyIdx));
                    JqValue repl = ov.editValues[i];
                    if (repl != null) {
                        delta += JqValues.estimateBytes(repl, nextDepth) - oldEst;
                    } else {
                        delta -= (ov.editKeys[i].length() + 4L + oldEst);
                    }
                }
            }
            return Math.max(2L, baseEst + delta);
        }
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

    /** Package-private: backing document when tape-backed and compact- or minify-serializable, else null. */
    JqDocument compactTapeDoc() {
        if (keys != null) return null;
        ColdState c = cold;
        if (c == null || c.tapeDoc == null || c.overlay != null) return null;
        return (c.tapeDoc.compactLayout || (c.tapeIdx == 0 && c.tapeDoc.canMinifyRoot()))
                ? c.tapeDoc : null;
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
                TapeOverlay ov = c.overlay;
                if (ov == null) {
                    for (int keyIdx : tapeKeyOffsets(c)) {
                        String key = doc.internKeyAt(keyIdx, l1);
                        action.accept(key, doc.materializeLazyAt(JqDocument.skip(tape, keyIdx)));
                    }
                } else {
                    int[] editIdxs = ov.editBaseKeyIdx;
                    int editCount = editIdxs == null ? 0 : editIdxs.length;
                    int editPos = 0;
                    int i = c.tapeIdx + 1;
                    int end = c.tapeEnd;
                    while (i < end) {
                        long kw = tape[i];
                        if (JqDocument.tagOf(kw) == JqDocument.TAG_SKIP) {
                            i = (int) (kw & JqDocument.MASK_30);
                            continue;
                        }
                        int valIdx = JqDocument.skip(tape, i);
                        if (editPos < editCount && i == editIdxs[editPos]) {
                            JqValue repl = ov.editValues[editPos];
                            if (repl != null) action.accept(ov.editKeys[editPos], repl);
                            editPos++;
                        } else {
                            action.accept(doc.internKeyAt(i, l1), doc.materializeLazyAt(valIdx));
                        }
                        i = JqDocument.skip(tape, valIdx);
                    }
                    for (int a = 0; a < ov.addedCount; a++) {
                        action.accept(ov.addedKeys[a], ov.addedValues[a]);
                    }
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
                JqDocument doc = c.tapeDoc;
                long[] tape = doc.tape;
                TapeOverlay ov = c.overlay;
                if (ov == null) {
                    int[] keyOffsets = tapeKeyOffsets(c);
                    var list = new java.util.ArrayList<JqValue>(keyOffsets.length);
                    for (int keyIdx : keyOffsets) {
                        list.add(doc.materializeLazyAt(JqDocument.skip(tape, keyIdx)));
                    }
                    return list;
                }
                var list = new java.util.ArrayList<JqValue>(this.size);
                int[] editIdxs = ov.editBaseKeyIdx;
                int editCount = editIdxs == null ? 0 : editIdxs.length;
                int editPos = 0;
                int i = c.tapeIdx + 1;
                int end = c.tapeEnd;
                while (i < end) {
                    long kw = tape[i];
                    if (JqDocument.tagOf(kw) == JqDocument.TAG_SKIP) {
                        i = (int) (kw & JqDocument.MASK_30);
                        continue;
                    }
                    int valIdx = JqDocument.skip(tape, i);
                    if (editPos < editCount && i == editIdxs[editPos]) {
                        JqValue repl = ov.editValues[editPos];
                        if (repl != null) list.add(repl);
                        editPos++;
                    } else {
                        list.add(doc.materializeLazyAt(valIdx));
                    }
                    i = JqDocument.skip(tape, valIdx);
                }
                for (int a = 0; a < ov.addedCount; a++) {
                    list.add(ov.addedValues[a]);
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
                JqValue v = tapeGetOrNull(key, c);
                return v != null ? Optional.of(v) : Optional.empty();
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
            if (c.tapeDoc != null) return tapeHas(key, c);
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
                    JqDocument doc = tc.tapeDoc;
                    JqValues.InternSlot[] l1 = JqValues.internL1();
                    TapeOverlay ov = tc.overlay;
                    if (ov == null) {
                        int[] keyOffsets = tapeKeyOffsets(tc);
                        String[] arr = new String[keyOffsets.length];
                        for (int k = 0; k < keyOffsets.length; k++) {
                            arr[k] = doc.internKeyAt(keyOffsets[k], l1);
                        }
                        cached = arr;
                    } else {
                        String[] arr = new String[this.size];
                        int[] editIdxs = ov.editBaseKeyIdx;
                        int editCount = editIdxs == null ? 0 : editIdxs.length;
                        int editPos = 0;
                        int out = 0;
                        long[] tape = doc.tape;
                        int i = tc.tapeIdx + 1;
                        int end = tc.tapeEnd;
                        while (i < end) {
                            long kw = tape[i];
                            if (JqDocument.tagOf(kw) == JqDocument.TAG_SKIP) {
                                i = (int) (kw & JqDocument.MASK_30);
                                continue;
                            }
                            if (editPos < editCount && i == editIdxs[editPos]) {
                                if (ov.editValues[editPos] != null) arr[out++] = ov.editKeys[editPos];
                                editPos++;
                            } else {
                                arr[out++] = doc.internKeyAt(i, l1);
                            }
                            int valIdx = JqDocument.skip(tape, i);
                            i = JqDocument.skip(tape, valIdx);
                        }
                        for (int a = 0; a < ov.addedCount; a++) {
                            arr[out++] = ov.addedKeys[a];
                        }
                        cached = arr;
                    }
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
                : (cold.tapeDoc != null ? size == 0 : cold.externalMap.isEmpty())) return "{}";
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
        final String[] ks = this.keys;
        final JqValue[] vs = this.values;
        final int n = this.size;
        if (n == 0) { sb.append("{}"); return; }
        if (n > ks.length || n > vs.length) {
            throw new IndexOutOfBoundsException();
        }
        sb.append('{');
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(',');
            // Try pre-computed JSON key form from intern cache (e.g., "\"user\":")
            // Eliminates escapeJson scan + 3 separate appends for interned keys
            String key = ks[i];
            String jsonKey = JqValues.internedJsonKeyFast(key);
            if (jsonKey != null) {
                sb.append(jsonKey);
            } else {
                sb.append('"');
                JqString.escapeJson(key, sb);
                sb.append("\":");
            }
            // Type-specialize dispatch to help JIT devirtualize the common cases
            // (avoids itable stub overhead for interface method dispatch)
            JqValue v = vs[i];
            if (v instanceof JqString s) s.appendTo(sb);
            else if (v instanceof JqNumber num) num.appendTo(sb);
            else if (v instanceof JqBoolean b) sb.append(b.booleanValue() ? "true" : "false");
            else if (v instanceof JqNull) sb.append("null");
            else v.appendTo(sb); // JqObject, JqArray — recurse
        }
        sb.append('}');
    }

    @Override
    public void appendToBytes(ByteOutput out) {
        final String[] ks = this.keys;
        if (ks == null) {
            appendNonArrayToBytes(out);
            return;
        }
        final int n = this.size;
        if (n == 0) {
            out.writeTwoBytes('{', '}');
            return;
        }
        ByteOutput.KeyPrefixes prefixes;
        if (ks == out.hotKeys) {
            ByteOutput.KeyPrefixes hot = out.hotPrefixes;
            if (hot != null && hot.ends.length == n) {
                prefixes = hot;
            } else if (hot == null && ks.length == n) {
                prefixes = out.promoteHotKeys(ks, n);
            } else {
                prefixes = out.lookupKeyPrefixes(ks, n);
            }
        } else if (out.hotKeys == null && ks.length == n) {
            out.hotKeys = ks;
            prefixes = null;
        } else {
            prefixes = out.lookupKeyPrefixes(ks, n);
        }
        if (prefixes != null) {
            appendWithKeyPrefixes(out, prefixes);
        } else {
            appendUncachedToBytes(out);
        }
    }

    private void appendNonArrayToBytes(ByteOutput out) {
        ColdState c = cold;
        if (c.tapeDoc != null) {
            TapeOverlay ov = c.overlay;
            if (ov == null) {
                c.tapeDoc.appendValueToBytes(out, c.tapeIdx);
            } else {
                c.tapeDoc.appendTapeOverlayToBytes(out, c.tapeIdx,
                        ov.editBaseKeyIdx, ov.editValues,
                        ov.addedKeys, ov.addedValues, ov.addedCount);
            }
        } else {
            appendFromMapBytes(out);
        }
    }

    private void appendWithKeyPrefixes(ByteOutput out, ByteOutput.KeyPrefixes prefixes) {
        final byte[] blob = prefixes.bytes;
        final int[] ends = prefixes.ends;
        final JqValue[] vs = this.values;
        final int n = ends.length;
        if (n > vs.length) {
            throw new IndexOutOfBoundsException();
        }
        int off = 0;
        for (int i = 0; i < n; i++) {
            int end = ends[i];
            out.writeKeySlice(blob, off, end - off);
            off = end;
            appendValueBytes(out, vs[i]);
        }
        out.writeByte('}');
    }

    private void appendUncachedToBytes(ByteOutput out) {
        final String[] ks = this.keys;
        final JqValue[] vs = this.values;
        final int n = this.size;
        if (n > ks.length || n > vs.length) {
            throw new IndexOutOfBoundsException();
        }
        for (int i = 0; i < n; i++) {
            String key = ks[i];
            byte[] ki = JqValues.internedCommaJsonKeyBytes(key);
            if (ki != null) {
                if (i == 0) {
                    out.writeOpenCommaKey(ki);
                } else {
                    out.writeKey(ki);
                }
            } else {
                out.writeJsonKey(key, i == 0 ? '{' : ',');
            }
            appendValueBytes(out, vs[i]);
        }
        out.writeByte('}');
    }

    static void appendValueBytes(ByteOutput out, JqValue v) {
        // Type-specialized dispatch (same pattern as appendTo)
        if (v instanceof JqString s) s.appendToBytes(out);
        else if (v instanceof JqNumber n) n.appendToBytes(out);
        else if (v instanceof JqObject o) o.appendToBytes(out);
        else if (v instanceof JqArray a) a.appendToBytes(out);
        else if (v instanceof JqBoolean b) { if (b.booleanValue()) out.writeTrue(); else out.writeFalse(); }
        else if (v instanceof JqNull) out.writeNull();
        else v.appendToBytes(out);
    }

    static void appendKeyAndValueBytes(ByteOutput out, String key, JqValue value, boolean comma) {
        byte[] kb = JqValues.internedCommaJsonKeyBytes(key);
        if (kb != null) {
            if (comma) {
                out.writeKey(kb);
            } else {
                out.writeBytes(kb, 1, kb.length - 1);
            }
        } else {
            out.writeJsonKey(key, comma ? ',' : 0);
        }
        appendValueBytes(out, value);
    }

    private static void appendKeyTo(StringBuilder sb, String key, boolean comma) {
        if (comma) sb.append(',');
        String jsonKey = JqValues.internedJsonKeyFast(key);
        if (jsonKey != null) {
            sb.append(jsonKey);
        } else {
            sb.append('"');
            JqString.escapeJson(key, sb);
            sb.append("\":");
        }
    }

    private void appendTapeTo(StringBuilder sb, ColdState c) {
        sb.append('{');
        JqDocument doc = c.tapeDoc;
        long[] tape = doc.tape;
        int end = c.tapeEnd;
        JqValues.InternSlot[] l1 = JqValues.internL1();
        TapeOverlay ov = c.overlay;
        int[] editIdxs = ov == null ? null : ov.editBaseKeyIdx;
        int editCount = editIdxs == null ? 0 : editIdxs.length;
        int editPos = 0;
        boolean emittedAny = false;
        int i = c.tapeIdx + 1;
        while (i < end) {
            long kw = tape[i];
            if (JqDocument.tagOf(kw) == JqDocument.TAG_SKIP) {
                i = (int) (kw & JqDocument.MASK_30);
                continue;
            }
            int valIdx = JqDocument.skip(tape, i);
            if (editPos < editCount && i == editIdxs[editPos]) {
                JqValue repl = ov.editValues[editPos];
                if (repl != null) {
                    appendKeyTo(sb, ov.editKeys[editPos], emittedAny);
                    repl.appendTo(sb);
                    emittedAny = true;
                }
                editPos++;
            } else {
                appendKeyTo(sb, doc.internKeyAt(i, l1), emittedAny);
                doc.materializeLazyAt(valIdx).appendTo(sb);
                emittedAny = true;
            }
            i = JqDocument.skip(tape, valIdx);
        }
        if (ov != null) {
            for (int a = 0; a < ov.addedCount; a++) {
                appendKeyTo(sb, ov.addedKeys[a], emittedAny);
                ov.addedValues[a].appendTo(sb);
                emittedAny = true;
            }
        }
        sb.append('}');
    }

    private void appendFromMapBytes(ByteOutput out) {
        Map<String, JqValue> ext = cold.externalMap;
        if (ext.isEmpty()) { out.writeTwoBytes('{', '}'); return; }
        boolean first = true;
        for (var e : ext.entrySet()) {
            String key = e.getKey();
            if (first) {
                first = false;
                byte[] keyBytes = JqValues.internedCommaJsonKeyBytes(key);
                if (keyBytes != null) {
                    out.writeOpenCommaKey(keyBytes);
                } else {
                    out.writeJsonKey(key, '{');
                }
            } else {
                byte[] keyBytes = JqValues.internedCommaJsonKeyBytes(key);
                if (keyBytes != null) {
                    out.writeKey(keyBytes);
                } else {
                    out.writeJsonKey(key, ',');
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
            String jsonKey = JqValues.internedJsonKeyFast(e.getKey());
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
                return tapeGetOrNull(k, cold);
            }
            return null; // Map contract: null for missing, not JqNull
        }

        @Override
        public boolean containsKey(Object key) {
            return key instanceof String k && tapeHas(k, cold);
        }

        @Override
        public int size() { return JqObject.this.size; }

        @Override
        public boolean isEmpty() { return JqObject.this.size == 0; }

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
                    TapeOverlay ov = cold.overlay;
                    if (ov == null) {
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
                    return new Iterator<>() {
                        final JqDocument doc = cold.tapeDoc;
                        final long[] tape = doc.tape;
                        final int end = cold.tapeEnd;
                        final JqValues.InternSlot[] l1 = JqValues.internL1();
                        final int[] editIdxs = ov.editBaseKeyIdx;
                        final int editCount = editIdxs == null ? 0 : editIdxs.length;
                        int editPos;
                        int pos = advanceToLive(cold.tapeIdx + 1);
                        int addedPos;

                        private int advanceToLive(int p) {
                            while (p < end) {
                                long kw = tape[p];
                                if (JqDocument.tagOf(kw) == JqDocument.TAG_SKIP) {
                                    p = (int) (kw & JqDocument.MASK_30);
                                    continue;
                                }
                                if (editPos < editCount && p == editIdxs[editPos] && ov.editValues[editPos] == null) {
                                    editPos++;
                                    p = JqDocument.skip(tape, JqDocument.skip(tape, p));
                                    continue;
                                }
                                break;
                            }
                            return p;
                        }

                        @Override public boolean hasNext() {
                            return pos < end || addedPos < ov.addedCount;
                        }

                        @Override public Entry<String, JqValue> next() {
                            if (pos < end) {
                                int p = pos;
                                int valIdx = JqDocument.skip(tape, p);
                                String key;
                                JqValue value;
                                if (editPos < editCount && p == editIdxs[editPos]) {
                                    key = ov.editKeys[editPos];
                                    value = ov.editValues[editPos];
                                    editPos++;
                                } else {
                                    key = doc.internKeyAt(p, l1);
                                    value = doc.materializeLazyAt(valIdx);
                                }
                                pos = advanceToLive(JqDocument.skip(tape, valIdx));
                                return Map.entry(key, value);
                            }
                            if (addedPos < ov.addedCount) {
                                int a = addedPos++;
                                return Map.entry(ov.addedKeys[a], ov.addedValues[a]);
                            }
                            throw new java.util.NoSuchElementException();
                        }
                    };
                }

                @Override public int size() { return JqObject.this.size; }
            };
        }

        @Override
        public Set<String> keySet() {
            return new AbstractSet<>() {
                @Override
                public Iterator<String> iterator() {
                    TapeOverlay ov = cold.overlay;
                    if (ov == null) {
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
                    return new Iterator<>() {
                        final JqDocument doc = cold.tapeDoc;
                        final long[] tape = doc.tape;
                        final int end = cold.tapeEnd;
                        final JqValues.InternSlot[] l1 = JqValues.internL1();
                        final int[] editIdxs = ov.editBaseKeyIdx;
                        final int editCount = editIdxs == null ? 0 : editIdxs.length;
                        int editPos;
                        int pos = advanceToLive(cold.tapeIdx + 1);
                        int addedPos;

                        private int advanceToLive(int p) {
                            while (p < end) {
                                long kw = tape[p];
                                if (JqDocument.tagOf(kw) == JqDocument.TAG_SKIP) {
                                    p = (int) (kw & JqDocument.MASK_30);
                                    continue;
                                }
                                if (editPos < editCount && p == editIdxs[editPos] && ov.editValues[editPos] == null) {
                                    editPos++;
                                    p = JqDocument.skip(tape, JqDocument.skip(tape, p));
                                    continue;
                                }
                                break;
                            }
                            return p;
                        }

                        @Override public boolean hasNext() {
                            return pos < end || addedPos < ov.addedCount;
                        }

                        @Override public String next() {
                            if (pos < end) {
                                int p = pos;
                                int valIdx = JqDocument.skip(tape, p);
                                String key;
                                if (editPos < editCount && p == editIdxs[editPos]) {
                                    key = ov.editKeys[editPos];
                                    editPos++;
                                } else {
                                    key = doc.internKeyAt(p, l1);
                                }
                                pos = advanceToLive(JqDocument.skip(tape, valIdx));
                                return key;
                            }
                            if (addedPos < ov.addedCount) {
                                return ov.addedKeys[addedPos++];
                            }
                            throw new java.util.NoSuchElementException();
                        }
                    };
                }

                @Override public int size() { return JqObject.this.size; }
                @Override public boolean contains(Object o) { return o instanceof String k && tapeHas(k, cold); }
            };
        }

        @Override
        public Collection<JqValue> values() {
            return new AbstractCollection<>() {
                @Override
                public Iterator<JqValue> iterator() {
                    TapeOverlay ov = cold.overlay;
                    if (ov == null) {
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
                    return new Iterator<>() {
                        final JqDocument doc = cold.tapeDoc;
                        final long[] tape = doc.tape;
                        final int end = cold.tapeEnd;
                        final int[] editIdxs = ov.editBaseKeyIdx;
                        final int editCount = editIdxs == null ? 0 : editIdxs.length;
                        int editPos;
                        int pos = advanceToLive(cold.tapeIdx + 1);
                        int addedPos;

                        private int advanceToLive(int p) {
                            while (p < end) {
                                long kw = tape[p];
                                if (JqDocument.tagOf(kw) == JqDocument.TAG_SKIP) {
                                    p = (int) (kw & JqDocument.MASK_30);
                                    continue;
                                }
                                if (editPos < editCount && p == editIdxs[editPos] && ov.editValues[editPos] == null) {
                                    editPos++;
                                    p = JqDocument.skip(tape, JqDocument.skip(tape, p));
                                    continue;
                                }
                                break;
                            }
                            return p;
                        }

                        @Override public boolean hasNext() {
                            return pos < end || addedPos < ov.addedCount;
                        }

                        @Override public JqValue next() {
                            if (pos < end) {
                                int p = pos;
                                int valIdx = JqDocument.skip(tape, p);
                                JqValue value;
                                if (editPos < editCount && p == editIdxs[editPos]) {
                                    value = ov.editValues[editPos];
                                    editPos++;
                                } else {
                                    value = doc.materializeLazyAt(valIdx);
                                }
                                pos = advanceToLive(JqDocument.skip(tape, valIdx));
                                return value;
                            }
                            if (addedPos < ov.addedCount) {
                                return ov.addedValues[addedPos++];
                            }
                            throw new java.util.NoSuchElementException();
                        }
                    };
                }

                @Override public int size() { return JqObject.this.size; }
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
                            if (pos >= size) throw new java.util.NoSuchElementException();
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
                        @Override public String next() {
                            if (pos >= size) throw new java.util.NoSuchElementException();
                            return keys[pos++];
                        }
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
                        @Override public JqValue next() {
                            if (pos >= size) throw new java.util.NoSuchElementException();
                            return values[pos++];
                        }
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
