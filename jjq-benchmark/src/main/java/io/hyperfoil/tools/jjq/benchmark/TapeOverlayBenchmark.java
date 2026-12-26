package io.hyperfoil.tools.jjq.benchmark;

import io.hyperfoil.tools.jjq.value.*;
import org.openjdk.jmh.annotations.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Benchmarks comparing full array-backed rebuild ({@code keyAt}/{@code valueAt} +
 * {@link JqObject#ofArrays}) against tape-preserving {@link JqObject#withOverlay}
 * and {@link JqObject#with} on real 50–127-key {@code pcp_time_series} objects
 * from {@code production-upload-14mb.json} (issue #334).
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgs = {"-Xmx4g", "-Xms4g"})
@State(Scope.Benchmark)
public class TapeOverlayBenchmark {

    private JqObject[] compactPcpObjects;
    private JqObject[] jsonbSpacedPcpObjects;
    private JqObject compactRoot;

    // Interned overlay keys (matching ProxyJqObject.putMember)
    private String kElapsed;
    private String kUuid;
    private String kOverrideKey;
    private Set<String> removeOneSet;
    private JqValue vUuid;

    @Setup(Level.Trial)
    public void setup() throws IOException {
        byte[] compactBytes = loadResource("benchmark-data/production-upload-14mb.json");
        JqDocument compactDoc = JqValues.parseDocument(compactBytes);
        compactRoot = (JqObject) compactDoc.toLazyJqValue();
        compactPcpObjects = collectPcpObjects(compactRoot);

        // Build PostgreSQL jsonb::text-spaced variant (spaces after ':' and ',')
        byte[] spacedBytes = toJsonbSpaced(compactBytes);
        JqDocument spacedDoc = JqValues.parseDocument(spacedBytes);
        jsonbSpacedPcpObjects = collectPcpObjects((JqObject) spacedDoc.toLazyJqValue());

        kElapsed = JqValues.internFieldName("elapsed_time");
        kUuid = JqValues.internFieldName("uuid");
        vUuid = JqString.of("550e8400-e29b-41d4-a716-446655440000");

        // Pick two keys present on the first PCP sample for override / removal tests
        JqObject first = compactPcpObjects[0];
        kOverrideKey = JqValues.internFieldName(first.keyAt(0));
        removeOneSet = Set.of(JqValues.internFieldName(first.keyAt(first.size() - 1)));
    }

    private static JqObject[] collectPcpObjects(JqObject root) {
        List<JqObject> pcp = new ArrayList<>();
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
        return pcp.toArray(new JqObject[0]);
    }

    private static byte[] toJsonbSpaced(byte[] compact) {
        ByteOutput out = new ByteOutput(compact.length + (compact.length >>> 2));
        boolean inString = false;
        boolean escape = false;
        for (byte b : compact) {
            out.writeByte(b);
            if (inString) {
                if (escape) escape = false;
                else if (b == '\\') escape = true;
                else if (b == '"') inString = false;
            } else {
                if (b == '"') inString = true;
                else if (b == ':' || b == ',') out.writeByte(' ');
            }
        }
        return out.toByteArray();
    }

    private static byte[] loadResource(String path) throws IOException {
        try (InputStream in = TapeOverlayBenchmark.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) throw new IOException("Missing resource: " + path);
            return in.readAllBytes();
        }
    }

    /** Legacy ProxyJqObject.getJqObject() pattern: full keyAt/valueAt rebuild via ofArrays. */
    private static JqObject rebuildAdd2(JqObject original, String k1, JqValue v1, String k2, JqValue v2) {
        int n = original.size();
        String[] ks = new String[n + 2];
        JqValue[] vs = new JqValue[n + 2];
        for (int i = 0; i < n; i++) {
            ks[i] = original.keyAt(i);
            vs[i] = original.valueAt(i);
        }
        ks[n] = k1;
        vs[n] = v1;
        ks[n + 1] = k2;
        vs[n + 1] = v2;
        return JqObject.ofArrays(ks, vs, n + 2);
    }

    /** Legacy rebuild with 1 override, 1 removal, and 2 additions. */
    private static JqObject rebuildMixed(JqObject original, String ovKey, JqValue ovVal,
                                         Set<String> removed, String add1, JqValue v1, String add2, JqValue v2) {
        int n = original.size();
        String[] ks = new String[n + 2];
        JqValue[] vs = new JqValue[n + 2];
        int pos = 0;
        boolean matchedOv = false;
        for (int i = 0; i < n; i++) {
            String k = original.keyAt(i);
            if (removed.contains(k)) continue;
            ks[pos] = k;
            if (k == ovKey || k.equals(ovKey)) {
                vs[pos] = ovVal;
                matchedOv = true;
            } else {
                vs[pos] = original.valueAt(i);
            }
            pos++;
        }
        if (!matchedOv) {
            ks[pos] = ovKey;
            vs[pos] = ovVal;
            pos++;
        }
        ks[pos] = add1;
        vs[pos] = v1;
        pos++;
        ks[pos] = add2;
        vs[pos] = v2;
        pos++;
        return JqObject.ofArrays(ks, vs, pos);
    }

    // --- 1. Compact tape: pure additions (elapsed_time + uuid) — primary h5m hot path ---

    @Benchmark
    public int compact_add2_rebuild_only() {
        JqObject[] objs = compactPcpObjects;
        int acc = 0;
        for (int i = 0; i < objs.length; i++) {
            acc += rebuildAdd2(objs[i], kElapsed, JqNumber.of(i * 1.5), kUuid, vUuid).size();
        }
        return acc;
    }

    @Benchmark
    public int compact_add2_overlay_only() {
        JqObject[] objs = compactPcpObjects;
        String[] ovKeys = {kElapsed, kUuid};
        JqValue[] ovVals = {null, vUuid};
        int acc = 0;
        for (int i = 0; i < objs.length; i++) {
            ovVals[0] = JqNumber.of(i * 1.5);
            acc += objs[i].withOverlay(ovKeys, ovVals, 2, null).size();
        }
        return acc;
    }

    @Benchmark
    public int compact_add2_rebuild_and_serialize() {
        JqObject[] objs = compactPcpObjects;
        JqValue[] out = new JqValue[objs.length];
        for (int i = 0; i < objs.length; i++) {
            out[i] = rebuildAdd2(objs[i], kElapsed, JqNumber.of(i * 1.5), kUuid, vUuid);
        }
        return JqValues.serializeToByteOutput(JqArray.ofTrusted(out)).length();
    }

    @Benchmark
    public int compact_add2_overlay_and_serialize() {
        JqObject[] objs = compactPcpObjects;
        String[] ovKeys = {kElapsed, kUuid};
        JqValue[] ovVals = {null, vUuid};
        JqValue[] out = new JqValue[objs.length];
        for (int i = 0; i < objs.length; i++) {
            ovVals[0] = JqNumber.of(i * 1.5);
            out[i] = objs[i].withOverlay(ovKeys, ovVals, 2, null);
        }
        return JqValues.serializeToByteOutput(JqArray.ofTrusted(out)).length();
    }

    @Benchmark
    public int compact_add2_withChained_and_serialize() {
        JqObject[] objs = compactPcpObjects;
        JqValue[] out = new JqValue[objs.length];
        for (int i = 0; i < objs.length; i++) {
            out[i] = objs[i].with(kElapsed, JqNumber.of(i * 1.5)).with(kUuid, vUuid);
        }
        return JqValues.serializeToByteOutput(JqArray.ofTrusted(out)).length();
    }

    // --- 2. Compact tape: mixed override + remove + add ---

    @Benchmark
    public int compact_mixed_rebuild_and_serialize() {
        JqObject[] objs = compactPcpObjects;
        JqValue[] out = new JqValue[objs.length];
        for (int i = 0; i < objs.length; i++) {
            out[i] = rebuildMixed(objs[i], kOverrideKey, JqNumber.of(i),
                    removeOneSet, kElapsed, JqNumber.of(i * 1.5), kUuid, vUuid);
        }
        return JqValues.serializeToByteOutput(JqArray.ofTrusted(out)).length();
    }

    @Benchmark
    public int compact_mixed_overlay_and_serialize() {
        JqObject[] objs = compactPcpObjects;
        String[] ovKeys = {kOverrideKey, kElapsed, kUuid};
        JqValue[] ovVals = {null, null, vUuid};
        JqValue[] out = new JqValue[objs.length];
        for (int i = 0; i < objs.length; i++) {
            ovVals[0] = JqNumber.of(i);
            ovVals[1] = JqNumber.of(i * 1.5);
            out[i] = objs[i].withOverlay(ovKeys, ovVals, 3, removeOneSet);
        }
        return JqValues.serializeToByteOutput(JqArray.ofTrusted(out)).length();
    }

    // --- 3. Non-compact (PostgreSQL jsonb-spaced) tape: pure additions + serialize ---

    @Benchmark
    public int jsonbSpaced_add2_rebuild_and_serialize() {
        JqObject[] objs = jsonbSpacedPcpObjects;
        JqValue[] out = new JqValue[objs.length];
        for (int i = 0; i < objs.length; i++) {
            out[i] = rebuildAdd2(objs[i], kElapsed, JqNumber.of(i * 1.5), kUuid, vUuid);
        }
        return JqValues.serializeToByteOutput(JqArray.ofTrusted(out)).length();
    }

    @Benchmark
    public int jsonbSpaced_add2_overlay_and_serialize() {
        JqObject[] objs = jsonbSpacedPcpObjects;
        String[] ovKeys = {kElapsed, kUuid};
        JqValue[] ovVals = {null, vUuid};
        JqValue[] out = new JqValue[objs.length];
        for (int i = 0; i < objs.length; i++) {
            ovVals[0] = JqNumber.of(i * 1.5);
            out[i] = objs[i].withOverlay(ovKeys, ovVals, 2, null);
        }
        return JqValues.serializeToByteOutput(JqArray.ofTrusted(out)).length();
    }

    // --- 4. Full 14 MB root mutation (add 1 top-level field + serialize entire 14 MB root) ---

    @Benchmark
    public int full14mb_root_add1_rebuild_and_serialize() {
        int n = compactRoot.size();
        String[] ks = new String[n + 1];
        JqValue[] vs = new JqValue[n + 1];
        for (int i = 0; i < n; i++) {
            ks[i] = compactRoot.keyAt(i);
            vs[i] = compactRoot.valueAt(i);
        }
        ks[n] = kUuid;
        vs[n] = vUuid;
        return JqValues.serializeToByteOutput(JqObject.ofArrays(ks, vs, n + 1)).length();
    }

    @Benchmark
    public int full14mb_root_add1_overlay_and_serialize() {
        JqObject updated = compactRoot.with(kUuid, vUuid);
        return JqValues.serializeToByteOutput(updated).length();
    }
}
