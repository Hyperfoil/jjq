package io.hyperfoil.tools.jjq.quarkus.test;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.quarkus.runtime.JqMapperCustomizer;
import jakarta.inject.Singleton;

/** Customizer that switches the application mapper to pretty output. */
@Singleton
public class PrettyCustomizer implements JqMapperCustomizer {

    @Override
    public void customize(JqMapper.Builder builder) {
        builder.prettyPrint(true);
    }
}
