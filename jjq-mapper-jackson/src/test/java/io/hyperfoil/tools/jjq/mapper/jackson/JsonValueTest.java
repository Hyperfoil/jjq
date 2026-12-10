package io.hyperfoil.tools.jjq.mapper.jackson;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonValue;

import io.hyperfoil.tools.jjq.mapper.JqMapper;

/**
 * @JsonValue support for POJOs/records and enum deserialization (issue
 * #290): a type with a @JsonValue accessor serializes as its unwrapped
 * value (Jackson parity, ser-side only); enums reverse-look-up constants
 * by @JsonValue wire form; field-level and non-public accessors resolve.
 */
class JsonValueTest {

    private final JqMapper mapper = JqMapper.builder()
            .bridge(new JacksonAnnotationBridge())
            .build();

    /** Wrap a value in JSON double quotes (avoids escaped-literal churn). */
    private static String quoted(String s) {
        return '"' + s + '"';
    }

    // ---- record with @JsonValue on the accessor ----

    public record Email(@JsonValue String value) {}

    @Test
    void recordJsonValueSerializesUnwrapped() {
        Email email = new Email("alice@example.org");
        String expected = quoted("alice@example.org");
        assertEquals(expected, mapper.toJson(email));
        assertEquals(expected, mapper.toJqValue(email).toJsonString());
    }

    // ---- POJO with @JsonValue on a public getter ----

    public static class Money {
        private BigDecimal amount;

        public Money(BigDecimal amount) { this.amount = amount; }
        public Money() { this.amount = BigDecimal.ZERO; }

        @JsonValue
        public BigDecimal getAmount() { return amount; }

        public void setAmount(BigDecimal amount) { this.amount = amount; }
    }

    @Test
    void pojoJsonValueSerializesUnwrapped() {
        assertEquals("19.99", mapper.toJson(new Money(new BigDecimal("19.99"))));
    }

    // ---- POJO with @JsonValue on a non-public getter ----

    public static class Secret {
        private final String text;

        public Secret() { this.text = "hidden"; }

        @JsonValue
        String getText() { return text; } // non-public
    }

    @Test
    void nonPublicJsonValueAccessorResolves() {
        assertEquals(quoted("hidden"), mapper.toJson(new Secret()));
    }

    // ---- POJO with @JsonValue on a private field ----

    public static class StatusCode {
        @JsonValue
        private int code;

        public StatusCode() {}

        public int getCode() { return code; }
        public void setCode(int code) { this.code = code; }
    }

    @Test
    void fieldLevelJsonValueResolvesThroughGetter() {
        StatusCode sc = new StatusCode();
        sc.setCode(200);
        assertEquals("200", mapper.toJson(sc));
    }

    // ---- record with @JsonValue on a numeric component ----

    public record Quantity(@JsonValue int count) {}

    @Test
    void recordJsonValueSerializesNumber() {
        assertEquals("42", mapper.toJson(new Quantity(42)));
    }

    // ---- enum @JsonValue deser ----

    public enum Status {
        ACTIVE, INACTIVE;

        @JsonValue
        public String getDisplayName() {
            return name().charAt(0) + name().substring(1).toLowerCase();
        }
    }

    @Test
    void enumJsonValueSerUsesAccessor() {
        assertEquals(quoted("Active"), mapper.toJson(Status.ACTIVE));
    }

    @Test
    void enumJsonValueDeserReverseLooksUp() {
        assertEquals(Status.ACTIVE, mapper.fromJson(quoted("Active"), Status.class));
        assertEquals(Status.INACTIVE, mapper.fromJson(quoted("Inactive"), Status.class));
        assertEquals(Status.ACTIVE, mapper.fromJson(quoted("ACTIVE"), Status.class));
    }

    // ---- @JsonValue with numbers (enum) ----

    public enum HttpCode {
        OK(200), NOT_FOUND(404);

        private final int code;

        HttpCode(int code) { this.code = code; }

        @JsonValue
        public int getCode() { return code; }
    }

    @Test
    void enumJsonValueNumberSerAndDeser() {
        assertEquals("200", mapper.toJson(HttpCode.OK));
        assertEquals(HttpCode.OK, mapper.fromJson("200", HttpCode.class));
        assertEquals(HttpCode.NOT_FOUND, mapper.fromJson("404", HttpCode.class));
    }

    // ---- self-returning @JsonValue accessor (identity wrapper) ----

    public static class IdentityWrapper {
        private String inner;

        public IdentityWrapper() {}
        public IdentityWrapper(String inner) { this.inner = inner; }

        @JsonValue
        public IdentityWrapper self() { return this; }

        // Jackson treats a self-returning @JsonValue as a no-op (the type
        // serializes structurally). The guard must fall through cleanly,
        // not StackOverflow or NPE.
        public String getInner() { return inner; }
        public void setInner(String inner) { this.inner = inner; }
    }

    @Test
    void selfReturningJsonValueFallsThroughStructurally() {
        IdentityWrapper w = new IdentityWrapper();
        w.setInner("value");
        String json = mapper.toJson(w);
        assertEquals(quoted("inner") + ":" + quoted("value"),
                json.replace("{", "").replace("}", ""));
    }

    // ---- unwrap inside collections ----

    @Test
    void jsonValueTypesUnwrapInsideCollections() {
        var emails = java.util.List.of(new Email("a@x.org"), new Email("b@x.org"));
        assertEquals(quoted("a@x.org") + "," + quoted("b@x.org"),
                mapper.toJqValue(emails).toJsonString()
                        .replace("[", "").replace("]", ""));
    }
}
