package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.CharsetSupport;
import io.hyperfoil.tools.jjq.jakarta.MapperResolver;
import io.hyperfoil.tools.jjq.jakarta.MediaTypeSupport;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.BytOutput;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.PrettyPrintOptions;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.resteasy.reactive.server.core.CurrentRequestManager;
import org.jboss.resteasy.reactive.server.core.ResteasyReactiveRequestContext;
import org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo;
import org.jboss.resteasy.reactive.server.spi.ServerMessageBodyWriter;
import org.jboss.resteasy.reactive.server.spi.ServerRequestContext;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;

/**
 * Quarkus REST {@link ServerMessageBodyWriter} for raw {@link JqValue}
 * responses: serializes into jjq's thread-local {@link BytOutput} and
 * finishes directly on Vert.x with a single copy into a pooled direct
 * Netty {@code ByteBuf} and automatic {@code content-length} (no
 * {@code VertxOutputStream}, no chunked transfer framing).
 */
@Singleton
@Produces({MediaType.APPLICATION_JSON, "text/json",
        "application/x-ndjson", "application/stream+json"})
public class JjqValueServerMessageBodyWriter implements ServerMessageBodyWriter<JqValue> {

    private final JqMapper mapper;
    private final JjqServerCustomization customizations;

    /**
     * Creates a standalone writer with compact output (unit tests).
     */
    public JjqValueServerMessageBodyWriter() {
        this(null, java.util.List.of());
    }

    /**
     * Creates the writer bound to the application mapper so
     * {@code quarkus.jjq.pretty-print} applies to raw {@link JqValue}
     * responses too (issue #295).
     *
     * @param mapper         the CDI-managed {@link JqMapper}
     * @param customizations the custom endpoint registries
     */
    @Inject
    public JjqValueServerMessageBodyWriter(JqMapper mapper,
            Instance<JjqCustomizationRegistry> customizations) {
        this(mapper, JjqRegistries.list(customizations));
    }

    /**
     * Creates a writer bound to the given mapper with no custom endpoint
     * registries.
     *
     * @param mapper the mapper supplying pretty-print settings
     */
    public JjqValueServerMessageBodyWriter(JqMapper mapper) {
        this(mapper, java.util.List.of());
    }

    JjqValueServerMessageBodyWriter(JqMapper mapper,
            Iterable<JjqCustomizationRegistry> customizations) {
        this.mapper = mapper;
        this.customizations = new JjqServerCustomization(customizations);
    }

    @Override
    public boolean isWriteable(Class<?> type, Type genericType,
            ResteasyReactiveResourceInfo resourceInfo, MediaType mediaType) {
        return JqValue.class.isAssignableFrom(type);
    }

    @Override
    public boolean isWriteable(Class<?> type, Type genericType,
            Annotation[] annotations, MediaType mediaType) {
        return JqValue.class.isAssignableFrom(type);
    }

    @Override
    public void writeResponse(JqValue value, Type genericType, ServerRequestContext context)
            throws WebApplicationException, IOException {
        if (value == null) {
            context.serverResponse().end();
            return;
        }
        MediaType responseMediaType = context.getResponseMediaType();
        java.nio.charset.Charset charset = CharsetSupport.charset(responseMediaType);
        boolean lineDelimited = MediaTypeSupport.isLineDelimited(responseMediaType);
        // Streaming items never consult formatting; skip resolver work too.
        JqMapper effective = null;
        if (!lineDelimited) {
            effective = MapperResolver.resolve(
                    context instanceof ResteasyReactiveRequestContext request
                            ? request.getProviders() : null,
                    mapper, JqValue.class, responseMediaType);
            if (!customizations.isEmpty()) {
                effective = customizations.serialize(effective, JqValue.class,
                        context.getResteasyReactiveResourceInfo());
            }
        }
        // Pre-sized acquisition (#272): pooled + reserved when the estimate
        // fits retention, exact-size unpooled when it exceeds the cap (a
        // pooled buffer would grow past retention, be discarded on release,
        // and re-pay the full doubling chain on every large response).
        BytOutput out = JqValues.acquireByteBufferFor(value.estimatedSizeInBytes());
        try {
            if (lineDelimited) {
                String json = JqValues.serialize(value);
                if (CharsetSupport.isUtf8(charset)) out.writeUTF8(json);
                else out.writeBytes(json.getBytes(charset));
            } else if (!CharsetSupport.isUtf8(charset)) {
                String json = effective != null && effective.isPrettyPrint()
                        ? JqValues.toPrettyJsonString(value, PrettyPrintOptions.JACKSON)
                        : JqValues.serialize(value);
                out.writeBytes(json.getBytes(charset));
            } else if (effective != null && effective.isPrettyPrint()) {
                out.writeUTF8(JqValues.toPrettyJsonString(value, PrettyPrintOptions.JACKSON));
            } else {
                value.appendToBytes(out);
            }
        } catch (Throwable t) {
            JqValues.discardByteBuffer(out);
            throw t;
        }
        JjqVertxBuffers.endResponse(out, context);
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
        ResteasyReactiveRequestContext request = CurrentRequestManager.get();
        JqMapper effective = MapperResolver.resolve(
                request != null ? request.getProviders() : null,
                mapper, JqValue.class, mediaType);
        if (!customizations.isEmpty()) {
            effective = customizations.serialize(effective, JqValue.class,
                    request != null ? request.getResteasyReactiveResourceInfo() : null);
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
