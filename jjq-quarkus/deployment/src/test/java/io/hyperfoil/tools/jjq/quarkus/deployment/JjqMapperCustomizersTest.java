package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.annotation.Annotation;
import java.util.Iterator;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge;
import io.hyperfoil.tools.jjq.quarkus.runtime.JjqMapperCustomizers;
import io.hyperfoil.tools.jjq.quarkus.test.AliasBridge;
import io.quarkus.arc.ClientProxy;
import io.quarkus.arc.InjectableBean;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.util.TypeLiteral;

/**
 * Runtime bridge registration details (issue #295 review): normal-scoped
 * CDI beans arrive as client proxies and must be unwrapped before the
 * already-registered class-name set is consulted.
 */
class JjqMapperCustomizersTest {

    /** ArC client proxy shape: a subclass exposing the contextual instance. */
    static final class AliasProxy extends AliasBridge implements ClientProxy {
        private final AliasBridge target = new AliasBridge();

        @Override
        public Object arc_contextualInstance() {
            return target;
        }

        @Override
        public InjectableBean<?> arc_bean() {
            return null;
        }
    }

    @Test
    void proxyIsUnwrappedBeforeDeduplication() {
        JqMapper.Builder builder = JqMapper.builder();
        JjqMapperCustomizers.registerBridges(builder, instance(new AliasProxy()),
                List.of(AliasBridge.class.getName()));
        assertEquals(0, builder.bridgeCount(),
                "the proxy must unwrap to the already-registered bridge class");
    }

    @Test
    void proxyIsRegisteredOnceWhenNotBaked() {
        JqMapper.Builder builder = JqMapper.builder();
        JjqMapperCustomizers.registerBridges(builder, instance(new AliasProxy()), List.of());
        assertEquals(1, builder.bridgeCount());
    }

    private static <T> Instance<T> instance(T value) {
        return new Instance<>() {
            @Override
            public Instance<T> select(Annotation... qualifiers) {
                return this;
            }

            @Override
            @SuppressWarnings("unchecked")
            public <U extends T> Instance<U> select(Class<U> subtype,
                    Annotation... qualifiers) {
                return (Instance<U>) this;
            }

            @Override
            @SuppressWarnings("unchecked")
            public <U extends T> Instance<U> select(TypeLiteral<U> subtype,
                    Annotation... qualifiers) {
                return (Instance<U>) this;
            }

            @Override
            public boolean isUnsatisfied() {
                return false;
            }

            @Override
            public boolean isAmbiguous() {
                return false;
            }

            @Override
            public void destroy(T instance) {
            }

            @Override
            public Handle<T> getHandle() {
                throw new UnsupportedOperationException("single value");
            }

            @Override
            public Iterable<? extends Handle<T>> handles() {
                return List.of();
            }

            @Override
            public T get() {
                return value;
            }

            @Override
            public Iterator<T> iterator() {
                return List.of(value).iterator();
            }
        };
    }
}
