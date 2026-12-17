package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jsonb.JjqJsonbBuilder;
import io.quarkus.jsonp.JsonProviderHolder;
import jakarta.annotation.Priority;
import jakarta.enterprise.inject.Disposes;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import jakarta.enterprise.inject.Reserve;
import jakarta.inject.Singleton;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbConfig;

/**
 * Drop-in JSON-B CDI producer for Quarkus applications. Replaces the
 * default Quarkus/Yasson producer when the JSON-B capability is present,
 * honoring every {@code JsonbConfigCustomizer} through Quarkus's own
 * {@code JsonbConfig} producer (which preserves {@code @Priority} ordering
 * and user-supplied {@code @Produces JsonbConfig}/ {@code Jsonb} overrides).
 */
@Singleton
public class JjqJsonbProducer {

    /** Creates the producer bean. */
    public JjqJsonbProducer() {
    }

    /**
     * Build the singleton {@link Jsonb} backed by jjq-jsonb. The provider is
     * selected explicitly by class name so a co-installed Yasson service
     * registration cannot take precedence. {@code @Reserve} lets an
     * application-supplied {@code Jsonb} producer win without ambiguity.
     *
     * @param config            the customized configuration
     * @param generatedRegistry optional build-time generated JSON-B fast-path registry
     * @return a configured jjq JSON-B instance
     */
    @Produces
    @Singleton
    @Reserve
    @Priority(1)
    public Jsonb jsonb(JsonbConfig config, Instance<JjqJsonbGeneratedRegistry> generatedRegistry) {
        JjqJsonbBuilder builder = new JjqJsonbBuilder()
                .withProvider(JsonProviderHolder.jsonProvider())
                .withConfig(config);
        if (generatedRegistry != null && generatedRegistry.isResolvable()) {
            JjqJsonbGeneratedRegistry registry = generatedRegistry.get();
            builder.withGeneratedFastPaths(
                    registry.mappings(),
                    registry.directReaders(),
                    registry.directListReaders(),
                    registry.directArrayReaders());
        }
        return builder.build();
    }

    /**
     * Close the managed {@link Jsonb} instance when the container shuts down
     * so any dependent component handles are released cleanly.
     *
     * @param jsonb the produced instance to close
     */
    public void closeJsonb(@Disposes Jsonb jsonb) {
        try {
            jsonb.close();
        } catch (Exception ignored) {
            // Shutdown cleanup.
        }
    }
}
