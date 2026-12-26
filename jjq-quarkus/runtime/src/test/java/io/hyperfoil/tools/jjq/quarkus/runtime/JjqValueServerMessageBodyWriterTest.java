package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import jakarta.ws.rs.core.MediaType;
import org.jboss.resteasy.reactive.server.spi.ServerHttpResponse;
import org.jboss.resteasy.reactive.server.spi.ServerRequestContext;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pre-sized buffer acquisition pins for
 * {@link JjqValueServerMessageBodyWriter#writeResponse} (issue #272):
 * small (&lt;8 KB), medium (8 KB–1 MB), and large (&gt;1 MB retention cap)
 * {@code JqValue} responses must serialize byte-identically through the
 * pre-sized path, and the response buffer pool must stay healthy after
 * large (discarded) and medium (retained) responses.
 */
class JjqValueServerMessageBodyWriterTest {

    private static final JjqValueServerMessageBodyWriter writer = new JjqValueServerMessageBodyWriter();

    /** Non-Vert.x context whose response captures the body passed to end(byte[]). */
    private static byte[] lastBody;

    private static ServerRequestContext capturingContext() {
        ClassLoader loader = JjqValueServerMessageBodyWriterTest.class.getClassLoader();
        ServerHttpResponse response = (ServerHttpResponse) Proxy.newProxyInstance(loader,
                new Class<?>[] { ServerHttpResponse.class }, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "end" -> {
                            if (args != null && args.length == 1 && args[0] instanceof byte[] body) {
                                lastBody = body;
                            }
                            return null;
                        }
                        case "setResponseHeader" -> {
                            return proxy;
                        }
                        default -> {
                            return proxy;
                        }
                    }
                });
        return (ServerRequestContext) Proxy.newProxyInstance(loader,
                new Class<?>[] { ServerRequestContext.class }, (proxy, method, args) -> {
                    if (method.getName().equals("getResponseMediaType")) {
                        return MediaType.APPLICATION_JSON_TYPE;
                    }
                    return response;
                });
    }

    private static byte[] write(JqValue value) throws Exception {
        lastBody = null;
        writer.writeResponse(value, null, capturingContext());
        assertNotNull(lastBody, "response body captured");
        return lastBody;
    }

    private static void assertBodyMatches(JqValue value) throws Exception {
        byte[] body = write(value);
        String expected = value.toJsonString();
        assertEquals(expected, new String(body, StandardCharsets.UTF_8));
        assertEquals(expected.getBytes(StandardCharsets.UTF_8).length, body.length);
    }

    @Test
    void smallResponseSerializesIdentically() throws Exception {
        assertBodyMatches(JqValues.parse("{\"name\":\"ann\",\"age\":30,\"active\":true}"));
        assertBodyMatches(JqValues.parse("[1,2,3]"));
        assertBodyMatches(JqValues.parse("null"));
        assertBodyMatches(JqValues.parse("42"));
    }

    @Test
    void mediumResponseSerializesIdentically() throws Exception {
        // ~48 KB: above the 8 KB pooled initial capacity, within retention.
        StringBuilder sb = new StringBuilder("{\"items\":[");
        for (int i = 0; i < 600; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"id\":").append(i).append(",\"data\":\"")
              .append("x".repeat(64)).append("\"}");
        }
        sb.append("]}");
        JqValue medium = JqValues.parse(sb.toString().getBytes(StandardCharsets.UTF_8));
        assertTrue(medium.estimatedSizeInBytes() > 8192, "medium fixture exceeds 8 KB");
        assertTrue(medium.estimatedSizeInBytes() < 1024 * 1024, "medium fixture within retention");
        assertBodyMatches(medium);
        // Repeat: the retained grown pooled buffer serves subsequent responses.
        assertBodyMatches(medium);
    }

    @Test
    void largeResponseSerializesIdenticallyAndKeepsThePoolHealthy() throws Exception {
        // ~1.5 MB: above the 1 MB retention cap — the exact-size unpooled
        // path (a pooled buffer would be discarded on every request).
        StringBuilder sb = new StringBuilder("{\"rows\":[");
        for (int i = 0; i < 15000; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"id\":").append(i).append(",\"payload\":\"")
              .append("y".repeat(80)).append("\"}");
        }
        sb.append("]}");
        JqValue large = JqValues.parse(sb.toString().getBytes(StandardCharsets.UTF_8));
        assertTrue(large.estimatedSizeInBytes() > 1024 * 1024, "large fixture exceeds retention cap");
        assertBodyMatches(large);
        // Repeated large responses stay identical (no pool carry-over state).
        assertBodyMatches(large);
        // The pool stays healthy: a subsequent small response works and the
        // pooled path is unaffected by the discarded exact-size buffers.
        assertBodyMatches(JqValues.parse("{\"ok\":true}"));
        ByteOutput pooled = JqValues.acquireByteBuffer();
        pooled.writeAsciiString("probe");
        assertEquals(5, pooled.size());
        JqValues.discardByteBuffer(pooled);
    }

    @Test
    void escapedExpansionBeyondEstimateStillSerializes() throws Exception {
        // JSON \n escapes round-trip 2 source bytes -> 2 output bytes
        // (they exercise the escape path but do not expand); the real
        // expansion is numeric: 1e-5 (4 source bytes) -> 0.00001 (7 output
        // bytes), 5000x. Output beyond the source-length estimate must
        // grow past the reservation without corruption (pooled doubling or
        // the exact-size overflow-parking path).
        StringBuilder sb = new StringBuilder("{\"vals\":[");
        for (int i = 0; i < 5000; i++) {
            if (i > 0) sb.append(',');
            sb.append("1e-5");
        }
        sb.append("],\"esc\":\"");
        for (int i = 0; i < 3000; i++) sb.append("a\\n");
        sb.append("\"}");
        JqValue expanding = JqValues.parse(sb.toString().getBytes(StandardCharsets.UTF_8));
        assertBodyMatches(expanding);
        // The same fixture above the retention cap exercises the exact-size
        // overflow-parking (forExactSize + spill) path.
        StringBuilder big = new StringBuilder("{\"vals\":[");
        for (int i = 0; i < 5000; i++) {
            if (i > 0) big.append(',');
            big.append("1e-5");
        }
        big.append("],\"esc\":\"");
        for (int i = 0; i < 3000; i++) big.append("a\\n");
        big.append("\",\"pad\":[");
        for (int i = 0; i < 110_000; i++) {
            if (i > 0) big.append(',');
            big.append("\"zzzzzzzz\"");
        }
        big.append("]}");
        JqValue bigExpanding = JqValues.parse(big.toString().getBytes(StandardCharsets.UTF_8));
        assertTrue(bigExpanding.estimatedSizeInBytes() > 1024 * 1024,
                "big fixture above retention: " + bigExpanding.estimatedSizeInBytes());
        assertBodyMatches(bigExpanding);
    }

    @Test
    void exactFitResponseReturnsZeroCopy() throws Exception {
        // A parsed value's serialization is typically byte-identical to its
        // source: the estimate is exact and the buffer fits on the first
        // reservation (no growth, no spill).
        String json = "{\"a\":1,\"b\":\"c\",\"d\":[true,false,null],\"e\":0.5}";
        JqValue parsed = JqValues.parse(json.getBytes(StandardCharsets.UTF_8));
        assertEquals(json.getBytes(StandardCharsets.UTF_8).length, parsed.estimatedSizeInBytes());
        assertBodyMatches(parsed);
    }

    @Test
    void nullValueEndsWithoutBody() throws Exception {
        lastBody = null;
        writer.writeResponse(null, null, capturingContext());
        assertNull(lastBody, "null value ends the response without a body");
    }
}
