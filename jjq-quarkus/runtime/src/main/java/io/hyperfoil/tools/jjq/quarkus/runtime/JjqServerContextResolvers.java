package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.MapperResolver;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import jakarta.ws.rs.core.MediaType;
import org.jboss.resteasy.reactive.server.core.Deployment;
import org.jboss.resteasy.reactive.server.core.ResteasyReactiveRequestContext;
import org.jboss.resteasy.reactive.server.model.ContextResolvers;
import org.jboss.resteasy.reactive.server.spi.ServerRequestContext;

/**
 * Fast-path server {@link jakarta.ws.rs.ext.ContextResolver} lookup for
 * Quarkus REST providers. When the deployment has no registered
 * {@code ContextResolver} providers at all, skips {@code ProvidersImpl} map
 * lookups on every request.
 */
final class JjqServerContextResolvers {

    private JjqServerContextResolvers() {
    }

    static JqMapper resolve(ServerRequestContext context, JqMapper fallback,
            Class<?> type, MediaType mediaType) {
        return context instanceof ResteasyReactiveRequestContext request
                ? resolve(request, fallback, type, mediaType)
                : fallback;
    }

    static JqMapper resolve(ResteasyReactiveRequestContext request, JqMapper fallback,
            Class<?> type, MediaType mediaType) {
        if (request == null) {
            return fallback;
        }
        Deployment deployment = request.getDeployment();
        if (deployment != null) {
            ContextResolvers resolvers = deployment.getContextResolvers();
            if (resolvers != null && resolvers.getResolvers().isEmpty()) {
                return fallback;
            }
        }
        return MapperResolver.resolve(request.getProviders(), fallback, type, mediaType);
    }
}
