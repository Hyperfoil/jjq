package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.lang.reflect.Type;

import org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo;

import io.hyperfoil.tools.jjq.mapper.JqMapper;

/**
 * Server-side endpoint customization (issue #296). Kept separate from
 * {@link JjqCustomization} so client providers never reference the server
 * SPI in client-only applications.
 */
final class JjqServerCustomization {

    private final JjqCustomizationSupport support;

    JjqServerCustomization(Iterable<JjqCustomizationRegistry> registries) {
        this.support = new JjqCustomizationSupport(registries);
    }

    JqMapper serialize(JqMapper base, Type type, ResteasyReactiveResourceInfo info) {
        if (info == null) return base;
        return support.apply(true, info.getMethodId(), resourceClass(info), base, type);
    }

    JqMapper deserialize(JqMapper base, Type type, ResteasyReactiveResourceInfo info) {
        if (info == null) return base;
        return support.apply(false, info.getMethodId(), resourceClass(info), base, type);
    }

    private static String resourceClass(ResteasyReactiveResourceInfo info) {
        Class<?> resource = info.getResourceClass();
        return resource != null ? resource.getName() : null;
    }
}
