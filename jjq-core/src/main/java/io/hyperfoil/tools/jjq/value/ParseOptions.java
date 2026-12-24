package io.hyperfoil.tools.jjq.value;

import java.util.Objects;

/**
 * Strict-parse options for {@link JqValues#parseStrict(String, ParseOptions)}
 * and {@link JqValues#parseStrict(byte[], ParseOptions)}.
 *
 * <p>Immutable and thread-safe: build once, share freely. The defaults
 * bound untrusted strict/binding input to 1000 nesting levels (Jackson's
 * post-CVE-2020-36518 default), cap number tokens at 1000 characters and
 * absolute exponent/scale at 10000, cap decoded string values at 20,000,000
 * UTF-8 bytes and object keys at 50,000 UTF-8 bytes (matching Jackson's
 * {@code StreamReadConstraints} defaults), leave record/document size
 * unlimited until configured via {@link #withMaxRecordSize(long)}, strip
 * BOMs, and allow NUL bytes; adapters with different contracts (e.g.
 * serde-compatible layers rejecting byte-order marks and NUL bytes) narrow
 * or widen from there. Note that lenient {@code JqValues.parse} keeps its
 * separate 10000-level limit and does not apply these strict resource
 * limits.</p>
 *
 * <pre>{@code
 * ParseOptions opts = ParseOptions.defaults()
 *         .withMaxDepth(128)
 *         .withBomPolicy(ParseOptions.BomPolicy.REJECT)
 *         .withNulPolicy(ParseOptions.NulPolicy.REJECT);
 * }</pre>
 */
public final class ParseOptions {

    /** What to do with a byte-order mark where stripping applies. */
    public enum BomPolicy {
        /** Skip the mark silently (current behavior). */
        STRIP,
        /** Fail with a positioned error instead. */
        REJECT
    }

    /** What to do with raw NUL bytes/characters in the input. */
    public enum NulPolicy {
        /** Bind them like any other content (current behavior). */
        ALLOW,
        /** Fail with a positioned error instead. */
        REJECT
    }

    /** What to do when an object repeats a key in strict mode. */
    public enum DuplicatePolicy {
        /** Fail with a positioned error (current behavior). */
        REJECT,
        /**
         * Later value wins at the first-seen key position (serde
         * compatibility; matches {@code LinkedHashMap} put semantics).
         *
         * <p><strong>Security:</strong> key-smuggling hazard when the same
         * document is inspected by another parser/validator that keeps the
         * first value instead (WAF, signature check, logging, audit). Use
         * only for trusted input; {@link #REJECT} stays the default.</p>
         */
        KEEP_LAST,
        /**
         * Skip duplicate detection entirely: the caller guarantees unique
         * keys. Duplicate entries survive side by side exactly as lenient
         * parsing keeps them (first wins on lookup, both serialize), so a
         * violated guarantee reintroduces the lookup/serialization
         * disagreement of issue #132. Trusted input only; never the
         * default.
         */
        TRUST_UNIQUE
    }

    /**
     * What to do with a lone surrogate escape (an unpaired
     * {@code \uD800}-{@code \uDFFF} escape). JSON's grammar allows it
     * (RFC 8259 §7/§8.2 warn only about interoperability), so consumers
     * reading files they cannot fix (e.g. Node's {@code JSON.stringify}
     * output) need an opt-out that rejects nothing spec-legal.
     */
    public enum LoneSurrogatePolicy {
        /** Fail with a positioned error (current behavior). */
        REJECT,
        /**
         * Decode each lone surrogate escape as U+FFFD in both object keys and
         * string values (WHATWG/Unicode recommendation; the character was
         * unrecoverable anyway). {@link DuplicatePolicy} applies to the
         * replaced keys, so two distinct lone-surrogate escapes (or a lone
         * surrogate and U+FFFD) collide on U+FFFD.
         */
        REPLACE
    }

    /** Jackson's post-CVE-2020-36518 default, safe against binding recursion. */
    static final int DEFAULT_MAX_DEPTH = 1_000;
    /** Jackson's default maximum number token length in characters. */
    static final int DEFAULT_MAX_NUMBER_LENGTH = 1_000;
    /** Jackson's default maximum absolute number exponent/scale. */
    static final int DEFAULT_MAX_NUMBER_SCALE = 10_000;
    /** Jackson's StreamReadConstraints default maximum string value length (UTF-8 bytes). */
    static final int DEFAULT_MAX_STRING_LENGTH = 20_000_000;
    /** Jackson's StreamReadConstraints default maximum object key length (UTF-8 bytes). */
    static final int DEFAULT_MAX_KEY_LENGTH = 50_000;
    /** Unlimited record/document byte size by default (matches Jackson's -1 default). */
    static final long DEFAULT_MAX_RECORD_SIZE = -1L;

    private static final ParseOptions DEFAULTS = new ParseOptions(
            DEFAULT_MAX_DEPTH, DEFAULT_MAX_NUMBER_LENGTH, DEFAULT_MAX_NUMBER_SCALE,
            DEFAULT_MAX_STRING_LENGTH, DEFAULT_MAX_KEY_LENGTH, DEFAULT_MAX_RECORD_SIZE,
            BomPolicy.STRIP, NulPolicy.ALLOW,
            DuplicatePolicy.REJECT, LoneSurrogatePolicy.REJECT);

    private final int maxDepth;
    private final int maxNumberLength;
    private final int maxNumberScale;
    private final int maxStringLength;
    private final int maxKeyLength;
    private final long maxRecordSize;
    private final BomPolicy bomPolicy;
    private final NulPolicy nulPolicy;
    private final DuplicatePolicy duplicatePolicy;
    private final LoneSurrogatePolicy loneSurrogatePolicy;

    private ParseOptions(int maxDepth, int maxNumberLength, int maxNumberScale,
                         int maxStringLength, int maxKeyLength, long maxRecordSize,
                         BomPolicy bomPolicy, NulPolicy nulPolicy,
                         DuplicatePolicy duplicatePolicy,
                         LoneSurrogatePolicy loneSurrogatePolicy) {
        this.maxDepth = maxDepth;
        this.maxNumberLength = maxNumberLength;
        this.maxNumberScale = maxNumberScale;
        this.maxStringLength = maxStringLength;
        this.maxKeyLength = maxKeyLength;
        this.maxRecordSize = maxRecordSize;
        this.bomPolicy = bomPolicy;
        this.nulPolicy = nulPolicy;
        this.duplicatePolicy = duplicatePolicy;
        this.loneSurrogatePolicy = loneSurrogatePolicy;
    }

    /**
     * The default options for strict reads and binding. Returns a shared
     * immutable singleton.
     *
     * @return options with depth 1000, BOM stripping, NUL allowed
     */
    public static ParseOptions defaults() {
        return DEFAULTS;
    }

    /**
     * Maximum tolerated nesting depth for arrays and objects (a document
     * nested deeper fails). Must be at least 1.
     *
     * @param maxDepth the depth limit
     * @return options with this limit ({@code this} if unchanged)
     * @throws IllegalArgumentException if {@code maxDepth} is less than 1
     */
    public ParseOptions withMaxDepth(int maxDepth) {
        if (maxDepth < 1) {
            throw new IllegalArgumentException("maxDepth must be >= 1, got " + maxDepth);
        }
        if (maxDepth == this.maxDepth) {
            return this;
        }
        return new ParseOptions(maxDepth, maxNumberLength, maxNumberScale,
                maxStringLength, maxKeyLength, maxRecordSize,
                bomPolicy, nulPolicy, duplicatePolicy, loneSurrogatePolicy);
    }

    /**
     * Maximum number token length in characters (sign, decimal point and
     * exponent included). Out-of-bounds literals fail strict parsing with
     * {@link IllegalArgumentException}. Must be at least 1.
     *
     * @param maxNumberLength the maximum token length
     * @return options with this limit ({@code this} if unchanged)
     * @throws IllegalArgumentException if {@code maxNumberLength} is less than 1
     */
    public ParseOptions withMaxNumberLength(int maxNumberLength) {
        if (maxNumberLength < 1) {
            throw new IllegalArgumentException(
                    "maxNumberLength must be >= 1, got " + maxNumberLength);
        }
        if (maxNumberLength == this.maxNumberLength) {
            return this;
        }
        return new ParseOptions(maxDepth, maxNumberLength, maxNumberScale,
                maxStringLength, maxKeyLength, maxRecordSize,
                bomPolicy, nulPolicy, duplicatePolicy, loneSurrogatePolicy);
    }

    /**
     * Maximum absolute exponent/scale (the decimal scale of the parsed
     * value, {@code fractionDigits - exponent}). Out-of-bounds literals fail
     * strict parsing with {@link IllegalArgumentException}. Must be at least
     * 0 (0 permits only scale-0 values). Defaults to 10000.
     *
     * @param maxNumberScale the maximum absolute exponent/scale
     * @return options with this limit ({@code this} if unchanged)
     * @throws IllegalArgumentException if {@code maxNumberScale} is less than 0
     */
    public ParseOptions withMaxNumberScale(int maxNumberScale) {
        if (maxNumberScale < 0) {
            throw new IllegalArgumentException(
                    "maxNumberScale must be >= 0, got " + maxNumberScale);
        }
        if (maxNumberScale == this.maxNumberScale) {
            return this;
        }
        return new ParseOptions(maxDepth, maxNumberLength, maxNumberScale,
                maxStringLength, maxKeyLength, maxRecordSize,
                bomPolicy, nulPolicy, duplicatePolicy, loneSurrogatePolicy);
    }

    /**
     * Maximum decoded UTF-8 byte length of a JSON string value. For unescaped
     * strings this equals the raw UTF-8 byte length between quotes; escape
     * sequences are counted by their decoded UTF-8 byte length. Applies to
     * string values only (object keys are bounded separately by
     * {@link #withMaxKeyLength(int)}). Must be at least 0 (0 permits only
     * empty strings). Defaults to 20,000,000.
     *
     * @param maxStringLength the maximum decoded string length in UTF-8 bytes
     * @return options with this limit ({@code this} if unchanged)
     * @throws IllegalArgumentException if {@code maxStringLength} is negative
     */
    public ParseOptions withMaxStringLength(int maxStringLength) {
        if (maxStringLength < 0) {
            throw new IllegalArgumentException(
                    "maxStringLength must be >= 0, got " + maxStringLength);
        }
        if (maxStringLength == this.maxStringLength) {
            return this;
        }
        return new ParseOptions(maxDepth, maxNumberLength, maxNumberScale,
                maxStringLength, maxKeyLength, maxRecordSize,
                bomPolicy, nulPolicy, duplicatePolicy, loneSurrogatePolicy);
    }

    /**
     * Maximum decoded UTF-8 byte length of a JSON object key. For unescaped
     * keys this equals the raw UTF-8 byte length between quotes; escape
     * sequences are counted by their decoded UTF-8 byte length. Must be at
     * least 0 (0 permits only empty keys). Defaults to 50,000.
     *
     * @param maxKeyLength the maximum decoded key length in UTF-8 bytes
     * @return options with this limit ({@code this} if unchanged)
     * @throws IllegalArgumentException if {@code maxKeyLength} is negative
     */
    public ParseOptions withMaxKeyLength(int maxKeyLength) {
        if (maxKeyLength < 0) {
            throw new IllegalArgumentException(
                    "maxKeyLength must be >= 0, got " + maxKeyLength);
        }
        if (maxKeyLength == this.maxKeyLength) {
            return this;
        }
        return new ParseOptions(maxDepth, maxNumberLength, maxNumberScale,
                maxStringLength, maxKeyLength, maxRecordSize,
                bomPolicy, nulPolicy, duplicatePolicy, loneSurrogatePolicy);
    }

    /**
     * Maximum size in UTF-8 bytes of a single strict JSON document or
     * streaming record. Enforced per framed record in streaming readers
     * ({@link JsonStreamReader}, {@code JqProgram.*StreamStrict*},
     * {@code JqMapper.stream*Strict*}), while reading single-document
     * {@link java.io.InputStream}s (preventing unbounded buffering), and on
     * whole-document strict {@code byte[]}, {@code String}, and
     * {@link JsonChunkReader} inputs. Pass {@code -1} for unlimited (the
     * default), or a positive byte bound ({@code >= 1}).
     *
     * @param maxRecordSize the maximum record/document size in bytes, or
     *                      {@code -1} for unlimited
     * @return options with this limit ({@code this} if unchanged)
     * @throws IllegalArgumentException if {@code maxRecordSize} is 0 or less than -1
     */
    public ParseOptions withMaxRecordSize(long maxRecordSize) {
        if (maxRecordSize == 0 || maxRecordSize < -1) {
            throw new IllegalArgumentException(
                    "maxRecordSize must be >= 1 or -1 (unlimited), got " + maxRecordSize);
        }
        if (maxRecordSize == this.maxRecordSize) {
            return this;
        }
        return new ParseOptions(maxDepth, maxNumberLength, maxNumberScale,
                maxStringLength, maxKeyLength, maxRecordSize,
                bomPolicy, nulPolicy, duplicatePolicy, loneSurrogatePolicy);
    }

    /**
     * Byte-order-mark handling.
     *
     * @param bomPolicy the policy (non-null)
     * @return options with this policy ({@code this} if unchanged)
     * @throws NullPointerException if {@code bomPolicy} is null
     */
    public ParseOptions withBomPolicy(BomPolicy bomPolicy) {
        Objects.requireNonNull(bomPolicy, "bomPolicy");
        if (bomPolicy == this.bomPolicy) {
            return this;
        }
        return new ParseOptions(maxDepth, maxNumberLength, maxNumberScale,
                maxStringLength, maxKeyLength, maxRecordSize,
                bomPolicy, nulPolicy, duplicatePolicy, loneSurrogatePolicy);
    }

    /**
     * Raw-NUL handling (escaped {@code \u0000} sequences contain no raw
     * NUL and always stay legal).
     *
     * @param nulPolicy the policy (non-null)
     * @return options with this policy ({@code this} if unchanged)
     * @throws NullPointerException if {@code nulPolicy} is null
     */
    public ParseOptions withNulPolicy(NulPolicy nulPolicy) {
        Objects.requireNonNull(nulPolicy, "nulPolicy");
        if (nulPolicy == this.nulPolicy) {
            return this;
        }
        return new ParseOptions(maxDepth, maxNumberLength, maxNumberScale,
                maxStringLength, maxKeyLength, maxRecordSize,
                bomPolicy, nulPolicy, duplicatePolicy, loneSurrogatePolicy);
    }

    /**
     * Duplicate-key handling for strict objects (lenient parsing always
     * keeps entries as-is).
     *
     * @param duplicatePolicy the policy (non-null)
     * @return options with this policy ({@code this} if unchanged)
     * @throws NullPointerException if {@code duplicatePolicy} is null
     */
    public ParseOptions withDuplicatePolicy(DuplicatePolicy duplicatePolicy) {
        Objects.requireNonNull(duplicatePolicy, "duplicatePolicy");
        if (duplicatePolicy == this.duplicatePolicy) {
            return this;
        }
        return new ParseOptions(maxDepth, maxNumberLength, maxNumberScale,
                maxStringLength, maxKeyLength, maxRecordSize,
                bomPolicy, nulPolicy, duplicatePolicy, loneSurrogatePolicy);
    }

    /**
     * @return the maximum tolerated nesting depth
     */
    public int maxDepth() {
        return maxDepth;
    }

    /**
     * @return the maximum number token length in characters
     */
    public int maxNumberLength() {
        return maxNumberLength;
    }

    /**
     * @return the maximum absolute number exponent/scale
     */
    public int maxNumberScale() {
        return maxNumberScale;
    }

    /**
     * @return the maximum decoded UTF-8 byte length of a JSON string value
     */
    public int maxStringLength() {
        return maxStringLength;
    }

    /**
     * @return the maximum decoded UTF-8 byte length of a JSON object key
     */
    public int maxKeyLength() {
        return maxKeyLength;
    }

    /**
     * @return the maximum size in bytes of a single strict record or document,
     *         or {@code -1} when unlimited
     */
    public long maxRecordSize() {
        return maxRecordSize;
    }

    /**
     * @return the byte-order-mark policy
     */
    public BomPolicy bomPolicy() {
        return bomPolicy;
    }

    /**
     * @return the raw-NUL policy
     */
    public NulPolicy nulPolicy() {
        return nulPolicy;
    }

    /**
     * Lone-surrogate-escape handling (opt-in; default stays rejecting).
     * Applies to both object keys and string values across every strict entry
     * point (text and bytes), with {@link LoneSurrogatePolicy#REPLACE} decoding
     * each unpaired escape as U+FFFD. When {@link LoneSurrogatePolicy#REPLACE}
     * is active, {@link DuplicatePolicy} applies to the replaced object keys
     * (so two distinct lone-surrogate escapes, or a lone surrogate and U+FFFD,
     * both collide on U+FFFD).
     *
     * @param loneSurrogatePolicy the policy (non-null)
     * @return new options with this policy
     * @throws NullPointerException if {@code loneSurrogatePolicy} is null
     */
    public ParseOptions withLoneSurrogatePolicy(LoneSurrogatePolicy loneSurrogatePolicy) {
        Objects.requireNonNull(loneSurrogatePolicy, "loneSurrogatePolicy");
        if (loneSurrogatePolicy == this.loneSurrogatePolicy) {
            return this;
        }
        return new ParseOptions(maxDepth, maxNumberLength, maxNumberScale,
                maxStringLength, maxKeyLength, maxRecordSize,
                bomPolicy, nulPolicy, duplicatePolicy, loneSurrogatePolicy);
    }

    /**
     * @return the duplicate-key policy
     */
    public DuplicatePolicy duplicatePolicy() {
        return duplicatePolicy;
    }

    /**
     * @return the lone-surrogate-escape policy
     */
    public LoneSurrogatePolicy loneSurrogatePolicy() {
        return loneSurrogatePolicy;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ParseOptions other)) return false;
        return maxDepth == other.maxDepth
                && maxNumberLength == other.maxNumberLength
                && maxNumberScale == other.maxNumberScale
                && maxStringLength == other.maxStringLength
                && maxKeyLength == other.maxKeyLength
                && maxRecordSize == other.maxRecordSize
                && bomPolicy == other.bomPolicy
                && nulPolicy == other.nulPolicy
                && duplicatePolicy == other.duplicatePolicy
                && loneSurrogatePolicy == other.loneSurrogatePolicy;
    }

    @Override
    public int hashCode() {
        return Objects.hash(maxDepth, maxNumberLength, maxNumberScale,
                maxStringLength, maxKeyLength, maxRecordSize,
                bomPolicy, nulPolicy, duplicatePolicy, loneSurrogatePolicy);
    }
}
