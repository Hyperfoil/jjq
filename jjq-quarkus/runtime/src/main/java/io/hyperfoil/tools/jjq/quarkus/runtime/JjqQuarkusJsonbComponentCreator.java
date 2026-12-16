package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jsonb.JjqJsonbComponentCreator;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.arc.InstanceHandle;

/**
 * Resolves JSON-B adapter/serializer/deserializer/visibility components
 * through ArC when they are CDI beans, giving them full dependency
 * injection. Classes that are not beans fall back to reflective
 * instantiation in {@code jjq-jsonb}.
 */
public final class JjqQuarkusJsonbComponentCreator implements JjqJsonbComponentCreator {

    /** Creates the creator (ServiceLoader requirement). */
    public JjqQuarkusJsonbComponentCreator() {
    }

    @Override
    public <T> T getOrCreateComponent(Class<T> type) {
        ArcContainer container = Arc.container();
        if (container == null) {
            return null;
        }
        InstanceHandle<T> handle = container.instance(type);
        if (handle.isAvailable()) {
            return handle.get();
        }
        return null;
    }

    @Override
    public <T> ComponentHandle<T> createComponent(Class<T> type) {
        ArcContainer container = Arc.container();
        if (container == null) {
            return null;
        }
        InstanceHandle<T> handle = container.instance(type);
        if (!handle.isAvailable()) {
            return null;
        }
        T instance = handle.get();
        return new ComponentHandle<>() {
            @Override
            public T instance() {
                return instance;
            }

            @Override
            public void close() {
                handle.close();
            }
        };
    }
}
