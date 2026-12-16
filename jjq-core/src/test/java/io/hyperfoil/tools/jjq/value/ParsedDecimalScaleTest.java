package io.hyperfoil.tools.jjq.value;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;

/** Parsed fast-path decimals retain their literal scale for BigDecimal binding. */
class ParsedDecimalScaleTest {

    private static JqNumber parse(String literal) {
        return (JqNumber) JqValues.parseStrict(literal);
    }

    @Test
    void decimalValuePreservesLiteralScale() {
        assertEquals(new BigDecimal("1.20"), parse("1.20").decimalValue());
        assertEquals(2, parse("1.20").decimalValue().scale());
        assertEquals(new BigDecimal("10.00"), parse("10.00").decimalValue());
        assertEquals(new BigDecimal("0.00"), parse("0.00").decimalValue());
        BigDecimal exponent = parse("1e2").decimalValue();
        assertEquals(0, exponent.compareTo(new BigDecimal("100")));
        assertEquals(-2, exponent.scale());
        BigDecimal negative = parse("-2.500").decimalValue();
        assertEquals(new BigDecimal("-2.500"), negative);
    }

    @Test
    void largePositiveExponentFastPathFallsBackWithoutRoundingCrash() {
        String[] literals = {
                "402007409597525e3",
                "-988218126361813e2",
                "-263755324232.969e7",
                "-834079907.307e9"
        };
        for (String literal : literals) {
            assertEquals(new BigDecimal(literal), parse(literal).decimalValue(), literal);
            assertEquals(new BigDecimal(literal).precision(), parse(literal).decimalValue().precision(), literal);
        }
    }

    @Test
    void jqRenderingStillNormalizesParsedDecimals() {
        assertEquals("10", parse("10.00").toJsonString());
        assertEquals("1.2", parse("1.20").toJsonString());
        assertEquals("100", parse("1e2").toJsonString());
    }
}
