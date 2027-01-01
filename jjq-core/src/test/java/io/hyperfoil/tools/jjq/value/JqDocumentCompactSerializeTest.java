package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for issue #328: zero-copy compact serialization fast path, sparse
 * non-canonical scalar patching, and zero-extra-tape subtree span copy on
 * {@link JqDocument}, {@link JqObject}, {@link JqArray}, and {@link JqValues}.
 */
class JqDocumentCompactSerializeTest {

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static void assertAllSerializationApisMatch(JqDocument doc, JqValue expectedTree, String label)
            throws Exception {
        byte[] expected = JqValues.serializeToBytes(expectedTree);
        String expectedStr = new String(expected, StandardCharsets.UTF_8);

        assertArrayEquals(expected, doc.toJsonBytes(), label + ": doc.toJsonBytes");
        assertEquals(expectedStr, doc.toJsonString(), label + ": doc.toJsonString");

        ByteArrayOutputStream docStream = new ByteArrayOutputStream();
        doc.writeTo(docStream);
        assertArrayEquals(expected, docStream.toByteArray(), label + ": doc.writeTo");

        JqValue lazy = doc.toLazyJqValue();
        assertArrayEquals(expected, JqValues.serializeToBytes(lazy), label + ": serializeToBytes(lazy)");
        assertEquals(expectedStr, lazy.toJsonString(), label + ": lazy.toJsonString");
        assertEquals(expectedStr, JqValues.serialize(lazy), label + ": serialize(lazy)");

        JqValues.SerializedBytes sb = JqValues.serializeToByteOutput(lazy);
        assertArrayEquals(expected, Arrays.copyOf(sb.data(), sb.length()), label + ": serializeToByteOutput(lazy)");

        ByteArrayOutputStream valStream = new ByteArrayOutputStream();
        JqValues.serializeTo(lazy, valStream);
        assertArrayEquals(expected, valStream.toByteArray(), label + ": serializeTo(lazy, OutputStream)");
    }

    @Test
    void zeroCopyRootFastPathAndDefensiveCopyContract() throws Exception {
        String[] pureCompactDocs = {
                "{\"user\":\"ci\",\"count\":42,\"ratio\":0.25,\"ok\":true,\"none\":null,\"arr\":[1,2,3]}",
                "[{\"k\":\"v\"},{\"k\":\"line1\\nline2\\t\\\"quoted\\\"\\\\end\\b\\f\\r\"}]",
                "{\"café\":\"😀\",\"nested\":{\"empty\":{},\"list\":[]}}"
        };
        for (String json : pureCompactDocs) {
            byte[] raw = utf8(json);
            for (boolean strict : new boolean[]{false, true}) {
                JqDocument doc = strict
                        ? JqValues.parseDocumentStrict(raw, ParseOptions.defaults())
                        : JqValues.parseDocument(raw);
                assertTrue(doc.compactLayout, "expected compactLayout for " + json);
                assertEquals(0, doc.dirtyCount, "expected 0 dirty tokens for " + json);

                JqValue lazy = doc.toLazyJqValue();
                JqValues.SerializedBytes sb = JqValues.serializeToByteOutput(lazy);
                assertSame(raw, sb.data(), "zero-copy root must alias backing array");
                assertEquals(raw.length, sb.length());

                byte[] docBytes = doc.toJsonBytes();
                assertNotSame(raw, docBytes, "toJsonBytes must return caller-owned copy");
                byte[] valBytes = JqValues.serializeToBytes(lazy);
                assertNotSame(raw, valBytes, "serializeToBytes must return caller-owned copy");

                assertAllSerializationApisMatch(doc, doc.toJqValue(), (strict ? "strict " : "lenient ") + json);
            }
        }
    }

    @Test
    void trailingNewlineLeadingWhitespaceBomAndSubSlice() throws Exception {
        // Trailing newline keeps offset 0 -> still zero-copy for serializeToByteOutput
        byte[] withTrail = utf8("{\"a\":1,\"b\":\"ok\"}\n");
        JqDocument trailDoc = JqValues.parseDocument(withTrail);
        assertTrue(trailDoc.compactLayout);
        assertEquals(0, trailDoc.dirtyCount);
        assertEquals(0, trailDoc.valueStart);
        assertEquals(withTrail.length - 1, trailDoc.valueEnd);
        JqValues.SerializedBytes trailOut = JqValues.serializeToByteOutput(trailDoc.toLazyJqValue());
        assertSame(withTrail, trailOut.data());
        assertEquals(withTrail.length - 1, trailOut.length());
        assertAllSerializationApisMatch(trailDoc, trailDoc.toJqValue(), "trailing-nl");

        // Leading whitespace shifts valueStart > 0 -> slice copy (not raw array)
        byte[] withLead = utf8("   {\"a\":1,\"b\":[2,3]}\r\n");
        JqDocument leadDoc = JqValues.parseDocumentStrict(withLead);
        assertTrue(leadDoc.compactLayout);
        assertEquals(0, leadDoc.dirtyCount);
        assertEquals(3, leadDoc.valueStart);
        JqValues.SerializedBytes leadOut = JqValues.serializeToByteOutput(leadDoc.toLazyJqValue());
        assertNotSame(withLead, leadOut.data());
        assertAllSerializationApisMatch(leadDoc, leadDoc.toJqValue(), "leading-ws");

        // Leading UTF-8 BOM
        byte[] payload = utf8("{\"k\":\"v\"}");
        byte[] withBom = new byte[3 + payload.length];
        withBom[0] = (byte) 0xEF;
        withBom[1] = (byte) 0xBB;
        withBom[2] = (byte) 0xBF;
        System.arraycopy(payload, 0, withBom, 3, payload.length);
        JqDocument bomDoc = JqValues.parseDocumentStrict(withBom);
        assertTrue(bomDoc.compactLayout);
        assertEquals(0, bomDoc.dirtyCount);
        assertEquals(3, bomDoc.valueStart);
        assertAllSerializationApisMatch(bomDoc, bomDoc.toJqValue(), "bom");

        // Non-zero sub-slice offset
        byte[] padded = utf8("XXXX{\"x\":99,\"y\":[true,false]}YYYY");
        JqDocument sliceDoc = JqValues.parseDocument(padded, 4, padded.length - 8);
        assertTrue(sliceDoc.compactLayout);
        assertEquals(0, sliceDoc.dirtyCount);
        assertEquals(4, sliceDoc.valueStart);
        assertAllSerializationApisMatch(sliceDoc, sliceDoc.toJqValue(), "sub-slice");
    }

    @Test
    void canonicalAndNonCanonicalNumberBoundaries() throws Exception {
        String[] canonicalNumbers = {
                "0", "-0", "1", "-1", "42",
                "9223372036854775807", "-9223372036854775808",
                "18446744073709551616",
                "100000000000000000000",   // 10^20 (21 digits, 20 trailing zeros)
                "-100000000000000000000",
                "0.5", "-0.5", "0.001", "0.0005", "0.000427",
                "0.00000000000001",        // 1 + 14 = 15 digits
                "1.00000000000001",        // 1 + 14 = 15 digits
                "9999999.99999999",        // 7 + 8 = 15 digits (< 1e7 -> plain)
                "-9999999.99999999",
                "1234567890123456.5",      // 16 + 1 = 17 digits (BigDecimal -> plain)
                "0.3333333333333333",      // 1 + 16 = 17 digits (BigDecimal -> plain)
                "0.00000000000000000001",  // 20 frac digits (BigDecimal scale 20 -> plain)
                "1100000000000000000000",  // 22 int digits, 20 trailing zeros -> plain
                "123456789012345678904567", // 24 int digits, 0 trailing zeros -> plain
                "-123456789012345678901000", // 24 int digits, 3 trailing zeros -> plain
                "3.141592653589793238457", // 21 frac digits, non-zero int part (adj=0 >= -6 -> plain)
                "-3.141592653589793238457",
                "0.123456789012345678901", // 21 frac digits, 0 leading frac zeros (adj=-1 >= -6 -> plain)
                "0.000001234567890123456", // 21 frac digits, 5 leading frac zeros (adj=-6 >= -6 -> plain)
                "-0.000001234567890123456",
                "1000000000000000000000000.0000000000000000000000005" // 50-digit BigDecimal (adj=24 -> plain)
        };
        for (String num : canonicalNumbers) {
            String obj = "{\"n\":" + num + "}";
            String arr = "[" + num + "]";
            for (String json : new String[]{num, obj, arr}) {
                for (boolean strict : new boolean[]{false, true}) {
                    byte[] raw = utf8(json);
                    JqDocument doc = strict
                            ? JqValues.parseDocumentStrict(raw, ParseOptions.defaults())
                            : JqValues.parseDocument(raw);
                    assertTrue(doc.compactLayout, "canonical compactLayout failed for " + json);
                    assertEquals(0, doc.dirtyCount, "canonical number marked dirty: " + json);
                    assertAllSerializationApisMatch(doc, doc.toJqValue(), "canon " + json);
                }
            }
        }

        String[] nonCanonicalStrictNumbers = {
                "3.0", "0.0", "-0.0", "1.50", "100.00",
                "10000000.5",              // 8 int digits, total 9 <= 15 -> Double.toString => 1.00000005E7
                "-10000000.5",
                "11593532.088347",         // real production-upload-14mb.json value
                "1e5", "1E+5", "1.5e-2", "1e0", "0e0",
                "1000000000000000000000",  // 10^21 (22 digits, 21 trailing zeros -> 1E+21)
                "123000000000000000000000", // 24 digits, 21 trailing zeros -> 1.23E+23
                "0.000000123456789012345", // 21 frac digits, 6 leading frac zeros (adj=-7 < -6 -> 1.23456789012345E-7)
                "-0.000000123456789012345",
                "3.141592653589793238450", // 21 frac digits ending in 0 -> stripped
                "0.000000000000000000001"  // 21 frac digits (BigDecimal scale 21 -> 1E-21)
        };
        for (String num : nonCanonicalStrictNumbers) {
            String obj = "{\"a\":1,\"n\":" + num + ",\"b\":2}";
            for (String json : new String[]{num, obj}) {
                for (boolean strict : new boolean[]{false, true}) {
                    byte[] raw = utf8(json);
                    JqDocument doc = strict
                            ? JqValues.parseDocumentStrict(raw, ParseOptions.defaults())
                            : JqValues.parseDocument(raw);
                    assertTrue(doc.compactLayout, "expected compactLayout for sparse-dirty " + json);
                    assertEquals(1, doc.dirtyCount, "expected 1 dirty token for " + json);
                    assertAllSerializationApisMatch(doc, doc.toJqValue(), "non-canon " + json);
                }
            }
        }

        // Lenient-only non-canonical numbers
        String[] lenientNums = {"NaN", "nan", "-NaN", "Infinity", "-Infinity", "01", "+5", ".5", "1.", "xyz"};
        for (String num : lenientNums) {
            String json = "{\"a\":1,\"n\":" + num + ",\"b\":2}";
            JqDocument doc = JqValues.parseDocument(utf8(json));
            assertAllSerializationApisMatch(doc, doc.toJqValue(), "lenient-num " + num);
        }
    }

    @Test
    void nonCanonicalEscapesKeysAndLoneSurrogates() throws Exception {
        String[] strictDirtyCases = {
                "{\"url\":\"https:\\/\\/example.com\"}",
                "{\"a\\/b\":1}",
                "{\"\\u0061\":\"\\u0042\"}",
                "{\"emoji\":\"\\ud83d\\ude00\"}",
                "{\"a\":\"ok\",\"b\":\"\\u0000\"}"
        };
        for (String json : strictDirtyCases) {
            for (boolean strict : new boolean[]{false, true}) {
                byte[] raw = utf8(json);
                JqDocument doc = strict
                        ? JqValues.parseDocumentStrict(raw, ParseOptions.defaults())
                        : JqValues.parseDocument(raw);
                assertTrue(doc.compactLayout, "expected compactLayout for " + json);
                assertTrue(doc.dirtyCount >= 1, "expected dirty token for " + json);
                assertAllSerializationApisMatch(doc, doc.toJqValue(), "esc " + json);
            }
        }

        // LoneSurrogatePolicy.REPLACE (string values and object keys)
        ParseOptions loneReplace = ParseOptions.defaults()
                .withLoneSurrogatePolicy(ParseOptions.LoneSurrogatePolicy.REPLACE);
        JqDocument lrDoc = JqValues.parseDocumentStrict(utf8("{\"s\":\"a\\ud800b\",\"n\":1}"), loneReplace);
        assertTrue(lrDoc.compactLayout);
        assertEquals(1, lrDoc.dirtyCount);
        assertAllSerializationApisMatch(lrDoc, lrDoc.toJqValue(), "lone-replace");

        JqDocument lrKeyDoc = JqValues.parseDocumentStrict(utf8("{\"\\ud83d\":1,\"n\":2}"), loneReplace);
        assertTrue(lrKeyDoc.compactLayout);
        assertEquals(1, lrKeyDoc.dirtyCount);
        assertAllSerializationApisMatch(lrKeyDoc, lrKeyDoc.toJqValue(), "lone-replace-key");
        assertEquals("{\"\uFFFD\":1,\"n\":2}", lrKeyDoc.toJsonString());

        // Raw control bytes and invalid UTF-8 in keys & escaped values
        byte[][] rawCases = {
                {'{', '"', 'a', '\n', 'b', '"', ':', '1', '}'},
                {'{', '"', 'a', '\t', 'b', '"', ':', '1', '}'},
                {'{', '"', 'a', 0x01, 'b', '"', ':', '1', '}'},
                {'{', '"', 'a', (byte) 0xFF, 'b', '"', ':', '1', '}'},
                {'{', '"', 'k', '"', ':', '"', 'x', '\\', 'n', '\t', 'y', '"', '}'},
                {'{', '"', 'k', '"', ':', '"', 'x', '\\', 'n', (byte) 0xFF, 'y', '"', '}'},
                "{\"k\":\"x\\qy\"}".getBytes(StandardCharsets.UTF_8)
        };
        for (byte[] raw : rawCases) {
            JqDocument doc = JqValues.parseDocument(raw);
            assertAllSerializationApisMatch(doc, doc.toJqValue(), "raw " + Arrays.toString(raw));
        }

        // Strict TRUST_UNIQUE allows raw \n/\t in keys — must still match eager!
        ParseOptions tu = ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        for (byte[] raw : new byte[][]{
                {'{', '"', 'a', '\n', 'b', '"', ':', '1', '}'},
                {'{', '"', 'a', '\t', 'b', '"', ':', '1', '}'}}) {
            JqDocument doc = JqValues.parseDocumentStrict(raw, tu);
            assertAllSerializationApisMatch(doc, doc.toJqValue(), "strict-ctrl-key " + Arrays.toString(raw));
        }
    }

    @Test
    void layoutDisablersDuplicatesAndLenientQuirks() throws Exception {
        // Internal whitespace disables compactLayout
        for (String ws : new String[]{"{\"a\": 1}", "{ \"a\":1}", "[1, 2]", "[ 1]", "{\n\"a\":1}"}) {
            JqDocument doc = JqValues.parseDocumentStrict(utf8(ws));
            assertFalse(doc.compactLayout, "internal ws must disable compactLayout: " + ws);
            assertAllSerializationApisMatch(doc, doc.toJqValue(), "ws " + ws);
        }

        // KEEP_LAST duplicate disables compactLayout
        ParseOptions keepLast = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        JqDocument klDoc = JqValues.parseDocumentStrict(
                utf8("{\"a\":1,\"b\":{\"x\":10},\"a\":{\"y\":[1,2]},\"c\":3}"), keepLast);
        assertFalse(klDoc.compactLayout);
        assertAllSerializationApisMatch(klDoc, klDoc.toJqValue(), "keep-last");

        // Lenient truncated / malformed inputs
        String[] quirks = {
                "", "   ", "{\"a\":1", "[1,2", "[1,]", "{\"a\"1}",
                "{\"a\":txxx}", "{\"a\":fxxxx}", "{\"a\":nxxx}",
                "{\"a\":Na}", "{\"a\":Inf}", "tru", "{\"a\":1} trailing"
        };
        for (String q : quirks) {
            JqDocument doc = JqValues.parseDocument(utf8(q));
            assertAllSerializationApisMatch(doc, doc.toJqValue(), "quirk " + q);
        }

        // Dense dirty tokens exceed cap and cleanly abandon compactLayout
        StringBuilder dense = new StringBuilder("[");
        for (int i = 0; i < 400; i++) {
            if (i > 0) dense.append(',');
            dense.append("1.0");
        }
        dense.append(']');
        JqDocument denseDoc = JqValues.parseDocumentStrict(utf8(dense.toString()));
        assertFalse(denseDoc.compactLayout, "dense dirty doc should drop compactLayout");
        assertAllSerializationApisMatch(denseDoc, denseDoc.toJqValue(), "dense-dirty");
    }

    @Test
    void subtreeSpanCopyAnchorEdgeCasesAndEmbedding() throws Exception {
        String json = "{"
                + "\"cleanObj\":{\"k1\":\"v1\",\"k2\":123,\"k3\":true},"
                + "\"endNull\":{\"a\":1,\"b\":null},"
                + "\"endFalse\":{\"a\":1,\"b\":false},"
                + "\"endEmptyObj\":{\"a\":1,\"b\":{}},"
                + "\"endFixedArr\":{\"a\":1,\"b\":[true,false,null,[],{}]},"
                + "\"leadFixedArr\":[null,true,false,{},[],[true,false],{\"x\":7},42],"
                + "\"trailFixedArr\":[{\"x\":7},null,true,false,{},[true,null]],"
                + "\"allFixedArr\":[true,false,null,{},[]],"
                + "\"dirtySub\":{\"ok\":1,\"bad\":10000000.5,\"esc\":\"a\\/b\",\"tail\":2},"
                + "\"cleanAfterDirty\":{\"items\":[{\"id\":1,\"name\":\"alpha\"},{\"id\":2,\"name\":\"beta\"}]}"
                + "}";
        byte[] raw = utf8(json);
        JqDocument doc = JqValues.parseDocumentStrict(raw);
        assertTrue(doc.compactLayout);
        assertEquals(2, doc.dirtyCount);

        JqObject eagerRoot = (JqObject) doc.toJqValue();
        JqObject lazyRoot = (JqObject) doc.toLazyJqValue();

        for (String field : eagerRoot.keys()) {
            JqValue eagerSub = eagerRoot.get(field);
            JqValue lazySub = lazyRoot.get(field);
            byte[] expected = JqValues.serializeToBytes(eagerSub);

            assertArrayEquals(expected, JqValues.serializeToBytes(lazySub), "sub bytes: " + field);
            JqValues.SerializedBytes sb = JqValues.serializeToByteOutput(lazySub);
            assertArrayEquals(expected, Arrays.copyOf(sb.data(), sb.length()), "sub byteOut: " + field);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            JqValues.serializeTo(lazySub, baos);
            assertArrayEquals(expected, baos.toByteArray(), "sub stream: " + field);
            assertEquals(new String(expected, StandardCharsets.UTF_8), lazySub.toJsonString(), "sub str: " + field);

            // Embed untouched lazy subtree inside a derived JqObject and JqArray
            JqObject derivedObj = JqObject.builder()
                    .put("tag", JqString.of(field))
                    .put("sub", lazySub)
                    .build();
            JqObject expectedObj = JqObject.builder()
                    .put("tag", JqString.of(field))
                    .put("sub", eagerSub)
                    .build();
            assertArrayEquals(JqValues.serializeToBytes(expectedObj),
                    JqValues.serializeToBytes(derivedObj), "embedded obj: " + field);

            JqArray derivedArr = JqArray.of(JqString.of(field), lazySub, JqNumber.of(9));
            JqArray expectedArr = JqArray.of(JqString.of(field), eagerSub, JqNumber.of(9));
            assertArrayEquals(JqValues.serializeToBytes(expectedArr),
                    JqValues.serializeToBytes(derivedArr), "embedded arr: " + field);
        }

        // Verify allFixedArr has tryCompactSpan == -1 (falls back cleanly) while others resolve spans
        JqArray allFixed = (JqArray) lazyRoot.get("allFixedArr");
        assertEquals(-1L, doc.tryCompactSpan(allFixed.compactTapeIdx()));
        JqObject cleanAfter = (JqObject) lazyRoot.get("cleanAfterDirty");
        assertTrue(doc.tryCompactSpan(cleanAfter.compactTapeIdx()) >= 0);
    }

    @Test
    void benchmarkFixturesCompactMetadataAndParity() throws Exception {
        Path bd = Path.of("../jjq-benchmark/src/main/resources/benchmark-data");
        if (!Files.exists(bd)) return;

        Path prod = bd.resolve("production-upload-14mb.json");
        if (Files.exists(prod)) {
            byte[] bytes = Files.readAllBytes(prod);
            JqDocument doc = JqValues.parseDocument(bytes);
            assertTrue(doc.compactLayout, "production-upload-14mb.json must use compactLayout");
            assertEquals(30, doc.dirtyCount, "production-upload-14mb.json has 30 >=1e7 decimals");
            JqValue eager = JqValues.parse(bytes);
            assertAllSerializationApisMatch(doc, eager, "production-upload-14mb.json");

            // Embedded clean subtree (autobench_workload ~11 MB) must match eager identically
            JqObject lazyRoot = (JqObject) doc.toLazyJqValue();
            JqValue lazySub = lazyRoot.get("autobench_workload");
            JqValue eagerSub = ((JqObject) eager).get("autobench_workload");
            assertArrayEquals(JqValues.serializeToBytes(eagerSub), JqValues.serializeToBytes(lazySub));
        }

        for (String pureName : new String[]{"strings-1mb.json", "wide-1mb.json"}) {
            Path p = bd.resolve(pureName);
            if (!Files.exists(p)) continue;
            byte[] bytes = Files.readAllBytes(p);
            JqDocument doc = JqValues.parseDocument(bytes);
            assertTrue(doc.compactLayout, pureName + " must be compact");
            assertEquals(0, doc.dirtyCount, pureName + " must have 0 dirty tokens");
            JqValues.SerializedBytes sb = JqValues.serializeToByteOutput(doc.toLazyJqValue());
            assertSame(bytes, sb.data(), pureName + " must zero-copy alias backing array");
            assertEquals(bytes.length, sb.length());
            assertAllSerializationApisMatch(doc, JqValues.parse(bytes), pureName);
        }

        for (String sparseName : new String[]{"numbers-1mb.json", "nested-1mb.json"}) {
            Path p = bd.resolve(sparseName);
            if (!Files.exists(p)) continue;
            byte[] bytes = Files.readAllBytes(p);
            JqDocument doc = JqValues.parseDocument(bytes);
            assertTrue(doc.compactLayout, sparseName + " must keep compactLayout with sparse patches");
            assertTrue(doc.dirtyCount > 0, sparseName + " has .0 decimals");
            assertAllSerializationApisMatch(doc, JqValues.parse(bytes), sparseName);
        }

        Path twitter = bd.resolve("twitter.json");
        if (Files.exists(twitter)) {
            byte[] bytes = Files.readAllBytes(twitter);
            JqDocument doc = JqValues.parseDocument(bytes);
            assertFalse(doc.compactLayout, "pretty-printed twitter.json must disable compactLayout");
            assertAllSerializationApisMatch(doc, JqValues.parse(bytes), "twitter.json");
        }
    }

    @Test
    void randomizedDifferentialParity() throws Exception {
        Random rng = new Random(0x328_0001L);
        for (int trial = 0; trial < 250; trial++) {
            boolean pretty = (trial % 7 == 0);
            StringBuilder sb = new StringBuilder();
            if (trial % 5 == 0) sb.append("  ");
            generateJson(rng, sb, 0, pretty);
            if (trial % 3 == 0) sb.append('\n');
            byte[] raw = utf8(sb.toString());

            JqDocument docL = JqValues.parseDocument(raw);
            JqValue eager = JqValues.parseStrict(raw, ParseOptions.defaults());
            assertAllSerializationApisMatch(docL, eager, "fuzz-lenient-" + trial);

            JqDocument docS = JqValues.parseDocumentStrict(raw, ParseOptions.defaults());
            assertAllSerializationApisMatch(docS, eager, "fuzz-strict-" + trial);

            // Also verify embedded subtrees if root is an object
            if (eager instanceof JqObject eo && eo.size() > 0) {
                JqObject lo = (JqObject) docL.toLazyJqValue();
                String k = eo.keyAt(rng.nextInt(eo.size()));
                JqObject derived = JqObject.builder().put("sub", lo.get(k)).build();
                JqObject expected = JqObject.builder().put("sub", eo.get(k)).build();
                assertArrayEquals(JqValues.serializeToBytes(expected),
                        JqValues.serializeToBytes(derived), "fuzz-sub-" + trial + "-" + k);
            }
        }
    }

    private static void generateJson(Random rng, StringBuilder sb, int depth, boolean pretty) {
        int kind = depth >= 3 ? rng.nextInt(5) : rng.nextInt(7);
        switch (kind) {
            case 0 -> sb.append("null");
            case 1 -> sb.append(rng.nextBoolean() ? "true" : "false");
            case 2 -> {
                String[] nums = {
                        "0", "-0", "42", "-999", "3.0", "0.0", "-0.0", "1.50", "0.25",
                        "9999999.99999999", "10000000.5", "11593532.088347",
                        "0.001", "0.0005", "1e4", "1.5e-2", "1234567890123456.5",
                        "100000000000000000000", "1000000000000000000000",
                        "0.00000000000000000001", "0.000000000000000000001"
                };
                sb.append(nums[rng.nextInt(nums.length)]);
            }
            case 3, 4 -> {
                String[] strs = {
                        "\"\"", "\"hello\"", "\"café\"", "\"😀\"",
                        "\"line1\\nline2\"", "\"quote\\\"and\\\\slash\\t\\r\\b\\f\"",
                        "\"a\\/b\"", "\"\\u0041\"", "\"\\u0001\""
                };
                sb.append(strs[rng.nextInt(strs.length)]);
            }
            case 5 -> {
                int n = rng.nextInt(6);
                sb.append('[');
                for (int i = 0; i < n; i++) {
                    if (i > 0) {
                        sb.append(',');
                        if (pretty) sb.append(' ');
                    }
                    generateJson(rng, sb, depth + 1, pretty);
                }
                sb.append(']');
            }
            default -> {
                int n = rng.nextInt(6);
                sb.append('{');
                for (int i = 0; i < n; i++) {
                    if (i > 0) {
                        sb.append(',');
                        if (pretty) sb.append(' ');
                    }
                    if (rng.nextInt(10) == 0) {
                        sb.append("\"k\\u003").append(i).append('"');
                    } else if (rng.nextInt(10) == 0) {
                        sb.append("\"k\\/").append(i).append('"');
                    } else {
                        sb.append("\"k").append(i).append('"');
                    }
                    sb.append(':');
                    if (pretty) sb.append(' ');
                    generateJson(rng, sb, depth + 1, pretty);
                }
                sb.append('}');
            }
        }
    }

    @Test
    void nonCompactJsonbCleanKeysAndSwarKeyValidation() throws Exception {
        // 1. PostgreSQL jsonb-spaced ASCII doc across key lengths 0..32 (parse-time KEYS_CLEAN, #332)
        StringBuilder spaced = new StringBuilder("{");
        for (int len = 0; len <= 32; len++) {
            if (len > 0) spaced.append(", ");
            spaced.append('"').append("k".repeat(len)).append("\": ");
            spaced.append('"').append("v".repeat(len)).append('"');
        }
        spaced.append('}');
        byte[] spacedBytes = utf8(spaced.toString());
        JqDocument spacedDoc = JqValues.parseDocument(spacedBytes);
        assertFalse(spacedDoc.compactLayout, "jsonb spacing disables compactLayout");
        assertEquals(JqDocument.KEYS_CLEAN, spacedDoc.cleanKeysState,
                "single-pass TapeParser must prove KEYS_CLEAN at parse time without rescan");
        assertAllSerializationApisMatch(spacedDoc, spacedDoc.toJqValue(), "jsonb-spaced-ascii");

        // 2. Small extracted subtree from a large non-compact jsonb doc also sees parse-time KEYS_CLEAN
        StringBuilder bigSpaced = new StringBuilder("{\"small\": {\"x\": 1}, \"rest\": [");
        for (int i = 0; i < 100; i++) {
            if (i > 0) bigSpaced.append(", ");
            bigSpaced.append("{\"field_").append(i).append("\": ").append(i).append('}');
        }
        bigSpaced.append("]}");
        JqDocument bigDoc = JqValues.parseDocument(utf8(bigSpaced.toString()));
        assertFalse(bigDoc.compactLayout);
        assertEquals(JqDocument.KEYS_CLEAN, bigDoc.cleanKeysState);
        JqObject bigLazy = (JqObject) bigDoc.toLazyJqValue();
        JqValue smallSub = bigLazy.get("small");
        assertEquals("{\"x\":1}", new String(JqValues.serializeToBytes(smallSub), StandardCharsets.UTF_8));
        assertAllSerializationApisMatch(bigDoc, bigDoc.toJqValue(), "big-jsonb-root");

        // 3. Non-compact doc with valid UTF-8 keys and values (lenient + strict) starts KEYS_UNCLEAN
        String utf8Spaced = "{\"café\": \"😀\", \"short\": 1, \"long_ascii_key_name\": \"ok\", "
                + "\"long_utf8_key_café_1234\": 2, \"escaped\\u0041\": \"val\"}";
        for (boolean strict : new boolean[]{false, true}) {
            JqDocument doc = strict
                    ? JqValues.parseDocumentStrict(utf8(utf8Spaced), ParseOptions.defaults())
                    : JqValues.parseDocument(utf8(utf8Spaced));
            assertFalse(doc.compactLayout);
            assertEquals(JqDocument.KEYS_UNCLEAN, doc.cleanKeysState);
            assertAllSerializationApisMatch(doc, doc.toJqValue(), "utf8-spaced-" + strict);
            assertEquals(JqDocument.KEYS_UNCLEAN, doc.cleanKeysState);
        }

        // 4. Non-compact docs with raw control bytes (< 0x20) or invalid UTF-8 at SWAR & tail positions
        int[] badOffsets = {0, 1, 6, 7, 8, 9, 15, 16, 17};
        for (int off : badOffsets) {
            for (byte badByte : new byte[]{'\n', '\t', 0x01, (byte) 0xFF}) {
                String prefix = "a".repeat(off);
                for (String suffix : new String[]{"bbbb", ""}) {
                    byte[] pre = ("{ \"" + prefix).getBytes(StandardCharsets.UTF_8);
                    byte[] suf = (suffix + "\":1}").getBytes(StandardCharsets.UTF_8);
                    byte[] raw = new byte[pre.length + 1 + suf.length];
                    System.arraycopy(pre, 0, raw, 0, pre.length);
                    raw[pre.length] = badByte;
                    System.arraycopy(suf, 0, raw, pre.length + 1, suf.length);

                    JqDocument doc = JqValues.parseDocument(raw);
                    assertFalse(doc.compactLayout);
                    assertEquals(JqDocument.KEYS_UNCLEAN, doc.cleanKeysState,
                            "bad byte in key must clear allKeysClean: off=" + off + " suf=" + suffix.length());
                    assertAllSerializationApisMatch(doc, doc.toJqValue(),
                            "noncompact-bad-key off=" + off + " suf=" + suffix.length() + " b=" + (badByte & 0xFF));
                }
            }
        }

        // 5. Non-compact KEEP_LAST ASCII doc gets KEYS_CLEAN at parse time and matches eager
        ParseOptions keepLast = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        JqDocument klDoc = JqValues.parseDocumentStrict(
                utf8("{\"a\": 1, \"b\": 2, \"a\": 3}"), keepLast);
        assertFalse(klDoc.compactLayout);
        assertEquals(JqDocument.KEYS_CLEAN, klDoc.cleanKeysState);
        assertAllSerializationApisMatch(klDoc, klDoc.toJqValue(), "keep-last-spaced");
    }

    @Test
    void parseTimeCleanKeyMaskingIgnoresPostQuoteBytesAndHandlesCompactUtf8Keys() throws Exception {
        // Pretty-printed newlines/tabs AND UTF-8 values immediately following closing quote
        // across key lengths 0..17 must NOT falsely clear KEYS_CLEAN.
        StringBuilder sb = new StringBuilder("{\n");
        for (int len = 0; len <= 17; len++) {
            if (len > 0) sb.append(",\n");
            sb.append("  \"").append("k".repeat(len)).append("\":\n\t\"café-😀-").append(len).append("\"");
        }
        sb.append("\n}");
        JqDocument prettyUtf8Vals = JqValues.parseDocument(utf8(sb.toString()));
        assertFalse(prettyUtf8Vals.compactLayout);
        assertEquals(JqDocument.KEYS_CLEAN, prettyUtf8Vals.cleanKeysState,
                "newlines and UTF-8 bytes after closing quote must not taint ASCII keys");
        assertAllSerializationApisMatch(prettyUtf8Vals, prettyUtf8Vals.toJqValue(), "pretty-utf8-values");

        // Compact ASCII keys with adjacent UTF-8 values: compact parse stays KEYS_UNKNOWN
        // (zero parse-time overhead on compact docs), verifies lazily -> KEYS_CLEAN on serialize.
        JqDocument compactUtf8Val = JqValues.parseDocument(utf8("{\"\":\"é\",\"a\":\"é\",\"ab\":\"é\",\"abcdefg\":\"é\"}"));
        assertTrue(compactUtf8Val.compactLayout);
        assertEquals(JqDocument.KEYS_UNKNOWN, compactUtf8Val.cleanKeysState);
        assertAllSerializationApisMatch(compactUtf8Val, compactUtf8Val.toJqValue(), "compact-utf8-values");
        assertEquals(JqDocument.KEYS_CLEAN, compactUtf8Val.cleanKeysState);

        // Compact valid UTF-8 key: starts KEYS_UNKNOWN, verifies via verifyKeysInRange -> KEYS_CLEAN zero-copy
        byte[] compactUtf8KeyBytes = utf8("{\"café\":1,\"ok\":2}");
        JqDocument compactUtf8Key = JqValues.parseDocument(compactUtf8KeyBytes);
        assertTrue(compactUtf8Key.compactLayout);
        assertEquals(JqDocument.KEYS_UNKNOWN, compactUtf8Key.cleanKeysState);
        JqValues.SerializedBytes sbOut = JqValues.serializeToByteOutput(compactUtf8Key.toLazyJqValue());
        assertSame(compactUtf8KeyBytes, sbOut.data(), "compact valid UTF-8 key must still use zero-copy fast path");
        assertEquals(JqDocument.KEYS_CLEAN, compactUtf8Key.cleanKeysState);
        assertAllSerializationApisMatch(compactUtf8Key, compactUtf8Key.toJqValue(), "compact-utf8-key");

        // Compact raw control byte in key (lenient): starts KEYS_UNKNOWN, fails verifyKeysInRange -> KEYS_UNCLEAN
        byte[] compactCtrlKeyBytes = utf8("{\"a\u0001b\":1}");
        JqDocument compactCtrlKey = JqValues.parseDocument(compactCtrlKeyBytes);
        assertTrue(compactCtrlKey.compactLayout);
        assertEquals(JqDocument.KEYS_UNKNOWN, compactCtrlKey.cleanKeysState);
        assertAllSerializationApisMatch(compactCtrlKey, compactCtrlKey.toJqValue(), "compact-ctrl-key");
        assertEquals(JqDocument.KEYS_UNCLEAN, compactCtrlKey.cleanKeysState);

        // Escaped key containing raw control/non-ASCII before backslash after compact disables
        // still parses as TAG_STRING_ESC without tainting TAG_STRING_CLEAN keys
        JqDocument escAfterUtf8 = JqValues.parseDocument(utf8("{\"first\": 1, \"café\\nkey\": 2, \"ok\": 3}"));
        assertEquals(JqDocument.KEYS_CLEAN, escAfterUtf8.cleanKeysState,
                "non-ASCII bytes inside TAG_STRING_ESC keys must not taint TAG_STRING_CLEAN keys");
        assertAllSerializationApisMatch(escAfterUtf8, escAfterUtf8.toJqValue(), "esc-after-utf8");

        // Bad key BEFORE the very first space (before compactLayout disables) must be caught
        // by the prefix isAllPrintableAscii check on [valueStart, compactDisabledAt)
        JqDocument badFirstKeyBeforeSpace = JqValues.parseDocument(utf8("{\"bad\u0001key\": 1, \"ok\": 2}"));
        assertFalse(badFirstKeyBeforeSpace.compactLayout);
        assertEquals(JqDocument.KEYS_UNCLEAN, badFirstKeyBeforeSpace.cleanKeysState,
                "raw control byte in first key before first space must not be marked KEYS_CLEAN");
        assertAllSerializationApisMatch(badFirstKeyBeforeSpace, badFirstKeyBeforeSpace.toJqValue(), "bad-first-key-before-space");

        JqDocument utf8FirstKeyBeforeSpace = JqValues.parseDocument(utf8("{\"café\": 1, \"ok\": 2}"));
        assertFalse(utf8FirstKeyBeforeSpace.compactLayout);
        assertEquals(JqDocument.KEYS_UNCLEAN, utf8FirstKeyBeforeSpace.cleanKeysState);
        assertAllSerializationApisMatch(utf8FirstKeyBeforeSpace, utf8FirstKeyBeforeSpace.toJqValue(), "utf8-first-key-before-space");

        // PostgreSQL jsonb-spaced payload with UTF-8 value immediately after the first ": "
        // (compactDisabledAt lands before the value, so ASCII keys stay KEYS_CLEAN)
        JqDocument jsonbUtf8Val = JqValues.parseDocument(utf8("{\"user\": \"ci-caf\u00e9\", \"ok\": 2}"));
        assertFalse(jsonbUtf8Val.compactLayout);
        assertEquals(JqDocument.KEYS_CLEAN, jsonbUtf8Val.cleanKeysState,
                "UTF-8 string value after first jsonb space must not taint ASCII keys");
        assertAllSerializationApisMatch(jsonbUtf8Val, jsonbUtf8Val.toJqValue(), "jsonb-utf8-val");

        // Large >8 KB compact ASCII doc exercises the 8 KB autovectorized chunk loop in isAllPrintableAscii
        StringBuilder largeCompact = new StringBuilder("{");
        for (int i = 0; i < 600; i++) {
            if (i > 0) largeCompact.append(',');
            largeCompact.append("\"field_").append(i).append("\":\"value_").append(i).append("_abcdefghij\"");
        }
        largeCompact.append('}');
        byte[] largeCompactBytes = utf8(largeCompact.toString());
        assertTrue(largeCompactBytes.length > 16384);
        JqDocument largeDoc = JqValues.parseDocument(largeCompactBytes);
        assertTrue(largeDoc.compactLayout);
        assertEquals(JqDocument.KEYS_UNKNOWN, largeDoc.cleanKeysState);
        assertSame(largeCompactBytes, JqValues.serializeToByteOutput(largeDoc.toLazyJqValue()).data());
        assertEquals(JqDocument.KEYS_CLEAN, largeDoc.cleanKeysState);

        // Same >8 KB compact doc with a single non-ASCII byte deep past the 8 KB chunk boundary
        byte[] largeCompactLateUtf8 = utf8(largeCompact.substring(0, largeCompact.length() - 2) + "é\"}");
        JqDocument lateUtf8Doc = JqValues.parseDocument(largeCompactLateUtf8);
        assertTrue(lateUtf8Doc.compactLayout);
        assertFalse(JqDocument.isAllPrintableAscii(largeCompactLateUtf8, 0, largeCompactLateUtf8.length));
        assertSame(largeCompactLateUtf8, JqValues.serializeToByteOutput(lateUtf8Doc.toLazyJqValue()).data(),
                "compact doc with valid late UTF-8 value still passes verifyKeysInRange -> zero-copy");
        assertEquals(JqDocument.KEYS_CLEAN, lateUtf8Doc.cleanKeysState);

        // Empty / whitespace-only / BOM-only documents start KEYS_CLEAN
        assertEquals(JqDocument.KEYS_CLEAN, JqValues.parseDocument(utf8("")).cleanKeysState);
        assertEquals(JqDocument.KEYS_CLEAN, JqValues.parseDocument(utf8("   ")).cleanKeysState);
        assertEquals(JqDocument.KEYS_CLEAN, JqValues.parseDocument(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}).cleanKeysState);
    }

    @Test
    void nonCompactTapeWalkScalarAndNumberBoundaries() throws Exception {
        // Non-compact (spaced) objects & arrays exercise appendTapeObjectToBytes,
        // appendTapeArrayToBytes, appendTapeScalarToBytes, isCanonicalNumber,
        // and ByteOutput byte-slice writes across every boundary (issue #335).
        String[] numbers = {
                "0", "-0", "1", "-1", "9", "10", "99", "100", "-128", "1023", "1024",
                "999999999999999999", "9223372036854775807", "-9223372036854775808",
                "9999999999999999999", "10000000000000000000", "100000000000000000000",
                "1000000000000000000000", "1234567890123456789012", "-1000000000000000000000",
                "0.0", "-0.0", "1.0", "-1.0", "0.50", "12.3400",
                "0.5", "-0.5", "0.001", "-0.001", "0.00099999999999", "0.0001",
                "0.00000000000001", "0.000000000000001", "0.0000000000000001",
                "0.00000000000000000001", "0.000000000000000000001",
                "9999999.5", "9999999.99999999", "10000000.5", "-10000000.5",
                "100000000000000.1", "1234567890123456.5", "100000000000000.0",
                "1e5", "1.5e-4", "1E+20", "0e0"
        };
        StringBuilder objJson = new StringBuilder("{ ");
        StringBuilder arrJson = new StringBuilder("[ ");
        for (int i = 0; i < numbers.length; i++) {
            if (i > 0) {
                objJson.append(", ");
                arrJson.append(", ");
            }
            objJson.append("\"n").append(i).append("\": ").append(numbers[i]);
            arrJson.append(numbers[i]);
        }
        // Key & string lengths spanning 0..32 (exercising all byte-copy size tiers)
        int[] lengths = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 13, 14, 15, 16, 17, 18, 32};
        for (int len : lengths) {
            String k = "k".repeat(len);
            String v = "v".repeat(len);
            objJson.append(", \"").append(k).append("\": \"").append(v).append("\"");
            arrJson.append(", \"").append(v).append("\"");
        }
        objJson.append(", \"t\": true, \"f\": false, \"z\": null");
        objJson.append(", \"emptyObj\": {}, \"emptyArr\": []");
        objJson.append(", \"esc\": \"line1\\n\\u0041\\uD83D\\uDE00\", \"esc\\tKey\": \"ok\"");
        objJson.append(", \"nested\": [ true, false, null, {}, [], { \"inner\": [ 1, 2.5, 10000000.5, \"x\", \"a\\nb\" ] } ]");
        objJson.append(", \"arr\": ").append(arrJson).append(" ]");
        objJson.append(" }");

        JqDocument strictDoc = JqValues.parseDocumentStrict(utf8(objJson.toString()), ParseOptions.defaults());
        assertFalse(strictDoc.compactLayout);
        assertAllSerializationApisMatch(strictDoc, strictDoc.toJqValue(), "non-compact-strict-boundaries");

        // Lenient specials and leading-zero numbers in both object and array
        String lenientJson = "{ \"a\": NaN, \"b\": -NaN, \"c\": Infinity, \"d\": -Infinity, "
                + "\"e\": 01, \"f\": -01, \"g\": 00, \"h\": [ NaN, Infinity, -Infinity, 01, 42, 0.5, 1.0 ] }";
        JqDocument lenientDoc = JqValues.parseDocument(utf8(lenientJson));
        assertFalse(lenientDoc.compactLayout);
        assertAllSerializationApisMatch(lenientDoc, lenientDoc.toJqValue(), "non-compact-lenient-numbers");

        // KEEP_LAST duplicates (TAG_SKIP at first/middle/last + TAG_REDIRECT to scalar/object/array)
        String dupJson = "{ \"a\": 1, \"b\": { \"x\": 10 }, \"c\": [ 1, 2 ], "
                + "\"a\": \"replaced\", \"b\": [ true, false, null ], \"c\": { \"k\": 3.5 }, \"d\": 99 }";
        ParseOptions keepLast = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        JqDocument dupDoc = JqValues.parseDocumentStrict(utf8(dupJson), keepLast);
        assertFalse(dupDoc.compactLayout);
        assertAllSerializationApisMatch(dupDoc, dupDoc.toJqValue(), "non-compact-keep-last");

        // Unclean keys (allKeysClean == false: raw control byte and invalid UTF-8 bytes)
        byte[] uncleanBytes = concat(
                utf8("{ \"ok\": 1, \"ctrl\u0001k\": 2, \""),
                new byte[]{(byte) 0xFF, (byte) 0xFE},
                utf8("\": \"val\", \"after\": [ true, false, null, 123, 1.0 ] }"));
        JqDocument uncleanDoc = JqValues.parseDocument(uncleanBytes);
        assertFalse(uncleanDoc.compactLayout);
        assertEquals(JqDocument.KEYS_UNCLEAN, uncleanDoc.cleanKeysState);
        assertAllSerializationApisMatch(uncleanDoc, uncleanDoc.toJqValue(), "non-compact-unclean-keys");

        // Root scalars (with leading space to exercise appendTapeScalarToBytes)
        String[] rootScalars = {
                " null", " true", " false", " \"\"", " \"a\"", " \"hello\"", " \"a\\nb\"",
                " 0", " -0", " 42", " 1.0", " 0.25", " 10000000.5", " 1e5"
        };
        for (String rs : rootScalars) {
            JqDocument doc = JqValues.parseDocument(utf8(rs));
            assertAllSerializationApisMatch(doc, doc.toJqValue(), "root-scalar:" + rs);
        }
    }

    @Test
    void nonCompactTapeWalkGrowAndParkOnFirstGrow() {
        String payload = "{ \"\": \"\", \"a\": 1, \"bb\": 12, \"ccc\": 123, \"dddd\": 1234, "
                + "\"longKeyName1234567\": \"longStringValue1234567890\", "
                + "\"t\": true, \"f\": false, \"n\": null, \"nonCanon\": 10000000.5, "
                + "\"esc\\nkey\": \"esc\\tval\", \"empty\": {}, \"emptyA\": [], "
                + "\"arr\": [ 0, 1, 22, 333, 4444, 123456789, 1.0, 0.75, true, false, null, \"\", \"x\", \"hello\", \"a\\nb\", { \"k\": \"v\" }, [] ] }";
        JqDocument doc = JqValues.parseDocument(utf8(payload));
        assertFalse(doc.compactLayout);
        byte[] expected = JqValues.serializeToBytes(doc.toJqValue());

        int[] capacities = {1, 2, 3, 4, 5, 6, 7, 8, 9, 13, 16, 24, 31, 48, 64, 128, expected.length - 1, expected.length};
        for (int cap : capacities) {
            ByteOutput exact = ByteOutput.forExactSize(cap);
            doc.appendValueToBytes(exact, 0);
            assertArrayEquals(expected, exact.toByteArray(), "forExactSize(" + cap + ") mismatch");

            ByteOutput growing = new ByteOutput(cap);
            doc.appendValueToBytes(growing, 0);
            assertArrayEquals(expected, growing.toByteArray(), "new ByteOutput(" + cap + ") mismatch");
        }
    }

    @Test
    void swarEscapedStringCanonicalAndControlEdgeCases() throws Exception {
        // 1. Escape-heavy compact ASCII & UTF-8 docs (>= 4 escaped strings triggers docNoControl bulk proof),
        //    with trailing newline and JSON-RPC overlay mutation (.with("id", ...)).
        StringBuilder rpc = new StringBuilder("{\"jsonrpc\":\"2.0\",\"id\":1,\"items\":[");
        for (int i = 0; i < 12; i++) {
            if (i > 0) rpc.append(',');
            rpc.append("\"line ").append(i)
                    .append(" café 日本語 😀 with prose ".repeat(2))
                    .append("\\n\\t\\\"\\\\\\r\\b\\f tail ").append(i).append('"');
        }
        rpc.append("]}\n");
        byte[] rpcBytes = utf8(rpc.toString());
        JqDocument rpcDoc = JqValues.parseDocumentStrict(rpcBytes);
        assertTrue(rpcDoc.compactLayout);
        assertEquals(0, rpcDoc.dirtyCount);
        assertAllSerializationApisMatch(rpcDoc, rpcDoc.toJqValue(), "rpc-canonical-utf8");
        JqObject replacedLazy = ((JqObject) rpcDoc.toLazyJqValue()).with("id", JqNumber.of(999));
        JqObject replacedEager = ((JqObject) rpcDoc.toJqValue()).with("id", JqNumber.of(999));
        assertArrayEquals(JqValues.serializeToBytes(replacedEager),
                JqValues.serializeToBytes(replacedLazy), "rpc-overlay-id");

        // 2. Non-canonical escapes (\/, \u0041, paired surrogate) before and after the 4-string threshold
        String mixedEsc = "{\"a\":\"prefix \\n suffix\",\"b\":\"x\\/y\",\"c\":\"p\\nq\","
                + "\"d\":\"r\\ns\",\"e\":\"long prefix ".repeat(1)
                + "\\u0041 after\",\"f\":\"surrogate \\ud83d\\ude00 end\",\"g\":\"k\\nl\"}";
        JqDocument mixedDoc = JqValues.parseDocumentStrict(utf8(mixedEsc));
        assertTrue(mixedDoc.compactLayout);
        assertEquals(3, mixedDoc.dirtyCount, "only \\/, \\u0041, and surrogate strings should be dirty");
        assertAllSerializationApisMatch(mixedDoc, mixedDoc.toJqValue(), "mixed-non-canonical-escapes");

        // 3. Raw control bytes (0x01, 0x09, 0x0A, 0x1F) in prefix & suffix across SWAR boundaries,
        //    including after the 8-string docNoControl threshold (so bulk scan must see it).
        String escapedLead = "\"s1\\naaaaaaaaa\",\"s2\\nbbbbbbbbb\",\"s3\\nccccccccc\",\"s4\\nddddddddd\","
                + "\"s5\\neeeeeeeee\",\"s6\\nfffffffff\",\"s7\\nggggggggg\",\"s8\\nhhhhhhhhh\",";
        for (int ctrl : new int[]{0x01, 0x09, 0x0A, 0x1F}) {
            for (int padLen : new int[]{0, 3, 7, 8, 15, 31, 32, 45}) {
                // Control byte in prefix [start..escPos)
                byte[] inPrefix = concat(
                        utf8("[" + escapedLead + "\""),
                        utf8("a".repeat(padLen)),
                        new byte[]{(byte) ctrl},
                        utf8("b".repeat(padLen) + "\\nend\"]"));
                JqDocument preDoc = JqValues.parseDocumentStrict(inPrefix);
                assertTrue(preDoc.compactLayout);
                assertEquals(1, preDoc.dirtyCount, "prefix ctrl=" + ctrl + " pad=" + padLen);
                assertAllSerializationApisMatch(preDoc, preDoc.toJqValue(),
                        "prefix-ctrl-" + ctrl + "-pad-" + padLen);

                // Control byte in suffix [escPos..escClose) at various offsets before quote / backslash
                byte[] inSuffix = concat(
                        utf8("[" + escapedLead + "\"head\\n"),
                        utf8("x".repeat(padLen)),
                        new byte[]{(byte) ctrl},
                        utf8("y".repeat(padLen) + "\"]"));
                JqDocument sufDoc = JqValues.parseDocumentStrict(inSuffix);
                assertTrue(sufDoc.compactLayout);
                assertEquals(1, sufDoc.dirtyCount, "suffix ctrl=" + ctrl + " pad=" + padLen);
                assertAllSerializationApisMatch(sufDoc, sufDoc.toJqValue(),
                        "suffix-ctrl-" + ctrl + "-pad-" + padLen);
            }
        }

        // 4. Escape-dense strings exercising the streak >= 8 256-byte scalar burst (both fast & ctrl paths)
        String denseCanon = "{\"a\":\"" + "\\n".repeat(400) + "\",\"b\":\""
                + "\\\"\\\\\\t\\r\\b\\f\\n".repeat(80) + "\",\"c\":\"1\\n2\",\"d\":\"3\\n4\",\"e\":\""
                + "\\n".repeat(400) + "\"}";
        JqDocument denseCanonDoc = JqValues.parseDocumentStrict(utf8(denseCanon));
        assertTrue(denseCanonDoc.compactLayout);
        assertEquals(0, denseCanonDoc.dirtyCount);
        assertAllSerializationApisMatch(denseCanonDoc, denseCanonDoc.toJqValue(), "dense-canon");

        String denseNonCanon = "{\"a\":\"" + "\\n".repeat(120) + "\\u0041" + "\\n".repeat(120)
                + "\",\"b\":\"1\\n2\",\"c\":\"3\\n4\",\"d\":\"5\\n6\",\"e\":\""
                + "\\n".repeat(120) + "\\/" + "\\n".repeat(120) + "\"}";
        JqDocument denseNonCanonDoc = JqValues.parseDocumentStrict(utf8(denseNonCanon));
        assertTrue(denseNonCanonDoc.compactLayout);
        assertEquals(2, denseNonCanonDoc.dirtyCount);
        assertAllSerializationApisMatch(denseNonCanonDoc, denseNonCanonDoc.toJqValue(), "dense-non-canon");

        // Escape-dense with raw control byte inside the scalar burst
        byte[] denseCtrl = concat(
                utf8("[\"" + "\\n".repeat(60)),
                new byte[]{0x09},
                utf8("\\n".repeat(60) + "\"]"));
        JqDocument denseCtrlDoc = JqValues.parseDocumentStrict(denseCtrl);
        assertTrue(denseCtrlDoc.compactLayout);
        assertEquals(1, denseCtrlDoc.dirtyCount);
        assertAllSerializationApisMatch(denseCtrlDoc, denseCtrlDoc.toJqValue(), "dense-ctrl-burst");

        // 5. Lenient mode: invalid UTF-8 in prefix or suffix must mark dirty (U+FFFD); valid UTF-8 stays clean
        byte[] lenientBadPrefix = concat(utf8("[\"" + "a".repeat(20)), new byte[]{(byte) 0xFF}, utf8("bbb\\nccc\"]"));
        JqDocument lbpDoc = JqValues.parseDocument(lenientBadPrefix);
        assertTrue(lbpDoc.compactLayout);
        assertEquals(1, lbpDoc.dirtyCount);
        assertAllSerializationApisMatch(lbpDoc, lbpDoc.toJqValue(), "lenient-bad-utf8-prefix");

        byte[] lenientBadSuffix = concat(utf8("[\"aaa\\n" + "b".repeat(20)), new byte[]{(byte) 0xFF}, utf8("ccc\"]"));
        JqDocument lbsDoc = JqValues.parseDocument(lenientBadSuffix);
        assertTrue(lbsDoc.compactLayout);
        assertEquals(1, lbsDoc.dirtyCount);
        assertAllSerializationApisMatch(lbsDoc, lbsDoc.toJqValue(), "lenient-bad-utf8-suffix");

        byte[] lenientGoodUtf8 = utf8("[\"" + "café 日本語 ".repeat(4) + "\\n日本語 😀\"]");
        JqDocument lguDoc = JqValues.parseDocument(lenientGoodUtf8);
        assertTrue(lguDoc.compactLayout);
        assertEquals(0, lguDoc.dirtyCount);
        assertAllSerializationApisMatch(lguDoc, lguDoc.toJqValue(), "lenient-good-utf8");

        // 6. Strict error parity on malformed escapes across SWAR & scalar burst paths
        String[] badStrict = {
                "[\"1\\n2\",\"3\\n4\",\"5\\n6\",\"7\\n8\",\"" + "a".repeat(25) + "\\x\"]",
                "[\"" + "\\n".repeat(40) + "\\q\"]",
                "[\"1\\n2\",\"3\\n4\",\"5\\n6\",\"7\\n8\",\"\\u00zz\"]",
                "[\"1\\n2\",\"3\\n4\",\"5\\n6\",\"7\\n8\",\"\\ud800\"]",
                "[\"1\\n2\",\"3\\n4\",\"5\\n6\",\"7\\n8\",\"\\udc00\"]",
                "[\"1\\n2\",\"3\\n4\",\"5\\n6\",\"7\\n8\",\"abc\\",
                "[\"1\\n2\",\"3\\n4\",\"5\\n6\",\"7\\n8\",\"" + "a".repeat(20) + "\\n" + "b".repeat(20)
        };
        for (String bad : badStrict) {
            byte[] b = utf8(bad);
            IllegalArgumentException treeErr = assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseStrict(b), "tree should throw: " + bad);
            IllegalArgumentException tapeErr = assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseDocumentStrict(b), "tape should throw: " + bad);
            assertEquals(treeErr.getMessage(), tapeErr.getMessage(), "error mismatch: " + bad);
        }
    }

    @Test
    void parseDocumentStrictProvesKeysCleanUpfrontAndSwarIsAllPrintableAscii() throws Exception {
        // Compact strict ASCII docs (short and >16 KB, with/without trailing newline,
        // both NulPolicy.ALLOW default and NulPolicy.REJECT) get KEYS_CLEAN straight from
        // Utf8.validateCheckPrintable / validateNoNulCheckPrintable with zero first-serialize rescan (#344).
        StringBuilder sb = new StringBuilder("{\"id\":1,\"items\":[");
        for (int i = 0; i < 400; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"type\":\"text\",\"text\":\"prose line ").append(i).append("\\n\"}");
        }
        sb.append("]}\n");
        byte[] strictAscii = utf8(sb.toString());
        JqDocument strictDoc = JqValues.parseDocumentStrict(strictAscii);
        assertTrue(strictDoc.compactLayout);
        assertEquals(JqDocument.KEYS_CLEAN, strictDoc.cleanKeysState,
                "compact strict ASCII must prove KEYS_CLEAN during UTF-8 validation");
        JqObject edited = ((JqObject) strictDoc.toLazyJqValue()).with("id", JqNumber.of(7));
        JqObject expected = ((JqObject) strictDoc.toJqValue()).with("id", JqNumber.of(7));
        assertArrayEquals(JqValues.serializeToBytes(expected), JqValues.serializeToBytes(edited));

        ParseOptions rejectNul = ParseOptions.defaults().withNulPolicy(ParseOptions.NulPolicy.REJECT);
        JqDocument strictRejectNul = JqValues.parseDocumentStrict(strictAscii, rejectNul);
        assertTrue(strictRejectNul.compactLayout);
        assertEquals(JqDocument.KEYS_CLEAN, strictRejectNul.cleanKeysState,
                "compact strict ASCII (NulPolicy.REJECT) must prove KEYS_CLEAN upfront");

        // Short (<64 B) strict compact ASCII also proves KEYS_CLEAN upfront
        JqDocument shortStrict = JqValues.parseDocumentStrict(utf8("{\"id\":1,\"v\":\"ok\"}\n"));
        assertTrue(shortStrict.compactLayout);
        assertEquals(JqDocument.KEYS_CLEAN, shortStrict.cleanKeysState);
        JqDocument shortStrictRejectNul = JqValues.parseDocumentStrict(utf8("{\"id\":1,\"v\":\"ok\"}\n"), rejectNul);
        assertEquals(JqDocument.KEYS_CLEAN, shortStrictRejectNul.cleanKeysState);

        // Compact strict with UTF-8, raw control byte, or BOM stays KEYS_UNKNOWN until lazy verify
        JqDocument strictUtf8 = JqValues.parseDocumentStrict(utf8("{\"id\":1,\"t\":\"café\"}"));
        assertEquals(JqDocument.KEYS_UNKNOWN, strictUtf8.cleanKeysState);
        assertAllSerializationApisMatch(strictUtf8, strictUtf8.toJqValue(), "strict-utf8");

        byte[] strictCtrl = concat(utf8("{\"id\":1,\"a"), new byte[]{0x09}, utf8("b\":2}"));
        JqDocument strictCtrlDoc = JqValues.parseDocumentStrict(strictCtrl);
        assertEquals(JqDocument.KEYS_UNKNOWN, strictCtrlDoc.cleanKeysState);
        assertAllSerializationApisMatch(strictCtrlDoc, strictCtrlDoc.toJqValue(), "strict-ctrl");

        // JqDocument.isAllPrintableAscii 32-byte SWAR boundary sweep (head, 32B, 8B, tail)
        for (int len : new int[]{0, 1, 63, 64, 65, 95, 96, 97, 103, 104, 105, 200}) {
            byte[] buf = new byte[len];
            Arrays.fill(buf, (byte) 'a');
            assertTrue(JqDocument.isAllPrintableAscii(buf, 0, len), "all printable len=" + len);
            if (len > 0) {
                for (int bad : new int[]{0x00, 0x1F, 0x80, 0xFF}) {
                    for (int pos : new int[]{0, Math.min(64, len - 1), len - 1}) {
                        buf[pos] = (byte) bad;
                        assertFalse(JqDocument.isAllPrintableAscii(buf, 0, len),
                                "missed bad=" + bad + " at pos=" + pos + " len=" + len);
                        buf[pos] = (byte) 'a';
                    }
                }
            }
        }
    }

    @Test
    void tagNumberCanonClassifiesAllNumbersInSinglePass() throws Exception {
        // Issue #348: verify exact TAG_NUMBER_CANON vs TAG_NUMBER tagging across
        // non-compact (jsonb-spaced) and compact documents, lenient and strict,
        // root / object / array positions, and TapeNavigator primitive long add.
        String[] canonical = {
                "0", "-0", "42", "-999", "9223372036854775807", "100000000000000000000",
                "1100000000000000000000", "123456789012345678904567", "-123456789012345678901000",
                "0.5", "-0.25", "9999999.99999999", "1234567890123456.5", "0.00000000000000000001",
                "3.141592653589793238457", "-3.141592653589793238457",
                "0.123456789012345678901", "0.000001234567890123456", "-0.000001234567890123456"
        };
        String[] nonCanonicalStrict = {
                "1.0", "0.0", "-0.0", "1.50", "10000000.5", "11593532.088347",
                "1e5", "1.5e-2", "1000000000000000000000", "123000000000000000000000",
                "0.000000123456789012345", "-0.000000123456789012345",
                "3.141592653589793238450", "0.000000000000000000001"
        };
        String[] nonCanonicalLenient = {
                "NaN", "-NaN", "nan", "Infinity", "-Infinity", "01", "-01", "00", "3."
        };

        for (String num : canonical) {
            for (boolean strict : new boolean[]{false, true}) {
                // Non-compact root, object, array
                JqDocument root = strict
                        ? JqValues.parseDocumentStrict(utf8(" " + num))
                        : JqValues.parseDocument(utf8(" " + num));
                assertEquals(JqDocument.TAG_NUMBER_CANON, JqDocument.tagOf(root.tape[0]),
                        "root expected TAG_NUMBER_CANON for " + num + " strict=" + strict);
                assertAllSerializationApisMatch(root, root.toJqValue(), "root-canon:" + num);

                JqDocument obj = strict
                        ? JqValues.parseDocumentStrict(utf8("{\"k\": " + num + "}"))
                        : JqValues.parseDocument(utf8("{\"k\": " + num + "}"));
                assertFalse(obj.compactLayout);
                assertEquals(JqDocument.TAG_NUMBER_CANON, JqDocument.tagOf(obj.tape[2]),
                        "obj expected TAG_NUMBER_CANON for " + num + " strict=" + strict);
                assertAllSerializationApisMatch(obj, obj.toJqValue(), "obj-canon:" + num);

                JqDocument arr = strict
                        ? JqValues.parseDocumentStrict(utf8("[ " + num + " ]"))
                        : JqValues.parseDocument(utf8("[ " + num + " ]"));
                assertFalse(arr.compactLayout);
                assertEquals(JqDocument.TAG_NUMBER_CANON, JqDocument.tagOf(arr.tape[1]),
                        "arr expected TAG_NUMBER_CANON for " + num + " strict=" + strict);
                assertAllSerializationApisMatch(arr, arr.toJqValue(), "arr-canon:" + num);
            }
        }

        for (String num : nonCanonicalStrict) {
            for (boolean strict : new boolean[]{false, true}) {
                JqDocument obj = strict
                        ? JqValues.parseDocumentStrict(utf8("{\"k\": " + num + "}"))
                        : JqValues.parseDocument(utf8("{\"k\": " + num + "}"));
                assertEquals(JqDocument.TAG_NUMBER, JqDocument.tagOf(obj.tape[2]),
                        "obj expected TAG_NUMBER for " + num + " strict=" + strict);
                assertAllSerializationApisMatch(obj, obj.toJqValue(), "obj-noncanon:" + num);

                JqDocument arr = strict
                        ? JqValues.parseDocumentStrict(utf8("[ " + num + " ]"))
                        : JqValues.parseDocument(utf8("[ " + num + " ]"));
                assertEquals(JqDocument.TAG_NUMBER, JqDocument.tagOf(arr.tape[1]),
                        "arr expected TAG_NUMBER for " + num + " strict=" + strict);
                assertAllSerializationApisMatch(arr, arr.toJqValue(), "arr-noncanon:" + num);
            }
        }

        for (String num : nonCanonicalLenient) {
            JqDocument obj = JqValues.parseDocument(utf8("{\"k\": " + num + "}"));
            assertEquals(JqDocument.TAG_NUMBER, JqDocument.tagOf(obj.tape[2]),
                    "lenient obj expected TAG_NUMBER for " + num);
            assertAllSerializationApisMatch(obj, obj.toJqValue(), "lenient-obj:" + num);

            JqDocument arr = JqValues.parseDocument(utf8("[ " + num + " ]"));
            assertEquals(JqDocument.TAG_NUMBER, JqDocument.tagOf(arr.tape[1]),
                    "lenient arr expected TAG_NUMBER for " + num);
            assertAllSerializationApisMatch(arr, arr.toJqValue(), "lenient-arr:" + num);
        }

        // Edge cases: bare "-" at EOF and empty lenient token "," at offset 0 (numEnd == 0 -> ~0 == -1)
        JqDocument bareMinus = JqValues.parseDocument(utf8("-"));
        assertEquals(JqDocument.TAG_NUMBER, JqDocument.tagOf(bareMinus.tape[0]));
        assertEquals(JqValue.Type.NUMBER, bareMinus.type());
        JqDocument commaRoot = JqValues.parseDocument(utf8(","));
        assertEquals(JqDocument.TAG_NUMBER, JqDocument.tagOf(commaRoot.tape[0]));
        assertEquals(0L, commaRoot.toJqValue().longValue());

        // Compact tryCompactSpan anchors on TAG_NUMBER_CANON elements (arrays starting/ending with numbers)
        JqDocument numArr = JqValues.parseDocument(utf8("{\"a\":[1,2.5,3]}"));
        assertTrue(numArr.compactLayout);
        assertTrue(numArr.tryCompactSpan(2) >= 0, "array anchored by TAG_NUMBER_CANON must have compact span");
        assertAllSerializationApisMatch(numArr, numArr.toJqValue(), "compact-num-array-span");

        // TapeNavigator primitive long add fast path handles TAG_NUMBER_CANON
        JqDocument sumDoc = JqValues.parseDocument(utf8("[{\"x\": 10}, {\"x\": 20}, {\"x\": 30}]"));
        io.hyperfoil.tools.jjq.JqProgram prog = io.hyperfoil.tools.jjq.JqProgram.compile("map(.x) | add");
        assertEquals(60L, prog.apply(sumDoc).longValue());
    }

    @Test
    void shortAndCleanScalarFieldBoundaries() throws Exception {
        // 1. Exhaustive key-length boundaries across 8B (kLen=6) and 16B (kLen=14) handoffs
        //    paired with string, canonical number, null, true, and false values.
        int[] kLens = {0, 1, 5, 6, 7, 8, 13, 14, 15, 16, 30, 32, 40};
        String[] vals = {
                "\"\"", "\"a\"", "\"12345\"", "\"123456\"", "\"1234567\"",
                "\"1234567890123\"", "\"12345678901234\"", "\"123456789012345\"",
                "\"long_string_value_exceeding_32_bytes_1234\"",
                "0", "1234567", "12345678", "123456789", "123456789012345",
                "1234567890123456", "12345678901234567",
                "null", "true", "false"
        };
        for (String val : vals) {
            StringBuilder sb = new StringBuilder("{ ");
            for (int i = 0; i < kLens.length; i++) {
                if (i > 0) sb.append(", ");
                int len = kLens[i];
                String key = len == 0 ? "" : ("k" + (char) ('a' + i)).repeat((len / 2) + 1).substring(0, len);
                sb.append('"').append(key).append("\": ").append(val);
            }
            sb.append(" }");
            JqDocument doc = JqValues.parseDocument(utf8(sb.toString()));
            assertFalse(doc.compactLayout);
            assertEquals(JqDocument.KEYS_CLEAN, doc.cleanKeysState);
            assertAllSerializationApisMatch(doc, doc.toJqValue(), "boundary-val:" + val);
        }

        // 2. Near-EOF data lengths (< 16 B and straddling data.length - 16)
        String[] nearEofDocs = {
                "{ \"a\": 1 }",
                "{ \"\": \"\" }",
                "{ \"a\": 1, \"b\": 2 }",
                "{ \"a\": 1, \"b\": 2, \"c\": 3, \"d\": 4 }",
                "{ \"abcdef\": 12345678, \"abcdefg\": 123456789, \"x\": true, \"y\": false, \"z\": null }"
        };
        for (String json : nearEofDocs) {
            JqDocument doc = JqValues.parseDocument(utf8(json));
            assertFalse(doc.compactLayout);
            assertAllSerializationApisMatch(doc, doc.toJqValue(), "near-eof:" + json);
        }

        // 3. ByteOutput.forExactSize and small-buffer growth inside both short and clean scalar loops
        //    (verifies dstSafe = dst.length - 36 handoff and parkOnFirstGrow on first & mid fields)
        String growJson = "{ \"a\": 1, \"b\": 1234567890, \"c\": \"short\", \"d\": true, \"e\": false, "
                + "\"f\": null, \"very_long_key_past_16_bytes\": \"very_long_value_past_32_bytes_abcdef\", "
                + "\"g\": 42 }";
        JqDocument growDoc = JqValues.parseDocument(utf8(growJson));
        assertFalse(growDoc.compactLayout);
        byte[] expectedGrow = JqValues.serializeToBytes(growDoc.toJqValue());
        int[] capacities = {1, 4, 16, 35, 36, 37, 40, expectedGrow.length - 37,
                expectedGrow.length - 36, expectedGrow.length - 1, expectedGrow.length, expectedGrow.length + 64};
        for (int cap : capacities) {
            if (cap <= 0) continue;
            ByteOutput exactOut = ByteOutput.forExactSize(cap);
            growDoc.toLazyJqValue().appendToBytes(exactOut);
            assertArrayEquals(expectedGrow, exactOut.toByteArray(), "forExactSize cap=" + cap);
            if (cap >= expectedGrow.length) {
                assertNull(exactOut.overflowHead, "exact-fit forExactSize must not overflow at cap=" + cap);
            }

            ByteOutput plainOut = new ByteOutput(new byte[cap]);
            growDoc.toLazyJqValue().appendToBytes(plainOut);
            assertArrayEquals(expectedGrow, plainOut.toByteArray(), "plain ByteOutput cap=" + cap);
        }

        // 4. KEEP_LAST (TAG_SKIP) before, inside, and after short-scalar runs
        ParseOptions keepLast = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        String[] keepLastDocs = {
                "{ \"a\": 1, \"a\": 2, \"b\": 3 }",
                "{ \"x\": 1, \"a\": 2, \"b\": 3, \"a\": 4, \"long_key_over_16_chars\": 5 }",
                "{ \"k1\": 1, \"k2\": 2, \"k3\": 3, \"k1\": \"replaced\", \"k4\": true }"
        };
        for (String json : keepLastDocs) {
            JqDocument doc = JqValues.parseDocumentStrict(utf8(json), keepLast);
            assertFalse(doc.compactLayout);
            assertEquals(JqDocument.KEYS_CLEAN, doc.cleanKeysState);
            assertAllSerializationApisMatch(doc, doc.toJqValue(), "keep-last:" + json);
        }

        // 5. Mixed short-scalar -> container -> multi-field short-scalar re-entry -> escaped/non-canon -> long -> short
        String mixed = "{ \"id\": 1, \"ok\": true, \"nested\": { \"x\": 10, \"y\": 20 }, "
                + "\"a\": 123, \"b\": \"hi\", \"c\": null, \"d\": false, \"e\": true, "
                + "\"arr\": [ 1, 2 ], \"k12345\": 1234567, \"k123456\": 12345678, "
                + "\"k1234567890123\": 123456789012345, \"esc\": \"a\\nb\", \"nc\": 1.0, "
                + "\"long_key_exceeding_16_bytes\": \"long_value_1234567890\", \"tail\": null }";
        JqDocument mixedDoc = JqValues.parseDocument(utf8(mixed));
        assertFalse(mixedDoc.compactLayout);
        assertEquals(JqDocument.KEYS_CLEAN, mixedDoc.cleanKeysState);
        assertAllSerializationApisMatch(mixedDoc, mixedDoc.toJqValue(), "mixed-handoff");
    }

    @Test
    void widenedShortScalarFieldBoundaries369() throws Exception {
        // 1. Exhaustive key-length boundaries across all 6 nested 8-byte LONG_NATIVE stores
        //    (kLen: 0, 1, 5, 6, 13, 14, 21, 22, 29, 30, 37, 38, 45, 46, 52)
        //    paired with string-value boundaries across all 7 stores (rawLen: 0..54),
        //    canonical integer boundaries (1..56 digits), and fixed literals (null/true/false).
        int[] keyLens = {0, 1, 5, 6, 13, 14, 21, 22, 29, 30, 37, 38, 45, 46, 52};
        int[] strLens = {0, 1, 5, 6, 13, 14, 21, 22, 29, 30, 37, 38, 45, 46, 53, 54, 64};
        StringBuilder sb = new StringBuilder("{ ");
        int idx = 0;
        for (int kl : keyLens) {
            String base = "k".repeat(Math.max(0, kl - 3));
            String key = kl == 0 ? "" : (kl <= 3 ? "a".repeat(kl) : base + String.format("%03d", idx));
            if (idx > 0) sb.append(", ");
            sb.append('"').append(key).append("\": ");
            int sl = strLens[idx % strLens.length];
            sb.append('"').append("v".repeat(sl)).append('"');
            idx++;
        }
        // Add every string length boundary paired with 30-byte and 45-byte keys
        for (int sl : strLens) {
            sb.append(", \"").append("s".repeat(26)).append(String.format("%04d", idx)).append("\": ")
              .append('"').append("x".repeat(sl)).append('"');
            idx++;
            sb.append(", \"").append("m".repeat(41)).append(String.format("%04d", idx)).append("\": ")
              .append('"').append("y".repeat(sl)).append('"');
            idx++;
        }
        // Add canonical number length boundaries (1, 7, 8, 15, 16, 23, 24, 31, 32, 39, 40, 47, 48, 55, 56)
        // using canonical decimals 0.000...1 (BigDecimal exact plain string) and plain integers
        int[] numLens = {1, 7, 8, 15, 16, 23, 24, 31, 32, 39, 40, 47, 48, 55, 56};
        for (int nl : numLens) {
            String num = nl == 1 ? "7" : (nl <= 18 ? "1" + "2".repeat(nl - 1) : "0." + "0".repeat(nl - 3) + "1");
            sb.append(", \"").append("n".repeat(33)).append(String.format("%04d", idx)).append("\": ").append(num);
            idx++;
        }
        // Fixed literals with 29-, 37-, 45-byte keys
        sb.append(", \"").append("t".repeat(29)).append("\": true")
          .append(", \"").append("f".repeat(37)).append("\": false")
          .append(", \"").append("z".repeat(45)).append("\": null")
          .append(" }");

        byte[] raw = utf8(sb.toString());
        JqDocument doc = JqValues.parseDocumentStrict(raw, ParseOptions.defaults());
        assertFalse(doc.compactLayout);
        assertEquals(JqDocument.KEYS_CLEAN, doc.cleanKeysState);
        assertAllSerializationApisMatch(doc, doc.toJqValue(), "widened-369-matrix");

        // 2. Near-EOF dataSafe (= data.length - 56) and dstSafe (= dst.length - 108) boundaries
        String[] boundaryDocs = {
                "{ \"k\": 1 }",
                "{ \"" + "a".repeat(45) + "\": \"" + "b".repeat(53) + "\" }",
                "{ \"" + "a".repeat(45) + "\": \"" + "b".repeat(53) + "\", \"" + "c".repeat(45) + "\": \"" + "d".repeat(53) + "\" }",
                "{ \"" + "p".repeat(29) + "\": 123456789, \"" + "q".repeat(37) + "\": true, \"" + "r".repeat(45) + "\": null }"
        };
        for (String json : boundaryDocs) {
            JqDocument bdoc = JqValues.parseDocument(utf8(json));
            assertFalse(bdoc.compactLayout);
            byte[] expected = JqValues.serializeToBytes(bdoc.toJqValue());
            assertAllSerializationApisMatch(bdoc, bdoc.toJqValue(), "boundary-369");
            int[] caps = {1, 55, 56, 107, 108, 109, expected.length - 109, expected.length - 108,
                    expected.length - 1, expected.length, expected.length + 128};
            for (int cap : caps) {
                if (cap <= 0) continue;
                ByteOutput exact = ByteOutput.forExactSize(cap);
                bdoc.toLazyJqValue().appendToBytes(exact);
                assertArrayEquals(expected, exact.toByteArray(), "exact cap=" + cap);
                if (cap >= expected.length) {
                    assertNull(exact.overflowHead, "exact-fit must not overflow at cap=" + cap);
                }
                ByteOutput plain = new ByteOutput(new byte[cap]);
                bdoc.toLazyJqValue().appendToBytes(plain);
                assertArrayEquals(expected, plain.toByteArray(), "plain cap=" + cap);
            }
        }
    }

    @Test
    void widenedShortScalarFieldBoundaries376() throws Exception {
        // 1. Key-length boundaries across the 16-byte stepped ladder (<=5, 6..13, 14..29, 30..45,
        //    46..61, 62..77, >77) interleaved with short/medium/long string & number values and
        //    branchless null/false/true literals (verifying appendSingleCleanScalarField fallback
        //    and immediate re-entry into appendShortScalarFields).
        int[] keyLens = {0, 1, 5, 6, 13, 14, 29, 30, 45, 46, 61, 62, 65, 76, 77, 78, 80, 128};
        int[] strLens = {0, 1, 5, 6, 13, 14, 29, 30, 45, 46, 61, 62, 76, 77, 78, 79, 80, 200};
        StringBuilder sb = new StringBuilder("{ ");
        int idx = 0;
        for (int kl : keyLens) {
            String key = kl == 0 ? "" : (kl <= 3 ? "k".repeat(kl) : "k".repeat(kl - 3) + String.format("%03d", idx));
            if (idx > 0) sb.append(", ");
            sb.append('"').append(key).append("\": ");
            int sl = strLens[idx % strLens.length];
            sb.append('"').append("v".repeat(sl)).append('"');
            idx++;
        }
        // Pair 61-, 62-, 77-, and 78-byte keys with every string length boundary and literal
        for (int kl : new int[]{61, 62, 77, 78}) {
            for (int sl : strLens) {
                sb.append(", \"").append("p".repeat(kl - 4)).append(String.format("%04d", idx)).append("\": ")
                  .append('"').append("w".repeat(sl)).append('"');
                idx++;
            }
            sb.append(", \"").append("n".repeat(kl - 4)).append(String.format("%04d", idx++)).append("\": null");
            sb.append(", \"").append("f".repeat(kl - 4)).append(String.format("%04d", idx++)).append("\": false");
            sb.append(", \"").append("t".repeat(kl - 4)).append(String.format("%04d", idx++)).append("\": true");
        }
        // Canonical number boundaries across 7, 8, 15, 16, 31, 32, 47, 48, 63, 64, 78, 79, 80 bytes
        int[] numLens = {1, 7, 8, 15, 16, 31, 32, 47, 48, 63, 64, 78, 79, 80};
        for (int nl : numLens) {
            String num = nl == 1 ? "9" : (nl <= 18 ? "1" + "3".repeat(nl - 1) : "0." + "0".repeat(nl - 3) + "7");
            sb.append(", \"").append("d".repeat(60)).append(String.format("%04d", idx++)).append("\": ").append(num);
        }
        // Short key followed by every non-short value type (exercises key-slack write rollback on break)
        sb.append(", \"s1\": \"ok\", \"esc\": \"line1\\nline2\", \"s2\": 42")
          .append(", \"noncanon\": 1.0, \"s3\": true, \"obj\": { \"a\": 1, \"b\": \"two\" }")
          .append(", \"s4\": false, \"arr\": [ 1, 2, 3 ], \"s5\": null")
          .append(", \"longval\": \"").append("L".repeat(140)).append("\", \"afterlong\": 99 }");

        byte[] raw = utf8(sb.toString());
        JqDocument doc = JqValues.parseDocumentStrict(raw, ParseOptions.defaults());
        assertFalse(doc.compactLayout);
        assertEquals(JqDocument.KEYS_CLEAN, doc.cleanKeysState);
        assertAllSerializationApisMatch(doc, doc.toJqValue(), "widened-376-matrix");

        // 2. Near-EOF dataSafe (= data.length - 80) and dstSafe (= dst.length - 160) boundaries
        String[] boundaryDocs = {
                "{ \"k\": 1 }",
                "{ \"" + "a".repeat(77) + "\": \"" + "b".repeat(77) + "\" }",
                "{ \"" + "a".repeat(77) + "\": \"" + "b".repeat(77) + "\", \"" + "c".repeat(77) + "\": \"" + "d".repeat(77) + "\" }",
                "{ \"" + "e".repeat(78) + "\": null, \"" + "f".repeat(77) + "\": false, \"" + "g".repeat(65) + "\": true }",
                "{ \"a\": 1, \"" + "h".repeat(77) + "\": \"" + "z".repeat(80) + "\", \"b\": 2 }"
        };
        for (String json : boundaryDocs) {
            JqDocument bdoc = JqValues.parseDocument(utf8(json));
            assertFalse(bdoc.compactLayout);
            byte[] expected = JqValues.serializeToBytes(bdoc.toJqValue());
            assertAllSerializationApisMatch(bdoc, bdoc.toJqValue(), "boundary-376");
            int[] caps = {1, 79, 80, 81, 159, 160, 161,
                    expected.length - 161, expected.length - 160, expected.length - 159,
                    expected.length - 1, expected.length, expected.length + 160};
            for (int cap : caps) {
                if (cap <= 0) continue;
                ByteOutput exact = ByteOutput.forExactSize(cap);
                bdoc.toLazyJqValue().appendToBytes(exact);
                assertArrayEquals(expected, exact.toByteArray(), "exact-376 cap=" + cap);
                if (cap >= expected.length) {
                    assertNull(exact.overflowHead, "exact-fit must not overflow at cap=" + cap);
                }
                ByteOutput plain = new ByteOutput(new byte[cap]);
                bdoc.toLazyJqValue().appendToBytes(plain);
                assertArrayEquals(expected, plain.toByteArray(), "plain-376 cap=" + cap);
            }
        }
    }

    @Test
    void tagStringEscCanonClassifiesAndSerializesVerbatim() throws Exception {
        // Issue #378 #4: verify exact TAG_STRING_ESC_CANON vs TAG_STRING_ESC tagging
        // across root, object values, object keys, arrays, compact & pretty/jsonb layouts,
        // strict & lenient modes, raw control bytes, invalid UTF-8, TapeNavigator, and JqString.
        String[] canonical = {
                "\"\\n\"",
                "\"\\\"\"",
                "\"\\\\\"",
                "\"\\b\\f\\n\\r\\t\\\"\\\\\"",
                "\"a\\nb\\tc\"",
                "\"café\\n日本語\\t🚀\"",
                "\"" + "p".repeat(40) + "\\n" + "s".repeat(40) + "\"",
                "\"" + "\\n".repeat(16) + "tail\"",
                "\"" + "a".repeat(75) + "\\n\"", // 77 content bytes (max inside appendShortScalarFields)
                "\"" + "a".repeat(76) + "\\n\""  // 78 content bytes (appendSingleCleanScalarField handoff)
        };
        String[] nonCanonicalStrict = {
                "\"a\\/b\"",
                "\"\\u0041\"",
                "\"\\u000a\"",
                "\"\\u0000\"",
                "\"\\uD83D\\uDE80\"",
                "\"a\\nb\\/c\"",
                "\"a\u0001b\\nc\"",
                "\"a\\nb\u0001c\"",
                "\"" + "p".repeat(40) + "\u0001" + "\\n\"",
                "\"" + "\\n".repeat(12) + "\u0001\"",
                "\"a\u0000b\\nc\"",
                "\"a\\nb\u0000c\""
        };

        for (String lit : canonical) {
            for (boolean strict : new boolean[]{false, true}) {
                // Non-compact root, object value, object key, array element
                byte[] rootBytes = utf8(" " + lit);
                JqDocument root = strict ? JqValues.parseDocumentStrict(rootBytes) : JqValues.parseDocument(rootBytes);
                assertEquals(JqDocument.TAG_STRING_ESC_CANON, JqDocument.tagOf(root.tape[0]),
                        "root expected TAG_STRING_ESC_CANON for " + lit + " strict=" + strict);
                JqValue refRoot = strict ? JqValues.parseStrict(rootBytes) : JqValues.parse(rootBytes);
                assertAllSerializationApisMatch(root, refRoot, "root-esc-canon:" + lit);
                assertEquals(refRoot.stringValue(), root.toJqValue().stringValue());
                // appendRawToBytes must still unescape canonical escaped strings
                ByteOutput rawOut = new ByteOutput(64);
                ((JqString) root.toLazyJqValue()).appendRawToBytes(rawOut);
                assertArrayEquals(refRoot.stringValue().getBytes(StandardCharsets.UTF_8), rawOut.toByteArray(),
                        "appendRawToBytes must unescape TAG_STRING_ESC_CANON");
                // Forced eager JqString re-escape must match verbatim byte output
                assertArrayEquals(JqValues.serializeToBytes(JqString.of(refRoot.stringValue())), root.toJsonBytes());

                byte[] objBytes = utf8("{ \"k\": " + lit + ", \"n\": 1.0 }");
                JqDocument obj = strict ? JqValues.parseDocumentStrict(objBytes) : JqValues.parseDocument(objBytes);
                assertFalse(obj.compactLayout);
                assertEquals(JqDocument.TAG_STRING_ESC_CANON, JqDocument.tagOf(obj.tape[2]),
                        "obj val expected TAG_STRING_ESC_CANON for " + lit + " strict=" + strict);
                JqValue refObj = strict ? JqValues.parseStrict(objBytes) : JqValues.parse(objBytes);
                assertAllSerializationApisMatch(obj, refObj, "obj-val-esc-canon:" + lit);

                byte[] keyObjBytes = utf8("{ " + lit + ": 1, \"z\": 1.0 }");
                JqDocument keyObj = strict ? JqValues.parseDocumentStrict(keyObjBytes) : JqValues.parseDocument(keyObjBytes);
                assertEquals(JqDocument.TAG_STRING_ESC_CANON, JqDocument.tagOf(keyObj.tape[1]),
                        "obj key expected TAG_STRING_ESC_CANON for " + lit + " strict=" + strict);
                JqValue refKeyObj = strict ? JqValues.parseStrict(keyObjBytes) : JqValues.parse(keyObjBytes);
                assertAllSerializationApisMatch(keyObj, refKeyObj, "obj-key-esc-canon:" + lit);
                // Lazy JqObject lookup by unescaped key must work
                assertEquals(1L, ((JqObject) keyObj.toLazyJqValue()).get(refRoot.stringValue()).longValue());
                // Tape overlay on object with canonical escaped key
                JqValue overlay = ((JqObject) keyObj.toLazyJqValue()).with("added", JqNumber.of(2));
                assertArrayEquals(JqValues.serializeToBytes(((JqObject) refKeyObj).with("added", JqNumber.of(2))),
                        JqValues.serializeToBytes(overlay));

                byte[] arrBytes = utf8("[ " + lit + ", 1.0 ]");
                JqDocument arr = strict ? JqValues.parseDocumentStrict(arrBytes) : JqValues.parseDocument(arrBytes);
                assertEquals(JqDocument.TAG_STRING_ESC_CANON, JqDocument.tagOf(arr.tape[1]),
                        "arr elem expected TAG_STRING_ESC_CANON for " + lit + " strict=" + strict);
                JqValue refArr = strict ? JqValues.parseStrict(arrBytes) : JqValues.parse(arrBytes);
                assertAllSerializationApisMatch(arr, refArr, "arr-esc-canon:" + lit);
            }
        }

        for (String lit : nonCanonicalStrict) {
            for (boolean strict : new boolean[]{false, true}) {
                byte[] objBytes = utf8("{ \"k\": " + lit + ", \"n\": 1.0 }");
                JqDocument obj = strict ? JqValues.parseDocumentStrict(objBytes) : JqValues.parseDocument(objBytes);
                assertEquals(JqDocument.TAG_STRING_ESC, JqDocument.tagOf(obj.tape[2]),
                        "obj val expected TAG_STRING_ESC for " + lit + " strict=" + strict);
                JqValue refObj = strict ? JqValues.parseStrict(objBytes) : JqValues.parse(objBytes);
                assertAllSerializationApisMatch(obj, refObj, "obj-val-esc-noncanon:" + lit);

                byte[] keyObjBytes = utf8("{ " + lit + ": 1, \"z\": 1.0 }");
                JqDocument keyObj = strict ? JqValues.parseDocumentStrict(keyObjBytes) : JqValues.parseDocument(keyObjBytes);
                assertEquals(JqDocument.TAG_STRING_ESC, JqDocument.tagOf(keyObj.tape[1]),
                        "obj key expected TAG_STRING_ESC for " + lit + " strict=" + strict);
                JqValue refKeyObj = strict ? JqValues.parseStrict(keyObjBytes) : JqValues.parse(keyObjBytes);
                assertAllSerializationApisMatch(keyObj, refKeyObj, "obj-key-esc-noncanon:" + lit);

                byte[] arrBytes = utf8("[ " + lit + ", 1.0 ]");
                JqDocument arr = strict ? JqValues.parseDocumentStrict(arrBytes) : JqValues.parseDocument(arrBytes);
                assertEquals(JqDocument.TAG_STRING_ESC, JqDocument.tagOf(arr.tape[1]),
                        "arr elem expected TAG_STRING_ESC for " + lit + " strict=" + strict);
                JqValue refArr = strict ? JqValues.parseStrict(arrBytes) : JqValues.parse(arrBytes);
                assertAllSerializationApisMatch(arr, refArr, "arr-esc-noncanon:" + lit);
            }
        }

        // Lenient invalid escape & lone surrogates & invalid UTF-8 before/after backslash -> TAG_STRING_ESC
        byte[] badEscBytes = utf8("{ \"k\": \"a\\qb\" }");
        JqDocument badEscDoc = JqValues.parseDocument(badEscBytes);
        assertEquals(JqDocument.TAG_STRING_ESC, JqDocument.tagOf(badEscDoc.tape[2]));
        assertAllSerializationApisMatch(badEscDoc, JqValues.parse(badEscBytes), "lenient-esc:bad-escape");
        for (String loneLit : new String[]{"\"\\uD800\"", "\"\\uDC00\""}) {
            byte[] b = utf8("{ \"k\": " + loneLit + " }");
            JqDocument doc = JqValues.parseDocument(b);
            JqValue ref = JqValues.parse(b);
            assertEquals(JqDocument.TAG_STRING_ESC, JqDocument.tagOf(doc.tape[2]),
                    "lenient expected TAG_STRING_ESC for " + loneLit);
            assertArrayEquals(JqValues.serializeToBytes(ref), doc.toJsonBytes());
            assertArrayEquals(JqValues.serializeToBytes(ref), JqValues.serializeToBytes(doc.toLazyJqValue()));
            assertEquals(ref.toJsonString(), doc.toLazyJqValue().toJsonString());
        }
        ParseOptions replaceOpts = ParseOptions.defaults()
                .withLoneSurrogatePolicy(ParseOptions.LoneSurrogatePolicy.REPLACE);
        byte[] loneBytes = utf8("{ \"k\": \"a\\uD800b\" }");
        JqDocument loneDoc = JqValues.parseDocumentStrict(loneBytes, replaceOpts);
        assertEquals(JqDocument.TAG_STRING_ESC, JqDocument.tagOf(loneDoc.tape[2]));
        assertAllSerializationApisMatch(loneDoc, JqValues.parseStrict(loneBytes, replaceOpts), "strict-replace-lone");

        byte[] badUtf8BeforeBs = concat(utf8("{ \"k\": \"pre"), new byte[]{(byte) 0xFF}, utf8("\\npost\" }"));
        byte[] badUtf8AfterBs = concat(utf8("{ \"k\": \"pre\\n"), new byte[]{(byte) 0xC0, (byte) 0x80}, utf8("post\" }"));
        for (byte[] badBytes : new byte[][]{badUtf8BeforeBs, badUtf8AfterBs}) {
            JqDocument doc = JqValues.parseDocument(badBytes);
            assertEquals(JqDocument.TAG_STRING_ESC, JqDocument.tagOf(doc.tape[2]),
                    "lenient invalid UTF-8 with canonical escape must stay TAG_STRING_ESC");
            assertAllSerializationApisMatch(doc, JqValues.parse(badBytes), "lenient-bad-utf8-esc");
        }

        // Non-compact jsonb-spaced doc (> 8 escaped strings triggering docNoControl promotion -> scanEscapedFast)
        StringBuilder jsonb = new StringBuilder("{");
        for (int i = 0; i < 16; i++) {
            if (i > 0) jsonb.append(", ");
            jsonb.append("\"e").append(i).append("\": \"line\\n").append(i).append("\\t\\\"val\\\\").append(i).append('"');
        }
        jsonb.append(", \"slash\": \"a\\/b\", \"uni\": \"\\u0041\", \"after\": \"ok\\n2\", \"nc\": 1.0}");
        byte[] jsonbBytes = utf8(jsonb.toString());
        JqDocument jsonbDoc = JqValues.parseDocumentStrict(jsonbBytes);
        assertFalse(jsonbDoc.compactLayout);
        assertEquals(JqDocument.TAG_STRING_ESC_CANON, JqDocument.tagOf(jsonbDoc.tape[2]));
        assertEquals(JqDocument.TAG_STRING_ESC_CANON, JqDocument.tagOf(jsonbDoc.tape[32])); // e15 (post-promotion)
        assertEquals(JqDocument.TAG_STRING_ESC, JqDocument.tagOf(jsonbDoc.tape[34]));       // slash
        assertEquals(JqDocument.TAG_STRING_ESC, JqDocument.tagOf(jsonbDoc.tape[36]));       // uni
        assertEquals(JqDocument.TAG_STRING_ESC_CANON, JqDocument.tagOf(jsonbDoc.tape[38])); // after
        assertAllSerializationApisMatch(jsonbDoc, JqValues.parseStrict(jsonbBytes), "jsonb-docNoControl-promotion");

        // Short-scalar boundary & buffer growth with TAG_STRING_ESC_CANON inside appendShortScalarFields
        String shortEscJson = "{ \"a\": \"x\\ny\", \"b\": \"" + "c".repeat(75) + "\\n\", "
                + "\"c\": \"" + "d".repeat(76) + "\\n\", \"d\": \"a\\/b\", \"e\": \"ok\\t2\", \"f\": 1.0 }";
        byte[] shortEscBytes = utf8(shortEscJson);
        JqDocument shortEscDoc = JqValues.parseDocumentStrict(shortEscBytes);
        byte[] expectedShort = JqValues.serializeToBytes(JqValues.parseStrict(shortEscBytes));
        assertAllSerializationApisMatch(shortEscDoc, JqValues.parseStrict(shortEscBytes), "short-esc-boundaries");
        for (int cap : new int[]{1, 16, 79, 80, 159, 160, expectedShort.length - 1, expectedShort.length, expectedShort.length + 64}) {
            ByteOutput exact = ByteOutput.forExactSize(cap);
            shortEscDoc.toLazyJqValue().appendToBytes(exact);
            assertArrayEquals(expectedShort, exact.toByteArray(), "short-esc exact cap=" + cap);
            ByteOutput plain = new ByteOutput(new byte[cap]);
            shortEscDoc.toLazyJqValue().appendToBytes(plain);
            assertArrayEquals(expectedShort, plain.toByteArray(), "short-esc plain cap=" + cap);
        }

        // TapeNavigator queries + DuplicatePolicy.REJECT error formatting with TAG_STRING_ESC_CANON
        JqDocument navDoc = JqValues.parseDocumentStrict(utf8("[{\"s\": \"a\\nb\", \"v\": 1}, {\"s\": \"c\\td\", \"v\": 2}]"));
        assertEquals(3L, io.hyperfoil.tools.jjq.JqProgram.compile(".[0].s | length").apply(navDoc).longValue());
        assertEquals("[{\"s\":\"a\\nb\",\"v\":1}]",
                io.hyperfoil.tools.jjq.JqProgram.compile("map(select(.s == \"a\\nb\"))").apply(navDoc).toJsonString());
        assertEquals(1L, io.hyperfoil.tools.jjq.JqProgram.compile("map(select(.s == \"a\\nb\") | .v) | add").apply(navDoc).longValue());

        byte[] dupEscKey = utf8("{ \"k\\n1\": 1, \"k\\u000a1\": 2 }");
        IllegalArgumentException dupErr = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseDocumentStrict(dupEscKey, ParseOptions.defaults()));
        assertTrue(dupErr.getMessage().contains("Duplicate key"), "unexpected error: " + dupErr.getMessage());
    }

    @Test
    void appendShortScalarFieldsKeyCommitHandoffEdgeCases() throws Exception {
        // Issue #378 #6 / #381: exercise appendShortScalarFields' key-committed (~i)
        // slow-value handoff across every boundary and non-short-scalar value type:
        //  1) First field (sep == '{') passes <= 79 raw-len guard then breaks on vLen = 80/81 > 79
        //  2) First field & mid-object field where key is before dataSafe (len - 80) but value is in final 80 B
        //  3) Short scalar run transitioning into nested object, array, TAG_STRING_ESC, TAG_NUMBER, long string/num
        //  4) Key length boundaries (0, 5, 6, 13, 14, 29, 30, 45, 46, 61, 62, 77, 78) followed by slow/container values
        //  5) KEEP_LAST TAG_REDIRECT and TAG_SKIP after short scalar fields
        //  6) Buffer growth / parkOnFirstGrow boundaries right around the ~i handoff
        String[] payloads = {
                // First field triggers ~i on vRawLen == 78 (vLen == 80 > 79) and vRawLen == 79 (vLen == 81 > 79)
                "{ \"first78\": \"" + "a".repeat(78) + "\", \"tail\": 1.0 }",
                "{ \"first79\": \"" + "b".repeat(79) + "\", \"tail\": 1.0 }",
                // Key before dataSafe (data.length - 80), value inside final 80 bytes (triggers ~i on vOff > dataSafe)
                "{ \"pad\": \"" + "p".repeat(120) + "\", \"k\": 1, \"nearEof\": \"shortVal\" }",
                "{ \"firstNearEof\": \"" + "x".repeat(60) + "\" }",
                // Empty key and every key-length boundary transitioning into container / slow values
                "{ \"\": {\"nested\": 1.0}, \"k5___\": [1, 2], \"k6____\": \"a\\/b\", "
                        + "\"k13__________\": 1.0, \"k14___________\": \"" + "s".repeat(90) + "\", "
                        + "\"k29_" + "m".repeat(25) + "\": {\"z\": true}, "
                        + "\"k30_" + "m".repeat(26) + "\": [null, false], "
                        + "\"k45_" + "m".repeat(41) + "\": 1e5, "
                        + "\"k46_" + "m".repeat(42) + "\": \"\\u0041\", "
                        + "\"k61_" + "m".repeat(57) + "\": " + "9".repeat(85) + ", "
                        + "\"k62_" + "m".repeat(58) + "\": {\"a\": 1, \"b\": 2}, "
                        + "\"k77_" + "m".repeat(73) + "\": {\"end\": true}, "
                        + "\"k78_" + "m".repeat(74) + "\": 42 }",
                // Short scalar run -> container -> short scalar run -> slow scalar -> near-EOF
                "{ \"a\": 1, \"b\": true, \"c\": null, \"d\": false, \"obj\": {\"x\": 1.0, \"y\": \"ok\"}, "
                        + "\"e\": \"str\", \"arr\": [{\"i\": 1}, {\"i\": 2}], \"f\": \"a\\/b\", \"g\": 1.0, \"h\": 9 }"
        };

        for (int p = 0; p < payloads.length; p++) {
            byte[] bytes = utf8(payloads[p]);
            JqDocument doc = JqValues.parseDocumentStrict(bytes);
            JqValue expectedVal = JqValues.parseStrict(bytes);
            byte[] expected = JqValues.serializeToBytes(expectedVal);
            assertAllSerializationApisMatch(doc, expectedVal, "handoff-" + p);
            for (int cap : new int[]{1, 16, 79, 80, 159, 160, 161, 200, expected.length - 1, expected.length, expected.length + 160}) {
                ByteOutput exact = ByteOutput.forExactSize(cap);
                doc.toLazyJqValue().appendToBytes(exact);
                assertArrayEquals(expected, exact.toByteArray(), "handoff-" + p + " exact cap=" + cap);
                ByteOutput plain = new ByteOutput(new byte[cap]);
                doc.toLazyJqValue().appendToBytes(plain);
                assertArrayEquals(expected, plain.toByteArray(), "handoff-" + p + " plain cap=" + cap);
            }
        }

        // KEEP_LAST: short scalar -> redirected key (TAG_REDIRECT -> ~i) -> skipped key (TAG_SKIP) -> trailing scalar
        ParseOptions keepLast = ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        byte[] klBytes = utf8("{ \"a\": 1, \"dup\": 10, \"b\": \"ok\", \"dup\": {\"replaced\": 2.0}, \"c\": true }");
        JqDocument klDoc = JqValues.parseDocumentStrict(klBytes, keepLast);
        assertAllSerializationApisMatch(klDoc, JqValues.parseStrict(klBytes, keepLast), "handoff-keep-last");
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        byte[] out = new byte[total];
        int pos = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, pos, p.length);
            pos += p.length;
        }
        return out;
    }
}
