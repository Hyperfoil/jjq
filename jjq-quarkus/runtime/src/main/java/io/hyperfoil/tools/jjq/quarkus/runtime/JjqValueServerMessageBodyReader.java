package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.CharsetSupport;
import io.hyperfoil.tools.jjq.jakarta.JqBadRequestException;
import io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyReader;
import io.hyperfoil.tools.jjq.jakarta.MapperResolver;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.resteasy.reactive.server.core.CurrentRequestManager;
import org.jboss.resteasy.reactive.server.core.ResteasyReactiveRequestContext;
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
    private final JjqServerCustomization customizations;

    /**
     * Creates a standalone reader with the default strict parse options
     * (unit tests).
     */
    public JjqValueServerMessageBodyReader() {
        this(null, java.util.List.of());
    }

    /**
     * Creates the reader bound to the application mapper so strict parse
     * options ({@code quarkus.jjq.duplicate-key-policy}) apply to raw
     * {@link JqValue} bodies too (issue #295).
     *
     * @param mapper         the CDI-managed {@link JqMapper}
     * @param customizations the custom endpoint registries
     */
    @Inject
    public JjqValueServerMessageBodyReader(JqMapper mapper,
            Instance<JjqCustomizationRegistry> customizations) {
        this(mapper, JjqRegistries.list(customizations));
    }

    /**
     * Creates a reader bound to the given mapper with no custom endpoint
     * registries.
     *
     * @param mapper the mapper supplying strict parse options
     */
    public JjqValueServerMessageBodyReader(JqMapper mapper) {
        this(mapper, java.util.List.of());
    }

    JjqValueServerMessageBodyReader(JqMapper mapper,
            Iterable<JjqCustomizationRegistry> customizations) {
        this.mapper = mapper;
        this.customizations = new JjqServerCustomization(customizations);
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
        JqMapper effective = MapperResolver.resolve(
                context instanceof ResteasyReactiveRequestContext request
                        ? request.getProviders() : null,
                mapper, JqValue.class, mediaType);
        if (!customizations.isEmpty()) {
            effective = customizations.deserialize(effective, JqValue.class,
                    context.getResteasyReactiveResourceInfo());
        }
        MediaType requestMediaType = context.getRequestHeaders().getMediaType();
        if (requestMediaType == null) requestMediaType = mediaType;
        return parseStrict(JjqVertxBuffers.readBodyBytes(context), requestMediaType, type, effective);
    }

    @Override
    public JqValue readFrom(Class<JqValue> type, Type genericType,
            Annotation[] annotations, MediaType mediaType,
            MultivaluedMap<String, String> httpHeaders, InputStream entityStream)
            throws IOException, WebApplicationException {
        ResteasyReactiveRequestContext request = CurrentRequestManager.get();
        JqMapper effective = MapperResolver.resolve(
                request != null ? request.getProviders() : null,
                mapper, JqValue.class, mediaType);
        if (!customizations.isEmpty()) {
            effective = customizations.deserialize(effective, JqValue.class,
                    request != null ? request.getResteasyReactiveResourceInfo() : null);
        }
        return parseStrict(JqMappedMessageBodyReader.readAllBytes(entityStream), mediaType,
                type, effective);
    }

    private JqValue parseStrict(byte[] bytes, MediaType mediaType, Class<JqValue> type,
            JqMapper effective) {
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
        JqValue parsed;
        try {
            parsed = effective != null
                    ? JqValues.parseStrict(bytes, effective.strictParseOptions())
                    : JqValues.parseStrict(bytes);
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
