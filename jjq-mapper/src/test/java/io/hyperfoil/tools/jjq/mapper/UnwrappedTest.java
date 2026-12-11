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
                "{\"name\":\"n\",\"a_city\":\"Prague\",\"a_bogus\":1,\"other\":2}",
                AnyBean.class);
        assertEquals("Prague", bean.address.city());
        assertTrue(bean.extras.containsKey("other"), bean.extras.toString());
        assertTrue(!bean.extras.containsKey("a_city"), bean.extras.toString());
        // Affix-matching but unknown to the nested type: forwarded, not
        // swallowed (review finding 1).
        assertTrue(bean.extras.containsKey("a_bogus"), bean.extras.toString());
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

    public record Audit(String createdBy, String updatedBy) {}

    public record Order(String id, @JqUnwrapped Address address,
            @JqUnwrapped Audit audit) {}

    public record Left(String x) {}

    public record Right(String x) {}

    public record TwoUnwrapped(String id, @JqUnwrapped Left left, @JqUnwrapped Right right) {}

    public record Geo(String lat, String lon) {}

    public record AddressWithGeo(String city, @JqUnwrapped Geo geo) {}

    public record NestedUnwrapped(String id, @JqUnwrapped AddressWithGeo address,
            @JqUnwrapped Audit audit) {}

    public static class AnyUnprefixed {
        public String name;
        @JqUnwrapped
        public Address address;
        public final Map<String, Object> extras = new LinkedHashMap<>();

        public AnyUnprefixed() {}

        @JqAnySetter
        public void extra(String key, Object value) {
            extras.put(key, value);
        }
    }

    public static class PrivateUnwrapped {
        public String name;
        @JqUnwrapped
        private Address address;

        public PrivateUnwrapped() {}

        Address address() { return address; }
    }

    public record ReadOnlyUnwrapped(
            String name,
            @JqAccess(JqAccess.Access.READ_ONLY) @JqUnwrapped Address address) {}

    public record WithMapInner(String tag, @JqUnwrapped Map<String, Object> extras) {}

    public record Outer(String id, @JqUnwrapped WithMapInner meta,
            @JqUnwrapped Audit audit) {}

    public record ReadOnlyFirst(
            @JqAccess(JqAccess.Access.READ_ONLY) @JqUnwrapped Address address, String city) {}

    public record ReadOnlyLast(
            String city, @JqAccess(JqAccess.Access.READ_ONLY) @JqUnwrapped Address address) {}

    public record Wrapped(String city) {}

    public static class WrappedConverter implements ValueConverter<Wrapped> {
        @Override
        public io.hyperfoil.tools.jjq.value.JqValue toJqValue(Wrapped value) {
            return io.hyperfoil.tools.jjq.value.JqObject.builder(1)
                    .put("city", value.city()).build();
        }

        @Override
        public Wrapped fromJqValue(io.hyperfoil.tools.jjq.value.JqValue value) {
            return new Wrapped(value.getField("city").asString(null));
        }
    }

    public record ConvertedUnwrapped(String id, @JqUnwrapped Wrapped wrapped,
            @JqUnwrapped Audit audit) {}

    public static class FieldOnlyCreator {
        public final String name;
        @JqUnwrapped
        public final Address address;

        @JqCreator
        public FieldOnlyCreator(@JqName("name") String name,
                @JqName("address") Address address) {
            this.name = name;
            this.address = address;
        }
    }

    @Test
    void multipleUnprefixedUnwrappedFieldsRouteByNestedKeys() {
        // The first unprefixed field must not steal its sibling's keys.
        Order order = mapper.fromJson(
                "{\"id\":\"o\",\"city\":\"Prague\",\"createdBy\":\"a\",\"updatedBy\":\"b\"}",
                Order.class);
        assertEquals("Prague", order.address().city());
        assertEquals("a", order.audit().createdBy());
        assertEquals("b", order.audit().updatedBy());
        assertEquals("{\"id\":\"o\",\"city\":\"Prague\",\"zip\":null,"
                + "\"createdBy\":\"a\",\"updatedBy\":\"b\"}", mapper.toJson(order));
    }

    @Test
    void nestedUnwrappedKeysRouteRecursively() {
        // Claiming descends through the nested type's own unwrapped fields.
        NestedUnwrapped value = mapper.fromJson(
                "{\"id\":\"o\",\"city\":\"Prague\",\"lat\":\"50\",\"lon\":\"14\","
                        + "\"createdBy\":\"a\",\"updatedBy\":\"b\"}",
                NestedUnwrapped.class);
        assertEquals("Prague", value.address().city());
        assertEquals("50", value.address().geo().lat());
        assertEquals("14", value.address().geo().lon());
        assertEquals("a", value.audit().createdBy());
        assertEquals("b", value.audit().updatedBy());
    }

    @Test
    void nestedOpenTargetDoesNotStealClosedSiblingKeys() {
        // meta has a closed name ("tag") plus an open nested Map; audit is
        // closed. "createdBy" belongs to audit, "other" is the Map leftover.
        Outer value = mapper.fromJson(
                "{\"id\":\"o\",\"tag\":\"t\",\"createdBy\":\"a\",\"updatedBy\":\"b\","
                        + "\"other\":1}",
                Outer.class);
        assertEquals("t", value.meta().tag());
        assertEquals("a", value.audit().createdBy());
        assertEquals("b", value.audit().updatedBy());
        assertEquals(1L, ((Number) value.meta().extras().get("other")).longValue());
        assertTrue(!value.meta().extras().containsKey("createdBy"),
                value.meta().extras().toString());
    }

    @Test
    void converterBackedUnwrappedTargetIsOpen() {
        JqMapper withConverter = JqMapper.builder()
                .registerConverter(Wrapped.class, new WrappedConverter())
                .build();
        ConvertedUnwrapped value = withConverter.fromJson(
                "{\"id\":\"i\",\"city\":\"Prague\",\"createdBy\":\"a\"}",
                ConvertedUnwrapped.class);
        assertEquals("Prague", value.wrapped().city());
        assertEquals("a", value.audit().createdBy());
        assertEquals("{\"id\":\"i\",\"city\":\"Prague\",\"createdBy\":\"a\","
                + "\"updatedBy\":null}", withConverter.toJson(value));
    }

    @Test
    void readOnlyUnwrappedOnlyFieldStillGuardsCollisions() {
        // The unwrapped property flattens but never gathers: serialization
        // must still drop the colliding flattened key (review finding 1).
        ReadOnlyFirst first = new ReadOnlyFirst(new Address("Prague", "11000"), "X");
        assertEquals("{\"zip\":\"11000\",\"city\":\"X\"}", mapper.toJson(first));
        ReadOnlyLast last = new ReadOnlyLast("X", new Address("Prague", "11000"));
        assertEquals("{\"city\":\"X\",\"zip\":\"11000\"}", mapper.toJson(last));
    }

    @Test
    void multipleUnprefixedUnwrappedFieldsStrict() {
        JqMapper strict = JqMapper.builder().failOnUnknownProperties(true).build();
        Order order = strict.fromJson(
                "{\"id\":\"o\",\"city\":\"Prague\",\"createdBy\":\"a\",\"updatedBy\":\"b\"}",
                Order.class);
        assertEquals("Prague", order.address().city());
        assertEquals("a", order.audit().createdBy());
    }

    @Test
    void unprefixedUnwrappedForwardsUnclaimedKeysToAnySetter() {
        AnyUnprefixed bean = mapper.fromJson(
                "{\"name\":\"n\",\"city\":\"Prague\",\"other\":1}", AnyUnprefixed.class);
        assertEquals("Prague", bean.address.city());
        assertTrue(bean.extras.containsKey("other"), bean.extras.toString());
        assertTrue(!bean.extras.containsKey("city"), bean.extras.toString());
    }

    @Test
    void unwrappedDeclarationNameIsForwardedNotSwallowed() {
        AnyUnprefixed bean = mapper.fromJson(
                "{\"name\":\"n\",\"address\":{\"city\":\"Prague\"}}", AnyUnprefixed.class);
        // The declaration name is not a document key: it is forwarded (the
        // unwrapped value itself is always constructed, hence an empty one).
        assertNotNull(bean.address);
        assertTrue(bean.extras.containsKey("address"), bean.extras.toString());
    }

    @Test
    void serializationCollisionKeepsEnclosingProperty() {
        // No duplicate keys, no overwrite: the enclosing property wins.
        String json = mapper.toJson(new Collision("X", new Address("Prague", "11000")));
        assertEquals("{\"city\":\"X\",\"zip\":\"11000\"}", json);
        assertEquals(json, mapper.toJqValue(new Collision("X", new Address("Prague", "11000")))
                .toJsonString());
    }

    @Test
    void twoUnwrappedFieldsWithSameKeyStayUnique() {
        String json = mapper.toJson(new TwoUnwrapped("i",
                new Left("a"), new Right("b")));
        assertEquals("{\"id\":\"i\",\"x\":\"b\"}", json);
    }

    @Test
    void privateAccessorlessUnwrappedSerializes() {
        // #95.2 opt-in: the explicit unwrapped marker keeps the field.
        PrivateUnwrapped bean = new PrivateUnwrapped();
        bean.name = "n";
        bean.address = new Address("Prague", "11000");
        assertEquals("{\"name\":\"n\",\"city\":\"Prague\",\"zip\":\"11000\"}",
                mapper.toJson(bean));
    }

    @Test
    void readOnlyUnwrappedComponentStaysNull() {
        ReadOnlyUnwrapped value = mapper.fromJson(
                "{\"name\":\"n\",\"city\":\"Prague\"}", ReadOnlyUnwrapped.class);
        assertEquals("n", value.name());
        assertNull(value.address());
    }

    @Test
    void creatorParameterInheritsFieldUnwrappedMarker() {
        // Jackson style: the marker sits on the field; the creator parameter
        // binds the gathered object.
        FieldOnlyCreator bound = mapper.fromJson(
                "{\"name\":\"n\",\"city\":\"Prague\"}", FieldOnlyCreator.class);
        assertEquals("n", bound.name);
        assertNotNull(bound.address);
        assertEquals("Prague", bound.address.city());
        assertEquals("{\"name\":\"n\",\"city\":\"Prague\",\"zip\":null}",
                mapper.toJson(bound));
    }

    @Test
    void bindingSchemaDisqualifiesUnwrapped() {
        assertFalse(mapper.bindingSchemaFor(Customer.class).eligibleForDirectReader(),
                "unwrapped types cannot use generated direct readers");
    }
}
