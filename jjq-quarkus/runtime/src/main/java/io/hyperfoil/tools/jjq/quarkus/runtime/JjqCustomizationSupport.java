package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapperException;

/**
 * Shared lookup/caching for the build-time customization registry
 * (issue #296): each endpoint resolves its function once (including misses),
 * and the derived mapper is cached per {@code (endpoint, base mapper, type)}
 * so the documented {@code mapper.toBuilder().build()} pattern runs once,
 * not per request.
 */
final class JjqCustomizationSupport {

    private static final int MAX_DERIVED = 256;

    private final List<JjqCustomizationRegistry> registries;
    private final ConcurrentHashMap<DerivedKey, JqMapper> derived = new ConcurrentHashMap<>();

    private record DerivedKey(String endpoint, JqMapper base, Type type) {
    }

    /** Resolved function (or a cached miss) for one endpoint annotation. */
    record Resolved(BiFunction<JqMapper, Type, JqMapper> function, String endpoint) {
        static final Resolved NONE = new Resolved(null, null);
    }

    JjqCustomizationSupport(Iterable<JjqCustomizationRegistry> registries) {
        List<JjqCustomizationRegistry> list = new ArrayList<>();
        if (registries != null) {
            for (JjqCustomizationRegistry registry : registries) {
                if (registry != null && !registry.isEmpty()) list.add(registry);
            }
        }
        this.registries = List.copyOf(list);
    }

    boolean isEmpty() {
        return registries.isEmpty();
    }

    Resolved resolve(boolean serialize, String methodKey, String classKey) {
        if (registries.isEmpty() || methodKey == null) return Resolved.NONE;
        BiFunction<JqMapper, Type, JqMapper> function = function(serialize, methodKey);
        String endpoint = methodKey;
        if (function == null && classKey != null) {
            endpoint = classKey;
            function = function(serialize, endpoint);
        }
        return function == null ? Resolved.NONE : new Resolved(function, endpoint);
    }

    JqMapper derive(Resolved resolved, JqMapper base, Type type) {
        if (resolved.function() == null) return base;
        if (derived.size() >= MAX_DERIVED) {
            // Context resolvers/custom functions may produce new base mappers;
            // keep the cache bounded like Quarkus Jackson's resolver map.
            derived.clear();
        }
        DerivedKey key = new DerivedKey(resolved.endpoint(), base, type);
        JqMapper cached = derived.get(key);
        if (cached != null) return cached;
        JqMapper result = resolved.function().apply(base, type);
        if (result == null) {
            throw new JqMapperException("Custom mapper function for " + resolved.endpoint()
                    + " returned null for " + type);
        }
        JqMapper existing = derived.putIfAbsent(key, result);
        return existing != null ? existing : result;
    }

    private BiFunction<JqMapper, Type, JqMapper> function(boolean serialize, String key) {
        for (JjqCustomizationRegistry registry : registries) {
            BiFunction<JqMapper, Type, JqMapper> function =
                    serialize ? registry.serializer(key) : registry.deserializer(key);
            if (function != null) return function;
        }
        return null;
    }
}
