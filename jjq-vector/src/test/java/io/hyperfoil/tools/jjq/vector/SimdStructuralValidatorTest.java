package io.hyperfoil.tools.jjq.vector;

import io.hyperfoil.tools.jjq.JqProgram;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.ParseOptions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exhaustive correctness, boundary, UTF-8, escape, control-byte, limit,
 * real-fixture, and differential fuzz tests for {@link SimdStructuralValidator}
 * (issue #378 #2), exercising both the 512-bit and 2×256-bit Stage 1 indexers.
 */
class SimdStructuralValidatorTest {

    private static final ParseOptions TU =
            ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
    private final VectorStrictValidateKernel kernel = new VectorStrictValidateKernel();

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static boolean validateWidth(byte[] bytes, int start, int end, int width) {
        ParseOptions d = ParseOptions.defaults();
        return SimdStructuralValidator.validateWithWidth(bytes, start, end,
                d.maxDepth(), d.maxNumberLength(), d.maxNumberScale(),
                d.maxStringLength(), d.maxKeyLength(), width);
    }

    private static int skipWs(byte[] b, int p, int end) {
        while (p < end) {
            byte c = b[p];
            if (c != ' ' && c != '\n' && c != '\r' && c != '\t') break;
            p++;
        }
        return p;
    }

    private void assertBothWidthsAcceptAndMatchScalar(byte[] bytes) {
        int start = skipWs(bytes, 0, bytes.length);
        assertTrue(validateWidth(bytes, start, bytes.length, 512), "512-bit validator must accept");
        assertTrue(validateWidth(bytes, start, bytes.length, 256), "256-bit validator must accept");
        assertTrue(JqValues.strictValidate(bytes, 0, bytes.length, TU), "vec strictValidate must accept");
        assertTrue(withVectorDisabled(() -> JqValues.strictValidate(bytes, 0, bytes.length, TU)),
                "scalar strictValidate must accept");
    }

    private void assertBothWidthsReject(byte[] bytes) {
        int start = skipWs(bytes, 0, bytes.length);
        assertFalse(validateWidth(bytes, start, bytes.length, 512), "512-bit validator must reject");
        assertFalse(validateWidth(bytes, start, bytes.length, 256), "256-bit validator must reject");
        assertFalse(JqValues.strictValidate(bytes, 0, bytes.length, TU), "vec strictValidate must reject");
        assertFalse(withVectorDisabled(() -> JqValues.strictValidate(bytes, 0, bytes.length, TU)),
                "scalar strictValidate must reject");
    }

    @Test
    void probeHeadRoutingPolicy() {
        // Pretty-printed, jsonb::text, escaped, UTF-8, flat array, wide literal, dense nested >= MIN_BYTES -> ROUTE_SIMD_STRUCTURAL
        byte[] pretty = utf8("{\n  \"a\": \"1\"" + ",\n  \"k\": \"v\"".repeat(50) + "\n}");
        assertEquals(VectorStrictValidateKernel.ROUTE_SIMD_STRUCTURAL,
                VectorStrictValidateKernel.probeHead(pretty, 0, pretty.length));
        assertTrue(kernel.validate(pretty, 0, pretty.length, 1000));

        byte[] jsonb = utf8("{\"a\": 1" + ", \"k\": \"val\"".repeat(50) + "}");
        assertEquals(VectorStrictValidateKernel.ROUTE_SIMD_STRUCTURAL,
                VectorStrictValidateKernel.probeHead(jsonb, 0, jsonb.length));
        assertTrue(kernel.validate(jsonb, 0, jsonb.length, 1000));

        byte[] utf8Doc = utf8("{\"a\":\"café\"" + ",\"k\":\"v\"".repeat(80) + "}");
        assertEquals(VectorStrictValidateKernel.ROUTE_SIMD_STRUCTURAL,
                VectorStrictValidateKernel.probeHead(utf8Doc, 0, utf8Doc.length));
        assertTrue(kernel.validate(utf8Doc, 0, utf8Doc.length, 1000));

        byte[] escDoc = utf8("{\"a\":\"x\\ny\"" + ",\"k\":\"v\"".repeat(80) + "}");
        assertEquals(VectorStrictValidateKernel.ROUTE_SIMD_STRUCTURAL,
                VectorStrictValidateKernel.probeHead(escDoc, 0, escDoc.length));
        assertTrue(kernel.validate(escDoc, 0, escDoc.length, 1000));

        byte[] flatArr = utf8("[" + "1,false,null,true,\"x\",".repeat(40) + "0]");
        assertEquals(VectorStrictValidateKernel.ROUTE_SIMD_STRUCTURAL,
                VectorStrictValidateKernel.probeHead(flatArr, 0, flatArr.length));
        assertTrue(kernel.validate(flatArr, 0, flatArr.length, 1000));

        byte[] wideLit = utf8("{\"a\":true,\"b\":false,\"c\":null" + ",\"k\":\"v\"".repeat(80) + "}");
        assertEquals(VectorStrictValidateKernel.ROUTE_SIMD_STRUCTURAL,
                VectorStrictValidateKernel.probeHead(wideLit, 0, wideLit.length));
        assertTrue(kernel.validate(wideLit, 0, wideLit.length, 1000));

        byte[] denseNested = utf8("{\"a\":".repeat(12) + "\"" + "x".repeat(520) + "\"" + "}".repeat(12));
        assertEquals(VectorStrictValidateKernel.ROUTE_SIMD_STRUCTURAL,
                VectorStrictValidateKernel.probeHead(denseNested, 0, denseNested.length));
        assertTrue(kernel.validate(denseNested, 0, denseNested.length, 1000));

        // Compact ASCII string/numeric KV object stays on ROUTE_COMPACT_KV
        byte[] compactKv = utf8("{\"k0\":\"v0\"" + ",\"k1\":\"value\"".repeat(80) + "}");
        assertEquals(VectorStrictValidateKernel.ROUTE_COMPACT_KV,
                VectorStrictValidateKernel.probeHead(compactKv, 0, compactKv.length));
        assertTrue(kernel.validate(compactKv, 0, compactKv.length, 1000));

        // Non-compact doc below MIN_BYTES declines cleanly to scalar
        byte[] shortPretty = utf8("{\n  \"a\": \"1\",\n  \"b\": \"" + "x".repeat(300) + "\"\n}");
        assertTrue(shortPretty.length < SimdStructuralValidator.MIN_BYTES);
        assertEquals(VectorStrictValidateKernel.ROUTE_DECLINE,
                VectorStrictValidateKernel.probeHead(shortPretty, 0, shortPretty.length));
    }

    @Test
    void utf8ValidAcrossBlockAndChunkBoundaries() {
        String[] chars = {"é", "€", "日", "\uD83D\uDE80"};
        for (String ch : chars) {
            for (int pad = 55; pad <= 72; pad++) {
                String doc = "{\n  \"p\": \"" + "a".repeat(pad) + ch + "z\",\n  \"q\": \"" + ch.repeat(5) + "\"\n}";
                assertBothWidthsAcceptAndMatchScalar(utf8(doc));
            }
            for (int pad = 4084; pad <= 4100; pad++) {
                String doc = "{\"p\": \"" + "a".repeat(pad) + ch + "z\", \"n\": 42}";
                assertBothWidthsAcceptAndMatchScalar(utf8(doc));
            }
            String headUtf8 = "{\"k\": \"" + ch + "hello\", \"rest\": \"" + "x".repeat(600) + "\"}";
            assertBothWidthsAcceptAndMatchScalar(utf8(headUtf8));
        }
    }

    @Test
    void utf8InvalidSequencesRejectedAtEveryPosition() {
        byte[][] badSeqs = {
                {(byte) 0x80},
                {(byte) 0xBF},
                {(byte) 0xC0, (byte) 0x80},
                {(byte) 0xC1, (byte) 0xBF},
                {(byte) 0xE0, (byte) 0x80, (byte) 0x80},
                {(byte) 0xE0, (byte) 0x9F, (byte) 0xBF},
                {(byte) 0xED, (byte) 0xA0, (byte) 0x80},
                {(byte) 0xED, (byte) 0xBF, (byte) 0xBF},
                {(byte) 0xF0, (byte) 0x80, (byte) 0x80, (byte) 0x80},
                {(byte) 0xF4, (byte) 0x90, (byte) 0x80, (byte) 0x80},
                {(byte) 0xF5, (byte) 0x80, (byte) 0x80, (byte) 0x80},
                {(byte) 0xFE},
                {(byte) 0xFF},
                {(byte) 0xC3, (byte) 0x20},
                {(byte) 0xE2, (byte) 0x82, (byte) 0x20},
                {(byte) 0xF0, (byte) 0x9F, (byte) 0x98, (byte) 0x20}
        };
        int[] offsets = {10, 62, 63, 64, 4094, 4095, 4096, 4120};
        for (int off : offsets) {
            for (byte[] seq : badSeqs) {
                byte[] buf = utf8("{\"s\":\"" + "a".repeat(off) + "x".repeat(seq.length) + "b".repeat(80) + "\"}");
                int pos = 6 + off;
                System.arraycopy(seq, 0, buf, pos, seq.length);
                assertBothWidthsReject(buf);
            }
        }
        // Truncated UTF-8 at exact 64-byte EOF (no tail block)
        byte[] exact64 = utf8("{\"s\":\"" + "a".repeat(55) + "x\"}");
        assertEquals(64, exact64.length);
        exact64[63] = (byte) 0xE2;
        assertBothWidthsReject(exact64);
    }

    @Test
    void escapesAndBackslashRunsAcrossBoundaries() {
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
        for (int pad = 4088; pad <= 4098; pad++) {
            String doc = "{\"a\": \"" + "a".repeat(pad)
                    + "\\\"end\", \"b\": \"ok\\n\\t\\/\\b\\f\\r\\\\\\u0041\\uD83D\\uDE80\"}";
            assertBothWidthsAcceptAndMatchScalar(utf8(doc));
        }

        // Lone surrogates and invalid escapes rejected
        String pad = ", \"p\": \"" + "x".repeat(600) + "\"";
        for (String bad : new String[]{
                "\\uD800", "\\uDC00", "\\uD800\\u0041",
                "\\a", "\\x41", "\\u123", "\\u123G", "\\1"
        }) {
            byte[] b = utf8("{\"a\": \"" + bad + "\"" + pad + "}");
            assertBothWidthsReject(b);
        }
    }

    @Test
    void rawControlBytesInsideStringsMatchStrictByteValidatorPolicies() {
        String pad = "x".repeat(600);
        // Raw control bytes (< 0x20) inside strings are accepted under NulPolicy.ALLOW
        for (String ctrl : new String[]{"\n", "\r", "\t", "\u0001", "\u001F", "\u0000"}) {
            byte[] doc = utf8("{\n  \"a\": \"pre" + ctrl + "post\",\n  \"p\": \"" + pad + "\"\n}");
            assertBothWidthsAcceptAndMatchScalar(doc);
        }
        // Under NulPolicy.REJECT, raw NUL inside string must be rejected while other controls pass
        ParseOptions nulReject = TU.withNulPolicy(ParseOptions.NulPolicy.REJECT);
        byte[] withNul = utf8("{\n  \"a\": \"pre\u0000post\",\n  \"p\": \"" + pad + "\"\n}");
        assertFalse(JqValues.strictValidate(withNul, 0, withNul.length, nulReject));
        assertFalse(withVectorDisabled(() -> JqValues.strictValidate(withNul, 0, withNul.length, nulReject)));

        byte[] withNl = utf8("{\n  \"a\": \"pre\npost\",\n  \"p\": \"" + pad + "\"\n}");
        assertTrue(JqValues.strictValidate(withNl, 0, withNl.length, nulReject));
        assertTrue(withVectorDisabled(() -> JqValues.strictValidate(withNl, 0, withNl.length, nulReject)));

        // Non-whitespace control bytes & backslashes OUTSIDE strings must be rejected
        assertBothWidthsReject(utf8("{\n  \"a\": 1,\n  \"p\": \"" + pad + "\"\n}\u0000"));
        assertBothWidthsReject(utf8("{\n  \"a\": 1,\n  \"p\": \"" + pad + "\"\n}\u000B"));
        assertBothWidthsReject(utf8("{\n  \"a\": \\1,\n  \"p\": \"" + pad + "\"\n}"));
    }

    @Test
    void sliceOffsetLeadingWsAndTrailingJunkAcrossChunks() {
        String json = "{\n  \"greeting\": \"café 日本語 🚀\",\n  \"escaped\": \"a\\nb\\\"c\",\n  \"nums\": [0, -1, 3.14, 1e5, 505874924095815681],\n  \"flags\": [true, false, null, {}, []]\n}";
        byte[] payload = utf8(json);
        for (int start : new int[]{0, 1, 2, 3, 7, 63, 64, 65}) {
            byte[] padded = new byte[start + payload.length + 17];
            Arrays.fill(padded, 0, start, (byte) 0xE2);
            if (start > 0) padded[start - 1] = (byte) '\\';
            System.arraycopy(payload, 0, padded, start, payload.length);
            Arrays.fill(padded, start + payload.length, padded.length, (byte) 0xFF);

            assertTrue(validateWidth(padded, start, start + payload.length, 512));
            assertTrue(validateWidth(padded, start, start + payload.length, 256));
            assertTrue(JqValues.strictValidate(padded, start, payload.length, TU));
        }

        // Direct call with leading whitespace at start must reject (matches JsonStrictValidateKernel contract)
        byte[] leadWs = utf8("  {\"a\": \"" + "x".repeat(600) + "\"}");
        assertFalse(validateWidth(leadWs, 0, leadWs.length, 512));
        assertFalse(validateWidth(leadWs, 0, leadWs.length, 256));
        assertTrue(JqValues.strictValidate(leadWs, 0, leadWs.length, TU));

        // Root primitives and > 4 KiB trailing whitespace
        String ws = " ".repeat(5000);
        for (String valid : new String[]{
                "{}" + ws, "[]" + ws, "\"hello\\n世界\"" + ws,
                "12345.678e-2" + ws, "true" + ws, "false" + ws, "null" + ws
        }) {
            assertBothWidthsAcceptAndMatchScalar(utf8(valid));
        }
        // Trailing junk or bad UTF-8 past > 4 KiB whitespace
        assertBothWidthsReject(utf8("{\"k\": 1}" + ws + "x"));
        assertBothWidthsReject(utf8("{}" + ws + "{}"));
        byte[] badTrail = utf8("{\"k\": 1}" + ws);
        badTrail[badTrail.length - 1] = (byte) 0xFF;
        assertBothWidthsReject(badTrail);
    }

    @Test
    void enforcesResourceLimitsIncludingDecodedEscapedLengthsAndDeepRecursion() {
        String prettyPad = ",\n  \"p\": \"" + "x".repeat(600) + "\"";
        // maxDepth: 0 allows root primitives only; container fails
        byte[] rootNum = utf8("42" + " ".repeat(600));
        assertTrue(SimdStructuralValidator.validateWithWidth(rootNum, 0, rootNum.length, 0, -1, -1, -1, -1, 512));
        byte[] depth1 = utf8("{}" + " ".repeat(600));
        assertFalse(SimdStructuralValidator.validateWithWidth(depth1, 0, depth1.length, 0, -1, -1, -1, -1, 512));
        assertTrue(SimdStructuralValidator.validateWithWidth(depth1, 0, depth1.length, 1, -1, -1, -1, -1, 512));

        byte[] depth2Empty = utf8("{\"a\": {}" + prettyPad + "}");
        assertFalse(SimdStructuralValidator.validateWithWidth(depth2Empty, 0, depth2Empty.length, 1, -1, -1, -1, -1, 512));
        assertTrue(SimdStructuralValidator.validateWithWidth(depth2Empty, 0, depth2Empty.length, 2, -1, -1, -1, -1, 512));
        assertFalse(JqValues.strictValidate(depth2Empty, 0, depth2Empty.length, TU.withMaxDepth(1)));

        // Depth 62..256 (crossing MASK_MAX_DEPTH=63 handoff to validateDeep) with mixed objects & arrays
        for (int depth : new int[]{62, 63, 64, 65, 128, 256}) {
            StringBuilder open = new StringBuilder();
            StringBuilder close = new StringBuilder();
            for (int i = 0; i < depth; i++) {
                if ((i & 1) == 0) {
                    open.append("{\"a\":");
                    close.insert(0, '}');
                } else {
                    open.append('[');
                    close.insert(0, ']');
                }
            }
            byte[] validDeep = utf8(open + "\"ok\\n\"" + close + " ".repeat(100));
            assertBothWidthsAcceptAndMatchScalar(validDeep);
            // Mismatched bracket at depth-1 must reject
            byte[] badDeep = validDeep.clone();
            int flip = open.length() + 6; // first close bracket
            badDeep[flip] = (byte) (badDeep[flip] == '}' ? ']' : '}');
            assertBothWidthsReject(badDeep);
        }

        // Depth > MAX_RECURSION (256) declines cleanly to scalar StrictByteValidator and still validates true!
        byte[] deepBytes = utf8("[".repeat(300) + "1" + "]".repeat(300) + " ".repeat(500));
        assertFalse(validateWidth(deepBytes, 0, deepBytes.length, 512));
        assertFalse(validateWidth(deepBytes, 0, deepBytes.length, 256));
        assertTrue(JqValues.strictValidate(deepBytes, 0, deepBytes.length, TU));

        // Escaped string where rawLen (12) > maxStringLength (6) but decoded UTF-8 length (6) <= 6 -> MUST ACCEPT!
        byte[] escDecodedOk = utf8("{\n  \"s\": \"\\n\\n\\n\\n\\n\\n\",\n  \"k\": \"ok\"\n}" + " ".repeat(520));
        assertTrue(SimdStructuralValidator.validateWithWidth(escDecodedOk, 0, escDecodedOk.length, 100, -1, -1, 6, 10, 512));
        assertTrue(SimdStructuralValidator.validateWithWidth(escDecodedOk, 0, escDecodedOk.length, 100, -1, -1, 6, 10, 256));
        assertTrue(JqValues.strictValidate(escDecodedOk, 0, escDecodedOk.length, TU.withMaxStringLength(6)));
        assertFalse(SimdStructuralValidator.validateWithWidth(escDecodedOk, 0, escDecodedOk.length, 100, -1, -1, 5, 10, 512));
        assertFalse(JqValues.strictValidate(escDecodedOk, 0, escDecodedOk.length, TU.withMaxStringLength(5)));

        // Escaped key where rawLen (6) > maxKeyLength (3) but decoded length (3) <= 3 -> MUST ACCEPT!
        byte[] escKeyOk = utf8("{\n  \"\\n\\t\\r\": \"v\"\n}" + " ".repeat(520));
        assertTrue(SimdStructuralValidator.validateWithWidth(escKeyOk, 0, escKeyOk.length, 100, -1, -1, 10, 3, 512));
        assertFalse(SimdStructuralValidator.validateWithWidth(escKeyOk, 0, escKeyOk.length, 100, -1, -1, 10, 2, 512));
        assertTrue(JqValues.strictValidate(escKeyOk, 0, escKeyOk.length, TU.withMaxKeyLength(3)));
        assertFalse(JqValues.strictValidate(escKeyOk, 0, escKeyOk.length, TU.withMaxKeyLength(2)));

        // maxNumberLength & maxNumberScale
        byte[] longNum = utf8("{\n  \"n\": 1234567890" + prettyPad + "\n}");
        assertTrue(SimdStructuralValidator.validateWithWidth(longNum, 0, longNum.length, 100, 10, -1, -1, -1, 512));
        assertFalse(SimdStructuralValidator.validateWithWidth(longNum, 0, longNum.length, 100, 9, -1, -1, -1, 512));
        assertFalse(JqValues.strictValidate(longNum, 0, longNum.length, TU.withMaxNumberLength(9)));

        byte[] expNum = utf8("{\n  \"n\": 1e6" + prettyPad + "\n}");
        assertTrue(SimdStructuralValidator.validateWithWidth(expNum, 0, expNum.length, 100, -1, 6, -1, -1, 512));
        assertFalse(SimdStructuralValidator.validateWithWidth(expNum, 0, expNum.length, 100, -1, 5, -1, -1, 512));
        assertFalse(JqValues.strictValidate(expNum, 0, expNum.length, TU.withMaxNumberScale(5)));
    }

    @Test
    void realBenchmarkFixturesAndApplyStrictMatchScalar() throws Exception {
        Path dataDir = Path.of("../jjq-benchmark/src/main/resources/benchmark-data");
        if (!Files.isDirectory(dataDir)) {
            dataDir = Path.of("jjq-benchmark/src/main/resources/benchmark-data");
        }
        if (!Files.isDirectory(dataDir)) return;
        for (String name : new String[]{"twitter.json", "schema-run.json", "flat-10kb.json", "wide-10kb.json"}) {
            Path p = dataDir.resolve(name);
            if (!Files.isRegularFile(p)) continue;
            byte[] bytes = Files.readAllBytes(p);
            assertBothWidthsAcceptAndMatchScalar(bytes);
        }
        Path tw = dataDir.resolve("twitter.json");
        if (Files.isRegularFile(tw)) {
            byte[] bytes = Files.readAllBytes(tw);
            JqProgram prog = JqProgram.compile(".statuses[0].user.screen_name");
            String vecOut = prog.applyStrict(bytes, TU).toJsonString();
            String scalarOut = withVectorDisabled(() -> prog.applyStrict(bytes, TU).toJsonString());
            assertEquals(scalarOut, vecOut);
        }
    }

    @Test
    void randomizedDifferentialFuzz512And256MatchScalar() {
        Random rng = new Random(0x3780_0002L);
        String[] keys = {"a", "b", "k_1", "café", "key\\n1", "emoji🚀", "", "long_key_name_12345"};
        String[] vals = {
                "0", "-0", "1", "42", "-123456789012345", "3.14159", "0.0", "1e10", "-2.5E-3",
                "true", "false", "null", "\"\"", "\"hello\"", "\"a\\nb\\t\\\"c\"", "\"café 日本語 🚀\"",
                "\"\\u0041\\uD83D\\uDE00\"", "{}", "[]", "[1, 2, 3]", "{\"x\": 1, \"y\": \"z\"}",
                "\"raw\nctrl\"",
                // Invalid tokens to verify exact rejection parity
                "01", "-01", "1.", ".5", "1e", "1e+", "trux", "fals", "nul", "\"unterm", "\"\\x41\"", "\"\\uD800\""
        };
        for (int round = 0; round < 5_000; round++) {
            boolean pretty = rng.nextBoolean();
            String doc = genDoc(rng, keys, vals, pretty, 0);
            if (rng.nextInt(5) == 0 && doc.length() > 2) {
                int pos = rng.nextInt(doc.length());
                char[] muts = {',', ':', '"', '{', '}', '[', ']', '\\', ' ', 'x', '\u0000'};
                doc = doc.substring(0, pos) + muts[rng.nextInt(muts.length)] + doc.substring(pos + 1);
            }
            byte[] b = utf8(doc);
            int start = skipWs(b, 0, b.length);
            boolean scalar = withVectorDisabled(() -> JqValues.strictValidate(b, 0, b.length, TU));
            boolean vec = JqValues.strictValidate(b, 0, b.length, TU);
            assertEquals(scalar, vec, "end-to-end mismatch round=" + round + " doc=" + doc);
            if (start < b.length) {
                boolean v512 = validateWidth(b, start, b.length, 512);
                boolean v256 = validateWidth(b, start, b.length, 256);
                assertEquals(v512, v256, "512 vs 256 mismatch round=" + round + " doc=" + doc);
                assertEquals(scalar, v512, "SIMD vs scalar mismatch round=" + round + " doc=" + doc);
            }
        }
    }

    private static String genDoc(Random rng, String[] keys, String[] vals, boolean pretty, int depth) {
        String ws = pretty ? (rng.nextBoolean() ? " " : "\n  ") : "";
        StringBuilder sb = new StringBuilder();
        if (rng.nextInt(3) == 0) {
            sb.append('[').append(ws);
            int n = rng.nextInt(depth == 0 ? 12 : 5);
            for (int i = 0; i < n; i++) {
                if (i > 0) sb.append(',').append(ws);
                if (depth < 2 && rng.nextInt(5) == 0) {
                    sb.append(genDoc(rng, keys, vals, pretty, depth + 1));
                } else {
                    sb.append(vals[rng.nextInt(vals.length)]);
                }
            }
            sb.append(ws).append(']');
        } else {
            sb.append('{').append(ws);
            int n = rng.nextInt(depth == 0 ? 12 : 5);
            for (int i = 0; i < n; i++) {
                if (i > 0) sb.append(',').append(ws);
                sb.append('"').append(keys[rng.nextInt(keys.length)]).append('"')
                        .append(ws).append(':').append(ws);
                if (depth < 2 && rng.nextInt(5) == 0) {
                    sb.append(genDoc(rng, keys, vals, pretty, depth + 1));
                } else {
                    sb.append(vals[rng.nextInt(vals.length)]);
                }
            }
            sb.append(ws).append('}');
        }
        return sb.toString();
    }

    private interface SupplierEx<T> {
        T get();
    }

    private static <T> T withVectorDisabled(SupplierEx<T> call) {
        String previous = System.getProperty(VectorKernels.ENABLE_PROPERTY);
        System.setProperty(VectorKernels.ENABLE_PROPERTY, "false");
        VectorKernels.refreshEnabled();
        try {
            return call.get();
        } finally {
            if (previous == null) {
                System.clearProperty(VectorKernels.ENABLE_PROPERTY);
            } else {
                System.setProperty(VectorKernels.ENABLE_PROPERTY, previous);
            }
            VectorKernels.refreshEnabled();
        }
    }
}
