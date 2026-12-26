package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.AbstractList;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.RandomAccess;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for programmatic container structural size hints, zero-copy buffer
 * handoff, and pool/scratch preservation in {@link JqValues} (issue #331).
 */
class ProgrammaticSerializeTest {

    private static void onFreshThread(ThrowingRunnable action) throws Exception {
        try (var executor = Executors.newSingleThreadExecutor()) {
            executor.submit(() -> {
                try {
                    action.run();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }).get();
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static JqArray buildProgrammaticObjects(int count, int payloadLen) {
        String[] keys = {"id", "host", "score", "ok", "payload"};
        String pad = "x".repeat(payloadLen);
        JqValue[] rows = new JqValue[count];
        for (int i = 0; i < count; i++) {
            rows[i] = JqObject.ofArrays(keys, new JqValue[]{
                    JqNumber.of(1000L + i),
                    JqString.of("node-" + (i & 7)),
                    JqNumber.of(12.25 + (i % 10) * 0.5),
                    JqBoolean.of((i & 1) == 0),
                    JqString.of(pad + i)
            }, keys.length);
        }
        return JqArray.ofTrusted(rows);
    }

    // ---- Median & clamping primitives ----

    @Test
    void medianOf5ExhaustivePermutationsAndTies() {
        // All 120 permutations of {1, 2, 3, 4, 5}
        long[] vals = {1, 2, 3, 4, 5};
        int[] count = {0};
        permute(vals, 0, () -> {
            assertEquals(3L, JqValues.medianOf5(vals[0], vals[1], vals[2], vals[3], vals[4]));
            count[0]++;
        });
        assertEquals(120, count[0]);

        // All 3^5 = 243 combinations with ties
        for (int a = 1; a <= 3; a++) {
            for (int b = 1; b <= 3; b++) {
                for (int c = 1; c <= 3; c++) {
                    for (int d = 1; d <= 3; d++) {
                        for (int e = 1; e <= 3; e++) {
                            long[] sorted = {a, b, c, d, e};
                            Arrays.sort(sorted);
                            assertEquals(sorted[2], JqValues.medianOf5(a, b, c, d, e));
                        }
                    }
                }
            }
        }

        // All 27 combinations for medianOf3
        for (int a = 1; a <= 3; a++) {
            for (int b = 1; b <= 3; b++) {
                for (int c = 1; c <= 3; c++) {
                    long[] sorted = {a, b, c};
                    Arrays.sort(sorted);
                    assertEquals(sorted[1], JqValues.medianOf3(a, b, c));
                }
            }
        }
    }

    private static void permute(long[] arr, int k, Runnable action) {
        if (k == arr.length) {
            action.run();
            return;
        }
        for (int i = k; i < arr.length; i++) {
            long tmp = arr[k]; arr[k] = arr[i]; arr[i] = tmp;
            permute(arr, k + 1, action);
            tmp = arr[k]; arr[k] = arr[i]; arr[i] = tmp;
        }
    }

    @Test
    void capExtrapolatedAndWithHintHeadroomOverflowSafety() {
        long sixteenMb = 16L * 1024 * 1024;
        assertEquals(1_000L, JqValues.capExtrapolated(100, 10L, 2L));
        assertEquals(sixteenMb, JqValues.capExtrapolated(100_000, 1_000_000L, 2L));
        assertEquals(sixteenMb, JqValues.capExtrapolated(100_000, Long.MAX_VALUE, 2L));
        // When the structural floor exceeds 16 MB, the floor wins without overflowing
        assertEquals(20_000_000L * 2L, JqValues.capExtrapolated(20_000_000, 1_000L, 2L));
        assertEquals(200L, JqValues.capExtrapolated(100, 0L, 2L));

        assertEquals(164, JqValues.withHintHeadroom(100));
        assertEquals(100_000 + (100_000 >>> 4), JqValues.withHintHeadroom(100_000));
        assertEquals(Integer.MAX_VALUE, JqValues.withHintHeadroom(Integer.MAX_VALUE));
        assertEquals(Integer.MAX_VALUE - 10, JqValues.withHintHeadroom(Integer.MAX_VALUE - 10));
    }

    // ---- Structural hints & public contract ----

    @Test
    void estimatedSizeInBytesContractUnchangedWhileHintPreSizesProgrammaticTrees() throws Exception {
        JqArray large = buildProgrammaticObjects(1200, 1200); // ~1.5 MB
        JqArray medium = buildProgrammaticObjects(60, 1000);  // ~65 KB
        JqObject wrapper = JqObject.ofEntries("run", 7, "schema", "test", "rows", large);

        assertEquals(1, large.estimatedSizeInBytes());
        assertEquals(1, medium.estimatedSizeInBytes());
        assertEquals(1, wrapper.estimatedSizeInBytes());

        // Hint accurately estimates all three and avoids any buffer doubling
        for (JqValue v : List.of(medium, large, wrapper)) {
            int hint = JqValues.structuralSizeHint(v);
            JqValues.SerializedBytes sb = JqValues.serializeToByteOutput(v);
            assertEquals(JqValues.withHintHeadroom(hint), sb.data().length,
                    "pre-sized buffer should fit without doubling");
            assertTrue(sb.length() <= sb.data().length);
            verifyAllSerializationPathsMatch(v, sb);
        }
    }

    @Test
    void wideProgrammaticObjectAndNumericArrayHintsAndParity() throws Exception {
        String[] keys = new String[2000];
        JqValue[] vals = new JqValue[2000];
        for (int i = 0; i < 2000; i++) {
            keys[i] = "metric.subsystem_" + (i / 100) + ".counter_" + i;
            vals[i] = JqNumber.of(i * 1000L);
        }
        JqObject wide = JqObject.ofArrays(keys, vals, keys.length);
        assertEquals(1, wide.estimatedSizeInBytes());
        int wideHint = JqValues.structuralSizeHint(wide);
        assertTrue(wideHint > 50_000 && wideHint < 120_000, "unexpected wideHint=" + wideHint);
        JqValues.SerializedBytes wideOut = JqValues.serializeToByteOutput(wide);
        assertEquals(JqValues.withHintHeadroom(wideHint), wideOut.data().length);
        verifyAllSerializationPathsMatch(wide, wideOut);

        // Diverse numeric representations
        JqValue[] nums = new JqValue[2500];
        for (int i = 0; i < nums.length; i++) {
            nums[i] = switch (i % 8) {
                case 0 -> JqNumber.of(0L);
                case 1 -> JqNumber.of(Long.MIN_VALUE);
                case 2 -> JqNumber.of(-123456789L);
                case 3 -> JqNumber.of(42.0);
                case 4 -> JqNumber.of(-0.0);
                case 5 -> JqNumber.of(Double.NaN);
                case 6 -> JqNumber.of(new BigDecimal("12345678901234567890.25"));
                default -> JqNumber.ofWire(new BigDecimal("1.50"), "1.50");
            };
        }
        JqArray numArr = JqArray.ofTrusted(nums);
        verifyAllSerializationPathsMatch(numArr, JqValues.serializeToByteOutput(numArr));
    }

    @Test
    void outlierAndDeeplyNestedContainersRemainBounded() {
        // Two huge 200 KB outliers at ends + 9,998 nulls: median must ignore the outliers
        JqValue[] skewed = new JqValue[10_000];
        Arrays.fill(skewed, JqNull.NULL);
        JqString huge = JqString.of("a".repeat(200_000));
        skewed[0] = huge;
        skewed[skewed.length - 1] = huge;
        JqArray skewedArr = JqArray.ofTrusted(skewed);
        int skewedHint = JqValues.structuralSizeHint(skewedArr);
        assertTrue(skewedHint >= 400_000 && skewedHint < 600_000,
                "median-of-5 should not extrapolate outliers: hint=" + skewedHint);

        // Adversarial: all 5 sample positions hold 5 MB strings, rest are null
        JqValue[] adversarial = new JqValue[10_000];
        Arrays.fill(adversarial, JqNull.NULL);
        JqString fiveMb = JqString.of("z".repeat(5_000_000));
        int n = adversarial.length;
        int q1 = n >>> 2;
        adversarial[0] = fiveMb;
        adversarial[q1] = fiveMb;
        adversarial[n >>> 1] = fiveMb;
        adversarial[n - 1 - q1] = fiveMb;
        adversarial[n - 1] = fiveMb;
        int advHint = JqValues.structuralSizeHint(JqArray.ofTrusted(adversarial));
        // 5 directly observed (~25 MB) + extrapolated portion capped at 16 MB -> <= ~42 MB
        assertTrue(advHint >= 25_000_000 && advHint <= 42_000_000,
                "extrapolation cap must bound adversarial arrays: hint=" + advHint);

        // Deeply nested array (500 levels): bounded depth prevents StackOverflowError
        JqValue nested = JqNumber.of(1);
        for (int i = 0; i < 500; i++) {
            nested = JqArray.of(nested);
        }
        int deepHint = JqValues.structuralSizeHint(nested);
        assertTrue(deepHint > 0 && deepHint < 1024);
    }

    @Test
    void lazyExternalAdaptersAreNeverMaterializedByHint() {
        AtomicInteger listGets = new AtomicInteger();
        List<JqValue> lazyList = new AbstractList<>() {
            @Override
            public JqValue get(int index) {
                listGets.incrementAndGet();
                return JqNumber.of(index);
            }

            @Override
            public int size() {
                return 100;
            }
        };
        JqArray arr = JqArray.ofTrusted(lazyList);
        assertEquals(202, JqValues.structuralSizeHint(arr));
        assertEquals(0, listGets.get(), "structuralSizeHint must not touch externalList elements");

        AtomicInteger mapReads = new AtomicInteger();
        JqObject obj = JqObject.ofTrusted(new AbstractMap<>() {
            @Override
            public Set<Entry<String, JqValue>> entrySet() {
                mapReads.incrementAndGet();
                return Set.of();
            }

            @Override
            public int size() {
                return 50;
            }
        });
        assertEquals(302, JqValues.structuralSizeHint(obj));
        assertEquals(0, mapReads.get(), "structuralSizeHint must not iterate externalMap");
    }

    @Test
    void nonCompactTapeSubtreeGetsProportionalHintWithoutMaterializing() throws Exception {
        StringBuilder pretty = new StringBuilder("{\n  \"meta\": 1,\n  \"items\": [\n");
        for (int i = 0; i < 400; i++) {
            if (i > 0) pretty.append(",\n");
            pretty.append("    {\"id\": ").append(i).append(", \"name\": \"item-").append(i).append("\"}");
        }
        pretty.append("\n  ]\n}");
        JqDocument doc = JqValues.parseDocument(pretty.toString().getBytes(StandardCharsets.UTF_8));
        assertFalse(doc.compactLayout);
        JqValue sub = doc.toLazyJqValue().getField("items");
        assertEquals(1, sub.estimatedSizeInBytes());
        int hint = JqValues.structuralSizeHint(sub);
        assertTrue(hint > 8_192, "non-compact tape subtree should get proportional hint: " + hint);
        verifyAllSerializationPathsMatch(sub, JqValues.serializeToByteOutput(sub));
    }

    // ---- Zero-copy handoff & pool preservation ----

    @Test
    void unexpectedOversizedOverflowHandsOffZeroCopyAndPreservesPooledWrapper() throws Exception {
        // Opaque externalList of 150 elements -> structuralSizeHint is 302 (<= 8 KB),
        // so it enters the pooled path, then grows past 1 MB (~1.5 MB output).
        JqArray backing = buildProgrammaticObjects(150, 10_000);
        List<JqValue> opaque = new AbstractList<>() {
            @Override
            public JqValue get(int index) {
                return backing.elementAt(index);
            }

            @Override
            public int size() {
                return backing.size();
            }
        };
        JqArray lazyLarge = JqArray.ofTrusted(opaque);
        assertTrue(JqValues.structuralSizeHint(lazyLarge) <= 8192);

        onFreshThread(() -> {
            ByteOutput before = JqValues.acquireByteBuffer();
            JqValues.discardByteBuffer(before);

            JqValues.SerializedBytes sb = JqValues.serializeToByteOutput(lazyLarge);
            assertTrue(sb.length() > 1024 * 1024, "expected >1 MB output, got " + sb.length());
            assertTrue(sb.data().length > sb.length(),
                    "oversized pooled buffer should be handed off zero-copy without trimming");

            byte[] snapshot = Arrays.copyOf(sb.data(), sb.length());
            verifyAllSerializationPathsMatch(lazyLarge, sb);

            // Pooled ByteOutput wrapper (with warm charScratch) must still be retained,
            // lazily restored to 8 KB, and strictly distinct from sb.data().
            ByteOutput after = JqValues.acquireByteBuffer();
            assertSame(before, after, "pooled ByteOutput wrapper should stay pooled after detach");
            assertEquals(8192, after.buf.length, "detached buffer should lazily restore to 8 KB");
            assertNotSame(sb.data(), after.buf, "handed-off buffer must not alias pooled buffer");

            after.writeAsciiString("overwrite-check");
            JqValues.discardByteBuffer(after);
            assertArrayEquals(snapshot, Arrays.copyOf(sb.data(), sb.length()),
                    "subsequent pool writes must never mutate handed-off bytes");
        });
    }

    @Test
    void swapBufferPreSizedPathPreservesSmallPooledBufferAndAvoidsAliasing() throws Exception {
        JqArray large = buildProgrammaticObjects(1000, 1200); // ~1.25 MB

        onFreshThread(() -> {
            ByteOutput before = JqValues.acquireByteBuffer();
            byte[] originalSmallBuf = before.buf;
            JqValues.discardByteBuffer(before);

            JqValues.SerializedBytes first = JqValues.serializeToByteOutput(large);
            JqValues.SerializedBytes second = JqValues.serializeToByteOutput(large);
            assertNotSame(first.data(), second.data());
            assertEquals(first.length(), second.length());
            assertArrayEquals(
                    Arrays.copyOf(first.data(), first.length()),
                    Arrays.copyOf(second.data(), second.length()));

            ByteOutput after = JqValues.acquireByteBuffer();
            assertSame(before, after, "swapBuffer must return the same ByteOutput to pool");
            assertSame(originalSmallBuf, after.buf, "swapBuffer must restore the original small buffer");
            JqValues.discardByteBuffer(after);

            // Also verify OutputStream failure restores the pool cleanly
            assertThrows(IOException.class, () -> JqValues.serializeTo(large, new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    throw new IOException("boom");
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    throw new IOException("boom");
                }
            }));
            ByteOutput afterErr = JqValues.acquireByteBuffer();
            assertSame(before, afterErr);
            assertSame(originalSmallBuf, afterErr.buf);
            JqValues.discardByteBuffer(afterErr);
        });
    }

    @Test
    void utf8AndEscapedStringsExpandingPastHintStillSerializeCleanly() throws Exception {
        // Each Java char expands to 3-6 bytes in JSON UTF-8, exceeding +12.5% headroom
        String tricky = "\u4E2D\u6587\"\n\t\u0001\\".repeat(20);
        JqValue[] items = new JqValue[400];
        Arrays.fill(items, JqString.of(tricky));
        JqArray arr = JqArray.ofTrusted(items);

        int hint = JqValues.structuralSizeHint(arr);
        JqValues.SerializedBytes sb = JqValues.serializeToByteOutput(arr);
        assertTrue(sb.length() > JqValues.withHintHeadroom(hint),
                "expected UTF-8/escape expansion to exercise grow() on swapped buffer");
        verifyAllSerializationPathsMatch(arr, sb);
    }

    @Test
    void smallProgrammaticObjectsKeepExactCopyAndPoolHealth() throws Exception {
        JqObject small = JqObject.ofEntries("id", 42, "name", "alice", "active", true);
        assertEquals(1, small.estimatedSizeInBytes());
        assertTrue(JqValues.structuralSizeHint(small) <= 8192);

        onFreshThread(() -> {
            ByteOutput before = JqValues.acquireByteBuffer();
            JqValues.discardByteBuffer(before);

            JqValues.SerializedBytes sb = JqValues.serializeToByteOutput(small);
            assertEquals(sb.length(), sb.data().length, "small pooled values return exact copy");
            verifyAllSerializationPathsMatch(small, sb);

            ByteOutput after = JqValues.acquireByteBuffer();
            assertSame(before, after);
            assertNotSame(sb.data(), after.buf);
            JqValues.discardByteBuffer(after);
        });
    }

    @Test
    void virtualThreadConcurrencyNoAliasingOrCorruption() throws Exception {
        JqArray large = buildProgrammaticObjects(900, 1200); // > 1 MB, pre-sized
        JqArray medium = buildProgrammaticObjects(80, 1000); // ~85 KB, pre-sized
        JqObject small = JqObject.ofEntries("k", "value", "n", 123);

        byte[] expectedLarge = JqValues.serialize(large).getBytes(StandardCharsets.UTF_8);
        byte[] expectedMedium = JqValues.serialize(medium).getBytes(StandardCharsets.UTF_8);
        byte[] expectedSmall = JqValues.serialize(small).getBytes(StandardCharsets.UTF_8);

        int threads = 8;
        CountDownLatch done = new CountDownLatch(threads);
        ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
        for (int t = 0; t < threads; t++) {
            final int id = t;
            Thread.ofVirtual().start(() -> {
                try {
                    for (int iter = 0; iter < 5; iter++) {
                        JqValues.SerializedBytes l = JqValues.serializeToByteOutput(large);
                        JqValues.SerializedBytes m = JqValues.serializeToByteOutput(medium);
                        JqValues.SerializedBytes s = JqValues.serializeToByteOutput(small);
                        assertArrayEquals(expectedLarge, Arrays.copyOf(l.data(), l.length()));
                        assertArrayEquals(expectedMedium, Arrays.copyOf(m.data(), m.length()));
                        assertArrayEquals(expectedSmall, Arrays.copyOf(s.data(), s.length()));
                        if ((id + iter) % 2 == 0) {
                            var baos = new ByteArrayOutputStream();
                            JqValues.serializeTo(medium, baos);
                            assertArrayEquals(expectedMedium, baos.toByteArray());
                            assertArrayEquals(expectedLarge, JqValues.serializeToBytes(large));
                        }
                    }
                } catch (Throwable ex) {
                    errors.add(ex);
                } finally {
                    done.countDown();
                }
            });
        }
        done.await();
        if (!errors.isEmpty()) {
            fail("Virtual thread serialization error", errors.peek());
        }
    }

    private static void verifyAllSerializationPathsMatch(JqValue value, JqValues.SerializedBytes sb)
            throws IOException {
        byte[] fromByteOutput = Arrays.copyOf(sb.data(), sb.length());
        byte[] fromBytes = JqValues.serializeToBytes(value);
        byte[] fromString = JqValues.serialize(value).getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream baos = new ByteArrayOutputStream(sb.length());
        JqValues.serializeTo(value, baos);
        byte[] fromStream = baos.toByteArray();

        assertArrayEquals(fromString, fromByteOutput, "serializeToByteOutput vs serialize");
        assertArrayEquals(fromString, fromBytes, "serializeToBytes vs serialize");
        assertArrayEquals(fromString, fromStream, "serializeTo(OutputStream) vs serialize");
    }
}
