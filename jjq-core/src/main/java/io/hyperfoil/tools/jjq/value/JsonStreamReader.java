package io.hyperfoil.tools.jjq.value;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * Streaming JSON reader over an {@link InputStream} backed by a reusable
 * sliding byte buffer — never buffers the entire stream via
 * {@code readAllBytes()}.
 *
 * <p>Supports two stream layouts:</p>
 * <ul>
 *   <li><b>NDJSON / concatenated JSON</b> ({@link JqValues#stream(InputStream)},
 *       {@link JqValues#streamStrict(InputStream, ParseOptions)}): whitespace-
 *       or delimiter-separated top-level JSON values (e.g. JSON Lines logs or
 *       concatenated objects {@code {...}{...}}).</li>
 *   <li><b>Top-level JSON array</b> ({@link JqValues#streamArray(InputStream)},
 *       {@link JqValues#streamArrayStrict(InputStream, ParseOptions)}):
 *       streams elements of a single large {@code [...]} array one element at
 *       a time in O(single-element) memory.</li>
 * </ul>
 *
 * <p>Each record is framed structurally in a single pass across buffer refills
 * (using SWAR 8-byte string scanning) and parsed with the full {@link JqValues}
 * / {@link JqDocument} engine (including optional {@code jjq-vector} SIMD
 * acceleration). Returned {@link JqValue}, {@link JqDocument}, and
 * {@code byte[]} records own independent copies of their single record's bytes
 * and are safe to retain after advancing the reader. For zero-copy streaming
 * when results are consumed immediately, use {@link #forEachSlice(SliceConsumer)}.</p>
 */
public final class JsonStreamReader implements AutoCloseable {

    static final int DEFAULT_BUFFER_SIZE = 64 * 1024;
    private static final int DEFAULT_MAX_DEPTH = 10_000;

    /**
     * Non-retaining callback for {@link #forEachSlice(SliceConsumer)}.
     *
     * <p>The {@code data} array is the reader's internal sliding buffer and may
     * be overwritten as soon as {@code accept} returns; implementations must
     * not retain references to {@code data} or to deferred values backed by it.</p>
     */
    @FunctionalInterface
    public interface SliceConsumer {
        void accept(byte[] data, int offset, int length) throws IOException;
    }

    private final InputStream in;
    private final ParseOptions strictOptions; // null => lenient
    private final boolean arrayMode;
    private final int maxDepth;

    private byte[] buf;
    private int pos;
    private int limit;
    private boolean eof;
    private boolean started;
    private boolean arrayDone;
    private boolean needArraySep;
    private boolean closed;
    // 1-based line/code-point column at buf[0]; advanced only when a buffer
    // prefix is discarded (cold diagnostics helper; see issue #316).
    private JsonDiagnostics.Position bufPosition = JsonDiagnostics.Position.START;

    // Bounds of the most recently framed record inside buf
    private int frameStart;
    private int frameEnd;

    // Reusable byte parser state (keys[] sharing, KeyShape promotion, scratch/dup tables, L1 cache)
    private JqValues.JsonByteReader parseReader;

    JsonStreamReader(InputStream in, ParseOptions strictOptions, boolean arrayMode, int initialBufferSize) {
        this(in, strictOptions, arrayMode, initialBufferSize, JsonDiagnostics.Position.START);
    }

    JsonStreamReader(InputStream in, ParseOptions strictOptions, boolean arrayMode, int initialBufferSize,
                     JsonDiagnostics.Position startPosition) {
        this.in = Objects.requireNonNull(in, "in");
        this.strictOptions = strictOptions;
        this.arrayMode = arrayMode;
        this.maxDepth = strictOptions != null ? strictOptions.maxDepth() : DEFAULT_MAX_DEPTH;
        this.buf = new byte[Math.max(16, initialBufferSize)];
        this.bufPosition = Objects.requireNonNull(startPosition, "startPosition");
    }

    /**
     * Creates a reader whose diagnostic coordinates start at {@code startPosition}
     * (the stream position of the first byte delivered by {@code in}). Intended
     * for callers such as {@code JqProgram}'s streaming fast path that hand over
     * a buffered tail so subsequent parse errors remain stream-absolute.
     *
     * @param in            JSON input stream
     * @param strictOptions strict options, or {@code null} for lenient parsing
     * @param arrayMode     true to frame one top-level JSON array's elements
     * @param startPosition 1-based stream position of the first byte of {@code in}
     */
    public JsonStreamReader(InputStream in, ParseOptions strictOptions, boolean arrayMode,
                            JsonDiagnostics.Position startPosition) {
        this(in, strictOptions, arrayMode, DEFAULT_BUFFER_SIZE, startPosition);
    }

    /**
     * Read and parse the next JSON value from the stream, or return
     * {@code null} at end of stream.
     */
    public JqValue nextValue() throws IOException {
        if (!frameNext()) return null;
        byte[] record = Arrays.copyOfRange(buf, frameStart, frameEnd);
        JqValues.JsonByteReader r = parseReader;
        if (r == null) {
            r = JqValues.newStreamRecordReader(strictOptions);
            parseReader = r;
        }
        try {
            return strictOptions != null
                    ? JqValues.parseStreamRecordStrict(r, record, strictOptions)
                    : JqValues.parseStreamRecordLenient(r, record);
        } catch (IllegalArgumentException e) {
            throw rebaseCurrentRecordError(e);
        }
    }

    /** Visible for tests: number of KeyShapes currently promoted on the reused parser state. */
    int promotedShapeCount() {
        return parseReader != null ? parseReader.promotedShapeCount() : 0;
    }

    /**
     * Read and parse the next JSON value into a tape-backed {@link JqDocument},
     * or return {@code null} at end of stream.
     */
    public JqDocument nextDocument() throws IOException {
        if (!frameNext()) return null;
        byte[] record = Arrays.copyOfRange(buf, frameStart, frameEnd);
        try {
            return strictOptions != null
                    ? JqValues.parseDocumentStrict(record, strictOptions)
                    : JqValues.parseDocument(record);
        } catch (IllegalArgumentException e) {
            throw rebaseCurrentRecordError(e);
        }
    }

    /**
     * Re-express a record-relative parse error from the most recently framed
     * record using stream-absolute line and column coordinates. Messages
     * without a diagnostic position suffix are returned unchanged.
     *
     * @param error parse error produced from the current record's bytes
     * @return an error with stream-absolute coordinates
     */
    public IllegalArgumentException rebaseCurrentRecordError(IllegalArgumentException error) {
        JsonDiagnostics.Position recordStart =
                JsonDiagnostics.advance(buf, 0, frameStart, bufPosition);
        return JsonDiagnostics.rebase(error, recordStart);
    }

    /**
     * Read the raw UTF-8 JSON bytes of the next framed record, or return
     * {@code null} at end of stream. Useful for on-demand extraction via
     * {@link io.hyperfoil.tools.jjq.JqProgram#apply(byte[])} or
     * {@link io.hyperfoil.tools.jjq.JqProgram#applyStrict(byte[], ParseOptions)}.
     */
    public byte[] nextRawBytes() throws IOException {
        if (!frameNext()) return null;
        return Arrays.copyOfRange(buf, frameStart, frameEnd);
    }

    /**
     * Invoke {@code consumer} with each framed record's slice in the internal
     * sliding buffer (zero per-record copy). Callers must consume the slice
     * immediately without retaining {@code data} across invocations.
     */
    public void forEachSlice(SliceConsumer consumer) throws IOException {
        Objects.requireNonNull(consumer, "consumer");
        while (frameNext()) {
            consumer.accept(buf, frameStart, frameEnd - frameStart);
        }
    }

    /**
     * Return a sequential {@link Stream} of {@link JqValue} records backed by
     * this reader. {@link IOException}s are wrapped in {@link UncheckedIOException}.
     * Closing the stream closes this reader.
     */
    public Stream<JqValue> values() {
        Iterator<JqValue> it = new Iterator<>() {
            private JqValue next;
            private boolean done;

            @Override
            public boolean hasNext() {
                if (done) return false;
                if (next != null) return true;
                try {
                    next = nextValue();
                    if (next == null) {
                        done = true;
                        return false;
                    }
                    return true;
                } catch (IOException e) {
                    done = true;
                    throw new UncheckedIOException(e);
                }
            }

            @Override
            public JqValue next() {
                if (!hasNext()) throw new NoSuchElementException();
                JqValue v = next;
                next = null;
                return v;
            }
        };
        return StreamSupport.stream(
                Spliterators.spliteratorUnknownSize(it, Spliterator.ORDERED | Spliterator.NONNULL), false)
                .onClose(this::closeUnchecked);
    }

    /**
     * Return a sequential {@link Stream} of {@link JqDocument} records backed by
     * this reader. {@link IOException}s are wrapped in {@link UncheckedIOException}.
     * Closing the stream closes this reader.
     */
    public Stream<JqDocument> documents() {
        Iterator<JqDocument> it = new Iterator<>() {
            private JqDocument next;
            private boolean done;

            @Override
            public boolean hasNext() {
                if (done) return false;
                if (next != null) return true;
                try {
                    next = nextDocument();
                    if (next == null) {
                        done = true;
                        return false;
                    }
                    return true;
                } catch (IOException e) {
                    done = true;
                    throw new UncheckedIOException(e);
                }
            }

            @Override
            public JqDocument next() {
                if (!hasNext()) throw new NoSuchElementException();
                JqDocument d = next;
                next = null;
                return d;
            }
        };
        return StreamSupport.stream(
                Spliterators.spliteratorUnknownSize(it, Spliterator.ORDERED | Spliterator.NONNULL), false)
                .onClose(this::closeUnchecked);
    }

    private void closeUnchecked() {
        try {
            close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() throws IOException {
        if (!closed) {
            closed = true;
            parseReader = null;
            in.close();
        }
    }

    // ==================================================================
    // Sliding-buffer record framer
    // ==================================================================

    private boolean frameNext() throws IOException {
        if (closed || arrayDone) return false;

        if (!started) {
            started = true;
            skipWs();
            handleLeadingBom();
            skipWs();
            if (arrayMode) {
                if (pos >= limit) {
                    throw streamError(pos, "Empty input for JSON array stream", null);
                }
                if (buf[pos] != '[') {
                    throw streamError(pos, "Expected '[' for JSON array stream", "'['");
                }
                pos++;
                skipWs();
                if (pos < limit && buf[pos] == ']') {
                    pos++;
                    arrayDone = true;
                    verifyStrictArrayEnd();
                    return false;
                }
                if (pos >= limit) {
                    throw streamError(pos, "Unterminated JSON array stream", "']'");
                }
            }
        } else if (arrayMode && needArraySep) {
            needArraySep = false;
            skipWs();
            if (pos >= limit) {
                throw streamError(pos, "Unterminated JSON array stream", "']'");
            }
            byte sep = buf[pos];
            if (sep == ']') {
                pos++;
                arrayDone = true;
                verifyStrictArrayEnd();
                return false;
            }
            if (sep != ',') {
                throw streamError(pos, "Expected ',' or ']' in JSON array stream", "',' or ']'");
            }
            pos++;
            skipWs();
            if (pos >= limit) {
                throw streamError(pos, "Unterminated JSON array stream", "']'");
            }
            if (buf[pos] == ']') {
                if (strictOptions != null) {
                    throw streamError(pos, "Trailing comma in JSON array stream", "a JSON value");
                }
                pos++;
                arrayDone = true;
                return false;
            }
        }

        if (!arrayMode) {
            skipWs();
            if (pos >= limit) return false;
        }

        frameValue();
        if (arrayMode) {
            needArraySep = true;
        }
        return true;
    }

    private IllegalArgumentException streamError(int pos, String message, String expected) {
        return JsonDiagnostics.error(buf, 0, limit, pos, message, expected, bufPosition);
    }

    /** Advance the buffer-origin line/column past a discarded prefix. */
    private void advancePosition(int to) {
        bufPosition = JsonDiagnostics.advance(buf, 0, to, bufPosition);
    }

    private void handleLeadingBom() throws IOException {
        // Ensure up to 3 bytes are available if the first byte might begin EF BB BF
        if (pos >= limit) return;
        if ((buf[pos] & 0xFF) != 0xEF) return;
        while (limit - pos < 3 && !eof) {
            if (!refill(pos)) break;
        }
        if (limit - pos >= 3
                && (buf[pos] & 0xFF) == 0xEF
                && (buf[pos + 1] & 0xFF) == 0xBB
                && (buf[pos + 2] & 0xFF) == 0xBF) {
            if (strictOptions != null && strictOptions.bomPolicy() == ParseOptions.BomPolicy.REJECT) {
                throw streamError(pos, "Byte-order mark (BOM) rejected", null);
            }
            pos += 3;
        }
    }

    private void verifyStrictArrayEnd() throws IOException {
        if (strictOptions == null) return;
        skipWs();
        if (pos < limit) {
            throw streamError(pos, "Unexpected trailing content after JSON array", "end of input");
        }
    }

    private void skipWs() throws IOException {
        byte[] b = this.buf;
        int p = this.pos;
        int lim = this.limit;
        while (true) {
            while (p < lim && isWs(b[p])) {
                p++;
            }
            if (p < lim || eof) {
                this.pos = p;
                return;
            }
            // Buffer fully consumed; reset to 0 and refill
            if (p > 0) advancePosition(p);
            this.pos = 0;
            this.limit = 0;
            int n = in.read(b, 0, b.length);
            if (n < 0) {
                eof = true;
                return;
            }
            p = 0;
            lim = n;
            this.limit = n;
        }
    }

    private void frameValue() throws IOException {
        byte lead = buf[pos];
        if (lead == '{' || lead == '[') {
            frameContainer();
        } else if (lead == '"') {
            frameString();
        } else if (lead == '}' || lead == ']' || lead == ',' || lead == ':') {
            throw streamError(pos, "Invalid JSON value", "a JSON value");
        } else {
            frameScalar();
        }
    }

    private void frameContainer() throws IOException {
        int depth = 1;
        boolean inString = false;
        boolean escaped = false;
        byte[] b = this.buf;
        int lim = this.limit;
        int scan = this.pos + 1;

        while (true) {
            if (inString) {
                if (escaped && scan < lim) {
                    escaped = false;
                    scan++;
                }
                // SWAR 8-byte fast path inside strings
                while (scan + 8 <= lim) {
                    long word = SwarUtil.loadLong(b, scan);
                    long quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
                    long bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
                    long hit = quoteHits | bsHits;
                    if (hit == 0) {
                        scan += 8;
                        continue;
                    }
                    scan += SwarUtil.getIndex(hit) + 1;
                    if ((bsHits & (hit & -hit)) == 0) {
                        inString = false;
                        break;
                    }
                    if (scan < lim) {
                        scan++;
                    } else {
                        escaped = true;
                        break;
                    }
                }
                if (inString && !escaped) {
                    while (scan < lim) {
                        byte c = b[scan++];
                        if (c == '"') {
                            inString = false;
                            break;
                        } else if (c == '\\') {
                            if (scan < lim) {
                                scan++;
                            } else {
                                escaped = true;
                                break;
                            }
                        }
                    }
                }
            }
            if (!inString) {
                while (scan < lim) {
                    byte c = b[scan++];
                    if (c == '"') {
                        inString = true;
                        break;
                    } else if (c == '{' || c == '[') {
                        if (++depth > maxDepth) {
                            throw streamError(scan - 1, "Exceeds depth limit for parsing",
                                    "nesting depth within the configured limit");
                        }
                    } else if (c == '}' || c == ']') {
                        if (--depth == 0) {
                            frameStart = pos;
                            frameEnd = scan;
                            pos = scan;
                            return;
                        }
                    }
                }
                if (scan < lim) continue;
            }
            // Need more bytes while preserving buf[pos .. scan)
            int relScan = scan - pos;
            if (!refill(pos)) {
                throw streamError(limit, "Unterminated JSON container at EOF",
                        "a closing '}' or ']'");
            }
            b = this.buf;
            lim = this.limit;
            scan = this.pos + relScan;
        }
    }

    private void frameString() throws IOException {
        boolean escaped = false;
        byte[] b = this.buf;
        int lim = this.limit;
        int scan = this.pos + 1;

        while (true) {
            if (escaped && scan < lim) {
                escaped = false;
                scan++;
            }
            while (scan + 8 <= lim) {
                long word = SwarUtil.loadLong(b, scan);
                long quoteHits = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN);
                long bsHits = SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
                long hit = quoteHits | bsHits;
                if (hit == 0) {
                    scan += 8;
                    continue;
                }
                scan += SwarUtil.getIndex(hit) + 1;
                if ((bsHits & (hit & -hit)) == 0) {
                    frameStart = pos;
                    frameEnd = scan;
                    pos = scan;
                    return;
                }
                if (scan < lim) {
                    scan++;
                } else {
                    escaped = true;
                    break;
                }
            }
            if (!escaped) {
                while (scan < lim) {
                    byte c = b[scan++];
                    if (c == '"') {
                        frameStart = pos;
                        frameEnd = scan;
                        pos = scan;
                        return;
                    } else if (c == '\\') {
                        if (scan < lim) {
                            scan++;
                        } else {
                            escaped = true;
                            break;
                        }
                    }
                }
            }
            int relScan = scan - pos;
            if (!refill(pos)) {
                throw streamError(limit, "Unterminated JSON string at EOF", "'\"'");
            }
            b = this.buf;
            lim = this.limit;
            scan = this.pos + relScan;
        }
    }

    private void frameScalar() throws IOException {
        byte[] b = this.buf;
        int lim = this.limit;
        int scan = this.pos + 1;
        while (true) {
            while (scan < lim) {
                if (isScalarDelimiter(b[scan])) {
                    frameStart = pos;
                    frameEnd = scan;
                    pos = scan;
                    return;
                }
                scan++;
            }
            int relScan = scan - pos;
            if (!refill(pos)) {
                frameStart = pos;
                frameEnd = pos + relScan;
                pos = frameEnd;
                return;
            }
            b = this.buf;
            lim = this.limit;
            scan = this.pos + relScan;
        }
    }

    /**
     * Compact from {@code keepFrom} (growing {@code buf} if already full) and
     * read at least one more byte from {@code in}. Returns {@code false} at EOF.
     */
    private boolean refill(int keepFrom) throws IOException {
        if (eof) return false;
        int live = limit - keepFrom;
        if (keepFrom > 0) {
            advancePosition(keepFrom);
            if (live > 0) System.arraycopy(buf, keepFrom, buf, 0, live);
            pos -= keepFrom;
            limit = live;
        }
        if (limit == buf.length) {
            int newLen = buf.length <= (Integer.MAX_VALUE - 8) / 2
                    ? buf.length * 2
                    : Integer.MAX_VALUE - 8;
            if (newLen == buf.length) {
                throw new IllegalStateException("JSON record exceeds maximum buffer size");
            }
            buf = Arrays.copyOf(buf, newLen);
        }
        while (true) {
            int n = in.read(buf, limit, buf.length - limit);
            if (n < 0) {
                eof = true;
                return false;
            }
            if (n > 0) {
                limit += n;
                return true;
            }
            // InputStream.read returned 0 (rare non-blocking stream): retry
        }
    }

    private static boolean isWs(byte b) {
        return b == ' ' || b == '\n' || b == '\r' || b == '\t';
    }

    private static boolean isScalarDelimiter(byte b) {
        return b == ' ' || b == '\n' || b == '\r' || b == '\t'
                || b == '{' || b == '}' || b == '[' || b == ']'
                || b == '"' || b == ',' || b == ':';
    }
}
