package io.hyperfoil.tools.jjq.quarkus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqRootName;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqValues;

/**
 * Quarkus REST writers honor the mapper's root envelope in both modes
 * (issue #291 review).
 */
class RootEnvelopeSerializationTest {

    @JqRootName("user")
    public record User(String name) {}

    private static String serialize(Object value, boolean restReplacement) {
        JqMapper mapper = JqMapper.builder().wrapRootValue(true).build();
        ByteOutput out = JqValues.acquireByteBuffer();
        try {
            JjqRestReplacement.serializeBody(mapper, value, value.getClass(), out, restReplacement);
            return new String(out.rawBytes(), 0, out.size(), StandardCharsets.UTF_8);
        } finally {
            JqValues.discardByteBuffer(out);
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void clientReaderUnwraps() throws Exception {
        JqMapper mapper = JqMapper.builder().unwrapRootValue(true).build();
        JjqClientMessageBodyReader reader = new JjqClientMessageBodyReader(mapper);
        Object bound = reader.readFrom((Class) User.class, User.class,
                new java.lang.annotation.Annotation[0],
                jakarta.ws.rs.core.MediaType.APPLICATION_JSON_TYPE, null,
                new java.io.ByteArrayInputStream(
                        "{\"user\":{\"name\":\"Bob\"}}".getBytes(StandardCharsets.UTF_8)));
        assertEquals("Bob", ((User) bound).name());
    }

    @Test
    void prettyPrintReachesBothWriterModes() {
        for (boolean restReplacement : new boolean[] {false, true}) {
            Object value = new User("Bob");
            JqMapper mapper = JqMapper.builder().prettyPrint(true).build();
            io.hyperfoil.tools.jjq.value.ByteOutput out =
                    JqValues.acquireByteBuffer();
            try {
                JjqRestReplacement.serializeBody(mapper, value, User.class, out, restReplacement);
                assertEquals("{\n  \"name\" : \"Bob\"\n}",
                        new String(out.rawBytes(), 0, out.size(), StandardCharsets.UTF_8));
            } finally {
                JqValues.discardByteBuffer(out);
            }
        }
    }

    @Test
    void bothWriterModesWrap() {
        assertEquals("{\"user\":{\"name\":\"Bob\"}}", serialize(new User("Bob"), false));
        assertEquals("{\"user\":{\"name\":\"Bob\"}}", serialize(new User("Bob"), true));
    }
}
