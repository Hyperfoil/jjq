package io.hyperfoil.tools.jjq.value;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static io.hyperfoil.tools.jjq.value.JqDocument.*;

/**
 * Pure-scalar SWAR JSON parser producing a {@link JqDocument} primitive
 * {@code long[]} tape without per-node Java object allocation.
 *
 * <p>Uses the same SWAR quote/backslash scanning as {@link JqValues}, keeps
 * {@code p}/{@code ti}/{@code tape} in locals inside container loops, sizes
 * the tape with rate-predicted growth on overflow, and validates strict
 * grammar and duplicate-key policies directly over raw byte slices without
 * constructing intermediate {@code String} or {@code JqValue} instances.</p>
 */
final class TapeParser {

    private static final int DUP_LINEAR_MAX = 32;

    /**
     * Optional accelerated SIMD tape parser (jjq-vector, issue #218 Phase 3),
     * discovered once. Null when the module is absent — scalar parsing below
     * runs unchanged, keeping jjq-core dependency-free.
     */
    private static final JsonTapeParseKernel TAPE_KERNEL = loadTapeKernel();

    private static JsonTapeParseKernel loadTapeKernel() {
        try {
            var it = java.util.ServiceLoader.load(JsonTapeParseKernel.class).iterator();
            return it.hasNext() ? it.next() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private TapeParser() {}

    static JqDocument parseLenient(byte[] d, int offset, int length) {
        JsonTapeParseKernel kernel = TAPE_KERNEL;
        if (kernel != null && kernel.isEnabled()) {
            JqDocument fast = tryVectorParse(kernel, d, offset, length, false, false, JqValues.MAX_PARSE_DEPTH,
                    ParseOptions.BomPolicy.STRIP, -1, -1, -1, -1);
            if (fast != null) return fast;
        }
        return new Builder(d, offset, length, false, JqValues.MAX_PARSE_DEPTH,
                ParseOptions.BomPolicy.STRIP, ParseOptions.DuplicatePolicy.TRUST_UNIQUE, false,
                -1, -1, -1, -1, false)
                .parse();
    }

    /**
     * Best-effort SIMD strict tape parse for lenient identity byte passthrough
     * (never throws; returns {@code null} on decline or non-strict input so the
     * caller falls back cleanly to {@code JqValues.parse}).
     */
    static JqDocument tryParseStrictFast(byte[] d, int offset, int length) {
        JsonTapeParseKernel kernel = TAPE_KERNEL;
        if (kernel == null || !kernel.isEnabled()) return null;
        return tryVectorParse(kernel, d, offset, length, false, false, JqValues.MAX_PARSE_DEPTH,
                ParseOptions.BomPolicy.STRIP, -1, -1, -1, -1);
    }

    static JqDocument parseStrict(byte[] d, int offset, int length, ParseOptions options) {
        // Under TRUST_UNIQUE or REJECT, try the single-pass SIMD kernel BEFORE
        // Utf8.validate: a non-null kernel result proves strict grammar AND UTF-8
        // validity in one pass. Under REJECT, TapeUniqueVerifier then checks
        // object key uniqueness directly on the clean-ASCII tape (using an O(1)
        // flat-object schema match fast path); any duplicate falls through to
        // the scalar Builder for the exact positioned error.
        ParseOptions.DuplicatePolicy dupPolicy = options.duplicatePolicy();
        if (dupPolicy == ParseOptions.DuplicatePolicy.TRUST_UNIQUE
                || dupPolicy == ParseOptions.DuplicatePolicy.REJECT) {
            JsonTapeParseKernel kernel = TAPE_KERNEL;
            if (kernel != null && kernel.isEnabled()) {
                // VectorTapeParseKernel rejects all control bytes (< 0x20, including 0x00)
                // everywhere inside strings and only skips JSON whitespace outside strings,
                // so a non-null result already proves NulPolicy.REJECT without an upfront scan.
                boolean loneReplace = options.loneSurrogatePolicy() == ParseOptions.LoneSurrogatePolicy.REPLACE;
                JqDocument fast = tryVectorParse(kernel, d, offset, length, true, loneReplace,
                        options.maxDepth(), options.bomPolicy(),
                        options.maxNumberLength(), options.maxNumberScale(),
                        options.maxStringLength(), options.maxKeyLength());
                if (fast != null) {
                    if (dupPolicy == ParseOptions.DuplicatePolicy.TRUST_UNIQUE
                            || new TapeUniqueVerifier(d, offset + length, fast.tape, loneReplace).verify(0, 0)) {
                        return fast;
                    }
                }
            }
        }
        boolean provenPrintableAscii =
                JqValues.validateStrictInputCheckPrintable(d, offset, length, options);
        return new Builder(d, offset, length, true, options.maxDepth(),
                options.bomPolicy(), options.duplicatePolicy(),
                options.loneSurrogatePolicy() == ParseOptions.LoneSurrogatePolicy.REPLACE,
                options.maxNumberLength(), options.maxNumberScale(),
                options.maxStringLength(), options.maxKeyLength(), provenPrintableAscii)
                .parse();
    }

    /**
     * Strict tape parse for UTF-8 bytes already proven valid UTF-8 and compliant
     * with {@link ParseOptions.NulPolicy} (from {@link JqValues#parseDocumentStrict(String, ParseOptions)}),
     * skipping the redundant upfront UTF-8 validation pass.
     */
    static JqDocument parseStrictValidated(byte[] d, ParseOptions options, boolean provenPrintableAscii) {
        ParseOptions.DuplicatePolicy dupPolicy = options.duplicatePolicy();
        if (dupPolicy == ParseOptions.DuplicatePolicy.TRUST_UNIQUE
                || dupPolicy == ParseOptions.DuplicatePolicy.REJECT) {
            JsonTapeParseKernel kernel = TAPE_KERNEL;
            if (kernel != null && kernel.isEnabled()) {
                boolean loneReplace = options.loneSurrogatePolicy() == ParseOptions.LoneSurrogatePolicy.REPLACE;
                JqDocument fast = tryVectorParse(kernel, d, 0, d.length, true, loneReplace,
                        options.maxDepth(), options.bomPolicy(),
                        options.maxNumberLength(), options.maxNumberScale(),
                        options.maxStringLength(), options.maxKeyLength());
                if (fast != null) {
                    if (dupPolicy == ParseOptions.DuplicatePolicy.TRUST_UNIQUE
                            || new TapeUniqueVerifier(d, d.length, fast.tape, loneReplace).verify(0, 0)) {
                        return fast;
                    }
                }
            }
        }
        return new Builder(d, 0, d.length, true, options.maxDepth(),
                options.bomPolicy(), options.duplicatePolicy(),
                options.loneSurrogatePolicy() == ParseOptions.LoneSurrogatePolicy.REPLACE,
                options.maxNumberLength(), options.maxNumberScale(),
                options.maxStringLength(), options.maxKeyLength(), provenPrintableAscii)
                .parse();
    }

    private static JqDocument tryVectorParse(JsonTapeParseKernel kernel, byte[] d,
                                             int offset, int length, boolean strict, boolean loneReplace,
                                             int maxDepth, ParseOptions.BomPolicy bomPolicy,
                                             int maxNumberLength, int maxNumberScale,
                                             int maxStringLength, int maxKeyLength) {
        int end = offset + length;
        int p = skipWs(d, offset, end);
        if (p >= end) return null; // empty -> scalar
        if (end - p >= 3 && (d[p] & 0xFF) == 0xEF
                && (d[p + 1] & 0xFF) == 0xBB && (d[p + 2] & 0xFF) == 0xBF) {
            if (strict && bomPolicy == ParseOptions.BomPolicy.REJECT) return null;
            p = skipWs(d, p + 3, end);
            if (p >= end) return null;
        }
        JsonTapeParseKernel.Result res = kernel.parse(d, p, end, maxDepth,
                maxNumberLength, maxNumberScale, maxStringLength, maxKeyLength);
        if (res == null) return null;
        return new JqDocument(d, offset, length, res.tape(), res.size(), loneReplace, strict,
                p, res.valueEnd(), res.compactLayout(), res.dirtyTokens(), res.dirtyCount(),
                KEYS_CLEAN, res.allCanonical());
    }

    private static int skipWs(byte[] d, int p, int end) {
        while (p < end) {
            byte b = d[p];
            if (b != ' ' && b != '\n' && b != '\r' && b != '\t') break;
            p++;
        }
        return p;
    }

    /**
     * SWAR clean-string scan starting after opening quote. Returns closing
     * quote offset (>= 0), {@code ~backslashPos} (< 0, != MIN_VALUE) when an
     * escape is encountered, or {@link Integer#MIN_VALUE} on EOF.
     */
    private static int scanCleanString(byte[] d, int start, int end) {
        int p = start;
        while (p + 8 <= end) {
            long word = SwarUtil.loadLong(d, p);
            long quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
            long bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
            long hit = quoteHits | bsHits;
            if (hit != 0) {
                p += SwarUtil.getIndex(hit);
                return (bsHits & (hit & -hit)) == 0 ? p : ~p;
            }
            p += 8;
        }
        while (p < end) {
            byte b = d[p];
            if (b == '"') return p;
            if (b == '\\') return ~p;
            p++;
        }
        return Integer.MIN_VALUE;
    }

    /**
     * Single-pass SWAR clean-key scanner for non-compact documents (issue #332):
     * fuses printable-ASCII ({@code 0x20..0x7F}) checking with {@code '"'} and
     * {@code '\\'} detection using only the same 3 64-bit constants as
     * {@link #scanCleanString} ({@code 0x22..}, {@code 0x5C..}, {@code 0x7F..})
     * plus constant-free shifts {@code ~word & ((word << 1) | (word << 2))}.
     * Returns closing quote offset ({@code >= 0}) when every key byte is
     * printable ASCII without escapes, {@code ~hitPos} ({@code < 0, != MIN_VALUE})
     * on the first escape, control byte, or non-ASCII byte, or
     * {@link Integer#MIN_VALUE} on EOF.
     */
    private static int scanCleanKey(byte[] d, int start, int end) {
        int p = start;
        while (p + 8 <= end) {
            long word = SwarUtil.loadLong(d, p);
            long inQ = word ^ SwarUtil.QUOTE_PATTERN;
            long qOk = ((inQ & 0x7F7F_7F7F_7F7F_7F7FL) + 0x7F7F_7F7F_7F7F_7F7FL) | inQ;
            long inB = word ^ SwarUtil.BACKSLASH_PATTERN;
            long bOk = ((inB & 0x7F7F_7F7F_7F7F_7F7FL) + 0x7F7F_7F7F_7F7F_7F7FL) | inB;
            long aOk = ~word & ((word << 1) | (word << 2));
            long hit = ~((qOk & bOk & aOk) | 0x7F7F_7F7F_7F7F_7F7FL);
            if (hit != 0) {
                p += SwarUtil.getIndex(hit);
                return (qOk & (hit & -hit)) == 0 ? p : ~p;
            }
            p += 8;
        }
        while (p < end) {
            byte b = d[p];
            if (b == '"') return p;
            if (b == '\\' || b < 0x20) return ~p;
            p++;
        }
        return Integer.MIN_VALUE;
    }

    /**
     * Loop-free SWAR fast path for RFC 8259 number scanning shared by lenient
     * and strict modes (issue #376). Handles 1..16 integer digits, optional
     * 1..15 fraction digits, and optional 1..3 exponent digits (max token
     * length 38 bytes, max absolute scale 1014) with zero loops (eliminating
     * C2 strip-mining, register spills, and variable-length exit-branch
     * mispredictions) and extracts the terminating delimiter and last fraction
     * digit directly from the loaded 8-byte word.
     *
     * <p>Returns:
     * <ul>
     *   <li>{@code >= 0}: canonical number ending at {@code res}</li>
     *   <li>{@code < 0, != Integer.MIN_VALUE}: valid non-canonical number ending
     *       at {@code ~res} (caller marks dirty if {@code compactLayout})</li>
     *   <li>{@code Integer.MIN_VALUE}: fallback to slow scalar scanner
     *       (near EOF, &gt; 16 digits, &gt; 3 exponent digits, NaN/Infinity,
     *       leading-zero integer, or invalid syntax)</li>
     * </ul>
     */
    private static int scanNumberFast(byte[] d, int start, int end) {
        int p = start;
        if (p + 9 > end) return Integer.MIN_VALUE;
        byte b = d[p];
        if (b == '-') {
            p++;
            if (p + 9 > end) return Integer.MIN_VALUE;
            b = d[p];
        }
        int intStart = p;
        byte next;
        if (b == '0') {
            p++;
            next = d[p];
        } else if (Integer.compareUnsigned(b - '1', 8) <= 0) {
            p++;
            long w = SwarUtil.loadLong(d, p);
            long nonDigit = SwarUtil.nonDigitMask(w);
            if (nonDigit != 0) {
                int shift = Long.numberOfTrailingZeros(nonDigit) & ~7;
                p += shift >>> 3;
                next = (byte) (w >>> shift);
            } else {
                p += 8;
                if (p + 8 > end) return Integer.MIN_VALUE;
                w = SwarUtil.loadLong(d, p);
                nonDigit = SwarUtil.nonDigitMask(w);
                if (nonDigit == 0) return Integer.MIN_VALUE;
                int shift = Long.numberOfTrailingZeros(nonDigit) & ~7;
                p += shift >>> 3;
                next = (byte) (w >>> shift);
            }
        } else {
            return Integer.MIN_VALUE;
        }
        int intDigits = p - intStart;
        if (next == ',' || next == '}' || next == ']') {
            return p; // intDigits <= 16 <= 21, always canonical
        }
        if (next == '.') {
            int fracStart = p + 1;
            if (fracStart + 8 > end) return Integer.MIN_VALUE;
            long w = SwarUtil.loadLong(d, fracStart);
            long nonDigit = SwarUtil.nonDigitMask(w);
            int fracDigits;
            byte lastFrac;
            if (nonDigit != 0) {
                int shift = Long.numberOfTrailingZeros(nonDigit) & ~7;
                fracDigits = shift >>> 3;
                if (fracDigits == 0) return Integer.MIN_VALUE;
                p = fracStart + fracDigits;
                next = (byte) (w >>> shift);
                lastFrac = (byte) (w >>> (shift - 8));
            } else {
                int p2 = fracStart + 8;
                if (p2 + 8 > end) return Integer.MIN_VALUE;
                long w2 = SwarUtil.loadLong(d, p2);
                nonDigit = SwarUtil.nonDigitMask(w2);
                if (nonDigit == 0) return Integer.MIN_VALUE;
                int shift = Long.numberOfTrailingZeros(nonDigit) & ~7;
                int adv2 = shift >>> 3;
                fracDigits = 8 + adv2;
                p = p2 + adv2;
                next = (byte) (w2 >>> shift);
                lastFrac = adv2 == 0 ? (byte) (w >>> 56) : (byte) (w2 >>> (shift - 8));
            }
            if (next == ',' || next == '}' || next == ']' || next <= ' ') {
                // fracDigits <= 15 <= 20, so the non-canonical check reduces to:
                if (lastFrac == '0' || (intDigits > 7 && intDigits + fracDigits <= 15)) {
                    return ~p;
                }
                return p;
            }
            if (next == 'e' || next == 'E') {
                return scanExponentFast(d, p + 1, end);
            }
            return Integer.MIN_VALUE;
        }
        if (next <= ' ') {
            return p; // intDigits <= 16 <= 21, always canonical
        }
        if (next == 'e' || next == 'E') {
            return scanExponentFast(d, p + 1, end);
        }
        return Integer.MIN_VALUE;
    }

    private static int scanExponentFast(byte[] d, int ep, int end) {
        if (ep + 9 > end) return Integer.MIN_VALUE;
        byte sign = d[ep];
        if (sign == '+' || sign == '-') {
            ep++;
        }
        long w = SwarUtil.loadLong(d, ep);
        long nonDigit = SwarUtil.nonDigitMask(w);
        if (nonDigit == 0) return Integer.MIN_VALUE;
        int shift = Long.numberOfTrailingZeros(nonDigit) & ~7;
        int eDigits = shift >>> 3;
        if (eDigits == 0 || eDigits > 3) return Integer.MIN_VALUE;
        byte next = (byte) (w >>> shift);
        if (next == ',' || next == '}' || next == ']' || next <= ' ') {
            return ~(ep + eDigits); // exponent numbers are always non-canonical
        }
        return Integer.MIN_VALUE;
    }

    private static int scanNumberLenient(byte[] d, int p, int end) {
        while (p < end) {
            byte c = d[p];
            if (c == ',' || c == '}' || c == ']' || c <= ' ') break;
            p++;
        }
        return p;
    }

    /** Fast seeded 64-bit word hash over a raw UTF-8 slice (zero allocation). */
    private static int hashBytes(byte[] d, int start, int len, int end) {
        long h = JqValues.DupHashSeed.SEED ^ ((long) len * 0x9E3779B97F4A7C15L);
        if (len >= 8) {
            long w0 = SwarUtil.loadLong(d, start);
            long wLast = SwarUtil.loadLong(d, start + len - 8);
            long w1 = len > 16 ? SwarUtil.loadLong(d, start + 8) : 0L;
            h ^= w0 ^ Long.rotateLeft(wLast, 17) ^ Long.rotateLeft(w1, 33);
            if (len > 24) {
                int midEnd = start + len - 8;
                for (int m = start + 16; m + 8 <= midEnd; m += 8) {
                    h = (h ^ SwarUtil.loadLong(d, m)) * 0x9E3779B97F4A7C15L;
                }
            }
        } else if (len > 0 && start + 8 <= end) {
            long w = SwarUtil.loadLong(d, start) & (-1L >>> (64 - (len << 3)));
            h ^= w;
        } else {
            long w = 0L;
            for (int i = 0; i < len; i++) {
                w |= (d[start + i] & 0xFFL) << (i << 3);
            }
            h ^= w;
        }
        h ^= h >>> 33;
        h *= 0xFF51AFD7ED558CCDL;
        h ^= h >>> 33;
        h *= 0xC4CEB9FE1A85EC53L;
        return (int) (h ^ (h >>> 33));
    }

    /**
     * Cheap 32-bit key fingerprint combining length, first 8 bytes, and rotated
     * last 8 bytes for fast rejection in linear duplicate scans (issue #376).
     * Equal byte sequences always produce identical fingerprints; any match is
     * still verified for exact equality via {@code keysEqual}.
     */
    private static int findFpIndex(int[] linearFp, int count, int fp) {
        for (int i = 0; i < count; i++) {
            if (linearFp[i] == fp) return i;
        }
        return -1;
    }

    private static boolean bytesEqualLong(byte[] d, int s1, int s2, int len) {
        if (len > 16) {
            if (SwarUtil.loadLong(d, s1 + len - 8) != SwarUtil.loadLong(d, s2 + len - 8)) {
                return false;
            }
            for (int off = 0; off < len - 8; off += 8) {
                if (SwarUtil.loadLong(d, s1 + off) != SwarUtil.loadLong(d, s2 + off)) {
                    return false;
                }
            }
            return true;
        }
        for (int i = 0; i < len; i++) {
            if (d[s1 + i] != d[s2 + i]) return false;
        }
        return true;
    }

    private static int keyFingerprint(byte[] d, int start, int len, int end) {
        if (len > 0 && start + 8 <= end) {
            long w0 = SwarUtil.loadLong(d, start);
            long v = len <= 8
                    ? (w0 & (-1L >>> (64 - (len << 3))))
                    : (w0 ^ Long.rotateLeft(SwarUtil.loadLong(d, start + len - 8), 17));
            return (int) (v ^ (v >>> 33)) ^ (len * 0x9E3779B9);
        }
        return keyFingerprintSlow(d, start, len);
    }

    private static int keyFingerprintSlow(byte[] d, int start, int len) {
        long w = 0L;
        for (int i = 0; i < len; i++) {
            w |= (d[start + i] & 0xFFL) << (i << 3);
        }
        return (int) (w ^ (w >>> 33)) ^ (len * 0x9E3779B9);
    }

    private static final class Builder {
        final byte[] d;
        final int baseOffset;
        final int sourceLength;
        final int end;
        final boolean strict;
        final int maxDepth;
        final ParseOptions.BomPolicy bomPolicy;
        final ParseOptions.DuplicatePolicy dupPolicy;
        final boolean trackDup;
        final boolean loneReplace;
        final int maxNumberLength;
        final int maxNumberScale;
        final boolean fastStrictNumber;
        final int maxStringLength;
        final int maxKeyLength;
        final int maxDirty;
        final boolean provenPrintableAscii;

        int base; // positioned-error baseline (after BOM if stripped)
        int p;
        long[] tape;
        int ti;
        boolean compactLayout = true;
        boolean allKeysClean = true;
        boolean allCanonical;
        int compactDisabledAt = -1;
        int[] dirtyTokens;
        int dirtyCount;
        // Lazy document-wide control-byte (0x00..0x1F) proof for compact strict
        // documents with repeated escaped strings (#343): 0 = unknown,
        // 1 = proven free of < 0x20 in [base, docNoControlEnd), -1 = control byte present.
        int escapedStringCount;
        int escapedBytes;
        byte docNoControl;
        int docNoControlEnd;

        // Per-depth reusable scratch for strict duplicate tracking (lazy: null when !trackDup)
        int[][] linearKeyScratch;
        int[][] linearFpScratch;
        long[][] dupTableScratch;
        // Per-depth always-replace validated unique key shapes (depth < 32):
        // prevents nested children from clobbering parent schemas AND avoids
        // longest-wins thrashing when consecutive sibling arrays differ slightly
        // in width (e.g. 131-key followed by 127-key PCP objects).
        int[][] prevExemptKeysByDepth;
        int[] prevExemptCountByDepth;

        Builder(byte[] d, int offset, int length, boolean strict, int maxDepth,
                ParseOptions.BomPolicy bomPolicy, ParseOptions.DuplicatePolicy dupPolicy,
                boolean loneReplace, int maxNumberLength, int maxNumberScale,
                int maxStringLength, int maxKeyLength,
                boolean provenPrintableAscii) {
            this.d = d;
            this.baseOffset = offset;
            this.sourceLength = length;
            this.p = offset;
            this.base = offset;
            this.end = offset + length;
            this.strict = strict;
            this.maxDepth = maxDepth;
            this.bomPolicy = bomPolicy;
            this.dupPolicy = dupPolicy;
            this.trackDup = strict && dupPolicy != ParseOptions.DuplicatePolicy.TRUST_UNIQUE;
            this.loneReplace = loneReplace;
            this.maxNumberLength = maxNumberLength;
            this.maxNumberScale = maxNumberScale;
            // scanNumberFast accepts at most 38 bytes (sign + 16 int + '.' + 15 frac + 'e' + sign + 3 exp)
            // and absolute scale at most 15 + 999 = 1014.
            this.fastStrictNumber = (maxNumberLength < 0 || maxNumberLength >= 38)
                    && (maxNumberScale < 0 || maxNumberScale >= 1014);
            this.maxStringLength = maxStringLength;
            this.maxKeyLength = maxKeyLength;
            this.maxDirty = Math.max(64, length >>> 5);
            this.provenPrintableAscii = provenPrintableAscii;
            this.allCanonical = strict && provenPrintableAscii;
            if (provenPrintableAscii) {
                this.docNoControl = 1;
            }
            this.tape = new long[Math.max(16, length >>> 4)];
            this.ti = 0;
        }

        private void disableCompact() {
            compactLayout = false;
            dirtyTokens = null;
            dirtyCount = 0;
        }

        private void disableCompact(int pos) {
            if (compactLayout) {
                compactLayout = false;
                dirtyTokens = null;
                dirtyCount = 0;
                compactDisabledAt = pos;
            }
        }

        // Callers ensure p < end && d[p] <= ' '.
        private int skipInternalWs(byte[] d, int p, int end) {
            if (d[p] == ' ' && !compactLayout && p + 1 < end && d[p + 1] > ' ') {
                return p + 1;
            }
            return skipInternalWsSlow(d, p, end);
        }

        private int skipInternalWsSlow(byte[] d, int p, int end) {
            int q = skipWs(d, p, end);
            if (q != p) disableCompact(p);
            return q;
        }

        private void markDirty(int tapeIdx, boolean isKey) {
            if (!compactLayout) return;
            int n = dirtyCount;
            if (n >= maxDirty || tapeIdx < 0 || tapeIdx > 0x3FFF_FFFF) {
                disableCompact();
                return;
            }
            int[] arr = dirtyTokens;
            if (arr == null) {
                arr = new int[16];
                dirtyTokens = arr;
            } else if (n >= arr.length) {
                arr = Arrays.copyOf(arr, Math.min(maxDirty, arr.length << 1));
                dirtyTokens = arr;
            }
            arr[n] = (tapeIdx << 1) | (isKey ? 1 : 0);
            dirtyCount = n + 1;
        }

        private long[] grow(long[] t, int curP) {
            int consumed = Math.max(1, curP - baseOffset);
            int remaining = end - curP;
            int est = remaining > 0
                    ? (int) Math.min(Integer.MAX_VALUE - 8,
                        (long) t.length + ((long) t.length * remaining) / consumed + (t.length >>> 3) + 16)
                    : t.length + (t.length >>> 2) + 16;
            int newCap = Math.max(t.length + (t.length >>> 1) + 16, est);
            long[] n = Arrays.copyOf(t, newCap);
            this.tape = n;
            return n;
        }

        private IllegalArgumentException strictError(String msg, int pos) {
            return parseError(msg, pos);
        }

        private IllegalArgumentException strictError(String msg, int pos, String expected) {
            return parseError(msg, pos, expected);
        }

        private IllegalArgumentException parseError(String msg, int pos) {
            return JsonDiagnostics.error(d, baseOffset, end, Math.min(pos, end), msg);
        }

        private IllegalArgumentException parseError(String msg, int pos, String expected) {
            return JsonDiagnostics.error(d, baseOffset, end, Math.min(pos, end), msg, expected);
        }

        private void checkStringLength(int contentStart, int contentEnd, boolean escaped) {
            int max = maxStringLength;
            if (max >= 0 && contentEnd - contentStart > max) {
                int len = escaped ? JqValues.decodedUtf8Length(d, contentStart, contentEnd)
                        : (contentEnd - contentStart);
                if (len > max) {
                    throw strictError("String length " + len + " exceeds maximum " + max,
                            contentStart - 1);
                }
            }
        }

        private void checkKeyLength(int contentStart, int contentEnd, boolean escaped) {
            int max = maxKeyLength;
            if (max >= 0 && contentEnd - contentStart > max) {
                int len = escaped ? JqValues.decodedUtf8Length(d, contentStart, contentEnd)
                        : (contentEnd - contentStart);
                if (len > max) {
                    throw strictError("Object key length " + len + " exceeds maximum " + max,
                            contentStart - 1);
                }
            }
        }

        /** Emit a range token when the caller already ensured {@code curTi + 2 <= t.length}. */
        private static int emitRangeChecked(long[] t, int curTi, int tag, int start, int len) {
            if ((len & ~MASK_29) == 0) {
                t[curTi] = packRange(tag, start, len);
                return curTi + 1;
            }
            t[curTi] = packContainer(TAG_LONG_RANGE, tag, curTi + 2);
            t[curTi + 1] = ((long) start << 32) | (len & MASK_32);
            return curTi + 2;
        }

        private int emitRange(long[] t, int curTi, int tag, int start, int len, int curP) {
            if ((len & ~MASK_29) == 0) {
                t[curTi] = packRange(tag, start, len);
                return curTi + 1;
            }
            if (curTi + 2 > t.length) t = grow(t, curP);
            t[curTi] = packContainer(TAG_LONG_RANGE, tag, curTi + 2);
            t[curTi + 1] = ((long) start << 32) | (len & MASK_32);
            return curTi + 2;
        }

        JqDocument parse() {
            final byte[] d = this.d;
            final int end = this.end;
            int p = skipWs(d, this.p, end);
            if (p >= end) {
                tape[ti++] = (long) TAG_NULL << 60;
                return new JqDocument(d, baseOffset, sourceLength, tape, ti, loneReplace, strict,
                        0, 0, false, null, 0, KEYS_CLEAN, false);
            }
            if (end - p >= 3 && (d[p] & 0xFF) == 0xEF
                    && (d[p + 1] & 0xFF) == 0xBB && (d[p + 2] & 0xFF) == 0xBF) {
                if (strict && bomPolicy == ParseOptions.BomPolicy.REJECT) {
                    throw JsonDiagnostics.error(d, baseOffset, end, p,
                            "Byte-order mark (BOM) rejected", null);
                }
                p = skipWs(d, p + 3, end);
                if (p >= end) {
                    tape[ti++] = (long) TAG_NULL << 60;
                    return new JqDocument(d, baseOffset, sourceLength, tape, ti, loneReplace, strict,
                            0, 0, false, null, 0, KEYS_CLEAN, false);
                }
            }
            int valueStart = p;
            this.p = p;
            this.base = p;
            parseValue(0);
            int valueEnd = Math.min(this.p, end);
            if (strict) {
                int tail = skipWs(d, valueEnd, end);
                if (tail < end) {
                    throw JsonDiagnostics.error(d, baseOffset, end, tail,
                            "Unexpected trailing content after JSON value", "end of input");
                }
            }
            byte cleanState;
            if (provenPrintableAscii) {
                cleanState = KEYS_CLEAN;
            } else if (compactLayout) {
                cleanState = KEYS_UNKNOWN;
            } else if (compactDisabledAt >= 0) {
                if (allKeysClean && compactDisabledAt > valueStart
                        && !JqDocument.isAllPrintableAscii(d, valueStart, compactDisabledAt)) {
                    allKeysClean = false;
                }
                cleanState = allKeysClean ? KEYS_CLEAN : KEYS_UNCLEAN;
            } else {
                cleanState = allKeysClean ? KEYS_UNKNOWN : KEYS_UNCLEAN;
            }
            return new JqDocument(d, baseOffset, sourceLength, tape, ti, loneReplace, strict,
                    valueStart, valueEnd, compactLayout, dirtyTokens, dirtyCount, cleanState, allCanonical);
        }

        private void parseValue(int depth) {
            final byte[] d = this.d;
            final int end = this.end;
            int p = this.p;
            if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
            if (p >= end) {
                if (strict) throw strictError("Unexpected end of input", p);
                disableCompact();
                if (ti >= tape.length) grow(tape, p);
                tape[ti++] = (long) TAG_NULL << 60;
                this.p = p;
                return;
            }
            byte b = d[p];
            if (b == '{') { this.p = p; parseObject(depth + 1); return; }
            if (b == '[') { this.p = p; parseArray(depth + 1); return; }
            long[] tape = this.tape;
            int ti = this.ti;
            if (ti + 2 > tape.length) tape = grow(tape, p);
            if (b == '"') {
                int start = p + 1;
                int close = scanCleanString(d, start, end);
                if (close >= 0) {
                    checkStringLength(start, close, false);
                    ti = emitRange(tape, ti, TAG_STRING_CLEAN, start, close - start, p);
                    tape = this.tape;
                    p = close + 1;
                } else if (close != Integer.MIN_VALUE) {
                    int strTapeIdx = ti;
                    int escClose = scanEscapedString(d, start, ~close, end, strTapeIdx, false);
                    checkStringLength(start, escClose, true);
                    ti = emitRange(tape, ti, TAG_STRING_ESC, start, escClose - start, p);
                    tape = this.tape;
                    p = escClose + 1;
                } else {
                    throw parseError("Unterminated string", end);
                }
            } else if (b == 't') {
                p = expectTrue(p);
                tape[ti++] = (long) TAG_TRUE << 60;
            } else if (b == 'f') {
                p = expectFalse(p);
                tape[ti++] = (long) TAG_FALSE << 60;
            } else if (b == 'n') {
                if (!strict && p + 2 < end && d[p + 1] == 'a' && d[p + 2] == 'n') {
                    markDirty(ti, false);
                    ti = emitRange(tape, ti, TAG_NUMBER, p, 3, p);
                    tape = this.tape;
                    p += 3;
                } else {
                    p = expectNull(p);
                    tape[ti++] = (long) TAG_NULL << 60;
                }
            } else if (b == '\'' && !strict) {
                throw JqValues.singleQuoteError(d, baseOffset, end, p);
            } else {
                int numRes = strict ? scanNumberStrict(p, ti) : scanNumberLenient(p, ti);
                int numTag = numRes >= 0 ? TAG_NUMBER_CANON : TAG_NUMBER;
                int numEnd = numRes >= 0 ? numRes : ~numRes;
                ti = emitRange(tape, ti, numTag, p, numEnd - p, p);
                tape = this.tape;
                p = numEnd;
            }
            this.p = p;
            this.ti = ti;
        }

        private void parseObject(int depth) {
            if (trackDup) {
                parseObjectTrackDup(depth);
            } else {
                parseObjectNoDup(depth);
            }
        }

        /**
         * Object parser without duplicate-key tracking (lenient mode and strict
         * {@link ParseOptions.DuplicatePolicy#TRUST_UNIQUE}). Kept separate from
         * {@link #parseObjectTrackDup} so C2 does not allocate stack slots for
         * duplicate-tracking state on the no-dup path (#340).
         */
        private void parseObjectNoDup(int depth) {
            if (depth > maxDepth) throw parseError("Exceeds depth limit for parsing", this.p);
            final byte[] d = this.d;
            final int end = this.end;
            final boolean strict = this.strict;
            long[] tape = this.tape;
            int ti = this.ti;
            if (ti >= tape.length) tape = grow(tape, this.p);
            int headerIdx = ti++;
            int p = this.p + 1; // skip '{'
            if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
            if (p < end && d[p] == '}') {
                tape[headerIdx] = packContainer(TAG_OBJECT, 0, ti);
                this.p = p + 1;
                this.ti = ti;
                return;
            }
            int count = 0;
            while (true) {
                if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                if (p >= end || d[p] != '"') {
                    throw parseError("Expected '\"' for object key", p);
                }
                if (ti + 4 > tape.length) tape = grow(tape, p);
                int keyTapeIdx = ti;
                int kStart = p + 1;
                int kClose = (provenPrintableAscii || compactLayout)
                        ? scanCleanString(d, kStart, end) : scanCleanKey(d, kStart, end);
                if (kClose >= 0) {
                    checkKeyLength(kStart, kClose, false);
                    ti = emitRangeChecked(tape, ti, TAG_STRING_CLEAN, kStart, kClose - kStart);
                    p = kClose + 1;
                } else if (kClose != Integer.MIN_VALUE) {
                    this.ti = ti;
                    p = finishSlowKey(~kClose, kStart, keyTapeIdx, p);
                    ti = this.ti;
                    tape = this.tape;
                } else {
                    throw parseError("Unterminated string", end);
                }

                if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                if (p >= end || d[p] != ':') {
                    if (strict) throw strictError("Expected ':' in object", p);
                    disableCompact();
                }
                p++; // skip ':'
                if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                if (p >= end) {
                    if (strict) throw strictError("Unexpected end of input", p);
                    disableCompact();
                    tape[ti++] = (long) TAG_NULL << 60;
                    count++;
                    break;
                }

                int valTapeIdx = ti;
                byte vb = d[p];
                if (vb == '"') {
                    int vStart = p + 1;
                    int vClose = scanCleanString(d, vStart, end);
                    if (vClose >= 0) {
                        checkStringLength(vStart, vClose, false);
                        ti = emitRangeChecked(tape, ti, TAG_STRING_CLEAN, vStart, vClose - vStart);
                        p = vClose + 1;
                    } else if (vClose != Integer.MIN_VALUE) {
                        int escClose = scanEscapedString(d, vStart, ~vClose, end, valTapeIdx, false);
                        checkStringLength(vStart, escClose, true);
                        ti = emitRangeChecked(tape, ti, TAG_STRING_ESC, vStart, escClose - vStart);
                        p = escClose + 1;
                    } else {
                        throw parseError("Unterminated string", end);
                    }
                } else if ((vb >= '0' && vb <= '9') || vb == '-') {
                    int numRes = strict ? scanNumberStrict(p, valTapeIdx) : scanNumberLenient(p, valTapeIdx);
                    int numTag = numRes >= 0 ? TAG_NUMBER_CANON : TAG_NUMBER;
                    int numEnd = numRes >= 0 ? numRes : ~numRes;
                    ti = emitRangeChecked(tape, ti, numTag, p, numEnd - p);
                    p = numEnd;
                } else if (vb == '{') {
                    this.p = p; this.ti = ti;
                    parseObjectNoDup(depth + 1);
                    p = this.p; ti = this.ti; tape = this.tape;
                } else if (vb == '[') {
                    this.p = p; this.ti = ti;
                    parseArray(depth + 1);
                    p = this.p; ti = this.ti; tape = this.tape;
                } else if (vb == 't') {
                    p = expectTrue(p);
                    tape[ti++] = (long) TAG_TRUE << 60;
                } else if (vb == 'f') {
                    p = expectFalse(p);
                    tape[ti++] = (long) TAG_FALSE << 60;
                } else if (vb == 'n') {
                    if (!strict && p + 2 < end && d[p + 1] == 'a' && d[p + 2] == 'n') {
                        markDirty(valTapeIdx, false);
                        ti = emitRangeChecked(tape, ti, TAG_NUMBER, p, 3);
                        p += 3;
                    } else {
                        p = expectNull(p);
                        tape[ti++] = (long) TAG_NULL << 60;
                    }
                } else if (vb == '\'' && !strict) {
                    throw JqValues.singleQuoteError(d, baseOffset, end, p);
                } else {
                    int numRes = strict ? scanNumberStrict(p, valTapeIdx) : scanNumberLenient(p, valTapeIdx);
                    int numTag = numRes >= 0 ? TAG_NUMBER_CANON : TAG_NUMBER;
                    int numEnd = numRes >= 0 ? numRes : ~numRes;
                    ti = emitRangeChecked(tape, ti, numTag, p, numEnd - p);
                    p = numEnd;
                }

                count++;

                if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                if (p >= end) {
                    if (strict) throw strictError("Unterminated object", p);
                    disableCompact();
                    break;
                }
                byte sep = d[p];
                if (sep == '}') {
                    p++;
                    break;
                }
                if (sep != ',') {
                    if (strict) throw strictError("Expected ',' or '}' in object", p);
                    disableCompact();
                    break;
                }
                p++; // skip ','
            }
            tape[headerIdx] = packContainer(TAG_OBJECT, count, ti);
            this.p = p;
            this.ti = ti;
        }

        private void parseObjectTrackDup(int depth) {
            if (depth > maxDepth) throw parseError("Exceeds depth limit for parsing", this.p);
            final byte[] d = this.d;
            final int end = this.end;
            long[] tape = this.tape;
            int ti = this.ti;
            if (ti >= tape.length) tape = grow(tape, this.p);
            int headerIdx = ti++;
            int p = this.p + 1; // skip '{'
            if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
            if (p < end && d[p] == '}') {
                tape[headerIdx] = packContainer(TAG_OBJECT, 0, ti);
                this.p = p + 1;
                this.ti = ti;
                return;
            }
            int count = 0;
            int[] linearKeys = checkoutLinearKeys(depth);
            int[] linearFp = null;
            long[] dupSlots = null;
            int dupSize = 0;
            int[] exemptKeys = null;
            int exemptCount = 0;
            boolean exempt = false;
            boolean hadDup = false;
            if (prevExemptCountByDepth != null && depth < prevExemptCountByDepth.length) {
                exemptCount = prevExemptCountByDepth[depth];
                if (exemptCount > 2) exemptKeys = prevExemptKeysByDepth[depth];
            }
            while (true) {
                if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                if (p >= end || d[p] != '"') {
                    throw parseError("Expected '\"' for object key", p);
                }
                if (ti + 4 > tape.length) tape = grow(tape, p);
                int keyByteStart = p;
                int keyTapeIdx = ti;
                int kStart = p + 1;
                int kClose = (provenPrintableAscii || compactLayout)
                        ? scanCleanString(d, kStart, end) : scanCleanKey(d, kStart, end);
                int cleanKeyLen = -1;
                if (kClose >= 0) {
                    cleanKeyLen = kClose - kStart;
                    checkKeyLength(kStart, kClose, false);
                    ti = emitRangeChecked(tape, ti, TAG_STRING_CLEAN, kStart, cleanKeyLen);
                    p = kClose + 1;
                } else if (kClose != Integer.MIN_VALUE) {
                    this.ti = ti;
                    p = finishSlowKey(~kClose, kStart, keyTapeIdx, p);
                    ti = this.ti;
                    tape = this.tape;
                } else {
                    throw parseError("Unterminated string", end);
                }

                // Duplicate detection (strict REJECT / KEEP_LAST only; strict == true here)
                int dupOrigKeyIdx = -1;
                if (count == 0) {
                    linearKeys[0] = keyTapeIdx;
                } else if (count == 1) {
                    if (keyMatches(tape, d, end, linearKeys[0], kStart, cleanKeyLen, keyTapeIdx)) {
                        dupOrigKeyIdx = linearKeys[0];
                    } else {
                        linearKeys[1] = keyTapeIdx;
                    }
                } else {
                    if (count == 2 && !hadDup && exemptKeys != null
                            && matchesExemptPrefix2(tape, d, end, exemptKeys, linearKeys)) {
                        exempt = true;
                    }
                    if (exempt) {
                        if (count < exemptCount
                                && keyMatches(tape, d, end, exemptKeys[count], kStart, cleanKeyLen, keyTapeIdx)) {
                            // Prefix still matches the proven-unique shape: skip tracking
                        } else {
                            // Diverged: recover THIS object's prior keys from the tape
                            exempt = false;
                            if (count <= DUP_LINEAR_MAX) {
                                linearFp = fillOwnKeysFromTape(depth, tape, headerIdx, keyTapeIdx, linearKeys, count);
                            } else {
                                dupSlots = promoteFromTape(depth, tape, headerIdx, keyTapeIdx, count);
                                dupSize = count;
                            }
                        }
                    }
                    if (!exempt) {
                        if (dupSlots != null) {
                            dupOrigKeyIdx = probeOrInsertDupTable(dupSlots, keyTapeIdx, kStart, cleanKeyLen);
                            if (dupOrigKeyIdx < 0 && ++dupSize * 4 >= dupSlots.length * 3) {
                                dupSlots = growDupSlots(dupSlots, tape);
                            }
                        } else {
                            if (linearFp == null) {
                                linearFp = initLinearFp2(depth, tape, linearKeys);
                            }
                            int fp = cleanKeyLen >= 0
                                    ? keyFingerprint(d, kStart, cleanKeyLen, end)
                                    : keyFingerprintAt(tape, keyTapeIdx);
                            int hit = findFpIndex(linearFp, count, fp);
                            if (hit >= 0) {
                                dupOrigKeyIdx = verifyLinearDup(tape, d, end, linearKeys, linearFp, count, hit, keyTapeIdx, fp);
                            }
                            if (dupOrigKeyIdx < 0) {
                                if (count < DUP_LINEAR_MAX) {
                                    linearKeys[count] = keyTapeIdx;
                                    linearFp[count] = fp;
                                } else {
                                    dupSlots = promoteDupTable(depth, linearKeys, count, keyTapeIdx, tape);
                                    dupSize = count + 1;
                                }
                            }
                        }
                    }
                }
                if (dupOrigKeyIdx >= 0) {
                    hadDup = true;
                    onDuplicateKey(tape, keyTapeIdx, keyByteStart);
                }

                if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                if (p >= end || d[p] != ':') {
                    throw strictError("Expected ':' in object", p);
                }
                p++; // skip ':'
                if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                if (p >= end) {
                    throw strictError("Unexpected end of input", p);
                }

                int valTapeIdx = ti;
                byte vb = d[p];
                if (vb == '"') {
                    int vStart = p + 1;
                    int vClose = scanCleanString(d, vStart, end);
                    if (vClose >= 0) {
                        checkStringLength(vStart, vClose, false);
                        ti = emitRangeChecked(tape, ti, TAG_STRING_CLEAN, vStart, vClose - vStart);
                        p = vClose + 1;
                    } else if (vClose != Integer.MIN_VALUE) {
                        int escClose = scanEscapedString(d, vStart, ~vClose, end, valTapeIdx, false);
                        checkStringLength(vStart, escClose, true);
                        ti = emitRangeChecked(tape, ti, TAG_STRING_ESC, vStart, escClose - vStart);
                        p = escClose + 1;
                    } else {
                        throw parseError("Unterminated string", end);
                    }
                } else if ((vb >= '0' && vb <= '9') || vb == '-') {
                    int numRes = scanNumberStrict(p, valTapeIdx);
                    int numTag = numRes >= 0 ? TAG_NUMBER_CANON : TAG_NUMBER;
                    int numEnd = numRes >= 0 ? numRes : ~numRes;
                    ti = emitRangeChecked(tape, ti, numTag, p, numEnd - p);
                    p = numEnd;
                } else if (vb == '{') {
                    this.p = p; this.ti = ti;
                    parseObjectTrackDup(depth + 1);
                    p = this.p; ti = this.ti; tape = this.tape;
                } else if (vb == '[') {
                    this.p = p; this.ti = ti;
                    parseArray(depth + 1);
                    p = this.p; ti = this.ti; tape = this.tape;
                } else if (vb == 't') {
                    p = expectTrue(p);
                    tape[ti++] = (long) TAG_TRUE << 60;
                } else if (vb == 'f') {
                    p = expectFalse(p);
                    tape[ti++] = (long) TAG_FALSE << 60;
                } else if (vb == 'n') {
                    p = expectNull(p);
                    tape[ti++] = (long) TAG_NULL << 60;
                } else {
                    throw invalidNumberError(p);
                }

                if (dupOrigKeyIdx >= 0) {
                    allCanonical = false;
                    patchKeepLast(tape, dupOrigKeyIdx, keyTapeIdx, valTapeIdx, ti);
                } else {
                    count++;
                }

                if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                if (p >= end) {
                    throw strictError("Unterminated object", p);
                }
                byte sep = d[p];
                if (sep == '}') {
                    p++;
                    break;
                }
                if (sep != ',') {
                    throw strictError("Expected ',' or '}' in object", p);
                }
                p++; // skip ','
            }
            if (dupSlots != null) retainDupTable(depth, dupSlots, count);
            tape[headerIdx] = packContainer(TAG_OBJECT, count, ti);
            if (!hadDup && !exempt && count > 2 && depth < 32) {
                if (dupSlots == null) {
                    saveLinearExemptShape(depth, linearKeys, count);
                } else {
                    rememberExemptShape(depth, tape, headerIdx, ti, count);
                }
            }
            this.p = p;
            this.ti = ti;
        }

        private int verifyLinearDup(long[] tape, byte[] d, int end,
                                    int[] linearKeys, int[] linearFp, int count,
                                    int startIdx, int keyTapeIdx, int fp) {
            for (int i = startIdx; i < count; i++) {
                if (linearFp[i] == fp && keysEqual(tape, d, end, linearKeys[i], keyTapeIdx)) {
                    return linearKeys[i];
                }
            }
            return -1;
        }

        private int probeOrInsertDupTable(long[] dupSlots, int keyTapeIdx, int kStart, int cleanKeyLen) {
            final long[] tape = this.tape;
            final byte[] d = this.d;
            final int end = this.end;
            int hash = cleanKeyLen >= 0
                    ? hashBytes(d, kStart, cleanKeyLen, end)
                    : hashKeyAt(tape, keyTapeIdx);
            int mask = dupSlots.length - 1;
            int slot = hash & mask;
            while (true) {
                long entry = dupSlots[slot];
                if (entry == 0) {
                    dupSlots[slot] = ((long) hash << 32) | (keyTapeIdx + 1);
                    return -1;
                }
                int existingKeyIdx = (int) entry - 1;
                if ((int) (entry >>> 32) == hash
                        && keysEqual(tape, d, end, existingKeyIdx, keyTapeIdx)) {
                    return existingKeyIdx;
                }
                slot = (slot + 1) & mask;
            }
        }

        private void onDuplicateKey(long[] tape, int keyTapeIdx, int keyByteStart) {
            disableCompact();
            if (dupPolicy == ParseOptions.DuplicatePolicy.REJECT) {
                throw duplicateKeyError(tape, keyTapeIdx, keyByteStart);
            }
        }

        private void parseArray(int depth) {
            if (depth > maxDepth) throw parseError("Exceeds depth limit for parsing", this.p);
            final byte[] d = this.d;
            final int end = this.end;
            final boolean strict = this.strict;
            long[] tape = this.tape;
            int ti = this.ti;
            if (ti >= tape.length) tape = grow(tape, this.p);
            int headerIdx = ti++;
            int p = this.p + 1; // skip '['
            if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
            if (p < end && d[p] == ']') {
                tape[headerIdx] = packContainer(TAG_ARRAY, 0, ti);
                this.p = p + 1;
                this.ti = ti;
                return;
            }
            if (p >= end) {
                if (strict) throw strictError("Unterminated array", p);
                disableCompact();
                tape[headerIdx] = packContainer(TAG_ARRAY, 0, ti);
                this.p = p;
                this.ti = ti;
                return;
            }
            int count = 0;
            while (true) {
                if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                if (p >= end) {
                    if (strict) throw strictError("Unexpected end of input", p);
                    disableCompact();
                    if (ti >= tape.length) tape = grow(tape, p);
                    tape[ti++] = (long) TAG_NULL << 60;
                    count++;
                    break;
                }
                byte vb = d[p];
                if (vb == '{') {
                    this.p = p; this.ti = ti;
                    parseObject(depth + 1);
                    p = this.p; ti = this.ti; tape = this.tape;
                } else if (vb == '[') {
                    this.p = p; this.ti = ti;
                    parseArray(depth + 1);
                    p = this.p; ti = this.ti; tape = this.tape;
                } else {
                    if (ti + 2 > tape.length) tape = grow(tape, p);
                    int elemTapeIdx = ti;
                    if (vb == '"') {
                        int vStart = p + 1;
                        int vClose = scanCleanString(d, vStart, end);
                        if (vClose >= 0) {
                            checkStringLength(vStart, vClose, false);
                            ti = emitRangeChecked(tape, ti, TAG_STRING_CLEAN, vStart, vClose - vStart);
                            p = vClose + 1;
                        } else if (vClose != Integer.MIN_VALUE) {
                            int escClose = scanEscapedString(d, vStart, ~vClose, end, elemTapeIdx, false);
                            checkStringLength(vStart, escClose, true);
                            ti = emitRangeChecked(tape, ti, TAG_STRING_ESC, vStart, escClose - vStart);
                            p = escClose + 1;
                        } else {
                            throw parseError("Unterminated string", end);
                        }
                    } else if ((vb >= '0' && vb <= '9') || vb == '-') {
                        int numRes = strict ? scanNumberStrict(p, elemTapeIdx) : scanNumberLenient(p, elemTapeIdx);
                        int numTag = numRes >= 0 ? TAG_NUMBER_CANON : TAG_NUMBER;
                        int numEnd = numRes >= 0 ? numRes : ~numRes;
                        ti = emitRangeChecked(tape, ti, numTag, p, numEnd - p);
                        p = numEnd;
                    } else if (vb == 't') {
                        p = expectTrue(p);
                        tape[ti++] = (long) TAG_TRUE << 60;
                    } else if (vb == 'f') {
                        p = expectFalse(p);
                        tape[ti++] = (long) TAG_FALSE << 60;
                    } else if (vb == 'n') {
                        if (!strict && p + 2 < end && d[p + 1] == 'a' && d[p + 2] == 'n') {
                            markDirty(elemTapeIdx, false);
                            ti = emitRangeChecked(tape, ti, TAG_NUMBER, p, 3);
                            p += 3;
                        } else {
                            p = expectNull(p);
                            tape[ti++] = (long) TAG_NULL << 60;
                        }
                    } else if (vb == '\'' && !strict) {
                        throw JqValues.singleQuoteError(d, baseOffset, end, p);
                    } else {
                        int numRes = strict ? scanNumberStrict(p, elemTapeIdx) : scanNumberLenient(p, elemTapeIdx);
                        int numTag = numRes >= 0 ? TAG_NUMBER_CANON : TAG_NUMBER;
                        int numEnd = numRes >= 0 ? numRes : ~numRes;
                        ti = emitRangeChecked(tape, ti, numTag, p, numEnd - p);
                        p = numEnd;
                    }
                }
                count++;
                if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                if (p >= end) {
                    if (strict) throw strictError("Unterminated array", p);
                    disableCompact();
                    break;
                }
                byte sep = d[p];
                if (sep == ']') {
                    p++;
                    break;
                }
                if (sep != ',') {
                    if (strict) throw strictError("Expected ',' or ']' in array", p);
                    disableCompact();
                    break;
                }
                p++; // skip ','
                if (strict) {
                    if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                    if (p >= end) throw strictError("Unexpected end of input", p);
                    if (d[p] == ']') throw strictError("Invalid number", p);
                }
            }
            tape[headerIdx] = packContainer(TAG_ARRAY, count, ti);
            this.p = p;
            this.ti = ti;
        }

        // ------------------------------------------------------------------
        // Escapes, literals, numbers
        // ------------------------------------------------------------------

        /**
         * Cold path for object keys containing a backslash escape, raw control byte,
         * or non-ASCII UTF-8 byte detected by {@link #scanCleanKey}.
         */
        private int finishSlowKey(int slowPos, int kStart, int keyTapeIdx, int keyPos) {
            int escPos;
            if (d[slowPos] == '\\') {
                escPos = slowPos;
            } else {
                int close = scanCleanString(d, slowPos + 1, end);
                if (close >= 0) {
                    checkKeyLength(kStart, close, false);
                    this.allKeysClean = false;
                    this.ti = emitRange(this.tape, this.ti, TAG_STRING_CLEAN, kStart, close - kStart, keyPos);
                    return close + 1;
                }
                if (close == Integer.MIN_VALUE) {
                    throw parseError("Unterminated string", end);
                }
                escPos = ~close;
            }
            int escClose = scanEscapedString(d, kStart, escPos, end, keyTapeIdx, true);
            checkKeyLength(kStart, escClose, true);
            this.ti = emitRange(this.tape, this.ti, TAG_STRING_ESC, kStart, escClose - kStart, keyPos);
            return escClose + 1;
        }

        /**
         * SWAR escaped-string scanner fused with compact-layout canonicality
         * verification (issue #343). Scans {@code [escPos, end)} 8 bytes at a
         * time with an escape-density gate (mirroring #161), inlines the 7
         * canonical single-char escapes, and eliminates the separate
         * byte-by-byte {@code isCanonicalEscapedString} pass.
         */
        private int scanEscapedString(byte[] d, int start, int escPos, int end,
                                      int tapeIdx, boolean isKey) {
            if (compactLayout && strict && docNoControl == 0
                    && ++escapedStringCount >= 8
                    && ((long) escapedBytes << 2) >= (escPos - base)) {
                int scanEnd = end;
                while (scanEnd > base && d[scanEnd - 1] <= ' ') scanEnd--;
                if (hasNoControlBytesBulk(d, base, scanEnd)) {
                    docNoControl = 1;
                    docNoControlEnd = scanEnd;
                } else {
                    docNoControl = -1;
                }
            }
            if (!compactLayout || (strict && docNoControl == 1)) {
                return scanEscapedFast(d, escPos, end, tapeIdx, isKey);
            }
            int escClose = scanEscapedCheckingCtrl(d, start, escPos, end, tapeIdx, isKey);
            if (docNoControl == 0) {
                escapedBytes += escClose - start;
            }
            return escClose;
        }

        /**
         * Single-pass SWAR escaped-string scan when raw control bytes do not
         * need per-byte checks (non-compact layout, or strict compact layout
         * already proven free of {@code 0x00..0x1F}).
         */
        private int scanEscapedFast(byte[] d, int p, int end, int tapeIdx, boolean isKey) {
            boolean canonical = compactLayout || allCanonical;
            boolean strict = this.strict;
            int streak = 0;
            while (p + 8 <= end) {
                if (streak >= 8) {
                    int burstEnd = Math.min(p + 256, end);
                    while (p < burstEnd) {
                        byte b = d[p];
                        if (b == '"') {
                            if (!canonical) {
                                allCanonical = false;
                                if (compactLayout) markDirty(tapeIdx, isKey);
                            }
                            return p;
                        }
                        if (b == '\\') {
                            p++;
                            if (p >= end) {
                                if (strict) throw strictError("Unterminated escape sequence", p);
                                throw parseError("Unterminated string", p);
                            }
                            byte e = d[p];
                            if (isCanonicalEscape(e)) {
                                p++;
                                continue;
                            }
                            canonical = false;
                            if (strict) {
                                p = validateEscape(p);
                            } else {
                                if (e == 'u') p += 4;
                                p++;
                            }
                            continue;
                        }
                        p++;
                    }
                    streak = 0;
                    continue;
                }
                long word = SwarUtil.loadLong(d, p);
                long quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
                long bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
                long hit = quoteHits | bsHits;
                if (hit == 0) {
                    p += 8;
                    streak = 0;
                    continue;
                }
                streak++;
                p += SwarUtil.getIndex(hit);
                if ((bsHits & (hit & -hit)) == 0) {
                    if (!canonical) {
                        allCanonical = false;
                        if (compactLayout) markDirty(tapeIdx, isKey);
                    }
                    return p;
                }
                p++;
                if (p >= end) {
                    if (strict) throw strictError("Unterminated escape sequence", p);
                    throw parseError("Unterminated string", p);
                }
                byte e = d[p];
                if (isCanonicalEscape(e)) {
                    p++;
                    continue;
                }
                canonical = false;
                if (strict) {
                    p = validateEscape(p);
                } else {
                    if (e == 'u') p += 4;
                    p++;
                }
            }
            while (p < end) {
                byte b = d[p];
                if (b == '"') {
                    if (!canonical) {
                        allCanonical = false;
                        if (compactLayout) markDirty(tapeIdx, isKey);
                    }
                    return p;
                }
                if (b == '\\') {
                    p++;
                    if (p >= end) {
                        if (strict) throw strictError("Unterminated escape sequence", p);
                        throw parseError("Unterminated string", p);
                    }
                    byte e = d[p];
                    if (isCanonicalEscape(e)) {
                        p++;
                        continue;
                    }
                    canonical = false;
                    if (strict) {
                        p = validateEscape(p);
                    } else {
                        if (e == 'u') p += 4;
                        p++;
                    }
                    continue;
                }
                p++;
            }
            throw parseError("Unterminated string", p);
        }

        /**
         * Single-pass SWAR escaped-string scan checking raw control bytes
         * ({@code 0x00..0x1F}) and (in lenient mode) UTF-8 validity alongside
         * escapes, then verifying the already-scanned prefix {@code [start, escPos)}
         * via SWAR only when the suffix remained canonical.
         */
        private int scanEscapedCheckingCtrl(byte[] d, int start, int escPos, int end,
                                            int tapeIdx, boolean isKey) {
            boolean canonical = true;
            boolean hasNonAscii = false;
            boolean strict = this.strict;
            int p = escPos;
            int streak = 0;
            while (p + 8 <= end) {
                if (streak >= 8) {
                    int burstEnd = Math.min(p + 256, end);
                    while (p < burstEnd) {
                        byte b = d[p];
                        if (b == '"') {
                            return finishEscapedCheckingCtrl(d, start, escPos, p,
                                    canonical, hasNonAscii, tapeIdx, isKey);
                        }
                        if (b == '\\') {
                            p++;
                            if (p >= end) {
                                if (strict) throw strictError("Unterminated escape sequence", p);
                                throw parseError("Unterminated string", p);
                            }
                            byte e = d[p];
                            if (isCanonicalEscape(e)) {
                                p++;
                                continue;
                            }
                            canonical = false;
                            if (strict) {
                                p = validateEscape(p);
                            } else {
                                if (e == 'u') p += 4;
                                p++;
                            }
                            continue;
                        }
                        if (b < 0) {
                            hasNonAscii = true;
                        } else if (b < 0x20) {
                            canonical = false;
                            docNoControl = -1;
                        }
                        p++;
                    }
                    streak = 0;
                    continue;
                }
                long word = SwarUtil.loadLong(d, p);
                long quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
                long bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
                long hit = quoteHits | bsHits;
                if (hit == 0) {
                    if (canonical) {
                        if (((word - 0x2020_2020_2020_2020L) & ~word & 0x8080_8080_8080_8080L) != 0) {
                            canonical = false;
                            docNoControl = -1;
                        } else if (!strict && (word & 0x8080_8080_8080_8080L) != 0) {
                            hasNonAscii = true;
                        }
                    }
                    p += 8;
                    streak = 0;
                    continue;
                }
                streak++;
                long lowest = hit & -hit;
                if (canonical) {
                    long beforeMask = lowest - 1L;
                    long ctrl = (word - 0x2020_2020_2020_2020L) & ~word & 0x8080_8080_8080_8080L;
                    if ((ctrl & beforeMask) != 0) {
                        canonical = false;
                        docNoControl = -1;
                    } else if (!strict && ((word & 0x8080_8080_8080_8080L) & beforeMask) != 0) {
                        hasNonAscii = true;
                    }
                }
                p += SwarUtil.getIndex(hit);
                if ((bsHits & lowest) == 0) {
                    return finishEscapedCheckingCtrl(d, start, escPos, p,
                            canonical, hasNonAscii, tapeIdx, isKey);
                }
                p++;
                if (p >= end) {
                    if (strict) throw strictError("Unterminated escape sequence", p);
                    throw parseError("Unterminated string", p);
                }
                byte e = d[p];
                if (isCanonicalEscape(e)) {
                    p++;
                    continue;
                }
                canonical = false;
                if (strict) {
                    p = validateEscape(p);
                } else {
                    if (e == 'u') p += 4;
                    p++;
                }
            }
            while (p < end) {
                byte b = d[p];
                if (b == '"') {
                    return finishEscapedCheckingCtrl(d, start, escPos, p,
                            canonical, hasNonAscii, tapeIdx, isKey);
                }
                if (b == '\\') {
                    p++;
                    if (p >= end) {
                        if (strict) throw strictError("Unterminated escape sequence", p);
                        throw parseError("Unterminated string", p);
                    }
                    byte e = d[p];
                    if (isCanonicalEscape(e)) {
                        p++;
                        continue;
                    }
                    canonical = false;
                    if (strict) {
                        p = validateEscape(p);
                    } else {
                        if (e == 'u') p += 4;
                        p++;
                    }
                    continue;
                }
                if (b < 0) {
                    hasNonAscii = true;
                } else if (b < 0x20) {
                    canonical = false;
                    docNoControl = -1;
                }
                p++;
            }
            throw parseError("Unterminated string", p);
        }

        private int finishEscapedCheckingCtrl(byte[] d, int start, int escPos, int escClose,
                                              boolean canonical, boolean hasNonAscii,
                                              int tapeIdx, boolean isKey) {
            if (canonical) {
                if (strict) {
                    if (!hasNoControlBytesShort(d, start, escPos)) {
                        canonical = false;
                        docNoControl = -1;
                    }
                } else {
                    int pref = scanPrefixLenient(d, start, escPos);
                    if (pref < 0) {
                        canonical = false;
                        docNoControl = -1;
                    } else {
                        if (pref > 0) hasNonAscii = true;
                        if (hasNonAscii && Utf8.validate(d, start, escClose - start) >= 0) {
                            canonical = false;
                        }
                    }
                }
            }
            if (!canonical) {
                allCanonical = false;
                markDirty(tapeIdx, isKey);
            }
            return escClose;
        }

        private static boolean isCanonicalEscape(byte e) {
            return switch (e) {
                case 'n', '"', '\\', 't', 'r', 'b', 'f' -> true;
                default -> false;
            };
        }

        private int validateEscape(int p) {
            int e = d[p] & 0xFF;
            switch (e) {
                case '"', '\\', '/', 'b', 'f', 'n', 'r', 't':
                    return p + 1;
                case 'u': {
                    int hexStart = p + 1;
                    if (hexStart + 4 > end) {
                        throw JsonDiagnostics.error(d, baseOffset, end, end,
                                "Invalid \\u escape sequence");
                    }
                    int unit = HexNibbles.hex4(d, hexStart);
                    if (unit < 0) {
                        int badHex = HexNibbles.firstBadHex(d, hexStart, hexStart + 4);
                        throw JsonDiagnostics.error(d, baseOffset, end, badHex,
                                "Invalid \\u escape sequence");
                    }
                    if (unit >= 0xD800 && unit <= 0xDBFF) {
                        int lowBackslash = hexStart + 4;
                        if (lowBackslash + 2 <= end && d[lowBackslash] == '\\'
                                && d[lowBackslash + 1] == 'u') {
                            int lowHexStart = lowBackslash + 2;
                            if (lowHexStart + 4 > end) {
                                throw JsonDiagnostics.error(d, baseOffset, end, end,
                                        "Invalid \\u escape sequence");
                            }
                            int low = HexNibbles.hex4(d, lowHexStart);
                            if (low < 0) {
                                int badLow = HexNibbles.firstBadHex(d, lowHexStart, lowHexStart + 4);
                                throw JsonDiagnostics.error(d, baseOffset, end, badLow,
                                        "Invalid \\u escape sequence");
                            }
                            if (low >= 0xDC00 && low <= 0xDFFF) {
                                return p + 11;
                            }
                        }
                        if (!loneReplace) {
                            throw JsonDiagnostics.error(d, baseOffset, end, p,
                                    "Unpaired surrogate escape");
                        }
                        return p + 5;
                    }
                    if (unit >= 0xDC00 && unit <= 0xDFFF) {
                        if (!loneReplace) {
                            throw JsonDiagnostics.error(d, baseOffset, end, p,
                                    "Unpaired surrogate escape");
                        }
                    }
                    return p + 5;
                }
                default:
                    throw strictError("Invalid escape '\\" + (char) e + "'", p);
            }
        }

        private int expectTrue(int p) {
            if (p + 4 > end || SwarUtil.loadInt(d, p) != SwarUtil.TRUE_INT) {
                if (strict) throw strictError("Invalid literal", p, "'true'");
                disableCompact();
            }
            return p + 4;
        }

        private int expectFalse(int p) {
            if (p + 5 > end || SwarUtil.loadInt(d, p + 1) != SwarUtil.ALSE_INT) {
                if (strict) throw strictError("Invalid literal", p, "'false'");
                disableCompact();
            }
            return p + 5;
        }

        private int expectNull(int p) {
            if (p + 4 > end || SwarUtil.loadInt(d, p) != SwarUtil.NULL_INT) {
                if (strict) throw strictError("Invalid literal", p, "'null'");
                disableCompact();
            }
            return p + 4;
        }

        /**
         * 32-byte unrolled SWAR control-byte ({@code 0x00..0x1F}) scan over
         * {@code d[start..end)} with hoisted bounds proof, matching
         * {@link Utf8#validateNoNul} throughput across both ASCII and UTF-8.
         */
        private static boolean hasNoControlBytesBulk(byte[] d, int start, int end) {
            if (end - start >= 32) {
                java.util.Objects.checkFromToIndex(start, end, d.length);
            }
            return hasNoControlBytesShort(d, start, end);
        }

        /** SWAR control-byte ({@code 0x00..0x1F}) check for a single string prefix. */
        private static boolean hasNoControlBytesShort(byte[] d, int start, int end) {
            int p = start;
            while (p + 32 <= end) {
                long w0 = SwarUtil.loadLong(d, p);
                long w1 = SwarUtil.loadLong(d, p + 8);
                long w2 = SwarUtil.loadLong(d, p + 16);
                long w3 = SwarUtil.loadLong(d, p + 24);
                long ctrl = ((w0 - 0x2020_2020_2020_2020L) & ~w0)
                          | ((w1 - 0x2020_2020_2020_2020L) & ~w1)
                          | ((w2 - 0x2020_2020_2020_2020L) & ~w2)
                          | ((w3 - 0x2020_2020_2020_2020L) & ~w3);
                if ((ctrl & 0x8080_8080_8080_8080L) != 0) return false;
                p += 32;
            }
            while (p + 8 <= end) {
                long w = SwarUtil.loadLong(d, p);
                if (((w - 0x2020_2020_2020_2020L) & ~w & 0x8080_8080_8080_8080L) != 0) return false;
                p += 8;
            }
            while (p < end) {
                byte b = d[p++];
                if (b >= 0 && b < 0x20) return false;
            }
            return true;
        }

        /**
         * SWAR prefix check for lenient compact strings: returns {@code -1} on
         * any control byte ({@code 0x00..0x1F}), {@code 1} when non-ASCII bytes
         * are present (no control bytes), or {@code 0} for pure printable ASCII.
         */
        private static int scanPrefixLenient(byte[] d, int start, int end) {
            int p = start;
            long nonAscii = 0L;
            while (p + 32 <= end) {
                long w0 = SwarUtil.loadLong(d, p);
                long w1 = SwarUtil.loadLong(d, p + 8);
                long w2 = SwarUtil.loadLong(d, p + 16);
                long w3 = SwarUtil.loadLong(d, p + 24);
                long ctrl = ((w0 - 0x2020_2020_2020_2020L) & ~w0)
                          | ((w1 - 0x2020_2020_2020_2020L) & ~w1)
                          | ((w2 - 0x2020_2020_2020_2020L) & ~w2)
                          | ((w3 - 0x2020_2020_2020_2020L) & ~w3);
                if ((ctrl & 0x8080_8080_8080_8080L) != 0) return -1;
                nonAscii |= (w0 | w1) | (w2 | w3);
                p += 32;
            }
            while (p + 8 <= end) {
                long w = SwarUtil.loadLong(d, p);
                if (((w - 0x2020_2020_2020_2020L) & ~w & 0x8080_8080_8080_8080L) != 0) return -1;
                nonAscii |= w;
                p += 8;
            }
            boolean hasHigh = (nonAscii & 0x8080_8080_8080_8080L) != 0;
            while (p < end) {
                byte b = d[p++];
                if (b < 0) hasHigh = true;
                else if (b < 0x20) return -1;
            }
            return hasHigh ? 1 : 0;
        }

        /**
         * Single-pass strict number scan that classifies canonicality alongside
         * grammar validation (issue #348). Kept out-of-line (&gt; 325 B bytecode)
         * so C2 does not spill container-loop registers in {@code parseObject*}
         * and {@code parseArray}. Returns {@code endPos} ({@code >= 0}) for
         * {@code TAG_NUMBER_CANON}, or {@code ~endPos} ({@code < 0}) for
         * {@code TAG_NUMBER}.
         */
        private int scanNumberStrict(int p, int numTapeIdx) {
            if (fastStrictNumber) {
                int res = scanNumberFast(d, p, end);
                if (res >= 0) return res;
                return finishNumberStrict(p, res, numTapeIdx);
            }
            return scanNumberStrictSlow(p, numTapeIdx);
        }

        private int finishNumberStrict(int start, int res, int numTapeIdx) {
            if (res != Integer.MIN_VALUE) {
                allCanonical = false;
                if (compactLayout) markDirty(numTapeIdx, false);
                return res;
            }
            return scanNumberStrictSlow(start, numTapeIdx);
        }

        private int scanNumberStrictSlow(int p, int numTapeIdx) {
            final byte[] d = this.d;
            final int end = this.end;
            final int start = p;
            if (d[p] == '-') {
                if (++p >= end) throw strictError("Invalid number", p);
            }
            int intStart = p;
            byte first = d[p];
            if (first == '0') {
                p++;
                if (p < end && Integer.compareUnsigned(d[p] - '0', 9) <= 0) {
                    throw strictError("Invalid number", p);
                }
            } else if (Integer.compareUnsigned(first - '1', 8) <= 0) {
                p++;
                while (p < end && Integer.compareUnsigned(d[p] - '0', 9) <= 0) p++;
            } else {
                throw invalidNumberError(p);
            }
            int intDigits = p - intStart;
            boolean hasDot = false;
            int fracDigits = 0;
            if (p < end && d[p] == '.') {
                hasDot = true;
                p++;
                int fracStart = p;
                while (p < end && Integer.compareUnsigned(d[p] - '0', 9) <= 0) p++;
                fracDigits = p - fracStart;
                if (fracDigits == 0) throw strictError("Invalid number", p);
            }
            boolean hasExponent = false;
            if (p < end && (d[p] == 'e' || d[p] == 'E')) {
                hasExponent = true;
                p++;
                if (p < end && (d[p] == '+' || d[p] == '-')) p++;
                int expStart = p;
                while (p < end && Integer.compareUnsigned(d[p] - '0', 9) <= 0) p++;
                if (p == expStart) throw strictError("Invalid number", p);
            }
            // Without an exponent, scale is the fraction digit count (<= token
            // length); only rescan when an exponent or a length threshold can fail.
            if (hasExponent
                    || (maxNumberLength >= 0 && p - start > maxNumberLength)
                    || (maxNumberScale >= 0 && p - start > maxNumberScale)) {
                String violation = JqValues.numberLimitViolation(d, start, p,
                        maxNumberLength, maxNumberScale);
                if (violation != null) {
                    throw strictError(violation, p);
                }
            }
            boolean canon;
            if (hasExponent) {
                canon = false;
            } else if (!hasDot) {
                canon = intDigits <= 21 || hasAtMost20TrailingZeros(d, p);
            } else {
                int total = intDigits + fracDigits;
                canon = d[p - 1] != '0'
                        && (total <= 15
                                ? intDigits <= 7
                                : (fracDigits <= 20
                                        || d[intStart] != '0'
                                        || hasAtMost5LeadingFracZeros(d, p - fracDigits)));
            }
            if (!canon) {
                allCanonical = false;
                if (compactLayout) markDirty(numTapeIdx, false);
                return ~p;
            }
            return p;
        }

        /**
         * Single-pass lenient number scan (both compact and non-compact, issue
         * #348) that scans digits with one unsigned comparison per byte and
         * simultaneously verifies exact canonical serialization parity (matching
         * {@link JqValues#parseNumberBytes} + {@link ByteOutput#writeDouble} +
         * {@link JqNumber#appendToBytes}). Kept out-of-line (&gt; 325 B bytecode)
         * so C2 does not spill registers in {@code parseObjectNoDup} /
         * {@code parseArray}. Returns {@code endPos} ({@code >= 0}) for
         * {@code TAG_NUMBER_CANON}, or {@code ~endPos} ({@code < 0}) for
         * {@code TAG_NUMBER}.
         */
        private int scanNumberLenient(int start, int numTapeIdx) {
            int res = scanNumberFast(d, start, end);
            if (res >= 0) return res;
            return finishNumberLenient(start, res, numTapeIdx);
        }

        private int finishNumberLenient(int start, int res, int numTapeIdx) {
            if (res != Integer.MIN_VALUE) {
                if (compactLayout) markDirty(numTapeIdx, false);
                return res;
            }
            return scanNumberLenientSlow(start, numTapeIdx);
        }

        private int scanNumberLenientSlow(int start, int numTapeIdx) {
            final byte[] d = this.d;
            final int end = this.end;
            int p = start;
            byte b = d[p];
            if (b == '-') {
                if (++p >= end) {
                    disableCompact();
                    return ~p;
                }
                b = d[p];
            }
            int intStart = p;
            if (b == '0') {
                p++;
            } else if (Integer.compareUnsigned(b - '1', 8) <= 0) {
                p++;
                while (p < end && Integer.compareUnsigned(d[p] - '0', 9) <= 0) p++;
            } else {
                return ~scanLenientNonDigit(start, p, b, numTapeIdx);
            }
            int intDigits = p - intStart;
            if (p < end) {
                byte next = d[p];
                if (next != ',' && next != '}' && next != ']') {
                    if (next == '.') {
                        int fracStart = p + 1;
                        p = fracStart;
                        while (p < end && Integer.compareUnsigned(d[p] - '0', 9) <= 0) p++;
                        int fracDigits = p - fracStart;
                        if (fracDigits > 0 && (p >= end || d[p] == ',' || d[p] == '}' || d[p] == ']' || d[p] <= ' ')) {
                            int total = intDigits + fracDigits;
                            boolean nonCanon = d[p - 1] == '0'
                                    || (total <= 15
                                            ? intDigits > 7
                                            : (fracDigits > 20
                                                    && d[intStart] == '0'
                                                    && !hasAtMost5LeadingFracZeros(d, fracStart)));
                            if (nonCanon) {
                                if (compactLayout) markDirty(numTapeIdx, false);
                                return ~p;
                            }
                            return p;
                        }
                        return ~finishNonCanonicalLenientNumber(start, numTapeIdx);
                    }
                    if (next > ' ') {
                        return ~finishNonCanonicalLenientNumber(start, numTapeIdx);
                    }
                }
            }
            if (intDigits > 21 && !hasAtMost20TrailingZeros(d, p)) {
                if (compactLayout) markDirty(numTapeIdx, false);
                return ~p;
            }
            return p;
        }

        /**
         * True iff the valid RFC 8259 integer ending at {@code p} (with
         * {@code intDigits > 21}) has at most 20 trailing zeros — matching
         * {@link JqNumber#renderDeferred} / {@link ByteOutput#writeBigDecimal}.
         */
        private static boolean hasAtMost20TrailingZeros(byte[] d, int p) {
            if (d[p - 1] != '0') return true;
            int min = p - 21;
            for (int i = p - 2; i >= min; i--) {
                if (d[i] != '0') return true;
            }
            return false;
        }

        /**
         * True iff a {@code 0.<frac>} decimal with {@code fracDigits > 20} and
         * non-zero final digit has at most 5 leading fractional zeros
         * ({@code adjusted = -leadingFracZeros - 1 >= -6}), so
         * {@link java.math.BigDecimal#toString()} renders in plain notation.
         */
        private static boolean hasAtMost5LeadingFracZeros(byte[] d, int fracStart) {
            return d[fracStart] != '0'
                    || d[fracStart + 1] != '0'
                    || d[fracStart + 2] != '0'
                    || d[fracStart + 3] != '0'
                    || d[fracStart + 4] != '0'
                    || d[fracStart + 5] != '0';
        }

        private int scanLenientNonDigit(int start, int litPos, byte litFirst, int numTapeIdx) {
            if (litFirst == 'N' || litFirst == 'I') {
                return scanLenientSpecial(litPos, litFirst, numTapeIdx);
            }
            return finishNonCanonicalLenientNumber(start, numTapeIdx);
        }

        private int scanLenientSpecial(int litPos, byte litFirst, int numTapeIdx) {
            final byte[] d = this.d;
            final int end = this.end;
            if (litFirst == 'N') {
                int numEnd = Math.min(litPos + 3, end);
                if (litPos + 3 <= end && d[litPos + 1] == 'a' && d[litPos + 2] == 'N') {
                    markDirty(numTapeIdx, false);
                } else {
                    disableCompact();
                }
                return numEnd;
            }
            int numEnd = Math.min(litPos + 8, end);
            if (litPos + 8 <= end && d[litPos + 1] == 'n' && d[litPos + 2] == 'f'
                    && d[litPos + 3] == 'i' && d[litPos + 4] == 'n' && d[litPos + 5] == 'i'
                    && d[litPos + 6] == 't' && d[litPos + 7] == 'y') {
                markDirty(numTapeIdx, false);
            } else {
                disableCompact();
            }
            return numEnd;
        }

        private int finishNonCanonicalLenientNumber(int start, int numTapeIdx) {
            int numEnd = TapeParser.scanNumberLenient(d, start, end);
            if (numEnd == start) {
                disableCompact();
            } else {
                markDirty(numTapeIdx, false);
            }
            return numEnd;
        }

        private IllegalArgumentException invalidNumberError(int p) {
            byte b = d[p];
            if (b == 'N') return strictError("NaN is not valid JSON", p);
            if (b == 'I') return strictError("Infinity is not valid JSON", p);
            return strictError("Invalid number", p);
        }

        // ------------------------------------------------------------------
        // Strict duplicate key helpers (zero String alloc for clean keys)
        // ------------------------------------------------------------------

        private int[] checkoutLinearKeys(int depth) {
            if (depth >= 32) return new int[DUP_LINEAR_MAX];
            if (linearKeyScratch == null) {
                linearKeyScratch = new int[depth < 8 ? 8 : 32][];
            } else if (depth >= linearKeyScratch.length) {
                linearKeyScratch = Arrays.copyOf(linearKeyScratch, 32);
            }
            int[] arr = linearKeyScratch[depth];
            if (arr == null) {
                arr = new int[DUP_LINEAR_MAX];
                linearKeyScratch[depth] = arr;
            }
            return arr;
        }

        private int[] initLinearFp2(int depth, long[] tape, int[] linearKeys) {
            int[] fp = checkoutLinearFp(depth);
            for (int i = 0; i < 2; i++) {
                fp[i] = keyFingerprintAt(tape, linearKeys[i]);
            }
            return fp;
        }

        private int[] checkoutLinearFp(int depth) {
            if (depth >= 32) return new int[DUP_LINEAR_MAX];
            if (linearFpScratch == null) {
                linearFpScratch = new int[depth < 8 ? 8 : 32][];
            } else if (depth >= linearFpScratch.length) {
                linearFpScratch = Arrays.copyOf(linearFpScratch, 32);
            }
            int[] arr = linearFpScratch[depth];
            if (arr == null) {
                arr = new int[DUP_LINEAR_MAX];
                linearFpScratch[depth] = arr;
            }
            return arr;
        }

        private long[] promoteDupTable(int depth, int[] linearKeys, int count,
                                       int newKeyIdx, long[] tape) {
            long[] slots = null;
            if (depth < 32 && dupTableScratch != null && dupTableScratch[depth] != null) {
                slots = dupTableScratch[depth];
                dupTableScratch[depth] = null;
                Arrays.fill(slots, 0L);
            }
            if (slots == null) slots = new long[128];
            int mask = slots.length - 1;
            for (int i = 0; i < count; i++) {
                int kIdx = linearKeys[i];
                int h = hashKeyAt(tape, kIdx);
                int s = h & mask;
                while (slots[s] != 0) s = (s + 1) & mask;
                slots[s] = ((long) h << 32) | (kIdx + 1);
            }
            int h = hashKeyAt(tape, newKeyIdx);
            int s = h & mask;
            while (slots[s] != 0) s = (s + 1) & mask;
            slots[s] = ((long) h << 32) | (newKeyIdx + 1);
            return slots;
        }

        private long[] growDupSlots(long[] old, long[] tape) {
            long[] grown = new long[old.length * 2];
            int mask = grown.length - 1;
            for (long entry : old) {
                if (entry == 0) continue;
                int h = (int) (entry >>> 32);
                int s = h & mask;
                while (grown[s] != 0) s = (s + 1) & mask;
                grown[s] = entry;
            }
            return grown;
        }

        private void retainDupTable(int depth, long[] slots, int count) {
            if (depth >= 32 || slots.length > 4096 || slots.length > Math.max(128, count * 4)) {
                return;
            }
            if (dupTableScratch == null) dupTableScratch = new long[32][];
            dupTableScratch[depth] = slots;
        }

        private void ensureExemptArrays(int depth) {
            if (prevExemptKeysByDepth == null) {
                int cap = depth < 8 ? 8 : 32;
                prevExemptKeysByDepth = new int[cap][];
                prevExemptCountByDepth = new int[cap];
            } else if (depth >= prevExemptKeysByDepth.length) {
                prevExemptKeysByDepth = Arrays.copyOf(prevExemptKeysByDepth, 32);
                prevExemptCountByDepth = Arrays.copyOf(prevExemptCountByDepth, 32);
            }
        }

        /** O(1) swap of already-collected linear key indices into {@code prevExemptKeysByDepth}. */
        private void saveLinearExemptShape(int depth, int[] keys, int count) {
            ensureExemptArrays(depth);
            int[] prev = prevExemptKeysByDepth[depth];
            if (prev == null || prev.length < DUP_LINEAR_MAX || prev.length > 256) {
                prev = new int[DUP_LINEAR_MAX];
            }
            prevExemptKeysByDepth[depth] = keys;
            prevExemptCountByDepth[depth] = count;
            linearKeyScratch[depth] = prev;
        }

        /** Record the tape indices of a completed duplicate-free wide object's keys at {@code depth}. */
        private void rememberExemptShape(int depth, long[] tape, int headerIdx, int endIdx, int count) {
            ensureExemptArrays(depth);
            int[] arr = prevExemptKeysByDepth[depth];
            if (arr == null || arr.length < count) {
                arr = new int[count];
                prevExemptKeysByDepth[depth] = arr;
            }
            int out = 0;
            int i = headerIdx + 1;
            while (i < endIdx && out < count) {
                arr[out++] = i;
                int valIdx = skip(tape, i);
                i = skip(tape, valIdx);
            }
            prevExemptCountByDepth[depth] = out;
        }

        /** Recover this object's prior key tape indices and fingerprints on divergence. */
        private int[] fillOwnKeysFromTape(int depth, long[] tape, int headerIdx, int stopBeforeKeyIdx,
                                          int[] linearKeys, int count) {
            int[] linearFp = checkoutLinearFp(depth);
            int out = 0;
            int i = headerIdx + 1;
            while (i < stopBeforeKeyIdx && out < count) {
                linearKeys[out] = i;
                linearFp[out] = keyFingerprintAt(tape, i);
                out++;
                int valIdx = skip(tape, i);
                i = skip(tape, valIdx);
            }
            return linearFp;
        }

        /** Bulk-build a duplicate hash table from this object's own prior keys on late divergence. */
        private long[] promoteFromTape(int depth, long[] tape, int headerIdx,
                                       int stopBeforeKeyIdx, int count) {
            int cap = 128;
            while (cap * 3 <= count * 4) cap <<= 1;
            long[] slots = null;
            if (depth < 32 && dupTableScratch != null && dupTableScratch[depth] != null
                    && dupTableScratch[depth].length >= cap) {
                slots = dupTableScratch[depth];
                dupTableScratch[depth] = null;
                Arrays.fill(slots, 0L);
            }
            if (slots == null) slots = new long[cap];
            int mask = slots.length - 1;
            int i = headerIdx + 1;
            while (i < stopBeforeKeyIdx) {
                int h = hashKeyAt(tape, i);
                int s = h & mask;
                while (slots[s] != 0) s = (s + 1) & mask;
                slots[s] = ((long) h << 32) | (i + 1);
                int valIdx = skip(tape, i);
                i = skip(tape, valIdx);
            }
            return slots;
        }

        private int keyFingerprintAt(long[] tape, int keyIdx) {
            int tag = effectiveTag(tape, keyIdx);
            int start = rangeStart(tape, keyIdx);
            int len = rangeLen(tape, keyIdx);
            if (tag == TAG_STRING_CLEAN) {
                return keyFingerprint(d, start, len, end);
            }
            byte[] decoded = decodeKeyBytes(start, len);
            return keyFingerprint(decoded, 0, decoded.length, decoded.length);
        }

        private int hashKeyAt(long[] tape, int keyIdx) {
            int tag = effectiveTag(tape, keyIdx);
            int start = rangeStart(tape, keyIdx);
            int len = rangeLen(tape, keyIdx);
            if (tag == TAG_STRING_CLEAN) {
                return hashBytes(d, start, len, end);
            }
            byte[] decoded = decodeKeyBytes(start, len);
            return hashBytes(decoded, 0, decoded.length, decoded.length);
        }

        private boolean matchesExemptPrefix2(long[] tape, byte[] d, int end,
                                             int[] exemptKeys, int[] linearKeys) {
            for (int i = 0; i < 2; i++) {
                if (!keysEqual(tape, d, end, exemptKeys[i], linearKeys[i])) return false;
            }
            return true;
        }

        private boolean keyMatches(long[] tape, byte[] d, int end,
                                   int existingIdx, int kStart, int kLen, int keyTapeIdx) {
            long w1 = tape[existingIdx];
            if (kLen < 0 || (int) (w1 >>> 60) != TAG_STRING_CLEAN) {
                return keysEqualSlow(tape, existingIdx, keyTapeIdx);
            }
            if ((int) (w1 & MASK_29) != kLen) return false;
            if (kLen == 0) return true;
            int s1 = (int) ((w1 >>> 29) & MASK_31);
            if (kLen <= 16 && s1 + 8 <= end && kStart + 8 <= end) {
                long d0 = SwarUtil.loadLong(d, s1) ^ SwarUtil.loadLong(d, kStart);
                if (kLen <= 8) {
                    return (d0 & (-1L >>> (64 - (kLen << 3)))) == 0;
                }
                long d1 = SwarUtil.loadLong(d, s1 + kLen - 8) ^ SwarUtil.loadLong(d, kStart + kLen - 8);
                return (d0 | d1) == 0;
            }
            return bytesEqualLong(d, s1, kStart, kLen);
        }

        private boolean keysEqual(long[] tape, byte[] d, int end, int idx1, int idx2) {
            long w1 = tape[idx1];
            long w2 = tape[idx2];
            int t1 = (int) (w1 >>> 60);
            int t2 = (int) (w2 >>> 60);
            if (t1 == TAG_STRING_CLEAN && t2 == TAG_STRING_CLEAN) {
                int l1 = (int) (w1 & MASK_29);
                int l2 = (int) (w2 & MASK_29);
                if (l1 != l2) return false;
                if (l1 == 0) return true;
                int s1 = (int) ((w1 >>> 29) & MASK_31);
                int s2 = (int) ((w2 >>> 29) & MASK_31);
                if (l1 <= 16 && s1 + 8 <= end && s2 + 8 <= end) {
                    long d0 = SwarUtil.loadLong(d, s1) ^ SwarUtil.loadLong(d, s2);
                    if (l1 <= 8) {
                        return (d0 & (-1L >>> (64 - (l1 << 3)))) == 0;
                    }
                    long d1 = SwarUtil.loadLong(d, s1 + l1 - 8) ^ SwarUtil.loadLong(d, s2 + l1 - 8);
                    return (d0 | d1) == 0;
                }
                return bytesEqualLong(d, s1, s2, l1);
            }
            return keysEqualSlow(tape, idx1, idx2);
        }

        private boolean keysEqualSlow(long[] tape, int idx1, int idx2) {
            int t1 = effectiveTag(tape, idx1);
            int t2 = effectiveTag(tape, idx2);
            int s1 = rangeStart(tape, idx1), l1 = rangeLen(tape, idx1);
            int s2 = rangeStart(tape, idx2), l2 = rangeLen(tape, idx2);
            if (t1 == TAG_STRING_CLEAN && t2 == TAG_STRING_CLEAN) {
                return l1 == l2 && Arrays.equals(d, s1, s1 + l1, d, s2, s2 + l2);
            }
            // Compare decoded Java Strings rather than re-encoding UTF-8 bytes
            // so unpaired surrogates do not collapse to '?' and collide with
            // literal '?' keys.
            return decodeKeyString(t1, s1, l1).equals(decodeKeyString(t2, s2, l2));
        }

        private String decodeKeyString(int tag, int start, int len) {
            String raw = new String(d, start, len, StandardCharsets.UTF_8);
            return tag == TAG_STRING_CLEAN ? raw : JqString.unescapeJson(raw, 0, raw.length(), loneReplace);
        }

        private byte[] decodeKeyBytes(int start, int len) {
            String raw = new String(d, start, len, StandardCharsets.UTF_8);
            return JqString.unescapeJson(raw, 0, raw.length(), loneReplace).getBytes(StandardCharsets.UTF_8);
        }

        private IllegalArgumentException duplicateKeyError(long[] tape, int keyIdx, int keyByteStart) {
            int tag = effectiveTag(tape, keyIdx);
            int start = rangeStart(tape, keyIdx);
            int len = rangeLen(tape, keyIdx);
            String key = new String(d, start, len, StandardCharsets.UTF_8);
            if (tag == TAG_STRING_ESC) {
                key = JqString.unescapeJson(key, 0, key.length(), loneReplace);
            }
            return JsonDiagnostics.error(d, baseOffset, end, Math.min(keyByteStart, end),
                    JsonDiagnostics.formatDuplicateKey(key), null);
        }

        /**
         * Patch a duplicate entry under {@code DuplicatePolicy.KEEP_LAST}:
         * redirect the first-seen key's value slot to {@code newValIdx}
         * (preserving its original skip target so iteration advances past the
         * superseded subtree) and mark the duplicate key slot as
         * {@code TAG_SKIP} jumping past {@code newValEnd}.
         */
        private static void patchKeepLast(long[] tape, int origKeyIdx, int dupKeyIdx,
                                          int newValIdx, int newValEnd) {
            int origValIdx = skip(tape, origKeyIdx);
            int origSkip = skip(tape, origValIdx);
            tape[origValIdx] = packContainer(TAG_REDIRECT, newValIdx, origSkip);
            tape[dupKeyIdx] = packContainer(TAG_SKIP, 0, newValEnd);
        }
    }

    /**
     * Fast post-pass key-uniqueness verifier for clean-ASCII tapes built by
     * {@link JsonTapeParseKernel} under {@link ParseOptions.DuplicatePolicy#REJECT}.
     *
     * <p>Flat objects (no non-empty child containers:
     * {@code endIdx == objIdx + 1 + 2 * count}) address key {@code k} directly
     * at {@code objIdx + 1 + 2 * k} with zero {@code skip()} calls, comparing
     * against the previous flat object at the same depth via 64-bit word XOR.
     * Returns {@code false} on any duplicate (or unexpected non-clean key tag)
     * so {@link TapeParser} falls back to the scalar builder for the exact
     * positioned error.</p>
     */
    private static final class TapeUniqueVerifier {
        final byte[] d;
        final int end;
        final long[] tape;
        final boolean loneReplace;
        int[] prevFlatObjIdx;
        int[] prevFlatCount;
        int[] flatFp;
        int[][] prevNonFlatKeys;
        int[] prevNonFlatCount;
        int[][] linearKeyScratch;
        int[][] linearFpScratch;
        long[] dupSlots;

        TapeUniqueVerifier(byte[] d, int end, long[] tape, boolean loneReplace) {
            this.d = d;
            this.end = end;
            this.tape = tape;
            this.loneReplace = loneReplace;
        }

        boolean verify(int idx, int depth) {
            long w = tape[idx];
            int tag = (int) (w >>> 60);
            if (tag == TAG_OBJECT) return verifyObject(idx, w, depth);
            if (tag == TAG_ARRAY) return verifyArray(idx, w, depth);
            return true;
        }

        private boolean verifyChild(int valIdx, int childDepth) {
            long vw = tape[valIdx];
            int vTag = (int) (vw >>> 60);
            if (vTag == TAG_OBJECT) return verifyObject(valIdx, vw, childDepth);
            if (vTag == TAG_ARRAY) return verifyArray(valIdx, vw, childDepth);
            return true;
        }

        private boolean verifyArray(int arrIdx, long w, int depth) {
            final long[] tape = this.tape;
            int endIdx = (int) (w & MASK_30);
            int i = arrIdx + 1;
            while (i < endIdx) {
                long cw = tape[i];
                int cTag = (int) (cw >>> 60);
                if (cTag == TAG_OBJECT) {
                    if (!verifyObject(i, cw, depth + 1)) return false;
                } else if (cTag == TAG_ARRAY) {
                    if (!verifyArray(i, cw, depth + 1)) return false;
                }
                i = cTag >= TAG_OBJECT ? (int) (cw & MASK_30) : i + 1;
            }
            return true;
        }

        private boolean verifyObject(int objIdx, long w, int depth) {
            final long[] tape = this.tape;
            int count = (int) ((w >>> 30) & MASK_30);
            if (count == 0) return true;
            int endIdx = (int) (w & MASK_30);
            // Flat object fast path: every pair occupies exactly 2 tape words
            // (1-word key + 1-word leaf or empty container) -> no child
            // recursion and O(1) key indexing at objIdx + 1 + 2 * k.
            if (endIdx == objIdx + 1 + (count << 1)) {
                if (count == 1) {
                    return true;
                }
                if (count == 2) {
                    return !keysEqual(objIdx + 1, objIdx + 3);
                }
                if (depth < 32 && prevFlatCount != null && count <= prevFlatCount[depth]) {
                    int prevBase = prevFlatObjIdx[depth] + 1;
                    int curBase = objIdx + 1;
                    boolean match = true;
                    for (int k = 0; k < count; k++) {
                        if (!cleanKeysEqual(prevBase + (k << 1), curBase + (k << 1))) {
                            match = false;
                            break;
                        }
                    }
                    if (match) return true;
                }
                boolean allClean = true;
                if (count == 3) {
                    int b = objIdx + 1;
                    if (keysEqual(b, b + 2) || keysEqual(b, b + 4) || keysEqual(b + 2, b + 4)) {
                        return false;
                    }
                    allClean = ((int) (tape[b] >>> 60)) == TAG_STRING_CLEAN
                            && ((int) (tape[b + 2] >>> 60)) == TAG_STRING_CLEAN
                            && ((int) (tape[b + 4] >>> 60)) == TAG_STRING_CLEAN;
                } else if (count <= DUP_LINEAR_MAX) {
                    int[] fps = flatFp;
                    if (fps == null) {
                        fps = new int[DUP_LINEAR_MAX];
                        flatFp = fps;
                    }
                    int base = objIdx + 1;
                    for (int k = 0; k < count; k++) {
                        int ki = base + (k << 1);
                        long kw = tape[ki];
                        int fp;
                        if (((int) (kw >>> 60)) == TAG_STRING_CLEAN) {
                            fp = keyFingerprint(d, (int) ((kw >>> 29) & MASK_31), (int) (kw & MASK_29), end);
                        } else {
                            allClean = false;
                            fp = keyFingerprintEsc(kw);
                        }
                        int hit = findFpIndex(fps, k, fp);
                        if (hit >= 0) {
                            for (int j = hit; j < k; j++) {
                                if (fps[j] == fp && keysEqual(base + (j << 1), ki)) return false;
                            }
                        }
                        fps[k] = fp;
                    }
                } else {
                    int hr = verifyFlatHash(objIdx + 1, count);
                    if (hr < 0) return false;
                    allClean = hr != 0;
                }
                if (allClean && depth < 32) {
                    if (prevFlatObjIdx == null) {
                        prevFlatObjIdx = new int[32];
                        prevFlatCount = new int[32];
                    }
                    prevFlatObjIdx[depth] = objIdx;
                    prevFlatCount[depth] = count;
                }
                return true;
            }
            if (count <= DUP_LINEAR_MAX) {
                return verifyNonFlatLinear(objIdx, endIdx, count, depth);
            }
            return verifyNonFlatWide(objIdx, endIdx, count, depth);
        }

        /**
         * Single-pass verification for non-flat objects up to {@link #DUP_LINEAR_MAX}
         * keys: zero-alloc fast paths for {@code count == 1} and {@code count == 2},
         * per-depth exempt-shape prefix matching, and 32-bit key fingerprints to
         * avoid quadratic byte comparisons.
         */
        private boolean verifyNonFlatLinear(int objIdx, int endIdx, int count, int depth) {
            final long[] tape = this.tape;
            if (count == 1) {
                return verifyChild(objIdx + 2, depth + 1);
            }
            if (count == 2) {
                int k0 = objIdx + 1;
                int v0 = k0 + 1;
                int k1 = skip(tape, v0);
                if (keysEqual(k0, k1)) return false;
                return verifyChild(v0, depth + 1) && verifyChild(k1 + 1, depth + 1);
            }
            int i = objIdx + 1;
            int seen = 0;
            int[] prevKeys = null;
            if (depth < 32 && prevNonFlatCount != null && count <= prevNonFlatCount[depth]) {
                prevKeys = prevNonFlatKeys[depth];
                if (cleanKeysEqual(prevKeys[0], i)) {
                    int v0 = i + 1;
                    if (!verifyChild(v0, depth + 1)) return false;
                    i = skip(tape, v0);
                    seen = 1;
                    while (i < endIdx && seen < count && cleanKeysEqual(prevKeys[seen], i)) {
                        int valIdx = i + 1;
                        if (!verifyChild(valIdx, depth + 1)) return false;
                        i = skip(tape, valIdx);
                        seen++;
                    }
                    if (i >= endIdx && seen == count) return true;
                }
            }
            int[] keys = checkoutLinearKeys(depth);
            int[] fps = checkoutLinearFp(depth);
            for (int j = 0; j < seen; j++) {
                int kj = prevKeys[j];
                keys[j] = kj;
                long kw = tape[kj];
                fps[j] = keyFingerprint(d, (int) ((kw >>> 29) & MASK_31), (int) (kw & MASK_29), end);
            }
            boolean allClean = true;
            while (i < endIdx) {
                long kw = tape[i];
                int fp;
                if (((int) (kw >>> 60)) == TAG_STRING_CLEAN) {
                    fp = keyFingerprint(d, (int) ((kw >>> 29) & MASK_31), (int) (kw & MASK_29), end);
                } else {
                    allClean = false;
                    fp = keyFingerprintEsc(kw);
                }
                int hit = findFpIndex(fps, seen, fp);
                if (hit >= 0) {
                    for (int j = hit; j < seen; j++) {
                        if (fps[j] == fp && keysEqual(keys[j], i)) return false;
                    }
                }
                if (seen < keys.length) {
                    keys[seen] = i;
                    fps[seen] = fp;
                    seen++;
                }
                int valIdx = i + 1;
                if (!verifyChild(valIdx, depth + 1)) return false;
                i = skip(tape, valIdx);
            }
            if (allClean && depth < 32 && seen == count) {
                saveNonFlatKeys(depth, keys, count);
            }
            return true;
        }

        private int[] checkoutLinearKeys(int depth) {
            if (depth >= 32) return new int[DUP_LINEAR_MAX];
            if (linearKeyScratch == null) linearKeyScratch = new int[32][];
            int[] arr = linearKeyScratch[depth];
            if (arr == null) {
                arr = new int[DUP_LINEAR_MAX];
                linearKeyScratch[depth] = arr;
            }
            return arr;
        }

        private int[] checkoutLinearFp(int depth) {
            if (depth >= 32) return new int[DUP_LINEAR_MAX];
            if (linearFpScratch == null) linearFpScratch = new int[32][];
            int[] arr = linearFpScratch[depth];
            if (arr == null) {
                arr = new int[DUP_LINEAR_MAX];
                linearFpScratch[depth] = arr;
            }
            return arr;
        }

        private void saveNonFlatKeys(int depth, int[] keys, int count) {
            if (prevNonFlatKeys == null) {
                prevNonFlatKeys = new int[32][];
                prevNonFlatCount = new int[32];
            }
            int[] prev = prevNonFlatKeys[depth];
            if (prev == null) prev = new int[DUP_LINEAR_MAX];
            prevNonFlatKeys[depth] = keys;
            prevNonFlatCount[depth] = count;
            linearKeyScratch[depth] = prev;
        }

        private boolean verifyNonFlatWide(int objIdx, int endIdx, int count, int depth) {
            final long[] tape = this.tape;
            int cap = 128;
            while (cap * 3 <= count * 4) cap <<= 1;
            long[] slots = checkoutDupSlots(cap);
            int mask = cap - 1;
            int firstChild = -1;
            int lastChild = -1;
            int i = objIdx + 1;
            while (i < endIdx) {
                int h = hashKey(i);
                int s = h & mask;
                while (true) {
                    long entry = slots[s];
                    if (entry == 0) {
                        slots[s] = ((long) h << 32) | (i + 1);
                        break;
                    }
                    int existing = (int) entry - 1;
                    if ((int) (entry >>> 32) == h && keysEqual(existing, i)) return false;
                    s = (s + 1) & mask;
                }
                int valIdx = i + 1;
                long vw = tape[valIdx];
                int vTag = (int) (vw >>> 60);
                if (vTag == TAG_OBJECT || vTag == TAG_ARRAY) {
                    int next = (int) (vw & MASK_30);
                    if (next > valIdx + 1) {
                        if (firstChild < 0) firstChild = valIdx;
                        lastChild = valIdx;
                    }
                    i = next;
                } else {
                    i = vTag >= TAG_OBJECT ? (int) (vw & MASK_30) : valIdx + 1;
                }
            }
            return verifyNonFlatChildren(firstChild, lastChild, depth + 1);
        }

        private boolean verifyNonFlatChildren(int firstChild, int lastChild, int childDepth) {
            if (firstChild < 0) return true;
            if (firstChild == lastChild) return verifyChild(firstChild, childDepth);
            final long[] tape = this.tape;
            int valIdx = firstChild;
            while (true) {
                long vw = tape[valIdx];
                int vTag = (int) (vw >>> 60);
                if (vTag == TAG_OBJECT) {
                    if (!verifyObject(valIdx, vw, childDepth)) return false;
                } else if (vTag == TAG_ARRAY) {
                    if (!verifyArray(valIdx, vw, childDepth)) return false;
                }
                if (valIdx == lastChild) return true;
                int nextKey = vTag >= TAG_OBJECT ? (int) (vw & MASK_30) : valIdx + 1;
                valIdx = nextKey + 1;
            }
        }

        private long[] checkoutDupSlots(int cap) {
            long[] slots = dupSlots;
            if (slots == null || slots.length < cap) {
                slots = new long[cap];
                dupSlots = slots;
            } else {
                Arrays.fill(slots, 0, cap, 0L);
            }
            return slots;
        }

        /** Returns -1 on duplicate, 0 if unique with escaped keys, 1 if unique and all keys clean. */
        private int verifyFlatHash(int base, int count) {
            final long[] tape = this.tape;
            int cap = 128;
            while (cap * 3 <= count * 4) cap <<= 1;
            long[] slots = checkoutDupSlots(cap);
            int mask = cap - 1;
            int allClean = 1;
            for (int k = 0; k < count; k++) {
                int ki = base + (k << 1);
                long kw = tape[ki];
                int h;
                if (((int) (kw >>> 60)) == TAG_STRING_CLEAN) {
                    h = hashBytes(d, (int) ((kw >>> 29) & MASK_31), (int) (kw & MASK_29), end);
                } else {
                    allClean = 0;
                    h = hashKeyEsc(kw);
                }
                int s = h & mask;
                while (true) {
                    long entry = slots[s];
                    if (entry == 0) {
                        slots[s] = ((long) h << 32) | (ki + 1);
                        break;
                    }
                    int existing = (int) entry - 1;
                    if ((int) (entry >>> 32) == h && keysEqual(existing, ki)) return -1;
                    s = (s + 1) & mask;
                }
            }
            return allClean;
        }

        private int hashKey(int idx) {
            long w = tape[idx];
            if (((int) (w >>> 60)) == TAG_STRING_CLEAN) {
                return hashBytes(d, (int) ((w >>> 29) & MASK_31), (int) (w & MASK_29), end);
            }
            return hashKeyEsc(w);
        }

        private int hashKeyEsc(long w) {
            byte[] decoded = decodeEscKeyBytes(w);
            return hashBytes(decoded, 0, decoded.length, decoded.length);
        }

        private int keyFingerprintEsc(long w) {
            byte[] decoded = decodeEscKeyBytes(w);
            return keyFingerprint(decoded, 0, decoded.length, decoded.length);
        }

        private byte[] decodeEscKeyBytes(long w) {
            int s = (int) ((w >>> 29) & MASK_31);
            int l = (int) (w & MASK_29);
            String raw = new String(d, s, l, StandardCharsets.UTF_8);
            return JqString.unescapeJson(raw, 0, raw.length(), loneReplace).getBytes(StandardCharsets.UTF_8);
        }

        private String decodeKeyString(long w) {
            int tag = (int) (w >>> 60);
            int s = (int) ((w >>> 29) & MASK_31);
            int l = (int) (w & MASK_29);
            String raw = new String(d, s, l, StandardCharsets.UTF_8);
            return tag == TAG_STRING_CLEAN ? raw : JqString.unescapeJson(raw, 0, raw.length(), loneReplace);
        }

        private boolean keysEqual(int idx1, int idx2) {
            long w1 = tape[idx1];
            long w2 = tape[idx2];
            if (((int) (w1 >>> 60)) == TAG_STRING_CLEAN && ((int) (w2 >>> 60)) == TAG_STRING_CLEAN) {
                int l1 = (int) (w1 & MASK_29);
                int l2 = (int) (w2 & MASK_29);
                if (l1 != l2) return false;
                if (l1 == 0) return true;
                int s1 = (int) ((w1 >>> 29) & MASK_31);
                int s2 = (int) ((w2 >>> 29) & MASK_31);
                if (l1 <= 16 && s1 + 8 <= end && s2 + 8 <= end) {
                    long d0 = SwarUtil.loadLong(d, s1) ^ SwarUtil.loadLong(d, s2);
                    if (l1 <= 8) {
                        return (d0 & (-1L >>> (64 - (l1 << 3)))) == 0;
                    }
                    long d1 = SwarUtil.loadLong(d, s1 + l1 - 8) ^ SwarUtil.loadLong(d, s2 + l1 - 8);
                    return (d0 | d1) == 0;
                }
                return bytesEqualLong(d, s1, s2, l1);
            }
            return decodeKeyString(w1).equals(decodeKeyString(w2));
        }

        private boolean cleanKeysEqual(int idx1, int idx2) {
            long w1 = tape[idx1];
            long w2 = tape[idx2];
            if ((int) (w1 >>> 60) != TAG_STRING_CLEAN || (int) (w2 >>> 60) != TAG_STRING_CLEAN) {
                return false;
            }
            int l1 = (int) (w1 & MASK_29);
            int l2 = (int) (w2 & MASK_29);
            if (l1 != l2) return false;
            if (l1 == 0) return true;
            int s1 = (int) ((w1 >>> 29) & MASK_31);
            int s2 = (int) ((w2 >>> 29) & MASK_31);
            if (l1 <= 16 && s1 + 8 <= end && s2 + 8 <= end) {
                long d0 = SwarUtil.loadLong(d, s1) ^ SwarUtil.loadLong(d, s2);
                if (l1 <= 8) {
                    return (d0 & (-1L >>> (64 - (l1 << 3)))) == 0;
                }
                long d1 = SwarUtil.loadLong(d, s1 + l1 - 8) ^ SwarUtil.loadLong(d, s2 + l1 - 8);
                return (d0 | d1) == 0;
            }
            return bytesEqualLong(d, s1, s2, l1);
        }
    }
}
