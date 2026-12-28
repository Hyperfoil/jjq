package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqValues;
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

import java.nio.charset.StandardCharsets;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * Production micro-benchmark for issue #358 SWAR / VarHandle optimizations:
 * <ul>
 *   <li>4-digit SWAR scanning in {@link JqValues.JqCursor#readInt},
 *       {@link JqValues.JqCursor#readLong}, and {@link JqValues.JqCursor#readDouble}</li>
 *   <li>Packed {@code VarHandle} stores in {@link ByteOutput#escapeJsonToBytes},
 *       {@link ByteOutput#writeJsonString}, and {@link ByteOutput#writeUTF8}</li>
 * </ul>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 300, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 300, timeUnit = TimeUnit.MILLISECONDS)
@Fork(2)
@State(Scope.Benchmark)
public class JqSwarMicroOptBenchmark {

    private static final int BATCH = 256;

    // -------------------------------------------------------------------------
    // 1a. JqCursor.readLong / readInt (1-3d, 4-7d, 8-10d, 13d epochMillis)
    // -------------------------------------------------------------------------

    @State(Scope.Benchmark)
    public static class IntScanState {
        @Param({"small_1_3d", "med_4_7d", "wide_8_10d", "epoch_13d"})
        String dist;

        byte[] arrayJson;

        @Setup
        public void setup() {
            Random rnd = new Random(35801);
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < BATCH; i++) {
                if (i > 0) sb.append(',');
                long v = switch (dist) {
                    case "small_1_3d" -> rnd.nextInt(1000);
                    case "med_4_7d" -> 1_000 + rnd.nextInt(9_999_000);
                    case "wide_8_10d" -> 10_000_000 + rnd.nextInt(Integer.MAX_VALUE - 10_000_000);
                    case "epoch_13d" -> 1_700_000_000_000L + rnd.nextInt(1_000_000_000);
                    default -> throw new IllegalStateException(dist);
                };
                if (rnd.nextBoolean() && !"epoch_13d".equals(dist)) v = -v;
                sb.append(v);
            }
            sb.append(']');
            arrayJson = sb.toString().getBytes(StandardCharsets.US_ASCII);
        }
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public long cursorReadLong(IntScanState s) {
        JqValues.JqCursor c = JqValues.strictCursor(s.arrayJson);
        c.beginArray();
        long sum = 0;
        while (c.nextElement()) {
            c.readLong();
            sum += c.longValue();
        }
        return sum;
    }

    // -------------------------------------------------------------------------
    // 1b. JqCursor.readDouble fractional scanning
    // -------------------------------------------------------------------------

    @State(Scope.Benchmark)
    public static class FracScanState {
        @Param({"frac2_prices", "frac6_coords", "frac8_zeroInt", "frac12_rates"})
        String dist;

        byte[] arrayJson;

        @Setup
        public void setup() {
            Random rnd = new Random(35802);
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < BATCH; i++) {
                if (i > 0) sb.append(',');
                if (rnd.nextBoolean()) sb.append('-');
                int intPart = "frac8_zeroInt".equals(dist) ? 0 : 1 + rnd.nextInt(999);
                sb.append(intPart).append('.');
                int fracDigits = switch (dist) {
                    case "frac2_prices" -> 2;
                    case "frac6_coords" -> 6;
                    case "frac8_zeroInt" -> 8;
                    case "frac12_rates" -> 12;
                    default -> throw new IllegalStateException(dist);
                };
                for (int d = 0; d < fracDigits; d++) {
                    sb.append((char) ('0' + rnd.nextInt(10)));
                }
            }
            sb.append(']');
            arrayJson = sb.toString().getBytes(StandardCharsets.US_ASCII);
        }
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public double cursorReadDouble(FracScanState s) {
        JqValues.JqCursor c = JqValues.strictCursor(s.arrayJson);
        c.beginArray();
        double sum = 0;
        while (c.nextElement()) {
            c.readDouble();
            sum += c.doubleValue();
        }
        return sum;
    }

    // -------------------------------------------------------------------------
    // 2. ByteOutput escapeJsonToBytes / writeJsonString / writeUTF8
    // -------------------------------------------------------------------------

    @State(Scope.Benchmark)
    public static class WriteState {
        @Param({"ctrlHeavy", "simpleEscapes", "ascii_json12", "ascii_json64",
                "ascii_utf8", "utf8_2byte", "utf8_3byte", "utf8_4byte"})
        String kind;

        String str;
        ByteOutput out;

        @Setup
        public void setup() {
            StringBuilder sb = new StringBuilder();
            switch (kind) {
                case "ctrlHeavy" -> {
                    for (int i = 0; i < 32; i++) {
                        sb.append("ab").append((char) (i & 0x1F));
                    }
                }
                case "simpleEscapes" -> {
                    for (int i = 0; i < 24; i++) {
                        sb.append("hello\"world\nline\t\\path\r");
                    }
                }
                case "ascii_json12" -> sb.append("hello_world!");
                case "ascii_json64", "ascii_utf8" -> {
                    for (int i = 0; i < 64; i++) {
                        sb.append((char) ('a' + (i % 26)));
                    }
                }
                case "utf8_2byte" -> {
                    String sample = "æøåÆØÅéèêëñüöПриветмирαβγδ";
                    for (int i = 0; i < 6; i++) sb.append(sample);
                }
                case "utf8_3byte" -> {
                    String sample = "日本語テスト中文字符한국어€₹™✓";
                    for (int i = 0; i < 8; i++) sb.append(sample);
                }
                case "utf8_4byte" -> {
                    String sample = "😀🚀🎉🔥🌍💡🎯🏆";
                    for (int i = 0; i < 16; i++) sb.append(sample);
                }
                default -> throw new IllegalStateException(kind);
            }
            str = sb.toString();
            out = new ByteOutput(2048);
        }
    }

    @Benchmark
    public int byteOutputWrite(WriteState s) {
        ByteOutput out = s.out;
        out.reset();
        switch (s.kind) {
            case "ctrlHeavy", "simpleEscapes" -> out.escapeJsonToBytes(s.str);
            case "ascii_json12", "ascii_json64" -> out.writeJsonString(s.str);
            default -> out.writeUTF8(s.str);
        }
        return out.size();
    }
}
