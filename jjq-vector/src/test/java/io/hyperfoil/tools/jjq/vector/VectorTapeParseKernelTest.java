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
            // Small-object array (openCount >= 3 in first 256 B) declines to scalar TapeParser
            assertNull(kernel.parse(bytes, 0, bytes.length, 10_000),
                    "Small-object strings-1mb.json should decline to scalar TapeParser");
            assertParityWithToggle(bytes);
        }
        Path numbers = bd.resolve("numbers-1mb.json");
        if (Files.exists(numbers)) {
            byte[] bytes = Files.readAllBytes(numbers);
            assertNull(kernel.parse(bytes, 0, bytes.length, 10_000),
                    "Small-object numbers-1mb.json should decline to scalar TapeParser");
            assertParityWithToggle(bytes);
        }
    }

    @Test
    void tapeUniqueVerifierNonFlatPathsAndExemptCache() {
        ParseOptions reject = ParseOptions.defaults();
        String head = padCompactKv("{\"h0\":\"v0\"");
        String prefix = head.substring(0, head.length() - 1); // without closing '}'

        // 1. count == 1 and count == 2 non-flat objects (unique + duplicate in parent & child)
        byte[] c12Ok = utf8(prefix
                + ",\"c1\":{\"only\":{\"a\":1,\"b\":2}}"
                + ",\"c2\":{\"first\":[1,{\"x\":1,\"y\":2}],\"second\":{\"p\":1,\"q\":2}}}");
        assertNotNull(kernel.parse(c12Ok, 0, c12Ok.length, 10_000));
        assertParityWithToggle(c12Ok);

        String[] c12Dups = {
                prefix + ",\"c1\":{\"only\":{\"a\":1,\"a\":2}}}",
                prefix + ",\"c2\":{\"k\":[1,2],\"k\":[3,4]}}",
                prefix + ",\"c2\":{\"a\":{\"d\":1,\"d\":2},\"b\":[1]}}",
                prefix + ",\"c2\":{\"a\":[1],\"b\":{\"d\":1,\"d\":2}}}"
        };
        for (String doc : c12Dups) {
            assertExactDuplicateErrorParity(utf8(doc), reject);
        }

        // 2. Linear non-flat (3 <= count <= 32): repeated exempt shapes (single child, multi-child,
        //    empty containers), valid mid-object divergence, duplicate after exempt prefix,
        //    and duplicate inside a nested child while parent matches exempt shape.
        String recA = "{\"id\":1,\"name\":\"alpha\",\"emptyObj\":{},\"tags\":[\"a\",\"b\"],"
                + "\"meta\":{\"k1\":1,\"k2\":2},\"emptyArr\":[],\"flag\":true,\"score\":9.5}";
        String recB = "{\"id\":2,\"name\":\"beta\",\"emptyObj\":{},\"tags\":[\"c\"],"
                + "\"meta\":{\"k1\":3,\"k2\":4},\"emptyArr\":[],\"flag\":false,\"score\":8.5}";
        String recDiv = "{\"id\":3,\"name\":\"gamma\",\"emptyObj\":{},\"tags\":[\"d\"],"
                + "\"alt_meta\":{\"k1\":5,\"k2\":6},\"emptyArr\":[],\"flag\":true,\"score\":7.5}";
        String recDivDupPrefix = "{\"id\":4,\"name\":\"delta\",\"emptyObj\":{},\"tags\":[\"e\"],"
                + "\"name\":{\"k1\":7},\"emptyArr\":[],\"flag\":true,\"score\":6.5}";
        String recChildDup = "{\"id\":5,\"name\":\"eps\",\"emptyObj\":{},\"tags\":[\"f\"],"
                + "\"meta\":{\"k1\":1,\"k1\":2},\"emptyArr\":[],\"flag\":true,\"score\":5.5}";

        byte[] linearOk = utf8(prefix + ",\"rows\":[" + recA + "," + recB + "," + recB
                + "," + recDiv + "," + recDiv + "]}");
        assertNotNull(kernel.parse(linearOk, 0, linearOk.length, 10_000));
        assertParityWithToggle(linearOk);

        // Single-child non-flat repeated array (hits firstChild == lastChild fast path)
        String singleChildRec = "{\"id\":1,\"k2\":\"v2\",\"k3\":\"v3\",\"child\":{\"a\":1,\"b\":2},\"k5\":5}";
        String singleChildDup = "{\"id\":1,\"k2\":\"v2\",\"k3\":\"v3\",\"child\":{\"a\":1,\"a\":2},\"k5\":5}";
        byte[] scOk = utf8(prefix + ",\"sc\":[" + singleChildRec + "," + singleChildRec + "," + singleChildRec + "]}");
        assertNotNull(kernel.parse(scOk, 0, scOk.length, 10_000));
        assertParityWithToggle(scOk);
        assertExactDuplicateErrorParity(utf8(prefix + ",\"sc\":[" + singleChildRec + "," + singleChildDup + "]}"), reject);

        // Diverging linear non-flat whose diverging key duplicates a key from the matched exempt prefix
        assertExactDuplicateErrorParity(utf8(prefix + ",\"rows\":[" + recA + "," + recDivDupPrefix + "]}"), reject);
        // Exempt-matching linear non-flat whose child container has a duplicate key
        assertExactDuplicateErrorParity(utf8(prefix + ",\"rows\":[" + recA + "," + recChildDup + "]}"), reject);

        // 3. Wide non-flat (count > 32): repeated exempt shapes, mixed key lengths (<8, 9..16, >16),
        //    divergence + duplicate of exempt prefix, child duplicate, and outlier-then-small slot clearing.
        String wide40 = buildWideNonFlatObject(40, -1, null, false);
        String wide40Div = buildWideNonFlatObject(40, 20, "diverged_key_20", false);
        String wide40DivDupShort = buildWideNonFlatObject(40, 20, "k006", false); // duplicates key 6 (4 B) in prefix
        String wide40DivDupLong = buildWideNonFlatObject(40, 20, "prefix_005_middle_tail_key", false); // duplicates key 5 (26 B) in prefix
        String wide40ChildDup = buildWideNonFlatObject(40, -1, null, true);
        String wide200 = buildWideNonFlatObject(200, -1, null, false);

        byte[] wideOk = utf8(prefix + ",\"big\":" + wide200 + ",\"wideRows\":["
                + wide40 + "," + wide40 + "," + wide40Div + "," + wide40Div + "]}");
        assertNotNull(kernel.parse(wideOk, 0, wideOk.length, 10_000));
        assertParityWithToggle(wideOk);

        assertExactDuplicateErrorParity(utf8(prefix + ",\"wideRows\":[" + wide40 + "," + wide40DivDupShort + "]}"), reject);
        assertExactDuplicateErrorParity(utf8(prefix + ",\"wideRows\":[" + wide40 + "," + wide40DivDupLong + "]}"), reject);
        assertExactDuplicateErrorParity(utf8(prefix + ",\"wideRows\":[" + wide40 + "," + wide40ChildDup + "]}"), reject);

        // 4. Deep nesting (depth >= 32) exercising non-flat linear & wide objects beyond depth cache limit
        StringBuilder deepOk = new StringBuilder(prefix).append(",\"deep\":");
        for (int d = 0; d < 36; d++) deepOk.append("{\"d\":");
        deepOk.append("{\"a\":1,\"b\":[1,2],\"c\":{\"x\":1,\"y\":2},\"wide\":").append(wide40).append('}');
        for (int d = 0; d < 36; d++) deepOk.append('}');
        deepOk.append('}');
        byte[] deepBytes = utf8(deepOk.toString());
        assertNotNull(kernel.parse(deepBytes, 0, deepBytes.length, 10_000));
        assertParityWithToggle(deepBytes);

        StringBuilder deepDup = new StringBuilder(prefix).append(",\"deep\":");
        for (int d = 0; d < 36; d++) deepDup.append("{\"d\":");
        deepDup.append("{\"a\":1,\"b\":[1,2],\"c\":{\"x\":1,\"y\":2},\"a\":9}");
        for (int d = 0; d < 36; d++) deepDup.append('}');
        deepDup.append('}');
        assertExactDuplicateErrorParity(utf8(deepDup.toString()), reject);
    }

    private static String buildWideNonFlatObject(int count, int replaceIdx, String replaceKey, boolean childDup) {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append(',');
            String key;
            if (i == replaceIdx) {
                key = replaceKey;
            } else if (i % 3 == 0) {
                key = String.format("k%03d", i);                         // 4 B (< 8)
            } else if (i % 3 == 1) {
                key = String.format("medium_key_%03d", i);               // 14 B (9..16)
            } else {
                key = String.format("prefix_%03d_middle_tail_key", i);   // 26 B (> 16)
            }
            sb.append('"').append(key).append("\":");
            if (i == 10) {
                sb.append("[1,2,3]");
            } else if (i == 30) {
                sb.append(childDup ? "{\"c\":1,\"c\":2}" : "{\"c\":1,\"d\":2}");
            } else {
                sb.append(i);
            }
        }
        sb.append('}');
        return sb.toString();
    }

    private void assertExactDuplicateErrorParity(byte[] bytes, ParseOptions reject) {
        assertNotNull(kernel.parse(bytes, 0, bytes.length, 10_000),
                "Kernel must engage so TapeUniqueVerifier runs");
        IllegalArgumentException vecEx = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseDocumentStrict(bytes, reject));
        IllegalArgumentException scalarEx = assertThrows(IllegalArgumentException.class,
                () -> withVectorDisabled(() -> JqValues.parseDocumentStrict(bytes, reject)));
        assertEquals(scalarEx.getMessage(), vecEx.getMessage());
    }

    @Test
    void numericLimitsDeclineKernelAndMatchScalar() {
        String pad = "{\"pad\":\"" + "x".repeat(4 * STEP) + "\"";
        String[] bad = {
                pad + ",\"exp\":1e100000000}",
                pad + ",\"neg\":1e-100000000}",
                pad + ",\"long\":" + "1".repeat(1_001) + "}"
        };
        for (String doc : bad) {
            byte[] b = utf8(doc);
            assertThrows(IllegalArgumentException.class, () -> JqValues.parseDocumentStrict(b, TU));
            assertThrows(IllegalArgumentException.class,
                    () -> withVectorDisabled(() -> JqValues.parseDocumentStrict(b, TU)));
            assertNull(kernel.parse(b, 0, b.length, 10_000));
        }
        byte[] ok = utf8(pad + ",\"v\":123456789012345}");
        assertNotNull(JqValues.parseDocumentStrict(ok,
                TU.withMaxNumberLength(10_000)));
        ParseOptions tinyLen = TU.withMaxNumberLength(10);
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseDocumentStrict(ok, tinyLen));
        ParseOptions tinyScale = TU.withMaxNumberScale(5);
        byte[] scaleBad = utf8(pad + ",\"v\":1e6}");
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseDocumentStrict(scaleBad, tinyScale));
        assertThrows(IllegalArgumentException.class,
                () -> withVectorDisabled(() -> JqValues.parseDocumentStrict(scaleBad, tinyScale)));
    }

    @Test
    void compactFastPathAndDirtyNumberParityWithScalar() {
        // Pure compact string+numeric object engaging VectorTapeParseKernel
        StringBuilder pure = new StringBuilder("{\"k0\":0");
        for (int i = 1; i < 60; i++) {
            pure.append(",\"k").append(i).append("\":").append(i).append(".25");
        }
        pure.append('}');
        byte[] pureBytes = utf8(pure.toString());
        JsonTapeParseKernel.Result pureRes = kernel.parse(pureBytes, 0, pureBytes.length, 10_000);
        assertNotNull(pureRes, "Vector kernel must engage on pure compact numeric KV");
        assertTrue(pureRes.compactLayout());
        assertEquals(0, pureRes.dirtyCount());
        assertEquals(pureBytes.length, pureRes.valueEnd());

        JqDocument vecPure = JqValues.parseDocument(pureBytes);
        JqValues.SerializedBytes sb = JqValues.serializeToByteOutput(vecPure.toLazyJqValue());
        assertSame(pureBytes, sb.data(), "Vector-parsed pure compact root must zero-copy");
        assertEquals(pureBytes.length, sb.length());
        assertParityWithToggle(pureBytes);

        // Compact numeric KV containing non-canonical decimals (3.0, 10000000.5, 11593532.088347)
        // inside the SIMD numeric KV-run emitter — must mark dirty and match eager byte-for-byte
        StringBuilder dirty = new StringBuilder("{\"k0\":1");
        for (int i = 1; i < 40; i++) {
            dirty.append(",\"k").append(i).append("\":");
            if (i == 10) dirty.append("3.0");
            else if (i == 20) dirty.append("10000000.5");
            else if (i == 30) dirty.append("11593532.088347");
            else dirty.append(i).append(".5");
        }
        dirty.append('}');
        byte[] dirtyBytes = utf8(dirty.toString());
        JsonTapeParseKernel.Result dirtyRes = kernel.parse(dirtyBytes, 0, dirtyBytes.length, 10_000);
        assertNotNull(dirtyRes, "Vector kernel must engage on numeric KV with non-canonical decimals");
        assertTrue(dirtyRes.compactLayout());
        assertEquals(3, dirtyRes.dirtyCount());
        assertArrayEquals(JqValues.serializeToBytes(JqValues.parse(dirtyBytes)),
                JqValues.parseDocument(dirtyBytes).toJsonBytes());
        assertParityWithToggle(dirtyBytes);

        // Late internal whitespace after compact head must disable compactLayout
        StringBuilder lateWs = new StringBuilder(padCompactKv("{\"k0\":\"v0\""));
        lateWs.setLength(lateWs.length() - 1);
        lateWs.append(", \"tail\": 1}");
        byte[] lateWsBytes = utf8(lateWs.toString());
        JsonTapeParseKernel.Result lateWsRes = kernel.parse(lateWsBytes, 0, lateWsBytes.length, 10_000);
        assertNotNull(lateWsRes);
        assertFalse(lateWsRes.compactLayout());
        assertParityWithToggle(lateWsBytes);

        // Raw control byte inside string must decline vector kernel to scalar
        byte[] ctrl = utf8(padCompactKv("{\"k0\":\"v0\""));
        ctrl[ctrl.length - 3] = '\n';
        assertNull(kernel.parse(ctrl, 0, ctrl.length, 10_000));
    }

    @Test
    void multiDotNumberSplitAcrossBlockBoundariesRejected() {
        for (int pad = 0; pad <= 2 * STEP + 4; pad++) {
            String p = "p".repeat(pad);
            String bad = "{\"k0\":\"v0\",\"k1\":\"v1\",\"pad\":\"" + p
                    + "\",\"a\":1,\"b\":1.2.3,\"c\":4,\"d\":5,\"e\":6,\"f\":7}";
            byte[] bytes = utf8(bad);
            assertNull(kernel.parse(bytes, 0, bytes.length, 10_000),
                    "vector tape kernel accepted multi-dot number at pad=" + pad);
            assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class,
                    () -> JqValues.parseDocumentStrict(bytes),
                    "parseDocumentStrict accepted multi-dot number at pad=" + pad);
        }
    }

    @Test
    void nulPolicyRejectWorksWithoutUpfrontScanWhenVectorKernelActive() {
        ParseOptions rejectNul = ParseOptions.defaults().withNulPolicy(ParseOptions.NulPolicy.REJECT);
        byte[] clean = utf8("{\"a\":\"hello\",\"b\":123.45,\"c\":1e2,\"d\":\"world_padding_for_vector_kernel\"}");
        assertEquals(JqValues.parseStrict(clean, rejectNul),
                JqValues.parseDocumentStrict(clean, rejectNul).toJqValue());

        byte[] withNul = utf8("{\"a\":\"hel\u0000lo\",\"b\":123,\"c\":\"world_padding_for_vector_kernel\"}");
        assertNull(kernel.parse(withNul, 0, withNul.length, 10_000));
        assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class,
                () -> JqValues.parseDocumentStrict(withNul, rejectNul));
    }

    @Test
    void enforcesMaxStringLengthAndMaxKeyLengthAcrossSimdAndScalarPaths() {
        // >= 256 bytes so compactHead (4 * STEP) engages SIMD KV-run emitters
        String padPairs = ",\"p0\":\"v0\",\"p1\":\"v1\",\"p2\":\"v2\",\"p3\":\"v3\""
                + ",\"p4\":\"v4\",\"p5\":\"v5\",\"p6\":\"v6\",\"p7\":\"v7\""
                + ",\"p8\":\"v8\",\"p9\":\"v9\",\"pa\":\"va\",\"pb\":\"vb\""
                + ",\"pc\":\"vc\",\"pd\":\"vd\",\"pe\":\"ve\",\"pf\":\"vf\""
                + ",\"q0\":\"v0\",\"q1\":\"v1\",\"q2\":\"v2\",\"q3\":\"v3\""
                + ",\"q4\":\"v4\",\"q5\":\"v5\",\"q6\":\"v6\",\"q7\":\"v7\""
                + ",\"q8\":\"v8\",\"q9\":\"v9\",\"qa\":\"va\",\"qb\":\"vb\"";
        byte[] strOk = utf8("{\"a\":\"1\",\"b\":\"" + "v".repeat(120) + "\"" + padPairs + "}");
        byte[] strBad = utf8("{\"a\":\"1\",\"b\":\"" + "v".repeat(121) + "\"" + padPairs + "}");
        assertNotNull(kernel.parse(strOk, 0, strOk.length, 1000, -1, -1, 120, 100));
        assertNull(kernel.parse(strBad, 0, strBad.length, 1000, -1, -1, 120, 100));
        assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class,
                () -> JqValues.parseDocumentStrict(strBad, ParseOptions.defaults().withMaxStringLength(120)));

        // Cross-block object key in string-only SIMD KV run
        byte[] keyOk = utf8("{\"a\":\"1\",\"" + "k".repeat(90) + "\":\"v\"" + padPairs + "}");
        byte[] keyBad = utf8("{\"a\":\"1\",\"" + "k".repeat(91) + "\":\"v\"" + padPairs + "}");
        assertNotNull(kernel.parse(keyOk, 0, keyOk.length, 1000, -1, -1, 200, 90));
        assertNull(kernel.parse(keyBad, 0, keyBad.length, 1000, -1, -1, 200, 90));
        assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class,
                () -> JqValues.parseDocumentStrict(keyBad, ParseOptions.defaults().withMaxKeyLength(90)));

        // Mixed numeric/string SIMD KV run (both clean-close '}' and mid-object ',')
        byte[] numStrOk = utf8("{\"n\":1,\"m\":2,\"k0\":3,\"k1\":4,\"s\":\"" + "x".repeat(120) + "\"" + padPairs + "}");
        byte[] numStrBad = utf8("{\"n\":1,\"m\":2,\"k0\":3,\"k1\":4,\"s\":\"" + "x".repeat(121) + "\"" + padPairs + "}");
        assertNotNull(kernel.parse(numStrOk, 0, numStrOk.length, 1000, -1, -1, 120, 100));
        assertNull(kernel.parse(numStrBad, 0, numStrBad.length, 1000, -1, -1, 120, 100));
        assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class,
                () -> JqValues.parseDocumentStrict(numStrBad, ParseOptions.defaults().withMaxStringLength(120)));

        // Sub-block limits (< STEP)
        byte[] smallOk = utf8("{\"ab\":\"12\",\"cd\":\"34\",\"fg\":\"56\"" + padPairs + "}");
        byte[] smallBadKey = utf8("{\"ab\":\"12\",\"cde\":\"34\",\"fg\":\"56\"" + padPairs + "}");
        assertNotNull(kernel.parse(smallOk, 0, smallOk.length, 1000, -1, -1, 10, 2));
        assertNull(kernel.parse(smallBadKey, 0, smallBadKey.length, 1000, -1, -1, 10, 2));
        assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class,
                () -> JqValues.parseDocumentStrict(smallBadKey, ParseOptions.defaults().withMaxKeyLength(2)));
    }

    @Test
    void tagNumberCanonMatchesScalarAcrossSimdAndGeneralPaths() {
        // Exercise both the SIMD numeric KV run and general scanStrictNumber (exponent & trailing whitespace)
        StringBuilder sb = new StringBuilder("{\"a\":1,\"b\":42,\"c\":0.5,\"d\":3.0,\"e\":10000000.5");
        for (int i = 0; i < 40; i++) {
            sb.append(",\"n").append(i).append("\":").append(i * 10);
        }
        sb.append(",\"exp\":1e5,\"big\":1000000000000000000000,\"arr\":[1,2.5,3.0,1e2]}");
        byte[] bytes = utf8(sb.toString());

        JsonTapeParseKernel.Result res = kernel.parse(bytes, 0, bytes.length, 10_000);
        assertNotNull(res, "Vector kernel must engage on compact numeric payload");
        assertTrue(res.compactLayout());
        assertEquals(6, res.dirtyCount(), "expected 6 non-canonical numbers (3.0, 10000000.5, 1e5, 10^21, 3.0, 1e2)");

        // Verify exact TAG_NUMBER_CANON (5) vs TAG_NUMBER (6) in tape words
        long[] tape = res.tape();
        assertEquals(5, (int) (tape[2] >>> 60), "a=1 should be TAG_NUMBER_CANON");
        assertEquals(5, (int) (tape[4] >>> 60), "b=42 should be TAG_NUMBER_CANON");
        assertEquals(5, (int) (tape[6] >>> 60), "c=0.5 should be TAG_NUMBER_CANON");
        assertEquals(6, (int) (tape[8] >>> 60), "d=3.0 should be TAG_NUMBER");
        assertEquals(6, (int) (tape[10] >>> 60), "e=10000000.5 should be TAG_NUMBER");

        // Also test non-compact tail (late whitespace forces appendTapeObjectToBytes walk on serialize)
        StringBuilder nonCompact = new StringBuilder(sb.substring(0, sb.length() - 1));
        nonCompact.append(", \"tailInt\": 77, \"tailNonCanon\": 2.0}");
        byte[] nonCompactBytes = utf8(nonCompact.toString());
        JsonTapeParseKernel.Result ncRes = kernel.parse(nonCompactBytes, 0, nonCompactBytes.length, 10_000);
        assertNotNull(ncRes);
        assertFalse(ncRes.compactLayout());
        assertArrayEquals(JqValues.serializeToBytes(JqValues.parse(nonCompactBytes)),
                JqValues.parseDocument(nonCompactBytes).toJsonBytes());
        assertParityWithToggle(bytes);
        assertParityWithToggle(nonCompactBytes);
    }

    @Test
    void hasMultiKeyObjectAndSimdExemptComparatorsParity() {
        final String simdPad = "p".repeat(SimdStructuralTapeParser.MIN_BYTES);

        // 1) hasMultiKeyObject == false on sparse pure scalar arrays (>= MIN_BYTES), compact 1-key object,
        //    and pretty-printed 0-key / 1-key objects
        StringBuilder flatArr = new StringBuilder("[");
        for (int i = 0; i < 120; i++) {
            if (i > 0) flatArr.append(',');
            flatArr.append("\"scalar_item_payload_").append(i).append('"');
        }
        flatArr.append(']');
        byte[] flatArrBytes = utf8(flatArr.toString());
        JsonTapeParseKernel.Result flatArrRes = kernel.parse(flatArrBytes, 0, flatArrBytes.length, 1000);
        assertNotNull(flatArrRes);
        assertFalse(flatArrRes.hasMultiKeyObject(), "pure scalar array has no multi-key object");
        assertEquals(JqValues.parseStrict(flatArrBytes), JqValues.parseDocumentStrict(flatArrBytes).toJqValue());

        // Compact 1-key object routed via VectorTapeParseKernel.Builder (ROUTE_COMPACT_KV)
        byte[] compactOneKey = utf8("{\"only\":\"" + "x".repeat(400) + "\"}");
        assertEquals(VectorTapeParseKernel.ROUTE_COMPACT_KV,
                VectorTapeParseKernel.probeHead(compactOneKey, 0, compactOneKey.length));
        JsonTapeParseKernel.Result compactOneKeyRes = kernel.parse(compactOneKey, 0, compactOneKey.length, 1000);
        assertNotNull(compactOneKeyRes);
        assertFalse(compactOneKeyRes.hasMultiKeyObject(), "compact 1-key object must set hasMultiKeyObject=false");
        assertEquals(JqValues.parseStrict(compactOneKey), JqValues.parseDocumentStrict(compactOneKey).toJqValue());

        StringBuilder oneKeyArr = new StringBuilder("[\n  {\"pad\": \"").append(simdPad).append("\"}");
        for (int i = 0; i < 40; i++) {
            oneKeyArr.append(",\n  ").append(i % 2 == 0 ? "{}" : "{\"only\": {\"inner\": " + i + "}}");
        }
        oneKeyArr.append("\n]");
        byte[] oneKeyBytes = utf8(oneKeyArr.toString());
        JsonTapeParseKernel.Result oneKeyRes = kernel.parse(oneKeyBytes, 0, oneKeyBytes.length, 1000);
        assertNotNull(oneKeyRes);
        assertFalse(oneKeyRes.hasMultiKeyObject(), "0-key and 1-key objects only must set hasMultiKeyObject=false");
        assertEquals(JqValues.parseStrict(oneKeyBytes), JqValues.parseDocumentStrict(oneKeyBytes).toJqValue());

        // Appending one 2-key object must flip hasMultiKeyObject to true and catch duplicates
        byte[] twoKeyDup = utf8(oneKeyArr.substring(0, oneKeyArr.length() - 2) + ",\n  {\"d\": 1, \"d\": 2}\n]");
        JsonTapeParseKernel.Result twoKeyRes = kernel.parse(twoKeyDup, 0, twoKeyDup.length, 1000);
        assertNotNull(twoKeyRes);
        assertTrue(twoKeyRes.hasMultiKeyObject(), "2-key object must set hasMultiKeyObject=true");
        assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class,
                () -> JqValues.parseDocumentStrict(twoKeyDup));

        // 2) matchFlatExempt512 vs matchFlatExempt256 vs scalar fallback across boundary key lengths
        //    (0, 1, 7, 8, 9, 15, 16, 24, 31, 32, 33, 63, 64, 65, 96), odd & even counts, and near-EOF
        int[] lens = {0, 1, 7, 8, 9, 15, 16, 24, 31, 32, 33, 63, 64, 65, 96};
        JsonTapeParseKernel scalarKernel = new JsonTapeParseKernel() {
            @Override public boolean isEnabled() { return false; }
            @Override public Result parse(byte[] b, int s, int e, int m) { return null; }
        };
        for (int count : new int[] {3, 7, 8, 9, 15, 16, 33, 36}) {
            StringBuilder obj = new StringBuilder("{");
            for (int k = 0; k < count; k++) {
                if (k > 0) obj.append(',');
                int len = lens[k % lens.length];
                String key = len == 0 ? "" : ("k" + k + "_" + "x".repeat(len)).substring(0, len);
                if (k > 0 && len == 0) {
                    // Only key 0 can be empty so all keys in the object stay unique
                    key = "u" + k;
                } else if (len == 1) {
                    key = String.valueOf((char) ('a' + (k % 26)));
                }
                obj.append('"').append(key).append("\":").append(k);
            }
            obj.append('}');
            String single = obj.toString();
            // Repeat 4 times inside a padded wrapper so last object sits near EOF (within last 64 bytes)
            byte[] valid = utf8("{\n  \"pad\": \"" + simdPad + "\",\n  \"items\": ["
                    + single + "," + single + "," + single + "," + single + "]}");
            JsonTapeParseKernel.Result res = kernel.parse(valid, 0, valid.length, 1000);
            assertNotNull(res, "kernel should accept repeated flat objects count=" + count);
            assertTrue(res.hasMultiKeyObject());
            assertEquals(JqValues.parseStrict(valid), JqValues.parseDocumentStrict(valid).toJqValue());

            long[] tape = res.tape();
            // Root tape[0]=obj, tape[1]="pad", tape[2]=val, tape[3]="items", tape[4]=arr, tape[5]=obj0
            int obj0 = 5;
            int obj3 = obj0;
            for (int r = 0; r < 3; r++) obj3 = (int) (tape[obj3] & ((1L << 30) - 1));
            int prevBase = obj0 + 1;
            int curBase = obj3 + 1;
            assertTrue(VectorTapeParseKernel.matchFlatExempt512(tape, valid, valid.length, prevBase, curBase, count),
                    "matchFlatExempt512 match failed count=" + count);
            assertTrue(VectorTapeParseKernel.matchFlatExempt256(tape, valid, valid.length, prevBase, curBase, count),
                    "matchFlatExempt256 match failed count=" + count);
            assertTrue(scalarKernel.matchFlatExempt(tape, valid, valid.length, prevBase, curBase, count),
                    "scalar matchFlatExempt match failed count=" + count);

            // Mutate the last byte of the last key in obj3 -> all three comparators must return false
            int lastKeyIdx = curBase + ((count - 1) << 1);
            long lastKw = tape[lastKeyIdx];
            int s2 = (int) (lastKw >>> 29) & 0x7FFF_FFFF;
            int l2 = (int) lastKw & ((1 << 29) - 1);
            byte[] mutated = valid.clone();
            mutated[s2 + l2 - 1] ^= 1;
            assertFalse(VectorTapeParseKernel.matchFlatExempt512(tape, mutated, mutated.length, prevBase, curBase, count),
                    "matchFlatExempt512 missed last-byte diff count=" + count);
            assertFalse(VectorTapeParseKernel.matchFlatExempt256(tape, mutated, mutated.length, prevBase, curBase, count),
                    "matchFlatExempt256 missed last-byte diff count=" + count);
            assertFalse(scalarKernel.matchFlatExempt(tape, mutated, mutated.length, prevBase, curBase, count),
                    "scalar matchFlatExempt missed last-byte diff count=" + count);
        }

        // 3) matchNonFlatExempt512 vs matchNonFlatExempt256 vs scalar fallback (full match + mismatch)
        String nfObj = "{\"m\":{\"k\":1},\"a\":[1,2],\"len16_0123456789\":3,\"len33_012345678901234567890123456\":4,"
                + "\"len64_" + "z".repeat(58) + "\":5,\"len70_" + "q".repeat(64) + "\":6,\"tail\":{\"x\":7}}";
        String nfDiv = "{\"m\":{\"k\":1},\"a\":[1,2],\"len16_0123456789\":3,\"len33_012345678901234567890123457\":4,"
                + "\"len64_" + "z".repeat(58) + "\":5,\"len70_" + "q".repeat(64) + "\":6,\"tail\":{\"x\":7}}";
        byte[] nfBytes = utf8("{\n  \"pad\": \"" + simdPad + "\",\n  \"items\": [" + nfObj + "," + nfObj + "," + nfDiv + "]}");
        JsonTapeParseKernel.Result nfRes = kernel.parse(nfBytes, 0, nfBytes.length, 1000);
        assertNotNull(nfRes);
        long[] nfTape = nfRes.tape();
        int nObj0 = 5;
        int nObj1 = (int) (nfTape[nObj0] & ((1L << 30) - 1));
        int nObj2 = (int) (nfTape[nObj1] & ((1L << 30) - 1));
        int nObj1End = nObj2;
        int nObj2End = (int) (nfTape[nObj2] & ((1L << 30) - 1));
        int nfCount = 7;
        int[] prevKeys = new int[nfCount];
        int walk = nObj0 + 1;
        for (int k = 0; k < nfCount; k++) {
            prevKeys[k] = walk;
            long vw = nfTape[walk + 1];
            int vTag = (int) (vw >>> 60);
            walk = vTag >= 8 ? (int) (vw & ((1L << 30) - 1)) : walk + 2;
        }
        long r512Hit = VectorTapeParseKernel.matchNonFlatExempt512(nfTape, nfBytes, nfBytes.length, prevKeys, nObj1, nObj1End, nfCount);
        long r256Hit = VectorTapeParseKernel.matchNonFlatExempt256(nfTape, nfBytes, nfBytes.length, prevKeys, nObj1, nObj1End, nfCount);
        long rScHit = scalarKernel.matchNonFlatExempt(nfTape, nfBytes, nfBytes.length, prevKeys, nObj1, nObj1End, nfCount);
        assertTrue(r512Hit > 0L, "expected child range on non-flat exempt hit");
        assertEquals(r512Hit, r256Hit, "512 vs 256 non-flat hit mismatch");
        assertEquals(r512Hit, rScHit, "512 vs scalar non-flat hit mismatch");

        long r512Miss = VectorTapeParseKernel.matchNonFlatExempt512(nfTape, nfBytes, nfBytes.length, prevKeys, nObj2, nObj2End, nfCount);
        long r256Miss = VectorTapeParseKernel.matchNonFlatExempt256(nfTape, nfBytes, nfBytes.length, prevKeys, nObj2, nObj2End, nfCount);
        long rScMiss = scalarKernel.matchNonFlatExempt(nfTape, nfBytes, nfBytes.length, prevKeys, nObj2, nObj2End, nfCount);
        assertTrue(r512Miss < 0L, "expected mismatch at key 3");
        assertEquals(3, (int) ((r512Miss >>> 32) & 0x7FFF_FFFFL), "expected divergence at seen=3");
        assertEquals(r512Miss, r256Miss, "512 vs 256 non-flat miss mismatch");
        assertEquals(r512Miss, rScMiss, "512 vs scalar non-flat miss mismatch");
    }

    @Test
    void tapeUniqueVerifierFourWayExemptDivergenceChildAndWideDuplicates() {
        final String simdPad = "p".repeat(SimdStructuralTapeParser.MIN_BYTES);

        // 1) 4 alternating flat + non-flat schemas + 5th eviction, plus exact-count vs prefix-subset
        StringBuilder sb = new StringBuilder("{\n  \"pad\": \"").append(simdPad).append("\",\n  \"items\": [\n");
        for (int round = 0; round < 3; round++) {
            sb.append("    {\"meta\":{\"id\":1},\"a0\":1,\"a1\":2,\"a2\":3,\"a3\":{\"x\":4},\"a4\":5,\"a5\":6},\n");
            sb.append("    {\"meta\":{\"id\":2},\"a0\":1,\"a1\":2,\"a2\":3,\"a3\":{\"x\":4},\"a4\":5,\"a5\":6,\"extra\":7},\n");
            sb.append("    {\"meta\":{\"id\":3},\"b0\":1,\"b1\":2,\"b2\":{\"y\":3},\"b3\":4},\n");
            sb.append("    {\"meta\":{\"id\":4},\"c0\":1,\"c1\":2,\"c2\":3,\"c3\":[1,2],\"c4\":5},\n");
            sb.append("    {\"meta\":{\"id\":5},\"d0\":1,\"d1\":2,\"d2\":3,\"d3\":{\"z\":4}},\n");
            sb.append("    {\"f0\":1,\"f1\":2,\"f2\":3,\"f3\":4,\"f4\":5,\"f5\":6,\"f6\":7,\"f7\":8},\n");
            sb.append("    {\"f0\":1,\"f1\":2,\"f2\":3,\"f3\":4,\"f4\":5,\"f5\":6,\"f6\":7,\"f7\":8,\"f8\":9},\n");
            sb.append("    {\"g0\":1,\"g1\":2,\"g2\":3,\"g3\":4,\"g4\":5,\"g5\":6,\"g6\":7,\"g7\":8},\n");
            sb.append("    {\"h0\":1,\"h1\":2,\"h2\":3,\"h3\":4,\"h4\":5,\"h5\":6,\"h6\":7,\"h7\":8},\n");
            sb.append("    {\"i0\":1,\"i1\":2,\"i2\":3,\"i3\":4,\"i4\":5,\"i5\":6,\"i6\":7,\"i7\":8}");
            if (round < 2) sb.append(",\n");
        }
        sb.append("\n  ]\n}");
        byte[] okBytes = utf8(sb.toString());
        assertNotNull(kernel.parse(okBytes, 0, okBytes.length, 1000));
        assertParityWithToggle(okBytes);

        // 2) Duplicate inside a child object of a MATCHED PREFIX BEFORE DIVERGENCE
        String baseNf = "{\"k0\":{\"c1\":1,\"c2\":2},\"k1\":1,\"k2\":2,\"k3\":{\"c3\":3,\"c4\":4},\"k4\":5}";
        String prefixChildDup = "{\"k0\":{\"c1\":1,\"c1\":2},\"k1\":1,\"k2\":2,\"DIFF\":{\"c3\":3,\"c4\":4},\"k4\":5}";
        String suffixDup = "{\"k0\":{\"c1\":1,\"c2\":2},\"k1\":1,\"k2\":2,\"DIFF\":{\"c3\":3,\"c4\":4},\"k1\":9}";
        String firstChildDup = "{\"k0\":{\"c1\":1,\"c1\":2},\"k1\":1,\"k2\":2,\"k3\":{\"c3\":3,\"c4\":4},\"k4\":5}";
        String lastChildDup = "{\"k0\":{\"c1\":1,\"c2\":2},\"k1\":1,\"k2\":2,\"k3\":{\"c3\":3,\"c3\":4},\"k4\":5}";
        String singleChildBase = "{\"k0\":1,\"k1\":2,\"k2\":{\"c1\":1,\"c2\":2},\"k3\":4}";
        String singleChildDup = "{\"k0\":1,\"k1\":2,\"k2\":{\"c1\":1,\"c1\":2},\"k3\":4}";
        String[] badCases = {
                "[" + baseNf + "," + baseNf + "," + prefixChildDup + "]",
                "[" + baseNf + "," + baseNf + "," + suffixDup + "]",
                "[" + baseNf + "," + baseNf + "," + firstChildDup + "]",
                "[" + baseNf + "," + baseNf + "," + lastChildDup + "]",
                "[" + singleChildBase + "," + singleChildBase + "," + singleChildDup + "]",
                // count == 1 and count == 2 with nested duplicate child
                "[" + baseNf + ",{\"only\":{\"x\":1,\"x\":2}}]",
                "[" + baseNf + ",{\"a\":{\"x\":1,\"x\":2},\"b\":1}]",
                "[" + baseNf + ",{\"a\":1,\"b\":{\"x\":1,\"x\":2}}]",
                // Escaped key colliding with clean key in repeated flat object
                "[{\"foo\":1,\"bar\":2,\"baz\":3,\"q\":4,\"w\":5,\"e\":6,\"r\":7,\"t\":8},"
                        + "{\"foo\":1,\"bar\":2,\"baz\":3,\"q\":4,\"w\":5,\"e\":6,\"r\":7,\"f\\u006fo\":9}]"
        };
        for (int c = 0; c < badCases.length; c++) {
            byte[] padded = utf8("{\n  \"pad\": \"" + simdPad + "\",\n  \"items\": " + badCases[c] + "\n}");
            assertNotNull(kernel.parse(padded, 0, padded.length, 1000), "SIMD should parse case " + c);
            assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class,
                    () -> JqValues.parseDocumentStrict(padded),
                    "REJECT must catch duplicate in case " + c);
        }

        // 3) Wide flat (> 32 keys: verifyFlatHash32Clean & verifyFlatHash32Esc) + wide non-flat exempt cache (> 32 keys)
        StringBuilder wideFlat = new StringBuilder("{");
        StringBuilder wideNf = new StringBuilder("{\"child\":{\"a\":1,\"b\":2}");
        for (int k = 0; k < 45; k++) {
            if (k > 0) wideFlat.append(',');
            wideFlat.append("\"wk_").append(k).append("\":").append(k);
            wideNf.append(",\"wn_").append(k).append("\":").append(k);
        }
        wideFlat.append('}');
        wideNf.append(",\"tail\":[{\"t1\":1,\"t2\":2}]}");
        byte[] wideOk = utf8("{\n  \"pad\": \"" + simdPad + "\",\n  \"items\": [\n"
                + wideFlat + ",\n" + wideFlat + ",\n" + wideNf + ",\n" + wideNf + "\n]\n}");
        assertNotNull(kernel.parse(wideOk, 0, wideOk.length, 1000));
        assertParityWithToggle(wideOk);

        // Wide flat clean duplicate
        byte[] wideFlatDup = utf8("{\n  \"pad\": \"" + simdPad + "\",\n  \"w\": "
                + wideFlat.substring(0, wideFlat.length() - 1) + ",\"wk_12\":999}\n}");
        assertNotNull(kernel.parse(wideFlatDup, 0, wideFlatDup.length, 1000));
        assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class,
                () -> JqValues.parseDocumentStrict(wideFlatDup));

        // Wide flat escaped duplicate (exercises verifyFlatHash32Esc after clean prefix)
        byte[] wideFlatEscDup = utf8("{\n  \"pad\": \"" + simdPad + "\",\n  \"w\": "
                + wideFlat.substring(0, wideFlat.length() - 1) + ",\"wk_\\u00312\":999}\n}");
        assertNotNull(kernel.parse(wideFlatEscDup, 0, wideFlatEscDup.length, 1000));
        assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class,
                () -> JqValues.parseDocumentStrict(wideFlatEscDup));

        // Wide non-flat exempt hit with duplicate in tail child + wide non-flat divergence with duplicate in suffix
        String wideNfTailDup = wideNf.toString().replace("\"t2\":2", "\"t1\":2");
        byte[] wideNfTailDupBytes = utf8("{\n  \"pad\": \"" + simdPad + "\",\n  \"items\": [\n"
                + wideNf + ",\n" + wideNfTailDup + "\n]\n}");
        assertNotNull(kernel.parse(wideNfTailDupBytes, 0, wideNfTailDupBytes.length, 1000));
        assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class,
                () -> JqValues.parseDocumentStrict(wideNfTailDupBytes));

        String wideNfDivDup = wideNf.toString().replace("\"wn_40\":40", "\"wn_2\":40");
        byte[] wideNfDivDupBytes = utf8("{\n  \"pad\": \"" + simdPad + "\",\n  \"items\": [\n"
                + wideNf + ",\n" + wideNfDivDup + "\n]\n}");
        assertNotNull(kernel.parse(wideNfDivDupBytes, 0, wideNfDivDupBytes.length, 1000));
        assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class,
                () -> JqValues.parseDocumentStrict(wideNfDivDupBytes));

        // 4) Deep nesting (depth >= 8, exercises lazy 32 -> 128 exempt array growth)
        StringBuilder deep = new StringBuilder();
        for (int d = 0; d < 12; d++) deep.append("{\"n").append(d).append("\":");
        deep.append("[{\"a\":1,\"b\":2,\"c\":3,\"d\":4},{\"a\":5,\"b\":6,\"c\":7,\"d\":8}]");
        for (int d = 0; d < 12; d++) deep.append(",\"x").append(d).append("\":1,\"y").append(d).append("\":2}");
        byte[] deepBytes = utf8("{\n  \"pad\": \"" + simdPad + "\",\n  \"tree\": [" + deep + "," + deep + "]\n}");
        assertNotNull(kernel.parse(deepBytes, 0, deepBytes.length, 1000));
        assertParityWithToggle(deepBytes);
    }

    @Test
    void adaptiveInitialTapeCapAndZeroGrowSimdFit() {
        org.junit.jupiter.api.Assumptions.assumeTrue(VectorKernels.isSupported(), "Vector API not supported on this JVM");
        VectorTapeParseKernel kernel = new VectorTapeParseKernel();

        // Bounds & slice safety across all 3 tiers (<2 KiB, 2..32 KiB, >=32 KiB)
        for (int innerLen : new int[]{1024, 8192, 40960}) {
            byte[] buf = new byte[innerLen + 256];
            java.util.Arrays.fill(buf, (byte) ',');
            java.util.Arrays.fill(buf, 128, 128 + innerLen, (byte) 'a');
            buf[128] = '"';
            buf[128 + innerLen - 1] = '"';
            int expected = innerLen < 2048
                    ? Math.max(16, (innerLen >>> 3) + (innerLen >>> 4) + 8)
                    : (innerLen < 32768 ? innerLen >>> 4 : innerLen >>> 5);
            assertEquals(expected, VectorTapeParseKernel.initialTapeCap(buf, 128, innerLen));
        }

        // Dense compact-KV (>= 32 KiB, exercises VectorTapeParseKernel.Builder) fits without grow
        StringBuilder compact = new StringBuilder("{");
        for (int i = 0; i < 3000; i++) {
            if (i > 0) compact.append(',');
            compact.append("\"k").append(i).append("\":").append(i);
        }
        compact.append('}');
        byte[] compactBytes = utf8(compact.toString());
        assertTrue(compactBytes.length >= 32768);
        JsonTapeParseKernel.Result cRes = kernel.parse(compactBytes, 0, compactBytes.length, 1000);
        assertNotNull(cRes);
        assertEquals(VectorTapeParseKernel.initialTapeCap(compactBytes, 0, compactBytes.length), cRes.tape().length);
        assertParityWithToggle(compactBytes);

        // Sparse jsonb::text-spaced (>= 32 KiB, exercises SimdStructuralTapeParser) fits without grow
        StringBuilder spaced = new StringBuilder("{");
        for (int i = 0; i < 1200; i++) {
            if (i > 0) spaced.append(", ");
            spaced.append("\"metric_field_").append(i).append("\": \"value_payload_").append(i).append('"');
        }
        spaced.append('}');
        byte[] spacedBytes = utf8(spaced.toString());
        assertTrue(spacedBytes.length >= 32768);
        JsonTapeParseKernel.Result sRes = kernel.parse(spacedBytes, 0, spacedBytes.length, 1000);
        assertNotNull(sRes);
        assertEquals(Math.max(32, VectorTapeParseKernel.initialTapeCap(spacedBytes, 0, spacedBytes.length)), sRes.tape().length);
        assertParityWithToggle(spacedBytes);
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
