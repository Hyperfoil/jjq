package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Differential and edge-case tests for tape-preserving {@link JqObject}
 * copy-on-write overlays ({@link JqObject#withOverlay}, {@link JqObject#with},
 * {@link JqObject#without}, {@link JqObject#merge}; issue #334).
 */
class TapeOverlayTest {

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** Assert full semantic, ordering, view, and serialization parity between an overlaid and eager object. */
    private static void assertMatchesEager(JqObject expected, JqObject actual, String ctx) throws Exception {
        assertEquals(expected.size(), actual.size(), "size: " + ctx);
        assertEquals(expected, actual, "equals(e,a): " + ctx);
        assertEquals(actual, expected, "equals(a,e): " + ctx);
        assertEquals(expected.hashCode(), actual.hashCode(), "hashCode: " + ctx);
        assertEquals(0, expected.compareTo(actual), "compareTo(e,a): " + ctx);
        assertEquals(0, actual.compareTo(expected), "compareTo(a,e): " + ctx);

        // All serialization paths must produce byte-identical JSON
        String expectedJson = expected.toJsonString();
        byte[] expectedBytes = JqValues.serializeToBytes(expected);
        assertEquals(expectedJson, actual.toJsonString(), "toJsonString: " + ctx);
        assertArrayEquals(expectedBytes, JqValues.serializeToBytes(actual), "serializeToBytes: " + ctx);

        JqValues.SerializedBytes sbOut = JqValues.serializeToByteOutput(actual);
        assertArrayEquals(expectedBytes, Arrays.copyOf(sbOut.data(), sbOut.length()),
                "serializeToByteOutput: " + ctx);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        JqValues.serializeTo(actual, baos);
        assertArrayEquals(expectedBytes, baos.toByteArray(), "serializeTo(OutputStream): " + ctx);

        CharOutput charOut = new CharOutput();
        actual.appendTo(charOut);
        assertEquals(expectedJson, charOut.toString(), "CharOutput: " + ctx);

        StringBuilder sb = new StringBuilder();
        actual.appendTo(sb);
        assertEquals(expectedJson, sb.toString(), "appendTo(StringBuilder): " + ctx);

        // Indexed accessors
        for (int i = 0; i < expected.size(); i++) {
            String ek = expected.keyAt(i);
            JqValue ev = expected.valueAt(i);
            assertEquals(ek, actual.keyAt(i), "keyAt(" + i + "): " + ctx);
            assertEquals(ev, actual.valueAt(i), "valueAt(" + i + "): " + ctx);
            assertEquals(i, actual.indexOfKey(ek), "indexOfKey(" + ek + "): " + ctx);
            assertTrue(actual.has(ek), "has(" + ek + "): " + ctx);
            assertEquals(ev, actual.get(ek), "get(" + ek + "): " + ctx);
            assertEquals(Optional.of(ev), actual.tryGet(ek), "tryGet(" + ek + "): " + ctx);
            assertEquals(ev, actual.objectValue().get(ek), "map.get(" + ek + "): " + ctx);
            assertTrue(actual.objectValue().containsKey(ek), "map.containsKey(" + ek + "): " + ctx);
            assertTrue(actual.objectValue().keySet().contains(ek), "keySet.contains(" + ek + "): " + ctx);
        }
        assertThrows(IndexOutOfBoundsException.class, () -> actual.keyAt(-1));
        assertThrows(IndexOutOfBoundsException.class, () -> actual.keyAt(actual.size()));
        assertThrows(IndexOutOfBoundsException.class, () -> actual.valueAt(-1));
        assertThrows(IndexOutOfBoundsException.class, () -> actual.valueAt(actual.size()));

        assertFalse(actual.has("__absent_334__"), "has(absent): " + ctx);
        assertEquals(JqNull.NULL, actual.get("__absent_334__"), "get(absent): " + ctx);
        assertTrue(actual.tryGet("__absent_334__").isEmpty(), "tryGet(absent): " + ctx);
        assertEquals(-1, actual.indexOfKey("__absent_334__"), "indexOfKey(absent): " + ctx);
        assertNull(actual.objectValue().get("__absent_334__"), "map.get(absent): " + ctx);
        assertFalse(actual.objectValue().containsKey("__absent_334__"), "map.containsKey(absent): " + ctx);

        // Views & iteration order
        assertEquals(expected.size(), actual.objectValue().size(), "map.size: " + ctx);
        assertEquals(expected.size() == 0, actual.objectValue().isEmpty(), "map.isEmpty: " + ctx);
        assertEquals(new ArrayList<>(expected.keys()), new ArrayList<>(actual.keys()), "keys(): " + ctx);
        assertEquals(expected.valuesAsList(), actual.valuesAsList(), "valuesAsList(): " + ctx);
        assertEquals(new ArrayList<>(expected.values()), new ArrayList<>(actual.values()), "values(): " + ctx);
        assertEquals(expected.sortedKeysAsArray(), actual.sortedKeysAsArray(), "sortedKeysAsArray(): " + ctx);

        List<String> eForEach = new ArrayList<>();
        List<String> aForEach = new ArrayList<>();
        List<String> aMapForEach = new ArrayList<>();
        List<String> aEntries = new ArrayList<>();
        expected.forEach((k, v) -> eForEach.add(k + "=" + v.toJsonString()));
        actual.forEach((k, v) -> aForEach.add(k + "=" + v.toJsonString()));
        actual.objectValue().forEach((k, v) -> aMapForEach.add(k + "=" + v.toJsonString()));
        for (Map.Entry<String, JqValue> e : actual.objectValue().entrySet()) {
            aEntries.add(e.getKey() + "=" + e.getValue().toJsonString());
        }
        assertEquals(eForEach, aForEach, "forEach: " + ctx);
        assertEquals(eForEach, aMapForEach, "map.forEach: " + ctx);
        assertEquals(eForEach, aEntries, "entrySet: " + ctx);

        // Exhausted iterators throw NoSuchElementException
        var eIt = actual.objectValue().entrySet().iterator();
        while (eIt.hasNext()) eIt.next();
        assertThrows(NoSuchElementException.class, eIt::next);
        var kIt = actual.objectValue().keySet().iterator();
        while (kIt.hasNext()) kIt.next();
        assertThrows(NoSuchElementException.class, kIt::next);
        var vIt = actual.objectValue().values().iterator();
        while (vIt.hasNext()) vIt.next();
        assertThrows(NoSuchElementException.class, vIt::next);

        // Java serialization proxy round-trip
        ByteArrayOutputStream serOut = new ByteArrayOutputStream();
        try (ObjectOutputStream oos = new ObjectOutputStream(serOut)) {
            oos.writeObject(actual);
        }
        try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(serOut.toByteArray()))) {
            JqObject deserialized = (JqObject) ois.readObject();
            assertEquals(expected, deserialized, "Java serialization: " + ctx);
            assertEquals(expectedJson, deserialized.toJsonString(), "Java serialization order: " + ctx);
        }
    }

    @Test
    void pureAdditionsPreserveTapeAndPropagateEstimatedSize() throws Exception {
        String compact = "{\"a\":1,\"b\":\"hello\",\"c\":[1,2,3],\"d\":{\"x\":true},\"e\":null}";
        String jsonbSpaced = "{\"a\": 1, \"b\": \"hello\", \"c\": [1, 2, 3], \"d\": {\"x\": true}, \"e\": null}";
        String pretty = "{\n  \"a\": 1,\n  \"b\": \"hello\",\n  \"c\": [1, 2, 3],\n  \"d\": {\"x\": true},\n  \"e\": null\n}";

        for (String src : List.of(compact, jsonbSpaced, pretty)) {
            byte[] raw = utf8(src);
            JqObject eagerBase = (JqObject) JqValues.parse(raw);
            JqObject lazyBase = (JqObject) JqValues.parseDocument(raw).toLazyJqValue();

            String[] ovKeys = {"elapsed_time", "uuid", "ignored_trailing"};
            JqValue[] ovVals = {JqNumber.of(12.5), JqString.of("u-1234"), JqNull.NULL};

            JqObject expected = eagerBase.with("elapsed_time", ovVals[0]).with("uuid", ovVals[1]);
            JqObject actual = lazyBase.withOverlay(ovKeys, ovVals, 2, null);

            // Mutating caller arrays afterwards must not affect the immutable JqObject
            ovKeys[0] = "MUTATED";
            ovVals[0] = JqNull.NULL;

            assertFalse(actual.isArrayBacked(), "pure addition must stay tape-backed");
            assertNull(actual.compactTapeDoc(), "overlaid tape object must not expose raw compactTapeDoc");
            assertEquals(lazyBase.estimatedSizeInBytes(), actual.estimatedSizeInBytes(),
                    "root estimatedSizeInBytes must propagate from base");
            assertMatchesEager(expected, actual, "pureAdd:" + src.length());
        }
    }

    @Test
    void overridesAndRemovalsAtEveryPositionCompactSpacedAndKeepLast() throws Exception {
        String compact = "{\"k0\":0,\"k1\":\"one\",\"k2\":[1,2],\"k3\":{\"n\":3},\"k4\":true}";
        String spaced = "{\"k0\": 0, \"k1\": \"one\", \"k2\": [1, 2], \"k3\": {\"n\": 3}, \"k4\": true}";
        String keepLastDup = "{\"k0\":999,\"k1\":\"old\",\"k0\":0,\"k1\":\"one\",\"k2\":[1,2],\"k3\":{\"n\":3},\"k4\":false,\"k4\":true}";

        ParseOptions klOpts = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);

        record Case(String name, byte[] raw, ParseOptions opts) {}
        List<Case> cases = List.of(
                new Case("compact", utf8(compact), ParseOptions.defaults()),
                new Case("spaced", utf8(spaced), ParseOptions.defaults()),
                new Case("keepLast", utf8(keepLastDup), klOpts)
        );

        for (Case c : cases) {
            JqObject eager = (JqObject) JqValues.parseStrict(c.raw, c.opts);
            JqObject lazy = (JqObject) JqValues.parseDocumentStrict(c.raw, c.opts).toLazyJqValue();

            // Removals at every position and consecutive combinations
            List<Set<String>> remSets = List.of(
                    Set.of("k0"),
                    Set.of("k2"),
                    Set.of("k4"),
                    Set.of("k0", "k1"),
                    Set.of("k1", "k2"),
                    Set.of("k3", "k4"),
                    Set.of("k0", "k2", "k4"),
                    Set.of("k1", "k3"),
                    Set.of("k0", "k1", "k2", "k3"),
                    Set.of("k1", "k2", "k3", "k4"),
                    Set.of("k0", "k1", "k2", "k3", "k4")
            );
            for (Set<String> rem : remSets) {
                JqObject exp = eager;
                for (String rk : rem) exp = exp.without(rk);
                JqObject act = lazy.withOverlay(null, null, 0, rem);
                if (rem.size() == 5) {
                    assertSame(JqObject.EMPTY, act);
                } else {
                    assertFalse(act.isArrayBacked());
                }
                assertMatchesEager(exp, act, c.name + ":rem=" + rem);
            }

            // Overrides at first, middle, last, consecutive, and all keys
            assertMatchesEager(
                    eager.with("k0", JqNumber.of(100)),
                    lazy.with("k0", JqNumber.of(100)),
                    c.name + ":ovFirst");
            assertMatchesEager(
                    eager.with("k2", JqString.of("replaced")),
                    lazy.with("k2", JqString.of("replaced")),
                    c.name + ":ovMid");
            assertMatchesEager(
                    eager.with("k4", JqNull.NULL),
                    lazy.with("k4", JqNull.NULL),
                    c.name + ":ovLast");
            assertMatchesEager(
                    eager.with("k1", JqNumber.of(11)).with("k2", JqNumber.of(22)),
                    lazy.withOverlay(new String[]{"k1", "k2"}, new JqValue[]{JqNumber.of(11), JqNumber.of(22)}, 2, null),
                    c.name + ":ovConsec");

            // Combined remove + override + add in one call
            JqObject expCombo = eager.without("k0").without("k4")
                    .with("k2", JqNumber.of(42))
                    .with("added1", JqBoolean.FALSE)
                    .with("added2", JqString.of("tail"));
            JqObject actCombo = lazy.withOverlay(
                    new String[]{"k2", "added1", "added2"},
                    new JqValue[]{JqNumber.of(42), JqBoolean.FALSE, JqString.of("tail")},
                    3,
                    Set.of("k0", "k4", "nonexistent"));
            assertFalse(actCombo.isArrayBacked());
            assertMatchesEager(expCombo, actCombo, c.name + ":combo");

            // Overriding ALL base keys releases the tape and materializes cleanly
            JqObject allOv = lazy.withOverlay(
                    new String[]{"k0", "k1", "k2", "k3", "k4", "extra"},
                    new JqValue[]{JqNumber.of(1), JqNumber.of(2), JqNumber.of(3), JqNumber.of(4), JqNumber.of(5), JqNumber.of(6)},
                    6, null);
            assertTrue(allOv.isArrayBacked(), "replacing all base keys should release tape");
            JqObject expAll = eager.with("k0", JqNumber.of(1)).with("k1", JqNumber.of(2))
                    .with("k2", JqNumber.of(3)).with("k3", JqNumber.of(4))
                    .with("k4", JqNumber.of(5)).with("extra", JqNumber.of(6));
            assertMatchesEager(expAll, allOv, c.name + ":allOv");
        }
    }

    @Test
    void compactSparseDirtyTokensPatchedOrSkippedCorrectlyUnderOverlay() throws Exception {
        // Compact layout with sparse dirty tokens: escaped key "\u0061", >=1e7 decimal,
        // ".0" decimal, and escaped string value.
        String json = "{\"\\u0061\":11593532.088347,\"clean\":42,\"dotzero\":100.0,\"esc\":\"line1\\nline2\",\"tail\":1}";
        byte[] raw = utf8(json);
        JqDocument doc = JqValues.parseDocument(raw);
        assertTrue(doc.compactLayout, "fixture must use compact layout with sparse dirty tokens");
        JqObject eager = (JqObject) JqValues.parse(raw);
        JqObject lazy = (JqObject) doc.toLazyJqValue();

        // 1. Pure addition preserves every patched dirty token
        assertMatchesEager(
                eager.with("added", JqNumber.of(9)),
                lazy.with("added", JqNumber.of(9)),
                "dirty:pureAdd");

        // 2. Override the dirty escaped key ("a") with a clean number — key still canonicalizes to "a"
        assertMatchesEager(
                eager.with("a", JqNumber.of(7)),
                lazy.with("a", JqNumber.of(7)),
                "dirty:overrideDirtyKey");

        // 3. Remove the dirty escaped key ("a") and dirty "dotzero" — remaining dirty "esc" still patches
        assertMatchesEager(
                eager.without("a").without("dotzero").with("z", JqBoolean.TRUE),
                lazy.withOverlay(new String[]{"z"}, new JqValue[]{JqBoolean.TRUE}, 1, Set.of("a", "dotzero")),
                "dirty:removeDirtyEntries");

        // 4. Override clean key between dirty keys
        assertMatchesEager(
                eager.with("clean", JqString.of("updated")),
                lazy.with("clean", JqString.of("updated")),
                "dirty:overrideCleanBetweenDirty");
    }

    @Test
    void stackedOverlaysPreserveExactInsertionOrderAndFlattenCleanly() throws Exception {
        String json = "{\"a\":1,\"b\":2,\"c\":3,\"d\":4}";
        byte[] raw = utf8(json);
        JqObject eager = (JqObject) JqValues.parse(raw);
        JqObject lazy = (JqObject) JqValues.parseDocument(raw).toLazyJqValue();

        // Remove then re-add moves key to end (exact parity with array-backed JqObject)
        JqObject e1 = eager.without("b").with("b", JqNumber.of(20));
        JqObject l1 = lazy.without("b").with("b", JqNumber.of(20));
        assertFalse(l1.isArrayBacked());
        assertMatchesEager(e1, l1, "removeThenReAdd");
        assertEquals("{\"a\":1,\"c\":3,\"d\":4,\"b\":20}", l1.toJsonString());

        // Update the re-added key in place at end
        JqObject e2 = e1.with("b", JqNumber.of(200));
        JqObject l2 = l1.with("b", JqNumber.of(200));
        assertMatchesEager(e2, l2, "updateReAdded");

        // Remove the re-added key again
        JqObject e3 = e2.without("b");
        JqObject l3 = l2.without("b");
        assertMatchesEager(e3, l3, "removeReAddedAgain");

        // Add then remove the added key cancels out all overlays -> restores compactTapeDoc
        JqObject l4 = lazy.with("temp", JqNumber.of(1)).without("temp");
        assertNotNull(l4.compactTapeDoc(), "cancelling all additions should restore un-overlaid tape view");
        assertMatchesEager(eager, l4, "addThenRemoveRestoresTape");

        // Stacked pure additions keep pure-add fast path
        JqObject e5 = eager.with("x", JqNumber.of(10)).with("y", JqNumber.of(20));
        JqObject l5 = lazy.with("x", JqNumber.of(10)).with("y", JqNumber.of(20));
        assertMatchesEager(e5, l5, "stackedPureAdds");

        // Stacked override -> update override -> remove override
        JqObject e6 = eager.with("a", JqNumber.of(10)).with("a", JqNumber.of(100)).without("a");
        JqObject l6 = lazy.with("a", JqNumber.of(10)).with("a", JqNumber.of(100)).without("a");
        assertMatchesEager(e6, l6, "overrideUpdateRemove");

        // Stacked withOverlay mixing re-add of removed base key and brand new key preserves uKeys order
        JqObject e7 = eager.without("b").with("new1", JqNumber.of(1)).with("b", JqNumber.of(2)).with("new2", JqNumber.of(3));
        JqObject l7 = lazy.without("b").withOverlay(
                new String[]{"new1", "b", "new2"},
                new JqValue[]{JqNumber.of(1), JqNumber.of(2), JqNumber.of(3)},
                3, null);
        assertMatchesEager(e7, l7, "mixedReAddAndNewOrder");

        // No-op removals return identical instance
        assertSame(lazy, lazy.without("missing"));
        assertSame(l1, l1.without("missing"));
        assertSame(l3, l3.without("b")); // already removed

        // Tape-preserving merge()
        JqObject patch = JqObject.ofEntries("c", 30, "e", 50);
        JqObject mergedLazy = lazy.merge(patch);
        assertFalse(mergedLazy.isArrayBacked());
        assertMatchesEager(eager.merge(patch), mergedLazy, "merge");
    }

    @Test
    void deduplicationPrecedenceValidationAndNonTapeObjects() throws Exception {
        JqObject lazy = (JqObject) JqValues.parseDocument(utf8("{\"a\":1,\"b\":2,\"c\":3}")).toLazyJqValue();
        JqObject array = (JqObject) JqValues.parse(utf8("{\"a\":1,\"b\":2,\"c\":3}"));
        Map<String, JqValue> extMap = new LinkedHashMap<>();
        extMap.put("a", JqNumber.of(1));
        extMap.put("b", JqNumber.of(2));
        extMap.put("c", JqNumber.of(3));
        JqObject mapBacked = JqObject.ofTrusted(Collections.unmodifiableMap(extMap));

        // Duplicate overlay keys: last value wins at first-seen position; overlay wins over removedKeys
        String[] dupKeys = {"b", "x", "b", "y", "x"};
        JqValue[] dupVals = {JqNumber.of(20), JqNumber.of(100), JqNumber.of(200), JqNumber.of(300), JqNumber.of(1000)};
        Set<String> rem = Set.of("a", "b", "x"); // "b" and "x" overridden by overlayKeys, only "a" removed
        JqObject expected = array.without("a").with("b", JqNumber.of(200))
                .with("x", JqNumber.of(1000)).with("y", JqNumber.of(300));

        assertMatchesEager(expected, lazy.withOverlay(dupKeys, dupVals, dupKeys.length, rem), "dedup:lazy");
        assertMatchesEager(expected, array.withOverlay(dupKeys, dupVals, dupKeys.length, rem), "dedup:array");
        assertMatchesEager(expected, mapBacked.withOverlay(dupKeys, dupVals, dupKeys.length, rem), "dedup:map");

        // Empty object withOverlay
        assertSame(JqObject.EMPTY, JqObject.EMPTY.withOverlay(null, null, 0, Set.of("a")));
        assertEquals(JqObject.of("k", JqNumber.of(1)),
                JqObject.EMPTY.withOverlay(new String[]{"k"}, new JqValue[]{JqNumber.of(1)}, 1, null));

        // No-op returns this
        assertSame(lazy, lazy.withOverlay(null, null, 0, null));
        assertSame(lazy, lazy.withOverlay(null, null, 0, Set.of()));
        assertSame(array, array.withOverlay(null, null, 0, Set.of("missing")));

        // Validation errors
        assertThrows(IllegalArgumentException.class, () -> lazy.withOverlay(null, null, -1, null));
        assertThrows(NullPointerException.class, () -> lazy.withOverlay(null, new JqValue[]{JqNull.NULL}, 1, null));
        assertThrows(NullPointerException.class, () -> lazy.withOverlay(new String[]{"a"}, null, 1, null));
        assertThrows(IllegalArgumentException.class, () -> lazy.withOverlay(new String[]{"a"}, new JqValue[]{JqNull.NULL}, 2, null));
        assertThrows(NullPointerException.class, () -> lazy.withOverlay(new String[]{null}, new JqValue[]{JqNull.NULL}, 1, null));
        assertThrows(NullPointerException.class, () -> lazy.withOverlay(new String[]{"a"}, new JqValue[]{null}, 1, null));
        Set<String> setWithNull = new HashSet<>();
        setWithNull.add(null);
        assertThrows(NullPointerException.class, () -> lazy.withOverlay(null, null, 0, setWithNull));
    }

    @Test
    void wideObjectLargeOverlayNonAsciiLongKeysAndNestedArrayShape() throws Exception {
        // Build a 150-key object including empty key, >64 B key, UTF-8 key, and escaped key
        String longKey = "metric." + "segment_".repeat(10) + "value"; // 92 bytes (> 64 B lenMask)
        String utf8Key = "caf\u00e9.\u65e5\u672c\u8a9e.cpu";
        StringBuilder sb = new StringBuilder("{\"\":0,\"");
        sb.append(longKey).append("\":1,\"").append(utf8Key).append("\":2,\"esc\\nkey\":3");
        for (int i = 0; i < 146; i++) {
            sb.append(",\"field_").append(i).append("\":").append(i);
        }
        sb.append('}');
        byte[] raw = utf8(sb.toString());
        JqObject eager = (JqObject) JqValues.parse(raw);
        JqObject lazy = (JqObject) JqValues.parseDocument(raw).toLazyJqValue();

        // Large overlay (> HASH_THRESHOLD = 32): 40 overrides + 40 additions + 40 removals
        String[] ovKeys = new String[80];
        JqValue[] ovVals = new JqValue[80];
        Set<String> rem = new HashSet<>();
        JqObject exp = eager;
        for (int i = 0; i < 40; i++) {
            String ok = switch (i) {
                case 0 -> "";
                case 1 -> longKey;
                case 2 -> utf8Key;
                case 3 -> "esc\nkey";
                default -> "field_" + i;
            };
            ovKeys[i] = ok;
            ovVals[i] = JqNumber.of(10_000 + i);
            exp = exp.with(ok, ovVals[i]);
        }
        for (int i = 0; i < 40; i++) {
            String ak = i == 0 ? "new_" + longKey : (i == 1 ? "new_" + utf8Key : "added_" + i);
            ovKeys[40 + i] = ak;
            ovVals[40 + i] = JqString.of("v" + i);
            exp = exp.with(ak, ovVals[40 + i]);
        }
        for (int i = 50; i < 90; i++) {
            String rk = "field_" + i;
            rem.add(rk);
            exp = exp.without(rk);
        }
        JqObject act = lazy.withOverlay(ovKeys, ovVals, 80, rem);
        assertFalse(act.isArrayBacked());
        assertMatchesEager(exp, act, "wideLargeOverlay");

        // Nested h5m shape: overlaid root -> updated JqArray of overlaid 150-key samples
        String wrappedJson = "{\"meta\":{\"host\":\"h1\"},\"samples\":[" + sb + "," + sb + "],\"tail\":true}";
        byte[] wrappedRaw = utf8(wrappedJson);
        JqObject wEager = (JqObject) JqValues.parse(wrappedRaw);
        JqObject wLazy = (JqObject) JqValues.parseDocument(wrappedRaw).toLazyJqValue();

        JqArray lazySamples = (JqArray) wLazy.get("samples");
        JqObject s0 = ((JqObject) lazySamples.get(0)).withOverlay(
                new String[]{"elapsed_time", "uuid"},
                new JqValue[]{JqNumber.of(1.25), JqString.of("id-0")}, 2, null);
        JqObject s1 = ((JqObject) lazySamples.get(1)).withOverlay(
                new String[]{"elapsed_time", "uuid"},
                new JqValue[]{JqNumber.of(2.5), JqString.of("id-1")}, 2, Set.of("field_10"));
        JqObject wActual = wLazy.with("samples", JqArray.of(s0, s1));

        JqArray eagerSamples = (JqArray) wEager.get("samples");
        JqObject es0 = ((JqObject) eagerSamples.get(0)).with("elapsed_time", JqNumber.of(1.25)).with("uuid", JqString.of("id-0"));
        JqObject es1 = ((JqObject) eagerSamples.get(1)).without("field_10").with("elapsed_time", JqNumber.of(2.5)).with("uuid", JqString.of("id-1"));
        JqObject wExpected = wEager.with("samples", JqArray.of(es0, es1));

        assertEquals(wLazy.estimatedSizeInBytes(), wActual.estimatedSizeInBytes());
        assertMatchesEager(wExpected, wActual, "nestedH5mShape");
    }

    @Test
    void randomizedMultiStepDifferentialAgainstEager() throws Exception {
        Random rng = new Random(0x334);
        String[] keyPool = {
                "", "a", "b", "c", "d", "k_long_17_24_bytes!", "metric.cpu.user[0001].total_count",
                "caf\u00e9", "esc\nkey", "k_" + "x".repeat(70)
        };
        JqValue[] valPool = {
                JqNull.NULL, JqBoolean.TRUE, JqBoolean.FALSE,
                JqNumber.of(0), JqNumber.of(42), JqNumber.of(11593532.088347),
                JqString.of("str"), JqString.of("a\nb\"c"),
                JqArray.of(JqNumber.of(1), JqString.of("z")),
                JqObject.of("nested", JqNumber.of(7))
        };

        for (int round = 0; round < 150; round++) {
            // Build randomized base JSON (compact, spaced, or KEEP_LAST with duplicates)
            int mode = round % 3;
            int nKeys = 1 + rng.nextInt(8);
            StringBuilder sb = new StringBuilder("{");
            Set<String> used = new HashSet<>();
            for (int i = 0; i < nKeys; i++) {
                String k = keyPool[rng.nextInt(keyPool.length)];
                if (mode != 2 && !used.add(k)) continue;
                if (sb.length() > 1) sb.append(mode == 1 ? ", " : ",");
                sb.append('"');
                JqString.escapeJson(k, sb);
                sb.append(mode == 1 ? "\": " : "\":");
                valPool[rng.nextInt(valPool.length)].appendTo(sb);
            }
            sb.append('}');

            byte[] raw = utf8(sb.toString());
            ParseOptions opts = mode == 2
                    ? ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST)
                    : ParseOptions.defaults();
            JqObject eager = (JqObject) JqValues.parseStrict(raw, opts);
            JqObject lazy = (JqObject) JqValues.parseDocumentStrict(raw, opts).toLazyJqValue();

            int steps = 1 + rng.nextInt(5);
            for (int step = 0; step < steps; step++) {
                int op = rng.nextInt(4);
                switch (op) {
                    case 0 -> { // with
                        String k = keyPool[rng.nextInt(keyPool.length)];
                        JqValue v = valPool[rng.nextInt(valPool.length)];
                        eager = eager.with(k, v);
                        lazy = lazy.with(k, v);
                    }
                    case 1 -> { // without
                        String k = keyPool[rng.nextInt(keyPool.length)];
                        eager = eager.without(k);
                        lazy = lazy.without(k);
                    }
                    case 2 -> { // withOverlay
                        int oc = rng.nextInt(4);
                        String[] oks = new String[oc];
                        JqValue[] ovs = new JqValue[oc];
                        for (int j = 0; j < oc; j++) {
                            oks[j] = keyPool[rng.nextInt(keyPool.length)];
                            ovs[j] = valPool[rng.nextInt(valPool.length)];
                        }
                        int rc = rng.nextInt(3);
                        Set<String> rem = rc == 0 ? null : new HashSet<>();
                        for (int j = 0; j < rc; j++) rem.add(keyPool[rng.nextInt(keyPool.length)]);
                        eager = eager.withOverlay(oks, ovs, oc, rem);
                        lazy = lazy.withOverlay(oks, ovs, oc, rem);
                    }
                    default -> { // merge
                        int mc = rng.nextInt(3);
                        JqObject.Builder mb = JqObject.builder(mc);
                        for (int j = 0; j < mc; j++) {
                            mb.put(keyPool[rng.nextInt(keyPool.length)], valPool[rng.nextInt(valPool.length)]);
                        }
                        JqObject patch = mb.build();
                        eager = eager.merge(patch);
                        lazy = lazy.merge(patch);
                    }
                }
                assertMatchesEager(eager, lazy, "round=" + round + " step=" + step + " op=" + op);
            }
        }
    }

    @Test
    void singleKeyAndResolveKeysEdgeCases() throws Exception {
        // 1. Empty and 1-key plain tape objects
        JqObject emptyTape = (JqObject) JqValues.parseDocumentStrict(utf8("{}")).toLazyJqValue();
        assertSame(emptyTape, emptyTape.without("a"));
        assertMatchesEager(JqObject.of("a", JqNumber.of(1)), emptyTape.with("a", JqNumber.of(1)), "empty.with");

        JqObject oneTape = (JqObject) JqValues.parseDocumentStrict(utf8("{\"a\":1}")).toLazyJqValue();
        assertSame(oneTape, oneTape.without("missing"));
        assertSame(JqObject.EMPTY, oneTape.without("a"));
        JqObject oneUpd = oneTape.with("a", JqNumber.of(2));
        assertTrue(oneUpd.isArrayBacked(), "overriding sole tape key should materialize");
        assertMatchesEager(JqObject.of("a", JqNumber.of(2)), oneUpd, "one.withOverride");

        // 2. Overlaid tape single-key lifecycle (add -> update -> remove -> restore, override -> remove -> re-add)
        byte[] baseRaw = utf8("{\"a\": 1, \"b\": 2, \"c\": 3}");
        JqObject baseEager = (JqObject) JqValues.parseStrict(baseRaw);
        JqObject baseLazy = (JqObject) JqValues.parseDocumentStrict(baseRaw).toLazyJqValue();

        JqObject added = baseLazy.with("x", JqNumber.of(10));
        assertSame(added, added.without("absent"));
        JqObject updatedAdded = added.with("x", JqNumber.of(11));
        assertMatchesEager(baseEager.with("x", JqNumber.of(11)), updatedAdded, "overlaid.updateAdded");
        JqObject restored = updatedAdded.without("x");
        assertMatchesEager(baseEager, restored, "overlaid.removeSoleAdded");

        JqObject ov1 = baseLazy.with("b", JqNumber.of(20));
        JqObject ov2 = ov1.with("b", JqNumber.of(21));
        JqObject ovRem = ov2.without("b");
        assertSame(ovRem, ovRem.without("b"));
        JqObject ovReAdd = ovRem.with("b", JqNumber.of(22));
        assertMatchesEager(baseEager.with("b", JqNumber.of(21)).without("b").with("b", JqNumber.of(22)),
                ovReAdd, "overlaid.overrideRemoveReadd");
        // Overriding all remaining base keys materializes cleanly
        JqObject allEdits = baseLazy.with("c", JqNumber.of(30)).with("a", JqNumber.of(10)).with("b", JqNumber.of(20));
        assertTrue(allEdits.isArrayBacked());
        assertMatchesEager(baseEager.with("c", JqNumber.of(30)).with("a", JqNumber.of(10)).with("b", JqNumber.of(20)),
                allEdits, "overlaid.allBaseEdited");

        // 3. resolveTwoCleanAscii same-length keys, empty/1-char keys, and >= 63-byte keys
        String long63 = "k" + "a".repeat(62);
        String long70 = "k" + "b".repeat(69);
        byte[] edgeRaw = utf8("{\"\":0,\"a\":1,\"host\":\"h1\",\"uuid\":\"u1\",\"" + long63 + "\":63,\"" + long70 + "\":70}");
        JqObject edgeEager = (JqObject) JqValues.parseStrict(edgeRaw);
        JqObject edgeLazy = (JqObject) JqValues.parseDocumentStrict(edgeRaw).toLazyJqValue();

        // Same-length 2-key overlay where k1 appears before k0 on tape
        assertMatchesEager(
                edgeEager.with("uuid", JqString.of("u2")).with("host", JqString.of("h2")),
                edgeLazy.withOverlay(new String[]{"uuid", "host"}, new JqValue[]{JqString.of("u2"), JqString.of("h2")}, 2, null),
                "resolveTwo.sameLengthReversed");
        // Empty + 1-char 2-key removal
        assertMatchesEager(
                edgeEager.without("").without("a"),
                edgeLazy.withOverlay(null, null, 0, Set.of("", "a")),
                "resolveTwo.emptyAndOneCharRem");
        // >= 63-byte keys in single-array (3 keys) and dual-array (3 updates + 1 removal)
        assertMatchesEager(
                edgeEager.with(long63, JqNumber.of(630)).with(long70, JqNumber.of(700)).with("newKey", JqBoolean.TRUE),
                edgeLazy.withOverlay(new String[]{long63, long70, "newKey"},
                        new JqValue[]{JqNumber.of(630), JqNumber.of(700), JqBoolean.TRUE}, 3, null),
                "resolveSingle.long63And70");
        assertMatchesEager(
                edgeEager.with(long63, JqNumber.of(631)).with("host", JqString.of("h3")).with("extra", JqNull.NULL).without(long70),
                edgeLazy.withOverlay(new String[]{long63, "host", "extra"},
                        new JqValue[]{JqNumber.of(631), JqString.of("h3"), JqNull.NULL}, 3, Set.of(long70)),
                "resolveDual.long63And70");

        // 4. Clean key followed by escaped \u00e9 key on a proven-printable-ASCII strict doc (keysAscii == true)
        // plus non-ASCII query that collides mod-256 with 'a' ('\u0161' == 0x0161)
        byte[] asciiEscRaw = utf8("{\"a\":1,\"caf\\u00e9\":2,\"z\":3}");
        JqObject asciiEscEager = (JqObject) JqValues.parseStrict(asciiEscRaw);
        JqObject asciiEscLazy = (JqObject) JqValues.parseDocumentStrict(asciiEscRaw).toLazyJqValue();
        // '\u0161' must NOT match 'a' via byte truncation!
        assertMatchesEager(asciiEscEager.with("\u0161", JqNumber.of(99)),
                asciiEscLazy.with("\u0161", JqNumber.of(99)), "keysAscii.nonAsciiNoByteTrunc");
        // Resume from clean-ASCII into slow path for 2-key, single-array, and dual-array
        assertMatchesEager(
                asciiEscEager.with("a", JqNumber.of(10)).with("caf\u00e9", JqNumber.of(20)),
                asciiEscLazy.withOverlay(new String[]{"a", "caf\u00e9"},
                        new JqValue[]{JqNumber.of(10), JqNumber.of(20)}, 2, null),
                "resolveTwo.resumeIntoEscaped");
        assertMatchesEager(
                asciiEscEager.with("a", JqNumber.of(10)).with("caf\u00e9", JqNumber.of(20)).with("z", JqNumber.of(30)),
                asciiEscLazy.withOverlay(new String[]{"a", "caf\u00e9", "z"},
                        new JqValue[]{JqNumber.of(10), JqNumber.of(20), JqNumber.of(30)}, 3, null),
                "resolveSingle.resumeIntoEscaped");
        assertMatchesEager(
                asciiEscEager.with("a", JqNumber.of(10)).with("new", JqNumber.of(40)).without("caf\u00e9"),
                asciiEscLazy.withOverlay(new String[]{"a", "new"},
                        new JqValue[]{JqNumber.of(10), JqNumber.of(40)}, 2, Set.of("caf\u00e9")),
                "resolveDual.resumeIntoEscaped");

        // 5. withOverlay single-key removal rejects null element in Set
        Set<String> setWithNull = new HashSet<>();
        setWithNull.add(null);
        assertThrows(NullPointerException.class, () -> baseLazy.withOverlay(null, null, 0, setWithNull));
    }
}
