package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.quarkus.test.ViewResource;
import io.hyperfoil.tools.jjq.quarkus.test.Views;
import io.hyperfoil.tools.jjq.quarkus.test.ViewedGreeting;
import io.hyperfoil.tools.jjq.quarkus.test.ViewedGreeting_JqMapping;
import io.quarkus.test.QuarkusExtensionTest;

/**
 * Endpoint/parameter {@code @JsonView} dispatch through the Quarkus REST
 * providers (issue #297). Default-view inclusion stays enabled here.
 */
class JjqViewTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(ViewResource.class,
                    Views.class, Views.Public.class, Views.Internal.class,
                    ViewedGreeting.class, ViewedGreeting_JqMapping.class));

    @Test
    void publicViewHidesInternalProperties() {
        String json = given()
                .when().get("/views/public")
                .then().statusCode(200)
                .extract().asString();
        assertTrue(json.contains("\"name\":\"ann\""), json);
        assertTrue(json.contains("\"plain\":\"plain\""), json);
        assertFalse(json.contains("secret"), json);
    }

    @Test
    void internalViewIncludesEveryProperty() {
        given()
                .when().get("/views/internal")
                .then().statusCode(200)
                .body("name", equalTo("ann"))
                .body("secret", equalTo("secret"))
                .body("plain", equalTo("plain"));
    }

    @Test
    void requestViewFiltersDeserialization() {
        String json = given()
                .contentType("application/json")
                .body("{\"name\":\"ann\",\"secret\":\"s\",\"plain\":\"p\"}")
                .when().post("/views/public")
                .then().statusCode(200)
                .extract().asString();
        assertTrue(json.contains("\"name\":\"ann\""), json);
        assertFalse(json.contains("secret"), json);
    }

    @Test
    void parameterViewFiltersDeserialization() {
        given()
                .contentType("application/json")
                .body("{\"name\":\"ann\",\"secret\":\"s\",\"plain\":\"p\"}")
                .when().post("/views/parameter")
                .then().statusCode(200)
                .body("name", equalTo("ann"))
                .body("secret", equalTo(null))
                .body("plain", equalTo("p"));
    }

    @Test
    void parameterViewWinsOverMethodViewOnDeserialization() {
        given()
                .contentType("application/json")
                .body("{\"name\":\"ann\",\"secret\":\"s\",\"plain\":\"p\"}")
                .when().post("/views/asymmetric")
                .then().statusCode(200)
                .body("name", equalTo("ann"))
                .body("secret", equalTo(null))
                .body("plain", equalTo("p"));
    }

    @Test
    void internalViewBindsAndWritesSecret() {
        given()
                .contentType("application/json")
                .body("{\"name\":\"ann\",\"secret\":\"s\",\"plain\":\"p\"}")
                .when().post("/views/internal")
                .then().statusCode(200)
                .body("secret", equalTo("s"));
    }
}
