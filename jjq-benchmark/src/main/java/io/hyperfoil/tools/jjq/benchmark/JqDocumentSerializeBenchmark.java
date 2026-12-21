package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.value.JqDocument;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.ParseOptions;
import org.openjdk.jmh.annotations.*;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/**
 * Benchmarks for issue #328: zero-copy compact serialization fast path on
 * {@link JqDocument} and tape-backed {@link JqObject}/{@link io.hyperfoil.tools.jjq.value.JqArray},
 * plus parse-time overhead guards across compact, sparse-dirty, and pretty inputs.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgs = {"-Xmx4g", "-Xms4g"})
@State(Scope.Benchmark)
public class JqDocumentSerializeBenchmark {

    private static final ParseOptions DEFAULT_STRICT = ParseOptions.defaults();

    private byte[] prodBytes;
    private byte[] pureCompactBytes;
    private byte[] pureCompactTrailingNlBytes;
    private byte[] jsonbSpacedBytes;
    private byte[] jsonbSpacedUtf8Bytes;
    private byte[] numbersBytes;
    private byte[] twitterBytes;

    private JqDocument prodDoc;
    private JqValue prodLazyRoot;
    private JqObject prodDerivedWithSubtree;

    private JqDocument pureCompactDoc;
    private JqValue pureCompactLazyRoot;
    private JqValue pureCompactTrailingNlLazyRoot;
    private JqObject pureCompactDerivedWithSubtree;

    private JqValue jsonbSpacedLazyRoot;
    private JqValue jsonbSpacedSmallSubtree;
    private JqValue jsonbSpacedUtf8LazyRoot;
    private JqValue jsonbSpacedNumbersLazyRoot;

    private JqValue numbersLazyRoot;
    private JqValue twitterLazyRoot;

    private CountingOutputStream sink;

    private static final class CountingOutputStream extends OutputStream {
        long count;

        @Override
        public void write(int b) {
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) {
            count += len;
        }
    }

    @Setup(Level.Trial)
    public void setup() throws IOException {
        prodBytes = loadResource("benchmark-data/production-upload-14mb.json");
        numbersBytes = loadResource("benchmark-data/numbers-1mb.json");
        twitterBytes = loadResource("benchmark-data/twitter.json");

        // Pure canonical compact 14 MB document (replace the 30 >=1e7 decimals
        // in production-upload-14mb.json with <1e7 canonical decimals so every
        // single token is canonical, matching clean compact uploads).
        String prodText = new String(prodBytes, java.nio.charset.StandardCharsets.UTF_8);
        String pureText = prodText.replaceAll("(?<=[:\\[,])(-?)\\d{8,}(\\.\\d+)(?=[,}\\]])", "$1123456$2");
        pureCompactBytes = pureText.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        pureCompactTrailingNlBytes = Arrays.copyOf(pureCompactBytes, pureCompactBytes.length + 1);
        pureCompactTrailingNlBytes[pureCompactBytes.length] = '\n';

        prodDoc = JqValues.parseDocument(prodBytes);
        prodLazyRoot = prodDoc.toLazyJqValue();
        JqValue prodSubtree = ((JqObject) prodLazyRoot).get("autobench_workload");
        prodDerivedWithSubtree = JqObject.builder()
                .put("id", JqString.of("run-42"))
                .put("workload", prodSubtree)
                .build();

        pureCompactDoc = JqValues.parseDocument(pureCompactBytes);
        pureCompactLazyRoot = pureCompactDoc.toLazyJqValue();
        pureCompactTrailingNlLazyRoot = JqValues.parseDocument(pureCompactTrailingNlBytes).toLazyJqValue();
        JqValue pureSubtree = ((JqObject) pureCompactLazyRoot).get("autobench_workload");
        pureCompactDerivedWithSubtree = JqObject.builder()
                .put("id", JqString.of("run-42"))
                .put("workload", pureSubtree)
                .build();

        numbersLazyRoot = JqValues.parseDocument(numbersBytes).toLazyJqValue();
        twitterLazyRoot = JqValues.parseDocument(twitterBytes).toLazyJqValue();

        // PostgreSQL jsonb::text spacing (": " and ", " outside strings, compactLayout == false)
        String jsonbSpacedText = addJsonbSpacing(prodText);
        jsonbSpacedBytes = jsonbSpacedText.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        jsonbSpacedLazyRoot = JqValues.parseDocument(jsonbSpacedBytes).toLazyJqValue();
        jsonbSpacedSmallSubtree = ((JqObject) jsonbSpacedLazyRoot).get("rhivos_config");

        // Same jsonb-spaced payload with a valid non-ASCII UTF-8 value near the front
        // (baseline isAllPrintableAscii returns false; parse-time #332 scanCleanKey keeps KEYS_CLEAN).
        String jsonbSpacedUtf8Text = jsonbSpacedText.replaceFirst("\"ci-user\"", "\"ci-caf\u00e9\"");
        jsonbSpacedUtf8Bytes = jsonbSpacedUtf8Text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        jsonbSpacedUtf8LazyRoot = JqValues.parseDocument(jsonbSpacedUtf8Bytes).toLazyJqValue();

        // Non-compact jsonb-spaced numbers-1mb (dense arrays & objects of integers/floats)
        String numbersText = new String(numbersBytes, java.nio.charset.StandardCharsets.UTF_8);
        byte[] jsonbSpacedNumbersBytes = addJsonbSpacing(numbersText).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        jsonbSpacedNumbersLazyRoot = JqValues.parseDocument(jsonbSpacedNumbersBytes).toLazyJqValue();

        sink = new CountingOutputStream();
    }

    private static String addJsonbSpacing(String compact) {
        StringBuilder sb = new StringBuilder(compact.length() + (compact.length() >>> 3));
        boolean inStr = false;
        boolean esc = false;
        for (int i = 0; i < compact.length(); i++) {
            char c = compact.charAt(i);
            sb.append(c);
            if (inStr) {
                if (esc) {
                    esc = false;
                } else if (c == '\\') {
                    esc = true;
                } else if (c == '"') {
                    inStr = false;
                }
            } else {
                if (c == '"') {
                    inStr = true;
                } else if (c == ':' || c == ',') {
                    sb.append(' ');
                }
            }
        }
        return sb.toString();
    }

    private static byte[] loadResource(String path) throws IOException {
        try (InputStream in = JqDocumentSerializeBenchmark.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) throw new IOException("Missing resource: " + path);
            return in.readAllBytes();
        }
    }

    // --- Real-world 14 MB production upload (compact layout, 30 >=1e7 decimals) ---

    @Benchmark
    public JqDocument parse_prod14mb_lenient() {
        return JqValues.parseDocument(prodBytes);
    }

    @Benchmark
    public JqDocument parse_prod14mb_strict() {
        return JqValues.parseDocumentStrict(prodBytes, DEFAULT_STRICT);
    }

    @Benchmark
    public JqValues.SerializedBytes serializeToByteOutput_prod14mb_lazyRoot() {
        return JqValues.serializeToByteOutput(prodLazyRoot);
    }

    @Benchmark
    public byte[] toJsonBytes_prod14mb() {
        return prodDoc.toJsonBytes();
    }

    @Benchmark
    public long writeTo_prod14mb() throws IOException {
        sink.count = 0;
        prodDoc.writeTo(sink);
        return sink.count;
    }

    @Benchmark
    public JqValues.SerializedBytes serialize_prod14mb_subtree_embedded() {
        return JqValues.serializeToByteOutput(prodDerivedWithSubtree);
    }

    @Benchmark
    public JqValues.SerializedBytes parseAndSerializeToByteOutput_prod14mb() {
        return JqValues.serializeToByteOutput(JqValues.parseDocument(prodBytes).toLazyJqValue());
    }

    // --- Pure compact canonical 14 MB (0 dirty tokens) ---

    @Benchmark
    public JqDocument parse_pureCompact14mb_lenient() {
        return JqValues.parseDocument(pureCompactBytes);
    }

    @Benchmark
    public JqValues.SerializedBytes serializeToByteOutput_pureCompact14mb_lazyRoot() {
        return JqValues.serializeToByteOutput(pureCompactLazyRoot);
    }

    @Benchmark
    public JqValues.SerializedBytes serializeToByteOutput_pureCompact14mb_trailingNl() {
        return JqValues.serializeToByteOutput(pureCompactTrailingNlLazyRoot);
    }

    @Benchmark
    public byte[] toJsonBytes_pureCompact14mb() {
        return pureCompactDoc.toJsonBytes();
    }

    @Benchmark
    public long writeTo_pureCompact14mb() throws IOException {
        sink.count = 0;
        pureCompactDoc.writeTo(sink);
        return sink.count;
    }

    @Benchmark
    public JqValues.SerializedBytes serialize_pureCompact14mb_subtree_embedded() {
        return JqValues.serializeToByteOutput(pureCompactDerivedWithSubtree);
    }

    @Benchmark
    public JqValues.SerializedBytes parseAndSerializeToByteOutput_pureCompact14mb() {
        return JqValues.serializeToByteOutput(JqValues.parseDocument(pureCompactBytes).toLazyJqValue());
    }

    // --- Sparse non-canonical compact 1 MB (1,580 .0 numbers) ---

    @Benchmark
    public JqDocument parse_numbers1mb_lenient() {
        return JqValues.parseDocument(numbersBytes);
    }

    @Benchmark
    public JqValues.SerializedBytes serializeToByteOutput_numbers1mb_lazyRoot() {
        return JqValues.serializeToByteOutput(numbersLazyRoot);
    }

    // --- Non-compact PostgreSQL jsonb-spaced 14 MB (issue #330) ---

    @Benchmark
    public JqValues.SerializedBytes serializeToByteOutput_jsonbSpaced14mb_lazyRoot() {
        return JqValues.serializeToByteOutput(jsonbSpacedLazyRoot);
    }

    @Benchmark
    public JqValues.SerializedBytes parseAndSerializeToByteOutput_jsonbSpaced14mb() {
        return JqValues.serializeToByteOutput(JqValues.parseDocument(jsonbSpacedBytes).toLazyJqValue());
    }

    @Benchmark
    public JqValues.SerializedBytes serialize_jsonbSpaced14mb_smallSubtree() {
        return JqValues.serializeToByteOutput(jsonbSpacedSmallSubtree);
    }

    @Benchmark
    public JqValues.SerializedBytes serializeToByteOutput_jsonbSpacedUtf8_14mb_lazyRoot() {
        return JqValues.serializeToByteOutput(jsonbSpacedUtf8LazyRoot);
    }

    @Benchmark
    public JqValues.SerializedBytes serializeToByteOutput_jsonbSpacedNumbers1mb_lazyRoot() {
        return JqValues.serializeToByteOutput(jsonbSpacedNumbersLazyRoot);
    }

    // --- Non-compact pretty-printed control (twitter.json) ---

    @Benchmark
    public JqDocument parse_twitterPretty_lenient() {
        return JqValues.parseDocument(twitterBytes);
    }

    @Benchmark
    public JqValues.SerializedBytes serializeToByteOutput_twitterPretty_lazyRoot() {
        return JqValues.serializeToByteOutput(twitterLazyRoot);
    }
}
