package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyWriter;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.BytOutput;
import io.hyperfoil.tools.jjq.value.JqValues;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo;
import org.jboss.resteasy.reactive.server.spi.ServerMessageBodyWriter;
import org.jboss.resteasy.reactive.server.spi.ServerHttpResponse;
import org.jboss.resteasy.reactive.server.spi.ServerRequestContext;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Quarkus REST {@link ServerMessageBodyWriter} for {@code @JqMapped}
 * response bodies (issue #222).
 *
 * <p>The portable {@link JqMappedMessageBodyWriter} can only stream
 * through the response {@link OutputStream}, so a body that is already
 * fully serialized in jjq's buffer still pays the VertxOutputStream
 * route: chunked-framing setup, a header-map content-length lookup,
 * AppendBuffer direct-buffer allocation, and the blocking write dance.
 * This writer serializes into the same thread-local buffer through the
 * same shared dispatch, then finishes the response with one exact-length
 * {@code end(byte[])} and a Content-Length header — no chunked framing,
 * no intermediate buffer, one copy into the socket's direct buffer.</p>
 *
 * <p>{@link #writeTo} stays implemented through the same buffer path, so
 * writer-interceptor paths (gzip and friends) that require the stream
 * route behave exactly as before. {@link #isWriteable} caches the verdict
 * per (runtime type, declared generic type): both are stable per resource
 * method, and the annotation walk plus generic-type descent ran per
 * request before.</p>
 *
 * <p>This class — not the portable writer — is the registered Quarkus
 * serialiser: the portable writer stays a plain class here (not a CDI
 * bean), because its {@code @Provider} annotation would make Quarkus bean
 * scanning register it as a second, competing writer.</p>
 */
@ApplicationScoped
@Produces(MediaType.APPLICATION_JSON)
public class JjqServerMessageBodyWriter implements ServerMessageBodyWriter<Object> {

    /** Vert.x recognizes the header set verbatim; no Vert.x import needed. */
    private static final CharSequence CONTENT_LENGTH = "Content-Length";

    private final JqMapper mapper;

    /** Writeability verdicts keyed by the per-endpoint-stable type pair. */
    private final ConcurrentHashMap<WriteableKey, Boolean> writeableCache = new ConcurrentHashMap<>();

    /**
     * Creates the writer bound to the application's shared mapper.
     *
     * @param mapper the CDI-managed {@link JqMapper}
     */
    @Inject
    public JjqServerMessageBodyWriter(JqMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public boolean isWriteable(Class<?> type, Type genericType,
            ResteasyReactiveResourceInfo resourceInfo, MediaType mediaType) {
        return writeableCache.computeIfAbsent(new WriteableKey(type, genericType),
                key -> JqMappedMessageBodyWriter.handlesType(key.type(), key.genericType()));
    }

    @Override
    public boolean isWriteable(Class<?> type, Type genericType,
            Annotation[] annotations, MediaType mediaType) {
        return JqMappedMessageBodyWriter.handlesType(type, genericType);
    }

    @Override
    public void writeResponse(Object value, Type genericType, ServerRequestContext context)
            throws WebApplicationException, IOException {
        if (value == null) {
            context.serverResponse().end();
            return;
        }
        BytOutput out = JqValues.acquireByteBuffer();
        byte[] body;
        try {
            JqMappedMessageBodyWriter.serializeBody(mapper, value, value.getClass(), out);
            // Exact-size copy. end(byte[]) consumes the array synchronously
            // (it copies into a pooled direct buffer before returning), but
            // a later response on this thread reuses the retained buffer,
            // so the thread-local array itself must never be handed out.
            body = out.toByteArray();
        } catch (Throwable t) {
            JqValues.discardByteBuffer(out);
            throw t;
        }
        ServerHttpResponse response = context.serverResponse();
        response.setResponseHeader(CONTENT_LENGTH, Integer.toString(body.length));
        response.end(body);
        // Retention check only (no write): replaces the thread-local buffer
        // when a single response grew it past the 1MB cap.
        JqValues.discardByteBuffer(out);
    }

    @Override
    public void writeTo(Object value, Class<?> type, Type genericType,
            Annotation[] annotations, MediaType mediaType,
            MultivaluedMap<String, Object> httpHeaders, OutputStream entityStream)
            throws IOException, WebApplicationException {
        // Writer-interceptor path (gzip and friends): stream through the
        // same buffer and dispatch as the portable writer did.
        if (value == null) {
            return;
        }
        BytOutput out = JqValues.acquireByteBuffer();
        try {
            JqMappedMessageBodyWriter.serializeBody(mapper, value, type, out);
            JqValues.writeByteBuffer(out, entityStream);
        } catch (Throwable t) {
            JqValues.discardByteBuffer(out);
            throw t;
        }
    }

    /** Cache key: the runtime class and declared generic type of one endpoint's responses. */
    private record WriteableKey(Class<?> type, Type genericType) {}
}
