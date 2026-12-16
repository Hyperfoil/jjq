package io.hyperfoil.tools.jjq.jsonb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.jsonb.JsonbAnnotationBridge;
import io.hyperfoil.tools.jjq.value.JqValue;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.se.SeContainer;
import jakarta.enterprise.inject.se.SeContainerInitializer;
import jakarta.inject.Inject;
import jakarta.json.JsonValue;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.adapter.JsonbAdapter;
import jakarta.json.bind.annotation.JsonbTypeAdapter;

/**
 * Verifies Jakarta CDI integration details beyond the TCK:
 * <ol>
 *   <li>Dependent CDI components created for a {@code Jsonb} instance receive
 *       {@code @Inject} dependencies and have their {@code @PreDestroy}
 *       callbacks invoked once when {@link Jsonb#close()} is called.</li>
 *   <li>{@link JjqJsonbProvider} operates cleanly with no
 *       {@code jakarta.enterprise.*} or {@code jakarta.inject.*} classes on the
 *       classpath (no {@code NoClassDefFoundError}).</li>
 * </ol>
 */
class JjqJsonbCdiTest {

    static final AtomicInteger DESTROYED = new AtomicInteger();

    @Dependent
    public static class PrefixService {
        public String prefix() {
            return "weld:";
        }
    }

    @Dependent
    public static class TrackedAdapter implements JsonbAdapter<String, String> {
        @Inject
        PrefixService service;

        @Override
        public String adaptToJson(String obj) {
            return service.prefix() + obj;
        }

        @Override
        public String adaptFromJson(String obj) {
            return obj.substring(service.prefix().length());
        }

        @PreDestroy
        void onDestroy() {
            DESTROYED.incrementAndGet();
        }
    }

    public static class TrackedHolder {
        @JsonbTypeAdapter(TrackedAdapter.class)
        public String value;

        public TrackedHolder() {}

        public TrackedHolder(String value) {
            this.value = value;
        }
    }

    @Test
    void dependentCdiAdapterIsInjectedAndReleasedOnJsonbClose() throws Exception {
        DESTROYED.set(0);
        try (SeContainer ignored = SeContainerInitializer.newInstance()
                .disableDiscovery()
                .addBeanClasses(PrefixService.class, TrackedAdapter.class)
                .initialize()) {
            Jsonb jsonb = JsonbBuilder.create();
            assertEquals("{\"value\":\"weld:hello\"}", jsonb.toJson(new TrackedHolder("hello")));
            TrackedHolder parsed = jsonb.fromJson("{\"value\":\"weld:world\"}", TrackedHolder.class);
            assertEquals("world", parsed.value);
            assertEquals(0, DESTROYED.get(), "@PreDestroy must not fire before Jsonb.close()");

            jsonb.close();
            assertEquals(1, DESTROYED.get(), "@PreDestroy must fire once on Jsonb.close()");

            // Idempotent second close.
            jsonb.close();
            assertEquals(1, DESTROYED.get());
        }
    }

    public static class PlainAdapter implements JsonbAdapter<String, String> {
        @Override
        public String adaptToJson(String obj) {
            return "plain:" + obj;
        }

        @Override
        public String adaptFromJson(String obj) {
            return obj.substring("plain:".length());
        }
    }

    public static class PlainHolder {
        @JsonbTypeAdapter(PlainAdapter.class)
        public String value;

        public PlainHolder() {}

        public PlainHolder(String value) {
            this.value = value;
        }
    }

    public static final class NoCdiRunner {
        public static String roundTrip() throws Exception {
            try (Jsonb jsonb = new JjqJsonbProvider().create().build()) {
                String json = jsonb.toJson(new PlainHolder("ok"));
                PlainHolder back = jsonb.fromJson(json, PlainHolder.class);
                return json + "|" + back.value;
            }
        }
    }

    @Test
    void operatesWithoutCdiApiClassesOnClasspath() throws Exception {
        List<URL> urls = new ArrayList<>();
        for (Class<?> anchor : new Class<?>[]{
                JjqJsonbProvider.class,
                JjqJsonbCdiTest.class,
                JsonbAnnotationBridge.class,
                JqMapper.class,
                JqValue.class,
                Jsonb.class,
                JsonValue.class
        }) {
            URL loc = anchor.getProtectionDomain().getCodeSource().getLocation();
            if (!urls.contains(loc)) {
                urls.add(loc);
            }
        }
        try (URLClassLoader isolated = new URLClassLoader(urls.toArray(URL[]::new),
                ClassLoader.getPlatformClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("jakarta.enterprise.") || name.startsWith("jakarta.inject.")) {
                    throw new ClassNotFoundException("Blocked in no-CDI isolation test: " + name);
                }
                return super.loadClass(name, resolve);
            }
        }) {
            Class<?> bridgeClass = isolated.loadClass(JjqJsonbBridge.class.getName());
            java.lang.reflect.Field cdiFlag = bridgeClass.getDeclaredField("CDI_AVAILABLE");
            cdiFlag.setAccessible(true);
            assertFalse(cdiFlag.getBoolean(null), "CDI must not be visible in isolated classloader");

            Class<?> runner = isolated.loadClass(NoCdiRunner.class.getName());
            String result = (String) runner.getMethod("roundTrip").invoke(null);
            assertTrue(result.equals("{\"value\":\"plain:ok\"}|ok"), "Unexpected result: " + result);
        }
    }
}
