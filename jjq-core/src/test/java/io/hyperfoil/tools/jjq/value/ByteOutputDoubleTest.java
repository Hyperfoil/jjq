package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Rendering pin for {@link ByteOutput#writeDouble(double)}: every branch
 * (integral delegation to {@link ByteOutput#writeLong}, the fractional
 * range, and the extreme-magnitude BigDecimal path) must produce
 * byte-identical text to the previous {@code Double.toString}-based
 * rendering, across bit-pattern edges and randomized values.
 */
class ByteOutputDoubleTest {

    @Test
    void finiteDoublesKeepExistingRenderingAcrossBitPatterns() {
        double[] edges = {-0.0, 0.0, 3.0, 98.5, -2.5, Double.MIN_VALUE, -Double.MIN_VALUE,
                Double.MAX_VALUE, -Double.MAX_VALUE, 1e-3, Math.nextDown(1e-3), Math.nextUp(1e-3),
                -1e-3, Math.nextUp(-1e-3), Math.nextDown(-1e-3), 1e15, Math.nextDown(1e15),
                Math.nextUp(1e15), -1e15, Math.nextUp(-1e15), Math.nextDown(-1e15),
                (double) Long.MIN_VALUE, (double) Long.MAX_VALUE};
        ByteOutput out = new ByteOutput(32);
        {
            for (double value : edges) {
                assertFinite(out, value, 31);
            }
            Random random = new Random(20724);
            for (int i = 0; i < 5000; i++) {
                double value = Double.longBitsToDouble(random.nextLong());
                if (Double.isFinite(value)) assertFinite(out, value, i & 31);
            }
        }
    }

    @Test
    void fractionalDoublesMatchDoubleToStringInCommonRange() {
        Random random = new Random(20725);
        ByteOutput out = new ByteOutput(32);
        {
            for (int i = 0; i < 20_000; i++) {
                // Values inside the fractional branch: scores, coordinates,
                // metrics magnitudes — the shapes the retained builder serves.
                double value = Math.pow(10, random.nextInt(12) - 3) * (1 + random.nextDouble());
                if (random.nextBoolean()) value = -value;
                final double fv = value;
                out.reset();
                out.writeDouble(fv);
                assertEquals(Double.toString(fv),
                        new String(out.toByteArray(), StandardCharsets.US_ASCII),
                        () -> "bits " + Long.toHexString(Double.doubleToRawLongBits(fv)));
            }
        }
    }

    /** The previous rendering, branch for branch, as the reference. */
    private static void assertFinite(ByteOutput out, double value, int padding) {
        final double v = value;
        String prefix = "x".repeat(padding);
        String expected;
        if (Double.doubleToRawLongBits(value) == Long.MIN_VALUE) {
            expected = prefix + "-0";
        } else {
            long asLong = (long) value;
            if ((double) asLong == value) {
                expected = prefix + asLong;
            } else if ((value > 1e-3 && value < 1e15) || (value < -1e-3 && value > -1e15)) {
                expected = prefix + Double.toString(value);
            } else {
                expected = prefix + BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
            }
        }
        out.reset();
        out.writeAsciiString(prefix);
        out.writeDouble(value);
        assertEquals(expected, new String(out.toByteArray(), StandardCharsets.US_ASCII),
                () -> "bits " + Long.toHexString(Double.doubleToRawLongBits(v)));
    }
}
