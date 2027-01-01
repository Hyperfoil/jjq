package io.hyperfoil.tools.jjq.value;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * High-speed raw JSON whitespace minifier (issue #378 #3): strips JSON
 * whitespace ({@code ' '}, {@code '\t'}, {@code '\n'}, {@code '\r'}) outside
 * quoted strings while preserving string interiors and non-whitespace tokens
 * verbatim.
 *
 * <p>Dispatches to the optional {@link JsonMinifyKernel} SPI (AVX-512
 * {@code ByteVector.compress} / {@code vpcompressb} in {@code jjq-vector})
 * when available and enabled, falling back cleanly to a bulk-copy SWAR scalar
 * implementation in {@code jjq-core}.</p>
 */
final class JsonMinifier {

    private static final JsonMinifyKernel MINIFY_KERNEL = loadMinifyKernel();

    private static JsonMinifyKernel loadMinifyKernel() {
        try {
            var it = java.util.ServiceLoader.load(JsonMinifyKernel.class).iterator();
            return it.hasNext() ? it.next() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private JsonMinifier() {}

    static boolean hasActiveKernel() {
        JsonMinifyKernel k = MINIFY_KERNEL;
        return k != null && k.isEnabled();
    }

    /**
     * Minify {@code src[srcOffset .. srcOffset + length)} into
     * {@code dst[dstOffset ..)}, returning the number of bytes written, or
     * throwing {@link JsonParseException} if the input ends inside an
     * unterminated string.
     */
    static int minify(byte[] src, int srcOffset, int length, byte[] dst, int dstOffset) {
        Objects.requireNonNull(src, "src");
        Objects.requireNonNull(dst, "dst");
        Objects.checkFromIndexSize(srcOffset, length, src.length);
        Objects.checkFromIndexSize(dstOffset, length, dst.length);
        if (src == dst && dstOffset > srcOffset && dstOffset < srcOffset + length) {
            throw new IllegalArgumentException(
                    "Overlapping destination offset must not exceed source offset for in-place minify");
        }
        if (length == 0) return 0;
        JsonMinifyKernel kernel = MINIFY_KERNEL;
        if (kernel != null && kernel.isEnabled()) {
            int n = kernel.minify(src, srcOffset, length, dst, dstOffset);
            if (n >= 0) return n;
        }
        int n = minifyScalar(src, srcOffset, length, dst, dstOffset);
        if (n < 0) {
            throw JsonDiagnostics.error(src, srcOffset, srcOffset + length, srcOffset + length,
                    "Unterminated string", "closing '\"'");
        }
        return n;
    }

    /** Minify into a freshly allocated exact-sized {@code byte[]}, pooling scratch up to 1 MiB. */
    static byte[] minifyToBytes(byte[] src, int offset, int length) {
        Objects.requireNonNull(src, "src");
        Objects.checkFromIndexSize(offset, length, src.length);
        if (length == 0) return new byte[0];
        if (length <= JqValues.SERIALIZE_BUFFER_MAX_RETAINED) {
            ByteOutput scratch = JqValues.acquireByteBuffer();
            try {
                if (scratch.buf.length < length) {
                    scratch.reserveReset(length);
                }
                int n = minify(src, offset, length, scratch.buf, 0);
                return Arrays.copyOf(scratch.buf, n);
            } finally {
                JqValues.discardByteBuffer(scratch);
            }
        }
        byte[] dst = new byte[length];
        int n = minify(src, offset, length, dst, 0);
        return n == length ? dst : Arrays.copyOf(dst, n);
    }

    /** Minify directly to a UTF-8 {@link String} with zero intermediate {@code byte[]} allocation up to 1 MiB. */
    static String minifyToString(byte[] src, int offset, int length) {
        Objects.requireNonNull(src, "src");
        Objects.checkFromIndexSize(offset, length, src.length);
        if (length == 0) return "";
        if (length <= JqValues.SERIALIZE_BUFFER_MAX_RETAINED) {
            ByteOutput scratch = JqValues.acquireByteBuffer();
            try {
                if (scratch.buf.length < length) {
                    scratch.reserveReset(length);
                }
                int n = minify(src, offset, length, scratch.buf, 0);
                return new String(scratch.buf, 0, n, StandardCharsets.UTF_8);
            } finally {
                JqValues.discardByteBuffer(scratch);
            }
        }
        byte[] dst = new byte[length];
        int n = minify(src, offset, length, dst, 0);
        return new String(dst, 0, n, StandardCharsets.UTF_8);
    }

    /** Minify directly into an {@link OutputStream} with zero intermediate {@code byte[]} allocation up to 1 MiB. */
    static void minifyTo(byte[] src, int offset, int length, OutputStream out) throws IOException {
        Objects.requireNonNull(src, "src");
        Objects.requireNonNull(out, "out");
        Objects.checkFromIndexSize(offset, length, src.length);
        if (length == 0) return;
        if (length <= JqValues.SERIALIZE_BUFFER_MAX_RETAINED) {
            ByteOutput scratch = JqValues.acquireByteBuffer();
            try {
                if (scratch.buf.length < length) {
                    scratch.reserveReset(length);
                }
                int n = minify(src, offset, length, scratch.buf, 0);
                out.write(scratch.buf, 0, n);
                return;
            } finally {
                JqValues.discardByteBuffer(scratch);
            }
        }
        byte[] dst = new byte[length];
        int n = minify(src, offset, length, dst, 0);
        out.write(dst, 0, n);
    }

    /** Minify directly into {@code out}'s backing buffer with zero intermediate allocation. */
    static void minifyInto(byte[] src, int offset, int length, ByteOutput out) {
        Objects.requireNonNull(src, "src");
        Objects.requireNonNull(out, "out");
        Objects.checkFromIndexSize(offset, length, src.length);
        if (length == 0) return;
        out.ensureCapacity(length);
        int n = minify(src, offset, length, out.buf, out.pos);
        out.pos += n;
    }

    /**
     * Minify into a {@link JqValues.SerializedBytes} without trimming the
     * trailing whitespace slack (zero {@code Arrays.copyOf} copy).
     */
    static JqValues.SerializedBytes minifyToSerializedBytes(byte[] src, int offset, int length) {
        byte[] dst = new byte[length];
        int n = minify(src, offset, length, dst, 0);
        return new JqValues.SerializedBytes(dst, n);
    }

    /**
     * Portable scalar SWAR minifier: bulk-copies maximal whitespace-free spans
     * (including entire quoted strings scanned 8 bytes at a time via SWAR) and
     * skips outside-string JSON whitespace.
     *
     * @return written byte count, or {@code -1} on unterminated string
     */
    static int minifyScalar(byte[] src, int srcOffset, int length, byte[] dst, int dstOffset) {
        final int end = srcOffset + length;
        int p = srcOffset;
        int out = dstOffset;
        int runStart = p;

        while (p < end) {
            byte b = src[p];
            if (b == ' ' || b == '\n' || b == '\r' || b == '\t') {
                int runLen = p - runStart;
                if (runLen > 0) {
                    if (src != dst || out != runStart) {
                        System.arraycopy(src, runStart, dst, out, runLen);
                    }
                    out += runLen;
                }
                p++;
                while (p < end) {
                    byte w = src[p];
                    if (w != ' ' && w != '\n' && w != '\r' && w != '\t') break;
                    p++;
                }
                runStart = p;
                continue;
            }
            if (b == '"') {
                p = skipQuotedStringSwar(src, p + 1, end);
                if (p < 0) return -1;
                continue;
            }
            p++;
        }

        int tailLen = end - runStart;
        if (tailLen > 0) {
            if (src != dst || out != runStart) {
                System.arraycopy(src, runStart, dst, out, tailLen);
            }
            out += tailLen;
        }
        return out - dstOffset;
    }

    /** Advance past a quoted string body starting at {@code p} (right after opening {@code '"'}). */
    private static int skipQuotedStringSwar(byte[] d, int p, int end) {
        while (p < end) {
            while (p + 8 <= end) {
                long word = SwarUtil.loadLong(d, p);
                long hit = SwarUtil.applyPattern(word, SwarUtil.QUOTE_PATTERN)
                        | SwarUtil.applyPattern(word, SwarUtil.BACKSLASH_PATTERN);
                if (hit != 0L) {
                    p += Long.numberOfTrailingZeros(hit) >>> 3;
                    break;
                }
                p += 8;
            }
            if (p >= end) return -1;
            byte c = d[p];
            if (c == '"') return p + 1;
            if (c == '\\') {
                p += 2;
                if (p > end) return -1;
                continue;
            }
            p++;
        }
        return -1;
    }
}
