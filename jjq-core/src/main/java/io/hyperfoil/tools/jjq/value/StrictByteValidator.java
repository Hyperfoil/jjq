package io.hyperfoil.tools.jjq.value;

/**
 * Strict-grammar validation gate for on-demand {@code applyStrict(byte[])}
 * extraction (issue #211 Phase 4).
 *
 * <p>Walks raw UTF-8 JSON bytes and decides whether a leniently-extracted
 * result is trustworthy for strict semantics. This is a gate, not a parser:
 * any rejection simply makes the caller fall back to
 * {@code apply(JqValues.parseStrict(...))}, which produces the exact result
 * or exception. The validator must therefore catch every input the strict
 * parser rejects (a rejection superset) — extra rejections are safe, just
 * slower.</p>
 *
 * <p>Checks: whole-document kernel (UTF-8 and grammar in one pass for
 * compact input, when the jjq-vector module is present), then — on
 * decline — UTF-8 validity (upfront), strict number grammar, exact
 * literal spelling, separator placement, container termination,
 * nesting depth, trailing content, escape-sequence validity, and
 * conservative surrogate handling (paired surrogate escapes pass;
 * unpaired ones reject so the full parser applies the configured
 * policy). Raw control characters inside strings are accepted,
 * mirroring the strict parser. BOMs always reject here so the full
 * parser applies {@code BomPolicy} exactly, and raw NULs reject under
 * {@code NulPolicy.REJECT} so the full parser applies that policy
 * with its exact positioned error.</p>
 */
final class StrictByteValidator {

    /**
     * Optional accelerated clean-string scanner (jjq-vector, issue #211
     * Phase 4 follow-up), discovered once. Null when the module is
     * absent — the scalar SWAR path below then runs unchanged, keeping
     * jjq-core dependency-free. Escape validation never accelerates:
     * the kernel only serves escape-free strings and declines otherwise,
     * so acceptance can never diverge from the scalar scanner.
     */
    private static final JsonStringValidateKernel STRING_KERNEL = loadStringKernel();

    private static JsonStringValidateKernel loadStringKernel() {
        try {
            var it = java.util.ServiceLoader.load(JsonStringValidateKernel.class).iterator();
            return it.hasNext() ? it.next() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Optional accelerated whole-document validator (jjq-vector, issue
     * #211 Phase 4 follow-up), discovered once. Null when the module
     * is absent. The kernel validates the complete document with a
     * block-windowed SIMD pass — KV-run fast path for compact
     * string-heavy JSON plus a general fallback — and only positively
     * valid documents return true; anything else falls to the walk
     * below. The kernel can never accept what the walk rejects (the
     * gate contract), so acceptance divergence is impossible.
     */
    private static final JsonStrictValidateKernel STRICT_KERNEL = loadStrictKernel();

    private static JsonStrictValidateKernel loadStrictKernel() {
        try {
            var it = java.util.ServiceLoader.load(JsonStrictValidateKernel.class).iterator();
            return it.hasNext() ? it.next() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private StrictByteValidator() {}

    /** True when the optional whole-document SIMD validator kernel is present and enabled. */
    static boolean hasActiveStrictKernel() {
        JsonStrictValidateKernel strict = STRICT_KERNEL;
        return strict != null && strict.isEnabled();
    }

    /** Optional clean-string SIMD kernel if present and currently enabled, else {@code null}. */
    static JsonStringValidateKernel activeStringKernel() {
        JsonStringValidateKernel kernel = STRING_KERNEL;
        return kernel != null && kernel.isEnabled() ? kernel : null;
    }

    /**
     * Validate the entire JSON slice strictly while recording the byte start
     * offsets of every value matched by {@code root} in one walk (issue #341).
     * Unmatched subtrees delegate straight to the untouched {@link #validateValue}
     * fast path. Returns {@code true} only when the whole slice is strict-valid
     * and every active trie node matched without type errors or escaped keys.
     */
    static boolean validateAndExtract(byte[] d, int offset, int length, ParseOptions options,
                                      StrictExtractPlan.TrieNode root, int[] matchedStarts) {
        return validateAndExtract(d, offset, length, options, root, matchedStarts, null);
    }

    static boolean validateAndExtract(byte[] d, int offset, int length, ParseOptions options,
                                      StrictExtractPlan.TrieNode root, int[] matchedStarts,
                                      DupScratch dup) {
        int end = offset + length;
        long maxRecordSize = options.maxRecordSize();
        if (maxRecordSize >= 0 && length > maxRecordSize) return false;
        int p = skipWs(d, offset, end);
        if (p >= end) return false; // empty: full parser binds JqNull
        if (end - p >= 3 && (d[p] & 0xFF) == 0xEF
                && (d[p + 1] & 0xFF) == 0xBB && (d[p + 2] & 0xFF) == 0xBF) {
            return false; // BOM: let the full parser apply BomPolicy
        }
        boolean checkDuplicates =
                options.duplicatePolicy() != ParseOptions.DuplicatePolicy.TRUST_UNIQUE;
        boolean rejectNul = options.nulPolicy() == ParseOptions.NulPolicy.REJECT;
        int maxDepth = options.maxDepth();
        if (rejectNul) {
            if (Utf8.validateNoNul(d, offset, length) != -1) return false;
        } else {
            if (Utf8.validate(d, offset, length) >= 0) return false;
        }
        JsonStringValidateKernel kernel = STRING_KERNEL;
        if (kernel != null && !kernel.isEnabled()) kernel = null;
        if (checkDuplicates) {
            if (dup == null) {
                dup = new DupScratch();
            } else {
                dup.reset();
            }
            if (root == null) {
                p = validateValueReject(d, p, end, 0, maxDepth, kernel, options, dup);
            } else {
                p = validateValueWithTrieReject(d, p, end, 0, maxDepth, kernel,
                        options, root, matchedStarts, dup);
            }
        } else if (root == null) {
            p = validateValue(d, p, end, 0, maxDepth, kernel, options);
        } else {
            p = validateValueWithTrie(d, p, end, 0, maxDepth, kernel,
                    options, root, matchedStarts);
        }
        if (p < 0) return false;
        p = skipWs(d, p, end);
        return p == end;
    }

    private static int validateValueWithTrie(byte[] d, int p, int end, int level, int maxDepth,
            JsonStringValidateKernel kernel, ParseOptions options,
            StrictExtractPlan.TrieNode node, int[] matchedStarts) {
        if (p >= end) return -1;
        if (node.captureSlot >= 0 && matchedStarts[node.captureSlot] < 0) {
            matchedStarts[node.captureSlot] = p;
        }
        int kind = node.kind;
        if (kind == StrictExtractPlan.TrieNode.KIND_LEAF) {
            return validateValue(d, p, end, level, maxDepth, kernel, options);
        }
        byte b = d[p];
        if (kind == StrictExtractPlan.TrieNode.KIND_OBJECT) {
            if (b == '{') {
                return validateObjectWithTrie(d, p, end, level + 1, maxDepth, kernel,
                        options, node, matchedStarts);
            }
            if (b == 'n') {
                return p + 4 <= end && SwarUtil.loadInt(d, p) == SwarUtil.NULL_INT ? p + 4 : -1;
            }
            return -1;
        }
        // KIND_ARRAY
        if (b == '[') {
            return validateArrayWithTrie(d, p, end, level + 1, maxDepth, kernel,
                    options, node, matchedStarts);
        }
        if (b == 'n') {
            return p + 4 <= end && SwarUtil.loadInt(d, p) == SwarUtil.NULL_INT ? p + 4 : -1;
        }
        return -1;
    }

    private static int validateObjectWithTrie(byte[] d, int p, int end, int level, int maxDepth,
            JsonStringValidateKernel kernel, ParseOptions options,
            StrictExtractPlan.TrieNode node, int[] matchedStarts) {
        if (level > maxDepth) return -1;
        p = skipWs(d, p + 1, end);
        if (p >= end) return -1;
        if (d[p] == '}') return p + 1;

        byte[][] keys = node.keys;
        StrictExtractPlan.TrieNode[] children = node.children;
        long lenMask = node.lenMask;
        boolean hasLongKey = node.hasLongKey;
        int remaining = keys.length;
        long matchedMask = 0L;
        int maxKeyLength = options.maxKeyLength();

        while (true) {
            if (p >= end || d[p] != '"') return -1;
            int keyStart = p + 1;
            int afterKey = validateUnescapedKey(d, p, end);
            if (afterKey < 0) return -1;
            int keyLen = (afterKey - 1) - keyStart;
            if (maxKeyLength >= 0 && keyLen > maxKeyLength) return -1;

            p = skipWs(d, afterKey, end);
            if (p >= end || d[p] != ':') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end) return -1;

            StrictExtractPlan.TrieNode child = null;
            if (keyLen < 64 ? ((lenMask & (1L << keyLen)) != 0L) : hasLongKey) {
                for (int i = 0; i < keys.length; i++) {
                    long bit = 1L << i;
                    if ((matchedMask & bit) != 0L) continue;
                    byte[] expected = keys[i];
                    if (expected.length == keyLen
                            && java.util.Arrays.equals(d, keyStart, keyStart + keyLen,
                                    expected, 0, keyLen)) {
                        matchedMask |= bit;
                        remaining--;
                        child = children[i];
                        break;
                    }
                }
            }

            if (child != null) {
                p = validateValueWithTrie(d, p, end, level, maxDepth, kernel,
                        options, child, matchedStarts);
            } else {
                p = validateValue(d, p, end, level, maxDepth, kernel, options);
            }
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end) return -1;
            byte sep = d[p];
            if (sep == '}') return p + 1;
            if (sep != ',') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end) return -1;
            if (remaining == 0) {
                return validateObjectTail(d, p, end, level, maxDepth, kernel, options);
            }
        }
    }

    private static int validateObjectTail(byte[] d, int p, int end, int level, int maxDepth,
            JsonStringValidateKernel kernel, ParseOptions options) {
        int maxKeyLength = options.maxKeyLength();
        while (true) {
            if (p >= end || d[p] != '"') return -1;
            p = validateString(d, p, end, kernel, maxKeyLength);
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end || d[p] != ':') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end) return -1;
            p = validateValue(d, p, end, level, maxDepth, kernel, options);
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end) return -1;
            byte sep = d[p];
            if (sep == '}') return p + 1;
            if (sep != ',') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end) return -1;
        }
    }

    private static int validateArrayWithTrie(byte[] d, int p, int end, int level, int maxDepth,
            JsonStringValidateKernel kernel, ParseOptions options,
            StrictExtractPlan.TrieNode node, int[] matchedStarts) {
        if (level > maxDepth) return -1;
        p = skipWs(d, p + 1, end);
        if (p >= end) return -1;
        if (d[p] == ']') return p + 1;

        int[] indices = node.indices;
        StrictExtractPlan.TrieNode[] children = node.children;
        int nextIdx = 0;
        int nextTarget = indices[0];
        int elemIdx = 0;

        while (true) {
            if (elemIdx == nextTarget) {
                p = validateValueWithTrie(d, p, end, level, maxDepth, kernel,
                        options, children[nextIdx], matchedStarts);
                nextIdx++;
                nextTarget = nextIdx < indices.length ? indices[nextIdx] : -1;
            } else {
                p = validateValue(d, p, end, level, maxDepth, kernel, options);
            }
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end) return -1;
            byte sep = d[p];
            if (sep == ']') return p + 1;
            if (sep != ',') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end || d[p] == ']') return -1;
            elemIdx++;
            if (nextTarget < 0) {
                return validateArrayTail(d, p, end, level, maxDepth, kernel, options);
            }
        }
    }

    private static int validateArrayTail(byte[] d, int p, int end, int level, int maxDepth,
            JsonStringValidateKernel kernel, ParseOptions options) {
        while (true) {
            p = validateValue(d, p, end, level, maxDepth, kernel, options);
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end) return -1;
            byte sep = d[p];
            if (sep == ']') return p + 1;
            if (sep != ',') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end || d[p] == ']') return -1;
        }
    }

    /**
     * Scan an object key starting at its opening quote, returning the offset
     * past its closing quote, or {@code -1} if unterminated or containing an
     * escape sequence (so escaped keys decline to the full parser).
     */
    private static int validateUnescapedKey(byte[] d, int pos, int end) {
        int p = pos + 1;
        while (p + 8 <= end) {
            long word = SwarUtil.loadLong(d, p);
            long quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
            long bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
            long hit = quoteHits | bsHits;
            if (hit != 0) {
                p += SwarUtil.getIndex(hit);
                return (bsHits & (hit & -hit)) == 0 ? p + 1 : -1;
            }
            p += 8;
        }
        while (p < end) {
            byte b = d[p];
            if (b == '"') return p + 1;
            if (b == '\\') return -1;
            p++;
        }
        return -1;
    }

    /**
     * @return true when the range holds exactly one strict-valid JSON value
     *         honoring {@code options} (under {@code TRUST_UNIQUE} duplicate
     *         keys are not checked; under {@code REJECT} / {@code KEEP_LAST}
     *         any duplicate or escaped key declines so the full strict parser
     *         produces the exact result or exception)
     */
    static boolean validate(byte[] d, int offset, int length, ParseOptions options) {
        return validate(d, offset, length, options, null);
    }

    static boolean validate(byte[] d, int offset, int length, ParseOptions options, DupScratch dup) {
        int end = offset + length;
        long maxRecordSize = options.maxRecordSize();
        if (maxRecordSize >= 0 && length > maxRecordSize) return false;
        int p = skipWs(d, offset, end);
        if (p >= end) return false; // empty: full parser binds JqNull
        if (end - p >= 3 && (d[p] & 0xFF) == 0xEF
                && (d[p + 1] & 0xFF) == 0xBB && (d[p + 2] & 0xFF) == 0xBF) {
            return false; // BOM: let the full parser apply BomPolicy
        }
        boolean checkDuplicates =
                options.duplicatePolicy() != ParseOptions.DuplicatePolicy.TRUST_UNIQUE;
        boolean rejectNul = options.nulPolicy() == ParseOptions.NulPolicy.REJECT;
        int maxDepth = options.maxDepth();
        // Whole-document kernel FIRST (TRUST_UNIQUE only; the SIMD kernel does
        // not track duplicate keys): for compact input it proves UTF-8 validity
        // and grammar in ONE pass over the bytes. Declines (pretty-printed,
        // escape-bearing heads, module absent) fall through to the pre-pass and
        // the walk — the exact pre-kernel behavior.
        if (!checkDuplicates) {
            JsonStrictValidateKernel strict = STRICT_KERNEL;
            if (strict != null && strict.isEnabled()
                    && strict.validate(d, p, end, maxDepth,
                            options.maxNumberLength(), options.maxNumberScale(),
                            options.maxStringLength(), options.maxKeyLength())) {
                // The kernel treats raw NULs inside strings as grammar-legal
                // ASCII; mirror the parser's upfront check under REJECT via
                // SWAR. Running it only after kernel acceptance avoids a wasted
                // full-document scan whenever the kernel declines upfront.
                return !rejectNul || SwarUtil.findZeroByte(d, offset, end) < 0;
            }
        }
        if (rejectNul) {
            if (Utf8.validateNoNul(d, offset, length) != -1) return false;
        } else {
            if (Utf8.validate(d, offset, length) >= 0) return false;
        }
        // Resolve the accelerated clean-string kernel ONCE per document:
        // the dynamic enabled check reads a system property, far too
        // costly to repeat per string (hundreds of thousands of calls).
        JsonStringValidateKernel kernel = STRING_KERNEL;
        if (kernel != null && !kernel.isEnabled()) kernel = null;
        if (checkDuplicates) {
            if (dup == null) {
                dup = new DupScratch();
            } else {
                dup.reset();
            }
            p = validateValueReject(d, p, end, 0, maxDepth, kernel, options, dup);
        } else {
            p = validateValue(d, p, end, 0, maxDepth, kernel, options);
        }
        if (p < 0) return false;
        p = skipWs(d, p, end);
        return p == end;
    }

    /**
     * Validate that {@code d[offset .. offset + length)} holds one strict-valid,
     * UTF-8-valid JSON value whose non-whitespace tokens are already in canonical
     * {@code jjq} compact serialization form (under {@code TRUST_UNIQUE}), so
     * stripping outside-string whitespace via {@link JsonMinifier} produces
     * output byte-identical to full strict parsing and compact serialization.
     */
    static boolean validateCanonical(byte[] d, int offset, int length, ParseOptions options) {
        if (options.duplicatePolicy() != ParseOptions.DuplicatePolicy.TRUST_UNIQUE) {
            return false;
        }
        int end = offset + length;
        long maxRecordSize = options.maxRecordSize();
        if (maxRecordSize >= 0 && length > maxRecordSize) return false;
        int p = skipWs(d, offset, end);
        if (p >= end) return false; // empty -> full parser binds JqNull
        if (end - p >= 3 && (d[p] & 0xFF) == 0xEF
                && (d[p + 1] & 0xFF) == 0xBB && (d[p + 2] & 0xFF) == 0xBF) {
            return false; // BOM -> let full parser apply BomPolicy
        }
        JsonStrictValidateKernel strict = STRICT_KERNEL;
        if (strict == null || !strict.isEnabled()) return false;
        return strict.validateCanonical(d, p, end, options.maxDepth(),
                options.maxNumberLength(), options.maxNumberScale(),
                options.maxStringLength(), options.maxKeyLength());
    }

    // ========================================================================
    //  Duplicate-key-checking strict walk (DuplicatePolicy.REJECT, issue #342)
    // ========================================================================

    private static final int DUP_LINEAR_MAX = 16;
    private static final int DUP_TABLE_DEPTHS = 32;
    private static final int DUP_TABLE_MAX_CACHED = 4096;
    private static final int DUP_SCHEMA_MAX_KEYS = 512;
    private static final long HASH_MULT = 0x9E3779B97F4A7C15L;

    static final class DupScratch {
        long lastKeyHash;
        long[] hashStack;
        int top;
        long[][] tables;
        // Per-depth last validated wide-object key-hash sequence (depth < 32):
        // consecutive homogeneous wide objects (e.g. 127-key telemetry records)
        // match in 1 long compare/key without touching hashStack or hash tables.
        long[][] prevHashes;
        int[] prevHashLens;
        long[][] orderScratch;

        void reset() {
            this.top = 0;
        }

        void pushFour(int base, long h0, long h1, long h2, long h3) {
            ensureStack(base + 4);
            long[] s = this.hashStack;
            s[base] = h0;
            s[base + 1] = h1;
            s[base + 2] = h2;
            s[base + 3] = h3;
            this.top = base + 4;
        }

        void copyPrefixToStack(int base, long[] src, int count) {
            ensureStack(base + count + 1);
            System.arraycopy(src, 0, this.hashStack, base, count);
            this.top = base + count;
        }

        boolean addLinear(int base, int count, long h) {
            long[] s = this.hashStack;
            int endIdx = base + count;
            for (int i = base; i < endIdx; i++) {
                if (s[i] == h) return false;
            }
            ensureStack(endIdx + 1);
            this.hashStack[endIdx] = h;
            this.top = endIdx + 1;
            return true;
        }

        long[] promoteTable(int level, int base, int count, long h) {
            long[] table = checkoutTable(level, count + 1);
            long[] s = this.hashStack;
            int endIdx = base + count;
            for (int i = base; i < endIdx; i++) {
                insertTableUnique(table, s[i]);
            }
            this.top = base;
            if (!insertTable(table, h)) {
                return null;
            }
            return table;
        }

        long[] promoteTableFromPrev(int level, long[] prev, int count, long h) {
            long[] table = checkoutTable(level, count + 1);
            for (int i = 0; i < count; i++) {
                insertTableUnique(table, prev[i]);
            }
            if (!insertTable(table, h)) {
                return null;
            }
            return table;
        }

        long[] checkoutOrder(int level, int minCap) {
            if (level >= DUP_TABLE_DEPTHS) return null;
            int cap = 64;
            while (cap < minCap) cap <<= 1;
            if (cap > DUP_SCHEMA_MAX_KEYS) return null;
            if (orderScratch != null) {
                long[] cached = orderScratch[level];
                if (cached != null) {
                    orderScratch[level] = null;
                    if (cached.length >= cap) return cached;
                }
            }
            return new long[cap];
        }

        void savePrevHashes(int level, long[] hashes, int count) {
            if (level >= DUP_TABLE_DEPTHS) return;
            if (prevHashes == null) {
                prevHashes = new long[DUP_TABLE_DEPTHS][];
                prevHashLens = new int[DUP_TABLE_DEPTHS];
            }
            long[] old = prevHashes[level];
            if (old != null && old != hashes) {
                if (orderScratch == null) orderScratch = new long[DUP_TABLE_DEPTHS][];
                orderScratch[level] = old;
            }
            prevHashes[level] = hashes;
            prevHashLens[level] = count;
        }

        void returnOrder(int level, long[] order) {
            if (level < DUP_TABLE_DEPTHS && order != null) {
                if (orderScratch == null) orderScratch = new long[DUP_TABLE_DEPTHS][];
                orderScratch[level] = order;
            }
        }

        private long[] checkoutTable(int level, int minEntries) {
            int minCap = 64;
            while (minCap < minEntries * 2) minCap <<= 1;
            if (level < DUP_TABLE_DEPTHS && tables != null) {
                long[] cached = tables[level];
                if (cached != null) {
                    tables[level] = null;
                    if (cached.length >= minCap) {
                        java.util.Arrays.fill(cached, 0L);
                        return cached;
                    }
                }
            }
            return new long[minCap];
        }

        void returnTable(int level, long[] table) {
            if (level < DUP_TABLE_DEPTHS && table.length <= DUP_TABLE_MAX_CACHED) {
                if (tables == null) tables = new long[DUP_TABLE_DEPTHS][];
                tables[level] = table;
            }
        }

        long[] growTable(long[] old) {
            long[] grown = new long[old.length << 1];
            for (long h : old) {
                if (h != 0L) insertTableUnique(grown, h);
            }
            return grown;
        }

        private void ensureStack(int needed) {
            long[] s = this.hashStack;
            if (s == null) {
                this.hashStack = new long[Math.max(64, needed)];
            } else if (needed > s.length) {
                int cap = s.length << 1;
                while (cap < needed) cap <<= 1;
                this.hashStack = java.util.Arrays.copyOf(s, cap);
            }
        }
    }

    private static long mix64(long x) {
        x *= HASH_MULT;
        return x ^ (x >>> 32);
    }

    private static void insertTableUnique(long[] table, long h) {
        int mask = table.length - 1;
        int slot = (int) ((h * HASH_MULT) >>> 32) & mask;
        while (table[slot] != 0L) {
            slot = (slot + 1) & mask;
        }
        table[slot] = h;
    }

    private static boolean insertTable(long[] table, long h) {
        int mask = table.length - 1;
        int slot = (int) ((h * HASH_MULT) >>> 32) & mask;
        while (true) {
            long cur = table[slot];
            if (cur == 0L) {
                table[slot] = h;
                return true;
            }
            if (cur == h) return false;
            slot = (slot + 1) & mask;
        }
    }

    /**
     * Scan an unescaped object key starting at {@code pos} and store its
     * guaranteed non-zero 64-bit hash in {@code dup.lastKeyHash}. Keys of
     * length 0..7 are packed losslessly with bit 63 cleared; keys of length
     * &gt;= 8 are word-folded with bit 63 set so short and long keys never
     * collide. Returns the offset past the closing quote, or {@code -1} on
     * unterminated string or backslash escape.
     */
    private static int scanUnescapedKeyHash(byte[] d, int pos, int end, DupScratch dup, int maxKeyLength) {
        int keyStart = pos + 1;
        int p = keyStart;
        if (p + 8 <= end) {
            long word = SwarUtil.loadLong(d, p);
            long quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
            long bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
            long hit = quoteHits | bsHits;
            if (hit != 0) {
                int idx = SwarUtil.getIndex(hit);
                if ((bsHits & (hit & -hit)) != 0) return -1;
                if (maxKeyLength >= 0 && idx > maxKeyLength) return -1;
                long mask = (1L << (idx << 3)) - 1L;
                dup.lastKeyHash = ((long) (idx + 1) << 56) | (word & mask);
                return p + idx + 1;
            }
            long h = mix64(JqValues.DupHashSeed.SEED ^ word);
            p += 8;
            while (p + 8 <= end) {
                word = SwarUtil.loadLong(d, p);
                quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
                bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
                hit = quoteHits | bsHits;
                if (hit != 0) {
                    int idx = SwarUtil.getIndex(hit);
                    if ((bsHits & (hit & -hit)) != 0) return -1;
                    long tailWord = word & ((1L << (idx << 3)) - 1L);
                    int totalLen = (p - keyStart) + idx;
                    if (maxKeyLength >= 0 && totalLen > maxKeyLength) return -1;
                    dup.lastKeyHash = mix64(h ^ tailWord ^ ((long) totalLen << 56))
                            | 0x8000000000000000L;
                    return p + idx + 1;
                }
                h = mix64(h ^ word);
                p += 8;
            }
            long tailWord = 0L;
            int shift = 0;
            while (p < end) {
                byte b = d[p];
                if (b == '"') {
                    int totalLen = p - keyStart;
                    if (maxKeyLength >= 0 && totalLen > maxKeyLength) return -1;
                    dup.lastKeyHash = mix64(h ^ tailWord ^ ((long) totalLen << 56))
                            | 0x8000000000000000L;
                    return p + 1;
                }
                if (b == '\\') return -1;
                tailWord |= (b & 0xFFL) << shift;
                shift += 8;
                p++;
            }
            return -1;
        }
        long packed = 0L;
        int shift = 0;
        while (p < end) {
            byte b = d[p];
            if (b == '"') {
                int len = p - keyStart;
                if (maxKeyLength >= 0 && len > maxKeyLength) return -1;
                dup.lastKeyHash = ((long) (len + 1) << 56) | packed;
                return p + 1;
            }
            if (b == '\\') return -1;
            packed |= (b & 0xFFL) << shift;
            shift += 8;
            p++;
        }
        return -1;
    }

    private static int validateValueReject(byte[] d, int p, int end, int level, int maxDepth,
            JsonStringValidateKernel kernel, ParseOptions options, DupScratch dup) {
        if (p >= end) return -1;
        byte b = d[p];
        switch (b) {
            case '{': return validateObjectReject(d, p, end, level + 1, maxDepth, kernel, options, dup);
            case '[': return validateArrayReject(d, p, end, level + 1, maxDepth, kernel, options, dup);
            case '"': return validateString(d, p, end, kernel, options.maxStringLength());
            case 't': return p + 4 <= end && SwarUtil.loadInt(d, p) == SwarUtil.TRUE_INT ? p + 4 : -1;
            case 'f': return p + 5 <= end && SwarUtil.loadInt(d, p + 1) == SwarUtil.ALSE_INT ? p + 5 : -1;
            case 'n': return p + 4 <= end && SwarUtil.loadInt(d, p) == SwarUtil.NULL_INT ? p + 4 : -1;
            default:
                return (b == '-' || (b >= '0' && b <= '9'))
                        ? validateNumber(d, p, end, options.maxNumberLength(), options.maxNumberScale()) : -1;
        }
    }

    private static int validateObjectReject(byte[] d, int p, int end, int level, int maxDepth,
            JsonStringValidateKernel kernel, ParseOptions options, DupScratch dup) {
        if (level > maxDepth) return -1;
        p = skipWs(d, p + 1, end);
        if (p >= end) return -1;
        if (d[p] == '}') return p + 1;

        if (dup.prevHashes != null && level < DUP_TABLE_DEPTHS) {
            long[] prev = dup.prevHashes[level];
            if (prev != null) {
                return validateObjectRejectWithPrev(d, p, end, level, maxDepth, kernel,
                        options, dup, prev, dup.prevHashLens[level]);
            }
        }

        int base = dup.top;
        long h0 = 0L, h1 = 0L, h2 = 0L;
        long[] table = null;
        long[] order = null;
        int count = 0;
        int maxKeyLength = options.maxKeyLength();

        while (true) {
            if (p >= end || d[p] != '"') return -1;
            p = scanUnescapedKeyHash(d, p, end, dup, maxKeyLength);
            if (p < 0) return -1;
            long h = dup.lastKeyHash;
            if (count == 0) {
                h0 = h;
            } else if (count == 1) {
                if (h == h0) return -1;
                h1 = h;
            } else if (count == 2) {
                if (h == h0 || h == h1) return -1;
                h2 = h;
            } else if (table == null) {
                if (count == 3) {
                    if (h == h0 || h == h1 || h == h2) return -1;
                    dup.pushFour(base, h0, h1, h2, h);
                } else if (count < DUP_LINEAR_MAX) {
                    if (!dup.addLinear(base, count, h)) return -1;
                } else {
                    order = dup.checkoutOrder(level, count + 1);
                    if (order != null) {
                        System.arraycopy(dup.hashStack, base, order, 0, count);
                        order[count] = h;
                    }
                    table = dup.promoteTable(level, base, count, h);
                    if (table == null) return -1;
                }
            } else {
                if ((count + 1) * 2 > table.length) {
                    table = dup.growTable(table);
                }
                if (!insertTable(table, h)) return -1;
                if (order != null) {
                    if (count < DUP_SCHEMA_MAX_KEYS) {
                        if (count == order.length) {
                            order = java.util.Arrays.copyOf(order,
                                    Math.min(order.length << 1, DUP_SCHEMA_MAX_KEYS));
                        }
                        order[count] = h;
                    } else {
                        order = null;
                    }
                }
            }
            count++;

            p = skipWs(d, p, end);
            if (p >= end || d[p] != ':') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end) return -1;
            p = validateValueReject(d, p, end, level, maxDepth, kernel, options, dup);
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end) return -1;
            byte sep = d[p];
            if (sep == '}') {
                if (table != null) {
                    if (order != null) {
                        dup.savePrevHashes(level, order, count);
                    }
                    dup.returnTable(level, table);
                } else if (count >= 4) {
                    dup.top = base;
                }
                return p + 1;
            }
            if (sep != ',') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end) return -1;
        }
    }

    /**
     * Speculative fast path for consecutive homogeneous wide objects at the
     * same depth: as long as each key hash matches the previous wide object's
     * proven-unique sequence {@code prev[0..prevLen-1]}, keys are guaranteed
     * distinct with one long comparison per key and zero hash-table work.
     */
    private static int validateObjectRejectWithPrev(byte[] d, int p, int end, int level,
            int maxDepth, JsonStringValidateKernel kernel, ParseOptions options,
            DupScratch dup, long[] prev, int prevLen) {
        int count = 0;
        int maxKeyLength = options.maxKeyLength();
        while (true) {
            if (p >= end || d[p] != '"') return -1;
            p = scanUnescapedKeyHash(d, p, end, dup, maxKeyLength);
            if (p < 0) return -1;
            long h = dup.lastKeyHash;
            if (count >= prevLen || h != prev[count]) {
                return validateObjectRejectMismatch(d, p, end, level, maxDepth, kernel,
                        options, dup, prev, count, h);
            }
            count++;

            p = skipWs(d, p, end);
            if (p >= end || d[p] != ':') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end) return -1;
            p = validateValueReject(d, p, end, level, maxDepth, kernel, options, dup);
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end) return -1;
            byte sep = d[p];
            if (sep == '}') return p + 1;
            if (sep != ',') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end) return -1;
        }
    }

    /** Resume object validation after key {@code count} diverged from {@code prev[0..count-1]}. */
    private static int validateObjectRejectMismatch(byte[] d, int p, int end, int level,
            int maxDepth, JsonStringValidateKernel kernel, ParseOptions options,
            DupScratch dup, long[] prev, int count, long h) {
        int base = dup.top;
        long h0 = 0L, h1 = 0L, h2 = 0L;
        long[] table = null;
        long[] order = null;
        int maxKeyLength = options.maxKeyLength();

        if (count == 0) {
            h0 = h;
        } else if (count == 1) {
            h0 = prev[0];
            if (h == h0) return -1;
            h1 = h;
        } else if (count == 2) {
            h0 = prev[0];
            h1 = prev[1];
            if (h == h0 || h == h1) return -1;
            h2 = h;
        } else if (count == 3) {
            h0 = prev[0];
            h1 = prev[1];
            h2 = prev[2];
            if (h == h0 || h == h1 || h == h2) return -1;
            dup.pushFour(base, h0, h1, h2, h);
        } else if (count < DUP_LINEAR_MAX) {
            dup.copyPrefixToStack(base, prev, count);
            if (!dup.addLinear(base, count, h)) return -1;
        } else {
            order = dup.checkoutOrder(level, count + 1);
            if (order != null) {
                System.arraycopy(prev, 0, order, 0, count);
                order[count] = h;
            }
            table = dup.promoteTableFromPrev(level, prev, count, h);
            if (table == null) return -1;
        }
        count++;

        while (true) {
            p = skipWs(d, p, end);
            if (p >= end || d[p] != ':') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end) return -1;
            p = validateValueReject(d, p, end, level, maxDepth, kernel, options, dup);
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end) return -1;
            byte sep = d[p];
            if (sep == '}') {
                if (table != null) {
                    if (order != null) {
                        dup.savePrevHashes(level, order, count);
                    }
                    dup.returnTable(level, table);
                } else if (count >= 4) {
                    dup.top = base;
                }
                return p + 1;
            }
            if (sep != ',') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end || d[p] != '"') return -1;
            p = scanUnescapedKeyHash(d, p, end, dup, maxKeyLength);
            if (p < 0) return -1;
            h = dup.lastKeyHash;
            if (count == 1) {
                if (h == h0) return -1;
                h1 = h;
            } else if (count == 2) {
                if (h == h0 || h == h1) return -1;
                h2 = h;
            } else if (table == null) {
                if (count == 3) {
                    if (h == h0 || h == h1 || h == h2) return -1;
                    dup.pushFour(base, h0, h1, h2, h);
                } else if (count < DUP_LINEAR_MAX) {
                    if (!dup.addLinear(base, count, h)) return -1;
                } else {
                    order = dup.checkoutOrder(level, count + 1);
                    if (order != null) {
                        System.arraycopy(dup.hashStack, base, order, 0, count);
                        order[count] = h;
                    }
                    table = dup.promoteTable(level, base, count, h);
                    if (table == null) return -1;
                }
            } else {
                if ((count + 1) * 2 > table.length) {
                    table = dup.growTable(table);
                }
                if (!insertTable(table, h)) return -1;
                if (order != null) {
                    if (count < DUP_SCHEMA_MAX_KEYS) {
                        if (count == order.length) {
                            order = java.util.Arrays.copyOf(order,
                                    Math.min(order.length << 1, DUP_SCHEMA_MAX_KEYS));
                        }
                        order[count] = h;
                    } else {
                        order = null;
                    }
                }
            }
            count++;
        }
    }

    private static int validateArrayReject(byte[] d, int p, int end, int level, int maxDepth,
            JsonStringValidateKernel kernel, ParseOptions options, DupScratch dup) {
        if (level > maxDepth) return -1;
        p = skipWs(d, p + 1, end);
        if (p >= end) return -1;
        if (d[p] == ']') return p + 1;
        while (true) {
            p = validateValueReject(d, p, end, level, maxDepth, kernel, options, dup);
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end) return -1;
            byte sep = d[p];
            if (sep == ']') return p + 1;
            if (sep != ',') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end || d[p] == ']') return -1;
        }
    }

    private static int validateValueWithTrieReject(byte[] d, int p, int end, int level, int maxDepth,
            JsonStringValidateKernel kernel, ParseOptions options,
            StrictExtractPlan.TrieNode node, int[] matchedStarts, DupScratch dup) {
        if (p >= end) return -1;
        if (node.captureSlot >= 0 && matchedStarts[node.captureSlot] < 0) {
            matchedStarts[node.captureSlot] = p;
        }
        int kind = node.kind;
        if (kind == StrictExtractPlan.TrieNode.KIND_LEAF) {
            return validateValueReject(d, p, end, level, maxDepth, kernel, options, dup);
        }
        byte b = d[p];
        if (kind == StrictExtractPlan.TrieNode.KIND_OBJECT) {
            if (b == '{') {
                return validateObjectWithTrieReject(d, p, end, level + 1, maxDepth, kernel,
                        options, node, matchedStarts, dup);
            }
            if (b == 'n') {
                return p + 4 <= end && SwarUtil.loadInt(d, p) == SwarUtil.NULL_INT ? p + 4 : -1;
            }
            return -1;
        }
        // KIND_ARRAY
        if (b == '[') {
            return validateArrayWithTrieReject(d, p, end, level + 1, maxDepth, kernel,
                    options, node, matchedStarts, dup);
        }
        if (b == 'n') {
            return p + 4 <= end && SwarUtil.loadInt(d, p) == SwarUtil.NULL_INT ? p + 4 : -1;
        }
        return -1;
    }

    private static int validateObjectWithTrieReject(byte[] d, int p, int end, int level, int maxDepth,
            JsonStringValidateKernel kernel, ParseOptions options,
            StrictExtractPlan.TrieNode node, int[] matchedStarts, DupScratch dup) {
        if (level > maxDepth) return -1;
        p = skipWs(d, p + 1, end);
        if (p >= end) return -1;
        if (d[p] == '}') return p + 1;

        byte[][] keys = node.keys;
        StrictExtractPlan.TrieNode[] children = node.children;
        long lenMask = node.lenMask;
        boolean hasLongKey = node.hasLongKey;
        int remaining = keys.length;
        long matchedMask = 0L;
        int maxKeyLength = options.maxKeyLength();

        int base = dup.top;
        long h0 = 0L, h1 = 0L, h2 = 0L;
        long[] table = null;
        int count = 0;

        while (true) {
            if (p >= end || d[p] != '"') return -1;
            int keyStart = p + 1;
            int afterKey = scanUnescapedKeyHash(d, p, end, dup, maxKeyLength);
            if (afterKey < 0) return -1;
            int keyLen = (afterKey - 1) - keyStart;
            long h = dup.lastKeyHash;

            if (count == 0) {
                h0 = h;
            } else if (count == 1) {
                if (h == h0) return -1;
                h1 = h;
            } else if (count == 2) {
                if (h == h0 || h == h1) return -1;
                h2 = h;
            } else if (table == null) {
                if (count == 3) {
                    if (h == h0 || h == h1 || h == h2) return -1;
                    dup.pushFour(base, h0, h1, h2, h);
                } else if (count < DUP_LINEAR_MAX) {
                    if (!dup.addLinear(base, count, h)) return -1;
                } else {
                    table = dup.promoteTable(level, base, count, h);
                    if (table == null) return -1;
                }
            } else {
                if ((count + 1) * 2 > table.length) {
                    table = dup.growTable(table);
                }
                if (!insertTable(table, h)) return -1;
            }
            count++;

            p = skipWs(d, afterKey, end);
            if (p >= end || d[p] != ':') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end) return -1;

            StrictExtractPlan.TrieNode child = null;
            if (remaining > 0
                    && (keyLen < 64 ? ((lenMask & (1L << keyLen)) != 0L) : hasLongKey)) {
                for (int i = 0; i < keys.length; i++) {
                    long bit = 1L << i;
                    if ((matchedMask & bit) != 0L) continue;
                    byte[] expected = keys[i];
                    if (expected.length == keyLen
                            && java.util.Arrays.equals(d, keyStart, keyStart + keyLen,
                                    expected, 0, keyLen)) {
                        matchedMask |= bit;
                        remaining--;
                        child = children[i];
                        break;
                    }
                }
            }

            if (child != null) {
                p = validateValueWithTrieReject(d, p, end, level, maxDepth, kernel,
                        options, child, matchedStarts, dup);
            } else {
                p = validateValueReject(d, p, end, level, maxDepth, kernel, options, dup);
            }
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end) return -1;
            byte sep = d[p];
            if (sep == '}') {
                if (table != null) {
                    dup.returnTable(level, table);
                } else if (count >= 4) {
                    dup.top = base;
                }
                return p + 1;
            }
            if (sep != ',') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end) return -1;
        }
    }

    private static int validateArrayWithTrieReject(byte[] d, int p, int end, int level, int maxDepth,
            JsonStringValidateKernel kernel, ParseOptions options,
            StrictExtractPlan.TrieNode node, int[] matchedStarts, DupScratch dup) {
        if (level > maxDepth) return -1;
        p = skipWs(d, p + 1, end);
        if (p >= end) return -1;
        if (d[p] == ']') return p + 1;

        int[] indices = node.indices;
        StrictExtractPlan.TrieNode[] children = node.children;
        int nextIdx = 0;
        int nextTarget = indices[0];
        int elemIdx = 0;

        while (true) {
            if (elemIdx == nextTarget) {
                p = validateValueWithTrieReject(d, p, end, level, maxDepth, kernel,
                        options, children[nextIdx], matchedStarts, dup);
                nextIdx++;
                nextTarget = nextIdx < indices.length ? indices[nextIdx] : -1;
            } else {
                p = validateValueReject(d, p, end, level, maxDepth, kernel, options, dup);
            }
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end) return -1;
            byte sep = d[p];
            if (sep == ']') return p + 1;
            if (sep != ',') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end || d[p] == ']') return -1;
            elemIdx++;
            if (nextTarget < 0) {
                return validateArrayTailReject(d, p, end, level, maxDepth, kernel, options, dup);
            }
        }
    }

    private static int validateArrayTailReject(byte[] d, int p, int end, int level, int maxDepth,
            JsonStringValidateKernel kernel, ParseOptions options, DupScratch dup) {
        while (true) {
            p = validateValueReject(d, p, end, level, maxDepth, kernel, options, dup);
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end) return -1;
            byte sep = d[p];
            if (sep == ']') return p + 1;
            if (sep != ',') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end || d[p] == ']') return -1;
        }
    }

    /** Validate one value dispatched at nesting {@code level}; containers enter at {@code level + 1}. */
    private static int validateValue(byte[] d, int p, int end, int level, int maxDepth,
            JsonStringValidateKernel kernel, ParseOptions options) {
        if (p >= end) return -1;
        byte b = d[p];
        switch (b) {
            case '{': return validateObject(d, p, end, level + 1, maxDepth, kernel, options);
            case '[': return validateArray(d, p, end, level + 1, maxDepth, kernel, options);
            case '"': return validateString(d, p, end, kernel, options.maxStringLength());
            case 't': return p + 4 <= end && SwarUtil.loadInt(d, p) == SwarUtil.TRUE_INT ? p + 4 : -1;
            case 'f': return p + 5 <= end && SwarUtil.loadInt(d, p + 1) == SwarUtil.ALSE_INT ? p + 5 : -1;
            case 'n': return p + 4 <= end && SwarUtil.loadInt(d, p) == SwarUtil.NULL_INT ? p + 4 : -1;
            default:
                return (b == '-' || (b >= '0' && b <= '9'))
                        ? validateNumber(d, p, end, options.maxNumberLength(), options.maxNumberScale()) : -1;
        }
    }

    private static int validateObject(byte[] d, int p, int end, int level, int maxDepth,
            JsonStringValidateKernel kernel, ParseOptions options) {
        if (level > maxDepth) return -1;
        p = skipWs(d, p + 1, end);
        if (p >= end) return -1;
        if (d[p] == '}') return p + 1;
        int maxKeyLength = options.maxKeyLength();
        while (true) {
            if (p >= end || d[p] != '"') return -1; // key expected
            p = validateString(d, p, end, kernel, maxKeyLength);
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end || d[p] != ':') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end) return -1;
            p = validateValue(d, p, end, level, maxDepth, kernel, options);
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end) return -1; // unterminated object
            byte sep = d[p];
            if (sep == '}') return p + 1;
            if (sep != ',') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end) return -1;
        }
    }

    private static int validateArray(byte[] d, int p, int end, int level, int maxDepth,
            JsonStringValidateKernel kernel, ParseOptions options) {
        if (level > maxDepth) return -1;
        p = skipWs(d, p + 1, end);
        if (p >= end) return -1; // unterminated array
        if (d[p] == ']') return p + 1;
        while (true) {
            p = validateValue(d, p, end, level, maxDepth, kernel, options);
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end) return -1; // unterminated array
            byte sep = d[p];
            if (sep == ']') return p + 1;
            if (sep != ',') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end || d[p] == ']') return -1; // trailing comma or EOF
        }
    }

    /**
     * Validate a string starting at its opening quote. Mirrors the strict
     * parser: escape sequences must be legal, paired surrogate escapes pass,
     * unpaired ones reject (conservative across policies), raw control
     * characters are accepted like the parser accepts them.
     *
     * <p>The clean (escape-free) fast path dispatches to the optional
     * jjq-vector kernel; escape-bearing strings and module-absent runs
     * take the scalar SWAR scan below, which also validates escapes.</p>
     *
     * @return the offset past the closing quote, or -1
     */
    static int validateString(byte[] d, int pos, int end, JsonStringValidateKernel kernel) {
        return validateString(d, pos, end, kernel, -1);
    }

    static int validateString(byte[] d, int pos, int end, JsonStringValidateKernel kernel, int maxLength) {
        int contentStart = pos + 1;
        int start = contentStart;
        boolean hadEscape = false;
        if (kernel != null) {
            int fast = kernel.findQuoteOrBackslash(d, start, end);
            if (fast >= 0) {
                return (maxLength >= 0 && (fast - 1) - contentStart > maxLength) ? -1 : fast;
            }
            if (fast == Integer.MIN_VALUE) return -1;
            // Resume scalar escape validation right at the first backslash (no prefix rescan).
            start = ~fast;
            hadEscape = true;
        }
        return validateStringScalarFrom(d, contentStart, start, end, maxLength, hadEscape);
    }

    private static int validateStringScalarFrom(byte[] d, int contentStart, int p, int end,
                                                int maxLength, boolean hadEscape) {
        while (p + 8 <= end) {
            long word = SwarUtil.loadLong(d, p);
            long quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
            long bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
            long hit = quoteHits | bsHits;
            if (hit != 0) {
                p += SwarUtil.getIndex(hit);
                if ((bsHits & (hit & -hit)) == 0) {
                    if (maxLength >= 0 && p - contentStart > maxLength
                            && (!hadEscape || JqValues.decodedUtf8Length(d, contentStart, p) > maxLength)) {
                        return -1;
                    }
                    return p + 1;
                }
                hadEscape = true;
                p = validateEscape(d, p + 1, end);
                if (p < 0) return -1;
                continue;
            }
            p += 8;
        }
        while (p < end) {
            byte b = d[p];
            if (b == '"') {
                if (maxLength >= 0 && p - contentStart > maxLength
                        && (!hadEscape || JqValues.decodedUtf8Length(d, contentStart, p) > maxLength)) {
                    return -1;
                }
                return p + 1;
            }
            if (b == '\\') {
                hadEscape = true;
                p = validateEscape(d, p + 1, end);
                if (p < 0) return -1;
                continue;
            }
            p++;
        }
        return -1; // unterminated string
    }

    /**
     * Validate the escape whose character is at {@code p} (the backslash is
     * at {@code p - 1}). Paired surrogate escapes consume both halves.
     *
     * @return the offset just past the escape sequence, or -1
     */
    private static int validateEscape(byte[] d, int p, int end) {
        if (p >= end) return -1; // unterminated escape
        int e = d[p] & 0xFF;
        switch (e) {
            case '"', '\\', '/', 'b', 'f', 'n', 'r', 't':
                return p + 1;
            case 'u': {
                if (p + 5 > end) return -1;
                int unit = HexNibbles.hex4(d, p + 1);
                if (unit < 0) return -1;
                if (unit >= 0xD800 && unit <= 0xDBFF) {
                    // High surrogate: a complete low-half escape must follow.
                    if (p + 11 > end
                            || d[p + 5] != '\\' || d[p + 6] != 'u') {
                        return -1;
                    }
                    int low = HexNibbles.hex4(d, p + 7);
                    if (low < 0) return -1;
                    if (low < 0xDC00 || low > 0xDFFF) return -1;
                    return p + 11;
                }
                if (unit >= 0xDC00 && unit <= 0xDFFF) return -1; // unpaired low
                return p + 5;
            }
            default:
                return -1; // invalid escape
        }
    }

    /**
     * Validate a strict JSON number starting at {@code p}: mirrors the
     * parser's strict arms (no missing digits, no leading zeros, fraction
     * and exponent need at least one digit).
     *
     * @return the offset just past the number token, or -1
     */
    static int validateNumber(byte[] d, int p, int end) {
        return validateNumber(d, p, end,
                ParseOptions.defaults().maxNumberLength(),
                ParseOptions.defaults().maxNumberScale());
    }

    static int validateNumber(byte[] d, int start, int end,
                              int maxNumberLength, int maxNumberScale) {
        int p = start;
        if (d[p] == '-') {
            p++;
            if (p >= end) return -1;
        }
        if (d[p] == '0') {
            p++;
        } else if (d[p] >= '1' && d[p] <= '9') {
            while (p < end && isDigit(d[p])) p++;
        } else {
            return -1; // no digits
        }
        if (p < end && isDigit(d[p])) return -1; // leading zero like "01"
        if (p < end && d[p] == '.') {
            p++;
            int frac = 0;
            while (p < end && isDigit(d[p])) { p++; frac++; }
            if (frac == 0) return -1;
        }
        boolean hasExponent = false;
        if (p < end && (d[p] == 'e' || d[p] == 'E')) {
            hasExponent = true;
            p++;
            if (p < end && (d[p] == '+' || d[p] == '-')) p++;
            int exp = 0;
            while (p < end && isDigit(d[p])) { p++; exp++; }
            if (exp == 0) return -1;
        }
        // Without an exponent, scale is the fraction digit count (<= token
        // length); only rescan when an exponent or a length threshold can fail.
        if (hasExponent
                || (maxNumberLength >= 0 && p - start > maxNumberLength)
                || (maxNumberScale >= 0 && p - start > maxNumberScale)) {
            if (JqValues.numberLimitViolation(d, start, p,
                    maxNumberLength, maxNumberScale) != null) {
                return -1;
            }
        }
        return p;
    }

    private static boolean isDigit(byte b) {
        return b >= '0' && b <= '9';
    }

    private static int skipWs(byte[] d, int p, int end) {
        while (p < end) {
            byte b = d[p];
            if (b != ' ' && b != '\n' && b != '\r' && b != '\t') break;
            p++;
        }
        return p;
    }
}
