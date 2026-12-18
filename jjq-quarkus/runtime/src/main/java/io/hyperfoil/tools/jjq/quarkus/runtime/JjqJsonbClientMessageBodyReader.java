package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.CharsetSupport;
import io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyReader;
import io.hyperfoil.tools.jjq.jsonb.JjqJsonb;
import io.quarkus.arc.ClientProxy;
import jakarta.inject.Inject;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.resteasy.reactive.client.impl.RestClientRequestContext;
import org.jboss.resteasy.reactive.client.spi.ClientMessageBodyReader;
import org.jboss.resteasy.reactive.common.providers.serialisers.AbstractJsonMessageBodyReader;
import org.jboss.resteasy.reactive.common.util.StreamUtil;

import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.nio.charset.Charset;

/**
 * Quarkus REST Client {@link ClientMessageBodyReader} for
 * {@code quarkus-rest-client-jsonb} backed by {@link JjqJsonb}.
 *
 * <p>Registered explicitly by the extension with {@code RuntimeType.CLIENT}
 * (without {@code @Provider} or {@code @Singleton} auto-discovery so server-only
 * applications never load REST client SPI classes). Decodes response bodies
 * directly through {@link JjqJsonb#fromJsonBytes(byte[], int, int, Type, Charset, boolean)}
 * so build-time generated JSON-B direct readers decode without building an
 * intermediate tree.</p>
 */
@Consumes({MediaType.APPLICATION_JSON, "text/json",
        "application/x-ndjson", "application/stream+json"})
public class JjqJsonbClientMessageBodyReader extends AbstractJsonMessageBodyReader
        implements ClientMessageBodyReader<Object> {

    private final Jsonb jsonb;
    private final JjqJsonb jjqJsonb;

    /**
     * Creates the client reader bound to the application's CDI {@link Jsonb}.
     *
     * @param jsonb the CDI-managed JSON-B instance
     */
    @Inject
    public JjqJsonbClientMessageBodyReader(Jsonb jsonb) {
        this.jsonb = jsonb;
        Object unwrapped = ClientProxy.unwrap(jsonb);
        this.jjqJsonb = unwrapped instanceof JjqJsonb j ? j : null;
    }

    @Override
    public boolean isReadable(Class<?> type, Type genericType, Annotation[] annotations,
            MediaType mediaType) {
        return isReadable(mediaType, type);
    }

    @Override
    public Object readFrom(Class<Object> type, Type genericType, Annotation[] annotations,
            MediaType mediaType, MultivaluedMap<String, String> httpHeaders,
            InputStream entityStream) throws IOException, WebApplicationException {
        return readFrom(type, genericType, annotations, mediaType, httpHeaders, entityStream, null);
    }

    @Override
    public Object readFrom(Class<Object> type, Type genericType, Annotation[] annotations,
            MediaType mediaType, MultivaluedMap<String, String> httpHeaders,
            InputStream entityStream, RestClientRequestContext context)
            throws IOException, WebApplicationException {
        if (jjqJsonb == null) {
            if (StreamUtil.isEmpty(entityStream)) {
                return JqMappedMessageBodyReader.emptyBody(type);
            }
            try {
                return jsonb.fromJson(entityStream, genericType != null ? genericType : type);
            } catch (JsonbException e) {
                if (JjqJsonbServerMessageBodyReader.isEmptyInputException(e)) {
                    return JqMappedMessageBodyReader.emptyBody(type);
                }
                throw new ProcessingException("Invalid JSON response body", e);
            }
        }
        byte[] bytes = JqMappedMessageBodyReader.readAllBytes(entityStream);
        if (JjqJsonbServerMessageBodyReader.isBlankSlice(bytes, 0, bytes.length)) {
            return JqMappedMessageBodyReader.emptyBody(type);
        }
        Charset charset;
        try {
            charset = CharsetSupport.charset(mediaType);
        } catch (IllegalArgumentException e) {
            throw new ProcessingException("Invalid JSON response charset", e);
        }
        Type effectiveType = genericType != null ? genericType : type;
        try {
            return jjqJsonb.fromJsonBytes(bytes, 0, bytes.length, effectiveType, charset, false);
        } catch (JsonbException e) {
            if (JjqJsonbServerMessageBodyReader.isEmptyInputException(e)) {
                return JqMappedMessageBodyReader.emptyBody(type);
            }
            throw new ProcessingException("Invalid JSON response body", e);
        } catch (IllegalArgumentException e) {
            throw new ProcessingException("Invalid JSON response body", e);
        }
    }
}
