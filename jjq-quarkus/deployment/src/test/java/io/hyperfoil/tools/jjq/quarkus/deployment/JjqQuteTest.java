package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.quarkus.qute.Engine;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;

/** Qute ValueResolver for native jjq values (#300). */
class JjqQuteTest {

    @RegisterExtension
    static final QuarkusExtensionTest UNIT_TEST = new QuarkusExtensionTest();

    @Inject
    Engine engine;

    @Test
    void templatesNavigateObjectsArraysAndFallbacks() {
        JqValue data = JqValues.parse(
                "{\"name\":\"jjq\",\"nested\":{\"count\":3},\"items\":[10,20]}");
        String rendered = engine.parse(
                "{data.name.asString} {data.nested.count} {data.items.get(1)} "
                        + "{data.items.size} {data.missing ?: 'fallback'}")
                .data("data", data)
                .render();
        assertEquals("jjq 3 20 2 fallback", rendered);
    }

    @Test
    void templatesExposeShapeHelpers() {
        JqValue data = JqValues.parse("{\"items\":[1,2,3],\"empty\":{}}");
        String rendered = engine.parse(
                "{data.items.size} {data.items.isEmpty} {data.items.first} "
                        + "{data.items.last} {data.get('empty').isEmpty} "
                        + "{data.items.json}")
                .data("data", data)
                .render();
        assertEquals("3 false 1 3 true [1,2,3]", rendered);
    }
}
