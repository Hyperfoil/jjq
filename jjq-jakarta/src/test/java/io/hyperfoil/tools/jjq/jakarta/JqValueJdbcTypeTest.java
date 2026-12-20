package io.hyperfoil.tools.jjq.jakarta;

import io.hyperfoil.tools.jjq.value.*;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.sql.Types;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link JqValueJdbcType} and {@link JqValueJavaType}.
 * Tests the JavaType unwrap/wrap methods directly (the core logic that
 * the JdbcType's binder/extractor delegate to) and the JdbcType metadata.
 */
class JqValueJdbcTypeTest {

    private final JqValueJavaType javaType = JqValueJavaType.INSTANCE;
    private final JqValueJdbcType jdbcType = JqValueJdbcType.INSTANCE;

    // ========================================================================
    //  JdbcType metadata
    // ========================================================================

    @Test
    void jdbcTypeCode() {
        assertEquals(Types.VARBINARY, jdbcType.getJdbcTypeCode());
    }

    @Test
    void friendlyName() {
        assertEquals("JqValueBinary", jdbcType.getFriendlyName());
    }

    @Test
    void binderNotNull() {
        assertNotNull(jdbcType.getBinder(javaType));
    }

    @Test
    void extractorNotNull() {
        assertNotNull(jdbcType.getExtractor(javaType));
    }

    // ========================================================================
    //  JavaType — unwrap to byte[]
    // ========================================================================

    @Test
    void unwrapObjectToBytes() {
        JqValue value = JqValues.parse("{\"name\":\"Alice\",\"age\":30}");
        byte[] bytes = javaType.unwrap(value, byte[].class, null);
        assertNotNull(bytes);
        assertEquals(value.toJsonString(), new String(bytes, StandardCharsets.UTF_8));
    }

    @Test
    void unwrapArrayToBytes() {
        JqValue value = JqValues.parse("[1,2,3]");
        byte[] bytes = javaType.unwrap(value, byte[].class, null);
        assertEquals("[1,2,3]", new String(bytes, StandardCharsets.UTF_8));
    }

    @Test
    void unwrapScalarsToBytes() {
        assertBytesEqual("null", JqNull.NULL);
        assertBytesEqual("true", JqBoolean.TRUE);
        assertBytesEqual("false", JqBoolean.FALSE);
        assertBytesEqual("42", JqNumber.of(42));
        assertBytesEqual("3.14", JqNumber.of(3.14));
        assertBytesEqual("\"hello\"", JqString.of("hello"));
    }

    @Test
    void unwrapNullToBytes() {
        assertNull(javaType.unwrap(null, byte[].class, null));
    }

    // ========================================================================
    //  JavaType — unwrap to String
    // ========================================================================

    @Test
    void unwrapObjectToString() {
        JqValue value = JqValues.parse("{\"key\":\"value\"}");
        String json = javaType.unwrap(value, String.class, null);
        assertEquals(value.toJsonString(), json);
    }

    @Test
    void unwrapNullToString() {
        assertNull(javaType.unwrap(null, String.class, null));
    }

    // ========================================================================
    //  JavaType — unwrap to JqValue (identity)
    // ========================================================================

    @Test
    void unwrapToJqValue() {
        JqValue value = JqValues.parse("{\"a\":1}");
        JqValue result = javaType.unwrap(value, JqValue.class, null);
        assertSame(value, result);
    }

    // ========================================================================
    //  JavaType — wrap from byte[]
    // ========================================================================

    @Test
    void wrapBytesToJqObject() {
        byte[] bytes = "{\"name\":\"Bob\",\"age\":25}".getBytes(StandardCharsets.UTF_8);
        JqValue result = javaType.wrap(bytes, null);
        assertInstanceOf(JqObject.class, result);
        assertEquals("Bob", ((JqObject) result).get("name").stringValue());
        assertEquals(25, ((JqObject) result).get("age").intValue());
    }

    @Test
    void wrapBytesToJqArray() {
        byte[] bytes = "[true,false,null]".getBytes(StandardCharsets.UTF_8);
        JqValue result = javaType.wrap(bytes, null);
        assertInstanceOf(JqArray.class, result);
        assertEquals(3, result.length());
    }

    @Test
    void wrapBytesToScalars() {
        assertEquals(JqNull.NULL, javaType.wrap("null".getBytes(StandardCharsets.UTF_8), null));
        assertEquals(JqBoolean.TRUE, javaType.wrap("true".getBytes(StandardCharsets.UTF_8), null));
        assertEquals(JqNumber.of(42), javaType.wrap("42".getBytes(StandardCharsets.UTF_8), null));
        assertEquals(JqString.of("hi"), javaType.wrap("\"hi\"".getBytes(StandardCharsets.UTF_8), null));
    }

    @Test
    void wrapNullBytes() {
        assertNull(javaType.wrap((byte[]) null, null));
    }

    // ========================================================================
    //  JavaType — wrap from String
    // ========================================================================

    @Test
    void wrapStringToJqValue() {
        JqValue result = javaType.wrap("{\"x\":1}", null);
        assertInstanceOf(JqObject.class, result);
        assertEquals(1, ((JqObject) result).get("x").intValue());
    }

    @Test
    void wrapNullString() {
        assertNull(javaType.wrap((String) null, null));
    }

    // ========================================================================
    //  JavaType — wrap from JqValue (identity)
    // ========================================================================

    @Test
    void wrapJqValueIdentity() {
        JqValue value = JqValues.parse("[1,2]");
        JqValue result = javaType.wrap(value, null);
        assertSame(value, result);
    }

    // ========================================================================
    //  JavaType — fromString / toString
    // ========================================================================

    @Test
    void fromStringParsesJson() {
        JqValue result = javaType.fromString("{\"key\":\"value\"}");
        assertInstanceOf(JqObject.class, result);
    }

    @Test
    void fromStringNull() {
        assertNull(javaType.fromString(null));
    }

    @Test
    void toStringSerializesJson() {
        JqValue value = JqValues.parse("{\"a\":1}");
        assertEquals(value.toJsonString(), javaType.toString(value));
    }

    @Test
    void toStringNull() {
        assertNull(javaType.toString(null));
    }

    // ========================================================================
    //  JavaType — immutability
    // ========================================================================

    @Test
    void mutabilityPlanIsImmutable() {
        assertFalse(javaType.getMutabilityPlan().isMutable());
    }

    @Test
    void javaTypeClass() {
        assertEquals(JqValue.class, javaType.getJavaTypeClass());
    }

    // ========================================================================
    //  Round-trip: byte[] → JqValue → byte[]
    // ========================================================================

    @Test
    void roundTripBytes() {
        String json = "{\"users\":[{\"name\":\"Alice\",\"scores\":[95,87.5]},{\"name\":\"Bob\",\"scores\":[]}],\"count\":2}";
        byte[] original = json.getBytes(StandardCharsets.UTF_8);

        // Simulate: read from DB (wrap bytes), then write back (unwrap to bytes)
        JqValue value = javaType.wrap(original, null);
        byte[] output = javaType.unwrap(value, byte[].class, null);

        // Parse both and compare (byte order may differ due to object key ordering)
        JqValue reparsed = JqValues.parse(output);
        assertEquals(value, reparsed);
    }

    @Test
    void roundTripNestedStructure() {
        JqValue original = JqValues.parse(
                "{\"data\":{\"items\":[{\"id\":1,\"value\":\"test\"},{\"id\":2,\"value\":null}]}}");

        // unwrap → byte[] → wrap → JqValue
        byte[] bytes = javaType.unwrap(original, byte[].class, null);
        JqValue restored = javaType.wrap(bytes, null);
        assertEquals(original, restored);
    }

    @Test
    void roundTripUnicode() {
        JqValue original = JqObject.builder()
                .put("name", "caf\u00e9")       // 2-byte UTF-8
                .put("city", "\u4e16\u754c")     // 3-byte UTF-8 (世界)
                .build();

        byte[] bytes = javaType.unwrap(original, byte[].class, null);
        JqValue restored = javaType.wrap(bytes, null);
        assertEquals(original, restored);
    }

    // ========================================================================
    //  Error handling
    // ========================================================================

    @Test
    void unwrapToUnknownTypeThrows() {
        JqValue value = JqNull.NULL;
        assertThrows(Exception.class, () -> javaType.unwrap(value, Integer.class, null));
    }

    @Test
    void wrapFromUnknownTypeThrows() {
        assertThrows(Exception.class, () -> javaType.wrap(42, null));
    }

    // ========================================================================
    //  SerializedBytes / serializeToByteOutput tests
    // ========================================================================

    @Test
    void serializeToByteOutputKnownSize() {
        // Parsed value has estimatedSizeInBytes set — pre-sized path
        String json = "{\"name\":\"Alice\",\"age\":30}";
        JqValue value = JqValues.parse(json.getBytes(StandardCharsets.UTF_8));
        assertTrue(value.estimatedSizeInBytes() > 1);
        JqValues.SerializedBytes result = JqValues.serializeToByteOutput(value);
        assertNotNull(result);
        assertTrue(result.length() > 0);
        assertEquals(value.toJsonString(),
                new String(result.data(), 0, result.length(), StandardCharsets.UTF_8));
    }

    @Test
    void serializeToByteOutputUnknownSize() {
        // Programmatic value — falls back to copy path
        JqObject obj = JqObject.builder().put("key", "value").build();
        assertEquals(1, obj.estimatedSizeInBytes());
        JqValues.SerializedBytes result = JqValues.serializeToByteOutput(obj);
        assertEquals("{\"key\":\"value\"}",
                new String(result.data(), 0, result.length(), StandardCharsets.UTF_8));
        assertEquals(result.length(), result.data().length, "Fallback should return exact-size array");
    }

    @Test
    void serializeToByteOutputRoundTrip() {
        // Parse → serializeToByteOutput → parse again
        String json = "{\"data\":[1,2,3],\"active\":true,\"name\":\"test\"}";
        JqValue original = JqValues.parse(json.getBytes(StandardCharsets.UTF_8));
        JqValues.SerializedBytes result = JqValues.serializeToByteOutput(original);
        JqValue reparsed = JqValues.parse(result.data(), 0, result.length());
        assertEquals(original, reparsed);
    }

    @Test
    void serializeToByteOutputBufferMayBeOversized() {
        // The buffer may be larger than length — verify correct handling
        JqValue value = JqValues.parse("{\"x\":1}".getBytes(StandardCharsets.UTF_8));
        JqValues.SerializedBytes result = JqValues.serializeToByteOutput(value);
        assertTrue(result.length() <= result.data().length,
                "length should not exceed data array size");
        // Verify only the valid portion contains correct data
        String json = new String(result.data(), 0, result.length(), StandardCharsets.UTF_8);
        assertEquals(value.toJsonString(), json);
    }

    @Test
    void serializeToByteOutputCompactLazyDocumentZeroCopy() {
        byte[] raw = "{\"user\":\"ci\",\"metrics\":[1,2.5,3],\"ok\":true}".getBytes(StandardCharsets.UTF_8);
        JqValue lazyRoot = JqValues.parseDocument(raw).toLazyJqValue();
        JqValues.SerializedBytes result = JqValues.serializeToByteOutput(lazyRoot);
        assertSame(raw, result.data(), "Compact lazy root should zero-copy backing buffer");
        assertEquals(raw.length, result.length());

        // JavaType unwrap to byte[] must still return a defensive caller-owned copy
        byte[] unwrapped = javaType.unwrap(lazyRoot, byte[].class, null);
        assertNotSame(raw, unwrapped);
        assertArrayEquals(raw, unwrapped);
    }

    @Test
    void lazyJavaTypeWrapsBytesAsTapeBackedZeroCopyDocument() throws Exception {
        byte[] raw = "{\"user\":\"ci\",\"nested\":{\"items\":[1,2,3],\"ok\":true}}".getBytes(StandardCharsets.UTF_8);

        // Default JqValueJavaType.INSTANCE parses eagerly (allocates fresh buffer on serialize)
        assertFalse(javaType.isLazy());
        JqValue eager = javaType.wrap(raw, null);
        assertNotSame(raw, JqValues.serializeToByteOutput(eager).data());

        // JqValueLazyJavaType and JqValueJavaType(true) parse lazily (zero-copy alias to raw)
        assertTrue(JqValueLazyJavaType.INSTANCE.isLazy());
        JqValue lazyFromSingleton = JqValueLazyJavaType.INSTANCE.wrap(raw, null);
        JqValues.SerializedBytes sb1 = JqValues.serializeToByteOutput(lazyFromSingleton);
        assertSame(raw, sb1.data(), "Lazy wrap(byte[]) must preserve zero-copy tape backing");
        assertEquals(raw.length, sb1.length());
        assertEquals(eager, lazyFromSingleton);
        assertEquals(eager.hashCode(), lazyFromSingleton.hashCode());

        JqValue lazyFromCtor = new JqValueJavaType(true).wrap(raw, null);
        assertSame(raw, JqValues.serializeToByteOutput(lazyFromCtor).data());
        assertEquals(eager, lazyFromCtor);

        // Lazy wrap(String) and fromString(CharSequence) also produce tape-backed lazy values
        String json = new String(raw, StandardCharsets.UTF_8);
        JqValue lazyStr = JqValueLazyJavaType.INSTANCE.wrap(json, null);
        assertSame(JqValues.serializeToByteOutput(lazyStr).data(),
                JqValues.serializeToByteOutput(lazyStr).data());
        assertEquals(eager, lazyStr);

        JqValue lazyFromString = JqValueLazyJavaType.INSTANCE.fromString(json);
        assertSame(JqValues.serializeToByteOutput(lazyFromString).data(),
                JqValues.serializeToByteOutput(lazyFromString).data());
        assertEquals(eager, lazyFromString);

        // Java serialization round-trip (2nd-level cache safety)
        var baos = new java.io.ByteArrayOutputStream();
        try (var oos = new java.io.ObjectOutputStream(baos)) {
            oos.writeObject(lazyFromSingleton);
        }
        try (var ois = new java.io.ObjectInputStream(new java.io.ByteArrayInputStream(baos.toByteArray()))) {
            assertEquals(eager, ois.readObject());
        }
    }

    @Test
    void lazyParseHibernatePropertyAndDefaultFlag() {
        byte[] raw = "{\"a\":1,\"b\":[true,false]}".getBytes(StandardCharsets.UTF_8);

        org.hibernate.type.descriptor.WrapperOptions lazyOpts = wrapperOptionsWithProperties(
                java.util.Map.of(JqValueJavaType.LAZY_PARSE_PROPERTY, "true"));
        JqValue viaStringProp = javaType.wrap(raw, lazyOpts);
        assertSame(raw, JqValues.serializeToByteOutput(viaStringProp).data(),
                "Hibernate property jjq.hibernate.lazy-parse=true must enable lazy parsing");

        org.hibernate.type.descriptor.WrapperOptions boolOpts = wrapperOptionsWithProperties(
                java.util.Map.of(JqValueJavaType.LAZY_PARSE_PROPERTY, Boolean.TRUE));
        assertSame(raw, JqValues.serializeToByteOutput(javaType.wrap(raw, boolOpts)).data());

        org.hibernate.type.descriptor.WrapperOptions falseOpts = wrapperOptionsWithProperties(
                java.util.Map.of(JqValueJavaType.LAZY_PARSE_PROPERTY, "false"));
        assertNotSame(raw, JqValues.serializeToByteOutput(javaType.wrap(raw, falseOpts)).data());

        // Process-wide defaultLazy flag (used by Quarkus build-time property)
        JqValueJavaType.setDefaultLazy(true);
        try {
            assertTrue(JqValueJavaType.isDefaultLazy());
            assertSame(raw, JqValues.serializeToByteOutput(javaType.wrap(raw, null)).data());
            JqValue fromStr = javaType.fromString(new String(raw, StandardCharsets.UTF_8));
            assertSame(JqValues.serializeToByteOutput(fromStr).data(),
                    JqValues.serializeToByteOutput(fromStr).data());
        } finally {
            JqValueJavaType.setDefaultLazy(false);
        }
        assertFalse(JqValueJavaType.isDefaultLazy());
        assertNotSame(raw, JqValues.serializeToByteOutput(javaType.wrap(raw, null)).data());
    }

    private static org.hibernate.type.descriptor.WrapperOptions wrapperOptionsWithProperties(
            java.util.Map<String, Object> props) {
        var sf = (org.hibernate.engine.spi.SessionFactoryImplementor) java.lang.reflect.Proxy.newProxyInstance(
                org.hibernate.engine.spi.SessionFactoryImplementor.class.getClassLoader(),
                new Class<?>[]{org.hibernate.engine.spi.SessionFactoryImplementor.class},
                (proxy, method, args) -> "getProperties".equals(method.getName()) ? props : null);
        var session = (org.hibernate.engine.spi.SharedSessionContractImplementor) java.lang.reflect.Proxy.newProxyInstance(
                org.hibernate.engine.spi.SharedSessionContractImplementor.class.getClassLoader(),
                new Class<?>[]{org.hibernate.engine.spi.SharedSessionContractImplementor.class},
                (proxy, method, args) -> "getSessionFactory".equals(method.getName()) ? sf : null);
        return (org.hibernate.type.descriptor.WrapperOptions) java.lang.reflect.Proxy.newProxyInstance(
                org.hibernate.type.descriptor.WrapperOptions.class.getClassLoader(),
                new Class<?>[]{org.hibernate.type.descriptor.WrapperOptions.class},
                (proxy, method, args) -> "getSession".equals(method.getName()) ? session : null);
    }

    // ========================================================================
    //  Helpers
    // ========================================================================

    private void assertBytesEqual(String expectedJson, JqValue value) {
        byte[] bytes = javaType.unwrap(value, byte[].class, null);
        assertEquals(expectedJson, new String(bytes, StandardCharsets.UTF_8));
    }
}
