package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Differential tests for {@link ByteOutput#writeBigDecimal(BigDecimal)},
 * {@link ByteOutput#writeJavaBigDecimal(BigDecimal)}, and
 * {@link ByteOutput#writeBigInteger(BigInteger)} (issue #351).
 */
class ByteOutputBigNumberTest {

    private static String jqBytes(BigDecimal bd) {
        ByteOutput out = new ByteOutput(16);
        out.writeBigDecimal(bd);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String javaBytes(BigDecimal bd) {
        ByteOutput out = new ByteOutput(16);
        out.writeJavaBigDecimal(bd);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String bigIntBytes(BigInteger bi) {
        ByteOutput out = new ByteOutput(16);
        out.writeBigInteger(bi);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void assertDecimalParity(BigDecimal bd) {
        String expectedJq = JqNumber.of(bd).toJsonString();
        assertEquals(expectedJq, jqBytes(bd), "jq writeBigDecimal mismatch for " + bd + " (scale=" + bd.scale() + ")");

        // Also verify JqNumber.appendToBytes and JqValues.appendJsonDecimal agree
        ByteOutput nOut = new ByteOutput(16);
        JqNumber.of(bd).appendToBytes(nOut);
        assertEquals(expectedJq, new String(nOut.toByteArray(), StandardCharsets.UTF_8),
                "JqNumber.appendToBytes mismatch for " + bd);

        ByteOutput vOut = new ByteOutput(16);
        JqValues.appendJsonDecimal(vOut, bd);
        assertEquals(expectedJq, new String(vOut.toByteArray(), StandardCharsets.UTF_8),
                "JqValues.appendJsonDecimal mismatch for " + bd);

        String expectedJava = bd.toString();
        assertEquals(expectedJava, javaBytes(bd),
                "writeJavaBigDecimal mismatch for " + bd + " (scale=" + bd.scale() + ")");

        ByteOutput jOut = new ByteOutput(16);
        JqValues.appendJavaDecimal(jOut, bd);
        assertEquals(expectedJava, new String(jOut.toByteArray(), StandardCharsets.UTF_8),
                "JqValues.appendJavaDecimal mismatch for " + bd);
    }

    @Test
    void nullInputsRenderNullLiteral() {
        assertEquals("null", jqBytes(null));
        assertEquals("null", javaBytes(null));
        assertEquals("null", bigIntBytes(null));

        ByteOutput out = new ByteOutput(16);
        JqValues.appendJsonDecimal(out, null);
        out.writeByte(',');
        JqValues.appendJavaDecimal(out, null);
        out.writeByte(',');
        JqValues.appendJsonBigInteger(out, null);
        assertEquals("null,null,null", new String(out.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test
    void zerosAcrossAllScales() {
        int[] scales = {
                Integer.MIN_VALUE, -1000, -25, -21, -20, -7, -6, -1,
                0, 1, 2, 5, 6, 7, 8, 19, 20, 21, 25, 1000, Integer.MAX_VALUE
        };
        for (int scale : scales) {
            BigDecimal z = new BigDecimal(BigInteger.ZERO, scale);
            assertEquals("0", jqBytes(z), "jq zero scale=" + scale);
            assertEquals(z.toString(), javaBytes(z), "java zero scale=" + scale);
        }
        assertDecimalParity(BigDecimal.valueOf(-0.0));
        assertDecimalParity(new BigDecimal("-0.000"));
    }

    @Test
    void compactAndBoundaryBigDecimals() {
        String[] literals = {
                "0", "0.0", "0.00", "-0.0", "1", "-1", "9", "-9", "10", "-10",
                "99", "100", "100.00", "0.1", "0.5", "0.05", "0.000001", "0.0000001",
                "12.34", "-12.34", "12.3400", "123456.789000", "0.00000000000000000001",
                "0.000000000000000000001", "0.000001234567890123456",
                "0.0000001234567890123456", "1234.567890123456789012345",
                "0.00000123456789012345678901", "0.000000123456789012345678901",
                "1E+1", "1E+20", "1E+21", "-1E+20", "-1E+21", "1.23E+25", "-1.23E-25",
                "999999999999999999", "-999999999999999999",
                "1000000000000000000", "-1000000000000000000",
                "9223372036854775807", "-9223372036854775808",
                "9223372036854775808", "-9223372036854775809",
                "9999999999999999999", "-9999999999999999999",
                "10000000000000000000", "100000000000000000000", "1000000000000000000000",
                "18446744073709551615", "18446744073709551616",
                "1234567890123456789012345678901234567890.123456789000",
                "-10000000000000000000000000000000000000001.00000000000000000001",
                "1" + "0".repeat(350) + "7",
                "-" + "9".repeat(600) + "." + "0".repeat(15) + "1000",
                "1" + "0".repeat(600)
        };
        for (String lit : literals) {
            assertDecimalParity(new BigDecimal(lit));
        }

        // Long.MIN_VALUE and Long.MAX_VALUE unscaled across critical scales
        BigInteger[] edgeUnscaled = {
                BigInteger.ONE, BigInteger.ONE.negate(),
                BigInteger.valueOf(10), BigInteger.valueOf(-1000),
                BigInteger.valueOf(999_999_999_999_999_999L),
                BigInteger.valueOf(-999_999_999_999_999_999L),
                BigInteger.valueOf(Long.MAX_VALUE),
                BigInteger.valueOf(Long.MIN_VALUE),
                BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE),
                BigInteger.valueOf(Long.MIN_VALUE).subtract(BigInteger.ONE),
                BigInteger.TEN.pow(18),
                BigInteger.TEN.pow(19),
                BigInteger.TEN.pow(20),
                BigInteger.TEN.pow(21),
                BigInteger.TEN.pow(40).add(BigInteger.ONE)
        };
        int[] scales = {-25, -21, -20, -19, -7, -6, -1, 0, 1, 5, 6, 7, 18, 19, 20, 21, 25, 26, 30};
        for (BigInteger u : edgeUnscaled) {
            for (int scale : scales) {
                assertDecimalParity(new BigDecimal(u, scale));
            }
        }

        // Extreme int scales (non-trailing-zero unscaled: valid in both jq and java modes)
        assertDecimalParity(new BigDecimal(BigInteger.ONE, Integer.MAX_VALUE));
        assertDecimalParity(new BigDecimal(BigInteger.ONE, Integer.MIN_VALUE));
        assertDecimalParity(new BigDecimal(BigInteger.valueOf(-12345), Integer.MIN_VALUE));
        assertDecimalParity(new BigDecimal(BigInteger.valueOf(Long.MIN_VALUE), Integer.MIN_VALUE));
        assertDecimalParity(new BigDecimal(BigInteger.valueOf(Long.MIN_VALUE), Integer.MAX_VALUE));

        // Scale underflow on stripTrailingZeros (10E+2147483648) matches BigDecimal.stripTrailingZeros()
        BigDecimal underflowCompact = new BigDecimal(BigInteger.TEN, Integer.MIN_VALUE);
        assertEquals(underflowCompact.toString(), javaBytes(underflowCompact));
        assertThrows(ArithmeticException.class, () -> jqBytes(underflowCompact));

        BigDecimal underflowLarge = new BigDecimal(BigInteger.TEN.pow(25), Integer.MIN_VALUE);
        assertEquals(underflowLarge.toString(), javaBytes(underflowLarge));
        assertThrows(ArithmeticException.class, () -> jqBytes(underflowLarge));
    }

    @Test
    void bigIntegerBoundariesAndChunkSplitting() {
        BigInteger[] cases = {
                BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE.negate(),
                BigInteger.valueOf(9), BigInteger.valueOf(-9),
                BigInteger.valueOf(10), BigInteger.valueOf(-10),
                BigInteger.valueOf(99), BigInteger.valueOf(-99),
                BigInteger.valueOf(100), BigInteger.valueOf(-100),
                BigInteger.valueOf(Long.MAX_VALUE),
                BigInteger.valueOf(Long.MIN_VALUE),
                BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE),
                BigInteger.valueOf(Long.MIN_VALUE).subtract(BigInteger.ONE),
                BigInteger.ONE.shiftLeft(63), BigInteger.ONE.shiftLeft(63).negate(),
                BigInteger.ONE.shiftLeft(64), BigInteger.ONE.shiftLeft(64).negate(),
                BigInteger.ONE.shiftLeft(119).subtract(BigInteger.ONE),
                BigInteger.ONE.shiftLeft(119),
                BigInteger.ONE.shiftLeft(120),
                BigInteger.ONE.shiftLeft(122).subtract(BigInteger.ONE),
                BigInteger.ONE.shiftLeft(122),
                BigInteger.ONE.shiftLeft(123),
                BigInteger.ONE.shiftLeft(128), BigInteger.ONE.shiftLeft(128).negate(),
                BigInteger.TEN.pow(18).subtract(BigInteger.ONE),
                BigInteger.TEN.pow(18),
                BigInteger.TEN.pow(18).add(BigInteger.ONE),
                BigInteger.TEN.pow(36).subtract(BigInteger.ONE),
                BigInteger.TEN.pow(36),
                BigInteger.TEN.pow(36).add(BigInteger.ONE),
                BigInteger.TEN.pow(72),
                BigInteger.TEN.pow(72).add(BigInteger.valueOf(7)),
                BigInteger.TEN.pow(144).add(BigInteger.TEN.pow(36)).add(BigInteger.ONE),
                BigInteger.TEN.pow(288).negate(),
                // Exercises lazy pow10Squares growth beyond initial 10^288 table
                BigInteger.TEN.pow(600).add(BigInteger.TEN.pow(300)).add(BigInteger.valueOf(42)),
                BigInteger.TEN.pow(1200).subtract(BigInteger.ONE).negate()
        };
        for (BigInteger bi : cases) {
            assertEquals(bi.toString(), bigIntBytes(bi), "writeBigInteger mismatch for " + bi);
            ByteOutput out = new ByteOutput(8);
            JqValues.appendJsonBigInteger(out, bi);
            assertEquals(bi.toString(), new String(out.toByteArray(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void exactSizeBufferParkOnFirstGrowSafety() {
        BigDecimal[] samples = {
                new BigDecimal("12345.6700"),
                new BigDecimal("-0.000012345"),
                new BigDecimal("1.234567890123456789012345678901234567890123456789E+45"),
                new BigDecimal("1234567890123456789012345678901234567890.00000000000000000001"),
                new BigDecimal("-" + "9".repeat(120) + ".12345000")
        };
        for (BigDecimal bd : samples) {
            String expectedJq = JqNumber.of(bd).toJsonString();
            String expectedJava = bd.toString();
            for (int cap : new int[]{1, 4, 16, expectedJq.length() - 1, expectedJq.length(), expectedJq.length() + 4}) {
                if (cap <= 0) continue;
                ByteOutput outJq = ByteOutput.forExactSize(cap);
                outJq.writeByte('[');
                outJq.writeBigDecimal(bd);
                outJq.writeByte(']');
                assertEquals("[" + expectedJq + "]",
                        new String(outJq.toByteArray(), StandardCharsets.UTF_8),
                        "forExactSize jq cap=" + cap + " bd=" + bd);

                ByteOutput outJava = ByteOutput.forExactSize(cap);
                outJava.writeByte('[');
                outJava.writeJavaBigDecimal(bd);
                outJava.writeByte(']');
                assertEquals("[" + expectedJava + "]",
                        new String(outJava.toByteArray(), StandardCharsets.UTF_8),
                        "forExactSize java cap=" + cap + " bd=" + bd);
            }
        }
    }

    @Test
    void randomizedDifferentialParity() {
        Random rng = new Random(0x351_CAFEL);
        for (int i = 0; i < 4000; i++) {
            int bits = switch (i % 5) {
                case 0 -> 1 + rng.nextInt(30);   // small compact
                case 1 -> 31 + rng.nextInt(29);  // up to 18 digits compact
                case 2 -> 59 + rng.nextInt(8);   // 18..20 digit boundary
                case 3 -> 67 + rng.nextInt(120); // medium BigInteger (21..56 digits)
                default -> 187 + rng.nextInt(500); // large BigInteger (57..200+ digits)
            };
            BigInteger u = new BigInteger(bits, rng);
            if (rng.nextInt(4) == 0 && u.signum() != 0) {
                // Inject trailing zeros to stress stripping
                u = u.multiply(BigInteger.TEN.pow(1 + rng.nextInt(25)));
            }
            if (rng.nextBoolean()) {
                u = u.negate();
            }
            int scale = rng.nextInt(81) - 40; // [-40, 40]
            assertDecimalParity(new BigDecimal(u, scale));
        }

        for (int i = 0; i < 2000; i++) {
            int bits = rng.nextInt(1000);
            BigInteger bi = new BigInteger(bits, rng);
            if (rng.nextBoolean()) bi = bi.negate();
            assertEquals(bi.toString(), bigIntBytes(bi), "random BigInteger bits=" + bits);
        }
    }

    @Test
    void everyBitLength63To125AndPaddedRemainderParity() {
        Random rng = new Random(0x120_B175L);
        BigInteger ten36 = BigInteger.TEN.pow(36);
        for (int bits = 63; bits <= 125; bits++) {
            BigInteger pow2 = BigInteger.ONE.shiftLeft(bits - 1);
            BigInteger max = BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE);
            for (BigInteger bi : new BigInteger[]{pow2, max, pow2.add(BigInteger.ONE)}) {
                assertEquals(bi.toString(), bigIntBytes(bi), "edge bits=" + bits);
                assertEquals(bi.negate().toString(), bigIntBytes(bi.negate()), "neg edge bits=" + bits);
                assertDecimalParity(new BigDecimal(bi, 12));
                // Also exercise writePaddedBigInteger(..., k=1) by embedding in 10^36 + remainder
                if (bi.compareTo(ten36) < 0) {
                    BigInteger withHigh = ten36.add(bi);
                    assertEquals(withHigh.toString(), bigIntBytes(withHigh), "padded k=1 bits=" + bits);
                }
            }
            for (int t = 0; t < 20; t++) {
                BigInteger bi = new BigInteger(bits - 1, rng).setBit(bits - 1);
                assertEquals(bi.toString(), bigIntBytes(bi), "rand bits=" + bits);
                assertDecimalParity(new BigDecimal(bi, 21));
            }
        }
    }

    @Test
    void jqNumberOfDecimalFastFoldingBoundaries() {
        // Exact integral BigDecimals with scale > 0 must still fold to long-backed JqNumber
        String[] integralLongCases = {
                "0.0", "0.000000000000000000000", "3.000000000000000000000",
                "-3.000000000000000000000",
                "9223372036854775807.00000", "-9223372036854775808.00000",
                "1.000000000000000000000000000000"
        };
        for (String s : integralLongCases) {
            BigDecimal bd = new BigDecimal(s);
            for (boolean floatLexed : new boolean[]{false, true}) {
                JqNumber n = JqNumber.of(bd, floatLexed);
                assertTrue(n.isLongBacked(), "expected long-backed for " + s + " floatLexed=" + floatLexed);
                assertEquals(bd.longValueExact(), n.longValue());
                assertEquals(bd.compareTo(n.decimalValue()), 0);
                if (floatLexed) {
                    assertEquals(bd.scale(), n.decimalValue().scale());
                }
            }
        }
        // Non-integral or beyond-long BigDecimals must stay BigDecimal-backed
        String[] bigDecimalCases = {
                "9223372036854775808.0000", "-9223372036854775809.0000",
                "12345678901234567890.00",
                "0.123456789012345678901", "-0.123456789012345678901",
                "3.141592653589793238457", "-3.141592653589793238457",
                "3.141592653589793238456", // even (divisible by 8, not 2^21)
                "3.000000000000000000002", // even, non-integral
                // Exact multiple of 2^21 but not 5^21 (triggers getLowestSetBit() >= scale fallback)
                new BigDecimal(BigInteger.valueOf(3).shiftLeft(21), 21).toPlainString()
        };
        for (String s : bigDecimalCases) {
            BigDecimal bd = new BigDecimal(s);
            for (boolean floatLexed : new boolean[]{false, true}) {
                JqNumber n = JqNumber.of(bd, floatLexed);
                assertFalse(n.isLongBacked(), "expected BigDecimal-backed for " + s + " floatLexed=" + floatLexed);
                assertEquals(0, bd.compareTo(n.decimalValue()));
                assertDecimalParity(bd);
            }
        }
    }
}
