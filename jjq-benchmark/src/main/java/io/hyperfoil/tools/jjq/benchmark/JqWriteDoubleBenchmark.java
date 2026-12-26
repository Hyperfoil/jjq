package io.hyperfoil.tools.jjq.benchmark;

import java.util.Random;
import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.CompilerControl;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import io.hyperfoil.tools.jjq.value.ByteOutput;

/**
 * {@code ByteOutput.writeDouble} micro-benchmark: the fractional branch
 * renders through a retained builder (no per-value String), integral
 * values delegate to {@link ByteOutput#writeLong}, and extreme magnitudes
 * take the BigDecimal path. Distributions match REST double shapes:
 * scores and ratings (two decimals), coordinates (six decimals),
 * mixed-magnitude metrics, and whole numbers as the integral control.
 * A {@link Double#toString} control row anchors the JDK's own rendering.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 3, jvmArgsPrepend = {"-XX:-UseOnStackReplacement"})
@State(Scope.Benchmark)
public class JqWriteDoubleBenchmark {

    /** Value distributions, shaped after common REST double fields. */
    @Param({"scores", "coordinates", "metrics", "integral"})
    String distribution;

    private static final int SAMPLES = 1024;

    private double[] values;
    private int nextIdx;
    private ByteOutput out;

    @Setup
    public void setup() {
        Random rnd = new Random(20722);
        values = new double[SAMPLES];
        for (int i = 0; i < SAMPLES; i++) {
            switch (distribution) {
                case "scores" -> values[i] = rnd.nextInt(10001) / 100.0; // 0.00..100.00
                case "coordinates" -> values[i] = rnd.nextDouble() * 360 - 180; // 6+ decimals
                case "metrics" -> values[i] = Math.pow(10, rnd.nextInt(12) - 3)
                        * (1 + rnd.nextDouble()); // 1e-3..1e9, fractional
                case "integral" -> values[i] = rnd.nextInt(1_000_000); // writeLong control
                default -> throw new IllegalStateException(distribution);
            }
        }
        out = new ByteOutput(64);
    }

    private double nextValue() {
        int idx = nextIdx;
        nextIdx = (idx + 1) % SAMPLES;
        return values[idx];
    }

    /** Reused buffer, reset per value: the generated mapper's shape. */
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    @Benchmark
    public byte[] ser_jjq_writeDouble() {
        out.reset();
        out.writeDouble(nextValue());
        return out.toByteArray();
    }

    /** JDK control on the same values. */
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    @Benchmark
    public String ser_jdk_doubleToString() {
        return Double.toString(nextValue());
    }
}
