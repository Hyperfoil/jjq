package io.hyperfoil.tools.jjq.vector;

import io.hyperfoil.tools.jjq.JqProgram;
import io.hyperfoil.tools.jjq.value.JqDocument;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.JsonTapeParseKernel;
import io.hyperfoil.tools.jjq.value.ParseOptions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.ServiceLoader;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Differential and route-pinning tests for {@link VectorTapeParseKernel}
 * (issue #218 Phase 3): verifies identical {@link JqDocument} trees, node
 * counts, and query results with {@code jjq.vector.enabled} ON vs OFF.
 */
class VectorTapeParseKernelTest {

    private static final ParseOptions TU =
            ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
    private static final int STEP = VectorSupport.preferredSpecies().length();

    private final VectorTapeParseKernel kernel = new VectorTapeParseKernel();

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String padCompactKv(String head) {
        StringBuilder sb = new StringBuilder(head);
        int i = 0;
        while (sb.length() < 5 * STEP) {
            sb.append(",\"p").append(i).append("\":\"v").append(i).append('"');
            i++;
        }
        sb.append('}');
        return sb.toString();
    }

    private void assertParityWithToggle(byte[] bytes) {
        JqDocument vec = JqValues.parseDocumentStrict(bytes, TU);
        JqDocument scalar = withVectorDisabled(() -> JqValues.parseDocumentStrict(bytes, TU));
        assertEquals(scalar.nodeCount(), vec.nodeCount(), "nodeCount mismatch");
        assertEquals(scalar.type(), vec.type(), "type mismatch");
        assertEquals(scalar.toJsonString(), vec.toJsonString(), "JSON mismatch");
        assertEquals(scalar.toJqValue(), vec.toJqValue(), "value mismatch");

        // Lenient path must also agree
        JqDocument vecL = JqValues.parseDocument(bytes);
        JqDocument scalarL = withVectorDisabled(() -> JqValues.parseDocument(bytes));
        assertEquals(scalarL.nodeCount(), vecL.nodeCount(), "lenient nodeCount mismatch");
        assertEquals(scalarL.toJsonString(), vecL.toJsonString(), "lenient JSON mismatch");

        // Strict REJECT path (default ParseOptions) must also agree
        ParseOptions def = ParseOptions.defaults();
        JqDocument vecR = JqValues.parseDocumentStrict(bytes, def);
        JqDocument scalarR = withVectorDisabled(() -> JqValues.parseDocumentStrict(bytes, def));
        assertEquals(scalarR.nodeCount(), vecR.nodeCount(), "strict REJECT nodeCount mismatch");
        assertEquals(scalarR.toJsonString(), vecR.toJsonString(), "strict REJECT JSON mismatch");
    }

    @Test
    void serviceLoaderRouteAndToggleWork() {
        var it = ServiceLoader.load(JsonTapeParseKernel.class).iterator();
        assertTrue(it.hasNext(), "jjq-vector must register JsonTapeParseKernel");
        JsonTapeParseKernel loaded = it.next();
        assertNotNull(loaded);
        assertTrue(loaded instanceof VectorTapeParseKernel);
        assertTrue(kernel.isEnabled());
        assertFalse(withVectorDisabled(kernel::isEnabled));
    }

    @Test
    void compactHeadProbeGatesEngagement() {
        // Compact string-KV and numeric-KV objects >= 4 blocks engage
        byte[] ok = utf8(padCompactKv("{\"k0\":\"v0\""));
        assertTrue(VectorTapeParseKernel.compactHead(ok, 0, ok.length));
        assertNotNull(kernel.parse(ok, 0, ok.length, 10_000));

        StringBuilder numHead = new StringBuilder("{\"k0\":0");
        for (int i = 1; i < 40; i++) numHead.append(",\"k").append(i).append("\":").append(i * 1.5);
        numHead.append('}');
        byte[] okNum = utf8(numHead.toString());
        assertTrue(VectorTapeParseKernel.compactHead(okNum, 0, okNum.length));
        assertNotNull(kernel.parse(okNum, 0, okNum.length, 10_000));

        // Tiny docs (< 4 blocks) decline
        byte[] tiny = utf8("{\"a\":\"1\"}");
        assertFalse(VectorTapeParseKernel.compactHead(tiny, 0, tiny.length));

        // Pretty-printed, escaped, non-ASCII, dense-nested, literal-dense, flat array all decline
        String[] declined = {
                "{\n  \"a\": \"1\"" + ",\n  \"k\": \"v\"".repeat(30) + "\n}",
                padCompactKv("{\"a\":\"x\\ny\""),
                padCompactKv("{\"a\":\"café\""),
                "{\"a\":".repeat(10) + "\"x\"" + "}".repeat(10) + " ".repeat(20),
                padCompactKv("{\"a\":true,\"b\":false,\"c\":null"),
                "[" + "\"x\",".repeat(100) + "\"y\"]"
        };
        for (String s : declined) {
            byte[] b = utf8(s);
            assertFalse(VectorTapeParseKernel.compactHead(b, 0, b.length), "Expected decline: " + s.substring(0, Math.min(40, s.length())));
            assertNull(kernel.parse(b, 0, b.length, 10_000));
        }
    }

    @Test
    void numericKvRunsAtEveryBlockOffsetAndGrammarEdgesMatch() {
        // Numeric + mixed string/decimal/negative/zero KV runs at every residue 0..2*STEP+4
        for (int pad = 0; pad <= 2 * STEP + 4; pad++) {
            StringBuilder sb = new StringBuilder("{\"pad\":\"").append("p".repeat(pad)).append('"');
            for (int i = 0; i < 30; i++) {
                sb.append(",\"n").append(i).append("\":");
                switch (i % 6) {
                    case 0 -> sb.append(i);
                    case 1 -> sb.append(-i).append('.').append(i + 1);
                    case 2 -> sb.append('0');
                    case 3 -> sb.append("-0.25");
                    case 4 -> sb.append("\"s").append(i).append('"');
                    default -> sb.append("1234567890");
                }
            }
            sb.append('}');
            byte[] b = utf8(sb.toString());
            assertNotNull(kernel.parse(b, 0, b.length, 10_000), "Kernel must engage for numeric pad=" + pad);
            assertParityWithToggle(b);
        }

        // Exponents, nested containers, and clean-close / trailing-key errors inside numeric blocks
        for (int pad = 0; pad <= STEP + 2; pad++) {
            StringBuilder pfxSb = new StringBuilder("{\"p\":\"").append("x".repeat(pad)).append('"');
            int k = 0;
            while (pfxSb.length() < 4 * STEP + 32) {
                pfxSb.append(",\"k").append(k).append("\":").append(k);
                k++;
            }
            String pfx = pfxSb.toString();
            byte[] withExp = utf8(pfx + ",\"ex\":1.5e-10,\"z\":-0}");
            assertNotNull(kernel.parse(withExp, 0, withExp.length, 10_000), "pad=" + pad);
            assertParityWithToggle(withExp);

            for (String badTail : new String[]{
                    ",\"bare\"}", ",\"z\":05,\"t\":1}", ",\"z\":-05,\"t\":1}",
                    ",\"z\":1.2.3,\"t\":1}", ",\"z\":1.,\"t\":1}", ",\"z\":.5,\"t\":1}",
                    ",\"z\":--1,\"t\":1}", ",\"z\":1-,\"t\":1}"
            }) {
                byte[] bad = utf8(pfx + badTail);
                assertNull(kernel.parse(bad, 0, bad.length, 10_000),
                        "Must reject pad=" + pad + " tail=" + badTail);
                assertThrows(IllegalArgumentException.class, () -> JqValues.parseDocumentStrict(bad, TU));
            }
        }
    }

    @Test
    void blockBoundaryResiduesAndTransitionsMatchScalar() {
        // String KV runs at every offset 0..2*STEP+4
        for (int pad = 0; pad <= 2 * STEP + 4; pad++) {
            StringBuilder sb = new StringBuilder("{\"pad\":\"").append("p".repeat(pad)).append('"');
            for (int i = 0; i < 40; i++) {
                sb.append(",\"k").append(i).append("\":\"v").append(i).append('"');
            }
            sb.append('}');
            byte[] b = utf8(sb.toString());
            assertNotNull(kernel.parse(b, 0, b.length, 10_000), "Kernel must engage for pad=" + pad);
            assertParityWithToggle(b);
        }

        // Long string spanning multiple blocks + empty strings + transitions to numbers/arrays/nested objects
        for (int len = STEP - 4; len <= 3 * STEP + 4; len += 9) {
            StringBuilder sb = new StringBuilder(padCompactKv("{\"a\":\"1\""));
            sb.setLength(sb.length() - 1); // strip '}'
            sb.append(",\"long\":\"").append("x".repeat(len)).append('"')
              .append(",\"empty\":\"\"")
              .append(",\"num\":-12.5e3")
              .append(",\"nested\":{\"n1\":\"m1\",\"n2\":\"m2\"}")
              .append(",\"arr\":[\"a\",1,true,null]")
              .append(",\"tail\":\"done\"}");
            byte[] b = utf8(sb.toString());
            assertNotNull(kernel.parse(b, 0, b.length, 10_000), "Kernel must engage for len=" + len);
            assertParityWithToggle(b);
        }
    }

    @Test
    void malformedAndSpecialInputsDeclineNeverAcceptWrongly() {
        String prefix = padCompactKv("{\"a\":\"1\"");
        String body = prefix.substring(0, prefix.length() - 1);
        String[] invalid = {
                body + ",\"bad\":01}",
                body + ",\"bad\":1.}",
                body + ",\"bad\":}",
                body + ",\"bad\":\"unterminated}",
                body + ",\"bad\":\"a\" \"c\":\"d\"}",
                body + ",}",
                body + "} trailing"
        };
        for (String doc : invalid) {
            byte[] b = utf8(doc);
            assertNull(kernel.parse(b, 0, b.length, 10_000), "Must reject/decline invalid: " + doc);
            assertThrows(IllegalArgumentException.class, () -> JqValues.parseDocumentStrict(b, TU));
        }

        // Invalid UTF-8 after compact head must be rejected by kernel and strict parse
        byte[] valid = utf8(prefix);
        byte[] badUtf8 = valid.clone();
        badUtf8[badUtf8.length - 3] = (byte) 0xFF;
        assertNull(kernel.parse(badUtf8, 0, badUtf8.length, 10_000));
        assertThrows(IllegalArgumentException.class, () -> JqValues.parseDocumentStrict(badUtf8, TU));

        // Escapes or non-ASCII after compact head decline cleanly and still parse identically via scalar
        byte[] lateEsc = utf8(body + ",\"esc\":\"a\\nb\"}");
        assertNull(kernel.parse(lateEsc, 0, lateEsc.length, 10_000));
        assertParityWithToggle(lateEsc);

        byte[] lateUtf8 = utf8(body + ",\"uni\":\"café\"}");
        assertNull(kernel.parse(lateUtf8, 0, lateUtf8.length, 10_000));
        assertParityWithToggle(lateUtf8);

        // NulPolicy.REJECT still rejects raw NUL inside a compact string
        byte[] withNul = utf8(body + ",\"z\":\"a\u0000b\"}");
        ParseOptions nulRej = TU.withNulPolicy(ParseOptions.NulPolicy.REJECT);
        assertThrows(IllegalArgumentException.class, () -> JqValues.parseDocumentStrict(withNul, nulRej));

        // Strict REJECT (default) must reject duplicates across flat, wide, and nested objects
        // with the exact same error message as scalar
        ParseOptions def = ParseOptions.defaults();
        String[] dupDocs = {
                body + ",\"a\":\"dup\"}",
                body + ",\"sub\":{\"x\":\"1\",\"x\":\"2\"}}",
                "[" + body + "}," + body + ",\"p0\":\"dup\"}]"
        };
        for (String doc : dupDocs) {
            byte[] b = utf8(doc);
            IllegalArgumentException vecEx = assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseDocumentStrict(b, def));
            IllegalArgumentException scalarEx = assertThrows(IllegalArgumentException.class,
                    () -> withVectorDisabled(() -> JqValues.parseDocumentStrict(b, def)));
            assertEquals(scalarEx.getMessage(), vecEx.getMessage(), "Duplicate error mismatch: " + doc);
        }
    }

    @Test
    void randomizedDifferentialFuzz() {
        Random rng = new Random(0x7A9E3);
        String[] vals = {
                "\"v\"", "\"longer_string_value\"", "\"\"", "1", "42", "-3.5", "true", "false", "null",
                "{}", "[]", "[\"a\",\"b\"]", "{\"n\":\"m\"}"
        };
        for (int round = 0; round < 1_000; round++) {
            // Start with 4+ blocks of compact string KV pairs so compactStringHead engages
            StringBuilder sb = new StringBuilder("{\"h0\":\"v0\"");
            int headPairs = 20 + rng.nextInt(10);
            for (int i = 1; i < headPairs; i++) {
                sb.append(",\"k").append(i).append("\":\"val").append(i).append('"');
            }
            int extra = rng.nextInt(15);
            for (int i = 0; i < extra; i++) {
                sb.append(",\"e").append(i).append("\":").append(vals[rng.nextInt(vals.length)]);
            }
            sb.append('}');
            byte[] b = utf8(sb.toString());
            assertNotNull(kernel.parse(b, 0, b.length, 10_000), "round=" + round);
            assertParityWithToggle(b);
        }
    }

    @Test
    void benchmarkFixturesRouteAndParity() throws Exception {
        Path bd = Path.of("../jjq-benchmark/src/main/resources/benchmark-data");
        Path prod = bd.resolve("production-upload-14mb.json");
        if (Files.exists(prod)) {
            byte[] bytes = Files.readAllBytes(prod);
            // Route pin: kernel MUST engage on production-upload-14mb.json
            JsonTapeParseKernel.Result r = kernel.parse(bytes, 0, bytes.length, 10_000);
            assertNotNull(r, "VectorTapeParseKernel must engage on production-upload-14mb.json");

            JqDocument vecDoc = JqValues.parseDocumentStrict(bytes, TU);
            JqDocument scalarDoc = withVectorDisabled(() -> JqValues.parseDocumentStrict(bytes, TU));
            assertEquals(scalarDoc.nodeCount(), vecDoc.nodeCount());
            assertEquals(scalarDoc.toJqValue(), vecDoc.toJqValue());

            JqProgram q = JqProgram.compile("[.autobench_workload.data[0].pcp_time_series[] | .[\"mem.util.used\"]]");
            JqValue vecRes = q.apply(vecDoc);
            JqValue scalarRes = q.apply(scalarDoc);
            assertEquals(scalarRes, vecRes);
        }
        Path strings = bd.resolve("strings-1mb.json");
        if (Files.exists(strings)) {
            byte[] bytes = Files.readAllBytes(strings);
            assertNotNull(kernel.parse(bytes, 0, bytes.length, 10_000), "Must engage on strings-1mb.json");
            assertParityWithToggle(bytes);
        }
        Path numbers = bd.resolve("numbers-1mb.json");
        if (Files.exists(numbers)) {
            byte[] bytes = Files.readAllBytes(numbers);
            assertNotNull(kernel.parse(bytes, 0, bytes.length, 10_000), "Must engage on numbers-1mb.json");
            assertParityWithToggle(bytes);
        }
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
