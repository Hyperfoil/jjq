package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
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

/**
 * Quarkus REST Client {@link MessageBodyWriter} for raw {@link JqValue}
 * request bodies (issue #266).
 */
@Singleton
@Produces(MediaType.APPLICATION_JSON)
public class JjqValueClientMessageBodyWriter implements MessageBodyWriter<JqValue> {

    /** Creates a new JjqValueClientMessageBodyWriter. */
    public JjqValueClientMessageBodyWriter() {}

    @Override
    public boolean isWriteable(Class<?> type, Type genericType,
            Annotation[] annotations, MediaType mediaType) {
        return JqValue.class.isAssignableFrom(type);
    }

    @Override
    public void writeTo(JqValue value, Class<?> type, Type genericType,
            Annotation[] annotations, MediaType mediaType,
            MultivaluedMap<String, Object> httpHeaders, OutputStream entityStream)
            throws IOException, WebApplicationException {
        if (value == null) {
            return;
        }
        JqValues.serializeTo(value, entityStream);
    }
}
