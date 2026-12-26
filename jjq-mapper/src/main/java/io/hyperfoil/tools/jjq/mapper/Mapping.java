package io.hyperfoil.tools.jjq.mapper;

import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.CharOutput;
import io.hyperfoil.tools.jjq.value.JqValue;

/**
 * Common interface for class mapping strategies. Implemented by both
 * {@link ClassMapping} (reflection-based, runtime) and {@link GeneratedMapping}
 * (compile-time generated, zero-reflection).
 *
 * <p>{@link JqMapper} caches one {@code Mapping} per class. Generated mappings
 * take priority over reflection-based ones when available.</p>
 *
 * @param <T> the Java type being mapped
 */
sealed interface Mapping<T> permits ClassMapping, GeneratedMapping, PolyMapping, KeyPolyMapping, ArrayMapping, ConverterMapping {

    /**
     * True when serialization of this type writes only non-recursive scalar
     * values (no nested objects, collections, maps, arrays, or untyped values),
     * so cycle-detecting container loops can skip per-element push/pop.
     *
     * @return true when instances of this type can never participate in a cycle
     */
    default boolean isFlatScalar() {
        return false;
    }

    /**
     * Identity configuration for {@code @JqId} types (null for standalone
     * binding). Carried by the mapping so deserialization needs no per-call
     * lookup — one predictable branch.
     *
     * @return the identity configuration, or null
     */
    default IdInfo idInfo() {
        return null;
    }

    /**
     * Deserialize a JqValue into an instance of type T.
     *
     * @param value  the input JqValue (typically a JqObject)
     * @param mapper the parent mapper (for recursive nested record mapping)
     * @return a new instance of T with fields populated from the JqValue
     */
    T fromJqValue(JqValue value, JqMapper mapper);

    /**
     * Serialize an instance of type T to a JqValue.
     *
     * @param instance the Java object to serialize
     * @param mapper   the parent mapper (for recursive nested record mapping)
     * @return a JqObject with fields populated from the instance
     */
    JqValue toJqValue(T instance, JqMapper mapper);

    /**
     * Serialize an instance of type T directly to JSON in a StringBuilder,
     * bypassing intermediate JqValue tree construction.
     *
     * <p>The default implementation falls back to {@code toJqValue().appendTo()}.
     * Generated mappings override this with direct field-to-JSON writing,
     * eliminating JqObject/JqString/Builder allocation.</p>
     *
     * @param instance the Java object to serialize
     * @param sb       the target StringBuilder
     * @param mapper   the parent mapper (for recursive nested record mapping)
     */
    default void appendJson(T instance, StringBuilder sb, JqMapper mapper) {
        toJqValue(instance, mapper).appendTo(sb);
    }

    /** Preserve existing StringBuilder overrides when no native char writer is provided. */
    default void appendJson(T instance, CharOutput out, JqMapper mapper) {
        LegacyJsonOutput.append(this, instance, out, mapper);
    }

    /**
     * Serialize an instance of type T directly to JSON bytes in a ByteOutput,
     * bypassing intermediate JqValue tree construction.
     *
     * <p>The default implementation falls back to {@code toJqValue().appendToBytes()}.
     * Generated mappings override this with direct field-to-bytes writing,
     * eliminating JqObject/JqString/Builder allocation.</p>
     *
     * @param instance the Java object to serialize
     * @param out      the target byte buffer
     * @param mapper   the parent mapper (for recursive nested record mapping)
     */
    default void appendJsonBytes(T instance, ByteOutput out, JqMapper mapper) {
        toJqValue(instance, mapper).appendToBytes(out);
    }
}
