package io.hyperfoil.tools.jjq.value;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * Strict, non-blocking, push-fed JSON reader that validates and reports
 * container and key events chunk by chunk without buffering the document
 * (issue #346).
 *
 * <p>Designed for reactive event loops (such as Vert.x or Netty HTTP proxies)
 * that receive multi-megabyte JSON bodies in arbitrary byte chunks and must
 * validate strict RFC 8259 syntax and inspect object keys without blocking or
 * retaining the whole payload in memory.</p>
 *
 * <pre>{@code
 * var reader = JsonChunkReader.strict(ParseOptions.defaults(), new JsonChunkReader.Handler() {
 *     @Override
 *     public void key(int depth, String name) {
 *         if (depth == 1 && !ALLOWED.contains(name)) {
 *             throw new IllegalArgumentException("Disallowed field: " + name);
 *         }
 *     }
 * });
 * for (byte[] chunk : chunks) {
 *     reader.feed(chunk, 0, chunk.length);
 * }
 * reader.end();
 * }</pre>
 *
 * <p><b>Memory bounds:</b> Under {@link ParseOptions.DuplicatePolicy#TRUST_UNIQUE},
 * memory is strictly {@code O(depth + single unfinished key)}—scalar values
 * (including multi-megabyte strings and long numbers) are validated in place
 * with zero buffering. Under the default {@link ParseOptions.DuplicatePolicy#REJECT},
 * decoded key bytes of <em>currently open</em> ancestor objects are retained in
 * a flat primitive stack and rewound immediately on {@code endObject}, so
 * sibling objects never accumulate. {@link ParseOptions.DuplicatePolicy#KEEP_LAST}
 * is not supported because a push reader cannot suppress an earlier key after
 * delivering its event.</p>
 *
 * <p>Not thread-safe; confine each instance to one thread or event-loop
 * context. Call {@link #reset()} to reuse a reader across requests.</p>
 */
public final class JsonChunkReader {

    /**
     * Structural event callback for {@link JsonChunkReader}.
     *
     * <p>{@code depth} is 1-based for the root container (matching
     * {@link ParseOptions#maxDepth()}): a root object reports
     * {@code startObject(1)}, its keys report {@code key(1, name)}, a nested
     * array value reports {@code startArray(2)} / {@code endArray(2)}, and
     * closing the root reports {@code endObject(1)}.</p>
     *
     * <p>Throwing any exception from a callback immediately aborts
     * {@link #feed(byte[], int, int)} and marks the reader failed.</p>
     */
    public interface Handler {
        /** Called when an object opens at 1-based {@code depth}. */
        default void startObject(int depth) {}

        /** Called when an object closes at 1-based {@code depth}. */
        default void endObject(int depth) {}

        /** Called when an array opens at 1-based {@code depth}. */
        default void startArray(int depth) {}

        /** Called when an array closes at 1-based {@code depth}. */
        default void endArray(int depth) {}

        /**
         * Called for each decoded object key at 1-based {@code depth}
         * (invoked by the default {@link #keyBytes} implementation).
         */
        default void key(int depth, String name) {}

        /**
         * Zero-allocation key callback receiving canonical decoded UTF-8 bytes
         * of the key at 1-based {@code depth}. The {@code utf8} slice is valid
         * only for the duration of the call; do not retain references to
         * {@code utf8}. The default implementation decodes a {@link String} and
         * delegates to {@link #key(int, String)}.
         */
        default void keyBytes(int depth, byte[] utf8, int offset, int length) {
            key(depth, new String(utf8, offset, length, StandardCharsets.UTF_8));
        }

        /**
         * Return {@code false} to skip key decoding and callback invocation for
         * objects at 1-based {@code depth}. Under
         * {@link ParseOptions.DuplicatePolicy#REJECT}, duplicate keys are still
         * detected without allocating {@link String}s; under
         * {@link ParseOptions.DuplicatePolicy#TRUST_UNIQUE}, keys at skipped
         * depths are validated in place with zero buffering.
         */
        default boolean inspectKeysAt(int depth) {
            return true;
        }
    }

    private static final Handler NOOP_HANDLER = new Handler() {
        @Override
        public boolean inspectKeysAt(int depth) {
            return false;
        }
    };

    // Parser states
    private static final byte STATE_BOM_OR_VALUE = 0;
    private static final byte STATE_VALUE = 1;
    private static final byte STATE_OBJECT_FIRST_KEY = 2;
    private static final byte STATE_OBJECT_NEXT_KEY = 3;
    private static final byte STATE_OBJECT_COLON = 4;
    private static final byte STATE_OBJECT_COMMA_OR_END = 5;
    private static final byte STATE_ARRAY_FIRST_VALUE = 6;
    private static final byte STATE_ARRAY_COMMA_OR_END = 7;
    private static final byte STATE_STRING_VALUE = 8;
    private static final byte STATE_KEY_SKIP = 9;
    private static final byte STATE_KEY_CAPTURE = 10;
    private static final byte STATE_NUMBER = 11;
    private static final byte STATE_LITERAL = 12;
    private static final byte STATE_AFTER_ROOT = 13;

    // Cross-chunk escape sub-states
    private static final byte ESC_NONE = 0;
    private static final byte ESC_AFTER_BS = 1;
    private static final byte ESC_U4 = 2;
    private static final byte ESC_SURR_BS = 3;
    private static final byte ESC_SURR_U = 4;
    private static final byte ESC_SURR_U4 = 5;

    // Incremental number sub-states
    private static final byte NUM_AFTER_MINUS = 0;
    private static final byte NUM_AFTER_ZERO = 1;
    private static final byte NUM_INT_DIGITS = 2;
    private static final byte NUM_FRAC_FIRST = 3;
    private static final byte NUM_FRAC_DIGITS = 4;
    private static final byte NUM_EXP_SIGN_OR_FIRST = 5;
    private static final byte NUM_EXP_FIRST = 6;
    private static final byte NUM_EXP_DIGITS = 7;

    private static final byte[] TRUE_BYTES = {'t', 'r', 'u', 'e'};
    private static final byte[] FALSE_BYTES = {'f', 'a', 'l', 's', 'e'};
    private static final byte[] NULL_BYTES = {'n', 'u', 'l', 'l'};

    // Mirrors JqValues.NUMBER_EXP_SATURATION
    private static final long NUMBER_EXP_SATURATION = 1_000_000_000_000L;

    // Duplicate-key tracking thresholds (flat primitive stack + per-depth open-addressed index table)
    private static final int DUP_LINEAR_MAX = 12;
    private static final int DUP_CACHE_DEPTHS = 32;
    private static final int DUP_TABLE_MAX_CACHED = 8192;
    private static final int SCRATCH_SHRINK_THRESHOLD = 64 * 1024;
    private static final int MAX_ARRAY_SIZE = Integer.MAX_VALUE - 8;
    private static final long HASH_SEED = JqValues.DUP_HASH_SEED;
    private static final long HASH_MULT = 0x9E3779B97F4A7C15L;

    // Options & handler
    private final Handler handler;
    private final int maxDepth;
    private final int maxNumberLength;
    private final int maxNumberScale;
    private final int maxStringLength;
    private final int maxKeyLength;
    private final long maxRecordSize;
    private final boolean rejectBom;
    private final boolean rejectNul;
    private final boolean checkDuplicates;
    private final boolean loneReplace;

    // Core parser state
    private byte state = STATE_BOM_OR_VALUE;
    private int depth;
    private long[] containerStack = new long[16]; // 1 bit/level: 0=object, 1=array (1024 levels in 128 B)
    private long bytesConsumed;
    private boolean failed;
    private boolean finished;

    // Leading BOM progress (0, 1, or 2 bytes matched)
    private byte bomMatched;
    private long bomStartOffset;

    // Cross-chunk UTF-8 carry (0..3 bytes) + deferred NUL offset when a NUL precedes a split UTF-8 tail
    private final byte[] utf8Pending = new byte[4];
    private int utf8PendingLen;
    private long utf8LeadOffset;
    private long deferredNulOffset = -1;

    // Cross-chunk escape state & decoded string length counter for skipped strings/keys
    private byte escState = ESC_NONE;
    private int escHexCount;
    private int escCodeUnit;
    private int highSurrogate;
    private long activeStrLen;

    // Reusable unfinished key buffer (used only for escaped or chunk-split keys)
    private byte[] keyBuf = new byte[128];
    private int keyBufLen;
    private boolean keyInspectCurrent;
    // Lazy bounded scratch buffer for feeding direct/read-only ByteBuffers in <= 8 KB chunks
    private byte[] directBufferScratch;

    // Cross-chunk literal state
    private byte[] litTarget;
    private int litPos;

    // Cross-chunk number state (zero byte buffering)
    private byte numPhase;
    private int numLen;
    private int numFrac;
    private long numExp;
    private boolean numExpNeg;

    // Exact per-open-object duplicate-key stack (allocated lazily only when DuplicatePolicy.REJECT)
    private byte[] dupKeyBytes;
    private int dupBytePos;
    private int[] dupKeyStarts;
    private long[] dupKeyHashes;
    private int dupKeyCount;
    private int[] dupBaseKeyIdx;
    private int[] dupBaseBytePos;
    private int[][] dupActiveTables;
    private int[][] dupCachedTables;

    private JsonChunkReader(ParseOptions options, Handler handler) {
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(handler, "handler");
        if (options.duplicatePolicy() == ParseOptions.DuplicatePolicy.KEEP_LAST) {
            throw new IllegalArgumentException(
                    "JsonChunkReader does not support DuplicatePolicy.KEEP_LAST; "
                            + "use REJECT (default) or TRUST_UNIQUE");
        }
        this.handler = handler;
        this.maxDepth = options.maxDepth();
        this.maxNumberLength = options.maxNumberLength();
        this.maxNumberScale = options.maxNumberScale();
        this.maxStringLength = options.maxStringLength();
        this.maxKeyLength = options.maxKeyLength();
        this.maxRecordSize = options.maxRecordSize();
        this.rejectBom = options.bomPolicy() == ParseOptions.BomPolicy.REJECT;
        this.rejectNul = options.nulPolicy() == ParseOptions.NulPolicy.REJECT;
        this.checkDuplicates =
                options.duplicatePolicy() == ParseOptions.DuplicatePolicy.REJECT;
        this.loneReplace =
                options.loneSurrogatePolicy() == ParseOptions.LoneSurrogatePolicy.REPLACE;
        if (this.checkDuplicates) {
            initDupState();
        }
    }

    /**
     * Create a strict chunk reader with {@link ParseOptions#defaults()} and
     * the given structural event handler.
     */
    public static JsonChunkReader strict(Handler handler) {
        return new JsonChunkReader(ParseOptions.defaults(), handler);
    }

    /**
     * Create a strict chunk reader with explicit {@link ParseOptions} and
     * structural event handler.
     *
     * @throws IllegalArgumentException if {@code options.duplicatePolicy()} is
     *                                  {@link ParseOptions.DuplicatePolicy#KEEP_LAST}
     */
    public static JsonChunkReader strict(ParseOptions options, Handler handler) {
        return new JsonChunkReader(options, handler);
    }

    /**
     * Create a strict chunk validator with no callbacks (pure non-blocking
     * RFC 8259 / UTF-8 / policy validation).
     *
     * @throws IllegalArgumentException if {@code options.duplicatePolicy()} is
     *                                  {@link ParseOptions.DuplicatePolicy#KEEP_LAST}
     */
    public static JsonChunkReader strictValidator(ParseOptions options) {
        return new JsonChunkReader(options, NOOP_HANDLER);
    }

    private void initDupState() {
        this.dupKeyBytes = new byte[256];
        this.dupKeyStarts = new int[33];
        this.dupKeyHashes = new long[32];
        this.dupBaseKeyIdx = new int[16];
        this.dupBaseBytePos = new int[16];
        this.dupActiveTables = new int[16][];
        this.dupCachedTables = new int[DUP_CACHE_DEPTHS][];
    }

    /**
     * Reset this reader to its initial state so it can validate another
     * document without allocating a new instance. Oversized scratch buffers
     * from unusually large keys or open objects are shrunk back to defaults.
     */
    public void reset() {
        this.state = STATE_BOM_OR_VALUE;
        this.depth = 0;
        this.bytesConsumed = 0;
        this.failed = false;
        this.finished = false;
        this.bomMatched = 0;
        this.bomStartOffset = 0;
        this.utf8PendingLen = 0;
        this.utf8LeadOffset = 0;
        this.deferredNulOffset = -1;
        this.escState = ESC_NONE;
        this.escHexCount = 0;
        this.escCodeUnit = 0;
        this.highSurrogate = 0;
        this.activeStrLen = 0;
        this.keyBufLen = 0;
        if (this.keyBuf.length > SCRATCH_SHRINK_THRESHOLD) {
            this.keyBuf = new byte[128];
        }
        this.keyInspectCurrent = false;
        this.litTarget = null;
        this.litPos = 0;
        this.numPhase = 0;
        this.numLen = 0;
        this.numFrac = 0;
        this.numExp = 0;
        this.numExpNeg = false;
        if (this.checkDuplicates) {
            this.dupBytePos = 0;
            this.dupKeyCount = 0;
            this.dupKeyStarts[0] = 0;
            Arrays.fill(this.dupActiveTables, null);
            if (this.dupKeyBytes.length > SCRATCH_SHRINK_THRESHOLD) {
                this.dupKeyBytes = new byte[256];
            }
            if (this.dupKeyHashes.length > 1024) {
                this.dupKeyHashes = new long[32];
                this.dupKeyStarts = new int[33];
            }
        }
    }

    /** Convenience overload for {@link #feed(byte[], int, int)} over the entire array. */
    public void feed(byte[] chunk) {
        Objects.requireNonNull(chunk, "chunk");
        feed(chunk, 0, chunk.length);
    }

    /**
     * Feed the remaining bytes of a {@link ByteBuffer} ({@code position()} to
     * {@code limit()}) into the reader and advance its position to its limit.
     * Writable heap-backed buffers are processed zero-copy; direct and read-only
     * buffers are streamed in bounded 8 KB scratch chunks without copying the
     * whole buffer into the heap.
     *
     * @param chunk input buffer
     * @throws IllegalArgumentException if the bytes violate strict JSON, UTF-8,
     *                                  or configured {@link ParseOptions}
     * @throws IllegalStateException    if this reader has already ended or failed
     */
    public void feed(ByteBuffer chunk) {
        Objects.requireNonNull(chunk, "chunk");
        if (failed) {
            throw new IllegalStateException("JsonChunkReader has failed; call reset() before reusing");
        }
        if (finished) {
            throw new IllegalStateException("JsonChunkReader has already ended; call reset() before reusing");
        }
        int rem = chunk.remaining();
        if (rem == 0) {
            return;
        }
        if (chunk.hasArray() && !chunk.isReadOnly()) {
            int pos = chunk.position();
            int arrayOff = chunk.arrayOffset() + pos;
            feed(chunk.array(), arrayOff, rem);
            chunk.position(pos + rem);
            return;
        }
        if (maxRecordSize >= 0 && rem > maxRecordSize - bytesConsumed) {
            failed = true;
            throw errorAt(maxRecordSize, "Record size exceeds maximum " + maxRecordSize);
        }
        byte[] scratch = directBufferScratch;
        if (scratch == null || (scratch.length < 8192 && rem > scratch.length)) {
            scratch = new byte[Math.min(8192, rem)];
            directBufferScratch = scratch;
        }
        while (chunk.hasRemaining()) {
            int n = Math.min(scratch.length, chunk.remaining());
            chunk.get(scratch, 0, n);
            feed(scratch, 0, n);
        }
    }

    /**
     * Feed the next slice of UTF-8 JSON bytes into the reader. Chunks may be
     * split at any byte boundary, including inside multi-byte UTF-8 sequences,
     * {@code \\uXXXX} escapes, surrogate pairs, numbers, literals, or a leading
     * UTF-8 BOM.
     *
     * @param chunk  input buffer
     * @param offset start offset in {@code chunk}
     * @param length number of bytes to process
     * @throws IllegalArgumentException if the bytes violate strict JSON, UTF-8,
     *                                  or configured {@link ParseOptions}
     * @throws IllegalStateException    if this reader has already ended or failed
     */
    public void feed(byte[] chunk, int offset, int length) {
        Objects.requireNonNull(chunk, "chunk");
        Objects.checkFromIndexSize(offset, length, chunk.length);
        if (failed) {
            throw new IllegalStateException("JsonChunkReader has failed; call reset() before reusing");
        }
        if (finished) {
            throw new IllegalStateException("JsonChunkReader has already ended; call reset() before reusing");
        }
        if (length == 0) {
            return;
        }
        if (maxRecordSize >= 0 && length > maxRecordSize - bytesConsumed) {
            failed = true;
            throw errorAt(maxRecordSize, "Record size exceeds maximum " + maxRecordSize);
        }
        try {
            validateChunkUtf8(chunk, offset, length);
            processChunk(chunk, offset, offset + length);
            bytesConsumed += length;
        } catch (Throwable t) {
            failed = true;
            throw t;
        }
    }

    /**
     * Signal end of input and verify that a complete, strict JSON document was
     * received (rejecting empty/whitespace-only input, truncated UTF-8,
     * incomplete numbers, unclosed strings/containers, or pending escapes).
     *
     * @throws IllegalArgumentException if the document is empty or incomplete
     * @throws IllegalStateException    if this reader has already ended or failed
     */
    public void end() {
        if (failed) {
            throw new IllegalStateException("JsonChunkReader has failed; call reset() before reusing");
        }
        if (finished) {
            throw new IllegalStateException("JsonChunkReader has already ended; call reset() before reusing");
        }
        try {
            if (utf8PendingLen > 0) {
                throw errorAt(utf8LeadOffset, "Invalid UTF-8: truncated sequence at EOF");
            }
            if (deferredNulOffset >= 0) {
                throw errorAt(deferredNulOffset, "NUL byte rejected");
            }
            if (state == STATE_NUMBER) {
                finishNumber(bytesConsumed);
            }
            if (state == STATE_BOM_OR_VALUE) {
                throw errorAt(bytesConsumed, "Unexpected end of input: expected a JSON value");
            }
            if (state != STATE_AFTER_ROOT || depth != 0) {
                throw errorAt(bytesConsumed, "Unexpected end of input: incomplete JSON document");
            }
            finished = true;
        } catch (Throwable t) {
            failed = true;
            throw t;
        }
    }

    // =========================================================================
    //  Per-chunk 32-byte SWAR UTF-8 + NUL validation with 0..3 byte carry
    // =========================================================================

    private void validateChunkUtf8(byte[] chunk, int offset, int length) {
        int end = offset + length;
        int start = offset;
        if (utf8PendingLen > 0) {
            int expected = Utf8.expectedSequenceLength(utf8Pending[0]);
            int need = Math.min(expected - utf8PendingLen, length);
            System.arraycopy(chunk, offset, utf8Pending, utf8PendingLen, need);
            utf8PendingLen += need;
            if (utf8PendingLen < expected) {
                if (!Utf8.isTruncatedPrefix(utf8Pending, 0, utf8PendingLen)) {
                    throw errorAt(utf8LeadOffset, "Invalid UTF-8 byte sequence");
                }
                return;
            }
            if (Utf8.sequenceEnd(utf8Pending, 0, expected) != expected) {
                throw errorAt(utf8LeadOffset, "Invalid UTF-8 byte sequence");
            }
            utf8PendingLen = 0;
            start = offset + need;
            if (deferredNulOffset >= 0) {
                // Verify remaining bytes in this chunk for earlier UTF-8 errors before reporting NUL
                int bad = Utf8.validate(chunk, start, end - start);
                if (bad >= 0 && !(end - bad <= 3 && Utf8.isTruncatedPrefix(chunk, bad, end))) {
                    throw errorAt(bytesConsumed + (bad - offset), "Invalid UTF-8 byte sequence");
                }
                throw errorAt(deferredNulOffset, "NUL byte rejected");
            }
            if (start >= end) {
                return;
            }
        }
        int remLen = end - start;
        if (rejectNul) {
            int res = Utf8.validateNoNul(chunk, start, remLen);
            if (res == -1) return;
            if (res <= -2) {
                int nulPos = -res - 2;
                throw errorAt(bytesConsumed + (nulPos - offset), "NUL byte rejected");
            }
            if (end - res <= 3 && Utf8.isTruncatedPrefix(chunk, res, end)) {
                int nulPos = SwarUtil.findZeroByte(chunk, start, res);
                if (nulPos >= 0) {
                    deferredNulOffset = bytesConsumed + (nulPos - offset);
                }
                utf8PendingLen = end - res;
                System.arraycopy(chunk, res, utf8Pending, 0, utf8PendingLen);
                utf8LeadOffset = bytesConsumed + (res - offset);
                return;
            }
            throw errorAt(bytesConsumed + (res - offset), "Invalid UTF-8 byte sequence");
        } else {
            int bad = Utf8.validate(chunk, start, remLen);
            if (bad < 0) return;
            if (end - bad <= 3 && Utf8.isTruncatedPrefix(chunk, bad, end)) {
                utf8PendingLen = end - bad;
                System.arraycopy(chunk, bad, utf8Pending, 0, utf8PendingLen);
                utf8LeadOffset = bytesConsumed + (bad - offset);
                return;
            }
            throw errorAt(bytesConsumed + (bad - offset), "Invalid UTF-8 byte sequence");
        }
    }

    // =========================================================================
    //  Main chunk state machine
    // =========================================================================

    private void processChunk(byte[] chunk, int offset, int end) {
        JsonStringValidateKernel kernel = StrictByteValidator.activeStringKernel();
        int p = offset;
        while (p < end) {
            switch (state) {
                case STATE_STRING_VALUE -> {
                    p = scanStringSkip(chunk, p, end, offset, false, kernel);
                    if (p < 0) return; // chunk ended inside string value
                    finishValue();
                }
                case STATE_KEY_SKIP -> {
                    p = scanStringSkip(chunk, p, end, offset, true, kernel);
                    if (p < 0) return; // chunk ended inside skipped key
                    state = STATE_OBJECT_COLON;
                }
                case STATE_KEY_CAPTURE -> {
                    p = scanKeyCapture(chunk, p, end, offset);
                    if (p < 0) return; // chunk ended inside captured key
                    deliverKey(keyBuf, 0, keyBufLen, offset, p - 1);
                    keyBufLen = 0;
                    state = STATE_OBJECT_COLON;
                }
                case STATE_VALUE -> {
                    p = skipWs(chunk, p, end);
                    if (p >= end) return;
                    p = dispatchValue(chunk, p, end, offset, kernel);
                }
                case STATE_OBJECT_FIRST_KEY -> {
                    p = skipWs(chunk, p, end);
                    if (p >= end) return;
                    byte b = chunk[p];
                    if (b == '}') {
                        p++;
                        popObject();
                        finishValue();
                    } else if (b == '"') {
                        p = beginKey(chunk, p, end, offset, kernel);
                    } else {
                        throw errorAt(offset, p, "Expected object key or '}'");
                    }
                }
                case STATE_OBJECT_NEXT_KEY -> {
                    p = skipWs(chunk, p, end);
                    if (p >= end) return;
                    if (chunk[p] == '"') {
                        p = beginKey(chunk, p, end, offset, kernel);
                    } else {
                        throw errorAt(offset, p, "Expected object key");
                    }
                }
                case STATE_OBJECT_COLON -> {
                    p = skipWs(chunk, p, end);
                    if (p >= end) return;
                    if (chunk[p] != ':') {
                        throw errorAt(offset, p, "Expected ':' after object key");
                    }
                    p++;
                    state = STATE_VALUE;
                }
                case STATE_OBJECT_COMMA_OR_END -> {
                    p = skipWs(chunk, p, end);
                    if (p >= end) return;
                    byte b = chunk[p];
                    if (b == ',') {
                        p++;
                        state = STATE_OBJECT_NEXT_KEY;
                    } else if (b == '}') {
                        p++;
                        popObject();
                        finishValue();
                    } else {
                        throw errorAt(offset, p, "Expected ',' or '}' in object");
                    }
                }
                case STATE_ARRAY_FIRST_VALUE -> {
                    p = skipWs(chunk, p, end);
                    if (p >= end) return;
                    if (chunk[p] == ']') {
                        p++;
                        popArray();
                        finishValue();
                    } else {
                        state = STATE_VALUE;
                    }
                }
                case STATE_ARRAY_COMMA_OR_END -> {
                    p = skipWs(chunk, p, end);
                    if (p >= end) return;
                    byte b = chunk[p];
                    if (b == ',') {
                        p++;
                        state = STATE_VALUE;
                    } else if (b == ']') {
                        p++;
                        popArray();
                        finishValue();
                    } else {
                        throw errorAt(offset, p, "Expected ',' or ']' in array");
                    }
                }
                case STATE_NUMBER -> {
                    p = stepNumber(chunk, p, end, offset);
                    if (p < 0) return; // chunk ended inside number
                    finishValue();
                }
                case STATE_LITERAL -> {
                    p = stepLiteral(chunk, p, end, offset);
                    if (p < 0) return; // chunk ended inside literal
                    finishValue();
                }
                case STATE_BOM_OR_VALUE -> {
                    if (bomMatched == 0) {
                        p = skipWs(chunk, p, end);
                        if (p >= end) return;
                        if ((chunk[p] & 0xFF) == 0xEF) {
                            bomStartOffset = bytesConsumed + (p - offset);
                            bomMatched = 1;
                            p++;
                            continue;
                        }
                        state = STATE_VALUE;
                    } else if (bomMatched == 1) {
                        if ((chunk[p] & 0xFF) != 0xBB) {
                            throw errorAt(offset, p, "Unexpected token");
                        }
                        bomMatched = 2;
                        p++;
                    } else {
                        if ((chunk[p] & 0xFF) != 0xBF) {
                            throw errorAt(offset, p, "Unexpected token");
                        }
                        p++;
                        bomMatched = 0;
                        if (rejectBom) {
                            throw errorAt(bomStartOffset, "Byte-order mark (BOM) rejected");
                        }
                        state = STATE_VALUE;
                    }
                }
                case STATE_AFTER_ROOT -> {
                    p = skipWs(chunk, p, end);
                    if (p >= end) return;
                    throw errorAt(offset, p, "Unexpected trailing content after JSON value");
                }
                default -> throw new IllegalStateException("Unexpected parser state: " + state);
            }
        }
    }

    private int dispatchValue(byte[] chunk, int p, int end, int baseOff,
                              JsonStringValidateKernel kernel) {
        byte b = chunk[p];
        switch (b) {
            case '"' -> {
                activeStrLen = 0;
                int next = scanStringSkip(chunk, p + 1, end, baseOff, false, kernel);
                if (next < 0) {
                    state = STATE_STRING_VALUE;
                    return end;
                }
                finishValue();
                return next;
            }
            case '{' -> {
                pushObject(baseOff, p);
                state = STATE_OBJECT_FIRST_KEY;
                return p + 1;
            }
            case '[' -> {
                pushArray(baseOff, p);
                state = STATE_ARRAY_FIRST_VALUE;
                return p + 1;
            }
            case 't' -> {
                if (p + 4 <= end) {
                    if (SwarUtil.loadInt(chunk, p) != SwarUtil.TRUE_INT) {
                        throw errorAt(baseOff, p, "Invalid literal");
                    }
                    finishValue();
                    return p + 4;
                }
                litTarget = TRUE_BYTES;
                litPos = 1;
                state = STATE_LITERAL;
                return p + 1;
            }
            case 'f' -> {
                if (p + 5 <= end) {
                    if (SwarUtil.loadInt(chunk, p + 1) != SwarUtil.ALSE_INT) {
                        throw errorAt(baseOff, p, "Invalid literal");
                    }
                    finishValue();
                    return p + 5;
                }
                litTarget = FALSE_BYTES;
                litPos = 1;
                state = STATE_LITERAL;
                return p + 1;
            }
            case 'n' -> {
                if (p + 4 <= end) {
                    if (SwarUtil.loadInt(chunk, p) != SwarUtil.NULL_INT) {
                        throw errorAt(baseOff, p, "Invalid literal");
                    }
                    finishValue();
                    return p + 4;
                }
                litTarget = NULL_BYTES;
                litPos = 1;
                state = STATE_LITERAL;
                return p + 1;
            }
            default -> {
                if (b == '-' || (b >= '0' && b <= '9')) {
                    return beginNumber(chunk, p, end, baseOff);
                }
                throw errorAt(baseOff, p, "Unexpected token");
            }
        }
    }

    // =========================================================================
    //  Container stack & transitions
    // =========================================================================

    private void pushObject(int baseOff, int p) {
        int nextDepth = depth + 1;
        if (nextDepth > maxDepth) {
            throw errorAt(baseOff, p, "Exceeds depth limit for parsing");
        }
        setContainerBit(depth, false);
        depth = nextDepth;
        if (checkDuplicates) {
            pushDupFrame(nextDepth);
        }
        handler.startObject(nextDepth);
    }

    private void popObject() {
        int d = depth;
        if (checkDuplicates) {
            popDupFrame(d);
        }
        handler.endObject(d);
        depth = d - 1;
    }

    private void pushArray(int baseOff, int p) {
        int nextDepth = depth + 1;
        if (nextDepth > maxDepth) {
            throw errorAt(baseOff, p, "Exceeds depth limit for parsing");
        }
        setContainerBit(depth, true);
        depth = nextDepth;
        handler.startArray(nextDepth);
    }

    private void popArray() {
        int d = depth;
        handler.endArray(d);
        depth = d - 1;
    }

    private void setContainerBit(int idx, boolean isArray) {
        int word = idx >>> 6;
        if (word >= containerStack.length) {
            containerStack = Arrays.copyOf(containerStack, Math.max(word + 1, containerStack.length << 1));
        }
        long mask = 1L << (idx & 63);
        if (isArray) {
            containerStack[word] |= mask;
        } else {
            containerStack[word] &= ~mask;
        }
    }

    private boolean isTopArray() {
        int idx = depth - 1;
        return (containerStack[idx >>> 6] & (1L << (idx & 63))) != 0;
    }

    private void finishValue() {
        if (depth == 0) {
            state = STATE_AFTER_ROOT;
        } else {
            state = isTopArray() ? STATE_ARRAY_COMMA_OR_END : STATE_OBJECT_COMMA_OR_END;
        }
    }

    // =========================================================================
    //  SWAR string-value & skipped-key validation (with #343 escape bursts)
    // =========================================================================

    /**
     * Validate string bytes starting at {@code p} (after opening quote).
     * Returns index just past closing quote, or {@code -1} if {@code end} is
     * reached mid-string.
     */
    private int scanStringSkip(byte[] chunk, int p, int end, int baseOff,
                               boolean isKey, JsonStringValidateKernel kernel) {
        int maxLen = isKey ? maxKeyLength : maxStringLength;
        if (escState != ESC_NONE) {
            p = stepEscape(chunk, p, end, baseOff, false, isKey);
            if (p < 0) return -1;
        } else if (kernel != null && end - p >= 32) {
            int fast = kernel.findQuoteOrBackslash(chunk, p, end);
            if (fast >= 0) {
                addStringSkipLen((fast - 1) - p, maxLen, isKey, baseOff, fast - 1);
                return fast;
            }
            if (fast == Integer.MIN_VALUE) {
                addStringSkipLen(end - p, maxLen, isKey, baseOff, end);
                return -1;
            }
            // Jump directly to the first backslash without re-scanning the clean prefix.
            int bsPos = ~fast;
            addStringSkipLen(bsPos - p, maxLen, isKey, baseOff, bsPos);
            p = bsPos;
        }

        if (p < end) {
            Objects.checkFromToIndex(p, end, chunk.length);
        }
        int runStart = p;
        int limit16 = end - 16;
        int limit8 = end - 8;
        int streak = 0;
        while (p <= limit16) {
            long w0 = SwarUtil.loadLong(chunk, p);
            long q0 = SwarUtil.applyPattern(w0, SwarUtil.QUOTE_PATTERN);
            long b0 = SwarUtil.applyPattern(w0, SwarUtil.BACKSLASH_PATTERN);
            long h0 = q0 | b0;
            long w1 = SwarUtil.loadLong(chunk, p + 8);
            long q1 = SwarUtil.applyPattern(w1, SwarUtil.QUOTE_PATTERN);
            long b1 = SwarUtil.applyPattern(w1, SwarUtil.BACKSLASH_PATTERN);
            long h1 = q1 | b1;
            if ((h0 | h1) == 0) {
                p += 16;
                streak = 0;
                continue;
            }
            if (h0 != 0) {
                p += SwarUtil.getIndex(h0);
                if ((b0 & (h0 & -h0)) == 0) {
                    addStringSkipLen(p - runStart, maxLen, isKey, baseOff, p);
                    return p + 1;
                }
            } else {
                p += 8 + SwarUtil.getIndex(h1);
                if ((b1 & (h1 & -h1)) == 0) {
                    addStringSkipLen(p - runStart, maxLen, isKey, baseOff, p);
                    return p + 1;
                }
            }
            addStringSkipLen(p - runStart, maxLen, isKey, baseOff, p);
            p = handleInlineSkipEscape(chunk, p + 1, end, baseOff, isKey);
            if (p < 0) return -1;
            runStart = p;
            if (++streak >= 8) {
                int burstEnd = Math.min(p + 256, end);
                while (p < burstEnd) {
                    byte b = chunk[p];
                    if (b == '"') {
                        addStringSkipLen(p - runStart, maxLen, isKey, baseOff, p);
                        return p + 1;
                    }
                    if (b == '\\') {
                        addStringSkipLen(p - runStart, maxLen, isKey, baseOff, p);
                        p = handleInlineSkipEscape(chunk, p + 1, end, baseOff, isKey);
                        if (p < 0) return -1;
                        runStart = p;
                        if (p >= burstEnd) break;
                        continue;
                    }
                    p++;
                }
                streak = 0;
            }
        }
        while (p <= limit8) {
            long word = SwarUtil.loadLong(chunk, p);
            long quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
            long bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
            long hit = quoteHits | bsHits;
            if (hit == 0) {
                p += 8;
                continue;
            }
            p += SwarUtil.getIndex(hit);
            if ((bsHits & (hit & -hit)) == 0) {
                addStringSkipLen(p - runStart, maxLen, isKey, baseOff, p);
                return p + 1;
            }
            addStringSkipLen(p - runStart, maxLen, isKey, baseOff, p);
            p = handleInlineSkipEscape(chunk, p + 1, end, baseOff, isKey);
            if (p < 0) return -1;
            runStart = p;
        }
        while (p < end) {
            byte b = chunk[p];
            if (b == '"') {
                addStringSkipLen(p - runStart, maxLen, isKey, baseOff, p);
                return p + 1;
            }
            if (b == '\\') {
                addStringSkipLen(p - runStart, maxLen, isKey, baseOff, p);
                p = handleInlineSkipEscape(chunk, p + 1, end, baseOff, isKey);
                if (p < 0) return -1;
                runStart = p;
                continue;
            }
            p++;
        }
        addStringSkipLen(end - runStart, maxLen, isKey, baseOff, end);
        return -1;
    }

    private void addStringSkipLen(int delta, int maxLen, boolean isKey, int baseOff, int p) {
        long next = activeStrLen + delta;
        if (next > maxLen) {
            throw errorAt(baseOff, p,
                    (isKey ? "Object key length exceeds maximum " : "String length exceeds maximum ")
                            + maxLen);
        }
        activeStrLen = next;
    }

    private static int utf8CharLen(int cp) {
        if (cp <= 0x7F) return 1;
        if (cp <= 0x7FF) return 2;
        if (cp <= 0xFFFF) return 3;
        return 4;
    }

    /**
     * Validate escape whose code character is at {@code p} (backslash at {@code p - 1})
     * when skipping string bytes. Returns next scan offset, or {@code -1} when
     * the chunk ends mid-escape (with {@link #escState} populated).
     */
    private int handleInlineSkipEscape(byte[] chunk, int p, int end, int baseOff, boolean isKey) {
        if (p >= end) {
            escState = ESC_AFTER_BS;
            return -1;
        }
        int maxLen = isKey ? maxKeyLength : maxStringLength;
        int e = chunk[p] & 0xFF;
        switch (e) {
            case '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> {
                addStringSkipLen(1, maxLen, isKey, baseOff, p);
                return p + 1;
            }
            case 'u' -> {
                if (p + 5 <= end) {
                    int unit = HexNibbles.hex4(chunk, p + 1);
                    if (unit < 0) {
                        throw errorAt(baseOff, p + 1, "Invalid unicode escape");
                    }
                    if (unit < 0xD800 || unit > 0xDFFF) {
                        addStringSkipLen(utf8CharLen(unit), maxLen, isKey, baseOff, p + 4);
                        return p + 5;
                    }
                    if (unit <= 0xDBFF) {
                        if (p + 11 <= end) {
                            if (chunk[p + 5] == '\\' && chunk[p + 6] == 'u') {
                                int low = HexNibbles.hex4(chunk, p + 7);
                                if (low >= 0xDC00 && low <= 0xDFFF) {
                                    addStringSkipLen(4, maxLen, isKey, baseOff, p + 10);
                                    return p + 11;
                                }
                            }
                            if (!loneReplace) {
                                throw errorAt(baseOff, p - 1, "Unpaired high surrogate escape");
                            }
                            // Leave p + 5 intact so a following \\uD83D\\uDE00 pair still parses
                            addStringSkipLen(3, maxLen, isKey, baseOff, p + 4);
                            return p + 5;
                        }
                        highSurrogate = unit;
                        escState = ESC_SURR_BS;
                        return stepEscape(chunk, p + 5, end, baseOff, false, isKey);
                    }
                    if (!loneReplace) {
                        throw errorAt(baseOff, p - 1, "Unpaired low surrogate escape");
                    }
                    addStringSkipLen(3, maxLen, isKey, baseOff, p + 4);
                    return p + 5;
                }
                escState = ESC_U4;
                escHexCount = 0;
                escCodeUnit = 0;
                return stepEscape(chunk, p + 1, end, baseOff, false, isKey);
            }
            default -> throw errorAt(baseOff, p, "Invalid escape character");
        }
    }

    // =========================================================================
    //  Object key scanning & decoding (zero-copy fast path for clean keys)
    // =========================================================================

    private int beginKey(byte[] chunk, int p, int end, int baseOff,
                         JsonStringValidateKernel kernel) {
        boolean inspect = handler.inspectKeysAt(depth);
        if (!inspect && !checkDuplicates) {
            activeStrLen = 0;
            int next = scanStringSkip(chunk, p + 1, end, baseOff, true, kernel);
            if (next < 0) {
                state = STATE_KEY_SKIP;
                return end;
            }
            state = STATE_OBJECT_COLON;
            return next;
        }
        keyInspectCurrent = inspect;
        int start = p + 1;
        int q = start;
        while (q + 8 <= end) {
            long word = SwarUtil.loadLong(chunk, q);
            long quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
            long bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
            long hit = quoteHits | bsHits;
            if (hit != 0) {
                q += SwarUtil.getIndex(hit);
                if ((bsHits & (hit & -hit)) == 0) {
                    int keyLen = q - start;
                    if (keyLen > maxKeyLength) {
                        throw errorAt(baseOff, q,
                                "Object key length " + keyLen + " exceeds maximum " + maxKeyLength);
                    }
                    deliverKey(chunk, start, keyLen, baseOff, q);
                    state = STATE_OBJECT_COLON;
                    return q + 1;
                }
                // Escaped key: copy clean prefix into keyBuf and continue in capture mode
                keyBufLen = 0;
                appendKeyBytes(chunk, start, q - start, baseOff, q);
                state = STATE_KEY_CAPTURE;
                int afterEsc = handleInlineCaptureEscape(chunk, q + 1, end, baseOff);
                if (afterEsc < 0) return end;
                int done = scanKeyCapture(chunk, afterEsc, end, baseOff);
                if (done < 0) return end;
                deliverKey(keyBuf, 0, keyBufLen, baseOff, done - 1);
                keyBufLen = 0;
                state = STATE_OBJECT_COLON;
                return done;
            }
            q += 8;
        }
        while (q < end) {
            byte b = chunk[q];
            if (b == '"') {
                int keyLen = q - start;
                if (keyLen > maxKeyLength) {
                    throw errorAt(baseOff, q,
                            "Object key length " + keyLen + " exceeds maximum " + maxKeyLength);
                }
                deliverKey(chunk, start, keyLen, baseOff, q);
                state = STATE_OBJECT_COLON;
                return q + 1;
            }
            if (b == '\\') {
                keyBufLen = 0;
                appendKeyBytes(chunk, start, q - start, baseOff, q);
                state = STATE_KEY_CAPTURE;
                int afterEsc = handleInlineCaptureEscape(chunk, q + 1, end, baseOff);
                if (afterEsc < 0) return end;
                int done = scanKeyCapture(chunk, afterEsc, end, baseOff);
                if (done < 0) return end;
                deliverKey(keyBuf, 0, keyBufLen, baseOff, done - 1);
                keyBufLen = 0;
                state = STATE_OBJECT_COLON;
                return done;
            }
            q++;
        }
        // Key split across chunk boundary: copy prefix into keyBuf
        keyBufLen = 0;
        appendKeyBytes(chunk, start, end - start, baseOff, end);
        state = STATE_KEY_CAPTURE;
        return end;
    }

    private int scanKeyCapture(byte[] chunk, int p, int end, int baseOff) {
        if (escState != ESC_NONE) {
            p = stepEscape(chunk, p, end, baseOff, true, true);
            if (p < 0) return -1;
        }
        int runStart = p;
        while (p + 8 <= end) {
            long word = SwarUtil.loadLong(chunk, p);
            long quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
            long bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
            long hit = quoteHits | bsHits;
            if (hit == 0) {
                p += 8;
                continue;
            }
            p += SwarUtil.getIndex(hit);
            if (p > runStart) {
                appendKeyBytes(chunk, runStart, p - runStart, baseOff, p);
            }
            if ((bsHits & (hit & -hit)) == 0) {
                return p + 1;
            }
            p = handleInlineCaptureEscape(chunk, p + 1, end, baseOff);
            if (p < 0) return -1;
            runStart = p;
        }
        while (p < end) {
            byte b = chunk[p];
            if (b == '"') {
                if (p > runStart) appendKeyBytes(chunk, runStart, p - runStart, baseOff, p);
                return p + 1;
            }
            if (b == '\\') {
                if (p > runStart) appendKeyBytes(chunk, runStart, p - runStart, baseOff, p);
                p = handleInlineCaptureEscape(chunk, p + 1, end, baseOff);
                if (p < 0) return -1;
                runStart = p;
                continue;
            }
            p++;
        }
        if (end > runStart) {
            appendKeyBytes(chunk, runStart, end - runStart, baseOff, end);
        }
        return -1;
    }

    private int handleInlineCaptureEscape(byte[] chunk, int p, int end, int baseOff) {
        if (p >= end) {
            escState = ESC_AFTER_BS;
            return -1;
        }
        int e = chunk[p] & 0xFF;
        switch (e) {
            case '"' -> { appendKeyByte((byte) '"', baseOff, p); return p + 1; }
            case '\\' -> { appendKeyByte((byte) '\\', baseOff, p); return p + 1; }
            case '/' -> { appendKeyByte((byte) '/', baseOff, p); return p + 1; }
            case 'b' -> { appendKeyByte((byte) '\b', baseOff, p); return p + 1; }
            case 'f' -> { appendKeyByte((byte) '\f', baseOff, p); return p + 1; }
            case 'n' -> { appendKeyByte((byte) '\n', baseOff, p); return p + 1; }
            case 'r' -> { appendKeyByte((byte) '\r', baseOff, p); return p + 1; }
            case 't' -> { appendKeyByte((byte) '\t', baseOff, p); return p + 1; }
            case 'u' -> {
                if (p + 5 <= end) {
                    int unit = HexNibbles.hex4(chunk, p + 1);
                    if (unit < 0) {
                        throw errorAt(baseOff, p + 1, "Invalid unicode escape");
                    }
                    if (unit < 0xD800 || unit > 0xDFFF) {
                        appendKeyCodePoint(unit, baseOff, p + 4);
                        return p + 5;
                    }
                    if (unit <= 0xDBFF) {
                        if (p + 11 <= end) {
                            if (chunk[p + 5] == '\\' && chunk[p + 6] == 'u') {
                                int low = HexNibbles.hex4(chunk, p + 7);
                                if (low >= 0xDC00 && low <= 0xDFFF) {
                                    int cp = 0x10000 + ((unit - 0xD800) << 10) + (low - 0xDC00);
                                    appendKeyCodePoint(cp, baseOff, p + 10);
                                    return p + 11;
                                }
                            }
                            if (!loneReplace) {
                                throw errorAt(baseOff, p - 1, "Unpaired high surrogate escape");
                            }
                            appendKeyCodePoint(0xFFFD, baseOff, p + 4);
                            return p + 5;
                        }
                        highSurrogate = unit;
                        escState = ESC_SURR_BS;
                        return stepEscape(chunk, p + 5, end, baseOff, true, true);
                    }
                    if (!loneReplace) {
                        throw errorAt(baseOff, p - 1, "Unpaired low surrogate escape");
                    }
                    appendKeyCodePoint(0xFFFD, baseOff, p + 4);
                    return p + 5;
                }
                escState = ESC_U4;
                escHexCount = 0;
                escCodeUnit = 0;
                return stepEscape(chunk, p + 1, end, baseOff, true, true);
            }
            default -> throw errorAt(baseOff, p, "Invalid escape character");
        }
    }

    /**
     * Cross-chunk escape state machine. Only invoked when an escape sequence or
     * surrogate pair straddles a chunk boundary. Returns the resume index inside
     * {@code chunk} once {@link #escState} reaches {@link #ESC_NONE}, or
     * {@code -1} if {@code end} is reached first.
     */
    private int stepEscape(byte[] chunk, int p, int end, int baseOff, boolean capture, boolean isKey) {
        int maxLen = isKey ? maxKeyLength : maxStringLength;
        while (escState != ESC_NONE) {
            if (p >= end) return -1;
            byte b = chunk[p];
            switch (escState) {
                case ESC_AFTER_BS -> {
                    p++;
                    switch (b) {
                        case '"' -> { if (capture) appendKeyByte((byte) '"', baseOff, p - 1); else addStringSkipLen(1, maxLen, isKey, baseOff, p - 1); escState = ESC_NONE; }
                        case '\\' -> { if (capture) appendKeyByte((byte) '\\', baseOff, p - 1); else addStringSkipLen(1, maxLen, isKey, baseOff, p - 1); escState = ESC_NONE; }
                        case '/' -> { if (capture) appendKeyByte((byte) '/', baseOff, p - 1); else addStringSkipLen(1, maxLen, isKey, baseOff, p - 1); escState = ESC_NONE; }
                        case 'b' -> { if (capture) appendKeyByte((byte) '\b', baseOff, p - 1); else addStringSkipLen(1, maxLen, isKey, baseOff, p - 1); escState = ESC_NONE; }
                        case 'f' -> { if (capture) appendKeyByte((byte) '\f', baseOff, p - 1); else addStringSkipLen(1, maxLen, isKey, baseOff, p - 1); escState = ESC_NONE; }
                        case 'n' -> { if (capture) appendKeyByte((byte) '\n', baseOff, p - 1); else addStringSkipLen(1, maxLen, isKey, baseOff, p - 1); escState = ESC_NONE; }
                        case 'r' -> { if (capture) appendKeyByte((byte) '\r', baseOff, p - 1); else addStringSkipLen(1, maxLen, isKey, baseOff, p - 1); escState = ESC_NONE; }
                        case 't' -> { if (capture) appendKeyByte((byte) '\t', baseOff, p - 1); else addStringSkipLen(1, maxLen, isKey, baseOff, p - 1); escState = ESC_NONE; }
                        case 'u' -> { escState = ESC_U4; escHexCount = 0; escCodeUnit = 0; }
                        default -> throw errorAt(baseOff, p - 1, "Invalid escape character");
                    }
                }
                case ESC_U4 -> {
                    int nib = HexNibbles.nibble(b);
                    if (nib < 0) {
                        throw errorAt(baseOff, p, "Invalid unicode escape");
                    }
                    escCodeUnit = (escCodeUnit << 4) | nib;
                    p++;
                    if (++escHexCount == 4) {
                        int unit = escCodeUnit;
                        if (unit >= 0xD800 && unit <= 0xDBFF) {
                            highSurrogate = unit;
                            escState = ESC_SURR_BS;
                        } else if (unit >= 0xDC00 && unit <= 0xDFFF) {
                            if (!loneReplace) {
                                throw errorAt(baseOff, p - 1, "Unpaired low surrogate escape");
                            }
                            if (capture) appendKeyCodePoint(0xFFFD, baseOff, p - 1);
                            else addStringSkipLen(3, maxLen, isKey, baseOff, p - 1);
                            escState = ESC_NONE;
                        } else {
                            if (capture) appendKeyCodePoint(unit, baseOff, p - 1);
                            else addStringSkipLen(utf8CharLen(unit), maxLen, isKey, baseOff, p - 1);
                            escState = ESC_NONE;
                        }
                    }
                }
                case ESC_SURR_BS -> {
                    if (b == '\\') {
                        p++;
                        escState = ESC_SURR_U;
                    } else {
                        if (!loneReplace) {
                            throw errorAt(baseOff, p, "Unpaired high surrogate escape");
                        }
                        if (capture) appendKeyCodePoint(0xFFFD, baseOff, p);
                        else addStringSkipLen(3, maxLen, isKey, baseOff, p);
                        escState = ESC_NONE;
                        // Do not consume b: let the string scanner handle it (may be closing '"')
                    }
                }
                case ESC_SURR_U -> {
                    if (b == 'u') {
                        p++;
                        escState = ESC_SURR_U4;
                        escHexCount = 0;
                        escCodeUnit = 0;
                    } else {
                        if (!loneReplace) {
                            throw errorAt(baseOff, p, "Unpaired high surrogate escape");
                        }
                        if (capture) appendKeyCodePoint(0xFFFD, baseOff, p);
                        else addStringSkipLen(3, maxLen, isKey, baseOff, p);
                        // Re-interpret b as the character after '\'
                        escState = ESC_AFTER_BS;
                    }
                }
                case ESC_SURR_U4 -> {
                    int nib = HexNibbles.nibble(b);
                    if (nib < 0) {
                        throw errorAt(baseOff, p, "Invalid unicode escape");
                    }
                    escCodeUnit = (escCodeUnit << 4) | nib;
                    p++;
                    if (++escHexCount == 4) {
                        int low = escCodeUnit;
                        if (low >= 0xDC00 && low <= 0xDFFF) {
                            if (capture) {
                                int cp = 0x10000 + ((highSurrogate - 0xD800) << 10) + (low - 0xDC00);
                                appendKeyCodePoint(cp, baseOff, p - 1);
                            } else {
                                addStringSkipLen(4, maxLen, isKey, baseOff, p - 1);
                            }
                            escState = ESC_NONE;
                        } else {
                            if (!loneReplace) {
                                throw errorAt(baseOff, p - 1, "Unpaired high surrogate escape");
                            }
                            if (capture) appendKeyCodePoint(0xFFFD, baseOff, p - 1);
                            else addStringSkipLen(3, maxLen, isKey, baseOff, p - 1);
                            if (low >= 0xD800 && low <= 0xDBFF) {
                                // Chained high surrogate (e.g. \\uD800\\uD83D\\uDE00)
                                highSurrogate = low;
                                escState = ESC_SURR_BS;
                            } else {
                                if (capture) appendKeyCodePoint(low, baseOff, p - 1);
                                else addStringSkipLen(utf8CharLen(low), maxLen, isKey, baseOff, p - 1);
                                escState = ESC_NONE;
                            }
                        }
                    }
                }
                default -> throw new IllegalStateException("Unexpected escape state: " + escState);
            }
        }
        return p;
    }

    static int growCapacity(int current, int needed) {
        if (needed < 0 || needed > MAX_ARRAY_SIZE) {
            throw new IllegalStateException("JSON key buffer exceeds maximum array size");
        }
        int cap = current;
        while (cap < needed) {
            if (cap >= (MAX_ARRAY_SIZE >>> 1)) {
                return MAX_ARRAY_SIZE;
            }
            cap <<= 1;
        }
        return cap;
    }

    private void ensureKeyBuf(int needed) {
        if (needed < 0 || needed > MAX_ARRAY_SIZE) {
            failed = true;
            throw errorAt(bytesConsumed, "JSON key exceeds maximum buffer size");
        }
        if (needed > keyBuf.length) {
            keyBuf = Arrays.copyOf(keyBuf, growCapacity(keyBuf.length, needed));
        }
    }

    private void appendKeyByte(byte b, int baseOff, int p) {
        if (keyBufLen >= maxKeyLength) {
            throw errorAt(baseOff, p, "Object key length exceeds maximum " + maxKeyLength);
        }
        if (keyBufLen >= MAX_ARRAY_SIZE) {
            failed = true;
            throw errorAt(bytesConsumed, "JSON key exceeds maximum buffer size");
        }
        ensureKeyBuf(keyBufLen + 1);
        keyBuf[keyBufLen++] = b;
    }

    private void appendKeyBytes(byte[] src, int off, int len, int baseOff, int p) {
        if (len <= 0) return;
        if (len > maxKeyLength - keyBufLen) {
            throw errorAt(baseOff, p, "Object key length exceeds maximum " + maxKeyLength);
        }
        if (len > MAX_ARRAY_SIZE - keyBufLen) {
            failed = true;
            throw errorAt(bytesConsumed, "JSON key exceeds maximum buffer size");
        }
        ensureKeyBuf(keyBufLen + len);
        System.arraycopy(src, off, keyBuf, keyBufLen, len);
        keyBufLen += len;
    }

    private void appendKeyCodePoint(int cp, int baseOff, int p) {
        int neededBytes = utf8CharLen(cp);
        if (neededBytes > maxKeyLength - keyBufLen) {
            throw errorAt(baseOff, p, "Object key length exceeds maximum " + maxKeyLength);
        }
        if (neededBytes > MAX_ARRAY_SIZE - keyBufLen) {
            failed = true;
            throw errorAt(bytesConsumed, "JSON key exceeds maximum buffer size");
        }
        ensureKeyBuf(keyBufLen + neededBytes);
        byte[] kb = keyBuf;
        int n = keyBufLen;
        if (cp <= 0x7F) {
            kb[n++] = (byte) cp;
        } else if (cp <= 0x7FF) {
            kb[n++] = (byte) (0xC0 | (cp >>> 6));
            kb[n++] = (byte) (0x80 | (cp & 0x3F));
        } else if (cp <= 0xFFFF) {
            kb[n++] = (byte) (0xE0 | (cp >>> 12));
            kb[n++] = (byte) (0x80 | ((cp >>> 6) & 0x3F));
            kb[n++] = (byte) (0x80 | (cp & 0x3F));
        } else {
            kb[n++] = (byte) (0xF0 | (cp >>> 18));
            kb[n++] = (byte) (0x80 | ((cp >>> 12) & 0x3F));
            kb[n++] = (byte) (0x80 | ((cp >>> 6) & 0x3F));
            kb[n++] = (byte) (0x80 | (cp & 0x3F));
        }
        keyBufLen = n;
    }

    private void deliverKey(byte[] utf8, int off, int len, int baseOff, int errPos) {
        if (checkDuplicates) {
            recordAndCheckDuplicateKey(depth, utf8, off, len, baseOff, errPos);
        }
        if (keyInspectCurrent) {
            handler.keyBytes(depth, utf8, off, len);
        }
    }

    // =========================================================================
    //  Exact per-open-object duplicate-key stack (DuplicatePolicy.REJECT)
    // =========================================================================

    private void pushDupFrame(int d) {
        if (d >= dupBaseKeyIdx.length) {
            int newCap = Math.max(d + 1, dupBaseKeyIdx.length << 1);
            dupBaseKeyIdx = Arrays.copyOf(dupBaseKeyIdx, newCap);
            dupBaseBytePos = Arrays.copyOf(dupBaseBytePos, newCap);
            dupActiveTables = Arrays.copyOf(dupActiveTables, newCap);
        }
        dupBaseKeyIdx[d] = dupKeyCount;
        dupBaseBytePos[d] = dupBytePos;
        dupActiveTables[d] = null;
    }

    private void popDupFrame(int d) {
        dupKeyCount = dupBaseKeyIdx[d];
        dupBytePos = dupBaseBytePos[d];
        int[] active = dupActiveTables[d];
        if (active != null) {
            dupActiveTables[d] = null;
            if (d < DUP_CACHE_DEPTHS && active.length <= DUP_TABLE_MAX_CACHED) {
                dupCachedTables[d] = active;
            }
        }
    }

    private void recordAndCheckDuplicateKey(int d, byte[] utf8, int off, int len,
                                            int baseOff, int errPos) {
        long hash = hashBytes(utf8, off, len);
        int baseIdx = dupBaseKeyIdx[d];
        int curCount = dupKeyCount - baseIdx;
        int[] table = dupActiveTables[d];

        if (table == null) {
            // Linear check over small open object (<= DUP_LINEAR_MAX keys)
            long[] hashes = dupKeyHashes;
            int[] starts = dupKeyStarts;
            byte[] arena = dupKeyBytes;
            for (int i = baseIdx; i < dupKeyCount; i++) {
                if (hashes[i] == hash) {
                    int s = starts[i];
                    int e = starts[i + 1];
                    if (e - s == len && Arrays.equals(arena, s, e, utf8, off, off + len)) {
                        throw duplicateKeyError(utf8, off, len, baseOff, errPos);
                    }
                }
            }
            int keyIdx = appendDupKey(utf8, off, len, hash);
            if (curCount + 1 > DUP_LINEAR_MAX) {
                promoteDupTable(d, baseIdx, keyIdx + 1);
            }
            return;
        }

        // Open-addressed table lookup with exact UTF-8 byte equality
        int mask = table.length - 1;
        int slot = ((int) hash) & mask;
        long[] hashes = dupKeyHashes;
        int[] starts = dupKeyStarts;
        byte[] arena = dupKeyBytes;
        while (true) {
            int entry = table[slot];
            if (entry == 0) {
                break;
            }
            int existingIdx = entry - 1;
            if (hashes[existingIdx] == hash) {
                int s = starts[existingIdx];
                int e = starts[existingIdx + 1];
                if (e - s == len && Arrays.equals(arena, s, e, utf8, off, off + len)) {
                    throw duplicateKeyError(utf8, off, len, baseOff, errPos);
                }
            }
            slot = (slot + 1) & mask;
        }
        int keyIdx = appendDupKey(utf8, off, len, hash);
        if ((curCount + 1) * 2 >= table.length) {
            table = growDupTable(table, d);
            insertDupTable(table, keyIdx, hash);
        } else {
            table[slot] = keyIdx + 1;
        }
    }

    private int appendDupKey(byte[] utf8, int off, int len, long hash) {
        int keyIdx = dupKeyCount;
        if (keyIdx >= dupKeyHashes.length) {
            int newCap = growCapacity(dupKeyHashes.length, keyIdx + 1);
            if (newCap > MAX_ARRAY_SIZE - 1) newCap = MAX_ARRAY_SIZE - 1;
            dupKeyHashes = Arrays.copyOf(dupKeyHashes, newCap);
            dupKeyStarts = Arrays.copyOf(dupKeyStarts, newCap + 1);
        }
        if (len > MAX_ARRAY_SIZE - dupBytePos) {
            failed = true;
            throw errorAt(bytesConsumed, "Open object keys exceed maximum buffer size");
        }
        int neededBytes = dupBytePos + len;
        if (neededBytes > dupKeyBytes.length) {
            dupKeyBytes = Arrays.copyOf(dupKeyBytes, growCapacity(dupKeyBytes.length, neededBytes));
        }
        if (len > 0) {
            System.arraycopy(utf8, off, dupKeyBytes, dupBytePos, len);
            dupBytePos = neededBytes;
        }
        dupKeyHashes[keyIdx] = hash;
        dupKeyStarts[keyIdx + 1] = dupBytePos;
        dupKeyCount = keyIdx + 1;
        return keyIdx;
    }

    private void promoteDupTable(int d, int fromIdx, int toIdx) {
        int entries = toIdx - fromIdx;
        if (entries > (1 << 29)) {
            failed = true;
            throw errorAt(bytesConsumed, "Object key count exceeds duplicate-tracking capacity");
        }
        int minCap = 32;
        while (minCap < entries * 2) minCap <<= 1;
        int[] table = null;
        if (d < DUP_CACHE_DEPTHS) {
            int[] cached = dupCachedTables[d];
            if (cached != null) {
                dupCachedTables[d] = null;
                if (cached.length >= minCap) {
                    Arrays.fill(cached, 0);
                    table = cached;
                }
            }
        }
        if (table == null) {
            table = new int[minCap];
        }
        long[] hashes = dupKeyHashes;
        for (int i = fromIdx; i < toIdx; i++) {
            insertDupTable(table, i, hashes[i]);
        }
        dupActiveTables[d] = table;
    }

    private int[] growDupTable(int[] old, int d) {
        if (old.length >= (1 << 30)) {
            failed = true;
            throw errorAt(bytesConsumed, "Object key count exceeds duplicate-tracking capacity");
        }
        int[] grown = new int[old.length << 1];
        long[] hashes = dupKeyHashes;
        for (int entry : old) {
            if (entry != 0) {
                int idx = entry - 1;
                insertDupTable(grown, idx, hashes[idx]);
            }
        }
        dupActiveTables[d] = grown;
        return grown;
    }

    private static void insertDupTable(int[] table, int keyIdx, long hash) {
        int mask = table.length - 1;
        int slot = ((int) hash) & mask;
        while (table[slot] != 0) {
            slot = (slot + 1) & mask;
        }
        table[slot] = keyIdx + 1;
    }

    private IllegalArgumentException duplicateKeyError(byte[] utf8, int off, int len,
                                                       int baseOff, int errPos) {
        return errorAt(baseOff, errPos, JsonDiagnostics.formatDuplicateKeyUtf8(utf8, off, len));
    }

    private static long hashBytes(byte[] d, int off, int len) {
        long h = HASH_SEED ^ (len * HASH_MULT);
        int i = off;
        int end = off + len;
        while (i + 8 <= end) {
            h = (h ^ SwarUtil.loadLong(d, i)) * HASH_MULT;
            i += 8;
        }
        if (i < end) {
            long tail = 0L;
            int shift = 0;
            while (i < end) {
                tail |= (d[i++] & 0xFFL) << shift;
                shift += 8;
            }
            h = (h ^ tail) * HASH_MULT;
        }
        // Full 64-bit avalanche so byte 7 differences distribute uniformly across low mask bits
        h ^= h >>> 33;
        h *= 0xFF51AFD7ED558CCDL;
        h ^= h >>> 33;
        return h;
    }

    // =========================================================================
    //  Incremental zero-buffer strict number validator
    // =========================================================================

    private int beginNumber(byte[] chunk, int start, int end, int baseOff) {
        int p = start;
        byte first = chunk[p++];
        byte phase;
        if (first == '-') {
            phase = NUM_AFTER_MINUS;
        } else if (first == '0') {
            phase = NUM_AFTER_ZERO;
        } else {
            phase = NUM_INT_DIGITS;
        }
        // Inline fast path when number finishes inside this chunk
        int frac = 0;
        long exp = 0;
        boolean expNeg = false;
        while (p < end) {
            byte c = chunk[p];
            switch (phase) {
                case NUM_AFTER_MINUS -> {
                    if (c == '0') {
                        phase = NUM_AFTER_ZERO;
                    } else if (c >= '1' && c <= '9') {
                        phase = NUM_INT_DIGITS;
                    } else {
                        throw errorAt(baseOff, p, "Invalid JSON number");
                    }
                    p++;
                }
                case NUM_AFTER_ZERO -> {
                    if (c == '.') {
                        phase = NUM_FRAC_FIRST;
                        p++;
                    } else if (c == 'e' || c == 'E') {
                        phase = NUM_EXP_SIGN_OR_FIRST;
                        p++;
                    } else if (c >= '0' && c <= '9') {
                        throw errorAt(baseOff, p, "Leading zero in JSON number");
                    } else {
                        checkNumberLimits(p - start, frac, exp, expNeg, baseOff, p);
                        finishValue();
                        return p;
                    }
                }
                case NUM_INT_DIGITS -> {
                    if (c >= '0' && c <= '9') {
                        p++;
                    } else if (c == '.') {
                        phase = NUM_FRAC_FIRST;
                        p++;
                    } else if (c == 'e' || c == 'E') {
                        phase = NUM_EXP_SIGN_OR_FIRST;
                        p++;
                    } else {
                        checkNumberLimits(p - start, frac, exp, expNeg, baseOff, p);
                        finishValue();
                        return p;
                    }
                }
                case NUM_FRAC_FIRST -> {
                    if (c >= '0' && c <= '9') {
                        frac = 1;
                        phase = NUM_FRAC_DIGITS;
                        p++;
                    } else {
                        throw errorAt(baseOff, p, "Expected digit after decimal point");
                    }
                }
                case NUM_FRAC_DIGITS -> {
                    if (c >= '0' && c <= '9') {
                        frac++;
                        p++;
                    } else if (c == 'e' || c == 'E') {
                        phase = NUM_EXP_SIGN_OR_FIRST;
                        p++;
                    } else {
                        checkNumberLimits(p - start, frac, exp, expNeg, baseOff, p);
                        finishValue();
                        return p;
                    }
                }
                case NUM_EXP_SIGN_OR_FIRST -> {
                    if (c == '+') {
                        phase = NUM_EXP_FIRST;
                        p++;
                    } else if (c == '-') {
                        expNeg = true;
                        phase = NUM_EXP_FIRST;
                        p++;
                    } else if (c >= '0' && c <= '9') {
                        exp = c - '0';
                        phase = NUM_EXP_DIGITS;
                        p++;
                    } else {
                        throw errorAt(baseOff, p, "Expected exponent digit");
                    }
                }
                case NUM_EXP_FIRST -> {
                    if (c >= '0' && c <= '9') {
                        exp = c - '0';
                        phase = NUM_EXP_DIGITS;
                        p++;
                    } else {
                        throw errorAt(baseOff, p, "Expected exponent digit");
                    }
                }
                case NUM_EXP_DIGITS -> {
                    if (c >= '0' && c <= '9') {
                        if (exp < NUMBER_EXP_SATURATION) {
                            exp = exp * 10 + (c - '0');
                            if (exp > NUMBER_EXP_SATURATION) exp = NUMBER_EXP_SATURATION;
                        }
                        p++;
                    } else {
                        checkNumberLimits(p - start, frac, exp, expNeg, baseOff, p);
                        finishValue();
                        return p;
                    }
                }
                default -> throw new IllegalStateException("Unexpected number phase: " + phase);
            }
        }
        // Chunk ended mid-number: persist compact state
        int len = end - start;
        if (len > maxNumberLength) {
            throw errorAt(baseOff, end - 1,
                    "Number token length " + len + " exceeds maximum " + maxNumberLength);
        }
        numPhase = phase;
        numLen = len;
        numFrac = frac;
        numExp = exp;
        numExpNeg = expNeg;
        state = STATE_NUMBER;
        return end;
    }

    private int stepNumber(byte[] chunk, int p, int end, int baseOff) {
        byte phase = numPhase;
        int len = numLen;
        int frac = numFrac;
        long exp = numExp;
        boolean expNeg = numExpNeg;
        while (p < end) {
            byte c = chunk[p];
            switch (phase) {
                case NUM_AFTER_MINUS -> {
                    if (c == '0') {
                        phase = NUM_AFTER_ZERO;
                    } else if (c >= '1' && c <= '9') {
                        phase = NUM_INT_DIGITS;
                    } else {
                        throw errorAt(baseOff, p, "Invalid JSON number");
                    }
                    len++;
                    p++;
                }
                case NUM_AFTER_ZERO -> {
                    if (c == '.') {
                        phase = NUM_FRAC_FIRST;
                        len++;
                        p++;
                    } else if (c == 'e' || c == 'E') {
                        phase = NUM_EXP_SIGN_OR_FIRST;
                        len++;
                        p++;
                    } else if (c >= '0' && c <= '9') {
                        throw errorAt(baseOff, p, "Leading zero in JSON number");
                    } else {
                        checkNumberLimits(len, frac, exp, expNeg, baseOff, p);
                        return p;
                    }
                }
                case NUM_INT_DIGITS -> {
                    if (c >= '0' && c <= '9') {
                        len++;
                        p++;
                    } else if (c == '.') {
                        phase = NUM_FRAC_FIRST;
                        len++;
                        p++;
                    } else if (c == 'e' || c == 'E') {
                        phase = NUM_EXP_SIGN_OR_FIRST;
                        len++;
                        p++;
                    } else {
                        checkNumberLimits(len, frac, exp, expNeg, baseOff, p);
                        return p;
                    }
                }
                case NUM_FRAC_FIRST -> {
                    if (c >= '0' && c <= '9') {
                        frac = 1;
                        phase = NUM_FRAC_DIGITS;
                        len++;
                        p++;
                    } else {
                        throw errorAt(baseOff, p, "Expected digit after decimal point");
                    }
                }
                case NUM_FRAC_DIGITS -> {
                    if (c >= '0' && c <= '9') {
                        frac++;
                        len++;
                        p++;
                    } else if (c == 'e' || c == 'E') {
                        phase = NUM_EXP_SIGN_OR_FIRST;
                        len++;
                        p++;
                    } else {
                        checkNumberLimits(len, frac, exp, expNeg, baseOff, p);
                        return p;
                    }
                }
                case NUM_EXP_SIGN_OR_FIRST -> {
                    if (c == '+') {
                        phase = NUM_EXP_FIRST;
                        len++;
                        p++;
                    } else if (c == '-') {
                        expNeg = true;
                        phase = NUM_EXP_FIRST;
                        len++;
                        p++;
                    } else if (c >= '0' && c <= '9') {
                        exp = c - '0';
                        phase = NUM_EXP_DIGITS;
                        len++;
                        p++;
                    } else {
                        throw errorAt(baseOff, p, "Expected exponent digit");
                    }
                }
                case NUM_EXP_FIRST -> {
                    if (c >= '0' && c <= '9') {
                        exp = c - '0';
                        phase = NUM_EXP_DIGITS;
                        len++;
                        p++;
                    } else {
                        throw errorAt(baseOff, p, "Expected exponent digit");
                    }
                }
                case NUM_EXP_DIGITS -> {
                    if (c >= '0' && c <= '9') {
                        if (exp < NUMBER_EXP_SATURATION) {
                            exp = exp * 10 + (c - '0');
                            if (exp > NUMBER_EXP_SATURATION) exp = NUMBER_EXP_SATURATION;
                        }
                        len++;
                        p++;
                    } else {
                        checkNumberLimits(len, frac, exp, expNeg, baseOff, p);
                        return p;
                    }
                }
                default -> throw new IllegalStateException("Unexpected number phase: " + phase);
            }
            if (len > maxNumberLength) {
                throw errorAt(baseOff, p - 1,
                        "Number token length " + len + " exceeds maximum " + maxNumberLength);
            }
        }
        numPhase = phase;
        numLen = len;
        numFrac = frac;
        numExp = exp;
        numExpNeg = expNeg;
        return -1;
    }

    private void finishNumber(long eofOffset) {
        if (numPhase != NUM_AFTER_ZERO
                && numPhase != NUM_INT_DIGITS
                && numPhase != NUM_FRAC_DIGITS
                && numPhase != NUM_EXP_DIGITS) {
            throw errorAt(eofOffset, "Incomplete JSON number at EOF");
        }
        checkNumberLimitsAt(numLen, numFrac, numExp, numExpNeg, eofOffset);
        finishValue();
    }

    private void checkNumberLimits(int len, int frac, long exp, boolean expNeg,
                                   int baseOff, int p) {
        if (len > maxNumberLength) {
            throw errorAt(baseOff, p,
                    "Number token length " + len + " exceeds maximum " + maxNumberLength);
        }
        long scale = (long) frac - (expNeg ? -exp : exp);
        if (scale > maxNumberScale || scale < -maxNumberScale) {
            throw errorAt(baseOff, p,
                    "Number scale " + scale + " exceeds maximum absolute scale " + maxNumberScale);
        }
    }

    private void checkNumberLimitsAt(int len, int frac, long exp, boolean expNeg,
                                     long streamOffset) {
        if (len > maxNumberLength) {
            throw errorAt(streamOffset,
                    "Number token length " + len + " exceeds maximum " + maxNumberLength);
        }
        long scale = (long) frac - (expNeg ? -exp : exp);
        if (scale > maxNumberScale || scale < -maxNumberScale) {
            throw errorAt(streamOffset,
                    "Number scale " + scale + " exceeds maximum absolute scale " + maxNumberScale);
        }
    }

    // =========================================================================
    //  Cross-chunk literal matcher (true / false / null)
    // =========================================================================

    private int stepLiteral(byte[] chunk, int p, int end, int baseOff) {
        byte[] target = litTarget;
        int idx = litPos;
        while (p < end) {
            if (chunk[p] != target[idx]) {
                throw errorAt(baseOff, p, "Invalid literal");
            }
            p++;
            if (++idx == target.length) {
                litTarget = null;
                return p;
            }
        }
        litPos = idx;
        return -1;
    }

    // =========================================================================
    //  Utilities & diagnostics
    // =========================================================================

    private static int skipWs(byte[] chunk, int p, int end) {
        while (p < end) {
            byte b = chunk[p];
            if (b != ' ' && b != '\n' && b != '\r' && b != '\t') break;
            p++;
        }
        return p;
    }

    private IllegalArgumentException errorAt(int baseOff, int p, String message) {
        return errorAt(bytesConsumed + (p - baseOff), message);
    }

    private static JsonParseException errorAt(long streamByteOffset, String message) {
        String reason = JsonDiagnostics.sanitizeReason(message);
        String expected = JsonDiagnostics.expectedFor(message);
        return new JsonParseException(message + " at byte offset " + streamByteOffset,
                -1, -1, streamByteOffset, reason, expected, null);
    }
}
