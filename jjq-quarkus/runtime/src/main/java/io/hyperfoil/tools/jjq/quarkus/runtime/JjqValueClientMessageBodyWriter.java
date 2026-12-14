package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.jakarta.CharsetSupport;
import io.hyperfoil.tools.jjq.jakarta.MediaTypeSupport;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.PrettyPrintOptions;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.resteasy.reactive.client.impl.RestClientRequestContext;
import org.jboss.resteasy.reactive.client.spi.ClientMessageBodyWriter;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.util.List;

/**
 * Quarkus REST Client {@link ClientMessageBodyWriter} for raw {@link JqValue}
 * request bodies (issue #266). Registered as an explicit client bean; the
 * class is not a CDI auto-bean so server-only applications never load the
 * client SPI.
 */
@Produces({MediaType.APPLICATION_JSON, "text/json",
        "application/x-ndjson", "application/stream+json"})
public class JjqValueClientMessageBodyWriter implements ClientMessageBodyWriter<JqValue> {

    private final JjqClientMappers clientMappers;
    private final JjqCustomization customizations;

    /**
     * Creates a standalone writer with compact output (unit tests).
     */
    public JjqValueClientMessageBodyWriter() {
        this(null, List.of(), List.of());
    }

    /**
     * Creates the writer bound to the application mapper so
     * {@code quarkus.jjq.pretty-print} applies to raw {@link JqValue}
     * request bodies too (issue #295).
     *
     * @param mapper         the CDI-managed {@link JqMapper}
     * @param clientMappers  the per-client mapper registries
     * @param customizations the custom endpoint registries
     */
    @Inject
    public JjqValueClientMessageBodyWriter(JqMapper mapper,
            Instance<JjqClientMapperRegistry> clientMappers,
            Instance<JjqCustomizationRegistry> customizations) {
        this(mapper, JjqRegistries.list(clientMappers), JjqRegistries.list(customizations));
    }

    /**
     * Creates a writer bound to the given mapper with no custom registries.
     *
     * @param mapper the mapper supplying pretty-print settings
     */
    public JjqValueClientMessageBodyWriter(JqMapper mapper) {
        this(mapper, List.of(), List.of());
    }

    JjqValueClientMessageBodyWriter(JqMapper mapper,
            Iterable<JjqClientMapperRegistry> clientMappers,
            Iterable<JjqCustomizationRegistry> customizations) {
        this.clientMappers = new JjqClientMappers(mapper, clientMappers);
        this.customizations = new JjqCustomization(customizations);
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
        writeTo(value, type, genericType, annotations, mediaType, httpHeaders,
                entityStream, null);
    }

    @Override
    public void writeTo(JqValue value, Class<?> type, Type genericType,
            Annotation[] annotations, MediaType mediaType,
            MultivaluedMap<String, Object> httpHeaders, OutputStream entityStream,
            RestClientRequestContext context)
            throws IOException, WebApplicationException {
        if (value == null) {
            return;
        }
        java.nio.charset.Charset charset = CharsetSupport.charset(mediaType);
        if (MediaTypeSupport.isLineDelimited(mediaType)) {
            CharsetSupport.write(entityStream, JqValues.serialize(value), charset);
            return;
        }
        JqMapper effective = clientMappers.resolve(context, JqValue.class, mediaType);
        if (!customizations.isEmpty()) {
            effective = customizations.serialize(effective, JqValue.class,
                    context != null ? context.getInvokedMethod() : null);
        }
        if (effective != null && effective.isPrettyPrint()) {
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
