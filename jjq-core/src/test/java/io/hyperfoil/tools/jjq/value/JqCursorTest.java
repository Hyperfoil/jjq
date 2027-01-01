package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Differential contract tests for the strict token cursor (issue #172).
 *
 * <p>The cursor shares the strict grammar with {@link JqValues#parseStrict(byte[])}
 * but decodes flat objects into plain JDK values without building a
 * {@code JqValue} tree. Any deviation from the canonical happy path reports
 * an explicit fallback outcome, and the existing path then reproduces today's
 * exact behavior — so a fallback is always legal, while a completion must
 * agree with the {@code parseStrict} oracle on success and decoded values.
 */
class JqCursorTest {

    /** Field kinds the test driver (mimicking #173 generated code) decodes. */
    enum Kind { STRING, INT, LONG, BOOLEAN, DOUBLE }

    /** Decoded outcome: complete with values, or an explicit fallback. */
    record DecodeResult(boolean complete, Map<String, Object> values) {
        static DecodeResult fallback() {
            return new DecodeResult(false, Map.of());
        }
    }

    static byte[][] wires(String... names) {
        byte[][] out = new byte[names.length][];
        for (int i = 0; i < names.length; i++) {
            out[i] = names[i].getBytes(StandardCharsets.UTF_8);
        }
        return out;
    }

    /**
     * Drive the cursor exactly as #173 generated code will: known-field
     * dispatch, presence bits with fallback on repeats, canonical scalar
     * reads, fallback on anything else.
     */
    static DecodeResult decode(byte[] doc, String[] names, Kind[] kinds) {
        return decode(doc, names, kinds, ParseOptions.defaults());
    }

    static DecodeResult decode(byte[] doc, String[] names, Kind[] kinds, ParseOptions options) {
        JqValues.JqCursor cursor = JqValues.strictCursor(doc, options);
        if (!cursor.beginDocument()) return DecodeResult.fallback();
        if (!cursor.beginObject()) return DecodeResult.fallback();
        byte[][] known = wires(names);
        Map<String, Object> out = new LinkedHashMap<>();
        long present = 0;
        while (cursor.nextField()) {
            int idx = cursor.fieldIndex(known);
            if (idx < 0) return DecodeResult.fallback();
            if ((present & (1L << idx)) != 0) return DecodeResult.fallback();
            present |= 1L << idx;
            if (!cursor.expectColon()) return DecodeResult.fallback();
            var peek = cursor.peekValue();
            if (peek == JqValues.JqCursor.ValueKind.NULL) {
                if (!cursor.readNull()) return DecodeResult.fallback();
                continue;
            }
            switch (kinds[idx]) {
                case STRING -> {
                    if (peek != JqValues.JqCursor.ValueKind.STRING) return DecodeResult.fallback();
                    String s = cursor.readString();
                    if (s == null) return DecodeResult.fallback();
                    out.put(names[idx], s);
                }
                case LONG -> {
                    if (peek != JqValues.JqCursor.ValueKind.NUMBER) return DecodeResult.fallback();
                    if (!cursor.readLong()) return DecodeResult.fallback();
                    out.put(names[idx], cursor.longValue());
                }
                case INT -> {
                    if (peek != JqValues.JqCursor.ValueKind.NUMBER) return DecodeResult.fallback();
                    if (!cursor.readInt()) return DecodeResult.fallback();
                    out.put(names[idx], cursor.intValue());
                }
                case BOOLEAN -> {
                    if (peek != JqValues.JqCursor.ValueKind.TRUE
                            && peek != JqValues.JqCursor.ValueKind.FALSE) {
                        return DecodeResult.fallback();
                    }
                    if (!cursor.readBoolean()) return DecodeResult.fallback();
                    out.put(names[idx], cursor.booleanValue());
                }
                case DOUBLE -> {
                    if (peek != JqValues.JqCursor.ValueKind.NUMBER) return DecodeResult.fallback();
                    if (!cursor.readDouble()) return DecodeResult.fallback();
                    out.put(names[idx], cursor.doubleValue());
                }
            }
        }
        if (!cursor.endInput()) return DecodeResult.fallback();
        return new DecodeResult(true, out);
    }

    /** Same driver through the hashed dispatch: outcomes must match exactly. */
    static DecodeResult decodeHashed(byte[] doc, String[] names, Kind[] kinds) {
        return decodeHashed(doc, names, kinds, ParseOptions.defaults());
    }

    static DecodeResult decodeHashed(byte[] doc, String[] names, Kind[] kinds, ParseOptions options) {
        return decodeDispatch(doc, names, kinds, options, false);
    }

    /** Same driver through the wide-reader slot-table dispatch. */
    static DecodeResult decodeTable(byte[] doc, String[] names, Kind[] kinds) {
        return decodeTable(doc, names, kinds, ParseOptions.defaults());
    }

    static DecodeResult decodeTable(byte[] doc, String[] names, Kind[] kinds, ParseOptions options) {
        return decodeDispatch(doc, names, kinds, options, true);
    }

    /** One shared dispatch body: the linear and table paths differ only in lookup. */
    static DecodeResult decodeDispatch(byte[] doc, String[] names, Kind[] kinds,
            ParseOptions options, boolean table) {
        JqValues.JqCursor cursor = JqValues.strictCursor(doc, options);
        if (!cursor.beginDocument()) return DecodeResult.fallback();
        if (!cursor.beginObject()) return DecodeResult.fallback();
        byte[][] known = wires(names);
        int[] hashes = new int[names.length];
        for (int i = 0; i < names.length; i++) {
            hashes[i] = JqValues.hashFieldName(known[i], 0, known[i].length);
        }
        int[] slots = table ? JqValues.buildKeySlots(known, hashes) : null;
        Map<String, Object> out = new LinkedHashMap<>();
        long present = 0;
        while (cursor.nextField()) {
            int idx = table
                    ? cursor.fieldIndexTable(known, hashes, slots)
                    : cursor.fieldIndexHashed(known, hashes);
            if (idx < 0) return DecodeResult.fallback();
            if ((present & (1L << idx)) != 0) return DecodeResult.fallback();
            present |= 1L << idx;
            if (!cursor.expectColon()) return DecodeResult.fallback();
            var peek = cursor.peekValue();
            if (peek == JqValues.JqCursor.ValueKind.NULL) {
                if (!cursor.readNull()) return DecodeResult.fallback();
                continue;
            }
            switch (kinds[idx]) {
                case STRING -> {
                    if (peek != JqValues.JqCursor.ValueKind.STRING) return DecodeResult.fallback();
                    String s = cursor.readString();
                    if (s == null) return DecodeResult.fallback();
                    out.put(names[idx], s);
                }
                case LONG -> {
                    if (peek != JqValues.JqCursor.ValueKind.NUMBER) return DecodeResult.fallback();
                    if (!cursor.readLong()) return DecodeResult.fallback();
                    out.put(names[idx], cursor.longValue());
                }
                case INT -> {
                    if (peek != JqValues.JqCursor.ValueKind.NUMBER) return DecodeResult.fallback();
                    if (!cursor.readInt()) return DecodeResult.fallback();
                    out.put(names[idx], cursor.intValue());
                }
                case BOOLEAN -> {
                    if (peek != JqValues.JqCursor.ValueKind.TRUE
                            && peek != JqValues.JqCursor.ValueKind.FALSE) {
                        return DecodeResult.fallback();
                    }
                    if (!cursor.readBoolean()) return DecodeResult.fallback();
                    out.put(names[idx], cursor.booleanValue());
                }
                case DOUBLE -> {
                    if (peek != JqValues.JqCursor.ValueKind.NUMBER) return DecodeResult.fallback();
                    if (!cursor.readDouble()) return DecodeResult.fallback();
                    out.put(names[idx], cursor.doubleValue());
                }
            }
        }
        if (!cursor.endInput()) return DecodeResult.fallback();
        return new DecodeResult(true, out);
    }

    @Test
    void hashedDispatchMatchesLinearDispatch() {
        String[] names = {"name", "age", "score", "active", "a\"b", "caf\u00e9", "",
                "averyveryverylongfieldname0123456789abcdef"};
        Kind[] kinds = {Kind.STRING, Kind.INT, Kind.LONG, Kind.BOOLEAN,
                Kind.STRING, Kind.STRING, Kind.STRING, Kind.STRING};
        String[] docs = {
            "{\"name\":\"Ann\",\"age\":30,\"score\":100,\"active\":true}",
            "{\"active\":false,\"score\":1,\"age\":2,\"name\":\"x\"}",
            "{\"name\":null,\"age\":null,\"score\":null,\"active\":null}",
            "{\"zzz\":1}",
            "{\"name\":\"a\\\"b\"}",
            "{\"a\\\"b\":\"v\"}",
            "{\"caf\u00e9\":\"v\"}",
            "{\"caf\u00e9\":\"\\u00e9\"}",
            "{\"\":1,\"name\":\"x\"}",
            "{\"averyveryverylongfieldname0123456789abcdef\":\"v\"}",
            "{\"name\":\"a\",\"name\":\"b\"}",
            "{\"name\":\"x\",\"age\":1} trailing",
            "{\"name\":",
            "{}",
        };
        for (String doc : docs) {
            byte[] bytes = doc.getBytes(StandardCharsets.UTF_8);
            assertEquals(decode(bytes, names, kinds), decodeHashed(bytes, names, kinds), doc);
            assertEquals(decode(bytes, names, kinds), decodeTable(bytes, names, kinds), doc);
        }
    }

    @Test
    void tableDispatchMatchesLinearDispatchOnWideKeySets() {
        // The slot table targets wide readers (the processor emits it past
        // KEY_TABLE_ABOVE_KEYS); a 24-key set with reordered documents,
        // unknown keys, duplicates and prefix names pins the table's
        // agreement with the linear scan where it actually runs.
        String[] names = new String[24];
        Kind[] kinds = new Kind[24];
        for (int i = 0; i < 24; i++) {
            names[i] = "field_" + (char) ('a' + i / 8) + (i % 8);
            kinds[i] = (i % 3 == 0) ? Kind.INT : Kind.STRING;
        }
        StringBuilder ordered = new StringBuilder("{");
        StringBuilder reversed = new StringBuilder("{");
        for (int i = 0; i < 24; i++) {
            if (i > 0) {
                ordered.append(',');
                reversed.append(',');
            }
            String value = kinds[i] == Kind.INT ? Integer.toString(i) : "\"v" + i + "\"";
            ordered.append("\"").append(names[i]).append("\":").append(value);
            reversed.append("\"").append(names[23 - i]).append("\":")
                    .append(kinds[23 - i] == Kind.INT ? Integer.toString(23 - i) : "\"v" + (23 - i) + "\"");
        }
        ordered.append('}');
        reversed.append('}');
        // A second scrambled order (even fields then odd fields reversed).
        StringBuilder scrambled = new StringBuilder("{");
        for (int k = 0; k < 24; k++) {
            int i = (k % 2 == 0) ? (k / 2) : (23 - k / 2);
            if (k > 0) scrambled.append(',');
            String value = kinds[i] == Kind.INT ? Integer.toString(i) : "\"v" + i + "\"";
            scrambled.append("\"").append(names[i]).append("\":").append(value);
        }
        scrambled.append('}');
        for (String doc : new String[] {ordered.toString(), reversed.toString(),
                scrambled.toString(),
                "{\"field_a0\":0,\"unknown_key\":\"x\"}",
                "{\"field_a0\":0,\"field_a0\":1}",
                "{\"field_a\":\"v\"}",
                "{\"field_a0\":0,\"field_a00\":1}",
                "{}"}) {
            byte[] bytes = doc.getBytes(StandardCharsets.UTF_8);
            assertEquals(decode(bytes, names, kinds), decodeTable(bytes, names, kinds), doc);
            assertEquals(decodeHashed(bytes, names, kinds), decodeTable(bytes, names, kinds), doc);
        }
    }

    @Test
    void buildKeySlotsResolvesEveryKeyAndRejectsUnknowns() {
        // Direct table probe: every present key resolves through its slot,
        // unknown and prefix keys report empty slots, and slot capacity
        // keeps an empty slot (load factor bound) for termination.
        String[] names = {"alpha", "beta", "gamma", "delta", "epsilon", "zeta", "eta",
                "theta", "iota", "kappa", "lambda", "mu", "nu", "xi"};
        byte[][] known = wires(names);
        int[] hashes = new int[names.length];
        for (int i = 0; i < names.length; i++) {
            hashes[i] = JqValues.hashFieldName(known[i], 0, known[i].length);
        }
        int[] slots = JqValues.buildKeySlots(known, hashes);
        assertTrue(Integer.bitCount(slots.length) == 1, "power-of-two capacity");
        assertTrue(slots.length >= names.length * 2, "load factor bound");
        boolean[] seen = new boolean[names.length];
        int filled = 0;
        for (int slot : slots) {
            if (slot == 0) continue;
            filled++;
            assertFalse(seen[slot - 1], "each key occupies exactly one slot");
            seen[slot - 1] = true;
        }
        assertEquals(names.length, filled);
        for (boolean b : seen) assertTrue(b, "every key present in the table");
    }

    /** Oracle outcome of the canonical path. */
    record Oracle(boolean ok, JqValue value, String error) {}

    static Oracle oracle(byte[] doc, ParseOptions options) {
        try {
            return new Oracle(true, JqValues.parseStrict(doc, options), null);
        } catch (IllegalArgumentException e) {
            return new Oracle(false, null, e.getMessage());
        } catch (RuntimeException e) {
            fail("parseStrict escaped the error contract with " + e.getClass().getName(), e);
            throw new AssertionError(e);
        }
    }

    static byte[] bytes(String doc) {
        return doc.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Core differential property: a completion must agree with the oracle,
     * and the cursor must never escape the {@code IllegalArgumentException}
     * error contract. Fallback is always legal (the existing path reproduces
     * today's behavior exactly).
     */
    static DecodeResult assertDifferential(byte[] doc, String[] names, Kind[] kinds,
                                           ParseOptions options) {
        Oracle o = oracle(doc, options);
        DecodeResult r;
        String thrown = null;
        try {
            r = decode(doc, names, kinds, options);
        } catch (IllegalArgumentException e) {
            thrown = e.getMessage();
            r = null;
        } catch (RuntimeException e) {
            fail("cursor escaped the error contract with " + e.getClass().getName()
                    + " for input " + printable(doc), e);
            throw new AssertionError(e);
        }
        if (thrown != null) {
            assertFalse(o.ok, "cursor threw but parseStrict succeeded for " + printable(doc));
            assertEquals(o.error, thrown, "cursor/parseStrict error mismatch for " + printable(doc));
            return DecodeResult.fallback();
        }
        assertNotNull(r);
        if (r.complete()) {
            assertTrue(o.ok, "cursor completed but parseStrict threw <" + o.error + "> for "
                    + printable(doc));
            assertDecodedEquals(o.value(), names, kinds, r.values(), doc);
        }
        // The wide-reader slot-table dispatch must agree with the linear
        // path on every differential input (completions and fallbacks).
        DecodeResult table = decodeTable(doc, names, kinds, options);
        assertEquals(r, table, "table dispatch diverged for " + printable(doc));
        return r;
    }

    static void assertDecodedEquals(JqValue root, String[] names, Kind[] kinds,
                                    Map<String, Object> decoded, byte[] doc) {
        assertInstanceOf(JqObject.class, root, "oracle root for " + printable(doc));
        JqObject obj = (JqObject) root;
        for (int i = 0; i < names.length; i++) {
            var hit = obj.tryGet(names[i]);
            Object expected;
            if (hit.isEmpty() || hit.get() instanceof JqNull) {
                expected = null;
            } else {
                JqValue v = hit.get();
                expected = switch (kinds[i]) {
                    case STRING -> ((JqString) v).stringValue();
                    case LONG -> v.longValue();
                    case INT -> (int) v.longValue();
                    case BOOLEAN -> v.booleanValue();
                    case DOUBLE -> v.doubleValue();
                };
            }
            Object actual = decoded.get(names[i]);
            // Absent fields stay at their mapping default (null here); explicit
            // JSON null decodes the same way, matching required-presence rules.
            assertEquals(expected, actual, "field '" + names[i] + "' for " + printable(doc));
        }
    }

    static String printable(byte[] doc) {
        StringBuilder sb = new StringBuilder();
        for (byte b : doc) {
            int u = b & 0xFF;
            if (u >= 0x20 && u < 0x7F) sb.append((char) u);
            else sb.append(String.format("\\x%02x", u));
        }
        return sb.toString();
    }

    static void assertCompletes(String doc, String[] names, Kind[] kinds) {
        DecodeResult r = assertDifferential(bytes(doc), names, kinds, ParseOptions.defaults());
        assertTrue(r.complete(), "expected completion for " + doc);
    }

    static void assertFallsBack(byte[] doc, String[] names, Kind[] kinds) {
        assertFallsBack(doc, names, kinds, ParseOptions.defaults());
    }

    static void assertFallsBack(byte[] doc, String[] names, Kind[] kinds, ParseOptions options) {
        DecodeResult r = assertDifferential(doc, names, kinds, options);
        assertFalse(r.complete(), "expected fallback for " + printable(doc));
    }

    static final String[] NAMES = {"name", "age", "score", "active"};
    static final Kind[] KINDS = {Kind.STRING, Kind.INT, Kind.LONG, Kind.BOOLEAN};

    @Test
    void canonicalFlatObjectsComplete() {
        assertCompletes("{\"name\":\"ann\",\"age\":30,\"score\":100,\"active\":true}",
                NAMES, KINDS);
        assertCompletes("{\"active\":false,\"score\":-5,\"age\":0,\"name\":\"\"}",
                NAMES, KINDS);
        assertCompletes("{\n  \"name\" : \"a b\" ,\n  \"age\" : 1 ,\n  \"score\" : 2 ,\n  \"active\" : true\n}",
                NAMES, KINDS);
        assertCompletes("{}", NAMES, KINDS);
        assertCompletes("{\"name\":\"x\"}", NAMES, KINDS);
        assertCompletes("  {\"name\":\"x\"}  ", NAMES, KINDS);
    }

    @Test
    void canonicalDoublesComplete() {
        String[] names = {"name", "score"};
        Kind[] kinds = {Kind.STRING, Kind.DOUBLE};
        assertCompletes("{\"name\":\"a\",\"score\":1.5}", names, kinds);
        assertCompletes("{\"name\":\"a\",\"score\":-0.5}", names, kinds);
        assertCompletes("{\"name\":\"a\",\"score\":-0.0}", names, kinds);
        assertCompletes("{\"name\":\"a\",\"score\":-0}", names, kinds);
        assertCompletes("{\"name\":\"a\",\"score\":0}", names, kinds);
        // Integer-lexed tokens bind to double exactly like the tree path.
        assertCompletes("{\"name\":\"a\",\"score\":30}", names, kinds);
        // 19-digit integers and high-precision/scientific literals complete directly (#355).
        assertCompletes("{\"name\":\"a\",\"score\":9223372036854775807}", names, kinds);
        assertCompletes("{\"name\":\"a\",\"score\":-9223372036854775808}", names, kinds);
        // Exponent forms, including exp-without-dot and both signs.
        assertCompletes("{\"name\":\"a\",\"score\":1e2}", names, kinds);
        assertCompletes("{\"name\":\"a\",\"score\":1.5e-3}", names, kinds);
        assertCompletes("{\"name\":\"a\",\"score\":1.5E+3}", names, kinds);
        assertCompletes("{\"name\":\"a\",\"score\":2.5e18}", names, kinds);
        assertCompletes("{\"name\":\"a\",\"score\":1e-18}", names, kinds);
        assertCompletes("{\"name\":\"a\",\"score\":1e19}", names, kinds);
        assertCompletes("{\"name\":\"a\",\"score\":1e-19}", names, kinds);
        assertCompletes("{\"name\":\"a\",\"score\":1.5e-25}", names, kinds);
        assertCompletes("{\"name\":\"a\",\"score\":6.02214076e23}", names, kinds);
        assertCompletes("{\"name\":\"a\",\"score\":0.0}", names, kinds);
        assertCompletes("{\"name\":\"a\",\"score\":0.5}", names, kinds);
        // 15-17 total digits: both Clinger fast path and rust-lexical Moderate Path.
        assertCompletes("{\"name\":\"a\",\"score\":123.456789012345}", names, kinds);
        assertCompletes("{\"name\":\"a\",\"score\":1.23456789012345e6}", names, kinds);
        assertCompletes("{\"name\":\"a\",\"score\":1.234567890123456}", names, kinds);
        assertCompletes("{\"name\":\"a\",\"score\":3.141592653589793}", names, kinds);
        assertCompletes("{\"name\":\"a\",\"score\":0.12345678901234567}", names, kinds);
        assertCompletes("{\"name\":\"a\",\"score\":1234567890123456789}", names, kinds);
    }

    @Test
    void nonCanonicalOrExoticDoublesFallBack() {
        String[] names = {"name", "score"};
        Kind[] kinds = {Kind.STRING, Kind.DOUBLE};
        // Scale exceeding default ParseOptions.maxNumberScale (10000) falls back.
        assertFallsBack(bytes("{\"name\":\"a\",\"score\":1e1234567890}"), names, kinds);
        assertFallsBack(bytes("{\"name\":\"a\",\"score\":1e+}"), names, kinds);
        // Non-canonical grammar: the tree path reports the strict error.
        assertFallsBack(bytes("{\"name\":\"a\",\"score\":01.5}"), names, kinds);
        assertFallsBack(bytes("{\"name\":\"a\",\"score\":1.}"), names, kinds);
        assertFallsBack(bytes("{\"name\":\"a\",\"score\":.5}"), names, kinds);
        assertFallsBack(bytes("{\"name\":\"a\",\"score\":-}"), names, kinds);
        assertFallsBack(bytes("{\"name\":\"a\",\"score\":1e}"), names, kinds);
        // Strings and booleans for double fields: lenient coercions and
        // mismatches live on the fallback path.
        assertFallsBack(bytes("{\"name\":\"a\",\"score\":\"1.5\"}"), names, kinds);
        assertFallsBack(bytes("{\"name\":\"a\",\"score\":true}"), names, kinds);
    }

    @Test
    void exponentLeadingZerosCompleteWithSignificantValue() {
        // Issue #216 through the reader: leading-zero exponents now count
        // significant digits only, so "1e0000000001" completes in the fast
        // path with the significant value instead of falling back.
        String[] names = {"name", "score"};
        Kind[] kinds = {Kind.STRING, Kind.DOUBLE};
        DecodeResult r = assertDifferential(bytes("{\"name\":\"a\",\"score\":1e0000000001}"),
                names, kinds, ParseOptions.defaults());
        assertTrue(r.complete(), "expected completion for the leading-zero exponent");
        assertEquals(10.0, (double) r.values().get("score"));
        DecodeResult negative = assertDifferential(bytes("{\"name\":\"a\",\"score\":1e-0000000001}"),
                names, kinds, ParseOptions.defaults());
        assertTrue(negative.complete());
        assertEquals(0.1, (double) negative.values().get("score"));
    }

    @Test
    void escapedAndUnicodeStringsComplete() {
        assertCompletes("{\"name\":\"a\\\"b\\\\c\\/d\\be\\ff\\ng\\rh\\ti\"}", NAMES, KINDS);
        assertCompletes("{\"name\":\"caf\\u00e9\"}", NAMES, KINDS);
        assertCompletes("{\"name\":\"\\uD83D\\uDE00\"}", NAMES, KINDS);
        assertCompletes("{\"name\":\"caf\u00e9\u4e2d\ud83d\ude00\"}", NAMES, KINDS);
        assertCompletes("{\"name\":\"\\u0000\"}", NAMES, KINDS);
    }

    @Test
    void integerBoundariesComplete() {
        assertCompletes("{\"age\":2147483647,\"score\":9223372036854775807}", NAMES, KINDS);
        assertCompletes("{\"age\":-2147483648,\"score\":-9223372036854775808}", NAMES, KINDS);
        assertCompletes("{\"age\":-0,\"score\":-0}", NAMES, KINDS);
    }

    @Test
    void prefixFieldNamesDiscriminateByLength() {
        String[] names = {"a", "ab"};
        Kind[] kinds = {Kind.INT, Kind.INT};
        DecodeResult r = assertDifferential(bytes("{\"ab\":1,\"a\":2}"), names, kinds,
                ParseOptions.defaults());
        assertTrue(r.complete());
        assertEquals(2, r.values().get("a"));
        assertEquals(1, r.values().get("ab"));
        assertFallsBack(bytes("{\"abc\":1}"), names, kinds);
    }

    @Test
    void nonAsciiFieldNamesComplete() {
        String[] names = {"caf\u00e9", "na\u00efve"};
        Kind[] kinds = {Kind.STRING, Kind.INT};
        DecodeResult r = assertDifferential(
                bytes("{\"caf\u00e9\":\"x\",\"na\u00efve\":3}"), names, kinds,
                ParseOptions.defaults());
        assertTrue(r.complete());
        assertEquals("x", r.values().get("caf\u00e9"));
        assertEquals(3, r.values().get("na\u00efve"));
    }

    @Test
    void nullsCountAsPresentWithDefaults() {
        DecodeResult r = assertDifferential(
                bytes("{\"name\":null,\"age\":null,\"score\":null,\"active\":null}"),
                NAMES, KINDS, ParseOptions.defaults());
        assertTrue(r.complete());
        assertTrue(r.values().isEmpty());
    }

    @Test
    void unsupportedShapesFallBackWithoutChangingOutcomes() {
        // Unknown keys, nesting, and coercible-but-uncached forms fall back;
        // the existing path then reproduces today's exact behavior.
        assertFallsBack(bytes("{\"name\":\"a\",\"unknown\":1}"), NAMES, KINDS);
        assertFallsBack(bytes("{\"name\":{\"nested\":1}}"), NAMES, KINDS);
        assertFallsBack(bytes("{\"name\":[1,2]}"), NAMES, KINDS);
        assertFallsBack(bytes("{\"age\":\"42\"}"), NAMES, KINDS);
        assertFallsBack(bytes("{\"name\":42}"), NAMES, KINDS);
        assertFallsBack(bytes("{\"active\":1}"), NAMES, KINDS);
        assertFallsBack(bytes("{\"age\":true}"), NAMES, KINDS);
        assertFallsBack(bytes("{\"age\":4.5}"), NAMES, KINDS);
        assertFallsBack(bytes("{\"age\":1e3}"), NAMES, KINDS);
        assertFallsBack(bytes("{\"age\":2147483648}"), NAMES, KINDS);
        assertFallsBack(bytes("{\"score\":9223372036854775808}"), NAMES, KINDS);
        assertFallsBack(bytes("{\"age\":007}"), NAMES, KINDS);
        assertFallsBack(bytes("{\"n\\u0061me\":\"a\"}"), NAMES, KINDS);
        assertFallsBack(bytes("[]"), NAMES, KINDS);
        assertFallsBack(bytes("\"just a string\""), NAMES, KINDS);
        assertFallsBack(bytes("42"), NAMES, KINDS);
        assertFallsBack(bytes("null"), NAMES, KINDS);
        assertFallsBack(bytes(""), NAMES, KINDS);
        assertFallsBack(bytes("   "), NAMES, KINDS);
    }

    @Test
    void duplicateKeysFallBackUnderBothPolicies() {
        byte[] doc = bytes("{\"name\":\"a\",\"name\":\"b\"}");
        assertFallsBack(doc, NAMES, KINDS);
        assertFallsBack(doc, NAMES, KINDS,
                ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST));
        // KEEP_LAST still reproduces through the fallback path.
        Oracle o = oracle(doc,
                ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST));
        assertTrue(o.ok);
        assertEquals("b", ((JqString) ((JqObject) o.value()).get("name")).stringValue());
    }

    @Test
    void everyTruncationFallsBackOrMatches() {
        String[] seeds = {
            "{\"name\":\"ann\",\"age\":30,\"score\":100,\"active\":true}",
            "{\"name\":\"a\\\"b\\u00e9\",\"age\":-12}",
            "  { \"name\" : \"x\" }  ",
        };
        for (String seed : seeds) {
            byte[] full = bytes(seed);
            for (int cut = 0; cut < full.length; cut++) {
                byte[] prefix = new byte[cut];
                System.arraycopy(full, 0, prefix, 0, cut);
                assertDifferential(prefix, NAMES, KINDS, ParseOptions.defaults());
            }
        }
    }

    @Test
    void malformedDocumentsNeverComplete() {
        String[] bad = {
            "{\"name\":\"unterminated}",
            "{\"name\":\"bad\\xescape\"}",
            "{\"name\":\"bad\\u12escape\"}",
            "{\"name\":\"bad\\u12GZ\"}",
            "{\"name\":\"lone\\uD800half\"}",
            "{\"name\":\"lone\\uDC00half\"}",
            "{\"name\":\"unpaired\\uD83D\"}",
            "{\"name\":tru}",
            "{\"name\":fals}",
            "{\"name\":nul}",
            "{\"name\":NaN}",
            "{\"name\":Infinity}",
            "{\"name\":-Infinity}",
            "{\"name\":'single'}",
            "{'name':\"x\"}",
            "{\"age\":01}",
            "{\"age\":-01}",
            "{\"age\":1.}",
            "{\"age\":.5}",
            "{\"age\":1e}",
            "{\"age\":1e+}",
            "{\"age\":+1}",
            "{\"age\":--1}",
            "{\"age\":-}",
            "{\"name\" \"a\"}",
            "{\"name\":}",
            "{\"name\":\"a\" \"b\":1}",
            "{\"name\":\"a\",}",
            "{,\"name\":\"a\"}",
            "{\"name\":\"a\"}",
            "{\"name\":\"a\"}trailing",
            "{\"name\":\"a\"} {}",
            "[{\"name\":\"a\"}]",
            "{\"name\":\"a\"",
            "{\"name\":",
            "{\"name\"",
            "{",
        };
        for (String doc : bad) {
            // The last entry is valid; the rest must never complete.
            if (doc.equals("{\"name\":\"a\"}")) {
                assertCompletes(doc, NAMES, KINDS);
            } else {
                assertFallsBack(bytes(doc), NAMES, KINDS);
            }
        }
    }

    @Test
    void invalidUtf8ThrowsIdentically() {
        byte[][] bad = {
            {(byte) 0x80},
            "{\"name\":\"a\u00e9\"}".getBytes(StandardCharsets.UTF_8),
            {(byte) '{', (byte) '"', (byte) 'a', (byte) '"', (byte) ':', (byte) '"',
             (byte) 0xC3, (byte) '"', (byte) '}'},
            {(byte) '{', (byte) '"', (byte) 'a', (byte) '"', (byte) ':', (byte) '"',
             (byte) 0xE2, (byte) 0x82, (byte) '"', (byte) '}'},
            {(byte) '{', (byte) '}', (byte) 0xFE},
            {(byte) '{', (byte) '}', (byte) 0xFF},
            {(byte) '{', (byte) '"', (byte) 'a', (byte) '"', (byte) ':', (byte) '\"',
             (byte) 0xED, (byte) 0xA0, (byte) 0x80, (byte) '\"', (byte) '}'},
        };
        // Repair the second entry into overlong encoding of '/': 0xC0 0xAF.
        bad[1] = new byte[]{'{', '"', 'a', '"', ':', '"', (byte) 0xC0, (byte) 0xAF, '"', '}'};
        for (byte[] doc : bad) {
            DecodeResult r = null;
            String thrown = null;
            Oracle o = oracle(doc, ParseOptions.defaults());
            assertFalse(o.ok, "oracle unexpectedly accepted " + printable(doc));
            try {
                r = decode(doc, NAMES, KINDS);
            } catch (IllegalArgumentException e) {
                thrown = e.getMessage();
            }
            if (thrown != null) {
                assertEquals(o.error, thrown, "error mismatch for " + printable(doc));
            } else {
                assertNotNull(r);
                assertFalse(r.complete(), "cursor completed invalid UTF-8 " + printable(doc));
            }
        }
    }

    @Test
    void bomAndNulPoliciesMatch() {
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, '{', '}'};
        DecodeResult r = assertDifferential(bom, NAMES, KINDS, ParseOptions.defaults());
        assertTrue(r.complete());
        assertFallsBack(bom, NAMES, KINDS, ParseOptions.defaults()
                .withBomPolicy(ParseOptions.BomPolicy.REJECT));

        byte[] nul = {'{', '"', 'n', '"', ':', '"', 'a', 0, 'b', '"', '}'};
        DecodeResult rn = assertDifferential(nul, new String[]{"n"}, new Kind[]{Kind.STRING},
                ParseOptions.defaults());
        assertTrue(rn.complete());
        assertEquals("a\0b", rn.values().get("n"));
        assertFallsBack(nul, new String[]{"n"}, new Kind[]{Kind.STRING},
                ParseOptions.defaults().withNulPolicy(ParseOptions.NulPolicy.REJECT));
    }

    @Test
    void fuzzKeepsTheErrorContract() {
        String[] seeds = {
            "{\"name\":\"ann\",\"age\":30,\"score\":-100,\"active\":true}",
            "{\"name\":\"\\u00e9\\ud83d\\ude00\",\"empty\":\"\"}",
        };
        byte[] alphabet = "{}[]\",: \t\n0123456789.eE+-truefalsn\"\\u".getBytes(StandardCharsets.US_ASCII);
        java.util.Random rng = new java.util.Random(0xC0FFEE);
        for (String seed : seeds) {
            byte[] base = bytes(seed);
            for (int i = 0; i < 1500; i++) {
                byte[] doc = mutate(base, alphabet, rng);
                assertDifferential(doc, NAMES, KINDS, ParseOptions.defaults());
            }
        }
    }

    static byte[] mutate(byte[] base, byte[] alphabet, java.util.Random rng) {
        int op = rng.nextInt(5);
        return switch (op) {
            case 0 -> { // flip one byte
                if (base.length == 0) yield base;
                byte[] doc = base.clone();
                doc[rng.nextInt(doc.length)] = (byte) rng.nextInt(256);
                yield doc;
            }
            case 1 -> { // truncate
                int cut = rng.nextInt(base.length + 1);
                byte[] doc = new byte[cut];
                System.arraycopy(base, 0, doc, 0, cut);
                yield doc;
            }
            case 2 -> { // delete a span
                if (base.length == 0) yield base;
                int at = rng.nextInt(base.length);
                int len = Math.min(rng.nextInt(4), base.length - at);
                byte[] doc = new byte[base.length - len];
                System.arraycopy(base, 0, doc, 0, at);
                System.arraycopy(base, at + len, doc, at, base.length - at - len);
                yield doc;
            }
            case 3 -> { // insert alphabet bytes
                int at = rng.nextInt(base.length + 1);
                int len = 1 + rng.nextInt(3);
                byte[] doc = new byte[base.length + len];
                System.arraycopy(base, 0, doc, 0, at);
                for (int j = 0; j < len; j++) doc[at + j] = alphabet[rng.nextInt(alphabet.length)];
                System.arraycopy(base, at, doc, at + len, base.length - at);
                yield doc;
            }
            default -> { // duplicate a span
                if (base.length == 0) yield base;
                int at = rng.nextInt(base.length);
                int len = Math.min(1 + rng.nextInt(4), base.length - at);
                byte[] doc = new byte[base.length + len];
                System.arraycopy(base, 0, doc, 0, at + len);
                System.arraycopy(base, at, doc, at, len);
                System.arraycopy(base, at + len, doc, at + len, base.length - at - len);
                yield doc;
            }
        };
    }

    static volatile long blackhole;

    // Lean driver locals, mirroring #173 typed locals (no map, no boxing
    // beyond the decoded values themselves).
    static String leanName;
    static int leanAge;
    static long leanScore;
    static boolean leanActive;
    // Generated code emits these once per type, not per request.
    static final byte[][] LEAN_WIRES = wires(NAMES);
    static final ParseOptions LEAN_OPTIONS = ParseOptions.defaults();

    static boolean decodeLean(byte[] doc) {
        JqValues.JqCursor cursor = JqValues.strictCursor(doc, LEAN_OPTIONS);
        if (!cursor.beginDocument()) return false;
        if (!cursor.beginObject()) return false;
        byte[][] known = LEAN_WIRES;
        long present = 0;
        String name = null;
        int age = 0;
        long score = 0;
        boolean active = false;
        while (cursor.nextField()) {
            int idx = cursor.fieldIndex(known);
            if (idx < 0) return false;
            if ((present & (1L << idx)) != 0) return false;
            present |= 1L << idx;
            if (!cursor.expectColon()) return false;
            var peek = cursor.peekValue();
            if (peek == JqValues.JqCursor.ValueKind.NULL) {
                if (!cursor.readNull()) return false;
                continue;
            }
            switch (idx) {
                case 0 -> {
                    if (peek != JqValues.JqCursor.ValueKind.STRING) return false;
                    String s = cursor.readString();
                    if (s == null) return false;
                    name = s;
                }
                case 1 -> {
                    if (peek != JqValues.JqCursor.ValueKind.NUMBER) return false;
                    if (!cursor.readInt()) return false;
                    age = cursor.intValue();
                }
                case 2 -> {
                    if (peek != JqValues.JqCursor.ValueKind.NUMBER) return false;
                    if (!cursor.readLong()) return false;
                    score = cursor.longValue();
                }
                case 3 -> {
                    if (peek != JqValues.JqCursor.ValueKind.TRUE
                            && peek != JqValues.JqCursor.ValueKind.FALSE) return false;
                    if (!cursor.readBoolean()) return false;
                    active = cursor.booleanValue();
                }
                default -> { return false; }
            }
        }
        if (!cursor.endInput()) return false;
        leanName = name;
        leanAge = age;
        leanScore = score;
        leanActive = active;
        return true;
    }

    @Test
    void cursorAvoidsTreeAllocation() {
        com.sun.management.ThreadMXBean mx =
                (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        assumeTrue(mx.isThreadAllocatedMemorySupported() && mx.isThreadAllocatedMemoryEnabled());
        byte[] doc = bytes("{\"name\":\"annabelle\",\"age\":30,\"score\":-100,\"active\":true}");
        for (int i = 0; i < 20_000; i++) {
            if (!decodeLean(doc)) fail("lean driver fell back on canonical input");
            blackhole += leanName.hashCode() + leanAge + leanScore + (leanActive ? 1 : 0);
            blackhole += JqValues.parseStrict(doc).hashCode();
        }
        long id = Thread.currentThread().getId();
        long cursorStart = mx.getThreadAllocatedBytes(id);
        for (int i = 0; i < 20_000; i++) {
            if (!decodeLean(doc)) fail("lean driver fell back on canonical input");
            blackhole += leanName.hashCode() + leanAge + leanScore + (leanActive ? 1 : 0);
        }
        long cursorBytes = mx.getThreadAllocatedBytes(id) - cursorStart;
        long strictStart = mx.getThreadAllocatedBytes(id);
        for (int i = 0; i < 20_000; i++) {
            blackhole += JqValues.parseStrict(doc).hashCode();
        }
        long strictBytes = mx.getThreadAllocatedBytes(id) - strictStart;
        assertTrue(cursorBytes * 2 < strictBytes,
                "cursor " + cursorBytes / 20_000 + " B/op vs parseStrict "
                        + strictBytes / 20_000 + " B/op");
    }

    @Test
    void skipUnknownFieldStrictlyValidatesAndRejectsDuplicates() {
        byte[][] known = wires(new String[]{"name", "age"});
        int[] hashes = new int[known.length];
        for (int i = 0; i < known.length; i++) {
            hashes[i] = JqValues.hashFieldName(known[i], 0, known[i].length);
        }

        // Helper driving fieldIndexHashed + skipUnknownField
        java.util.function.Function<String, String> readName = doc -> {
            JqValues.JqCursor c = JqValues.strictCursor(bytes(doc));
            if (!c.beginDocument() || !c.beginObject()) return "FALLBACK";
            String name = null;
            while (c.nextField()) {
                int idx = c.fieldIndexHashed(known, hashes);
                if (idx == JqValues.JqCursor.UNKNOWN_FIELD) {
                    if (!c.skipUnknownField()) return "FALLBACK";
                    continue;
                }
                if (idx < 0) return "FALLBACK";
                if (!c.expectColon()) return "FALLBACK";
                if (idx == 0) {
                    name = c.readString();
                    if (name == null) return "FALLBACK";
                } else {
                    if (!c.readInt()) return "FALLBACK";
                }
            }
            return c.endInput() ? name : "FALLBACK";
        };

        // Valid unknown scalars, escaped strings, valid surrogate pairs, nested arrays and objects
        String rich = "{\"u_str\":\"hi \\\"esc\\\" \\u0041 \\uD83D\\uDE00\","
                + "\"u_num\":-12.5e+3,\"u_bool\":true,\"u_false\":false,\"u_null\":null,"
                + "\"u_arr\":[1,[2,{\"k\":\"v\"}],\"x\",{}],"
                + "\"u_obj\":{\"a\":1,\"b\":[true,null],\"c\":{\"d\":\"ok\"}},"
                + "\"name\":\"alice\",\"age\":30}";
        assertEquals("alice", readName.apply(rich));

        // Duplicate unknown key, nested duplicate key, escaped nested key, malformed skipped values,
        // unpaired surrogate, raw control byte -> all must decline to fallback cleanly under REJECT
        String[] mustFallback = {
                "{\"u\":1,\"u\":2,\"name\":\"a\"}",
                "{\"u\":{\"k\":1,\"k\":2},\"name\":\"a\"}",
                "{\"u\":{\"\\u006b\":1},\"name\":\"a\"}",
                "{\"u\":01,\"name\":\"a\"}",
                "{\"u\":1.,\"name\":\"a\"}",
                "{\"u\":1e,\"name\":\"a\"}",
                "{\"u\":tru,\"name\":\"a\"}",
                "{\"u\":[1,],\"name\":\"a\"}",
                "{\"u\":{\"a\":1,},\"name\":\"a\"}",
                "{\"u\":\"\\uD83D\",\"name\":\"a\"}",
                "{\"u\":\"\\x\",\"name\":\"a\"}",
                "{\"u\":true123,\"name\":\"a\"}",
                "{\"u\":\"raw\nnewline\",\"name\":\"a\"}",
                "{\"u\nkey\":1,\"name\":\"a\"}"
        };
        for (String bad : mustFallback) {
            assertEquals("FALLBACK", readName.apply(bad), "Expected fallback for: " + bad);
        }

        // > 32 unknown keys (33, 60, 200) stay on the cursor fast path (#378 #7) while
        // still rejecting duplicates across linear->hash promotion boundaries
        for (int n : new int[] {33, 60, 200}) {
            StringBuilder many = new StringBuilder("{\"name\":\"alice\"");
            for (int i = 0; i < n; i++) many.append(",\"u").append(i).append("\":").append(i);
            many.append('}');
            assertEquals("alice", readName.apply(many.toString()), "unique unknown count=" + n);

            // Duplicate of key 0, key 31, and key 32 at end must all decline under REJECT
            for (int dupIdx : new int[] {0, 31, 32}) {
                String dupDoc = many.substring(0, many.length() - 1) + ",\"u" + dupIdx + "\":999}";
                assertEquals("FALLBACK", readName.apply(dupDoc),
                        "duplicate u" + dupIdx + " in " + n + " unknowns must decline");
            }
        }

        // Wide skipped nested object (> 32 keys in skipStrictObject) succeeds when unique,
        // declines on duplicate at any position under REJECT
        StringBuilder wideNested = new StringBuilder("{\"u_wide\":{");
        for (int i = 0; i < 64; i++) {
            if (i > 0) wideNested.append(',');
            wideNested.append("\"nk_").append(i).append("\":").append(i);
        }
        String wideNestedOk = wideNested + "},\"name\":\"bob\"}";
        assertEquals("bob", readName.apply(wideNestedOk));
        assertEquals("FALLBACK", readName.apply(wideNested + ",\"nk_0\":1},\"name\":\"bob\"}"));
        assertEquals("FALLBACK", readName.apply(wideNested + ",\"nk_31\":1},\"name\":\"bob\"}"));
        assertEquals("FALLBACK", readName.apply(wideNested + ",\"nk_45\":1},\"name\":\"bob\"}"));

        // Sibling nested objects can reuse the same unknown key names (including > 32 unknowns
        // like Twitter's 38-field user) without false duplicate detection, while catching real dups
        StringBuilder siblingWide = new StringBuilder("[");
        for (int s = 0; s < 3; s++) {
            if (s > 0) siblingWide.append(',');
            siblingWide.append("{\"name\":\"u").append(s).append('"');
            for (int k = 0; k < 40; k++) {
                siblingWide.append(",\"extra_").append(k).append("\":").append(k);
            }
            siblingWide.append('}');
        }
        siblingWide.append(']');
        byte[] arrDoc = bytes(siblingWide.toString());
        JqValues.JqCursor ac = JqValues.strictCursor(arrDoc);
        assertTrue(ac.beginDocument() && ac.beginArray());
        java.util.List<String> names = new java.util.ArrayList<>();
        while (ac.nextElement()) {
            assertTrue(ac.beginObject());
            while (ac.nextField()) {
                int idx = ac.fieldIndexHashed(known, hashes);
                if (idx == JqValues.JqCursor.UNKNOWN_FIELD) {
                    assertTrue(ac.skipUnknownField());
                } else {
                    assertEquals(0, idx);
                    assertTrue(ac.expectColon());
                    names.add(ac.readString());
                }
            }
        }
        assertTrue(ac.endInput());
        assertEquals(java.util.List.of("u0", "u1", "u2"), names);

        // Nested > 32 unknowns at objectDepth == 2 (e.g. Twitter status -> 38-field user)
        // and deep nesting (objectDepth == 36 > old 32-depth cap)
        byte[][] wrapKnown = wires(new String[] {"inner"});
        int[] wrapHashes = {JqValues.hashFieldName(wrapKnown[0], 0, wrapKnown[0].length)};
        StringBuilder deepObj = new StringBuilder();
        for (int d = 0; d < 36; d++) {
            deepObj.append("{\"u_d").append(d).append("\":1,\"inner\":");
        }
        deepObj.append("{\"name\":\"deep\"");
        for (int k = 0; k < 40; k++) deepObj.append(",\"dk_").append(k).append("\":").append(k);
        deepObj.append('}');
        for (int d = 0; d < 36; d++) deepObj.append('}');
        JqValues.JqCursor dc = JqValues.strictCursor(bytes(deepObj.toString()));
        assertTrue(dc.beginDocument());
        for (int d = 0; d < 36; d++) {
            assertTrue(dc.beginObject());
            assertTrue(dc.nextField());
            assertEquals(JqValues.JqCursor.UNKNOWN_FIELD, dc.fieldIndexHashed(wrapKnown, wrapHashes));
            assertTrue(dc.skipUnknownField(), "skipUnknownField failed at depth " + (d + 1));
            assertTrue(dc.nextField());
            assertEquals(0, dc.fieldIndexHashed(wrapKnown, wrapHashes));
            assertTrue(dc.expectColon());
        }
        assertTrue(dc.beginObject());
        String deepName = null;
        while (dc.nextField()) {
            int idx = dc.fieldIndexHashed(known, hashes);
            if (idx == JqValues.JqCursor.UNKNOWN_FIELD) {
                assertTrue(dc.skipUnknownField(), "skipUnknownField failed at depth 37");
            } else {
                assertEquals(0, idx);
                assertTrue(dc.expectColon());
                deepName = dc.readString();
            }
        }
        assertEquals("deep", deepName);
        for (int d = 0; d < 36; d++) assertFalse(dc.nextField());
        assertTrue(dc.endInput());

        // TRUST_UNIQUE and KEEP_LAST bypass unknown-key duplicate tracking (and allow escaped keys
        // inside skipStrictObject), while still enforcing strict JSON syntax and resource limits
        for (ParseOptions.DuplicatePolicy policy : new ParseOptions.DuplicatePolicy[] {
                ParseOptions.DuplicatePolicy.TRUST_UNIQUE,
                ParseOptions.DuplicatePolicy.KEEP_LAST}) {
            ParseOptions opts = ParseOptions.defaults().withDuplicatePolicy(policy);
            java.util.function.Function<String, String> readWithPolicy = doc -> {
                JqValues.JqCursor c = JqValues.strictCursor(bytes(doc), opts);
                if (!c.beginDocument() || !c.beginObject()) return "FALLBACK";
                String name = null;
                while (c.nextField()) {
                    int idx = c.fieldIndexHashed(known, hashes);
                    if (idx == JqValues.JqCursor.UNKNOWN_FIELD) {
                        if (!c.skipUnknownField()) return "FALLBACK";
                        continue;
                    }
                    if (idx < 0 || !c.expectColon()) return "FALLBACK";
                    if (idx == 0) {
                        name = c.readString();
                        if (name == null) return "FALLBACK";
                    } else if (!c.readInt()) {
                        return "FALLBACK";
                    }
                }
                return c.endInput() ? name : "FALLBACK";
            };
            assertEquals("a", readWithPolicy.apply("{\"u\":1,\"u\":2,\"name\":\"a\"}"), "policy=" + policy);
            assertEquals("a", readWithPolicy.apply("{\"u\":{\"k\":1,\"k\":2,\"\\u006b\":3},\"name\":\"a\"}"),
                    "policy=" + policy);
            assertEquals("a", readWithPolicy.apply(wideNested + ",\"nk_0\":1},\"name\":\"a\"}"),
                    "wide dup policy=" + policy);
            // Syntax errors & raw control bytes must STILL decline under TRUST_UNIQUE / KEEP_LAST
            assertEquals("FALLBACK", readWithPolicy.apply("{\"u\":01,\"name\":\"a\"}"), "policy=" + policy);
            assertEquals("FALLBACK", readWithPolicy.apply("{\"u\":\"bad\nctrl\",\"name\":\"a\"}"), "policy=" + policy);
            assertEquals("FALLBACK", readWithPolicy.apply("{\"u\":{\"\\x\":1},\"name\":\"a\"}"), "policy=" + policy);
        }
    }

    @Test
    void readDoubleFastPathAndBoundaries() {
        // Accepted integers, decimals, and scientific notation must match parseStrict bit-for-bit
        String[] accepted = {
                "0", "-0", "1", "-42", "999999999999999999", "-999999999999999999",
                "1000000000000000000",   // 19-digit integer (Moderate Path)
                "0.0", "-0.0", "3.14", "-0.125", "1234567890.12345", "0.00000000000001",
                "1234567890.123456",     // 16 total digits (Clinger / Moderate Path)
                "3.141592653589793",     // 16-digit IEEE double
                "0.12345678901234567",   // 17-digit IEEE double
                "0." + "9".repeat(50),   // long fraction digit run
                "1e0", "1E0", "1e+5", "1e-5", "-2.5e3", "1.25E-2",
                "1e0000000000005", "1e0000000000", "1e18", "1e-18", "0.0001e-18",
                "1e19", "1e-19", "0.000001e-17", "1.5e-25", "6.02214076e23",
                "1.7976931348623157e308", "4.9e-324"
        };
        for (String lit : accepted) {
            byte[] raw = bytes(lit);
            JqValues.JqCursor c = JqValues.strictCursor(raw);
            assertTrue(c.readDouble(), "readDouble should accept: " + lit);
            assertTrue(c.endInput(), "readDouble should consume all bytes: " + lit);
            double expected = JqValues.parseStrict(raw).doubleValue();
            assertEquals(Double.doubleToRawLongBits(expected),
                    Double.doubleToRawLongBits(c.doubleValue()),
                    "bit mismatch for: " + lit);
        }

        // Fallback cases (invalid syntax or ParseOptions limit violation): must return false
        String[] fallback = {
                "", "-", ".", ".5", "00", "01", "-01", "01.5",
                "1.", "1.e2", "1e", "1e+", "1e-",
                "1e1234567890",          // exceeds default maxNumberScale (10000)
                "abc", "true"
        };
        for (String lit : fallback) {
            byte[] raw = bytes(lit);
            JqValues.JqCursor c = JqValues.strictCursor(raw);
            assertFalse(c.readDouble(), "readDouble should decline to fallback: " + lit);
        }
    }

    @Test
    void wordLevelHashFieldNameAndSwarDispatchAgreement() {
        // Cover key lengths 0..32 (every SWAR lane, exact 8/16/24 boundaries,
        // UTF-8 multi-byte keys, and >24B keys sharing prefix + suffix to test collision handling)
        java.util.List<String> nameList = new java.util.ArrayList<>();
        for (int len = 0; len <= 32; len++) {
            nameList.add("k".repeat(len));
        }
        nameList.add("café");
        nameList.add("日本語キーテスト");
        String prefix16 = "0123456789abcdef";
        String suffix8 = "zyxwvuts";
        nameList.add(prefix16 + "AAA" + suffix8); // 27B collision pair #1
        nameList.add(prefix16 + "BBB" + suffix8); // 27B collision pair #2
        String unknownCollide = prefix16 + "CCC" + suffix8;

        String[] names = nameList.toArray(new String[0]);
        byte[][] known = wires(names);
        int[] hashes = new int[known.length];
        for (int i = 0; i < known.length; i++) {
            hashes[i] = JqValues.hashFieldName(known[i], 0, known[i].length);
        }
        int[] slots = JqValues.buildKeySlots(known, hashes);
        // Verify the two >24B collision keys actually share a word-hash (exercises collision probing)
        assertEquals(hashes[names.length - 2], hashes[names.length - 1]);
        assertEquals(hashes[names.length - 1],
                JqValues.hashFieldName(bytes(unknownCollide), 0, unknownCollide.length()));

        // Reverse order forces positionalHint miss on key 0 -> SWAR scanAndHashKey for every key
        StringBuilder rev = new StringBuilder("{");
        for (int i = names.length - 1; i >= 0; i--) {
            if (i < names.length - 1) rev.append(',');
            rev.append('"').append(names[i]).append("\":").append(i);
        }
        rev.append(",\"").append(unknownCollide).append("\":999}");
        byte[] revBytes = bytes(rev.toString());

        for (boolean useTable : new boolean[] {false, true}) {
            JqValues.JqCursor c = JqValues.strictCursor(revBytes);
            assertTrue(c.beginDocument() && c.beginObject());
            for (int expectedIdx = names.length - 1; expectedIdx >= 0; expectedIdx--) {
                assertTrue(c.nextField());
                int got = useTable ? c.fieldIndexTable(known, hashes, slots)
                        : c.fieldIndexHashed(known, hashes);
                assertEquals(expectedIdx, got, "table=" + useTable + " key=" + names[expectedIdx]);
                assertTrue(c.expectColon() && c.readInt() && c.intValue() == expectedIdx);
            }
            // Colliding unknown key must resolve to UNKNOWN_FIELD and skip cleanly
            assertTrue(c.nextField());
            int unk = useTable ? c.fieldIndexTable(known, hashes, slots)
                    : c.fieldIndexHashed(known, hashes);
            assertEquals(JqValues.JqCursor.UNKNOWN_FIELD, unk, "colliding unknown table=" + useTable);
            assertTrue(c.skipUnknownField());
            assertFalse(c.nextField());
            assertTrue(c.endInput());
        }

        // Near-EOF tail path (< 8 bytes remaining from key start -> scanAndHashKeyTail)
        byte[][] shortKnown = wires(new String[] {"x", "a"});
        int[] shortHashes = {
                JqValues.hashFieldName(shortKnown[0], 0, shortKnown[0].length),
                JqValues.hashFieldName(shortKnown[1], 0, shortKnown[1].length)
        };
        int[] shortSlots = JqValues.buildKeySlots(shortKnown, shortHashes);
        byte[] tiny = bytes("{\"a\":1}"); // start=2, end=7 (5 bytes remaining < 8)
        for (boolean useTable : new boolean[] {false, true}) {
            JqValues.JqCursor c = JqValues.strictCursor(tiny);
            assertTrue(c.beginDocument() && c.beginObject() && c.nextField());
            int got = useTable ? c.fieldIndexTable(shortKnown, shortHashes, shortSlots)
                    : c.fieldIndexHashed(shortKnown, shortHashes);
            assertEquals(1, got, "near-EOF tail table=" + useTable);
            assertTrue(c.expectColon() && c.readInt() && c.intValue() == 1);
            assertFalse(c.nextField());
            assertTrue(c.endInput());
        }

        // Escaped keys across SWAR lanes 0..15 must return -1 (fallback)
        for (int len = 0; len <= 15; len++) {
            byte[] esc = bytes("{\"" + "a".repeat(len) + "\\n\":1,\"padding\":\"12345678\"}");
            for (boolean useTable : new boolean[] {false, true}) {
                JqValues.JqCursor c = JqValues.strictCursor(esc);
                assertTrue(c.beginDocument() && c.beginObject() && c.nextField());
                int got = useTable ? c.fieldIndexTable(shortKnown, shortHashes, shortSlots)
                        : c.fieldIndexHashed(shortKnown, shortHashes);
                assertEquals(-1, got, "escaped key len=" + len + " table=" + useTable);
            }
        }
    }

    @Test
    void unclosedNestedContainersAndMissingSeparatorsPoisonCursor() {
        byte[][] knownValues = wires("values");
        int[] hashesValues = { JqValues.hashFieldName(knownValues[0], 0, knownValues[0].length) };

        // Issue #256: unclosed nested array {"values":[1} must NOT return false from nextElement()
        JqValues.JqCursor c1 = JqValues.strictCursor(bytes("{\"values\":[1}"));
        assertTrue(c1.beginDocument() && c1.beginObject() && c1.nextField());
        assertEquals(0, c1.fieldIndexHashed(knownValues, hashesValues));
        assertTrue(c1.expectColon() && c1.beginArray() && c1.nextElement());
        assertTrue(c1.readInt() && c1.intValue() == 1);
        assertTrue(c1.nextElement(), "unclosed nested array must not falsely report array end");
        assertEquals(JqValues.JqCursor.ValueKind.OTHER, c1.peekValue());
        assertFalse(c1.readInt());
        assertFalse(c1.endInput());

        // Missing comma in array [1 2]: must poison cursor so 2 is never decoded
        JqValues.JqCursor c2 = JqValues.strictCursor(bytes("[1 2]"));
        assertTrue(c2.beginDocument() && c2.beginArray() && c2.nextElement());
        assertTrue(c2.readInt() && c2.intValue() == 1);
        assertTrue(c2.nextElement());
        assertEquals(JqValues.JqCursor.ValueKind.OTHER, c2.peekValue());
        assertFalse(c2.readInt());
        assertFalse(c2.endInput());

        // Missing comma inside nested object {"inner":{"x":1 "y":2}}:
        // nextField() must poison and return true so inner object never exits prematurely
        byte[][] knownInner = wires("inner");
        int[] hashesInner = { JqValues.hashFieldName(knownInner[0], 0, knownInner[0].length) };
        byte[][] knownXY = wires("x", "y");
        int[] hashesXY = {
                JqValues.hashFieldName(knownXY[0], 0, knownXY[0].length),
                JqValues.hashFieldName(knownXY[1], 0, knownXY[1].length)
        };
        JqValues.JqCursor c3 = JqValues.strictCursor(bytes("{\"inner\":{\"x\":1 \"y\":2}}"));
        assertTrue(c3.beginDocument() && c3.beginObject() && c3.nextField());
        assertEquals(0, c3.fieldIndexHashed(knownInner, hashesInner));
        assertTrue(c3.expectColon() && c3.beginObject() && c3.nextField());
        assertEquals(0, c3.fieldIndexHashed(knownXY, hashesXY));
        assertTrue(c3.expectColon() && c3.readInt() && c3.intValue() == 1);
        assertTrue(c3.nextField(), "missing comma in nested object must not falsely report object end");
        assertEquals(-1, c3.fieldIndexHashed(knownXY, hashesXY));
        assertNull(c3.readObjectKey());
        assertFalse(c3.endInput());

        // Valid empty and non-empty nested arrays/objects continue to close cleanly
        JqValues.JqCursor ok = JqValues.strictCursor(bytes("[{\"values\":[]},{\"values\":[1,2]}]"));
        assertTrue(ok.beginDocument() && ok.beginArray());
        assertTrue(ok.nextElement() && ok.beginObject() && ok.nextField());
        assertEquals(0, ok.fieldIndexHashed(knownValues, hashesValues));
        assertTrue(ok.expectColon() && ok.beginArray());
        assertFalse(ok.nextElement()); // closes []
        assertFalse(ok.nextField());   // closes first object
        assertTrue(ok.nextElement() && ok.beginObject() && ok.nextField());
        assertEquals(0, ok.fieldIndexHashed(knownValues, hashesValues));
        assertTrue(ok.expectColon() && ok.beginArray());
        assertTrue(ok.nextElement() && ok.readInt() && ok.intValue() == 1);
        assertTrue(ok.nextElement() && ok.readInt() && ok.intValue() == 2);
        assertFalse(ok.nextElement()); // closes [1,2]
        assertFalse(ok.nextField());   // closes second object
        assertFalse(ok.nextElement()); // closes outer array
        assertTrue(ok.endInput());
    }

    @Test
    void readBigDecimalPreservesExactPrecisionAndScaleParity() {
        String[] fastCases = {
                "0", "-0", "0.0", "-0.0", "0.00", "-0.00",
                "1.0", "1.20", "100.00", "1.500",
                "1e2", "1e-2", "1.5e2", "1.20e2", "-0e0", "-0.0e0",
                "123456789012345e3", "123456789012345678", "-123456789012345678",
                "1234567890123456.78", "123456789012345678e1",
                "0.12345678901234567", "1e200", "-1e-200",
                "1234567890123456789", "1.234567890123456789",
                "-123456789012345678901234567890.123456"
        };
        for (String lit : fastCases) {
            byte[] raw = bytes(lit);
            java.math.BigDecimal expected = JqValues.parseStrict(raw).decimalValue();
            JqValues.JqCursor cursor = JqValues.strictCursor(raw);
            assertTrue(cursor.beginDocument(), lit);
            java.math.BigDecimal actual = cursor.readBigDecimal();
            assertNotNull(actual, "expected fast-path BigDecimal for " + lit);
            assertTrue(cursor.endInput(), "expected cursor at end for " + lit);
            assertEquals(expected, actual, "value/scale mismatch for " + lit);
        }

        // Non-canonical forms cleanly decline (return null) for fallback
        for (String fallback : new String[]{"01", "-01", "1.", "1e", "1e+", ".5"}) {
            JqValues.JqCursor cursor = JqValues.strictCursor(bytes(fallback));
            assertTrue(cursor.beginDocument(), fallback);
            assertNull(cursor.readBigDecimal(), "expected fallback for " + fallback);
        }
    }

    @Test
    void cursorEnforcesCombinedMaxDepthAcrossObjectsArraysAndUnknownSkips() {
        ParseOptions depth2 = ParseOptions.defaults().withMaxDepth(2);

        // [ { "a": [1] } ] is depth 3 -> third container (inner '[') must return false
        JqValues.JqCursor c1 = JqValues.strictCursor(bytes("[{\"a\":[1]}]"), depth2);
        assertTrue(c1.beginDocument());
        assertTrue(c1.beginArray());    // depth 1
        assertTrue(c1.nextElement());
        assertTrue(c1.beginObject());   // depth 2
        assertTrue(c1.nextField());
        assertEquals("a", c1.readObjectKey());
        assertTrue(c1.expectColon());
        assertFalse(c1.beginArray(), "depth 3 array must decline when maxDepth=2");

        // Nested objects exceeding maxDepth=2 decline cleanly
        JqValues.JqCursor c2 = JqValues.strictCursor(bytes("{\"a\":{\"b\":{\"c\":1}}}"), depth2);
        assertTrue(c2.beginDocument());
        assertTrue(c2.beginObject());   // depth 1
        assertTrue(c2.nextField());
        assertEquals("a", c2.readObjectKey());
        assertTrue(c2.expectColon());
        assertTrue(c2.beginObject());   // depth 2
        assertTrue(c2.nextField());
        assertEquals("b", c2.readObjectKey());
        assertTrue(c2.expectColon());
        assertFalse(c2.beginObject(), "depth 3 object must decline when maxDepth=2");

        // skipUnknownField inside an array element counts enclosing arrayDepth toward maxDepth
        byte[][] known = wires("x");
        int[] hashes = { JqValues.hashFieldName(known[0], 0, known[0].length) };
        JqValues.JqCursor c3 = JqValues.strictCursor(bytes("[{\"unknown\":{\"deep\":1},\"x\":2}]"), depth2);
        assertTrue(c3.beginDocument());
        assertTrue(c3.beginArray());    // depth 1
        assertTrue(c3.nextElement());
        assertTrue(c3.beginObject());   // depth 2
        assertTrue(c3.nextField());
        assertEquals(JqValues.JqCursor.UNKNOWN_FIELD, c3.fieldIndexHashed(known, hashes));
        assertTrue(c3.expectColon());
        assertFalse(c3.skipUnknownField(), "unknown object at depth 3 must decline when maxDepth=2");
    }

    @Test
    void skipUnknownFieldExemptShapesPivotsAndDivergence() {
        byte[][] known = wires(new String[] {"name"});
        int[] hashes = {JqValues.hashFieldName(known[0], 0, known[0].length)};

        java.util.function.BiFunction<String, ParseOptions, java.util.List<String>> readArray = (doc, opts) -> {
            JqValues.JqCursor c = JqValues.strictCursor(bytes(doc), opts);
            if (!c.beginDocument() || !c.beginArray()) return null;
            java.util.List<String> out = new java.util.ArrayList<>();
            while (c.nextElement()) {
                if (!c.beginObject()) return null;
                String name = null;
                while (c.nextField()) {
                    int idx = c.fieldIndexHashed(known, hashes);
                    if (idx == JqValues.JqCursor.UNKNOWN_FIELD) {
                        if (!c.skipUnknownField()) return null;
                        continue;
                    }
                    if (idx != 0 || !c.expectColon()) return null;
                    c.peekValue();
                    name = c.readString();
                    if (name == null) return null;
                }
                out.add(name);
            }
            return c.endInput() ? out : null;
        };

        // Helper building an object with `prefix` unknown keys u_0..u_{prefix-1}, optional extra keys,
        // interleaved known "name", and pretty indentation (exercising skipWsCursor).
        java.util.function.BiFunction<String, int[], String> makeObj = (nameVal, spec) -> {
            int prefix = spec[0];
            int variant = spec[1];
            StringBuilder sb = new StringBuilder("{\n");
            for (int i = 0; i < prefix; i++) {
                if (i == 3) {
                    sb.append("    \"name\": \"").append(nameVal).append("\",\n");
                }
                sb.append("    \"u_").append(i).append("\": ").append(i);
                if (i + 1 < prefix || variant != 0) sb.append(",\n");
            }
            if (variant == 1) {
                sb.append("    \"varA\": 1,\n    \"tail\": 2\n");
            } else if (variant == 2) {
                sb.append("    \"varB\": 1,\n    \"tail\": 2\n");
            } else if (variant == 3) {
                sb.append("    \"varC\": 1,\n    \"tail\": 2\n");
            }
            sb.append("  }");
            return sb.toString();
        };

        // 1. Cycle across 3 variants sharing 20-key prefix + 40-key (>32) variant + shorter prefix
        String multi = "[\n"
                + makeObj.apply("s0", new int[] {20, 1}) + ",\n"
                + makeObj.apply("s1", new int[] {20, 2}) + ",\n"
                + makeObj.apply("s2", new int[] {20, 3}) + ",\n"
                + makeObj.apply("s3", new int[] {20, 1}) + ",\n" // pivot back via O(1) parent prefix
                + makeObj.apply("s4", new int[] {20, 2}) + ",\n" // pivot again
                + makeObj.apply("s5", new int[] {10, 0}) + ",\n" // strict shorter prefix
                + makeObj.apply("s6", new int[] {40, 1}) + ",\n" // > 32 unknown keys
                + makeObj.apply("s7", new int[] {40, 1}) + "\n"  // > 32 exempt hit
                + "]";
        assertEquals(java.util.List.of("s0", "s1", "s2", "s3", "s4", "s5", "s6", "s7"),
                readArray.apply(multi, ParseOptions.defaults()));

        // 2. Divergence from cached exempt shape into a duplicate unknown key (both < 32 and >= 32)
        String base20 = makeObj.apply("ok", new int[] {20, 0});
        String dupAt15 = base20.replace("\"u_15\": 15", "\"u_0\": 99");
        assertNull(readArray.apply("[" + base20 + "," + dupAt15 + "]", ParseOptions.defaults()),
                "duplicate at index 15 after exempt prefix must decline");

        String base40 = makeObj.apply("ok", new int[] {40, 0});
        String dupAt35 = base40.replace("\"u_35\": 35", "\"u_5\": 99");
        assertNull(readArray.apply("[" + base40 + "," + dupAt35 + "]", ParseOptions.defaults()),
                "duplicate at index 35 (>32) after exempt prefix must decline");

        String escDup = base20.replace("\"u_15\": 15", "\"\\u0075_0\": 99");
        assertNull(readArray.apply("[" + base20 + "," + escDup + "]", ParseOptions.defaults()),
                "escaped duplicate after exempt prefix must decline");

        String ctrlKey = base20.replace("\"u_15\": 15", "\"u_\u0001\": 99");
        assertNull(readArray.apply("[" + base20 + "," + ctrlKey + "]", ParseOptions.defaults()),
                "raw control byte in key after exempt prefix must decline");

        String longKey = base20.replace("\"u_15\": 15", "\"too_long_key_name\": 99");
        assertNull(readArray.apply("[" + base20 + "," + longKey + "]",
                ParseOptions.defaults().withMaxKeyLength(8)),
                "maxKeyLength violation after exempt prefix must decline");

        // 3. Multi-type same-depth ownerKnown isolation:
        //    element 0 (knownA=["name"]) caches "score" as unknown at depth 1;
        //    element 1 (knownB=["score"]) at the SAME depth 1 must STILL match "score" as known!
        byte[][] knownB = wires(new String[] {"score"});
        int[] hashesB = {JqValues.hashFieldName(knownB[0], 0, knownB[0].length)};
        byte[] mixedOwners = bytes(
                "[{\"a\":1,\"b\":2,\"score\":99,\"c\":3,\"name\":\"alice\"},"
                + "{\"a\":1,\"b\":2,\"score\":42,\"c\":3,\"name\":\"bob\"}]");
        JqValues.JqCursor mc = JqValues.strictCursor(mixedOwners);
        assertTrue(mc.beginDocument() && mc.beginArray());
        // Element 0 with knownA
        assertTrue(mc.nextElement() && mc.beginObject());
        String el0Name = null;
        while (mc.nextField()) {
            int idx = mc.fieldIndexHashed(known, hashes);
            if (idx == JqValues.JqCursor.UNKNOWN_FIELD) {
                assertTrue(mc.skipUnknownField());
            } else {
                assertEquals(0, idx);
                assertTrue(mc.expectColon());
                el0Name = mc.readString();
            }
        }
        assertEquals("alice", el0Name);
        // Element 1 with knownB at the exact same objectDepth == 1
        assertTrue(mc.nextElement() && mc.beginObject());
        int el1Score = -1;
        while (mc.nextField()) {
            int idx = mc.fieldIndexHashed(knownB, hashesB);
            if (idx == JqValues.JqCursor.UNKNOWN_FIELD) {
                assertTrue(mc.skipUnknownField());
            } else {
                assertEquals(0, idx);
                assertTrue(mc.expectColon());
                assertTrue(mc.readInt());
                el1Score = mc.intValue();
            }
        }
        assertEquals(42, el1Score, "different known[] at same depth must not be shadowed by cached exempt shape");
        assertFalse(mc.nextElement());
        assertTrue(mc.endInput());

        // 4. skipStrictObject exempt shapes: 1-key, 4/5-key pivot, 40-key (>32), and divergence into duplicate
        StringBuilder wideSkip = new StringBuilder("{");
        for (int k = 0; k < 40; k++) {
            if (k > 0) wideSkip.append(',');
            wideSkip.append("\"sk_").append(k).append("\":").append(k);
        }
        wideSkip.append('}');
        String skipDoc = "["
                + "{\"s1\":{\"only\":1},\"s4\":{\"a\":1,\"b\":2,\"c\":3,\"d\":4},\"sw\":" + wideSkip + ",\"name\":\"r0\"},"
                + "{\"s1\":{\"only\":2},\"s4\":{\"a\":1,\"b\":2,\"c\":3,\"d\":4,\"e\":5},\"sw\":" + wideSkip + ",\"name\":\"r1\"},"
                + "{\"s1\":{\"only\":3},\"s4\":{\"a\":1,\"b\":2,\"c\":3,\"d\":4},\"sw\":" + wideSkip + ",\"name\":\"r2\"},"
                + "{\"s1\":{\"only\":4},\"s4\":{\"a\":1,\"b\":2,\"c\":3,\"d\":4,\"e\":5},\"sw\":" + wideSkip + ",\"name\":\"r3\"}"
                + "]";
        assertEquals(java.util.List.of("r0", "r1", "r2", "r3"),
                readArray.apply(skipDoc, ParseOptions.defaults()));

        // Duplicate inside 2nd skipped object after 1st cached its exempt shape (<32 and >=32)
        String skipDupLow = "["
                + "{\"sw\":{\"a\":1,\"b\":2,\"c\":3,\"d\":4},\"name\":\"r0\"},"
                + "{\"sw\":{\"a\":1,\"b\":2,\"a\":3,\"d\":4},\"name\":\"r1\"}"
                + "]";
        assertNull(readArray.apply(skipDupLow, ParseOptions.defaults()),
                "duplicate at index 2 inside cached skipStrictObject must decline");

        String wideSkipDup = wideSkip.toString().replace("\"sk_36\":36", "\"sk_2\":99");
        String skipDupHigh = "["
                + "{\"sw\":" + wideSkip + ",\"name\":\"r0\"},"
                + "{\"sw\":" + wideSkipDup + ",\"name\":\"r1\"}"
                + "]";
        assertNull(readArray.apply(skipDupHigh, ParseOptions.defaults()),
                "duplicate at index 36 (>32) inside cached skipStrictObject must decline");

        String wideSkipEsc = wideSkip.toString().replace("\"sk_36\":36", "\"\\u0073k_2\":99");
        assertNull(readArray.apply("[{\"sw\":" + wideSkip + ",\"name\":\"r0\"},{\"sw\":" + wideSkipEsc + ",\"name\":\"r1\"}]",
                ParseOptions.defaults()),
                "escaped key inside cached skipStrictObject must decline");

        // 5. skipStrictNumber resource limits (maxNumberLength and maxNumberScale for int, decimal, exponent)
        ParseOptions limLen = ParseOptions.defaults().withMaxNumberLength(5);
        assertEquals(java.util.List.of("ok"), readArray.apply("[{\"u\":12345,\"v\":12.34,\"name\":\"ok\"}]", limLen));
        assertNull(readArray.apply("[{\"u\":123456,\"name\":\"ok\"}]", limLen), "integer > maxNumberLength must decline");
        assertNull(readArray.apply("[{\"u\":123.45,\"name\":\"ok\"}]", limLen), "decimal > maxNumberLength must decline");

        ParseOptions limScale = ParseOptions.defaults().withMaxNumberScale(3);
        assertEquals(java.util.List.of("ok"),
                readArray.apply("[{\"a\":123456789,\"b\":0.123,\"c\":1e-3,\"d\":1e3,\"name\":\"ok\"}]", limScale));
        assertNull(readArray.apply("[{\"u\":0.1234,\"name\":\"ok\"}]", limScale), "decimal > maxNumberScale must decline");
        assertNull(readArray.apply("[{\"u\":1e-4,\"name\":\"ok\"}]", limScale), "neg exp > maxNumberScale must decline");
        assertNull(readArray.apply("[{\"u\":1e4,\"name\":\"ok\"}]", limScale), "pos exp > maxNumberScale must decline");
    }
}
