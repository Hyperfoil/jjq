package io.hyperfoil.tools.jjq.quarkus.test;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;

/**
 * Application-provided mapper producer; CDI 5 {@code @Reserve} on the
 * extension producer must yield to this one without an ambiguous
 * resolution error (issue #295).
 */
@Singleton
public class CustomMapperProducer {

    /**
     * The application's mapper: pretty output is the observable marker.
     *
     * @return the custom mapper
     */
    @Produces
    @Singleton
    public JqMapper customMapper() {
        return JqMapper.builder().prettyPrint(true).build();
    }
}
