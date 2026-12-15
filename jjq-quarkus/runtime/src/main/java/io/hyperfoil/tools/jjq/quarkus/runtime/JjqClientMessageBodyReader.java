package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.CharsetSupport;
import io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyReader;
import io.hyperfoil.tools.jjq.jakarta.ViewSupport;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapperException;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.resteasy.reactive.client.impl.RestClientRequestContext;
import org.jboss.resteasy.reactive.client.spi.ClientMessageBodyReader;

import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.util.List;

/**
 * Quarkus REST Client {@link ClientMessageBodyReader} for {@code @JqMapped}
 * response bodies (issue #266).
 *
 * <p>Registered explicitly by the extension with {@code RuntimeType.CLIENT}
 * (deliberately without {@code @Provider} so server-side provider scanning
 * cannot pick it up as a competing reader) and without depending on server
 * SPI types so client-only applications stay free of {@code quarkus-rest}.
 * Client-side parse and binding failures surface as
 * {@link ProcessingException} rather than server-side HTTP 400 errors.</p>
 */
@Consumes({MediaType.APPLICATION_JSON, "text/json",
        "application/x-ndjson", "application/stream+json"})
public class JjqClientMessageBodyReader implements ClientMessageBodyReader<Object> {

    private final ClassValue<Integer> directMode = new ClassValue<>() {
        @Override
        protected Integer computeValue(Class<?> type) {
            return JjqRestReplacement.dispatchMode(type, type, restReplacement);
        }
    };

    /**
     * Contention-free dispatch-mode cache for parameterized types (#271):
     * flat identity table per raw class, zero-alloc and zero-volatile-write
     * on the steady-state hit.
     */
    final RestTypeVerdictCache genericMode = new RestTypeVerdictCache() {
        @Override
        protected int compute(Class<?> type, Type genericType) {
            return JjqRestReplacement.dispatchMode(type, genericType, restReplacement);
        }
    };

    private final JqMapper mapper;
    private final boolean restReplacement;
    private final JjqClientMappers clientMappers;
    private final JjqCustomization customizations;

    /**
     * Creates the client reader bound to the application's shared mapper and
     * augmentation-resolved replacement mode.
     *
     * @param mapper the CDI-managed {@link JqMapper}
     * @param mode the resolved {@code quarkus.jjq.rest-replacement} mode
     */
    @Inject
    public JjqClientMessageBodyReader(JqMapper mapper, JjqRestReplacementMode mode,
            Instance<JjqClientMapperRegistry> clientMappers,
            Instance<JjqCustomizationRegistry> customizations) {
        this(mapper, mode.enabled(), JjqRegistries.list(clientMappers),
                JjqRegistries.list(customizations));
    }

    /**
     * Creates the client reader bound to the given mapper in default
     * {@code @JqMapped}-only mode.
     *
     * @param mapper the {@link JqMapper}
     */
    public JjqClientMessageBodyReader(JqMapper mapper) {
        this(mapper, false, List.of(), List.of());
    }

    JjqClientMessageBodyReader(JqMapper mapper, boolean restReplacement) {
        this(mapper, restReplacement, List.of(), List.of());
    }

    JjqClientMessageBodyReader(JqMapper mapper, boolean restReplacement,
            Iterable<JjqClientMapperRegistry> clientMappers,
            Iterable<JjqCustomizationRegistry> customizations) {
        this.mapper = mapper;
        this.restReplacement = restReplacement;
        this.clientMappers = new JjqClientMappers(mapper, clientMappers);
        this.customizations = new JjqCustomization(customizations);
    }

    private int cachedMode(Class<?> type, Type genericType) {
        if (genericType == null || genericType == type) {
            return directMode.get(type);
        }
        return genericMode.get(type, genericType);
    }

    @Override
    public boolean isReadable(Class<?> type, Type genericType,
            Annotation[] annotations, MediaType mediaType) {
        return cachedMode(type, genericType) != JqMappedMessageBodyReader.MODE_NONE;
    }

    @Override
    public Object readFrom(Class<Object> type, Type genericType,
            Annotation[] annotations, MediaType mediaType,
            MultivaluedMap<String, String> httpHeaders, InputStream entityStream)
            throws IOException, WebApplicationException {
        return readFrom(type, genericType, annotations, mediaType, httpHeaders,
                entityStream, null);
    }

    @Override
    public Object readFrom(Class<Object> type, Type genericType,
            Annotation[] annotations, MediaType mediaType,
            MultivaluedMap<String, String> httpHeaders, InputStream entityStream,
            RestClientRequestContext context)
            throws IOException, WebApplicationException {
        byte[] bytes = JqMappedMessageBodyReader.readAllBytes(entityStream);
        try {
            java.nio.charset.Charset charset = CharsetSupport.charset(mediaType);
            if (!CharsetSupport.isUtf8(charset)) {
                bytes = CharsetSupport.toUtf8(bytes, charset);
            }
        } catch (IllegalArgumentException e) {
            throw new ProcessingException("Invalid JSON response body", e);
        }
        int mode = cachedMode(type, genericType);
        Type effectiveType = genericType != null ? genericType : type;
        JqMapper base = clientMappers.resolve(context, type, mediaType);
        base = customizations.deserialize(base, effectiveType,
                context != null ? context.getInvokedMethod() : null);
        JqMapper effectiveMapper = base.withView(ViewSupport.viewFrom(annotations, base));
        try {
            Object result;
            if (bytes.length == 0) {
                result = JqMappedMessageBodyReader.emptyBody(type);
            } else if (mode == JqMappedMessageBodyReader.MODE_DIRECT) {
                result = effectiveMapper.fromJsonStrict(bytes, type);
            } else if (mode == JqMappedMessageBodyReader.MODE_COLLECTION) {
                result = effectiveMapper.fromJsonStrict(bytes, effectiveType);
            } else {
                JqValue value = JqValues.parseStrict(bytes,
                        effectiveMapper.strictParseOptions());
                if (value instanceof JqNull) {
                    result = JqMappedMessageBodyReader.nullBody(type);
                } else {
                    // Document-level bind honors UNWRAP_ROOT_VALUE (review
                    // finding 3), matching the server/portable readers.
                    result = effectiveMapper.fromJqValueDocument(value, effectiveType);
                }
            }
            if (result == null && type.isPrimitive()) {
                throw new IllegalArgumentException("JSON body cannot bind to primitive "
                        + type.getName() + "; use the boxed type or Optional");
            }
            return result;
        } catch (IllegalArgumentException e) {
            throw new ProcessingException("Invalid JSON response body", e);
        } catch (JqMapperException e) {
            throw new ProcessingException("Cannot bind JSON response body", e);
        }
    }
}
