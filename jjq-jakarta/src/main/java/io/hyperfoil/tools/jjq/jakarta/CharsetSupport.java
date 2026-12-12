package io.hyperfoil.tools.jjq.jakarta;

import jakarta.ws.rs.core.MediaType;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.Charset;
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
        try {
            return Charset.forName(name.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unsupported charset '" + name + "'", e);
        }
    }

    /**
     * Whether the media type declares UTF-8 (or no charset).
     *
     * @param mediaType the media type (may be null)
     * @return true when the bytes need no transcoding
     */
    public static boolean isUtf8(MediaType mediaType) {
        return StandardCharsets.UTF_8.equals(charset(mediaType));
    }

    /**
     * Transcode a request body to UTF-8 for the byte parser.
     *
     * @param bytes     the raw body
     * @param mediaType the request media type
     * @return the same array when already UTF-8, otherwise a UTF-8 copy
     */
    public static byte[] toUtf8(byte[] bytes, MediaType mediaType) {
        Charset charset = charset(mediaType);
        if (StandardCharsets.UTF_8.equals(charset)) {
            return bytes;
        }
        return new String(bytes, charset).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Transcode a body slice to UTF-8 for the byte parser.
     *
     * @param bytes     the buffer holding the body
     * @param offset    the slice start
     * @param length    the slice length
     * @param mediaType the request media type
     * @return the same window copied as UTF-8 (never aliases the input)
     */
    public static byte[] toUtf8(byte[] bytes, int offset, int length, MediaType mediaType) {
        Charset charset = charset(mediaType);
        if (StandardCharsets.UTF_8.equals(charset)) {
            return java.util.Arrays.copyOfRange(bytes, offset, offset + length);
        }
        return new String(bytes, offset, length, charset).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Write a serialized document in the response charset.
     *
     * @param out       the response stream
     * @param json      the serialized JSON document
     * @param mediaType the response media type
     * @throws IOException when the stream fails
     */
    public static void write(OutputStream out, String json, MediaType mediaType)
            throws IOException {
        out.write(json.getBytes(charset(mediaType)));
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
