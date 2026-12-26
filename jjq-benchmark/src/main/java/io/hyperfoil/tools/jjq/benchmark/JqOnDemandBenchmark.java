package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.JqProgram;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * On-demand composable plan and direct bytes-to-bytes output benchmarks
 * (issue #313): twitter.json projection / compound-select projection and
 * NDJSON stream extraction over the same 100 tweets.
 */
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 3, jvmArgs = {"-Xmx2g", "-Xms2g"})
@State(Scope.Benchmark)
public class JqOnDemandBenchmark {

    private byte[] twitterBytes;
    private byte[] ndjsonBytes;
    private JqProgram twitterProjection;
    private JqProgram twitterSelect;
    private JqProgram ndjsonProjection;
    private JqProgram ndjsonSelect;
    private JqProgram ndjsonExtract;
    private ByteOutput out;

    @Setup(Level.Trial)
    public void setup() throws IOException {
        try (InputStream in = getClass().getClassLoader()
                .getResourceAsStream("benchmark-data/twitter.json")) {
            if (in == null) throw new IOException("Missing resource: benchmark-data/twitter.json");
            twitterBytes = in.readAllBytes();
        }
        twitterProjection = JqProgram.compile(".statuses[] | {id, name: .user.name}");
        twitterSelect = JqProgram.compile(
                ".statuses[] | select(.retweet_count > 100 and .lang == \"ja\") | {id, user: .user.screen_name}");
        ndjsonProjection = JqProgram.compile("{id, sn: .user.screen_name}");
        ndjsonSelect = JqProgram.compile(
                "select(.retweet_count > 100 and .lang == \"ja\") | {id, user: .user.screen_name}");
        ndjsonExtract = JqProgram.compile(".user.screen_name");
        out = new ByteOutput(1 << 20);

        // Build NDJSON from the same 100 status objects.
        JqArray statuses = (JqArray) JqValues.parse(twitterBytes).getField("statuses");
        StringBuilder sb = new StringBuilder(twitterBytes.length);
        for (JqValue status : statuses.arrayValue()) {
            sb.append(status.toJsonString()).append('\n');
        }
        ndjsonBytes = sb.toString().getBytes(StandardCharsets.UTF_8);

        verify(twitterProjection, twitterBytes, 100);
        verify(twitterSelect, twitterBytes, 2);
    }

    private void verify(JqProgram program, byte[] input, int expectedOutputs) {
        ByteOutput check = new ByteOutput(1 << 20);
        program.applyToBytes(input, check);
        String direct = new String(check.toByteArray(), StandardCharsets.UTF_8);
        List<JqValue> expected = program.applyAll(JqValues.parse(input));
        String expectedText = String.join("\n", expected.stream().map(JqValue::toJsonString).toList());
        if (expected.size() != expectedOutputs || !expectedText.equals(direct)) {
            throw new IllegalStateException("Output mismatch in benchmark setup for " + program.expression());
        }
    }

    // --- twitter.json ---

    @Benchmark
    public List<JqValue> twitter_projection_parse_vm() {
        return twitterProjection.applyAll(JqValues.parse(twitterBytes));
    }

    @Benchmark
    public byte[] twitter_projection_direct_bytes() {
        out.reset();
        twitterProjection.applyToBytes(twitterBytes, out);
        return out.rawBytes();
    }

    @Benchmark
    public List<JqValue> twitter_select_parse_vm() {
        return twitterSelect.applyAll(JqValues.parse(twitterBytes));
    }

    @Benchmark
    public byte[] twitter_select_direct_bytes() {
        out.reset();
        twitterSelect.applyToBytes(twitterBytes, out);
        return out.rawBytes();
    }

    // --- NDJSON (100 tweets) ---

    @Benchmark
    public List<JqValue> ndjson_extract_parse_vm() {
        return ndjsonExtract.applyAll(JqValues.parseAll(ndjsonBytes));
    }

    @Benchmark
    public byte[] ndjson_extract_direct_stream() throws IOException {
        out.reset();
        ndjsonExtract.applyStreamToBytes(new ByteArrayInputStream(ndjsonBytes), out);
        return out.rawBytes();
    }

    @Benchmark
    public List<JqValue> ndjson_projection_parse_vm() {
        return ndjsonProjection.applyAll(JqValues.parseAll(ndjsonBytes));
    }

    @Benchmark
    public byte[] ndjson_projection_direct_stream() throws IOException {
        out.reset();
        ndjsonProjection.applyStreamToBytes(new ByteArrayInputStream(ndjsonBytes), out);
        return out.rawBytes();
    }

    @Benchmark
    public List<JqValue> ndjson_select_parse_vm() {
        return ndjsonSelect.applyAll(JqValues.parseAll(ndjsonBytes));
    }

    @Benchmark
    public byte[] ndjson_select_direct_stream() throws IOException {
        out.reset();
        ndjsonSelect.applyStreamToBytes(new ByteArrayInputStream(ndjsonBytes), out);
        return out.rawBytes();
    }
}
