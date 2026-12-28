package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exhaustive correctness, boundary, scale-parity, limit-enforcement, and
 * virtual-thread safety tests for {@link BigNumberBytes},
 * {@link JqValues.JqCursor#readBigDecimal()},
 * {@link JqValues.JqCursor#readBigInteger()},
 * {@link JqValues#parseStrict(byte[], ParseOptions)}, and
 * {@link JqNumber#decimalValue()} deferred materialization (issue #356).
 */
class BigNumberBytesTest {

    private static final ParseOptions WIDE_OPTIONS = ParseOptions.defaults()
            .withMaxNumberLength(100_000)
            .withMaxNumberScale(100_000);

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static void assertBigDecimalParity(String lit, ParseOptions opts) {
        byte[] raw = utf8(lit);
        BigDecimal expected = new BigDecimal(lit);

        // 1. Cursor direct readBigDecimal()
        JqValues.JqCursor cursor = JqValues.strictCursor(raw, opts);
        assertTrue(cursor.beginDocument(), lit);
        BigDecimal cursorActual = cursor.readBigDecimal();
        assertNotNull(cursorActual, "cursor.readBigDecimal() returned null for " + lit);
        assertTrue(cursor.endInput(), "cursor did not consume full token for " + lit);
        assertEquals(expected, cursorActual, "cursor BigDecimal value/scale mismatch for " + lit);

        // 2. Tree parseStrict(byte[]) -> decimalValue()
        JqValue parsed = JqValues.parseStrict(raw, opts);
        assertInstanceOf(JqNumber.class, parsed);
        BigDecimal treeActual = parsed.decimalValue();
        assertEquals(expected, treeActual, "tree BigDecimal value/scale mismatch for " + lit);
    }

    private static void assertBigIntegerParity(String lit, ParseOptions opts) {
        byte[] raw = utf8(lit);
        BigInteger expected = new BigInteger(lit);

        // 1. Cursor direct readBigInteger()
        JqValues.JqCursor cursor = JqValues.strictCursor(raw, opts);
        assertTrue(cursor.beginDocument(), lit);
        BigInteger cursorActual = cursor.readBigInteger();
        assertNotNull(cursorActual, "cursor.readBigInteger() returned null for " + lit);
        assertTrue(cursor.endInput(), "cursor did not consume full token for " + lit);
        assertEquals(expected, cursorActual, "cursor BigInteger mismatch for " + lit);

        // 2. Tree parseStrict(byte[]) -> decimalValue() (deferred integer materialization)
        JqValue parsed = JqValues.parseStrict(raw, opts);
        assertInstanceOf(JqNumber.class, parsed);
        JqNumber num = (JqNumber) parsed;
        assertEquals(new BigDecimal(expected), num.decimalValue(),
                "deferred integer decimalValue mismatch for " + lit);
        if (expected.bitLength() < 64) {
            assertEquals(expected.longValue(), num.integralValueExact(), lit);
        } else {
            assertEquals(expected, num.integralValueExact(), lit);
        }
    }

    @Test
    void tierBoundariesAndSpecialPowers() {
        List<String> integers = new ArrayList<>(List.of(
                "0", "1", "-1", "42", "-42",
                "999999999999999999", "-999999999999999999",                   // 18 digits (10^18 - 1)
                "1000000000000000000", "-1000000000000000000",                 // 19 digits (10^18)
                String.valueOf(Long.MAX_VALUE),                                // 9223372036854775807
                String.valueOf(Long.MIN_VALUE),                                // -9223372036854775808
                BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE).toString(),     // 2^63
                BigInteger.valueOf(Long.MIN_VALUE).subtract(BigInteger.ONE).toString(), // -2^63 - 1
                BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE).toString(),      // 2^64 - 1
                BigInteger.ONE.shiftLeft(64).toString(),                               // 2^64
                BigInteger.ONE.shiftLeft(127).subtract(BigInteger.ONE).toString(),     // 2^127 - 1
                BigInteger.ONE.shiftLeft(127).negate().toString(),                     // -2^127
                BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE).toString(),     // 2^128 - 1
                BigInteger.ONE.shiftLeft(128).toString(),                              // 2^128
                "9".repeat(36), "-" + "9".repeat(36),                          // 36 digits (tier 2 max)
                "1" + "0".repeat(36), "-1" + "0".repeat(36),                   // 37 digits (tier 3 min)
                "9".repeat(37), "-" + "9".repeat(37),
                "9".repeat(54), "9".repeat(72), "9".repeat(180),               // exact multiples of 18
                "9".repeat(307), "9".repeat(308), "-" + "9".repeat(308),       // tier 3 max (10^308 - 1)
                "1" + "0".repeat(308), "-1" + "0".repeat(308),                 // 309 digits (tier 4 min)
                "9".repeat(309), "-" + "9".repeat(309),
                "1" + "0".repeat(615), "9".repeat(616),                        // 2 * 308
                "1" + "0".repeat(616), "9".repeat(617),                        // 2 * 308 + 1
                "1" + "0".repeat(923), "9".repeat(924), "9".repeat(925),       // 3 * 308 boundary
                "1" + "0".repeat(1231), "9".repeat(1232), "9".repeat(1233),    // 4 * 308 boundary
                "1" + "0".repeat(10_000), "-1" + "0".repeat(10_000),           // sparse right subtrees
                "1" + "0".repeat(9999) + "1",                                  // sparse with trailing 1
                "9".repeat(10_000), "-" + "9".repeat(10_000)                   // max carry at 10k digits
        ));

        for (String lit : integers) {
            assertBigIntegerParity(lit, WIDE_OPTIONS);
            assertBigDecimalParity(lit, WIDE_OPTIONS);
        }
    }

    @Test
    void everyDigitLengthFrom1To70AndLargeSizes() {
        Random rng = new Random(0x356_2026L);
        int[] lengths = new int[70 + 14];
        for (int i = 0; i < 70; i++) lengths[i] = i + 1;
        int[] large = {72, 100, 180, 307, 308, 309, 326, 615, 616, 617, 1000, 2500, 5000, 12345};
        System.arraycopy(large, 0, lengths, 70, large.length);

        for (int len : lengths) {
            String digits = randomDigits(rng, len, false);
            assertBigIntegerParity(digits, WIDE_OPTIONS);
            assertBigIntegerParity("-" + digits, WIDE_OPTIONS);
            assertBigDecimalParity(digits, WIDE_OPTIONS);
            assertBigDecimalParity("-" + digits, WIDE_OPTIONS);

            if (len >= 2) {
                int dot = Math.max(1, len / 3);
                String dec = digits.substring(0, dot) + "." + digits.substring(dot);
                assertBigDecimalParity(dec, WIDE_OPTIONS);
                assertBigDecimalParity("-" + dec, WIDE_OPTIONS);
                assertBigDecimalParity(dec + "e17", WIDE_OPTIONS);
                assertBigDecimalParity("-" + dec + "E-42", WIDE_OPTIONS);
            }
        }
    }

    @Test
    void exhaustiveDotPositionSweepAcrossAllTiers() {
        Random rng = new Random(0xD07_0356L);
        // Exercises every offset k in [0..17] inside digits18WithDot, head blocks,
        // and divide-and-conquer split boundaries (midPos - 1, midPos, midPos + 1).
        int[] sweepLengths = {19, 20, 35, 36, 37, 38, 54, 55, 308, 309, 616, 617};
        for (int len : sweepLengths) {
            String digits = randomDigits(rng, len, false);
            for (int dot = 1; dot < len; dot++) {
                // For very long numbers, test all boundary-critical positions exhaustively.
                if (len > 60 && dot > 40 && dot < len - 40
                        && Math.abs(dot - 308) > 25
                        && Math.abs(dot - (len - 308)) > 25
                        && Math.abs(dot - 616) > 25) {
                    continue;
                }
                String dec = digits.substring(0, dot) + "." + digits.substring(dot);
                assertBigDecimalParity(dec, WIDE_OPTIONS);
                if (dot % 7 == 0) {
                    assertBigDecimalParity("-" + dec, WIDE_OPTIONS);
                }
            }
        }
    }

    @Test
    void negativeZeroLeadingZerosTrailingZerosAndExponents() {
        // Plain -0 retains JqNumber.decimalValue() parity on readBigDecimal (scale 1, 0.0)
        // and yields BigInteger.ZERO on readBigInteger.
        JqValues.JqCursor negZeroCursor = JqValues.strictCursor(utf8("-0"));
        assertTrue(negZeroCursor.beginDocument());
        assertEquals(JqValues.parseStrict(utf8("-0")).decimalValue(), negZeroCursor.readBigDecimal());
        assertTrue(negZeroCursor.endInput());

        JqValues.JqCursor negZeroIntCursor = JqValues.strictCursor(utf8("-0"));
        assertTrue(negZeroIntCursor.beginDocument());
        assertEquals(BigInteger.ZERO, negZeroIntCursor.readBigInteger());
        assertTrue(negZeroIntCursor.endInput());

        String[] specialDecimals = {
                "0.0", "-0.0", "0.00", "-0.00",
                "0." + "0".repeat(20),
                "-0." + "0".repeat(20),
                "0." + "0".repeat(350),
                "-0." + "0".repeat(350),
                "0." + "0".repeat(20) + "123",
                "-0." + "0".repeat(20) + "123",
                "0." + "0".repeat(400) + "1234567890123456789012345",
                "-0." + "0".repeat(400) + "1234567890123456789012345",
                "0." + "0".repeat(50) + "9".repeat(350),
                "1.2300000000000000000000",          // trailing zeros must preserve scale
                "-1.2300000000000000000000",
                "1000000000000000000000.0000000000", // 32 digits with trailing zeros
                "0e0", "-0e0", "0e25", "-0e25", "0.00e-25", "-0.00e-25",
                "1e00000000000000000005",
                "1.234567890123456789012345678901234e+500",
                "-1.234567890123456789012345678901234E-500",
                "9".repeat(400) + "." + "0".repeat(400) + "e-100",
                "1" + "0".repeat(500) + ".0000000000000000000000e+200"
        };
        for (String lit : specialDecimals) {
            assertBigDecimalParity(lit, WIDE_OPTIONS);
        }

        // Wide 10-digit exponent within int scale range when maxNumberScale allows it
        ParseOptions hugeScale = ParseOptions.defaults()
                .withMaxNumberLength(1000)
                .withMaxNumberScale(Integer.MAX_VALUE);
        assertBigDecimalParity("1e1000000000", hugeScale);
        assertBigDecimalParity("-1.5e-1000000000", hugeScale);
        assertBigDecimalParity("1234567890123456789012345e1000000000", hugeScale);
    }

    @Test
    void readBigIntegerDeclinesNonPlainIntegerFormsWithoutAdvancing() {
        String[] declined = {
                "3.0", "1.5", "-0.0", "1e2", "1e20", "12345678901234567890.0",
                "12345678901234567890e5", "01", "-01", "-", "", "abc", "\"123\""
        };
        for (String raw : declined) {
            JqValues.JqCursor cursor = JqValues.strictCursor(utf8(raw));
            if (raw.isEmpty()) {
                assertFalse(cursor.beginDocument());
                assertNull(cursor.readBigInteger());
                continue;
            }
            assertTrue(cursor.beginDocument(), raw);
            assertNull(cursor.readBigInteger(), "expected null for " + raw);
            // Cursor must still sit at start of token so fallback re-reads cleanly
            if (raw.charAt(0) == '"') {
                assertEquals("123", cursor.readString());
            } else if ("3.0".equals(raw)) {
                assertEquals(new BigDecimal("3.0"), cursor.readBigDecimal());
            }
        }
    }

    @Test
    void enforcesMaxNumberLengthAndMaxNumberScaleBeforeAllocating() {
        ParseOptions strictLimits = ParseOptions.defaults()
                .withMaxNumberLength(30)
                .withMaxNumberScale(50);

        // Exactly at maxNumberLength=30 succeeds
        String len30Int = "1" + "2".repeat(29);
        assertBigIntegerParity(len30Int, strictLimits);
        assertBigDecimalParity(len30Int, strictLimits);

        // 31-byte integer / decimal exceeds maxNumberLength=30
        String len31Int = "1" + "2".repeat(30);
        JqValues.JqCursor c1 = JqValues.strictCursor(utf8(len31Int), strictLimits);
        assertTrue(c1.beginDocument());
        assertNull(c1.readBigInteger());
        assertNull(c1.readBigDecimal());
        assertThrows(JsonParseException.class, () -> JqValues.parseStrict(utf8(len31Int), strictLimits));

        // Sign counts toward token length
        String negLen31 = "-" + len30Int;
        JqValues.JqCursor c2 = JqValues.strictCursor(utf8(negLen31), strictLimits);
        assertTrue(c2.beginDocument());
        assertNull(c2.readBigInteger());
        assertNull(c2.readBigDecimal());
        assertThrows(JsonParseException.class, () -> JqValues.parseStrict(utf8(negLen31), strictLimits));

        // Scale exactly at 50 and -50 succeeds
        assertBigDecimalParity("12345678901234567890e-50", strictLimits);
        assertBigDecimalParity("12345678901234567890e50", strictLimits);

        // Scale 51 / -51 and absurd exponent bombs decline without allocating
        for (String overScale : new String[]{
                "12345678901234567890e-51",
                "12345678901234567890e51",
                "0e999999999999999999",
                "1.2345678901234567890e999999999999",
                "1" + "0".repeat(50_000)
        }) {
            JqValues.JqCursor c = JqValues.strictCursor(utf8(overScale), strictLimits);
            assertTrue(c.beginDocument());
            assertNull(c.readBigDecimal(), "expected decline for " + overScale.substring(0, Math.min(30, overScale.length())));
            assertNull(c.readBigInteger());
            assertThrows(JsonParseException.class, () -> JqValues.parseStrict(utf8(overScale), strictLimits));
        }

        // Scale overflow outside int range cleanly declines on cursor and falls back to double on tree parse
        ParseOptions unlimited = ParseOptions.defaults()
                .withMaxNumberLength(Integer.MAX_VALUE)
                .withMaxNumberScale(Integer.MAX_VALUE);
        String intOverflowScale = "12345678901234567890e3000000000";
        JqValues.JqCursor cOverflow = JqValues.strictCursor(utf8(intOverflowScale), unlimited);
        assertTrue(cOverflow.beginDocument());
        assertNull(cOverflow.readBigDecimal());
    }

    @Test
    void virtualThreadConcurrencySafety() throws Exception {
        Random rng = new Random(0x777_0356L);
        String[] inputs = new String[16];
        BigDecimal[] expectedDecimals = new BigDecimal[16];
        BigInteger[] expectedInts = new BigInteger[16];
        int[] sizes = {22, 34, 36, 37, 80, 150, 308, 309, 500, 616, 617, 1000, 1500, 2000, 3000, 4096};
        for (int i = 0; i < sizes.length; i++) {
            String d = randomDigits(rng, sizes[i], false);
            inputs[i] = (i % 2 == 0) ? d : "-" + d;
            expectedInts[i] = new BigInteger(inputs[i]);
            int dot = sizes[i] / 2;
            String dec = (i % 2 == 0 ? "" : "-") + d.substring(0, dot) + "." + d.substring(dot);
            expectedDecimals[i] = new BigDecimal(dec);
        }

        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Void>> futures = new ArrayList<>();
            for (int t = 0; t < 32; t++) {
                final int tid = t;
                futures.add(exec.submit((Callable<Void>) () -> {
                    for (int iter = 0; iter < 50; iter++) {
                        int idx = (tid + iter) % sizes.length;
                        JqValues.JqCursor ci = JqValues.strictCursor(utf8(inputs[idx]), WIDE_OPTIONS);
                        assertTrue(ci.beginDocument());
                        assertEquals(expectedInts[idx], ci.readBigInteger());

                        byte[] decBytes = utf8(expectedDecimals[idx].toPlainString());
                        JqValues.JqCursor cd = JqValues.strictCursor(decBytes, WIDE_OPTIONS);
                        assertTrue(cd.beginDocument());
                        assertEquals(expectedDecimals[idx], cd.readBigDecimal());
                    }
                    return null;
                }));
            }
            for (Future<Void> f : futures) {
                f.get();
            }
        }
    }

    @Test
    void swarScanDigitsMatchesAll256ByteValuesInEveryLane() {
        byte[] buf = new byte[16];
        java.util.Arrays.fill(buf, (byte) '5');
        assertEquals(16, BigNumberBytes.scanDigits(buf, 0, 16));
        for (int lane = 0; lane < 8; lane++) {
            for (int b = 0; b < 256; b++) {
                java.util.Arrays.fill(buf, (byte) '5');
                buf[lane] = (byte) b;
                boolean isDigit = b >= '0' && b <= '9';
                int expected = isDigit ? 16 : lane;
                assertEquals(expected, BigNumberBytes.scanDigits(buf, 0, 16),
                        "lane=" + lane + " byte=0x" + Integer.toHexString(b));
            }
        }
    }

    private static String randomDigits(Random rng, int len, boolean allowLeadingZero) {
        StringBuilder sb = new StringBuilder(len);
        sb.append((char) ('0' + (allowLeadingZero ? rng.nextInt(10) : 1 + rng.nextInt(9))));
        for (int i = 1; i < len; i++) {
            sb.append((char) ('0' + rng.nextInt(10)));
        }
        return sb.toString();
    }
}
