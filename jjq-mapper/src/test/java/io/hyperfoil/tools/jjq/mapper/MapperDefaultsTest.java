package io.hyperfoil.tools.jjq.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

/**
 * Mapper-wide defaults (issue #294): case-insensitive properties/enums,
 * unknown-enum-as-null, single-value-as-array, null-for-primitives.
 */
class MapperDefaultsTest {

    public record Person(String firstName) {}

    public enum Status { ACTIVE, DISABLED }

    public record Primitive(int count) {}

    public record Arrays(List<String> tags, Set<Integer> ids, String[] names) {}

    private final JqMapper strict = JqMapper.builder().build();

    @Test
    void caseInsensitiveProperties() {
        JqMapper mapper = JqMapper.builder()
                .acceptCaseInsensitiveProperties(true).build();
        assertEquals(new Person("Bob"), mapper.fromJson("{\"FIRSTNAME\":\"Bob\"}", Person.class));
        // Default stays case-sensitive.
        assertEquals(new Person(null),
                strict.fromJson("{\"FIRSTNAME\":\"Bob\"}", Person.class));
    }

    @Test
    void caseInsensitiveEnums() {
        JqMapper mapper = JqMapper.builder()
                .acceptCaseInsensitiveEnums(true).build();
        assertEquals(Status.ACTIVE,
                mapper.fromJqValue(io.hyperfoil.tools.jjq.value.JqValues.parse("\"active\""),
                        Status.class));
        assertThrows(JqMapperException.class, () -> strict.fromJqValue(
                io.hyperfoil.tools.jjq.value.JqValues.parse("\"active\""), Status.class));
    }

    @JqEnum(onUnknown = JqEnum.OnUnknown.NULL)
    public enum LenientEnum { ACTIVE }

    @Test
    void caseInsensitiveEnumBeatsLenientNull() {
        JqMapper mapper = JqMapper.builder().acceptCaseInsensitiveEnums(true).build();
        assertEquals(LenientEnum.ACTIVE, mapper.fromJqValue(
                io.hyperfoil.tools.jjq.value.JqValues.parse("\"active\""), LenientEnum.class));
    }

    @Test
    void primitiveArrayElementNull() {
        JqMapper mapper = JqMapper.builder().failOnNullForPrimitives(true).build();
        assertThrows(JqMapperException.class, () -> mapper.fromJson("[null]", int[].class));
    }

    public static class CasePojo {
        public int count = 1;

        public CasePojo() {}
    }

    @Test
    void caseInsensitiveUpdateValue() {
        JqMapper mapper = JqMapper.builder().acceptCaseInsensitiveProperties(true).build();
        CasePojo pojo = new CasePojo();
        mapper.updateValue(pojo, "{\"COUNT\":5}");
        assertEquals(5, pojo.count);
    }

    @Test
    void orderMapEntriesByKeys() {
        java.util.Map<String, Integer> map = new java.util.LinkedHashMap<>();
        map.put("b", 2);
        map.put("a", 1);
        assertEquals("{\"b\":2,\"a\":1}", strict.toJson(map));
        JqMapper sorted = JqMapper.builder().orderMapEntriesByKeys(true).build();
        assertEquals("{\"a\":1,\"b\":2}", sorted.toJson(map));
    }

    @Test
    void orderMapEntriesByKeysDirectWriters() throws Exception {
        java.util.Map<String, Integer> map = new java.util.LinkedHashMap<>();
        map.put("b", 2);
        map.put("a", 1);
        JqMapper sorted = JqMapper.builder().orderMapEntriesByKeys(true).build();
        assertEquals("{\"a\":1,\"b\":2}", new String(
                sorted.toJsonBytes(map), java.nio.charset.StandardCharsets.UTF_8));
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        sorted.writeJson(map, out);
        assertEquals("{\"a\":1,\"b\":2}",
                out.toString(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void unknownEnumValuesAsNull() {
        JqMapper mapper = JqMapper.builder()
                .readUnknownEnumValuesAsNull(true).build();
        assertNull(mapper.fromJqValue(
                io.hyperfoil.tools.jjq.value.JqValues.parse("\"NOPE\""), Status.class));
        assertThrows(JqMapperException.class, () -> strict.fromJqValue(
                io.hyperfoil.tools.jjq.value.JqValues.parse("\"NOPE\""), Status.class));
    }

    @Test
    void singleValueAsArray() {
        JqMapper mapper = JqMapper.builder()
                .acceptSingleValueAsArray(true).build();
        Arrays single = mapper.fromJson(
                "{\"tags\":\"x\",\"ids\":1,\"names\":\"x\"}", Arrays.class);
        assertEquals(List.of("x"), single.tags());
        assertEquals(Set.of(1), single.ids());
        assertEquals(List.of("x"), List.of(single.names()));
        assertThrows(ShapeMismatchException.class,
                () -> strict.fromJson("{\"tags\":\"x\"}", Arrays.class));
    }

    @Test
    void nullForPrimitives() {
        JqMapper mapper = JqMapper.builder()
                .failOnNullForPrimitives(true).build();
        assertThrows(JqMapperException.class,
                () -> mapper.fromJson("{\"count\":null}", Primitive.class));
        // Absent keys still bind the default.
        assertEquals(new Primitive(0), mapper.fromJson("{}", Primitive.class));
        // Default without the flag binds 0 for explicit null.
        assertEquals(new Primitive(0), strict.fromJson("{\"count\":null}", Primitive.class));
    }
}
