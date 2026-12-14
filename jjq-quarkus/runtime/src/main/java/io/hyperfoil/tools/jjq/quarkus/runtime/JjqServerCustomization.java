package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.lang.reflect.Type;
import java.util.concurrent.ConcurrentHashMap;

import org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo;

import io.hyperfoil.tools.jjq.mapper.JqMapper;

/**
 * Server-side endpoint customization (issue #296). Kept separate from
 * {@link JjqCustomization} so client providers never reference the server
 * SPI in client-only applications. Function resolution (including misses) is
 * cached per resource method, so unannotated endpoints do not rescan
 * registries per request.
 */
final class JjqServerCustomization {

    private final JjqCustomizationSupport support;
    private final ConcurrentHashMap<ResteasyReactiveResourceInfo,
            JjqCustomizationSupport.Resolved> serializers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ResteasyReactiveResourceInfo,
            JjqCustomizationSupport.Resolved> deserializers = new ConcurrentHashMap<>();

    JjqServerCustomization(Iterable<JjqCustomizationRegistry> registries) {
        this.support = new JjqCustomizationSupport(registries);
    }

    boolean isEmpty() {
        return support.isEmpty();
    }

    JqMapper serialize(JqMapper base, Type type, ResteasyReactiveResourceInfo info) {
        if (info == null || support.isEmpty()) return base;
        return support.derive(serializers.computeIfAbsent(info,
                i -> support.resolve(true, i.getMethodId(), resourceClass(i))), base, type);
    }

    JqMapper deserialize(JqMapper base, Type type, ResteasyReactiveResourceInfo info) {
        if (info == null || support.isEmpty()) return base;
        return support.derive(deserializers.computeIfAbsent(info,
                i -> support.resolve(false, i.getMethodId(), resourceClass(i))), base, type);
    }

    private static String resourceClass(ResteasyReactiveResourceInfo info) {
        Class<?> resource = info.getResourceClass();
        return resource != null ? resource.getName() : null;
    }
}
