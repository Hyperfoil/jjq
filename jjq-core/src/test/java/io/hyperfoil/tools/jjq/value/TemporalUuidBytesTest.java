package io.hyperfoil.tools.jjq.value;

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
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Parity, round-trip, edge-case, {@code maxStringLength}, and {@code ByteOutput.forExactSize}
 * tests for byte-direct {@link UUID} and {@code java.time.*} parsing & serialization (issue #353).
 */
class TemporalUuidBytesTest {

    // ------------------------------------------------------------------
    //  Civil calendar epochDay parity
    // ------------------------------------------------------------------

    @Test
    void epochDayMatchesLocalDateAcrossCenturiesAndLeapRules() {
        int[] years = {0, 1, 4, 100, 400, 1600, 1700, 1800, 1900, 1969, 1970, 1999, 2000, 2024, 2025, 2100, 2400, 9999};
        for (int y : years) {
            boolean leap = ((y & 3) == 0 && (y % 100 != 0 || y % 400 == 0));
            int[][] md = {{1, 1}, {1, 31}, {2, 28}, {2, leap ? 29 : 28}, {3, 1}, {6, 15}, {12, 31}};
            for (int[] pair : md) {
                long expected = LocalDate.of(y, pair[0], pair[1]).toEpochDay();
                assertEquals(expected, TemporalUuidBytes.epochDay(y, pair[0], pair[1]),
                        "epochDay mismatch for " + y + "-" + pair[0] + "-" + pair[1]);
            }
        }
    }

    // ------------------------------------------------------------------
    //  UUID
    // ------------------------------------------------------------------

    @Test
    void uuidWriteAndReadRoundTrip() {
        UUID[] edgeCases = {
                new UUID(0L, 0L),
                new UUID(-1L, -1L),
                new UUID(0x0123456789ABCDEFL, 0xFEDCBA9876543210L),
                UUID.fromString("550e8400-e29b-41d4-a716-446655440000"),
                UUID.fromString("00000000-0000-4000-8000-000000000001")
        };
        for (UUID u : edgeCases) {
            assertWriteMatchesToString(u, ByteOutput::writeUuid);
            assertEquals(u, readCursor("\"" + u + "\"", JqValues.JqCursor::readUuid));
            assertEquals(u, readCursor("\"" + u.toString().toUpperCase() + "\"", JqValues.JqCursor::readUuid));
        }

        Random rnd = new Random(35301);
        for (int i = 0; i < 1000; i++) {
            UUID u = new UUID(rnd.nextLong(), rnd.nextLong());
            assertWriteMatchesToString(u, ByteOutput::writeUuid);
            assertEquals(u, readCursor("\"" + u + "\"", JqValues.JqCursor::readUuid));
        }

        // Null writes JSON null
        ByteOutput out = new ByteOutput(16);
        out.writeUuid(null);
        assertEquals("null", new String(out.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test
    void uuidNonCanonicalAndMalformedReturnNullWithoutAdvancingCursor() {
        String[] fallbacks = {
                "\"  550e8400-e29b-41d4-a716-446655440000  \"",
                "\"1-1-1-1-1\"",
                "\"550e8400xe29b-41d4-a716-446655440000\"",
                "\"550e8400-e29b-41d4-a716-44665544000g\"",
                "\"550e8400-e29b-41d4-a716-44665544000G\"",
                "\"550e8400-e29b-41d4-a716-44665544000/\"",
                "\"550e8400-e29b-41d4-a716-44665544000:\"",
                "\"550e8400-e29b-41d4-a716-44665544000@\"",
                "\"550e8400-e29b-41d4-a716-44665544000`\"",
                "\"550e8400-e29b-41d4-a716-44665544000é\"",
                "\"\\u003550e8400-e29b-41d4-a716-446655440000\"",
                "\"short\"",
                "\"\""
        };
        for (String json : fallbacks) {
            assertFallbackPreservesCursor(json, JqValues.JqCursor::readUuid);
        }

        // maxStringLength enforcement
        String valid = "\"550e8400-e29b-41d4-a716-446655440000\"";
        JqValues.JqCursor tight = JqValues.strictCursor(utf8(valid), ParseOptions.defaults().withMaxStringLength(35));
        assertTrue(tight.beginDocument());
        assertNull(tight.readUuid());

        JqValues.JqCursor exact = JqValues.strictCursor(utf8(valid), ParseOptions.defaults().withMaxStringLength(36));
        assertTrue(exact.beginDocument());
        assertEquals(UUID.fromString("550e8400-e29b-41d4-a716-446655440000"), exact.readUuid());
    }

    // ------------------------------------------------------------------
    //  Instant
    // ------------------------------------------------------------------

    @Test
    void instantWriteAndReadEdgeCases() {
        Instant[] values = {
                Instant.EPOCH,
                Instant.MIN,
                Instant.MAX,
                Instant.ofEpochSecond(-1L, 999_999_999),
                Instant.ofEpochSecond(-1L, 0),
                Instant.ofEpochSecond(-86_400L, 123_000_000),
                Instant.parse("0000-01-01T00:00:00Z"),
                Instant.parse("-0001-12-31T23:59:59.123456Z"),
                Instant.parse("-10000-01-01T00:00:00.000000001Z"),
                Instant.parse("+10000-01-01T00:00:00Z"),
                Instant.parse("1900-02-28T23:59:59Z"),
                Instant.parse("2000-02-29T12:34:56.000001Z"),
                Instant.parse("2026-12-28T14:00:00Z"),
                Instant.parse("2026-12-28T14:00:00.100Z"),
                Instant.parse("2026-12-28T14:00:00.123400Z"),
                Instant.parse("2026-12-28T14:00:00.123456789Z"),
                Instant.parse("9999-12-31T23:59:59.999999999Z")
        };
        for (Instant inst : values) {
            assertWriteMatchesToString(inst, ByteOutput::writeInstant);
        }

        // Canonical 4-digit year inputs (Z, z, t, offsets, 1..9 digit nanos)
        String[] canonicalReads = {
                "1970-01-01T00:00:00Z",
                "1969-12-31T23:59:59.999999999Z",
                "0000-01-01T00:00:00Z",
                "2000-02-29T12:34:56z",
                "2026-12-03t18:30:00Z",
                "2026-12-03T18:30:00.1Z",
                "2026-12-03T18:30:00.12Z",
                "2026-12-03T18:30:00.123Z",
                "2026-12-03T18:30:00.1234Z",
                "2026-12-03T18:30:00.12345Z",
                "2026-12-03T18:30:00.123456Z",
                "2026-12-03T18:30:00.1234567Z",
                "2026-12-03T18:30:00.12345678Z",
                "2026-12-03T18:30:00.123456789Z",
                "2026-12-03T18:30:00+02:00",
                "2026-12-03T18:30:00.5-05:30",
                "2026-12-03T18:30:00+18:00",
                "2026-12-03T18:30:00-18:00",
                "2026-12-03T18:30:00+01:02:03",
                "2026-12-03T18:30:00-00:00",
                "9999-12-31T23:59:59.999999999Z"
        };
        for (String text : canonicalReads) {
            Instant expected = Instant.parse(text);
            Instant actual = readCursor("\"" + text + "\"", JqValues.JqCursor::readInstant);
            assertEquals(expected, actual, "readInstant mismatch for " + text);
        }

        // Random sweep across 1970..9999 and pre-1970
        Random rnd = new Random(35302);
        for (int i = 0; i < 1000; i++) {
            long sec = (i < 700)
                    ? rnd.nextLong(0L, 253_402_300_800L)
                    : rnd.nextLong(-62_167_219_200L, 400_000_000_000L);
            int nano = switch (i % 5) {
                case 0 -> 0;
                case 1 -> rnd.nextInt(1000) * 1_000_000;
                case 2 -> rnd.nextInt(1_000_000) * 1_000;
                default -> rnd.nextInt(1_000_000_000);
            };
            Instant inst = Instant.ofEpochSecond(sec, nano);
            assertWriteMatchesToString(inst, ByteOutput::writeInstant);
            if (sec >= -62_167_219_200L && sec < 253_402_300_800L) {
                assertEquals(inst, readCursor("\"" + inst + "\"", JqValues.JqCursor::readInstant));
            }
        }

        // Invalid / non-canonical -> null without advancing
        String[] fallbacks = {
                "\"2026-12-03T18:30Z\"",               // missing seconds (Instant.parse rejects)
                "\"2025-02-29T00:00:00Z\"",             // non-leap Feb 29
                "\"1900-02-29T00:00:00Z\"",             // century non-leap Feb 29
                "\"2026-04-31T00:00:00Z\"",             // April 31
                "\"2026-12-03T24:00:00Z\"",             // hour 24
                "\"2026-12-03T18:30:00.Z\"",            // empty nanos
                "\"2026-12-03T18:30:00.1234567890Z\"",  // 10-digit nanos
                "\"2026-12-03T18:30:00+18:01\"",        // offset out of range
                "\"2026-12-03T18:30:00+0200\"",         // missing colon in offset
                "\"+10000-01-01T00:00:00Z\"",           // 5-digit year -> JDK fallback
                "\"-0001-01-01T00:00:00Z\"",            // negative year -> JDK fallback
                "\" 2026-12-03T18:30:00Z \""            // whitespace padded
        };
        for (String json : fallbacks) {
            assertFallbackPreservesCursor(json, JqValues.JqCursor::readInstant);
        }

        ByteOutput out = new ByteOutput(16);
        out.writeInstant(null);
        assertEquals("null", new String(out.toByteArray(), StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------
    //  LocalDate, LocalTime, LocalDateTime
    // ------------------------------------------------------------------

    @Test
    void localDateWriteAndReadEdgeCases() {
        LocalDate[] values = {
                LocalDate.MIN,
                LocalDate.MAX,
                LocalDate.of(-10_000, 1, 1),
                LocalDate.of(-1, 12, 31),
                LocalDate.of(0, 1, 1),
                LocalDate.of(1900, 2, 28),
                LocalDate.of(2000, 2, 29),
                LocalDate.of(2024, 2, 29),
                LocalDate.of(2026, 12, 28),
                LocalDate.of(9999, 12, 31),
                LocalDate.of(10_000, 1, 1)
        };
        for (LocalDate ld : values) {
            assertWriteMatchesToString(ld, ByteOutput::writeLocalDate);
            if (ld.getYear() >= 0 && ld.getYear() <= 9999) {
                assertEquals(ld, readCursor("\"" + ld + "\"", JqValues.JqCursor::readLocalDate));
            } else {
                assertFallbackPreservesCursor("\"" + ld + "\"", JqValues.JqCursor::readLocalDate);
            }
        }
        assertFallbackPreservesCursor("\"2025-02-29\"", JqValues.JqCursor::readLocalDate);
        assertFallbackPreservesCursor("\"1900-02-29\"", JqValues.JqCursor::readLocalDate);
        assertFallbackPreservesCursor("\"2026-13-01\"", JqValues.JqCursor::readLocalDate);
        assertFallbackPreservesCursor("\" 2026-12-28 \"", JqValues.JqCursor::readLocalDate);

        ByteOutput out = new ByteOutput(16);
        out.writeLocalDate(null);
        assertEquals("null", new String(out.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test
    void localTimeWriteAndReadEdgeCases() {
        LocalTime[] values = {
                LocalTime.MIN,
                LocalTime.MAX,
                LocalTime.NOON,
                LocalTime.of(0, 5),
                LocalTime.of(12, 30, 0, 0),
                LocalTime.of(12, 30, 5, 0),
                LocalTime.of(12, 30, 0, 100_000_000),
                LocalTime.of(12, 30, 0, 123_400_000),
                LocalTime.of(12, 30, 0, 1),
                LocalTime.of(23, 59, 59, 999_999_999)
        };
        for (LocalTime lt : values) {
            assertWriteMatchesToString(lt, ByteOutput::writeLocalTime);
            assertEquals(lt, readCursor("\"" + lt + "\"", JqValues.JqCursor::readLocalTime));
        }
        // Variable 1..9 digit nanos and explicit :00
        String[] extra = {"12:30:00", "12:30:00.5", "12:30:00.05", "12:30:00.1234", "12:30:00.12345678"};
        for (String s : extra) {
            assertEquals(LocalTime.parse(s), readCursor("\"" + s + "\"", JqValues.JqCursor::readLocalTime));
        }
        assertFallbackPreservesCursor("\"24:00\"", JqValues.JqCursor::readLocalTime);
        assertFallbackPreservesCursor("\"12:60:00\"", JqValues.JqCursor::readLocalTime);
        assertFallbackPreservesCursor("\"12:30:00.1234567890\"", JqValues.JqCursor::readLocalTime);

        ByteOutput out = new ByteOutput(16);
        out.writeLocalTime(null);
        assertEquals("null", new String(out.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test
    void localDateTimeWriteAndReadEdgeCases() {
        LocalDateTime[] values = {
                LocalDateTime.MIN,
                LocalDateTime.MAX,
                LocalDateTime.of(-10_000, 1, 1, 0, 0),
                LocalDateTime.of(-1, 2, 28, 12, 30),
                LocalDateTime.of(2026, 12, 28, 14, 0),
                LocalDateTime.of(2026, 12, 28, 14, 0, 5),
                LocalDateTime.of(2026, 12, 28, 14, 0, 0, 250_000_000),
                LocalDateTime.of(2026, 12, 28, 14, 0, 5, 123_456_000),
                LocalDateTime.of(2026, 12, 28, 14, 0, 5, 123_456_789),
                LocalDateTime.of(10_000, 1, 1, 23, 59, 59, 1)
        };
        for (LocalDateTime ldt : values) {
            assertWriteMatchesToString(ldt, ByteOutput::writeLocalDateTime);
            if (ldt.getYear() >= 0 && ldt.getYear() <= 9999) {
                assertEquals(ldt, readCursor("\"" + ldt + "\"", JqValues.JqCursor::readLocalDateTime));
            }
        }
        assertEquals(LocalDateTime.parse("2026-12-28t14:00"),
                readCursor("\"2026-12-28t14:00\"", JqValues.JqCursor::readLocalDateTime));
        assertFallbackPreservesCursor("\"2025-02-29T12:00:00\"", JqValues.JqCursor::readLocalDateTime);

        ByteOutput out = new ByteOutput(16);
        out.writeLocalDateTime(null);
        assertEquals("null", new String(out.toByteArray(), StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------
    //  OffsetDateTime & ZonedDateTime
    // ------------------------------------------------------------------

    @Test
    void offsetDateTimeWriteAndReadEdgeCases() {
        OffsetDateTime[] values = {
                OffsetDateTime.of(2026, 12, 28, 14, 0, 0, 0, ZoneOffset.UTC),
                OffsetDateTime.of(2026, 12, 28, 14, 0, 5, 123_000_000, ZoneOffset.ofHours(2)),
                OffsetDateTime.of(2026, 12, 28, 14, 0, 5, 123_456_000, ZoneOffset.ofHoursMinutes(-5, -30)),
                OffsetDateTime.of(2026, 12, 28, 14, 0, 5, 123_456_789, ZoneOffset.ofHoursMinutes(5, 45)),
                OffsetDateTime.of(2026, 12, 28, 14, 0, 0, 0, ZoneOffset.MAX),
                OffsetDateTime.of(2026, 12, 28, 14, 0, 0, 0, ZoneOffset.MIN),
                OffsetDateTime.of(2026, 12, 28, 14, 0, 5, 0, ZoneOffset.ofHoursMinutesSeconds(1, 2, 3)),
                OffsetDateTime.of(2026, 12, 28, 14, 0, 5, 0, ZoneOffset.ofTotalSeconds(-1)),
                OffsetDateTime.of(-5, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC),
                OffsetDateTime.of(12_345, 6, 7, 8, 9, 10, 11, ZoneOffset.ofHours(-3))
        };
        for (OffsetDateTime odt : values) {
            assertWriteMatchesToString(odt, ByteOutput::writeOffsetDateTime);
            if (odt.getYear() >= 0 && odt.getYear() <= 9999) {
                assertEquals(odt, readCursor("\"" + odt + "\"", JqValues.JqCursor::readOffsetDateTime));
            }
        }

        // -00:00 and lowercase z/t
        assertEquals(OffsetDateTime.parse("2026-12-28t14:00:00-00:00"),
                readCursor("\"2026-12-28t14:00:00-00:00\"", JqValues.JqCursor::readOffsetDateTime));
        assertEquals(OffsetDateTime.parse("2026-12-28T14:00z"),
                readCursor("\"2026-12-28T14:00z\"", JqValues.JqCursor::readOffsetDateTime));

        // Invalid offsets must NOT be accepted on fast path
        assertFallbackPreservesCursor("\"2026-12-28T14:00:00+0200\"", JqValues.JqCursor::readOffsetDateTime);
        assertFallbackPreservesCursor("\"2026-12-28T14:00:00+18:00:01\"", JqValues.JqCursor::readOffsetDateTime);
        assertFallbackPreservesCursor("\"2026-12-28T14:00:00-18:01\"", JqValues.JqCursor::readOffsetDateTime);

        ByteOutput out = new ByteOutput(16);
        out.writeOffsetDateTime(null);
        assertEquals("null", new String(out.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test
    void zonedDateTimeWriteAndReadEdgeCases() {
        ZonedDateTime[] values = {
                ZonedDateTime.of(2026, 12, 28, 14, 0, 0, 0, ZoneOffset.UTC),
                ZonedDateTime.of(2026, 12, 28, 14, 0, 5, 123_000_000, ZoneOffset.ofHours(2)),
                ZonedDateTime.of(2026, 12, 28, 14, 0, 5, 123_456_789, ZoneId.of("UTC")),
                ZonedDateTime.of(2026, 12, 28, 14, 0, 0, 0, ZoneId.of("Europe/Oslo")),
                ZonedDateTime.of(2026, 7, 15, 14, 30, 5, 500_000_000, ZoneId.of("America/New_York")),
                ZonedDateTime.of(2026, 12, 28, 23, 59, 59, 1, ZoneId.of("Asia/Tokyo")),
                ZonedDateTime.of(2026, 1, 15, 10, 15, 0, 0, ZoneId.of("Pacific/Chatham")),
                ZonedDateTime.of(-100, 3, 15, 12, 0, 0, 0, ZoneId.of("Europe/Oslo")),
                ZonedDateTime.of(10_001, 1, 1, 0, 0, 0, 0, ZoneId.of("UTC"))
        };
        for (ZonedDateTime zdt : values) {
            assertWriteMatchesToString(zdt, ByteOutput::writeZonedDateTime);
            if (zdt.getYear() >= 0 && zdt.getYear() <= 9999) {
                // Read twice to exercise both ZoneId cache miss and cache hit
                assertEquals(zdt, readCursor("\"" + zdt + "\"", JqValues.JqCursor::readZonedDateTime));
                assertEquals(zdt, readCursor("\"" + zdt + "\"", JqValues.JqCursor::readZonedDateTime));
            }
        }

        // DST overlap (both offsets), mismatched offset, [Z], [+01:00]
        String[] tricky = {
                "2026-10-25T02:30:00+02:00[Europe/Oslo]",
                "2026-10-25T02:30:00+01:00[Europe/Oslo]",
                "2026-12-28T14:00:00+02:00[Europe/Oslo]",
                "2026-12-28T14:00:00Z[Z]",
                "2026-12-28T14:00:00+02:00[+01:00]",
                "2026-12-28T14:00:00+02:00[UTC]"
        };
        for (String text : tricky) {
            assertEquals(ZonedDateTime.parse(text),
                    readCursor("\"" + text + "\"", JqValues.JqCursor::readZonedDateTime),
                    "ZonedDateTime mismatch for " + text);
        }

        assertFallbackPreservesCursor("\"2026-12-28T14:00:00Z[Mars/Olympus]\"", JqValues.JqCursor::readZonedDateTime);
        assertFallbackPreservesCursor("\"2026-12-28T14:00:00Z[]\"", JqValues.JqCursor::readZonedDateTime);
        assertFallbackPreservesCursor("\"2026-12-28T14:00:00Z[Europe/Oslo\"", JqValues.JqCursor::readZonedDateTime);

        ByteOutput out = new ByteOutput(16);
        out.writeZonedDateTime(null);
        assertEquals("null", new String(out.toByteArray(), StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------
    //  Duration
    // ------------------------------------------------------------------

    @Test
    void durationWriteAndReadEdgeCases() {
        Duration[] values = {
                Duration.ZERO,
                Duration.ofSeconds(1),
                Duration.ofSeconds(-1),
                Duration.ofSeconds(60),
                Duration.ofSeconds(-60),
                Duration.ofSeconds(3600),
                Duration.ofSeconds(-3600),
                Duration.ofSeconds(3661),
                Duration.ofSeconds(-3661),
                Duration.ofMillis(100),
                Duration.ofMillis(500),
                Duration.ofMillis(-500),
                Duration.ofNanos(1),
                Duration.ofNanos(-1),
                Duration.ofNanos(10),
                Duration.ofNanos(123_456_789),
                Duration.ofSeconds(-61, 500_000_000),
                Duration.ofSeconds(-1, 999_999_999),
                Duration.ofSeconds(123_456_789L, 400_000),
                Duration.ofSeconds(-123_456_789L, 400_000),
                Duration.ofSeconds(Long.MIN_VALUE, 0),
                Duration.ofSeconds(Long.MIN_VALUE, 1),
                Duration.ofSeconds(Long.MAX_VALUE, 999_999_999)
        };
        for (Duration dur : values) {
            assertWriteMatchesToString(dur, ByteOutput::writeDuration);
            assertEquals(dur, readCursor("\"" + dur + "\"", JqValues.JqCursor::readDuration),
                    "readDuration round-trip failed for " + dur);
        }

        // Additional valid ISO-8601 Duration forms
        String[] extra = {
                "P0D", "P1D", "P-2D", "-P1DT2H3M4.56789S", "+P1DT+2H+3M+4.5S",
                "pt1h30m", "PT0,5S", "PT-0.5S", "-PT-0.5S", "PT1H-0.5S", "-PT1H-0.5S",
                "PT0.000000001S", "PT123456789S"
        };
        for (String text : extra) {
            assertEquals(Duration.parse(text),
                    readCursor("\"" + text + "\"", JqValues.JqCursor::readDuration),
                    "readDuration mismatch for " + text);
        }

        // Invalid / overflowing forms -> null without advancing cursor
        String[] fallbacks = {
                "\"P\"", "\"PT\"", "\"-PT\"", "\"P1DT\"", "\"PT.5S\"",
                "\"PT1M2H\"", "\"PT1H2H\"", "\"P1D2D\"", "\"PT1D\"", "\"P1H\"",
                "\"P1DT0.5H\"", "\"PT0.1234567890S\"",
                "\"P999999999999999999D\"",
                "\"-PT-2562047788015215H-30M-8S\"",
                "\" PT1S \""
        };
        for (String json : fallbacks) {
            assertFallbackPreservesCursor(json, JqValues.JqCursor::readDuration);
        }

        ByteOutput out = new ByteOutput(16);
        out.writeDuration(null);
        assertEquals("null", new String(out.toByteArray(), StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------
    //  maxStringLength across all temporal readers
    // ------------------------------------------------------------------

    @Test
    void temporalReadersRespectMaxStringLength() {
        String[] samples = {
                "\"2026-12-28\"",
                "\"14:30:05.123\"",
                "\"2026-12-28T14:30:05.123\"",
                "\"2026-12-28T14:30:05.123Z\"",
                "\"2026-12-28T14:30:05+02:00\"",
                "\"2026-12-28T14:30:05+01:00[Europe/Oslo]\"",
                "\"PT1H30M5.5S\""
        };
        @SuppressWarnings("unchecked")
        java.util.function.Function<JqValues.JqCursor, Object>[] readers = new java.util.function.Function[]{
                (java.util.function.Function<JqValues.JqCursor, Object>) JqValues.JqCursor::readLocalDate,
                (java.util.function.Function<JqValues.JqCursor, Object>) JqValues.JqCursor::readLocalTime,
                (java.util.function.Function<JqValues.JqCursor, Object>) JqValues.JqCursor::readLocalDateTime,
                (java.util.function.Function<JqValues.JqCursor, Object>) JqValues.JqCursor::readInstant,
                (java.util.function.Function<JqValues.JqCursor, Object>) JqValues.JqCursor::readOffsetDateTime,
                (java.util.function.Function<JqValues.JqCursor, Object>) JqValues.JqCursor::readZonedDateTime,
                (java.util.function.Function<JqValues.JqCursor, Object>) JqValues.JqCursor::readDuration
        };
        for (int i = 0; i < samples.length; i++) {
            String json = samples[i];
            int contentLen = json.length() - 2;
            JqValues.JqCursor tooTight = JqValues.strictCursor(
                    utf8(json), ParseOptions.defaults().withMaxStringLength(contentLen - 1));
            assertTrue(tooTight.beginDocument());
            assertNull(readers[i].apply(tooTight), "expected null when maxStringLength < len for " + json);

            JqValues.JqCursor exact = JqValues.strictCursor(
                    utf8(json), ParseOptions.defaults().withMaxStringLength(contentLen));
            assertTrue(exact.beginDocument());
            assertNotNull(readers[i].apply(exact), "expected match when maxStringLength == len for " + json);
        }
    }

    // ------------------------------------------------------------------
    //  Helpers
    // ------------------------------------------------------------------

    @FunctionalInterface
    private interface WriterFn<T> {
        void write(ByteOutput out, T value);
    }

    private static <T> void assertWriteMatchesToString(T value, WriterFn<T> writer) {
        byte[] expected = ("\"" + value.toString() + "\"").getBytes(StandardCharsets.UTF_8);

        // Plain ByteOutput
        ByteOutput plain = new ByteOutput(64);
        writer.write(plain, value);
        assertArrayEquals(expected, plain.toByteArray(), "plain mismatch for " + value);

        // Exact-fit ByteOutput.forExactSize must NOT trigger overflowHead
        ByteOutput exact = ByteOutput.forExactSize(expected.length);
        writer.write(exact, value);
        assertArrayEquals(expected, exact.toByteArray(), "forExactSize exact mismatch for " + value);
        assertNull(exact.overflowHead, "exact-fit forExactSize overflowed for " + value);

        // Undersized ByteOutput.forExactSize (1 byte and expected.length - 1) must still produce identical bytes
        for (int cap : new int[]{1, Math.max(1, expected.length - 1)}) {
            ByteOutput parked = ByteOutput.forExactSize(cap);
            parked.writeByte('[');
            writer.write(parked, value);
            parked.writeByte(']');
            byte[] wrappedExpected = ("[\"" + value.toString() + "\"]").getBytes(StandardCharsets.UTF_8);
            assertArrayEquals(wrappedExpected, parked.toByteArray(), "parked cap=" + cap + " mismatch for " + value);
        }
    }

    private static <T> T readCursor(String json, java.util.function.Function<JqValues.JqCursor, T> fn) {
        JqValues.JqCursor cursor = JqValues.strictCursor(utf8(json));
        assertTrue(cursor.beginDocument());
        return fn.apply(cursor);
    }

    private static void assertFallbackPreservesCursor(String json,
                                                      java.util.function.Function<JqValues.JqCursor, ?> fn) {
        JqValues.JqCursor cursor = JqValues.strictCursor(utf8(json));
        assertTrue(cursor.beginDocument());
        assertNull(fn.apply(cursor), "expected null fallback for " + json);
        // Cursor must still sit on the opening quote so readString() succeeds identically
        assertNotNull(cursor.readString(), "cursor position mutated on fallback for " + json);
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
