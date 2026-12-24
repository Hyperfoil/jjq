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
 * <p>Supports three stream layouts:</p>
 * <ul>
 *   <li><b>NDJSON / concatenated JSON</b> ({@link JqValues#stream(InputStream)},
 *       {@link JqValues#streamStrict(InputStream, ParseOptions)}): whitespace-
 *       or delimiter-separated top-level JSON values (e.g. multi-line JSON or
 *       concatenated objects {@code {...}{...}}).</li>
 *   <li><b>Newline-delimited JSON / JSON Lines</b>
 *       ({@link JqValues#streamLines(InputStream)},
 *       {@link JqValues#streamLinesStrict(InputStream, ParseOptions)}): each
 *       non-blank line ({@code '\n'} / {@code "\r\n"}) is framed as one record,
 *       so a damaged or truncated line is consumed, reports its own 1-based line
 *       number, and subsequent calls continue cleanly on the next line.</li>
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

    static final byte MODE_VALUES = 0;
    static final byte MODE_ARRAY = 1;
    static final byte MODE_LINES = 2;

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

    /**
     * Error callback for newline-delimited JSON streams when a line fails
     * framing, parsing, or strict validation.
     *
     * <p>Returning normally skips the damaged line and continues with the next
     * line; throwing propagates out and aborts the stream.</p>
     */
    @FunctionalInterface
    public interface LineErrorHandler {
        void onError(long lineNumber, IllegalArgumentException error);
    }

    private final InputStream in;
    private final ParseOptions strictOptions; // null => lenient
    private final ParseOptions recordOptions; // strict per-record options (mid-stream BOM rejected; array depth adjusted)
    private final byte mode;
    private final int maxDepth;
    private final long maxRecordSize;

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

    // 1-based line tracking for MODE_LINES (avoids per-refill advancePosition scans).
    // In MODE_VALUES/MODE_ARRAY, recordLineNumber is 0 before first record and -1 once framed.
    private long nextLineNumber = 1;
    private long recordLineNumber;
    private int recordStartColumn = 1;
    private int pendingBomCol;

    // Bounds of the most recently framed record inside buf
    private int frameStart;
    private int frameEnd;

    // Reusable byte parser state (keys[] sharing, KeyShape promotion, scratch/dup tables, L1 cache)
    private JqValues.JsonByteReader parseReader;

    JsonStreamReader(InputStream in, ParseOptions strictOptions, boolean arrayMode, int initialBufferSize) {
        this(in, strictOptions, arrayMode ? MODE_ARRAY : MODE_VALUES,
                initialBufferSize, JsonDiagnostics.Position.START);
    }

    JsonStreamReader(InputStream in, ParseOptions strictOptions, byte mode, int initialBufferSize) {
        this(in, strictOptions, mode, initialBufferSize, JsonDiagnostics.Position.START);
    }

    JsonStreamReader(InputStream in, ParseOptions strictOptions, byte mode, int initialBufferSize,
                     JsonDiagnostics.Position startPosition) {
        this.in = Objects.requireNonNull(in, "in");
        this.strictOptions = strictOptions;
        if (strictOptions != null) {
            // Stream-start BOM is handled once by handleLeadingBom/frameLine;
            // mid-stream BOMs must fail instead of stripping into phantom JqNull.
            ParseOptions rec = strictOptions.withBomPolicy(ParseOptions.BomPolicy.REJECT);
            if (mode == MODE_ARRAY && rec.maxDepth() > 1) {
                rec = rec.withMaxDepth(rec.maxDepth() - 1);
            }
            this.recordOptions = rec;
        } else {
            this.recordOptions = null;
        }
        this.mode = mode;
        this.maxDepth = strictOptions != null ? strictOptions.maxDepth() : DEFAULT_MAX_DEPTH;
        this.maxRecordSize = strictOptions != null ? strictOptions.maxRecordSize() : -1L;
        this.buf = new byte[Math.max(16, initialBufferSize)];
        this.bufPosition = Objects.requireNonNull(startPosition, "startPosition");
        this.nextLineNumber = startPosition.line();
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
        this(in, strictOptions, arrayMode ? MODE_ARRAY : MODE_VALUES,
                DEFAULT_BUFFER_SIZE, startPosition);
    }

    /**
     * Effective {@link ParseOptions} applied to each individual record framed
     * by this reader, or {@code null} for lenient readers. Mid-stream BOMs are
     * rejected (a leading BOM at stream start is handled once during framing)
     * and top-level array streams reduce {@code maxDepth} by one to account
     * for the enclosing array.
     *
     * @return effective per-record strict options, or {@code null} when lenient
     */
    public ParseOptions recordOptions() {
        return recordOptions;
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
            r = JqValues.newStreamRecordReader(recordOptions);
            parseReader = r;
        }
        try {
            return recordOptions != null
                    ? JqValues.parseStreamRecordStrict(r, record, recordOptions)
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
            return recordOptions != null
                    ? JqValues.parseDocumentStrict(record, recordOptions)
                    : JqValues.parseDocument(record);
        } catch (IllegalArgumentException e) {
            throw rebaseCurrentRecordError(e);
        }
    }

    /**
     * 1-based line number where the most recently framed record starts, or
     * {@code 0} before any record has been framed.
     *
     * <p>In newline-delimited mode ({@link JqValues#streamLines(InputStream)},
     * {@link JqValues#streamLinesStrict(InputStream, ParseOptions)}), this
     * reflects the damaged line even when {@link #nextValue()} or
     * {@link #nextDocument()} throws an {@link IllegalArgumentException}.</p>
     */
    public long currentLineNumber() {
        if (recordLineNumber > 0) return recordLineNumber;
        if (recordLineNumber == 0) return 0;
        return JsonDiagnostics.advance(buf, 0, frameStart, bufPosition).line();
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
        JsonDiagnostics.Position recordStart = mode == MODE_LINES
                ? new JsonDiagnostics.Position(
                        (int) Math.min(Integer.MAX_VALUE, recordLineNumber),
                        recordStartColumn, false)
                : JsonDiagnostics.advance(buf, 0, frameStart, bufPosition);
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
     * Advance to the next framed record in the internal sliding buffer without
     * copying its bytes. When this returns {@code true}, the current record's
     * UTF-8 bytes occupy {@link #sliceBuffer()}{@code [}{@link #sliceOffset()}{@code , }
     * {@link #sliceOffset()}{@code + }{@link #sliceLength()}{@code )} until the
     * next call to any advance method on this reader. Callers that need to retain
     * the slice (or pass it to a retaining parser) should call {@link #copyCurrentSlice()}.
     *
     * @return {@code true} if a record was framed, or {@code false} at end of stream
     * @throws IOException if reading the underlying stream fails
     */
    public boolean nextSlice() throws IOException {
        return frameNext();
    }

    /** Internal buffer backing the most recently framed slice (non-retaining). */
    public byte[] sliceBuffer() {
        return buf;
    }

    /** Start offset within {@link #sliceBuffer()} of the most recently framed slice. */
    public int sliceOffset() {
        return frameStart;
    }

    /** Length in bytes of the most recently framed slice. */
    public int sliceLength() {
        return frameEnd - frameStart;
    }

    /** Owned copy of the most recently framed slice. */
    public byte[] copyCurrentSlice() {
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
     * Like {@link #forEachSlice(SliceConsumer)} for newline-delimited readers,
     * reporting framing errors (such as a rejected BOM on line 1) to
     * {@code onError} and continuing with subsequent lines. Exceptions thrown
     * by {@code consumer} or {@code onError} propagate immediately.
     *
     * @throws IllegalStateException if this reader is not newline-delimited
     */
    public void forEachSlice(SliceConsumer consumer, LineErrorHandler onError) throws IOException {
        Objects.requireNonNull(consumer, "consumer");
        Objects.requireNonNull(onError, "onError");
        requireLineMode();
        while (true) {
            boolean hasNext;
            try {
                hasNext = frameNext();
            } catch (IllegalArgumentException e) {
                onError.onError(currentLineNumber(), e);
                continue;
            }
            if (!hasNext) return;
            consumer.accept(buf, frameStart, frameEnd - frameStart);
        }
    }

    private void requireLineMode() {
        if (mode != MODE_LINES) {
            throw new IllegalStateException(
                    "LineErrorHandler recovery requires a newline-delimited reader "
                            + "(JqValues.streamLines / JqValues.streamLinesStrict)");
        }
    }

    /**
     * Return a sequential {@link Stream} of {@link JqValue} records backed by
     * this reader. {@link IOException}s are wrapped in {@link UncheckedIOException}.
     * Closing the stream closes this reader.
     */
    public Stream<JqValue> values() {
        return valuesStream(null);
    }

    /**
     * Return a sequential {@link Stream} of {@link JqValue} records backed by
     * this newline-delimited reader, reporting damaged lines to {@code onError}
     * and continuing with subsequent lines.
     *
     * @throws IllegalStateException if this reader is not newline-delimited
     */
    public Stream<JqValue> values(LineErrorHandler onError) {
        Objects.requireNonNull(onError, "onError");
        requireLineMode();
        return valuesStream(onError);
    }

    private Stream<JqValue> valuesStream(LineErrorHandler onError) {
        Iterator<JqValue> it = new Iterator<>() {
            private JqValue next;
            private boolean done;

            @Override
            public boolean hasNext() {
                if (done) return false;
                if (next != null) return true;
                while (true) {
                    try {
                        next = nextValue();
                        if (next == null) {
                            done = true;
                            return false;
                        }
                        return true;
                    } catch (IllegalArgumentException e) {
                        if (onError != null) {
                            onError.onError(currentLineNumber(), e);
                            continue;
                        }
                        done = true;
                        throw e;
                    } catch (IOException e) {
                        done = true;
                        throw new UncheckedIOException(e);
                    }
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
        return documentsStream(null);
    }

    /**
     * Return a sequential {@link Stream} of {@link JqDocument} records backed by
     * this newline-delimited reader, reporting damaged lines to {@code onError}
     * and continuing with subsequent lines.
     *
     * @throws IllegalStateException if this reader is not newline-delimited
     */
    public Stream<JqDocument> documents(LineErrorHandler onError) {
        Objects.requireNonNull(onError, "onError");
        requireLineMode();
        return documentsStream(onError);
    }

    private Stream<JqDocument> documentsStream(LineErrorHandler onError) {
        Iterator<JqDocument> it = new Iterator<>() {
            private JqDocument next;
            private boolean done;

            @Override
            public boolean hasNext() {
                if (done) return false;
                if (next != null) return true;
                while (true) {
                    try {
                        next = nextDocument();
                        if (next == null) {
                            done = true;
                            return false;
                        }
                        return true;
                    } catch (IllegalArgumentException e) {
                        if (onError != null) {
                            onError.onError(currentLineNumber(), e);
                            continue;
                        }
                        done = true;
                        throw e;
                    } catch (IOException e) {
                        done = true;
                        throw new UncheckedIOException(e);
                    }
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

        if (mode == MODE_LINES) {
            return frameLine();
        }

        boolean arrayMode = mode == MODE_ARRAY;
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
        recordLineNumber = -1;
        if (arrayMode) {
            needArraySep = true;
        }
        return true;
    }

    /**
     * Frame one non-blank newline-delimited record using 32-byte SWAR newline
     * scanning. Always advances {@link #pos} past the line's {@code '\n'} (or
     * to EOF) before returning so parse failures leave the reader positioned at
     * the start of the next line (#345).
     */
    private boolean frameLine() throws IOException {
        if (!started) {
            started = true;
            if (!ensureByte()) return false;
            if ((buf[pos] & 0xFF) == 0xEF) {
                while (limit - pos < 3 && !eof) {
                    if (!refill(pos)) break;
                }
                if (limit - pos >= 3
                        && (buf[pos] & 0xFF) == 0xEF
                        && (buf[pos + 1] & 0xFF) == 0xBB
                        && (buf[pos + 2] & 0xFF) == 0xBF) {
                    if (strictOptions != null
                            && strictOptions.bomPolicy() == ParseOptions.BomPolicy.REJECT) {
                        recordLineNumber = nextLineNumber;
                        recordStartColumn = 1;
                        IllegalArgumentException err = JsonDiagnostics.error(
                                buf, pos, limit, pos,
                                "Byte-order mark (BOM) rejected", null,
                                new JsonDiagnostics.Position(
                                        (int) Math.min(Integer.MAX_VALUE, nextLineNumber), 1, false));
                        skipRestOfCurrentLine();
                        throw err;
                    }
                    pos += 3;
                    pendingBomCol = 1;
                }
            }
        }

        int bomCol = this.pendingBomCol;
        int leadingWs = 0;
        while (true) {
            while (true) {
                byte[] b = this.buf;
                int p = this.pos;
                int lim = this.limit;
                while (p < lim) {
                    byte c = b[p];
                    if (c != ' ' && c != '\t' && c != '\r') break;
                    p++;
                    leadingWs++;
                }
                this.pos = p;
                if (p < lim) break;
                if (eof) return false;
                this.pos = 0;
                this.limit = 0;
                int n = readChunk();
                if (n < 0) {
                    eof = true;
                    return false;
                }
                this.limit = n;
            }
            if (buf[pos] == '\n') {
                pos++;
                nextLineNumber++;
                bomCol = 0;
                this.pendingBomCol = 0;
                leadingWs = 0;
                continue;
            }
            break;
        }

        this.pendingBomCol = 0;
        int scan = pos;
        while (true) {
            int nl = findNewline(buf, scan, limit);
            if (nl >= 0) {
                int endIdx = (nl > pos && buf[nl - 1] == '\r') ? nl - 1 : nl;
                int recLen = endIdx - pos;
                recordLineNumber = nextLineNumber;
                recordStartColumn = 1 + bomCol + leadingWs;
                if (maxRecordSize >= 0 && recLen > maxRecordSize) {
                    IllegalArgumentException err = JsonDiagnostics.error(
                            buf, pos, endIdx, pos + (int) maxRecordSize,
                            "Record size " + recLen + " exceeds maximum " + maxRecordSize,
                            "record size within the configured limit",
                            new JsonDiagnostics.Position(
                                    (int) Math.min(Integer.MAX_VALUE, nextLineNumber),
                                    recordStartColumn, false));
                    pos = nl + 1;
                    nextLineNumber++;
                    throw err;
                }
                frameStart = pos;
                frameEnd = endIdx;
                pos = nl + 1;
                nextLineNumber++;
                return true;
            }
            int relScan = limit - pos;
            if (maxRecordSize >= 0 && (relScan > maxRecordSize + 1
                    || (relScan == maxRecordSize + 1 && buf[limit - 1] != '\r'))) {
                recordLineNumber = nextLineNumber;
                recordStartColumn = 1 + bomCol + leadingWs;
                IllegalArgumentException err = JsonDiagnostics.error(
                        buf, pos, limit, pos + (int) Math.min(relScan, maxRecordSize),
                        "Record size exceeds maximum " + maxRecordSize,
                        "record size within the configured limit",
                        new JsonDiagnostics.Position(
                                (int) Math.min(Integer.MAX_VALUE, nextLineNumber),
                                recordStartColumn, false));
                pos = limit;
                skipRestOfCurrentLine();
                throw err;
            }
            if (!refill(pos)) {
                int recLen = limit - pos;
                recordLineNumber = nextLineNumber;
                recordStartColumn = 1 + bomCol + leadingWs;
                if (maxRecordSize >= 0 && recLen > maxRecordSize) {
                    IllegalArgumentException err = JsonDiagnostics.error(
                            buf, pos, limit, pos + (int) maxRecordSize,
                            "Record size " + recLen + " exceeds maximum " + maxRecordSize,
                            "record size within the configured limit",
                            new JsonDiagnostics.Position(
                                    (int) Math.min(Integer.MAX_VALUE, nextLineNumber),
                                    recordStartColumn, false));
                    pos = limit;
                    throw err;
                }
                frameStart = pos;
                frameEnd = limit;
                pos = limit;
                return true;
            }
            scan = pos + relScan;
        }
    }

    private boolean ensureByte() throws IOException {
        if (pos < limit) return true;
        if (eof) return false;
        pos = 0;
        limit = 0;
        int n = readChunk();
        if (n < 0) {
            eof = true;
            return false;
        }
        limit = n;
        return true;
    }

    private int readChunk() throws IOException {
        while (true) {
            int n = in.read(buf, 0, buf.length);
            if (n != 0) return n;
        }
    }

    private void skipRestOfCurrentLine() throws IOException {
        while (true) {
            int nl = findNewline(buf, pos, limit);
            if (nl >= 0) {
                pos = nl + 1;
                nextLineNumber++;
                return;
            }
            if (eof) {
                pos = limit;
                return;
            }
            pos = 0;
            limit = 0;
            int n = readChunk();
            if (n < 0) {
                eof = true;
                return;
            }
            limit = n;
        }
    }

    private static int findNewline(byte[] b, int start, int end) {
        int i = start;
        if (end - i >= 32) {
            Objects.checkFromToIndex(i, end, b.length);
            int limit32 = end - 32;
            while (i <= limit32) {
                long w0 = SwarUtil.loadLong(b, i);
                long w1 = SwarUtil.loadLong(b, i + 8);
                long w2 = SwarUtil.loadLong(b, i + 16);
                long w3 = SwarUtil.loadLong(b, i + 24);
                long h0 = SwarUtil.applyPattern(w0, SwarUtil.NEWLINE_PATTERN);
                long h1 = SwarUtil.applyPattern(w1, SwarUtil.NEWLINE_PATTERN);
                long h2 = SwarUtil.applyPattern(w2, SwarUtil.NEWLINE_PATTERN);
                long h3 = SwarUtil.applyPattern(w3, SwarUtil.NEWLINE_PATTERN);
                if ((h0 | h1 | h2 | h3) != 0) {
                    if (h0 != 0) return i + SwarUtil.getIndex(h0);
                    if (h1 != 0) return i + 8 + SwarUtil.getIndex(h1);
                    if (h2 != 0) return i + 16 + SwarUtil.getIndex(h2);
                    return i + 24 + SwarUtil.getIndex(h3);
                }
                i += 32;
            }
        }
        int limit8 = end - 8;
        while (i <= limit8) {
            long h = SwarUtil.applyPattern(SwarUtil.loadLong(b, i), SwarUtil.NEWLINE_PATTERN);
            if (h != 0) return i + SwarUtil.getIndex(h);
            i += 8;
        }
        while (i < end) {
            if (b[i] == '\n') return i;
            i++;
        }
        return -1;
    }

    private IllegalArgumentException streamError(int pos, String message, String expected) {
        return JsonDiagnostics.error(buf, 0, limit, pos, message, expected, bufPosition);
    }

    private IllegalArgumentException recordSizeError(int errPos, long actualSize) {
        String msg = actualSize > 0
                ? "Record size " + actualSize + " exceeds maximum " + maxRecordSize
                : "Record size exceeds maximum " + maxRecordSize;
        return streamError(errPos, msg, "record size within the configured limit");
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
        int maxContainerDepth = mode == MODE_ARRAY ? maxDepth - 1 : maxDepth;
        if (1 > maxContainerDepth) {
            throw streamError(pos, "Exceeds depth limit for parsing",
                    "nesting depth within the configured limit");
        }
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
                        if (++depth > maxContainerDepth) {
                            throw streamError(scan - 1, "Exceeds depth limit for parsing",
                                    "nesting depth within the configured limit");
                        }
                    } else if (c == '}' || c == ']') {
                        if (--depth == 0) {
                            if (maxRecordSize >= 0 && scan - pos > maxRecordSize) {
                                throw recordSizeError(pos + (int) maxRecordSize, scan - pos);
                            }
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
            if (maxRecordSize >= 0 && relScan >= maxRecordSize) {
                throw recordSizeError(pos + (int) maxRecordSize, -1L);
            }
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
                    if (maxRecordSize >= 0 && scan - pos > maxRecordSize) {
                        throw recordSizeError(pos + (int) maxRecordSize, scan - pos);
                    }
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
                        if (maxRecordSize >= 0 && scan - pos > maxRecordSize) {
                            throw recordSizeError(pos + (int) maxRecordSize, scan - pos);
                        }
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
            if (maxRecordSize >= 0 && relScan >= maxRecordSize) {
                throw recordSizeError(pos + (int) maxRecordSize, -1L);
            }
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
                    if (maxRecordSize >= 0 && scan - pos > maxRecordSize) {
                        throw recordSizeError(pos + (int) maxRecordSize, scan - pos);
                    }
                    frameStart = pos;
                    frameEnd = scan;
                    pos = scan;
                    return;
                }
                scan++;
            }
            int relScan = scan - pos;
            if (maxRecordSize >= 0 && relScan > maxRecordSize) {
                throw recordSizeError(pos + (int) maxRecordSize, -1L);
            }
            if (!refill(pos)) {
                if (maxRecordSize >= 0 && relScan > maxRecordSize) {
                    throw recordSizeError(pos + (int) maxRecordSize, relScan);
                }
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
            if (mode != MODE_LINES) {
                advancePosition(keepFrom);
            }
            if (live > 0) System.arraycopy(buf, keepFrom, buf, 0, live);
            pos -= keepFrom;
            limit = live;
        }
        if (limit == buf.length) {
            int capLimit = maxRecordSize >= 0
                    ? (int) Math.min(Integer.MAX_VALUE - 8, Math.max((long) buf.length, maxRecordSize + 2))
                    : Integer.MAX_VALUE - 8;
            int newLen = buf.length <= capLimit / 2 ? buf.length * 2 : capLimit;
            if (newLen == buf.length) {
                if (maxRecordSize >= 0) {
                    throw recordSizeError(pos + (int) Math.min(limit - pos, maxRecordSize), -1L);
                }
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
