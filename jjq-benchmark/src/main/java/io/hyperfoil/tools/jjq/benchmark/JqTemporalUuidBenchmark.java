package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Benchmarks zero-allocation byte-direct {@link UUID} and {@code java.time.*}
 * parsing and serialization (issue #353) against the previous
 * {@code toString()+writeJsonString} and {@code readString()+parse} paths, plus
 * an end-to-end {@code @JqMapped} DTO combining {@code UUID}, {@code Instant},
 * {@code OffsetDateTime}, {@code LocalDate}, {@code ZonedDateTime}, and
 * {@code Duration}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Benchmark)
public class JqTemporalUuidBenchmark {

    private static final int BATCH = 256;

    @JqMapped
    public record EventDto(
            UUID id,
            Instant createdAt,
            OffsetDateTime updatedAt,
            LocalDate businessDate,
            ZonedDateTime scheduledAt,
            Duration ttl
    ) {}

    private UUID[] uuids;
    private Instant[] instants;
    private LocalDate[] localDates;
    private OffsetDateTime[] offsetDateTimes;
    private ZonedDateTime[] zonedDateTimes;
    private Duration[] durations;

    private byte[][] uuidJson;
    private byte[][] instantJson;
    private byte[][] localDateJson;
    private byte[][] offsetDateTimeJson;
    private byte[][] zonedDateTimeJson;
    private byte[][] durationJson;

    private EventDto[] dtos;
    private byte[][] dtoJson;

    private ByteOutput out;
    private JqMapper directMapper;
    private JqMapper treeMapper;
    private int idx;

    @Setup
    public void setup() {
        Random rnd = new Random(35300);
        uuids = new UUID[BATCH];
        instants = new Instant[BATCH];
        localDates = new LocalDate[BATCH];
        offsetDateTimes = new OffsetDateTime[BATCH];
        zonedDateTimes = new ZonedDateTime[BATCH];
        durations = new Duration[BATCH];

        uuidJson = new byte[BATCH][];
        instantJson = new byte[BATCH][];
        localDateJson = new byte[BATCH][];
        offsetDateTimeJson = new byte[BATCH][];
        zonedDateTimeJson = new byte[BATCH][];
        durationJson = new byte[BATCH][];

        dtos = new EventDto[BATCH];
        dtoJson = new byte[BATCH][];

        ZoneOffset[] offsets = {
                ZoneOffset.UTC,
                ZoneOffset.ofHours(2),
                ZoneOffset.ofHoursMinutes(-5, -30),
                ZoneOffset.ofHours(9)
        };
        ZoneId[] zones = {
                ZoneId.of("UTC"),
                ZoneId.of("Europe/Oslo"),
                ZoneId.of("America/New_York"),
                ZoneId.of("Asia/Tokyo")
        };

        directMapper = JqMapper.create();
        treeMapper = JqMapper.builder().generatedMappingsEnabled(false).build();
        out = new ByteOutput(16384);

        for (int i = 0; i < BATCH; i++) {
            UUID id = new UUID(rnd.nextLong(), rnd.nextLong());
            long epochSec = 1_700_000_000L + rnd.nextInt(100_000_000);
            int nanos = switch (i & 3) {
                case 0 -> 0;
                case 1 -> rnd.nextInt(1000) * 1_000_000;
                case 2 -> rnd.nextInt(1_000_000) * 1_000;
                default -> rnd.nextInt(1_000_000_000);
            };
            Instant inst = Instant.ofEpochSecond(epochSec, nanos);
            ZoneOffset off = offsets[i & 3];
            OffsetDateTime odt = OffsetDateTime.ofInstant(inst, off);
            LocalDate ld = odt.toLocalDate();
            ZonedDateTime zdt = ZonedDateTime.ofInstant(inst, zones[i & 3]);
            Duration dur = Duration.ofSeconds(rnd.nextInt(86_400) - 10_000,
                    (i & 1) == 0 ? 0 : rnd.nextInt(1000) * 1_000_000);

            uuids[i] = id;
            instants[i] = inst;
            localDates[i] = ld;
            offsetDateTimes[i] = odt;
            zonedDateTimes[i] = zdt;
            durations[i] = dur;

            uuidJson[i] = quoted(id.toString());
            instantJson[i] = quoted(inst.toString());
            localDateJson[i] = quoted(ld.toString());
            offsetDateTimeJson[i] = quoted(odt.toString());
            zonedDateTimeJson[i] = quoted(zdt.toString());
            durationJson[i] = quoted(dur.toString());

            dtos[i] = new EventDto(id, inst, odt, ld, zdt, dur);
            dtoJson[i] = directMapper.toJsonBytes(dtos[i]);
        }
    }

    private static byte[] quoted(String s) {
        return ("\"" + s + "\"").getBytes(StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------
    //  Writers: direct (#353) vs previous toString()+writeJsonString
    // ------------------------------------------------------------------

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public int writeUuid_direct() {
        out.reset();
        for (int i = 0; i < BATCH; i++) out.writeUuid(uuids[i]);
        return out.size();
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public int writeUuid_baseline() {
        out.reset();
        for (int i = 0; i < BATCH; i++) out.writeJsonString(uuids[i].toString());
        return out.size();
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public int writeInstant_direct() {
        out.reset();
        for (int i = 0; i < BATCH; i++) out.writeInstant(instants[i]);
        return out.size();
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public int writeInstant_baseline() {
        out.reset();
        for (int i = 0; i < BATCH; i++) out.writeJsonString(instants[i].toString());
        return out.size();
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public int writeLocalDate_direct() {
        out.reset();
        for (int i = 0; i < BATCH; i++) out.writeLocalDate(localDates[i]);
        return out.size();
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public int writeLocalDate_baseline() {
        out.reset();
        for (int i = 0; i < BATCH; i++) out.writeJsonString(localDates[i].toString());
        return out.size();
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public int writeOffsetDateTime_direct() {
        out.reset();
        for (int i = 0; i < BATCH; i++) out.writeOffsetDateTime(offsetDateTimes[i]);
        return out.size();
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public int writeOffsetDateTime_baseline() {
        out.reset();
        for (int i = 0; i < BATCH; i++) out.writeJsonString(offsetDateTimes[i].toString());
        return out.size();
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public int writeZonedDateTime_direct() {
        out.reset();
        for (int i = 0; i < BATCH; i++) out.writeZonedDateTime(zonedDateTimes[i]);
        return out.size();
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public int writeZonedDateTime_baseline() {
        out.reset();
        for (int i = 0; i < BATCH; i++) out.writeJsonString(zonedDateTimes[i].toString());
        return out.size();
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public int writeDuration_direct() {
        out.reset();
        for (int i = 0; i < BATCH; i++) out.writeDuration(durations[i]);
        return out.size();
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public int writeDuration_baseline() {
        out.reset();
        for (int i = 0; i < BATCH; i++) out.writeJsonString(durations[i].toString());
        return out.size();
    }

    // ------------------------------------------------------------------
    //  Readers: direct cursor (#353) vs previous readString()+parse
    // ------------------------------------------------------------------

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public long readUuid_direct() {
        long acc = 0;
        for (int i = 0; i < BATCH; i++) {
            JqValues.JqCursor c = JqValues.strictCursor(uuidJson[i]);
            c.beginDocument();
            acc ^= c.readUuid().getLeastSignificantBits();
        }
        return acc;
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public long readUuid_baseline() {
        long acc = 0;
        for (int i = 0; i < BATCH; i++) {
            JqValues.JqCursor c = JqValues.strictCursor(uuidJson[i]);
            c.beginDocument();
            acc ^= UUID.fromString(c.readString().trim()).getLeastSignificantBits();
        }
        return acc;
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public long readInstant_direct() {
        long acc = 0;
        for (int i = 0; i < BATCH; i++) {
            JqValues.JqCursor c = JqValues.strictCursor(instantJson[i]);
            c.beginDocument();
            acc += c.readInstant().getEpochSecond();
        }
        return acc;
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public long readInstant_baseline() {
        long acc = 0;
        for (int i = 0; i < BATCH; i++) {
            JqValues.JqCursor c = JqValues.strictCursor(instantJson[i]);
            c.beginDocument();
            acc += Instant.parse(c.readString().trim()).getEpochSecond();
        }
        return acc;
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public long readOffsetDateTime_direct() {
        long acc = 0;
        for (int i = 0; i < BATCH; i++) {
            JqValues.JqCursor c = JqValues.strictCursor(offsetDateTimeJson[i]);
            c.beginDocument();
            acc += c.readOffsetDateTime().toEpochSecond();
        }
        return acc;
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public long readOffsetDateTime_baseline() {
        long acc = 0;
        for (int i = 0; i < BATCH; i++) {
            JqValues.JqCursor c = JqValues.strictCursor(offsetDateTimeJson[i]);
            c.beginDocument();
            acc += OffsetDateTime.parse(c.readString().trim()).toEpochSecond();
        }
        return acc;
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public long readZonedDateTime_direct() {
        long acc = 0;
        for (int i = 0; i < BATCH; i++) {
            JqValues.JqCursor c = JqValues.strictCursor(zonedDateTimeJson[i]);
            c.beginDocument();
            acc += c.readZonedDateTime().toEpochSecond();
        }
        return acc;
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public long readZonedDateTime_baseline() {
        long acc = 0;
        for (int i = 0; i < BATCH; i++) {
            JqValues.JqCursor c = JqValues.strictCursor(zonedDateTimeJson[i]);
            c.beginDocument();
            acc += ZonedDateTime.parse(c.readString().trim()).toEpochSecond();
        }
        return acc;
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public long readDuration_direct() {
        long acc = 0;
        for (int i = 0; i < BATCH; i++) {
            JqValues.JqCursor c = JqValues.strictCursor(durationJson[i]);
            c.beginDocument();
            acc += c.readDuration().getSeconds();
        }
        return acc;
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public long readDuration_baseline() {
        long acc = 0;
        for (int i = 0; i < BATCH; i++) {
            JqValues.JqCursor c = JqValues.strictCursor(durationJson[i]);
            c.beginDocument();
            acc += Duration.parse(c.readString().trim()).getSeconds();
        }
        return acc;
    }

    // ------------------------------------------------------------------
    //  End-to-end EventDto (@JqMapped)
    // ------------------------------------------------------------------

    @Benchmark
    public int dto_serialize_directBytes() {
        int i = idx;
        idx = (i + 1) & (BATCH - 1);
        out.reset();
        directMapper.appendJsonBytes(dtos[i], out);
        return out.size();
    }

    @Benchmark
    public String dto_serialize_toJsonString() {
        int i = idx;
        idx = (i + 1) & (BATCH - 1);
        return directMapper.toJson(dtos[i]);
    }

    @Benchmark
    public EventDto dto_deserialize_direct() {
        int i = idx;
        idx = (i + 1) & (BATCH - 1);
        return directMapper.fromJsonStrict(dtoJson[i], EventDto.class);
    }

    @Benchmark
    public EventDto dto_deserialize_tree() {
        int i = idx;
        idx = (i + 1) & (BATCH - 1);
        return treeMapper.fromJqValue(JqValues.parseStrict(dtoJson[i]), EventDto.class);
    }
}
