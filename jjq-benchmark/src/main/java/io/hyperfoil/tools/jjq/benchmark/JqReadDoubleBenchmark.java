package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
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
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * Benchmarks {@code JqCursor.readDouble()} (widened Clinger + rust-lexical
 * Moderate Path, issue #355) across short (&lt;=15-digit) decimals, 16–17 digit
 * IEEE doubles, scientific notation, and an end-to-end {@code @JqMapped} DTO
 * that previously aborted {@code DirectReader} and fell back to full tree
 * re-parsing.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Fork(2)
@State(Scope.Benchmark)
public class JqReadDoubleBenchmark {

    private static final int BATCH = 256;

    @JqMapped
    public record SciDto(
            String id,
            double lat,
            double lon,
            double energy,
            double rate,
            double[] samples
    ) {}

    private byte[] shortArrayJson;
    private byte[] ieee17ArrayJson;
    private byte[] sciArrayJson;
    private byte[][] sciDtoJson;

    private JqMapper directMapper;
    private JqMapper treeMapper;
    private int idx;

    @Setup
    public void setup() {
        Random rnd = new Random(35500);
        StringBuilder shortSb = new StringBuilder("[");
        StringBuilder ieeeSb = new StringBuilder("[");
        StringBuilder sciSb = new StringBuilder("[");

        for (int i = 0; i < BATCH; i++) {
            if (i > 0) {
                shortSb.append(',');
                ieeeSb.append(',');
                sciSb.append(',');
            }
            // Short <= 15-digit decimals (existing Clinger path)
            double shortVal = Math.round((rnd.nextDouble() * 2000.0 - 1000.0) * 10000.0) / 10000.0;
            shortSb.append(shortVal);

            // Standard 16-17 digit IEEE doubles (Double.toString output)
            double ieeeVal = (rnd.nextBoolean() ? 1.0 : -1.0) * (rnd.nextDouble() * 1e5 + 0.12345678901234567);
            ieeeSb.append(Double.toString(ieeeVal));

            // Wide scientific notation (outside [-18, 18] exponent window)
            int exp = switch (i & 3) {
                case 0 -> -(25 + rnd.nextInt(250));
                case 1 -> 23 + rnd.nextInt(250);
                case 2 -> -310 - rnd.nextInt(14); // subnormals
                default -> 19 + rnd.nextInt(18);  // Clinger slop zone [19, 36]
            };
            double mant = 1.0 + rnd.nextDouble() * 8.99999999999999;
            String sciLit = String.format(java.util.Locale.ROOT, "%.15f", mant) + "e" + exp;
            if (rnd.nextBoolean()) sciLit = "-" + sciLit;
            sciSb.append(sciLit);
        }
        shortSb.append(']');
        ieeeSb.append(']');
        sciSb.append(']');

        shortArrayJson = shortSb.toString().getBytes(StandardCharsets.US_ASCII);
        ieee17ArrayJson = ieeeSb.toString().getBytes(StandardCharsets.US_ASCII);
        sciArrayJson = sciSb.toString().getBytes(StandardCharsets.US_ASCII);

        directMapper = JqMapper.create();
        treeMapper = JqMapper.builder().generatedMappingsEnabled(false).build();
        sciDtoJson = new byte[BATCH][];
        for (int i = 0; i < BATCH; i++) {
            double lat = 59.91386881234567 + rnd.nextDouble();
            double lon = 10.75224549876543 + rnd.nextDouble();
            double energy = 1.5e-25 * (1.0 + rnd.nextDouble());
            double rate = 6.02214076e23 * (1.0 + rnd.nextDouble());
            double[] samples = {
                    3.141592653589793 + rnd.nextDouble() * 1e-6,
                    0.12345678901234567 + rnd.nextDouble() * 1e-6,
                    1.2345678901234567e-30 * (1.0 + rnd.nextDouble()),
                    9.876543210987654e40 * (1.0 + rnd.nextDouble())
            };
            sciDtoJson[i] = directMapper.toJsonBytes(new SciDto("s-" + i, lat, lon, energy, rate, samples));
        }
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public double cursor_readDouble_short15() {
        JqValues.JqCursor c = JqValues.strictCursor(shortArrayJson);
        c.beginArray();
        double sum = 0.0;
        while (c.nextElement()) {
            c.readDouble();
            sum += c.doubleValue();
        }
        return sum;
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public double cursor_readDouble_ieee17() {
        JqValues.JqCursor c = JqValues.strictCursor(ieee17ArrayJson);
        c.beginArray();
        double sum = 0.0;
        while (c.nextElement()) {
            c.readDouble();
            sum += c.doubleValue();
        }
        return sum;
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public double cursor_readDouble_scientific() {
        JqValues.JqCursor c = JqValues.strictCursor(sciArrayJson);
        c.beginArray();
        double sum = 0.0;
        while (c.nextElement()) {
            c.readDouble();
            sum += c.doubleValue();
        }
        return sum;
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public double tree_parseStrict_ieee17() {
        var arr = (io.hyperfoil.tools.jjq.value.JqArray) JqValues.parseStrict(ieee17ArrayJson);
        double sum = 0.0;
        for (int i = 0; i < arr.size(); i++) {
            sum += arr.get(i).doubleValue();
        }
        return sum;
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public double tree_parseStrict_scientific() {
        var arr = (io.hyperfoil.tools.jjq.value.JqArray) JqValues.parseStrict(sciArrayJson);
        double sum = 0.0;
        for (int i = 0; i < arr.size(); i++) {
            sum += arr.get(i).doubleValue();
        }
        return sum;
    }

    @Benchmark
    public SciDto dto_sci_direct() {
        int i = idx;
        idx = (i + 1) & (BATCH - 1);
        return directMapper.fromJsonStrict(sciDtoJson[i], SciDto.class);
    }

    @Benchmark
    public SciDto dto_sci_tree() {
        int i = idx;
        idx = (i + 1) & (BATCH - 1);
        return treeMapper.fromJqValue(JqValues.parseStrict(sciDtoJson[i]), SciDto.class);
    }
}
