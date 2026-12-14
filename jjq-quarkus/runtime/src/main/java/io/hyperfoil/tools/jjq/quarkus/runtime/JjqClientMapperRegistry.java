package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.mapper.JqMapper;

/**
 * Build-time generated lookup for {@code @ClientObjectMapper} methods
 * (issue #296). The generated implementation maps each REST client interface
 * to a direct static invocation, so runtime lookup is reflection-free and
 * misses are O(1).
 */
public interface JjqClientMapperRegistry {

    /** Client configuration property set by {@code JjqClientListener}. */
    String CLIENT_CLASS_PROPERTY = "io.hyperfoil.tools.jjq.quarkus.clientClass";

    /**
     * Resolve the client-specific mapper.
     *
     * @param clientClass   the REST client interface
     * @param defaultMapper the application mapper passed to the static method
     * @return the client mapper, or null when the interface has no annotation
     */
    JqMapper mapper(Class<?> clientClass, JqMapper defaultMapper);

    /** Whether any client interface declares {@code @ClientObjectMapper}. */
    boolean isEmpty();
}
