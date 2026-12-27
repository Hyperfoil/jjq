package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Differential tests for lazy tape-backed containers returned by
 * {@link JqDocument#toLazyJqValue()} (issue #315): every JqObject/JqArray
 * operation must match eager materialization and direct tape serialization.
 */
class JqDocumentLazyValueTest {

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static void assertLazyMatches(String json, ParseOptions opts) {
        byte[] b = utf8(json);
        JqDocument doc = JqValues.parseDocumentStrict(b, opts);
        JqValue eager = JqValues.parseStrict(b, opts);
        JqValue materialized = doc.toJqValue();
        JqValue lazy = doc.toLazyJqValue();

        assertEquals(materialized.toJsonString(), lazy.toJsonString(), "lazy JSON mismatch: " + json);
        assertArrayEquals(JqValues.serializeToBytes(materialized), JqValues.serializeToBytes(lazy),
                "lazy serializeToBytes mismatch: " + json);
        assertEquals(materialized.type(), lazy.type(), "lazy type mismatch: " + json);
        assertEquals(materialized.toJavaObject(), lazy.toJavaObject(), "lazy toJavaObject mismatch: " + json);
        assertEquals(materialized.compareTo(lazy), 0, "lazy compareTo mismatch: " + json);
        assertEquals(lazy.compareTo(materialized), 0, "lazy reverse compareTo mismatch: " + json);

        if (materialized.equals(materialized)) {
            assertEquals(eager, lazy, "lazy equals eager mismatch: " + json);
            assertEquals(lazy, eager, "eager equals lazy mismatch: " + json);
            assertEquals(materialized.hashCode(), lazy.hashCode(), "lazy hashCode mismatch: " + json);
        }

        if (materialized instanceof JqObject eo) {
            JqObject lo = assertInstanceOf(JqObject.class, lazy);
            assertEquals(eo.size(), lo.size());
            assertTrue(eo.isArrayBacked());
            if (eo.size() > 0) assertFalse(lo.isArrayBacked());
            assertEquals(eo.keys(), lo.keys());
            assertEquals(new java.util.ArrayList<>(eo.values()), new java.util.ArrayList<>(lo.values()));
            if (eo.size() > 0) {
                assertEquals(eo.keyAt(0), lo.keyAt(0));
                assertEquals(eo.valueAt(0), lo.valueAt(0));
            }
            for (int i = 0; i < eo.size(); i++) {
                assertEquals(eo.keyAt(i), lo.keyAt(i));
                assertEquals(eo.valueAt(i), lo.valueAt(i));
                assertEquals(eo.indexOfKey(eo.keyAt(i)), lo.indexOfKey(lo.keyAt(i)));
            }
            assertEquals(eo.objectValue().keySet(), lo.objectValue().keySet());
            assertEquals(new java.util.ArrayList<>(eo.objectValue().values()),
                    new java.util.ArrayList<>(lo.objectValue().values()));
            for (String key : new java.util.LinkedHashSet<>(eo.keys())) {
                assertEquals(eo.get(key), lo.get(key));
                assertEquals(eo.objectValue().get(key), lo.objectValue().get(key));
                assertTrue(lo.has(key));
                assertEquals(eo.tryGet(key), lo.tryGet(key));
            }
            var eagerEntries = new java.util.ArrayList<String>();
            var lazyEntries = new java.util.ArrayList<String>();
            for (Map.Entry<String, JqValue> entry : eo.objectValue().entrySet()) {
                eagerEntries.add(entry.getKey() + "=" + entry.getValue().toJsonString());
            }
            for (Map.Entry<String, JqValue> entry : lo.objectValue().entrySet()) {
                lazyEntries.add(entry.getKey() + "=" + entry.getValue().toJsonString());
            }
            assertEquals(eagerEntries, lazyEntries);
            assertEquals(eo.get("missing"), lo.get("missing"));
            assertTrue(lo.tryGet("missing").isEmpty());
            assertFalse(lo.has("missing"));
            assertEquals(-1, lo.indexOfKey("missing"));
            assertEquals(eo.valuesAsList(), lo.valuesAsList());
            var eagerKeys = new java.util.ArrayList<String>();
            var lazyKeys = new java.util.ArrayList<String>();
            eo.forEach((k, v) -> eagerKeys.add(k + "=" + v.toJsonString()));
            lo.forEach((k, v) -> lazyKeys.add(k + "=" + v.toJsonString()));
            assertEquals(eagerKeys, lazyKeys);
            assertEquals(eo.sortedKeysAsArray(), lo.sortedKeysAsArray());
        } else if (materialized instanceof JqArray ea) {
            JqArray la = assertInstanceOf(JqArray.class, lazy);
            assertEquals(ea.size(), la.size());
            assertEquals(ea.first(), la.first());
            assertEquals(ea.last(), la.last());
            assertEquals(ea.arrayValue(), la.arrayValue());
            for (int i = 0; i < ea.size(); i++) {
                assertEquals(ea.get(i), la.get(i));
                assertEquals(ea.elementAt(i), la.elementAt(i));
                assertTrue(la.has(i));
                assertEquals(ea.get(-1 - i), la.get(-1 - i));
            }
            assertFalse(la.has(ea.size()));
            assertEquals(ea.slice(0, Math.min(2, ea.size())), la.slice(0, Math.min(2, ea.size())));
            assertEquals(ea.stream().toList(), la.stream().toList());
            JqValue replacement = JqString.of("replaced");
            if (ea.size() > 0) {
                assertEquals(ea.with(0, replacement), la.with(0, replacement));
                assertEquals(ea.append(replacement), la.append(replacement));
            }
        }
    }

    @Test
    void lazyValuesMatchEagerAcrossScalarsContainersPoliciesAndEscapes() {
        ParseOptions tu = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        ParseOptions kl = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        ParseOptions lr = ParseOptions.defaults()
                .withLoneSurrogatePolicy(ParseOptions.LoneSurrogatePolicy.REPLACE);
        String[] docs = {
                "null", "true", "false", "0", "-0", "42", "-123456789012345",
                "18446744073709551616", "3.14", "1e-5", "\"\"", "\"hello\"",
                "\"a\\nb\\t\\\"\\\\\\/\\u0041\\ud83d\\ude00\"", "\"caf\u00e9\"",
                "{}", "[]", "[1,2,3]", "[[],{},[null,true,false,\"x\",-1.5]]",
                "{\"a\":1,\"b\":[2,{\"c\":\"d\"}],\"e\":null}",
                "{\"x\":{\"y\":[1,2,{\"z\":true}]},\"longer_key_name\":\"v\"}",
                "{\"\\u0061\":1,\"b\":2}",
                "[[1,[2,[3,[4]]]],{\"a\":{\"b\":{\"c\":{} }}}]"
        };
        for (String d : docs) {
            assertLazyMatches(d, tu);
        }
        // KEEP_LAST redirects in nested objects / arrays
        String[] keepLast = {
                "{\"a\":1,\"b\":{\"x\":10},\"a\":{\"y\":[1,2]},\"b\":99,\"c\":3}",
                "[{\"id\":1,\"v\":\"old\",\"v\":\"new\",\"n\":10},{\"id\":2,\"v\":{\"big\":1},\"v\":\"flat\",\"n\":20}]"
        };
        for (String d : keepLast) {
            assertLazyMatches(d, kl);
        }
        assertLazyMatches("{\"s\":\"a\\ud800b\"}", lr);
        assertLazyMatches("{\"s\":\"\\ud83d\\ude00\"}", lr);
        assertLazyMatches("{\"\\ud83d\":1,\"\\ud83d\\u0041\":2,\"ok\":\"\\udc00\"}", lr);

        // Lazy object lookups and overlay mutations on replaced lone-surrogate keys
        String loneKeyJson = "{\"\\ud83d\":1,\"b\":2}";
        JqValue eagerLone = JqValues.parseStrict(loneKeyJson, lr);
        JqValue lazyLone = JqValues.parseDocumentStrict(loneKeyJson, lr).toLazyJqValue();
        assertEquals(JqNumber.of(1), lazyLone.getField("\uFFFD"));
        assertTrue(((JqObject) lazyLone).has("\uFFFD"));
        assertEquals(eagerLone.withField("\uFFFD", JqNumber.of(99)),
                lazyLone.withField("\uFFFD", JqNumber.of(99)));
        assertEquals(((JqObject) eagerLone).without("\uFFFD"), ((JqObject) lazyLone).without("\uFFFD"));
    }

    @Test
    void lazyObjectMutationsAndViewsMatchEager() {
        String json = "{\"a\":1,\"b\":{\"x\":[1,2]},\"c\":\"hi\"}";
        JqValue eager = JqValues.parse(json);
        JqValue lazy = JqValues.parseDocument(json).toLazyJqValue();
        JqValue replacement = JqNumber.of(99);

        assertEquals(eager.withField("a", replacement), lazy.withField("a", replacement));
        assertEquals(eager.withField("d", replacement), lazy.withField("d", replacement));
        assertEquals(eager.withField("b", replacement), lazy.withField("b", replacement));
        JqObject eo = (JqObject) eager;
        JqObject lo = (JqObject) lazy;
        assertEquals(eo.without("b"), lo.without("b"));
        assertEquals(eo.without("missing"), lo.without("missing"));
        JqObject other = JqValues.parse("{\"b\":\"override\",\"d\":\"new\"}") instanceof JqObject o ? o : null;
        assertEquals(eo.merge(other), lo.merge(other));
        assertEquals(lo.merge(other), eo.merge(other));
        JqObject deepOther = (JqObject) JqValues.parse("{\"b\":{\"y\":3}}");
        assertEquals(eo.deepMerge(deepOther), lo.deepMerge(deepOther));

        // Nested lazy containers remain functional after property access.
        JqValue nestedLazy = lo.get("b");
        assertEquals(JqValues.parse("{\"x\":[1,2]}"), nestedLazy);
        assertEquals(JqValues.parse("[1,2]"), nestedLazy.getField("x"));
        assertEquals(2, nestedLazy.getField("x").length());
        assertEquals(2, nestedLazy.getField("x").getElement(1).asInt(0));
    }

    @Test
    void lazyHashCodeAndSerializationMatchForLargeAndEscapedObjects() {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < 70; i++) {
            if (i > 0) sb.append(',');
            sb.append("\"key_").append(i).append("\":").append(i % 7 == 0 ? "\"v\\n" + i + "\"" : i);
        }
        sb.append('}');
        assertLazyMatches(sb.toString(), ParseOptions.defaults());
    }

    @Test
    void randomizedLazyContainerDifferential() {
        Random rng = new Random(0x315);
        String[] keys = {"a", "b", "k1", "longer_key_name", "x\\ny", "\\u0061", ""};
        String[] vals = {
                "0", "-0", "1", "-42", "3.14", "1.5e-4", "18446744073709551616",
                "true", "false", "null", "\"\"", "\"hello\"", "\"a\\nb\"", "\"caf\u00e9\"",
                "{}", "[]", "[1,2]", "{\"n\":1}", "{\"x\":[{\"y\":\"z\"}]}"
        };
        ParseOptions kl = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        ParseOptions tu = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        for (int round = 0; round < 300; round++) {
            StringBuilder sb = new StringBuilder();
            boolean array = rng.nextInt(4) == 0;
            if (array) {
                sb.append('[');
                int n = rng.nextInt(10);
                for (int i = 0; i < n; i++) {
                    if (i > 0) sb.append(',');
                    sb.append(vals[rng.nextInt(vals.length)]);
                }
                sb.append(']');
            } else {
                sb.append('{');
                int n = rng.nextInt(12);
                for (int i = 0; i < n; i++) {
                    if (i > 0) sb.append(',');
                    sb.append('"').append(keys[rng.nextInt(keys.length)]).append("\":")
                            .append(vals[rng.nextInt(vals.length)]);
                }
                sb.append('}');
            }
            String json = sb.toString();
            assertLazyMatches(json, tu);
            assertLazyMatches(json, kl);
        }
    }

    @Test
    void uncleanKeysSerializeLikeEagerMaterializationAndToJsonString() {
        byte[][] lenientInputs = {
                {'{', '"', 'a', '\n', 'b', '"', ':', '1', '}'},
                {'{', '"', 'a', '\t', 'b', '"', ':', '1', '}'},
                {'{', '"', 'a', (byte) 0xFF, 'b', '"', ':', '1', '}'},
                "{\"\\uD800\":1}".getBytes(StandardCharsets.UTF_8),
                "{\"\\u0061\\n\":1}".getBytes(StandardCharsets.UTF_8)
        };
        for (byte[] input : lenientInputs) {
            JqValue materialized = JqValues.parseDocument(input).toJqValue();
            JqValue lazy = JqValues.parseDocument(input).toLazyJqValue();
            byte[] expected = JqValues.serializeToBytes(materialized);
            assertArrayEquals(expected, JqValues.serializeToBytes(lazy),
                    "lazy bytes mismatch for " + Arrays.toString(input));
            assertArrayEquals(lazy.toJsonString().getBytes(StandardCharsets.UTF_8), expected,
                    "lazy JSON string mismatch for " + Arrays.toString(input));
            assertArrayEquals(expected, JqValues.parseDocument(input).toJsonBytes());
        }
        ParseOptions trustUnique = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        for (byte[] input : new byte[][]{
                {'{', '"', 'a', '\n', 'b', '"', ':', '1', '}'},
                {'{', '"', 'a', '\t', 'b', '"', ':', '1', '}'}}) {
            JqValue materialized = JqValues.parseDocumentStrict(input, trustUnique).toJqValue();
            JqValue lazy = JqValues.parseDocumentStrict(input, trustUnique).toLazyJqValue();
            assertArrayEquals(JqValues.serializeToBytes(materialized),
                    JqValues.serializeToBytes(lazy));
        }
    }

    @Test
    void wideTapeObjectUsesIndexedLookupsAndPreservesEagerSemantics() {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < 1_000; i++) {
            if (i > 0) sb.append(',');
            sb.append("\"key_").append(i).append("\":").append(i);
        }
        sb.append('}');
        byte[] bytes = utf8(sb.toString());
        JqValue eager = JqValues.parse(bytes);
        JqValue lazy = JqValues.parseDocument(bytes).toLazyJqValue();
        assertEquals(eager, lazy);
        assertEquals(lazy, eager);
        assertEquals(0, eager.compareTo(lazy));
        assertEquals(0, lazy.compareTo(eager));
        assertEquals(eager.hashCode(), lazy.hashCode());
        JqObject eo = (JqObject) eager;
        JqObject lo = (JqObject) lazy;
        for (int i = 0; i < 1_000; i++) {
            String key = "key_" + i;
            assertEquals(i, lo.get(key).asInt(-1));
            assertTrue(lo.has(key));
            assertEquals(i, lo.indexOfKey(key));
            assertEquals(i, lo.tryGet(key).orElseThrow().asInt(-1));
            assertEquals(key, lo.keyAt(i));
            assertEquals(eo.valueAt(i), lo.valueAt(i));
        }
        assertFalse(lo.has("missing"));
        assertTrue(lo.tryGet("missing").isEmpty());
        assertEquals(-1, lo.indexOfKey("missing"));
        assertArrayEquals(JqValues.serializeToBytes(eager), JqValues.serializeToBytes(lazy));
    }

    @Test
    void lazyRootObjectsAndArraysWorkWithRealFixtures() throws Exception {
        java.nio.file.Path bd = java.nio.file.Path.of(
                "../jjq-benchmark/src/main/resources/benchmark-data");
        for (String name : List.of("twitter.json", "numbers-1mb.json")) {
            java.nio.file.Path p = bd.resolve(name);
            if (!java.nio.file.Files.exists(p)) continue;
            byte[] bytes = java.nio.file.Files.readAllBytes(p);
            JqDocument doc = JqValues.parseDocument(bytes);
            JqValue lazy = doc.toLazyJqValue();
            JqValue eager = doc.toJqValue();
            assertEquals(eager, lazy, "fixture equality: " + name);
            assertEquals(eager.hashCode(), lazy.hashCode(), "fixture hash: " + name);
            assertEquals(eager.toJsonString(), lazy.toJsonString(), "fixture JSON: " + name);
            assertArrayEquals(JqValues.serializeToBytes(eager), JqValues.serializeToBytes(lazy),
                    "fixture bytes: " + name);
        }
    }

    @Test
    void tapeKeyLookupAsciiNonAsciiEscapedAndKeepLastParity() {
        // Issue #349: linear (<= HASH_THRESHOLD) and indexed (> HASH_THRESHOLD) lookups
        // across empty, ASCII, UTF-8 (2/3/4-byte), escaped, lenient invalid-UTF-8, and TAG_SKIP keys.
        ParseOptions keepLast = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        String linearJson = "{\"\":0,\"a\":1,\"dup\":10,\"café\":2,\"€\":3,\"😀\":4,"
                + "\"\\u0062\":5,\"\\u00e9\":6,\"dup\":20,\"long_ascii_key\":7}";
        JqObject linEager = (JqObject) JqValues.parseStrict(linearJson, keepLast);
        JqObject linLazy = (JqObject) JqValues.parseDocumentStrict(utf8(linearJson), keepLast).toLazyJqValue();

        String[] linearQueries = {
                "", "a", "b", "dup", "café", "€", "😀", "é", "long_ascii_key",
                "x", "aa", "cafX", "café!", "😀😀", "nonexistent_longer_key", "missing"
        };
        for (String q : linearQueries) {
            assertEquals(linEager.has(q), linLazy.has(q), "linear has: " + q);
            assertEquals(linEager.get(q), linLazy.get(q), "linear get: " + q);
            assertEquals(linEager.indexOfKey(q), linLazy.indexOfKey(q), "linear indexOfKey: " + q);
            assertEquals(linEager.tryGet(q), linLazy.tryGet(q), "linear tryGet: " + q);
        }

        // Lenient invalid UTF-8 byte 0xFF decodes to U+FFFD (klen == len == 1, non-ASCII)
        byte[] invalidKeyJson = new byte[]{'{', '"', (byte) 0xFF, '"', ':', '9', ',', '"', 'k', '"', ':', '1', '}'};
        JqObject invEager = (JqObject) JqValues.parse(invalidKeyJson);
        JqObject invLazy = (JqObject) JqValues.parseDocument(invalidKeyJson).toLazyJqValue();
        assertEquals(invEager.get("\uFFFD"), invLazy.get("\uFFFD"));
        assertEquals(0, invLazy.indexOfKey("\uFFFD"));
        assertEquals(1L, invLazy.get("k").longValue());
        assertEquals(1, invLazy.indexOfKey("k"));
        assertFalse(invLazy.has("x"));

        // Indexed (> HASH_THRESHOLD) with mixed ASCII, UTF-8, escaped, and KEEP_LAST keys
        StringBuilder wide = new StringBuilder("{\"dup\":1,\"café\":100,\"😀\":200,\"\\u007a\":300");
        for (int i = 0; i < 40; i++) {
            wide.append(",\"f").append(i).append("\":").append(i);
        }
        wide.append(",\"dup\":999,\"\\u00e9\":400}");
        byte[] wideBytes = utf8(wide.toString());
        JqObject wideEager = (JqObject) JqValues.parseStrict(wideBytes, keepLast);
        JqObject wideLazy = (JqObject) JqValues.parseDocumentStrict(wideBytes, keepLast).toLazyJqValue();
        // Warm past TAPE_INDEX_THRESHOLD so findTapeKeyIdxIndexed / indexed findTapeOrdinal run
        for (int i = 0; i < 20; i++) {
            assertEquals(i, wideLazy.get("f" + i).asInt(-1));
        }
        String[] indexedQueries = {
                "dup", "café", "😀", "z", "é", "f0", "f39",
                "x", "f00", "cafX", "😀!", "completely_missing_long_key"
        };
        for (String q : indexedQueries) {
            assertEquals(wideEager.has(q), wideLazy.has(q), "indexed has: " + q);
            assertEquals(wideEager.get(q), wideLazy.get(q), "indexed get: " + q);
            assertEquals(wideEager.indexOfKey(q), wideLazy.indexOfKey(q), "indexed indexOfKey: " + q);
            assertEquals(wideEager.tryGet(q), wideLazy.tryGet(q), "indexed tryGet: " + q);
        }
    }
}
