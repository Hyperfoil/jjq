package io.hyperfoil.tools.jjq.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.value.JqValues;

/** Direct-read UUID edge cases (issue #304). */
class UuidDirectReadTest {

    private static final String UUID_TEXT = "550e8400-e29b-41d4-a716-446655440000";

    @Test
    void parsesLowerAndUpper() {
        UUID expected = UUID.fromString(UUID_TEXT);
        assertEquals(expected, read("\"" + UUID_TEXT + "\""));
        assertEquals(expected, read("\"" + UUID_TEXT.toUpperCase() + "\""));
    }

    @Test
    void fallsBackForWhitespaceAndLengthVariants() {
        UUID expected = UUID.fromString(UUID_TEXT);
        assertEquals(expected, read("\"  " + UUID_TEXT + "  \""));
        // Non-canonical group width: UUID.fromString accepts this form.
        assertEquals(UUID.fromString("1-1-1-1-1"), read("\"1-1-1-1-1\""));
    }

    @Test
    void malformedAndNonStringInputsFallBack() {
        assertThrows(DirectReadFallbackException.class, () -> read("\"not-a-uuid\""));
        assertThrows(DirectReadFallbackException.class,
                () -> read("\"550e8400xe29b-41d4-a716-446655440000\""));
        assertThrows(DirectReadFallbackException.class, () -> read("123"));
    }

    private static UUID read(String json) {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        JqValues.JqCursor cursor = JqValues.strictCursor(bytes);
        assertTrue(cursor.beginDocument());
        return DirectReader.readUuid(cursor, cursor.peekValue());
    }
}
