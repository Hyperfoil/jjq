package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for API & diagnostics parity across core parsers:
 * slice bounds checks, {@code parseDocumentStrict(byte[], int, int)},
 * {@code parseAllStrict}, {@code ByteBuffer} entry points, and bounded
 * UTF-8-safe duplicate-key diagnostics.
 */
class ApiAndDiagnosticsParityTest {

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void sliceAndNullValidationConsistentAcrossEntryPoints() {
        byte[] sample = utf8("{\"a\":1}");

        // Null checks
        assertThrows(NullPointerException.class, () -> JqValues.parse((byte[]) null));
        assertThrows(NullPointerException.class, () -> JqValues.parse((byte[]) null, 0, 0));
        assertThrows(NullPointerException.class, () -> JqValues.parse((java.io.InputStream) null));
        assertThrows(NullPointerException.class, () -> JqValues.parse((ByteBuffer) null));
        assertThrows(NullPointerException.class, () -> JqValues.parseStrict((ByteBuffer) null));
        assertThrows(NullPointerException.class, () -> JqValues.parseStrict((ByteBuffer) null, ParseOptions.defaults()));
        assertThrows(NullPointerException.class, () -> JqValues.parseStrict(ByteBuffer.wrap(sample), null));
        assertThrows(NullPointerException.class, () -> JqValues.parseAll((String) null));
        assertThrows(NullPointerException.class, () -> JqValues.parseAll((byte[]) null));
        assertThrows(NullPointerException.class, () -> JqValues.parseAll((byte[]) null, 0, 0));
        assertThrows(NullPointerException.class, () -> JqValues.parseAll((java.io.InputStream) null));
        assertThrows(NullPointerException.class, () -> JqValues.parseAllStrict((String) null));
        assertThrows(NullPointerException.class, () -> JqValues.parseAllStrict((byte[]) null));
        assertThrows(NullPointerException.class, () -> JqValues.parseAllStrict((byte[]) null, 0, 0));
        assertThrows(NullPointerException.class, () -> JqValues.parseAllStrict((java.io.InputStream) null));
        assertThrows(NullPointerException.class, () -> JqValues.parseDocument((ByteBuffer) null));
        assertThrows(NullPointerException.class, () -> JqValues.parseDocumentStrict((ByteBuffer) null));
        assertThrows(NullPointerException.class, () -> JqValues.parseDocumentStrict((byte[]) null, 0, 0));
        assertThrows(NullPointerException.class, () -> JqValues.strictCursor(null, 0, 0));
        assertThrows(NullPointerException.class, () -> JqValues.strictCursor(null, 0, 0, ParseOptions.defaults()));
        assertThrows(NullPointerException.class, () -> JqValues.strictCursor(sample, 0, sample.length, null));
        assertThrows(NullPointerException.class, () -> JqValues.strictValidate(null, 0, 0, ParseOptions.defaults()));
        assertThrows(NullPointerException.class, () -> JqValues.strictValidate(sample, 0, sample.length, null));

        // Out-of-bounds slices throw IndexOutOfBoundsException
        assertThrows(IndexOutOfBoundsException.class, () -> JqValues.parse(sample, -1, 2));
        assertThrows(IndexOutOfBoundsException.class, () -> JqValues.parse(sample, 5, 10));
        assertThrows(IndexOutOfBoundsException.class, () -> JqValues.parseAll(sample, -1, 2));
        assertThrows(IndexOutOfBoundsException.class, () -> JqValues.parseAll(sample, 2, 10));
        assertThrows(IndexOutOfBoundsException.class, () -> JqValues.parseAllStrict(sample, -1, 2));
        assertThrows(IndexOutOfBoundsException.class, () -> JqValues.parseAllStrict(sample, 2, 10));
        assertThrows(IndexOutOfBoundsException.class, () -> JqValues.parseDocument(sample, -1, 2));
        assertThrows(IndexOutOfBoundsException.class, () -> JqValues.parseDocumentStrict(sample, -1, 2));
        assertThrows(IndexOutOfBoundsException.class, () -> JqValues.parseDocumentStrict(sample, 4, 10));
        assertThrows(IndexOutOfBoundsException.class, () -> JqValues.strictCursor(sample, -1, 2));
        assertThrows(IndexOutOfBoundsException.class, () -> JqValues.strictCursor(sample, 4, 10, ParseOptions.defaults()));
        assertThrows(IndexOutOfBoundsException.class, () -> JqValues.strictValidate(sample, -1, 2, ParseOptions.defaults()));
        assertThrows(IndexOutOfBoundsException.class, () -> JqValues.strictValidate(sample, 4, 10, ParseOptions.defaults()));
    }

    @Test
    void parseDocumentStrictSliceDefaultOverload() {
        byte[] buf = utf8("GARBAGE{\"k\":\"hello\",\"n\":42}TRAILING");
        JqDocument doc = JqValues.parseDocumentStrict(buf, 7, buf.length - 15);
        assertEquals("hello", doc.toJqValue().getField("k").stringValue());
        assertEquals(42L, doc.toJqValue().getField("n").longValue());

        byte[] bad = utf8("XXX{\"k\":1,\n\"k\":2}YYY");
        JsonParseException ex = assertThrows(JsonParseException.class,
                () -> JqValues.parseDocumentStrict(bad, 3, bad.length - 6));
        assertEquals(2, ex.line());
        assertEquals("Duplicate key", ex.reason());
    }

    @Test
    void parseAllStrictParityAcrossInputsAndPolicies() throws IOException {
        // Empty and whitespace-only -> empty list
        assertEquals(List.of(), JqValues.parseAllStrict(""));
        assertEquals(List.of(), JqValues.parseAllStrict("   \n\t "));
        assertEquals(List.of(), JqValues.parseAllStrict(new byte[0]));
        assertEquals(List.of(), JqValues.parseAllStrict(new ByteArrayInputStream(new byte[0])));

        // Concatenated values: containers, strings, numbers, booleans, null
        String multi = "{\"a\":1}{\"b\":2}[1,2][3]\"x\"\"y\"123{}true[1]false\"z\" 42\nnull";
        List<JqValue> fromStr = JqValues.parseAllStrict(multi);
        List<JqValue> fromBytes = JqValues.parseAllStrict(utf8(multi));
        byte[] padded = utf8("<<<" + multi + ">>>");
        List<JqValue> fromSlice = JqValues.parseAllStrict(padded, 3, padded.length - 6);
        List<JqValue> fromStream = JqValues.parseAllStrict(new ByteArrayInputStream(utf8(multi)));
        assertEquals(14, fromStr.size());
        assertEquals(fromStr, fromBytes);
        assertEquals(fromStr, fromSlice);
        assertEquals(fromStr, fromStream);
        assertEquals(JqNull.NULL, fromStr.get(13));

        // Unseparated adjacent scalars must be rejected consistently with JsonStreamReader.streamStrict
        for (String bad : new String[]{"123true", "truefalse", "1.2.3", "null1", "false1"}) {
            assertThrows(JsonParseException.class, () -> JqValues.parseAllStrict(bad),
                    "String should reject: " + bad);
            assertThrows(JsonParseException.class, () -> JqValues.parseAllStrict(utf8(bad)),
                    "byte[] should reject: " + bad);
            assertThrows(JsonParseException.class,
                    () -> JqValues.parseAllStrict(new ByteArrayInputStream(utf8(bad))),
                    "InputStream should reject: " + bad);
        }

        // Leading BOM honored once (STRIP vs REJECT), mid-stream BOM rejected always
        String withLeadingBom = "\uFEFF{\"a\":1}\n{\"b\":2}";
        assertEquals(2, JqValues.parseAllStrict(withLeadingBom).size());
        assertEquals(2, JqValues.parseAllStrict(utf8(withLeadingBom)).size());
        assertEquals(2, JqValues.parseAllStrict(new ByteArrayInputStream(utf8(withLeadingBom))).size());

        ParseOptions rejectBom = ParseOptions.defaults().withBomPolicy(ParseOptions.BomPolicy.REJECT);
        assertThrows(JsonParseException.class, () -> JqValues.parseAllStrict(withLeadingBom, rejectBom));
        assertThrows(JsonParseException.class, () -> JqValues.parseAllStrict(utf8(withLeadingBom), rejectBom));
        assertThrows(JsonParseException.class,
                () -> JqValues.parseAllStrict(new ByteArrayInputStream(utf8(withLeadingBom)), rejectBom));

        String midBom = "{\"a\":1}\n\uFEFF{\"b\":2}";
        assertThrows(JsonParseException.class, () -> JqValues.parseAllStrict(midBom));
        assertThrows(JsonParseException.class, () -> JqValues.parseAllStrict(utf8(midBom)));
        assertThrows(JsonParseException.class,
                () -> JqValues.parseAllStrict(new ByteArrayInputStream(utf8(midBom))));

        // DuplicatePolicy, NulPolicy, and unpaired UTF-16 surrogates in String
        String dupStream = "{\"k\":1,\"k\":2}\n{\"k\":3}";
        assertThrows(JsonParseException.class, () -> JqValues.parseAllStrict(dupStream));
        List<JqValue> kept = JqValues.parseAllStrict(dupStream,
                ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST));
        assertEquals(2L, kept.get(0).getField("k").longValue());
        assertEquals(3L, kept.get(1).getField("k").longValue());

        assertThrows(JsonParseException.class,
                () -> JqValues.parseAllStrict("{\"a\":1}\n{\"b\":\"\uD800\"}"));
        List<JqValue> replaced = JqValues.parseAllStrict("{\"a\":1}\n{\"b\":\"\uD800\"}",
                ParseOptions.defaults().withLoneSurrogatePolicy(ParseOptions.LoneSurrogatePolicy.REPLACE));
        assertEquals("\uFFFD", replaced.get(1).getField("b").stringValue());

        JsonParseException nulErr = assertThrows(JsonParseException.class,
                () -> JqValues.parseAllStrict("{\"a\":1}\n{\"b\":\"x\0y\"}",
                        ParseOptions.defaults().withNulPolicy(ParseOptions.NulPolicy.REJECT)));
        assertTrue(nulErr.reason().contains("NUL"), nulErr.reason());

        // maxRecordSize applies per record, not to the whole stream
        ParseOptions rec12 = ParseOptions.defaults().withMaxRecordSize(12);
        String twoSmall = "{\"a\":1234}\n{\"b\":5678}\n"; // each 10 bytes, total 22 bytes
        assertEquals(2, JqValues.parseAllStrict(twoSmall, rec12).size());
        assertEquals(2, JqValues.parseAllStrict(utf8(twoSmall), rec12).size());
        assertEquals(2, JqValues.parseAllStrict(new ByteArrayInputStream(utf8(twoSmall)), rec12).size());

        String oneOversized = "{\"a\":1}\n{\"toolong\":123456}\n";
        assertThrows(JsonParseException.class, () -> JqValues.parseAllStrict(oneOversized, rec12));
        assertThrows(JsonParseException.class, () -> JqValues.parseAllStrict(utf8(oneOversized), rec12));
        assertThrows(JsonParseException.class,
                () -> JqValues.parseAllStrict(new ByteArrayInputStream(utf8(oneOversized)), rec12));

        // Stream-absolute line/column coordinates on later records
        String errOnLine3 = "{\"a\":1}\n{\"b\":2}\n  {\"c\":bad}";
        JsonParseException eStr = assertThrows(JsonParseException.class, () -> JqValues.parseAllStrict(errOnLine3));
        JsonParseException eBytes = assertThrows(JsonParseException.class, () -> JqValues.parseAllStrict(utf8(errOnLine3)));
        JsonParseException eStream = assertThrows(JsonParseException.class,
                () -> JqValues.parseAllStrict(new ByteArrayInputStream(utf8(errOnLine3))));
        assertEquals(3, eStr.line());
        assertEquals(8, eStr.column());
        assertEquals(eStr.line(), eBytes.line());
        assertEquals(eStr.column(), eBytes.column());
        assertEquals(eStr.line(), eStream.line());
        assertEquals(eStr.column(), eStream.column());
    }

    @Test
    void byteBufferEntryPointsAcrossHeapSlicedReadOnlyAndDirect() {
        String json = "{\"greeting\":\"hello world\",\"n\":123,\"arr\":[true,null]}";
        byte[] raw = utf8(json);

        // 1. Positioned/sliced writable heap ByteBuffer
        byte[] backing = utf8("PREFIX" + json + "SUFFIX");
        ByteBuffer heapSlice = ByteBuffer.wrap(backing, 6, raw.length);
        JqValue v1 = JqValues.parse(heapSlice);
        assertEquals(heapSlice.limit(), heapSlice.position());
        // Mutating backing buffer after parse must not corrupt deferred strings
        java.util.Arrays.fill(backing, (byte) 'X');
        assertEquals("hello world", v1.getField("greeting").stringValue());

        // 2. Direct ByteBuffer with non-zero position and limit < capacity
        ByteBuffer direct = ByteBuffer.allocateDirect(raw.length + 10);
        direct.put(new byte[]{1, 2, 3});
        int startPos = direct.position();
        direct.put(raw);
        direct.put(new byte[]{9, 9});
        direct.position(startPos).limit(startPos + raw.length);

        JqValue vStrict = JqValues.parseStrict(direct);
        assertEquals(startPos + raw.length, direct.position());
        assertEquals("hello world", vStrict.getField("greeting").stringValue());

        // 3. Read-only ByteBuffer for parseDocument & parseDocumentStrict
        ByteBuffer ro = ByteBuffer.wrap(raw).asReadOnlyBuffer();
        JqDocument dLenient = JqValues.parseDocument(ro);
        assertEquals(ro.limit(), ro.position());
        assertEquals(123L, dLenient.toJqValue().getField("n").longValue());

        ro.rewind();
        JqDocument dStrict = JqValues.parseDocumentStrict(ro);
        assertEquals(ro.limit(), ro.position());
        assertEquals("hello world", dStrict.toJqValue().getField("greeting").stringValue());

        // 4. Mutating heap buffer after parseDocumentStrict must not corrupt tape
        byte[] docBacking = utf8(json);
        ByteBuffer docBuf = ByteBuffer.wrap(docBacking);
        JqDocument owned = JqValues.parseDocumentStrict(docBuf, ParseOptions.defaults());
        java.util.Arrays.fill(docBacking, (byte) 'Z');
        assertEquals("hello world", owned.toJqValue().getField("greeting").stringValue());

        // 5. maxRecordSize fails fast on ByteBuffer without copying
        ByteBuffer bigDirect = ByteBuffer.allocateDirect(64);
        bigDirect.put(utf8("{\"a\":\"" + "x".repeat(40) + "\"}"));
        bigDirect.flip();
        ParseOptions tiny = ParseOptions.defaults().withMaxRecordSize(16);
        assertThrows(JsonParseException.class, () -> JqValues.parseStrict(bigDirect, tiny));
        assertThrows(JsonParseException.class, () -> JqValues.parseDocumentStrict(bigDirect, tiny));
    }

    @Test
    void chunkReaderFeedByteBufferZeroCopyAndMultiChunkDirect() {
        // Heap writable slice
        byte[] backing = utf8("XXX{\"a\":1,\"b\":\"ok\"}YYY");
        ByteBuffer heapSlice = ByteBuffer.wrap(backing, 3, backing.length - 6);
        List<String> keys = new ArrayList<>();
        JsonChunkReader r = JsonChunkReader.strict(ParseOptions.defaults(), new JsonChunkReader.Handler() {
            @Override
            public void key(int depth, String name) {
                keys.add(name);
            }
        });
        r.feed(heapSlice);
        assertEquals(heapSlice.limit(), heapSlice.position());
        r.end();
        assertEquals(List.of("a", "b"), keys);

        // Large (> 8 KB) direct ByteBuffer + read-only buffer
        String bigJson = "{\"payload\":\"" + "a".repeat(20_000) + "\",\"ok\":true}";
        byte[] bigBytes = utf8(bigJson);
        ByteBuffer direct = ByteBuffer.allocateDirect(bigBytes.length);
        direct.put(bigBytes).flip();
        JsonChunkReader vDirect = JsonChunkReader.strictValidator(ParseOptions.defaults());
        vDirect.feed(direct);
        assertEquals(direct.limit(), direct.position());
        vDirect.end();

        ByteBuffer ro = ByteBuffer.wrap(bigBytes).asReadOnlyBuffer();
        JsonChunkReader vRo = JsonChunkReader.strictValidator(ParseOptions.defaults());
        vRo.feed(ro);
        assertEquals(ro.limit(), ro.position());
        vRo.end();

        // maxRecordSize check before copying direct buffer
        direct.rewind();
        JsonChunkReader limited = JsonChunkReader.strictValidator(
                ParseOptions.defaults().withMaxRecordSize(1024));
        assertThrows(JsonParseException.class, () -> limited.feed(direct));
        assertThrows(NullPointerException.class, () -> limited.feed((ByteBuffer) null));
    }

    @Test
    void duplicateKeyDiagnosticsAreBoundedUtf8SafeAndLogSafe() {
        // Construct a key > 64 bytes with quotes/backslashes and a 4-byte emoji straddling byte 63..66
        String prefix = "a".repeat(58) + "\"\\" + "bb"; // 62 ASCII bytes
        String secretKey = prefix + "😀SECRET_TOKEN_TAIL_99999";
        String escapedKey = secretKey.replace("\\", "\\\\").replace("\"", "\\\"");
        String doc = "{\"" + escapedKey + "\":1,\"" + escapedKey + "\":2}";

        JsonParseException eTree = assertThrows(JsonParseException.class, () -> JqValues.parseStrict(doc));
        JsonParseException eTape = assertThrows(JsonParseException.class, () -> JqValues.parseDocumentStrict(doc));
        JsonChunkReader cr = JsonChunkReader.strictValidator(ParseOptions.defaults());
        JsonParseException eChunk = assertThrows(JsonParseException.class, () -> {
            cr.feed(utf8(doc));
            cr.end();
        });

        for (JsonParseException ex : new JsonParseException[]{eTree, eTape, eChunk}) {
            String msg = ex.getMessage();
            assertTrue(msg.contains("..."), "expected bounded truncation in: " + msg);
            assertFalse(msg.contains("SECRET_TOKEN_TAIL"), "must truncate long key: " + msg);
            assertFalse(msg.contains("\uFFFD"), "must not split UTF-8 codepoint/surrogate: " + msg);
            assertTrue(msg.contains("\\\"\\\\"), "must escape quotes and backslashes: " + msg);

            String safe = ex.safeMessage();
            assertEquals("Duplicate key", ex.reason());
            assertFalse(safe.contains("aaaa"), "safeMessage must not leak key prefix: " + safe);
            assertFalse(safe.contains("SECRET"), "safeMessage must not leak key: " + safe);
            assertTrue(safe.startsWith("Duplicate key at "), safe);
        }
    }
}
