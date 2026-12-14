package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.lang.reflect.Method;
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
 * the application-wide mapper. The annotation lookup is a build-time
 * generated direct invocation; misses are negatively cached per client
 * interface.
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
        Method invoked = context != null ? context.getInvokedMethod() : null;
        if (invoked != null && !registries.isEmpty()) {
            JqMapper client = clientMapper(context, invoked.getDeclaringClass());
            if (client != null) return client;
        }
        return context != null
                ? MapperResolver.resolve(context.getOrCreateClientRequestContext().getProviders(),
                        fallback, type, mediaType)
                : fallback;
    }

    private JqMapper clientMapper(RestClientRequestContext context, Class<?> declared) {
        Optional<JqMapper> cached = perClient.computeIfAbsent(declared, this::lookup);
        if (cached.isPresent()) return cached.get();

        // A sub-interface may carry the annotation while the HTTP method is
        // inherited from a base interface. The generated client-class set is
        // only consulted after the direct negative cache miss.
        for (Class<?> candidate : clientClasses(context)) {
            if (candidate == declared || !declared.isAssignableFrom(candidate)) continue;
            Optional<JqMapper> mapper = lookup(candidate);
            if (mapper.isPresent()) {
                perClient.put(declared, mapper);
                return mapper.get();
            }
        }
        return null;
    }

    private Optional<JqMapper> lookup(Class<?> clientClass) {
        for (JjqClientMapperRegistry registry : registries) {
            JqMapper mapper = registry.mapper(clientClass, fallback);
            if (mapper != null) return Optional.of(mapper);
        }
        return Optional.empty();
    }

    private static Iterable<Class<?>> clientClasses(RestClientRequestContext context) {
        try {
            return context.getRestClient().getClientContext().getClientProxies()
                    .getClientData().clientClasses;
        } catch (RuntimeException e) {
            // Client context may not expose proxies in every transport.
            return java.util.List.of();
        }
    }

}
