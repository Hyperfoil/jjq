package io.hyperfoil.tools.jjq.vector;

import io.hyperfoil.tools.jjq.value.JsonMinifyKernel;
import jdk.incubator.vector.ByteVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

import java.util.Objects;

/**
 * Vector API raw JSON whitespace minifier (issue #378 #3): strips JSON
 * whitespace ({@code ' '}, {@code '\t'}, {@code '\n'}, {@code '\r'}) outside
 * quoted strings using AVX-512 {@link ByteVector#compress} ({@code vpcompressb})
 * on 512-bit CPUs and 2×256-bit vector compression on AVX2 CPUs.
 *
 * <p>Already-compact 64-byte / 32-byte blocks ({@code (ws & ~inString) == 0})
 * bypass compression and issue a straight vector store; blocks containing
 * outside-string whitespace pack the kept bytes in one {@code vpcompressb}
 * instruction and advance {@code out} by {@code popcnt(keepMask)}. Because
 * {@code out - dstOffset <= pos - srcOffset} holds inductively, every full
 * block store is guaranteed in-bounds for {@code dst.length - dstOffset >= length}
 * and safe for in-place compaction ({@code src == dst && dstOffset <= srcOffset}).</p>
 */
public final class VectorMinifyKernel implements JsonMinifyKernel {

    private static final int VECTOR_BITS = VectorSupport.preferredBits();
    private static final VectorSpecies<Byte> B512 = ByteVector.SPECIES_512;
    private static final VectorSpecies<Byte> B256 = ByteVector.SPECIES_256;

    private static final long EVEN_BITS = 0x5555_5555_5555_5555L;
    private static final long ODD_BITS = ~EVEN_BITS;

    private static final ByteVector WS_TABLE_512 = makeTable(B512,
            new byte[]{' ', 2, 1, 1, 1, 1, 1, 1, 1, '\t', '\n', 1, 1, '\r', 1, 1});
    private static final ByteVector WS_TABLE_256 = makeTable(B256,
            new byte[]{' ', 2, 1, 1, 1, 1, 1, 1, 1, '\t', '\n', 1, 1, '\r', 1, 1});

    @Override
    public boolean isEnabled() {
        return VectorKernels.isSupported() && VECTOR_BITS >= 256;
    }

    @Override
    public int minify(byte[] src, int srcOffset, int length, byte[] dst, int dstOffset) {
        return minifyWithWidth(src, srcOffset, length, dst, dstOffset, VECTOR_BITS);
    }

    /** Package-private hook allowing tests to verify both 512-bit and 256-bit paths. */
    static int minifyWithWidth(byte[] src, int srcOffset, int length,
                               byte[] dst, int dstOffset, int vectorBits) {
        if (vectorBits >= 512) {
            return minify512(src, srcOffset, length, dst, dstOffset);
        }
        if (vectorBits >= 256) {
            return minify256(src, srcOffset, length, dst, dstOffset);
        }
        return -1;
    }

    private static int minify512(byte[] src, int srcOffset, int length, byte[] dst, int dstOffset) {
        Objects.checkFromIndexSize(srcOffset, length, src.length);
        Objects.checkFromIndexSize(dstOffset, length, dst.length);
        final ByteVector wsTable = WS_TABLE_512;
        int pos = srcOffset;
        final int end = srcOffset + length;
        int out = dstOffset;
        long prevInString = 0L;
        long prevEscaped = 0L;

        while (pos + 64 <= end) {
            ByteVector chunk = ByteVector.fromArray(B512, src, pos);

            long rawBs = chunk.compare(VectorOperators.EQ, (byte) '\\').toLong();
            long escaped;
            if (rawBs == 0L) {
                escaped = prevEscaped;
                prevEscaped = 0L;
            } else {
                long bs = rawBs & ~prevEscaped;
                long follows = (bs << 1) | prevEscaped;
                long oddStarts = bs & ODD_BITS & ~follows;
                long seq = oddStarts + bs;
                prevEscaped = ((oddStarts & bs) | ((oddStarts | bs) & ~seq)) >>> 63;
                escaped = (EVEN_BITS ^ (seq << 1)) & follows;
            }

            long quote = chunk.compare(VectorOperators.EQ, (byte) '"').toLong() & ~escaped;
            long inString = prefixXor(quote) ^ prevInString;
            prevInString = inString >> 63;

            ByteVector lowNib = chunk.and((byte) 0x0F);
            long ws = chunk.compare(VectorOperators.EQ, lowNib.selectFrom(wsTable)).toLong();
            long wsOut = ws & ~inString;
            if (wsOut == 0L) {
                chunk.intoArray(dst, out);
                out += 64;
            } else {
                long keep = ~wsOut;
                chunk.compress(VectorMask.fromLong(B512, keep)).intoArray(dst, out);
                out += Long.bitCount(keep);
            }
            pos += 64;
        }

        return minifyTail(src, pos, end, dst, out, dstOffset, prevInString != 0L, prevEscaped != 0L);
    }

    private static int minify256(byte[] src, int srcOffset, int length, byte[] dst, int dstOffset) {
        Objects.checkFromIndexSize(srcOffset, length, src.length);
        Objects.checkFromIndexSize(dstOffset, length, dst.length);
        final ByteVector wsTable = WS_TABLE_256;
        int pos = srcOffset;
        final int end = srcOffset + length;
        int out = dstOffset;
        long prevInString = 0L;
        long prevEscaped = 0L;

        while (pos + 64 <= end) {
            ByteVector c0 = ByteVector.fromArray(B256, src, pos);
            ByteVector c1 = ByteVector.fromArray(B256, src, pos + 32);

            long rawBs = c0.compare(VectorOperators.EQ, (byte) '\\').toLong()
                    | (c1.compare(VectorOperators.EQ, (byte) '\\').toLong() << 32);
            long escaped;
            if (rawBs == 0L) {
                escaped = prevEscaped;
                prevEscaped = 0L;
            } else {
                long bs = rawBs & ~prevEscaped;
                long follows = (bs << 1) | prevEscaped;
                long oddStarts = bs & ODD_BITS & ~follows;
                long seq = oddStarts + bs;
                prevEscaped = ((oddStarts & bs) | ((oddStarts | bs) & ~seq)) >>> 63;
                escaped = (EVEN_BITS ^ (seq << 1)) & follows;
            }

            long quote = (c0.compare(VectorOperators.EQ, (byte) '"').toLong()
                    | (c1.compare(VectorOperators.EQ, (byte) '"').toLong() << 32)) & ~escaped;
            long inString = prefixXor(quote) ^ prevInString;
            prevInString = inString >> 63;

            ByteVector low0 = c0.and((byte) 0x0F);
            ByteVector low1 = c1.and((byte) 0x0F);
            long ws = c0.compare(VectorOperators.EQ, low0.selectFrom(wsTable)).toLong()
                    | (c1.compare(VectorOperators.EQ, low1.selectFrom(wsTable)).toLong() << 32);
            long wsOut = ws & ~inString;

            long ws0 = wsOut & 0xFFFF_FFFFL;
            if (ws0 == 0L) {
                c0.intoArray(dst, out);
                out += 32;
            } else {
                long k0 = (~ws0) & 0xFFFF_FFFFL;
                c0.compress(VectorMask.fromLong(B256, k0)).intoArray(dst, out);
                out += Long.bitCount(k0);
            }

            long ws1 = wsOut >>> 32;
            if (ws1 == 0L) {
                c1.intoArray(dst, out);
                out += 32;
            } else {
                long k1 = (~ws1) & 0xFFFF_FFFFL;
                c1.compress(VectorMask.fromLong(B256, k1)).intoArray(dst, out);
                out += Long.bitCount(k1);
            }
            pos += 64;
        }

        return minifyTail(src, pos, end, dst, out, dstOffset, prevInString != 0L, prevEscaped != 0L);
    }

    private static int minifyTail(byte[] src, int pos, int end, byte[] dst, int out, int dstOffset,
                                  boolean inStr, boolean esc) {
        while (pos < end) {
            byte b = src[pos++];
            if (inStr) {
                dst[out++] = b;
                if (esc) {
                    esc = false;
                } else if (b == '\\') {
                    esc = true;
                } else if (b == '"') {
                    inStr = false;
                }
            } else {
                if (b == ' ' || b == '\n' || b == '\r' || b == '\t') continue;
                dst[out++] = b;
                if (b == '"') inStr = true;
            }
        }
        return inStr ? -1 : (out - dstOffset);
    }

    private static long prefixXor(long x) {
        x ^= x << 1;
        x ^= x << 2;
        x ^= x << 4;
        x ^= x << 8;
        x ^= x << 16;
        x ^= x << 32;
        return x;
    }

    private static ByteVector makeTable(VectorSpecies<Byte> species, byte[] table16) {
        int n = species.length();
        byte[] buf = new byte[n];
        for (int off = 0; off < n; off += 16) {
            System.arraycopy(table16, 0, buf, off, 16);
        }
        return ByteVector.fromArray(species, buf, 0);
    }
}
