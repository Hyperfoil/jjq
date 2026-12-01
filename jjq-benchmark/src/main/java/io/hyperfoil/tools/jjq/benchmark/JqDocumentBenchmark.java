package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.JqProgram;
import io.hyperfoil.tools.jjq.value.JqDocument;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.ParseOptions;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

/**
 * Benchmarks for {@link JqDocument} (primitive {@code long[]} tape parser and
 * direct {@code TapeNavigator} query execution, issue #218) against eager
 * {@link JqValues#parse(byte[])} / {@link JqValues#parseStrict(byte[], ParseOptions)}
 * and repeated on-demand {@link JqProgram#apply(byte[])}.
 *
 * <h3>Running</h3>
 * <pre>
 *   ./scripts/run-benchmarks.sh JqDocumentBenchmark
 * </pre>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 4, time = 1)
@Fork(value = 3, jvmArgs = {"-Xmx4g", "-Xms4g"})
@State(Scope.Benchmark)
public class JqDocumentBenchmark {

    private static final ParseOptions DEFAULT_STRICT = ParseOptions.defaults();
    private static final ParseOptions TRUST_UNIQUE =
            ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);

    @Param({
        "production-upload-14mb.json",
        "strings-1mb.json",
        "numbers-1mb.json",
        "nested-1mb.json",
        "wide-1mb.json",
        "twitter.json"
    })
    public String file;

    private byte[] bytes;
    private byte[] prodBytes;
    private JqDocument preParsedDoc;
    private JqProgram[] prodQueries;

    @Setup(Level.Trial)
    public void setup() throws IOException {
        bytes = loadResource("benchmark-data/" + file);
        prodBytes = loadResource("benchmark-data/production-upload-14mb.json");
        preParsedDoc = JqValues.parseDocument(bytes);
        prodQueries = new JqProgram[]{
            JqProgram.compile(".user"),
            JqProgram.compile(".autobench_workload.data[0].results.autobench_results"),
            JqProgram.compile("[.stressng_workload.data[] | .sample_uuid]"),
            JqProgram.compile("[.autobench_workload.data[0].pcp_time_series[] | .[\"mem.util.used\"]]"),
            JqProgram.compile("{user, uuid, run_id, start_time, end_time}"),
            JqProgram.compile(".rhivos_config | {build, model, kernel, architecture}"),
            JqProgram.compile(".autobench_workload.data[0].pcp_time_series | length"),
            JqProgram.compile(".autobench_workload.data[0].pcp_time_series[0] | keys"),
            JqProgram.compile(".rhivos_config | has(\"kernel\")"),
            JqProgram.compile(".autobench_workload.data[0].pcp_time_series | type")
        };
    }

    private static byte[] loadResource(String path) throws IOException {
        try (InputStream in = JqDocumentBenchmark.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) throw new IOException("Missing resource: " + path);
            return in.readAllBytes();
        }
    }

    @Benchmark
    public JqValue parse_eager_lenient() {
        return JqValues.parse(bytes);
    }

    @Benchmark
    public JqDocument parse_document_lenient() {
        return JqValues.parseDocument(bytes);
    }

    @Benchmark
    public JqValue parse_eager_strict_reject() {
        return JqValues.parseStrict(bytes, DEFAULT_STRICT);
    }

    @Benchmark
    public JqDocument parse_document_strict_reject() {
        return JqValues.parseDocumentStrict(bytes, DEFAULT_STRICT);
    }

    @Benchmark
    public JqDocument parse_document_strict_trust_unique() {
        return JqValues.parseDocumentStrict(bytes, TRUST_UNIQUE);
    }

    @Benchmark
    public byte[] serialize_document_to_bytes() {
        return preParsedDoc.toJsonBytes();
    }

    @Benchmark
    public void prod_ten_queries_eager(Blackhole bh) {
        JqValue tree = JqValues.parse(prodBytes);
        for (JqProgram p : prodQueries) bh.consume(p.apply(tree));
    }

    @Benchmark
    public void prod_ten_queries_document(Blackhole bh) {
        JqDocument doc = JqValues.parseDocument(prodBytes);
        for (JqProgram p : prodQueries) bh.consume(p.apply(doc));
    }

    @Benchmark
    public void prod_ten_queries_on_demand(Blackhole bh) {
        for (JqProgram p : prodQueries) bh.consume(p.apply(prodBytes));
    }
}
