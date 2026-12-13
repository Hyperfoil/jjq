package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.hyperfoil.tools.jjq.jakarta.ViewSupport;
import org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo;

/**
 * Per-resource-method view resolution for the Quarkus REST providers
 * (issue #297). The method and parameter annotations are inspected once
 * per Java method and cached, so endpoints without views pay one map lookup
 * and zero reflection.
 */
final class JjqViewSupport {

    private record MethodViews(Class<?> methodView,
            Map<Class<?>, Class<?>> parameterViews) {
    }

    private static final ConcurrentHashMap<Method, MethodViews> CACHE =
            new ConcurrentHashMap<>();

    private JjqViewSupport() {
    }

    /** View declared on the resource method, or null. */
    static Class<?> viewFor(ResteasyReactiveResourceInfo info) {
        MethodViews views = views(info);
        return views == null ? null : views.methodView();
    }

    /**
     * View for a body parameter: the method-level view wins, then the
     * parameter's own annotation for the declared raw type.
     */
    static Class<?> viewFor(ResteasyReactiveResourceInfo info, Class<?> parameterType) {
        MethodViews views = views(info);
        if (views == null) return null;
        if (views.methodView() != null) return views.methodView();
        return views.parameterViews().get(parameterType);
    }

    /** View declared by a provider's annotation array (portable routes). */
    static Class<?> viewFrom(Annotation[] annotations) {
        return ViewSupport.viewFrom(annotations);
    }

    private static MethodViews views(ResteasyReactiveResourceInfo info) {
        if (info == null) return null;
        Method method = info.getMethod();
        if (method == null) {
            return new MethodViews(ViewSupport.viewFrom(info.getAnnotations()), Map.of());
        }
        return CACHE.computeIfAbsent(method, key -> {
            Class<?> methodView = ViewSupport.viewFrom(info.getAnnotations());
            Map<Class<?>, Class<?>> parameterViews = new LinkedHashMap<>();
            Class<?>[] parameterTypes = info.getParameterTypes();
            for (int i = 0; parameterTypes != null && i < parameterTypes.length; i++) {
                Class<?> view = ViewSupport.viewFrom(info.getParameterAnnotations(i));
                if (view != null) {
                    parameterViews.putIfAbsent(parameterTypes[i], view);
                }
            }
            return new MethodViews(methodView, Map.copyOf(parameterViews));
        });
    }
}
