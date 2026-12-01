package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Differential parity and contract tests for {@link JqDocument} and
 * {@link TapeParser} (lenient, strict, all {@link ParseOptions} policies,
 * non-zero slices, differential fuzz, and real benchmark fixtures).
 */
class JqDocumentTest {

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static void assertLenientParity(String json) {
        byte[] b = utf8(json);
        JqValue eager = JqValues.parse(b);
        JqDocument doc = JqValues.parseDocument(b);
        assertEquals(eager.type(), doc.type(), "Type mismatch for: " + json);
        JqValue materialized = doc.toJqValue();
        assertEquals(eager.toJsonString(), materialized.toJsonString(), "JSON mismatch for: " + json);
        // JqObject.equals is non-reflexive on lenient duplicate-key objects (get() always sees first);
        // assert equals() whenever the eager object itself is equal to a fresh re-parse.
        if (eager.equals(JqValues.parse(b))) {
            assertEquals(eager, materialized, "Value mismatch for: " + json);
        }
    }

    private static void assertStrictParity(String json, ParseOptions opts) {
        byte[] b = utf8(json);
        JqValue eager = JqValues.parseStrict(b, opts);
        JqDocument doc = JqValues.parseDocumentStrict(b, opts);
        assertEquals(eager.type(), doc.type(), "Strict type mismatch for: " + json);
        JqValue materialized = doc.toJqValue();
        assertEquals(eager.toJsonString(), materialized.toJsonString(), "Strict JSON mismatch for: " + json);
        if (eager.equals(JqValues.parseStrict(b, opts))) {
            assertEquals(eager, materialized, "Strict value mismatch for: " + json);
        }
    }

    private static void assertStrictRejectsBoth(byte[] b, ParseOptions opts, String label) {
        IllegalArgumentException eager = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(b, opts), "Expected eager reject: " + label);
        IllegalArgumentException tape = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseDocumentStrict(b, opts), "Expected tape reject: " + label);
        assertNotNull(eager.getMessage());
        assertNotNull(tape.getMessage());
    }

    @Test
    void lenientAllTypesAndEdgeCasesMatchEager() {
        String[] docs = {
                "", "   ", "null", "true", "false",
                "0", "-0", "42", "-123456789012345", "18446744073709551615",
                "18446744073709551616", "3.14", "-0.5e-10", "1e20", "1.751616",
                "\"\"", "\"hello\"", "\"a\\nb\\t\\\"\\\\\\/\\u0041\\ud83d\\ude00\"",
                "\"caf\u00e9 \ud83d\ude00\"",
                "{}", "[]", "[1,2,3]", "[[],{},[null,true,false,\"x\",-1.5]]",
                "{\"a\":1,\"b\":[2,{\"c\":\"d\"}],\"e\":null}",
                "{\"a\":1,\"a\":2}", // lenient keeps both
                "{\"\\u0061\":1,\"b\":2}",
                "NaN", "Infinity", "-Infinity",
                "[1,2,]", // lenient trailing comma
                "{\"a\":1" // lenient unterminated
        };
        for (String d : docs) {
            assertLenientParity(d);
        }
        // Single quote rejected identically in lenient mode (issue #166)
        assertThrows(IllegalArgumentException.class, () -> JqValues.parseDocument("'abc'"));
    }

    @Test
    void strictPoliciesMatchEager() {
        ParseOptions def = ParseOptions.defaults();
        ParseOptions trust = def.withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        ParseOptions keepLast = def.withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        ParseOptions bomReject = def.withBomPolicy(ParseOptions.BomPolicy.REJECT);
        ParseOptions nulReject = def.withNulPolicy(ParseOptions.NulPolicy.REJECT);
        ParseOptions loneReplace = def.withLoneSurrogatePolicy(ParseOptions.LoneSurrogatePolicy.REPLACE);

        // Valid strict docs
        assertStrictParity("{\"a\":1,\"b\":[true,false,null,\"x\\n\\ud83d\\ude00\"]}", def);
        assertStrictParity("{\"a\":1,\"a\":2}", trust);
        assertStrictParity("{\"a\":1,\"b\":2,\"a\":3}", keepLast);
        // KEEP_LAST: scalar overwritten by container, container overwritten by scalar, multiple overwrites
        assertStrictParity("{\"a\":1,\"b\":2,\"a\":{\"nested\":[1,2,3]},\"c\":4}", keepLast);
        assertStrictParity("{\"a\":{\"nested\":[1,2,3]},\"b\":2,\"a\":99,\"c\":4}", keepLast);
        assertStrictParity("{\"a\":1,\"b\":2,\"a\":3,\"a\":4,\"b\":5}", keepLast);
        // KEEP_LAST: escaped duplicate matching clean key
        assertStrictParity("{\"a\":1,\"b\":2,\"\\u0061\":3}", keepLast);
        // KEEP_LAST past DUP_LINEAR_MAX (32 keys -> hash table promotion)
        StringBuilder wideDup = new StringBuilder("{");
        for (int i = 0; i < 45; i++) {
            if (i > 0) wideDup.append(',');
            wideDup.append("\"k").append(i).append("\":").append(i);
        }
        wideDup.append(",\"k5\":999,\"k40\":888}");
        assertStrictParity(wideDup.toString(), keepLast);

        // REJECT duplicate keys (linear range, escaped-vs-clean, and >32-key table range)
        assertStrictRejectsBoth(utf8("{\"a\":1,\"a\":2}"), def, "dup-linear");
        assertStrictRejectsBoth(utf8("{\"a\":1,\"\\u0061\":2}"), def, "dup-escaped");
        assertStrictRejectsBoth(utf8(wideDup.toString()), def, "dup-wide");

        // Late divergence after an exempt prefix > 32 keys (sibling object repeats
        // 38 keys of a 40-key unique object, then repeats key 5): REJECT & KEEP_LAST
        StringBuilder unique40 = new StringBuilder("{");
        for (int i = 0; i < 40; i++) {
            if (i > 0) unique40.append(',');
            unique40.append("\"k").append(i).append("\":").append(i);
        }
        unique40.append('}');
        StringBuilder lateDiv = new StringBuilder("[").append(unique40).append(",{");
        for (int i = 0; i < 38; i++) {
            if (i > 0) lateDiv.append(',');
            lateDiv.append("\"k").append(i).append("\":").append(i + 100);
        }
        lateDiv.append(",\"k5\":999,\"k39\":39}]");
        assertStrictRejectsBoth(utf8(lateDiv.toString()), def, "late-div-reject");
        assertStrictParity(lateDiv.toString(), keepLast);

        // BOM strip vs reject
        byte[] bomDoc = new byte[3 + 7];
        bomDoc[0] = (byte) 0xEF; bomDoc[1] = (byte) 0xBB; bomDoc[2] = (byte) 0xBF;
        System.arraycopy(utf8("{\"a\":1}"), 0, bomDoc, 3, 7);
        assertEquals(JqValues.parseStrict(bomDoc, def), JqValues.parseDocumentStrict(bomDoc, def).toJqValue());
        assertStrictRejectsBoth(bomDoc, bomReject, "bom-reject");

        // NUL allow vs reject
        byte[] nulDoc = utf8("{\"a\":\"x\u0000y\"}");
        assertEquals(JqValues.parseStrict(nulDoc, def), JqValues.parseDocumentStrict(nulDoc, def).toJqValue());
        assertStrictRejectsBoth(nulDoc, nulReject, "nul-reject");

        // UTF-8 invalid
        assertStrictRejectsBoth(new byte[]{'"', (byte) 0xFF, '"'}, def, "bad-utf8");

        // Lone surrogates: reject vs replace (keys always reject)
        assertStrictRejectsBoth(utf8("\"\\ud800\""), def, "lone-high");
        assertStrictRejectsBoth(utf8("\"\\udc00\""), def, "lone-low");
        assertStrictRejectsBoth(utf8("{\"\\ud800\":1}"), loneReplace, "lone-key");
        assertStrictParity("\"\\ud800\"", loneReplace);
        assertStrictParity("\"\\udc00\"", loneReplace);

        // Depth limit
        String deepArr = "[".repeat(100) + "]".repeat(100);
        assertStrictParity(deepArr, def.withMaxDepth(100));
        assertStrictRejectsBoth(utf8(deepArr), def.withMaxDepth(99), "depth-array");
        String deepObj = "{\"a\":".repeat(50) + "1" + "}".repeat(50);
        assertStrictParity(deepObj, def.withMaxDepth(50));
        assertStrictRejectsBoth(utf8(deepObj), def.withMaxDepth(49), "depth-object");

        // Strict grammar errors
        String[] bad = {
                "tru", "fals", "nul", "NaN", "Infinity", "-Infinity",
                "-", "01", "1.", ".5", "1e", "1e+",
                "\"unterminated", "\"\\x\"", "\"\\u00zz\"",
                "{", "{\"a\":1,}", "{\"a\":1 \"b\":2}",
                "[", "[1,2,]", "[1 2]", "1 2", "{} x"
        };
        for (String s : bad) {
            assertStrictRejectsBoth(utf8(s), def, s);
        }
    }

    @Test
    void nonZeroSliceRespectsBounds() {
        byte[] padded = utf8("999{\"a\":123,\"b\":\"hi\"}888");
        JqDocument doc = JqValues.parseDocument(padded, 3, 19);
        assertEquals(19, doc.sourceByteLength());
        assertEquals("{\"a\":123,\"b\":\"hi\"}", doc.toJsonString());

        // Number ending right at slice boundary followed by trailing digits outside slice
        byte[] numPadded = utf8("XX123999");
        JqDocument numDoc = JqValues.parseDocumentStrict(numPadded, 2, 3, ParseOptions.defaults());
        assertEquals(JqNumber.of(123), numDoc.toJqValue());
    }

    @Test
    void randomizedDifferentialFuzz() {
        Random rng = new Random(0x7A9E);
        String[] keys = {"a", "b", "k1", "longer_key_name", "x\\ny", "\\u0061", ""};
        String[] vals = {
                "0", "-0", "1", "-42", "3.14", "1.5e-4", "18446744073709551616",
                "true", "false", "null", "\"\"", "\"hello\"", "\"a\\nb\"", "\"caf\u00e9\"",
                "{}", "[]", "[1,2]", "{\"n\":1}"
        };
        ParseOptions tu = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        ParseOptions kl = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        for (int round = 0; round < 3_000; round++) {
            StringBuilder sb = new StringBuilder();
            if (rng.nextInt(4) == 0) {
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
            assertLenientParity(json);
            assertStrictParity(json, tu);
            assertStrictParity(json, kl);
        }
    }

    @Test
    void benchmarkFixturesMaterializeIdentically() throws Exception {
        Path bd = Path.of("../jjq-benchmark/src/main/resources/benchmark-data");
        String[] files = {
                "twitter.json", "numbers-1mb.json", "strings-1mb.json",
                "nested-1mb.json", "flat-1mb.json", "wide-1mb.json",
                "production-upload-14mb.json"
        };
        ParseOptions def = ParseOptions.defaults();
        for (String name : files) {
            Path p = bd.resolve(name);
            if (!Files.exists(p)) continue;
            byte[] bytes = Files.readAllBytes(p);
            JqDocument doc = JqValues.parseDocumentStrict(bytes, def);
            JqValue eager = JqValues.parseStrict(bytes, def);
            assertEquals(eager, doc.toJqValue(), "Fixture mismatch: " + name);
            assertArrayEquals(JqValues.serializeToBytes(eager), doc.toJsonBytes(),
                    "Fixture toJsonBytes mismatch: " + name);
        }
    }

    @Test
    void tapeSerializationMatchesTreeByteForByte() throws Exception {
        ParseOptions keepLast = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        ParseOptions loneReplace = ParseOptions.defaults()
                .withLoneSurrogatePolicy(ParseOptions.LoneSurrogatePolicy.REPLACE);

        String[] docs = {
                "  {\n  \"a\": 1.0,\n  \"b\": \"hello\",\n  \"c\": \"\\u0041\\n\\t\",\n  \"d\": [true, false, null, -0, 18446744073709551616]\n}\n",
                "{\"\\u0061\":1,\"caf\\u00e9\":\"\\ud83d\\ude00\"}",
                "[]", "{}", "null", "true", "false", "42", "\"clean\""
        };
        for (String json : docs) {
            JqDocument doc = JqValues.parseDocumentStrict(utf8(json));
            byte[] expected = JqValues.serializeToBytes(doc.toJqValue());
            assertArrayEquals(expected, doc.toJsonBytes(), "toJsonBytes mismatch: " + json);
            var baos = new java.io.ByteArrayOutputStream();
            doc.writeTo(baos);
            assertArrayEquals(expected, baos.toByteArray(), "writeTo mismatch: " + json);
            assertEquals(doc.toJqValue().toJsonString(), doc.toJsonString(), "toJsonString mismatch: " + json);
        }

        // KEEP_LAST redirect serialization parity
        String dup = "{\"a\":1,\"b\":{\"x\":10},\"a\":{\"y\":[1,2]},\"b\":99,\"c\":3}";
        JqDocument klDoc = JqValues.parseDocumentStrict(utf8(dup), keepLast);
        assertArrayEquals(JqValues.serializeToBytes(klDoc.toJqValue()), klDoc.toJsonBytes());

        // LoneSurrogatePolicy.REPLACE serialization parity
        String lone = "{\"s\":\"a\\ud800b\"}";
        JqDocument lrDoc = JqValues.parseDocumentStrict(utf8(lone), loneReplace);
        assertArrayEquals(JqValues.serializeToBytes(lrDoc.toJqValue()), lrDoc.toJsonBytes());
    }
}
