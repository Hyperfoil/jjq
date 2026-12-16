package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Type;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.jsonb.JjqJsonb;
import io.quarkus.arc.ClientProxy;
import io.quarkus.builder.Version;
import io.quarkus.jsonb.JsonbConfigCustomizer;
import io.quarkus.maven.dependency.Dependency;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbConfig;
import jakarta.json.bind.adapter.JsonbAdapter;
import jakarta.json.bind.annotation.JsonbTypeAdapter;
import jakarta.json.bind.annotation.JsonbTypeDeserializer;
import jakarta.json.bind.annotation.JsonbTypeSerializer;
import jakarta.json.bind.config.PropertyNamingStrategy;
import jakarta.json.bind.serializer.DeserializationContext;
import jakarta.json.bind.serializer.JsonbDeserializer;
import jakarta.json.bind.serializer.JsonbSerializer;
import jakarta.json.bind.serializer.SerializationContext;
import jakarta.json.stream.JsonGenerator;
import jakarta.json.stream.JsonParser;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/**
 * Drop-in JSON-B integration (issue #317): the CDI {@link Jsonb} bean is
 * the jjq provider, honors {@link JsonbConfigCustomizer} beans, and
 * resolves adapter/serializer/deserializer classes as ArC beans with
 * injected dependencies.
 */
class JjqJsonbIntegrationTest {

    public static class NamePojo {
        public String firstName = "Ada";

        public NamePojo() {}
    }

    @ApplicationScoped
    public static class NamingCustomizer implements JsonbConfigCustomizer {
        @Override
        public void customize(JsonbConfig config) {
            config.withPropertyNamingStrategy(PropertyNamingStrategy.LOWER_CASE_WITH_DASHES);
        }
    }

    public static class InjectedHelper {
        public String prefix() {
            return "cdi:";
        }
    }

    public static class Box {
        public String raw;

        public Box() {}

        public Box(String raw) {
            this.raw = raw;
        }
    }

    public static class BoxAdapter implements JsonbAdapter<Box, String> {
        @Inject
        InjectedHelper helper;

        @Override
        public String adaptToJson(Box box) {
            return helper.prefix() + box.raw;
        }

        @Override
        public Box adaptFromJson(String value) {
            return new Box(value.substring(helper.prefix().length()));
        }
    }

    public static class BoxPayload {
        @JsonbTypeAdapter(BoxAdapter.class)
        public Box value;

        public BoxPayload() {}

        public BoxPayload(Box value) {
            this.value = value;
        }
    }

    public static class SerHelper {
        public String suffix() {
            return ":ser";
        }
    }

    public static class SerPayload {
        @JsonbTypeSerializer(PayloadSerializer.class)
        @JsonbTypeDeserializer(PayloadDeserializer.class)
        public String value;

        public SerPayload() {}

        public SerPayload(String value) {
            this.value = value;
        }
    }

    public static class PayloadSerializer implements JsonbSerializer<String> {
        @Inject
        SerHelper helper;

        @Override
        public void serialize(String value, JsonGenerator generator, SerializationContext ctx) {
            generator.write(value + helper.suffix());
        }
    }

    public static class PayloadDeserializer implements JsonbDeserializer<String> {
        @Inject
        SerHelper helper;

        @Override
        public String deserialize(JsonParser parser, DeserializationContext ctx, Type type) {
            parser.next();
            String value = parser.getString();
            return value.substring(0, value.length() - helper.suffix().length());
        }
    }

    public static class Wrapper {
        public Box box;

        public Wrapper() {}

        public Wrapper(Box box) {
            this.box = box;
        }
    }

    public static class WrapperAdapter implements JsonbAdapter<Wrapper, String> {
        @Inject
        BoxAdapter boxAdapter;

        @Override
        public String adaptToJson(Wrapper wrapper) {
            return boxAdapter.adaptToJson(wrapper.box);
        }

        @Override
        public Wrapper adaptFromJson(String value) {
            return new Wrapper(boxAdapter.adaptFromJson(value));
        }
    }

    public static class WrapperPayload {
        @JsonbTypeAdapter(WrapperAdapter.class)
        public Wrapper value;

        public WrapperPayload() {}

        public WrapperPayload(Wrapper value) {
            this.value = value;
        }
    }

    @Path("/jsonb-jjq")
    public static class Resource {
        @POST
        @Path("/naming")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public NamePojo naming(NamePojo input) {
            return input;
        }

        @POST
        @Path("/adapter")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public BoxPayload adapter(BoxPayload input) {
            return input;
        }

        @POST
        @Path("/chain")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public WrapperPayload chain(WrapperPayload input) {
            return input;
        }

        @POST
        @Path("/serializer")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.APPLICATION_JSON)
        public SerPayload serializer(SerPayload input) {
            return input;
        }
    }

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .setForcedDependencies(List.of(
                    Dependency.of("io.quarkus", "quarkus-rest-jsonb", Version.getVersion()),
                    Dependency.of("io.quarkus", "quarkus-rest-jsonb-deployment", Version.getVersion())))
            .withApplicationRoot(jar -> jar.addClasses(
                    NamePojo.class, NamingCustomizer.class,
                    InjectedHelper.class, Box.class, BoxAdapter.class, BoxPayload.class,
                    SerHelper.class, SerPayload.class, PayloadSerializer.class,
                    PayloadDeserializer.class, Wrapper.class, WrapperAdapter.class,
                    WrapperPayload.class, Resource.class));

    @Inject
    Jsonb jsonb;

    @Test
    void cdiJsonbBeanIsJjqProviderAndHonorsConfigCustomizer() {
        assertTrue(ClientProxy.unwrap(jsonb) instanceof JjqJsonb,
                "Quarkus Jsonb bean should be backed by jjq-jsonb, was " + jsonb.getClass());
        String json = jsonb.toJson(new NamePojo());
        assertEquals("{\"first-name\":\"Ada\"}", json);
        NamePojo parsed = jsonb.fromJson("{\"first-name\":\"Grace\"}", NamePojo.class);
        assertEquals("Grace", parsed.firstName);
    }

    @Test
    void adapterAndSerializerComponentsAreArCBeansWithInjectedDependencies() {
        given()
                .contentType("application/json")
                .body("{\"value\":\"cdi:abc\"}")
                .when().post("/jsonb-jjq/adapter")
                .then()
                .statusCode(200)
                .body("value", equalTo("cdi:abc"));

        given()
                .contentType("application/json")
                .body("{\"value\":\"hello:ser\"}")
                .when().post("/jsonb-jjq/serializer")
                .then()
                .statusCode(200)
                .body("value", equalTo("hello:ser"));

        given()
                .contentType("application/json")
                .body("{\"value\":\"cdi:chain\"}")
                .when().post("/jsonb-jjq/chain")
                .then()
                .statusCode(200)
                .body("value", equalTo("cdi:chain"));

        given()
                .contentType("application/json")
                .body("{\"first-name\":\"Bob\"}")
                .when().post("/jsonb-jjq/naming")
                .then()
                .statusCode(200)
                .body("first-name", equalTo("Bob"));
    }

    @Test
    void restRoundTripUsesJjqJsonbCustomizer() {
        given()
                .contentType("application/json")
                .body("{\"value\":\"hello:ser\"}")
                .when().post("/jsonb-jjq/serializer")
                .then()
                .statusCode(200)
                .body("value", equalTo("hello:ser"));
    }
}
