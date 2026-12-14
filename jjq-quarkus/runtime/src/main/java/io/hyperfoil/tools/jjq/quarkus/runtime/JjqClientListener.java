package io.hyperfoil.tools.jjq.quarkus.runtime;

import org.eclipse.microprofile.rest.client.RestClientBuilder;
import org.eclipse.microprofile.rest.client.spi.RestClientListener;

/**
 * Stamps the actual REST client interface on the client configuration
 * (issue #296). The request/response providers read it back, so a
 * client-specific mapper cannot leak into a sibling that shares a base
 * interface. Loaded via {@code META-INF/services} only when the REST client
 * is present.
 */
public final class JjqClientListener implements RestClientListener {

    @Override
    public void onNewClient(Class<?> clientInterface, RestClientBuilder builder) {
        builder.property(JjqClientMapperRegistry.CLIENT_CLASS_PROPERTY, clientInterface);
    }
}
