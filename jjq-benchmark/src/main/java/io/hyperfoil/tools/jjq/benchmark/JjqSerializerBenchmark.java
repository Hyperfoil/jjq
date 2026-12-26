package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.value.ByteOutput;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.util.concurrent.TimeUnit;

/**
 * Focused serializer micro-benchmarks for clean-ASCII scanning and escaping
 * (issue #312). Measures {@link ByteOutput#writeJsonString(String)} across
 * short, medium, long/multi-window, mixed Hero-field, escaped, and UTF-16
 * payloads without per-op buffer acquisition or output copying.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 3, jvmArgs = {"-Xms1g", "-Xmx1g"})
@State(Scope.Benchmark)
public class JjqSerializerBenchmark {

    private static final int CAPACITY = 1 << 20;

    private ByteOutput out;
    private String s9;
    private String s18;
    private String s103;
    private String s475;
    private String s8192;
    private String s16384;
    private String escaped475;
    private String utf16475;

    @Setup(Level.Trial)
    public void setup() {
        out = new ByteOutput(CAPACITY);
        s9 = clean(9);
        s18 = clean(18);
        s103 = clean(103);
        s475 = clean(475);
        s8192 = clean(8192);
        s16384 = clean(16384);
        // One escape placed mid-string so the clean prefix is long.
        escaped475 = s475.substring(0, 237) + '"' + s475.substring(238);
        // Mostly ASCII with a UTF-16 tail (forces the String coder to UTF-16).
        StringBuilder mixed = new StringBuilder(475);
        mixed.append(clean(400));
        while (mixed.length() < 475) mixed.append('\u4e16');
        utf16475 = mixed.toString();
    }

    private static String clean(int length) {
        StringBuilder sb = new StringBuilder(length);
        String base = "The quick brown fox jumps over the lazy dog; ";
        while (sb.length() < length) sb.append(base);
        return sb.substring(0, length);
    }

    @Benchmark
    public ByteOutput clean_9() {
        out.reset();
        out.writeJsonString(s9);
        return out;
    }

    @Benchmark
    public ByteOutput clean_18() {
        out.reset();
        out.writeJsonString(s18);
        return out;
    }

    @Benchmark
    public ByteOutput clean_103() {
        out.reset();
        out.writeJsonString(s103);
        return out;
    }

    @Benchmark
    public ByteOutput clean_475() {
        out.reset();
        out.writeJsonString(s475);
        return out;
    }

    @Benchmark
    public ByteOutput clean_8192() {
        out.reset();
        out.writeJsonString(s8192);
        return out;
    }

    @Benchmark
    public ByteOutput clean_16384() {
        out.reset();
        out.writeJsonString(s16384);
        return out;
    }

    @Benchmark
    public ByteOutput heroFields() {
        out.reset();
        out.writeJsonString(s9);
        out.writeJsonString(s18);
        out.writeJsonString(s103);
        out.writeJsonString(s475);
        out.writeLong(1234567890123L);
        out.writeLong(42L);
        return out;
    }

    @Benchmark
    public ByteOutput escaped_475() {
        out.reset();
        out.writeJsonString(escaped475);
        return out;
    }

    @Benchmark
    public ByteOutput utf16_475() {
        out.reset();
        out.writeJsonString(utf16475);
        return out;
    }
}
