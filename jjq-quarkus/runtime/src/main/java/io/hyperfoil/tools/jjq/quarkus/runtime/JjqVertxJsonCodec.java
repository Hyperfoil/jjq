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
import io.vertx.core.json.impl.JsonUtil;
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

    private record MapperCache(ArcContainer container, JqMapper mapper) {
    }

    private static volatile MapperCache cache;

    private static JqMapper mapper() {
        ArcContainer container = Arc.container();
        if (container == null) {
            return FALLBACK;
        }
        MapperCache current = cache;
        if (current != null && current.container() == container) {
            return current.mapper();
        }
        InstanceHandle<JqMapper> handle = container.instance(JqMapper.class);
        if (handle.isAvailable()) {
            JqMapper resolved = handle.get();
            cache = new MapperCache(container, resolved);
            return resolved;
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
            Object adapted = adapt(value, false);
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
            Object adapted = adapt(value, true);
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
        if (tree.isNull()) {
            return null;
        }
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
     *
     * <p>Vert.x encodes container binary values with URL-safe, unpadded
     * Base64 ({@code JsonUtil.BASE64_ENCODER}); mapper-level {@code byte[]}
     * fields keep standard Base64. The {@code encodeBinary} flag selects the
     * dialect: encoding uses Vert.x's, value conversion keeps {@code byte[]}
     * for {@link JqMapper#convertValue(Object, Class)}.</p>
     */
    private static Object adapt(Object value, boolean encodeBinary) {
        if (value instanceof JsonObject jsonObject) {
            Map<String, Object> map = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : jsonObject.getMap().entrySet()) {
                map.put(entry.getKey(), adapt(entry.getValue(), encodeBinary));
            }
            return map;
        }
        if (value instanceof JsonArray jsonArray) {
            List<Object> list = new ArrayList<>(jsonArray.size());
            for (Object element : jsonArray.getList()) {
                list.add(adapt(element, encodeBinary));
            }
            return list;
        }
        if (value instanceof Buffer buffer) {
            return encodeBinary
                    ? JsonUtil.BASE64_ENCODER.encodeToString(buffer.getBytes())
                    : buffer.getBytes();
        }
        if (value instanceof byte[] bytes && encodeBinary) {
            return JsonUtil.BASE64_ENCODER.encodeToString(bytes);
        }
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>(map.size());
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copy.put(entry.getKey(), adapt(entry.getValue(), encodeBinary));
            }
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object element : list) {
                copy.add(adapt(element, encodeBinary));
            }
            return copy;
        }
        if (value instanceof Collection<?> collection) {
            List<Object> copy = new ArrayList<>(collection.size());
            for (Object element : collection) {
                copy.add(adapt(element, encodeBinary));
            }
            return copy;
        }
        if (value instanceof Object[] array) {
            Object[] copy = new Object[array.length];
            for (int i = 0; i < array.length; i++) {
                copy[i] = adapt(array[i], encodeBinary);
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
