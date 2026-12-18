package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.quarkus.runtime.JjqJsonbGeneratedRegistry;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqJsonbProducer;
import io.quarkus.builder.Version;
import io.quarkus.maven.dependency.Dependency;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.json.Json;
import jakarta.json.JsonObject;
import jakarta.json.bind.annotation.JsonbProperty;
import jakarta.json.bind.annotation.JsonbTransient;
import jakarta.json.bind.annotation.JsonbTypeDeserializer;
import jakarta.json.bind.serializer.DeserializationContext;
import jakarta.json.bind.serializer.JsonbDeserializer;
import jakarta.json.stream.JsonParser;
import jakarta.json.stream.JsonParserFactory;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/**
 * End-to-end Quarkus REST + {@code quarkus-rest-jsonb} fast-path verification:
 * build-time JSON-B bytecode generation, direct Vert.x buffer response writing
 * (explicit {@code Content-Length}, no chunking), zero-copy slice request
 * reading, document-order POJO setter invocation, {@link String} pass-through,
 * empty body handling, and 400 Bad Request on malformed or deeply nested JSON.
 */
class JjqJsonbRestFastPathTest {

    public static class HeroDto {
        private Long id;
        private String name;
        private String otherName;
        private Integer level;

        public HeroDto() {}

        public HeroDto(Long id, String name, String otherName, Integer level) {
            this.id = id;
            this.name = name;
            this.otherName = otherName;
            this.level = level;
        }

        @JsonbProperty("id")
        public Long getId() { return id; }
        @JsonbProperty("id")
        public void setId(Long id) { this.id = id; }

        @JsonbProperty("name")
        public String getName() { return name; }
        @JsonbProperty("name")
        public void setName(String name) { this.name = name; }

        @JsonbProperty("otherName")
        public String getOtherName() { return otherName; }
        @JsonbProperty("otherName")
        public void setOtherName(String otherName) { this.otherName = otherName; }

        @JsonbProperty("level")
        public Integer getLevel() { return level; }
        @JsonbProperty("level")
        public void setLevel(Integer level) { this.level = level; }
    }

    public static class OrderedInput {
        @JsonbTransient
        public final List<String> order = new ArrayList<>();
        private int first;
        private int second;
        private int third;

        public OrderedInput() {}

        public int getFirst() { return first; }
        public void setFirst(int first) { order.add("first"); this.first = first; }
        public int getSecond() { return second; }
        public void setSecond(int second) { order.add("second"); this.second = second; }
        public int getThird() { return third; }
        public void setThird(int third) { order.add("third"); this.third = third; }
    }

    // Issue #322: sealed polymorphic interface with @JsonbTypeDeserializer calling
    // parser.getObject() directly and ctx.deserialize(subtype, PARSER_FACTORY.createParser(obj)).
    @JsonbTypeDeserializer(NodeConfig.Deserializer.class)
    public sealed interface NodeConfig permits FixedConfig, WindowConfig {
        class Deserializer implements JsonbDeserializer<NodeConfig> {
            private static final JsonParserFactory PARSER_FACTORY = Json.createParserFactory(null);

            @Override
            public NodeConfig deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
                JsonObject obj = parser.getObject();
                Class<? extends NodeConfig> subtype = obj.containsKey("windowSize")
                        ? WindowConfig.class : FixedConfig.class;
                return ctx.deserialize(subtype, PARSER_FACTORY.createParser(obj));
            }
        }
    }

    public static final class FixedConfig implements NodeConfig {
        public double limit;
        public FixedConfig() {}
    }

    public static final class WindowConfig implements NodeConfig {
        public int windowSize;
        public WindowConfig() {}
    }

    public static class ConfiguredNodeRequest {
        public String name;
        public NodeConfig config;
        public ConfiguredNodeRequest() {}
    }

    @Path("/jsonb-fast")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public static class HeroFastResource {

        @GET
        public List<HeroDto> list() {
            return List.of(
                    new HeroDto(1L, "Ada", null, 10),
                    new HeroDto(2L, "Grace", "Admiral", 20));
        }

        @GET
        @Path("/raw")
        public String rawJson() {
            return "{\"preformatted\":true}";
        }

        @POST
        public HeroDto create(HeroDto hero) {
            return hero;
        }

        @PUT
        public int replaceAll(List<HeroDto> heroes) {
            return heroes.size();
        }

        @POST
        @Path("/order")
        public String checkOrder(OrderedInput input) {
            return String.join(",", input.order);
        }

        @POST
        @Path("/empty")
        public String emptyBody(HeroDto hero) {
            return hero == null ? "null-body" : hero.getName();
        }

        @POST
        @Path("/configured")
        public String configuredNode(ConfiguredNodeRequest req) {
            if (req.config instanceof WindowConfig w) {
                return req.name + ":window=" + w.windowSize;
            }
            if (req.config instanceof FixedConfig f) {
                return req.name + ":limit=" + f.limit;
            }
            return req.name + ":none";
        }
    }

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .setForcedDependencies(List.of(
                    Dependency.of("io.quarkus", "quarkus-rest-jsonb", Version.getVersion()),
                    Dependency.of("io.quarkus", "quarkus-rest-jsonb-deployment", Version.getVersion())))
            .withApplicationRoot(jar -> jar.addClasses(
                    HeroDto.class, OrderedInput.class,
                    NodeConfig.class, NodeConfig.Deserializer.class,
                    FixedConfig.class, WindowConfig.class, ConfiguredNodeRequest.class,
                    HeroFastResource.class))
            .setLogRecordPredicate(r -> JjqJsonbProducer.class.getName().equals(r.getLoggerName()))
            .assertLogRecords(records -> assertTrue(records.stream().anyMatch(
                    r -> {
                        String msg = formatLog(r);
                        return r.getLevel().equals(Level.INFO)
                                && msg.contains("JSON-B generated fast paths active")
                                && msg.contains("mappings")
                                && !msg.contains("(0 mappings");
                    }),
                    () -> "Expected INFO log for active JSON-B fast paths, got: "
                            + records.stream().map(r -> r.getLevel() + ": " + formatLog(r)).toList()));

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
    Instance<JjqJsonbGeneratedRegistry> registries;

    @Test
    void buildTimeGeneratedRegistryPopulatedForRestModels() {
        assertTrue(registries.isResolvable(), "JjqJsonbGeneratedRegistry bean should be generated");
        JjqJsonbGeneratedRegistry reg = registries.get();
        assertTrue(reg.mappings().stream().anyMatch(m -> m.type() == HeroDto.class && m.isFlatScalar()),
                "HeroDto generated mapping must exist and be flat-scalar");
        assertTrue(reg.directReaders().stream().anyMatch(r -> r.type() == HeroDto.class),
                "HeroDto direct reader must be generated");
        assertTrue(reg.directReaders().stream().anyMatch(r -> r.type() == OrderedInput.class),
                "OrderedInput direct reader must be generated");
        assertTrue(reg.directListReaders().containsKey(HeroDto.class),
                "List<HeroDto> direct list reader must be generated");
    }

    @Test
    void getListWritesDirectBufferWithContentLengthAndLexicographicalOrder() {
        String expected = "[{\"id\":1,\"level\":10,\"name\":\"Ada\"},"
                + "{\"id\":2,\"level\":20,\"name\":\"Grace\",\"otherName\":\"Admiral\"}]";
        given()
                .when().get("/jsonb-fast")
                .then()
                .statusCode(200)
                .header("Content-Length", equalTo(Integer.toString(expected.length())))
                .header("Transfer-Encoding", nullValue())
                .body(equalTo(expected));
    }

    @Test
    void stringPassThroughPreservesQuarkusJsonbSemantics() {
        given()
                .when().get("/jsonb-fast/raw")
                .then()
                .statusCode(200)
                .header("Content-Length", notNullValue())
                .body(equalTo("{\"preformatted\":true}"));
    }

    @Test
    void postAndPutDecodeSingleAndListBodiesZeroCopy() {
        given()
                .contentType("application/json")
                .body("{\"name\":\"Chewbacca\",\"id\":9,\"level\":7}")
                .when().post("/jsonb-fast")
                .then()
                .statusCode(200)
                .body(equalTo("{\"id\":9,\"level\":7,\"name\":\"Chewbacca\"}"));

        given()
                .contentType("application/json")
                .body("[{\"id\":1,\"name\":\"A\",\"level\":1},{\"id\":2,\"name\":\"B\",\"level\":2}]")
                .when().put("/jsonb-fast")
                .then()
                .statusCode(200)
                .body(equalTo("2"));
    }

    @Test
    void generatedDirectReaderInvokesPojoSettersInDocumentOrder() {
        String order = given()
                .contentType("application/json")
                .body("{\"third\":3,\"first\":1,\"second\":2}")
                .when().post("/jsonb-fast/order")
                .then()
                .statusCode(200)
                .extract().asString();
        assertEquals("third,first,second", order);
    }

    @Test
    void emptyMalformedAndDeeplyNestedInputsMatchQuarkusSemantics() {
        given()
                .contentType("application/json")
                .body("")
                .when().post("/jsonb-fast/empty")
                .then()
                .statusCode(200)
                .body(equalTo("null-body"));

        given()
                .contentType("application/json")
                .body("{malformed")
                .when().post("/jsonb-fast")
                .then()
                .statusCode(400);

        String deep = "[".repeat(1200) + "]".repeat(1200);
        given()
                .contentType("application/json")
                .body(deep)
                .when().post("/jsonb-fast")
                .then()
                .statusCode(400);

        // JSON-B duplicate-key parity: last value wins even on the strict HTTP path.
        given()
                .contentType("application/json")
                .body("{\"id\":1,\"name\":\"first\",\"name\":\"second\",\"level\":5}")
                .when().post("/jsonb-fast")
                .then()
                .statusCode(200)
                .body(equalTo("{\"id\":1,\"level\":5,\"name\":\"second\"}"));
    }

    @Test
    void customPolymorphicJsonbDeserializerWorksOverHttp() {
        given()
                .contentType("application/json")
                .body("{\"name\":\"node-a\",\"config\":{\"windowSize\":12}}")
                .when().post("/jsonb-fast/configured")
                .then()
                .statusCode(200)
                .body(equalTo("node-a:window=12"));

        given()
                .contentType("application/json")
                .body("{\"name\":\"node-b\",\"config\":{\"limit\":9.5}}")
                .when().post("/jsonb-fast/configured")
                .then()
                .statusCode(200)
                .body(equalTo("node-b:limit=9.5"));
    }
}
