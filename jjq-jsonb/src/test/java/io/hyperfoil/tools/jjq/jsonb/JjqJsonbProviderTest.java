package io.hyperfoil.tools.jjq.jsonb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbConfig;
import jakarta.json.bind.JsonbException;
import jakarta.json.bind.spi.JsonbProvider;

/**
 * Standalone contract checks for the JSON-B provider entry point. The full
 * specification surface is exercised by the official TCK through Surefire's
 * {@code dependenciesToScan} configuration.
 */
class JjqJsonbProviderTest {

    public static class Sample {
        public String zeta = "z";
        public int alpha = 1;
        public String nullable = null;
    }

    @Test
    void serviceLoaderDiscoversProviderAndBuilderCreatesImplementation() throws Exception {
        assertInstanceOf(JjqJsonbProvider.class, JsonbProvider.provider());
        try (Jsonb jsonb = JsonbBuilder.create()) {
            assertInstanceOf(JjqJsonb.class, jsonb);
        }
    }

    @Test
    void defaultsOmitNullsAndUseLexicographicalOrder() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            assertEquals("{\"alpha\":1,\"zeta\":\"z\"}", jsonb.toJson(new Sample()));
        }
    }

    @Test
    void nullValuesConfigKeepsNulls() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withNullValues(true))) {
            assertEquals("{\"alpha\":1,\"nullable\":null,\"zeta\":\"z\"}",
                    jsonb.toJson(new Sample()));
        }
    }

    public static class Node {
        public String name;
        public Node next;
    }

    @Test
    void circularReferencesFailWithJsonbException() throws Exception {
        Node a = new Node();
        a.name = "a";
        Node b = new Node();
        b.name = "b";
        a.next = b;
        b.next = a;
        try (Jsonb jsonb = JsonbBuilder.create()) {
            assertThrows(JsonbException.class, () -> jsonb.toJson(a));
        }
    }

    @Test
    void strictIjsonRejectsTopLevelScalars() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withStrictIJSON(true))) {
            assertThrows(JsonbException.class, () -> jsonb.toJson("scalar"));
        }
    }
}
