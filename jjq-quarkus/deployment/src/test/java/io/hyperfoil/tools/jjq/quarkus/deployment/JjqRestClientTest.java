package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.List;
import java.util.Map;

import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.quarkus.test.Greeting;
import io.hyperfoil.tools.jjq.quarkus.test.Greeting_JqMapping;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.quarkus.rest.client.reactive.QuarkusRestClientBuilder;
import io.smallrye.mutiny.Multi;
import io.quarkus.test.QuarkusExtensionTest;
import io.restassured.RestAssured;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/**
 * Extension integration test for Quarkus REST Client providers (issue #266):
 * {@code RuntimeType.CLIENT} readers and writers handle {@code @JqMapped}
 * models, homogeneous collections, and raw {@link JqValue} bodies without
 * falling back to {@code toString()} or server-side 400 exceptions.
 */
class JjqRestClientTest {

    @Path("/client-test")
    public static class ClientTestResource {

        @GET
        @Path("/item")
        @Produces(MediaType.APPLICATION_JSON)
        public Greeting getItem() {
            return new Greeting("hello", 3);
        }

        @POST
        @Path("/raw-body")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.TEXT_PLAIN)
        public String rawBody(String body) {
            return body;
        }

        @POST
        @Path("/echo")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public Greeting echo(Greeting greeting) {
            return greeting;
        }

        @POST
        @Path("/batch")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public List<Greeting> batch(List<Greeting> greetings) {
            return greetings;
        }

        @POST
        @Path("/map")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public Map<String, Greeting> map(Map<String, Greeting> greetings) {
            return greetings;
        }

        @POST
        @Path("/array")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public Greeting[] array(Greeting[] greetings) {
            return greetings;
        }

        @POST
        @Path("/jvalue")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public JqValue echoValue(JqValue value) {
            return value;
        }

        @GET
        @Path("/malformed")
        @Produces(MediaType.APPLICATION_JSON)
        public Response malformed() {
            return Response.ok("{bad", MediaType.APPLICATION_JSON).build();
        }

        @GET
        @Path("/null-json")
        @Produces(MediaType.APPLICATION_JSON)
        public Response nullJson() {
            return Response.ok("null", MediaType.APPLICATION_JSON).build();
        }

        @GET
        @Path("/ndjson")
        @Produces("application/x-ndjson")
        public Multi<Greeting> ndjson() {
            return Multi.createFrom().items(new Greeting("a", 1), new Greeting("b", 2));
        }

        @GET
        @Path("/stream-json")
        @Produces("application/stream+json")
        public Multi<Greeting> streamJson() {
            return Multi.createFrom().items(new Greeting("c", 3), new Greeting("d", 4));
        }
    }

    @Path("/client-test")
    @RegisterRestClient
    public interface ClientTestApi {

        @GET
        @Path("/item")
        @Produces(MediaType.APPLICATION_JSON)
        Greeting getItem();

        @POST
        @Path("/raw-body")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.TEXT_PLAIN)
        String sendRaw(Greeting greeting);

        @POST
        @Path("/echo")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        Greeting echo(Greeting greeting);

        @POST
        @Path("/batch")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        List<Greeting> batch(List<Greeting> greetings);

        @POST
        @Path("/map")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        Map<String, Greeting> map(Map<String, Greeting> greetings);

        @POST
        @Path("/array")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        Greeting[] array(Greeting[] greetings);

        @POST
        @Path("/jvalue")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        JqValue echoValue(JqValue value);

        @GET
        @Path("/malformed")
        @Produces(MediaType.APPLICATION_JSON)
        Greeting getMalformed();

        @GET
        @Path("/null-json")
        @Produces(MediaType.APPLICATION_JSON)
        Greeting getNull();

        @GET
        @Path("/ndjson")
        @Produces("application/x-ndjson")
        Multi<Greeting> ndjson();

        @GET
        @Path("/stream-json")
        @Produces("application/stream+json")
        Multi<Greeting> streamJson();
    }

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(
                    Greeting.class, Greeting_JqMapping.class,
                    ClientTestResource.class, ClientTestApi.class));

    private ClientTestApi client() {
        return QuarkusRestClientBuilder.newBuilder()
                .baseUri(URI.create("http://localhost:" + RestAssured.port))
                .build(ClientTestApi.class);
    }

    @Test
    void clientGetMappedRecord() {
        assertEquals(new Greeting("hello", 3), client().getItem());
    }

    @Test
    void clientPostMappedRecordSendsJsonNotToString() {
        String sent = client().sendRaw(new Greeting("hello", 3));
        assertEquals("{\"message\":\"hello\",\"count\":3}", sent);
        assertFalse(sent.startsWith("Greeting["), "client writer must serialize JSON, not toString()");
    }

    @Test
    void clientPostMappedRecordRoundTrip() {
        Greeting in = new Greeting("round-trip", 7);
        assertEquals(in, client().echo(in));
    }

    @Test
    void clientPostMappedListRoundTrip() {
        List<Greeting> in = List.of(new Greeting("a", 1), new Greeting("b", 2));
        assertEquals(in, client().batch(in));
    }

    @Test
    void clientPostMappedMapAndArrayRoundTrip() {
        Map<String, Greeting> map = Map.of("first", new Greeting("one", 1));
        assertEquals(map, client().map(map));
        Greeting[] arr = new Greeting[] { new Greeting("x", 10), new Greeting("y", 20) };
        Greeting[] out = client().array(arr);
        assertEquals(2, out.length);
        assertEquals(arr[0], out[0]);
        assertEquals(arr[1], out[1]);
    }

    @Test
    void clientPostJqValueRoundTrip() {
        JqValue in = JqValues.parse("{\"k\":[1,2],\"ok\":true}");
        assertEquals(in, client().echoValue(in));
    }

    @Test
    void clientMalformedJsonDoesNotSurfaceServerBadRequest() {
        // MicroProfile REST Client unwraps ProcessingException when its cause
        // is a RuntimeException, surfacing the parse failure directly rather
        // than a server-side HTTP 400 JqBadRequestException.
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> client().getMalformed());
        assertTrue(ex.getMessage() != null && !ex.getMessage().isEmpty());

        // Jakarta Client / Response.readEntity preserves ProcessingException.
        try (var jaxrsClient = ClientBuilder.newClient()) {
            Response resp = jaxrsClient
                    .target("http://localhost:" + RestAssured.port + "/client-test/malformed")
                    .request(MediaType.APPLICATION_JSON)
                    .get();
            ProcessingException pe = assertThrows(ProcessingException.class,
                    () -> resp.readEntity(Greeting.class));
            assertTrue(pe.getCause() instanceof IllegalArgumentException,
                    "expected parse failure cause, got: " + pe);
        }
    }

    @Test
    void clientNullJsonBindsNull() {
        assertNull(client().getNull());
    }

    @Test
    void clientStreamsNdjsonItems() {
        List<Greeting> items = client().ndjson().collect().asList().await().indefinitely();
        assertEquals(List.of(new Greeting("a", 1), new Greeting("b", 2)), items);
    }

    @Test
    void clientStreamsStreamJsonItems() {
        List<Greeting> items = client().streamJson().collect().asList().await().indefinitely();
        assertEquals(List.of(new Greeting("c", 3), new Greeting("d", 4)), items);
    }

}
