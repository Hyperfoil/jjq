package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.lang.annotation.Annotation;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.hyperfoil.tools.jjq.jakarta.ViewSupport;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo;

/**
 * Per-resource-method view resolution for the Quarkus REST providers
 * (issue #297). Caches are owned by the provider singletons; only
 * {@code ResteasyReactiveResourceInfo} identity keys are retained (no
 * {@code Method} reflection and no static app-class retention, so dev-mode
 * reloads are safe).
 */
final class JjqViewSupport {

    private JjqViewSupport() {
    }

    /**
     * Create an instance cache bound to one provider's mapper.
     *
     * @param mapper the application mapper carrying the bridge registry
     * @return a provider-local cache
     */
    static Cache cache(JqMapper mapper) {
        return new Cache(mapper, true);
    }

    /**
     * Create an instance cache bound to one provider's mapper with an
     * augmentation-resolved fast-exit flag.
     *
     * @param mapper  the application mapper carrying the bridge registry
     * @param enabled whether any view annotation may be present in the app
     * @return a provider-local cache
     */
    static Cache cache(JqMapper mapper, boolean enabled) {
        return new Cache(mapper, enabled);
    }

    /** Provider-local view cache; dies with the singleton on reload. */
    static final class Cache {

        private final JqMapper mapper;
        private final boolean enabled;
        private final ConcurrentHashMap<ResteasyReactiveResourceInfo, MethodViews> cache =
                new ConcurrentHashMap<>();

        private Cache(JqMapper mapper, boolean enabled) {
            this.mapper = mapper;
            this.enabled = enabled;
        }

        /** View declared on the resource method, or null. */
        Class<?> methodView(ResteasyReactiveResourceInfo info) {
            MethodViews views = views(info);
            return views == null ? null : views.methodView();
        }

        /**
         * View for a body parameter: its own annotation wins over a wider
         * method-level view, falling back to the method view when absent.
         */
        Class<?> parameterView(ResteasyReactiveResourceInfo info, Class<?> parameterType) {
            MethodViews views = views(info);
            if (views == null) return null;
            Class<?> parameterView = views.parameterViews().get(parameterType);
            return parameterView != null ? parameterView : views.methodView();
        }

        private MethodViews views(ResteasyReactiveResourceInfo info) {
            if (!enabled || info == null) return null;
            MethodViews existing = cache.get(info);
            if (existing != null) return existing;
            return cache.computeIfAbsent(info, this::build);
        }

        private MethodViews build(ResteasyReactiveResourceInfo info) {
            Class<?> methodView = ViewSupport.viewFrom(info.getAnnotations(), mapper);
            Map<Class<?>, Class<?>> parameterViews = new LinkedHashMap<>();
            Class<?>[] parameterTypes = info.getParameterTypes();
            for (int i = 0; parameterTypes != null && i < parameterTypes.length; i++) {
                Class<?> view = ViewSupport.viewFrom(info.getParameterAnnotations(i), mapper);
                if (view != null) {
                    parameterViews.putIfAbsent(parameterTypes[i], view);
                }
            }
            return new MethodViews(methodView, Map.copyOf(parameterViews));
        }
    }

    private record MethodViews(Class<?> methodView,
            Map<Class<?>, Class<?>> parameterViews) {
    }

    /** First view declared by an annotation array (portable routes). */
    static Class<?> viewFrom(Annotation[] annotations, JqMapper mapper) {
        return ViewSupport.viewFrom(annotations, mapper);
    }
}
