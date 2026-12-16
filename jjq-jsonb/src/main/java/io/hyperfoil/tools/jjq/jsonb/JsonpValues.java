package io.hyperfoil.tools.jjq.jsonb;

import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqBoolean;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import jakarta.json.JsonArray;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonNumber;
import jakarta.json.JsonObject;
import jakarta.json.JsonObjectBuilder;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;
import jakarta.json.spi.JsonProvider;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

/**
 * Conversions between JSON-P {@link JsonValue} trees and jjq {@link JqValue}
 * trees. Uses {@link JsonProvider} to build JSON-P values (no runtime
 * dependency on a JSON-P implementation in this module).
 */
final class JsonpValues {

    private JsonpValues() {}

    static JqValue toJqValue(JsonValue value) {
        if (value == null) return JqNull.NULL;
        return switch (value.getValueType()) {
            case NULL -> JqNull.NULL;
            case TRUE -> JqBoolean.TRUE;
            case FALSE -> JqBoolean.FALSE;
            case STRING -> JqString.of(((JsonString) value).getString());
            case NUMBER -> {
                JsonNumber n = (JsonNumber) value;
                BigDecimal decimal = n.bigDecimalValue();
                yield JqNumber.ofWire(decimal, n.toString());
            }
            case ARRAY -> {
                JsonArray array = (JsonArray) value;
                List<JqValue> out = new ArrayList<>(array.size());
                for (JsonValue element : array) {
                    out.add(toJqValue(element));
                }
                yield JqArray.of(out);
            }
            case OBJECT -> {
                JsonObject object = (JsonObject) value;
                JqObject.Builder builder = JqObject.builder(object.size());
                for (var entry : object.entrySet()) {
                    builder.put(entry.getKey(), toJqValue(entry.getValue()));
                }
                yield builder.build();
            }
        };
    }

    static JsonValue toJsonValue(JqValue value, JsonProvider provider) {
        if (value == null || value instanceof JqNull) return JsonValue.NULL;
        if (value instanceof JqBoolean b) return b.booleanValue() ? JsonValue.TRUE : JsonValue.FALSE;
        if (value instanceof JqString s) return provider.createValue(s.stringValue());
        if (value instanceof JqNumber n) {
            if (n.isNaN() || n.isInfinite()) return JsonValue.NULL;
            BigDecimal decimal = n.decimalValue();
            return provider.createValue(decimal);
        }
        if (value instanceof JqArray array) {
            JsonArrayBuilder builder = provider.createArrayBuilder();
            for (JqValue element : array) {
                addValue(builder, toJsonValue(element, provider));
            }
            return builder.build();
        }
        if (value instanceof JqObject object) {
            JsonObjectBuilder builder = provider.createObjectBuilder();
            for (int i = 0; i < object.size(); i++) {
                addValue(builder, object.keyAt(i), toJsonValue(object.valueAt(i), provider));
            }
            return builder.build();
        }
        throw new IllegalArgumentException("Unsupported JqValue: " + value);
    }

    private static void addValue(JsonArrayBuilder builder, JsonValue value) {
        switch (value.getValueType()) {
            case NULL -> builder.addNull();
            case TRUE -> builder.add(true);
            case FALSE -> builder.add(false);
            case STRING -> builder.add(((JsonString) value).getString());
            case NUMBER -> builder.add(((JsonNumber) value).bigDecimalValue());
            default -> builder.add(value);
        }
    }

    private static void addValue(JsonObjectBuilder builder, String key, JsonValue value) {
        switch (value.getValueType()) {
            case NULL -> builder.addNull(key);
            case TRUE -> builder.add(key, true);
            case FALSE -> builder.add(key, false);
            case STRING -> builder.add(key, ((JsonString) value).getString());
            case NUMBER -> builder.add(key, ((JsonNumber) value).bigDecimalValue());
            default -> builder.add(key, value);
        }
    }
}
