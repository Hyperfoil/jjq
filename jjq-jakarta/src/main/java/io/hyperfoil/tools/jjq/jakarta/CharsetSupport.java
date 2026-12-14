package io.hyperfoil.tools.jjq.jakarta;

import jakarta.ws.rs.core.MediaType;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Charset handling shared by the JAX-RS and Quarkus REST providers
 * (issue #296).
 *
 * <p>JSON is UTF-8 by default, but {@code Content-Type} and
 * {@code @Produces} may declare another charset. Readers convert the
 * incoming bytes to UTF-8 before the byte parser sees them; writers encode
 * the serialized document in the response charset. Missing or blank
 * charset parameters mean UTF-8.</p>
 *
 * <p>Non-UTF-8 decoding is strict: malformed or unmappable byte sequences
 * fail instead of being replaced with {@code U+FFFD}, matching the strict
 * UTF-8 parser.</p>
 */
public final class CharsetSupport {

    private CharsetSupport() {
    }

    /**
     * Charset declared by a media type.
     *
     * @param mediaType the media type (may be null)
     * @return the declared charset, or UTF-8 when absent
     * @throws IllegalArgumentException when the charset name is unknown
     */
    public static Charset charset(MediaType mediaType) {
        String name = charsetName(mediaType);
        if (name == null || name.isBlank()) {
            return StandardCharsets.UTF_8;
        }
        String key = name.trim().toUpperCase(java.util.Locale.ROOT)
                .replace("-", "").replace("_", "");
        return switch (key) {
            case "UTF8" -> StandardCharsets.UTF_8;
            case "UTF16" -> StandardCharsets.UTF_16;
            case "UTF16BE", "UNICODEBIGUNMARKED" -> StandardCharsets.UTF_16BE;
            case "UTF16LE", "UNICODELITTLEUNMARKED" -> StandardCharsets.UTF_16LE;
            case "ISO88591", "LATIN1" -> StandardCharsets.ISO_8859_1;
            default -> throw new IllegalArgumentException("Unsupported JSON charset '"
                    + name + "'; accepted: UTF-8, UTF-16, UTF-16BE, UTF-16LE, ISO-8859-1");
        };
    }

    /**
     * Whether the charset is UTF-8.
     *
     * @param charset the resolved charset
     * @return true when the bytes need no transcoding
     */
    public static boolean isUtf8(Charset charset) {
        return StandardCharsets.UTF_8.equals(charset);
    }

    /**
     * Transcode a request body to UTF-8 for the byte parser.
     *
     * @param bytes   the raw body
     * @param charset the declared charset
     * @return the same array when already UTF-8, otherwise a UTF-8 copy
     * @throws IllegalArgumentException on malformed input
     */
    public static byte[] toUtf8(byte[] bytes, Charset charset) {
        if (isUtf8(charset)) {
            return bytes;
        }
        return decode(bytes, 0, bytes.length, charset).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Transcode a body slice to UTF-8 for the byte parser.
     *
     * @param bytes   the buffer holding the body
     * @param offset  the slice start
     * @param length  the slice length
     * @param charset the declared charset
     * @return the same window copied as UTF-8 (never aliases the input)
     * @throws IllegalArgumentException on malformed input
     */
    public static byte[] toUtf8(byte[] bytes, int offset, int length, Charset charset) {
        if (isUtf8(charset)) {
            return java.util.Arrays.copyOfRange(bytes, offset, offset + length);
        }
        return decode(bytes, offset, length, charset).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Write a serialized document in the response charset.
     *
     * @param out     the response stream
     * @param json    the serialized JSON document
     * @param charset the response charset
     * @throws IOException when the stream fails
     */
    public static void write(OutputStream out, String json, Charset charset)
            throws IOException {
        out.write(json.getBytes(charset));
    }

    private static String decode(byte[] bytes, int offset, int length, Charset charset) {
        try {
            return charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, offset, length))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("Malformed input for charset "
                    + charset.name(), e);
        }
    }

    private static String charsetName(MediaType mediaType) {
        if (mediaType == null || mediaType == MediaType.APPLICATION_JSON_TYPE) {
            return null;
        }
        var params = mediaType.getParameters();
        if (params.isEmpty()) {
            return null;
        }
        String name = params.get(MediaType.CHARSET_PARAMETER);
        if (name != null) {
            return name;
        }
        for (var entry : params.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(MediaType.CHARSET_PARAMETER)) {
                return entry.getValue();
            }
        }
        return null;
    }
}
