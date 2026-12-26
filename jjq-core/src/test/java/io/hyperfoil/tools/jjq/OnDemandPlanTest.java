package io.hyperfoil.tools.jjq;

import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.ParseOptions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Differential and route tests for the composable on-demand plan and direct
 * bytes-to-bytes output APIs (issue #313).
 */
class OnDemandPlanTest {

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String serializeAll(List<JqValue> values) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(values.get(i).toJsonString());
        }
        return sb.toString();
    }

    private static void assertBytesParity(String expr, byte[] json) {
        JqProgram program = JqProgram.compile(expr);
        JqValue tree = JqValues.parse(json);
        List<JqValue> expected;
        RuntimeException eagerErr = null;
        try {
            expected = program.applyAll(tree);
        } catch (RuntimeException ex) {
            expected = null;
            eagerErr = ex;
        }
        if (eagerErr != null) {
            RuntimeException allErr = assertThrows(RuntimeException.class,
                    () -> program.applyAll(json), "applyAll must throw: " + expr);
            assertEquals(eagerErr.getClass(), allErr.getClass(), "applyAll class for " + expr);
            assertEquals(eagerErr.getMessage(), allErr.getMessage(), "applyAll message for " + expr);
            ByteOutput out = new ByteOutput(32);
            RuntimeException bytesErr = assertThrows(RuntimeException.class,
                    () -> program.applyToBytes(json, out), "applyToBytes must throw: " + expr);
            assertEquals(eagerErr.getClass(), bytesErr.getClass(), "applyToBytes class for " + expr);
            assertEquals(eagerErr.getMessage(), bytesErr.getMessage(), "applyToBytes message for " + expr);
            assertEquals(0, out.size());
            return;
        }
        List<JqValue> actual = program.applyAll(json);
        assertEquals(expected, actual, "applyAll value mismatch for: " + expr);
        assertEquals(serializeAll(expected), serializeAll(actual), "applyAll JSON mismatch for: " + expr);

        ByteOutput out = new ByteOutput(32);
        program.applyToBytes(json, out);
        assertEquals(serializeAll(expected), new String(out.toByteArray(), StandardCharsets.UTF_8),
                "applyToBytes mismatch for: " + expr);

        JqValue expectedFirst = expected.isEmpty() ? JqNull.NULL : expected.getFirst();
        assertEquals(expectedFirst, program.apply(json), "apply first-result mismatch for: " + expr);
    }

    private static void assertBytesParity(String expr, String json) {
        assertBytesParity(expr, utf8(json));
    }

    private static void assertErrorParity(String expr, String json) {
        byte[] bytes = utf8(json);
        JqProgram program = JqProgram.compile(expr);
        RuntimeException eager = assertThrows(RuntimeException.class,
                () -> program.applyAll(JqValues.parse(bytes)), "VM must throw: " + expr);
        RuntimeException bytesErr = assertThrows(RuntimeException.class,
                () -> program.applyAll(bytes), "applyAll must throw: " + expr);
        assertEquals(eager.getClass(), bytesErr.getClass(), "applyAll class for " + expr);
        assertEquals(eager.getMessage(), bytesErr.getMessage(), "applyAll message for " + expr);

        ByteOutput out = new ByteOutput(32);
        RuntimeException outErr = assertThrows(RuntimeException.class,
                () -> program.applyToBytes(bytes, out), "applyToBytes must throw: " + expr);
        assertEquals(eager.getClass(), outErr.getClass(), "applyToBytes class for " + expr);
        assertEquals(eager.getMessage(), outErr.getMessage(), "applyToBytes message for " + expr);
        assertEquals(0, out.size(), "failed applyToBytes must not retain output for " + expr);
    }

    private static void assertStreamBytesParity(JqProgram program, byte[] bytes, int chunk,
                                                ParseOptions strictOptions) throws IOException {
        List<JqValue> expectedValues = new ArrayList<>();
        RuntimeException expectedErr = null;
        try {
            if (strictOptions == null) {
                program.applyStream(new ChunkedInputStream(bytes, chunk), expectedValues::add);
            } else {
                program.applyStreamStrict(new ChunkedInputStream(bytes, chunk), strictOptions, expectedValues::add);
            }
        } catch (RuntimeException ex) {
            expectedErr = ex;
        }
        ByteOutput out = new ByteOutput(64);
        RuntimeException actualErr = null;
        try {
            if (strictOptions == null) {
                program.applyStreamToBytes(new ChunkedInputStream(bytes, chunk), out);
            } else {
                program.applyStreamStrictToBytes(new ChunkedInputStream(bytes, chunk), strictOptions, out);
            }
        } catch (RuntimeException ex) {
            actualErr = ex;
        }
        if (expectedErr != null) {
            assertNotNull(actualErr, "expected stream error for chunk=" + chunk);
            assertEquals(expectedErr.getClass(), actualErr.getClass(), "stream error class");
            assertEquals(expectedErr.getMessage(), actualErr.getMessage(), "stream error message");
        } else {
            assertNull(actualErr, "unexpected stream error");
            assertEquals(serializeAll(expectedValues),
                    new String(out.toByteArray(), StandardCharsets.UTF_8),
                    "stream bytes mismatch chunk=" + chunk);
        }
    }

    private static String twitterText() throws IOException {
        try (InputStream in = OnDemandPlanTest.class.getClassLoader()
                .getResourceAsStream("benchmark-data/twitter.json")) {
            if (in == null) return null;
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void composableRoutePinsNewShapes() {
        String[] supported = {
                ".statuses[] | {id, name: .user.name}",
                ".statuses[] | select(.retweet_count > 100 and .lang == \"en\") | {id, user: .user.screen_name}",
                ".statuses[] | select(has(\"retweeted\")) | .id",
                ".statuses[] | select(has(\"retweeted\") | not) | .id",
                ".statuses[] | select(.retweeted | not) | .id",
                ".statuses[] | {id, name: .user?.name}",
                ".statuses[] | {id, nested: {name: .user.name}, tags: [.tags[0]?]}",
                ".a?",
                ".a[]?",
                ".a, .b",
                "[.a, .b]",
                "select(.a > 1 and .b == \"x\") | {a, b}",
                "select(true or .a?) | .a",
        };
        for (String expr : supported) {
            assertTrue(JqProgram.compile(expr).supportsOnDemandBytes(), "expected plan for: " + expr);
        }
        String[] unsupported = {
                ". * 2",
                "reduce .[] as $x (0; . + $x)",
                "select(.a == .b)",
                "select(.a | not | not)",
                ".items | map(.)",
        };
        for (String expr : unsupported) {
            assertFalse(JqProgram.compile(expr).supportsOnDemandBytes(), "unexpected plan for: " + expr);
        }
    }

    @Test
    void multiOutputProjectionOnTwitterAndDifferential() throws Exception {
        String json = """
                {"statuses":[
                  {"id":1,"user":{"name":"alice"},"text":"hello \\"world\\" \\n café"},
                  {"id":2,"user":{"name":"bob"}},
                  null,
                  {"id":3,"user":{"name":"\\u0063arol"}},
                  {"id":4}
                ],"other":99}
                """;
        String expr = ".statuses[] | {id, name: .user.name}";
        assertBytesParity(expr, json);
        JqProgram program = JqProgram.compile(expr);
        assertEquals("{\"id\":1,\"name\":\"alice\"}\n"
                        + "{\"id\":2,\"name\":\"bob\"}\n"
                        + "{\"id\":null,\"name\":null}\n"
                        + "{\"id\":3,\"name\":\"carol\"}\n"
                        + "{\"id\":4,\"name\":null}",
                new String(program.applyToBytes(utf8(json)), StandardCharsets.UTF_8));

        String twitter = twitterText();
        if (twitter != null) {
            byte[] tw = utf8(twitter);
            assertBytesParity(".statuses[] | {id, name: .user.name}", tw);
            // Early stop / direct path proof: the plan never materializes the
            // full 631 KB tree; verify no trailing newline and 100 outputs.
            byte[] out = program.applyToBytes(tw);
            assertEquals(100, out.length > 0 ? (int) new String(out, StandardCharsets.UTF_8).chars().filter(c -> c == '\n').count() + 1 : 0);
            assertFalse(out[out.length - 1] == '\n');
        }
    }

    @Test
    void compoundSelectPredicatesAndBooleanLogic() {
        String json = """
                {"statuses":[
                  {"id":1,"lang":"ja","retweet_count":150,"retweeted":true,"user":{"screen_name":"a1"}},
                  {"id":2,"lang":"en","retweet_count":100,"retweeted":false,"user":{"screen_name":"b2"}},
                  {"id":3,"lang":"en","retweet_count":101,"user":{"screen_name":"c3"}},
                  {"id":4,"retweet_count":"many","lang":null},
                  {"id":5,"lang":"fr","retweet_count":250,"retweeted":true},
                  null
                ],"nums":[-5,0,10],"flags":[true,false,null,0,"",[],{}]}
                """;
        String[] exprs = {
                ".statuses[] | select(.retweet_count > 100 and .lang == \"en\") | {id, user: .user.screen_name}",
                ".statuses[] | select(.retweet_count > 100 or .lang == \"en\") | .id",
                ".statuses[] | select(100 < .retweet_count) | .id",
                ".statuses[] | select(.retweet_count >= 100 and .retweet_count <= 150) | .id",
                ".statuses[] | select(.lang != \"ja\") | .id",
                ".statuses[] | select(\"en\" == .lang) | .id",
                ".statuses[] | select(has(\"retweeted\")) | .id",
                ".statuses[] | select(has(\"retweeted\") | not) | .id",
                ".statuses[] | select(.retweeted | not) | .id",
                ".statuses[] | select(.retweeted) | .id",
                ".statuses[] | select(.retweeted == true) | .id",
                ".statuses[] | select(.lang == null) | .id",
                ".statuses[] | select(not) | .id",
                ".statuses[] | select(.) | .id",
                ".nums[] | select(. > -1 and . < 5)",
                ".flags[] | select(.)",
                ".flags[] | select(not)",
                "select(.a > 1 and .b == \"x\") | {a, b}",
        };
        for (String expr : exprs) {
            assertBytesParity(expr, json);
        }
        // Type errors in has/paths fall back with exact VM error semantics.
        assertErrorParity("select(has(\"a\")) | .a", "42");
        assertErrorParity("select(.a > 1) | .a", "\"str\"");
    }

    @Test
    void nestedProjectionsCollectionsCommaOptionalAndLiterals() {
        String json = """
                {"items":[{"id":1,"user":{"name":"a","screen_name":"sa"},"tags":["x","y"]},
                          {"id":2,"tags":[]},null],
                 "a":1,"b":{"x":2},"empty":[],"s":"café","n":-5}
                """;
        String[] exprs = {
                ".items[] | {id, nested: {name: .user.name, sn: .user.screen_name}}",
                ".items[] | {id, name: .user?.name}",
                ".items[] | {id, tags: [.tags[]?]}",
                ".items[] | {id, tag: .tags[0]?}",
                ".items[] | .user?.name?",
                ".items[] | .user?.name",
                ".items[] | {id}",
                ".a, .b",
                "[.a, .b]",
                "[.items[].id]",
                ".items | map(.id)",
                ".items[] | [.id, .user.name]",
                ".items[] | {id, pair: [.id, .user.name]}",
                "\"lit\", 1.50, null",
                "{x: .a, y: .b.x}",
                "length",
                ".items | length",
                ".empty | length",
                ".s | length",
                ".n | length",
                ".a",
                ".b",
                ".missing.deep",
                ".items[0] | {id, user: .user}",
        };
        for (String expr : exprs) {
            assertBytesParity(expr, json);
        }
    }

    @Test
    void escapedUnicodeNumbersMissingAndErrorParity() {
        String[] cases = {
                "{\"a\":1}",
                "{\"a\":1.5}",
                "{\"a\":1.50}",
                "{\"a\":1e2}",
                "{\"a\":-0}",
                "{\"a\":123456789012345678901234567890}",
                "{\"a\":100000000000000000000000}",
                "{\"a\":\"plain\"}",
                "{\"a\":\"\\u0061\\\"b\\\\c\\n\"}",
                "{\"a\":\"caf\\u00e9 \\uD83D\\uDE00\"}",
                "{\"a\":\"é 😀\"}",
                "{\"\\u0061\":1}",
                "[1,2,]",
                "{\"a\":1,}",
                "{\"a\":true}",
                "{\"a\":false}",
                "{\"a\":null}",
                "{\"items\":[null,{\"a\":1}]}",
        };
        String[] exprs = {
                ".a", ".a | length", ".items[] | .a", "select(.a == 1) | .a",
                "select(.a == 1.5) | .a", "{a: .a}", "[.a]", ".a, .b",
                "select(has(\"a\")) | .a", "[.items[] | {a}]",
        };
        for (String json : cases) {
            for (String expr : exprs) {
                JqProgram program = JqProgram.compile(expr);
                byte[] bytes = utf8(json);
                if (json.equals("[1,2,]") || json.equals("{\"a\":1,}")) {
                    // Invalid JSON must roll back cleanly and match VM errors.
                    RuntimeException eager = assertThrows(RuntimeException.class,
                            () -> program.applyAll(JqValues.parse(bytes)), "VM throw: " + expr + " / " + json);
                    ByteOutput out = new ByteOutput(32);
                    RuntimeException fast = assertThrows(RuntimeException.class,
                            () -> program.applyToBytes(bytes, out), "fast throw: " + expr + " / " + json);
                    assertEquals(eager.getClass(), fast.getClass());
                    assertEquals(eager.getMessage(), fast.getMessage());
                    assertEquals(0, out.size());
                } else {
                    assertBytesParity(expr, json);
                }
            }
        }
        String errJson = "{\"a\":[1,2],\"b\":true,\"c\":3}";
        assertErrorParity(".a | .x", errJson);
        assertErrorParity(".a[]", "{\"a\":1}");
        assertErrorParity(".a | length", "{\"a\":true}");
        assertErrorParity("select(has(\"a\")) | .a", "42");
        assertErrorParity(".items[] | .a", errJson);
    }

    @Test
    void malformedInputFallsBackToExactVmSemantics() {
        String[] malformed = {
                "{\"items\":[{\"a\":1,\"b\":[1,2,]}]}",
                "{\"items\":[{\"a\":1,\"b\":{\"x\":}}]}",
                "{\"items\":[{\"a\":1},{\"a\":2,}]}",
                "{\"a\":1,\"b\":}",
                "{\"a\":1,\"b\":[1,2}",
                "{\"a\":1,\"b\":\"unterminated}",
                "{\"o\":{\"a\":1,\"b\":2,}}",
                "{\"o\":{\"a\":1,\"b\" 2}}",
                "{\"a\":+1}",
                "{\"a\":1e}",
                "{\"a\":\"\\u12\"}",
                "{\"items\":[{\"a\":1} {\"a\":2}]}",
                "{\"items\":[{\"a\":1},{\"a\":2}",
        };
        String[] exprs = {
                ".a", ".a.b", ".items[] | .a", ".items[] | {a}",
                ".items[] | {id, name: .user.name}", ".o | {a, b}",
                ".[]", "length", ".items | length", "1", "empty",
                "{x: .a}", ".a, .b",
        };
        for (String json : malformed) {
            for (String expr : exprs) {
                byte[] bytes = utf8(json);
                JqProgram program = JqProgram.compile(expr);
                RuntimeException eager = null;
                List<JqValue> expected = null;
                try {
                    expected = program.applyAll(JqValues.parse(bytes));
                } catch (RuntimeException ex) {
                    eager = ex;
                }
                if (eager != null) {
                    RuntimeException fromAll = assertThrows(RuntimeException.class,
                            () -> program.applyAll(bytes), "applyAll must throw: " + expr + " / " + json);
                    assertEquals(eager.getClass(), fromAll.getClass());
                    assertEquals(eager.getMessage(), fromAll.getMessage());
                    ByteOutput out = new ByteOutput(64);
                    RuntimeException fromBytes = assertThrows(RuntimeException.class,
                            () -> program.applyToBytes(bytes, out), "applyToBytes must throw: " + expr + " / " + json);
                    assertEquals(eager.getClass(), fromBytes.getClass());
                    assertEquals(eager.getMessage(), fromBytes.getMessage());
                    assertEquals(0, out.size(), "failed output must roll back: " + expr + " / " + json);
                } else {
                    assertBytesParity(expr, json);
                }
            }
        }
    }

    @Test
    void directBytesRollsBackSpeculativeOutputOnFallback() {
        // The first element writes a projected value before the second hits an
        // escaped key and forces fallback; the whole document must roll back.
        String json = "{\"items\":[{\"a\":1},{\"\\u0061\":2},{\"a\":3}]}";
        JqProgram program = JqProgram.compile(".items[] | .a");
        ByteOutput out = new ByteOutput(64);
        out.writeBytes("PRE".getBytes(StandardCharsets.UTF_8));
        program.applyToBytes(utf8(json), out);
        assertEquals("PRE\n1\n2\n3", new String(out.toByteArray(), StandardCharsets.UTF_8));

        // Failure after a valid prefix: rollback leaves pre-existing bytes
        // untouched and throws the exact VM exception.
        String bad = "{\"items\":[{\"a\":1},{\"a\":'x'}]}";
        JqProgram badProg = JqProgram.compile(".items[] | .a");
        RuntimeException eager = assertThrows(RuntimeException.class,
                () -> badProg.applyAll(JqValues.parse(utf8(bad))));
        ByteOutput out2 = new ByteOutput(64);
        out2.writeBytes("KEEP".getBytes(StandardCharsets.UTF_8));
        RuntimeException fast = assertThrows(RuntimeException.class,
                () -> badProg.applyToBytes(utf8(bad), out2));
        assertEquals(eager.getClass(), fast.getClass());
        assertEquals(eager.getMessage(), fast.getMessage());
        assertEquals("KEEP", new String(out2.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test
    void streamBytesAndValuesParityLenientAndStrict() throws Exception {
        String ndjson = """
                {"id":1,"lang":"en","retweet_count":150,"user":{"screen_name":"a"},"items":[1,2]}
                {"id":2,"lang":"ja","retweet_count":10,"user":{"screen_name":"b"},"items":[]}
                {"id":3,"lang":"en","retweet_count":101,"user":{"screen_name":"c"},"items":[3]}
                {"id":4,"lang":"en","retweet_count":100,"user":{"screen_name":"d"},"items":[4]}
                """;
        byte[] bytes = utf8(ndjson);
        String[] exprs = {
                ".id",
                ".items[]",
                ".items[] | . * 2",
                ".id, .user.screen_name",
                "{id, sn: .user.screen_name}",
                "select(.retweet_count > 100 and .lang == \"en\") | {id, sn: .user.screen_name}",
                "[.items[] | .]",
        };
        for (String expr : exprs) {
            JqProgram program = JqProgram.compile(expr);
            // Expected: VM per record, all outputs newline-separated.
            List<JqValue> treeInputs = JqValues.parseAll(bytes);
            List<String> expected = new ArrayList<>();
            for (JqValue input : treeInputs) {
                for (JqValue v : program.applyAll(input)) expected.add(v.toJsonString());
            }
            String expectedText = String.join("\n", expected);

            // Consumer stream parity (chunked input exercises framing).
            List<JqValue> streamed = new ArrayList<>();
            program.applyStream(new ChunkedInputStream(bytes, 7), streamed::add);
            assertEquals(expectedText, serializeAll(streamed), "applyStream mismatch: " + expr);

            // Direct stream bytes parity.
            ByteOutput out = new ByteOutput(64);
            program.applyStreamToBytes(new ChunkedInputStream(bytes, 5), out);
            assertEquals(expectedText, new String(out.toByteArray(), StandardCharsets.UTF_8),
                    "applyStreamToBytes mismatch: " + expr);

            // Strict TRUST_UNIQUE fast path parity.
            ParseOptions trustUnique = ParseOptions.defaults()
                    .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
            ByteOutput strictOut = new ByteOutput(64);
            program.applyStreamStrictToBytes(new ChunkedInputStream(bytes, 3), trustUnique, strictOut);
            assertEquals(expectedText, new String(strictOut.toByteArray(), StandardCharsets.UTF_8),
                    "applyStreamStrictToBytes TRUST_UNIQUE mismatch: " + expr);
        }

        // Top-level array stream bytes parity.
        byte[] array = utf8("[{\"id\":1,\"items\":[1,2]},{\"id\":2,\"items\":[3]}]");
        JqProgram items = JqProgram.compile(".items[]");
        List<JqValue> expected = new ArrayList<>();
        for (JqValue input : ((JqArray) JqValues.parse(array)).arrayValue()) {
            expected.addAll(items.applyAll(input));
        }
        ByteOutput out = new ByteOutput(64);
        items.applyArrayStreamToBytes(new ChunkedInputStream(array, 4), out);
        assertEquals(serializeAll(expected), new String(out.toByteArray(), StandardCharsets.UTF_8));

        ParseOptions tu = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        ByteOutput strictOut = new ByteOutput(64);
        items.applyArrayStreamStrictToBytes(new ChunkedInputStream(array, 6), tu, strictOut);
        assertEquals(serializeAll(expected), new String(strictOut.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test
    void strictModeParityAndFallback() {
        String json = "{\"a\":1,\"b\":[{\"x\":\"café\"},{\"x\":\"a\\\"b\"}],\"c\":null}";
        byte[] bytes = utf8(json);
        ParseOptions trustUnique = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        String[] exprs = {
                ".b[] | {x}", ".a", "[.b[].x]", "select(.a > 0) | .b[1].x",
                ".missing", ".b | length", "{x: .a, y: .b[0].x}"
        };
        for (String expr : exprs) {
            JqProgram p = JqProgram.compile(expr);
            List<JqValue> expected = p.applyAll(JqValues.parseStrict(bytes, trustUnique));
            String expectedText = serializeAll(expected);
            assertEquals(expected, p.applyAllStrict(bytes, trustUnique));
            ByteOutput out = new ByteOutput(32);
            p.applyStrictToBytes(bytes, trustUnique, out);
            assertEquals(expectedText, new String(out.toByteArray(), StandardCharsets.UTF_8),
                    "strict bytes mismatch: " + expr);
        }

        // Duplicate-key JSON: TRUST_UNIQUE documents are assumed unique; REJECT
        // falls back to full strict parse and reports the exact error.
        byte[] dup = utf8("{\"a\":1,\"a\":2}");
        JqProgram field = JqProgram.compile(".a");
        ByteOutput rejected = new ByteOutput(32);
        RuntimeException eager = assertThrows(RuntimeException.class,
                () -> JqValues.parseStrict(dup, ParseOptions.defaults()));
        RuntimeException strictErr = assertThrows(RuntimeException.class,
                () -> field.applyStrictToBytes(dup, ParseOptions.defaults(), rejected));
        assertEquals(eager.getClass(), strictErr.getClass());
        assertEquals(eager.getMessage(), strictErr.getMessage());
        assertEquals(0, rejected.size());

        // Invalid JSON strict fallback parity and rollback.
        byte[] bad = utf8("{\"a\":1,}");
        RuntimeException badEager = assertThrows(RuntimeException.class,
                () -> JqValues.parseStrict(bad, trustUnique));
        ByteOutput badOut = new ByteOutput(32);
        RuntimeException badFast = assertThrows(RuntimeException.class,
                () -> field.applyStrictToBytes(bad, trustUnique, badOut));
        assertEquals(badEager.getClass(), badFast.getClass());
        assertEquals(badEager.getMessage(), badFast.getMessage());
        assertEquals(0, badOut.size());

        // Strict stream with malformed later record leaves earlier bytes intact
        // and throws the exact strict parse error.
        byte[] nd = utf8("{\"a\":1}\n{\"a\":}\n");
        ByteOutput streamOut = new ByteOutput(32);
        RuntimeException streamErr = assertThrows(RuntimeException.class,
                () -> field.applyStreamStrictToBytes(new ByteArrayInputStream(nd), trustUnique, streamOut));
        assertNotNull(streamErr.getMessage());
        assertEquals("1", new String(streamOut.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test
    void sliceOffsetsAndPreFilledOutputPreserveSeparators() {
        String prefix = "PADPAD";
        String json = "{\"items\":[{\"a\":1},{\"a\":2}]}";
        String suffix = "TAIL";
        byte[] buffer = utf8(prefix + json + suffix);
        JqProgram program = JqProgram.compile(".items[] | .a");
        List<JqValue> expected = program.applyAll(buffer, prefix.length(), json.length());
        assertEquals("[1, 2]", expected.toString());
        ByteOutput out = new ByteOutput(64);
        out.writeBytes("OLD".getBytes(StandardCharsets.UTF_8));
        program.applyToBytes(buffer, prefix.length(), json.length(), out);
        assertEquals("OLD\n1\n2", new String(out.toByteArray(), StandardCharsets.UTF_8));

        ByteOutput strictOut = new ByteOutput(64);
        ParseOptions tu = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        program.applyStrictToBytes(buffer, prefix.length(), json.length(), tu, strictOut);
        assertEquals("1\n2", new String(strictOut.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test
    void streamChunkBoundariesDoNotSplitNumbersOrAcceptAdjacentPrimitives() throws Exception {
        ParseOptions trustUnique = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        JqProgram wrap = JqProgram.compile("{v: .}");
        for (int chunk : new int[]{1, 3, 7, 100}) {
            byte[] num = utf8("123456\n");
            for (ParseOptions opts : new ParseOptions[]{null, trustUnique}) {
                assertStreamBytesParity(wrap, num, chunk, opts);
            }
            ByteOutput out = new ByteOutput(32);
            wrap.applyStreamToBytes(new ChunkedInputStream(num, chunk), out);
            assertEquals("{\"v\":123456}", new String(out.toByteArray(), StandardCharsets.UTF_8));
            byte[] exp = utf8("1e10\n");
            for (ParseOptions opts : new ParseOptions[]{null, trustUnique}) {
                assertStreamBytesParity(wrap, exp, chunk, opts);
            }
            ByteOutput expOut = new ByteOutput(32);
            wrap.applyStreamToBytes(new ChunkedInputStream(exp, chunk), expOut);
            assertEquals("{\"v\":10000000000}", new String(expOut.toByteArray(), StandardCharsets.UTF_8));
        }
        JqProgram literal = JqProgram.compile("1");
        for (String input : new String[]{"01\n", "truefalse\n", "123true\n"}) {
            byte[] bytes = utf8(input);
            for (int chunk : new int[]{1, 2, 100}) {
                assertStreamBytesParity(literal, bytes, chunk, null);
                assertStreamBytesParity(literal, bytes, chunk, trustUnique);
            }
            ByteOutput lenientOut = new ByteOutput(16);
            literal.applyStreamToBytes(new ChunkedInputStream(bytes, 1), lenientOut);
            assertEquals("1", new String(lenientOut.toByteArray(), StandardCharsets.UTF_8), input);
            ByteOutput strictOut = new ByteOutput(16);
            assertThrows(IllegalArgumentException.class,
                    () -> literal.applyStreamStrictToBytes(new ChunkedInputStream(bytes, 1),
                            trustUnique, strictOut));
            assertEquals(0, strictOut.size());
        }
    }

    @Test
    void streamBytesDiagnosticsMatchConsumerStreamOnFramingAndRecordErrors() throws Exception {
        JqProgram field = JqProgram.compile(".a");
        ParseOptions trustUnique = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        String framing = "{\"a\":1}\n:\n{\"a\":2}\n";
        for (ParseOptions opts : new ParseOptions[]{null, trustUnique}) {
            for (int chunk : new int[]{1, 3, 7, 64}) {
                assertStreamBytesParity(field, utf8(framing), chunk, opts);
            }
        }
        // EOF fallback tail keeps the stream's absolute position.
        String incomplete = "{\"a\":1}\n{\"a\":";
        for (ParseOptions opts : new ParseOptions[]{null, trustUnique}) {
            for (int chunk : new int[]{1, 3, 7, 64}) {
                assertStreamBytesParity(field, utf8(incomplete), chunk, opts);
            }
        }
        // Record-body parse errors carry stream-absolute line/column on both routes.
        String body = "{\"a\":1}\n{\"a\":2}\n{\"a\":01}\n";
        for (int chunk : new int[]{1, 3, 7, 64}) {
            assertStreamBytesParity(field, utf8(body), chunk, trustUnique);
        }
        assertStreamBytesParity(JqProgram.compile(".a | tostring"), utf8(body), 64, trustUnique);
        assertStreamBytesParity(JqProgram.compile("."), utf8(body), 64, trustUnique);
        ByteOutput out = new ByteOutput(16);
        IllegalArgumentException err = assertThrows(IllegalArgumentException.class,
                () -> field.applyStreamStrictToBytes(new ChunkedInputStream(utf8(body), 64),
                        trustUnique, out));
        assertTrue(err.getMessage().contains("at line 3, column 7"), err.getMessage());
        // CRLF split across reads keeps line/column on the bytes fast path.
        String crlfFraming = "{\"a\":1}\r\n:\n";
        for (ParseOptions opts : new ParseOptions[]{null, trustUnique}) {
            for (int chunk : new int[]{1, 2, 3, 7, 64}) {
                assertStreamBytesParity(field, utf8(crlfFraming), chunk, opts);
            }
        }
    }

    @Test
    void streamConsumerIllegalArgumentExceptionIsNotRebased() throws Exception {
        byte[] ndjson = utf8("{\"a\":1}\n{\"a\":2}\n{\"a\":3}\n");
        ParseOptions trustUnique = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        for (String expr : new String[]{".", ".a"}) {
            JqProgram program = JqProgram.compile(expr);
            for (ParseOptions opts : new ParseOptions[]{null, trustUnique}) {
                IllegalArgumentException downstream =
                        new IllegalArgumentException("downstream error at line 1, column 1");
                int[] seen = {0};
                IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> {
                    var consumer = (java.util.function.Consumer<JqValue>) value -> {
                        if (++seen[0] == 3) throw downstream;
                    };
                    if (opts == null) {
                        program.applyStream(new ByteArrayInputStream(ndjson), consumer);
                    } else {
                        program.applyStreamStrict(new ByteArrayInputStream(ndjson), opts, consumer);
                    }
                });
                assertSame(downstream, thrown, expr + " opts=" + (opts != null));
                assertEquals("downstream error at line 1, column 1", thrown.getMessage());
            }
        }
    }

    @Test
    void streamFallbackRecordDoesNotBufferRemainingInput() throws Exception {
        StringBuilder sb = new StringBuilder("{\"a\":}\n");
        for (int i = 0; i < 2000; i++) sb.append("{\"a\":1}\n");
        byte[] all = utf8(sb.toString());
        ParseOptions trustUnique = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        JqProgram p = JqProgram.compile(".a");
        ChunkedInputStream in = new ChunkedInputStream(all, 16);
        ByteOutput out = new ByteOutput(64);
        RuntimeException err = assertThrows(IllegalArgumentException.class,
                () -> p.applyStreamStrictToBytes(in, trustUnique, out));
        assertEquals("Invalid number at line 1, column 6: expected a valid JSON number but found '}'", err.getMessage());
        assertTrue(in.pos <= 32,
                "malformed record must fail without consuming the remaining stream, read=" + in.pos);
        assertEquals(0, out.size());

        StringBuilder valid = new StringBuilder("{\"\\u0061\":1}\n");
        for (int i = 0; i < 200; i++) valid.append("{\"a\":").append(i).append("}\n");
        byte[] validBytes = utf8(valid.toString());
        ChunkedInputStream validIn = new ChunkedInputStream(validBytes, 16);
        ByteOutput validOut = new ByteOutput(64);
        p.applyStreamToBytes(validIn, validOut);
        String expected = "1\n" + joinRange(0, 200);
        assertEquals(expected, new String(validOut.toByteArray(), StandardCharsets.UTF_8));
    }

    private static String joinRange(int from, int to) {
        StringBuilder b = new StringBuilder();
        for (int i = from; i < to; i++) {
            if (i > from) b.append('\n');
            b.append(i);
        }
        return b.toString();
    }

    @Test
    void streamEscapedKeyFallbackResumesFastPath() throws Exception {
        StringBuilder sb = new StringBuilder("{\"\\u0061\":1}\n");
        for (int i = 0; i < 100; i++) sb.append("{\"a\":").append(i).append("}\n");
        byte[] bytes = utf8(sb.toString());
        ParseOptions trustUnique = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        JqProgram p = JqProgram.compile(".a");
        for (int chunk : new int[]{7, 33, 4096}) {
            assertStreamBytesParity(p, bytes, chunk, null);
            assertStreamBytesParity(p, bytes, chunk, trustUnique);
        }
    }

    @Test
    void consumedRangeRingStaysCorrectForManyItems() {
        StringBuilder sb = new StringBuilder("{\"items\":[");
        for (int i = 0; i < 120; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"a\":[").append(i).append("],\"b\":").append(i);
            for (int j = 0; j < 15; j++) sb.append(",\"f").append(j).append("\":").append(j);
            sb.append('}');
        }
        sb.append("]}");
        assertBytesParity(".items[] | {x: .a[0], y: .b}", sb.toString());
    }

    @Test
    void rawControlAndInvalidUtf8StringsAreCanonical() {
        byte[] ctrlKey = concatBytes(utf8("{\"x\":{\"a"), new byte[]{0x0A}, utf8("b\":1}}"));
        JqProgram project = JqProgram.compile("{x: .x}");
        assertArrayEquals(utf8("{\"x\":{\"a\\nb\":1}}"),
                project.applyToBytes(ctrlKey), "raw newline key must be escaped");
        ParseOptions trustUnique = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        assertArrayEquals(utf8("{\"x\":{\"a\\nb\":1}}"),
                project.applyStrictToBytes(ctrlKey, trustUnique), "strict raw newline key");

        byte[] ctrlTab = concatBytes(utf8("{\"a\":\"x"), new byte[]{0x09}, utf8("y\"}"));
        JqProgram field = JqProgram.compile(".a");
        assertArrayEquals(utf8("\"x\\ty\""), field.applyToBytes(ctrlTab),
                "raw tab must be escaped");
        assertArrayEquals(utf8("\"x\\ty\""),
                field.applyStrictToBytes(ctrlTab, trustUnique), "strict raw tab");

        byte[] ctrlNl = concatBytes(utf8("{\"a\":\"x"), new byte[]{0x0A}, utf8("y\"}"));
        JqProgram selectExpr = JqProgram.compile("select(.a == \"x\\ny\") | .a");
        assertArrayEquals(utf8("\"x\\ny\""), selectExpr.applyToBytes(ctrlNl));

        byte[] invalidUtf8 = concatBytes(utf8("{\"a\":\""), new byte[]{(byte) 0xFF}, utf8("\"}"));
        assertArrayEquals(new byte[]{'"', (byte) 0xEF, (byte) 0xBF, (byte) 0xBD, '"'},
                field.applyToBytes(invalidUtf8), "invalid UTF-8 must be replaced");
        RuntimeException eagerStrict = assertThrows(RuntimeException.class,
                () -> JqValues.parseStrict(invalidUtf8, trustUnique));
        RuntimeException bytesStrict = assertThrows(RuntimeException.class,
                () -> field.applyStrictToBytes(invalidUtf8, trustUnique));
        assertEquals(eagerStrict.getClass(), bytesStrict.getClass());
        assertEquals(eagerStrict.getMessage(), bytesStrict.getMessage());
    }

    @Test
    void streamBomHandlingMatchesFramedReader() throws Exception {
        ParseOptions trustUnique = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        byte[] midBom = concatBytes(utf8("{\"a\":1}\n"),
                new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}, utf8("{\"a\":2}\n"));
        JqProgram field = JqProgram.compile(".a");
        for (ParseOptions opts : new ParseOptions[]{null, trustUnique}) {
            for (int chunk : new int[]{1, 2, 3, 5, 100}) {
                assertStreamBytesParity(field, midBom, chunk, opts);
            }
        }
        ByteOutput out = new ByteOutput(32);
        field.applyStreamToBytes(new ChunkedInputStream(midBom, 1), out);
        assertEquals("1\nnull\n2", new String(out.toByteArray(), StandardCharsets.UTF_8));

        byte[] leadingBom = concatBytes(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF},
                utf8("{\"a\":1}\n{\"a\":2}\n"));
        for (ParseOptions opts : new ParseOptions[]{null, trustUnique}) {
            for (int chunk : new int[]{1, 2, 3, 5, 100}) {
                assertStreamBytesParity(field, leadingBom, chunk, opts);
            }
        }
    }

    @Test
    void applyEarlyStopStillValidatesComposableInputs() {
        byte[] garbage = utf8("{GARBAGE");
        JqProgram literal = JqProgram.compile("1");
        RuntimeException eager1 = assertThrows(RuntimeException.class,
                () -> literal.apply(JqValues.parse(garbage)));
        RuntimeException fast1 = assertThrows(RuntimeException.class,
                () -> literal.apply(garbage));
        assertEquals(eager1.getClass(), fast1.getClass());
        assertEquals(eager1.getMessage(), fast1.getMessage());

        byte[] malformed = utf8("{\"a\":1, GARBAGE");
        JqProgram comma = JqProgram.compile(".a, .b");
        RuntimeException eager2 = assertThrows(RuntimeException.class,
                () -> comma.apply(JqValues.parse(malformed)));
        RuntimeException fast2 = assertThrows(RuntimeException.class,
                () -> comma.apply(malformed));
        assertEquals(eager2.getClass(), fast2.getClass());
        assertEquals(eager2.getMessage(), fast2.getMessage());

        JqProgram renamed = JqProgram.compile("{x: .a}");
        RuntimeException eager3 = assertThrows(RuntimeException.class,
                () -> renamed.apply(JqValues.parse(malformed)));
        RuntimeException fast3 = assertThrows(RuntimeException.class,
                () -> renamed.apply(malformed));
        assertEquals(eager3.getClass(), fast3.getClass());
        assertEquals(eager3.getMessage(), fast3.getMessage());
    }

    @Test
    void trueFalseConditionalLiteralsCompileAndMatch() {
        String json = "{\"items\":[{\"a\":1},{\"a\":2}]}";
        assertBytesParity("select(true or .a?) | .a", json);
        assertBytesParity("select(false and .a?) | .a", json);
    }

    private static byte[] concatBytes(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        byte[] result = new byte[total];
        int offset = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, result, offset, p.length);
            offset += p.length;
        }
        return result;
    }

    @Test
    void benchmarkFixtureParityIfPresent() throws Exception {
        Path twPath = Path.of("../jjq-benchmark/src/main/resources/benchmark-data/twitter.json");
        if (!Files.exists(twPath)) return;
        byte[] tw = Files.readAllBytes(twPath);
        String[] exprs = {
                ".statuses[] | {id, name: .user.name}",
                ".statuses[] | select(.retweet_count > 100 and .lang == \"en\") | {id, user: .user.screen_name}",
                ".statuses[] | select(.retweet_count > 0 and .lang == \"ja\") | {id, user: .user.screen_name}",
                ".statuses[] | {id, nested: {sn: .user.screen_name}}",
                "[.statuses[] | .id]",
                ".statuses | length",
                ".search_metadata.count",
        };
        for (String expr : exprs) {
            assertBytesParity(expr, tw);
        }
    }

    private static final class ChunkedInputStream extends InputStream {
        private final byte[] data;
        private final int maxChunk;
        private int pos;

        ChunkedInputStream(byte[] data, int maxChunk) {
            this.data = data;
            this.maxChunk = maxChunk;
        }

        @Override public int read() {
            return pos < data.length ? (data[pos++] & 0xFF) : -1;
        }

        @Override public int read(byte[] b, int off, int len) {
            if (pos >= data.length) return -1;
            int n = Math.min(Math.min(len, maxChunk), data.length - pos);
            System.arraycopy(data, pos, b, off, n);
            pos += n;
            return n;
        }
    }
}
