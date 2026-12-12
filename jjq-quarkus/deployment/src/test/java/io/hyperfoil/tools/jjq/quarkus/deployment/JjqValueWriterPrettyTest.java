package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.lang.annotation.Annotation;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqValueClientMessageBodyWriter;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqValueServerMessageBodyWriter;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;

/**
 * Raw {@link JqValue} writers honor {@code quarkus.jjq.pretty-print}
 * (issue #295 review), while the standalone no-arg constructors keep the
 * previous compact behavior.
 */
class JjqValueWriterPrettyTest {

    private static JqValue value() {
        return JqValues.parse("{\"a\":1}");
    }

    @Test
    void clientWriterHonorsPrettyPrint() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new JjqValueClientMessageBodyWriter(
                JqMapper.builder().prettyPrint(true).build())
                .writeTo(value(), JqValue.class, JqValue.class, new Annotation[0],
                        null, null, out);
        String json = out.toString(StandardCharsets.UTF_8);
        assertTrue(json.contains("\n"), json);
        assertTrue(json.contains("\"a\""), json);
    }

    @Test
    void serverWriterHonorsPrettyPrint() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new JjqValueServerMessageBodyWriter(
                JqMapper.builder().prettyPrint(true).build())
                .writeTo(value(), JqValue.class, JqValue.class, new Annotation[0],
                        null, null, out);
        String json = out.toString(StandardCharsets.UTF_8);
        assertTrue(json.contains("\n"), json);
        assertTrue(json.contains("\"a\""), json);
    }

    @Test
    void standaloneWritersStayCompact() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new JjqValueClientMessageBodyWriter()
                .writeTo(value(), JqValue.class, JqValue.class, new Annotation[0],
                        null, null, out);
        assertFalse(out.toString(StandardCharsets.UTF_8).contains("\n"));
    }
}
