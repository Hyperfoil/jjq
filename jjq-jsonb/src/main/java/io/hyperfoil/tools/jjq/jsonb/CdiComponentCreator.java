package io.hyperfoil.tools.jjq.jsonb;

import jakarta.enterprise.context.spi.CreationalContext;
import jakarta.enterprise.inject.spi.AnnotatedType;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.enterprise.inject.spi.InjectionTarget;
import jakarta.inject.Inject;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Set;

/**
 * Standard Jakarta CDI fallback for {@link JjqJsonbBridge#instantiate}:
 * resolves JSON-B adapters, serializers, deserializers, and visibility
 * strategies through the active {@link CDI} container when no integration-
 * specific {@link JjqJsonbComponentCreator} (such as Quarkus ArC) claims
 * the type. Only loaded when {@code jakarta.enterprise.inject.spi.CDI} is
 * present on the classpath.
 */
final class CdiComponentCreator {

    private CdiComponentCreator() {
    }

    @SuppressWarnings("unchecked")
    static <T> JjqJsonbComponentCreator.ComponentHandle<T> create(Class<T> type) {
        BeanManager bm;
        try {
            CDI<Object> cdi = CDI.current();
            if (cdi == null) return null;
            bm = cdi.getBeanManager();
            if (bm == null) return null;
        } catch (IllegalStateException | NoClassDefFoundError e) {
            return null;
        }
        Set<Bean<?>> beans = bm.getBeans(type);
        if (beans != null && !beans.isEmpty()) {
            Bean<?> bean = bm.resolve(beans);
            if (bean != null) {
                CreationalContext<?> ctx = bm.createCreationalContext(bean);
                try {
                    Object ref = bm.getReference(bean, type, ctx);
                    return new JjqJsonbComponentCreator.ComponentHandle<>() {
                        @Override
                        public T instance() {
                            return (T) ref;
                        }

                        @Override
                        public void close() {
                            ctx.release();
                        }
                    };
                } catch (RuntimeException e) {
                    ctx.release();
                    throw e;
                }
            }
        }
        if (!hasInjectionPoints(type)) {
            return null;
        }
        AnnotatedType<T> at = bm.createAnnotatedType(type);
        InjectionTarget<T> it = bm.getInjectionTargetFactory(at).createInjectionTarget(null);
        CreationalContext<T> ctx = bm.createCreationalContext(null);
        try {
            T instance = it.produce(ctx);
            it.inject(instance, ctx);
            it.postConstruct(instance);
            return new JjqJsonbComponentCreator.ComponentHandle<>() {
                @Override
                public T instance() {
                    return instance;
                }

                @Override
                public void close() {
                    try {
                        it.preDestroy(instance);
                        it.dispose(instance);
                    } finally {
                        ctx.release();
                    }
                }
            };
        } catch (RuntimeException e) {
            ctx.release();
            throw e;
        }
    }

    private static boolean hasInjectionPoints(Class<?> type) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (f.isAnnotationPresent(Inject.class)) return true;
            }
            for (Method m : c.getDeclaredMethods()) {
                if (m.isAnnotationPresent(Inject.class)) return true;
            }
            for (Constructor<?> ctor : c.getDeclaredConstructors()) {
                if (ctor.isAnnotationPresent(Inject.class)) return true;
            }
        }
        return false;
    }
}
