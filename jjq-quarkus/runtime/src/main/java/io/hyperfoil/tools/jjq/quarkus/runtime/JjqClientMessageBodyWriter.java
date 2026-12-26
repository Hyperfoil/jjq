package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.CharsetSupport;
import io.hyperfoil.tools.jjq.jakarta.MediaTypeSupport;
import io.hyperfoil.tools.jjq.jakarta.ViewSupport;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqValues;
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
 * Quarkus REST Client {@link ClientMessageBodyWriter} for {@code @JqMapped}
 * request bodies (issue #266).
 *
 * <p>Registered explicitly by the extension with {@code RuntimeType.CLIENT}
 * (deliberately without {@code @Provider} so server-side provider scanning
 * cannot pick it up as a competing writer) and without depending on server
 * SPI types so client-only applications stay free of {@code quarkus-rest}.</p>
 */
@Produces({MediaType.APPLICATION_JSON, "text/json",
        "application/x-ndjson", "application/stream+json"})
public class JjqClientMessageBodyWriter implements ClientMessageBodyWriter<Object> {

    private final ClassValue<Boolean> directWriteable = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return JjqRestReplacement.handlesWriteType(type, type, restReplacement, true);
        }
    };

    /**
     * Contention-free verdict cache for parameterized types (#271): flat
     * identity table per raw class, zero-alloc and zero-volatile-write on
     * the steady-state hit.
     */
    final RestTypeVerdictCache genericWriteable = new RestTypeVerdictCache() {
        @Override
        protected int compute(Class<?> type, Type genericType) {
            return JjqRestReplacement.handlesWriteType(type, genericType, restReplacement, true) ? 1 : 0;
        }
    };

    private final JqMapper mapper;
    private final boolean restReplacement;
    private final JjqClientMappers clientMappers;
    private final JjqCustomization customizations;

    /**
     * Creates the client writer bound to the application's shared mapper and
     * augmentation-resolved replacement mode.
     *
     * @param mapper the CDI-managed {@link JqMapper}
     * @param mode the resolved {@code quarkus.jjq.rest-replacement} mode
     */
    @Inject
    public JjqClientMessageBodyWriter(JqMapper mapper, JjqRestReplacementMode mode,
            Instance<JjqClientMapperRegistry> clientMappers,
            Instance<JjqCustomizationRegistry> customizations) {
        this(mapper, mode.enabled(), JjqRegistries.list(clientMappers),
                JjqRegistries.list(customizations));
    }

    /**
     * Creates the client writer bound to the given mapper in default
     * {@code @JqMapped}-only mode.
     *
     * @param mapper the {@link JqMapper}
     */
    public JjqClientMessageBodyWriter(JqMapper mapper) {
        this(mapper, false, List.of(), List.of());
    }

    JjqClientMessageBodyWriter(JqMapper mapper, boolean restReplacement) {
        this(mapper, restReplacement, List.of(), List.of());
    }

    JjqClientMessageBodyWriter(JqMapper mapper, boolean restReplacement,
            Iterable<JjqClientMapperRegistry> clientMappers,
            Iterable<JjqCustomizationRegistry> customizations) {
        this.mapper = mapper;
        this.restReplacement = restReplacement;
        this.clientMappers = new JjqClientMappers(mapper, clientMappers);
        this.customizations = new JjqCustomization(customizations);
    }

    @Override
    public boolean isWriteable(Class<?> type, Type genericType,
            Annotation[] annotations, MediaType mediaType) {
        // rest-replacement verdicts depend only on the raw type (#271).
        if (restReplacement || genericType == null || genericType == type) {
            return directWriteable.get(type);
        }
        return genericWriteable.get(type, genericType) != 0;
    }

    @Override
    public void writeTo(Object value, Class<?> type, Type genericType,
            Annotation[] annotations, MediaType mediaType,
            MultivaluedMap<String, Object> httpHeaders, OutputStream entityStream)
            throws IOException, WebApplicationException {
        writeTo(value, type, genericType, annotations, mediaType, httpHeaders,
                entityStream, null);
    }

    @Override
    public void writeTo(Object value, Class<?> type, Type genericType,
            Annotation[] annotations, MediaType mediaType,
            MultivaluedMap<String, Object> httpHeaders, OutputStream entityStream,
            RestClientRequestContext context)
            throws IOException, WebApplicationException {
        if (value == null) {
            return;
        }
        JqMapper base = clientMappers.resolve(context,
                value.getClass(), mediaType);
        base = customizations.serialize(base,
                genericType != null ? genericType : value.getClass(),
                context != null ? context.getInvokedMethod() : null);
        JqMapper effective = base.withView(ViewSupport.viewFrom(annotations, base));
        java.nio.charset.Charset charset = CharsetSupport.charset(mediaType);
        if (MediaTypeSupport.isLineDelimited(mediaType)) {
            entityStream.write(CharsetSupport.isUtf8(charset)
                    ? effective.toCompactJsonBytes(value)
                    : effective.toCompactJsonDocument(value).getBytes(charset));
            return;
        }
        if (!CharsetSupport.isUtf8(charset)) {
            entityStream.write(effective.toJson(value).getBytes(charset));
            return;
        }
        ByteOutput out = JqValues.acquireByteBuffer();
        try {
            JjqRestReplacement.serializeBody(effective, value, type, out, restReplacement);
        } catch (Throwable t) {
            JqValues.discardByteBuffer(out);
            throw t;
        }
        JqValues.writeByteBuffer(out, entityStream);
    }
}
