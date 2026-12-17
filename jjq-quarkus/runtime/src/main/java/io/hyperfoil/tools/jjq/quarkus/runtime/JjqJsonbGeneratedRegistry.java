package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.GeneratedMapping;

import java.util.List;
import java.util.Map;

/**
 * Build-time generated registry of JSON-B bytecode mappings and direct readers
 * produced by {@code jjq-quarkus} augmentation when {@code quarkus-rest-jsonb}
 * is active. Injected into {@link JjqJsonbProducer} to accelerate default
 * JSON-B REST endpoints without reflection.
 */
public interface JjqJsonbGeneratedRegistry {

    /**
     * Build-time generated JSON-B serialization mappings.
     *
     * @return immutable list of generated mappings
     */
    List<GeneratedMapping<?>> mappings();

    /**
     * Build-time generated single-object JSON-B direct readers.
     *
     * @return immutable list of direct readers
     */
    List<DirectReader<?>> directReaders();

    /**
     * Build-time generated {@code List<E>} direct readers keyed by element class.
     *
     * @return immutable map from element class to list reader
     */
    Map<Class<?>, DirectReader<?>> directListReaders();

    /**
     * Build-time generated {@code E[]} direct readers keyed by element class.
     *
     * @return immutable map from element class to array reader
     */
    Map<Class<?>, DirectReader<?>> directArrayReaders();
}
