package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyWriter;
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
import java.util.Collection;
import java.util.Map;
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
            return JqMappedMessageBodyWriter.handlesType(type, type)
                    || isErasedJsonContainer(type);
        }
    };

    /**
     * Quarkus REST Client's {@code RestClientRequestContext.writeEntity} passes
     * {@code entityObject.getClass()} as both {@code type} and
     * {@code genericType} unless the caller explicitly wraps in
     * {@code GenericEntity}, erasing element types for {@code List<T>},
     * {@code Set<T>}, and {@code Map<String, T>} request parameters.
     * Accepting erased {@link Collection}/{@link Map} instances here (while
     * excluding JAX-RS {@link MultivaluedMap} and JSON-P {@code jakarta.json.*}
     * types) prevents client requests from falling back to
     * {@code StringMessageBodyHandler.toString()}.
     */
    private static boolean isErasedJsonContainer(Class<?> type) {
        if (!Collection.class.isAssignableFrom(type) && !Map.class.isAssignableFrom(type)) {
            return false;
        }
        if (MultivaluedMap.class.isAssignableFrom(type)) {
            return false;
        }
        return !type.getName().startsWith("jakarta.json.");
    }

    private final ClassValue<ConcurrentHashMap<Type, Boolean>> genericWriteable = new ClassValue<>() {
        @Override
        protected ConcurrentHashMap<Type, Boolean> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>(4);
        }
    };

    private final JqMapper mapper;

    private record LastWriteable(Class<?> type, Type genericType, boolean result) {}
    private volatile LastWriteable lastWriteable;

    /**
     * Creates the client writer bound to the application's shared mapper.
     *
     * @param mapper the CDI-managed {@link JqMapper}
     */
    @Inject
    public JjqClientMessageBodyWriter(JqMapper mapper) {
        this.mapper = mapper;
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
            handles = JqMappedMessageBodyWriter.handlesType(type, genericType);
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
            JqMappedMessageBodyWriter.serializeBody(mapper, value, type, out);
        } catch (Throwable t) {
            JqValues.discardByteBuffer(out);
            throw t;
        }
        JqValues.writeByteBuffer(out, entityStream);
    }
}
