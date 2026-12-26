package io.hyperfoil.tools.jjq.mapper;

import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.CharOutput;
import io.hyperfoil.tools.jjq.value.JqValue;

/**
 * Whole-type adapter over a mapper-registered {@link ValueConverter}
 * (issue #288). Registration via
 * {@code JqMapper.Builder.registerConverter(Class, ValueConverter)} gives
 * one bidirectional codec to a type across the whole application without
 * per-field annotations or owning the source: converter precedence is
 * field-level annotations first (never routed here), then the mapper
 * registry, then built-in kinds and {@link ClassMapping}'s structural
 * binding.
 *
 * <p>{@link JqMapper} resolves this adapter before polymorphic families,
 * generated-mapping discovery and reflection, so every whole-type entry
 * point honors the registry: {@code fromJson}/{@code fromJqValue},
 * {@code toJqValue}, and the direct {@code appendJson}/{@code
 * appendJsonBytes} writers. Strict-bytes routes reach the adapter through
 * their tree fallback ({@code directReaderFor} gates on registry hits), so
 * raw readers never bypass a registered converter.</p>
 *
 * <p>Bridge-declared one-sided converters (for example a JSON-B serializer
 * without a deserializer) carry a lazy structural fallback mapping: the
 * unsupported direction binds with the mapper's normal built-in/POJO
 * behavior instead of re-entering the same converter recursively.</p>
 */
final class ConverterMapping<T> implements Mapping<T> {

    private final Class<T> type;
    private final ValueConverter<?> converter;
    private final boolean allowFallback;

    ConverterMapping(Class<T> type, ValueConverter<?> converter) {
        this(type, converter, false);
    }

    ConverterMapping(Class<T> type, ValueConverter<?> converter, boolean allowFallback) {
        this.type = type;
        this.converter = converter;
        this.allowFallback = allowFallback;
    }

    /** The registered target type (debug identity). */
    Class<T> type() {
        return type;
    }

    @SuppressWarnings("unchecked")
    private Mapping<T> fallback(JqMapper mapper) {
        if (!allowFallback || mapper == null) {
            throw new JqMapperException(type.getName()
                    + ": no converter configured for this direction");
        }
        return mapper.mappingWithoutBridgeConverter(type);
    }

    @Override
    @SuppressWarnings("unchecked")
    public T fromJqValue(JqValue value, JqMapper mapper) {
        if (!converter.supportsDeserialization()) {
            return fallback(mapper).fromJqValue(value, mapper);
        }
        return (T) ((ValueConverter<Object>) converter).fromJqValue(value, mapper);
    }

    @Override
    @SuppressWarnings("unchecked")
    public JqValue toJqValue(T instance, JqMapper mapper) {
        if (!converter.supportsSerialization()) {
            return fallback(mapper).toJqValue(instance, mapper);
        }
        return ((ValueConverter<Object>) converter).toJqValue(instance, mapper);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void appendJson(T instance, StringBuilder sb, JqMapper mapper) {
        if (!converter.supportsSerialization()) {
            fallback(mapper).appendJson(instance, sb, mapper);
            return;
        }
        ((ValueConverter<Object>) converter).toJqValue(instance, mapper).appendTo(sb);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void appendJson(T instance, CharOutput out, JqMapper mapper) {
        if (!converter.supportsSerialization()) {
            fallback(mapper).appendJson(instance, out, mapper);
            return;
        }
        ((ValueConverter<Object>) converter).toJqValue(instance, mapper).appendTo(out);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void appendJsonBytes(T instance, ByteOutput out, JqMapper mapper) {
        if (!converter.supportsSerialization()) {
            fallback(mapper).appendJsonBytes(instance, out, mapper);
            return;
        }
        ((ValueConverter<Object>) converter).toJqValue(instance, mapper).appendToBytes(out);
    }

    @Override
    public String toString() {
        return "ConverterMapping[" + type.getName() + "]";
    }
}
