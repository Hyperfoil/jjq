package io.hyperfoil.tools.jjq.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.value.PrettyPrintOptions;

/**
 * Mapper pretty-printing (issue #294): the {@code prettyPrint} builder
 * switch changes {@code toJson}/{@code toJsonBytes}; {@code toPrettyJson}
 * formats on demand with the requested options.
 */
class PrettyPrintTest {

    record Point(String name, int x) {}

    private final JqMapper compact = JqMapper.builder().build();
    private final JqMapper pretty = JqMapper.builder().prettyPrint(true).build();

    private static final String EXPECTED = "{\n  \"name\" : \"Bob\",\n  \"x\" : 1\n}";

    @Test
    void defaultOutputStaysCompact() {
        assertEquals("{\"name\":\"Bob\",\"x\":1}", compact.toJson(new Point("Bob", 1)));
    }

    @Test
    void prettySwitchIndentsWriters() {
        assertEquals(EXPECTED, pretty.toJson(new Point("Bob", 1)));
        assertEquals(EXPECTED, new String(
                pretty.toJsonBytes(new Point("Bob", 1)), StandardCharsets.UTF_8));
    }

    @Test
    void toPrettyJsonFormatsOnDemand() {
        assertEquals(EXPECTED, compact.toPrettyJson(new Point("Bob", 1)));
    }

    @Test
    void toPrettyJsonHonorsOptions() {
        String out = compact.toPrettyJson(new Point("Bob", 1), PrettyPrintOptions.DEFAULT);
        assertTrue(out.contains("\"name\": \"Bob\""), out);
    }

    @Test
    void prettySwitchComposesWithRootEnvelope() {
        JqMapper wrapped = JqMapper.builder()
                .prettyPrint(true)
                .wrapRootValue(true)
                .build();
        String json = wrapped.toJson(new Point("Bob", 1));
        assertTrue(json.startsWith("{\n  \"Point\" : {"), json);
        assertTrue(json.contains("\"name\" : \"Bob\""), json);
        assertEquals(json, new String(wrapped.toJsonBytes(new Point("Bob", 1)),
                StandardCharsets.UTF_8));
    }

    @Test
    void writeJsonIndents() throws Exception {
        java.io.StringWriter out = new java.io.StringWriter();
        pretty.writeJson(new Point("Bob", 1), out);
        assertEquals(EXPECTED, out.toString());
    }

    @Test
    void toPrettyJsonOnPrettyMapperFormatsOnce() {
        assertEquals(EXPECTED, pretty.toPrettyJson(new Point("Bob", 1)));
    }

    @Test
    void treeConversionIsUnaffected() {
        assertEquals("{\"name\":\"Bob\",\"x\":1}", pretty.toJqValue(new Point("Bob", 1))
                .toJsonString());
    }
}
