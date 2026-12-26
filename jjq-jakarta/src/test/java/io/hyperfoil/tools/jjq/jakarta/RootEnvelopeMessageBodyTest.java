package io.hyperfoil.tools.jjq.jakarta;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqRootName;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqValues;

/**
 * REST integration honors the mapper's root-envelope settings (issue #291
 * review): the shared writer wraps, and the reader's generic branch (which
 * parses to a JqValue itself) unwraps instead of binding the envelope.
 */
class RootEnvelopeMessageBodyTest {

    @JqRootName("user")
    public record User(String name) {}

    private static String serialize(JqMapper mapper, Object value) {
        ByteOutput out = JqValues.acquireByteBuffer();
        try {
            JqMappedMessageBodyWriter.serializeBody(mapper, value, value.getClass(), out);
            return new String(out.rawBytes(), 0, out.size(), StandardCharsets.UTF_8);
        } finally {
            JqValues.discardByteBuffer(out);
        }
    }

    @Test
    void writerWrapsEnabledDocuments() {
        JqMapper mapper = JqMapper.builder().wrapRootValue(true).build();
        assertEquals("{\"user\":{\"name\":\"Bob\"}}", serialize(mapper, new User("Bob")));
    }

    @Test
    void writerPrettyPrintsEnabledDocuments() {
        JqMapper mapper = JqMapper.builder().prettyPrint(true).build();
        String json = serialize(mapper, new User("Bob"));
        assertEquals("{\n  \"name\" : \"Bob\"\n}", json);
    }

    @Test
    void genericReaderBranchUnwraps() {
        JqMapper mapper = JqMapper.builder().unwrapRootValue(true).build();
        Object bound = JqMappedMessageBodyReader.decodeBytes(mapper, User.class, User.class, 0,
                "{\"user\":{\"name\":\"Bob\"}}".getBytes(StandardCharsets.UTF_8));
        assertNotNull(bound);
        assertEquals("Bob", ((User) bound).name());
    }

    @Test
    void directReaderBranchUnwraps() {
        JqMapper mapper = JqMapper.builder().unwrapRootValue(true).build();
        Object bound = JqMappedMessageBodyReader.decodeBytes(mapper, User.class, User.class,
                JqMappedMessageBodyReader.MODE_DIRECT,
                "{\"user\":{\"name\":\"Bob\"}}".getBytes(StandardCharsets.UTF_8));
        assertNotNull(bound);
        assertEquals("Bob", ((User) bound).name());
    }
}
