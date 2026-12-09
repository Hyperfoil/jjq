package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import com.fasterxml.jackson.annotation.JsonProperty;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/**
 * Verifies explicit opt-out ({@code quarkus.jjq.rest-replacement=false}):
 * non-{@code @JqMapped} models remain declined by the REST providers and do
 * not get build-time direct readers (issues #266, #282).
 */
class JjqRestReplacementDisabledTest {

    public record UnmappedItem(@JsonProperty("item-id") String id, int count) {}

    @Path("/replacement-disabled")
    public static class DisabledResource {
        @POST
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public UnmappedItem echo(UnmappedItem item) {
            return item;
        }
    }

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(
                    UnmappedItem.class, DisabledResource.class))
            .overrideConfigKey("quarkus.jjq.rest-replacement", "false");

    @Inject
    JqMapper mapper;

    @Test
    void unmappedModelIsDeclinedWhenRestReplacementIsOptedOut() {
        assertNull(mapper.directReaderFor(UnmappedItem.class));
        given()
                .contentType("application/json")
                .body("{\"item-id\":\"x\",\"count\":1}")
                .when().post("/replacement-disabled")
                .then()
                .statusCode(415);
    }
}
