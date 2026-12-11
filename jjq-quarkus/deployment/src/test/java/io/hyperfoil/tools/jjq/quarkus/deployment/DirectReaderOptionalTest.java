package io.hyperfoil.tools.jjq.quarkus.deployment;

import io.hyperfoil.tools.jjq.mapper.BindingSchema;
import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqRequired;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Differential pin for Optional-typed fields in direct readers (issue #7
 * remaining scope): absent and explicit-null both bind Optional.empty()
 * (the tree path's null mapping), a present value decodes the inner and
 * wraps it, and every fallback shape produces the identical outcome to
 * the strict parse-and-bind tree path. Inner types follow the same rules
 * as fields: direct scalars, plain enums, nested records and supported
 * collections.
 */
class DirectReaderOptionalTest {

    enum Color { RED, GREEN, BLUE }

    @JqMapped
    record Inner(String a, int b) {}

    @JqMapped
    record WithOptional(String name, Optional<String> nick, Optional<Integer> age,
                        Optional<Long> score, Optional<Boolean> active, Optional<Double> ratio) {}

    @JqMapped
    record OptionalComposite(Optional<Inner> inner, Optional<Color> color) {}

    @JqMapped
    record OptionalCollections(Optional<List<Inner>> items, Optional<Set<String>> tags,
                               Optional<Inner[]> ordered) {}

    @JqMapped
    record WithRequiredOptional(@JqRequired Optional<String> nick, String name) {}

    /** Optional POJO field with an initializer: absent keeps the initializer. */
    @JqMapped
    static class OptionalPojo {
        private Optional<String> nick = Optional.of("initial");
        private String name;

        public OptionalPojo() {}

        public Optional<String> getNick() { return nick; }
        public void setNick(Optional<String> nick) { this.nick = nick; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
    }

    /** Raw Optional carries no inner type: the tree path keeps it. */
    @JqMapped
    record RawOptional(java.util.Optional raw) {}

    /** Non-readable inner keeps the tree path (Optional<BigDecimal> is eligible, #227). */
    @JqMapped
    record OptionalUri(java.util.Optional<java.net.URI> link) {}

    private final JqMapper oracle = JqMapper.create();

    record Outcome(Object value, boolean fellBack) {}

    Outcome drive(DirectReader<?> reader, String doc) {
        byte[] bytes = doc.getBytes(StandardCharsets.UTF_8);
        try {
            return new Outcome(reader.read(bytes, oracle), false);
        } catch (io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException e) {
            try {
                return new Outcome(oracle.fromJqValue(JqValues.parseStrict(bytes),
                        reader.type()), true);
            } catch (RuntimeException ex) {
                return new Outcome(ex.getClass().getName() + ": " + ex.getMessage(), true);
            }
        }
    }

    Object readDirect(DirectReader<?> reader, String doc) {
        Outcome outcome = drive(reader, doc);
        assertFalse(outcome.fellBack(), "specialized route fell back for " + doc);
        return outcome.value();
    }

    @Test
    void optionalScalarFieldsDecode() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(WithOptional.class, oracle);
        assertEquals(new WithOptional("ann", Optional.of("buster"), Optional.of(3),
                        Optional.of(100L), Optional.of(true), Optional.of(1.5)),
                readDirect(reader, "{\"name\":\"ann\",\"nick\":\"buster\",\"age\":3,"
                        + "\"score\":100,\"active\":true,\"ratio\":1.5}"));
        // Absent fields bind Optional.empty().
        assertEquals(new WithOptional("ann", Optional.empty(), Optional.empty(),
                        Optional.empty(), Optional.empty(), Optional.empty()),
                readDirect(reader, "{\"name\":\"ann\"}"));
        // Explicit null binds Optional.empty() too (the tree's null mapping).
        assertEquals(new WithOptional("ann", Optional.empty(), Optional.empty(),
                        Optional.empty(), Optional.empty(), Optional.empty()),
                readDirect(reader, "{\"name\":\"ann\",\"nick\":null,\"age\":null}"));
        // Reordered document.
        assertEquals(new WithOptional("ann", Optional.of("b"), Optional.empty(),
                        Optional.empty(), Optional.empty(), Optional.empty()),
                readDirect(reader, "{\"nick\":\"b\",\"name\":\"ann\"}"));
    }

    @Test
    void optionalRecordAndEnumInnersDecode() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(
                OptionalComposite.class, oracle);
        assertEquals(new OptionalComposite(Optional.of(new Inner("x", 1)), Optional.of(Color.RED)),
                readDirect(reader, "{\"inner\":{\"a\":\"x\",\"b\":1},\"color\":\"RED\"}"));
        assertEquals(new OptionalComposite(Optional.empty(), Optional.empty()),
                readDirect(reader, "{}"));
        assertEquals(new OptionalComposite(Optional.empty(), Optional.empty()),
                readDirect(reader, "{\"inner\":null,\"color\":null}"));
        // Non-string enum values are shape mismatches (issue #292): the
        // reader falls back and the tree reports the failure.
        Outcome number = drive(reader, "{\"color\":5}");
        assertTrue(number.fellBack());
        assertThrows(RuntimeException.class, () -> oracle.fromJqValue(
                JqValues.parseStrict("{\"color\":5}".getBytes(StandardCharsets.UTF_8)),
                OptionalComposite.class));
        // Unknown constant falls back for the tree's error.
        Outcome unknown = drive(reader, "{\"color\":\"PURPLE\"}");
        assertTrue(unknown.fellBack());
        assertThrows(RuntimeException.class, () -> oracle.fromJqValue(
                JqValues.parseStrict("{\"color\":\"PURPLE\"}".getBytes(StandardCharsets.UTF_8)),
                OptionalComposite.class));
    }

    @Test
    void optionalCollectionInnersDecode() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(
                OptionalCollections.class, oracle);
        OptionalCollections bound = (OptionalCollections) readDirect(reader,
                "{\"items\":[{\"a\":\"x\",\"b\":1},null],\"tags\":[\"a\",\"b\"],"
                        + "\"ordered\":[{\"a\":\"y\",\"b\":2}]}");
        assertEquals(Optional.of(java.util.Arrays.asList(new Inner("x", 1), null)),
                bound.items());
        assertEquals(Optional.of(Set.of("a", "b")), bound.tags());
        assertArrayEquals(new Inner[]{new Inner("y", 2)}, bound.ordered().orElseThrow());
        // Empty collections bind present-and-empty.
        OptionalCollections empty = (OptionalCollections) readDirect(reader,
                "{\"items\":[],\"tags\":[],\"ordered\":[]}");
        assertEquals(Optional.of(List.of()), empty.items());
        assertEquals(Optional.of(Set.of()), empty.tags());
        assertEquals(0, empty.ordered().orElseThrow().length);
        // Absent and null bind empty.
        assertEquals(new OptionalCollections(Optional.empty(), Optional.empty(), Optional.empty()),
                readDirect(reader, "{}"));
        assertEquals(new OptionalCollections(Optional.empty(), Optional.empty(), Optional.empty()),
                readDirect(reader, "{\"items\":null}"));
        // Element failure falls back so the tree reports the indexed path.
        String doc = "{\"items\":[{\"a\":\"x\",\"b\":1},\"str\"]}";
        Outcome outcome = drive(reader, doc);
        assertTrue(outcome.fellBack(), doc);
        RuntimeException e = assertThrows(RuntimeException.class, () -> oracle.fromJqValue(
                JqValues.parseStrict(doc.getBytes(StandardCharsets.UTF_8)),
                OptionalCollections.class));
        assertTrue(e.getMessage().contains("$.items[1]"), e.getMessage());
    }

    @Test
    void optionalScalarCoercionFallsBackForTreeParity() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(WithOptional.class, oracle);
        // The tree coerces numbers into strings; the reader falls back and
        // the tree produces Optional.of("5").
        Outcome coerced = drive(reader, "{\"name\":\"ann\",\"nick\":5}");
        assertTrue(coerced.fellBack());
        assertEquals(new WithOptional("ann", Optional.of("5"), Optional.empty(),
                        Optional.empty(), Optional.empty(), Optional.empty()),
                coerced.value());
        // Boolean-to-number mismatches fall back for the tree error.
        Outcome mismatch = drive(reader, "{\"name\":\"ann\",\"age\":true}");
        assertTrue(mismatch.fellBack());
    }

    @Test
    void requiredOptionalFieldReportsLikeTheTree() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(
                WithRequiredOptional.class, oracle);
        io.hyperfoil.tools.jjq.mapper.JqMapperException e = assertThrows(
                io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> reader.read("{\"name\":\"a\"}".getBytes(StandardCharsets.UTF_8), oracle));
        assertEquals("Missing required field \"nick\" for WithRequiredOptional at '$.nick'",
                e.getMessage());
        // Explicit null satisfies the requirement (present) and binds empty.
        assertEquals(new WithRequiredOptional(Optional.empty(), "a"),
                readDirect(reader, "{\"nick\":null,\"name\":\"a\"}"));
        assertEquals(new WithRequiredOptional(Optional.of("x"), "a"),
                readDirect(reader, "{\"nick\":\"x\",\"name\":\"a\"}"));
    }

    @Test
    void optionalPojoFieldsKeepInitializers() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(OptionalPojo.class, oracle);
        OptionalPojo absent = (OptionalPojo) readDirect(reader, "{\"name\":\"ann\"}");
        assertEquals(Optional.of("initial"), absent.getNick());
        assertEquals("ann", absent.getName());
        OptionalPojo nulled = (OptionalPojo) readDirect(reader,
                "{\"nick\":null,\"name\":\"bob\"}");
        assertEquals(Optional.empty(), nulled.getNick());
        OptionalPojo set = (OptionalPojo) readDirect(reader,
                "{\"nick\":\"x\",\"name\":\"bob\"}");
        assertEquals(Optional.of("x"), set.getNick());
    }

    @Test
    void unreadableOptionalsStayIneligible() {
        BindingSchema raw = oracle.bindingSchemaFor(RawOptional.class);
        assertFalse(raw.eligibleForDirectReader());
        assertTrue(raw.ineligibilityReasons().toString().contains("no single class type argument"),
                raw.ineligibilityReasons().toString());
        BindingSchema uri = oracle.bindingSchemaFor(OptionalUri.class);
        assertFalse(uri.eligibleForDirectReader());
        assertTrue(uri.ineligibilityReasons().toString().contains("not direct-readable"),
                uri.ineligibilityReasons().toString());
    }
}
