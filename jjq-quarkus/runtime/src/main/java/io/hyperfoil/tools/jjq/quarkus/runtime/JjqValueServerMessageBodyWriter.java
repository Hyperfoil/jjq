package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.value.BytOutput;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import jakarta.inject.Singleton;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo;
import org.jboss.resteasy.reactive.server.spi.ServerMessageBodyWriter;
import org.jboss.resteasy.reactive.server.spi.ServerRequestContext;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;

/**
 * Quarkus REST {@link ServerMessageBodyWriter} for raw {@link JqValue}
 * responses: serializes into jjq's thread-local {@link BytOutput} and
 * finishes directly on Vert.x with a single copy into a pooled direct
 * Netty {@code ByteBuf} and automatic {@code content-length} (no
 * {@code VertxOutputStream}, no chunked transfer framing).
 */
@Singleton
@Produces(MediaType.APPLICATION_JSON)
public class JjqValueServerMessageBodyWriter implements ServerMessageBodyWriter<JqValue> {

    /** Creates a new JjqValueServerMessageBodyWriter. */
    public JjqValueServerMessageBodyWriter() {}

    @Override
    public boolean isWriteable(Class<?> type, Type genericType,
            ResteasyReactiveResourceInfo resourceInfo, MediaType mediaType) {
        return JqValue.class.isAssignableFrom(type);
    }

    @Override
    public boolean isWriteable(Class<?> type, Type genericType,
            Annotation[] annotations, MediaType mediaType) {
        return JqValue.class.isAssignableFrom(type);
    }

    @Override
    public void writeResponse(JqValue value, Type genericType, ServerRequestContext context)
            throws WebApplicationException, IOException {
        if (value == null) {
            context.serverResponse().end();
            return;
        }
        // Pre-sized acquisition (#272): pooled + reserved when the estimate
        // fits retention, exact-size unpooled when it exceeds the cap (a
        // pooled buffer would grow past retention, be discarded on release,
        // and re-pay the full doubling chain on every large response).
        BytOutput out = JqValues.acquireByteBufferFor(value.estimatedSizeInBytes());
        try {
            value.appendToBytes(out);
        } catch (Throwable t) {
            JqValues.discardByteBuffer(out);
            throw t;
        }
        JjqVertxBuffers.endResponse(out, context);
    }

    @Override
    public void writeTo(JqValue value, Class<?> type, Type genericType,
            Annotation[] annotations, MediaType mediaType,
            MultivaluedMap<String, Object> httpHeaders, OutputStream entityStream)
            throws IOException, WebApplicationException {
        if (value == null) {
            return;
        }
        JqValues.serializeTo(value, entityStream);
    }
}
