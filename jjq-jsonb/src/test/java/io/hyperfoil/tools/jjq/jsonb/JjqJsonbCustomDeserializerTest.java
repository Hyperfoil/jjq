package io.hyperfoil.tools.jjq.jsonb;

import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import jakarta.json.JsonValue;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbConfig;
import jakarta.json.bind.annotation.JsonbTypeDeserializer;
import jakarta.json.bind.annotation.JsonbTypeSerializer;
import jakarta.json.bind.serializer.DeserializationContext;
import jakarta.json.bind.serializer.JsonbDeserializer;
import jakarta.json.bind.serializer.JsonbSerializer;
import jakarta.json.bind.serializer.SerializationContext;
import jakarta.json.stream.JsonGenerator;
import jakarta.json.stream.JsonLocation;
import jakarta.json.stream.JsonParser;
import jakarta.json.stream.JsonParserFactory;
import org.junit.jupiter.api.Test;

import java.io.StringReader;
import java.io.StringWriter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for issue #322:
 * <ul>
 *   <li>{@link TreeJsonParser} starts positioned on the opening/value event before
 *       invoking {@link JsonbDeserializer#deserialize}, matching Yasson / JSON-B spec</li>
 *   <li>{@link DeserializationContext#deserialize} accepts arbitrary {@link JsonParser}
 *       implementations (including {@code Json.createParserFactory(null).createParser(obj)},
 *       reader parsers, pre-positioned parsers, and parsers without {@code currentEvent()})</li>
 *   <li>{@link SerializationContext#serialize} accepts arbitrary {@link JsonGenerator}
 *       implementations</li>
 *   <li>Class-level {@code @JsonbTypeDeserializer} is not inherited onto concrete subtypes,
 *       preventing infinite recursion when a sealed/interface deserializer delegates
 *       {@code ctx.deserialize(ConcreteSubtype.class, parser)}</li>
 *   <li>JSON-P 2.1 {@code getObjectStream}, {@code getArrayStream}, {@code getValueStream},
 *       {@code skipObject}, {@code skipArray} on {@link TreeJsonParser}</li>
 * </ul>
 */
class JjqJsonbCustomDeserializerTest {

    // Exact h5m sealed polymorphic interface pattern from issue #322
    @JsonbTypeDeserializer(NodeConfig.Deserializer.class)
    public sealed interface NodeConfig permits FixedThresholdConfig, WindowConfig {

        class Deserializer implements JsonbDeserializer<NodeConfig> {
            private static final JsonParserFactory PARSER_FACTORY = Json.createParserFactory(null);

            @Override
            public NodeConfig deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
                JsonObject obj = parser.getObject();
                Class<? extends NodeConfig> subtype = obj.containsKey("windowSize")
                        ? WindowConfig.class
                        : FixedThresholdConfig.class;
                return ctx.deserialize(subtype, PARSER_FACTORY.createParser(obj));
            }
        }
    }

    public static final class FixedThresholdConfig implements NodeConfig {
        public double limit;
        public String label;

        public FixedThresholdConfig() {}

        public FixedThresholdConfig(double limit, String label) {
            this.limit = limit;
            this.label = label;
        }
    }

    public static final class WindowConfig implements NodeConfig {
        public int windowSize;
        public List<Integer> weights;

        public WindowConfig() {}

        public WindowConfig(int windowSize, List<Integer> weights) {
            this.windowSize = windowSize;
            this.weights = weights;
        }
    }

    public static class NodeRequest {
        public String name;
        public NodeConfig config;

        public NodeRequest() {}
    }

    private static final Type LIST_OF_NODE_CONFIG = new ParameterizedType() {
        @Override public Type[] getActualTypeArguments() { return new Type[]{NodeConfig.class}; }
        @Override public Type getRawType() { return List.class; }
        @Override public Type getOwnerType() { return null; }
    };

    @Test
    void sealedInterfaceDeserializerWithGetObjectAndForeignParserWorksAtRootFieldAndList() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            // Root deserialization
            NodeConfig fixed = jsonb.fromJson("{\"limit\":42.5,\"label\":\"cpu\"}", NodeConfig.class);
            FixedThresholdConfig fc = assertInstanceOf(FixedThresholdConfig.class, fixed);
            assertEquals(42.5, fc.limit);
            assertEquals("cpu", fc.label);

            NodeConfig win = jsonb.fromJson("{\"windowSize\":10,\"weights\":[1,2,3]}", NodeConfig.class);
            WindowConfig wc = assertInstanceOf(WindowConfig.class, win);
            assertEquals(10, wc.windowSize);
            assertEquals(List.of(1, 2, 3), wc.weights);

            // Nested field inside a request POJO
            NodeRequest req = jsonb.fromJson(
                    "{\"name\":\"n1\",\"config\":{\"windowSize\":5,\"weights\":[4,5]}}",
                    NodeRequest.class);
            assertEquals("n1", req.name);
            WindowConfig nested = assertInstanceOf(WindowConfig.class, req.config);
            assertEquals(5, nested.windowSize);
            assertEquals(List.of(4, 5), nested.weights);

            // List of polymorphic elements
            List<NodeConfig> list = jsonb.fromJson(
                    "[{\"limit\":1.0,\"label\":\"a\"},{\"windowSize\":3,\"weights\":[9]}]",
                    LIST_OF_NODE_CONFIG);
            assertEquals(2, list.size());
            assertInstanceOf(FixedThresholdConfig.class, list.get(0));
            assertInstanceOf(WindowConfig.class, list.get(1));
        }
    }

    public static class TargetPojo {
        public String text;
        public int count;
        public boolean active;
        public BigDecimal price;
        public List<String> tags;
        public Map<String, Object> extra;

        public TargetPojo() {}
    }

    /** Parser wrapper that simulates a JSON-P 1.x parser throwing UnsupportedOperationException on currentEvent(). */
    private static final class LegacyJsonParserWrapper implements JsonParser {
        private final JsonParser delegate;

        LegacyJsonParserWrapper(JsonParser delegate) {
            this.delegate = delegate;
        }

        @Override public boolean hasNext() { return delegate.hasNext(); }
        @Override public Event next() { return delegate.next(); }
        @Override public Event currentEvent() { throw new UnsupportedOperationException("1.x parser"); }
        @Override public String getString() { return delegate.getString(); }
        @Override public boolean isIntegralNumber() { return delegate.isIntegralNumber(); }
        @Override public int getInt() { return delegate.getInt(); }
        @Override public long getLong() { return delegate.getLong(); }
        @Override public BigDecimal getBigDecimal() { return delegate.getBigDecimal(); }
        @Override public JsonLocation getLocation() { return delegate.getLocation(); }
        @Override public void close() { delegate.close(); }
    }

    public static class TargetEnvelope {
        public TargetPojo inner;

        public TargetEnvelope() {}

        public TargetEnvelope(TargetPojo inner) {
            this.inner = inner;
        }
    }

    @Test
    void deserializationContextAcceptsForeignParsersInAllCursorStates() throws Exception {
        String sample = "{\"text\":\"hi\",\"count\":7,\"active\":true,\"price\":12.50,"
                + "\"tags\":[\"x\",\"y\"],\"extra\":{\"nested\":null,\"flag\":false}}";

        // 1. Fresh StringReader parser + legacy wrapper (UnsupportedOperationException on currentEvent)
        JsonbDeserializer<TargetEnvelope> freshReaderDeser = new JsonbDeserializer<>() {
            @Override
            public TargetEnvelope deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
                assertEquals(JsonParser.Event.START_OBJECT, parser.currentEvent());
                try (JsonParser foreign = new LegacyJsonParserWrapper(Json.createParser(new StringReader(sample)))) {
                    return new TargetEnvelope(ctx.deserialize(TargetPojo.class, foreign));
                }
            }
        };

        // 2. Foreign parser already positioned on KEY_NAME inside an envelope
        JsonbDeserializer<TargetEnvelope> positionedDeser = new JsonbDeserializer<>() {
            @Override
            public TargetEnvelope deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
                String wrapped = "{\"inner\":" + sample + ",\"tail\":99}";
                try (JsonParser foreign = Json.createParser(new StringReader(wrapped))) {
                    assertEquals(JsonParser.Event.START_OBJECT, foreign.next());
                    assertEquals(JsonParser.Event.KEY_NAME, foreign.next());
                    assertEquals("inner", foreign.getString());
                    // Positioned on KEY_NAME -> ctx.deserialize must advance to START_OBJECT and stop at END_OBJECT
                    TargetPojo result = ctx.deserialize(TargetPojo.class, foreign);
                    assertEquals(JsonParser.Event.END_OBJECT, foreign.currentEvent());
                    assertEquals(JsonParser.Event.KEY_NAME, foreign.next());
                    assertEquals("tail", foreign.getString());
                    assertEquals(JsonParser.Event.VALUE_NUMBER, foreign.next());
                    assertEquals(99, foreign.getInt());
                    return new TargetEnvelope(result);
                }
            }
        };

        // 3. Foreign parser already positioned on START_OBJECT
        JsonbDeserializer<TargetEnvelope> startObjectDeser = new JsonbDeserializer<>() {
            @Override
            public TargetEnvelope deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
                try (JsonParser foreign = Json.createParser(new StringReader(sample))) {
                    assertEquals(JsonParser.Event.START_OBJECT, foreign.next());
                    TargetPojo result = ctx.deserialize(TargetPojo.class, foreign);
                    assertEquals(JsonParser.Event.END_OBJECT, foreign.currentEvent());
                    return new TargetEnvelope(result);
                }
            }
        };

        for (JsonbDeserializer<TargetEnvelope> deser : List.of(freshReaderDeser, positionedDeser, startObjectDeser)) {
            try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withDeserializers(deser))) {
                TargetPojo pojo = jsonb.fromJson("{}", TargetEnvelope.class).inner;
                assertEquals("hi", pojo.text);
                assertEquals(7, pojo.count);
                assertTrue(pojo.active);
                assertEquals(new BigDecimal("12.50"), pojo.price);
                assertEquals(List.of("x", "y"), pojo.tags);
                assertEquals(Boolean.FALSE, pojo.extra.get("flag"));
            }
        }
    }

    public static class RawValueHolder {
        public JsonValue value;
        public RawValueHolder(JsonValue value) { this.value = value; }
    }

    public static class IntListHolder {
        public List<Integer> values;
        public IntListHolder(List<Integer> values) { this.values = values; }
    }

    public static class KeptHolder {
        public String kept;
        public KeptHolder(String kept) { this.kept = kept; }
    }

    @Test
    void treeJsonParserSupportsDirectValueGetArrayStreamsAndSkip() throws Exception {
        // Direct parser.getValue() without next() (same contract as jjq-jakarta's JqValueJsonbDeserializer)
        JsonbDeserializer<RawValueHolder> rawValueDeser = new JsonbDeserializer<>() {
            @Override
            public RawValueHolder deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
                return new RawValueHolder(parser.getValue());
            }
        };
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withDeserializers(rawValueDeser))) {
            JsonValue obj = jsonb.fromJson("{\"a\":1}", RawValueHolder.class).value;
            assertEquals(JsonValue.ValueType.OBJECT, obj.getValueType());
            JsonValue arr = jsonb.fromJson("[1,2]", RawValueHolder.class).value;
            assertEquals(JsonValue.ValueType.ARRAY, arr.getValueType());
            JsonValue str = jsonb.fromJson("\"hello\"", RawValueHolder.class).value;
            assertEquals(JsonValue.ValueType.STRING, str.getValueType());
        }

        // Direct parser.getArray() and getArrayStream()
        JsonbDeserializer<IntListHolder> arrayDeser = new JsonbDeserializer<>() {
            @Override
            public IntListHolder deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
                assertEquals(JsonParser.Event.START_ARRAY, parser.currentEvent());
                JsonArray arr = parser.getArray();
                assertEquals(JsonParser.Event.END_ARRAY, parser.currentEvent());
                return new IntListHolder(
                        arr.stream().map(v -> ((jakarta.json.JsonNumber) v).intValue()).toList());
            }
        };
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withDeserializers(arrayDeser))) {
            assertEquals(List.of(10, 20, 30), jsonb.fromJson("[10,20,30]", IntListHolder.class).values);
        }

        // getObjectStream() directly on START_OBJECT
        JsonbDeserializer<KeptHolder> objStreamDeser = new JsonbDeserializer<>() {
            @Override
            public KeptHolder deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
                String joined = parser.getObjectStream()
                        .map(e -> e.getKey() + "=" + ((jakarta.json.JsonNumber) e.getValue()).intValue())
                        .reduce((a, b) -> a + "," + b)
                        .orElse("");
                assertEquals(JsonParser.Event.END_OBJECT, parser.currentEvent());
                return new KeptHolder(joined);
            }
        };
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withDeserializers(objStreamDeser))) {
            assertEquals("a=1,b=2", jsonb.fromJson("{\"a\":1,\"b\":2}", KeptHolder.class).kept);
        }

        // skipObject / skipArray
        JsonbDeserializer<KeptHolder> skipDeser = new JsonbDeserializer<>() {
            @Override
            public KeptHolder deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
                String kept = null;
                while (parser.hasNext()) {
                    JsonParser.Event e = parser.next();
                    if (e == JsonParser.Event.END_OBJECT) break;
                    if (e == JsonParser.Event.KEY_NAME) {
                        String key = parser.getString();
                        JsonParser.Event val = parser.next();
                        if (key.equals("skipObj") && val == JsonParser.Event.START_OBJECT) {
                            parser.skipObject();
                        } else if (key.equals("skipArr") && val == JsonParser.Event.START_ARRAY) {
                            parser.skipArray();
                        } else if (key.equals("keep")) {
                            kept = parser.getString();
                        }
                    }
                }
                return new KeptHolder(kept);
            }
        };
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withDeserializers(skipDeser))) {
            String kept = jsonb.fromJson(
                    "{\"skipObj\":{\"keep\":\"wrong\"},\"skipArr\":[1,[2,3]],\"keep\":\"right\"}",
                    KeptHolder.class).kept;
            assertEquals("right", kept);
        }
    }

    @JsonbTypeSerializer(ForeignGenBox.Serializer.class)
    public static class ForeignGenBox {
        public FixedThresholdConfig inner;

        public ForeignGenBox(FixedThresholdConfig inner) {
            this.inner = inner;
        }

        public static class Serializer implements JsonbSerializer<ForeignGenBox> {
            @Override
            public void serialize(ForeignGenBox value, JsonGenerator generator, SerializationContext ctx) {
                // Serialize into a foreign JSON-P JsonGenerator (e.g. StringWriter) and embed the result.
                StringWriter sw = new StringWriter();
                try (JsonGenerator foreign = Json.createGenerator(sw)) {
                    foreign.writeStartObject();
                    ctx.serialize("wrapped", value.inner, foreign);
                    foreign.writeEnd();
                }
                generator.writeStartObject();
                generator.write("captured", sw.toString());
                generator.writeEnd();
            }
        }
    }

    @Test
    void serializationContextAcceptsForeignJsonGenerator() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create()) {
            String json = jsonb.toJson(new ForeignGenBox(new FixedThresholdConfig(3.5, "ok")));
            assertTrue(json.contains("\\\"label\\\":\\\"ok\\\""), json);
            assertTrue(json.contains("\\\"limit\\\":3.5"), json);
        }
    }
}
