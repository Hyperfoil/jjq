package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Type;
import java.net.URI;
import java.util.function.BiFunction;

import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.quarkus.ClientObjectMapper;
import io.hyperfoil.tools.jjq.quarkus.CustomDeserialization;
import io.hyperfoil.tools.jjq.quarkus.CustomSerialization;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.ParseOptions;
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

/** Raw {@link JqValue} providers honor mapper customization (issue #296). */
class JjqRawValueCustomizationTest {

    public static final class PrettyRaw implements BiFunction<JqMapper, Type, JqMapper> {
        @Override
        public JqMapper apply(JqMapper mapper, Type type) {
            return mapper.toBuilder().prettyPrint(true).build();
        }
    }

    public static final class CompactRaw implements BiFunction<JqMapper, Type, JqMapper> {
        @Override
        public JqMapper apply(JqMapper mapper, Type type) {
            return mapper.toBuilder().prettyPrint(false).build();
        }
    }

    public static final class KeepLast implements BiFunction<JqMapper, Type, JqMapper> {
        @Override
        public JqMapper apply(JqMapper mapper, Type type) {
            return mapper.toBuilder()
                    .parseOptions(ParseOptions.defaults()
                            .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST))
                    .build();
        }
    }

    /** Overrides the application-wide pretty-print for raw JqValue bodies. */
    @Provider
    public static class CompactResolver implements ContextResolver<JqMapper> {
        private final JqMapper compact = JqMapper.builder().build();

        @Override
        public JqMapper getContext(Class<?> type) {
            return type == JqValue.class ? compact : null;
        }
    }

    @Path("/raw")
    public static class RawResource {
        @GET
        @Path("/plain")
        @Produces(MediaType.APPLICATION_JSON)
        public JqValue plain() {
            return JqValues.parse("{\"a\":1,\"b\":2}");
        }

        @GET
        @Path("/custom")
        @Produces(MediaType.APPLICATION_JSON)
        @CustomSerialization(PrettyRaw.class)
        public JqValue custom() {
            return JqValues.parse("{\"a\":1,\"b\":2}");
        }

        @POST
        @Path("/deser")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        @CustomDeserialization(KeepLast.class)
        public JqValue deser(JqValue body) {
            return body;
        }

        @POST
        @Path("/echo")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.TEXT_PLAIN)
        public String echo(String raw) {
            return raw;
        }

        @GET
        @Path("/duplicate")
        @Produces(MediaType.APPLICATION_JSON)
        public Response duplicate() {
            return Response.ok("{\"a\":1,\"a\":2}", MediaType.APPLICATION_JSON).build();
        }
    }

    @Path("/raw")
    @RegisterRestClient
    public interface RawClient {
        @POST
        @Path("/echo")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.TEXT_PLAIN)
        @CustomSerialization(CompactRaw.class)
        String echo(JqValue value);

        @POST
        @Path("/echo")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.TEXT_PLAIN)
        String echoPlain(JqValue value);

        @GET
        @Path("/duplicate")
        @Produces(MediaType.APPLICATION_JSON)
        @CustomDeserialization(KeepLast.class)
        JqValue duplicate();
    }

    @Path("/raw")
    @RegisterRestClient
    public interface RawMapperClient {
        @ClientObjectMapper
        static JqMapper mapper(JqMapper defaultMapper) {
            return defaultMapper.toBuilder().prettyPrint(false).build();
        }

        @POST
        @Path("/echo")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.TEXT_PLAIN)
        String echoPlain(JqValue value);
    }

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(
                    PrettyRaw.class, CompactRaw.class, KeepLast.class,
                    CompactResolver.class, RawResource.class, RawClient.class,
                    RawMapperClient.class))
            .overrideConfigKey("quarkus.jjq.pretty-print", "true");

    private static RawClient client() {
        return QuarkusRestClientBuilder.newBuilder()
                .baseUri(URI.create("http://localhost:" + RestAssured.port))
                .build(RawClient.class);
    }

    private static RawClient compactClient() {
        return QuarkusRestClientBuilder.newBuilder()
                .baseUri(URI.create("http://localhost:" + RestAssured.port))
                .register(new CompactResolver())
                .build(RawClient.class);
    }

    @Test
    void serverContextResolverOverridesRawValueFormatting() {
        String body = given().accept(MediaType.APPLICATION_JSON)
                .when().get("/raw/plain")
                .then().statusCode(200)
                .extract().asString();
        assertFalse(body.contains("\n"), body);
    }

    @Test
    void serverCustomSerializationFormatsRawValues() {
        String body = given().accept(MediaType.APPLICATION_JSON)
                .when().get("/raw/custom")
                .then().statusCode(200)
                .extract().asString();
        assertTrue(body.contains("\n"), body);
    }

    @Test
    void serverCustomDeserializationAppliesStrictOptions() {
        given().contentType(MediaType.APPLICATION_JSON)
                .body("{\"a\":1,\"a\":2}")
                .when().post("/raw/deser")
                .then().statusCode(200)
                .body("a", org.hamcrest.Matchers.is(2));
    }

    @Test
    void clientCustomSerializationOverridesAppMapper() {
        // The application mapper pretty-prints, but the per-method function
        // flips it off; a compact echo proves the annotation was applied.
        String echoed = client().echo(JqValues.parse("{\"a\":1,\"b\":2}"));
        assertFalse(echoed.contains("\n"), echoed);
    }

    @Test
    void clientContextResolverOverridesAppMapper() {
        String echoed = compactClient().echoPlain(JqValues.parse("{\"a\":1,\"b\":2}"));
        assertFalse(echoed.contains("\n"), echoed);
    }

    @Test
    void clientObjectMapperOverridesAppMapper() {
        RawMapperClient mapperClient = QuarkusRestClientBuilder.newBuilder()
                .baseUri(URI.create("http://localhost:" + RestAssured.port))
                .build(RawMapperClient.class);
        String echoed = mapperClient.echoPlain(JqValues.parse("{\"a\":1,\"b\":2}"));
        assertFalse(echoed.contains("\n"), echoed);
    }

    @Test
    void clientCustomDeserializationAppliesStrictOptions() {
        JqValue value = client().duplicate();
        assertEquals(2, value.pathLong("a", 0));
    }
}
