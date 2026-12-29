package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.value.JqDocument;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.ParseOptions;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Mixed-corpus cycling benchmark for JSON parsing and serialization.
 *
 * <p>Unlike single-file JMH benchmarks, every invocation advances through a
 * pseudo-randomly shuffled pool of 512 distinct, RFC 8259-valid documents (~15 KiB
 * mean) spanning 8 structural and layout archetypes (see {@link MixedCorpusGenerator}):
 * pure compact canonical telemetry, PostgreSQL {@code jsonb::text}-spaced documents,
 * multi-line pretty-printed configs ({@code \n  } and {@code \r\n\t}), escaped and
 * multi-script UTF-8 documents (including escaped/UTF-8 keys and {@code twitter.json}
 * slices), mixed canonical/non-canonical numbers, wide high-cardinality multi-tenant
 * objects (&gt;10K unique keys), real {@code production-upload-14mb.json} slices,
 * and polymorphic API event envelopes.</p>
 *
 * <p>This directly counters the four main single-file microbenchmark distortions:</p>
 * <ol>
 *   <li><b>C2 MDO / uncommon-trap overfitting</b>: layout, escape, UTF-8, key-length,
 *       and root-type branches all stay genuinely warm inside one compilation unit.</li>
 *   <li><b>CPU branch-predictor (TAGE) memorization</b>: 512 distinct shuffled docs
 *       (and unique slab permutations in {@code cold} mode) prevent sequence lock-in.</li>
 *   <li><b>L3 / TLB residency</b>: {@code workingSet=cold} scales to 28 shuffled slabs
 *       (~210 MiB raw JSON; ~550 MiB–1.4 GiB pre-parsed trees), exceeding even 96 MiB
 *       3D V-Cache L3 while keeping the exact same mean document size as {@code warm}.</li>
 *   <li><b>Internal cache warmth</b>: high-cardinality keys and rotating schemas churn
 *       {@code SymbolTable} (4,096 slots) and {@code TapeParser}'s schema cache.</li>
 * </ol>
 *
 * <p>Pre-parsed representations ({@link DocumentState}, {@link EagerState},
 * {@link JacksonState}) live in separate {@code @State} classes so parse-only
 * benchmarks never pay setup time or Old Gen footprint for unused trees.</p>
 *
 * <h3>Running</h3>
 * <pre>
 *   # Default matrix (workingSet = warm, cold)
 *   ./scripts/run-benchmarks.sh MixedCorpusBenchmark
 *
 *   # Fast sanity run
 *   ./scripts/run-benchmarks.sh --quick MixedCorpusBenchmark
 *
 *   # Direct single-file overfitting diagnostic (single vs warm vs cold)
 *   java -jar jjq-benchmark/target/jjq-benchmark-*.jar MixedCorpusBenchmark \
 *     -p workingSet=single,warm,cold -prof perfnorm -prof gc
 *
 *   # Multi-threaded scaling (thread-staggered cursors)
 *   java -jar jjq-benchmark/target/jjq-benchmark-*.jar MixedCorpusBenchmark -t 4
 * </pre>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgs = {"-Xmx4g", "-Xms4g"})
public class MixedCorpusBenchmark {

    private static final ParseOptions DEFAULT_STRICT = ParseOptions.defaults();
    private static final ObjectMapper JACKSON = new ObjectMapper();

    @State(Scope.Benchmark)
    public static class CorpusState {

        /**
         * {@code warm}: 512 shuffled distinct docs (~7.5 MiB raw JSON, L3-warm).
         * {@code cold}: 28 shuffled slabs x 512 distinct buffers (~210 MiB raw JSON, L3-cold).
         * {@code single} (opt-in via {@code -p workingSet=single,warm,cold}): 1 representative
         * ~15 KiB doc repeated every invocation as an overfitting baseline.
         */
        @Param({"warm", "cold"})
        public String workingSet;

        byte[][] payloads;
        int len;

        @Setup(Level.Trial)
        public void setup() throws IOException {
            MixedCorpusGenerator.Corpus corpus = MixedCorpusGenerator.build(workingSet);
            this.payloads = corpus.payloads();
            this.len = this.payloads.length;
        }
    }

    @State(Scope.Thread)
    public static class Cursor {
        private static final AtomicInteger THREAD_SEQ = new AtomicInteger();
        private int idx;

        @Setup(Level.Trial)
        public void setup(CorpusState corpus) {
            int tid = THREAD_SEQ.getAndIncrement();
            this.idx = (int) (((long) tid * corpus.len) / 8) % corpus.len;
        }

        int next(int len) {
            int i = idx;
            int n = i + 1;
            idx = (n == len) ? 0 : n;
            return i;
        }
    }

    @State(Scope.Benchmark)
    public static class DocumentState {
        JqDocument[] docs;
        JqValue[] lazyRoots;

        @Setup(Level.Trial)
        public void setup(CorpusState corpus) {
            int n = corpus.len;
            docs = new JqDocument[n];
            lazyRoots = new JqValue[n];
            for (int i = 0; i < n; i++) {
                JqDocument doc = JqValues.parseDocument(corpus.payloads[i]);
                docs[i] = doc;
                lazyRoots[i] = doc.toLazyJqValue();
            }
        }
    }

    @State(Scope.Benchmark)
    public static class EagerState {
        JqValue[] roots;

        @Setup(Level.Trial)
        public void setup(CorpusState corpus) {
            int n = corpus.len;
            roots = new JqValue[n];
            for (int i = 0; i < n; i++) {
                roots[i] = JqValues.parse(corpus.payloads[i]);
            }
        }
    }

    @State(Scope.Benchmark)
    public static class JacksonState {
        JsonNode[] nodes;

        @Setup(Level.Trial)
        public void setup(CorpusState corpus) {
            int n = corpus.len;
            nodes = new JsonNode[n];
            for (int i = 0; i < n; i++) {
                nodes[i] = JACKSON.readTree(corpus.payloads[i]);
            }
        }
    }

    // ========================================================================
    //  Parse (raw byte[] -> tape / eager tree / Jackson JsonNode)
    // ========================================================================

    @Benchmark
    public JqDocument parse_document_lenient(CorpusState corpus, Cursor cursor) {
        return JqValues.parseDocument(corpus.payloads[cursor.next(corpus.len)]);
    }

    @Benchmark
    public JqDocument parse_document_strict(CorpusState corpus, Cursor cursor) {
        return JqValues.parseDocumentStrict(corpus.payloads[cursor.next(corpus.len)], DEFAULT_STRICT);
    }

    @Benchmark
    public JqValue parse_eager_lenient(CorpusState corpus, Cursor cursor) {
        return JqValues.parse(corpus.payloads[cursor.next(corpus.len)]);
    }

    @Benchmark
    public JqValue parse_eager_strict(CorpusState corpus, Cursor cursor) {
        return JqValues.parseStrict(corpus.payloads[cursor.next(corpus.len)], DEFAULT_STRICT);
    }

    @Benchmark
    public JsonNode parse_jackson_bytes(CorpusState corpus, Cursor cursor) {
        return JACKSON.readTree(corpus.payloads[cursor.next(corpus.len)]);
    }

    // ========================================================================
    //  Serialize (pre-parsed tape / eager tree / Jackson JsonNode -> bytes/String)
    // ========================================================================

    @Benchmark
    public JqValues.SerializedBytes serialize_document_lazyRoot_bytes(
            CorpusState corpus, DocumentState docs, Cursor cursor) {
        return JqValues.serializeToByteOutput(docs.lazyRoots[cursor.next(corpus.len)]);
    }

    @Benchmark
    public byte[] serialize_document_toJsonBytes(
            CorpusState corpus, DocumentState docs, Cursor cursor) {
        return docs.docs[cursor.next(corpus.len)].toJsonBytes();
    }

    @Benchmark
    public JqValues.SerializedBytes serialize_eager_bytes(
            CorpusState corpus, EagerState eager, Cursor cursor) {
        return JqValues.serializeToByteOutput(eager.roots[cursor.next(corpus.len)]);
    }

    @Benchmark
    public String serialize_eager_string(
            CorpusState corpus, EagerState eager, Cursor cursor) {
        return eager.roots[cursor.next(corpus.len)].toJsonString();
    }

    @Benchmark
    public byte[] serialize_jackson_bytes(
            CorpusState corpus, JacksonState jackson, Cursor cursor) {
        return JACKSON.writeValueAsBytes(jackson.nodes[cursor.next(corpus.len)]);
    }

    // ========================================================================
    //  Round-trip (parse raw bytes + serialize canonical compact bytes)
    // ========================================================================

    @Benchmark
    public JqValues.SerializedBytes roundTrip_document_bytes(CorpusState corpus, Cursor cursor) {
        byte[] raw = corpus.payloads[cursor.next(corpus.len)];
        return JqValues.serializeToByteOutput(JqValues.parseDocument(raw).toLazyJqValue());
    }

    @Benchmark
    public JqValues.SerializedBytes roundTrip_eager_bytes(CorpusState corpus, Cursor cursor) {
        byte[] raw = corpus.payloads[cursor.next(corpus.len)];
        return JqValues.serializeToByteOutput(JqValues.parse(raw));
    }
}
