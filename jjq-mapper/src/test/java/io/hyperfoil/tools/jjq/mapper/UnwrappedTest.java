package io.hyperfoil.tools.jjq.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * {@code @JqUnwrapped} (issue #291): a nested object property flattens into
 * the enclosing object on serialization (prefix/suffix applied per key) and
 * is gathered back on deserialization. Null nested values write nothing; a
 * missing key set still constructs the nested value; enclosing properties
 * win their own keys.
 */
class UnwrappedTest {

    private final JqMapper mapper = JqMapper.builder().build();

    public record Address(String city, String zip) {}

    public record Customer(String name, @JqUnwrapped Address address) {}

    public record Prefixed(String name,
            @JqUnwrapped(prefix = "addr_", suffix = "_x") Address address) {}

    public record Disabled(String name,
            @JqUnwrapped(enabled = false) Address address) {}

    public record Collision(String city, @JqUnwrapped Address address) {}

    public record WithMap(String name, @JqUnwrapped Map<String, Object> extras) {}

    public static class PojoCustomer {
        public String name;
        @JqUnwrapped
        public Address address;

        public PojoCustomer() {}
    }

    public static class CreatorPojo {
        public final String name;
        @JqUnwrapped
        public final Address address;

        @JqCreator
        public CreatorPojo(@JqName("name") String name, @JqName("address") @JqUnwrapped Address address) {
            this.name = name;
            this.address = address;
        }
    }

    public static class AnyBean {
        public String name;
        @JqUnwrapped(prefix = "a_")
        public Address address;
        public final Map<String, Object> extras = new LinkedHashMap<>();

        public AnyBean() {}

        @JqAnySetter
        public void extra(String key, Object value) {
            extras.put(key, value);
        }
    }

    @Test
    void recordSerializesFlattened() {
        Customer customer = new Customer("Bob", new Address("Prague", "11000"));
        assertEquals("{\"name\":\"Bob\",\"city\":\"Prague\",\"zip\":\"11000\"}",
                mapper.toJson(customer));
        assertEquals("{\"name\":\"Bob\",\"city\":\"Prague\",\"zip\":\"11000\"}",
                mapper.toJqValue(customer).toJsonString());
    }

    @Test
    void nullNestedValueWritesNothing() {
        assertEquals("{\"name\":\"Bob\"}", mapper.toJson(new Customer("Bob", null)));
    }

    @Test
    void prefixAndSuffixApplyToEveryKey() {
        Prefixed prefixed = new Prefixed("Bob", new Address("Prague", "11000"));
        assertEquals("{\"name\":\"Bob\",\"addr_city_x\":\"Prague\",\"addr_zip_x\":\"11000\"}",
                mapper.toJson(prefixed));
        Prefixed bound = mapper.fromJson(
                "{\"name\":\"Bob\",\"addr_city_x\":\"Prague\",\"addr_zip_x\":\"11000\"}",
                Prefixed.class);
        assertEquals("Prague", bound.address().city());
        assertEquals("11000", bound.address().zip());
    }

    @Test
    void deserializationGathersFlattenedKeys() {
        Customer customer = mapper.fromJson(
                "{\"name\":\"Bob\",\"city\":\"Prague\",\"zip\":\"11000\"}", Customer.class);
        assertEquals("Bob", customer.name());
        assertNotNull(customer.address());
        assertEquals("Prague", customer.address().city());
        assertEquals("11000", customer.address().zip());
    }

    @Test
    void missingKeysConstructEmptyNestedValue() {
        // Jackson parity: no matching keys still builds the nested object.
        Customer customer = mapper.fromJson("{\"name\":\"Bob\"}", Customer.class);
        assertNotNull(customer.address());
        assertNull(customer.address().city());
    }

    @Test
    void disabledKeepsNestedForm() {
        Disabled disabled = new Disabled("Bob", new Address("Prague", "11000"));
        assertEquals("{\"name\":\"Bob\",\"address\":{\"city\":\"Prague\",\"zip\":\"11000\"}}",
                mapper.toJson(disabled));
        Disabled bound = mapper.fromJson(
                "{\"name\":\"Bob\",\"address\":{\"city\":\"Prague\",\"zip\":\"11000\"}}",
                Disabled.class);
        assertEquals("Prague", bound.address().city());
    }

    @Test
    void enclosingPropertyWinsCollidingKey() {
        // "city" is an enclosing property: it binds there and is NOT also
        // claimed by the unwrapped Address (Jackson known-property priority).
        Collision collision = mapper.fromJson("{\"city\":\"X\"}", Collision.class);
        assertEquals("X", collision.city());
        assertNull(collision.address().city());
    }

    @Test
    void mapPropertyFlattensToo() {
        Map<String, Object> extras = new LinkedHashMap<>();
        extras.put("a", 1L);
        WithMap value = new WithMap("n", extras);
        assertEquals("{\"name\":\"n\",\"a\":1}", mapper.toJson(value));
        WithMap bound = mapper.fromJson("{\"name\":\"n\",\"a\":1}", WithMap.class);
        assertEquals(1L, ((Number) bound.extras().get("a")).longValue());
    }

    @Test
    void pojoGathersAndWrites() {
        PojoCustomer bean = new PojoCustomer();
        bean.name = "Bob";
        bean.address = new Address("Prague", "11000");
        assertEquals("{\"name\":\"Bob\",\"city\":\"Prague\",\"zip\":\"11000\"}", mapper.toJson(bean));
        PojoCustomer bound = mapper.fromJson(
                "{\"name\":\"Bob\",\"city\":\"Prague\"}", PojoCustomer.class);
        assertEquals("Prague", bound.address.city());
    }

    @Test
    void creatorParameterGathers() {
        CreatorPojo bound = mapper.fromJson(
                "{\"name\":\"Bob\",\"city\":\"Prague\"}", CreatorPojo.class);
        assertEquals("Bob", bound.name);
        assertEquals("Prague", bound.address.city());
        assertEquals("{\"name\":\"Bob\",\"city\":\"Prague\",\"zip\":null}",
                mapper.toJson(bound));
    }

    @Test
    void anySetterDoesNotSeeClaimedKeys() {
        AnyBean bean = mapper.fromJson(
                "{\"name\":\"n\",\"a_city\":\"Prague\",\"other\":1}", AnyBean.class);
        assertEquals("Prague", bean.address.city());
        assertTrue(bean.extras.containsKey("other"), bean.extras.toString());
        assertTrue(!bean.extras.containsKey("a_city"), bean.extras.toString());
    }

    @Test
    void strictNestedUnknownStillFails() {
        JqMapper strict = JqMapper.builder().failOnUnknownProperties(true).build();
        // The unprefixed key is claimed by Address, whose own strict scan
        // rejects it.
        assertThrows(JqMapperException.class,
                () -> strict.fromJson("{\"name\":\"Bob\",\"bogus\":1}", Customer.class));
        // Prefixed keys are fine.
        assertEquals("Prague", strict.fromJson(
                "{\"name\":\"Bob\",\"city\":\"Prague\"}", Customer.class).address().city());
    }

    @Test
    void nonObjectNestedValueFailsSerialization() {
        assertThrows(JqMapperException.class,
                () -> mapper.toJson(new WithScalar("n", "not-an-object")));
    }

    public record WithScalar(String name, @JqUnwrapped String value) {}

    @Test
    void bindingSchemaDisqualifiesUnwrapped() {
        assertFalse(mapper.bindingSchemaFor(Customer.class).eligibleForDirectReader(),
                "unwrapped types cannot use generated direct readers");
    }
}
