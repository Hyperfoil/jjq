package io.hyperfoil.tools.jjq;

import io.hyperfoil.tools.jjq.evaluator.JqException;
import io.hyperfoil.tools.jjq.value.*;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class BytePathApplyTest {

    private static void assertMatchesEager(String expr, String json) {
        assertMatchesEager(expr, json.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertMatchesEager(String expr, byte[] bytes) {
        JqProgram prog = JqProgram.compile(expr);
        JqValue expected = prog.apply(JqValues.parse(bytes));
        JqValue actual = prog.apply(bytes);
        assertEquals(expected, actual, "Value mismatch for expr: " + expr);
        assertEquals(expected.toJsonString(), actual.toJsonString(), "JSON mismatch for expr: " + expr);
    }

    /** Both compositions throw the same runtime exception and message. */
    private static void assertErrorMatchesEager(String expr, String json) {
        JqProgram prog = JqProgram.compile(expr);
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        RuntimeException eager = assertThrows(RuntimeException.class,
                () -> prog.apply(JqValues.parse(bytes)));
        RuntimeException onDemand = assertThrows(RuntimeException.class,
                () -> prog.apply(bytes));
        assertEquals(eager.getClass(), onDemand.getClass(), "Exception class for: " + expr);
        assertEquals(eager.getMessage(), onDemand.getMessage(), "Exception message for: " + expr);
    }

    @Test
    void routePinningForSupportedAndUnsupportedShapes() {
        // Supported shapes must compile a BytePathPlan
        assertTrue(JqProgram.compile(".user").hasBytePathPlan());
        assertTrue(JqProgram.compile(".a.b").hasBytePathPlan());
        assertTrue(JqProgram.compile(".autobench_workload.data[0].results.autobench_results").hasBytePathPlan());
        assertTrue(JqProgram.compile("[.autobench_workload.data[0].pcp_time_series[] | .[\"mem.util.used\"]]").hasBytePathPlan());
        assertTrue(JqProgram.compile("[.stressng_workload.data[] | .sample_uuid]").hasBytePathPlan());
        assertTrue(JqProgram.compile("[.results[].load.avThroughput]").hasBytePathPlan());
        assertTrue(JqProgram.compile("{user, uuid, run_id, start_time, end_time}").hasBytePathPlan());
        assertTrue(JqProgram.compile(".rhivos_config | {build, model, kernel, architecture}").hasBytePathPlan());
        assertTrue(JqProgram.compile("{x: .a, y: .b}").hasBytePathPlan());
        assertTrue(JqProgram.compile(".search_metadata.count").hasBytePathPlan());
        assertTrue(JqProgram.compile("length").hasBytePathPlan());
        assertTrue(JqProgram.compile(". | length").hasBytePathPlan());
        assertTrue(JqProgram.compile(".items | length").hasBytePathPlan());
        assertTrue(JqProgram.compile(".a.b[0].c | length").hasBytePathPlan());
        assertTrue(JqProgram.compile("keys").hasBytePathPlan());
        assertTrue(JqProgram.compile(".items | keys").hasBytePathPlan());
        assertTrue(JqProgram.compile(".a[0].b | keys").hasBytePathPlan());
        assertTrue(JqProgram.compile("[.items[] | {a, b}]").hasBytePathPlan());
        assertTrue(JqProgram.compile("[.cfg.items[] | {a: .x, b: .y}]").hasBytePathPlan());
        assertTrue(JqProgram.compile("[.items[0].sub[] | {a}]").hasBytePathPlan());
        assertTrue(JqProgram.compile("type").hasBytePathPlan());
        assertTrue(JqProgram.compile(". | type").hasBytePathPlan());
        assertTrue(JqProgram.compile(".a.b[0] | type").hasBytePathPlan());
        assertTrue(JqProgram.compile("has(\"a\")").hasBytePathPlan());
        assertTrue(JqProgram.compile(".cfg | has(\"build\")").hasBytePathPlan());
        assertTrue(JqProgram.compile(".items | has(0)").hasBytePathPlan());
        assertTrue(JqProgram.compile("[.items[] | select(.status == \"ok\") | .id]").hasBytePathPlan());
        assertTrue(JqProgram.compile("[.items[] | select(.status != \"bad\") | {id, name}]").hasBytePathPlan());
        assertTrue(JqProgram.compile("[.items[] | select(.score >= -5)]").hasBytePathPlan());
        assertTrue(JqProgram.compile("[.items[] | select(\"ok\" == .meta.status) | .meta.id]").hasBytePathPlan());
        assertTrue(JqProgram.compile("[.[] | select(. > 5)]").hasBytePathPlan());
        assertTrue(JqProgram.compile("keys_unsorted").hasBytePathPlan());
        assertTrue(JqProgram.compile(".cfg | keys_unsorted").hasBytePathPlan());
        assertTrue(JqProgram.compile("[.items[] | select(.a) | .id]").hasBytePathPlan());
        assertTrue(JqProgram.compile("[.items[] | select(.a | not) | {id}]").hasBytePathPlan());
        assertTrue(JqProgram.compile("[.[] | select(.)]").hasBytePathPlan());
        assertTrue(JqProgram.compile("[.[] | select(not)]").hasBytePathPlan());
        assertTrue(JqProgram.compile("map(.id)").hasBytePathPlan());
        assertTrue(JqProgram.compile(".items | map(.meta.id)").hasBytePathPlan());
        assertTrue(JqProgram.compile(".items | map({id, name})").hasBytePathPlan());
        assertTrue(JqProgram.compile(".items | map(select(.active) | .id)").hasBytePathPlan());
        assertTrue(JqProgram.compile(".items | map(select(.score > 0) | {id})").hasBytePathPlan());
        assertTrue(JqProgram.compile("add").hasBytePathPlan());
        assertTrue(JqProgram.compile(".scores | add").hasBytePathPlan());
        assertTrue(JqProgram.compile(".scores | min").hasBytePathPlan());
        assertTrue(JqProgram.compile(".scores | max").hasBytePathPlan());
        assertTrue(JqProgram.compile("[.items[] | .score] | add").hasBytePathPlan());
        assertTrue(JqProgram.compile(".items | map(.score) | max").hasBytePathPlan());
        assertTrue(JqProgram.compile("[.items[] | select(.active)] | length").hasBytePathPlan());
        assertTrue(JqProgram.compile(".items | map(select(.active)) | length").hasBytePathPlan());
        assertTrue(JqProgram.compile("[.items[] | select(.score > 0) | .score] | add").hasBytePathPlan());
        assertTrue(JqProgram.compile(".items | map(select(.active) | .score) | min").hasBytePathPlan());

        // Unsupported shapes decline cleanly and fall back
        assertFalse(JqProgram.compile(".").hasBytePathPlan());
        assertFalse(JqProgram.compile("length | .a").hasBytePathPlan());
        assertFalse(JqProgram.compile("has(-1)").hasBytePathPlan());
        assertFalse(JqProgram.compile("has(1.5)").hasBytePathPlan());
        assertFalse(JqProgram.compile("has(.k)").hasBytePathPlan());
        assertFalse(JqProgram.compile("[.items[] | select(.a == .b) | .id]").hasBytePathPlan());
        assertFalse(JqProgram.compile("[.items[] | select(1 == 1) | .id]").hasBytePathPlan());
        assertFalse(JqProgram.compile("[.items[] | select(.a | not | not)]").hasBytePathPlan());
        assertFalse(JqProgram.compile("[.items[] | {a} | .a]").hasBytePathPlan());
        assertFalse(JqProgram.compile("[.items[] | .a | {b}]").hasBytePathPlan());
        assertFalse(JqProgram.compile(".[-1]").hasBytePathPlan());
        assertFalse(JqProgram.compile("[.[] | select(. > 5) | . * 2]").hasBytePathPlan());
        assertFalse(JqProgram.compile(".items | map(.)").hasBytePathPlan());
        assertFalse(JqProgram.compile("reduce .[] as $x (0; . + $x)").hasBytePathPlan());
    }

    @Test
    void earlyStopProvesFastPathRunsWithoutFullParse() {
        // Trailing garbage after a valid early field proves apply(byte[]) stopped
        // at the matched field rather than delegating to full parse().
        byte[] bytes = "{\"user\":\"alice\",\"broken\":".getBytes(StandardCharsets.UTF_8);
        JqProgram prog = JqProgram.compile(".user");
        assertTrue(prog.hasBytePathPlan());
        assertEquals(JqString.of("alice"), prog.apply(bytes));

        byte[] objBytes = "{\"a\":1,\"b\":2,\"broken\":".getBytes(StandardCharsets.UTF_8);
        JqProgram objProg = JqProgram.compile("{a, b}");
        assertTrue(objProg.hasBytePathPlan());
        assertEquals("{\"a\":1,\"b\":2}", objProg.apply(objBytes).toJsonString());
    }

    @Test
    void ignoresSameNamedKeysInsideSkippedNestedContainersAndStrings() {
        String json = "{"
                + "\"trap1\":{\"target\":\"inner_obj\"},"
                + "\"trap2\":[{\"target\":\"inner_arr\"},\"{\\\"target\\\":\\\"in_string\\\"}\"],"
                + "\"trap3\":\"braces } ] { [ and escaped quote \\\" and backslash \\\\\","
                + "\"trap4\":12345.67e-8,"
                + "\"trap5\":true,"
                + "\"trap6\":false,"
                + "\"trap7\":null,"
                + "\"target\":\"real_value\""
                + "}";
        assertMatchesEager(".target", json);
        assertMatchesEager("{target, trap4}", json);
    }

    @Test
    void chainedFieldAndArrayIndexEdgeCases() {
        String json = "{\"a\":{\"b\":[{\"c\":10},{\"c\":20},null],\"empty\":[],\"nil\":null}}";
        assertMatchesEager(".a.b[0].c", json);
        assertMatchesEager(".a.b[1].c", json);
        assertMatchesEager(".a.b[2].c", json);   // null intermediate
        assertMatchesEager(".a.b[9].c", json);   // out-of-bounds index
        assertMatchesEager(".a.empty[0]", json); // empty array
        assertMatchesEager(".a.nil.x", json);    // null intermediate field
        assertMatchesEager(".a.nil[0]", json);   // null intermediate index
        assertMatchesEager(".missing.deep[0].x", json);
    }

    @Test
    void collectFieldSingleAndMultiStepTails() {
        String json = "{\"items\":["
                + "{\"id\":1,\"meta\":{\"score\":10},\"mem.util.used\":100},"
                + "{\"other\":\"skip_me\",\"mem.util.used\":200,\"meta\":{\"score\":20}},"
                + "{\"id\":3,\"meta\":{}},"
                + "null"
                + "],\"empty\":[]}";
        assertMatchesEager("[.items[] | .[\"mem.util.used\"]]", json);
        assertMatchesEager("[.items[] | .id]", json);
        assertMatchesEager("[.items[].meta.score]", json);
        assertMatchesEager("[.empty[] | .id]", json);
    }

    @Test
    void objectConstructVariants() {
        String json = "{\"cfg\":{\"build\":\"b1\",\"model\":\"m1\",\"extra\":[1,2,{\"build\":\"wrong\"}],\"kernel\":\"k1\"}}";
        assertMatchesEager(".cfg | {build, model, kernel, architecture}", json);
        assertMatchesEager(".cfg | {b: .build, k: .kernel, b2: .build}", json);
        assertMatchesEager(".missing | {build, model}", json);
        assertMatchesEager("{a, b}", "{}");
        assertMatchesEager("{a, b}", "null");
    }

    @Test
    void lengthShapeParity() {
        // Arrays: counted structurally, never materialized.
        assertMatchesEager(".items | length", "{\"items\":[1,2,3]}");
        assertMatchesEager(".items | length", "{\"items\":[]}");
        assertMatchesEager(".items | length",
                "{\"items\":[{\"a\":1},{\"b\":2},[3],\"x\",null,true]}");
        assertMatchesEager("length", "[1,2,3,4,5]");
        assertMatchesEager("length", "[]");
        // Objects: entries counted on raw bytes (duplicates included,
        // matching lenient JqObject.size()).
        assertMatchesEager("length", "{\"a\":1,\"b\":2}");
        assertMatchesEager("length", "{}");
        assertMatchesEager("length", "{\"a\":1,\"a\":2}");
        // Escaped keys still count (skipped, not matched).
        assertMatchesEager("length", "{\"\\u0061\":1,\"b\":2}");
        // Strings: materialize the single value, UTF-16 length parity.
        assertMatchesEager("length", "\"hello\"");
        assertMatchesEager(".a | length", "{\"a\":\"café 😀\"}");
        // null targets: missing chains and explicit nulls are length 0.
        assertMatchesEager(".missing | length", "{\"a\":1}");
        assertMatchesEager(".missing.deep | length", "{\"a\":1}");
        assertMatchesEager(".a | length", "{\"a\":null}");
        // Index steps in the prefix chain.
        assertMatchesEager(".[1] | length", "[1,{\"x\":1,\"y\":2}]");
        assertMatchesEager(".a[0].b | length", "{\"a\":[{\"b\":[1,2,3]}]}");
        // Root with surrounding whitespace.
        assertMatchesEager(". | length", "  [1,2]  ");
        // Nested containers skipped whole while counting.
        assertMatchesEager(".data | length",
                "{\"data\":[{\"k\":[1,2,3]},{\"k\":[4]},{\"k\":[5,6]}]}");
    }

    @Test
    void lengthShapeFallsBackForExactScalarSemantics() {
        // Numbers take absolute value, decimals pass through — the VM
        // path via fallback reproduces each exactly.
        assertMatchesEager(".a | length", "{\"a\":42}");
        assertMatchesEager(".a | length", "{\"a\":-42}");
        assertMatchesEager(".a | length", "{\"a\":1.5}");
        // Booleans error identically through the fallback.
        assertErrorMatchesEager(".a | length", "{\"a\":true}");
        assertErrorMatchesEager(".a | length", "{\"a\":false}");
        // Trailing commas lean on the lenient parser (fallback) so the
        // tolerated extra element is counted exactly like eager.
        assertMatchesEager(".a | length", "{\"a\":[1,2,]}");
        // Object trailing commas are lenient errors — identical through
        // the fallback.
        assertErrorMatchesEager("length", "{\"a\":1,}");
        // Indexing errors surface identically through the fallback.
        JqProgram bad = JqProgram.compile(".a | length");
        byte[] arrRoot = "[1,2]".getBytes(StandardCharsets.UTF_8);
        JqException eager = assertThrows(JqException.class,
                () -> bad.apply(JqValues.parse(arrRoot)));
        JqException onDemand = assertThrows(JqException.class,
                () -> bad.apply(arrRoot));
        assertEquals(eager.getMessage(), onDemand.getMessage());
    }

    @Test
    void lengthShapeEarlyStopWithoutFullParse() {
        // Counting stops at the closing bracket: trailing garbage never
        // parses, proving the fast path ran.
        byte[] bytes = "{\"items\":[1,2,3],\"broken\":".getBytes(StandardCharsets.UTF_8);
        JqProgram prog = JqProgram.compile(".items | length");
        assertTrue(prog.hasBytePathPlan());
        assertEquals(JqNumber.of(3), prog.apply(bytes));

        byte[] rootBytes = "[1,2] trailing-garbage".getBytes(StandardCharsets.UTF_8);
        JqProgram root = JqProgram.compile("length");
        assertTrue(root.hasBytePathPlan());
        assertEquals(JqNumber.of(2), root.apply(rootBytes));
    }

    @Test
    void keysShapeParity() {
        // Objects: keys parsed (escapes decode), values skipped, sorted
        // in the same natural order as JqObject.sortedKeys.
        assertMatchesEager(".o | keys", "{\"o\":{\"b\":1,\"a\":2,\"c\":3}}");
        assertMatchesEager(".o | keys", "{\"o\":{}}");
        assertMatchesEager("keys", "{\"b\":1,\"a\":2}");
        assertMatchesEager("keys", "{}");
        // Duplicate keys kept, matching lenient JqObject semantics.
        assertMatchesEager(".o | keys", "{\"o\":{\"a\":1,\"a\":2}}");
        // Escaped and Unicode keys decode identically to a full parse.
        assertMatchesEager(".o | keys", "{\"o\":{\"\\u0061\":1,\"b\":2}}");
        assertMatchesEager(".o | keys", "{\"o\":{\"café\":1,\"apple\":2,\"😀\":3}}");
        // Natural String order: "" < "0" < "A" < "B" < "a".
        assertMatchesEager(".o | keys", "{\"o\":{\"B\":1,\"a\":2,\"A\":3,\"\":4,\"0\":5}}");
        // Arrays: index range [0, n-1] from a raw count.
        assertMatchesEager(".o | keys", "{\"o\":[10,20,30]}");
        assertMatchesEager(".o | keys", "{\"o\":[]}");
        assertMatchesEager("keys", "[1,[2,3],{\"k\":1}]");
        // Index steps in the prefix chain.
        assertMatchesEager(".a[0].b | keys", "{\"a\":[{\"b\":{\"y\":1,\"x\":2}}]}");
        // Root with surrounding whitespace.
        assertMatchesEager(". | keys", "  {\"a\":1}  ");
        // Nested values skipped structurally while keys extract.
        assertMatchesEager(".o | keys",
                "{\"o\":{\"a\":{\"deep\":[1,2]},\"b\":\"skipped\",\"c\":null}}");
    }

    @Test
    void keysShapeFallsBackForExactErrorSemantics() {
        // Null targets (missing chains and explicit nulls) and scalars
        // all error in jq — identical class and message via fallback.
        assertErrorMatchesEager(".missing | keys", "{\"a\":1}");
        assertErrorMatchesEager(".missing.deep | keys", "{\"a\":1}");
        assertErrorMatchesEager(".o | keys", "{\"o\":null}");
        assertErrorMatchesEager(".o | keys", "{\"o\":\"str\"}");
        assertErrorMatchesEager(".o | keys", "{\"o\":42}");
        assertErrorMatchesEager(".o | keys", "{\"o\":true}");
        // Array trailing commas lean on the lenient parser (fallback).
        assertMatchesEager(".o | keys", "{\"o\":[1,2,]}");
        // Object trailing commas are lenient errors — identical.
        assertErrorMatchesEager("keys", "{\"a\":1,}");
        // Indexing errors surface identically through the fallback.
        assertErrorMatchesEager(".a | keys", "[1,2]");
    }

    @Test
    void keysShapeEarlyStopWithoutFullParse() {
        // Extraction stops at the closing brace: trailing garbage never
        // parses, proving the fast path ran.
        byte[] bytes = "{\"o\":{\"b\":1,\"a\":2,\"c\":3},\"broken\":".getBytes(StandardCharsets.UTF_8);
        JqProgram prog = JqProgram.compile(".o | keys");
        assertTrue(prog.hasBytePathPlan());
        assertEquals("[\"a\",\"b\",\"c\"]", prog.apply(bytes).toJsonString());

        byte[] arrBytes = "[1,[2,3],{\"k\":1}] trailing".getBytes(StandardCharsets.UTF_8);
        JqProgram arr = JqProgram.compile("keys");
        assertTrue(arr.hasBytePathPlan());
        assertEquals("[0,1,2]", arr.apply(arrBytes).toJsonString());
    }

    @Test
    void collectObjectShapeParity() {
        // Per-element projection: matched fields materialize, unmatched
        // become nulls, non-matching keys skip structurally.
        assertMatchesEager("[.items[] | {a, b}]",
                "{\"items\":[{\"a\":1,\"x\":9,\"b\":2},{\"b\":3},{\"a\":4}]}");
        assertMatchesEager("[.items[] | {a, b}]", "{\"items\":[]}");
        // null elements project to all-null objects like jq.
        assertMatchesEager("[.items[] | {a, b}]", "{\"items\":[null,null]}");
        // Renamed and aliased outputs, quoted keys.
        assertMatchesEager("[.items[] | {a: .x, b: .y}]", "{\"items\":[{\"x\":1,\"y\":2}]}");
        assertMatchesEager("[.items[] | {a, a2: .a}]", "{\"items\":[{\"a\":1}]}");
        assertMatchesEager("[.items[] | {\"mem.util.used\"}]",
                "{\"items\":[{\"timestamp\":1,\"mem.util.used\":42,\"extra\":9}]}");
        // Prefix chains including index steps.
        assertMatchesEager("[.cfg.items[] | {a}]", "{\"cfg\":{\"items\":[{\"a\":1}]}}");
        assertMatchesEager("[.items[0].sub[] | {a}]", "{\"items\":[{\"sub\":[{\"a\":1}]}]}");
        // Missing or null prefix arrays iterate to nothing.
        assertMatchesEager("[.missing[] | {a}]", "{\"a\":1}");
        assertMatchesEager("[.items[] | {a}]", "{\"items\":null}");
    }

    @Test
    void collectObjectShapeFallsBackForExactSemantics() {
        // Non-object elements and non-array prefixes error exactly.
        assertErrorMatchesEager("[.items[] | {a, b}]", "{\"items\":[{\"a\":1},\"str\",{\"b\":2}]}");
        assertErrorMatchesEager("[.items[] | {a}]", "{\"items\":{\"not\":\"array\"}}");
        // Trailing commas lean on the lenient parser (adds a 0 element,
        // which then errors under the projection) — identical via fallback.
        assertErrorMatchesEager("[.items[] | {a}]", "{\"items\":[{\"a\":1},]}");
    }

    @Test
    void collectObjectShapeEarlyStopWithoutFullParse() {
        // Projection stops at the closing bracket of the array; trailing
        // garbage never parses, proving the fast path ran.
        byte[] bytes = "{\"items\":[{\"a\":1,\"x\":9,\"b\":2},{\"b\":3}],\"broken\":"
                .getBytes(StandardCharsets.UTF_8);
        JqProgram prog = JqProgram.compile("[.items[] | {a, b}]");
        assertTrue(prog.hasBytePathPlan());
        assertEquals("[{\"a\":1,\"b\":2},{\"a\":null,\"b\":3}]", prog.apply(bytes).toJsonString());

        // Early stop inside an element: a huge filler value after the last
        // needed key is skipped structurally, and trailing garbage after
        // the array never parses.
        StringBuilder sb = new StringBuilder("{\"items\":[{\"a\":1,\"filler\":\"");
        for (int i = 0; i < 10_000; i++) sb.append('x');
        sb.append("\"}] garbage-after");
        JqProgram early = JqProgram.compile("[.items[] | {a}]");
        assertTrue(early.hasBytePathPlan());
        assertEquals("[{\"a\":1}]", early.apply(sb.toString().getBytes(StandardCharsets.UTF_8))
                .toJsonString());
    }

    @Test
    void typeShapeParityAndEarlyStop() {
        String json = "{\"o\":{\"k\":1},\"a\":[1,2],\"s\":\"hi\",\"n\":42,\"neg\":-3.5,"
                + "\"t\":true,\"f\":false,\"z\":null}";
        assertMatchesEager("type", json);
        assertMatchesEager(". | type", json);
        assertMatchesEager(".o | type", json);
        assertMatchesEager(".a | type", json);
        assertMatchesEager(".s | type", json);
        assertMatchesEager(".n | type", json);
        assertMatchesEager(".neg | type", json);
        assertMatchesEager(".t | type", json);
        assertMatchesEager(".f | type", json);
        assertMatchesEager(".z | type", json);
        assertMatchesEager(".missing | type", json);
        assertMatchesEager(".missing.deep | type", json);
        assertMatchesEager(".a[0] | type", json);
        assertMatchesEager(".a[9] | type", json);
        // Bare scalars at root
        assertMatchesEager("type", "[1,2]");
        assertMatchesEager("type", "\"abc\"");
        assertMatchesEager("type", "0");
        assertMatchesEager("type", "true");
        assertMatchesEager("type", "false");
        assertMatchesEager("type", "null");
        // Unusual lenient spelling declines and still matches eager
        assertMatchesEager("type", "NaN");
        // Indexing error parity via fallback
        assertErrorMatchesEager(".a | type", "[1,2]");

        // Early-stop proof: leading byte alone determines type without parsing the target
        byte[] brokenObj = "{\"o\":{broken".getBytes(StandardCharsets.UTF_8);
        JqProgram prog = JqProgram.compile(".o | type");
        assertTrue(prog.hasBytePathPlan());
        assertEquals(JqString.of("object"), prog.apply(brokenObj));
    }

    @Test
    void hasShapeParityAndEarlyStop() {
        String json = "{\"cfg\":{\"build\":\"b1\",\"nullVal\":null,\"nested\":{\"deep\":1}},"
                + "\"arr\":[10,20,30],\"emptyObj\":{},\"emptyArr\":[]}";
        assertMatchesEager("has(\"cfg\")", json);
        assertMatchesEager("has(\"missing\")", json);
        assertMatchesEager(".cfg | has(\"build\")", json);
        assertMatchesEager(".cfg | has(\"nullVal\")", json); // present null is true
        assertMatchesEager(".cfg | has(\"absent\")", json);
        assertMatchesEager(".cfg | has(\"deep\")", json); // nested key must not match outer object
        assertMatchesEager(".emptyObj | has(\"a\")", json);
        assertMatchesEager(".arr | has(0)", json);
        assertMatchesEager(".arr | has(2)", json);
        assertMatchesEager(".arr | has(3)", json);
        assertMatchesEager(".emptyArr | has(0)", json);
        // Escaped wire key declines to fallback and still matches
        assertMatchesEager("has(\"user\")", "{\"\\u0075ser\":\"bob\"}");
        // Trailing comma in array declines to fallback and matches lenient count
        assertMatchesEager(".arr | has(2)", "{\"arr\":[1,2,]}");
        // Error parity for null targets and type mismatches
        assertErrorMatchesEager(".missing | has(\"a\")", json);
        assertErrorMatchesEager(".cfg.nullVal | has(\"a\")", json);
        assertErrorMatchesEager(".arr | has(\"a\")", json);
        assertErrorMatchesEager(".cfg.build | has(\"a\")", json);
        assertErrorMatchesEager(".cfg.build | has(0)", json);
        // Object with int arg declines to fallback and matches
        assertMatchesEager("has(0)", "{\"0\":\"x\"}");

        // Early-stop proof: stops at matching key without parsing its value or trailing garbage
        byte[] earlyObj = "{\"a\":{unterminated".getBytes(StandardCharsets.UTF_8);
        JqProgram hasA = JqProgram.compile("has(\"a\")");
        assertTrue(hasA.hasBytePathPlan());
        assertEquals(JqBoolean.TRUE, hasA.apply(earlyObj));

        byte[] earlyArr = "[1,2,broken".getBytes(StandardCharsets.UTF_8);
        JqProgram has1 = JqProgram.compile("has(1)");
        assertTrue(has1.hasBytePathPlan());
        assertEquals(JqBoolean.TRUE, has1.apply(earlyArr));
    }

    @Test
    void collectSelectShapeParityAndEarlyStop() {
        String json = "{\"items\":["
                + "{\"id\":1,\"status\":\"ok\",\"score\":10,\"active\":true,\"meta\":{\"tag\":\"a\"}},"
                + "{\"id\":2,\"status\":\"err\",\"score\":-5,\"active\":false,\"meta\":{\"tag\":\"b\"}},"
                + "{\"id\":3,\"status\":\"\\u006fk\",\"score\":10.0,\"active\":null,\"meta\":{\"tag\":\"a\"}},"
                + "{\"id\":4,\"status\":99,\"score\":0,\"meta\":{}},"
                + "null"
                + "],\"nums\":[-10,0,3,5,6,20],\"strs\":[\"a\",\"\\u0061\",\"b\",1]}";
        // String == / != including escaped wire string and non-string value in same field
        assertMatchesEager("[.items[] | select(.status == \"ok\") | .id]", json);
        assertMatchesEager("[.items[] | select(.status != \"ok\") | .id]", json);
        assertMatchesEager("[.items[] | select(\"ok\" == .status) | {id, score}]", json);
        // Numeric comparisons including negative constant and 10 == 10.0
        assertMatchesEager("[.items[] | select(.score == 10) | .id]", json);
        assertMatchesEager("[.items[] | select(.score > 0) | .id]", json);
        assertMatchesEager("[.items[] | select(.score >= -5) | .id]", json);
        assertMatchesEager("[.items[] | select(.score < 0) | .id]", json);
        assertMatchesEager("[.items[] | select(-5 <= .score) | .id]", json);
        // Boolean and null predicates (including null element matching == null)
        assertMatchesEager("[.items[] | select(.active == true) | .id]", json);
        assertMatchesEager("[.items[] | select(.active == null) | .id]", json);
        assertMatchesEager("[.items[] | select(.active == null) | {id}]", json);
        // Identity tail (emit whole matched element)
        assertMatchesEager("[.items[] | select(.status == \"ok\")]", json);
        assertMatchesEager("[.items[] | select(.active == null)]", json);
        // Nested predicate chain + nested tail chain
        assertMatchesEager("[.items[] | select(.meta.tag == \"a\") | .meta.tag]", json);
        // Bare element predicates on scalar arrays
        assertMatchesEager("[.nums[] | select(. > 3)]", json);
        assertMatchesEager("[.nums[] | select(. <= 0)]", json);
        assertMatchesEager("[.strs[] | select(. == \"a\")]", json);
        assertMatchesEager("[.strs[] | select(. != \"a\")]", json);
        // Empty array; missing prefix throws "Cannot iterate over null" identically
        assertMatchesEager("[.empty[] | select(.a == 1) | .b]", "{\"empty\":[]}");
        assertErrorMatchesEager("[.missing[] | select(.a == 1) | .b]", json);
        // Error parity: scalar element indexed by predicate, non-array prefix, trailing comma
        assertErrorMatchesEager("[.items[] | select(.k == 1) | .v]", "{\"items\":[1,2]}");
        assertErrorMatchesEager("[.items[] | select(.k == 1) | .v]", "{\"items\":{\"a\":1}}");
        assertMatchesEager("[.nums[] | select(. >= 0)]", "{\"nums\":[-1,2,]}");

        // Early-stop proof: trailing garbage after array never parses
        byte[] trailing = "{\"items\":[{\"k\":\"skip\",\"big\":{\"x\":[1,2,3]}},{\"k\":\"hit\",\"v\":42}],\"broken\":"
                .getBytes(StandardCharsets.UTF_8);
        JqProgram prog = JqProgram.compile("[.items[] | select(.k == \"hit\") | .v]");
        assertTrue(prog.hasBytePathPlan());
        assertEquals("[42]", prog.apply(trailing).toJsonString());
    }

    @Test
    void escapedKeysAndUnicodeFallBackCleanly() {
        // Escaped key on wire matching target name
        assertMatchesEager(".user", "{\"\\u0075ser\":\"bob\"}");
        assertMatchesEager("[.items[] | .user]", "{\"items\":[{\"\\u0075ser\":\"bob\"},{\"user\":\"alice\"}]}");
        assertMatchesEager("{user, id}", "{\"\\u0075ser\":\"bob\",\"id\":7}");

        // Multibyte UTF-8 keys and values
        assertMatchesEager(".[\"caf\u00e9\"]", "{\"other\":\"\u65e5\u672c\u8a9e\",\"caf\u00e9\":\"\u20ac5\"}");
    }

    @Test
    void bomAndNonZeroSliceAndErrors() {
        byte[] bom = new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        byte[] payload = "{\"user\":\"alice\",\"n\":42}".getBytes(StandardCharsets.UTF_8);
        byte[] withBom = new byte[bom.length + payload.length];
        System.arraycopy(bom, 0, withBom, 0, bom.length);
        System.arraycopy(payload, 0, withBom, bom.length, payload.length);
        assertMatchesEager(".user", withBom);

        // Non-zero slice with surrounding garbage
        byte[] padded = ("GARBAGE" + "{\"user\":\"alice\",\"n\":42}" + "TRAILING").getBytes(StandardCharsets.UTF_8);
        JqProgram prog = JqProgram.compile(".user");
        assertEquals(JqString.of("alice"), prog.apply(padded, 7, payload.length));

        // Error parity on indexing a scalar
        byte[] scalar = "42".getBytes(StandardCharsets.UTF_8);
        JqException eagerErr = assertThrows(JqException.class, () -> prog.apply(JqValues.parse(scalar)));
        JqException byteErr = assertThrows(JqException.class, () -> prog.apply(scalar));
        assertEquals(eagerErr.getClass(), byteErr.getClass());
        assertEquals(eagerErr.getMessage(), byteErr.getMessage());

        // Fallback for unsupported shapes works identically
        assertMatchesEager("[.[] | select(. > 2) | . * 2]", "[1,2,3,4]");
        assertMatchesEager(".", "{\"a\":1}");
    }

    @Test
    void productionAndTwitterFixturesDifferentialParity() throws Exception {
        Path benchData = Path.of("../jjq-benchmark/src/main/resources/benchmark-data");
        Path prod = benchData.resolve("production-upload-14mb.json");
        if (Files.exists(prod)) {
            byte[] prodBytes = Files.readAllBytes(prod);
            JqValue parsedProd = JqValues.parse(prodBytes);
            String[] prodExprs = {
                ".user",
                ".autobench_workload.data[0].results",
                ".autobench_workload.data[0].results.autobench_results",
                "[.stressng_workload.data[] | .sample_uuid]",
                "[.autobench_workload.data[] | .results]",
                "[.stressng_workload.data[] | .test_results]",
                "[.autobench_workload.data[0].pcp_time_series[] | .[\"mem.util.used\"]]",
                "{user, uuid, run_id, start_time, end_time}",
                ".rhivos_config | {build, model, kernel, architecture}",
                ".autobench_workload.data[0].pcp_time_series[0]",
                ".autobench_workload.data[0].pcp_time_series | length",
                ".stressng_workload.data | length",
                "length",
                ".autobench_workload.data[0].pcp_time_series[0] | keys",
                "keys",
                "[.stressng_workload.data[] | {sample_uuid, test_results}]",
                "[.autobench_workload.data[0].pcp_time_series[] | {\"mem.util.used\"}]",
                ".autobench_workload.data[0].pcp_time_series | type",
                ".rhivos_config | has(\"kernel\")",
                ".rhivos_config | has(\"nonexistent\")",
                ".autobench_workload.data[0].pcp_time_series | has(100)",
                "keys_unsorted",
                ".rhivos_config | keys_unsorted",
                ".stressng_workload.data | map(.sample_uuid)",
                ".stressng_workload.data | map({sample_uuid, test_results})",
                ".autobench_workload.data[0].pcp_time_series | map(.\"mem.util.used\") | max",
                ".autobench_workload.data[0].pcp_time_series | map(.\"mem.util.used\") | min"
            };
            for (String expr : prodExprs) {
                JqProgram p = JqProgram.compile(expr);
                assertTrue(p.hasBytePathPlan(), "Expected BytePathPlan for: " + expr);
                JqValue expected = p.apply(parsedProd);
                JqValue actual = p.apply(prodBytes);
                assertEquals(expected, actual, "Prod parity failed for: " + expr);
                assertEquals(expected.toJsonString(), actual.toJsonString(), "Prod JSON parity failed for: " + expr);
            }
        }
        Path twitter = benchData.resolve("twitter.json");
        if (Files.exists(twitter)) {
            byte[] twBytes = Files.readAllBytes(twitter);
            JqValue parsedTw = JqValues.parse(twBytes);
            String[] twExprs = {
                ".search_metadata.count",
                ".statuses[0].user.screen_name",
                "[.statuses[] | .id]",
                "[.statuses[] | select(.metadata.iso_language_code == \"ja\") | .id]",
                "[.statuses[] | select(.retweet_count > 0) | {id, retweet_count}]",
                ".statuses | map(select(.retweeted | not)) | length",
                ".statuses | map(.retweet_count) | add",
                "[.statuses[] | select(.user.verified) | .user.screen_name]"
            };
            for (String expr : twExprs) {
                JqProgram p = JqProgram.compile(expr);
                assertTrue(p.hasBytePathPlan(), "Expected BytePathPlan for: " + expr);
                assertEquals(p.apply(parsedTw), p.apply(twBytes), "Twitter parity failed for: " + expr);
            }
        }
        Path numbers = benchData.resolve("numbers-1mb.json");
        if (Files.exists(numbers)) {
            byte[] numBytes = Files.readAllBytes(numbers);
            JqValue parsedNum = JqValues.parse(numBytes);
            String[] numExprs = {
                "[.[] | select(.err > 0) | .ts]",
                "[.[] | select(.cpu >= 50) | {ts, cpu}]",
                "map(select(.err > 0)) | length",
                "map(.iops) | add",
                "map(.cpu) | max",
                "map(select(.err > 0) | .lat) | min"
            };
            for (String expr : numExprs) {
                JqProgram p = JqProgram.compile(expr);
                assertTrue(p.hasBytePathPlan(), "Expected BytePathPlan for: " + expr);
                assertEquals(p.apply(parsedNum), p.apply(numBytes), "Numbers parity failed for: " + expr);
            }
        }
    }

    @Test
    void keysUnsortedMapTruthinessAndReduceParity() {
        String json = "{\"z\":1,\"a\":2,\"m\":{\"b\":true,\"a\":false},"
                + "\"items\":["
                + "{\"id\":1,\"active\":true,\"val\":10,\"tag\":\"a\",\"meta\":{\"ok\":1}},"
                + "{\"id\":2,\"active\":false,\"val\":25,\"tag\":\"b\",\"meta\":{\"ok\":0}},"
                + "{\"id\":3,\"active\":null,\"val\":5,\"tag\":\"c\"},"
                + "{\"id\":4,\"val\":0,\"tag\":\"d\",\"meta\":{\"ok\":\"\"}},"
                + "{\"id\":5,\"active\":0,\"val\":-3,\"tag\":\"e\",\"meta\":{\"ok\":[]}},"
                + "{\"id\":6,\"active\":\"\",\"val\":12,\"tag\":\"f\",\"meta\":{\"ok\":{}}},"
                + "null"
                + "],"
                + "\"empty\":[],"
                + "\"nums\":[0.1,0.2,null,3],"
                + "\"overflow\":[9000000000000000000,9000000000000000000],"
                + "\"negZero\":[-0,1],"
                + "\"strs\":[\"hi\",\" \",null,\"there\"],"
                + "\"mixed\":[1,\"oops\"],"
                + "\"bools\":[true,false],"
                + "\"oneBool\":[true],"
                + "\"scalars\":[null,false,true,0,\"\",[],{},42]}";
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        JqValue tree = JqValues.parse(bytes);
        JqDocument doc = JqValues.parseDocument(bytes);

        String[] exprs = {
            "keys_unsorted",
            ".m | keys_unsorted",
            ".items | map(.id)",
            ".items | map(.meta.ok)",
            ".items | map({id, tag})",
            "[.items[] | select(.active) | .id]",
            "[.items[] | select(.active | not) | .id]",
            "[.items[] | select(.meta.ok) | .id]",
            "[.items[] | select(.meta.ok | not) | .id]",
            ".items | map(select(.active) | {id, val})",
            "[.scalars[] | select(.)]",
            "[.scalars[] | select(not)]",
            "[.scalars[] | select(.)] | length",
            "[.scalars[] | select(not)] | length",
            ".items | map(select(.active)) | length",
            ".empty | map(select(.active)) | length",
            ".nums | add",
            ".overflow | add",
            ".negZero | add",
            ".nums | min",
            ".nums | max",
            ".strs | add",
            ".strs | min",
            ".strs | max",
            ".empty | add",
            ".empty | min",
            ".empty | max",
            ".oneBool | add",
            "[.items[] | .val] | add",
            "[.items[] | .val] | min",
            "[.items[] | .val] | max",
            ".items | map(.val) | add",
            ".items | map(select(.active) | .val) | add",
            ".items | map(select(.active) | .val) | min",
            ".items | map(select(.active) | .val) | max",
            "[.items[] | select(.val > 0) | .tag] | add"
        };
        for (String expr : exprs) {
            JqProgram p = JqProgram.compile(expr);
            assertTrue(p.hasBytePathPlan(), "Expected BytePathPlan for: " + expr);
            JqValue expected = p.apply(tree);
            assertEquals(expected, p.apply(bytes), "bytes parity failed for: " + expr);
            assertEquals(expected, p.apply(doc), "doc parity failed for: " + expr);
        }

        // Error parity (must fall back and throw identical exception type)
        String[] errExprs = {
            ".nums | keys_unsorted",
            ".missing | keys_unsorted",
            ".m | map(.x)",
            ".missing | map(.x)",
            ".mixed | add",
            ".bools | add",
            ".m | add",
            ".m | min",
            ".m | max"
        };
        for (String expr : errExprs) {
            JqProgram p = JqProgram.compile(expr);
            assertThrows(RuntimeException.class, () -> p.apply(tree), "tree must throw: " + expr);
            assertThrows(RuntimeException.class, () -> p.apply(bytes), "bytes must throw: " + expr);
            assertThrows(RuntimeException.class, () -> p.apply(doc), "doc must throw: " + expr);
        }
    }

    @Test
    void bytePathPlanUnpairedSurrogateDoesNotMatchQuestionMark() {
        // Issue #267: cleanUtf8Key must reject unpaired surrogates across field, has, select, and projection plans
        byte[] doc = "{\"?-k\":42}".getBytes(StandardCharsets.UTF_8);
        ParseOptions trustUnique = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);

        JqProgram fieldProg = JqProgram.compile(".[\"\\uD800-k\"]");
        assertFalse(fieldProg.hasBytePathPlan());
        assertEquals(JqNull.NULL, fieldProg.apply(doc));
        assertEquals(JqNull.NULL, fieldProg.applyStrict(doc, trustUnique));

        JqProgram hasProg = JqProgram.compile("has(\"\\uD800-k\")");
        assertFalse(hasProg.hasBytePathPlan());
        assertEquals(JqBoolean.FALSE, hasProg.apply(doc));
        assertEquals(JqBoolean.FALSE, hasProg.applyStrict(doc, trustUnique));

        JqProgram projProg = JqProgram.compile("{out: .[\"\\uD800-k\"]}");
        assertFalse(projProg.hasBytePathPlan());
        assertEquals(JqObject.of("out", JqNull.NULL), projProg.apply(doc));
        assertEquals(JqObject.of("out", JqNull.NULL), projProg.applyStrict(doc, trustUnique));

        byte[] arrDoc = "[{\"x\":\"?-v\"}]".getBytes(StandardCharsets.UTF_8);
        JqProgram selectProg = JqProgram.compile("[.[] | select(.x == \"\\uD800-v\")]");
        assertEquals(JqArray.EMPTY, selectProg.apply(arrDoc));
        assertEquals(JqArray.EMPTY, selectProg.applyStrict(arrDoc, trustUnique));

        // Positive control: valid surrogate pair still compiles and matches
        byte[] pairDoc = "{\"\uD83D\uDE00-k\":99}".getBytes(StandardCharsets.UTF_8);
        JqProgram pairProg = JqProgram.compile(".[\"\\uD83D\\uDE00-k\"]");
        assertTrue(pairProg.hasBytePathPlan());
        assertEquals(JqNumber.of(99), pairProg.apply(pairDoc));
        assertEquals(JqNumber.of(99), pairProg.applyStrict(pairDoc, trustUnique));
    }
}
