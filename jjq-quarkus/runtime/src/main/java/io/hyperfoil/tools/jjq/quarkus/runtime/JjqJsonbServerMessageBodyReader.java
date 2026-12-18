package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.CharsetSupport;
import io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyReader;
import io.hyperfoil.tools.jjq.jsonb.JjqJsonb;
import io.quarkus.arc.ClientProxy;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbException;
import jakarta.json.stream.JsonParsingException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jboss.resteasy.reactive.common.providers.serialisers.AbstractJsonMessageBodyReader;
import org.jboss.resteasy.reactive.common.util.StreamUtil;
import org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo;
import org.jboss.resteasy.reactive.server.spi.ServerMessageBodyReader;
import org.jboss.resteasy.reactive.server.spi.ServerRequestContext;

import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.nio.charset.Charset;

/**
 * Quarkus REST {@link ServerMessageBodyReader} for {@code quarkus-rest-jsonb}
 * backed by {@link JjqJsonb}.
 *
 * <p>Reads directly from Vert.x's heap-buffered {@code RequestBody} slice
 * without copying through {@code InputStream.readAllBytes()}, delegating to
 * {@link JjqJsonb#fromJsonBytes(byte[], int, int, Type, Charset, boolean)} so
 * build-time generated and reflective direct readers decode zero-copy while
 * preserving Quarkus's empty-body and 400 Bad Request semantics (and falling
 * back cleanly when a user supplies a custom non-jjq {@link Jsonb} bean).</p>
 */
@Singleton
@Consumes({MediaType.APPLICATION_JSON, "text/json",
        "application/x-ndjson", "application/stream+json"})
public class JjqJsonbServerMessageBodyReader extends AbstractJsonMessageBodyReader
        implements ServerMessageBodyReader<Object> {

    private final Jsonb jsonb;
    private final JjqJsonb jjqJsonb;

    /**
     * Creates the reader bound to the application's CDI {@link Jsonb}.
     *
     * @param jsonb the CDI-managed JSON-B instance
     */
    @Inject
    public JjqJsonbServerMessageBodyReader(Jsonb jsonb) {
        this.jsonb = jsonb;
        Object unwrapped = ClientProxy.unwrap(jsonb);
        this.jjqJsonb = unwrapped instanceof JjqJsonb j ? j : null;
    }

    @Override
    public boolean isReadable(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType) {
        return isReadable(mediaType, type);
    }

    @Override
    public boolean isReadable(Class<?> type, Type genericType, ResteasyReactiveResourceInfo lazyMethod,
            MediaType mediaType) {
        return isReadable(mediaType, type);
    }

    @Override
    public Object readFrom(Class<Object> type, Type genericType, Annotation[] annotations,
            MediaType mediaType, MultivaluedMap<String, String> httpHeaders,
            InputStream entityStream) throws IOException, WebApplicationException {
        if (jjqJsonb != null) {
            byte[] bytes = JqMappedMessageBodyReader.readAllBytes(entityStream);
            return readSlice(bytes, 0, bytes.length, false, type, genericType, mediaType);
        }
        return doReadFromStream(type, genericType, entityStream);
    }

    @Override
    public Object readFrom(Class<Object> type, Type genericType, MediaType mediaType,
            ServerRequestContext context) throws WebApplicationException, IOException {
        if (jjqJsonb == null) {
            return doReadFromStream(type, genericType, context.getInputStream());
        }
        JjqVertxBuffers.BodySlice slice = JjqVertxBuffers.readBodySlice(context);
        MediaType requestMediaType = context.getRequestHeaders().getMediaType();
        if (requestMediaType == null) requestMediaType = mediaType;
        return readSlice(slice.data(), slice.offset(), slice.length(), slice.borrowed(),
                type, genericType, requestMediaType);
    }

    private Object readSlice(byte[] data, int offset, int length, boolean borrowed,
            Class<Object> type, Type genericType, MediaType requestMediaType) {
        if (isBlankSlice(data, offset, length)) {
            return JqMappedMessageBodyReader.emptyBody(type);
        }
        Type effectiveType = genericType != null ? genericType : type;
        Charset charset;
        try {
            charset = CharsetSupport.charset(requestMediaType);
        } catch (IllegalArgumentException e) {
            throw new WebApplicationException(e, Response.Status.BAD_REQUEST);
        }
        try {
            return jjqJsonb.fromJsonBytes(data, offset, length, effectiveType, charset, borrowed);
        } catch (JsonbException e) {
            if (isEmptyInputException(e)) {
                return JqMappedMessageBodyReader.emptyBody(type);
            }
            if (isMalformedInputException(e) || isInputTooDeeplyNestedException(e)) {
                throw new WebApplicationException(e, Response.Status.BAD_REQUEST);
            }
            throw e;
        } catch (IllegalArgumentException e) {
            throw new WebApplicationException(e, Response.Status.BAD_REQUEST);
        } catch (StackOverflowError e) {
            throw new WebApplicationException(Response.Status.BAD_REQUEST);
        }
    }

    private Object doReadFromStream(Class<Object> type, Type genericType, InputStream entityStream) {
        if (StreamUtil.isEmpty(entityStream)) {
            return JqMappedMessageBodyReader.emptyBody(type);
        }
        try {
            return jsonb.fromJson(entityStream, genericType != null ? genericType : type);
        } catch (JsonbException e) {
            if (isEmptyInputException(e)) {
                return JqMappedMessageBodyReader.emptyBody(type);
            }
            if (isMalformedInputException(e) || isInputTooDeeplyNestedException(e)) {
                throw new WebApplicationException(e, Response.Status.BAD_REQUEST);
            }
            throw e;
        } catch (StackOverflowError e) {
            throw new WebApplicationException(Response.Status.BAD_REQUEST);
        }
    }

    static boolean isBlankSlice(byte[] data, int offset, int length) {
        for (int i = offset, end = offset + length; i < end; i++) {
            byte b = data[i];
            if (b != ' ' && b != '\t' && b != '\r' && b != '\n') return false;
        }
        return true;
    }

    static boolean isMalformedInputException(Exception e) {
        Throwable directCause = e.getCause();
        // JqValues parse errors (syntax errors, max nesting depth) throw
        // IllegalArgumentException directly without a JqMapperException wrapper.
        if (directCause instanceof IllegalArgumentException) {
            return true;
        }
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof JsonParsingException) {
                return true;
            }
        }
        return false;
    }

    static boolean isInputTooDeeplyNestedException(Exception e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof StackOverflowError) {
                return true;
            }
            String message = t.getMessage();
            if (message != null && (message.contains("too deeply nested")
                    || message.contains("Nesting depth")
                    || message.contains("Exceeds depth limit"))) {
                return true;
            }
        }
        return false;
    }

    static boolean isEmptyInputException(Exception e) {
        String message = e.getMessage();
        return message != null && (message.contains("Invalid token=EOF at (line no=1, column no=0")
                || message.contains("Empty JSON input"));
    }
}
