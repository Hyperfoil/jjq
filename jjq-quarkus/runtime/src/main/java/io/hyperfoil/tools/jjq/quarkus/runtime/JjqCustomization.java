package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.util.concurrent.ConcurrentHashMap;

import io.hyperfoil.tools.jjq.mapper.JqMapper;

/**
 * Client-side endpoint customization (issue #296). Uses only
 * {@link Method} and the generated registry, so client-only applications do
 * not load any server SPI types. Function resolution (including misses) is
 * cached per method, so unannotated endpoints do not rebuild keys or scan
 * registries per request.
 */
final class JjqCustomization {

    private final JjqCustomizationSupport support;
    private final ConcurrentHashMap<Method, JjqCustomizationSupport.Resolved> serializers =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Method, JjqCustomizationSupport.Resolved> deserializers =
            new ConcurrentHashMap<>();

    JjqCustomization(Iterable<JjqCustomizationRegistry> registries) {
        this.support = new JjqCustomizationSupport(registries);
    }

    boolean isEmpty() {
        return support.isEmpty();
    }

    JqMapper serialize(JqMapper base, Type type, Method method) {
        if (method == null || support.isEmpty()) return base;
        return support.derive(serializers.computeIfAbsent(method,
                m -> support.resolve(true, methodKey(m), m.getDeclaringClass().getName())),
                base, type);
    }

    JqMapper deserialize(JqMapper base, Type type, Method method) {
        if (method == null || support.isEmpty()) return base;
        return support.derive(deserializers.computeIfAbsent(method,
                m -> support.resolve(false, methodKey(m), m.getDeclaringClass().getName())),
                base, type);
    }

    private static String methodKey(Method method) {
        Class<?>[] parameterTypes = method.getParameterTypes();
        String[] names = new String[parameterTypes.length];
        for (int i = 0; i < parameterTypes.length; i++) {
            names[i] = parameterTypes[i].getName();
        }
        return JjqEndpointKeys.methodId(method.getDeclaringClass().getName(),
                method.getName(), names);
    }
}
