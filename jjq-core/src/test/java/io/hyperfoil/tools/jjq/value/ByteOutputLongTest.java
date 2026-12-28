package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Exhaustive boundary and differential tests for {@link ByteOutput#writeInt(int)}
 * and {@link ByteOutput#writeLong(long)}: every power-of-ten boundary {@code 10^k ± 1},
 * sign and {@code MIN_VALUE}/{@code MAX_VALUE} edges, exact-fit {@code forExactSize}
 * zero-copy guarantees, park-on-first-grow spills, and randomized differentials
 * against {@link Integer#toString(int)} and {@link Long#toString(long)}.
 */
class ByteOutputLongTest {

    @Test
    void digitCountEdgesMatchLongToString() {
        long[] edges = {0, 1, 9, 10, 11, 99, 100, 101, 999, 1000, 1001,
                Long.MAX_VALUE, Long.MIN_VALUE, -1, -10, -100, -1000,
                Integer.MIN_VALUE, Integer.MAX_VALUE, -(long) Integer.MAX_VALUE};
        for (long p = 10; p <= 1_000_000_000_000_000_000L; p *= 10) {
            edges = append(edges, p - 1, p, p + 1, -p, -(p - 1), -(p + 1));
        }
        // int/long boundary: an int cast in paired emission overflows
        // past ~2^31, and the digit-pair remainder past ~10^11.
        edges = append(edges, (1L << 31) - 1, 1L << 31, (1L << 31) + 1,
                (1L << 32) - 1, 1L << 32, (1L << 32) + 1,
                99_999_999_999L, 100_000_000_000L, 100_000_000_001L,
                999_999_999_999L, 1_000_000_000_000L, 1_000_000_000_001L);
        for (long v : edges) {
            assertWrites(v, 2); // forces growth from the first write
            assertWrites(v, 24); // fits without growth
        }
    }

    @Test
    void writesAppendInSequenceAndForceGrowth() {
        ByteOutput out = new ByteOutput(3);
        StringBuilder expected = new StringBuilder();
        long[] sequence = {0, 7, 42, -42, 1_000_000, Long.MAX_VALUE,
                Long.MIN_VALUE, -Long.MAX_VALUE, 123456789012345L,
                -123456789012345L, 987654321098765432L};
        for (long v : sequence) {
            out.writeByte('|');
            expected.append('|');
            out.writeLong(v);
            expected.append(v);
        }
        assertEquals(expected.toString(), ascii(out));
    }

    @Test
    void allDigitPairsAndExactSizeParkOnGrow() {
        for (int i = -199; i <= 199; i++) {
            assertWrites(i, 1);
            assertWrites(i, 8);
            assertWrites(i * 100L + Math.abs(i % 100), 8);
        }
        // Exercise forExactSize park-on-first-grow mid-writeLong (positive and negative).
        for (long v : new long[]{42L, -42L, 123456789012345L, -123456789012345L, Long.MAX_VALUE, -Long.MAX_VALUE}) {
            ByteOutput exact = ByteOutput.forExactSize(4);
            exact.writeAsciiString("id:");
            exact.writeLong(v);
            assertEquals("id:" + v, ascii(exact), () -> "exact-size overflow for " + v);
        }
    }

    @Test
    void randomLongsMatchLongToString() {
        Random random = new Random(20716);
        ByteOutput out = new ByteOutput(4);
        for (int i = 0; i < 10_000; i++) {
            long v = random.nextLong();
            out.reset();
            out.writeLong(v);
            assertEquals(Long.toString(v), ascii(out), () -> "value " + v);
            // Negation exercises the sign branch on the same magnitude.
            out.reset();
            out.writeLong(-v);
            assertEquals(Long.toString(-v), ascii(out), () -> "value " + -v);
        }
    }

    @Test
    void writeIntPowerOfTenEdgesAndExactSizeZeroCopy() {
        int[] intEdges = {
                0, 1, -1, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE + 1,
                -Integer.MAX_VALUE, Short.MIN_VALUE, Short.MAX_VALUE, Byte.MIN_VALUE, Byte.MAX_VALUE
        };
        for (int p = 10; p <= 1_000_000_000; p *= 10) {
            intEdges = appendInt(intEdges, p - 1, p, p + 1, -(p - 1), -p, -(p + 1));
            if (p == 1_000_000_000) break;
        }
        // Exhaustively verify every edge across tight, exact-fit, and headroom capacities
        for (int v : intEdges) {
            String expected = Integer.toString(v);
            for (int cap : new int[]{1, 2, 4, 10, 11, 12, 24}) {
                ByteOutput out = new ByteOutput(cap);
                out.writeInt(v);
                assertEquals(expected, ascii(out), () -> "writeInt cap=" + cap + " v=" + v);
            }
            // Exact-fit forExactSize must NOT overflow or spill
            ByteOutput exact = ByteOutput.forExactSize(expected.length());
            exact.writeInt(v);
            assertEquals(expected, ascii(exact), () -> "forExactSize writeInt v=" + v);
            assertNull(exact.overflowHead, () -> "spurious overflow on exact-fit writeInt v=" + v);
            // Undersized forExactSize parks cleanly
            if (expected.length() > 1) {
                ByteOutput tight = ByteOutput.forExactSize(expected.length() - 1);
                tight.writeInt(v);
                assertEquals(expected, ascii(tight), () -> "tight forExactSize writeInt v=" + v);
            }
        }
    }

    @Test
    void writeIntExhaustiveSmallRangeAndRandomAllWidths() {
        ByteOutput out = new ByteOutput(32);
        // Every value in [-10_000, 10_000] covers all 1..4 digit jeaiii transitions + 5-digit boundary
        for (int v = -10_000; v <= 10_000; v++) {
            out.reset();
            out.writeInt(v);
            assertEquals(Integer.toString(v), ascii(out), "writeInt v=" + v);
        }
        // 50,000 random values across every digit width 1..10 (both headroom and tight buffers)
        Random rng = new Random(35700);
        int[] pow10 = {1, 10, 100, 1_000, 10_000, 100_000, 1_000_000, 10_000_000, 100_000_000, 1_000_000_000};
        for (int i = 0; i < 50_000; i++) {
            int digits = 1 + (i % 10);
            int lo = digits == 1 ? 0 : pow10[digits - 1];
            int hi = digits == 10 ? Integer.MAX_VALUE : pow10[digits] - 1;
            int v = lo + rng.nextInt(hi - lo + 1);
            if (rng.nextBoolean()) v = -v;
            out.reset();
            out.writeInt(v);
            assertEquals(Integer.toString(v), ascii(out), "writeInt random v=" + v);
            // Also verify tight-buffer fallback
            ByteOutput tiny = new ByteOutput(3);
            tiny.writeInt(v);
            assertEquals(Integer.toString(v), ascii(tiny), "writeInt tiny v=" + v);
        }
    }

    @Test
    void writeLongExactSizeZeroCopyAndAllWidths() {
        long[] edges = {
                0L, 1L, -1L, Long.MAX_VALUE, Long.MIN_VALUE, Long.MIN_VALUE + 1,
                99_999_999L, 100_000_000L, 100_000_001L,
                9_999_999_999_999_999L, 10_000_000_000_000_000L, 10_000_000_000_000_001L
        };
        for (long v : edges) {
            String expected = Long.toString(v);
            ByteOutput exact = ByteOutput.forExactSize(expected.length());
            exact.writeLong(v);
            assertEquals(expected, ascii(exact), () -> "forExactSize writeLong v=" + v);
            assertNull(exact.overflowHead, () -> "spurious overflow on exact-fit writeLong v=" + v);
        }
        // Test headroom edge: prefix leaves 1..22 bytes remaining before writeLong
        ByteOutput out = new ByteOutput(64);
        for (int rem = 1; rem <= 22; rem++) {
            for (long v : edges) {
                int cap = 10 + rem;
                ByteOutput b = new ByteOutput(cap);
                for (int k = 0; k < 10; k++) b.writeByte('x');
                b.writeLong(v);
                assertEquals("xxxxxxxxxx" + v, ascii(b), "rem=" + rem + " v=" + v);
            }
        }
        // 20,000 random longs spanning 1..19 digit widths
        Random rng = new Random(35701);
        long[] pow10 = new long[19];
        pow10[0] = 1L;
        for (int k = 1; k < 19; k++) pow10[k] = pow10[k - 1] * 10L;
        for (int i = 0; i < 20_000; i++) {
            int digits = 1 + (i % 19);
            long lo = digits == 1 ? 0L : pow10[digits - 1];
            long bound = digits == 19 ? Long.MAX_VALUE - lo : pow10[digits] - lo;
            long v = lo + Long.remainderUnsigned(rng.nextLong(), bound);
            if (rng.nextBoolean()) v = -v;
            out.reset();
            out.writeLong(v);
            assertEquals(Long.toString(v), ascii(out), "writeLong random v=" + v);
        }
    }

    private static int[] appendInt(int[] base, int... additions) {
        int[] out = Arrays.copyOf(base, base.length + additions.length);
        System.arraycopy(additions, 0, out, base.length, additions.length);
        return out;
    }

    private static void assertWrites(long v, int capacity) {
        ByteOutput out = new ByteOutput(capacity);
        out.writeLong(v);
        assertEquals(Long.toString(v), ascii(out),
                () -> "capacity " + capacity + " value " + v);
    }

    private static String ascii(ByteOutput out) {
        return new String(out.toByteArray(), StandardCharsets.US_ASCII);
    }

    private static long[] append(long[] base, long... additions) {
        long[] out = Arrays.copyOf(base, base.length + additions.length);
        System.arraycopy(additions, 0, out, base.length, additions.length);
        return out;
    }
}
