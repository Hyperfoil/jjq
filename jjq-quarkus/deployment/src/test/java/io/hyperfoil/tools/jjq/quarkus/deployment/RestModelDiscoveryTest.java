package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;
import org.jboss.jandex.Index;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Response;

/**
 * Pure-Jandex unit tests for {@link RestModelDiscovery} and
 * {@link EndpointReport} in {@code quarkus.jjq.rest-replacement=true} mode
 * (issue #266).
 */
class RestModelDiscoveryTest {

    public record ServerBody(String id, NestedModel nested) {}
    public record NestedModel(int code) {}
    public record ListItem(String name) {}
    public record ArrayItem(long value) {}
    public record ClientBody(String label) {}
    public record ClientListItem(String key) {}
    public record ClientArrayItem(int rank) {}
    public record AnyValue(String detail) {}

    public static class AnyPojo {
        public String name;
        @JsonAnySetter
        public void put(String k, AnyValue v) {}
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = SubA.class, name = "a"),
            @JsonSubTypes.Type(value = SubB.class, name = "b")
    })
    public interface PolyBase {}
    public record SubA(String a) implements PolyBase {}
    public record SubB(int b) implements PolyBase {}

    @Path("/server")
    static class ServerResource {
        @POST
        @Path("/body")
        @Consumes("application/json")
        @Produces("application/json")
        public AnyPojo create(ServerBody in, @QueryParam("q") String q) {
            return null;
        }

        @POST
        @Path("/list")
        @Consumes("application/json")
        public String batch(List<ListItem> items) {
            return "ok";
        }

        @POST
        @Path("/array")
        @Consumes("application/json")
        public String array(ArrayItem[] items) {
            return "ok";
        }

        @POST
        @Path("/poly")
        @Consumes("application/json")
        @Produces("application/json")
        public PolyBase poly(PolyBase in) {
            return in;
        }

        @POST
        @Path("/raw")
        @Consumes("application/json")
        @Produces("application/json")
        public String raw(String in) {
            return in;
        }

        @GET
        @Path("/vertx")
        @Produces("application/json")
        public JsonObject vertx() {
            return null;
        }

        @GET
        @Path("/vertx-arr")
        @Produces("application/json")
        public JsonArray vertxArr() {
            return null;
        }

        @POST
        @Path("/stream")
        @Consumes("application/json")
        public Response stream(InputStream in) {
            return null;
        }

        @POST
        @Path("/jqvalue")
        @Consumes("application/json")
        @Produces("application/json")
        public JqValue jqValue(JqValue in) {
            return in;
        }

        @POST
        @Path("/scores")
        @Consumes("application/json")
        @Produces("application/json")
        public Map<String, Integer> scores(Map<String, Integer> in) {
            return in;
        }
    }

    @RegisterRestClient
    @Path("/remote")
    interface RemoteClient {
        @GET
        @Path("/one")
        @Produces("application/json")
        ClientBody getOne();

        @GET
        @Path("/list")
        @Produces("application/json")
        CompletableFuture<List<ClientListItem>> getList();

        @GET
        @Path("/arr")
        @Produces("application/json")
        ClientArrayItem[] getArray();
    }

    @Test
    void discoversServerClientAndTransitiveModelsExcludingCarriers() throws Exception {
        var index = Index.of(
                ServerResource.class, RemoteClient.class,
                ServerBody.class, NestedModel.class, ListItem.class, ArrayItem.class,
                ClientBody.class, ClientListItem.class, ClientArrayItem.class,
                AnyPojo.class, AnyValue.class,
                PolyBase.class, SubA.class, SubB.class);

        RestModelDiscovery.Result res = RestModelDiscovery.discover(index);

        // Server request + client response read targets feed direct readers.
        assertTrue(res.readBodyTypes().contains(ServerBody.class.getName()));
        assertTrue(res.readBodyTypes().contains(ListItem.class.getName()));
        assertTrue(res.readBodyTypes().contains(ArrayItem.class.getName()));
        assertTrue(res.readBodyTypes().contains(ClientBody.class.getName()));
        assertTrue(res.readBodyTypes().contains(ClientListItem.class.getName()));
        assertTrue(res.readBodyTypes().contains(ClientArrayItem.class.getName()));

        assertTrue(res.readListElementTypes().contains(ListItem.class.getName()));
        assertTrue(res.readListElementTypes().contains(ClientListItem.class.getName()));
        assertTrue(res.readArrayElementTypes().contains(ArrayItem.class.getName()));
        assertTrue(res.readArrayElementTypes().contains(ClientArrayItem.class.getName()));

        // Interfaces (PolyBase) and excluded carriers are never direct-reader candidates.
        assertFalse(res.readBodyTypes().contains(PolyBase.class.getName()));
        assertFalse(res.readBodyTypes().contains(String.class.getName()));
        assertFalse(res.readBodyTypes().contains(InputStream.class.getName()));
        assertFalse(res.readBodyTypes().contains(JqValue.class.getName()));

        // Transitive closure includes nested fields, typed @JsonAnySetter values, and @JsonSubTypes.
        assertTrue(res.allModelTypes().contains(NestedModel.class.getName()));
        assertTrue(res.allModelTypes().contains(AnyPojo.class.getName()));
        assertTrue(res.allModelTypes().contains(AnyValue.class.getName()));
        assertTrue(res.allModelTypes().contains(PolyBase.class.getName()));
        assertTrue(res.allModelTypes().contains(SubA.class.getName()));
        assertTrue(res.allModelTypes().contains(SubB.class.getName()));

        // Excluded carriers never enter allModelTypes.
        assertFalse(res.allModelTypes().contains(String.class.getName()));
        assertFalse(res.allModelTypes().contains(JsonObject.class.getName()));
        assertFalse(res.allModelTypes().contains(JsonArray.class.getName()));
        assertFalse(res.allModelTypes().contains(InputStream.class.getName()));
        assertFalse(res.allModelTypes().contains(JqValue.class.getName()));
        assertFalse(res.allModelTypes().contains(Response.class.getName()));
    }

    @Test
    void endpointReportInReplacementModeServesPlainModelsAndSkipsVertxAndRawCarriers() throws Exception {
        var index = Index.of(ServerResource.class, ServerBody.class, AnyPojo.class);
        List<EndpointReport.Entry> entries = EndpointReport.endpointReportEntries(index, true);

        var bodyIn = entries.stream()
                .filter(e -> e.path().equals("/server/body") && e.direction() == EndpointReport.Direction.IN)
                .findFirst().orElseThrow();
        assertEquals(EndpointReport.Verdict.SERVED, bodyIn.verdict());
        assertEquals("rest-replacement", bodyIn.reason());

        var scoresIn = entries.stream()
                .filter(e -> e.path().equals("/server/scores") && e.direction() == EndpointReport.Direction.IN)
                .findFirst().orElseThrow();
        assertEquals(EndpointReport.Verdict.SERVED, scoresIn.verdict());
        assertEquals("rest-replacement", scoresIn.reason());

        var rawIn = entries.stream()
                .filter(e -> e.path().equals("/server/raw") && e.direction() == EndpointReport.Direction.IN)
                .findFirst().orElseThrow();
        assertEquals(EndpointReport.Verdict.SKIPPED, rawIn.verdict());

        var vertxOut = entries.stream()
                .filter(e -> e.path().equals("/server/vertx") && e.direction() == EndpointReport.Direction.OUT)
                .findFirst().orElseThrow();
        assertEquals(EndpointReport.Verdict.SKIPPED, vertxOut.verdict());

        var jqOut = entries.stream()
                .filter(e -> e.path().equals("/server/jqvalue") && e.direction() == EndpointReport.Direction.OUT)
                .findFirst().orElseThrow();
        assertEquals(EndpointReport.Verdict.SERVED, jqOut.verdict());
        assertEquals("jqvalue-passthrough", jqOut.reason());
    }
}
