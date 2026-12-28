package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * Benchmarks production {@link ByteOutput#writeInt(int)} and
 * {@link ByteOutput#writeLong(long)} (modular forward {@code jeaiii}, issue #357)
 * across scalar distributions, {@code int[]} batches, and a generated
 * {@code @JqMapped} DTO containing {@code int}, {@code short}, {@code byte},
 * {@code long}, and {@code String} fields.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Fork(2)
@State(Scope.Benchmark)
public class JqWriteIntLongBenchmark {

    private static final int BATCH = 256;

    @JqMapped
    public record TelemetryDto(
            String id,
            int status,
            int latencyUs,
            short shard,
            byte version,
            long timestampMs,
            long sequence,
            String region
    ) {}

    @State(Scope.Benchmark)
    public static class IntState {
        @Param({"small_0_999", "medium_1e4_1e9", "mixedWidth", "negative"})
        String dist;

        int[] values;
        ByteOutput out;

        @Setup
        public void setup() {
            Random rnd = new Random(35701);
            values = new int[BATCH];
            int[] edges = {
                    0, 1, 9, 10, 99, 100, 999, 1000, 9999, 10000,
                    99999, 100000, 999999, 1000000, 9999999, 10000000,
                    99999999, 100000000, 999999999, 1000000000,
                    Integer.MAX_VALUE, Integer.MIN_VALUE, -1, -9, -10, -99, -100, -100000000
            };
            for (int i = 0; i < BATCH; i++) {
                values[i] = switch (dist) {
                    case "small_0_999" -> rnd.nextInt(1000);
                    case "medium_1e4_1e9" -> 10_000 + rnd.nextInt(990_000_000);
                    case "mixedWidth" -> {
                        if (i < edges.length) yield edges[i];
                        int digits = 1 + rnd.nextInt(10);
                        int val = switch (digits) {
                            case 1 -> rnd.nextInt(10);
                            case 2 -> 10 + rnd.nextInt(90);
                            case 3 -> 100 + rnd.nextInt(900);
                            case 4 -> 1000 + rnd.nextInt(9000);
                            case 5 -> 10_000 + rnd.nextInt(90_000);
                            case 6 -> 100_000 + rnd.nextInt(900_000);
                            case 7 -> 1_000_000 + rnd.nextInt(9_000_000);
                            case 8 -> 10_000_000 + rnd.nextInt(90_000_000);
                            case 9 -> 100_000_000 + rnd.nextInt(900_000_000);
                            default -> 1_000_000_000 + rnd.nextInt(Integer.MAX_VALUE - 1_000_000_000);
                        };
                        yield rnd.nextBoolean() ? val : -val;
                    }
                    case "negative" -> -(1 + rnd.nextInt(Integer.MAX_VALUE - 1));
                    default -> throw new IllegalStateException(dist);
                };
            }
            out = new ByteOutput(4096);
        }
    }

    @State(Scope.Benchmark)
    public static class LongState {
        @Param({"epochMillis", "wide_1e10_max", "fullRange"})
        String dist;

        long[] values;
        ByteOutput out;

        @Setup
        public void setup() {
            Random rnd = new Random(35702);
            values = new long[BATCH];
            long[] edges = {
                    0L, 1L, -1L, 99_999_999L, 100_000_000L, 999_999_999L,
                    9_999_999_999_999_999L, 10_000_000_000_000_000L,
                    Long.MAX_VALUE, Long.MIN_VALUE, -Long.MAX_VALUE
            };
            for (int i = 0; i < BATCH; i++) {
                values[i] = switch (dist) {
                    case "epochMillis" -> 1_700_000_000_000L + rnd.nextInt(1_000_000_000);
                    case "wide_1e10_max" -> {
                        long v = Math.abs(rnd.nextLong());
                        if (v < 10_000_000_000L) v += 10_000_000_000L;
                        yield v;
                    }
                    case "fullRange" -> (i < edges.length) ? edges[i] : rnd.nextLong();
                    default -> throw new IllegalStateException(dist);
                };
            }
            out = new ByteOutput(8192);
        }
    }

    @State(Scope.Benchmark)
    public static class PayloadState {
        TelemetryDto[] dtos;
        int[] intArray;
        JqMapper generatedMapper;
        JqMapper reflectionMapper;
        ByteOutput out;
        int idx;

        @Setup
        public void setup() {
            Random rnd = new Random(35703);
            dtos = new TelemetryDto[BATCH];
            intArray = new int[BATCH];
            for (int i = 0; i < BATCH; i++) {
                dtos[i] = new TelemetryDto(
                        "req-" + (10000 + i),
                        200 + (i % 5) * 100,
                        50 + rnd.nextInt(500_000),
                        (short) (i % 64),
                        (byte) (1 + (i % 4)),
                        1_700_000_000_000L + rnd.nextInt(1_000_000_000),
                        1_000_000_000L + rnd.nextInt(1_000_000_000),
                        "eu-west-1"
                );
                intArray[i] = rnd.nextInt(1_000_000) - 500_000;
            }
            generatedMapper = JqMapper.create();
            reflectionMapper = JqMapper.builder().generatedMappingsEnabled(false).build();
            out = new ByteOutput(4096);
        }
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public int byteOutput_writeInt(IntState s) {
        ByteOutput out = s.out;
        out.reset();
        for (int v : s.values) {
            out.writeInt(v);
            out.writeByte(',');
        }
        return out.size();
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public int byteOutput_writeLong_onInt(IntState s) {
        ByteOutput out = s.out;
        out.reset();
        for (int v : s.values) {
            out.writeLong(v);
            out.writeByte(',');
        }
        return out.size();
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public int byteOutput_writeLong(LongState s) {
        ByteOutput out = s.out;
        out.reset();
        for (long v : s.values) {
            out.writeLong(v);
            out.writeByte(',');
        }
        return out.size();
    }

    @Benchmark
    public int intArray256_writeInt(PayloadState s) {
        ByteOutput out = s.out;
        out.reset();
        out.writeByte('[');
        int[] arr = s.intArray;
        for (int i = 0; i < arr.length; i++) {
            if (i > 0) out.writeByte(',');
            out.writeInt(arr[i]);
        }
        out.writeByte(']');
        return out.size();
    }

    @Benchmark
    public byte[] dto_telemetry_generated(PayloadState s) {
        int i = s.idx;
        s.idx = (i + 1) & (BATCH - 1);
        return s.generatedMapper.toJsonBytes(s.dtos[i]);
    }

    @Benchmark
    public byte[] dto_telemetry_reflection(PayloadState s) {
        int i = s.idx;
        s.idx = (i + 1) & (BATCH - 1);
        return s.reflectionMapper.toJsonBytes(s.dtos[i]);
    }
}
