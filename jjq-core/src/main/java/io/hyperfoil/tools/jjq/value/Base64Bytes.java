package io.hyperfoil.tools.jjq.value;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;

/**
 * Zero-allocation byte-direct RFC 4648 Base64 encoding and decoding for
 * {@code byte[]} and {@link ByteBuffer} (issue #354).
 *
 * <p>Uses a size-tiered hybrid kernel tuned on HotSpot C2 (Temurin 27):</p>
 * <ul>
 *   <li><b>Small payloads</b> use in-place LUT kernels directly on input/output
 *       {@code byte[]} with zero pool lookup, zero copying, and zero
 *       {@link String} allocation.</li>
 *   <li><b>Medium and large payloads</b> reuse L1-resident chunk buffers from a
 *       virtual-thread-safe {@link HybridPool} to invoke JDK
 *       {@link Base64.Encoder#encode(byte[], byte[])} and
 *       {@link Base64.Decoder#decode(byte[], byte[])}, harnessing HotSpot's
 *       AVX-512/AVX2 {@code encodeBlock}/{@code decodeBlock} intrinsics while
 *       maintaining 0 B/op allocation on encoding and single-allocation exact
 *       {@code byte[]} output on decoding.</li>
 * </ul>
 *
 * <p>Encoding writes opening {@code "}, Base64 bytes (with {@code =}/{@code ==}
 * padding), and closing {@code "} directly into {@link ByteOutput#buf} with a
 * single exact-length {@link ByteOutput#ensureCapacity} call (preserving
 * zero-copy {@link ByteOutput#forExactSize}) and zero JSON escape scanning.</p>
 *
 * <p>Decoding scans directly from {@link JqValues.JsonByteReader}'s UTF-8
 * {@code byte[]} into a single exact-size destination {@code byte[]} without
 * allocating an intermediate {@link String}. On non-canonical inputs (legacy
 * JSON number arrays, CR/LF-broken or whitespace-padded Base64, unpadded
 * Base64, JSON escapes, invalid characters/padding, or {@code maxStringLength}
 * exceeded), returns {@code null} without modifying {@code r.pos} so callers
 * fall back cleanly to the tree path with identical semantics and diagnostics.</p>
 */
final class Base64Bytes {

    private static final byte[] EMPTY_BYTES = new byte[0];

    private static final Base64.Encoder JDK_ENCODER = Base64.getEncoder();
    private static final Base64.Decoder JDK_DECODER = Base64.getDecoder();

    private static final VarHandle INT_BE =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);

    /** Maximum raw byte length whose Base64 + quotes fits in a Java {@code byte[]}. */
    private static final int MAX_ENCODE_LEN = ((Integer.MAX_VALUE - 10) / 4) * 3;

    /** Minimum raw bytes to use pooled SIMD encode. */
    private static final int SIMD_ENCODE_DIRECT_MIN = 192;
    /** Minimum raw bytes to use chunked SIMD encode for slices / direct ByteBuffers. */
    private static final int SIMD_ENCODE_CHUNK_MIN = 192;
    /** Minimum Base64 chars to use chunked SIMD decode. */
    private static final int SIMD_DECODE_CHUNK_MIN = 256;

    private static final int RAW_LARGE = 6144;
    private static final int B64_LARGE = 8192;
    private static final int RAW_MED = 3072;
    private static final int B64_MED = 4096;
    private static final int RAW_SMALL = 768;
    private static final int B64_SMALL = 1024;
    private static final int RAW_TINY = 192;
    private static final int B64_TINY = 256;

    /** Standard RFC 4648 Base64 encoding alphabet (64 bytes, 1 cache line). */
    private static final byte[] TO_BASE64 = {
            'A', 'B', 'C', 'D', 'E', 'F', 'G', 'H', 'I', 'J', 'K', 'L', 'M',
            'N', 'O', 'P', 'Q', 'R', 'S', 'T', 'U', 'V', 'W', 'X', 'Y', 'Z',
            'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'k', 'l', 'm',
            'n', 'o', 'p', 'q', 'r', 's', 't', 'u', 'v', 'w', 'x', 'y', 'z',
            '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', '+', '/'
    };

    /**
     * Pre-shifted RFC 4648 Base64 decode lookup tables (4 x 1 KB, L1d-resident).
     * Valid alphabet bytes map to {@code v << 18}, {@code v << 12}, {@code v << 6},
     * and {@code v}; all invalid bytes (including {@code '='}, whitespace,
     * {@code '\\'}, and non-ASCII) map to {@code -1} (sign bit set), allowing
     * shift-free quartet assembly and single-OR error accumulation.
     */
    private static final int[] DEC0 = new int[256];
    private static final int[] DEC1 = new int[256];
    private static final int[] DEC2 = new int[256];
    private static final int[] DEC3 = new int[256];

    static {
        Arrays.fill(DEC0, -1);
        Arrays.fill(DEC1, -1);
        Arrays.fill(DEC2, -1);
        Arrays.fill(DEC3, -1);
        for (int i = 0; i < TO_BASE64.length; i++) {
            int c = TO_BASE64[i] & 0xFF;
            DEC0[c] = i << 18;
            DEC1[c] = i << 12;
            DEC2[c] = i << 6;
            DEC3[c] = i;
        }
    }

    /**
     * L1d-resident fixed-size chunk buffers for harnessing HotSpot's Base64
     * SIMD intrinsics without per-call heap allocation. Allocated lazily only
     * on threads that encode/decode medium or large payloads.
     */
    private static final class Scratch {
        final byte[] rawLarge = new byte[RAW_LARGE];
        final byte[] b64Large = new byte[B64_LARGE];
        final byte[] rawMed = new byte[RAW_MED];
        final byte[] b64Med = new byte[B64_MED];
        final byte[] rawSmall = new byte[RAW_SMALL];
        final byte[] b64Small = new byte[B64_SMALL];
        final byte[] rawTiny = new byte[RAW_TINY];
        final byte[] b64Tiny = new byte[B64_TINY];
    }

    private static final HybridPool<Scratch> SCRATCH_POOL =
            new HybridPool<>(Scratch::new, s -> true);

    private Base64Bytes() {}

    // ========================================================================
    //  Direct byte[] / ByteBuffer encoders (0 B/op, no escape scan)
    // ========================================================================

    static void writeBase64(ByteOutput out, byte[] src, int off, int len) {
        if (src == null) {
            out.writeNull();
            return;
        }
        Objects.checkFromIndexSize(off, len, src.length);
        if (len == 0) {
            out.writeTwoBytes('"', '"');
            return;
        }
        if (len > MAX_ENCODE_LEN) {
            throw new IllegalArgumentException("Base64 payload too large: " + len);
        }
        int encLen = ((len + 2) / 3) * 4;
        out.ensureCapacity(encLen + 2);
        byte[] dst = out.buf;
        int p = out.pos;
        dst[p++] = '"';
        if (off == 0 && len == src.length && len >= SIMD_ENCODE_DIRECT_MIN && len <= RAW_LARGE) {
            Scratch s = SCRATCH_POOL.acquire();
            try {
                int n = JDK_ENCODER.encode(src, s.b64Large);
                System.arraycopy(s.b64Large, 0, dst, p, n);
                p += n;
            } finally {
                SCRATCH_POOL.release(s);
            }
        } else if (len >= SIMD_ENCODE_CHUNK_MIN) {
            p = encodeBytesChunked(src, off, off + len, dst, p);
        } else {
            p = encodeLut(src, off, off + len, dst, p);
        }
        dst[p++] = '"';
        out.pos = p;
    }

    static void writeBase64(ByteOutput out, ByteBuffer buf) {
        if (buf == null) {
            out.writeNull();
            return;
        }
        int pos = buf.position();
        int len = buf.remaining();
        if (len == 0) {
            out.writeTwoBytes('"', '"');
            return;
        }
        if (buf.hasArray()) {
            writeBase64(out, buf.array(), buf.arrayOffset() + pos, len);
            return;
        }
        if (len > MAX_ENCODE_LEN) {
            throw new IllegalArgumentException("Base64 payload too large: " + len);
        }
        int encLen = ((len + 2) / 3) * 4;
        out.ensureCapacity(encLen + 2);
        byte[] dst = out.buf;
        int p = out.pos;
        dst[p++] = '"';
        int i = pos;
        int end = pos + len;
        if (len >= SIMD_ENCODE_CHUNK_MIN) {
            Scratch s = SCRATCH_POOL.acquire();
            try {
                while (end - i >= RAW_LARGE) {
                    buf.get(i, s.rawLarge, 0, RAW_LARGE);
                    JDK_ENCODER.encode(s.rawLarge, s.b64Large);
                    System.arraycopy(s.b64Large, 0, dst, p, B64_LARGE);
                    i += RAW_LARGE;
                    p += B64_LARGE;
                }
                while (end - i >= RAW_MED) {
                    buf.get(i, s.rawMed, 0, RAW_MED);
                    JDK_ENCODER.encode(s.rawMed, s.b64Med);
                    System.arraycopy(s.b64Med, 0, dst, p, B64_MED);
                    i += RAW_MED;
                    p += B64_MED;
                }
                while (end - i >= RAW_SMALL) {
                    buf.get(i, s.rawSmall, 0, RAW_SMALL);
                    JDK_ENCODER.encode(s.rawSmall, s.b64Small);
                    System.arraycopy(s.b64Small, 0, dst, p, B64_SMALL);
                    i += RAW_SMALL;
                    p += B64_SMALL;
                }
                while (end - i >= RAW_TINY) {
                    buf.get(i, s.rawTiny, 0, RAW_TINY);
                    JDK_ENCODER.encode(s.rawTiny, s.b64Tiny);
                    System.arraycopy(s.b64Tiny, 0, dst, p, B64_TINY);
                    i += RAW_TINY;
                    p += B64_TINY;
                }
                int rem = end - i;
                if (rem > 0) {
                    buf.get(i, s.rawTiny, 0, rem);
                    p = encodeLut(s.rawTiny, 0, rem, dst, p);
                    i = end;
                }
            } finally {
                SCRATCH_POOL.release(s);
            }
        } else {
            p = encodeBufferLut(buf, i, end, dst, p);
        }
        dst[p++] = '"';
        out.pos = p;
    }

    private static int encodeBytesChunked(byte[] src, int i, int end, byte[] dst, int p) {
        Scratch s = SCRATCH_POOL.acquire();
        try {
            while (end - i >= RAW_LARGE) {
                System.arraycopy(src, i, s.rawLarge, 0, RAW_LARGE);
                JDK_ENCODER.encode(s.rawLarge, s.b64Large);
                System.arraycopy(s.b64Large, 0, dst, p, B64_LARGE);
                i += RAW_LARGE;
                p += B64_LARGE;
            }
            while (end - i >= RAW_MED) {
                System.arraycopy(src, i, s.rawMed, 0, RAW_MED);
                JDK_ENCODER.encode(s.rawMed, s.b64Med);
                System.arraycopy(s.b64Med, 0, dst, p, B64_MED);
                i += RAW_MED;
                p += B64_MED;
            }
            while (end - i >= RAW_SMALL) {
                System.arraycopy(src, i, s.rawSmall, 0, RAW_SMALL);
                JDK_ENCODER.encode(s.rawSmall, s.b64Small);
                System.arraycopy(s.b64Small, 0, dst, p, B64_SMALL);
                i += RAW_SMALL;
                p += B64_SMALL;
            }
            while (end - i >= RAW_TINY) {
                System.arraycopy(src, i, s.rawTiny, 0, RAW_TINY);
                JDK_ENCODER.encode(s.rawTiny, s.b64Tiny);
                System.arraycopy(s.b64Tiny, 0, dst, p, B64_TINY);
                i += RAW_TINY;
                p += B64_TINY;
            }
        } finally {
            SCRATCH_POOL.release(s);
        }
        return encodeLut(src, i, end, dst, p);
    }

    /**
     * 64-byte LUT 3->4 Base64 encoder for small payloads and chunk tails.
     * Writes exact Base64 bytes (with {@code =}/{@code ==} padding) into {@code dst[p..]}
     * and returns the updated {@code p}.
     */
    static int encodeLut(byte[] src, int off, int end, byte[] dst, int p) {
        byte[] tbl = TO_BASE64;
        int i = off;
        int tripletsEnd = end - 2;
        while (i < tripletsEnd) {
            int bits = ((src[i] & 0xFF) << 16)
                    | ((src[i + 1] & 0xFF) << 8)
                    | (src[i + 2] & 0xFF);
            int packed = ((tbl[(bits >>> 18) & 0x3F] & 0xFF) << 24)
                    | ((tbl[(bits >>> 12) & 0x3F] & 0xFF) << 16)
                    | ((tbl[(bits >>> 6) & 0x3F] & 0xFF) << 8)
                    | (tbl[bits & 0x3F] & 0xFF);
            INT_BE.set(dst, p, packed);
            i += 3;
            p += 4;
        }
        int rem = end - i;
        if (rem == 1) {
            int b0 = src[i] & 0xFF;
            dst[p] = tbl[b0 >>> 2];
            dst[p + 1] = tbl[(b0 & 0x03) << 4];
            dst[p + 2] = '=';
            dst[p + 3] = '=';
            p += 4;
        } else if (rem == 2) {
            int b0 = src[i] & 0xFF;
            int b1 = src[i + 1] & 0xFF;
            dst[p] = tbl[b0 >>> 2];
            dst[p + 1] = tbl[((b0 & 0x03) << 4) | (b1 >>> 4)];
            dst[p + 2] = tbl[(b1 & 0x0F) << 2];
            dst[p + 3] = '=';
            p += 4;
        }
        return p;
    }

    private static int encodeBufferLut(ByteBuffer buf, int i, int end, byte[] dst, int p) {
        byte[] tbl = TO_BASE64;
        int tripletsEnd = end - 2;
        while (i < tripletsEnd) {
            int bits = ((buf.get(i) & 0xFF) << 16)
                    | ((buf.get(i + 1) & 0xFF) << 8)
                    | (buf.get(i + 2) & 0xFF);
            int packed = ((tbl[(bits >>> 18) & 0x3F] & 0xFF) << 24)
                    | ((tbl[(bits >>> 12) & 0x3F] & 0xFF) << 16)
                    | ((tbl[(bits >>> 6) & 0x3F] & 0xFF) << 8)
                    | (tbl[bits & 0x3F] & 0xFF);
            INT_BE.set(dst, p, packed);
            i += 3;
            p += 4;
        }
        int rem = end - i;
        if (rem == 1) {
            int b0 = buf.get(i) & 0xFF;
            dst[p] = tbl[b0 >>> 2];
            dst[p + 1] = tbl[(b0 & 0x03) << 4];
            dst[p + 2] = '=';
            dst[p + 3] = '=';
            p += 4;
        } else if (rem == 2) {
            int b0 = buf.get(i) & 0xFF;
            int b1 = buf.get(i + 1) & 0xFF;
            dst[p] = tbl[b0 >>> 2];
            dst[p + 1] = tbl[((b0 & 0x03) << 4) | (b1 >>> 4)];
            dst[p + 2] = tbl[(b1 & 0x0F) << 2];
            dst[p + 3] = '=';
            p += 4;
        }
        return p;
    }

    // ========================================================================
    //  Direct byte[] Base64 decoder (zero intermediate String allocation)
    // ========================================================================

    /**
     * Decode a canonical quoted RFC 4648 Base64 string directly from {@code r.data}
     * into an exact-size {@code byte[]}. Returns {@code null} without modifying
     * {@code r.pos} on any non-canonical, whitespace-containing, unpadded, escaped,
     * malformed, or over-{@code maxStringLength} input.
     */
    static byte[] readBase64(JqValues.JsonByteReader r) {
        byte[] d = r.data;
        int p = r.pos;
        int end = r.end;
        if (p >= end || d[p] != '"') {
            return null;
        }
        int start = p + 1;
        if (start < end && d[start] == '"') {
            r.pos = start + 1;
            return EMPTY_BYTES;
        }
        int q = findClosingQuote(d, start, end);
        if (q < 0) {
            return null;
        }
        int len = q - start;
        if (r.maxStringLength >= 0 && len > r.maxStringLength) {
            return null;
        }
        if ((len & 3) != 0) {
            return null;
        }
        int pad = 0;
        if (d[q - 1] == '=') {
            pad = (d[q - 2] == '=') ? 2 : 1;
        }
        int outLen = (len >>> 2) * 3 - pad;
        byte[] out = new byte[outLen];
        int fullEnd = pad == 0 ? q : q - 4;
        int i = start;
        int o = 0;

        if (fullEnd - i >= SIMD_DECODE_CHUNK_MIN) {
            int nextI = decodeBytesChunked(d, i, fullEnd, out);
            if (nextI < 0) {
                return null;
            }
            o = ((nextI - i) >>> 2) * 3;
            i = nextI;
        }

        int[] d0 = DEC0;
        int[] d1 = DEC1;
        int[] d2 = DEC2;
        int[] d3 = DEC3;
        int err = 0;
        while (i < fullEnd) {
            int bits = d0[d[i] & 0xFF]
                    | d1[d[i + 1] & 0xFF]
                    | d2[d[i + 2] & 0xFF]
                    | d3[d[i + 3] & 0xFF];
            err |= bits;
            out[o] = (byte) (bits >> 16);
            out[o + 1] = (byte) (bits >> 8);
            out[o + 2] = (byte) bits;
            i += 4;
            o += 3;
        }
        if (pad == 1) {
            int bits = d0[d[i] & 0xFF]
                    | d1[d[i + 1] & 0xFF]
                    | d2[d[i + 2] & 0xFF];
            err |= bits;
            out[o] = (byte) (bits >> 16);
            out[o + 1] = (byte) (bits >> 8);
        } else if (pad == 2) {
            int bits = d0[d[i] & 0xFF]
                    | d1[d[i + 1] & 0xFF];
            err |= bits;
            out[o] = (byte) (bits >> 16);
        }
        if (err < 0) {
            return null;
        }
        r.pos = q + 1;
        return out;
    }

    /**
     * Out-of-line chunked SIMD Base64 decode (mirrors {@link #encodeBytesChunked}):
     * keeps {@link #readBase64} small and exception-handler-free for short payloads
     * (&lt; {@value #SIMD_DECODE_CHUNK_MIN} Base64 chars) on both HotSpot C2 and
     * GraalVM Native Image AOT. Returns the updated input offset, or {@code -1} on
     * invalid input.
     */
    private static int decodeBytesChunked(byte[] d, int i, int fullEnd, byte[] out) {
        int o = 0;
        Scratch s = SCRATCH_POOL.acquire();
        try {
            while (fullEnd - i >= B64_LARGE) {
                System.arraycopy(d, i, s.b64Large, 0, B64_LARGE);
                if (o == 0) {
                    if (JDK_DECODER.decode(s.b64Large, out) != RAW_LARGE) {
                        return -1;
                    }
                } else {
                    if (JDK_DECODER.decode(s.b64Large, s.rawLarge) != RAW_LARGE) {
                        return -1;
                    }
                    System.arraycopy(s.rawLarge, 0, out, o, RAW_LARGE);
                }
                i += B64_LARGE;
                o += RAW_LARGE;
            }
            while (fullEnd - i >= B64_MED) {
                System.arraycopy(d, i, s.b64Med, 0, B64_MED);
                if (o == 0) {
                    if (JDK_DECODER.decode(s.b64Med, out) != RAW_MED) {
                        return -1;
                    }
                } else {
                    if (JDK_DECODER.decode(s.b64Med, s.rawMed) != RAW_MED) {
                        return -1;
                    }
                    System.arraycopy(s.rawMed, 0, out, o, RAW_MED);
                }
                i += B64_MED;
                o += RAW_MED;
            }
            while (fullEnd - i >= B64_SMALL) {
                System.arraycopy(d, i, s.b64Small, 0, B64_SMALL);
                if (o == 0) {
                    if (JDK_DECODER.decode(s.b64Small, out) != RAW_SMALL) {
                        return -1;
                    }
                } else {
                    if (JDK_DECODER.decode(s.b64Small, s.rawSmall) != RAW_SMALL) {
                        return -1;
                    }
                    System.arraycopy(s.rawSmall, 0, out, o, RAW_SMALL);
                }
                i += B64_SMALL;
                o += RAW_SMALL;
            }
            while (fullEnd - i >= B64_TINY) {
                System.arraycopy(d, i, s.b64Tiny, 0, B64_TINY);
                if (o == 0) {
                    if (JDK_DECODER.decode(s.b64Tiny, out) != RAW_TINY) {
                        return -1;
                    }
                } else {
                    if (JDK_DECODER.decode(s.b64Tiny, s.rawTiny) != RAW_TINY) {
                        return -1;
                    }
                    System.arraycopy(s.rawTiny, 0, out, o, RAW_TINY);
                }
                i += B64_TINY;
                o += RAW_TINY;
            }
            return i;
        } catch (IllegalArgumentException invalid) {
            return -1;
        } finally {
            SCRATCH_POOL.release(s);
        }
    }

    private static int findClosingQuote(byte[] d, int i, int end) {
        while (i + 32 <= end) {
            long h0 = SwarUtil.applyPattern(SwarUtil.loadLong(d, i), SwarUtil.QUOTE_PATTERN);
            long h1 = SwarUtil.applyPattern(SwarUtil.loadLong(d, i + 8), SwarUtil.QUOTE_PATTERN);
            long h2 = SwarUtil.applyPattern(SwarUtil.loadLong(d, i + 16), SwarUtil.QUOTE_PATTERN);
            long h3 = SwarUtil.applyPattern(SwarUtil.loadLong(d, i + 24), SwarUtil.QUOTE_PATTERN);
            if ((h0 | h1 | h2 | h3) != 0L) {
                if (h0 != 0L) return i + SwarUtil.getIndex(h0);
                if (h1 != 0L) return i + 8 + SwarUtil.getIndex(h1);
                if (h2 != 0L) return i + 16 + SwarUtil.getIndex(h2);
                return i + 24 + SwarUtil.getIndex(h3);
            }
            i += 32;
        }
        while (i + 8 <= end) {
            long hits = SwarUtil.applyPattern(SwarUtil.loadLong(d, i), SwarUtil.QUOTE_PATTERN);
            if (hits != 0L) {
                return i + SwarUtil.getIndex(hits);
            }
            i += 8;
        }
        while (i < end) {
            if (d[i] == '"') {
                return i;
            }
            i++;
        }
        return -1;
    }
}
