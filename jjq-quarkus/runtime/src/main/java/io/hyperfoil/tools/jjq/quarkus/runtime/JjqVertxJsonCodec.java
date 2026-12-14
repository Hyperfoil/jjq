package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.quarkus.arc.Arc;
import io.quarkus.arc.InstanceHandle;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.DecodeException;
import io.vertx.core.json.EncodeException;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.spi.json.JsonCodec;

/**
 * Vert.x {@link JsonCodec} backed by the application's CDI {@link JqMapper}
 * (issue #300).
 *
 * <p>This is how {@code JsonObject.mapFrom(...)}, {@code mapTo(...)},
 * {@code Json.encode(...)}, {@code Json.decodeValue(...)}, and Vert.x
 * services that use {@code Json.CODEC} serialize app types without Jackson.
 * The factory is discovered through {@code META-INF/services}; the mapper
 * is resolved lazily from ArC so calls made before container startup fall
 * back to a default mapper instead of failing.</p>
 */
public final class JjqVertxJsonCodec implements JsonCodec {

    private static final JqMapper FALLBACK = JqMapper.builder().build();

    private static volatile JqMapper mapper;

    private static JqMapper mapper() {
        JqMapper current = mapper;
        if (current != null) {
            return current;
        }
        if (Arc.container() != null) {
            InstanceHandle<JqMapper> handle = Arc.container().instance(JqMapper.class);
            if (handle.isAvailable()) {
                current = handle.get();
                mapper = current;
                return current;
            }
        }
        return FALLBACK;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T fromString(String value, Class<T> type) {
        if (value == null) {
            return null;
        }
        if (type == Map.class || type == Object.class
                || type == List.class || type == Collection.class
                || type == Iterable.class) {
            JqValue tree = JqValues.parse(value);
            Object converted = toJavaValue(tree);
            if (type == Object.class) {
                return (T) converted;
            }
            if (type.isInstance(converted)) {
                return type.cast(converted);
            }
            // A list request on an object falls through to the mapper for
            // its type error.
        }
        try {
            return mapper().fromJson(value, type);
        } catch (RuntimeException e) {
            throw new DecodeException("Cannot decode JSON into " + type.getName(), e);
        }
    }

    @Override
    public <T> T fromBuffer(Buffer buffer, Class<T> type) {
        if (buffer == null) {
            return null;
        }
        return fromString(buffer.toString("UTF-8"), type);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T fromValue(Object value, Class<T> type) {
        if (value == null) {
            return null;
        }
        if (type.isInstance(value)) {
            return (T) value;
        }
        Object adapted = adapt(value);
        if (type == Map.class || type == Object.class
                || type == List.class || type == Collection.class
                || type == Iterable.class) {
            JqValue tree = adapted instanceof JqValue jq ? jq : mapper().toJqValue(adapted);
            Object converted = toJavaValue(tree);
            if (type == Object.class) {
                return (T) converted;
            }
            if (type.isInstance(converted)) {
                return type.cast(converted);
            }
        }
        try {
            return mapper().convertValue(adapted, type);
        } catch (RuntimeException e) {
            throw new DecodeException("Cannot convert a value into " + type.getName(), e);
        }
    }

    @Override
    public String toString(Object value, boolean pretty) {
        if (value == null) {
            return "null";
        }
        try {
            Object adapted = adapt(value);
            return pretty ? mapper().toPrettyJson(adapted)
                    : mapper().toCompactJsonDocument(adapted);
        } catch (RuntimeException e) {
            throw new EncodeException("Cannot encode a value as JSON", e);
        }
    }

    @Override
    public Buffer toBuffer(Object value, boolean pretty) {
        return Buffer.buffer(toString(value, pretty), "UTF-8");
    }

    /** Convert a jjq tree to the Java value shapes Vert.x expects. */
    private static Object toJavaValue(JqValue value) {
        return switch (value.type()) {
            case NULL -> null;
            case BOOLEAN -> value.booleanValue();
            case NUMBER -> {
                if (value.isIntegralNumber()) {
                    yield value.longValue();
                }
                double asDouble = value.doubleValue();
                long asLong = (long) asDouble;
                yield asDouble == (double) asLong ? asLong : asDouble;
            }
            case STRING -> value.stringValue();
            case ARRAY -> {
                List<Object> list = new ArrayList<>(value.arrayValue().size());
                for (JqValue element : value.arrayValue()) {
                    list.add(toJavaValue(element));
                }
                yield list;
            }
            case OBJECT -> {
                Map<String, Object> map = new LinkedHashMap<>();
                for (Map.Entry<String, JqValue> entry : value.objectValue().entrySet()) {
                    map.put(entry.getKey(), toJavaValue(entry.getValue()));
                }
                yield map;
            }
        };
    }

    /** Vert.x map/list types are converted without a Jackson round-trip. */
    private static Object adapt(Object value) {
        if (value instanceof JsonObject jsonObject) {
            return jsonObject.getMap();
        }
        if (value instanceof JsonArray jsonArray) {
            return jsonArray.getList();
        }
        return value;
    }

    /** Not part of the SPI; keeps the exception contract explicit. */
    private JjqVertxJsonCodec() {
    }

    /** Singleton created by {@link JjqVertxJsonFactory#codec()}. */
    static JsonCodec instance() {
        return new JjqVertxJsonCodec();
    }
}
