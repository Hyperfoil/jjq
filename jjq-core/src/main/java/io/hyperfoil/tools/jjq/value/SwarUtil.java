package io.hyperfoil.tools.jjq.value;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/**
 * SWAR (SIMD Within A Register) utility for processing 8 bytes in parallel
 * using standard {@code long} arithmetic. No {@code Unsafe}, no Vector API,
 * no JDK internals -- just portable Java.
 *
 * <p>Core algorithms ported from Netty's {@code SWARUtil} (Apache 2.0, 2024)
 * and Lemire's SWAR digit parsing technique.</p>
 *
 * <p>Used by the byte[]-based JSON parser to scan strings, skip whitespace,
 * and validate digits 8 bytes at a time instead of 1.</p>
 *
 * @see <a href="https://github.com/netty/netty/blob/4.1/common/src/main/java/io/netty/util/internal/SWARUtil.java">Netty SWARUtil</a>
 * @see <a href="https://lemire.me/blog/2022/01/21/swar-explained-parsing-eight-digits/">Lemire: SWAR digit parsing</a>
 */
final class SwarUtil {

    /** VarHandle for reading 8 bytes from a byte[] as a little-endian long. */
    static final VarHandle LONG_HANDLE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    /** VarHandle for reading 4 bytes from a byte[] as a big-endian int (for quad packing). */
    static final VarHandle INT_BE_HANDLE =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);

    /** VarHandle for reading 4 bytes from a byte[] as a little-endian int (for 4-digit SWAR). */
    static final VarHandle INT_LE_HANDLE =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);

    /** Big-endian 4-byte literal constants for {@link #loadInt}. */
    static final int TRUE_INT = 0x74727565; // "true"
    static final int FALS_INT = 0x66616C73; // "fals"
    static final int ALSE_INT = 0x616C7365; // "alse"
    static final int NULL_INT = 0x6E756C6C; // "null"

    /** Pre-compiled patterns for common JSON bytes. */
    static final long QUOTE_PATTERN = compilePattern((byte) '"');
    static final long BACKSLASH_PATTERN = compilePattern((byte) '\\');

    private SwarUtil() {}

    /**
     * Broadcast a byte value to all 8 lanes of a long.
     * E.g., {@code compilePattern((byte)'"')} produces {@code 0x2222222222222222L}.
     */
    static long compilePattern(byte b) {
        return (b & 0xFFL) * 0x101010101010101L;
    }

    /**
     * Apply a compiled pattern to a word. Returns a bitmask where each byte
     * that matches the pattern has its high bit (bit 7) set.
     *
     * @param word    8 bytes loaded from the input
     * @param pattern compiled pattern from {@link #compilePattern}
     * @return bitmask with high bit set on matching bytes
     */
    static long applyPattern(long word, long pattern) {
        long input = word ^ pattern;
        long tmp = (input & 0x7F7F7F7F7F7F7F7FL) + 0x7F7F7F7F7F7F7F7FL;
        return ~(tmp | input | 0x7F7F7F7F7F7F7F7FL);
    }

    /**
     * Return the byte index (0-7) of the first matching byte in the result
     * of {@link #applyPattern}. Returns 8 if no match found.
     * Uses little-endian ordering (lowest memory address = lowest bits).
     */
    static int getIndex(long patternResult) {
        return Long.numberOfTrailingZeros(patternResult) >>> 3;
    }

    /**
     * Return the index of the first zero byte in {@code [offset, end)}, or
     * {@code -1} if none exists, scanning 32 bytes per iteration with SWAR
     * zero-byte detection.
     */
    static int findZeroByte(byte[] data, int offset, int end) {
        int i = offset;
        while (i + 32 <= end) {
            long w0 = loadLong(data, i);
            long w1 = loadLong(data, i + 8);
            long w2 = loadLong(data, i + 16);
            long w3 = loadLong(data, i + 24);
            long z = ((w0 - 0x0101010101010101L) & ~w0)
                   | ((w1 - 0x0101010101010101L) & ~w1)
                   | ((w2 - 0x0101010101010101L) & ~w2)
                   | ((w3 - 0x0101010101010101L) & ~w3);
            if ((z & 0x8080808080808080L) != 0) break;
            i += 32;
        }
        while (i + 8 <= end) {
            long word = loadLong(data, i);
            long zeros = (word - 0x0101010101010101L) & ~word & 0x8080808080808080L;
            if (zeros != 0) {
                return i + (Long.numberOfTrailingZeros(zeros) >>> 3);
            }
            i += 8;
        }
        while (i < end) {
            if (data[i] == 0) return i;
            i++;
        }
        return -1;
    }

    /**
     * Load 8 bytes from a byte array as a little-endian long.
     * The caller must ensure {@code offset + 8 <= data.length}.
     */
    static long loadLong(byte[] data, int offset) {
        return (long) LONG_HANDLE.get(data, offset);
    }

    /**
     * Load 4 bytes as a big-endian int (for quad packing in field name canonicalization).
     * Big-endian preserves natural string byte order: first byte in highest bits.
     * The caller must ensure {@code offset + 4 <= data.length}.
     */
    static int loadInt(byte[] data, int offset) {
        return (int) INT_BE_HANDLE.get(data, offset);
    }

    /**
     * Load 4 bytes from a byte array as a little-endian int.
     * The caller must ensure {@code offset + 4 <= data.length}.
     */
    static int loadIntLE(byte[] data, int offset) {
        return (int) INT_LE_HANDLE.get(data, offset);
    }

    /**
     * Pack 1-3 bytes into a big-endian int, zero-padded.
     * Used for the last partial quad of short field names.
     */
    static int packPartialQuad(byte[] data, int offset, int len) {
        int q = 0;
        for (int i = 0; i < len && i < 4; i++) {
            q |= (data[offset + i] & 0xFF) << (24 - i * 8);
        }
        return q;
    }

    // ========================================================================
    //  SWAR 8-digit integer parsing (Lemire)
    // ========================================================================

    /**
     * Return true iff all 8 bytes in little-endian {@code word} are ASCII
     * digits {@code '0'..'9'}.
     */
    static boolean isEightDigits(long word) {
        return nonDigitMask(word) == 0;
    }

    /**
     * Return a bitmask whose lowest set bit identifies the first non-digit
     * byte ({@code < '0'} or {@code > '9'}) in little-endian {@code word},
     * or {@code 0} when all 8 bytes are ASCII digits.
     *
     * <p>For every leading digit byte ({@code 0x30..0x39}), both {@code b + 0x46}
     * ({@code 0x76..0x7F}) and {@code b - 0x30} ({@code 0x00..0x09}) clear bit 7
     * with zero carry/borrow into the next lane. For the first non-digit byte
     * (all 246 remaining values in {@code 0x00..0xFF}), at least one of those two
     * operations sets bit 7, so {@code Long.numberOfTrailingZeros(mask) >>> 3}
     * gives the exact leading digit count in {@code [0..7]}.</p>
     */
    static long nonDigitMask(long word) {
        return ((word + 0x4646464646464646L) | (word - 0x3030303030303030L))
                & 0x8080808080808080L;
    }

    /**
     * Parse 8 decimal digits already biased by {@code -0x3030303030303030L}
     * in little-endian byte order (byte 0 = most significant digit, each byte
     * in {@code [0..9]}) into an int in {@code [0..99_999_999]}.
     */
    static int parseEightDigitsDec(long val) {
        val = ((val * 2561L) >>> 8) & 0x00FF_00FF_00FF_00FFL;
        val = ((val * 6553601L) >>> 16) & 0x0000_FFFF_0000_FFFFL;
        return (int) ((val * ((10000L << 32) | 1L)) >>> 32);
    }

    /**
     * Parse 8 ASCII digits packed in little-endian {@code word} (byte 0 = most
     * significant digit) into an int in {@code [0..99_999_999]}. Caller must
     * verify {@link #isEightDigits(long)} first.
     */
    static int parseEightDigits(long word) {
        return parseEightDigitsDec(word - 0x3030303030303030L);
    }

    /**
     * Parse {@code n = shift >>> 3} leading ASCII digits ({@code 1..7}) packed
     * in little-endian {@code word} (byte 0 = most significant digit) into an
     * int in {@code [0..9_999_999]}. Caller must verify {@code shift} is in
     * {@code {8, 16, 24, 32, 40, 48, 56}} and bytes {@code 0..n-1} are
     * {@code '0'..'9'}.
     */
    static int parseLeadingDigits(long word, int shift) {
        return parseEightDigitsDec((word - 0x3030303030303030L) << (64 - shift));
    }

    /**
     * Return true iff {@code dec = wordLE - 0x30303030} has all 4 bytes in
     * {@code [0..9]} (i.e. all 4 bytes of {@code wordLE} are ASCII digits
     * {@code '0'..'9'}). Exact across all {@code 2^32} inputs because
     * subtraction modulo {@code 2^32} is bijective and adding {@code 0x30}
     * to bytes in {@code [0..9]} cannot carry across lanes.
     */
    static boolean isFourDigitsDec(int dec) {
        return (((dec + 0x76767676) | dec) & 0x80808080) == 0;
    }

    /**
     * Parse 4 decimal digits already biased by {@code -0x30303030} in
     * little-endian byte order (byte 0 = most significant digit) into an int
     * in {@code [0..9999]}. Caller must verify {@link #isFourDigitsDec(int)}
     * first.
     */
    static int parseFourDigitsDec(int dec) {
        return (((dec * 2561) >>> 8) & 0x00FF00FF) * 6553601 >>> 16;
    }

    // ========================================================================
    //  Whitespace detection (JSON RFC 8259: SP, TAB, LF, CR)
    // ========================================================================

    /** Pre-compiled patterns for JSON whitespace bytes. */
    static final long SPACE_PATTERN = compilePattern((byte) ' ');    // 0x20
    static final long TAB_PATTERN = compilePattern((byte) '\t');     // 0x09
    static final long NEWLINE_PATTERN = compilePattern((byte) '\n'); // 0x0A
    static final long CR_PATTERN = compilePattern((byte) '\r');      // 0x0D

    /**
     * Find the first non-whitespace byte in an 8-byte word.
     * Returns a bitmask with the high bit set on each byte that is NOT
     * one of the four JSON whitespace characters (SP, TAB, LF, CR).
     *
     * <p>Use {@link #getIndex(long)} on the result to find the byte position
     * of the first non-whitespace character (0-7), or check if the result
     * is zero to confirm all 8 bytes are whitespace.</p>
     *
     * <p>Cost: 4 XOR + 4 ADD + 4 AND + 3 OR + 1 NOT + 1 AND = ~17 ops for 8 bytes
     * (~2 ops/byte vs ~4 ops/byte for scalar comparison).</p>
     */
    static long findNonWhitespace(long word) {
        long ws = applyPattern(word, SPACE_PATTERN)
                | applyPattern(word, TAB_PATTERN)
                | applyPattern(word, NEWLINE_PATTERN)
                | applyPattern(word, CR_PATTERN);
        return ~ws & 0x8080808080808080L;
    }

    /**
     * Find the first whitespace byte in an 8-byte word.
     * Returns a bitmask with the high bit set on each byte that IS
     * one of the four JSON whitespace characters (SP, TAB, LF, CR).
     *
     * <p>Use {@link #getIndex(long)} on the result to find the byte position
     * of the first whitespace character (0-7), or check if the result is zero
     * to confirm no whitespace in the word.</p>
     */
    static long findWhitespace(long word) {
        return applyPattern(word, SPACE_PATTERN)
             | applyPattern(word, TAB_PATTERN)
             | applyPattern(word, NEWLINE_PATTERN)
             | applyPattern(word, CR_PATTERN);
    }

    // ========================================================================
    //  ASCII detection
    // ========================================================================

    /**
     * Check if 8 bytes are all ASCII (bit 7 clear on every byte).
     * A single AND + comparison -- the fastest possible 8-byte ASCII check.
     */
    static boolean isAscii8(long word) {
        return (word & 0x8080808080808080L) == 0;
    }

    /**
     * Check if all bytes in a range are ASCII using SWAR.
     * Processes 8 bytes at a time via {@link #isAscii8}, with a scalar
     * tail for remaining bytes.
     *
     * <p><b>Precondition:</b> {@code offset + length <= data.length}.
     * The caller must ensure the range is within the array bounds.
     * The {@link #loadLong} call via VarHandle will throw
     * {@link ArrayIndexOutOfBoundsException} on out-of-bounds access.</p>
     *
     * @param data   the byte array to check
     * @param offset start position (inclusive)
     * @param length number of bytes to check
     * @return true if all bytes in the range have bit 7 clear (are ASCII)
     */
    static boolean isAscii(byte[] data, int offset, int length) {
        int end = offset + length;
        // SWAR: check 8 bytes at a time
        while (offset + 8 <= end) {
            if (!isAscii8(loadLong(data, offset))) return false;
            offset += 8;
        }
        // Scalar tail for remaining < 8 bytes
        while (offset < end) {
            if ((data[offset] & 0x80) != 0) return false;
            offset++;
        }
        return true;
    }

    // ========================================================================
    //  Case conversion (ported from Netty SWARUtil / Facebook Folly)
    // ========================================================================

    /**
     * Convert 8 ASCII bytes to lowercase in ~7 operations.
     * Non-ASCII bytes and non-letter bytes are unchanged.
     */
    static long toLowerCase(long word) {
        long mask = applyUpperCasePattern(word) >>> 2;
        return word | mask;
    }

    /**
     * Convert 8 ASCII bytes to uppercase in ~7 operations.
     * Non-ASCII bytes and non-letter bytes are unchanged.
     */
    static long toUpperCase(long word) {
        long mask = applyLowerCasePattern(word) >>> 2;
        return word & ~mask;
    }

    /** Returns a bitmask with high bit set on ASCII uppercase bytes (A-Z). */
    private static long applyUpperCasePattern(long word) {
        long rotated = word & 0x7F7F7F7F7F7F7F7FL;
        rotated += 0x2525252525252525L;
        rotated &= 0x7F7F7F7F7F7F7F7FL;
        rotated += 0x1A1A1A1A1A1A1A1AL;
        rotated &= ~word;
        rotated &= 0x8080808080808080L;
        return rotated;
    }

    /** Returns a bitmask with high bit set on ASCII lowercase bytes (a-z). */
    private static long applyLowerCasePattern(long word) {
        long rotated = word & 0x7F7F7F7F7F7F7F7FL;
        rotated += 0x0505050505050505L;
        rotated &= 0x7F7F7F7F7F7F7F7FL;
        rotated += 0x1A1A1A1A1A1A1A1AL;
        rotated &= ~word;
        rotated &= 0x8080808080808080L;
        return rotated;
    }
}
