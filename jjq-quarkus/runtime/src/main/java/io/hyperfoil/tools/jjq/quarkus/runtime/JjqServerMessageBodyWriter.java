package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.CharsetSupport;
import io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyWriter;
import io.hyperfoil.tools.jjq.jakarta.MediaTypeSupport;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqValues;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.resteasy.reactive.server.core.CurrentRequestManager;
import org.jboss.resteasy.reactive.server.core.ResteasyReactiveRequestContext;
import org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo;
import org.jboss.resteasy.reactive.server.spi.ServerMessageBodyWriter;
import org.jboss.resteasy.reactive.server.spi.ServerRequestContext;
import jakarta.ws.rs.core.SecurityContext;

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
 * copies once directly into a pooled direct Netty {@code ByteBuf} —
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
@Produces({MediaType.APPLICATION_JSON, "text/json",
        "application/x-ndjson", "application/stream+json"})
public class JjqServerMessageBodyWriter implements ServerMessageBodyWriter<Object> {

    /** Fast zero-alloc writeability cache for non-parameterized types. */
    private final ClassValue<Boolean> directWriteable = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return JjqRestReplacement.handlesWriteType(type, type, restReplacement, false);
        }
    };

    /**
     * Contention-free verdict cache for parameterized types (#271): flat
     * identity table per raw class, zero-alloc and zero-volatile-write on
     * the steady-state hit.
     */
    final RestTypeVerdictCache genericWriteable = new RestTypeVerdictCache() {
        @Override
        protected int compute(Class<?> type, Type genericType) {
            return JjqRestReplacement.handlesWriteType(type, genericType, restReplacement, false) ? 1 : 0;
        }
    };

    private final JqMapper mapper;
    private final boolean restReplacement;
    private final boolean secureSerialization;
    private final JjqViewSupport.Cache views;
    private final JjqServerCustomization customizations;
    private final JjqSecurity.Cache security = new JjqSecurity.Cache();
    private final ConcurrentHashMap<SecureMapperKey, JqMapper> secureMappers =
            new ConcurrentHashMap<>();

    private record SecureMapperKey(JqMapper base, Class<?> view) {
    }

    private static final JjqSecureFieldBridge SECURE_BRIDGE = new JjqSecureFieldBridge();

    /**
     * Cached secure projection for one base mapper and view. A custom mapper
     * (context resolver or endpoint function) may have been built without the
     * extension bridge, so add it before filtering to keep role metadata.
     */
    private JqMapper secureMapper(JqMapper base, Class<?> view) {
        if (secureMappers.size() >= 256) {
            // Context resolvers/custom functions may produce new base mappers;
            // keep the cache bounded like Quarkus Jackson's resolver map.
            secureMappers.clear();
        }
        return secureMappers.computeIfAbsent(new SecureMapperKey(base, view), key -> {
            JqMapper bridged = base.hasBridge(JjqSecureFieldBridge.class)
                    ? base : base.toBuilder().bridge(SECURE_BRIDGE).build();
            return bridged.withSecureFieldFilter(JjqSecurity.FILTER).withView(view);
        });
    }

    /**
     * Creates the writer bound to the application's shared mapper and
     * augmentation-resolved replacement mode.
     *
     * @param mapper the CDI-managed {@link JqMapper}
     * @param mode the resolved {@code quarkus.jjq.rest-replacement} mode
     */
    @Inject
    public JjqServerMessageBodyWriter(JqMapper mapper, JjqRestReplacementMode mode,
            JjqSecureSerializationMode secureSerialization,
            JjqViewMode viewMode,
            Instance<JjqCustomizationRegistry> customizations) {
        this(mapper, mode.enabled(), secureSerialization.enabled(),
                viewMode.enabled(), JjqRegistries.list(customizations));
    }

    /**
     * Creates the writer bound to the given mapper in default
     * {@code @JqMapped}-only mode.
     *
     * @param mapper the {@link JqMapper}
     */
    public JjqServerMessageBodyWriter(JqMapper mapper) {
        this(mapper, false);
    }

    JjqServerMessageBodyWriter(JqMapper mapper, boolean restReplacement) {
        this(mapper, restReplacement, false);
    }

    JjqServerMessageBodyWriter(JqMapper mapper, boolean restReplacement,
            boolean secureSerialization) {
        this(mapper, restReplacement, secureSerialization, true, java.util.List.of());
    }

    JjqServerMessageBodyWriter(JqMapper mapper, boolean restReplacement,
            boolean secureSerialization, Iterable<JjqCustomizationRegistry> customizations) {
        this(mapper, restReplacement, secureSerialization, true, customizations);
    }

    JjqServerMessageBodyWriter(JqMapper mapper, boolean restReplacement,
            boolean secureSerialization, boolean viewsEnabled,
            Iterable<JjqCustomizationRegistry> customizations) {
        this.mapper = mapper;
        this.restReplacement = restReplacement;
        this.secureSerialization = secureSerialization;
        this.views = JjqViewSupport.cache(mapper, viewsEnabled);
        this.customizations = new JjqServerCustomization(customizations);
    }

    private boolean cachedWriteable(Class<?> type, Type genericType) {
        // rest-replacement verdicts depend only on the raw type
        // (handlesWriteType short-circuits to !isExcluded(type)), so the
        // parameterized cache never applies (#271).
        if (restReplacement || genericType == null || genericType == type) {
            return directWriteable.get(type);
        }
        return genericWriteable.get(type, genericType) != 0;
    }

    @Override
    public boolean isWriteable(Class<?> type, Type genericType,
            ResteasyReactiveResourceInfo resourceInfo, MediaType mediaType) {
        return cachedWriteable(type, genericType);
    }

    @Override
    public boolean isWriteable(Class<?> type, Type genericType,
            Annotation[] annotations, MediaType mediaType) {
        return cachedWriteable(type, genericType);
    }

    @Override
    public void writeResponse(Object value, Type genericType, ServerRequestContext context)
            throws WebApplicationException, IOException {
        if (value == null) {
            context.serverResponse().end();
            return;
        }
        ResteasyReactiveResourceInfo info = context.getResteasyReactiveResourceInfo();
        boolean secure = secureSerialization && security.enabled(info);
        SecurityContext securityContext = context instanceof ResteasyReactiveRequestContext request
                ? request.getSecurityContext() : null;
        SecurityContext previous = secure ? JjqSecurity.enter(securityContext) : null;
        try {
            MediaType responseMediaType = context.getResponseMediaType();
            JqMapper base = JjqServerContextResolvers.resolve(
                    context, mapper, value.getClass(), responseMediaType);
            base = customizations.serialize(base,
                    genericType != null ? genericType : value.getClass(), info);
            Class<?> view = views.methodView(info);
            JqMapper effective = secure ? secureMapper(base, view) : base.withView(view);
            ByteOutput out = JqValues.acquireByteBuffer();
            try {
                java.nio.charset.Charset charset = CharsetSupport.charset(responseMediaType);
                if (MediaTypeSupport.isLineDelimited(responseMediaType)) {
                    // One compact line per Multi item; pretty-print must not frame-break.
                    out.writeBytes(CharsetSupport.isUtf8(charset)
                            ? effective.toCompactJsonBytes(value)
                            : effective.toCompactJsonDocument(value).getBytes(charset));
                } else if (!CharsetSupport.isUtf8(charset)) {
                    out.writeBytes(effective.toJson(value).getBytes(charset));
                } else {
                    JjqRestReplacement.serializeBody(effective, value, value.getClass(), out, restReplacement);
                }
            } catch (Throwable t) {
                JqValues.discardByteBuffer(out);
                throw t;
            }
            JjqVertxBuffers.endResponse(out, context);
        } finally {
            if (secure) JjqSecurity.exit(previous);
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
        ResteasyReactiveRequestContext request = CurrentRequestManager.get();
        ResteasyReactiveResourceInfo info = request != null
                ? request.getResteasyReactiveResourceInfo() : null;
        boolean secure = secureSerialization
                && (info != null ? security.enabled(info)
                        : JjqSecurity.enabled(annotations));
        SecurityContext previous = secure
                ? JjqSecurity.enter(request != null ? request.getSecurityContext() : null)
                : null;
        try {
            JqMapper base = JjqServerContextResolvers.resolve(
                    request, mapper, value.getClass(), mediaType);
            if (info != null) {
                base = customizations.serialize(base,
                        genericType != null ? genericType : value.getClass(), info);
            }
            Class<?> view = JjqViewSupport.viewFrom(annotations, base);
            JqMapper effective = secure ? secureMapper(base, view) : base.withView(view);
            java.nio.charset.Charset charset = CharsetSupport.charset(mediaType);
            if (MediaTypeSupport.isLineDelimited(mediaType)) {
                entityStream.write(CharsetSupport.isUtf8(charset)
                        ? effective.toCompactJsonBytes(value)
                        : effective.toCompactJsonDocument(value).getBytes(charset));
                return;
            }
            if (!CharsetSupport.isUtf8(charset)) {
                entityStream.write(effective.toJson(value).getBytes(charset));
                return;
            }
            ByteOutput out = JqValues.acquireByteBuffer();
            try {
                JjqRestReplacement.serializeBody(effective, value, type, out, restReplacement);
            } catch (Throwable t) {
                JqValues.discardByteBuffer(out);
                throw t;
            }
            JqValues.writeByteBuffer(out, entityStream);
        } finally {
            if (secure) JjqSecurity.exit(previous);
        }
    }
}
