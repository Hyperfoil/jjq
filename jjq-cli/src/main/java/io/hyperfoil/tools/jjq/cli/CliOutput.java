package io.hyperfoil.tools.jjq.cli;

import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;

/**
 * Buffered byte output sink for CLI results. Values are serialized directly
 * into a reusable {@link ByteOutput}; bytes are drained to the underlying
 * stream at a 1 MiB cadence (or after every value when {@code flushPerRecord}
 * is set for live stdin streaming / {@code --unbuffered}).
 */
final class CliOutput implements Closeable {

    static final int FLUSH_THRESHOLD = 1 << 20;
    private static final int INITIAL_BUFFER = 64 * 1024;

    private final OutputStream stream;
    private final ByteOutput buffer = new ByteOutput(INITIAL_BUFFER);
    private final CliFormatter formatter;
    private final boolean flushPerRecord;

    CliOutput(OutputStream stream, CliFormatter formatter, boolean flushPerRecord) {
        this.stream = stream;
        this.formatter = formatter;
        this.flushPerRecord = flushPerRecord;
    }

    void writeValue(JqValue value, boolean firstOutput) throws IOException {
        formatter.appendValue(value, firstOutput, buffer);
        if (flushPerRecord || buffer.size() >= FLUSH_THRESHOLD) {
            drain(true);
        }
    }

    /** Write pre-formatted bytes (used by parallel chunks in order). */
    void writeRaw(byte[] data, int offset, int length) throws IOException {
        if (length == 0) return;
        if (buffer.size() > 0 && buffer.size() + length > FLUSH_THRESHOLD) {
            drain(true);
        }
        if (buffer.size() == 0 && length >= FLUSH_THRESHOLD) {
            stream.write(data, offset, length);
            stream.flush();
            return;
        }
        buffer.writeBytes(data, offset, length);
        if (flushPerRecord || buffer.size() >= FLUSH_THRESHOLD) {
            drain(true);
        }
    }

    void flush() throws IOException {
        drain(true);
    }

    @Override
    public void close() throws IOException {
        drain(true);
        stream.flush();
    }

    private void drain(boolean flush) throws IOException {
        int size = buffer.size();
        if (size == 0) {
            if (flush) stream.flush();
            return;
        }
        byte[] data = buffer.rawBytes();
        size = buffer.size();
        stream.write(data, 0, size);
        buffer.reset();
        if (flush) stream.flush();
    }
}
