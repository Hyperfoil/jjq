package io.hyperfoil.tools.jjq.value;

import io.hyperfoil.tools.jjq.JqProgram;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Numeric token/scale limits (issue #307): configurable strict-parse
 * bounds plus defense-in-depth guards for programmatic and leniently
 * parsed huge-scale values.
 */
class NumberLimitTest {

    private static final ParseOptions DEFAULTS = ParseOptions.defaults();
    private static final ParseOptions TRUST_UNIQUE =
            DEFAULTS.withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);

    @Test
    void optionsDefaultsGettersAndValidation() {
        assertEquals(1_000, DEFAULTS.maxNumberLength());
        assertEquals(10_000, DEFAULTS.maxNumberScale());
        assertSame(DEFAULTS, DEFAULTS.withMaxNumberLength(1_000));
        assertSame(DEFAULTS, DEFAULTS.withMaxNumberScale(10_000));

        ParseOptions custom = DEFAULTS.withMaxNumberLength(12).withMaxNumberScale(0);
        assertEquals(12, custom.maxNumberLength());
        assertEquals(0, custom.maxNumberScale());
        assertEquals(custom.maxNumberLength(), custom.withMaxNumberScale(7).maxNumberLength());
        assertEquals(custom.maxNumberScale(), custom.withMaxNumberLength(9).maxNumberScale());

        assertThrows(IllegalArgumentException.class, () -> DEFAULTS.withMaxNumberLength(0));
        assertThrows(IllegalArgumentException.class, () -> DEFAULTS.withMaxNumberLength(-1));
        assertThrows(IllegalArgumentException.class, () -> DEFAULTS.withMaxNumberScale(-1));

        ParseOptions rebuilt = DEFAULTS.withMaxDepth(12)
                .withMaxNumberLength(12)
                .withMaxDepth(DEFAULTS.maxDepth())
                .withMaxNumberLength(DEFAULTS.maxNumberLength());
        assertNotSame(DEFAULTS, rebuilt);
        assertEquals(DEFAULTS, rebuilt);
        assertEquals(DEFAULTS.hashCode(), rebuilt.hashCode());
        assertNotEquals(DEFAULTS, custom);
    }

    @Test
    void strictParsersRejectHugeExponentsFast() {
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            for (String literal : new String[]{"1e100000000", "1e-100000000", "-1e100000000"}) {
                byte[] bytes = literal.getBytes(StandardCharsets.UTF_8);
                assertThrows(IllegalArgumentException.class, () -> JqValues.parseStrict(literal));
                assertThrows(IllegalArgumentException.class, () -> JqValues.parseStrict(bytes));
                assertThrows(IllegalArgumentException.class,
                        () -> JqValues.parseDocumentStrict(literal, DEFAULTS));
                assertThrows(IllegalArgumentException.class, () -> JqValues.parseDocumentStrict(bytes));
                assertFalse(JqValues.strictValidate(bytes, 0, bytes.length, DEFAULTS));
            }
            assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseDocumentStrict("{\"v\":1e100000000}".getBytes(StandardCharsets.UTF_8)));
            assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseDocumentStrict("{\"v\":1e-100000000}".getBytes(StandardCharsets.UTF_8)));
            byte[] object = "{\"v\":1e100000000}".getBytes(StandardCharsets.UTF_8);
            assertFalse(JqValues.strictValidate(object, 0, object.length, DEFAULTS));
        });
    }

    @Test
    void strictNumberLengthBoundaryAndCustomLimit() {
        String maxDigits = "1".repeat(1_000);
        JqNumber parsed = assertInstanceOf(JqNumber.class, JqValues.parseStrict(maxDigits));
        assertEquals(maxDigits, parsed.toJsonString());
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("1".repeat(1_001)));
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("-" + maxDigits)); // sign counts in the token

        ParseOptions custom = DEFAULTS.withMaxNumberLength(5);
        assertEquals(12345L, assertInstanceOf(JqNumber.class,
                JqValues.parseStrict("12345", custom)).longValue());
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("123456", custom));
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("1e1000", custom));
        assertEquals(100.0, assertInstanceOf(JqNumber.class,
                JqValues.parseStrict("1e02", custom)).doubleValue());
    }

    @Test
    void strictScaleBoundaryAndCustomLimit() {
        ParseOptions custom = DEFAULTS.withMaxNumberLength(50).withMaxNumberScale(5);
        for (String allowed : new String[]{"1e5", "1e-5", "1.23456", "123.45", "0.000001e6"}) {
            assertInstanceOf(JqNumber.class, JqValues.parseStrict(allowed, custom), allowed);
        }
        for (String rejected : new String[]{"1e6", "1e-6", "1.234567", "0.000001"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseStrict(rejected, custom), rejected);
        }

        assertEquals(-10_000, assertInstanceOf(JqNumber.class,
                JqValues.parseStrict("1e10000")).decimalValue().scale());
        assertEquals(10_000, assertInstanceOf(JqNumber.class,
                JqValues.parseStrict("1e-10000")).decimalValue().scale());
        assertThrows(IllegalArgumentException.class, () -> JqValues.parseStrict("1e10001"));
        assertThrows(IllegalArgumentException.class, () -> JqValues.parseStrict("1e-10001"));
    }

    @Test
    void strictStreamAndCursorEnforceLimits() throws Exception {
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            byte[] doc = "{\"v\":1e100000000}\n{}".getBytes(StandardCharsets.UTF_8);
            try (JsonStreamReader reader = JqValues.streamStrict(new ByteArrayInputStream(doc))) {
                assertThrows(IllegalArgumentException.class, reader::nextValue);
            }
            try (JsonStreamReader reader = JqValues.streamStrict(
                    new ByteArrayInputStream("1e100000000".getBytes(StandardCharsets.UTF_8)))) {
                assertThrows(IllegalArgumentException.class, reader::nextDocument);
            }
            JqValues.JqCursor cursor = JqValues.strictCursor(
                    "1e100000000".getBytes(StandardCharsets.UTF_8));
            assertTrue(cursor.beginDocument());
            assertFalse(cursor.readDouble());
            JqValues.JqCursor longCursor = JqValues.strictCursor(
                    "123456".getBytes(StandardCharsets.UTF_8),
                    DEFAULTS.withMaxNumberLength(3));
            assertTrue(longCursor.beginDocument());
            assertFalse(longCursor.readLong());
            // Strict byte-path gate must reject out-of-limit documents so
            // applyStrict falls back to the definitive parser error.
            byte[] object = "{\"v\":1e100000000}".getBytes(StandardCharsets.UTF_8);
            assertThrows(IllegalArgumentException.class,
                    () -> JqProgram.compile(".").applyStrict(object, TRUST_UNIQUE));
        });
    }

    @Test
    void hugeScaleValueSinksFailFast() {
        JqNumber huge = JqNumber.of(new BigDecimal("1e100000000"));
        JqNumber tiny = JqNumber.of(new BigDecimal("1e-100000000"));
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            assertThrows(ArithmeticException.class, huge::integralValueExact);
            assertThrows(ArithmeticException.class, tiny::integralValueExact);
            assertThrows(JqTypeError.class, () -> huge.add(JqNumber.of(1)));
            assertThrows(JqTypeError.class, () -> tiny.add(JqNumber.of(1)));
            assertThrows(JqTypeError.class, () -> huge.subtract(JqNumber.of(1)));
            assertThrows(JqTypeError.class, () -> JqNumber.of(1).subtract(tiny));
        });
    }

    @Test
    void jqAddSubtractGuardLenientlyParsedHugeValues() {
        JqNumber huge = assertInstanceOf(JqNumber.class, JqValues.parse("1e100000000"));
        JqNumber tiny = assertInstanceOf(JqNumber.class, JqValues.parse("1e-100000000"));
        JqProgram add = JqProgram.compile(". + 1");
        JqProgram subtract = JqProgram.compile(". - 1");
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            for (JqNumber value : new JqNumber[]{huge, tiny}) {
                assertThrows(JqTypeError.class, () -> add.apply(value));
                assertThrows(JqTypeError.class, () -> subtract.apply(value));
            }
        });
    }
}
