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
import org.jboss.resteasy.reactive.PartType;
import org.jboss.resteasy.reactive.RestForm;
import org.jboss.resteasy.reactive.RestStreamElementType;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import jakarta.json.bind.annotation.JsonbCreator;
import jakarta.json.bind.annotation.JsonbSubtype;
import jakarta.json.bind.annotation.JsonbTypeInfo;

import io.hyperfoil.tools.jjq.mapper.JqKey;
import io.hyperfoil.tools.jjq.mapper.JqKeys;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.smallrye.mutiny.Multi;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import jakarta.ws.rs.BeanParam;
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
    public record ClientRequest(String payload) {}
    public record ClientPart(String value) {}
    public record ClientListItem(String key) {}
    public record ClientArrayItem(int rank) {}
    public record AnyValue(String detail) {}
    public record SseModel(String detail) {}
    public record SseExplicit(int value) {}

    @Path("/sse")
    static class SseResource {
        @GET
        @Produces(jakarta.ws.rs.core.MediaType.SERVER_SENT_EVENTS)
        public Multi<SseModel> json() {
            return Multi.createFrom().items(new SseModel("x"));
        }

        @GET
        @Path("/explicit")
        @Produces(jakarta.ws.rs.core.MediaType.SERVER_SENT_EVENTS)
        @RestStreamElementType("application/json")
        public Multi<SseExplicit> explicit() {
            return Multi.createFrom().items(new SseExplicit(1));
        }

        @GET
        @Path("/text")
        @Produces(jakarta.ws.rs.core.MediaType.SERVER_SENT_EVENTS)
        @RestStreamElementType("text/plain")
        public Multi<String> text() {
            return Multi.createFrom().items("x");
        }
    }

    @Path("/sse")
    @RegisterRestClient
    interface SseClient {
        @GET
        @Produces(jakarta.ws.rs.core.MediaType.SERVER_SENT_EVENTS)
        Multi<SseModel> json();

        @GET
        @Path("/explicit")
        @Produces(jakarta.ws.rs.core.MediaType.SERVER_SENT_EVENTS)
        @RestStreamElementType("application/json")
        Multi<SseExplicit> explicit();
    }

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

    @JsonbTypeInfo(key = "type", value = {
            @JsonbSubtype(alias = "ja", type = JsonbSubA.class),
            @JsonbSubtype(alias = "jb", type = JsonbSubB.class)
    })
    public interface JsonbPolyBase {}
    public record JsonbSubA(String a) implements JsonbPolyBase {}
    public record JsonbSubB(int b) implements JsonbPolyBase {}

    public record JsonbCreatorPayload(String value) {}
    public static class JsonbCreatorModel {
        public String value;
        @JsonbCreator
        public static JsonbCreatorModel from(JsonbCreatorPayload payload) {
            JsonbCreatorModel model = new JsonbCreatorModel();
            model.value = payload.value();
            return model;
        }
    }

    @Path("/server")
    static class ServerResource {
        @POST
        @Path("/jsonb-poly")
        @Consumes("application/json")
        @Produces("application/json")
        public JsonbPolyBase jsonbPoly(JsonbPolyBase in) {
            return in;
        }

        @POST
        @Path("/jsonb-creator")
        @Consumes("application/json")
        public JsonbCreatorModel jsonbCreator(JsonbCreatorModel in) {
            return in;
        }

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

        @POST
        @Path("/send")
        @Consumes("application/json")
        @Produces("text/plain")
        String send(ClientRequest request);

        @POST
        @Path("/upload")
        @Consumes("multipart/form-data")
        String upload(@RestForm ClientPart part);
    }

    /** Programmatic MP client: no {@code @RegisterRestClient} required. */
    @Path("/programmatic")
    interface ProgrammaticClient {
        @GET
        @Produces("application/json")
        ClientBody get();
    }

    public record ServerResponse(String id) {}

    /** JAX-RS server resource declared as an implemented interface. */
    interface ServerApi {
        @POST
        @Consumes("application/json")
        ServerResponse create(ServerBody body);
    }

    @Path("/server-api")
    static class ServerApiImpl implements ServerApi {
        @Override
        public ServerResponse create(ServerBody body) {
            return null;
        }
    }

    public record MultipartPart(String value) {}

    public record SetterPart(String value) {}

    public record InheritedPart(String value) {}

    public record XmlPart(String value) {}

    public static class MultipartForm {
        @RestForm
        public MultipartPart part;
    }

    /** Parts carried by setter parameters (the compilable form: @RestForm/@BeanParam target fields and parameters). */
    public static class SetterForm {
        private SetterPart part;
        private MultipartForm sub;

        public void setPart(@RestForm SetterPart part) {
            this.part = part;
        }

        public SetterPart part() {
            return part;
        }

        public void setSub(@BeanParam MultipartForm sub) {
            this.sub = sub;
        }

        public MultipartForm sub() {
            return sub;
        }
    }

    public static class BaseForm {
        @RestForm
        public InheritedPart inherited;
    }

    public static class DerivedForm extends BaseForm {
        @RestForm
        public SetterPart own;
    }

    @Path("/multipart")
    static class MultipartResource {
        @POST
        @Consumes("multipart/form-data")
        public String upload(@RestForm MultipartPart part) {
            return "ok";
        }

        @POST
        @Path("/bean")
        @Consumes("multipart/form-data")
        public String uploadBean(@BeanParam MultipartForm form) {
            return "ok";
        }

        @POST
        @Path("/setter-bean")
        @Consumes("multipart/form-data")
        public String uploadSetterBean(@BeanParam SetterForm form) {
            return "ok";
        }

        @POST
        @Path("/derived-bean")
        @Consumes("multipart/form-data")
        public String uploadDerivedBean(@BeanParam DerivedForm form) {
            return "ok";
        }

        @POST
        @Path("/xml")
        @Consumes("multipart/form-data")
        public String uploadXml(@RestForm @PartType("application/xml") XmlPart part) {
            return "ok";
        }
    }

    public static class ExternalRoot {
        public ExternalNested nested;
    }

    public static class ExternalNested {
        public String value;
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(@JsonSubTypes.Type(value = ExternalPolySub.class, name = "sub"))
    public static class ExternalPoly {
    }

    public static class ExternalPolySub extends ExternalPoly {
        public String value;
    }

    public static class CreatorPayload {
        public String value;
    }

    public static class HelperPayload {
        public String value;
    }

    public static class ExternalKeySub {
        public String value;
    }

    @JqKeys(value = @JqKey(value = "k", type = ExternalKeySub.class),
            defaultSubtype = ExternalKeySub.class)
    public static class ExternalKeyed {
        @JsonCreator
        public static ExternalKeyed from(CreatorPayload payload) {
            return new ExternalKeyed();
        }

        /** Multi-arg helpers must not pull their parameter types in. */
        public void helper(HelperPayload first, HelperPayload second) {
        }
    }

    static class ExternalKeyedResource {
        @POST
        @Consumes("application/json")
        public String create(ExternalKeyed body) {
            return "ok";
        }
    }

    static class ExternalPolyResource {
        @POST
        @Consumes("application/json")
        public String create(ExternalPoly body) {
            return "ok";
        }
    }

    @Path("/external")
    static class ExternalResource {
        @POST
        @Consumes("application/json")
        public String create(ExternalRoot root) {
            return "ok";
        }
    }

    @Test
    void discoversServerClientAndTransitiveModelsExcludingCarriers() throws Exception {
        var index = Index.of(
                ServerResource.class, RemoteClient.class,
                ServerBody.class, NestedModel.class, ListItem.class, ArrayItem.class,
                ClientBody.class, ClientListItem.class, ClientArrayItem.class,
                ClientRequest.class, ClientPart.class,
                AnyPojo.class, AnyValue.class,
                PolyBase.class, SubA.class, SubB.class,
                JsonbPolyBase.class, JsonbSubA.class, JsonbSubB.class,
                JsonbCreatorModel.class, JsonbCreatorPayload.class,
                SseResource.class, SseClient.class, SseModel.class, SseExplicit.class);

        RestModelDiscovery.Result res = RestModelDiscovery.discover(index);

        // Server request + client response read targets feed direct readers.
        assertTrue(res.readBodyTypes().contains(ServerBody.class.getName()));
        assertTrue(res.readBodyTypes().contains(ListItem.class.getName()));
        assertTrue(res.readBodyTypes().contains(ArrayItem.class.getName()));
        assertTrue(res.readBodyTypes().contains(ClientBody.class.getName()));
        assertTrue(res.readBodyTypes().contains(ClientListItem.class.getName()));
        assertTrue(res.readBodyTypes().contains(ClientArrayItem.class.getName()));
        // MP REST Client direction follows the spec: @Consumes describes the
        // outbound body, so a client request type is never a read target even
        // though it belongs to the model closure.
        assertFalse(res.readBodyTypes().contains(ClientRequest.class.getName()));
        assertTrue(res.allModelTypes().contains(ClientRequest.class.getName()));
        // Likewise a client multipart part is outbound only.
        assertFalse(res.readBodyTypes().contains(ClientPart.class.getName()));
        assertTrue(res.allModelTypes().contains(ClientPart.class.getName()));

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
        assertTrue(res.allModelTypes().contains(JsonbPolyBase.class.getName()));
        assertTrue(res.allModelTypes().contains(JsonbSubA.class.getName()));
        assertTrue(res.allModelTypes().contains(JsonbSubB.class.getName()));
        assertTrue(res.allModelTypes().contains(JsonbCreatorModel.class.getName()));
        assertTrue(res.allModelTypes().contains(JsonbCreatorPayload.class.getName()));
        assertTrue(res.allModelTypes().contains(SseModel.class.getName()));
        assertTrue(res.allModelTypes().contains(SseExplicit.class.getName()));
        assertTrue(res.readBodyTypes().contains(SseModel.class.getName()));
        assertTrue(res.readBodyTypes().contains(SseExplicit.class.getName()));

        // Excluded carriers never enter allModelTypes.
        assertFalse(res.allModelTypes().contains(String.class.getName()));
        assertFalse(res.allModelTypes().contains(JsonObject.class.getName()));
        assertFalse(res.allModelTypes().contains(JsonArray.class.getName()));
        assertFalse(res.allModelTypes().contains(InputStream.class.getName()));
        assertFalse(res.allModelTypes().contains(JqValue.class.getName()));
        assertFalse(res.allModelTypes().contains(Response.class.getName()));
    }

    @Test
    void distinguishesServerResourceInterfacesFromClients() throws Exception {
        var index = Index.of(ServerApi.class, ServerApiImpl.class,
                ServerBody.class, ServerResponse.class,
                ProgrammaticClient.class, ClientBody.class);

        RestModelDiscovery.Result res = RestModelDiscovery.discover(index);

        // An implemented interface is a server resource: its parameter is a
        // request body and its return type is not a DirectReader target.
        assertTrue(res.readBodyTypes().contains(ServerBody.class.getName()));
        assertFalse(res.readBodyTypes().contains(ServerResponse.class.getName()));
        // A programmatic client needs no @RegisterRestClient; its response
        // type is still a DirectReader target.
        assertTrue(res.readBodyTypes().contains(ClientBody.class.getName()));
    }

    @Test
    void discoversMultipartRestFormAndBeanParamParts() throws Exception {
        var index = Index.of(MultipartResource.class, MultipartForm.class, MultipartPart.class,
                SetterForm.class, SetterPart.class,
                DerivedForm.class, BaseForm.class, InheritedPart.class, XmlPart.class);

        RestModelDiscovery.Result res = RestModelDiscovery.discover(index);

        assertTrue(res.allModelTypes().contains(MultipartPart.class.getName()));
        assertTrue(res.readBodyTypes().contains(MultipartPart.class.getName()));
        // Setter-parameter @RestForm/@BeanParam parts are parts too.
        assertTrue(res.readBodyTypes().contains(SetterPart.class.getName()),
                "setter-parameter @RestForm part");
        // Members inherited from a bean-param superclass are parts too.
        assertTrue(res.readBodyTypes().contains(InheritedPart.class.getName()),
                "inherited @RestForm part");
        // An explicit non-JSON @PartType is neither read nor claimed.
        assertFalse(res.readBodyTypes().contains(XmlPart.class.getName()));
    }

    @Test
    void expandsUnindexedExternalClassHierarchyThroughClassLoader() throws Exception {
        var index = Index.of(ExternalResource.class);

        RestModelDiscovery.Result res = RestModelDiscovery.discover(index);

        assertTrue(res.allModelTypes().contains(ExternalRoot.class.getName()));
        assertTrue(res.allModelTypes().contains(ExternalNested.class.getName()));
    }

    @Test
    void expandsUnindexedExternalSubtypeAnnotations() throws Exception {
        var index = Index.of(ExternalPolyResource.class);

        RestModelDiscovery.Result res = RestModelDiscovery.discover(index);

        assertTrue(res.allModelTypes().contains(ExternalPoly.class.getName()));
        assertTrue(res.allModelTypes().contains(ExternalPolySub.class.getName()));
    }

    @Test
    void expandsUnindexedExternalKeysAndCreatorsOnly() throws Exception {
        var index = Index.of(ExternalKeyedResource.class);

        RestModelDiscovery.Result res = RestModelDiscovery.discover(index);

        // @JqKeys rules/default are followed reflectively.
        assertTrue(res.allModelTypes().contains(ExternalKeyed.class.getName()));
        assertTrue(res.allModelTypes().contains(ExternalKeySub.class.getName()));
        // A static @JsonCreator factory contributes its parameter type.
        assertTrue(res.allModelTypes().contains(CreatorPayload.class.getName()));
        // Multi-arg helper parameters stay out of the closure.
        assertFalse(res.allModelTypes().contains(HelperPayload.class.getName()));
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
