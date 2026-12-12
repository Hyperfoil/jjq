package io.hyperfoil.tools.jjq.quarkus.test;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.quarkus.runtime.JqMapperCustomizer;
import jakarta.inject.Singleton;

/**
 * Adds a bridge programmatically; the producer must then disable its static
 * annotation bakes (issue #295 review).
 */
@Singleton
public class BridgeAddingCustomizer implements JqMapperCustomizer {

    @Override
    public void customize(JqMapper.Builder builder) {
        builder.bridge(new ManualAliasBridge());
    }
}
