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
                "{data.name} {data.nested.count} {data.items.get(1)} "
                        + "{data.items.size} {data.missing ?: 'fallback'}")
                .data("data", data)
                .render();
        assertEquals("jjq 3 20 2 fallback", rendered);
    }

    @Test
    void helpersDoNotShadowFieldsAndMissingValuesFallBack() {
        JqValue data = JqValues.parse("{\"first\":\"Alice\",\"last\":\"Smith\","
                + "\"empty\":{},\"items\":[1,2,3],\"none\":[],"
                + "\"obj\":{\"name\":\"x\"},"
                + "\"active\":false,\"nullable\":null}");
        String rendered = engine.parse(
                "{data.first} {data.last} {data.items.size} "
                        + "{data.items.isEmpty} {data.items.first} {data.items.last} "
                        + "{data.get('missing') ?: 'fallback'} "
                        + "{data.none.first ?: 'none'} "
                        + "{data.obj.first ?: 'not-array'} "
                        + "{#if data.active}yes{#else}no{/if} "
                        + "{data.nullable ?: 'default'} "
                        + "{data.get('empty').isEmpty} {data.items.json}")
                .data("data", data)
                .render();
        assertEquals("Alice Smith 3 false 1 3 fallback none not-array no "
                + "default true [1,2,3]", rendered);
    }
}
