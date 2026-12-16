package io.hyperfoil.tools.jjq.jsonb;

import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbConfig;
import jakarta.json.spi.JsonProvider;

/**
 * JSON-B builder collecting configuration before constructing {@link JjqJsonb}.
 */
public final class JjqJsonbBuilder implements JsonbBuilder {

    private JsonbConfig config;
    private JsonProvider jsonProvider;

    /** Creates a new builder. */
    public JjqJsonbBuilder() {}

    @Override
    public JsonbBuilder withConfig(JsonbConfig config) {
        this.config = config;
        return this;
    }

    @Override
    public JsonbBuilder withProvider(JsonProvider jsonProvider) {
        this.jsonProvider = jsonProvider;
        return this;
    }

    @Override
    public Jsonb build() {
        return new JjqJsonb(config, jsonProvider);
    }
}
