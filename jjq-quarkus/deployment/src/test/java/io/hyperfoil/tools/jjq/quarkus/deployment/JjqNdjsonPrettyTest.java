package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.List;

import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.quarkus.test.Greeting;
import io.hyperfoil.tools.jjq.quarkus.test.Greeting_JqMapping;
import io.hyperfoil.tools.jjq.quarkus.test.NdjsonResource;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.quarkus.rest.client.reactive.QuarkusRestClientBuilder;
import io.quarkus.test.QuarkusExtensionTest;
import io.restassured.RestAssured;
import io.smallrye.mutiny.Multi;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/**
 * Line-delimited formats must stay compact even when
 * {@code quarkus.jjq.pretty-print=true} (issue #296 review), and the same
 * holds for SSE and raw {@link JqValue} streams.
 */
class JjqNdjsonPrettyTest {

    @Path("/ndjson")
    @RegisterRestClient
    public interface NdjsonApi {
        @GET
        @Produces("application/x-ndjson")
        Multi<Greeting> ndjson();

        @GET
        @Path("/stream")
        @Produces("application/stream+json")
        Multi<Greeting> stream();

        @GET
        @Path("/sse")
        @Produces(MediaType.SERVER_SENT_EVENTS)
        Multi<Greeting> sse();

        @GET
        @Path("/jvalues")
        @Produces("application/x-ndjson")
        Multi<JqValue> jvalues();
    }

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(
                    Greeting.class, Greeting_JqMapping.class, NdjsonResource.class,
                    NdjsonApi.class))
            .overrideConfigKey("quarkus.jjq.pretty-print", "true");

    private NdjsonApi client() {
        return QuarkusRestClientBuilder.newBuilder()
                .baseUri(URI.create("http://localhost:" + RestAssured.port))
                .build(NdjsonApi.class);
    }

    @Test
    void serverNdjsonStaysCompact() {
        String body = given()
                .accept("application/x-ndjson")
                .when().get("/ndjson")
                .then().statusCode(200)
                .extract().asString();
        String[] lines = body.trim().split("\\n");
        assertEquals(2, lines.length, body);
        assertFalse(body.trim().startsWith("["), body);
        assertTrue(lines[0].contains("\"message\":\"a\""), body);
    }

    @Test
    void clientStreamsStayLineDelimited() {
        assertEquals(List.of(new Greeting("a", 1), new Greeting("b", 2)),
                client().ndjson().collect().asList().await().indefinitely());
        assertEquals(List.of(new Greeting("c", 3), new Greeting("d", 4)),
                client().stream().collect().asList().await().indefinitely());
    }

    @Test
    void clientSseStillSplitsEvents() {
        assertEquals(List.of(new Greeting("e", 5), new Greeting("f", 6)),
                client().sse().collect().asList().await().indefinitely());
    }

    @Test
    void rawJqValueStreamsStayLineDelimited() {
        String body = given()
                .accept("application/x-ndjson")
                .when().get("/ndjson/jvalues")
                .then().statusCode(200)
                .extract().asString();
        assertEquals(2, body.trim().split("\\n").length, body);
        List<JqValue> values = client().jvalues().collect().asList().await().indefinitely();
        assertEquals(2, values.size());
    }
}
