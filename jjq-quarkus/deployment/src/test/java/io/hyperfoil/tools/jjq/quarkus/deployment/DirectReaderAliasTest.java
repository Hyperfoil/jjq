package io.hyperfoil.tools.jjq.quarkus.deployment;

import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.JqAlias;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Differential pin for aliased fields in direct readers (issue #7
 * scope): the dispatch table carries primaries first (positional hint
 * preserved), then aliases mapping to their field; primary-only,
 * alias-only and mixed documents decode directly, while a double
 * spelling of one field (primary plus alias) falls back so the tree
 * path applies its primary-wins precedence — never a silent
 * divergence. Tree parity is pinned through the reflection oracle.
 */
class DirectReaderAliasTest {

    @JqMapped
    record Aliased(@JqAlias({"full_name", "fn"}) String name, int age) {}

    @JqMapped
    record Mixed(@JqAlias("yrs") int age, String name, @JqAlias("nickname") String aka) {}

    /** Two fields whose aliases collide: the earlier field owns the key. */
    @JqMapped
    record Colliding(@JqAlias("shared") String first, @JqAlias("shared") String second) {}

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
    void primaryAndEveryAliasDecodeDirectly() throws Throwable {
        DirectReader<?> reader = DirectReaderGenerationTest.loadReader(Aliased.class);
        assertEquals(new Aliased("ann", 3), readDirect(reader, "{\"name\":\"ann\",\"age\":3}"));
        assertEquals(new Aliased("ann", 3), readDirect(reader, "{\"full_name\":\"ann\",\"age\":3}"));
        assertEquals(new Aliased("ann", 3), readDirect(reader, "{\"fn\":\"ann\",\"age\":3}"));
        // Reordered, and alias of one field alongside another field's primary.
        assertEquals(new Aliased("ann", 3), readDirect(reader, "{\"age\":3,\"fn\":\"ann\"}"));
        // Missing aliased field binds the default.
        assertEquals(new Aliased(null, 3), readDirect(reader, "{\"age\":3}"));
        assertEquals(new Aliased(null, 0), readDirect(reader, "{}"));
        // Explicit null through the alias binds null.
        assertEquals(new Aliased(null, 3), readDirect(reader, "{\"fn\":null,\"age\":3}"));
    }

    @Test
    void mixedDocumentsDecodeDirectly() throws Throwable {
        DirectReader<?> reader = DirectReaderGenerationTest.loadReader(Mixed.class);
        assertEquals(new Mixed(3, "ann", "buster"),
                readDirect(reader, "{\"age\":3,\"name\":\"ann\",\"nickname\":\"buster\"}"));
        assertEquals(new Mixed(3, "ann", null),
                readDirect(reader, "{\"yrs\":3,\"name\":\"ann\"}"));
        assertEquals(new Mixed(0, "ann", "buster"),
                readDirect(reader, "{\"name\":\"ann\",\"aka\":\"buster\"}"));
        assertEquals(new Mixed(3, null, null),
                readDirect(reader, "{\"yrs\":3}"));
    }

    @Test
    void doubleSpellingFallsBackForPrimaryWins() throws Throwable {
        DirectReader<?> reader = DirectReaderGenerationTest.loadReader(Aliased.class);
        // The tree path binds the primary when both spellings are present
        // (FieldMapping.extract: primary first, then aliases). The reader's
        // per-field presence bits cannot express that precedence, so it
        // falls back — the outcome still comes from the tree.
        String doc = "{\"name\":\"primary\",\"fn\":\"alias\",\"age\":1}";
        Outcome outcome = drive(reader, doc);
        assertTrue(outcome.fellBack(), doc);
        assertEquals(new Aliased("primary", 1), outcome.value());
        // Order in the document does not matter: primary wins either way.
        String reversed = "{\"fn\":\"alias\",\"name\":\"primary\",\"age\":1}";
        Outcome reversedOutcome = drive(reader, reversed);
        assertTrue(reversedOutcome.fellBack(), reversed);
        assertEquals(new Aliased("primary", 1), reversedOutcome.value());
        // Explicit-null primary still counts as present: alias ignored.
        String nullPrimary = "{\"name\":null,\"fn\":\"alias\",\"age\":1}";
        Outcome nullOutcome = drive(reader, nullPrimary);
        assertTrue(nullOutcome.fellBack(), nullPrimary);
        assertEquals(new Aliased(null, 1), nullOutcome.value());
    }

    @Test
    void duplicateAndUnknownKeysFallBack() throws Throwable {
        DirectReader<?> reader = DirectReaderGenerationTest.loadReader(Aliased.class);
        // The same key twice (primary or alias) is a duplicate.
        assertTrue(drive(reader, "{\"name\":\"a\",\"name\":\"b\"}").fellBack());
        assertTrue(drive(reader, "{\"fn\":\"a\",\"fn\":\"b\"}").fellBack());
        // Unknown keys are skipped directly under default IGNORE_UNKNOWN;
        // duplicate unknown keys still fall back for exact positioned errors.
        Outcome unknown = drive(reader, "{\"name\":\"a\",\"zz\":1}");
        assertFalse(unknown.fellBack());
        assertEquals(new Aliased("a", 0), unknown.value());
        assertTrue(drive(reader, "{\"name\":\"a\",\"zz\":1,\"zz\":2}").fellBack());
    }

    @Test
    void collidingAliasesFollowFirstFieldWins() throws Throwable {
        // The tree path's name map resolves a colliding alias to the
        // earlier field (putIfAbsent); the reader's key table mirrors it.
        DirectReader<?> reader = DirectReaderGenerationTest.loadReader(Colliding.class);
        Outcome outcome = drive(reader, "{\"shared\":\"x\"}");
        assertFalse(outcome.fellBack(), "colliding alias should decode directly");
        assertEquals(new Colliding("x", null), outcome.value());
    }

    /** Wide aliased fixture: the slot table and keyToField compose. */
    @JqMapped
    record WideAliased(@JqAlias("full_name") String name, int age, long score, boolean active,
                       Integer optAge, String note, String tag, String label, String kind,
                       String group, @JqAlias("yrs") int years) {}

    @Test
    void wideAliasedReadersDecodeThroughTheSlotTable() throws Throwable {
        // 11 fields + 2 aliases = 13 key slots: past the table threshold,
        // so aliases resolve through the open-addressing table and the
        // keyToField mapping together, in reordered documents too.
        DirectReader<?> reader = DirectReaderGenerationTest.loadReader(WideAliased.class);
        assertEquals(new WideAliased("ann", 3, 100L, true, 7, "n", "t", "l", "k", "g", 41),
                readDirect(reader, "{\"name\":\"ann\",\"age\":3,\"score\":100,\"active\":true,"
                        + "\"optAge\":7,\"note\":\"n\",\"tag\":\"t\",\"label\":\"l\","
                        + "\"kind\":\"k\",\"group\":\"g\",\"years\":41}"));
        // Alias-spelled, reordered.
        assertEquals(new WideAliased("ann", 3, 100L, true, null, "n", "t", "l", "k", "g", 41),
                readDirect(reader, "{\"yrs\":41,\"tag\":\"t\",\"full_name\":\"ann\",\"age\":3,"
                        + "\"score\":100,\"active\":true,\"note\":\"n\",\"label\":\"l\","
                        + "\"kind\":\"k\",\"group\":\"g\"}"));
        // Unknown key is skipped directly through the table's empty slot;
        // duplicate unknown key still falls back.
        Outcome unknown = drive(reader, "{\"name\":\"ann\",\"zz\":1}");
        assertFalse(unknown.fellBack());
        assertEquals(new WideAliased("ann", 0, 0L, false, null, null, null, null, null, null, 0),
                unknown.value());
        assertTrue(drive(reader, "{\"name\":\"ann\",\"zz\":1,\"zz\":2}").fellBack());
    }
}
