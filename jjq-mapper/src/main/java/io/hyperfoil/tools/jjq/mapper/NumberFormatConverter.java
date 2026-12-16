package io.hyperfoil.tools.jjq.mapper;

import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.text.NumberFormat;
import java.text.ParsePosition;
import java.util.Locale;

/**
 * {@link ValueConverter} backed by a locale-aware {@link DecimalFormat}
 * (JSON-B {@code @JsonbNumberFormat} equivalent). Numeric values serialize
 * as formatted JSON strings and formatted strings parse back to the target
 * numeric type. Each thread keeps its own DecimalFormat instance because
 * DecimalFormat is not thread-safe.
 */
public final class NumberFormatConverter implements ValueConverter<Object> {

    private final Class<?> targetType;
    private final TypeConverter.Kind targetKind;
    private final ThreadLocal<DecimalFormat> formatters;

    /**
     * Create a converter for one numeric target type.
     *
     * @param targetType the numeric field type (primitive or wrapper)
     * @param pattern    DecimalFormat pattern, or empty for the locale default
     * @param locale     locale tag, or empty for root
     */
    public NumberFormatConverter(Class<?> targetType, String pattern, String locale) {
        if (targetType == null || !TypeConverter.isNumberType(targetType)) {
            throw new JqMapperException("@JsonbNumberFormat needs a numeric type, not "
                    + (targetType == null ? "null" : targetType.getName()));
        }
        this.targetType = targetType;
        this.targetKind = TypeConverter.resolveKind(targetType, targetType);
        String effectivePattern = pattern == null ? "" : pattern;
        Locale effectiveLocale = parseLocale(locale);
        // Validate eagerly at mapping creation (invalid patterns fail fast).
        buildFormatter(effectivePattern, effectiveLocale);
        this.formatters = ThreadLocal.withInitial(
                () -> buildFormatter(effectivePattern, effectiveLocale));
    }

    /**
     * Validate a pattern/locale pair without constructing a converter.
     *
     * @param pattern DecimalFormat pattern, or empty
     * @param locale  locale tag, or empty
     */
    public static void validate(String pattern, String locale) {
        buildFormatter(pattern == null ? "" : pattern, parseLocale(locale));
    }

    private static Locale parseLocale(String locale) {
        if (locale == null || locale.isEmpty() || locale.equals("##default")) {
            return Locale.ROOT;
        }
        return Locale.forLanguageTag(locale.replace('_', '-'));
    }

    private static DecimalFormat buildFormatter(String pattern, Locale locale) {
        DecimalFormat formatter;
        if (pattern.isEmpty() || pattern.equals("##default")) {
            NumberFormat instance = NumberFormat.getNumberInstance(locale);
            if (!(instance instanceof DecimalFormat decimal)) {
                throw new JqMapperException(
                        "@JsonbNumberFormat default formatter is not a DecimalFormat for locale "
                                + locale.toLanguageTag());
            }
            formatter = decimal;
        } else {
            formatter = new DecimalFormat(pattern, DecimalFormatSymbols.getInstance(locale));
        }
        formatter.setParseBigDecimal(true);
        return formatter;
    }

    @Override
    public Object fromJqValue(JqValue value) {
        if (value == null || value instanceof JqNull) return null;
        if (value instanceof JqString s) {
            String text = s.stringValue();
            DecimalFormat formatter = formatters.get();
            Number parsed = parseFully(formatter, text);
            if (parsed == null) {
                // Grouping separators differ across CLDR versions / locales
                // (NBSP vs narrow NBSP vs plain space): retry with all
                // space-like separators normalized.
                String normalized = text.replace('\u00a0', ' ').replace('\u202f', ' ');
                DecimalFormat fallback = (DecimalFormat) formatter.clone();
                DecimalFormatSymbols symbols = (DecimalFormatSymbols) fallback.getDecimalFormatSymbols().clone();
                symbols.setGroupingSeparator(' ');
                fallback.setDecimalFormatSymbols(symbols);
                parsed = parseFully(fallback, normalized);
            }
            if (parsed == null) {
                throw TypeConverter.mismatch(JqValue.Type.STRING,
                        "formatted number for " + targetType.getSimpleName(), value);
            }
            BigDecimal decimal = parsed instanceof BigDecimal b
                    ? b : new BigDecimal(parsed.toString());
            return TypeConverter.convert(JqNumber.of(decimal), targetKind,
                    targetType, targetType, null);
        }
        if (value instanceof JqNumber) {
            return TypeConverter.convert(value, targetKind, targetType, targetType, null);
        }
        throw TypeConverter.mismatch(JqValue.Type.STRING,
                "formatted number for " + targetType.getSimpleName(), value);
    }

    private static Number parseFully(DecimalFormat formatter, String text) {
        ParsePosition position = new ParsePosition(0);
        Number parsed = formatter.parse(text, position);
        if (parsed == null || position.getErrorIndex() >= 0
                || position.getIndex() != text.length()) {
            return null;
        }
        return parsed;
    }

    @Override
    public JqValue toJqValue(Object value) {
        if (value == null) return JqNull.NULL;
        return JqString.of(formatters.get().format(value));
    }
}
