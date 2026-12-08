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
    private final ClassValue<Integer> directMode = new ClassValue<>() {
        @Override
        protected Integer computeValue(Class<?> type) {
            return JjqRestReplacement.dispatchMode(type, type, restReplacement);
        }
    };

    /** Zero-alloc-on-hit dispatch-mode cache for parameterized / array types. */
    private final ClassValue<ConcurrentHashMap<Type, Integer>> genericMode = new ClassValue<>() {
        @Override
        protected ConcurrentHashMap<Type, Integer> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>(4);
        }
    };

    private final JqMapper mapper;
    private final boolean restReplacement;

    /** 1-slot identity fast path avoiding ParameterizedTypeImpl.hashCode + CHM.get per request. */
    private record LastMode(Class<?> type, Type genericType, int mode) {}
    private volatile LastMode lastMode;

    /**
     * Creates the reader bound to the application's shared mapper and config.
     *
     * @param mapper the CDI-managed {@link JqMapper}
     * @param config the extension build-time configuration
     */
    @Inject
    public JjqServerMessageBodyReader(JqMapper mapper, JjqBuildTimeConfig config) {
        this(mapper, config.restReplacement());
    }

    /**
     * Creates the reader bound to the given mapper in default
     * {@code @JqMapped}-only mode.
     *
     * @param mapper the {@link JqMapper}
     */
    public JjqServerMessageBodyReader(JqMapper mapper) {
        this(mapper, false);
    }

    JjqServerMessageBodyReader(JqMapper mapper, boolean restReplacement) {
        this.mapper = mapper;
        this.restReplacement = restReplacement;
    }

    private int cachedMode(Class<?> type, Type genericType) {
        if (genericType == null || genericType == type) {
            return directMode.get(type);
        }
        LastMode hit = lastMode;
        if (hit != null && hit.type() == type && hit.genericType() == genericType) {
            return hit.mode();
        }
        ConcurrentHashMap<Type, Integer> byGeneric = genericMode.get(type);
        Integer cached = byGeneric.get(genericType);
        int mode;
        if (cached != null) {
            mode = cached;
        } else {
            mode = JjqRestReplacement.dispatchMode(type, genericType, restReplacement);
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
        // Zero-copy slice from heap-buffered Vert.x bodies (issue #270):
        // generated readers decode borrowed arrays without retention; the
        // slice overloads copy internally on every retaining route.
        JjqVertxBuffers.BodySlice slice = JjqVertxBuffers.readBodySlice(context);
        Type effectiveType = genericType != null ? genericType : type;
        if (slice.borrowed()) {
            return JqMappedMessageBodyReader.decodeBytes(
                    mapper, type, effectiveType, cachedMode(type, genericType),
                    slice.data(), slice.offset(), slice.length());
        }
        // Already an owned copy (direct/composite buffer or InputStream):
        // the whole-array decode avoids a second copy on retaining routes.
        return JqMappedMessageBodyReader.decodeBytes(
                mapper, type, effectiveType, cachedMode(type, genericType), slice.data());
    }

    @Override
    public Object readFrom(Class<Object> type, Type genericType,
            Annotation[] annotations, MediaType mediaType,
            MultivaluedMap<String, String> httpHeaders, InputStream entityStream)
            throws IOException, WebApplicationException {
        byte[] bytes = JqMappedMessageBodyReader.readAllBytes(entityStream);
        Type effectiveType = genericType != null ? genericType : type;
        return JqMappedMessageBodyReader.decodeBytes(
                mapper, type, effectiveType, cachedMode(type, genericType), bytes);
    }
}
