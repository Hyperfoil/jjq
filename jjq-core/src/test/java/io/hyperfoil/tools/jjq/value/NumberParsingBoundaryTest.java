package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class NumberParsingBoundaryTest {

    @Test
    void decimalFastPathMatchesCorrectlyRoundedReference() {
        Random r = new Random(0xD2C1A1);
        // Structured boundaries: every (fracCount, exponent) corner in the
        // fast-path domain against extreme significands, including the
        // exact-power boundaries (scale = fracCount - exponent = +-22) and
        // the fallback sliver beyond them.
        long[] accs = {1, 9, 99, 123456789, 99999999999999L, 31415926535897L};
        for (int k = 0; k <= 15; k++) {
            for (int e = -18; e <= 18; e++) {
                for (long acc : accs) {
                    if (Long.toString(acc).length() + k > 15) continue;
                    assertFastDecimalEqualsReference(acc, 0, k, e);
                    assertFastDecimalEqualsReference(acc, maxFrac(k), k, e);
                    assertFastDecimalEqualsReference(acc, r.nextLong() & (maxFrac(k) - 1), k, e);
                }
            }
        }
        // Random sweep over the whole domain (seeds the sliver too).
        for (int i = 0; i < 200_000; i++) {
            int intDig = r.nextInt(15) + 1;
            int k = intDig >= 15 ? 0 : r.nextInt(15 - intDig) + 1;
            int e = r.nextInt(37) - 18;
            long acc = digits(r, intDig);
            long fp = k == 0 ? 0 : digits(r, k);
            assertFastDecimalEqualsReference(acc, fp, k, e);
        }
        // Known double-rounding class from the old two-step form: these
        // literals landed 1 ULP off before the single-conversion fix.
        assertFastDecimalEqualsReference(0, 1, 1, -18); // 0.1e-18
        assertFastDecimalEqualsReference(1, 0, 1, -18); // 1.0e-18
        assertFastDecimalEqualsReference(9100369612L, 499029, 6, -14);
        assertFastDecimalEqualsReference(9803480898137L, 125, 3, 18);
    }

    private static long maxFrac(int k) {
        long v = 1;
        for (int i = 0; i < k; i++) v *= 10;
        return v - 1;
    }

    private static long digits(Random r, int count) {
        long v = r.nextInt(9) + 1;
        for (int i = 1; i < count; i++) v = v * 10 + r.nextInt(10);
        return v;
    }

    /** The fast path (and the sliver fallback) must produce exactly
     * Double.parseDouble's correctly-rounded double for the literal. */
    private static void assertFastDecimalEqualsReference(long acc, long fp, int k, int e) {
        StringBuilder sb = new StringBuilder();
        sb.append(acc);
        if (k > 0) {
            sb.append('.');
            String f = Long.toString(fp);
            for (int i = f.length(); i < k; i++) sb.append('0');
            sb.append(f);
        }
        if (e != 0) sb.append('e').append(e);
        String literal = sb.toString();
        double expected = Double.parseDouble(literal);
        JqValue parsed = JqValues.parseStrict(literal.getBytes(StandardCharsets.UTF_8));
        assertTrue(parsed instanceof JqNumber, literal);
        double actual = ((JqNumber) parsed).doubleValue();
        assertEquals(Double.doubleToRawLongBits(expected), Double.doubleToRawLongBits(actual),
                "1-ULP divergence from correctly-rounded for " + literal);
    }

    @Test
    void largeIntegerBoundariesStayExact() {
        BigInteger min = BigInteger.valueOf(Long.MIN_VALUE);
        BigInteger max = BigInteger.valueOf(Long.MAX_VALUE);
        for (int delta = -1000; delta <= 1000; delta++) {
            assertInteger(min.add(BigInteger.valueOf(delta)));
            assertInteger(max.add(BigInteger.valueOf(delta)));
        }
        assertInteger(new BigInteger("18446744073709551615"));
        assertInteger(new BigInteger("18446744073709551616"));
    }

    @Test
    void leadingZerosKeepLenientValuesAndStrictRejection() {
        for (String literal : new String[]{"9223372036854775807", "-9223372036854775808",
                "9223372036854775808", "-9223372036854775809", "18446744073709551615", "7"}) {
            BigInteger expected = new BigInteger(literal);
            String padded = literal.startsWith("-")
                    ? "-" + "0".repeat(32) + literal.substring(1)
                    : "0".repeat(32) + literal;
            byte[] bytes = padded.getBytes(StandardCharsets.UTF_8);
            assertIntegerValue(expected, JqValues.parse(padded));
            assertIntegerValue(expected, JqValues.parse(bytes));
            assertThrows(IllegalArgumentException.class, () -> JqValues.parseStrict(padded));
            assertThrows(IllegalArgumentException.class, () -> JqValues.parseStrict(bytes));
        }
    }

    @Test
    void randomLargeIntegersMatchBigDecimalReference() {
        Random random = new Random(149);
        for (int i = 0; i < 1000; i++) {
            BigInteger expected = new BigInteger(64 + random.nextInt(256), random);
            assertInteger(random.nextBoolean() ? expected.negate() : expected);
        }
    }

    @Test
    void fallbackBufferReuseDoesNotMixLiterals() {
        assertInteger(new BigInteger("9".repeat(5000)));
        assertInteger(new BigInteger("18446744073709551615"));
        assertInteger(BigInteger.valueOf(Long.MIN_VALUE));
        assertInteger(new BigInteger("123456789012345678901234567890123456789012345678901234567890123456789"));
        assertInteger(BigInteger.valueOf(Long.MAX_VALUE));
    }

    @Test
    void exponentLeadingZerosCountSignificantDigitsOnly() {
        // Issue #216: the 9-digit accumulation window counted raw exponent
        // digits, so 10+ digit exponents with leading zeros truncated —
        // "1e0000000001" (10 raw, 1 significant) parsed as 1e0. Leading
        // zeros are valid JSON (RFC 8259) and not significant.
        String[] literals = {
                "1e0000000001",           // the filed case
                "1E0000000001",
                "1e0000000000000000001",  // 19 raw
                "1e0000000000000000000000000000000000000000001", // 45 raw
                "-1e0000000001",
                "1e-0000000001",
                "1e+0000000001",
                "2.5e0000000002",
                "1e01",   // 2 raw: never broken
                "1e0",    // lone zero is the value
                "1e00",   // all zeros
        };
        double[] expected = {10.0, 10.0, 10.0, 10.0, -10.0, 0.1, 10.0, 250.0, 10.0, 1.0, 1.0};
        for (int i = 0; i < literals.length; i++) {
            String literal = literals[i];
            double want = expected[i];
            for (JqValue parsed : new JqValue[]{
                    JqValues.parseStrict(literal),
                    JqValues.parseStrict(literal.getBytes(StandardCharsets.UTF_8)),
                    JqValues.parse(literal),
                    JqValues.parse(literal.getBytes(StandardCharsets.UTF_8))}) {
                JqNumber number = assertInstanceOf(JqNumber.class, parsed);
                assertEquals(want, number.doubleValue(), literal);
            }
        }
        // Value position inside a document, and the jq plain-notation
        // round trip (10.0 serializes as "10").
        assertEquals(10.0, ((io.hyperfoil.tools.jjq.value.JqObject)
                JqValues.parseStrict("{\"a\":1e0000000001}")).get("a").doubleValue());
        assertEquals("10", JqValues.parseStrict("1e0000000001").toJsonString());
        // 10+ significant digits keep the fallback and the true magnitude
        // (the pre-existing hugeExponents coverage, restated for the
        // leading-zero boundary).
        assertEquals(1.0e9, JqValues.parseStrict("1e0000000009").doubleValue());
        assertEquals(Double.POSITIVE_INFINITY,
                JqValues.parseStrict("1e" + "0".repeat(40) + "999").doubleValue());
        String hugeExponent = "1e" + "0".repeat(8) + "9999999999";
        assertEquals(Double.POSITIVE_INFINITY,
                ((JqNumber) JqValues.parse(hugeExponent)).doubleValue());
        assertThrows(IllegalArgumentException.class, () -> JqValues.parseStrict(hugeExponent));
    }

    @Test
    void decimalFallbackKeepsPrecisionAndFloatProvenance() {
        for (String literal : new String[]{"1e20", "9223372036854775807.125",
                "18446744073709551615e-2", "1.234567890123456789e20", "1e-340"}) {
            BigDecimal expected = new BigDecimal(literal);
            JqNumber fromString = assertInstanceOf(JqNumber.class, JqValues.parseStrict(literal));
            JqNumber fromBytes = assertInstanceOf(JqNumber.class,
                    JqValues.parseStrict(literal.getBytes(StandardCharsets.UTF_8)));
            assertEquals(0, expected.compareTo(fromString.decimalValue()), literal);
            assertEquals(0, expected.compareTo(fromBytes.decimalValue()), literal);
            assertTrue(fromString.isFloatLexed(), literal);
            assertTrue(fromBytes.isFloatLexed(), literal);
        }
        assertEquals("100000000000000000000", JqValues.parseStrict("1e20").toJsonString());
        assertEquals(Long.valueOf(100), JqValues.parseStrict("100.0").toJavaObject());
    }

    @Test
    void negativeIntegerZeroKeepsSignAtAnyWidth() {
        for (int width : new int[]{1, 18, 19, 20, 64, 5000}) {
            String literal = "-" + "0".repeat(width);
            JqNumber fromString = assertInstanceOf(JqNumber.class, JqValues.parse(literal));
            JqNumber fromBytes = assertInstanceOf(JqNumber.class,
                    JqValues.parse(literal.getBytes(StandardCharsets.UTF_8)));
            assertTrue(fromString.isNegativeZero(), "width " + width);
            assertTrue(fromBytes.isNegativeZero(), "width " + width);
            assertTrue(fromString.isFloatLexed(), "width " + width);
            assertTrue(fromBytes.isFloatLexed(), "width " + width);
            assertEquals(Double.valueOf(-0.0), fromString.toJavaObject());
            assertEquals("-0", fromBytes.toJsonString());
        }
    }

    @Test
    void hugeExponentsMatchDoubleReferenceWithoutWraparound() {
        // 10-digit exponents overflow int accumulation; lenient parsing still
        // matches Double.parseDouble (infinity/zero) without wraparound, while
        // strict parsing now rejects them via the numeric scale limit (#307).
        for (String literal : new String[]{"1e4294967296", "1e9999999999", "1e-4294967296"}) {
            double expected = Double.parseDouble(literal);
            for (JqValue parsed : new JqValue[]{
                    JqValues.parse(literal),
                    JqValues.parse(literal.getBytes(StandardCharsets.UTF_8))}) {
                JqNumber number = assertInstanceOf(JqNumber.class, parsed);
                assertEquals(expected, number.doubleValue(), literal);
                assertEquals(Double.toString(expected), Double.toString(number.doubleValue()), literal);
            }
            assertThrows(IllegalArgumentException.class, () -> JqValues.parseStrict(literal));
            assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseStrict(literal.getBytes(StandardCharsets.UTF_8)));
        }
        assertEquals("null", JqValues.parse("1e4294967296").toJsonString());
        assertEquals("0", JqValues.parse("1e-4294967296").toJsonString());
    }

    @Test
    void integralJavaConversionKeepsTypesAcrossDecimalScales() {
        for (String literal : new String[]{"18446744073709551615.000", "-9223372036854775809.0",
                "1e20", "1000000000000000000000000000000000000000"}) {
            BigInteger expected = new BigDecimal(literal).toBigIntegerExact();
            assertEquals(expected, JqValues.parseStrict(literal).toJavaObject(), literal);
        }
        assertEquals(Long.valueOf(0), JqValues.parseStrict("0e40").toJavaObject());
        assertEquals(Long.valueOf(0), JqValues.parseStrict("0.000000000000000000000000").toJavaObject());
        assertEquals(Long.valueOf(Long.MAX_VALUE), JqValues.parseStrict("9223372036854775807.000").toJavaObject());
        assertEquals(Long.valueOf(Long.MIN_VALUE), JqValues.parseStrict("-9223372036854775808.000").toJavaObject());
    }

    private static final ParseOptions BIG_INTEGER_OPTIONS =
            ParseOptions.defaults().withMaxNumberLength(6_000);

    private static void assertInteger(BigInteger expected) {
        String text = expected.toString();
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        assertIntegerValue(expected, JqValues.parseStrict(text, BIG_INTEGER_OPTIONS));
        assertIntegerValue(expected, JqValues.parseStrict(bytes, BIG_INTEGER_OPTIONS));
        assertIntegerValue(expected, JqValues.parse(text));
        assertIntegerValue(expected, JqValues.parse(bytes));
    }

    private static void assertIntegerValue(BigInteger expected, JqValue parsed) {
        JqNumber number = assertInstanceOf(JqNumber.class, parsed);
        assertEquals(0, new BigDecimal(expected).compareTo(number.decimalValue()), expected.toString());
        assertFalse(number.isFloatLexed(), expected.toString());
        Object javaValue = number.toJavaObject();
        if (expected.bitLength() < Long.SIZE) {
            assertEquals(Long.valueOf(expected.longValueExact()), javaValue, expected.toString());
        } else {
            assertEquals(expected, javaValue, expected.toString());
        }
    }
}
