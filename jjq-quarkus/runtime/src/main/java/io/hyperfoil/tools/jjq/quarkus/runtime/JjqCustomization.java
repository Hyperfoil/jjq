package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;

import org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapperException;
import io.hyperfoil.tools.jjq.quarkus.CustomDeserialization;
import io.hyperfoil.tools.jjq.quarkus.CustomSerialization;

/**
 * Per-endpoint mapper customization (issue #296). Function instances are
 * cached per annotated method/class on the provider singleton, so dev-mode
 * reloads drop them together with the provider.
 */
final class JjqCustomization {

    private final ConcurrentHashMap<String, BiFunction<JqMapper, Type, JqMapper>> functions =
            new ConcurrentHashMap<>();

    JqMapper serialize(JqMapper base, Type type, ResteasyReactiveResourceInfo info) {
        if (info == null) return base;
        CustomSerialization custom = methodAnnotation(info, CustomSerialization.class);
        if (custom == null) {
            custom = info.getResourceClass().getAnnotation(CustomSerialization.class);
        }
        if (custom == null) return base;
        return apply(custom.value(), base, type,
                "serialize:" + MethodKey.of(info) + ":" + type.getTypeName());
    }

    JqMapper deserialize(JqMapper base, Type type, ResteasyReactiveResourceInfo info) {
        if (info == null) return base;
        CustomDeserialization custom = methodAnnotation(info, CustomDeserialization.class);
        if (custom == null) {
            custom = info.getResourceClass().getAnnotation(CustomDeserialization.class);
        }
        if (custom == null) return base;
        return apply(custom.value(), base, type,
                "deserialize:" + MethodKey.of(info) + ":" + type.getTypeName());
    }

    JqMapper serialize(JqMapper base, Type type, Method method) {
        if (method == null) return base;
        CustomSerialization custom = method.getAnnotation(CustomSerialization.class);
        if (custom == null) {
            custom = method.getDeclaringClass().getAnnotation(CustomSerialization.class);
        }
        if (custom == null) return base;
        return apply(custom.value(), base, type,
                "serialize:" + MethodKey.of(method) + ":" + type.getTypeName());
    }

    JqMapper deserialize(JqMapper base, Type type, Method method) {
        if (method == null) return base;
        CustomDeserialization custom = method.getAnnotation(CustomDeserialization.class);
        if (custom == null) {
            custom = method.getDeclaringClass().getAnnotation(CustomDeserialization.class);
        }
        if (custom == null) return base;
        return apply(custom.value(), base, type,
                "deserialize:" + MethodKey.of(method) + ":" + type.getTypeName());
    }

    private static <A extends java.lang.annotation.Annotation> A methodAnnotation(
            ResteasyReactiveResourceInfo info, Class<A> type) {
        for (var annotation : info.getAnnotations()) {
            if (annotation.annotationType() == type) return type.cast(annotation);
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private JqMapper apply(Class<? extends BiFunction<JqMapper, Type, JqMapper>> functionClass,
            JqMapper base, Type type, String key) {
        BiFunction<JqMapper, Type, JqMapper> function = functions.computeIfAbsent(key,
                ignored -> instantiate(functionClass));
        JqMapper result = function.apply(base, type);
        if (result == null) {
            throw new JqMapperException("Custom mapper function " + functionClass.getName()
                    + " returned null for " + type);
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static BiFunction<JqMapper, Type, JqMapper> instantiate(Class<?> functionClass) {
        try {
            return (BiFunction<JqMapper, Type, JqMapper>) functionClass
                    .getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException e) {
            throw new JqMapperException("Custom mapper function " + functionClass.getName()
                    + " must have a public no-arg constructor", e);
        }
    }

    private static final class MethodKey {
        private MethodKey() {
        }

        static String of(ResteasyReactiveResourceInfo info) {
            return info.getMethodId();
        }

        static String of(Method method) {
            return method.toGenericString();
        }
    }
}
