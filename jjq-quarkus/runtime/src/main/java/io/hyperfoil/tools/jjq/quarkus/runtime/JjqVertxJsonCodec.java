package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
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
 * is resolved lazily from ArC and re-resolved when the container changes
 * (dev-mode restart), with a default-mapper fallback before startup.</p>
 *
 * <p>Native images are subject to Quarkus 4.0.1's unconditional GraalVM
 * substitution of {@code JsonFactory.load()}; this JVM codec is therefore
 * not selected there until that upstream substitution is relaxed.</p>
 */
public final class JjqVertxJsonCodec implements JsonCodec {

    private static final JqMapper FALLBACK = JqMapper.builder().build();

    private static volatile ArcContainer cachedContainer;
    private static volatile JqMapper cachedMapper;

    private static JqMapper mapper() {
        ArcContainer container = Arc.container();
        if (container == null) {
            return FALLBACK;
        }
        if (container == cachedContainer) {
            JqMapper current = cachedMapper;
            if (current != null) {
                return current;
            }
        }
        InstanceHandle<JqMapper> handle = container.instance(JqMapper.class);
        if (handle.isAvailable()) {
            JqMapper current = handle.get();
            cachedMapper = current;
            cachedContainer = container;
            return current;
        }
        return FALLBACK;
    }

    @Override
    public <T> T fromString(String value, Class<T> type) {
        if (value == null) {
            return null;
        }
        try {
            if (genericTarget(type)) {
                return convert(JqValues.parse(value), type);
            }
            return mapper().fromJson(value, type);
        } catch (DecodeException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new DecodeException("Cannot decode JSON into " + type.getName(), e);
        }
    }

    @Override
    public <T> T fromBuffer(Buffer buffer, Class<T> type) {
        if (buffer == null) {
            return null;
        }
        return fromString(buffer.toString(StandardCharsets.UTF_8), type);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T fromValue(Object value, Class<T> type) {
        if (value == null) {
            return null;
        }
        if ((type == JsonObject.class || type == JsonArray.class) && type.isInstance(value)) {
            return (T) value;
        }
        try {
            Object adapted = adapt(value);
            if (genericTarget(type)) {
                JqValue tree = adapted instanceof JqValue jq ? jq
                        : mapper().toJqValue(adapted);
                return convert(tree, type);
            }
            return mapper().convertValue(adapted, type);
        } catch (DecodeException e) {
            throw e;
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

    private static boolean genericTarget(Class<?> type) {
        return type == Object.class || type == JsonObject.class
                || type == JsonArray.class || type == Map.class
                || type == List.class || type == Collection.class
                || type == Iterable.class;
    }

    @SuppressWarnings("unchecked")
    private static <T> T convert(JqValue tree, Class<T> type) {
        if (type == Object.class) {
            return (T) adaptTopLevel(toJavaValue(tree));
        }
        if (type == JsonObject.class) {
            Object javaValue = toJavaValue(tree);
            if (!(javaValue instanceof Map<?, ?> map)) {
                throw new DecodeException("Cannot decode a non-object into JsonObject");
            }
            return type.cast(new JsonObject((Map<String, Object>) map));
        }
        if (type == JsonArray.class) {
            Object javaValue = toJavaValue(tree);
            if (!(javaValue instanceof List<?> list)) {
                throw new DecodeException("Cannot decode a non-array into JsonArray");
            }
            return type.cast(new JsonArray((List<Object>) list));
        }
        if (type == Map.class) {
            Object javaValue = toJavaValue(tree);
            if (!(javaValue instanceof Map<?, ?>)) {
                throw new DecodeException("Cannot decode JSON into java.util.Map");
            }
            return type.cast(javaValue);
        }
        if (type == List.class || type == Collection.class || type == Iterable.class) {
            Object javaValue = toJavaValue(tree);
            if (!(javaValue instanceof List<?>)) {
                throw new DecodeException("Cannot decode JSON into java.util.List");
            }
            return type.cast(javaValue);
        }
        return mapper().fromJqValue(tree, type);
    }

    /**
     * Recursively unwrap a jjq tree, honoring since-source float spelling
     * ({@code 1.0} stays Double) and exact integral widths (BigInteger
     * beyond long) unlike the generic {@code JqValue.toJavaObject()}.
     */
    private static Object toJavaValue(JqValue value) {
        return switch (value.type()) {
            case NULL -> null;
            case BOOLEAN -> value.booleanValue();
            case NUMBER -> value instanceof JqNumber number && number.isFloatLexed()
                    ? number.doubleValue() : value.toJavaObject();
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

    /** Vert.x 1-arg decode parity: top-level maps/lists become JSON containers. */
    private static Object adaptTopLevel(Object value) {
        if (value instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) map;
            return new JsonObject(typed);
        }
        if (value instanceof List<?> list) {
            @SuppressWarnings("unchecked")
            List<Object> typed = (List<Object>) list;
            return new JsonArray(typed);
        }
        return value;
    }

    /**
     * Recursively normalize Vert.x containers to plain Java values so nested
     * {@code JsonObject}/{@code JsonArray}/{@code Buffer} members serialize
     * with Vert.x semantics instead of being treated as POJOs/Iterables.
     */
    private static Object adapt(Object value) {
        if (value instanceof JsonObject jsonObject) {
            Map<String, Object> map = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : jsonObject.getMap().entrySet()) {
                map.put(entry.getKey(), adapt(entry.getValue()));
            }
            return map;
        }
        if (value instanceof JsonArray jsonArray) {
            List<Object> list = new ArrayList<>(jsonArray.size());
            for (Object element : jsonArray.getList()) {
                list.add(adapt(element));
            }
            return list;
        }
        if (value instanceof Buffer buffer) {
            return buffer.getBytes();
        }
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>(map.size());
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copy.put(entry.getKey(), adapt(entry.getValue()));
            }
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object element : list) {
                copy.add(adapt(element));
            }
            return copy;
        }
        if (value instanceof Collection<?> collection) {
            List<Object> copy = new ArrayList<>(collection.size());
            for (Object element : collection) {
                copy.add(adapt(element));
            }
            return copy;
        }
        if (value instanceof Object[] array) {
            Object[] copy = new Object[array.length];
            for (int i = 0; i < array.length; i++) {
                copy[i] = adapt(array[i]);
            }
            return copy;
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
