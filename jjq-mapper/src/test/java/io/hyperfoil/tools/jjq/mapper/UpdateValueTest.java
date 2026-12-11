package io.hyperfoil.tools.jjq.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        JqMapperException record = assertThrows(JqMapperException.class,
                () -> mapper.updateValue(new RecordTarget("a"), "{\"name\":\"b\"}"));
        assertTrue(record.getMessage().contains("canonical record constructor"),
                record.getMessage());
        JqMapperException creator = assertThrows(JqMapperException.class,
                () -> mapper.updateValue(new CreatorTarget("a"), "{\"name\":\"b\"}"));
        assertTrue(creator.getMessage().contains("a creator"), creator.getMessage());
        // Unsupported targets reject null documents consistently.
        assertThrows(JqMapperException.class,
                () -> mapper.updateValue(new CreatorTarget("a"), "null"));
    }

    @Test
    void nonPojoTargetsFailFastCleanly() {
        for (Object target : new Object[] {"text", java.util.List.of(1),
                java.util.Map.of("a", 1), java.util.concurrent.atomic.AtomicInteger.class,
                new int[] {1}}) {
            JqMapperException e = assertThrows(JqMapperException.class,
                    () -> mapper.updateValue(target, "{}"));
            assertTrue(e.getMessage().contains("only mutable POJOs")
                            || e.getMessage().contains("not supported"),
                    e.getMessage());
        }
    }

    public static class Base<T> {
        public T payload;
    }

    public record Order(String id) {}

    public static class OrderPage extends Base<Order> {}

    @Test
    void genericSuperclassBindingsResolve() {
        OrderPage page = new OrderPage();
        mapper.updateValue(page, "{\"payload\":{\"id\":\"o1\"}}");
        assertEquals(new Order("o1"), page.payload);
    }

    @JqRootName("customer")
    public static class RootedCustomer extends Customer {}

    @Test
    void unwrapRootValueIsHonored() {
        JqMapper wrapped = JqMapper.builder().unwrapRootValue(true).build();
        RootedCustomer customer = new RootedCustomer();
        wrapped.updateValueStrict(customer, "{\"customer\":{\"count\":7}}");
        assertEquals(7, customer.count);
        assertThrows(JqMapperException.class,
                () -> wrapped.updateValueStrict(new RootedCustomer(), "{\"count\":7}"));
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
