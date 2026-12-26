package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.CharsetSupport;
import io.hyperfoil.tools.jjq.jakarta.MediaTypeSupport;
import io.hyperfoil.tools.jjq.jsonb.JjqJsonb;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.quarkus.arc.ClientProxy;
import jakarta.inject.Inject;
import jakarta.json.bind.Jsonb;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.resteasy.reactive.client.impl.RestClientRequestContext;
import org.jboss.resteasy.reactive.client.spi.ClientMessageBodyWriter;
import org.jboss.resteasy.reactive.common.providers.serialisers.JsonMessageBodyWriterUtil;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.nio.charset.Charset;

/**
 * Quarkus REST Client {@link ClientMessageBodyWriter} for
 * {@code quarkus-rest-client-jsonb} backed by {@link JjqJsonb}.
 *
 * <p>Registered explicitly by the extension with {@code RuntimeType.CLIENT}
 * (without {@code @Provider} or {@code @Singleton} auto-discovery so server-only
 * applications never load REST client SPI classes). Serializes request bodies
 * directly through a pooled {@link ByteOutput} via
 * {@link JjqJsonb#writeToBuffer(Object, Type, ByteOutput, Charset, boolean)}.</p>
 */
@Produces({MediaType.APPLICATION_JSON, "text/json",
        "application/x-ndjson", "application/stream+json"})
public class JjqJsonbClientMessageBodyWriter implements ClientMessageBodyWriter<Object> {

    private final Jsonb jsonb;
    private final JjqJsonb jjqJsonb;

    /**
     * Creates the client writer bound to the application's CDI {@link Jsonb}.
     *
     * @param jsonb the CDI-managed JSON-B instance
     */
    @Inject
    public JjqJsonbClientMessageBodyWriter(Jsonb jsonb) {
        this.jsonb = jsonb;
        Object unwrapped = ClientProxy.unwrap(jsonb);
        this.jjqJsonb = unwrapped instanceof JjqJsonb j ? j : null;
    }

    @Override
    public boolean isWriteable(Class<?> type, Type genericType, Annotation[] annotations,
            MediaType mediaType) {
        return true;
    }

    @Override
    public void writeTo(Object o, Class<?> type, Type genericType, Annotation[] annotations,
            MediaType mediaType, MultivaluedMap<String, Object> httpHeaders,
            OutputStream entityStream) throws IOException, WebApplicationException {
        writeTo(o, type, genericType, annotations, mediaType, httpHeaders, entityStream, null);
    }

    @Override
    public void writeTo(Object o, Class<?> type, Type genericType, Annotation[] annotations,
            MediaType mediaType, MultivaluedMap<String, Object> httpHeaders,
            OutputStream entityStream, RestClientRequestContext context)
            throws IOException, WebApplicationException {
        JsonMessageBodyWriterUtil.setContentTypeIfNecessary(httpHeaders);
        Charset charset = CharsetSupport.charset(mediaType);
        if (o instanceof String s) {
            entityStream.write(s.getBytes(charset));
            return;
        }
        Type effectiveType = genericType != null ? genericType : type;
        if (jjqJsonb != null) {
            boolean compact = MediaTypeSupport.isLineDelimited(mediaType);
            ByteOutput out = JqValues.acquireByteBuffer();
            try {
                jjqJsonb.writeToBuffer(o, effectiveType, out, charset, compact);
            } catch (Throwable t) {
                JqValues.discardByteBuffer(out);
                throw t;
            }
            JqValues.writeByteBuffer(out, entityStream);
            return;
        }
        if (effectiveType != null) {
            jsonb.toJson(o, effectiveType, entityStream);
        } else {
            jsonb.toJson(o, entityStream);
        }
    }
}
