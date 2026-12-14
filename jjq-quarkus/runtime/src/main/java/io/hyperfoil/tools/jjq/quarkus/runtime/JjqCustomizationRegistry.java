package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.lang.reflect.Type;
import java.util.function.BiFunction;

import io.hyperfoil.tools.jjq.mapper.JqMapper;

/**
 * Build-time generated lookup for {@code @CustomSerialization} /
 * {@code @CustomDeserialization} functions (issue #296). Keys are method ids
 * ({@code declaringClass#method(params)}) or resource/client class names.
 * Implementations instantiate functions with direct bytecode, so no
 * reflection or constructor registration is needed.
 */
public interface JjqCustomizationRegistry {

    /** Whether the application declares any custom endpoint function. */
    boolean isEmpty();

    /**
     * Serialization function for an endpoint key.
     *
     * @param key the method id or class name
     * @return the function, or null when the endpoint is not annotated
     */
    BiFunction<JqMapper, Type, JqMapper> serializer(String key);

    /**
     * Deserialization function for an endpoint key.
     *
     * @param key the method id or class name
     * @return the function, or null when the endpoint is not annotated
     */
    BiFunction<JqMapper, Type, JqMapper> deserializer(String key);
}
