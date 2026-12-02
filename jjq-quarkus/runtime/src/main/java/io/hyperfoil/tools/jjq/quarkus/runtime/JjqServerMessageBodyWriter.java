package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyWriter;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.BytOutput;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.netty.buffer.ByteBuf;
import io.quarkus.vertx.utils.NoBoundChecksBuffer;
import io.vertx.core.impl.buffer.VertxByteBufAllocator;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo;
import org.jboss.resteasy.reactive.server.spi.ServerHttpResponse;
import org.jboss.resteasy.reactive.server.spi.ServerMessageBodyWriter;
import org.jboss.resteasy.reactive.server.spi.ServerRequestContext;
import org.jboss.resteasy.reactive.server.vertx.VertxResteasyReactiveRequestContext;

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
 * On Vert.x, this writer serializes into jjq's thread-local buffer and
 * copies once directly into a pooled direct Netty {@link ByteBuf} —
 * zero intermediate heap {@code byte[]} copy, no chunked framing, and
 * Vert.x sets {@code Content-Length} automatically from the buffer
 * length using its pre-hashed header constant.</p>
 *
 * <p>{@link #writeTo} keeps the buffer-to-stream path for
 * writer-interceptor routes (gzip and friends). {@link #isWriteable}
 * uses zero-allocation {@link ClassValue} caches per runtime class and
 * declared generic type, and {@code @Singleton} avoids a CDI client
 * proxy on every request.</p>
 *
 * <p>This class — not the portable writer — is the registered Quarkus
 * serialiser: the portable writer stays a plain class here (not a CDI
 * bean), because its {@code @Provider} annotation would make Quarkus bean
 * scanning register it as a second, competing writer.</p>
 */
@Singleton
@Produces(MediaType.APPLICATION_JSON)
public class JjqServerMessageBodyWriter implements ServerMessageBodyWriter<Object> {

    /** Fallback header name for non-Vert.x ServerHttpResponse implementations. */
    private static final CharSequence CONTENT_LENGTH = "Content-Length";

    /** Fast zero-alloc writeability cache for non-parameterized types. */
    private static final ClassValue<Boolean> DIRECT_WRITEABLE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return JqMappedMessageBodyWriter.handlesType(type, type);
        }
    };

    /** Zero-alloc-on-hit writeability cache for parameterized / array generic types. */
    private static final ClassValue<ConcurrentHashMap<Type, Boolean>> GENERIC_WRITEABLE = new ClassValue<>() {
        @Override
        protected ConcurrentHashMap<Type, Boolean> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>(4);
        }
    };

    private final JqMapper mapper;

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
        if (genericType == null || genericType == type) {
            return DIRECT_WRITEABLE.get(type);
        }
        ConcurrentHashMap<Type, Boolean> byGeneric = GENERIC_WRITEABLE.get(type);
        Boolean cached = byGeneric.get(genericType);
        if (cached != null) {
            return cached;
        }
        boolean handles = JqMappedMessageBodyWriter.handlesType(type, genericType);
        byGeneric.putIfAbsent(genericType, handles);
        return handles;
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
        try {
            JqMappedMessageBodyWriter.serializeBody(mapper, value, value.getClass(), out);
            ServerHttpResponse response = context.serverResponse();
            if (response instanceof VertxResteasyReactiveRequestContext vertxCtx) {
                int len = out.size();
                ByteBuf direct = VertxByteBufAllocator.POOLED_ALLOCATOR.directBuffer(len);
                try {
                    direct.writeBytes(out.rawBytes(), 0, len);
                } catch (Throwable t) {
                    direct.release();
                    throw t;
                }
                // Vert.x Http1ServerResponse.prepareHeaders(long) sets
                // Content-Length from buffer.length() using pre-hashed
                // HttpHeaders.CONTENT_LENGTH (and respects HEAD/existing headers).
                vertxCtx.end(new NoBoundChecksBuffer(direct));
                JqValues.discardByteBuffer(out);
            } else {
                // Non-Vert.x fallback: always copy so the retained thread-local
                // buffer is never aliased across requests.
                byte[] body = JqValues.releaseByteBuffer(out);
                response.setResponseHeader(CONTENT_LENGTH, Integer.toString(body.length));
                response.end(body);
            }
        } catch (Throwable t) {
            JqValues.discardByteBuffer(out);
            throw t;
        }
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
}
