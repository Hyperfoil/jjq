package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exhaustive correctness, boundary, and exact-capacity tests for issue #358:
 * <ul>
 *   <li>4-digit SWAR validation/parsing ({@link SwarUtil#isFourDigitsDec}, {@link SwarUtil#parseFourDigitsDec})</li>
 *   <li>4-digit SWAR in {@link JqValues.JqCursor#readInt}, {@link JqValues.JqCursor#readLong},
 *       and {@link JqValues.JqCursor#readDouble}</li>
 *   <li>Packed {@code VarHandle} stores in {@link ByteOutput} ({@code escapeWindow}
 *       and {@code writeUTF8}) including {@link ByteOutput#forExactSize}</li>
 * </ul>
 */
class SwarMicroOptTest {

    // -------------------------------------------------------------------------
    // SwarUtil 4-digit SWAR
    // -------------------------------------------------------------------------

    @Test
    void fourDigitsSwarAllTenThousandValidValues() {
        byte[] buf = new byte[4];
        for (int n = 0; n < 10_000; n++) {
            final int expected = n;
            buf[0] = (byte) ('0' + (n / 1000));
            buf[1] = (byte) ('0' + ((n / 100) % 10));
            buf[2] = (byte) ('0' + ((n / 10) % 10));
            buf[3] = (byte) ('0' + (n % 10));
            int dec = SwarUtil.loadIntLE(buf, 0) - 0x30303030;
            assertTrue(SwarUtil.isFourDigitsDec(dec), () -> "expected valid for " + expected);
            assertEquals(expected, SwarUtil.parseFourDigitsDec(dec), () -> "wrong parse for " + expected);
        }
    }

    @Test
    void fourDigitsSwarEveryByteInEveryLaneAndBorrowEdgeCases() {
        byte[] buf = new byte[4];
        for (byte fill : new byte[]{'0', '1', '5', '9'}) {
            for (int lane = 0; lane < 4; lane++) {
                final int laneIdx = lane;
                for (int b = 0; b < 256; b++) {
                    final int bv = b;
                    Arrays.fill(buf, fill);
                    buf[lane] = (byte) b;
                    int dec = SwarUtil.loadIntLE(buf, 0) - 0x30303030;
                    boolean expected = b >= '0' && b <= '9';
                    assertEquals(expected, SwarUtil.isFourDigitsDec(dec),
                            () -> "lane=" + laneIdx + " byte=0x" + Integer.toHexString(bv) + " fill=" + (char) fill);
                }
            }
        }
        // Adjacent-lane borrow cases where lane 0 < '0' or >= 0x80
        int[] edgeBytes = {0x00, 0x01, 0x20, 0x2F, 0x3A, 0x7F, 0x80, 0xAF, 0xB0, 0xDF, 0xFE, 0xFF};
        for (int b0 : edgeBytes) {
            for (int b1 : new int[]{'0', '1', '9', 0x3A, 0x00, 0xFF}) {
                buf[0] = (byte) b0;
                buf[1] = (byte) b1;
                buf[2] = '0';
                buf[3] = '0';
                int dec = SwarUtil.loadIntLE(buf, 0) - 0x30303030;
                assertFalse(SwarUtil.isFourDigitsDec(dec),
                        () -> "false positive for b0=0x" + Integer.toHexString(b0) + " b1=0x" + Integer.toHexString(b1));
            }
        }
    }

    // -------------------------------------------------------------------------
    // JqCursor.readInt / readLong with 4-digit SWAR
    // -------------------------------------------------------------------------

    @Test
    void cursorReadIntAndLongAcrossAllDigitWidthsAndEofBoundaries() {
        long[] values = {
                0L, 1L, -1L, 9L, -9L,
                10L, 99L, -42L,
                100L, 999L, -512L,
                1000L, 1234L, 9999L, -9999L,
                10_000L, 12_345L, 99_999L, -54_321L,
                100_000L, 654_321L, 999_999L,
                1_000_000L, 7_654_321L, 9_999_999L, -9_999_999L,
                10_000_000L, 12_345_678L, 99_999_999L, -99_999_999L,
                100_000_000L, 999_999_999L,
                Integer.MAX_VALUE, Integer.MIN_VALUE,
                (long) Integer.MAX_VALUE + 1L, (long) Integer.MIN_VALUE - 1L,
                100_000_000_000L,            // 12 digits (8 + 4)
                999_999_999_999L,            // 12 digits
                1_700_000_000_000L,          // 13 digits (epochMillis: 8 + 4 + 1)
                1_712_345_678_901L,          // 13 digits
                12_345_678_901_234L,         // 14 digits (8 + 4 + 2)
                123_456_789_012_345L,        // 15 digits (8 + 4 + 3)
                1_234_567_890_123_456L,      // 16 digits (8 + 8)
                12_345_678_901_234_567L,     // 17 digits (8 + 8 + 1)
                123_456_789_012_345_678L,    // 18 digits (8 + 8 + 2)
                Long.MAX_VALUE,              // 19 digits
                Long.MIN_VALUE,              // 19 digits negative
                -1_712_345_678_901L,
                -123_456_789_012_345L
        };

        for (long v : values) {
            String s = Long.toString(v);
            // Bare at exact EOF (tests p + 4 <= e < p + 8 and p + 12 <= e < p + 16 branches)
            // and inside an array (tests p + 8 <= e)
            String[] docs = {s, s + " ", "[" + s + ",0]"};
            for (int k = 0; k < docs.length; k++) {
                final String doc = docs[k];
                byte[] bytes = doc.getBytes(StandardCharsets.US_ASCII);
                JqValues.JqCursor cLong = JqValues.strictCursor(bytes);
                if (k == 2) {
                    assertTrue(cLong.beginArray());
                    assertTrue(cLong.nextElement());
                }
                assertTrue(cLong.readLong(), () -> "readLong failed for " + doc);
                assertEquals(v, cLong.longValue(), () -> "readLong value mismatch for " + doc);

                JqValues.JqCursor cInt = JqValues.strictCursor(bytes);
                if (k == 2) {
                    assertTrue(cInt.beginArray());
                    assertTrue(cInt.nextElement());
                }
                boolean fitsInt = v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE;
                assertEquals(fitsInt, cInt.readInt(), () -> "readInt match mismatch for " + doc);
                if (fitsInt) {
                    assertEquals((int) v, cInt.intValue(), () -> "readInt value mismatch for " + doc);
                }
            }
        }
    }

    @Test
    void cursorReadIntAndLongRejectsInvalidAndOverflowWithoutAdvancing() {
        String[] rejectBoth = {
                "0000", "01234", "00001234", "-01234",
                "1234.5", "12345678.9", "1234e2", "123456789012E1",
                "9223372036854775808", "-9223372036854775809",
                "99999999999999999999", "-"
        };
        for (String lit : rejectBoth) {
            byte[] bytes = lit.getBytes(StandardCharsets.US_ASCII);
            JqValues.JqCursor cLong = JqValues.strictCursor(bytes);
            assertFalse(cLong.readLong(), () -> "readLong should reject " + lit);
            // Cursor must remain at start so fallback parser sees the exact same token
            assertTrue(cLong.beginDocument());

            JqValues.JqCursor cInt = JqValues.strictCursor(bytes);
            assertFalse(cInt.readInt(), () -> "readInt should reject " + lit);
        }

        // maxNumberLength limit still enforced on 4-digit SWAR integers
        ParseOptions opts = ParseOptions.defaults().withMaxNumberLength(5);
        JqValues.JqCursor ok = JqValues.strictCursor("12345".getBytes(StandardCharsets.US_ASCII), opts);
        assertTrue(ok.readInt());
        assertEquals(12345, ok.intValue());
        JqValues.JqCursor tooLong = JqValues.strictCursor("123456".getBytes(StandardCharsets.US_ASCII), opts);
        assertFalse(tooLong.readInt());
    }

    // -------------------------------------------------------------------------
    // JqCursor.readDouble with 4-digit SWAR fractional scanning
    // -------------------------------------------------------------------------

    @Test
    void cursorReadDoubleSwar4BitForBitParityWithParseDouble() {
        String[] literals = {
                // Short, exact 4, 5..19+ fractional digits (positive & negative)
                "0.0", "-0.0", "0.0000", "-0.00000000",
                "0.1", "0.12", "0.123", "0.1234", "0.12345", "0.123456",
                "0.12345678", "0.123456789012", "0.12345678901234567",
                "0.000123456789", "-0.0000000123456789",
                // Many leading fractional zeros + large positive exponent (guards sigDigits / slop)
                "0.00000000000000001234e40",
                "0.0000000000000000000012345678e45",
                "0.00000000000000000000000001e35",
                // Non-zero integer + varying fractional lengths
                "1.0000", "1.2345", "12.345678", "-123.456789012345",
                "37.7749295", "-122.4194155", "3.141592653589793",
                // Exact MAX_M10_BEFORE_MUL10000 (922_337_203_685_476L) boundary & truncation cutoff
                "922.3372036854769999",
                "922.33720368547699991",
                "922.33720368547699999",
                "922.3372036854770000",
                "922.3372036854775807",
                "922.3372036854775808",
                "9.223372036854775807",
                "9.2233720368547758071",
                "9.223372036854775808",
                // Exact halfway ties with >= 4 fractional digits
                "1.00000000000000011102230246251565404236316680908203125",
                "2.22507385850720113605740979670913197593481954635164564e-308",
                "2.2250738585072012e-308",
                "1.7976931348623157e308",
                "4.9406564584124654e-324",
                // Slop range (e10 in 23..38 - sigDigits)
                "1.2345e28", "1.23456789e30", "0.12345e30",
                // Subnormal / underflow / overflow
                "1.23456789e-320", "1.23456789e-400", "1.23456789e400",
                // Trailing zeros after long mantissa
                "1.23456789012345678900000000",
                "1.23456789012345678900000001"
        };

        for (String lit : literals) {
            double expected = Double.parseDouble(lit);
            long expectedBits = Double.doubleToRawLongBits(expected);

            // Bare at exact EOF and embedded in array
            for (String doc : new String[]{lit, "[" + lit + ",1.0]"}) {
                byte[] bytes = doc.getBytes(StandardCharsets.US_ASCII);
                JqValues.JqCursor c = JqValues.strictCursor(bytes);
                if (doc.startsWith("[")) {
                    assertTrue(c.beginArray());
                    assertTrue(c.nextElement());
                }
                assertTrue(c.readDouble(), () -> "readDouble failed on " + doc);
                assertEquals(expectedBits, Double.doubleToRawLongBits(c.doubleValue()),
                        () -> "bit mismatch on " + doc + ": expected " + expected + " got " + c.doubleValue());
            }
        }
    }

    @Test
    void cursorReadDoubleRejectsInvalidFractionalSyntax() {
        for (String bad : new String[]{"0.", "1.", "-0.", "1.2345e", "1.2345e+", "00.1234"}) {
            JqValues.JqCursor c = JqValues.strictCursor(bad.getBytes(StandardCharsets.US_ASCII));
            assertFalse(c.readDouble(), () -> "readDouble should reject " + bad);
        }
    }

    // -------------------------------------------------------------------------
    // ByteOutput packed VarHandle stores (escapes + UTF-8 + forExactSize)
    // -------------------------------------------------------------------------

    @Test
    void writeUtf8MatchesJdkAcrossAllBmpCharsAndAstralBoundaries() {
        // Every BMP char U+0000..U+FFFF
        ByteOutput out = new ByteOutput(16);
        for (int cp = 0; cp <= 0xFFFF; cp++) {
            String s = String.valueOf((char) cp);
            out.reset();
            out.writeUTF8(s);
            byte[] expected = Character.isSurrogate((char) cp)
                    ? new byte[]{'?'}
                    : s.getBytes(StandardCharsets.UTF_8);
            final int code = cp;
            assertArrayEquals(expected, out.toByteArray(),
                    () -> "writeUTF8 mismatch at U+" + Integer.toHexString(code));
        }

        // Astral boundaries & sampled code points across planes 1..16
        int[] astralPoints = {
                0x10000, 0x10001, 0x103FF, 0x1F600, 0x1F680, 0x1FFFF,
                0x20000, 0x3FFFF, 0x40000, 0x80000, 0xFFFFF, 0x10FFFE, 0x10FFFF
        };
        for (int cp : astralPoints) {
            String s = new String(Character.toChars(cp));
            byte[] expected = s.getBytes(StandardCharsets.UTF_8);

            out.reset();
            out.writeUTF8(s);
            assertArrayEquals(expected, out.toByteArray(),
                    () -> "writeUTF8 astral mismatch at U+" + Integer.toHexString(cp));

            out.reset();
            out.escapeJsonToBytes(s);
            assertArrayEquals(expected, out.toByteArray(),
                    () -> "escapeJsonToBytes astral mismatch at U+" + Integer.toHexString(cp));

            out.reset();
            out.writeJsonString(s);
            byte[] quotedExpected = ("\"" + s + "\"").getBytes(StandardCharsets.UTF_8);
            assertArrayEquals(quotedExpected, out.toByteArray(),
                    () -> "writeJsonString astral mismatch at U+" + Integer.toHexString(cp));
        }
    }

    @Test
    void writeUtf8MultiWindowAndSurrogateBoundary() {
        int scratch = 8192;
        String[] cases = {
                "a".repeat(scratch - 1) + "\uD83D\uDE00" + "z",
                "a".repeat(scratch - 1) + "\uD83D" + "z",
                "a".repeat(scratch - 1) + "\uDE00" + "z",
                "é".repeat(scratch + 5),
                "€".repeat(scratch + 5),
                "\uD83D\uDE00".repeat(scratch / 2 + 5),
                ("aé€\uD83D\uDE00").repeat(3000)
        };
        for (String s : cases) {
            ByteOutput out = new ByteOutput(64);
            out.writeUTF8(s);
            byte[] expected = s.getBytes(StandardCharsets.UTF_8);
            assertArrayEquals(expected, out.toByteArray(), () -> "multi-window writeUTF8 mismatch len=" + s.length());
        }
    }

    @Test
    void controlAndSimpleEscapesMatchOracleAtAllTiers() {
        StringBuilder allControls = new StringBuilder();
        for (int c = 0; c < 0x20; c++) {
            allControls.append((char) c);
        }
        allControls.append('"').append('\\');

        // Short (<16), medium (>=16), and long (>8192) strings with interleaved UTF-8 & controls
        String[] inputs = {
                "\u0000", "\u0001", "\u0007", "\u000b", "\u000e", "\u0010", "\u001a", "\u001f",
                "\"\\\b\f\n\r\t",
                allControls.toString(),
                "prefix_16_chars_" + allControls + "_é€😀",
                "a".repeat(8190) + "\u0000\u001f\"\n€😀" + "b".repeat(20)
        };
        for (String s : inputs) {
            StringBuilder sb = new StringBuilder();
            JqString.escapeJson(s, sb);
            byte[] expectedBody = sb.toString().getBytes(StandardCharsets.UTF_8);
            byte[] expectedQuoted = ("\"" + sb + "\"").getBytes(StandardCharsets.UTF_8);

            ByteOutput bodyOut = new ByteOutput(16);
            boolean escaped = bodyOut.escapeJsonToBytes(s);
            assertTrue(escaped);
            assertArrayEquals(expectedBody, bodyOut.toByteArray());

            ByteOutput quotedOut = new ByteOutput(16);
            quotedOut.writeJsonString(s);
            assertArrayEquals(expectedQuoted, quotedOut.toByteArray());
        }
    }

    @Test
    void forExactSizeNoOverrunWithPackedStores() {
        // 3-byte UTF-8 exact fit (len * 3 == 3): must not write 4 bytes or park!
        ByteOutput exact3 = ByteOutput.forExactSize(3);
        exact3.writeUTF8("€");
        assertFalse(exact3.isParked());
        assertArrayEquals("€".getBytes(StandardCharsets.UTF_8), exact3.toByteArray());

        // 2 ASCII + trailing 3-byte UTF-8 at exact capacity 5:
        ByteOutput exact5 = ByteOutput.forExactSize(5);
        exact5.writeByte('a');
        exact5.writeByte('b');
        exact5.writeUTF8("€");
        assertFalse(exact5.isParked());
        assertArrayEquals("ab€".getBytes(StandardCharsets.UTF_8), exact5.toByteArray());

        // 4-byte emoji at capacity len * 3 == 6:
        ByteOutput exact6 = ByteOutput.forExactSize(6);
        exact6.writeUTF8("😀");
        assertFalse(exact6.isParked());
        assertArrayEquals("😀".getBytes(StandardCharsets.UTF_8), exact6.toByteArray());

        // Tight capacities that force park-on-first-grow during packed escapes & UTF-8:
        for (int cap : new int[]{1, 2, 3, 4, 5, 6, 7, 15, 16, 32}) {
            String mix = "a\"b\u0000\u001f\né€😀\\end";
            StringBuilder sb = new StringBuilder();
            JqString.escapeJson(mix, sb);
            byte[] expectedBody = sb.toString().getBytes(StandardCharsets.UTF_8);
            byte[] expectedQuoted = ("\"" + sb + "\"").getBytes(StandardCharsets.UTF_8);

            ByteOutput o1 = ByteOutput.forExactSize(cap);
            o1.escapeJsonToBytes(mix);
            assertArrayEquals(expectedBody, o1.toByteArray(), () -> "escapeJsonToBytes cap=" + cap);

            ByteOutput o2 = ByteOutput.forExactSize(cap);
            o2.writeJsonString(mix);
            assertArrayEquals(expectedQuoted, o2.toByteArray(), () -> "writeJsonString cap=" + cap);

            ByteOutput o3 = ByteOutput.forExactSize(cap);
            o3.writeUTF8(mix);
            assertArrayEquals(mix.getBytes(StandardCharsets.UTF_8), o3.toByteArray(), () -> "writeUTF8 cap=" + cap);
        }
    }

    // -------------------------------------------------------------------------
    // SwarUtil.nonDigitMask and TapeParser SWAR number scanner (issue #376)
    // -------------------------------------------------------------------------

    @Test
    void nonDigitMaskExactAcrossAllBytesAndLanes() {
        byte[] buf = new byte[8];
        for (byte fill : new byte[]{'0', '5', '9'}) {
            for (int lane = 0; lane < 8; lane++) {
                final int laneIdx = lane;
                for (int b = 0; b < 256; b++) {
                    final int bv = b;
                    Arrays.fill(buf, fill);
                    buf[lane] = (byte) b;
                    // Put arbitrary trailing non-digits after lane to verify earlier lanes are unaffected
                    for (int t = lane + 1; t < 8; t++) {
                        buf[t] = (byte) ((t * 73) & 0xFF);
                    }
                    long w = SwarUtil.loadLong(buf, 0);
                    long mask = SwarUtil.nonDigitMask(w);
                    if (b >= '0' && b <= '9') {
                        int firstAfter = 8;
                        for (int t = lane + 1; t < 8; t++) {
                            int tb = buf[t] & 0xFF;
                            if (tb < '0' || tb > '9') {
                                firstAfter = t;
                                break;
                            }
                        }
                        if (firstAfter == 8) {
                            assertEquals(0L, mask, () -> "expected 0 mask at lane=" + laneIdx);
                        } else {
                            assertNotEquals(0L, mask);
                            assertEquals(firstAfter, Long.numberOfTrailingZeros(mask) >>> 3);
                        }
                    } else {
                        assertNotEquals(0L, mask,
                                () -> "missed non-digit 0x" + Integer.toHexString(bv) + " at lane=" + laneIdx);
                        assertEquals(laneIdx, Long.numberOfTrailingZeros(mask) >>> 3,
                                () -> "wrong index for 0x" + Integer.toHexString(bv) + " at lane=" + laneIdx);
                    }
                }
            }
        }
    }

    @Test
    void tapeParserSwarNumbersMatchEagerLenientAndStrictAcrossBoundaries() {
        String[] validNumbers = {
                "0", "-0", "1", "-1", "42", "-99",
                "1234567", "12345678", "123456789",                     // 7, 8, 9 digits
                "123456789012345", "1234567890123456",                  // 15, 16 digits
                "12345678901234567", "123456789012345678901",           // 17, 21 digits (canon limit)
                "1234567890123456789012", "-123456789012345678901234",  // >21 digits (non-canon)
                "0.0", "-0.0", "0.5", "0.1234567", "0.12345678",        // frac 1, 7, 8 digits
                "0.12345670", "0.123456780", "0.123456789012345",       // trailing '0' & 15 frac digits
                "0.1234567890123450", "0.1234567890123456",             // 16 frac digits
                "0.123456789012345678901",                              // >20 frac digits
                "1234567.1", "12345678.1", "12345678.1234567",          // intDigits 7 vs 8, total <= 15
                "12345678.12345678",                                    // total 16 (>15)
                "1e0", "1E+0", "1.5e-3", "-0.25E+12", "1.23e-308",      // 1..3 digit exponents
                "1e+0010", "1.23e-0005", "1e999", "-9.5e999"            // 3..4 digit exponents
        };
        ParseOptions strictOpts = ParseOptions.defaults();
        for (String num : validNumbers) {
            // Test with varying trailing padding (EOF 0..10 bytes) and delimiters (',', '}', ']', whitespace)
            String[] docs = {
                    num,
                    "[" + num + "]",
                    "{\"a\":" + num + "}",
                    "{\"a\":" + num + ",\"b\":1,\"pad\":\"0123456789\"}",
                    "{\"a\": " + num + " , \"b\": 1, \"pad\": \"0123456789\"}"
            };
            for (String doc : docs) {
                byte[] bytes = doc.getBytes(StandardCharsets.UTF_8);
                String expected = new String(
                        JqValues.serializeToBytes(JqValues.parse(bytes)),
                        StandardCharsets.UTF_8);
                JqDocument lenient = JqValues.parseDocument(bytes);
                assertEquals(expected, new String(lenient.toJsonBytes(), StandardCharsets.UTF_8),
                        () -> "lenient tape mismatch on " + doc);
                JqDocument strict = JqValues.parseDocumentStrict(bytes, strictOpts);
                assertEquals(expected, new String(strict.toJsonBytes(), StandardCharsets.UTF_8),
                        () -> "strict tape mismatch on " + doc);
            }
        }

        // Strict syntax & limit rejections still enforced on SWAR path
        String[] invalidStrict = {
                "{\"a\":01,\"pad\":\"0123456789\"}",
                "{\"a\":-01,\"pad\":\"0123456789\"}",
                "{\"a\":1.,\"pad\":\"0123456789\"}",
                "{\"a\":1.2e,\"pad\":\"0123456789\"}",
                "{\"a\":1.2e+,\"pad\":\"0123456789\"}",
                "{\"a\":123x,\"pad\":\"0123456789\"}",
                "{\"a\":123\u0001,\"pad\":\"0123456789\"}",
                "{\"a\":1e10001,\"pad\":\"0123456789\"}",
                "{\"a\":NaN,\"pad\":\"0123456789\"}",
                "{\"a\":Infinity,\"pad\":\"0123456789\"}"
        };
        for (String bad : invalidStrict) {
            byte[] bytes = bad.getBytes(StandardCharsets.UTF_8);
            assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseDocumentStrict(bytes, strictOpts),
                    () -> "expected strict error for " + bad);
        }

        // Tight custom strict limits bypass fastStrictNumber and still enforce limits
        ParseOptions tightLen = ParseOptions.defaults().withMaxNumberLength(5);
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseDocumentStrict("{\"a\":123456,\"pad\":\"0123456789\"}".getBytes(StandardCharsets.UTF_8), tightLen));
        ParseOptions tightScale = ParseOptions.defaults().withMaxNumberScale(50);
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseDocumentStrict("{\"a\":1e51,\"pad\":\"0123456789\"}".getBytes(StandardCharsets.UTF_8), tightScale));
    }
}
