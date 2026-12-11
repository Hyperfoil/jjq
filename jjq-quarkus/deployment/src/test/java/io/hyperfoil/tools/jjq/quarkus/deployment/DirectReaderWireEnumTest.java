package io.hyperfoil.tools.jjq.quarkus.deployment;

import io.hyperfoil.tools.jjq.mapper.BindingSchema;
import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqName;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Differential pin for wire-named enums in direct readers (issue #7
 * remaining scope): enums whose constants carry {@code @JqName} wire
 * names decode through a baked wire-first, constant-name-second lookup —
 * exactly the tree path's handler order — as fields, collection elements
 * and Optional inners. Enums carrying {@code @JqEnum} leniency or
 * creators stay on the tree path.
 */
class DirectReaderWireEnumTest {

    enum WireColor {
        @JqName("wire-red") RED,
        @JqName("wire-blue") BLUE,
        GREEN
    }

    enum Tier {
        @JqName("pro-tier") PRO,
        BASIC
    }

    @JqMapped
    record WithWireEnum(String name, WireColor color, Tier tier) {}

    @JqMapped
    record WireEnumCollections(List<WireColor> colors, Optional<WireColor> favorite) {}

    /** @JqEnum leniency runs normalization the reader cannot express. */
    @io.hyperfoil.tools.jjq.mapper.JqEnum
    enum Lenient { A, B }

    @JqMapped
    record WithLenientField(Lenient e) {}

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
    void wireNamesAndConstantNamesBothDecode() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(WithWireEnum.class, oracle);
        // Wire names decode to their constants...
        assertEquals(new WithWireEnum("ann", WireColor.RED, Tier.PRO),
                readDirect(reader, "{\"name\":\"ann\",\"color\":\"wire-red\",\"tier\":\"pro-tier\"}"));
        // ...and bare constant names too (the tree's fallback order).
        assertEquals(new WithWireEnum("ann", WireColor.BLUE, Tier.BASIC),
                readDirect(reader, "{\"name\":\"ann\",\"color\":\"wire-blue\",\"tier\":\"BASIC\"}"));
        // Unrenamed constants work unchanged.
        assertEquals(new WithWireEnum("ann", WireColor.GREEN, Tier.BASIC),
                readDirect(reader, "{\"name\":\"ann\",\"color\":\"GREEN\",\"tier\":\"BASIC\"}"));
        // Absent and null bind null.
        assertEquals(new WithWireEnum("ann", null, null),
                readDirect(reader, "{\"name\":\"ann\"}"));
        assertEquals(new WithWireEnum("ann", null, null),
                readDirect(reader, "{\"name\":\"ann\",\"color\":null}"));
    }

    @Test
    void unknownWireValuesFallBackForTreeErrors() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(WithWireEnum.class, oracle);
        for (String doc : new String[] {
                "{\"name\":\"ann\",\"color\":\"red\"}",      // constant name, not the wire name
                "{\"name\":\"ann\",\"color\":\"PURPLE\"}",   // unknown entirely
                "{\"name\":\"ann\",\"color\":5}",            // non-string
        }) {
            Outcome outcome = drive(reader, doc);
            assertTrue(outcome.fellBack(), doc);
            Object treeOutcome;
            byte[] bytes = doc.getBytes(StandardCharsets.UTF_8);
            try {
                treeOutcome = oracle.fromJqValue(JqValues.parseStrict(bytes), WithWireEnum.class);
            } catch (RuntimeException ex) {
                treeOutcome = ex.getClass().getName() + ": " + ex.getMessage();
            }
            assertEquals(treeOutcome, outcome.value(), doc);
        }
    }

    @Test
    void wireEnumsAsElementsAndOptionalInners() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(
                WireEnumCollections.class, oracle);
        assertEquals(new WireEnumCollections(
                java.util.Arrays.asList(WireColor.RED, WireColor.GREEN, null, WireColor.BLUE),
                Optional.of(WireColor.BLUE)),
                readDirect(reader, "{\"colors\":[\"wire-red\",\"GREEN\",null,\"wire-blue\"],"
                        + "\"favorite\":\"wire-blue\"}"));
        assertEquals(new WireEnumCollections(List.of(), Optional.empty()),
                readDirect(reader, "{\"colors\":[],\"favorite\":null}"));
        assertEquals(new WireEnumCollections(null, Optional.empty()),
                readDirect(reader, "{}"));
        // Unknown element falls back; the tree reports the raw unknown-
        // constant error (Enum.valueOf's IllegalArgumentException is not
        // a JqMapperException, so the collection path prefix does not
        // apply — pre-existing tree behavior the reader mirrors by
        // falling back).
        String doc = "{\"colors\":[\"wire-red\",\"zz\"]}";
        Outcome outcome = drive(reader, doc);
        assertTrue(outcome.fellBack(), doc);
        RuntimeException e = assertThrows(RuntimeException.class, () -> oracle.fromJqValue(
                JqValues.parseStrict(doc.getBytes(StandardCharsets.UTF_8)),
                WireEnumCollections.class));
        assertTrue(e.getMessage().contains("Cannot bind 'zz'"), e.getMessage());
        assertTrue(e.getMessage().contains("known constants"), e.getMessage());
    }

    /**
     * Escaped spellings (issue #277): byte-level matching bails on the
     * backslash and falls back — the tree path then decodes the escape and
     * binds the same constant, so the outcome is identical, just slower.
     */
    @Test
    void escapedWireStringsFallBackAndTreeBinds() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(WithWireEnum.class, oracle);
        // "wire\u002Dred" decodes to "wire-red" — the direct reader falls
        // back, the tree binds RED.
        String doc = "{\"name\":\"ann\",\"color\":\"wire\\u002Dred\",\"tier\":\"BASIC\"}";
        Outcome outcome = drive(reader, doc);
        assertTrue(outcome.fellBack(), "escaped spelling falls back");
        assertEquals(new WithWireEnum("ann", WireColor.RED, Tier.BASIC), outcome.value());
        // Escaped content in a regular string field decodes directly via
        // readString (no fallback — only enum tokens decline on backslash);
        // "a\u006Enn" decodes to "annn".
        String nameDoc = "{\"name\":\"a\\u006Enn\",\"color\":\"wire-blue\",\"tier\":\"BASIC\"}";
        assertEquals(new WithWireEnum("annn", WireColor.BLUE, Tier.BASIC),
                readDirect(reader, nameDoc));
    }

    /**
     * A constant whose name equals another constant's wire name resolves
     * through the WIRE match first (the tree path's handler order); the
     * deduped candidate table skips the dead constant-name check without
     * changing the outcome (issue #277).
     */
    enum Colliding {
        @JqName("B") A,
        B
    }

    @JqMapped
    record WithColliding(Colliding e) {}

    @Test
    void collidingWireAndConstantNamesKeepWirePrecedence() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(WithColliding.class, oracle);
        // "B" is A's wire name — wire precedence binds A, not constant B.
        assertEquals(new WithColliding(Colliding.A), readDirect(reader, "{\"e\":\"B\"}"));
        // The bare constant-name spelling of A still binds A.
        assertEquals(new WithColliding(Colliding.A), readDirect(reader, "{\"e\":\"A\"}"));
        // Unknown falls back with the tree's error.
        String doc = "{\"e\":\"C\"}";
        Outcome outcome = drive(reader, doc);
        assertTrue(outcome.fellBack(), doc);
        RuntimeException e = assertThrows(RuntimeException.class, () -> oracle.fromJqValue(
                JqValues.parseStrict(doc.getBytes(StandardCharsets.UTF_8)),
                WithColliding.class));
        assertTrue(e.getMessage().contains("C"), e.getMessage());
    }

    /**
     * Clean-UTF-8 gate (issue #277 review): wire spellings that cannot
     * appear as raw bytes in valid JSON stay off the baked table. A raw
     * control character inside the token is invalid JSON — the byte match
     * must decline and the strict re-parse must fail; the escaped spelling
     * decodes on the tree path and binds; clean spellings of the same enum
     * keep binding directly.
     */
    enum ControlName {
        @JqName("a\nb") CTRL,
        PLAIN
    }

    @JqMapped
    record WithControlName(ControlName e) {}

    @Test
    void nonCleanWireSpellingsFallBackCleanly() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(WithControlName.class, oracle);
        // Raw 0x0A inside the string token: the gated table declines (the
        // spelling cannot appear as clean bytes), the reader falls back,
        // and the tree path binds the same constant — identical outcome,
        // slower route. (The byte scan cannot enforce any character-level
        // policy, which is exactly why non-clean spellings must stay off
        // the table.)
        Outcome raw = drive(reader, "{\"e\":\"a\nb\"}");
        assertTrue(raw.fellBack(), "raw control char must fall back");
        assertEquals(new WithControlName(ControlName.CTRL), raw.value());
        // The escaped spelling decodes to the wire name and binds through
        // the tree path (the token carries a backslash, so the byte path
        // declines).
        Outcome escaped = drive(reader, "{\"e\":\"a\\nb\"}");
        assertTrue(escaped.fellBack(), "escaped spelling falls back");
        assertEquals(new WithControlName(ControlName.CTRL), escaped.value());
        // Clean spellings of the same enum keep binding directly.
        assertEquals(new WithControlName(ControlName.PLAIN),
                readDirect(reader, "{\"e\":\"PLAIN\"}"));
    }

    /**
     * An unpaired surrogate in a wire name encodes to {@code '?'} (0x3F)
     * under {@code String.getBytes(UTF_8)} — the clean-UTF-8 gate keeps it
     * off the table so a literal question-mark token cannot false-bind it
     * (issue #277 review; the tree path compares the decoded String and
     * never matches the surrogate either).
     */
    enum SurrogateName {
        @JqName("\uD800") BAD,
        OK
    }

    @JqMapped
    record WithSurrogateName(SurrogateName e) {}

    @Test
    void unpairedSurrogateWireNamesCannotFalseMatch() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(WithSurrogateName.class, oracle);
        // A literal "?" is the surrogate's UTF-8 encoding artifact — the
        // gated table must not carry it, so the token falls back and the
        // tree reports the unknown constant.
        Outcome question = drive(reader, "{\"e\":\"?\"}");
        assertTrue(question.fellBack(), "question mark must not byte-match the surrogate artifact");
        assertTrue(String.valueOf(question.value()).contains("?"),
                String.valueOf(question.value()));
        // The replacement character is a different token entirely — also
        // unknown, never the surrogate's spelling.
        Outcome replacement = drive(reader, "{\"e\":\"\uFFFD\"}");
        assertTrue(replacement.fellBack(), "replacement char must not byte-match");
        assertTrue(String.valueOf(replacement.value()).contains("\uFFFD"),
                String.valueOf(replacement.value()));
        // The clean spelling of the same enum binds directly.
        assertEquals(new WithSurrogateName(SurrogateName.OK),
                readDirect(reader, "{\"e\":\"OK\"}"));
    }

    /** 24 wire-named constants: the table lookup scales past the equals chain. */
    enum ManyStatus {
        @JqName("st-open") S00, @JqName("st-pending") S01, @JqName("st-held") S02,
        @JqName("st-billed") S03, @JqName("st-paid") S04, @JqName("st-void") S05,
        @JqName("st-refund") S06, @JqName("st-review") S07, @JqName("st-armed") S08,
        @JqName("st-blocked") S09, @JqName("st-trial") S10, @JqName("st-expired") S11,
        @JqName("st-grace") S12, @JqName("st-paused") S13, @JqName("st-frozen") S14,
        @JqName("st-merged") S15, @JqName("st-split") S16, @JqName("st-clone") S17,
        @JqName("st-archived") S18, @JqName("st-deleted") S19, @JqName("st-shadow") S20,
        @JqName("st-legacy") S21, @JqName("st-beta") S22, @JqName("st-alpha") S23
    }

    @JqMapped
    record WithManyStatus(String name, ManyStatus status, List<ManyStatus> trail) {}

    @Test
    void manyWireConstantsDecodeDirectly() throws Throwable {
        DirectReader<?> reader = DirectReaderNestedTest.loadNestedReader(WithManyStatus.class, oracle);
        // Every wire spelling binds directly (first, middle, last).
        assertEquals(new WithManyStatus("a", ManyStatus.S00, List.of()),
                readDirect(reader, "{\"name\":\"a\",\"status\":\"st-open\",\"trail\":[]}"));
        assertEquals(new WithManyStatus("a", ManyStatus.S11, List.of()),
                readDirect(reader, "{\"name\":\"a\",\"status\":\"st-expired\",\"trail\":[]}"));
        assertEquals(new WithManyStatus("a", ManyStatus.S23, List.of()),
                readDirect(reader, "{\"name\":\"a\",\"status\":\"st-alpha\",\"trail\":[]}"));
        // Mixed wire spellings as elements, in any order.
        assertEquals(new WithManyStatus("a", ManyStatus.S05,
                        java.util.Arrays.asList(ManyStatus.S23, ManyStatus.S00, ManyStatus.S12, null)),
                readDirect(reader, "{\"name\":\"a\",\"status\":\"st-void\","
                        + "\"trail\":[\"st-alpha\",\"st-open\",\"st-grace\",null]}"));
        // Unknown past the table still falls back with the tree's error.
        String doc = "{\"name\":\"a\",\"status\":\"st-missing\",\"trail\":[]}";
        Outcome outcome = drive(reader, doc);
        assertTrue(outcome.fellBack(), doc);
        assertTrue(String.valueOf(outcome.value()).contains("st-missing"),
                String.valueOf(outcome.value()));
    }

    @Test
    void schemaCarriesTheWireTables() {
        BindingSchema schema = oracle.bindingSchemaFor(WithWireEnum.class);
        assertTrue(schema.eligibleForDirectReader(),
                schema.ineligibilityReasons().toString());
        Map<Class<?>, Map<String, String>> wires = schema.enumWireNames();
        assertEquals(Map.of("RED", "wire-red", "BLUE", "wire-blue"), wires.get(WireColor.class));
        assertEquals(Map.of("PRO", "pro-tier"), wires.get(Tier.class));
        // Wire tables reach collection/Optional references too.
        BindingSchema collections = oracle.bindingSchemaFor(WireEnumCollections.class);
        assertTrue(collections.eligibleForDirectReader());
        assertEquals(wires.get(WireColor.class), collections.enumWireNames().get(WireColor.class));
        // Plain-enum records carry no tables.
        BindingSchema plain = oracle.bindingSchemaFor(DirectReaderEnumTest.WithEnums.class);
        assertTrue(plain.eligibleForDirectReader());
        assertTrue(plain.enumWireNames().isEmpty());
    }

    @Test
    void lenientEnumsStayIneligible() {
        // @JqEnum normalization and creators run user-directed logic the
        // reader cannot express.
        BindingSchema schema = oracle.bindingSchemaFor(WithLenientField.class);
        assertFalse(schema.eligibleForDirectReader());
        assertTrue(schema.ineligibilityReasons().toString().contains("nested kind ENUM"),
                schema.ineligibilityReasons().toString());
        assertTrue(schema.enumWireNames().isEmpty());
    }
}
