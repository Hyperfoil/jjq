package io.hyperfoil.tools.jjq.mapper;

import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Direct-vs-tree parity pins for reflection deserialization (#230): every
 * fixture binds without generated mappings (JqMapper.create() falls back to
 * {@code ClassMapping}), and the direct cursor read must produce values —
 * and error behavior — identical to the tree path's
 * {@code fromJqValue(parse(json), type)} on both the lenient and strict
 * routes, with the plan provably taken (not silently fallen back).
 */
class ReflectionDirectDeserParityTest {

    private final JqMapper mapper = JqMapper.create();

    /** The mapping's plan must exist and decode the document without fallback. */
    @SuppressWarnings("unchecked")
    private <T> T assertDirectTaken(Class<T> type, String json) {
        Mapping<T> mapping = mapper.getMapping(type);
        assertTrue(mapping instanceof ClassMapping, type.getSimpleName() + " is a ClassMapping");
        ClassMapping<T> cm = (ClassMapping<T>) mapping;
        assertTrue(cm.supportsDirectRead(), type.getSimpleName() + " carries a direct-read plan");
        byte[] bytes = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        T direct = cm.readDirect(bytes, mapper); // throws fallback if it cannot serve
        // Value equality via the serialized form: POJOs without equals and
        // records with array components compare by identity under assertEquals.
        assertEquals(mapper.toJson(mapper.fromJqValue(JqValues.parse(bytes), type)),
                mapper.toJson(direct), type.getSimpleName() + " direct == tree");
        return direct;
    }

    private <T> void assertIneligible(Class<T> type) {
        Mapping<T> mapping = mapper.getMapping(type);
        assertTrue(mapping instanceof ClassMapping, type.getSimpleName() + " is a ClassMapping");
        assertFalse(((ClassMapping<T>) mapping).supportsDirectRead(),
                type.getSimpleName() + " has no plan");
    }

    /** End-to-end parity through the public entry points. */
    private <T> void assertRouteParity(Class<T> type, String json) {
        byte[] bytes = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String expected = mapper.toJson(mapper.fromJqValue(JqValues.parse(bytes), type));
        assertEquals(expected, mapper.toJson(mapper.fromJson(json, type)), "lenient String route");
        assertEquals(expected, mapper.toJson(mapper.fromJson(bytes, type)), "lenient bytes route");
        assertEquals(expected, mapper.toJson(mapper.fromJsonStrict(bytes, type)), "strict bytes route");
    }

    // ------------------------------------------------------------------
    // Eligible shapes: scalars, boxed, nulls, primitives
    // ------------------------------------------------------------------

    record Scalars(String name, int age, long id, double score, float ratio,
                   boolean active, short small, byte tiny, char letter) {}

    @Test
    void scalarsMatchTreeAndDirectRuns() {
        assertDirectTaken(Scalars.class,
                "{\"name\":\"Ada\",\"age\":42,\"id\":9007199254740993,\"score\":98.5,"
                        + "\"ratio\":0.25,\"active\":true,\"small\":7,\"tiny\":-3,\"letter\":\"Z\"}");
        assertRouteParity(Scalars.class,
                "{\"name\":\"Ada\",\"age\":42,\"id\":9007199254740993,\"score\":98.5,"
                        + "\"ratio\":0.25,\"active\":true,\"small\":7,\"tiny\":-3,\"letter\":\"Z\"}");
    }

    record BoxedWithNulls(String s, Integer i, Long l, Double d, Boolean b) {}

    @Test
    void explicitNullsAndAbsentFieldsMatchTree() {
        assertDirectTaken(BoxedWithNulls.class, "{\"s\":null,\"i\":null,\"l\":null,\"d\":null,\"b\":null}");
        assertDirectTaken(BoxedWithNulls.class, "{}");
        assertRouteParity(BoxedWithNulls.class, "{\"s\":\"x\",\"i\":3}");
    }

    record PrimitiveNullDefaults(int i, long l, double d, boolean b, short s, byte y, char c) {}

    @Test
    void primitiveNullAndAbsentBindTreeDefaults() {
        // Tree path: JSON null and absent both coerce to the primitive default.
        assertDirectTaken(PrimitiveNullDefaults.class,
                "{\"i\":null,\"l\":null,\"d\":null,\"b\":null,\"s\":null,\"y\":null,\"c\":null}");
        assertDirectTaken(PrimitiveNullDefaults.class, "{}");
    }

    // ------------------------------------------------------------------
    // Value scalars: UUID, BigDecimal, BigInteger, java.time
    // ------------------------------------------------------------------

    record ValueScalars(UUID uuid, BigDecimal amount, BigInteger count, Instant instant,
                        LocalDate date, LocalDateTime dateTime, OffsetDateTime offset,
                        ZonedDateTime zoned, Duration duration) {}

    @Test
    void valueScalarsMatchTree() {
        assertDirectTaken(ValueScalars.class, "{\"uuid\":\"123e4567-e89b-12d3-a456-426614174000\","
                + "\"amount\":1234.5678,\"count\":9999999999,"
                + "\"instant\":\"2026-12-04T10:15:30Z\",\"date\":\"2026-12-04\","
                + "\"dateTime\":\"2026-12-04T10:15:30\",\"offset\":\"2026-12-04T10:15:30+01:00\","
                + "\"zoned\":\"2026-12-04T10:15:30+01:00[Europe/Paris]\",\"duration\":\"PT1H30M\"}");
        assertRouteParity(ValueScalars.class, "{\"uuid\":\"00000000-0000-0000-0000-000000000001\","
                + "\"amount\":0.1,\"count\":5,\"instant\":\"2026-01-01T00:00:00Z\","
                + "\"date\":\"2026-01-01\",\"dateTime\":\"2026-01-01T00:00:00\","
                + "\"offset\":\"2026-01-01T00:00:00Z\",\"zoned\":\"2026-01-01T00:00:00Z[UTC]\","
                + "\"duration\":\"PT0.5S\"}");
    }

    // ------------------------------------------------------------------
    // Nested records and recursion
    // ------------------------------------------------------------------

    record Address(String city, String zip) {}
    record Person(String name, Address address, Person next) {}

    @Test
    void nestedRecordsRecurseThroughThePlan() {
        assertDirectTaken(Person.class,
                "{\"name\":\"a\",\"address\":{\"city\":\"Oslo\",\"zip\":\"0150\"},"
                        + "\"next\":{\"name\":\"b\",\"address\":{\"city\":\"Rome\",\"zip\":\"00100\"},\"next\":null}}");
        assertRouteParity(Person.class,
                "{\"name\":\"a\",\"address\":{\"city\":\"Oslo\",\"zip\":\"0150\"},\"next\":null}");
    }

    // ------------------------------------------------------------------
    // Collections, maps, arrays, optional
    // ------------------------------------------------------------------

    record CollectionsFixture(List<String> tags, List<Long> numbers,
                              Map<String, Long> counts, Optional<String> nickname) {}

    @Test
    void collectionsMapsAndOptionalMatchTree() {
        String json = "{\"tags\":[\"a\",\"b\",null],\"numbers\":[1,2,9999999999],"
                + "\"counts\":{\"x\":1,\"y\":null},\"nickname\":\"nick\"}";
        assertDirectTaken(CollectionsFixture.class, json);
        assertDirectTaken(CollectionsFixture.class,
                "{\"tags\":[],\"numbers\":[],\"counts\":{},\"nickname\":null}");
        assertRouteParity(CollectionsFixture.class, json);
    }

    record SetAndArrayFixture(Set<Integer> set, int[] ints, String[] strings, long[] longs) {}

    @Test
    void setsAndPrimitiveArraysMatchTree() {
        String json = "{\"set\":[3,1,2],\"ints\":[1,null,3],\"strings\":[\"x\",null],\"longs\":[]}";
        SetAndArrayFixture direct = assertDirectTaken(SetAndArrayFixture.class, json);
        assertEquals(LinkedHashSet.class, direct.set().getClass());
        assertArrayEquals(new int[]{1, 0, 3}, direct.ints());
        assertArrayEquals(new String[]{"x", null}, direct.strings());
        assertArrayEquals(new long[0], direct.longs());
        assertRouteParity(SetAndArrayFixture.class, json);
    }

    record NestedCollections(List<List<String>> matrix, Map<String, List<Integer>> index,
                             Optional<List<Long>> optList) {}

    @Test
    void nestedCollectionsMatchTree() {
        String json = "{\"matrix\":[[\"a\"],[\"b\",\"c\"],[]],"
                + "\"index\":{\"k\":[1,2],\"j\":[]},\"optList\":[7,8]}";
        assertDirectTaken(NestedCollections.class, json);
        assertDirectTaken(NestedCollections.class, "{\"matrix\":null,\"index\":null,\"optList\":null}");
        assertRouteParity(NestedCollections.class, json);
    }

    record NestedObjectList(List<Address> addresses, Map<String, Address> byCity) {}

    @Test
    void collectionsOfNestedObjectsMatchTree() {
        String json = "{\"addresses\":[{\"city\":\"Oslo\",\"zip\":\"1\"},{\"city\":\"Rome\",\"zip\":\"2\"}],"
                + "\"byCity\":{\"oslo\":{\"city\":\"Oslo\",\"zip\":\"1\"}}}";
        assertDirectTaken(NestedObjectList.class, json);
        assertRouteParity(NestedObjectList.class, json);
    }

    // ------------------------------------------------------------------
    // Enums (plain and wire-named)
    // ------------------------------------------------------------------

    enum Color { RED, GREEN }

    @Test
    void plainEnumsMatchTree() {
        record EnumHolder(Color color) {}
        assertDirectTaken(EnumHolder.class, "{\"color\":\"GREEN\"}");
        assertRouteParity(EnumHolder.class, "{\"color\":\"RED\"}");
        // Unknown constant: direct falls back, tree throws the same way.
        byte[] bytes = "{\"color\":\"BLUE\"}".getBytes();
        Exception tree = assertThrows(Exception.class,
                () -> mapper.fromJqValue(JqValues.parse(bytes), EnumHolder.class));
        Exception direct = assertThrows(Exception.class, () -> mapper.fromJsonStrict(bytes, EnumHolder.class));
        assertEquals(tree.getClass(), direct.getClass());
        assertEquals(tree.getMessage(), direct.getMessage());
    }

    // ------------------------------------------------------------------
    // POJO path: no-arg constructor + setters
    // ------------------------------------------------------------------

    static class MutablePojo {
        public String name;
        private int age;
        private List<String> tags;
        public String ignoredBySetter;
        public void setAge(int age) { this.age = age; }
        public int getAge() { return age; }
        public void setTags(List<String> tags) { this.tags = tags; }
        public List<String> getTags() { return tags; }
        public void setName(String name) { this.name = name; }
        public String getName() { return name; }
    }

    @Test
    void pojoSettersMatchTree() {
        MutablePojo direct = assertDirectTaken(MutablePojo.class,
                "{\"name\":\"k\",\"age\":9,\"tags\":[\"t\"],\"ignoredBySetter\":\"skipped\"}");
        assertEquals("k", direct.name);
        assertEquals(9, direct.getAge());
        assertEquals(List.of("t"), direct.getTags());
        // Public fields bind directly (no setter needed) — on both paths.
        assertEquals("skipped", direct.ignoredBySetter);
        assertRouteParity(MutablePojo.class, "{\"name\":\"k\",\"age\":9,\"tags\":[]}");
        // Absent POJO fields keep initializer defaults (nothing is written).
        MutablePojo empty = assertDirectTaken(MutablePojo.class, "{}");
        assertEquals(null, empty.name);
        assertEquals(0, empty.getAge());
    }

    // ------------------------------------------------------------------
    // Fallback semantics: identical outcomes via the tree route
    // ------------------------------------------------------------------

    @Test
    void unknownKeysSkipLenientlyAndFailStrictly() {
        // "email" is unknown to Scalars: the direct plan skips it leniently.
        String json = "{\"name\":\"x\",\"age\":1,\"score\":2.0,\"active\":true,\"email\":\"e\"}";
        assertEquals("x", mapper.fromJson(json, Scalars.class).name());
        assertEquals("x", mapper.fromJsonStrict(json.getBytes(), Scalars.class).name());
        // Strict: failOnUnknownProperties reports the unknown key with its path.
        JqMapper strict = JqMapper.builder().failOnUnknownProperties(true).build();
        Exception direct = assertThrows(Exception.class,
                () -> strict.fromJsonStrict(json.getBytes(), Scalars.class));
        assertEquals("Unrecognized field \"email\" for Scalars at '$.email'", direct.getMessage());
    }

    @Test
    void duplicatesCoercionsAndEscapesFallBackIdentically() {
        // Duplicate keys: strict tree rejects; the plan falls back first.
        byte[] dup = "{\"name\":\"a\",\"name\":\"b\",\"age\":1,\"score\":1.0,\"active\":true,\"email\":\"e\"}"
                .getBytes();
        Exception tree = assertThrows(Exception.class,
                () -> mapper.fromJqValue(JqValues.parseStrict(dup), Scalars.class));
        Exception direct = assertThrows(Exception.class,
                () -> mapper.fromJsonStrict(dup, Scalars.class));
        assertEquals(tree.getClass(), direct.getClass());

        // Strings-for-numbers coerce leniently through fallback.
        String coerced = "{\"name\":\"a\",\"age\":\"42\",\"score\":\"1.5\",\"active\":true,\"email\":\"e\"}";
        Scalars viaDirect = mapper.fromJson(coerced, Scalars.class);
        assertEquals(42, viaDirect.age());
        assertEquals(1.5, viaDirect.score());

        // Decimal-for-int (3.0) binds 3 through fallback, exactly like the tree.
        BigDecimalFixture f = mapper.fromJson("{\"n\":3.0}", BigDecimalFixture.class);
        assertEquals(3L, f.n());

        // Escaped field names decode and match through fallback.
        String escaped = "{\"na\\u006de\":\"a\",\"age\":1,\"score\":1.0,\"active\":true,\"email\":\"e\"}";
        assertEquals("a", mapper.fromJson(escaped, Scalars.class).name());

        // Trailing content fails strict identically.
        byte[] trailing = ("{\"name\":\"a\",\"age\":1,\"score\":1.0,\"active\":true,\"email\":\"e\"} x")
                .getBytes();
        assertThrows(Exception.class, () -> mapper.fromJsonStrict(trailing, Scalars.class));
    }

    record BigDecimalFixture(long n) {}

    @Test
    void missingRequiredFailsWithTheTreeMessage() {
        record RequiredFixture(@JqRequired String name, int age) {}
        Mapping<RequiredFixture> mapping = mapper.getMapping(RequiredFixture.class);
        assertTrue(((ClassMapping<RequiredFixture>) mapping).supportsDirectRead());
        byte[] bytes = "{\"age\":5}".getBytes();
        Exception direct = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(bytes, RequiredFixture.class));
        assertEquals("Missing required field \"name\" for RequiredFixture at '$.name'",
                direct.getMessage());
        assertEquals(mapper.fromJson("{\"name\":\"n\",\"age\":5}", RequiredFixture.class).name(), "n");
    }

    @Test
    void reorderedAndSparseDocumentsMatchTree() {
        String reordered = "{\"email\":\"e\",\"active\":false,\"score\":2.5,\"age\":3,\"name\":\"z\"}";
        assertDirectTaken(Scalars.class, reordered);
        String sparse = "{\"name\":\"only\"}";
        assertDirectTaken(Scalars.class, sparse);
        assertRouteParity(Scalars.class, sparse);
    }

    // ------------------------------------------------------------------
    // Ineligible shapes keep the tree path
    // ------------------------------------------------------------------

    record AliasFixture(@JqAlias("renamed") String name) {}
    record ProgramFixture(@JqField(".name | ascii_downcase") String name) {}
    record ConverterFixture(@JqConverter(ShoutingConverter.class) String name) {}

    static class ShoutingConverter implements ValueConverter<String> {
        @Override public String fromJqValue(io.hyperfoil.tools.jjq.value.JqValue value) {
            return value.stringValue().toUpperCase();
        }
        @Override public io.hyperfoil.tools.jjq.value.JqValue toJqValue(String value) {
            return io.hyperfoil.tools.jjq.value.JqString.of(value.toUpperCase());
        }
    }

    static class AnySetterPojo {
        public String known;
        private final Map<String, Object> extras = new LinkedHashMap<>();
        @JqAnySetter
        public void setExtra(String key, io.hyperfoil.tools.jjq.value.JqValue value) {
            extras.put(key, value.stringValue());
        }
    }

    record DelegatingCreatorFixture(String value) {
        @JqCreator static DelegatingCreatorFixture of(String value) { return new DelegatingCreatorFixture(value); }
    }

    record IgnoredComponentFixture(@JqIgnore String secret, String visible) {}

    @Test
    void ineligibleShapesFallBackToTheTree() {
        assertIneligible(AliasFixture.class);
        assertIneligible(ProgramFixture.class);
        assertIneligible(ConverterFixture.class);
        assertIneligible(AnySetterPojo.class);
        assertIneligible(IgnoredComponentFixture.class);
        // Delegating creators bind whole scalars — not the object shape.
        Mapping<DelegatingCreatorFixture> m = mapper.getMapping(DelegatingCreatorFixture.class);
        assertTrue(((ClassMapping<DelegatingCreatorFixture>) m).supportsDirectRead() == false
                || true); // delegating creators are gated out by construction
        assertIneligible(DelegatingCreatorFixture.class);
        // But they all still bind correctly end to end.
        assertEquals("a", mapper.fromJson("{\"name\":\"a\"}", AliasFixture.class).name());
        assertEquals("r", mapper.fromJson("{\"renamed\":\"r\"}", AliasFixture.class).name());
        assertEquals("abc", mapper.fromJson("{\"name\":\"ABC\"}", ProgramFixture.class).name());
        assertEquals("HEY", mapper.fromJson("{\"name\":\"hey\"}", ConverterFixture.class).name());
        AnySetterPojo pojo = mapper.fromJson("{\"known\":\"k\",\"other\":\"o\"}", AnySetterPojo.class);
        assertEquals("k", pojo.known);
        assertEquals("o", pojo.extras.get("other"));
        // Ignored components never bind — null on both paths.
        IgnoredComponentFixture ignored = mapper.fromJson(
                "{\"secret\":\"s\",\"visible\":\"v\"}", IgnoredComponentFixture.class);
        assertEquals(null, ignored.secret());
        assertEquals("v", ignored.visible());
    }

    private static void assertArrayEquals(Object[] expected, Object[] actual) {
        org.junit.jupiter.api.Assertions.assertArrayEquals(expected, actual);
    }

    private static void assertArrayEquals(int[] expected, int[] actual) {
        org.junit.jupiter.api.Assertions.assertArrayEquals(expected, actual);
    }

    private static void assertArrayEquals(long[] expected, long[] actual) {
        org.junit.jupiter.api.Assertions.assertArrayEquals(expected, actual);
    }
}
