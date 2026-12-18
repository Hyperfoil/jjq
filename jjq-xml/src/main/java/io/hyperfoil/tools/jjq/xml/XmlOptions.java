package io.hyperfoil.tools.jjq.xml;

/**
 * Parse options for {@link JqXml}.
 *
 * @param coerceNumbers when true, text and attribute values shaped like JSON
 *                      numbers become {@code JqNumber} (integral shapes become
 *                      long, or BigDecimal past long range; fractional and
 *                      exponent shapes become double, falling back to BigDecimal
 *                      if double overflows). Anything else — notably {@code 001},
 *                      hex, or version-like {@code 1.2.3} — stays a string.
 * @param maxDepth      maximum element nesting depth (default {@value #DEFAULT_MAX_DEPTH})
 * @see JqXml#parse(String, XmlOptions)
 */
public record XmlOptions(boolean coerceNumbers, int maxDepth) {

    /** Default element nesting depth cap (mirrors the JSON parser limit). */
    public static final int DEFAULT_MAX_DEPTH = 10_000;

    /** Default: every text and attribute value is a string. */
    public static final XmlOptions DEFAULT = new XmlOptions(false, DEFAULT_MAX_DEPTH);

    /** Opt-in: JSON-number-shaped strings become numbers. */
    public static final XmlOptions COERCE_NUMBERS = new XmlOptions(true, DEFAULT_MAX_DEPTH);

    public XmlOptions {
        if (maxDepth < 1) {
            throw new IllegalArgumentException("maxDepth must be >= 1, got " + maxDepth);
        }
    }

    /** Create options with default {@link #DEFAULT_MAX_DEPTH}. */
    public XmlOptions(boolean coerceNumbers) {
        this(coerceNumbers, DEFAULT_MAX_DEPTH);
    }

    /** Return options with numeric coercion enabled or disabled. */
    public XmlOptions withCoerceNumbers(boolean coerceNumbers) {
        return new XmlOptions(coerceNumbers, maxDepth);
    }

    /** Return options with the specified maximum element nesting depth. */
    public XmlOptions withMaxDepth(int maxDepth) {
        return new XmlOptions(coerceNumbers, maxDepth);
    }
}
