package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.CharsetSupport;
import io.hyperfoil.tools.jjq.jakarta.JqBadRequestException;
import io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyReader;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo;
import org.jboss.resteasy.reactive.server.spi.ServerMessageBodyReader;
import org.jboss.resteasy.reactive.server.spi.ServerRequestContext;

import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;

/**
 * Quarkus REST {@link ServerMessageBodyReader} for raw {@link JqValue}
 * request bodies: skips per-request annotation/header adapter creation and
 * reads buffered Vert.x bodies directly without an intermediate
 * {@code ByteArrayInputStream}, rejecting malformed JSON strictly via
 * {@link JqBadRequestException}.
 */
@Singleton
@Consumes({MediaType.APPLICATION_JSON, "text/json",
        "application/x-ndjson", "application/stream+json"})
public class JjqValueServerMessageBodyReader implements ServerMessageBodyReader<JqValue> {

    private final JqMapper mapper;

    /**
     * Creates a standalone reader with the default strict parse options
     * (unit tests).
     */
    public JjqValueServerMessageBodyReader() {
        this.mapper = null;
    }

    /**
     * Creates the reader bound to the application mapper so strict parse
     * options ({@code quarkus.jjq.duplicate-key-policy}) apply to raw
     * {@link JqValue} bodies too (issue #295).
     *
     * @param mapper the CDI-managed {@link JqMapper}
     */
    @Inject
    public JjqValueServerMessageBodyReader(JqMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public boolean isReadable(Class<?> type, Type genericType,
            ResteasyReactiveResourceInfo resourceInfo, MediaType mediaType) {
        return JqValue.class.isAssignableFrom(type);
    }

    @Override
    public boolean isReadable(Class<?> type, Type genericType,
            Annotation[] annotations, MediaType mediaType) {
        return JqValue.class.isAssignableFrom(type);
    }

    @Override
    public JqValue readFrom(Class<JqValue> type, Type genericType,
            MediaType mediaType, ServerRequestContext context)
            throws WebApplicationException, IOException {
        return parseStrict(JjqVertxBuffers.readBodyBytes(context),
                context.getRequestHeaders().getMediaType());
    }

    @Override
    public JqValue readFrom(Class<JqValue> type, Type genericType,
            Annotation[] annotations, MediaType mediaType,
            MultivaluedMap<String, String> httpHeaders, InputStream entityStream)
            throws IOException, WebApplicationException {
        return parseStrict(JqMappedMessageBodyReader.readAllBytes(entityStream), mediaType);
    }

    private JqValue parseStrict(byte[] bytes, MediaType mediaType) {
        if (bytes.length == 0) {
            return null;
        }
        try {
            java.nio.charset.Charset charset = CharsetSupport.charset(mediaType);
            if (!CharsetSupport.isUtf8(charset)) {
                bytes = CharsetSupport.toUtf8(bytes, charset);
            }
        } catch (IllegalArgumentException e) {
            throw JqBadRequestException.of("Invalid JSON request body", e);
        }
        try {
            return mapper != null
                    ? JqValues.parseStrict(bytes, mapper.strictParseOptions())
                    : JqValues.parseStrict(bytes);
        } catch (IllegalArgumentException e) {
            throw JqBadRequestException.of("Invalid JSON request body", e);
        }
    }
}
