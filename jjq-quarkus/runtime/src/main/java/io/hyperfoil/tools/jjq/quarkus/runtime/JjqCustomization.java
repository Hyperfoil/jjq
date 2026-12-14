package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.lang.reflect.Method;
import java.lang.reflect.Type;

import io.hyperfoil.tools.jjq.mapper.JqMapper;

/**
 * Client-side endpoint customization (issue #296). Uses only
 * {@link Method} and the generated registry, so client-only applications do
 * not load any server SPI types.
 */
final class JjqCustomization {

    private final JjqCustomizationSupport support;

    JjqCustomization(Iterable<JjqCustomizationRegistry> registries) {
        this.support = new JjqCustomizationSupport(registries);
    }

    JqMapper serialize(JqMapper base, Type type, Method method) {
        if (method == null) return base;
        return support.apply(true, methodKey(method), method.getDeclaringClass().getName(),
                base, type);
    }

    JqMapper deserialize(JqMapper base, Type type, Method method) {
        if (method == null) return base;
        return support.apply(false, methodKey(method), method.getDeclaringClass().getName(),
                base, type);
    }

    static String methodKey(Method method) {
        Class<?>[] parameterTypes = method.getParameterTypes();
        String[] names = new String[parameterTypes.length];
        for (int i = 0; i < parameterTypes.length; i++) {
            names[i] = parameterTypes[i].getName();
        }
        return JjqEndpointKeys.methodId(method.getDeclaringClass().getName(),
                method.getName(), names);
    }
}
