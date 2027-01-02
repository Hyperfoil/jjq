package io.hyperfoil.tools.jjq.vector;

import io.hyperfoil.tools.jjq.value.JqDocument;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.JsonParseException;
import io.hyperfoil.tools.jjq.value.JsonTapeParseKernel;
import io.hyperfoil.tools.jjq.value.ParseOptions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exhaustive correctness, boundary, UTF-8, escape, limit, and differential fuzz
 * tests for {@link SimdStructuralTapeParser} (issue #378 #1), exercising both
 * the 512-bit and 2×256-bit Stage 1 indexers.
 */
class SimdStructuralTapeParserTest {

    private static final ParseOptions TU =
            ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
    private static final ParseOptions DEF = ParseOptions.defaults();
    private final VectorTapeParseKernel kernel = new VectorTapeParseKernel();

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static JsonTapeParseKernel.Result parseWidth(byte[] bytes, int start, int end, int width) {
        ParseOptions d = ParseOptions.defaults();
        return SimdStructuralTapeParser.parseWithWidth(bytes, start, end,
                d.maxDepth(), d.maxNumberLength(), d.maxNumberScale(),
                d.maxStringLength(), d.maxKeyLength(), width);
    }

    private void assertBothWidthsAcceptAndMatchScalar(byte[] bytes) {
        JsonTapeParseKernel.Result r512 = parseWidth(bytes, 0, bytes.length, 512);
        JsonTapeParseKernel.Result r256 = parseWidth(bytes, 0, bytes.length, 256);
        assertNotNull(r512, "512-bit indexer must accept valid input");
        assertNotNull(r256, "256-bit indexer must accept valid input");
        assertEquals(r512.size(), r256.size(), "512 vs 256 tape size mismatch");
        assertEquals(r512.valueEnd(), r256.valueEnd(), "512 vs 256 valueEnd mismatch");
        assertEquals(r512.compactLayout(), r256.compactLayout(), "512 vs 256 compactLayout mismatch");
        assertEquals(r512.dirtyCount(), r256.dirtyCount(), "512 vs 256 dirtyCount mismatch");
        assertArrayEquals(
                Arrays.copyOf(r512.tape(), r512.size()),
                Arrays.copyOf(r256.tape(), r256.size()),
                "512 vs 256 tape words mismatch");

        JqDocument vecTu = JqValues.parseDocumentStrict(bytes, TU);
        JqDocument scalarTu = withVectorDisabled(() -> JqValues.parseDocumentStrict(bytes, TU));
        assertEquals(scalarTu.nodeCount(), vecTu.nodeCount(), "StrictTU nodeCount mismatch");
        assertEquals(scalarTu.toJsonString(), vecTu.toJsonString(), "StrictTU JSON mismatch");
        assertArrayEquals(scalarTu.toJsonBytes(), vecTu.toJsonBytes(), "StrictTU JSON bytes mismatch");
        assertEquals(scalarTu.toJqValue(), vecTu.toJqValue(), "StrictTU value mismatch");

        JqDocument vecLen = JqValues.parseDocument(bytes);
        JqDocument scalarLen = withVectorDisabled(() -> JqValues.parseDocument(bytes));
        assertEquals(scalarLen.toJsonString(), vecLen.toJsonString(), "Lenient JSON mismatch");
        assertArrayEquals(scalarLen.toJsonBytes(), vecLen.toJsonBytes(), "Lenient JSON bytes mismatch");

        JqDocument vecRej = JqValues.parseDocumentStrict(bytes, DEF);
        JqDocument scalarRej = withVectorDisabled(() -> JqValues.parseDocumentStrict(bytes, DEF));
        assertEquals(scalarRej.toJsonString(), vecRej.toJsonString(), "StrictREJ JSON mismatch");
    }

    private void assertBothWidthsReject(byte[] bytes) {
        assertNull(parseWidth(bytes, 0, bytes.length, 512), "512-bit must reject");
        assertNull(parseWidth(bytes, 0, bytes.length, 256), "256-bit must reject");
        assertThrows(IllegalArgumentException.class, () -> JqValues.parseDocumentStrict(bytes, TU));
    }

    @Test
    void probeHeadRoutingPolicy() {
        // Sparse pretty-printed, jsonb::text, escaped, UTF-8, flat array, wide literal object (>= 1024 B, <= 82 hits/1KiB) -> ROUTE_SIMD_STRUCTURAL
        byte[] pretty = utf8("{\n  \"metric_a\": \"value_0000\"" + ",\n  \"metric_k\": \"value_payload\"".repeat(50) + "\n}");
        assertEquals(VectorTapeParseKernel.ROUTE_SIMD_STRUCTURAL,
                VectorTapeParseKernel.probeHead(pretty, 0, pretty.length));
        assertNotNull(kernel.parse(pretty, 0, pretty.length, 10_000));

        byte[] jsonb = utf8("{\"metric_a\": 1" + ", \"metric_key\": \"value_payload\"".repeat(50) + "}");
        assertEquals(VectorTapeParseKernel.ROUTE_SIMD_STRUCTURAL,
                VectorTapeParseKernel.probeHead(jsonb, 0, jsonb.length));
        assertNotNull(kernel.parse(jsonb, 0, jsonb.length, 10_000));

        byte[] utf8Doc = utf8("{\"metric_a\":\"café_value\"" + ",\"metric_key\":\"value_payload\"".repeat(60) + "}");
        assertEquals(VectorTapeParseKernel.ROUTE_SIMD_STRUCTURAL,
                VectorTapeParseKernel.probeHead(utf8Doc, 0, utf8Doc.length));
        assertEquals(VectorTapeParseKernel.ROUTE_DECLINE,
                VectorTapeParseKernel.probeHead(utf8Doc, 0, utf8Doc.length, false, false),
                "Lenient mode must decline escaped/UTF-8 head to scalar TapeParser");
        assertNotNull(kernel.parse(utf8Doc, 0, utf8Doc.length, 10_000));

        byte[] escDoc = utf8("{\"metric_a\":\"line1\\nline2\"" + ",\"metric_key\":\"value_payload\"".repeat(60) + "}");
        assertEquals(VectorTapeParseKernel.ROUTE_SIMD_STRUCTURAL,
                VectorTapeParseKernel.probeHead(escDoc, 0, escDoc.length));
        assertEquals(VectorTapeParseKernel.ROUTE_DECLINE,
                VectorTapeParseKernel.probeHead(escDoc, 0, escDoc.length, false, false),
                "Lenient mode must decline escaped head to scalar TapeParser");
        assertNotNull(kernel.parse(escDoc, 0, escDoc.length, 10_000));

        // Whitespace in block 0 + UTF-8 in block 3: engages in strict, declines in lenient
        byte[] spacedLateUtf8 = utf8("{\"statuses\": [{\"metadata\": {\"result_type\": \"recent\", "
                + "\"iso_language_code\": \"ja\"}, \"created_at\": \"Sun Aug 31 00:29:15 +0000 2014\", "
                + "\"id\": 505874924095815681, \"text\": \"café_日本語\"}], \"pad\": \""
                + "x".repeat(1200) + "\"}");
        assertEquals(VectorTapeParseKernel.ROUTE_SIMD_STRUCTURAL,
                VectorTapeParseKernel.probeHead(spacedLateUtf8, 0, spacedLateUtf8.length, true, false));
        assertEquals(VectorTapeParseKernel.ROUTE_DECLINE,
                VectorTapeParseKernel.probeHead(spacedLateUtf8, 0, spacedLateUtf8.length, false, false),
                "Lenient mode must scan all 4 head blocks for escapes/UTF-8 even after whitespace");

        byte[] flatArr = utf8("[" + "\"long_scalar_item_payload\",".repeat(60) + "\"tail_item\"]");
        assertEquals(VectorTapeParseKernel.ROUTE_SIMD_STRUCTURAL,
                VectorTapeParseKernel.probeHead(flatArr, 0, flatArr.length));
        assertNotNull(kernel.parse(flatArr, 0, flatArr.length, 10_000));

        byte[] wideLit = utf8("{\"flag_a\":true,\"flag_b\":false,\"flag_c\":null" + ",\"metric_key\":\"value_payload\"".repeat(60) + "}");
        assertEquals(VectorTapeParseKernel.ROUTE_SIMD_STRUCTURAL,
                VectorTapeParseKernel.probeHead(wideLit, 0, wideLit.length));
        assertNotNull(kernel.parse(wideLit, 0, wideLit.length, 10_000));

        // Dense short-token payloads (> 82 structural bytes / 1 KiB) decline to scalar TapeParser,
        // except wide single-object compact heads under verifyUnique=true (TapeUniqueVerifier fast path).
        byte[] denseFlatArr = utf8("[" + "1,2,3,4,5,".repeat(150) + "0]");
        assertEquals(VectorTapeParseKernel.ROUTE_DECLINE,
                VectorTapeParseKernel.probeHead(denseFlatArr, 0, denseFlatArr.length, true, false));
        assertEquals(VectorTapeParseKernel.ROUTE_DECLINE,
                VectorTapeParseKernel.probeHead(denseFlatArr, 0, denseFlatArr.length, true, true));

        byte[] denseJsonb = utf8("{\"a\": 1" + ", \"k\": 1".repeat(200) + "}");
        assertEquals(VectorTapeParseKernel.ROUTE_DECLINE,
                VectorTapeParseKernel.probeHead(denseJsonb, 0, denseJsonb.length, true, false));

        byte[] denseWideCompact = utf8("{\"k0\":false" + ",\"k1\":1".repeat(200) + "}");
        assertEquals(VectorTapeParseKernel.ROUTE_DECLINE,
                VectorTapeParseKernel.probeHead(denseWideCompact, 0, denseWideCompact.length, true, false),
                "Dense wide compact object declines in TU/lenient");
        assertEquals(VectorTapeParseKernel.ROUTE_SIMD_STRUCTURAL,
                VectorTapeParseKernel.probeHead(denseWideCompact, 0, denseWideCompact.length, true, true),
                "Dense wide single-object compact head engages SIMD under REJECT (verifyUnique)");

        // Compact pure-ASCII array of small objects (openCount >= 3) declines to scalar TapeParser
        byte[] smallObjArr = utf8("[" + "{\"ts\":1700000000,\"cpu\":10.0,\"mem\":2048},".repeat(40) + "{\"ts\":1}]");
        assertEquals(VectorTapeParseKernel.ROUTE_DECLINE,
                VectorTapeParseKernel.probeHead(smallObjArr, 0, smallObjArr.length, true, false));

        // Compact pure-ASCII dense-nested declines cleanly to scalar TapeParser
        byte[] denseNested = utf8("{\"a\":".repeat(12) + "\"x\"" + "}".repeat(12) + " ".repeat(0));
        assertEquals(VectorTapeParseKernel.ROUTE_DECLINE,
                VectorTapeParseKernel.probeHead(denseNested, 0, denseNested.length));

        // Late escape / UTF-8 after sparse compact KV head >= 1024 B falls over from Builder to SimdStructuralTapeParser
        StringBuilder late = new StringBuilder("{\"metric_field_000\":\"value_payload_000\"");
        for (int i = 1; i < 45; i++) {
            late.append(",\"metric_field_").append(i).append("\":\"value_payload_").append(i).append('"');
        }
        byte[] lateEsc = utf8(late + ",\"esc\":\"a\\nb\"}");
        byte[] lateUtf8 = utf8(late + ",\"uni\":\"日本語🚀\"}");
        assertNotNull(kernel.parse(lateEsc, 0, lateEsc.length, 10_000));
        assertNotNull(kernel.parse(lateUtf8, 0, lateUtf8.length, 10_000));
        assertBothWidthsAcceptAndMatchScalar(lateEsc);
        assertBothWidthsAcceptAndMatchScalar(lateUtf8);
    }

    @Test
    void utf8ValidAcrossBlockAndChunkBoundaries() {
        // Test 2-byte, 3-byte, 4-byte UTF-8 straddling every residue around 64B and 4096B boundaries
        String[] chars = {"é", "€", "日", "\uD83D\uDE80"};
        for (String ch : chars) {
            for (int pad = 55; pad <= 72; pad++) {
                String doc = "{\n  \"p\": \"" + "a".repeat(pad) + ch + "z\",\n  \"q\": \"" + ch.repeat(5) + "\"\n}";
                assertBothWidthsAcceptAndMatchScalar(utf8(doc));
            }
            // Across the 4096-byte L1 chunk boundary (blocks 63 -> 64)
            for (int pad = 4084; pad <= 4100; pad++) {
                String doc = "{\"p\": \"" + "a".repeat(pad) + ch + "z\", \"n\": 42}";
                assertBothWidthsAcceptAndMatchScalar(utf8(doc));
            }
            // UTF-8 inside block 0 (first 64 bytes)
            String headUtf8 = "{\"k\": \"" + ch + "hello\", \"rest\": \"" + "x".repeat(1100) + "\"}";
            assertBothWidthsAcceptAndMatchScalar(utf8(headUtf8));
        }
    }

    @Test
    void utf8InvalidSequencesRejectedAtEveryPosition() {
        byte[][] badSeqs = {
                {(byte) 0x80},                                     // lone continuation
                {(byte) 0xBF},                                     // lone continuation
                {(byte) 0xC0, (byte) 0x80},                        // overlong 2-byte NUL
                {(byte) 0xC1, (byte) 0xBF},                        // overlong 2-byte
                {(byte) 0xE0, (byte) 0x80, (byte) 0x80},           // overlong 3-byte
                {(byte) 0xE0, (byte) 0x9F, (byte) 0xBF},           // overlong 3-byte max
                {(byte) 0xED, (byte) 0xA0, (byte) 0x80},           // UTF-16 high surrogate
                {(byte) 0xED, (byte) 0xBF, (byte) 0xBF},           // UTF-16 low surrogate
                {(byte) 0xF0, (byte) 0x80, (byte) 0x80, (byte) 0x80}, // overlong 4-byte
                {(byte) 0xF4, (byte) 0x90, (byte) 0x80, (byte) 0x80}, // > U+10FFFF
                {(byte) 0xF5, (byte) 0x80, (byte) 0x80, (byte) 0x80}, // > U+10FFFF
                {(byte) 0xFE},                                     // invalid lead
                {(byte) 0xFF},                                     // invalid lead
                {(byte) 0xC3, (byte) 0x20},                        // truncated 2-byte
                {(byte) 0xE2, (byte) 0x82, (byte) 0x20},           // truncated 3-byte
                {(byte) 0xF0, (byte) 0x9F, (byte) 0x98, (byte) 0x20} // truncated 4-byte
        };
        // Inject inside block 0, across block 0->1 boundary (63), across 4 KiB boundary (4095), and in tail
        int[] offsets = {10, 62, 63, 64, 4094, 4095, 4096, 4120};
        for (int off : offsets) {
            for (byte[] seq : badSeqs) {
                byte[] buf = utf8("{\"s\":\"" + "a".repeat(off) + "x".repeat(seq.length) + "b".repeat(80) + "\"}");
                int pos = 6 + off;
                System.arraycopy(seq, 0, buf, pos, seq.length);
                assertBothWidthsReject(buf);
            }
        }
        // Truncated UTF-8 at exact 64-byte EOF (no tail block!)
        byte[] exact64 = utf8("{\"s\":\"" + "a".repeat(55) + "x\"}");
        assertEquals(64, exact64.length);
        exact64[63] = (byte) 0xE2; // truncated lead byte at exact EOF
        assertBothWidthsReject(exact64);
    }

    @Test
    void escapesAndBackslashRunsAcrossBoundaries() {
        // Test backslash runs of lengths 1..6 straddling 64B and 4096B boundaries
        for (int pad = 55; pad <= 68; pad++) {
            for (int bs = 1; bs <= 6; bs++) {
                String slashes = "\\".repeat(bs);
                String val = (bs % 2 == 1)
                        ? "a".repeat(pad) + slashes + "\"tail"
                        : "a".repeat(pad) + slashes + "tail";
                String doc = "{\n  \"k\": \"" + val + "\",\n  \"ok\": true\n}";
                assertBothWidthsAcceptAndMatchScalar(utf8(doc));
            }
        }
        // Across 4096B boundary
        for (int pad = 4088; pad <= 4098; pad++) {
            String doc = "{\"a\": \"" + "a".repeat(pad) + "\\\"end\", \"b\": \"ok\\n\\t\\/\\b\\f\\r\\\\\\u0041\\uD83D\\uDE80\"}";
            assertBothWidthsAcceptAndMatchScalar(utf8(doc));
        }

        // Escaped object keys + compactLayout dirty tracking
        StringBuilder escKeys = new StringBuilder("{\"k\\n0\":\"v\\t0\"");
        for (int i = 1; i < 80; i++) escKeys.append(",\"k").append(i).append("\":\"v").append(i).append('"');
        escKeys.append('}');
        byte[] ekBytes = utf8(escKeys.toString());
        JsonTapeParseKernel.Result r512 = parseWidth(ekBytes, 0, ekBytes.length, 512);
        assertNotNull(r512);
        assertTrue(r512.compactLayout(), "Compact escaped doc must keep compactLayout=true");
        assertTrue(r512.allCanonical(), "Canonical escapes (\\n, \\t) keep allCanonical=true");
        assertEquals(0, r512.dirtyCount(), "Canonical escapes need zero dirty entries");
        assertBothWidthsAcceptAndMatchScalar(ekBytes);

        // Non-canonical escapes (\/ and Unicode escapes) mark dirty and clear allCanonical
        StringBuilder nonCanonEsc = new StringBuilder("{\"k\\/0\":\"v\\u00410\"");
        for (int i = 1; i < 80; i++) nonCanonEsc.append(",\"k").append(i).append("\":\"v").append(i).append('"');
        nonCanonEsc.append('}');
        byte[] ncBytes = utf8(nonCanonEsc.toString());
        JsonTapeParseKernel.Result rNc = parseWidth(ncBytes, 0, ncBytes.length, 512);
        assertNotNull(rNc);
        assertTrue(rNc.compactLayout(), "Compact non-canonical escaped doc keeps compactLayout=true");
        assertFalse(rNc.allCanonical(), "Non-canonical escapes must clear allCanonical");
        assertEquals(2, rNc.dirtyCount(), "Both non-canonical escaped key and value must be marked dirty");
        assertBothWidthsAcceptAndMatchScalar(ncBytes);

        // Lone surrogates decline to scalar so REJECT vs REPLACE vs lenient stay exact!
        String lonePad = ", \"p\": \"" + "x".repeat(1100) + "\"";
        byte[] loneHigh = utf8("{\"a\": \"\\uD800\"" + lonePad + "}");
        byte[] loneLow = utf8("{\"a\": \"\\uDC00\"" + lonePad + "}");
        byte[] badPair = utf8("{\"a\": \"\\uD800\\u0041\"" + lonePad + "}");
        for (byte[] lone : new byte[][]{loneHigh, loneLow, badPair}) {
            assertNull(parseWidth(lone, 0, lone.length, 512));
            assertNull(parseWidth(lone, 0, lone.length, 256));
            // Strict REJECT throws; Strict REPLACE and lenient replace with U+FFFD
            assertThrows(JsonParseException.class, () -> JqValues.parseDocumentStrict(lone, DEF));
            ParseOptions replace = DEF.withLoneSurrogatePolicy(ParseOptions.LoneSurrogatePolicy.REPLACE);
            assertEquals(
                    withVectorDisabled(() -> JqValues.parseDocumentStrict(lone, replace)).toJsonString(),
                    JqValues.parseDocumentStrict(lone, replace).toJsonString());
            assertEquals(
                    withVectorDisabled(() -> JqValues.parseDocument(lone)).toJsonString(),
                    JqValues.parseDocument(lone).toJsonString());
        }

        // Invalid escapes rejected
        for (String badEsc : new String[]{"\\a", "\\x41", "\\u123", "\\u123G", "\\1"}) {
            byte[] b = utf8("{\"a\": \"" + badEsc + "\"" + lonePad + "}");
            assertBothWidthsReject(b);
        }
    }

    @Test
    void sliceOffsetDoesNotReadBeforeStartOrAfterEnd() {
        String json = "{\n  \"greeting\": \"café 日本語 🚀\",\n  \"escaped\": \"a\\nb\\\"c\",\n  \"nums\": [0, -1, 3.14, 1e5, 505874924095815681],\n  \"flags\": [true, false, null, {}, []]\n}";
        byte[] payload = utf8(json);
        // Surround with invalid UTF-8 / quotes / backslashes before start and after end
        for (int start : new int[]{0, 1, 2, 3, 7, 63, 64, 65}) {
            byte[] padded = new byte[start + payload.length + 17];
            Arrays.fill(padded, 0, start, (byte) 0xE2); // invalid incomplete UTF-8 lead right before start!
            if (start > 0) padded[start - 1] = (byte) '\\';
            System.arraycopy(payload, 0, padded, start, payload.length);
            Arrays.fill(padded, start + payload.length, padded.length, (byte) 0xFF);

            for (int w : new int[]{512, 256}) {
                JsonTapeParseKernel.Result r = parseWidth(padded, start, start + payload.length, w);
                assertNotNull(r, "Must accept slice start=" + start + " width=" + w);
                assertEquals(start + payload.length, r.valueEnd());
            }
            JqDocument vec = JqValues.parseDocumentStrict(padded, start, payload.length, TU);
            JqDocument scalar = withVectorDisabled(() ->
                    JqValues.parseDocumentStrict(padded, start, payload.length, TU));
            assertEquals(scalar.toJsonString(), vec.toJsonString());
        }
    }

    @Test
    void emptyContainersRootPrimitivesAndTrailingJunkAcrossChunks() {
        String padWs = " ".repeat(1100);
        String[] validDocs = {
                "{}", "[]", padWs + "{}" + padWs, padWs + "[]" + padWs,
                padWs + "\"hello\\n世界\"" + padWs,
                padWs + "12345.678e-2" + padWs,
                padWs + "true" + padWs,
                padWs + "false" + padWs,
                padWs + "null" + padWs,
                "{\"e1\": {}, \"e2\": [], \"arr\": [{}, [], [{}], {\"x\": []}]}",
                "{\"k\": 1}" + " ".repeat(5000) // > 4 KiB trailing whitespace
        };
        for (String s : validDocs) {
            assertBothWidthsAcceptAndMatchScalar(utf8(s));
        }

        // Trailing junk after > 4 KiB whitespace must be caught by verifyEof!
        assertBothWidthsReject(utf8("{\"k\": 1}" + " ".repeat(5000) + "x"));
        assertBothWidthsReject(utf8("{}" + " ".repeat(5000) + "{}"));
        // Invalid UTF-8 in trailing whitespace after > 4 KiB
        byte[] badTrail = utf8("{\"k\": 1}" + " ".repeat(5000));
        badTrail[badTrail.length - 1] = (byte) 0xFF;
        assertBothWidthsReject(badTrail);
        // Raw control bytes inside strings decline in SIMD (so NulPolicy.REJECT throws and ALLOW matches scalar)
        ParseOptions nulReject = TU.withNulPolicy(ParseOptions.NulPolicy.REJECT);
        byte[] rawNulInStr = utf8("{\"k\": \"a\u0000b\", \"pad\": \"" + "x".repeat(1100) + "\"}");
        assertNull(parseWidth(rawNulInStr, 0, rawNulInStr.length, 512));
        assertNull(parseWidth(rawNulInStr, 0, rawNulInStr.length, 256));
        assertThrows(JsonParseException.class, () -> JqValues.parseDocumentStrict(rawNulInStr, nulReject));
        assertEquals(
                withVectorDisabled(() -> JqValues.parseDocumentStrict(rawNulInStr, TU)).toJsonString(),
                JqValues.parseDocumentStrict(rawNulInStr, TU).toJsonString());

        for (String rawCtrl : new String[]{"{\"k\": \"a\nb\"}", "{\"k\": \"a\tb\"}"}) {
            byte[] cb = utf8(rawCtrl);
            assertNull(parseWidth(cb, 0, cb.length, 512));
            assertNull(parseWidth(cb, 0, cb.length, 256));
            assertEquals(
                    withVectorDisabled(() -> JqValues.parseDocumentStrict(cb, TU)).toJsonString(),
                    JqValues.parseDocumentStrict(cb, TU).toJsonString());
        }

        // Non-ws control bytes & backslashes outside strings must be rejected by both SIMD and strict scalar
        assertBothWidthsReject(utf8("{\"k\": 1}\u0000"));
        assertBothWidthsReject(utf8("{\"k\": 1}\u000B"));
        assertBothWidthsReject(utf8("{\"k\": \\1}"));
        // Grammar edge errors
        String[] invalid = {
                "{\"a\": 1,}", "[1, 2,]", "{\"a\" 1}", "{\"a\": : 1}",
                "{\"a\": 123true}", "{\"a\": true123}", "{\"a\": false0}", "{\"a\": nullx}",
                "{\"a\": 01}", "{\"a\": -01}", "{\"a\": 1.}", "{\"a\": .5}",
                "{\"a\": --1}", "{\"a\": 1e}", "{\"a\": 1e+}", "{\"a\": 123\"b\"}",
                "{\"a\": \"unterminated}", "{\"a\": [1, 2}", "[1, 2"
        };
        for (String bad : invalid) {
            assertBothWidthsReject(utf8(bad));
        }
    }

    @Test
    void enforcesResourceLimitsAndDeepRecursionDeclinesCleanly() {
        String prettyPad = ",\n  \"p\": \"" + "x".repeat(1100) + "\"";
        // maxDepth including empty {} / [] at boundary
        byte[] depth2Empty = utf8("{\"a\": {}" + prettyPad + "}");
        assertNull(SimdStructuralTapeParser.parseWithWidth(depth2Empty, 0, depth2Empty.length, 1, -1, -1, -1, -1, 512));
        assertNotNull(SimdStructuralTapeParser.parseWithWidth(depth2Empty, 0, depth2Empty.length, 2, -1, -1, -1, -1, 512));
        assertThrows(JsonParseException.class,
                () -> JqValues.parseDocumentStrict(depth2Empty, TU.withMaxDepth(1)));

        // Depth > MAX_RECURSION (256) declines cleanly to scalar TapeParser and still parses identically!
        String deep = "[".repeat(300) + "1" + "]".repeat(300) + " ".repeat(500);
        byte[] deepBytes = utf8(deep);
        assertNull(parseWidth(deepBytes, 0, deepBytes.length, 512));
        assertEquals(
                withVectorDisabled(() -> JqValues.parseDocumentStrict(deepBytes, TU)).toJsonString(),
                JqValues.parseDocumentStrict(deepBytes, TU).toJsonString());

        // maxStringLength & maxKeyLength
        byte[] strDoc = utf8("{\n  \"k\": \"" + "v".repeat(200) + "\"" + prettyPad + "\n}");
        assertNull(SimdStructuralTapeParser.parseWithWidth(strDoc, 0, strDoc.length, 100, -1, -1, 150, 100, 512));
        assertThrows(JsonParseException.class,
                () -> JqValues.parseDocumentStrict(strDoc, TU.withMaxStringLength(150)));

        byte[] keyDoc = utf8("{\n  \"" + "k".repeat(100) + "\": \"v\"" + prettyPad + "\n}");
        assertNull(SimdStructuralTapeParser.parseWithWidth(keyDoc, 0, keyDoc.length, 100, -1, -1, 2000, 99, 512));
        assertThrows(JsonParseException.class,
                () -> JqValues.parseDocumentStrict(keyDoc, TU.withMaxKeyLength(99)));

        // maxNumberLength & maxNumberScale
        byte[] numDoc = utf8("{\n  \"n\": 12345678901" + prettyPad + "\n}");
        assertNull(SimdStructuralTapeParser.parseWithWidth(numDoc, 0, numDoc.length, 100, 10, -1, -1, -1, 512));
        assertThrows(JsonParseException.class,
                () -> JqValues.parseDocumentStrict(numDoc, TU.withMaxNumberLength(10)));

        byte[] scaleDoc = utf8("{\n  \"n\": 1.234567" + prettyPad + "\n}");
        assertNull(SimdStructuralTapeParser.parseWithWidth(scaleDoc, 0, scaleDoc.length, 100, -1, 5, -1, -1, 512));
        assertThrows(JsonParseException.class,
                () -> JqValues.parseDocumentStrict(scaleDoc, TU.withMaxNumberScale(5)));
    }

    @Test
    void benchmarkFixturesFullParity() throws Exception {
        Path base = Path.of("../jjq-benchmark/src/main/resources/benchmark-data");
        if (!Files.isDirectory(base)) {
            base = Path.of("jjq-benchmark/src/main/resources/benchmark-data");
        }
        for (String name : new String[]{"twitter.json", "schema-run.json", "flat-10kb.json", "wide-10kb.json"}) {
            Path p = base.resolve(name);
            if (Files.isRegularFile(p)) {
                byte[] bytes = Files.readAllBytes(p);
                if (name.equals("twitter.json") || name.equals("schema-run.json")) {
                    assertNotNull(kernel.parse(bytes, 0, bytes.length, 10_000), "Kernel must engage on " + name);
                } else if (name.equals("wide-10kb.json")) {
                    assertNull(kernel.parse(bytes, 0, bytes.length, 10_000, -1, -1, -1, -1, true, false),
                            "Dense wide-10kb declines in TU");
                    assertNotNull(kernel.parse(bytes, 0, bytes.length, 10_000, -1, -1, -1, -1, true, true),
                            "Dense wide-10kb engages in REJECT (verifyUnique)");
                } else {
                    assertNull(kernel.parse(bytes, 0, bytes.length, 10_000),
                            "Dense short-token flat-10kb declines to scalar TapeParser");
                }
                assertBothWidthsAcceptAndMatchScalar(bytes);
            }
        }
    }

    @Test
    void randomizedPrettyUtf8EscapedDifferentialFuzz() {
        Random rng = new Random(0x378_001L);
        String[] vals = {
                "\"clean\"", "\"\"", "\"café 日本語 🚀\"", "\"line1\\nline2\\\"q\\\\s\\/u\\u0041\\uD83D\\uDE80\"",
                "0", "-0", "1", "42", "-500", "3.14", "3.0", "13.5", "10000000.5", "1e5", "-2.5e-3",
                "505874924095815681", "true", "false", "null", "{}", "[]",
                "[1, \"a\", true, null, {}, []]",
                "{\"n\": 1, \"s\": \"x\\ny\", \"u\": \"€\"}"
        };
        String[] seps = {":", ": ", " : ", ":\n  "};
        String[] commas = {",", ", ", ",\n  ", " ,\r\n\t"};

        for (int round = 0; round < 500; round++) {
            boolean rootArray = (round % 5 == 0);
            StringBuilder sb = new StringBuilder();
            if (rng.nextBoolean()) sb.append(" \t\n ");
            sb.append(rootArray ? '[' : '{');
            int n = 40 + rng.nextInt(40);
            for (int i = 0; i < n; i++) {
                if (i > 0) sb.append(commas[rng.nextInt(commas.length)]);
                if (!rootArray) {
                    String k = (i % 17 == 0) ? "k\\n" + i : (i % 13 == 0 ? "k_é_" + i : "k" + i);
                    sb.append('"').append(k).append('"').append(seps[rng.nextInt(seps.length)]);
                }
                sb.append(vals[rng.nextInt(vals.length)]);
            }
            sb.append(rootArray ? ']' : '}');
            if (rng.nextBoolean()) sb.append("\r\n ");
            byte[] bytes = utf8(sb.toString());
            assertBothWidthsAcceptAndMatchScalar(bytes);
        }
    }

    @Test
    void duplicateKeyVerificationWithEscapedKeysAndWideSchemas() {
        String pad = ", \"pad\": \"" + "x".repeat(1100) + "\"";

        // 1-key, 2-key, 3-key, 20-key (linear fingerprint), 50-key (hash) objects with unique escaped keys
        byte[] oneKey = utf8("{\"a\\nb\": \"" + "x".repeat(1100) + "\"}");
        byte[] twoKeys = utf8("{\"a\\nb\": 1, \"a\\tb\": \"" + "x".repeat(1100) + "\"}");
        byte[] threeKeys = utf8("{\"a\\nb\": 1, \"c\\u0044\": 2" + pad + "}");
        StringBuilder twenty = new StringBuilder("{\"k\\n0\": 0");
        for (int i = 1; i < 20; i++) twenty.append(", \"key_long_prefix_").append(i).append("\": ").append(i);
        twenty.append(pad).append('}');
        StringBuilder fifty = new StringBuilder("{\"k\\t0\": 0");
        for (int i = 1; i < 50; i++) fifty.append(", \"wide_tenant_key_").append(i).append("\": ").append(i);
        fifty.append(pad).append('}');
        StringBuilder nonFlat = new StringBuilder("{\"k\\n0\": [1, 2], \"child\": {\"x\\ty\": 1, \"z\": 2}");
        for (int i = 1; i < 16; i++) nonFlat.append(", \"nf_").append(i).append("\": ").append(i);
        nonFlat.append(pad).append('}');

        for (byte[] ok : new byte[][]{oneKey, twoKeys, threeKeys, utf8(twenty.toString()),
                utf8(fifty.toString()), utf8(nonFlat.toString())}) {
            assertNotNull(kernel.parse(ok, 0, ok.length, 10_000));
            assertBothWidthsAcceptAndMatchScalar(ok);
        }

        // Prefix-subset flat schemas (28 keys -> 20-key matching prefix -> 20-key duplicate at end)
        StringBuilder row28 = new StringBuilder("{");
        StringBuilder row20Ok = new StringBuilder("{");
        StringBuilder row20Dup = new StringBuilder("{");
        for (int i = 0; i < 28; i++) {
            if (i > 0) row28.append(", ");
            row28.append("\"metric.cpu.host_").append(i).append("\": ").append(i);
        }
        row28.append('}');
        for (int i = 0; i < 20; i++) {
            if (i > 0) { row20Ok.append(", "); row20Dup.append(", "); }
            row20Ok.append("\"metric.cpu.host_").append(i).append("\": ").append(i * 2);
            int dupIdx = (i == 19) ? 3 : i;
            row20Dup.append("\"metric.cpu.host_").append(dupIdx).append("\": ").append(i * 2);
        }
        row20Ok.append('}');
        row20Dup.append('}');
        byte[] prefixOk = utf8("[" + row28 + ", " + row20Ok + ", " + row20Ok + "]");
        assertBothWidthsAcceptAndMatchScalar(prefixOk);

        // Escaped duplicate keys colliding with clean keys across all verifier tiers
        String[] dupDocs = {
                "{\"ab\": 1, \"a\\u0062\": 2" + pad + "}",
                "{\"x\": 1, \"a\\nb\": 2, \"a\\u000ab\": 3" + pad + "}",
                twenty.toString().replace("}", ", \"k\\u000a0\": 99}"),
                fifty.toString().replace("}", ", \"k\\u00090\": 99}"),
                nonFlat.toString().replace("}", ", \"k\\u000a0\": 99}"),
                "[" + row28 + ", " + row20Ok + ", " + row20Dup + "]"
        };
        ParseOptions reject = ParseOptions.defaults();
        for (String dup : dupDocs) {
            byte[] b = utf8(dup);
            IllegalArgumentException expected = assertThrows(IllegalArgumentException.class,
                    () -> withVectorDisabled(() -> JqValues.parseDocumentStrict(b, reject)));
            IllegalArgumentException actual = assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseDocumentStrict(b, reject));
            assertEquals(expected.getMessage(), actual.getMessage(), "Exact duplicate diagnostic parity");
        }
    }

    @Test
    void canonicalEscapedStringTaggingAndTapeWalkParity() {
        // Issue #378 #4: verify SimdStructuralTapeParser emits TAG_STRING_ESC_CANON (4) for
        // canonical escaped keys & values and TAG_STRING_ESC (7) for \/ and Unicode escapes
        // across both 512-bit and 256-bit widths, and exercises tape-walk serialization
        // (non-canonical 1.0 clears canMinifyRoot()).
        StringBuilder sb = new StringBuilder("{\n");
        sb.append("  \"canonVal\": \"line1\\nline2\\t\\\"q\\\"\\\\s\\b\\f\\r café 🚀\",\n");
        sb.append("  \"canonKey\\n1\": \"v1\",\n");
        sb.append("  \"slashVal\": \"a\\/b\",\n");
        sb.append("  \"uniVal\": \"\\u0041\\uD83D\\uDE80\",\n");
        sb.append("  \"slashKey\\/1\": \"v2\",\n");
        sb.append("  \"arr\": [\"ok\\n1\", \"no\\/2\", \"café\\t3\"],\n");
        sb.append("  \"nc\": 1.0");
        for (int i = 0; i < 60; i++) {
            sb.append(",\n  \"f").append(i).append("\": \"row\\n").append(i).append("\\t\\\"x\\\"\"");
        }
        sb.append("\n}");
        byte[] bytes = utf8(sb.toString());

        JsonTapeParseKernel.Result r512 = parseWidth(bytes, 0, bytes.length, 512);
        JsonTapeParseKernel.Result r256 = parseWidth(bytes, 0, bytes.length, 256);
        assertNotNull(r512);
        assertNotNull(r256);
        assertFalse(r512.compactLayout());
        assertFalse(r512.allCanonical());
        assertArrayEquals(Arrays.copyOf(r512.tape(), r512.size()),
                Arrays.copyOf(r256.tape(), r256.size()),
                "512 vs 256 tape words must match");

        long[] t = r512.tape();
        assertEquals(4, (int) (t[2] >>> 60), "canonVal must be TAG_STRING_ESC_CANON (4)");
        assertEquals(4, (int) (t[3] >>> 60), "canonKey must be TAG_STRING_ESC_CANON (4)");
        assertEquals(7, (int) (t[6] >>> 60), "slashVal must be TAG_STRING_ESC (7)");
        assertEquals(7, (int) (t[8] >>> 60), "uniVal must be TAG_STRING_ESC (7)");
        assertEquals(7, (int) (t[9] >>> 60), "slashKey must be TAG_STRING_ESC (7)");
        assertEquals(4, (int) (t[13] >>> 60), "arr[0] ok\\n1 must be TAG_STRING_ESC_CANON (4)");
        assertEquals(7, (int) (t[14] >>> 60), "arr[1] no\\/2 must be TAG_STRING_ESC (7)");
        assertEquals(4, (int) (t[15] >>> 60), "arr[2] café\\t3 must be TAG_STRING_ESC_CANON (4)");

        assertBothWidthsAcceptAndMatchScalar(bytes);

        // Verify lazy root, extracted subtree, and materialized JqValue byte parity against eager parseStrict
        byte[] expected = JqValues.serializeToBytes(JqValues.parseStrict(bytes));
        JqDocument vecDoc = JqValues.parseDocumentStrict(bytes, TU);
        assertArrayEquals(expected, vecDoc.toJsonBytes());
        assertArrayEquals(expected, JqValues.serializeToBytes(vecDoc.toLazyJqValue()));
        assertArrayEquals(expected, JqValues.serializeToBytes(vecDoc.toJqValue()));
        assertArrayEquals(utf8("[\"ok\\n1\",\"no/2\",\"café\\t3\"]"),
                JqValues.serializeToBytes(((io.hyperfoil.tools.jjq.value.JqObject) vecDoc.toLazyJqValue()).get("arr")));
    }

    @Test
    void hasMultiKeyObjectAccurateAcrossBothWidths() {
        StringBuilder noMulti = new StringBuilder("[\n");
        for (int i = 0; i < 80; i++) {
            if (i > 0) noMulti.append(",\n");
            noMulti.append("  {\"k").append(i).append("\": {\"inner\": ").append(i).append("}}");
        }
        noMulti.append("\n]");
        byte[] noMultiBytes = utf8(noMulti.toString());
        JsonTapeParseKernel.Result r512 = parseWidth(noMultiBytes, 0, noMultiBytes.length, 512);
        JsonTapeParseKernel.Result r256 = parseWidth(noMultiBytes, 0, noMultiBytes.length, 256);
        assertNotNull(r512);
        assertNotNull(r256);
        assertFalse(r512.hasMultiKeyObject(), "512-bit: 1-key objects only must set hasMultiKeyObject=false");
        assertFalse(r256.hasMultiKeyObject(), "256-bit: 1-key objects only must set hasMultiKeyObject=false");

        byte[] withMulti = utf8(noMulti.substring(0, noMulti.length() - 2) + ",\n  {\"a\": 1, \"b\": 2}\n]");
        JsonTapeParseKernel.Result m512 = parseWidth(withMulti, 0, withMulti.length, 512);
        JsonTapeParseKernel.Result m256 = parseWidth(withMulti, 0, withMulti.length, 256);
        assertNotNull(m512);
        assertNotNull(m256);
        assertTrue(m512.hasMultiKeyObject(), "512-bit: 2-key object must set hasMultiKeyObject=true");
        assertTrue(m256.hasMultiKeyObject(), "256-bit: 2-key object must set hasMultiKeyObject=true");
    }

    private interface Supplier<T> {
        T get();
    }

    private static <T> T withVectorDisabled(Supplier<T> call) {
        String prev = System.getProperty(VectorKernels.ENABLE_PROPERTY);
        System.setProperty(VectorKernels.ENABLE_PROPERTY, "false");
        VectorKernels.refreshEnabled();
        try {
            return call.get();
        } finally {
            if (prev == null) System.clearProperty(VectorKernels.ENABLE_PROPERTY);
            else System.setProperty(VectorKernels.ENABLE_PROPERTY, prev);
            VectorKernels.refreshEnabled();
        }
    }
}
