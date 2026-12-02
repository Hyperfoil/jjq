package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyReader;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo;
import org.jboss.resteasy.reactive.server.spi.ServerMessageBodyReader;
import org.jboss.resteasy.reactive.server.spi.ServerRequestContext;

import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Quarkus REST {@link ServerMessageBodyReader} for {@code @JqMapped}
 * request bodies.
 *
 * <p>Avoids generic JAX-RS {@code MessageBodyReader} overhead in Quarkus
 * REST: skips per-request {@code getAllAnnotations()} and
 * {@code getRequestHeaders()} adapter construction, caches both readability
 * and dispatch mode ({@code DIRECT} vs {@code COLLECTION}) in zero-alloc
 * {@link ClassValue} maps so {@code readFrom} performs zero annotation
 * checks, and reads directly from Vert.x's buffered {@code RequestBody}
 * when present instead of double-copying through
 * {@code ByteArrayInputStream}.</p>
 *
 * <p>{@link #readFrom(Class, Type, Annotation[], MediaType, MultivaluedMap, InputStream)}
 * stays implemented for reader-interceptor paths (gzip and friends).
 * The portable {@link JqMappedMessageBodyReader} is deliberately not a CDI
 * bean in Quarkus apps so {@code @Provider} scanning cannot register a
 * competing reader.</p>
 */
@Singleton
@Consumes(MediaType.APPLICATION_JSON)
public class JjqServerMessageBodyReader implements ServerMessageBodyReader<Object> {

    /** Zero-alloc dispatch-mode cache for non-parameterized types. */
    private static final ClassValue<Integer> DIRECT_MODE = new ClassValue<>() {
        @Override
        protected Integer computeValue(Class<?> type) {
            return JqMappedMessageBodyReader.dispatchMode(type, type);
        }
    };

    /** Zero-alloc-on-hit dispatch-mode cache for parameterized / array types. */
    private static final ClassValue<ConcurrentHashMap<Type, Integer>> GENERIC_MODE = new ClassValue<>() {
        @Override
        protected ConcurrentHashMap<Type, Integer> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>(4);
        }
    };

    private final JqMapper mapper;

    /** 1-slot identity fast path avoiding ParameterizedTypeImpl.hashCode + CHM.get per request. */
    private record LastMode(Class<?> type, Type genericType, int mode) {}
    private volatile LastMode lastMode;

    /**
     * Creates the reader bound to the application's shared mapper.
     *
     * @param mapper the CDI-managed {@link JqMapper}
     */
    @Inject
    public JjqServerMessageBodyReader(JqMapper mapper) {
        this.mapper = mapper;
    }

    private int cachedMode(Class<?> type, Type genericType) {
        if (genericType == null || genericType == type) {
            return DIRECT_MODE.get(type);
        }
        LastMode hit = lastMode;
        if (hit != null && hit.type() == type && hit.genericType() == genericType) {
            return hit.mode();
        }
        ConcurrentHashMap<Type, Integer> byGeneric = GENERIC_MODE.get(type);
        Integer cached = byGeneric.get(genericType);
        int mode;
        if (cached != null) {
            mode = cached;
        } else {
            mode = JqMappedMessageBodyReader.dispatchMode(type, genericType);
            byGeneric.putIfAbsent(genericType, mode);
        }
        lastMode = new LastMode(type, genericType, mode);
        return mode;
    }

    @Override
    public boolean isReadable(Class<?> type, Type genericType,
            ResteasyReactiveResourceInfo resourceInfo, MediaType mediaType) {
        return cachedMode(type, genericType) != JqMappedMessageBodyReader.MODE_NONE;
    }

    @Override
    public boolean isReadable(Class<?> type, Type genericType,
            Annotation[] annotations, MediaType mediaType) {
        return cachedMode(type, genericType) != JqMappedMessageBodyReader.MODE_NONE;
    }

    @Override
    public Object readFrom(Class<Object> type, Type genericType,
            MediaType mediaType, ServerRequestContext context)
            throws WebApplicationException, IOException {
        byte[] bytes = JjqVertxBuffers.readBodyBytes(context);
        return JqMappedMessageBodyReader.decodeBytes(
                mapper, type, genericType, cachedMode(type, genericType), bytes);
    }

    @Override
    public Object readFrom(Class<Object> type, Type genericType,
            Annotation[] annotations, MediaType mediaType,
            MultivaluedMap<String, String> httpHeaders, InputStream entityStream)
            throws IOException, WebApplicationException {
        byte[] bytes = JqMappedMessageBodyReader.readAllBytes(entityStream);
        return JqMappedMessageBodyReader.decodeBytes(
                mapper, type, genericType, cachedMode(type, genericType), bytes);
    }
}
