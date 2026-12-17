package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jsonb.JjqJsonb;
import io.hyperfoil.tools.jjq.value.BytOutput;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.quarkus.arc.ClientProxy;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.json.bind.Jsonb;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.resteasy.reactive.common.providers.serialisers.JsonMessageBodyWriterUtil;
import org.jboss.resteasy.reactive.server.NoopCloseAndFlushOutputStream;
import org.jboss.resteasy.reactive.server.StreamingOutputStream;
import org.jboss.resteasy.reactive.server.spi.ServerMessageBodyWriter;
import org.jboss.resteasy.reactive.server.spi.ServerRequestContext;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;

/**
 * Quarkus REST {@link ServerMessageBodyWriter} for {@code quarkus-rest-jsonb}
 * backed by {@link JjqJsonb}.
 *
 * <p>Replaces Quarkus's default {@code VertxOutputStream} +
 * {@code NoopCloseAndFlushOutputStream} path with a single copy from jjq's
 * pooled {@link BytOutput} straight into a pooled direct Netty {@code ByteBuf}
 * via {@link JjqVertxBuffers#endResponse} — eliminating chunked framing setup,
 * intermediate stream wrappers, and heap copies while preserving exact
 * Quarkus JSON-B semantics (including raw {@link String} pass-through,
 * {@link StreamingOutputStream} / SSE, and transparent fallback if a user
 * supplies a non-jjq {@link Jsonb} CDI producer).</p>
 */
@Singleton
@Produces({MediaType.APPLICATION_JSON, "application/x-ndjson", "application/stream+json"})
public class JjqJsonbServerMessageBodyWriter extends ServerMessageBodyWriter.AllWriteableMessageBodyWriter {

    private final Jsonb jsonb;
    private final JjqJsonb jjqJsonb;

    /**
     * Creates the writer bound to the application's CDI {@link Jsonb}.
     *
     * @param jsonb the CDI-managed JSON-B instance
     */
    @Inject
    public JjqJsonbServerMessageBodyWriter(Jsonb jsonb) {
        this.jsonb = jsonb;
        Object unwrapped = ClientProxy.unwrap(jsonb);
        this.jjqJsonb = unwrapped instanceof JjqJsonb j ? j : null;
    }

    @Override
    public void writeTo(Object o, Class<?> type, Type genericType, Annotation[] annotations,
            MediaType mediaType, MultivaluedMap<String, Object> httpHeaders,
            OutputStream entityStream) throws IOException, WebApplicationException {
        JsonMessageBodyWriterUtil.setContentTypeIfNecessary(httpHeaders);
        if ((o instanceof String s) && !(entityStream instanceof StreamingOutputStream)) {
            // Preserve Quarkus JsonbMessageBodyWriter String pass-through.
            entityStream.write(s.getBytes(StandardCharsets.UTF_8));
        } else {
            jsonb.toJson(o, type, entityStream);
        }
    }

    @Override
    public void writeResponse(Object o, Type genericType, ServerRequestContext context)
            throws WebApplicationException, IOException {
        if (jjqJsonb != null) {
            BytOutput out = JqValues.acquireByteBuffer();
            try {
                if (o instanceof String s) {
                    out.writeUTF8(s);
                } else {
                    jjqJsonb.writeToBuffer(o, out);
                }
            } catch (Throwable t) {
                JqValues.discardByteBuffer(out);
                throw t;
            }
            JjqVertxBuffers.endResponse(out, context);
            return;
        }
        OutputStream originalStream = context.getOrCreateOutputStream();
        OutputStream stream = new NoopCloseAndFlushOutputStream(originalStream);
        if (o instanceof String s) {
            stream.write(s.getBytes(StandardCharsets.UTF_8));
        } else {
            jsonb.toJson(o, stream);
        }
        originalStream.close();
    }
}
