package io.hyperfoil.tools.jjq.mapper.jackson;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonRawValue;

import io.hyperfoil.tools.jjq.mapper.JqMapper;

/**
 * {@code @JsonRawValue} parity (issue #291): pre-serialized JSON fragments
 * pass through the JSON writers verbatim; null renders as {@code null};
 * deserialization binds the string normally. Accessor placement and record
 * components both resolve through the bridge's field-then-accessor scan.
 */
class JacksonRawValueTest {

    private final JqMapper mapper = JqMapper.builder()
            .bridge(new JacksonAnnotationBridge())
            .build();

    public static class GetterRaw {
        private String payload = "{\"a\":1}";
        private String name = "n";

        public GetterRaw() {}

        @JsonRawValue
        public String getPayload() { return payload; }
        public String getName() { return name; }
    }

    public record RawRecord(@JsonRawValue String payload, String name) {}

    public static class FieldRaw {
        @JsonRawValue
        public String payload;
        public String name;

        public FieldRaw() {}
    }

    @Test
    void getterAnnotationPassesThrough() {
        assertEquals("{\"payload\":{\"a\":1},\"name\":\"n\"}", mapper.toJson(new GetterRaw()));
    }

    @Test
    void recordComponentPassesThrough() {
        RawRecord record = new RawRecord("[1, {\"b\":2}]", "e");
        String expected = "{\"payload\":[1, {\"b\":2}],\"name\":\"e\"}";
        assertEquals(expected, mapper.toJson(record));
        assertEquals(expected, new String(mapper.toJsonBytes(record), StandardCharsets.UTF_8));
    }

    @Test
    void fieldAnnotationPassesThrough() {
        FieldRaw bean = new FieldRaw();
        bean.payload = "true";
        bean.name = "n";
        assertEquals("{\"payload\":true,\"name\":\"n\"}", mapper.toJson(bean));
    }

    public static class FalseOverride {
        @JsonRawValue(false)
        public String payload = "[1]";
        public String name = "n";

        public FalseOverride() {}
    }

    @Test
    void explicitFalseIsNotRaw() {
        assertEquals("{\"payload\":\"[1]\",\"name\":\"n\"}",
                mapper.toJson(new FalseOverride()));
    }

    @Test
    void nullStaysNull() {
        assertEquals("{\"payload\":null,\"name\":\"e\"}", mapper.toJson(new RawRecord(null, "e")));
    }

    @Test
    void deserializationBindsStringNormally() {
        RawRecord record = mapper.fromJson(
                "{\"payload\":\"{\\\"a\\\":1}\",\"name\":\"e\"}", RawRecord.class);
        assertEquals("{\"a\":1}", record.payload());
    }

    @Test
    void treeConversionParsesFragment() {
        assertEquals("[1,2]",
                mapper.toJqValue(new RawRecord(" [1, 2] ", "e")).getField("payload").toJsonString());
    }
}
