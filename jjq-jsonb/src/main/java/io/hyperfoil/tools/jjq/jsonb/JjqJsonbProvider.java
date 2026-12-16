package io.hyperfoil.tools.jjq.jsonb;

import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.spi.JsonbProvider;

/**
 * JSON-B 3.0 service provider backed by jjq-mapper.
 */
public final class JjqJsonbProvider extends JsonbProvider {

    /** Creates a new provider instance (ServiceLoader requirement). */
    public JjqJsonbProvider() {}

    @Override
    public JsonbBuilder create() {
        return new JjqJsonbBuilder();
    }
}
