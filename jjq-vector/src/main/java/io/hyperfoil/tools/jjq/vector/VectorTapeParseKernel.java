package io.hyperfoil.tools.jjq.vector;

import io.hyperfoil.tools.jjq.value.JsonTapeParseKernel;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.ParseOptions;
import jdk.incubator.vector.ByteVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Vector API SIMD tape builder for {@code JqDocument} (issue #218 Phase 3).
 *
 * <p>Proves entire 64-byte blocks of compact string-only or numeric/mixed
 * KV runs in pure bitmask algebra (using two separate gated loops matching
 * {@link VectorStrictValidateKernel} so string-only runs keep four carries
 * free of register spills) and emits {@code long[]} tape words directly
 * via {@code tzcnt} with a single capacity check per block — skipping
 * per-token SWAR setup, separator dispatch, and fusing UTF-8 validation
 * into the same pass.</p>
 *
 * <p>A four-block head probe ({@link #compactHead}) gates engagement:
 * pretty-printed, escape-bearing, non-ASCII, dense-nested, literal-dense,
 * and flat-array heads decline upfront so scalar {@code TapeParser} serves
 * them with zero regression. Any escape, non-ASCII byte, or malformed
 * construct encountered later also declines cleanly with {@code null},
 * guaranteeing identical results and errors by construction.</p>
 */
public final class VectorTapeParseKernel implements JsonTapeParseKernel {

    private static final VectorSpecies<Byte> SPECIES = blockSpecies();
    private static final int STEP = SPECIES.length();
    private static final long BLOCK_MASK = STEP >= 64 ? -1L : ((1L << STEP) - 1);
    private static final long TOP_BIT = 1L << (STEP - 1);

    // Must match JqDocument tape encoding bit-for-bit (pinned by differential tests).
    private static final int TAG_NULL = 0;
    private static final int TAG_FALSE = 1;
    private static final int TAG_TRUE = 2;
    private static final int TAG_STRING_CLEAN = 3;
    private static final int TAG_NUMBER_CANON = 5;
    private static final int TAG_NUMBER = 6;
    private static final int TAG_OBJECT = 8;
    private static final int TAG_ARRAY = 9;

    private static final long MASK_30 = (1L << 30) - 1;
    private static final long MASK_29 = (1L << 29) - 1;
    private static final long MASK_31 = (1L << 31) - 1;
    private static final VarHandle LONG_LE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    /**
     * Maximum structural bytes ({@code , : [ {}) per 1,024 sampled bytes (~11.6 B/slot)
     * for engaging the two-stage {@link SimdStructuralTapeParser}. Above this density
     * (short-token numeric arrays, flat arrays, dense {@code jsonb::text}), single-pass
     * scalar SWAR {@code TapeParser} outperforms the Stage-1 → {@code idx[]} → Stage-2
     * pipeline.
     */
    static final int SIMD_MAX_HITS_1024 = 82;

    /**
     * Sample structural byte count across 1,024 bytes (requires {@code length >= 1024}):
     * contiguous 1 KiB prefix for {@code < 32 KiB} (sequential, zero cold-DRAM stride
     * misses) and 8 × 128 B strided windows for {@code >= 32 KiB}.
     */
    static int sampleStruct1024(byte[] d, int offset, int length) {
        if (length < 32768) {
            return countStructRange(d, offset, 1024);
        }
        int step = (length - 128) >>> 3;
        int pos = offset + (step >>> 1);
        int hits = 0;
        for (int c = 0; c < 8; c++, pos += step) {
            hits += countStructRange(d, pos, 128);
        }
        return hits;
    }

    static int initialTapeCapFromHits(int length, int hits) {
        long est = ((long) (hits * 5L) * length) >>> 12;
        int cap = (int) Math.min(length >>> 2, est + 32L);
        return Math.max(length < 32768 ? (length >>> 4) : (length >>> 5), cap);
    }

    /**
     * Adaptive initial {@code long[]} tape capacity shared by the SIMD tape
     * parsers (issue #385; matches {@code TapeParser.initialTapeCap}).
     */
    static int initialTapeCap(byte[] d, int offset, int length) {
        if (length < 2048) {
            return Math.max(16, (length >>> 3) + (length >>> 4) + 8);
        }
        return initialTapeCapFromHits(length, sampleStruct1024(d, offset, length));
    }

    private static int countStructRange(byte[] d, int off, int bytes) {
        int hits = 0;
        int end = off + bytes;
        for (int p = off; p < end; p += 8) {
            long w = (long) LONG_LE.get(d, p);
            long x1 = w ^ 0x2C2C_2C2C_2C2C_2C2CL; // ','
            long x2 = w ^ 0x3A3A_3A3A_3A3A_3A3AL; // ':'
            long x3 = (w | 0x2020_2020_2020_2020L) ^ 0x7B7B_7B7B_7B7B_7B7BL; // '[' or '{'
            long s1 = ((x1 & 0x7F7F_7F7F_7F7F_7F7FL) + 0x7F7F_7F7F_7F7F_7F7FL) | x1;
            long s2 = ((x2 & 0x7F7F_7F7F_7F7F_7F7FL) + 0x7F7F_7F7F_7F7F_7F7FL) | x2;
            long s3 = ((x3 & 0x7F7F_7F7F_7F7F_7F7FL) + 0x7F7F_7F7F_7F7F_7F7FL) | x3;
            hits += Long.bitCount(~(s1 & s2 & s3) & 0x8080_8080_8080_8080L);
        }
        return hits;
    }

    private static VectorSpecies<Byte> blockSpecies() {
        VectorSpecies<Byte> preferred = VectorSupport.preferredSpecies();
        return preferred.length() <= 64 ? preferred : ByteVector.SPECIES_512;
    }

    @Override
    public boolean isEnabled() {
        return VectorKernels.isSupported();
    }

    @Override
    public Result parse(byte[] bytes, int start, int end, int maxDepth) {
        ParseOptions defaults = ParseOptions.defaults();
        return parse(bytes, start, end, maxDepth,
                defaults.maxNumberLength(),
                defaults.maxNumberScale(),
                defaults.maxStringLength(),
                defaults.maxKeyLength());
    }

    @Override
    public Result parse(byte[] bytes, int start, int end, int maxDepth,
                        int maxNumberLength, int maxNumberScale) {
        ParseOptions defaults = ParseOptions.defaults();
        return parse(bytes, start, end, maxDepth,
                maxNumberLength, maxNumberScale,
                defaults.maxStringLength(),
                defaults.maxKeyLength());
    }

    static final int ROUTE_DECLINE = 0;
    static final int ROUTE_COMPACT_KV = 1;
    static final int ROUTE_SIMD_STRUCTURAL = 2;

    @Override
    public Result parse(byte[] bytes, int start, int end, int maxDepth,
                        int maxNumberLength, int maxNumberScale,
                        int maxStringLength, int maxKeyLength) {
        return parse(bytes, start, end, maxDepth,
                maxNumberLength, maxNumberScale,
                maxStringLength, maxKeyLength, true, false);
    }

    @Override
    public Result parse(byte[] bytes, int start, int end, int maxDepth,
                        int maxNumberLength, int maxNumberScale,
                        int maxStringLength, int maxKeyLength,
                        boolean strict, boolean verifyUnique) {
        int routeCap = probeHeadWithCap(bytes, start, end, strict, verifyUnique);
        if (routeCap < 0) {
            Result fast = new Builder(bytes, start, end, maxDepth,
                    maxNumberLength, maxNumberScale,
                    maxStringLength, maxKeyLength).parse();
            if (fast != null) return fast;
            // Builder declines on late UTF-8, escapes, or whitespace: try two-stage SIMD if sparse enough.
            int len = end - start;
            if (strict && len >= SimdStructuralTapeParser.MIN_BYTES) {
                int hits = sampleStruct1024(bytes, start, len);
                if (hits <= SIMD_MAX_HITS_1024) {
                    int initCap = Math.max(32, len < 2048
                            ? (len >>> 3) + (len >>> 4) + 8
                            : initialTapeCapFromHits(len, hits));
                    return SimdStructuralTapeParser.parse(bytes, start, end, maxDepth,
                            maxNumberLength, maxNumberScale,
                            maxStringLength, maxKeyLength, initCap);
                }
            }
            return null;
        }
        if (routeCap > 0) {
            return SimdStructuralTapeParser.parse(bytes, start, end, maxDepth,
                    maxNumberLength, maxNumberScale,
                    maxStringLength, maxKeyLength, routeCap);
        }
        return null;
    }

    private static final int MASK_29_INT = (1 << 29) - 1;
    private static final int MASK_31_INT = 0x7FFF_FFFF;
    private static final long TAG_AND_LEN_MASK = 0xF000_0000_1FFF_FFFFL;

    /**
     * AVX-512 / AVX2 branchless-length flat-object exempt key comparator (#378 #5).
     * Compares keys up to 64 bytes (AVX-512) or 32 bytes (AVX2) in a single
     * unaligned vector load + compare + mask with zero length-dependent branches.
     */
    @Override
    public boolean matchFlatExempt(long[] tape, byte[] d, int end,
                                   int prevBase, int curBase, int count) {
        if (STEP == 64) {
            return matchFlatExempt512(tape, d, end, prevBase, curBase, count);
        }
        if (STEP == 32) {
            return matchFlatExempt256(tape, d, end, prevBase, curBase, count);
        }
        return JsonTapeParseKernel.super.matchFlatExempt(tape, d, end, prevBase, curBase, count);
    }

    /**
     * 2x-unrolled AVX-512 flat-object exempt comparator. Sized above C2's
     * {@code FreqInlineSize} (325 B) so it compiles standalone without inheriting
     * {@code TapeUniqueVerifier.verifyObject}'s register pressure, issues two
     * 64-byte key compares in parallel to hide L3 latency, and validates both
     * {@code TAG_STRING_CLEAN} and length equality via a single XOR+mask.
     */
    static boolean matchFlatExempt512(long[] tape, byte[] d, int end,
                                      int prevBase, int curBase, int count) {
        final int span = count << 1;
        java.util.Objects.checkFromToIndex(prevBase, prevBase + span, tape.length);
        java.util.Objects.checkFromToIndex(curBase, curBase + span, tape.length);
        final int end64 = Math.min(end, d.length) - 64;
        int pIdx = prevBase + 2;
        int cIdx = curBase + 2;
        final int cLim = curBase + span;
        final int cLim2 = cLim - 2;
        while (cIdx < cLim2) {
            long w1a = tape[pIdx];
            long w2a = tape[cIdx];
            long w1b = tape[pIdx + 2];
            long w2b = tape[cIdx + 2];
            if ((((w1a ^ w2a) | (w1b ^ w2b)) & TAG_AND_LEN_MASK) != 0L) return false;
            int lenA = (int) w1a & MASK_29_INT;
            int lenB = (int) w1b & MASK_29_INT;
            int s1a = (int) (w1a >>> 29) & MASK_31_INT;
            int s2a = (int) (w2a >>> 29) & MASK_31_INT;
            int s1b = (int) (w1b >>> 29) & MASK_31_INT;
            int s2b = (int) (w2b >>> 29) & MASK_31_INT;
            if (Integer.compareUnsigned(lenA - 1, 63) <= 0
                    && Integer.compareUnsigned(lenB - 1, 63) <= 0
                    && Math.max(Math.max(s1a, s2a), Math.max(s1b, s2b)) <= end64) {
                long diffA = ByteVector.fromArray(ByteVector.SPECIES_512, d, s1a)
                        .compare(VectorOperators.NE, ByteVector.fromArray(ByteVector.SPECIES_512, d, s2a))
                        .toLong();
                long diffB = ByteVector.fromArray(ByteVector.SPECIES_512, d, s1b)
                        .compare(VectorOperators.NE, ByteVector.fromArray(ByteVector.SPECIES_512, d, s2b))
                        .toLong();
                if (((diffA & (-1L >>> -lenA)) | (diffB & (-1L >>> -lenB))) != 0L) return false;
            } else {
                if ((lenA != 0 && !matchKeyBytesSlow(d, s1a, s2a, lenA))
                        || (lenB != 0 && !matchKeyBytesSlow(d, s1b, s2b, lenB))) {
                    return false;
                }
            }
            pIdx += 4;
            cIdx += 4;
        }
        if (cIdx < cLim) {
            long w1 = tape[pIdx];
            long w2 = tape[cIdx];
            if (((w1 ^ w2) & TAG_AND_LEN_MASK) != 0L) return false;
            int len = (int) w1 & MASK_29_INT;
            if (len != 0) {
                int s1 = (int) (w1 >>> 29) & MASK_31_INT;
                int s2 = (int) (w2 >>> 29) & MASK_31_INT;
                if (len <= 64 && s1 <= end64 && s2 <= end64) {
                    long diff = ByteVector.fromArray(ByteVector.SPECIES_512, d, s1)
                            .compare(VectorOperators.NE, ByteVector.fromArray(ByteVector.SPECIES_512, d, s2))
                            .toLong();
                    if ((diff & (-1L >>> -len)) != 0L) return false;
                } else if (!matchKeyBytesSlow(d, s1, s2, len)) {
                    return false;
                }
            }
        }
        return true;
    }

    static boolean matchFlatExempt256(long[] tape, byte[] d, int end,
                                      int prevBase, int curBase, int count) {
        final int span = count << 1;
        java.util.Objects.checkFromToIndex(prevBase, prevBase + span, tape.length);
        java.util.Objects.checkFromToIndex(curBase, curBase + span, tape.length);
        final int end32 = Math.min(end, d.length) - 32;
        int pIdx = prevBase + 2;
        int cIdx = curBase + 2;
        final int cLim = curBase + span;
        while (cIdx < cLim) {
            long w1 = tape[pIdx];
            long w2 = tape[cIdx];
            if (((w1 ^ w2) & TAG_AND_LEN_MASK) != 0L) return false;
            int len = (int) w1 & MASK_29_INT;
            if (len != 0) {
                int s1 = (int) (w1 >>> 29) & MASK_31_INT;
                int s2 = (int) (w2 >>> 29) & MASK_31_INT;
                if (len <= 32 && s1 <= end32 && s2 <= end32) {
                    long diff = ByteVector.fromArray(ByteVector.SPECIES_256, d, s1)
                            .compare(VectorOperators.NE, ByteVector.fromArray(ByteVector.SPECIES_256, d, s2))
                            .toLong();
                    if ((diff & (-1L >>> -len)) != 0L) return false;
                } else if (!matchKeyBytesSlow(d, s1, s2, len)) {
                    return false;
                }
            }
            pIdx += 2;
            cIdx += 2;
        }
        return true;
    }

    /**
     * AVX-512 / AVX2 branchless-length non-flat-object exempt key comparator (#378 #5).
     * Eliminates unpredictable {@code <= 8 / <= 16 / > 16} length branches and
     * register spills on mixed-key-length non-flat objects (such as Twitter and
     * jsonb records) while recording the first/last non-empty child containers.
     */
    @Override
    public long matchNonFlatExempt(long[] tape, byte[] d, int end,
                                   int[] prevKeys, int objIdx, int endIdx, int count) {
        if (STEP == 64) {
            return matchNonFlatExempt512(tape, d, end, prevKeys, objIdx, endIdx, count);
        }
        if (STEP == 32) {
            return matchNonFlatExempt256(tape, d, end, prevKeys, objIdx, endIdx, count);
        }
        return JsonTapeParseKernel.super.matchNonFlatExempt(tape, d, end, prevKeys, objIdx, endIdx, count);
    }

    static long matchNonFlatExempt512(long[] tape, byte[] d, int end,
                                      int[] prevKeys, int objIdx, int endIdx, int count) {
        java.util.Objects.checkFromToIndex(0, count, prevKeys.length);
        java.util.Objects.checkFromToIndex(objIdx, endIdx, tape.length);
        final int end64 = Math.min(end, d.length) - 64;
        int firstChild = -1;
        int lastChild = -1;
        int v0 = objIdx + 2;
        long vw0 = tape[v0];
        int v0Tag = (int) (vw0 >>> 60);
        int i;
        if (v0Tag >= TAG_OBJECT) {
            int next = (int) (vw0 & MASK_30);
            if ((v0Tag == TAG_OBJECT || v0Tag == TAG_ARRAY) && next > v0 + 1) {
                firstChild = v0;
                lastChild = v0;
            }
            i = next;
        } else {
            i = v0 + 1;
        }
        for (int seen = 1; seen < count; seen++) {
            if (i >= endIdx) {
                return Long.MIN_VALUE | ((long) seen << 32) | (i & 0xFFFF_FFFFL);
            }
            long w1 = tape[prevKeys[seen]];
            long w2 = tape[i];
            if (((w1 ^ w2) & TAG_AND_LEN_MASK) != 0L) {
                return Long.MIN_VALUE | ((long) seen << 32) | (i & 0xFFFF_FFFFL);
            }
            int len = (int) w1 & MASK_29_INT;
            int s1 = (int) (w1 >>> 29) & MASK_31_INT;
            int s2 = (int) (w2 >>> 29) & MASK_31_INT;
            if (Integer.compareUnsigned(len - 1, 63) <= 0 && Math.max(s1, s2) <= end64) {
                long diff = ByteVector.fromArray(ByteVector.SPECIES_512, d, s1)
                        .compare(VectorOperators.NE, ByteVector.fromArray(ByteVector.SPECIES_512, d, s2))
                        .toLong();
                if ((diff & (-1L >>> -len)) != 0L) {
                    return Long.MIN_VALUE | ((long) seen << 32) | (i & 0xFFFF_FFFFL);
                }
            } else if (len != 0 && !matchKeyBytesSlow(d, s1, s2, len)) {
                return Long.MIN_VALUE | ((long) seen << 32) | (i & 0xFFFF_FFFFL);
            }
            int valIdx = i + 1;
            long vw = tape[valIdx];
            int vTag = (int) (vw >>> 60);
            if (vTag >= TAG_OBJECT) {
                int next = (int) (vw & MASK_30);
                if ((vTag == TAG_OBJECT || vTag == TAG_ARRAY) && next > valIdx + 1) {
                    if (firstChild < 0) firstChild = valIdx;
                    lastChild = valIdx;
                }
                i = next;
            } else {
                i = valIdx + 1;
            }
        }
        if (i == endIdx) {
            return firstChild < 0 ? 0L : (((long) firstChild << 32) | (lastChild & 0xFFFF_FFFFL));
        }
        return Long.MIN_VALUE | ((long) count << 32) | (i & 0xFFFF_FFFFL);
    }

    static long matchNonFlatExempt256(long[] tape, byte[] d, int end,
                                      int[] prevKeys, int objIdx, int endIdx, int count) {
        java.util.Objects.checkFromToIndex(0, count, prevKeys.length);
        java.util.Objects.checkFromToIndex(objIdx, endIdx, tape.length);
        final int end32 = Math.min(end, d.length) - 32;
        int firstChild = -1;
        int lastChild = -1;
        int v0 = objIdx + 2;
        long vw0 = tape[v0];
        int v0Tag = (int) (vw0 >>> 60);
        int i;
        if (v0Tag >= TAG_OBJECT) {
            int next = (int) (vw0 & MASK_30);
            if ((v0Tag == TAG_OBJECT || v0Tag == TAG_ARRAY) && next > v0 + 1) {
                firstChild = v0;
                lastChild = v0;
            }
            i = next;
        } else {
            i = v0 + 1;
        }
        for (int seen = 1; seen < count; seen++) {
            if (i >= endIdx) {
                return Long.MIN_VALUE | ((long) seen << 32) | (i & 0xFFFF_FFFFL);
            }
            long w1 = tape[prevKeys[seen]];
            long w2 = tape[i];
            if (((w1 ^ w2) & TAG_AND_LEN_MASK) != 0L) {
                return Long.MIN_VALUE | ((long) seen << 32) | (i & 0xFFFF_FFFFL);
            }
            int len = (int) w1 & MASK_29_INT;
            int s1 = (int) (w1 >>> 29) & MASK_31_INT;
            int s2 = (int) (w2 >>> 29) & MASK_31_INT;
            if (Integer.compareUnsigned(len - 1, 31) <= 0 && Math.max(s1, s2) <= end32) {
                long diff = ByteVector.fromArray(ByteVector.SPECIES_256, d, s1)
                        .compare(VectorOperators.NE, ByteVector.fromArray(ByteVector.SPECIES_256, d, s2))
                        .toLong();
                if ((diff & (-1L >>> -len)) != 0L) {
                    return Long.MIN_VALUE | ((long) seen << 32) | (i & 0xFFFF_FFFFL);
                }
            } else if (len != 0 && !matchKeyBytesSlow(d, s1, s2, len)) {
                return Long.MIN_VALUE | ((long) seen << 32) | (i & 0xFFFF_FFFFL);
            }
            int valIdx = i + 1;
            long vw = tape[valIdx];
            int vTag = (int) (vw >>> 60);
            if (vTag >= TAG_OBJECT) {
                int next = (int) (vw & MASK_30);
                if ((vTag == TAG_OBJECT || vTag == TAG_ARRAY) && next > valIdx + 1) {
                    if (firstChild < 0) firstChild = valIdx;
                    lastChild = valIdx;
                }
                i = next;
            } else {
                i = valIdx + 1;
            }
        }
        if (i == endIdx) {
            return firstChild < 0 ? 0L : (((long) firstChild << 32) | (lastChild & 0xFFFF_FFFFL));
        }
        return Long.MIN_VALUE | ((long) count << 32) | (i & 0xFFFF_FFFFL);
    }

    private static boolean matchKeyBytesSlow(byte[] d, int s1, int s2, int len) {
        return Arrays.equals(d, s1, s1 + len, d, s2, s2 + len);
    }

    /**
     * Four-block + 1 KiB density engagement probe classifying the input head into:
     * <ul>
     *   <li>{@link #ROUTE_COMPACT_KV}: wide compact pure-ASCII object KV head
     *       ({@code openCount <= 2}, {@code arrOpens <= 1}, zero boolean/null/exponent tokens)
     *       → single-pass {@link Builder};</li>
     *   <li>{@link #ROUTE_SIMD_STRUCTURAL}: sparse ({@code <= }{@value #SIMD_MAX_HITS_1024}
     *       structural bytes per 1 KiB) pretty-printed, {@code jsonb::text}-spaced,
     *       or strict-mode escaped/UTF-8 payloads ({@code >= }{@value SimdStructuralTapeParser#MIN_BYTES} B),
     *       plus wide single-object compact heads under {@code verifyUnique} →
     *       two-stage {@link SimdStructuralTapeParser};</li>
     *   <li>{@link #ROUTE_DECLINE}: tiny inputs, arrays of small compact objects
     *       ({@code openCount >= 3}), dense short-token payloads ({@code > }{@value #SIMD_MAX_HITS_1024}
     *       structural bytes / 1 KiB), and lenient-mode escaped/UTF-8 heads where
     *       single-pass scalar SWAR {@code TapeParser} wins cleanly.</li>
     * </ul>
     */
    static int probeHead(byte[] d, int start, int end) {
        return probeHead(d, start, end, true, false);
    }

    static int probeHead(byte[] d, int start, int end, boolean strict, boolean verifyUnique) {
        int r = probeHeadWithCap(d, start, end, strict, verifyUnique);
        return r == 0 ? ROUTE_DECLINE : (r < 0 ? ROUTE_COMPACT_KV : ROUTE_SIMD_STRUCTURAL);
    }

    /**
     * Returns {@code 0} ({@link #ROUTE_DECLINE}), {@code -1} ({@link #ROUTE_COMPACT_KV}),
     * or {@code >= 32} (initial tape capacity for {@link #ROUTE_SIMD_STRUCTURAL})
     * so {@link SimdStructuralTapeParser} reuses the 1 KiB density sample without rescanning.
     */
    private static int probeHeadWithCap(byte[] d, int start, int end,
                                        boolean strict, boolean verifyUnique) {
        int len = end - start;
        int q = start;
        int blocks = 0;
        int openCount = 0;
        int arrOpens = 0;
        boolean hasLitOrExp = false;
        boolean hasObject = false;
        boolean inStr = false;
        while (q + STEP <= end && blocks < 4) {
            ByteVector v = ByteVector.fromArray(SPECIES, d, q);
            if (v.compare(VectorOperators.EQ, (byte) '\\')
                    .or(v.compare(VectorOperators.LT, (byte) 0))
                    .toLong() != 0) {
                if (!strict || len < SimdStructuralTapeParser.MIN_BYTES) return 0;
                return simdCapIfSparse(d, start, len);
            }
            long quotes = v.compare(VectorOperators.EQ, (byte) '"').toLong();
            long inStrM = prefixXor(quotes);
            if (inStr) inStrM ^= BLOCK_MASK;
            long outside = ~inStrM & BLOCK_MASK;
            long low = v.compare(VectorOperators.LT, (byte) 0x21).toLong();
            if ((low & outside) != 0) {
                if (len < SimdStructuralTapeParser.MIN_BYTES) return 0;
                if (!strict) {
                    // Lenient scalar skips UTF-8 & escape validation; finish checking the
                    // remaining 4-block head for escapes or non-ASCII bytes before engaging SIMD.
                    for (int r = q + STEP, rb = blocks + 1; r + STEP <= end && rb < 4; r += STEP, rb++) {
                        ByteVector rv = ByteVector.fromArray(SPECIES, d, r);
                        if (rv.compare(VectorOperators.EQ, (byte) '\\')
                                .or(rv.compare(VectorOperators.LT, (byte) 0))
                                .toLong() != 0) {
                            return 0;
                        }
                    }
                }
                return simdCapIfSparse(d, start, len);
            }
            long objO = v.compare(VectorOperators.EQ, (byte) '{').toLong() & outside;
            if (objO != 0) hasObject = true;
            long arrO = v.compare(VectorOperators.EQ, (byte) '[').toLong() & outside;
            if (arrO != 0) arrOpens += Long.bitCount(arrO);
            openCount += Long.bitCount(objO | arrO);
            if (!hasLitOrExp) {
                // Builder's SIMD KV-run loops only cover strings/simple numbers:
                // any boolean/null starter or scientific exponent stalls them.
                ByteVector lower = v.or((byte) 0x20);
                long nonKv = lower.compare(VectorOperators.EQ, (byte) 'e')
                        .or(v.compare(VectorOperators.EQ, (byte) 't'))
                        .or(v.compare(VectorOperators.EQ, (byte) 'f'))
                        .or(v.compare(VectorOperators.EQ, (byte) 'n'))
                        .toLong() & outside;
                if (nonKv != 0) hasLitOrExp = true;
            }
            inStr ^= (Long.bitCount(quotes) & 1) != 0;
            q += STEP;
            blocks++;
        }
        if (blocks < 4) return 0;
        if (hasObject && openCount <= 2 && arrOpens <= 1 && !hasLitOrExp) return -1;
        if (openCount <= 1 && len >= SimdStructuralTapeParser.MIN_BYTES) {
            if (verifyUnique && hasObject) {
                return Math.max(32, initialTapeCap(d, start, len));
            }
            return simdCapIfSparse(d, start, len);
        }
        return 0;
    }

    private static int simdCapIfSparse(byte[] d, int start, int len) {
        int hits = sampleStruct1024(d, start, len);
        if (hits > SIMD_MAX_HITS_1024) return 0;
        return Math.max(32, len < 2048
                ? (len >>> 3) + (len >>> 4) + 8
                : initialTapeCapFromHits(len, hits));
    }

    /**
     * Returns true when the four-block head qualifies for the single-pass
     * compact pure-ASCII KV fast path ({@link Builder}).
     */
    static boolean compactHead(byte[] d, int start, int end) {
        return probeHead(d, start, end) == ROUTE_COMPACT_KV;
    }

    private static long packRange(int tag, int start, int len) {
        return ((long) tag << 60) | (((long) start & MASK_31) << 29) | (len & MASK_29);
    }

    private static long packContainer(int tag, int count, int endIdx) {
        return ((long) tag << 60) | (((long) count & MASK_30) << 30) | (endIdx & MASK_30);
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

    private static int skipWs(byte[] d, int p, int end) {
        while (p < end) {
            byte b = d[p];
            if (b != ' ' && b != '\n' && b != '\r' && b != '\t') break;
            p++;
        }
        return p;
    }

    private static final class Builder {
        final byte[] d;
        final int baseOffset;
        final int end;
        final int maxDepth;
        final int maxNumberLength;
        final int maxNumberScale;
        final int maxStringLength;
        final int maxKeyLength;
        final int maxDirty;
        int p;
        long[] tape;
        int ti;
        boolean compactLayout = true;
        boolean hasMultiKeyObject;
        int[] dirtyTokens;
        int dirtyCount;

        Builder(byte[] d, int start, int end, int maxDepth,
                int maxNumberLength, int maxNumberScale,
                int maxStringLength, int maxKeyLength) {
            this.d = d;
            this.baseOffset = start;
            this.p = start;
            this.end = end;
            this.maxDepth = maxDepth;
            this.maxNumberLength = maxNumberLength;
            this.maxNumberScale = maxNumberScale;
            this.maxStringLength = maxStringLength;
            this.maxKeyLength = maxKeyLength;
            this.maxDirty = Math.max(64, (end - start) >>> 5);
            this.tape = new long[initialTapeCap(d, start, end - start)];
            this.ti = 0;
        }

        private void disableCompact() {
            compactLayout = false;
            dirtyTokens = null;
            dirtyCount = 0;
        }

        private int skipInternalWs(byte[] d, int p, int end) {
            int q = skipWs(d, p, end);
            if (q != p) disableCompact();
            return q;
        }

        private void markDirty(int tapeIdx) {
            if (!compactLayout) return;
            int n = dirtyCount;
            if (n >= maxDirty || tapeIdx < 0 || tapeIdx > 0x3FFF_FFFF) {
                disableCompact();
                return;
            }
            int[] arr = dirtyTokens;
            if (arr == null) {
                arr = new int[16];
                dirtyTokens = arr;
            } else if (n >= arr.length) {
                arr = Arrays.copyOf(arr, Math.min(maxDirty, arr.length << 1));
                dirtyTokens = arr;
            }
            arr[n] = tapeIdx << 1;
            dirtyCount = n + 1;
        }

        private static boolean isCanonicalSimpleNumber(byte[] d, int start, int end) {
            int p = d[start] == '-' ? start + 1 : start;
            int intStart = p;
            while (p < end && d[p] != '.') p++;
            int intDigits = p - intStart;
            if (p == end) return intDigits <= 21;
            int fracDigits = end - p - 1;
            if (d[end - 1] == '0') return false;
            return intDigits + fracDigits <= 15 ? intDigits <= 7 : fracDigits <= 20;
        }

        private long[] grow(long[] t, int curP) {
            int consumed = Math.max(1, curP - baseOffset);
            int remaining = end - curP;
            int est = remaining > 0
                    ? (int) Math.min(Integer.MAX_VALUE - 8,
                        (long) t.length + ((long) t.length * remaining) / consumed + (t.length >>> 3) + 64)
                    : t.length + (t.length >>> 2) + 64;
            int newCap = Math.max(t.length + (t.length >>> 1) + 64, est);
            long[] n = Arrays.copyOf(t, newCap);
            this.tape = n;
            return n;
        }

        Result parse() {
            if (!parseValue(0)) return null;
            int valueEnd = p;
            if (skipWs(d, valueEnd, end) != end) return null;
            return new Result(tape, ti, valueEnd, compactLayout, dirtyTokens, dirtyCount,
                    compactLayout && dirtyCount == 0, hasMultiKeyObject);
        }

        /**
         * Vector clean-ASCII string scan: returns closing quote offset, or -1
         * on backslash, control byte ({@code < 0x20}), non-ASCII byte, >= 512 MB
         * length, or EOF (declines to scalar TapeParser).
         */
        private int scanCleanAsciiString(int openPos, int maxLen) {
            final byte[] d = this.d;
            final int end = this.end;
            int p = openPos + 1;
            // Fast 8-byte SWAR check for short keys/strings before paying 64-byte SIMD setup.
            if (p + 8 <= end) {
                long w = VectorStrictValidateKernel.loadLong(d, p);
                long nonAsciiOrCtrl = (w & 0x8080_8080_8080_8080L)
                        | ((w - 0x2020_2020_2020_2020L) & ~w & 0x8080_8080_8080_8080L);
                long qIn = w ^ 0x2222_2222_2222_2222L;
                long qHit = ~(((qIn & 0x7F7F_7F7F_7F7F_7F7FL) + 0x7F7F_7F7F_7F7F_7F7FL)
                        | qIn | 0x7F7F_7F7F_7F7F_7F7FL);
                long bIn = w ^ 0x5C5C_5C5C_5C5C_5C5CL;
                long bHit = ~(((bIn & 0x7F7F_7F7F_7F7F_7F7FL) + 0x7F7F_7F7F_7F7F_7F7FL)
                        | bIn | 0x7F7F_7F7F_7F7F_7F7FL);
                long hit = qHit | bHit | nonAsciiOrCtrl;
                if (hit != 0L) {
                    int idx = Long.numberOfTrailingZeros(hit) >>> 3;
                    int close = p + idx;
                    int len = close - openPos - 1;
                    if (d[close] == '"' && (len & ~MASK_29) == 0
                            && (maxLen < 0 || len <= maxLen)) {
                        return close;
                    }
                    return -1;
                }
                p += 8;
            }
            while (p + STEP <= end) {
                ByteVector v = ByteVector.fromArray(SPECIES, d, p);
                long hit = v.compare(VectorOperators.EQ, (byte) '"')
                        .or(v.compare(VectorOperators.EQ, (byte) '\\'))
                        .or(v.compare(VectorOperators.LT, (byte) 0x20))
                        .toLong();
                if (hit != 0) {
                    int idx = Long.numberOfTrailingZeros(hit);
                    int close = p + idx;
                    int len = close - openPos - 1;
                    if (d[close] == '"' && (len & ~MASK_29) == 0
                            && (maxLen < 0 || len <= maxLen)) {
                        return close;
                    }
                    return -1;
                }
                p += STEP;
            }
            while (p < end) {
                byte b = d[p];
                if (b == '"') {
                    int len = p - openPos - 1;
                    return ((len & ~MASK_29) == 0 && (maxLen < 0 || len <= maxLen)) ? p : -1;
                }
                if (b == '\\' || b < 0x20) return -1;
                p++;
            }
            return -1;
        }

        private int scanStrictNumber(int start, int numTapeIdx) {
            final byte[] d = this.d;
            final int end = this.end;
            int p = start;
            if (d[p] == '-') {
                p++;
                if (p >= end) return -1;
            }
            int intStart = p;
            byte b = d[p];
            if (b == '0') {
                p++;
                if (p < end && d[p] >= '0' && d[p] <= '9') return -1;
            } else if (b >= '1' && b <= '9') {
                p++;
                while (p + 8 <= end) {
                    long w = VectorStrictValidateKernel.loadLong(d, p);
                    long m = ((w + 0x4646464646464646L) | (w - 0x3030303030303030L))
                            & 0x8080808080808080L;
                    if (m != 0L) {
                        p += Long.numberOfTrailingZeros(m) >>> 3;
                        break;
                    }
                    p += 8;
                }
                while (p < end && d[p] >= '0' && d[p] <= '9') p++;
            } else {
                return -1;
            }
            int intDigits = p - intStart;
            boolean hasDot = false;
            int fracDigits = 0;
            if (p < end && d[p] == '.') {
                hasDot = true;
                p++;
                int f = p;
                while (p + 8 <= end) {
                    long w = VectorStrictValidateKernel.loadLong(d, p);
                    long m = ((w + 0x4646464646464646L) | (w - 0x3030303030303030L))
                            & 0x8080808080808080L;
                    if (m != 0L) {
                        p += Long.numberOfTrailingZeros(m) >>> 3;
                        break;
                    }
                    p += 8;
                }
                while (p < end && d[p] >= '0' && d[p] <= '9') p++;
                fracDigits = p - f;
                if (fracDigits == 0) return -1;
            }
            boolean hasExponent = false;
            if (p < end && (d[p] == 'e' || d[p] == 'E')) {
                hasExponent = true;
                p++;
                if (p < end && (d[p] == '+' || d[p] == '-')) p++;
                int e = p;
                while (p < end && d[p] >= '0' && d[p] <= '9') p++;
                if (p == e) return -1;
            }
            if (((p - start) & ~MASK_29) != 0) return -1;
            if (!hasExponent) {
                if (maxNumberLength >= 0 && p - start > maxNumberLength) return -1;
                if (maxNumberScale >= 0 && fracDigits > maxNumberScale) return -1;
            } else if (JqValues.numberLimitViolation(d, start, p,
                    maxNumberLength, maxNumberScale) != null) {
                return -1;
            }
            boolean canon;
            if (hasExponent) {
                canon = false;
            } else if (!hasDot) {
                canon = intDigits <= 21;
            } else {
                int total = intDigits + fracDigits;
                canon = d[p - 1] != '0' && (total <= 15 ? intDigits <= 7 : fracDigits <= 20);
            }
            if (!canon) {
                if (compactLayout) markDirty(numTapeIdx);
                return ~p;
            }
            return p;
        }

        private boolean parseValue(int depth) {
            final byte[] d = this.d;
            final int end = this.end;
            int p = this.p;
            if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
            if (p >= end) return false;
            byte b = d[p];
            if (b == '{') { this.p = p; return parseObject(depth + 1); }
            if (b == '[') { this.p = p; return parseArray(depth + 1); }
            long[] tape = this.tape;
            int ti = this.ti;
            if (ti >= tape.length) tape = grow(tape, p);
            if (b == '"') {
                int close = scanCleanAsciiString(p, maxStringLength);
                if (close < 0) return false;
                tape[ti++] = packRange(TAG_STRING_CLEAN, p + 1, close - p - 1);
                p = close + 1;
            } else if ((b >= '0' && b <= '9') || b == '-') {
                int numRes = scanStrictNumber(p, ti);
                if (numRes == -1) return false;
                int numTag = numRes >= 0 ? TAG_NUMBER_CANON : TAG_NUMBER;
                int numEnd = numRes >= 0 ? numRes : ~numRes;
                tape[ti++] = packRange(numTag, p, numEnd - p);
                p = numEnd;
            } else if (b == 't' && p + 4 <= end
                    && VectorStrictValidateKernel.loadInt(d, p) == VectorStrictValidateKernel.TRUE_INT) {
                tape[ti++] = (long) TAG_TRUE << 60;
                p += 4;
            } else if (b == 'f' && p + 5 <= end
                    && VectorStrictValidateKernel.loadInt(d, p + 1) == VectorStrictValidateKernel.ALSE_INT) {
                tape[ti++] = (long) TAG_FALSE << 60;
                p += 5;
            } else if (b == 'n' && p + 4 <= end
                    && VectorStrictValidateKernel.loadInt(d, p) == VectorStrictValidateKernel.NULL_INT) {
                tape[ti++] = (long) TAG_NULL << 60;
                p += 4;
            } else {
                return false;
            }
            this.p = p;
            this.ti = ti;
            return true;
        }

        private boolean parseObject(int depth) {
            if (depth > maxDepth) return false;
            final byte[] d = this.d;
            final int end = this.end;
            long[] tape = this.tape;
            int ti = this.ti;
            if (ti >= tape.length) tape = grow(tape, this.p);
            int headerIdx = ti++;
            int p = this.p + 1;
            if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
            if (p >= end) return false;
            if (d[p] == '}') {
                tape[headerIdx] = packContainer(TAG_OBJECT, 0, ti);
                this.p = p + 1;
                this.ti = ti;
                return true;
            }
            int count = 0;
            boolean numMode = false;
            int simdFailUntil = 0;
            boolean fastStrCheck = (maxKeyLength < 0 || maxKeyLength >= STEP)
                    && (maxStringLength < 0 || maxStringLength >= STEP);
            while (true) {
                // === SIMD KV-RUN TAPE EMITTERS ===
                // Two separate gated loops dispatched by numMode (set from the
                // last general-path value): string-only objects never pay the
                // numeric loop on short tails, and numeric objects skip the
                // string probe altogether.
                if (p >= simdFailUntil && p > 0 && d[p - 1] == ',' && d[p] == '"' && p + STEP <= end
                        && (numMode || fastStrCheck)) {
                    if (!numMode) {
                        // Lean 4-carry string KV-run emitter (no clean-close
                        // branching, avoiding register spills in the hot loop).
                        boolean inStr = false, prevCloseQ = false, prevDelim = true, expColon = true;
                        int curOpen = -1;
                        int fp = p;

                        while (fp + STEP <= end) {
                            ByteVector v = ByteVector.fromArray(SPECIES, d, fp);
                            long stop = v.compare(VectorOperators.LT, (byte) 0x20)
                                    .or(v.compare(VectorOperators.EQ, (byte) '\\'))
                                    .toLong();
                            if (stop != 0) break;

                            long quotes = v.compare(VectorOperators.EQ, (byte) '"').toLong();
                            long inStrM = prefixXor(quotes);
                            if (inStr) inStrM ^= BLOCK_MASK;
                            long openQ = quotes & inStrM;
                            long closeQ = quotes & ~inStrM;
                            long outside = (~inStrM & ~quotes) & BLOCK_MASK;
                            long delims = v.compare(VectorOperators.EQ, (byte) ':')
                                    .or(v.compare(VectorOperators.EQ, (byte) ','))
                                    .toLong() & outside;
                            long colons = v.compare(VectorOperators.EQ, (byte) ':').toLong() & outside;

                            if (delims != outside) break;
                            if ((((closeQ << 1) & BLOCK_MASK) | (prevCloseQ ? 1L : 0L)) != delims) break;
                            if ((((delims << 1) & BLOCK_MASK) | (prevDelim ? 1L : 0L)) != openQ) break;
                            long pfx = prefixXor(delims);
                            if (colons != (expColon ? (delims & pfx) : (delims & ~pfx))) break;

                            // Block proven: at most 32 strings can close in a 64-byte block.
                            if (ti + 34 > tape.length) tape = grow(tape, fp);
                            long q = quotes;
                            if (inStr) {
                                int lim = expColon ? maxKeyLength : maxStringLength;
                                if (q != 0) {
                                    int c = Long.numberOfTrailingZeros(q);
                                    q &= q - 1;
                                    int s = curOpen + 1;
                                    int len = (fp + c) - s;
                                    if ((len & ~MASK_29) != 0 || (lim >= 0 && len > lim)) return false;
                                    tape[ti++] = packRange(TAG_STRING_CLEAN, s, len);
                                } else if (lim >= 0 && (fp + STEP) - curOpen - 1 > lim) {
                                    return false;
                                }
                            }
                            while (q != 0) {
                                int o = Long.numberOfTrailingZeros(q);
                                q &= q - 1;
                                if (q == 0) {
                                    curOpen = fp + o;
                                    break;
                                }
                                int c = Long.numberOfTrailingZeros(q);
                                q &= q - 1;
                                tape[ti++] = packRange(TAG_STRING_CLEAN, fp + o + 1, c - o - 1);
                            }
                            count += Long.bitCount(delims & ~colons); // commas = completed pairs
                            inStr ^= (Long.bitCount(quotes) & 1) != 0;
                            prevCloseQ = (closeQ & TOP_BIT) != 0;
                            prevDelim = (delims & TOP_BIT) != 0;
                            expColon ^= (Long.bitCount(delims) & 1) != 0;
                            fp += STEP;
                        }

                        if (fp > p) {
                            p = fp;
                            if (inStr) {
                                int close = scanCleanAsciiString(curOpen,
                                        expColon ? maxKeyLength : maxStringLength);
                                if (close < 0) return false;
                                if (ti >= tape.length) tape = grow(tape, close);
                                tape[ti++] = packRange(TAG_STRING_CLEAN, curOpen + 1, close - curOpen - 1);
                                p = close + 1;
                                prevCloseQ = true;
                            }
                            if (prevCloseQ) {
                                if (expColon) {
                                    if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                                    if (p >= end || d[p] != ':') return false;
                                    p++;
                                    // Fall through to parse the value below.
                                } else {
                                    count++; // value string just closed
                                    if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                                    if (p >= end) return false;
                                    if (d[p] == '}') {
                                        if (count >= 2) hasMultiKeyObject = true;
                                        tape[headerIdx] = packContainer(TAG_OBJECT, count, ti);
                                        this.p = p + 1;
                                        this.ti = ti;
                                        return true;
                                    }
                                    if (d[p] != ',') return false;
                                    p++;
                                    if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                                    continue;
                                }
                            } else if (prevDelim && !expColon) {
                                // After ':': expect value — fall through.
                            } else {
                                // After ',': expect key (comma already counted).
                                continue;
                            }
                            this.p = p;
                            this.ti = ti;
                            if (!parseValue(depth)) return false;
                            p = this.p;
                            ti = this.ti;
                            tape = this.tape;
                            count++;
                            if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                            if (p >= end) return false;
                            if (d[p] == '}') {
                                if (count >= 2) hasMultiKeyObject = true;
                                tape[headerIdx] = packContainer(TAG_OBJECT, count, ti);
                                this.p = p + 1;
                                this.ti = ti;
                                return true;
                            }
                            if (d[p] != ',') return false;
                            p++;
                            if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                            continue;
                        }
                    } else {
                        // Numeric/mixed KV-run tape emitter (with clean-close '}').
                        boolean inStr = false, prevCloseQ = false, prevColon = false;
                        boolean prevComma = true; // the gate's comma
                        boolean prevNum = false, prevDot = false, prevSign = false;
                        boolean prevValStartZero = false;
                        boolean expColon = true;
                        boolean dotPending = false, delimSinceDot = true;
                        int tokStart = p;
                        int fp = p;

                        while (fp + STEP <= end) {
                            ByteVector v = ByteVector.fromArray(SPECIES, d, fp);
                            long stop = v.compare(VectorOperators.LT, (byte) 0x20)
                                    .or(v.compare(VectorOperators.EQ, (byte) '\\'))
                                    .toLong();
                            if (stop != 0) break;

                            long quotes = v.compare(VectorOperators.EQ, (byte) '"').toLong();
                            long inStrM = prefixXor(quotes);
                            if (inStr) inStrM ^= BLOCK_MASK;
                            long openQ = quotes & inStrM;
                            long closeQ = quotes & ~inStrM;
                            long outside = (~inStrM & ~quotes) & BLOCK_MASK;
                            long delims = v.compare(VectorOperators.EQ, (byte) ':')
                                    .or(v.compare(VectorOperators.EQ, (byte) ','))
                                    .toLong() & outside;
                            long colons = v.compare(VectorOperators.EQ, (byte) ':').toLong() & outside;
                            long commas = delims & ~colons;

                            long num = v.compare(VectorOperators.GE, (byte) '0')
                                    .and(v.compare(VectorOperators.LE, (byte) '9')).toLong() & outside;
                            long sign = v.compare(VectorOperators.EQ, (byte) '-').toLong() & outside;
                            long dot = v.compare(VectorOperators.EQ, (byte) '.').toLong() & outside;
                            long zeros = num & v.compare(VectorOperators.EQ, (byte) '0').toLong();

                            long bad = outside & ~(delims | num | sign | dot);
                            boolean closing = false;
                            long vm = BLOCK_MASK;
                            int stopPos = STEP;
                            if (bad != 0) {
                                stopPos = Long.numberOfTrailingZeros(bad);
                                if (d[fp + stopPos] != '}') {
                                    simdFailUntil = fp + stopPos + 1;
                                    break;
                                }
                                closing = true;
                                vm = (1L << stopPos) - 1;
                            }
                            boolean stopAt0 = closing && stopPos == 0;

                            long pfx = prefixXor(delims);
                            if ((colons & vm) != ((expColon ? delims & pfx : delims & ~pfx) & vm)) break;

                            long afterDelim = ((delims << 1) | ((prevColon || prevComma) ? 1L : 0L)) & vm;
                            long afterColon = ((colons << 1) | (prevColon ? 1L : 0L)) & vm;
                            long afterComma = ((commas << 1) | (prevComma ? 1L : 0L)) & vm;
                            long afterClose = ((closeQ << 1) | (prevCloseQ ? 1L : 0L)) & vm;
                            long afterVal = (((num | closeQ) << 1)
                                    | ((prevNum || prevCloseQ) ? 1L : 0L)) & vm;
                            long afterNum = ((num << 1) | (prevNum ? 1L : 0L)) & vm;

                            if ((openQ & vm & ~afterDelim) != 0) break;
                            if ((afterComma & ~openQ) != 0) break;
                            if ((afterColon & ~(num | sign | openQ)) != 0) break;
                            if ((colons & vm & ~afterClose) != 0) break;
                            long closeFollow = ((delims >>> 1) & vm)
                                    | (closing ? (1L << (stopPos - 1)) : 0L) | (stopAt0 ? 1L : 0L);
                            if ((closeQ & vm & ~closeFollow) != 0) break;
                            if (prevCloseQ && !stopAt0 && (vm & 1L) != 0
                                    && ((colons | commas) & 1L) == 0) break;
                            if ((commas & vm & ~afterVal) != 0) break;
                            long numEnds = num & ~(num >>> 1) & vm;
                            long numTerm = (((commas | dot) >>> 1) & vm)
                                    | (closing ? (1L << (stopPos - 1)) : 0L) | (stopAt0 ? 1L : 0L);
                            if ((numEnds & ~numTerm) != 0) break;
                            if (prevNum && !stopAt0 && (vm & 1L) != 0
                                    && (num & 1L) == 0 && (commas & 1L) == 0 && (dot & 1L) == 0) break;
                            if ((sign & vm & ~afterColon) != 0) break;
                            if ((dot & vm & ~afterNum) != 0) break;
                            if ((((dot << 1) & ~num) & vm) != 0) break;
                            if (prevDot && !stopAt0 && (vm & 1L) != 0 && (num & 1L) == 0) break;
                            long valStartPos = (((colons | sign) << 1)
                                    | ((prevColon || prevSign) ? 1L : 0L)) & vm;
                            if ((zeros & valStartPos & ((num >>> 1) & vm)) != 0) break;
                            if (prevValStartZero && (vm & 1L) != 0 && (num & 1L) != 0) break;
                            if (!VectorStrictValidateKernel.dotsUnique(dot & vm, delims & vm,
                                    dotPending, delimSinceDot)) break;

                            if (closing) {
                                long lastVal = (num | closeQ) & vm;
                                if (stopPos == 0 || lastVal == 0
                                        || Long.highestOneBit(lastVal) != (1L << (stopPos - 1))
                                        || expColon != ((Long.bitCount(delims & vm) & 1) != 0)) {
                                    break;
                                }
                            }

                            // Block proven: emit completed keys (at ':') and values (at ',' / '}').
                            if (ti + 34 > tape.length) tape = grow(tape, fp);
                            long dm = delims & vm;
                            boolean emitColon = expColon;
                            while (dm != 0) {
                                int b = Long.numberOfTrailingZeros(dm);
                                dm &= dm - 1;
                                int pos = fp + b;
                                if (emitColon) {
                                    int len = pos - tokStart - 2;
                                    if ((len & ~MASK_29) != 0
                                            || (maxKeyLength >= 0 && len > maxKeyLength)) return false;
                                    tape[ti++] = packRange(TAG_STRING_CLEAN, tokStart + 1, len);
                                    tokStart = pos + 1;
                                    emitColon = false;
                                } else {
                                    if (d[tokStart] == '"') {
                                        int len = pos - tokStart - 2;
                                        if ((len & ~MASK_29) != 0
                                                || (maxStringLength >= 0 && len > maxStringLength)) return false;
                                        tape[ti++] = packRange(TAG_STRING_CLEAN, tokStart + 1, len);
                                    } else {
                                        int len = pos - tokStart;
                                        if ((len & ~MASK_29) != 0) return false;
                                        // SIMD numeric runs contain no exponent, so
                                        // scale <= token length: two compares prove limits.
                                        if ((maxNumberLength >= 0 && len > maxNumberLength)
                                                || (maxNumberScale >= 0 && len > maxNumberScale)) {
                                            return false;
                                        }
                                        int numTag = TAG_NUMBER_CANON;
                                        if ((len > 21 || dot != 0 || dotPending)
                                                && !isCanonicalSimpleNumber(d, tokStart, pos)) {
                                            if (compactLayout) markDirty(ti);
                                            numTag = TAG_NUMBER;
                                        }
                                        tape[ti++] = packRange(numTag, tokStart, len);
                                    }
                                    count++;
                                    tokStart = pos + 1;
                                    emitColon = true;
                                }
                            }
                            if (closing) {
                                int pos = fp + stopPos;
                                if (d[tokStart] == '"') {
                                    int len = pos - tokStart - 2;
                                    if ((len & ~MASK_29) != 0
                                            || (maxStringLength >= 0 && len > maxStringLength)) return false;
                                    tape[ti++] = packRange(TAG_STRING_CLEAN, tokStart + 1, len);
                                } else {
                                    int len = pos - tokStart;
                                    if ((len & ~MASK_29) != 0) return false;
                                    if ((maxNumberLength >= 0 && len > maxNumberLength)
                                            || (maxNumberScale >= 0 && len > maxNumberScale)) {
                                        return false;
                                    }
                                    int numTag = TAG_NUMBER_CANON;
                                    if ((len > 21 || dot != 0 || dotPending)
                                            && !isCanonicalSimpleNumber(d, tokStart, pos)) {
                                        if (compactLayout) markDirty(ti);
                                        numTag = TAG_NUMBER;
                                    }
                                    tape[ti++] = packRange(numTag, tokStart, len);
                                }
                                count++;
                                if (count >= 2) hasMultiKeyObject = true;
                                tape[headerIdx] = packContainer(TAG_OBJECT, count, ti);
                                this.p = pos + 1;
                                this.ti = ti;
                                return true;
                            }

                            if (delims != 0) delimSinceDot = true;
                            if (dot != 0) {
                                long lastDelim = Long.highestOneBit(delims);
                                long dotsAfterLastDelim = lastDelim != 0
                                        ? (dot & ~(lastDelim | (lastDelim - 1))) : dot;
                                if (dotsAfterLastDelim != 0) {
                                    dotPending = true;
                                    delimSinceDot = false;
                                }
                            }
                            prevNum = (num & TOP_BIT) != 0;
                            prevDot = (dot & TOP_BIT) != 0;
                            prevSign = (sign & TOP_BIT) != 0;
                            prevValStartZero = (zeros & TOP_BIT) != 0
                                    && ((colons | sign) & (TOP_BIT >>> 1)) != 0;
                            inStr ^= (Long.bitCount(quotes) & 1) != 0;
                            prevCloseQ = (closeQ & TOP_BIT) != 0;
                            prevColon = (colons & TOP_BIT) != 0;
                            prevComma = (commas & TOP_BIT) != 0;
                            expColon = emitColon;
                            fp += STEP;
                        }

                        if (fp > p) {
                            if (expColon) {
                                if (prevComma) {
                                    p = fp;
                                    continue;
                                } else if (prevCloseQ) {
                                    int len = (fp - 1) - (tokStart + 1);
                                    if ((len & ~MASK_29) != 0
                                            || (maxKeyLength >= 0 && len > maxKeyLength)) return false;
                                    if (ti >= tape.length) tape = grow(tape, fp);
                                    tape[ti++] = packRange(TAG_STRING_CLEAN, tokStart + 1, len);
                                    p = fp;
                                    if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                                    if (p >= end || d[p] != ':') return false;
                                    p++;
                                    this.p = p;
                                    this.ti = ti;
                                    if (!parseValue(depth)) return false;
                                    p = this.p;
                                    ti = this.ti;
                                    tape = this.tape;
                                    count++;
                                    if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                                    if (p >= end) return false;
                                    if (d[p] == '}') {
                                        if (count >= 2) hasMultiKeyObject = true;
                                        tape[headerIdx] = packContainer(TAG_OBJECT, count, ti);
                                        this.p = p + 1;
                                        this.ti = ti;
                                        return true;
                                    }
                                    if (d[p] != ',') return false;
                                    p++;
                                    if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                                    continue;
                                } else if (inStr) {
                                    p = tokStart;
                                } else {
                                    return false;
                                }
                            } else {
                                if (prevCloseQ) {
                                    int len = (fp - 1) - (tokStart + 1);
                                    if ((len & ~MASK_29) != 0
                                            || (maxStringLength >= 0 && len > maxStringLength)) return false;
                                    if (ti >= tape.length) tape = grow(tape, fp);
                                    tape[ti++] = packRange(TAG_STRING_CLEAN, tokStart + 1, len);
                                    p = fp;
                                } else {
                                    this.p = tokStart;
                                    this.ti = ti;
                                    if (!parseValue(depth)) return false;
                                    p = this.p;
                                    ti = this.ti;
                                    tape = this.tape;
                                }
                                count++;
                                if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                                if (p >= end) return false;
                                if (d[p] == '}') {
                                    if (count >= 2) hasMultiKeyObject = true;
                                    tape[headerIdx] = packContainer(TAG_OBJECT, count, ti);
                                    this.p = p + 1;
                                    this.ti = ti;
                                    return true;
                                }
                                if (d[p] != ',') return false;
                                p++;
                                if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                                continue;
                            }
                        }
                    }
                }

                // === GENERAL PATH ===
                if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                if (p >= end || d[p] != '"') return false;
                int kClose = scanCleanAsciiString(p, maxKeyLength);
                if (kClose < 0) return false;
                if (ti + 2 > tape.length) tape = grow(tape, p);
                tape[ti++] = packRange(TAG_STRING_CLEAN, p + 1, kClose - p - 1);
                p = kClose + 1;
                if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                if (p >= end || d[p] != ':') return false;
                p++;
                if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                if (p >= end) return false;
                byte vb = d[p];
                if (vb == '"') {
                    int vClose = scanCleanAsciiString(p, maxStringLength);
                    if (vClose < 0) return false;
                    tape[ti++] = packRange(TAG_STRING_CLEAN, p + 1, vClose - p - 1);
                    p = vClose + 1;
                    numMode = false;
                } else if ((vb >= '0' && vb <= '9') || vb == '-') {
                    int numRes = scanStrictNumber(p, ti);
                    if (numRes == -1) return false;
                    int numTag = numRes >= 0 ? TAG_NUMBER_CANON : TAG_NUMBER;
                    int numEnd = numRes >= 0 ? numRes : ~numRes;
                    tape[ti++] = packRange(numTag, p, numEnd - p);
                    p = numEnd;
                    numMode = true;
                } else {
                    this.p = p;
                    this.ti = ti;
                    if (!parseValue(depth)) return false;
                    p = this.p;
                    ti = this.ti;
                    tape = this.tape;
                }
                count++;
                if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                if (p >= end) return false;
                byte sep = d[p];
                if (sep == '}') {
                    if (count >= 2) hasMultiKeyObject = true;
                    tape[headerIdx] = packContainer(TAG_OBJECT, count, ti);
                    this.p = p + 1;
                    this.ti = ti;
                    return true;
                }
                if (sep != ',') return false;
                p++;
                if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
            }
        }

        private boolean parseArray(int depth) {
            if (depth > maxDepth) return false;
            final byte[] d = this.d;
            final int end = this.end;
            long[] tape = this.tape;
            int ti = this.ti;
            if (ti >= tape.length) tape = grow(tape, this.p);
            int headerIdx = ti++;
            int p = this.p + 1;
            if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
            if (p >= end) return false;
            if (d[p] == ']') {
                tape[headerIdx] = packContainer(TAG_ARRAY, 0, ti);
                this.p = p + 1;
                this.ti = ti;
                return true;
            }
            int count = 0;
            while (true) {
                this.p = p;
                this.ti = ti;
                if (!parseValue(depth)) return false;
                p = this.p;
                ti = this.ti;
                tape = this.tape;
                count++;
                if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                if (p >= end) return false;
                byte sep = d[p];
                if (sep == ']') {
                    tape[headerIdx] = packContainer(TAG_ARRAY, count, ti);
                    this.p = p + 1;
                    this.ti = ti;
                    return true;
                }
                if (sep != ',') return false;
                p++;
                if (p < end && d[p] <= ' ') p = skipInternalWs(d, p, end);
                if (p >= end || d[p] == ']') return false;
            }
        }
    }
}
