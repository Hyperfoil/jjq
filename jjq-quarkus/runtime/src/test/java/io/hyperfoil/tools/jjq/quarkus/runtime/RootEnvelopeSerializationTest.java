package io.hyperfoil.tools.jjq.quarkus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqRootName;
import io.hyperfoil.tools.jjq.value.BytOutput;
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
        BytOutput out = JqValues.acquireByteBuffer();
        try {
            JjqRestReplacement.serializeBody(mapper, value, value.getClass(), out, restReplacement);
            return new String(out.rawBytes(), 0, out.size(), StandardCharsets.UTF_8);
        } finally {
            JqValues.discardByteBuffer(out);
        }
    }

    @Test
    void bothWriterModesWrap() {
        assertEquals("{\"user\":{\"name\":\"Bob\"}}", serialize(new User("Bob"), false));
        assertEquals("{\"user\":{\"name\":\"Bob\"}}", serialize(new User("Bob"), true));
    }
}
