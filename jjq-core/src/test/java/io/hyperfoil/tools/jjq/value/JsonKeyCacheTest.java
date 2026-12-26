package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Tests for issue #327: 2-way {@code JSON_KEY_SLOTS} with {@code equals}
 * fallback and per-{@link ByteOutput} shared-keys packed byte prefix caching.
 */
class JsonKeyCacheTest {

    @Test
    void nonInternedCopyHitsCachedJsonKeyFormsWithoutPollutingInternTable() {
        String unique = "k327_hit_" + System.nanoTime();
        String interned = JqValues.internFieldName(unique);
        String freshCopy = new String(unique.toCharArray());
        assertNotSame(interned, freshCopy);

        assertEquals("\"" + unique + "\":", JqValues.internedJsonKey(freshCopy));
        assertArrayEquals(("\"" + unique + "\":").getBytes(StandardCharsets.UTF_8),
                JqValues.internedJsonKeyBytes(freshCopy));
        assertArrayEquals((",\"" + unique + "\":").getBytes(StandardCharsets.UTF_8),
                JqValues.internedCommaJsonKeyBytes(freshCopy));

        String neverInterned = "k327_miss_" + System.nanoTime();
        assertNull(JqValues.internedJsonKey(neverInterned));
        assertNull(JqValues.internedJsonKeyBytes(neverInterned));
        assertNull(JqValues.internedCommaJsonKeyBytes(neverInterned));
        // Must still serialize accurately via escapeJsonToBytes fallback
        JqObject obj = JqObject.ofArrays(
                new String[]{neverInterned, freshCopy},
                new JqValue[]{JqNumber.of(1), JqNumber.of(2)},
                2);
        String expected = "{\"" + neverInterned + "\":1,\"" + unique + "\":2}";
        assertEquals(expected, obj.toJsonString());
        assertEquals(expected, new String(JqValues.serializeToBytes(obj), StandardCharsets.UTF_8));
    }

    @Test
    void sharedKeysPromoteOnSecondSightingAndResetClearsCache() {
        String[] shared = new String[]{
                JqValues.internFieldName("a"),
                new String("nonInterned327".toCharArray()),
                "quote\"slash\\nl\n",
                "utf8_日本語"
        };
        JqObject o1 = JqObject.ofArrays(shared, new JqValue[]{
                JqNumber.of(1), JqString.of("x"), JqBoolean.TRUE, JqNull.NULL
        }, shared.length);
        JqObject o2 = JqObject.ofArrays(shared, new JqValue[]{
                JqNumber.of(2), JqString.of("y"), JqBoolean.FALSE, JqNumber.of(3.5)
        }, shared.length);
        JqObject o3 = o1.withSharedKeys(shared);

        ByteOutput out = new ByteOutput(256);
        o1.appendToBytes(out);
        assertNull(out.hotPrefixes, "first sighting must not allocate KeyPrefixes");
        out.writeByte(',');
        o2.appendToBytes(out);
        assertSame(shared, out.hotKeys, "second sighting must promote shared keys");
        assertNotNull(out.hotPrefixes);
        ByteOutput.KeyPrefixes promoted = out.hotPrefixes;
        out.writeByte(',');
        o3.appendToBytes(out);
        assertSame(promoted, out.hotPrefixes, "third sighting must reuse promoted KeyPrefixes");

        String actual = "[" + new String(out.toByteArray(), StandardCharsets.UTF_8) + "]";
        String expected = "[" + o1.toJsonString() + "," + o2.toJsonString() + "," + o3.toJsonString() + "]";
        assertEquals(expected, actual);

        out.reset();
        assertNull(out.hotKeys, "reset() must release retained String[] key references");
        assertNull(out.hotPrefixes, "reset() must release retained KeyPrefixes");
    }

    @Test
    void sharedKeysWithDifferentSizesDoNotCollide() {
        String[] shared = new String[]{"k0", "k1", "k2"};
        JqObject full1 = JqObject.ofArrays(shared, new JqValue[]{
                JqNumber.of(1), JqNumber.of(2), JqNumber.of(3)
        }, 3);
        JqObject full2 = JqObject.ofArrays(shared, new JqValue[]{
                JqNumber.of(4), JqNumber.of(5), JqNumber.of(6)
        }, 3);
        JqObject prefixOnly = JqObject.ofArrays(shared, new JqValue[]{
                JqNumber.of(7), JqNumber.of(8), JqNumber.of(9)
        }, 2);
        JqObject single = JqObject.ofArrays(shared, new JqValue[]{
                JqNumber.of(10)
        }, 1);

        JqArray arr = JqArray.of(full1, full2, prefixOnly, single, prefixOnly, full1);
        assertEquals(arr.toJsonString(),
                new String(JqValues.serializeToBytes(arr), StandardCharsets.UTF_8));
    }

    @Test
    void nestedHomogeneousShapesPromoteAllLevels() {
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < 20; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"id\":").append(i)
                    .append(",\"meta\":{\"host\":\"h").append(i).append("\",\"zone\":\"z1\"}")
                    .append(",\"metrics\":{\"cpu\":").append(i * 2).append(",\"mem\":").append(i * 10)
                    .append("}}");
        }
        sb.append(']');
        String raw = sb.toString();
        JqValue parsed = JqValues.parse(raw.getBytes(StandardCharsets.UTF_8));

        assertEquals(raw, new String(JqValues.serializeToBytes(parsed), StandardCharsets.UTF_8));
        JqValues.SerializedBytes sbOut = JqValues.serializeToByteOutput(parsed);
        assertEquals(raw, new String(sbOut.data(), 0, sbOut.length(), StandardCharsets.UTF_8));
    }

    @Test
    void concurrentWideKeySerializationProducesExactOutput() throws Exception {
        // 2,500 distinct keys across 25 objects x 100 keys + non-interned copies + shared-keys array
        int numObjs = 25;
        int keysPerObj = 100;
        JqValue[] internedArr = new JqValue[numObjs];
        JqValue[] nonInternedArr = new JqValue[numObjs];
        for (int o = 0; o < numObjs; o++) {
            String[] ik = new String[keysPerObj];
            String[] nk = new String[keysPerObj];
            JqValue[] vals = new JqValue[keysPerObj];
            for (int k = 0; k < keysPerObj; k++) {
                String name = "c327_grp_" + o + "_metric_" + k;
                ik[k] = JqValues.internFieldName(name);
                nk[k] = new String(name.toCharArray());
                vals[k] = JqNumber.of(o * keysPerObj + k);
            }
            internedArr[o] = JqObject.ofArrays(ik, vals, keysPerObj);
            nonInternedArr[o] = JqObject.ofArrays(nk, vals, keysPerObj);
        }
        JqValue internedDoc = JqArray.ofTrusted(internedArr);
        JqValue nonInternedDoc = JqArray.ofTrusted(nonInternedArr);
        String expected = internedDoc.toJsonString();
        assertEquals(expected, nonInternedDoc.toJsonString());

        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final boolean useNonInterned = (t & 1) == 1;
                tasks.add(() -> {
                    JqValue doc = useNonInterned ? nonInternedDoc : internedDoc;
                    for (int iter = 0; iter < 50; iter++) {
                        JqValues.SerializedBytes res = JqValues.serializeToByteOutput(doc);
                        assertEquals(expected,
                                new String(res.data(), 0, res.length(), StandardCharsets.UTF_8));
                        assertEquals(expected, doc.toJsonString());
                    }
                    return null;
                });
            }
            for (Future<Void> f : pool.invokeAll(tasks)) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
