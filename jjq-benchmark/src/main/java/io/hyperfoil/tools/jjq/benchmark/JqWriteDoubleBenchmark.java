package io.hyperfoil.tools.jjq.benchmark;

import java.util.Random;
import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.CompilerControl;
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

    /** Value distributions, shaped after common REST double/float fields. */
    @Param({"scores", "coordinates", "metrics", "integral", "extreme"})
    String distribution;

    private static final int SAMPLES = 1024;

    private double[] values;
    private float[] floatValues;
    private int nextIdx;
    private ByteOutput out;
    private ByteOutput batchOut;

    @Setup
    public void setup() {
        Random rnd = new Random(20722);
        values = new double[SAMPLES];
        floatValues = new float[SAMPLES];
        for (int i = 0; i < SAMPLES; i++) {
            switch (distribution) {
                case "scores" -> {
                    values[i] = rnd.nextInt(10001) / 100.0; // 0.00..100.00
                    floatValues[i] = (float) values[i];
                }
                case "coordinates" -> {
                    values[i] = rnd.nextDouble() * 360 - 180; // 15-17 digits
                    floatValues[i] = (float) values[i];
                }
                case "metrics" -> {
                    values[i] = Math.pow(10, rnd.nextInt(12) - 3)
                            * (1 + rnd.nextDouble()); // 1e-3..1e9, fractional
                    floatValues[i] = (float) (Math.pow(10, rnd.nextInt(10) - 3)
                            * (1 + rnd.nextFloat()));
                }
                case "integral" -> {
                    values[i] = rnd.nextInt(1_000_000); // writeLong control
                    floatValues[i] = (float) values[i];
                }
                case "extreme" -> {
                    // Extreme magnitudes: currently hit BigDecimal path in writeDouble / writeJavaFloat
                    values[i] = rnd.nextBoolean()
                            ? Math.pow(10, -(rnd.nextInt(12) + 4)) * (1 + rnd.nextDouble())
                            : Math.pow(10, rnd.nextInt(15) + 19) * (1 + rnd.nextDouble());
                    floatValues[i] = rnd.nextBoolean()
                            ? (float) (Math.pow(10, -(rnd.nextInt(8) + 4)) * (1 + rnd.nextFloat()))
                            : (float) (Math.pow(10, rnd.nextInt(10) + 7) * (1 + rnd.nextFloat()));
                }
                default -> throw new IllegalStateException(distribution);
            }
        }
        out = new ByteOutput(512);
        batchOut = new ByteOutput(65536);
    }

    private double nextValue() {
        int idx = nextIdx;
        nextIdx = (idx + 1) % SAMPLES;
        return values[idx];
    }

    private float nextFloatValue() {
        int idx = nextIdx;
        nextIdx = (idx + 1) % SAMPLES;
        return floatValues[idx];
    }

    /** Reused buffer, reset per value: the generated mapper's shape. */
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    @Benchmark
    public byte[] ser_jjq_writeDouble() {
        out.reset();
        out.writeDouble(nextValue());
        return out.toByteArray();
    }

    /** Pure writeDouble into reused buffer (isolates formatting + GC). */
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    @Benchmark
    public int writeDouble_direct() {
        out.reset();
        out.writeDouble(nextValue());
        return out.size();
    }

    /** Pure writeJavaDouble into reused buffer. */
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    @Benchmark
    public int writeJavaDouble_direct() {
        out.reset();
        out.writeJavaDouble(nextValue());
        return out.size();
    }

    /** Pure writeJavaFloat into reused buffer. */
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    @Benchmark
    public int writeJavaFloat_direct() {
        out.reset();
        out.writeJavaFloat(nextFloatValue());
        return out.size();
    }

    /** Batch writeDouble (1024 values per reset): isolates per-value formatting without reset overhead. */
    @Benchmark
    @OperationsPerInvocation(SAMPLES)
    public int writeDouble_batch() {
        ByteOutput b = batchOut;
        b.reset();
        double[] vs = values;
        for (int i = 0; i < SAMPLES; i++) {
            b.writeDouble(vs[i]);
        }
        return b.size();
    }

    /** Batch writeJavaDouble (1024 values per reset). */
    @Benchmark
    @OperationsPerInvocation(SAMPLES)
    public int writeJavaDouble_batch() {
        ByteOutput b = batchOut;
        b.reset();
        double[] vs = values;
        for (int i = 0; i < SAMPLES; i++) {
            b.writeJavaDouble(vs[i]);
        }
        return b.size();
    }

    /** Batch writeJavaFloat (1024 values per reset). */
    @Benchmark
    @OperationsPerInvocation(SAMPLES)
    public int writeJavaFloat_batch() {
        ByteOutput b = batchOut;
        b.reset();
        float[] vs = floatValues;
        for (int i = 0; i < SAMPLES; i++) {
            b.writeJavaFloat(vs[i]);
        }
        return b.size();
    }

    /** JDK control on the same values. */
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    @Benchmark
    public String ser_jdk_doubleToString() {
        return Double.toString(nextValue());
    }
}
