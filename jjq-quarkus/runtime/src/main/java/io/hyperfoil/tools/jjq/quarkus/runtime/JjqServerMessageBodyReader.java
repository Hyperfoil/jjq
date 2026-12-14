package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.CharsetSupport;
import io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyReader;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.resteasy.reactive.server.core.CurrentRequestManager;
import org.jboss.resteasy.reactive.server.core.ResteasyReactiveRequestContext;
import org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo;
import org.jboss.resteasy.reactive.server.spi.ServerMessageBodyReader;
import org.jboss.resteasy.reactive.server.spi.ServerRequestContext;

import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;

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
@Consumes({MediaType.APPLICATION_JSON, "text/json",
        "application/x-ndjson", "application/stream+json"})
public class JjqServerMessageBodyReader implements ServerMessageBodyReader<Object> {

    /** Zero-alloc dispatch-mode cache for non-parameterized types. */
    private final ClassValue<Integer> directMode = new ClassValue<>() {
        @Override
        protected Integer computeValue(Class<?> type) {
            return JjqRestReplacement.dispatchMode(type, type, restReplacement);
        }
    };

    /**
     * Contention-free dispatch-mode cache for parameterized types (#271):
     * flat identity table per raw class, zero-alloc and zero-volatile-write
     * on the steady-state hit — consulted by both {@code isReadable} and
     * {@code readFrom} per request.
     */
    final RestTypeVerdictCache genericMode = new RestTypeVerdictCache() {
        @Override
        protected int compute(Class<?> type, Type genericType) {
            return JjqRestReplacement.dispatchMode(type, genericType, restReplacement);
        }
    };

    private final JqMapper mapper;
    private final boolean restReplacement;
    private final JjqViewSupport.Cache views;
    private final JjqServerCustomization customizations;

    /**
     * Creates the reader bound to the application's shared mapper and
     * augmentation-resolved replacement mode.
     *
     * @param mapper the CDI-managed {@link JqMapper}
     * @param mode the resolved {@code quarkus.jjq.rest-replacement} mode
     */
    @Inject
    public JjqServerMessageBodyReader(JqMapper mapper, JjqRestReplacementMode mode,
            JjqViewMode viewMode,
            Instance<JjqCustomizationRegistry> customizations) {
        this(mapper, mode.enabled(), viewMode.enabled(), JjqRegistries.list(customizations));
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
        this(mapper, restReplacement, true, java.util.List.of());
    }

    JjqServerMessageBodyReader(JqMapper mapper, boolean restReplacement,
            Iterable<JjqCustomizationRegistry> customizations) {
        this(mapper, restReplacement, true, customizations);
    }

    JjqServerMessageBodyReader(JqMapper mapper, boolean restReplacement,
            boolean viewsEnabled, Iterable<JjqCustomizationRegistry> customizations) {
        this.mapper = mapper;
        this.restReplacement = restReplacement;
        this.views = JjqViewSupport.cache(mapper, viewsEnabled);
        this.customizations = new JjqServerCustomization(customizations);
    }

    int cachedMode(Class<?> type, Type genericType) {
        if (genericType == null || genericType == type) {
            return directMode.get(type);
        }
        return genericMode.get(type, genericType);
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
        ResteasyReactiveResourceInfo info = context.getResteasyReactiveResourceInfo();
        MediaType requestMediaType = context.getRequestHeaders().getMediaType();
        JqMapper base = JjqServerContextResolvers.resolve(
                context, mapper, type, requestMediaType);
        base = customizations.deserialize(base, effectiveType, info);
        JqMapper effectiveMapper = base.withView(views.parameterView(info, type));
        java.nio.charset.Charset charset;
        try {
            charset = CharsetSupport.charset(requestMediaType);
        } catch (IllegalArgumentException e) {
            throw io.hyperfoil.tools.jjq.jakarta.JqBadRequestException
                    .of("Invalid JSON request body", e);
        }
        if (!CharsetSupport.isUtf8(charset)) {
            // Non-UTF-8 request charset: transcode once, then take the
            // normal whole-array path (issue #296).
            byte[] utf8;
            try {
                utf8 = CharsetSupport.toUtf8(slice.data(), slice.offset(),
                        slice.length(), charset);
            } catch (IllegalArgumentException e) {
                throw io.hyperfoil.tools.jjq.jakarta.JqBadRequestException
                        .of("Invalid JSON request body", e);
            }
            return JqMappedMessageBodyReader.decodeBytes(
                    effectiveMapper, type, effectiveType, cachedMode(type, genericType), utf8);
        }
        if (slice.borrowed()) {
            return JqMappedMessageBodyReader.decodeBytes(
                    effectiveMapper, type, effectiveType, cachedMode(type, genericType),
                    slice.data(), slice.offset(), slice.length());
        }
        // Already an owned copy (direct/composite buffer or InputStream):
        // the whole-array decode avoids a second copy on retaining routes.
        return JqMappedMessageBodyReader.decodeBytes(
                effectiveMapper, type, effectiveType, cachedMode(type, genericType), slice.data());
    }

    @Override
    public Object readFrom(Class<Object> type, Type genericType,
            Annotation[] annotations, MediaType mediaType,
            MultivaluedMap<String, String> httpHeaders, InputStream entityStream)
            throws IOException, WebApplicationException {
        byte[] bytes = JqMappedMessageBodyReader.readAllBytes(entityStream);
        try {
            java.nio.charset.Charset charset = CharsetSupport.charset(mediaType);
            if (!CharsetSupport.isUtf8(charset)) {
                bytes = CharsetSupport.toUtf8(bytes, charset);
            }
        } catch (IllegalArgumentException e) {
            throw io.hyperfoil.tools.jjq.jakarta.JqBadRequestException
                    .of("Invalid JSON request body", e);
        }
        Type effectiveType = genericType != null ? genericType : type;
        ResteasyReactiveRequestContext request = CurrentRequestManager.get();
        ResteasyReactiveResourceInfo info = request != null
                ? request.getResteasyReactiveResourceInfo() : null;
        JqMapper base = JjqServerContextResolvers.resolve(
                request, mapper, type, mediaType);
        base = customizations.deserialize(base, effectiveType, info);
        JqMapper effectiveMapper = base.withView(JjqViewSupport.viewFrom(annotations, base));
        return JqMappedMessageBodyReader.decodeBytes(
                effectiveMapper, type, effectiveType, cachedMode(type, genericType), bytes);
    }
}
