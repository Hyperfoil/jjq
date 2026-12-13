package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.CharsetSupport;
import io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyReader;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapperException;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.MessageBodyReader;

import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;

/**
 * Quarkus REST Client {@link MessageBodyReader} for {@code @JqMapped}
 * response bodies (issue #266).
 *
 * <p>Registered explicitly by the extension with {@code RuntimeType.CLIENT}
 * (deliberately without {@code @Provider} so server-side provider scanning
 * cannot pick it up as a competing reader) and without depending on server
 * SPI types so client-only applications stay free of {@code quarkus-rest}.
 * Client-side parse and binding failures surface as
 * {@link ProcessingException} rather than server-side HTTP 400 errors.</p>
 */
@Singleton
@Consumes({MediaType.APPLICATION_JSON, "text/json",
        "application/x-ndjson", "application/stream+json"})
public class JjqClientMessageBodyReader implements MessageBodyReader<Object> {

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

    /**
     * Creates the client reader bound to the application's shared mapper and
     * augmentation-resolved replacement mode.
     *
     * @param mapper the CDI-managed {@link JqMapper}
     * @param mode the resolved {@code quarkus.jjq.rest-replacement} mode
     */
    @Inject
    public JjqClientMessageBodyReader(JqMapper mapper, JjqRestReplacementMode mode) {
        this(mapper, mode.enabled());
    }

    /**
     * Creates the client reader bound to the given mapper in default
     * {@code @JqMapped}-only mode.
     *
     * @param mapper the {@link JqMapper}
     */
    public JjqClientMessageBodyReader(JqMapper mapper) {
        this(mapper, false);
    }

    JjqClientMessageBodyReader(JqMapper mapper, boolean restReplacement) {
        this.mapper = mapper;
        this.restReplacement = restReplacement;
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
        JqMapper effectiveMapper = mapper.withView(
                JjqViewSupport.viewFrom(annotations, mapper));
        try {
            Object result;
            if (bytes.length == 0) {
                result = JqMappedMessageBodyReader.emptyBody(type);
            } else if (mode == JqMappedMessageBodyReader.MODE_DIRECT) {
                result = effectiveMapper.fromJsonStrict(bytes, type);
            } else if (mode == JqMappedMessageBodyReader.MODE_COLLECTION) {
                result = effectiveMapper.fromJsonStrict(bytes, effectiveType);
            } else {
                JqValue value = JqValues.parseStrict(bytes, mapper.strictParseOptions());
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
