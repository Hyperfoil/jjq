package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.value.*;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Benchmarks for long-key interning, L1 intern cache geometry, and hoisted
 * {@code internL1()} across {@link JqDocument} / {@link JqObject} tape reads
 * (issue #333).
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgs = {"-Xmx4g", "-Xms4g"})
@State(Scope.Benchmark)
public class KeyInternBenchmark {

    private byte[] prodBytes;
    private JqDocument prodDoc;
    private JqObject[] pcpLazyObjects;

    // Wide 1,024-key telemetry buffers split by key length bucket
    private byte[] buf17to24;
    private int[] off17to24;
    private int[] end17to24;

    private byte[] buf25to32;
    private int[] off25to32;
    private int[] end25to32;

    private byte[] buf33to48;
    private int[] off33to48;
    private int[] end33to48;

    // Small 64-key short-name control (<= 8 bytes)
    private byte[] bufShort8;
    private int[] offShort8;
    private int[] endShort8;

    @Setup(Level.Trial)
    public void setup() throws IOException {
        prodBytes = loadResource("benchmark-data/production-upload-14mb.json");
        prodDoc = JqValues.parseDocument(prodBytes);

        // Collect all lazy pcp_time_series JqObjects from the 14 MB production upload
        List<JqObject> pcp = new ArrayList<>();
        JqObject root = (JqObject) prodDoc.toLazyJqValue();
        for (Map.Entry<String, JqValue> top : root.objectValue().entrySet()) {
            if (top.getValue() instanceof JqObject wl && wl.get("data") instanceof JqArray dataArr) {
                for (int i = 0; i < dataArr.size(); i++) {
                    if (dataArr.get(i) instanceof JqObject run
                            && run.get("pcp_time_series") instanceof JqArray ts) {
                        for (int j = 0; j < ts.size(); j++) {
                            if (ts.get(j) instanceof JqObject sample) {
                                pcp.add(sample);
                            }
                        }
                    }
                }
            }
        }
        pcpLazyObjects = pcp.toArray(new JqObject[0]);

        // Build 1,024 distinct dotted metric keys in each length bucket (forces L1 pressure
        // representative of wide telemetry / h5m schemas)
        PackedKeys k17 = packKeys(1024, i -> String.format("mem.util.used[%05d]", i)); // 20 B (17..24)
        buf17to24 = k17.buf; off17to24 = k17.off; end17to24 = k17.end;

        PackedKeys k25 = packKeys(1024, i -> String.format("kernel.percpu.cpu.user[c%04d]", i)); // 29 B (25..32)
        buf25to32 = k25.buf; off25to32 = k25.off; end25to32 = k25.end;

        PackedKeys k33 = packKeys(1024, i -> String.format("disk.dev.read_bytes.total[nvme%04d.p1]", i)); // 38 B (33..48)
        buf33to48 = k33.buf; off33to48 = k33.off; end33to48 = k33.end;

        PackedKeys kShort = packKeys(64, i -> String.format("k_%03d", i)); // 5 B (<= 8)
        bufShort8 = kShort.buf; offShort8 = kShort.off; endShort8 = kShort.end;
    }

    private record PackedKeys(byte[] buf, int[] off, int[] end) {}

    private static PackedKeys packKeys(int count, java.util.function.IntFunction<String> gen) {
        int[] off = new int[count];
        int[] end = new int[count];
        byte[][] parts = new byte[count][];
        int total = 0;
        for (int i = 0; i < count; i++) {
            parts[i] = gen.apply(i).getBytes(StandardCharsets.UTF_8);
            off[i] = total;
            total += parts[i].length;
            end[i] = total;
            total++; // separator byte so adjacent keys don't alias
        }
        byte[] buf = new byte[total + 8];
        for (int i = 0; i < count; i++) {
            System.arraycopy(parts[i], 0, buf, off[i], parts[i].length);
        }
        return new PackedKeys(buf, off, end);
    }

    private static byte[] loadResource(String path) throws IOException {
        try (InputStream in = KeyInternBenchmark.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) throw new IOException("Missing resource: " + path);
            return in.readAllBytes();
        }
    }

    // --- Full 14 MB JqDocument materialization & eager parse ---

    @Benchmark
    public JqValue materialize_prod14mb() {
        return prodDoc.toJqValue();
    }

    @Benchmark
    public JqValue eager_parse_prod14mb() {
        return JqValues.parse(prodBytes);
    }

    // --- Lazy tape-backed JqObject key iteration on real PCP metric objects ---

    @Benchmark
    public int lazy_forEach_pcpSeries() {
        int[] acc = {0};
        for (JqObject obj : pcpLazyObjects) {
            obj.forEach((k, v) -> acc[0] += k.length());
        }
        return acc[0];
    }

    @Benchmark
    public int lazy_entrySet_pcpSeries() {
        int acc = 0;
        for (JqObject obj : pcpLazyObjects) {
            for (Map.Entry<String, JqValue> e : obj.objectValue().entrySet()) {
                acc += e.getKey().length();
            }
        }
        return acc;
    }

    @Benchmark
    public int lazy_keySet_pcpSeries() {
        int acc = 0;
        for (JqObject obj : pcpLazyObjects) {
            for (String k : obj.objectValue().keySet()) {
                acc += k.length();
            }
        }
        return acc;
    }

    @Benchmark
    public int lazy_keyAt_pcpSeries() {
        int acc = 0;
        for (JqObject obj : pcpLazyObjects) {
            int n = obj.size();
            for (int i = 0; i < n; i++) {
                acc += obj.keyAt(i).length();
            }
        }
        return acc;
    }

    // --- Isolated wide-schema (1,024 keys) internFieldName by key length bucket ---

    @Benchmark
    public void internBytes_wide1024_17to24(Blackhole bh) {
        byte[] d = buf17to24;
        int[] o = off17to24;
        int[] e = end17to24;
        for (int i = 0; i < o.length; i++) {
            bh.consume(JqValues.internFieldName(d, o[i], e[i]));
        }
    }

    @Benchmark
    public void internBytes_wide1024_25to32(Blackhole bh) {
        byte[] d = buf25to32;
        int[] o = off25to32;
        int[] e = end25to32;
        for (int i = 0; i < o.length; i++) {
            bh.consume(JqValues.internFieldName(d, o[i], e[i]));
        }
    }

    @Benchmark
    public void internBytes_wide1024_33to48(Blackhole bh) {
        byte[] d = buf33to48;
        int[] o = off33to48;
        int[] e = end33to48;
        for (int i = 0; i < o.length; i++) {
            bh.consume(JqValues.internFieldName(d, o[i], e[i]));
        }
    }

    @Benchmark
    public void internBytes_short64_len5(Blackhole bh) {
        byte[] d = bufShort8;
        int[] o = offShort8;
        int[] e = endShort8;
        for (int r = 0; r < 16; r++) {
            for (int i = 0; i < o.length; i++) {
                bh.consume(JqValues.internFieldName(d, o[i], e[i]));
            }
        }
    }
}
