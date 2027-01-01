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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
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

    // ------------------------------------------------------------------
    // Review round 1: enum and Type-route regressions, deep recursion,
    // required order, creator/builder/id/wide eligibility
    // ------------------------------------------------------------------

    @Test
    void topLevelEnumsBindOnEveryRoute() {
        // The direct-read hooks must not resolve mappings for enum targets:
        // all six public routes bind exactly as before #230.
        assertEquals(Color.RED, mapper.fromJson("\"RED\"", Color.class));
        assertEquals(Color.RED, mapper.fromJson("\"RED\"".getBytes(), Color.class));
        assertEquals(Color.RED, mapper.fromJsonStrict("\"RED\"".getBytes(), Color.class));
        assertEquals(Color.GREEN, mapper.fromJson("\"GREEN\"", (java.lang.reflect.Type) Color.class));
        assertEquals(Color.GREEN, mapper.fromJson("\"GREEN\"".getBytes(), (java.lang.reflect.Type) Color.class));
        assertEquals(Color.RED, mapper.fromJsonStrict("\"RED\"".getBytes(), (java.lang.reflect.Type) Color.class));
        // Enum arrays and enum elements through the Type routes.
        assertArrayEquals(new Color[]{Color.RED, Color.GREEN},
                mapper.fromJson("[\"RED\",\"GREEN\"]".getBytes(), Color[].class));
    }

    @Test
    void stringTypeRouteBindsJdkScalarsLikeFromJqValue() {
        // fromJson(String, Type) must keep its pre-#230 semantics: JDK
        // scalars, collections and Object bind through toJava, never
        // through mapping resolution.
        Object five = 5;
        Object fiveLong = 5L;
        assertEquals(five, mapper.fromJson("5", (java.lang.reflect.Type) Integer.class));
        assertEquals("x", mapper.fromJson("\"x\"", (java.lang.reflect.Type) String.class));
        assertEquals(java.util.Map.of("a", 1L), mapper.fromJson("{\"a\":1}", (java.lang.reflect.Type) Map.class));
        assertEquals(java.util.List.of(1L, 2L), mapper.fromJson("[1,2]", (java.lang.reflect.Type) List.class));
        assertEquals(java.util.UUID.fromString("123e4567-e89b-12d3-a456-426614174000"),
                mapper.fromJson("\"123e4567-e89b-12d3-a456-426614174000\"",
                        (java.lang.reflect.Type) java.util.UUID.class));
        assertEquals(fiveLong, mapper.fromJson("5", (java.lang.reflect.Type) Object.class));
        assertEquals(five, mapper.fromJson("5", (java.lang.reflect.Type) int.class));
        // The bytes Type routes now agree (they previously crashed in
        // privateLookupIn for these targets — a pre-existing quirk the
        // routing gate also removed).
        assertEquals(five, mapper.fromJson("5".getBytes(), (java.lang.reflect.Type) Integer.class));
        assertEquals(java.util.List.of(1L, 2L),
                mapper.fromJsonStrict("[1,2]".getBytes(), (java.lang.reflect.Type) List.class));
        assertEquals(five, mapper.fromJson("5".getBytes(), (java.lang.reflect.Type) int.class));
    }

    @Test
    void deeplyNestedRecursiveRecordsFallBackBeforeStackOverflow() {
        StringBuilder json = new StringBuilder();
        for (int i = 0; i < 200; i++) json.append("{\"name\":\"n").append(i).append("\",\"address\":null,\"next\":");
        json.append("null");
        for (int i = 0; i < 200; i++) json.append("}");
        Person person = mapper.fromJson(json.toString(), Person.class);
        assertEquals("n0", person.name());
        Person tail = person;
        int depth = 0;
        while (tail.next() != null) {
            tail = tail.next();
            depth++;
        }
        assertEquals(199, depth);
        // Strict route handles the same document identically.
        Person strict = mapper.fromJsonStrict(json.toString().getBytes(), Person.class);
        assertEquals("n0", strict.name());
    }

    @JqOrder({"zeta", "alpha"})
    record OrderedRequiredFixture(@JqRequired String alpha, @JqRequired String zeta) {}

    @Test
    void missingRequiredReportsDeclarationOrderLikeTheTree() {
        // @JqOrder reorders the matching slots (zeta first), but the
        // required error must name the first wire in declaration order
        // (alpha — the tree's checkRequired order).
        byte[] bytes = "{}".getBytes();
        Exception tree = assertThrows(JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse(bytes), OrderedRequiredFixture.class));
        Exception direct = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(bytes, OrderedRequiredFixture.class));
        assertEquals(tree.getMessage(), direct.getMessage());
        assertTrue(direct.getMessage().contains("\"alpha\""),
                "declaration-order wire reported first: " + direct.getMessage());
    }

    record PropertyCreatorFixture(String name, int age) {
        @JqCreator static PropertyCreatorFixture of(@JqName("name") String name,
                @JqName("age") int age) {
            return new PropertyCreatorFixture(name, age);
        }
    }

    @Test
    void propertyCreatorRecordsDirectRead() {
        PropertyCreatorFixture direct = assertDirectTaken(PropertyCreatorFixture.class,
                "{\"name\":\"k\",\"age\":3}");
        assertEquals(new PropertyCreatorFixture("k", 3), direct);
    }

    static class PojoPropertyCreator {
        public String name;
        @JqCreator
        PojoPropertyCreator(@JqName("name") String name) { this.name = name; }
    }

    @Test
    void pojoPropertyCreatorsStayIneligible() {
        // POJO property creators bind in two phases (creator then setters).
        assertIneligible(PojoPropertyCreator.class);
        assertEquals("k", mapper.fromJson("{\"name\":\"k\"}", PojoPropertyCreator.class).name);
    }

    @JqBuilder(value = BuilderPojo.Builder.class, factory = "builder", prefix = "")
    static class BuilderPojo {
        public String name;
        public static Builder builder() { return new Builder(); }
        public static class Builder {
            private final BuilderPojo v = new BuilderPojo();
            public Builder name(String name) { v.name = name; return this; }
            public BuilderPojo build() { return v; }
        }
    }

    @Test
    void builderPojosStayIneligible() {
        // Builders bind through per-property binder handles — the plan
        // cannot express the two-phase construction.
        assertIneligible(BuilderPojo.class);
        assertEquals("k", mapper.fromJson("{\"name\":\"k\"}", BuilderPojo.class).name);
    }

    record WideRecord(String f00, String f01, String f02, String f03, String f04,
                      String f05, String f06, String f07, String f08, String f09,
                      String f10, String f11) {}

    @Test
    void wideRecordsUseTheKeyTable() {
        StringBuilder json = new StringBuilder("{");
        for (int i = 0; i <= 11; i++) {
            if (i > 0) json.append(',');
            json.append("\"f").append(String.format("%02d", i)).append("\":\"v").append(i).append('"');
        }
        json.append('}');
        WideRecord direct = assertDirectTaken(WideRecord.class, json.toString());
        assertEquals("v11", direct.f11());
        // Reordered and sparse wide documents match too.
        assertDirectTaken(WideRecord.class, "{\"f11\":\"z\",\"f00\":\"a\"}");
    }

    @Test
    void anyGetterOnlyClassesStayEligible() {
        // A lone @JqAnyGetter affects serialization only: the deser plan
        // must still apply (any-setters are what disqualify).
        Mapping<AnyGetterPojo> mapping = mapper.getMapping(AnyGetterPojo.class);
        assertTrue(((ClassMapping<AnyGetterPojo>) mapping).supportsDirectRead(),
                "any-getter-only POJO keeps the direct-read plan");
        AnyGetterPojo direct = assertDirectTaken(AnyGetterPojo.class, "{\"known\":\"k\"}");
        assertEquals("k", direct.known);
    }

    static class AnyGetterPojo {
        public String known;
        @JqAnyGetter
        public java.util.Map<String, Object> extras() { return java.util.Map.of(); }
    }

    // ------------------------------------------------------------------
    // Review round 2: targetIndex default placement under @JqOrder,
    // object-depth boundary
    // ------------------------------------------------------------------

    @JqOrder({"opt", "age", "name"})
    record ReorderedSparse(String name, int age, Optional<String> opt) {}

    @Test
    void jqOrderSparseDocumentsKeepPerFieldDefaults() {
        // Slots are reordered away from constructor positions; absent
        // fields' defaults must land at their constructor index, not the
        // slot index (the round-2 bug filled Optional.empty into name's
        // position and null into opt's).
        ReorderedSparse direct = assertDirectTaken(ReorderedSparse.class, "{\"name\":\"Ada\"}");
        assertEquals("Ada", direct.name());
        assertEquals(0, direct.age());
        assertEquals(Optional.empty(), direct.opt());
        // All fields present still binds correctly through reordered slots.
        ReorderedSparse full = assertDirectTaken(ReorderedSparse.class,
                "{\"name\":\"Bo\",\"age\":7,\"opt\":\"hi\"}");
        assertEquals("Bo", full.name());
        assertEquals(7, full.age());
        assertEquals(Optional.of("hi"), full.opt());
        assertRouteParity(ReorderedSparse.class, "{\"name\":\"Ada\"}");
    }

    @JqOrder({"age", "name"})
    record ReorderedPrimitive(String name, int age) {}

    @Test
    void jqOrderPrimitiveAbsentDoesNotSilentlyFallBack() {
        // The buggy slot-indexed fill put null into the int constructor
        // position, NPE-ing the spreader into a silent fallback.
        ReorderedPrimitive direct = assertDirectTaken(ReorderedPrimitive.class, "{\"name\":\"Ada\"}");
        assertEquals("Ada", direct.name());
        assertEquals(0, direct.age());
    }

    private static String nestedPersonJson(int levels) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < levels; i++) {
            sb.append("{\"name\":\"n\",\"address\":null,\"next\":");
        }
        sb.append("null");
        for (int i = 0; i < levels; i++) sb.append("}");
        return sb.toString();
    }

    @Test
    void objectDepthBoundaryFallsBackPast64() {
        @SuppressWarnings("unchecked")
        ClassMapping<Person> cm = (ClassMapping<Person>) mapper.getMapping(Person.class);
        assertTrue(cm.supportsDirectRead());
        // 65 nested objects: outer at depth 0, deepest at 64 — direct serves.
        Person deep = cm.readDirect(nestedPersonJson(65).getBytes(), mapper);
        assertEquals("n", deep.name());
        // 66: the deepest level crosses the guard and falls back (the tree
        // path then binds it under the exact maxDepth policy).
        assertThrows(DirectReadFallbackException.class,
                () -> cm.readDirect(nestedPersonJson(66).getBytes(), mapper));
        assertEquals("n", mapper.fromJson(nestedPersonJson(66), Person.class).name());
    }

    record IntArrayBox(int[] values) {}

    @Test
    void unclosedNestedContainersAlwaysFallBackFromDirectRead() {
        @SuppressWarnings("unchecked")
        ClassMapping<IntArrayBox> boxCm = (ClassMapping<IntArrayBox>) mapper.getMapping(IntArrayBox.class);
        assertTrue(boxCm.supportsDirectRead());
        assertDirectTaken(IntArrayBox.class, "{\"values\":[1,2]}");
        assertDirectTaken(IntArrayBox.class, "{\"values\":[]}");
        assertThrows(DirectReadFallbackException.class,
                () -> boxCm.readDirect("{\"values\":[1}".getBytes(), mapper));
        assertThrows(DirectReadFallbackException.class,
                () -> boxCm.readDirect("{\"values\":[1 2]}".getBytes(), mapper));

        @SuppressWarnings("unchecked")
        ClassMapping<Person> personCm = (ClassMapping<Person>) mapper.getMapping(Person.class);
        assertThrows(DirectReadFallbackException.class,
                () -> personCm.readDirect(
                        "{\"name\":\"a\",\"address\":{\"city\":\"Oslo\" \"zip\":\"0150\"}}".getBytes(), mapper));
    }

    // ---- Issue #260: constructor / setter failures must wrap without retrying ----

    static int rejectingCalls;

    public record Rejecting(int x) {
        public Rejecting {
            rejectingCalls++;
            throw new IllegalStateException("rejected");
        }
    }

    public record RejectingIae(int x) {
        public RejectingIae {
            rejectingCalls++;
            throw new IllegalArgumentException("bad x");
        }
    }

    public record RejectingCreator(int x) {
        @JqCreator
        public static RejectingCreator create(@JqName("x") int x) {
            rejectingCalls++;
            throw new IllegalStateException("creator rejected");
        }
    }

    public static class RejectingCtorPojo {
        public int x;

        public RejectingCtorPojo() {
            rejectingCalls++;
            throw new IllegalStateException("ctor rejected");
        }
    }

    public static class RejectingSetterPojo {
        private int x;

        public RejectingSetterPojo() {
            rejectingCalls++;
        }

        public int getX() { return x; }

        public void setX(int x) {
            throw new IllegalStateException("setter rejected");
        }
    }

    @Test
    void constructorAndSetterFailuresWrapWithoutRetrying() {
        byte[] json = "{\"x\":1}".getBytes(java.nio.charset.StandardCharsets.UTF_8);

        // Exact issue #260 repro: reflection DirectReader wraps once (calls == 1)
        rejectingCalls = 0;
        JqMapperException strictEx = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(json, Rejecting.class));
        assertInstanceOf(IllegalStateException.class, strictEx.getCause());
        assertEquals("rejected", strictEx.getCause().getMessage());
        assertEquals(1, rejectingCalls);

        // Lenient fromJson must also not retry
        rejectingCalls = 0;
        JqMapperException lenientEx = assertThrows(JqMapperException.class,
                () -> mapper.fromJson(json, Rejecting.class));
        assertInstanceOf(IllegalStateException.class, lenientEx.getCause());
        assertEquals(1, rejectingCalls);

        // IllegalArgumentException from a compact constructor must NOT trigger fromJson fallback retry
        rejectingCalls = 0;
        JqMapperException iaeStrict = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(json, RejectingIae.class));
        assertInstanceOf(IllegalArgumentException.class, iaeStrict.getCause());
        assertEquals(1, rejectingCalls);

        rejectingCalls = 0;
        JqMapperException iaeLenient = assertThrows(JqMapperException.class,
                () -> mapper.fromJson(json, RejectingIae.class));
        assertInstanceOf(IllegalArgumentException.class, iaeLenient.getCause());
        assertEquals(1, rejectingCalls);

        // Property @JqCreator failure wraps once without retrying
        rejectingCalls = 0;
        JqMapperException creatorEx = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(json, RejectingCreator.class));
        assertInstanceOf(IllegalStateException.class, creatorEx.getCause());
        assertEquals(1, rejectingCalls);

        // POJO no-arg constructor failure wraps once without retrying
        rejectingCalls = 0;
        JqMapperException pojoCtorEx = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(json, RejectingCtorPojo.class));
        assertInstanceOf(IllegalStateException.class, pojoCtorEx.getCause());
        assertEquals(1, rejectingCalls);

        // POJO setter failure wraps once without retrying
        rejectingCalls = 0;
        JqMapperException pojoSetterEx = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(json, RejectingSetterPojo.class));
        assertInstanceOf(IllegalStateException.class, pojoSetterEx.getCause());
        assertEquals(1, rejectingCalls);
    }

    record RejectingListWrapper(List<Rejecting> items) {}
    record RejectingArrayWrapper(Rejecting[] items) {}
    record RejectingHolder(Rejecting r) {}
    record RejectingMapHolder(Map<String, Rejecting> m) {}
    record RejectingCreatorHolder(RejectingCreator c) {}
    record RejectingSetterHolder(RejectingSetterPojo p) {}

    @Test
    void nestedAndListRejectingConstructorsDoNotRetryOrLosePath() {
        // Issue #262: reflection direct-read containers propagate user failures with paths & calls == 1
        byte[] listJson = "{\"items\":[null,{\"x\":1}]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        rejectingCalls = 0;
        JqMapperException listEx = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(listJson, RejectingListWrapper.class));
        assertInstanceOf(IllegalStateException.class, listEx.getCause());
        assertTrue(listEx.getMessage().contains("$.items[1]"), listEx.getMessage());
        assertEquals(1, rejectingCalls);

        rejectingCalls = 0;
        JqMapperException lenientListEx = assertThrows(JqMapperException.class,
                () -> mapper.fromJson(listJson, RejectingListWrapper.class));
        assertInstanceOf(IllegalStateException.class, lenientListEx.getCause());
        assertTrue(lenientListEx.getMessage().contains("$.items[1]"), lenientListEx.getMessage());
        assertEquals(1, rejectingCalls);

        // Trailing syntax error preserves syntax-before-binding without retrying
        rejectingCalls = 0;
        assertThrows(IllegalArgumentException.class,
                () -> mapper.fromJsonStrict("{\"items\":[null,{\"x\":1},]}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        RejectingListWrapper.class));
        assertEquals(1, rejectingCalls);

        // Array field
        rejectingCalls = 0;
        JqMapperException arrEx = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(listJson, RejectingArrayWrapper.class));
        assertInstanceOf(IllegalStateException.class, arrEx.getCause());
        assertTrue(arrEx.getMessage().contains("$.items[1]"), arrEx.getMessage());
        assertEquals(1, rejectingCalls);

        // Direct nested object field
        rejectingCalls = 0;
        JqMapperException holderEx = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict("{\"r\":{\"x\":1}}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        RejectingHolder.class));
        assertInstanceOf(IllegalStateException.class, holderEx.getCause());
        assertTrue(holderEx.getMessage().contains("$.r"), holderEx.getMessage());
        assertEquals(1, rejectingCalls);

        // Map field
        rejectingCalls = 0;
        JqMapperException mapEx = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict("{\"m\":{\"k\":{\"x\":1}}}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        RejectingMapHolder.class));
        assertInstanceOf(IllegalStateException.class, mapEx.getCause());
        assertTrue(mapEx.getMessage().contains("$.m.k"), mapEx.getMessage());
        assertEquals(1, rejectingCalls);

        // Nested @JqCreator and nested POJO setter failures
        rejectingCalls = 0;
        JqMapperException creatorEx = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict("{\"c\":{\"x\":1}}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        RejectingCreatorHolder.class));
        assertInstanceOf(IllegalStateException.class, creatorEx.getCause());
        assertTrue(creatorEx.getMessage().contains("$.c"), creatorEx.getMessage());
        assertEquals(1, rejectingCalls);

        rejectingCalls = 0;
        JqMapperException setterEx = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict("{\"p\":{\"x\":1}}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        RejectingSetterHolder.class));
        assertInstanceOf(IllegalStateException.class, setterEx.getCause());
        assertTrue(setterEx.getMessage().contains("$.p"), setterEx.getMessage());
        assertEquals(1, rejectingCalls);
    }

    // ---- Issue #267 audit: DirectReader wire keys must reject unpaired surrogates ----

    record UnpairedWireKey(@JqName("\uD800-k") int v) {}
    record UnpairedAliasKey(@JqAlias("\uD800-a") int v) {}

    @Test
    void unpairedSurrogateWireKeyDeclinesDirectReadAndDoesNotMatchQuestionMark() {
        assertIneligible(UnpairedWireKey.class);
        assertFalse(BindingSchema.forType(UnpairedWireKey.class, mapper).eligibleForDirectReader());
        assertFalse(BindingSchema.forType(UnpairedAliasKey.class, mapper).eligibleForDirectReader());

        byte[] qmark = "{\"?-k\":42}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0, mapper.fromJsonStrict(qmark, UnpairedWireKey.class).v());
        assertEquals(0, mapper.fromJson(qmark, UnpairedWireKey.class).v());
        assertEquals(42, mapper.fromJson("{\"\\uD800-k\":42}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                UnpairedWireKey.class).v());
    }

    // ---- Issue #378 #7: wide sparse nested objects (>32 unknown fields) stay on DirectReader ----

    record SparseUser(boolean default_profile, String screen_name) {}
    record SparseStatus(SparseUser user) {}
    record SparseFeed(List<SparseStatus> statuses) {}

    @Test
    void wideSparseNestedObjectsStayOnDirectReadAndEnforceStrictDuplicates() {
        java.util.function.BiFunction<Integer, Boolean, String> makeUser = (idx, extraField) -> {
            StringBuilder sb = new StringBuilder("{\n");
            for (int k = 0; k < 38; k++) {
                if (k == 2) {
                    sb.append("      \"screen_name\": \"user_").append(idx).append("\",\n");
                } else if (k == 30) {
                    sb.append("      \"default_profile\": ").append((idx & 1) == 0).append(",\n");
                }
                sb.append("      \"u_field_").append(k).append("\": ").append(k);
                if (k + 1 < 38 || extraField) sb.append(",\n");
            }
            if (extraField) {
                sb.append("      \"u_optional\": \"yes\"\n");
            }
            sb.append("    }");
            return sb.toString();
        };

        StringBuilder feed = new StringBuilder("{\n  \"statuses\": [\n");
        for (int i = 0; i < 6; i++) {
            if (i > 0) feed.append(",\n");
            feed.append("    {\n");
            feed.append("      \"metadata\": {\"result_type\": \"recent\", \"iso\": \"en\"},\n");
            for (int k = 0; k < 22; k++) {
                feed.append("      \"s_field_").append(k).append("\": ").append(k).append(",\n");
            }
            if ((i & 1) == 0) {
                feed.append("      \"retweeted_status\": {\"only_tag\": {\"urls\": []}, \"user\": ")
                        .append(makeUser.apply(100 + i, false)).append("},\n");
            }
            feed.append("      \"user\": ").append(makeUser.apply(i, i == 3)).append("\n");
            feed.append("    }");
        }
        feed.append("\n  ],\n  \"search_metadata\": {\"count\": 6}\n}");
        String json = feed.toString();

        assertDirectTaken(SparseFeed.class, json);
        assertRouteParity(SparseFeed.class, json);
        SparseFeed parsed = mapper.fromJsonStrict(
                json.getBytes(java.nio.charset.StandardCharsets.UTF_8), SparseFeed.class);
        assertEquals(6, parsed.statuses().size());
        assertEquals("user_3", parsed.statuses().get(3).user().screen_name());
        assertFalse(parsed.statuses().get(3).user().default_profile());
        assertEquals("user_4", parsed.statuses().get(4).user().screen_name());
        assertTrue(parsed.statuses().get(4).user().default_profile());

        // Duplicate unknown key at index 35 (>32) in the 4th user (after exempt shape cached!)
        int marker = json.indexOf("\"screen_name\": \"user_3\"");
        String dupLaterUser = json.substring(0, marker)
                + json.substring(marker).replaceFirst("\"u_field_35\": 35", "\"u_field_3\": 999");
        byte[] dupLaterBytes = dupLaterUser.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class,
                () -> mapper.fromJsonStrict(dupLaterBytes, SparseFeed.class));

        // Duplicate unknown key inside a skipped 38-field retweeted_status.user (after cached!)
        int rtMarker = json.indexOf("\"screen_name\": \"user_104\"");
        String dupSkippedUser = json.substring(0, rtMarker)
                + json.substring(rtMarker).replaceFirst("\"u_field_36\": 36", "\"u_field_1\": 999");
        byte[] dupSkippedBytes = dupSkippedUser.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class,
                () -> mapper.fromJsonStrict(dupSkippedBytes, SparseFeed.class));
    }
}
