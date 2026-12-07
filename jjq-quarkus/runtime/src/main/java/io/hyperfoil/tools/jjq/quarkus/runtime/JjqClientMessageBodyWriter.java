package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.BytOutput;
import io.hyperfoil.tools.jjq.value.JqValues;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.MessageBodyWriter;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Quarkus REST Client {@link MessageBodyWriter} for {@code @JqMapped}
 * request bodies (issue #266).
 *
 * <p>Registered explicitly by the extension with {@code RuntimeType.CLIENT}
 * (deliberately without {@code @Provider} so server-side provider scanning
 * cannot pick it up as a competing writer) and without depending on server
 * SPI types so client-only applications stay free of {@code quarkus-rest}.</p>
 */
@Singleton
@Produces(MediaType.APPLICATION_JSON)
public class JjqClientMessageBodyWriter implements MessageBodyWriter<Object> {

    private final ClassValue<Boolean> directWriteable = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return JjqRestReplacement.handlesWriteType(type, type, restReplacement, true);
        }
    };

    private final ClassValue<ConcurrentHashMap<Type, Boolean>> genericWriteable = new ClassValue<>() {
        @Override
        protected ConcurrentHashMap<Type, Boolean> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>(4);
        }
    };

    private final JqMapper mapper;
    private final boolean restReplacement;

    private record LastWriteable(Class<?> type, Type genericType, boolean result) {}
    private volatile LastWriteable lastWriteable;

    /**
     * Creates the client writer bound to the application's shared mapper and config.
     *
     * @param mapper the CDI-managed {@link JqMapper}
     * @param config the extension build-time configuration
     */
    @Inject
    public JjqClientMessageBodyWriter(JqMapper mapper, JjqBuildTimeConfig config) {
        this(mapper, config.restReplacement());
    }

    /**
     * Creates the client writer bound to the given mapper in default
     * {@code @JqMapped}-only mode.
     *
     * @param mapper the {@link JqMapper}
     */
    public JjqClientMessageBodyWriter(JqMapper mapper) {
        this(mapper, false);
    }

    JjqClientMessageBodyWriter(JqMapper mapper, boolean restReplacement) {
        this.mapper = mapper;
        this.restReplacement = restReplacement;
    }

    @Override
    public boolean isWriteable(Class<?> type, Type genericType,
            Annotation[] annotations, MediaType mediaType) {
        if (genericType == null || genericType == type) {
            return directWriteable.get(type);
        }
        LastWriteable hit = lastWriteable;
        if (hit != null && hit.type() == type && hit.genericType() == genericType) {
            return hit.result();
        }
        ConcurrentHashMap<Type, Boolean> byGeneric = genericWriteable.get(type);
        Boolean cached = byGeneric.get(genericType);
        boolean handles;
        if (cached != null) {
            handles = cached;
        } else {
            handles = JjqRestReplacement.handlesWriteType(type, genericType, restReplacement, true);
            byGeneric.putIfAbsent(genericType, handles);
        }
        lastWriteable = new LastWriteable(type, genericType, handles);
        return handles;
    }

    @Override
    public void writeTo(Object value, Class<?> type, Type genericType,
            Annotation[] annotations, MediaType mediaType,
            MultivaluedMap<String, Object> httpHeaders, OutputStream entityStream)
            throws IOException, WebApplicationException {
        if (value == null) {
            return;
        }
        BytOutput out = JqValues.acquireByteBuffer();
        try {
            JjqRestReplacement.serializeBody(mapper, value, type, out, restReplacement);
        } catch (Throwable t) {
            JqValues.discardByteBuffer(out);
            throw t;
        }
        JqValues.writeByteBuffer(out, entityStream);
    }
}
