package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.jboss.resteasy.reactive.client.impl.RestClientRequestContext;

import io.hyperfoil.tools.jjq.jakarta.MapperResolver;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import jakarta.ws.rs.core.MediaType;

/**
 * Per-client mapper resolution (issue #296): a {@code @ClientObjectMapper}
 * static method on the client interface wins over a client-context
 * {@link jakarta.ws.rs.ext.ContextResolver ContextResolver}, which wins over
 * the application-wide mapper. A generated per-interface request filter
 * stamps the actual client class on the request, so lookups are O(1) and
 * cannot leak one client's mapper into a sibling that shares a base
 * interface. The annotation itself is invoked through build-time generated
 * bytecode, never reflection.
 */
final class JjqClientMappers {

    private final JqMapper fallback;
    private final List<JjqClientMapperRegistry> registries;
    private final ConcurrentHashMap<Class<?>, Optional<JqMapper>> perClient =
            new ConcurrentHashMap<>();

    JjqClientMappers(JqMapper fallback, Iterable<JjqClientMapperRegistry> registries) {
        this.fallback = fallback;
        List<JjqClientMapperRegistry> list = new ArrayList<>();
        if (registries != null) {
            for (JjqClientMapperRegistry registry : registries) {
                if (registry != null && !registry.isEmpty()) list.add(registry);
            }
        }
        this.registries = List.copyOf(list);
    }

    JqMapper resolve(RestClientRequestContext context, Class<?> type, MediaType mediaType) {
        if (context != null && !registries.isEmpty()) {
            Object value = context.getConfiguration()
                    .getProperty(JjqClientMapperRegistry.CLIENT_CLASS_PROPERTY);
            if (value instanceof Class<?> clientClass) {
                Optional<JqMapper> mapper = perClient.computeIfAbsent(clientClass, this::lookup);
                if (mapper.isPresent()) return mapper.get();
            }
        }
        return context != null
                ? MapperResolver.resolve(context.getOrCreateClientRequestContext().getProviders(),
                        fallback, type, mediaType)
                : fallback;
    }

    private Optional<JqMapper> lookup(Class<?> clientClass) {
        for (JjqClientMapperRegistry registry : registries) {
            JqMapper mapper = registry.mapper(clientClass, fallback);
            if (mapper != null) return Optional.of(mapper);
        }
        return Optional.empty();
    }
}
