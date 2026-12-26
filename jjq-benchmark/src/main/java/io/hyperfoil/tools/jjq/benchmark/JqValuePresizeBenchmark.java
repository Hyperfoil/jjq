package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.openjdk.jmh.annotations.*;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Pre-sized buffer acquisition for {@code JqValue} responses (issue #272):
 * {@code JjqValueServerMessageBodyWriter.writeResponse} acquired the pooled
 * 8 KB {@code ByteOutput} and serialized without pre-sizing, so responses
 * above the 1 MB retention cap grew the buffer through the full doubling
 * chain and were discarded on release — re-paying the chain on every
 * request. {@code acquireByteBufferFor(estimate)} reserves the estimate
 * once (pooled within retention, exact-size above it).
 *
 * <p>Rows mirror {@code writeResponse}'s buffer lifecycle (acquire,
 * appendToBytes, consume, discard); the response plumbing (Netty direct
 * copy) is identical on both sides and omitted.</p>
 *
 * <pre>{@code
 * mvn package -pl jjq-core,jjq-jackson,jjq-fastjson2,jjq-mapper,jjq-benchmark -DskipTests -Pbenchmark
 * java -jar jjq-benchmark/target/jjq-benchmark-*.jar JqValuePresizeBenchmark -prof gc
 * }</pre>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 3, jvmArgs = {"-Xmx2g", "-Xms2g"})
@State(Scope.Benchmark)
public class JqValuePresizeBenchmark {

    private JqValue small;
    private JqValue medium;
    private JqValue large;

    @Setup
    public void setup() {
        StringBuilder sb = new StringBuilder("{\"name\":\"ann\",\"tags\":[");
        for (int i = 0; i < 30; i++) {
            if (i > 0) sb.append(',');
            sb.append("\"t").append(i).append("\"");
        }
        sb.append("]}");
        small = JqValues.parse(sb.toString().getBytes(StandardCharsets.UTF_8));

        sb = new StringBuilder("{\"items\":[");
        for (int i = 0; i < 1200; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"id\":").append(i).append(",\"data\":\"")
              .append("x".repeat(24)).append("\"}");
        }
        sb.append("]}");
        medium = JqValues.parse(sb.toString().getBytes(StandardCharsets.UTF_8));
        assertTrue(medium.estimatedSizeInBytes() > 8192 && medium.estimatedSizeInBytes() < 1024 * 1024);

        sb = new StringBuilder("{\"rows\":[");
        for (int i = 0; i < 15000; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"id\":").append(i).append(",\"payload\":\"")
              .append("y".repeat(80)).append("\"}");
        }
        sb.append("]}");
        large = JqValues.parse(sb.toString().getBytes(StandardCharsets.UTF_8));
        assertTrue(large.estimatedSizeInBytes() > 1024 * 1024);
    }

    private static void assertTrue(boolean b) {
        if (!b) throw new IllegalStateException("fixture size");
    }

    /** The writeResponse buffer lifecycle at the pre-sized acquisition (#272). */
    @Benchmark
    public int small_presized() {
        return cycle(small);
    }

    @Benchmark
    public int medium_presized() {
        return cycle(medium);
    }

    /** Above the 1 MB retention cap: the old path re-paid the full doubling chain every request. */
    @Benchmark
    public int large_presized() {
        return cycle(large);
    }

    private static int cycle(JqValue value) {
        ByteOutput out = JqValues.acquireByteBufferFor(value.estimatedSizeInBytes());
        try {
            value.appendToBytes(out);
            return out.size();
        } finally {
            JqValues.discardByteBuffer(out);
        }
    }
}
