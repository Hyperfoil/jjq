package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jsonb.JjqJsonbProvider;
import io.quarkus.jsonb.JsonbConfigCustomizer;
import io.quarkus.jsonp.JsonProviderHolder;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbConfig;

/**
 * Drop-in JSON-B CDI producer for Quarkus applications. Replaces the
 * default Quarkus/Yasson producer when the JSON-B capability is present,
 * honoring all {@link JsonbConfigCustomizer} beans and building a
 * jjq-jsonb provider instance backed by jjq-mapper.
 */
@Singleton
public class JjqJsonbProducer {

    /** Creates the producer bean. */
    public JjqJsonbProducer() {
    }

    /**
     * Build the {@link JsonbConfig} from all CDI customizers.
     *
     * @param customizers the customizer beans, in CDI order
     * @return the customized configuration
     */
    @Produces
    @Dependent
    public JsonbConfig jsonbConfig(Instance<JsonbConfigCustomizer> customizers) {
        JsonbConfig config = new JsonbConfig();
        for (JsonbConfigCustomizer customizer : customizers) {
            customizer.customize(config);
        }
        return config;
    }

    /**
     * Build the singleton {@link Jsonb} backed by jjq-jsonb. The provider is
     * selected explicitly by class name so a co-installed Yasson service
     * registration cannot take precedence.
     *
     * @param config the customized configuration
     * @return a configured jjq JSON-B instance
     */
    @Produces
    @Singleton
    public Jsonb jsonb(JsonbConfig config) {
        return new JjqJsonbProvider().create()
                .withProvider(JsonProviderHolder.jsonProvider())
                .withConfig(config)
                .build();
    }
}
