package io.hyperfoil.tools.jjq.quarkus.runtime;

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
import java.util.concurrent.ConcurrentHashMap;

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
@Consumes(MediaType.APPLICATION_JSON)
public class JjqClientMessageBodyReader implements MessageBodyReader<Object> {

    private final ClassValue<Integer> directMode = new ClassValue<>() {
        @Override
        protected Integer computeValue(Class<?> type) {
            return JjqRestReplacement.dispatchMode(type, type, restReplacement);
        }
    };

    private final ClassValue<ConcurrentHashMap<Type, Integer>> genericMode = new ClassValue<>() {
        @Override
        protected ConcurrentHashMap<Type, Integer> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>(4);
        }
    };

    private final JqMapper mapper;
    private final boolean restReplacement;

    private record LastMode(Class<?> type, Type genericType, int mode) {}
    private volatile LastMode lastMode;

    /**
     * Creates the client reader bound to the application's shared mapper and config.
     *
     * @param mapper the CDI-managed {@link JqMapper}
     * @param config the extension build-time configuration
     */
    @Inject
    public JjqClientMessageBodyReader(JqMapper mapper, JjqBuildTimeConfig config) {
        this(mapper, config.restReplacement());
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
            Annotation[] annotations, MediaType mediaType) {
        return cachedMode(type, genericType) != JqMappedMessageBodyReader.MODE_NONE;
    }

    @Override
    public Object readFrom(Class<Object> type, Type genericType,
            Annotation[] annotations, MediaType mediaType,
            MultivaluedMap<String, String> httpHeaders, InputStream entityStream)
            throws IOException, WebApplicationException {
        byte[] bytes = JqMappedMessageBodyReader.readAllBytes(entityStream);
        int mode = cachedMode(type, genericType);
        Type effectiveType = genericType != null ? genericType : type;
        try {
            if (mode == JqMappedMessageBodyReader.MODE_DIRECT) {
                return mapper.fromJsonStrict(bytes, type);
            }
            if (mode == JqMappedMessageBodyReader.MODE_COLLECTION) {
                return mapper.fromJsonStrict(bytes, effectiveType);
            }
            if (bytes.length == 0) {
                return null;
            }
            JqValue value = JqValues.parseStrict(bytes);
            if (value instanceof JqNull) {
                return null;
            }
            return mapper.fromJqValue(value, effectiveType);
        } catch (IllegalArgumentException e) {
            throw new ProcessingException("Invalid JSON response body", e);
        } catch (JqMapperException e) {
            throw new ProcessingException("Cannot bind JSON response body", e);
        }
    }
}
