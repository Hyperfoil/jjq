package io.hyperfoil.tools.jjq.mapper;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * End-to-end mapper round-trip and override tests for {@link UUID} and
 * {@code java.time.*} direct byte serialization/deserialization (issue #353).
 */
class TemporalUuidMapperRoundTripTest {

    public record EventRecord(
            UUID id,
            Instant createdAt,
            LocalDate day,
            LocalTime time,
            LocalDateTime localDateTime,
            OffsetDateTime offsetDateTime,
            ZonedDateTime zonedDateTime,
            Duration duration
    ) {}

    @Test
    void reflectionDtoCollectionsAndTopLevelRoundTrip() {
        JqMapper mapper = JqMapper.create();
        EventRecord sample = new EventRecord(
                UUID.fromString("550e8400-e29b-41d4-a716-446655440000"),
                Instant.parse("2026-12-28T14:30:05.123456Z"),
                LocalDate.of(2026, 12, 28),
                LocalTime.of(14, 30),
                LocalDateTime.of(2026, 12, 28, 14, 30, 5, 100_000_000),
                OffsetDateTime.of(2026, 12, 28, 14, 30, 0, 0, ZoneOffset.ofHoursMinutes(2, 0)),
                ZonedDateTime.of(2026, 12, 28, 14, 30, 5, 1, ZoneId.of("Europe/Oslo")),
                Duration.ofSeconds(-61, 500_000_000)
        );

        byte[] bytes = mapper.toJsonBytes(sample);
        String json = new String(bytes, StandardCharsets.UTF_8);
        assertEquals(mapper.toJson(sample), json);
        assertEquals(sample, mapper.fromJson(bytes, EventRecord.class));

        // Null fields
        EventRecord nulls = new EventRecord(null, null, null, null, null, null, null, null);
        byte[] nullBytes = mapper.toJsonBytes(nulls);
        assertEquals(mapper.toJson(nulls), new String(nullBytes, StandardCharsets.UTF_8));
        assertEquals(nulls, mapper.fromJson(nullBytes, EventRecord.class));

        // Collections and top-level scalars via JqMapper byte fast paths
        List<UUID> uuids = List.of(sample.id(), new UUID(0L, 0L));
        assertEquals(mapper.toJson(uuids), new String(mapper.toJsonBytes(uuids), StandardCharsets.UTF_8));

        List<Instant> instants = List.of(sample.createdAt(), Instant.EPOCH);
        assertEquals(mapper.toJson(instants), new String(mapper.toJsonBytes(instants), StandardCharsets.UTF_8));

        Map<String, Duration> durs = Map.of("a", sample.duration(), "b", Duration.ZERO);
        assertEquals(mapper.toJson(durs), new String(mapper.toJsonBytes(durs), StandardCharsets.UTF_8));

        assertEquals("\"" + sample.id() + "\"", new String(mapper.toJsonBytes(sample.id()), StandardCharsets.UTF_8));
        assertEquals("\"" + sample.createdAt() + "\"", new String(mapper.toJsonBytes(sample.createdAt()), StandardCharsets.UTF_8));
        assertEquals("\"" + sample.zonedDateTime() + "\"", new String(mapper.toJsonBytes(sample.zonedDateTime()), StandardCharsets.UTF_8));
        assertEquals("\"" + sample.duration() + "\"", new String(mapper.toJsonBytes(sample.duration()), StandardCharsets.UTF_8));
    }

    @Test
    void writeDatesAsTimestampsAndCustomConvertersStillTakePrecedence() {
        JqMapper tsMapper = JqMapper.builder().writeDatesAsTimestamps(true).build();
        Instant inst = Instant.ofEpochSecond(1_700_000_000L, 500_000_000);
        LocalDate ld = LocalDate.of(2026, 12, 28);
        assertEquals(tsMapper.toJson(inst), new String(tsMapper.toJsonBytes(inst), StandardCharsets.UTF_8));
        assertEquals(tsMapper.toJson(ld), new String(tsMapper.toJsonBytes(ld), StandardCharsets.UTF_8));
        assertEquals(tsMapper.toJson(List.of(inst)), new String(tsMapper.toJsonBytes(List.of(inst)), StandardCharsets.UTF_8));

        // Registered converter overrides byte fast path
        JqMapper customUuid = JqMapper.builder()
                .registerConverter(UUID.class, new ValueConverter<>() {
                    @Override
                    public UUID fromJqValue(JqValue value) {
                        return UUID.fromString(((JqString) value).stringValue().substring(5));
                    }

                    @Override
                    public JqValue toJqValue(UUID value) {
                        return JqString.of("uuid:" + value);
                    }
                })
                .build();
        UUID id = UUID.fromString("550e8400-e29b-41d4-a716-446655440000");
        assertEquals("\"uuid:550e8400-e29b-41d4-a716-446655440000\"",
                new String(customUuid.toJsonBytes(id), StandardCharsets.UTF_8));
        assertEquals("[\"uuid:550e8400-e29b-41d4-a716-446655440000\"]",
                new String(customUuid.toJsonBytes(List.of(id)), StandardCharsets.UTF_8));
    }
}
