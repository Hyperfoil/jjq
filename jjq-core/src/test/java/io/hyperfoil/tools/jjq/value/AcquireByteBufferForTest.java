package io.hyperfoil.tools.jjq.value;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.Test;

/**
 * Pool-safety pins for {@link JqValues#acquireByteBufferFor(int)} (issue
 * #272, review round 1): exact-size buffers that spill past their
 * reservation park the primary array in an overflow head, which must not
 * poison {@link JqValues}' buffer pool on discard and must not truncate
 * {@link JqValues#releaseByteBuffer(ByteOutput)} /
 * {@link JqValues#writeByteBuffer(ByteOutput, java.io.OutputStream)};
 * pooled reservations must keep near-cap and growing estimates within the
 * retention cap.
 *
 * <p>Each test runs on a fresh pinned platform thread so the thread-local
 * pool state is deterministic.</p>
 */
class AcquireByteBufferForTest {

    private static final int RETAINED = 1024 * 1024;

    /** Deterministic payload: byte i is {@code (seed + i)}. */
    private static byte[] pattern(int seed, int len) {
        byte[] b = new byte[len];
        for (int i = 0; i < len; i++) {
            b[i] = (byte) (seed + i);
        }
        return b;
    }

    private static void onFreshThread(Runnable action) throws Exception {
        try (var executor = Executors.newSingleThreadExecutor()) {
            executor.submit(action).get();
        }
    }

    /**
     * Fill an exact-size ({@code > 1 MB}) buffer just below its reservation,
     * then spill a small tail so the first grow parks the primary array.
     */
    private static ByteOutput spilledBuffer() {
        int estimate = 1_100_000;
        ByteOutput out = JqValues.acquireByteBufferFor(estimate);
        assertFalse(out.isParked(), "fresh reservation is not parked");
        byte[] head = pattern(0, estimate);
        out.writeBytes(head); // fits the reservation, pos > 0
        byte[] tail = pattern(70, 5_000);
        out.writeBytes(tail); // overflows -> grow parks the primary array
        assertTrue(out.isParked(), "small tail past the reservation parks");
        assertEquals(estimate + 5_000, out.size());
        return out;
    }

    @Test
    void spilledReleaseReturnsCompleteBytes() throws Exception {
        onFreshThread(() -> {
            ByteOutput out = spilledBuffer();
            byte[] released = JqValues.releaseByteBuffer(out);
            assertEquals(1_105_000, released.length);
            assertArrayEquals(pattern(0, 1_100_000), java.util.Arrays.copyOf(released, 1_100_000));
            assertArrayEquals(pattern(70, 5_000),
                    java.util.Arrays.copyOfRange(released, 1_100_000, 1_105_000));
        });
    }

    @Test
    void spilledWriteDrainsCompleteBytes() throws Exception {
        onFreshThread(() -> {
            ByteOutput out = spilledBuffer();
            ByteArrayOutputStream os = new ByteArrayOutputStream(1_105_000);
            try {
                JqValues.writeByteBuffer(out, os);
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
            byte[] written = os.toByteArray();
            assertEquals(1_105_000, written.length);
            assertArrayEquals(pattern(0, 1_100_000), java.util.Arrays.copyOf(written, 1_100_000));
            assertArrayEquals(pattern(70, 5_000),
                    java.util.Arrays.copyOfRange(written, 1_100_000, 1_105_000));
        });
    }

    @Test
    void spilledDiscardNeverPoisonsThePool() throws Exception {
        onFreshThread(() -> {
            // The writeResponse exception path: discard after a spill,
            // without the rawBytes() merge.
            ByteOutput spilled = spilledBuffer();
            JqValues.discardByteBuffer(spilled);
            // Pool health: the next pooled acquire must return a clean
            // doubling buffer. A parked park-on-grow buffer entering the
            // pool would park again on its first grow and truncate the
            // direct buf/pos release path to the spill tail.
            ByteOutput pooled = JqValues.acquireByteBuffer();
            pooled.writeBytes(pattern(1, 4_000)); // pos > 0
            pooled.writeBytes(pattern(80, 32_768)); // forces a grow
            byte[] released = JqValues.releaseByteBuffer(pooled);
            assertEquals(36_768, released.length);
            assertArrayEquals(pattern(1, 4_000), java.util.Arrays.copyOf(released, 4_000));
            assertArrayEquals(pattern(80, 32_768),
                    java.util.Arrays.copyOfRange(released, 4_000, 36_768));
        });
    }

    @Test
    void nearCapEstimateStaysRetained() throws Exception {
        onFreshThread(() -> {
            // Estimate whose headroom would exceed the retention cap
            // unclamped: the clamp keeps the reserved buffer at exactly the
            // cap so it stays in the pool instead of being evicted on every
            // call.
            int estimate = RETAINED - 2_048;
            ByteOutput first = JqValues.acquireByteBufferFor(estimate);
            first.writeBytes(pattern(0, 64));
            JqValues.discardByteBuffer(first);
            ByteOutput second = JqValues.acquireByteBufferFor(estimate);
            assertSame(first, second, "near-cap reservation stays retained");
            second.writeBytes(pattern(0, 64));
            JqValues.discardByteBuffer(second);
        });
    }

    @Test
    void growingEstimateDoesNotDoublePastRetention() throws Exception {
        onFreshThread(() -> {
            // A retained ~600 KB buffer receiving a 650 KB estimate must
            // not double past the retention cap (grow's
            // max(buf.length * 2, pos + needed) would make it 1.2 MB and
            // evict it): reserveReset replaces it with an exact ~652 KB
            // array that stays retained.
            ByteOutput first = JqValues.acquireByteBufferFor(600_000);
            first.writeBytes(pattern(0, 64));
            JqValues.discardByteBuffer(first);
            ByteOutput second = JqValues.acquireByteBufferFor(650_000);
            assertSame(first, second);
            second.writeBytes(pattern(0, 64));
            JqValues.discardByteBuffer(second);
            ByteOutput third = JqValues.acquireByteBufferFor(650_000);
            assertSame(second, third, "grown reservation stays within retention");
            third.writeBytes(pattern(0, 64));
            JqValues.discardByteBuffer(third);
        });
    }
}
