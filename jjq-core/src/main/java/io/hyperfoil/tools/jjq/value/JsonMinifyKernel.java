package io.hyperfoil.tools.jjq.value;

/**
 * Optional service-provider interface for accelerating raw JSON whitespace
 * minification (issue #378 #3).
 *
 * <p>Implemented by the opt-in {@code jjq-vector} module (JDK 27+,
 * Vector API, using AVX-512 {@code ByteVector.compress} / {@code vpcompressb})
 * and discovered via {@link java.util.ServiceLoader}. This interface lives in
 * {@code jjq-core} so the core module keeps zero compile-time dependencies:
 * when no implementation is on the classpath, {@code jjq-core} runs its
 * portable scalar SWAR minifier unchanged.</p>
 *
 * <p>Not intended for direct use by application code.</p>
 */
public interface JsonMinifyKernel {

    /**
     * True when the accelerated path may run. Read dynamically so callers
     * and tests can toggle implementations at runtime (for example via
     * {@code -Djjq.vector.enabled=false}).
     */
    boolean isEnabled();

    /**
     * Strip JSON whitespace ({@code ' '}, {@code '\t'}, {@code '\n'},
     * {@code '\r'}) outside quoted strings from
     * {@code src[srcOffset .. srcOffset + length)} into
     * {@code dst[dstOffset ..)}, preserving all string interiors and
     * non-whitespace bytes verbatim.
     *
     * <p>Pre-conditions (checked by caller):</p>
     * <ul>
     *   <li>{@code srcOffset} and {@code length} are valid bounds in {@code src}</li>
     *   <li>{@code dst.length - dstOffset >= length}</li>
     *   <li>If {@code src == dst}, either {@code dstOffset <= srcOffset} (in-place
     *       compaction) or the ranges do not overlap</li>
     * </ul>
     *
     * @param src       input UTF-8 JSON buffer
     * @param srcOffset start offset in {@code src} (inclusive)
     * @param length    number of input bytes to minify
     * @param dst       destination buffer (may equal {@code src} when {@code dstOffset <= srcOffset})
     * @param dstOffset start offset in {@code dst} (inclusive)
     * @return number of bytes written ({@code 0..length}), or {@code -1} if
     *         the input ends inside an unterminated string or the kernel declines
     */
    int minify(byte[] src, int srcOffset, int length, byte[] dst, int dstOffset);
}
