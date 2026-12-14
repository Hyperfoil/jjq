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

    /**
     * JSON charsets accepted from request headers. Anything else is rejected
     * before {@link Charset#forName(String)} so an arbitrary header value
     * cannot select an unexpected decoder (issue #296/#303).
     */
    private static final java.util.Set<Charset> ALLOWED = java.util.Set.of(
            StandardCharsets.UTF_8, StandardCharsets.UTF_16,
            StandardCharsets.UTF_16BE, StandardCharsets.UTF_16LE,
            StandardCharsets.ISO_8859_1);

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
        Charset charset;
        try {
            charset = Charset.forName(name.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unsupported charset '" + name + "'", e);
        }
        if (!ALLOWED.contains(charset)) {
            throw new IllegalArgumentException("Unsupported JSON charset '" + name
                    + "'; accepted: UTF-8, UTF-16, UTF-16BE, UTF-16LE, ISO-8859-1");
        }
        return charset;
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
        if (mediaType == null) {
            return null;
        }
        String name = mediaType.getParameters().get(MediaType.CHARSET_PARAMETER);
        if (name != null) {
            return name;
        }
        for (var entry : mediaType.getParameters().entrySet()) {
            if (entry.getKey().equalsIgnoreCase(MediaType.CHARSET_PARAMETER)) {
                return entry.getValue();
            }
        }
        return null;
    }
}
