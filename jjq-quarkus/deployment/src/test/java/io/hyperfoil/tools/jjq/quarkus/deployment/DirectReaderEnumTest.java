package io.hyperfoil.tools.jjq.quarkus.deployment;

import io.hyperfoil.tools.jjq.mapper.BindingSchema;
import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Differential pin for plain-enum fields in direct readers (issue #7
 * scope): canonical constant names decode through the cursor's
 * readEnum, every non-canonical shape falls back with a tree-identical
 * outcome (numbers bind null like the tree path's ENUM tail; unknown
 * constants surface the tree's error), and enums carrying leniency
 * (@JqEnum), bridge handlers or compiled bindings stay ineligible.
 */
class DirectReaderEnumTest {

    enum Color { RED, GREEN, BLUE }

    enum Tier { BASIC, PRO }

    @JqMapped
    record WithEnums(String name, Color color, Tier tier, Integer optAge) {}

    /** Any @JqEnum (even with defaults) takes over deserialization policy. */
    @io.hyperfoil.tools.jjq.mapper.JqEnum
    enum Lenient { A, B }

    @JqMapped
    record WithLenient(Lenient e) {}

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
    void plainEnumFieldsDecodeDirectly() throws Throwable {
        DirectReader<?> reader = DirectReaderGenerationTest.loadReader(WithEnums.class);
        assertEquals(new WithEnums("ann", Color.RED, Tier.PRO, 7),
                readDirect(reader, "{\"name\":\"ann\",\"color\":\"RED\",\"tier\":\"PRO\",\"optAge\":7}"));
        // Reordered document.
        assertEquals(new WithEnums("ann", Color.RED, Tier.PRO, 7),
                readDirect(reader, "{\"tier\":\"PRO\",\"optAge\":7,\"color\":\"RED\",\"name\":\"ann\"}"));
        // Missing and explicit-null enum fields bind null (reference default).
        assertEquals(new WithEnums("ann", null, null, null),
                readDirect(reader, "{\"name\":\"ann\"}"));
        assertEquals(new WithEnums("ann", null, Tier.BASIC, null),
                readDirect(reader, "{\"name\":\"ann\",\"color\":null,\"tier\":\"BASIC\"}"));
    }

    @Test
    void unknownConstantFallsBackForTheTreeError() throws Throwable {
        DirectReader<?> reader = DirectReaderGenerationTest.loadReader(WithEnums.class);
        // The reader cannot report the unknown constant with the tree's
        // attribution, so it falls back and the tree path throws.
        byte[] bytes = "{\"name\":\"ann\",\"color\":\"PURPLE\"}".getBytes(StandardCharsets.UTF_8);
        RuntimeException tree = assertThrows(RuntimeException.class,
                () -> oracle.fromJqValue(JqValues.parseStrict(bytes), WithEnums.class));
        try {
            reader.read(bytes, oracle);
            throw new AssertionError("expected fallback");
        } catch (io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException e) {
            RuntimeException again = assertThrows(RuntimeException.class,
                    () -> oracle.fromJqValue(JqValues.parseStrict(bytes), WithEnums.class));
            assertEquals(tree.getMessage(), again.getMessage());
        }
    }

    @Test
    void numberValuesFallBackAndTreeBindsNull() throws Throwable {
        DirectReader<?> reader = DirectReaderGenerationTest.loadReader(WithEnums.class);
        // The tree path's ENUM tail binds null for non-string scalars
        // (only containers mismatch); the reader falls back so the tree
        // reproduces exactly that.
        String doc = "{\"name\":\"ann\",\"color\":5}";
        Outcome outcome = drive(reader, doc);
        assertTrue(outcome.fellBack(), doc);
        assertEquals(new WithEnums("ann", null, null, null), outcome.value());
        // Booleans share the null-binding tail.
        Outcome bool = drive(reader, "{\"name\":\"ann\",\"color\":true}");
        assertTrue(bool.fellBack());
        assertEquals(new WithEnums("ann", null, null, null), bool.value());
    }

    @Test
    void malformedValuesFallBackForTheTreeError() throws Throwable {
        DirectReader<?> reader = DirectReaderGenerationTest.loadReader(WithEnums.class);
        for (String doc : new String[] {
                "{\"name\":\"ann\",\"color\":\"RED",   // truncated string
                "{\"name\":\"ann\",\"color\":{}}",     // container mismatch
                "{\"name\":\"ann\",\"color\":[1]}",    // array mismatch
        }) {
            Outcome outcome = drive(reader, doc);
            assertTrue(outcome.fellBack(), doc);
            if (!outcome.value().equals(new WithEnums("ann", null, null, null))) {
                // Containers mismatch in the tree path too; scalar-shaped
                // truncation is a syntax error. Either way the outcome
                // comes from the tree, never the reader.
                assertTrue(outcome.value() instanceof String, String.valueOf(outcome.value()));
            }
        }
    }

    @Test
    void lenientAndHandledEnumsStayIneligible() {
        // @JqEnum takes over deserialization: the field keeps the nested
        // kind reason, so WithLenient never gets a direct reader.
        BindingSchema schema = JqMapper.create().bindingSchemaFor(WithLenient.class);
        assertFalse(schema.eligibleForDirectReader());
        assertTrue(schema.ineligibilityReasons().toString().contains("nested kind ENUM"),
                schema.ineligibilityReasons().toString());
    }

    @Test
    void plainEnumsInListsDecodeElementByElement() throws Throwable {
        // Enum fields compose with the list reader machinery: the element
        // reader's readAt decodes enum constants inside array elements.
        DirectReader<?> element = DirectReaderGenerationTest.loadReader(WithEnums.class);
        java.lang.reflect.Type listType = new java.lang.reflect.ParameterizedType() {
            @Override
            public java.lang.reflect.Type[] getActualTypeArguments() {
                return new java.lang.reflect.Type[]{WithEnums.class};
            }
            @Override
            public java.lang.reflect.Type getRawType() { return java.util.List.class; }
            @Override
            public java.lang.reflect.Type getOwnerType() { return null; }
        };
        byte[] bytes = ("[{\"name\":\"ann\",\"color\":\"RED\",\"tier\":\"BASIC\"},"
                + "{\"name\":\"bob\",\"color\":\"BLUE\"}]").getBytes(StandardCharsets.UTF_8);
        JqValues.JqCursor cursor = JqValues.strictCursor(bytes);
        assertTrue(cursor.beginDocument());
        assertTrue(cursor.beginArray());
        // The list-reader protocol: nextElement announces every element
        // (the first call consumes nothing).
        assertTrue(cursor.nextElement());
        Object first = io.hyperfoil.tools.jjq.mapper.DirectReader.readElementAt(element, cursor, oracle);
        assertTrue(cursor.nextElement());
        Object second = io.hyperfoil.tools.jjq.mapper.DirectReader.readElementAt(element, cursor, oracle);
        assertFalse(cursor.nextElement());
        assertEquals(List.of(
                new WithEnums("ann", Color.RED, Tier.BASIC, null),
                new WithEnums("bob", Color.BLUE, null, null)), List.of(first, second));
    }
}
