package io.hyperfoil.tools.jjq.value;

import io.hyperfoil.tools.jjq.JqProgram;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #211 Phase 4: strict on-demand extraction. The fast path is a gate —
 * every rejection falls back to {@code apply(JqValues.parseStrict(...))}, so
 * result and exception parity hold by construction. These tests pin the
 * gate's decisions and the end-to-end parity.
 */
class ApplyStrictTest {

    private static final ParseOptions TRUST_UNIQUE =
            ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
    private static final ParseOptions DEFAULTS = ParseOptions.defaults();

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------
    // Gate units: StrictByteValidator acceptance / rejection
    // ------------------------------------------------------------------

    private static void assertValid(String json) {
        byte[] b = utf8(json);
        assertTrue(StrictByteValidator.validate(b, 0, b.length, TRUST_UNIQUE), json);
    }

    private static void assertInvalid(String json) {
        byte[] b = utf8(json);
        assertFalse(StrictByteValidator.validate(b, 0, b.length, TRUST_UNIQUE), json);
    }

    @Test
    void validatorAcceptsValidDocuments() {
        assertValid("{}");
        assertValid("[]");
        assertValid("null");
        assertValid("true");
        assertValid("-0");
        assertValid("0");
        assertValid("123");
        assertValid("-12.5e+10");
        assertValid("{\"a\":1,\"b\":[true,null,\"x\\n\\u0041\"]}");
        assertValid("  [1, 2, {\"k\": \"}\"}]  ");
        assertValid("\"\\ud83d\\ude00\""); // paired surrogate escape
        assertValid("[[[[[[[1]]]]]]]");
        // Duplicate keys are a policy question, not grammar: gate accepts.
        assertValid("{\"a\":1,\"a\":2}");
    }

    @Test
    void validatorRejectsEachStrictErrorClass() {
        // UTF-8
        assertFalse(StrictByteValidator.validate(
                new byte[]{(byte) 0xC3, 0x28}, 0, 2, TRUST_UNIQUE)); // bad 2-byte seq
        // Literals
        assertInvalid("tru");
        assertInvalid("truex");
        assertInvalid("falsee");
        assertInvalid("nul");
        // Numbers
        assertInvalid("-");
        assertInvalid("01");
        assertInvalid("1.");
        assertInvalid("1e");
        assertInvalid("1e+");
        assertInvalid(".5");
        assertInvalid("+1");
        assertInvalid("NaN");
        assertInvalid("Infinity");
        assertInvalid("-Infinity");
        // Strings / escapes
        assertInvalid("\"unterminated");
        assertInvalid("\"bad\\xescape\"");
        assertInvalid("\"bad\\u00zz\"");
        assertInvalid("\"\\u00\"");
        assertInvalid("\"\\ud800\"");      // unpaired high
        assertInvalid("\"\\udc00\"");      // unpaired low
        assertInvalid("\"\\ud800x\"");     // high not followed by low escape
        assertInvalid("\"\\ud800\\u0041\""); // high followed by non-low escape
        // Objects
        assertInvalid("{");
        assertInvalid("{]");
        assertInvalid("{a:1}");
        assertInvalid("{\"a\" 1}");
        assertInvalid("{\"a\":1 \"b\":2}");
        assertInvalid("{\"a\":1,}");
        assertInvalid("{\"a\":1");
        // Arrays
        assertInvalid("[");
        assertInvalid("[1,2");
        assertInvalid("[1 2]");
        assertInvalid("[1,]");
        assertInvalid("[,1]");
        // Trailing content
        assertInvalid("1 2");
        assertInvalid("{} x");
        assertInvalid("null garbage");
    }

    @Test
    void validatorDepthLimitMirrorsOptions() {
        String deep = "[".repeat(100) + "]".repeat(100);
        byte[] b = utf8(deep);
        assertTrue(StrictByteValidator.validate(b, 0, b.length,
                ParseOptions.defaults().withMaxDepth(100)));
        assertFalse(StrictByteValidator.validate(b, 0, b.length,
                ParseOptions.defaults().withMaxDepth(99)));
    }

    // ------------------------------------------------------------------
    // End-to-end parity: applyStrict == apply(parseStrict(...))
    // ------------------------------------------------------------------

    private static void assertStrictParity(String expr, String json, ParseOptions options) {
        JqProgram prog = JqProgram.compile(expr);
        byte[] bytes = utf8(json);
        JqValue expected = prog.apply(JqValues.parseStrict(bytes, options));
        JqValue actual = prog.applyStrict(bytes, options);
        assertEquals(expected, actual, "Value mismatch for expr: " + expr);
        assertEquals(expected.toJsonString(), actual.toJsonString(), "JSON mismatch for expr: " + expr);
    }

    private static void assertStrictErrorParity(String expr, String json, ParseOptions options) {
        JqProgram prog = JqProgram.compile(expr);
        byte[] bytes = utf8(json);
        IllegalArgumentException eager = assertThrows(IllegalArgumentException.class,
                () -> prog.apply(JqValues.parseStrict(bytes, options)));
        IllegalArgumentException actual = assertThrows(IllegalArgumentException.class,
                () -> prog.applyStrict(bytes, options));
        assertEquals(eager.getMessage(), actual.getMessage(), "Error mismatch for expr: " + expr);
    }

    @Test
    void strictParityAcrossShapesUnderTrustUnique() {
        String json = "{"
                + "\"user\":\"alice\",\"n\":42,\"f\":-3.5e2,"
                + "\"items\":[{\"id\":1,\"meta\":{\"score\":10}},null,{\"id\":3}],"
                + "\"cfg\":{\"build\":\"b1\",\"kernel\":\"k1\"},"
                + "\"target\":\"real\","
                + "\"esc\":\"a\\\"b\\\\c\\u0041\\ud83d\\ude00\""
                + "}";
        assertStrictParity(".user", json, TRUST_UNIQUE);
        assertStrictParity(".items[0].meta.score", json, TRUST_UNIQUE);
        assertStrictParity("[.items[] | .id]", json, TRUST_UNIQUE);
        assertStrictParity(".cfg | {build, kernel}", json, TRUST_UNIQUE);
        assertStrictParity("{user, n, f}", json, TRUST_UNIQUE);
        assertStrictParity(".esc", json, TRUST_UNIQUE);
        assertStrictParity(".missing.deep", json, TRUST_UNIQUE);
    }

    @Test
    void strictParityUnderDefaultRejectPolicy() {
        String json = "{\"a\":1,\"b\":[2,3]}";
        assertStrictParity(".a", json, DEFAULTS);
        assertStrictParity("[.b[]]", json, DEFAULTS);
        // Duplicate under REJECT: identical exception via fallback.
        assertStrictErrorParity(".a", "{\"a\":1,\"a\":2}", DEFAULTS);
    }

    @Test
    void strictDuplicateKeysUnderTrustUniqueMatchLenientOrder() {
        // TRUST_UNIQUE keeps both entries; first-match extraction must agree
        // with JqObject.get's first-match semantics.
        String json = "{\"a\":1,\"a\":2,\"b\":[{\"a\":\"x\",\"a\":\"y\"}]}";
        assertStrictParity(".a", json, TRUST_UNIQUE);
        assertStrictParity("[.b[] | .a]", json, TRUST_UNIQUE);
    }

    @Test
    void strictErrorParityOnInvalidDocuments() {
        // Invalid docs: the gate fails, the fallback throws the exact error.
        String[] bad = {
                "{\"user\":\"alice\",\"broken\":",
                "{\"a\":tru}",
                "{\"a\":01}",
                "[1,2",
                "{\"a\":\"\\ud800\"}",
                "{\"a\":1} trailing",
                "{\"a\":1 \"b\":2}",
        };
        for (String json : bad) {
            assertStrictErrorParity(".a", json, TRUST_UNIQUE);
        }
    }

    // ------------------------------------------------------------------
    // Upfront policy checks: region overload, gate, and end-to-end parity
    // ------------------------------------------------------------------

    @Test
    void regionStrictParseValidatesUtf8LikeWholeArray() {
        byte[] b = {'"', (byte) 0xFF, '"'};
        IllegalArgumentException whole = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(b, TRUST_UNIQUE));
        IllegalArgumentException region = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(b, 0, b.length, TRUST_UNIQUE));
        assertEquals(whole.getMessage(), region.getMessage());
        // Positions are region-relative: the same doc nested after padding
        // reports the same column.
        byte[] padded = new byte[b.length + 2];
        padded[0] = ' ';
        padded[1] = ' ';
        System.arraycopy(b, 0, padded, 2, b.length);
        IllegalArgumentException shifted = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(padded, 2, b.length, TRUST_UNIQUE));
        assertEquals(whole.getMessage(), shifted.getMessage());
    }

    @Test
    void regionStrictParseAppliesNulPolicyLikeWholeArray() {
        byte[] b = {'{', '"', 'k', '"', ':', '"', 'v', 0, '"', '}'};
        ParseOptions reject = TRUST_UNIQUE.withNulPolicy(ParseOptions.NulPolicy.REJECT);
        IllegalArgumentException whole = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(b, reject));
        IllegalArgumentException region = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(b, 0, b.length, reject));
        assertEquals(whole.getMessage(), region.getMessage());
        // Default ALLOW policy still binds the NUL like any content.
        assertNotNull(JqValues.parseStrict(b, 0, b.length, TRUST_UNIQUE));
    }

    @Test
    void validatorDeclinesNulOnlyUnderRejectPolicy() {
        byte[] b = {'{', '"', 'k', '"', ':', '"', 'v', 0, '"', '}'};
        // Default ALLOW: grammar-only, NUL is string content — gate accepts.
        assertTrue(StrictByteValidator.validate(b, 0, b.length, TRUST_UNIQUE));
        // REJECT: any NUL in the region declines so the full parse
        // applies the policy with its exact positioned error.
        assertFalse(StrictByteValidator.validate(b, 0, b.length,
                TRUST_UNIQUE.withNulPolicy(ParseOptions.NulPolicy.REJECT)));
    }

    @Test
    void strictParityUnderNulRejectPolicy() {
        ParseOptions reject = TRUST_UNIQUE.withNulPolicy(ParseOptions.NulPolicy.REJECT);
        // Gate declines; the region fallback throws the exact whole-array
        // error, for both the fast-path and eager compositions.
        assertStrictErrorParity(".k", "{\"k\":\"v\u0000\"}", reject);
        // Default policy: the NUL is content and the fast path still engages.
        assertStrictParity(".k", "{\"k\":\"v\u0000\"}", TRUST_UNIQUE);

        // Larger (>= 64 B) docs hitting the 32-byte SWAR path in validateNoNul:
        // clean compact, clean pretty-printed, clean UTF-8, NUL near tail, and
        // bad UTF-8 + NUL (UTF-8 error precedence preserved via fallback).
        String cleanCompact = "{\"a\":\"0123456789abcdef0123456789abcdef\",\"b\":\"0123456789abcdef0123456789abcdef\",\"k\":\"ok\"}";
        assertTrue(StrictByteValidator.validate(utf8(cleanCompact), 0, utf8(cleanCompact).length, reject));
        assertStrictParity(".k", cleanCompact, reject);

        String cleanPretty = "{\n  \"a\": \"0123456789abcdef0123456789abcdef\",\n  \"b\": \"café 😀 0123456789abcdef\",\n  \"k\": \"ok\"\n}";
        assertTrue(StrictByteValidator.validate(utf8(cleanPretty), 0, utf8(cleanPretty).length, reject));
        assertStrictParity(".k", cleanPretty, reject);

        String tailNul = "{\"a\":\"0123456789abcdef0123456789abcdef\",\"b\":\"0123456789abcdef0123456789abcdef\",\"k\":\"v\u0000\"}";
        assertFalse(StrictByteValidator.validate(utf8(tailNul), 0, utf8(tailNul).length, reject));
        assertStrictErrorParity(".k", tailNul, reject);

        // NUL before bad UTF-8 (>64B): gate declines, fallback reports invalid UTF-8 first.
        byte[] nulAndBadUtf8 = utf8("{\"a\":\"0123456789abcdef\u0000123456789abcdef\",\"b\":\"0123456789abcdef0123456789abcdef\",\"k\":\"X\"}");
        nulAndBadUtf8[nulAndBadUtf8.length - 3] = (byte) 0xFF;
        assertFalse(StrictByteValidator.validate(nulAndBadUtf8, 0, nulAndBadUtf8.length, reject));
        JqProgram prog = JqProgram.compile(".k");
        IllegalArgumentException eager = assertThrows(IllegalArgumentException.class,
                () -> prog.apply(JqValues.parseStrict(nulAndBadUtf8, reject)));
        IllegalArgumentException actual = assertThrows(IllegalArgumentException.class,
                () -> prog.applyStrict(nulAndBadUtf8, reject));
        assertEquals(eager.getMessage(), actual.getMessage());
    }

    @Test
    void applyStrictReportsInvalidUtf8Exactly() {
        byte[] b = {'{', '"', 'k', '"', ':', '"', (byte) 0xFF, '"', '}'};
        JqProgram prog = JqProgram.compile(".k");
        IllegalArgumentException eager = assertThrows(IllegalArgumentException.class,
                () -> prog.apply(JqValues.parseStrict(b, TRUST_UNIQUE)));
        IllegalArgumentException onDemand = assertThrows(IllegalArgumentException.class,
                () -> prog.applyStrict(b, TRUST_UNIQUE));
        assertEquals(eager.getMessage(), onDemand.getMessage());
    }

    @Test
    void strictNonZeroSliceAndEmptyInput() {
        JqProgram prog = JqProgram.compile(".user");
        byte[] payload = utf8("{\"user\":\"alice\",\"n\":1}");
        byte[] padded = ("GARBAGE" + "{\"user\":\"alice\",\"n\":1}" + "TAIL").getBytes(StandardCharsets.UTF_8);
        int payloadLen = payload.length;
        assertEquals(((JqObject) JqValues.parseStrict(payload, TRUST_UNIQUE)).get("user"),
                prog.applyStrict(padded, 7, payloadLen, TRUST_UNIQUE));

        // Empty and whitespace-only bind JqNull like parseStrict.
        assertEquals(prog.apply(JqValues.parseStrict(utf8(""), TRUST_UNIQUE)),
                prog.applyStrict(utf8(""), TRUST_UNIQUE));
        assertEquals(prog.apply(JqValues.parseStrict(utf8("  "), TRUST_UNIQUE)),
                prog.applyStrict(utf8("  "), TRUST_UNIQUE));
    }

    @Test
    void productionAndTwitterFixturesStrictParity() throws Exception {
        Path benchData = Path.of("../jjq-benchmark/src/main/resources/benchmark-data");
        Path prod = benchData.resolve("production-upload-14mb.json");
        if (Files.exists(prod)) {
            byte[] prodBytes = Files.readAllBytes(prod);
            String[] prodExprs = {
                ".user",
                ".autobench_workload.data[0].results.autobench_results",
                "[.stressng_workload.data[] | .sample_uuid]",
                "[.autobench_workload.data[0].pcp_time_series[] | .[\"mem.util.used\"]]",
                "{user, uuid, run_id, start_time, end_time}",
                ".rhivos_config | {build, model, kernel, architecture}"
            };
            for (String expr : prodExprs) {
                JqProgram p = JqProgram.compile(expr);
                JqValue expected = p.apply(JqValues.parseStrict(prodBytes, TRUST_UNIQUE));
                JqValue actual = p.applyStrict(prodBytes, TRUST_UNIQUE);
                assertEquals(expected, actual, "Prod strict parity failed for: " + expr);
                assertEquals(expected.toJsonString(), actual.toJsonString(),
                        "Prod strict JSON parity failed for: " + expr);
            }
        }
        Path twitter = benchData.resolve("twitter.json");
        if (Files.exists(twitter)) {
            byte[] twBytes = Files.readAllBytes(twitter);
            JqProgram p = JqProgram.compile(".search_metadata.count");
            JqValue expected = p.apply(JqValues.parseStrict(twBytes, TRUST_UNIQUE));
            JqValue actual = p.applyStrict(twBytes, TRUST_UNIQUE);
            assertEquals(expected, actual, "Twitter strict parity failed");
        }
    }

    @Test
    void trailingContentErrorOfARegionMatchesTheSameDocumentParsedAlone() {
        byte[] doc = " {} x".getBytes(StandardCharsets.UTF_8);
        byte[] padded = "LEFT {} xRIGHT".getBytes(StandardCharsets.UTF_8);
        IllegalArgumentException alone = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(doc));
        IllegalArgumentException region = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(padded, 4, doc.length, ParseOptions.defaults()));
        assertEquals(alone.getMessage(), region.getMessage());
    }

    // ------------------------------------------------------------------
    // Single-walk strict extraction (issue #341)
    // ------------------------------------------------------------------

    private static void assertAllStrictApisParity(String expr, String json, ParseOptions options) {
        JqProgram prog = JqProgram.compile(expr);
        byte[] bytes = utf8(json);
        JqValue expected = prog.apply(JqValues.parseStrict(bytes, options));
        String expectedJson = expected.toJsonString();

        // applyStrict
        JqValue actual = prog.applyStrict(bytes, options);
        assertEquals(expected, actual, "applyStrict value mismatch for: " + expr);
        assertEquals(expectedJson, actual.toJsonString(), "applyStrict JSON mismatch for: " + expr);

        // applyAllStrict
        java.util.List<JqValue> allActual = prog.applyAllStrict(bytes, options);
        assertEquals(java.util.List.of(expected), allActual, "applyAllStrict mismatch for: " + expr);

        // applyStrictToBytes (fresh buffer + slice + appending to non-empty ByteOutput)
        assertEquals(expectedJson,
                new String(prog.applyStrictToBytes(bytes, options), StandardCharsets.UTF_8),
                "applyStrictToBytes mismatch for: " + expr);
        byte[] padded = ("PAD" + json + "END").getBytes(StandardCharsets.UTF_8);
        assertEquals(expectedJson,
                new String(prog.applyStrictToBytes(padded, 3, bytes.length, options), StandardCharsets.UTF_8),
                "applyStrictToBytes slice mismatch for: " + expr);
        assertEquals(expected, prog.applyStrict(padded, 3, bytes.length, options),
                "applyStrict slice mismatch for: " + expr);

        ByteOutput appended = new ByteOutput(64);
        appended.writeBytes(utf8("0"));
        prog.applyStrictToBytes(bytes, options, appended);
        assertEquals("0\n" + expectedJson,
                new String(appended.toByteArray(), StandardCharsets.UTF_8),
                "applyStrictToBytes append mismatch for: " + expr);
    }

    @Test
    void singleWalkStrictNestedProjectionsAndSharedPaths() {
        String apiNoMessage = "{\"model\":\"m-1\",\"content\":["
                + "{\"type\":\"text\",\"text\":\"prose with \\\"quotes\\\" and \\n escapes\"},"
                + "{\"type\":\"text\",\"text\":\"unicode café 日本語 😀\"}"
                + "],\"usage\":{\"input\":12,\"output\":34}}";
        String apiWithMessage = "{\"message\":{\"model\":\"m-2\",\"content\":[\"hello\"],"
                + "\"usage\":{\"input\":5,\"output\":9}},\"extra\":\"ignored\"}";
        String apiNullMessage = "{\"model\":\"m-3\",\"message\":null,\"usage\":{\"input\":1}}";
        String apiMulti = "{\"model\":\"m-4\",\"items\":[\"a\",\"b\",\"c\",\"d\"],"
                + "\"message\":{\"model\":\"m-5\",\"usage\":{\"input\":7,\"output\":8}},"
                + "\"usage\":{\"input\":10,\"output\":20},\"\":\"empty-key\","
                + "\"" + "k".repeat(70) + "\":\"long-key\"}";

        String query341 = "{model, m: .message.model, usage, mu: .message.usage}";
        assertAllStrictApisParity(query341, apiNoMessage, TRUST_UNIQUE);
        assertAllStrictApisParity(query341, apiWithMessage, TRUST_UNIQUE);
        assertAllStrictApisParity(query341, apiNullMessage, TRUST_UNIQUE);
        assertAllStrictApisParity(query341, apiMulti, TRUST_UNIQUE);

        // Parent + child both captured, duplicate source slot, nested output, array indices out-of-order
        assertAllStrictApisParity("{msg: .message, m: .message.model, u: .message.usage}",
                apiWithMessage, TRUST_UNIQUE);
        assertAllStrictApisParity("{msg: .message, m: .message.model}",
                apiNullMessage, TRUST_UNIQUE);
        assertAllStrictApisParity("{a: .model, b: .model, c: \"lit\", n: 42}",
                apiMulti, TRUST_UNIQUE);
        assertAllStrictApisParity("{meta: {model, in: .usage.input}, arr: [.items[2], .items[0], .items[9], \"end\"], eo: {}, ea: []}",
                apiMulti, TRUST_UNIQUE);
        assertAllStrictApisParity(".message | {model, in: .usage.input}", apiWithMessage, TRUST_UNIQUE);
        assertAllStrictApisParity(".message | {model, in: .usage.input}", apiNoMessage, TRUST_UNIQUE);
        assertAllStrictApisParity(".message | {model, in: .usage.input}", apiNullMessage, TRUST_UNIQUE);
        assertAllStrictApisParity("{self: ., m: .model}", apiNoMessage, TRUST_UNIQUE);
        assertAllStrictApisParity(".[\"\"]", apiMulti, TRUST_UNIQUE);
        assertAllStrictApisParity(".[\"" + "k".repeat(70) + "\"]", apiMulti, TRUST_UNIQUE);

        // Escaped key at active trie node declines cleanly to parseStrict; escaped tail key stays valid
        assertAllStrictApisParity(query341,
                "{\"\\u006dodel\":\"m-esc\",\"usage\":{\"input\":1}}", TRUST_UNIQUE);
        assertAllStrictApisParity("{model, usage}",
                "{\"model\":\"m-1\",\"usage\":1,\"\\u0078\":\"tail-esc\"}", TRUST_UNIQUE);

        // Duplicate keys under TRUST_UNIQUE keep first-match semantics on nested objects too
        assertAllStrictApisParity(query341,
                "{\"message\":{\"model\":\"first\",\"usage\":1},\"message\":{\"model\":\"second\",\"usage\":2}}",
                TRUST_UNIQUE);

        // Array index on null root/intermediate
        assertAllStrictApisParity(".items[0]", "{\"items\":null}", TRUST_UNIQUE);
        assertAllStrictApisParity(".[1]", "null", TRUST_UNIQUE);
    }

    @Test
    void singleWalkStrictTypeErrorsAndMalformedInputParity() throws Exception {
        String query341 = "{model, m: .message.model, usage, mu: .message.usage}";
        JqProgram prog = JqProgram.compile(query341);

        // Non-object intermediate -> exact jq error parity
        for (String badType : new String[]{
                "{\"model\":\"m-1\",\"message\":42,\"usage\":1}",
                "{\"model\":\"m-1\",\"message\":[1,2],\"usage\":1}",
                "{\"model\":\"m-1\",\"message\":\"str\",\"usage\":1}",
                "[1,2,3]"
        }) {
            byte[] b = utf8(badType);
            RuntimeException eager = assertThrows(RuntimeException.class,
                    () -> prog.apply(JqValues.parseStrict(b, TRUST_UNIQUE)));
            RuntimeException actual = assertThrows(RuntimeException.class,
                    () -> prog.applyStrict(b, TRUST_UNIQUE));
            assertEquals(eager.getClass(), actual.getClass(), "Exception type mismatch for: " + badType);
            assertEquals(eager.getMessage(), actual.getMessage(), "Exception message mismatch for: " + badType);
        }

        // Prefix type error even when projection body only has literals
        JqProgram litAfterPrefix = JqProgram.compile(".a.b | {k: 1}");
        byte[] prefixBad = utf8("{\"a\":42}");
        RuntimeException eagerPrefix = assertThrows(RuntimeException.class,
                () -> litAfterPrefix.apply(JqValues.parseStrict(prefixBad, TRUST_UNIQUE)));
        RuntimeException actualPrefix = assertThrows(RuntimeException.class,
                () -> litAfterPrefix.applyStrict(prefixBad, TRUST_UNIQUE));
        assertEquals(eagerPrefix.getClass(), actualPrefix.getClass());
        assertEquals(eagerPrefix.getMessage(), actualPrefix.getMessage());
        assertAllStrictApisParity(".a.b | {k: 1}", "{\"a\":{\"b\":42}}", TRUST_UNIQUE);
        assertAllStrictApisParity(".a.b | {k: 1}", "{}", TRUST_UNIQUE);

        // Malformed JSON AFTER all target keys matched (and after a type-mismatch intermediate)
        for (String malformed : new String[]{
                "{\"model\":\"m-1\",\"usage\":1,\"broken\":}",
                "{\"model\":\"m-1\",\"usage\":1,}",
                "{\"model\":\"m-1\",\"message\":42,\"broken\":",
                "{\"model\":\"m-1\",\"content\":\"\\ud800\",\"usage\":1}",
                "{\"model\":\"m-1\",\"usage\":1} trailing",
                "[1,2,]"
        }) {
            String expr = malformed.startsWith("[") ? ".[0]" : query341;
            assertStrictErrorParity(expr, malformed, TRUST_UNIQUE);
            // applyStrictToBytes must also throw identically and leave ByteOutput untouched
            JqProgram p = JqProgram.compile(expr);
            ByteOutput out = new ByteOutput(32);
            out.writeBytes(utf8("keep"));
            assertThrows(IllegalArgumentException.class,
                    () -> p.applyStrictToBytes(utf8(malformed), TRUST_UNIQUE, out));
            assertEquals("keep", new String(out.toByteArray(), StandardCharsets.UTF_8));
        }

        // Lone surrogate REPLACE policy works through fallback
        ParseOptions replaceTrust = TRUST_UNIQUE.withLoneSurrogatePolicy(
                ParseOptions.LoneSurrogatePolicy.REPLACE);
        assertAllStrictApisParity(query341,
                "{\"model\":\"m-1\",\"content\":\"\\ud800\",\"usage\":{\"input\":1}}", replaceTrust);

        // Streaming applyStreamStrict under TRUST_UNIQUE
        String ndjson = "{\"model\":\"m-1\",\"usage\":1}\n{\"message\":{\"model\":\"m-2\"},\"usage\":2}\n";
        java.util.List<JqValue> streamed = new java.util.ArrayList<>();
        prog.applyStreamStrict(new java.io.ByteArrayInputStream(utf8(ndjson)), TRUST_UNIQUE, streamed::add);
        assertEquals(2, streamed.size());
        assertEquals("{\"model\":\"m-1\",\"m\":null,\"usage\":1,\"mu\":null}", streamed.get(0).toJsonString());
        assertEquals("{\"model\":null,\"m\":\"m-2\",\"usage\":2,\"mu\":null}", streamed.get(1).toJsonString());
    }

    @Test
    void strictExtractPlanDeclinesUnsupportedConstructs() {
        assertNotNull(StrictExtractPlan.compile(
                io.hyperfoil.tools.jjq.parser.Parser.parse("{model, m: .message.model, usage, mu: .message.usage}")));
        assertNotNull(StrictExtractPlan.compile(
                io.hyperfoil.tools.jjq.parser.Parser.parse(".items[0].name")));
        assertNull(StrictExtractPlan.compile(
                io.hyperfoil.tools.jjq.parser.Parser.parse(".")));
        assertNull(StrictExtractPlan.compile(
                io.hyperfoil.tools.jjq.parser.Parser.parse("{m: .message?.model}")));
        assertNull(StrictExtractPlan.compile(
                io.hyperfoil.tools.jjq.parser.Parser.parse("[.items[] | .id]")));
        assertNull(StrictExtractPlan.compile(
                io.hyperfoil.tools.jjq.parser.Parser.parse("{a: .x, a: .y}")));
        assertNull(StrictExtractPlan.compile(
                io.hyperfoil.tools.jjq.parser.Parser.parse("{a: .x, b: .[0]}")));
        assertNull(StrictExtractPlan.compile(
                io.hyperfoil.tools.jjq.parser.Parser.parse(".[-1]")));
    }

    // ------------------------------------------------------------------
    // Tree-free DuplicatePolicy.REJECT (issue #342)
    // ------------------------------------------------------------------

    @Test
    void validatorRejectModeChecksDuplicatesAcrossAllKeyLengthsAndWidths() {
        // Unique objects accepted by gate under REJECT
        assertTrue(StrictByteValidator.validate(utf8("{\"a\":1,\"b\":2,\"c\":3}"), 0, 19, DEFAULTS));
        assertFalse(StrictByteValidator.validate(utf8("{\"a\":1,\"a\":2}"), 0, 13, DEFAULTS));
        // Escaped key declines so full strict parser resolves decoded duplicates
        assertFalse(StrictByteValidator.validate(utf8("{\"a\":1,\"\\u0061\":2}"), 0, 18, DEFAULTS));
        assertFalse(StrictByteValidator.validate(utf8("{\"a\":1,\"\\u0062\":2}"), 0, 18, DEFAULTS));

        // Key-length boundary sweep (0..17, 64): ensures SWAR and scalar-tail hashes match
        // bit-for-bit when the second occurrence lands within 7 bytes of buffer end.
        int[] lengths = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 15, 16, 17, 64};
        for (int len : lengths) {
            String k = "k".repeat(len);
            String dup = "{\"" + k + "\":1,\"" + k + "\":2}";
            byte[] dupBytes = utf8(dup);
            assertFalse(StrictByteValidator.validate(dupBytes, 0, dupBytes.length, DEFAULTS),
                    "Duplicate not caught for key len=" + len);
            assertStrictErrorParity(".x", dup, DEFAULTS);

            String k2 = len == 0 ? "a" : ("k".repeat(len - 1) + "z");
            String uniq = "{\"" + k + "\":1,\"" + k2 + "\":2}";
            byte[] uniqBytes = utf8(uniq);
            assertTrue(StrictByteValidator.validate(uniqBytes, 0, uniqBytes.length, DEFAULTS),
                    "Unique rejected for key len=" + len);
        }

        // Object width sweep crossing register (1..3), linear stack (4..16), and hash table (17..200)
        for (int width : new int[]{1, 2, 3, 4, 5, 15, 16, 17, 32, 33, 64, 127, 200}) {
            StringBuilder ok = new StringBuilder("{");
            for (int i = 0; i < width; i++) {
                if (i > 0) ok.append(',');
                ok.append("\"f").append(i).append("\":").append(i);
            }
            ok.append('}');
            byte[] okBytes = utf8(ok.toString());
            assertTrue(StrictByteValidator.validate(okBytes, 0, okBytes.length, DEFAULTS),
                    "Unique wide object rejected at width=" + width);
            assertAllStrictApisParity("{first: .f0, last: .f" + (width - 1) + "}",
                    ok.toString(), DEFAULTS);

            // Duplicate of first key appended at the very end
            String dupLast = ok.substring(0, ok.length() - 1) + ",\"f0\":999}";
            byte[] dupLastBytes = utf8(dupLast);
            assertFalse(StrictByteValidator.validate(dupLastBytes, 0, dupLastBytes.length, DEFAULTS),
                    "Duplicate at end not caught at width=" + width);
            assertStrictErrorParity(".f0", dupLast, DEFAULTS);
            assertStrictErrorParity("{first: .f0, last: .f" + (width - 1) + "}", dupLast, DEFAULTS);
        }
    }

    @Test
    void rejectModeNestedWideObjectsDeepObjectsAndParity() throws Exception {
        String query341 = "{model, m: .message.model, usage, mu: .message.usage}";

        // Sibling wide objects (reusing depth-indexed DupScratch tables) + nested wide object
        StringBuilder wideInner = new StringBuilder("{");
        for (int i = 0; i < 40; i++) {
            if (i > 0) wideInner.append(',');
            wideInner.append("\"k").append(i).append("\":").append(i);
        }
        wideInner.append('}');
        StringBuilder multiWide = new StringBuilder("{\"model\":\"m-1\",\"items\":[");
        for (int r = 0; r < 5; r++) {
            if (r > 0) multiWide.append(',');
            multiWide.append("{\"inner\":").append(wideInner).append(",\"n\":").append(r).append('}');
        }
        multiWide.append("],\"usage\":{\"input\":12,\"output\":34}}");
        assertAllStrictApisParity(query341, multiWide.toString(), DEFAULTS);
        assertStrictParity("[.items[] | .n]", multiWide.toString(), DEFAULTS);
        assertStrictParity(".items | length", multiWide.toString(), DEFAULTS);
        assertStrictParity("keys", multiWide.toString(), DEFAULTS);
        assertStrictParity("has(\"usage\")", multiWide.toString(), DEFAULTS);

        // Duplicate hidden inside a deep unmatched subtree after matched fields
        String deepDup = "{\"model\":\"m-1\",\"content\":[{\"type\":\"text\",\"text\":\"ok\"},"
                + "{\"type\":\"text\",\"text\":\"dup\",\"type\":\"again\"}],\"usage\":{\"output\":34}}";
        assertStrictErrorParity(query341, deepDup, DEFAULTS);
        assertStrictErrorParity(".usage", deepDup, DEFAULTS);
        assertStrictErrorParity("[.content[] | .type]", deepDup, DEFAULTS);

        // Duplicate occurring AFTER all trie target keys have already matched at the same level
        String tailDup1 = "{\"model\":\"m-1\",\"usage\":1,\"model\":\"m-2\"}";
        String tailDup2 = "{\"model\":\"m-1\",\"usage\":1,\"x\":1,\"x\":2}";
        assertStrictErrorParity("{model, usage}", tailDup1, DEFAULTS);
        assertStrictErrorParity("{model, usage}", tailDup2, DEFAULTS);

        // Escaped duplicate key inside unmatched subtree and at root
        assertStrictErrorParity(query341,
                "{\"model\":\"m-1\",\"content\":[{\"a\":1,\"\\u0061\":2}],\"usage\":1}", DEFAULTS);
        assertStrictErrorParity(query341,
                "{\"model\":\"m-1\",\"\\u006dodel\":\"m-2\",\"usage\":1}", DEFAULTS);

        // Escaped non-duplicate key still succeeds cleanly via fallback
        assertAllStrictApisParity(query341,
                "{\"model\":\"m-1\",\"content\":[{\"\\u0061\":1}],\"usage\":{\"input\":1}}", DEFAULTS);

        // Wide object nested deeper than DUP_TABLE_DEPTHS (depth 36)
        StringBuilder deepWide = new StringBuilder();
        for (int i = 0; i < 36; i++) deepWide.append("{\"n\":");
        deepWide.append(wideInner);
        for (int i = 0; i < 36; i++) deepWide.append('}');
        byte[] deepWideBytes = utf8(deepWide.toString());
        assertTrue(StrictByteValidator.validate(deepWideBytes, 0, deepWideBytes.length, DEFAULTS));
        assertStrictParity(".n.n.n | type", deepWide.toString(), DEFAULTS);

        // Lone-surrogate key REPLACE + REJECT parity (#337 interaction)
        ParseOptions replaceReject = ParseOptions.defaults()
                .withLoneSurrogatePolicy(ParseOptions.LoneSurrogatePolicy.REPLACE);
        assertStrictErrorParity(".a", "{\"\\ud800\":1,\"\\ud801\":2}", replaceReject);
        assertAllStrictApisParity("{a}", "{\"a\":1,\"\\ud800\":2}", replaceReject);

        // KEEP_LAST still keeps last value on duplicates
        ParseOptions keepLast = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        assertAllStrictApisParity("{model, usage}",
                "{\"model\":\"first\",\"usage\":1,\"model\":\"last\"}", keepLast);

        // Streaming applyStreamStrict & applyStreamStrictToBytes under default REJECT
        JqProgram prog = JqProgram.compile(query341);
        String ndjson = "{\"model\":\"m-1\",\"usage\":1}\n{\"message\":{\"model\":\"m-2\"},\"usage\":2}\n";
        java.util.List<JqValue> streamed = new java.util.ArrayList<>();
        prog.applyStreamStrict(new java.io.ByteArrayInputStream(utf8(ndjson)), DEFAULTS, streamed::add);
        assertEquals(2, streamed.size());
        assertEquals("{\"model\":\"m-1\",\"m\":null,\"usage\":1,\"mu\":null}", streamed.get(0).toJsonString());
        assertEquals("{\"model\":null,\"m\":\"m-2\",\"usage\":2,\"mu\":null}", streamed.get(1).toJsonString());

        ByteOutput streamOut = new ByteOutput(128);
        prog.applyStreamStrictToBytes(new java.io.ByteArrayInputStream(utf8(ndjson)), DEFAULTS, streamOut);
        assertEquals("{\"model\":\"m-1\",\"m\":null,\"usage\":1,\"mu\":null}\n"
                + "{\"model\":null,\"m\":\"m-2\",\"usage\":2,\"mu\":null}",
                new String(streamOut.toByteArray(), StandardCharsets.UTF_8));

        // Streaming rejects duplicate in second NDJSON record
        String badNdjson = "{\"model\":\"m-1\",\"usage\":1}\n{\"model\":\"m-2\",\"model\":\"dup\"}\n";
        assertThrows(IllegalArgumentException.class, () -> prog.applyStreamStrict(
                new java.io.ByteArrayInputStream(utf8(badNdjson)), DEFAULTS, v -> {}));
        assertThrows(IllegalArgumentException.class, () -> prog.applyStreamStrictToBytes(
                new java.io.ByteArrayInputStream(utf8(badNdjson)), DEFAULTS, new ByteOutput(64)));

        // Production 14 MB fixture (127-key objects) under default REJECT
        Path prod = Path.of("../jjq-benchmark/src/main/resources/benchmark-data/production-upload-14mb.json");
        if (Files.exists(prod)) {
            byte[] prodBytes = Files.readAllBytes(prod);
            for (String expr : new String[]{
                    ".user",
                    "{user, uuid, run_id}",
                    ".rhivos_config | {build, model, kernel, architecture}"
            }) {
                JqProgram p = JqProgram.compile(expr);
                JqValue expected = p.apply(JqValues.parseStrict(prodBytes, DEFAULTS));
                JqValue actual = p.applyStrict(prodBytes, DEFAULTS);
                assertEquals(expected, actual, "Prod REJECT parity failed for: " + expr);
            }
        }
    }

    @Test
    void rejectModeWideSchemaMismatchAtEveryTierCatchesDuplicates() {
        // First sibling establishes a 20-key schema at depth 2: k0..k19
        StringBuilder schema = new StringBuilder("{");
        for (int i = 0; i < 20; i++) {
            if (i > 0) schema.append(',');
            schema.append("\"k").append(i).append("\":").append(i);
        }
        schema.append('}');

        // Mismatch at counts 0, 1, 2, 3, 5, 16, 20 — both unique and duplicate!
        for (int divergeAt : new int[]{0, 1, 2, 3, 5, 16, 20}) {
            StringBuilder uniqSecond = new StringBuilder("{");
            for (int i = 0; i < divergeAt; i++) {
                if (i > 0) uniqSecond.append(',');
                uniqSecond.append("\"k").append(i).append("\":").append(i);
            }
            if (divergeAt > 0) uniqSecond.append(',');
            uniqSecond.append("\"other1\":1,\"other2\":2}");
            String uniqDoc = "[" + schema + "," + uniqSecond + "]";
            assertTrue(StrictByteValidator.validate(utf8(uniqDoc), 0, uniqDoc.length(), DEFAULTS),
                    "Unique mismatch rejected at divergeAt=" + divergeAt);
            assertAllStrictApisParity(".[0].k0", uniqDoc, DEFAULTS);

            if (divergeAt > 0) {
                // Duplicate k0 right at divergeAt
                StringBuilder dupAtDiverge = new StringBuilder("{");
                for (int i = 0; i < divergeAt; i++) {
                    if (i > 0) dupAtDiverge.append(',');
                    dupAtDiverge.append("\"k").append(i).append("\":").append(i);
                }
                dupAtDiverge.append(",\"k0\":999}");
                String dupDoc = "[" + schema + "," + dupAtDiverge + "]";
                assertFalse(StrictByteValidator.validate(utf8(dupDoc), 0, dupDoc.length(), DEFAULTS),
                        "Duplicate at divergeAt not caught: " + divergeAt);
                assertStrictErrorParity(".[0].k0", dupDoc, DEFAULTS);
            }
            // Duplicate after divergence
            String dupLater = "[" + schema + "," + uniqSecond.substring(0, uniqSecond.length() - 1)
                    + ",\"other1\":999}]";
            assertFalse(StrictByteValidator.validate(utf8(dupLater), 0, dupLater.length(), DEFAULTS),
                    "Duplicate after divergence not caught: " + divergeAt);
            assertStrictErrorParity(".[0].k0", dupLater, DEFAULTS);
        }

        // Prefix subset of previous wide schema (10 keys matching k0..k9)
        StringBuilder prefixOnly = new StringBuilder("{");
        for (int i = 0; i < 10; i++) {
            if (i > 0) prefixOnly.append(',');
            prefixOnly.append("\"k").append(i).append("\":").append(i);
        }
        prefixOnly.append('}');
        String subsetDoc = "[" + schema + "," + prefixOnly + "]";
        assertTrue(StrictByteValidator.validate(utf8(subsetDoc), 0, subsetDoc.length(), DEFAULTS));
        assertAllStrictApisParity(".[1].k9", subsetDoc, DEFAULTS);
    }
}
