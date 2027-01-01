package io.hyperfoil.tools.jjq.value;

/**
 * Optional service-provider interface for accelerating {@link JqDocument}
 * tape parsing (issue #218 Phase 3).
 *
 * <p>Implemented by the opt-in {@code jjq-vector} module (JDK 27+,
 * Vector API) and discovered via {@link java.util.ServiceLoader}. This
 * interface lives in {@code jjq-core} so the core module keeps zero
 * compile-time dependencies: when no implementation is on the classpath,
 * {@code jjq-core} runs its portable scalar {@code TapeParser} unchanged.</p>
 *
 * <p>Not intended for direct use by application code.</p>
 */
public interface JsonTapeParseKernel {

    /**
     * Built tape buffer, used node count, and compact-serialization metadata
     * returned by {@link #parse}.
     *
     * @param tape          built tape array
     * @param size          number of used tape words
     * @param valueEnd      exclusive byte offset right after the root value,
     *                      or {@code -1} when compact metadata is unavailable
     * @param compactLayout true when {@code [start, valueEnd)} contains zero
     *                      internal whitespace and zero structural rewrites
     * @param dirtyTokens   sorted packed {@code (tapeIdx << 1) | (isKey ? 1 : 0)}
     *                      entries for non-canonical scalars, or {@code null}
     * @param dirtyCount    number of valid entries in {@code dirtyTokens}
     * @param allCanonical  true when every token in {@code [start, valueEnd)} is
     *                      strictly valid UTF-8 and already in canonical {@code jjq}
     *                      serialization form (only outside-string whitespace may differ)
     */
    record Result(long[] tape, int size, int valueEnd, boolean compactLayout,
                  int[] dirtyTokens, int dirtyCount, boolean allCanonical) {
        /** Convenience constructor without compact metadata (disables compact fast path). */
        public Result(long[] tape, int size) {
            this(tape, size, -1, false, null, 0, false);
        }

        /** Backwards-compatible constructor inferring {@code allCanonical} from clean compact layout. */
        public Result(long[] tape, int size, int valueEnd, boolean compactLayout,
                      int[] dirtyTokens, int dirtyCount) {
            this(tape, size, valueEnd, compactLayout, dirtyTokens, dirtyCount,
                    compactLayout && dirtyCount == 0);
        }
    }

    /**
     * True when the accelerated path may run. Read dynamically so callers
     * and tests can toggle implementations at runtime (for example via
     * {@code -Djjq.vector.enabled=false}).
     */
    boolean isEnabled();

    /**
     * Parse {@code [start, end)} into a {@link JqDocument}-compatible
     * {@code long[]} tape, proving strict JSON grammar and UTF-8 validity
     * in a single pass.
     *
     * <p>Pre-conditions (checked by caller before dispatching):</p>
     * <ul>
     *   <li>BOM already handled (stripped or rejected)</li>
     *   <li>Empty/whitespace-only range already handled</li>
     *   <li>Raw-NUL policy already applied</li>
     *   <li>Duplicate policy is lenient or {@code TRUST_UNIQUE}</li>
     *   <li>{@code start} points at the first non-whitespace byte</li>
     * </ul>
     *
     * <p>Contract: returns a non-null {@link Result} ONLY when the range
     * positively holds one strict-valid, UTF-8-valid JSON value (with
     * trailing whitespace only) whose tape layout matches {@code TapeParser}
     * exactly. Returns {@code null} on any decline (pretty-printed,
     * escape-bearing, non-ASCII, numeric/nested-dense heads) OR invalid
     * input so the caller runs scalar {@code TapeParser} (and UTF-8
     * validation in strict mode) for the definitive result or error.</p>
     *
     * @param bytes    the UTF-8 JSON buffer
     * @param start    first non-whitespace byte of the value
     * @param end      one past the last byte of the range
     * @param maxDepth maximum tolerated nesting depth
     * @return built tape result, or {@code null} to fall back to scalar
     */
    Result parse(byte[] bytes, int start, int end, int maxDepth);

    /**
     * Limit-aware variant of {@link #parse(byte[], int, int, int)}.
     *
     * <p>Numeric limits use the {@link ParseOptions} convention: negative
     * values disable the corresponding check. Implementations that cannot
     * enforce the limits must return {@code null} so the caller falls back
     * to the scalar parser (which enforces them). The default implementation
     * is conservative and always declines.</p>
     *
     * @param bytes           the UTF-8 JSON buffer
     * @param start           first non-whitespace byte of the value
     * @param end             one past the last byte of the range
     * @param maxDepth        maximum tolerated nesting depth
     * @param maxNumberLength maximum number token length, or negative for unlimited
     * @param maxNumberScale  maximum absolute exponent/scale, or negative for unlimited
     * @return built tape result, or {@code null} to fall back to scalar
     */
    default Result parse(byte[] bytes, int start, int end, int maxDepth,
                         int maxNumberLength, int maxNumberScale) {
        return null;
    }

    /**
     * Full resource-limit variant of {@link #parse(byte[], int, int, int)}.
     *
     * <p>All limits use negative values to mean unlimited. Implementations
     * that cannot enforce the limits must return {@code null} so the caller
     * falls back to the scalar parser.</p>
     *
     * @param bytes           the UTF-8 JSON buffer
     * @param start           first non-whitespace byte of the value
     * @param end             one past the last byte of the range
     * @param maxDepth        maximum tolerated nesting depth
     * @param maxNumberLength maximum number token length, or negative for unlimited
     * @param maxNumberScale  maximum absolute exponent/scale, or negative for unlimited
     * @param maxStringLength maximum decoded string value length in UTF-8 bytes, or negative for unlimited
     * @param maxKeyLength    maximum decoded object key length in UTF-8 bytes, or negative for unlimited
     * @return built tape result, or {@code null} to fall back to scalar
     */
    default Result parse(byte[] bytes, int start, int end, int maxDepth,
                         int maxNumberLength, int maxNumberScale,
                         int maxStringLength, int maxKeyLength) {
        return null;
    }
}
