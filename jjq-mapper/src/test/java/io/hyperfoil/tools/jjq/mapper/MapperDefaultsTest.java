package io.hyperfoil.tools.jjq.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.MonthDay;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.Year;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.CharOutput;
import io.hyperfoil.tools.jjq.value.JqValues;

/**
 * Mapper-wide defaults (issue #294): case-insensitive properties/enums,
 * unknown-enum-as-null, single-value-as-array, null-for-primitives,
 * orderMapEntriesByKeys, namingStrategy, inclusion,
 * sortPropertiesAlphabetically, defaultTimeZone, writeDatesAsTimestamps,
 * and failOnEmptyBeans.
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

    @Test
    void nullForPrimitivesUpdateValueIncludesFieldPath() {
        JqMapper mapper = JqMapper.builder().failOnNullForPrimitives(true).build();
        CasePojo pojo = new CasePojo();
        JqMapperException ex = assertThrows(JqMapperException.class,
                () -> mapper.updateValue(pojo, "{\"count\":null}"));
        assertTrue(ex.getMessage().contains("count"), ex.getMessage());
        assertEquals("$.count", ex.path());
    }

    public record MapHolder(Map<String, Integer> scores) {}

    public static class AnyGetterBean {
        public final Map<String, Integer> extras = new LinkedHashMap<>();

        public AnyGetterBean() {}

        @JqAnyGetter
        public Map<String, Integer> extras() { return extras; }
    }

    @Test
    void orderMapEntriesByKeysDirectPathsAndAnyGetter() {
        Map<String, Integer> map = new LinkedHashMap<>();
        map.put("z", 3);
        map.put("a", 1);
        map.put("m", 2);
        JqMapper sorted = JqMapper.builder().orderMapEntriesByKeys(true).build();

        // Record Map field exercises ClassMapping.appendFieldJsonBytes -> appendJsonMapBytesInner.
        assertEquals("{\"scores\":{\"a\":1,\"m\":2,\"z\":3}}",
                new String(sorted.toJsonBytes(new MapHolder(map)), StandardCharsets.UTF_8));
        assertEquals("{\"scores\":{\"a\":1,\"m\":2,\"z\":3}}",
                sorted.toJson(new MapHolder(map)));

        // Direct CharOutput and ByteOutput map writers.
        ByteOutput bOut = JqValues.acquireByteBuffer();
        sorted.appendJsonMapBytes(map, bOut);
        assertEquals("{\"a\":1,\"m\":2,\"z\":3}",
                new String(JqValues.releaseByteBuffer(bOut), StandardCharsets.UTF_8));
        try (CharOutput cOut = CharOutput.acquire()) {
            sorted.appendJsonMap(map, cOut);
            assertEquals("{\"a\":1,\"m\":2,\"z\":3}", cOut.toString());
        }

        // @JqAnyGetter map also respects orderMapEntriesByKeys.
        AnyGetterBean bean = new AnyGetterBean();
        bean.extras.putAll(map);
        assertEquals("{\"a\":1,\"m\":2,\"z\":3}", sorted.toJson(bean));
    }

    // ---- namingStrategy ----

    public record UserName(String firstName, String lastName) {}

    @JqNaming(JqNaming.Strategy.IDENTITY)
    public record ExplicitIdentityName(String firstName) {}

    @JqNaming(JqNaming.Strategy.KEBAB_CASE)
    public interface KebabMixIn {}

    public static class MutableUser {
        public String firstName = "old";
        public MutableUser() {}
    }

    @Test
    void namingStrategyDefaultAndPrecedence() {
        JqMapper snake = JqMapper.builder()
                .namingStrategy(JqNaming.Strategy.SNAKE_CASE)
                .build();
        assertEquals(JqNaming.Strategy.SNAKE_CASE, snake.namingStrategy());
        UserName u = new UserName("Ada", "Lovelace");
        assertEquals("{\"first_name\":\"Ada\",\"last_name\":\"Lovelace\"}", snake.toJson(u));
        assertEquals("{\"first_name\":\"Ada\",\"last_name\":\"Lovelace\"}",
                new String(snake.toJsonBytes(u), StandardCharsets.UTF_8));
        assertEquals(u, snake.fromJsonStrict(
                "{\"first_name\":\"Ada\",\"last_name\":\"Lovelace\"}", UserName.class));

        // Explicit @JqNaming(IDENTITY) beats mapper default.
        assertEquals("{\"firstName\":\"Ada\"}",
                snake.toJson(new ExplicitIdentityName("Ada")));

        // Mix-in naming beats mapper default.
        JqMapper withMixIn = JqMapper.builder()
                .namingStrategy(JqNaming.Strategy.SNAKE_CASE)
                .addMixIn(UserName.class, KebabMixIn.class)
                .build();
        assertEquals("{\"first-name\":\"Ada\",\"last-name\":\"Lovelace\"}",
                withMixIn.toJson(u));

        // updateValue and BindingSchema honor mapper namingStrategy.
        MutableUser pojo = new MutableUser();
        snake.updateValue(pojo, "{\"first_name\":\"Grace\"}");
        assertEquals("Grace", pojo.firstName);
        BindingSchema schema = BindingSchema.forType(UserName.class, snake);
        assertEquals("first_name", schema.fields().get(0).wireName());
    }

    // ---- inclusion ----

    public record OptionalPair(String a, String b) {}

    @JqInclude(JqInclude.Include.ALWAYS)
    public record AlwaysIncluded(String a, String b) {}

    public record FieldAlwaysIncluded(
            @JqInclude(JqInclude.Include.ALWAYS) String a,
            String b) {}

    @JqInclude(JqInclude.Include.ALWAYS)
    public interface AlwaysMixIn {}

    @Test
    void inclusionDefaultAndPrecedence() {
        JqMapper nonNull = JqMapper.builder()
                .inclusion(JqInclude.Include.NON_NULL)
                .build();
        assertEquals(JqInclude.Include.NON_NULL, nonNull.inclusion());
        assertEquals("{\"a\":\"x\"}", nonNull.toJson(new OptionalPair("x", null)));
        assertEquals("{\"a\":\"x\"}",
                new String(nonNull.toJsonBytes(new OptionalPair("x", null)), StandardCharsets.UTF_8));
        assertEquals("{\"a\":\"x\"}", nonNull.toJqValue(new OptionalPair("x", null)).toJsonString());

        // NON_EMPTY omits empty strings too.
        JqMapper nonEmpty = JqMapper.builder()
                .inclusion(JqInclude.Include.NON_EMPTY)
                .build();
        assertEquals("{\"a\":\"x\"}", nonEmpty.toJson(new OptionalPair("x", "")));

        // Explicit class-level and field-level @JqInclude(ALWAYS) win over mapper default.
        assertEquals("{\"a\":\"x\",\"b\":null}", nonNull.toJson(new AlwaysIncluded("x", null)));
        assertEquals("{\"a\":null}", nonNull.toJson(new FieldAlwaysIncluded(null, null)));

        // Mix-in @JqInclude(ALWAYS) wins over mapper default.
        JqMapper withMixIn = JqMapper.builder()
                .inclusion(JqInclude.Include.NON_NULL)
                .addMixIn(OptionalPair.class, AlwaysMixIn.class)
                .build();
        assertEquals("{\"a\":\"x\",\"b\":null}", withMixIn.toJson(new OptionalPair("x", null)));
    }

    // ---- sortPropertiesAlphabetically ----

    public record Unsorted(String z, String a, String m) {}

    @JqOrder({"z"})
    public record ExplicitPrefixOrder(String m, String a, String z) {}

    @JqOrder(alphabetic = false)
    public record ExplicitOptOutOrder(String z, String a, String m) {}

    @Test
    void sortPropertiesAlphabeticallyAndPrecedence() {
        JqMapper sorted = JqMapper.builder()
                .sortPropertiesAlphabetically(true)
                .build();
        assertTrue(sorted.isSortPropertiesAlphabetically());
        Unsorted u = new Unsorted("1", "2", "3");
        assertEquals("{\"z\":\"1\",\"a\":\"2\",\"m\":\"3\"}", strict.toJson(u));
        assertEquals("{\"a\":\"2\",\"m\":\"3\",\"z\":\"1\"}", sorted.toJson(u));
        assertEquals("{\"a\":\"2\",\"m\":\"3\",\"z\":\"1\"}",
                new String(sorted.toJsonBytes(u), StandardCharsets.UTF_8));
        assertEquals("{\"a\":\"2\",\"m\":\"3\",\"z\":\"1\"}",
                sorted.toJqValue(u).toJsonString());

        // Explicit @JqOrder prefix keeps z first, sorts unlisted tail alphabetically.
        assertEquals("{\"z\":\"3\",\"a\":\"2\",\"m\":\"1\"}",
                sorted.toJson(new ExplicitPrefixOrder("1", "2", "3")));

        // Explicit @JqOrder(alphabetic = false) opts out of mapper-wide sorting.
        assertEquals("{\"z\":\"1\",\"a\":\"2\",\"m\":\"3\"}",
                sorted.toJson(new ExplicitOptOutOrder("1", "2", "3")));
    }

    // ---- defaultTimeZone ----

    public record FormattedInstant(
            @JqFormat(pattern = "yyyy-MM-dd HH:mm") Instant defaultZoned,
            @JqFormat(pattern = "yyyy-MM-dd HH:mm", timezone = "America/New_York") Instant nyZoned) {}

    public record EpochTargets(ZonedDateTime zdt, OffsetDateTime odt, Calendar cal) {}

    @Test
    void defaultTimeZoneFormatAndEpochBinding() {
        ZoneId oslo = ZoneId.of("Europe/Oslo");
        JqMapper osloMapper = JqMapper.builder().defaultTimeZone(oslo).build();
        assertEquals(oslo, osloMapper.defaultTimeZone());
        assertEquals(ZoneOffset.UTC, strict.defaultTimeZone());

        // 2026-06-15T10:00:00Z = 12:00 in Europe/Oslo (+02:00), 06:00 in America/New_York (-04:00).
        Instant instant = Instant.parse("2026-06-15T10:00:00Z");
        FormattedInstant value = new FormattedInstant(instant, instant);
        assertEquals("{\"defaultZoned\":\"2026-06-15 12:00\",\"nyZoned\":\"2026-06-15 06:00\"}",
                osloMapper.toJson(value));
        assertEquals(value, osloMapper.fromJson(
                "{\"defaultZoned\":\"2026-06-15 12:00\",\"nyZoned\":\"2026-06-15 06:00\"}",
                FormattedInstant.class));

        // Epoch number binding for ZonedDateTime, OffsetDateTime, Calendar applies defaultTimeZone.
        long epochSec = instant.getEpochSecond();
        EpochTargets bound = osloMapper.fromJson(
                "{\"zdt\":" + epochSec + ",\"odt\":" + epochSec + ",\"cal\":" + (epochSec * 1000L) + "}",
                EpochTargets.class);
        assertEquals(oslo, bound.zdt().getZone());
        assertEquals(instant, bound.zdt().toInstant());
        assertEquals(ZoneOffset.ofHours(2), bound.odt().getOffset());
        assertEquals(instant, bound.odt().toInstant());
        assertEquals("Europe/Oslo", bound.cal().getTimeZone().getID());
        assertEquals(epochSec * 1000L, bound.cal().getTimeInMillis());
    }

    // ---- writeDatesAsTimestamps ----

    public record TimestampBean(
            Instant wholeInstant,
            Instant nanoInstant,
            LocalDate date,
            LocalTime time,
            LocalDateTime dateTime,
            OffsetDateTime odt,
            ZonedDateTime zdt,
            Year year,
            YearMonth ym,
            MonthDay md,
            OffsetTime ot,
            @JqFormat(pattern = "dd/MM/yyyy") LocalDate formatted) {}

    @Test
    void writeDatesAsTimestampsAndRoundTrip() {
        JqMapper ts = JqMapper.builder().writeDatesAsTimestamps(true).build();
        assertTrue(ts.isWriteDatesAsTimestamps());

        TimestampBean bean = new TimestampBean(
                Instant.ofEpochSecond(1700000000L),
                Instant.ofEpochSecond(1700000000L, 125_000_000),
                LocalDate.of(2026, 10, 14),
                LocalTime.of(12, 34, 56),
                LocalDateTime.of(2026, 10, 14, 12, 34, 56),
                OffsetDateTime.of(2026, 10, 14, 12, 0, 0, 0, ZoneOffset.UTC),
                ZonedDateTime.of(2026, 10, 14, 12, 0, 0, 0, ZoneOffset.UTC),
                Year.of(2026),
                YearMonth.of(2026, 10),
                MonthDay.of(10, 14),
                OffsetTime.of(12, 34, 56, 0, ZoneOffset.ofHours(2)),
                LocalDate.of(2026, 10, 14));

        String json = ts.toJson(bean);
        String bytesJson = new String(ts.toJsonBytes(bean), StandardCharsets.UTF_8);
        String treeJson = ts.toJqValue(bean).toJsonString();
        assertEquals(treeJson, json);
        assertEquals(treeJson, bytesJson);

        assertTrue(json.contains("\"wholeInstant\":1700000000"), json);
        assertTrue(json.contains("\"nanoInstant\":1700000000.125"), json);
        assertTrue(json.contains("\"date\":[2026,10,14]"), json);
        assertTrue(json.contains("\"time\":[12,34,56]"), json);
        assertTrue(json.contains("\"dateTime\":[2026,10,14,12,34,56]"), json);
        assertTrue(json.contains("\"year\":2026"), json);
        assertTrue(json.contains("\"ym\":[2026,10]"), json);
        assertTrue(json.contains("\"md\":[10,14]"), json);
        assertTrue(json.contains("\"ot\":[12,34,56,\"+02:00\"]"), json);
        // Explicit @JqFormat keeps priority over writeDatesAsTimestamps.
        assertTrue(json.contains("\"formatted\":\"14/10/2026\""), json);

        // Full round-trip back through fromJson.
        assertEquals(bean, ts.fromJson(json, TimestampBean.class));

        // java.sql.Date / java.sql.Time emit epoch millis under writeDatesAsTimestamps.
        java.sql.Date sqlDate = new java.sql.Date(1700000000000L);
        java.sql.Time sqlTime = new java.sql.Time(45_296_000L);
        assertEquals("1700000000000", ts.toJson(sqlDate));
        assertEquals("45296000", ts.toJson(sqlTime));
    }

    // ---- failOnEmptyBeans ----

    public static class EmptyPojo {
        public EmptyPojo() {}
    }

    public static class AllIgnoredPojo {
        @JqIgnore
        public String hidden = "secret";
        public AllIgnoredPojo() {}
    }

    @Test
    void failOnEmptyBeans() {
        JqMapper failEmpty = JqMapper.builder().failOnEmptyBeans(true).build();
        assertTrue(failEmpty.isFailOnEmptyBeans());

        // Default mapper serializes empty beans as {}.
        assertEquals("{}", strict.toJson(new EmptyPojo()));
        assertEquals("{}", strict.toJson(new AllIgnoredPojo()));

        // failOnEmptyBeans rejects across toJson, toJsonBytes, and toJqValue.
        assertThrows(JqMapperException.class, () -> failEmpty.toJson(new EmptyPojo()));
        assertThrows(JqMapperException.class, () -> failEmpty.toJsonBytes(new EmptyPojo()));
        assertThrows(JqMapperException.class, () -> failEmpty.toJqValue(new EmptyPojo()));
        assertThrows(JqMapperException.class, () -> failEmpty.toJson(new AllIgnoredPojo()));

        // @JqAnyGetter beans and empty containers (Map/List) are not empty beans.
        assertEquals("{}", failEmpty.toJson(new AnyGetterBean()));
        assertEquals("{}", failEmpty.toJson(Map.of()));
        assertEquals("[]", failEmpty.toJson(List.of()));
    }

    @Test
    void registeredGeneratedMappingBypassedWhenDefaultsActive() {
        GeneratedMapping<UserName> sentinel = new GeneratedMapping<>() {
            @Override
            public UserName fromJqValue(io.hyperfoil.tools.jjq.value.JqValue input, JqMapper m) {
                throw new AssertionError("GeneratedMapping should have been bypassed");
            }

            @Override
            public io.hyperfoil.tools.jjq.value.JqValue toJqValue(UserName instance, JqMapper m) {
                throw new AssertionError("GeneratedMapping should have been bypassed");
            }

            @Override
            public Class<UserName> type() {
                return UserName.class;
            }
        };
        UserName u = new UserName("Ada", null);
        assertEquals("{\"first_name\":\"Ada\",\"last_name\":null}",
                JqMapper.builder().register(sentinel)
                        .namingStrategy(JqNaming.Strategy.SNAKE_CASE).build().toJson(u));
        assertEquals("{\"firstName\":\"Ada\"}",
                JqMapper.builder().register(sentinel)
                        .inclusion(JqInclude.Include.NON_NULL).build().toJson(u));
        assertEquals("{\"firstName\":\"Ada\",\"lastName\":null}",
                JqMapper.builder().register(sentinel)
                        .sortPropertiesAlphabetically(true).build().toJson(u));
        assertEquals("{\"firstName\":\"Ada\",\"lastName\":null}",
                JqMapper.builder().register(sentinel)
                        .defaultTimeZone(ZoneId.of("Europe/Oslo")).build().toJson(u));
        assertEquals("{\"firstName\":\"Ada\",\"lastName\":null}",
                JqMapper.builder().register(sentinel)
                        .writeDatesAsTimestamps(true).build().toJson(u));
        assertEquals("{\"firstName\":\"Ada\",\"lastName\":null}",
                JqMapper.builder().register(sentinel)
                        .failOnEmptyBeans(true).build().toJson(u));
    }

    @Test
    void optionalMissingSlices() {
        JqMapper mapper = JqMapper.builder().build();
        byte[] padded = "xxnull".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(java.util.Optional.empty(),
                mapper.fromJsonStrict(padded, 2, 4, java.util.Optional.class));
        assertEquals(java.util.Optional.empty(),
                mapper.fromJsonStrict(padded, 2, 4, (java.lang.reflect.Type)
                        java.util.Optional.class));
        assertEquals(java.util.Optional.empty(),
                mapper.fromJsonStrict(new byte[0], 0, 0, java.util.Optional.class));
        assertEquals(java.util.Optional.empty(),
                mapper.fromJsonStrict(new byte[0], 0, 0, (java.lang.reflect.Type)
                        java.util.Optional.class));
    }

}
