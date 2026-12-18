package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.quarkus.rest.client.reactive.QuarkusRestClientBuilder;
import io.quarkus.test.QuarkusExtensionTest;
import io.restassured.RestAssured;
import io.smallrye.mutiny.Uni;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/**
 * End-to-end Quarkus integration test for the default REST replacement mode
 * (issues #266, #282): with jjq as the sole JSON REST engine, Jackson-only
 * and plain REST models work across server and client without
 * {@code @JqMapped}, get build-time direct readers when eligible, preserve
 * strict body validation before any user code runs, and keep raw
 * {@code String}, Vert.x {@link JsonObject}/{@link JsonArray}, and
 * {@link JqValue} exclusions intact.
 */
class JjqRestReplacementTest {

    /** Jackson-only record, deliberately NOT @JqMapped. */
    public record PlainJacksonItem(@JsonProperty("item-id") String id, int count) {}

    /** Jackson-only flat POJO, deliberately NOT @JqMapped. */
    public static class PlainJacksonPojo {
        @JsonProperty("user-name")
        private String userName;
        private int score;

        public PlainJacksonPojo() {}

        public PlainJacksonPojo(String userName, int score) {
            this.userName = userName;
            this.score = score;
        }

        public String getUserName() { return userName; }
        public void setUserName(String userName) { this.userName = userName; }
        public int getScore() { return score; }
        public void setScore(int score) { this.score = score; }
    }

    /** Client-only response record, deliberately NOT @JqMapped. */
    public record ClientOnlyItem(@JsonProperty("remote-key") String key, boolean active) {}

    /** Typed value for @JsonAnySetter, deliberately NOT @JqMapped. */
    public record PlainTag(int code, String note) {}

    /** Jackson-only POJO with @JsonIgnore and typed @JsonAnySetter, deliberately NOT @JqMapped. */
    public static class PlainAnyPojo {
        static final AtomicInteger ANY_SETTER_CALLS = new AtomicInteger();

        @JsonProperty("display-label")
        public String label;

        @JsonIgnore
        public String secret = "hidden";

        private final Map<String, PlainTag> extras = new LinkedHashMap<>();

        public PlainAnyPojo() {}

        @JsonAnySetter
        public void put(String key, PlainTag value) {
            ANY_SETTER_CALLS.incrementAndGet();
            extras.put(key, value);
        }

        @JsonAnyGetter
        public Map<String, PlainTag> extras() {
            return extras;
        }
    }

    /** Jackson-only polymorphic hierarchy, deliberately NOT @JqType or @JqMapped. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = PlainEventA.class, name = "a"),
            @JsonSubTypes.Type(value = PlainEventB.class, name = "b")
    })
    public interface PlainEvent {}

    public record PlainEventA(String msg) implements PlainEvent {}

    public record PlainEventB(int level) implements PlainEvent {}

    @Path("/replacement")
    public static class ReplacementResource {

        @GET
        @Path("/item")
        @Produces(MediaType.APPLICATION_JSON)
        public PlainJacksonItem getItem() {
            return new PlainJacksonItem("srv", 42);
        }

        @POST
        @Path("/item")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public PlainJacksonItem echoItem(PlainJacksonItem item) {
            return item;
        }

        @POST
        @Path("/pojo")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public PlainJacksonPojo echoPojo(PlainJacksonPojo pojo) {
            return pojo;
        }

        @GET
        @Path("/uni-item")
        @Produces(MediaType.APPLICATION_JSON)
        public Uni<PlainJacksonItem> uniItem() {
            return Uni.createFrom().item(new PlainJacksonItem("uni", 7));
        }

        @GET
        @Path("/response-item")
        @Produces(MediaType.APPLICATION_JSON)
        public Response responseItem() {
            return Response.ok(new PlainJacksonItem("resp", 8)).build();
        }

        @GET
        @Path("/malformed")
        @Produces(MediaType.APPLICATION_JSON)
        public Response malformed() {
            return Response.ok("{bad", MediaType.APPLICATION_JSON).build();
        }

        @POST
        @Path("/raw-wire")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.TEXT_PLAIN)
        public String rawWire(String body) {
            return body;
        }

        @POST
        @Path("/batch")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public List<PlainJacksonItem> batch(List<PlainJacksonItem> items) {
            return items;
        }

        @POST
        @Path("/array")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public PlainJacksonItem[] array(PlainJacksonItem[] items) {
            return items;
        }

        @GET
        @Path("/client-only")
        @Produces(MediaType.APPLICATION_JSON)
        public String clientOnlyRaw() {
            return "{\"remote-key\":\"rk\",\"active\":true}";
        }

        @POST
        @Path("/any")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public PlainAnyPojo echoAny(PlainAnyPojo pojo) {
            return pojo;
        }

        @POST
        @Path("/poly")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public PlainEvent echoPoly(PlainEvent event) {
            return event;
        }

        @POST
        @Path("/scores")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public Map<String, Integer> scores(Map<String, Integer> in) {
            return in;
        }

        @POST
        @Path("/raw-json")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public String rawJson(String body) {
            return body;
        }

        @GET
        @Path("/vertx-obj")
        @Produces(MediaType.APPLICATION_JSON)
        public JsonObject vertxObj() {
            return new JsonObject().put("hello", "vertx");
        }

        @GET
        @Path("/vertx-arr")
        @Produces(MediaType.APPLICATION_JSON)
        public JsonArray vertxArr() {
            return new JsonArray().add("x").add(2);
        }

        @POST
        @Path("/jvalue")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public JqValue echoJqValue(JqValue value) {
            return value;
        }
    }

    @Path("/replacement")
    @RegisterRestClient
    public interface ReplacementClient {

        @GET
        @Path("/item")
        @Produces(MediaType.APPLICATION_JSON)
        PlainJacksonItem getItem();

        @POST
        @Path("/item")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        PlainJacksonItem echoItem(PlainJacksonItem item);

        @POST
        @Path("/pojo")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        PlainJacksonPojo echoPojo(PlainJacksonPojo pojo);

        @GET
        @Path("/malformed")
        @Produces(MediaType.APPLICATION_JSON)
        PlainJacksonItem getMalformed();

        @POST
        @Path("/jvalue")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        JqValue echoJqValue(JqValue value);

        @POST
        @Path("/raw-wire")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.TEXT_PLAIN)
        String sendRawWire(PlainJacksonItem item);

        @POST
        @Path("/batch")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        List<PlainJacksonItem> batch(List<PlainJacksonItem> items);

        @GET
        @Path("/client-only")
        @Produces(MediaType.APPLICATION_JSON)
        ClientOnlyItem getClientOnly();

        @POST
        @Path("/any")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        PlainAnyPojo echoAny(PlainAnyPojo pojo);

        @POST
        @Path("/poly")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        PlainEvent echoPoly(PlainEvent event);

        @POST
        @Path("/scores")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        Map<String, Integer> scores(Map<String, Integer> in);
    }

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(
                    PlainJacksonItem.class,
                    PlainJacksonPojo.class,
                    ClientOnlyItem.class,
                    PlainTag.class,
                    PlainAnyPojo.class,
                    PlainEvent.class,
                    PlainEventA.class,
                    PlainEventB.class,
                    ReplacementResource.class,
                    ReplacementClient.class))
            .setLogRecordPredicate(r -> JjqProcessor.class.getName().equals(r.getLoggerName()))
            .assertLogRecords(records -> {
                List<String> formatted = records.stream()
                        .map(r -> r.getLevel() + ": " + formatLog(r))
                        .toList();
                assertTrue(records.stream().anyMatch(r -> r.getLevel().equals(Level.INFO)
                        && formatLog(r).contains("jjq: JSON endpoints:")
                        && formatLog(r).contains("0 declined to container default")),
                        () -> "Expected replacement-mode endpoint report INFO log, got: " + formatted);
                assertTrue(records.stream().noneMatch(r -> r.getLevel().equals(Level.WARNING)),
                        () -> "Expected no WARN logs in replacement mode, got: " + formatted);
            });

    private static String formatLog(LogRecord record) {
        if (record.getMessage() == null) {
            return "";
        }
        Object[] params = record.getParameters();
        return params != null && params.length > 0
                ? String.format(record.getMessage(), params)
                : record.getMessage();
    }

    @Inject
    JqMapper mapper;

    private ReplacementClient client() {
        return QuarkusRestClientBuilder.newBuilder()
                .baseUri(URI.create("http://localhost:" + RestAssured.port))
                .build(ReplacementClient.class);
    }

    @Test
    void buildTimeDirectReadersGeneratedWithoutJqMapped() {
        assertNotNull(mapper.directReaderFor(PlainJacksonItem.class),
                "server POST PlainJacksonItem should get a build-time DirectReader");
        assertNotNull(mapper.directReaderFor(PlainJacksonPojo.class),
                "server POST flat PlainJacksonPojo should get a build-time DirectReader");
        assertNotNull(mapper.directListReaderFor(PlainJacksonItem.class),
                "server POST List<PlainJacksonItem> should get a build-time DirectListReader");
        assertNotNull(mapper.directArrayReaderFor(PlainJacksonItem.class),
                "server POST PlainJacksonItem[] should get a build-time DirectArrayReader");
        assertNotNull(mapper.directReaderFor(ClientOnlyItem.class),
                "client GET ClientOnlyItem should get a build-time DirectReader");
        assertNull(mapper.directReaderFor(PlainAnyPojo.class),
                "@JsonAnySetter POJO must stay on strict tree path (never mid-stream any-setter)");
    }

    @Test
    void jacksonOnlyRecordRoundTripsOnServerAndClient() {
        given()
                .contentType("application/json")
                .body("{\"item-id\":\"http\",\"count\":9}")
                .when().post("/replacement/item")
                .then()
                .statusCode(200)
                .body("item-id", equalTo("http"))
                .body("count", equalTo(9));

        assertEquals(new PlainJacksonItem("srv", 42), client().getItem());
        assertEquals("{\"item-id\":\"wire\",\"count\":5}",
                client().sendRawWire(new PlainJacksonItem("wire", 5)));
        assertEquals(new PlainJacksonItem("rt", 11),
                client().echoItem(new PlainJacksonItem("rt", 11)));
        assertEquals(List.of(new PlainJacksonItem("a", 1), new PlainJacksonItem("b", 2)),
                client().batch(List.of(new PlainJacksonItem("a", 1), new PlainJacksonItem("b", 2))));
        assertEquals(new ClientOnlyItem("rk", true), client().getClientOnly());

        PlainJacksonPojo pojo = client().echoPojo(new PlainJacksonPojo("alice", 10));
        assertEquals("alice", pojo.getUserName());
        assertEquals(10, pojo.getScore());

        given()
                .when().get("/replacement/uni-item")
                .then()
                .statusCode(200)
                .body("item-id", equalTo("uni"))
                .body("count", equalTo(7));
        given()
                .when().get("/replacement/response-item")
                .then()
                .statusCode(200)
                .body("item-id", equalTo("resp"))
                .body("count", equalTo(8));
    }

    @Test
    void typedAnySetterPojoWorksAndPreservesStrictPreValidation() {
        PlainAnyPojo.ANY_SETTER_CALLS.set(0);
        given()
                .contentType("application/json")
                .body("{\"display-label\":\"demo\",\"secret\":\"ignored\",\"t1\":{\"code\":7,\"note\":\"ok\"}}")
                .when().post("/replacement/any")
                .then()
                .statusCode(200)
                .body("display-label", equalTo("demo"))
                .body("t1.code", equalTo(7))
                .body("t1.note", equalTo("ok"))
                .body("secret", org.hamcrest.Matchers.nullValue());

        // Client round-trip of typed @JsonAnySetter POJO.
        PlainAnyPojo outbound = new PlainAnyPojo();
        outbound.label = "cli";
        outbound.put("k", new PlainTag(3, "three"));
        PlainAnyPojo echoed = client().echoAny(outbound);
        assertEquals("cli", echoed.label);
        assertEquals(new PlainTag(3, "three"), echoed.extras().get("k"));

        // Malformed trailing content must fail 400 BEFORE invoking user @JsonAnySetter.
        PlainAnyPojo.ANY_SETTER_CALLS.set(0);
        given()
                .contentType("application/json")
                .body("{\"display-label\":\"bad\",\"t1\":{\"code\":7,\"note\":\"ok\"}} trailing")
                .when().post("/replacement/any")
                .then()
                .statusCode(400);
        assertEquals(0, PlainAnyPojo.ANY_SETTER_CALLS.get(),
                "user @JsonAnySetter must never run on a syntactically invalid body");
    }

    @Test
    void jacksonOnlyPolymorphismAndScalarMapRoundTrip() {
        given()
                .contentType("application/json")
                .body("{\"kind\":\"a\",\"msg\":\"hi\"}")
                .when().post("/replacement/poly")
                .then()
                .statusCode(200)
                .body("kind", equalTo("a"))
                .body("msg", equalTo("hi"));

        assertEquals(new PlainEventA("from-client"), client().echoPoly(new PlainEventA("from-client")));
        assertEquals(new PlainEventB(99), client().echoPoly(new PlainEventB(99)));
        assertEquals(Map.of("x", 1, "y", 2), client().scores(Map.of("x", 1, "y", 2)));
    }

    @Test
    void rawStringVertxJsonAndJqValueRemainIntact() {
        String raw = given()
                .contentType("application/json")
                .body("{\"raw\":1}")
                .when().post("/replacement/raw-json")
                .then()
                .statusCode(200)
                .extract().asString();
        assertEquals("{\"raw\":1}", raw);

        given()
                .when().get("/replacement/vertx-obj")
                .then()
                .statusCode(200)
                .body("hello", equalTo("vertx"));

        given()
                .when().get("/replacement/vertx-arr")
                .then()
                .statusCode(200)
                .body("[0]", equalTo("x"))
                .body("[1]", equalTo(2));

        given()
                .contentType("application/json")
                .body("{\"v\":[1,2]}")
                .when().post("/replacement/jvalue")
                .then()
                .statusCode(200)
                .body("v", equalTo(List.of(1, 2)));

        JqValue jv = JqValues.parse("{\"v\":[3,4]}");
        assertEquals(jv, client().echoJqValue(jv));
    }

    @Test
    void strictValidationErrorsHoldInReplacementMode() {
        given()
                .contentType("application/json")
                .body("{\"item-id\":\"a\",\"item-id\":\"b\",\"count\":1}")
                .when().post("/replacement/item")
                .then()
                .statusCode(400);
        given()
                .contentType("application/json")
                .body("{\"item-id\":\"a\",\"count\":1} trailing")
                .when().post("/replacement/item")
                .then()
                .statusCode(400);
        // Ensure invalid type binding fails strictly as 400.
        given()
                .contentType("application/json")
                .body("{\"item-id\":\"a\",\"count\":{}}")
                .when().post("/replacement/item")
                .then()
                .statusCode(400);
        // Client malformed response surfaces parse failure.
        assertThrows(IllegalArgumentException.class, () -> client().getMalformed());
    }
}
