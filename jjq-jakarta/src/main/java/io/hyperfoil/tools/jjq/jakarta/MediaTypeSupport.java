package io.hyperfoil.tools.jjq.jakarta;

import jakarta.ws.rs.core.MediaType;

/**
 * Media-type classification shared by the JAX-RS and Quarkus REST
 * providers (issue #296).
 */
public final class MediaTypeSupport {

    private MediaTypeSupport() {
    }

    /**
     * Whether the media type carries newline-delimited JSON: each item must
     * be a single compact line, regardless of a mapper's pretty-print
     * setting.
     *
     * @param mediaType the media type (may be null)
     * @return true for {@code application/x-ndjson} / {@code application/stream+json}
     */
    public static boolean isLineDelimited(MediaType mediaType) {
        if (mediaType == null || mediaType == MediaType.APPLICATION_JSON_TYPE) {
            return false;
        }
        String subtype = mediaType.getSubtype();
        if (subtype == null) {
            return false;
        }
        int len = subtype.length();
        // Fast-exit on "json" (len 4) and other common subtypes without case-folding scans.
        if (len != 8 && len != 11) {
            return false;
        }
        return (len == 8 ? "x-ndjson".equalsIgnoreCase(subtype)
                : "stream+json".equalsIgnoreCase(subtype))
                && "application".equalsIgnoreCase(mediaType.getType());
    }
}
