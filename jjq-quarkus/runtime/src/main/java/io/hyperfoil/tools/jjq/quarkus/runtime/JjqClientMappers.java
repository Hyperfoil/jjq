package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.ConcurrentHashMap;

import org.jboss.resteasy.reactive.client.impl.RestClientRequestContext;

import io.hyperfoil.tools.jjq.jakarta.MapperResolver;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapperException;
import io.hyperfoil.tools.jjq.quarkus.ClientObjectMapper;
import jakarta.ws.rs.core.MediaType;

/**
 * Per-client mapper resolution (issue #296): a {@code @ClientObjectMapper}
 * static method on the client interface wins over a client-context
 * {@link jakarta.ws.rs.ext.ContextResolver ContextResolver}, which wins over
 * the application-wide mapper.
 */
final class JjqClientMappers {

    private final JqMapper fallback;
    private final ConcurrentHashMap<Class<?>, JqMapper> perClient = new ConcurrentHashMap<>();

    JjqClientMappers(JqMapper fallback) {
        this.fallback = fallback;
    }

    JqMapper resolve(RestClientRequestContext context, Class<?> type, MediaType mediaType) {
        Method invoked = context != null ? context.getInvokedMethod() : null;
        var providers = context != null
                ? context.getOrCreateClientRequestContext().getProviders() : null;
        JqMapper resolved = context != null
                ? MapperResolver.resolve(providers, fallback, type, mediaType)
                : fallback;
        if (invoked == null) return resolved;
        JqMapper client = perClient.get(invoked.getDeclaringClass());
        if (client == null) {
            Method provider = findMapperMethod(invoked.getDeclaringClass());
            if (provider == null) return resolved;
            client = invoke(provider);
            perClient.put(invoked.getDeclaringClass(), client);
        }
        return client;
    }

    private static Method findMapperMethod(Class<?> clientClass) {
        Method found = null;
        for (Method method : clientClass.getDeclaredMethods()) {
            if (!method.isAnnotationPresent(ClientObjectMapper.class)) continue;
            if (found != null) {
                throw new JqMapperException("Only one @ClientObjectMapper method is allowed on "
                        + clientClass.getName());
            }
            found = method;
        }
        return found;
    }

    private JqMapper invoke(Method method) {
        if (!Modifier.isStatic(method.getModifiers())) {
            throw new JqMapperException("@ClientObjectMapper method " + method
                    + " must be static");
        }
        if (!JqMapper.class.isAssignableFrom(method.getReturnType())) {
            throw new JqMapperException("@ClientObjectMapper method " + method
                    + " must return JqMapper");
        }
        Object[] args;
        if (method.getParameterCount() == 0) {
            args = new Object[0];
        } else if (method.getParameterCount() == 1
                && method.getParameterTypes()[0].isAssignableFrom(fallback.getClass())) {
            args = new Object[]{fallback};
        } else {
            throw new JqMapperException("@ClientObjectMapper method " + method
                    + " must take no arguments or a single JqMapper");
        }
        try {
            method.setAccessible(true);
            return (JqMapper) method.invoke(null, args);
        } catch (IllegalAccessException | InvocationTargetException e) {
            Throwable cause = e instanceof InvocationTargetException ite ? ite.getCause() : e;
            throw new JqMapperException("@ClientObjectMapper method " + method + " failed", cause);
        }
    }
}
