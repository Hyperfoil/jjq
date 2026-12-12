package io.hyperfoil.tools.jjq.mapper.jackson;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import java.time.ZoneId;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import io.hyperfoil.tools.jjq.mapper.JqInclude;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqNaming;

/**
 * Precedence between Jackson bridge annotations and mapper-wide defaults
 * (issue #294): explicit bridge annotations beat mapper defaults, while
 * unannotated types/attributes inherit the mapper defaults.
 */
class JacksonMapperDefaultsTest {

    @tools.jackson.databind.annotation.JsonNaming(
            tools.jackson.databind.PropertyNamingStrategies.KebabCaseStrategy.class)
    public record KebabAnnotated(String firstName) {}

    public record PlainUser(String firstName, String lastName) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record AlwaysAnnotated(String a, String b) {}

    @JsonPropertyOrder({"z"})
    public record ExplicitFirst(String m, String a, String z) {}

    @JsonPropertyOrder(alphabetic = false)
    public record ExplicitUnsorted(String z, String a, String m) {}

    public record JacksonFormatted(
            @JsonFormat(pattern = "yyyy-MM-dd HH:mm") Instant defaultZone,
            @JsonFormat(pattern = "yyyy-MM-dd HH:mm", timezone = "UTC") Instant utcExplicit) {}

    @Test
    void bridgeNamingAndInclusionBeatMapperDefaults() {
        JqMapper mapper = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .namingStrategy(JqNaming.Strategy.SNAKE_CASE)
                .inclusion(JqInclude.Include.NON_NULL)
                .build();

        assertEquals("{\"first_name\":\"Ada\"}",
                mapper.toJson(new PlainUser("Ada", null)));
        assertEquals("{\"first-name\":\"Ada\"}",
                mapper.toJson(new KebabAnnotated("Ada")));
        assertEquals("{\"a\":\"x\",\"b\":null}",
                mapper.toJson(new AlwaysAnnotated("x", null)));
    }

    @Test
    void bridgeOrderInteractsWithMapperAlphabeticSort() {
        JqMapper mapper = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .sortPropertiesAlphabetically(true)
                .build();

        assertEquals("{\"z\":\"3\",\"a\":\"2\",\"m\":\"1\"}",
                mapper.toJson(new ExplicitFirst("1", "2", "3")));
        assertEquals("{\"z\":\"1\",\"a\":\"2\",\"m\":\"3\"}",
                mapper.toJson(new ExplicitUnsorted("1", "2", "3")));
    }

    @Test
    void bridgeFormatInheritsDefaultTimeZoneUnlessOverridden() {
        JqMapper mapper = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .defaultTimeZone(ZoneId.of("Europe/Oslo"))
                .build();
        Instant instant = Instant.parse("2026-06-15T10:00:00Z");
        assertEquals("{\"defaultZone\":\"2026-06-15 12:00\",\"utcExplicit\":\"2026-06-15 10:00\"}",
                mapper.toJson(new JacksonFormatted(instant, instant)));
    }
}
