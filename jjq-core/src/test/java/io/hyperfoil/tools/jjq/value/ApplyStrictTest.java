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
        // REJECT never takes the fast path; parity must still hold exactly.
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

        // applyStrictToBytes (fresh buffer + slice + appending to non-empty BytOutput)
        assertEquals(expectedJson,
                new String(prog.applyStrictToBytes(bytes, options), StandardCharsets.UTF_8),
                "applyStrictToBytes mismatch for: " + expr);
        byte[] padded = ("PAD" + json + "END").getBytes(StandardCharsets.UTF_8);
        assertEquals(expectedJson,
                new String(prog.applyStrictToBytes(padded, 3, bytes.length, options), StandardCharsets.UTF_8),
                "applyStrictToBytes slice mismatch for: " + expr);
        assertEquals(expected, prog.applyStrict(padded, 3, bytes.length, options),
                "applyStrict slice mismatch for: " + expr);

        BytOutput appended = new BytOutput(64);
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
            // applyStrictToBytes must also throw identically and leave BytOutput untouched
            JqProgram p = JqProgram.compile(expr);
            BytOutput out = new BytOutput(32);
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
}
