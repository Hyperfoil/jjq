package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class JqValueTest {

    @Test
    void testNull() {
        assertEquals(JqValue.Type.NULL, JqNull.NULL.type());
        assertFalse(JqNull.NULL.isTruthy());
        assertEquals("null", JqNull.NULL.toJsonString());
        assertEquals(0, JqNull.NULL.length());
    }

    @Test
    void testBoolean() {
        assertTrue(JqBoolean.TRUE.isTruthy());
        assertFalse(JqBoolean.FALSE.isTruthy());
        assertEquals("true", JqBoolean.TRUE.toJsonString());
        assertEquals("false", JqBoolean.FALSE.toJsonString());
        assertSame(JqBoolean.TRUE, JqBoolean.of(true));
        assertSame(JqBoolean.FALSE, JqBoolean.of(false));
    }

    @Test
    void testNumber() {
        assertEquals(JqNumber.of(42), JqNumber.of(42));
        assertEquals(JqNumber.of(42), JqNumber.of(42L));
        assertEquals("42", JqNumber.of(42).toJsonString());
        assertEquals("3.14", JqNumber.of(3.14).toJsonString());
        assertTrue(JqNumber.of(0).isTruthy()); // numbers are truthy
    }

    @Test
    void testNumberCache() {
        assertSame(JqNumber.of(0), JqNumber.of(0));
        assertSame(JqNumber.of(1), JqNumber.of(1));
        assertSame(JqNumber.of(-1), JqNumber.of(-1));
        assertSame(JqNumber.of(127), JqNumber.of(127));
    }

    @Test
    void testNonFiniteNumbersSerializeAsNull() {
        // Deliberate contract (issue #136): jq has no NaN/Infinity and
        // Jackson's unquoted literals are unreadable here; null round-trips.
        assertEquals("null", JqNumber.of(Double.NaN).toJsonString());
        assertEquals("null", JqNumber.of(Double.POSITIVE_INFINITY).toJsonString());
        assertEquals("null", JqNumber.of(Double.NEGATIVE_INFINITY).toJsonString());
    }

    @Test
    void testString() {
        var s = JqString.of("hello");
        assertEquals("hello", s.stringValue());
        assertEquals("\"hello\"", s.toJsonString());
        assertEquals(5, s.length());

        // Escape sequences
        assertEquals("\"he\\nllo\"", JqString.of("he\nllo").toJsonString());
        assertEquals("\"he\\\"llo\"", JqString.of("he\"llo").toJsonString());
    }

    @Test
    void testArray() {
        var arr = JqArray.of(JqNumber.of(1), JqNumber.of(2), JqNumber.of(3));
        assertEquals(3, arr.length());
        assertEquals("[1,2,3]", arr.toJsonString());
        assertEquals(JqNumber.of(1), arr.get(0));
        assertEquals(JqNumber.of(3), arr.get(-1));
        assertEquals(JqNull.NULL, arr.get(10));
    }

    @Test
    void testArraySlice() {
        var arr = JqArray.of(JqNumber.of(1), JqNumber.of(2), JqNumber.of(3), JqNumber.of(4));
        assertEquals("[2,3]", arr.slice(1, 3).toJsonString());
        assertEquals("[3,4]", arr.slice(2, null).toJsonString());
        assertEquals("[1,2]", arr.slice(null, 2).toJsonString());
    }

    @Test
    void testObject() {
        var map = new LinkedHashMap<String, JqValue>();
        map.put("name", JqString.of("Alice"));
        map.put("age", JqNumber.of(30));
        var obj = JqObject.of(map);
        assertEquals(2, obj.length());
        assertEquals(JqString.of("Alice"), obj.get("name"));
        assertEquals(JqNull.NULL, obj.get("missing"));
        assertTrue(obj.has("name"));
        assertFalse(obj.has("missing"));
    }

    @Test
    void testAdd() {
        assertEquals(JqNumber.of(5), JqNumber.of(2).add(JqNumber.of(3)));
        assertEquals(JqString.of("ab"), JqString.of("a").add(JqString.of("b")));
        assertEquals("[1,2,3,4]", JqArray.of(JqNumber.of(1), JqNumber.of(2))
                .add(JqArray.of(JqNumber.of(3), JqNumber.of(4))).toJsonString());
    }

    @Test
    void testSubtract() {
        assertEquals(JqNumber.of(1), JqNumber.of(3).subtract(JqNumber.of(2)));
    }

    @Test
    void testMultiply() {
        assertEquals(JqNumber.of(6), JqNumber.of(2).multiply(JqNumber.of(3)));
    }

    @Test
    void testDivide() {
        assertEquals(JqNumber.of(2), JqNumber.of(6).divide(JqNumber.of(3)));
        // String split
        var result = JqString.of("a,b,c").divide(JqString.of(","));
        assertEquals("[\"a\",\"b\",\"c\"]", result.toJsonString());
    }

    @Test
    void testDivideSpecials() {
        // IEEE via doubles: inf/2=inf, 1/inf=0, nan propagates
        assertEquals(JqNumber.of(Double.POSITIVE_INFINITY),
                JqNumber.of(Double.POSITIVE_INFINITY).divide(JqNumber.of(2)));
        assertEquals(JqNumber.of(0), JqNumber.of(1).divide(JqNumber.of(Double.POSITIVE_INFINITY)));
        var nan = JqNumber.of(Double.NaN).divide(JqNumber.of(2));
        assertTrue(nan instanceof JqNumber n && Double.isNaN(n.doubleValue()));
        // Double zero divisor fails like integral zero (was raw ArithmeticException)
        assertThrows(JqTypeError.class, () -> JqNumber.of(1).divide(JqNumber.of(0.0)));
    }

    @Test
    void testDecimalValueRejectsSpecials() {
        // BigDecimal cannot represent these; the old ZERO fallback was a
        // silent wrong value (audit follow-up to the incus-spawn report)
        assertThrows(JqTypeError.class, () -> JqNumber.of(Double.NaN).decimalValue());
        assertThrows(JqTypeError.class, () -> JqNumber.of(Double.POSITIVE_INFINITY).decimalValue());
        assertEquals(java.math.BigDecimal.valueOf(3), JqNumber.of(3).decimalValue());
    }

    @Test
    void testNegate() {
        assertEquals(JqNumber.of(-5), JqNumber.of(5).negate());
        assertEquals(JqNumber.of(5), JqNumber.of(-5).negate());
    }

    @Test
    void testCompare() {
        assertTrue(JqNumber.of(1).compareTo(JqNumber.of(2)) < 0);
        assertTrue(JqString.of("a").compareTo(JqString.of("b")) < 0);
        assertEquals(0, JqNull.NULL.compareTo(JqNull.NULL));
        // Type ordering: null < boolean < number < string < array < object
        assertTrue(JqNull.NULL.compareTo(JqBoolean.FALSE) < 0);
        assertTrue(JqBoolean.FALSE.compareTo(JqNumber.of(0)) < 0);
        assertTrue(JqNumber.of(0).compareTo(JqString.of("")) < 0);
    }

    @Test
    void testNullAdd() {
        // null + x = x (jq semantics)
        assertEquals(JqNumber.of(5), JqNull.NULL.add(JqNumber.of(5)));
        assertEquals(JqString.of("hello"), JqNull.NULL.add(JqString.of("hello")));
    }

    // ========================================================================
    //  JqObject.Builder tests
    // ========================================================================

    @Test
    void testBuilderEmpty() {
        var obj = JqObject.builder().build();
        assertSame(JqObject.EMPTY, obj);
        assertEquals("{}", obj.toJsonString());
    }

    @Test
    void testBuilderSingleField() {
        var obj = JqObject.builder().put("name", JqString.of("Alice")).build();
        assertEquals("{\"name\":\"Alice\"}", obj.toJsonString());
        assertEquals(JqString.of("Alice"), obj.get("name"));
    }

    @Test
    void testBuilderMultipleFields() {
        var obj = JqObject.builder()
                .put("name", "Alice")
                .put("age", 30L)
                .put("score", 9.5)
                .put("active", true)
                .putNull("extra")
                .build();
        assertEquals(5, obj.length());
        assertEquals(JqString.of("Alice"), obj.get("name"));
        assertEquals(JqNumber.of(30), obj.get("age"));
        assertEquals(JqNumber.of(9.5), obj.get("score"));
        assertEquals(JqBoolean.TRUE, obj.get("active"));
        assertEquals(JqNull.NULL, obj.get("extra"));
    }

    @Test
    void testBuilderDuplicateKeyLastWins() {
        var obj = JqObject.builder()
                .put("x", 1L)
                .put("y", 2L)
                .put("x", 99L)
                .build();
        assertEquals(2, obj.length());
        assertEquals(JqNumber.of(99), obj.get("x"));
        // x should retain its original position (index 0)
        assertEquals("{\"x\":99,\"y\":2}", obj.toJsonString());
    }

    @Test
    void testBuilderPreservesInsertionOrder() {
        var obj = JqObject.builder()
                .put("c", 3L)
                .put("a", 1L)
                .put("b", 2L)
                .build();
        assertEquals("{\"c\":3,\"a\":1,\"b\":2}", obj.toJsonString());
    }

    @Test
    void testBuilderWithExpectedSize() {
        var builder = JqObject.builder(2);
        for (int i = 0; i < 20; i++) {
            builder.put("key" + i, (long) i);
        }
        var obj = builder.build();
        assertEquals(20, obj.length());
        assertEquals(JqNumber.of(0), obj.get("key0"));
        assertEquals(JqNumber.of(19), obj.get("key19"));
    }

    @Test
    void testBuilderPutAllMap() {
        var map = new java.util.LinkedHashMap<String, JqValue>();
        map.put("a", JqNumber.of(1));
        map.put("b", JqNumber.of(2));
        var obj = JqObject.builder().put("x", 99L).putAll(map).build();
        assertEquals(3, obj.size());
        assertEquals(JqNumber.of(99), obj.get("x"));
        assertEquals(JqNumber.of(1), obj.get("a"));
        assertEquals(JqNumber.of(2), obj.get("b"));
    }

    @Test
    void testBuilderPutAllJqObject() {
        var source = JqObject.builder().put("a", 1L).put("b", 2L).build();
        var obj = JqObject.builder().put("x", 99L).putAll(source).build();
        assertEquals(3, obj.size());
        assertEquals(JqNumber.of(99), obj.get("x"));
        assertEquals(JqNumber.of(1), obj.get("a"));
        assertEquals(JqNumber.of(2), obj.get("b"));
    }

    @Test
    void testBuilderPutAllWithDuplicates() {
        var source = JqObject.builder().put("a", 10L).put("b", 20L).build();
        var obj = JqObject.builder().put("a", 1L).putAll(source).build();
        // putAll replaces existing key "a" with source's value
        assertEquals(2, obj.size());
        assertEquals(JqNumber.of(10), obj.get("a"));
        assertEquals(JqNumber.of(20), obj.get("b"));
    }

    @Test
    void testBuilderLargeWithDuplicates() {
        // Past the indexed range: interleaved duplicates still replace in
        // place (last wins), size counts unique keys, order is first insertion
        var b = JqObject.builder();
        for (int i = 0; i < 100; i++) b.put("k" + (i % 50), (long) i);
        var obj = b.build();
        assertEquals(50, obj.size());
        for (int k = 0; k < 50; k++) {
            assertEquals(JqNumber.of(k + 50), obj.get("k" + k));
            assertEquals("k" + k, obj.keyAt(k));
        }
    }

    @Test
    void testBuilderUncheckedThenPutInterop() {
        // putUnchecked past the indexed range, then put() must still find
        // unchecked keys for replace and count new keys correctly
        var b = JqObject.builder();
        for (int i = 0; i < 40; i++) b.putUnchecked("u" + i, (long) i);
        b.put("u7", 700L);
        b.put("fresh", 1L);
        var obj = b.build();
        assertEquals(41, obj.size());
        assertEquals(JqNumber.of(700), obj.get("u7"));
        assertEquals(JqNumber.of(1), obj.get("fresh"));
        assertEquals(JqNumber.of(39), obj.get("u39"));
    }

    @Test
    void testBuilderPutAllLarge() {
        var map = new java.util.LinkedHashMap<String, JqValue>();
        for (int i = 0; i < 100; i++) map.put("m" + i, JqNumber.of(i));
        var obj = JqObject.builder().put("m0", 999L).putAll(map).build();
        assertEquals(100, obj.size());
        assertEquals(JqNumber.of(0), obj.get("m0"));
        assertEquals(JqNumber.of(99), obj.get("m99"));
    }

    @Test
    void testBuilderLargeFlatIndexResizesAndCollides() {
        var b = JqObject.builder();
        b.put("Aa", 1L).put("BB", 2L); // same String.hashCode
        for (int i = 0; i < 5000; i++) b.put("k" + i, (long) i);
        b.put("k2500", 7777L).put("Aa", 11L).put("BB", 22L).put("k0", 100L);
        var obj = b.build();
        assertEquals(5002, obj.size());
        assertEquals(JqNumber.of(11), obj.get("Aa"));
        assertEquals(JqNumber.of(22), obj.get("BB"));
        assertEquals(JqNumber.of(100), obj.get("k0"));
        assertEquals(JqNumber.of(7777), obj.get("k2500"));
        assertEquals(JqNumber.of(4999), obj.get("k4999"));
        assertEquals("Aa", obj.keyAt(0));
        assertEquals("BB", obj.keyAt(1));
        assertEquals("k4999", obj.keyAt(5001));
    }

    @Test
    void testBuilderUncheckedLargeThenPutInterop() {
        var b = JqObject.builder();
        for (int i = 0; i < 500; i++) b.putUnchecked("u" + i, (long) i);
        b.put("u250", 9999L);
        b.put("fresh", 1L);
        var obj = b.build();
        assertEquals(501, obj.size());
        assertEquals(JqNumber.of(9999), obj.get("u250"));
        assertEquals(JqNumber.of(1), obj.get("fresh"));
        assertEquals(JqNumber.of(499), obj.get("u499"));
    }

    // ========================================================================
    //  JqObject.Builder putObject/putArray tests
    // ========================================================================

    @Test
    void testBuilderPutObject() {
        // ClaudeSetup pattern: conditional nested object
        var commitTrailer = "claude";
        String prAttribution = null;

        var obj = JqObject.builder()
                .put("disableDeepLinkRegistration", "disable")
                .putObject("attribution", child -> {
                    if (commitTrailer != null) child.put("commit", commitTrailer);
                    if (prAttribution != null) child.put("pr", prAttribution);
                })
                .build();

        assertEquals("disable", obj.get("disableDeepLinkRegistration").stringValue());
        assertEquals("claude", obj.get("attribution").getField("commit").stringValue());
        assertTrue(obj.get("attribution").getField("pr").isNull());
    }

    @Test
    void testBuilderPutObjectEmpty() {
        var obj = JqObject.builder()
                .put("name", "test")
                .putObject("empty", child -> {})
                .build();
        assertEquals("{}", obj.get("empty").toJsonString());
    }

    @Test
    void testBuilderPutArray() {
        // IncusApi.removeDevice pattern: filtered copy into array
        var sourceProfiles = List.of("default", "custom", "gpu");

        var obj = JqObject.builder()
                .put("description", "my instance")
                .putArray("profiles", arr -> sourceProfiles.forEach(arr::add))
                .build();

        assertEquals("my instance", obj.get("description").stringValue());
        var profiles = obj.get("profiles");
        assertInstanceOf(JqArray.class, profiles);
        assertEquals(3, ((JqArray) profiles).size());
        assertEquals("default", profiles.getElement(0).stringValue());
        assertEquals("gpu", profiles.getElement(2).stringValue());
    }

    @Test
    void testBuilderPutArrayEmpty() {
        var obj = JqObject.builder()
                .putArray("items", arr -> {})
                .build();
        assertEquals("[]", obj.get("items").toJsonString());
    }

    @Test
    void testBuilderPutObjectNested() {
        // Two-level nesting
        var obj = JqObject.builder()
                .putObject("server", s -> {
                    s.put("host", "localhost");
                    s.put("port", 8080L);
                    s.putObject("tls", tls -> {
                        tls.put("enabled", true);
                        tls.put("cert", "/path/to/cert");
                    });
                })
                .build();

        assertEquals("localhost", obj.path("server").path("host").asString(""));
        assertTrue(obj.path("server").path("tls").path("enabled").asBoolean(false));
    }

    // ========================================================================
    //  JqObject.with() tests
    // ========================================================================

    @Test
    void testWithNewField() {
        var obj = JqObject.of("a", JqNumber.of(1));
        var obj2 = obj.with("b", JqNumber.of(2));
        // Original unchanged (immutability)
        assertEquals(1, obj.length());
        assertFalse(obj.has("b"));
        // New object has both fields
        assertEquals(2, obj2.length());
        assertEquals(JqNumber.of(1), obj2.get("a"));
        assertEquals(JqNumber.of(2), obj2.get("b"));
    }

    @Test
    void testWithReplaceField() {
        var obj = JqObject.builder()
                .put("a", 1L)
                .put("b", 2L)
                .put("c", 3L)
                .build();
        var obj2 = obj.with("b", JqNumber.of(99));
        assertEquals(3, obj2.length());
        assertEquals(JqNumber.of(99), obj2.get("b"));
        // Key order preserved: b stays in position 1
        assertEquals("{\"a\":1,\"b\":99,\"c\":3}", obj2.toJsonString());
        // Original unchanged
        assertEquals(JqNumber.of(2), obj.get("b"));
    }

    @Test
    void testWithOnEmpty() {
        var obj = JqObject.EMPTY.with("x", JqNumber.of(42));
        assertEquals(1, obj.length());
        assertEquals(JqNumber.of(42), obj.get("x"));
    }

    // ========================================================================
    //  JqObject.without() tests
    // ========================================================================

    @Test
    void testWithoutExistingKey() {
        var obj = JqObject.builder()
                .put("a", 1L)
                .put("b", 2L)
                .put("c", 3L)
                .build();
        var obj2 = obj.without("b");
        assertEquals(2, obj2.length());
        assertEquals("{\"a\":1,\"c\":3}", obj2.toJsonString());
        // Original unchanged
        assertEquals(3, obj.length());
    }

    @Test
    void testWithoutMissingKey() {
        var obj = JqObject.of("a", JqNumber.of(1));
        var obj2 = obj.without("missing");
        assertSame(obj, obj2); // no-op returns this
    }

    @Test
    void testWithoutLastField() {
        var obj = JqObject.of("a", JqNumber.of(1));
        var obj2 = obj.without("a");
        assertSame(JqObject.EMPTY, obj2);
    }

    @Test
    void testWithoutOnEmpty() {
        var obj = JqObject.EMPTY.without("anything");
        assertSame(JqObject.EMPTY, obj);
    }

    // ========================================================================
    //  JqObject.merge() tests
    // ========================================================================

    @Test
    void testMergeDisjointKeys() {
        var obj1 = JqObject.builder().put("a", 1L).put("b", 2L).build();
        var obj2 = JqObject.builder().put("c", 3L).put("d", 4L).build();
        var merged = obj1.merge(obj2);
        assertEquals(4, merged.length());
        assertEquals("{\"a\":1,\"b\":2,\"c\":3,\"d\":4}", merged.toJsonString());
    }

    @Test
    void testMergeOverlappingKeysPreservesPosition() {
        // jq semantics: {"a":1,"b":2} + {"b":3,"c":4} = {"a":1,"b":3,"c":4}
        var obj1 = JqObject.builder().put("a", 1L).put("b", 2L).build();
        var obj2 = JqObject.builder().put("b", 3L).put("c", 4L).build();
        var merged = obj1.merge(obj2);
        assertEquals(3, merged.length());
        assertEquals(JqNumber.of(3), merged.get("b"));
        // b retains its position from obj1 (index 1)
        assertEquals("{\"a\":1,\"b\":3,\"c\":4}", merged.toJsonString());
    }

    @Test
    void testMergeWithEmpty() {
        var obj = JqObject.of("a", JqNumber.of(1));
        assertSame(obj, obj.merge(JqObject.EMPTY));
        assertSame(obj, JqObject.EMPTY.merge(obj));
    }

    @Test
    void testMergeFullOverlap() {
        var obj1 = JqObject.builder().put("a", 1L).put("b", 2L).build();
        var obj2 = JqObject.builder().put("a", 10L).put("b", 20L).build();
        var merged = obj1.merge(obj2);
        assertEquals(2, merged.length());
        assertEquals("{\"a\":10,\"b\":20}", merged.toJsonString());
    }

    // ========================================================================
    //  JqObject convenience factories tests
    // ========================================================================

    @Test
    void testOfStringValue() {
        var obj = JqObject.of("key", "value");
        assertEquals(JqString.of("value"), obj.get("key"));
    }

    @Test
    void testOfLongValue() {
        var obj = JqObject.of("key", 42L);
        assertEquals(JqNumber.of(42), obj.get("key"));
    }

    @Test
    void testOfDoubleValue() {
        var obj = JqObject.of("key", 3.14);
        assertEquals(JqNumber.of(3.14), obj.get("key"));
    }

    // ========================================================================
    //  JqArray.with() and append() tests
    // ========================================================================

    @Test
    void testArrayWithReplace() {
        var arr = JqArray.of(JqNumber.of(1), JqNumber.of(2), JqNumber.of(3));
        var arr2 = arr.with(1, JqNumber.of(99));
        assertEquals("[1,99,3]", arr2.toJsonString());
        // Original unchanged
        assertEquals("[1,2,3]", arr.toJsonString());
    }

    @Test
    void testArrayWithNegativeIndex() {
        var arr = JqArray.of(JqNumber.of(1), JqNumber.of(2), JqNumber.of(3));
        var arr2 = arr.with(-1, JqNumber.of(99));
        assertEquals("[1,2,99]", arr2.toJsonString());
    }

    @Test
    void testArrayWithOutOfBounds() {
        var arr = JqArray.of(JqNumber.of(1));
        assertThrows(IndexOutOfBoundsException.class, () -> arr.with(5, JqNumber.of(99)));
        assertThrows(IndexOutOfBoundsException.class, () -> arr.with(-5, JqNumber.of(99)));
    }

    @Test
    void testArrayAppend() {
        var arr = JqArray.of(JqNumber.of(1), JqNumber.of(2));
        var arr2 = arr.append(JqNumber.of(3));
        assertEquals("[1,2,3]", arr2.toJsonString());
        // Original unchanged
        assertEquals("[1,2]", arr.toJsonString());
    }

    @Test
    void testArrayAppendToEmpty() {
        var arr = JqArray.EMPTY.append(JqNumber.of(42));
        assertEquals("[42]", arr.toJsonString());
    }

    // ========================================================================
    //  JqArray.ArrayBuilder tests
    // ========================================================================

    @Test
    void testArrayBuilderEmpty() {
        var arr = JqArray.arrayBuilder().build();
        assertSame(JqArray.EMPTY, arr);
    }

    @Test
    void testArrayBuilderPrimitives() {
        var arr = JqArray.arrayBuilder()
                .add("hello")
                .add(42L)
                .add(3.14)
                .add(true)
                .addNull()
                .build();
        assertEquals(5, arr.length());
        assertEquals("[\"hello\",42,3.14,true,null]", arr.toJsonString());
    }

    @Test
    void testArrayBuilderGrowsPastInitialCapacity() {
        var builder = JqArray.arrayBuilder(2);
        for (int i = 0; i < 50; i++) {
            builder.add((long) i);
        }
        var arr = builder.build();
        assertEquals(50, arr.length());
        assertEquals(JqNumber.of(0), arr.get(0));
        assertEquals(JqNumber.of(49), arr.get(49));
    }

    // ========================================================================
    //  JqValue convenience methods tests
    // ========================================================================

    @Test
    void testGetFieldOnObject() {
        var obj = JqObject.of("name", JqString.of("Alice"));
        assertEquals(JqString.of("Alice"), obj.getField("name"));
        assertEquals(JqNull.NULL, obj.getField("missing"));
    }

    @Test
    void testGetFieldOnNonObject() {
        // getField returns JqNull.NULL for non-objects (null-safe navigation)
        assertEquals(JqNull.NULL, JqNumber.of(42).getField("x"));
        assertEquals(JqNull.NULL, JqArray.EMPTY.getField("x"));
        assertEquals(JqNull.NULL, JqString.of("hi").getField("x"));
    }

    @Test
    void testWithFieldOnObject() {
        var obj = JqObject.of("a", JqNumber.of(1));
        JqValue obj2 = obj.withField("b", JqNumber.of(2));
        assertTrue(obj2.isObject());
        assertEquals(JqNumber.of(2), ((JqObject) obj2).get("b"));
    }

    @Test
    void testWithFieldOnNonObject() {
        assertThrows(JqTypeError.class, () -> JqNumber.of(42).withField("x", JqNull.NULL));
    }

    @Test
    void testGetElementOnArray() {
        var arr = JqArray.of(JqNumber.of(10), JqNumber.of(20));
        assertEquals(JqNumber.of(10), arr.getElement(0));
        assertEquals(JqNumber.of(20), arr.getElement(-1));
    }

    @Test
    void testGetElementOnNonArray() {
        // getElement returns JqNull.NULL for non-arrays (null-safe navigation)
        assertEquals(JqNull.NULL, JqNumber.of(42).getElement(0));
        assertEquals(JqNull.NULL, JqObject.EMPTY.getElement(0));
    }

    @Test
    void testWithElementOnArray() {
        var arr = JqArray.of(JqNumber.of(1), JqNumber.of(2));
        JqValue arr2 = arr.withElement(0, JqNumber.of(99));
        assertTrue(arr2.isArray());
        assertEquals(JqNumber.of(99), ((JqArray) arr2).get(0));
    }

    @Test
    void testWithElementOnNonArray() {
        assertThrows(JqTypeError.class, () -> JqObject.EMPTY.withElement(0, JqNull.NULL));
    }

    // ========================================================================
    //  Immutability verification
    // ========================================================================

    @Test
    void testObjectImmutableAfterWith() {
        var original = JqObject.builder().put("a", 1L).put("b", 2L).build();
        var modified = original.with("c", JqNumber.of(3));
        // Verify original is not affected
        assertEquals(2, original.length());
        assertFalse(original.has("c"));
        assertEquals(3, modified.length());
    }

    @Test
    void testObjectImmutableAfterWithout() {
        var original = JqObject.builder().put("a", 1L).put("b", 2L).build();
        var modified = original.without("a");
        assertEquals(2, original.length());
        assertTrue(original.has("a"));
        assertEquals(1, modified.length());
    }

    @Test
    void testObjectImmutableAfterMerge() {
        var obj1 = JqObject.of("a", JqNumber.of(1));
        var obj2 = JqObject.of("b", JqNumber.of(2));
        var merged = obj1.merge(obj2);
        assertEquals(1, obj1.length());
        assertEquals(1, obj2.length());
        assertEquals(2, merged.length());
    }

    @Test
    void testArrayImmutableAfterWith() {
        var original = JqArray.of(JqNumber.of(1), JqNumber.of(2));
        var modified = original.with(0, JqNumber.of(99));
        assertEquals(JqNumber.of(1), original.get(0));
        assertEquals(JqNumber.of(99), modified.get(0));
    }

    @Test
    void testArrayImmutableAfterAppend() {
        var original = JqArray.of(JqNumber.of(1));
        var modified = original.append(JqNumber.of(2));
        assertEquals(1, original.length());
        assertEquals(2, modified.length());
    }

    // ========================================================================
    //  Error handling and edge cases
    // ========================================================================

    @Test
    void testBuilderNullKeyThrows() {
        var builder = JqObject.builder();
        assertThrows(NullPointerException.class, () -> builder.put(null, JqNumber.of(1)));
    }

    @Test
    void testBuilderNullValueBecomesJqNull() {
        var obj = JqObject.builder().put("key", (JqValue) null).build();
        assertEquals(JqNull.NULL, obj.get("key"));
        assertEquals(1, obj.size());
    }

    @Test
    void testWithNullKeyThrows() {
        var obj = JqObject.of("a", JqNumber.of(1));
        assertThrows(NullPointerException.class, () -> obj.with(null, JqNumber.of(2)));
    }

    @Test
    void testWithNullValueThrows() {
        var obj = JqObject.of("a", JqNumber.of(1));
        assertThrows(NullPointerException.class, () -> obj.with("b", null));
    }

    @Test
    void testWithoutNullKeyThrows() {
        var obj = JqObject.of("a", JqNumber.of(1));
        assertThrows(NullPointerException.class, () -> obj.without(null));
    }

    @Test
    void testMergeWithSelf() {
        var obj = JqObject.builder().put("a", 1L).put("b", 2L).build();
        var merged = obj.merge(obj);
        assertEquals(obj, merged);
        assertEquals("{\"a\":1,\"b\":2}", merged.toJsonString());
    }

    @Test
    void testArrayWithNullValueThrows() {
        var arr = JqArray.of(JqNumber.of(1), JqNumber.of(2));
        assertThrows(NullPointerException.class, () -> arr.with(0, null));
    }

    @Test
    void testArrayAppendNullValueThrows() {
        var arr = JqArray.of(JqNumber.of(1));
        assertThrows(NullPointerException.class, () -> arr.append(null));
    }

    @Test
    void testArrayBuilderNullValueThrows() {
        var builder = JqArray.arrayBuilder();
        assertThrows(NullPointerException.class, () -> builder.add((JqValue) null));
    }

    @Test
    void testArrayWithOnEmptyThrows() {
        assertThrows(IndexOutOfBoundsException.class, () -> JqArray.EMPTY.with(0, JqNumber.of(1)));
    }

    @Test
    void testArrayWithNegativeOnSingleElement() {
        var arr = JqArray.of(JqNumber.of(42));
        // -1 on single element = index 0
        var arr2 = arr.with(-1, JqNumber.of(99));
        assertEquals("[99]", arr2.toJsonString());
    }

    @Test
    void testArrayWithNegativeTooLarge() {
        var arr = JqArray.of(JqNumber.of(1), JqNumber.of(2));
        // -3 on size-2 array = index -1 = out of bounds
        assertThrows(IndexOutOfBoundsException.class, () -> arr.with(-3, JqNumber.of(99)));
    }

    @Test
    void testGetFieldOnNull() {
        assertEquals(JqNull.NULL, JqNull.NULL.getField("x"));
    }

    @Test
    void testGetFieldOnBoolean() {
        assertEquals(JqNull.NULL, JqBoolean.TRUE.getField("x"));
    }

    @Test
    void testAsText() {
        assertEquals("hello", JqString.of("hello").asText());
        assertNull(JqNull.NULL.asText());
        assertEquals("42", JqNumber.of(42).asText());
        assertEquals("true", JqBoolean.TRUE.asText());
        assertEquals("[1,2]", JqArray.of(JqNumber.of(1), JqNumber.of(2)).asText());
    }

    @Test
    void testAsDisplayText() {
        // Issue #119: null -> default, containers -> "", else asText().
        assertEquals("d", JqNull.NULL.asDisplayText("d"));
        assertEquals("hi", JqString.of("hi").asDisplayText("d"));
        assertEquals("42", JqNumber.of(42).asDisplayText("d"));
        assertEquals("true", JqBoolean.TRUE.asDisplayText("d"));
        assertEquals("", JqArray.of(JqNumber.of(1)).asDisplayText("d"));
        assertEquals("", JqObject.of("a", JqNumber.of(1)).asDisplayText("d"));
    }

    @Test
    void testSize() {
        // Issue #119: Jackson JsonNode.size() semantics — total, never throws.
        assertEquals(2, JqValues.parse("{\"a\":1,\"b\":2}").size());
        assertEquals(3, JqValues.parse("[1,2,3]").size());
        assertEquals(0, JqObject.EMPTY.size());
        assertEquals(0, JqArray.EMPTY.size());
        assertEquals(0, JqString.of("hello").size());
        assertEquals(0, JqNumber.of(42).size());
        assertEquals(0, JqBoolean.TRUE.size());
        assertEquals(0, JqNull.NULL.size());
    }

    @Test
    void testPathText() {
        // Issue #118: missing/null -> default, containers -> "" (Jackson asText),
        // scalars follow asText(default).
        var doc = JqValues.parse(
                "{\"s\":\"hi\",\"n\":42,\"b\":true,\"nil\":null,\"arr\":[1],\"obj\":{\"k\":1}}");
        assertEquals("hi", doc.pathText("s", "d"));
        assertEquals("d", doc.pathText("missing", "d"));
        assertEquals("d", doc.pathText("nil", "d"));
        assertEquals("", doc.pathText("arr", "d"));
        assertEquals("", doc.pathText("obj", "d"));
        assertEquals("d", doc.pathText("n", "d"));
        assertEquals("d", doc.pathText("b", "d"));
        // Non-object receivers behave like a missing key ...
        assertEquals("d", JqNumber.of(1).pathText("s", "d"));
        assertEquals("d", JqArray.of(JqNumber.of(1)).pathText("s", "d"));
        // ... including the null receiver
        assertEquals("d", JqNull.NULL.pathText("s", "d"));
    }

    @Test
    void testPathBoolean() {
        var doc = JqValues.parse("{\"b\":true,\"s\":\"yes\",\"n\":1,\"nil\":null}");
        assertTrue(doc.pathBoolean("b", false));
        // Only a real boolean counts: strings/numbers/null/missing yield the default
        assertTrue(doc.pathBoolean("s", true));
        assertFalse(doc.pathBoolean("s", false));
        assertFalse(doc.pathBoolean("n", false));
        assertTrue(doc.pathBoolean("nil", true));
        assertFalse(doc.pathBoolean("missing", false));
        assertTrue(JqNumber.of(1).pathBoolean("b", true));
    }

    @Test
    void testPathLong() {
        var doc = JqValues.parse("{\"n\":42,\"s\":\"42\",\"nil\":null}");
        assertEquals(42L, doc.pathLong("n", -1L));
        assertEquals(-1L, doc.pathLong("s", -1L));
        assertEquals(-1L, doc.pathLong("nil", -1L));
        assertEquals(-1L, doc.pathLong("missing", -1L));
    }

    @Test
    void testPathInt() {
        var doc = JqValues.parse("{\"n\":42,\"big\":3000000000,\"nil\":null}");
        assertEquals(42, doc.pathInt("n", -1));
        assertEquals((int) 3000000000L, doc.pathInt("big", -1));
        assertEquals(-1, doc.pathInt("nil", -1));
        assertEquals(-1, doc.pathInt("missing", -1));
    }

    @Test
    void testIntValue() {
        assertEquals(42, JqNumber.of(42).intValue());
        assertEquals(3, JqNumber.of(3.7).intValue());
        assertThrows(JqTypeError.class, () -> JqString.of("x").intValue());
    }

    @Test
    void testIsEmpty() {
        assertTrue(JqNull.NULL.isEmpty());
        assertTrue(JqArray.EMPTY.isEmpty());
        assertTrue(JqObject.EMPTY.isEmpty());
        assertTrue(JqString.of("").isEmpty());
        assertFalse(JqArray.of(JqNumber.of(1)).isEmpty());
        assertFalse(JqObject.of("a", JqNumber.of(1)).isEmpty());
        assertFalse(JqString.of("x").isEmpty());
        assertFalse(JqNumber.of(0).isEmpty());
        assertFalse(JqBoolean.FALSE.isEmpty());
    }

    @Test
    void testArraySizeFirstLast() {
        var arr = JqArray.of(JqNumber.of(10), JqNumber.of(20), JqNumber.of(30));
        assertEquals(3, arr.size());
        assertEquals(JqNumber.of(10), arr.first());
        assertEquals(JqNumber.of(30), arr.last());
        // Empty
        assertEquals(0, JqArray.EMPTY.size());
        assertEquals(JqNull.NULL, JqArray.EMPTY.first());
        assertEquals(JqNull.NULL, JqArray.EMPTY.last());
    }

    @Test
    void testIsContainerAndScalar() {
        assertTrue(JqArray.EMPTY.isContainer());
        assertTrue(JqObject.EMPTY.isContainer());
        assertFalse(JqNull.NULL.isContainer());
        assertFalse(JqNumber.of(1).isContainer());
        assertFalse(JqString.of("x").isContainer());
        assertFalse(JqBoolean.TRUE.isContainer());
        // isScalar is the inverse
        assertTrue(JqNull.NULL.isScalar());
        assertTrue(JqNumber.of(1).isScalar());
        assertFalse(JqArray.EMPTY.isScalar());
        assertFalse(JqObject.EMPTY.isScalar());
    }

    @Test
    void testArrayIterable() {
        var arr = JqArray.of(JqNumber.of(1), JqNumber.of(2), JqNumber.of(3));
        int sum = 0;
        for (JqValue v : arr) {
            sum += ((JqNumber) v).intValue();
        }
        assertEquals(6, sum);
    }

    @Test
    void testArrayStream() {
        var arr = JqArray.of(JqNumber.of(1), JqNumber.of(2), JqNumber.of(3));
        long count = arr.stream().filter(v -> v instanceof JqNumber n && n.longValue() > 1).count();
        assertEquals(2, count);
    }

    @Test
    void testObjectKeysValuesEntries() {
        var obj = JqObject.builder().put("a", 1L).put("b", 2L).build();
        assertEquals(java.util.Set.of("a", "b"), obj.keys());
        assertEquals(2, obj.values().size());
        assertEquals(2, obj.entries().size());
    }

    @Test
    void testObjectSize() {
        assertEquals(0, JqObject.EMPTY.size());
        assertEquals(2, JqObject.builder().put("a", 1L).put("b", 2L).build().size());
    }

    @Test
    void testTryDouble() {
        // From JqNumber
        assertEquals(42.0, JqNumber.of(42).tryDouble());
        assertEquals(3.14, JqNumber.of(3.14).tryDouble());
        // From numeric JqString
        assertEquals(42.0, JqString.of("42").tryDouble());
        assertEquals(3.14, JqString.of("3.14").tryDouble());
        assertEquals(-1.5, JqString.of("-1.5").tryDouble());
        // From non-numeric JqString
        assertNull(JqString.of("hello").tryDouble());
        assertNull(JqString.of("").tryDouble());
        // From other types
        assertNull(JqNull.NULL.tryDouble());
        assertNull(JqBoolean.TRUE.tryDouble());
        assertNull(JqArray.EMPTY.tryDouble());
        assertNull(JqObject.EMPTY.tryDouble());
    }

    @Test
    void testTryLong() {
        // From JqNumber (integral)
        assertEquals(Long.valueOf(42), JqNumber.of(42).tryLong());
        assertEquals(Long.valueOf(-1), JqNumber.of(-1).tryLong());
        // From JqNumber (non-integral — truncates)
        assertEquals(Long.valueOf(3), JqNumber.of(3.7).tryLong());
        // From numeric JqString
        assertEquals(Long.valueOf(42), JqString.of("42").tryLong());
        assertEquals(Long.valueOf(-100), JqString.of("-100").tryLong());
        // From non-integer string
        assertNull(JqString.of("3.14").tryLong());
        assertNull(JqString.of("hello").tryLong());
        assertNull(JqString.of("").tryLong());
        // From other types
        assertNull(JqNull.NULL.tryLong());
        assertNull(JqBoolean.TRUE.tryLong());
        assertNull(JqArray.EMPTY.tryLong());
        assertNull(JqObject.EMPTY.tryLong());
    }

    @Test
    void testTryInt() {
        // From JqNumber (integral)
        assertEquals(Integer.valueOf(42), JqNumber.of(42).tryInt());
        assertEquals(Integer.valueOf(-1), JqNumber.of(-1).tryInt());
        // From JqNumber (non-integral — truncates)
        assertEquals(Integer.valueOf(3), JqNumber.of(3.7).tryInt());
        // From numeric JqString
        assertEquals(Integer.valueOf(42), JqString.of("42").tryInt());
        assertEquals(Integer.valueOf(-100), JqString.of("-100").tryInt());
        // From non-integer string
        assertNull(JqString.of("3.14").tryInt());
        assertNull(JqString.of("hello").tryInt());
        assertNull(JqString.of("").tryInt());
        // From other types
        assertNull(JqNull.NULL.tryInt());
        assertNull(JqBoolean.TRUE.tryInt());
    }

    @Test
    void testForEachOnObject() {
        var obj = JqObject.builder().put("a", 1L).put("b", 2L).put("c", 3L).build();
        var keys = new java.util.ArrayList<String>();
        var vals = new java.util.ArrayList<Long>();
        obj.forEach((k, v) -> { keys.add(k); vals.add(v.longValue()); });
        assertEquals(List.of("a", "b", "c"), keys);
        assertEquals(List.of(1L, 2L, 3L), vals);
    }

    @Test
    void testForEachOnEmptyObject() {
        var keys = new java.util.ArrayList<String>();
        JqObject.EMPTY.forEach((k, v) -> keys.add(k));
        assertTrue(keys.isEmpty());
    }

    @Test
    void testAtJsonPointer() {
        var json = JqValues.parse("{\"a\":{\"b\":[{\"c\":42},{\"c\":99}]}}");
        // Deep navigation
        assertEquals(JqNumber.of(42), json.at("/a/b/0/c"));
        assertEquals(JqNumber.of(99), json.at("/a/b/1/c"));
        // Missing path
        assertEquals(JqNull.NULL, json.at("/a/x/y"));
        assertEquals(JqNull.NULL, json.at("/a/b/99"));
        // Empty pointer returns self (RFC 6901: "" references whole document)
        assertSame(json, json.at(""));
        // "/" references the empty-string key (RFC 6901 section 5)
        assertEquals(JqNull.NULL, json.at("/"));  // no "" key in this object
    }

    @Test
    void testAtWithEscapedTokens() {
        // RFC 6901: ~0 = ~, ~1 = /
        var json = JqValues.parse("{\"a/b\":{\"c~d\":42}}");
        assertEquals(JqNumber.of(42), json.at("/a~1b/c~0d"));
    }

    @Test
    void testAtOnArray() {
        var json = JqValues.parse("[[1,2],[3,4]]");
        assertEquals(JqNumber.of(3), json.at("/1/0"));
    }

    @Test
    void testRequiredString() {
        var obj = JqObject.of("name", JqString.of("Alice"));
        assertEquals(JqString.of("Alice"), obj.required("name"));
        assertThrows(JqTypeError.class, () -> obj.required("missing"));
    }

    @Test
    void testRequiredInt() {
        var arr = JqArray.of(JqNumber.of(10), JqNumber.of(20));
        assertEquals(JqNumber.of(10), arr.required(0));
        assertEquals(JqNumber.of(20), arr.required(1));
        assertThrows(JqTypeError.class, () -> arr.required(5));
        assertThrows(JqTypeError.class, () -> JqObject.EMPTY.required(0));
    }

    @Test
    void testIsIntegralNumber() {
        assertTrue(JqNumber.of(42).isIntegralNumber());
        assertFalse(JqNumber.of(3.14).isIntegralNumber());
        assertFalse(JqString.of("42").isIntegralNumber());
        assertFalse(JqNull.NULL.isIntegralNumber());
    }

    @Test
    void testIsFloatingPointNumber() {
        assertFalse(JqNumber.of(42).isFloatingPointNumber());
        assertTrue(JqNumber.of(3.14).isFloatingPointNumber());
        assertFalse(JqString.of("3.14").isFloatingPointNumber());
        assertFalse(JqNull.NULL.isFloatingPointNumber());
    }

    // ========================================================================
    //  Serialization round-trip tests (issue #34)
    // ========================================================================

    @Test
    void testSerializationNull() throws Exception {
        assertSame(JqNull.NULL, roundTripSerialize(JqNull.NULL));
    }

    @Test
    void testSerializationBooleans() throws Exception {
        assertSame(JqBoolean.TRUE, roundTripSerialize(JqBoolean.TRUE));
        assertSame(JqBoolean.FALSE, roundTripSerialize(JqBoolean.FALSE));
    }

    @Test
    void testSerializationCachedNumber() throws Exception {
        JqNumber original = JqNumber.of(42);
        JqNumber deserialized = (JqNumber) roundTripSerialize(original);
        assertSame(original, deserialized, "Cached numbers should preserve identity");
    }

    @Test
    void testSerializationLargeNumber() throws Exception {
        JqNumber original = JqNumber.of(999999L);
        JqNumber deserialized = (JqNumber) roundTripSerialize(original);
        assertEquals(original, deserialized);
        assertEquals(999999L, deserialized.longValue());
    }

    @Test
    void testSerializationDouble() throws Exception {
        JqNumber original = JqNumber.of(3.14);
        JqNumber deserialized = (JqNumber) roundTripSerialize(original);
        assertEquals(3.14, deserialized.doubleValue());
    }

    @Test
    void testSerializationString() throws Exception {
        JqString original = JqString.of("hello world");
        JqString deserialized = (JqString) roundTripSerialize(original);
        assertEquals("hello world", deserialized.stringValue());
    }

    @Test
    void testSerializationDeferredString() throws Exception {
        // Parse creates deferred strings — verify they survive serialization
        JqValue parsed = JqValues.parse("{\"name\":\"Alice\"}");
        JqValue deserialized = roundTripSerialize(parsed);
        assertEquals("Alice", deserialized.getField("name").stringValue());
    }

    @Test
    void testSerializationArray() throws Exception {
        JqArray original = JqArray.of(JqNumber.of(1), JqString.of("two"), JqBoolean.TRUE);
        JqArray deserialized = (JqArray) roundTripSerialize(original);
        assertEquals(3, deserialized.size());
        assertEquals(JqNumber.of(1), deserialized.get(0));
        assertEquals(JqString.of("two"), deserialized.get(1));
        assertSame(JqBoolean.TRUE, deserialized.get(2));
    }

    @Test
    void testSerializationObject() throws Exception {
        JqObject original = JqObject.builder().put("name", "Alice").put("age", 30L).build();
        JqObject deserialized = (JqObject) roundTripSerialize(original);
        assertEquals(2, deserialized.size());
        assertEquals(JqString.of("Alice"), deserialized.get("name"));
        assertEquals(JqNumber.of(30), deserialized.get("age"));
        // Verify insertion order preserved
        assertEquals("{\"name\":\"Alice\",\"age\":30}", deserialized.toJsonString());
    }

    @Test
    void testSerializationLargeObjectHashIndex() throws Exception {
        // Object with >32 keys — verifies hash index is rebuilt after deserialization
        var builder = JqObject.builder(40);
        for (int i = 0; i < 40; i++) builder.put("field_" + i, (long) i);
        JqObject original = builder.build();
        JqObject deserialized = (JqObject) roundTripSerialize(original);
        assertEquals(40, deserialized.size());
        for (int i = 0; i < 40; i++) {
            assertEquals(JqNumber.of(i), deserialized.get("field_" + i));
        }
    }

    @Test
    void testSerializationMapBackedObject() throws Exception {
        // Map-backed object (simulates lazy adapter) — verifies conversion to array-backed
        var map = new java.util.LinkedHashMap<String, JqValue>();
        map.put("x", JqNumber.of(1));
        map.put("y", JqNumber.of(2));
        JqObject original = JqObject.ofTrusted((java.util.Map<String, JqValue>) map);
        JqObject deserialized = (JqObject) roundTripSerialize(original);
        assertEquals(2, deserialized.size());
        assertEquals(JqNumber.of(1), deserialized.get("x"));
        assertEquals(JqNumber.of(2), deserialized.get("y"));
    }

    @Test
    void testSerializationNestedDocument() throws Exception {
        JqValue original = JqValues.parse(
                "{\"users\":[{\"name\":\"Alice\",\"scores\":[1,2,3]},{\"name\":\"Bob\",\"scores\":[4,5]}],\"active\":true}");
        JqValue deserialized = roundTripSerialize(original);
        assertEquals(original.toJsonString(), deserialized.toJsonString());
        assertEquals(original, deserialized);
    }

    @Test
    void testSerializationEmptyContainers() throws Exception {
        assertSame(JqObject.EMPTY, ((JqObject) roundTripSerialize(JqObject.EMPTY)));
        // JqArray.EMPTY may not preserve identity (no readResolve for EMPTY), but should be equal
        JqArray emptyArr = (JqArray) roundTripSerialize(JqArray.EMPTY);
        assertEquals(0, emptyArr.size());
    }

    private static JqValue roundTripSerialize(JqValue value) throws Exception {
        var baos = new java.io.ByteArrayOutputStream();
        try (var oos = new java.io.ObjectOutputStream(baos)) {
            oos.writeObject(value);
        }
        try (var ois = new java.io.ObjectInputStream(new java.io.ByteArrayInputStream(baos.toByteArray()))) {
            return (JqValue) ois.readObject();
        }
    }

    // ========================================================================
    //  JqValues.parse(InputStream) tests
    // ========================================================================

    @Test
    void testParseInputStream() throws Exception {
        String json = "{\"name\":\"Alice\",\"age\":30}";
        var stream = new java.io.ByteArrayInputStream(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        JqValue result = JqValues.parse(stream);
        assertEquals(JqString.of("Alice"), result.getField("name"));
        assertEquals(JqNumber.of(30), result.getField("age"));
    }

    @Test
    void testParseInputStreamEmpty() throws Exception {
        var stream = new java.io.ByteArrayInputStream("null".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(JqNull.NULL, JqValues.parse(stream));
    }

    // ========================================================================
    //  JqValues.parseStrict() tests (issue #127)
    // ========================================================================

    @Test
    void testParseStrictRejectsMalformed() {
        String[] bad = {"[1,]", "[1,,2]", "[,]", "<html>502 Bad Gateway</html>", "not json at all",
                "{\"items\":[{\"name\":\"a\"},{\"name\":\"b\"}", "{\"items\":[{\"name\":\"a\"},",
                "{\"a\":", "tru", "nul", "nan", "-", "01", "NaN", "Infinity", "-Infinity",
                "{\"a\":1}}", "[1 2]", "{\"a\" 1}", "\"\\x\"", "\"\\u12\"", "1.", ".5", "1e", "[1,2"};
        for (String s : bad) {
            assertThrows(IllegalArgumentException.class, () -> JqValues.parseStrict(s), "strict accepted: " + s);
            assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseStrict(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    "strict bytes accepted: " + s);
        }
    }

    @Test
    void testParseStrictAcceptsValidEdgeCases() {
        String[] good = {"0", "-0", "0.5", "3.14", "-2.5e3", "1E+3", "[]", "{}", "  [1, 2]  ",
                "\"\\u0041\"", "\"\\\\\\/\\b\\f\\n\\r\\t\\\"\"", "true", "false", "null",
                "9223372036854775807", "{\"a\":1}"};
        for (String s : good) {
            String expected = JqValues.parse(s).toJsonString();
            assertEquals(expected, JqValues.parseStrict(s).toJsonString(), "strict diverged: " + s);
            assertEquals(expected, JqValues.parseStrict(
                    s.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toJsonString(),
                    "strict bytes diverged: " + s);
        }
    }

    @Test
    void testParseStaysLenient() {
        // parse() keeps its lenient contract; strictness is opt-in via parseStrict
        assertEquals("[1,0]", JqValues.parse("[1,]").toJsonString());
        assertEquals("0", JqValues.parse("<html>").toJsonString());
        assertEquals(JqNull.NULL, JqValues.parse("not json"));
        assertEquals(1L, JqValues.parse("01").longValue());
        assertEquals("{\"a\":null}", JqValues.parse("{\"a\":").toJsonString());
    }

    @Test
    void testParseRejectsSingleQuotedStrings() {
        // Issue #166: single quotes must throw, never silently misparse
        // into garbage numbers (lenient tolerance elsewhere is unchanged).
        String[] bad = {"['uno','dos']", "['uno']", "{'foo':'bar'}", "{\"k\":'v'}", "'x'"};
        for (String s : bad) {
            assertThrows(IllegalArgumentException.class, () -> JqValues.parse(s), "lenient accepted: " + s);
            assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parse(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    "lenient bytes accepted: " + s);
        }
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parse("['uno','dos']"));
        assertTrue(e.getMessage().contains("Single-quoted"), e.getMessage());
    }

    @Test
    void testParseStrictErrorCarriesPosition() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("[1,]"));
        assertTrue(e.getMessage().contains("column 4"), e.getMessage());
        IllegalArgumentException e2 = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("{\"a\":1}}"));
        assertTrue(e2.getMessage().contains("column"), e2.getMessage());
    }

    @Test
    void testParseStrictEmptyStaysNull() {
        // Unchanged contract (fromjson compat): empty input is null, not an error
        assertEquals(JqNull.NULL, JqValues.parseStrict(""));
        assertEquals(JqNull.NULL, JqValues.parseStrict("   "));
    }

    // ---- Malformed UTF-8 handling (issue #131) ----

    private static byte[] latin1(String s) {
        return s.getBytes(java.nio.charset.Charset.forName("ISO-8859-1"));
    }

    @Test
    void testParseStrictBytesRejectsMalformedUtf8() {
        byte[] bad = latin1("{\"name\":\"caf\u00e9\"}");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(bad));
        assertTrue(e.getMessage().contains("UTF-8"), e.getMessage());
        assertTrue(e.getMessage().contains("line 1"), e.getMessage());
    }

    @Test
    void testParseStrictBytesReportsSecondLine() {
        byte[] bad = latin1("{\"a\":1,\n\"b\":\"caf\u00e9\"}");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(bad));
        assertTrue(e.getMessage().contains("line 2"), e.getMessage());
    }

    @Test
    void testParseBytesKeepsReplacementDefault() {
        // Lenient contract: malformed bytes replace, never throw
        JqValue v = JqValues.parse(latin1("{\"name\":\"caf\u00e9\"}"));
        assertEquals("caf\uFFFD", v.getField("name").stringValue());
    }

    @Test
    void testParseStrictBytesAcceptsValidMultibyte() {
        String json = "{\"name\":\"caf\u00e9 \uD83D\uDE00\"}";
        byte[] bytes = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(json, JqValues.parseStrict(bytes).toJsonString());
    }

    // ---- Duplicate keys in parseStrict (issue #132) ----

    @Test
    void testParseStrictRejectsDuplicateKeys() {
        String[] bad = {"{\"status\":\"Running\",\"status\":\"Frozen\"}",
                "{\"a\":{\"x\":1,\"x\":2}}",
                "{\"a\":1,\"b\":2,\"a\":3}"};
        for (String s : bad) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseStrict(s), "strict accepted dups: " + s);
            assertTrue(e.getMessage().contains("uplicate key"), e.getMessage());
            assertTrue(e.getMessage().contains("column"), e.getMessage());
            assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseStrict(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    "strict bytes accepted dups: " + s);
        }
    }

    // ---- Signed zero and beyond-long integers (issue #145) ----

    @Test
    void parsePreservesNegativeZero() {
        JqNumber negZero = (JqNumber) JqValues.parseStrict("-0");
        assertTrue(negZero.isNegativeZero());
        assertFalse(((JqNumber) JqValues.parseStrict("0")).isNegativeZero());
        assertFalse(JqNumber.of(0).isNegativeZero());
        assertFalse(JqNumber.of(0.0).isNegativeZero());
        // Decimal spellings preserve too.
        assertTrue(((JqNumber) JqValues.parseStrict("-0.0")).isNegativeZero());
    }

    @Test
    void negativeZeroRendersSigned() {
        assertEquals("-0", JqValues.parseStrict("-0").toJsonString());
        assertEquals("-0", JqValues.parseStrict("-0.0").toJsonString());
        assertEquals("0", JqValues.parseStrict("0").toJsonString());
        // Value round-trips hold (text normalizes like other scale forms).
        assertEquals(JqValues.parseStrict("-0"), JqValues.parseStrict(
                JqValues.parseStrict("-0.0").toJsonString()));
    }

    @Test
    void negativeZeroEqualsZero() {
        // jq numeric equality: -0.0 == +0 across every representation.
        assertEquals(JqNumber.of(0), JqValues.parseStrict("-0"));
        assertEquals(JqValues.parseStrict("-0"), JqNumber.of(0));
        assertEquals(JqValues.parseStrict("-0").hashCode(), JqNumber.of(0).hashCode());
        assertNotEquals(JqValues.parseStrict("-0"), JqNumber.of(1));
    }

    @Test
    void toJavaObjectPreservesNegativeZero() {
        assertEquals(Double.valueOf(-0.0), JqValues.parseStrict("-0").toJavaObject());
        assertEquals(Long.valueOf(0), JqValues.parseStrict("0").toJavaObject());
        assertEquals(Double.valueOf(3.14), JqValues.parseStrict("3.14").toJavaObject());
    }

    @Test
    void toJavaObjectKeepsBeyondLongExact() {
        // BigDecimal-backed integrals beyond long must not wrap through longValue().
        assertEquals(new BigInteger("18446744073709551615"),
                JqValues.parseStrict("18446744073709551615").toJavaObject());
        assertEquals(new BigInteger("-9223372036854775809"),
                JqValues.parseStrict("-9223372036854775809").toJavaObject());
        // Long range still yields Long.
        assertEquals(Long.valueOf(Long.MAX_VALUE),
                JqValues.parseStrict("9223372036854775807").toJavaObject());
    }

    @Test
    void ofNumberKeepsBigIntegerExact() {
        assertEquals(new BigInteger("18446744073709551615"),
                JqNumber.of(new BigInteger("18446744073709551615")).toJavaObject());
    }

    // ---- Float-literal shape (issue #147) ----

    @Test
    void floatLexedTrueForFloatSpellings() {
        for (String doc : new String[]{"100.0", "1E5", "1e20", "-0", "-0.0", "0.5", "3.14"}) {
            assertTrue(((JqNumber) JqValues.parseStrict(doc)).isFloatLexed(), doc);
            assertTrue(((JqNumber) JqValues.parseStrict(
                    doc.getBytes(StandardCharsets.UTF_8))).isFloatLexed(), doc);
        }
    }

    @Test
    void floatLexedFalseOtherwise() {
        for (String doc : new String[]{"100", "-5", "0", "18446744073709551615",
                "123456789012345678901234567890"}) {
            assertFalse(((JqNumber) JqValues.parseStrict(doc)).isFloatLexed(), doc);
        }
        // Programmatic construction carries no provenance.
        assertFalse(JqNumber.of(1.5).isFloatLexed());
        assertFalse(JqNumber.of(100L).isFloatLexed());
        assertFalse(JqNumber.of(-0.0).isFloatLexed());
    }

    @Test
    void floatLexedChangesNothingElse() {
        // Metadata only: equality, hash, rendering, and toJavaObject ignore it.
        assertEquals(JqValues.parseStrict("100"), JqValues.parseStrict("100.0"));
        assertEquals(JqValues.parseStrict("100").hashCode(),
                JqValues.parseStrict("100.0").hashCode());
        assertEquals("100", JqValues.parseStrict("100.0").toJsonString());
        assertEquals(Long.valueOf(100), JqValues.parseStrict("100.0").toJavaObject());
    }

    @Test
    void floatLexedAdapterRecipe() {
        // The serde-style rule the flag exists for: float-lexed binds Double,
        // everything else follows the integral rule (Long, or BigInteger
        // beyond long — never a wrapped long).
        for (String doc : new String[]{"100.0", "1e20", "-0"}) {
            JqNumber n = (JqNumber) JqValues.parseStrict(doc);
            assertTrue(n.isFloatLexed(), doc);
            assertInstanceOf(Double.class, n.doubleValue(), doc);
        }
        JqNumber i = (JqNumber) JqValues.parseStrict("100");
        assertFalse(i.isFloatLexed());
        assertEquals(Long.valueOf(100), i.toJavaObject());
        JqNumber u = (JqNumber) JqValues.parseStrict("18446744073709551615");
        assertFalse(u.isFloatLexed());
        assertEquals(new BigInteger("18446744073709551615"), u.toJavaObject());
    }

    @Test
    void testParseStrictDuplicateKeyPosition() {
        // Second "status" starts at column 21 (1-based)
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("{\"status\":\"Running\",\"status\":\"Frozen\"}"));
        assertTrue(e.getMessage().contains("\"status\""), e.getMessage());
        assertTrue(e.getMessage().contains("column 21"), e.getMessage());
    }

    @Test
    void testParseLenientKeepsDuplicateKeys() {
        // Unchanged contract: lenient parse keeps both entries (documented)
        assertEquals("{\"status\":\"Running\",\"status\":\"Frozen\"}",
                JqValues.parse("{\"status\":\"Running\",\"status\":\"Frozen\"}").toJsonString());
    }

    // ---- Configurable strict-parse options (issue #144) ----

    private static String nestedArrays(int depth) {
        return "[".repeat(depth) + "]".repeat(depth);
    }

    private static String nestedObjects(int depth) {
        return "{\"a\":".repeat(depth) + "1" + "}".repeat(depth);
    }

    @Test
    void strictOptionsDefaultsUnchanged() {
        // Defaults cap strict nesting at 1000, strip BOMs, and allow NULs.
        assertEquals(1000, ParseOptions.defaults().maxDepth());
        assertEquals(nestedArrays(200),
                JqValues.parseStrict(nestedArrays(200), ParseOptions.defaults()).toJsonString());
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, '[', ']'};
        assertEquals("[]", JqValues.parseStrict(bom, ParseOptions.defaults()).toJsonString());
        assertEquals("[]",
                JqValues.parseStrict("\uFEFF[]", ParseOptions.defaults()).toJsonString());
        assertEquals(JqValues.parse("\"a\0b\""),
                JqValues.parseStrict("\"a\0b\"", ParseOptions.defaults()));
    }

    @Test
    void strictOptionsDefaultDepthIsSafe() {
        assertEquals(1000, ParseOptions.defaults().maxDepth());
        assertEquals(nestedArrays(1000), JqValues.parseStrict(nestedArrays(1000)).toJsonString());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(nestedArrays(1001)));
        assertTrue(e.getMessage().contains("depth"), e.getMessage());
    }

    @Test
    void strictOptionsMaxDepthBoundary() {
        // maxDepth is the maximum tolerated nesting: 128 binds, 129 throws.
        ParseOptions opts = ParseOptions.defaults().withMaxDepth(128);
        assertEquals(nestedArrays(128), JqValues.parseStrict(nestedArrays(128), opts).toJsonString());
        assertEquals(nestedObjects(128), JqValues.parseStrict(nestedObjects(128), opts).toJsonString());
        IllegalArgumentException array = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(nestedArrays(129), opts));
        assertTrue(array.getMessage().contains("depth"), array.getMessage());
        IllegalArgumentException object = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(nestedObjects(129), opts));
        assertTrue(object.getMessage().contains("depth"), object.getMessage());
        // Same through the byte[] entry point.
        IllegalArgumentException bytes = assertThrows(IllegalArgumentException.class, () -> JqValues.parseStrict(
                nestedArrays(129).getBytes(StandardCharsets.UTF_8), opts));
        assertTrue(bytes.getMessage().contains("depth"), bytes.getMessage());
    }

    @Test
    void strictOptionsInvalidMaxDepthFailsFast() {
        assertThrows(IllegalArgumentException.class, () -> ParseOptions.defaults().withMaxDepth(0));
        assertThrows(IllegalArgumentException.class, () -> ParseOptions.defaults().withMaxDepth(-5));
        assertThrows(NullPointerException.class,
                () -> ParseOptions.defaults().withBomPolicy(null));
        assertThrows(NullPointerException.class,
                () -> ParseOptions.defaults().withNulPolicy(null));
        assertThrows(NullPointerException.class,
                () -> ParseOptions.defaults().withLoneSurrogatePolicy(null));
    }

    @Test
    void strictOptionsDefaultsIsSingletonAndNoOpWithReturnsSame() {
        ParseOptions d = ParseOptions.defaults();
        assertSame(d, ParseOptions.defaults());
        assertSame(d, d.withMaxDepth(d.maxDepth()));
        assertSame(d, d.withBomPolicy(d.bomPolicy()));
        assertSame(d, d.withNulPolicy(d.nulPolicy()));
        assertSame(d, d.withDuplicatePolicy(d.duplicatePolicy()));
        assertSame(d, d.withLoneSurrogatePolicy(d.loneSurrogatePolicy()));
        assertNotSame(d, d.withMaxDepth(64));
    }

    @Test
    void strictOptionsBomRejected() {
        ParseOptions reject = ParseOptions.defaults().withBomPolicy(ParseOptions.BomPolicy.REJECT);
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, '[', ']'};
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(bom, reject));
        assertTrue(e.getMessage().contains("BOM"), e.getMessage());
        assertTrue(e.getMessage().contains("column"), e.getMessage());
        IllegalArgumentException s = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("\uFEFF[]", reject));
        assertTrue(s.getMessage().contains("BOM"), s.getMessage());
        // BOM-only input rejects too (nothing left to parse either way).
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(bom, reject));
    }

    @Test
    void strictOptionsNulRejected() {
        ParseOptions reject = ParseOptions.defaults().withNulPolicy(ParseOptions.NulPolicy.REJECT);
        for (String doc : new String[]{"\"a\0b\"", "[1, \0 2]", "{\"\0k\":1}", "12\0"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseStrict(doc, reject), "NUL accepted: " + doc);
            assertTrue(e.getMessage().contains("NUL"), e.getMessage());
            assertTrue(e.getMessage().contains("column"), e.getMessage());
            IllegalArgumentException b = assertThrows(IllegalArgumentException.class, () -> JqValues.parseStrict(
                    doc.getBytes(StandardCharsets.UTF_8), reject), "NUL bytes accepted: " + doc);
            assertTrue(b.getMessage().contains("NUL"), b.getMessage());
            assertTrue(b.getMessage().contains("column"), b.getMessage());
        }
    }

    @Test
    void strictOptionsEscapedNulStaysLegal() {
        // "\u0000" is six ASCII chars — no raw NUL — so it binds under REJECT.
        ParseOptions reject = ParseOptions.defaults().withNulPolicy(ParseOptions.NulPolicy.REJECT);
        assertEquals(JqValues.parse("\"\\u0000\""),
                JqValues.parseStrict("\"\\u0000\"", reject));
        assertEquals(JqValues.parse("\"\\u0000\""), JqValues.parseStrict(
                "\"\\u0000\"".getBytes(StandardCharsets.UTF_8), reject));
    }

    @Test
    void strictOptionsLenientUnaffected() {
        // Lenient parse takes no options: deep nesting and NULs still bind.
        assertEquals(nestedArrays(200), JqValues.parse(nestedArrays(200)).toJsonString());
        assertEquals(JqValues.parse("\"a\0b\""), JqValues.parse("\"a\0b\""));
    }

    // ---- Lone surrogates in strict mode (issue #146) ----

    @Test
    void strictRejectsLoneLeadingSurrogate() {
        for (String doc : new String[]{"[\"\\uD800\"]", "[\"\\uD83DABC\"]", "[\"\\uD83D\"]"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseStrict(doc), "accepted lone leading: " + doc);
            assertTrue(e.getMessage().contains("urrogate"), e.getMessage());
            assertTrue(e.getMessage().contains("column"), e.getMessage());
            assertThrows(IllegalArgumentException.class, () -> JqValues.parseStrict(
                    doc.getBytes(StandardCharsets.UTF_8)), "bytes accepted: " + doc);
        }
    }

    @Test
    void strictRejectsLoneTrailingSurrogate() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("[\"\\uDC00\"]"));
        assertTrue(e.getMessage().contains("urrogate"), e.getMessage());
        assertTrue(e.getMessage().contains("column"), e.getMessage());
    }

    @Test
    void strictRejectsSurrogateInKey() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("{\"\\uD800\":1}"));
        assertTrue(e.getMessage().contains("urrogate"), e.getMessage());
    }

    @Test
    void strictAcceptsPairedSurrogates() {
        // 😀 round-trips through the pair escape.
        assertEquals(JqValues.parse("[\"\\uD83D\\uDE00\"]"),
                JqValues.parseStrict("[\"\\uD83D\\uDE00\"]"));
        assertEquals(JqValues.parse("[\"\\uD83D\\uDE00\"]"), JqValues.parseStrict(
                "[\"\\uD83D\\uDE00\"]".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void strictRejectsTruncatedPairEscape() {
        // A cut-off second escape is malformed hex, not a pairing issue.
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("[\"\\uD83D\\uDE0\"]"));
        assertTrue(e.getMessage().contains("\\u escape"), e.getMessage());
    }

    @Test
    void lenientKeepsLoneSurrogates() {
        // Lenient mode skips escape validation entirely (unchanged contract).
        assertDoesNotThrow(() -> JqValues.parse("[\"\\uD800\"]"));
        assertDoesNotThrow(() -> JqValues.parse("[\"\\uD800\"]".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void strictSignalsInvalidOnlyAsIAE() {
        // Pinned umbrella: no malformed document escapes strict parsing as
        // anything but IllegalArgumentException — adapters catch-umbrella
        // instead of matching messages. Fixed seed: deterministic.
        java.util.Random rnd = new java.util.Random(0xC0FFEE);
        String[] seeds = {"{\"a\":[1,2,{\"b\":null}]}", "\"\\uD83D\\uDE00\"",
                "[1e30,{\"x\":\"y\"}]", "{\"k\":\"v\"}"};
        for (String seed : seeds) {
            for (int i = 0; i < 250; i++) {
                byte[] bytes = seed.getBytes(StandardCharsets.UTF_8);
                int cuts = 1 + rnd.nextInt(3);
                for (int m = 0; m < cuts; m++) {
                    bytes[rnd.nextInt(bytes.length)] = (byte) rnd.nextInt(256);
                }
                byte[] input = bytes;
                try {
                    JqValues.parseStrict(input);
                } catch (IllegalArgumentException expected) {
                    // The documented invalid-document signal.
                } catch (RuntimeException e) {
                    fail("non-IAE from strict parse of mutated input: " + e);
                }
                if (rnd.nextBoolean()) {
                    input = java.util.Arrays.copyOf(input, rnd.nextInt(input.length + 1));
                    try {
                        JqValues.parseStrict(input);
                    } catch (IllegalArgumentException expected) {
                    } catch (RuntimeException e) {
                        fail("non-IAE from strict parse of truncated input: " + e);
                    }
                }
                String text = new String(bytes, StandardCharsets.UTF_8);
                try {
                    JqValues.parseStrict(text);
                } catch (IllegalArgumentException expected) {
                } catch (RuntimeException e) {
                    fail("non-IAE from strict string parse: " + e);
                }
                // Char-level mutations reach lone surrogates that byte
                // decoding would replace (no exception from the decoder).
                char[] chars = seed.toCharArray();
                for (int m = 0; m < 1 + rnd.nextInt(3); m++) {
                    chars[rnd.nextInt(chars.length)] = (char) rnd.nextInt(0xE000);
                }
                try {
                    JqValues.parseStrict(new String(chars));
                } catch (IllegalArgumentException expected) {
                } catch (RuntimeException e) {
                    fail("non-IAE from strict char-mutated parse: " + e);
                }
            }
        }
    }

    // ---- Duplicate-key policy for strict parsing (issue #148) ----

    private static ParseOptions keepLast() {
        return ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
    }

    @Test
    void strictKeepLastWinsWithFirstSeenOrder() {
        assertEquals("{\"a\":3,\"b\":2}", JqValues.parseStrict(
                "{\"a\":1,\"b\":2,\"a\":3}", keepLast()).toJsonString());
        assertEquals("{\"a\":3,\"b\":2}", JqValues.parseStrict(
                "{\"a\":1,\"b\":2,\"a\":3}".getBytes(StandardCharsets.UTF_8), keepLast())
                .toJsonString());
    }

    @Test
    void strictKeepLastNestedAndRepeated() {
        assertEquals("{\"x\":{\"a\":2},\"a\":0}", JqValues.parseStrict(
                "{\"x\":{\"a\":1,\"a\":2},\"a\":0}", keepLast()).toJsonString());
        assertEquals("{\"a\":3}", JqValues.parseStrict(
                "{\"a\":1,\"a\":2,\"a\":3}", keepLast()).toJsonString());
    }

    @Test
    void strictKeepLastNullCounts() {
        // Explicit nulls overwrite and are overwritten like any value.
        assertEquals("{\"a\":1}", JqValues.parseStrict(
                "{\"a\":null,\"a\":1}", keepLast()).toJsonString());
        assertEquals("{\"a\":null}", JqValues.parseStrict(
                "{\"a\":1,\"a\":null}", keepLast()).toJsonString());
    }

    @Test
    void strictKeepLastAcrossShapes() {
        assertEquals("{\"a\":{\"x\":1}}", JqValues.parseStrict(
                "{\"a\":[1],\"a\":{\"x\":1}}", keepLast()).toJsonString());
        // Escaped keys resolve before comparison, like the reject path.
        assertEquals("{\"a\":2}", JqValues.parseStrict(
                "{\"\\u0061\":1,\"a\":2}", keepLast()).toJsonString());
    }

    @Test
    void strictWideObjectDuplicatesAcrossDetectionRanges() {
        // 12 distinct keys with duplicates in the early, boundary, and late
        // ranges, plus an escaped-vs-raw pair. Pins KEEP_LAST first-seen
        // order and last-value-wins however duplicates are detected.
        // (Lenient output resolves escapes, so the escaped key renders raw.)
        String doc = "{\"k0\":0,\"k1\":1,\"k2\":2,\"k3\":3,\"k4\":4,\"k5\":5,"
                + "\"k6\":6,\"k7\":7,\"k8\":8,\"k9\":9,\"k10\":10,\"k11\":11,"
                + "\"k2\":\"dup-early\",\"k8\":\"dup-boundary\",\"k11\":\"dup-late\","
                + "\"k0\":\"dup-first\",\"\\u006b2\":\"dup-escaped\"}";
        assertEquals("{\"k0\":\"dup-first\",\"k1\":1,\"k2\":\"dup-escaped\",\"k3\":3,"
                + "\"k4\":4,\"k5\":5,\"k6\":6,\"k7\":7,\"k8\":\"dup-boundary\","
                + "\"k9\":9,\"k10\":10,\"k11\":\"dup-late\"}",
                JqValues.parseStrict(doc, keepLast()).toJsonString());
        assertEquals("{\"k0\":0,\"k1\":1,\"k2\":2,\"k3\":3,\"k4\":4,\"k5\":5,"
                + "\"k6\":6,\"k7\":7,\"k8\":8,\"k9\":9,\"k10\":10,\"k11\":11,"
                + "\"k2\":\"dup-early\",\"k8\":\"dup-boundary\",\"k11\":\"dup-late\","
                + "\"k0\":\"dup-first\",\"k2\":\"dup-escaped\"}",
                JqValues.parse(doc).toJsonString());
    }

    @Test
    void strictRejectWideObjectDuplicate() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(
                        "{\"k0\":0,\"k1\":1,\"k2\":2,\"k3\":3,\"k4\":4,\"k5\":5,"
                        + "\"k6\":6,\"k7\":7,\"k8\":8,\"k9\":9,\"k10\":10,\"k11\":11,"
                        + "\"k8\":12}"));
        assertTrue(e.getMessage().contains("uplicate key"), e.getMessage());
    }

    @Test
    void strictNestedWideObjectsIsolateTables() {
        // A 40-key inner object nested under a 40-key outer key: the inner
        // duplicate must report (depth separation — the inner table must
        // not see outer keys), and KEEP_LAST renders both levels.
        StringBuilder inner = new StringBuilder("{");
        for (int i = 0; i < 40; i++) {
            if (i > 0) inner.append(',');
            inner.append("\"n").append(i).append("\":").append(i);
        }
        inner.append(",\"n5\":\"dup-inner\"}");
        StringBuilder doc = new StringBuilder("{");
        for (int i = 0; i < 40; i++) {
            if (i > 0) doc.append(',');
            doc.append("\"k").append(i).append("\":");
            doc.append(i == 20 ? inner : String.valueOf(i));
        }
        doc.append('}');
        StringBuilder expectedInner = new StringBuilder("{");
        for (int i = 0; i < 40; i++) {
            if (i > 0) expectedInner.append(',');
            expectedInner.append("\"n").append(i).append("\":");
            expectedInner.append(i == 5 ? "\"dup-inner\"" : String.valueOf(i));
        }
        expectedInner.append('}');
        StringBuilder expected = new StringBuilder("{");
        for (int i = 0; i < 40; i++) {
            if (i > 0) expected.append(',');
            expected.append("\"k").append(i).append("\":");
            expected.append(i == 20 ? expectedInner : String.valueOf(i));
        }
        expected.append('}');
        assertEquals(expected.toString(),
                JqValues.parseStrict(doc.toString(), keepLast()).toJsonString());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(doc.toString()));
        assertTrue(e.getMessage().contains("\"n5\""), e.getMessage());
    }

    @Test
    void strictHugeObjectDuplicatesAcrossResizes() {        // 400 distinct keys force several table resizes past promotion;
        // duplicates (raw, first, escaped) still honor KEEP_LAST order,
        // and REJECT still reports the first duplicate.
        StringBuilder doc = new StringBuilder("{");
        for (int i = 0; i < 400; i++) {
            if (i > 0) doc.append(',');
            doc.append("\"k").append(i).append("\":").append(i);
        }
        doc.append(",\"k350\":\"dup-late\",\"k0\":\"dup-first\",\"\\u006b399\":\"dup-escaped\"}");
        StringBuilder expected = new StringBuilder("{");
        for (int i = 0; i < 400; i++) {
            if (i > 0) expected.append(',');
            expected.append("\"k").append(i).append("\":");
            if (i == 0) expected.append("\"dup-first\"");
            else if (i == 350) expected.append("\"dup-late\"");
            else if (i == 399) expected.append("\"dup-escaped\"");
            else expected.append(i);
        }
        expected.append('}');
        assertEquals(expected.toString(),
                JqValues.parseStrict(doc.toString(), keepLast()).toJsonString());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(doc.toString()));
        assertTrue(e.getMessage().contains("\"k350\""), e.getMessage());
    }

    @Test
    void strictDuplicatesPastPromotionStayOrdered() {        // 40 distinct keys force HashSet promotion; duplicates past the
        // promotion point (raw, boundary, and escaped) still honor KEEP_LAST
        // first-seen order, and REJECT still reports the first duplicate.
        StringBuilder doc = new StringBuilder("{");
        for (int i = 0; i < 40; i++) {
            if (i > 0) doc.append(',');
            doc.append("\"k").append(i).append("\":").append(i);
        }
        doc.append(",\"k35\":\"dup-late\",\"k0\":\"dup-first\",\"\\u006b39\":\"dup-escaped\"}");
        StringBuilder expected = new StringBuilder("{");
        for (int i = 0; i < 40; i++) {
            if (i > 0) expected.append(',');
            expected.append("\"k").append(i).append("\":");
            if (i == 0) expected.append("\"dup-first\"");
            else if (i == 35) expected.append("\"dup-late\"");
            else if (i == 39) expected.append("\"dup-escaped\"");
            else expected.append(i);
        }
        expected.append('}');
        assertEquals(expected.toString(),
                JqValues.parseStrict(doc.toString(), keepLast()).toJsonString());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(doc.toString()));
        assertTrue(e.getMessage().contains("\"k35\""), e.getMessage());
    }

    @Test
    void strictKeepLastEndingAtEightKeysOwnsItsValues() {
        // Eight unique keys plus a duplicate grows scratch, but the final
        // count stays 8. The completed object must keep its own values even
        // when a later wide sibling reuses the same scratch depth.
        String first = "{\"a\":1,\"b\":2,\"c\":3,\"d\":4,\"e\":5,\"f\":6,\"g\":7,\"h\":8,\"a\":9}";
        String second = "{\"a\":10,\"b\":20,\"c\":30,\"d\":40,\"e\":50,\"f\":60,\"g\":70,\"h\":80,\"i\":90}";
        assertEquals("{\"a\":9,\"b\":2,\"c\":3,\"d\":4,\"e\":5,\"f\":6,\"g\":7,\"h\":8}",
                JqValues.parseStrict(first, keepLast()).toJsonString());
        assertEquals("[{\"a\":9,\"b\":2,\"c\":3,\"d\":4,\"e\":5,\"f\":6,\"g\":7,\"h\":8},"
                + "{\"a\":10,\"b\":20,\"c\":30,\"d\":40,\"e\":50,\"f\":60,\"g\":70,\"h\":80,\"i\":90}]",
                JqValues.parseStrict("[" + first + "," + second + "]", keepLast()).toJsonString());
    }

    @Test
    void strictRejectDefaultUnchanged() {
        // REJECT stays the default with the same error text and positions.
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("{\"a\":1,\"a\":2}"));
        assertTrue(e.getMessage().contains("uplicate key"), e.getMessage());
        assertTrue(e.getMessage().contains("column 8"), e.getMessage());
        IllegalArgumentException explicit = assertThrows(IllegalArgumentException.class, () -> JqValues.parseStrict(
                "{\"a\":1,\"a\":2}", ParseOptions.defaults()
                        .withDuplicatePolicy(ParseOptions.DuplicatePolicy.REJECT)));
        assertTrue(explicit.getMessage().contains("uplicate key"), explicit.getMessage());
    }

    @Test
    void strictKeepLastInvalidPolicyFailsFast() {
        assertThrows(NullPointerException.class,
                () -> ParseOptions.defaults().withDuplicatePolicy(null));
    }

    // ---- Duplicate policy TRUST_UNIQUE + schema-shape exemption (#194) ----

    private static ParseOptions trustUnique() {
        return ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
    }

    @Test
    void trustUniqueKeepsBothLikeLenient() {
        // Opt-in only: duplicate detection skipped, both entries survive
        // exactly as lenient parsing keeps them (first wins on lookup).
        String doc = "{\"status\":\"Running\",\"status\":\"Frozen\"}";
        assertEquals(JqValues.parse(doc).toJsonString(),
                JqValues.parseStrict(doc, trustUnique()).toJsonString());
        assertEquals("{\"status\":\"Running\",\"status\":\"Frozen\"}",
                JqValues.parseStrict(doc, trustUnique()).toJsonString());
    }

    @Test
    void trustUniqueNestedDuplicatesKept() {
        String doc = "{\"a\":{\"x\":1,\"x\":2},\"a\":0}";
        assertEquals(JqValues.parse(doc).toJsonString(),
                JqValues.parseStrict(doc, trustUnique()).toJsonString());
    }

    @Test
    void exemptRepeatedObjectsStillReject() {
        // The first objects admit the shape; the duplicate in the third
        // must still throw with the key and position.
        String doc = "[{\"a\":1,\"b\":2},{\"a\":1,\"b\":2},{\"a\":1,\"a\":2}]";
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(doc));
        assertTrue(e.getMessage().contains("\"a\""), e.getMessage());
        assertTrue(e.getMessage().contains("column"), e.getMessage());
    }

    @Test
    void exemptRepeatedObjectsKeepLast() {
        String doc = "[{\"a\":1,\"b\":2},{\"a\":1,\"b\":2},{\"a\":1,\"b\":2,\"a\":3}]";
        assertEquals("[{\"a\":1,\"b\":2},{\"a\":1,\"b\":2},{\"a\":3,\"b\":2}]",
                JqValues.parseStrict(doc, keepLast()).toJsonString());
    }

    @Test
    void exemptLateDivergencePastPromotion() {
        // Forty identical 40-key objects admit the shape; the duplicate at
        // key 35 of the next diverges past the linear range with no table
        // yet built, forcing late promotion. Must still throw naming k35.
        StringBuilder obj = new StringBuilder("{");
        for (int i = 0; i < 40; i++) {
            if (i > 0) obj.append(',');
            obj.append("\"k").append(i).append("\":").append(i);
        }
        obj.append('}');
        StringBuilder doc = new StringBuilder("[");
        for (int i = 0; i < 40; i++) {
            if (i > 0) doc.append(',');
            doc.append(obj);
        }
        doc.append(",{\"k0\":0");
        for (int i = 1; i < 40; i++) doc.append(",\"k").append(i).append("\":").append(i);
        doc.append(",\"k35\":\"dup\"}]");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(doc.toString()));
        assertTrue(e.getMessage().contains("\"k35\""), e.getMessage());
    }

    @Test
    void exemptLateDivergencePastDefaultTableCapacity() {
        // 140-key exempt object followed by a 140-key object diverging at key
        // 135: late promotion must size the duplicate table past 128 slots.
        StringBuilder first = new StringBuilder("{");
        StringBuilder second = new StringBuilder("{");
        for (int i = 0; i < 140; i++) {
            if (i > 0) { first.append(','); second.append(','); }
            first.append("\"k").append(i).append("\":").append(i);
            second.append("\"k").append(i == 135 ? "alt" : i).append("\":").append(i);
        }
        first.append('}');
        String cleanDoc = "[" + first + "," + second + "}]";
        JqArray arr = (JqArray) JqValues.parseStrict(cleanDoc);
        assertEquals(2, arr.size());
        assertEquals(140, ((JqObject) arr.get(1)).size());

        String dupDoc = "[" + first + "," + second + ",\"k10\":999}]";
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(dupDoc));
        assertTrue(e.getMessage().contains("\"k10\""), e.getMessage());
    }

    @Test
    void exemptNestedSameNames() {
        // Same key names at different depths: exemption is per object, so
        // the inner duplicate still throws.
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("{\"x\":{\"a\":1},\"y\":{\"a\":1},\"z\":{\"a\":1,\"a\":2}}"));
        assertTrue(e.getMessage().contains("\"a\""), e.getMessage());
    }

    @Test
    void exemptEscapedKeyDiverges() {
        // Escaped keys are not reference-identical to the admitted shape,
        // so they fall back to full tracking and the duplicate throws.
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("[{\"a\":1},{\"\\u0061\":1,\"\\u0061\":2}]"));
        assertTrue(e.getMessage().contains("\"a\""), e.getMessage());
    }

    // ---- Instance reuse on repeated schemas (issue #195) ----

    @Test
    void repeatedSchemaKeysAreIdenticalInstances() {
        // Contract the #195 fast path relies on: interning returns the
        // canonical instance per content, so repeated schemas share key
        // references and byte-equal input must resolve identically.
        var first = (JqObject) JqValues.parseStrict("{\"a\":1,\"b\":2}");
        var second = (JqObject) JqValues.parseStrict("{\"a\":3,\"b\":4}");
        assertSame(first.keyAt(0), second.keyAt(0));
        assertSame(first.keyAt(1), second.keyAt(1));
    }

    @Test
    void escapedSpellingDecodesToCanonicalInstance() {
        // Different bytes, same content: must still reach the canonical
        // instance (slow path), never a decoded duplicate.
        var raw = (JqObject) JqValues.parseStrict("{\"a\":1}");
        var escaped = (JqObject) JqValues.parseStrict("{\"\\u0061\":2}");
        assertSame(raw.keyAt(0), escaped.keyAt(0));
    }

    @Test
    void nonUniformKeysFallBackToDistinctInstances() {
        // Sanity anchor: different contents are never identical, so a
        // shape fast path can rely on byte inequality implying fallback.
        var obj = (JqObject) JqValues.parseStrict("{\"a\":1,\"b\":2}");
        assertNotSame(obj.keyAt(0), obj.keyAt(1));
    }

    // ---- Caller-compiled key schemas, opt-in (#1 exploration) ----

    private static CompiledKeys abSchema() {
        return CompiledKeys.of("a", "b");
    }

    @Test
    void schemaHitResolvesIdenticalInstances() {
        var schema = abSchema();
        var v = JqValues.parseStrict("{\"a\":1,\"b\":2}".getBytes(StandardCharsets.UTF_8),
                ParseOptions.defaults(), schema);
        assertEquals("{\"a\":1,\"b\":2}", v.toJsonString());
        var obj = (JqObject) v;
        assertSame(schema.keys[0], obj.keyAt(0));
        assertSame(schema.keys[1], obj.keyAt(1));
    }

    @Test
    void schemaMismatchFallsBackSilently() {
        var schema = abSchema();
        // Wrong order, extra key, fewer keys: full path, same values.
        assertEquals("{\"b\":2,\"a\":1}",
                JqValues.parseStrict("{\"b\":2,\"a\":1}".getBytes(StandardCharsets.UTF_8),
                        ParseOptions.defaults(), schema).toJsonString());
        assertEquals("{\"a\":1,\"b\":2,\"c\":3}",
                JqValues.parseStrict("{\"a\":1,\"b\":2,\"c\":3}".getBytes(StandardCharsets.UTF_8),
                        ParseOptions.defaults(), schema).toJsonString());
        assertEquals("{\"a\":1}",
                JqValues.parseStrict("{\"a\":1}".getBytes(StandardCharsets.UTF_8),
                        ParseOptions.defaults(), schema).toJsonString());
    }

    @Test
    void schemaEscapedKeysFallBackToCanonical() {
        var schema = abSchema();
        var v = JqValues.parseStrict("{\"\\u0061\":1,\"b\":2}".getBytes(StandardCharsets.UTF_8),
                ParseOptions.defaults(), schema);
        assertEquals("{\"a\":1,\"b\":2}", v.toJsonString());
        assertSame(schema.keys[0], ((JqObject) v).keyAt(0));
    }

    @Test
    void schemaWithEscapableCharactersInCompiledKeysFallsBackSafely() {
        var schema = CompiledKeys.of("a\\b", "c\"d", "e\nf");
        var v = JqValues.parseStrict("{\"a\\\\b\":1,\"c\\\"d\":2,\"e\\nf\":3}".getBytes(StandardCharsets.UTF_8),
                ParseOptions.defaults(), schema);
        var obj = (JqObject) v;
        assertEquals(1, obj.get("a\\b").intValue());
        assertEquals(2, obj.get("c\"d").intValue());
        assertEquals(3, obj.get("e\nf").intValue());
        assertSame(schema.keys[0], obj.keyAt(0));
        // Schema with '\\' must fall back so invalid JSON escapes still fail in strict mode
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("{\"a\\x\":1}".getBytes(StandardCharsets.UTF_8),
                        ParseOptions.defaults(), CompiledKeys.of("a\\x")));
    }

    @Test
    void schemaDuplicatesStillThrow() {
        var schema = abSchema();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("{\"a\":1,\"a\":2}".getBytes(StandardCharsets.UTF_8),
                        ParseOptions.defaults(), schema));
        assertTrue(e.getMessage().contains("\"a\""), e.getMessage());
    }

    @Test
    void schemaKeepLastStillOverwrites() {
        var schema = abSchema();
        assertEquals("{\"a\":3,\"b\":2}",
                JqValues.parseStrict("{\"a\":1,\"b\":2,\"a\":3}".getBytes(StandardCharsets.UTF_8),
                        ParseOptions.defaults().withDuplicatePolicy(
                                ParseOptions.DuplicatePolicy.KEEP_LAST),
                        schema).toJsonString());
    }

    @Test
    void schemaNullBehavesLikeToday() {
        // Explicit null schema is today's behavior, byte-identical.
        assertEquals("{\"a\":1,\"b\":2}",
                JqValues.parseStrict("{\"a\":1,\"b\":2}".getBytes(StandardCharsets.UTF_8),
                        ParseOptions.defaults(), null).toJsonString());
    }

    @Test
    void schemaShapeHandlesKeyLengthsUtf8EmptyAndSpaced() {
        // Empty (tl=3), <=5B (tl<=8), 6..13B (tl=9..16), >13B (tl>16), multi-byte UTF-8.
        var schema = CompiledKeys.of(
                "", "a", "abcde", "abcdef", "abcdefghijklm", "abcdefghijklmn", "caf\u00e9", "\uD83D\uDE00");
        assertNotNull(schema.shape);
        String compact = "{\"\":0,\"a\":1,\"abcde\":2,\"abcdef\":3,\"abcdefghijklm\":4,"
                + "\"abcdefghijklmn\":5,\"caf\u00e9\":6,\"\uD83D\uDE00\":7}";
        String spaced = " { \"\" : 0 , \"a\" : 1 , \"abcde\" : 2 , \"abcdef\" : 3 , "
                + "\"abcdefghijklm\" : 4 , \"abcdefghijklmn\" : 5 , \"caf\u00e9\" : 6 , \"\uD83D\uDE00\" : 7 } ";
        for (String doc : new String[]{compact, spaced}) {
            byte[] bytes = doc.getBytes(StandardCharsets.UTF_8);
            JqValue expected = JqValues.parseStrict(bytes, ParseOptions.defaults(), null);
            JqObject actual = (JqObject) JqValues.parseStrict(bytes, ParseOptions.defaults(), schema);
            assertEquals(expected, actual);
            assertEquals(expected.toJsonString(), actual.toJsonString());
            for (int i = 0; i < schema.size(); i++) {
                assertSame(schema.keys[i], actual.keyAt(i));
            }
        }
        // Tiny (< 8 bytes total) object hitting matchShapeAtKey0Short
        var tinySchema = CompiledKeys.of("a");
        assertNotNull(tinySchema.shape);
        byte[] tiny = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);
        JqObject tinyObj = (JqObject) JqValues.parseStrict(tiny, ParseOptions.defaults(), tinySchema);
        assertEquals(1, tinyObj.get("a").intValue());
        assertSame(tinySchema.keys[0], tinyObj.keyAt(0));
    }

    @Test
    void schemaWithDuplicateKeysEnforcesDuplicatePolicy() {
        var dupSmall = CompiledKeys.of("a", "a");
        assertNull(dupSmall.shape);

        String[] wideKeys = new String[12];
        for (int i = 0; i < 11; i++) wideKeys[i] = "k" + i;
        wideKeys[11] = "k0";
        var dupWide = CompiledKeys.of(wideKeys);
        assertNull(dupWide.shape);

        byte[] dupDoc = "{\"a\":1,\"a\":2}".getBytes(StandardCharsets.UTF_8);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(dupDoc, ParseOptions.defaults(), dupSmall));
        assertTrue(e.getMessage().contains("\"a\""), e.getMessage());

        ParseOptions keepLast = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        assertEquals("{\"a\":2}", JqValues.parseStrict(dupDoc, keepLast, dupSmall).toJsonString());

        ParseOptions trustUnique = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        assertEquals(JqValues.parseStrict(dupDoc, trustUnique, null).toJsonString(),
                JqValues.parseStrict(dupDoc, trustUnique, dupSmall).toJsonString());
    }

    @Test
    void schemaBoundaryCountsAndLateDuplicateDivergence() {
        // Empty schema
        var empty = CompiledKeys.of();
        assertNull(empty.shape);
        assertEquals("{\"a\":1}", JqValues.parseStrict(
                "{\"a\":1}".getBytes(StandardCharsets.UTF_8), ParseOptions.defaults(), empty).toJsonString());

        // > MAX_SPECULATIVE_KEYS (256)
        String[] keys257 = new String[257];
        for (int i = 0; i < 257; i++) keys257[i] = "f" + i;
        var overMax = CompiledKeys.of(keys257);
        assertNull(overMax.shape);

        // 36 unique keys (> DUP_LINEAR_MAX=32) with a trailing 37th duplicate key
        String[] keys36 = new String[36];
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < 36; i++) {
            keys36[i] = "k" + i;
            if (i > 0) sb.append(',');
            sb.append('"').append(keys36[i]).append("\":").append(i);
        }
        String valid36 = sb + "}";
        String dup37 = sb + ",\"k0\":99}";
        var schema36 = CompiledKeys.of(keys36);
        assertNotNull(schema36.shape);

        byte[] validBytes = valid36.getBytes(StandardCharsets.UTF_8);
        assertEquals(JqValues.parseStrict(validBytes),
                JqValues.parseStrict(validBytes, ParseOptions.defaults(), schema36));

        byte[] dupBytes = dup37.getBytes(StandardCharsets.UTF_8);
        IllegalArgumentException dupErr = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(dupBytes, ParseOptions.defaults(), schema36));
        assertTrue(dupErr.getMessage().contains("\"k0\""), dupErr.getMessage());

        ParseOptions keepLast = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        JqObject kept = (JqObject) JqValues.parseStrict(dupBytes, keepLast, schema36);
        assertEquals(36, kept.size());
        assertEquals(99, kept.get("k0").intValue());
    }

    @Test
    void schemaNestedShapesNonPlainTrailingKeysAndImmutability() {
        var schema = CompiledKeys.of("id", "meta", "flag");
        assertNotNull(schema.shape);
        // Repeated nested objects (including one sharing key 0 "id") promote into ReaderAux.shapeCache.
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < 8; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"id\":").append(i)
                    .append(",\"meta\":{\"id\":").append(i * 10).append(",\"tag\":\"t").append(i).append("\"}")
                    .append(",\"flag\":").append((i & 1) == 0).append('}');
        }
        sb.append(']');
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        JqArray expected = (JqArray) JqValues.parseStrict(bytes, ParseOptions.defaults(), null);
        JqArray actual = (JqArray) JqValues.parseStrict(bytes, ParseOptions.defaults(), schema);
        assertEquals(expected, actual);
        for (int i = 0; i < actual.size(); i++) {
            JqObject obj = (JqObject) actual.get(i);
            assertSame(schema.keys[0], obj.keyAt(0));
            assertSame(schema.keys[1], obj.keyAt(1));
            assertSame(schema.keys[2], obj.keyAt(2));
        }
        // Shared CompiledKeys.shape must remain immutable across parses.
        assertFalse(schema.shape.sharedKey0);

        // Non-plain key (escape / unpaired surrogate) at index > 0 keeps KeyShape for prefix and falls back safely.
        var mixedEsc = CompiledKeys.of("a", "b\\c", "d");
        assertNotNull(mixedEsc.shape);
        byte[] escDoc = "{\"a\":1,\"b\\\\c\":2,\"d\":3}".getBytes(StandardCharsets.UTF_8);
        JqObject escObj = (JqObject) JqValues.parseStrict(escDoc, ParseOptions.defaults(), mixedEsc);
        assertEquals(2, escObj.get("b\\c").intValue());
        assertSame(mixedEsc.keys[0], escObj.keyAt(0));
        assertSame(mixedEsc.keys[1], escObj.keyAt(1));

        var mixedSurr = CompiledKeys.of("a", "\uD800-tail");
        assertNotNull(mixedSurr.shape);
        byte[] qDoc = "{\"a\":1,\"?-tail\":2}".getBytes(StandardCharsets.UTF_8);
        JqObject qObj = (JqObject) JqValues.parseStrict(qDoc, ParseOptions.defaults(), mixedSurr);
        assertEquals(java.util.Set.of("a", "?-tail"), qObj.keys());
    }

    @Test
    void schemaStrictErrorParityWithNullSchema() {
        var schema = abSchema();
        String[] badDocs = {
                "{\"a\":1", "{\"a\":1,}", "{\"a\" 1}", "{\"a\":1 \"b\":2}",
                "{123:1}", "{\"a\":1,\"b\":2,}", "{\"a\":1,\"b\":2,\"a\":3}"
        };
        for (String doc : badDocs) {
            byte[] bytes = doc.getBytes(StandardCharsets.UTF_8);
            IllegalArgumentException expected = assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseStrict(bytes, ParseOptions.defaults(), null));
            IllegalArgumentException actual = assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseStrict(bytes, ParseOptions.defaults(), schema));
            assertEquals(expected.getMessage(), actual.getMessage(), "error mismatch for: " + doc);
        }
    }

    @Test
    void schemaConcurrentSharedReuseAcrossThreads() throws Exception {
        var schema = CompiledKeys.of("id", "name", "nested", "active");
        assertNotNull(schema.shape);
        byte[] matchDoc = ("{\"id\":1,\"name\":\"ok\",\"nested\":{\"id\":2,\"sub\":\"x\"},\"active\":true}")
                .getBytes(StandardCharsets.UTF_8);
        byte[] mismatchDoc = ("{\"active\":false,\"id\":9,\"extra\":3,\"name\":\"diff\"}")
                .getBytes(StandardCharsets.UTF_8);
        JqValue expectedMatch = JqValues.parseStrict(matchDoc);
        JqValue expectedMismatch = JqValues.parseStrict(mismatchDoc);

        int threads = 4;
        var barrier = new java.util.concurrent.CyclicBarrier(threads);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    barrier.await(30, java.util.concurrent.TimeUnit.SECONDS);
                    for (int i = 0; i < 2000; i++) {
                        JqValue v1 = JqValues.parseStrict(matchDoc, ParseOptions.defaults(), schema);
                        assertEquals(expectedMatch, v1);
                        JqValue v2 = JqValues.parseStrict(mismatchDoc, ParseOptions.defaults(), schema);
                        assertEquals(expectedMismatch, v2);
                    }
                    return null;
                }));
            }
            for (var f : futures) {
                f.get(30, java.util.concurrent.TimeUnit.SECONDS);
            }
            assertFalse(schema.shape.sharedKey0);
        } finally {
            pool.shutdownNow();
        }
    }

    // ========================================================================
    //  JqValue.asInt(int) tests
    // ========================================================================

    @Test
    void testAsInt() {
        assertEquals(42, JqNumber.of(42).asInt(0));
        assertEquals(3, JqNumber.of(3.7).asInt(0));
        assertEquals(0, JqString.of("hello").asInt(0));
        assertEquals(-1, JqNull.NULL.asInt(-1));
        assertEquals(99, JqBoolean.TRUE.asInt(99));
    }

    // ========================================================================
    //  JqValues.toPrettyJsonString() tests
    // ========================================================================

    @Test
    void testPrettyPrintScalar() {
        assertEquals("42", JqValues.toPrettyJsonString(JqNumber.of(42)));
        assertEquals("\"hello\"", JqValues.toPrettyJsonString(JqString.of("hello")));
        assertEquals("null", JqValues.toPrettyJsonString(JqNull.NULL));
    }

    @Test
    void testPrettyPrintObject() {
        var obj = JqObject.builder().put("name", "Alice").put("age", 30L).build();
        String pretty = JqValues.toPrettyJsonString(obj);
        assertEquals("""
                {
                  "name": "Alice",
                  "age": 30
                }""", pretty);
    }

    @Test
    void testPrettyPrintArray() {
        var arr = JqArray.of(JqNumber.of(1), JqNumber.of(2), JqNumber.of(3));
        String pretty = JqValues.toPrettyJsonString(arr);
        assertEquals("""
                [
                  1,
                  2,
                  3
                ]""", pretty);
    }

    @Test
    void testPrettyPrintNested() {
        var json = JqValues.parse("{\"users\":[{\"name\":\"Alice\"},{\"name\":\"Bob\"}]}");
        String pretty = JqValues.toPrettyJsonString(json);
        assertEquals("""
                {
                  "users": [
                    {
                      "name": "Alice"
                    },
                    {
                      "name": "Bob"
                    }
                  ]
                }""", pretty);
    }

    @Test
    void testPrettyPrintEmpty() {
        assertEquals("{}", JqValues.toPrettyJsonString(JqObject.EMPTY));
        assertEquals("[]", JqValues.toPrettyJsonString(JqArray.EMPTY));
    }

    @Test
    void testPrettyPrintJacksonStyle() {
        var json = JqValues.parse("{\"users\":[{\"name\":\"Alice\"},{\"name\":\"Bob\"}],\"empty\":[]}");
        String pretty = JqValues.toPrettyJsonString(json, PrettyPrintOptions.JACKSON);
        assertEquals("""
                {
                  "users" : [ {
                    "name" : "Alice"
                  }, {
                    "name" : "Bob"
                  } ],
                  "empty" : [ ]
                }""", pretty);
    }

    @Test
    void testPrettyPrintFlowArrayOfObjects() {
        // Jackson: FLOW arrays are transparent to nesting — elements render
        // at the array's depth, not depth+1
        var json = JqValues.parse("[{\"a\":1}]");
        assertEquals("""
                [ {
                  "a" : 1
                } ]""", JqValues.toPrettyJsonString(json, PrettyPrintOptions.JACKSON));
    }

    @Test
    void testPrettyPrintFlowNestedAndMixed() {
        // Expectations verified byte-for-byte against Jackson INDENT_OUTPUT
        assertEquals("[ [ 1 ] ]",
                JqValues.toPrettyJsonString(JqValues.parse("[[1]]"), PrettyPrintOptions.JACKSON));
        assertEquals("""
                [ 1, {
                  "a" : 1
                } ]""",
                JqValues.toPrettyJsonString(JqValues.parse("[1,{\"a\":1}]"), PrettyPrintOptions.JACKSON));
        assertEquals("""
                {
                  "k" : [ {
                    "a" : 1
                  } ]
                }""",
                JqValues.toPrettyJsonString(JqValues.parse("{\"k\":[{\"a\":1}]}"), PrettyPrintOptions.JACKSON));
        assertEquals("""
                [ [ {
                  "a" : 1
                } ] ]""",
                JqValues.toPrettyJsonString(JqValues.parse("[[{\"a\":1}]]"), PrettyPrintOptions.JACKSON));
    }

    @Test
    void testPrettyPrintJacksonEmptyObject() {
        var json = JqValues.parse("{\"nothing\":{}}");
        assertEquals("""
                {
                  "nothing" : { }
                }""", JqValues.toPrettyJsonString(json, PrettyPrintOptions.JACKSON));
    }

    @Test
    void testPrettyPrintSpacedSeparatorBlockArrays() {
        // Separator and array style are independent knobs
        var json = JqValues.parse("{\"tags\":[\"a\",\"b\"]}");
        var options = new PrettyPrintOptions(
                PrettyPrintOptions.Separator.SPACED,
                PrettyPrintOptions.ArrayStyle.BLOCK,
                PrettyPrintOptions.Escaping.STANDARD);
        assertEquals("""
                {
                  "tags" : [
                    "a",
                    "b"
                  ]
                }""", JqValues.toPrettyJsonString(json, options));
    }

    @Test
    void testPrettyPrintStrictEscaping() {
        // DEL, C1, U+2028, bidi controls escape as uppercase U+XXXX escapes;
        // short escapes are kept
        String raw = "a\u007Fb\u0085c\u2028d\u2066e\nf";
        var json = JqObject.builder().put("k", raw).build();
        var strict = new PrettyPrintOptions(
                PrettyPrintOptions.Separator.COMPACT,
                PrettyPrintOptions.ArrayStyle.BLOCK,
                PrettyPrintOptions.Escaping.STRICT);
        assertEquals("""
                {
                  "k": "a\\u007Fb\\u0085c\\u2028d\\u2066e\\nf"
                }""", JqValues.toPrettyJsonString(json, strict));
    }

    @Test
    void testPrettyPrintStrictEscapesKeys() {
        var json = JqObject.builder().put("a\u202Eb", 1).build();
        var strict = new PrettyPrintOptions(
                PrettyPrintOptions.Separator.COMPACT,
                PrettyPrintOptions.ArrayStyle.BLOCK,
                PrettyPrintOptions.Escaping.STRICT);
        assertEquals("""
                {
                  "a\\u202Eb": 1
                }""", JqValues.toPrettyJsonString(json, strict));
    }

    @Test
    void testPrettyPrintStandardPassesControlsRaw() {
        // Defaults unchanged: DEL/C1/U+2028 pass through raw
        String raw = "a\u007Fb";
        var json = JqObject.builder().put("k", raw).build();
        String pretty = JqValues.toPrettyJsonString(json);
        assertTrue(pretty.contains(raw), pretty);
    }

    @Test
    void testPrettyPrintDefaultOptionEqualsNoArg() {
        var json = JqValues.parse("{\"users\":[{\"name\":\"Alice\"}],\"empty\":{}}");
        assertEquals(JqValues.toPrettyJsonString(json),
                JqValues.toPrettyJsonString(json, PrettyPrintOptions.DEFAULT));
    }

    @Test
    void testPrettyPrintRoundTrip() {
        var json = JqValues.parse("{\"users\":[{\"name\":\"Alice\"},{\"name\":\"Bob\"}],\"empty\":[]}");
        String pretty = JqValues.toPrettyJsonString(json, PrettyPrintOptions.JACKSON);
        assertEquals(json.toJsonString(), JqValues.parse(pretty).toJsonString());
    }

    @Test
    void testPrettyPrintStrictTopLevelScalar() {
        var strict = new PrettyPrintOptions(
                PrettyPrintOptions.Separator.COMPACT,
                PrettyPrintOptions.ArrayStyle.BLOCK,
                PrettyPrintOptions.Escaping.STRICT);
        assertEquals("\"a\\u007Fb\"", JqValues.toPrettyJsonString(JqString.of("a\u007Fb"), strict));
        // Standard top-level scalars keep compact behavior
        assertEquals("\"hi\"", JqValues.toPrettyJsonString(JqString.of("hi")));
    }

    // ========================================================================
    //  JqNumber.of(Number) tests
    // ========================================================================

    @Test
    void testNumberOfInteger() {
        assertEquals(JqNumber.of(42L), JqNumber.of((Number) Integer.valueOf(42)));
        assertEquals(JqNumber.of(-1L), JqNumber.of((Number) Integer.valueOf(-1)));
    }

    @Test
    void testNumberOfFloat() {
        // Float 3.14f has limited precision — verify it converts to a double-backed JqNumber
        JqNumber n = JqNumber.of((Number) Float.valueOf(3.14f));
        assertFalse(n.isIntegral());
        assertEquals(3.14f, (float) n.doubleValue(), 0.0001f);
    }

    @Test
    void testNumberOfShortAndByte() {
        assertEquals(JqNumber.of(7L), JqNumber.of((Number) Short.valueOf((short) 7)));
        assertEquals(JqNumber.of(3L), JqNumber.of((Number) Byte.valueOf((byte) 3)));
    }

    @Test
    void testNumberOfBigDecimal() {
        assertEquals(JqNumber.of(new java.math.BigDecimal("3.14159")), JqNumber.of((Number) new java.math.BigDecimal("3.14159")));
    }

    // ---- BigDecimal edge cases (issue #59) ----

    @Test
    void testBigDecimalInteger() {
        // Whole number BigDecimal should produce long-backed JqNumber
        JqNumber n = JqNumber.of(new java.math.BigDecimal("42"));
        assertTrue(n.isIntegral());
        assertTrue(n.isLongBacked());
        assertEquals(42L, n.longValue());
    }

    @Test
    void testBigDecimalTrailingZeros() {
        // 3.00 should be promoted to integer 3
        JqNumber n = JqNumber.of(new java.math.BigDecimal("3.00"));
        assertTrue(n.isIntegral());
        assertTrue(n.isLongBacked());
        assertEquals(3L, n.longValue());
    }

    @Test
    void testBigDecimalFractional() {
        // Non-integer should remain non-long-backed
        JqNumber n = JqNumber.of(new java.math.BigDecimal("3.14"));
        assertFalse(n.isLongBacked());
        assertEquals(3.14, n.doubleValue(), 0.001);
    }

    @Test
    void testBigDecimalNegativeScale() {
        // 1E+2 = 100, scale = -2, should be long-backed
        JqNumber n = JqNumber.of(new java.math.BigDecimal("1E+2"));
        assertTrue(n.isIntegral());
        assertTrue(n.isLongBacked());
        assertEquals(100L, n.longValue());
    }

    @Test
    void testBigDecimalLongMaxValue() {
        // Long.MAX_VALUE should be long-backed
        JqNumber n = JqNumber.of(new java.math.BigDecimal(Long.MAX_VALUE));
        assertTrue(n.isLongBacked());
        assertEquals(Long.MAX_VALUE, n.longValue());
    }

    @Test
    void testBigDecimalBeyondLong() {
        // Value larger than Long.MAX_VALUE should not be long-backed
        JqNumber n = JqNumber.of(new java.math.BigDecimal("99999999999999999999"));
        assertFalse(n.isLongBacked());
    }

    @Test
    void testBigDecimalZero() {
        JqNumber n = JqNumber.of(java.math.BigDecimal.ZERO);
        assertTrue(n.isLongBacked());
        assertEquals(0L, n.longValue());
    }

    @Test
    void testBigDecimalCachedRange() {
        // Values in cache range [-128, 1023] should return cached instances
        JqNumber n = JqNumber.of(new java.math.BigDecimal("42"));
        assertSame(JqNumber.of(42L), n);
    }

    @Test
    void testBigDecimalNegative() {
        JqNumber n = JqNumber.of(new java.math.BigDecimal("-7"));
        assertTrue(n.isLongBacked());
        assertEquals(-7L, n.longValue());
    }

    @Test
    void testBigDecimalVerySmallFraction() {
        JqNumber n = JqNumber.of(new java.math.BigDecimal("0.000001"));
        assertFalse(n.isLongBacked());
        assertFalse(n.isIntegral());
    }

    @Test
    void testBigDecimalLargeNegativeScale() {
        // 1E+19 — 20 digits, too large for long
        JqNumber n = JqNumber.of(new java.math.BigDecimal("1E+19"));
        // 10000000000000000000 > Long.MAX_VALUE (9223372036854775807)
        // This should NOT be long-backed since it exceeds long range
        assertFalse(n.isLongBacked());
    }

    @Test
    void testNumberOfIntegralDouble() {
        // Integer-valued doubles should be promoted to long-backed
        JqNumber n = JqNumber.of((Number) Double.valueOf(42.0));
        assertTrue(n.isIntegral());
        assertEquals(42L, n.longValue());
    }

    // ========================================================================
    //  JqValue.toJavaObject() tests
    // ========================================================================

    @Test
    void testToJavaObjectNull() {
        assertNull(JqNull.NULL.toJavaObject());
    }

    @Test
    void testToJavaObjectBoolean() {
        assertEquals(Boolean.TRUE, JqBoolean.TRUE.toJavaObject());
        assertEquals(Boolean.FALSE, JqBoolean.FALSE.toJavaObject());
    }

    @Test
    void testToJavaObjectNumber() {
        // Integral → Long
        assertEquals(42L, JqNumber.of(42).toJavaObject());
        // Floating point → Double
        assertEquals(3.14, JqNumber.of(3.14).toJavaObject());
    }

    @Test
    void testToJavaObjectString() {
        assertEquals("hello", JqString.of("hello").toJavaObject());
    }

    @Test
    void testToJavaObjectArray() {
        var arr = JqArray.of(JqNumber.of(1), JqString.of("two"), JqBoolean.TRUE);
        Object result = arr.toJavaObject();
        assertInstanceOf(java.util.ArrayList.class, result);
        @SuppressWarnings("unchecked")
        var list = (java.util.List<Object>) result;
        assertEquals(3, list.size());
        assertEquals(1L, list.get(0));
        assertEquals("two", list.get(1));
        assertEquals(Boolean.TRUE, list.get(2));
    }

    @Test
    void testToJavaObjectObject() {
        var obj = JqObject.builder().put("name", "Alice").put("age", 30L).build();
        Object result = obj.toJavaObject();
        assertInstanceOf(java.util.LinkedHashMap.class, result);
        @SuppressWarnings("unchecked")
        var map = (java.util.Map<String, Object>) result;
        assertEquals(2, map.size());
        assertEquals("Alice", map.get("name"));
        assertEquals(30L, map.get("age"));
    }

    @Test
    void testToJavaObjectNested() {
        var json = JqValues.parse("{\"users\":[{\"name\":\"Alice\",\"age\":30},{\"name\":\"Bob\",\"age\":25}]}");
        Object result = json.toJavaObject();
        assertInstanceOf(java.util.LinkedHashMap.class, result);
        @SuppressWarnings("unchecked")
        var map = (java.util.Map<String, Object>) result;
        @SuppressWarnings("unchecked")
        var users = (java.util.List<Object>) map.get("users");
        assertEquals(2, users.size());
        @SuppressWarnings("unchecked")
        var alice = (java.util.Map<String, Object>) users.get(0);
        assertEquals("Alice", alice.get("name"));
        assertEquals(30L, alice.get("age"));
    }

    // ========================================================================
    //  JqValues.fromJavaObject() tests
    // ========================================================================

    @Test
    void testFromJavaObjectNull() {
        assertEquals(JqNull.NULL, JqValues.fromJavaObject(null));
    }

    @Test
    void testFromJavaObjectPassthrough() {
        JqValue original = JqString.of("passthrough");
        assertSame(original, JqValues.fromJavaObject(original));
    }

    @Test
    void testFromJavaObjectPrimitives() {
        assertEquals(JqString.of("hello"), JqValues.fromJavaObject("hello"));
        assertEquals(JqNumber.of(42), JqValues.fromJavaObject(42));
        assertEquals(JqNumber.of(42L), JqValues.fromJavaObject(42L));
        assertEquals(JqNumber.of(3.14), JqValues.fromJavaObject(3.14));
        assertEquals(JqBoolean.TRUE, JqValues.fromJavaObject(true));
        assertEquals(JqBoolean.FALSE, JqValues.fromJavaObject(false));
    }

    @Test
    void testFromJavaObjectMap() {
        var map = new java.util.LinkedHashMap<String, Object>();
        map.put("name", "Alice");
        map.put("age", 30);
        JqValue result = JqValues.fromJavaObject(map);
        assertInstanceOf(JqObject.class, result);
        assertEquals(JqString.of("Alice"), result.getField("name"));
        assertEquals(JqNumber.of(30), result.getField("age"));
    }

    @Test
    void testFromJavaObjectList() {
        var list = java.util.List.of(1, "two", true);
        JqValue result = JqValues.fromJavaObject(list);
        assertInstanceOf(JqArray.class, result);
        assertEquals(JqNumber.of(1), result.getElement(0));
        assertEquals(JqString.of("two"), result.getElement(1));
        assertEquals(JqBoolean.TRUE, result.getElement(2));
    }

    @Test
    void testFromJavaObjectNested() {
        var inner = new java.util.LinkedHashMap<String, Object>();
        inner.put("x", 1);
        inner.put("y", 2);
        var outer = new java.util.LinkedHashMap<String, Object>();
        outer.put("point", inner);
        outer.put("labels", java.util.List.of("a", "b"));
        JqValue result = JqValues.fromJavaObject(outer);
        assertEquals(JqNumber.of(1), result.getField("point").getField("x"));
        assertEquals(JqString.of("b"), result.getField("labels").getElement(1));
    }

    @Test
    void testFromJavaObjectFallback() {
        // Unknown type → toString()
        var sb = new StringBuilder("hello");
        assertEquals(JqString.of("hello"), JqValues.fromJavaObject(sb));
    }

    // ========================================================================
    //  Round-trip: toJavaObject() → fromJavaObject()
    // ========================================================================

    @Test
    void testRoundTrip() {
        var original = JqValues.parse("{\"name\":\"Alice\",\"scores\":[1,2,3],\"active\":true,\"extra\":null}");
        Object java = original.toJavaObject();
        JqValue roundTripped = JqValues.fromJavaObject(java);
        // Note: JqNull fields become null in Java Map, then back to JqNull.NULL
        assertEquals(original.toJsonString(), roundTripped.toJsonString());
    }

    @Test
    void testFluentNavigation() {
        var json = JqValues.parse("{\"a\":{\"b\":[{\"c\":42}]}}");
        assertEquals(JqNumber.of(42), json.getField("a").getField("b").getElement(0).getField("c"));
        // Non-existent path returns JqNull.NULL at each step
        assertEquals(JqNull.NULL, json.getField("x").getField("y").getElement(0));
    }

    @Test
    void testHasOnJqValue() {
        var obj = JqObject.of("name", JqString.of("Alice"));
        assertTrue(obj.has("name"));
        assertFalse(obj.has("missing"));
        // has(String) on non-objects returns false
        assertFalse(JqNumber.of(42).has("x"));
        assertFalse(JqNull.NULL.has("x"));
    }

    @Test
    void testHasIntOnJqValue() {
        var arr = JqArray.of(JqNumber.of(1), JqNumber.of(2), JqNumber.of(3));
        assertTrue(arr.has(0));
        assertTrue(arr.has(2));
        assertTrue(arr.has(-1)); // last element
        assertFalse(arr.has(5));
        assertFalse(arr.has(-5));
        // has(int) on non-arrays returns false
        assertFalse(JqObject.EMPTY.has(0));
        assertFalse(JqNull.NULL.has(0));
    }

    @Test
    void testWithFieldOnNull() {
        assertThrows(JqTypeError.class, () -> JqNull.NULL.withField("x", JqNumber.of(1)));
    }

    @Test
    void testWithFieldOnString() {
        assertThrows(JqTypeError.class, () -> JqString.of("hi").withField("x", JqNumber.of(1)));
    }

    @Test
    void testGetElementOnNull() {
        assertEquals(JqNull.NULL, JqNull.NULL.getElement(0));
    }

    @Test
    void testGetElementOnString() {
        assertEquals(JqNull.NULL, JqString.of("hi").getElement(0));
    }

    @Test
    void testWithElementOnNull() {
        assertThrows(JqTypeError.class, () -> JqNull.NULL.withElement(0, JqNumber.of(1)));
    }

    @Test
    void testWithElementOnString() {
        assertThrows(JqTypeError.class, () -> JqString.of("hi").withElement(0, JqNumber.of(1)));
    }

    @Test
    void testWithElementOnNumber() {
        assertThrows(JqTypeError.class, () -> JqNumber.of(42).withElement(0, JqNull.NULL));
    }

    @Test
    void testWithElementOnBoolean() {
        assertThrows(JqTypeError.class, () -> JqBoolean.FALSE.withElement(0, JqNull.NULL));
    }

    @Test
    void testObjectWithEmptyStringKey() {
        // Empty string is a valid JSON key
        var obj = JqObject.builder().put("", "value").build();
        assertEquals(JqString.of("value"), obj.get(""));
        var obj2 = obj.with("", JqString.of("updated"));
        assertEquals(JqString.of("updated"), obj2.get(""));
        assertEquals(1, obj2.length());
    }

    @Test
    void testMergePreservesAllKeyPositions() {
        // More complex merge with interleaved keys
        // {"a":1,"b":2,"c":3} + {"c":30,"a":10,"d":4} = {"a":10,"b":2,"c":30,"d":4}
        var obj1 = JqObject.builder().put("a", 1L).put("b", 2L).put("c", 3L).build();
        var obj2 = JqObject.builder().put("c", 30L).put("a", 10L).put("d", 4L).build();
        var merged = obj1.merge(obj2);
        assertEquals(4, merged.length());
        assertEquals("{\"a\":10,\"b\":2,\"c\":30,\"d\":4}", merged.toJsonString());
    }

    @Test
    void testWithFieldChaining() {
        // Chaining with() creates multiple intermediate copies -- verify correctness
        JqValue result = JqObject.EMPTY
                .withField("a", JqNumber.of(1))
                .withField("b", JqNumber.of(2))
                .withField("c", JqNumber.of(3));
        assertTrue(result.isObject());
        assertEquals(3, result.length());
        assertEquals("{\"a\":1,\"b\":2,\"c\":3}", result.toJsonString());
    }

    @Test
    void testWithoutFirstMiddleLast() {
        var obj = JqObject.builder().put("a", 1L).put("b", 2L).put("c", 3L).build();
        // Remove first
        assertEquals("{\"b\":2,\"c\":3}", obj.without("a").toJsonString());
        // Remove middle
        assertEquals("{\"a\":1,\"c\":3}", obj.without("b").toJsonString());
        // Remove last
        assertEquals("{\"a\":1,\"b\":2}", obj.without("c").toJsonString());
    }

    // ========================================================================
    //  Hash-indexed JqObject.get() and has() for large objects
    // ========================================================================

    @Test
    void testLargeObjectGet() {
        // Build object with more keys than HASH_THRESHOLD (16)
        var builder = JqObject.builder(32);
        for (int i = 0; i < 32; i++) {
            builder.put("field_" + i, (long) i);
        }
        var obj = builder.build();
        // Verify all keys accessible via hash-indexed path
        for (int i = 0; i < 32; i++) {
            assertEquals(JqNumber.of(i), obj.get("field_" + i));
        }
        // Missing key returns JqNull
        assertEquals(JqNull.NULL, obj.get("nonexistent"));
    }

    @Test
    void testLargeObjectHas() {
        var builder = JqObject.builder(32);
        for (int i = 0; i < 32; i++) {
            builder.put("key_" + i, (long) i);
        }
        var obj = builder.build();
        for (int i = 0; i < 32; i++) {
            assertTrue(obj.has("key_" + i), "Should have key_" + i);
        }
        assertFalse(obj.has("missing"));
    }

    @Test
    void testSmallObjectStaysLinearScan() {
        // Objects at or below threshold should still work correctly
        var builder = JqObject.builder(JqObject.HASH_THRESHOLD);
        for (int i = 0; i < JqObject.HASH_THRESHOLD; i++) {
            builder.put("k" + i, (long) i);
        }
        var obj = builder.build();
        for (int i = 0; i < JqObject.HASH_THRESHOLD; i++) {
            assertEquals(JqNumber.of(i), obj.get("k" + i));
            assertTrue(obj.has("k" + i));
        }
        assertEquals(JqNull.NULL, obj.get("missing"));
        assertFalse(obj.has("missing"));
    }

    @Test
    void testLargeObjectEquality() {
        // Two large objects with same fields should be equal
        var builder1 = JqObject.builder(20);
        var builder2 = JqObject.builder(20);
        for (int i = 0; i < 20; i++) {
            builder1.put("f" + i, (long) i);
            builder2.put("f" + i, (long) i);
        }
        assertEquals(builder1.build(), builder2.build());
    }

    @Test
    void testLargeObjectSerialization() {
        var builder = JqObject.builder(20);
        for (int i = 0; i < 20; i++) {
            builder.put("k" + i, (long) i);
        }
        var obj = builder.build();
        // Serialize, re-parse, verify equal
        String json = obj.toJsonString();
        var reparsed = JqValues.parse(json);
        assertEquals(obj, reparsed);
    }

    @Test
    void testExactlyAtThreshold() {
        // Object with exactly HASH_THRESHOLD keys -- should use linear scan
        var builder = JqObject.builder(JqObject.HASH_THRESHOLD);
        for (int i = 0; i < JqObject.HASH_THRESHOLD; i++) {
            builder.put("key_" + i, (long) i);
        }
        var obj = builder.build();
        assertEquals(JqObject.HASH_THRESHOLD, obj.length());
        assertEquals(JqNumber.of(0), obj.get("key_0"));
        assertEquals(JqNumber.of(JqObject.HASH_THRESHOLD - 1),
                obj.get("key_" + (JqObject.HASH_THRESHOLD - 1)));
    }

    @Test
    void testOneAboveThreshold() {
        // Object with HASH_THRESHOLD + 1 keys -- should use hash index
        int n = JqObject.HASH_THRESHOLD + 1;
        var builder = JqObject.builder(n);
        for (int i = 0; i < n; i++) {
            builder.put("key_" + i, (long) i);
        }
        var obj = builder.build();
        assertEquals(n, obj.length());
        // First and last key should be accessible
        assertEquals(JqNumber.of(0), obj.get("key_0"));
        assertEquals(JqNumber.of(n - 1), obj.get("key_" + (n - 1)));
        assertTrue(obj.has("key_0"));
        assertFalse(obj.has("nope"));
    }

    @Test
    void testLargeObjectWithPcpLikeKeys() {
        // Simulate PCP time series keys (the production hotspot)
        String[] pcpKeys = {
            "mem.util.used", "mem.util.free", "mem.util.bufmem",
            "mem.util.cached", "mem.util.active", "mem.util.inactive",
            "kernel.all.cpu.user", "kernel.all.cpu.sys", "kernel.all.cpu.idle",
            "kernel.all.cpu.nice", "kernel.all.cpu.wait.total",
            "disk.all.read", "disk.all.write", "disk.all.total",
            "network.interface.in.bytes", "network.interface.out.bytes",
            "kernel.all.load", // 17 keys -- above threshold
        };
        var builder = JqObject.builder(pcpKeys.length);
        for (int i = 0; i < pcpKeys.length; i++) {
            builder.put(pcpKeys[i], (long) i);
        }
        var obj = builder.build();
        // Verify specific metric lookup (the benchmark hotspot)
        assertEquals(JqNumber.of(0), obj.get("mem.util.used"));
        assertEquals(JqNumber.of(16), obj.get("kernel.all.load"));
        assertEquals(JqNull.NULL, obj.get("nonexistent.metric"));
        assertTrue(obj.has("mem.util.used"));
        assertFalse(obj.has("nonexistent.metric"));
    }

    // ========================================================================
    //  Map-backed JqObject with/without/merge tests
    // ========================================================================

    @Test
    void testWithOnMapBackedObject() {
        // Create a map-backed object (simulates lazy adapter)
        var map = new LinkedHashMap<String, JqValue>();
        map.put("a", JqNumber.of(1));
        map.put("b", JqNumber.of(2));
        var obj = JqObject.ofTrusted((java.util.Map<String, JqValue>) map);
        var obj2 = obj.with("c", JqNumber.of(3));
        assertEquals(3, obj2.length());
        assertEquals(JqNumber.of(3), obj2.get("c"));
    }

    @Test
    void testWithoutOnMapBackedObject() {
        var map = new LinkedHashMap<String, JqValue>();
        map.put("a", JqNumber.of(1));
        map.put("b", JqNumber.of(2));
        var obj = JqObject.ofTrusted((java.util.Map<String, JqValue>) map);
        var obj2 = obj.without("a");
        assertEquals(1, obj2.length());
        assertEquals(JqNull.NULL, obj2.get("a"));
        assertEquals(JqNumber.of(2), obj2.get("b"));
    }

    @Test
    void testMergeMapBackedObjects() {
        var map1 = new LinkedHashMap<String, JqValue>();
        map1.put("a", JqNumber.of(1));
        var obj1 = JqObject.ofTrusted((java.util.Map<String, JqValue>) map1);

        var obj2 = JqObject.of("b", JqNumber.of(2));
        var merged = obj1.merge(obj2);
        assertEquals(2, merged.length());
        assertEquals(JqNumber.of(1), merged.get("a"));
        assertEquals(JqNumber.of(2), merged.get("b"));
    }

    // ========================================================================
    //  byte[] parser tests -- verify identical output to String parser
    // ========================================================================

    @Test
    void testByteParserScalars() {
        assertByteParseSame("null");
        assertByteParseSame("true");
        assertByteParseSame("false");
        assertByteParseSame("42");
        assertByteParseSame("-17");
        assertByteParseSame("3.14");
        assertByteParseSame("1e10");
        assertByteParseSame("3.14e-2");
        assertByteParseSame("-0.5");
        assertByteParseSame("0");
        assertByteParseSame("\"\"");
        assertByteParseSame("\"hello\"");
        assertByteParseSame("\"hello world\"");
    }

    @Test
    void testByteParserEscapedStrings() {
        assertByteParseSame("\"hello\\nworld\"");
        assertByteParseSame("\"tab\\there\"");
        assertByteParseSame("\"quote\\\"inside\"");
        assertByteParseSame("\"back\\\\slash\"");
        assertByteParseSame("\"unicode\\u0041\"");  // \u0041 = A
    }

    @Test
    void testByteParserArrays() {
        assertByteParseSame("[]");
        assertByteParseSame("[1,2,3]");
        assertByteParseSame("[\"a\",\"b\"]");
        assertByteParseSame("[[1],[2,3]]");
        assertByteParseSame("[true,false,null,42,\"str\"]");
    }

    @Test
    void testByteParserObjects() {
        assertByteParseSame("{}");
        assertByteParseSame("{\"name\":\"Alice\",\"age\":30}");
        assertByteParseSame("{\"a\":{\"b\":{\"c\":42}}}");
    }

    @Test
    void testByteParserComplex() {
        assertByteParseSame("[{\"x\":1},{\"x\":2}]");
        assertByteParseSame("{\"arr\":[1,2,3],\"obj\":{\"a\":\"b\"}}");
        assertByteParseSame("{\"results\":[{\"load\":{\"avThroughput\":1000.5}}]}");
    }

    @Test
    void testByteParserUtf8() {
        // Multi-byte UTF-8 characters
        assertByteParseSame("{\"city\":\"T\\u00f6ky\\u00f6\"}");
        // Direct UTF-8 in string
        String utf8Json = "{\"emoji\":\"hello\"}"; // simple ASCII for now
        assertByteParseSame(utf8Json);
    }

    @Test
    void testByteParserWhitespace() {
        String json = "  {  \"a\"  :  1  ,  \"b\"  :  [  2  ,  3  ]  }  ";
        assertByteParseSame(json);
    }

    @Test
    void testByteParserBOM() {
        // UTF-8 BOM: EF BB BF
        byte[] withBom = new byte[]{(byte)0xEF, (byte)0xBB, (byte)0xBF, '4', '2'};
        assertEquals(JqNumber.of(42), JqValues.parse(withBom));
    }

    @Test
    void testByteParserParseAll() {
        String jsonl = "{\"a\":1}\n{\"b\":2}\n{\"c\":3}";
        byte[] bytes = jsonl.getBytes(StandardCharsets.UTF_8);
        var fromString = JqValues.parseAll(jsonl);
        var fromBytes = JqValues.parseAll(bytes);
        assertEquals(fromString.size(), fromBytes.size());
        for (int i = 0; i < fromString.size(); i++) {
            assertEquals(fromString.get(i).toJsonString(), fromBytes.get(i).toJsonString());
        }
    }

    @Test
    void testParseAllRejectsNonConsumingInput() {
        // Issue #182: a value dispatch that consumes nothing (":" yields 0
        // with no advance) looped forever appending junk until the heap was
        // exhausted. Both loops must reject instead of hanging.
        assertThrows(IllegalArgumentException.class, () -> JqValues.parseAll(":"));
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseAll(":".getBytes(StandardCharsets.UTF_8)));
    }

    // ========================================================================
    //  SWAR string scanning edge cases
    //  Tests boundary conditions around the 8-byte SWAR scanning window
    // ========================================================================

    @Test
    void testByteParserStringLengths1to16() {
        // Test strings of every length from 1 to 16 characters
        // to exercise both SWAR path (>=8 bytes) and scalar tail (<8 bytes)
        for (int len = 1; len <= 16; len++) {
            String value = "a".repeat(len);
            String json = "\"" + value + "\"";
            assertByteParseSame(json);
        }
    }

    @Test
    void testByteParserQuoteAtEachPosition() {
        // String where the closing quote falls at each position 0-15
        // within SWAR scanning windows. Tests that getIndex() correctly
        // identifies the first match position.
        for (int len = 0; len <= 15; len++) {
            String value = "x".repeat(len);
            String json = "\"" + value + "\"";
            JqValue result = JqValues.parse(json.getBytes(StandardCharsets.UTF_8));
            assertEquals(JqString.of(value), result,
                    "Failed for string length " + len);
        }
    }

    @Test
    void testByteParserBackslashAtEachPosition() {
        // String with backslash at each position 0-15 to test
        // the SWAR -> scalar fallback at every boundary
        for (int pos = 0; pos <= 15; pos++) {
            String prefix = "x".repeat(pos);
            String json = "\"" + prefix + "\\n\"";
            assertByteParseSame(json);
        }
    }

    @Test
    void testByteParserExactly8ByteString() {
        // String content exactly 8 bytes -- fills one SWAR word
        assertByteParseSame("\"abcdefgh\"");
    }

    @Test
    void testByteParserExactly7ByteString() {
        // String content exactly 7 bytes -- scalar tail only, no SWAR
        assertByteParseSame("\"abcdefg\"");
    }

    @Test
    void testByteParserExactly9ByteString() {
        // 9 bytes -- one SWAR iteration + 1 scalar byte
        assertByteParseSame("\"abcdefghi\"");
    }

    @Test
    void testByteParserExactly16ByteString() {
        // 16 bytes -- two full SWAR iterations
        assertByteParseSame("\"abcdefghijklmnop\"");
    }

    @Test
    void testByteParserLongString() {
        // 100+ bytes -- many SWAR iterations + scalar tail
        String value = "abcdefghij".repeat(10);
        assertByteParseSame("\"" + value + "\"");
    }

    @Test
    void testByteParserMultipleStringsInObject() {
        // Object with many string fields -- exercises key scanning (SWAR)
        // and value scanning (SWAR) across multiple fields
        var sb = new StringBuilder("{");
        for (int i = 0; i < 20; i++) {
            if (i > 0) sb.append(",");
            String key = "field_" + i + "_name";
            String val = "value_" + i + "_data_" + "x".repeat(i);
            sb.append("\"").append(key).append("\":\"").append(val).append("\"");
        }
        sb.append("}");
        assertByteParseSame(sb.toString());
    }

    @Test
    void testByteParserEscapeAt8ByteBoundary() {
        // Escape sequence spanning the 8-byte SWAR boundary
        // "1234567\n" -- backslash at position 7, \n at position 8
        assertByteParseSame("\"1234567\\n\"");
        // "12345678\n" -- backslash at position 8 (start of second SWAR word)
        assertByteParseSame("\"12345678\\n\"");
    }

    @Test
    void testByteParserEscapedQuoteInSwarWindow() {
        // Escaped quote within SWAR scanning range
        // The SWAR should detect the backslash, fall to scalar path,
        // which then correctly skips the escaped quote
        assertByteParseSame("\"hello\\\"world\"");
        assertByteParseSame("\"12345678\\\"end\"");  // escaped quote after 8 chars
        assertByteParseSame("\"1234\\\"5678end\"");   // escaped quote at position 4
    }

    @Test
    void testByteParserUnicodeEscapeInSwarWindow() {
        // Unicode escape sequences within SWAR scanning range
        assertByteParseSame("\"prefix\\u0041suffix\"");  // \u0041 = A
        assertByteParseSame("\"12345678\\u0042end\"");   // unicode after 8 chars
    }

    @Test
    void testByteParserEarlyEscapeLongTail() {
        // Issue #161: early escape followed by a long clean suffix
        // exercises SWAR resumption past the first backslash.
        assertByteParseSame("\"\n" + "a".repeat(200) + "\"");
        assertByteParseSame("\"\\\"tail" + "c".repeat(200) + "\"");
        assertByteParseSame("\"\u00e9\\ntail" + "e".repeat(200) + "\"");
    }

    @Test
    void testByteParserEscapesAcrossWordBoundaries() {
        // Escapes landing at every offset of the second and third words.
        for (int at = 8; at < 24; at++) {
            String json = "\"" + "a".repeat(at) + "\\n" + "b".repeat(32 - at) + "\"";
            assertByteParseSame(json);
        }
        // Strict mode keeps positions past resumption points: the bad
        // escape's backslash is at doc offset 5, reported as column 7.
        String bad = "\"\\nok\\q\"";
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(bad.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertTrue(e.getMessage().contains("column 7"), e.getMessage());
    }

    @Test
    void testByteParserManyShortStrings() {
        // Array of very short strings -- each string is < 8 bytes,
        // exercises the scalar tail path exclusively
        assertByteParseSame("[\"a\",\"bb\",\"ccc\",\"dddd\",\"eeeee\",\"ffffff\",\"ggggggg\"]");
    }

    @Test
    void testByteParserEmptyAndSingleCharStrings() {
        assertByteParseSame("\"\"");
        assertByteParseSame("\"a\"");
        assertByteParseSame("\"\\n\"");
        assertByteParseSame("\"\\\"\"");
    }

    @Test
    void testByteParserObjectKeysVariedLengths() {
        // Object keys of varied lengths to exercise SWAR key scanning
        assertByteParseSame("{\"a\":1}");
        assertByteParseSame("{\"abcdefg\":1}");          // 7 bytes (scalar only)
        assertByteParseSame("{\"abcdefgh\":1}");         // 8 bytes (one SWAR word)
        assertByteParseSame("{\"abcdefghijklmnop\":1}"); // 16 bytes (two SWAR words)
        assertByteParseSame("{\"avThroughput\":1}");     // typical h5m key
        assertByteParseSame("{\"config.QUARKUS_VERSION\":\"3.8.1\"}"); // longer key
    }

    @Test
    void testByteParserRoundTripConsistency() {
        // Parse from bytes, serialize to JSON, re-parse from String,
        // verify the values are equal
        String[] inputs = {
            "{\"name\":\"Alice\",\"scores\":[1,2,3],\"active\":true}",
            "[{\"id\":1,\"label\":\"first\"},{\"id\":2,\"label\":\"second_item_with_longer_name\"}]",
            "{\"nested\":{\"deep\":{\"value\":\"found_it_here\"}}}",
        };
        for (String json : inputs) {
            JqValue fromBytes = JqValues.parse(json.getBytes(StandardCharsets.UTF_8));
            String serialized = fromBytes.toJsonString();
            JqValue reParsed = JqValues.parse(serialized);
            assertEquals(reParsed, fromBytes,
                    "Round-trip failed for: " + json);
        }
    }

    private void assertByteParseSame(String json) {
        JqValue fromString = JqValues.parse(json);
        JqValue fromBytes = JqValues.parse(json.getBytes(StandardCharsets.UTF_8));
        assertEquals(fromString.toJsonString(), fromBytes.toJsonString(),
                "Byte parser produced different output for: " + json);
        // Also verify equals works (tests materialization for deferred strings)
        assertEquals(fromString, fromBytes,
                "Byte parser value not equal for: " + json);
    }

    // ========================================================================
    //  SwarUtil.loadInt + packPartialQuad tests
    // ========================================================================

    @Test
    void testLoadIntBigEndian() {
        byte[] data = { 'a', 'b', 'c', 'd', 'e', 'f' }; // 0x61 0x62 0x63 0x64 ...
        int q = SwarUtil.loadInt(data, 0);
        // big-endian: first byte in highest 8 bits
        assertEquals(0x61626364, q, "loadInt should be big-endian");
        int q2 = SwarUtil.loadInt(data, 2);
        assertEquals(0x63646566, q2, "loadInt at offset 2");
    }

    @Test
    void testPackPartialQuad() {
        byte[] data = { 'i', 'd' }; // "id" — 2 bytes
        int q = SwarUtil.packPartialQuad(data, 0, 2);
        // big-endian zero-padded: 0x69640000
        assertEquals(0x69640000, q, "packPartialQuad for 2-byte key");

        byte[] data3 = { 'a', 'b', 'c' };
        int q3 = SwarUtil.packPartialQuad(data3, 0, 3);
        assertEquals(0x61626300, q3, "packPartialQuad for 3-byte key");

        byte[] data1 = { 'x' };
        int q1 = SwarUtil.packPartialQuad(data1, 0, 1);
        assertEquals(0x78000000, q1, "packPartialQuad for 1-byte key");
    }

    @Test
    void testPackPartialQuadMatchesLoadInt() {
        // For a 4-byte key, packPartialQuad(0, 4) should produce the same result as loadInt
        byte[] data = { 't', 'y', 'p', 'e' }; // "type"
        int fromLoad = SwarUtil.loadInt(data, 0);
        int fromPack = SwarUtil.packPartialQuad(data, 0, 4);
        assertEquals(fromLoad, fromPack, "loadInt and packPartialQuad should agree for 4 bytes");
    }

    // ========================================================================
    //  Intern table: quad-based verification + multi-slot probing
    // ========================================================================

    @Test
    void testInternFieldNameCacheHit() {
        // Intern a name, then re-intern — should return same reference
        String name = "testInternHit_" + System.nanoTime(); // unique to avoid collisions
        String interned1 = JqValues.internFieldName(name);
        String interned2 = JqValues.internFieldName(name);
        assertSame(interned1, interned2, "Same name should return cached reference");
    }

    @Test
    void testInternFieldNameShortKeys() {
        // Short keys (1-3 bytes) go through packPartialQuad
        String k1 = "a_" + System.nanoTime();
        String k2 = "ab_" + System.nanoTime();
        String k3 = "abc_" + System.nanoTime();
        assertSame(JqValues.internFieldName(k1), JqValues.internFieldName(k1));
        assertSame(JqValues.internFieldName(k2), JqValues.internFieldName(k2));
        assertSame(JqValues.internFieldName(k3), JqValues.internFieldName(k3));
    }

    @Test
    void testInternFieldNameLongKey() {
        // Key > 12 bytes — exercises matchBytesFrom path
        String longKey = "very_long_field_name_" + System.nanoTime();
        assertTrue(longKey.length() > 12, "Key should be > 12 bytes");
        String interned1 = JqValues.internFieldName(longKey);
        String interned2 = JqValues.internFieldName(longKey);
        assertSame(interned1, interned2, "Long key should still cache-hit");
    }

    @Test
    void testProbeFieldNameMissThenHit() {
        String unique = "probe-key-" + System.nanoTime();
        byte[] b = unique.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        assertNull(JqValues.probeFieldName(b, 0, b.length), "Uninterned key must probe-miss");
        String interned = JqValues.internFieldName(unique);
        assertSame(interned, JqValues.probeFieldName(b, 0, b.length), "Interned key must probe-hit");
    }

    @Test
    void testProbeFieldNameOffset() {
        String unique = "px-name-" + System.nanoTime();
        String interned = JqValues.internFieldName(unique);
        byte[] b = ("xx" + unique + "yy").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        assertSame(interned, JqValues.probeFieldName(b, 2, 2 + unique.length()));
    }

    @Test
    void testProbeFieldNameLongKey() {
        // > 12 bytes exercises the matchBytesFrom tail in the probe
        String unique = "probe-long-field-name-" + System.nanoTime();
        byte[] b = unique.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        assertNull(JqValues.probeFieldName(b, 0, b.length));
        String interned = JqValues.internFieldName(b, 0, b.length);
        assertSame(interned, JqValues.probeFieldName(b, 0, b.length));
    }

    @Test
    void testProbeFieldNameNonAscii() {
        // Non-ASCII byte ranges always miss (admit path handles them via String interning)
        String k = "caf\u00e9-" + System.nanoTime();
        JqValues.internFieldName(k);
        byte[] b = k.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertNull(JqValues.probeFieldName(b, 0, b.length));
    }

    @Test
    void testProbeFieldNameReportsHashOutOnMissAndHit() {
        String tag = Long.toHexString(System.nanoTime());
        String[] keys = {
                "a" + tag, "name" + tag, "key-12345-" + tag,
                "very-long-field-name-" + tag, "caf\u00e9-" + tag
        };
        int[] out = new int[1];
        for (String key : keys) {
            byte[] b = key.getBytes(StandardCharsets.UTF_8);
            assertNull(JqValues.probeFieldName(b, 0, b.length, out),
                    "uninterned key must miss: " + key);
            int missHash = out[0];
            String interned = JqValues.internFieldName(key);
            out[0] = 0;
            assertSame(interned, JqValues.probeFieldName(b, 0, b.length, out),
                    "interned key must hit: " + key);
            assertEquals(missHash, out[0], "miss/hit must report the same intern hash: " + key);
        }
    }

    @Test
    void testInternedJsonKeyWithProbing() {
        // Intern a name, then verify internedJsonKey returns the pre-computed form
        String name = "qtest_" + System.nanoTime();
        String interned = JqValues.internFieldName(name);
        String jsonKey = JqValues.internedJsonKey(interned);
        assertNotNull(jsonKey, "internedJsonKey should find the entry");
        assertEquals("\"" + name + "\":", jsonKey, "JSON key form should match");
    }

    @Test
    void testByteKeyWordHashBoundariesAndMiddleDiffs() {
        String tag = Long.toHexString(System.nanoTime());
        int[] lengths = {0, 1, 2, 7, 8, 9, 15, 16, 17, 23, 24, 25, 31, 32, 33, 40};
        for (int len : lengths) {
            StringBuilder sb = new StringBuilder(len);
            for (int i = 0; i < len; i++) {
                sb.append((char) ('a' + ((i + tag.charAt(i % tag.length())) % 26)));
            }
            String key = sb.toString();
            String json = "{\"" + key + "\":1}";
            JqObject parsed = (JqObject) JqValues.parse(json.getBytes(StandardCharsets.UTF_8));
            String fromParse = parsed.keyAt(0);
            String fromString = JqValues.internFieldName(key);
            byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);
            String fromBytes = JqValues.internFieldName(keyBytes, 0, keyBytes.length);
            assertSame(fromParse, fromString, "parse(byte[]) and internFieldName(String) must share instance for len=" + len);
            assertSame(fromParse, fromBytes, "parse(byte[]) and internFieldName(byte[]) must share instance for len=" + len);
            assertSame(fromParse, JqValues.probeFieldName(keyBytes, 0, keyBytes.length), "probeFieldName must hit for len=" + len);
            assertEquals("\"" + key + "\":", JqValues.internedJsonKey(fromParse), "internedJsonKey must hit for len=" + len);
        }

        // Long keys sharing identical first-8 and last-8 bytes, differing only in middle bytes
        String prefix = "abcdefgh";
        String suffix = "STUVWXYZ";
        String m1 = prefix + "01234567" + "AAAABBBB" + suffix;
        String m2 = prefix + "01234567" + "AAAAXBBB" + suffix;
        String m3 = prefix + "01234567" + "XAAABBBB" + suffix;
        String m4 = prefix + "X1234567" + "AAAABBBB" + suffix;
        String json = "{\"" + m1 + "\":1,\"" + m2 + "\":2,\"" + m3 + "\":3,\"" + m4 + "\":4}";
        JqObject obj = (JqObject) JqValues.parse(json.getBytes(StandardCharsets.UTF_8));
        assertEquals(4, obj.size());
        assertEquals(1, obj.get(m1).intValue());
        assertEquals(2, obj.get(m2).intValue());
        assertEquals(3, obj.get(m3).intValue());
        assertEquals(4, obj.get(m4).intValue());
    }

    @Test
    void testByteParserInternQuadVerification() {
        // Parse JSON with byte[] — exercises internKeyWithHash with quad verification
        // Key lengths: 2-byte, 4-byte, 8-byte, 13-byte (crosses quad boundary)
        String json = "{\"id\":1,\"type\":\"x\",\"hostname\":\"server01\",\"mem.util.used\":42}";
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);

        // Parse twice — second parse should hit quad cache
        JqValue v1 = JqValues.parse(bytes);
        JqValue v2 = JqValues.parse(bytes);

        assertEquals(v1.toJsonString(), v2.toJsonString(), "Repeated parses should produce same output");

        // Verify field access works correctly (uses interned keys)
        JqObject obj = (JqObject) v2;
        assertEquals(1, obj.get("id").intValue());
        assertEquals("x", obj.get("type").stringValue());
        assertEquals("server01", obj.get("hostname").stringValue());
        assertEquals(42, obj.get("mem.util.used").intValue());
    }

    @Test
    void testByteParserVariedKeyLengths() {
        // Exercises all quad paths: 1-byte, 2-byte, 3-byte, 4-byte, 5-byte,
        // 8-byte, 12-byte (exactly 3 quads), 13-byte (overflow to matchBytesFrom)
        String json = "{" +
                "\"a\":1," +
                "\"ab\":2," +
                "\"abc\":3," +
                "\"abcd\":4," +
                "\"abcde\":5," +
                "\"abcdefgh\":8," +
                "\"abcdefghijkl\":12," +
                "\"abcdefghijklm\":13" +
                "}";
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);

        // Parse 3 times to exercise cache hit paths
        for (int i = 0; i < 3; i++) {
            JqValue v = JqValues.parse(bytes);
            JqObject obj = (JqObject) v;
            assertEquals(1, obj.get("a").intValue(), "1-byte key");
            assertEquals(2, obj.get("ab").intValue(), "2-byte key");
            assertEquals(3, obj.get("abc").intValue(), "3-byte key");
            assertEquals(4, obj.get("abcd").intValue(), "4-byte key");
            assertEquals(5, obj.get("abcde").intValue(), "5-byte key");
            assertEquals(8, obj.get("abcdefgh").intValue(), "8-byte key");
            assertEquals(12, obj.get("abcdefghijkl").intValue(), "12-byte key (exact 3 quads)");
            assertEquals(13, obj.get("abcdefghijklm").intValue(), "13-byte key (overflow)");
        }
    }

    @Test
    void testStringAndByteParserInternConsistency() {
        // Parse same JSON with String and byte[] parsers — both should produce
        // identical results and share interned field names
        String json = "{\"name\":\"test\",\"value\":42,\"nested\":{\"deep\":true}}";
        JqValue fromString = JqValues.parse(json);
        JqValue fromBytes = JqValues.parse(json.getBytes(StandardCharsets.UTF_8));

        assertEquals(fromString.toJsonString(), fromBytes.toJsonString());
        assertEquals(fromString, fromBytes);

        // Both should be able to get internedJsonKey for the same field names
        JqObject sObj = (JqObject) fromString;
        JqObject bObj = (JqObject) fromBytes;
        assertEquals(sObj.get("name"), bObj.get("name"));
        assertEquals(sObj.get("value"), bObj.get("value"));
        assertEquals(sObj.get("nested"), bObj.get("nested"));
    }

    @Test
    void testHighLoadInternTable() {
        // Intern many unique keys to exercise probing and potential evictions
        // With 1024 slots and max 4 probes, ~250 unique keys should be manageable
        for (int i = 0; i < 250; i++) {
            String key = "field_" + i;
            String interned = JqValues.internFieldName(key);
            // Re-intern should return same reference (if not evicted)
            String interned2 = JqValues.internFieldName(key);
            assertEquals(interned, interned2, "Key should survive re-interning: " + key);
        }
    }

    @Test
    void testByteParserHighUniqueKeyDocument() {
        // Build a JSON document with 100 unique keys and parse it
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < 100; i++) {
            if (i > 0) sb.append(",");
            sb.append("\"unique_field_").append(i).append("\":").append(i);
        }
        sb.append("}");
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);

        // Parse twice — second should hit cache for all keys
        JqValue v1 = JqValues.parse(bytes);
        JqValue v2 = JqValues.parse(bytes);

        JqObject obj1 = (JqObject) v1;
        JqObject obj2 = (JqObject) v2;
        for (int i = 0; i < 100; i++) {
            assertEquals(i, obj1.get("unique_field_" + i).intValue());
            assertEquals(i, obj2.get("unique_field_" + i).intValue());
        }
    }

    // ========================================================================
    //  typeStructure + mergeTypeStructures tests
    // ========================================================================

    @Test
    void testTypeStructureScalars() {
        assertEquals(JqString.of("null"), JqValues.typeStructure(JqNull.NULL));
        assertEquals(JqString.of("boolean"), JqValues.typeStructure(JqBoolean.TRUE));
        assertEquals(JqString.of("boolean"), JqValues.typeStructure(JqBoolean.FALSE));
        assertEquals(JqString.of("string"), JqValues.typeStructure(JqString.of("hello")));
        assertEquals(JqString.of("integer"), JqValues.typeStructure(JqNumber.of(42)));
        assertEquals(JqString.of("integer"), JqValues.typeStructure(JqNumber.of(0)));
        assertEquals(JqString.of("integer"), JqValues.typeStructure(JqNumber.of(-1)));
        assertEquals(JqString.of("number"), JqValues.typeStructure(JqNumber.of(3.14)));
        assertEquals(JqString.of("number"), JqValues.typeStructure(JqNumber.of(0.5)));
        // Note: JqNumber.of(0.0) produces an integral number (0L), so it's "integer"
        assertEquals(JqString.of("integer"), JqValues.typeStructure(JqNumber.of(0.0)));
    }

    @Test
    void testTypeStructureEmptyContainers() {
        assertEquals(JqArray.EMPTY, JqValues.typeStructure(JqArray.EMPTY));
        assertEquals(JqValues.parse("{}"), JqValues.typeStructure(JqValues.parse("{}")));
    }

    @Test
    void testTypeStructureFlatObject() {
        JqValue input = JqValues.parse("{\"name\":\"Alice\",\"age\":30,\"active\":true}");
        JqValue expected = JqValues.parse("{\"name\":\"string\",\"age\":\"integer\",\"active\":\"boolean\"}");
        assertEquals(expected, JqValues.typeStructure(input));
    }

    @Test
    void testTypeStructureNestedObject() {
        JqValue input = JqValues.parse("{\"user\":{\"name\":\"Bob\",\"score\":9.5},\"ok\":true}");
        JqValue expected = JqValues.parse("{\"user\":{\"name\":\"string\",\"score\":\"number\"},\"ok\":\"boolean\"}");
        assertEquals(expected, JqValues.typeStructure(input));
    }

    @Test
    void testTypeStructureHomogeneousArray() {
        JqValue input = JqValues.parse("[1, 2, 3]");
        JqValue expected = JqValues.parse("[\"integer\"]");
        assertEquals(expected, JqValues.typeStructure(input));
    }

    @Test
    void testTypeStructureMixedNumericArray() {
        // integer + number promotes to number
        JqValue input = JqValues.parse("[1, 2.5, 3]");
        JqValue expected = JqValues.parse("[\"number\"]");
        assertEquals(expected, JqValues.typeStructure(input));
    }

    @Test
    void testTypeStructureMixedTypeArray() {
        // Incompatible types: first wins (integer), but number promotes
        JqValue input = JqValues.parse("[1, \"hello\", 2.5]");
        // Element 0: "integer", element 1: merge("integer","string") → "integer" (first wins)
        // Element 2: merge("integer","number") → "number" (promotion)
        JqValue expected = JqValues.parse("[\"number\"]");
        assertEquals(expected, JqValues.typeStructure(input));
    }

    @Test
    void testTypeStructureArrayOfObjects() {
        JqValue input = JqValues.parse("[{\"a\":1,\"b\":\"x\"},{\"a\":2,\"b\":\"y\"}]");
        JqValue expected = JqValues.parse("[{\"a\":\"integer\",\"b\":\"string\"}]");
        assertEquals(expected, JqValues.typeStructure(input));
    }

    @Test
    void testTypeStructureNestedArrays() {
        JqValue input = JqValues.parse("[[1,2],[3,4]]");
        JqValue expected = JqValues.parse("[[\"integer\"]]");
        assertEquals(expected, JqValues.typeStructure(input));
    }

    @Test
    void testTypeStructureNullInObject() {
        JqValue input = JqValues.parse("{\"a\":null,\"b\":1}");
        JqValue expected = JqValues.parse("{\"a\":\"null\",\"b\":\"integer\"}");
        assertEquals(expected, JqValues.typeStructure(input));
    }

    @Test
    void testTypeStructureProductionLike() {
        // Mimics h5m production shape: nested objects with arrays of metrics
        JqValue input = JqValues.parse(
                "{\"name\":\"test\",\"data\":[{\"cpu\":0.5,\"mem\":1024},{\"cpu\":0.8,\"mem\":2048}]}");
        JqValue expected = JqValues.parse(
                "{\"name\":\"string\",\"data\":[{\"cpu\":\"number\",\"mem\":\"integer\"}]}");
        assertEquals(expected, JqValues.typeStructure(input));
    }

    // --- mergeTypeStructures tests ---

    @Test
    void testMergeIdenticalStructures() {
        JqValue a = JqValues.parse("{\"name\":\"string\",\"age\":\"integer\"}");
        assertEquals(a, JqValues.mergeTypeStructures(a, a));
    }

    @Test
    void testMergeSupersetKeys() {
        JqValue a = JqValues.parse("{\"name\":\"string\"}");
        JqValue b = JqValues.parse("{\"name\":\"string\",\"age\":\"integer\"}");
        JqValue merged = JqValues.mergeTypeStructures(a, b);
        JqObject obj = (JqObject) merged;
        assertEquals(JqString.of("string"), obj.get("name"));
        assertEquals(JqString.of("integer"), obj.get("age"));
    }

    @Test
    void testMergeTypeStructureDisjointKeys() {
        JqValue a = JqValues.parse("{\"x\":\"string\"}");
        JqValue b = JqValues.parse("{\"y\":\"integer\"}");
        JqValue merged = JqValues.mergeTypeStructures(a, b);
        JqObject obj = (JqObject) merged;
        assertEquals(JqString.of("string"), obj.get("x"));
        assertEquals(JqString.of("integer"), obj.get("y"));
    }

    @Test
    void testMergeIntegerNumberPromotion() {
        JqValue a = JqString.of("integer");
        JqValue b = JqString.of("number");
        assertEquals(JqString.of("number"), JqValues.mergeTypeStructures(a, b));
        assertEquals(JqString.of("number"), JqValues.mergeTypeStructures(b, a)); // symmetric
    }

    @Test
    void testMergeIncompatibleLeafTypes() {
        JqValue a = JqString.of("string");
        JqValue b = JqString.of("boolean");
        // Incompatible: keeps first
        assertEquals(JqString.of("string"), JqValues.mergeTypeStructures(a, b));
        assertEquals(JqString.of("boolean"), JqValues.mergeTypeStructures(b, a));
    }

    @Test
    void testMergeEmptyWithNonEmptyArray() {
        JqValue empty = JqArray.EMPTY;
        JqValue nonEmpty = JqValues.parse("[\"integer\"]");
        assertEquals(nonEmpty, JqValues.mergeTypeStructures(empty, nonEmpty));
        assertEquals(nonEmpty, JqValues.mergeTypeStructures(nonEmpty, empty));
    }

    @Test
    void testMergeArraysWithDifferentElementTypes() {
        JqValue a = JqValues.parse("[\"integer\"]");
        JqValue b = JqValues.parse("[\"number\"]");
        JqValue expected = JqValues.parse("[\"number\"]");
        assertEquals(expected, JqValues.mergeTypeStructures(a, b));
    }

    @Test
    void testMergeNestedObjectStructures() {
        JqValue a = JqValues.parse("{\"data\":{\"cpu\":\"number\"}}");
        JqValue b = JqValues.parse("{\"data\":{\"cpu\":\"number\",\"mem\":\"integer\"}}");
        JqValue merged = JqValues.mergeTypeStructures(a, b);
        JqObject data = (JqObject) ((JqObject) merged).get("data");
        assertEquals(JqString.of("number"), data.get("cpu"));
        assertEquals(JqString.of("integer"), data.get("mem"));
    }

    @Test
    void testMergeMultipleDocuments() {
        // Simulates FolderService.structure() — merging schemas from multiple uploads
        JqValue doc1 = JqValues.parse("{\"name\":\"test1\",\"value\":42}");
        JqValue doc2 = JqValues.parse("{\"name\":\"test2\",\"value\":3.14,\"extra\":true}");
        JqValue doc3 = JqValues.parse("{\"name\":\"test3\",\"value\":100}");

        JqValue s1 = JqValues.typeStructure(doc1);
        JqValue s2 = JqValues.typeStructure(doc2);
        JqValue s3 = JqValues.typeStructure(doc3);

        JqValue merged = JqValues.mergeTypeStructures(s1, s2);
        merged = JqValues.mergeTypeStructures(merged, s3);

        JqObject result = (JqObject) merged;
        assertEquals(JqString.of("string"), result.get("name"));
        assertEquals(JqString.of("number"), result.get("value")); // integer + number → number
        assertEquals(JqString.of("boolean"), result.get("extra")); // from doc2 only
    }

    // --- edge cases ---

    @Test
    void testTypeStructureNullJavaInputThrowsNPE() {
        assertThrows(NullPointerException.class, () -> JqValues.typeStructure(null));
    }

    @Test
    void testMergeTypeStructuresNullFirstArgThrowsNPE() {
        JqValue a = JqString.of("string");
        assertThrows(NullPointerException.class, () -> JqValues.mergeTypeStructures(null, a));
    }

    @Test
    void testMergeTypeStructuresNullSecondArgReturnFirst() {
        // When b is null, a.equals(null) returns false, instanceof checks fail,
        // and the method returns a (first argument). This matches "keep first" semantics.
        JqValue a = JqString.of("string");
        assertEquals(a, JqValues.mergeTypeStructures(a, null));
    }

    @Test
    void testTypeStructureSingleElementArray() {
        JqValue input = JqValues.parse("[42]");
        JqValue expected = JqValues.parse("[\"integer\"]");
        assertEquals(expected, JqValues.typeStructure(input));
    }

    @Test
    void testTypeStructureAllNullObject() {
        JqValue input = JqValues.parse("{\"a\":null,\"b\":null,\"c\":null}");
        JqValue expected = JqValues.parse("{\"a\":\"null\",\"b\":\"null\",\"c\":\"null\"}");
        assertEquals(expected, JqValues.typeStructure(input));
    }

    @Test
    void testTypeStructureEmptyStringValue() {
        JqValue input = JqValues.parse("{\"name\":\"\"}");
        JqValue expected = JqValues.parse("{\"name\":\"string\"}");
        assertEquals(expected, JqValues.typeStructure(input));
    }

    @Test
    void testTypeStructureLargeInteger() {
        // Long.MAX_VALUE is still integral
        JqValue input = JqNumber.of(Long.MAX_VALUE);
        assertEquals(JqString.of("integer"), JqValues.typeStructure(input));
    }

    @Test
    void testTypeStructureBigDecimalNumber() {
        // Parsed from JSON: high-precision decimal is "number"
        JqValue input = JqValues.parse("3.14159265358979323846");
        assertEquals(JqString.of("number"), JqValues.typeStructure(input));
    }

    @Test
    void testTypeStructureDeeplyNested() {
        JqValue input = JqValues.parse("{\"a\":{\"b\":{\"c\":{\"d\":42}}}}");
        JqValue expected = JqValues.parse("{\"a\":{\"b\":{\"c\":{\"d\":\"integer\"}}}}");
        assertEquals(expected, JqValues.typeStructure(input));
    }

    @Test
    void testTypeStructureArrayOfMixedObjects() {
        // Objects with different key sets → merged keys
        JqValue input = JqValues.parse("[{\"a\":1},{\"b\":\"x\"},{\"a\":2,\"c\":true}]");
        JqValue result = JqValues.typeStructure(input);
        JqObject elem = (JqObject) ((JqArray) result).get(0);
        assertEquals(JqString.of("integer"), elem.get("a"));
        assertEquals(JqString.of("string"), elem.get("b"));
        assertEquals(JqString.of("boolean"), elem.get("c"));
    }

    @Test
    void testTypeStructureIdempotent() {
        // Applying typeStructure twice should be stable
        JqValue input = JqValues.parse("{\"name\":\"Alice\",\"scores\":[1,2,3]}");
        JqValue once = JqValues.typeStructure(input);
        JqValue twice = JqValues.typeStructure(once);
        // Second pass: all leaves are strings → all become "string"
        JqObject obj = (JqObject) twice;
        assertEquals(JqString.of("string"), obj.get("name"));
        // scores was ["integer"], second pass: ["string"]
        JqArray scores = (JqArray) obj.get("scores");
        assertEquals(JqString.of("string"), scores.get(0));
    }

    @Test
    void testMergeObjectWithNonObject() {
        // Container mismatch: object vs string → keep first
        JqValue a = JqValues.parse("{\"x\":\"string\"}");
        JqValue b = JqString.of("string");
        assertEquals(a, JqValues.mergeTypeStructures(a, b));
        assertEquals(b, JqValues.mergeTypeStructures(b, a));
    }

    @Test
    void testMergeArrayWithNonArray() {
        // Container mismatch: array vs string → keep first
        JqValue a = JqValues.parse("[\"integer\"]");
        JqValue b = JqString.of("string");
        assertEquals(a, JqValues.mergeTypeStructures(a, b));
        assertEquals(b, JqValues.mergeTypeStructures(b, a));
    }

    @Test
    void testMergeNullTypeStructures() {
        // Both "null" type → identical, return as-is
        JqValue a = JqString.of("null");
        JqValue b = JqString.of("null");
        assertEquals(a, JqValues.mergeTypeStructures(a, b));
    }

    @Test
    void testMergeNullWithOtherType() {
        // "null" + "string" → incompatible, keep first
        JqValue a = JqString.of("null");
        JqValue b = JqString.of("string");
        assertEquals(a, JqValues.mergeTypeStructures(a, b));
        assertEquals(b, JqValues.mergeTypeStructures(b, a));
    }

    @Test
    void testTypeStructureArrayOfNulls() {
        JqValue input = JqValues.parse("[null, null, null]");
        JqValue expected = JqValues.parse("[\"null\"]");
        assertEquals(expected, JqValues.typeStructure(input));
    }

    @Test
    void testMergeObjectsWithOverlappingAndUniqueKeys() {
        // a has {x, y}, b has {y, z} → merged has {x, y, z}
        JqValue a = JqValues.parse("{\"x\":\"string\",\"y\":\"integer\"}");
        JqValue b = JqValues.parse("{\"y\":\"number\",\"z\":\"boolean\"}");
        JqValue merged = JqValues.mergeTypeStructures(a, b);
        JqObject obj = (JqObject) merged;
        assertEquals(JqString.of("string"), obj.get("x"));    // only in a
        assertEquals(JqString.of("number"), obj.get("y"));     // integer + number → number
        assertEquals(JqString.of("boolean"), obj.get("z"));    // only in b
    }

    // ========================================================================
    //  serializeToBytes tests
    // ========================================================================

    @Test
    void testSerializeToBytesScalars() {
        assertBytesEquivalent(JqNull.NULL);
        assertBytesEquivalent(JqBoolean.TRUE);
        assertBytesEquivalent(JqBoolean.FALSE);
        assertBytesEquivalent(JqNumber.of(0));
        assertBytesEquivalent(JqNumber.of(42));
        assertBytesEquivalent(JqNumber.of(-1));
        assertBytesEquivalent(JqNumber.of(Long.MAX_VALUE));
        assertBytesEquivalent(JqNumber.of(Long.MIN_VALUE));
        assertBytesEquivalent(JqNumber.of(3.14));
        assertBytesEquivalent(JqString.of("hello"));
        assertBytesEquivalent(JqString.of(""));
    }

    @Test
    void testSerializeToBytesObject() {
        assertBytesEquivalent(JqValues.parse("{\"name\":\"Alice\",\"age\":30}"));
        assertBytesEquivalent(JqValues.parse("{}"));
    }

    @Test
    void testSerializeToBytesArray() {
        assertBytesEquivalent(JqValues.parse("[1,2,3]"));
        assertBytesEquivalent(JqValues.parse("[]"));
        assertBytesEquivalent(JqValues.parse("[\"a\",\"b\",\"c\"]"));
    }

    @Test
    void testSerializeToBytesNested() {
        assertBytesEquivalent(JqValues.parse(
                "{\"users\":[{\"name\":\"Alice\",\"scores\":[95,87]},{\"name\":\"Bob\",\"scores\":[]}]}"));
    }

    @Test
    void testSerializeToBytesUnicode() {
        // Multi-byte UTF-8: café, emoji, CJK
        assertBytesEquivalent(JqString.of("caf\u00e9"));       // 2-byte UTF-8
        assertBytesEquivalent(JqString.of("\u4e16\u754c"));     // 3-byte UTF-8 (Chinese: 世界)
        assertBytesEquivalent(JqString.of("hello \ud83d\ude00")); // 4-byte UTF-8 (emoji)
    }

    @Test
    void testSerializeToBytesEscapedStrings() {
        assertBytesEquivalent(JqString.of("line1\nline2"));
        assertBytesEquivalent(JqString.of("tab\there"));
        assertBytesEquivalent(JqString.of("quote\"inside"));
        assertBytesEquivalent(JqString.of("back\\slash"));
        assertBytesEquivalent(JqString.of("\b\f\r"));
    }

    @Test
    void testSerializeToBytesRoundTrip() {
        // Parse from bytes, serialize back to bytes, parse again — must be equal
        String json = "{\"name\":\"Alice\",\"age\":30,\"scores\":[95,87.5],\"active\":true,\"data\":null}";
        byte[] original = json.getBytes(StandardCharsets.UTF_8);
        JqValue parsed = JqValues.parse(original);
        byte[] serialized = JqValues.serializeToBytes(parsed);
        JqValue reparsed = JqValues.parse(serialized);
        assertEquals(parsed, reparsed, "Round-trip parse→bytes→parse should produce equal values");
    }

    @Test
    void testSerializeToBytesRoundTripFromBytes() {
        // Parse from bytes (creates deferred-bytes strings), serialize to bytes
        // This exercises the zero-copy path for deferred-bytes strings
        String json = "{\"host\":\"server01\",\"cpu\":0.75,\"mem\":1024,\"tags\":[\"prod\",\"us-east\"]}";
        byte[] input = json.getBytes(StandardCharsets.UTF_8);
        JqValue parsed = JqValues.parse(input);
        byte[] output = JqValues.serializeToBytes(parsed);
        // Verify byte-for-byte equivalence with the char-based path
        String fromBytes = new String(output, StandardCharsets.UTF_8);
        assertEquals(parsed.toJsonString(), fromBytes,
                "Byte serialization should produce same output as char serialization");
    }

    @Test
    void testSerializeToBytesLargeDocument() {
        // Build a ~100KB document
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < 1000; i++) {
            if (i > 0) sb.append(",");
            sb.append("\"field_").append(i).append("\":\"value_").append(i).append("\"");
        }
        sb.append("}");
        JqValue large = JqValues.parse(sb.toString());
        assertBytesEquivalent(large);
    }

    @Test
    void testSerializeToBytesNullValues() {
        assertBytesEquivalent(JqValues.parse("{\"a\":null,\"b\":[null,null]}"));
    }

    @Test
    void testSerializeToBytesNumberFormats() {
        // Various number formats
        assertBytesEquivalent(JqValues.parse("0"));
        assertBytesEquivalent(JqValues.parse("-0"));
        assertBytesEquivalent(JqValues.parse("1e10"));
        assertBytesEquivalent(JqValues.parse("3.14159265358979323846"));
    }

    @Test
    void testSerializeToBytesPreSizedFromParsedBytes() {
        // Parsed from byte[] — estimatedSizeInBytes is set, should use pre-sized path
        String json = "{\"name\":\"Alice\",\"scores\":[95,87],\"active\":true}";
        byte[] input = json.getBytes(StandardCharsets.UTF_8);
        JqValue parsed = JqValues.parse(input);
        assertTrue(parsed.estimatedSizeInBytes() > 1, "Parsed value should have estimated size");
        byte[] output = JqValues.serializeToBytes(parsed);
        // Verify correctness
        assertEquals(parsed.toJsonString(), new String(output, StandardCharsets.UTF_8));
    }

    @Test
    void testSerializeToBytesPreSizedRoundTrip() {
        // Parse from bytes → serialize to bytes → parse again — must be equal
        String json = "{\"data\":[{\"x\":1},{\"x\":2},{\"x\":3}],\"count\":3}";
        byte[] input = json.getBytes(StandardCharsets.UTF_8);
        JqValue first = JqValues.parse(input);
        byte[] serialized = JqValues.serializeToBytes(first);
        JqValue second = JqValues.parse(serialized);
        assertEquals(first, second);
    }

    @Test
    void testSerializeToBytesFallbackForProgrammatic() {
        // Programmatic value — estimatedSizeInBytes is 1, uses thread-local fallback
        JqObject obj = JqObject.builder().put("key", "value").build();
        assertEquals(1, obj.estimatedSizeInBytes());
        byte[] output = JqValues.serializeToBytes(obj);
        assertEquals("{\"key\":\"value\"}", new String(output, StandardCharsets.UTF_8));
    }

    /** Assert that serializeToBytes produces the same output as toJsonString().getBytes(UTF_8) */
    private void assertBytesEquivalent(JqValue value) {
        byte[] fromBytes = JqValues.serializeToBytes(value);
        byte[] fromString = value.toJsonString().getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(fromString, fromBytes,
                "serializeToBytes should produce same output as toJsonString().getBytes() for: "
                        + value.toJsonString());
    }

    // ========================================================================
    //  estimatedSizeInBytes tests
    // ========================================================================

    @Test
    void testEstimatedSizeBytesParseByteArray() {
        String json = "{\"name\":\"Alice\",\"age\":30}";
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        JqValue value = JqValues.parse(bytes);
        assertEquals(bytes.length, value.estimatedSizeInBytes(),
                "parse(byte[]) should set estimatedSizeInBytes to input length");
    }

    @Test
    void testEstimatedSizeBytesParseByteArrayOffset() {
        String json = "{\"x\":1}";
        byte[] padded = ("   " + json + "   ").getBytes(StandardCharsets.UTF_8);
        // parse(byte[], offset, length) — length is the full region including whitespace
        JqValue value = JqValues.parse(padded, 0, padded.length);
        assertEquals(padded.length, value.estimatedSizeInBytes());
    }

    @Test
    void testEstimatedSizeBytesParseString() {
        String json = "{\"name\":\"Alice\",\"age\":30}";
        JqValue value = JqValues.parse(json);
        assertEquals(json.length(), value.estimatedSizeInBytes(),
                "parse(String) should set estimatedSizeInBytes to string length");
    }

    @Test
    void testEstimatedSizeBytesParseArrayRoot() {
        String json = "[1,2,3,4,5]";
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        JqValue value = JqValues.parse(bytes);
        assertInstanceOf(JqArray.class, value);
        assertEquals(bytes.length, value.estimatedSizeInBytes());
    }

    @Test
    void testEstimatedSizeBytesProgrammaticObject() {
        JqObject obj = JqObject.builder().put("a\u202Eb", 1).build();
        assertEquals(1, obj.estimatedSizeInBytes(),
                "Programmatic values should return 1 (default)");
    }

    @Test
    void testEstimatedSizeBytesProgrammaticArray() {
        JqArray arr = JqArray.of(JqNumber.of(1), JqNumber.of(2));
        assertEquals(1, arr.estimatedSizeInBytes(),
                "Programmatic values should return 1 (default)");
    }

    @Test
    void testEstimatedSizeBytesScalars() {
        assertEquals(1, JqNull.NULL.estimatedSizeInBytes());
        assertEquals(1, JqBoolean.TRUE.estimatedSizeInBytes());
        assertEquals(1, JqBoolean.FALSE.estimatedSizeInBytes());
        assertEquals(1, JqNumber.of(42).estimatedSizeInBytes());
        assertEquals(1, JqString.of("hello").estimatedSizeInBytes());
    }

    @Test
    void testEstimatedSizeBytesNestedNotSet() {
        // Only root values get the source length — nested values return default
        String json = "{\"inner\":{\"a\":1}}";
        JqValue root = JqValues.parse(json.getBytes(StandardCharsets.UTF_8));
        JqValue inner = ((JqObject) root).get("inner");
        assertEquals(1, inner.estimatedSizeInBytes(),
                "Nested objects should return 1 (only root has source length)");
    }

    @Test
    void testEstimatedSizeBytesEmptyContainers() {
        assertEquals(1, JqObject.EMPTY.estimatedSizeInBytes());
        assertEquals(1, JqArray.EMPTY.estimatedSizeInBytes());
    }

    @Test
    void testEstimatedSizeBytesParseAll() {
        // JSONL: each root value gets its own source length
        String jsonl = "{\"a\":1}\n{\"b\":2,\"c\":3}";
        byte[] bytes = jsonl.getBytes(StandardCharsets.UTF_8);
        List<JqValue> values = JqValues.parseAll(bytes);
        assertEquals(2, values.size());
        assertEquals("{\"a\":1}".length(), values.get(0).estimatedSizeInBytes());
        assertEquals("{\"b\":2,\"c\":3}".length(), values.get(1).estimatedSizeInBytes());
    }

    @Test
    void testEstimatedSizeBytesLargeDocument() {
        // Build a multi-KB document
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < 500; i++) {
            if (i > 0) sb.append(",");
            sb.append("\"field_").append(i).append("\":\"value_").append(i).append("\"");
        }
        sb.append("}");
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        JqValue value = JqValues.parse(bytes);
        assertEquals(bytes.length, value.estimatedSizeInBytes());
        assertTrue(value.estimatedSizeInBytes() > 5000, "Should be > 5KB");
    }

    @Test
    void testEstimatedSizeBytesParseStrictMatchesParse() {
        // Object root (byte[], offset/length, String, CompiledKeys)
        String objJson = "{\"name\":\"Alice\",\"age\":30,\"nested\":{\"k\":1}}";
        byte[] objBytes = objJson.getBytes(StandardCharsets.UTF_8);
        JqValue strictObj = JqValues.parseStrict(objBytes);
        assertEquals(JqValues.parse(objBytes).estimatedSizeInBytes(), strictObj.estimatedSizeInBytes());
        assertEquals(objBytes.length, strictObj.estimatedSizeInBytes());
        assertEquals(1, ((JqObject) strictObj).get("nested").estimatedSizeInBytes(),
                "Nested objects should stay 1 under parseStrict");

        assertEquals(objBytes.length, JqValues.parseStrict(objJson).estimatedSizeInBytes());

        byte[] padded = ("xx" + objJson + "yy").getBytes(StandardCharsets.UTF_8);
        JqValue strictSlice = JqValues.parseStrict(padded, 2, objBytes.length, ParseOptions.defaults());
        assertEquals(objBytes.length, strictSlice.estimatedSizeInBytes());

        CompiledKeys schema = CompiledKeys.of("name", "age", "nested");
        assertEquals(objBytes.length,
                JqValues.parseStrict(objBytes, ParseOptions.defaults(), schema).estimatedSizeInBytes());

        // Array root
        String arrJson = "[1,2,3,4,5]";
        byte[] arrBytes = arrJson.getBytes(StandardCharsets.UTF_8);
        JqValue strictArr = JqValues.parseStrict(arrBytes);
        assertInstanceOf(JqArray.class, strictArr);
        assertEquals(JqValues.parse(arrBytes).estimatedSizeInBytes(), strictArr.estimatedSizeInBytes());
        assertEquals(arrBytes.length, strictArr.estimatedSizeInBytes());

        // Empty singletons and scalars must stay 1
        assertEquals(1, JqValues.parseStrict("{}").estimatedSizeInBytes());
        assertEquals(1, JqValues.parseStrict("[]").estimatedSizeInBytes());
        assertEquals(1, JqValues.parseStrict("null").estimatedSizeInBytes());
        assertEquals(1, JqValues.parseStrict("true").estimatedSizeInBytes());
        assertEquals(1, JqValues.parseStrict("42").estimatedSizeInBytes());
        assertEquals(1, JqValues.parseStrict("\"hello\"").estimatedSizeInBytes());
        assertEquals(1, JqObject.EMPTY.estimatedSizeInBytes());
        assertEquals(1, JqArray.EMPTY.estimatedSizeInBytes());

        // Verify byte serialization paths see the known estimate (headroom on
        // serializeToByteOutput, exact-fit return on serializeToBytes)
        JqValues.SerializedBytes serialized = JqValues.serializeToByteOutput(strictObj);
        assertEquals(JqValues.withSerializeHeadroom(objBytes.length), serialized.data().length);
        assertEquals(objBytes.length, serialized.length());
        assertArrayEquals(objBytes, java.util.Arrays.copyOf(serialized.data(), serialized.length()));
        assertArrayEquals(objBytes, JqValues.serializeToBytes(strictObj));
    }

    // ========================================================================
    //  Concurrent parsing tests (issue #50)
    // ========================================================================

    @Test
    void testConcurrentByteParsingNoException() throws Exception {
        // Multiple threads parsing JSON with overlapping field names concurrently.
        // Before issue #50 fix, this could cause ArrayIndexOutOfBoundsException
        // in internKeyWithHash due to torn reads across parallel arrays.
        int threadCount = 8;
        int iterationsPerThread = 500;
        var errors = new java.util.concurrent.ConcurrentLinkedQueue<Throwable>();
        var latch = new java.util.concurrent.CountDownLatch(threadCount);

        // Different JSON documents with overlapping and unique keys
        String[] jsons = {
                "{\"name\":\"Alice\",\"age\":30,\"hostname\":\"server01\",\"mem.util.used\":42}",
                "{\"name\":\"Bob\",\"value\":3.14,\"hostname\":\"server02\",\"cpu.idle\":0.95}",
                "{\"type\":\"metric\",\"timestamp\":1234567890,\"hostname\":\"server03\"}",
                "{\"id\":1,\"data\":{\"nested\":true,\"values\":[1,2,3]},\"hostname\":\"server04\"}",
                "{\"long_field_name_one\":1,\"long_field_name_two\":2,\"long_field_name_three\":3}",
                "{\"a\":1,\"ab\":2,\"abc\":3,\"abcd\":4,\"abcde\":5,\"abcdefghijklm\":13}",
                "{\"x\":\"hello\",\"y\":\"world\",\"z\":true,\"w\":null}",
                "{\"metric.cpu.user\":0.5,\"metric.cpu.system\":0.1,\"metric.mem.used\":1024}",
        };

        Thread[] threads = new Thread[threadCount];
        for (int t = 0; t < threadCount; t++) {
            int threadId = t;
            threads[t] = new Thread(() -> {
                try {
                    for (int i = 0; i < iterationsPerThread; i++) {
                        String json = jsons[threadId % jsons.length];
                        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                        // Parse from bytes (exercises internKeyWithHash)
                        JqValue fromBytes = JqValues.parse(bytes);
                        // Parse from String (exercises internKeyFromString)
                        JqValue fromString = JqValues.parse(json);
                        // Verify correctness
                        assertEquals(fromString, fromBytes,
                                "Thread " + threadId + " iter " + i + ": byte/string parse mismatch");
                        // Exercise serialization (uses internedJsonKey/internedJsonKeyBytes)
                        String serialized = fromBytes.toJsonString();
                        byte[] serializedBytes = JqValues.serializeToBytes(fromBytes);
                        assertEquals(serialized, new String(serializedBytes, StandardCharsets.UTF_8),
                                "Thread " + threadId + " iter " + i + ": serialization mismatch");
                    }
                } catch (Throwable e) {
                    errors.add(e);
                } finally {
                    latch.countDown();
                }
            });
            threads[t].start();
        }

        latch.await(30, java.util.concurrent.TimeUnit.SECONDS);
        if (!errors.isEmpty()) {
            Throwable first = errors.poll();
            fail("Concurrent parsing failed with " + errors.size() + " additional error(s): "
                    + first.getClass().getSimpleName() + ": " + first.getMessage(), first);
        }
    }

    @Test
    void testConcurrentParsingCorrectness() throws Exception {
        // Verify that concurrent parsing produces correct results for each thread.
        int threadCount = 4;
        int iterations = 200;
        var errors = new java.util.concurrent.ConcurrentLinkedQueue<Throwable>();
        var latch = new java.util.concurrent.CountDownLatch(threadCount);

        Thread[] threads = new Thread[threadCount];
        for (int t = 0; t < threadCount; t++) {
            int threadId = t;
            threads[t] = new Thread(() -> {
                try {
                    // Each thread parses its own unique document
                    String json = "{\"thread\":" + threadId + ",\"data\":{\"id\":" + threadId
                            + ",\"name\":\"thread-" + threadId + "\",\"values\":[" + threadId + "]}}";
                    byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                    for (int i = 0; i < iterations; i++) {
                        JqValue value = JqValues.parse(bytes);
                        JqObject obj = (JqObject) value;
                        assertEquals(threadId, obj.get("thread").intValue(),
                                "Thread " + threadId + ": wrong thread field");
                        JqObject data = (JqObject) obj.get("data");
                        assertEquals(threadId, data.get("id").intValue(),
                                "Thread " + threadId + ": wrong id field");
                        assertEquals("thread-" + threadId, data.get("name").stringValue(),
                                "Thread " + threadId + ": wrong name field");
                    }
                } catch (Throwable e) {
                    errors.add(e);
                } finally {
                    latch.countDown();
                }
            });
            threads[t].start();
        }

        latch.await(30, java.util.concurrent.TimeUnit.SECONDS);
        if (!errors.isEmpty()) {
            Throwable first = errors.poll();
            fail("Concurrent parsing correctness failed: "
                    + first.getClass().getSimpleName() + ": " + first.getMessage(), first);
        }
    }

    // ========================================================================
    //  Key sharing tests (issue #48)
    // ========================================================================

    @Test
    void testKeysSharingUniformArrayFromBytes() {
        // Array of objects with identical keys — keys[] should be shared
        String json = "[{\"a\":1,\"b\":2},{\"a\":3,\"b\":4},{\"a\":5,\"b\":6}]";
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        JqArray arr = (JqArray) JqValues.parse(bytes);
        assertEquals(3, arr.size());

        // All objects should have correct values
        JqObject obj0 = (JqObject) arr.get(0);
        JqObject obj1 = (JqObject) arr.get(1);
        JqObject obj2 = (JqObject) arr.get(2);
        assertEquals(1, obj0.get("a").intValue());
        assertEquals(4, obj1.get("b").intValue());
        assertEquals(5, obj2.get("a").intValue());
    }

    @Test
    void testKeysSharingUniformArrayFromString() {
        // Same test from String parser
        String json = "[{\"x\":10,\"y\":20},{\"x\":30,\"y\":40}]";
        JqArray arr = (JqArray) JqValues.parse(json);
        assertEquals(2, arr.size());
        assertEquals(10, ((JqObject) arr.get(0)).get("x").intValue());
        assertEquals(40, ((JqObject) arr.get(1)).get("y").intValue());
    }

    @Test
    void testKeysSharingNonUniformArray() {
        // Objects with different keys — should still work correctly
        String json = "[{\"a\":1,\"b\":2},{\"c\":3,\"d\":4},{\"a\":5,\"b\":6}]";
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        JqArray arr = (JqArray) JqValues.parse(bytes);
        assertEquals(3, arr.size());
        assertEquals(1, ((JqObject) arr.get(0)).get("a").intValue());
        assertEquals(3, ((JqObject) arr.get(1)).get("c").intValue());
        assertEquals(5, ((JqObject) arr.get(2)).get("a").intValue());
    }

    @Test
    void testKeysSharingDifferentValuesSameKeys() {
        // Ensure values are independent even when keys are shared
        String json = "[{\"name\":\"Alice\",\"age\":30},{\"name\":\"Bob\",\"age\":25}]";
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        JqArray arr = (JqArray) JqValues.parse(bytes);
        JqObject alice = (JqObject) arr.get(0);
        JqObject bob = (JqObject) arr.get(1);
        assertEquals("Alice", alice.get("name").stringValue());
        assertEquals("Bob", bob.get("name").stringValue());
        assertEquals(30, alice.get("age").intValue());
        assertEquals(25, bob.get("age").intValue());
    }

    @Test
    void testKeysSharingLargeUniformArray() {
        // Simulates PCP-like data: many objects with the same keys
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < 100; i++) {
            if (i > 0) sb.append(",");
            sb.append("{\"metric\":").append(i)
                    .append(",\"host\":\"server").append(i % 5).append("\"")
                    .append(",\"value\":").append(i * 1.5).append("}");
        }
        sb.append("]");
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        JqArray arr = (JqArray) JqValues.parse(bytes);
        assertEquals(100, arr.size());

        // Verify all values are correct
        for (int i = 0; i < 100; i++) {
            JqObject obj = (JqObject) arr.get(i);
            assertEquals(i, obj.get("metric").intValue());
            assertEquals("server" + (i % 5), obj.get("host").stringValue());
        }
    }

    @Test
    void testKeysSharingRoundTrip() {
        // Parse → serialize → reparse — key sharing should not affect output
        String json = "[{\"a\":1,\"b\":\"x\"},{\"a\":2,\"b\":\"y\"},{\"a\":3,\"b\":\"z\"}]";
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        JqValue parsed = JqValues.parse(bytes);
        byte[] serialized = JqValues.serializeToBytes(parsed);
        JqValue reparsed = JqValues.parse(serialized);
        assertEquals(parsed, reparsed, "Round-trip should produce equal values with key sharing");
    }

    @Test
    void testKeysSharingNestedArrays() {
        // Nested arrays of uniform objects
        String json = "{\"data\":[[{\"a\":1},{\"a\":2}],[{\"b\":3},{\"b\":4}]]}";
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        JqValue parsed = JqValues.parse(bytes);
        JqObject root = (JqObject) parsed;
        JqArray outer = (JqArray) root.get("data");
        JqArray inner0 = (JqArray) outer.get(0);
        JqArray inner1 = (JqArray) outer.get(1);
        assertEquals(1, ((JqObject) inner0.get(0)).get("a").intValue());
        assertEquals(2, ((JqObject) inner0.get(1)).get("a").intValue());
        assertEquals(3, ((JqObject) inner1.get(0)).get("b").intValue());
        assertEquals(4, ((JqObject) inner1.get(1)).get("b").intValue());
    }

    @Test
    void testKeysSharingEmptyAndSingletonArrays() {
        // Edge cases: empty array, single-element array
        assertEquals(JqArray.EMPTY, JqValues.parse("[]".getBytes(StandardCharsets.UTF_8)));
        JqArray single = (JqArray) JqValues.parse("[{\"a\":1}]".getBytes(StandardCharsets.UTF_8));
        assertEquals(1, single.size());
        assertEquals(1, ((JqObject) single.get(0)).get("a").intValue());
    }

    // ---- JqObject.ofEntries auto-wrapping ----

    @Test
    void ofEntries_empty() {
        JqObject obj = JqObject.ofEntries();
        assertEquals(JqObject.EMPTY, obj);
    }

    @Test
    void ofEntries_stringValues() {
        JqObject obj = JqObject.ofEntries("type", "header", "text", "hello");
        assertEquals(JqString.of("header"), obj.get("type"));
        assertEquals(JqString.of("hello"), obj.get("text"));
    }

    @Test
    void ofEntries_mixedTypes() {
        JqObject obj = JqObject.ofEntries(
                "name", "Alice",
                "age", 30,
                "score", 95.5,
                "active", true,
                "data", JqNull.NULL
        );
        assertEquals(JqString.of("Alice"), obj.get("name"));
        assertEquals(JqNumber.of(30), obj.get("age"));
        assertEquals(95.5, obj.get("score").doubleValue(), 0.001);
        assertEquals(JqBoolean.TRUE, obj.get("active"));
        assertEquals(JqNull.NULL, obj.get("data"));
    }

    @Test
    void ofEntries_nullValue() {
        JqObject obj = JqObject.ofEntries("key", null);
        assertEquals(JqNull.NULL, obj.get("key"));
    }

    @Test
    void ofEntries_jqValuePassthrough() {
        JqArray arr = JqArray.of(java.util.List.of(JqNumber.of(1)));
        JqObject nested = JqObject.ofEntries("inner", arr);
        assertSame(arr, nested.get("inner"));
    }

    @Test
    void ofEntries_oddArgCount() {
        assertThrows(IllegalArgumentException.class, () -> JqObject.ofEntries("key"));
    }

    @Test
    void ofEntries_nonStringKey() {
        assertThrows(IllegalArgumentException.class, () -> JqObject.ofEntries(42, "value"));
    }

    @Test
    void ofEntries_unsupportedValueType() {
        assertThrows(IllegalArgumentException.class, () -> JqObject.ofEntries("key", new Object()));
    }

    @Test
    void ofEntries_preservesInsertionOrder() {
        JqObject obj = JqObject.ofEntries("z", "last", "a", "first", "m", "middle");
        var keys = new java.util.ArrayList<>(obj.keys());
        assertEquals(java.util.List.of("z", "a", "m"), keys);
    }

    @Test
    void ofEntries_nestedObject() {
        // Simulates Slack Block Kit pattern that prompted this feature
        JqObject block = JqObject.ofEntries(
                "type", "header",
                "text", JqObject.ofEntries(
                        "type", "plain_text",
                        "text", "Change detected"
                )
        );
        assertEquals("header", block.get("type").stringValue());
        assertEquals("plain_text", block.get("text").getField("type").stringValue());
        assertEquals("Change detected", block.get("text").getField("text").stringValue());
    }

    // ---- tryGet (Optional-based field access) ----

    @Test
    void tryGet_presentField() {
        JqObject obj = (JqObject) JqValues.parse("{\"name\":\"Alice\",\"age\":30}");
        var name = obj.tryGet("name");
        assertTrue(name.isPresent());
        assertEquals("Alice", name.get().stringValue());
    }

    @Test
    void tryGet_missingField() {
        JqObject obj = (JqObject) JqValues.parse("{\"name\":\"Alice\"}");
        var missing = obj.tryGet("email");
        assertTrue(missing.isEmpty());
    }

    @Test
    void tryGet_nullValueField() {
        // Key present with JSON null value — should return Optional.of(JqNull.NULL),
        // NOT Optional.empty(). This distinguishes "key absent" from "key is null".
        JqObject obj = (JqObject) JqValues.parse("{\"data\":null}");
        var data = obj.tryGet("data");
        assertTrue(data.isPresent());
        assertEquals(JqNull.NULL, data.get());
    }

    @Test
    void tryGet_emptyObject() {
        JqObject obj = JqObject.EMPTY;
        assertTrue(obj.tryGet("anything").isEmpty());
    }

    @Test
    void tryGet_mapWithDefault() {
        JqObject obj = (JqObject) JqValues.parse("{\"timeout\":30}");
        // Present field — map extracts value
        long timeout = obj.tryGet("timeout").map(v -> v.asLong(0)).orElse(60L);
        assertEquals(30L, timeout);
        // Missing field — uses default
        long retries = obj.tryGet("retries").map(v -> v.asLong(0)).orElse(3L);
        assertEquals(3L, retries);
    }

    @Test
    void tryGet_ifPresent() {
        JqObject obj = (JqObject) JqValues.parse("{\"callback\":\"http://example.com\"}");
        var found = new boolean[]{false};
        obj.tryGet("callback").ifPresent(v -> found[0] = true);
        assertTrue(found[0]);
        obj.tryGet("missing").ifPresent(v -> fail("Should not be called"));
    }

    @Test
    void tryGet_orElseJqValue() {
        JqObject obj = (JqObject) JqValues.parse("{\"port\":8080}");
        JqValue port = obj.tryGet("port").orElse(JqNumber.of(3000));
        assertEquals(JqNumber.of(8080), port);
        JqValue host = obj.tryGet("host").orElse(JqString.of("localhost"));
        assertEquals(JqString.of("localhost"), host);
    }

    @Test
    void tryGet_onJqValue_nonObject() {
        // tryGet on non-object JqValue types returns empty
        assertTrue(JqString.of("hello").tryGet("key").isEmpty());
        assertTrue(JqNumber.of(42).tryGet("key").isEmpty());
        assertTrue(JqBoolean.TRUE.tryGet("key").isEmpty());
        assertTrue(JqNull.NULL.tryGet("key").isEmpty());
        assertTrue(JqArray.of(List.of(JqNumber.of(1))).tryGet("key").isEmpty());
    }

    @Test
    void tryGet_onJqValue_object() {
        // tryGet on JqValue that IS an object — delegates to JqObject.tryGet
        JqValue value = JqValues.parse("{\"x\":1}");
        var x = value.tryGet("x");
        assertTrue(x.isPresent());
        assertEquals(JqNumber.of(1), x.get());
        assertTrue(value.tryGet("y").isEmpty());
    }

    @Test
    void tryGet_eliminatesHasGetPattern() {
        // This test documents the pattern that tryGet replaces:
        // Before: config.has(KEY) ? config.get(KEY).asString(null) : null
        // After:  config.tryGet(KEY).map(v -> v.asString(null)).orElse(null)
        JqObject config = (JqObject) JqValues.parse("{\"filter\":\".name\",\"other\":null}");

        // Present string field
        String filter = config.tryGet("filter").map(v -> v.asString(null)).orElse(null);
        assertEquals(".name", filter);

        // Missing field
        String missing = config.tryGet("missing").map(v -> v.asString(null)).orElse(null);
        assertNull(missing);

        // Present field with null value — returns null via asString(null) on JqNull
        String other = config.tryGet("other").map(v -> v.asString(null)).orElse(null);
        assertNull(other);
    }

    @Test
    void tryGet_singleFieldObject() {
        // Tests the size==1 fast path
        JqObject obj = JqObject.of("only", JqString.of("value"));
        assertTrue(obj.tryGet("only").isPresent());
        assertEquals("value", obj.tryGet("only").get().stringValue());
        assertTrue(obj.tryGet("other").isEmpty());
    }

    @Test
    void tryGet_largeObject() {
        // Tests the hash-index path (> HASH_THRESHOLD keys)
        var builder = JqObject.builder(40);
        for (int i = 0; i < 40; i++) {
            builder.put("field" + i, (long) i);
        }
        JqObject obj = builder.build();
        assertTrue(obj.tryGet("field0").isPresent());
        assertEquals(JqNumber.of(0), obj.tryGet("field0").get());
        assertTrue(obj.tryGet("field39").isPresent());
        assertEquals(JqNumber.of(39), obj.tryGet("field39").get());
        assertTrue(obj.tryGet("field40").isEmpty());
    }

    // ---- SWAR whitespace skipping (byte parser) ----

    @Test
    void parseBytes_prettyPrintedJson() {
        // Deep indentation exercises the SWAR whitespace skip path (>8 bytes of whitespace)
        String pretty = """
                {
                    "level1": {
                        "level2": {
                            "level3": {
                                "level4": {
                                    "value": 42,
                                    "name": "deep",
                                    "active": true,
                                    "data": null,
                                    "list": [1, 2, 3]
                                }
                            }
                        }
                    }
                }
                """;
        JqValue parsed = JqValues.parse(pretty.getBytes(StandardCharsets.UTF_8));
        assertInstanceOf(JqObject.class, parsed);
        assertEquals(42L, parsed.at("/level1/level2/level3/level4/value").longValue());
        assertEquals("deep", parsed.at("/level1/level2/level3/level4/name").stringValue());
        assertTrue(parsed.at("/level1/level2/level3/level4/active").booleanValue());
        assertTrue(parsed.at("/level1/level2/level3/level4/data").isNull());
        assertEquals(3, parsed.at("/level1/level2/level3/level4/list").length());
    }

    @Test
    void parseBytes_heavyWhitespace() {
        // 64 spaces of indentation — forces multiple SWAR iterations
        String indent = " ".repeat(64);
        String json = "{\n" + indent + "\"key\": \"value\"\n}";
        JqValue parsed = JqValues.parse(json.getBytes(StandardCharsets.UTF_8));
        assertInstanceOf(JqObject.class, parsed);
        assertEquals("value", ((JqObject) parsed).get("key").stringValue());
    }

    @Test
    void parseBytes_tabIndented() {
        // Tabs as whitespace
        String json = "{\n\t\t\t\"key\":\t\"value\",\n\t\t\t\"num\":\t42\n}";
        JqValue parsed = JqValues.parse(json.getBytes(StandardCharsets.UTF_8));
        assertInstanceOf(JqObject.class, parsed);
        assertEquals("value", ((JqObject) parsed).get("key").stringValue());
        assertEquals(42L, ((JqObject) parsed).get("num").longValue());
    }

    @Test
    void parseBytes_mixedWhitespace() {
        // Mix of spaces, tabs, newlines, carriage returns
        String json = "{ \t\n\r \"key\" \t:\n \"value\" \r\n }";
        JqValue parsed = JqValues.parse(json.getBytes(StandardCharsets.UTF_8));
        assertInstanceOf(JqObject.class, parsed);
        assertEquals("value", ((JqObject) parsed).get("key").stringValue());
    }

    @Test
    void parseBytes_compactJson() {
        // Compact JSON — no whitespace at all. SWAR path exits immediately.
        String json = "{\"a\":1,\"b\":[2,3],\"c\":{\"d\":true}}";
        JqValue parsed = JqValues.parse(json.getBytes(StandardCharsets.UTF_8));
        assertInstanceOf(JqObject.class, parsed);
        assertEquals(1L, parsed.getField("a").longValue());
        assertEquals(2, parsed.getField("b").length());
        assertTrue(parsed.at("/c/d").booleanValue());
    }

    @Test
    void parseBytes_roundTripPrettyPrinted() {
        // Parse compact, pretty-print, re-parse from bytes — verifies SWAR handles the output
        JqValue original = JqValues.parse("{\"users\":[{\"name\":\"Alice\",\"age\":30},{\"name\":\"Bob\",\"age\":25}]}");
        String pretty = JqValues.toPrettyJsonString(original);
        JqValue reparsed = JqValues.parse(pretty.getBytes(StandardCharsets.UTF_8));
        assertEquals(original, reparsed);
    }

    @Test
    void parseBytes_arrayWithWhitespace() {
        // Array elements separated by whitespace and newlines
        String json = "[\n  1,\n  2,\n  3,\n  4,\n  5,\n  6,\n  7,\n  8,\n  9,\n  10\n]";
        JqValue parsed = JqValues.parse(json.getBytes(StandardCharsets.UTF_8));
        assertInstanceOf(JqArray.class, parsed);
        assertEquals(10, parsed.length());
    }

    // ---- Byte-span APIs (jjq#96) ----

    @Test
    void internFieldNameRangeAscii() {
        byte[] src = "xxkey-1yykey-1zz".getBytes(StandardCharsets.UTF_8);
        String a = JqValues.internFieldName(src, 2, 7);
        assertEquals("key-1", a);
        // Same instance as the String interning (shared table)
        assertSame(JqValues.internFieldName("key-1"), a);
        // Sub-range of a larger buffer interns identically
        assertSame(a, JqValues.internFieldName(src, 9, 14));
    }

    @Test
    void internFieldNameRangeNonAscii() {
        String name = "clé";
        byte[] src = ("--" + name + "--").getBytes(StandardCharsets.UTF_8);
        String interned = JqValues.internFieldName(src, 2, src.length - 2);
        assertEquals(name, interned);
        assertSame(JqValues.internFieldName(name), interned);
    }

    @Test
    void internFieldNameRangeEmpty() {
        byte[] src = "ab".getBytes(StandardCharsets.UTF_8);
        assertEquals("", JqValues.internFieldName(src, 1, 1));
    }

    @Test
    void internedJsonKeyComputedLazily() {
        // Parse-only must not precompute serialization forms; first serialize
        // computes them, later serializes reuse them identically.
        String key = "lazyk" + System.nanoTime();
        JqValue doc = JqValues.parse("{\"" + key + "\":1}");
        String first = doc.toJsonString();
        String second = doc.toJsonString();
        assertEquals(first, second);
        assertTrue(first.contains("\"" + key + "\""));
        assertEquals("\"" + key + "\":", JqValues.internedJsonKey(JqValues.internFieldName(key)));
    }

    @Test
    void deferredBytesPublic() {
        // Contract: caller retains `source` while the JqString is reachable.
        byte[] src = "xxhello worldyy".getBytes(StandardCharsets.UTF_8);
        JqString s = JqString.deferredBytes(src, 2, 13, false);
        assertEquals("hello world", s.stringValue());
        assertEquals("\"hello world\"", s.toJsonString());
    }

    @Test
    void appendRawToBytesHandlesDeferredEscapedAndEagerStrings() {
        byte[] unicode = "café".getBytes(StandardCharsets.UTF_8);
        JqString clean = JqString.deferredBytes(unicode, 0, unicode.length, false);
        ByteOutput out = new ByteOutput(32);
        clean.appendRawToBytes(out);
        assertArrayEquals(unicode, out.toByteArray());

        byte[] escaped = "a\\nb".getBytes(StandardCharsets.UTF_8);
        JqString escapedString = JqString.deferredBytes(escaped, 0, escaped.length, true);
        out.reset();
        escapedString.appendRawToBytes(out);
        assertArrayEquals("a\nb".getBytes(StandardCharsets.UTF_8), out.toByteArray());

        out.reset();
        JqString.of("é\"x").appendRawToBytes(out);
        assertArrayEquals("é\"x".getBytes(StandardCharsets.UTF_8), out.toByteArray());

        // writeUTF8 must emit valid UTF-8 for unpaired surrogates (matches
        // String.getBytes(UTF_8): '?' replacement) while preserving pairs.
        out.reset();
        out.writeUTF8("a\uD800b");
        assertArrayEquals("a?b".getBytes(StandardCharsets.UTF_8), out.toByteArray());
        out.reset();
        out.writeUTF8("\uD83D\uDE00");
        assertArrayEquals("\uD83D\uDE00".getBytes(StandardCharsets.UTF_8), out.toByteArray());
    }

    @Test
    void aNameWithAnUnpairedSurrogateIsNotReturnedForItsReplacementBytes() {
        JqValues.internFieldName("\uD800-lone");
        JqObject parsed = (JqObject) JqValues.parse("{\"?-lone\":1}".getBytes(StandardCharsets.UTF_8));
        assertEquals(java.util.Set.of("?-lone"), parsed.keys());
    }

    @Test
    void aNameWithASurrogatePairIsStillReturnedForItsBytes() {
        String interned = JqValues.internFieldName("\uD83D\uDE00-pair");
        JqObject parsed = (JqObject) JqValues.parse("{\"\uD83D\uDE00-pair\":1}".getBytes(StandardCharsets.UTF_8));
        assertSame(interned, parsed.keys().iterator().next());
    }

    @Test
    void aSchemaKeyWithAnUnpairedSurrogateIsNotReturnedForItsReplacementBytes() {
        CompiledKeys schema = CompiledKeys.of("\uD800-schema");
        JqObject parsed = (JqObject) JqValues.parseStrict(
                "{\"?-schema\":1}".getBytes(StandardCharsets.UTF_8), ParseOptions.defaults(), schema);
        assertEquals(java.util.Set.of("?-schema"), parsed.keys());
    }

    @Test
    void aKeyInternedWithAnUnpairedSurrogateStillSerializesWithItsReplacementByte() {
        String key = JqValues.internFieldName("\uD800-bytes");
        byte[] bytes = JqValues.serializeToBytes(JqObject.builder().put(key, 1).build());
        assertEquals("{\"?-bytes\":1}", new String(bytes, StandardCharsets.ISO_8859_1));
    }

    @Test
    void keyShapeUnpairedSurrogateDoesNotMatchQuestionMark() {
        // Issue #267: KeyShape at key 0
        String json0 = "[{\"\\uD800-k\":1},{\"\\uD800-k\":2},{\"\\uD800-k\":3},{\"?-k\":4}]";
        JqArray arr0 = (JqArray) JqValues.parse(json0.getBytes(StandardCharsets.UTF_8));
        assertEquals(java.util.Set.of("\uD800-k"), ((JqObject) arr0.get(2)).keys());
        assertEquals(java.util.Set.of("?-k"), ((JqObject) arr0.get(3)).keys());

        // Issue #267: KeyShape at key i > 0
        String jsonLater = "[{\"a\":1,\"\\uD800-k\":1},{\"a\":2,\"\\uD800-k\":2},{\"a\":3,\"\\uD800-k\":3},{\"a\":4,\"?-k\":4}]";
        JqArray arrLater = (JqArray) JqValues.parse(jsonLater.getBytes(StandardCharsets.UTF_8));
        assertEquals(java.util.Set.of("a", "\uD800-k"), ((JqObject) arrLater.get(2)).keys());
        assertEquals(java.util.Set.of("a", "?-k"), ((JqObject) arrLater.get(3)).keys());

        // Valid surrogate pair still works cleanly through KeyShape promotion
        String jsonPair = "[{\"\\uD83D\\uDE00-k\":1},{\"\\uD83D\\uDE00-k\":2},{\"\\uD83D\\uDE00-k\":3},{\"\uD83D\uDE00-k\":4}]";
        JqArray arrPair = (JqArray) JqValues.parse(jsonPair.getBytes(StandardCharsets.UTF_8));
        assertEquals(java.util.Set.of("\uD83D\uDE00-k"), ((JqObject) arrPair.get(3)).keys());
    }

    @Test
    void cleanUtf8KeyRejectsUnpairedSurrogatesAndAcceptsPairs() {
        assertNull(JqValues.cleanUtf8Key("\uD800-k"));
        assertNull(JqValues.cleanUtf8Key("a\uDC00"));
        assertNull(JqValues.cleanUtf8Key("\uDC00\uD800"));
        assertNull(JqValues.cleanUtf8Key("end\uD800"));
        assertArrayEquals("\uD83D\uDE00-k".getBytes(StandardCharsets.UTF_8),
                JqValues.cleanUtf8Key("\uD83D\uDE00-k"));
    }

    @Test
    void tapeDocumentUnpairedSurrogateDoesNotCollideWithQuestionMark() {
        // Issue #267 audit: TapeParser.keysEqualSlow must compare decoded Strings, not re-encoded UTF-8
        byte[] json = "{\"\\uD800-k\":1,\"?-k\":2}".getBytes(StandardCharsets.UTF_8);
        JqDocument doc = JqValues.parseDocument(json);
        JqObject obj = (JqObject) doc.toJqValue();
        assertEquals(2, obj.size());
        assertEquals(JqNumber.of(1), obj.get("\uD800-k"));
        assertEquals(JqNumber.of(2), obj.get("?-k"));
    }

    // ---- JqObject ColdState and inline hashSlots (jjq#244) ----

    @Test
    void mapBackedObjectExercisesColdStateOperations() throws Exception {
        // Empty external map returns EMPTY singleton
        assertSame(JqObject.EMPTY, JqObject.ofTrusted(java.util.Map.of()));

        // TreeMap is not LinkedHashMap, so ofTrusted(Map) keeps map-backed mode (ColdState.externalMap)
        var raw = new java.util.TreeMap<String, JqValue>();
        raw.put("b", JqNumber.of(2));
        raw.put("a", JqNull.NULL);
        raw.put("c", JqObject.of("nested", JqNumber.of(10)));
        JqObject mapObj = JqObject.ofTrusted(java.util.Collections.unmodifiableMap(raw));

        assertFalse(mapObj.isArrayBacked());
        assertFalse(mapObj.sharesKeysWith(mapObj));
        assertEquals(3, mapObj.size());
        assertEquals("a", mapObj.keyAt(0));
        assertEquals("b", mapObj.keyAt(1));
        assertEquals("c", mapObj.keyAt(2));
        assertEquals(JqNull.NULL, mapObj.valueAt(0));
        assertEquals(JqNumber.of(2), mapObj.valueAt(1));
        assertThrows(IndexOutOfBoundsException.class, () -> mapObj.keyAt(3));
        assertThrows(IndexOutOfBoundsException.class, () -> mapObj.valueAt(3));

        // Lookups distinguish present-null from missing
        assertEquals(JqNull.NULL, mapObj.get("a"));
        assertEquals(JqNumber.of(2), mapObj.get("b"));
        assertEquals(JqNull.NULL, mapObj.get("missing"));
        assertEquals(java.util.Optional.of(JqNull.NULL), mapObj.tryGet("a"));
        assertEquals(java.util.Optional.of(JqNumber.of(2)), mapObj.tryGet("b"));
        assertEquals(java.util.Optional.empty(), mapObj.tryGet("missing"));
        assertTrue(mapObj.has("a"));
        assertFalse(mapObj.has("missing"));
        assertEquals(0, mapObj.indexOfKey("a"));
        assertEquals(1, mapObj.indexOfKey(new String("b")));
        assertEquals(-1, mapObj.indexOfKey("missing"));

        // Iteration, views, and cached sorted keys
        var seen = new java.util.ArrayList<String>();
        mapObj.forEach((k, v) -> seen.add(k + "=" + v.toJsonString()));
        assertEquals(List.of("a=null", "b=2", "c={\"nested\":10}"), seen);
        assertEquals(List.of(JqNull.NULL, JqNumber.of(2), JqObject.of("nested", JqNumber.of(10))),
                mapObj.valuesAsList());
        assertEquals(raw, mapObj.objectValue());
        JqArray sortedKeys = mapObj.sortedKeysAsArray();
        assertEquals(JqArray.of(JqString.of("a"), JqString.of("b"), JqString.of("c")), sortedKeys);
        assertSame(sortedKeys, mapObj.sortedKeysAsArray());
        assertSame(mapObj.sortedKeys(), mapObj.sortedKeys());

        // Source byte length coexists in ColdState alongside externalMap
        assertEquals(1, mapObj.estimatedSizeInBytes());
        mapObj.setSourceLengthBytes(777);
        assertEquals(777, mapObj.estimatedSizeInBytes());
        assertEquals(JqNumber.of(2), mapObj.get("b"));

        // Copy-on-write mutations and merges
        JqObject updated = mapObj.with("d", JqNumber.of(4));
        assertEquals(4, updated.size());
        assertEquals(JqNumber.of(4), updated.get("d"));
        assertSame(mapObj, mapObj.without("missing"));
        JqObject removed = mapObj.without("b");
        assertEquals(2, removed.size());
        assertFalse(removed.has("b"));
        assertSame(JqObject.EMPTY, JqObject.ofTrusted(java.util.Map.of("only", JqNumber.of(1))).without("only"));

        JqObject arrOther = JqObject.ofEntries("b", 20, "c", JqObject.of("extra", 99), "d", 4);
        assertEquals(JqValues.parse("{\"a\":null,\"b\":20,\"c\":{\"extra\":99},\"d\":4}"),
                mapObj.merge(arrOther));
        assertEquals(JqValues.parse("{\"b\":2,\"c\":{\"nested\":10},\"d\":4,\"a\":null}"),
                arrOther.merge(mapObj));
        assertSame(mapObj, mapObj.merge(JqObject.EMPTY));
        assertSame(mapObj, JqObject.EMPTY.merge(mapObj));

        assertEquals(JqValues.parse("{\"a\":null,\"b\":20,\"c\":{\"nested\":10,\"extra\":99},\"d\":4}"),
                mapObj.deepMerge(arrOther));
        assertEquals(JqValues.parse("{\"b\":2,\"c\":{\"extra\":99,\"nested\":10},\"d\":4,\"a\":null}"),
                arrOther.deepMerge(mapObj));
        JqObject mapOther = JqObject.ofTrusted(java.util.Map.of("c", JqObject.ofTrusted(java.util.Map.of("extra", JqNumber.of(99)))));
        assertEquals(JqValues.parse("{\"a\":null,\"b\":2,\"c\":{\"nested\":10,\"extra\":99}}"),
                mapObj.deepMerge(mapOther));

        // Serialization (text, StringBuilder, bytes) and equality/hashCode parity
        String expectedJson = "{\"a\":null,\"b\":2,\"c\":{\"nested\":10}}";
        assertEquals(expectedJson, mapObj.toJsonString());
        var sb = new StringBuilder();
        mapObj.appendTo(sb);
        assertEquals(expectedJson, sb.toString());
        assertEquals(expectedJson, new String(JqValues.serializeToBytes(mapObj), StandardCharsets.UTF_8));

        JqObject equivArray = (JqObject) JqValues.parse(expectedJson);
        assertEquals(equivArray, mapObj);
        assertEquals(mapObj, equivArray);
        assertEquals(equivArray.hashCode(), mapObj.hashCode());
        assertEquals(0, mapObj.compareTo(equivArray));

        // Java serialization proxy converts map-backed to array-backed cleanly
        var baos = new java.io.ByteArrayOutputStream();
        try (var oos = new java.io.ObjectOutputStream(baos)) {
            oos.writeObject(mapObj);
        }
        JqObject deserialized;
        try (var ois = new java.io.ObjectInputStream(new java.io.ByteArrayInputStream(baos.toByteArray()))) {
            deserialized = (JqObject) ois.readObject();
        }
        assertTrue(deserialized.isArrayBacked());
        assertEquals(mapObj, deserialized);
        assertEquals(expectedJson, deserialized.toJsonString());
    }

    @Test
    void arrayBackedLazyColdStateCachesIdentityAndSourceLength() {
        JqObject obj = JqObject.builder().put("z", 1).put("a", 2).put("m", 3).build();
        assertTrue(obj.isArrayBacked());
        // Before ColdState allocation
        assertEquals(1, obj.estimatedSizeInBytes());

        // Populate ColdState via setSourceLengthBytes, mapView, and sortedKeys
        obj.setSourceLengthBytes(512);
        assertEquals(512, obj.estimatedSizeInBytes());

        var mv1 = obj.objectValue();
        var mv2 = obj.objectValue();
        assertSame(mv1, mv2);
        assertEquals(3, mv1.size());
        assertFalse(mv1.isEmpty());
        assertEquals(JqNumber.of(2), mv1.get("a"));
        assertNull(mv1.get("missing"));
        assertTrue(mv1.containsKey("m"));
        assertFalse(mv1.containsKey("missing"));
        assertEquals(List.of("z", "a", "m"), new java.util.ArrayList<>(mv1.keySet()));

        JqArray sk1 = obj.sortedKeysAsArray();
        JqArray sk2 = obj.sortedKeysAsArray();
        assertSame(sk1, sk2);
        assertEquals(JqArray.of(JqString.of("a"), JqString.of("m"), JqString.of("z")), sk1);
        assertSame(obj.sortedKeys(), obj.sortedKeys());
        assertArrayEquals(new String[]{"a", "m", "z"}, obj.sortedKeys());
    }

    @Test
    void largeArrayBackedHashSlotsLookupAndSerialization() throws Exception {
        for (int n : new int[]{33, 64, 128}) {
            var builder = JqObject.builder(n);
            for (int i = 0; i < n; i++) {
                builder.put("field_" + i, i);
            }
            JqObject obj = builder.build();
            assertTrue(obj.isArrayBacked());
            assertEquals(n, obj.size());

            // Verify both same-ref and freshly allocated String lookups + misses
            for (int i = 0; i < n; i++) {
                String k = new String("field_" + i);
                assertEquals(JqNumber.of(i), obj.get(k));
                assertEquals(java.util.Optional.of(JqNumber.of(i)), obj.tryGet(k));
                assertTrue(obj.has(k));
                assertEquals(i, obj.indexOfKey(k));
            }
            for (int i = 0; i < 16; i++) {
                String missing = "absent_" + i;
                assertEquals(JqNull.NULL, obj.get(missing));
                assertEquals(java.util.Optional.empty(), obj.tryGet(missing));
                assertFalse(obj.has(missing));
                assertEquals(-1, obj.indexOfKey(missing));
            }

            // Verify Java Serialization round-trip rebuilds hashSlots lazily
            var baos = new java.io.ByteArrayOutputStream();
            try (var oos = new java.io.ObjectOutputStream(baos)) {
                oos.writeObject(obj);
            }
            JqObject copy;
            try (var ois = new java.io.ObjectInputStream(new java.io.ByteArrayInputStream(baos.toByteArray()))) {
                copy = (JqObject) ois.readObject();
            }
            assertEquals(obj, copy);
            assertEquals(JqNumber.of(n - 1), copy.get("field_" + (n - 1)));
            assertEquals(n - 1, copy.indexOfKey("field_" + (n - 1)));
            assertFalse(copy.has("absent_0"));
        }
    }

    @Test
    void concurrentReadsOnSharedLargeJqObject() throws Exception {
        int n = 64;
        var builder = JqObject.builder(n);
        for (int i = 0; i < n; i++) {
            builder.put(String.format("k%03d", n - 1 - i), i);
        }
        JqObject shared = builder.build();

        int threads = 4;
        var ready = new java.util.concurrent.CountDownLatch(threads);
        var start = new java.util.concurrent.CountDownLatch(1);
        var done = new java.util.concurrent.CountDownLatch(threads);
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();

        for (int t = 0; t < threads; t++) {
            Thread.ofPlatform().start(() -> {
                ready.countDown();
                try {
                    start.await();
                    for (int iter = 0; iter < 50; iter++) {
                        for (int i = 0; i < n; i++) {
                            String key = String.format("k%03d", n - 1 - i);
                            assertEquals(JqNumber.of(i), shared.get(key));
                            assertEquals(i, shared.indexOfKey(key));
                        }
                        assertEquals(JqNull.NULL, shared.get("missing"));
                        assertEquals(n, shared.sortedKeysAsArray().size());
                        assertEquals("k000", shared.sortedKeysAsArray().elementAt(0).stringValue());
                        assertEquals(n, shared.objectValue().size());
                    }
                } catch (Throwable ex) {
                    failure.compareAndSet(null, ex);
                } finally {
                    done.countDown();
                }
            });
        }
        ready.await();
        start.countDown();
        done.await();
        if (failure.get() != null) {
            fail("Concurrent read failed", failure.get());
        }
    }

    // ---- Pre-sized serialization buffer headroom & overflow parking (jjq#245) ----

    @Test
    void withSerializeHeadroomBoundsAndOverflowSafety() {
        // Below 16384 B, slack is floored at 64 B
        assertEquals(74, JqValues.withSerializeHeadroom(10));
        assertEquals(106, JqValues.withSerializeHeadroom(42));
        assertEquals(1088, JqValues.withSerializeHeadroom(1024));
        assertEquals(16448, JqValues.withSerializeHeadroom(16384));

        // Above 16384 B, slack is estimate >>> 8 (+0.39%)
        assertEquals(102400 + (102400 >>> 8), JqValues.withSerializeHeadroom(102400));
        assertEquals(1048576 + (1048576 >>> 8), JqValues.withSerializeHeadroom(1048576));
        assertEquals(13687340 + (13687340 >>> 8), JqValues.withSerializeHeadroom(13687340));

        // Overflow guard: never wraps negative near Integer.MAX_VALUE
        assertEquals(Integer.MAX_VALUE, JqValues.withSerializeHeadroom(Integer.MAX_VALUE));
        assertEquals(Integer.MAX_VALUE - 10, JqValues.withSerializeHeadroom(Integer.MAX_VALUE - 10));
    }

    @Test
    void serializeNearExactExpansionAvoidsDoubling() throws Exception {
        // 1e-5 (4 B) serializes as 0.00001 (7 B), expanding +3 B per entry -> +60 B over sourceLength
        StringBuilder json = new StringBuilder("{\"nums\":[");
        for (int i = 0; i < 20; i++) {
            if (i > 0) json.append(',');
            json.append("1e-5");
        }
        json.append("],\"tail\":\"abcdefghijklmnopqrstuvwxyz\"}");
        byte[] raw = json.toString().getBytes(StandardCharsets.UTF_8);

        JqValue parsed = JqValues.parse(raw);
        int est = parsed.estimatedSizeInBytes();
        assertEquals(raw.length, est);

        // serializeToByteOutput on byte-parsed value fits inside +64 B headroom without 2x doubling
        JqValues.SerializedBytes sbOut = JqValues.serializeToByteOutput(parsed);
        assertEquals(raw.length + 60, sbOut.length());
        assertEquals(JqValues.withSerializeHeadroom(est), sbOut.data().length);

        String serializedStr = JqValues.serialize(parsed);
        byte[] expectedBytes = serializedStr.getBytes(StandardCharsets.UTF_8);
        assertEquals(raw.length + 60, expectedBytes.length);
        assertArrayEquals(expectedBytes, java.util.Arrays.copyOf(sbOut.data(), sbOut.length()));

        // serializeToBytes (overflow-tail parking), OutputStream, and Writer all match byte-for-byte
        assertArrayEquals(expectedBytes, JqValues.serializeToBytes(JqValues.parse(raw)));
        assertArrayEquals(expectedBytes, JqValues.serializeToBytes(parsed));

        var baos = new java.io.ByteArrayOutputStream();
        JqValues.serializeTo(parsed, baos);
        assertArrayEquals(expectedBytes, baos.toByteArray());

        var sw = new java.io.StringWriter();
        JqValues.serializeTo(parsed, sw);
        assertEquals(serializedStr, sw.toString());

        // Materialized String-backed exact-fit document (triggers writeUTF8 len*3 reservation)
        String exactJson = "{\"k\":\"" + "x".repeat(24) + "\"}";
        JqValue materialized = JqValues.parse(exactJson);
        assertEquals(exactJson, materialized.toJsonString()); // materialize JqString + cleanMemo
        JqValues.SerializedBytes matOut = JqValues.serializeToByteOutput(materialized);
        assertEquals(exactJson.length(), matOut.length());
        assertEquals(JqValues.withSerializeHeadroom(exactJson.length()), matOut.data().length);
        assertArrayEquals(exactJson.getBytes(StandardCharsets.UTF_8), JqValues.serializeToBytes(materialized));
    }

    @Test
    void serializeExactOneMbAndOversizedStringBuilderPaths() throws Exception {
        // Exact 1 MiB (1,048,576 B == SERIALIZE_BUFFER_MAX_RETAINED)
        int oneMiB = 1024 * 1024;
        String prefix = "{\"s\":\"";
        String suffix = "\"}";
        String exactOneMb = prefix + "a".repeat(oneMiB - prefix.length() - suffix.length()) + suffix;
        assertEquals(oneMiB, exactOneMb.length());
        JqValue v1 = JqValues.parse(exactOneMb.getBytes(StandardCharsets.UTF_8));
        assertEquals(exactOneMb, JqValues.serialize(v1));
        var sw1 = new java.io.StringWriter();
        JqValues.serializeTo(v1, sw1);
        assertEquals(exactOneMb, sw1.toString());

        // Oversized (> 1 MiB) with near-exact numeric expansion (+60 B)
        StringBuilder big = new StringBuilder("{\"nums\":[");
        for (int i = 0; i < 20; i++) {
            if (i > 0) big.append(',');
            big.append("1e-5");
        }
        big.append("],\"pad\":\"");
        int padLen = oneMiB + 512 - big.length() - 2;
        big.append("b".repeat(padLen)).append("\"}");
        byte[] bigBytes = big.toString().getBytes(StandardCharsets.UTF_8);
        assertTrue(bigBytes.length > oneMiB);

        JqValue vBig = JqValues.parse(bigBytes);
        String bigOut = JqValues.serialize(vBig);
        assertEquals(bigBytes.length + 60, bigOut.length());
        var swBig = new java.io.StringWriter();
        JqValues.serializeTo(vBig, swBig);
        assertEquals(bigOut, swBig.toString());
        assertArrayEquals(bigOut.getBytes(StandardCharsets.UTF_8), JqValues.serializeToBytes(vBig));
    }

    @Test
    void byteOutputForExactSizeZeroCopyAndOverflowParking() {
        // 1. Exact fit: zero-copy returns backing array directly
        ByteOutput exact = ByteOutput.forExactSize(10);
        byte[] ten = "0123456789".getBytes(StandardCharsets.UTF_8);
        exact.writeBytes(ten);
        assertEquals(10, exact.size());
        byte[] exactResult = exact.toByteArray();
        assertSame(exact.rawBytes(), exactResult);
        assertArrayEquals(ten, exactResult);

        // 2. Under-fit: trimmed copy
        ByteOutput under = ByteOutput.forExactSize(20);
        under.writeBytes(ten);
        assertEquals(10, under.size());
        byte[] underResult = under.toByteArray();
        assertNotSame(under.rawBytes(), underResult);
        assertArrayEquals(ten, underResult);

        // 3. Single overflow (near-exact +60 B): parks primary buffer, assembles exact result
        ByteOutput single = ByteOutput.forExactSize(64);
        byte[] part1 = "A".repeat(64).getBytes(StandardCharsets.UTF_8);
        byte[] part2 = "B".repeat(60).getBytes(StandardCharsets.UTF_8);
        single.writeBytes(part1);
        single.writeBytes(part2);
        assertEquals(124, single.size());
        assertEquals("A".repeat(64) + "B".repeat(60), new String(single.toByteArray(), StandardCharsets.UTF_8));

        // 4. Speculative overshoot where final total <= initial capacity (e.g. writeUTF8 len*3)
        ByteOutput spec = ByteOutput.forExactSize(50);
        spec.writeBytes("X".repeat(30).getBytes(StandardCharsets.UTF_8));
        spec.writeUTF8("Y".repeat(20)); // reserves 60 > remaining 20, writes only 20 (total == 50)
        assertEquals(50, spec.size());
        assertEquals("X".repeat(30) + "Y".repeat(20), new String(spec.toByteArray(), StandardCharsets.UTF_8));

        // 5. Multi-overflow: first park + subsequent 2x tail growth + rawBytes() flattening + reset()
        ByteOutput multi = ByteOutput.forExactSize(32);
        var expected = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            String chunk = String.format("chunk-%02d-", i);
            multi.writeAsciiString(chunk);
            expected.append(chunk);
        }
        assertEquals(expected.length(), multi.size());
        assertEquals(expected.toString(), new String(multi.toByteArray(), StandardCharsets.UTF_8));
        byte[] flattened = multi.rawBytes();
        assertEquals(expected.length(), multi.size());
        assertEquals(expected.toString(), new String(flattened, 0, multi.size(), StandardCharsets.UTF_8));

        multi.reset();
        assertEquals(0, multi.size());
        multi.writeAsciiString("fresh");
        assertEquals("fresh", new String(multi.toByteArray(), StandardCharsets.UTF_8));
    }
}
