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
}
