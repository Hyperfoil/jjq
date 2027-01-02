package io.hyperfoil.tools.jjq.vector;

import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.JsonTapeParseKernel;
import jdk.incubator.vector.ByteVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Two-stage L1-chunked SIMD structural + fused-UTF-8 tape parser for
 * pretty-printed, {@code jsonb::text}-spaced, UTF-8, escaped, and general
 * JSON documents (issue #378 #1).
 *
 * <p>Stage 1 processes the input in 4 KiB L1-resident windows (64 × 64-byte
 * blocks) split into two register-clean sub-passes matching simdjson:
 * <ol>
 *   <li><b>Pass 1A ({@code classifyBlocks512} / {@code classifyBlocks256})</b>:
 *       pure {@link ByteVector} SIMD loop (zero {@code reinterpretAsInts()} boxing,
 *       zero calls, zero bit-extraction register pressure) fusing Keiser-Lemire
 *       UTF-8 validation, backslash/quote/in-string tracking, control-byte &amp;
 *       outside-string validation, and {@code vpermb} structural/whitespace
 *       classification into a 512-byte {@code long[64]} mask buffer;</li>
 *   <li><b>Pass 1B ({@code flattenMasksClean})</b>:
 *       tight 6-register GPR {@code tzcnt}/{@code blsr} extractor writing both
 *       {@code openQuote} and {@code closeQuote} (sign bit = hasEscape) into a
 *       pooled L1-hot {@code int[]} index buffer, handling rare escaped blocks
 *       between clean spans so the hot extractor stays completely clean.</li>
 * </ol>
 * Stage 2 consumes the L1-hot structural index window with call-free inner hot
 * loops inside {@code parseObject} / {@code parseArray} (eliminating C2
 * register spills across recursive/slow calls and GC card marks on hot tokens),
 * peeled empty {@code {}}/ {@code []}, batched refill headroom, out-of-line EOF
 * tails, and an inline 1-word SWAR number fast path.</p>
 *
 * <p>Contract: returns {@code null} on any syntax error, UTF-8 error, resource
 * limit violation, recursion past {@value #MAX_RECURSION}, or lone surrogate
 * escape so scalar {@code TapeParser} produces the definitive result or
 * positioned diagnostic.</p>
 */
final class SimdStructuralTapeParser {

    /** Minimum document byte length to engage the two-stage SIMD parser (empirically tuned break-even). */
    static final int MIN_BYTES = 1024;

    /** Maximum nesting depth served before declining cleanly to scalar TapeParser. */
    private static final int MAX_RECURSION = 256;

    private static final int STEP = 64;
    /** 64 × 64 B = 4 KiB input window -> input + masks (1 KiB) + idx (~4-6 KiB) + tape (~6 KiB) all fit inside 32 KiB L1d. */
    private static final int CHUNK_BLOCKS = 64;
    private static final int CHUNK_BYTES = CHUNK_BLOCKS * STEP;
    /** Extra headroom for up to 8 retained tail indices + 8-wide unrolled overwrite slack. */
    private static final int IDX_CAPACITY = CHUNK_BYTES + STEP + 32;

    private static final int VECTOR_BITS = VectorSupport.preferredBits();
    private static final VectorSpecies<Byte> B512 = ByteVector.SPECIES_512;
    private static final VectorSpecies<Byte> B256 = ByteVector.SPECIES_256;

    // Must match JqDocument tape encoding bit-for-bit.
    private static final int TAG_NULL = 0;
    private static final int TAG_FALSE = 1;
    private static final int TAG_TRUE = 2;
    private static final int TAG_STRING_CLEAN = 3;
    private static final int TAG_STRING_ESC_CANON = 4;
    private static final int TAG_NUMBER_CANON = 5;
    private static final int TAG_NUMBER = 6;
    private static final int TAG_STRING_ESC = 7;
    private static final int TAG_OBJECT = 8;
    private static final int TAG_ARRAY = 9;

    private static final long MASK_29 = (1L << 29) - 1;
    private static final long MASK_30 = (1L << 30) - 1;
    private static final long MASK_31 = (1L << 31) - 1;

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

    // Lookup tables for 512-bit species (repeated 16-byte tables for vpermb / selectFrom).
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

    /** Striped lock-free scratch pool (zero ThreadLocal leaks, virtual-thread safe). */
    private static final int POOL_SLOTS = 16;
    private static final AtomicReferenceArray<Scratch> SCRATCH_POOL =
            new AtomicReferenceArray<>(POOL_SLOTS);

    private static final class Scratch {
        final long[] structMasks = new long[CHUNK_BLOCKS];
        final int[] escBlocks = new int[CHUNK_BLOCKS];
        final long[] escCloseMasks = new long[CHUNK_BLOCKS];
        final int[] idx = new int[IDX_CAPACITY];
        /** 3 prefix bytes (prev1..prev3) + 64-byte block for head/tail boundary blocks. */
        final byte[] tail = new byte[STEP + 4];
    }

    private static Scratch acquireScratch() {
        int slot = (int) (Thread.currentThread().threadId() & (POOL_SLOTS - 1));
        Scratch s = SCRATCH_POOL.getAndSet(slot, null);
        return s != null ? s : new Scratch();
    }

    private static void releaseScratch(Scratch s) {
        int slot = (int) (Thread.currentThread().threadId() & (POOL_SLOTS - 1));
        SCRATCH_POOL.lazySet(slot, s);
    }

    private SimdStructuralTapeParser() {}

    static JsonTapeParseKernel.Result parse(byte[] bytes, int start, int end, int maxDepth,
                                            int maxNumberLength, int maxNumberScale,
                                            int maxStringLength, int maxKeyLength) {
        return parseWithWidth(bytes, start, end, maxDepth,
                maxNumberLength, maxNumberScale, maxStringLength, maxKeyLength, VECTOR_BITS, -1);
    }

    static JsonTapeParseKernel.Result parse(byte[] bytes, int start, int end, int maxDepth,
                                            int maxNumberLength, int maxNumberScale,
                                            int maxStringLength, int maxKeyLength,
                                            int initialTapeCap) {
        return parseWithWidth(bytes, start, end, maxDepth,
                maxNumberLength, maxNumberScale, maxStringLength, maxKeyLength, VECTOR_BITS, initialTapeCap);
    }

    /** Package-private hook allowing tests to exercise both 512-bit and 256-bit indexers. */
    static JsonTapeParseKernel.Result parseWithWidth(byte[] bytes, int start, int end, int maxDepth,
                                                     int maxNumberLength, int maxNumberScale,
                                                     int maxStringLength, int maxKeyLength,
                                                     int vectorBits) {
        return parseWithWidth(bytes, start, end, maxDepth,
                maxNumberLength, maxNumberScale, maxStringLength, maxKeyLength, vectorBits, -1);
    }

    private static JsonTapeParseKernel.Result parseWithWidth(byte[] bytes, int start, int end, int maxDepth,
                                                             int maxNumberLength, int maxNumberScale,
                                                             int maxStringLength, int maxKeyLength,
                                                             int vectorBits, int initialTapeCap) {
        if (vectorBits < 256) return null;
        Objects.checkFromToIndex(start, end, bytes.length);
        Scratch scratch = acquireScratch();
        try {
            return new Runner(bytes, start, end, maxDepth,
                    maxNumberLength, maxNumberScale, maxStringLength, maxKeyLength,
                    vectorBits >= 512, scratch, initialTapeCap).parse();
        } finally {
            releaseScratch(scratch);
        }
    }

    private static final class Runner {
        final byte[] d;
        final int baseOffset;
        final int end;
        final int effectiveMaxDepth;
        final int maxNumberLength;
        final int maxNumberScale;
        final boolean fastStrictNumber;
        final int effectiveMaxStringLen;
        final int effectiveMaxKeyLen;
        final int maxDirty;
        final boolean use512;
        final Scratch scratch;
        final int[] idx;

        // Stage 1 streaming state across 4 KiB L1 chunks.
        int chunkPos;
        boolean eofReached;
        long prevInString;
        long prevEscaped;
        long prevScalar;
        long prevIncomplete;
        boolean strHasEscape;
        long errorMask;
        boolean sawWsOutside;
        boolean hasInternalWs;

        // Stage 2 cursor & tape state (synced across container boundaries / fast runs).
        int si;
        int idxCount;
        int curCount;
        long[] tape;
        int ti;
        boolean compactLayout = true;
        boolean allCanonical = true;
        boolean hasMultiKeyObject;
        int[] dirtyTokens;
        int dirtyCount;

        Runner(byte[] d, int start, int end, int maxDepth,
               int maxNumberLength, int maxNumberScale,
               int maxStringLength, int maxKeyLength,
               boolean use512, Scratch scratch, int initialTapeCap) {
            this.d = d;
            this.baseOffset = start;
            this.chunkPos = start;
            this.end = end;
            this.effectiveMaxDepth = Math.min(maxDepth, MAX_RECURSION);
            this.maxNumberLength = maxNumberLength;
            this.maxNumberScale = maxNumberScale;
            this.fastStrictNumber = (maxNumberLength < 0 || maxNumberLength >= 38)
                    && (maxNumberScale < 0 || maxNumberScale >= 1014);
            this.effectiveMaxStringLen = maxStringLength < 0
                    ? (int) MASK_29 : Math.min(maxStringLength, (int) MASK_29);
            this.effectiveMaxKeyLen = maxKeyLength < 0
                    ? (int) MASK_29 : Math.min(maxKeyLength, (int) MASK_29);
            this.maxDirty = Math.max(64, (end - start) >>> 5);
            this.use512 = use512;
            this.scratch = scratch;
            this.idx = scratch.idx;
            this.tape = new long[initialTapeCap >= 32
                    ? initialTapeCap
                    : Math.max(32, VectorTapeParseKernel.initialTapeCap(d, start, end - start))];
            this.ti = 0;
        }

        private void disableCompact() {
            compactLayout = false;
            dirtyTokens = null;
            dirtyCount = 0;
        }

        private void markDirty(int tapeIdx, boolean isKey) {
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
            arr[n] = (tapeIdx << 1) | (isKey ? 1 : 0);
            dirtyCount = n + 1;
        }

        private long[] growTape(long[] t, int curPos) {
            int consumed = Math.max(1, curPos - baseOffset);
            int remaining = end - curPos;
            int est = remaining > 0
                    ? (int) Math.min(Integer.MAX_VALUE - 8,
                        (long) t.length + ((long) t.length * remaining) / consumed + (t.length >>> 3) + 64)
                    : t.length + (t.length >>> 2) + 64;
            int newCap = Math.max(t.length + (t.length >>> 1) + 64, est);
            long[] n = Arrays.copyOf(t, newCap);
            this.tape = n;
            return n;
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
            final byte[] tail = scratch.tail;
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

            long unescaped = chunk.compare(VectorOperators.ULE, (byte) 0x1F).toLong();
            long quote = chunk.compare(VectorOperators.EQ, (byte) '"').toLong() & ~escaped;
            long inString = prefixXor(quote);
            prevInString = inString >> 63;

            ByteVector lowNib = chunk.and((byte) 0x0F);
            long whitespace = chunk.compare(VectorOperators.EQ, lowNib.selectFrom(WS_TABLE_512)).toLong();
            long op = chunk.or((byte) 0x20)
                    .compare(VectorOperators.EQ, lowNib.selectFrom(OP_TABLE_512)).toLong();

            errorMask |= (unescaped & (~whitespace | inString)) | ((nonAscii | rawBs) & ~inString);

            long scalar = ~(op | whitespace);
            long nonQuoteScalar = scalar & ~quote;
            long followsScalar = nonQuoteScalar << 1;
            prevScalar = nonQuoteScalar >>> 63;
            long potentialScalarStart = scalar & ~followsScalar;
            long structurals = (op | potentialScalarStart | quote) & ~(inString & ~quote);

            long wsOut = whitespace & ~inString;
            if (wsOut != 0L) {
                if (structurals != 0L
                        && Long.numberOfTrailingZeros(wsOut) < 63 - Long.numberOfLeadingZeros(structurals)) {
                    hasInternalWs = true;
                    if (compactLayout) disableCompact();
                }
                sawWsOutside = true;
            }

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

        /**
         * Pass 1A (512-bit): pure AVX-512 classification over up to 64 blocks (4 KiB).
         * Returns number of blocks with escaped closing quotes recorded in
         * {@code scratch.escBlocks[0..escCount)} / {@code scratch.escCloseMasks[0..escCount)}.
         */
        private int classifyBlocks512(int startOff, int nBlocks) {
            final byte[] d = this.d;
            final long[] structMasks = scratch.structMasks;
            final int[] escBlocks = scratch.escBlocks;
            final long[] escCloseMasks = scratch.escCloseMasks;

            long prevInString = this.prevInString;
            long prevEscaped = this.prevEscaped;
            long prevScalar = this.prevScalar;
            long prevIncomplete = this.prevIncomplete;
            boolean strHasEscape = this.strHasEscape;
            long errors = this.errorMask;
            boolean sawWs = this.sawWsOutside;
            boolean internalWs = this.hasInternalWs;
            int escCount = 0;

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
                long structurals = (op | potentialScalarStart | quote) & ~(inString & ~quote);
                structMasks[i] = structurals;

                if (!internalWs) {
                    long wsOut = whitespace & ~inString;
                    if (sawWs && structurals != 0L) {
                        internalWs = true;
                    } else if (wsOut != 0L) {
                        if (structurals != 0L
                                && Long.numberOfTrailingZeros(wsOut) < 63 - Long.numberOfLeadingZeros(structurals)) {
                            internalWs = true;
                        }
                        sawWs = true;
                    }
                }

                long bsInStr = rawBs & inString;
                if (bsInStr != 0L || strHasEscape) {
                    long escCloseQ = 0L;
                    long remClose = quote & ~inString;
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
                    if (escCloseQ != 0L) {
                        escBlocks[escCount] = i;
                        escCloseMasks[escCount] = escCloseQ;
                        escCount++;
                    }
                }
            }

            this.chunkPos = offset;
            this.prevInString = prevInString;
            this.prevEscaped = prevEscaped;
            this.prevScalar = prevScalar;
            this.prevIncomplete = prevIncomplete;
            this.strHasEscape = strHasEscape;
            this.errorMask = errors;
            this.sawWsOutside = sawWs;
            this.hasInternalWs = internalWs;
            if (internalWs && compactLayout) disableCompact();
            return escCount;
        }

        private int indexChunk512(int w) {
            final int end = this.end;
            int offset = this.chunkPos;
            int chunkEnd = Math.min(end, offset + CHUNK_BYTES);
            int fullEnd = offset + ((chunkEnd - offset) & ~63);

            if (offset == this.baseOffset && offset < fullEnd) {
                w = indexBlock0_512(w);
                offset = this.chunkPos;
            }

            int nBlocks = (fullEnd - offset) >>> 6;
            if (nBlocks > 0) {
                int escCount = classifyBlocks512(offset, nBlocks);
                if (this.errorMask != 0L) return w;
                w = escCount == 0
                        ? flattenMasksClean(scratch.structMasks, 0, nBlocks, offset, idx, w)
                        : flattenMasksWithEscapes(scratch.structMasks, scratch.escBlocks, scratch.escCloseMasks,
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
                final byte[] tail = scratch.tail;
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

                long unescaped = chunk.compare(VectorOperators.ULE, (byte) 0x1F).toLong() & validMask;
                long quote = chunk.compare(VectorOperators.EQ, (byte) '"').toLong() & validMask & ~escaped;
                long inString = prefixXor(quote) ^ prevInString;
                prevInString = ((inString >>> (rem - 1)) & 1L) != 0L ? -1L : 0L;

                ByteVector lowNib = chunk.and((byte) 0x0F);
                long whitespace = chunk.compare(VectorOperators.EQ, lowNib.selectFrom(WS_TABLE_512)).toLong();
                long op = chunk.or((byte) 0x20)
                        .compare(VectorOperators.EQ, lowNib.selectFrom(OP_TABLE_512)).toLong() & validMask;

                errorMask |= (unescaped & (~whitespace | inString)) | ((nonAscii | rawBs) & ~inString);

                long scalar = ~(op | whitespace);
                long nonQuoteScalar = scalar & ~quote;
                long followsScalar = (nonQuoteScalar << 1) | prevScalar;
                long potentialScalarStart = scalar & ~followsScalar;
                long structurals = (op | potentialScalarStart | quote) & ~(inString & ~quote) & validMask;

                if (!hasInternalWs) {
                    long wsOut = whitespace & ~inString & validMask;
                    if (sawWsOutside && structurals != 0L) {
                        hasInternalWs = true;
                    } else if (wsOut != 0L) {
                        if (structurals != 0L
                                && Long.numberOfTrailingZeros(wsOut) < 63 - Long.numberOfLeadingZeros(structurals)) {
                            hasInternalWs = true;
                        }
                        sawWsOutside = true;
                    }
                    if (hasInternalWs && compactLayout) disableCompact();
                }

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
            final byte[] tail = scratch.tail;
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
            long nonAscii = na0 | (na1 << 32);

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

            long unescaped = c0.compare(VectorOperators.ULE, (byte) 0x1F).toLong()
                    | (c1.compare(VectorOperators.ULE, (byte) 0x1F).toLong() << 32);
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

            errorMask |= (unescaped & (~whitespace | inString)) | ((nonAscii | rawBs) & ~inString);

            long scalar = ~(op | whitespace);
            long nonQuoteScalar = scalar & ~quote;
            long followsScalar = nonQuoteScalar << 1;
            prevScalar = nonQuoteScalar >>> 63;
            long potentialScalarStart = scalar & ~followsScalar;
            long structurals = (op | potentialScalarStart | quote) & ~(inString & ~quote);

            long wsOut = whitespace & ~inString;
            if (wsOut != 0L) {
                if (structurals != 0L
                        && Long.numberOfTrailingZeros(wsOut) < 63 - Long.numberOfLeadingZeros(structurals)) {
                    hasInternalWs = true;
                    if (compactLayout) disableCompact();
                }
                sawWsOutside = true;
            }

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

        private int classifyBlocks256(int startOff, int nBlocks) {
            final byte[] d = this.d;
            final long[] structMasks = scratch.structMasks;
            final int[] escBlocks = scratch.escBlocks;
            final long[] escCloseMasks = scratch.escCloseMasks;

            long prevInString = this.prevInString;
            long prevEscaped = this.prevEscaped;
            long prevScalar = this.prevScalar;
            long prevIncomplete = this.prevIncomplete;
            boolean strHasEscape = this.strHasEscape;
            long errors = this.errorMask;
            boolean sawWs = this.sawWsOutside;
            boolean internalWs = this.hasInternalWs;
            int escCount = 0;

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
                long structurals = (op | potentialScalarStart | quote) & ~(inString & ~quote);
                structMasks[i] = structurals;

                if (!internalWs) {
                    long wsOut = whitespace & ~inString;
                    if (sawWs && structurals != 0L) {
                        internalWs = true;
                    } else if (wsOut != 0L) {
                        if (structurals != 0L
                                && Long.numberOfTrailingZeros(wsOut) < 63 - Long.numberOfLeadingZeros(structurals)) {
                            internalWs = true;
                        }
                        sawWs = true;
                    }
                }

                long bsInStr = rawBs & inString;
                if (bsInStr != 0L || strHasEscape) {
                    long escCloseQ = 0L;
                    long remClose = quote & ~inString;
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
                    if (escCloseQ != 0L) {
                        escBlocks[escCount] = i;
                        escCloseMasks[escCount] = escCloseQ;
                        escCount++;
                    }
                }
            }

            this.chunkPos = offset;
            this.prevInString = prevInString;
            this.prevEscaped = prevEscaped;
            this.prevScalar = prevScalar;
            this.prevIncomplete = prevIncomplete;
            this.strHasEscape = strHasEscape;
            this.errorMask = errors;
            this.sawWsOutside = sawWs;
            this.hasInternalWs = internalWs;
            if (internalWs && compactLayout) disableCompact();
            return escCount;
        }

        private int indexChunk256(int w) {
            final int end = this.end;
            int offset = this.chunkPos;
            int chunkEnd = Math.min(end, offset + CHUNK_BYTES);
            int fullEnd = offset + ((chunkEnd - offset) & ~63);

            if (offset == this.baseOffset && offset < fullEnd) {
                w = indexBlock0_256(w);
                offset = this.chunkPos;
            }

            int nBlocks = (fullEnd - offset) >>> 6;
            if (nBlocks > 0) {
                int escCount = classifyBlocks256(offset, nBlocks);
                if (this.errorMask != 0L) return w;
                w = escCount == 0
                        ? flattenMasksClean(scratch.structMasks, 0, nBlocks, offset, idx, w)
                        : flattenMasksWithEscapes(scratch.structMasks, scratch.escBlocks, scratch.escCloseMasks,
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
                final byte[] tail = scratch.tail;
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
                long nonAscii = (na0 | (na1 << 32)) & validMask;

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

                long unescaped = (c0.compare(VectorOperators.ULE, (byte) 0x1F).toLong()
                        | (c1.compare(VectorOperators.ULE, (byte) 0x1F).toLong() << 32)) & validMask;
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

                errorMask |= (unescaped & (~whitespace | inString)) | ((nonAscii | rawBs) & ~inString);

                long scalar = ~(op | whitespace);
                long nonQuoteScalar = scalar & ~quote;
                long followsScalar = (nonQuoteScalar << 1) | prevScalar;
                long potentialScalarStart = scalar & ~followsScalar;
                long structurals = (op | potentialScalarStart | quote) & ~(inString & ~quote) & validMask;

                if (!hasInternalWs) {
                    long wsOut = whitespace & ~inString & validMask;
                    if (sawWsOutside && structurals != 0L) {
                        hasInternalWs = true;
                    } else if (wsOut != 0L) {
                        if (structurals != 0L
                                && Long.numberOfTrailingZeros(wsOut) < 63 - Long.numberOfLeadingZeros(structurals)) {
                            hasInternalWs = true;
                        }
                        sawWsOutside = true;
                    }
                    if (hasInternalWs && compactLayout) disableCompact();
                }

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

        /**
         * Pass 1B (clean spans): 6-register GPR extractor over L1-resident
         * {@code structMasks[from..to)}. Zero XMM spills, 8-wide unrolled,
         * upfront bounds check eliminates per-store range checks.
         */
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

        /** Flatten chunks containing escaped blocks using 8-wide unrolled writes + popcnt sign-bit patch. */
        private static int flattenMasksWithEscapes(long[] structMasks, int[] escBlocks, long[] escCloseMasks,
                                                   int escCount, int nBlocks, int baseOff, int[] idx, int w) {
            Objects.checkFromToIndex(0, nBlocks, structMasks.length);
            Objects.checkFromToIndex(w, w + (nBlocks << 6) + 8, idx.length);
            int e = 0;
            int nextEsc = escBlocks[0];
            int off = baseOff;
            for (int i = 0; i < nBlocks; i++, off += STEP) {
                long b = structMasks[i];
                if (b == 0L) continue;
                int startW = w;
                int cnt = Long.bitCount(b);
                w += cnt;
                long rem = b;
                int p = startW;
                do {
                    idx[p]     = off + Long.numberOfTrailingZeros(rem); rem &= rem - 1;
                    idx[p + 1] = off + Long.numberOfTrailingZeros(rem); rem &= rem - 1;
                    idx[p + 2] = off + Long.numberOfTrailingZeros(rem); rem &= rem - 1;
                    idx[p + 3] = off + Long.numberOfTrailingZeros(rem); rem &= rem - 1;
                    idx[p + 4] = off + Long.numberOfTrailingZeros(rem); rem &= rem - 1;
                    idx[p + 5] = off + Long.numberOfTrailingZeros(rem); rem &= rem - 1;
                    idx[p + 6] = off + Long.numberOfTrailingZeros(rem); rem &= rem - 1;
                    idx[p + 7] = off + Long.numberOfTrailingZeros(rem); rem &= rem - 1;
                    p += 8;
                } while (rem != 0L);
                if (i == nextEsc) {
                    long esc = escCloseMasks[e];
                    while (esc != 0L) {
                        int bit = Long.numberOfTrailingZeros(esc);
                        idx[startW + Long.bitCount(b & ((1L << bit) - 1))] |= Integer.MIN_VALUE;
                        esc &= esc - 1;
                    }
                    nextEsc = (++e < escCount) ? escBlocks[e] : -1;
                }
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
        //  Stage 2: call-free inner loops inside parseObject / parseArray
        // ====================================================================

        private long emitEscapedStringWord(byte[] d, int openPos, int closeWord, int tapeIdx, boolean isKey) {
            int close = closeWord & 0x7FFF_FFFF;
            int len = close - openPos - 1;
            int lim = isKey ? effectiveMaxKeyLen : effectiveMaxStringLen;
            if (Integer.compareUnsigned(len, lim) > 0) return -1L;
            int escRes = validateEscapes(d, openPos + 1, close);
            if (escRes < 0) return -1L;
            if (escRes == 0) {
                allCanonical = false;
                if (compactLayout) markDirty(tapeIdx, isKey);
                return packRange(TAG_STRING_ESC, openPos + 1, len);
            }
            return packRange(TAG_STRING_ESC_CANON, openPos + 1, len);
        }

        JsonTapeParseKernel.Result parse() {
            int n = refillKeep(0, 0, 2);
            if (n <= 0) return null;
            this.idxCount = n;
            this.si = 1;

            int rootPos = idx[0];
            byte rb = d[rootPos];
            int valueEnd;
            if (rb == '{') {
                if (1 > effectiveMaxDepth) return null;
                if (1 < n && d[idx[1]] == '}') {
                    this.si = 2;
                    tape[ti++] = packContainer(TAG_OBJECT, 0, 1);
                    valueEnd = idx[1] + 1;
                } else {
                    valueEnd = parseObject(1);
                }
            } else if (rb == '[') {
                if (1 > effectiveMaxDepth) return null;
                if (1 < n && d[idx[1]] == ']') {
                    this.si = 2;
                    tape[ti++] = packContainer(TAG_ARRAY, 0, 1);
                    valueEnd = idx[1] + 1;
                } else {
                    valueEnd = parseArray(1);
                }
            } else {
                return parseRootPrimitive(rootPos, rb);
            }

            if (valueEnd < 0) return null;
            if (!verifyEof(this.si, this.idxCount)) return null;
            return new JsonTapeParseKernel.Result(this.tape, this.ti, valueEnd,
                    compactLayout, dirtyTokens, dirtyCount, allCanonical, hasMultiKeyObject);
        }

        // Fast-run return status codes (>= 0 means container closed at exclusive byte offset).
        private static final int FAST_ERROR = -1;
        private static final int FAST_REFILL = -2;
        private static final int FAST_SLOW_KEY = -3;
        private static final int FAST_SLOW_VAL = -4;

        /**
         * Standalone call-free object field fast loop: handles clean strings,
         * empty containers, booleans/null, and straight-line SWAR-scanned numbers
         * (positive/negative integers, decimals, and 1–3 digit exponents) with
         * zero calls inside the loop so C2 avoids register spills.
         */
        private static int parseObjectFastRun(byte[] d, int[] idx, long[] tape,
                                              int si, int idxSafe, int ti, int tapeSafe,
                                              int end, int maxKeyLen, int maxStrLen,
                                              boolean canNest, boolean fastNum,
                                              boolean compactLayout, Runner r) {
            if (si < 0 || ti < 0 || idxSafe < 0 || tapeSafe < 0) {
                r.si = si;
                r.ti = ti;
                return FAST_REFILL;
            }
            Objects.checkFromToIndex(0, idxSafe + 6, idx.length);
            Objects.checkFromToIndex(0, tapeSafe + 4, tape.length);
            final int safeEnd = Math.min(end, d.length);

            int added = 0;
            int status = FAST_REFILL;
            while (si <= idxSafe && ti <= tapeSafe) {
                int keyPos = idx[si];
                if (d[keyPos] != '"') return FAST_ERROR;
                int kCloseWord = idx[si + 1];
                if (kCloseWord < 0) {
                    status = FAST_SLOW_KEY;
                    break;
                }
                int kLen = kCloseWord - keyPos - 1;
                if (Integer.compareUnsigned(kLen, maxKeyLen) > 0) return FAST_ERROR;
                if (d[idx[si + 2]] != ':') return FAST_ERROR;

                tape[ti] = packRangeClean(TAG_STRING_CLEAN, keyPos + 1, kLen);

                int valPos = idx[si + 3];
                byte vb = d[valPos];
                int sepPos;

                if (vb == '"') {
                    int vCloseWord = idx[si + 4];
                    if (vCloseWord < 0) {
                        ti++;
                        si += 3;
                        status = FAST_SLOW_VAL;
                        break;
                    }
                    int vLen = vCloseWord - valPos - 1;
                    if (Integer.compareUnsigned(vLen, maxStrLen) > 0) return FAST_ERROR;
                    tape[ti + 1] = packRangeClean(TAG_STRING_CLEAN, valPos + 1, vLen);
                    ti += 2;
                    sepPos = idx[si + 5];
                    si += 6;
                } else if (vb == '{') {
                    if (!canNest) return FAST_ERROR;
                    if (d[idx[si + 4]] != '}') {
                        ti++;
                        si += 3;
                        status = FAST_SLOW_VAL;
                        break;
                    }
                    tape[ti + 1] = packContainer(TAG_OBJECT, 0, ti + 2);
                    ti += 2;
                    sepPos = idx[si + 5];
                    si += 6;
                } else if (vb == '[') {
                    if (!canNest) return FAST_ERROR;
                    if (d[idx[si + 4]] != ']') {
                        ti++;
                        si += 3;
                        status = FAST_SLOW_VAL;
                        break;
                    }
                    tape[ti + 1] = packContainer(TAG_ARRAY, 0, ti + 2);
                    ti += 2;
                    sepPos = idx[si + 5];
                    si += 6;
                } else if ((vb >= '0' && vb <= '9') || vb == '-') {
                    if (!fastNum) {
                        ti++;
                        si += 3;
                        status = FAST_SLOW_VAL;
                        break;
                    }
                    int p = valPos;
                    byte nb = vb;
                    if (nb == '-') {
                        p++;
                        if (p >= safeEnd) return FAST_ERROR;
                        nb = d[p];
                        if (nb < '0' || nb > '9') return FAST_ERROR;
                    }
                    int intStart = p;
                    p++;
                    byte next;
                    if (nb == '0') {
                        next = p < safeEnd ? d[p] : 0;
                    } else if (p + 8 <= safeEnd) {
                        long w = VectorStrictValidateKernel.loadLong(d, p);
                        long nd = nonDigitMask(w);
                        if (nd != 0L) {
                            int shift = Long.numberOfTrailingZeros(nd) & ~7;
                            p += shift >>> 3;
                            next = (byte) (w >>> shift);
                        } else {
                            p += 8;
                            while (p + 8 <= safeEnd) {
                                w = VectorStrictValidateKernel.loadLong(d, p);
                                nd = nonDigitMask(w);
                                if (nd != 0L) {
                                    p += Long.numberOfTrailingZeros(nd) >>> 3;
                                    break;
                                }
                                p += 8;
                            }
                            if (p < safeEnd && d[p] >= '0' && d[p] <= '9') {
                                while (p < safeEnd && d[p] >= '0' && d[p] <= '9') p++;
                            }
                            next = p < safeEnd ? d[p] : 0;
                        }
                    } else {
                        while (p < safeEnd && d[p] >= '0' && d[p] <= '9') p++;
                        next = p < safeEnd ? d[p] : 0;
                    }
                    int intDigits = p - intStart;
                    if (p < safeEnd && isTokenTerminator(next) && p - valPos <= 38) {
                        if (intDigits <= 21) {
                            tape[ti + 1] = packRangeClean(TAG_NUMBER_CANON, valPos, p - valPos);
                            ti += 2;
                            sepPos = idx[si + 4];
                            si += 5;
                        } else if (!compactLayout) {
                            r.allCanonical = false;
                            tape[ti + 1] = packRangeClean(TAG_NUMBER, valPos, p - valPos);
                            ti += 2;
                            sepPos = idx[si + 4];
                            si += 5;
                        } else {
                            ti++;
                            si += 3;
                            status = FAST_SLOW_VAL;
                            break;
                        }
                    } else if (next == '.' || next == 'e' || next == 'E') {
                        boolean hasDot = false;
                        int fracDigits = 0;
                        byte lastFrac = 0;
                        if (next == '.') {
                            hasDot = true;
                            p++;
                            int fracStart = p;
                            if (p + 8 <= safeEnd) {
                                long w = VectorStrictValidateKernel.loadLong(d, p);
                                long nd = nonDigitMask(w);
                                if (nd != 0L) {
                                    int shift = Long.numberOfTrailingZeros(nd) & ~7;
                                    fracDigits = shift >>> 3;
                                    if (fracDigits == 0) return FAST_ERROR;
                                    p += fracDigits;
                                    next = (byte) (w >>> shift);
                                    lastFrac = (byte) (w >>> (shift - 8));
                                } else {
                                    p += 8;
                                    while (p + 8 <= safeEnd) {
                                        w = VectorStrictValidateKernel.loadLong(d, p);
                                        nd = nonDigitMask(w);
                                        if (nd != 0L) {
                                            p += Long.numberOfTrailingZeros(nd) >>> 3;
                                            break;
                                        }
                                        p += 8;
                                    }
                                    if (p < safeEnd && d[p] >= '0' && d[p] <= '9') {
                                        while (p < safeEnd && d[p] >= '0' && d[p] <= '9') p++;
                                    }
                                    fracDigits = p - fracStart;
                                    next = p < safeEnd ? d[p] : 0;
                                    lastFrac = d[p - 1];
                                }
                            } else {
                                while (p < safeEnd && d[p] >= '0' && d[p] <= '9') p++;
                                fracDigits = p - fracStart;
                                if (fracDigits == 0) return FAST_ERROR;
                                next = p < safeEnd ? d[p] : 0;
                                lastFrac = d[p - 1];
                            }
                        }
                        boolean hasExp = false;
                        if (next == 'e' || next == 'E') {
                            hasExp = true;
                            p++;
                            if (p < safeEnd && (d[p] == '+' || d[p] == '-')) p++;
                            int expStart = p;
                            while (p < safeEnd && d[p] >= '0' && d[p] <= '9') p++;
                            int expDigits = p - expStart;
                            if (expDigits == 0 || expDigits > 3) {
                                ti++;
                                si += 3;
                                status = FAST_SLOW_VAL;
                                break;
                            }
                            next = p < safeEnd ? d[p] : 0;
                        }
                        int totalLen = p - valPos;
                        if (p < safeEnd && isTokenTerminator(next) && totalLen <= 38) {
                            boolean canon = !hasExp && hasDot && lastFrac != '0'
                                    && (intDigits + fracDigits <= 15 ? intDigits <= 7 : fracDigits <= 20);
                            if (canon) {
                                tape[ti + 1] = packRangeClean(TAG_NUMBER_CANON, valPos, totalLen);
                                ti += 2;
                                sepPos = idx[si + 4];
                                si += 5;
                            } else if (!compactLayout) {
                                r.allCanonical = false;
                                tape[ti + 1] = packRangeClean(TAG_NUMBER, valPos, totalLen);
                                ti += 2;
                                sepPos = idx[si + 4];
                                si += 5;
                            } else {
                                ti++;
                                si += 3;
                                status = FAST_SLOW_VAL;
                                break;
                            }
                        } else {
                            ti++;
                            si += 3;
                            status = FAST_SLOW_VAL;
                            break;
                        }
                    } else {
                        ti++;
                        si += 3;
                        status = FAST_SLOW_VAL;
                        break;
                    }
                } else if (vb == 't') {
                    if (valPos + 4 > safeEnd
                            || VectorStrictValidateKernel.loadInt(d, valPos) != VectorStrictValidateKernel.TRUE_INT
                            || (valPos + 4 < safeEnd && !isTokenTerminator(d[valPos + 4]))) {
                        return FAST_ERROR;
                    }
                    tape[ti + 1] = (long) TAG_TRUE << 60;
                    ti += 2;
                    sepPos = idx[si + 4];
                    si += 5;
                } else if (vb == 'f') {
                    if (valPos + 5 > safeEnd
                            || VectorStrictValidateKernel.loadInt(d, valPos + 1) != VectorStrictValidateKernel.ALSE_INT
                            || (valPos + 5 < safeEnd && !isTokenTerminator(d[valPos + 5]))) {
                        return FAST_ERROR;
                    }
                    tape[ti + 1] = (long) TAG_FALSE << 60;
                    ti += 2;
                    sepPos = idx[si + 4];
                    si += 5;
                } else if (vb == 'n') {
                    if (valPos + 4 > safeEnd
                            || VectorStrictValidateKernel.loadInt(d, valPos) != VectorStrictValidateKernel.NULL_INT
                            || (valPos + 4 < safeEnd && !isTokenTerminator(d[valPos + 4]))) {
                        return FAST_ERROR;
                    }
                    tape[ti + 1] = (long) TAG_NULL << 60;
                    ti += 2;
                    sepPos = idx[si + 4];
                    si += 5;
                } else {
                    return FAST_ERROR;
                }

                added++;
                byte sep = d[sepPos];
                if (sep == ',') continue;
                if (sep != '}') return FAST_ERROR;
                status = sepPos + 1;
                break;
            }

            r.si = si;
            r.ti = ti;
            r.curCount += added;
            return status;
        }

        /**
         * Parse a non-empty JSON object at {@code depth}, delegating flat field runs
         * to the call-free {@link #parseObjectFastRun}.
         */
        private int parseObject(int depth) {
            final byte[] d = this.d;
            final int[] idx = this.idx;
            final boolean canNest = depth < this.effectiveMaxDepth;
            long[] tape = this.tape;
            int ti = this.ti;
            if (Integer.compareUnsigned(ti, tape.length - 4) > 0) {
                tape = growTape(tape, idx[this.si < this.idxCount ? this.si : 0]);
            }
            final int header = ti++;
            int count = 0;
            int si = this.si;
            int idxLimit = Math.min(this.idxCount, idx.length);

            while (true) {
                if (si < 0 || si + 6 > idxLimit) {
                    int n = refillKeep(si, idxLimit, 6);
                    si = 0;
                    idxLimit = Math.min(n, idx.length);
                    if (idxLimit < 6) {
                        return parseObjectTail(header, count, depth, tape, ti, si, n);
                    }
                }
                int tapeSafe = tape.length - 4;
                if (Integer.compareUnsigned(ti, tapeSafe) > 0) {
                    tape = growTape(tape, idx[si]);
                    tapeSafe = tape.length - 4;
                }

                this.curCount = count;
                int status = parseObjectFastRun(d, idx, tape, si, idxLimit - 6, ti, tapeSafe,
                        this.end, this.effectiveMaxKeyLen, this.effectiveMaxStringLen,
                        canNest, this.fastStrictNumber, this.compactLayout, this);
                si = this.si;
                ti = this.ti;
                count = this.curCount;
                if (status >= 0) {
                    if (count >= 2) this.hasMultiKeyObject = true;
                    tape[header] = packContainer(TAG_OBJECT, count, ti);
                    this.tape = tape;
                    this.ti = ti;
                    this.si = si;
                    this.idxCount = idxLimit;
                    return status;
                }
                if (status == FAST_REFILL) continue;
                if (status == FAST_ERROR) return -1;

                if (status == FAST_SLOW_KEY) {
                    // Escaped key at idx[si], closing quote at idx[si + 1], ':' at idx[si + 2].
                    long kw = emitEscapedStringWord(d, idx[si], idx[si + 1], ti, true);
                    if (kw < 0L) return -1;
                    tape[ti++] = kw;
                    if (d[idx[si + 2]] != ':') return -1;
                    si += 3;
                }
                // Now si points directly at valPos (key & ':' already validated and emitted; at least 3 slots remain).
                int valPos = idx[si];
                byte vb = d[valPos];
                int sepPos;
                if (vb == '"') {
                    int vCloseWord = idx[si + 1];
                    if (vCloseWord >= 0) {
                        int vLen = vCloseWord - valPos - 1;
                        if (Integer.compareUnsigned(vLen, this.effectiveMaxStringLen) > 0) return -1;
                        tape[ti++] = packRange(TAG_STRING_CLEAN, valPos + 1, vLen);
                    } else {
                        long w = emitEscapedStringWord(d, valPos, vCloseWord, ti, false);
                        if (w < 0L) return -1;
                        tape[ti++] = w;
                    }
                    sepPos = idx[si + 2];
                    si += 3;
                } else if (vb == '{' || vb == '[') {
                    if (!canNest) return -1;
                    boolean isObj = vb == '{';
                    if (d[idx[si + 1]] == (isObj ? '}' : ']')) {
                        int h = ti++;
                        tape[h] = packContainer(isObj ? TAG_OBJECT : TAG_ARRAY, 0, ti);
                        sepPos = idx[si + 2];
                        si += 3;
                    } else {
                        this.tape = tape;
                        this.ti = ti;
                        this.si = si + 1;
                        this.idxCount = idxLimit;
                        int r = isObj ? parseObject(depth + 1) : parseArray(depth + 1);
                        if (r < 0) return -1;
                        tape = this.tape;
                        ti = this.ti;
                        si = this.si;
                        idxLimit = Math.min(this.idxCount, idx.length);
                        if (si >= idxLimit) {
                            int n = refillKeep(si, idxLimit, 1);
                            if (n <= 0) return -1;
                            idxLimit = Math.min(n, idx.length);
                            si = 0;
                        }
                        sepPos = idx[si++];
                    }
                } else {
                    this.tape = tape;
                    this.ti = ti;
                    if (emitNonStringScalarSlow(valPos, vb) < 0) return -1;
                    tape = this.tape;
                    ti = this.ti;
                    sepPos = idx[si + 1];
                    si += 2;
                }
                count++;
                byte sep = d[sepPos];
                if (sep == ',') continue;
                if (sep != '}') return -1;
                if (count >= 2) this.hasMultiKeyObject = true;
                tape[header] = packContainer(TAG_OBJECT, count, ti);
                this.tape = tape;
                this.ti = ti;
                this.si = si;
                this.idxCount = idxLimit;
                return sepPos + 1;
            }
        }

        private int parseObjectTail(int header, int count, int depth,
                                    long[] tape, int ti, int si, int idxCount) {
            if (idxCount <= 0) return -1;
            final byte[] d = this.d;
            final int[] idx = this.idx;
            while (true) {
                if (si >= idxCount) return -1;
                int keyPos = idx[si++];
                if (d[keyPos] != '"') return -1;
                if (si >= idxCount) return -1;
                int kCloseWord = idx[si++];
                if (ti + 4 > tape.length) tape = growTape(tape, keyPos);
                if (kCloseWord >= 0) {
                    int kLen = kCloseWord - keyPos - 1;
                    if (Integer.compareUnsigned(kLen, this.effectiveMaxKeyLen) > 0) return -1;
                    tape[ti++] = packRange(TAG_STRING_CLEAN, keyPos + 1, kLen);
                } else {
                    long w = emitEscapedStringWord(d, keyPos, kCloseWord, ti, true);
                    if (w < 0L) return -1;
                    tape[ti++] = w;
                }
                if (si >= idxCount || d[idx[si++]] != ':') return -1;
                if (si >= idxCount) return -1;
                int valPos = idx[si++];
                byte vb = d[valPos];
                if (vb == '"') {
                    if (si >= idxCount) return -1;
                    int vCloseWord = idx[si++];
                    if (vCloseWord >= 0) {
                        int vLen = vCloseWord - valPos - 1;
                        if (Integer.compareUnsigned(vLen, this.effectiveMaxStringLen) > 0) return -1;
                        tape[ti++] = packRange(TAG_STRING_CLEAN, valPos + 1, vLen);
                    } else {
                        long w = emitEscapedStringWord(d, valPos, vCloseWord, ti, false);
                        if (w < 0L) return -1;
                        tape[ti++] = w;
                    }
                } else if (vb == '{' || vb == '[') {
                    if (depth >= this.effectiveMaxDepth) return -1;
                    boolean isObj = vb == '{';
                    if (si < idxCount && d[idx[si]] == (isObj ? '}' : ']')) {
                        si++;
                        int h = ti++;
                        tape[h] = packContainer(isObj ? TAG_OBJECT : TAG_ARRAY, 0, ti);
                    } else {
                        this.tape = tape;
                        this.ti = ti;
                        this.si = si;
                        this.idxCount = idxCount;
                        int r = isObj ? parseObject(depth + 1) : parseArray(depth + 1);
                        if (r < 0) return -1;
                        tape = this.tape;
                        ti = this.ti;
                        si = this.si;
                        idxCount = this.idxCount;
                    }
                } else {
                    this.tape = tape;
                    this.ti = ti;
                    if (emitNonStringScalarSlow(valPos, vb) < 0) return -1;
                    tape = this.tape;
                    ti = this.ti;
                }
                count++;
                if (si >= idxCount) return -1;
                int sepPos = idx[si++];
                byte sep = d[sepPos];
                if (sep == ',') continue;
                if (sep != '}') return -1;
                if (count >= 2) this.hasMultiKeyObject = true;
                tape[header] = packContainer(TAG_OBJECT, count, ti);
                this.tape = tape;
                this.ti = ti;
                this.si = si;
                this.idxCount = idxCount;
                return sepPos + 1;
            }
        }

        private int parseArray(int depth) {
            final byte[] d = this.d;
            final int[] idx = this.idx;
            final int safeEnd = Math.min(this.end, d.length);
            final boolean canNest = depth < this.effectiveMaxDepth;
            long[] tape = this.tape;
            int ti = this.ti;
            if (Integer.compareUnsigned(ti, tape.length - 3) > 0) {
                tape = growTape(tape, idx[this.si < this.idxCount ? this.si : 0]);
            }
            final int header = ti++;
            int count = 0;
            int si = this.si;
            int idxLimit = Math.min(this.idxCount, idx.length);

            while (true) {
                if (si < 0 || si + 3 > idxLimit) {
                    int n = refillKeep(si, idxLimit, 3);
                    si = 0;
                    idxLimit = Math.min(n, idx.length);
                    if (idxLimit < 3) {
                        return parseArrayTail(header, count, depth, tape, ti, si, n);
                    }
                }
                int tapeSafe = tape.length - 3;
                if (Integer.compareUnsigned(ti, tapeSafe) > 0) {
                    tape = growTape(tape, idx[si]);
                    tapeSafe = tape.length - 3;
                }
                int idxSafe = idxLimit - 3;

                // Call-free inner fast loop (zero 13-arg static wrapper, compact inlineable 1-word SWAR number).
                while (si <= idxSafe && ti <= tapeSafe) {
                    int valPos = idx[si];
                    byte vb = d[valPos];
                    int sepPos;
                    long valWord;
                    int advance;

                    if (vb == '"') {
                        int vCloseWord = idx[si + 1];
                        if (vCloseWord < 0) break;
                        int vLen = vCloseWord - valPos - 1;
                        if (Integer.compareUnsigned(vLen, this.effectiveMaxStringLen) > 0) return -1;
                        valWord = packRangeClean(TAG_STRING_CLEAN, valPos + 1, vLen);
                        sepPos = idx[si + 2];
                        advance = 3;
                    } else if ((vb >= '0' && vb <= '9') || vb == '-') {
                        int numRes = this.fastStrictNumber
                                ? scanNumberFast1Word(d, valPos, vb, safeEnd)
                                : Integer.MIN_VALUE;
                        if (numRes == Integer.MIN_VALUE || (numRes < 0 && this.compactLayout)) break;
                        if (numRes < 0) this.allCanonical = false;
                        valWord = numRes >= 0
                                ? packRangeClean(TAG_NUMBER_CANON, valPos, numRes - valPos)
                                : packRangeClean(TAG_NUMBER, valPos, (~numRes) - valPos);
                        sepPos = idx[si + 1];
                        advance = 2;
                    } else if (vb == 't') {
                        if (valPos + 4 > safeEnd
                                || VectorStrictValidateKernel.loadInt(d, valPos) != VectorStrictValidateKernel.TRUE_INT
                                || (valPos + 4 < safeEnd && !isTokenTerminator(d[valPos + 4]))) {
                            return -1;
                        }
                        valWord = (long) TAG_TRUE << 60;
                        sepPos = idx[si + 1];
                        advance = 2;
                    } else if (vb == 'f') {
                        if (valPos + 5 > safeEnd
                                || VectorStrictValidateKernel.loadInt(d, valPos + 1) != VectorStrictValidateKernel.ALSE_INT
                                || (valPos + 5 < safeEnd && !isTokenTerminator(d[valPos + 5]))) {
                            return -1;
                        }
                        valWord = (long) TAG_FALSE << 60;
                        sepPos = idx[si + 1];
                        advance = 2;
                    } else if (vb == 'n') {
                        if (valPos + 4 > safeEnd
                                || VectorStrictValidateKernel.loadInt(d, valPos) != VectorStrictValidateKernel.NULL_INT
                                || (valPos + 4 < safeEnd && !isTokenTerminator(d[valPos + 4]))) {
                            return -1;
                        }
                        valWord = (long) TAG_NULL << 60;
                        sepPos = idx[si + 1];
                        advance = 2;
                    } else if (vb == '{') {
                        if (!canNest) return -1;
                        if (d[idx[si + 1]] != '}') break;
                        valWord = packContainer(TAG_OBJECT, 0, ti + 1);
                        sepPos = idx[si + 2];
                        advance = 3;
                    } else if (vb == '[') {
                        if (!canNest) return -1;
                        if (d[idx[si + 1]] != ']') break;
                        valWord = packContainer(TAG_ARRAY, 0, ti + 1);
                        sepPos = idx[si + 2];
                        advance = 3;
                    } else {
                        return -1;
                    }

                    tape[ti++] = valWord;
                    si += advance;
                    count++;
                    byte sep = d[sepPos];
                    if (sep == ',') continue;
                    if (sep != ']') return -1;
                    tape[header] = packContainer(TAG_ARRAY, count, ti);
                    this.tape = tape;
                    this.ti = ti;
                    this.si = si;
                    this.idxCount = idxLimit;
                    return sepPos + 1;
                }

                if (si > idxSafe || ti > tapeSafe) continue;

                // Slow single element: escaped string, non-empty nested container, or slow/dirty number.
                int valPos = idx[si];
                byte vb = d[valPos];
                int sepPos;
                if (vb == '"') {
                    long w = emitEscapedStringWord(d, valPos, idx[si + 1], ti, false);
                    if (w < 0L) return -1;
                    tape[ti++] = w;
                    sepPos = idx[si + 2];
                    si += 3;
                } else if (vb == '{' || vb == '[') {
                    if (!canNest) return -1;
                    boolean isObj = vb == '{';
                    this.tape = tape;
                    this.ti = ti;
                    this.si = si + 1;
                    this.idxCount = idxLimit;
                    int r = isObj ? parseObject(depth + 1) : parseArray(depth + 1);
                    if (r < 0) return -1;
                    tape = this.tape;
                    ti = this.ti;
                    si = this.si;
                    idxLimit = Math.min(this.idxCount, idx.length);
                    if (si >= idxLimit) {
                        int n = refillKeep(si, idxLimit, 1);
                        if (n <= 0) return -1;
                        idxLimit = Math.min(n, idx.length);
                        si = 0;
                    }
                    sepPos = idx[si++];
                } else {
                    this.tape = tape;
                    this.ti = ti;
                    if (emitNonStringScalarSlow(valPos, vb) < 0) return -1;
                    tape = this.tape;
                    ti = this.ti;
                    sepPos = idx[si + 1];
                    si += 2;
                }
                count++;
                byte sep = d[sepPos];
                if (sep == ',') continue;
                if (sep != ']') return -1;
                tape[header] = packContainer(TAG_ARRAY, count, ti);
                this.tape = tape;
                this.ti = ti;
                this.si = si;
                this.idxCount = idxLimit;
                return sepPos + 1;
            }
        }

        private int parseArrayTail(int header, int count, int depth,
                                   long[] tape, int ti, int si, int idxCount) {
            if (idxCount <= 0) return -1;
            final byte[] d = this.d;
            final int[] idx = this.idx;
            while (true) {
                if (si >= idxCount) return -1;
                int valPos = idx[si++];
                byte vb = d[valPos];
                if (ti + 3 > tape.length) tape = growTape(tape, valPos);
                if (vb == '"') {
                    if (si >= idxCount) return -1;
                    int vCloseWord = idx[si++];
                    if (vCloseWord >= 0) {
                        int vLen = vCloseWord - valPos - 1;
                        if (Integer.compareUnsigned(vLen, this.effectiveMaxStringLen) > 0) return -1;
                        tape[ti++] = packRange(TAG_STRING_CLEAN, valPos + 1, vLen);
                    } else {
                        long w = emitEscapedStringWord(d, valPos, vCloseWord, ti, false);
                        if (w < 0L) return -1;
                        tape[ti++] = w;
                    }
                } else if (vb == '{' || vb == '[') {
                    if (depth >= this.effectiveMaxDepth) return -1;
                    boolean isObj = vb == '{';
                    if (si < idxCount && d[idx[si]] == (isObj ? '}' : ']')) {
                        si++;
                        int h = ti++;
                        tape[h] = packContainer(isObj ? TAG_OBJECT : TAG_ARRAY, 0, ti);
                    } else {
                        this.tape = tape;
                        this.ti = ti;
                        this.si = si;
                        this.idxCount = idxCount;
                        int r = isObj ? parseObject(depth + 1) : parseArray(depth + 1);
                        if (r < 0) return -1;
                        tape = this.tape;
                        ti = this.ti;
                        si = this.si;
                        idxCount = this.idxCount;
                    }
                } else {
                    this.tape = tape;
                    this.ti = ti;
                    if (emitNonStringScalarSlow(valPos, vb) < 0) return -1;
                    tape = this.tape;
                    ti = this.ti;
                }
                count++;
                if (si >= idxCount) return -1;
                int sepPos = idx[si++];
                byte sep = d[sepPos];
                if (sep == ',') continue;
                if (sep != ']') return -1;
                tape[header] = packContainer(TAG_ARRAY, count, ti);
                this.tape = tape;
                this.ti = ti;
                this.si = si;
                this.idxCount = idxCount;
                return sepPos + 1;
            }
        }

        private JsonTapeParseKernel.Result parseRootPrimitive(int rootPos, byte rb) {
            final byte[] d = this.d;
            int si = this.si;
            int idxCount = this.idxCount;
            int rootEnd;
            if (rb == '"') {
                if (si >= idxCount) {
                    idxCount = refillKeep(si, idxCount, 1);
                    if (idxCount <= 0) return null;
                    si = 0;
                }
                int closeWord = idx[si++];
                if (closeWord >= 0) {
                    int len = closeWord - rootPos - 1;
                    if (Integer.compareUnsigned(len, this.effectiveMaxStringLen) > 0) return null;
                    tape[ti++] = packRange(TAG_STRING_CLEAN, rootPos + 1, len);
                    rootEnd = closeWord + 1;
                } else {
                    long w = emitEscapedStringWord(d, rootPos, closeWord, ti, false);
                    if (w < 0L) return null;
                    tape[ti++] = w;
                    rootEnd = (closeWord & 0x7FFF_FFFF) + 1;
                }
            } else {
                rootEnd = emitNonStringScalarSlow(rootPos, rb);
                if (rootEnd < 0) return null;
            }
            if (!verifyEof(si, idxCount)) return null;
            return new JsonTapeParseKernel.Result(tape, ti, rootEnd,
                    compactLayout, dirtyTokens, dirtyCount, allCanonical, false);
        }

        /**
         * Compact inlineable 1-word SWAR number fast path (<= 8 int digits, optional
         * '.' + <= 7 frac digits, pre-loaded {@code b == d[start]}).
         */
        private static int scanNumberFast1Word(byte[] d, int start, byte b, int end) {
            if (start + 10 > end) return Integer.MIN_VALUE;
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
                long nonDigit = nonDigitMask(w);
                if (nonDigit == 0L) return Integer.MIN_VALUE;
                int shift = Long.numberOfTrailingZeros(nonDigit) & ~7;
                p += shift >>> 3;
                next = (byte) (w >>> shift);
            } else {
                return Integer.MIN_VALUE;
            }
            if (next == ',' || next == '}' || next == ']' || next <= ' ') {
                return p;
            }
            if (next == '.') {
                int intDigits = p - intStart;
                int fracStart = p + 1;
                if (fracStart + 8 > end) return Integer.MIN_VALUE;
                long w = VectorStrictValidateKernel.loadLong(d, fracStart);
                long nonDigit = nonDigitMask(w);
                if (nonDigit == 0L) return Integer.MIN_VALUE;
                int shift = Long.numberOfTrailingZeros(nonDigit) & ~7;
                int fracDigits = shift >>> 3;
                if (fracDigits == 0) return Integer.MIN_VALUE;
                p = fracStart + fracDigits;
                next = (byte) (w >>> shift);
                if (next == ',' || next == '}' || next == ']' || next <= ' ') {
                    byte lastFrac = (byte) (w >>> (shift - 8));
                    if (lastFrac == '0' || intDigits > 7) return ~p;
                    return p;
                }
            }
            return Integer.MIN_VALUE;
        }

        private int emitNonStringScalarSlow(int pos, byte vb) {
            final byte[] d = this.d;
            final int end = this.end;
            if ((vb >= '0' && vb <= '9') || vb == '-') {
                int numRes = scanStrictNumberSlow(pos, ti);
                if (numRes == -1) return -1;
                int numTag = numRes >= 0 ? TAG_NUMBER_CANON : TAG_NUMBER;
                int numEnd = numRes >= 0 ? numRes : ~numRes;
                if (numEnd < end && !isTokenTerminator(d[numEnd])) return -1;
                tape[ti++] = packRange(numTag, pos, numEnd - pos);
                return numEnd;
            }
            if (vb == 't') {
                if (pos + 4 <= end
                        && VectorStrictValidateKernel.loadInt(d, pos) == VectorStrictValidateKernel.TRUE_INT
                        && (pos + 4 == end || isTokenTerminator(d[pos + 4]))) {
                    tape[ti++] = (long) TAG_TRUE << 60;
                    return pos + 4;
                }
                return -1;
            }
            if (vb == 'f') {
                if (pos + 5 <= end
                        && VectorStrictValidateKernel.loadInt(d, pos + 1) == VectorStrictValidateKernel.ALSE_INT
                        && (pos + 5 == end || isTokenTerminator(d[pos + 5]))) {
                    tape[ti++] = (long) TAG_FALSE << 60;
                    return pos + 5;
                }
                return -1;
            }
            if (vb == 'n') {
                if (pos + 4 <= end
                        && VectorStrictValidateKernel.loadInt(d, pos) == VectorStrictValidateKernel.NULL_INT
                        && (pos + 4 == end || isTokenTerminator(d[pos + 4]))) {
                    tape[ti++] = (long) TAG_NULL << 60;
                    return pos + 4;
                }
                return -1;
            }
            return -1;
        }

        private static boolean isTokenTerminator(byte b) {
            return b <= ' ' || b == ',' || b == '}' || b == ']';
        }

        private int scanStrictNumberSlow(int start, int numTapeIdx) {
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
                allCanonical = false;
                if (compactLayout) markDirty(numTapeIdx, false);
                return ~p;
            }
            return p;
        }

        /**
         * SWAR-accelerated escape validator over {@code [start, close)}.
         *
         * @return {@code 1} when valid and all escapes are canonical
         *         ({@code \"}, {@code \\}, {@code \b}, {@code \f}, {@code \n},
         *         {@code \r}, {@code \t}), {@code 0} when valid with at least
         *         one {@code \/} or Unicode {@code \u005CuXXXX} escape, or {@code -1} when invalid
         */
        private static int validateEscapes(byte[] d, int start, int close) {
            Objects.checkFromToIndex(start, close, d.length);
            int p = start;
            boolean canonical = true;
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
                if (p + 1 >= close) return -1;
                byte esc = d[p + 1];
                switch (esc) {
                    case '"', '\\', 'b', 'f', 'n', 'r', 't' -> p += 2;
                    case '/' -> {
                        canonical = false;
                        p += 2;
                    }
                    case 'u' -> {
                        canonical = false;
                        if (p + 6 > close) return -1;
                        int code = hex4(d, p + 2);
                        if (code < 0) return -1;
                        if (code >= 0xD800 && code <= 0xDBFF) {
                            if (p + 12 > close || d[p + 6] != '\\' || d[p + 7] != 'u') return -1;
                            int low = hex4(d, p + 8);
                            if (low < 0xDC00 || low > 0xDFFF) return -1;
                            p += 12;
                        } else if (code >= 0xDC00 && code <= 0xDFFF) {
                            return -1;
                        } else {
                            p += 6;
                        }
                    }
                    default -> { return -1; }
                }
            }
            return canonical ? 1 : 0;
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

    private static long packRange(int tag, int start, int len) {
        return ((long) tag << 60) | (((long) start & MASK_31) << 29) | (len & MASK_29);
    }

    /** Precondition: {@code start >= 0} and {@code 0 <= len <= MASK_29} (verified by caller). */
    private static long packRangeClean(int tag, int start, int len) {
        return ((long) tag << 60) | ((long) start << 29) | len;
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
