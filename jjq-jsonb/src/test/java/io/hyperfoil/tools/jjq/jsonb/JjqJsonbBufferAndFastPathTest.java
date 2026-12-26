package io.hyperfoil.tools.jjq.jsonb;

import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.GeneratedMapping;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqValue;
import jakarta.json.bind.JsonbConfig;
import jakarta.json.bind.JsonbException;
import jakarta.json.bind.adapter.JsonbAdapter;
import jakarta.json.bind.config.PropertyNamingStrategy;
import jakarta.json.bind.config.PropertyOrderStrategy;
import jakarta.json.bind.serializer.JsonbSerializer;
import jakarta.json.bind.serializer.SerializationContext;
import jakarta.json.stream.JsonGenerator;
import org.junit.jupiter.api.Test;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests {@link JjqJsonb#writeToBuffer}, {@link JjqJsonb#fromJsonBytes},
 * and {@link JjqJsonbBuilder#withGeneratedFastPaths} activation/fallback rules.
 */
class JjqJsonbBufferAndFastPathTest {

    public static class Item {
        private Long id;
        private String name;

        public Item() {}

        public Item(Long id, String name) {
            this.id = id;
            this.name = name;
        }

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
    }

    private static final Type LIST_OF_ITEM = new ParameterizedType() {
        @Override public Type[] getActualTypeArguments() { return new Type[]{Item.class}; }
        @Override public Type getRawType() { return List.class; }
        @Override public Type getOwnerType() { return null; }
    };

    private static final class CountingItemMapping extends GeneratedMapping<Item> {
        final AtomicInteger byteCalls = new AtomicInteger();

        @Override public Class<Item> type() { return Item.class; }
        @Override public boolean isFlatScalar() { return true; }

        @Override
        public Item fromJqValue(JqValue input, JqMapper mapper) {
            return reflectiveFromJqValue(mapper, Item.class, input);
        }

        @Override
        public JqValue toJqValue(Item instance, JqMapper mapper) {
            return reflectiveToJqValue(mapper, Item.class, instance);
        }

        @Override
        public void appendJsonBytes(Item instance, ByteOutput out, JqMapper mapper) {
            byteCalls.incrementAndGet();
            out.writeAsciiString("{\"id\":");
            if (instance.getId() == null) out.writeNull();
            else out.writeLong(instance.getId());
            if (instance.getName() != null) {
                out.writeAsciiString(",\"name\":");
                out.writeJsonString(instance.getName());
            }
            out.writeByte('}');
        }

        @Override
        public void appendJson(Item instance, StringBuilder sb, JqMapper mapper) {
            sb.append("{\"id\":").append(instance.getId());
            if (instance.getName() != null) {
                sb.append(",\"name\":\"").append(instance.getName()).append('"');
            }
            sb.append('}');
        }
    }

    private static final class CountingItemReader implements DirectReader<Item> {
        final AtomicInteger calls = new AtomicInteger();

        @Override public Class<Item> type() { return Item.class; }

        @Override
        public Item read(byte[] json, JqMapper mapper) {
            return read(json, 0, json.length, mapper);
        }

        @Override
        public Item read(byte[] json, int offset, int length, JqMapper mapper) {
            calls.incrementAndGet();
            return new Item(77L, "fast:" + length);
        }
    }

    @Test
    void writeToBufferHandlesNullObjectsListsFormattingStrictIjsonAndCharsets() {
        try (JjqJsonb jsonb = (JjqJsonb) new JjqJsonbBuilder().build()) {
            ByteOutput out = new ByteOutput(64);
            jsonb.writeToBuffer(null, out);
            assertEquals("null", new String(out.toByteArray(), StandardCharsets.UTF_8));

            out.reset();
            jsonb.writeToBuffer(new Item(1L, "Ada"), out);
            assertEquals("{\"id\":1,\"name\":\"Ada\"}",
                    new String(out.toByteArray(), StandardCharsets.UTF_8));

            out.reset();
            jsonb.writeToBuffer(List.of(new Item(1L, "Ada"), new Item(2L, null)), LIST_OF_ITEM, out);
            assertEquals("[{\"id\":1,\"name\":\"Ada\"},{\"id\":2}]",
                    new String(out.toByteArray(), StandardCharsets.UTF_8));
        }

        try (JjqJsonb pretty = (JjqJsonb) new JjqJsonbBuilder()
                .withConfig(new JsonbConfig().withFormatting(true)).build()) {
            ByteOutput out = new ByteOutput(64);
            pretty.writeToBuffer(new Item(1L, "Ada"), out);
            String rendered = new String(out.toByteArray(), StandardCharsets.UTF_8);
            assertTrue(rendered.contains("\n"), "pretty output must include newlines: " + rendered);
        }

        try (JjqJsonb strict = (JjqJsonb) new JjqJsonbBuilder()
                .withConfig(new JsonbConfig().withStrictIJSON(true)).build()) {
            ByteOutput out = new ByteOutput(64);
            assertThrows(JsonbException.class, () -> strict.writeToBuffer("scalar", out));
            strict.writeToBuffer(new Item(1L, "Ada"), out);
            assertEquals("{\"id\":1,\"name\":\"Ada\"}",
                    new String(out.toByteArray(), StandardCharsets.UTF_8));
        }

        try (JjqJsonb latin1 = (JjqJsonb) new JjqJsonbBuilder()
                .withConfig(new JsonbConfig().withEncoding("ISO-8859-1")).build()) {
            ByteOutput out = new ByteOutput(64);
            latin1.writeToBuffer(new Item(1L, "caf\u00e9"), out);
            assertEquals("{\"id\":1,\"name\":\"caf\u00e9\"}",
                    new String(out.toByteArray(), StandardCharsets.ISO_8859_1));
        }
    }

    @Test
    void fromJsonBytesDecodesSlicesListsEmptyAndMalformedInput() {
        try (JjqJsonb jsonb = (JjqJsonb) new JjqJsonbBuilder().build()) {
            byte[] padded = "XX{\"id\":42,\"name\":\"Grace\"}YY".getBytes(StandardCharsets.UTF_8);
            Item item = jsonb.fromJsonBytes(padded, 2, padded.length - 4, Item.class, true);
            assertEquals(42L, item.getId());
            assertEquals("Grace", item.getName());

            byte[] listPadded = "   [{\"id\":1,\"name\":\"A\"},{\"id\":2,\"name\":\"B\"}]   "
                    .getBytes(StandardCharsets.UTF_8);
            List<Item> list = jsonb.fromJsonBytes(listPadded, 3, listPadded.length - 6, LIST_OF_ITEM, true);
            assertEquals(2, list.size());
            assertEquals("B", list.get(1).getName());

            assertNull(jsonb.fromJsonBytes(new byte[0], 0, 0, Item.class, true));

            byte[] bad = "{broken".getBytes(StandardCharsets.UTF_8);
            JsonbException ex = assertThrows(JsonbException.class,
                    () -> jsonb.fromJsonBytes(bad, 0, bad.length, Item.class, false));
            assertInstanceOf(IllegalArgumentException.class, ex.getCause());
        }
    }

    @Test
    void generatedFastPathsActivateUnderDefaultConfig() {
        CountingItemMapping mapping = new CountingItemMapping();
        CountingItemReader reader = new CountingItemReader();
        try (JjqJsonb jsonb = (JjqJsonb) new JjqJsonbBuilder()
                .withGeneratedFastPaths(List.of(mapping), List.of(reader), Map.of(), Map.of())
                .build()) {
            assertTrue(jsonb.generatedFastPathDisableReasons().isEmpty());
            assertEquals(1, jsonb.activeGeneratedMappingCount());
            assertEquals(1, jsonb.activeDirectReaderCount());
            assertEquals(0, jsonb.activeDirectListReaderCount());
            assertEquals(0, jsonb.activeDirectArrayReaderCount());

            ByteOutput out = new ByteOutput(64);
            jsonb.writeToBuffer(List.of(new Item(1L, "Ada"), new Item(2L, "Grace")), out);
            assertEquals(2, mapping.byteCalls.get());
            assertEquals("[{\"id\":1,\"name\":\"Ada\"},{\"id\":2,\"name\":\"Grace\"}]",
                    new String(out.toByteArray(), StandardCharsets.UTF_8));

            byte[] payload = "PAD{\"id\":9,\"name\":\"X\"}PAD".getBytes(StandardCharsets.UTF_8);
            Item decoded = jsonb.fromJsonBytes(payload, 3, payload.length - 6, Item.class, true);
            assertEquals(1, reader.calls.get());
            assertEquals(77L, decoded.getId());
        }
    }

    @Test
    void nonDefaultJsonbConfigDisablesGeneratedFastPaths() {
        List<JsonbConfig> nonDefaultConfigs = List.of(
                new JsonbConfig().withNullValues(true),
                new JsonbConfig().withPropertyNamingStrategy(PropertyNamingStrategy.LOWER_CASE_WITH_DASHES),
                new JsonbConfig().withPropertyOrderStrategy(PropertyOrderStrategy.REVERSE),
                new JsonbConfig().withStrictIJSON(true),
                new JsonbConfig().withDateFormat("yyyy/MM/dd", null),
                new JsonbConfig().withAdapters(new JsonbAdapter<Integer, String>() {
                    @Override public String adaptToJson(Integer obj) { return String.valueOf(obj); }
                    @Override public Integer adaptFromJson(String obj) { return Integer.valueOf(obj); }
                }));

        for (JsonbConfig cfg : nonDefaultConfigs) {
            CountingItemMapping mapping = new CountingItemMapping();
            CountingItemReader reader = new CountingItemReader();
            try (JjqJsonb jsonb = (JjqJsonb) new JjqJsonbBuilder()
                    .withConfig(cfg)
                    .withGeneratedFastPaths(List.of(mapping), List.of(reader), Map.of(), Map.of())
                    .build()) {
                ByteOutput out = new ByteOutput(64);
                jsonb.writeToBuffer(new Item(1L, null), out);
                assertEquals(0, mapping.byteCalls.get(),
                        "generated mapping must be bypassed for config " + cfg.getAsMap());

                byte[] payload = "{\"id\":9,\"name\":\"X\"}".getBytes(StandardCharsets.UTF_8);
                Item decoded = jsonb.fromJsonBytes(payload, 0, payload.length, Item.class, true);
                assertEquals(0, reader.calls.get(),
                        "generated reader must be bypassed for config " + cfg.getAsMap());
                assertFalse(jsonb.generatedFastPathDisableReasons().isEmpty(),
                        "disable reasons must explain bypass for config " + cfg.getAsMap());
                assertEquals(0, jsonb.activeGeneratedMappingCount());
                assertEquals(0, jsonb.activeDirectReaderCount());
                assertEquals(9L, decoded.getId());
            }
        }
    }

    public static final class CustomJqValueSerializer implements JsonbSerializer<JqValue> {
        @Override
        public void serialize(JqValue value, JsonGenerator generator, SerializationContext ctx) {
            generator.write(value.toJsonString());
        }
    }

    @Test
    void fastPathDiagnosticsNameOffendingSerializersAndAllowFrameworkTypes() {
        try (JjqJsonb jsonb = (JjqJsonb) new JjqJsonbBuilder()
                .withConfig(new JsonbConfig().withSerializers(new CustomJqValueSerializer()))
                .withGeneratedFastPaths(List.of(new CountingItemMapping()), List.of(), Map.of(), Map.of())
                .build()) {
            List<String> reasons = jsonb.generatedFastPathDisableReasons();
            assertEquals(1, reasons.size(), reasons.toString());
            assertTrue(reasons.get(0).contains(JqValue.class.getName()), reasons.get(0));
            assertTrue(reasons.get(0).contains(CustomJqValueSerializer.class.getName()), reasons.get(0));
            assertEquals(0, jsonb.activeGeneratedMappingCount());
        }

        assertTrue(JjqJsonbBridge.isAllowlistedFrameworkKeyName("io.vertx.core.json.JsonObject"));
        assertTrue(JjqJsonbBridge.isAllowlistedFrameworkKeyName("io.vertx.core.json.JsonArray"));
        assertTrue(JjqJsonbBridge.isAllowlistedFrameworkKeyName("io.quarkiverse.httpproblem.HttpProblem"));
        assertFalse(JjqJsonbBridge.isAllowlistedFrameworkKeyName(JqValue.class.getName()));
    }
}
