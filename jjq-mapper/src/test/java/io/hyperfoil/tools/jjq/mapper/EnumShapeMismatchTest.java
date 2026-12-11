package io.hyperfoil.tools.jjq.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.value.JqValues;

/**
 * Enum binding shape discipline (issue #292): numbers, booleans and other
 * non-string scalars that match no wire name or {@code @JsonValue} accessor
 * are shape mismatches instead of a silent {@code null}. Unknown strings
 * carry the known constants in the failure message.
 */
class EnumShapeMismatchTest {

    enum Color { RED, GREEN }

    private final JqMapper mapper = JqMapper.builder().build();

    @Test
    void unmatchedNumberIsShapeMismatch() {
        assertThrows(ShapeMismatchException.class,
                () -> mapper.fromJqValue(JqValues.parse("1"), Color.class));
        assertThrows(ShapeMismatchException.class,
                () -> mapper.fromJqValue(JqValues.parse("99"), Color.class));
    }

    @Test
    void booleanIsShapeMismatch() {
        assertThrows(ShapeMismatchException.class,
                () -> mapper.fromJqValue(JqValues.parse("true"), Color.class));
    }

    @Test
    void containerIsShapeMismatch() {
        assertThrows(ShapeMismatchException.class,
                () -> mapper.fromJqValue(JqValues.parse("[\"RED\"]"), Color.class));
    }

    @Test
    void unknownStringNamesKnownConstants() {
        JqMapperException e = assertThrows(JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse("\"BLUE\""), Color.class));
        assertTrue(e.getMessage().contains("BLUE"), e.getMessage());
        assertTrue(e.getMessage().contains("RED") && e.getMessage().contains("GREEN"),
                e.getMessage());
    }

    @Test
    void knownStringStillBinds() {
        assertEquals(Color.GREEN,
                mapper.fromJqValue(JqValues.parse("\"GREEN\""), Color.class));
    }
}
