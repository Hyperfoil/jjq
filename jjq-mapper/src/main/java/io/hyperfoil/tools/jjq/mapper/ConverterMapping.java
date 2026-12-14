package io.hyperfoil.tools.jjq.mapper;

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
 * <p>Serialization uses the interface defaults: the converter's
 * {@code toJqValue} output rendered directly, which keeps scalar-producing
 * converters (the common case) allocation-light.</p>
 */
final class ConverterMapping<T> implements Mapping<T> {

    private final Class<T> type;
    private final ValueConverter<?> converter;

    ConverterMapping(Class<T> type, ValueConverter<?> converter) {
        this.type = type;
        this.converter = converter;
    }

    /** The registered target type (debug identity). */
    Class<T> type() {
        return type;
    }

    @Override
    @SuppressWarnings("unchecked")
    public T fromJqValue(JqValue value, JqMapper mapper) {
        return (T) ((ValueConverter<Object>) converter).fromJqValue(value, mapper);
    }

    @Override
    @SuppressWarnings("unchecked")
    public JqValue toJqValue(T instance, JqMapper mapper) {
        return ((ValueConverter<Object>) converter).toJqValue(instance, mapper);
    }

    @Override
    public String toString() {
        return "ConverterMapping[" + type.getName() + "]";
    }
}
