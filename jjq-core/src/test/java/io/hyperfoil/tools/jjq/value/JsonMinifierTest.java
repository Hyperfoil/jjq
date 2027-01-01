package io.hyperfoil.tools.jjq.value;

import io.hyperfoil.tools.jjq.JqProgram;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link JqValues#minify} overloads, scalar SWAR {@link JsonMinifier},
 * {@link JqDocument#appendToBytes(ByteOutput)}, and {@link JqProgram} identity
 * passthrough ({@code .}) parity across lenient/strict and streaming byte APIs.
 */
class JsonMinifierTest {

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String str(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    @Test
    void basicAndWhitespaceEdgeCases() {
        assertArrayEquals(new byte[0], JqValues.minify(new byte[0]));
        assertArrayEquals(new byte[0], JqValues.minify(utf8("   \t\r\n  ")));
        assertEquals("{\"a\":1,\"b\":[true,false,null,\"hello world\\n\\t  \"]}",
                str(JqValues.minify(utf8("{\n  \"a\" : 1 ,\r\n\t\"b\" : [ true, false , null , \"hello world\\n\\t  \" ]\n}"))));
        // Already compact passes through unchanged
        String compact = "{\"k\":\"v with   spaces\\tand\\nnewlines\",\"n\":-123.45}";
        assertEquals(compact, str(JqValues.minify(utf8(compact))));
    }

    @Test
    void preservesStringInteriorsEscapesAndUtf8() {
        String pretty = "{\n  \"ws\": \" a \\\" b \\\\ c \\\\ \\\" \\t\\n\\r \",\n"
                + "  \"utf8\": \"héllo 🌍 日本語  \\u0041 \\/ \",\n"
                + "  \"ctrl\": \"a\u0001\t\n\r b\"\n}";
        String expected = "{\"ws\":\" a \\\" b \\\\ c \\\\ \\\" \\t\\n\\r \","
                + "\"utf8\":\"héllo 🌍 日本語  \\u0041 \\/ \","
                + "\"ctrl\":\"a\u0001\t\n\r b\"}";
        assertEquals(expected, str(JqValues.minify(utf8(pretty))));
    }

    @Test
    void backslashRunsAcrossSwarWordBoundaries() {
        for (int pad = 0; pad <= 20; pad++) {
            for (int bs = 1; bs <= 8; bs++) {
                String slashes = "\\".repeat(bs);
                String val = (bs % 2 == 1)
                        ? "x".repeat(pad) + slashes + "\"  kept  "
                        : "x".repeat(pad) + slashes + "  kept  ";
                String input = " { \"k\" : \"" + val + "\" , \"z\" : 1 } ";
                String expected = "{\"k\":\"" + val + "\",\"z\":1}";
                assertEquals(expected, str(JqValues.minify(utf8(input))),
                        "pad=" + pad + " bs=" + bs);
            }
        }
    }

    @Test
    void sliceZeroAllocInPlaceAndByteOutputOverloads() {
        byte[] padded = utf8("PREFIX { \"a\" : [ 1 , \" x y \" ] } SUFFIX");
        int off = 7;
        int len = padded.length - 7 - 7;
        byte[] expected = utf8("{\"a\":[1,\" x y \"]}");

        // Slice overload
        assertArrayEquals(expected, JqValues.minify(padded, off, len));

        // Zero-alloc destination slice without clobbering surrounding sentinels
        byte[] dst = new byte[len + 10];
        Arrays.fill(dst, (byte) 'Z');
        int written = JqValues.minify(padded, off, len, dst, 4);
        assertEquals(expected.length, written);
        assertArrayEquals(expected, Arrays.copyOfRange(dst, 4, 4 + written));
        for (int i = 0; i < 4; i++) assertEquals((byte) 'Z', dst[i]);
        for (int i = 4 + written; i < dst.length; i++) assertEquals((byte) 'Z', dst[i]);

        // In-place compaction: dstOffset == srcOffset
        byte[] inPlaceSame = padded.clone();
        int n1 = JqValues.minify(inPlaceSame, off, len, inPlaceSame, off);
        assertEquals(expected.length, n1);
        assertArrayEquals(expected, Arrays.copyOfRange(inPlaceSame, off, off + n1));

        // In-place compaction: dstOffset < srcOffset
        byte[] inPlaceShift = padded.clone();
        int n2 = JqValues.minify(inPlaceShift, off, len, inPlaceShift, 2);
        assertEquals(expected.length, n2);
        assertArrayEquals(expected, Arrays.copyOfRange(inPlaceShift, 2, 2 + n2));

        // Overlapping dstOffset > srcOffset must reject
        byte[] overlap = padded.clone();
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.minify(overlap, off, len, overlap, off + 1));

        // ByteOutput overload appending to existing content
        ByteOutput out = new ByteOutput(8);
        out.writeBytes(utf8("HEAD:"));
        JqValues.minify(padded, off, len, out);
        assertEquals("HEAD:{\"a\":[1,\" x y \"]}", str(out.toByteArray()));
    }

    @Test
    void unterminatedStringsThrowJsonParseException() {
        for (String bad : new String[]{
                "\"unterminated",
                "\"trailing backslash\\",
                "\"escaped quote\\\"",
                "{\"a\": \"unterminated  ",
                "\"12345678901234567890\\\\\\\""
        }) {
            assertThrows(JsonParseException.class, () -> JqValues.minify(utf8(bad)), bad);
        }
    }

    @Test
    void documentAppendToBytesAndScalarCanonicalSpacedFastPath() throws IOException {
        String[] docs = {
                "{\"a\": 1, \"b\": \"hello\\nworld\", \"c\": [true, false, null, -0, 3.14]}",
                "{\n  \"a\": 10.0,\n  \"b\": \"\\u0041\\/\",\n  \"c\": 11593532.088347\n}",
                "{\"compact\":true,\"n\":42}",
                "{\"compactDirty\":10.0,\"s\":\"\\u0041\"}",
                "   "
        };
        ParseOptions tu = ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        for (String json : docs) {
            byte[] raw = utf8(json);
            JqDocument doc = JqValues.parseDocumentStrict(raw, tu);
            byte[] expected = JqValues.serializeToBytes(JqValues.parseStrict(raw, tu));

            assertArrayEquals(expected, doc.toJsonBytes(), "toJsonBytes: " + json);
            assertEquals(str(expected), doc.toJsonString(), "toJsonString: " + json);

            ByteOutput bo = new ByteOutput(16);
            doc.appendToBytes(bo);
            assertArrayEquals(expected, bo.toByteArray(), "appendToBytes: " + json);

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            doc.writeTo(baos);
            assertArrayEquals(expected, baos.toByteArray(), "writeTo: " + json);

            JqValue lazy = doc.toLazyJqValue();
            assertArrayEquals(expected, JqValues.serializeToBytes(lazy), "lazy serializeToBytes: " + json);
            JqValues.SerializedBytes sb = JqValues.serializeToByteOutput(lazy);
            assertArrayEquals(expected, Arrays.copyOf(sb.data(), sb.length()), "lazy serializeToByteOutput: " + json);
            assertEquals(str(expected), JqValues.serialize(lazy), "lazy serialize: " + json);
            baos.reset();
            JqValues.serializeTo(lazy, baos);
            assertArrayEquals(expected, baos.toByteArray(), "lazy serializeTo(OutputStream): " + json);
        }

        // Scalar space-only canonical JSON proves canonicalRaw=true even without jjq-vector
        byte[] jsonbSpaced = utf8("{\"id\": 123, \"msg\": \"hi\\nthere\", \"ok\": true}");
        JqDocument spacedDoc = JqValues.parseDocumentStrict(jsonbSpaced, ParseOptions.defaults());
        assertTrue(spacedDoc.canMinifyRoot(), "space-only canonical JSON should enable canMinifyRoot");
        assertEquals("{\"id\":123,\"msg\":\"hi\\nthere\",\"ok\":true}", str(spacedDoc.toJsonBytes()));

        // Non-canonical escape or number disables canMinifyRoot
        assertFalse(JqValues.parseDocumentStrict(utf8("{\"x\": 10.0}"), ParseOptions.defaults()).canMinifyRoot());
        assertFalse(JqValues.parseDocumentStrict(utf8("{\"x\": \"\\u0041\"}"), ParseOptions.defaults()).canMinifyRoot());
        assertFalse(JqValues.parseDocumentStrict(utf8("{\"x\": \"\\/\"}"), ParseOptions.defaults()).canMinifyRoot());
        ParseOptions keepLast = ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        JqDocument dupDoc = JqValues.parseDocumentStrict(utf8("{\"a\": 1, \"a\": 2}"), keepLast);
        assertFalse(dupDoc.canMinifyRoot());
        assertEquals("{\"a\":2}", str(dupDoc.toJsonBytes()));
    }

    @Test
    void identityProgramToBytesAndStreamParity() throws IOException {
        JqProgram id = JqProgram.compile(".");
        assertTrue(id.isIdentity());
        assertFalse(JqProgram.compile(".a").isIdentity());

        ParseOptions reject = ParseOptions.defaults();
        ParseOptions tu = reject.withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        ParseOptions keepLast = reject.withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);

        String[] validSamples = {
                "{\n  \"int\": 42,\n  \"negZero\": -0,\n  \"big21\": 123456789012345678901,\n  \"dec\": 1234567.89012345,\n  \"small\": 0.0001,\n  \"esc\": \"a\\nb\\tc\\\"d\\\\e\\bf\\fr\"\n}",
                "{ \"nonCanonNums\": [10.0, 0.0, -0.0, 1e5, 1E-5, 11593532.088347, 1000000000000000000000, 0.000000000000000000001] }",
                "{ \"nonCanonEsc\": \"\\/ \\u0041 \\u0000 \\uD83D\\uDE80\" }",
                "  \"raw control \u0001 char\"  ",
                "\uFEFF { \"bom\" : 1 } ",
                "   ",
                "true",
                "false",
                "null",
                "[]"
        };

        for (String sample : validSamples) {
            byte[] raw = utf8(sample);
            byte[] expectedLenient = JqValues.serializeToBytes(JqValues.parse(raw));
            assertArrayEquals(expectedLenient, id.applyToBytes(raw), "applyToBytes: " + sample);

            for (ParseOptions opts : new ParseOptions[]{reject, tu, keepLast}) {
                byte[] expectedStrict = JqValues.serializeToBytes(JqValues.parseStrict(raw, opts));
                assertArrayEquals(expectedStrict, id.applyStrictToBytes(raw, opts),
                        "applyStrictToBytes(" + opts.duplicatePolicy() + "): " + sample);
            }
        }

        // Duplicate keys across policies
        byte[] dup = utf8("{ \"a\" : 1 , \"a\" : 2 }");
        assertEquals("{\"a\":1,\"a\":2}", str(id.applyToBytes(dup)));
        assertEquals("{\"a\":1,\"a\":2}", str(id.applyStrictToBytes(dup, tu)));
        assertEquals("{\"a\":2}", str(id.applyStrictToBytes(dup, keepLast)));
        assertThrows(IllegalArgumentException.class, () -> id.applyStrictToBytes(dup, reject));

        // Raw NUL rejected under NulPolicy.REJECT; matches parseStrict+serialize under ALLOW
        byte[] withNul = utf8("{\"a\":\"x\0y\"}");
        ParseOptions rejNul = tu.withNulPolicy(ParseOptions.NulPolicy.REJECT);
        assertThrows(IllegalArgumentException.class, () -> id.applyStrictToBytes(withNul, rejNul));
        assertArrayEquals(JqValues.serializeToBytes(JqValues.parseStrict(withNul, tu)),
                id.applyStrictToBytes(withNul, tu));

        // BOM rejected under BomPolicy.REJECT
        byte[] withBom = utf8("\uFEFF{\"a\":1}");
        ParseOptions rejBom = tu.withBomPolicy(ParseOptions.BomPolicy.REJECT);
        assertThrows(IllegalArgumentException.class, () -> id.applyStrictToBytes(withBom, rejBom));

        // Appending onto non-empty ByteOutput inserts '\n'
        ByteOutput out = new ByteOutput(64);
        id.applyStrictToBytes(utf8("{ \"a\" : 1 }"), tu, out);
        id.applyStrictToBytes(utf8("{ \"b\" : 2 }"), tu, out);
        assertEquals("{\"a\":1}\n{\"b\":2}", str(out.toByteArray()));

        // Streaming byte APIs (NDJSON + array stream)
        byte[] ndjson = utf8(" { \"a\" : 1 } \n { \"b\" : 10.0 } \n \"hi\" \n");
        out.reset();
        id.applyStreamToBytes(new ByteArrayInputStream(ndjson), out);
        assertEquals("{\"a\":1}\n{\"b\":10}\n\"hi\"", str(out.toByteArray()));

        out.reset();
        id.applyStreamStrictToBytes(new ByteArrayInputStream(ndjson), tu, out);
        assertEquals("{\"a\":1}\n{\"b\":10}\n\"hi\"", str(out.toByteArray()));

        out.reset();
        id.applyLineStreamStrictToBytes(new ByteArrayInputStream(ndjson), reject, out);
        assertEquals("{\"a\":1}\n{\"b\":10}\n\"hi\"", str(out.toByteArray()));

        byte[] arr = utf8("[\n  { \"x\" : 1 },\n  { \"y\" : 2.0 }\n]");
        out.reset();
        id.applyArrayStreamStrictToBytes(new ByteArrayInputStream(arr), tu, out);
        assertEquals("{\"x\":1}\n{\"y\":2}", str(out.toByteArray()));
    }
}
