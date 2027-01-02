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

        // Lone surrogates: reject vs replace (both values and object keys)
        assertStrictRejectsBoth(utf8("\"\\ud800\""), def, "lone-high");
        assertStrictRejectsBoth(utf8("\"\\udc00\""), def, "lone-low");
        assertStrictRejectsBoth(utf8("{\"\\ud800\":1}"), def, "lone-key-high-reject");
        assertStrictRejectsBoth(utf8("{\"\\udc00\":1}"), def, "lone-key-low-reject");
        assertStrictParity("\"\\ud800\"", loneReplace);
        assertStrictParity("\"\\udc00\"", loneReplace);
        assertStrictParity("{\"\\ud800\":1}", loneReplace);
        assertStrictParity("{\"\\udc00\":1}", loneReplace);
        assertStrictParity("{\"\\ud83d\\u0041\":1}", loneReplace);
        assertStrictParity("{\"\\ud83d\\ud83e\":1}", loneReplace);
        assertStrictParity("{\"\\ud83d\\ud83d\\ude00\":1}", loneReplace);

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

        // LoneSurrogatePolicy.REPLACE serialization parity (values and keys)
        for (String lone : new String[]{"{\"s\":\"a\\ud800b\"}", "{\"\\ud83d\":\"a\\ud800b\"}"}) {
            JqDocument lrDoc = JqValues.parseDocumentStrict(utf8(lone), loneReplace);
            assertArrayEquals(JqValues.serializeToBytes(lrDoc.toJqValue()), lrDoc.toJsonBytes(), lone);
        }
    }

    @Test
    void loneSurrogateKeyDuplicatePoliciesMatchEager() {
        ParseOptions reject = ParseOptions.defaults()
                .withLoneSurrogatePolicy(ParseOptions.LoneSurrogatePolicy.REPLACE);
        ParseOptions keepLast = reject.withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        ParseOptions trust = reject.withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);

        // Linear-scan collisions: two distinct lone surrogates, lone + escaped U+FFFD,
        // lone + literal UTF-8 U+FFFD in both orders.
        String[] smallCollisions = {
                "{\"\\ud83d\":1,\"\\ud83e\":2}",
                "{\"\\ud83d\":1,\"\\ude00\":2}",
                "{\"\\ud83d\":1,\"\\ufffd\":2}",
                "{\"\\ud83d\":1,\"\uFFFD\":2}",
                "{\"\uFFFD\":1,\"\\ud83d\":2}",
        };
        for (String json : smallCollisions) {
            byte[] raw = utf8(json);
            IllegalArgumentException treeErr = assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseStrict(raw, reject), "tree REJECT: " + json);
            IllegalArgumentException tapeErr = assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseDocumentStrict(raw, reject), "tape REJECT: " + json);
            assertEquals(treeErr.getMessage(), tapeErr.getMessage(), "error parity: " + json);
            assertTrue(treeErr.getMessage().contains("Duplicate key \"\uFFFD\""), treeErr.getMessage());

            assertStrictParity(json, keepLast);
            JqObject kl = (JqObject) JqValues.parseDocumentStrict(raw, keepLast).toJqValue();
            assertEquals(1, kl.size(), "KEEP_LAST size: " + json);
            assertEquals(JqNumber.of(2), kl.get("\uFFFD"), "KEEP_LAST value: " + json);
            assertArrayEquals(JqValues.serializeToBytes(kl),
                    JqValues.parseDocumentStrict(raw, keepLast).toJsonBytes(), "KEEP_LAST serialize: " + json);

            assertStrictParity(json, trust);
        }

        // Wide-object collisions (> DUP_LINEAR_MAX=32) exercise hash-table dupSlots
        // (decodeKeyBytes / hashKeyAt) in both escaped-first and literal-U+FFFD-first orders.
        StringBuilder pad = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            pad.append("\"k").append(i).append("\":").append(i).append(',');
        }
        String[] wideCollisions = {
                "{\"\\ud83d\":1," + pad + "\"\\ud83e\":2}",
                "{\"\\ud83d\":1," + pad + "\"\uFFFD\":2}",
                "{\"\uFFFD\":1," + pad + "\"\\ud83d\":2}",
                "{" + pad + "\"\\ud83d\":1,\"\\ufffd\":2}",
        };
        for (String json : wideCollisions) {
            byte[] raw = utf8(json);
            IllegalArgumentException treeErr = assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseStrict(raw, reject), "wide tree REJECT: " + json);
            IllegalArgumentException tapeErr = assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseDocumentStrict(raw, reject), "wide tape REJECT: " + json);
            assertEquals(treeErr.getMessage(), tapeErr.getMessage(), "wide error parity: " + json);
            assertTrue(treeErr.getMessage().contains("Duplicate key \"\uFFFD\""), treeErr.getMessage());

            assertStrictParity(json, keepLast);
            JqDocument klDoc = JqValues.parseDocumentStrict(raw, keepLast);
            JqObject kl = (JqObject) klDoc.toJqValue();
            assertEquals(41, kl.size(), "wide KEEP_LAST size: " + json);
            assertEquals(JqNumber.of(2), kl.get("\uFFFD"), "wide KEEP_LAST value: " + json);
            assertArrayEquals(JqValues.serializeToBytes(kl), klDoc.toJsonBytes(), "wide KEEP_LAST serialize");

            assertStrictParity(json, trust);
        }

        // Sibling shape-exemption path: first object establishes unique shape with replaced key;
        // second object shares the prefix and then collides via a different lone surrogate escape.
        String siblingDup = "[{\"\\ud83d\":1," + pad + "\"end\":0},{\"\\ude00\":1," + pad + "\"\\ud83e\":2}]";
        byte[] siblingRaw = utf8(siblingDup);
        IllegalArgumentException treeSib = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(siblingRaw, reject));
        IllegalArgumentException tapeSib = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseDocumentStrict(siblingRaw, reject));
        assertEquals(treeSib.getMessage(), tapeSib.getMessage());
        assertStrictParity(siblingDup, keepLast);
    }

    @Test
    void keysEqualAcrossAllLengthsAndHashBytesParity() {
        ParseOptions reject = ParseOptions.defaults();
        ParseOptions keepLast = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);

        // Exercise 0, 1..8 (1-long masked), 9..16 (2-long overlapping), and 17..20 (Arrays.equals)
        for (int len = 0; len <= 20; len++) {
            String key = "a".repeat(len);
            String dupJson = "{\"" + key + "\":1,\"" + key + "\":2}";
            assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseDocumentStrict(utf8(dupJson), reject),
                    "Duplicate must be rejected for len=" + len);
            assertStrictParity(dupJson, keepLast);

            // Single-byte difference at every position 0..len-1 must stay distinct
            for (int pos = 0; pos < len; pos++) {
                char[] chars = key.toCharArray();
                chars[pos] = 'b';
                String other = new String(chars);
                String okJson = "{\"" + key + "\":1,\"" + other + "\":2}";
                assertStrictParity(okJson, reject);
            }
        }

        // Wide object (> DUP_LINEAR_MAX=32) forces hashBytes + hash-table lookup across all key lengths,
        // including >16B keys that share prefix+suffix and differ only in middle bytes.
        StringBuilder wide = new StringBuilder("{");
        for (int i = 0; i < 40; i++) {
            if (i > 0) wide.append(',');
            String k = switch (i % 5) {
                case 0 -> "k" + i;                                           // 2-3 B (< 8)
                case 1 -> String.format("key_%03d", i);                      // 7 B (< 8)
                case 2 -> String.format("key_len_%04d", i);                  // 12 B (9..16)
                case 3 -> String.format("key_len_16_%05d", i);               // 16 B (9..16)
                default -> String.format("prefix_%04d_middle_suffix", i);    // 25 B (> 16)
            };
            wide.append('"').append(k).append("\":").append(i);
        }
        String wideOk = wide + "}";
        assertStrictParity(wideOk, reject);

        // Duplicate of a 12-byte key and a 25-byte key in a wide object
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseDocumentStrict(utf8(wide + ",\"key_len_0002\":99}"), reject));
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseDocumentStrict(utf8(wide + ",\"prefix_0004_middle_suffix\":99}"), reject));

        // Escaped short key (< 8 B) colliding with a clean key in a wide object:
        // verifies hashBytes masked loadLong matches byte-loop hash on decoded arrays.
        StringBuilder escWide = new StringBuilder("{\"abc\":0");
        for (int i = 1; i < 36; i++) escWide.append(",\"k").append(i).append("\":").append(i);
        String escDup = escWide + ",\"a\\u0062c\":99}";
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseDocumentStrict(utf8(escDup), reject));
        assertStrictParity(escDup, keepLast);

        // Near-EOF slice where start + 8 > end for short keys
        byte[] nearEof = utf8("{\"a\":1,\"b\":2}");
        JqDocument sliceDoc = JqValues.parseDocumentStrict(nearEof, 0, nearEof.length, reject);
        assertEquals(JqValues.parseStrict(nearEof, reject), sliceDoc.toJqValue());
        byte[] nearEofDup = utf8("{\"a\":1,\"a\":2}");
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseDocumentStrict(nearEofDup, 0, nearEofDup.length, reject));
    }

    @Test
    void scanNumberUnsignedDigitBoundaries() {
        ParseOptions strict = ParseOptions.defaults();
        String[] valid = {
                "0", "-0", "0.0", "1", "9", "1234567890", "-9876543210",
                "0.0123456789", "1e0", "1E0", "1e+9", "1E-09", "-9.87e-65"
        };
        for (String num : valid) {
            assertStrictParity(num, strict);
            assertStrictParity("[" + num + ",0]", strict);
        }

        // Boundary chars around '0'..'9': '/' (47), ':' (58), and non-ASCII negative byte
        String[] invalid = {
                "00", "01", "09", "-00", "-01", "-",
                "1.", "1./", "1.:", "1.a",
                "1e", "1E", "1e+", "1e-", "1e/", "1e:", "1e+/", "1e-:",
                "/1", ":1", "-/", "-:", "0\u0080", "1.\u0080", "1e\u0080"
        };
        for (String bad : invalid) {
            byte[] b = utf8(bad);
            assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseDocumentStrict(b, strict),
                    "Strict TapeParser must reject invalid number: " + bad);
        }
    }

    @Test
    void tapeSerializationHandlesNearExactNumericExpansion() throws Exception {
        // 1e-5 (4 B) serializes as 0.00001 (7 B), expanding +60 B past sourceLength
        StringBuilder sb = new StringBuilder("{\"vals\":[");
        for (int i = 0; i < 20; i++) {
            if (i > 0) sb.append(',');
            sb.append("1e-5");
        }
        sb.append("],\"ok\":true}");
        byte[] raw = utf8(sb.toString());

        JqDocument doc = JqValues.parseDocumentStrict(raw);
        byte[] expected = JqValues.serializeToBytes(doc.toJqValue());
        assertEquals(raw.length + 60, expected.length);

        assertArrayEquals(expected, doc.toJsonBytes());
        assertEquals(new String(expected, java.nio.charset.StandardCharsets.UTF_8), doc.toJsonString());

        var baos = new java.io.ByteArrayOutputStream();
        doc.writeTo(baos);
        assertArrayEquals(expected, baos.toByteArray());
    }

    @Test
    void strictDuplicateTrackingFingerprintsAndExemptTransitions() {
        ParseOptions reject = ParseOptions.defaults();
        ParseOptions keepLast = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);

        // 1. Guaranteed fingerprint collisions (> 16 B keys sharing length, first 8 B, and last 8 B,
        //    differing only in middle bytes): exercises findFpIndex -> verifyLinearDup continuing
        //    past a collision and still rejecting a true duplicate later in the same object.
        String fpA = "prefix01_MIDDLE_A_suffix01"; // 26 B
        String fpB = "prefix01_MIDDLE_B_suffix01"; // 26 B (identical keyFingerprint to fpA)
        String fpC = "prefix01_MIDDLE_C_suffix01"; // 26 B (identical keyFingerprint to fpA)
        String fpNonDup = "{\"" + fpA + "\":1,\"x\":2,\"" + fpB + "\":3,\"" + fpC + "\":4}";
        assertStrictParity(fpNonDup, reject);
        String fpDupSecond = "{\"" + fpA + "\":1,\"x\":2,\"" + fpB + "\":3,\"" + fpC + "\":4,\"" + fpB + "\":5}";
        assertStrictRejectsBoth(utf8(fpDupSecond), reject, "fp-collision-then-dup");
        assertStrictParity(fpDupSecond, keepLast);

        // Same fingerprint-collision pattern across key lengths 17..48 (single-byte middle diff at every position)
        for (int len : new int[] {17, 24, 25, 32, 33, 48}) {
            String base = "abcdefgh" + "m".repeat(len - 16) + "ijklmnop";
            for (int diffPos = 8; diffPos < len - 8; diffPos++) {
                char[] chars = base.toCharArray();
                chars[diffPos] = 'X';
                String variant = new String(chars);
                // Put base at count=0, variant at count=2 (linearFp scan), and also test exempt divergence
                String ok = "[{\"" + base + "\":1,\"k1\":2,\"" + variant + "\":3},"
                        + "{\"" + base + "\":4,\"k1\":5,\"" + base + "_other\":6}]";
                assertStrictParity(ok, reject);
                // Exempt sibling with identical prefix+suffix+len but different middle byte at count=2 must diverge
                String exDiv = "[{\"" + base + "\":1,\"k1\":2,\"" + base + "\":3}]";
                assertStrictRejectsBoth(utf8(exDiv), reject, "mid-dup len=" + len);
                String exDivSibling = "[{\"" + base + "\":1,\"k1\":2,\"k2\":3,\"" + variant + "\":4},"
                        + "{\"" + base + "\":1,\"k1\":2,\"k2\":3,\"" + base + "\":5}]";
                assertStrictRejectsBoth(utf8(exDivSibling), reject, "exempt-div-dup len=" + len);
                assertStrictParity(exDivSibling, keepLast);
            }
        }

        // 2. KEEP_LAST duplicates at count==1 and count==2 followed by more keys & matching sibling:
        //    verifies lazy linearFp init after dup at count==1/2 and that hadDup blocks exempt saving.
        String klAt1And2 = "[{\"a\":1,\"a\":2,\"b\":3,\"b\":4,\"c\":5,\"a\":6},"
                + "{\"a\":10,\"b\":20,\"c\":30,\"b\":40}]";
        assertStrictParity(klAt1And2, keepLast);
        assertStrictRejectsBoth(utf8("{\"a\":1,\"b\":2,\"a\":3}"), reject, "dup-at-count2-key0");
        assertStrictRejectsBoth(utf8("{\"a\":1,\"b\":2,\"b\":3}"), reject, "dup-at-count2-key1");

        // 3. Exact boundary around DUP_LINEAR_MAX (32): dup at count==32 (linear) and count==33 (promoted hash)
        StringBuilder obj32 = new StringBuilder("{");
        for (int i = 0; i < 32; i++) {
            if (i > 0) obj32.append(',');
            obj32.append("\"key_").append(i).append("\":").append(i);
        }
        String dupAt32 = obj32 + ",\"key_31\":99}";
        assertStrictRejectsBoth(utf8(dupAt32), reject, "dup-at-32");
        assertStrictParity(dupAt32, keepLast);
        String dupAt33 = obj32 + ",\"key_32\":32,\"key_0\":99}";
        assertStrictRejectsBoth(utf8(dupAt33), reject, "dup-at-33-promoted");
        assertStrictParity(dupAt33, keepLast);

        // 4. Exempt divergence at count==2, count==10, count==32 (linear recovery), and count==35 (hash recovery)
        for (int divAt : new int[] {2, 10, 32, 35}) {
            int total = Math.max(divAt + 3, 5);
            StringBuilder first = new StringBuilder("{");
            for (int i = 0; i < total; i++) {
                if (i > 0) first.append(',');
                first.append("\"f").append(i).append("\":").append(i);
            }
            first.append('}');
            StringBuilder second = new StringBuilder("{");
            for (int i = 0; i < divAt; i++) {
                if (i > 0) second.append(',');
                second.append("\"f").append(i).append("\":").append(i + 100);
            }
            // Diverge at divAt with a new key, then duplicate f0
            second.append(",\"div_new\":77,\"f0\":88}");
            String arr = "[" + first + "," + second + "]";
            assertStrictRejectsBoth(utf8(arr), reject, "diverge-then-dup at " + divAt);
            assertStrictParity(arr, keepLast);
        }

        // 5. O(1) saveLinearExemptShape swap: alternating narrow schemas + wide-to-narrow transition
        StringBuilder wideFirst = new StringBuilder("{");
        for (int i = 0; i < 40; i++) {
            if (i > 0) wideFirst.append(',');
            wideFirst.append("\"w").append(i).append("\":").append(i);
        }
        wideFirst.append('}');
        String transitions = "["
                + wideFirst + ","
                + "{\"a\":1,\"b\":2,\"c\":3,\"d\":4},"
                + "{\"x\":1,\"y\":2,\"z\":3,\"w\":4},"
                + "{\"a\":5,\"b\":6,\"c\":7,\"d\":8},"
                + "{\"a\":9,\"b\":10,\"c\":11,\"a\":12}"
                + "]";
        assertStrictRejectsBoth(utf8(transitions), reject, "wide-to-narrow-swap-dup");
        assertStrictParity(transitions, keepLast);

        // 6. Deep nesting across depth-table growth (depth 7, 8, 31, 32, 35)
        for (int depth : new int[] {7, 8, 31, 32, 35}) {
            StringBuilder open = new StringBuilder();
            StringBuilder close = new StringBuilder();
            for (int d = 0; d < depth; d++) {
                open.append("{\"n\":");
                close.append('}');
            }
            String validDeep = open + "[{\"k0\":1,\"k1\":2,\"k2\":3},{\"k0\":4,\"k1\":5,\"k2\":6}]" + close;
            assertStrictParity(validDeep, reject);
            String dupDeep = open + "[{\"k0\":1,\"k1\":2,\"k2\":3},{\"k0\":4,\"k1\":5,\"k0\":6}]" + close;
            assertStrictRejectsBoth(utf8(dupDeep), reject, "deep-dup depth=" + depth);
            assertStrictParity(dupDeep, keepLast);
        }

        // 7. Non-compact printable-ASCII input (provenPrintableAscii==true, compactLayout==false)
        //    with escaped keys colliding with clean keys (short, medium, and >16B).
        String spacedCleanVsEsc = " { \"prefix01_middle_suffix01\" : 1 , \"b\" : 2 , \"prefix01_\\u006diddle_suffix01\" : 3 } ";
        assertStrictRejectsBoth(utf8(spacedCleanVsEsc), reject, "spaced-long-escaped-dup");
        assertStrictParity(spacedCleanVsEsc, keepLast);
        String spacedEscOk = " { \"a\\\"b\" : 1 , \"c\\\\d\" : 2 , \"e\\u0066g\" : 3 } ";
        assertStrictParity(spacedEscOk, reject);
    }

    @Test
    void scanCleanKeyWhitespaceLimitsAndNumberFastParity() {
        ParseOptions reject = ParseOptions.defaults();
        ParseOptions trust = reject.withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        ParseOptions keepLast = reject.withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);

        // 1. jsonb::text single-space formatting & irregular whitespace across objects/arrays
        String[] wsDocs = {
                "{\"run_id\": \"run-0\", \"n\": 1200, \"f\": 4521.5, \"t\": true, \"fl\": false, \"nu\": null, \"a\": [1, 2.5, \"hi\", true, false, null, {}, []]}",
                "{  \"a\" :  1 ,  \"b\" :\t\"x\"\n,\r\n\"c\" : [  10 ,  -20.5 ,  \"z\"  ]  }",
                "{ }", "[ ]", "{\n}", "[\n]", "{\"e\": { }, \"a\": [ ]}"
        };
        for (String doc : wsDocs) {
            assertLenientParity(doc);
            assertStrictParity(doc, trust);
            assertStrictParity(doc, reject);
            assertStrictParity(doc, keepLast);
            // Verify exact serialization parity too
            byte[] raw = utf8(doc);
            byte[] expected = JqValues.serializeToBytes(JqValues.parseStrict(raw, reject));
            assertArrayEquals(expected, JqValues.parseDocument(raw).toJsonBytes(), "lenient bytes: " + doc);
            assertArrayEquals(expected, JqValues.parseDocumentStrict(raw, trust).toJsonBytes(), "TU bytes: " + doc);
            assertArrayEquals(expected, JqValues.parseDocumentStrict(raw, reject).toJsonBytes(), "REJ bytes: " + doc);
        }

        // 2. scanCleanKey SWAR boundaries on non-compact JSON (all 8 lanes + tail):
        //    0x20 (space) and 0x7F (DEL) stay clean; 0x00..0x1F, '"', '\\', and >=0x80 trigger slow path.
        for (int pad = 0; pad <= 9; pad++) {
            String prefix = "a".repeat(pad);
            // Space (0x20) and DEL (0x7F) in key after single space (compactLayout == false)
            String cleanSpaced = "{\"x\": 1, \"" + prefix + " k\": 2, \"" + prefix + "\u007Fk\": 3}";
            assertLenientParity(cleanSpaced);
            assertStrictParity(cleanSpaced, trust);
            assertStrictParity(cleanSpaced, reject);

            // Non-ASCII UTF-8 (0xC3 0xA9) and backslash escape at lane pad
            String nonAsciiKey = "{\"x\": 1, \"" + prefix + "\u00e9z\": 2, \"" + prefix + "\\\"z\": 3}";
            assertLenientParity(nonAsciiKey);
            assertStrictParity(nonAsciiKey, trust);
            assertStrictParity(nonAsciiKey, reject);
            byte[] nonAsciiRaw = utf8(nonAsciiKey);
            assertArrayEquals(JqValues.serializeToBytes(JqValues.parseStrict(nonAsciiRaw, reject)),
                    JqValues.parseDocument(nonAsciiRaw).toJsonBytes(), "non-ascii key pad=" + pad);

            // Raw control byte (0x1F) in key in lenient mode
            byte[] ctrlKey = utf8("{\"x\": 1, \"" + prefix + "\u001Fz\": 2}");
            JqDocument ctrlDoc = JqValues.parseDocument(ctrlKey);
            assertArrayEquals(JqValues.serializeToBytes(JqValues.parse(ctrlKey)),
                    ctrlDoc.toJsonBytes(), "ctrl key pad=" + pad);
        }

        // 3. effMaxKeyLen / effMaxStringLen exact boundaries in objects & arrays
        ParseOptions limKey5 = trust.withMaxKeyLength(5);
        ParseOptions limKey5Rej = reject.withMaxKeyLength(5);
        assertStrictParity("{\"12345\":1,\"a\\nb\\tc\":2}", limKey5);
        assertStrictParity("{\"12345\":1,\"a\\nb\\tc\":2}", limKey5Rej);
        assertStrictRejectsBoth(utf8("{\"123456\":1}"), limKey5, "key-exceeds-TU");
        assertStrictRejectsBoth(utf8("{\"123456\":1}"), limKey5Rej, "key-exceeds-REJ");

        ParseOptions limStr5 = trust.withMaxStringLength(5);
        ParseOptions limStr5Rej = reject.withMaxStringLength(5);
        assertStrictParity("{\"a\":\"12345\",\"b\":[\"12345\",\"a\\nb\\tc\"]}", limStr5);
        assertStrictParity("{\"a\":\"12345\",\"b\":[\"12345\",\"a\\nb\\tc\"]}", limStr5Rej);
        assertStrictRejectsBoth(utf8("{\"a\":\"123456\"}"), limStr5, "obj-str-exceeds-TU");
        assertStrictRejectsBoth(utf8("{\"a\":\"123456\"}"), limStr5Rej, "obj-str-exceeds-REJ");
        assertStrictRejectsBoth(utf8("[\"123456\"]"), limStr5, "arr-str-exceeds-TU");

        // 4. scanNumberFast / scanNegNumberFast / scanFracFast / scanNumberFastWideFrac / scanExponentFast
        //    covering 0, 1..8 int, 9..16 int, >16 int, 1..7 frac, 8 frac (adv2==0), 9..15 frac,
        //    canonical vs non-canonical (trailing '0', intDigits==8 total<=15, intDigits==9 total==15 vs 16),
        //    exponents, near-EOF, in both objects and arrays (compact & spaced).
        String[] numbers = {
                "0", "-0", "0.0", "-0.0", "0.5", "-0.5", "0.1234567", "-0.1234567",
                "0.12345678", "-0.12345678", "0.12345670", "0.123456789012345", "0.123456789012340",
                "1", "-1", "42", "-42", "1234567", "-1234567", "12345678", "-12345678",
                "1700000000", "-1700000000", "1234567890123456", "-1234567890123456",
                "12345678901234567", "-12345678901234567",
                "10.0", "-10.0", "1234567.5", "-1234567.5",
                "12345678.5", "-12345678.5",             // intDigits=8, total=9 <= 15 -> non-canonical
                "123456789.123456", "-123456789.123456", // intDigits=9, fracDigits=6, total=15 -> non-canonical
                "123456789.1234567", "-123456789.1234567", // intDigits=9, fracDigits=7, total=16 -> canonical
                "123456789.12345670",                    // trailing 0 -> non-canonical
                "12345678.12345678",                     // intDigits=8, fracDigits=8 (adv2==0), total=16 -> canonical
                "12345678.12345670",                     // adv2==0, lastFrac=='0' -> non-canonical
                "1e0", "-1e0", "0e0", "-0e0", "1E+5", "-1.5e-12", "1234567890.12345678e2"
        };
        for (String num : numbers) {
            for (String wrap : new String[]{
                    "{\"n\":" + num + ",\"z\":0}",
                    "{\"n\": " + num + ", \"z\": 0}",
                    "{\"n\":" + num + "}",
                    "[" + num + ",0]",
                    "[" + num + "]"
            }) {
                byte[] raw = utf8(wrap);
                JqValue eager = JqValues.parseStrict(raw, reject);
                byte[] expected = JqValues.serializeToBytes(eager);
                assertArrayEquals(expected, JqValues.parseDocument(raw).toJsonBytes(), "lenient num: " + wrap);
                assertArrayEquals(expected, JqValues.parseDocumentStrict(raw, trust).toJsonBytes(), "TU num: " + wrap);
                assertArrayEquals(expected, JqValues.parseDocumentStrict(raw, reject).toJsonBytes(), "REJ num: " + wrap);
            }
        }

        // 5. Invalid numbers and array trailing-comma / EOF rejections across strict paths
        String[] badStrict = {
                "{\"a\":-}", "{\"a\":-a}", "{\"a\":-01}", "{\"a\":01}", "{\"a\":1.}",
                "{\"a\":1.e5}", "{\"a\":-1.e5}", "{\"a\":1234567890123456a}",
                "[1,]", "[1, ]", "[1,", "[1, ", "[-]", "[-a]", "[01]", "[1.]", "[1.a]"
        };
        for (String bad : badStrict) {
            assertStrictRejectsBoth(utf8(bad), trust, "TU bad: " + bad);
            assertStrictRejectsBoth(utf8(bad), reject, "REJ bad: " + bad);
        }

        // 6. Lenient array / object fallbacks (nan, single-quote error, trailing comma)
        assertLenientParity("{\"a\":nan,\"b\":[nan,1,]}");
        assertThrows(IllegalArgumentException.class, () -> JqValues.parseDocument("['a']"));
        assertThrows(IllegalArgumentException.class, () -> JqValues.parseDocument("{\"a\":'b'}"));
    }

    @Test
    void swarHighBitAndLazyTapeLookupEdgeCases() {
        ParseOptions reject = ParseOptions.defaults();
        ParseOptions keepLast = reject.withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);

        // 1. SWAR & ~word / 9-op scanCleanKey high-bit edge cases:
        //    UTF-8 sequences containing 0xA2 (0xA2^0x22=0x80), 0xA3, 0xDC (0xDC^0x5C=0x80),
        //    0xDD, 0x80, 0xBF immediately before '"' or '\\' across all 8 byte lanes.
        String[] highBitStrings = {
                "\u00a2",     // C2 A2
                "\u00a3",     // C2 A3
                "\u00dc",     // C3 9C
                "\u07dc",     // DF 9C
                "\u0080",     // C2 80
                "\u00bf",     // C2 BF
                "\u37dc",     // E3 9F 9C
                "\u00e9",     // C3 A9
                "\ud83d\ude00" // F0 9F 98 80
        };
        for (int pad = 0; pad <= 8; pad++) {
            String p = "a".repeat(pad);
            for (String s : highBitStrings) {
                // Clean string value, escaped string value, and non-compact key
                String json = "{\"x\": 1, \"" + p + s + "\": \"" + p + s + "\", \"e\": \"" + p + s + "\\n" + s + "\"}";
                assertLenientParity(json);
                assertStrictParity(json, reject);
                byte[] raw = utf8(json);
                assertArrayEquals(JqValues.serializeToBytes(JqValues.parseStrict(raw, reject)),
                        JqValues.parseDocumentStrict(raw, reject).toJsonBytes(), "high-bit pad=" + pad);
                // Also verify lazy tape lookup finds the non-ASCII key on non-compact doc (keysAscii == false)
                JqDocument doc = JqValues.parseDocument(raw);
                assertFalse(doc.keysAscii, "non-ASCII key must not set keysAscii");
                JqObject lazy = (JqObject) doc.toLazyJqValue();
                assertEquals(JqString.of(p + s), lazy.get(p + s));
            }
        }

        // 2. JqObject lazy tape lookup (findTapeKeyIdx / findTapeOrdinal / tapeKeyEquals):
        //    keysAscii == true (non-compact ASCII jsonb::text) with empty, 1-char, 2-char,
        //    length-colliding, same-first/diff-last, same-endpoints/diff-middle, escaped,
        //    and non-ASCII lookup keys.
        String asciiSpaced = "{\"\": 0, \"a\": 1, \"ab\": 2, \"user_a\": 3, \"user_b\": 4, "
                + "\"prefix_X_suffix\": 5, \"prefix_Y_suffix\": 6, \"caf\\u00e9\": 7, \"tail\": 8}";
        JqDocument asciiDoc = JqValues.parseDocument(utf8(asciiSpaced));
        assertTrue(asciiDoc.keysAscii, "all clean keys are ASCII in spaced doc");
        JqObject asciiLazy = (JqObject) asciiDoc.toLazyJqValue();
        assertEquals(JqNumber.of(0), asciiLazy.get(""));
        assertEquals(JqNumber.of(1), asciiLazy.get("a"));
        assertEquals(JqNumber.of(2), asciiLazy.get("ab"));
        assertEquals(JqNumber.of(3), asciiLazy.get("user_a"));
        assertEquals(JqNumber.of(4), asciiLazy.get("user_b"));
        assertEquals(JqNumber.of(5), asciiLazy.get("prefix_X_suffix"));
        assertEquals(JqNumber.of(6), asciiLazy.get("prefix_Y_suffix"));
        assertEquals(JqNumber.of(7), asciiLazy.get("caf\u00e9")); // resumes past clean keys via ~i into slow path
        assertEquals(JqNumber.of(8), asciiLazy.get("tail"));
        assertFalse(asciiLazy.has("missing"));
        assertFalse(asciiLazy.has("user_c"));
        assertFalse(asciiLazy.has("prefix_Z_suffix"));
        assertFalse(asciiLazy.has("\u00e9"));      // non-ASCII miss on keysAscii==true
        assertFalse(asciiLazy.has("use\u00e9a")); // same-length non-ASCII miss on keysAscii==true
        // Verify ordinal lookups (findTapeOrdinal) match keys() order
        assertEquals(0, asciiLazy.indexOfKey(""));
        assertEquals(4, asciiLazy.indexOfKey("user_b"));
        assertEquals(7, asciiLazy.indexOfKey("caf\u00e9"));
        assertEquals(8, asciiLazy.indexOfKey("tail"));
        assertEquals(-1, asciiLazy.indexOfKey("missing"));

        // 3. KEEP_LAST TAG_SKIP + clean & escaped keys
        JqDocument klDoc = JqValues.parseDocumentStrict(
                utf8("{\"k1\": 1, \"k2\": 2, \"k1\": 10, \"caf\\u00e9\": 3, \"k3\": 4}"), keepLast);
        JqObject klLazy = (JqObject) klDoc.toLazyJqValue();
        assertEquals(JqNumber.of(10), klLazy.get("k1"));
        assertEquals(JqNumber.of(2), klLazy.get("k2"));
        assertEquals(JqNumber.of(3), klLazy.get("caf\u00e9"));
        assertEquals(JqNumber.of(4), klLazy.get("k3"));
        assertEquals(0, klLazy.indexOfKey("k1"));
        assertEquals(2, klLazy.indexOfKey("caf\u00e9"));
        assertEquals(3, klLazy.indexOfKey("k3"));

        // 4. Wide object (> HASH_THRESHOLD=32) transitioning from pre-index linear to findTapeKeyIdxIndexedCold
        StringBuilder wideSb = new StringBuilder("{");
        for (int i = 0; i < 45; i++) {
            if (i > 0) wideSb.append(", ");
            wideSb.append("\"field_").append(i).append("\": ").append(i);
        }
        wideSb.append(", \"caf\\u00e9\": 99}");
        JqObject wideLazy = (JqObject) JqValues.parseDocument(utf8(wideSb.toString())).toLazyJqValue();
        for (int pass = 0; pass < 3; pass++) {
            for (int i = 0; i < 45; i++) {
                assertEquals(JqNumber.of(i), wideLazy.get("field_" + i));
                assertEquals(i, wideLazy.indexOfKey("field_" + i));
            }
            assertEquals(JqNumber.of(99), wideLazy.get("caf\u00e9"));
            assertEquals(45, wideLazy.indexOfKey("caf\u00e9"));
            assertFalse(wideLazy.has("field_999"));
            assertFalse(wideLazy.has("field_\u00e9"));
            assertEquals(-1, wideLazy.indexOfKey("field_999"));
        }
    }

    @Test
    void adaptiveInitialTapeSizingAndBorrowFreeSwarStructCount() {
        // 1. Exhaustive borrow-free verification of TapeParser.Builder.countStructRange
        //    across all 256 byte values in every lane plus borrow-trap adjacent pairs (,- :; [\ {|).
        byte[] allBytes = new byte[256];
        for (int i = 0; i < 256; i++) allBytes[i] = (byte) i;
        assertEquals(4, TapeParser.countStructRange(allBytes, 0, 256),
                "Exactly ',', ':', '[', '{' must match across 0x00..0xFF");

        // Rotate all 256 bytes across all 8 lane alignments
        byte[] padded = new byte[256 + 16];
        for (int rot = 0; rot < 8; rot++) {
            java.util.Arrays.fill(padded, (byte) 'x');
            System.arraycopy(allBytes, 0, padded, rot, 256);
            assertEquals(4, TapeParser.countStructRange(padded, 0, 264),
                    "All-bytes match count must be lane-invariant at rot=" + rot);
        }

        // Adjacent borrow-trap pairs at every alignment
        String[] traps = {",-", ":;", "[\\", "{|", ",\0", ":\0", ",-,-,-,-", "::::;;;;", "[{\\[{\\ab"};
        for (String trap : traps) {
            byte[] tBytes = trap.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
            int expected = 0;
            for (byte b : tBytes) {
                if (b == ',' || b == ':' || b == '[' || b == '{') expected++;
            }
            byte[] buf = new byte[24];
            for (int shift = 0; shift < 8; shift++) {
                java.util.Arrays.fill(buf, (byte) 'A');
                System.arraycopy(tBytes, 0, buf, shift, tBytes.length);
                assertEquals(expected, TapeParser.countStructRange(buf, 0, 24),
                        "Borrow-free count mismatch for '" + trap + "' at shift=" + shift);
            }
        }

        // 2. All 3 sizing tiers + slice offsets (offset > 0 with ','-filled guard margins)
        //    Tiny/small (< 2 KiB)
        assertEquals(16, TapeParser.initialTapeCap(new byte[0], 0, 0));
        assertEquals(16, TapeParser.initialTapeCap(utf8("{\"a\":1}"), 0, 7));

        //    Medium (2 KiB .. 32 KiB): prefix 1 KiB probe clamped to [len >>> 4, len >>> 2]
        byte[] medSparse = ("\"" + "a".repeat(8190) + "\"").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(medSparse.length >>> 4,
                TapeParser.initialTapeCap(medSparse, 0, medSparse.length),
                "Medium zero-struct payload must clamp to length >>> 4");

        byte[] medAllStruct = ("\"" + ",:".repeat(4095) + "\"").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(medAllStruct.length >>> 2,
                TapeParser.initialTapeCap(medAllStruct, 0, medAllStruct.length),
                "Medium all-struct string must clamp to length >>> 2");

        //    Large (>= 32 KiB): 8x128 B strided probe clamped to [len >>> 5, len >>> 2]
        byte[] lgSparse = ("\"" + "a".repeat(40000) + "\"").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(lgSparse.length >>> 5,
                TapeParser.initialTapeCap(lgSparse, 0, lgSparse.length),
                "Large zero-struct payload must clamp to length >>> 5");

        byte[] lgAllStruct = ("\"" + "[{,:".repeat(10000) + "\"").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(lgAllStruct.length >>> 2,
                TapeParser.initialTapeCap(lgAllStruct, 0, lgAllStruct.length),
                "Large all-struct string must clamp to length >>> 2");

        //    Verify non-zero slice offset does not read outside [offset, offset + length)
        for (int innerLen : new int[]{1024, 8192, 40960}) {
            byte[] sliceBuf = new byte[innerLen + 256];
            java.util.Arrays.fill(sliceBuf, (byte) ','); // dense sentinels outside slice
            java.util.Arrays.fill(sliceBuf, 128, 128 + innerLen, (byte) 'a');
            sliceBuf[128] = '"';
            sliceBuf[128 + innerLen - 1] = '"';
            int expectedCap = innerLen < 2048
                    ? Math.max(16, (innerLen >>> 3) + (innerLen >>> 4) + 8)
                    : (innerLen < 32768 ? innerLen >>> 4 : innerLen >>> 5);
            assertEquals(expectedCap, TapeParser.initialTapeCap(sliceBuf, 128, innerLen),
                    "Slice probe must stay strictly within [offset, offset + length) for len=" + innerLen);
            JqDocument slicedDoc = JqValues.parseDocument(sliceBuf, 128, innerLen);
            assertEquals(innerLen - 2, ((JqString) slicedDoc.toJqValue()).stringValue().length());
        }

        // 3. End-to-end zero-grow fit + parity on dense numeric payloads (~6.5 B/slot) across all 3 tiers
        for (int count : new int[]{120, 1500, 12000}) { // ~0.8 KB, ~10 KB, ~80 KB
            StringBuilder dense = new StringBuilder("[");
            for (int i = 0; i < count; i++) {
                if (i > 0) dense.append(',');
                int v = 10000 + i;
                dense.append((i & 1) == 0 ? v : -v);
            }
            dense.append(']');
            byte[] raw = utf8(dense.toString());
            int cap = TapeParser.initialTapeCap(raw, 0, raw.length);
            JqDocument doc = JqValues.parseDocument(raw);
            assertEquals(cap, doc.tape.length,
                    "Dense numeric array (len=" + raw.length + ") should fit initial tape without grow");
            assertEquals(count + 1, doc.size);
            assertStrictParity(dense.toString(), ParseOptions.defaults());
        }

        //    Ultra-dense small (< 2 KiB, ~3.5 B/slot) and header-sparse / tail-dense docs still parse accurately via grow
        StringBuilder ultraDense = new StringBuilder("[");
        for (int i = 0; i < 120; i++) {
            if (i > 0) ultraDense.append(',');
            ultraDense.append((i & 1) == 0 ? i : -i);
        }
        ultraDense.append(']');
        assertStrictParity(ultraDense.toString(), ParseOptions.defaults());
        assertLenientParity(ultraDense.toString());

        StringBuilder tailDense = new StringBuilder("{\"pad\":\"");
        tailDense.append("x".repeat(2000)).append("\",\"nums\":[");
        for (int i = 0; i < 600; i++) {
            if (i > 0) tailDense.append(',');
            tailDense.append(i);
        }
        tailDense.append("]}");
        assertStrictParity(tailDense.toString(), ParseOptions.defaults());
        assertLenientParity(tailDense.toString());
    }
}
