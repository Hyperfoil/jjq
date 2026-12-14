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
        if (mediaType == null) {
            return false;
        }
        return "application".equalsIgnoreCase(mediaType.getType())
                && ("x-ndjson".equalsIgnoreCase(mediaType.getSubtype())
                        || "stream+json".equalsIgnoreCase(mediaType.getSubtype()));
    }
}
