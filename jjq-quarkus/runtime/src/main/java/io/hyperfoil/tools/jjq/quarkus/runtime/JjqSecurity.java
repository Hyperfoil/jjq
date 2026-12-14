package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.lang.annotation.Annotation;

import org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo;

import io.hyperfoil.tools.jjq.mapper.SecureFieldFilter;
import io.hyperfoil.tools.jjq.quarkus.DisableSecureSerialization;
import io.hyperfoil.tools.jjq.quarkus.EnableSecureSerialization;
import jakarta.ws.rs.core.SecurityContext;

/**
 * Request-scoped bridge between the JAX-RS {@link SecurityContext} and the
 * mapper's secure-field filter (issue #296). Mirrors Quarkus REST Jackson's
 * role filtering without a hard dependency on {@code quarkus-security}: the
 * writer installs the current context around one serialization pass, and
 * the filter answers role checks from it.
 */
final class JjqSecurity {

    private static final ThreadLocal<SecurityContext> CURRENT = new ThreadLocal<>();

    /** Stateless filter: reads the request holder installed by {@link #enter}. */
    static final SecureFieldFilter FILTER = JjqSecurity::hasAnyRole;

    private JjqSecurity() {
    }

    static SecurityContext enter(SecurityContext context) {
        SecurityContext previous = CURRENT.get();
        if (context != null) {
            CURRENT.set(context);
        } else {
            CURRENT.remove();
        }
        return previous;
    }

    static void exit(SecurityContext previous) {
        if (previous != null) {
            CURRENT.set(previous);
        } else {
            CURRENT.remove();
        }
    }

    static boolean hasAnyRole(String[] rolesAllowed) {
        SecurityContext context = CURRENT.get();
        if (context == null || rolesAllowed == null) return false;
        for (String role : rolesAllowed) {
            if (context.isUserInRole(role)) return true;
        }
        return false;
    }

    /**
     * Whether secure-field filtering applies to a resource method. A method
     * annotation wins over the resource class; filtering is on by default
     * and only fields carrying {@code @SecureField} are affected.
     */
    static boolean enabled(ResteasyReactiveResourceInfo info) {
        if (info == null) return true;
        if (has(info.getAnnotations(), DisableSecureSerialization.class)) return false;
        if (has(info.getAnnotations(), EnableSecureSerialization.class)) return true;
        Class<?> resourceClass = info.getResourceClass();
        if (resourceClass != null) {
            if (resourceClass.isAnnotationPresent(DisableSecureSerialization.class)) return false;
            if (resourceClass.isAnnotationPresent(EnableSecureSerialization.class)) return true;
        }
        return true;
    }

    static boolean enabled(Annotation[] annotations) {
        if (annotations == null) return true;
        if (has(annotations, DisableSecureSerialization.class)) return false;
        return true;
    }

    /** Per-provider decision cache for resource methods (issue #296). */
    static final class Cache {
        private final java.util.concurrent.ConcurrentHashMap<ResteasyReactiveResourceInfo, Boolean> cache =
                new java.util.concurrent.ConcurrentHashMap<>();

        boolean enabled(ResteasyReactiveResourceInfo info) {
            if (info == null) return true;
            return cache.computeIfAbsent(info, JjqSecurity::enabled);
        }
    }

    private static boolean has(Annotation[] annotations, Class<? extends Annotation> type) {
        if (annotations == null) return false;
        for (Annotation annotation : annotations) {
            if (annotation.annotationType() == type) return true;
        }
        return false;
    }
}
