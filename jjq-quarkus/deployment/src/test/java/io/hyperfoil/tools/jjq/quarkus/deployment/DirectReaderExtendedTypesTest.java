package io.hyperfoil.tools.jjq.quarkus.deployment;

import io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException;
import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Route-asserting tests for Quarkus Gizmo2 {@link DirectReader} generation
 * covering #227 types: {@code UUID}, {@code BigDecimal}, {@code BigInteger},
 * {@code java.time.*}, {@code short}/{@code byte}/{@code char}, primitive
 * arrays, and {@code Map<String, V>} (including nested mapped values and
 * {@code Optional} wrappers).
 */
class DirectReaderExtendedTypesTest {

    @JqMapped
    record Tag(String k, int weight) {}

    @JqMapped
    record RichRecord(
            UUID id,
            BigDecimal amount,
            BigInteger seq,
            Instant createdAt,
            LocalDate day,
            LocalTime clock,
            LocalDateTime localTs,
            OffsetDateTime offsetTs,
            ZonedDateTime zonedTs,
            Duration ttl,
            short code,
            byte level,
            char flag,
            int[] buckets,
            long[] offsets,
            double[] samples,
            float[] ratios,
            boolean[] mask,
            short[] shorts,
            Map<String, String> labels,
            Map<String, Tag> tags,
            Optional<BigDecimal> discount,
            Optional<Map<String, Integer>> counts,
            Optional<int[]> optBuckets,
            byte[] payload,
            ByteBuffer buffer
    ) {}

    private final JqMapper oracle = JqMapper.create();

    @Test
    void gizmoDirectReaderDecodesAllExtendedTypesDirectly() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(RichRecord.class, oracle);
        String json = """
                {
                  "id": "550e8400-e29b-41d4-a716-446655440000",
                  "amount": 12345.67,
                  "seq": 9007199254740993,
                  "createdAt": "2026-12-03T18:30:00Z",
                  "day": "2026-12-03",
                  "clock": "18:30:15",
                  "localTs": "2026-12-03T18:30:15",
                  "offsetTs": "2026-12-03T18:30:15+02:00",
                  "zonedTs": "2026-12-03T18:30:15+01:00[Europe/Oslo]",
                  "ttl": "PT5M30S",
                  "code": 32000,
                  "level": -5,
                  "flag": "Z",
                  "buckets": [1, 2, null, 4],
                  "offsets": [100, 200],
                  "samples": [0.5, 1.25],
                  "ratios": [1.5, 2.5],
                  "mask": [true, false, null],
                  "shorts": [10, -20],
                  "labels": {"env": "prod", "empty": null},
                  "tags": {"t1": {"k": "cpu", "weight": 7}, "t2": null},
                  "discount": 100,
                  "counts": {"x": 3, "y": 4},
                  "optBuckets": [9, 8],
                  "payload": "SGVsbG8gd29ybGQ=",
                  "buffer": "AQIDBA=="
                }
                """;
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);

        // Must complete directly without throwing DirectReadFallbackException
        RichRecord direct = (RichRecord) reader.read(bytes, oracle);
        RichRecord tree = oracle.fromJqValue(JqValues.parseStrict(bytes), RichRecord.class);

        assertEquals(tree.id(), direct.id());
        assertEquals(tree.amount(), direct.amount());
        assertEquals(tree.seq(), direct.seq());
        assertEquals(tree.createdAt(), direct.createdAt());
        assertEquals(tree.day(), direct.day());
        assertEquals(tree.clock(), direct.clock());
        assertEquals(tree.localTs(), direct.localTs());
        assertEquals(tree.offsetTs(), direct.offsetTs());
        assertEquals(tree.zonedTs(), direct.zonedTs());
        assertEquals(tree.ttl(), direct.ttl());
        assertEquals(tree.code(), direct.code());
        assertEquals(tree.level(), direct.level());
        assertEquals(tree.flag(), direct.flag());
        assertArrayEquals(tree.buckets(), direct.buckets());
        assertArrayEquals(tree.offsets(), direct.offsets());
        assertArrayEquals(tree.samples(), direct.samples());
        assertArrayEquals(tree.ratios(), direct.ratios());
        assertArrayEquals(tree.mask(), direct.mask());
        assertArrayEquals(tree.shorts(), direct.shorts());
        assertEquals(tree.labels(), direct.labels());
        assertEquals(List.copyOf(tree.labels().keySet()), List.copyOf(direct.labels().keySet()));
        assertEquals(tree.tags(), direct.tags());
        assertEquals(tree.discount(), direct.discount());
        assertEquals(tree.counts(), direct.counts());
        assertTrue(direct.optBuckets().isPresent());
        assertArrayEquals(tree.optBuckets().orElseThrow(), direct.optBuckets().orElseThrow());
        assertArrayEquals(tree.payload(), direct.payload());
        assertEquals(tree.buffer(), direct.buffer());
    }

    @Test
    void gizmoDirectReaderFallsBackOnNonCanonicalAndDuplicateMapKeys() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(RichRecord.class, oracle);

        // Duplicate keys in Map (non-null and null-first) MUST fall back
        assertThrows(DirectReadFallbackException.class, () ->
                reader.read("{\"labels\":{\"a\":\"1\",\"a\":\"2\"}}".getBytes(StandardCharsets.UTF_8), oracle));
        assertThrows(DirectReadFallbackException.class, () ->
                reader.read("{\"labels\":{\"a\":null,\"a\":\"2\"}}".getBytes(StandardCharsets.UTF_8), oracle));
        // Null-second and null-null duplicates too (issue #278: the
        // size-delta check must catch every shape single-put)
        assertThrows(DirectReadFallbackException.class, () ->
                reader.read("{\"labels\":{\"a\":\"2\",\"a\":null}}".getBytes(StandardCharsets.UTF_8), oracle));
        assertThrows(DirectReadFallbackException.class, () ->
                reader.read("{\"labels\":{\"a\":null,\"a\":null}}".getBytes(StandardCharsets.UTF_8), oracle));
        // Integer-valued maps (Optional<Map<String, Integer>>) take the same
        // single-put path
        assertThrows(DirectReadFallbackException.class, () ->
                reader.read("{\"counts\":{\"x\":3,\"x\":4}}".getBytes(StandardCharsets.UTF_8), oracle));
        // Record-valued maps keep the pre-decode guard: the duplicate's
        // constructor must never run (pinned below with CountingTag)
        assertThrows(DirectReadFallbackException.class, () ->
                reader.read(("{\"tags\":{\"t\":{\"k\":\"cpu\",\"weight\":7},"
                        + "\"t\":{\"k\":\"io\",\"weight\":1}}}").getBytes(StandardCharsets.UTF_8), oracle));

        // Non-canonical coercions (quoted BigDecimal, short overflow, invalid UUID, multi-char char,
        // invalid leap-day) MUST fall back
        for (String doc : List.of(
                "{\"amount\":\"12.340\"}",
                "{\"code\":40000}",
                "{\"level\":200}",
                "{\"flag\":\"ab\"}",
                "{\"id\":\"not-a-uuid\"}",
                "{\"day\":\"not-a-date\"}",
                "{\"day\":\"2025-02-29\"}",
                "{\"createdAt\":\"2025-02-29T00:00:00Z\"}",
                "{\"createdAt\":1733250600.25}",
                "{\"buckets\":[\"1\"]}",
                "{\"payload\":[65,66,67]}",
                "{\"payload\":\"SGVs\\nbG8=\"}",
                "{\"buffer\":\"!!!!\"}"
        )) {
            assertThrows(DirectReadFallbackException.class,
                    () -> reader.read(doc.getBytes(StandardCharsets.UTF_8), oracle),
                    "expected fallback for " + doc);
        }

        // Valid leap day + 1..9 fractional nano digits + whitespace-padded ISO strings +
        // 19-36 digit IEEE decimal128 BigDecimal & BigInteger (issue #356) complete directly
        RichRecord dec128 = (RichRecord) reader.read(
                ("{\"amount\":1234567890123456789012345678.123456,"
                        + "\"seq\":123456789012345678901234567890}").getBytes(StandardCharsets.UTF_8),
                oracle);
        assertEquals(new BigDecimal("1234567890123456789012345678.123456"), dec128.amount());
        assertEquals(new BigInteger("123456789012345678901234567890"), dec128.seq());
        String isoEdges = """
                {
                  "day": "2024-02-29",
                  "clock": "09:05:01.25",
                  "localTs": "2024-02-29T23:59:59.123456789",
                  "createdAt": "2024-02-29T23:59:59.5Z"
                }
                """;
        byte[] isoBytes = isoEdges.getBytes(StandardCharsets.UTF_8);
        RichRecord isoDirect = (RichRecord) reader.read(isoBytes, oracle);
        RichRecord isoTree = oracle.fromJqValue(JqValues.parseStrict(isoBytes), RichRecord.class);
        assertEquals(isoTree.day(), isoDirect.day());
        assertEquals(isoTree.clock(), isoDirect.clock());
        assertEquals(isoTree.localTs(), isoDirect.localTs());
        assertEquals(isoTree.createdAt(), isoDirect.createdAt());

        // Empty map + empty primitive arrays + explicit nulls complete directly
        byte[] empties = ("{\"labels\":{},\"tags\":{},\"buckets\":[],\"offsets\":[],"
                + "\"discount\":null,\"counts\":null,\"optBuckets\":null}")
                .getBytes(StandardCharsets.UTF_8);
        RichRecord r = (RichRecord) reader.read(empties, oracle);
        assertEquals(Map.of(), r.labels());
        assertEquals(Map.of(), r.tags());
        assertEquals(0, r.buckets().length);
        assertEquals(0, r.offsets().length);
        assertEquals(Optional.empty(), r.discount());
        assertEquals(Optional.empty(), r.counts());
        assertEquals(Optional.empty(), r.optBuckets());
    }

    /**
     * Pins the pre-decode guard for record-valued maps (issue #278): the
     * duplicate key's value must never reach the nested constructor —
     * the size-delta check fires only after the put, too late to keep a
     * duplicate from constructing.
     */
    @JqMapped
    record CountingTag(String k, int weight) {
        static int constructed;

        CountingTag {
            constructed++;
        }
    }

    @JqMapped
    record WithCountingTags(Map<String, CountingTag> tags) {}

    @Test
    void recordValuedMapDuplicatesNeverConstructTheSecondValue() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(WithCountingTags.class, oracle);
        CountingTag.constructed = 0;
        assertThrows(DirectReadFallbackException.class, () -> reader.read(
                "{\"tags\":{\"a\":{\"k\":\"x\",\"weight\":1},\"a\":{\"k\":\"y\",\"weight\":2}}}"
                        .getBytes(StandardCharsets.UTF_8), oracle));
        assertEquals(1, CountingTag.constructed,
                "the duplicate key's constructor must not run (pre-decode containsKey guard)");
        // Canonical distinct keys construct once each.
        CountingTag.constructed = 0;
        WithCountingTags bound = (WithCountingTags) reader.read(
                "{\"tags\":{\"a\":{\"k\":\"x\",\"weight\":1},\"b\":{\"k\":\"y\",\"weight\":2}}}"
                        .getBytes(StandardCharsets.UTF_8), oracle);
        assertEquals(2, CountingTag.constructed);
        assertEquals(new CountingTag("x", 1), bound.tags().get("a"));
    }
}
