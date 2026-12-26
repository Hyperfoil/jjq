package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyReader;
import io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyWriter;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqValue;
import jakarta.ws.rs.core.Form;
import jakarta.ws.rs.core.GenericEntity;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.CompletionStage;

/**
 * Shared type-eligibility and serialization dispatch for Quarkus REST server
 * and client providers, supporting both strict {@code @JqMapped}-only scoping
 * and the default {@code quarkus.jjq.rest-replacement} mode (issues #266,
 * #282).
 */
final class JjqRestReplacement {

    private JjqRestReplacement() {}

    /**
     * Types that jjq's generic {@code Object} REST providers must never claim,
     * even in {@code quarkus.jjq.rest-replacement} mode: raw text/binary/stream
     * carriers, JAX-RS/async wrappers, Vert.x JSON and Netty buffers, JSON-P
     * types, {@code HttpProblem}, and raw {@link JqValue} (served by the
     * dedicated {@code JjqValue*} providers).
     */
    static boolean isExcluded(Class<?> type) {
        if (type == null || type == void.class || type == Void.class) {
            return true;
        }
        if (type == String.class || type == byte[].class || type == char[].class
                || CharSequence.class.isAssignableFrom(type)) {
            return true;
        }
        if (JqValue.class.isAssignableFrom(type)) {
            return true;
        }
        if (InputStream.class.isAssignableFrom(type)
                || OutputStream.class.isAssignableFrom(type)
                || Reader.class.isAssignableFrom(type)
                || Writer.class.isAssignableFrom(type)
                || File.class.isAssignableFrom(type)
                || Path.class.isAssignableFrom(type)
                || ByteBuffer.class.isAssignableFrom(type)
                || CompletionStage.class.isAssignableFrom(type)) {
            return true;
        }
        if (StreamingOutput.class.isAssignableFrom(type)
                || Response.class.isAssignableFrom(type)
                || Form.class.isAssignableFrom(type)
                || MultivaluedMap.class.isAssignableFrom(type)
                || GenericEntity.class.isAssignableFrom(type)) {
            return true;
        }
        String name = type.getName();
        return name.startsWith("io.vertx.core.json.")
                || name.startsWith("io.vertx.core.buffer.")
                || name.startsWith("io.netty.buffer.")
                || name.startsWith("jakarta.json.")
                || name.startsWith("jakarta.ws.rs.")
                || name.startsWith("jakarta.servlet.")
                || name.startsWith("jakarta.activation.")
                || name.startsWith("org.jboss.resteasy.reactive.")
                || name.equals("io.smallrye.mutiny.Uni")
                || name.equals("io.smallrye.mutiny.Multi")
                || name.equals("io.quarkiverse.httpproblem.HttpProblem");
    }

    /**
     * Classify a REST read target type under the active replacement policy.
     */
    static int dispatchMode(Class<?> type, Type genericType, boolean restReplacement) {
        if (!restReplacement) {
            return JqMappedMessageBodyReader.dispatchMode(type, genericType);
        }
        if (isExcluded(type)) {
            return JqMappedMessageBodyReader.MODE_NONE;
        }
        int mapped = JqMappedMessageBodyReader.dispatchMode(type, genericType);
        if (mapped != JqMappedMessageBodyReader.MODE_NONE) {
            return mapped;
        }
        if ((genericType == null || genericType == type) && isDirectPojoOrRecord(type)) {
            return JqMappedMessageBodyReader.MODE_DIRECT;
        }
        return JqMappedMessageBodyReader.MODE_COLLECTION;
    }

    /**
     * Whether a REST write target type is claimed under the active policy.
     */
    static boolean handlesWriteType(Class<?> type, Type genericType,
            boolean restReplacement, boolean clientSide) {
        if (restReplacement) {
            return !isExcluded(type);
        }
        if (JqMappedMessageBodyWriter.handlesType(type, genericType)) {
            return true;
        }
        return clientSide && isErasedJsonContainer(type, genericType);
    }

    /**
     * Serialize a body in {@code rest-replacement} mode directly to bytes,
     * keeping non-{@code @JqMapped} records/POJOs on {@code appendJsonBytes}
     * instead of materializing an intermediate {@code JqValue} tree.
     */
    static void serializeBody(JqMapper mapper, Object value, Class<?> type,
            ByteOutput out, boolean restReplacement) {
        if (mapper.isWrapRootValue() || mapper.isPrettyPrint()) {
            // Document envelope (review finding 7): both modes serialize the
            // same wrapped document.
            out.writeBytes(mapper.toJsonBytes(value));
            return;
        }
        if (!restReplacement) {
            JqMappedMessageBodyWriter.serializeBody(mapper, value, type, out);
            return;
        }
        if (value instanceof Collection<?> collection) {
            mapper.appendJsonArrayBytes(collection, out);
        } else if (value instanceof Map<?, ?> map) {
            mapper.appendJsonMapBytes(map, out);
        } else if (value instanceof Object[] array) {
            mapper.appendJsonArrayBytes(array, out);
        } else {
            mapper.appendJsonBytes(value, out);
        }
    }

    /**
     * Quarkus REST Client's {@code RestClientRequestContext.writeEntity} passes
     * {@code entityObject.getClass()} as both {@code type} and
     * {@code genericType} unless the caller explicitly wraps in
     * {@code GenericEntity}, erasing element types for {@code List<T>},
     * {@code Set<T>}, and {@code Map<String, T>} request parameters.
     */
    private static boolean isErasedJsonContainer(Class<?> type, Type genericType) {
        if (genericType != null && genericType != type) {
            return false;
        }
        if (!Collection.class.isAssignableFrom(type) && !Map.class.isAssignableFrom(type)) {
            return false;
        }
        if (MultivaluedMap.class.isAssignableFrom(type)) {
            return false;
        }
        return !type.getName().startsWith("jakarta.json.");
    }

    private static boolean isDirectPojoOrRecord(Class<?> type) {
        if (type.isPrimitive() || type.isArray() || type.isInterface()
                || type.isEnum() || type.isAnnotation() || type == Object.class) {
            return false;
        }
        if (Modifier.isAbstract(type.getModifiers())) {
            return false;
        }
        if (Collection.class.isAssignableFrom(type) || Map.class.isAssignableFrom(type)) {
            return false;
        }
        String name = type.getName();
        return !name.startsWith("java.") && !name.startsWith("jdk.") && !name.startsWith("sun.");
    }
}
