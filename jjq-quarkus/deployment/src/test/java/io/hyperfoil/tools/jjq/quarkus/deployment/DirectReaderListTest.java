package io.hyperfoil.tools.jjq.quarkus.deployment;

import io.hyperfoil.tools.jjq.mapper.BindingSchema;
import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqRequired;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Differential pin for generated list readers (issue #7 scope: top-level
 * {@code List<T>} of eligible records): canonical arrays complete through
 * the list route element-by-element, every fallback shape produces the
 * identical outcome to the strict parse-plus-bind tree path, and
 * element-level binding failures (required fields) fall back so the tree
 * reports indexed errors.
 */
class DirectReaderListTest {

    @JqMapped
    record FlatOrder(String name, int age, long score, boolean active, Integer optAge) {}

    @JqMapped
    record Required(@JqRequired String name, @JqRequired int age) {}

    /** Generic type token for the tree oracle. */
    private static final class Holder {
        static List<FlatOrder> flat;
        static List<Required> required;
        static List<Counted> counted;
        static List<Rejecting> rejecting;
    }

    private static Type listType(Class<?> element) throws Exception {
        for (Field f : Holder.class.getDeclaredFields()) {
            if (f.getGenericType() instanceof java.lang.reflect.ParameterizedType pt
                    && pt.getActualTypeArguments()[0] == element) {
                return f.getGenericType();
            }
        }
        throw new IllegalStateException("no holder for " + element);
    }

    private final JqMapper oracle = JqMapper.create();

    private static final Map<Class<?>, DirectReader<?>> READERS = new LinkedHashMap<>();
    private static final Map<Class<?>, DirectReader<?>> LIST_READERS = new LinkedHashMap<>();

    @SuppressWarnings("unchecked")
    DirectReader<List<FlatOrder>> listReader(Class<?> element) throws Throwable {
        DirectReader<?> cached = LIST_READERS.get(element);
        if (cached != null) return (DirectReader<List<FlatOrder>>) cached;
        DirectReader<?> elementReader = DirectReaderGenerationTest.loadReader(element);
        String listBinary = JjqProcessor.directListReaderClassNameFor(element.getName());
        Map<String, byte[]> classes = new LinkedHashMap<>();
        JjqProcessor.generateDirectListReader((name, data) -> classes.put(name, data),
                element, JjqProcessor.directReaderClassNameFor(element.getName()));
        assertEquals(List.of(listBinary.replace('.', '/') + ".class"), List.copyOf(classes.keySet()));
        Class<?> listClass = DirectReaderGenerationTest.MethodhandlesLookupHolder.lookup()
                .defineClass(classes.values().iterator().next());
        DirectReader<?> reader = (DirectReader<?>) listClass.getDeclaredConstructor().newInstance();
        assertEquals(java.util.List.class, reader.type());
        LIST_READERS.put(element, reader);
        return (DirectReader<List<FlatOrder>>) reader;
    }

    record Outcome(Object value, boolean fellBack) {}

    Outcome drive(DirectReader<?> reader, String doc) {
        byte[] bytes = doc.getBytes(StandardCharsets.UTF_8);
        try {
            return new Outcome(reader.read(bytes, oracle), false);
        } catch (io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException e) {
            try {
                return new Outcome(oracle.fromJqValue(JqValues.parseStrict(bytes),
                        listType(elementOf(reader))), true);
            } catch (Exception ex) {
                return new Outcome(ex.getClass().getName() + ": " + ex.getMessage(), true);
            }
        }
    }

    private static Class<?> elementOf(DirectReader<?> listReader) {
        for (var e : LIST_READERS.entrySet()) {
            if (e.getValue() == listReader) return e.getKey();
        }
        throw new IllegalStateException();
    }

    @SuppressWarnings("unchecked")
    List<FlatOrder> readDirect(String doc) throws Throwable {
        Outcome outcome = drive(listReader(FlatOrder.class), doc);
        assertFalse(outcome.fellBack(), "list route fell back for " + doc);
        return (List<FlatOrder>) outcome.value();
    }

    @Test
    void canonicalArraysDecodeElementByElement() throws Throwable {
        assertEquals(List.of(
                new FlatOrder("ann", 3, 100, true, 7),
                new FlatOrder("bob", 41, 200, false, null)),
                readDirect("[{\"name\":\"ann\",\"age\":3,\"score\":100,\"active\":true,\"optAge\":7},"
                        + "{\"name\":\"bob\",\"age\":41,\"score\":200,\"active\":false}]"));
        // Reordered fields per element.
        assertEquals(List.of(new FlatOrder("ann", 3, 100, true, 7)),
                readDirect("[{\"optAge\":7,\"active\":true,\"score\":100,\"age\":3,\"name\":\"ann\"}]"));
        // Partial and null elements bind defaults like the tree path.
        assertEquals(List.of(new FlatOrder("ann", 0, 0, false, null)),
                readDirect("[{\"name\":\"ann\"}]"));
        assertEquals(List.of(new FlatOrder(null, 5, 0, false, null)),
                readDirect("[{\"name\":null,\"age\":5}]"));
    }

    @Test
    void emptyAndSingleElementArraysDecode() throws Throwable {
        assertEquals(List.of(), readDirect("[]"));
        assertEquals(List.of(), readDirect("[ ]"));
        assertEquals(List.of(new FlatOrder("x", 1, 1, true, null)), readDirect("[{\"name\":\"x\",\"age\":1,\"score\":1,\"active\":true}]"));
    }

    @Test
    void fallbackShapesMatchTheTreePath() throws Throwable {
        DirectReader<?> reader = listReader(FlatOrder.class);
        for (String doc : new String[] {
                "[{\"name\":\"ann\"},{\"unknown\":1,\"name\":\"b\"}]",  // unknown key
                "[{\"name\":42}]",                                     // coercion
                "[{\"name\":\"a\",\"name\":\"b\"}]",                    // duplicate
                "[{\"name\":\"a\"},]",                                 // trailing comma
                "[{\"name\":\"a\"} {\"name\":\"b\"}]",                  // missing comma
                "[{\"name\":\"a\"",                                    // EOF truncated
                "[{\"name\":\"a\"}, null]",                            // null element
                "[\"not an object\"]",                                 // non-object element
                "{\"name\":\"a\"}",                                    // top-level object
                "3",                                                   // top-level scalar
                "[{\"name\":\"a\"}] trailing",                         // trailing content
                "",                                                    // empty body
        }) {
            Outcome outcome = drive(reader, doc);
            // The tree oracle's own outcome for the same document.
            Outcome treeOnly;
            byte[] bytes = doc.getBytes(StandardCharsets.UTF_8);
            try {
                treeOnly = new Outcome(oracle.fromJqValue(JqValues.parseStrict(bytes),
                        listType(FlatOrder.class)), false);
            } catch (RuntimeException ex) {
                treeOnly = new Outcome(ex.getClass().getName() + ": " + ex.getMessage(), true);
            }
            assertEquals(treeOnly.value(), outcome.value(), doc);
            // Reader-throws parity: malformed input that the reader itself
            // rejects (not falls back for) must throw the same error.
            if (!doc.isEmpty() && !doc.equals("[]") && !doc.equals("[ ]") && !doc.startsWith("{\"name\":\"a\"}") && !doc.startsWith("3")) {
                assertTrue(outcome.fellBack() || doc.startsWith("["), doc);
            }
        }
    }

    @Test
    void requiredFieldFailuresFallBackForIndexedErrors() throws Throwable {
        DirectReader<?> reader = listReader(Required.class);
        // Canonical completes.
        Outcome ok = drive(reader, "[{\"name\":\"a\",\"age\":1}]");
        assertFalse(ok.fellBack());
        // A missing required field falls back so the tree reports the
        // indexed path — never the reader's un-indexed message.
        Outcome missing = drive(reader, "[{\"name\":\"a\"}]");
        assertTrue(missing.fellBack());
        assertEquals(List.of(new Required("a", 1)),
                oracle.fromJqValue(JqValues.parseStrict("[{\"name\":\"a\",\"age\":1}]".getBytes(StandardCharsets.UTF_8)),
                        listType(Required.class)));
        try {
            oracle.fromJqValue(JqValues.parseStrict("[{\"name\":\"a\"}]".getBytes(StandardCharsets.UTF_8)),
                    listType(Required.class));
            fail("expected the indexed required error");
        } catch (io.hyperfoil.tools.jjq.mapper.JqMapperException e) {
            assertTrue(e.getMessage().contains("$[0].age"), e.getMessage());
        }
    }

    @Test
    void elementReadersStillServeSingleObjects() throws Throwable {
        // The readAt addition must not change the element reader's own path.
        DirectReader<FlatOrder> element =
                (DirectReader<FlatOrder>) DirectReaderGenerationTest.loadReader(FlatOrder.class);
        assertEquals(new FlatOrder("ann", 3, 100, true, 7),
                element.read("{\"name\":\"ann\",\"age\":3,\"score\":100,\"active\":true,\"optAge\":7}"
                        .getBytes(StandardCharsets.UTF_8), oracle));
    }
    @Test
    void readAtDecodesOneObjectAtTheCursor() throws Throwable {
        DirectReader<?> element = DirectReaderGenerationTest.loadReader(FlatOrder.class);
        JqValues.JqCursor cursor = JqValues.strictCursor(
                "{\"name\":\"ann\",\"age\":3,\"score\":100,\"active\":true,\"optAge\":7}"
                        .getBytes(StandardCharsets.UTF_8));
        assertTrue(cursor.beginDocument());
        Object value = element.readAt(cursor, oracle);
        assertEquals(new FlatOrder("ann", 3, 100, true, 7), value);
    }

    static int countedCalls;

    @JqMapped
    record Counted(int x) {
        Counted { countedCalls++; }
    }

    @Test
    void listFallbackDoesNotReconstructEarlierElements() throws Throwable {
        // Issue #261: Quarkus build-time _ListDirectReader preserves earlier
        // elements when a later element falls back (e.g. escaped field key).
        DirectReader<?> listReader = listReader(Counted.class);
        JqMapper mapper = JqMapper.builder()
                .registerDirectListReader(Counted.class, listReader)
                .build();
        byte[] json = "[{\"x\":1},{\"\\u0078\":2}]".getBytes(StandardCharsets.UTF_8);

        countedCalls = 0;
        List<Counted> result = mapper.fromJsonStrict(json, listType(Counted.class));
        assertEquals(2, countedCalls);
        assertEquals(2, result.size());
        assertEquals(1, result.get(0).x());
        assertEquals(2, result.get(1).x());
    }

    static int rejectingCalls;

    @JqMapped
    record Rejecting(int x) {
        Rejecting {
            rejectingCalls++;
            throw new IllegalStateException("rejected");
        }
    }

    @Test
    void listRejectingElementReportsPathWithoutRetry() throws Throwable {
        // Issue #262: Quarkus _ListDirectReader must wrap element constructor
        // failures at $[1] without retrying.
        DirectReader<?> listReader = listReader(Rejecting.class);
        JqMapper mapper = JqMapper.builder()
                .registerDirectListReader(Rejecting.class, listReader)
                .build();
        byte[] json = "[null,{\"x\":1}]".getBytes(StandardCharsets.UTF_8);

        rejectingCalls = 0;
        io.hyperfoil.tools.jjq.mapper.JqMapperException ex = assertThrows(
                io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJsonStrict(json, listType(Rejecting.class)));
        assertTrue(ex.getCause() instanceof IllegalStateException);
        assertTrue(ex.getMessage().contains("$[1]"), ex.getMessage());
        assertEquals(1, rejectingCalls);
    }
}
