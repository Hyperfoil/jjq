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
 * (issue #296): function instances are resolved once per endpoint, and the
 * derived mapper is cached per {@code (endpoint, base mapper, type)} so the
 * documented {@code mapper.toBuilder().build()} pattern runs once, not per
 * request.
 */
final class JjqCustomizationSupport {

    private static final int MAX_DERIVED = 256;

    private final List<JjqCustomizationRegistry> registries;
    private final ConcurrentHashMap<String, BiFunction<JqMapper, Type, JqMapper>> functions =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<DerivedKey, JqMapper> derived = new ConcurrentHashMap<>();

    private record DerivedKey(String endpoint, JqMapper base, Type type) {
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

    JqMapper apply(boolean serialize, String methodKey, String classKey,
            JqMapper base, Type type) {
        if (registries.isEmpty() || methodKey == null) return base;
        String key = methodKey;
        BiFunction<JqMapper, Type, JqMapper> function = function(serialize, key);
        if (function == null && classKey != null) {
            key = classKey;
            function = function(serialize, key);
        }
        if (function == null) return base;
        if (derived.size() >= MAX_DERIVED) {
            // Context resolvers/custom functions may produce new base mappers;
            // keep the cache bounded like Quarkus Jackson's resolver map.
            derived.clear();
        }
        String endpoint = key;
        BiFunction<JqMapper, Type, JqMapper> resolved = function;
        JqMapper cached = derived.get(new DerivedKey(endpoint, base, type));
        if (cached != null) return cached;
        JqMapper result = resolved.apply(base, type);
        if (result == null) {
            throw new JqMapperException("Custom mapper function for " + endpoint
                    + " returned null for " + type);
        }
        derived.put(new DerivedKey(endpoint, base, type), result);
        return result;
    }

    private BiFunction<JqMapper, Type, JqMapper> function(boolean serialize, String key) {
        String cacheKey = (serialize ? "s:" : "d:") + key;
        BiFunction<JqMapper, Type, JqMapper> function = functions.get(cacheKey);
        if (function != null) return function;
        for (JjqCustomizationRegistry registry : registries) {
            function = serialize ? registry.serializer(key) : registry.deserializer(key);
            if (function != null) break;
        }
        if (function != null) {
            functions.putIfAbsent(cacheKey, function);
        }
        return function;
    }
}
