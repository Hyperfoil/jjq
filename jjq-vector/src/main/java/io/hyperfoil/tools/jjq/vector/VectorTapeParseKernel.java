package io.hyperfoil.tools.jjq.vector;

import io.hyperfoil.tools.jjq.value.JsonTapeParseKernel;
import jdk.incubator.vector.ByteVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

import java.util.Arrays;

/**
 * Vector API SIMD tape builder for {@code JqDocument} (issue #218 Phase 3).
 *
 * <p>Proves entire 64-byte blocks of compact string-only KV runs in pure
 * bitmask algebra (identical five conditions to
 * {@link VectorStrictValidateKernel}) and emits {@code long[]} tape words
 * directly from the {@code quotes} bitmask via {@code tzcnt} with a single
 * capacity check per block — skipping per-string SWAR setup, separator
 * dispatch, and fusing UTF-8 validation into the same pass.</p>
 *
 * <p>A four-block head probe ({@link #compactStringHead}) gates engagement:
 * pretty-printed, escape-bearing, non-ASCII, dense-nested, literal-dense,
 * numeric-heavy, and flat-array heads decline upfront so scalar
 * {@code TapeParser} serves them with zero regression. Any escape,
 * non-ASCII byte, or malformed construct encountered later also declines
 * cleanly with {@code null}, guaranteeing identical results and errors by
 * construction.</p>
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
    private static final int TAG_NUMBER = 5;
    private static final int TAG_OBJECT = 6;
    private static final int TAG_ARRAY = 7;

    private static final long MASK_30 = (1L << 30) - 1;
    private static final long MASK_29 = (1L << 29) - 1;
    private static final long MASK_31 = (1L << 31) - 1;

    private static VectorSpecies<Byte> blockSpecies() {
        VectorSpecies<Byte> preferred = VectorSupport.preferredSpecies();
        return preferred.length() <= 64 ? preferred : ByteVector.SPECIES_64;
    }

    @Override
    public boolean isEnabled() {
        return VectorKernels.isSupported();
    }

    @Override
    public Result parse(byte[] bytes, int start, int end, int maxDepth) {
        if (!compactStringHead(bytes, start, end)) return null;
        return new Builder(bytes, start, end, maxDepth).parse();
    }

    /**
     * Four-block engagement probe: returns true only when at least four full
     * blocks exist and the head looks like compact pure-ASCII string-valued
     * objects (no backslashes, no whitespace/control/non-ASCII outside
     * strings, at least one {@code '{'}, fewer than 8 container opens, fewer
     * than 3 boolean/null starters, and fewer than 8 outside digits).
     */
    static boolean compactStringHead(byte[] d, int start, int end) {
        int q = start;
        int blocks = 0;
        int openCount = 0;
        int litCount = 0;
        int numCount = 0;
        boolean hasObject = false;
        boolean inStr = false;
        while (q + STEP <= end && blocks < 4) {
            ByteVector v = ByteVector.fromArray(SPECIES, d, q);
            if (v.compare(VectorOperators.EQ, (byte) '\\')
                    .or(v.compare(VectorOperators.LT, (byte) 0))
                    .toLong() != 0) {
                return false; // escape-bearing or non-ASCII head
            }
            long quotes = v.compare(VectorOperators.EQ, (byte) '"').toLong();
            long inStrM = prefixXor(quotes);
            if (inStr) inStrM ^= BLOCK_MASK;
            long outside = ~inStrM & BLOCK_MASK;
            long low = v.compare(VectorOperators.LT, (byte) 0x21).toLong();
            if ((low & outside) != 0) {
                return false;
            }
            long objOpens = v.compare(VectorOperators.EQ, (byte) '{').toLong() & outside;
            if (objOpens != 0) hasObject = true;
            long arrOpens = v.compare(VectorOperators.EQ, (byte) '[').toLong() & outside;
            openCount += Long.bitCount(objOpens | arrOpens);
            long lits = v.compare(VectorOperators.EQ, (byte) 't')
                    .or(v.compare(VectorOperators.EQ, (byte) 'f'))
                    .or(v.compare(VectorOperators.EQ, (byte) 'n'))
                    .toLong() & outside;
            litCount += Long.bitCount(lits);
            long nums = v.compare(VectorOperators.GE, (byte) '0')
                    .and(v.compare(VectorOperators.LE, (byte) '9'))
                    .toLong() & outside;
            numCount += Long.bitCount(nums);
            inStr ^= (Long.bitCount(quotes) & 1) != 0;
            q += STEP;
            blocks++;
        }
        return blocks >= 4 && hasObject && openCount < 8 && litCount < 3 && numCount < 8;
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
        int p;
        long[] tape;
        int ti;

        Builder(byte[] d, int start, int end, int maxDepth) {
            this.d = d;
            this.baseOffset = start;
            this.p = start;
            this.end = end;
            this.maxDepth = maxDepth;
            this.tape = new long[Math.max(16, (end - start) >>> 4)];
            this.ti = 0;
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
            if (skipWs(d, p, end) != end) return null;
            return new Result(tape, ti);
        }

        /**
         * Vector clean-ASCII string scan: returns closing quote offset, or -1
         * on backslash, non-ASCII byte, >= 512 MB length, or EOF (declines to
         * scalar TapeParser).
         */
        private int scanCleanAsciiString(int openPos) {
            final byte[] d = this.d;
            final int end = this.end;
            int p = openPos + 1;
            while (p + STEP <= end) {
                ByteVector v = ByteVector.fromArray(SPECIES, d, p);
                long hit = v.compare(VectorOperators.EQ, (byte) '"')
                        .or(v.compare(VectorOperators.EQ, (byte) '\\'))
                        .or(v.compare(VectorOperators.LT, (byte) 0))
                        .toLong();
                if (hit != 0) {
                    int idx = Long.numberOfTrailingZeros(hit);
                    int close = p + idx;
                    if (d[close] == '"' && ((close - openPos - 1) & ~MASK_29) == 0) {
                        return close;
                    }
                    return -1;
                }
                p += STEP;
            }
            while (p < end) {
                byte b = d[p];
                if (b == '"') {
                    return ((p - openPos - 1) & ~MASK_29) == 0 ? p : -1;
                }
                if (b == '\\' || b < 0) return -1;
                p++;
            }
            return -1;
        }

        private int scanStrictNumber(int start) {
            final byte[] d = this.d;
            final int end = this.end;
            int p = start;
            if (d[p] == '-') {
                p++;
                if (p >= end) return -1;
            }
            byte b = d[p];
            if (b == '0') {
                p++;
                if (p < end && d[p] >= '0' && d[p] <= '9') return -1;
            } else if (b >= '1' && b <= '9') {
                p++;
                while (p < end && d[p] >= '0' && d[p] <= '9') p++;
            } else {
                return -1;
            }
            if (p < end && d[p] == '.') {
                p++;
                int f = p;
                while (p < end && d[p] >= '0' && d[p] <= '9') p++;
                if (p == f) return -1;
            }
            if (p < end && (d[p] == 'e' || d[p] == 'E')) {
                p++;
                if (p < end && (d[p] == '+' || d[p] == '-')) p++;
                int e = p;
                while (p < end && d[p] >= '0' && d[p] <= '9') p++;
                if (p == e) return -1;
            }
            return ((p - start) & ~MASK_29) == 0 ? p : -1;
        }

        private boolean parseValue(int depth) {
            final byte[] d = this.d;
            final int end = this.end;
            int p = this.p;
            if (p < end && d[p] <= ' ') p = skipWs(d, p, end);
            if (p >= end) return false;
            byte b = d[p];
            if (b == '{') { this.p = p; return parseObject(depth + 1); }
            if (b == '[') { this.p = p; return parseArray(depth + 1); }
            long[] tape = this.tape;
            int ti = this.ti;
            if (ti >= tape.length) tape = grow(tape, p);
            if (b == '"') {
                int close = scanCleanAsciiString(p);
                if (close < 0) return false;
                tape[ti++] = packRange(TAG_STRING_CLEAN, p + 1, close - p - 1);
                p = close + 1;
            } else if ((b >= '0' && b <= '9') || b == '-') {
                int numEnd = scanStrictNumber(p);
                if (numEnd < 0) return false;
                tape[ti++] = packRange(TAG_NUMBER, p, numEnd - p);
                p = numEnd;
            } else if (b == 't' && p + 4 <= end
                    && d[p + 1] == 'r' && d[p + 2] == 'u' && d[p + 3] == 'e') {
                tape[ti++] = (long) TAG_TRUE << 60;
                p += 4;
            } else if (b == 'f' && p + 5 <= end
                    && d[p + 1] == 'a' && d[p + 2] == 'l' && d[p + 3] == 's' && d[p + 4] == 'e') {
                tape[ti++] = (long) TAG_FALSE << 60;
                p += 5;
            } else if (b == 'n' && p + 4 <= end
                    && d[p + 1] == 'u' && d[p + 2] == 'l' && d[p + 3] == 'l') {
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
            if (p < end && d[p] <= ' ') p = skipWs(d, p, end);
            if (p >= end) return false;
            if (d[p] == '}') {
                tape[headerIdx] = packContainer(TAG_OBJECT, 0, ti);
                this.p = p + 1;
                this.ti = ti;
                return true;
            }
            int count = 0;
            while (true) {
                // === SIMD STRING KV-RUN TAPE EMITTER ===
                // Kept lean (4 carries, no clean-close branching) to avoid
                // register spills inside the 64-byte hot loop.
                if (p > 0 && d[p - 1] == ',' && d[p] == '"' && p + STEP <= end) {
                    boolean inStr = false, prevCloseQ = false, prevDelim = true, expColon = true;
                    int curOpen = -1;
                    int fp = p;

                    while (fp + STEP <= end) {
                        ByteVector v = ByteVector.fromArray(SPECIES, d, fp);
                        long stop = v.compare(VectorOperators.LT, (byte) 0)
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
                        if (inStr && q != 0) {
                            int c = Long.numberOfTrailingZeros(q);
                            q &= q - 1;
                            int s = curOpen + 1;
                            int len = (fp + c) - s;
                            if ((len & ~MASK_29) != 0) return false;
                            tape[ti++] = packRange(TAG_STRING_CLEAN, s, len);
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
                            int close = scanCleanAsciiString(curOpen);
                            if (close < 0) return false;
                            if (ti >= tape.length) tape = grow(tape, close);
                            tape[ti++] = packRange(TAG_STRING_CLEAN, curOpen + 1, close - curOpen - 1);
                            p = close + 1;
                            prevCloseQ = true;
                        }
                        if (prevCloseQ) {
                            if (expColon) {
                                if (p < end && d[p] <= ' ') p = skipWs(d, p, end);
                                if (p >= end || d[p] != ':') return false;
                                p++;
                                // Fall through to parse the value below.
                            } else {
                                count++; // value string just closed
                                if (p < end && d[p] <= ' ') p = skipWs(d, p, end);
                                if (p >= end) return false;
                                if (d[p] == '}') {
                                    tape[headerIdx] = packContainer(TAG_OBJECT, count, ti);
                                    this.p = p + 1;
                                    this.ti = ti;
                                    return true;
                                }
                                if (d[p] != ',') return false;
                                p++;
                                if (p < end && d[p] <= ' ') p = skipWs(d, p, end);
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
                        if (p < end && d[p] <= ' ') p = skipWs(d, p, end);
                        if (p >= end) return false;
                        if (d[p] == '}') {
                            tape[headerIdx] = packContainer(TAG_OBJECT, count, ti);
                            this.p = p + 1;
                            this.ti = ti;
                            return true;
                        }
                        if (d[p] != ',') return false;
                        p++;
                        if (p < end && d[p] <= ' ') p = skipWs(d, p, end);
                        continue;
                    }
                }

                // === GENERAL PATH ===
                if (p < end && d[p] <= ' ') p = skipWs(d, p, end);
                if (p >= end || d[p] != '"') return false;
                int kClose = scanCleanAsciiString(p);
                if (kClose < 0) return false;
                if (ti + 2 > tape.length) tape = grow(tape, p);
                tape[ti++] = packRange(TAG_STRING_CLEAN, p + 1, kClose - p - 1);
                p = kClose + 1;
                if (p < end && d[p] <= ' ') p = skipWs(d, p, end);
                if (p >= end || d[p] != ':') return false;
                p++;
                if (p < end && d[p] <= ' ') p = skipWs(d, p, end);
                if (p >= end) return false;
                byte vb = d[p];
                if (vb == '"') {
                    int vClose = scanCleanAsciiString(p);
                    if (vClose < 0) return false;
                    tape[ti++] = packRange(TAG_STRING_CLEAN, p + 1, vClose - p - 1);
                    p = vClose + 1;
                } else if ((vb >= '0' && vb <= '9') || vb == '-') {
                    int numEnd = scanStrictNumber(p);
                    if (numEnd < 0) return false;
                    tape[ti++] = packRange(TAG_NUMBER, p, numEnd - p);
                    p = numEnd;
                } else {
                    this.p = p;
                    this.ti = ti;
                    if (!parseValue(depth)) return false;
                    p = this.p;
                    ti = this.ti;
                    tape = this.tape;
                }
                count++;
                if (p < end && d[p] <= ' ') p = skipWs(d, p, end);
                if (p >= end) return false;
                byte sep = d[p];
                if (sep == '}') {
                    tape[headerIdx] = packContainer(TAG_OBJECT, count, ti);
                    this.p = p + 1;
                    this.ti = ti;
                    return true;
                }
                if (sep != ',') return false;
                p++;
                if (p < end && d[p] <= ' ') p = skipWs(d, p, end);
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
            if (p < end && d[p] <= ' ') p = skipWs(d, p, end);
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
                if (p < end && d[p] <= ' ') p = skipWs(d, p, end);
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
                if (p < end && d[p] <= ' ') p = skipWs(d, p, end);
                if (p >= end || d[p] == ']') return false;
            }
        }
    }
}
