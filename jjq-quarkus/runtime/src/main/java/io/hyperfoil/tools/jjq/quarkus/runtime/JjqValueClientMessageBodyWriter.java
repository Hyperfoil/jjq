package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.jakarta.CharsetSupport;
import io.hyperfoil.tools.jjq.jakarta.MediaTypeSupport;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.PrettyPrintOptions;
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

/**
 * Quarkus REST Client {@link MessageBodyWriter} for raw {@link JqValue}
 * request bodies (issue #266).
 */
@Singleton
@Produces({MediaType.APPLICATION_JSON, "text/json",
        "application/x-ndjson", "application/stream+json"})
public class JjqValueClientMessageBodyWriter implements MessageBodyWriter<JqValue> {

    private final JqMapper mapper;

    /**
     * Creates a standalone writer with compact output (unit tests).
     */
    public JjqValueClientMessageBodyWriter() {
        this.mapper = null;
    }

    /**
     * Creates the writer bound to the application mapper so
     * {@code quarkus.jjq.pretty-print} applies to raw {@link JqValue}
     * request bodies too (issue #295).
     *
     * @param mapper the CDI-managed {@link JqMapper}
     */
    @Inject
    public JjqValueClientMessageBodyWriter(JqMapper mapper) {
        this.mapper = mapper;
    }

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
        java.nio.charset.Charset charset = CharsetSupport.charset(mediaType);
        if (MediaTypeSupport.isLineDelimited(mediaType)) {
            CharsetSupport.write(entityStream, JqValues.serialize(value), charset);
            return;
        }
        if (mapper != null && mapper.isPrettyPrint()) {
            CharsetSupport.write(entityStream,
                    JqValues.toPrettyJsonString(value, PrettyPrintOptions.JACKSON), charset);
            return;
        }
        if (!CharsetSupport.isUtf8(charset)) {
            CharsetSupport.write(entityStream, JqValues.serialize(value), charset);
            return;
        }
        JqValues.serializeTo(value, entityStream);
    }
}
