package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted tests for issue #333: {@code InternSlot.w1}, 2-way {@code 1024x2}
 * L1 intern cache, SWAR {@code packShortBytes}, {@code matchMiddleLongs}
 * boundaries, hoisted {@code internL1()}, and virtual-thread handling.
 */
class KeyInterningTest {

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String keyOfLength(String prefix, int totalLen) {
        if (totalLen == 0) return "";
        StringBuilder sb = new StringBuilder(totalLen);
        sb.append(prefix);
        for (int i = sb.length(); i < totalLen; i++) {
            sb.append((char) ('a' + (i % 26)));
        }
        return sb.substring(0, totalLen);
    }

    @Test
    void everyKeyLengthBoundaryRoundTripsAcrossAllInternPaths() {
        int[] lengths = new int[83];
        for (int i = 0; i <= 80; i++) lengths[i] = i;
        lengths[81] = 128;
        lengths[82] = 256;

        StringBuilder json = new StringBuilder("{");
        List<String> expectedKeys = new ArrayList<>(lengths.length);
        for (int i = 0; i < lengths.length; i++) {
            int len = lengths[i];
            String key = len == 0 ? "" : keyOfLength("k333_" + len + "_", len);
            expectedKeys.add(key);
            if (i > 0) json.append(',');
            json.append('"').append(key).append("\":").append(i);
        }
        json.append('}');

        byte[] raw = utf8(json.toString());
        JqObject eager = (JqObject) JqValues.parse(raw);
        JqDocument doc = JqValues.parseDocument(raw);
        JqObject materialized = (JqObject) doc.toJqValue();
        JqObject lazy = (JqObject) doc.toLazyJqValue();

        assertEquals(expectedKeys.size(), eager.size());
        assertEquals(eager, materialized);
        assertEquals(eager, lazy);

        // Verify every key matches canonical interned identity across all lookup APIs
        int[] hashOut = new int[1];
        for (int i = 0; i < expectedKeys.size(); i++) {
            String key = expectedKeys.get(i);
            byte[] exact = utf8(key);
            byte[] padded = new byte[exact.length + 16];
            System.arraycopy(exact, 0, padded, 4, exact.length);

            String fromExact = JqValues.internFieldName(exact, 0, exact.length);
            String fromPadded = JqValues.internFieldName(padded, 4, 4 + exact.length);
            String fromString = JqValues.internFieldName(new String(key.toCharArray()));
            String fromProbe3 = JqValues.probeFieldName(padded, 4, 4 + exact.length);
            String fromProbe4Exact = JqValues.probeFieldName(exact, 0, exact.length, hashOut);
            int exactHash = hashOut[0];
            String fromProbe4Padded = JqValues.probeFieldName(padded, 4, 4 + exact.length, hashOut);

            assertEquals(key, fromExact);
            assertSame(fromExact, fromPadded, "exact vs padded identity at len=" + key.length());
            assertSame(fromExact, fromString, "byte vs String identity at len=" + key.length());
            assertSame(fromExact, fromProbe3, "probeFieldName(3) at len=" + key.length());
            assertSame(fromExact, fromProbe4Exact, "probeFieldName(4) exact at len=" + key.length());
            assertSame(fromExact, fromProbe4Padded, "probeFieldName(4) padded at len=" + key.length());
            assertEquals(exactHash, hashOut[0], "probeFieldName(4) hash parity at len=" + key.length());

            assertEquals(key, materialized.keyAt(i));
            assertEquals(key, lazy.keyAt(i));
            assertEquals(i, lazy.get(key).asInt(-1));
            assertEquals(i, lazy.indexOfKey(key));
        }

        // Verify TapeBackedMap views and JqObject iteration methods
        List<String> viaForEach = new ArrayList<>();
        lazy.forEach((k, v) -> viaForEach.add(k + "=" + v.asInt(-1)));
        List<String> viaMapForEach = new ArrayList<>();
        lazy.objectValue().forEach((k, v) -> viaMapForEach.add(k + "=" + v.asInt(-1)));
        List<String> viaEntrySet = new ArrayList<>();
        for (Map.Entry<String, JqValue> e : lazy.objectValue().entrySet()) {
            viaEntrySet.add(e.getKey() + "=" + e.getValue().asInt(-1));
        }
        List<String> viaKeySet = new ArrayList<>(lazy.objectValue().keySet());

        assertEquals(viaForEach, viaMapForEach);
        assertEquals(viaForEach, viaEntrySet);
        assertEquals(expectedKeys, viaKeySet);
        assertEquals(eager.sortedKeysAsArray(), lazy.sortedKeysAsArray());
        assertEquals(eager, lazy.without("__absent__"));

        // Verify TapeNavigator.extractKeys (unsorted and sorted)
        JqArray navUnsorted = (JqArray) TapeNavigator.extractKeys(doc, new byte[0][], null, false);
        JqArray navSorted = (JqArray) TapeNavigator.extractKeys(doc, new byte[0][], null, true);
        assertNotNull(navUnsorted);
        assertNotNull(navSorted);
        assertEquals(expectedKeys.size(), navUnsorted.size());
        for (int i = 0; i < expectedKeys.size(); i++) {
            assertEquals(expectedKeys.get(i), navUnsorted.get(i).stringValue());
        }
        assertEquals(eager.sortedKeysAsArray(), navSorted);
    }

    @Test
    void w1MismatchesIn17To24ByteKeysNeverFalseHit() {
        // Keys of length 17..24 store w0 + w1 + wLast with keyBytes == null;
        // verify every byte position in [8, len - 8) distinguishes keys.
        for (int len : new int[]{17, 18, 20, 23, 24}) {
            String base = "p333_012" + "ABCDEFGH" + "xyz98765";
            base = base.substring(0, len);
            String baseInterned = JqValues.internFieldName(utf8(base), 0, len);
            assertEquals(base, baseInterned);

            // Vary each byte in [8, len - 8) while keeping [0..7] and [len-8..len-1] identical
            for (int pos = 8; pos < len - 8; pos++) {
                char[] chars = base.toCharArray();
                chars[pos] = chars[pos] == 'Z' ? 'Q' : 'Z';
                String variant = new String(chars);
                byte[] varBytes = utf8(variant);

                assertNull(JqValues.probeFieldName(varBytes, 0, len),
                        "probe(3) false hit at len=" + len + " pos=" + pos);
                assertNull(JqValues.probeFieldName(varBytes, 0, len, new int[1]),
                        "probe(4) false hit at len=" + len + " pos=" + pos);

                String varInterned = JqValues.internFieldName(varBytes, 0, len);
                assertEquals(variant, varInterned);
                assertNotSame(baseInterned, varInterned);
                // Re-lookup both to exercise L1 hits with both keys live
                assertSame(baseInterned, JqValues.internFieldName(utf8(base), 0, len));
                assertSame(varInterned, JqValues.internFieldName(varBytes, 0, len));
            }
        }
    }

    @Test
    void middleByteCollisionsWithIdenticalSampledWordsNeverFalseHit() {
        // Keys > 24 bytes sharing identical [0..15] (w0, w1), identical [len-8..len-1] (wLast),
        // and identical length produce the EXACT SAME intern hash and map to the same L1 bucket.
        // Test pairs and triples (exercising L1 way-0, L1 way-1, and L2 probe fallback) across
        // every matchMiddleLongs regime: <=32, <=40, 41..48, and >48.
        int[] lengths = {25, 26, 31, 32, 33, 34, 39, 40, 41, 42, 48, 49, 64};
        int[] h0 = new int[1];
        int[] h1 = new int[1];
        int[] h2 = new int[1];

        for (int len : lengths) {
            String prefix16 = String.format("m333_len%02d_pref_", len); // 16 bytes
            String suffix8 = "_end333!"; // 8 bytes
            int midLen = len - 24;
            String base = prefix16 + "a".repeat(midLen) + suffix8;
            assertEquals(len, base.length());

            for (int offset = 0; offset < midLen; offset++) {
                int pos = 16 + offset;
                char[] c1 = base.toCharArray();
                c1[pos] = 'B';
                String k1 = new String(c1);

                char[] c2 = base.toCharArray();
                c2[pos] = 'C';
                String k2 = new String(c2);

                byte[] b0 = utf8(base);
                byte[] b1 = utf8(k1);
                byte[] b2 = utf8(k2);

                // Before inserting k1/k2, probing them must miss despite matching hash/w0/w1/wLast
                String i0 = JqValues.internFieldName(b0, 0, len);
                assertEquals(base, i0);
                assertNull(JqValues.probeFieldName(b1, 0, len),
                        "false probe hit at len=" + len + " pos=" + pos);
                assertNull(JqValues.probeFieldName(b1, 0, len, h1),
                        "false probe(4) hit at len=" + len + " pos=" + pos);
                assertSame(i0, JqValues.probeFieldName(b0, 0, len, h0));
                assertEquals(h0[0], h1[0], "sampled-word hash must collide intentionally");

                // Insert k1: both base and k1 share the exact same hash and sit together
                // in the 2-way L1 bucket, so repeated lookups of both must keep canonical
                // identity even if L2 probe windows are full from other tests.
                String i1 = JqValues.internFieldName(b1, 0, len);
                assertEquals(k1, i1);
                assertNotSame(i0, i1);
                for (int round = 0; round < 3; round++) {
                    assertSame(i0, JqValues.internFieldName(b0, 0, len));
                    assertSame(i1, JqValues.internFieldName(b1, 0, len));
                    assertSame(i0, JqValues.probeFieldName(b0, 0, len));
                    assertSame(i1, JqValues.probeFieldName(b1, 0, len));
                    assertSame(i0, JqValues.probeFieldName(b0, 0, len, h2));
                    assertEquals(h0[0], h2[0]);
                }

                // Insert a 3rd colliding key (exceeds 2-way L1 bucket, exercising L2 probe/eviction):
                // content must never alias across the 3 keys on any lookup path.
                String i2 = JqValues.internFieldName(b2, 0, len);
                assertEquals(k2, i2);
                assertNotSame(i0, i2);
                assertNotSame(i1, i2);
                for (int round = 0; round < 3; round++) {
                    assertEquals(base, JqValues.internFieldName(b0, 0, len));
                    assertEquals(k1, JqValues.internFieldName(b1, 0, len));
                    assertEquals(k2, JqValues.internFieldName(b2, 0, len));
                    String p0 = JqValues.probeFieldName(b0, 0, len);
                    if (p0 != null) assertEquals(base, p0);
                    String p1 = JqValues.probeFieldName(b1, 0, len);
                    if (p1 != null) assertEquals(k1, p1);
                    String p2 = JqValues.probeFieldName(b2, 0, len, h2);
                    if (p2 != null) assertEquals(k2, p2);
                    assertEquals(h0[0], h2[0]);
                }

                // Verify JqDocument materialization and lazy iteration preserve all three distinct keys
                String objJson = "{\"" + base + "\":1,\"" + k1 + "\":2,\"" + k2 + "\":3}";
                JqDocument doc = JqValues.parseDocument(utf8(objJson));
                JqObject mat = (JqObject) doc.toJqValue();
                JqObject lazy = (JqObject) doc.toLazyJqValue();
                assertEquals(3, mat.size());
                assertEquals(3, lazy.size());
                assertEquals(base, lazy.keyAt(0));
                assertEquals(k1, lazy.keyAt(1));
                assertEquals(k2, lazy.keyAt(2));
                assertEquals(1, lazy.get(base).asInt(-1));
                assertEquals(2, lazy.get(k1).asInt(-1));
                assertEquals(3, lazy.get(k2).asInt(-1));
                assertEquals(mat, lazy);
            }
        }
    }

    @Test
    void packShortBytesEndOfBufferExactFitMatchesPadded() {
        for (int len = 0; len < 8; len++) {
            String key = keyOfLength("s" + len, len);
            byte[] exact = utf8(key);
            // Key flush against the end of a non-zero-offset buffer (start + 8 > buf.length)
            byte[] tailBuf = new byte[len + 3];
            System.arraycopy(exact, 0, tailBuf, 3, len);
            // Key with >= 8 bytes headroom (SWAR loadLong fast path)
            byte[] paddedBuf = new byte[len + 16];
            System.arraycopy(exact, 0, paddedBuf, 2, len);

            String a = JqValues.internFieldName(exact, 0, len);
            String b = JqValues.internFieldName(tailBuf, 3, 3 + len);
            String c = JqValues.internFieldName(paddedBuf, 2, 2 + len);
            String d = JqValues.internFieldName(new String(key.toCharArray()));
            assertEquals(key, a);
            assertSame(a, b);
            assertSame(a, c);
            assertSame(a, d);
            assertSame(a, JqValues.probeFieldName(exact, 0, len));
            assertSame(a, JqValues.probeFieldName(tailBuf, 3, 3 + len));
            assertSame(a, JqValues.probeFieldName(paddedBuf, 2, 2 + len));
        }
    }

    @Test
    void wideSchemaOver3000KeysExercises2WayL1AndTapeViews() {
        int count = 3000;
        StringBuilder sb = new StringBuilder(count * 48);
        sb.append('{');
        List<String> expectedKeys = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String k = switch (i % 6) {
                case 0 -> "s" + i;                                                     // < 8 B
                case 1 -> String.format("med_key_%04d", i);                            // 12 B (8..16)
                case 2 -> String.format("mem.util.used[%05d]", i);                     // 20 B (17..24)
                case 3 -> String.format("kernel.percpu.cpu.user[c%04d]", i);           // 29 B (25..32)
                case 4 -> String.format("disk.dev.read_bytes.total[nvme%04d.p1]", i);  // 38 B (33..40)
                default -> String.format("network.interface.in.bytes.total.counter[%05d].eth0", i); // 52 B (>40)
            };
            expectedKeys.add(k);
            if (i > 0) sb.append(',');
            sb.append('"').append(k).append("\":").append(i);
        }
        sb.append('}');

        byte[] raw = utf8(sb.toString());
        JqObject eager = (JqObject) JqValues.parse(raw);
        JqDocument doc = JqValues.parseDocument(raw);
        JqObject mat = (JqObject) doc.toJqValue();
        JqObject lazy = (JqObject) doc.toLazyJqValue();

        assertEquals(count, mat.size());
        assertEquals(eager, mat);
        assertEquals(eager, lazy);
        assertEquals(expectedKeys, new ArrayList<>(lazy.objectValue().keySet()));

        Map<String, Integer> viaForEach = new LinkedHashMap<>(count);
        lazy.forEach((k, v) -> viaForEach.put(k, v.asInt(-1)));
        Map<String, Integer> viaEntrySet = new LinkedHashMap<>(count);
        for (Map.Entry<String, JqValue> e : lazy.objectValue().entrySet()) {
            viaEntrySet.put(e.getKey(), e.getValue().asInt(-1));
        }
        assertEquals(count, viaForEach.size());
        assertEquals(viaForEach, viaEntrySet);
        for (int i = 0; i < count; i++) {
            String k = expectedKeys.get(i);
            assertEquals(i, viaForEach.get(k));
            assertEquals(i, lazy.get(k).asInt(-1));
            assertEquals(k, lazy.keyAt(i));
        }
        assertEquals(eager.sortedKeysAsArray(), lazy.sortedKeysAsArray());
        assertEquals(eager, lazy.without("__absent__"));
    }

    @Test
    void tapeBackedMapIteratorsHandleSkipEntriesAtAllPositions() {
        // KEEP_LAST creates TAG_SKIP slots when duplicate keys overwrite earlier positions:
        // test dead entries at start, consecutive middle, and end of the tape object.
        ParseOptions keepLast = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        String json = "{\"first_long_key_17_24_a\":1,\"mid_long_key_25_32_abcdef\":2,"
                + "\"mid_long_key_25_32_abcdef\":20,\"first_long_key_17_24_a\":10,"
                + "\"tail_long_key_33_48_abcdefghijklm\":3,\"tail_long_key_33_48_abcdefghijklm\":30}";
        byte[] raw = utf8(json);
        JqDocument doc = JqValues.parseDocumentStrict(raw, keepLast);
        JqObject mat = (JqObject) doc.toJqValue();
        JqObject lazy = (JqObject) doc.toLazyJqValue();

        assertEquals(mat, lazy);
        assertEquals(3, lazy.size());

        List<String> keys = new ArrayList<>();
        var keyIt = lazy.objectValue().keySet().iterator();
        while (keyIt.hasNext()) keys.add(keyIt.next());
        assertThrows(NoSuchElementException.class, keyIt::next);
        assertEquals(new ArrayList<>(mat.keys()), keys);

        List<String> entries = new ArrayList<>();
        var entryIt = lazy.objectValue().entrySet().iterator();
        while (entryIt.hasNext()) {
            var e = entryIt.next();
            entries.add(e.getKey() + "=" + e.getValue().asInt(-1));
        }
        assertThrows(NoSuchElementException.class, entryIt::next);

        List<JqValue> vals = new ArrayList<>();
        var valIt = lazy.objectValue().values().iterator();
        while (valIt.hasNext()) vals.add(valIt.next());
        assertThrows(NoSuchElementException.class, valIt::next);
        assertEquals(new ArrayList<>(mat.values()), vals);

        List<String> expectedEntries = new ArrayList<>();
        mat.forEach((k, v) -> expectedEntries.add(k + "=" + v.asInt(-1)));
        assertEquals(expectedEntries, entries);
    }

    @Test
    void virtualThreadsSkipL1AndMatchPlatformThreadResults() throws Exception {
        String json = "{\"s\":1,\"medium_key_12\":2,\"mem.util.used[00042]\":3,"
                + "\"kernel.percpu.cpu.user[c0007]\":4,"
                + "\"disk.dev.read_bytes.total[nvme0003.p1]\":5,"
                + "\"network.interface.in.bytes.total.counter[00099].eth0\":6,"
                + "\"esc\\nkey_long_17_24_bytes\":7,\"caf\u00e9_metric_long_key_name\":8}";
        byte[] raw = utf8(json);
        JqObject expected = (JqObject) JqValues.parse(raw);

        List<Thread> threads = new ArrayList<>();
        List<AtomicReference<Throwable>> failures = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            AtomicReference<Throwable> err = new AtomicReference<>();
            failures.add(err);
            Thread vt = Thread.ofVirtual().start(() -> {
                try {
                    assertNull(JqValues.internL1(), "virtual threads must not allocate ThreadLocal L1");
                    JqDocument doc = JqValues.parseDocument(raw);
                    JqObject mat = (JqObject) doc.toJqValue();
                    JqObject lazy = (JqObject) doc.toLazyJqValue();
                    assertEquals(expected, mat);
                    assertEquals(expected, lazy);
                    assertEquals(expected, lazy.without("__absent__"));

                    List<String> fe = new ArrayList<>();
                    lazy.forEach((k, v) -> fe.add(k + "=" + v.asInt(-1)));
                    List<String> es = new ArrayList<>();
                    for (Map.Entry<String, JqValue> e : lazy.objectValue().entrySet()) {
                        es.add(e.getKey() + "=" + e.getValue().asInt(-1));
                    }
                    assertEquals(fe, es);
                    assertEquals(new ArrayList<>(expected.keys()), new ArrayList<>(lazy.objectValue().keySet()));
                    assertEquals(expected.sortedKeysAsArray(),
                            TapeNavigator.extractKeys(doc, new byte[0][], null, true));

                    for (int i = 0; i < expected.size(); i++) {
                        String k = expected.keyAt(i);
                        assertEquals(k, lazy.keyAt(i));
                        byte[] kb = utf8(k);
                        assertEquals(k, JqValues.internFieldName(kb, 0, kb.length));
                        assertEquals(k, JqValues.internFieldName(new String(k.toCharArray())));
                        assertEquals(k, JqValues.probeFieldName(kb, 0, kb.length, new int[1]));
                    }
                } catch (Throwable ex) {
                    err.set(ex);
                }
            });
            threads.add(vt);
        }
        for (Thread vt : threads) vt.join();
        for (AtomicReference<Throwable> err : failures) {
            if (err.get() != null) {
                fail("virtual thread failure", err.get());
            }
        }
    }

    @Test
    void unpairedSurrogateAndNonAsciiKeysDoNotAliasAsciiBytes() {
        // An unpaired surrogate encodes to '?' in UTF-8; createInternSlot marks byteLength = -1
        // so byte lookups for the ASCII '?' spelling never hit the surrogate slot.
        String unpaired = "surr333_12345678_\uD800_tail99"; // > 24 chars
        String asciiQ = "surr333_12345678_?_tail99";
        String internedUnpaired = JqValues.internFieldName(unpaired);
        assertEquals(unpaired, internedUnpaired);

        byte[] qBytes = utf8(asciiQ);
        assertNull(JqValues.probeFieldName(qBytes, 0, qBytes.length));
        String internedQ = JqValues.internFieldName(qBytes, 0, qBytes.length);
        assertEquals(asciiQ, internedQ);
        assertNotSame(internedUnpaired, internedQ);

        // Non-ASCII UTF-8 keys spanning > 24 bytes
        String nonAscii = "m\u00e9tric.\u65e5\u672c\u8a9e.cpu.usage[0001]";
        byte[] naBytes = utf8(nonAscii);
        String internedNa = JqValues.internFieldName(naBytes, 0, naBytes.length);
        assertEquals(nonAscii, internedNa);
        assertNull(JqValues.probeFieldName(naBytes, 0, naBytes.length),
                "3-arg probeFieldName reserves non-ASCII for String path");
        assertSame(internedNa, JqValues.probeFieldName(naBytes, 0, naBytes.length, new int[1]),
                "4-arg probeFieldName matches raw UTF-8 bytes");
    }
}
