package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exhaustive parity, round-trip, boundary, {@code ByteBuffer}, {@code maxStringLength},
 * and {@code ByteOutput.forExactSize} tests for byte-direct Base64 encoding and decoding
 * (issue #354).
 */
class Base64BytesTest {

    @Test
    void encodeAndDecodeMatchJdkBase64AcrossAllLengthsChunkBoundariesAndByteValues() {
        // Every length 0..100 plus exact chunk boundaries around 192, 768, 3072, 4096, 6144, 65536.
        int[] extra = {
                191, 192, 193, 256,
                767, 768, 769, 770,
                3071, 3072, 3073, 3074,
                4095, 4096, 4097,
                6143, 6144, 6145, 6146,
                16384, 65535, 65536
        };
        int[] lengths = new int[101 + extra.length];
        for (int i = 0; i <= 100; i++) lengths[i] = i;
        System.arraycopy(extra, 0, lengths, 101, extra.length);

        Random rnd = new Random(35401);
        for (int len : lengths) {
            byte[] src = new byte[len];
            if (len == 256) {
                for (int i = 0; i < 256; i++) src[i] = (byte) i;
            } else {
                rnd.nextBytes(src);
            }
            String expectedB64 = Base64.getEncoder().encodeToString(src);
            byte[] expectedQuoted = ("\"" + expectedB64 + "\"").getBytes(StandardCharsets.UTF_8);

            // 1. Public ByteOutput.writeBase64(byte[])
            ByteOutput out = new ByteOutput(64);
            out.writeBase64(src);
            assertArrayEquals(expectedQuoted, out.toByteArray(), "writeBase64 mismatch len=" + len);

            // 2. Direct LUT encoder matches JDK byte-for-byte
            int encLen = ((len + 2) / 3) * 4;
            byte[] lutDst = new byte[encLen];
            assertEquals(encLen, Base64Bytes.encodeLut(src, 0, len, lutDst, 0));
            assertArrayEquals(expectedB64.getBytes(StandardCharsets.US_ASCII), lutDst, "LUT mismatch len=" + len);

            // 3. Slice offset overload writeBase64(src, off, len)
            byte[] padded = new byte[len + 7];
            rnd.nextBytes(padded);
            System.arraycopy(src, 0, padded, 3, len);
            ByteOutput sliceOut = new ByteOutput(32);
            sliceOut.writeBase64(padded, 3, len);
            assertArrayEquals(expectedQuoted, sliceOut.toByteArray(), "slice mismatch len=" + len);

            // 4. Exact-fit ByteOutput.forExactSize must not overflow
            ByteOutput exact = ByteOutput.forExactSize(expectedQuoted.length);
            exact.writeBase64(src);
            assertArrayEquals(expectedQuoted, exact.toByteArray(), "forExactSize mismatch len=" + len);
            assertNull(exact.overflowHead, "exact-fit forExactSize overflowed len=" + len);

            // 5. Undersized ByteOutput.forExactSize still produces exact output
            if (len <= 256) {
                ByteOutput parked = ByteOutput.forExactSize(Math.max(1, expectedQuoted.length - 1));
                parked.writeByte('[');
                parked.writeBase64(src);
                parked.writeByte(']');
                byte[] wrapped = ("[\"" + expectedB64 + "\"]").getBytes(StandardCharsets.UTF_8);
                assertArrayEquals(wrapped, parked.toByteArray(), "parked mismatch len=" + len);
            }

            // 6. Round-trip decode via JqCursor.readBase64()
            JqValues.JqCursor cursor = JqValues.strictCursor(expectedQuoted);
            assertTrue(cursor.beginDocument());
            byte[] decoded = cursor.readBase64();
            assertNotNull(decoded, "readBase64 returned null len=" + len);
            assertArrayEquals(src, decoded, "decode round-trip mismatch len=" + len);
        }
    }

    @Test
    void byteBufferHeapDirectSlicedAndReadOnlyPreservePositionAndLimit() {
        byte[] full = new byte[10_000];
        for (int i = 0; i < full.length; i++) full[i] = (byte) (i * 3 - 50);

        for (int[] range : new int[][]{{0, 0}, {5, 6}, {5, 7}, {5, 8}, {7, 70}, {0, 100}, {13, 4109}, {17, 10_000}}) {
            int pos = range[0];
            int lim = range[1];
            byte[] expectedSlice = new byte[lim - pos];
            System.arraycopy(full, pos, expectedSlice, 0, expectedSlice.length);
            byte[] expectedQuoted = ("\"" + Base64.getEncoder().encodeToString(expectedSlice) + "\"")
                    .getBytes(StandardCharsets.UTF_8);

            // Heap buffer with non-zero position/limit
            ByteBuffer heap = ByteBuffer.wrap(full.clone());
            heap.position(pos).limit(lim);
            ByteOutput out = new ByteOutput(32);
            out.writeBase64(heap);
            assertArrayEquals(expectedQuoted, out.toByteArray());
            assertEquals(pos, heap.position());
            assertEquals(lim, heap.limit());

            // Sliced heap buffer (non-zero arrayOffset)
            ByteBuffer sliced = heap.slice();
            out.reset();
            out.writeBase64(sliced);
            assertArrayEquals(expectedQuoted, out.toByteArray());
            assertEquals(0, sliced.position());
            assertEquals(expectedSlice.length, sliced.limit());

            // Read-only heap buffer (hasArray() == false)
            ByteBuffer ro = heap.asReadOnlyBuffer();
            out.reset();
            out.writeBase64(ro);
            assertArrayEquals(expectedQuoted, out.toByteArray());
            assertEquals(pos, ro.position());
            assertEquals(lim, ro.limit());

            // Direct off-heap ByteBuffer (hasArray() == false)
            ByteBuffer direct = ByteBuffer.allocateDirect(full.length);
            direct.put(full);
            direct.position(pos).limit(lim);
            out.reset();
            out.writeBase64(direct);
            assertArrayEquals(expectedQuoted, out.toByteArray());
            assertEquals(pos, direct.position());
            assertEquals(lim, direct.limit());
        }
    }

    @Test
    void nullWritesJsonNull() {
        ByteOutput out = new ByteOutput(16);
        out.writeBase64((byte[]) null);
        assertEquals("null", new String(out.toByteArray(), StandardCharsets.UTF_8));

        out.reset();
        out.writeBase64((byte[]) null, 0, 0);
        assertEquals("null", new String(out.toByteArray(), StandardCharsets.UTF_8));

        out.reset();
        out.writeBase64((ByteBuffer) null);
        assertEquals("null", new String(out.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test
    void nonCanonicalInvalidAndEscapedInputsReturnNullWithoutAdvancingCursor() {
        String[] stringFallbacks = {
                "\"YWJj\\r\\nZA==\"",    // escaped CR/LF line-broken Base64 -> fallback
                "\"YWJj ZA==\"",          // whitespace inside Base64 -> fallback
                "\"  YWJj  \"",           // whitespace padded -> fallback
                "\"YQ\"",                 // unpadded valid Base64 -> fallback
                "\"YWI\"",                // unpadded valid Base64 -> fallback
                "\"A\"",                  // invalid length -> fallback
                "\"AA=\"",                // wrong padding length -> fallback
                "\"====\"",               // invalid padding -> fallback
                "\"A===\"",               // invalid padding -> fallback
                "\"AB=C\"",               // mid-string '=' -> fallback
                "\"A=B=\"",               // invalid '=' in position 1 -> fallback
                "\"YWJj!\"",              // invalid char -> fallback
                "\"YWJ!\"",               // invalid char in 4-byte group -> fallback
                "\"YWJ\\u0063\"",         // JSON unicode escape -> fallback
                "\"YWJ\\\"c\""            // JSON quote escape -> fallback
        };
        for (String json : stringFallbacks) {
            JqValues.JqCursor cursor = JqValues.strictCursor(json.getBytes(StandardCharsets.UTF_8));
            assertTrue(cursor.beginDocument());
            assertNull(cursor.readBase64(), "expected null fallback for " + json);
            assertNotNull(cursor.readString(), "cursor position mutated on fallback for " + json);
        }

        // Legacy JSON number array -> null without advancing cursor
        JqValues.JqCursor arrCursor = JqValues.strictCursor("[65,66,67]".getBytes(StandardCharsets.UTF_8));
        assertTrue(arrCursor.beginDocument());
        assertNull(arrCursor.readBase64());
        assertTrue(arrCursor.beginArray(), "cursor mutated on non-string input");

        // Unterminated string -> null
        JqValues.JqCursor trunc = JqValues.strictCursor("\"YWJj".getBytes(StandardCharsets.UTF_8));
        assertTrue(trunc.beginDocument());
        assertNull(trunc.readBase64());

        // maxStringLength enforcement
        byte[] b64 = "\"YWJjZA==\"".getBytes(StandardCharsets.UTF_8); // content len 8
        JqValues.JqCursor tight = JqValues.strictCursor(b64, ParseOptions.defaults().withMaxStringLength(7));
        assertTrue(tight.beginDocument());
        assertNull(tight.readBase64());

        JqValues.JqCursor exact = JqValues.strictCursor(b64, ParseOptions.defaults().withMaxStringLength(8));
        assertTrue(exact.beginDocument());
        assertArrayEquals("abcd".getBytes(StandardCharsets.US_ASCII), exact.readBase64());

        // Large-chunk decode fallbacks: premature '=' or invalid char right at chunk ends (256/1024/4096/8192)
        for (int b64Len : new int[]{260, 1028, 4100, 8196, 16388}) {
            for (int badIdx : new int[]{0, 254, 255, 1022, 1023, 4094, 4095, 8190, 8191}) {
                if (badIdx >= b64Len - 4) continue;
                for (byte badByte : new byte[]{'=', '!', '\n', '\\'}) {
                    byte[] doc = new byte[b64Len + 2];
                    doc[0] = '"';
                    java.util.Arrays.fill(doc, 1, b64Len + 1, (byte) 'A');
                    doc[1 + badIdx] = badByte;
                    doc[b64Len + 1] = '"';
                    JqValues.JqCursor c = JqValues.strictCursor(doc);
                    assertTrue(c.beginDocument());
                    assertNull(c.readBase64(), "expected null fallback len=" + b64Len + " badIdx=" + badIdx + " bad=" + (char) badByte);
                    assertEquals(JqValues.JqCursor.ValueKind.STRING, c.peekValue(),
                            "cursor position mutated on large-chunk fallback");
                }
            }
        }
    }
}
