package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted edge-case tests for parser fast paths:
 * fused UTF-8 + NUL validation, speculative repeated-object key shapes,
 * 4-byte strict literal checks, and SWAR quote/backslash disambiguation.
 */
class ParserFastPathTest {

    @Test
    void validateNoNulBoundariesAndPrecedence() {
        // Clean ASCII across short (<64) and bulk (>=64) paths
        for (int len : new int[] {0, 1, 7, 8, 31, 32, 63, 64, 65, 100, 128, 137}) {
            byte[] buf = new byte[len];
            java.util.Arrays.fill(buf, (byte) 'a');
            assertEquals(-1, Utf8.validateNoNul(buf, 0, len), "clean len=" + len);
        }

        // Single NUL at key SWAR/tail offsets
        for (int len : new int[] {16, 64, 100}) {
            for (int nulPos : new int[] {0, 1, 7, 8, 15, 31, 32, 63, len - 1}) {
                if (nulPos >= len) continue;
                byte[] buf = new byte[len];
                java.util.Arrays.fill(buf, (byte) 'x');
                buf[nulPos] = 0;
                assertEquals(-(nulPos + 2), Utf8.validateNoNul(buf, 0, len),
                        "nul at " + nulPos + " len=" + len);
            }
        }

        // UTF-8 error BEFORE NUL -> reports UTF-8 offset (>= 0)
        byte[] utf8BeforeNul = new byte[100];
        java.util.Arrays.fill(utf8BeforeNul, (byte) 'a');
        utf8BeforeNul[10] = (byte) 0xFF;
        utf8BeforeNul[80] = 0;
        assertEquals(10, Utf8.validateNoNul(utf8BeforeNul, 0, utf8BeforeNul.length));

        // NUL BEFORE UTF-8 error -> UTF-8 error STILL wins precedence (>= 0)
        byte[] nulBeforeUtf8 = new byte[100];
        java.util.Arrays.fill(nulBeforeUtf8, (byte) 'a');
        nulBeforeUtf8[5] = 0;
        nulBeforeUtf8[70] = (byte) 0xC0; // overlong lead byte
        assertEquals(70, Utf8.validateNoNul(nulBeforeUtf8, 0, nulBeforeUtf8.length));

        // Valid multi-byte UTF-8 + NUL -> reports NUL offset
        byte[] utf8PlusNul = ("a".repeat(40) + "é🎉中文" + "b".repeat(40)).getBytes(StandardCharsets.UTF_8);
        utf8PlusNul[utf8PlusNul.length - 3] = 0;
        assertEquals(-(utf8PlusNul.length - 3 + 2), Utf8.validateNoNul(utf8PlusNul, 0, utf8PlusNul.length));
    }

    @Test
    void findZeroByteBoundariesAndHighBytes() {
        // Clean ranges across 0..72 with tricky fill bytes (0x01, 0x7F, 0x80, 0xFF)
        byte[] fills = {0x01, 0x7F, (byte) 0x80, (byte) 0xFF};
        for (byte fill : fills) {
            for (int len = 0; len <= 72; len++) {
                byte[] buf = new byte[len + 6]; // pad with 0x00 outside slice
                java.util.Arrays.fill(buf, 3, 3 + len, fill);
                assertEquals(-1, SwarUtil.findZeroByte(buf, 3, 3 + len),
                        "clean fill=" + (fill & 0xFF) + " len=" + len);
            }
        }
        // Single NUL at every lane across 32-byte SWAR, 8-byte SWAR, and scalar tail
        for (int len : new int[] {1, 7, 8, 9, 31, 32, 33, 63, 64, 65, 72}) {
            for (int pos = 0; pos < len; pos++) {
                byte[] buf = new byte[len + 6];
                java.util.Arrays.fill(buf, 3, 3 + len, (byte) 0x80);
                buf[3 + pos] = 0;
                assertEquals(3 + pos, SwarUtil.findZeroByte(buf, 3, 3 + len),
                        "nul at pos=" + pos + " len=" + len);
            }
        }
    }

    @Test
    void speculativeShapeDivergenceAndStrictDuplicates() {
        // 6 repeated objects (promotes KeyShape after 3 repeats), then:
        // - omitted trailing field
        // - extra trailing field
        // - reordered keys
        // - escaped key spelling
        String json = "["
                + "{\"id\":1,\"name\":\"a\",\"ok\":true},"
                + "{\"id\":2,\"name\":\"b\",\"ok\":false},"
                + "{\"id\":3,\"name\":\"c\",\"ok\":true},"
                + "{\"id\":4,\"name\":\"d\",\"ok\":null},"
                + "{\"id\":5,\"name\":\"e\"},"                              // omitted trailing
                + "{\"id\":6,\"name\":\"f\",\"ok\":true,\"extra\":99},"     // extra field
                + "{\"name\":\"g\",\"id\":7,\"ok\":false},"                 // reordered
                + "{\"id\":8,\"na\\u006de\":\"h\",\"ok\":true}"             // escaped key
                + "]";

        JqArray lenient = (JqArray) JqValues.parse(json.getBytes(StandardCharsets.UTF_8));
        JqArray strict = (JqArray) JqValues.parseStrict(json.getBytes(StandardCharsets.UTF_8));
        assertEquals(8, lenient.size());
        assertEquals(lenient, strict);
        assertEquals(2, ((JqObject) strict.get(4)).size());
        assertEquals(4, ((JqObject) strict.get(5)).size());
        assertEquals(99L, ((JqNumber) ((JqObject) strict.get(5)).get("extra")).longValue());
        assertEquals("g", ((JqString) ((JqObject) strict.get(6)).get("name")).stringValue());
        assertEquals("h", ((JqString) ((JqObject) strict.get(7)).get("name")).stringValue());

        // Duplicate key AFTER KeyShape promotion must still be rejected in strict REJECT mode
        String dupAfterPromote = "["
                + "{\"a\":1,\"b\":2},"
                + "{\"a\":3,\"b\":4},"
                + "{\"a\":5,\"b\":6},"
                + "{\"a\":7,\"b\":8},"
                + "{\"a\":9,\"b\":10,\"a\":11}"
                + "]";
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(dupAfterPromote.getBytes(StandardCharsets.UTF_8)));

        // KEEP_LAST after KeyShape promotion must keep the later value at the first key's position
        ParseOptions keepLast = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        JqArray kept = (JqArray) JqValues.parseStrict(dupAfterPromote.getBytes(StandardCharsets.UTF_8), keepLast);
        JqObject last = (JqObject) kept.get(4);
        assertEquals(2, last.size());
        assertEquals(11L, ((JqNumber) last.get("a")).longValue());
        assertEquals(10L, ((JqNumber) last.get("b")).longValue());
    }

    @Test
    void speculativeRotatingNestedSchemas() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < 10; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"orderId\":").append(i)
              .append(",\"customer\":\"c").append(i).append('"')
              .append(",\"items\":[")
              .append("{\"sku\":\"s1\",\"qty\":1,\"price\":9.5},")
              .append("{\"sku\":\"s2\",\"qty\":2,\"price\":12.25}")
              .append("]}");
        }
        sb.append(']');
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        JqValue a = JqValues.parse(bytes);
        JqValue b = JqValues.parseStrict(bytes);
        assertEquals(a, b);
        assertEquals(10, ((JqArray) b).size());
    }

    @Test
    void strictLiteralsAndSwarStringDisambiguation() {
        // Strict literals: valid & truncated/corrupted
        assertEquals(JqBoolean.TRUE, JqValues.parseStrict("true".getBytes(StandardCharsets.UTF_8)));
        assertEquals(JqBoolean.FALSE, JqValues.parseStrict("false".getBytes(StandardCharsets.UTF_8)));
        assertEquals(JqNull.NULL, JqValues.parseStrict("null".getBytes(StandardCharsets.UTF_8)));
        for (String bad : new String[] {"tru", "trux", "fals", "falsx", "nul", "nulx"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseStrict(bad.getBytes(StandardCharsets.UTF_8)),
                    "should reject: " + bad);
        }

        // SWAR 8-byte word containing BOTH quote and backslash in either order
        String[] pairs = {
                "{\"a\":\"x\",\"b\":\"\\\\\"}",          // quote before backslash in same 8B word
                "{\"a\":\"a\\nb\",\"b\":\"ok\"}",        // backslash before quote in same 8B word
                "{\"a\":\"1234567\\n89012345\"}",        // backslash with NO quote in same 8B word
                "{\"a\":\"\\\"hello\\\"\"}",             // escaped quotes
        };
        for (String s : pairs) {
            byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
            JqValue lenient = JqValues.parse(bytes);
            JqValue strict = JqValues.parseStrict(bytes);
            assertEquals(lenient, strict, "parity for " + s);
        }
    }

    @Test
    void swarEightDigitsAndCursorScanInteger() {
        // Every non-digit byte (0..255 \ '0'..'9') rejected at every lane 0..7
        byte[] buf = "12345678".getBytes(StandardCharsets.US_ASCII);
        assertTrue(SwarUtil.isEightDigits(SwarUtil.loadLong(buf, 0)));
        assertEquals(12345678, SwarUtil.parseEightDigits(SwarUtil.loadLong(buf, 0)));
        byte[] zeros = "00000000".getBytes(StandardCharsets.US_ASCII);
        assertEquals(0, SwarUtil.parseEightDigits(SwarUtil.loadLong(zeros, 0)));
        byte[] nines = "99999999".getBytes(StandardCharsets.US_ASCII);
        assertEquals(99999999, SwarUtil.parseEightDigits(SwarUtil.loadLong(nines, 0)));

        for (int lane = 0; lane < 8; lane++) {
            for (int b = 0; b < 256; b++) {
                byte[] test = "12345678".getBytes(StandardCharsets.US_ASCII);
                test[lane] = (byte) b;
                boolean expected = (b >= '0' && b <= '9');
                assertEquals(expected, SwarUtil.isEightDigits(SwarUtil.loadLong(test, 0)),
                        "lane=" + lane + " byte=" + b);
            }
        }

        // JqCursor.readInt / readLong across 1-, 8-, 10-, 16-, 19-digit boundaries
        long[] longs = {0L, -1L, 12345678L, -12345678L, 1234567890123456L, -1234567890123456L,
                Long.MAX_VALUE, Long.MIN_VALUE};
        for (long v : longs) {
            JqValues.JqCursor c = JqValues.strictCursor(Long.toString(v).getBytes(StandardCharsets.US_ASCII));
            assertTrue(c.readLong(), "readLong for " + v);
            assertEquals(v, c.longValue());
        }
        int[] ints = {0, -1, 12345678, -12345678, Integer.MAX_VALUE, Integer.MIN_VALUE};
        for (int v : ints) {
            JqValues.JqCursor c = JqValues.strictCursor(Integer.toString(v).getBytes(StandardCharsets.US_ASCII));
            assertTrue(c.readInt(), "readInt for " + v);
            assertEquals(v, c.intValue());
        }
        // Overflow & leading-zero must decline cleanly to fallback
        assertFalse(JqValues.strictCursor("2147483648".getBytes(StandardCharsets.US_ASCII)).readInt());
        assertFalse(JqValues.strictCursor("-2147483649".getBytes(StandardCharsets.US_ASCII)).readInt());
        assertFalse(JqValues.strictCursor("9223372036854775808".getBytes(StandardCharsets.US_ASCII)).readLong());
        assertFalse(JqValues.strictCursor("-9223372036854775809".getBytes(StandardCharsets.US_ASCII)).readLong());
        assertFalse(JqValues.strictCursor("012345678".getBytes(StandardCharsets.US_ASCII)).readLong());
    }

    @Test
    void keyShapeWordMatchBoundariesAndWhitespace() {
        // Test keys of lengths 1..20 (covering totalLen <=8, 9..16, and >16 fallback)
        // both compact and with whitespace before ':'.
        StringBuilder compact = new StringBuilder("[");
        StringBuilder spaced = new StringBuilder("[");
        for (int row = 0; row < 6; row++) {
            if (row > 0) {
                compact.append(',');
                spaced.append(',');
            }
            compact.append('{');
            spaced.append('{');
            for (int klen = 1; klen <= 20; klen++) {
                if (klen > 1) {
                    compact.append(',');
                    spaced.append(", ");
                }
                String key = "k".repeat(klen);
                compact.append('"').append(key).append("\":").append(row * 100 + klen);
                spaced.append('"').append(key).append("\" : ").append(row * 100 + klen);
            }
            compact.append('}');
            spaced.append('}');
        }
        compact.append(']');
        spaced.append(']');

        byte[] cb = compact.toString().getBytes(StandardCharsets.UTF_8);
        byte[] sb = spaced.toString().getBytes(StandardCharsets.UTF_8);
        JqValue cLen = JqValues.parse(cb);
        JqValue cStr = JqValues.parseStrict(cb);
        JqValue sLen = JqValues.parse(sb);
        JqValue sStr = JqValues.parseStrict(sb);
        assertEquals(cLen, cStr);
        assertEquals(cLen, sLen);
        assertEquals(cLen, sStr);
        assertEquals(6, cLen.size());
        JqValue last = ((JqArray) cLen).get(5);
        assertEquals(20, last.size());
        assertEquals(520L, last.getField("k".repeat(20)).longValue());
    }

    @Test
    void multiShapePromotionPromotesAllRotatingSchemas() {
        // 5 distinct nested schemas repeating 5 times each: all 5 must promote
        // into shapeCache (regression guard for one-shot schemaRepeatHits bug, #231).
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < 5; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"config\":{\"QUARKUS_VERSION\":\"3.8\",\"JAVA_VERSION\":\"27\"},")
              .append("\"results\":{\"load\":{\"avThroughput\":").append(i).append(",\"maxRss\":200},")
              .append("\"build\":{\"avBuildTime\":5.0}}}");
        }
        sb.append(']');
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        JqValues.JsonByteReader reader = new JqValues.JsonByteReader(bytes, 0, bytes.length);
        JqValue parsed = JqValues.parseValueBytes(reader, 0);
        assertEquals(5, parsed.size());
        assertEquals(5, reader.promotedShapeCount(), "all 5 repeated schemas should promote");
        assertEquals(parsed, JqValues.parseStrict(bytes));
    }

    @Test
    void multiShapeKey0BoundariesClockEvictionAndStrictErrors() {
        // Rotate schemas with key-0 lengths across every word boundary:
        // len 0 (tl=3), len 1 (tl=4), len 5 (tl=8), len 6 (tl=9),
        // len 13 (tl=16), len 18 (tl=21 > 16), plus an escaped key-0 schema.
        String[] compactElems = {
                "{\"\":1,\"z\":2}",
                "{\"a\":1,\"b\":2}",
                "{\"abcde\":1,\"b\":2}",
                "{\"abcdef\":1,\"b\":2}",
                "{\"k13_123456789\":1,\"b\":2}",
                "{\"long_key_123456789\":1,\"b\":2}",
                "{\"esc\\\"k\":1,\"b\":2}"
        };
        String[] spacedElems = {
                "{\"\" : 1, \"z\" : 2}",
                "{\"a\" : 1, \"b\" : 2}",
                "{\"abcde\" : 1, \"b\" : 2}",
                "{\"abcdef\" : 1, \"b\" : 2}",
                "{\"k13_123456789\" : 1, \"b\" : 2}",
                "{\"long_key_123456789\" : 1, \"b\" : 2}",
                "{\"esc\\\"k\" : 1, \"b\" : 2}"
        };
        // Interleave with >16 one-off schemas to exercise clock eviction protecting hot shapes
        StringBuilder compact = new StringBuilder("[");
        StringBuilder spaced = new StringBuilder("[");
        int count = 0;
        for (int round = 0; round < 5; round++) {
            for (int s = 0; s < compactElems.length; s++) {
                if (count++ > 0) { compact.append(','); spaced.append(','); }
                compact.append(compactElems[s]);
                spaced.append(spacedElems[s]);
            }
            for (int u = 0; u < 5; u++) {
                String unique = "{\"uniq_" + round + "_" + u + "\":" + u + "}";
                compact.append(',').append(unique);
                spaced.append(',').append(unique);
                count++;
            }
        }
        // End with a tiny object right at EOF (< 8 bytes remaining at key 0 -> matchShapeAtKey0Short)
        compact.append(",{\"a\":1}]");
        spaced.append(",{\"a\":1}]");

        byte[] cb = compact.toString().getBytes(StandardCharsets.UTF_8);
        byte[] sb = spaced.toString().getBytes(StandardCharsets.UTF_8);
        JqValue cLen = JqValues.parse(cb);
        JqValue cStr = JqValues.parseStrict(cb);
        JqValue sLen = JqValues.parse(sb);
        JqValue sStr = JqValues.parseStrict(sb);
        assertEquals(cLen, cStr);
        assertEquals(cLen, sLen);
        assertEquals(cLen, sStr);
        assertEquals(count + 1, cStr.size());

        // Strict missing colon after promoted 6-byte key 0 (tl=9) must still fail
        String badColon = "["
                + "{\"a\":1},{\"a\":2},{\"a\":3},"
                + "{\"abcdef\":1},{\"abcdef\":2},{\"abcdef\":3},"
                + "{\"a\":4},{\"abcdef\"x:5}]";
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(badColon.getBytes(StandardCharsets.UTF_8)));

        // Strict duplicate key on a secondary promoted shape must still fail
        String badDup = "["
                + "{\"a\":1,\"b\":2},{\"a\":1,\"b\":2},{\"a\":1,\"b\":2},"
                + "{\"abcdef\":1,\"y\":2},{\"abcdef\":1,\"y\":2},{\"abcdef\":1,\"y\":2},"
                + "{\"a\":1,\"b\":2},{\"abcdef\":1,\"y\":2,\"abcdef\":3}]";
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(badDup.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void escapedKey0SchemasDoNotPromoteIntoShapeCache() {
        // Repeated schemas whose key 0 requires escaping (quote, backslash, control char)
        // must still share keys via schemaCache, but never promote a dead KeyShape slot.
        StringBuilder onlyEscaped = new StringBuilder("[");
        for (int i = 0; i < 10; i++) {
            if (i > 0) onlyEscaped.append(',');
            onlyEscaped.append("{\"esc\\\"k\":").append(i).append(",\"b\":2}");
        }
        onlyEscaped.append(']');
        byte[] escBytes = onlyEscaped.toString().getBytes(StandardCharsets.UTF_8);
        JqValues.JsonByteReader escReader = new JqValues.JsonByteReader(escBytes, 0, escBytes.length);
        JqValue escParsed = JqValues.parseValueBytes(escReader, 0);
        assertEquals(10, escParsed.size());
        assertEquals(0, escReader.promotedShapeCount(), "escaped key-0 schema must not promote");
        assertNull(escReader.previousShape, "escaped key-0 schema must not arm previousShape");
        assertNotNull(escReader.previousKeys, "escaped key-0 schema still populates schemaCache");
        assertEquals(escParsed, JqValues.parseStrict(escBytes));

        // Mixed with 3 plain repeated schemas: only the 3 plain schemas promote.
        StringBuilder mixed = new StringBuilder("[");
        int n = 0;
        for (int r = 0; r < 5; r++) {
            String[] elems = {
                    "{\"plainA\":" + r + ",\"v\":1}",
                    "{\"plainB\":" + r + ",\"v\":2}",
                    "{\"plainC\":" + r + ",\"v\":3}",
                    "{\"esc\\\"k\":" + r + ",\"v\":4}",
                    "{\"bs\\\\k\":" + r + ",\"v\":5}",
                    "{\"ctl\\tk\":" + r + ",\"v\":6}"
            };
            for (String e : elems) {
                if (n++ > 0) mixed.append(',');
                mixed.append(e);
            }
        }
        mixed.append(']');
        byte[] mixBytes = mixed.toString().getBytes(StandardCharsets.UTF_8);
        JqValues.JsonByteReader mixReader = new JqValues.JsonByteReader(mixBytes, 0, mixBytes.length);
        JqValue mixParsed = JqValues.parseValueBytes(mixReader, 0);
        assertEquals(n, mixParsed.size());
        assertEquals(3, mixReader.promotedShapeCount(), "only plain key-0 schemas should promote");
        assertEquals(mixParsed, JqValues.parseStrict(mixBytes));
    }

    @Test
    void repeatedShorterPrefixSharesKeysWithoutThrashingHotShapes() {
        // Promote 10 hot schemas (s0 has 3 keys, s1..s9 have 2 keys each).
        StringBuilder sb = new StringBuilder("[");
        int count = 0;
        for (int r = 0; r < 4; r++) {
            if (count++ > 0) sb.append(',');
            sb.append("{\"k0\":").append(r).append(",\"k1\":1,\"k2\":2}");
            for (int s = 1; s <= 9; s++) {
                sb.append(",{\"hot").append(s).append("\":").append(r).append(",\"v\":1}");
                count++;
            }
        }
        // Alternate full s0 with its shorter 2-key prefix 20 times.
        // Without findSharedKeys on the early-close path, each shorter prefix inserted a fresh
        // String[] into schemaCache and evicted all 9 sibling hot shapes via clock sweeps.
        for (int i = 0; i < 20; i++) {
            sb.append(",{\"k0\":").append(i).append(",\"k1\":1,\"k2\":2}");
            sb.append(",{\"k0\":").append(i).append(",\"k1\":1}");
            count += 2;
        }
        sb.append(']');

        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        JqValues.JsonByteReader reader = new JqValues.JsonByteReader(bytes, 0, bytes.length);
        JqValue parsed = JqValues.parseValueBytes(reader, 0);
        assertEquals(count, parsed.size());
        assertEquals(11, reader.promotedShapeCount(),
                "all 10 original schemas plus the repeated shorter prefix should remain promoted");
        assertEquals(parsed, JqValues.parseStrict(bytes));
    }

    @Test
    void decimalFastPathMatchesOfDoubleExactSemantics() {
        String[] strictLiterals = {
                // Non-integral fractional decimals (ofParsedFiniteDouble path)
                "0.1", "-0.1", "1.5", "-1.5", "3.14159265358979", "-3.14159265358979",
                "0.00000000000001", "-0.00000000000001",
                "99999999999999.9", "-99999999999999.9",
                "99999999999999.1", "-99999999999999.1",
                "1234567890123.45", "-1234567890123.45",
                "1.5e0", "-1.5e0",
                // Integral decimals (ofParsedFloatLong / -0.0 path)
                "0.0", "0.00", "0.00000000000000", "-0.0", "-0.00",
                "1.0", "-1.0", "42.0", "-42.0", "100.0", "100.000",
                "99999999999999.0", "-99999999999999.0",
                "1e0", "42e0", "-42e0", "0e0", "-0e0", "100.0e0",
                // Non-zero exponent fast path
                "1.5e2", "-1.5e2", "1.5e-2", "-1.5e-2", "100.0e-2", "0.0e5", "-0.0e-5",
                "1e15", "1e-15"
        };
        for (String lit : strictLiterals) {
            byte[] b = lit.getBytes(StandardCharsets.UTF_8);
            JqNumber expected = JqNumber.of(Double.parseDouble(lit), true);
            for (JqValue parsed : new JqValue[] { JqValues.parse(b), JqValues.parseStrict(b) }) {
                JqNumber actual = assertInstanceOf(JqNumber.class, parsed, lit);
                assertEquals(Double.doubleToRawLongBits(expected.doubleValue()),
                        Double.doubleToRawLongBits(actual.doubleValue()), "bits for " + lit);
                assertEquals(expected.isLongBacked(), actual.isLongBacked(), "isLongBacked for " + lit);
                assertEquals(expected.isIntegral(), actual.isIntegral(), "isIntegral for " + lit);
                assertEquals(expected.isFloatLexed(), actual.isFloatLexed(), "isFloatLexed for " + lit);
                assertEquals(expected.isNegativeZero(), actual.isNegativeZero(), "isNegativeZero for " + lit);
                assertEquals(expected.toJsonString(), actual.toJsonString(), "toJsonString for " + lit);
                assertEquals(expected, actual, "equals for " + lit);
            }
        }

        // Lenient shorthand decimals (no leading integer digit)
        for (String lit : new String[] { ".5", "-.5", ".0", "-.0" }) {
            JqNumber expected = JqNumber.of(Double.parseDouble(lit), true);
            JqNumber actual = assertInstanceOf(JqNumber.class, JqValues.parse(lit.getBytes(StandardCharsets.UTF_8)));
            assertEquals(Double.doubleToRawLongBits(expected.doubleValue()),
                    Double.doubleToRawLongBits(actual.doubleValue()), "lenient bits for " + lit);
            assertEquals(expected.isLongBacked(), actual.isLongBacked(), "lenient isLongBacked for " + lit);
            assertEquals(expected.isNegativeZero(), actual.isNegativeZero(), "lenient isNegativeZero for " + lit);
            assertEquals(expected.isFloatLexed(), actual.isFloatLexed(), "lenient isFloatLexed for " + lit);
        }
    }

    @Test
    void parseStringRawBytesCleanEscapedAndTruncated() {
        // 1. Clean strings across every SWAR / scalar-tail boundary + UTF-8
        String[] clean = {
                "", "a", "1234567", "12345678", "123456789",
                "0123456789abcdef", "0123456789abcdefX",
                "café 😀 " + "z".repeat(160)
        };
        for (String expected : clean) {
            byte[] doc = ("\"" + expected + "\"").getBytes(StandardCharsets.UTF_8);
            JqValues.JqCursor cursor = JqValues.strictCursor(doc, ParseOptions.defaults());
            assertTrue(cursor.beginDocument());
            assertEquals(expected, cursor.readString(), "clean len=" + expected.length());
            assertTrue(cursor.endInput());
        }

        // 2. Escaped strings: short, sparse-long (SWAR resume + tryUnescapeJsonBytes),
        //    dense (streak >= 2 scalar burst), surrogate pair, and tail boundaries.
        String[][] escapedCases = {
                {"a\\nb\\\"c\\\\d\\/e\\bf\\fr\\t", "a\nb\"c\\d/e\bf\fr\t"},
                {"x".repeat(200) + "\\n" + "y".repeat(200), "x".repeat(200) + "\n" + "y".repeat(200)},
                {"\\n".repeat(40) + "tail", "\n".repeat(40) + "tail"},
                {"\\u0041".repeat(30) + "Z", "A".repeat(30) + "Z"},
                {"hi \\uD83D\\uDE00 bye", "hi \uD83D\uDE00 bye"},
                {"abcdefg\\n", "abcdefg\n"},
                {"abcdefgh\\n", "abcdefgh\n"},
                {"\\n" + "q".repeat(160) + "\\t" + "r".repeat(160) + "\\\"", "\n" + "q".repeat(160) + "\t" + "r".repeat(160) + "\""}
        };
        // Prime SCAN_SCRATCH once so tryUnescapeJsonBytes is also exercised on the second pass
        for (int pass = 0; pass < 2; pass++) {
            for (String[] pair : escapedCases) {
                byte[] doc = ("\"" + pair[0] + "\"").getBytes(StandardCharsets.UTF_8);
                JqValues.JqCursor cursor = JqValues.strictCursor(doc, ParseOptions.defaults());
                assertTrue(cursor.beginDocument());
                assertEquals(pair[1], cursor.readString(), "pass=" + pass + " raw=" + pair[0]);
                assertTrue(cursor.endInput());

                // Also verify escaped object key path (internKeyEscaped -> parseStringRawBytes)
                byte[] objDoc = ("{\"" + pair[0] + "\":1}").getBytes(StandardCharsets.UTF_8);
                JqValue parsed = JqValues.parseStrict(objDoc);
                assertEquals(1L, parsed.getField(pair[1]).longValue());
                assertEquals(parsed, JqValues.parse(objDoc));
            }
        }

        // 3. Unterminated clean & escaped strings must signal overrun (cursor.readString() == null)
        String[] truncated = {
                "\"abc",
                "\"0123456789abcdef",
                "\"01234567\\nabc",
                "\"" + "\\n".repeat(20)
        };
        for (String bad : truncated) {
            byte[] doc = bad.getBytes(StandardCharsets.UTF_8);
            JqValues.JqCursor cursor = JqValues.strictCursor(doc, ParseOptions.defaults());
            assertTrue(cursor.beginDocument());
            assertNull(cursor.readString(), "truncated must fall back: " + bad);
        }

        // 4. Invalid strict escapes throw IllegalArgumentException
        String[] badEscapes = {
                "\"a\\xb\"", "\"a\\u00zz\"", "\"a\\uD800\"", "\"a\\uDC00\"", "\"a\\"
        };
        for (String bad : badEscapes) {
            byte[] doc = bad.getBytes(StandardCharsets.UTF_8);
            JqValues.JqCursor cursor = JqValues.strictCursor(doc, ParseOptions.defaults());
            assertTrue(cursor.beginDocument());
            assertThrows(IllegalArgumentException.class, cursor::readString, "should reject: " + bad);
        }
    }

    @Test
    void parseArrayBytesSizesNestingAndErrors() {
        // 1. Sizes across 0, 1, 2 fast paths, inline 8, and doubling boundaries (compact + spaced)
        int[] sizes = {0, 1, 2, 3, 7, 8, 9, 16, 17, 64, 100};
        for (int n : sizes) {
            StringBuilder compact = new StringBuilder("[");
            StringBuilder spaced = new StringBuilder(" [ ");
            for (int i = 0; i < n; i++) {
                if (i > 0) {
                    compact.append(',');
                    spaced.append(" , ");
                }
                compact.append(i);
                spaced.append(i);
            }
            compact.append(']');
            spaced.append(" ] ");

            for (String json : new String[]{compact.toString(), spaced.toString()}) {
                byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                JqValue lenient = JqValues.parse(bytes);
                JqValue strict = JqValues.parseStrict(bytes);
                assertEquals(n, lenient.size(), "lenient size for n=" + n);
                assertEquals(lenient, strict, "lenient/strict mismatch for n=" + n);
                if (n == 0) {
                    assertSame(JqArray.EMPTY, lenient);
                    assertSame(JqArray.EMPTY, strict);
                } else {
                    assertEquals(0L, ((JqArray) strict).get(0).longValue());
                    assertEquals(n - 1L, ((JqArray) strict).get(n - 1).longValue());
                }
            }
        }

        // 2. Directly nested [[...]] arrays (including stackCounts growth > 16 and deep nesting)
        String[] nested = {
                "[[]]", "[[1]]", "[[1,2]]", "[[1,2,3]]",
                "[[],[1],[1,2],[1,2,3,4,5,6,7,8,9]]",
                " [ [ 1 , 2 ] , [ 3 , 4 ] ] "
        };
        for (String json : nested) {
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            JqValue lenient = JqValues.parse(bytes);
            JqValue strict = JqValues.parseStrict(bytes);
            assertEquals(lenient, strict, "nested mismatch: " + json);
            assertEquals(JqValues.parse(json), strict);
        }

        // Deep nesting (200 levels) must succeed iteratively without StackOverflowError
        String deep200 = "[".repeat(200) + "42" + "]".repeat(200);
        JqValue deepVal = JqValues.parseStrict(deep200.getBytes(StandardCharsets.UTF_8));
        JqValue cur = deepVal;
        for (int i = 0; i < 200; i++) {
            assertEquals(1, cur.size());
            cur = ((JqArray) cur).get(0);
        }
        assertEquals(42L, cur.longValue());

        // maxDepth enforcement on both single and nested arrays
        ParseOptions depth2 = ParseOptions.defaults().withMaxDepth(2);
        assertDoesNotThrow(() -> JqValues.parseStrict("[[1]]".getBytes(StandardCharsets.UTF_8), depth2));
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("[[[1]]]".getBytes(StandardCharsets.UTF_8), depth2));

        // 3. Strict syntax errors at every fast-path and loop boundary (0, 1, 2, 3+, nested)
        String[] invalidStrict = {
                "[", "[1", "[1,2", "[1,2,3", "[[", "[[1]", "[[1,2",
                "[1 2]", "[1,2 3]", "[1,2,3 4]", "[[1] 2]",
                "[1,]", "[1,2,]", "[1,2,3,]", "[[1],]"
        };
        for (String bad : invalidStrict) {
            assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseStrict(bad.getBytes(StandardCharsets.UTF_8)),
                    "strict must reject: " + bad);
        }

        // 4. Lenient truncated arrays match existing lenient contract
        assertEquals(1, JqValues.parse("[".getBytes(StandardCharsets.UTF_8)).size());
        assertEquals(JqNull.NULL, ((JqArray) JqValues.parse("[".getBytes(StandardCharsets.UTF_8))).get(0));
        assertEquals(JqValues.parse("[1]"), JqValues.parse("[1".getBytes(StandardCharsets.UTF_8)));
        assertEquals(JqValues.parse("[1,2]"), JqValues.parse("[1,2".getBytes(StandardCharsets.UTF_8)));
        assertEquals(JqValues.parse("[1,2,3]"), JqValues.parse("[1,2,3".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void swarQuoteBackslashDisambiguationAcrossParsers() {
        ParseOptions trustUnique = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        byte[][] knownTarget = { "target".getBytes(StandardCharsets.UTF_8) };
        int[] knownHashes = { JqValues.hashFieldName(knownTarget[0], 0, knownTarget[0].length) };

        // Cover closing quote and backslash at every SWAR lane (0..7) in both
        // the first 8-byte word (lengths 0..7) and second 8-byte word (8..15),
        // with quote-before-backslash AND backslash-before-quote in the same word.
        for (int len = 0; len <= 16; len++) {
            String prefix = "a".repeat(len);
            // 1. Clean key followed immediately by value containing backslash in same 8B word
            String cleanKeyJson = "{\"" + prefix + "\":\"\\\\x\",\"target\":1}";
            byte[] cleanKeyBytes = cleanKeyJson.getBytes(StandardCharsets.UTF_8);
            JqValue expectedClean = JqValues.parse(cleanKeyJson);
            assertEquals(expectedClean, JqValues.parse(cleanKeyBytes), "lenient clean len=" + len);
            assertEquals(expectedClean, JqValues.parseStrict(cleanKeyBytes), "strict clean len=" + len);
            assertEquals(expectedClean, JqValues.parseDocument(cleanKeyBytes).toJqValue(), "doc lenient len=" + len);
            assertEquals(expectedClean, JqValues.parseDocumentStrict(cleanKeyBytes, trustUnique).toJqValue(),
                    "doc strict len=" + len);
            assertTrue(StrictByteValidator.validate(cleanKeyBytes, 0, cleanKeyBytes.length, trustUnique),
                    "validator clean len=" + len);
            assertEquals(JqNumber.of(1),
                    io.hyperfoil.tools.jjq.JqProgram.compile(".target").apply(cleanKeyBytes),
                    "skipper clean len=" + len);

            // 2. Escaped key at every lane (backslash before quote in same 8B word)
            String escKeyJson = "{\"" + prefix + "\\n\":\"v\",\"target\":2}";
            byte[] escKeyBytes = escKeyJson.getBytes(StandardCharsets.UTF_8);
            JqValue expectedEscKey = JqValues.parse(escKeyJson);
            assertEquals(expectedEscKey, JqValues.parse(escKeyBytes), "lenient escKey len=" + len);
            assertEquals(expectedEscKey, JqValues.parseStrict(escKeyBytes), "strict escKey len=" + len);
            assertEquals(expectedEscKey, JqValues.parseDocument(escKeyBytes).toJqValue(), "doc lenient escKey len=" + len);
            assertEquals(expectedEscKey, JqValues.parseDocumentStrict(escKeyBytes, trustUnique).toJqValue(),
                    "doc strict escKey len=" + len);
            assertTrue(StrictByteValidator.validate(escKeyBytes, 0, escKeyBytes.length, trustUnique),
                    "validator escKey len=" + len);

            // 3. Escaped string value followed by clean tail of every length 0..16
            //    (exercises parseDeferredWithEscapesBytes SWAR resume, skipStrictString,
            //    TapeParser.scanCleanString, StrictByteValidator, and JsonByteSkipper.skipString)
            String escValJson = "{\"skip\":\"x\\n" + prefix + "\",\"target\":3}";
            byte[] escValBytes = escValJson.getBytes(StandardCharsets.UTF_8);
            JqValue expectedEscVal = JqValues.parse(escValJson);
            assertEquals(expectedEscVal, JqValues.parse(escValBytes), "lenient escVal len=" + len);
            assertEquals(expectedEscVal, JqValues.parseStrict(escValBytes), "strict escVal len=" + len);
            assertEquals(expectedEscVal, JqValues.parseDocument(escValBytes).toJqValue(), "doc lenient escVal len=" + len);
            assertEquals(expectedEscVal, JqValues.parseDocumentStrict(escValBytes, trustUnique).toJqValue(),
                    "doc strict escVal len=" + len);
            assertTrue(StrictByteValidator.validate(escValBytes, 0, escValBytes.length, trustUnique),
                    "validator escVal len=" + len);
            assertEquals(JqNumber.of(3),
                    io.hyperfoil.tools.jjq.JqProgram.compile(".target").apply(escValBytes),
                    "skipper escVal len=" + len);

            // 4. JqCursor.skipUnknownField -> skipStrictString for both clean & escaped strings
            for (byte[] sample : new byte[][] {cleanKeyBytes, escValBytes}) {
                JqValues.JqCursor c = JqValues.strictCursor(sample);
                assertTrue(c.beginDocument() && c.beginObject());
                assertTrue(c.nextField());
                assertEquals(JqValues.JqCursor.UNKNOWN_FIELD, c.fieldIndexHashed(knownTarget, knownHashes));
                assertTrue(c.skipUnknownField(), "skipUnknownField string len=" + len);
                assertTrue(c.nextField());
                assertEquals(0, c.fieldIndexHashed(knownTarget, knownHashes));
                assertTrue(c.expectColon() && c.readInt());
                assertFalse(c.nextField());
                assertTrue(c.endInput());
            }
        }
    }

    @Test
    void loadIntLiteralsAcrossParsersAndValidators() {
        ParseOptions trustUnique = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        byte[][] knownTarget = { "target".getBytes(StandardCharsets.UTF_8) };
        int[] knownHashes = { JqValues.hashFieldName(knownTarget[0], 0, knownTarget[0].length) };
        io.hyperfoil.tools.jjq.JqProgram getA = io.hyperfoil.tools.jjq.JqProgram.compile(".a");

        // Valid literals at exact EOF and inside containers
        for (String lit : new String[] {"true", "false", "null"}) {
            byte[] raw = lit.getBytes(StandardCharsets.UTF_8);
            JqValue expected = JqValues.parseStrict(raw);
            assertEquals(expected, JqValues.parseDocumentStrict(raw, trustUnique).toJqValue(), "doc top " + lit);
            assertTrue(StrictByteValidator.validate(raw, 0, raw.length, trustUnique), "validator top " + lit);

            byte[] inObj = ("{\"a\":" + lit + "}").getBytes(StandardCharsets.UTF_8);
            assertEquals(JqValues.parseStrict(inObj),
                    JqValues.parseDocumentStrict(inObj, trustUnique).toJqValue(), "doc obj " + lit);
            assertTrue(StrictByteValidator.validate(inObj, 0, inObj.length, trustUnique), "validator obj " + lit);
            assertEquals(expected, getA.apply(inObj), "skipper obj " + lit);

            byte[] inArr = ("[" + lit + "," + lit + "]").getBytes(StandardCharsets.UTF_8);
            assertEquals(JqValues.parseStrict(inArr),
                    JqValues.parseDocumentStrict(inArr, trustUnique).toJqValue(), "doc arr " + lit);
            assertTrue(StrictByteValidator.validate(inArr, 0, inArr.length, trustUnique), "validator arr " + lit);

            // JqCursor.skipUnknownField -> skipStrictValue literal arms
            byte[] skipObj = ("{\"extra\":" + lit + ",\"target\":7}").getBytes(StandardCharsets.UTF_8);
            JqValues.JqCursor c = JqValues.strictCursor(skipObj);
            assertTrue(c.beginDocument() && c.beginObject() && c.nextField());
            assertEquals(JqValues.JqCursor.UNKNOWN_FIELD, c.fieldIndexHashed(knownTarget, knownHashes));
            assertTrue(c.skipUnknownField(), "cursor skip " + lit);
            assertTrue(c.nextField());
            assertEquals(0, c.fieldIndexHashed(knownTarget, knownHashes));
            assertTrue(c.expectColon() && c.readInt() && c.intValue() == 7);
            assertFalse(c.nextField());
            assertTrue(c.endInput());
        }

        // JqCursor.readBoolean / readNull valid + boundary cases
        JqValues.JqCursor cTrue = JqValues.strictCursor("true".getBytes(StandardCharsets.UTF_8));
        assertTrue(cTrue.readBoolean() && cTrue.booleanValue() && cTrue.endInput());
        JqValues.JqCursor cFalse = JqValues.strictCursor("false".getBytes(StandardCharsets.UTF_8));
        assertTrue(cFalse.readBoolean() && !cFalse.booleanValue() && cFalse.endInput());
        JqValues.JqCursor cNull = JqValues.strictCursor("null".getBytes(StandardCharsets.UTF_8));
        assertTrue(cNull.readNull() && cNull.endInput());

        // Truncated and near-miss 4/5-byte spellings across all validators/parsers
        String[] badLiterals = {
                "t", "tr", "tru", "trux", "trueX", "tRue",
                "f", "fa", "fal", "fals", "falsx", "falseX", "fAlse",
                "n", "nu", "nul", "nulx", "nullX", "nUll"
        };
        for (String bad : badLiterals) {
            byte[] raw = bad.getBytes(StandardCharsets.UTF_8);
            assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseDocumentStrict(raw, trustUnique),
                    "doc top must reject: " + bad);
            assertFalse(StrictByteValidator.validate(raw, 0, raw.length, trustUnique),
                    "validator top must reject: " + bad);

            byte[] inObj = ("{\"a\":" + bad + "}").getBytes(StandardCharsets.UTF_8);
            assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseDocumentStrict(inObj, trustUnique),
                    "doc obj must reject: " + bad);
            assertFalse(StrictByteValidator.validate(inObj, 0, inObj.length, trustUnique),
                    "validator obj must reject: " + bad);

            byte[] inArr = ("[" + bad + "]").getBytes(StandardCharsets.UTF_8);
            assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseDocumentStrict(inArr, trustUnique),
                    "doc arr must reject: " + bad);
            assertFalse(StrictByteValidator.validate(inArr, 0, inArr.length, trustUnique),
                    "validator arr must reject: " + bad);

            // JqCursor.readBoolean / readNull must either return false or leave trailing content
            JqValues.JqCursor cb = JqValues.strictCursor(raw);
            assertFalse(cb.readBoolean() && cb.endInput(), "cursor readBoolean must not consume: " + bad);
            JqValues.JqCursor cn = JqValues.strictCursor(raw);
            assertFalse(cn.readNull() && cn.endInput(), "cursor readNull must not consume: " + bad);

            // JqCursor.skipUnknownField must reject invalid literal inside object
            byte[] skipBad = ("{\"extra\":" + bad + ",\"target\":7}").getBytes(StandardCharsets.UTF_8);
            JqValues.JqCursor cs = JqValues.strictCursor(skipBad);
            if (cs.beginDocument() && cs.beginObject() && cs.nextField()
                    && cs.fieldIndexHashed(knownTarget, knownHashes) == JqValues.JqCursor.UNKNOWN_FIELD) {
                assertFalse(cs.skipUnknownField() && cs.nextField()
                        && cs.fieldIndexHashed(knownTarget, knownHashes) == 0,
                        "cursor skipUnknownField must reject: " + bad);
            }
        }
    }

    @Test
    void swarParseLeadingDigitsAndEightDigitsDec() {
        // Full 8-digit SWAR parsing across boundary values
        String[] eightCases = {"00000000", "00000001", "10000000", "09080706", "12345678", "99999999"};
        for (String s : eightCases) {
            long w = SwarUtil.loadLong(s.getBytes(StandardCharsets.US_ASCII), 0);
            assertEquals(0L, SwarUtil.nonDigitMask(w), s);
            assertEquals(Integer.parseInt(s), SwarUtil.parseEightDigits(w), s);
            assertEquals(Integer.parseInt(s), SwarUtil.parseEightDigitsDec(w - 0x3030303030303030L), s);
        }

        // Leading 1..7 digits followed by tricky non-digit delimiter & trailing garbage bytes:
        // verifies subtract-before-shift never borrows into valid digit lanes.
        byte[] delimiters = {
                0x00, 0x01, '\n', ' ', ',', '.', '/', ':', 'e', 'E', ']', '}', 0x7F, (byte) 0x80, (byte) 0xFF
        };
        String[] digitPrefixes = {"0000000", "9999999", "1234567", "9876543", "0070409"};
        for (int n = 1; n <= 7; n++) {
            for (String digits : digitPrefixes) {
                int expected = Integer.parseInt(digits.substring(0, n));
                for (byte delim : delimiters) {
                    byte[] buf = new byte[8];
                    for (int i = 0; i < n; i++) buf[i] = (byte) digits.charAt(i);
                    buf[n] = delim;
                    for (int i = n + 1; i < 8; i++) buf[i] = (byte) ((i & 1) == 0 ? 0x00 : 0xFF);
                    long w = SwarUtil.loadLong(buf, 0);
                    long nd = SwarUtil.nonDigitMask(w);
                    assertNotEquals(0L, nd, "n=" + n + " delim=" + (delim & 0xFF));
                    int shift = Long.numberOfTrailingZeros(nd) & ~7;
                    assertEquals(n * 8, shift, "shift for n=" + n + " delim=" + (delim & 0xFF));
                    assertEquals(delim, (byte) (w >>> shift), "sep byte for n=" + n);
                    assertEquals(expected, SwarUtil.parseLeadingDigits(w, shift),
                            "n=" + n + " digits=" + digits.substring(0, n) + " delim=" + (delim & 0xFF));
                }
            }
        }
    }

    @Test
    void swarNumberBytesAcrossDigitEofAndStrictBoundaries() {
        // 1. Plain integers across lengths 1..22 (1..7 SWAR, 8..15 wide SWAR, 16..18 tail long, 19..22 fallback)
        String allDigits = "1234567890123456789012";
        for (int len = 1; len <= 22; len++) {
            String pos = allDigits.substring(0, len);
            for (String lit : new String[] {pos, "-" + pos}) {
                assertNumberParity(lit);
            }
        }
        for (String lit : new String[] {
                "0", "-0", "9999999", "-9999999", "10000000", "-10000000",
                "999999999999999999", "-999999999999999999",
                "1000000000000000000", "-1000000000000000000",
                Long.toString(Long.MAX_VALUE), Long.toString(Long.MIN_VALUE),
                "18446744073709551615", "18446744073709551616"
        }) {
            assertNumberParity(lit);
        }

        // 2. Plain decimals across fraction lengths 1..22 (1..7 1-word SWAR, 8..15 2-word SWAR,
        //    16..18 tail BigDecimal.valueOf, 19..22 BigNumberBytes) and multiple integer lengths.
        String fracSource = "9876543210123456789012";
        for (String intPart : new String[] {"0", "1", "1234567", "12345678", "123456789012345", "1234567890123456789"}) {
            for (int flen = 1; flen <= 22; flen++) {
                String frac = fracSource.substring(0, flen);
                assertNumberParity(intPart + "." + frac);
                assertNumberParity("-" + intPart + "." + frac);
            }
        }
        // Integral decimals & -0.0 across SWAR (<=15 total digits) and BigDecimal (>=16 total digits) boundaries
        for (String lit : new String[] {
                "0.0", "-0.0", "0.0000000", "-0.0000000", "0.00000000", "-0.00000000",
                "0.00000000000000", "-0.00000000000000",
                "0.000000000000000", "-0.000000000000000", "0.0000000000000000", "-0.0000000000000000",
                "0.000000000000000000", "-0.000000000000000000",
                "42.00000000", "-42.00000000", "12345678.0000000", "123456789012345.0"
        }) {
            assertNumberParity(lit);
            JqNumber strRef = (JqNumber) JqValues.parseStrict(lit);
            JqNumber bare = (JqNumber) JqValues.parseStrict(lit.getBytes(StandardCharsets.UTF_8));
            JqNumber padded = (JqNumber) ((JqArray) JqValues.parseStrict(
                    ("[" + lit + ",\"trailing_padding\"]").getBytes(StandardCharsets.UTF_8))).get(0);
            assertEquals(strRef.isNegativeZero(), bare.isNegativeZero(), "bare -0.0 for " + lit);
            assertEquals(strRef.isNegativeZero(), padded.isNegativeZero(), "padded -0.0 for " + lit);
        }

        // 3. Exponent literals (with & without decimal point, padded & bare)
        for (String lit : new String[] {
                "0e0", "-0e0", "1e0", "42e0", "-42E0", "1e20", "1e-20", "1E+20",
                "1e0000000001", "1e0000000000", "1234567e3", "12345678e5", "-12345678E-5",
                "123456789012345678e-5", "1234567890123456789e2",
                "1.5e0", "-1.5e0", "1.234567e2", "1.2345678e5", "-1.23456789012345e-3",
                "1.2345678901234567e4", "0.0000000000000001e16", "12345678.12345678e-4"
        }) {
            assertNumberParity(lit);
        }

        // 4. Lenient shorthand, leading zeros, and special floats (both padded & bare)
        String[] lenientCases = {
                ".5", "-.5", ".0", "-.0", ".123456789012345678",
                "1.", "-1.", "12345678.", "01", "-01", "012345678", "01.5", "-01.5", "01e2",
                "-Infinity", "-NaN"
        };
        for (String lit : lenientCases) {
            byte[] bare = lit.getBytes(StandardCharsets.UTF_8);
            byte[] padded = ("[" + lit + ",\"trailing_padding\"]").getBytes(StandardCharsets.UTF_8);
            JqNumber a = assertInstanceOf(JqNumber.class, JqValues.parse(bare), "bare lenient " + lit);
            JqNumber b = assertInstanceOf(JqNumber.class, ((JqArray) JqValues.parse(padded)).get(0),
                    "padded lenient " + lit);
            assertEquals(Double.doubleToRawLongBits(a.doubleValue()),
                    Double.doubleToRawLongBits(b.doubleValue()), "lenient bits " + lit);
            assertEquals(a.toJsonString(), b.toJsonString(), "lenient json " + lit);
        }

        // 5. Strict syntax errors across SWAR, wide, near-EOF, decimal, and exponent paths
        String[] strictErrors = {
                "01", "-01", "00", "-00", "01234567", "-01234567", "012345678", "-012345678",
                "01234567890123456789",
                "01.5", "-01.5", "012345678.5", "1.", "-1.", "12345678.", ".5", "-.5", ".",
                "01e2", "-01e2", "012345678e2", "1e", "1e+", "1e-", "1.5e", "1.5e+",
                "1.12345678e", "1.1234567890123456e",
                "-", "-x", "-Infinity", "-NaN"
        };
        for (String bad : strictErrors) {
            assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseStrict(bad.getBytes(StandardCharsets.UTF_8)),
                    "bare strict must reject: " + bad);
            assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseStrict(("[" + bad + ",\"trailing_padding\"]").getBytes(StandardCharsets.UTF_8)),
                    "padded strict must reject: " + bad);
        }

        // 6. maxNumberLength and maxNumberScale limits enforced across SWAR, wide, near-EOF, decimal, exp
        ParseOptions maxLen6 = ParseOptions.defaults().withMaxNumberLength(6);
        assertDoesNotThrow(() -> JqValues.parseStrict("[123456,\"trailing_padding\"]".getBytes(StandardCharsets.UTF_8), maxLen6));
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("[1234567,\"trailing_padding\"]".getBytes(StandardCharsets.UTF_8), maxLen6));
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("[123456789,\"trailing_padding\"]".getBytes(StandardCharsets.UTF_8), maxLen6));
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("1234567".getBytes(StandardCharsets.UTF_8), maxLen6));
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("[1.23456,\"trailing_padding\"]".getBytes(StandardCharsets.UTF_8), maxLen6));
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("[1e12345,\"trailing_padding\"]".getBytes(StandardCharsets.UTF_8), maxLen6));

        ParseOptions maxScale4 = ParseOptions.defaults().withMaxNumberScale(4);
        assertDoesNotThrow(() -> JqValues.parseStrict("[1.2345,\"trailing_padding\"]".getBytes(StandardCharsets.UTF_8), maxScale4));
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("[1.23456,\"trailing_padding\"]".getBytes(StandardCharsets.UTF_8), maxScale4));
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("[1e5,\"trailing_padding\"]".getBytes(StandardCharsets.UTF_8), maxScale4));
    }

    private static void assertNumberParity(String lit) {
        byte[] bare = lit.getBytes(StandardCharsets.UTF_8);
        byte[] padded = ("[" + lit + ",\"trailing_padding\"]").getBytes(StandardCharsets.UTF_8);
        java.math.BigDecimal expectedBd = new java.math.BigDecimal(lit);
        JqNumber strRef = assertInstanceOf(JqNumber.class, JqValues.parseStrict(lit), "string ref " + lit);
        long expectedBits = Double.doubleToRawLongBits(strRef.doubleValue());

        JqNumber[] actuals = {
                assertInstanceOf(JqNumber.class, JqValues.parse(bare), "lenient bare " + lit),
                assertInstanceOf(JqNumber.class, JqValues.parseStrict(bare), "strict bare " + lit),
                assertInstanceOf(JqNumber.class, ((JqArray) JqValues.parse(padded)).get(0), "lenient padded " + lit),
                assertInstanceOf(JqNumber.class, ((JqArray) JqValues.parseStrict(padded)).get(0), "strict padded " + lit),
                assertInstanceOf(JqNumber.class, ((JqArray) JqValues.parseDocument(padded).toJqValue()).get(0),
                        "doc padded " + lit)
        };
        for (JqNumber actual : actuals) {
            assertEquals(expectedBits,
                    Double.doubleToRawLongBits(actual.doubleValue()), "double bits for " + lit);
            if ("-0".equals(lit)) {
                assertTrue(actual.isNegativeZero(), "isNegativeZero for -0");
                assertEquals(0, expectedBd.compareTo(actual.decimalValue()), "BigDecimal value for -0");
            } else {
                assertEquals(expectedBd, actual.decimalValue(), "BigDecimal for " + lit);
            }
            assertEquals(strRef.toJsonString(), actual.toJsonString(), "toJsonString for " + lit);
            assertEquals(strRef.isLongBacked(), actual.isLongBacked(), "isLongBacked for " + lit);
            assertEquals(strRef.isFloatLexed(), actual.isFloatLexed(), "isFloatLexed for " + lit);
        }
    }

    @Test
    void escapeWindowLoopControlGrowthUtf8AndSurrogates() {
        // 1. Dense control characters into a tiny initial ByteOutput so escapeWindowGrow triggers
        StringBuilder ctrlOnly = new StringBuilder();
        for (int r = 0; r < 20; r++) {
            for (int c = 0; c < 0x20; c++) {
                ctrlOnly.append((char) c);
            }
        }
        String[] cases = {
                ctrlOnly.toString(),
                "prefix_clean_ascii_0123456789_" + ctrlOnly + "_suffix",
                // All simple escapes + 2-byte UTF-8 + 3-byte BMP boundaries + surrogate pairs + unpaired surrogates
                "\"\\\b\f\n\r\t"
                        + "\u007f\u0080\u00e9\u07ff"
                        + "\u0800\u4e2d\u20ac\ud7ff\ue000\uffff"
                        + "\uD800\uDC00\uD83D\uDE00\uDBFF\uDFFF"
                        + "\uD800x\uDBFF\uDC00\uDFFF"
                        + "\uD800", // trailing unpaired high surrogate at exact end
                // Multi-window (>8192 chars) with mixed clean runs, controls, UTF-8, and surrogates
                ("clean_run_0123456789\"\\\n\u0001\u00e9\u4e2d\uD83D\uDE80").repeat(400)
        };
        for (String s : cases) {
            ByteOutput out = new ByteOutput(16);
            out.writeJsonString(s);
            String viaBytes = new String(out.toByteArray(), StandardCharsets.UTF_8);
            // Unpaired surrogates encode as '?' in UTF-8 bytes; check byte output matches ByteOutput's UTF-8 contract
            String expectedUtf8 = new String(JqString.of(s).toJsonString().getBytes(StandardCharsets.UTF_8),
                    StandardCharsets.UTF_8);
            assertEquals(expectedUtf8, viaBytes, "writeJsonString mismatch len=" + s.length());
            if (!s.contains("\uD800x") && !s.endsWith("\uD800")) {
                assertEquals(s, JqValues.parseStrict(out.toByteArray()).stringValue(),
                        "round-trip mismatch len=" + s.length());
            }
        }
    }

    @Test
    void unescapeJsonBytesSwarAndCharsBoundaries() {
        // Prime SCAN_SCRATCH so tryUnescapeJsonBytes / unescapeJsonBytesLoop is active
        String primer = "p".repeat(512) + "\\n";
        JqString.unescapeJson(primer, 0, primer.length(), false);
        JqString.unescapeJson(primer, 0, primer.length(), false);

        // Cover SWAR backslash/MSB detection at every lane 0..7 plus tricky ASCII bytes
        // ('#' = 0x23 where 0x23^0x5C = 0x7F, '[' = 0x5B, ']' = 0x5D, 0x00, 0x7F)
        StringBuilder trickyAscii = new StringBuilder();
        for (int b = 0x20; b <= 0x7F; b++) {
            if (b != '"' && b != '\\') trickyAscii.append((char) b);
        }
        String base300 = trickyAscii.toString().repeat(4); // > 256 bytes

        for (int lane = 0; lane < 8; lane++) {
            String pad = "a".repeat(lane);
            String[] rawInputs = {
                    base300 + pad + "\\n" + "b".repeat(40) + "\\t\\\"\\\\\\/\\b\\f\\r" + pad,
                    base300 + pad + "é中😀".repeat(20) + "\\u0041\\u00e9\\u4e2d\\uD83D\\uDE00" + pad,
                    "中".repeat(120) + pad + "\\n" + "é".repeat(50) + "\\uD800" + "z".repeat(40),
                    "\\n\\t\\\"\\\\".repeat(40) + pad + "tail_clean_0123456789",
                    // Exact 0..7 clean bytes before backslash and before UTF-8 + trailing 0..7 bytes at end
                    "x".repeat(256 + lane) + "\\n" + "y".repeat(lane),
                    "x".repeat(256 + lane) + "\u0080\u07FF\u0800\uD7FF\uE000\uFFFF\uD800\uDC00\uDBFF\uDFFF"
                            + "\\n\\r\\t\\\"\\\\\\/\\b\\f" + "z".repeat(lane),
                    // Trailing escape / trailing UTF-8 at exact end (0 trailing ASCII bytes)
                    "x".repeat(260 + lane) + "\\n\\t",
                    "x".repeat(260 + lane) + "\\uD83D\\uDE00",
                    "x".repeat(260 + lane) + "é中😀",
                    // Consecutive escapes followed immediately by UTF-8 and vice-versa
                    ("a".repeat(lane) + "\\\"\\\\\\/\\b\\f\\n\\r\\t\\u0041é中😀").repeat(20) + "q".repeat(lane)
            };
            for (String raw : rawInputs) {
                byte[] utf8 = raw.getBytes(StandardCharsets.UTF_8);
                // Embed inside a padded buffer with sentinel bytes before start and after end
                byte[] padded = new byte[utf8.length + 10];
                java.util.Arrays.fill(padded, (byte) 0xFF);
                padded[4] = '\\';
                System.arraycopy(utf8, 0, padded, 5, utf8.length);
                padded[5 + utf8.length] = '\\';
                for (boolean loneReplace : new boolean[] {false, true}) {
                    String expected = JqString.unescapeJson(raw, 0, raw.length(), loneReplace);
                    String actual = JqString.deferredBytes(utf8, 0, utf8.length, true, loneReplace).stringValue();
                    assertEquals(expected, actual, "lane=" + lane + " loneReplace=" + loneReplace);
                    String actualSlice = JqString.deferredBytes(padded, 5, 5 + utf8.length, true, loneReplace)
                            .stringValue();
                    assertEquals(expected, actualSlice, "slice lane=" + lane + " loneReplace=" + loneReplace);
                }
            }
        }

        // Invalid UTF-8 sequences and malformed/unknown escapes must fall back cleanly
        // and produce exact parity with new String(bytes, UTF_8) + unescapeJson(...)
        byte[] prefix = ("a".repeat(270) + "\\n").getBytes(StandardCharsets.UTF_8);
        byte[][] invalidTails = {
                {(byte) 0x80},                                      // stray continuation
                {(byte) 0xC0, (byte) 0x80},                         // overlong 2-byte
                {(byte) 0xC1, (byte) 0xBF},                         // overlong 2-byte
                {(byte) 0xC2},                                      // truncated 2-byte at EOF
                {(byte) 0xC2, 0x7F},                                // bad 2-byte continuation
                {(byte) 0xE0, (byte) 0x9F, (byte) 0xBF},            // overlong 3-byte
                {(byte) 0xED, (byte) 0xA0, (byte) 0x80},            // UTF-8 surrogate D800
                {(byte) 0xED, (byte) 0xBF, (byte) 0xBF},            // UTF-8 surrogate DFFF
                {(byte) 0xE2},                                      // truncated 3-byte (1 of 3)
                {(byte) 0xE2, (byte) 0x82},                         // truncated 3-byte (2 of 3)
                {(byte) 0xE2, 0x20, (byte) 0x80},                   // bad 3-byte cont 1
                {(byte) 0xE2, (byte) 0x82, 0x20},                   // bad 3-byte cont 2
                {(byte) 0xF0, (byte) 0x8F, (byte) 0xBF, (byte) 0xBF}, // overlong 4-byte
                {(byte) 0xF4, (byte) 0x90, (byte) 0x80, (byte) 0x80}, // above U+10FFFF
                {(byte) 0xF5, (byte) 0x80, (byte) 0x80, (byte) 0x80}, // lead > F4
                {(byte) 0xFF},                                      // 0xFF
                {(byte) 0xF0},                                      // truncated 4-byte (1 of 4)
                {(byte) 0xF0, (byte) 0x90},                         // truncated 4-byte (2 of 4)
                {(byte) 0xF0, (byte) 0x90, (byte) 0x80},            // truncated 4-byte (3 of 4)
                {(byte) 0xF0, (byte) 0x90, (byte) 0x80, 0x20},      // bad 4-byte cont 3
                {'\\'},                                             // trailing lone backslash
                {'\\', 'x'}                                         // unknown escape
        };
        for (int t = 0; t < invalidTails.length; t++) {
            byte[] tail = invalidTails[t];
            byte[] combined = new byte[prefix.length + tail.length];
            System.arraycopy(prefix, 0, combined, 0, prefix.length);
            System.arraycopy(tail, 0, combined, prefix.length, tail.length);
            String raw = new String(combined, StandardCharsets.UTF_8);
            String expected = JqString.unescapeJson(raw, 0, raw.length(), false);
            String actual = JqString.deferredBytes(combined, 0, combined.length, true, false).stringValue();
            assertEquals(expected, actual, "invalid tail #" + t);
        }
    }

    @Test
    void internKeyMissProbesAsciiAndNonAsciiLengths() {
        // Exercise short (<8), 8..16, 17..24 (ISO_8859_1 ASCII fast path vs UTF-8), 25..48, and >256 keys
        String[] keys = {
                "a", "k5_01", "len7_ab",
                "len8_abc", "len12_abcdef", "len16_0123456789",
                "len17_0123456789a", "len24_0123456789abcdefgh",
                "len25_0123456789abcdefghi", "len40_0123456789abcdefghijklmnopqrstuvwxyz",
                "café", "utf8_8b_é", "utf8_18b_0123456_é", "utf8_30b_日本語_0123456789_end",
                "oversized_key_" + "x".repeat(260)
        };
        for (String key : keys) {
            byte[] utf8 = key.getBytes(StandardCharsets.UTF_8);
            String first = JqValues.internFieldName(utf8, 0, utf8.length);
            String second = JqValues.internFieldName(utf8, 0, utf8.length);
            assertEquals(key, first, "first intern value for " + key);
            if (utf8.length <= 256) {
                assertSame(first, second, "repeated intern must return same instance for " + key);
                String viaObj = new String(JqValues.serializeToBytes(
                        JqObject.ofArrays(new String[]{first}, new JqValue[]{JqNumber.of(1)}, 1)),
                        StandardCharsets.UTF_8);
                assertEquals("{\"" + key + "\":1}", viaObj, "serialized key for " + key);
            } else {
                assertEquals(key, second);
            }
        }
    }

    @Test
    void scalarFourWayExemptCacheRejectAndKeepLastAndDeepGrowth() {
        // Exercise TapeParser.Builder.parseObjectTrackDup 4-way per-depth exempt cache:
        // 4 alternating schemas + 5th eviction, divergence into duplicate suffix,
        // nested child duplicate, wide (>32 keys), and depth >= 8 lazy 32 -> 128 growth.
        ParseOptions reject = ParseOptions.defaults();
        ParseOptions keepLast = ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);

        StringBuilder alt = new StringBuilder("[");
        for (int r = 0; r < 3; r++) {
            alt.append("{\"m\":1,\"a0\":1,\"a1\":2,\"a2\":3,\"a3\":4},");
            alt.append("{\"m\":2,\"a0\":1,\"a1\":2,\"a2\":3,\"a3\":4,\"a4\":5},");
            alt.append("{\"m\":3,\"b0\":1,\"b1\":2,\"b2\":3},");
            alt.append("{\"m\":4,\"c0\":1,\"c1\":2,\"c2\":3,\"c3\":4},");
            alt.append("{\"m\":5,\"d0\":1,\"d1\":2,\"d2\":3,\"d3\":4}");
            if (r < 2) alt.append(',');
        }
        alt.append(']');
        byte[] altBytes = alt.toString().getBytes(StandardCharsets.UTF_8);
        assertEquals(JqValues.parseStrict(altBytes, reject),
                JqValues.parseDocumentStrict(altBytes, reject).toJqValue());
        assertEquals(JqValues.parseStrict(altBytes, keepLast),
                JqValues.parseDocumentStrict(altBytes, keepLast).toJqValue());

        // Divergence after matching prefix into duplicate key in suffix
        String dupSuffix = "["
                + "{\"m\":1,\"a0\":1,\"a1\":2,\"a2\":3,\"a3\":4},"
                + "{\"m\":2,\"a0\":1,\"a1\":2,\"a2\":3,\"a3\":4},"
                + "{\"m\":3,\"a0\":1,\"a1\":2,\"DIFF\":9,\"a0\":99}"
                + "]";
        byte[] dupSuffixBytes = dupSuffix.getBytes(StandardCharsets.UTF_8);
        assertThrows(JsonParseException.class, () -> JqValues.parseDocumentStrict(dupSuffixBytes, reject));
        JqValue klVal = JqValues.parseDocumentStrict(dupSuffixBytes, keepLast).toJqValue();
        assertEquals(JqValues.parseStrict(dupSuffixBytes, keepLast), klVal);
        assertEquals(99, ((JqObject) ((JqArray) klVal).get(2)).get("a0").intValue());

        // Duplicate inside child of exempt-matched parent
        String childDup = "["
                + "{\"k0\":1,\"child\":{\"x\":1,\"y\":2},\"k2\":3},"
                + "{\"k0\":1,\"child\":{\"x\":1,\"x\":2},\"k2\":3}"
                + "]";
        byte[] childDupBytes = childDup.getBytes(StandardCharsets.UTF_8);
        assertThrows(JsonParseException.class, () -> JqValues.parseDocumentStrict(childDupBytes, reject));
        assertEquals(JqValues.parseStrict(childDupBytes, keepLast),
                JqValues.parseDocumentStrict(childDupBytes, keepLast).toJqValue());

        // Wide (> 32 keys) with clean + escaped duplicate under REJECT and KEEP_LAST
        StringBuilder wide = new StringBuilder("{");
        for (int k = 0; k < 48; k++) {
            if (k > 0) wide.append(',');
            wide.append("\"key_").append(k).append("\":").append(k);
        }
        String wideBase = wide + "}";
        byte[] wideOk = ("[" + wideBase + "," + wideBase + "]").getBytes(StandardCharsets.UTF_8);
        assertEquals(JqValues.parseStrict(wideOk, reject),
                JqValues.parseDocumentStrict(wideOk, reject).toJqValue());

        byte[] wideDup = (wide + ",\"key_\\u0035\":555}").getBytes(StandardCharsets.UTF_8);
        assertThrows(JsonParseException.class, () -> JqValues.parseDocumentStrict(wideDup, reject));
        assertEquals(JqValues.parseStrict(wideDup, keepLast),
                JqValues.parseDocumentStrict(wideDup, keepLast).toJqValue());

        // Deep nesting (depth 12 >= 8) to exercise lazy 32 -> 128 exempt array growth
        StringBuilder deep = new StringBuilder();
        for (int d = 0; d < 12; d++) deep.append("{\"p").append(d).append("\":");
        deep.append("[{\"a\":1,\"b\":2,\"c\":3},{\"a\":4,\"b\":5,\"c\":6}]");
        for (int d = 0; d < 12; d++) deep.append(",\"q").append(d).append("\":1,\"r").append(d).append("\":2}");
        byte[] deepOk = ("[" + deep + "," + deep + "]").getBytes(StandardCharsets.UTF_8);
        assertEquals(JqValues.parseStrict(deepOk, reject),
                JqValues.parseDocumentStrict(deepOk, reject).toJqValue());
        byte[] deepDup = ("[" + deep + "," + deep.toString().replace("\"c\":6", "\"a\":6") + "]")
                .getBytes(StandardCharsets.UTF_8);
        assertThrows(JsonParseException.class, () -> JqValues.parseDocumentStrict(deepDup, reject));
        assertEquals(JqValues.parseStrict(deepDup, keepLast),
                JqValues.parseDocumentStrict(deepDup, keepLast).toJqValue());
    }
}
