package io.hyperfoil.tools.jjq.mapper.jackson;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.annotation.JsonValue;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Jackson 3 parity tests for {@link JacksonAnnotationBridge}.
 *
 * <p>Jackson 3 (tools.jackson.*) reads the same {@code com.fasterxml.jackson.annotation.*}
 * classes the bridge does (Jackson 3 kept the 2.x annotations artifact), so these
 * tests drive one set of annotated records through BOTH a real Jackson 3
 * {@code JsonMapper} and the jjq bridge, asserting the two generations agree on
 * wire names, aliases, inclusion, ordering, any-setter forwarding, creators,
 * enum wire values, and formats.</p>
 */
class Jackson3ParityTest {

    private final JqMapper mapper = JqMapper.builder()
            .bridge(new JacksonAnnotationBridge())
            .build();

    private final JsonMapper jackson3 = JsonMapper.builder().build();

    // ---- Fixtures: one record per bridged annotation family ----

    @JsonPropertyOrder({"user_name", "score"})
    record RenamedAliased(
            @JsonProperty("user_name") @JsonAlias({"login", "handle"}) String name,
            @JsonIgnore String internal,
            int score) {}

    record FormattedDto(
            String id,
            @JsonFormat(shape = JsonFormat.Shape.STRING) long stampedAt) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record InclusionDto(String data, String error) {}

    static class AnySetterDto {
        public String name;
        private final Map<String, Object> extras = new LinkedHashMap<>();

        public AnySetterDto() {}

        @JsonAnySetter
        public void setExtra(String key, Object value) {
            extras.put(key, value);
        }

        @JsonAnyGetter
        public Map<String, Object> getExtras() {
            return extras;
        }
    }

    static class DisabledAnyDto {
        public String name = "n";
        transient final Map<String, Object> captured = new LinkedHashMap<>();

        public DisabledAnyDto() {}

        @JsonAnySetter(enabled = false)
        public void put(String key, Object value) {
            captured.put(key, value);
        }

        @JsonAnyGetter(enabled = false)
        public Map<String, Object> extras() {
            return Map.of("k", "v");
        }
    }

    static class DisabledBeanGetterAnyDto {
        public String name = "n";
        private final Map<String, Object> extras = new LinkedHashMap<>(Map.of("k", "v"));

        public DisabledBeanGetterAnyDto() {}

        @JsonAnyGetter(enabled = false)
        public Map<String, Object> getExtras() {
            return extras;
        }
    }

    @JsonIgnoreProperties("secret")
    static class IgnoredUndeclaredAnyDto {
        public String name;
        transient final Map<String, Object> extras = new LinkedHashMap<>();

        public IgnoredUndeclaredAnyDto() {}

        @JsonAnySetter
        public void put(String k, Object v) {
            extras.put(k, v);
        }
    }

    @JsonIgnoreProperties(value = "secret", allowSetters = true)
    static class IgnoredAllowSettersAnyDto {
        public String name;
        transient final Map<String, Object> extras = new LinkedHashMap<>();

        public IgnoredAllowSettersAnyDto() {}

        @JsonAnySetter
        public void put(String k, Object v) {
            extras.put(k, v);
        }
    }

    static class ValueEnumDto {
        public Kind kind;

        enum Kind {
            FIRST("one"), SECOND("two");

            private final String wire;

            Kind(String wire) {
                this.wire = wire;
            }

            @JsonValue
            public String wire() {
                return wire;
            }

            @JsonCreator
            public static Kind fromWire(String wire) {
                for (Kind k : values()) {
                    if (k.wire.equals(wire)) return k;
                }
                throw new IllegalArgumentException("unknown kind: " + wire);
            }
        }
    }

    @JsonIgnoreProperties({"ignoredA", "ignoredB"})
    record SecureDto(String name, String ignoredA, String ignoredB, int age) {}

    static class CreatorDto {
        public String name;
        public int score;

        public CreatorDto() {}

        @JsonCreator
        CreatorDto(@JsonProperty("user_name") String name,
                   @JsonProperty("points") int score) {
            this.name = name;
            this.score = score;
        }
    }

    // ---- Parity ----

    @Test
    void wireNamesAliasesAndOrderMatchJackson3() {
        String json = "{\"user_name\":\"alice\",\"score\":95}";
        RenamedAliased viaJjq = mapper.fromJqValue(JqValues.parse(json), RenamedAliased.class);
        RenamedAliased viaJackson3 = jackson3.readValue(json, RenamedAliased.class);
        assertEquals(viaJackson3.name(), viaJjq.name());
        assertEquals(viaJackson3.score(), viaJjq.score());

        // Alias binding agrees on both generations (primary renamed + aliases)
        String aliased = "{\"login\":\"bob\",\"score\":1}";
        assertEquals(jackson3.readValue(aliased, RenamedAliased.class).name(),
                mapper.fromJqValue(JqValues.parse(aliased), RenamedAliased.class).name());
        String aliased2 = "{\"handle\":\"carol\",\"score\":2}";
        assertEquals(jackson3.readValue(aliased2, RenamedAliased.class).name(),
                mapper.fromJqValue(JqValues.parse(aliased2), RenamedAliased.class).name());

        // Serialization: same renamed key, same @JsonPropertyOrder, ignored field absent
        String jjqOut = mapper.toJson(new RenamedAliased("alice", "secret", 95));
        String jacksonOut = jackson3.writeValueAsString(new RenamedAliased("alice", "secret", 95));
        assertEquals(jacksonOut, jjqOut);
        assertFalse(jjqOut.contains("\"internal\""));
        assertTrue(jjqOut.indexOf("\"user_name\"") < jjqOut.indexOf("\"score\""));
    }

    @Test
    void inclusionNonNullRoundTripsThroughJackson3() {
        String viaJjq = mapper.toJson(new InclusionDto("hello", null));
        String viaJackson3 = jackson3.writeValueAsString(new InclusionDto("hello", null));
        assertEquals(viaJackson3, viaJjq);
        assertTrue(viaJjq.contains("\"data\""));
        assertFalse(viaJjq.contains("\"error\""));
    }

    @Test
    void anySetterAndGettersForwardIdentically() {
        String json = "{\"name\":\"n\",\"k1\":\"v1\",\"k2\":\"v2\"}";
        AnySetterDto viaJjq = mapper.fromJqValue(JqValues.parse(json), AnySetterDto.class);
        AnySetterDto viaJackson3 = jackson3.readValue(json, AnySetterDto.class);
        assertEquals(viaJackson3.name, viaJjq.name);
        assertEquals(viaJackson3.getExtras(), viaJjq.getExtras());

        // any-getter emission agrees
        assertEquals(jackson3.writeValueAsString(viaJackson3), mapper.toJson(viaJjq));
    }

    @Test
    void disabledAnySetterAndGetterMatchJackson3() {
        // Issue #257: enabled = false suppresses both any-getter and any-setter
        DisabledAnyDto dto = new DisabledAnyDto();
        String viaJackson3 = jackson3.writeValueAsString(dto);
        String viaJjq = mapper.toJson(dto);
        assertEquals("{\"name\":\"n\"}", viaJackson3);
        assertEquals(viaJackson3, viaJjq);

        String json = "{\"name\":\"n\",\"k\":\"v\"}";
        DisabledAnyDto readJjq = mapper.fromJqValue(JqValues.parse(json), DisabledAnyDto.class);
        DisabledAnyDto readJackson3 = jackson3.readValue(json, DisabledAnyDto.class);
        assertEquals(readJackson3.name, readJjq.name);
        assertTrue(readJackson3.captured.isEmpty());
        assertTrue(readJjq.captured.isEmpty());

        // Disabled @JsonAnyGetter on a bean getter emits it as a regular property
        // (Jackson 3 sorts properties alphabetically while jjq uses declaration order,
        // so compare the parsed JSON structures).
        DisabledBeanGetterAnyDto beanDto = new DisabledBeanGetterAnyDto();
        String beanJackson3 = jackson3.writeValueAsString(beanDto);
        String beanJjq = mapper.toJson(beanDto);
        assertEquals(JqValues.parse(beanJackson3), JqValues.parse(beanJjq));
        assertTrue(beanJjq.contains("\"extras\":{\"k\":\"v\"}"), beanJjq);
    }

    @Test
    void ignoredUndeclaredPropertyWithAnySetterMatchesJackson3() {
        // Issue #258: undeclared @JsonIgnoreProperties name must not reach @JsonAnySetter
        String json = "{\"name\":\"n\",\"secret\":1,\"k\":\"v\"}";
        IgnoredUndeclaredAnyDto viaJjq = mapper.fromJqValue(JqValues.parse(json), IgnoredUndeclaredAnyDto.class);
        IgnoredUndeclaredAnyDto viaJackson3 = jackson3.readValue(json, IgnoredUndeclaredAnyDto.class);
        assertEquals(viaJackson3.name, viaJjq.name);
        assertEquals(Map.of("k", "v"), viaJackson3.extras);
        assertEquals(viaJackson3.extras, viaJjq.extras);

        // allowSetters = true allows deserializing the listed name via @JsonAnySetter
        IgnoredAllowSettersAnyDto allowJjq = mapper.fromJqValue(JqValues.parse(json), IgnoredAllowSettersAnyDto.class);
        IgnoredAllowSettersAnyDto allowJackson3 = jackson3.readValue(json, IgnoredAllowSettersAnyDto.class);
        assertEquals(allowJackson3.extras.keySet(), allowJjq.extras.keySet());
        assertEquals("v", allowJjq.extras.get("k"));
        assertTrue(allowJjq.extras.containsKey("secret"));
    }

    @Test
    void jsonValueEnumWireNamesMatch() {
        String json = "{\"kind\":\"two\"}";
        ValueEnumDto viaJjq = mapper.fromJqValue(JqValues.parse(json), ValueEnumDto.class);
        ValueEnumDto viaJackson3 = jackson3.readValue(json, ValueEnumDto.class);
        assertEquals(viaJackson3.kind, viaJjq.kind);

        ValueEnumDto dto = new ValueEnumDto();
        dto.kind = ValueEnumDto.Kind.FIRST;
        assertEquals(jackson3.writeValueAsString(dto), mapper.toJson(dto));
    }

    @Test
    void ignorePropertiesListedFieldsMatch() {
        String json = "{\"name\":\"alice\",\"ignoredA\":\"x\",\"ignoredB\":\"y\",\"age\":30}";
        SecureDto viaJjq = mapper.fromJqValue(JqValues.parse(json), SecureDto.class);
        SecureDto viaJackson3 = jackson3.readValue(json, SecureDto.class);
        assertEquals(viaJackson3.name(), viaJjq.name());
        assertNull(viaJjq.ignoredA());
        assertNull(viaJjq.ignoredB());
        assertEquals(viaJackson3.age(), viaJjq.age());
    }

    @Test
    void creatorParameterRenamesMatch() {
        String json = "{\"user_name\":\"ann\",\"points\":7}";
        CreatorDto viaJjq = mapper.fromJqValue(JqValues.parse(json), CreatorDto.class);
        CreatorDto viaJackson3 = jackson3.readValue(json, CreatorDto.class);
        assertEquals(viaJackson3.name, viaJjq.name);
        assertEquals(viaJackson3.score, viaJjq.score);
    }

    @Test
    void jsonFormatStringShapeNumberAgreesOnBothSides() {
        // @JsonFormat(shape = STRING) numeric field: both generations emit a
        // quoted number, and the bridge reads either representation back.
        FormattedDto dto = new FormattedDto("u", 42L);
        String viaJackson3 = jackson3.writeValueAsString(dto);
        String viaJjq = mapper.toJson(dto);
        assertEquals(viaJackson3, viaJjq);
        assertTrue(viaJjq.contains("\"stampedAt\":\"42\""), viaJjq);

        FormattedDto back = mapper.fromJqValue(JqValues.parse(viaJackson3), FormattedDto.class);
        assertEquals(42L, back.stampedAt());
        assertEquals(dto.id(), back.id());
    }

    record TypedAnyItem(String name, int count) {}

    static class TypedAnySetterDto {
        public String id;
        public final Map<String, TypedAnyItem> extras = new LinkedHashMap<>();

        public TypedAnySetterDto() {}

        @JsonAnySetter
        public void put(String key, TypedAnyItem value) { extras.put(key, value); }

        @JsonAnyGetter
        public Map<String, TypedAnyItem> extras() { return extras; }
    }

    @Test
    void typedAnySetterMatchesJackson3() {
        // Issue #266: typed @JsonAnySetter void put(String, Item) matches Jackson 3
        String json = "{\"id\":\"root\",\"first\":{\"name\":\"a\",\"count\":1},\"empty\":null}";
        TypedAnySetterDto viaJjq = mapper.fromJqValue(JqValues.parse(json), TypedAnySetterDto.class);
        TypedAnySetterDto viaJackson3 = jackson3.readValue(json, TypedAnySetterDto.class);
        assertEquals(viaJackson3.id, viaJjq.id);
        assertEquals(viaJackson3.extras, viaJjq.extras);
        assertEquals(JqValues.parse(jackson3.writeValueAsString(viaJackson3)),
                JqValues.parse(mapper.toJson(viaJjq)));
    }
}
