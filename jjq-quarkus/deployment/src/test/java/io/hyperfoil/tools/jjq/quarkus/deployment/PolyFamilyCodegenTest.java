package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.mapper.KeyPolyConfig;
import io.hyperfoil.tools.jjq.mapper.PolyConfig;
import io.quarkus.gizmo2.ClassOutput;

/**
 * Codegen coverage for large polymorphic families (issue #287): the
 * producer must not fall back to fixed-arity {@code Map.of}/{@code List.of}
 * overloads capped at ten entries.
 */
class PolyFamilyCodegenTest {

    interface Base {
    }

    static class Sub0 implements Base {
    }

    static class Sub1 implements Base {
    }

    static class Sub2 implements Base {
    }

    static class Sub3 implements Base {
    }

    static class Sub4 implements Base {
    }

    static class Sub5 implements Base {
    }

    static class Sub6 implements Base {
    }

    static class Sub7 implements Base {
    }

    static class Sub8 implements Base {
    }

    static class Sub9 implements Base {
    }

    static class Sub10 implements Base {
    }

    private static final List<Class<? extends Base>> SUBTYPES = List.of(
            Sub0.class, Sub1.class, Sub2.class, Sub3.class, Sub4.class, Sub5.class,
            Sub6.class, Sub7.class, Sub8.class, Sub9.class, Sub10.class);

    @Test
    void emitsDiscriminatorFamilyBeyondTenSubtypes() {
        Map<String, Class<?>> subtypes = new LinkedHashMap<>();
        for (int i = 0; i < SUBTYPES.size(); i++) {
            subtypes.put("s" + i, SUBTYPES.get(i));
        }
        PolyConfig config = new PolyConfig("kind", subtypes);

        assertDoesNotThrow(() -> JjqProcessor.generateMapperProducer(
                ClassOutput.discarding(), List.of(), false, List.of(), List.of(), List.of(),
                Map.of(), Map.of(), Map.of(Base.class, config), Map.of(), false));
    }

    @Test
    void emitsKeyPresenceFamilyBeyondTenRules() {
        List<KeyPolyConfig.KeyRule> rules = new ArrayList<>();
        for (int i = 0; i < SUBTYPES.size(); i++) {
            rules.add(new KeyPolyConfig.KeyRule("k" + i, SUBTYPES.get(i)));
        }
        KeyPolyConfig config = new KeyPolyConfig(rules, Sub0.class);

        assertDoesNotThrow(() -> JjqProcessor.generateMapperProducer(
                ClassOutput.discarding(), List.of(), false, List.of(), List.of(), List.of(),
                Map.of(), Map.of(), Map.of(), Map.of(Base.class, config), false));
    }
}
