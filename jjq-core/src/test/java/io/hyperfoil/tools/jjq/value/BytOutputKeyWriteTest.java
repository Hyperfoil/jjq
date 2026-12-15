package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Pin for packed constant-key writes (issue #312): every length tier,
 * overlapping-store boundary, non-ASCII key byte, and buffer growth edge.
 */
class BytOutputKeyWriteTest {

    private static byte[] key(int len) {
        byte[] key = new byte[len];
        for (int i = 0; i < len; i++) {
            key[i] = (byte) (0x21 + (i * 37 + len * 11) % 0x7E);
        }
        // Exercise high-bit bytes as well (UTF-8 key bytes).
        if (len > 0) key[0] = (byte) 0xC3;
        if (len > 2) key[len - 1] = (byte) 0xA9;
        return key;
    }

    private static int packInt(byte[] key, int off) {
        return ((key[off] & 0xFF) << 24)
                | ((key[off + 1] & 0xFF) << 16)
                | ((key[off + 2] & 0xFF) << 8)
                | (key[off + 3] & 0xFF);
    }

    private static long packLong(byte[] key, int off) {
        long v = 0;
        for (int i = 0; i < 8; i++) v = (v << 8) | (key[off + i] & 0xFFL);
        return v;
    }

    private static void writeKey(BytOutput out, byte[] key, boolean packed) {
        int len = key.length;
        if (packed && len >= 4 && len <= 7) {
            if (len == 4) {
                out.writeKey4(packInt(key, 0));
            } else {
                out.writeKey4(packInt(key, 0), packInt(key, len - 4), len);
            }
        } else if (packed && len >= 8 && len <= 16) {
            if (len == 8) {
                out.writeKey8(packLong(key, 0));
            } else {
                out.writeKey8(packLong(key, 0), packLong(key, len - 8), len);
            }
        } else {
            out.writeKey(key);
        }
    }

    private static byte[] expected(byte[] prefix, byte[] key, byte[] suffix) {
        byte[] expected = new byte[prefix.length + key.length + suffix.length];
        System.arraycopy(prefix, 0, expected, 0, prefix.length);
        System.arraycopy(key, 0, expected, prefix.length, key.length);
        System.arraycopy(suffix, 0, expected, prefix.length + key.length, suffix.length);
        return expected;
    }

    @Test
    void allLengthsMatchReferenceWithoutOverwritingNeighbors() {
        byte[] prefix = {'p', 'r', 'e'};
        byte[] suffix = {'s', 'u', 'f'};
        for (int len = 0; len <= 24; len++) {
            byte[] key = key(len);
            for (boolean packed : new boolean[]{false, true}) {
                // Raw buffer with sentinels detects any store past the key end.
                byte[] backing = new byte[prefix.length + len + suffix.length + 8];
                Arrays.fill(backing, (byte) 0x7E);
                var out = new BytOutput(backing);
                out.writeBytes(prefix);
                writeKey(out, key, packed);
                out.writeBytes(suffix);
                assertEquals(prefix.length + len + suffix.length, out.size(),
                        "size for len=" + len + " packed=" + packed);
                byte[] expected = expected(prefix, key, suffix);
                assertArrayEquals(expected, Arrays.copyOf(backing, expected.length),
                        "bytes for len=" + len + " packed=" + packed);
                for (int i = expected.length; i < backing.length; i++) {
                    assertEquals((byte) 0x7E, backing[i],
                            "write overran key end at len=" + len + " packed=" + packed + " i=" + i);
                }
            }
        }
    }

    @Test
    void packedKeyBytesMatchJsonEscapingReference() {
        String[] names = {"", "a", "ab", "abc", "abcd", "abcde", "abcdefg", "abcdefgh",
                "abcdefghi", "abcdefghijklm", "abcdefghijklmn", "abcdefghijklmno",
                "a\"b\\c", "café", "日本語"};
        for (String name : names) {
            for (char prefixChar : new char[]{0, '{', ','}) {
                var ref = new StringBuilder();
                if (prefixChar != 0) ref.append(prefixChar);
                JqValues.appendJsonString(ref, name);
                ref.append(':');
                byte[] expected = ref.toString().getBytes(StandardCharsets.UTF_8);

                var out = new BytOutput(4);
                if (prefixChar != 0) out.writeByte(prefixChar);
                JqValues.appendJsonString(out, name);
                out.writeByte(':');
                byte[] actual = out.toByteArray();
                assertArrayEquals(expected, actual,
                        "emitted key mismatch name=" + name + " prefix=" + prefixChar);

                // Feed the same bytes through each packed/fallback writer path.
                var keyOut = new BytOutput(4);
                writeKey(keyOut, expected, true);
                assertArrayEquals(expected, keyOut.toByteArray(),
                        "packed writer mismatch name=" + name + " prefix=" + prefixChar);
            }
        }
    }

    @Test
    void pairOverloadsRejectOutOfRangeLengths() {
        var out = new BytOutput(64);
        for (int len : new int[]{Integer.MIN_VALUE, -1, 0, 1, 2, 3, 9, 16, Integer.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> out.writeKey4(0, 0, len),
                    "writeKey4 len=" + len);
        }
        for (int len : new int[]{Integer.MIN_VALUE, -1, 0, 1, 7, 17, Integer.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> out.writeKey8(0L, 0L, len),
                    "writeKey8 len=" + len);
        }
        assertEquals(0, out.size(), "rejected writes must not advance the buffer");
    }

    @Test
    void pairOverloadsHandleBoundaryLengths() {
        for (int len : new int[]{4, 5, 6, 7, 8}) {
            byte[] key = key(len);
            var expected = new BytOutput(64);
            expected.writeKey(key);
            var actual = new BytOutput(64);
            if (len == 4) {
                actual.writeKey4(packInt(key, 0));
            } else {
                actual.writeKey4(packInt(key, 0), packInt(key, len - 4), len);
            }
            assertArrayEquals(expected.toByteArray(), actual.toByteArray(), "int pair len=" + len);
        }
        for (int len : new int[]{8, 9, 10, 15, 16}) {
            byte[] key = key(len);
            var expected = new BytOutput(64);
            expected.writeKey(key);
            var actual = new BytOutput(64);
            if (len == 8) {
                actual.writeKey8(packLong(key, 0));
            } else {
                actual.writeKey8(packLong(key, 0), packLong(key, len - 8), len);
            }
            assertArrayEquals(expected.toByteArray(), actual.toByteArray(), "long pair len=" + len);
        }
    }

    @Test
    void packedWritesGrowExactAndTightBuffers() {
        byte[] prefix = {1, 2, 3, 4, 5};
        for (int len = 4; len <= 16; len++) {
            byte[] key = key(len);
            for (boolean packed : new boolean[]{false, true}) {
                for (int extra : new int[]{0, -1}) { // exact fit, then one byte too small
                    int cap = prefix.length + len + extra;
                    var out = new BytOutput(cap);
                    out.writeBytes(prefix);
                    writeKey(out, key, packed);
                    assertArrayEquals(expected(prefix, key, new byte[0]), out.toByteArray(),
                            "tight cap=" + cap + " len=" + len + " packed=" + packed);
                }
                // Exact-size/park-on-grow path: key write spills into tail buffer.
                var parked = BytOutput.forExactSize(prefix.length + len - 1);
                parked.writeBytes(prefix);
                writeKey(parked, key, packed);
                assertArrayEquals(expected(prefix, key, new byte[0]), parked.toByteArray(),
                        "parked len=" + len + " packed=" + packed);
                assertEquals(prefix.length + len, parked.size());
            }
        }
    }
}
