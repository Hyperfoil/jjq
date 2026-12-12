package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.quarkus.test.CustomMapperProducer;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;

/**
 * An application-provided {@code @Produces @Singleton JqMapper} replaces
 * the extension producer via CDI 5 {@code @Reserve} instead of causing an
 * ambiguous-resolution failure (issue #295).
 */
class JjqCustomMapperTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(CustomMapperProducer.class));

    @Inject
    JqMapper mapper;

    @Test
    void applicationMapperWins() {
        // The custom producer enables pretty printing; the extension default
        // does not.
        assertTrue(mapper.toJson(Map.of("a", 1)).contains("\n"));
    }
}
