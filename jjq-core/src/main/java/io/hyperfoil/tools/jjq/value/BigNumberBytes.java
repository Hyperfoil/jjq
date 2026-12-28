package io.hyperfoil.tools.jjq.value;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * High-speed byte-direct {@link BigDecimal} and {@link BigInteger} parser
 * (issue #356) implementing a four-tier magnitude pipeline directly over UTF-8
 * ASCII digit slices with zero {@code char[]}/{@link String} copy:
 * <ol>
 *   <li><b>1–18 significant digits</b>: SWAR 4-byte / scalar {@code long}
 *       accumulation → {@link BigInteger#valueOf(long)} /
 *       {@link BigDecimal#valueOf(long, int)}.</li>
 *   <li><b>19–36 significant digits</b> (full IEEE {@code decimal128}):
 *       two 18-digit {@code long} chunks combined into a 128-bit unsigned
 *       magnitude via {@link Math#multiplyHigh} into a 16-byte slice of a
 *       pooled buffer → {@code new BigInteger(signum, buf, 0, 16)}.</li>
 *   <li><b>37–308 significant digits</b>: 18-digit chunks accumulated in base
 *       {@code 2^64} via {@link Math#unsignedMultiplyHigh} into a reusable
 *       128-byte (1024-bit) {@link HybridPool} buffer → single
 *       {@code BigInteger} construction.</li>
 *   <li><b>&gt; 308 significant digits</b>: {@code O(n^1.5)} divide-and-conquer
 *       splitting into power-of-two multiples of 308-digit blocks with lazily
 *       cached {@code 10^(308 * 2^k)} {@link BigInteger} powers (leverages JDK
 *       Karatsuba/Toom-Cook with {@code O(1)} power lookup).</li>
 * </ol>
 *
 * <p>All cursor entry points validate canonical RFC 8259 grammar and enforce
 * {@link ParseOptions} {@code maxNumberLength} and {@code maxNumberScale}
 * limits <em>before</em> allocating any {@link BigInteger} or
 * {@link BigDecimal}, leaving {@code r.pos} untouched on decline.</p>
 */
final class BigNumberBytes {

    private static final VarHandle INT_LE =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG_LE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG_BE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);
    private static final VarHandle LONG_NATIVE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.nativeOrder());
    private static final boolean LITTLE_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;

    private static final long TEN_POW_18 = 1_000_000_000_000_000_000L;

    /** Maximum significant decimal digits guaranteed to fit in 1024 unsigned bits (128 bytes): 10^308 < 2^1024. */
    private static final int MAX_BUFFER_DIGITS = 308;

    /** 16 x 64-bit limbs = 1024 bits = 128 bytes. */
    private static final int MAG_BUF_BYTES = 128;

    /** Saturation cap for exponent magnitude parsing (> Integer.MAX_VALUE + Integer.MAX_VALUE so scale overflow is exact). */
    private static final long EXP_SATURATION = 10_000_000_000L;

    /** Powers of 10 from 10^0 to 10^18 for dot-splitting <= 18-digit spans. */
    private static final long[] POW10_LONG = {
            1L, 10L, 100L, 1_000L, 10_000L, 100_000L, 1_000_000L,
            10_000_000L, 100_000_000L, 1_000_000_000L, 10_000_000_000L,
            100_000_000_000L, 1_000_000_000_000L, 10_000_000_000_000L,
            100_000_000_000_000L, 1_000_000_000_000_000L, 10_000_000_000_000_000L,
            100_000_000_000_000_000L, 1_000_000_000_000_000_000L
    };

    /** Virtual-thread-safe pool of 128-byte scratch magnitude buffers. */
    private static final HybridPool<byte[]> MAG_POOL =
            new HybridPool<>(() -> new byte[MAG_BUF_BYTES], buf -> buf.length == MAG_BUF_BYTES);

    /**
     * Lazily grown cache of {@code 10^(308 * 2^k)} {@link BigInteger} powers.
     * Index 0 is {@code 10^308}; each subsequent entry is the square of the
     * previous entry (~16 entries cover up to 20 million digits).
     */
    private static volatile BigInteger[] pow10Blocks = { BigInteger.TEN.pow(MAX_BUFFER_DIGITS) };

    private BigNumberBytes() {}

    // ------------------------------------------------------------------
    // Cursor entry points (out-of-line slow paths for JqCursor)
    // ------------------------------------------------------------------

    /**
     * Slow path for {@link JqValues.JqCursor#readBigDecimal()} when a valid
     * prefix exceeds 18 total digits; resumes scanning directly at
     * {@code scanPos} using 8-byte SWAR digit scanning without rescanning the
     * first 18 digits.
     *
     * <p>Caller already verified the sign (at {@code start} if {@code negative}),
     * no invalid leading zero on the integer part, and that all digits before
     * {@code scanPos} are valid ASCII digits. If {@code dotPos >= 0}, the
     * decimal point was already seen at {@code dotPos} and {@code scanPos} lies
     * inside the fractional digits.</p>
     */
    static BigDecimal readBigDecimalDigitsSlow(JqValues.JsonByteReader r, int start,
                                               boolean negative, int intStart,
                                               int dotPos, int scanPos) {
        final byte[] d = r.data;
        final int e = r.end;
        int p;
        if (dotPos < 0) {
            p = scanDigits(d, scanPos, e);
            if (p < e && d[p] == '.') {
                dotPos = p++;
                int fracStart = p;
                p = scanDigits(d, p, e);
                if (p == fracStart) return null;
            }
        } else {
            p = scanDigits(d, scanPos, e);
        }
        return finishBigDecimalSlow(r, start, negative, intStart, dotPos, p);
    }

    /**
     * Full-rescan slow path for {@link JqValues.JqCursor#readBigDecimal()} when
     * an exponent has more than 9 significant digits.
     */
    static BigDecimal readBigDecimalSlow(JqValues.JsonByteReader r, int start) {
        final byte[] d = r.data;
        final int e = r.end;
        int p = start;
        if (p >= e) return null;
        boolean negative = false;
        if (d[p] == '-') {
            negative = true;
            if (++p >= e) return null;
        }
        int intStart = p;
        p = scanDigits(d, p, e);
        int intDigits = p - intStart;
        if (intDigits == 0 || (intDigits > 1 && d[intStart] == '0')) {
            return null;
        }
        int dotPos = -1;
        if (p < e && d[p] == '.') {
            dotPos = p++;
            int fracStart = p;
            p = scanDigits(d, p, e);
            if (p == fracStart) return null;
        }
        return finishBigDecimalSlow(r, start, negative, intStart, dotPos, p);
    }

    private static BigDecimal finishBigDecimalSlow(JqValues.JsonByteReader r, int start,
                                                   boolean negative, int intStart,
                                                   int dotPos, int numEnd) {
        final byte[] d = r.data;
        final int e = r.end;
        int p = numEnd;
        int fracCount = dotPos >= 0 ? numEnd - dotPos - 1 : 0;
        long expMagnitude = 0;
        boolean expNegative = false;
        if (p < e && (d[p] == 'e' || d[p] == 'E')) {
            p++;
            if (p < e) {
                byte sign = d[p];
                if (sign == '-') {
                    expNegative = true;
                    p++;
                } else if (sign == '+') {
                    p++;
                }
            }
            int expRawStart = p;
            while (p + 1 < e && d[p] == '0'
                    && Integer.compareUnsigned(d[p + 1] - '0', 9) <= 0) {
                p++;
            }
            while (p < e) {
                int digit = d[p] - '0';
                if (Integer.compareUnsigned(digit, 9) > 0) break;
                if (expMagnitude < EXP_SATURATION) {
                    expMagnitude = expMagnitude * 10 + digit;
                    if (expMagnitude > EXP_SATURATION) {
                        expMagnitude = EXP_SATURATION;
                    }
                }
                p++;
            }
            if (p == expRawStart) return null;
        }
        int maxLength = r.maxNumberLength;
        if (maxLength >= 0 && p - start > maxLength) return null;
        long signedExp = expNegative ? -expMagnitude : expMagnitude;
        long scaleLong = (long) fracCount - signedExp;
        int maxScale = r.maxNumberScale;
        if (maxScale >= 0 && (scaleLong > maxScale || scaleLong < -maxScale)) return null;
        if (scaleLong < Integer.MIN_VALUE || scaleLong > Integer.MAX_VALUE) return null;

        BigDecimal result = parseBigDecimalRange(d, intStart, dotPos, numEnd, negative, (int) scaleLong);
        r.pos = p;
        return result;
    }

    /**
     * Out-of-line slow path for {@link JqValues.JqCursor#readBigInteger()} when
     * a canonical JSON integer has more than 18 digits.
     *
     * <p>Caller already verified the sign (at {@code start} if {@code negative})
     * and that bytes {@code [intStart, scanPos)} are 18 valid ASCII digits with
     * no leading zero ({@code d[intStart] != '0'}).</p>
     */
    static BigInteger readBigIntegerSlow(JqValues.JsonByteReader r, int start,
                                         boolean negative, int intStart, int scanPos) {
        final byte[] d = r.data;
        final int e = r.end;
        int p = scanDigits(d, scanPos, e);
        if (p < e) {
            byte sep = d[p];
            if (sep == '.' || sep == 'e' || sep == 'E') {
                return null;
            }
        }
        int maxLength = r.maxNumberLength;
        if (maxLength >= 0 && p - start > maxLength) {
            return null;
        }
        BigInteger result = parsePositiveBigIntegerDigits(d, intStart, p, negative);
        r.pos = p;
        return result;
    }

    /** Advance {@code p} past contiguous ASCII digits {@code '0'..'9'} using 8-byte borrow-free SWAR. */
    static int scanDigits(byte[] d, int p, int e) {
        while (p + 7 < e) {
            long w = (long) LONG_LE.get(d, p);
            if (((w & (w + 0x0606060606060606L)) & 0xF0F0F0F0F0F0F0F0L) != 0x3030303030303030L) {
                break;
            }
            p += 8;
        }
        while (p < e && Integer.compareUnsigned(d[p] - '0', 9) <= 0) {
            p++;
        }
        return p;
    }

    // ------------------------------------------------------------------
    // Shared range parsers (used by JqCursor, JqValues, and JqNumber)
    // ------------------------------------------------------------------

    /**
     * Parse validated ASCII digits in {@code buf[p..limit)} (with an optional
     * decimal point at {@code dot}, or {@code -1} if none) into a
     * {@link BigDecimal} with the exact given {@code scale}.
     *
     * <p>Strips leading zeros across {@code dot} before tier selection while
     * keeping all trailing zeros in the unscaled value so both value and scale
     * match {@link BigDecimal#BigDecimal(String)} identically. Precondition:
     * if {@code dot >= 0}, then {@code p <= dot <= limit - 2}.</p>
     */
    static BigDecimal parseBigDecimalRange(byte[] buf, int p, int dot, int limit,
                                           boolean negative, int scale) {
        // Strip leading zeros (and pass over the decimal point if encountered).
        while (p < limit) {
            byte b = buf[p];
            if (b == '0') {
                p++;
            } else if (p == dot) {
                p++;
                dot = -1;
            } else {
                break;
            }
        }
        if (p >= limit) {
            return BigDecimal.valueOf(0L, scale);
        }
        int len = limit - p;
        if (dot >= 0) {
            len--;
        }
        if (len <= 18) {
            long x = toLong(buf, p, dot, limit);
            return BigDecimal.valueOf(negative ? -x : x, scale);
        }
        if (len <= 36) {
            return toBigDecimal36(buf, p, dot, limit, negative, scale);
        }
        if (len <= MAX_BUFFER_DIGITS) {
            byte[] mag = MAG_POOL.acquire();
            try {
                BigInteger unscaled = toBigInteger308WithBuf(
                        buf, p, dot, limit, len, negative ? -1 : 1, mag);
                return new BigDecimal(unscaled, scale);
            } finally {
                MAG_POOL.release(mag);
            }
        }
        byte[] mag = MAG_POOL.acquire();
        try {
            BigInteger unscaled = toBigIntegerLargeRec(buf, p, dot, limit, len, mag);
            if (negative) {
                unscaled = unscaled.negate();
            }
            return new BigDecimal(unscaled, scale);
        } finally {
            MAG_POOL.release(mag);
        }
    }

    /**
     * Parse validated ASCII integer digits {@code buf[p..limit)} with no
     * leading zero and {@code limit - p >= 19} into a {@link BigInteger}.
     */
    static BigInteger parsePositiveBigIntegerDigits(byte[] buf, int p, int limit, boolean negative) {
        int len = limit - p;
        if (len <= 36) {
            return toBigInt36(buf, p, -1, limit, negative);
        }
        if (len <= MAX_BUFFER_DIGITS) {
            byte[] mag = MAG_POOL.acquire();
            try {
                return toBigInteger308WithBuf(buf, p, -1, limit, len, negative ? -1 : 1, mag);
            } finally {
                MAG_POOL.release(mag);
            }
        }
        byte[] mag = MAG_POOL.acquire();
        try {
            BigInteger unscaled = toBigIntegerLargeRec(buf, p, -1, limit, len, mag);
            return negative ? unscaled.negate() : unscaled;
        } finally {
            MAG_POOL.release(mag);
        }
    }

    /**
     * Materialize a normalized deferred integer literal (optional {@code '-'}
     * followed by &gt;= 19 significant ASCII digits, no leading zero, no dot or
     * exponent) into a scale-0 {@link BigDecimal}.
     *
     * <p>Replaces the previous {@code O(n^2)} sequential loop in
     * {@link JqNumber#decimalFromDeferred(String)} with the 19–36 128-bit fast
     * path (zero {@code byte[]} copy), 37–308 128-byte buffer, and &gt; 308
     * {@code O(n^1.5)} divide-and-conquer.</p>
     */
    static BigDecimal decimalFromDeferred(String digits) {
        boolean negative = digits.charAt(0) == '-';
        int start = negative ? 1 : 0;
        int end = digits.length();
        int len = end - start;
        if (len <= 36) {
            int split = end - 18;
            long x1 = parseLongChars(digits, start, split);
            long x2 = parseLongChars(digits, split, end);
            return new BigDecimal(combine128(x1, x2, negative));
        }
        byte[] ascii = digits.getBytes(StandardCharsets.ISO_8859_1);
        return new BigDecimal(parsePositiveBigIntegerDigits(ascii, start, end, negative));
    }

    // ------------------------------------------------------------------
    // Tier 2: 19..36 significant digits (128-bit fast path)
    // ------------------------------------------------------------------

    private static BigDecimal toBigDecimal36(byte[] buf, int p, int dot, int limit,
                                             boolean negative, int scale) {
        int pos = limit - 18;
        if (dot >= pos) {
            pos--;
        }
        long x1 = toLong(buf, p, dot, pos);
        long x2 = (dot >= pos) ? digits18WithDot(buf, pos, dot) : digits18(buf, pos);
        long q = x1 * TEN_POW_18;
        long l = q + x2;
        long h = Math.multiplyHigh(x1, TEN_POW_18) + ((~l & q) >>> 63);
        if (h == 0L) {
            if (l >= 0L) {
                return BigDecimal.valueOf(negative ? -l : l, scale);
            }
            if (negative && l == Long.MIN_VALUE) {
                return BigDecimal.valueOf(Long.MIN_VALUE, scale);
            }
        }
        byte[] mag = MAG_POOL.acquire();
        try {
            LONG_BE.set(mag, 0, h);
            LONG_BE.set(mag, 8, l);
            return new BigDecimal(new BigInteger(negative ? -1 : 1, mag, 0, 16), scale);
        } finally {
            MAG_POOL.release(mag);
        }
    }

    private static BigInteger toBigInt36(byte[] buf, int p, int dot, int limit, boolean negative) {
        int pos = limit - 18;
        if (dot >= pos) {
            pos--;
        }
        long x1 = toLong(buf, p, dot, pos);
        long x2 = (dot >= pos) ? digits18WithDot(buf, pos, dot) : digits18(buf, pos);
        return combine128(x1, x2, negative);
    }

    private static BigInteger combine128(long x1, long x2, boolean negative) {
        long q = x1 * TEN_POW_18;
        long l = q + x2;
        long h = Math.multiplyHigh(x1, TEN_POW_18) + ((~l & q) >>> 63);
        if (h == 0L) {
            if (l >= 0L) {
                return BigInteger.valueOf(negative ? -l : l);
            }
            if (negative && l == Long.MIN_VALUE) {
                return BigInteger.valueOf(Long.MIN_VALUE);
            }
        }
        byte[] mag = MAG_POOL.acquire();
        try {
            LONG_BE.set(mag, 0, h);
            LONG_BE.set(mag, 8, l);
            return new BigInteger(negative ? -1 : 1, mag, 0, 16);
        } finally {
            MAG_POOL.release(mag);
        }
    }

    /** Unsigned (positive) 19..36-digit leaf helper reusing caller's {@code mag} buffer. */
    private static BigInteger toBigInt36WithBuf(byte[] buf, int p, int dot, int limit, byte[] mag) {
        int pos = limit - 18;
        if (dot >= pos) {
            pos--;
        }
        long x1 = toLong(buf, p, dot, pos);
        long x2 = (dot >= pos) ? digits18WithDot(buf, pos, dot) : digits18(buf, pos);
        long q = x1 * TEN_POW_18;
        long l = q + x2;
        long h = Math.multiplyHigh(x1, TEN_POW_18) + ((~l & q) >>> 63);
        if (h == 0L && l >= 0L) {
            return BigInteger.valueOf(l);
        }
        LONG_BE.set(mag, 0, h);
        LONG_BE.set(mag, 8, l);
        return new BigInteger(1, mag, 0, 16);
    }

    // ------------------------------------------------------------------
    // Tier 3: 37..308 significant digits (128-byte magnitude buffer)
    // ------------------------------------------------------------------

    /**
     * Accumulate 37..308 significant digits (first digit guaranteed non-zero)
     * into the caller-supplied 128-byte {@code mag} buffer in base {@code 2^64}
     * and construct a single {@link BigInteger}.
     */
    private static BigInteger toBigInteger308WithBuf(byte[] buf, int p, int dot, int limit,
                                                     int len, int signum, byte[] mag) {
        // ceil(len * log2(10) / 64) - 1, in byte units (stride 8).
        // 222930821 / 2^32 = 0.0519051265... > log2(10) / 64 = 0.05190512648...
        int last = ((int) ((len * 222930821L) >>> 32)) << 3;
        for (int i = 0; i < last; i += 8) {
            LONG_NATIVE.set(mag, i, 0L);
        }
        int head = len % 18;
        if (head == 0) {
            head = 18;
        }
        int pos = p + head;
        long x;
        if (dot >= p && dot < pos) {
            pos++;
            x = (head == 18) ? digits18WithDot(buf, p, dot) : toLong(buf, p, dot, pos);
        } else {
            x = (head == 18) ? digits18(buf, p) : toLong(buf, p, pos);
        }
        LONG_NATIVE.set(mag, last, x);

        int first = last;
        while (pos < limit) {
            if (dot >= pos && dot < pos + 18) {
                x = digits18WithDot(buf, pos, dot);
                pos += 19;
            } else {
                x = digits18(buf, pos);
                pos += 18;
            }
            if (first > 0) {
                first -= 8;
            }
            int i = last;
            while (true) {
                long m = (long) LONG_NATIVE.get(mag, i);
                long mq = m * TEN_POW_18;
                x += mq;
                LONG_NATIVE.set(mag, i, x);
                i -= 8;
                if (i < first) {
                    break;
                }
                // Incoming carry x_in <= 10^18 < 2^63 (bit 63 == 0), so
                // unsigned carry of (mq + x_in) is exact: (~x & mq) >>> 63.
                x = Math.unsignedMultiplyHigh(m, TEN_POW_18) + ((~x & mq) >>> 63);
            }
        }
        if (LITTLE_ENDIAN) {
            for (int i = 0; i <= last; i += 8) {
                LONG_BE.set(mag, i, (long) LONG_NATIVE.get(mag, i));
            }
        }
        return new BigInteger(signum, mag, 0, last + 8);
    }

    // ------------------------------------------------------------------
    // Tier 4: > 308 significant digits (O(n^1.5) divide-and-conquer)
    // ------------------------------------------------------------------

    /**
     * Recursive non-negative divide-and-conquer over validated digits
     * {@code buf[p..limit)} with optional {@code dot} ({@code -1} if none,
     * otherwise {@code p <= dot <= limit - 2}). Reuses a single caller-acquired
     * 128-byte {@code mag} buffer across all leaves.
     */
    private static BigInteger toBigIntegerLargeRec(byte[] buf, int p, int dot, int limit,
                                                   int len, byte[] mag) {
        // Strip leading zeros in subranges (e.g. right half of 10000...0000) so
        // all-zero blocks return BigInteger.ZERO immediately and every leaf
        // reaching BigInteger(1, mag, ...) is guaranteed strictly positive.
        while (p < limit) {
            byte b = buf[p];
            if (b == '0') {
                p++;
                len--;
            } else if (p == dot) {
                p++;
                dot = -1;
            } else {
                break;
            }
        }
        if (len == 0) {
            return BigInteger.ZERO;
        }
        if (len <= 18) {
            return BigInteger.valueOf(toLong(buf, p, dot, limit));
        }
        if (len <= 36) {
            return toBigInt36WithBuf(buf, p, dot, limit, mag);
        }
        if (len <= MAX_BUFFER_DIGITS) {
            return toBigInteger308WithBuf(buf, p, dot, limit, len, 1, mag);
        }

        int blocks = (len + MAX_BUFFER_DIGITS - 1) / MAX_BUFFER_DIGITS; // >= 2
        int rightBlocks = Integer.highestOneBit(blocks - 1);            // 2^k, 1 <= rightBlocks < blocks
        int k = Integer.numberOfTrailingZeros(rightBlocks);
        int rightLen = MAX_BUFFER_DIGITS << k;                          // 308 * 2^k < len
        int leftLen = len - rightLen;                                   // >= 1
        int midPos = limit - rightLen;

        BigInteger hi;
        BigInteger lo;
        if (dot < 0) {
            hi = toBigIntegerLargeRec(buf, p, -1, midPos, leftLen, mag);
            lo = toBigIntegerLargeRec(buf, midPos, -1, limit, rightLen, mag);
        } else if (dot == midPos - 1) {
            // Dot falls strictly between left and right halves: neither half contains it.
            hi = toBigIntegerLargeRec(buf, p, -1, dot, leftLen, mag);
            lo = toBigIntegerLargeRec(buf, midPos, -1, limit, rightLen, mag);
        } else if (dot >= midPos) {
            // Dot falls strictly inside the right half (midPos - 1 < dot <= limit - 2).
            midPos--;
            hi = toBigIntegerLargeRec(buf, p, -1, midPos, leftLen, mag);
            lo = toBigIntegerLargeRec(buf, midPos, dot, limit, rightLen, mag);
        } else {
            // Dot falls strictly inside the left half (p <= dot <= midPos - 2).
            hi = toBigIntegerLargeRec(buf, p, dot, midPos, leftLen, mag);
            lo = toBigIntegerLargeRec(buf, midPos, -1, limit, rightLen, mag);
        }

        BigInteger shifted = hi.multiply(pow10Block(k));
        return lo.signum() == 0 ? shifted : shifted.add(lo);
    }

    private static BigInteger pow10Block(int k) {
        BigInteger[] table = pow10Blocks;
        if (k < table.length) {
            return table[k];
        }
        return growPow10Blocks(k);
    }

    private static synchronized BigInteger growPow10Blocks(int k) {
        BigInteger[] table = pow10Blocks;
        if (k < table.length) {
            return table[k];
        }
        BigInteger[] next = Arrays.copyOf(table, k + 1);
        BigInteger prev = table[table.length - 1];
        for (int i = table.length; i <= k; i++) {
            prev = prev.multiply(prev);
            next[i] = prev;
        }
        pow10Blocks = next;
        return prev;
    }

    // ------------------------------------------------------------------
    // SWAR ASCII digit parsers
    // ------------------------------------------------------------------

    /** Parse up to 18 validated ASCII digits, skipping an optional dot in {@code [p, limit)}. */
    private static long toLong(byte[] buf, int p, int dot, int limit) {
        if (dot >= p && dot < limit) {
            int fracDigits = limit - dot - 1;
            return toLong(buf, p, dot) * POW10_LONG[fracDigits] + toLong(buf, dot + 1, limit);
        }
        return toLong(buf, p, limit);
    }

    /** Parse 0..18 validated ASCII digits from {@code buf[p..limit)} using 4-byte SWAR. */
    private static long toLong(byte[] buf, int p, int limit) {
        long x = 0;
        int pos = p;
        while (pos + 3 < limit) {
            int v = (int) INT_LE.get(buf, pos) - 0x30303030;
            v = (((v * 2561) >>> 8) & 0x00FF00FF) * 6553601 >>> 16;
            x = x * 10000L + v;
            pos += 4;
        }
        while (pos < limit) {
            x = x * 10L + (buf[pos++] - '0');
        }
        return x;
    }

    /** Parse 18 contiguous validated ASCII digits at {@code buf[pos..pos+17]} via 8-byte SWAR. */
    private static long digits18(byte[] buf, int pos) {
        long dec1 = ((long) LONG_LE.get(buf, pos) - 0x3030303030303030L) * 2561L;
        long hi9 = ((((dec1 >>> 8) & 0x000000FF000000FFL) * 42949672960001000L
                + ((dec1 >>> 24) & 0x000000FF000000FFL) * 429496729600010L) >>> 32)
                + buf[pos + 8];
        long dec2 = ((long) LONG_LE.get(buf, pos + 9) - 0x3030303030303030L) * 2561L;
        long lo9 = ((((dec2 >>> 8) & 0x000000FF000000FFL) * 42949672960001000L
                + ((dec2 >>> 24) & 0x000000FF000000FFL) * 429496729600010L) >>> 32)
                + buf[pos + 17];
        return hi9 * 1_000_000_000L + lo9 - 48_000_000_048L;
    }

    /**
     * Parse 18 validated ASCII digits from 19 bytes {@code buf[pos..pos+18]}
     * containing a single decimal point at {@code dot} ({@code pos <= dot <= pos + 17}),
     * blending two overlapping 8-byte loads to exclude the dot branchlessly.
     */
    private static long digits18WithDot(byte[] buf, int pos, int dot) {
        int k = dot - pos;
        int n1 = Math.min(k, 8);
        long m1 = ((1L << (n1 << 3)) - 1L) | -(n1 >> 3);
        long w1 = ((long) LONG_LE.get(buf, pos) & m1) | ((long) LONG_LE.get(buf, pos + 1) & ~m1);
        long dec1 = (w1 - 0x3030303030303030L) * 2561L;
        long hi9 = ((((dec1 >>> 8) & 0x000000FF000000FFL) * 42949672960001000L
                + ((dec1 >>> 24) & 0x000000FF000000FFL) * 429496729600010L) >>> 32)
                + buf[pos + 8 + ((k - 9) >>> 31)];

        int n2 = Math.min(Math.max(k - 9, 0), 8);
        long m2 = ((1L << (n2 << 3)) - 1L) | -(n2 >> 3);
        long w2 = ((long) LONG_LE.get(buf, pos + 9) & m2) | ((long) LONG_LE.get(buf, pos + 10) & ~m2);
        long dec2 = (w2 - 0x3030303030303030L) * 2561L;
        long lo9 = ((((dec2 >>> 8) & 0x000000FF000000FFL) * 42949672960001000L
                + ((dec2 >>> 24) & 0x000000FF000000FFL) * 429496729600010L) >>> 32)
                + buf[pos + 18];
        return hi9 * 1_000_000_000L + lo9 - 48_000_000_048L;
    }

    private static long parseLongChars(String s, int from, int to) {
        long x = 0;
        for (int i = from; i < to; i++) {
            x = x * 10L + (s.charAt(i) - '0');
        }
        return x;
    }
}
