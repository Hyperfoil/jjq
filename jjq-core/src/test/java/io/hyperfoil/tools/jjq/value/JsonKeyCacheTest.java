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

    @Test
    void writeJsonKeyAndExactSizeSwapHandleEdgeCases() {
        String longKey = "k".repeat(9000) + "\"\\end";
        String ctrlShort = "\u0000\u0001\u001f";
        String ctrlLong = "prefix_0123456789_" + "\u0000\u0007\u001b\n\t\"\\";
        String utf8Short = "café🚀";
        String utf8Long = "telemetry.東京性能.metric_0123456789_🚀_café";
        String unpaired = "bad_\ud800_surrogate_0123456789";

        String[] keys = new String[]{
                "",
                "a",
                "short_clean_15c",
                "exact_16_chars!!",
                "longer_clean_ascii_key_spanning_swar_threshold_0123456789",
                ctrlShort,
                ctrlLong,
                utf8Short,
                utf8Long,
                unpaired,
                longKey
        };

        // Direct ByteOutput.writeJsonKey with '{', ',', and 0 prefixes (small initial cap forces grow)
        for (String key : keys) {
            for (int prefix : new int[]{0, '{', ','}) {
                ByteOutput actual = new ByteOutput(8);
                actual.writeJsonKey(key, prefix);

                ByteOutput expected = new ByteOutput(8);
                if (prefix != 0) expected.writeByte(prefix);
                expected.writeJsonString(key);
                expected.writeByte(':');

                assertArrayEquals(expected.toByteArray(), actual.toByteArray(),
                        "writeJsonKey mismatch for len=" + key.length() + ", prefix=" + prefix);
            }
        }

        // Full object serialization (uncached, shared KeyPrefixes, external map, exact-size bytes + overflow)
        JqValue[] vals = new JqValue[keys.length];
        java.util.LinkedHashMap<String, JqValue> extMap = new java.util.LinkedHashMap<>();
        for (int i = 0; i < keys.length; i++) {
            vals[i] = JqNumber.of(i);
            extMap.put(keys[i], vals[i]);
        }
        JqObject obj = JqObject.ofArrays(keys, vals, keys.length);
        JqObject mapObj = JqObject.of(extMap);
        JqArray repeated = JqArray.of(obj, JqObject.ofArrays(keys, vals, keys.length), obj);

        byte[] expectedObjBytes = obj.toJsonString().getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(expectedObjBytes, JqValues.serializeToBytes(obj));
        JqValues.SerializedBytes sbObj = JqValues.serializeToByteOutput(obj);
        assertArrayEquals(expectedObjBytes,
                java.util.Arrays.copyOf(sbObj.data(), sbObj.length()));
        assertArrayEquals(expectedObjBytes, JqValues.serializeToBytes(mapObj));
        assertArrayEquals(repeated.toJsonString().getBytes(StandardCharsets.UTF_8),
                JqValues.serializeToBytes(repeated));

        // Parsed document with estimatedSizeInBytes > 1 exercising swapBufferExact + parkOnFirstGrow spill
        StringBuilder raw = new StringBuilder("{\"k0\":\"v0\"");
        for (int i = 1; i <= 40; i++) {
            raw.append(",\"non_interned_parsed_key_").append(System.nanoTime()).append('_').append(i)
                    .append("\":\"line\\n\\u0000café").append(i).append('"');
        }
        raw.append('}');
        JqValue parsed = JqValues.parse(raw.toString().getBytes(StandardCharsets.UTF_8));
        assertEquals(parsed.toJsonString(),
                new String(JqValues.serializeToBytes(parsed), StandardCharsets.UTF_8));
        JqValues.SerializedBytes parsedOut = JqValues.serializeToByteOutput(parsed);
        assertEquals(parsed.toJsonString(),
                new String(parsedOut.data(), 0, parsedOut.length(), StandardCharsets.UTF_8));
    }

    @Test
    void writeKeySliceAndSharedCommaBytesCoverLengthAndHashCollisionBoundaries() {
        // 1. KeyPrefixes writeKeySlice across lengths 1..64 (8/16/24/32 word boundaries + >32 fallback)
        //    under both normal growth and tight ByteOutput.forExactSize (exact-fit & undersized).
        int[] keyLens = {1, 4, 5, 7, 8, 9, 12, 13, 15, 16, 17, 20, 21, 24, 25, 28, 29, 32, 33, 48, 64};
        String[] keys = new String[keyLens.length];
        JqValue[] vals = new JqValue[keyLens.length];
        for (int i = 0; i < keyLens.length; i++) {
            keys[i] = JqValues.internFieldName("k" + "x".repeat(keyLens[i] - 1));
            vals[i] = JqNumber.of(i);
        }
        JqArray shared = JqArray.of(
                JqObject.ofArrays(keys, vals, keys.length),
                JqObject.ofArrays(keys, vals, keys.length),
                JqObject.ofArrays(keys, vals, keys.length));
        byte[] expected = shared.toJsonString().getBytes(StandardCharsets.UTF_8);
        for (int cap : new int[]{16, 64, expected.length - 1, expected.length, expected.length + 32}) {
            ByteOutput exact = ByteOutput.forExactSize(cap);
            shared.appendToBytes(exact);
            assertArrayEquals(expected, exact.toByteArray(), "writeKeySlice forExactSize cap=" + cap);
            if (cap >= expected.length) {
                assertNull(exact.overflowHead, "exact-fit writeKeySlice must not overflow cap=" + cap);
            }
        }

        // 2. Identical String.hashCode() collision pair ("Aa" and "BB", hash 2112):
        //    verify strHash filter + equals fallback returns the right cached commaBytes for both.
        String kAa = JqValues.internFieldName("Aa");
        String kBB = JqValues.internFieldName("BB");
        assertEquals(kAa.hashCode(), kBB.hashCode());
        JqObject collisionObj = JqObject.ofArrays(
                new String[]{new String("Aa".toCharArray()), new String("BB".toCharArray()),
                        "a\"b\nc", "café"},
                new JqValue[]{JqNumber.of(1), JqNumber.of(2), JqNumber.of(3), JqNumber.of(4)},
                4);
        JqValues.internFieldName("a\"b\nc");
        JqValues.internFieldName("café");
        byte[] expectedCol = collisionObj.toJsonString().getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(expectedCol, JqValues.serializeToBytes(collisionObj));
        ByteOutput exactCol = ByteOutput.forExactSize(expectedCol.length);
        collisionObj.appendToBytes(exactCol);
        assertArrayEquals(expectedCol, exactCol.toByteArray());
        assertNull(exactCol.overflowHead, "exact-fit writeOpenCommaKey/writeJsonKey must not overflow");
    }
}
