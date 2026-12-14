package io.hyperfoil.tools.jjq.mapper.spi;

/**
 * Normalized numeric format specification resolved from a bridge annotation
 * (e.g. JSON-B {@code @JsonbNumberFormat}): a {@link java.text.DecimalFormat}
 * pattern and locale. An empty pattern selects the locale's default number
 * format; an empty locale uses the root locale.
 *
 * @param pattern the DecimalFormat pattern, or empty for the locale default
 * @param locale  the BCP 47 / Java locale tag, or empty for the root locale
 */
public record NumberFormatSpec(String pattern, String locale) {
    /**
     * Normalize null members to empty strings.
     *
     * @param pattern the DecimalFormat pattern (may be null)
     * @param locale  the locale tag (may be null)
     */
    public NumberFormatSpec {
        pattern = pattern == null ? "" : pattern;
        locale = locale == null ? "" : locale;
    }
}
