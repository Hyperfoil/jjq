package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.quarkus.runtime.JjqJsonbGeneratedRegistry;
import io.quarkus.builder.Version;
import io.quarkus.jsonb.JsonbConfigCustomizer;
import io.quarkus.maven.dependency.Dependency;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.json.bind.JsonbConfig;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/**
 * Verifies that a runtime {@link JsonbConfigCustomizer} enabling
 * {@code withNullValues(true)} cleanly disables build-time generated JSON-B
 * mappings so serialized responses honor the customizer's null-inclusion rule.
 */
class JjqJsonbRestCustomizerFallbackTest {

    public static class NullableHero {
        private Long id;
        private String otherName;

        public NullableHero() {}

        public NullableHero(Long id, String otherName) {
            this.id = id;
            this.otherName = otherName;
        }

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getOtherName() { return otherName; }
        public void setOtherName(String otherName) { this.otherName = otherName; }
    }

    @ApplicationScoped
    public static class NullValuesCustomizer implements JsonbConfigCustomizer {
        @Override
        public void customize(JsonbConfig config) {
            config.withNullValues(true);
        }
    }

    @Path("/jsonb-nulls")
    public static class NullsResource {
        @GET
        @Produces(MediaType.APPLICATION_JSON)
        public NullableHero hero() {
            return new NullableHero(1L, null);
        }
    }

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .setForcedDependencies(List.of(
                    Dependency.of("io.quarkus", "quarkus-rest-jsonb", Version.getVersion()),
                    Dependency.of("io.quarkus", "quarkus-rest-jsonb-deployment", Version.getVersion())))
            .withApplicationRoot(jar -> jar.addClasses(
                    NullableHero.class, NullValuesCustomizer.class, NullsResource.class));

    @Inject
    Instance<JjqJsonbGeneratedRegistry> registries;

    @Test
    void customizerWithNullValuesOverridesGeneratedMappingCleanly() {
        assertTrue(registries.isResolvable(),
                "build-time registry still generated, runtime customizer gates activation");
        given()
                .when().get("/jsonb-nulls")
                .then()
                .statusCode(200)
                .body(equalTo("{\"id\":1,\"otherName\":null}"));
    }
}
