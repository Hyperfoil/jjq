package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.JqBadRequestException;
import io.hyperfoil.tools.jjq.jsonb.JjqJsonb;
import io.hyperfoil.tools.jjq.jsonb.JjqJsonbBuilder;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import jakarta.json.bind.JsonbConfig;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.resteasy.reactive.server.spi.ServerHttpResponse;
import org.jboss.resteasy.reactive.server.spi.ServerRequestContext;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for pre-0.3.1 Quarkus runtime provider fixes:
 * {@link JjqJsonbServerMessageBodyReader}, {@link JjqJsonbServerMessageBodyWriter},
 * {@link JjqJsonbClientMessageBodyReader}, {@link JjqJsonbClientMessageBodyWriter},
 * {@link JjqValueServerMessageBodyReader}, and {@link JjqValueClientMessageBodyReader}.
 */
class JjqJsonbProvidersPreReleaseTest {

    public static class Item {
        public String name;
        public int count;

        public Item() {}

        public Item(String name, int count) {
            this.name = name;
            this.count = count;
        }
    }

    private static final Type LIST_OF_ITEM = new ParameterizedType() {
        @Override public Type[] getActualTypeArguments() { return new Type[]{Item.class}; }
        @Override public Type getRawType() { return List.class; }
        @Override public Type getOwnerType() { return null; }
    };

    private static final Type OPTIONAL_OF_ITEM = new ParameterizedType() {
        @Override public Type[] getActualTypeArguments() { return new Type[]{Item.class}; }
        @Override public Type getRawType() { return Optional.class; }
        @Override public Type getOwnerType() { return null; }
    };

    private static final MediaType JSON_LATIN1 = new MediaType(
            "application", "json", Map.of("charset", "ISO-8859-1"));
    private static final MediaType NDJSON = new MediaType("application", "x-ndjson");

    private static ServerRequestContext capturingResponseContext(MediaType responseMediaType,
            byte[][] captured) {
        ClassLoader loader = JjqJsonbProvidersPreReleaseTest.class.getClassLoader();
        ServerHttpResponse response = (ServerHttpResponse) Proxy.newProxyInstance(loader,
                new Class<?>[]{ServerHttpResponse.class}, (proxy, method, args) -> {
                    if ("end".equals(method.getName()) && args != null && args.length == 1
                            && args[0] instanceof byte[] body) {
                        captured[0] = body;
                        return null;
                    }
                    return proxy;
                });
        return (ServerRequestContext) Proxy.newProxyInstance(loader,
                new Class<?>[]{ServerRequestContext.class}, (proxy, method, args) -> {
                    if ("getResponseMediaType".equals(method.getName())) {
                        return responseMediaType;
                    }
                    return response;
                });
    }

    private static ServerRequestContext requestContextWithBody(byte[] body, MediaType headerMediaType) {
        ClassLoader loader = JjqJsonbProvidersPreReleaseTest.class.getClassLoader();
        HttpHeaders headers = (HttpHeaders) Proxy.newProxyInstance(loader,
                new Class<?>[]{HttpHeaders.class}, (proxy, method, args) -> {
                    if ("getMediaType".equals(method.getName())) {
                        return headerMediaType;
                    }
                    return null;
                });
        return (ServerRequestContext) Proxy.newProxyInstance(loader,
                new Class<?>[]{ServerRequestContext.class}, (proxy, method, args) -> {
                    return switch (method.getName()) {
                        case "getInputStream" -> new ByteArrayInputStream(body);
                        case "getRequestHeaders" -> headers;
                        case "getResteasyReactiveResourceInfo" -> null;
                        default -> null;
                    };
                });
    }

    @Test
    void jsonbServerWriterHonorsCharsetAndCompactNdjson() throws Exception {
        try (JjqJsonb pretty = (JjqJsonb) new JjqJsonbBuilder()
                .withConfig(new JsonbConfig().withFormatting(true)).build()) {
            JjqJsonbServerMessageBodyWriter writer = new JjqJsonbServerMessageBodyWriter(pretty);

            byte[][] captured = new byte[1][];
            writer.writeResponse(new Item("caf\u00e9", 2), Item.class,
                    capturingResponseContext(JSON_LATIN1, captured));
            String latin1 = new String(captured[0], StandardCharsets.ISO_8859_1);
            assertTrue(latin1.contains("caf\u00e9"), latin1);
            assertTrue(latin1.contains("\n"), latin1);

            captured[0] = null;
            writer.writeResponse(new Item("Ada", 1), Item.class,
                    capturingResponseContext(NDJSON, captured));
            String ndjson = new String(captured[0], StandardCharsets.UTF_8);
            assertFalse(ndjson.contains("\n"), "NDJSON must suppress pretty-printing: " + ndjson);
            assertEquals("{\"count\":1,\"name\":\"Ada\"}", ndjson);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void jsonbServerReaderHonorsCharsetBlankOptionalAndGenericType() throws Exception {
        try (JjqJsonb jsonb = (JjqJsonb) new JjqJsonbBuilder()
                .withConfig(new JsonbConfig().withEncoding("UTF-16")).build()) {
            JjqJsonbServerMessageBodyReader reader = new JjqJsonbServerMessageBodyReader(jsonb);

            // Request Content-Type charset wins without double decoding
            byte[] latin1 = "{\"name\":\"caf\u00e9\",\"count\":4}".getBytes(StandardCharsets.ISO_8859_1);
            Item decoded = (Item) reader.readFrom((Class) Item.class, Item.class,
                    MediaType.APPLICATION_JSON_TYPE,
                    requestContextWithBody(latin1, JSON_LATIN1));
            assertEquals("caf\u00e9", decoded.name);
            assertEquals(4, decoded.count);

            // Whitespace-only body for Optional<Item> -> Optional.empty()
            Object blankOpt = reader.readFrom((Class) Optional.class, OPTIONAL_OF_ITEM,
                    MediaType.APPLICATION_JSON_TYPE,
                    requestContextWithBody("  \r\n\t ".getBytes(StandardCharsets.UTF_8),
                            MediaType.APPLICATION_JSON_TYPE));
            assertEquals(Optional.empty(), blankOpt);

            // Declared genericType List<Item>
            byte[] listJson = "[{\"name\":\"a\",\"count\":1}]".getBytes(StandardCharsets.UTF_8);
            List<Item> list = (List<Item>) reader.readFrom((Class) List.class, LIST_OF_ITEM,
                    MediaType.APPLICATION_JSON_TYPE,
                    requestContextWithBody(listJson, MediaType.APPLICATION_JSON_TYPE));
            assertEquals(1, list.size());
            assertEquals("a", list.get(0).name);

            // Malformed JSON -> HTTP 400
            WebApplicationException bad = assertThrows(WebApplicationException.class,
                    () -> reader.readFrom((Class) Item.class, Item.class,
                            MediaType.APPLICATION_JSON_TYPE,
                            requestContextWithBody("{bad".getBytes(StandardCharsets.UTF_8),
                                    MediaType.APPLICATION_JSON_TYPE)));
            assertEquals(400, bad.getResponse().getStatus());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void jsonbClientReaderAndWriterHandleGenericTypesCharsetNdjsonBlankAndErrors() throws Exception {
        try (JjqJsonb pretty = (JjqJsonb) new JjqJsonbBuilder()
                .withConfig(new JsonbConfig().withFormatting(true)).build()) {
            JjqJsonbClientMessageBodyWriter writer = new JjqJsonbClientMessageBodyWriter(pretty);
            JjqJsonbClientMessageBodyReader reader = new JjqJsonbClientMessageBodyReader(pretty);

            // Compact NDJSON write
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();
            writer.writeTo(new Item("Ada", 5), Item.class, Item.class, null, NDJSON, headers, baos);
            assertEquals("{\"count\":5,\"name\":\"Ada\"}", baos.toString(StandardCharsets.UTF_8));

            // Latin-1 write + read round-trip
            baos.reset();
            writer.writeTo(new Item("caf\u00e9", 6), Item.class, Item.class, null, JSON_LATIN1,
                    new MultivaluedHashMap<>(), baos);
            Item roundTrip = (Item) reader.readFrom((Class) Item.class, Item.class, null,
                    JSON_LATIN1, new MultivaluedHashMap<>(),
                    new ByteArrayInputStream(baos.toByteArray()));
            assertEquals("caf\u00e9", roundTrip.name);
            assertEquals(6, roundTrip.count);

            // Raw String pass-through
            baos.reset();
            writer.writeTo("{\"raw\":true}", String.class, String.class, null,
                    MediaType.APPLICATION_JSON_TYPE, new MultivaluedHashMap<>(), baos);
            assertEquals("{\"raw\":true}", baos.toString(StandardCharsets.UTF_8));

            // Generic List<Item> read
            List<Item> items = (List<Item>) reader.readFrom((Class) List.class, LIST_OF_ITEM, null,
                    MediaType.APPLICATION_JSON_TYPE, new MultivaluedHashMap<>(),
                    new ByteArrayInputStream("[{\"name\":\"x\",\"count\":9}]".getBytes(StandardCharsets.UTF_8)));
            assertEquals(1, items.size());
            assertEquals("x", items.get(0).name);

            // Blank body for Optional<Item>
            Object emptyOpt = reader.readFrom((Class) Optional.class, OPTIONAL_OF_ITEM, null,
                    MediaType.APPLICATION_JSON_TYPE, new MultivaluedHashMap<>(),
                    new ByteArrayInputStream("  \n ".getBytes(StandardCharsets.UTF_8)));
            assertEquals(Optional.empty(), emptyOpt);

            // Malformed JSON -> ProcessingException
            assertThrows(ProcessingException.class, () -> reader.readFrom((Class) Item.class,
                    Item.class, null, MediaType.APPLICATION_JSON_TYPE, new MultivaluedHashMap<>(),
                    new ByteArrayInputStream("{bad".getBytes(StandardCharsets.UTF_8))));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void valueServerAndClientReadersValidateSubtypeAndCharset() throws Exception {
        JjqValueServerMessageBodyReader serverReader = new JjqValueServerMessageBodyReader();
        JjqValueClientMessageBodyReader clientReader = new JjqValueClientMessageBodyReader();

        // Server: honors request header charset
        byte[] latin1 = "{\"msg\":\"caf\u00e9\"}".getBytes(StandardCharsets.ISO_8859_1);
        JqValue parsed = serverReader.readFrom((Class) JqObject.class, JqObject.class,
                MediaType.APPLICATION_JSON_TYPE, requestContextWithBody(latin1, JSON_LATIN1));
        assertInstanceOf(JqObject.class, parsed);
        assertEquals("caf\u00e9", ((JqObject) parsed).get("msg").stringValue());

        // Server: subtype mismatch -> JqBadRequestException (HTTP 400)
        assertThrows(JqBadRequestException.class, () -> serverReader.readFrom(
                (Class) JqObject.class, JqObject.class, MediaType.APPLICATION_JSON_TYPE,
                requestContextWithBody("[1,2]".getBytes(StandardCharsets.UTF_8),
                        MediaType.APPLICATION_JSON_TYPE)));
        assertThrows(JqBadRequestException.class, () -> serverReader.readFrom(
                (Class) JqArray.class, JqArray.class, MediaType.APPLICATION_JSON_TYPE,
                requestContextWithBody("{\"a\":1}".getBytes(StandardCharsets.UTF_8),
                        MediaType.APPLICATION_JSON_TYPE)));

        // Client: subtype mismatch -> ProcessingException
        assertThrows(ProcessingException.class, () -> clientReader.readFrom(
                (Class) JqObject.class, JqObject.class, null, MediaType.APPLICATION_JSON_TYPE,
                new MultivaluedHashMap<>(),
                new ByteArrayInputStream("[1,2]".getBytes(StandardCharsets.UTF_8))));
        assertThrows(ProcessingException.class, () -> clientReader.readFrom(
                (Class) JqArray.class, JqArray.class, null, MediaType.APPLICATION_JSON_TYPE,
                new MultivaluedHashMap<>(),
                new ByteArrayInputStream("{\"a\":1}".getBytes(StandardCharsets.UTF_8))));
    }
}
