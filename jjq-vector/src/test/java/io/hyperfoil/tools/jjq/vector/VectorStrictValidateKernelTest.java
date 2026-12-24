package io.hyperfoil.tools.jjq.vector;

import io.hyperfoil.tools.jjq.value.JsonStrictValidateKernel;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.ParseOptions;
import io.hyperfoil.tools.jjq.value.Utf8;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Random;
import java.util.ServiceLoader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Differential pin for the vector whole-document strict validator
 * (issue #211 Phase 4 follow-up). On compact-headed documents the
 * kernel is a complete grammar mirror of the scalar walk, so kernel
 * and oracle must agree exactly (not just one-directionally) on
 * every shape: compact KV runs that engage the block fast path,
 * block-boundary transitions at every species residue, and malformed
 * separators. Pretty-printed, escape-bearing and non-ASCII heads
 * decline upfront (the compactness probe) and must return false.
 * The end-to-end differential additionally drives
 * {@code JqValues.strictValidate} with the module enabled and
 * disabled — the dispatch in {@code StrictByteValidator} must not
 * change a single decision.
 */
class VectorStrictValidateKernelTest {

    private static final ParseOptions TRUST_UNIQUE =
            ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
    private static final int MAX_DEPTH = 10_000;

    private final VectorStrictValidateKernel kernel = new VectorStrictValidateKernel();
    private static final int STEP = VectorSupport.preferredSpecies().length();

    // ------------------------------------------------------------------
    // Scalar oracle: mirrors StrictByteValidator's kernel-less walk
    // (grammar only — UTF-8, BOM and emptiness are the caller's
    // pre-checks and deliberately absent here, matching the SPI's
    // pre-condition contract).
    // ------------------------------------------------------------------

    private static boolean oracle(byte[] d, int start, int end, int maxDepth) {
        int p = oracleValue(d, start, end, 0, maxDepth);
        if (p < 0) return false;
        p = skipWs(d, p, end);
        return p == end;
    }

    private static int oracleValue(byte[] d, int p, int end, int level, int maxDepth) {
        if (p >= end) return -1;
        byte b = d[p];
        switch (b) {
            case '{': return oracleObject(d, p, end, level + 1, maxDepth);
            case '[': return oracleArray(d, p, end, level + 1, maxDepth);
            case '"': return oracleString(d, p, end);
            case 't': return expect(d, p, end, "true");
            case 'f': return expect(d, p, end, "false");
            case 'n': return expect(d, p, end, "null");
            default:
                return (b == '-' || (b >= '0' && b <= '9')) ? oracleNumber(d, p, end) : -1;
        }
    }

    private static int oracleObject(byte[] d, int p, int end, int level, int maxDepth) {
        if (level > maxDepth) return -1;
        p = skipWs(d, p + 1, end);
        if (p >= end) return -1;
        if (d[p] == '}') return p + 1;
        while (true) {
            if (p >= end || d[p] != '"') return -1;
            p = oracleString(d, p, end);
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end || d[p] != ':') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end) return -1;
            p = oracleValue(d, p, end, level, maxDepth);
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end) return -1;
            byte sep = d[p];
            if (sep == '}') return p + 1;
            if (sep != ',') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end) return -1;
        }
    }

    private static int oracleArray(byte[] d, int p, int end, int level, int maxDepth) {
        if (level > maxDepth) return -1;
        p = skipWs(d, p + 1, end);
        if (p >= end) return -1;
        if (d[p] == ']') return p + 1;
        while (true) {
            p = oracleValue(d, p, end, level, maxDepth);
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end) return -1;
            byte sep = d[p];
            if (sep == ']') return p + 1;
            if (sep != ',') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end || d[p] == ']') return -1;
        }
    }

    private static int oracleString(byte[] d, int pos, int end) {
        int p = pos + 1;
        while (p < end) {
            byte b = d[p];
            if (b == '"') return p + 1;
            if (b == '\\') {
                p = oracleEscape(d, p + 1, end);
                if (p < 0) return -1;
                continue;
            }
            p++;
        }
        return -1;
    }

    private static int oracleEscape(byte[] d, int p, int end) {
        if (p >= end) return -1;
        int e = d[p] & 0xFF;
        switch (e) {
            case '"', '\\', '/', 'b', 'f', 'n', 'r', 't':
                return p + 1;
            case 'u': {
                if (p + 5 > end) return -1;
                for (int i = 1; i <= 4; i++) {
                    if (!isHex(d[p + i] & 0xFF)) return -1;
                }
                int unit = (hexVal(d[p + 1]) << 12) | (hexVal(d[p + 2]) << 8)
                        | (hexVal(d[p + 3]) << 4) | hexVal(d[p + 4]);
                if (unit >= 0xD800 && unit <= 0xDBFF) {
                    if (p + 11 > end || d[p + 5] != '\\' || d[p + 6] != 'u'
                            || !isHex(d[p + 7] & 0xFF) || !isHex(d[p + 8] & 0xFF)
                            || !isHex(d[p + 9] & 0xFF) || !isHex(d[p + 10] & 0xFF)) {
                        return -1;
                    }
                    int low = (hexVal(d[p + 7]) << 12) | (hexVal(d[p + 8]) << 8)
                            | (hexVal(d[p + 9]) << 4) | hexVal(d[p + 10]);
                    if (low < 0xDC00 || low > 0xDFFF) return -1;
                    return p + 11;
                }
                if (unit >= 0xDC00 && unit <= 0xDFFF) return -1;
                return p + 5;
            }
            default:
                return -1;
        }
    }

    private static int oracleNumber(byte[] d, int p, int end) {
        if (d[p] == '-') {
            p++;
            if (p >= end) return -1;
        }
        if (d[p] == '0') {
            p++;
        } else if (d[p] >= '1' && d[p] <= '9') {
            while (p < end && isDigit(d[p])) p++;
        } else {
            return -1;
        }
        if (p < end && isDigit(d[p])) return -1;
        if (p < end && d[p] == '.') {
            p++;
            int frac = 0;
            while (p < end && isDigit(d[p])) { p++; frac++; }
            if (frac == 0) return -1;
        }
        if (p < end && (d[p] == 'e' || d[p] == 'E')) {
            p++;
            if (p < end && (d[p] == '+' || d[p] == '-')) p++;
            int exp = 0;
            while (p < end && isDigit(d[p])) { p++; exp++; }
            if (exp == 0) return -1;
        }
        return p;
    }

    private static int expect(byte[] d, int p, int end, String literal) {
        if (p + literal.length() > end) return -1;
        for (int i = 0; i < literal.length(); i++) {
            if ((d[p + i] & 0xFF) != literal.charAt(i)) return -1;
        }
        return p + literal.length();
    }

    private static int skipWs(byte[] d, int p, int end) {
        while (p < end) {
            byte b = d[p];
            if (b != ' ' && b != '\n' && b != '\r' && b != '\t') break;
            p++;
        }
        return p;
    }

    private static boolean isDigit(byte b) { return b >= '0' && b <= '9'; }

    private static boolean isHex(int b) {
        return (b >= '0' && b <= '9') || (b >= 'a' && b <= 'f') || (b >= 'A' && b <= 'F');
    }

    private static int hexVal(byte b) {
        int v = b & 0xFF;
        if (v <= '9') return v - '0';
        if (v <= 'F') return v - 'A' + 10;
        return v - 'a' + 10;
    }

    // ------------------------------------------------------------------
    // Differential harness
    // ------------------------------------------------------------------

    private void assertKernelMatchesOracle(String doc) {
        byte[] b = doc.getBytes(StandardCharsets.UTF_8);
        assertKernelMatchesOracle(b);
    }

    private void assertKernelMatchesOracle(byte[] b) {
        int start = skipWs(b, 0, b.length);
        // The kernel validates compact-headed, UTF-8-valid documents and
        // declines the rest (probe heuristic or invalid UTF-8); declines
        // are always false.
        boolean expected = VectorStrictValidateKernel.compactHead(b, start, b.length)
                && Utf8.validate(b, start, b.length - start) < 0
                && oracle(b, start, b.length, MAX_DEPTH);
        boolean actual = kernel.validate(b, start, b.length, MAX_DEPTH);
        assertEquals(expected, actual,
                "at start=" + start + " in [" + new String(b, StandardCharsets.ISO_8859_1) + "]");
    }

    // ------------------------------------------------------------------
    // Curated documents
    // ------------------------------------------------------------------

    @Test
    void validDocumentsMatch() {
        assertKernelMatchesOracle("{}");
        assertKernelMatchesOracle("[]");
        assertKernelMatchesOracle("null");
        assertKernelMatchesOracle("true");
        assertKernelMatchesOracle("false");
        assertKernelMatchesOracle("0");
        assertKernelMatchesOracle("-0");
        assertKernelMatchesOracle("123");
        assertKernelMatchesOracle("-12.5e+10");
        assertKernelMatchesOracle("\"\"");
        assertKernelMatchesOracle("\"hello\"");
        assertKernelMatchesOracle("\"\\ud83d\\ude00\"");
        // Compact KV run — the fast path's target shape.
        assertKernelMatchesOracle("{\"k1\":\"v1\",\"k2\":\"v2\",\"k3\":\"v3\"}");
        assertKernelMatchesOracle("{\"a\":\"1\",\"b\":\"2\",\"nested\":{\"x\":\"y\"},\"c\":\"3\"}");
        assertKernelMatchesOracle("{\"a\":[\"1\",\"2\"],\"b\":\"3\"}");
        // Compact doc with multi-byte UTF-8 beyond the head: the probe
        // passes (unicode lives inside strings), the fast path breaks at
        // the high byte, and the general path validates the string's
        // UTF-8 range and accepts — the single-pass fusion path.
        assertKernelMatchesOracle("{\"a\":\"1\",\"b\":\"2\",\"uni\":\"café 😀\",\"c\":\"3\"}");
        // Pretty-printed: fast path declines, general path serves.
        assertKernelMatchesOracle("  {\n  \"a\" : \"1\",\n  \"b\" : [ 1, 2 ]\n}\n");
        // Escapes and non-ASCII content in the general path.
        assertKernelMatchesOracle("{\"a\":\"x\\n\\u0041\",\"b\":\"café 😀\"}");
        // Duplicate keys are a policy question, not grammar.
        assertKernelMatchesOracle("{\"a\":1,\"a\":2}");
        // Raw control characters inside strings are accepted like the walk.
        assertKernelMatchesOracle("{\"a\":\"x\ny\"}");
        // Deep nesting within depth.
        assertKernelMatchesOracle("{\"a\":{\"b\":{\"c\":{\"d\":[1,[2,[3]]]}}}}");
    }

    @Test
    void invalidDocumentsMatch() {
        assertKernelMatchesOracle("");
        assertKernelMatchesOracle("   ");
        assertKernelMatchesOracle("{");
        assertKernelMatchesOracle("}");
        separatorErrorsMatchAndReject();
    }

    private void separatorErrorsMatchAndReject() {
        // Separator placement errors the fast path's bitmask conditions
        // must catch (never accept what the walk rejects).
        String[] invalid = {
                "{\"a\":\"1\",\"b\":\"2\",\"c\":}",
                "{\"a\":\"1\",\"b\":\"2\",\"c\"\"d\":1}",
                "{\"a\":\"1\",\"b\":\"2\",,\"c\":1}",
                "{\"a\":\"1\",\"b\":\"2\",\"c\"::\"d\"}",
                "{\"a\":\"1\",\"b\":\"2\",\"c\":\"d\"\"e\":1}",
                "{\"a\":\"1\",\"b\":\"2\",\"c\":,}",
                "{\"a\":\"1\"\"b\":\"2\"}",
                "{\"a\":\"1\",\"b\":\"2\",}",
                "{\"a\":\"1\",\"b\":\"2\" \"c\":\"3\"}",
                "{\"a\":}",
                "{:\"a\":1}",
                "{\"a\"\"b\":1}",
                "{\"a\":1\"b\":2}",
                "[1,2,]"};
        for (String doc : invalid) {
            assertKernelMatchesOracle(doc);
            byte[] b = doc.getBytes(StandardCharsets.UTF_8);
            int start = skipWs(b, 0, b.length);
            assertFalse(kernel.validate(b, start, b.length, MAX_DEPTH), doc);
            assertFalse(oracle(b, start, b.length, MAX_DEPTH), doc);
        }
    }

    @Test
    void depthLimitMatches() {
        // Place the deep nesting after a compact KV prefix so compactHead
        // engages and the kernel's own maxDepth check is exercised.
        String prefix = "{\"pad\":\"" + "x".repeat(4 * STEP) + "\",\"deep\":";
        byte[] deep = utf8(prefix + "{\"a\":".repeat(64) + "1" + "}".repeat(64) + "}");
        int start = skipWs(deep, 0, deep.length);
        assertTrue(VectorStrictValidateKernel.compactHead(deep, start, deep.length));
        assertTrue(kernel.validate(deep, start, deep.length, 100));
        assertTrue(oracle(deep, start, deep.length, 100));
        assertFalse(kernel.validate(deep, start, deep.length, 8));
        assertFalse(oracle(deep, start, deep.length, 8));
    }

    @Test
    void utf8InsideStringsIsKernelValidated() {
        // The kernel owns UTF-8 soundness of its acceptance (the caller
        // dispatches before its own UTF-8 pre-pass): compact docs with
        // valid multi-byte content accept via the string-range check,
        // invalid sequences reject.
        assertKernelMatchesOracle("{\"a\":\"1\",\"b\":\"2\",\"uni\":\"café 😀\",\"c\":\"3\"}");
        assertKernelMatchesOracle("{\"a\":\"1\",\"b\":\"2\",\"key😀\":\"v\",\"c\":\"3\"}");
        byte[][] invalid = {
                // Lone continuation byte in a string.
                {'{', '"', 'a', '"', ':', '"', 'x', (byte) 0xFF, '"', '}'},
                // Truncated 2-byte sequence (C3 needs a continuation).
                {'{', '"', 'a', '"', ':', '"', 'x', (byte) 0xC3, '"', '}'},
                // Overlong 3-byte encoding (E0 requires second >= A0).
                {'{', '"', 'a', '"', ':', '"', 'x', (byte) 0xE0, (byte) 0x80,
                        (byte) 0x80, '"', '}'},
                // UTF-8-encoded surrogate (ED requires second <= 9F).
                {'{', '"', 'a', '"', ':', '"', 'x', (byte) 0xED, (byte) 0xA0,
                        (byte) 0x80, '"', '}'},
        };
        for (byte[] b : invalid) {
            int start = skipWs(b, 0, b.length);
            assertFalse(kernel.validate(b, start, b.length, MAX_DEPTH),
                    "invalid UTF-8 accepted: [" + new String(b, StandardCharsets.ISO_8859_1) + "]");
            // The rejection is UTF-8, not grammar: the oracle (grammar
            // only) accepts each doc, and the range fails Utf8.validate.
            assertTrue(oracle(b, start, b.length, MAX_DEPTH), "expected grammar-valid");
            assertTrue(Utf8.validate(b, start, b.length - start) >= 0, "expected UTF-8-invalid");
        }
    }

    // ------------------------------------------------------------------
    // Block-boundary transitions at every species residue
    // ------------------------------------------------------------------

    @Test
    void kvRunsAtEveryBlockOffsetMatch() {
        // A KV run preceded by padding shifts every block boundary
        // across the run; pads 0..2*STEP+4 cover whole-block phases
        // and residues on every species width.
        for (int pad = 0; pad <= 2 * STEP + 4; pad++) {
            StringBuilder sb = new StringBuilder("{\"pad\":\"");
            for (int i = 0; i < pad; i++) sb.append('p');
            sb.append("\",\"k1\":\"v1\",\"k2\":\"v2\",\"k3\":\"v3\",")
              .append("\"k4\":\"v4\",\"k5\":\"v5\",\"k6\":\"v6\"}");
            assertKernelMatchesOracle(sb.toString());
        }
    }

    @Test
    void stringsSpanningBlockBoundariesMatch() {
        for (int strLen = STEP - 8; strLen <= 3 * STEP + 8; strLen += 7) {
            StringBuilder sb = new StringBuilder("{\"a\":\"1\",\"b\":\"2\",\"long\":\"");
            for (int i = 0; i < strLen; i++) sb.append('x');
            sb.append("\",\"c\":\"3\",\"d\":\"4\"}");
            assertKernelMatchesOracle(sb.toString());
        }
    }

    @Test
    void objectCloseAtBlockBoundariesMatch() {
        for (int pad = 0; pad <= 2 * STEP + 4; pad++) {
            StringBuilder sb = new StringBuilder("{");
            for (int i = 0; i < 20; i++) {
                if (i > 0) sb.append(',');
                sb.append("\"k").append(i).append("\":\"v").append(i).append('"');
            }
            sb.append(",\"pad\":\"");
            for (int i = 0; i < pad; i++) sb.append('p');
            sb.append("\"}");
            assertKernelMatchesOracle(sb.toString());
        }
    }

    @Test
    void midKeyTransitionsMatch() {
        for (int keyLen = 1; keyLen <= STEP + 16; keyLen += 3) {
            StringBuilder sb = new StringBuilder(
                    "{\"a\":\"1\",\"b\":\"2\",\"c\":\"3\",\"d\":\"4\",\"e\":\"5\"");
            sb.append(",\"");
            for (int i = 0; i < keyLen; i++) sb.append('k');
            sb.append("\":\"val\"}");
            assertKernelMatchesOracle(sb.toString());
        }
    }

    @Test
    void transitionsToNestedValuesMatch() {
        // Nested objects, arrays and numbers break the KV run; the
        // boundary state must hand off correctly at every pad.
        for (int pad = 0; pad <= STEP + 4; pad += 3) {
            StringBuilder nested = new StringBuilder(
                    "{\"a\":\"1\",\"b\":\"2\",\"c\":\"3\",\"d\":\"4\",\"e\":\"5\",\"f\":\"6\"");
            nested.append(",\"nested\":{");
            for (int i = 0; i < pad; i++) {
                if (i > 0) nested.append(',');
                nested.append("\"n").append(i).append("\":\"m").append(i).append('"');
            }
            nested.append("},\"g\":\"7\"}");
            assertKernelMatchesOracle(nested.toString());

            StringBuilder num = new StringBuilder(
                    "{\"a\":\"1\",\"b\":\"2\",\"c\":\"3\",\"d\":\"4\",\"e\":\"5\",\"f\":\"6\"");
            num.append(",\"num\":");
            for (int i = 0; i < Math.max(1, pad); i++) num.append((char) ('0' + (i % 10)));
            num.append(",\"g\":\"7\"}");
            assertKernelMatchesOracle(num.toString());
        }
    }

    @Test
    void numericRunsMatchAtEveryBlockOffset() {
        // Compact numeric telemetry (the numbers-1mb shape): integer and
        // decimal values, mixed with strings, at every block residue —
        // exercises the numeric-run conditions, the clean-close path,
        // and the mid-value exit states.
        String[] numVals = {"1", "42", "-1", "-0", "0", "1700000000", "2048",
                "0.5", "10.0", "0.63", "1.05", "-2.5", "99.99", "0.0"};
        for (int pad = 0; pad <= 2 * STEP + 4; pad++) {
            StringBuilder sb = new StringBuilder("{\"k0\":\"v\"");
            for (int i = 0; i < pad; i++) {
                sb.append(",\"ts").append(i).append("\":").append(numVals[i % numVals.length]);
            }
            sb.append('}');
            assertKernelMatchesOracle(sb.toString());
        }
    }

    @Test
    void numericGrammarEdgesMatch() {
        // Every class of numeric grammar violation must reject (never
        // accept what the walk rejects).
        String[] invalid = {
                "{\"a\":1,\"b\":01}",
                "{\"a\":1,\"b\":1.}",
                "{\"a\":1,\"b\":.5}",
                "{\"a\":1,\"b\":1.2.3}",
                "{\"a\":1,\"b\":-.5}",
                "{\"a\":1,\"b\":--2}",
                "{\"a\":1,\"b\":1-}",
                "{\"a\":1,\"b\":,}",
                "{\"a\":1,\"b\":1,,\"c\":2}",
                "{\"a\":1,\"b\":}",
                "{\"a\":1,}",
                "{\"a\":1,\"b\" 2}",
        };
        for (String doc : invalid) {
            assertKernelMatchesOracle(doc);
            byte[] b = doc.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            int start = skipWs(b, 0, b.length);
            assertFalse(kernel.validate(b, start, b.length, MAX_DEPTH), doc);
        }
        // Exponent forms decline the numeric run ('e' is outside the
        // alphabet) and validate via the general path.
        assertKernelMatchesOracle("{\"a\":1,\"b\":1e5,\"c\":2}");
        assertKernelMatchesOracle("{\"a\":1,\"b\":-1.5E-10,\"c\":2}");
        assertKernelMatchesOracle("{\"a\":1,\"b\":1.5e+2}");

        // Block-boundary numeric grammar pins: bare key before '}' inside a
        // numeric clean-close block, and leading zero starting at lane 0
        // right after ':' or '-' at TOP_BIT of the previous block.
        for (int pad = 0; pad <= STEP + 2; pad++) {
            String pfx = "{\"p\":\"" + "x".repeat(pad) + "\",\"a\":1,\"b\":2,\"c\":3";
            for (String tail : new String[]{",\"bare\"}", ",\"z\":05,\"t\":1}", ",\"z\":-05,\"t\":1}"}) {
                String doc = pfx + tail;
                byte[] b = doc.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                assertFalse(kernel.validate(b, 0, b.length, MAX_DEPTH),
                        "Must reject at pad=" + pad + ": " + tail);
            }
        }
    }

    @Test
    void numericRunsAtStringKernelBoundariesMatch() {
        // A long numeric object spanning many blocks, with strings and
        // escapes mixed: block-residue coverage for the unified path.
        for (int lead = 0; lead <= STEP + 2; lead++) {
            StringBuilder sb = new StringBuilder("{\"a\":\"1\",\"b\":\"2\",\"c\":\"3\"");
            for (int i = 0; i < 3 * STEP; i++) {
                sb.append(",\"m").append(i % 97).append("\":").append(i % 2 == 0 ? i : (i + ".5"));
            }
            for (int i = 0; i < lead; i++) sb.append(",\"t").append(i).append("\":\"v").append(i).append('"');
            sb.append('}');
            assertKernelMatchesOracle(sb.toString());
        }
    }

    @Test
    void emptyStringsInsideRunsMatch() {
        assertKernelMatchesOracle(
                "{\"a\":\"1\",\"b\":\"\",\"c\":\"3\",\"d\":\"\",\"e\":\"\"}");
        assertKernelMatchesOracle("{\"a\":\"\",\"b\":\"\"}");
        for (int pad = 0; pad <= STEP; pad++) {
            StringBuilder sb = new StringBuilder(
                    "{\"a\":\"1\",\"b\":\"2\",\"c\":\"3\",\"d\":\"4\",\"e\":\"5\"");
            sb.append(",\"f\":\"");
            for (int i = 0; i < pad; i++) sb.append('x');
            sb.append("\",\"g\":\"\"}");
            assertKernelMatchesOracle(sb.toString());
        }
    }

    // ------------------------------------------------------------------
    // Randomized differential fuzz
    // ------------------------------------------------------------------

    @Test
    void randomizedDifferentialFuzz() {
        Random rng = new Random(0xB10C);
        String[] keys = {"a", "b", "key", "name", "x1", "longer_key_name", "", "a\\\"b"};
        String[] vals = {"1", "42", "true", "false", "null", "-1.5e10", "\"v\"", "\"hello world\"",
                "{}", "[]", "[1,2]", "{\"n\":1}", "0", "01", "1.", "x", "\"\\u0041\"",
                "\"\\ud83d\\ude00\"", "\"unterminated", "-", "\"café\"", "\"\n\"",
                "10.0", "0.5", "1.05", "0.63", "-2.5", "-0", "0.0", "99.99", "1700000000",
                "2048", ".5", "1.2.3", "-.5", "1-", "--2", "1.e5"};
        int rounds = 30_000;
        for (int round = 0; round < rounds; round++) {
            String doc = fuzzDoc(rng, keys, vals);
            byte[] b = doc.getBytes(StandardCharsets.UTF_8);
            int start = skipWs(b, 0, b.length);
            boolean expected = VectorStrictValidateKernel.compactHead(b, start, b.length)
                    && Utf8.validate(b, start, b.length - start) < 0
                    && oracle(b, start, b.length, MAX_DEPTH);
            boolean actual = kernel.validate(b, start, b.length, MAX_DEPTH);
            if (expected != actual) {
                assertEquals(expected, actual, "round=" + round + " doc=[" + doc + "]");
            }
        }
    }

    /** Compact-biased document generator: mostly KV runs (fast-path
     * shapes), occasional pretty-printing, arrays, escapes, mutations. */
    private static String fuzzDoc(Random rng, String[] keys, String[] vals) {
        StringBuilder sb = new StringBuilder();
        boolean topLevelArray = rng.nextInt(6) == 0;
        if (topLevelArray) {
            sb.append('[');
            int n = rng.nextInt(10);
            for (int i = 0; i < n; i++) {
                if (i > 0) sb.append(',');
                sb.append('"').append(keys[rng.nextInt(keys.length)]).append('"')
                  .append(':').append(vals[rng.nextInt(vals.length)]);
            }
            sb.append(']');
        } else {
            sb.append('{');
            int n = rng.nextInt(14);
            for (int i = 0; i < n; i++) {
                if (i > 0) sb.append(',');
                if (rng.nextInt(16) == 0) sb.append(' ');
                sb.append('"').append(keys[rng.nextInt(keys.length)]).append('"');
                if (rng.nextInt(16) == 0) sb.append(' ');
                sb.append(':');
                if (rng.nextInt(16) == 0) sb.append(' ');
                sb.append(vals[rng.nextInt(vals.length)]);
            }
            sb.append('}');
        }
        String doc = sb.toString();
        if (rng.nextInt(3) == 0) {
            int pos = rng.nextInt(doc.length());
            char c = switch (rng.nextInt(8)) {
                case 0 -> ',';
                case 1 -> ':';
                case 2 -> '"';
                case 3 -> '{';
                case 4 -> '}';
                case 5 -> '[';
                case 6 -> ']';
                default -> (char) ('a' + rng.nextInt(26));
            };
            doc = doc.substring(0, pos) + c + doc.substring(Math.min(pos + 1, doc.length()));
        }
        return doc;
    }

    // ------------------------------------------------------------------
    // Compactness probe
    // ------------------------------------------------------------------

    private static boolean probeHead(String doc) {
        byte[] b = utf8(doc);
        return VectorStrictValidateKernel.compactHead(b, skipWs(b, 0, b.length), b.length);
    }

    @Test
    void compactHeadProbeDecidesEngagement() {
        // Compact heads pass — including real multi-block ones.
        assertTrue(probeHead("{\"a\":\"1\",\"b\":\"2\""));
        assertTrue(probeHead(padPast("{\"a\":\"1\"")));
        assertTrue(probeHead(padPast("[1,2,3]")));
        // Pretty-printed heads decline: whitespace outside strings.
        assertFalse(probeHead(padPast("{\n  \"a\": \"1\"\n}")));
        assertFalse(probeHead(padPast("{\"a\" : 1}")));
        assertFalse(probeHead(padPast("[1, 2]")));
        // Escape-bearing heads decline, even when the escape is inside
        // a string (the in-string parity is unreliable past a backslash).
        assertFalse(probeHead(padPast("{\"a\":\"x\\n\"}")));
        assertFalse(probeHead(padPast("{\"a\\\"b\":1}")));
        // Raw control characters outside strings decline (one signed
        // < 0x21 compare catches whitespace, controls and non-ASCII).
        assertFalse(probeHead(padPast("{\"a\":1\u0000}")));
        // Whitespace inside strings does not decline.
        assertTrue(probeHead(padPast("{\"a\":\"x y  z\"")));
        // A string spanning probe blocks carries in-string parity:
        // raw spaces inside a long string never decline the probe.
        StringBuilder span = new StringBuilder("{\"k\":\"");
        for (int i = 0; i < 3 * STEP; i++) span.append(' ');
        span.append("\",\"a\":\"1\"}");
        assertTrue(probeHead(span.toString()));
        // Tiny documents pass trivially (no full block to inspect).
        assertTrue(probeHead("{}"));
        assertTrue(probeHead("1"));
        assertTrue(probeHead("\"s\""));
        // Dense tiny containers (>= 8 opens in 4 blocks, nested-1mb shape) decline.
        assertFalse(probeHead(padPast("{\"a\":{\"b\":{\"c\":{\"d\":{\"e\":{\"f\":{\"g\":{\"h\":1}}}}}}}}")));
        // Literal-dense objects (>= 3 true/false/null in 4 blocks, wide-1mb shape) decline.
        assertFalse(probeHead(padPast("{\"a\":true,\"b\":false,\"c\":null,\"d\":1,")));
        // Flat scalar arrays with literals (no '{' in head, flat-1mb shape) stay accepted.
        assertTrue(probeHead("[" + "1,false,null,true,\"x\",".repeat(30) + "0]"));
    }

    /** Pad a head with compact KV pairs past the probe window so the
     * probe actually inspects the head's bytes. */
    private static String padPast(String head) {
        StringBuilder sb = new StringBuilder(head);
        int i = 0;
        while (sb.length() < 5 * STEP) {
            sb.append("\"k").append(i++).append("\":\"v\",");
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // End-to-end: dispatch must not change any decision
    // ------------------------------------------------------------------

    @Test
    void strictValidateDecisionsMatchWithModuleEnabledAndDisabled() {
        // strictValidate runs the caller's pre-checks (UTF-8, BOM,
        // emptiness) then dispatches to the kernel when enabled and
        // the scalar walk when not — every decision must be identical.
        Random rng = new Random(0xE2E2);
        String[] keys = {"a", "b", "key", "n", "", "k\\\"q"};
        String[] vals = {"1", "true", "null", "-2.5e3", "\"v\"", "\"\\u00e9\"", "{}", "[1]",
                "\"x\"", "01", "\"unterminated", "\"\\ud83d\\ude00\""};
        for (int round = 0; round < 5_000; round++) {
            String doc = fuzzDoc(rng, keys, vals);
            byte[] b = doc.getBytes(StandardCharsets.UTF_8);
            boolean enabled = JqValues.strictValidate(b, 0, b.length, TRUST_UNIQUE);
            boolean disabled = withVectorDisabled(
                    () -> JqValues.strictValidate(b, 0, b.length, TRUST_UNIQUE));
            if (enabled != disabled) {
                assertEquals(disabled, enabled, "round=" + round + " doc=[" + doc + "]");
            }
        }
    }

    @Test
    void largeCompactDocumentValidatesEndToEnd() {
        // A document large enough that the fast path engages across
        // many blocks, driven through the real dispatch.
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < 5_000; i++) {
            if (i > 0) sb.append(',');
            sb.append("\"key").append(i).append("\":\"value").append(i).append('"');
        }
        sb.append('}');
        byte[] b = utf8(sb.toString());
        assertTrue(JqValues.strictValidate(b, 0, b.length, TRUST_UNIQUE));
        assertTrue(withVectorDisabled(() -> JqValues.strictValidate(b, 0, b.length, TRUST_UNIQUE)));
    }

    @Test
    void strictValidateUtf8DecisionsMatchWithModuleEnabledAndDisabled() {
        // The dispatch reorder (kernel before the caller's UTF-8 pass)
        // must not change a single decision: valid multi-byte content
        // accepts through the kernel's inline validation, invalid UTF-8
        // declines at the kernel and again at the caller's pre-pass.
        byte[][] docs = {
                utf8("{\"a\":\"1\",\"b\":\"2\",\"uni\":\"café 😀\",\"c\":\"3\"}"),
                {'{', '"', 'a', '"', ':', '"', 'x', (byte) 0xFF, '"', '}'},
                {'{', '"', 'a', '"', ':', '"', 'x', (byte) 0xC3, '"', '}'},
                {'{', '"', 'a', '"', ':', '"', 'x', (byte) 0xE0, (byte) 0x80,
                        (byte) 0x80, '"', '}'},
        };
        for (byte[] b : docs) {
            boolean enabled = JqValues.strictValidate(b, 0, b.length, TRUST_UNIQUE);
            boolean disabled = withVectorDisabled(
                    () -> JqValues.strictValidate(b, 0, b.length, TRUST_UNIQUE));
            assertEquals(disabled, enabled,
                    "doc=[" + new String(b, StandardCharsets.ISO_8859_1) + "]");
        }
    }

    @Test
    void strictValidateNulRejectDecisionsMatchWithModuleEnabledAndDisabled() {
        ParseOptions reject = TRUST_UNIQUE.withNulPolicy(ParseOptions.NulPolicy.REJECT);
        String pad = "0123456789abcdef".repeat(6); // > 64 bytes to engage vector blocks and 32-byte SWAR
        byte[] compactBadUtf8 = utf8("{\"a\":\"" + pad + "\",\"b\":\"X\"}");
        compactBadUtf8[compactBadUtf8.length - 3] = (byte) 0xFF;
        byte[][] docs = {
                // Compact valid (vector kernel accepts)
                utf8("{\"a\":\"" + pad + "\",\"b\":\"ok\"}"),
                // Compact with raw NUL inside string (vector kernel accepts grammar, SWAR NUL check rejects)
                utf8("{\"a\":\"" + pad + "\",\"b\":\"v\u0000\"}"),
                // Pretty-printed valid (vector kernel declines, fused Utf8.validateNoNul accepts)
                utf8("{\n  \"a\": \"" + pad + "\",\n  \"b\": \"café 😀\"\n}"),
                // Pretty-printed with raw NUL (vector kernel declines, fused Utf8.validateNoNul rejects)
                utf8("{\n  \"a\": \"" + pad + "\",\n  \"b\": \"v\u0000\"\n}"),
                // Compact with invalid UTF-8
                compactBadUtf8,
        };
        boolean[] expected = {true, false, true, false, false};
        for (int i = 0; i < docs.length; i++) {
            byte[] b = docs[i];
            boolean enabled = JqValues.strictValidate(b, 0, b.length, reject);
            boolean disabled = withVectorDisabled(
                    () -> JqValues.strictValidate(b, 0, b.length, reject));
            assertEquals(expected[i], enabled, "enabled mismatch for case " + i);
            assertEquals(expected[i], disabled, "disabled mismatch for case " + i);
        }
    }

    // ------------------------------------------------------------------
    // Registration and toggle
    // ------------------------------------------------------------------

    @Test
    void loadIntLiteralsAndSwarScalarStringBoundaries() {
        // Exact valid literals at EOF and inside containers
        for (String valid : new String[] {"true", "false", "null", "[true,false,null]", "{\"a\":true,\"b\":false,\"c\":null}"}) {
            byte[] b = utf8(valid);
            assertTrue(kernel.validate(b, 0, b.length, 64), "valid: " + valid);
        }
        // Truncated and near-miss literals must be rejected cleanly without AIOOBE
        for (String bad : new String[] {
                "t", "tr", "tru", "trux", "trueX",
                "f", "fa", "fal", "fals", "falsx", "falseX",
                "n", "nu", "nul", "nulx", "nullX",
                "[tru]", "[fals]", "[nul]", "{\"a\":trux}", "{\"a\":falsx}", "{\"a\":nulx}"
        }) {
            byte[] b = utf8(bad);
            assertFalse(kernel.validate(b, 0, b.length, 64), "must reject: " + bad);
        }
        // 3-way SWAR validateStringScalar (quote, backslash, non-ASCII in same 8B word across lanes 0..7)
        for (int len = 0; len <= 10; len++) {
            String pad = "a".repeat(len);
            String[] validStrings = {
                    "\"" + pad + "é\"",
                    "\"" + pad + "\\n" + pad + "\"",
                    "\"" + pad + "é\\n\"",
                    "\"" + pad + "\\né\"",
                    "\"" + pad + "😀" + pad + "\""
            };
            for (String s : validStrings) {
                byte[] b = utf8(s);
                assertEquals(b.length, VectorStrictValidateKernel.validateStringScalar(b, 0, b.length),
                        "scalar valid: " + s);
            }
            // Invalid escape and invalid UTF-8 byte after quote-less prefix
            byte[] badEsc = utf8("\"" + pad + "\\q\"");
            assertEquals(-1, VectorStrictValidateKernel.validateStringScalar(badEsc, 0, badEsc.length));
            byte[] badUtf8 = new byte[len + 3];
            badUtf8[0] = '"';
            java.util.Arrays.fill(badUtf8, 1, 1 + len, (byte) 'a');
            badUtf8[1 + len] = (byte) 0xFF;
            badUtf8[2 + len] = '"';
            assertEquals(-1, VectorStrictValidateKernel.validateStringScalar(badUtf8, 0, badUtf8.length));
        }
    }

    @Test
    void serviceLoaderRouteResolves() {
        var it = ServiceLoader.load(JsonStrictValidateKernel.class).iterator();
        assertTrue(it.hasNext(), "jjq-vector must register the strict kernel");
        JsonStrictValidateKernel loaded = it.next();
        assertNotNull(loaded);
        assertTrue(loaded instanceof VectorStrictValidateKernel);
    }

    @Test
    void disabledKernelIsReportedDisabled() {
        String previous = System.getProperty(VectorKernels.ENABLE_PROPERTY);
        try {
            System.setProperty(VectorKernels.ENABLE_PROPERTY, "false");
            VectorKernels.refreshEnabled();
            assertFalse(kernel.isEnabled());
        } finally {
            if (previous == null) {
                System.clearProperty(VectorKernels.ENABLE_PROPERTY);
            } else {
                System.setProperty(VectorKernels.ENABLE_PROPERTY, previous);
            }
            VectorKernels.refreshEnabled();
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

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
            assertFalse(kernel.validate(b, 0, b.length, MAX_DEPTH));
            assertFalse(JqValues.strictValidate(b, 0, b.length, TRUST_UNIQUE));
            assertFalse(withVectorDisabled(
                    () -> JqValues.strictValidate(b, 0, b.length, TRUST_UNIQUE)));
        }
        ParseOptions tinyScale = TRUST_UNIQUE.withMaxNumberScale(5);
        byte[] scaleBad = utf8(pad + ",\"v\":1e6}");
        assertFalse(kernel.validate(scaleBad, 0, scaleBad.length, MAX_DEPTH,
                tinyScale.maxNumberLength(), tinyScale.maxNumberScale()));
        assertFalse(JqValues.strictValidate(scaleBad, 0, scaleBad.length, tinyScale));
        assertFalse(withVectorDisabled(
                () -> JqValues.strictValidate(scaleBad, 0, scaleBad.length, tinyScale)));
        byte[] ok = utf8(pad + ",\"v\":1e5}");
        assertTrue(JqValues.strictValidate(ok, 0, ok.length, tinyScale));
    }

    @Test
    void multiDotNumberSplitAcrossBlockBoundariesRejected() {
        // Sweep every block residue so `1.2` lands in block N (with `,`/`:` earlier
        // in block N) and `.3` lands in block N+1.
        for (int pad = 0; pad <= 2 * STEP + 4; pad++) {
            String p = "p".repeat(pad);
            String bad = "{\"k0\":\"v0\",\"k1\":\"v1\",\"pad\":\"" + p
                    + "\",\"a\":1,\"b\":1.2.3,\"c\":4,\"d\":5,\"e\":6,\"f\":7}";
            byte[] bytes = utf8(bad);
            assertFalse(kernel.validate(bytes, 0, bytes.length, MAX_DEPTH),
                    "multi-dot number accepted at pad=" + pad);
            assertFalse(JqValues.strictValidate(bytes, 0, bytes.length, TRUST_UNIQUE),
                    "strictValidate accepted multi-dot number at pad=" + pad);
        }
    }

    @Test
    void lateEscapeUtf8AndStringOnlySmallNumberScaleStayValid() {
        // Long string with late escape / UTF-8 resumes at hit offset cleanly
        String longClean = "a".repeat(1024);
        byte[] lateEsc = utf8("{\"s\":\"" + longClean + "\\nend\"}");
        assertTrue(kernel.validate(lateEsc, 0, lateEsc.length, MAX_DEPTH));
        assertTrue(JqValues.strictValidate(lateEsc, 0, lateEsc.length, TRUST_UNIQUE));

        byte[] lateBadEsc = utf8("{\"s\":\"" + longClean + "\\z\"}");
        assertFalse(kernel.validate(lateBadEsc, 0, lateBadEsc.length, MAX_DEPTH));

        byte[] lateUtf8 = utf8("{\"s\":\"" + longClean + "caf\u00e9\"}");
        assertTrue(kernel.validate(lateUtf8, 0, lateUtf8.length, MAX_DEPTH));

        // VectorStringValidateKernel.findQuoteOrBackslash returns exact ~backslashPos
        VectorStringValidateKernel sk = new VectorStringValidateKernel();
        int slashPos = 6 + 1024;
        assertEquals(~slashPos, sk.findQuoteOrBackslash(lateEsc, 6, lateEsc.length));
        assertEquals(lateUtf8.length - 1, sk.findQuoteOrBackslash(lateUtf8, 6, lateUtf8.length));

        // Pure string-only object stays valid under small maxNumberScale while oversized numbers fail
        ParseOptions tinyScale = TRUST_UNIQUE.withMaxNumberScale(2);
        byte[] strOnly = utf8("{\"k0\":\"" + "x".repeat(200) + "\",\"k1\":\"" + "y".repeat(200) + "\"}");
        assertTrue(kernel.validate(strOnly, 0, strOnly.length, MAX_DEPTH, -1, 2));
        assertTrue(JqValues.strictValidate(strOnly, 0, strOnly.length, tinyScale));
        byte[] badScaleAfterStrings = utf8("{\"k0\":\"" + "x".repeat(200) + "\",\"n\":1.234}");
        assertFalse(kernel.validate(badScaleAfterStrings, 0, badScaleAfterStrings.length, MAX_DEPTH, -1, 2));
        assertFalse(JqValues.strictValidate(badScaleAfterStrings, 0, badScaleAfterStrings.length, tinyScale));
    }

    @Test
    void enforcesMaxStringLengthAndMaxKeyLengthAcrossSimdAndScalarPaths() {
        // Cross-block string value in string-only KV run (> STEP = 64 bytes)
        String longValOk = "v".repeat(120);
        String longValTooBig = "v".repeat(121);
        byte[] strOk = utf8("{\"k0\":\"a\",\"k1\":\"b\",\"k2\":\"" + longValOk + "\",\"k3\":\"c\",\"k4\":\"d\"}");
        byte[] strBad = utf8("{\"k0\":\"a\",\"k1\":\"b\",\"k2\":\"" + longValTooBig + "\",\"k3\":\"c\",\"k4\":\"d\"}");
        assertTrue(kernel.validate(strOk, 0, strOk.length, MAX_DEPTH, -1, -1, 120, 100));
        assertFalse(kernel.validate(strBad, 0, strBad.length, MAX_DEPTH, -1, -1, 120, 100));
        assertTrue(JqValues.strictValidate(strOk, 0, strOk.length, TRUST_UNIQUE.withMaxStringLength(120)));
        assertFalse(JqValues.strictValidate(strBad, 0, strBad.length, TRUST_UNIQUE.withMaxStringLength(120)));

        // Cross-block object key in string-only KV run
        String longKeyOk = "k".repeat(90);
        String longKeyTooBig = "k".repeat(91);
        byte[] keyOk = utf8("{\"a\":\"1\",\"b\":\"2\",\"" + longKeyOk + "\":\"3\",\"c\":\"4\"}");
        byte[] keyBad = utf8("{\"a\":\"1\",\"b\":\"2\",\"" + longKeyTooBig + "\":\"3\",\"c\":\"4\"}");
        assertTrue(kernel.validate(keyOk, 0, keyOk.length, MAX_DEPTH, -1, -1, 200, 90));
        assertFalse(kernel.validate(keyBad, 0, keyBad.length, MAX_DEPTH, -1, -1, 200, 90));
        assertTrue(JqValues.strictValidate(keyOk, 0, keyOk.length, TRUST_UNIQUE.withMaxKeyLength(90)));
        assertFalse(JqValues.strictValidate(keyBad, 0, keyBad.length, TRUST_UNIQUE.withMaxKeyLength(90)));

        // Mixed numeric/string object with clean-close '}' right after cross-block string
        byte[] mixOk = utf8("{\"n\":1,\"m\":2,\"s\":\"" + "x".repeat(120) + "\"}");
        byte[] mixBad = utf8("{\"n\":1,\"m\":2,\"s\":\"" + "x".repeat(121) + "\"}");
        assertTrue(kernel.validate(mixOk, 0, mixOk.length, MAX_DEPTH, -1, -1, 120, 100));
        assertFalse(kernel.validate(mixBad, 0, mixBad.length, MAX_DEPTH, -1, -1, 120, 100));

        // Sub-block limits (< STEP) still enforced via general path
        byte[] smallOk = utf8("{\"ab\":\"1234\",\"cd\":\"5678\",\"ef\":\"9012\",\"gh\":\"3456\"}");
        byte[] smallBadStr = utf8("{\"ab\":\"1234\",\"cd\":\"56789\",\"ef\":\"9012\",\"gh\":\"3456\"}");
        byte[] smallBadKey = utf8("{\"ab\":\"1234\",\"cde\":\"5678\",\"ef\":\"9012\",\"gh\":\"3456\"}");
        assertTrue(kernel.validate(smallOk, 0, smallOk.length, MAX_DEPTH, -1, -1, 4, 2));
        assertFalse(kernel.validate(smallBadStr, 0, smallBadStr.length, MAX_DEPTH, -1, -1, 4, 2));
        assertFalse(kernel.validate(smallBadKey, 0, smallBadKey.length, MAX_DEPTH, -1, -1, 4, 2));
    }

    private interface BoolCall {
        boolean run();
    }

    private static boolean withVectorDisabled(BoolCall call) {
        String previous = System.getProperty(VectorKernels.ENABLE_PROPERTY);
        System.setProperty(VectorKernels.ENABLE_PROPERTY, "false");
        VectorKernels.refreshEnabled();
        try {
            return call.run();
        } finally {
            if (previous == null) {
                System.clearProperty(VectorKernels.ENABLE_PROPERTY);
            } else {
                System.setProperty(VectorKernels.ENABLE_PROPERTY, previous);
            }
            VectorKernels.refreshEnabled();
        }
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
