package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.JqProgram;
import io.hyperfoil.tools.jjq.value.JqDocument;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

/**
 * General jq query benchmarks for tape-backed lazy evaluation of
 * {@link JqProgram#apply(JqDocument)} (issue #315).
 *
 * <p>Each file runs a query set covering {@code group_by}, {@code map} +
 * arithmetic, string interpolation, {@code sort_by}, and multi-condition
 * {@code select}/object construction. The benchmark compares:</p>
 * <ul>
 *   <li>{@code general_queries_document}: pre-parsed {@link JqDocument}, new
 *       tape-backed lazy container path</li>
 *   <li>{@code general_queries_document_materialize}: pre-parsed document with
 *       the old behavior ({@code apply(doc.toJqValue())}, full tree per call)</li>
 *   <li>{@code general_queries_eager}: pre-parsed {@link JqValue} tree</li>
 *   <li>{@code general_queries_bytes}: repeated {@code apply(byte[])} (parse +
 *       query per call) for comparison</li>
 * </ul>
 *
 * <h3>Running</h3>
 * <pre>
 *   ./scripts/run-benchmarks.sh JqDocumentGeneralQueryBenchmark
 * </pre>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 4, time = 1)
@Fork(value = 2, jvmArgs = {"-Xmx4g", "-Xms4g"})
@State(Scope.Benchmark)
public class JqDocumentGeneralQueryBenchmark {

    @Param({"twitter.json", "numbers-1mb.json", "production-upload-14mb.json"})
    public String file;

    private byte[] bytes;
    private JqDocument doc;
    private JqValue eagerTree;
    private JqProgram[] queries;

    @Setup(Level.Trial)
    public void setup() throws IOException {
        bytes = loadResource("benchmark-data/" + file);
        doc = JqValues.parseDocument(bytes);
        eagerTree = JqValues.parse(bytes);
        String[] exprs;
        if (file.equals("twitter.json")) {
            exprs = new String[]{
                    ".statuses | group_by(.user.lang) | map({lang: .[0].user.lang, n: length})",
                    ".statuses | map(.retweet_count + 1) | add",
                    ".statuses | map(\"\\(.user.screen_name): \\(.retweet_count)\") | .[0:2]",
                    ".statuses | sort_by(.user.followers_count) | .[0:3] | map(.id)",
                    ".statuses[] | select(.user.lang == \"en\" and .retweet_count > 0) | {id, lang: .user.lang}"
            };
        } else if (file.equals("numbers-1mb.json")) {
            exprs = new String[]{
                    "group_by(.err) | map({err: .[0].err, n: length})",
                    "map(.cpu * 2 + 1) | add",
                    "map(\"\\(.ts):\\(.cpu)\") | .[0:2]",
                    "sort_by(.lat) | .[0:3] | map(.ts)",
                    ".[] | select(.err > 0 and .cpu >= 50) | {ts, cpu}"
            };
        } else {
            exprs = new String[]{
                    ".autobench_workload.data[0].pcp_time_series | group_by(.[\"hinv.ncpu\"]) | map({k: .[0][\"hinv.ncpu\"], n: length})",
                    ".autobench_workload.data[0].pcp_time_series | map(.[\"mem.util.used\"] | tonumber? // 0) | add",
                    ".stressng_workload.data | map({id: .sample_uuid, n: (.pcp_time_series | length), label: \"job-\\(.sample_uuid)\"})",
                    ".autobench_workload.data[0].pcp_time_series | sort_by(.Time) | .[0].Time",
                    "select(.user != null and .run_id == \"benchmark-run\" and (.description | length) > 0) | {user, run_id}"
            };
        }
        queries = new JqProgram[exprs.length];
        for (int i = 0; i < exprs.length; i++) {
            queries[i] = JqProgram.compile(exprs[i]);
        }
    }

    private static byte[] loadResource(String path) throws IOException {
        try (InputStream in = JqDocumentGeneralQueryBenchmark.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) throw new IOException("Missing resource: " + path);
            return in.readAllBytes();
        }
    }

    /** New tape-backed lazy container execution on a pre-parsed JqDocument. */
    @Benchmark
    public void general_queries_document(Blackhole bh) {
        for (JqProgram p : queries) bh.consume(p.apply(doc));
    }

    /** Old behavior: full tree materialization on every apply(JqDocument). */
    @Benchmark
    public void general_queries_document_materialize(Blackhole bh) {
        for (JqProgram p : queries) bh.consume(p.apply(doc.toJqValue()));
    }

    /** Pre-parsed eager JqValue tree execution. */
    @Benchmark
    public void general_queries_eager(Blackhole bh) {
        for (JqProgram p : queries) bh.consume(p.apply(eagerTree));
    }

    /** Repeated parse + general query from UTF-8 bytes for comparison. */
    @Benchmark
    public void general_queries_bytes(Blackhole bh) {
        for (JqProgram p : queries) bh.consume(p.apply(bytes));
    }
}
