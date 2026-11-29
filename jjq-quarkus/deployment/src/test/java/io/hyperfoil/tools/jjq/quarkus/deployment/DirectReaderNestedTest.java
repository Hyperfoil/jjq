package io.hyperfoil.tools.jjq.quarkus.deployment;

import io.hyperfoil.tools.jjq.mapper.BindingSchema;
import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqRequired;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Differential pin for nested eligible types in direct readers (issue #7
 * scope): RECORD fields whose own schema is eligible delegate to a
 * colocated nested reader through the same bridge list/array readers
 * use, so nested failures become whole-document fallbacks and the tree
 * path reports full nested paths. Cycles and non-eligible nested types
 * disqualify at the schema level; the transitive helper readers are
 * generated before the parent's.
 */
class DirectReaderNestedTest {

    @JqMapped
    record Inner(String a, int b) {}

    @JqMapped
    record RequiredInner(@JqRequired String a, @JqRequired int b) {}

    @JqMapped
    record Mid(String m, Inner in) {}

    @JqMapped
    record Outer(String name, Inner inner, Mid mid, boolean active) {}

    @JqMapped
    record OuterRequired(@JqRequired Inner inner, String name) {}

    /** Self-referential record: a nested reader could not be constructed. */
    @JqMapped
    record Node(String name, Node next) {}

    /** Collection fields keep the tree path when not direct-readable. */
    @JqMapped
    record WithList(java.util.Queue<Inner> xs) {}

    /** Primitive-component arrays cannot cross the Object[] boundary. */
    @JqMapped
    record PrimitiveArray(int[] numbers) {}

    /** Flat POJO nested inside a record: the helper takes the POJO path. */
    @JqMapped
    static class NestedPojo {
        private String name;
        private int age;

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public int getAge() { return age; }
        public void setAge(int age) { this.age = age; }
    }

    @JqMapped
    record WithPojoField(String tag, NestedPojo pojo) {}

    private final JqMapper oracle = JqMapper.create();

    private static final Map<Class<?>, DirectReader<?>> READERS = new LinkedHashMap<>();
    /** Generated reader classes already defined in this test's loader. */
    private static final java.util.Set<String> DEFINED_INTERNALS = new LinkedHashSet<>();

    /**
     * Loads a reader for a type WITH nested fields, generating and
     * defining the transitive helper readers first — the same closure
     * walk the processor performs (helper classes must exist before the
     * parent reader can instantiate them). Helpers are full readers and
     * are cached like any other, so fixtures sharing a helper define it
     * once per loader.
     */
    static DirectReader<?> loadNestedReader(Class<?> type, JqMapper mapper) throws Throwable {
        DirectReader<?> cached = READERS.get(type);
        if (cached != null) return cached;
        BindingSchema schema = mapper.bindingSchemaFor(type);
        assertTrue(schema.eligibleForDirectReader(), schema.ineligibilityReasons().toString());
        for (Class<?> helper : JjqProcessor.nestedHelperTypes(type, schema, mapper)) {
            READERS.put(helper, defineReader(helper, mapper));
        }
        DirectReader<?> outer = defineReader(type, mapper);
        READERS.put(type, outer);
        return outer;
    }

    private static DirectReader<?> defineReader(Class<?> type, JqMapper mapper) throws Throwable {
        String binary = JjqProcessor.directReaderClassNameFor(type.getName());
        String internal = binary.replace('.', '/') + ".class";
        if (DEFINED_INTERNALS.contains(internal)) {
            Class<?> cls = Class.forName(binary, true,
                    DirectReaderNestedTest.class.getClassLoader());
            return (DirectReader<?>) cls.getDeclaredConstructor().newInstance();
        }
        Map<String, byte[]> classes = new LinkedHashMap<>();
        JjqProcessor.generateDirectReader((name, data) -> classes.put(name, data),
                type, mapper.bindingSchemaFor(type));
        assertEquals(List.of(internal), List.copyOf(classes.keySet()));
        Class<?> defined = DirectReaderGenerationTest.MethodhandlesLookupHolder.lookup()
                .defineClass(classes.get(internal));
        DEFINED_INTERNALS.add(internal);
        return (DirectReader<?>) defined.getDeclaredConstructor().newInstance();
    }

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
    void nestedRecordsDecodeDirectly() throws Throwable {
        DirectReader<?> reader = loadNestedReader(Outer.class, oracle);
        assertEquals(new Outer("ann", new Inner("x", 1),
                        new Mid("m", new Inner("y", 2)), true),
                readDirect(reader, "{\"name\":\"ann\",\"inner\":{\"a\":\"x\",\"b\":1},"
                        + "\"mid\":{\"m\":\"m\",\"in\":{\"a\":\"y\",\"b\":2}},\"active\":true}"));
        // Reordered outer fields, reordered nested fields.
        assertEquals(new Outer("ann", new Inner("x", 1),
                        new Mid("m", new Inner("y", 2)), true),
                readDirect(reader, "{\"active\":true,\"mid\":{\"in\":{\"b\":2,\"a\":\"y\"},\"m\":\"m\"},"
                        + "\"inner\":{\"b\":1,\"a\":\"x\"},\"name\":\"ann\"}"));
    }

    @Test
    void nestedNullsAndAbsenceBindNull() throws Throwable {
        DirectReader<?> reader = loadNestedReader(Outer.class, oracle);
        assertEquals(new Outer("ann", null, null, false),
                readDirect(reader, "{\"name\":\"ann\"}"));
        assertEquals(new Outer("ann", null, null, true),
                readDirect(reader, "{\"name\":\"ann\",\"inner\":null,\"mid\":null,\"active\":true}"));
        // Nested explicit nulls inside a present nested object.
        assertEquals(new Outer("ann", new Inner(null, 0), null, false),
                readDirect(reader, "{\"name\":\"ann\",\"inner\":{\"a\":null}}"));
    }

    @Test
    void emptyNestedObjectKeepsTheOuterLoopAlive() throws Throwable {
        DirectReader<?> reader = loadNestedReader(Outer.class, oracle);
        // The cursor restores the enclosing loop's separator expectation
        // when a nested object closes: an empty nested object mid-document
        // must complete directly (no inner field read exists to set it).
        assertEquals(new Outer("ann", new Inner(null, 0), null, true),
                readDirect(reader, "{\"name\":\"ann\",\"inner\":{},\"active\":true}"));
        assertEquals(new Outer("ann", new Inner(null, 0),
                        new Mid(null, new Inner(null, 0)), false),
                readDirect(reader, "{\"name\":\"ann\",\"inner\":{},\"mid\":{\"in\":{}}}"));
        // Empty nested object as the last field.
        assertEquals(new Outer("ann", new Inner(null, 0), null, false),
                readDirect(reader, "{\"name\":\"ann\",\"inner\":{}}"));
    }

    @Test
    void nestedFailuresFallBackForFullPathErrors() throws Throwable {
        DirectReader<?> reader = loadNestedReader(Outer.class, oracle);
        // Unknown key inside the nested object: the reader falls back and
        // the outcome IS the tree's own for the same document (the default
        // mapper ignores unknown keys, so the tree binds — with the full
        // nested path when it does fail).
        String doc = "{\"name\":\"ann\",\"inner\":{\"a\":\"x\",\"b\":1,\"zz\":1}}";
        Outcome unknown = drive(reader, doc);
        assertTrue(unknown.fellBack());
        Object treeOutcome;
        try {
            treeOutcome = oracle.fromJqValue(JqValues.parseStrict(doc.getBytes(StandardCharsets.UTF_8)),
                    Outer.class);
        } catch (RuntimeException ex) {
            treeOutcome = ex.getClass().getName() + ": " + ex.getMessage();
        }
        assertEquals(treeOutcome, unknown.value());
        // Shape mismatch inside the nested object: the tree's error carries
        // the full nested path.
        String mismatchDoc = "{\"name\":\"ann\",\"inner\":{\"a\":{}}}";
        Outcome mismatch = drive(reader, mismatchDoc);
        assertTrue(mismatch.fellBack());
        Object mismatchTree;
        try {
            mismatchTree = oracle.fromJqValue(
                    JqValues.parseStrict(mismatchDoc.getBytes(StandardCharsets.UTF_8)), Outer.class);
        } catch (RuntimeException ex) {
            mismatchTree = ex.getClass().getName() + ": " + ex.getMessage();
        }
        assertEquals(mismatchTree, mismatch.value());
        assertTrue(String.valueOf(mismatch.value()).contains("$.inner"), String.valueOf(mismatch.value()));
        // Non-object where the nested record is expected.
        Outcome scalar = drive(reader, "{\"name\":\"ann\",\"inner\":\"x\"}");
        assertTrue(scalar.fellBack());
        Outcome array = drive(reader, "{\"name\":\"ann\",\"inner\":[]}");
        assertTrue(array.fellBack());
    }

    @Test
    void nestedRequiredFailuresReportFullPathThroughTheTree() throws Throwable {
        DirectReader<?> reader = loadNestedReader(Outer.class, oracle);
        // Inner has no required fields; use a doc with a missing nested
        // REQUIRED field via a dedicated helper type.
        DirectReader<?> requiredReader = loadNestedReader(RequiredHolder.class, oracle);
        Outcome missing = drive(requiredReader, "{\"holder\":{\"a\":\"x\"}}");
        assertTrue(missing.fellBack());
        byte[] bytes = "{\"holder\":{\"a\":\"x\"}}".getBytes(StandardCharsets.UTF_8);
        io.hyperfoil.tools.jjq.mapper.JqMapperException e = assertThrows(
                io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> oracle.fromJqValue(JqValues.parseStrict(bytes), RequiredHolder.class));
        // The tree's error carries the FULL path; the reader fell back so
        // this exact message is what callers see.
        assertTrue(e.getMessage().contains("$.holder.b"), e.getMessage());
        // Canonical completes directly.
        assertEquals(new RequiredHolder(new RequiredInner("x", 1)),
                readDirect(requiredReader, "{\"holder\":{\"a\":\"x\",\"b\":1}}"));
    }

    @JqMapped
    record RequiredHolder(RequiredInner holder) {}

    @Test
    void requiredNestedFieldReportsLikeTheTree() throws Throwable {
        DirectReader<?> reader = loadNestedReader(OuterRequired.class, oracle);
        // A required NESTED-typed field missing: the reader reports it
        // directly (top-level required semantics, like Required in the
        // generation test).
        io.hyperfoil.tools.jjq.mapper.JqMapperException e = assertThrows(
                io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> reader.read("{\"name\":\"a\"}".getBytes(StandardCharsets.UTF_8), oracle));
        assertEquals("Missing required field \"inner\" for OuterRequired at '$.inner'",
                e.getMessage());
        // Present (even empty) nested object satisfies the requirement.
        assertEquals(new OuterRequired(new Inner(null, 0), null),
                readDirect(reader, "{\"inner\":{}}"));
    }

    @Test
    void pojoNestedInsideRecordDecodesDirectly() throws Throwable {
        DirectReader<?> reader = loadNestedReader(WithPojoField.class, oracle);
        Object value = readDirect(reader,
                "{\"tag\":\"t\",\"pojo\":{\"name\":\"ann\",\"age\":3}}");
        WithPojoField bound = (WithPojoField) value;
        assertEquals("t", bound.tag());
        assertEquals("ann", bound.pojo().getName());
        assertEquals(3, bound.pojo().getAge());
        // Absent nested POJO binds null.
        WithPojoField absent = (WithPojoField) readDirect(reader, "{\"tag\":\"t\"}");
        assertNull(absent.pojo());
    }

    @Test
    void cyclesAndCollectionsStayIneligible() {
        BindingSchema node = oracle.bindingSchemaFor(Node.class);
        assertFalse(node.eligibleForDirectReader());
        assertTrue(node.ineligibilityReasons().toString().contains("recurses"),
                node.ineligibilityReasons().toString());
        BindingSchema list = oracle.bindingSchemaFor(WithList.class);
        assertFalse(list.eligibleForDirectReader());
        assertTrue(list.ineligibilityReasons().toString().contains("unsupported collection declaration"),
                list.ineligibilityReasons().toString());
    }

    @Test
    void helperReadersAreFullReaders() throws Throwable {
        // The nested helper is generated like any element reader: it also
        // serves standalone single-object documents and list elements.
        loadNestedReader(Outer.class, oracle);
        DirectReader<?> helper = READERS.get(Inner.class);
        assertNotNull(helper);
        assertEquals(new Inner("x", 1),
                helper.read("{\"a\":\"x\",\"b\":1}".getBytes(StandardCharsets.UTF_8), oracle));
        // And the outer reader composes with the list machinery.
        DirectReader<?> outer = loadNestedReader(Outer.class, oracle);
        byte[] bytes = ("[{\"name\":\"ann\",\"inner\":{\"a\":\"x\",\"b\":1},\"active\":true},"
                + "{\"name\":\"bob\"}]").getBytes(StandardCharsets.UTF_8);
        JqValues.JqCursor cursor = JqValues.strictCursor(bytes);
        assertTrue(cursor.beginDocument());
        assertTrue(cursor.beginArray());
        // The list-reader protocol: nextElement announces every element
        // (the first call consumes nothing).
        assertTrue(cursor.nextElement());
        Object first = DirectReader.readElementAt(outer, cursor, oracle);
        assertTrue(cursor.nextElement());
        Object second = DirectReader.readElementAt(outer, cursor, oracle);
        assertFalse(cursor.nextElement());
        assertEquals(List.of(
                new Outer("ann", new Inner("x", 1), null, true),
                new Outer("bob", null, null, false)), List.of(first, second));
    }
}
