package io.hyperfoil.tools.jjq.jakarta;

import io.hyperfoil.tools.jjq.value.*;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class JqValueFormatMapperTest {

    private final JqValueFormatMapper mapper = new JqValueFormatMapper();

    @Test
    void nullInput_returnsNull() {
        assertNull(mapper.fromString(null, null, null));
        assertNull(mapper.toString(null, null, null));
    }

    @Test
    void roundTrip_object() {
        String json = "{\"name\":\"Alice\",\"age\":30,\"active\":true}";
        JqValue parsed = (JqValue) mapper.fromString(json, new SimpleJavaType<>(JqValue.class), null);

        assertInstanceOf(JqObject.class, parsed);
        JqObject obj = (JqObject) parsed;
        assertEquals("Alice", ((JqString) obj.get("name")).stringValue());
        assertEquals(30, ((JqNumber) obj.get("age")).longValue());
        assertEquals(true, ((JqBoolean) obj.get("active")).booleanValue());

        String serialized = mapper.toString(parsed, new SimpleJavaType<>(JqValue.class), null);
        assertNotNull(serialized);

        // Re-parse and verify
        JqValue reparsed = (JqValue) mapper.fromString(serialized, new SimpleJavaType<>(JqValue.class), null);
        assertEquals(parsed, reparsed);
    }

    @Test
    void roundTrip_array() {
        String json = "[1,2,3,\"hello\",null,true]";
        JqValue parsed = (JqValue) mapper.fromString(json, new SimpleJavaType<>(JqValue.class), null);

        assertInstanceOf(JqArray.class, parsed);
        JqArray arr = (JqArray) parsed;
        assertEquals(6, arr.arrayValue().size());

        String serialized = mapper.toString(parsed, new SimpleJavaType<>(JqValue.class), null);
        JqValue reparsed = (JqValue) mapper.fromString(serialized, new SimpleJavaType<>(JqValue.class), null);
        assertEquals(parsed, reparsed);
    }

    @Test
    void roundTrip_nestedStructure() {
        String json = "{\"data\":{\"items\":[{\"id\":1,\"name\":\"first\"},{\"id\":2,\"name\":\"second\"}]}}";
        JqValue parsed = (JqValue) mapper.fromString(json, new SimpleJavaType<>(JqValue.class), null);

        String serialized = mapper.toString(parsed, new SimpleJavaType<>(JqValue.class), null);
        JqValue reparsed = (JqValue) mapper.fromString(serialized, new SimpleJavaType<>(JqValue.class), null);
        assertEquals(parsed, reparsed);
    }

    @Test
    void roundTrip_numericTypes() {
        // Integer
        String intJson = "42";
        JqValue intVal = (JqValue) mapper.fromString(intJson, new SimpleJavaType<>(JqValue.class), null);
        assertEquals("42", mapper.toString(intVal, new SimpleJavaType<>(JqValue.class), null));

        // Decimal
        String decJson = "3.14";
        JqValue decVal = (JqValue) mapper.fromString(decJson, new SimpleJavaType<>(JqValue.class), null);
        assertEquals("3.14", mapper.toString(decVal, new SimpleJavaType<>(JqValue.class), null));
    }

    @Test
    void roundTrip_stringWithEscapes() {
        String json = "{\"msg\":\"hello\\nworld\\t!\"}";
        JqValue parsed = (JqValue) mapper.fromString(json, new SimpleJavaType<>(JqValue.class), null);

        String serialized = mapper.toString(parsed, new SimpleJavaType<>(JqValue.class), null);
        JqValue reparsed = (JqValue) mapper.fromString(serialized, new SimpleJavaType<>(JqValue.class), null);
        assertEquals(parsed, reparsed);
    }

    @Test
    void roundTrip_nullValue() {
        String json = "null";
        JqValue parsed = (JqValue) mapper.fromString(json, new SimpleJavaType<>(JqValue.class), null);
        assertInstanceOf(JqNull.class, parsed);

        String serialized = mapper.toString(parsed, new SimpleJavaType<>(JqValue.class), null);
        assertEquals("null", serialized);
    }

    @Test
    void roundTrip_booleanValues() {
        JqValue trueVal = (JqValue) mapper.fromString("true", new SimpleJavaType<>(JqValue.class), null);
        JqValue falseVal = (JqValue) mapper.fromString("false", new SimpleJavaType<>(JqValue.class), null);

        assertEquals("true", mapper.toString(trueVal, new SimpleJavaType<>(JqValue.class), null));
        assertEquals("false", mapper.toString(falseVal, new SimpleJavaType<>(JqValue.class), null));
    }

    @Test
    void roundTrip_emptyContainers() {
        JqValue emptyObj = (JqValue) mapper.fromString("{}", new SimpleJavaType<>(JqValue.class), null);
        JqValue emptyArr = (JqValue) mapper.fromString("[]", new SimpleJavaType<>(JqValue.class), null);

        assertEquals("{}", mapper.toString(emptyObj, new SimpleJavaType<>(JqValue.class), null));
        assertEquals("[]", mapper.toString(emptyArr, new SimpleJavaType<>(JqValue.class), null));
    }

    /**
     * The Hibernate {@code FormatMapper} supports exactly two column shapes:
     * {@code JqValue} (parsed tree) and {@code String} (raw JSON text).
     * Anything else fails fast on both paths instead of guessing a conversion.
     */
    @Test
    void stringTargetYieldsRawTextWithoutParsing() {
        // Not even valid JSON: String columns carry text, not trees.
        assertEquals("not json at all", mapper.fromString("not json at all",
                org.hibernate.type.descriptor.java.StringJavaType.INSTANCE, null));
        assertEquals("{\"a\":1}", mapper.fromString("{\"a\":1}",
                org.hibernate.type.descriptor.java.StringJavaType.INSTANCE, null));
    }

    @Test
    void unsupportedTargetFailsFast() {
        org.hibernate.HibernateException read = assertThrows(org.hibernate.HibernateException.class,
                () -> mapper.fromString("42",
                        org.hibernate.type.descriptor.java.LongJavaType.INSTANCE, null));
        assertTrue(read.getMessage().contains("java.lang.Long"), read.getMessage());
        org.hibernate.HibernateException write = assertThrows(org.hibernate.HibernateException.class,
                () -> mapper.toString(42L,
                        org.hibernate.type.descriptor.java.LongJavaType.INSTANCE, null));
        assertTrue(write.getMessage().contains("java.lang.Long"), write.getMessage());
    }

    @Test
    void supportedStringWriteMirrorsRead() {
        assertEquals("{\"a\":1}",
                mapper.toString("{\"a\":1}",
                        org.hibernate.type.descriptor.java.StringJavaType.INSTANCE, null));
    }

    @io.hyperfoil.tools.jjq.mapper.JqMapped
    record MappedPayload(String label, int score) {}

    @Test
    void mappedRecordAndListRoundTripWhenJqMapperProvided() throws Exception {
        var withMapper = new JqValueFormatMapper(io.hyperfoil.tools.jjq.mapper.JqMapper.create());
        var payloadType = new SimpleJavaType<>(MappedPayload.class);
        MappedPayload original = new MappedPayload("hero", 99);
        String json = withMapper.toString(original, payloadType, null);
        assertEquals("{\"label\":\"hero\",\"score\":99}", json);
        assertEquals(original, withMapper.fromString(json, payloadType, null));

        // Parameterized List<MappedPayload>
        var listField = new Object() {
            @SuppressWarnings("unused")
            java.util.List<MappedPayload> items;
        }.getClass().getDeclaredField("items");
        var listJavaType = new SimpleJavaType<java.util.List<MappedPayload>>(
                (Class) java.util.List.class, listField.getGenericType());
        var list = java.util.List.of(original, new MappedPayload("sidekick", 42));
        String listJson = withMapper.toString(list, listJavaType, null);
        assertEquals("[{\"label\":\"hero\",\"score\":99},{\"label\":\"sidekick\",\"score\":42}]", listJson);
        assertEquals(list, withMapper.fromString(listJson, listJavaType, null));

        // Unmapped types still fail fast even when a JqMapper is present
        assertThrows(org.hibernate.HibernateException.class,
                () -> withMapper.fromString("42",
                        org.hibernate.type.descriptor.java.LongJavaType.INSTANCE, null));
        assertThrows(org.hibernate.HibernateException.class,
                () -> withMapper.toString(42L,
                        org.hibernate.type.descriptor.java.LongJavaType.INSTANCE, null));
    }

    @Test
    void mappedMapAndArrayRoundTripWhenJqMapperProvided() throws Exception {
        var withMapper = new JqValueFormatMapper(io.hyperfoil.tools.jjq.mapper.JqMapper.create());

        // Parameterized Map<String, MappedPayload>
        var mapField = new Object() {
            @SuppressWarnings("unused")
            java.util.Map<String, MappedPayload> items;
        }.getClass().getDeclaredField("items");
        var mapJavaType = new SimpleJavaType<java.util.Map<String, MappedPayload>>(
                (Class) java.util.Map.class, mapField.getGenericType());
        var map = new java.util.LinkedHashMap<String, MappedPayload>();
        map.put("first", new MappedPayload("hero", 99));
        String mapJson = withMapper.toString(map, mapJavaType, null);
        assertEquals("{\"first\":{\"label\":\"hero\",\"score\":99}}", mapJson);
        assertEquals(map, withMapper.fromString(mapJson, mapJavaType, null));

        // MappedPayload[] column
        var arrayJavaType = new SimpleJavaType<>((Class) MappedPayload[].class);
        MappedPayload[] array = {new MappedPayload("hero", 99), null, new MappedPayload("sidekick", 42)};
        String arrayJson = withMapper.toString(array, arrayJavaType, null);
        assertEquals("[{\"label\":\"hero\",\"score\":99},null,{\"label\":\"sidekick\",\"score\":42}]", arrayJson);
        assertArrayEquals(array, (Object[]) withMapper.fromString(arrayJson, arrayJavaType, null));
    }

    /**
     * Issue #273: the char serialization path must be byte-identical to the
     * REST byte path for every element dispatch — mapped records, nulls,
     * {@code JqValue} elements, nested containers, and unmapped scalars
     * through the tree.
     */
    @Test
    void toStringCharPathMatchesRestBytePath() throws Exception {
        var mapper = io.hyperfoil.tools.jjq.mapper.JqMapper.create();
        var withMapper = new JqValueFormatMapper(mapper);
        var listField = new Object() {
            @SuppressWarnings("unused")
            java.util.List<MappedPayload> items;
        }.getClass().getDeclaredField("items");
        var listJavaType = new SimpleJavaType<>(
                (Class) java.util.List.class, listField.getGenericType());

        java.util.List<Object> mixed = java.util.Arrays.asList(
                new MappedPayload("hero", 99),
                null,
                io.hyperfoil.tools.jjq.value.JqValues.parse("{\"tree\":true}"),
                io.hyperfoil.tools.jjq.value.JqValues.parse("[7,8]"),
                java.util.List.of(new MappedPayload("nested", 1)),
                new int[]{1, 2, 3},
                new String[]{"raw", "array"},
                "plain string through the tree");
        @SuppressWarnings("unchecked")
        String charPath = withMapper.toString((Object) mixed,
                (org.hibernate.type.descriptor.java.JavaType) listJavaType, null);
        assertEquals(serializeViaBytes(mapper, mixed, java.util.ArrayList.class), charPath);

        // Mixed-value maps and arrays keep the same guarantee.
        java.util.Map<String, Object> mixedMap = new java.util.LinkedHashMap<>();
        mixedMap.put("mapped", new MappedPayload("hero", 99));
        mixedMap.put("absent", null);
        mixedMap.put("tree", io.hyperfoil.tools.jjq.value.JqValues.parse("{\"t\":1}"));
        var mapField = new Object() {
            @SuppressWarnings("unused")
            java.util.Map<String, MappedPayload> items;
        }.getClass().getDeclaredField("items");
        var mapJavaType = new SimpleJavaType<>(
                (Class) java.util.Map.class, mapField.getGenericType());
        @SuppressWarnings("unchecked")
        String mapCharPath = withMapper.toString((Object) mixedMap,
                (org.hibernate.type.descriptor.java.JavaType) mapJavaType, null);
        assertEquals(serializeViaBytes(mapper, mixedMap, mixedMap.getClass()), mapCharPath);

        Object[] mixedArray = {new MappedPayload("hero", 99), null,
                io.hyperfoil.tools.jjq.value.JqValues.parse("42")};
        var arrayJavaType = new SimpleJavaType<>((Class) MappedPayload[].class);
        @SuppressWarnings("unchecked")
        String arrayCharPath = withMapper.toString((Object) mixedArray,
                (org.hibernate.type.descriptor.java.JavaType) arrayJavaType, null);
        assertEquals(serializeViaBytes(mapper, mixedArray, mixedArray.getClass()), arrayCharPath);
    }

    private static String serializeViaBytes(io.hyperfoil.tools.jjq.mapper.JqMapper mapper,
            Object value, Class<?> type) {
        io.hyperfoil.tools.jjq.value.BytOutput out = io.hyperfoil.tools.jjq.value.JqValues.acquireByteBuffer();
        try {
            JqMappedMessageBodyWriter.serializeBody(mapper, value, type, out);
            return new String(out.rawBytes(), 0, out.size(), java.nio.charset.StandardCharsets.UTF_8);
        } finally {
            io.hyperfoil.tools.jjq.value.JqValues.discardByteBuffer(out);
        }
    }

    /**
     * Issue #273: repeated and alternating column types serve correct cached
     * verdicts — a {@code List<@JqMapped>} column binds, a {@code List<String>}
     * column declines (fail-fast), and alternation between them stays exact.
     */
    @Test
    void alternatingColumnTypesKeepCorrectVerdicts() throws Exception {
        var withMapper = new JqValueFormatMapper(io.hyperfoil.tools.jjq.mapper.JqMapper.create());
        var listOfMapped = listOfJavaType();
        var listOfString = new SimpleJavaType<>(
                (Class) java.util.List.class, stringListType());
        java.util.List<MappedPayload> mapped = java.util.List.of(new MappedPayload("a", 1));

        for (int i = 0; i < 3; i++) {
            assertEquals(mapped, withMapper.fromString("[{\"label\":\"a\",\"score\":1}]", listOfMapped, null));
            @SuppressWarnings("unchecked")
            String written = withMapper.toString((Object) mapped,
                    (org.hibernate.type.descriptor.java.JavaType) listOfMapped, null);
            assertEquals("[{\"label\":\"a\",\"score\":1}]", written);
            // Unmapped element type keeps failing fast through the cache
            assertThrows(org.hibernate.HibernateException.class,
                    () -> withMapper.fromString("[]", listOfString, null));
            assertThrows(org.hibernate.HibernateException.class,
                    () -> withMapper.toString(java.util.List.of("x"),
                            (org.hibernate.type.descriptor.java.JavaType) listOfString, null));
        }
    }

    /** Declared {@code List<MappedPayload>} Java type via an anonymous-class field. */
    private static SimpleJavaType<java.util.List<MappedPayload>> listOfJavaType() throws Exception {
        var field = new Object() {
            @SuppressWarnings("unused")
            java.util.List<MappedPayload> items;
        }.getClass().getDeclaredField("items");
        return new SimpleJavaType<>((Class) java.util.List.class, field.getGenericType());
    }

    /** Declared {@code List<String>} generic type via an anonymous-class field. */
    private static java.lang.reflect.Type stringListType() throws Exception {
        return new Object() {
            @SuppressWarnings("unused")
            java.util.List<String> items;
        }.getClass().getDeclaredField("items").getGenericType();
    }
}
