package io.hyperfoil.tools.jjq.jakarta;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqType;
import io.hyperfoil.tools.jjq.mapper.JqKeys;
import io.hyperfoil.tools.jjq.mapper.TypeConverter;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.MessageBodyWriter;
import jakarta.ws.rs.ext.Providers;
import jakarta.ws.rs.ext.Provider;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;

import jakarta.inject.Inject;
import jakarta.ws.rs.core.Context;

/**
 * JAX-RS {@link MessageBodyWriter} that serializes {@link JqMapped @JqMapped}
 * records directly to JSON response bodies using jjq's mapper and serializer —
 * bypassing Jackson entirely.
 *
 * <p>Only activates for types annotated with {@code @JqMapped} (including
 * {@code @JqType}/{@code @JqKeys} families) and for homogeneous
 * collections, maps, and arrays of such types. Other types
 * fall through to Jackson or other registered writers.</p>
 *
 * <p>Serializes via {@link JqMapper#appendJsonBytes(Object, io.hyperfoil.tools.jjq.value.ByteOutput)}
 * into a thread-local byte buffer, streaming directly to the response output
 * stream with no intermediate String allocation and no intermediate JqValue
 * tree for generated mappings.</p>
 *
 * <p>Usage — just annotate your record and return it from a REST endpoint:</p>
 * <pre>{@code
 * @JqMapped
 * record UserResponse(String name, int age, String email) {}
 *
 * @GET
 * @Path("/{id}")
 * public UserResponse getUser(@PathParam("id") long id) {
 *     // response is serialized via jjq, not Jackson
 *     return new UserResponse("Alice", 30, "alice@example.com");
 * }
 * }</pre>
 *
 * <p>Annotated with {@code @Provider} for automatic discovery by JAX-RS
 * implementations (Quarkus RESTEasy, Jersey, etc.).</p>
 *
 * @see JqMappedMessageBodyReader
 * @see JqMapped
 */
@Provider
@Produces({MediaType.APPLICATION_JSON, "text/json",
        "application/x-ndjson", "application/stream+json"})
public class JqMappedMessageBodyWriter implements MessageBodyWriter<Object> {

    private final JqMapper mapper;

    /** Per-endpoint mapper override (issue #296). */
    @Context
    private Providers providers;

    /** Creates a new writer with a default JqMapper. */
    public JqMappedMessageBodyWriter() {
        this(JqMapper.create());
    }

    /**
     * Creates a new writer with the given JqMapper (for pre-registered generated mappings).
     * CDI runtimes (including the {@code jjq-quarkus} extension) inject the
     * shared mapper through this constructor.
     *
     * @param mapper the JqMapper to use for serialization
     */
    @Inject
    public JqMappedMessageBodyWriter(JqMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public boolean isWriteable(Class<?> type, Type genericType,
                                Annotation[] annotations, MediaType mediaType) {
        return handlesType(type, genericType);
    }

    /**
     * Whether a body of this declared shape serializes through the shared
     * dispatch: a directly mappable single object, or a homogeneous
     * collection/map/array of mappable elements (async wrappers unwrapped).
     * Static so the Quarkus server writer (issue #222) can share the
     * verdict without this portable writer being a CDI bean there.
     */
    public static boolean handlesType(Class<?> type, Type genericType) {
        return CollectionSupport.isDirectlyMappable(type)
                || CollectionSupport.bindsResponseThroughMapper(genericType);
    }

    @Override
    public void writeTo(Object value, Class<?> type, Type genericType,
                         Annotation[] annotations, MediaType mediaType,
                         MultivaluedMap<String, Object> httpHeaders,
                         OutputStream entityStream) throws IOException, WebApplicationException {
        if (value == null) {
            return;
        }
        JqMapper base = MapperResolver.resolve(providers, mapper, value.getClass(), mediaType);
        JqMapper effective = base.withView(ViewSupport.viewFrom(annotations, base));
        java.nio.charset.Charset charset = CharsetSupport.charset(mediaType);
        if (MediaTypeSupport.isLineDelimited(mediaType)) {
            CharsetSupport.write(entityStream, effective.toCompactJsonDocument(value),
                    charset);
            return;
        }
        if (!CharsetSupport.isUtf8(charset)) {
            // Non-UTF-8 response charset: encode the document directly
            // instead of streaming UTF-8 bytes (issue #296).
            CharsetSupport.write(entityStream, effective.toJson(value), charset);
            return;
        }
        ByteOutput out = JqValues.acquireByteBuffer();
        try {
            serializeBody(effective, value, type, out);
        } catch (Throwable t) {
            JqValues.discardByteBuffer(out);
            throw t;
        }
        JqValues.writeByteBuffer(out, entityStream);
    }

    /**
     * Serialize a response body into the caller's buffer under one
     * identity scope, sharing the single-object/collection/array/map
     * dispatch with the stream path. Quarkus REST's server writer
     * finishes the response directly from this buffer (issue #222);
     * callers own the buffer via {@link JqValues#acquireByteBuffer()}
     * plus one of the release variants.
     *
     * <p>Static so the Quarkus server writer can call it with its own
     * injected mapper — the portable writer is not a CDI bean in Quarkus
     * applications (its {@code @Provider} annotation would make bean
     * scanning register it as a second, competing serialiser).</p>
     *
     * @param mapper the mapper binding the body's types
     * @param value  the body value (null serializes as {@code null})
     * @param type   the declared or runtime body class driving dispatch
     * @param out    the target buffer
     */
    public static void serializeBody(JqMapper mapper, Object value, Class<?> type, ByteOutput out) {
        if (mapper.isWrapRootValue() || mapper.isPrettyPrint()) {
            // Root envelope is a document concern: the per-shape append
            // entry points below stay structural (review finding 7).
            out.writeBytes(mapper.toJsonBytes(value));
            return;
        }
        // Each mapper entry point below manages its own single IdentityScope
        // without allocating a capturing lambda or double-entering ThreadLocal.
        if (CollectionSupport.isDirectlyMappable(type)) {
            mapper.appendJsonBytes(value, out);
        } else if (value instanceof java.util.Collection<?> collection) {
            mapper.appendJsonArrayBytes(collection, out);
        } else if (value instanceof java.util.Map<?, ?> map) {
            mapper.appendJsonMapBytes(map, out);
        } else if (value instanceof Object[] array) {
            mapper.appendJsonArrayBytes(array, out);
        } else {
            // Anything else (primitive arrays and containers the mapper
            // declines) serializes through the tree under one identity scope.
            mapper.runInIdentityScope(() ->
                    TypeConverter.toJqValue(value, mapper).appendToBytes(out));
        }
    }

    /** Instance variant using this writer's injected mapper. */
    public void serializeBody(Object value, Class<?> type, ByteOutput out) {
        serializeBody(mapper, value, type, out);
    }
}
