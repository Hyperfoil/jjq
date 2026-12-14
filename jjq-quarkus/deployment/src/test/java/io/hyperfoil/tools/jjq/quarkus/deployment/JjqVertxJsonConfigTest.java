package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.quarkus.test.SnakeGreeting;
import io.hyperfoil.tools.jjq.quarkus.test.SnakeGreeting_JqMapping;
import io.quarkus.test.QuarkusExtensionTest;
import io.vertx.core.json.JsonObject;

/** The Vert.x codec must use the configured CDI mapper, not a fresh default. */
class JjqVertxJsonConfigTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .overrideConfigKey("quarkus.jjq.property-naming-strategy", "SNAKE_CASE")
            .withApplicationRoot(jar -> jar.addClasses(
                    SnakeGreeting.class, SnakeGreeting_JqMapping.class));

    @Test
    void jsonObjectMapFromUsesConfiguredNamingStrategy() {
        JsonObject json = JsonObject.mapFrom(new SnakeGreeting("x"));
        assertTrue(json.containsKey("some_value"), () -> "actual: " + json);
    }
}
