package io.hyperfoil.tools.jjq.value;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;

public final class JqNumber implements JqValue {
    private static final long serialVersionUID = 1L;

    private static final byte UNKNOWN_SCALE = Byte.MAX_VALUE;
    private static final int CACHE_LOW = -128;
    private static final int CACHE_HIGH = 1023;
    private static final JqNumber[] CACHE = new JqNumber[CACHE_HIGH - CACHE_LOW + 1];
    static {
        for (int i = 0; i < CACHE.length; i++) {
            CACHE[i] = new JqNumber(i + CACHE_LOW, null, true, false, null, UNKNOWN_SCALE);
        }
    }

    // Holds longVal when isLong == true, or raw IEEE-754 bits of rawDouble when
    // !isLong && decimalVal == null. Long and double backing are mutually
    // exclusive, so sharing one 8-byte slot keeps JqNumber at 40 bytes.
    private final long bits;
    private final BigDecimal decimalVal;
    private final boolean isLong;
    private transient BigDecimal cachedDecimal; // lazy cache for long/double-backed numbers
    // True when the literal was spelled as a float (`.`/`e`/`E`, or negative
    // zero which binds as float). Metadata only: ignored by serialization,
    // equality, hashCode, and toJavaObject — adapters branch on it for
    // int-vs-float typing.
    private final boolean floatLexed;
    // Decimal scale of a parser-fast-path literal (answer to decimalValue())
    // when no BigDecimal was retained. Metadata only: ignored by rendering,
    // equality, and arithmetic. UNKNOWN_SCALE means the default value-derived
    // scale applies.
    private final byte parsedScale;
    // Rarely-populated text metadata (sourceText, deferredDigits, wireText).
    // Null for >99% of numbers so common instances do not carry three null slots.
    private final ColdText cold;

    private static final class ColdText implements java.io.Serializable {
        private static final long serialVersionUID = 1L;
        // Original source text when it differs from the typed rendering (e.g. YAML
        // `0022` resolving to 18). Null for canonical values. Used only for String
        // binding; ignored by serialization, equality, and queries.
        final String sourceText;
        // Normalized beyond-long integer literal (optional '-' plus significant
        // digits, never empty, never zero) with conversion deferred until first
        // numeric access. Null for all other numbers.
        final String deferredDigits;
        // Explicit wire rendering for externally formatted numeric values
        // (JSON-B float/double/BigDecimal scale preservation). Null for parsed
        // and computed values so jq rendering rules stay unchanged.
        final String wireText;

        ColdText(String sourceText, String deferredDigits, String wireText) {
            this.sourceText = sourceText;
            this.deferredDigits = deferredDigits;
            this.wireText = wireText;
        }
    }

    private JqNumber(long bits, BigDecimal decimalVal, boolean isLong,
                     boolean floatLexed, ColdText cold, int parsedScale) {
        this.bits = bits;
        this.decimalVal = decimalVal;
        this.isLong = isLong;
        this.floatLexed = floatLexed;
        this.cold = cold;
        this.parsedScale = parsedScale >= Byte.MIN_VALUE && parsedScale < UNKNOWN_SCALE
                ? (byte) parsedScale : UNKNOWN_SCALE;
    }

    private static ColdText coldOf(String sourceText, String deferredDigits, String wireText) {
        if (sourceText == null && deferredDigits == null && wireText == null) return null;
        return new ColdText(sourceText, deferredDigits, wireText);
    }

    private double rawDouble() {
        return Double.longBitsToDouble(bits);
    }

    private String deferredDigits() {
        return cold != null ? cold.deferredDigits : null;
    }

    private String wireText() {
        return cold != null ? cold.wireText : null;
    }

    /**
     * Create a numeric value with an explicit JSON wire spelling, preserving
     * scale/trailing zeros (e.g. JSON-B renders {@code 0.0} as {@code 0.0}).
     * Numeric semantics come from {@code value}; only JSON serialization uses
     * {@code wireText}.
     *
     * @param value    the numeric value
     * @param wireText the exact JSON number spelling
     * @return a JqNumber carrying that spelling
     */
    public static JqNumber ofWire(BigDecimal value, String wireText) {
        java.util.Objects.requireNonNull(value, "value");
        return new JqNumber(0L, value, false, true, coldOf(null, null, wireText), UNKNOWN_SCALE);
    }

    /**
     * Copy this number preserving its exact representation, attaching source text.
     *
     * @param sourceText the original source text (may be null to clear)
     * @return a number equal to this one, carrying {@code sourceText}
     */
    public JqNumber withSourceText(String sourceText) {
        String current = sourceText();
        if (sourceText == current) return this;
        return new JqNumber(bits, decimalVal, isLong, floatLexed,
                coldOf(sourceText, deferredDigits(), wireText()), parsedScale);
    }

    @Override
    public String sourceText() {
        return cold != null ? cold.sourceText : null;
    }

    public static JqNumber of(long value) {
        if (value >= CACHE_LOW && value <= CACHE_HIGH) {
            return CACHE[(int) value - CACHE_LOW];
        }
        return new JqNumber(value, null, true, false, null, UNKNOWN_SCALE);
    }

    public static JqNumber of(double value) {
        return ofDouble(value, false);
    }

    /**
     * Create a JqNumber from a double with float-literal provenance (the
     * parser passes whether the literal was spelled as a float).
     * Programmatic doubles carry no provenance ({@code false}).
     *
     * @param value      the double value
     * @param floatLexed true when float-spelled in source text
     */
    public static JqNumber of(double value, boolean floatLexed) {
        return ofDouble(value, floatLexed);
    }

    private static JqNumber ofDouble(double value, boolean floatLexed) {
        long rawBits = Double.doubleToRawLongBits(value);
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return new JqNumber(rawBits, null, false, false, null, UNKNOWN_SCALE);
        }
        if (rawBits == Long.MIN_VALUE) {
            // Negative zero never folds to long: serde-style consumers
            // distinguish -0.0 (float) from 0 (int), and jq renders "-0".
            return new JqNumber(Long.MIN_VALUE, null, false, floatLexed, null, UNKNOWN_SCALE);
        }
        if (value == Math.floor(value) && value >= Long.MIN_VALUE && value <= Long.MAX_VALUE) {
            long folded = (long) value;
            if (!floatLexed) return of(folded);
            return new JqNumber(folded, null, true, true, null, UNKNOWN_SCALE);
        }
        // Store double directly, defer BigDecimal construction until needed
        return new JqNumber(rawBits, null, false, floatLexed, null, UNKNOWN_SCALE);
    }

    /**
     * Fast-path constructor for parser-proven finite, non-zero, non-integral
     * float literals ({@code expValue == 0 && fracPart != 0} with {@code <= 15}
     * total digits), bypassing {@code ofDouble}'s NaN/Infinity/-0.0/floor checks.
     */
    static JqNumber ofParsedFiniteDouble(double value, int scale) {
        return new JqNumber(Double.doubleToRawLongBits(value), null, false, true, null, scale);
    }

    /**
     * Fast-path constructor for parser-proven integral float literals
     * ({@code expValue == 0 && fracPart == 0}, non-negative-zero, fitting in
     * {@code long}), preserving {@code floatLexed = true} without FP division
     * or classification.
     */
    static JqNumber ofParsedFloatLong(long value, int scale) {
        return new JqNumber(value, null, true, true, null, scale);
    }

    /**
     * Fast-path constructor for parser-proven float literals with a non-zero
     * exponent: mirrors {@link #ofDouble(double, boolean)} folding/negative-zero
     * rules while retaining the literal decimal scale.
     */
    static JqNumber ofParsedDouble(double value, int scale) {
        long rawBits = Double.doubleToRawLongBits(value);
        if (rawBits == Long.MIN_VALUE) {
            return new JqNumber(Long.MIN_VALUE, null, false, true, null, scale);
        }
        if (value == Math.floor(value) && value >= Long.MIN_VALUE && value <= Long.MAX_VALUE) {
            return new JqNumber((long) value, null, true, true, null, scale);
        }
        return new JqNumber(rawBits, null, false, true, null, scale);
    }

    /**
     * True when this value retains the decimal scale of its parsed literal, so
     * {@link #decimalValue()} preserves trailing zeros and exponents exactly.
     *
     * @return true when parsed scale metadata is present
     */
    public boolean preservesDecimalScale() {
        return parsedScale != UNKNOWN_SCALE;
    }

    /**
     * True when the literal was spelled as a float (contains {@code .} or
     * exponent) or denotes negative zero (which binds as float) — as
     * opposed to computed values, which carry no provenance. Metadata only:
     * ignored by serialization, equality, hashCode, and {@code toJavaObject}.
     * serde-style adapters branch on it for int-vs-float typing:
     * <pre>{@code
     * Object typed = n.isFloatLexed() ? (Object) n.doubleValue() : n.toJavaObject();
     * }</pre>
     */
    public boolean isFloatLexed() {
        return floatLexed;
    }

    /**
     * True for double-backed negative zero — the only value distinguishing
     * -0.0 from +0.0 in the model (JSON input and IEEE arithmetic preserve
     * it; program literals, math builtins, and negation normalize to +0).
     */
    public boolean isNegativeZero() {
        return !isLong && decimalVal == null && bits == Long.MIN_VALUE;
    }

    /**
     * Wrap a rounding result: jq keeps -0.0 for negative inputs rounding to
     * zero ({@code round(-0.4)} is -0.0). {@link Math#round(double)} returns
     * long, which has no negative zero.
     */
    public static JqNumber ofRounded(double value) {
        long rounded = Math.round(value);
        if (rounded == 0 && (value < 0 || Double.doubleToRawLongBits(value) == Long.MIN_VALUE)) {
            return of(-0.0);
        }
        return of(rounded);
    }

    /**
     * Exact Java form of an integral value: {@link Long} when it fits,
     * {@link BigInteger} beyond long range (where
     * {@link #longValue()} would silently wrap). Call only when
     * {@link #isIntegral()} holds (fractional values have no exact form).
     */
    public Object integralValueExact() {
        if (isLong) return bits;
        BigDecimal value = decimalValue();
        if (Math.abs((long) value.scale()) > ParseOptions.DEFAULT_MAX_NUMBER_SCALE) {
            throw new ArithmeticException("Number scale " + value.scale()
                    + " exceeds safe limit " + ParseOptions.DEFAULT_MAX_NUMBER_SCALE);
        }
        if (value.signum() == 0 || fitsInLong(value, value.scale())) {
            return value.longValueExact();
        }
        return value.toBigIntegerExact();
    }

    /**
     * Create a JqNumber from any {@link Number} subtype.
     * {@link Integer}, {@link Long}, {@link Short}, and {@link Byte} are treated as integral (long-backed).
     * {@link Float} and {@link Double} are treated as floating-point.
     * {@link BigDecimal} preserves its exact value; {@link BigInteger}
     * stays exact through BigDecimal (never demoted through {@code double}).
     * Other Number types are converted via {@link Number#doubleValue()}.
     */
    public static JqNumber of(Number value) {
        if (value instanceof Long l) return of(l.longValue());
        if (value instanceof Integer i) return of((long) i.intValue());
        if (value instanceof Double d) return of(d.doubleValue());
        if (value instanceof Float f) return of((double) f.floatValue());
        if (value instanceof BigDecimal bd) return of(bd);
        if (value instanceof BigInteger bi) return of(new BigDecimal(bi));
        if (value instanceof Short s) return of((long) s.shortValue());
        if (value instanceof Byte b) return of((long) b.byteValue());
        // Fallback for AtomicInteger, AtomicLong, etc.
        double d = value.doubleValue();
        if (d == Math.floor(d) && !Double.isInfinite(d) && d >= Long.MIN_VALUE && d <= Long.MAX_VALUE) {
            return of(value.longValue());
        }
        return of(d);
    }

    private static final BigDecimal LONG_MIN_BD = BigDecimal.valueOf(Long.MIN_VALUE);
    private static final BigDecimal LONG_MAX_BD = BigDecimal.valueOf(Long.MAX_VALUE);

    /**
     * Beyond-long integer literal with conversion deferred until first numeric
     * access. {@code digits} is the normalized literal: optional '-'
     * followed by significant digits, never empty, never all zeros (the
     * parser guarantees this). Only the parser calls this; programmatic
     * values stay eager.
     */
    static JqNumber ofDeferredInteger(String digits) {
        return new JqNumber(0L, null, false, false, new ColdText(null, digits, null), UNKNOWN_SCALE);
    }

    /**
     * Materialize the deferred literal into the identical BigDecimal the
     * eager constructor would have built (scale-0 over the same magnitude),
     * reusing the value cache. Racy-lazy like {@link #cachedDecimal}: the
     * computation is deterministic so a lost race only repeats it.
     */
    private BigDecimal materializeDeferred(String digits) {
        BigDecimal materialized = cachedDecimal;
        if (materialized == null) {
            materialized = decimalFromDeferred(digits);
            cachedDecimal = materialized;
        }
        return materialized;
    }

    /** Materialize validated ASCII integer digits via tiered 128-bit / 128-byte / O(n^1.5) D&C (issue #356). */
    private static BigDecimal decimalFromDeferred(String digits) {
        return BigNumberBytes.decimalFromDeferred(digits);
    }

    /**
     * Create a JqNumber from a BigDecimal. If the value represents a whole number
     * that fits in a long, returns a long-backed instance (with cache hit for [-128, 1023]).
     * Otherwise stores the BigDecimal directly.
     *
     * <p>Uses scale/precision checks to avoid {@code longValueExact()} throwing
     * {@link ArithmeticException} on non-integer values. This eliminates
     * {@code Throwable.fillInStackTrace()} overhead that was measurable in
     * high-throughput JSON parsing (issue #59).</p>
     */
    public static JqNumber of(BigDecimal value) {
        return ofDecimal(value, false);
    }

    /**
     * Create a JqNumber from a BigDecimal with float-literal provenance (the
     * parser passes whether the literal was spelled as a float).
     *
     * @param value      the decimal value
     * @param floatLexed true when float-spelled in source text
     */
    public static JqNumber of(BigDecimal value, boolean floatLexed) {
        return ofDecimal(value, floatLexed);
    }

    /**
     * Package-private fast constructor for parser-proven non-integral float literals
     * ({@code fracCount > 0} and final digit {@code != '0'}): skips
     * {@link BigDecimal#stripTrailingZeros()} / {@code BigInteger} division.
     */
    static JqNumber ofParsedNonIntegralDecimal(BigDecimal value) {
        return new JqNumber(0L, value, false, true, null, UNKNOWN_SCALE);
    }

    private static JqNumber ofDecimal(BigDecimal value, boolean floatLexed) {
        int scale = value.scale();
        // When floatLexed, only fold into a long-backed JqNumber if the literal's
        // scale fits in the compact byte parsedScale slot; otherwise retain the
        // BigDecimal so decimalValue() preserves exact wide scales (e.g. 0E-350).
        boolean scaleFitsByte = !floatLexed || (scale >= Byte.MIN_VALUE && scale < UNKNOWN_SCALE);
        if (scale <= 0) {
            // No fractional part — check if it fits in a long
            if (scaleFitsByte && fitsInLong(value, scale)) {
                long folded = value.longValueExact(); // guaranteed no exception
                if (!floatLexed) return of(folded);
                return new JqNumber(folded, null, true, true, null, scale);
            }
            // Too large for long (or wide scale) — keep as BigDecimal
            return new JqNumber(0L, value, false, floatLexed, null, UNKNOWN_SCALE);
        }
        // Positive scale — has fractional digits. Only strip trailing zeros when
        // the value can actually fold into a long:
        //  - signum == 0 folds directly to 0L
        //  - |value| < 1 (intDigits <= 0) or >= 10^19 (intDigits >= 20) can never
        //    be a long-fitting integer
        //  - for inflated BigDecimals (> 18 digits), integrality requires
        //    10^scale | unscaled => 2^scale | unscaled => getLowestSetBit() >= scale,
        //    avoiding BigInteger.divideAndRemainder(TEN) on 99.99%+ of non-integers.
        if (scaleFitsByte) {
            if (value.signum() == 0) {
                if (!floatLexed) return of(0L);
                return new JqNumber(0L, null, true, true, null, scale);
            }
            int prec = value.precision();
            long intDigits = (long) prec - (long) scale;
            if (intDigits > 0 && intDigits <= 19
                    && (prec <= 18 || value.unscaledValue().getLowestSetBit() >= scale)) {
                BigDecimal stripped = value.stripTrailingZeros();
                int strippedScale = stripped.scale();
                if (strippedScale <= 0 && fitsInLong(stripped, strippedScale)) {
                    long folded = stripped.longValueExact(); // guaranteed no exception
                    if (!floatLexed) return of(folded);
                    return new JqNumber(folded, null, true, true, null, scale);
                }
            }
        }
        // Genuinely non-integer (or wide scale) — store as BigDecimal
        return new JqNumber(0L, value, false, floatLexed, null, UNKNOWN_SCALE);
    }

    /**
     * Check if a BigDecimal with scale <= 0 fits in a long without calling
     * longValueExact() (which would throw ArithmeticException if it doesn't fit).
     *
     * <p>The number of integer digits is {@code precision - scale} (scale is <= 0,
     * so {@code -scale} adds the trailing zeros). A long holds at most 19 decimal
     * digits, but only some 19-digit values fit (Long.MAX_VALUE = 9223372036854775807).
     * For 1-18 digits we know it fits; for 19 digits we range-check against
     * Long.MIN_VALUE/MAX_VALUE; for 20+ digits it never fits.</p>
     */
    private static boolean fitsInLong(BigDecimal value, int scale) {
        // Long arithmetic: huge negative scales (e.g. 1e4294967296) would
        // overflow an int digit count and wrongly report "fits".
        long integerDigits = (long) value.precision() + (-(long) scale);
        if (integerDigits <= 18) return true;
        if (integerDigits >= 20) return false;
        // Exactly 19 digits — some fit, some don't. Range-check.
        return value.compareTo(LONG_MIN_BD) >= 0 && value.compareTo(LONG_MAX_BD) <= 0;
    }

    /** Preserve cached instance identity across serialization. */
    private Object readResolve() {
        if (isLong && !floatLexed && cold == null && bits >= CACHE_LOW && bits <= CACHE_HIGH) {
            return CACHE[(int) bits - CACHE_LOW];
        }
        return this;
    }

    public boolean isNaN() {
        return !isLong && decimalVal == null && Double.isNaN(rawDouble());
    }

    public boolean isInfinite() {
        return !isLong && decimalVal == null && Double.isInfinite(rawDouble());
    }

    public boolean isIntegral() {
        if (isLong) return true;
        if (isSpecial()) return false; // NaN/Infinity
        if (deferredDigits() != null) return true; // pure integer literal
        if (decimalVal == null) {
            // double-backed: check if it's a whole number
            double d = rawDouble();
            return d == Math.floor(d) && !Double.isInfinite(d);
        }
        return decimalVal.stripTrailingZeros().scale() <= 0;
    }

    /** Returns true if this number is directly backed by a long (not BigDecimal or special). */
    public boolean isLongBacked() {
        return isLong;
    }

    /** True for NaN/Infinity values that have no BigDecimal representation. */
    private boolean isSpecial() {
        return !isLong && decimalVal == null
                && (bits & 0x7FF0_0000_0000_0000L) == 0x7FF0_0000_0000_0000L;
    }

    @Override
    public Type type() { return Type.NUMBER; }

    @Override
    public long longValue() {
        if (isLong) return bits;
        String deferred = deferredDigits();
        if (deferred != null) return materializeDeferred(deferred).longValue();
        if (decimalVal != null) return decimalVal.longValue();
        return (long) rawDouble();
    }

    @Override
    public double doubleValue() {
        if (isLong) return (double) bits;
        String deferred = deferredDigits();
        if (deferred != null) return materializeDeferred(deferred).doubleValue();
        if (decimalVal != null) return decimalVal.doubleValue();
        return rawDouble();
    }

    @Override
    public BigDecimal decimalValue() {
        if (isSpecial()) {
            // NaN/Infinity have no BigDecimal form; the old ZERO fallback was
            // a silent wrong value (engine paths route around this; direct
            // callers get a loud error instead).
            throw new JqTypeError("Cannot represent " + toJsonString() + " as BigDecimal");
        }
        if (isLong) {
            BigDecimal cached = cachedDecimal;
            if (cached == null) {
                cached = withParsedScale(BigDecimal.valueOf(bits), parsedScale);
                cachedDecimal = cached;
            }
            return cached;
        }
        String deferred = deferredDigits();
        if (deferred != null) return materializeDeferred(deferred);
        if (decimalVal != null) return decimalVal;
        // Double-backed (specials already rejected above): lazy construct.
        BigDecimal cached = cachedDecimal;
        if (cached == null) {
            cached = withParsedScale(BigDecimal.valueOf(rawDouble()), parsedScale);
            cachedDecimal = cached;
        }
        return cached;
    }

    /** Apply parser scale metadata when exact; rounded fast-path values keep their value-derived scale. */
    private static BigDecimal withParsedScale(BigDecimal value, byte parsedScale) {
        if (parsedScale == UNKNOWN_SCALE || value.scale() == parsedScale) return value;
        try {
            return value.setScale(parsedScale);
        } catch (ArithmeticException roundingNecessary) {
            return value;
        }
    }

    @Override
    public String toJsonString() {
        ColdText cold = this.cold;
        if (cold != null && cold.wireText != null) return cold.wireText;
        if (isLong) return Long.toString(bits);
        if (isSpecial()) {
            return "null"; // JSON: NaN and Infinity -> null
        }
        if (cold != null && cold.deferredDigits != null) return renderDeferred(cold.deferredDigits);
        if (decimalVal == null) {
            return formatDouble(rawDouble());
        }
        BigDecimal stripped = decimalVal.stripTrailingZeros();
        if (stripped.scale() <= 0) {
            if (stripped.scale() < -20) {
                return stripped.toString();
            }
            return stripped.toBigInteger().toString();
        }
        if (stripped.scale() > 20) {
            return stripped.toString();
        }
        return stripped.toPlainString();
    }

    /**
     * Render the deferred literal exactly as the eager form would: plain
     * digits, except long trailing-zero runs which render scientifically.
     * The common case touches nothing but the retained characters.
     */
    private String renderDeferred(String digits) {
        if (trailingZeros(digits) <= 20) return digits;
        return materializeDeferred(digits).stripTrailingZeros().toString();
    }

    private static int trailingZeros(String digits) {
        int zeros = 0;
        while (zeros < digits.length() && digits.charAt(digits.length() - 1 - zeros) == '0') zeros++;
        return zeros;
    }

    /** Format a double for JSON output, matching jq's plain notation for common values. */
    private static String formatDouble(double d) {
        if (Double.doubleToRawLongBits(d) == Long.MIN_VALUE) return "-0";
        long asLong = (long) d;
        if ((double) asLong == d) {
            return Long.toString(asLong); // 3.0 -> "3"
        }
        if ((d > 1e-3 && d < 1e15) || (d < -1e-3 && d > -1e15)) {
            return Double.toString(d); // common range: plain notation
        }
        // Extreme range: use BigDecimal for consistent plain notation
        return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
    }

    @Override
    public void appendTo(StringBuilder sb) {
        ColdText cold = this.cold;
        if (cold != null && cold.wireText != null) {
            sb.append(cold.wireText);
            return;
        }
        if (isLong) {
            sb.append(bits);
            return;
        }
        if (isSpecial()) {
            sb.append("null");
            return;
        }
        if (cold != null && cold.deferredDigits != null) {
            sb.append(renderDeferred(cold.deferredDigits));
            return;
        }
        if (decimalVal == null) {
            appendDouble(sb, rawDouble());
            return;
        }
        BigDecimal stripped = decimalVal.stripTrailingZeros();
        if (stripped.scale() <= 0) {
            if (stripped.scale() < -20) {
                sb.append(stripped.toString());
            } else {
                sb.append(stripped.toBigInteger().toString());
            }
        } else if (stripped.scale() > 20) {
            sb.append(stripped.toString());
        } else {
            sb.append(stripped.toPlainString());
        }
    }

    @Override
    public void appendTo(CharOutput out) {
        ColdText cold = this.cold;
        if (cold != null && cold.wireText != null) {
            out.append(cold.wireText);
            return;
        }
        if (isLong) {
            out.append(bits);
            return;
        }
        if (isSpecial()) {
            out.append("null");
            return;
        }
        if (cold != null && cold.deferredDigits != null) {
            out.append(renderDeferred(cold.deferredDigits));
            return;
        }
        if (decimalVal == null) {
            out.appendDouble(rawDouble());
            return;
        }
        BigDecimal stripped = decimalVal.stripTrailingZeros();
        if (stripped.scale() <= 0) {
            if (stripped.scale() < -20) {
                out.append(stripped.toString());
            } else {
                out.append(stripped.toBigInteger().toString());
            }
        } else if (stripped.scale() > 20) {
            out.append(stripped.toString());
        } else {
            out.append(stripped.toPlainString());
        }
    }

    @Override
    public void appendToBytes(ByteOutput out) {
        if (cold != null) {
            appendColdToBytes(out);
            return;
        }
        if (isLong) {
            out.writeLong(bits);
            return;
        }
        if (decimalVal != null) {
            out.writeBigDecimal(decimalVal);
            return;
        }
        appendDoubleBitsToBytes(out, bits);
    }

    private void appendColdToBytes(ByteOutput out) {
        ColdText c = this.cold;
        if (c.wireText != null) {
            out.writeAsciiString(c.wireText);
            return;
        }
        if (c.deferredDigits != null) {
            out.writeAsciiString(renderDeferred(c.deferredDigits));
            return;
        }
        if (isLong) {
            out.writeLong(bits);
        } else if (decimalVal != null) {
            out.writeBigDecimal(decimalVal);
        } else {
            appendDoubleBitsToBytes(out, bits);
        }
    }

    private static void appendDoubleBitsToBytes(ByteOutput out, long bits) {
        if ((bits & 0x7FF0_0000_0000_0000L) == 0x7FF0_0000_0000_0000L) {
            out.writeNull();
            return;
        }
        if (bits == Long.MIN_VALUE) {
            out.writeTwoBytes('-', '0');
            return;
        }
        // Every non-long, non-decimal, finite, non--0.0 JqNumber is guaranteed
        // non-zero and strictly non-integral (or |d| > 2^63), since all
        // long-fitting integral doubles fold to isLong == true at construction.
        FloatDecimalBytes.writeJqFractionalOrLargeDouble(out, bits,
                Double.longBitsToDouble(bits & Long.MAX_VALUE));
    }

    /** Append a double to StringBuilder, matching jq's plain notation for common values. */
    public static void appendDouble(StringBuilder sb, double d) {
        if (!Double.isFinite(d)) {
            sb.append("null");
            return;
        }
        if (Double.doubleToRawLongBits(d) == Long.MIN_VALUE) {
            sb.append("-0");
            return;
        }
        long asLong = (long) d;
        if ((double) asLong == d) {
            sb.append(asLong); // 3.0 -> "3"
        } else if ((d > 1e-3 && d < 1e15) || (d < -1e-3 && d > -1e15)) {
            // StringBuilder.append(double) formats directly into the buffer
            // without intermediate String allocation (unlike Double.toString())
            sb.append(d);
        } else {
            sb.append(BigDecimal.valueOf(d).stripTrailingZeros().toPlainString());
        }
    }

    /**
     * O(1) allocation-free estimate of this number's serialized JSON byte length
     * for serialization buffer pre-sizing (issue #331).
     */
    int estimatedSerializedBytes() {
        ColdText c = cold;
        if (c != null) {
            if (c.wireText != null) return c.wireText.length();
            if (c.deferredDigits != null) return c.deferredDigits.length();
        }
        if (isLong) {
            return signedLongLength(bits);
        }
        if (decimalVal == null) {
            double d = Double.longBitsToDouble(bits);
            if (!Double.isFinite(d)) return 4; // "null"
            if (bits == Long.MIN_VALUE) return 2; // "-0"
            long asLong = (long) d;
            if ((double) asLong == d) {
                return signedLongLength(asLong);
            }
        }
        return 10;
    }

    private static int signedLongLength(long v) {
        if (v == 0) return 1;
        if (v == Long.MIN_VALUE) return 20;
        if (v < 0) {
            return 1 + ByteOutput.longDigitCount(-v);
        }
        return ByteOutput.longDigitCount(v);
    }

    @Override
    public String toString() { return toJsonString(); }

    @Override
    public boolean equals(Object o) {
        if (o instanceof JqNumber n) {
            if (this.isLong && n.isLong) return this.bits == n.bits;
            // Signed zero equals any zero (jq numeric equality: -0.0 == +0).
            // Field reads first — virtual calls only when -0.0 is involved.
            if (isNegativeZero() || n.isNegativeZero()) {
                return this.doubleValue() == 0.0 && n.doubleValue() == 0.0;
            }
            if (this.isSpecial() || n.isSpecial()) {
                return Double.compare(this.doubleValue(), n.doubleValue()) == 0;
            }
            // Deferred integers compare by materialized value, exactly like
            // their eager counterparts (including the double fast path below).
            if (this.deferredDigits() != null || n.deferredDigits() != null) {
                return this.decimalValue().compareTo(n.decimalValue()) == 0;
            }
            // Fast path: both double-backed, compare doubles directly
            if (!this.isLong && this.decimalVal == null && !n.isLong && n.decimalVal == null) {
                return Double.compare(this.rawDouble(), n.rawDouble()) == 0;
            }
            // Fast path: long vs double-backed
            if (this.isLong && !n.isLong && n.decimalVal == null) {
                return Double.compare((double) this.bits, n.rawDouble()) == 0;
            }
            if (!this.isLong && this.decimalVal == null && n.isLong) {
                return Double.compare(this.rawDouble(), (double) n.bits) == 0;
            }
            return this.decimalValue().compareTo(n.decimalValue()) == 0;
        }
        return false;
    }

    @Override
    public int hashCode() {
        if (isLong) return Long.hashCode(bits);
        if (isSpecial()) return Double.hashCode(rawDouble());
        String deferred = deferredDigits();
        if (deferred != null) return materializeDeferred(deferred).stripTrailingZeros().hashCode();
        // Zeroes hash alike (matches the equals collapse above).
        if (decimalVal == null) {
            double d = rawDouble();
            return d == 0.0 ? 0 : Double.hashCode(d);
        }
        return decimalVal.stripTrailingZeros().hashCode();
    }
}
