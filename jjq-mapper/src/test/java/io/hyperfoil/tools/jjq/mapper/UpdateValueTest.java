package io.hyperfoil.tools.jjq.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.ParseOptions;

/**
 * updateValue / updateJqValue (issue #294): PATCH-style merge into an
 * existing mutable POJO — present keys overwrite, absent keys keep their
 * current values; immutable or construct-only types fail fast.
 */
class UpdateValueTest {

    public record Address(String city, String zip) {}

    public static class Customer {
        public String name = "old";
        public int count = 1;
        @JqUnwrapped
        public Address address = new Address("Prague", "11000");

        public Customer() {}
    }

    public record RecordTarget(String name) {}

    public static class CreatorTarget {
        public final String name;

        @JqCreator
        public CreatorTarget(@JqName("name") String name) {
            this.name = name;
        }
    }

    public static class AnyTarget {
        public String name;
        public final Map<String, Object> extras = new LinkedHashMap<>();

        public AnyTarget() {}

        @JqAnySetter
        public void extra(String key, Object value) {
            extras.put(key, value);
        }
    }

    private final JqMapper mapper = JqMapper.builder().build();

    @Test
    void partialUpdateKeepsAbsentFields() {
        Customer customer = new Customer();
        Address original = customer.address;
        mapper.updateValue(customer, "{\"count\":5}");
        assertEquals("old", customer.name);
        assertEquals(5, customer.count);
        assertSame(original, customer.address);
    }

    @Test
    void unwrappedOnlyTouchedWhenKeysMatch() {
        Customer customer = new Customer();
        Address original = customer.address;
        mapper.updateValue(customer, "{\"name\":\"new\"}");
        assertSame(original, customer.address);
        mapper.updateValue(customer, "{\"city\":\"Brno\"}");
        assertEquals("Brno", customer.address.city);
        assertNull(customer.address.zip);
    }

    @Test
    void nullDocumentReturnsNull() {
        assertNull(mapper.updateValue(new Customer(), "null"));
    }

    @Test
    void recordsAndCreatorsFailFast() {
        assertThrows(JqMapperException.class,
                () -> mapper.updateValue(new RecordTarget("a"), "{\"name\":\"b\"}"));
        assertThrows(JqMapperException.class,
                () -> mapper.updateValue(new CreatorTarget("a"), "{\"name\":\"b\"}"));
    }

    @Test
    void anySetterForwardsUnknownKeys() {
        AnyTarget target = new AnyTarget();
        mapper.updateValue(target, "{\"name\":\"n\",\"other\":1}");
        assertEquals("n", target.name);
        assertEquals(1L, ((Number) target.extras.get("other")).longValue());
    }

    @Test
    void strictUpdateHonorsUnknownAndParseOptions() {
        JqMapper strict = JqMapper.builder().failOnUnknownProperties(true).build();
        assertThrows(JqMapperException.class,
                () -> strict.updateValueStrict(new Customer(), "{\"bogus\":1}"));

        JqMapper keepLast = JqMapper.builder()
                .parseOptions(ParseOptions.defaults()
                        .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST))
                .build();
        Customer customer = new Customer();
        keepLast.updateValueStrict(customer, "{\"count\":2,\"count\":3}");
        assertEquals(3, customer.count);
    }

    @Test
    void registeredConverterTypeFailsFast() {
        JqMapper converted = JqMapper.builder()
                .registerConverter(Address.class, new ValueConverter<Address>() {
                    @Override
                    public io.hyperfoil.tools.jjq.value.JqValue toJqValue(Address value) {
                        return io.hyperfoil.tools.jjq.value.JqString.of(value.city());
                    }

                    @Override
                    public Address fromJqValue(io.hyperfoil.tools.jjq.value.JqValue value) {
                        return new Address(value.asString(null), null);
                    }
                })
                .build();
        assertThrows(JqMapperException.class,
                () -> converted.updateJqValue(new Address("Prague", "1"),
                        JqValues.parse("\"Brno\"")));
    }
}
