package io.hyperfoil.tools.jjq.jakarta;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.ext.ContextResolver;
import jakarta.ws.rs.ext.Providers;

/**
 * Resolves the per-endpoint/per-client {@link JqMapper} through a JAX-RS
 * {@link ContextResolver} (issue #296), falling back to the application-wide
 * mapper. The lookup follows the standard JAX-RS contract: the exact media
 * type first, then the resolver registered for all media types.
 */
public final class MapperResolver {

    private MapperResolver() {
    }

    /**
     * Resolve the mapper for one body.
     *
     * @param providers  the JAX-RS providers (may be null in direct unit use)
     * @param fallback   the application-wide mapper
     * @param type       the body type passed to {@link ContextResolver#getContext(Class)}
     * @param mediaType  the request/response media type (may be null)
     * @return the resolved mapper, or {@code fallback}
     */
    public static JqMapper resolve(Providers providers, JqMapper fallback,
            Class<?> type, MediaType mediaType) {
        if (providers == null) return fallback;
        ContextResolver<JqMapper> resolver =
                providers.getContextResolver(JqMapper.class, mediaType);
        if (resolver == null && mediaType != null) {
            resolver = providers.getContextResolver(JqMapper.class, null);
        }
        if (resolver == null) return fallback;
        JqMapper resolved = resolver.getContext(type);
        return resolved != null ? resolved : fallback;
    }
}
