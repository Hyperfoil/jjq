package io.hyperfoil.tools.jjq.quarkus.deployment;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.quarkus.test.Greeting;
import io.hyperfoil.tools.jjq.quarkus.test.Greeting_JqMapping;
import io.hyperfoil.tools.jjq.quarkus.test.NdjsonResource;
import io.quarkus.test.QuarkusExtensionTest;

/**
 * Server-side {@code Multi<T>} streaming for {@code application/x-ndjson}
 * and {@code application/stream+json} (issue #296).
 */
class JjqNdjsonTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(
                    Greeting.class, Greeting_JqMapping.class, NdjsonResource.class));

    @Test
    void ndjsonStreamsOneObjectPerLine() {
        String body = given()
                .accept("application/x-ndjson")
                .when().get("/ndjson")
                .then()
                .statusCode(200)
                .header("Content-Type", containsString("application/x-ndjson"))
                .extract().asString();
        assertFalse(body.trim().startsWith("["), "NDJSON is not a JSON array: " + body);
        String[] lines = body.trim().split("\\n");
        assertEquals(2, lines.length, body);
        assertTrue(lines[0].contains("\"message\":\"a\""), body);
        assertTrue(lines[1].contains("\"message\":\"b\""), body);
    }

    @Test
    void streamJsonStreamsOneObjectPerLine() {
        String body = given()
                .accept("application/stream+json")
                .when().get("/ndjson/stream")
                .then()
                .statusCode(200)
                .header("Content-Type", containsString("application/stream+json"))
                .extract().asString();
        assertFalse(body.trim().startsWith("["), "stream+json is not a JSON array: " + body);
        String[] lines = body.trim().split("\\n");
        assertEquals(2, lines.length, body);
        assertTrue(lines[0].contains("\"message\":\"c\""), body);
        assertTrue(lines[1].contains("\"message\":\"d\""), body);
    }

    @Test
    void sseStreamsJsonEventData() {
        String body = given()
                .accept("text/event-stream")
                .when().get("/ndjson/sse")
                .then()
                .statusCode(200)
                .header("Content-Type", containsString("text/event-stream"))
                .extract().asString();
        assertTrue(body.contains("data:"), body);
        assertTrue(body.contains("\"message\":\"e\""), body);
        assertTrue(body.contains("\"message\":\"f\""), body);
    }

}
