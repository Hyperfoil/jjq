package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.CharsetSupport;
import io.hyperfoil.tools.jjq.jakarta.MediaTypeSupport;
import io.hyperfoil.tools.jjq.jsonb.JjqJsonb;
import io.hyperfoil.tools.jjq.value.ByteOutput;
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
import java.nio.charset.Charset;

/**
 * Quarkus REST {@link ServerMessageBodyWriter} for {@code quarkus-rest-jsonb}
 * backed by {@link JjqJsonb}.
 *
 * <p>Replaces Quarkus's default {@code VertxOutputStream} +
 * {@code NoopCloseAndFlushOutputStream} path with a single copy from jjq's
 * pooled {@link ByteOutput} straight into a pooled direct Netty {@code ByteBuf}
 * via {@link JjqVertxBuffers#endResponse} — eliminating chunked framing setup,
 * intermediate stream wrappers, and heap copies while preserving exact
 * Quarkus JSON-B semantics (including raw {@link String} pass-through,
 * {@link StreamingOutputStream} / SSE, generic declared types, negotiated
 * response charset, compact NDJSON framing, and transparent fallback if a user
 * supplies a non-jjq {@link Jsonb} CDI producer).</p>
 */
@Singleton
@Produces({MediaType.APPLICATION_JSON, "text/json",
        "application/x-ndjson", "application/stream+json"})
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
        Charset charset = CharsetSupport.charset(mediaType);
        if ((o instanceof String s) && !(entityStream instanceof StreamingOutputStream)) {
            // Preserve Quarkus JsonbMessageBodyWriter String pass-through.
            entityStream.write(s.getBytes(charset));
            return;
        }
        Type effectiveType = genericType != null ? genericType : type;
        if (jjqJsonb != null) {
            boolean compact = MediaTypeSupport.isLineDelimited(mediaType);
            ByteOutput out = JqValues.acquireByteBuffer();
            try {
                jjqJsonb.writeToBuffer(o, effectiveType, out, charset, compact);
            } catch (Throwable t) {
                JqValues.discardByteBuffer(out);
                throw t;
            }
            JqValues.writeByteBuffer(out, entityStream);
            return;
        }
        if (effectiveType != null) {
            jsonb.toJson(o, effectiveType, entityStream);
        } else {
            jsonb.toJson(o, entityStream);
        }
    }

    @Override
    public void writeResponse(Object o, Type genericType, ServerRequestContext context)
            throws WebApplicationException, IOException {
        MediaType responseMediaType = context.getResponseMediaType();
        Charset charset = CharsetSupport.charset(responseMediaType);
        if (jjqJsonb != null) {
            boolean compact = MediaTypeSupport.isLineDelimited(responseMediaType);
            ByteOutput out = JqValues.acquireByteBuffer();
            try {
                if (o instanceof String s) {
                    if (CharsetSupport.isUtf8(charset)) {
                        out.writeUTF8(s);
                    } else {
                        out.writeBytes(s.getBytes(charset));
                    }
                } else {
                    jjqJsonb.writeToBuffer(o, genericType, out, charset, compact);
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
            stream.write(s.getBytes(charset));
        } else if (genericType != null) {
            jsonb.toJson(o, genericType, stream);
        } else {
            jsonb.toJson(o, stream);
        }
        originalStream.close();
    }
}
