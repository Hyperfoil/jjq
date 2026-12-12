package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.quarkus.test.BodyEdgeResource;
import io.hyperfoil.tools.jjq.quarkus.test.CharsetResource;
import io.hyperfoil.tools.jjq.quarkus.test.DefaultJsonResource;
import io.hyperfoil.tools.jjq.quarkus.test.Greeting;
import io.hyperfoil.tools.jjq.quarkus.test.Greeting_JqMapping;
import io.restassured.response.Response;
import io.quarkus.test.QuarkusExtensionTest;

/**
 * HTTP-level parity with {@code quarkus-rest-jackson}: default JSON
 * produces, {@code text/json}, non-UTF-8 charsets, and optional/primitive
 * body edges (issue #296).
 */
class JjqHttpParityTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(
                    Greeting.class, Greeting_JqMapping.class,
                    DefaultJsonResource.class, CharsetResource.class,
                    BodyEdgeResource.class));

    @Test
    void endpointsWithoutProducesDefaultToJson() {
        given()
                .when().get("/default-json")
                .then()
                .statusCode(200)
                .header("Content-Type", containsString("application/json"))
                .body("message", equalTo("hi"))
                .body("count", equalTo(1));
    }

    @Test
    void endpointsWithoutConsumesBindJson() {
        given()
                .contentType("application/json")
                .body("{\"message\":\"echo\",\"count\":4}")
                .when().post("/default-json")
                .then()
                .statusCode(200)
                .body("message", equalTo("echo"))
                .body("count", equalTo(4));
    }

    @Test
    void textJsonRequestBodiesAreMatched() {
        given()
                .contentType("text/json")
                .body("{\"message\":\"text-body\",\"count\":3}")
                .when().post("/default-json")
                .then()
                .statusCode(200)
                .body("message", equalTo("text-body"));
    }

    @Test
    void textJsonIsMatched() {
        given()
                .accept("text/json")
                .when().get("/default-json/text")
                .then()
                .statusCode(200)
                .body("message", equalTo("text"))
                .body("count", equalTo(2));
    }

    @Test
    void iso88591RequestAndResponse() {
        byte[] body = "{\"message\":\"café\",\"count\":1}"
                .getBytes(StandardCharsets.ISO_8859_1);
        Response response = given()
                .contentType("application/json; charset=ISO-8859-1")
                .body(body)
                .when().post("/charset/latin")
                .then()
                .statusCode(200)
                .extract().response();
        assertTrue(response.getHeader("Content-Type").contains("charset=ISO-8859-1"),
                response.getHeader("Content-Type"));
        assertTrue(new String(response.asByteArray(), StandardCharsets.ISO_8859_1)
                        .contains("\"café\""),
                "response should be encoded in ISO-8859-1");
    }

    @Test
    void emptyBodyTargetingOptionalBindsEmpty() {
        given()
                .contentType("application/json")
                .when().post("/body-edge/optional")
                .then()
                .statusCode(200)
                .body(equalTo("empty"));
    }

    @Test
    void nullBodyTargetingOptionalBindsEmpty() {
        given()
                .contentType("application/json")
                .body("null")
                .when().post("/body-edge/optional")
                .then()
                .statusCode(200)
                .body(equalTo("empty"));
    }

    @Test
    void emptyBodyTargetingPrimitiveIsRejected() {
        given()
                .contentType("application/json")
                .when().post("/body-edge/primitive")
                .then()
                .statusCode(400);
    }

    @Test
    void nullBodyTargetingPrimitiveIsRejected() {
        given()
                .contentType("application/json")
                .body("null")
                .when().post("/body-edge/primitive")
                .then()
                .statusCode(400);
    }
}
