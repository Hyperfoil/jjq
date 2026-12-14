package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Type;
import java.net.URI;
import java.util.function.BiFunction;

import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqNaming;
import io.hyperfoil.tools.jjq.quarkus.ClientObjectMapper;
import io.hyperfoil.tools.jjq.quarkus.CustomDeserialization;
import io.hyperfoil.tools.jjq.quarkus.CustomSerialization;
import io.quarkus.rest.client.reactive.QuarkusRestClientBuilder;
import io.quarkus.test.QuarkusExtensionTest;
import io.restassured.RestAssured;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ContextResolver;
import jakarta.ws.rs.ext.Provider;

/** Per-endpoint and per-client mapper customization (issue #296). */
class JjqCustomizationTest {

    public record Body(String firstName) {
    }

    public record OtherBody(String lastName) {
    }

    public record ResolvedBody(String firstName) {
    }

    public static final class Snake implements BiFunction<JqMapper, Type, JqMapper> {
        @Override
        public JqMapper apply(JqMapper mapper, Type type) {
            return mapper.toBuilder().namingStrategy(JqNaming.Strategy.SNAKE_CASE).build();
        }
    }

    public static final class Pretty implements BiFunction<JqMapper, Type, JqMapper> {
        @Override
        public JqMapper apply(JqMapper mapper, Type type) {
            return mapper.toBuilder().prettyPrint(true).build();
        }
    }

    public static final class CaseInsensitive implements BiFunction<JqMapper, Type, JqMapper> {
        @Override
        public JqMapper apply(JqMapper mapper, Type type) {
            return mapper.toBuilder().acceptCaseInsensitiveProperties(true).build();
        }
    }

    @Provider
    public static class SnakeResolver implements ContextResolver<JqMapper> {
        private final JqMapper snake = JqMapper.builder()
                .namingStrategy(JqNaming.Strategy.SNAKE_CASE).build();

        @Override
        public JqMapper getContext(Class<?> type) {
            return type == ResolvedBody.class ? snake : null;
        }
    }

    /** Client-only resolver for the raw-snake endpoint (Body). */
    public static class ClientSnakeResolver implements ContextResolver<JqMapper> {
        private final JqMapper snake = JqMapper.builder()
                .namingStrategy(JqNaming.Strategy.SNAKE_CASE).build();

        @Override
        public JqMapper getContext(Class<?> type) {
            return type == Body.class ? snake : null;
        }
    }

    @Path("/custom")
    public static class CustomResource {
        @GET
        @Path("/resolved")
        @Produces(MediaType.APPLICATION_JSON)
        public ResolvedBody resolved() {
            return new ResolvedBody("resolved");
        }

        @GET
        @Path("/plain")
        @Produces(MediaType.APPLICATION_JSON)
        public OtherBody plain() {
            return new OtherBody("plain");
        }

        @GET
        @Path("/pretty")
        @Produces(MediaType.APPLICATION_JSON)
        @CustomSerialization(Pretty.class)
        public OtherBody pretty() {
            return new OtherBody("pretty");
        }

        @POST
        @Path("/case")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        @CustomDeserialization(CaseInsensitive.class)
        public Body caseInsensitive(Body body) {
            return body;
        }

        @GET
        @Path("/raw-snake")
        @Produces(MediaType.APPLICATION_JSON)
        public Response rawSnake() {
            return Response.ok("{\"first_name\":\"snake\"}", MediaType.APPLICATION_JSON).build();
        }

        @GET
        @Path("/raw-upper")
        @Produces(MediaType.APPLICATION_JSON)
        public Response rawUpper() {
            return Response.ok("{\"FIRSTNAME\":\"upper\"}", MediaType.APPLICATION_JSON).build();
        }

        @POST
        @Path("/echo")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.TEXT_PLAIN)
        public String echo(String raw) {
            return raw;
        }
    }

    @Path("/custom/class")
    @CustomSerialization(Pretty.class)
    public static class ClassSerializationResource {
        @GET
        @Produces(MediaType.APPLICATION_JSON)
        public OtherBody get() {
            return new OtherBody("class");
        }
    }

    @Path("/custom/class-deser")
    @CustomDeserialization(CaseInsensitive.class)
    public static class ClassDeserializationResource {
        @POST
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public Body echo(Body body) {
            return body;
        }
    }

    @Path("/custom")
    @RegisterRestClient
    public interface SnakeClient {
        @ClientObjectMapper
        static JqMapper mapper(JqMapper defaultMapper) {
            return defaultMapper.toBuilder()
                    .namingStrategy(JqNaming.Strategy.SNAKE_CASE).build();
        }

        @GET
        @Path("/raw-snake")
        @Produces(MediaType.APPLICATION_JSON)
        Body snake();
    }

    @Path("/custom")
    @RegisterRestClient
    public interface ContextClient {
        @GET
        @Path("/raw-snake")
        @Produces(MediaType.APPLICATION_JSON)
        Body snake();
    }

    @Path("/custom")
    public interface SharedBaseClient {
        @GET
        @Path("/raw-snake")
        @Produces(MediaType.APPLICATION_JSON)
        Body snake();
    }

    @RegisterRestClient
    public interface SnakeA extends SharedBaseClient {
        @ClientObjectMapper
        static JqMapper mapper(JqMapper defaultMapper) {
            return defaultMapper.toBuilder()
                    .namingStrategy(JqNaming.Strategy.SNAKE_CASE).build();
        }
    }

    @RegisterRestClient
    public interface PlainB extends SharedBaseClient {
    }

    @Path("/custom")
    public interface BaseSnakeClient {
        @GET
        @Path("/raw-snake")
        @Produces(MediaType.APPLICATION_JSON)
        Body snake();
    }

    @RegisterRestClient
    public interface SubSnakeClient extends BaseSnakeClient {
        @ClientObjectMapper
        static JqMapper mapper(JqMapper defaultMapper) {
            return defaultMapper.toBuilder()
                    .namingStrategy(JqNaming.Strategy.SNAKE_CASE).build();
        }
    }

    @Path("/custom")
    public interface ParentWithMapper {
        @ClientObjectMapper
        static JqMapper mapper(JqMapper defaultMapper) {
            return defaultMapper.toBuilder()
                    .namingStrategy(JqNaming.Strategy.SNAKE_CASE).build();
        }

        @GET
        @Path("/raw-snake")
        @Produces(MediaType.APPLICATION_JSON)
        Body snake();
    }

    @RegisterRestClient
    public interface ChildClient extends ParentWithMapper {
    }

    @Path("/custom")
    public interface ProgrammaticClient {
        @ClientObjectMapper
        static JqMapper mapper(JqMapper defaultMapper) {
            return defaultMapper.toBuilder()
                    .namingStrategy(JqNaming.Strategy.SNAKE_CASE).build();
        }

        @GET
        @Path("/raw-snake")
        @Produces(MediaType.APPLICATION_JSON)
        Body snake();
    }

    public abstract static class ProgrammaticClientImpl implements ProgrammaticClient {
    }

    @Path("/custom")
    @RegisterRestClient
    public interface NullMapperClient {
        @ClientObjectMapper
        static JqMapper mapper(JqMapper defaultMapper) {
            return null;
        }

        @GET
        @Path("/raw-snake")
        @Produces(MediaType.APPLICATION_JSON)
        Body snake();
    }

    @Path("/custom")
    @RegisterRestClient
    public interface CustomMethodClient {
        @GET
        @Path("/raw-upper")
        @Produces(MediaType.APPLICATION_JSON)
        @CustomDeserialization(CaseInsensitive.class)
        Body upper();

        @POST
        @Path("/echo")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.TEXT_PLAIN)
        @CustomSerialization(Snake.class)
        String echo(Body body);
    }

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(
                    Body.class, OtherBody.class, ResolvedBody.class, Snake.class, Pretty.class,
                    CaseInsensitive.class, SnakeResolver.class,
                    ClientSnakeResolver.class, CustomResource.class,
                    ClassSerializationResource.class, ClassDeserializationResource.class,
                    SnakeClient.class, ContextClient.class, CustomMethodClient.class,
                    NullMapperClient.class, BaseSnakeClient.class, SubSnakeClient.class,
                    ParentWithMapper.class, ChildClient.class, SharedBaseClient.class,
                    SnakeA.class, PlainB.class, ProgrammaticClient.class,
                    ProgrammaticClientImpl.class));

    private static <T> T client(Class<T> type) {
        return QuarkusRestClientBuilder.newBuilder()
                .baseUri(URI.create("http://localhost:" + RestAssured.port))
                .build(type);
    }

    @Test
    void serverContextResolverOverridesMapperForItsType() {
        given().accept(MediaType.APPLICATION_JSON)
                .when().get("/custom/resolved")
                .then().statusCode(200)
                .body("first_name", is("resolved"));
    }

    @Test
    void serverContextResolverLeavesOtherTypesAlone() {
        given().accept(MediaType.APPLICATION_JSON)
                .when().get("/custom/plain")
                .then().statusCode(200)
                .body("lastName", is("plain"));
    }

    @Test
    void customSerializationAppliesPerMethod() {
        String body = given().accept(MediaType.APPLICATION_JSON)
                .when().get("/custom/pretty")
                .then().statusCode(200)
                .extract().asString();
        assertTrue(body.contains("\n"), body);
    }

    @Test
    void customDeserializationAppliesPerMethod() {
        given().contentType(MediaType.APPLICATION_JSON)
                .body("{\"FIRSTNAME\":\"case\"}")
                .when().post("/custom/case")
                .then().statusCode(200)
                .body("firstName", is("case"));
    }

    @Test
    void classLevelCustomSerializationApplies() {
        String body = given().accept(MediaType.APPLICATION_JSON)
                .when().get("/custom/class")
                .then().statusCode(200)
                .extract().asString();
        assertTrue(body.contains("\n"), body);
    }

    @Test
    void classLevelCustomDeserializationApplies() {
        given().contentType(MediaType.APPLICATION_JSON)
                .body("{\"FIRSTNAME\":\"class\"}")
                .when().post("/custom/class-deser")
                .then().statusCode(200)
                .body("firstName", is("class"));
    }

    @Test
    void clientObjectMapperAppliesToTheClient() {
        assertEquals(new Body("snake"), client(SnakeClient.class).snake());
    }

    @Test
    void nullClientMapperFailsClearly() {
        assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> client(NullMapperClient.class).snake());
    }

    @Test
    void clientMappersDoNotLeakAcrossSiblings() {
        assertEquals(new Body("snake"), client(SnakeA.class).snake());
        assertEquals(new Body(null), client(PlainB.class).snake());
    }

    @Test
    void programmaticClientWithImplementorStillGetsItsMapper() {
        assertEquals(new Body("snake"), client(ProgrammaticClient.class).snake());
    }

    @Test
    void inheritedAndSubInterfaceMappersResolve() {
        assertEquals(new Body("snake"), client(SubSnakeClient.class).snake());
        assertEquals(new Body("snake"), client(ChildClient.class).snake());
    }

    @Test
    void clientContextResolverAppliesToTheClient() {
        ContextClient client = QuarkusRestClientBuilder.newBuilder()
                .baseUri(URI.create("http://localhost:" + RestAssured.port))
                .register(new ClientSnakeResolver())
                .build(ContextClient.class);
        assertEquals(new Body("snake"), client.snake());
    }

    @Test
    void clientAnnotationsApplyPerMethod() {
        CustomMethodClient client = client(CustomMethodClient.class);
        assertEquals(new Body("upper"), client.upper());
        assertTrue(client.echo(new Body("sent")).contains("\"first_name\""),
                "request body should use the per-method mapper");
    }

    @Test
    void mapperCaseInsensitiveDirect() {
        JqMapper mapper = JqMapper.builder()
                .acceptCaseInsensitiveProperties(true).build();
        assertEquals(new Body("case"), mapper.fromJsonStrict(
                "{\"FIRSTNAME\":\"case\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                Body.class));
    }

}
