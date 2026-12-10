package io.hyperfoil.tools.jjq.mapper;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import io.hyperfoil.tools.jjq.mapper.TypeToken;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;

/**
 * Global {@link ValueConverter} registration (issue #288):
 * {@code JqMapper.Builder.registerConverter} gives a type one bidirectional
 * codec on every binding path — field values, collection elements, map
 * keys, {@code Optional} inners and whole-type binds — with precedence
 * field-annotation first, then the registry, then built-in handling.
 */
class ConverterRegistrationTest {

    /** Third-party-style value object: final fields, no annotations. */
    public static final class Money {
        final String currency;
        final long minorUnits;

        public Money(String currency, long minorUnits) {
            this.currency = currency;
            this.minorUnits = minorUnits;
        }

        static Money parse(String wire) {
            int sep = wire.indexOf(':');
            return new Money(wire.substring(0, sep), Long.parseLong(wire.substring(sep + 1)));
        }

        String wire() {
            return currency + ":" + minorUnits;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Money m && m.currency.equals(currency) && m.minorUnits == minorUnits;
        }

        @Override
        public int hashCode() {
            return currency.hashCode() * 31 + Long.hashCode(minorUnits);
        }

        @Override
        public String toString() {
            return "Money[" + wire() + "]";
        }
    }

    static final class MoneyConverter implements ValueConverter<Money> {
        @Override
        public Money fromJqValue(JqValue value) {
            if (value == null || value instanceof JqNull) return null;
            return Money.parse(value.stringValue());
        }

        @Override
        public JqValue toJqValue(Money value) {
            return value == null ? JqNull.NULL : JqString.of(value.wire());
        }
    }

    private static JqMapper mapper() {
        return JqMapper.builder()
                .registerConverter(Money.class, new MoneyConverter())
                .build();
    }

    record Nullable(String id, Money total) {}

    @Test
    void fieldsElementsKeysAndOptionalBindThroughRegistry() {
        JqMapper mapper = mapper();
        String json = "{\"id\":\"i1\",\"total\":\"EUR:100\","
                + "\"parts\":[\"EUR:10\",\"EUR:20\"],"
                + "\"costByPart\":{\"EUR:10\":1,\"EUR:20\":2},"
                + "\"discount\":\"EUR:5\"}";
        Invoice in = mapper.fromJson(json, Invoice.class);
        assertEquals("i1", in.id());
        assertEquals(new Money("EUR", 100), in.total());
        assertEquals(List.of(new Money("EUR", 10), new Money("EUR", 20)), in.parts());
        assertEquals(Map.of(new Money("EUR", 10), 1, new Money("EUR", 20), 2), in.costByPart());
        assertEquals(Optional.of(new Money("EUR", 5)), in.discount());
        // Serialization renders through the same converter, including the
        // map-key wire form and the direct byte writers.
        assertEquals(json, mapper.toJson(in));
        assertEquals(json, new String(mapper.toJsonBytes(in), StandardCharsets.UTF_8));
    }

    record Invoice(String id, Money total, List<Money> parts, Map<Money, Integer> costByPart,
                   Optional<Money> discount) {}

    @Test
    void wholeTypeEntryPointsBindThroughRegistry() {
        JqMapper mapper = mapper();
        // Class-typed entry: getMapping resolves ConverterMapping.
        assertEquals(new Money("USD", 7),
                mapper.fromJqValue(JqValues.parse("\"USD:7\""), Money.class));
        // Type-typed entry routes through TypeConverter.toJava: the registry
        // wins before kind resolution there too.
        assertEquals(new Money("USD", 7),
                mapper.fromJqValue(JqValues.parse("\"USD:7\""), (Type) Money.class));
        assertEquals("\"USD:7\"", mapper.toJqValue(new Money("USD", 7)).toJsonString());
        assertEquals("\"USD:7\"", mapper.toJson(new Money("USD", 7)));
        assertEquals("\"USD:7\"",
                new String(mapper.toJsonBytes(new Money("USD", 7)), StandardCharsets.UTF_8));
        assertEquals(new Money("USD", 7), mapper.fromJson(
                "\"USD:7\"".getBytes(StandardCharsets.UTF_8), Money.class));
    }

    @Test
    void explicitNullPassesThroughConverter() {
        JqMapper mapper = mapper();
        Nullable n = mapper.fromJson("{\"id\":\"i\",\"total\":null}", Nullable.class);
        assertEquals("i", n.id());
        assertEquals(null, n.total());
        assertEquals("{\"id\":\"i\",\"total\":null}", mapper.toJson(n));
    }

    /** Field-level converter using a distinct wire form (pipe separator). */
    public static final class SideMoneyConverter implements ValueConverter<Money> {
        @Override
        public Money fromJqValue(JqValue v) {
            if (v == null || v instanceof JqNull) return null;
            return Money.parse(v.stringValue().replace('|', ':'));
        }

        @Override
        public JqValue toJqValue(Money m) {
            return m == null ? JqNull.NULL : JqString.of(m.wire().replace(':', '|'));
        }
    }

    record Side(String note, @JqConverter(SideMoneyConverter.class) Money total) {}

    @Test
    void fieldConverterAnnotationBeatsRegistry() {
        JqMapper mapper = mapper();
        Side s = mapper.fromJson("{\"note\":\"n\",\"total\":\"EUR|9\"}", Side.class);
        assertEquals(new Money("EUR", 9), s.total());
        // The annotated field's pipe wire form, not the registry's colon.
        assertEquals("{\"note\":\"n\",\"total\":\"EUR|9\"}", mapper.toJson(s));
    }

    record Statement(String acct, YearMonth period) {}

    @Test
    void registryOverridesBuiltinKind() {
        JqMapper mapper = JqMapper.builder().registerConverter(YearMonth.class,
                new ValueConverter<YearMonth>() {
                    @Override
                    public YearMonth fromJqValue(JqValue v) {
                        if (v == null || v instanceof JqNull) return null;
                        return YearMonth.parse(v.stringValue().substring(1));
                    }

                    @Override
                    public JqValue toJqValue(YearMonth ym) {
                        return ym == null ? JqNull.NULL : JqString.of("@" + ym);
                    }
                }).build();
        Statement st = mapper.fromJson("{\"acct\":\"a\",\"period\":\"@2026-03\"}", Statement.class);
        assertEquals(YearMonth.of(2026, 3), st.period());
        assertEquals("{\"acct\":\"a\",\"period\":\"@2026-03\"}", mapper.toJson(st));
        assertEquals("\"@2026-03\"", mapper.toJson(YearMonth.of(2026, 3)));
    }

    @Test
    void mapperInstancesAreIsolated() {
        // Without the registry a Money target cannot bind structurally (no
        // no-arg constructor): the structural fallback fails loudly, proving
        // the binding above belonged to the registry, and two mappers never
        // share registrations.
        JqMapper plain = JqMapper.create();
        assertThrows(JqMapperException.class,
                () -> plain.fromJson("{\"id\":\"i\",\"total\":\"EUR:1\"}", Nullable.class));
        // The same doc binds fine on the registered mapper.
        Nullable n = mapper().fromJson("{\"id\":\"i\",\"total\":\"EUR:1\"}", Nullable.class);
        assertEquals(new Money("EUR", 1), n.total());
    }


    record LdHost(String id, LocalDate stamp) {}

    @Test
    void registryOverridesDirectReadPlanKinds() {
        // LocalDate decodes inline in the reflection direct-read plan:
        // the registry gate in decodeValue must route it through the
        // converter, including null values (which previously bypassed).
        JqMapper mapper = JqMapper.builder().registerConverter(LocalDate.class,
                new ValueConverter<LocalDate>() {
                    @Override
                    public LocalDate fromJqValue(JqValue v) {
                        if (v == null || v instanceof JqNull) return null;
                        return LocalDate.parse(v.stringValue().substring(2));
                    }

                    @Override
                    public JqValue toJqValue(LocalDate date) {
                        return date == null ? JqNull.NULL : JqString.of("d." + date);
                    }
                }).build();
        LdHost h = mapper.fromJson(
                "{\"id\":\"x\",\"stamp\":\"d.2026-03-05\"}", LdHost.class);
        assertEquals(LocalDate.of(2026, 3, 5), h.stamp());
        assertEquals("{\"id\":\"x\",\"stamp\":\"d.2026-03-05\"}", mapper.toJson(h));
        // Explicit null: the converter owns the null semantics too.
        LdHost n = mapper.fromJson("{\"id\":\"x\",\"stamp\":null}", LdHost.class);
        assertNull(n.stamp());
    }

    public static class LdPojo {
        private LocalDate stamp;

        public LdPojo() {}

        public LocalDate getStamp() { return stamp; }
        public void setStamp(LocalDate stamp) { this.stamp = stamp; }
    }

    @Test
    void registryOwnsBuiltinWireFormsOnDirectPlans() {
        // The reflection direct-read plans decode LocalDate inline: without
        // the registry gate, input matching the BUILT-IN wire form silently
        // bypasses the registered converter (which owns the type's wire
        // form). The "d."-prefixed converter must therefore reject a plain
        // ISO document even on the raw route.
        JqMapper mapper = JqMapper.builder().registerConverter(LocalDate.class,
                new ValueConverter<LocalDate>() {
                    @Override
                    public LocalDate fromJqValue(JqValue v) {
                        if (v == null || v instanceof JqNull) return null;
                        if (!v.stringValue().startsWith("d.")) {
                            throw new JqMapperException("expected d. prefix, got: " + v.stringValue());
                        }
                        return LocalDate.parse(v.stringValue().substring(2));
                    }

                    @Override
                    public JqValue toJqValue(LocalDate date) {
                        return date == null ? JqNull.NULL : JqString.of("d." + date);
                    }
                }).build();
        assertThrows(JqMapperException.class, () -> mapper.fromJson(
                "{\"stamp\":\"2026-03-05\"}".getBytes(StandardCharsets.UTF_8), LdPojo.class));
        // The converter's own wire form still binds everywhere.
        LdPojo ok = mapper.fromJson(
                "{\"stamp\":\"d.2026-03-05\"}".getBytes(StandardCharsets.UTF_8), LdPojo.class);
        assertEquals(LocalDate.of(2026, 3, 5), ok.getStamp());
    }

    static final class ExplodingListReader implements DirectReader<List<Money>> {
        @Override
        public Class<List<Money>> type() {
            return (Class<List<Money>>) (Class<?>) List.class;
        }

        @Override
        public List<Money> read(byte[] json, JqMapper mapper) {
            throw new AssertionError("list reader must not run for registered-converter elements");
        }

        @Override
        public List<Money> read(byte[] json, int offset, int length, JqMapper mapper) {
            throw new AssertionError("list reader must not run for registered-converter elements");
        }

        @Override
        public Object readAt(io.hyperfoil.tools.jjq.value.JqValues.JqCursor c, JqMapper m) {
            throw new AssertionError("list reader must not run for registered-converter elements");
        }
    }

    static final class ExplodingArrayReader implements DirectReader<Money[]> {
        @Override
        public Class<Money[]> type() {
            return Money[].class;
        }

        @Override
        public Money[] read(byte[] json, JqMapper mapper) {
            throw new AssertionError("array reader must not run for registered-converter elements");
        }

        @Override
        public Money[] read(byte[] json, int offset, int length, JqMapper mapper) {
            throw new AssertionError("array reader must not run for registered-converter elements");
        }

        @Override
        public Object readAt(io.hyperfoil.tools.jjq.value.JqValues.JqCursor c, JqMapper m) {
            throw new AssertionError("array reader must not run for registered-converter elements");
        }
    }

    @Test
    void listAndArrayReaderRoutesGateOnRegistry() {
        JqMapper mapper = JqMapper.builder()
                .registerConverter(Money.class, new MoneyConverter())
                .registerDirectListReader(Money.class, new ExplodingListReader())
                .registerDirectArrayReader(Money.class, new ExplodingArrayReader())
                .build();
        List<Money> list = mapper.fromJsonStrict(
                "[\"EUR:5\"]".getBytes(StandardCharsets.UTF_8), new TypeToken<List<Money>>() { }.getType());
        assertEquals(List.of(new Money("EUR", 5)), list);
        Money[] array = mapper.fromJsonStrict(
                "[\"EUR:6\"]".getBytes(StandardCharsets.UTF_8), Money[].class);
        assertArrayEquals(new Money[] { new Money("EUR", 6) }, array);
    }
    /** A reader that must never be consulted: registration gates it out. */
    static final class ExplodingReader implements DirectReader<Money> {
        @Override
        public Class<Money> type() {
            return Money.class;
        }

        @Override
        public Money read(byte[] json, JqMapper mapper) {
            throw new AssertionError("direct reader must not run for registered-converter types");
        }

        @Override
        public Money read(byte[] json, int offset, int length, JqMapper mapper) {
            throw new AssertionError("direct reader must not run for registered-converter types");
        }

        @Override
        public Object readAt(io.hyperfoil.tools.jjq.value.JqValues.JqCursor cursor, JqMapper mapper) {
            throw new AssertionError("direct reader must not run for registered-converter types");
        }
    }

    @Test
    void directReaderConsultGatesOnRegistry() {
        JqMapper mapper = JqMapper.builder()
                .registerConverter(Money.class, new MoneyConverter())
                .registerDirectReader(new ExplodingReader())
                .build();
        assertEquals(new Money("USD", 7), mapper.fromJson(
                "\"USD:7\"".getBytes(StandardCharsets.UTF_8), Money.class));
    }
}
