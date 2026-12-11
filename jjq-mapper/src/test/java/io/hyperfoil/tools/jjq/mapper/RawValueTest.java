package io.hyperfoil.tools.jjq.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.value.JqValue;

/**
 * {@code @JqRawValue} (issue #291): CharSequence content serializes verbatim
 * as JSON — no quoting, no escaping, no reformatting — while deserialization
 * binds the property normally. The tree conversion parses the fragment so
 * {@code JqValue} output stays valid.
 */
class RawValueTest {

    private final JqMapper mapper = JqMapper.builder().build();

    public record RawRecord(@JqRawValue String payload, String name) {}

    public static class RawBean {
        @JqRawValue
        public String payload;
        public String name;
        @JqRawValue
        public int count;

        public RawBean() {}
    }

    public record PlainRecord(String payload) {}

    @Test
    void recordRawSerializesVerbatim() {
        RawRecord record = new RawRecord("{\"kind\":\"click\", \"x\":[1, 2]}", "e1");
        String expected = "{\"payload\":{\"kind\":\"click\", \"x\":[1, 2]},\"name\":\"e1\"}";
        assertEquals(expected, mapper.toJson(record));
        assertEquals(expected, new String(mapper.toJsonBytes(record), StandardCharsets.UTF_8));
    }

    @Test
    void beanRawSerializesVerbatim() {
        RawBean bean = new RawBean();
        bean.payload = "[1,2,3]";
        bean.name = "n";
        bean.count = 7;
        assertEquals("{\"payload\":[1,2,3],\"name\":\"n\",\"count\":7}", mapper.toJson(bean));
    }

    @Test
    void nullRawSerializesAsNull() {
        assertEquals("{\"payload\":null,\"name\":\"e1\"}",
                mapper.toJson(new RawRecord(null, "e1")));
    }

    @Test
    void unannotatedStringStaysQuoted() {
        assertEquals("{\"payload\":\"[1,2,3]\"}",
                mapper.toJson(new PlainRecord("[1,2,3]")));
    }

    @Test
    void treeConversionParsesFragment() {
        // JqValue cannot hold raw text: the fragment is parsed, so the tree
        // is a valid JSON value (whitespace formatting normalized).
        JqValue tree = mapper.toJqValue(new RawRecord("[1, 2]", "e1"));
        assertEquals("[1,2]", tree.getField("payload").toJsonString());
    }

    @Test
    void deserializationBindsNormally() {
        RawRecord record = mapper.fromJson(
                "{\"payload\":\"[1,2]\",\"name\":\"e1\"}", RawRecord.class);
        assertEquals("[1,2]", record.payload());
        assertEquals("e1", record.name());
    }

    @Test
    void rawMarkerOnNonStringValueIsUnaffected() {
        // Jackson parity: the annotation only changes CharSequence content;
        // a numeric property keeps its normal wire form.
        RawBean bean = new RawBean();
        bean.payload = null;
        bean.count = 42;
        String json = mapper.toJson(bean);
        assertTrue(json.contains("\"count\":42"), json);
    }
}
