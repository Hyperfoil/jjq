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

    /**
     * Validate the entire JSON slice strictly while recording the byte start
     * offsets of every value matched by {@code root} in one walk (issue #341).
     * Unmatched subtrees delegate straight to the untouched {@link #validateValue}
     * fast path. Returns {@code true} only when the whole slice is strict-valid
     * and every active trie node matched without type errors or escaped keys.
     */
    static boolean validateAndExtract(byte[] d, int offset, int length, ParseOptions options,
                                      StrictExtractPlan.TrieNode root, int[] matchedStarts) {
        int end = offset + length;
        int p = skipWs(d, offset, end);
        if (p >= end) return false; // empty: full parser binds JqNull
        if (end - p >= 3 && (d[p] & 0xFF) == 0xEF
                && (d[p + 1] & 0xFF) == 0xBB && (d[p + 2] & 0xFF) == 0xBF) {
            return false; // BOM: let the full parser apply BomPolicy
        }
        boolean rejectNul = options.nulPolicy() == ParseOptions.NulPolicy.REJECT;
        int maxDepth = options.maxDepth();
        int maxNumberLength = options.maxNumberLength();
        int maxNumberScale = options.maxNumberScale();
        if (rejectNul) {
            if (Utf8.validateNoNul(d, offset, length) != -1) return false;
        } else {
            if (Utf8.validate(d, offset, length) >= 0) return false;
        }
        JsonStringValidateKernel kernel = STRING_KERNEL;
        if (kernel != null && !kernel.isEnabled()) kernel = null;
        if (root == null) {
            p = validateValue(d, p, end, 0, maxDepth, kernel,
                    maxNumberLength, maxNumberScale);
        } else {
            p = validateValueWithTrie(d, p, end, 0, maxDepth, kernel,
                    maxNumberLength, maxNumberScale, root, matchedStarts);
        }
        if (p < 0) return false;
        p = skipWs(d, p, end);
        return p == end;
    }

    private static int validateValueWithTrie(byte[] d, int p, int end, int level, int maxDepth,
            JsonStringValidateKernel kernel, int maxNumberLength, int maxNumberScale,
            StrictExtractPlan.TrieNode node, int[] matchedStarts) {
        if (p >= end) return -1;
        if (node.captureSlot >= 0 && matchedStarts[node.captureSlot] < 0) {
            matchedStarts[node.captureSlot] = p;
        }
        int kind = node.kind;
        if (kind == StrictExtractPlan.TrieNode.KIND_LEAF) {
            return validateValue(d, p, end, level, maxDepth, kernel,
                    maxNumberLength, maxNumberScale);
        }
        byte b = d[p];
        if (kind == StrictExtractPlan.TrieNode.KIND_OBJECT) {
            if (b == '{') {
                return validateObjectWithTrie(d, p, end, level + 1, maxDepth, kernel,
                        maxNumberLength, maxNumberScale, node, matchedStarts);
            }
            if (b == 'n') {
                return p + 4 <= end && SwarUtil.loadInt(d, p) == SwarUtil.NULL_INT ? p + 4 : -1;
            }
            return -1;
        }
        // KIND_ARRAY
        if (b == '[') {
            return validateArrayWithTrie(d, p, end, level + 1, maxDepth, kernel,
                    maxNumberLength, maxNumberScale, node, matchedStarts);
        }
        if (b == 'n') {
            return p + 4 <= end && SwarUtil.loadInt(d, p) == SwarUtil.NULL_INT ? p + 4 : -1;
        }
        return -1;
    }

    private static int validateObjectWithTrie(byte[] d, int p, int end, int level, int maxDepth,
            JsonStringValidateKernel kernel, int maxNumberLength, int maxNumberScale,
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

        while (true) {
            if (p >= end || d[p] != '"') return -1;
            int keyStart = p + 1;
            int afterKey = validateUnescapedKey(d, p, end);
            if (afterKey < 0) return -1;
            int keyLen = (afterKey - 1) - keyStart;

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
                        maxNumberLength, maxNumberScale, child, matchedStarts);
            } else {
                p = validateValue(d, p, end, level, maxDepth, kernel,
                        maxNumberLength, maxNumberScale);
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
                return validateObjectTail(d, p, end, level, maxDepth, kernel,
                        maxNumberLength, maxNumberScale);
            }
        }
    }

    private static int validateObjectTail(byte[] d, int p, int end, int level, int maxDepth,
            JsonStringValidateKernel kernel, int maxNumberLength, int maxNumberScale) {
        while (true) {
            if (p >= end || d[p] != '"') return -1;
            p = validateString(d, p, end, kernel);
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end || d[p] != ':') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end) return -1;
            p = validateValue(d, p, end, level, maxDepth, kernel,
                    maxNumberLength, maxNumberScale);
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
            JsonStringValidateKernel kernel, int maxNumberLength, int maxNumberScale,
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
                        maxNumberLength, maxNumberScale, children[nextIdx], matchedStarts);
                nextIdx++;
                nextTarget = nextIdx < indices.length ? indices[nextIdx] : -1;
            } else {
                p = validateValue(d, p, end, level, maxDepth, kernel,
                        maxNumberLength, maxNumberScale);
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
                return validateArrayTail(d, p, end, level, maxDepth, kernel,
                        maxNumberLength, maxNumberScale);
            }
        }
    }

    private static int validateArrayTail(byte[] d, int p, int end, int level, int maxDepth,
            JsonStringValidateKernel kernel, int maxNumberLength, int maxNumberScale) {
        while (true) {
            p = validateValue(d, p, end, level, maxDepth, kernel,
                    maxNumberLength, maxNumberScale);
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
     *         (modulo duplicate keys, which the caller must handle by policy)
     */
    static boolean validate(byte[] d, int offset, int length, ParseOptions options) {
        int end = offset + length;
        int p = skipWs(d, offset, end);
        if (p >= end) return false; // empty: full parser binds JqNull
        if (end - p >= 3 && (d[p] & 0xFF) == 0xEF
                && (d[p + 1] & 0xFF) == 0xBB && (d[p + 2] & 0xFF) == 0xBF) {
            return false; // BOM: let the full parser apply BomPolicy
        }
        boolean rejectNul = options.nulPolicy() == ParseOptions.NulPolicy.REJECT;
        int maxDepth = options.maxDepth();
        int maxNumberLength = options.maxNumberLength();
        int maxNumberScale = options.maxNumberScale();
        // Whole-document kernel FIRST: for compact input it proves UTF-8
        // validity and grammar in ONE pass over the bytes (fast-path
        // blocks are pure ASCII; the general path validates any string
        // containing high bytes), so pure-ASCII documents never pay the
        // UTF-8 pre-pass below. Declines (pretty-printed, escape-bearing
        // heads, module absent) fall through to the pre-pass and the
        // walk — the exact pre-kernel behavior.
        JsonStrictValidateKernel strict = STRICT_KERNEL;
        if (strict != null && strict.isEnabled()
                && strict.validate(d, p, end, maxDepth,
                        maxNumberLength, maxNumberScale)) {
            // The kernel treats raw NULs inside strings as grammar-legal
            // ASCII; mirror the parser's upfront check under REJECT via
            // SWAR. Running it only after kernel acceptance avoids a wasted
            // full-document scan whenever the kernel declines upfront.
            return !rejectNul || SwarUtil.findZeroByte(d, offset, end) < 0;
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
        p = validateValue(d, p, end, 0, maxDepth, kernel,
                maxNumberLength, maxNumberScale);
        if (p < 0) return false;
        p = skipWs(d, p, end);
        return p == end;
    }

    /** Validate one value dispatched at nesting {@code level}; containers enter at {@code level + 1}. */
    private static int validateValue(byte[] d, int p, int end, int level, int maxDepth,
            JsonStringValidateKernel kernel,
            int maxNumberLength, int maxNumberScale) {
        if (p >= end) return -1;
        byte b = d[p];
        switch (b) {
            case '{': return validateObject(d, p, end, level + 1, maxDepth, kernel,
                    maxNumberLength, maxNumberScale);
            case '[': return validateArray(d, p, end, level + 1, maxDepth, kernel,
                    maxNumberLength, maxNumberScale);
            case '"': return validateString(d, p, end, kernel);
            case 't': return p + 4 <= end && SwarUtil.loadInt(d, p) == SwarUtil.TRUE_INT ? p + 4 : -1;
            case 'f': return p + 5 <= end && SwarUtil.loadInt(d, p + 1) == SwarUtil.ALSE_INT ? p + 5 : -1;
            case 'n': return p + 4 <= end && SwarUtil.loadInt(d, p) == SwarUtil.NULL_INT ? p + 4 : -1;
            default:
                return (b == '-' || (b >= '0' && b <= '9'))
                        ? validateNumber(d, p, end, maxNumberLength, maxNumberScale) : -1;
        }
    }

    private static int validateObject(byte[] d, int p, int end, int level, int maxDepth,
            JsonStringValidateKernel kernel,
            int maxNumberLength, int maxNumberScale) {
        if (level > maxDepth) return -1;
        p = skipWs(d, p + 1, end);
        if (p >= end) return -1;
        if (d[p] == '}') return p + 1;
        while (true) {
            if (p >= end || d[p] != '"') return -1; // key expected
            p = validateString(d, p, end, kernel);
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end || d[p] != ':') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end) return -1;
            p = validateValue(d, p, end, level, maxDepth, kernel,
                    maxNumberLength, maxNumberScale);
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
            JsonStringValidateKernel kernel,
            int maxNumberLength, int maxNumberScale) {
        if (level > maxDepth) return -1;
        p = skipWs(d, p + 1, end);
        if (p >= end) return -1; // unterminated array
        if (d[p] == ']') return p + 1;
        while (true) {
            p = validateValue(d, p, end, level, maxDepth, kernel,
                    maxNumberLength, maxNumberScale);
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
        if (kernel != null) {
            int fast = kernel.findCleanStringEnd(d, pos, end);
            // DECLINED (-2): escapes present — revalidate scalar. Any
            // other result is definitive: the closing quote was found
            // with no backslash before it, or the range ended clean.
            if (fast != JsonStringValidateKernel.DECLINED) return fast;
        }
        return validateStringScalar(d, pos, end);
    }

    private static int validateStringScalar(byte[] d, int pos, int end) {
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
