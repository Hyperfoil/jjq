package io.hyperfoil.tools.jjq.vector;

import io.hyperfoil.tools.jjq.value.JsonStrictValidateKernel;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.ParseOptions;
import io.hyperfoil.tools.jjq.value.Utf8;
import jdk.incubator.vector.ByteVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/**
 * Vector API whole-document strict JSON validator (issue #211 Phase 4
 * follow-up).
 *
 * <p>Two complementary mechanisms:</p>
 *
 * <p><b>Layer 1 — unified KV-run fast path</b> ({@link #validateObject}):
 * when an object's interior is compact (no whitespace between tokens)
 * and every value is a string, integer, or decimal, entire 64-byte
 * blocks are proven valid in pure bitmask algebra — no per-token loop,
 * no branches per value. String-only blocks use the original five
 * conditions; numeric values add value-shape conditions (alphabet,
 * sign-at-start, dot-after-digit, digit-after-dot, no leading zeros,
 * one dot per value via a per-dot walk). The conditions are pinned by
 * the KV cycle from both directions: after every comma comes a key
 * open, after every colon a value start, digit-run ends and value
 * closes are followed by separators, and colons/commas alternate. A
 * passing block costs ~15 cycles (versus ~280 for the general walk's
 * per-token work); on the 14 MB production fixture, 96.7% of blocks
 * qualify, and compact numeric telemetry (previously 0% coverage)
 * now engages too. Any block containing a nested container, boolean,
 * null, whitespace, backslash or non-ASCII byte stops the run at the
 * exact boundary state — or, when the first violating byte is the
 * object's closing brace with a completed value before it, closes the
 * object inline (the clean-close path, which lets sub-block-length
 * objects like the ~73-byte entries of numbers-1mb prove in a single
 * masked window).</p>
 *
 * <p><b>Layer 2 — general fallback</b>: the standard recursive walk
 * with vector string scanning (one 64-byte vector load per string
 * instead of the scalar SWAR's 8-byte steps) for everything the fast
 * path declines.</p>
 *
 * <p><b>Engage gate</b>: a four-block compactness probe runs before
 * any walking. Pretty-printed, escape-bearing and non-ASCII-headed
 * documents — shapes where the fast path cannot engage and the
 * general walk has no edge over the caller's — decline upfront so
 * the caller's own walk serves them unchanged.</p>
 *
 * <p><b>UTF-8 responsibility</b>: the kernel runs BEFORE the caller's
 * UTF-8 pre-pass and its {@code true} implies the range is valid
 * UTF-8. Fast-path blocks prove pure ASCII (condition 1); the general
 * path validates the exact byte range of any string containing high
 * bytes via the public {@link Utf8#validate} at its close quote — so
 * compact input is proven grammar-and-UTF-8 in a single pass over the
 * bytes, and pure-ASCII documents never pay a UTF-8 pass at all.</p>
 *
 * <p>The kernel only positively validates; every rejection or decline
 * returns {@code false} so the caller's scalar walk produces the
 * definitive answer and error. Acceptance divergence from the scalar
 * walk is impossible by construction: the fast path proves blocks with
 * exact bitmask equalities, and the general path mirrors the walk's
 * grammar check-for-check.</p>
 */
public final class VectorStrictValidateKernel implements JsonStrictValidateKernel {

    // Block algebra packs one lane per bit into a long, so the block
    // species is capped at 64 lanes: on a future wider platform the
    // preferred species would silently truncate in Mask.toLong().
    private static final VectorSpecies<Byte> SPECIES = blockSpecies();
    private static final int STEP = SPECIES.length();
    private static final long BLOCK_MASK = STEP >= 64 ? -1L : ((1L << STEP) - 1);
    private static final long TOP_BIT = 1L << (STEP - 1);

    private static VectorSpecies<Byte> blockSpecies() {
        VectorSpecies<Byte> preferred = VectorSupport.preferredSpecies();
        return preferred.length() <= 64 ? preferred : ByteVector.SPECIES_512;
    }

    @Override
    public boolean isEnabled() {
        return VectorKernels.isSupported();
    }

    @Override
    public boolean validate(byte[] d, int start, int end, int maxDepth) {
        ParseOptions defaults = ParseOptions.defaults();
        return validate(d, start, end, maxDepth,
                defaults.maxNumberLength(),
                defaults.maxNumberScale(),
                defaults.maxStringLength(),
                defaults.maxKeyLength());
    }

    @Override
    public boolean validate(byte[] d, int start, int end, int maxDepth,
                            int maxNumberLength, int maxNumberScale) {
        ParseOptions defaults = ParseOptions.defaults();
        return validate(d, start, end, maxDepth,
                maxNumberLength, maxNumberScale,
                defaults.maxStringLength(),
                defaults.maxKeyLength());
    }

    static final int ROUTE_DECLINE = 0;
    static final int ROUTE_COMPACT_KV = 1;
    static final int ROUTE_SIMD_STRUCTURAL = 2;

    @Override
    public boolean validate(byte[] d, int start, int end, int maxDepth,
                            int maxNumberLength, int maxNumberScale,
                            int maxStringLength, int maxKeyLength) {
        int route = probeHead(d, start, end);
        if (route == ROUTE_DECLINE) return false;
        if (route == ROUTE_SIMD_STRUCTURAL) {
            return SimdStructuralValidator.validate(d, start, end, maxDepth,
                    maxNumberLength, maxNumberScale, maxStringLength, maxKeyLength);
        }
        int p = validateValue(d, start, end, 0, maxDepth,
                maxNumberLength, maxNumberScale, maxStringLength, maxKeyLength);
        return p >= 0 && skipWs(d, p, end) == end;
    }

    @Override
    public boolean validateCanonical(byte[] d, int start, int end, int maxDepth,
                                     int maxNumberLength, int maxNumberScale,
                                     int maxStringLength, int maxKeyLength) {
        return SimdStructuralValidator.validateCanonical(d, start, end, maxDepth,
                maxNumberLength, maxNumberScale, maxStringLength, maxKeyLength);
    }

    /**
     * Three-way dispatch probe over the first four vector blocks:
     * <ul>
     *   <li>{@link #ROUTE_COMPACT_KV}: pure compact ASCII, literal-free object heads
     *       (or short compact documents below 4 blocks) served by the zero-token
     *       KV-run fast path.</li>
     *   <li>{@link #ROUTE_SIMD_STRUCTURAL}: pretty-printed, {@code jsonb::text}-spaced,
     *       escaped, UTF-8, dense-container, literal-bearing, or flat-array documents of
     *       at least {@link SimdStructuralValidator#MIN_BYTES} bytes, served by the
     *       two-stage L1-chunked SIMD structural + fused-UTF-8 validator.</li>
     *   <li>{@link #ROUTE_DECLINE}: non-compact documents below
     *       {@link SimdStructuralValidator#MIN_BYTES} bytes where the scalar walk
     *       avoids Stage-1 setup overhead.</li>
     * </ul>
     */
    static int probeHead(byte[] d, int start, int end) {
        int q = start;
        int blocks = 0;
        int openCount = 0;
        int litCount = 0;
        boolean hasObject = false;
        boolean hasNonAscii = false;
        boolean inStr = false;
        boolean compact = true;
        while (q + STEP <= end && blocks < 4) {
            ByteVector v = ByteVector.fromArray(SPECIES, d, q);
            if (v.compare(VectorOperators.EQ, (byte) '\\').toLong() != 0) {
                compact = false;
                break;
            }
            if (v.compare(VectorOperators.LT, (byte) 0).toLong() != 0) {
                hasNonAscii = true;
            }
            long quotes = v.compare(VectorOperators.EQ, (byte) '"').toLong();
            long inStrM = prefixXor(quotes);
            if (inStr) inStrM ^= BLOCK_MASK;
            long outside = ~inStrM & BLOCK_MASK;
            long low = v.compare(VectorOperators.LT, (byte) 0x21).toLong();
            if ((low & outside) != 0) {
                compact = false;
                break;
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
            inStr ^= (Long.bitCount(quotes) & 1) != 0;
            q += STEP;
            blocks++;
        }
        if (compact) {
            if (blocks < 4) return ROUTE_COMPACT_KV;
            if (openCount < 8 && (!hasObject || litCount < 3)) {
                if ((!hasObject || hasNonAscii || litCount > 0)
                        && (end - start) >= SimdStructuralValidator.MIN_BYTES) {
                    return ROUTE_SIMD_STRUCTURAL;
                }
                return ROUTE_COMPACT_KV;
            }
        }
        return (end - start) >= SimdStructuralValidator.MIN_BYTES
                ? ROUTE_SIMD_STRUCTURAL : ROUTE_DECLINE;
    }

    /**
     * True when the document's first blocks look suited to this kernel:
     * pure ASCII, no backslashes anywhere, no whitespace, control or
     * non-ASCII byte outside strings (one signed {@code < 0x21} compare
     * catches all three classes), and — when at least four blocks are
     * inspected — neither dense small containers ({@code openCount >= 8},
     * mean &lt; 32 bytes/container, e.g. {@code nested-1mb}) nor
     * literal-dense objects ({@code hasObject && litCount >= 3}, ~1+
     * {@code true}/{@code false}/{@code null} per block inside objects,
     * e.g. {@code wide-1mb}). Both shapes break every 64-byte KV run and
     * otherwise pay a ~55% failed-gate tax versus the caller's lean walk
     * plus vector string scanner. Flat scalar arrays (no {@code '{'} in
     * the head) never enter {@code validateObject} and keep single-pass
     * UTF-8 validation. Documents shorter than four blocks pass the
     * density checks trivially.
     */
    static boolean compactHead(byte[] d, int start, int end) {
        int q = start;
        int blocks = 0;
        int openCount = 0;
        int litCount = 0;
        boolean hasObject = false;
        boolean inStr = false;
        while (q + STEP <= end && blocks < 4) {
            ByteVector v = ByteVector.fromArray(SPECIES, d, q);
            if (v.compare(VectorOperators.EQ, (byte) '\\').toLong() != 0) {
                return false; // escape-bearing head
            }
            long quotes = v.compare(VectorOperators.EQ, (byte) '"').toLong();
            long inStrM = prefixXor(quotes);
            if (inStr) inStrM ^= BLOCK_MASK;
            long outside = ~inStrM & BLOCK_MASK;
            long low = v.compare(VectorOperators.LT, (byte) 0x21).toLong();
            if ((low & outside) != 0) {
                return false; // whitespace, control or non-ASCII outside strings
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
            inStr ^= (Long.bitCount(quotes) & 1) != 0;
            q += STEP;
            blocks++;
        }
        return blocks < 4 || (openCount < 8 && (!hasObject || litCount < 3));
    }

    // ==================================================================
    // Value dispatch
    // ==================================================================

    private static int validateValue(byte[] d, int p, int end, int level, int maxDepth,
                                     int maxNumberLength, int maxNumberScale,
                                     int maxStringLength, int maxKeyLength) {
        if (p >= end) return -1;
        byte b = d[p];
        switch (b) {
            case '{': return validateObject(d, p, end, level + 1, maxDepth,
                    maxNumberLength, maxNumberScale, maxStringLength, maxKeyLength);
            case '[': return validateArray(d, p, end, level + 1, maxDepth,
                    maxNumberLength, maxNumberScale, maxStringLength, maxKeyLength);
            case '"': return validateString(d, p, end, maxStringLength);
            case 't': return p + 4 <= end && loadInt(d, p) == TRUE_INT ? p + 4 : -1;
            case 'f': return p + 5 <= end && loadInt(d, p + 1) == ALSE_INT ? p + 5 : -1;
            case 'n': return p + 4 <= end && loadInt(d, p) == NULL_INT ? p + 4 : -1;
            default:
                return (b == '-' || (b >= '0' && b <= '9'))
                        ? validateNumber(d, p, end, maxNumberLength, maxNumberScale) : -1;
        }
    }

    // ==================================================================
    // Object validation with KV-run fast path
    // ==================================================================

    private static int validateObject(byte[] d, int p, int end, int level, int maxDepth,
                                      int maxNumberLength, int maxNumberScale,
                                      int maxStringLength, int maxKeyLength) {
        if (level > maxDepth) return -1;
        p++; // consume '{'
        p = skipWs(d, p, end);
        if (p >= end) return -1;
        if (d[p] == '}') return p + 1;
        // Any string/key opening and closing within one STEP-byte block has length <= STEP - 2.
        // When both limits are >= STEP (always true for defaults), only cross-block open strings
        // can exceed limits and intra-block strings need zero extra checks.
        boolean fastStrCheck = (maxKeyLength < 0 || maxKeyLength >= STEP)
                && (maxStringLength < 0 || maxStringLength >= STEP);
        int simdFailUntil = -1;

        while (true) {
            // === KV-RUN FAST PATH ===
            // Gate: only attempt when compact (prev byte ',' and current '"').
            // Fused into this method on purpose: extracting it made the
            // run non-inlinable and cost 15-20% on both fixtures.
            if (fastStrCheck && p >= simdFailUntil && p > 0 && d[p - 1] == ',' && d[p] == '"' && p + STEP <= end) {
                boolean inStr = false, prevCloseQ = false, prevDelim = true, expColon = true;
                int strOpen = -1;
                int fp = p;

                while (fp + STEP <= end) {
                    ByteVector v = ByteVector.fromArray(SPECIES, d, fp);
                    // Break-check and delimiter classes fold at the MASK
                    // level so each class pays one toLong (the mask->long
                    // conversion dominates this loop's profile); commas
                    // derive from delims because ':' and ',' are disjoint
                    // byte classes.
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
                    long commas = delims & ~colons;

                    // Cond 1: pure ASCII, no backslashes (checked above).
                    // Cond 2: only ':' and ',' outside strings.
                    if (delims != outside) break;
                    // Cond 3: every delim immediately follows a closing quote,
                    // and every position after a close is a delim.
                    if ((((closeQ << 1) & BLOCK_MASK) | (prevCloseQ ? 1L : 0L)) != delims) break;
                    // Cond 4: every opening quote immediately follows a delim,
                    // and every position after a delim is an opening quote.
                    if ((((delims << 1) & BLOCK_MASK) | (prevDelim ? 1L : 0L)) != openQ) break;
                    // Cond 5: colons and commas alternate (first delim type
                    // determined by the expectColon carry).
                    long pfx = prefixXor(delims);
                    if (colons != (expColon ? (delims & pfx) : (delims & ~pfx))) break;

                    if (inStr) {
                        int lim = expColon ? maxKeyLength : maxStringLength;
                        if (lim >= 0) {
                            int closeEnd = closeQ != 0
                                    ? fp + Long.numberOfTrailingZeros(closeQ)
                                    : fp + STEP;
                            if (closeEnd - strOpen - 1 > lim) return -1;
                        }
                    }

                    // Block proven — update carries.
                    if (openQ != 0) {
                        // Highest set bit: numberOfLeadingZeros counts
                        // from bit 63 regardless of species width, so the
                        // lane index is 63 - nlz (NOT STEP - 1 - nlz).
                        strOpen = fp + (Long.SIZE - 1 - Long.numberOfLeadingZeros(openQ));
                    }
                    inStr ^= (Long.bitCount(quotes) & 1) != 0;
                    prevCloseQ = (closeQ & TOP_BIT) != 0;
                    prevDelim = (delims & TOP_BIT) != 0;
                    expColon ^= (Long.bitCount(delims) & 1) != 0;
                    fp += STEP;
                }

                if (fp > p) {
                    p = fp;
                    // Transition from the fast path's boundary state to the
                    // general parse. The four exit states map to known
                    // positions in the KV cycle; at most one value still
                    // needs validating before the loop resumes at
                    // "expect key".
                    if (inStr) {
                        // A string is still open: its opening quote is at
                        // strOpen (tracked through the fast-path blocks).
                        p = validateString(d, strOpen, end,
                                expColon ? maxKeyLength : maxStringLength);
                        if (p < 0) return -1;
                        prevCloseQ = true;
                    }
                    if (prevCloseQ) {
                        if (expColon) {
                            // A key string just closed: expect ':'.
                            p = skipWs(d, p, end);
                            if (p >= end || d[p] != ':') return -1;
                            p = skipWs(d, p + 1, end);
                            if (p >= end) return -1;
                            // Fall through to value validation below.
                        } else {
                            // A value string just closed: expect ',' or '}'.
                            p = skipWs(d, p, end);
                            if (p >= end) return -1;
                            if (d[p] == '}') return p + 1;
                            if (d[p] != ',') return -1;
                            p = skipWs(d, p + 1, end);
                            if (p >= end) return -1;
                            continue; // at "expect key"
                        }
                    } else if (prevDelim && !expColon) {
                        // After ':': at "expect value" — fall through.
                    } else {
                        // After ',': at "expect key". (The fourth
                        // combination — no close and no delim at a proven
                        // block's last byte — is unreachable: outside-string
                        // bytes are only ':' and ',', so the last byte is a
                        // close, a delim, or in-string.)
                        continue;
                    }
                    // At "expect value": validate it, then handle ',' or '}'.
                    p = validateValue(d, p, end, level, maxDepth,
                            maxNumberLength, maxNumberScale, maxStringLength, maxKeyLength);
                    if (p < 0) return -1;
                    p = skipWs(d, p, end);
                    if (p >= end) return -1;
                    if (d[p] == '}') return p + 1;
                    if (d[p] != ',') return -1;
                    p = skipWs(d, p + 1, end);
                    if (p >= end) return -1;
                    continue;
                }
                // Fast path did not advance — fall through to general path.
            }

            // === NUMERIC KV-RUN FAST PATH ===
            // Same gate, attempted only when the string run above declined:
            // compact objects with integer or decimal values (and mixed
            // string values — the unified subset conditions generalize).
            // Fresh carries per run: the gate's comma seeds prevComma.
            if (fastStrCheck && p >= simdFailUntil && p > 0 && d[p - 1] == ',' && d[p] == '"' && p + STEP <= end) {
                int runStart = p;
                boolean inStr = false, prevCloseQ = false, prevColon = false;
                boolean prevComma = true; // the gate's comma
                boolean prevNum = false, prevDot = false, prevSign = false;
                boolean prevValStartZero = false;
                boolean expColon = true;
                boolean dotPending = false, delimSinceDot = true;
                boolean numeric = false; // string run until numeric content
                int strOpen = -1, valStart = -1;
                int fp = p;
                // Fast-path blocks hold no exponents, so scale is the fractional
                // digit count (<= token length). When one token-length limit
                // implies the scale limit and a token fits inside one block
                // (STEP <= maxNumberLength), only cross-block tokens can violate
                // limits: track them via valStart and keep the SIMD run unthrottled.
                // Other limit combinations fall back to capping the whole run.
                boolean fastTokenCheck = maxNumberLength >= STEP
                        && (maxNumberScale < 0 || maxNumberScale >= maxNumberLength);
                long segmentLimit = Long.MAX_VALUE;
                if (!fastTokenCheck) {
                    if (maxNumberLength >= 0) segmentLimit = maxNumberLength;
                    if (maxNumberScale >= 0) segmentLimit = Math.min(segmentLimit, maxNumberScale);
                }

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
                    long commas = delims & ~colons;

                    if (!numeric && delims == outside) {
                        // === STRING RUN: the original rigid-cycle
                        // equalities, byte-identical cost (unthrottled by number limits).
                        if ((((closeQ << 1) & BLOCK_MASK) | (prevCloseQ ? 1L : 0L)) != delims) break;
                        if ((((delims << 1) & BLOCK_MASK)
                                | ((prevColon || prevComma) ? 1L : 0L)) != openQ) break;
                        long pfx = prefixXor(delims);
                        if (colons != (expColon ? (delims & pfx) : (delims & ~pfx))) break;
                        if (inStr) {
                            int lim = expColon ? maxKeyLength : maxStringLength;
                            if (lim >= 0) {
                                int closeEnd = closeQ != 0
                                        ? fp + Long.numberOfTrailingZeros(closeQ)
                                        : fp + STEP;
                                if (closeEnd - strOpen - 1 > lim) return -1;
                            }
                        }
                    } else {
                        if (!fastTokenCheck && ((long) fp + STEP - runStart) > segmentLimit) break;
                        // === NUMERIC RUN: unified subset conditions over
                        // string and numeric values. Entered when a block
                        // has non-delim content (digits, sign, dot, or the
                        // object close); once entered, string blocks stay
                        // here too (the conditions generalize).
                        numeric = true;
                        long num = v.compare(VectorOperators.GE, (byte) '0')
                                .and(v.compare(VectorOperators.LE, (byte) '9')).toLong() & outside;
                        long sign = v.compare(VectorOperators.EQ, (byte) '-').toLong() & outside;
                        long dot = v.compare(VectorOperators.EQ, (byte) '.').toLong() & outside;
                        long zeros = num & v.compare(VectorOperators.EQ, (byte) '0').toLong();

                        // U1: outside bytes are only delims, digits, sign,
                        // dot. A '}' as the FIRST violating byte is the
                        // object close (clean-close); anything else declines.
                        long bad = outside & ~(delims | num | sign | dot);
                        boolean closing = false;
                        long vm = BLOCK_MASK;
                        int stopPos = STEP;
                        if (bad != 0) {
                            stopPos = Long.numberOfTrailingZeros(bad);
                            if (d[fp + stopPos] != '}') break;
                            closing = true;
                            vm = (1L << stopPos) - 1;
                        }
                        boolean stopAt0 = closing && stopPos == 0;

                        // U4: colon/comma alternation.
                        long pfx = prefixXor(delims);
                        if ((colons & vm) != ((expColon ? delims & pfx : delims & ~pfx) & vm)) break;

                        // "After X" masks (lane 0 from carries), masked to
                        // the valid prefix.
                        long afterDelim = ((delims << 1) | ((prevColon || prevComma) ? 1L : 0L)) & vm;
                        long afterColon = ((colons << 1) | (prevColon ? 1L : 0L)) & vm;
                        long afterComma = ((commas << 1) | (prevComma ? 1L : 0L)) & vm;
                        long afterClose = ((closeQ << 1) | (prevCloseQ ? 1L : 0L)) & vm;
                        long afterVal = (((num | closeQ) << 1)
                                | ((prevNum || prevCloseQ) ? 1L : 0L)) & vm;
                        long afterNum = ((num << 1) | (prevNum ? 1L : 0L)) & vm;

                        // U2': opens only after delims.
                        if ((openQ & vm & ~afterDelim) != 0) break;
                        // C-comma: after every comma comes a key open.
                        if ((afterComma & ~openQ) != 0) break;
                        // C-colon: after every colon comes a value start.
                        if ((afterColon & ~(num | sign | openQ)) != 0) break;
                        // U3': colons only after key closes.
                        if ((colons & vm & ~afterClose) != 0) break;
                        // U3'': closes are followed by delims (or close).
                        long closeFollow = ((delims >>> 1) & vm)
                                | (closing ? (1L << (stopPos - 1)) : 0L) | (stopAt0 ? 1L : 0L);
                        if ((closeQ & vm & ~closeFollow) != 0) break;
                        if (prevCloseQ && !stopAt0 && (vm & 1L) != 0
                                && ((colons | commas) & 1L) == 0) break;
                        // U5': commas only after completed values.
                        if ((commas & vm & ~afterVal) != 0) break;
                        // numEnd: digit-run ends are followed by commas,
                        // dots (fraction starts), or the close.
                        long numEnds = num & ~(num >>> 1) & vm;
                        long numTerm = (((commas | dot) >>> 1) & vm)
                                | (closing ? (1L << (stopPos - 1)) : 0L) | (stopAt0 ? 1L : 0L);
                        if ((numEnds & ~numTerm) != 0) break;
                        if (prevNum && !stopAt0 && (vm & 1L) != 0
                                && (num & 1L) == 0 && (commas & 1L) == 0 && (dot & 1L) == 0) break;
                        // V2': signs only at value starts.
                        if ((sign & vm & ~afterColon) != 0) break;
                        // V3': dots only after digits.
                        if ((dot & vm & ~afterNum) != 0) break;
                        // V4: dots followed by digits.
                        if ((((dot << 1) & ~num) & vm) != 0) break;
                        if (prevDot && !stopAt0 && (vm & 1L) != 0 && (num & 1L) == 0) break;
                        // V5: no leading zeros at value starts (lane 0 from
                        // prevColon/prevSign when ':' or '-' sat at TOP_BIT).
                        long valStartPos = (((colons | sign) << 1)
                                | ((prevColon || prevSign) ? 1L : 0L)) & vm;
                        if ((zeros & valStartPos & ((num >>> 1) & vm)) != 0) break;
                        if (prevValStartZero && (vm & 1L) != 0 && (num & 1L) != 0) break;
                        // V6: at most one dot per value.
                        if (!dotsUnique(dot & vm, delims & vm, dotPending, delimSinceDot)) break;

                        if (fastTokenCheck && (prevNum || prevDot || prevSign)) {
                            if (valStart < 0) return -1;
                            long validDelims = delims & vm;
                            int tokenEnd = validDelims != 0
                                    ? fp + Long.numberOfTrailingZeros(validDelims)
                                    : (closing ? fp + stopPos : fp + STEP);
                            if (tokenEnd - valStart > maxNumberLength) return -1;
                        }

                        if (inStr) {
                            int lim = expColon ? maxKeyLength : maxStringLength;
                            if (lim >= 0) {
                                long validCloseQ = closeQ & vm;
                                int closeEnd = validCloseQ != 0
                                        ? fp + Long.numberOfTrailingZeros(validCloseQ)
                                        : (closing ? fp + stopPos : fp + STEP);
                                if (closeEnd - strOpen - 1 > lim) return -1;
                            }
                        }

                        if (closing) {
                            // Only a prefix ending at a completed value (after
                            // ':', never after a bare key string) may close.
                            long lastVal = (num | closeQ) & vm;
                            if (stopPos == 0 || lastVal == 0
                                    || Long.highestOneBit(lastVal) != (1L << (stopPos - 1))
                                    || expColon != ((Long.bitCount(delims & vm) & 1) != 0)) {
                                break;
                            }
                            return fp + stopPos + 1;
                        }

                        // Numeric-block carries.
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
                    }

                    // Shared carries (both tiers).
                    if (openQ != 0) {
                        strOpen = fp + (Long.SIZE - 1 - Long.numberOfLeadingZeros(openQ));
                    }
                    if (colons != 0) {
                        valStart = fp + (Long.SIZE - 1 - Long.numberOfLeadingZeros(colons)) + 1;
                    }
                    inStr ^= (Long.bitCount(quotes) & 1) != 0;
                    prevCloseQ = (closeQ & TOP_BIT) != 0;
                    prevColon = (colons & TOP_BIT) != 0;
                    prevComma = (commas & TOP_BIT) != 0;
                    expColon ^= (Long.bitCount(delims) & 1) != 0;
                    fp += STEP;
                }

                if (fp > p) {
                    p = fp;
                    // Exit machine: resume the general parse from the
                    // boundary state. Mid-numeric exits revalidate the
                    // whole value from its start (valStart).
                    boolean declined = false;
                    if (inStr) {
                        p = validateString(d, strOpen, end,
                                expColon ? maxKeyLength : maxStringLength);
                        if (p < 0) return -1;
                        prevCloseQ = true;
                    }
                    if (prevCloseQ) {
                        if (expColon) {
                            // A key string just closed: expect ':'.
                            p = skipWs(d, p, end);
                            if (p >= end || d[p] != ':') return -1;
                            p = skipWs(d, p + 1, end);
                            if (p >= end) return -1;
                            // Fall through to value validation below.
                        } else {
                            // A value string just closed: expect ',' or '}'.
                            p = skipWs(d, p, end);
                            if (p >= end) return -1;
                            if (d[p] == '}') return p + 1;
                            if (d[p] != ',') return -1;
                            p = skipWs(d, p + 1, end);
                            if (p >= end) return -1;
                            continue; // at "expect key"
                        }
                    } else if (prevColon) {
                        // After ':': at "expect value" — fall through.
                    } else if (prevNum || prevDot || prevSign) {
                        // Mid-numeric-value: revalidate from the value
                        // start (covers digits, dots, and signs).
                        if (valStart < 0) return -1;
                        p = validateNumber(d, valStart, end,
                                maxNumberLength, maxNumberScale);
                        if (p < 0) return -1;
                        p = skipWs(d, p, end);
                        if (p >= end) return -1;
                        if (d[p] == '}') return p + 1;
                        if (d[p] != ',') return -1;
                        p = skipWs(d, p + 1, end);
                        if (p >= end) return -1;
                        continue; // at "expect key"
                    } else if (prevComma) {
                        continue; // at "expect key"
                    } else {
                        // Unreachable: U1 restricts outside bytes to
                        // delims, digits, sign and dot, and every class
                        // has an exit state above. Decline defensively —
                        // the general path re-walks from the run start.
                        p = runStart;
                        declined = true;
                    }
                    if (!declined) {
                        // At "expect value": validate it, then handle ',' or '}'.
                        p = validateValue(d, p, end, level, maxDepth,
                            maxNumberLength, maxNumberScale, maxStringLength, maxKeyLength);
                        if (p < 0) return -1;
                        p = skipWs(d, p, end);
                        if (p >= end) return -1;
                        if (d[p] == '}') return p + 1;
                        if (d[p] != ',') return -1;
                        p = skipWs(d, p + 1, end);
                        if (p >= end) return -1;
                        continue;
                    }
                    // Declined: fall through to the general path.
                }
                // Neither KV-run advanced: back off one vector block to avoid
                // re-probing the same breaking construct (e.g. exponent, boolean,
                // nested container, escape) on every subsequent field.
                simdFailUntil = p + STEP;
            }

            // === GENERAL PATH ===
            if (p >= end || d[p] != '"') return -1;
            p = validateString(d, p, end, maxKeyLength);
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end || d[p] != ':') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end) return -1;
            p = validateValue(d, p, end, level, maxDepth,
                    maxNumberLength, maxNumberScale, maxStringLength, maxKeyLength);
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end) return -1;
            byte sep = d[p];
            if (sep == '}') return p + 1;
            if (sep != ',') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end) return -1;
        }
    }

    // ==================================================================
    // Array validation (general path)
    // ==================================================================

    private static int validateArray(byte[] d, int p, int end, int level, int maxDepth,
                                     int maxNumberLength, int maxNumberScale,
                                     int maxStringLength, int maxKeyLength) {
        if (level > maxDepth) return -1;
        p++; // consume '['
        p = skipWs(d, p, end);
        if (p >= end) return -1;
        if (d[p] == ']') return p + 1;
        while (true) {
            p = validateValue(d, p, end, level, maxDepth,
                    maxNumberLength, maxNumberScale, maxStringLength, maxKeyLength);
            if (p < 0) return -1;
            p = skipWs(d, p, end);
            if (p >= end) return -1;
            byte sep = d[p];
            if (sep == ']') return p + 1;
            if (sep != ',') return -1;
            p = skipWs(d, p + 1, end);
            if (p >= end || d[p] == ']') return -1;
        }
    }

    // ==================================================================
    // String validation (vector fast path for clean, scalar for escapes)
    // ==================================================================

    /**
     * Validate a string starting at its opening quote. Clean ASCII
     * strings use one vector load per 64 bytes and return directly at
     * the closing quote. Backslashes AND non-ASCII bytes delegate to
     * the scalar path, which owns escape validation (paired surrogates
     * included) and UTF-8 sequence validation — so the hot loop carries
     * no UTF-8 state (a live sawHigh-style flag here flipped
     * validateObject's inlined block loop into a spilling compilation,
     * a measured 19% bimodal regression).
     *
     * @return the offset past the closing quote, or -1 (invalid grammar,
     *         invalid UTF-8, or unterminated)
     */
    static int validateString(byte[] d, int pos, int end) {
        return validateString(d, pos, end, -1);
    }

    static int validateString(byte[] d, int pos, int end, int maxLen) {
        int contentStart = pos + 1;
        int p = contentStart;
        while (p + STEP <= end) {
            ByteVector v = ByteVector.fromArray(SPECIES, d, p);
            long hit = v.compare(VectorOperators.EQ, (byte) '"')
                    .or(v.compare(VectorOperators.EQ, (byte) '\\'))
                    .or(v.compare(VectorOperators.LT, (byte) 0))
                    .toLong();
            if (hit != 0) {
                int idx = Long.numberOfTrailingZeros(hit);
                int close = p + idx;
                if (d[close] == '"') {
                    return (maxLen >= 0 && close - contentStart > maxLen) ? -1 : close + 1;
                }
                // Backslash or non-ASCII: resume scalar right at the hit offset (no prefix rescan).
                return validateStringScalarFrom(d, contentStart, close, end, maxLen,
                        d[close] == '\\');
            }
            p += STEP;
        }
        while (p < end) {
            byte b = d[p];
            if (b == '"') {
                return (maxLen >= 0 && p - contentStart > maxLen) ? -1 : p + 1;
            }
            if (b == '\\' || b < 0) {
                return validateStringScalarFrom(d, contentStart, p, end, maxLen, b == '\\');
            }
            p++;
        }
        return -1; // unterminated
    }

    /**
     * Scalar string validation with full escape and UTF-8 checking.
     * Mirrors {@code StrictByteValidator.validateStringScalar}'s SWAR
     * stepping (escape validation inline) — keep in sync; the
     * differential fuzz pins agreement against a byte-wise oracle.
     * Non-ASCII sequences validate through the public
     * {@link Utf8#sequenceEnd} (the single source of sequence rules);
     * valid multi-byte content in a compact document therefore accepts
     * without any whole-document UTF-8 pass.
     */
    static int validateStringScalar(byte[] d, int pos, int end) {
        return validateStringScalarFrom(d, pos + 1, pos + 1, end, -1, false);
    }

    private static int validateStringScalarFrom(byte[] d, int contentStart, int p, int end,
                                                int maxLen, boolean hadEscape) {
        while (p + 8 <= end) {
            long word = loadLong(d, p);
            long quoteHits = applyPattern(word, QUOTE_PATTERN);
            long bsHits = applyPattern(word, BACKSLASH_PATTERN);
            long hit = quoteHits | bsHits | (word & HIGH_BYTE_MASK);
            if (hit != 0) {
                p += Long.numberOfTrailingZeros(hit) >>> 3;
                long first = hit & -hit;
                if ((quoteHits & first) != 0) {
                    if (maxLen >= 0 && p - contentStart > maxLen
                            && (!hadEscape || JqValues.decodedUtf8Length(d, contentStart, p) > maxLen)) {
                        return -1;
                    }
                    return p + 1;
                }
                if ((bsHits & first) != 0) {
                    hadEscape = true;
                    p = validateEscape(d, p + 1, end);
                } else {
                    p = Utf8.sequenceEnd(d, p, end);
                }
                if (p < 0) return -1;
                continue;
            }
            p += 8;
        }
        while (p < end) {
            byte b = d[p];
            if (b == '"') {
                if (maxLen >= 0 && p - contentStart > maxLen
                        && (!hadEscape || JqValues.decodedUtf8Length(d, contentStart, p) > maxLen)) {
                    return -1;
                }
                return p + 1;
            }
            if (b == '\\') {
                hadEscape = true;
                p = validateEscape(d, p + 1, end);
            } else if (b < 0) {
                p = Utf8.sequenceEnd(d, p, end);
            } else {
                p++;
                continue;
            }
            if (p < 0) return -1;
        }
        return -1;
    }

    /**
     * Escape validation with surrogate pairing. Mirrors
     * {@code StrictByteValidator.validateEscape} — keep in sync.
     */
    private static int validateEscape(byte[] d, int p, int end) {
        if (p >= end) return -1;
        int e = d[p] & 0xFF;
        switch (e) {
            case '"', '\\', '/', 'b', 'f', 'n', 'r', 't':
                return p + 1;
            case 'u': {
                if (p + 5 > end) return -1;
                for (int i = 1; i <= 4; i++) {
                    if (!isHex(d[p + i] & 0xFF)) return -1;
                }
                int unit = (hexVal(d[p + 1]) << 12) | (hexVal(d[p + 2]) << 8)
                        | (hexVal(d[p + 3]) << 4) | hexVal(d[p + 4]);
                if (unit >= 0xD800 && unit <= 0xDBFF) {
                    if (p + 11 > end || d[p + 5] != '\\' || d[p + 6] != 'u'
                            || !isHex(d[p + 7] & 0xFF) || !isHex(d[p + 8] & 0xFF)
                            || !isHex(d[p + 9] & 0xFF) || !isHex(d[p + 10] & 0xFF)) {
                        return -1;
                    }
                    int low = (hexVal(d[p + 7]) << 12) | (hexVal(d[p + 8]) << 8)
                            | (hexVal(d[p + 9]) << 4) | hexVal(d[p + 10]);
                    if (low < 0xDC00 || low > 0xDFFF) return -1;
                    return p + 11;
                }
                if (unit >= 0xDC00 && unit <= 0xDFFF) return -1;
                return p + 5;
            }
            default:
                return -1;
        }
    }

    // ==================================================================
    // Number validation (mirrors StrictByteValidator — keep in sync)
    // ==================================================================

    static int validateNumber(byte[] d, int p, int end) {
        return validateNumber(d, p, end,
                ParseOptions.defaults().maxNumberLength(),
                ParseOptions.defaults().maxNumberScale());
    }

    static int validateNumber(byte[] d, int start, int end,
                              int maxNumberLength, int maxNumberScale) {
        int p = start;
        if (d[p] == '-') {
            p++;
            if (p >= end) return -1;
        }
        if (d[p] == '0') {
            p++;
        } else if (d[p] >= '1' && d[p] <= '9') {
            p++;
            while (p + 8 <= end) {
                long m = nonDigitMask(loadLong(d, p));
                if (m != 0L) {
                    p += Long.numberOfTrailingZeros(m) >>> 3;
                    break;
                }
                p += 8;
            }
            while (p < end && isDigit(d[p])) p++;
        } else {
            return -1;
        }
        if (p < end && isDigit(d[p])) return -1; // leading zero
        if (p < end && d[p] == '.') {
            p++;
            int fracStart = p;
            while (p + 8 <= end) {
                long m = nonDigitMask(loadLong(d, p));
                if (m != 0L) {
                    p += Long.numberOfTrailingZeros(m) >>> 3;
                    break;
                }
                p += 8;
            }
            while (p < end && isDigit(d[p])) p++;
            if (p == fracStart) return -1;
        }
        boolean hasExponent = false;
        if (p < end && (d[p] == 'e' || d[p] == 'E')) {
            hasExponent = true;
            p++;
            if (p < end && (d[p] == '+' || d[p] == '-')) p++;
            int exp = 0;
            while (p < end && isDigit(d[p])) { p++; exp++; }
            if (exp == 0) return -1;
        }
        // Without an exponent, scale is the fraction digit count (<= token
        // length); only rescan when an exponent or a length threshold can fail.
        if (hasExponent
                || (maxNumberLength >= 0 && p - start > maxNumberLength)
                || (maxNumberScale >= 0 && p - start > maxNumberScale)) {
            if (JqValues.numberLimitViolation(d, start, p,
                    maxNumberLength, maxNumberScale) != null) {
                return -1;
            }
        }
        return p;
    }

    // ==================================================================
    // Scalar helpers
    // ==================================================================

    // SWAR quote/backslash patterns, replicated from jjq-core's
    // package-private SwarUtil (Netty/Lemire zero-byte detection) —
    // keep in sync; the differential fuzz pins agreement.
    private static final java.lang.invoke.VarHandle LONG_HANDLE =
            java.lang.invoke.MethodHandles.byteArrayViewVarHandle(
                    long[].class, java.nio.ByteOrder.LITTLE_ENDIAN);
    private static final java.lang.invoke.VarHandle INT_BE_HANDLE =
            java.lang.invoke.MethodHandles.byteArrayViewVarHandle(
                    int[].class, java.nio.ByteOrder.BIG_ENDIAN);
    static final int TRUE_INT = 0x74727565; // "true"
    static final int ALSE_INT = 0x616C7365; // "alse"
    static final int NULL_INT = 0x6E756C6C; // "null"
    private static final long QUOTE_PATTERN = compilePattern((byte) '"');
    private static final long BACKSLASH_PATTERN = compilePattern((byte) '\\');
    /** Any byte with the high bit set (non-ASCII) in a SWAR word. */
    private static final long HIGH_BYTE_MASK = 0x8080808080808080L;

    static long compilePattern(byte b) {
        return (b & 0xFFL) * 0x101010101010101L;
    }

    static long applyPattern(long word, long pattern) {
        long input = word ^ pattern;
        long tmp = (input & 0x7F7F7F7F7F7F7F7FL) + 0x7F7F7F7F7F7F7F7FL;
        return ~(tmp | input | 0x7F7F7F7F7F7F7F7FL);
    }

    static long loadLong(byte[] d, int offset) {
        return (long) LONG_HANDLE.get(d, offset);
    }

    static int loadInt(byte[] d, int offset) {
        return (int) INT_BE_HANDLE.get(d, offset);
    }

    static int skipWs(byte[] d, int p, int end) {
        while (p < end) {
            byte b = d[p];
            if (b != ' ' && b != '\n' && b != '\r' && b != '\t') break;
            p++;
        }
        return p;
    }

    static long nonDigitMask(long word) {
        return ((word + 0x4646464646464646L) | (word - 0x3030303030303030L))
                & 0x8080808080808080L;
    }

    static boolean isDigit(byte b) { return b >= '0' && b <= '9'; }
    static boolean isHex(int b) {
        return (b >= '0' && b <= '9') || (b >= 'a' && b <= 'f') || (b >= 'A' && b <= 'F');
    }
    static int hexVal(byte b) {
        int v = b & 0xFF;
        if (v <= '9') return v - '0';
        if (v <= 'F') return v - 'A' + 10;
        return v - 'a' + 10;
    }

    /**
     * Hillis-Steele prefix XOR: bit i of the result is the XOR of bits
     * 0..i of the input, giving the in-string parity at each position.
     */
    static long prefixXor(long x) {
        x ^= x << 1;
        x ^= x << 2;
        x ^= x << 4;
        x ^= x << 8;
        x ^= x << 16;
        x ^= x << 32;
        return x;
    }

    /**
     * V6: at most one dot per value. Two dots share a value iff they are
     * adjacent in bit order with no delimiter between them (keys and
     * their quotes sit between values). Walks the block's dots against
     * the already-computed delimiter mask; the carries handle a dot
     * pending from the previous block.
     */
    static boolean dotsUnique(long dot, long delims,
                              boolean dotPendingCarry, boolean delimSinceDotCarry) {
        if (dot == 0) return true;
        long d = dot;
        boolean pending = dotPendingCarry && !delimSinceDotCarry;
        int prevQ = -1;
        while (d != 0) {
            int q = Long.numberOfTrailingZeros(d);
            d &= d - 1;
            if (pending) {
                long window = prevQ < 0
                        ? delims & ((1L << q) - 1)
                        : delims & ((1L << q) - 1) & ~((1L << (prevQ + 1)) - 1);
                if (window == 0) return false;
            }
            pending = true;
            prevQ = q;
        }
        return true;
    }
}
