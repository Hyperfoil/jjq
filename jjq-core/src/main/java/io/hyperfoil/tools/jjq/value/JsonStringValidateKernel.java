package io.hyperfoil.tools.jjq.value;

/**
 * Optional service-provider interface for accelerating clean JSON string
 * scanning in the strict validation gate (issue #211 Phase 4 follow-up).
 *
 * <p>Implemented by the opt-in {@code jjq-vector} module (JDK 27+,
 * Vector API) and discovered via {@link java.util.ServiceLoader}. This
 * interface lives in {@code jjq-core} so the core module keeps zero
 * compile-time dependencies: when no implementation is on the classpath
 * (the default, including GraalVM native images without the vector
 * module), {@code jjq-core} runs its portable scalar SWAR scanner
 * unchanged.</p>
 *
 * <p>Not intended for direct use by application code.</p>
 */
public interface JsonStringValidateKernel {

    /** Returned when the string carries escapes or anything the kernel declines. */
    int DECLINED = -2;

    /**
     * True when the accelerated path may run. Read dynamically so
     * callers and tests can toggle implementations at runtime (for
     * example via {@code -Djjq.vector.enabled=false}).
     */
    boolean isEnabled();

    /**
     * Find the end of an escape-free JSON string starting at its opening
     * quote at {@code pos}. Only the CLEAN fast path is accelerated:
     * escape validation stays entirely with the caller's scalar path, so
     * the kernel can never accept anything the scalar scanner rejects
     * (the gate contract requires a rejection superset, and acceptance
     * divergence would let invalid documents through the fast path).
     *
     * <p>Contract:</p>
     * <ul>
     *   <li>Returns the offset just past the closing quote when no
     *       backslash appears between the opening quote and the closing
     *       quote (or the range end)</li>
     *   <li>Returns {@code -1} when the range ends with no closing quote
     *       and no backslash (unterminated clean string)</li>
     *   <li>Returns {@link #DECLINED} (-2) when a backslash appears
     *       before any closing quote — the caller then revalidates the
     *       whole string scalar, escapes included</li>
     * </ul>
     *
     * @param bytes the UTF-8 JSON buffer (already validated)
     * @param pos   the offset of the opening quote
     * @param end   one past the last byte of the range
     * @return the offset past the closing quote, -1 unterminated, or
     *         {@link #DECLINED}
     */
    int findCleanStringEnd(byte[] bytes, int pos, int end);

    /**
     * Scan string content starting at {@code start} (already inside a JSON
     * string, without requiring {@code bytes[start - 1] == '"'}) for the first
     * {@code '"'} or {@code '\\'} byte in {@code [start, end)}.
     *
     * <p>Contract:</p>
     * <ul>
     *   <li>Returns {@code >= 0}: offset just past the closing {@code '"'}</li>
     *   <li>Returns {@link Integer#MIN_VALUE}: reached {@code end} with neither
     *       quote nor backslash</li>
     *   <li>Returns {@code ~backslashPos} ({@code < 0, != Integer.MIN_VALUE}):
     *       exact offset of the first {@code '\\'}, letting the caller resume
     *       scalar escape validation without re-scanning the clean prefix</li>
     * </ul>
     *
     * @param bytes the UTF-8 JSON buffer
     * @param start first content byte to scan
     * @param end   one past the last byte of the range
     * @return closing quote end ({@code >= 0}), {@code ~backslashPos}, or
     *         {@link Integer#MIN_VALUE}
     */
    default int findQuoteOrBackslash(byte[] bytes, int start, int end) {
        return ~start;
    }
}
