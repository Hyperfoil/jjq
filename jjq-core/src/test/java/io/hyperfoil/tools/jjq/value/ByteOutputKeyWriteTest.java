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
class ByteOutputKeyWriteTest {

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

    private static void writeKey(ByteOutput out, byte[] key, boolean packed) {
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
                var out = new ByteOutput(backing);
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

                var out = new ByteOutput(4);
                if (prefixChar != 0) out.writeByte(prefixChar);
                JqValues.appendJsonString(out, name);
                out.writeByte(':');
                byte[] actual = out.toByteArray();
                assertArrayEquals(expected, actual,
                        "emitted key mismatch name=" + name + " prefix=" + prefixChar);

                // Feed the same bytes through each packed/fallback writer path.
                var keyOut = new ByteOutput(4);
                writeKey(keyOut, expected, true);
                assertArrayEquals(expected, keyOut.toByteArray(),
                        "packed writer mismatch name=" + name + " prefix=" + prefixChar);
            }
        }
    }

    @Test
    void pairOverloadsRejectOutOfRangeLengths() {
        var out = new ByteOutput(64);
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
            var expected = new ByteOutput(64);
            expected.writeKey(key);
            var actual = new ByteOutput(64);
            if (len == 4) {
                actual.writeKey4(packInt(key, 0));
            } else {
                actual.writeKey4(packInt(key, 0), packInt(key, len - 4), len);
            }
            assertArrayEquals(expected.toByteArray(), actual.toByteArray(), "int pair len=" + len);
        }
        for (int len : new int[]{8, 9, 10, 15, 16}) {
            byte[] key = key(len);
            var expected = new ByteOutput(64);
            expected.writeKey(key);
            var actual = new ByteOutput(64);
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
                    var out = new ByteOutput(cap);
                    out.writeBytes(prefix);
                    writeKey(out, key, packed);
                    assertArrayEquals(expected(prefix, key, new byte[0]), out.toByteArray(),
                            "tight cap=" + cap + " len=" + len + " packed=" + packed);
                }
                // Exact-size/park-on-grow path: key write spills into tail buffer.
                var parked = ByteOutput.forExactSize(prefix.length + len - 1);
                parked.writeBytes(prefix);
                writeKey(parked, key, packed);
                assertArrayEquals(expected(prefix, key, new byte[0]), parked.toByteArray(),
                        "parked len=" + len + " packed=" + packed);
                assertEquals(prefix.length + len, parked.size());
            }
        }
    }

    @Test
    void writeQuotedBytesCoversAllLengthsAndNonQuotedNeighbors() {
        byte[] prefix = {'x', ':'};
        for (int len = 0; len <= 72; len++) {
            // Non-quote sentinels right before/after slice prove writeQuotedBytes
            // never reads src[off - 1] or src[off + len].
            byte[] src = new byte[len + 6];
            Arrays.fill(src, (byte) '!');
            for (int i = 0; i < len; i++) {
                src[3 + i] = (byte) ('a' + (i % 26));
            }
            byte[] exp = new byte[prefix.length + len + 2];
            System.arraycopy(prefix, 0, exp, 0, prefix.length);
            exp[prefix.length] = '"';
            System.arraycopy(src, 3, exp, prefix.length + 1, len);
            exp[prefix.length + 1 + len] = '"';

            byte[] backing = new byte[exp.length + 8];
            Arrays.fill(backing, (byte) 0x7E);
            var out = new ByteOutput(backing);
            out.writeBytes(prefix);
            out.writeQuotedBytes(src, 3, len);
            assertEquals(exp.length, out.size(), "size len=" + len);
            assertArrayEquals(exp, Arrays.copyOf(backing, exp.length), "bytes len=" + len);
            for (int i = exp.length; i < backing.length; i++) {
                assertEquals((byte) 0x7E, backing[i], "overrun len=" + len + " i=" + i);
            }

            // Tight growth + parkOnFirstGrow overflow
            for (int cap : new int[]{1, prefix.length, prefix.length + len + 1, exp.length}) {
                var grow = new ByteOutput(cap);
                grow.writeBytes(prefix);
                grow.writeQuotedBytes(src, 3, len);
                assertArrayEquals(exp, grow.toByteArray(), "grow cap=" + cap + " len=" + len);

                var parked = ByteOutput.forExactSize(cap);
                parked.writeBytes(prefix);
                parked.writeQuotedBytes(src, 3, len);
                assertArrayEquals(exp, parked.toByteArray(), "parked cap=" + cap + " len=" + len);
            }
        }
    }

    @Test
    void jqStringAppendToBytesCoversAllRepresentations() {
        // 1. Clean deferred bytes across lengths 0..80 (including non-quote neighbors & UTF-8)
        String[] cleanSamples = {
                "", "a", "ab", "abc", "abcd", "abcdefg", "abcdefgh", "abcdefghi",
                "0123456789abcdef", "0123456789abcdefg", "x".repeat(32), "y".repeat(65),
                "café", "日本語", "hi😀!"
        };
        for (String s : cleanSamples) {
            byte[] utf8 = s.getBytes(StandardCharsets.UTF_8);
            byte[] padded = new byte[utf8.length + 4];
            Arrays.fill(padded, (byte) '#');
            System.arraycopy(utf8, 0, padded, 2, utf8.length);
            JqString deferred = JqString.deferredBytes(padded, 2, 2 + utf8.length, false);
            byte[] expected = ("\"" + s + "\"").getBytes(StandardCharsets.UTF_8);

            var out = new ByteOutput(4);
            deferred.appendToBytes(out);
            assertArrayEquals(expected, out.toByteArray(), "clean deferred: " + s);

            var exact = ByteOutput.forExactSize(Math.max(1, expected.length - 1));
            deferred.appendToBytes(exact);
            assertArrayEquals(expected, exact.toByteArray(), "clean deferred parked: " + s);
        }

        // 2. Escaped deferred strings (must canonicalize, e.g. \/ -> /, \u0041 -> A)
        String[] rawEscaped = {"a\\/b", "line1\\nline2", "\\u0041\\uD83D\\uDE00", "\\\"q\\\"\\\\"};
        for (String raw : rawEscaped) {
            byte[] rawBytes = raw.getBytes(StandardCharsets.UTF_8);
            JqString esc = JqString.deferredBytes(rawBytes, 0, rawBytes.length, true);
            byte[] expected = esc.toJsonString().getBytes(StandardCharsets.UTF_8);
            var out = new ByteOutput(2);
            esc.appendToBytes(out);
            assertArrayEquals(expected, out.toByteArray(), "escaped deferred: " + raw);
        }

        // 3. Eager strings exercising cleanMemo transitions (0 -> 1 and 0 -> 2) and EMPTY
        String[] eagerSamples = {"", "ok", "café", "line1\nline2", "a\"b\\c\u0001"};
        for (String s : eagerSamples) {
            JqString eager = JqString.of(s);
            byte[] expected = eager.toJsonString().getBytes(StandardCharsets.UTF_8);
            for (int pass = 0; pass < 2; pass++) {
                var out = new ByteOutput(2);
                eager.appendToBytes(out);
                assertArrayEquals(expected, out.toByteArray(), "eager pass=" + pass + " s=" + s);
            }
        }

        // 4. JqObject uncached path with non-interned keys + empty/deferred/escaped values
        byte[] src = "hello-world-12345".getBytes(StandardCharsets.UTF_8);
        String[] keys = {new String("k\"0".toCharArray()), new String("k1".toCharArray()),
                new String("k2".toCharArray()), new String("k3".toCharArray())};
        JqValue[] vals = {
                JqString.deferredBytes(src, 0, src.length, false),
                JqString.EMPTY,
                JqString.of("a\nb"),
                JqObject.EMPTY
        };
        JqObject obj = JqObject.ofArrays(keys, vals, keys.length);
        byte[] expectedObj = obj.toJsonString().getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(expectedObj, JqValues.serializeToBytes(obj));
        var parkedObj = ByteOutput.forExactSize(8);
        obj.appendToBytes(parkedObj);
        assertArrayEquals(expectedObj, parkedObj.toByteArray());
    }
}
