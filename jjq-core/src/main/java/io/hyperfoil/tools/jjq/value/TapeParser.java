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
    private static final int DUP_SLOTS32_MAX = 65_535;
    private static final int EXEMPT_DEPTH_MAX = 32;
    private static final int EXEMPT_WAYS = 4;
    private static final int MASK_29_INT = (1 << 29) - 1;
    private static final int MASK_31_INT = 0x7FFF_FFFF;
    private static final long TAG_AND_LEN_MASK = 0xF000_0000_1FFF_FFFFL;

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
            JqDocument fast = tryVectorParse(kernel, d, offset, length, false, false, false, false,
                    JqValues.MAX_PARSE_DEPTH, ParseOptions.BomPolicy.STRIP, -1, -1, -1, -1);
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
        return tryVectorParse(kernel, d, offset, length, false, true, false, false,
                JqValues.MAX_PARSE_DEPTH, ParseOptions.BomPolicy.STRIP, -1, -1, -1, -1);
    }

    static JqDocument parseStrict(byte[] d, int offset, int length, ParseOptions options) {
        // Under TRUST_UNIQUE or REJECT, try the single-pass SIMD kernel BEFORE
        // Utf8.validate: a non-null kernel result proves strict grammar AND UTF-8
        // validity in one pass. Under REJECT, TapeUniqueVerifier then checks
        // object key uniqueness directly on the tape (skipped when no object has
        // >= 2 keys); any duplicate falls through to the scalar Builder for the
        // exact positioned error.
        ParseOptions.DuplicatePolicy dupPolicy = options.duplicatePolicy();
        if (dupPolicy == ParseOptions.DuplicatePolicy.TRUST_UNIQUE
                || dupPolicy == ParseOptions.DuplicatePolicy.REJECT) {
            JsonTapeParseKernel kernel = TAPE_KERNEL;
            if (kernel != null && kernel.isEnabled()) {
                // VectorTapeParseKernel rejects all control bytes (< 0x20, including 0x00)
                // everywhere inside strings and only skips JSON whitespace outside strings,
                // so a non-null result already proves NulPolicy.REJECT without an upfront scan.
                boolean loneReplace = options.loneSurrogatePolicy() == ParseOptions.LoneSurrogatePolicy.REPLACE;
                boolean verifyUnique = dupPolicy == ParseOptions.DuplicatePolicy.REJECT;
                JqDocument fast = tryVectorParse(kernel, d, offset, length, true, true, loneReplace, verifyUnique,
                        options.maxDepth(), options.bomPolicy(),
                        options.maxNumberLength(), options.maxNumberScale(),
                        options.maxStringLength(), options.maxKeyLength());
                if (fast != null) {
                    return fast;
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
                boolean verifyUnique = dupPolicy == ParseOptions.DuplicatePolicy.REJECT;
                JqDocument fast = tryVectorParse(kernel, d, 0, d.length, true, true, loneReplace, verifyUnique,
                        options.maxDepth(), options.bomPolicy(),
                        options.maxNumberLength(), options.maxNumberScale(),
                        options.maxStringLength(), options.maxKeyLength());
                if (fast != null) {
                    return fast;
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
                                             int offset, int length, boolean strict, boolean strictRoute,
                                             boolean loneReplace,
                                             boolean verifyUnique, int maxDepth, ParseOptions.BomPolicy bomPolicy,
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
                maxNumberLength, maxNumberScale, maxStringLength, maxKeyLength,
                strictRoute, verifyUnique);
        if (res == null) return null;
        if (verifyUnique && res.hasMultiKeyObject()
                && !new TapeUniqueVerifier(d, end, res.tape(), loneReplace, kernel).verify(0, 0)) {
            return null;
        }
        return new JqDocument(d, offset, length, res.tape(), res.size(), loneReplace, strict,
                p, res.valueEnd(), res.compactLayout(), res.dirtyTokens(), res.dirtyCount(),
                KEYS_CLEAN, res.allCanonical(), false);
    }

    /**
     * Count JSON structural bytes ({@code ','}, {@code ':'}, {@code '{'},
     * {@code '['}) across an 8-byte-aligned window {@code [off, off + bytes)}
     * using borrow-free SWAR byte-equality masks.
     *
     * <p>For any valid JSON document, the exact tape slot count satisfies
     * {@code ti == 1 + count(',') + count(':') + count('{') + count('[') - emptyContainers}
     * (with structural bytes inside string literals only overestimating,
     * never underestimating). Folding {@code '['} ({@code 0x5B}) and
     * {@code '{'} ({@code 0x7B}) via {@code | 0x20} reduces the 4 byte
     * matches to 3, and the {@code ((x & 0x7F..) + 0x7F..) | x} idiom is
     * strictly carry-free across byte lanes (so adjacent {@code ",-"} in
     * negative number arrays cannot borrow-contaminate the count).</p>
     */
    static int countStructRange(byte[] d, int off, int bytes) {
        int hits = 0;
        int end = off + bytes;
        for (int p = off; p < end; p += 8) {
            long w = SwarUtil.loadLong(d, p);
            long x1 = w ^ 0x2C2C_2C2C_2C2C_2C2CL; // ','
            long x2 = w ^ 0x3A3A_3A3A_3A3A_3A3AL; // ':'
            long x3 = (w | 0x2020_2020_2020_2020L) ^ 0x7B7B_7B7B_7B7B_7B7BL; // '[' or '{'
            long s1 = ((x1 & 0x7F7F_7F7F_7F7F_7F7FL) + 0x7F7F_7F7F_7F7F_7F7FL) | x1;
            long s2 = ((x2 & 0x7F7F_7F7F_7F7F_7F7FL) + 0x7F7F_7F7F_7F7F_7F7FL) | x2;
            long s3 = ((x3 & 0x7F7F_7F7F_7F7F_7F7FL) + 0x7F7F_7F7F_7F7F_7F7FL) | x3;
            hits += Long.bitCount(~(s1 & s2 & s3) & 0x8080_8080_8080_8080L);
        }
        return hits;
    }

    /**
     * Adaptive initial {@code long[]} tape capacity (issue #385):
     * <ul>
     *   <li>Small inputs ({@code < 2 KiB}): static {@code (length >>> 3) + (length >>> 4) + 8}
     *       (~5.3 B/slot + 8-slot guard, floor 16) avoids {@code Arrays.copyOf}
     *       on dense payloads without extra probing overhead.</li>
     *   <li>Medium inputs ({@code 2 KiB .. 32 KiB}): single contiguous 1 KiB prefix
     *       SWAR structural probe ({@code * 1.25}, clamped to {@code [length >>> 4, length >>> 2]}),
     *       staying sequential so cold-DRAM buffers suffer zero strided cache misses
     *       while warming the exact prefix the parser reads first.</li>
     *   <li>Large inputs ({@code >= 32 KiB}): 8 evenly spaced 128 B windows (1 KiB total)
     *       probed with the same SWAR structural counter ({@code * 1.25}, clamped to
     *       {@code [length >>> 5, length >>> 2]}), eliminating {@code Arrays.copyOf} on
     *       dense numeric/Horreum runs without 2× over-allocation on sparse payloads.</li>
     * </ul>
     */
    static int initialTapeCap(byte[] d, int offset, int length) {
        if (length < 2048) {
            return Math.max(16, (length >>> 3) + (length >>> 4) + 8);
        }
        if (length < 32768) {
            int hits = countStructRange(d, offset, 1024);
            long est = ((long) (hits * 5L) * length) >>> 12;
            int cap = (int) Math.min(length >>> 2, est + 32L);
            return Math.max(length >>> 4, cap);
        }
        int step = (length - 128) >>> 3;
        int pos = offset + (step >>> 1);
        int hits = 0;
        for (int c = 0; c < 8; c++, pos += step) {
            hits += countStructRange(d, pos, 128);
        }
        long est = ((long) (hits * 5L) * length) >>> 12;
        int cap = (int) Math.min(length >>> 2, est + 32L);
        return Math.max(length >>> 5, cap);
    }

    private static int skipWs(byte[] d, int p, int end) {
        while (p < end) {
            byte b = d[p];
            if (b != ' ' && b != '\n' && b != '\r' && b != '\t') break;
            p++;
        }
        return p;
    }

    /** Lookup table for the 7 canonical JSON single-char escapes ({@code \" \\ \b \f \n \r \t}). */
    private static final byte[] CANON_ESC = new byte[256];
    static {
        CANON_ESC['"'] = 1;
        CANON_ESC['\\'] = 1;
        CANON_ESC['b'] = 1;
        CANON_ESC['f'] = 1;
        CANON_ESC['n'] = 1;
        CANON_ESC['r'] = 1;
        CANON_ESC['t'] = 1;
    }

    /**
     * SWAR clean-string scan starting after opening quote. Returns closing
     * quote offset (>= 0), {@code ~backslashPos} (< 0, != MIN_VALUE) when an
     * escape is encountered, or {@link Integer#MIN_VALUE} on EOF.
     *
     * <p>Because bit 7 of {@code '"'} ({@code 0x22}) and {@code '\\'} ({@code 0x5C})
     * is zero, {@code ~q & 0x80 == ~b & 0x80 == ~word & 0x80}; factoring out a
     * single {@code & ~word} avoids C2 synthesizing extra {@code word ^ ~0x22..}
     * and {@code word ^ ~0x5C..} {@code movabs} constants (issue #382).</p>
     */
    private static int scanCleanString(byte[] d, int start, int end) {
        int p = start;
        while (p + 8 <= end) {
            long word = SwarUtil.loadLong(d, p);
            long qHit = (word ^ SwarUtil.QUOTE_PATTERN) - 0x0101_0101_0101_0101L;
            long bHit = (word ^ SwarUtil.BACKSLASH_PATTERN) - 0x0101_0101_0101_0101L;
            long hit = (qHit | bHit) & ~word & 0x8080_8080_8080_8080L;
            if (hit != 0L) {
                p += SwarUtil.getIndex(hit);
                return (bHit & (hit & -hit)) == 0L ? p : ~p;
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
     * Single-pass SWAR clean-key scanner for non-compact documents (issues #332, #379, #382):
     * fuses printable-ASCII ({@code 0x20..0x7F}) checking with {@code '"'} and
     * {@code '\\'} detection in 9 ALU ops and 5 constants. Because {@code | word}
     * unconditionally flags every non-ASCII byte ({@code >= 0x80}) as {@code bad},
     * neither {@code & ~q} nor {@code & ~b} is needed (eliminating C2's extra
     * {@code word ^ ~0x22..} and {@code word ^ ~0x5C..} {@code movabs} constants).
     * Returns closing quote offset ({@code >= 0}) when every key byte is
     * printable ASCII without escapes, {@code ~hitPos} ({@code < 0, != MIN_VALUE})
     * on the first escape, control byte, or non-ASCII byte, or
     * {@link Integer#MIN_VALUE} on EOF.
     */
    private static int scanCleanKey(byte[] d, int start, int end) {
        int p = start;
        while (p + 8 <= end) {
            long word = SwarUtil.loadLong(d, p);
            long qHit = (word ^ SwarUtil.QUOTE_PATTERN) - 0x0101_0101_0101_0101L;
            long bad = ((word ^ SwarUtil.BACKSLASH_PATTERN) - 0x0101_0101_0101_0101L)
                    | (word - 0x2020_2020_2020_2020L)
                    | word;
            long hit = (qHit | bad) & 0x8080_8080_8080_8080L;
            if (hit != 0L) {
                p += SwarUtil.getIndex(hit);
                return (bad & (hit & -hit)) == 0L ? p : ~p;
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
     * and strict modes (issues #376, #380). Kept compact (&lt; 325 B bytecode) so
     * HotSpot C2 inlines it into {@code parseObject*} and {@code parseArray},
     * eliminating call-boundary register spills across container loops. Callers
     * pass the already-loaded first byte {@code first} (guaranteed {@code '0'..'9'}
     * or {@code '-'}). Testing {@code first > '0'} handles positive non-zero
     * numbers in a single branch, bypassing both {@code '0'} and {@code '-'};
     * handles 1..16 integer digits inline and delegates negative numbers,
     * fractions, and exponents to compact helpers.
     */
    private static int scanNumberFast(byte[] d, int start, int end, byte first) {
        int p = start;
        byte next;
        if (first > '0') {
            if (p + 9 > end) return Integer.MIN_VALUE;
            p++;
            long w = SwarUtil.loadLong(d, p);
            long nonDigit = SwarUtil.nonDigitMask(w);
            if (nonDigit == 0L) {
                p += 8;
                if (p + 8 > end) return Integer.MIN_VALUE;
                w = SwarUtil.loadLong(d, p);
                nonDigit = SwarUtil.nonDigitMask(w);
                if (nonDigit == 0L) return Integer.MIN_VALUE;
            }
            int shift = Long.numberOfTrailingZeros(nonDigit) & ~7;
            p += shift >>> 3;
            next = (byte) (w >>> shift);
        } else if (first == '0') {
            if (p + 2 > end) return Integer.MIN_VALUE;
            next = d[++p];
        } else {
            return scanNegNumberFast(d, p, end);
        }
        if (next == ',' || next == '}' || next == ']') {
            return p; // 1..16 integer digits <= 21, always canonical
        }
        if (next == '.') {
            return scanFracFast(d, p - start, p + 1, end);
        }
        if (next <= ' ') {
            return p; // 1..16 integer digits <= 21, always canonical
        }
        if (next == 'e' || next == 'E') {
            return scanExponentFast(d, p + 1, end);
        }
        return Integer.MIN_VALUE;
    }

    /** Compact (&lt; 325 B bytecode) negative-number counterpart to {@link #scanNumberFast}. */
    private static int scanNegNumberFast(byte[] d, int start, int end) {
        int p = start + 1;
        if (p + 2 > end) return Integer.MIN_VALUE;
        byte b = d[p];
        int intStart = p;
        byte next;
        if (b > '0') {
            if (b > '9' || p + 9 > end) return Integer.MIN_VALUE;
            p++;
            long w = SwarUtil.loadLong(d, p);
            long nonDigit = SwarUtil.nonDigitMask(w);
            if (nonDigit == 0L) {
                p += 8;
                if (p + 8 > end) return Integer.MIN_VALUE;
                w = SwarUtil.loadLong(d, p);
                nonDigit = SwarUtil.nonDigitMask(w);
                if (nonDigit == 0L) return Integer.MIN_VALUE;
            }
            int shift = Long.numberOfTrailingZeros(nonDigit) & ~7;
            p += shift >>> 3;
            next = (byte) (w >>> shift);
        } else if (b == '0') {
            next = d[++p];
        } else {
            return Integer.MIN_VALUE;
        }
        if (next == ',' || next == '}' || next == ']') {
            return p;
        }
        if (next == '.') {
            return scanFracFast(d, p - intStart, p + 1, end);
        }
        if (next <= ' ') {
            return p;
        }
        if (next == 'e' || next == 'E') {
            return scanExponentFast(d, p + 1, end);
        }
        return Integer.MIN_VALUE;
    }

    /**
     * Compact (&lt; 325 B bytecode) 1-word SWAR fraction scanner (1..7 fraction
     * digits) for {@link #scanNumberFast}; delegates 8..15 fraction digits to
     * {@link #scanNumberFastWideFrac}.
     */
    private static int scanFracFast(byte[] d, int intDigits, int fracStart, int end) {
        if (fracStart + 8 > end) return Integer.MIN_VALUE;
        long w = SwarUtil.loadLong(d, fracStart);
        long nonDigit = SwarUtil.nonDigitMask(w);
        if (nonDigit == 0L) {
            return scanNumberFastWideFrac(d, intDigits, fracStart + 8, end, w);
        }
        int shift = Long.numberOfTrailingZeros(nonDigit) & ~7;
        int fracDigits = shift >>> 3;
        if (fracDigits == 0) return Integer.MIN_VALUE;
        int p = fracStart + fracDigits;
        int pair = (int) (w >>> (shift - 8));
        byte next = (byte) (pair >>> 8);
        if (next == ',' || next == '}' || next == ']' || next <= ' ') {
            if ((byte) pair == '0' || (intDigits > 7 && intDigits + fracDigits <= 15)) {
                return ~p;
            }
            return p;
        }
        if (next == 'e' || next == 'E') {
            return scanExponentFast(d, p + 1, end);
        }
        return Integer.MIN_VALUE;
    }

    /** 2nd-word fraction continuation (8..15 fraction digits) kept out of line from {@link #scanFracFast}. */
    private static int scanNumberFastWideFrac(byte[] d, int intDigits, int p2, int end, long w1) {
        if (p2 + 8 > end) return Integer.MIN_VALUE;
        long w2 = SwarUtil.loadLong(d, p2);
        long nonDigit = SwarUtil.nonDigitMask(w2);
        if (nonDigit == 0L) return Integer.MIN_VALUE;
        int shift = Long.numberOfTrailingZeros(nonDigit) & ~7;
        int adv2 = shift >>> 3;
        int fracDigits = 8 + adv2;
        int p = p2 + adv2;
        byte next = (byte) (w2 >>> shift);
        if (next == ',' || next == '}' || next == ']' || next <= ' ') {
            byte lastFrac = adv2 == 0 ? (byte) (w1 >>> 56) : (byte) (w2 >>> (shift - 8));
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

    /** Fast seeded 64-bit word hash over a raw UTF-8 slice using 128-bit wymix (zero allocation). */
    private static int hashBytes(byte[] d, int start, int len, int end, long seed) {
        long h = seed ^ ((long) len * 0x9E3779B97F4A7C15L);
        if (len <= 8) {
            if (len > 0) {
                long w;
                if (start + 8 <= end) {
                    w = SwarUtil.loadLong(d, start) & (-1L >>> (64 - (len << 3)));
                } else {
                    w = 0L;
                    for (int i = 0; i < len; i++) {
                        w |= (d[start + i] & 0xFFL) << (i << 3);
                    }
                }
                h ^= w;
            }
        } else if (len <= 16) {
            h ^= SwarUtil.loadLong(d, start) ^ Long.rotateLeft(SwarUtil.loadLong(d, start + len - 8), 17);
        } else {
            long w0 = SwarUtil.loadLong(d, start);
            long w1 = SwarUtil.loadLong(d, start + 8);
            long wLast = SwarUtil.loadLong(d, start + len - 8);
            h ^= w0 ^ Long.rotateLeft(wLast, 17) ^ Long.rotateLeft(w1, 33);
            if (len > 24) {
                int midEnd = start + len - 8;
                for (int m = start + 16; m + 8 <= midEnd; m += 8) {
                    h = (h ^ SwarUtil.loadLong(d, m)) * 0x9E3779B97F4A7C15L;
                }
            }
        }
        long lo = h * 0x9E3779B97F4A7C15L;
        long hi = Math.unsignedMultiplyHigh(h, 0x9E3779B97F4A7C15L);
        long mixed = lo ^ hi;
        return (int) (mixed ^ (mixed >>> 32));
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
        final int effMaxStringLen;
        final int effMaxKeyLen;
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

        // Per-depth reusable scratch for strict duplicate tracking (lazy: null when !trackDup)
        int[][] linearKeyScratch;
        int[][] linearFpScratch;
        long[][] dupTableScratch;
        // 4-way per-depth validated unique key shapes (depth < EXEMPT_DEPTH_MAX):
        // prevents sibling schema alternation (e.g. tweets with/without optional keys,
        // 131-key vs 127-key PCP objects) from thrashing a single slot (#378 #5).
        int[][] prevExemptKeysByDepth;
        int[] prevExemptCountByDepth;
        byte[] prevExemptNext;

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
            this.effMaxStringLen = (maxStringLength < 0 || length <= maxStringLength)
                    ? MASK_29_INT : Math.min(maxStringLength, MASK_29_INT);
            this.effMaxKeyLen = (maxKeyLength < 0 || length <= maxKeyLength)
                    ? MASK_29_INT : Math.min(maxKeyLength, MASK_29_INT);
            this.maxDirty = Math.max(64, length >>> 5);
            this.provenPrintableAscii = provenPrintableAscii;
            this.allCanonical = strict && provenPrintableAscii;
            this.tape = new long[TapeParser.initialTapeCap(d, offset, length)];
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
                        0, 0, false, null, 0, KEYS_CLEAN, false, true);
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
                            0, 0, false, null, 0, KEYS_CLEAN, false, true);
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
            boolean keysAscii = false;
            if (provenPrintableAscii) {
                cleanState = KEYS_CLEAN;
                keysAscii = true;
            } else if (compactLayout) {
                cleanState = KEYS_UNKNOWN;
            } else if (compactDisabledAt >= 0) {
                if (allKeysClean && compactDisabledAt > valueStart
                        && !JqDocument.isAllPrintableAscii(d, valueStart, compactDisabledAt)) {
                    allKeysClean = false;
                }
                cleanState = allKeysClean ? KEYS_CLEAN : KEYS_UNCLEAN;
                keysAscii = allKeysClean;
            } else {
                cleanState = allKeysClean ? KEYS_UNKNOWN : KEYS_UNCLEAN;
            }
            return new JqDocument(d, baseOffset, sourceLength, tape, ti, loneReplace, strict,
                    valueStart, valueEnd, compactLayout, dirtyTokens, dirtyCount, cleanState, allCanonical, keysAscii);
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
                    int escRes = scanEscapedString(d, start, ~close, end, strTapeIdx, false);
                    int escTag = escRes >= 0 ? TAG_STRING_ESC_CANON : TAG_STRING_ESC;
                    int escClose = escRes >= 0 ? escRes : ~escRes;
                    checkStringLength(start, escClose, true);
                    ti = emitRange(tape, ti, escTag, start, escClose - start, p);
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
                int numRes = strict ? scanNumberStrict(p, ti, b) : scanNumberLenient(p, ti, b);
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

        private int skipKeyWsSlow(byte[] d, int p, int end) {
            if (p < end && d[p] <= ' ') p = skipInternalWsSlow(d, p, end);
            if (p >= end || d[p] != '"') {
                throw parseError("Expected '\"' for object key", p);
            }
            return p;
        }

        private int skipColonSlow(byte[] d, int p, int end) {
            if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
            if (p >= end || d[p] != ':') {
                if (strict) throw strictError("Expected ':' in object", p);
                disableCompact();
            }
            return p + 1;
        }

        private int finishObjectSepNoDup(byte[] d, int p, int end) {
            if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
            if (p >= end) {
                if (strict) throw strictError("Unterminated object", p);
                disableCompact();
                return ~p;
            }
            byte sep = d[p];
            if (sep == '}') {
                return ~(p + 1);
            }
            if (sep != ',') {
                if (strict) throw strictError("Expected ',' or '}' in object", p);
                disableCompact();
                return ~p;
            }
            return p + 1;
        }

        private int finishEscapedStringValue(byte[] d, int vStart, int bsPos, int end, int valTapeIdx) {
            int escRes = scanEscapedString(d, vStart, bsPos, end, valTapeIdx, false);
            int escTag = escRes >= 0 ? TAG_STRING_ESC_CANON : TAG_STRING_ESC;
            int escClose = escRes >= 0 ? escRes : ~escRes;
            checkStringLength(vStart, escClose, true);
            this.ti = emitRangeChecked(this.tape, valTapeIdx, escTag, vStart, escClose - vStart);
            return escClose + 1;
        }

        private int finishNullOrNan(byte[] d, int p, int end, int valTapeIdx) {
            if (!strict && p + 2 < end && d[p + 1] == 'a' && d[p + 2] == 'n') {
                markDirty(valTapeIdx, false);
                this.ti = emitRangeChecked(this.tape, valTapeIdx, TAG_NUMBER, p, 3);
                return p + 3;
            }
            p = expectNull(p);
            this.tape[valTapeIdx] = (long) TAG_NULL << 60;
            this.ti = valTapeIdx + 1;
            return p;
        }

        private int finishFallbackValueNoDup(byte[] d, int p, int end, byte vb, int valTapeIdx) {
            if (vb == '\'' && !strict) {
                throw JqValues.singleQuoteError(d, baseOffset, end, p);
            }
            int numRes = strict ? scanNumberStrictSlow(p, valTapeIdx) : scanNumberLenientSlow(p, valTapeIdx);
            int numTag = numRes >= 0 ? TAG_NUMBER_CANON : TAG_NUMBER;
            int numEnd = numRes >= 0 ? numRes : ~numRes;
            this.ti = emitRangeChecked(this.tape, valTapeIdx, numTag, p, numEnd - p);
            return numEnd;
        }

        private int finishNumberNoDup(int p, int res, int numTapeIdx) {
            int numRes;
            if (res != Integer.MIN_VALUE) {
                numRes = strict ? finishNumberStrict(p, res, numTapeIdx)
                        : finishNumberLenient(p, res, numTapeIdx);
            } else {
                numRes = strict ? scanNumberStrictSlow(p, numTapeIdx)
                        : scanNumberLenientSlow(p, numTapeIdx);
            }
            int numTag = numRes >= 0 ? TAG_NUMBER_CANON : TAG_NUMBER;
            int numEnd = numRes >= 0 ? numRes : ~numRes;
            this.ti = emitRangeChecked(this.tape, numTapeIdx, numTag, p, numEnd - p);
            return numEnd;
        }

        private int finishNumberStrictEmit(int p, int res, int numTapeIdx) {
            int numRes = res != Integer.MIN_VALUE
                    ? finishNumberStrict(p, res, numTapeIdx)
                    : scanNumberStrictSlow(p, numTapeIdx);
            int numTag = numRes >= 0 ? TAG_NUMBER_CANON : TAG_NUMBER;
            int numEnd = numRes >= 0 ? numRes : ~numRes;
            this.ti = emitRangeChecked(this.tape, numTapeIdx, numTag, p, numEnd - p);
            return numEnd;
        }

        private int emitCleanKeySlow(long[] tape, int ti, int kStart, int kClose) {
            checkKeyLength(kStart, kClose, false);
            return emitRangeChecked(tape, ti, TAG_STRING_CLEAN, kStart, kClose - kStart);
        }

        private int emitCleanStringSlow(long[] tape, int ti, int vStart, int vClose) {
            checkStringLength(vStart, vClose, false);
            return emitRangeChecked(tape, ti, TAG_STRING_CLEAN, vStart, vClose - vStart);
        }

        private int skipColonStrictSlow(byte[] d, int p, int end) {
            if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
            if (p >= end || d[p] != ':') {
                throw strictError("Expected ':' in object", p);
            }
            return p + 1;
        }

        private int finishObjectSepTrackDup(byte[] d, int p, int end) {
            if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
            if (p >= end) {
                throw strictError("Unterminated object", p);
            }
            byte sep = d[p];
            if (sep == '}') {
                return ~(p + 1);
            }
            if (sep != ',') {
                throw strictError("Expected ',' or '}' in object", p);
            }
            return p + 1;
        }

        /**
         * Object parser without duplicate-key tracking (lenient mode and strict
         * {@link ParseOptions.DuplicatePolicy#TRUST_UNIQUE}). Kept separate from
         * {@link #parseObjectTrackDup} so C2 does not allocate stack slots for
         * duplicate-tracking state on the no-dup path (#340, #379).
         */
        private void parseObjectNoDup(int depth) {
            if (depth > maxDepth) throw parseError("Exceeds depth limit for parsing", this.p);
            final byte[] d = this.d;
            final int end = this.end;
            long[] tape = this.tape;
            int ti = this.ti;
            if (ti >= tape.length) tape = grow(tape, this.p);
            int headerIdx = ti++;
            int p = this.p + 1; // skip '{'
            if (p >= end || d[p] != '"') {
                if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                if (p < end && d[p] == '}') {
                    tape[headerIdx] = packContainer(TAG_OBJECT, 0, ti);
                    this.p = p + 1;
                    this.ti = ti;
                    return;
                }
            }
            int count = 0;
            while (true) {
                if (p < end) {
                    byte kb = d[p];
                    if (kb != '"') {
                        if (kb == ' ' && !compactLayout && p + 1 < end && d[p + 1] == '"') {
                            p++;
                        } else {
                            p = skipKeyWsSlow(d, p, end);
                        }
                    }
                } else {
                    throw parseError("Expected '\"' for object key", p);
                }
                if (ti + 4 > tape.length) tape = grow(tape, p);
                int kStart = p + 1;
                int kClose = (provenPrintableAscii || compactLayout)
                        ? scanCleanString(d, kStart, end) : scanCleanKey(d, kStart, end);
                if (kClose >= 0) {
                    int kLen = kClose - kStart;
                    if (kLen <= effMaxKeyLen) {
                        tape[ti++] = packRange(TAG_STRING_CLEAN, kStart, kLen);
                    } else {
                        ti = emitCleanKeySlow(tape, ti, kStart, kClose);
                    }
                    p = kClose + 1;
                } else if (kClose != Integer.MIN_VALUE) {
                    this.ti = ti;
                    p = finishSlowKey(~kClose, kStart, ti, p);
                    ti = this.ti;
                    tape = this.tape;
                } else {
                    throw parseError("Unterminated string", end);
                }

                if (p < end && d[p] == ':') {
                    p++;
                } else {
                    p = skipColonSlow(d, p, end);
                }
                if (p >= end) {
                    if (strict) throw strictError("Unexpected end of input", p);
                    disableCompact();
                    tape[ti++] = (long) TAG_NULL << 60;
                    count++;
                    break;
                }
                byte vb = d[p];
                if (vb <= ' ') {
                    if (vb == ' ' && !compactLayout && p + 1 < end && (vb = d[p + 1]) > ' ') {
                        p++;
                    } else {
                        p = skipInternalWsSlow(d, p, end);
                        if (p >= end) {
                            if (strict) throw strictError("Unexpected end of input", p);
                            disableCompact();
                            tape[ti++] = (long) TAG_NULL << 60;
                            count++;
                            break;
                        }
                        vb = d[p];
                    }
                }

                if (vb == '"') {
                    int vStart = p + 1;
                    int vClose = scanCleanString(d, vStart, end);
                    if (vClose >= 0) {
                        int vLen = vClose - vStart;
                        if (vLen <= effMaxStringLen) {
                            tape[ti++] = packRange(TAG_STRING_CLEAN, vStart, vLen);
                        } else {
                            ti = emitCleanStringSlow(tape, ti, vStart, vClose);
                        }
                        p = vClose + 1;
                    } else if (vClose != Integer.MIN_VALUE) {
                        p = finishEscapedStringValue(d, vStart, ~vClose, end, ti);
                        ti = this.ti;
                    } else {
                        throw parseError("Unterminated string", end);
                    }
                } else if (Integer.compareUnsigned(vb - '0', 9) <= 0 || vb == '-') {
                    int numEnd = fastStrictNumber ? scanNumberFast(d, p, end, vb) : Integer.MIN_VALUE;
                    if (numEnd >= 0) {
                        tape[ti++] = packRange(TAG_NUMBER_CANON, p, numEnd - p);
                        p = numEnd;
                    } else {
                        p = finishNumberNoDup(p, numEnd, ti);
                        ti = this.ti;
                    }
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
                    if (p + 4 <= end && SwarUtil.loadInt(d, p) == SwarUtil.NULL_INT) {
                        p += 4;
                        tape[ti++] = (long) TAG_NULL << 60;
                    } else {
                        p = finishNullOrNan(d, p, end, ti);
                        ti = this.ti;
                    }
                } else {
                    p = finishFallbackValueNoDup(d, p, end, vb, ti);
                    ti = this.ti;
                }

                count++;

                if (p < end) {
                    byte sep = d[p];
                    if (sep == ',') {
                        p++;
                        continue;
                    }
                    if (sep == '}') {
                        p++;
                        break;
                    }
                }
                p = finishObjectSepNoDup(d, p, end);
                if (p < 0) {
                    p = ~p;
                    break;
                }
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
            if (p >= end || d[p] != '"') {
                if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                if (p < end && d[p] == '}') {
                    tape[headerIdx] = packContainer(TAG_OBJECT, 0, ti);
                    this.p = p + 1;
                    this.ti = ti;
                    return;
                }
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
            if (prevExemptCountByDepth != null && (depth << 2) < prevExemptCountByDepth.length) {
                int s0 = depth << 2;
                exemptCount = prevExemptCountByDepth[s0];
                if (exemptCount > 2) exemptKeys = prevExemptKeysByDepth[s0];
            }
            while (true) {
                if (p < end) {
                    byte kb = d[p];
                    if (kb != '"') {
                        if (kb == ' ' && !compactLayout && p + 1 < end && d[p + 1] == '"') {
                            p++;
                        } else {
                            p = skipKeyWsSlow(d, p, end);
                        }
                    }
                } else {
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
                    if (cleanKeyLen <= effMaxKeyLen) {
                        tape[ti++] = packRange(TAG_STRING_CLEAN, kStart, cleanKeyLen);
                    } else {
                        ti = emitCleanKeySlow(tape, ti, kStart, kClose);
                    }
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
                    if (count == 2 && !hadDup && exemptKeys != null) {
                        if (keysEqual(tape, d, end, exemptKeys[0], linearKeys[0])
                                && keysEqual(tape, d, end, exemptKeys[1], linearKeys[1])) {
                            exempt = true;
                        } else if (findExemptSlotOther(depth, tape, d, end, linearKeys[0], linearKeys[1])) {
                            int s0 = depth << 2;
                            exemptKeys = prevExemptKeysByDepth[s0];
                            exemptCount = prevExemptCountByDepth[s0];
                            exempt = true;
                        }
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
                                dupSlots = growDupSlots(dupSlots);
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

                if (p < end && d[p] == ':') {
                    p++;
                } else {
                    p = skipColonStrictSlow(d, p, end);
                }
                if (p >= end) {
                    throw strictError("Unexpected end of input", p);
                }
                byte vb = d[p];
                if (vb <= ' ') {
                    if (vb == ' ' && !compactLayout && p + 1 < end && (vb = d[p + 1]) > ' ') {
                        p++;
                    } else {
                        p = skipInternalWsSlow(d, p, end);
                        if (p >= end) {
                            throw strictError("Unexpected end of input", p);
                        }
                        vb = d[p];
                    }
                }

                int valTapeIdx = ti;
                if (vb == '"') {
                    int vStart = p + 1;
                    int vClose = scanCleanString(d, vStart, end);
                    if (vClose >= 0) {
                        int vLen = vClose - vStart;
                        if (vLen <= effMaxStringLen) {
                            tape[ti++] = packRange(TAG_STRING_CLEAN, vStart, vLen);
                        } else {
                            ti = emitCleanStringSlow(tape, ti, vStart, vClose);
                        }
                        p = vClose + 1;
                    } else if (vClose != Integer.MIN_VALUE) {
                        p = finishEscapedStringValue(d, vStart, ~vClose, end, valTapeIdx);
                        ti = this.ti;
                    } else {
                        throw parseError("Unterminated string", end);
                    }
                } else if (Integer.compareUnsigned(vb - '0', 9) <= 0 || vb == '-') {
                    int numEnd = fastStrictNumber ? scanNumberFast(d, p, end, vb) : Integer.MIN_VALUE;
                    if (numEnd >= 0) {
                        tape[ti++] = packRange(TAG_NUMBER_CANON, p, numEnd - p);
                        p = numEnd;
                    } else {
                        p = finishNumberStrictEmit(p, numEnd, valTapeIdx);
                        ti = this.ti;
                    }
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

                if (p < end) {
                    byte sep = d[p];
                    if (sep == ',') {
                        p++;
                        continue;
                    }
                    if (sep == '}') {
                        p++;
                        break;
                    }
                }
                p = finishObjectSepTrackDup(d, p, end);
                if (p < 0) {
                    p = ~p;
                    break;
                }
            }
            if (dupSlots != null) retainDupTable(depth, dupSlots, count);
            tape[headerIdx] = packContainer(TAG_OBJECT, count, ti);
            if (!hadDup && !exempt && count > 2 && depth > 1 && depth < EXEMPT_DEPTH_MAX) {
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

        private int probeOrInsertDupTable(long[] dupSlots, int keyTapeIdx,
                                          int kStart, int cleanKeyLen) {
            final long[] tape = this.tape;
            final byte[] d = this.d;
            final int end = this.end;
            final long seed = JqValues.DupHashSeed.SEED;
            int hash = cleanKeyLen >= 0
                    ? hashBytes(d, kStart, cleanKeyLen, end, seed)
                    : hashKeyAt(tape, keyTapeIdx, seed);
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

        private int finishArraySep(byte[] d, int p, int end) {
            if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
            if (p >= end) {
                if (strict) throw strictError("Unterminated array", p);
                disableCompact();
                return ~p;
            }
            byte sep = d[p];
            if (sep == ']') {
                return ~(p + 1);
            }
            if (sep != ',') {
                if (strict) throw strictError("Expected ',' or ']' in array", p);
                disableCompact();
                return ~p;
            }
            return p + 1;
        }

        private void parseArray(int depth) {
            if (depth > maxDepth) throw parseError("Exceeds depth limit for parsing", this.p);
            final byte[] d = this.d;
            final int end = this.end;
            long[] tape = this.tape;
            int ti = this.ti;
            if (ti >= tape.length) tape = grow(tape, this.p);
            int headerIdx = ti++;
            int p = this.p + 1; // skip '['
            if (p >= end || d[p] <= ' ' || d[p] == ']') {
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
            }
            int count = 0;
            while (true) {
                if (p >= end) {
                    if (strict) throw strictError("Unexpected end of input", p);
                    disableCompact();
                    if (ti >= tape.length) tape = grow(tape, p);
                    tape[ti++] = (long) TAG_NULL << 60;
                    count++;
                    break;
                }
                byte vb = d[p];
                if (vb <= ' ') {
                    if (vb == ' ' && !compactLayout && p + 1 < end && (vb = d[p + 1]) > ' ') {
                        p++;
                    } else {
                        p = skipInternalWsSlow(d, p, end);
                        if (p >= end) {
                            if (strict) throw strictError("Unexpected end of input", p);
                            disableCompact();
                            if (ti >= tape.length) tape = grow(tape, p);
                            tape[ti++] = (long) TAG_NULL << 60;
                            count++;
                            break;
                        }
                        vb = d[p];
                    }
                }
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
                    if (vb == '"') {
                        int vStart = p + 1;
                        int vClose = scanCleanString(d, vStart, end);
                        if (vClose >= 0) {
                            int vLen = vClose - vStart;
                            if (vLen <= effMaxStringLen) {
                                tape[ti++] = packRange(TAG_STRING_CLEAN, vStart, vLen);
                            } else {
                                ti = emitCleanStringSlow(tape, ti, vStart, vClose);
                            }
                            p = vClose + 1;
                        } else if (vClose != Integer.MIN_VALUE) {
                            p = finishEscapedStringValue(d, vStart, ~vClose, end, ti);
                            ti = this.ti;
                        } else {
                            throw parseError("Unterminated string", end);
                        }
                    } else if (Integer.compareUnsigned(vb - '0', 9) <= 0 || vb == '-') {
                        int numEnd = fastStrictNumber ? scanNumberFast(d, p, end, vb) : Integer.MIN_VALUE;
                        if (numEnd >= 0) {
                            tape[ti++] = packRange(TAG_NUMBER_CANON, p, numEnd - p);
                            p = numEnd;
                        } else {
                            p = finishNumberNoDup(p, numEnd, ti);
                            ti = this.ti;
                        }
                    } else if (vb == 't') {
                        p = expectTrue(p);
                        tape[ti++] = (long) TAG_TRUE << 60;
                    } else if (vb == 'f') {
                        p = expectFalse(p);
                        tape[ti++] = (long) TAG_FALSE << 60;
                    } else if (vb == 'n') {
                        if (p + 4 <= end && SwarUtil.loadInt(d, p) == SwarUtil.NULL_INT) {
                            p += 4;
                            tape[ti++] = (long) TAG_NULL << 60;
                        } else {
                            p = finishNullOrNan(d, p, end, ti);
                            ti = this.ti;
                        }
                    } else {
                        p = finishFallbackValueNoDup(d, p, end, vb, ti);
                        ti = this.ti;
                    }
                }
                count++;
                if (p < end) {
                    byte sep = d[p];
                    if (sep == ',') {
                        p++;
                        continue;
                    }
                    if (sep == ']') {
                        p++;
                        break;
                    }
                }
                p = finishArraySep(d, p, end);
                if (p < 0) {
                    p = ~p;
                    break;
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
            int escRes = scanEscapedString(d, kStart, escPos, end, keyTapeIdx, true);
            int escTag = escRes >= 0 ? TAG_STRING_ESC_CANON : TAG_STRING_ESC;
            int escClose = escRes >= 0 ? escRes : ~escRes;
            checkKeyLength(kStart, escClose, true);
            this.ti = emitRange(this.tape, this.ti, escTag, kStart, escClose - kStart, keyPos);
            return escClose + 1;
        }

        /**
         * SWAR escaped-string scanner fused with canonicality verification
         * (issues #343, #378 #4). Returns {@code closePos} ({@code >= 0}) when
         * the string is valid UTF-8, free of raw {@code < 0x20} control bytes,
         * and contains only canonical single-char escapes ({@code TAG_STRING_ESC_CANON}),
         * or {@code ~closePos} ({@code < 0}) otherwise ({@code TAG_STRING_ESC}).
         */
        private int scanEscapedString(byte[] d, int start, int escPos, int end,
                                      int tapeIdx, boolean isKey) {
            if (strict) {
                int res = scanEscapedCanonStrict(d, escPos, end);
                if (res >= 0) {
                    if (provenPrintableAscii || escPos == start || hasNoControlBytesShort(d, start, escPos)) {
                        return res;
                    }
                    allCanonical = false;
                    if (compactLayout) markDirty(tapeIdx, isKey);
                    return ~res;
                }
                return scanEscapedNonCanon(d, ~res, end, tapeIdx, isKey);
            }
            long res = scanEscapedCanonLenient(d, escPos, end);
            if (res >= 0) {
                int close = (int) res;
                boolean hasNonAscii = (res >>> 32) != 0;
                int pref = (provenPrintableAscii || escPos == start) ? 0 : scanPrefixLenient(d, start, escPos);
                if (pref < 0) {
                    allCanonical = false;
                    if (compactLayout) markDirty(tapeIdx, isKey);
                    return ~close;
                }
                if ((pref > 0 || hasNonAscii) && Utf8.validate(d, start, close - start) >= 0) {
                    allCanonical = false;
                    if (compactLayout) markDirty(tapeIdx, isKey);
                    return ~close;
                }
                return close;
            }
            return scanEscapedNonCanon(d, (int) ~res, end, tapeIdx, isKey);
        }

        /**
         * Isolated static call-free SWAR fast path for canonical escaped strings
         * in strict mode (valid UTF-8 already proven document-wide). Checks
         * {@code '"'}, {@code '\\'}, and raw {@code 0x00..0x1F} in a single
         * combined SWAR mask with minimal live GPRs (zero stack/XMM spills) and a
         * branchless {@link #CANON_ESC} lookup. Returns {@code closePos >= 0} on
         * a canonical escaped string, or {@code ~bailPos < 0} at the first
         * non-canonical escape, raw control byte, or EOF.
         */
        private static int scanEscapedCanonStrict(byte[] d, int p, int end) {
            final byte[] canon = CANON_ESC;
            while (p + 8 <= end) {
                long word = SwarUtil.loadLong(d, p);
                long hit = (((word ^ 0x2222_2222_2222_2222L) - 0x0101_0101_0101_0101L)
                          | ((word ^ 0x5C5C_5C5C_5C5C_5C5CL) - 0x0101_0101_0101_0101L)
                          | (word - 0x2020_2020_2020_2020L))
                          & ~word & 0x8080_8080_8080_8080L;
                if (hit == 0) {
                    p += 8;
                    continue;
                }
                p += Long.numberOfTrailingZeros(hit) >>> 3;
                byte ch = d[p];
                if (ch == '\\') {
                    if (p + 1 >= end || canon[d[p + 1] & 0xFF] == 0) {
                        return ~p;
                    }
                    p += 2;
                    continue;
                }
                return ch == '"' ? p : ~p;
            }
            while (p < end) {
                byte ch = d[p];
                if (ch == '"') return p;
                if (ch == '\\') {
                    if (p + 1 >= end || canon[d[p + 1] & 0xFF] == 0) {
                        return ~p;
                    }
                    p += 2;
                    continue;
                }
                if ((ch & 0xE0) == 0) return ~p;
                p++;
            }
            return ~p;
        }

        /**
         * Isolated static call-free SWAR fast path for canonical escaped strings
         * in lenient mode, additionally tracking non-ASCII bytes branchlessly so
         * pure-ASCII strings skip {@link Utf8#validate}. Returns
         * {@code closePos | (hasNonAscii ? (1L << 32) : 0L)} ({@code >= 0}) on a
         * canonical escaped string, or {@code ~((long) bailPos)} ({@code < 0})
         * at the first non-canonical escape, raw control byte, or EOF.
         */
        private static long scanEscapedCanonLenient(byte[] d, int p, int end) {
            final byte[] canon = CANON_ESC;
            long highBits = 0L;
            while (p + 8 <= end) {
                long word = SwarUtil.loadLong(d, p);
                long hit = (((word ^ 0x2222_2222_2222_2222L) - 0x0101_0101_0101_0101L)
                          | ((word ^ 0x5C5C_5C5C_5C5C_5C5CL) - 0x0101_0101_0101_0101L)
                          | (word - 0x2020_2020_2020_2020L))
                          & ~word & 0x8080_8080_8080_8080L;
                if (hit == 0) {
                    highBits |= word;
                    p += 8;
                    continue;
                }
                highBits |= word & ((hit & -hit) - 1L);
                p += Long.numberOfTrailingZeros(hit) >>> 3;
                byte ch = d[p];
                if (ch == '\\') {
                    if (p + 1 >= end || canon[d[p + 1] & 0xFF] == 0) {
                        return ~((long) p);
                    }
                    p += 2;
                    continue;
                }
                if (ch == '"') {
                    return ((highBits & 0x8080_8080_8080_8080L) != 0) ? (p | (1L << 32)) : p;
                }
                return ~((long) p);
            }
            while (p < end) {
                byte ch = d[p];
                if (ch == '"') {
                    return ((highBits & 0x8080_8080_8080_8080L) != 0) ? (p | (1L << 32)) : p;
                }
                if (ch == '\\') {
                    if (p + 1 >= end || canon[d[p + 1] & 0xFF] == 0) {
                        return ~((long) p);
                    }
                    p += 2;
                    continue;
                }
                if (ch < 0x20) {
                    if (ch >= 0) return ~((long) p);
                    highBits = -1L;
                }
                p++;
            }
            return ~((long) p);
        }

        /**
         * Finish scanning a string already proven non-canonical ({@code \/},
         * Unicode escapes, raw {@code < 0x20}, or lenient invalid escape) starting
         * from {@code p} without rescanning the canonical prefix or re-checking
         * control bytes / UTF-8. Always marks dirty and returns {@code ~closePos}.
         */
        private int scanEscapedNonCanon(byte[] d, int p, int end, int tapeIdx, boolean isKey) {
            boolean strict = this.strict;
            int streak = 0;
            while (p + 8 <= end) {
                if (streak >= 8) {
                    int burstEnd = Math.min(p + 256, end);
                    while (p < burstEnd) {
                        byte b = d[p];
                        if (b == '"') {
                            allCanonical = false;
                            if (compactLayout) markDirty(tapeIdx, isKey);
                            return ~p;
                        }
                        if (b == '\\') {
                            p++;
                            if (p >= end) {
                                if (strict) throw strictError("Unterminated escape sequence", p);
                                throw parseError("Unterminated string", p);
                            }
                            if (strict) {
                                p = validateEscape(p);
                            } else {
                                if (d[p] == 'u') p += 4;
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
                    allCanonical = false;
                    if (compactLayout) markDirty(tapeIdx, isKey);
                    return ~p;
                }
                p++;
                if (p >= end) {
                    if (strict) throw strictError("Unterminated escape sequence", p);
                    throw parseError("Unterminated string", p);
                }
                if (strict) {
                    p = validateEscape(p);
                } else {
                    if (d[p] == 'u') p += 4;
                    p++;
                }
            }
            while (p < end) {
                byte b = d[p];
                if (b == '"') {
                    allCanonical = false;
                    if (compactLayout) markDirty(tapeIdx, isKey);
                    return ~p;
                }
                if (b == '\\') {
                    p++;
                    if (p >= end) {
                        if (strict) throw strictError("Unterminated escape sequence", p);
                        throw parseError("Unterminated string", p);
                    }
                    if (strict) {
                        p = validateEscape(p);
                    } else {
                        if (d[p] == 'u') p += 4;
                        p++;
                    }
                    continue;
                }
                p++;
            }
            throw parseError("Unterminated string", p);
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

        /** SWAR control-byte ({@code 0x00..0x1F}) check for a single string prefix. */
        private static boolean hasNoControlBytesShort(byte[] d, int start, int end) {
            int p = start;
            if (end - p >= 32) {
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
            }
            while (p + 8 <= end) {
                long w = SwarUtil.loadLong(d, p);
                if (((w - 0x2020_2020_2020_2020L) & ~w & 0x8080_8080_8080_8080L) != 0) return false;
                p += 8;
            }
            while (p < end) {
                if ((d[p++] & 0xE0) == 0) return false;
            }
            return true;
        }

        /**
         * SWAR prefix check for lenient strings: returns {@code -1} on any
         * control byte ({@code 0x00..0x1F}), {@code 1} when non-ASCII bytes are
         * present (no control bytes), or {@code 0} for pure printable ASCII.
         */
        private static int scanPrefixLenient(byte[] d, int start, int end) {
            int p = start;
            long nonAscii = 0L;
            if (end - p >= 32) {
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
                if (b < 0x20) {
                    if (b >= 0) return -1;
                    hasHigh = true;
                }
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
        private int scanNumberStrict(int p, int numTapeIdx, byte first) {
            if (fastStrictNumber && (Integer.compareUnsigned(first - '0', 9) <= 0 || first == '-')) {
                int res = scanNumberFast(d, p, end, first);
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
        private int scanNumberLenient(int start, int numTapeIdx, byte first) {
            if (Integer.compareUnsigned(first - '0', 9) <= 0 || first == '-') {
                int res = scanNumberFast(d, start, end, first);
                if (res >= 0) return res;
                return finishNumberLenient(start, res, numTapeIdx);
            }
            return scanNumberLenientSlow(start, numTapeIdx);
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
            final long seed = JqValues.DupHashSeed.SEED;
            long[] slots = null;
            if (depth < EXEMPT_DEPTH_MAX && dupTableScratch != null && dupTableScratch[depth] != null) {
                slots = dupTableScratch[depth];
                dupTableScratch[depth] = null;
                Arrays.fill(slots, 0L);
            }
            if (slots == null) slots = new long[128];
            int mask = slots.length - 1;
            for (int i = 0; i < count; i++) {
                int kIdx = linearKeys[i];
                int h = hashKeyAt(tape, kIdx, seed);
                int s = h & mask;
                while (slots[s] != 0) s = (s + 1) & mask;
                slots[s] = ((long) h << 32) | (kIdx + 1);
            }
            int h = hashKeyAt(tape, newKeyIdx, seed);
            int s = h & mask;
            while (slots[s] != 0) s = (s + 1) & mask;
            slots[s] = ((long) h << 32) | (newKeyIdx + 1);
            return slots;
        }

        private long[] growDupSlots(long[] old) {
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
            if (depth >= EXEMPT_DEPTH_MAX || slots.length > 4096 || slots.length > Math.max(128, count * 4)) {
                return;
            }
            if (dupTableScratch == null) dupTableScratch = new long[EXEMPT_DEPTH_MAX][];
            dupTableScratch[depth] = slots;
        }

        private void ensureExemptArrays(int depth) {
            if (prevExemptKeysByDepth == null) {
                int depths = depth < 8 ? 8 : EXEMPT_DEPTH_MAX;
                prevExemptKeysByDepth = new int[depths * EXEMPT_WAYS][];
                prevExemptCountByDepth = new int[depths * EXEMPT_WAYS];
                prevExemptNext = new byte[depths];
            } else if (depth >= prevExemptNext.length) {
                prevExemptKeysByDepth = Arrays.copyOf(prevExemptKeysByDepth, EXEMPT_DEPTH_MAX * EXEMPT_WAYS);
                prevExemptCountByDepth = Arrays.copyOf(prevExemptCountByDepth, EXEMPT_DEPTH_MAX * EXEMPT_WAYS);
                prevExemptNext = Arrays.copyOf(prevExemptNext, EXEMPT_DEPTH_MAX);
            }
        }

        private boolean findExemptSlotOther(int depth, long[] tape, byte[] d, int end, int k0, int k1) {
            int base = depth << 2;
            int[] counts = prevExemptCountByDepth;
            int[][] shapes = prevExemptKeysByDepth;
            for (int s = 1; s < EXEMPT_WAYS; s++) {
                int idx = base + s;
                int c = counts[idx];
                if (c == 0) return false;
                if (c > 2) {
                    int[] sh = shapes[idx];
                    if (keysEqual(tape, d, end, sh[0], k0) && keysEqual(tape, d, end, sh[1], k1)) {
                        shapes[idx] = shapes[base];
                        shapes[base] = sh;
                        counts[idx] = counts[base];
                        counts[base] = c;
                        return true;
                    }
                }
            }
            return false;
        }

        /** O(1) swap of already-collected linear key indices into the 4-way per-depth exempt cache. */
        private void saveLinearExemptShape(int depth, int[] keys, int count) {
            ensureExemptArrays(depth);
            int slot = nextExemptSlot(depth);
            int[] prev = prevExemptKeysByDepth[slot];
            if (prev == null || prev.length < DUP_LINEAR_MAX || prev.length > 256) {
                prev = new int[DUP_LINEAR_MAX];
            }
            prevExemptKeysByDepth[slot] = keys;
            prevExemptCountByDepth[slot] = count;
            linearKeyScratch[depth] = prev;
        }

        private int nextExemptSlot(int depth) {
            int base = depth << 2;
            int s = prevExemptNext[depth] & 3;
            prevExemptNext[depth] = (byte) ((s + 1) & 3);
            return base + s;
        }

        /** Record the tape indices of a completed duplicate-free wide object's keys at {@code depth}. */
        private void rememberExemptShape(int depth, long[] tape, int headerIdx, int endIdx, int count) {
            ensureExemptArrays(depth);
            int slot = nextExemptSlot(depth);
            int[] arr = prevExemptKeysByDepth[slot];
            if (arr == null || arr.length < count) {
                arr = new int[count];
                prevExemptKeysByDepth[slot] = arr;
            }
            int out = 0;
            int i = headerIdx + 1;
            while (i < endIdx && out < count) {
                arr[out++] = i;
                int valIdx = skip(tape, i);
                i = skip(tape, valIdx);
            }
            prevExemptCountByDepth[slot] = out;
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
            final long seed = JqValues.DupHashSeed.SEED;
            int cap = 128;
            while (cap * 3 <= count * 4) cap <<= 1;
            long[] slots = null;
            if (depth < EXEMPT_DEPTH_MAX && dupTableScratch != null && dupTableScratch[depth] != null
                    && dupTableScratch[depth].length >= cap) {
                slots = dupTableScratch[depth];
                dupTableScratch[depth] = null;
                Arrays.fill(slots, 0L);
            }
            if (slots == null) slots = new long[cap];
            int mask = slots.length - 1;
            int i = headerIdx + 1;
            while (i < stopBeforeKeyIdx) {
                int h = hashKeyAt(tape, i, seed);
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

        private int hashKeyAt(long[] tape, int keyIdx, long seed) {
            int tag = effectiveTag(tape, keyIdx);
            int start = rangeStart(tape, keyIdx);
            int len = rangeLen(tape, keyIdx);
            if (tag == TAG_STRING_CLEAN) {
                return hashBytes(d, start, len, end, seed);
            }
            byte[] decoded = decodeKeyBytes(start, len);
            return hashBytes(decoded, 0, decoded.length, decoded.length, seed);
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
            if (tag == TAG_STRING_ESC || tag == TAG_STRING_ESC_CANON) {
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

    /** Portable scalar fallback for {@link JsonTapeParseKernel#matchFlatExempt}. */
    static boolean flatExemptMatchScalar(long[] tape, byte[] d, int end,
                                         int prevBase, int curBase, int count) {
        final int end8 = end - 8;
        int pIdx = prevBase + 2;
        int cIdx = curBase + 2;
        final int cLim = curBase + (count << 1);
        while (cIdx < cLim) {
            long w2 = tape[cIdx];
            if ((int) (w2 >>> 60) != TAG_STRING_CLEAN) return false;
            long w1 = tape[pIdx];
            int len = (int) w1 & MASK_29_INT;
            if (((int) w2 & MASK_29_INT) != len) return false;
            if (len != 0) {
                int s1 = (int) (w1 >>> 29) & MASK_31_INT;
                int s2 = (int) (w2 >>> 29) & MASK_31_INT;
                if (len <= 16) {
                    if (s1 <= end8 && s2 <= end8) {
                        long d0 = SwarUtil.loadLong(d, s1) ^ SwarUtil.loadLong(d, s2);
                        if (len <= 8) {
                            if ((d0 & (-1L >>> (64 - (len << 3)))) != 0) return false;
                        } else {
                            long d1 = SwarUtil.loadLong(d, s1 + len - 8) ^ SwarUtil.loadLong(d, s2 + len - 8);
                            if ((d0 | d1) != 0) return false;
                        }
                    } else if (!bytesEqualSlow(d, s1, s2, len)) {
                        return false;
                    }
                } else if (len <= 32) {
                    if (SwarUtil.loadLong(d, s1 + len - 8) != SwarUtil.loadLong(d, s2 + len - 8)) return false;
                    if (SwarUtil.loadLong(d, s1) != SwarUtil.loadLong(d, s2)) return false;
                    if (SwarUtil.loadLong(d, s1 + 8) != SwarUtil.loadLong(d, s2 + 8)) return false;
                    if (len > 24 && SwarUtil.loadLong(d, s1 + 16) != SwarUtil.loadLong(d, s2 + 16)) return false;
                } else {
                    if (SwarUtil.loadLong(d, s1 + len - 8) != SwarUtil.loadLong(d, s2 + len - 8)) return false;
                    if (!bytesEqualSlow(d, s1, s2, len - 8)) return false;
                }
            }
            pIdx += 2;
            cIdx += 2;
        }
        return true;
    }

    private static boolean bytesEqualSlow(byte[] d, int s1, int s2, int len) {
        return Arrays.equals(d, s1, s1 + len, d, s2, s2 + len);
    }

    /**
     * Portable scalar fallback for {@link JsonTapeParseKernel#matchNonFlatExempt}.
     */
    static long matchNonFlatExemptScalar(long[] tape, byte[] d, int end,
                                         int[] prevKeys, int objIdx, int endIdx, int count) {
        java.util.Objects.checkFromToIndex(0, count, prevKeys.length);
        java.util.Objects.checkFromToIndex(objIdx, endIdx, tape.length);
        final int end8 = Math.min(end, d.length) - 8;
        int firstChild = -1;
        int lastChild = -1;
        int v0 = objIdx + 2;
        long vw0 = tape[v0];
        int v0Tag = (int) (vw0 >>> 60);
        int i;
        if (v0Tag >= TAG_OBJECT) {
            int next = (int) (vw0 & MASK_30);
            if ((v0Tag == TAG_OBJECT || v0Tag == TAG_ARRAY) && next > v0 + 1) {
                firstChild = v0;
                lastChild = v0;
            }
            i = next;
        } else {
            i = v0 + 1;
        }
        for (int seen = 1; seen < count; seen++) {
            if (i >= endIdx) {
                return Long.MIN_VALUE | ((long) seen << 32) | (i & 0xFFFF_FFFFL);
            }
            long w1 = tape[prevKeys[seen]];
            long w2 = tape[i];
            if (((w1 ^ w2) & TAG_AND_LEN_MASK) != 0L) {
                return Long.MIN_VALUE | ((long) seen << 32) | (i & 0xFFFF_FFFFL);
            }
            int len = (int) w1 & MASK_29_INT;
            if (len != 0) {
                int s1 = (int) (w1 >>> 29) & MASK_31_INT;
                int s2 = (int) (w2 >>> 29) & MASK_31_INT;
                if (len <= 16 && s1 <= end8 && s2 <= end8) {
                    long d0 = SwarUtil.loadLong(d, s1) ^ SwarUtil.loadLong(d, s2);
                    if (len <= 8) {
                        if ((d0 & (-1L >>> -(len << 3))) != 0L) {
                            return Long.MIN_VALUE | ((long) seen << 32) | (i & 0xFFFF_FFFFL);
                        }
                    } else if ((d0 | (SwarUtil.loadLong(d, s1 + len - 8) ^ SwarUtil.loadLong(d, s2 + len - 8))) != 0L) {
                        return Long.MIN_VALUE | ((long) seen << 32) | (i & 0xFFFF_FFFFL);
                    }
                } else if (!bytesEqualLong(d, s1, s2, len)) {
                    return Long.MIN_VALUE | ((long) seen << 32) | (i & 0xFFFF_FFFFL);
                }
            }
            int valIdx = i + 1;
            long vw = tape[valIdx];
            int vTag = (int) (vw >>> 60);
            if (vTag >= TAG_OBJECT) {
                int next = (int) (vw & MASK_30);
                if ((vTag == TAG_OBJECT || vTag == TAG_ARRAY) && next > valIdx + 1) {
                    if (firstChild < 0) firstChild = valIdx;
                    lastChild = valIdx;
                }
                i = next;
            } else {
                i = valIdx + 1;
            }
        }
        if (i == endIdx) {
            return firstChild < 0 ? 0L : (((long) firstChild << 32) | (lastChild & 0xFFFF_FFFFL));
        }
        return Long.MIN_VALUE | ((long) count << 32) | (i & 0xFFFF_FFFFL);
    }

    /**
     * Fast post-pass key-uniqueness verifier for tapes built by
     * {@link JsonTapeParseKernel} under {@link ParseOptions.DuplicatePolicy#REJECT}.
     */
    private static final class TapeUniqueVerifier {
        final byte[] d;
        final int end;
        final long[] tape;
        final boolean loneReplace;
        final JsonTapeParseKernel kernel;
        // 4-way per-depth exempt flat object cache: slot = (depth << 2) + way
        int[] prevFlatObjIdx;
        int[] prevFlatCount;
        byte[] prevFlatNext;
        int[] flatFp;
        // 4-way per-depth exempt non-flat key cache (covers both linear and wide objects)
        int[][] prevNonFlatKeys;
        int[] prevNonFlatCount;
        byte[] prevNonFlatNext;
        int[][] linearKeyScratch;
        int[][] linearFpScratch;
        int[] dupSlots32;
        long[] dupSlotsLong;

        TapeUniqueVerifier(byte[] d, int end, long[] tape, boolean loneReplace,
                           JsonTapeParseKernel kernel) {
            this.d = d;
            this.end = end;
            this.tape = tape;
            this.loneReplace = loneReplace;
            this.kernel = kernel;
        }

        boolean verify(int idx, int depth) {
            long w = tape[idx];
            int tag = (int) (w >>> 60);
            if (tag == TAG_OBJECT || tag == TAG_ARRAY) return verifyContainer(idx, w, depth);
            return true;
        }

        private boolean verifyContainer(int idx, long w, int depth) {
            final long[] tape = this.tape;
            int tag = (int) (w >>> 60);
            int endIdx = (int) (w & MASK_30);
            if (tag == TAG_ARRAY) {
                int i = idx + 1;
                int childDepth = depth + 1;
                while (i < endIdx) {
                    long cw = tape[i];
                    int cTag = (int) (cw >>> 60);
                    if (cTag == TAG_OBJECT || cTag == TAG_ARRAY) {
                        int next = (int) (cw & MASK_30);
                        if (next > i + 1 && !verifyContainer(i, cw, childDepth)) return false;
                        i = next;
                    } else {
                        i = cTag >= TAG_OBJECT ? (int) (cw & MASK_30) : i + 1;
                    }
                }
                return true;
            }
            // TAG_OBJECT
            int count = (int) ((w >>> 30) & MASK_30);
            if (count <= 1) {
                if (count == 0 || endIdx == idx + 3) return true;
                long vw = tape[idx + 2];
                int vTag = (int) (vw >>> 60);
                return (vTag != TAG_OBJECT && vTag != TAG_ARRAY)
                        || (int) (vw & MASK_30) <= idx + 3
                        || verifyContainer(idx + 2, vw, depth + 1);
            }
            // Flat object fast path: every pair occupies exactly 2 tape words
            // (1-word key + 1-word leaf or empty container) -> no child
            // recursion and O(1) key indexing at idx + 1 + 2 * k.
            if (endIdx == idx + 1 + (count << 1)) {
                if (count == 2) {
                    return !keysEqual(idx + 1, idx + 3);
                }
                if (depth < EXEMPT_DEPTH_MAX && prevFlatCount != null
                        && matchFlatExempt(idx, count, depth)) {
                    return true;
                }
                return verifyFlatMiss(idx, count, depth);
            }
            if (count == 2) {
                int k0 = idx + 1;
                int v0 = k0 + 1;
                long vw0 = tape[v0];
                int v0Tag = (int) (vw0 >>> 60);
                int k1 = v0Tag >= TAG_OBJECT ? (int) (vw0 & MASK_30) : v0 + 1;
                if (keysEqual(k0, k1)) return false;
                if ((v0Tag == TAG_OBJECT || v0Tag == TAG_ARRAY) && k1 > v0 + 1
                        && !verifyContainer(v0, vw0, depth + 1)) {
                    return false;
                }
                int v1 = k1 + 1;
                long vw1 = tape[v1];
                int v1Tag = (int) (vw1 >>> 60);
                return (v1Tag != TAG_OBJECT && v1Tag != TAG_ARRAY)
                        || (int) (vw1 & MASK_30) <= v1 + 1
                        || verifyContainer(v1, vw1, depth + 1);
            }
            // Non-flat object with count >= 3: unified 4-way exempt-shape prefix
            // matcher (covers both linear <= 32 and wide > 32 keys, #378 #5).
            int i = idx + 1;
            int seen = 0;
            int[] prevKeys = null;
            if (depth < EXEMPT_DEPTH_MAX && prevNonFlatCount != null) {
                int slotBase = depth << 2;
                if (slotBase < prevNonFlatCount.length && prevNonFlatCount[slotBase] != 0) {
                    long curK0 = tape[i];
                    if ((int) (curK0 >>> 60) == TAG_STRING_CLEAN) {
                        int cLen0 = (int) curK0 & MASK_29_INT;
                        int cStart0 = (int) (curK0 >>> 29) & MASK_31_INT;
                        if (prevNonFlatCount[slotBase] == count
                                && cleanKeyMatchesWord(tape[prevNonFlatKeys[slotBase][0]], d, end, cStart0, cLen0)) {
                            prevKeys = prevNonFlatKeys[slotBase];
                        } else {
                            prevKeys = findNonFlatSlotOther(slotBase, cStart0, cLen0, count);
                        }
                    }
                }
                if (prevKeys != null) {
                    long res = kernel.matchNonFlatExempt(tape, d, end, prevKeys, idx, endIdx, count);
                    if (res >= 0L) {
                        if (res == 0L) return true;
                        int first = (int) (res >>> 32);
                        int last = (int) res;
                        if (first == last) {
                            return verifyContainer(first, tape[first], depth + 1);
                        }
                        return verifyChildRange(first, last, depth + 1);
                    }
                    seen = (int) ((res >>> 32) & 0x7FFF_FFFFL);
                    i = (int) res;
                    if (!verifyChildRange(idx + 2, i - 1, depth + 1)) return false;
                }
            }
            if (count <= DUP_LINEAR_MAX) {
                return verifyNonFlatLinearFinish(endIdx, count, depth, i, seen, prevKeys);
            }
            return verifyNonFlatWideFinish(endIdx, count, depth, i, seen, prevKeys);
        }

        private boolean matchFlatExempt(int objIdx, int count, int depth) {
            int slotBase = depth << 2;
            int[] counts = prevFlatCount;
            if (slotBase >= counts.length) return false;
            int pc0 = counts[slotBase];
            if (pc0 == 0) return false;
            final long[] tape = this.tape;
            final byte[] d = this.d;
            final int end = this.end;
            int curBase = objIdx + 1;
            long curK0 = tape[curBase];
            if ((int) (curK0 >>> 60) != TAG_STRING_CLEAN) return false;
            int cLen0 = (int) curK0 & MASK_29_INT;
            int cStart0 = (int) (curK0 >>> 29) & MASK_31_INT;
            int[] objs = prevFlatObjIdx;
            if (pc0 == count) {
                int prevBase = objs[slotBase] + 1;
                if (cleanKeyMatchesWord(tape[prevBase], d, end, cStart0, cLen0)
                        && matchFlatKeys(prevBase, curBase, count)) {
                    return true;
                }
            }
            return matchFlatExemptOther(slotBase, curBase, cStart0, cLen0, count);
        }

        private boolean matchFlatKeys(int prevBase, int curBase, int count) {
            return count >= 8
                    ? kernel.matchFlatExempt(tape, d, end, prevBase, curBase, count)
                    : flatExemptMatchSmall(tape, d, end, prevBase, curBase, count);
        }

        private static boolean flatExemptMatchSmall(long[] tape, byte[] d, int end,
                                                    int prevBase, int curBase, int count) {
            final int end8 = end - 8;
            int pIdx = prevBase + 2;
            int cIdx = curBase + 2;
            final int cLim = curBase + (count << 1);
            while (cIdx < cLim) {
                long w1 = tape[pIdx];
                long w2 = tape[cIdx];
                if (((w1 ^ w2) & TAG_AND_LEN_MASK) != 0L) return false;
                int len = (int) w1 & MASK_29_INT;
                if (len != 0) {
                    int s1 = (int) (w1 >>> 29) & MASK_31_INT;
                    int s2 = (int) (w2 >>> 29) & MASK_31_INT;
                    if (len <= 16 && s1 <= end8 && s2 <= end8) {
                        long d0 = SwarUtil.loadLong(d, s1) ^ SwarUtil.loadLong(d, s2);
                        if (len <= 8) {
                            if ((d0 & (-1L >>> -(len << 3))) != 0L) return false;
                        } else if ((d0 | (SwarUtil.loadLong(d, s1 + len - 8) ^ SwarUtil.loadLong(d, s2 + len - 8))) != 0L) {
                            return false;
                        }
                    } else if (!bytesEqualLong(d, s1, s2, len)) {
                        return false;
                    }
                }
                pIdx += 2;
                cIdx += 2;
            }
            return true;
        }

        private boolean matchFlatExemptOther(int slotBase, int curBase, int cStart0, int cLen0, int count) {
            final long[] tape = this.tape;
            final byte[] d = this.d;
            final int end = this.end;
            int[] counts = prevFlatCount;
            int[] objs = prevFlatObjIdx;
            // Prefer exact-count matches before prefix-subset matches so alternating
            // schemas with shared key 0 (e.g. 127-key vs 131-key PCP) hit their exact slot.
            for (int s = 1; s < EXEMPT_WAYS; s++) {
                int idx = slotBase + s;
                int pc = counts[idx];
                if (pc == 0) break;
                if (pc == count) {
                    int prevBase = objs[idx] + 1;
                    if (cleanKeyMatchesWord(tape[prevBase], d, end, cStart0, cLen0)
                            && matchFlatKeys(prevBase, curBase, count)) {
                        int tmpObj = objs[slotBase];
                        objs[slotBase] = objs[idx];
                        objs[idx] = tmpObj;
                        int tmpCnt = counts[slotBase];
                        counts[slotBase] = pc;
                        counts[idx] = tmpCnt;
                        return true;
                    }
                }
            }
            for (int s = 0; s < EXEMPT_WAYS; s++) {
                int idx = slotBase + s;
                int pc = counts[idx];
                if (pc == 0) return false;
                if (count < pc) {
                    int prevBase = objs[idx] + 1;
                    if (cleanKeyMatchesWord(tape[prevBase], d, end, cStart0, cLen0)
                            && matchFlatKeys(prevBase, curBase, count)) {
                        return true;
                    }
                }
            }
            return false;
        }

        private boolean verifyFlatMiss(int objIdx, int count, int depth) {
            final long[] tape = this.tape;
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
                        fp = keyFingerprint(d, (int) (kw >>> 29) & MASK_31_INT, (int) kw & MASK_29_INT, end);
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
                int hr = count <= DUP_SLOTS32_MAX
                        ? verifyFlatHash32(objIdx + 1, count)
                        : verifyFlatHashLong(objIdx + 1, count);
                if (hr < 0) return false;
                allClean = hr != 0;
            }
            if (allClean && depth < EXEMPT_DEPTH_MAX) {
                saveFlatExempt(depth, objIdx, count);
            }
            return true;
        }

        private void saveFlatExempt(int depth, int objIdx, int count) {
            if (prevFlatObjIdx == null) {
                int depths = depth < 8 ? 8 : EXEMPT_DEPTH_MAX;
                prevFlatObjIdx = new int[depths * EXEMPT_WAYS];
                prevFlatCount = new int[depths * EXEMPT_WAYS];
                prevFlatNext = new byte[depths];
            } else if (depth >= prevFlatNext.length) {
                prevFlatObjIdx = Arrays.copyOf(prevFlatObjIdx, EXEMPT_DEPTH_MAX * EXEMPT_WAYS);
                prevFlatCount = Arrays.copyOf(prevFlatCount, EXEMPT_DEPTH_MAX * EXEMPT_WAYS);
                prevFlatNext = Arrays.copyOf(prevFlatNext, EXEMPT_DEPTH_MAX);
            }
            int s = prevFlatNext[depth] & 3;
            prevFlatNext[depth] = (byte) ((s + 1) & 3);
            int idx = (depth << 2) + s;
            prevFlatObjIdx[idx] = objIdx;
            prevFlatCount[idx] = count;
        }

        private static boolean cleanKeyMatchesWord(long prevWord, byte[] d, int end, int s2, int l2) {
            int l1 = (int) prevWord & MASK_29_INT;
            if (l1 != l2) return false;
            if (l1 == 0) return true;
            int s1 = (int) (prevWord >>> 29) & MASK_31_INT;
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

        private boolean verifyChildRange(int valIdx, int maxValIdx, int childDepth) {
            final long[] tape = this.tape;
            while (valIdx <= maxValIdx) {
                long vw = tape[valIdx];
                int vTag = (int) (vw >>> 60);
                if (vTag == TAG_OBJECT || vTag == TAG_ARRAY) {
                    int next = (int) (vw & MASK_30);
                    if (next > valIdx + 1 && !verifyContainer(valIdx, vw, childDepth)) return false;
                    valIdx = next + 1;
                } else {
                    valIdx = (vTag >= TAG_OBJECT ? (int) (vw & MASK_30) : valIdx + 1) + 1;
                }
            }
            return true;
        }

        private boolean verifyNonFlatLinearFinish(int endIdx, int count, int depth,
                                                  int i, int seen, int[] prevKeys) {
            final long[] tape = this.tape;
            int[] keys = checkoutLinearKeys(depth);
            int[] fps = checkoutLinearFp(depth);
            for (int j = 0; j < seen; j++) {
                int kj = prevKeys[j];
                keys[j] = kj;
                long kw = tape[kj];
                fps[j] = keyFingerprint(d, (int) (kw >>> 29) & MASK_31_INT, (int) kw & MASK_29_INT, end);
            }
            boolean allClean = true;
            while (i < endIdx) {
                long kw = tape[i];
                int fp;
                if (((int) (kw >>> 60)) == TAG_STRING_CLEAN) {
                    fp = keyFingerprint(d, (int) (kw >>> 29) & MASK_31_INT, (int) kw & MASK_29_INT, end);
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
                long vw = tape[valIdx];
                int vTag = (int) (vw >>> 60);
                if (vTag >= TAG_OBJECT) {
                    int next = (int) (vw & MASK_30);
                    if ((vTag == TAG_OBJECT || vTag == TAG_ARRAY) && next > valIdx + 1
                            && !verifyContainer(valIdx, vw, depth + 1)) {
                        return false;
                    }
                    i = next;
                } else {
                    i = valIdx + 1;
                }
            }
            if (allClean && depth < EXEMPT_DEPTH_MAX && seen == count) {
                saveNonFlatLinearKeys(depth, keys, count);
            }
            return true;
        }

        private int[] checkoutLinearKeys(int depth) {
            if (depth >= EXEMPT_DEPTH_MAX) return new int[DUP_LINEAR_MAX];
            if (linearKeyScratch == null) linearKeyScratch = new int[EXEMPT_DEPTH_MAX][];
            int[] arr = linearKeyScratch[depth];
            if (arr == null) {
                arr = new int[DUP_LINEAR_MAX];
                linearKeyScratch[depth] = arr;
            }
            return arr;
        }

        private int[] checkoutLinearFp(int depth) {
            if (depth >= EXEMPT_DEPTH_MAX) return new int[DUP_LINEAR_MAX];
            if (linearFpScratch == null) linearFpScratch = new int[EXEMPT_DEPTH_MAX][];
            int[] arr = linearFpScratch[depth];
            if (arr == null) {
                arr = new int[DUP_LINEAR_MAX];
                linearFpScratch[depth] = arr;
            }
            return arr;
        }

        private int[] findNonFlatSlotOther(int slotBase, int cStart0, int cLen0, int count) {
            final long[] tape = this.tape;
            final byte[] d = this.d;
            final int end = this.end;
            int[] counts = prevNonFlatCount;
            int[][] shapes = prevNonFlatKeys;
            // Prefer exact-count match first (prevents e.g. 25-key tweets matching
            // a 26-key tweet's key 0 and diverging mid-object when slot 1 holds the 25-key shape).
            for (int s = 1; s < EXEMPT_WAYS; s++) {
                int idx = slotBase + s;
                int pc = counts[idx];
                if (pc == 0) break;
                if (pc == count) {
                    int[] sh = shapes[idx];
                    if (cleanKeyMatchesWord(tape[sh[0]], d, end, cStart0, cLen0)) {
                        shapes[idx] = shapes[slotBase];
                        shapes[slotBase] = sh;
                        counts[idx] = counts[slotBase];
                        counts[slotBase] = pc;
                        return sh;
                    }
                }
            }
            for (int s = 0; s < EXEMPT_WAYS; s++) {
                int idx = slotBase + s;
                int pc = counts[idx];
                if (pc == 0) return null;
                if (count < pc) {
                    int[] sh = shapes[idx];
                    if (cleanKeyMatchesWord(tape[sh[0]], d, end, cStart0, cLen0)) {
                        return sh;
                    }
                }
            }
            return null;
        }

        private void ensureNonFlatExemptArrays(int depth) {
            if (prevNonFlatKeys == null) {
                int depths = depth < 8 ? 8 : EXEMPT_DEPTH_MAX;
                prevNonFlatKeys = new int[depths * EXEMPT_WAYS][];
                prevNonFlatCount = new int[depths * EXEMPT_WAYS];
                prevNonFlatNext = new byte[depths];
            } else if (depth >= prevNonFlatNext.length) {
                prevNonFlatKeys = Arrays.copyOf(prevNonFlatKeys, EXEMPT_DEPTH_MAX * EXEMPT_WAYS);
                prevNonFlatCount = Arrays.copyOf(prevNonFlatCount, EXEMPT_DEPTH_MAX * EXEMPT_WAYS);
                prevNonFlatNext = Arrays.copyOf(prevNonFlatNext, EXEMPT_DEPTH_MAX);
            }
        }

        private void saveNonFlatLinearKeys(int depth, int[] keys, int count) {
            ensureNonFlatExemptArrays(depth);
            int s = prevNonFlatNext[depth] & 3;
            prevNonFlatNext[depth] = (byte) ((s + 1) & 3);
            int idx = (depth << 2) + s;
            int[] prev = prevNonFlatKeys[idx];
            if (prev == null || prev.length != DUP_LINEAR_MAX) prev = new int[DUP_LINEAR_MAX];
            prevNonFlatKeys[idx] = keys;
            prevNonFlatCount[idx] = count;
            linearKeyScratch[depth] = prev;
        }

        private void saveNonFlatWideKeys(int depth, int[] keys, int count) {
            ensureNonFlatExemptArrays(depth);
            int s = prevNonFlatNext[depth] & 3;
            prevNonFlatNext[depth] = (byte) ((s + 1) & 3);
            int idx = (depth << 2) + s;
            prevNonFlatKeys[idx] = keys;
            prevNonFlatCount[idx] = count;
        }

        private boolean verifyNonFlatWideFinish(int endIdx, int count, int depth,
                                                int i, int seen, int[] prevKeys) {
            if (count > DUP_SLOTS32_MAX) {
                return verifyNonFlatWideLong(endIdx, count, depth, i, seen, prevKeys);
            }
            final long[] tape = this.tape;
            final byte[] d = this.d;
            final int end = this.end;
            final long seed = JqValues.DupHashSeed.SEED;
            int cap = 64;
            while (cap * 3 <= count * 4) cap <<= 1;
            int[] slots = checkoutDupSlots32(cap);
            int mask = cap - 1;
            int[] wideKeys = new int[count];
            for (int j = 0; j < seen; j++) {
                int kj = prevKeys[j];
                wideKeys[j] = kj;
                long kw = tape[kj];
                int h = hashBytes(d, (int) (kw >>> 29) & MASK_31_INT, (int) kw & MASK_29_INT, end, seed);
                int s = h & mask;
                while (slots[s] != 0) s = (s + 1) & mask;
                slots[s] = (h & 0xFFFF_0000) | (j + 1);
            }
            boolean allClean = true;
            int firstChild = -1;
            int lastChild = -1;
            int k = seen;
            while (i < endIdx) {
                long kw = tape[i];
                int h;
                if (((int) (kw >>> 60)) == TAG_STRING_CLEAN) {
                    h = hashBytes(d, (int) (kw >>> 29) & MASK_31_INT, (int) kw & MASK_29_INT, end, seed);
                } else {
                    allClean = false;
                    h = hashKeyEsc(kw, seed);
                }
                int tag = h & 0xFFFF_0000;
                int s = h & mask;
                while (true) {
                    int entry = slots[s];
                    if (entry == 0) {
                        slots[s] = tag | (k + 1);
                        break;
                    }
                    if ((entry & 0xFFFF_0000) == tag) {
                        int existing = wideKeys[(entry & 0xFFFF) - 1];
                        if (keysEqual(existing, i)) return false;
                    }
                    s = (s + 1) & mask;
                }
                wideKeys[k++] = i;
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
            // All keys at this level are verified unique before recursing into children.
            if (allClean && depth < EXEMPT_DEPTH_MAX && k == count) {
                saveNonFlatWideKeys(depth, wideKeys, count);
            }
            if (firstChild < 0) return true;
            if (firstChild == lastChild) return verifyContainer(firstChild, tape[firstChild], depth + 1);
            return verifyChildRange(firstChild, lastChild, depth + 1);
        }

        private boolean verifyNonFlatWideLong(int endIdx, int count, int depth,
                                              int i, int seen, int[] prevKeys) {
            final long[] tape = this.tape;
            final long seed = JqValues.DupHashSeed.SEED;
            int cap = 131_072;
            while (cap * 3 <= count * 4) cap <<= 1;
            long[] slots = checkoutDupSlotsLong(cap);
            int mask = cap - 1;
            for (int j = 0; j < seen; j++) {
                int kj = prevKeys[j];
                int h = hashKey(kj, seed);
                int s = h & mask;
                while (slots[s] != 0) s = (s + 1) & mask;
                slots[s] = ((long) h << 32) | (kj + 1);
            }
            int firstChild = -1;
            int lastChild = -1;
            while (i < endIdx) {
                int h = hashKey(i, seed);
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
            if (firstChild < 0) return true;
            if (firstChild == lastChild) return verifyContainer(firstChild, tape[firstChild], depth + 1);
            return verifyChildRange(firstChild, lastChild, depth + 1);
        }

        private int[] checkoutDupSlots32(int cap) {
            int[] slots = dupSlots32;
            if (slots == null || slots.length < cap) {
                slots = new int[cap];
                dupSlots32 = slots;
            } else {
                Arrays.fill(slots, 0, cap, 0);
            }
            return slots;
        }

        private long[] checkoutDupSlotsLong(int cap) {
            long[] slots = dupSlotsLong;
            if (slots == null || slots.length < cap) {
                slots = new long[cap];
                dupSlotsLong = slots;
            } else {
                Arrays.fill(slots, 0, cap, 0L);
            }
            return slots;
        }

        /** Returns -1 on duplicate, 0 if unique with escaped keys, 1 if unique and all keys clean. */
        private int verifyFlatHash32(int base, int count) {
            final long seed = JqValues.DupHashSeed.SEED;
            // Target <= 50% load factor (4 bytes/slot) to avoid linear-probing
            // branch-misprediction storms on wide flat objects (#378 #5).
            int cap = 128;
            while (cap < (count << 1)) cap <<= 1;
            int[] slots = checkoutDupSlots32(cap);
            int res = verifyFlatHash32Clean(tape, d, end, base, count, slots, cap - 1, seed);
            if (res >= 0) return res;
            if (res == -1) return -1;
            // Escaped key encountered at k = ~res - 1 (rare): finish with escape support.
            return verifyFlatHash32Esc(base, count, slots, cap - 1, seed, (~res) - 1);
        }

        /**
         * Isolated static call-free 32-bit hash verifier for clean-key flat objects.
         * Returns {@code 1} when all keys are clean and unique, {@code -1} on duplicate,
         * or {@code ~(k + 1)} ({@code <= -2}) if key {@code k} is escaped.
         */
        private static int verifyFlatHash32Clean(long[] tape, byte[] d, int end, int base,
                                                 int count, int[] slots, int mask, long seed) {
            int ki = base;
            for (int k = 0; k < count; k++, ki += 2) {
                long kw = tape[ki];
                if ((int) (kw >>> 60) != TAG_STRING_CLEAN) {
                    return ~(k + 1);
                }
                int s1 = (int) (kw >>> 29) & MASK_31_INT;
                int l1 = (int) kw & MASK_29_INT;
                int h = hashBytes(d, s1, l1, end, seed);
                int tag = h & 0xFFFF_0000;
                int s = h & mask;
                int entry = slots[s];
                if (entry == 0) {
                    slots[s] = tag | (k + 1);
                    continue;
                }
                while (true) {
                    if ((entry & 0xFFFF_0000) == tag) {
                        int existing = base + (((entry & 0xFFFF) - 1) << 1);
                        if (cleanKeyMatchesWord(tape[existing], d, end, s1, l1)) return -1;
                    }
                    s = (s + 1) & mask;
                    entry = slots[s];
                    if (entry == 0) {
                        slots[s] = tag | (k + 1);
                        break;
                    }
                }
            }
            return 1;
        }

        private int verifyFlatHash32Esc(int base, int count, int[] slots, int mask, long seed, int startK) {
            final long[] tape = this.tape;
            final byte[] d = this.d;
            final int end = this.end;
            for (int k = startK; k < count; k++) {
                int ki = base + (k << 1);
                long kw = tape[ki];
                int h = ((int) (kw >>> 60)) == TAG_STRING_CLEAN
                        ? hashBytes(d, (int) (kw >>> 29) & MASK_31_INT, (int) kw & MASK_29_INT, end, seed)
                        : hashKeyEsc(kw, seed);
                int tag = h & 0xFFFF_0000;
                int s = h & mask;
                while (true) {
                    int entry = slots[s];
                    if (entry == 0) {
                        slots[s] = tag | (k + 1);
                        break;
                    }
                    if ((entry & 0xFFFF_0000) == tag) {
                        int existing = base + (((entry & 0xFFFF) - 1) << 1);
                        if (keysEqual(existing, ki)) return -1;
                    }
                    s = (s + 1) & mask;
                }
            }
            return 0;
        }

        /** Fallback for gigantic flat objects (> 65,535 keys). */
        private int verifyFlatHashLong(int base, int count) {
            final long[] tape = this.tape;
            final byte[] d = this.d;
            final int end = this.end;
            final long seed = JqValues.DupHashSeed.SEED;
            int cap = 131_072;
            while (cap * 3 <= count * 4) cap <<= 1;
            long[] slots = checkoutDupSlotsLong(cap);
            int mask = cap - 1;
            int allClean = 1;
            for (int k = 0; k < count; k++) {
                int ki = base + (k << 1);
                long kw = tape[ki];
                int h;
                if (((int) (kw >>> 60)) == TAG_STRING_CLEAN) {
                    h = hashBytes(d, (int) (kw >>> 29) & MASK_31_INT, (int) kw & MASK_29_INT, end, seed);
                } else {
                    allClean = 0;
                    h = hashKeyEsc(kw, seed);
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

        private int hashKey(int idx, long seed) {
            long w = tape[idx];
            if (((int) (w >>> 60)) == TAG_STRING_CLEAN) {
                return hashBytes(d, (int) (w >>> 29) & MASK_31_INT, (int) w & MASK_29_INT, end, seed);
            }
            return hashKeyEsc(w, seed);
        }

        private int hashKeyEsc(long w, long seed) {
            byte[] decoded = decodeEscKeyBytes(w);
            return hashBytes(decoded, 0, decoded.length, decoded.length, seed);
        }

        private int keyFingerprintEsc(long w) {
            byte[] decoded = decodeEscKeyBytes(w);
            return keyFingerprint(decoded, 0, decoded.length, decoded.length);
        }

        private byte[] decodeEscKeyBytes(long w) {
            int s = (int) (w >>> 29) & MASK_31_INT;
            int l = (int) w & MASK_29_INT;
            String raw = new String(d, s, l, StandardCharsets.UTF_8);
            return JqString.unescapeJson(raw, 0, raw.length(), loneReplace).getBytes(StandardCharsets.UTF_8);
        }

        private String decodeKeyString(long w) {
            int tag = (int) (w >>> 60);
            int s = (int) (w >>> 29) & MASK_31_INT;
            int l = (int) w & MASK_29_INT;
            String raw = new String(d, s, l, StandardCharsets.UTF_8);
            return tag == TAG_STRING_CLEAN ? raw : JqString.unescapeJson(raw, 0, raw.length(), loneReplace);
        }

        private boolean keysEqual(int idx1, int idx2) {
            long w1 = tape[idx1];
            long w2 = tape[idx2];
            if (((int) (w1 >>> 60)) == TAG_STRING_CLEAN && ((int) (w2 >>> 60)) == TAG_STRING_CLEAN) {
                int l1 = (int) w1 & MASK_29_INT;
                int l2 = (int) w2 & MASK_29_INT;
                if (l1 != l2) return false;
                if (l1 == 0) return true;
                int s1 = (int) (w1 >>> 29) & MASK_31_INT;
                int s2 = (int) (w2 >>> 29) & MASK_31_INT;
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
    }
}
