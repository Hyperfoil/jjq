package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.CharsetSupport;
import io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyReader;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.resteasy.reactive.client.impl.RestClientRequestContext;
import org.jboss.resteasy.reactive.client.spi.ClientMessageBodyReader;

import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.util.List;

/**
 * Quarkus REST Client {@link ClientMessageBodyReader} for raw {@link JqValue}
 * response bodies (issue #266). Registered as an explicit client bean; the
 * class is not a CDI auto-bean so server-only applications never load the
 * client SPI.
 */
@Consumes({MediaType.APPLICATION_JSON, "text/json",
        "application/x-ndjson", "application/stream+json"})
public class JjqValueClientMessageBodyReader implements ClientMessageBodyReader<JqValue> {

    private final JjqClientMappers clientMappers;
    private final JjqCustomization customizations;

    /**
     * Creates a standalone reader with the default strict parse options
     * (unit tests).
     */
    public JjqValueClientMessageBodyReader() {
        this(null, List.of(), List.of());
    }

    /**
     * Creates the reader bound to the application mapper so strict parse
     * options ({@code quarkus.jjq.duplicate-key-policy}) apply to raw
     * {@link JqValue} response bodies too (issue #295).
     *
     * @param mapper         the CDI-managed {@link JqMapper}
     * @param clientMappers  the per-client mapper registries
     * @param customizations the custom endpoint registries
     */
    @Inject
    public JjqValueClientMessageBodyReader(JqMapper mapper,
            Instance<JjqClientMapperRegistry> clientMappers,
            Instance<JjqCustomizationRegistry> customizations) {
        this(mapper, JjqRegistries.list(clientMappers), JjqRegistries.list(customizations));
    }

    /**
     * Creates a reader bound to the given mapper with no custom registries.
     *
     * @param mapper the mapper supplying strict parse options
     */
    public JjqValueClientMessageBodyReader(JqMapper mapper) {
        this(mapper, List.of(), List.of());
    }

    JjqValueClientMessageBodyReader(JqMapper mapper,
            Iterable<JjqClientMapperRegistry> clientMappers,
            Iterable<JjqCustomizationRegistry> customizations) {
        this.clientMappers = new JjqClientMappers(mapper, clientMappers);
        this.customizations = new JjqCustomization(customizations);
    }

    @Override
    public boolean isReadable(Class<?> type, Type genericType,
            Annotation[] annotations, MediaType mediaType) {
        return JqValue.class.isAssignableFrom(type);
    }

    @Override
    public JqValue readFrom(Class<JqValue> type, Type genericType,
            Annotation[] annotations, MediaType mediaType,
            MultivaluedMap<String, String> httpHeaders, InputStream entityStream)
            throws IOException, WebApplicationException {
        return readFrom(type, genericType, annotations, mediaType, httpHeaders,
                entityStream, null);
    }

    @Override
    public JqValue readFrom(Class<JqValue> type, Type genericType,
            Annotation[] annotations, MediaType mediaType,
            MultivaluedMap<String, String> httpHeaders, InputStream entityStream,
            RestClientRequestContext context)
            throws IOException, WebApplicationException {
        byte[] bytes = JqMappedMessageBodyReader.readAllBytes(entityStream);
        if (bytes.length == 0) {
            return null;
        }
        JqMapper effective = clientMappers.resolve(context, JqValue.class, mediaType);
        if (!customizations.isEmpty()) {
            effective = customizations.deserialize(effective, JqValue.class,
                    context != null ? context.getInvokedMethod() : null);
        }
        try {
            java.nio.charset.Charset charset = CharsetSupport.charset(mediaType);
            if (!CharsetSupport.isUtf8(charset)) {
                bytes = CharsetSupport.toUtf8(bytes, charset);
            }
        } catch (IllegalArgumentException e) {
            throw new ProcessingException("Invalid JSON response body", e);
        }
        JqValue parsed;
        try {
            parsed = effective != null
                    ? JqValues.parseStrict(bytes, effective.strictParseOptions())
                    : JqValues.parseStrict(bytes);
        } catch (IllegalArgumentException e) {
            throw new ProcessingException("Invalid JSON response body", e);
        }
        if (parsed != null && type != null && !type.isInstance(parsed)) {
            throw new ProcessingException("Expected JSON " + type.getSimpleName()
                    + " but got " + parsed.type().jqName());
        }
        return parsed;
    }
}
