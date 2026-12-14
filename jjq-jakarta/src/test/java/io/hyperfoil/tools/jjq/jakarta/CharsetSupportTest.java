package io.hyperfoil.tools.jjq.jakarta;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.junit.jupiter.api.Test;

import jakarta.ws.rs.core.MediaType;

/** JSON charset allowlist hardening (#296/#303). */
class CharsetSupportTest {

    @Test
    void acceptsStandardJsonCharsets() {
        assertEquals(StandardCharsets.UTF_8, CharsetSupport.charset(
                mediaType(null)));
        assertEquals(StandardCharsets.UTF_8, CharsetSupport.charset(
                mediaType("utf-8")));
        assertEquals(StandardCharsets.UTF_8, CharsetSupport.charset(
                mediaType("UTF8")));
        assertEquals(StandardCharsets.ISO_8859_1, CharsetSupport.charset(
                mediaType("latin1")));
        assertEquals(StandardCharsets.ISO_8859_1, CharsetSupport.charset(
                mediaType("ISO8859_1")));
        assertEquals(StandardCharsets.UTF_16, CharsetSupport.charset(
                mediaType("UTF-16")));
        assertEquals(StandardCharsets.UTF_16BE, CharsetSupport.charset(
                mediaType("UTF-16BE")));
        assertEquals(StandardCharsets.UTF_16LE, CharsetSupport.charset(
                mediaType("UTF-16LE")));
        assertEquals(StandardCharsets.ISO_8859_1, CharsetSupport.charset(
                mediaType("ISO-8859-1")));
    }

    @Test
    void rejectsNonJsonCharsets() {
        assertThrows(IllegalArgumentException.class, () -> CharsetSupport.charset(
                mediaType("windows-1252")));
        assertThrows(IllegalArgumentException.class, () -> CharsetSupport.charset(
                mediaType("UTF-32")));
        assertThrows(IllegalArgumentException.class, () -> CharsetSupport.charset(
                mediaType("Shift_JIS")));
        assertThrows(IllegalArgumentException.class, () -> CharsetSupport.charset(
                mediaType("not-a-charset")));
    }

    private static MediaType mediaType(String charset) {
        return charset == null
                ? new MediaType("application", "json")
                : new MediaType("application", "json", Map.of("charset", charset));
    }
}
