package io.hyperfoil.tools.jjq.value;

/**
 * Shared 256-entry ASCII hex-nibble lookup table (issue #304).
 *
 * <p>{@link #HEX_NIBBLES} is indexed as {@code b & 0xFF} so the JIT can
 * eliminate the array bounds check without adjusting {@code byte} values:
 * every entry for a non-ASCII or non-hex byte is {@code -1}. All
 * {@code \\uXXXX} decoders in this package use it.</p>
 *
 * <p>Package-private on purpose: the table is mutable array state and must
 * not be exposed as public API.</p>
 */
final class HexNibbles {

    private static final byte[] HEX_NIBBLES = new byte[256];

    static {
        java.util.Arrays.fill(HEX_NIBBLES, (byte) -1);
        for (int i = 0; i < 10; i++) {
            HEX_NIBBLES['0' + i] = (byte) i;
        }
        for (int i = 0; i < 6; i++) {
            HEX_NIBBLES['a' + i] = (byte) (10 + i);
            HEX_NIBBLES['A' + i] = (byte) (10 + i);
        }
    }

    private HexNibbles() {
    }

    /** Nibble value for a byte, or {@code -1}; for the table-coverage tests. */
    static int nibble(int b) {
        return HEX_NIBBLES[b & 0xFF];
    }

    /**
     * Decode four ASCII hex bytes. An invalid nibble is {@code -1}
     * ({@code 0xFFFFFFFF}), so its sign bit survives every shift/OR and
     * the combined result is negative.
     *
     * @param bytes source bytes
     * @param pos   first hex byte
     * @return the 16-bit value, or {@code -1} when any byte is not ASCII hex
     */
    static int hex4(byte[] bytes, int pos) {
        int h0 = HEX_NIBBLES[bytes[pos] & 0xFF];
        int h1 = HEX_NIBBLES[bytes[pos + 1] & 0xFF];
        int h2 = HEX_NIBBLES[bytes[pos + 2] & 0xFF];
        int h3 = HEX_NIBBLES[bytes[pos + 3] & 0xFF];
        int value = h0 << 12 | h1 << 8 | h2 << 4 | h3;
        return value < 0 ? -1 : value;
    }

    /**
     * Return the index of the first non-hex byte in {@code [pos, end)}, or -1.
     * Used only by cold parse diagnostics to point at the exact bad digit.
     */
    static int firstBadHex(byte[] bytes, int pos, int end) {
        for (int i = pos; i < end; i++) {
            if (HEX_NIBBLES[bytes[i] & 0xFF] < 0) return i;
        }
        return -1;
    }

    /**
     * Bounds-checked variant of {@link #hex4(byte[], int)}.
     *
     * @param bytes source bytes
     * @param pos   first hex byte
     * @param end   exclusive source end
     * @return the 16-bit value, or {@code -1} for short input or non-hex bytes
     */
    static int hex4(byte[] bytes, int pos, int end) {
        if (end - pos < 4) {
            return -1;
        }
        return hex4(bytes, pos);
    }
}
