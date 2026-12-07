package io.hyperfoil.tools.jjq.quarkus.deployment;

import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqRequired;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Array;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Differential pin for generated array readers (issue #7 scope:
 * top-level {@code T[]} of eligible records): canonical arrays complete
 * through the array route element-by-element into a right-sized typed
 * array, every fallback shape produces the identical outcome to the
 * strict parse-plus-bind tree path, and element-level binding failures
 * (required fields) fall back so the tree reports indexed errors.
 */
class DirectReaderArrayTest {

    @JqMapped
    record FlatOrder(String name, int age, long score, boolean active, Integer optAge) {}

    @JqMapped
    record Required(@JqRequired String name, @JqRequired int age) {}

    private final JqMapper oracle = JqMapper.create();

    private static final Map<Class<?>, DirectReader<?>> ARRAY_READERS = new LinkedHashMap<>();

    @SuppressWarnings("unchecked")
    DirectReader<Object[]> arrayReader(Class<?> element) throws Throwable {
        DirectReader<?> cached = ARRAY_READERS.get(element);
        if (cached != null) return (DirectReader<Object[]>) cached;
        DirectReaderGenerationTest.loadReader(element);
        String arrayBinary = JjqProcessor.directArrayReaderClassNameFor(element.getName());
        Map<String, byte[]> classes = new LinkedHashMap<>();
        JjqProcessor.generateDirectArrayReader((name, data) -> classes.put(name, data),
                element, JjqProcessor.directReaderClassNameFor(element.getName()));
        assertEquals(List.of(arrayBinary.replace('.', '/') + ".class"), List.copyOf(classes.keySet()));
        Class<?> arrayClass = DirectReaderGenerationTest.MethodhandlesLookupHolder.lookup()
                .defineClass(classes.values().iterator().next());
        DirectReader<?> reader = (DirectReader<?>) arrayClass.getDeclaredConstructor().newInstance();
        assertEquals(element.arrayType(), reader.type());
        ARRAY_READERS.put(element, reader);
        return (DirectReader<Object[]>) reader;
    }

    record Outcome(Object value, boolean fellBack) {}

    Outcome drive(Class<?> element, String doc) throws Throwable {
        byte[] bytes = doc.getBytes(StandardCharsets.UTF_8);
        try {
            return new Outcome(arrayReader(element).read(bytes, oracle), false);
        } catch (io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException e) {
            try {
                return new Outcome(oracle.fromJqValue(JqValues.parseStrict(bytes),
                        element.arrayType()), true);
            } catch (RuntimeException ex) {
                return new Outcome(ex.getClass().getName() + ": " + ex.getMessage(), true);
            }
        }
    }

    @SuppressWarnings("unchecked")
    Object readDirect(Class<?> element, String doc) throws Throwable {
        Outcome outcome = drive(element, doc);
        assertTrue(!outcome.fellBack(), "array route fell back for " + doc);
        return outcome.value();
    }

    @Test
    void canonicalArraysDecodeIntoTypedArrays() throws Throwable {
        Object value = readDirect(FlatOrder.class,
                "[{\"name\":\"ann\",\"age\":3,\"score\":100,\"active\":true,\"optAge\":7},"
                        + "{\"name\":\"bob\",\"age\":41,\"score\":200,\"active\":false}]");
        assertEquals(FlatOrder[].class, value.getClass());
        assertEquals(2, Array.getLength(value));
        assertEquals(new FlatOrder("ann", 3, 100L, true, 7), Array.get(value, 0));
        assertEquals(new FlatOrder("bob", 41, 200L, false, null), Array.get(value, 1));
        // Reordered fields per element.
        Object one = readDirect(FlatOrder.class,
                "[{\"optAge\":7,\"active\":true,\"score\":100,\"age\":3,\"name\":\"ann\"}]");
        assertArrayEquals(new FlatOrder[]{new FlatOrder("ann", 3, 100L, true, 7)},
                (FlatOrder[]) one);
        // Empty array: the shared zero-length template comes back.
        Object empty = readDirect(FlatOrder.class, "[]");
        assertEquals(0, Array.getLength(empty));
        assertEquals(FlatOrder[].class, empty.getClass());
    }

    @Test
    void fallbackShapesMatchTheTreePath() throws Throwable {
        for (String doc : new String[] {
                "[{\"name\":\"ann\"},{\"unknown\":1,\"name\":\"b\"}]",  // unknown key
                "[{\"name\":42}]",                                     // coercion
                "[{\"name\":\"a\"},{\"name\":\"a\",\"name\":\"b\"}]",   // duplicate
                "[{\"name\":\"a\"},]",                                 // trailing comma
                "[{\"name\":\"a\"} {\"name\":\"b\"}]",                  // missing comma
                "[{\"name\":\"a\"",                                    // EOF truncated
                "[{\"name\":\"a\"}, null]",                            // null element
                "[\"not an object\"]",                                 // non-object element
                "{\"name\":\"a\"}",                                    // top-level object
                "3",                                                   // top-level scalar
                "[{\"name\":\"a\"}] trailing",                         // trailing content
        }) {
            Outcome outcome = drive(FlatOrder.class, doc);
            Outcome treeOnly;
            byte[] bytes = doc.getBytes(StandardCharsets.UTF_8);
            try {
                treeOnly = new Outcome(oracle.fromJqValue(JqValues.parseStrict(bytes),
                        FlatOrder[].class), false);
            } catch (RuntimeException ex) {
                treeOnly = new Outcome(ex.getClass().getName() + ": " + ex.getMessage(), true);
            }
            assertSameOutcome(treeOnly.value(), outcome.value(), doc);
        }
    }

    /** Deep comparison: arrays compare by identity under Object.equals. */
    private static void assertSameOutcome(Object expected, Object actual, String doc) {
        if (expected instanceof Object[] expectedArray && actual instanceof Object[] actualArray) {
            assertEquals(expectedArray.length, Array.getLength(actual), doc);
            for (int i = 0; i < expectedArray.length; i++) {
                assertEquals(expectedArray[i], Array.get(actual, i), doc + " element " + i);
            }
            return;
        }
        assertEquals(expected, actual, doc);
    }

    @Test
    void requiredFieldFailuresFallBackForIndexedErrors() throws Throwable {
        // Canonical completes.
        Outcome ok = drive(Required.class, "[{\"name\":\"a\",\"age\":1}]");
        assertTrue(!ok.fellBack());
        assertArrayEquals(new Required[]{new Required("a", 1)}, (Required[]) ok.value());
        // A missing required field falls back so the tree reports the
        // indexed path — never the reader's un-indexed message.
        Outcome missing = drive(Required.class, "[{\"name\":\"a\"}]");
        assertTrue(missing.fellBack());
        byte[] bytes = "[{\"name\":\"a\"}]".getBytes(StandardCharsets.UTF_8);
        try {
            oracle.fromJqValue(JqValues.parseStrict(bytes), Required[].class);
            throw new AssertionError("expected the indexed required error");
        } catch (io.hyperfoil.tools.jjq.mapper.JqMapperException e) {
            assertTrue(e.getMessage().contains("$[0].age"), e.getMessage());
        }
    }

    @Test
    void strictTypeEntryRoutesThroughTheArrayReader() throws Throwable {
        DirectReader<Object[]> reader = arrayReader(FlatOrder.class);
        JqMapper mapper = JqMapper.builder()
                .registerDirectArrayReader(FlatOrder.class, reader)
                .build();
        assertNotNull(mapper.directArrayReaderFor(FlatOrder.class));
        byte[] bytes = "[{\"name\":\"ann\",\"age\":3,\"score\":100,\"active\":true,\"optAge\":7}]"
                .getBytes(StandardCharsets.UTF_8);
        Object routed = mapper.fromJsonStrict(bytes, FlatOrder[].class);
        assertArrayEquals(new FlatOrder[]{new FlatOrder("ann", 3, 100L, true, 7)},
                (FlatOrder[]) routed);
        // Fallback through the same entry point reproduces the tree error
        // with its indexed path (a container where a string is expected).
        try {
            mapper.fromJsonStrict("[{\"name\":{}}]".getBytes(StandardCharsets.UTF_8),
                    FlatOrder[].class);
            throw new AssertionError("expected the mismatch failure");
        } catch (RuntimeException e) {
            assertTrue(e.getMessage().contains("$[0]"), e.getMessage());
        }
    }

    static int countedCalls;

    @JqMapped
    record Counted(int x) {
        Counted { countedCalls++; }
    }

    @Test
    void arrayFallbackDoesNotReconstructEarlierElements() throws Throwable {
        // Issue #261: Quarkus build-time _ArrayDirectReader preserves earlier
        // elements when a later element falls back (e.g. escaped field key).
        DirectReader<Object[]> reader = arrayReader(Counted.class);
        JqMapper mapper = JqMapper.builder()
                .registerDirectArrayReader(Counted.class, reader)
                .build();
        byte[] json = "[{\"x\":1},{\"\\u0078\":2}]".getBytes(StandardCharsets.UTF_8);

        countedCalls = 0;
        Counted[] result = mapper.fromJsonStrict(json, Counted[].class);
        assertEquals(2, countedCalls);
        assertEquals(2, result.length);
        assertEquals(1, result[0].x());
        assertEquals(2, result[1].x());
    }
}
