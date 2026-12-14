package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.vertx.core.spi.JsonFactory;
import io.vertx.core.spi.json.JsonCodec;

/**
 * Registers {@link JjqVertxJsonCodec} with Vert.x (issue #300).
 *
 * <p>Ordered before Quarkus's Jackson factory so a jjq application uses the
 * jjq mapper even when Jackson is present transitively (for example through
 * an ecosystem extension).</p>
 */
public final class JjqVertxJsonFactory implements JsonFactory {

    private static final JsonCodec CODEC = JjqVertxJsonCodec.instance();

    @Override
    public int order() {
        return -100;
    }

    @Override
    public JsonCodec codec() {
        return CODEC;
    }
}
