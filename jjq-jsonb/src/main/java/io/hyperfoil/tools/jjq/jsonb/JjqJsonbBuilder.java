package io.hyperfoil.tools.jjq.jsonb;

import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.GeneratedMapping;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbConfig;
import jakarta.json.spi.JsonProvider;

import java.util.List;
import java.util.Map;

/**
 * JSON-B builder collecting configuration before constructing {@link JjqJsonb}.
 */
public final class JjqJsonbBuilder implements JsonbBuilder {

    private JsonbConfig config;
    private JsonProvider jsonProvider;
    private List<GeneratedMapping<?>> generatedMappings = List.of();
    private List<DirectReader<?>> directReaders = List.of();
    private Map<Class<?>, DirectReader<?>> directListReaders = Map.of();
    private Map<Class<?>, DirectReader<?>> directArrayReaders = Map.of();

    /** Creates a new builder. */
    public JjqJsonbBuilder() {}

    @Override
    public JjqJsonbBuilder withConfig(JsonbConfig config) {
        this.config = config;
        return this;
    }

    @Override
    public JjqJsonbBuilder withProvider(JsonProvider jsonProvider) {
        this.jsonProvider = jsonProvider;
        return this;
    }

    /**
     * Supply build-time generated JSON-B mappings and direct readers. They are
     * activated only when the runtime {@link JsonbConfig} retains default
     * mapping semantics (IDENTITY naming, LEXICOGRAPHICAL ordering, NON_NULL
     * inclusion, default visibility, and no conflicting user adapters).
     *
     * @param mappings          generated mappings
     * @param directReaders     generated single-object direct readers
     * @param directListReaders generated {@code List<E>} direct readers keyed by element class
     * @param directArrayReaders generated {@code E[]} direct readers keyed by element class
     * @return this builder
     */
    public JjqJsonbBuilder withGeneratedFastPaths(
            List<GeneratedMapping<?>> mappings,
            List<DirectReader<?>> directReaders,
            Map<Class<?>, DirectReader<?>> directListReaders,
            Map<Class<?>, DirectReader<?>> directArrayReaders) {
        this.generatedMappings = mappings != null ? mappings : List.of();
        this.directReaders = directReaders != null ? directReaders : List.of();
        this.directListReaders = directListReaders != null ? directListReaders : Map.of();
        this.directArrayReaders = directArrayReaders != null ? directArrayReaders : Map.of();
        return this;
    }

    @Override
    public Jsonb build() {
        return new JjqJsonb(config, jsonProvider, generatedMappings, directReaders,
                directListReaders, directArrayReaders);
    }
}
