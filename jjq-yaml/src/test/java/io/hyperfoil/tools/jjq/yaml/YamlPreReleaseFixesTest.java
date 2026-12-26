package io.hyperfoil.tools.jjq.yaml;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class YamlPreReleaseFixesTest {

    record ServiceConfig(String name, int port) {}

    @Test
    void plainScalarsWithColonIndicatorsAndDocMarkersQuoteAndRoundTrip() {
        JqValue seq = JqArray.of(
                JqString.of("a: b"),
                JqString.of("a:\tb"),
                JqString.of("foo:"),
                JqString.of("..."),
                JqString.of("... rest"),
                JqString.of("http://example.com:8080/path")
        );
        String yaml = JqYaml.toYaml(seq);
        assertTrue(yaml.contains("http://example.com:8080/path"), "URL stays bare: " + yaml);
        assertFalse(yaml.contains("- a: b\n"), "colon-space must be quoted: " + yaml);
        assertEquals(seq.toJsonString(), JqYaml.parse(yaml).toJsonString());

        JqValue map = JqObject.builder()
                .put("a: b", 1L)
                .put("trailing:", 2L)
                .put("...", 3L)
                .build();
        assertEquals(map.toJsonString(), JqYaml.parse(JqYaml.toYaml(map)).toJsonString());

        // Top-level "..." scalar must not reparse as document-end marker (null)
        JqValue dots = JqString.of("...");
        assertEquals("\"...\"", JqYaml.parse(JqYaml.toYaml(dots)).toJsonString());
    }

    @Test
    void nullTagConstructorsDefaultToEmpty() {
        JqValue parsed = JqYaml.parse("a: 1\n", YamlOptions.LENIENT, null);
        assertEquals("{\"a\":1}", parsed.toJsonString());
        byte[] bytes = "a: 2\n".getBytes(StandardCharsets.UTF_8);
        assertEquals("{\"a\":2}", JqYaml.parse(bytes, YamlOptions.LENIENT, null).toJsonString());
        assertEquals(1, JqYaml.parseAll(bytes, YamlOptions.LENIENT, null).size());
    }

    @Test
    void sequenceOfMappingsIndentsCleanlyForAllIndentWidths() {
        JqValue doc = JqValues.parse(
                "{\"items\":[{\"name\":\"a\",\"labels\":{\"app\":\"demo\"},\"ports\":[8080,8081]}],"
                        + "\"matrix\":[[1,2],[3,4]]}");
        for (int width : new int[]{1, 2, 4, 6}) {
            YamlEmitOptions opts = new YamlEmitOptions(width,
                    YamlEmitOptions.Style.BLOCK, YamlEmitOptions.Style.BLOCK);
            String yaml = JqYaml.toYaml(doc, opts);
            assertFalse(yaml.contains(": \n"), "no trailing space before newline (width=" + width + "):\n" + yaml);
            assertFalse(yaml.contains("- \n"), "no trailing space after dash (width=" + width + "):\n" + yaml);
            assertFalse(yaml.contains("\n\n"), "no spurious blank lines (width=" + width + "):\n" + yaml);
            assertEquals(doc.toJsonString(), JqYaml.parse(yaml).toJsonString(),
                    "round-trip failed for indentWidth=" + width + ":\n" + yaml);

            // Byte emitter matches String emitter byte-for-byte
            byte[] bytes = JqYaml.toYamlBytes(doc, opts);
            assertEquals(yaml, new String(bytes, StandardCharsets.UTF_8),
                    "byte emitter diverged for indentWidth=" + width);
        }
    }

    @Test
    void byteEmitterByteOutputAndMultiDocToYamlAllWork() throws Exception {
        JqValue d1 = JqValues.parse("{\"k\":\"v1\",\"arr\":[\"a: b\",1,true,null]}");
        JqValue d2 = JqValues.parse("{\"k\":\"v2\",\"nested\":{\"x\":42}}");
        List<JqValue> docs = List.of(d1, d2);

        // Single doc ByteOutput and OutputStream
        ByteOutput buf = new ByteOutput(64);
        JqYaml.toYaml(d1, buf);
        assertEquals(JqYaml.toYaml(d1), new String(buf.toByteArray(), StandardCharsets.UTF_8));

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        JqYaml.toYaml(d1, baos);
        assertEquals(JqYaml.toYaml(d1), baos.toString(StandardCharsets.UTF_8));

        // Multi-doc toYamlAll / toYamlAllBytes / OutputStream / Writer
        String all = JqYaml.toYamlAll(docs);
        assertEquals(all, new String(JqYaml.toYamlAllBytes(docs), StandardCharsets.UTF_8));

        ByteArrayOutputStream allOut = new ByteArrayOutputStream();
        JqYaml.toYamlAll(docs, allOut);
        assertEquals(all, allOut.toString(StandardCharsets.UTF_8));

        StringWriter allWriter = new StringWriter();
        JqYaml.toYamlAll(docs, allWriter);
        assertEquals(all, allWriter.toString());

        List<JqValue> reparsed = JqYaml.parseAll(all.getBytes(StandardCharsets.UTF_8));
        assertEquals(2, reparsed.size());
        assertEquals(d1.toJsonString(), reparsed.get(0).toJsonString());
        assertEquals(d2.toJsonString(), reparsed.get(1).toJsonString());

        assertEquals("", JqYaml.toYamlAll(List.of()));
        assertEquals(0, JqYaml.toYamlAllBytes(List.of()).length);
    }

    @Test
    void byteParseAndYamlMapperOverloadsWork(@TempDir Path dir) throws Exception {
        byte[] yamlBytes = "name: api\nport: 8080\n".getBytes(StandardCharsets.UTF_8);
        JqMapper jqMapper = JqMapper.create();

        assertEquals(new ServiceConfig("api", 8080),
                JqYaml.fromYaml(yamlBytes, jqMapper, ServiceConfig.class));

        byte[] multiBytes = "a: 1\n---\na: 2\n".getBytes(StandardCharsets.UTF_8);
        assertEquals(2, JqYaml.parseAllAsArray(multiBytes).size());
        byte[] padded = new byte[multiBytes.length + 4];
        System.arraycopy(multiBytes, 0, padded, 2, multiBytes.length);
        assertEquals(2, JqYaml.parseAll(padded, 2, multiBytes.length).size());

        YamlMapper ym = new YamlMapper(jqMapper);
        ServiceConfig fromBytes = ym.readValue(yamlBytes, ServiceConfig.class);
        assertEquals(new ServiceConfig("api", 8080), fromBytes);

        ServiceConfig fromReader = ym.readValue(new StringReader("name: reader\nport: 9090\n"), ServiceConfig.class);
        assertEquals(new ServiceConfig("reader", 9090), fromReader);

        Path file = dir.resolve("svc.yaml");
        ym.writeValue(file, fromBytes);
        assertEquals(fromBytes, ym.readValue(file, ServiceConfig.class));
        assertEquals(fromBytes, ym.readValue(new ByteArrayInputStream(Files.readAllBytes(file)), ServiceConfig.class));

        ByteArrayOutputStream os = new ByteArrayOutputStream();
        ym.writeValue(os, fromBytes);
        assertArrayEquals(ym.writeValueAsBytes(fromBytes), os.toByteArray());

        StringWriter sw = new StringWriter();
        ym.writeValue(sw, fromBytes);
        assertEquals(ym.writeValueAsString(fromBytes), sw.toString());

        // Error path still locates line from byte[] input
        byte[] bad = "name: api\nport: not-a-number\n".getBytes(StandardCharsets.UTF_8);
        var ex = assertThrows(java.io.IOException.class, () -> ym.readValue(bad, ServiceConfig.class));
        assertTrue(ex.getMessage().contains("at line 2"), "expected line number in error: " + ex.getMessage());
    }
}
