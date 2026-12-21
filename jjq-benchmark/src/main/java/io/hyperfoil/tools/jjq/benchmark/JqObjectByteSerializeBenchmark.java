package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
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

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Benchmarks {@link JqObject#appendToBytes} / {@link JqValues#serializeToByteOutput}
 * across the issue #327 serialization workloads:
 * <ul>
 *   <li>{@code sharedKeys_pcp127x500}: 500 homogeneous 127-key telemetry objects sharing one {@code String[] keys}</li>
 *   <li>{@code nestedSharedKeys}: 250 elements with nested {@code meta} and {@code metrics} sub-objects sharing keys</li>
 *   <li>{@code wideKeys2000_interned}: 2,000 distinct interned keys across fresh {@code String[]} objects (tests {@code JSON_KEY_SLOTS} collisions &amp; multi-thread contention)</li>
 *   <li>{@code wideKeys2000_nonInterned}: same 2,000 keys as fresh non-interned {@code String} copies (GraalJS/application {@code ofArrays} pattern)</li>
 *   <li>{@code smallSingleObject}: 1 small 5-field object (regression guard)</li>
 * </ul>
 *
 * <p>Run with {@code -t 1} for single-threaded latency and {@code -t 4} for
 * 4-worker contention matching Horreum/h5m Hibernate BYTEA persistence.</p>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgs = {"-Xms1g", "-Xmx1g"})
@State(Scope.Benchmark)
public class JqObjectByteSerializeBenchmark {

    private JqValue sharedPcp;
    private JqValue nestedShared;
    private JqValue wide2000Interned;
    private JqValue wide2000NonInterned;
    private JqValue smallObject;
    private JqValue prod14mbEager;
    private JqValue prod14mbUncached;
    private JqValue wideStrings2000Deferred;
    private JqValue deferredStringArrayMixed;

    @Setup(Level.Trial)
    public void setup() throws IOException {
        // 1. 500 homogeneous 127-key objects parsed from bytes (shares String[] keys)
        StringBuilder pcp = new StringBuilder(1 << 20);
        pcp.append('[');
        for (int row = 0; row < 500; row++) {
            if (row > 0) pcp.append(',');
            pcp.append('{');
            for (int k = 0; k < 127; k++) {
                if (k > 0) pcp.append(',');
                pcp.append("\"pcp.metric.subsystem_").append(k / 10)
                        .append(".counter_").append(k).append("\":")
                        .append(row * 127 + k);
            }
            pcp.append('}');
        }
        pcp.append(']');
        sharedPcp = JqValues.parse(pcp.toString().getBytes(StandardCharsets.UTF_8));

        // 2. 250 elements with nested outer + meta + metrics objects (3 distinct shared String[])
        StringBuilder nested = new StringBuilder(1 << 19);
        nested.append('[');
        for (int row = 0; row < 250; row++) {
            if (row > 0) nested.append(',');
            nested.append("{\"id\":").append(row)
                    .append(",\"meta\":{\"host\":\"worker-").append(row % 8)
                    .append("\",\"region\":\"us-east\",\"arch\":\"x86_64\",\"kernel\":\"6.12\"}")
                    .append(",\"metrics\":{\"cpu_user\":").append(row * 0.5)
                    .append(",\"cpu_sys\":").append(row * 0.25)
                    .append(",\"mem_used\":").append(1024 + row)
                    .append(",\"io_read\":").append(row * 16)
                    .append(",\"io_write\":").append(row * 8)
                    .append(",\"net_rx\":").append(row * 32)
                    .append(",\"net_tx\":").append(row * 24)
                    .append("}}");
        }
        nested.append(']');
        nestedShared = JqValues.parse(nested.toString().getBytes(StandardCharsets.UTF_8));

        // 3 & 4. 2,000 distinct metric keys spread across 20 objects x 100 keys (distinct String[] per object)
        JqValue[] internedObjs = new JqValue[20];
        JqValue[] nonInternedObjs = new JqValue[20];
        for (int o = 0; o < 20; o++) {
            String[] internedKeys = new String[100];
            String[] nonInternedKeys = new String[100];
            JqValue[] vals = new JqValue[100];
            for (int k = 0; k < 100; k++) {
                int id = o * 100 + k;
                String raw = "telemetry.node_" + (id / 50) + ".metric_" + id;
                internedKeys[k] = JqValues.internFieldName(raw);
                nonInternedKeys[k] = new String(raw.toCharArray());
                vals[k] = JqNumber.of(id);
            }
            internedObjs[o] = JqObject.ofArrays(internedKeys, vals, 100);
            nonInternedObjs[o] = JqObject.ofArrays(nonInternedKeys, vals, 100);
        }
        wide2000Interned = JqArray.ofTrusted(internedObjs);
        wide2000NonInterned = JqArray.ofTrusted(nonInternedObjs);

        // 5. Small single 5-field object (regression guard)
        smallObject = JqValues.parse(
                "{\"id\":42,\"name\":\"hero\",\"level\":99,\"active\":true,\"tag\":\"fast\"}"
                        .getBytes(StandardCharsets.UTF_8));

        // 6. Real-world 14 MB production upload parsed eagerly (327K clean deferred JqStrings + 24K empty)
        byte[] prodBytes;
        try (InputStream in = JqObjectByteSerializeBenchmark.class.getClassLoader()
                .getResourceAsStream("benchmark-data/production-upload-14mb.json")) {
            if (in == null) throw new IOException("Missing production-upload-14mb.json");
            prodBytes = in.readAllBytes();
        }
        prod14mbEager = JqValues.parse(prodBytes);
        prod14mbUncached = cloneWithDistinctKeyArrays(prod14mbEager);

        // 7. 20 distinct-key objects x 100 keys with 4..16 B deferred clean JqString values (appendUncachedToBytes)
        StringBuilder wsBuf = new StringBuilder(1 << 16);
        wsBuf.append('[');
        for (int o = 0; o < 20; o++) {
            if (o > 0) wsBuf.append(',');
            wsBuf.append('{');
            for (int k = 0; k < 100; k++) {
                if (k > 0) wsBuf.append(',');
                int id = o * 100 + k;
                wsBuf.append("\"telemetry.node_").append(id / 50).append(".str_").append(id).append("\":\"");
                int len = 4 + (k % 13); // 4..16 bytes
                for (int c = 0; c < len; c++) wsBuf.append((char) ('a' + ((id + c) % 26)));
                wsBuf.append('"');
            }
            wsBuf.append('}');
        }
        wsBuf.append(']');
        wideStrings2000Deferred = JqValues.parse(wsBuf.toString().getBytes(StandardCharsets.UTF_8));

        // 8. Array of 10,000 clean deferred JqStrings spanning 0..80 bytes
        int[] lens = {0, 1, 3, 4, 7, 8, 10, 12, 16, 24, 40, 80};
        StringBuilder saBuf = new StringBuilder(1 << 19);
        saBuf.append('[');
        for (int i = 0; i < 10_000; i++) {
            if (i > 0) saBuf.append(',');
            saBuf.append('"');
            int len = lens[i % lens.length];
            for (int c = 0; c < len; c++) saBuf.append((char) ('a' + ((i + c) % 26)));
            saBuf.append('"');
        }
        saBuf.append(']');
        deferredStringArrayMixed = JqValues.parse(saBuf.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static JqValue cloneWithDistinctKeyArrays(JqValue v) {
        if (v instanceof JqObject obj) {
            int n = obj.size();
            if (n == 0) return JqObject.EMPTY;
            String[] keys = new String[n];
            JqValue[] vals = new JqValue[n];
            for (int i = 0; i < n; i++) {
                keys[i] = obj.keyAt(i);
                vals[i] = cloneWithDistinctKeyArrays(obj.valueAt(i));
            }
            return JqObject.ofArrays(keys, vals, n);
        }
        if (v instanceof JqArray arr) {
            int n = arr.size();
            if (n == 0) return JqArray.EMPTY;
            JqValue[] elems = new JqValue[n];
            for (int i = 0; i < n; i++) {
                elems[i] = cloneWithDistinctKeyArrays(arr.elementAt(i));
            }
            return JqArray.ofTrusted(elems);
        }
        return v;
    }

    @Benchmark
    public JqValues.SerializedBytes sharedKeys_pcp127x500() {
        return JqValues.serializeToByteOutput(sharedPcp);
    }

    @Benchmark
    public JqValues.SerializedBytes nestedSharedKeys() {
        return JqValues.serializeToByteOutput(nestedShared);
    }

    @Benchmark
    public JqValues.SerializedBytes wideKeys2000_interned() {
        return JqValues.serializeToByteOutput(wide2000Interned);
    }

    @Benchmark
    public JqValues.SerializedBytes wideKeys2000_nonInterned() {
        return JqValues.serializeToByteOutput(wide2000NonInterned);
    }

    @Benchmark
    public JqValues.SerializedBytes smallSingleObject() {
        return JqValues.serializeToByteOutput(smallObject);
    }

    @Benchmark
    public JqValues.SerializedBytes prod14mb_eager_serialize() {
        return JqValues.serializeToByteOutput(prod14mbEager);
    }

    @Benchmark
    public JqValues.SerializedBytes prod14mb_uncached_serialize() {
        return JqValues.serializeToByteOutput(prod14mbUncached);
    }

    @Benchmark
    public JqValues.SerializedBytes wideStrings2000_deferred() {
        return JqValues.serializeToByteOutput(wideStrings2000Deferred);
    }

    @Benchmark
    public JqValues.SerializedBytes deferredStringArray_mixed() {
        return JqValues.serializeToByteOutput(deferredStringArrayMixed);
    }
}
