package io.hyperfoil.tools.jjq.quarkus.deployment;

import io.hyperfoil.tools.jjq.mapper.BindingSchema;
import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqRequired;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Array;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Differential pin for collection fields in direct readers (issue #7
 * scope): List/Set/array-typed fields with scalar, plain-enum or
 * nested-record elements decode element-by-element at the cursor, the
 * constructed implementation mirrors the tree path's collection factory
 * exactly, and every fallback shape produces the identical outcome to
 * the strict parse-plus-bind tree path — including indexed error paths
 * ($.items[2]...) via whole-document fallback.
 */
class DirectReaderCollectionFieldTest {

    enum Color { RED, GREEN, BLUE }

    @JqMapped
    record Inner(String a, int b) {}

    @JqMapped
    record RequiredInner(@JqRequired String a, @JqRequired int b) {}

    @JqMapped
    record WithLists(String name, List<Inner> items, List<String> tags, List<Integer> counts) {}

    @JqMapped
    record ScalarLists(List<Long> longs, List<Boolean> bools, List<Double> doubles,
                       List<Float> floats) {}

    @JqMapped
    record EnumList(List<Color> colors) {}

    @JqMapped
    record WithSets(String name, Set<Inner> items, Set<String> tags,
                    java.util.LinkedHashSet<Inner> linked, java.util.HashSet<String> hashed) {}

    @JqMapped
    record WithArrays(String name, Inner[] items, String[] tags, Integer[] counts) {}

    @JqMapped
    record WithRequiredList(@JqRequired List<Inner> items, String name) {}

    /** Self-referential through a collection element: cycles disqualify. */
    @JqMapped
    record ListNode(String name, List<ListNode> children) {}

    /** Flat POJO with a collection field: the setter write path. */
    @JqMapped
    static class PojoWithList {
        private List<Inner> items;
        private String name;

        public List<Inner> getItems() { return items; }
        public void setItems(List<Inner> items) { this.items = items; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
    }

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
    void listFieldsDecodeElementByElement() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(WithLists.class, oracle);
        assertEquals(new WithLists("ann",
                List.of(new Inner("x", 1), new Inner("y", 2)),
                List.of("a", "b"),
                List.of(1, 2, 3)),
                readDirect(reader, "{\"name\":\"ann\","
                        + "\"items\":[{\"a\":\"x\",\"b\":1},{\"a\":\"y\",\"b\":2}],"
                        + "\"tags\":[\"a\",\"b\"],\"counts\":[1,2,3]}"));
        // Reordered document fields.
        assertEquals(new WithLists("ann",
                List.of(new Inner("x", 1)),
                List.of("a"),
                List.of(7)),
                readDirect(reader, "{\"counts\":[7],\"tags\":[\"a\"],"
                        + "\"items\":[{\"b\":1,\"a\":\"x\"}],\"name\":\"ann\"}"));
        // Absent fields bind null; explicit null binds null.
        assertEquals(new WithLists("ann", null, null, null),
                readDirect(reader, "{\"name\":\"ann\"}"));
        assertEquals(new WithLists("ann", null, null, null),
                readDirect(reader, "{\"name\":\"ann\",\"items\":null,\"tags\":null,\"counts\":null}"));
        // Empty lists bind empty collections.
        WithLists empty = (WithLists) readDirect(reader,
                "{\"name\":\"ann\",\"items\":[],\"tags\":[],\"counts\":[]}");
        assertEquals(List.of(), empty.items());
        assertEquals(List.of(), empty.tags());
        assertEquals(List.of(), empty.counts());
        // Null elements bind null exactly like the tree path.
        assertEquals(new WithLists("ann",
                java.util.Arrays.asList(new Inner("x", 1), null),
                java.util.Arrays.asList("a", null),
                java.util.Arrays.asList(1, null)),
                readDirect(reader, "{\"name\":\"ann\","
                        + "\"items\":[{\"a\":\"x\",\"b\":1},null],"
                        + "\"tags\":[\"a\",null],\"counts\":[1,null]}"));
    }

    @Test
    void allScalarElementKindsDecode() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(ScalarLists.class, oracle);
        assertEquals(new ScalarLists(
                List.of(1L, -2L, 9_223_372_036_854_775_800L),
                List.of(true, false),
                List.of(1.5, -0.25, 98.5),
                List.of(0.25f, 0.75f)),
                readDirect(reader, "{\"longs\":[1,-2,9223372036854775800],"
                        + "\"bools\":[true,false],\"doubles\":[1.5,-0.25,98.5],"
                        + "\"floats\":[0.25,0.75]}"));
        // Canonical-exponent doubles decode bit-for-bit like the parser.
        assertEquals(new ScalarLists(null, null, List.of(1e3, 2.5e-2), null),
                readDirect(reader, "{\"doubles\":[1e3,2.5e-2]}"));
    }

    @Test
    void enumElementsDecode() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(EnumList.class, oracle);
        assertEquals(new EnumList(List.of(Color.RED, Color.BLUE)),
                readDirect(reader, "{\"colors\":[\"RED\",\"BLUE\"]}"));
        assertEquals(new EnumList(java.util.Arrays.asList(Color.RED, null, Color.GREEN)),
                readDirect(reader, "{\"colors\":[\"RED\",null,\"GREEN\"]}"));
        // Unknown constant falls back so the tree reports its error.
        String doc = "{\"colors\":[\"RED\",\"PURPLE\"]}";
        Outcome outcome = drive(reader, doc);
        assertTrue(outcome.fellBack(), doc);
        assertThrows(RuntimeException.class, () -> oracle.fromJqValue(
                JqValues.parseStrict(doc.getBytes(StandardCharsets.UTF_8)), EnumList.class));
    }

    @Test
    void setFieldsDecodeAndDedup() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(WithSets.class, oracle);
        WithSets bound = (WithSets) readDirect(reader, "{\"name\":\"ann\","
                + "\"items\":[{\"a\":\"x\",\"b\":1},{\"a\":\"x\",\"b\":1}],"
                + "\"tags\":[\"a\",\"a\",\"b\"],"
                + "\"linked\":[{\"a\":\"y\",\"b\":2}],"
                + "\"hashed\":[\"z\",\"z\"]}");
        // Set equality is order-insensitive; dedup mirrors the tree path.
        assertEquals(Set.of(new Inner("x", 1)), bound.items());
        assertEquals(Set.of("a", "b"), bound.tags());
        assertEquals(Set.of(new Inner("y", 2)), bound.linked());
        assertEquals(Set.of("z"), bound.hashed());
        // The declared implementations are constructed exactly.
        assertEquals(java.util.LinkedHashSet.class, bound.items().getClass());
        assertEquals(java.util.LinkedHashSet.class, bound.linked().getClass());
        assertEquals(java.util.HashSet.class, bound.hashed().getClass());
        // The tree oracle produces the same content and implementations.
        // (Hoisted: an inline `"..."+ "...".getBytes()` would concatenate
        // the byte[]'s toString onto the string — the call binds to the
        // last literal only.)
        String treeDoc = "{\"name\":\"ann\",\"items\":[{\"a\":\"x\",\"b\":1},{\"a\":\"x\",\"b\":1}],"
                + "\"tags\":[\"a\",\"a\",\"b\"],\"linked\":[{\"a\":\"y\",\"b\":2}],"
                + "\"hashed\":[\"z\",\"z\"]}";
        WithSets tree = oracle.fromJqValue(JqValues.parseStrict(
                treeDoc.getBytes(StandardCharsets.UTF_8)), WithSets.class);
        assertEquals(tree, bound);
        assertEquals(tree.items().getClass(), bound.items().getClass());
    }

    @Test
    void arrayFieldsDecodeIntoTypedArrays() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(WithArrays.class, oracle);
        WithArrays bound = (WithArrays) readDirect(reader, "{\"name\":\"ann\","
                + "\"items\":[{\"a\":\"x\",\"b\":1},null],"
                + "\"tags\":[\"a\",null,\"b\"],"
                + "\"counts\":[1,null,3]}");
        assertEquals(Inner[].class, bound.items().getClass());
        assertArrayEquals(new Inner[]{new Inner("x", 1), null}, bound.items());
        assertArrayEquals(new String[]{"a", null, "b"}, bound.tags());
        assertArrayEquals(new Integer[]{1, null, 3}, bound.counts());
        // Empty arrays: zero length, correct type.
        WithArrays empty = (WithArrays) readDirect(reader,
                "{\"name\":\"ann\",\"items\":[],\"tags\":[],\"counts\":[]}");
        assertEquals(0, empty.items().length);
        assertEquals(0, empty.tags().length);
        assertEquals(0, empty.counts().length);
    }

    @Test
    void emptyCollectionFieldsKeepEnclosingLoopsAlive() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(WithLists.class, oracle);
        // The cursor restores the enclosing OBJECT loop's separator
        // expectation when a nested array closes: empty collections
        // mid-document must complete directly (no inner element read
        // exists to set the flag).
        assertEquals(new WithLists("ann", List.of(), List.of(), List.of()),
                readDirect(reader, "{\"name\":\"ann\",\"items\":[],\"tags\":[],\"counts\":[]}"));
        assertEquals(new WithLists("ann", List.of(), null, List.of(1)),
                readDirect(reader, "{\"name\":\"ann\",\"items\":[],\"counts\":[1]}"));
        // And the enclosing ARRAY loop's expectation survives a nested
        // empty list inside an element (nextElement's closing-bracket
        // restore): both element orders must complete.
        byte[] bytes = ("[{\"name\":\"x\",\"items\":[]},"
                + "{\"name\":\"y\",\"items\":[{\"a\":\"a\",\"b\":1}]}]")
                .getBytes(StandardCharsets.UTF_8);
        JqValues.JqCursor cursor = JqValues.strictCursor(bytes);
        assertTrue(cursor.beginDocument());
        assertTrue(cursor.beginArray());
        assertTrue(cursor.nextElement());
        Object first = DirectReader.readElementAt(reader, cursor, oracle);
        assertTrue(cursor.nextElement());
        Object second = DirectReader.readElementAt(reader, cursor, oracle);
        assertFalse(cursor.nextElement());
        assertEquals(List.of(
                new WithLists("x", List.of(), null, null),
                new WithLists("y", List.of(new Inner("a", 1)), null, null)),
                List.of(first, second));
    }

    @Test
    void nonEmptyThenEmptyNestedListsInElements() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(WithLists.class, oracle);
        // Reverse order: a non-empty list (separator flag left set by the
        // last element read) followed by an empty one (flag restored by
        // the closing bracket) — both must keep the outer loop alive.
        byte[] bytes = ("[{\"name\":\"y\",\"items\":[{\"a\":\"a\",\"b\":1}]},"
                + "{\"name\":\"x\",\"items\":[]}]").getBytes(StandardCharsets.UTF_8);
        JqValues.JqCursor cursor = JqValues.strictCursor(bytes);
        assertTrue(cursor.beginDocument());
        assertTrue(cursor.beginArray());
        assertTrue(cursor.nextElement());
        Object first = DirectReader.readElementAt(reader, cursor, oracle);
        assertTrue(cursor.nextElement());
        Object second = DirectReader.readElementAt(reader, cursor, oracle);
        assertFalse(cursor.nextElement());
        assertEquals(List.of(
                new WithLists("y", List.of(new Inner("a", 1)), null, null),
                new WithLists("x", List.of(), null, null)),
                List.of(first, second));
    }

    @Test
    void fallbackShapesMatchTheTreePath() throws Throwable {
        DirectReader<?> lists = DirectReaderNestedTest.loadNestedReader(WithLists.class, oracle);
        DirectReader<?> required = DirectReaderNestedTest.loadNestedReader(RequiredHolder.class, oracle);
        for (String doc : new String[] {
                "{\"name\":\"ann\",\"items\":5}",                 // non-array value
                "{\"name\":\"ann\",\"items\":{}}",                // object where array expected
                "{\"name\":\"ann\",\"items\":[{\"a\":\"x\",\"b\":1},{}]}",  // element mismatch
                "{\"name\":\"ann\",\"items\":[\"a\",5]}",         // scalar element coercion
                "{\"name\":\"ann\",\"items\":[{\"a\":\"x\",\"b\":1},",     // truncated array
                "{\"name\":\"ann\",\"items\":[\"a\",]}",          // trailing comma
                "{\"name\":\"ann\",\"items\":[\"a\"] [\"b\"]}",   // missing comma
                "{\"name\":\"ann\",\"items\":[{\"a\":\"x\",\"b\":1,\"zz\":1}]}",  // unknown key
                "{\"name\":\"ann\",\"items\":[\"a\"]} trailing",  // trailing content
        }) {
            Outcome outcome = drive(lists, doc);
            Object treeOutcome;
            byte[] bytes = doc.getBytes(StandardCharsets.UTF_8);
            try {
                treeOutcome = oracle.fromJqValue(JqValues.parseStrict(bytes), WithLists.class);
            } catch (RuntimeException ex) {
                treeOutcome = ex.getClass().getName() + ": " + ex.getMessage();
            }
            assertEquals(treeOutcome, outcome.value(), doc);
        }
        // Required-field failure inside a list element: whole-document
        // fallback so the tree reports the indexed path.
        String doc = "{\"holder\":[{\"a\":\"x\"}]}";
        Outcome outcome = drive(required, doc);
        assertTrue(outcome.fellBack(), doc);
        io.hyperfoil.tools.jjq.mapper.JqMapperException e = assertThrows(
                io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> oracle.fromJqValue(JqValues.parseStrict(
                        doc.getBytes(StandardCharsets.UTF_8)), RequiredHolder.class));
        assertTrue(e.getMessage().contains("$.holder[0].b"), e.getMessage());
        // Canonical required-holder completes.
        assertEquals(new RequiredHolder(List.of(new RequiredInner("x", 1))),
                readDirect(required, "{\"holder\":[{\"a\":\"x\",\"b\":1}]}"));
    }

    @JqMapped
    record RequiredHolder(List<RequiredInner> holder) {}

    @Test
    void requiredListFieldReportsLikeTheTree() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(WithRequiredList.class, oracle);
        // A required collection field missing: the reader reports directly
        // (top-level required semantics).
        io.hyperfoil.tools.jjq.mapper.JqMapperException e = assertThrows(
                io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> reader.read("{\"name\":\"a\"}".getBytes(StandardCharsets.UTF_8), oracle));
        assertEquals("Missing required field \"items\" for WithRequiredList at '$.items'",
                e.getMessage());
        // Present (even empty) satisfies the requirement.
        assertEquals(new WithRequiredList(List.of(), "a"),
                readDirect(reader, "{\"items\":[],\"name\":\"a\"}"));
    }

    @Test
    void pojoCollectionFieldsDecode() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(PojoWithList.class, oracle);
        PojoWithList bound = (PojoWithList) readDirect(reader,
                "{\"name\":\"ann\",\"items\":[{\"a\":\"x\",\"b\":1},{\"a\":\"y\",\"b\":2}]}");
        assertEquals("ann", bound.getName());
        assertEquals(List.of(new Inner("x", 1), new Inner("y", 2)), bound.getItems());
        PojoWithList absent = (PojoWithList) readDirect(reader, "{\"name\":\"bob\"}");
        assertEquals("bob", absent.getName());
        assertEquals(null, absent.getItems());
    }

    @Test
    void unsupportedCollectionsStayIneligible() {
        // Cycle through a collection element disqualifies.
        BindingSchema node = oracle.bindingSchemaFor(ListNode.class);
        assertFalse(node.eligibleForDirectReader());
        assertTrue(node.ineligibilityReasons().toString().contains("recurses"),
                node.ineligibilityReasons().toString());
    }

    static int rejectingCalls;

    @JqMapped
    record Rejecting(int x) {
        Rejecting {
            rejectingCalls++;
            throw new IllegalStateException("rejected");
        }
    }

    @JqMapped
    record RejectingListWrapper(List<Rejecting> items) {}

    @JqMapped
    record RejectingHolder(Rejecting r) {}

    @JqMapped
    record RejectingMapHolder(java.util.Map<String, Rejecting> m) {}

    @Test
    @SuppressWarnings("unchecked")
    void nestedRejectingConstructorsPropagatePathWithoutRetry() throws Throwable {
        // Issue #262: Quarkus Gizmo2 direct readers propagate nested user failures
        // with full paths and syntax-before-binding precedence (calls == 1).
        DirectReader<RejectingListWrapper> listWrapperReader =
                (DirectReader<RejectingListWrapper>) DirectReaderNestedTest.loadNestedReader(
                        RejectingListWrapper.class, oracle);
        DirectReader<RejectingHolder> holderReader =
                (DirectReader<RejectingHolder>) DirectReaderNestedTest.loadNestedReader(
                        RejectingHolder.class, oracle);
        DirectReader<RejectingMapHolder> mapHolderReader =
                (DirectReader<RejectingMapHolder>) DirectReaderNestedTest.loadNestedReader(
                        RejectingMapHolder.class, oracle);
        JqMapper mapper = JqMapper.builder()
                .registerDirectReader(listWrapperReader)
                .registerDirectReader(holderReader)
                .registerDirectReader(mapHolderReader)
                .build();

        rejectingCalls = 0;
        io.hyperfoil.tools.jjq.mapper.JqMapperException listEx = assertThrows(
                io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJsonStrict(
                        "{\"items\":[null,{\"x\":1}]}".getBytes(StandardCharsets.UTF_8),
                        RejectingListWrapper.class));
        assertTrue(listEx.getCause() instanceof IllegalStateException);
        assertTrue(listEx.getMessage().contains("$.items[1]"), listEx.getMessage());
        assertEquals(1, rejectingCalls);

        // Malformed trailing JSON preserves syntax-before-binding without retrying
        rejectingCalls = 0;
        assertThrows(IllegalArgumentException.class,
                () -> mapper.fromJsonStrict(
                        "{\"items\":[null,{\"x\":1},]}".getBytes(StandardCharsets.UTF_8),
                        RejectingListWrapper.class));
        assertEquals(1, rejectingCalls);

        rejectingCalls = 0;
        io.hyperfoil.tools.jjq.mapper.JqMapperException holderEx = assertThrows(
                io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJsonStrict(
                        "{\"r\":{\"x\":1}}".getBytes(StandardCharsets.UTF_8),
                        RejectingHolder.class));
        assertTrue(holderEx.getCause() instanceof IllegalStateException);
        assertTrue(holderEx.getMessage().contains("$.r"), holderEx.getMessage());
        assertEquals(1, rejectingCalls);

        rejectingCalls = 0;
        io.hyperfoil.tools.jjq.mapper.JqMapperException mapEx = assertThrows(
                io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJsonStrict(
                        "{\"m\":{\"k\":{\"x\":1}}}".getBytes(StandardCharsets.UTF_8),
                        RejectingMapHolder.class));
        assertTrue(mapEx.getCause() instanceof IllegalStateException);
        assertTrue(mapEx.getMessage().contains("$.m.k"), mapEx.getMessage());
        assertEquals(1, rejectingCalls);
    }
}
