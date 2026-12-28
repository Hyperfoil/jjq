package io.hyperfoil.tools.jjq.mapper;

import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies direct {@code ByteOutput} {@link BigDecimal} and {@link BigInteger}
 * serialization across {@link ClassMapping}, {@link JqMapper} collections/maps,
 * {@link SerializationSchema}, and custom converter overrides (issue #351).
 */
class BigNumberSerializeTest {

    public record LedgerRow(
            BigDecimal amount,
            BigDecimal fee,
            BigInteger sequence,
            BigInteger missing,
            List<BigDecimal> splits,
            List<BigInteger> ids,
            Map<String, BigDecimal> rates
    ) {}

    public record FlatBigRecord(BigDecimal price, BigInteger count) {}

    @Test
    void recordAndContainerByteAndStringParity() {
        JqMapper mapper = JqMapper.create();
        Map<String, BigDecimal> rates = new LinkedHashMap<>();
        rates.put("usd", new BigDecimal("1.00"));
        rates.put("btc", new BigDecimal("0.000012500"));
        rates.put("tiny", new BigDecimal("1E-25"));
        rates.put("nil", null);

        LedgerRow row = new LedgerRow(
                new BigDecimal("123456.7800"),
                new BigDecimal("-9223372036854775808.12500"),
                new BigInteger("123456789012345678901234567890"),
                null,
                List.of(new BigDecimal("0.00"), new BigDecimal("42.50"),
                        new BigDecimal("1E+21"), new BigDecimal("123456789012345678901234.5")),
                List.of(BigInteger.ZERO, BigInteger.valueOf(Long.MIN_VALUE),
                        BigInteger.TEN.pow(30), BigInteger.TEN.pow(40).negate()),
                rates
        );

        String bytesJson = new String(mapper.toJsonBytes(row), StandardCharsets.UTF_8);
        String strJson = mapper.toJson(row);
        assertEquals(strJson, bytesJson);
        assertEquals(
                "{\"amount\":123456.78,\"fee\":-9223372036854775808.125,"
                        + "\"sequence\":123456789012345678901234567890,\"missing\":null,"
                        + "\"splits\":[0,42.5,1E+21,123456789012345678901234.5],"
                        + "\"ids\":[0,-9223372036854775808,1000000000000000000000000000000,"
                        + "-10000000000000000000000000000000000000000],"
                        + "\"rates\":{\"usd\":1,\"btc\":0.0000125,\"tiny\":1E-25,\"nil\":null}}",
                bytesJson
        );

        // Top-level BigDecimal and BigInteger
        assertEquals("99.95", new String(mapper.toJsonBytes(new BigDecimal("99.9500")), StandardCharsets.UTF_8));
        assertEquals("1000000000000000000000",
                new String(mapper.toJsonBytes(BigInteger.TEN.pow(21)), StandardCharsets.UTF_8));
    }

    @Test
    void registeredConverterOverridesDirectBigNumberPaths() {
        JqMapper mapper = JqMapper.builder()
                .registerConverter(BigDecimal.class, new ValueConverter<>() {
                    @Override
                    public BigDecimal fromJqValue(JqValue value) {
                        return new BigDecimal(value.stringValue());
                    }

                    @Override
                    public JqValue toJqValue(BigDecimal value) {
                        return JqString.of("D:" + value.toPlainString());
                    }
                })
                .registerConverter(BigInteger.class, new ValueConverter<>() {
                    @Override
                    public BigInteger fromJqValue(JqValue value) {
                        return new BigInteger(value.stringValue());
                    }

                    @Override
                    public JqValue toJqValue(BigInteger value) {
                        return JqString.of("I:" + value.toString());
                    }
                })
                .build();

        FlatBigRecord rec = new FlatBigRecord(new BigDecimal("12.50"), BigInteger.valueOf(7));
        String expected = "{\"price\":\"D:12.50\",\"count\":\"I:7\"}";
        assertEquals(expected, new String(mapper.toJsonBytes(rec), StandardCharsets.UTF_8));
        assertEquals(expected, mapper.toJson(rec));
        assertEquals("[\"D:12.50\"]",
                new String(mapper.toJsonBytes(List.of(new BigDecimal("12.50"))), StandardCharsets.UTF_8));
        assertEquals("[\"I:7\"]",
                new String(mapper.toJsonBytes(List.of(BigInteger.valueOf(7))), StandardCharsets.UTF_8));
        assertEquals("\"D:12.50\"",
                new String(mapper.toJsonBytes(new BigDecimal("12.50")), StandardCharsets.UTF_8));
        assertEquals("\"I:7\"",
                new String(mapper.toJsonBytes(BigInteger.valueOf(7)), StandardCharsets.UTF_8));
    }

    @Test
    void serializationSchemaSupportsBigDecimalAndBigInteger() {
        JqMapper mapper = JqMapper.create();
        SerializationSchema schema = SerializationSchema.forType(FlatBigRecord.class, mapper);
        assertTrue(schema.eligibleForDirectMapping(), "FlatBigRecord should be eligible for SerializationSchema");
        assertTrue(schema.flatScalar());
        assertEquals(2, schema.fields().size());
        assertEquals(TypeConverter.Kind.BIG_DECIMAL, schema.fields().get(0).kind());
        assertEquals(TypeConverter.Kind.BIG_INTEGER, schema.fields().get(1).kind());
    }
}
