package io.hyperfoil.tools.jjq.vector;

import io.hyperfoil.tools.jjq.value.JqValues;
import jdk.incubator.vector.ByteVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Zero-allocation two-stage L1-chunked SIMD structural + fused-UTF-8 strict
 * JSON validator for pretty-printed, {@code jsonb::text}-spaced, flat-array,
 * UTF-8, escaped, and general JSON documents (issue #378 #2).
 *
 * <p>Stage 1 processes the input in 4 KiB L1-resident windows (64 × 64-byte
 * blocks) split into two register-clean sub-passes:</p>
 * <ol>
 *   <li><b>Pass 1A ({@code classifyBlocks512} / {@code classifyBlocks256})</b>:
 *       pure {@link ByteVector} SIMD loop (zero {@code reinterpretAsInts()}
 *       boxing, zero calls) fusing Keiser-Lemire UTF-8 validation,
 *       backslash/quote/in-string tracking, outside-string control/non-ASCII/
 *       backslash rejection, and {@code vpermb} structural/whitespace
 *       classification into a 512-byte {@code long[64]} mask buffer;</li>
 *   <li><b>Pass 1B ({@code flattenMasksClean} / {@code flattenMasksWithEscapes})</b>:
 *       tight 6-register GPR 8-wide {@code tzcnt}/{@code blsr} extractor
 *       writing structural byte offsets (sign bit = escaped closing quote)
 *       into a pooled L1-hot {@code int[]} index buffer, delegating clean
 *       spans between escaped blocks to the zero-spill clean extractor.</li>
 * </ol>
 *
 * <p>Stage 2 runs a flat iterative (zero-recursion) grammar validator directly
 * off the L1-hot structural index with zero heap allocations ({@code 0 B/op}
 * via striped pooled state): nesting up to depth 63 packs the entire container
 * stack into a single 64-bit register ({@code long containerMask}), eliminating
 * per-container call/return overhead and C2 stack spills across nested objects
 * and arrays. Depths 64..{@value #MAX_RECURSION} seamlessly hand off to an
 * explicit byte stack; deeper documents decline cleanly to scalar
 * {@code StrictByteValidator}.</p>
 */
final class SimdStructuralValidator {

    /** Minimum document byte length to engage the two-stage SIMD validator. */
    static final int MIN_BYTES = 512;

    /** Maximum nesting depth served before declining cleanly to scalar StrictByteValidator. */
    private static final int MAX_RECURSION = 256;
    /** Maximum depth tracked in the single-register 64-bit container bitmask. */
    private static final int MASK_MAX_DEPTH = 63;

    private static final int STEP = 64;
    /** 64 × 64 B = 4 KiB input window -> input + masks + idx fit comfortably inside 32 KiB L1d. */
    private static final int CHUNK_BLOCKS = 64;
    private static final int CHUNK_BYTES = CHUNK_BLOCKS * STEP;
    /** Extra headroom for up to 8 retained tail indices + 8-wide unrolled overwrite slack. */
    private static final int IDX_CAPACITY = CHUNK_BYTES + STEP + 32;

    private static final int VECTOR_BITS = VectorSupport.preferredBits();
    private static final VectorSpecies<Byte> B512 = ByteVector.SPECIES_512;
    private static final VectorSpecies<Byte> B256 = ByteVector.SPECIES_256;

    private static final long EVEN_BITS = 0x5555_5555_5555_5555L;
    private static final long ODD_BITS = ~EVEN_BITS;
    private static final long BACKSLASH_PATTERN = 0x5C5C_5C5C_5C5C_5C5CL;

    // Keiser-Lemire SIMD UTF-8 validation error bit flags.
    private static final byte TOO_SHORT = 1;
    private static final byte TOO_LONG = 1 << 1;
    private static final byte OVERLONG_3BYTE = 1 << 2;
    private static final byte TOO_LARGE = 1 << 3;
    private static final byte SURROGATE = 1 << 4;
    private static final byte OVERLONG_2BYTE = 1 << 5;
    private static final byte TOO_LARGE_1000 = 1 << 6;
    private static final byte OVERLONG_4BYTE = 1 << 6;
    private static final byte TWO_CONTINUATIONS = (byte) (1 << 7);
    private static final byte MAX_2_LEAD = (byte) 0xDF;
    private static final byte MAX_3_LEAD = (byte) 0xEF;

    // Lookup tables for 512-bit species.
    private static final ByteVector WS_TABLE_512 = makeTable(B512,
            new byte[]{' ', 2, 1, 1, 1, 1, 1, 1, 1, '\t', '\n', 1, 1, '\r', 1, 1});
    private static final ByteVector OP_TABLE_512 = makeTable(B512,
            new byte[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, ':', '{', ',', '}', 0, 0});
    private static final ByteVector UTF8_B1_HI_512 = makeTable(B512, utf8Byte1HighArray());
    private static final ByteVector UTF8_B1_LO_512 = makeTable(B512, utf8Byte1LowArray());
    private static final ByteVector UTF8_B2_HI_512 = makeTable(B512, utf8Byte2HighArray());
    private static final ByteVector UTF8_INCOMPLETE_512 = makeIncompleteCheck(B512);

    // Lookup tables for 256-bit species.
    private static final ByteVector WS_TABLE_256 = makeTable(B256,
            new byte[]{' ', 2, 1, 1, 1, 1, 1, 1, 1, '\t', '\n', 1, 1, '\r', 1, 1});
    private static final ByteVector OP_TABLE_256 = makeTable(B256,
            new byte[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, ':', '{', ',', '}', 0, 0});
    private static final ByteVector UTF8_B1_HI_256 = makeTable(B256, utf8Byte1HighArray());
    private static final ByteVector UTF8_B1_LO_256 = makeTable(B256, utf8Byte1LowArray());
    private static final ByteVector UTF8_B2_HI_256 = makeTable(B256, utf8Byte2HighArray());
    private static final ByteVector UTF8_INCOMPLETE_256 = makeIncompleteCheck(B256);

    /** 256-entry ASCII hex nibble lookup table (-1 for non-hex). */
    private static final byte[] HEX_NIBBLES = new byte[256];
    static {
        Arrays.fill(HEX_NIBBLES, (byte) -1);
        for (int i = 0; i < 10; i++) HEX_NIBBLES['0' + i] = (byte) i;
        for (int i = 0; i < 6; i++) {
            HEX_NIBBLES['a' + i] = (byte) (10 + i);
            HEX_NIBBLES['A' + i] = (byte) (10 + i);
        }
    }

    /** Striped lock-free state pool (0 B/op per validation, virtual-thread safe). */
    private static final int POOL_SLOTS = 16;
    private static final AtomicReferenceArray<State> STATE_POOL =
            new AtomicReferenceArray<>(POOL_SLOTS);

    private static State acquireState() {
        int slot = (int) (Thread.currentThread().threadId() & (POOL_SLOTS - 1));
        State s = STATE_POOL.getAndSet(slot, null);
        return s != null ? s : new State();
    }

    private static void releaseState(State s) {
        s.d = null; // never pin caller's byte[] in static pool
        int slot = (int) (Thread.currentThread().threadId() & (POOL_SLOTS - 1));
        STATE_POOL.lazySet(slot, s);
    }

    private SimdStructuralValidator() {}

    static boolean validate(byte[] bytes, int start, int end, int maxDepth,
                            int maxNumberLength, int maxNumberScale,
                            int maxStringLength, int maxKeyLength) {
        return validateWithWidth(bytes, start, end, maxDepth,
                maxNumberLength, maxNumberScale, maxStringLength, maxKeyLength, VECTOR_BITS);
    }

    static boolean validateCanonical(byte[] bytes, int start, int end, int maxDepth,
                                     int maxNumberLength, int maxNumberScale,
                                     int maxStringLength, int maxKeyLength) {
        return validateCanonicalWithWidth(bytes, start, end, maxDepth,
                maxNumberLength, maxNumberScale, maxStringLength, maxKeyLength, VECTOR_BITS);
    }

    /** Package-private hook allowing tests to exercise both 512-bit and 256-bit indexers. */
    static boolean validateWithWidth(byte[] bytes, int start, int end, int maxDepth,
                                     int maxNumberLength, int maxNumberScale,
                                     int maxStringLength, int maxKeyLength,
                                     int vectorBits) {
        return runValidate(bytes, start, end, maxDepth,
                maxNumberLength, maxNumberScale, maxStringLength, maxKeyLength, vectorBits, false);
    }

    /** Package-private hook allowing tests to exercise canonical validation at 512-bit and 256-bit. */
    static boolean validateCanonicalWithWidth(byte[] bytes, int start, int end, int maxDepth,
                                              int maxNumberLength, int maxNumberScale,
                                              int maxStringLength, int maxKeyLength,
                                              int vectorBits) {
        return runValidate(bytes, start, end, maxDepth,
                maxNumberLength, maxNumberScale, maxStringLength, maxKeyLength, vectorBits, true);
    }

    private static boolean runValidate(byte[] bytes, int start, int end, int maxDepth,
                                       int maxNumberLength, int maxNumberScale,
                                       int maxStringLength, int maxKeyLength,
                                       int vectorBits, boolean canonicalOnly) {
        if (vectorBits < 256 || start >= end) return false;
        Objects.checkFromToIndex(start, end, bytes.length);
        byte first = bytes[start];
        if (first == ' ' || first == '\n' || first == '\r' || first == '\t') return false;
        State state = acquireState();
        try {
            state.reset(bytes, start, end, maxDepth,
                    maxNumberLength, maxNumberScale, maxStringLength, maxKeyLength,
                    vectorBits >= 512, canonicalOnly);
            return state.validate();
        } finally {
            releaseState(state);
        }
    }

    // Fast-run return status codes.
    private static final int FAST_DONE = 0;
    private static final int FAST_ERROR = -1;
    private static final int FAST_REFILL = -2;
    private static final int FAST_EXPECT_SEP = -3;
    private static final int FAST_SLOW_KEY = -4;
    private static final int FAST_SLOW_VAL = -5;
    private static final int FAST_DEEP = -6;
    private static final int FAST_SWITCH = -7;

    private static final class State {
        // Pooled L1-resident scratch buffers.
        final long[] structMasks = new long[CHUNK_BLOCKS];
        final int[] escBlocks = new int[CHUNK_BLOCKS];
        final long[] escCloseMasks = new long[CHUNK_BLOCKS];
        final int[] idx = new int[IDX_CAPACITY];
        /** 3 prefix bytes (prev1..prev3) + 64-byte block for head/tail boundary blocks. */
        final byte[] tail = new byte[STEP + 4];
        /** Explicit container type stack used only if nesting exceeds depth 63 (1=obj, 0=arr). */
        final byte[] deepStack = new byte[MAX_RECURSION + 1];

        // Per-call parameters.
        byte[] d;
        int baseOffset;
        int end;
        int effectiveMaxDepth;
        int maxNumberLength;
        int maxNumberScale;
        boolean fastStrictNumber;
        /** Integer.MAX_VALUE when length limit cannot possibly be exceeded by this document. */
        int effMaxStrLen;
        int effMaxKeyLen;
        boolean use512;
        boolean canonicalOnly;

        // Stage 1 streaming state across 4 KiB L1 chunks.
        int chunkPos;
        boolean eofReached;
        long prevInString;
        long prevEscaped;
        long prevScalar;
        long prevIncomplete;
        boolean strHasEscape;
        int chunkEscCount;
        long errorMask;

        // Stage 2 iterative cursor & sentinel-bit container stack state.
        // Bit 0 = current container (1=object, 0=array); highest set bit = sentinel (bit depth).
        // mask == 1L <=> depth == 0; mask < 0L <=> depth == 63.
        int si;
        long containerMask;

        void reset(byte[] d, int start, int end, int maxDepth,
                   int maxNumberLength, int maxNumberScale,
                   int maxStringLength, int maxKeyLength,
                   boolean use512, boolean canonicalOnly) {
            this.d = d;
            this.baseOffset = start;
            this.chunkPos = start;
            this.end = end;
            this.effectiveMaxDepth = Math.min(maxDepth, MAX_RECURSION);
            this.maxNumberLength = maxNumberLength;
            this.maxNumberScale = maxNumberScale;
            this.fastStrictNumber = (maxNumberLength < 0 || maxNumberLength >= 38)
                    && (maxNumberScale < 0 || maxNumberScale >= 1014);
            int docLen = end - start;
            this.effMaxStrLen = (maxStringLength < 0 || docLen <= maxStringLength)
                    ? Integer.MAX_VALUE : maxStringLength;
            this.effMaxKeyLen = (maxKeyLength < 0 || docLen <= maxKeyLength)
                    ? Integer.MAX_VALUE : maxKeyLength;
            this.use512 = use512;
            this.canonicalOnly = canonicalOnly;

            this.eofReached = false;
            this.prevInString = 0L;
            this.prevEscaped = 0L;
            this.prevScalar = 0L;
            this.prevIncomplete = 0L;
            this.strHasEscape = false;
            this.errorMask = 0L;
            this.si = 0;
            this.containerMask = 1L;
        }

        private int refillKeep(int si, int idxCount, int minNeeded) {
            final int[] idx = this.idx;
            int rem = idxCount - si;
            if (rem > 0 && si > 0) {
                for (int i = 0; i < rem; i++) {
                    idx[i] = idx[si + i];
                }
            }
            int w = rem;
            while (w < minNeeded && !eofReached) {
                w = use512 ? indexChunk512(w) : indexChunk256(w);
                if (errorMask != 0L) return -1;
            }
            return w;
        }

        private boolean verifyEof(int si, int idxCount) {
            if (si != idxCount) return false;
            while (!eofReached) {
                int w = use512 ? indexChunk512(0) : indexChunk256(0);
                if (errorMask != 0L || w != 0) return false;
            }
            return (errorMask | prevInString | prevEscaped | prevIncomplete) == 0L;
        }

        // ====================================================================
        //  Stage 1: Pass 1A (pure SIMD -> long[64]) + Pass 1B (clean spans -> idx[])
        // ====================================================================

        private static long validateUtf8512(byte[] d, int offset) {
            ByteVector chunk = ByteVector.fromArray(B512, d, offset);
            ByteVector prev1 = ByteVector.fromArray(B512, d, offset - 1);
            ByteVector prev2 = ByteVector.fromArray(B512, d, offset - 2);
            ByteVector prev3 = ByteVector.fromArray(B512, d, offset - 3);
            ByteVector b2Hi = chunk.lanewise(VectorOperators.LSHR, 4);
            ByteVector b1Hi = prev1.lanewise(VectorOperators.LSHR, 4);
            ByteVector b1Lo = prev1.and((byte) 0x0F);
            ByteVector firstCheck = b1Hi.selectFrom(UTF8_B1_HI_512)
                    .and(b1Lo.selectFrom(UTF8_B1_LO_512))
                    .and(b2Hi.selectFrom(UTF8_B2_HI_512));
            VectorMask<Byte> is3 = prev2.compare(VectorOperators.UGT, MAX_2_LEAD);
            VectorMask<Byte> is4 = prev3.compare(VectorOperators.UGT, MAX_3_LEAD);
            ByteVector secondCheck = firstCheck.add((byte) 0x80, is3.or(is4));
            return secondCheck.compare(VectorOperators.NE, (byte) 0).toLong();
        }

        private int indexBlock0_512(int w) {
            final byte[] d = this.d;
            final byte[] tail = this.tail;
            final int offset = this.baseOffset;
            tail[0] = 0;
            tail[1] = 0;
            tail[2] = 0;
            System.arraycopy(d, offset, tail, 3, STEP);
            ByteVector chunk = ByteVector.fromArray(B512, tail, 3);

            long nonAscii = chunk.compare(VectorOperators.LT, (byte) 0).toLong();
            if (nonAscii != 0L) {
                prevIncomplete = chunk.compare(VectorOperators.UGE, UTF8_INCOMPLETE_512).toLong();
                errorMask |= validateUtf8512(tail, 3);
            }

            long rawBs = chunk.compare(VectorOperators.EQ, (byte) '\\').toLong();
            long escaped;
            if (rawBs == 0L) {
                escaped = 0L;
            } else {
                long follows = rawBs << 1;
                long oddStarts = rawBs & ODD_BITS & ~follows;
                long seq = oddStarts + rawBs;
                prevEscaped = ((oddStarts & rawBs) | ((oddStarts | rawBs) & ~seq)) >>> 63;
                escaped = (EVEN_BITS ^ (seq << 1)) & follows;
            }

            long lowOrNonAscii = chunk.compare(VectorOperators.LT, (byte) 0x20).toLong();
            long quote = chunk.compare(VectorOperators.EQ, (byte) '"').toLong() & ~escaped;
            long inString = prefixXor(quote);
            prevInString = inString >> 63;

            ByteVector lowNib = chunk.and((byte) 0x0F);
            long whitespace = chunk.compare(VectorOperators.EQ, lowNib.selectFrom(WS_TABLE_512)).toLong();
            long op = chunk.or((byte) 0x20)
                    .compare(VectorOperators.EQ, lowNib.selectFrom(OP_TABLE_512)).toLong();

            errorMask |= ((lowOrNonAscii & ~whitespace) | rawBs) & ~inString;
            if (this.canonicalOnly) {
                errorMask |= (lowOrNonAscii & ~nonAscii) & inString;
            }

            long scalar = ~(op | whitespace);
            long nonQuoteScalar = scalar & ~quote;
            long followsScalar = nonQuoteScalar << 1;
            prevScalar = nonQuoteScalar >>> 63;
            long potentialScalarStart = scalar & ~followsScalar;
            long structurals = (op | potentialScalarStart | quote) & ~(inString & ~quote);

            long bsInStr = rawBs & inString;
            if (bsInStr == 0L) {
                if (structurals != 0L) w = writeBitsClean(idx, w, offset, structurals);
            } else {
                long res = tagAndWriteEscaped(idx, w, offset, structurals, quote & ~inString, bsInStr, false);
                w = (int) res;
                strHasEscape = res < 0L;
            }
            this.chunkPos = offset + STEP;
            return w;
        }

        /** Pass 1A (512-bit, canonical): identical to {@link #classifyBlocks512} plus rejects raw {@code < 0x20} inside strings. */
        private int classifyBlocksCanonical512(int startOff, int nBlocks) {
            final byte[] d = this.d;
            final long[] structMasks = this.structMasks;

            long prevInString = this.prevInString;
            long prevEscaped = this.prevEscaped;
            long prevScalar = this.prevScalar;
            long prevIncomplete = this.prevIncomplete;
            long errors = this.errorMask;
            this.chunkEscCount = 0;

            int offset = startOff;
            for (int i = 0; i < nBlocks; i++, offset += STEP) {
                ByteVector chunk = ByteVector.fromArray(B512, d, offset);

                long nonAscii = chunk.compare(VectorOperators.LT, (byte) 0).toLong();
                if (nonAscii == 0L) {
                    errors |= prevIncomplete;
                    prevIncomplete = 0L;
                } else {
                    prevIncomplete = chunk.compare(VectorOperators.UGE, UTF8_INCOMPLETE_512).toLong();
                    errors |= validateUtf8512(d, offset);
                }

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

                long unescaped = chunk.compare(VectorOperators.ULE, (byte) 0x1F).toLong();
                long quote = chunk.compare(VectorOperators.EQ, (byte) '"').toLong() & ~escaped;
                long inString = prefixXor(quote) ^ prevInString;
                prevInString = inString >> 63;

                ByteVector lowNib = chunk.and((byte) 0x0F);
                long whitespace = chunk.compare(VectorOperators.EQ, lowNib.selectFrom(WS_TABLE_512)).toLong();
                long op = chunk.or((byte) 0x20)
                        .compare(VectorOperators.EQ, lowNib.selectFrom(OP_TABLE_512)).toLong();

                errors |= (unescaped & (~whitespace | inString)) | ((nonAscii | rawBs) & ~inString);

                long scalar = ~(op | whitespace);
                long nonQuoteScalar = scalar & ~quote;
                long followsScalar = (nonQuoteScalar << 1) | prevScalar;
                prevScalar = nonQuoteScalar >>> 63;
                long potentialScalarStart = scalar & ~followsScalar;
                structMasks[i] = (op | potentialScalarStart | quote) & ~(inString & ~quote);

                long bsInStr = rawBs & inString;
                if (bsInStr != 0L || this.strHasEscape) {
                    recordEscapedBlock(i, quote & ~inString, bsInStr);
                }
            }

            this.chunkPos = offset;
            this.prevInString = prevInString;
            this.prevEscaped = prevEscaped;
            this.prevScalar = prevScalar;
            this.prevIncomplete = prevIncomplete;
            this.errorMask = errors;
            return this.chunkEscCount;
        }

        /** Pass 1A (512-bit): pure AVX-512 classification over up to 64 blocks (4 KiB). */
        private int classifyBlocks512(int startOff, int nBlocks) {
            final byte[] d = this.d;
            final long[] structMasks = this.structMasks;

            long prevInString = this.prevInString;
            long prevEscaped = this.prevEscaped;
            long prevScalar = this.prevScalar;
            long prevIncomplete = this.prevIncomplete;
            long errors = this.errorMask;
            this.chunkEscCount = 0;

            int offset = startOff;
            for (int i = 0; i < nBlocks; i++, offset += STEP) {
                ByteVector chunk = ByteVector.fromArray(B512, d, offset);

                long nonAscii = chunk.compare(VectorOperators.LT, (byte) 0).toLong();
                if (nonAscii == 0L) {
                    errors |= prevIncomplete;
                    prevIncomplete = 0L;
                } else {
                    prevIncomplete = chunk.compare(VectorOperators.UGE, UTF8_INCOMPLETE_512).toLong();
                    errors |= validateUtf8512(d, offset);
                }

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

                long lowOrNonAscii = chunk.compare(VectorOperators.LT, (byte) 0x20).toLong();
                long quote = chunk.compare(VectorOperators.EQ, (byte) '"').toLong() & ~escaped;
                long inString = prefixXor(quote) ^ prevInString;
                prevInString = inString >> 63;

                ByteVector lowNib = chunk.and((byte) 0x0F);
                long whitespace = chunk.compare(VectorOperators.EQ, lowNib.selectFrom(WS_TABLE_512)).toLong();
                long op = chunk.or((byte) 0x20)
                        .compare(VectorOperators.EQ, lowNib.selectFrom(OP_TABLE_512)).toLong();

                errors |= ((lowOrNonAscii & ~whitespace) | rawBs) & ~inString;

                long scalar = ~(op | whitespace);
                long nonQuoteScalar = scalar & ~quote;
                long followsScalar = (nonQuoteScalar << 1) | prevScalar;
                prevScalar = nonQuoteScalar >>> 63;
                long potentialScalarStart = scalar & ~followsScalar;
                structMasks[i] = (op | potentialScalarStart | quote) & ~(inString & ~quote);

                long bsInStr = rawBs & inString;
                if (bsInStr != 0L || this.strHasEscape) {
                    recordEscapedBlock(i, quote & ~inString, bsInStr);
                }
            }

            this.chunkPos = offset;
            this.prevInString = prevInString;
            this.prevEscaped = prevEscaped;
            this.prevScalar = prevScalar;
            this.prevIncomplete = prevIncomplete;
            this.errorMask = errors;
            return this.chunkEscCount;
        }

        private void recordEscapedBlock(int blockIdx, long remClose, long remBs) {
            boolean hasEsc = this.strHasEscape;
            long escCloseQ = 0L;
            while (remClose != 0L) {
                int cBit = Long.numberOfTrailingZeros(remClose);
                long before = (1L << cBit) - 1;
                if (hasEsc || (remBs & before) != 0L) {
                    escCloseQ |= (1L << cBit);
                }
                remBs &= ~before;
                hasEsc = false;
                remClose &= remClose - 1;
            }
            if (remBs != 0L) hasEsc = true;
            this.strHasEscape = hasEsc;
            if (escCloseQ != 0L) {
                int ec = this.chunkEscCount;
                this.escBlocks[ec] = blockIdx;
                this.escCloseMasks[ec] = escCloseQ;
                this.chunkEscCount = ec + 1;
            }
        }

        private int indexChunk512(int w) {
            final int end = this.end;
            int offset = this.chunkPos;
            int chunkEnd = Math.min(end, offset + CHUNK_BYTES);
            int fullEnd = offset + ((chunkEnd - offset) & ~63);

            if (offset == this.baseOffset && offset < fullEnd) {
                w = indexBlock0_512(w);
                if (this.errorMask != 0L) return w;
                offset = this.chunkPos;
            }

            int nBlocks = (fullEnd - offset) >>> 6;
            if (nBlocks > 0) {
                int escCount = this.canonicalOnly
                        ? classifyBlocksCanonical512(offset, nBlocks)
                        : classifyBlocks512(offset, nBlocks);
                if (this.errorMask != 0L) return w;
                w = escCount == 0
                        ? flattenMasksClean(structMasks, 0, nBlocks, offset, idx, w)
                        : flattenMasksWithEscapes(structMasks, escBlocks, escCloseMasks,
                                escCount, nBlocks, offset, idx, w);
                offset = this.chunkPos;
            }

            if (offset == fullEnd && chunkEnd == end) {
                w = indexTail512(w, offset);
            }
            return w;
        }

        private int indexTail512(int w, int offset) {
            final int rem = this.end - offset;
            if (rem > 0) {
                final byte[] d = this.d;
                final byte[] tail = this.tail;
                int avail = offset - baseOffset;
                tail[0] = avail >= 3 ? d[offset - 3] : 0;
                tail[1] = avail >= 2 ? d[offset - 2] : 0;
                tail[2] = avail >= 1 ? d[offset - 1] : 0;
                System.arraycopy(d, offset, tail, 3, rem);
                Arrays.fill(tail, 3 + rem, 3 + STEP, (byte) ' ');
                long validMask = (1L << rem) - 1;
                ByteVector chunk = ByteVector.fromArray(B512, tail, 3);

                long nonAscii = chunk.compare(VectorOperators.LT, (byte) 0).toLong();
                if (nonAscii == 0L) {
                    errorMask |= prevIncomplete;
                    prevIncomplete = 0L;
                } else {
                    prevIncomplete = chunk.compare(VectorOperators.UGE, UTF8_INCOMPLETE_512).toLong();
                    errorMask |= validateUtf8512(tail, 3);
                }

                long rawBs = chunk.compare(VectorOperators.EQ, (byte) '\\').toLong() & validMask;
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

                long lowOrNonAscii = chunk.compare(VectorOperators.LT, (byte) 0x20).toLong() & validMask;
                long quote = chunk.compare(VectorOperators.EQ, (byte) '"').toLong() & validMask & ~escaped;
                long inString = prefixXor(quote) ^ prevInString;
                prevInString = ((inString >>> (rem - 1)) & 1L) != 0L ? -1L : 0L;

                ByteVector lowNib = chunk.and((byte) 0x0F);
                long whitespace = chunk.compare(VectorOperators.EQ, lowNib.selectFrom(WS_TABLE_512)).toLong();
                long op = chunk.or((byte) 0x20)
                        .compare(VectorOperators.EQ, lowNib.selectFrom(OP_TABLE_512)).toLong() & validMask;

                errorMask |= ((lowOrNonAscii & ~whitespace) | rawBs) & ~inString;
                if (this.canonicalOnly) {
                    errorMask |= (lowOrNonAscii & ~nonAscii) & inString;
                }

                long scalar = ~(op | whitespace);
                long nonQuoteScalar = scalar & ~quote;
                long followsScalar = (nonQuoteScalar << 1) | prevScalar;
                long potentialScalarStart = scalar & ~followsScalar;
                long structurals = (op | potentialScalarStart | quote) & ~(inString & ~quote) & validMask;

                long bsInStr = rawBs & inString;
                if (bsInStr == 0L && !strHasEscape) {
                    if (structurals != 0L) w = writeBitsClean(idx, w, offset, structurals);
                } else {
                    long res = tagAndWriteEscaped(idx, w, offset, structurals, quote & ~inString, bsInStr, strHasEscape);
                    w = (int) res;
                    strHasEscape = res < 0L;
                }
                this.chunkPos = this.end;
            }
            this.eofReached = true;
            return w;
        }

        private static long validateUtf8256(byte[] d, int offset) {
            ByteVector chunk = ByteVector.fromArray(B256, d, offset);
            ByteVector prev1 = ByteVector.fromArray(B256, d, offset - 1);
            ByteVector prev2 = ByteVector.fromArray(B256, d, offset - 2);
            ByteVector prev3 = ByteVector.fromArray(B256, d, offset - 3);
            ByteVector b2Hi = chunk.lanewise(VectorOperators.LSHR, 4);
            ByteVector b1Hi = prev1.lanewise(VectorOperators.LSHR, 4);
            ByteVector b1Lo = prev1.and((byte) 0x0F);
            ByteVector firstCheck = b1Hi.selectFrom(UTF8_B1_HI_256)
                    .and(b1Lo.selectFrom(UTF8_B1_LO_256))
                    .and(b2Hi.selectFrom(UTF8_B2_HI_256));
            VectorMask<Byte> is3 = prev2.compare(VectorOperators.UGT, MAX_2_LEAD);
            VectorMask<Byte> is4 = prev3.compare(VectorOperators.UGT, MAX_3_LEAD);
            ByteVector secondCheck = firstCheck.add((byte) 0x80, is3.or(is4));
            return secondCheck.compare(VectorOperators.NE, (byte) 0).toLong();
        }

        private int indexBlock0_256(int w) {
            final byte[] d = this.d;
            final byte[] tail = this.tail;
            final int offset = this.baseOffset;
            tail[0] = 0;
            tail[1] = 0;
            tail[2] = 0;
            System.arraycopy(d, offset, tail, 3, STEP);
            ByteVector c0 = ByteVector.fromArray(B256, tail, 3);
            ByteVector c1 = ByteVector.fromArray(B256, tail, 3 + 32);

            long na0 = c0.compare(VectorOperators.LT, (byte) 0).toLong();
            if (na0 != 0L) {
                prevIncomplete = c0.compare(VectorOperators.UGE, UTF8_INCOMPLETE_256).toLong();
                errorMask |= validateUtf8256(tail, 3);
            }
            long na1 = c1.compare(VectorOperators.LT, (byte) 0).toLong();
            if (na1 == 0L) {
                errorMask |= prevIncomplete;
                prevIncomplete = 0L;
            } else {
                prevIncomplete = c1.compare(VectorOperators.UGE, UTF8_INCOMPLETE_256).toLong();
                errorMask |= validateUtf8256(tail, 3 + 32);
            }

            long rawBs = c0.compare(VectorOperators.EQ, (byte) '\\').toLong()
                    | (c1.compare(VectorOperators.EQ, (byte) '\\').toLong() << 32);
            long escaped;
            if (rawBs == 0L) {
                escaped = 0L;
            } else {
                long follows = rawBs << 1;
                long oddStarts = rawBs & ODD_BITS & ~follows;
                long seq = oddStarts + rawBs;
                prevEscaped = ((oddStarts & rawBs) | ((oddStarts | rawBs) & ~seq)) >>> 63;
                escaped = (EVEN_BITS ^ (seq << 1)) & follows;
            }

            long lowOrNonAscii = c0.compare(VectorOperators.LT, (byte) 0x20).toLong()
                    | (c1.compare(VectorOperators.LT, (byte) 0x20).toLong() << 32);
            long quote = (c0.compare(VectorOperators.EQ, (byte) '"').toLong()
                    | (c1.compare(VectorOperators.EQ, (byte) '"').toLong() << 32)) & ~escaped;
            long inString = prefixXor(quote);
            prevInString = inString >> 63;

            ByteVector low0 = c0.and((byte) 0x0F);
            ByteVector low1 = c1.and((byte) 0x0F);
            long whitespace = c0.compare(VectorOperators.EQ, low0.selectFrom(WS_TABLE_256)).toLong()
                    | (c1.compare(VectorOperators.EQ, low1.selectFrom(WS_TABLE_256)).toLong() << 32);
            long op = c0.or((byte) 0x20).compare(VectorOperators.EQ, low0.selectFrom(OP_TABLE_256)).toLong()
                    | (c1.or((byte) 0x20).compare(VectorOperators.EQ, low1.selectFrom(OP_TABLE_256)).toLong() << 32);

            errorMask |= ((lowOrNonAscii & ~whitespace) | rawBs) & ~inString;
            if (this.canonicalOnly) {
                errorMask |= (lowOrNonAscii & ~(na0 | (na1 << 32))) & inString;
            }

            long scalar = ~(op | whitespace);
            long nonQuoteScalar = scalar & ~quote;
            long followsScalar = nonQuoteScalar << 1;
            prevScalar = nonQuoteScalar >>> 63;
            long potentialScalarStart = scalar & ~followsScalar;
            long structurals = (op | potentialScalarStart | quote) & ~(inString & ~quote);

            long bsInStr = rawBs & inString;
            if (bsInStr == 0L) {
                if (structurals != 0L) w = writeBitsClean(idx, w, offset, structurals);
            } else {
                long res = tagAndWriteEscaped(idx, w, offset, structurals, quote & ~inString, bsInStr, false);
                w = (int) res;
                strHasEscape = res < 0L;
            }
            this.chunkPos = offset + STEP;
            return w;
        }

        private int classifyBlocksCanonical256(int startOff, int nBlocks) {
            final byte[] d = this.d;
            final long[] structMasks = this.structMasks;

            long prevInString = this.prevInString;
            long prevEscaped = this.prevEscaped;
            long prevScalar = this.prevScalar;
            long prevIncomplete = this.prevIncomplete;
            long errors = this.errorMask;
            this.chunkEscCount = 0;

            int offset = startOff;
            for (int i = 0; i < nBlocks; i++, offset += STEP) {
                ByteVector c0 = ByteVector.fromArray(B256, d, offset);
                ByteVector c1 = ByteVector.fromArray(B256, d, offset + 32);

                long na0 = c0.compare(VectorOperators.LT, (byte) 0).toLong();
                if (na0 == 0L) {
                    errors |= prevIncomplete;
                    prevIncomplete = 0L;
                } else {
                    prevIncomplete = c0.compare(VectorOperators.UGE, UTF8_INCOMPLETE_256).toLong();
                    errors |= validateUtf8256(d, offset);
                }
                long na1 = c1.compare(VectorOperators.LT, (byte) 0).toLong();
                if (na1 == 0L) {
                    errors |= prevIncomplete;
                    prevIncomplete = 0L;
                } else {
                    prevIncomplete = c1.compare(VectorOperators.UGE, UTF8_INCOMPLETE_256).toLong();
                    errors |= validateUtf8256(d, offset + 32);
                }
                long nonAscii = na0 | (na1 << 32);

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

                long unescaped = c0.compare(VectorOperators.ULE, (byte) 0x1F).toLong()
                        | (c1.compare(VectorOperators.ULE, (byte) 0x1F).toLong() << 32);
                long quote = (c0.compare(VectorOperators.EQ, (byte) '"').toLong()
                        | (c1.compare(VectorOperators.EQ, (byte) '"').toLong() << 32)) & ~escaped;
                long inString = prefixXor(quote) ^ prevInString;
                prevInString = inString >> 63;

                ByteVector low0 = c0.and((byte) 0x0F);
                ByteVector low1 = c1.and((byte) 0x0F);
                long whitespace = c0.compare(VectorOperators.EQ, low0.selectFrom(WS_TABLE_256)).toLong()
                        | (c1.compare(VectorOperators.EQ, low1.selectFrom(WS_TABLE_256)).toLong() << 32);
                long op = c0.or((byte) 0x20).compare(VectorOperators.EQ, low0.selectFrom(OP_TABLE_256)).toLong()
                        | (c1.or((byte) 0x20).compare(VectorOperators.EQ, low1.selectFrom(OP_TABLE_256)).toLong() << 32);

                errors |= (unescaped & (~whitespace | inString)) | ((nonAscii | rawBs) & ~inString);

                long scalar = ~(op | whitespace);
                long nonQuoteScalar = scalar & ~quote;
                long followsScalar = (nonQuoteScalar << 1) | prevScalar;
                prevScalar = nonQuoteScalar >>> 63;
                long potentialScalarStart = scalar & ~followsScalar;
                structMasks[i] = (op | potentialScalarStart | quote) & ~(inString & ~quote);

                long bsInStr = rawBs & inString;
                if (bsInStr != 0L || this.strHasEscape) {
                    recordEscapedBlock(i, quote & ~inString, bsInStr);
                }
            }

            this.chunkPos = offset;
            this.prevInString = prevInString;
            this.prevEscaped = prevEscaped;
            this.prevScalar = prevScalar;
            this.prevIncomplete = prevIncomplete;
            this.errorMask = errors;
            return this.chunkEscCount;
        }

        private int classifyBlocks256(int startOff, int nBlocks) {
            final byte[] d = this.d;
            final long[] structMasks = this.structMasks;

            long prevInString = this.prevInString;
            long prevEscaped = this.prevEscaped;
            long prevScalar = this.prevScalar;
            long prevIncomplete = this.prevIncomplete;
            long errors = this.errorMask;
            this.chunkEscCount = 0;

            int offset = startOff;
            for (int i = 0; i < nBlocks; i++, offset += STEP) {
                ByteVector c0 = ByteVector.fromArray(B256, d, offset);
                ByteVector c1 = ByteVector.fromArray(B256, d, offset + 32);

                long na0 = c0.compare(VectorOperators.LT, (byte) 0).toLong();
                if (na0 == 0L) {
                    errors |= prevIncomplete;
                    prevIncomplete = 0L;
                } else {
                    prevIncomplete = c0.compare(VectorOperators.UGE, UTF8_INCOMPLETE_256).toLong();
                    errors |= validateUtf8256(d, offset);
                }
                long na1 = c1.compare(VectorOperators.LT, (byte) 0).toLong();
                if (na1 == 0L) {
                    errors |= prevIncomplete;
                    prevIncomplete = 0L;
                } else {
                    prevIncomplete = c1.compare(VectorOperators.UGE, UTF8_INCOMPLETE_256).toLong();
                    errors |= validateUtf8256(d, offset + 32);
                }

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

                long lowOrNonAscii = c0.compare(VectorOperators.LT, (byte) 0x20).toLong()
                        | (c1.compare(VectorOperators.LT, (byte) 0x20).toLong() << 32);
                long quote = (c0.compare(VectorOperators.EQ, (byte) '"').toLong()
                        | (c1.compare(VectorOperators.EQ, (byte) '"').toLong() << 32)) & ~escaped;
                long inString = prefixXor(quote) ^ prevInString;
                prevInString = inString >> 63;

                ByteVector low0 = c0.and((byte) 0x0F);
                ByteVector low1 = c1.and((byte) 0x0F);
                long whitespace = c0.compare(VectorOperators.EQ, low0.selectFrom(WS_TABLE_256)).toLong()
                        | (c1.compare(VectorOperators.EQ, low1.selectFrom(WS_TABLE_256)).toLong() << 32);
                long op = c0.or((byte) 0x20).compare(VectorOperators.EQ, low0.selectFrom(OP_TABLE_256)).toLong()
                        | (c1.or((byte) 0x20).compare(VectorOperators.EQ, low1.selectFrom(OP_TABLE_256)).toLong() << 32);

                errors |= ((lowOrNonAscii & ~whitespace) | rawBs) & ~inString;

                long scalar = ~(op | whitespace);
                long nonQuoteScalar = scalar & ~quote;
                long followsScalar = (nonQuoteScalar << 1) | prevScalar;
                prevScalar = nonQuoteScalar >>> 63;
                long potentialScalarStart = scalar & ~followsScalar;
                structMasks[i] = (op | potentialScalarStart | quote) & ~(inString & ~quote);

                long bsInStr = rawBs & inString;
                if (bsInStr != 0L || this.strHasEscape) {
                    recordEscapedBlock(i, quote & ~inString, bsInStr);
                }
            }

            this.chunkPos = offset;
            this.prevInString = prevInString;
            this.prevEscaped = prevEscaped;
            this.prevScalar = prevScalar;
            this.prevIncomplete = prevIncomplete;
            this.errorMask = errors;
            return this.chunkEscCount;
        }

        private int indexChunk256(int w) {
            final int end = this.end;
            int offset = this.chunkPos;
            int chunkEnd = Math.min(end, offset + CHUNK_BYTES);
            int fullEnd = offset + ((chunkEnd - offset) & ~63);

            if (offset == this.baseOffset && offset < fullEnd) {
                w = indexBlock0_256(w);
                if (this.errorMask != 0L) return w;
                offset = this.chunkPos;
            }

            int nBlocks = (fullEnd - offset) >>> 6;
            if (nBlocks > 0) {
                int escCount = this.canonicalOnly
                        ? classifyBlocksCanonical256(offset, nBlocks)
                        : classifyBlocks256(offset, nBlocks);
                if (this.errorMask != 0L) return w;
                w = escCount == 0
                        ? flattenMasksClean(structMasks, 0, nBlocks, offset, idx, w)
                        : flattenMasksWithEscapes(structMasks, escBlocks, escCloseMasks,
                                escCount, nBlocks, offset, idx, w);
                offset = this.chunkPos;
            }

            if (offset == fullEnd && chunkEnd == end) {
                w = indexTail256(w, offset);
            }
            return w;
        }

        private int indexTail256(int w, int offset) {
            final int rem = this.end - offset;
            if (rem > 0) {
                final byte[] d = this.d;
                final byte[] tail = this.tail;
                int avail = offset - baseOffset;
                tail[0] = avail >= 3 ? d[offset - 3] : 0;
                tail[1] = avail >= 2 ? d[offset - 2] : 0;
                tail[2] = avail >= 1 ? d[offset - 1] : 0;
                System.arraycopy(d, offset, tail, 3, rem);
                Arrays.fill(tail, 3 + rem, 3 + STEP, (byte) ' ');
                long validMask = (1L << rem) - 1;
                ByteVector c0 = ByteVector.fromArray(B256, tail, 3);
                ByteVector c1 = ByteVector.fromArray(B256, tail, 3 + 32);

                long na0 = c0.compare(VectorOperators.LT, (byte) 0).toLong();
                if (na0 == 0L) {
                    errorMask |= prevIncomplete;
                    prevIncomplete = 0L;
                } else {
                    prevIncomplete = c0.compare(VectorOperators.UGE, UTF8_INCOMPLETE_256).toLong();
                    errorMask |= validateUtf8256(tail, 3);
                }
                long na1 = c1.compare(VectorOperators.LT, (byte) 0).toLong();
                if (na1 == 0L) {
                    errorMask |= prevIncomplete;
                    prevIncomplete = 0L;
                } else {
                    prevIncomplete = c1.compare(VectorOperators.UGE, UTF8_INCOMPLETE_256).toLong();
                    errorMask |= validateUtf8256(tail, 3 + 32);
                }

                long rawBs = (c0.compare(VectorOperators.EQ, (byte) '\\').toLong()
                        | (c1.compare(VectorOperators.EQ, (byte) '\\').toLong() << 32)) & validMask;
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

                long lowOrNonAscii = (c0.compare(VectorOperators.LT, (byte) 0x20).toLong()
                        | (c1.compare(VectorOperators.LT, (byte) 0x20).toLong() << 32)) & validMask;
                long quote = (c0.compare(VectorOperators.EQ, (byte) '"').toLong()
                        | (c1.compare(VectorOperators.EQ, (byte) '"').toLong() << 32)) & validMask & ~escaped;
                long inString = prefixXor(quote) ^ prevInString;
                prevInString = ((inString >>> (rem - 1)) & 1L) != 0L ? -1L : 0L;

                ByteVector low0 = c0.and((byte) 0x0F);
                ByteVector low1 = c1.and((byte) 0x0F);
                long whitespace = c0.compare(VectorOperators.EQ, low0.selectFrom(WS_TABLE_256)).toLong()
                        | (c1.compare(VectorOperators.EQ, low1.selectFrom(WS_TABLE_256)).toLong() << 32);
                long op = (c0.or((byte) 0x20).compare(VectorOperators.EQ, low0.selectFrom(OP_TABLE_256)).toLong()
                        | (c1.or((byte) 0x20).compare(VectorOperators.EQ, low1.selectFrom(OP_TABLE_256)).toLong() << 32)) & validMask;

                errorMask |= ((lowOrNonAscii & ~whitespace) | rawBs) & ~inString;
                if (this.canonicalOnly) {
                    errorMask |= (lowOrNonAscii & ~(na0 | (na1 << 32))) & inString;
                }

                long scalar = ~(op | whitespace);
                long nonQuoteScalar = scalar & ~quote;
                long followsScalar = (nonQuoteScalar << 1) | prevScalar;
                long potentialScalarStart = scalar & ~followsScalar;
                long structurals = (op | potentialScalarStart | quote) & ~(inString & ~quote) & validMask;

                long bsInStr = rawBs & inString;
                if (bsInStr == 0L && !strHasEscape) {
                    if (structurals != 0L) w = writeBitsClean(idx, w, offset, structurals);
                } else {
                    long res = tagAndWriteEscaped(idx, w, offset, structurals, quote & ~inString, bsInStr, strHasEscape);
                    w = (int) res;
                    strHasEscape = res < 0L;
                }
                this.chunkPos = this.end;
            }
            this.eofReached = true;
            return w;
        }

        private static int flattenMasksClean(long[] structMasks, int from, int to,
                                             int baseOff, int[] idx, int w) {
            int count = to - from;
            if (count <= 0) return w;
            Objects.checkFromToIndex(from, to, structMasks.length);
            Objects.checkFromToIndex(w, w + (count << 6) + 8, idx.length);
            int off = baseOff;
            for (int i = from; i < to; i++, off += STEP) {
                long b = structMasks[i];
                if (b == 0L) continue;
                int cnt = Long.bitCount(b);
                int p = w;
                w += cnt;
                do {
                    idx[p]     = off + Long.numberOfTrailingZeros(b); b &= b - 1;
                    idx[p + 1] = off + Long.numberOfTrailingZeros(b); b &= b - 1;
                    idx[p + 2] = off + Long.numberOfTrailingZeros(b); b &= b - 1;
                    idx[p + 3] = off + Long.numberOfTrailingZeros(b); b &= b - 1;
                    idx[p + 4] = off + Long.numberOfTrailingZeros(b); b &= b - 1;
                    idx[p + 5] = off + Long.numberOfTrailingZeros(b); b &= b - 1;
                    idx[p + 6] = off + Long.numberOfTrailingZeros(b); b &= b - 1;
                    idx[p + 7] = off + Long.numberOfTrailingZeros(b); b &= b - 1;
                    p += 8;
                } while (b != 0L);
            }
            return w;
        }

        /**
         * Clean-span extractor for chunks with escaped strings: delegates all
         * non-escaped spans to the 6-register IPC-6.00 {@link #flattenMasksClean}
         * loop (zero register spills) and patches only the rare escaped blocks.
         */
        private static int flattenMasksWithEscapes(long[] structMasks, int[] escBlocks, long[] escCloseMasks,
                                                   int escCount, int nBlocks, int baseOff, int[] idx, int w) {
            int cur = 0;
            for (int e = 0; e < escCount; e++) {
                int eb = escBlocks[e];
                if (eb > cur) {
                    w = flattenMasksClean(structMasks, cur, eb, baseOff + (cur << 6), idx, w);
                }
                long b = structMasks[eb];
                if (b != 0L) {
                    int startW = w;
                    w = writeBitsClean(idx, w, baseOff + (eb << 6), b);
                    long esc = escCloseMasks[e];
                    while (esc != 0L) {
                        int bit = Long.numberOfTrailingZeros(esc);
                        idx[startW + Long.bitCount(b & ((1L << bit) - 1))] |= Integer.MIN_VALUE;
                        esc &= esc - 1;
                    }
                }
                cur = eb + 1;
            }
            if (cur < nBlocks) {
                w = flattenMasksClean(structMasks, cur, nBlocks, baseOff + (cur << 6), idx, w);
            }
            return w;
        }

        private static int writeBitsClean(int[] idx, int w, int base, long bits) {
            int cnt = Long.bitCount(bits);
            long b = bits;
            int p = w;
            do {
                idx[p]     = base + Long.numberOfTrailingZeros(b); b &= b - 1;
                idx[p + 1] = base + Long.numberOfTrailingZeros(b); b &= b - 1;
                idx[p + 2] = base + Long.numberOfTrailingZeros(b); b &= b - 1;
                idx[p + 3] = base + Long.numberOfTrailingZeros(b); b &= b - 1;
                idx[p + 4] = base + Long.numberOfTrailingZeros(b); b &= b - 1;
                idx[p + 5] = base + Long.numberOfTrailingZeros(b); b &= b - 1;
                idx[p + 6] = base + Long.numberOfTrailingZeros(b); b &= b - 1;
                idx[p + 7] = base + Long.numberOfTrailingZeros(b); b &= b - 1;
                p += 8;
            } while (b != 0L);
            return w + cnt;
        }

        private static long tagAndWriteEscaped(int[] idx, int w, int base, long structurals,
                                               long closeQ, long bsInStr, boolean strHasEscape) {
            long escCloseQ = 0L;
            long remClose = closeQ;
            long remBs = bsInStr;
            while (remClose != 0L) {
                int cBit = Long.numberOfTrailingZeros(remClose);
                long before = (1L << cBit) - 1;
                if (strHasEscape || (remBs & before) != 0L) {
                    escCloseQ |= (1L << cBit);
                }
                remBs &= ~before;
                strHasEscape = false;
                remClose &= remClose - 1;
            }
            if (remBs != 0L) strHasEscape = true;
            if (structurals != 0L) {
                if (escCloseQ == 0L) {
                    w = writeBitsClean(idx, w, base, structurals);
                } else {
                    long bits = structurals;
                    while (bits != 0L) {
                        int bit = Long.numberOfTrailingZeros(bits);
                        int flag = (int) ((escCloseQ >>> bit) << 31);
                        idx[w++] = (base + bit) | flag;
                        bits &= bits - 1;
                    }
                }
            }
            return strHasEscape ? (w | Long.MIN_VALUE) : w;
        }

        // ====================================================================
        //  Stage 2: flat iterative (zero-recursion) validator over L1-hot idx[]
        // ====================================================================

        private boolean validateEscapedString(byte[] d, int openPos, int closeWord, int maxLen) {
            int close = closeWord & 0x7FFF_FFFF;
            boolean ok = this.canonicalOnly
                    ? validateCanonicalEscapes(d, openPos + 1, close)
                    : validateEscapes(d, openPos + 1, close);
            if (!ok) return false;
            if ((close - openPos - 1) > maxLen) {
                return JqValues.decodedUtf8Length(d, openPos + 1, close) <= maxLen;
            }
            return true;
        }

        /**
         * Slim, loop-free (~245 B &lt; C2 FreqInlineSize=325) SWAR number validator
         * dedicated to {@link #validateObjectFastRun}: handles optional '-',
         * 1-word integers (plus 9..24-digit integer helper for IDs/timestamps),
         * optional '.frac' up to 7 digits, and optional 1..3-digit exponent.
         */
        private static boolean validateNumberObj(byte[] d, int start, byte b, int safeEnd) {
            if (start + 10 > safeEnd) return false;
            int p = start;
            if (b == '-') {
                p++;
                b = d[p];
            }
            byte next;
            if (b == '0') {
                p++;
                next = d[p];
            } else if (b >= '1' && b <= '9') {
                p++;
                long w = VectorStrictValidateKernel.loadLong(d, p);
                long nd = nonDigitMask(w);
                if (nd == 0L) return validateLongIntInline(d, p + 8, safeEnd);
                int shift = Long.numberOfTrailingZeros(nd) & ~7;
                p += shift >>> 3;
                next = (byte) (w >>> shift);
            } else {
                return false;
            }
            if (isTokenTerminator(next)) return true;
            if (next == '.') {
                p++;
                if (p + 8 > safeEnd) return false;
                long w = VectorStrictValidateKernel.loadLong(d, p);
                long nd = nonDigitMask(w);
                if (nd == 0L) return false;
                int shift = Long.numberOfTrailingZeros(nd) & ~7;
                if (shift == 0) return false;
                p += shift >>> 3;
                next = (byte) (w >>> shift);
                if (isTokenTerminator(next)) return true;
            }
            if (next == 'e' || next == 'E') {
                return validateExpInline(d, p + 1, safeEnd);
            }
            return false;
        }

        /** Handles 9..24-digit integers (e.g. 18-digit tweet IDs, 10-digit epochs). */
        private static boolean validateLongIntInline(byte[] d, int p, int safeEnd) {
            if (p + 8 > safeEnd) return false;
            long w = VectorStrictValidateKernel.loadLong(d, p);
            long nd = nonDigitMask(w);
            if (nd == 0L) {
                p += 8;
                if (p + 8 > safeEnd) return false;
                w = VectorStrictValidateKernel.loadLong(d, p);
                nd = nonDigitMask(w);
                if (nd == 0L) return false;
            }
            int shift = Long.numberOfTrailingZeros(nd) & ~7;
            return isTokenTerminator((byte) (w >>> shift));
        }

        private static boolean validateExpInline(byte[] d, int p, int safeEnd) {
            if (p + 5 > safeEnd) return false;
            byte eb = d[p];
            if (eb == '+' || eb == '-') eb = d[++p];
            if (eb < '0' || eb > '9') return false;
            byte n1 = d[++p];
            if (isTokenTerminator(n1)) return true;
            if (n1 < '0' || n1 > '9') return false;
            byte n2 = d[++p];
            if (isTokenTerminator(n2)) return true;
            if (n2 < '0' || n2 > '9') return false;
            return isTokenTerminator(d[p + 1]);
        }

        /**
         * Ultra-compact (~180 B, zero sub-calls) 1-word SWAR number validator
         * dedicated to {@link #validateArrayFastRun}: isolated profile prevents
         * object-number long-int/exponent paths from polluting flat-array C2 codegen.
         */
        private static boolean validateNumber1Word(byte[] d, int start, byte b, int safeEnd) {
            if (start + 10 > safeEnd) return false;
            int p = start;
            if (b == '-') {
                p++;
                b = d[p];
            }
            byte next;
            if (b == '0') {
                p++;
                next = d[p];
            } else if (b >= '1' && b <= '9') {
                p++;
                long w = VectorStrictValidateKernel.loadLong(d, p);
                long nd = nonDigitMask(w);
                if (nd == 0L) return false;
                int shift = Long.numberOfTrailingZeros(nd) & ~7;
                p += shift >>> 3;
                next = (byte) (w >>> shift);
            } else {
                return false;
            }
            if (isTokenTerminator(next)) return true;
            if (next == '.') {
                int fracStart = p + 1;
                if (fracStart + 8 > safeEnd) return false;
                long w = VectorStrictValidateKernel.loadLong(d, fracStart);
                long nd = nonDigitMask(w);
                if (nd == 0L) return false;
                int shift = Long.numberOfTrailingZeros(nd) & ~7;
                if (shift == 0) return false;
                return isTokenTerminator((byte) (w >>> shift));
            }
            return false;
        }

        /** Canonical-only object number fast path: rejects exponents, trailing '.0', > 21 int digits, and > 7 int digits with 1-word frac. */
        private static boolean validateNumberObjCanon(byte[] d, int start, byte b, int safeEnd) {
            if (start + 10 > safeEnd) return false;
            int p = start;
            if (b == '-') {
                p++;
                b = d[p];
            }
            int intStart = p;
            byte next;
            if (b == '0') {
                p++;
                next = d[p];
            } else if (b >= '1' && b <= '9') {
                p++;
                long w = VectorStrictValidateKernel.loadLong(d, p);
                long nd = nonDigitMask(w);
                if (nd == 0L) return validateLongIntCanon(d, p + 8, safeEnd);
                int shift = Long.numberOfTrailingZeros(nd) & ~7;
                p += shift >>> 3;
                next = (byte) (w >>> shift);
            } else {
                return false;
            }
            if (isTokenTerminator(next)) return true;
            if (next == '.') {
                if (p - intStart > 7) return false;
                p++;
                if (p + 8 > safeEnd) return false;
                long w = VectorStrictValidateKernel.loadLong(d, p);
                long nd = nonDigitMask(w);
                if (nd == 0L) return false;
                int shift = Long.numberOfTrailingZeros(nd) & ~7;
                if (shift == 0) return false;
                if ((byte) (w >>> (shift - 8)) == '0') return false;
                return isTokenTerminator((byte) (w >>> shift));
            }
            return false;
        }

        /** Handles 9..21-digit canonical integers (e.g. 18-digit tweet IDs, 10-digit epochs). */
        private static boolean validateLongIntCanon(byte[] d, int p, int safeEnd) {
            if (p + 8 > safeEnd) return false;
            long w = VectorStrictValidateKernel.loadLong(d, p);
            long nd = nonDigitMask(w);
            if (nd != 0L) {
                int shift = Long.numberOfTrailingZeros(nd) & ~7;
                return isTokenTerminator((byte) (w >>> shift));
            }
            p += 8;
            if (p + 8 > safeEnd) return false;
            w = VectorStrictValidateKernel.loadLong(d, p);
            nd = nonDigitMask(w);
            if (nd == 0L) return false;
            int shift = Long.numberOfTrailingZeros(nd) & ~7;
            return shift <= 32 && isTokenTerminator((byte) (w >>> shift));
        }

        /** Canonical-only 1-word array number fast path. */
        private static boolean validateNumber1WordCanon(byte[] d, int start, byte b, int safeEnd) {
            if (start + 10 > safeEnd) return false;
            int p = start;
            if (b == '-') {
                p++;
                b = d[p];
            }
            int intStart = p;
            byte next;
            if (b == '0') {
                p++;
                next = d[p];
            } else if (b >= '1' && b <= '9') {
                p++;
                long w = VectorStrictValidateKernel.loadLong(d, p);
                long nd = nonDigitMask(w);
                if (nd == 0L) return false;
                int shift = Long.numberOfTrailingZeros(nd) & ~7;
                p += shift >>> 3;
                next = (byte) (w >>> shift);
            } else {
                return false;
            }
            if (isTokenTerminator(next)) return true;
            if (next == '.') {
                if (p - intStart > 7) return false;
                int fracStart = p + 1;
                if (fracStart + 8 > safeEnd) return false;
                long w = VectorStrictValidateKernel.loadLong(d, fracStart);
                long nd = nonDigitMask(w);
                if (nd == 0L) return false;
                int shift = Long.numberOfTrailingZeros(nd) & ~7;
                if (shift == 0) return false;
                if ((byte) (w >>> (shift - 8)) == '0') return false;
                return isTokenTerminator((byte) (w >>> shift));
            }
            return false;
        }

        /** Canonical-only mirror of {@link #validateObjectFastRun} keeping regular validate untouched. */
        private static int validateObjectFastRunCanon(byte[] d, int[] idx, int safeEnd, int idxSafe, State s) {
            int si = s.si;
            if (si < 0 || idxSafe < 0) return FAST_REFILL;
            Objects.checkFromToIndex(0, idxSafe + 6, idx.length);
            long mask = s.containerMask;
            final int maxKeyLen = s.effMaxKeyLen;
            final int maxStrLen = s.effMaxStrLen;

            int status = FAST_REFILL;
            while (si <= idxSafe) {
                int keyPos = idx[si];
                if (d[keyPos] != '"') return FAST_ERROR;
                int kCloseWord = idx[si + 1];
                if (kCloseWord < 0) {
                    status = FAST_SLOW_KEY;
                    break;
                }
                if (kCloseWord - keyPos - 1 > maxKeyLen) return FAST_ERROR;
                if (d[idx[si + 2]] != ':') return FAST_ERROR;

                int valPos = idx[si + 3];
                byte vb = d[valPos];
                int sepPos;

                if (vb == '"') {
                    int vCloseWord = idx[si + 4];
                    if (vCloseWord < 0) {
                        si += 3;
                        status = FAST_SLOW_VAL;
                        break;
                    }
                    if (vCloseWord - valPos - 1 > maxStrLen) return FAST_ERROR;
                    sepPos = idx[si + 5];
                    si += 6;
                } else if (vb == '{') {
                    if (mask < 0L) {
                        si += 3;
                        status = FAST_DEEP;
                        break;
                    }
                    if (d[idx[si + 4]] != '}') {
                        mask = (mask << 1) | 1L;
                        si += 4;
                        continue;
                    }
                    sepPos = idx[si + 5];
                    si += 6;
                } else if (vb == '[') {
                    if (mask < 0L) {
                        si += 3;
                        status = FAST_DEEP;
                        break;
                    }
                    if (d[idx[si + 4]] != ']') {
                        mask <<= 1;
                        si += 4;
                        status = FAST_SWITCH;
                        break;
                    }
                    sepPos = idx[si + 5];
                    si += 6;
                } else if ((vb >= '0' && vb <= '9') || vb == '-') {
                    if (!validateNumberObjCanon(d, valPos, vb, safeEnd)) {
                        si += 3;
                        status = FAST_SLOW_VAL;
                        break;
                    }
                    sepPos = idx[si + 4];
                    si += 5;
                } else if (vb == 't') {
                    if (valPos + 4 > safeEnd
                            || VectorStrictValidateKernel.loadInt(d, valPos) != VectorStrictValidateKernel.TRUE_INT
                            || (valPos + 4 < safeEnd && !isTokenTerminator(d[valPos + 4]))) {
                        return FAST_ERROR;
                    }
                    sepPos = idx[si + 4];
                    si += 5;
                } else if (vb == 'f') {
                    if (valPos + 5 > safeEnd
                            || VectorStrictValidateKernel.loadInt(d, valPos + 1) != VectorStrictValidateKernel.ALSE_INT
                            || (valPos + 5 < safeEnd && !isTokenTerminator(d[valPos + 5]))) {
                        return FAST_ERROR;
                    }
                    sepPos = idx[si + 4];
                    si += 5;
                } else if (vb == 'n') {
                    if (valPos + 4 > safeEnd
                            || VectorStrictValidateKernel.loadInt(d, valPos) != VectorStrictValidateKernel.NULL_INT
                            || (valPos + 4 < safeEnd && !isTokenTerminator(d[valPos + 4]))) {
                        return FAST_ERROR;
                    }
                    sepPos = idx[si + 4];
                    si += 5;
                } else {
                    return FAST_ERROR;
                }

                byte sep = d[sepPos];
                if (sep == ',') continue;
                if (sep != '}') return FAST_ERROR;
                mask >>>= 1;
                if (mask == 1L) {
                    status = FAST_DONE;
                    break;
                }
                if (si > idxSafe) {
                    status = FAST_EXPECT_SEP;
                    break;
                }
                byte pSep = d[idx[si++]];
                if (pSep == ',') {
                    if ((mask & 1L) != 0L) continue;
                    if (si <= idxSafe && d[idx[si]] == '{' && d[idx[si + 1]] != '}') {
                        mask = (mask << 1) | 1L;
                        si++;
                        continue;
                    }
                    status = FAST_SWITCH;
                    break;
                }
                if (pSep != (((mask & 1L) != 0L) ? '}' : ']')) return FAST_ERROR;
                mask >>>= 1;
                status = (mask == 1L) ? FAST_DONE : FAST_EXPECT_SEP;
                break;
            }

            s.si = si;
            s.containerMask = mask;
            return status;
        }

        /** Canonical-only mirror of {@link #validateArrayFastRun} keeping regular validate untouched. */
        private static int validateArrayFastRunCanon(byte[] d, int[] idx, int si, int idxSafe,
                                                     int safeEnd, int maxStrLen) {
            if (si < 0 || idxSafe < 0) return si;
            Objects.checkFromToIndex(0, idxSafe + 3, idx.length);

            while (si <= idxSafe) {
                int valPos = idx[si];
                byte vb = d[valPos];
                int sepPos;
                int advance;

                if (vb == '"') {
                    int vCloseWord = idx[si + 1];
                    if (vCloseWord < 0) return si;
                    if (vCloseWord - valPos - 1 > maxStrLen) return FAST_ERROR;
                    sepPos = idx[si + 2];
                    advance = 3;
                } else if ((vb >= '0' && vb <= '9') || vb == '-') {
                    if (!validateNumber1WordCanon(d, valPos, vb, safeEnd)) return si;
                    sepPos = idx[si + 1];
                    advance = 2;
                } else if (vb == 't') {
                    if (valPos + 4 > safeEnd
                            || VectorStrictValidateKernel.loadInt(d, valPos) != VectorStrictValidateKernel.TRUE_INT
                            || (valPos + 4 < safeEnd && !isTokenTerminator(d[valPos + 4]))) {
                        return FAST_ERROR;
                    }
                    sepPos = idx[si + 1];
                    advance = 2;
                } else if (vb == 'f') {
                    if (valPos + 5 > safeEnd
                            || VectorStrictValidateKernel.loadInt(d, valPos + 1) != VectorStrictValidateKernel.ALSE_INT
                            || (valPos + 5 < safeEnd && !isTokenTerminator(d[valPos + 5]))) {
                        return FAST_ERROR;
                    }
                    sepPos = idx[si + 1];
                    advance = 2;
                } else if (vb == 'n') {
                    if (valPos + 4 > safeEnd
                            || VectorStrictValidateKernel.loadInt(d, valPos) != VectorStrictValidateKernel.NULL_INT
                            || (valPos + 4 < safeEnd && !isTokenTerminator(d[valPos + 4]))) {
                        return FAST_ERROR;
                    }
                    sepPos = idx[si + 1];
                    advance = 2;
                } else if (vb == '{') {
                    if (d[idx[si + 1]] != '}') return si;
                    sepPos = idx[si + 2];
                    advance = 3;
                } else if (vb == '[') {
                    if (d[idx[si + 1]] != ']') return si;
                    sepPos = idx[si + 2];
                    advance = 3;
                } else {
                    return FAST_ERROR;
                }

                si += advance;
                byte sep = d[sepPos];
                if (sep == ',') continue;
                if (sep != ']') return FAST_ERROR;
                return -(si + 2);
            }
            return si;
        }

        /**
         * Register-minimal 5-argument call-free object validator: preconditions
         * {@code effectiveMaxDepth >= 63} and {@code fastStrictNumber == true}.
         * Single-level flat loop (no nested close loop) with sentinel-bit
         * {@code long mask} ({@code mask == 1L} = done, {@code mask < 0L} = depth 63).
         */
        private static int validateObjectFastRun(byte[] d, int[] idx, int safeEnd, int idxSafe, State s) {
            int si = s.si;
            if (si < 0 || idxSafe < 0) return FAST_REFILL;
            Objects.checkFromToIndex(0, idxSafe + 6, idx.length);
            long mask = s.containerMask;
            final int maxKeyLen = s.effMaxKeyLen;
            final int maxStrLen = s.effMaxStrLen;

            int status = FAST_REFILL;
            while (si <= idxSafe) {
                int keyPos = idx[si];
                if (d[keyPos] != '"') return FAST_ERROR;
                int kCloseWord = idx[si + 1];
                if (kCloseWord < 0) {
                    status = FAST_SLOW_KEY;
                    break;
                }
                if (kCloseWord - keyPos - 1 > maxKeyLen) return FAST_ERROR;
                if (d[idx[si + 2]] != ':') return FAST_ERROR;

                int valPos = idx[si + 3];
                byte vb = d[valPos];
                int sepPos;

                if (vb == '"') {
                    int vCloseWord = idx[si + 4];
                    if (vCloseWord < 0) {
                        si += 3;
                        status = FAST_SLOW_VAL;
                        break;
                    }
                    if (vCloseWord - valPos - 1 > maxStrLen) return FAST_ERROR;
                    sepPos = idx[si + 5];
                    si += 6;
                } else if (vb == '{') {
                    if (mask < 0L) {
                        si += 3;
                        status = FAST_DEEP;
                        break;
                    }
                    if (d[idx[si + 4]] != '}') {
                        mask = (mask << 1) | 1L;
                        si += 4;
                        continue;
                    }
                    sepPos = idx[si + 5];
                    si += 6;
                } else if (vb == '[') {
                    if (mask < 0L) {
                        si += 3;
                        status = FAST_DEEP;
                        break;
                    }
                    if (d[idx[si + 4]] != ']') {
                        mask <<= 1;
                        si += 4;
                        status = FAST_SWITCH;
                        break;
                    }
                    sepPos = idx[si + 5];
                    si += 6;
                } else if ((vb >= '0' && vb <= '9') || vb == '-') {
                    if (!validateNumberObj(d, valPos, vb, safeEnd)) {
                        si += 3;
                        status = FAST_SLOW_VAL;
                        break;
                    }
                    sepPos = idx[si + 4];
                    si += 5;
                } else if (vb == 't') {
                    if (valPos + 4 > safeEnd
                            || VectorStrictValidateKernel.loadInt(d, valPos) != VectorStrictValidateKernel.TRUE_INT
                            || (valPos + 4 < safeEnd && !isTokenTerminator(d[valPos + 4]))) {
                        return FAST_ERROR;
                    }
                    sepPos = idx[si + 4];
                    si += 5;
                } else if (vb == 'f') {
                    if (valPos + 5 > safeEnd
                            || VectorStrictValidateKernel.loadInt(d, valPos + 1) != VectorStrictValidateKernel.ALSE_INT
                            || (valPos + 5 < safeEnd && !isTokenTerminator(d[valPos + 5]))) {
                        return FAST_ERROR;
                    }
                    sepPos = idx[si + 4];
                    si += 5;
                } else if (vb == 'n') {
                    if (valPos + 4 > safeEnd
                            || VectorStrictValidateKernel.loadInt(d, valPos) != VectorStrictValidateKernel.NULL_INT
                            || (valPos + 4 < safeEnd && !isTokenTerminator(d[valPos + 4]))) {
                        return FAST_ERROR;
                    }
                    sepPos = idx[si + 4];
                    si += 5;
                } else {
                    return FAST_ERROR;
                }

                byte sep = d[sepPos];
                if (sep == ',') continue;
                if (sep != '}') return FAST_ERROR;
                // Pop 1 level inline (straight-line, no nested loop).
                mask >>>= 1;
                if (mask == 1L) {
                    status = FAST_DONE;
                    break;
                }
                if (si > idxSafe) {
                    status = FAST_EXPECT_SEP;
                    break;
                }
                byte pSep = d[idx[si++]];
                if (pSep == ',') {
                    if ((mask & 1L) != 0L) continue; // resume parent object
                    // Fast hop for arrays of objects ([{...},{...}]): stay in object loop!
                    if (si <= idxSafe && d[idx[si]] == '{' && d[idx[si + 1]] != '}') {
                        mask = (mask << 1) | 1L;
                        si++;
                        continue;
                    }
                    status = FAST_SWITCH;
                    break;
                }
                if (pSep != (((mask & 1L) != 0L) ? '}' : ']')) return FAST_ERROR;
                mask >>>= 1;
                status = (mask == 1L) ? FAST_DONE : FAST_EXPECT_SEP;
                break;
            }

            s.si = si;
            s.containerMask = mask;
            return status;
        }

        /**
         * Ultra-lean flat array validator (zero {@code State}, zero {@code mask}):
         * keeps only {@code d, idx, si, idxSafe, safeEnd, maxStrLen} live so C2
         * allocates all values in GPRs with zero XMM or stack spills.
         *
         * @return {@code -1} syntax error; {@code >= 0} paused at token {@code si}
         *         (refill if {@code > idxSafe}, else slow value or nested container);
         *         {@code <= -2} array closed cleanly at next token {@code -res - 2}
         */
        private static int validateArrayFastRun(byte[] d, int[] idx, int si, int idxSafe,
                                                int safeEnd, int maxStrLen) {
            if (si < 0 || idxSafe < 0) return si;
            Objects.checkFromToIndex(0, idxSafe + 3, idx.length);

            while (si <= idxSafe) {
                int valPos = idx[si];
                byte vb = d[valPos];
                int sepPos;
                int advance;

                if (vb == '"') {
                    int vCloseWord = idx[si + 1];
                    if (vCloseWord < 0) return si;
                    if (vCloseWord - valPos - 1 > maxStrLen) return FAST_ERROR;
                    sepPos = idx[si + 2];
                    advance = 3;
                } else if ((vb >= '0' && vb <= '9') || vb == '-') {
                    if (!validateNumber1Word(d, valPos, vb, safeEnd)) return si;
                    sepPos = idx[si + 1];
                    advance = 2;
                } else if (vb == 't') {
                    if (valPos + 4 > safeEnd
                            || VectorStrictValidateKernel.loadInt(d, valPos) != VectorStrictValidateKernel.TRUE_INT
                            || (valPos + 4 < safeEnd && !isTokenTerminator(d[valPos + 4]))) {
                        return FAST_ERROR;
                    }
                    sepPos = idx[si + 1];
                    advance = 2;
                } else if (vb == 'f') {
                    if (valPos + 5 > safeEnd
                            || VectorStrictValidateKernel.loadInt(d, valPos + 1) != VectorStrictValidateKernel.ALSE_INT
                            || (valPos + 5 < safeEnd && !isTokenTerminator(d[valPos + 5]))) {
                        return FAST_ERROR;
                    }
                    sepPos = idx[si + 1];
                    advance = 2;
                } else if (vb == 'n') {
                    if (valPos + 4 > safeEnd
                            || VectorStrictValidateKernel.loadInt(d, valPos) != VectorStrictValidateKernel.NULL_INT
                            || (valPos + 4 < safeEnd && !isTokenTerminator(d[valPos + 4]))) {
                        return FAST_ERROR;
                    }
                    sepPos = idx[si + 1];
                    advance = 2;
                } else if (vb == '{') {
                    if (d[idx[si + 1]] != '}') return si;
                    sepPos = idx[si + 2];
                    advance = 3;
                } else if (vb == '[') {
                    if (d[idx[si + 1]] != ']') return si;
                    sepPos = idx[si + 2];
                    advance = 3;
                } else {
                    return FAST_ERROR;
                }

                si += advance;
                byte sep = d[sepPos];
                if (sep == ',') continue;
                if (sep != ']') return FAST_ERROR;
                return -(si + 2);
            }
            return si;
        }

        boolean validate() {
            final byte[] d = this.d;
            final int[] idx = this.idx;
            final int safeEnd = Math.min(this.end, d.length);

            int idxLimit = refillKeep(0, 0, 2);
            if (idxLimit <= 0) return false;
            int rootPos = idx[0];
            if (rootPos != this.baseOffset) return false;
            byte rb = d[rootPos];
            int si = 1;

            if (rb == '{') {
                if (1 > effectiveMaxDepth) return false;
                if (1 < idxLimit && d[idx[1]] == '}') {
                    return verifyEof(2, idxLimit);
                }
                this.containerMask = 3L; // sentinel(bit 1) | object(bit 0)
            } else if (rb == '[') {
                if (1 > effectiveMaxDepth) return false;
                if (1 < idxLimit && d[idx[1]] == ']') {
                    return verifyEof(2, idxLimit);
                }
                this.containerMask = 2L; // sentinel(bit 1) | array(bit 0)
            } else {
                return validateRootPrimitive(rootPos, rb, si, idxLimit);
            }

            // Custom tight maxDepth (< 63) or tight numeric limits run through validateDeep directly
            // so the fast loops need zero registers for depth/numeric limit bounds.
            if (this.effectiveMaxDepth < MASK_MAX_DEPTH || !this.fastStrictNumber) {
                return validateDeep(si, idxLimit, false);
            }

            while (true) {
                boolean inObj = (this.containerMask & 1L) != 0L;
                int minNeed = inObj ? 6 : 3;
                if (si < 0 || si + minNeed > idxLimit) {
                    int n = refillKeep(si, idxLimit, minNeed);
                    if (n < 0) return false;
                    si = 0;
                    idxLimit = Math.min(n, idx.length);
                    if (idxLimit < minNeed) {
                        return validateTail(si, idxLimit, false);
                    }
                }

                int status;
                if (inObj) {
                    this.si = si;
                    status = this.canonicalOnly
                            ? validateObjectFastRunCanon(d, idx, safeEnd, idxLimit - 6, this)
                            : validateObjectFastRun(d, idx, safeEnd, idxLimit - 6, this);
                    si = this.si;
                } else {
                    int idxSafe = idxLimit - 3;
                    int res = this.canonicalOnly
                            ? validateArrayFastRunCanon(d, idx, si, idxSafe, safeEnd, this.effMaxStrLen)
                            : validateArrayFastRun(d, idx, si, idxSafe, safeEnd, this.effMaxStrLen);
                    if (res == FAST_ERROR) return false;
                    if (res <= -2) {
                        si = -res - 2;
                        this.containerMask >>>= 1;
                        if (this.containerMask == 1L) return verifyEof(si, idxLimit);
                        status = FAST_EXPECT_SEP;
                    } else {
                        si = res;
                        status = (si > idxSafe) ? FAST_REFILL : FAST_SLOW_VAL;
                    }
                }

                if (status == FAST_DONE) {
                    return verifyEof(si, idxLimit);
                }
                if (status == FAST_SWITCH || status == FAST_REFILL) continue;
                if (status == FAST_ERROR) return false;
                if (status == FAST_DEEP) {
                    return validateDeep(si, idxLimit, true);
                }
                if (status == FAST_EXPECT_SEP) {
                    while (true) {
                        if (si >= idxLimit) {
                            int n = refillKeep(si, idxLimit, 1);
                            if (n <= 0) return false;
                            idxLimit = Math.min(n, idx.length);
                            si = 0;
                        }
                        byte pSep = d[idx[si++]];
                        if (pSep == ',') break;
                        if (pSep != (((this.containerMask & 1L) != 0L) ? '}' : ']')) return false;
                        this.containerMask >>>= 1;
                        if (this.containerMask == 1L) return verifyEof(si, idxLimit);
                    }
                    continue;
                }

                if (status == FAST_SLOW_KEY) {
                    if (!validateEscapedString(d, idx[si], idx[si + 1], this.effMaxKeyLen)) return false;
                    if (d[idx[si + 2]] != ':') return false;
                    si += 3;
                }

                int valPos = idx[si];
                byte vb = d[valPos];
                if (vb == '"') {
                    int vCloseWord = idx[si + 1];
                    if (vCloseWord >= 0) {
                        if (vCloseWord - valPos - 1 > this.effMaxStrLen) return false;
                    } else if (!validateEscapedString(d, valPos, vCloseWord, this.effMaxStrLen)) {
                        return false;
                    }
                    si += 2;
                } else if (vb == '{' || vb == '[') {
                    if (this.containerMask < 0L) {
                        return validateDeep(si, idxLimit, true);
                    }
                    boolean isObj = vb == '{';
                    if (d[idx[si + 1]] == (isObj ? '}' : ']')) {
                        si += 2;
                    } else {
                        this.containerMask = (this.containerMask << 1) | (isObj ? 1L : 0L);
                        si += 1;
                        continue;
                    }
                } else {
                    if (!validateNonStringScalarSlow(valPos, vb)) return false;
                    si += 1;
                }

                while (true) {
                    if (si >= idxLimit) {
                        int n = refillKeep(si, idxLimit, 1);
                        if (n <= 0) return false;
                        idxLimit = Math.min(n, idx.length);
                        si = 0;
                    }
                    byte sep = d[idx[si++]];
                    if (sep == ',') break;
                    if (sep != (((this.containerMask & 1L) != 0L) ? '}' : ']')) return false;
                    this.containerMask >>>= 1;
                    if (this.containerMask == 1L) return verifyEof(si, idxLimit);
                }
            }
        }

        /** Finish the final < 6 tokens at EOF iteratively using sentinel {@code containerMask}. */
        private boolean validateTail(int si, int idxCount, boolean expectSep) {
            if (idxCount <= 0) return false;
            final byte[] d = this.d;
            final int[] idx = this.idx;
            long mask = this.containerMask;

            while (true) {
                if (expectSep) {
                    if (si >= idxCount) return false;
                    byte sep = d[idx[si++]];
                    if (sep == ',') {
                        expectSep = false;
                        continue;
                    }
                    if (sep != (((mask & 1L) != 0L) ? '}' : ']')) return false;
                    mask >>>= 1;
                    if (mask == 1L) return verifyEof(si, idxCount);
                    continue;
                }

                if ((mask & 1L) != 0L) {
                    if (si >= idxCount) return false;
                    int keyPos = idx[si++];
                    if (d[keyPos] != '"') return false;
                    if (si >= idxCount) return false;
                    int kCloseWord = idx[si++];
                    if (kCloseWord >= 0) {
                        if (kCloseWord - keyPos - 1 > this.effMaxKeyLen) return false;
                    } else if (!validateEscapedString(d, keyPos, kCloseWord, this.effMaxKeyLen)) {
                        return false;
                    }
                    if (si >= idxCount || d[idx[si++]] != ':') return false;
                }

                if (si >= idxCount) return false;
                int valPos = idx[si++];
                byte vb = d[valPos];
                if (vb == '"') {
                    if (si >= idxCount) return false;
                    int vCloseWord = idx[si++];
                    if (vCloseWord >= 0) {
                        if (vCloseWord - valPos - 1 > this.effMaxStrLen) return false;
                    } else if (!validateEscapedString(d, valPos, vCloseWord, this.effMaxStrLen)) {
                        return false;
                    }
                    expectSep = true;
                } else if (vb == '{' || vb == '[') {
                    if (mask < 0L) {
                        this.containerMask = mask;
                        return validateDeep(si - 1, idxCount, true);
                    }
                    boolean isObj = vb == '{';
                    if (si < idxCount && d[idx[si]] == (isObj ? '}' : ']')) {
                        si++;
                        expectSep = true;
                    } else {
                        mask = (mask << 1) | (isObj ? 1L : 0L);
                    }
                } else {
                    if (!validateNonStringScalarSlow(valPos, vb)) return false;
                    expectSep = true;
                }
            }
        }

        /**
         * Explicit-stack iterative validator for nesting depths 64..{@value #MAX_RECURSION}
         * or custom tight depth/numeric limits.
         */
        private boolean validateDeep(int si, int idxLimit, boolean consumeOpen) {
            final byte[] d = this.d;
            final int[] idx = this.idx;
            final byte[] stack = this.deepStack;
            long m = this.containerMask;
            int depth = 63 - Long.numberOfLeadingZeros(m);
            for (int k = depth; k >= 1; k--) {
                stack[k] = (byte) (m & 1L);
                m >>>= 1;
            }
            boolean expectSep = false;
            if (consumeOpen) {
                if (si >= idxLimit) return false;
                byte open = d[idx[si++]];
                if (depth >= this.effectiveMaxDepth) return false;
                boolean isObj = open == '{';
                if (si < idxLimit && d[idx[si]] == (isObj ? '}' : ']')) {
                    si++;
                    expectSep = true;
                } else {
                    stack[++depth] = (byte) (isObj ? 1 : 0);
                }
            }

            while (true) {
                if (si + 4 > idxLimit && !eofReached) {
                    int n = refillKeep(si, idxLimit, 4);
                    if (n < 0) return false;
                    si = 0;
                    idxLimit = Math.min(n, idx.length);
                }
                if (expectSep) {
                    if (si >= idxLimit) return false;
                    byte sep = d[idx[si++]];
                    if (sep == ',') {
                        expectSep = false;
                        continue;
                    }
                    if (sep != (stack[depth] != 0 ? '}' : ']')) return false;
                    depth--;
                    if (depth == 0) return verifyEof(si, idxLimit);
                    continue;
                }

                if (stack[depth] != 0) {
                    if (si + 3 > idxLimit) return false;
                    int keyPos = idx[si++];
                    if (d[keyPos] != '"') return false;
                    int kCloseWord = idx[si++];
                    if (kCloseWord >= 0) {
                        if (kCloseWord - keyPos - 1 > this.effMaxKeyLen) return false;
                    } else if (!validateEscapedString(d, keyPos, kCloseWord, this.effMaxKeyLen)) {
                        return false;
                    }
                    if (d[idx[si++]] != ':') return false;
                    if (si + 2 > idxLimit && !eofReached) {
                        int n = refillKeep(si, idxLimit, 2);
                        if (n < 0) return false;
                        si = 0;
                        idxLimit = Math.min(n, idx.length);
                    }
                }

                if (si >= idxLimit) return false;
                int valPos = idx[si++];
                byte vb = d[valPos];
                if (vb == '"') {
                    if (si >= idxLimit) return false;
                    int vCloseWord = idx[si++];
                    if (vCloseWord >= 0) {
                        if (vCloseWord - valPos - 1 > this.effMaxStrLen) return false;
                    } else if (!validateEscapedString(d, valPos, vCloseWord, this.effMaxStrLen)) {
                        return false;
                    }
                    expectSep = true;
                } else if (vb == '{' || vb == '[') {
                    if (depth >= this.effectiveMaxDepth) return false;
                    boolean isObj = vb == '{';
                    if (si < idxLimit && d[idx[si]] == (isObj ? '}' : ']')) {
                        si++;
                        expectSep = true;
                    } else {
                        stack[++depth] = (byte) (isObj ? 1 : 0);
                    }
                } else {
                    if (!validateNonStringScalarSlow(valPos, vb)) return false;
                    expectSep = true;
                }
            }
        }

        private boolean validateRootPrimitive(int rootPos, byte rb, int si, int idxCount) {
            final byte[] d = this.d;
            if (rb == '"') {
                if (si >= idxCount) {
                    idxCount = refillKeep(si, idxCount, 1);
                    if (idxCount <= 0) return false;
                    si = 0;
                }
                int closeWord = idx[si++];
                if (closeWord >= 0) {
                    if (closeWord - rootPos - 1 > this.effMaxStrLen) return false;
                } else if (!validateEscapedString(d, rootPos, closeWord, this.effMaxStrLen)) {
                    return false;
                }
            } else {
                if (!validateNonStringScalarSlow(rootPos, rb)) return false;
            }
            return verifyEof(si, idxCount);
        }

        private boolean validateNonStringScalarSlow(int pos, byte vb) {
            final byte[] d = this.d;
            final int end = this.end;
            if ((vb >= '0' && vb <= '9') || vb == '-') {
                int numEnd = validateStrictNumberSlow(pos);
                return numEnd >= 0 && (numEnd == end || isTokenTerminator(d[numEnd]));
            }
            if (vb == 't') {
                return pos + 4 <= end
                        && VectorStrictValidateKernel.loadInt(d, pos) == VectorStrictValidateKernel.TRUE_INT
                        && (pos + 4 == end || isTokenTerminator(d[pos + 4]));
            }
            if (vb == 'f') {
                return pos + 5 <= end
                        && VectorStrictValidateKernel.loadInt(d, pos + 1) == VectorStrictValidateKernel.ALSE_INT
                        && (pos + 5 == end || isTokenTerminator(d[pos + 5]));
            }
            if (vb == 'n') {
                return pos + 4 <= end
                        && VectorStrictValidateKernel.loadInt(d, pos) == VectorStrictValidateKernel.NULL_INT
                        && (pos + 4 == end || isTokenTerminator(d[pos + 4]));
            }
            return false;
        }

        private static boolean isTokenTerminator(byte b) {
            return b <= ' ' || b == ',' || b == '}' || b == ']';
        }

        private int validateStrictNumberSlow(int start) {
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
                    long m = nonDigitMask(VectorStrictValidateKernel.loadLong(d, p));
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
                    long m = nonDigitMask(VectorStrictValidateKernel.loadLong(d, p));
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
                if (this.canonicalOnly) return -1;
                hasExponent = true;
                p++;
                if (p < end && (d[p] == '+' || d[p] == '-')) p++;
                int e = p;
                while (p < end && d[p] >= '0' && d[p] <= '9') p++;
                if (p == e) return -1;
            }
            if (!hasExponent) {
                if (maxNumberLength >= 0 && p - start > maxNumberLength) return -1;
                if (maxNumberScale >= 0 && fracDigits > maxNumberScale) return -1;
            } else if (JqValues.numberLimitViolation(d, start, p,
                    maxNumberLength, maxNumberScale) != null) {
                return -1;
            }
            if (this.canonicalOnly) {
                if (!hasDot) {
                    if (intDigits > 21) return -1;
                } else {
                    int total = intDigits + fracDigits;
                    if (d[p - 1] == '0' || (total <= 15 ? intDigits > 7 : fracDigits > 20)) {
                        return -1;
                    }
                }
            }
            return p;
        }

        /** Canonical-only escape validator: accepts only {@code \"}, {@code \\}, {@code \b}, {@code \f}, {@code \n}, {@code \r}, {@code \t}. */
        private static boolean validateCanonicalEscapes(byte[] d, int start, int close) {
            Objects.checkFromToIndex(start, close, d.length);
            int p = start;
            while (p < close) {
                while (p + 8 <= close) {
                    long w = VectorStrictValidateKernel.loadLong(d, p);
                    long input = w ^ BACKSLASH_PATTERN;
                    long tmp = (input & 0x7F7F_7F7F_7F7F_7F7FL) + 0x7F7F_7F7F_7F7F_7F7FL;
                    long m = ~(tmp | input | 0x7F7F_7F7F_7F7F_7F7FL);
                    if (m != 0L) {
                        p += Long.numberOfTrailingZeros(m) >>> 3;
                        break;
                    }
                    p += 8;
                }
                while (p < close && d[p] != '\\') p++;
                if (p >= close) break;
                if (p + 1 >= close) return false;
                switch (d[p + 1]) {
                    case '"', '\\', 'b', 'f', 'n', 'r', 't' -> p += 2;
                    default -> { return false; }
                }
            }
            return true;
        }

        /** SWAR-accelerated escape validator over {@code [start, close)}. */
        private static boolean validateEscapes(byte[] d, int start, int close) {
            Objects.checkFromToIndex(start, close, d.length);
            int p = start;
            while (p < close) {
                while (p + 8 <= close) {
                    long w = VectorStrictValidateKernel.loadLong(d, p);
                    long input = w ^ BACKSLASH_PATTERN;
                    long tmp = (input & 0x7F7F_7F7F_7F7F_7F7FL) + 0x7F7F_7F7F_7F7F_7F7FL;
                    long m = ~(tmp | input | 0x7F7F_7F7F_7F7F_7F7FL);
                    if (m != 0L) {
                        p += Long.numberOfTrailingZeros(m) >>> 3;
                        break;
                    }
                    p += 8;
                }
                while (p < close && d[p] != '\\') p++;
                if (p >= close) break;
                if (p + 1 >= close) return false;
                byte esc = d[p + 1];
                switch (esc) {
                    case '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> p += 2;
                    case 'u' -> {
                        if (p + 6 > close) return false;
                        int code = hex4(d, p + 2);
                        if (code < 0) return false;
                        if (code >= 0xD800 && code <= 0xDBFF) {
                            if (p + 12 > close || d[p + 6] != '\\' || d[p + 7] != 'u') return false;
                            int low = hex4(d, p + 8);
                            if (low < 0xDC00 || low > 0xDFFF) return false;
                            p += 12;
                        } else if (code >= 0xDC00 && code <= 0xDFFF) {
                            return false;
                        } else {
                            p += 6;
                        }
                    }
                    default -> { return false; }
                }
            }
            return true;
        }

        private static int hex4(byte[] d, int p) {
            int h0 = HEX_NIBBLES[d[p] & 0xFF];
            int h1 = HEX_NIBBLES[d[p + 1] & 0xFF];
            int h2 = HEX_NIBBLES[d[p + 2] & 0xFF];
            int h3 = HEX_NIBBLES[d[p + 3] & 0xFF];
            int v = (h0 << 12) | (h1 << 8) | (h2 << 4) | h3;
            return v < 0 ? -1 : v;
        }
    }

    private static long nonDigitMask(long word) {
        return ((word + 0x4646464646464646L) | (word - 0x3030303030303030L))
                & 0x8080808080808080L;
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

    private static ByteVector makeIncompleteCheck(VectorSpecies<Byte> species) {
        int n = species.length();
        byte[] buf = new byte[n];
        Arrays.fill(buf, (byte) 0xFF);
        buf[n - 3] = (byte) 0xF0;
        buf[n - 2] = (byte) 0xE0;
        buf[n - 1] = (byte) 0xC0;
        return ByteVector.fromArray(species, buf, 0);
    }

    private static byte[] utf8Byte1HighArray() {
        return new byte[]{
                TOO_LONG, TOO_LONG, TOO_LONG, TOO_LONG, TOO_LONG, TOO_LONG, TOO_LONG, TOO_LONG,
                TWO_CONTINUATIONS, TWO_CONTINUATIONS, TWO_CONTINUATIONS, TWO_CONTINUATIONS,
                (byte) (TOO_SHORT | OVERLONG_2BYTE), TOO_SHORT,
                (byte) (TOO_SHORT | OVERLONG_3BYTE | SURROGATE),
                (byte) (TOO_SHORT | TOO_LARGE | TOO_LARGE_1000 | OVERLONG_4BYTE)
        };
    }

    private static byte[] utf8Byte1LowArray() {
        final byte carry = (byte) (TOO_SHORT | TOO_LONG | TWO_CONTINUATIONS);
        return new byte[]{
                (byte) (carry | OVERLONG_2BYTE | OVERLONG_3BYTE | OVERLONG_4BYTE),
                (byte) (carry | OVERLONG_2BYTE),
                carry, carry,
                (byte) (carry | TOO_LARGE),
                (byte) (carry | TOO_LARGE | TOO_LARGE_1000),
                (byte) (carry | TOO_LARGE | TOO_LARGE_1000),
                (byte) (carry | TOO_LARGE | TOO_LARGE_1000),
                (byte) (carry | TOO_LARGE | TOO_LARGE_1000),
                (byte) (carry | TOO_LARGE | TOO_LARGE_1000),
                (byte) (carry | TOO_LARGE | TOO_LARGE_1000),
                (byte) (carry | TOO_LARGE | TOO_LARGE_1000),
                (byte) (carry | TOO_LARGE | TOO_LARGE_1000),
                (byte) (carry | TOO_LARGE | TOO_LARGE_1000 | SURROGATE),
                (byte) (carry | TOO_LARGE | TOO_LARGE_1000),
                (byte) (carry | TOO_LARGE | TOO_LARGE_1000)
        };
    }

    private static byte[] utf8Byte2HighArray() {
        return new byte[]{
                TOO_SHORT, TOO_SHORT, TOO_SHORT, TOO_SHORT, TOO_SHORT, TOO_SHORT, TOO_SHORT, TOO_SHORT,
                (byte) (TOO_LONG | TWO_CONTINUATIONS | OVERLONG_2BYTE | OVERLONG_3BYTE | OVERLONG_4BYTE | TOO_LARGE_1000),
                (byte) (TOO_LONG | TWO_CONTINUATIONS | OVERLONG_2BYTE | OVERLONG_3BYTE | TOO_LARGE),
                (byte) (TOO_LONG | TWO_CONTINUATIONS | OVERLONG_2BYTE | SURROGATE | TOO_LARGE),
                (byte) (TOO_LONG | TWO_CONTINUATIONS | OVERLONG_2BYTE | SURROGATE | TOO_LARGE),
                TOO_SHORT, TOO_SHORT, TOO_SHORT, TOO_SHORT
        };
    }
}
