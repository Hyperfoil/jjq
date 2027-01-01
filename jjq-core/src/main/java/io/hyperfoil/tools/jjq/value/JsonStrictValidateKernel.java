package io.hyperfoil.tools.jjq.value;

/**
 * Optional service-provider interface for accelerating whole-document
 * strict JSON validation (issue #211 Phase 4 follow-up).
 *
 * <p>Implemented by the opt-in {@code jjq-vector} module (JDK 27+,
 * Vector API) and discovered via {@link java.util.ServiceLoader}. This
 * interface lives in {@code jjq-core} so the core module keeps zero
 * compile-time dependencies: when no implementation is on the classpath
 * (the default, including GraalVM native images without the vector
 * module), {@code jjq-core} runs its portable scalar walk
 * unchanged.</p>
 *
 * <p>Not intended for direct use by application code.</p>
 */
public interface JsonStrictValidateKernel {

    /**
     * True when the accelerated path may run. Read dynamically so
     * callers and tests can toggle implementations at runtime (for
     * example via {@code -Djjq.vector.enabled=false}).
     */
    boolean isEnabled();

    /**
     * Validate that {@code [start, end)} holds exactly one strict-valid
     * JSON value (modulo duplicate keys, which the caller handles by
     * policy) in valid UTF-8, with nesting at most {@code maxDepth}.
     *
     * <p>Pre-conditions (the caller checks before dispatching):</p>
     * <ul>
     *   <li>BOM already rejected</li>
     *   <li>Empty/whitespace-only range already rejected</li>
     *   <li>Raw-NUL policy already applied by the caller's scan</li>
     *   <li>{@code start} points at the first non-whitespace byte</li>
     * </ul>
     *
     * <p>Contract — identical to {@code StrictByteValidator.validate}'s
     * walk:</p>
     * <ul>
     *   <li>{@code true} only when the range positively holds one
     *       strict-valid JSON value with trailing whitespace only,
     *       <b>and</b> the range is valid UTF-8 — the kernel owns UTF-8
     *       soundness of its acceptance (the caller does NOT pre-validate
     *       UTF-8 before dispatching, so a kernel {@code true} skips the
     *       caller's UTF-8 pass entirely)</li>
     *   <li>{@code false} when the range is invalid, not valid UTF-8,
     *       OR the kernel declines (the caller then runs its UTF-8
     *       pre-pass and scalar walk, which produce the definitive
     *       answer and error)</li>
     * </ul>
     *
     * <p>The kernel must never accept anything the scalar walk rejects
     * (acceptance divergence would push invalid documents through the
     * TRUST_UNIQUE fast path); extra rejections are safe, just
     * slower.</p>
     *
     * @param bytes    the UTF-8 JSON buffer
     * @param start    first non-whitespace byte of the value
     * @param end      one past the last byte of the range
     * @param maxDepth maximum tolerated nesting depth
     * @return true when the range holds one strict-valid UTF-8 value
     */
    boolean validate(byte[] bytes, int start, int end, int maxDepth);

    /**
     * Limit-aware variant of {@link #validate(byte[], int, int, int)}.
     *
     * <p>Numeric limits use the {@link ParseOptions} convention: negative
     * values disable the corresponding check. Implementations that cannot
     * enforce the limits must return {@code false} so the caller falls back
     * to the scalar validator (which enforces them). The default
     * implementation is conservative and always declines.</p>
     *
     * @param bytes           the UTF-8 JSON buffer
     * @param start           first non-whitespace byte of the value
     * @param end             one past the last byte of the range
     * @param maxDepth        maximum tolerated nesting depth
     * @param maxNumberLength maximum number token length, or negative for unlimited
     * @param maxNumberScale  maximum absolute exponent/scale, or negative for unlimited
     * @return true only when the range holds one strict-valid UTF-8 value
     */
    default boolean validate(byte[] bytes, int start, int end, int maxDepth,
                             int maxNumberLength, int maxNumberScale) {
        return false;
    }

    /**
     * Full resource-limit variant of {@link #validate(byte[], int, int, int)}.
     *
     * <p>All limits use negative values to mean unlimited. Implementations
     * that cannot enforce the limits must return {@code false} so the caller
     * falls back to the scalar validator.</p>
     *
     * @param bytes           the UTF-8 JSON buffer
     * @param start           first non-whitespace byte of the value
     * @param end             one past the last byte of the range
     * @param maxDepth        maximum tolerated nesting depth
     * @param maxNumberLength maximum number token length, or negative for unlimited
     * @param maxNumberScale  maximum absolute exponent/scale, or negative for unlimited
     * @param maxStringLength maximum decoded string value length in UTF-8 bytes, or negative for unlimited
     * @param maxKeyLength    maximum decoded object key length in UTF-8 bytes, or negative for unlimited
     * @return true only when the range holds one strict-valid UTF-8 value
     */
    default boolean validate(byte[] bytes, int start, int end, int maxDepth,
                             int maxNumberLength, int maxNumberScale,
                             int maxStringLength, int maxKeyLength) {
        return false;
    }

    /**
     * Validate that {@code [start, end)} holds one strict-valid, UTF-8-valid
     * JSON value whose non-whitespace tokens are already in canonical
     * {@code jjq} compact serialization form (no raw control bytes inside
     * strings, no non-canonical escapes such as {@code \/} or Unicode
     * {@code \u005CuXXXX} escapes, and canonical number literals). When {@code true}, stripping outside-string
     * whitespace via {@link JsonMinifyKernel} produces output byte-identical to
     * full strict parsing and compact serialization (under {@code TRUST_UNIQUE}).
     *
     * <p>The default implementation is conservative and always declines.</p>
     */
    default boolean validateCanonical(byte[] bytes, int start, int end, int maxDepth,
                                      int maxNumberLength, int maxNumberScale,
                                      int maxStringLength, int maxKeyLength) {
        return false;
    }
}
