package io.hyperfoil.tools.jjq.jakarta;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.MessageBodyWriter;
import jakarta.ws.rs.ext.Provider;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;/**
 * JAX-RS {@link MessageBodyWriter} that serializes {@link JqValue} instances
 * to JSON response bodies using jjq's built-in serializer.
 *
 * <p>Uses {@link JqValues#serializeTo(JqValue, OutputStream)} for streaming
 * serialization directly to the response output stream, avoiding the intermediate
 * {@code String} and {@code byte[]} copies of {@code toJsonString().getBytes()}.</p>
 *
 * <p>Annotated with {@code @Provider} for automatic discovery by JAX-RS
 * implementations (Quarkus RESTEasy, Jersey, etc.).</p>
 */
@Provider
@Produces({MediaType.APPLICATION_JSON, "text/json",
        "application/x-ndjson", "application/stream+json"})
public class JqValueMessageBodyWriter implements MessageBodyWriter<JqValue> {

    /** Creates a new JqValueMessageBodyWriter. */
    public JqValueMessageBodyWriter() {}

    @Override
    public boolean isWriteable(Class<?> type, Type genericType,
                                Annotation[] annotations, MediaType mediaType) {
        return JqValue.class.isAssignableFrom(type);
    }

    @Override
    public void writeTo(JqValue value, Class<?> type, Type genericType,
                         Annotation[] annotations, MediaType mediaType,
                         MultivaluedMap<String, Object> httpHeaders,
                         OutputStream entityStream) throws IOException, WebApplicationException {
        if (value == null) {
            return;
        }
        java.nio.charset.Charset charset = CharsetSupport.charset(mediaType);
        if (MediaTypeSupport.isLineDelimited(mediaType)) {
            CharsetSupport.write(entityStream, JqValues.serialize(value), charset);
            return;
        }
        if (!CharsetSupport.isUtf8(charset)) {
            CharsetSupport.write(entityStream, JqValues.serialize(value), charset);
            return;
        }
        JqValues.serializeTo(value, entityStream);
    }
}
