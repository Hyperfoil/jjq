package io.hyperfoil.tools.jjq.mapper;

import io.hyperfoil.tools.jjq.value.JsonParseException;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.ParseOptions;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end direct-read deserialization tests for high-precision
 * {@link BigDecimal} and {@link BigInteger} fields (19–36 digit decimal128,
 * 37–308 digit, and &gt; 308 digit O(n^1.5) inputs) plus fallback parity
 * (issue #356).
 */
class BigNumberDeserializeTest {

    public record Decimal128Record(
            BigDecimal amount,
            BigDecimal rate,
            BigDecimal scientific,
            BigInteger snowflake128,
            BigInteger hugeId,
            List<BigDecimal> splits,
            List<BigInteger> counters
    ) {}

    @Test
    void directReadDecodesHighPrecisionBigDecimalAndBigIntegerWithoutFallback() {
        String amountStr = "1234567890123456789012345678.123456"; // 34 digits (IEEE decimal128)
        String rateStr = "-0.00000000000000000000123456789012345678901234567890"; // 50 frac digits + leading zeros + trailing 0
        String sciStr = "98765432109876543210987654321.500e-18"; // 32 digits + exponent + trailing zeros
        String snowflakeStr = "340282366920938463463374607431768211455"; // 2^128 - 1 (39 digits)
        String hugeIdStr = "-" + "9".repeat(500); // > 308 digits (O(n^1.5) tier)
        String split1 = "9999999999999999999999999999999999.99"; // 36 digits
        String split2 = "1" + "2".repeat(400) + "." + "3".repeat(400); // 801 digits
        String counter1 = "123456789012345678901234567890"; // 30 digits (128-bit tier)
        String counter2 = "1" + "0".repeat(1200); // 1201 digits (D&C tier)

        String json = "{"
                + "\"amount\":" + amountStr + ","
                + "\"rate\":" + rateStr + ","
                + "\"scientific\":" + sciStr + ","
                + "\"snowflake128\":" + snowflakeStr + ","
                + "\"hugeId\":" + hugeIdStr + ","
                + "\"splits\":[" + split1 + "," + split2 + "],"
                + "\"counters\":[" + counter1 + "," + counter2 + "]"
                + "}";
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);

        ParseOptions wide = ParseOptions.defaults()
                .withMaxNumberLength(10_000)
                .withMaxNumberScale(10_000);
        JqMapper mapper = JqMapper.builder().parseOptions(wide).build();

        // Direct path (fromJsonStrict on byte[])
        Decimal128Record direct = mapper.fromJsonStrict(bytes, Decimal128Record.class);
        assertEquals(new BigDecimal(amountStr), direct.amount());
        assertEquals(new BigDecimal(rateStr), direct.rate());
        assertEquals(new BigDecimal(sciStr), direct.scientific());
        assertEquals(new BigInteger(snowflakeStr), direct.snowflake128());
        assertEquals(new BigInteger(hugeIdStr), direct.hugeId());
        assertEquals(List.of(new BigDecimal(split1), new BigDecimal(split2)), direct.splits());
        assertEquals(List.of(new BigInteger(counter1), new BigInteger(counter2)), direct.counters());

        // Tree-path parity check
        Decimal128Record tree = mapper.fromJqValue(JqValues.parseStrict(bytes, wide), Decimal128Record.class);
        assertEquals(tree, direct);

        // Verify DirectReader itself succeeds directly without throwing DirectReadFallbackException
        JqValues.JqCursor cursor = JqValues.strictCursor(bytes, wide);
        assertTrue(cursor.beginDocument());
        assertTrue(cursor.beginObject());
        assertTrue(cursor.nextField());
        assertEquals("amount", cursor.readObjectKey());
        assertTrue(cursor.expectColon());
        assertEquals(new BigDecimal(amountStr), DirectReader.readBigDecimal(cursor, cursor.peekValue()));

        assertTrue(cursor.nextField());
        assertEquals("rate", cursor.readObjectKey());
        assertTrue(cursor.expectColon());
        assertEquals(new BigDecimal(rateStr), DirectReader.readBigDecimal(cursor, cursor.peekValue()));

        assertTrue(cursor.nextField());
        assertEquals("scientific", cursor.readObjectKey());
        assertTrue(cursor.expectColon());
        assertEquals(new BigDecimal(sciStr), DirectReader.readBigDecimal(cursor, cursor.peekValue()));

        assertTrue(cursor.nextField());
        assertEquals("snowflake128", cursor.readObjectKey());
        assertTrue(cursor.expectColon());
        assertEquals(new BigInteger(snowflakeStr), DirectReader.readBigInteger(cursor, cursor.peekValue()));

        assertTrue(cursor.nextField());
        assertEquals("hugeId", cursor.readObjectKey());
        assertTrue(cursor.expectColon());
        assertEquals(new BigInteger(hugeIdStr), DirectReader.readBigInteger(cursor, cursor.peekValue()));
    }

    public record FallbackHolder(BigInteger count, BigDecimal price) {}

    @Test
    void nonPlainFormsStillFallbackWithIdenticalSemantics() {
        JqMapper mapper = JqMapper.create();

        // Integral decimal and scientific forms coerce cleanly to BigInteger via tree fallback
        FallbackHolder integralDecimal = mapper.fromJsonStrict(
                "{\"count\":3.0,\"price\":\"12.3400\"}".getBytes(StandardCharsets.UTF_8),
                FallbackHolder.class);
        assertEquals(BigInteger.valueOf(3), integralDecimal.count());
        assertEquals(new BigDecimal("12.3400"), integralDecimal.price());

        FallbackHolder scientificInt = mapper.fromJsonStrict(
                "{\"count\":1e25,\"price\":null}".getBytes(StandardCharsets.UTF_8),
                FallbackHolder.class);
        assertEquals(BigInteger.TEN.pow(25), scientificInt.count());
        assertNull(scientificInt.price());

        // Fractional non-integer still raises ShapeMismatchException
        assertThrows(ShapeMismatchException.class, () -> mapper.fromJsonStrict(
                "{\"count\":3.5,\"price\":1.0}".getBytes(StandardCharsets.UTF_8),
                FallbackHolder.class));

        // ParseOptions limits are still enforced through fallback diagnostics
        JqMapper tight = JqMapper.builder()
                .parseOptions(ParseOptions.defaults().withMaxNumberLength(20).withMaxNumberScale(10))
                .build();
        assertThrows(JsonParseException.class, () -> tight.fromJsonStrict(
                ("{\"count\":" + "9".repeat(25) + ",\"price\":1.0}").getBytes(StandardCharsets.UTF_8),
                FallbackHolder.class));
        assertThrows(JsonParseException.class, () -> tight.fromJsonStrict(
                "{\"count\":1,\"price\":1234567890123456789e-20}".getBytes(StandardCharsets.UTF_8),
                FallbackHolder.class));
    }
}
