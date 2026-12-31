package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.AbstractList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Rendering pin for {@link ByteOutput#writeDouble(double)},
 * {@link ByteOutput#writeJavaDouble(double)}, and
 * {@link ByteOutput#writeJavaFloat(float)}: every branch (integral delegation,
 * reverse-Clinger short decimals, full XJB, JDK {@code C_TINY}/{@code s<100}
 * subnormals, extreme jq plain strings, and JSON-B BigDecimal float parity)
 * must produce byte-identical text to the JDK reference across edge cases,
 * all powers of 2 and 10, subnormals, {@code forExactSize} growth, and
 * randomized bit patterns.
 */
class ByteOutputDoubleTest {

    @Test
    void nonFiniteRenderAsNull() {
        ByteOutput out = new ByteOutput(16);
        for (double d : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
                Double.longBitsToDouble(0x7ff8_0000_0000_0001L), Double.longBitsToDouble(0xfff8_0000_0000_0001L)}) {
            out.reset();
            out.writeDouble(d);
            assertEquals("null", new String(out.toByteArray(), StandardCharsets.US_ASCII));
            out.reset();
            out.writeJavaDouble(d);
            assertEquals("null", new String(out.toByteArray(), StandardCharsets.US_ASCII));
        }
        for (float f : new float[]{Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY,
                Float.intBitsToFloat(0x7fc0_0001), Float.intBitsToFloat(0xffc0_0001)}) {
            out.reset();
            out.writeJavaFloat(f);
            assertEquals("null", new String(out.toByteArray(), StandardCharsets.US_ASCII));
        }
    }

    @Test
    void finiteDoublesKeepExistingRenderingAcrossBitPatterns() {
        double[] edges = {
                -0.0, 0.0, 1.0, -1.0, 3.0, 98.5, -2.5,
                Double.MIN_VALUE, -Double.MIN_VALUE,
                Double.MIN_NORMAL, -Double.MIN_NORMAL,
                Math.nextDown(Double.MIN_NORMAL), -Math.nextDown(Double.MIN_NORMAL),
                Math.nextUp(Double.MIN_NORMAL), -Math.nextUp(Double.MIN_NORMAL),
                Double.MAX_VALUE, -Double.MAX_VALUE,
                1e-3, Math.nextDown(1e-3), Math.nextUp(1e-3),
                -1e-3, Math.nextUp(-1e-3), Math.nextDown(-1e-3),
                1e7, Math.nextDown(1e7), Math.nextUp(1e7),
                -1e7, Math.nextUp(-1e7), Math.nextDown(-1e7),
                1e15, Math.nextDown(1e15), Math.nextUp(1e15),
                -1e15, Math.nextUp(-1e15), Math.nextDown(-1e15),
                1000000000000000.5, -1000000000000000.5,
                Math.nextDown(4503599627370496.0), 4503599627370496.0, // 2^52
                Math.nextDown(9007199254740992.0), 9007199254740992.0, // 2^53
                (double) Long.MIN_VALUE, (double) Long.MAX_VALUE,
                Math.nextUp((double) Long.MAX_VALUE), Math.nextDown((double) Long.MIN_VALUE),
                // Tricky XJB / Schubfach / midpoint tie-breaking cases
                1.0E-322, 1.0E23, 8.41E21, 8.962E21, 7.3879E20, 3.1E22, 5.63E21,
                2.82879384806159E17, 1.387364135037754E18, 1.45800632428665E17,
                1.790086667993E18, 2.273317134858E18, 7.68905065813E17,
                1.9400994884341945E25, 3.6131332396758635E25, 2.5138990223946153E25,
                3.9799999999999997e-13, 1.8557466319180092E15,
                2.1454965803968662E14, 5.724294694832342E14,
                -2.109808898695963E16, 4.940656E-318, 1.18575755E-316, 2.989102097996E-312,
                7.1202363472230444E-307, 5.9604644775390625E-8
        };
        ByteOutput out = new ByteOutput(32);
        for (double value : edges) {
            assertJqDouble(out, value, 31);
            assertJavaDouble(out, value, 31);
        }
        Random random = new Random(20724);
        for (int i = 0; i < 200_000; i++) {
            double value = Double.longBitsToDouble(random.nextLong());
            if (Double.isFinite(value)) {
                assertJqDouble(out, value, i & 31);
                assertJavaDouble(out, value, i & 31);
            }
        }
    }

    @Test
    void doubleSubnormalsAndAllPowersOfTwoAndTen() {
        ByteOutput out = new ByteOutput(64);
        // All tiny subnormals (m2 = 1..1000) including JDK C_TINY/s<100 boundary at 1..20
        for (long m2 = 1; m2 <= 1000; m2++) {
            double pos = Double.longBitsToDouble(m2);
            assertJqDouble(out, pos, 0);
            assertJavaDouble(out, pos, 0);
            assertJqDouble(out, -pos, 3);
            assertJavaDouble(out, -pos, 3);
        }
        // All powers of 2 from 2^-1074 to 2^1023 plus ±1 ULP neighbors (hits every DOUBLE_POW10S slot)
        for (int exp = -1074; exp <= 1023; exp++) {
            double p2 = Math.scalb(1.0, exp);
            double[] group = {p2, -p2, Math.nextUp(p2), Math.nextDown(p2)};
            for (double v : group) {
                if (Double.isFinite(v)) {
                    assertJqDouble(out, v, 0);
                    assertJavaDouble(out, v, 0);
                }
            }
        }
        // All powers of 10 from 1e-323 to 1e308 with multiple mantissas + ±1 ULP neighbors
        double[] mults = {1.0, 1.2345678901234567, 5.0, 9.876543210987654, 9.999999999999998};
        for (int e = -323; e <= 308; e++) {
            for (double mult : mults) {
                double v = Double.parseDouble(mult + "e" + e);
                if (Double.isFinite(v)) {
                    assertJqDouble(out, v, 0);
                    assertJavaDouble(out, v, 0);
                    double up = Math.nextUp(v);
                    double dn = Math.nextDown(v);
                    if (Double.isFinite(up)) {
                        assertJqDouble(out, up, 0);
                        assertJavaDouble(out, up, 0);
                    }
                    if (Double.isFinite(dn)) {
                        assertJqDouble(out, dn, 0);
                        assertJavaDouble(out, dn, 0);
                    }
                }
            }
        }
    }

    @Test
    void fractionalDoublesMatchDoubleToStringInCommonRange() {
        Random random = new Random(20725);
        ByteOutput out = new ByteOutput(32);
        for (int i = 0; i < 100_000; i++) {
            double value = Math.pow(10, random.nextInt(12) - 3) * (1 + random.nextDouble());
            if (random.nextBoolean()) value = -value;
            assertJqDouble(out, value, 0);
            assertJavaDouble(out, value, 0);
        }
        // Short decimal shapes (reverse-Clinger fast path)
        for (int i = 0; i < 100_000; i++) {
            long mantissa = random.nextLong(1, 1_000_000_000_000_000L);
            int exp = random.nextInt(-22, 23);
            double value = Double.parseDouble(mantissa + "e" + exp);
            if (random.nextBoolean()) value = -value;
            if (Double.isFinite(value)) {
                assertJqDouble(out, value, 0);
                assertJavaDouble(out, value, 0);
            }
        }
    }

    @Test
    void javaFloatEdgesSubnormalsPowersAndRandom() {
        float[] edges = {
                -0.0f, 0.0f, 1.0f, -1.0f, 3.0f, 98.5f, -2.5f,
                Float.MIN_VALUE, -Float.MIN_VALUE,
                Float.MIN_NORMAL, -Float.MIN_NORMAL,
                Math.nextDown(Float.MIN_NORMAL), -Math.nextDown(Float.MIN_NORMAL),
                Math.nextUp(Float.MIN_NORMAL), -Math.nextUp(Float.MIN_NORMAL),
                Float.MAX_VALUE, -Float.MAX_VALUE,
                // [1e-6f, 1e-3f) BigDecimal plain range (including trailing '0' on 1e-4f..1e-6f)
                1e-3f, Math.nextDown(1e-3f), Math.nextUp(1e-3f),
                -1e-3f, Math.nextUp(-1e-3f), Math.nextDown(-1e-3f),
                1e-4f, -1e-4f, 1.23e-4f, 5e-5f, 1e-6f, -1e-6f, 1.23e-6f,
                Math.nextDown(1e-6f), Math.nextUp(1e-6f),
                1e-7f, -1e-7f, 9.999999e-7f, 1e-44f, 1e-43f,
                // [1e7f, ...) BigDecimal E+ vs plain integer (scale == 0) range
                Math.nextDown(1e7f), 1e7f, -1e7f, Math.nextUp(1e7f),
                16777214f, -16777214f, 16777215f, 16777216f, -16777216f,
                16777218f, 99999992f, 1e8f, 123456784f, -123456784f,
                // Tricky XJB / tie-breaking floats
                7.1E10f, 1.1E15f, 1.0E17f, 6.3E9f, 3.0E10f, 1.1E10f,
                0.0014648438f, 0.33007812f, 0.036132812f, 0.0063476562f,
                3.3554448E7f, 8.999999E9f, 3.4366717E10f, 4.7223665E21f,
                8388608.0f, 1.9310392E-38f, -2.47E-43f, 6.0898E-39f, 0.0010310042f,
                1.26217745E-29f, 1.5474251E26f, 1.2379401E27f
        };
        ByteOutput out = new ByteOutput(32);
        for (float f : edges) {
            assertJavaFloat(out, f, 15);
        }
        // All tiny subnormals (m2 = 1..1000) including JDK C_TINY/s<100 boundary at 1..71
        for (int m2 = 1; m2 <= 1000; m2++) {
            float pos = Float.intBitsToFloat(m2);
            assertJavaFloat(out, pos, 0);
            assertJavaFloat(out, -pos, 2);
        }
        // All powers of 2 from 2^-149 to 2^127 + ±1 ULP neighbors (hits every FLOAT_POW10S slot)
        for (int exp = -149; exp <= 127; exp++) {
            float p2 = Math.scalb(1.0f, exp);
            for (float v : new float[]{p2, -p2, Math.nextUp(p2), Math.nextDown(p2)}) {
                if (Float.isFinite(v)) {
                    assertJavaFloat(out, v, 0);
                }
            }
        }
        // All powers of 10 from 1e-45f to 1e38f + ±1 ULP neighbors
        float[] mults = {1.0f, 1.2345679f, 5.0f, 9.876543f, 9.999999f};
        for (int e = -45; e <= 38; e++) {
            for (float mult : mults) {
                float v = Float.parseFloat(mult + "e" + e);
                if (Float.isFinite(v)) {
                    assertJavaFloat(out, v, 0);
                    float up = Math.nextUp(v);
                    float dn = Math.nextDown(v);
                    if (Float.isFinite(up)) assertJavaFloat(out, up, 0);
                    if (Float.isFinite(dn)) assertJavaFloat(out, dn, 0);
                }
            }
        }
        // 200,000 random finite float bit patterns
        Random random = new Random(20726);
        for (int i = 0; i < 200_000; i++) {
            float f = Float.intBitsToFloat(random.nextInt());
            if (Float.isFinite(f)) {
                assertJavaFloat(out, f, i & 15);
            }
        }
    }

    @Test
    void forExactSizeGrowthAcrossAllModes() {
        double[] ds = {-0.0, 0.0, 1.5, -123.45678901234567, 1e-5, Double.MIN_VALUE,
                Double.MAX_VALUE, 1000000000000000.5, 9.999999999999999e14};
        float[] fs = {-0.0f, 0.0f, 1.5f, 1e-4f, 1e-6f, 1e-7f, 1e7f, 16777214f,
                Float.MIN_VALUE, -Float.MAX_VALUE};
        int[] caps = {0, 1, 2, 4, 8, 15, 20, 32, 325};
        for (int cap : caps) {
            for (double d : ds) {
                ByteOutput jqOut = ByteOutput.forExactSize(cap);
                jqOut.writeAsciiString("p:");
                jqOut.writeDouble(d);
                assertEquals("p:" + referenceJqDouble(d),
                        new String(jqOut.toByteArray(), StandardCharsets.US_ASCII),
                        () -> "forExactSize jq cap=" + cap + " d=" + d);

                ByteOutput javaOut = ByteOutput.forExactSize(cap);
                javaOut.writeAsciiString("p:");
                javaOut.writeJavaDouble(d);
                assertEquals("p:" + Double.toString(d),
                        new String(javaOut.toByteArray(), StandardCharsets.US_ASCII),
                        () -> "forExactSize javaDouble cap=" + cap + " d=" + d);
            }
            for (float f : fs) {
                ByteOutput floatOut = ByteOutput.forExactSize(cap);
                floatOut.writeAsciiString("p:");
                floatOut.writeJavaFloat(f);
                assertEquals("p:" + referenceJavaFloat(f),
                        new String(floatOut.toByteArray(), StandardCharsets.US_ASCII),
                        () -> "forExactSize javaFloat cap=" + cap + " f=" + f);
            }
        }
    }

    @Test
    void jqNumberAppendToBytesMatchesByteOutputAcrossAllForms() {
        double[] ds = {
                Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
                -0.0, 0.0, 1.0, -42.0, 1.5, -123.45678901234567, 1e-5, 1e20, -1e25,
                Double.MIN_VALUE, -Double.MIN_VALUE, Double.MIN_NORMAL, Double.MAX_VALUE,
                (double) Long.MIN_VALUE, (double) Long.MAX_VALUE,
                Math.nextUp((double) Long.MAX_VALUE), Math.nextDown((double) Long.MIN_VALUE)
        };
        for (double d : ds) {
            String expected = Double.isFinite(d) ? referenceJqDouble(d) : "null";
            for (boolean withSource : new boolean[]{false, true}) {
                JqNumber n = JqNumber.of(d);
                if (withSource) n = n.withSourceText("src");
                ByteOutput out = ByteOutput.forExactSize(2);
                n.appendToBytes(out);
                assertEquals(expected, new String(out.toByteArray(), StandardCharsets.US_ASCII),
                        () -> "JqNumber d=" + d + " withSource=" + withSource);
            }
        }
        // Cold metadata variants: wireText, deferredDigits, and BigDecimal with sourceText
        ByteOutput out = ByteOutput.forExactSize(2);
        JqNumber.ofWire(new BigDecimal("1.50"), "1.50").appendToBytes(out);
        assertEquals("1.50", new String(out.toByteArray(), StandardCharsets.US_ASCII));

        out = ByteOutput.forExactSize(2);
        JqNumber.ofDeferredInteger("1234567890123456789012345").appendToBytes(out);
        assertEquals("1234567890123456789012345", new String(out.toByteArray(), StandardCharsets.US_ASCII));

        out = ByteOutput.forExactSize(2);
        JqNumber.of(new BigDecimal("12345678901234567890.25")).withSourceText("raw").appendToBytes(out);
        assertEquals("12345678901234567890.25", new String(out.toByteArray(), StandardCharsets.US_ASCII));

        out = ByteOutput.forExactSize(2);
        JqNumber.ofParsedFiniteDouble(42.37, 2).appendToBytes(out);
        assertEquals("42.37", new String(out.toByteArray(), StandardCharsets.US_ASCII));
    }

    @Test
    void jqArrayAppendToBytesCoversRawExternalAndTapeLists() {
        JqValue[] mixed = {
                JqString.of("hello"),
                JqNumber.of(42L),
                JqNumber.of(3.14),
                JqNumber.of(-0.0),
                JqNumber.of(Double.NaN),
                JqNumber.of(new BigDecimal("99999999999999999999.5")),
                JqBoolean.TRUE,
                JqBoolean.FALSE,
                JqNull.NULL,
                JqObject.of("a", JqNumber.of(1.25), "b", JqArray.EMPTY),
                JqArray.of(JqString.of("nested"))
        };
        String expected = "[\"hello\",42,3.14,-0,null,99999999999999999999.5,true,false,null,{\"a\":1.25,\"b\":[]},[\"nested\"]]";
        for (int cap : new int[]{0, 1, 2, 8}) {
            ByteOutput emptyOut = ByteOutput.forExactSize(cap);
            JqArray.EMPTY.appendToBytes(emptyOut);
            assertEquals("[]", new String(emptyOut.toByteArray(), StandardCharsets.UTF_8));

            ByteOutput rawOut = ByteOutput.forExactSize(cap);
            JqArray.of(mixed).appendToBytes(rawOut);
            assertEquals(expected, new String(rawOut.toByteArray(), StandardCharsets.UTF_8));

            ByteOutput extOut = ByteOutput.forExactSize(cap);
            JqArray.ofTrusted(List.of(mixed)).appendToBytes(extOut);
            assertEquals(expected, new String(extOut.toByteArray(), StandardCharsets.UTF_8));
        }
        // Empty externalList backing (size changes or non-empty check bypassed via custom List)
        int[] dynSize = {1};
        JqArray dynExt = JqArray.ofTrusted(new AbstractList<>() {
            @Override public JqValue get(int index) { return JqNull.NULL; }
            @Override public int size() { return dynSize[0]; }
        });
        dynSize[0] = 0;
        ByteOutput dynOut = ByteOutput.forExactSize(1);
        dynExt.appendToBytes(dynOut);
        assertEquals("[]", new String(dynOut.toByteArray(), StandardCharsets.UTF_8));

        // TapeList backing
        JqValue tapeArr = JqValues.parseDocument("[1,2.5,\"a\",{\"k\":true}]").toLazyJqValue();
        ByteOutput tapeOut = ByteOutput.forExactSize(2);
        tapeArr.appendToBytes(tapeOut);
        assertEquals("[1,2.5,\"a\",{\"k\":true}]", new String(tapeOut.toByteArray(), StandardCharsets.UTF_8));
    }

    private static String referenceJqDouble(double value) {
        if (Double.doubleToRawLongBits(value) == Long.MIN_VALUE) {
            return "-0";
        }
        long asLong = (long) value;
        if ((double) asLong == value) {
            return Long.toString(asLong);
        }
        if ((value > 1e-3 && value < 1e15) || (value < -1e-3 && value > -1e15)) {
            return Double.toString(value);
        }
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }

    private static String referenceJavaFloat(float value) {
        float abs = Math.abs(value);
        if (value == 0f || (abs >= 1e-3f && abs < 1e7f)) {
            return Float.toString(value);
        }
        return new BigDecimal(Float.toString(value)).toString();
    }

    private static void assertJqDouble(ByteOutput out, double value, int padding) {
        String prefix = padding == 0 ? "" : "x".repeat(padding);
        String expected = prefix + referenceJqDouble(value);
        out.reset();
        if (padding > 0) out.writeAsciiString(prefix);
        out.writeDouble(value);
        assertEquals(expected, new String(out.toByteArray(), StandardCharsets.US_ASCII),
                () -> "jqDouble bits=0x" + Long.toHexString(Double.doubleToRawLongBits(value)));
    }

    private static void assertJavaDouble(ByteOutput out, double value, int padding) {
        String prefix = padding == 0 ? "" : "x".repeat(padding);
        String expected = prefix + Double.toString(value);
        out.reset();
        if (padding > 0) out.writeAsciiString(prefix);
        out.writeJavaDouble(value);
        assertEquals(expected, new String(out.toByteArray(), StandardCharsets.US_ASCII),
                () -> "javaDouble bits=0x" + Long.toHexString(Double.doubleToRawLongBits(value)));
    }

    private static void assertJavaFloat(ByteOutput out, float value, int padding) {
        String prefix = padding == 0 ? "" : "x".repeat(padding);
        String expected = prefix + referenceJavaFloat(value);
        out.reset();
        if (padding > 0) out.writeAsciiString(prefix);
        out.writeJavaFloat(value);
        assertEquals(expected, new String(out.toByteArray(), StandardCharsets.US_ASCII),
                () -> "javaFloat bits=0x" + Integer.toHexString(Float.floatToRawIntBits(value)));
    }
}
