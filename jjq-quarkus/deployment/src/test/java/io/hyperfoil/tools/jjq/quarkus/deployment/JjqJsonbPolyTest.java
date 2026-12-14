package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.quarkus.test.JsonbCircle;
import io.hyperfoil.tools.jjq.quarkus.test.JsonbPolyResource;
import io.hyperfoil.tools.jjq.quarkus.test.JsonbShape;
import io.hyperfoil.tools.jjq.quarkus.test.JsonbSquare;
import io.quarkus.test.QuarkusExtensionTest;

/** JSON-B @JsonbTypeInfo/@JsonbSubtype families resolve at augmentation time. */
class JjqJsonbPolyTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(
                    JsonbShape.class, JsonbCircle.class, JsonbSquare.class,
                    JsonbPolyResource.class));

    @Test
    void jsonbCircleRoundTrips() {
        given()
                .contentType("application/json")
                .body("{\"kind\":\"circle\",\"radius\":2.5}")
                .when().post("/jsonb-poly")
                .then()
                .statusCode(200)
                .body("kind", equalTo("circle"))
                .body("radius", equalTo(2.5f));
    }

    @Test
    void jsonbSquareRoundTrips() {
        given()
                .contentType("application/json")
                .body("{\"kind\":\"square\",\"side\":3.0}")
                .when().post("/jsonb-poly")
                .then()
                .statusCode(200)
                .body("kind", equalTo("square"))
                .body("side", equalTo(3));
    }

    @Test
    void unknownJsonbAliasIsBadRequest() {
        given()
                .contentType("application/json")
                .body("{\"kind\":\"triangle\",\"base\":1.0}")
                .when().post("/jsonb-poly")
                .then()
                .statusCode(400);
    }
}
