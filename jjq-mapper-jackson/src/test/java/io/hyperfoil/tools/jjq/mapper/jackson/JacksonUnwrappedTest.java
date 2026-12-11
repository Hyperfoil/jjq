package io.hyperfoil.tools.jjq.mapper.jackson;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

import io.hyperfoil.tools.jjq.mapper.JqMapper;

/**
 * {@code @JsonUnwrapped} parity (issue #291): fields, getters, record
 * components and mix-ins flatten with prefix/suffix; null writes nothing;
 * missing keys still construct the nested object; {@code enabled=false}
 * keeps the nested form.
 */
class JacksonUnwrappedTest {

    private final JqMapper mapper = JqMapper.builder()
            .bridge(new JacksonAnnotationBridge())
            .build();

    public record Address(String city, String zip) {}

    public static class FieldBean {
        public String name;
        @JsonUnwrapped
        public Address address;

        public FieldBean() {}
    }

    public static class GetterBean {
        private String name;
        private Address address;

        public GetterBean() {}

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }

        @JsonUnwrapped
        public Address getAddress() { return address; }
        public void setAddress(Address address) { this.address = address; }
    }

    public record RecordBean(String name, @JsonUnwrapped Address address) {}

    public record Prefixed(String name,
            @JsonUnwrapped(prefix = "addr_", suffix = "_x") Address address) {}

    public record Disabled(String name,
            @JsonUnwrapped(enabled = false) Address address) {}

    public static class MixTarget {
        public String name;
        public Address address;

        public MixTarget() {}
    }

    public static abstract class MixIn {
        @JsonUnwrapped
        private Address address;
    }

    @Test
    void fieldAnnotationFlattens() {
        FieldBean bean = new FieldBean();
        bean.name = "Bob";
        bean.address = new Address("Prague", "11000");
        assertEquals("{\"name\":\"Bob\",\"city\":\"Prague\",\"zip\":\"11000\"}", mapper.toJson(bean));
        FieldBean bound = mapper.fromJson(
                "{\"name\":\"Bob\",\"city\":\"Prague\",\"zip\":\"11000\"}", FieldBean.class);
        assertEquals("Prague", bound.address.city());
    }

    @Test
    void getterAnnotationFlattens() {
        GetterBean bean = new GetterBean();
        bean.setName("Bob");
        bean.setAddress(new Address("Prague", "11000"));
        assertEquals("{\"name\":\"Bob\",\"city\":\"Prague\",\"zip\":\"11000\"}", mapper.toJson(bean));
        GetterBean bound = mapper.fromJson(
                "{\"name\":\"Bob\",\"city\":\"Prague\"}", GetterBean.class);
        assertEquals("Prague", bound.getAddress().city());
    }

    @Test
    void recordComponentFlattens() {
        RecordBean bean = new RecordBean("Bob", new Address("Prague", "11000"));
        String json = mapper.toJson(bean);
        assertEquals("{\"name\":\"Bob\",\"city\":\"Prague\",\"zip\":\"11000\"}", json);
        RecordBean bound = mapper.fromJson(json, RecordBean.class);
        assertEquals("Bob", bound.name());
        assertEquals("Prague", bound.address().city());
    }

    @Test
    void nullNestedWritesNothing() {
        assertEquals("{\"name\":\"Bob\"}", mapper.toJson(new RecordBean("Bob", null)));
    }

    @Test
    void missingKeysStillConstructNested() {
        RecordBean bound = mapper.fromJson("{\"name\":\"Bob\"}", RecordBean.class);
        assertNotNull(bound.address());
        assertNull(bound.address().city());
    }

    @Test
    void prefixAndSuffix() {
        Prefixed bean = new Prefixed("Bob", new Address("Prague", "11000"));
        assertEquals("{\"name\":\"Bob\",\"addr_city_x\":\"Prague\",\"addr_zip_x\":\"11000\"}",
                mapper.toJson(bean));
        Prefixed bound = mapper.fromJson(
                "{\"name\":\"Bob\",\"addr_city_x\":\"Prague\"}", Prefixed.class);
        assertEquals("Prague", bound.address().city());
    }

    @Test
    void disabledKeepsNestedForm() {
        Disabled bean = new Disabled("Bob", new Address("Prague", "11000"));
        assertEquals("{\"name\":\"Bob\",\"address\":{\"city\":\"Prague\",\"zip\":\"11000\"}}",
                mapper.toJson(bean));
        Disabled bound = mapper.fromJson(
                "{\"name\":\"Bob\",\"address\":{\"city\":\"Prague\"}}", Disabled.class);
        assertEquals("Prague", bound.address().city());
    }

    public static class DisableTarget {
        public String name;
        @JsonUnwrapped(enabled = false)
        public Address address;

        public DisableTarget() {}
    }

    public static abstract class DisableMixin {
        @JsonUnwrapped
        private Address address;
    }

    @Test
    void targetDisabledOverridesMixInMarker() {
        JqMapper mixed = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .addMixIn(DisableTarget.class, DisableMixin.class)
                .build();
        DisableTarget bean = new DisableTarget();
        bean.name = "Bob";
        bean.address = new Address("Prague", "11000");
        assertEquals("{\"name\":\"Bob\",\"address\":{\"city\":\"Prague\",\"zip\":\"11000\"}}",
                mixed.toJson(bean));
    }

    @Test
    void mixInAnnotationFlattens() {
        JqMapper mixed = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .addMixIn(MixTarget.class, MixIn.class)
                .build();
        MixTarget bean = new MixTarget();
        bean.name = "Bob";
        bean.address = new Address("Prague", "11000");
        assertEquals("{\"name\":\"Bob\",\"city\":\"Prague\",\"zip\":\"11000\"}", mixed.toJson(bean));
        MixTarget bound = mixed.fromJson(
                "{\"name\":\"Bob\",\"city\":\"Prague\"}", MixTarget.class);
        assertEquals("Prague", bound.address.city());
    }
}
