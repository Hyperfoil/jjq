package io.hyperfoil.tools.jjq.jakarta;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Pins for {@link JavaTypeVerdictCache} (issue #273): verdicts match
 * {@link CollectionSupport#bindsThroughMapper(Type)} for every shape, the
 * identity table serves repeated and alternating descriptors, and the entry
 * cap keeps the table bounded while recomputing correct verdicts past it.
 */
class JavaTypeVerdictCacheTest {

    @io.hyperfoil.tools.jjq.mapper.JqMapped
    record Mapped(String label, int score) {}

    /** Declared generic type of a field captured through an anonymous class. */
    private static Type declared(String fieldName, Class<?> owner) throws Exception {
        return owner.getDeclaredField(fieldName).getGenericType();
    }

    @SuppressWarnings("unused")
    private static class Columns {
        List<Mapped> listOfMapped;
        List<String> listOfString;
        Map<String, Mapped> mapOfMapped;
        Map<Long, Mapped> mapOfLongKeys;
        List<List<Mapped>> nestedGenerics;
        Mapped[] arrayOfMapped;
        String[] arrayOfString;
    }

    private static final class ColumnsFixture {
        final JavaTypeVerdictCache cache = new JavaTypeVerdictCache();

        SimpleJavaType<List<Mapped>> listOfMapped() throws Exception {
            return new SimpleJavaType<>((Class) List.class, declared("listOfMapped", Columns.class));
        }

        SimpleJavaType<List<String>> listOfString() throws Exception {
            return new SimpleJavaType<>((Class) List.class, declared("listOfString", Columns.class));
        }

        SimpleJavaType<Map<String, Mapped>> mapOfMapped() throws Exception {
            return new SimpleJavaType<>((Class) Map.class, declared("mapOfMapped", Columns.class));
        }

        SimpleJavaType<Map<Long, Mapped>> mapOfLongKeys() throws Exception {
            return new SimpleJavaType<>((Class) Map.class, declared("mapOfLongKeys", Columns.class));
        }

        SimpleJavaType<List<List<Mapped>>> nestedGenerics() throws Exception {
            return new SimpleJavaType<>((Class) List.class, declared("nestedGenerics", Columns.class));
        }

        SimpleJavaType<Mapped[]> arrayOfMapped() {
            return new SimpleJavaType<>((Class) Mapped[].class);
        }

        SimpleJavaType<String[]> arrayOfString() {
            return new SimpleJavaType<>((Class) String[].class);
        }
    }

    @Test
    void verdictsMatchUncachedWalk() throws Exception {
        ColumnsFixture f = new ColumnsFixture();
        assertTrue(f.cache.bindsThroughMapper(f.listOfMapped()));
        assertTrue(f.cache.bindsThroughMapper(f.mapOfMapped()));
        assertTrue(f.cache.bindsThroughMapper(f.arrayOfMapped()));
        assertFalse(f.cache.bindsThroughMapper(f.listOfString()));
        assertFalse(f.cache.bindsThroughMapper(f.mapOfLongKeys()));
        assertFalse(f.cache.bindsThroughMapper(f.nestedGenerics()));
        assertFalse(f.cache.bindsThroughMapper(f.arrayOfString()));
    }

    @Test
    void repeatedAndAlternatingDescriptorsStayCorrect() throws Exception {
        ColumnsFixture f = new ColumnsFixture();
        var listOfMapped = f.listOfMapped();
        var listOfString = f.listOfString();
        // Repeat before alternation: first-seen verdicts serve as-is.
        assertTrue(f.cache.bindsThroughMapper(listOfMapped));
        assertTrue(f.cache.bindsThroughMapper(listOfMapped));
        assertFalse(f.cache.bindsThroughMapper(listOfString));
        // Alternation across "columns" hits the flat table, not just the slot.
        for (int i = 0; i < 5; i++) {
            assertTrue(f.cache.bindsThroughMapper(listOfMapped));
            assertFalse(f.cache.bindsThroughMapper(listOfString));
        }
        assertEquals(2, f.cache.entryCount());
    }

    @Test
    void equalButDistinctDescriptorsEachBindCorrectly() throws Exception {
        ColumnsFixture f = new ColumnsFixture();
        // Two descriptors describing the same List<MappedPayload> shape:
        // identity keying caches them separately but serves exact verdicts.
        var first = f.listOfMapped();
        var second = f.listOfMapped();
        assertTrue(first.getJavaType() instanceof ParameterizedType);
        assertTrue(f.cache.bindsThroughMapper(first));
        assertTrue(f.cache.bindsThroughMapper(second));
        assertEquals(2, f.cache.entryCount());
    }

    @Test
    void capBoundsTheTableAndRecomputesPastIt() throws Exception {
        ColumnsFixture f = new ColumnsFixture();
        List<SimpleJavaType<List<Mapped>>> beyond = new ArrayList<>();
        // Distinct identity per call (same declared shape): each takes a slot
        // until the cap, then verdicts recompute per call without growth.
        for (int i = 0; i < 80; i++) {
            beyond.add(f.listOfMapped());
        }
        // Interleave a declining descriptor: past the cap its verdict must
        // recompute to false — an uncached miss can never pick up a stale
        // true from the 1-slot memo or the frozen table.
        for (int i = 0; i < beyond.size(); i++) {
            assertTrue(f.cache.bindsThroughMapper(beyond.get(i)));
            assertFalse(f.cache.bindsThroughMapper(f.listOfString()));
        }
        assertEquals(64, f.cache.entryCount());
        // Past the cap the verdict is still correct (recomputed per call).
        assertTrue(f.cache.bindsThroughMapper(f.listOfMapped()));
        assertFalse(f.cache.bindsThroughMapper(f.listOfString()));
        assertEquals(64, f.cache.entryCount());
    }

    /**
     * Mirrors the #271 REST verdict-cache concurrency pin: 8 threads race a
     * mix of shared and distinct descriptors (both verdicts) for many
     * rounds; copy-on-write publication keeps every lookup consistent and
     * the table bounded.
     */
    private record Probe(SimpleJavaType<?> descriptor, boolean expected) {}

    @Test
    void concurrentPopulationStaysConsistent() throws Exception {
        ColumnsFixture f = new ColumnsFixture();
        int threads = 8;
        int probesPerThread = 16;
        // Shared across every thread: the steady-state single-column shape.
        SimpleJavaType<List<Mapped>> sharedMapped = f.listOfMapped();
        SimpleJavaType<List<String>> sharedDeclined = f.listOfString();
        Probe[][] probes = new Probe[threads][probesPerThread];
        for (int t = 0; t < threads; t++) {
            for (int i = 0; i < probesPerThread; i++) {
                // Even: shared instances; odd: fresh distinct identities.
                probes[t][i] = (i % 2 == 0)
                        ? ((i % 4 == 0) ? new Probe(sharedMapped, true) : new Probe(sharedDeclined, false))
                        : ((i % 3 == 0) ? new Probe(f.listOfString(), false) : new Probe(f.listOfMapped(), true));
            }
        }
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
            List<java.util.concurrent.Future<Boolean>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final Probe[] mine = probes[t];
                futures.add(pool.submit(() -> {
                    start.await();
                    boolean ok = true;
                    for (int round = 0; round < 50; round++) {
                        for (Probe probe : mine) {
                            ok &= f.cache.bindsThroughMapper(probe.descriptor()) == probe.expected();
                        }
                    }
                    return ok;
                }));
            }
            start.countDown();
            for (var future : futures) {
                assertTrue(future.get(30, java.util.concurrent.TimeUnit.SECONDS),
                        "all concurrent verdicts exact");
            }
            // Shared pair plus each thread's distinct descriptors, capped.
            assertTrue(f.cache.entryCount() <= 64, "table stays bounded: " + f.cache.entryCount());
            // Verdicts still exact after the race.
            assertTrue(f.cache.bindsThroughMapper(sharedMapped));
            assertFalse(f.cache.bindsThroughMapper(sharedDeclined));
        } finally {
            pool.shutdownNow();
        }
    }
}
