package io.hyperfoil.tools.jjq.jakarta;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqType;
import io.hyperfoil.tools.jjq.mapper.JqKeys;
import io.hyperfoil.tools.jjq.mapper.JqMapperException;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.Providers;
import jakarta.ws.rs.ext.Provider;

import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;

import jakarta.inject.Inject;
import jakarta.ws.rs.core.Context;

/**
 * JAX-RS {@link MessageBodyReader} that deserializes JSON request bodies directly
 * into {@link JqMapped @JqMapped} records using jjq's mapper — bypassing Jackson entirely.
 *
 * <p>Only activates for types annotated with {@code @JqMapped} (including
 * {@code @JqType}/{@code @JqKeys} families) and for homogeneous
 * collections, maps, and arrays of such types. Other types
 * fall through to Jackson or other registered readers.</p>
 *
 * <p>Uses jjq's byte[]-based parser for zero-intermediate-String parsing,
 * then maps to the target record via {@link JqMapper}. Request bodies are
 * parsed strictly: malformed JSON, invalid UTF-8, duplicate keys, and
 * trailing content are rejected with {@code 400 Bad Request}, as are
 * values that cannot bind to the target type. A JSON {@code null} body
 * binds to a {@code null} reference, mirroring Jackson, except for
 * {@code Optional}/{@code OptionalInt}/{@code OptionalLong}/
 * {@code OptionalDouble} targets (empty) and primitives (rejected
 * instead of unboxing {@code null}). Non-UTF-8 {@code charset=}
 * parameters are transcoded before parsing (issue #296). If a generated
 * {@code _JqMapping} class exists (from {@code jjq-mapper-processor}),
 * the mapping executes in ~20 ns per 5-field record. Otherwise, the
 * reflection-based mapper is used (~37 ns). When a build-time generated
 * direct reader is registered for the target type (issue #170), the body
 * decodes straight from bytes without a {@code JqValue} tree; anything
 * outside its canonical fast path falls back to the same strict
 * parse-plus-map path, so behavior is identical either way.</p>
 *
 * <p>Usage — just annotate your record and use it as a REST parameter:</p>
 * <pre>{@code
 * @JqMapped
 * record CreateUserRequest(String name, int age, String email) {}
 *
 * @POST
 * public Response createUser(CreateUserRequest request) {
 *     // request is deserialized via jjq, not Jackson
 *     service.create(request.name(), request.age(), request.email());
 *     return Response.ok().build();
 * }
 * }</pre>
 *
 * <p>Annotated with {@code @Provider} for automatic discovery by JAX-RS
 * implementations (Quarkus RESTEasy, Jersey, etc.).</p>
 *
 * @see JqMappedMessageBodyWriter
 * @see JqMapped
 */
@Provider
@Consumes({MediaType.APPLICATION_JSON, "text/json",
        "application/x-ndjson", "application/stream+json"})
public class JqMappedMessageBodyReader implements MessageBodyReader<Object> {

    private final JqMapper mapper;

    /** Per-endpoint mapper override (issue #296). */
    @Context
    private Providers providers;

    /** Creates a new reader with a default JqMapper. */
    public JqMappedMessageBodyReader() {
        this(JqMapper.create());
    }

    /**
     * Creates a new reader with the given JqMapper (for pre-registered generated mappings).
     * CDI runtimes (including the {@code jjq-quarkus} extension) inject the
     * shared mapper through this constructor.
     *
     * @param mapper the JqMapper to use for deserialization
     */
    @Inject
    public JqMappedMessageBodyReader(JqMapper mapper) {
        this.mapper = mapper;
    }

    /** Dispatch modes returned by {@link #dispatchMode(Class, Type)}. */
    public static final int MODE_NONE = 0;
    public static final int MODE_DIRECT = 1;
    public static final int MODE_COLLECTION = 2;

    @Override
    public boolean isReadable(Class<?> type, Type genericType,
                               Annotation[] annotations, MediaType mediaType) {
        return dispatchMode(type, genericType) != MODE_NONE;
    }

    /**
     * Classify a request body type once so server-side readers can cache
     * both readability and dispatch route together without repeating
     * annotation walks on every request.
     *
     * @return {@link #MODE_DIRECT}, {@link #MODE_COLLECTION}, or {@link #MODE_NONE}
     */
    public static int dispatchMode(Class<?> type, Type genericType) {
        if (CollectionSupport.isDirectlyMappable(type)) {
            return MODE_DIRECT;
        }
        if (CollectionSupport.bindsThroughMapper(genericType)) {
            return MODE_COLLECTION;
        }
        return MODE_NONE;
    }

    /**
     * Drain an input stream into a right-sized byte array using the
     * buffered-first strategy (see {@link IoSupport}).
     */
    public static byte[] readAllBytes(InputStream in) throws IOException {
        return IoSupport.readAll(in);
    }

    /**
     * Strictly decode request bytes into the target type using a previously
     * computed {@link #dispatchMode(Class, Type)} verdict. Shared by the
     * portable reader and Quarkus REST's {@code JjqServerMessageBodyReader}.
     */
    public static Object decodeBytes(JqMapper mapper, Class<?> type, Type genericType,
                                     int mode, byte[] bytes) {
        try {
            Object result;
            if (bytes.length == 0) {
                result = emptyBody(type);
            } else if (mode == MODE_DIRECT) {
                // Strict bytes-to-target dispatch: a registered direct
                // reader decodes without a tree parse, otherwise this is
                // exactly the strict parse-plus-map path below.
                result = mapper.fromJsonStrict(bytes, type);
            } else if (mode == MODE_COLLECTION) {
                // Homogeneous collections: List<E>/E[] targets with a
                // registered direct reader decode element-by-element
                // without a tree; every other shape (and every fallback)
                // runs the strict parse-plus-bind route inside.
                result = mapper.fromJsonStrict(bytes, genericType);
            } else {
                JqValue value;
                try {
                    value = JqValues.parseStrict(bytes, mapper.strictParseOptions());
                } catch (IllegalArgumentException e) {
                    throw JqBadRequestException.of("Invalid JSON request body", e);
                }
                if (value instanceof JqNull) {
                    result = nullBody(type);
                } else {
                    try {
                        // Document-level bind: honors UNWRAP_ROOT_VALUE,
                        // unlike the structural fromJqValue (review finding 7).
                        result = mapper.fromJqValueDocument(value, genericType);
                    } catch (JqMapperException e) {
                        throw JqBadRequestException.of("Cannot bind JSON request body", e);
                    }
                }
            }
            if (result == null && type.isPrimitive()) {
                throw new IllegalArgumentException("JSON body cannot bind to primitive "
                        + type.getName() + "; use the boxed type or Optional");
            }
            return result;
        } catch (IllegalArgumentException e) {
            throw JqBadRequestException.of("Invalid JSON request body", e);
        } catch (JqMapperException e) {
            throw JqBadRequestException.of("Cannot bind JSON request body", e);
        }
    }

    /**
     * Value for an empty request body: empty optionals, null references,
     * and a rejection for primitives (which would otherwise unbox null).
     *
     * @param type the declared request type
     * @return the empty-body value
     * @throws IllegalArgumentException for primitive targets
     */
    public static Object emptyBody(Class<?> type) {
        return missingBody(type, "Empty request body");
    }

    /**
     * Value for a JSON {@code null} body: empty optionals, null references,
     * and a rejection for primitives.
     *
     * @param type the declared request type
     * @return the null-body value
     * @throws IllegalArgumentException for primitive targets
     */
    public static Object nullBody(Class<?> type) {
        return missingBody(type, "JSON null");
    }

    private static Object missingBody(Class<?> type, String what) {
        if (type == Optional.class) {
            return Optional.empty();
        }
        if (type == OptionalInt.class) {
            return OptionalInt.empty();
        }
        if (type == OptionalLong.class) {
            return OptionalLong.empty();
        }
        if (type == OptionalDouble.class) {
            return OptionalDouble.empty();
        }
        if (type.isPrimitive()) {
            throw new IllegalArgumentException(what + " cannot bind to primitive "
                    + type.getName() + "; use the boxed type or Optional");
        }
        return null;
    }

    /**
     * Slice variant of {@link #decodeBytes(JqMapper, Class, Type, int, byte[])}
     * (issue #270): the document occupies {@code bytes[offset, offset +
     * length)}. Direct and collection routes decode the slice in place when
     * the underlying reader supports positional decoding (generated
     * readers — zero copy, safe for borrowed buffers); every retaining
     * route (tree fallback) copies the slice first.
     *
     * @param mapper the mapper binding the body's types
     * @param type   the declared or runtime body class
     * @param genericType the generic body type
     * @param mode   a previously computed dispatch mode
     * @param bytes  the buffer holding the body
     * @param offset the slice start
     * @param length the slice length
     * @return the bound value (null for empty or JSON-null bodies)
     */
    public static Object decodeBytes(JqMapper mapper, Class<?> type, Type genericType,
                                     int mode, byte[] bytes, int offset, int length) {
        try {
            Object result;
            if (length == 0) {
                result = emptyBody(type);
            } else if (mode == MODE_DIRECT) {
                // Zero-copy through generated readers when available; the
                // slice overloads copy internally on every retaining route.
                result = mapper.fromJsonStrict(bytes, offset, length, type);
            } else if (mode == MODE_COLLECTION) {
                result = mapper.fromJsonStrict(bytes, offset, length, genericType);
            } else {
                byte[] slice = java.util.Arrays.copyOfRange(bytes, offset, offset + length);
                JqValue value;
                try {
                    value = JqValues.parseStrict(slice, mapper.strictParseOptions());
                } catch (IllegalArgumentException e) {
                    throw JqBadRequestException.of("Invalid JSON request body", e);
                }
                if (value instanceof JqNull) {
                    result = nullBody(type);
                } else {
                    try {
                        // Document-level bind: honors UNWRAP_ROOT_VALUE,
                        // unlike the structural fromJqValue (review finding 7).
                        result = mapper.fromJqValueDocument(value, genericType);
                    } catch (JqMapperException e) {
                        throw JqBadRequestException.of("Cannot bind JSON request body", e);
                    }
                }
            }
            if (result == null && type.isPrimitive()) {
                throw new IllegalArgumentException("JSON body cannot bind to primitive "
                        + type.getName() + "; use the boxed type or Optional");
            }
            return result;
        } catch (IllegalArgumentException e) {
            throw JqBadRequestException.of("Invalid JSON request body", e);
        } catch (JqMapperException e) {
            throw JqBadRequestException.of("Cannot bind JSON request body", e);
        }
    }

    @Override
    public Object readFrom(Class<Object> type, Type genericType,
                            Annotation[] annotations, MediaType mediaType,
                            MultivaluedMap<String, String> httpHeaders,
                            InputStream entityStream) throws IOException, WebApplicationException {
        byte[] bytes = IoSupport.readAll(entityStream);
        java.nio.charset.Charset charset;
        try {
            charset = CharsetSupport.charset(mediaType);
            if (!CharsetSupport.isUtf8(charset)) {
                bytes = CharsetSupport.toUtf8(bytes, charset);
            }
        } catch (IllegalArgumentException e) {
            throw JqBadRequestException.of("Invalid JSON request body", e);
        }
        JqMapper base = MapperResolver.resolve(providers, mapper, type, mediaType);
        return decodeBytes(base.withView(ViewSupport.viewFrom(annotations, base)),
                type, genericType, dispatchMode(type, genericType), bytes);
    }
}
