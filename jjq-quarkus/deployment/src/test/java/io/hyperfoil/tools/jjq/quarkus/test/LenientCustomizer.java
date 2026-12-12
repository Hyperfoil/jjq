package io.hyperfoil.tools.jjq.quarkus.test;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.quarkus.runtime.JqMapperCustomizer;
import jakarta.inject.Singleton;

/**
 * Overrides the configured strictness, proving config is applied before
 * customizers (issue #295).
 */
@Singleton
public class LenientCustomizer implements JqMapperCustomizer {

    @Override
    public void customize(JqMapper.Builder builder) {
        builder.failOnUnknownProperties(false);
    }
}
