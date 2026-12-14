package io.hyperfoil.tools.jjq.value;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** Shared 256-byte hex lookup table (issue #304). */
class HexNibblesTest {

    @Test
    void tableCoversAll256Bytes() {
        for (int b = 0; b < 256; b++) {
            int expected = (b >= '0' && b <= '9') ? b - '0'
                    : (b >= 'a' && b <= 'f') ? b - 'a' + 10
                    : (b >= 'A' && b <= 'F') ? b - 'A' + 10 : -1;
            assertEquals(expected, HexNibbles.nibble(b), "byte " + b);
        }
    }

    @Test
    void hex4AcceptsEveryValidNibbleInEveryPosition() {
        for (int b = 0; b < 256; b++) {
            int nibble = HexNibbles.nibble(b);
            byte[] bytes = {'0', '0', '0', (byte) b};
            int expected = nibble < 0 ? -1 : nibble;
            assertEquals(expected, HexNibbles.hex4(bytes, 0), "byte " + b);
            bytes = new byte[]{'0', '0', (byte) b, '0'};
            expected = nibble < 0 ? -1 : nibble << 4;
            assertEquals(expected, HexNibbles.hex4(bytes, 0), "byte " + b);
            bytes = new byte[]{'0', (byte) b, '0', '0'};
            expected = nibble < 0 ? -1 : nibble << 8;
            assertEquals(expected, HexNibbles.hex4(bytes, 0), "byte " + b);
            bytes = new byte[]{(byte) b, '0', '0', '0'};
            expected = nibble < 0 ? -1 : nibble << 12;
            assertEquals(expected, HexNibbles.hex4(bytes, 0), "byte " + b);
        }
    }

    @Test
    void unicodeEscapesUseTheSharedDecoder() {
        assertEquals("A", JqValues.parse("\"\\u0041\"").stringValue());
        assertEquals("\u00e9", JqValues.parse("\"\\u00e9\"").stringValue());
        assertEquals("\uD83D\uDE00",
                JqValues.parseStrict("\"\\uD83D\\uDE00\"").stringValue());
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict("\"\\u00G1\""));
        byte[] nonAsciiHex = {'"', '\\', 'u', '0', '0', (byte) 0xFF, '1', '"'};
        assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(nonAsciiHex));
    }

    @Test
    void hex4MixedCaseAndBounds() {
        byte[] bytes = "aB3f".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        assertEquals(0xAB3F, HexNibbles.hex4(bytes, 0));
        assertEquals(-1, HexNibbles.hex4(bytes, 0, 3));
        assertThrows(ArrayIndexOutOfBoundsException.class,
                () -> HexNibbles.hex4(bytes, 2));
    }
}
