package io.hyperfoil.tools.jjq.jakarta;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.Provider;

import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;

/**
 * JAX-RS {@link MessageBodyReader} that parses JSON request bodies directly
 * into {@link JqValue} instances using jjq's byte[]-based parser.
 *
 * <p>Uses {@link JqValues#parseStrict(byte[])} for zero-intermediate-String
 * parsing directly from the HTTP input stream. Strict parsing is the
 * default: malformed JSON, invalid UTF-8, duplicate keys, and trailing
 * content are rejected with {@link JqBadRequestException} (rendered as
 * {@code 400 Bad Request}; diagnostics truncated, never stack traces).</p>
 *
 * <p>Annotated with {@code @Provider} for automatic discovery by JAX-RS
 * implementations (Quarkus RESTEasy, Jersey, etc.).</p>
 */
@Provider
@Consumes({MediaType.APPLICATION_JSON, "text/json",
        "application/x-ndjson", "application/stream+json"})
public class JqValueMessageBodyReader implements MessageBodyReader<JqValue> {

    /** Creates a new JqValueMessageBodyReader. */
    public JqValueMessageBodyReader() {}

    @Override
    public boolean isReadable(Class<?> type, Type genericType,
                               Annotation[] annotations, MediaType mediaType) {
        return JqValue.class.isAssignableFrom(type);
    }

    @Override
    public JqValue readFrom(Class<JqValue> type, Type genericType,
                             Annotation[] annotations, MediaType mediaType,
                             MultivaluedMap<String, String> httpHeaders,
                             InputStream entityStream) throws IOException, WebApplicationException {
        // Buffered-first read (see IoSupport): avoids the JDK readAllBytes
        // fixed scratch plus copy per request (#215).
        byte[] bytes = IoSupport.readAll(entityStream);
        if (bytes.length == 0) {
            return null;
        }
        java.nio.charset.Charset charset;
        try {
            charset = CharsetSupport.charset(mediaType);
            if (!CharsetSupport.isUtf8(charset)) {
                bytes = CharsetSupport.toUtf8(bytes, charset);
            }
        } catch (IllegalArgumentException e) {
            throw JqBadRequestException.of("Invalid JSON request body", e);
        }
        JqValue parsed;
        try {
            parsed = JqValues.parseStrict(bytes);
        } catch (IllegalArgumentException e) {
            throw JqBadRequestException.of("Invalid JSON request body", e);
        }
        if (parsed != null && type != null && !type.isInstance(parsed)) {
            throw new JqBadRequestException("Expected JSON " + type.getSimpleName()
                    + " but got " + parsed.type().jqName());
        }
        return parsed;
    }
}
