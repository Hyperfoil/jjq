package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.quarkus.test.ApiDoc;
import io.hyperfoil.tools.jjq.quarkus.test.ApiDoc_JqMapping;
import io.hyperfoil.tools.jjq.quarkus.test.Circle;
import io.hyperfoil.tools.jjq.quarkus.test.Circle_JqMapping;
import io.hyperfoil.tools.jjq.quarkus.test.OpenApiResource;
import io.hyperfoil.tools.jjq.quarkus.test.Shape;
import io.hyperfoil.tools.jjq.quarkus.test.Square;
import io.hyperfoil.tools.jjq.quarkus.test.Square_JqMapping;
import io.quarkus.test.QuarkusExtensionTest;

/** SmallRye OpenAPI reflects native jjq annotations (#299). */
class JjqOpenApiTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(
                    ApiDoc.class, ApiDoc_JqMapping.class,
                    Shape.class, Circle.class, Circle_JqMapping.class,
                    Square.class, Square_JqMapping.class, OpenApiResource.class));

    @Test
    void nativeRenamesIgnoresRequiredAndNamingStrategyAppearInSchema() {
        given().accept("application/json")
                .when().get("/q/openapi")
                .then().statusCode(200)
                .body("components.schemas.ApiDoc.properties", hasKey("display-name"))
                .body("components.schemas.ApiDoc.properties", org.hamcrest.Matchers.not(hasKey("internal")))
                .body("components.schemas.ApiDoc.properties", hasKey("plain_field"))
                .body("components.schemas.ApiDoc.required", contains("count"));
    }

    @Test
    void nativePolymorphicFamilyAddsOneOfAndDiscriminator() {
        given().accept("application/json")
                .when().get("/q/openapi")
                .then().statusCode(200)
                .body("components.schemas.Shape.discriminator.propertyName", is("kind"))
                .body("components.schemas.Shape.oneOf", hasSize(2))
                .body("components.schemas.Shape.discriminator.mapping.Circle",
                        notNullValue());
    }
}
