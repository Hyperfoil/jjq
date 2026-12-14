package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.quarkus.test.ApiDoc;
import io.hyperfoil.tools.jjq.quarkus.test.ApiDoc_JqMapping;
import io.hyperfoil.tools.jjq.quarkus.test.BaseDoc;
import io.hyperfoil.tools.jjq.quarkus.test.Circle;
import io.hyperfoil.tools.jjq.quarkus.test.Circle_JqMapping;
import io.hyperfoil.tools.jjq.quarkus.test.LegacyDoc;
import io.hyperfoil.tools.jjq.quarkus.test.OpenApiResource;
import io.hyperfoil.tools.jjq.quarkus.test.Point;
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
                    Point.class,
                    Square.class, Square_JqMapping.class, BaseDoc.class,
                    LegacyDoc.class, OpenApiResource.class));

    @Test
    void nativeRenamesIgnoresRequiredAndNamingStrategyAppearInSchema() {
        given().accept("application/json")
                .when().get("/q/openapi")
                .then().statusCode(200)
                .body("components.schemas.ApiDoc.properties", hasKey("display-name"))
                .body("components.schemas.ApiDoc.properties", hasKey("count"))
                .body("components.schemas.ApiDoc.properties", hasKey("plain_field"))
                .body("components.schemas.ApiDoc.properties", not(hasKey("internal")))
                .body("components.schemas.ApiDoc.required", contains("count"));
    }

    @Test
    void nativePolymorphicFamilyAddsOneOfDiscriminatorAndSubtypeSchemas() {
        given().accept("application/json")
                .when().get("/q/openapi")
                .then().statusCode(200)
                .body("components.schemas.Shape.discriminator.propertyName", is("kind"))
                .body("components.schemas.Shape.oneOf", hasSize(2))
                .body("components.schemas.Shape.discriminator.mapping.Circle",
                        notNullValue())
                .body("components.schemas.Shape.discriminator.mapping.Square",
                        notNullValue())
                // Unreferenced subtypes must still exist so the oneOf refs
                // do not dangle.
                .body("components.schemas", hasKey("Circle"))
                .body("components.schemas", hasKey("Square"))
                .body("components.schemas.Circle.properties.radius.type", is("number"))
                .body("components.schemas.Circle.properties.labels.type", is("object"))
                .body("components.schemas.Circle.properties.center.type", is("object"))
                .body("components.schemas.Circle.properties.bits.type", is("array"))
                .body("components.schemas.Circle.properties.bits.items.type", is("integer"))
                .body("components.schemas.Square.properties.side.type", is("number"));
    }

    @Test
    void plainRestModelsAndInheritedFieldsArePatched() {
        given().accept("application/json")
                .when().get("/q/openapi")
                .then().statusCode(200)
                .body("components.schemas.LegacyDoc.properties", hasKey("base_id"))
                .body("components.schemas.LegacyDoc.properties", hasKey("legacy_name"))
                .body("components.schemas.LegacyDoc.properties", not(hasKey("id")))
                .body("components.schemas.LegacyDoc.properties", not(hasKey("name")));
    }
}
