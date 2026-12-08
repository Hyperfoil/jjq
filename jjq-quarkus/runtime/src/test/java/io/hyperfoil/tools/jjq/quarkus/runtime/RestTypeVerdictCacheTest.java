package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyReader;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import org.junit.jupiter.api.Test;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Contention-free verdict cache pins (issue #271): the flat identity table
 * behind all four Quarkus providers must reproduce the
 * {@code ConcurrentHashMap} lookup semantics exactly (identity hits,
 * equal-but-distinct instances, no duplicate growth), stay correct under
 * concurrent population, and never grow unboundedly — and both writers
 * must short-circuit rest-replacement verdicts to the raw-type cache.
 */
class RestTypeVerdictCacheTest {

    @JqMapped
    public record OrderDto(String id, int quantity) {}

    @JqMapped
    public record UserDto(String name, int age) {}

    /** Minimal ParameterizedType for constructing distinct-but-equal instances. */
    private static final class ListType implements ParameterizedType {
        private final Class<?> element;

        ListType(Class<?> element) {
            this.element = element;
        }

        @Override public Type[] getActualTypeArguments() { return new Type[]{element}; }
        @Override public Type getRawType() { return List.class; }
        @Override public Type getOwnerType() { return null; }
        @Override public boolean equals(Object o) {
            return o instanceof ListType other && other.element == element;
        }
        @Override public int hashCode() { return element.hashCode(); }
    }

    private static JjqServerMessageBodyWriter serverWriter() {
        return new JjqServerMessageBodyWriter(JqMapper.create());
    }

    private static JjqServerMessageBodyReader serverReader() {
        return new JjqServerMessageBodyReader(JqMapper.create());
    }

    @Test
    void identityHitsAreCachedWithoutGrowth() {
        JjqServerMessageBodyWriter writer = serverWriter();
        Type listOrders = new ListType(OrderDto.class);
        assertTrue(writer.isWriteable(List.class, listOrders, (org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo) null, null));
        assertTrue(writer.isWriteable(List.class, listOrders, (org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo) null, null));
        assertTrue(writer.isWriteable(List.class, listOrders, (org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo) null, null));
        assertEquals(1, writer.genericWriteable.entryCount(List.class),
                "repeated identity hits add no entries");
    }

    @Test
    void equalButDistinctInstancesShareVerdictsAndEntries() {
        JjqServerMessageBodyWriter writer = serverWriter();
        Type first = new ListType(OrderDto.class);
        Type second = new ListType(OrderDto.class);
        assertNotSame(first, second);
        assertEquals(first, second);

        assertTrue(writer.isWriteable(List.class, first, (org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo) null, null));
        assertTrue(writer.isWriteable(List.class, second, (org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo) null, null));
        assertEquals(1, writer.genericWriteable.entryCount(List.class),
                "equal-but-distinct instances dedupe to one entry (CHM.get semantics)");

        // Declining types cache their decline identically.
        Type plainElement = new ListType(String.class);
        assertFalse(writer.isWriteable(List.class, plainElement, (org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo) null, null));
        assertFalse(writer.isWriteable(List.class, new ListType(String.class), (org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo) null, null));
        assertEquals(2, writer.genericWriteable.entryCount(List.class));
    }

    @Test
    void distinctEndpointsShareTheRawClassTable() {
        JjqServerMessageBodyWriter writer = serverWriter();
        Type listOrders = new ListType(OrderDto.class);
        Type listUsers = new ListType(UserDto.class);
        Type mapUsers = new MapType(UserDto.class);
        assertTrue(writer.isWriteable(List.class, listOrders, (org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo) null, null));
        assertTrue(writer.isWriteable(List.class, listUsers, (org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo) null, null));
        assertTrue(writer.isWriteable(Map.class, mapUsers, (org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo) null, null));
        assertEquals(2, writer.genericWriteable.entryCount(List.class));
        assertEquals(1, writer.genericWriteable.entryCount(Map.class));
    }

    private static final class MapType implements ParameterizedType {
        private final Class<?> value;

        MapType(Class<?> value) {
            this.value = value;
        }

        @Override public Type[] getActualTypeArguments() { return new Type[]{String.class, value}; }
        @Override public Type getRawType() { return Map.class; }
        @Override public Type getOwnerType() { return null; }
        @Override public boolean equals(Object o) {
            return o instanceof MapType other && other.value == value;
        }
        @Override public int hashCode() { return value.hashCode(); }
    }

    @Test
    void readerModesCacheIdentically() {
        JjqServerMessageBodyReader reader = serverReader();
        Type listOrders = new ListType(OrderDto.class);
        assertEquals(JqMappedMessageBodyReader.MODE_COLLECTION,
                reader.cachedMode(List.class, listOrders));
        assertEquals(JqMappedMessageBodyReader.MODE_COLLECTION,
                reader.cachedMode(List.class, new ListType(OrderDto.class)));
        assertEquals(1, reader.genericMode.entryCount(List.class));
        // Non-mappable element: MODE_NONE caches its decline.
        assertEquals(JqMappedMessageBodyReader.MODE_NONE,
                reader.cachedMode(List.class, new ListType(String.class)));
        assertEquals(2, reader.genericMode.entryCount(List.class));
    }

    @Test
    void concurrentPopulationStaysConsistent() throws Exception {
        JjqServerMessageBodyWriter writer = serverWriter();
        int threads = 8;
        int typesPerThread = 16;
        Type[][] types = new Type[threads][typesPerThread];
        for (int t = 0; t < threads; t++) {
            for (int i = 0; i < typesPerThread; i++) {
                // Mix of shared (same instance across threads) and distinct types
                types[t][i] = (i % 2 == 0)
                        ? new ListType(OrderDto.class)
                        : new ListType(UserDto.class);
            }
        }
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Boolean>> futures = new java.util.ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final Type[] mine = types[t];
                futures.add(pool.submit(() -> {
                    start.await();
                    boolean ok = true;
                    for (int round = 0; round < 50; round++) {
                        for (Type type : mine) {
                            ok &= writer.isWriteable(List.class, type,
                                    (org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo) null, null);
                        }
                    }
                    return ok;
                }));
            }
            start.countDown();
            for (Future<Boolean> f : futures) {
                assertTrue(f.get(30, TimeUnit.SECONDS), "all concurrent verdicts true");
            }
            // Both element types are @JqMapped: exactly 2 entries survive
            // the concurrent dedup (equal-but-distinct instances collapse).
            assertEquals(2, writer.genericWriteable.entryCount(List.class),
                    "concurrent population dedupes to the distinct types");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void restReplacementWritersShortCircuitToRawTypeVerdict() {
        // rest-replacement verdicts depend only on the raw type: parameterized
        // lookups never touch the generic table (#271 fix 1).
        JjqServerMessageBodyWriter writer =
                new JjqServerMessageBodyWriter(JqMapper.create(), true);
        assertTrue(writer.isWriteable(List.class, new ListType(OrderDto.class),
                (org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo) null, null));
        assertTrue(writer.isWriteable(List.class, new ListType(String.class),
                (org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo) null, null));
        assertTrue(writer.isWriteable(Map.class, new MapType(String.class),
                (org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo) null, null));
        // Excluded types decline regardless of the generic type.
        assertFalse(writer.isWriteable(String.class, new ListType(String.class),
                (org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo) null, null));
        assertEquals(0, writer.genericWriteable.entryCount(List.class),
                "rest-replacement lookups never populate the generic table");
        assertEquals(0, writer.genericWriteable.entryCount(Map.class));

        JjqClientMessageBodyWriter client =
                new JjqClientMessageBodyWriter(JqMapper.create(), true);
        assertTrue(client.isWriteable(List.class, new ListType(OrderDto.class), null, null));
        assertEquals(0, client.genericWriteable.entryCount(List.class));
    }

    @Test
    void cacheBoundStopsGrowthAndKeepsVerdicts() {
        // Beyond MAX_ENTRIES the table stops growing and verdicts recompute
        // per call — still correct, just uncached. Distinct (non-equal)
        // types via dedicated anonymous ParameterizedTypes, alternating a
        // DECLINING type past the cap so uncached misses cannot return a
        // stale accepted verdict.
        JjqServerMessageBodyWriter writer = serverWriter();
        for (int i = 0; i < 80; i++) {
            final int id = i;
            Type distinct = new ParameterizedType() {
                @Override public Type[] getActualTypeArguments() { return new Type[]{UniqueDto.class}; }
                @Override public Type getRawType() { return List.class; }
                @Override public Type getOwnerType() { return null; }
                @Override public boolean equals(Object o) {
                    return o instanceof ParameterizedType other
                            && other.getRawType() == List.class && hashCode() == other.hashCode();
                }
                @Override public int hashCode() { return 1_000_000 + id; }
            };
            assertTrue(writer.isWriteable(List.class, distinct,
                    (org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo) null, null));
            // Declining companion past the cap: every uncached miss must
            // recompute the correct false, never a stale true.
            Type declining = new ParameterizedType() {
                @Override public Type[] getActualTypeArguments() { return new Type[]{String.class}; }
                @Override public Type getRawType() { return List.class; }
                @Override public Type getOwnerType() { return null; }
                @Override public boolean equals(Object o) {
                    return o instanceof ParameterizedType other
                            && other.getRawType() == List.class && hashCode() == other.hashCode();
                }
                @Override public int hashCode() { return 2_000_000 + id; }
            };
            assertFalse(writer.isWriteable(List.class, declining,
                    (org.jboss.resteasy.reactive.server.spi.ResteasyReactiveResourceInfo) null, null));
        }
        assertTrue(writer.genericWriteable.entryCount(List.class) <= 64,
                "table growth is bounded");
    }

    @Test
    void clientReaderSharesTheCacheBehavior() {
        JjqClientMessageBodyReader reader = new JjqClientMessageBodyReader(JqMapper.create());
        Type listOrders = new ListType(OrderDto.class);
        assertTrue(reader.isReadable(List.class, listOrders, null, null));
        assertTrue(reader.isReadable(List.class, new ListType(OrderDto.class), null, null));
        assertEquals(1, reader.genericMode.entryCount(List.class),
                "client reader dedupes equal-but-distinct instances identically");
        assertFalse(reader.isReadable(List.class, new ListType(String.class), null, null));
        assertEquals(2, reader.genericMode.entryCount(List.class));
    }

    @JqMapped
    public record UniqueDto(String v) {}
}
