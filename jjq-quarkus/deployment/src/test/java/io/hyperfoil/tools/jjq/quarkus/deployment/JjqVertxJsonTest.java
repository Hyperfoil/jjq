package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.quarkus.test.Greeting;
import io.hyperfoil.tools.jjq.quarkus.test.Greeting_JqMapping;
import io.quarkus.test.QuarkusExtensionTest;
import io.vertx.core.json.Json;
import io.vertx.core.json.JsonObject;

/** Vert.x JsonCodec integration (#300). */
class JjqVertxJsonTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(
                    Greeting.class, Greeting_JqMapping.class));

    @Test
    void jsonObjectMapFromAndMapToUseJjq() {
        JsonObject json = JsonObject.mapFrom(new Greeting("hello", 2));
        assertEquals("hello", json.getString("message"));
        assertEquals(2, json.getInteger("count"));

        Greeting back = json.mapTo(Greeting.class);
        assertEquals(new Greeting("hello", 2), back);
    }

    @Test
    void jsonEncodeAndDecodeUseJjq() {
        String encoded = Json.encode(new Greeting("hi", 3));
        assertEquals("{\"message\":\"hi\",\"count\":3}", encoded);
        assertEquals(new Greeting("hi", 3), Json.decodeValue(encoded, Greeting.class));
    }

    @Test
    void genericObjectDecodingProducesJavaMaps() {
        Object decoded = Json.decodeValue("{\"a\":1}", Object.class);
        assertTrue(decoded instanceof java.util.Map, () -> "actual: " + decoded);
        assertEquals(1L, ((Number) ((java.util.Map<?, ?>) decoded).get("a")).longValue());
    }

    @Test
    void vertxJsonObjectsRoundTripThroughJjq() {
        JsonObject json = new JsonObject().put("message", "nested").put("count", 4);
        Greeting greeting = json.mapTo(Greeting.class);
        assertEquals(new Greeting("nested", 4), greeting);
        assertEquals(json, JsonObject.mapFrom(greeting));
    }
}
