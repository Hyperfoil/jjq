package io.hyperfoil.tools.jjq;

import io.hyperfoil.tools.jjq.value.*;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end query parity tests for {@link JqProgram#apply(JqDocument)} and
 * {@link JqProgram#applyAll(JqDocument)} across all nine {@link BytePathPlan}
 * shapes, {@code KEEP_LAST} tape redirects, uniform-array ordinal caching,
 * general VM fallback, and real benchmark fixtures.
 */
class JqDocumentQueryTest {

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static void assertMatchesEager(String expr, String json) {
        byte[] b = utf8(json);
        JqProgram prog = JqProgram.compile(expr);
        JqValue expected = prog.apply(JqValues.parse(b));
        JqValue actual = prog.apply(JqValues.parseDocument(b));
        assertEquals(expected, actual, "Lenient doc value mismatch for: " + expr);
        assertEquals(expected.toJsonString(), actual.toJsonString(), "Lenient doc JSON mismatch for: " + expr);
    }

    private static void assertMatchesStrict(String expr, String json, ParseOptions opts) {
        byte[] b = utf8(json);
        JqProgram prog = JqProgram.compile(expr);
        JqValue expected = prog.apply(JqValues.parseStrict(b, opts));
        JqValue actual = prog.apply(JqValues.parseDocumentStrict(b, opts));
        assertEquals(expected, actual, "Strict doc value mismatch for: " + expr);
        assertEquals(expected.toJsonString(), actual.toJsonString(), "Strict doc JSON mismatch for: " + expr);
    }

    private static void assertErrorMatchesEager(String expr, String json) {
        byte[] b = utf8(json);
        JqProgram prog = JqProgram.compile(expr);
        RuntimeException expected = assertThrows(RuntimeException.class,
                () -> prog.apply(JqValues.parse(b)));
        RuntimeException actual = assertThrows(RuntimeException.class,
                () -> prog.apply(JqValues.parseDocument(b)));
        assertEquals(expected.getClass(), actual.getClass(), "Exception class for: " + expr);
        assertEquals(expected.getMessage(), actual.getMessage(), "Exception message for: " + expr);
    }

    @Test
    void allNinePlanShapesMatchEagerOnLenientAndStrictDocuments() {
        String json = "{\"user\":\"alice\",\"n\":42,\"neg\":-3.5,\"flag\":true,\"z\":null,"
                + "\"cfg\":{\"build\":\"b1\",\"kernel\":\"k1\",\"extra\":[1,2]},"
                + "\"items\":["
                + "{\"id\":1,\"status\":\"ok\",\"score\":10,\"meta\":{\"tag\":\"a\"}},"
                + "{\"id\":2,\"status\":\"err\",\"score\":-5,\"meta\":{\"tag\":\"b\"}},"
                + "{\"id\":3,\"status\":\"\\u006fk\",\"score\":10.0,\"meta\":{\"tag\":\"a\"}},"
                + "null"
                + "]}";
        String[] exprs = {
                // CHAIN
                ".user", ".cfg.kernel", ".items[0].meta.tag", ".items[99]", ".missing.deep",
                // COLLECT_FIELD
                "[.items[] | .id]", "[.items[] | .meta.tag]",
                // OBJECT_CONSTRUCT
                "{user, n, missing}", ".cfg | {b: .build, k: .kernel, b2: .build}",
                // COLLECT_OBJECT
                "[.items[] | {id, status}]", "[.items[] | {i: .id, s: .status}]",
                // COLLECT_SELECT (all 3 tail modes + escaped string + numeric + null)
                "[.items[] | select(.status == \"ok\") | .id]",
                "[.items[] | select(.status != \"ok\") | {id, score}]",
                "[.items[] | select(.score >= 10)]",
                "[.items[] | select(.score < 0) | .id]",
                "[.items[] | select(.status == null) | .id]",
                // LENGTH
                "length", ".items | length", ".cfg | length", ".user | length",
                ".missing | length", ".z | length", ".neg | length",
                // KEYS
                "keys", ".cfg | keys", ".items | keys",
                // TYPE
                "type", ".user | type", ".n | type", ".flag | type", ".z | type",
                ".cfg | type", ".items | type", ".missing | type",
                // HAS
                "has(\"user\")", "has(\"nope\")", ".cfg | has(\"build\")",
                ".items | has(0)", ".items | has(3)", ".items | has(4)",
                // General fallback (VM)
                ".", "reduce .items[] as $x (0; . + ($x.id // 0))",
                ".items | map(.id) | sort"
        };
        ParseOptions strict = ParseOptions.defaults();
        for (String expr : exprs) {
            assertMatchesEager(expr, json);
            assertMatchesStrict(expr, json, strict);
        }
        // Error parity
        assertErrorMatchesEager(".missing | keys", json);
        assertErrorMatchesEager(".flag | length", json);
        assertErrorMatchesEager(".user | has(\"a\")", json);
        assertErrorMatchesEager(".items | has(\"a\")", json);
        assertErrorMatchesEager(".a", "[1,2]");
    }

    @Test
    void keepLastTapeRedirectsWorkAcrossAllQueryShapes() {
        ParseOptions keepLast = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        // Overwrites: scalar -> object, object -> scalar, multiple overwrites, nested
        String json = "{\"a\":1,\"b\":{\"x\":10,\"y\":20},\"a\":{\"nested\":[1,2,3]},"
                + "\"b\":99,\"c\":\"keep\",\"a\":42}";
        String[] exprs = {
                ".a", ".b", ".c", "{a, b, c}", "length", "keys", "keys_unsorted",
                ".a | type", ".b | type", "has(\"a\")", "has(\"b\")", "has(\"c\")", "has(\"x\")"
        };
        for (String expr : exprs) {
            assertMatchesStrict(expr, json, keepLast);
        }
        // Inside an array of objects with KEEP_LAST duplicates
        String arr = "[{\"id\":1,\"v\":\"old\",\"v\":\"new\",\"n\":10},{\"id\":2,\"v\":{\"big\":1},\"v\":\"flat\",\"n\":20}]";
        assertMatchesStrict("[.[] | .v]", arr, keepLast);
        assertMatchesStrict("map(.v)", arr, keepLast);
        assertMatchesStrict("[.[] | {id, v}]", arr, keepLast);
        assertMatchesStrict("[.[] | select(.v == \"new\") | .id]", arr, keepLast);
        assertMatchesStrict("map(select(.v == \"new\")) | length", arr, keepLast);
        assertMatchesStrict("map(.n) | add", arr, keepLast);
        assertMatchesStrict("map(.n) | max", arr, keepLast);
    }

    @Test
    void ordinalCacheSoundnessOnTrickyObjectArrays() {
        // Element 0 is flat with "b" at delta 3; element 1 has a nested "b" at delta 3;
        // element 2 has string value "b" at delta 2; element 3 has lenient duplicate "b" earlier.
        String tricky = "[{\"a\":1,\"b\":2},{\"x\":{\"b\":99},\"b\":5},{\"a\":\"b\",\"b\":7},{\"b\":10,\"a\":0,\"b\":20}]";
        assertMatchesEager("[.[] | .b]", tricky);
        assertMatchesEager("[.[] | select(.b == 5) | .b]", tricky);
        assertMatchesEager("[.[] | select(.b == 10) | .b]", tricky);
        assertMatchesEager("[.[] | {b}]", tricky);

        // Strict version (unique keys): exercises the fast ordinal-cached path
        String strictTricky = "[{\"a\":1,\"b\":2},{\"x\":{\"b\":99},\"b\":5},{\"a\":\"b\",\"b\":7},{\"b\":10,\"a\":0}]";
        ParseOptions def = ParseOptions.defaults();
        assertMatchesStrict("[.[] | .b]", strictTricky, def);
        assertMatchesStrict("[.[] | select(.b > 3) | .b]", strictTricky, def);
    }

    @Test
    void applyAllSupportsFastPlansAndMultiOutputFallback() {
        JqDocument doc = JqValues.parseDocument("{\"items\":[1,2,3],\"user\":\"alice\"}");
        assertEquals(List.of(JqString.of("alice")), JqProgram.compile(".user").applyAll(doc));
        assertEquals(List.of(JqNumber.of(3)), JqProgram.compile(".items | length").applyAll(doc));
        assertEquals(List.of(JqNumber.of(1), JqNumber.of(2), JqNumber.of(3)),
                JqProgram.compile(".items[]").applyAll(doc));
    }

    @Test
    void generalQueriesMatchEagerOnLenientAndStrictDocuments() {
        String json = "{\"statuses\":["
                + "{\"id\":1,\"user\":{\"screen_name\":\"alice\",\"lang\":\"en\",\"followers_count\":10},\"retweet_count\":3,\"score\":1.5},"
                + "{\"id\":2,\"user\":{\"screen_name\":\"bob\",\"lang\":\"ja\",\"followers_count\":30},\"retweet_count\":0,\"score\":-2},"
                + "{\"id\":3,\"user\":{\"screen_name\":\"carol\",\"lang\":\"en\",\"followers_count\":20},\"retweet_count\":7,\"score\":4},"
                + "{\"id\":4,\"user\":{\"screen_name\":\"dave\",\"lang\":\"ja\",\"followers_count\":5},\"retweet_count\":2,\"score\":-0.5}"
                + "],\"meta\":{\"count\":4,\"ok\":true,\"flag\":null}}";
        String[] exprs = {
                ".statuses | group_by(.user.lang) | map({lang: .[0].user.lang, n: length})",
                ".statuses | map(.retweet_count + 1) | add",
                ".statuses | map(.score * 2 - 1) | add",
                ".statuses | map(\"\\(.user.screen_name): \\(.retweet_count)\")",
                ".statuses | sort_by(.user.followers_count) | map(.id)",
                ".statuses | sort_by(.score) | map(.user.screen_name)",
                ".statuses[] | select(.user.lang == \"en\" and .retweet_count > 0) | {id, lang: .user.lang}",
                ".statuses[] | select(.retweet_count > 0 and .score < 5) | .id",
                "select(.meta.ok and .meta.count == 4) | {count: .meta.count, first: .statuses[0].user.screen_name}",
                "{n: (.statuses | length), langs: (.statuses | group_by(.user.lang) | map(.[0].user.lang))}",
                ".statuses | map(.user.lang) | unique",
                ".statuses | map(.user) | map({name: .screen_name, followers: .followers_count})",
                ".meta | to_entries | map(\"\\(.key)=\\(.value)\") | sort",
                ".statuses | map(.id) | length"
        };
        ParseOptions strict = ParseOptions.defaults();
        for (String expr : exprs) {
            JqProgram prog = JqProgram.compile(expr);
            JqValue expected = prog.apply(JqValues.parse(utf8(json)));
            JqValue actual = prog.apply(JqValues.parseDocument(utf8(json)));
            assertEquals(expected, actual, "Lenient lazy doc mismatch for: " + expr);
            assertEquals(expected.toJsonString(), actual.toJsonString(), "Lenient lazy doc JSON mismatch for: " + expr);
            JqValue expectedStrict = prog.apply(JqValues.parseStrict(utf8(json), strict));
            JqValue actualStrict = prog.apply(JqValues.parseDocumentStrict(utf8(json), strict));
            assertEquals(expectedStrict, actualStrict, "Strict lazy doc mismatch for: " + expr);
            assertEquals(expectedStrict.toJsonString(), actualStrict.toJsonString(), "Strict lazy doc JSON mismatch for: " + expr);
        }
        // Error parity for lazy general queries
        assertErrorMatchesEager("group_by(.user.lang)", json);
        assertErrorMatchesEager("map(.retweet_count + 1)", json);
        assertErrorMatchesEager(".statuses | map(.retweet_count) | add | .[]", json);
    }

    @Test
    void benchmarkFixturesQueryParity() throws Exception {
        Path bd = Path.of("../jjq-benchmark/src/main/resources/benchmark-data");
        ParseOptions tu = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);

        Path prod = bd.resolve("production-upload-14mb.json");
        if (Files.exists(prod)) {
            byte[] bytes = Files.readAllBytes(prod);
            JqValue eager = JqValues.parseStrict(bytes, tu);
            JqDocument doc = JqValues.parseDocumentStrict(bytes, tu);
            String[] prodExprs = {
                    ".user",
                    ".autobench_workload.data[0].results.autobench_results",
                    "[.stressng_workload.data[] | .sample_uuid]",
                    "[.autobench_workload.data[0].pcp_time_series[] | .[\"mem.util.used\"]]",
                    "{user, uuid, run_id, start_time, end_time}",
                    ".rhivos_config | {build, model, kernel, architecture}",
                    ".autobench_workload.data[0].pcp_time_series | length",
                    ".autobench_workload.data[0].pcp_time_series[0] | keys",
                    "[.stressng_workload.data[] | {sample_uuid, test_results}]",
                    ".autobench_workload.data[0].pcp_time_series | type",
                    ".rhivos_config | has(\"kernel\")",
                    ".autobench_workload.data[0].pcp_time_series | has(100)",
                    "[.autobench_workload.data[0].pcp_time_series[] | select(.[\"mem.util.used\"] == \"0\") | .timestamp]",
                    ".autobench_workload.data[0].pcp_time_series | group_by(.[\"hinv.ncpu\"]) | map({k: .[0][\"hinv.ncpu\"], n: length})",
                    ".autobench_workload.data[0].pcp_time_series | map(.[\"mem.util.used\"] | tonumber? // 0) | add",
                    ".stressng_workload.data | map({id: .sample_uuid, n: (.pcp_time_series | length), label: \"job-\\(.sample_uuid)\"})",
                    ".autobench_workload.data[0].pcp_time_series | sort_by(.Time) | .[0].Time",
                    "select(.user != null and .run_id == \"benchmark-run\" and (.description | length) > 0) | {user, run_id}",
                    ".rhivos_config | {model, kernel, arch: .architecture, n: (.installed_rpms | length)}"
            };
            for (String expr : prodExprs) {
                JqProgram p = JqProgram.compile(expr);
                assertEquals(p.apply(eager), p.apply(doc), "Prod doc parity failed for: " + expr);
            }
        }

        Path tw = bd.resolve("twitter.json");
        if (Files.exists(tw)) {
            byte[] bytes = Files.readAllBytes(tw);
            JqValue eager = JqValues.parseStrict(bytes, tu);
            JqDocument doc = JqValues.parseDocumentStrict(bytes, tu);
            String[] twExprs = {
                    ".search_metadata.count",
                    ".statuses | length",
                    "[.statuses[] | select(.metadata.iso_language_code == \"ja\") | .id]",
                    "[.statuses[] | select(.retweet_count > 0) | {id, retweet_count}]",
                    ".statuses | group_by(.user.lang) | map({lang: .[0].user.lang, n: length})",
                    ".statuses | map(.retweet_count + 1) | add",
                    ".statuses | map(\"\\(.user.screen_name): \\(.retweet_count)\") | .[0:2]",
                    ".statuses | sort_by(.user.followers_count) | .[0:3] | map(.id)",
                    ".statuses[] | select(.user.lang == \"en\" and .retweet_count > 0) | {id, lang: .user.lang}",
                    "{count: (.statuses | length), first: .statuses[0].user.screen_name}"
            };
            for (String expr : twExprs) {
                JqProgram p = JqProgram.compile(expr);
                assertEquals(p.apply(eager), p.apply(doc), "Twitter doc parity failed for: " + expr);
            }
        }

        Path num = bd.resolve("numbers-1mb.json");
        if (Files.exists(num)) {
            byte[] bytes = Files.readAllBytes(num);
            JqValue eager = JqValues.parseStrict(bytes, tu);
            JqDocument doc = JqValues.parseDocumentStrict(bytes, tu);
            String[] numExprs = {
                    "length",
                    ".[0].cpu",
                    "[.[] | select(.err > 0) | .ts]",
                    "[.[] | select(.cpu >= 50) | {ts, cpu}]"
            };
            for (String expr : numExprs) {
                JqProgram p = JqProgram.compile(expr);
                assertEquals(p.apply(eager), p.apply(doc), "Numbers doc parity failed for: " + expr);
            }
        }
    }
}
