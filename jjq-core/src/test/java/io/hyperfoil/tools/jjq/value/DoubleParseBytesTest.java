package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exhaustive differential, halfway-tie, subnormal, overflow/underflow, and
 * {@link ParseOptions} limit tests for {@link DoubleParseBytes} and
 * {@link JqValues.JqCursor#readDouble()} (issue #355).
 */
class DoubleParseBytesTest {

    private static void assertReadDoubleMatchesJdk(String literal) {
        assertReadDoubleMatchesJdk(literal, ParseOptions.defaults());
    }

    private static void assertReadDoubleMatchesJdk(String literal, ParseOptions opts) {
        byte[] raw = literal.getBytes(StandardCharsets.US_ASCII);
        JqValues.JqCursor c = JqValues.strictCursor(raw, opts);
        assertTrue(c.beginDocument(), "beginDocument failed for " + literal);
        assertTrue(c.readDouble(), "readDouble unexpectedly fell back for " + literal);
        assertTrue(c.endInput(), "readDouble did not consume entire token for " + literal);
        double expected = Double.parseDouble(literal);
        assertEquals(Double.doubleToRawLongBits(expected),
                Double.doubleToRawLongBits(c.doubleValue()),
                "bit mismatch for " + literal + " expected=" + expected + " actual=" + c.doubleValue());
    }

    @Test
    void pow10MantissasAndBinaryExponentApproximationAreExact() {
        long[] computed = new long[653];
        BigInteger pow10 = BigInteger.TEN;
        for (int i = 342; i >= 0; i--) {
            computed[i] = BigInteger.ONE.shiftLeft(pow10.bitLength() + 63).divide(pow10).longValue();
            pow10 = pow10.multiply(BigInteger.TEN);
        }
        pow10 = BigInteger.ONE.shiftLeft(63);
        for (int i = 343; i < 653; i++) {
            computed[i] = pow10.shiftRight(pow10.bitLength() - 64).longValue();
            pow10 = pow10.multiply(BigInteger.TEN);
        }
        assertArrayEquals(computed, DoubleParseBytes.POW10_MANTISSAS);

        // Verify ((e10 * 108853) >> 15) == floor(e10 * log2(10)) for all e10 in [-343, 309]
        for (int e10 = -343; e10 <= 309; e10++) {
            int approx = (e10 * 108853) >> 15;
            int exact = (int) Math.floor(e10 * (Math.log(10.0) / Math.log(2.0)));
            assertEquals(exact, approx, "log2(10) floor mismatch at e10=" + e10);
        }
    }

    @Test
    void trickyHalfwayTiesSubnormalsOverflowsAndUnderflowsMatchJdkBitForBit() {
        String[] cases = {
                // Standard 16-17 digit IEEE doubles & scientific notation
                "3.141592653589793",
                "-3.141592653589793",
                "0.12345678901234567",
                "-0.12345678901234567",
                "1.5e-25",
                "-1.5e-25",
                "6.02214076e23",
                "6.02214076e+23",
                "6.02214076E23",
                // Clinger 2^53 and slop boundaries
                "9007199254740992",
                "9007199254740993",
                "9007199254740992.0",
                "9007199254740993.0",
                "9007199254740992e22",
                "9007199254740993e22",
                "99999e33",
                "1e23",
                "1e37",
                "1e38",
                "8.999999999999999",
                "8.999999999999998",
                // Exact 1 + 0.5 ULP halfway tie (rounds to even -> 1.0) and +/- epsilon
                "1.00000000000000011102230246251565404236316680908203125",
                "1.00000000000000011102230246251565404236316680908203125000000001",
                "1.00000000000000011102230246251565404236316680908203124999999999",
                "-1.00000000000000011102230246251565404236316680908203125",
                "-1.00000000000000011102230246251565404236316680908203125000000001",
                // Exact 1 + 1.5 ULP halfway tie (odd mantissa -> rounds up to 1 + 2 ULP)
                "1.00000000000000033306690738754696212708950042724609375",
                "1.00000000000000033306690738754696212708950042724609374999999999",
                // Famous Clinger / Lemire / David Gay halfway tests
                "72057594037927936e-1",
                "7205759403792793.5",
                "7205759403792792.5",
                "18014398509481984.5",
                "18014398509481985.5",
                "9223372036854775807",
                "9223372036854775808",
                "-9223372036854775808",
                "922337203685477580.8",
                "922337203685477580.9999999",
                "999999999999999999.5",
                "99999999999999999999999999999999999999",
                // Double.MAX_VALUE and overflow halfway boundary
                "1.7976931348623157e308",
                "-1.7976931348623157e308",
                "1.797693134862315807937289714053e308",
                "1.7976931348623158079372897140531e308",
                "1.7976931348623159e308",
                "-1.7976931348623159e308",
                "1e309",
                "-1e309",
                "1e310",
                "-1e310",
                "1e9999",
                "-1e9999",
                // Normal / subnormal boundary (Double.MIN_NORMAL)
                "2.2250738585072014e-308",
                "2.2250738585072013e-308",
                "2.2250738585072012e-308",
                "2.2250738585072011e-308",
                "2.225073858507201e-308",
                "2.2250738585072009e-308",
                // Double.MIN_VALUE and underflow halfway boundary (Double.MIN_VALUE / 2)
                "4.9e-324",
                "-4.9e-324",
                "4.9406564584124654e-324",
                "2.4703282292062327e-324",
                "-2.4703282292062327e-324",
                "2.4703282292062328e-324",
                "-2.4703282292062328e-324",
                "2.470328229206232720882584525915e-324",
                "2.470328229206232720882584525916e-324",
                "1e-324",
                "-1e-324",
                "1e-342",
                "9.223372036854775807e-342",
                "1e-343",
                "9.223372036854775807e-343",
                "1e-344",
                "-1e-400",
                "-1e-9999",
                // Negative zero forms
                "-0", "-0.0", "-0.00000000000000000000", "-0e100", "-0e-100",
                // Long leading-zero fractional runs & wide decimal integers
                "0." + "0".repeat(300) + "1e300",
                "0." + "0".repeat(300) + "12345678901234567e300",
                "0." + "0".repeat(350) + "1",
                "1" + "0".repeat(308),
                "1" + "0".repeat(309),
                "1" + "0".repeat(300) + ".5e-300",
                "123456789012345678901234567890.12345678901234567890e-25"
        };
        for (String lit : cases) {
            assertReadDoubleMatchesJdk(lit);
        }
    }

    @Test
    void oneMillionRandomDoubleRoundTripsMatchJdkBitForBit() {
        Random rnd = new Random(35501);
        int tested = 0;
        while (tested < 1_000_000) {
            long bits = rnd.nextLong();
            double d = Double.longBitsToDouble(bits);
            if (!Double.isFinite(d)) continue;
            assertReadDoubleMatchesJdk(Double.toString(d));
            tested++;
        }
    }

    @Test
    void twoHundredThousandRandomHighDigitAndScientificLiteralsMatchJdkBitForBit() {
        Random rnd = new Random(35502);
        StringBuilder sb = new StringBuilder(64);
        for (int i = 0; i < 200_000; i++) {
            sb.setLength(0);
            if (rnd.nextBoolean()) sb.append('-');
            int sigLen = switch (i & 7) {
                case 0 -> 15;
                case 1 -> 16;
                case 2 -> 17;
                case 3 -> 18;
                case 4 -> 19;
                case 5 -> 20;
                case 6 -> 25;
                default -> 1 + rnd.nextInt(38);
            };
            int dotPos = rnd.nextInt(sigLen + 1); // 0 -> "0.<digits>", sigLen -> integer
            if (dotPos == 0) {
                sb.append("0.");
                if ((i & 15) == 0) {
                    int leadingZeros = 1 + rnd.nextInt(25);
                    for (int z = 0; z < leadingZeros; z++) sb.append('0');
                }
            }
            for (int d = 0; d < sigLen; d++) {
                if (d == dotPos && dotPos > 0) sb.append('.');
                int digit = d == 0 ? 1 + rnd.nextInt(9) : rnd.nextInt(10);
                sb.append((char) ('0' + digit));
            }
            int expMode = i % 5;
            if (expMode != 0) {
                sb.append(rnd.nextBoolean() ? 'e' : 'E');
                int exp = switch (expMode) {
                    case 1 -> rnd.nextInt(61) - 30;       // near Clinger / Moderate boundary
                    case 2 -> rnd.nextInt(680) - 350;     // full IEEE exponent range + edges
                    case 3 -> -345 + rnd.nextInt(45);     // subnormal & underflow zone
                    default -> 295 + rnd.nextInt(25);     // MAX_VALUE & overflow zone
                };
                if (exp >= 0 && rnd.nextBoolean()) sb.append('+');
                sb.append(exp);
            }
            assertReadDoubleMatchesJdk(sb.toString());
        }
    }

    @Test
    void parseOptionsLimitsAreEnforcedIdenticallyToFallback() {
        // maxNumberLength boundary (token length 19: "1234567890123456789")
        String tok19 = "1234567890123456789";
        assertReadDoubleMatchesJdk(tok19, ParseOptions.defaults().withMaxNumberLength(19));
        JqValues.JqCursor tooLong = JqValues.strictCursor(
                tok19.getBytes(StandardCharsets.US_ASCII),
                ParseOptions.defaults().withMaxNumberLength(18));
        assertTrue(tooLong.beginDocument());
        assertFalse(tooLong.readDouble(), "must decline when token exceeds maxNumberLength");
        assertEquals(JqValues.JqCursor.ValueKind.NUMBER, tooLong.peekValue(), "cursor must not advance");

        // maxNumberScale boundary (scale = rawFracCount - exp)
        String scale50 = "1.5e-49"; // scale = 1 - (-49) = 50
        assertReadDoubleMatchesJdk(scale50, ParseOptions.defaults().withMaxNumberScale(50));
        JqValues.JqCursor tooScaled = JqValues.strictCursor(
                scale50.getBytes(StandardCharsets.US_ASCII),
                ParseOptions.defaults().withMaxNumberScale(49));
        assertTrue(tooScaled.beginDocument());
        assertFalse(tooScaled.readDouble(), "must decline when scale exceeds maxNumberScale");
        assertEquals(JqValues.JqCursor.ValueKind.NUMBER, tooScaled.peekValue());

        // Huge raw fraction zeros count toward maxNumberScale even when m10 == 0
        String zeroScale60 = "0." + "0".repeat(60);
        assertReadDoubleMatchesJdk(zeroScale60, ParseOptions.defaults().withMaxNumberScale(60));
        JqValues.JqCursor zeroTooScaled = JqValues.strictCursor(
                zeroScale60.getBytes(StandardCharsets.US_ASCII),
                ParseOptions.defaults().withMaxNumberScale(59));
        assertTrue(zeroTooScaled.beginDocument());
        assertFalse(zeroTooScaled.readDouble());

        // Wide maxNumberScale accepts 10-digit exponents (overflow/underflow) while default rejects them
        ParseOptions wideScale = ParseOptions.defaults().withMaxNumberScale(Integer.MAX_VALUE);
        assertReadDoubleMatchesJdk("1e1234567890", wideScale);
        assertReadDoubleMatchesJdk("-1e1234567890", wideScale);
        assertReadDoubleMatchesJdk("1e-1234567890", wideScale);
        assertReadDoubleMatchesJdk("-1e-1234567890", wideScale);
        JqValues.JqCursor defaultRejected = JqValues.strictCursor(
                "1e1234567890".getBytes(StandardCharsets.US_ASCII), ParseOptions.defaults());
        assertTrue(defaultRejected.beginDocument());
        assertFalse(defaultRejected.readDouble());
    }

    @Test
    void parseDecimalOrExpBytesPreservesExactBigDecimalSemanticsFor16To18DigitsAndScientific() {
        String[] literals = {
                "3.141592653589793",
                "-3.141592653589793",
                "0.12345678901234567",
                "8.999999999999999",
                "9007199254740993.0",
                "1234567890123456.78",
                "1.5e-25",
                "-1.5e-25",
                "6.02214076e23",
                "1e20",
                "1e-340",
                "1.2345678901234567e-300",
                "0.00000000000000000"
        };
        for (String lit : literals) {
            BigDecimal expectedBd = new BigDecimal(lit);
            JqNumber expected = JqNumber.of(expectedBd, true);
            JqNumber parsedBytes = assertInstanceOf(JqNumber.class,
                    JqValues.parseStrict(lit.getBytes(StandardCharsets.UTF_8)), lit);
            JqNumber parsedStr = assertInstanceOf(JqNumber.class,
                    JqValues.parseStrict(lit), lit);

            assertEquals(0, expectedBd.compareTo(parsedBytes.decimalValue()), "decimalValue for " + lit);
            assertEquals(expectedBd.scale(), parsedBytes.decimalValue().scale(), "scale for " + lit);
            assertEquals(expected.toJsonString(), parsedBytes.toJsonString(), "toJsonString for " + lit);
            assertEquals(Double.doubleToRawLongBits(expected.doubleValue()),
                    Double.doubleToRawLongBits(parsedBytes.doubleValue()), "doubleValue for " + lit);
            assertEquals(expected.isFloatLexed(), parsedBytes.isFloatLexed(), "isFloatLexed for " + lit);
            assertEquals(parsedStr.decimalValue(), parsedBytes.decimalValue(), "string vs bytes for " + lit);
        }
    }
}
