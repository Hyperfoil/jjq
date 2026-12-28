package io.hyperfoil.tools.jjq.mapper;

import io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge;
import io.hyperfoil.tools.jjq.value.*;

import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.util.*;

/**
 * Converts between JqValue and Java types. Uses a pre-resolved {@link Kind}
 * enum to avoid if/else dispatch chains and lambda allocations on the hot path.
 *
 * <p>The conversion kind is resolved once per field at class introspection time
 * via {@link #resolveKind(Class, Type)}. The actual conversion is done via a
 * single {@code switch} in {@link #convert(JqValue, Kind, Class, Type, JqMapper)}.</p>
 */
public final class TypeConverter {

    /**
     * Highest bit index accepted by {@code BitSet} deserialization. A JSON
     * array of set-bit indices can otherwise amplify a few bytes into a
     * multi-megabyte {@code long[]}: {@code [2147483647]} allocates ~256 MB.
     * The cap bounds one instance to ~125 KB and makes sparse-index payloads
     * non-amplifying beyond that.
     */
    static final int MAX_BITSET_INDEX = 1_000_000;
    /** Defense-in-depth bound for exact BigInteger materialization. */
    private static final int MAX_SAFE_NUMBER_SCALE = ParseOptions.defaults().maxNumberScale();

    /** Pre-resolved conversion strategy -- one enum constant per target type category. */
    public enum Kind {
        /** Target is {@code String}. */
        STRING,
        /** Target is {@code int} or {@code Integer}. */
        INT,
        /** Target is {@code long} or {@code Long}. */
        LONG,
        /** Target is {@code double} or {@code Double}. */
        DOUBLE,
        /** Target is {@code float} or {@code Float}. */
        FLOAT,
        /** Target is {@code boolean} or {@code Boolean}. */
        BOOLEAN,
        /** Target is {@code short} or {@code Short}. */
        SHORT,
        /** Target is {@code byte} or {@code Byte}. */
        BYTE,
        /** Target is {@code char} or {@code Character}. */
        CHAR,
        /** Target is {@link java.math.BigDecimal}. */
        BIG_DECIMAL,
        /** Target is {@link java.math.BigInteger}. */
        BIG_INTEGER,
        /** Target is {@link java.util.UUID} (string wire form). */
        UUID,
        /** Target is {@link java.net.URI} (string wire form). */
        URI,
        /** Target is {@link java.net.URL} (string wire form, absolute only). */
        URL,
        /** Target is {@link java.util.Optional}. */
        OPTIONAL,
        /** Target is {@link java.util.List}. */
        LIST(true),
        /** Target is {@link java.util.Set} (incl. sorted and enum sets). */
        SET(true),
        /** Target is {@link java.util.Map}. */
        MAP(true),
        /** Target is a Java array (reference or primitive component). */
        ARRAY,
        /** Target is {@link java.time.Instant} (ISO string, or epoch seconds). */
        INSTANT,
        /** Target is {@link java.time.LocalDate} (ISO string). */
        LOCAL_DATE,
        /** Target is {@link java.time.LocalTime} (ISO string). */
        LOCAL_TIME,
        /** Target is {@link java.time.LocalDateTime} (ISO string). */
        LOCAL_DATE_TIME,
        /** Target is {@link java.time.OffsetDateTime} (ISO string, or epoch seconds as UTC). */
        OFFSET_DATE_TIME,
        /** Target is {@link java.time.ZonedDateTime} (ISO string, or epoch seconds as UTC). */
        ZONED_DATE_TIME,
        /** Target is {@link java.time.Duration} (ISO string, or seconds). */
        DURATION,
        /** Target is {@link java.time.Period} (ISO string). */
        PERIOD,
        /** Target is {@link java.time.Year} (ISO string, or whole numbers). */
        YEAR,
        /** Target is {@link java.time.YearMonth} (ISO string). */
        YEAR_MONTH,
        /** Target is {@link java.time.MonthDay} (ISO string). */
        MONTH_DAY,
        /** Target is {@link java.time.OffsetTime} (ISO string). */
        OFFSET_TIME,
        /** Target is {@link java.time.ZoneId} (region, offset, or {@code Z}). */
        ZONE_ID,
        /** Target is {@link java.time.ZoneOffset} (offset text, or {@code Z}). */
        ZONE_OFFSET,
        /** Target is an {@code enum} type. */
        ENUM(true),
        /** Target is a record or {@code @JqMapped} POJO. */
        RECORD(true),
        /** Target is {@link io.hyperfoil.tools.jjq.value.JqValue} subtype. */
        JQ_VALUE,
        /** Target is {@code byte[]}: Base64 string (legacy number arrays accepted on deserialization). */
        BYTE_ARRAY,
        /** Target is {@code char[]}: JSON string (Jackson parity). */
        CHAR_ARRAY,
        /** Target is {@link java.util.Date} or {@link java.sql.Timestamp}: epoch millis, or ISO string on input. */
        UTIL_DATE,
        /** Target is {@link java.sql.Date}: {@code yyyy-MM-dd} string, or epoch millis on input. */
        SQL_DATE,
        /** Target is {@link java.sql.Time}: {@code HH:mm:ss} string, or epoch millis on input. */
        SQL_TIME,
        /** Target is {@link java.util.Calendar} subclass: epoch millis, or ISO string on input. */
        CALENDAR,
        /** Target is {@link java.util.OptionalInt} (jackson-datatype-jdk8 wire form: absent -> null). */
        OPT_INT,
        /** Target is {@link java.util.OptionalLong}. */
        OPT_LONG,
        /** Target is {@link java.util.OptionalDouble}. */
        OPT_DOUBLE,
        /** Target is {@link java.util.concurrent.atomic.AtomicBoolean}: the current boolean value. */
        ATOMIC_BOOLEAN,
        /** Target is {@link java.util.concurrent.atomic.AtomicInteger}: the current int value. */
        ATOMIC_INT,
        /** Target is {@link java.util.concurrent.atomic.AtomicLong}: the current long value. */
        ATOMIC_LONG,
        /** Target is {@link java.util.concurrent.atomic.AtomicReference} (the referenced value, generic-aware). */
        ATOMIC_REFERENCE,
        /** Target is {@link java.nio.ByteBuffer}: Base64 string of the remaining bytes. */
        BYTE_BUFFER,
        /** Target is {@link java.util.BitSet}: JSON array of set bit indices. */
        BIT_SET,
        /** Target is one of the string-coded JDK value types: Path, File, Locale, Currency, TimeZone, InetAddress(+4/6), InetSocketAddress, Pattern, Class, CharSequence, StringBuilder, StringBuffer. */
        STRING_VALUE,
        /** Fallback for unrecognized types. */
        DEFAULT(true);

        /**
         * True when a target of this kind may be a non-JDK class carrying
         * class/package-level bridge converter annotations (e.g.
         * {@code @JsonbTypeAdapter}). Built-in scalar/JDK kinds are false so
         * hot conversion paths skip bridge lookup with a single field load.
         */
        final boolean mayHaveBridgeConverter;

        Kind() {
            this(false);
        }

        Kind(boolean mayHaveBridgeConverter) {
            this.mayHaveBridgeConverter = mayHaveBridgeConverter;
        }
    }

    private TypeConverter() {}

    /**
     * Kinds whose wire forms TypeConverter owns structurally (issue #289):
     * they have no meaningful field or element mapping, so
     * {@code fromJqValue} routes them through {@link #convert} directly
     * like enums, rather than building a ClassMapping or ArrayMapping.
     * byte[] and char[] in particular must not reach ArrayMapping — their
     * wire forms are a Base64 string and a JSON string, not arrays.
     */
    static final java.util.Set<Kind> WIRE_SCALAR_KINDS = java.util.EnumSet.of(
            Kind.BYTE_ARRAY, Kind.CHAR_ARRAY,
            Kind.UTIL_DATE, Kind.SQL_DATE, Kind.SQL_TIME, Kind.CALENDAR,
            Kind.OPT_INT, Kind.OPT_LONG, Kind.OPT_DOUBLE,
            Kind.ATOMIC_BOOLEAN, Kind.ATOMIC_INT, Kind.ATOMIC_LONG, Kind.ATOMIC_REFERENCE,
            Kind.BYTE_BUFFER, Kind.BIT_SET, Kind.STRING_VALUE);

    /**
     * Value for a missing (empty or JSON {@code null}) document: empty
     * optionals, null references. Used by the strict byte overloads so a
     * top-level {@code Optional<T>} target binds {@link Optional#empty()}
     * instead of null (issue #296).
     *
     * @param type the target type
     * @return the missing-document value
     */
    static Object missingValue(Type type) {
        Class<?> raw = rawClass(type);
        if (raw == Optional.class) {
            return Optional.empty();
        }
        if (raw == java.util.OptionalInt.class) {
            return java.util.OptionalInt.empty();
        }
        if (raw == java.util.OptionalLong.class) {
            return java.util.OptionalLong.empty();
        }
        if (raw == java.util.OptionalDouble.class) {
            return java.util.OptionalDouble.empty();
        }
        return null;
    }

    /**
     * Resolve the conversion kind for a target type at introspection time.
     * This replaces the if/else chain in the old toJava() with a single
     * enum constant that can be dispatched via switch.
     *
     * @param targetType  the raw target class
     * @param genericType the generic type (may carry type arguments)
     * @return the resolved conversion kind
     */
    public static Kind resolveKind(Class<?> targetType, Type genericType) {
        if (targetType == Optional.class) return Kind.OPTIONAL;
        // byte[]/char[] have their own wire forms (issue #289): Base64 string
        // and JSON string respectively, BEFORE the generic array kind.
        if (targetType == byte[].class) return Kind.BYTE_ARRAY;
        if (targetType == char[].class) return Kind.CHAR_ARRAY;
        if (targetType.isArray()) return Kind.ARRAY;
        if (JqValue.class.isAssignableFrom(targetType)) return Kind.JQ_VALUE;
        if (targetType == String.class) return Kind.STRING;
        if (targetType == int.class || targetType == Integer.class) return Kind.INT;
        if (targetType == long.class || targetType == Long.class) return Kind.LONG;
        if (targetType == double.class || targetType == Double.class) return Kind.DOUBLE;
        if (targetType == boolean.class || targetType == Boolean.class) return Kind.BOOLEAN;
        if (targetType == float.class || targetType == Float.class) return Kind.FLOAT;
        if (targetType == short.class || targetType == Short.class) return Kind.SHORT;
        if (targetType == byte.class || targetType == Byte.class) return Kind.BYTE;
        if (targetType == char.class || targetType == Character.class) return Kind.CHAR;
        if (targetType == BigDecimal.class) return Kind.BIG_DECIMAL;
        if (targetType == java.math.BigInteger.class) return Kind.BIG_INTEGER;
        if (targetType == java.time.Instant.class) return Kind.INSTANT;
        if (targetType == java.time.LocalDate.class) return Kind.LOCAL_DATE;
        if (targetType == java.time.LocalTime.class) return Kind.LOCAL_TIME;
        if (targetType == java.time.LocalDateTime.class) return Kind.LOCAL_DATE_TIME;
        if (targetType == java.time.OffsetDateTime.class) return Kind.OFFSET_DATE_TIME;
        if (targetType == java.time.ZonedDateTime.class) return Kind.ZONED_DATE_TIME;
        if (targetType == java.time.Duration.class) return Kind.DURATION;
        if (targetType == java.time.Period.class) return Kind.PERIOD;
        if (targetType == java.time.Year.class) return Kind.YEAR;
        if (targetType == java.time.YearMonth.class) return Kind.YEAR_MONTH;
        if (targetType == java.time.MonthDay.class) return Kind.MONTH_DAY;
        if (targetType == java.time.OffsetTime.class) return Kind.OFFSET_TIME;
        if (targetType == java.time.ZoneId.class) return Kind.ZONE_ID;
        if (targetType == java.time.ZoneOffset.class) return Kind.ZONE_OFFSET;
        if (targetType == UUID.class) return Kind.UUID;
        if (targetType == java.net.URI.class) return Kind.URI;
        if (targetType == java.net.URL.class) return Kind.URL;
        // Standard JDK types (issue #289): legacy date/time, primitive
        // optionals, atomics and string-coded value types mirror
        // jackson-databind + jdk8/jsr310 module wire forms.
        if (targetType == java.util.Date.class || targetType == java.sql.Timestamp.class) {
            return Kind.UTIL_DATE;
        }
        if (targetType == java.sql.Date.class) return Kind.SQL_DATE;
        if (targetType == java.sql.Time.class) return Kind.SQL_TIME;
        if (targetType == java.util.Calendar.class || targetType == java.util.GregorianCalendar.class) {
            return Kind.CALENDAR;
        }
        if (targetType == java.util.OptionalInt.class) return Kind.OPT_INT;
        if (targetType == java.util.OptionalLong.class) return Kind.OPT_LONG;
        if (targetType == java.util.OptionalDouble.class) return Kind.OPT_DOUBLE;
        if (targetType == java.util.concurrent.atomic.AtomicBoolean.class) return Kind.ATOMIC_BOOLEAN;
        if (targetType == java.util.concurrent.atomic.AtomicInteger.class) return Kind.ATOMIC_INT;
        if (targetType == java.util.concurrent.atomic.AtomicLong.class) return Kind.ATOMIC_LONG;
        if (targetType == java.util.concurrent.atomic.AtomicReference.class) {
            return Kind.ATOMIC_REFERENCE;
        }
        if (targetType == java.nio.ByteBuffer.class) return Kind.BYTE_BUFFER;
        if (targetType == java.util.BitSet.class) return Kind.BIT_SET;
        if (java.net.InetAddress.class.isAssignableFrom(targetType)) return Kind.STRING_VALUE;
        if (targetType == java.net.InetSocketAddress.class) return Kind.STRING_VALUE;
        if (targetType == java.nio.file.Path.class) return Kind.STRING_VALUE;
        if (targetType == java.io.File.class) return Kind.STRING_VALUE;
        if (targetType == java.util.Locale.class) return Kind.STRING_VALUE;
        if (targetType == java.util.Currency.class) return Kind.STRING_VALUE;
        if (targetType == java.util.TimeZone.class) return Kind.STRING_VALUE;
        if (targetType == java.util.regex.Pattern.class) return Kind.STRING_VALUE;
        if (targetType == Class.class) return Kind.STRING_VALUE;
        if (targetType == StringBuilder.class || targetType == StringBuffer.class) return Kind.STRING_VALUE;
        if (targetType == CharSequence.class) return Kind.STRING_VALUE;
        if (targetType == List.class || targetType == ArrayList.class
                || targetType == java.util.Collection.class || targetType == Iterable.class
                || List.class.isAssignableFrom(targetType)
                || java.util.Queue.class.isAssignableFrom(targetType)) return Kind.LIST;
        if (targetType == Set.class || targetType == HashSet.class
                || targetType == LinkedHashSet.class || targetType == SortedSet.class
                || targetType == TreeSet.class || targetType == EnumSet.class
                || targetType == java.util.NavigableSet.class
                || Set.class.isAssignableFrom(targetType)) return Kind.SET;
        if (targetType == Map.class || targetType == LinkedHashMap.class || targetType == HashMap.class
                || targetType == java.util.TreeMap.class || targetType == java.util.SortedMap.class
                || targetType == java.util.NavigableMap.class
                || Map.class.isAssignableFrom(targetType)) return Kind.MAP;
        if (targetType.isEnum()) return Kind.ENUM;
        if (targetType.isRecord()) return Kind.RECORD;
        if (targetType.isAnnotationPresent(JqMapped.class)) return Kind.RECORD; // POJOs with @JqMapped use the mapper
        return Kind.DEFAULT;
    }

    /**
     * True when the value is absent: Java null (missing key) or JSON null.
     * Both bind null for reference targets.
     *
     * @param value the JqValue to test (may be null)
     * @return true for null or {@code JqNull}
     */
    static boolean isNull(JqValue value) {
        return value == null || value instanceof io.hyperfoil.tools.jjq.value.JqNull;
    }

    /**
     * True when the target is a JVM primitive (null cannot bind; the
     * zero-value applies instead).
     *
     * @param targetType the raw target class (may be null)
     * @return true for primitive targets
     */
    static boolean isPrimitive(Class<?> targetType) {
        return targetType != null && targetType.isPrimitive();
    }

    /**
     * Convert a JqValue to the target Java type using the pre-resolved kind.
     * Single switch dispatch -- no if/else chains, no lambda classes.
     *
     * @param value       the JqValue to convert (may be null)
     * @param kind        the pre-resolved conversion kind
     * @param targetType  the raw target class
     * @param genericType the generic type (may carry type arguments)
     * @param mapper      the mapper for nested record conversions
     * @return the converted Java value
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static Object convert(JqValue value, Kind kind, Class<?> targetType, Type genericType, JqMapper mapper) {
        ValueConverter<?> override = resolveDeserConverter(targetType, genericType, kind, mapper);
        if (override != null) {
            return ((ValueConverter) override).fromJqValue(
                    value == null ? JqNull.NULL : value, mapper);
        }
        return convertNoOverride(value, kind, targetType, genericType, mapper);
    }

    /**
     * Resolve a mapper-registered or bridge-declared deserialization converter
     * for {@code (targetType, genericType)}, or null when built-in conversion
     * applies. Hoisted out of collection/map/array element loops so element
     * types pay at most one lookup per container.
     */
    private static ValueConverter<?> resolveDeserConverter(
            Class<?> targetType, Type genericType, Kind kind, JqMapper mapper) {
        if (mapper == null) return null;
        // Mapper-registered converters (issue #288) intercept before every
        // built-in kind: field values, collection elements and map keys
        // resolve through the registry with their declared target type.
        if (mapper.hasRegisteredConverters()) {
            ValueConverter<?> registered = mapper.registeredConverter(targetType);
            if (registered != null) return registered;
        }
        if (mapper.hasBridgeTypeConverters()
                && (mapper.bridgeConvertsBuiltinTypes()
                        || mayHaveBridgeTypeConverter(targetType, kind))) {
            ValueConverter<?> bridged = mapper.bridgeTypeConverterFor(genericType, targetType);
            if (bridged != null && bridged.supportsDeserialization()) {
                return bridged;
            }
        }
        return null;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object convertNoOverride(JqValue value, Kind kind, Class<?> targetType,
            Type genericType, JqMapper mapper) {
        return switch (kind) {
            case OPTIONAL -> {
                if (value == null || value instanceof JqNull) yield Optional.empty();
                Type elementType = extractTypeArgument(genericType, 0);
                Class<?> elementClass = rawClass(elementType);
                Kind innerKind = resolveKind(elementClass, elementType);
                yield Optional.ofNullable(convert(value, innerKind, elementClass, elementType, mapper));
            }
            case JQ_VALUE -> (value == null || value instanceof JqNull) ? defaultValue(targetType) : value;
            case STRING -> {
                if (value == null || value instanceof JqNull) yield null;
                if (value.isContainer()) throw mismatch(JqValue.Type.STRING, "String", value);
                String source = value.sourceText();
                if (source != null) yield source;
                yield value instanceof JqString s ? s.stringValue() : value.toJsonString();
            }
            case INT -> {
                if (isNull(value) && !isPrimitive(targetType)) yield null;
                yield coerceInt(value);
            }
            case LONG -> {
                if (isNull(value) && !isPrimitive(targetType)) yield null;
                yield coerceLong(value, "long");
            }
            case DOUBLE -> {
                if (isNull(value) && !isPrimitive(targetType)) yield null;
                yield coerceDouble(value, "double", mapper != null && mapper.preserveFloatingDecimal());
            }
            case FLOAT -> {
                if (isNull(value) && !isPrimitive(targetType)) yield null;
                yield coerceFloat(value, mapper != null && mapper.preserveFloatingDecimal());
            }
            case BOOLEAN -> {
                if (isNull(value) && !isPrimitive(targetType)) yield null;
                yield coerceBoolean(value);
            }
            case SHORT -> {
                if (isNull(value) && !isPrimitive(targetType)) yield null;
                yield coerceShort(value);
            }
            case BYTE -> {
                if (isNull(value) && !isPrimitive(targetType)) yield null;
                yield coerceByte(value);
            }
            case CHAR -> {
                if (isNull(value) && !isPrimitive(targetType)) yield null;
                yield coerceChar(value);
            }
            case BIG_DECIMAL -> {
                yield coerceBigDecimal(value);
            }
            case BIG_INTEGER -> {
                yield coerceBigInteger(value);
            }
            case UUID -> {
                yield coerceUuid(value);
            }
            case URI -> {
                yield coerceUri(value);
            }
            case URL -> {
                yield coerceUrl(value);
            }
            case INSTANT -> {
                yield coerceInstant(value);
            }
            case LOCAL_DATE -> {
                yield coerceLocalDate(value, mapper != null && mapper.isWriteDatesAsTimestamps());
            }
            case LOCAL_TIME -> {
                yield coerceLocalTime(value, mapper != null && mapper.isWriteDatesAsTimestamps());
            }
            case LOCAL_DATE_TIME -> {
                yield coerceLocalDateTime(value, mapper != null && mapper.isWriteDatesAsTimestamps());
            }
            case OFFSET_DATE_TIME -> {
                yield coerceOffsetDateTime(value, mapper != null ? mapper.defaultTimeZone() : java.time.ZoneOffset.UTC);
            }
            case ZONED_DATE_TIME -> {
                yield coerceZonedDateTime(value, mapper != null ? mapper.defaultTimeZone() : java.time.ZoneOffset.UTC);
            }
            case DURATION -> {
                yield coerceDuration(value);
            }
            case PERIOD -> {
                yield coercePeriod(value);
            }
            case YEAR -> {
                yield coerceYear(value);
            }
            case YEAR_MONTH -> {
                yield coerceYearMonth(value, mapper != null && mapper.isWriteDatesAsTimestamps());
            }
            case MONTH_DAY -> {
                yield coerceMonthDay(value, mapper != null && mapper.isWriteDatesAsTimestamps());
            }
            case OFFSET_TIME -> {
                yield coerceOffsetTime(value, mapper != null && mapper.isWriteDatesAsTimestamps());
            }
            case ZONE_ID -> {
                yield coerceZoneId(value);
            }
            case ZONE_OFFSET -> {
                yield coerceZoneOffset(value);
            }
            case LIST -> {
                if (value == null || value instanceof JqNull) yield null;
                Type elementType = extractTypeArgument(genericType, 0);
                Class<?> elementClass = rawClass(elementType);
                if (!(value instanceof JqArray) && mapper.isAcceptSingleValueAsArray()) {
                    java.util.Collection<Object> single = newListFor(targetType, 1);
                    try {
                        single.add(convert(value, resolveKind(elementClass, elementType),
                                elementClass, elementType, mapper));
                    } catch (JqMapperException e) {
                        throw e.prependPath(0);
                    }
                    yield single;
                }
                if (!(value instanceof JqArray arr)) {
                    throw mismatch(JqValue.Type.ARRAY, "array for " + listTarget(targetType, genericType), value);
                }
                int n = arr.size();
                java.util.Collection<Object> out = newListFor(targetType, n);
                if (n == 0) yield out;
                Kind innerKind = resolveKind(elementClass, elementType);
                ValueConverter<?> elemConv = resolveDeserConverter(elementClass, elementType, innerKind, mapper);
                if (elemConv != null) {
                    for (int i = 0; i < n; i++) {
                        try {
                            JqValue elem = arr.get(i);
                            out.add(((ValueConverter) elemConv).fromJqValue(
                                    elem == null ? JqNull.NULL : elem, mapper));
                        } catch (JqMapperException e) {
                            throw e.prependPath(i);
                        }
                    }
                } else {
                    for (int i = 0; i < n; i++) {
                        try {
                            out.add(convertNoOverride(arr.get(i), innerKind, elementClass, elementType, mapper));
                        } catch (JqMapperException e) {
                            throw e.prependPath(i);
                        }
                    }
                }
                yield out;
            }
            case SET -> {
                Type elementType = extractTypeArgument(genericType, 0);
                Class<?> elementClass = rawClass(elementType);
                if (value == null || value instanceof JqNull) yield null;
                if (!(value instanceof JqArray) && mapper.isAcceptSingleValueAsArray()) {
                    java.util.Set<Object> single = newSetFor(targetType, elementClass, 1);
                    try {
                        single.add(convert(value, resolveKind(elementClass, elementType),
                                elementClass, elementType, mapper));
                    } catch (JqMapperException e) {
                        throw e.prependPath(0);
                    }
                    yield single;
                }
                if (!(value instanceof JqArray arr)) {
                    throw mismatch(JqValue.Type.ARRAY, "array for " + setTarget(targetType, genericType), value);
                }
                int n = arr.size();
                java.util.Set<Object> set = newSetFor(targetType, elementClass, n);
                if (n == 0) yield set;
                Kind innerKind = resolveKind(elementClass, elementType);
                ValueConverter<?> elemConv = resolveDeserConverter(elementClass, elementType, innerKind, mapper);
                if (elemConv != null) {
                    for (int i = 0; i < n; i++) {
                        try {
                            JqValue elem = arr.get(i);
                            set.add(((ValueConverter) elemConv).fromJqValue(
                                    elem == null ? JqNull.NULL : elem, mapper));
                        } catch (JqMapperException e) {
                            throw e.prependPath(i);
                        }
                    }
                } else {
                    for (int i = 0; i < n; i++) {
                        try {
                            set.add(convertNoOverride(arr.get(i), innerKind, elementClass, elementType, mapper));
                        } catch (JqMapperException e) {
                            throw e.prependPath(i);
                        }
                    }
                }
                yield set;
            }
            case MAP -> {
                if (value == null || value instanceof JqNull) yield null;
                if (!(value instanceof JqObject obj)) {
                    throw mismatch(JqValue.Type.OBJECT, "object for " + mapTarget(targetType, genericType), value);
                }
                // Map keys convert per the declared key type (issue #284):
                // JSON keys are always strings, so non-String keys parse
                // from their wire form — scalars coerce (Jackson accepts
                // "1" for Integer keys), UUID/java.time parse, and enums
                // resolve through the same wire-name-first path as values.
                Type keyType = extractTypeArgument(genericType, 0);
                Class<?> keyClass = rawClass(keyType);
                int n = obj.size();
                Map<Object, Object> map = newMapFor(targetType, keyClass, n);
                if (n == 0) yield map;
                Kind keyKind = resolveKind(keyClass, keyType);
                Type valueType = extractTypeArgument(genericType, 1);
                Class<?> valueClass = rawClass(valueType);
                Kind innerKind = resolveKind(valueClass, valueType);
                // Raw Map/Object keys stay in their wire (String) form
                // without JqString boxing (issue #284 review).
                boolean stringKeys = keyClass == String.class || keyClass == Object.class;
                ValueConverter<?> keyConv = stringKeys ? null
                        : resolveDeserConverter(keyClass, keyType, keyKind, mapper);
                ValueConverter<?> valConv = resolveDeserConverter(valueClass, valueType, innerKind, mapper);
                for (int i = 0; i < n; i++) {
                    try {
                        Object mapKey;
                        if (stringKeys) {
                            mapKey = obj.keyAt(i);
                        } else if (keyConv != null) {
                            mapKey = ((ValueConverter) keyConv).fromJqValue(JqString.of(obj.keyAt(i)), mapper);
                        } else {
                            mapKey = convertNoOverride(JqString.of(obj.keyAt(i)), keyKind, keyClass, keyType, mapper);
                        }
                        JqValue rawVal = obj.valueAt(i);
                        Object mapVal = valConv != null
                                ? ((ValueConverter) valConv).fromJqValue(
                                        rawVal == null ? JqNull.NULL : rawVal, mapper)
                                : convertNoOverride(rawVal, innerKind, valueClass, valueType, mapper);
                        map.put(mapKey, mapVal);
                    } catch (JqMapperException e) {
                        throw e.prependPath(obj.keyAt(i));
                    }
                }
                yield map;
            }
            case ARRAY -> {
                // Null arrays stay null (Jackson default); missing keys bind
                // null through the record/POJO leniency around this call.
                if (value == null || value instanceof JqNull) yield null;
                Class<?> component = targetType.getComponentType();
                Type componentType = genericType instanceof java.lang.reflect.GenericArrayType gat
                        ? gat.getGenericComponentType() : component;
                if (!(value instanceof JqArray) && mapper.isAcceptSingleValueAsArray()) {
                    Object single = java.lang.reflect.Array.newInstance(component, 1);
                    try {
                        java.lang.reflect.Array.set(single, 0,
                                convert(value, resolveKind(component, componentType),
                                        component, componentType, mapper));
                    } catch (JqMapperException e) {
                        throw e.prependPath(0);
                    }
                    yield single;
                }
                if (!(value instanceof JqArray arr)) {
                    throw mismatch(JqValue.Type.ARRAY, "array for " + targetType.getSimpleName(), value);
                }
                int n = arr.size();
                Object result = java.lang.reflect.Array.newInstance(component, n);
                if (n == 0) yield result;
                // Generic array components keep their type arguments (issue
                // #283): Page<Order>[] elements bind T=Order instead of
                // erasing through the raw component class.
                Kind innerKind = resolveKind(component, componentType);
                ValueConverter<?> elemConv = resolveDeserConverter(component, componentType, innerKind, mapper);
                boolean rejectPrimNull = mapper.isFailOnNullForPrimitives() && component.isPrimitive();
                for (int i = 0; i < n; i++) {
                    try {
                        JqValue elem = arr.get(i);
                        if (rejectPrimNull && elem instanceof JqNull) {
                            throw new JqMapperException(
                                    "Cannot bind null to primitive array element");
                        }
                        Object converted = elemConv != null
                                ? ((ValueConverter) elemConv).fromJqValue(
                                        elem == null ? JqNull.NULL : elem, mapper)
                                : convertNoOverride(elem, innerKind, component, componentType, mapper);
                        java.lang.reflect.Array.set(result, i, converted);
                    } catch (JqMapperException e) {
                        throw e.prependPath(i);
                    }
                }
                yield result;
            }
            case ENUM -> {
                if (value == null || value instanceof JqNull) yield null;
                @SuppressWarnings({"unchecked", "rawtypes"})
                EnumBinding compiled = mapper.compiledEnumBinding((Class) targetType);
                if (compiled != null) yield compiled.read(value, mapper);
                java.util.Optional<EnumHandlers> handlers = mapper.enumHandlers(targetType);
                if (handlers.isPresent() && handlers.get().creator() != null) {
                    yield invokeCreator(handlers.get(), value, targetType, mapper);
                }
                String defaultConstant = handlers.isPresent()
                        ? handlers.get().defaultConstant() : null;
                if (value instanceof JqString s) {
                    // Wire names first (issue #95.1), then @JsonValue
                    // accessor reverse lookup (issue #290), then constant
                    // names.
                    if (handlers.isPresent()) {
                        for (var entry : handlers.get().wireNames().entrySet()) {
                            if (entry.getValue().equals(s.stringValue())) {
                                yield Enum.valueOf((Class<? extends Enum>) targetType, entry.getKey());
                            }
                        }
                    }
                    // @JsonValue accessor reverse lookup: invoke the accessor
                    // on each constant and compare — completely separate from
                    // the @JsonProperty wireNames above (which drive the ser
                    // fallback), so @JsonValue + @JsonCreator co-own deser
                    // without polluting the wireNames map the Quarkus enum
                    // binding emitter iterates.
                    if (handlers.isPresent() && handlers.get().valueAccessor() != null
                            && handlers.get().creator() == null) {
                        for (Object constant : targetType.getEnumConstants()) {
                            try {
                                Object result = handlers.get().valueAccessor().invoke(constant);
                                if (result != null && String.valueOf(result).equals(s.stringValue())) {
                                    yield (Enum<?>) constant;
                                }
                            } catch (java.lang.reflect.InvocationTargetException
                                    | IllegalAccessException ignored) {
                                // Skip this constant on accessor failure.
                            }
                        }
                    }
                    EnumLeniency leniency =
                            handlers.isPresent() ? handlers.get().leniency() : null;
                    if (leniency != null) {
                        String constant = leniency.normalizedWire().get(
                                normalizeWire(s.stringValue(), leniency.normalizations()));
                        if (constant != null) {
                            yield Enum.valueOf((Class<? extends Enum>) targetType, constant);
                        }
                        if (leniency.onUnknown() == JqEnum.OnUnknown.NULL) {
                            // Exact constant-name fallback first, then mapper-wide
                            // case-insensitive match before returning null.
                            try {
                                yield Enum.valueOf((Class<? extends Enum>) targetType, s.stringValue());
                            } catch (IllegalArgumentException e) {
                                if (mapper.isAcceptCaseInsensitiveEnums()) {
                                    Enum<?> hit = caseInsensitiveEnum(targetType, handlers,
                                            s.stringValue());
                                    if (hit != null) yield hit;
                                }
                                yield null;
                            }
                        }
                    }
                    try {
                        yield Enum.valueOf((Class<? extends Enum>) targetType, s.stringValue());
                    } catch (IllegalArgumentException e) {
                        if (mapper.isAcceptCaseInsensitiveEnums()) {
                            Enum<?> hit = caseInsensitiveEnum(targetType, handlers,
                                    s.stringValue());
                            if (hit != null) yield hit;
                        }
                        if (defaultConstant != null) {
                            // @JsonEnumDefaultValue fallback for unknown
                            // string values (issue #292).
                            yield Enum.valueOf((Class<? extends Enum>) targetType,
                                    defaultConstant);
                        }
                        if (mapper.isReadUnknownEnumValuesAsNull()) yield null;
                        throw unknownEnum(targetType, s.stringValue());
                    }
                }
                // Number input also participates in wire-name reverse
                // lookup (issue #290): a @JsonValue int getCode() accessor
                // stores wire name "200", and JSON 200 must find it the
                // same as "200" would.
                if (value instanceof JqNumber) {
                    String numberText = value.sourceText() != null
                            ? value.sourceText()
                            : value.toJsonString();
                    if (handlers.isPresent()) {
                        for (var entry : handlers.get().wireNames().entrySet()) {
                            if (entry.getValue().equals(numberText)) {
                                yield Enum.valueOf((Class<? extends Enum>) targetType, entry.getKey());
                            }
                        }
                    }
                    // @JsonValue accessor reverse lookup (issue #290): a
                    // {@code @JsonValue int getCode()} produces 200 on wire;
                    // JSON 200 must find the same constant 200 would.
                    if (handlers.isPresent() && handlers.get().valueAccessor() != null
                            && handlers.get().creator() == null) {
                        for (Object constant : targetType.getEnumConstants()) {
                            try {
                                Object result = handlers.get().valueAccessor().invoke(constant);
                                if (result != null
                                        && String.valueOf(result).equals(numberText)) {
                                    yield (Enum<?>) constant;
                                }
                            } catch (java.lang.reflect.InvocationTargetException
                                    | IllegalAccessException ignored) {
                                // Skip on accessor failure.
                            }
                        }
                        // No constant matched. A numeric @JsonValue enum owns
                        // a numeric wire shape, so this is an unknown VALUE,
                        // not a shape mismatch (issue #292 review): apply the
                        // enum's unknown policy.
                        if (isNumeric(handlers.get().valueAccessor().getReturnType())) {
                            EnumLeniency numericLeniency = handlers.get().leniency();
                            if (numericLeniency != null
                                    && numericLeniency.onUnknown() == JqEnum.OnUnknown.NULL) {
                                yield null;
                            }
                            if (defaultConstant != null) {
                                yield Enum.valueOf((Class<? extends Enum>) targetType,
                                        defaultConstant);
                            }
                            if (mapper.isReadUnknownEnumValuesAsNull()) {
                                yield null;
                            }
                            throw unknownEnum(targetType, numberText);
                        }
                    }
                }
                // Numbers/booleans/containers that matched no wire name,
                // @JsonValue accessor or creator are shape mismatches —
                // silently binding null hid producer bugs (issue #292).
                throw mismatch(JqValue.Type.STRING, targetType.getSimpleName(), value);
            }
            case RECORD -> {
                if (value == null || value instanceof JqNull) yield null;
                yield bindRecord(value, targetType, genericType, mapper);
            }
            case BYTE_ARRAY -> {
                if (value == null || value instanceof JqNull) yield null;
                if (value instanceof JqString s) {
                    // Strict decoding (#289 review): strip CR/LF from
                    // line-broken producers, then use the standard decoder
                    // so invalid characters throw — MIME silently skips
                    // everything outside the alphabet.
                    String cleaned = s.stringValue().replace("\r", "").replace("\n", "");
                    try {
                        yield java.util.Base64.getDecoder().decode(cleaned);
                    } catch (IllegalArgumentException e) {
                        throw mismatch(JqValue.Type.STRING, "byte[] (Base64)", value);
                    }
                }
                if (value instanceof JqArray arr) {
                    // Legacy wire form (pre-#289): JSON number array. Kept as
                    // accepted input so old producers keep working.
                    byte[] out = new byte[arr.size()];
                    for (int i = 0; i < out.length; i++) {
                        try {
                            out[i] = coerceByte(arr.get(i));
                        } catch (JqMapperException e) {
                            throw e.prependPath(i);
                        }
                    }
                    yield out;
                }
                throw mismatch(JqValue.Type.STRING, "byte[] (Base64)", value);
            }
            case CHAR_ARRAY -> {
                if (value == null || value instanceof JqNull) yield null;
                if (!(value instanceof JqString s)) {
                    throw mismatch(JqValue.Type.STRING, "char[]", value);
                }
                yield s.stringValue().toCharArray();
            }
            case UTIL_DATE -> {
                if (value == null || value instanceof JqNull) yield null;
                if (value instanceof JqNumber n) {
                    long millis = coerceLong(n, targetType.getSimpleName());
                    yield targetType == java.sql.Timestamp.class && !targetType.equals(java.util.Date.class)
                            ? new java.sql.Timestamp(millis)
                            : new java.util.Date(millis);
                }
                if (value instanceof JqString s && !value.isContainer()) {
                    String text = s.stringValue();
                    // Numeric strings (map keys) parse as epoch millis.
                    if (!text.isEmpty() && (text.charAt(0) >= '0' && text.charAt(0) <= '9'
                            || text.charAt(0) == '-')) {
                        try {
                            long millis = Long.parseLong(text);
                            yield targetType == java.sql.Timestamp.class
                                    ? new java.sql.Timestamp(millis)
                                    : new java.util.Date(millis);
                        } catch (NumberFormatException e) {
                            // fall through to Instant parse
                        }
                    }
                    try {
                        long millis = java.time.Instant.parse(text).toEpochMilli();
                        yield targetType == java.sql.Timestamp.class
                                ? new java.sql.Timestamp(millis)
                                : new java.util.Date(millis);
                    } catch (java.time.format.DateTimeParseException e) {
                        throw new JqMapperException(
                                "Cannot parse '" + text + "' as epoch millis or ISO instant"
                                + " for " + targetType.getName(), e);
                    }
                }
                throw mismatch(JqValue.Type.NUMBER, targetType.getSimpleName(), value);
            }
            case SQL_DATE -> {
                if (value == null || value instanceof JqNull) yield null;
                if (value instanceof JqNumber n) {
                    yield new java.sql.Date(coerceLong(n, "java.sql.Date"));
                }
                if (value instanceof JqString s) {
                    try {
                        yield java.sql.Date.valueOf(s.stringValue());
                    } catch (IllegalArgumentException e) {
                        throw new JqMapperException(
                                "Cannot parse '" + s.stringValue() + "' as yyyy-MM-dd"
                                + " for java.sql.Date", e);
                    }
                }
                throw mismatch(JqValue.Type.STRING, "java.sql.Date (yyyy-MM-dd)", value);
            }
            case SQL_TIME -> {
                if (value == null || value instanceof JqNull) yield null;
                if (value instanceof JqNumber n) {
                    yield new java.sql.Time(coerceLong(n, "java.sql.Time"));
                }
                if (value instanceof JqString s) {
                    try {
                        yield java.sql.Time.valueOf(s.stringValue());
                    } catch (IllegalArgumentException e) {
                        throw new JqMapperException(
                                "Cannot parse '" + s.stringValue() + "' as HH:mm:ss"
                                + " for java.sql.Time", e);
                    }
                }
                throw mismatch(JqValue.Type.STRING, "java.sql.Time (HH:mm:ss)", value);
            }
            case CALENDAR -> {
                if (value == null || value instanceof JqNull) yield null;
                java.util.TimeZone customTz = mapper != null && mapper.hasCustomDefaultTimeZone()
                        ? java.util.TimeZone.getTimeZone(mapper.defaultTimeZone()) : null;
                java.util.Calendar calendar;
                if (customTz != null) {
                    calendar = targetType == java.util.GregorianCalendar.class
                            ? new java.util.GregorianCalendar(customTz)
                            : java.util.Calendar.getInstance(customTz);
                } else {
                    calendar = targetType == java.util.GregorianCalendar.class
                            ? new java.util.GregorianCalendar()
                            : java.util.Calendar.getInstance();
                }
                if (value instanceof JqNumber n) {
                    calendar.setTimeInMillis(coerceLong(n, targetType.getSimpleName()));
                    yield calendar;
                }
                if (value instanceof JqString s) {
                    String text = s.stringValue();
                    try {
                        calendar.setTimeInMillis(Long.parseLong(text));
                    } catch (NumberFormatException e) {
                        try {
                            calendar.setTimeInMillis(
                                    java.time.Instant.parse(text).toEpochMilli());
                        } catch (java.time.format.DateTimeParseException e2) {
                            throw new JqMapperException(
                                    "Cannot parse '" + text + "' as epoch millis or ISO instant"
                                    + " for " + targetType.getName(), e2);
                        }
                    }
                    yield calendar;
                }
                throw mismatch(JqValue.Type.NUMBER, targetType.getSimpleName(), value);
            }
            case OPT_INT -> {
                if (value == null || value instanceof JqNull) yield java.util.OptionalInt.empty();
                yield java.util.OptionalInt.of(coerceInt(value));
            }
            case OPT_LONG -> {
                if (value == null || value instanceof JqNull) yield java.util.OptionalLong.empty();
                yield java.util.OptionalLong.of(coerceLong(value, "long"));
            }
            case OPT_DOUBLE -> {
                if (value == null || value instanceof JqNull) yield java.util.OptionalDouble.empty();
                yield java.util.OptionalDouble.of(coerceDouble(value, "double"));
            }
            case ATOMIC_BOOLEAN -> {
                if (value == null || value instanceof JqNull) yield null;
                yield new java.util.concurrent.atomic.AtomicBoolean(coerceBoolean(value));
            }
            case ATOMIC_INT -> {
                if (value == null || value instanceof JqNull) yield null;
                yield new java.util.concurrent.atomic.AtomicInteger(coerceInt(value));
            }
            case ATOMIC_LONG -> {
                if (value == null || value instanceof JqNull) yield null;
                yield new java.util.concurrent.atomic.AtomicLong(coerceLong(value, "long"));
            }
            case ATOMIC_REFERENCE -> {
                if (value == null || value instanceof JqNull) yield null;
                Type inner = extractTypeArgument(genericType, 0);
                Class<?> elementClass = inner instanceof Class<?> c
                        ? c : rawClass(inner);
                yield new java.util.concurrent.atomic.AtomicReference<>(
                        convert(value, resolveKind(elementClass, inner), elementClass, inner, mapper));
            }
            case BYTE_BUFFER -> {
                if (value == null || value instanceof JqNull) yield null;
                if (value instanceof JqString s) {
                    String cleaned = s.stringValue().replace("\r", "").replace("\n", "");
                    try {
                        yield java.nio.ByteBuffer.wrap(
                                java.util.Base64.getDecoder().decode(cleaned));
                    } catch (IllegalArgumentException e) {
                        throw mismatch(JqValue.Type.STRING, "ByteBuffer (Base64)", value);
                    }
                }
                throw mismatch(JqValue.Type.STRING, "ByteBuffer (Base64)", value);
            }
            case BIT_SET -> {
                if (value == null || value instanceof JqNull) yield null;
                if (value instanceof JqArray arr) {
                    java.util.BitSet out = new java.util.BitSet();
                    for (int i = 0; i < arr.size(); i++) {
                        try {
                            int bit = coerceInt(arr.get(i));
                            if (bit < 0) {
                                throw new JqMapperException(
                                        "BitSet bit index must be >= 0, got " + bit);
                            }
                            if (bit > MAX_BITSET_INDEX) {
                                throw new JqMapperException(
                                        "BitSet bit index exceeds the safe limit of "
                                        + MAX_BITSET_INDEX + ": " + bit);
                            }
                            out.set(bit);
                        } catch (JqMapperException e) {
                            throw e.prependPath(i);
                        }
                    }
                    yield out;
                }
                throw mismatch(JqValue.Type.ARRAY, "BitSet [set-bit indices]", value);
            }
            case STRING_VALUE -> {
                if (value == null || value instanceof JqNull) yield null;
                if (!(value instanceof JqString s)) {
                    throw mismatch(JqValue.Type.STRING, targetType.getName(), value);
                }
                yield fromStringWire(s.stringValue(), targetType);
            }
            case DEFAULT -> convertDefault(value, targetType, genericType, mapper);
        };
    }

    /**
     * Deserialization for the string-coded JDK value types (issue #289):
     * single JSON string in a type-specific text form, mirroring the
     * matching jackson-databind deserializers.
     *
     * <p><strong>Security:</strong> these are sharp, JDK-backed types.
     * {@code Pattern} compiles attacker-controlled regexes (ReDoS),
     * {@code File}/{@code Path} carry attacker-controlled paths (path
     * traversal; no filesystem access happens here), {@code Class} performs
     * classpath probing (loaded with {@code initialize=false}, so no static
     * initializers run), and {@code InetAddress} accepts IP literals only
     * (hostnames are rejected before a blocking DNS lookup); unresolved
     * {@code InetSocketAddress} values never resolve. Prefer DTOs with
     * constrained shapes when the source is untrusted.</p>
     */
    private static Object fromStringWire(String s, Class<?> targetType) {
        try {
            if (targetType == java.nio.file.Path.class) return java.nio.file.Paths.get(s);
            if (targetType == java.io.File.class) return new java.io.File(s);
            if (targetType == java.util.Locale.class) return parseLocale(s);
            if (targetType == java.util.Currency.class) return java.util.Currency.getInstance(s);
            if (java.util.TimeZone.class.isAssignableFrom(targetType)) return java.util.TimeZone.getTimeZone(s);
            if (targetType == java.net.InetSocketAddress.class) return parseInetSocketAddress(s);
            if (targetType == java.util.regex.Pattern.class) return java.util.regex.Pattern.compile(s);
            if (targetType == Class.class) {
                // No static initializers on untrusted input (issue #289
                // review): initialize=false mirrors Jackson. Primitive
                // names round-trip via Class.getName().
                switch (s) {
                    case "int" -> { return int.class; }
                    case "long" -> { return long.class; }
                    case "double" -> { return double.class; }
                    case "float" -> { return float.class; }
                    case "boolean" -> { return boolean.class; }
                    case "short" -> { return short.class; }
                    case "byte" -> { return byte.class; }
                    case "char" -> { return char.class; }
                    case "void" -> { return void.class; }
                }
                ClassLoader cl = Thread.currentThread().getContextClassLoader();
                if (cl == null) cl = TypeConverter.class.getClassLoader();
                return Class.forName(s, false, cl);
            }
            if (targetType == StringBuilder.class) return new StringBuilder(s);
            if (targetType == StringBuffer.class) return new StringBuffer(s);
            if (CharSequence.class.isAssignableFrom(targetType)) return s;
            if (java.net.InetAddress.class.isAssignableFrom(targetType)) {
                return parseInetAddress(s, targetType);
            }
        } catch (JqMapperException e) {
            throw e;
        } catch (Exception e) {
            throw new JqMapperException(
                    "Cannot decode '" + s + "' into " + targetType.getName() + ": " + e, e);
        }
        throw new JqMapperException("Unsupported string-coded type: " + targetType.getName());
    }

    /**
     * Parse an IP literal without ever invoking DNS. IPv4 is validated here
     * (leading zeros rejected, exact four octets) and built with
     * {@link java.net.InetAddress#getByAddress(byte[])}; IPv6 is validated
     * for literal characters and passed to {@code getByName} in bracket form,
     * which guarantees the JDK takes its literal parser rather than the
     * hostname/DNS path.
     */
    private static java.net.InetAddress parseInetAddress(String s, Class<?> targetType) {
        byte[] ipv4 = ipv4Literal(s);
        String ipv6 = ipv4 == null ? ipv6Literal(s) : null;
        if (ipv4 == null && ipv6 == null) {
            throw new IllegalArgumentException("Refusing DNS resolution for '" + s
                    + "'; InetAddress binding accepts IP literals only");
        }
        if (targetType == java.net.Inet4Address.class) {
            if (ipv4 == null) {
                throw new IllegalArgumentException("Not an IPv4 address: " + s);
            }
            try {
                return java.net.InetAddress.getByAddress(ipv4);
            } catch (java.net.UnknownHostException e) {
                throw new IllegalArgumentException("Malformed IPv4 address: " + s, e);
            }
        }
        if (targetType == java.net.Inet6Address.class && ipv6 == null) {
            throw new IllegalArgumentException("Not an IPv6 address: " + s);
        }
        if (ipv4 != null) {
            try {
                return java.net.InetAddress.getByAddress(ipv4);
            } catch (java.net.UnknownHostException e) {
                throw new IllegalArgumentException("Malformed IPv4 address: " + s, e);
            }
        }
        try {
            java.net.InetAddress address = java.net.InetAddress.getByName("[" + ipv6 + "]");
            if (targetType == java.net.Inet6Address.class
                    && !(address instanceof java.net.Inet6Address)) {
                throw new IllegalArgumentException("Not an IPv6 address: " + s);
            }
            return address;
        } catch (java.net.UnknownHostException e) {
            throw new IllegalArgumentException("Malformed IPv6 address: " + s, e);
        }
    }

    /** Strict IPv4 dotted-quad; null for anything else (leading zeros rejected). */
    private static byte[] ipv4Literal(String s) {
        byte[] bytes = new byte[4];
        int part = 0;
        int value = 0;
        int digits = 0;
        char first = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                if (digits++ == 0) first = c;
                if (digits > 3) return null;
                value = value * 10 + (c - '0');
            } else if (c == '.') {
                if (!octetComplete(digits, value, first) || part > 2) return null;
                bytes[part++] = (byte) value;
                value = 0;
                digits = 0;
                first = 0;
            } else {
                return null;
            }
        }
        if (part != 3 || !octetComplete(digits, value, first)) return null;
        bytes[3] = (byte) value;
        return bytes;
    }

    private static boolean octetComplete(int digits, int value, char first) {
        return digits > 0 && value <= 255 && !(digits > 1 && first == '0');
    }

    /** Validated IPv6 literal (unbracketed), or null when not literal-shaped. */
    private static String ipv6Literal(String s) {
        String host = s;
        if (host.length() >= 2 && host.charAt(0) == '[' && host.charAt(host.length() - 1) == ']') {
            host = host.substring(1, host.length() - 1);
        }
        if (host.isEmpty()) return null;
        int firstColon = host.indexOf(':');
        if (firstColon < 0 || firstColon == host.lastIndexOf(':')) return null;
        int percent = host.indexOf('%');
        String address = percent >= 0 ? host.substring(0, percent) : host;
        if (percent >= 0 && !validZoneId(host.substring(percent + 1))) return null;
        for (int i = 0; i < address.length(); i++) {
            char c = address.charAt(i);
            if (!isAsciiHex(c) && c != ':' && c != '.') return null;
        }
        return host;
    }

    private static boolean validZoneId(String zone) {
        if (zone.isEmpty()) return false;
        for (int i = 0; i < zone.length(); i++) {
            char c = zone.charAt(i);
            boolean alphanumeric = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9');
            if (!(alphanumeric || c == '.' || c == '_' || c == '-' || c == '~')) {
                return false;
            }
        }
        return true;
    }

    private static boolean isAsciiHex(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    /** Locale from BCP-47 tag or legacy {@code en_US([_variant])} form. */
    private static java.util.Locale parseLocale(String s) {
        if (s.indexOf('_') >= 0) {
            String[] parts = s.split("_", -1);
            return parts.length == 2
                    ? new java.util.Locale(parts[0], parts[1])
                    : new java.util.Locale(parts[0], parts[1], parts[2]);
        }
        return java.util.Locale.forLanguageTag(s);
    }

    /** {@code host:port} (numeric IPv6 uses [brackets], mirroring Jackson). */
    private static java.net.InetSocketAddress parseInetSocketAddress(String s) {
        if (s.isEmpty()) throw new IllegalArgumentException("Empty InetSocketAddress");
        if (s.charAt(0) == '[') {
            int close = s.indexOf(']');
            if (close < 0 || close + 1 >= s.length() || s.charAt(close + 1) != ':') {
                throw new IllegalArgumentException("Malformed InetSocketAddress: " + s);
            }
            return java.net.InetSocketAddress.createUnresolved(
                    s.substring(1, close), Integer.parseInt(s.substring(close + 2)));
        }
        int colon = s.lastIndexOf(':');
        if (colon <= 0 || colon == s.length() - 1) {
            throw new IllegalArgumentException("Malformed InetSocketAddress: " + s);
        }
        return java.net.InetSocketAddress.createUnresolved(
                s.substring(0, colon), Integer.parseInt(s.substring(colon + 1)));
    }

    /**
     * Record/{@code @JqMapped} bean binding with generic-target support
     * (issue #283): a parameterized target ({@code Page<Order>} via
     * {@code TypeToken}, REST, or a nested field) binds the owner's type
     * variables for the whole bean bind, so field declarations
     * ({@code List<T>}, {@code Map<String, T>}, {@code T[]}) resolve
     * instead of erasing to {@code Object}. Raw-class targets observe no
     * bindings and keep the documented erasure leniency (Jackson parity).
     * The previous context is restored around the bind so a sibling field
     * of an enclosing generic bean keeps its own variables.
     */
    private static Object bindRecord(JqValue value, Class<?> targetType, Type genericType,
            JqMapper mapper) {
        TypeBindings bindings = TypeBindings.enterFor(genericType, targetType);
        try {
            return value instanceof JqObject
                    ? mapper.fromJqValue(value, targetType)
                    : bindBeanScalar(value, targetType, mapper);
        } finally {
            TypeBindings.leave(bindings);
        }
    }

    /**
     * Structural plain-POJO bind with generic-target support (issue #283):
     * the {@code TypeToken<ApiResponse<Order>>} twin of {@link #bindRecord}
     * — a parameterized target binds the owner's variables for the whole
     * bind; raw-class targets keep the erasure leniency.
     */
    private static Object bindPlainPojo(JqValue value, Class<?> targetType, Type genericType,
            JqMapper mapper) {
        TypeBindings bindings = TypeBindings.enterFor(genericType, targetType);
        try {
            return mapper.fromJqValue(value, targetType);
        } finally {
            TypeBindings.leave(bindings);
        }
    }

    /**
     * True when the type declares a delegating (single unnamed-parameter)
     * creator, which binds scalar documents. Lets scalar inputs reach the
     * mapping instead of failing at the object shape gate. Resolution runs
     * only on this cold path; the mapping itself caches the resolved creator.
     */
    private static boolean hasDelegatingCreator(Class<?> targetType, JqMapper mapper) {
        CreatorSpec creator = CreatorSpec.resolve(targetType, mapper.bridges());
        return creator != null && creator.delegating();
    }

    /**
     * Bind a scalar/array document targeting a bean-like type (record,
     * {@code @JqMapped}, or plain POJO): identity refs and delegating
     * creators reach the mapping (which resolves or binds); anything else is
     * a shape mismatch. Shared by the RECORD case and the POJO fallback so
     * both fail identically.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object bindBeanScalar(JqValue value, Class<?> targetType, JqMapper mapper) {
        if (isIdentityTarget(targetType, mapper) || hasDelegatingCreator(targetType, mapper)) {
            return mapper.fromJqValue(value, targetType);
        }
        throw mismatch(JqValue.Type.OBJECT, "object for " + targetType.getSimpleName(), value);
    }

    /**
     * True when the type binds object identity (native {@code @JqId} or bridge
     * identity): scalar inputs are references that the mapping resolves.
     * Consults the cached mapping (LastHit-friendly for repeated collection
     * elements) — no per-call annotation scan beyond mapping creation.
     */
    static boolean isIdentityTarget(Class<?> targetType, JqMapper mapper) {
        try {
            Mapping<?> mapping = mapper.getMapping(targetType);
            return mapping.idInfo() != null;
        } catch (JqMapperException e) {
            // Unmappable types (no no-arg constructor, JDK internals, ...)
            // are not identity targets — the shape gate below reports them.
            return false;
        }
    }

    /**
     * Build a {@code DateTimeFormatter} from pattern, locale tag, and zone
     * id, applying the house defaults (root locale, UTC zone). Invalid
     * patterns and zones throw {@code IllegalArgumentException} / {@code
     * DateTimeException} — callers fail fast at mapping creation.
     *
     * @param pattern  the pattern text (non-empty)
     * @param timezone the zone id, or empty for UTC
     * @param locale   BCP 47 tag, or empty for root
     * @return the configured formatter
     */
    public static java.time.format.DateTimeFormatter formatterFor(String pattern, String timezone,
                                                                  String locale) {
        return formatterFor(pattern, timezone, locale, null);
    }

    /**
     * Build a {@link java.time.format.DateTimeFormatter} with an optional
     * mapper-wide default timezone (issue #294). An explicit annotation
     * {@code timezone} always takes priority over {@code defaultZone}.
     */
    static java.time.format.DateTimeFormatter formatterFor(String pattern, String timezone,
                                                           String locale,
                                                           java.time.ZoneId defaultZone) {
        java.util.Locale effectiveLocale =
                locale == null || locale.isEmpty() ? java.util.Locale.ROOT
                        : java.util.Locale.forLanguageTag(locale);
        java.time.ZoneId effectiveZone =
                timezone != null && !timezone.isEmpty() ? java.time.ZoneId.of(timezone)
                        : (defaultZone != null ? defaultZone : java.time.ZoneOffset.UTC);
        return java.time.format.DateTimeFormatter.ofPattern(pattern, effectiveLocale)
                .withZone(effectiveZone);
    }

    /** True for the six date/time types supporting custom patterns. */
    static boolean isTemporalDate(Class<?> targetType) {
        return targetType == java.time.Instant.class
                || targetType == java.time.LocalDate.class
                || targetType == java.time.LocalTime.class
                || targetType == java.time.LocalDateTime.class
                || targetType == java.time.OffsetDateTime.class
                || targetType == java.time.ZonedDateTime.class;
    }

    /** True for the ten numeric types supporting string wire shapes. */
    static boolean isNumberType(Class<?> targetType) {
        return targetType == byte.class || targetType == Byte.class
                || targetType == short.class || targetType == Short.class
                || targetType == int.class || targetType == Integer.class
                || targetType == long.class || targetType == Long.class
                || targetType == float.class || targetType == Float.class
                || targetType == double.class || targetType == Double.class
                || targetType == java.math.BigInteger.class
                || targetType == BigDecimal.class;
    }

    /** True for boolean/boolean (string wire shapes quote them). */
    static boolean isBooleanType(Class<?> targetType) {
        return targetType == boolean.class || targetType == Boolean.class;
    }

    /**
     * Render a scalar for a string-shaped field (quoted wire form): numbers
     * and booleans become their Java-text form ({@code Double.toString},
     * scale-preserving {@code BigDecimal.toString}), matching Jackson's
     * {@code shape = STRING} output. Nulls stay null and non-finite
     * floats/doubles stay null (issue #136 — no readable form exists).
     * Anything else renders normally (string-shaped markers only ever sit
     * on numeric/boolean fields — validated at mapping creation).
     * Shared by the reflection path and generated code so both quote
     * identically.
     *
     * @param value  the Java value to render (may be null)
     * @param mapper the mapper for the fallback path
     * @return the quoted string value, or {@code JqNull} for nulls/non-finites
     */
    public static JqValue toQuotedString(Object value, JqMapper mapper) {
        if (value == null) return JqNull.NULL;
        if (value instanceof Boolean b) return JqString.of(b.toString());
        if (value instanceof BigDecimal bd) return JqString.of(bd.toString());
        if (value instanceof java.math.BigInteger bi) return JqString.of(bi.toString());
        if (value instanceof Float f) {
            float fv = f;
            if (Float.isNaN(fv) || Float.isInfinite(fv)) return JqNull.NULL;
            return JqString.of(Float.toString(fv));
        }
        if (value instanceof Double d) {
            double dv = d;
            if (Double.isNaN(dv) || Double.isInfinite(dv)) return JqNull.NULL;
            return JqString.of(Double.toString(dv));
        }
        if (value instanceof Number n) return JqString.of(n.toString());
        if (value instanceof Character c) return JqString.of(String.valueOf(c));
        if (value instanceof String s) return JqString.of(s);
        return toJqValue(value, mapper);
    }

    /**
     * Convert a JqValue with an explicit formatter (custom-pattern binding).
     * Strings parse with the pattern; every other shape mismatches (patterns
     * are strict text — no epoch fallback); nulls stay null. Shared by the
     * reflection paths and generated code so both fail identically.
     *
     * @param value      the JqValue to convert (may be null)
     * @param targetType one of the six date/time types
     * @param formatter  the field formatter
     * @return the converted value, or null for null inputs
     */
    public static Object convertTemporal(JqValue value, Class<?> targetType,
                                         java.time.format.DateTimeFormatter formatter) {
        if (value == null || value instanceof JqNull) return null;
        if (!(value instanceof JqString s)) {
            throw mismatch(JqValue.Type.STRING, targetType.getSimpleName(), value);
        }
        String text = s.stringValue().trim();
        try {
            if (targetType == java.time.Instant.class) {
                return formatter.parse(text, java.time.Instant::from);
            }
            if (targetType == java.time.LocalDate.class) {
                return java.time.LocalDate.parse(text, formatter);
            }
            if (targetType == java.time.LocalTime.class) {
                return java.time.LocalTime.parse(text, formatter);
            }
            if (targetType == java.time.LocalDateTime.class) {
                return java.time.LocalDateTime.parse(text, formatter);
            }
            if (targetType == java.time.OffsetDateTime.class) {
                return java.time.OffsetDateTime.parse(text, formatter);
            }
            if (targetType == java.time.ZonedDateTime.class) {
                return java.time.ZonedDateTime.parse(text, formatter);
            }
        } catch (java.time.DateTimeException e) {
            throw mismatch(JqValue.Type.STRING, targetType.getSimpleName(), value);
        }
        throw mismatch(JqValue.Type.STRING, targetType.getSimpleName(), value);
    }

    /**
     * Whether the element marks a required property: native
     * {@code @JqRequired} first, then bridges in order.
     *
     * @param element the field, component, or creator parameter to inspect
     * @param bridges the mapper bridges
     * @return true when the property must be present
     */
    static boolean isRequired(java.lang.reflect.AnnotatedElement element,
                              List<AnnotationBridge> bridges) {
        if (element.getAnnotation(JqRequired.class) != null) return true;
        for (AnnotationBridge bridge : bridges) {
            if (bridge.isRequired(element)) return true;
        }
        return false;
    }

    /**
     * Enforce required properties: every name must be present in the input
     * object, else fail naming the first missing one (document order).
     * Empty sets and non-objects pass (shape gates report those); explicit
     * nulls count as present. Shared by the reflection paths and generated
     * code so both fail identically.
     *
     * @param value      the input value (may be any shape)
     * @param required   required wire names in declaration order
     * @param simpleName the bound class simple name (for the message)
     */
    public static void checkRequired(JqValue value, java.util.Collection<String> required, String simpleName) {
        if (required.isEmpty() || !(value instanceof JqObject obj)) return;
        for (String name : required) {
            if (!obj.has(name)) {
                throw new JqMapperException("Missing required field \"" + name + "\" for "
                        + simpleName).prependPath(name);
            }
        }
    }

    /**
     * Convert a JqValue to the target Java type (full dispatch -- fallback path).
     *
     * @param value       the JqValue to convert (may be null)
     * @param targetType  the raw target class
     * @param genericType the generic type (may carry type arguments)
     * @param mapper      the mapper for nested record conversions
     * @return the converted Java value
     */
    public static Object toJava(JqValue value, Class<?> targetType, Type genericType, JqMapper mapper) {
        return convert(value, resolveKind(targetType, genericType), targetType, genericType, mapper);
    }

    private static Object convertDefault(JqValue value, Class<?> targetType, Type genericType, JqMapper mapper) {
        // Polymorphic abstract/interface targets dispatch through the
        // pre-registered family mapping when present (native images keep
        // baked tables, not sealed permits), else resolve reflectively;
        // anything else keeps leniency.
        if (targetType.isInterface() || java.lang.reflect.Modifier.isAbstract(targetType.getModifiers())) {
            if (mapper.hasFamilyMapping(targetType)
                    || KeyPolyMapping.resolveKeyConfig(targetType) != null
                    || PolyMapping.resolvePolyConfig(targetType, mapper.bridges()) != null) {
                return mapper.fromJqValue(value, targetType);
            }
            for (AnnotationBridge bridge : mapper.bridges()) {
                Class<?> impl = bridge.resolveDeserializeAs(targetType);
                if (impl != null && impl != targetType && targetType.isAssignableFrom(impl)) {
                    return mapper.fromJqValue(value, impl);
                }
            }
            if (mapper.requiresPublicConstruction(targetType)) {
                throw new JqMapperException("Cannot instantiate interface or abstract type "
                        + targetType.getName());
            }
        }
        // True fallback — unknown type
        if (value == null || value instanceof JqNull) return defaultValue(targetType);
        if (targetType == Object.class) return value.toJavaObject();
        if (value instanceof JqObject) {
            // Structural bind for plain POJOs (Jackson parity). Still fails loudly
            // for unsuitable classes (no no-arg constructor, JDK internals, ...).
            if (isPojoLike(targetType)) return bindPlainPojo(value, targetType, genericType, mapper);
            return value.toJavaObject();
        }
        if (isPojoLike(targetType)) {
            // Identity refs and delegating creators bind scalars through the
            // mapping (collections of identity POJOs share this path);
            // anything else mismatches as before. (Nulls return early above.)
            // Generic targets bind their variables around the scalar bind
            // too (issue #283 review: delegating creators on generic POJOs
            // resolve their T-typed argument).
            TypeBindings bindings = TypeBindings.enterFor(genericType, targetType);
            try {
                return bindBeanScalar(value, targetType, mapper);
            } finally {
                TypeBindings.leave(bindings);
            }
        }
        return value.toJavaObject();
    }

    /**
     * True for concrete POJO-like classes: not an interface, array, enum, or
     * abstract class, and not a type with dedicated conversion semantics
     * (Object, collections, maps, scalars, JqValue, Optional).
     */
    private static boolean isPojoLike(Class<?> targetType) {
        if (targetType.isInterface() || targetType.isArray() || targetType.isEnum()
                || targetType.isPrimitive() || targetType == Object.class) return false;
        if (java.lang.reflect.Modifier.isAbstract(targetType.getModifiers())) return false;
        if (JqValue.class.isAssignableFrom(targetType)) return false;
        if (java.util.Collection.class.isAssignableFrom(targetType)
                || java.util.Map.class.isAssignableFrom(targetType)) return false;
        // Non-Collection Iterables serialize as JSON arrays (toJqValue);
        // routing them to ClassMapping would throw on lambdas and emit {}
        // for custom implementations (issue #284 review).
        if (java.lang.Iterable.class.isAssignableFrom(targetType)) return false;
        if (targetType == java.util.Optional.class) return false;
        if (Number.class.isAssignableFrom(targetType) || targetType == Boolean.class
                || targetType == Character.class || targetType == String.class) return false;
        return true;
    }

    /**
     * Build a shape-mismatch error: what was found vs what was expected.
     * The failure path is prepended while unwinding through nested structures.
     */
    /** Numeric primitive/wrapper return type (numeric @JsonValue accessor). */
    private static boolean isNumeric(Class<?> type) {
        return type == int.class || type == long.class || type == short.class
                || type == byte.class || type == double.class || type == float.class
                || Number.class.isAssignableFrom(type);
    }

    /** Case-insensitive enum lookup: wire names, @JsonValue, then names. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Enum<?> caseInsensitiveEnum(Class<?> targetType,
            java.util.Optional<EnumHandlers> handlers, String text) {
        if (handlers.isPresent()) {
            for (var entry : handlers.get().wireNames().entrySet()) {
                if (entry.getValue().equalsIgnoreCase(text)) {
                    return Enum.valueOf((Class<? extends Enum>) targetType, entry.getKey());
                }
            }
            java.lang.reflect.Method accessor = handlers.get().valueAccessor();
            if (accessor != null) {
                for (Object constant : targetType.getEnumConstants()) {
                    try {
                        Object result = accessor.invoke(constant);
                        if (result != null && String.valueOf(result).equalsIgnoreCase(text)) {
                            return (Enum<?>) constant;
                        }
                    } catch (java.lang.reflect.InvocationTargetException
                            | IllegalAccessException ignored) {
                        // Skip this constant on accessor failure.
                    }
                }
            }
        }
        for (Object constant : targetType.getEnumConstants()) {
            if (((Enum<?>) constant).name().equalsIgnoreCase(text)) return (Enum<?>) constant;
        }
        return null;
    }

    /** Unknown enum wire value with an actionable message (issue #292). */
    private static JqMapperException unknownEnum(Class<?> enumType, String wireValue) {
        java.util.StringJoiner known = new java.util.StringJoiner(", ");
        for (Object constant : enumType.getEnumConstants()) {
            known.add(((Enum<?>) constant).name());
        }
        return new JqMapperException("Cannot bind '" + wireValue + "' to enum "
                + enumType.getName() + " (known constants: " + known + ")");
    }

    private static void requireSafeScale(BigDecimal decimal) {
        if (Math.abs((long) decimal.scale()) > MAX_SAFE_NUMBER_SCALE) {
            throw new ArithmeticException("Number scale " + decimal.scale()
                    + " exceeds safe limit " + MAX_SAFE_NUMBER_SCALE);
        }
    }

    static ShapeMismatchException mismatch(JqValue.Type expectedType, String expected, JqValue actual) {
        return new ShapeMismatchException(expectedType,
                actual == null ? JqValue.Type.NULL : actual.type(),
                "Cannot bind " + describe(actual) + " to " + expected);
    }

    /**
     * Jackson-compatible boolean coercion for scalar values: booleans pass
     * through, numbers follow the zero rule (0 is false), {@code "true"}/
     * {@code "false"} bind case-insensitively, anything else is a shape
     * mismatch; nulls stay false. Shared by {@link #convert} and the
     * generated-code helper so both paths agree.
     *
     * @param value the value (may be null)
     * @return the boolean value
     * @throws ShapeMismatchException for containers and non-boolean strings
     */
    static boolean coerceBoolean(JqValue value) {
        if (value == null || value instanceof JqNull) return false;
        if (value.isContainer()) throw mismatch(JqValue.Type.BOOLEAN, "boolean", value);
        if (value instanceof JqBoolean b) return b.booleanValue();
        if (value instanceof JqNumber n) return n.doubleValue() != 0;
        if (value instanceof JqString s) {
            String text = s.stringValue().trim();
            if (text.equalsIgnoreCase("true")) return true;
            if (text.equalsIgnoreCase("false")) return false;
        }
        throw mismatch(JqValue.Type.BOOLEAN, "boolean", value);
    }

    /**
     * Jackson-compatible integral coercion: numbers narrow, trimmed decimal
     * strings parse, anything else (including booleans — jq's
     * {@code tonumber} rejects them — and the empty string) is a shape
     * mismatch; nulls stay zero. Shared by {@link #convert} and the
     * generated-code helper so both paths agree.
     *
     * @param value  the value (may be null)
     * @param target human-readable target description for errors
     * @return the long value
     * @throws ShapeMismatchException for containers, booleans, fractions,
     *         out-of-range values, and non-numeric strings
     */
    static long coerceLong(JqValue value, String target) {
        if (value == null || value instanceof JqNull) return 0L;
        if (value.isContainer()) throw mismatch(JqValue.Type.NUMBER, target, value);
        if (value instanceof JqNumber n) {
            // Long-backed numbers are exact longs by construction: skip
            // the BigDecimal materialization (and its per-instance cache)
            // that every fresh parse outside the value cache would pay.
            if (n.isLongBacked()) return n.longValue();
            // Non-finite values have no integral form (jq never holds them);
            // silently yielding 0 would be a wrong value, so they mismatch.
            if (n.isNaN() || n.isInfinite()) throw mismatch(JqValue.Type.NUMBER, target, value);
            try {
                return n.decimalValue().longValueExact();
            } catch (ArithmeticException e) {
                throw mismatch(JqValue.Type.NUMBER, target, value);
            }
        }
        if (value instanceof JqString s) {
            try {
                return Long.parseLong(s.stringValue().trim());
            } catch (NumberFormatException e) {
                throw mismatch(JqValue.Type.NUMBER, target, value);
            }
        }
        throw mismatch(JqValue.Type.NUMBER, target, value);
    }

    /**
     * Range-checked narrowing for {@code int} targets: exact integral values
     * that fit, anything else (fractions, out-of-range magnitudes) is a
     * shape mismatch. Shared by {@link #convert} and the generated-code
     * helper so both paths agree.
     *
     * @param value the value (may be null; nulls stay zero)
     * @return the int value
     * @throws ShapeMismatchException on lossy conversions
     */
    static int coerceInt(JqValue value) {
        long v = coerceLong(value, "int");
        if ((int) v != v) throw mismatch(JqValue.Type.NUMBER, "int", value);
        return (int) v;
    }

    /**
     * Range-checked narrowing for {@code short} targets.
     *
     * @param value the value (may be null; nulls stay zero)
     * @return the short value
     * @throws ShapeMismatchException on lossy conversions
     */
    static short coerceShort(JqValue value) {
        long v = coerceLong(value, "short");
        if ((short) v != v) throw mismatch(JqValue.Type.NUMBER, "short", value);
        return (short) v;
    }

    /**
     * Range-checked narrowing for {@code byte} targets.
     *
     * @param value the value (may be null; nulls stay zero)
     * @return the byte value
     * @throws ShapeMismatchException on lossy conversions
     */
    static byte coerceByte(JqValue value) {
        long v = coerceLong(value, "byte");
        if ((byte) v != v) throw mismatch(JqValue.Type.NUMBER, "byte", value);
        return (byte) v;
    }

    /**
     * Jackson-compatible floating-point coercion: numbers widen, trimmed
     * numeric strings (including exponents) parse, anything else (including
     * booleans — jq's {@code tonumber} rejects them) is a shape mismatch;
     * nulls stay zero. Shared by {@link #convert} and the generated-code
     * helper so both paths agree.
     *
     * @param value  the value (may be null)
     * @param target human-readable target description for errors
     * @return the double value
     * @throws ShapeMismatchException for containers, booleans, and non-numeric strings
     */
    static double coerceDouble(JqValue value, String target) {
        return coerceDouble(value, target, false);
    }

    static double coerceDouble(JqValue value, String target, boolean rejectNonFiniteStrings) {
        if (value == null || value instanceof JqNull) return 0.0;
        if (value.isContainer()) throw mismatch(JqValue.Type.NUMBER, target, value);
        if (value instanceof JqNumber n) return n.doubleValue();
        if (value instanceof JqString s) {
            try {
                double parsed = Double.parseDouble(s.stringValue().trim());
                if (rejectNonFiniteStrings && !Double.isFinite(parsed)) {
                    throw mismatch(JqValue.Type.NUMBER, target, value);
                }
                return parsed;
            } catch (NumberFormatException e) {
                throw mismatch(JqValue.Type.NUMBER, target, value);
            }
        }
        throw mismatch(JqValue.Type.NUMBER, target, value);
    }

    static float coerceFloat(JqValue value, boolean rejectNonFiniteStrings) {
        if (value == null || value instanceof JqNull) return 0.0f;
        if (value.isContainer()) throw mismatch(JqValue.Type.NUMBER, "float", value);
        if (value instanceof JqNumber n) {
            return n.isLongBacked() ? (float) n.longValue() : (float) n.doubleValue();
        }
        if (value instanceof JqString s) {
            try {
                float parsed = Float.parseFloat(s.stringValue().trim());
                if (rejectNonFiniteStrings && !Float.isFinite(parsed)) {
                    throw mismatch(JqValue.Type.NUMBER, "float", value);
                }
                return parsed;
            } catch (NumberFormatException e) {
                throw mismatch(JqValue.Type.NUMBER, "float", value);
            }
        }
        throw mismatch(JqValue.Type.NUMBER, "float", value);
    }

    /**
     * Jackson-compatible char coercion: single-character strings unwrap,
     * numbers map by code point, anything else (including multi-character
     * strings) is a shape mismatch; nulls and empty strings stay
     * {@code '\0'}. Shared by {@link #convert} and the generated-code
     * helper so both paths agree.
     *
     * @param value the value (may be null)
     * @return the char value
     * @throws ShapeMismatchException for containers, multi-character strings,
     *         and booleans
     */
    static char coerceChar(JqValue value) {
        if (value == null || value instanceof JqNull) return '\0';
        if (value.isContainer()) throw mismatch(JqValue.Type.STRING, "char", value);
        if (value instanceof JqString s) {
            if (s.stringValue().length() == 1) return s.stringValue().charAt(0);
            if (s.stringValue().isEmpty()) return '\0';
            throw mismatch(JqValue.Type.STRING, "char", value);
        }
        if (value instanceof JqNumber n) return (char) n.intValue();
        throw mismatch(JqValue.Type.STRING, "char", value);
    }

    /**
     * Jackson-compatible {@code BigDecimal} coercion: numbers convert
     * exactly, trimmed decimal strings parse, anything else (including
     * booleans — jq's {@code tonumber} rejects them) is a shape mismatch;
     * nulls stay null. Shared by {@link #convert} and the generated-code
     * helper so both paths agree.
     *
     * @param value the value (may be null)
     * @return the decimal value, or null for null inputs
     * @throws ShapeMismatchException for containers, booleans, and non-numeric strings
     */
    static BigDecimal coerceBigDecimal(JqValue value) {
        if (value == null || value instanceof JqNull) return null;
        if (value.isContainer()) throw mismatch(JqValue.Type.NUMBER, "BigDecimal", value);
        if (value instanceof JqNumber n) {
            if (n.isNaN() || n.isInfinite()) {
                throw mismatch(JqValue.Type.NUMBER, "BigDecimal", value);
            }
            return n.decimalValue();
        }
        if (value instanceof JqString s) {
            try {
                return new BigDecimal(s.stringValue().trim());
            } catch (NumberFormatException e) {
                throw mismatch(JqValue.Type.NUMBER, "BigDecimal", value);
            }
        }
        throw mismatch(JqValue.Type.NUMBER, "BigDecimal", value);
    }

    /**
     * Exact {@code BigInteger} coercion: numbers convert without loss
     * (integral values of any magnitude, including {@code 3.0}), trimmed
     * integer strings parse, anything else (fractions, non-finite values,
     * booleans — jq's {@code tonumber} rejects them) is a shape mismatch;
     * nulls stay null. Shared by {@link #convert} and the generated-code
     * helper so both paths agree.
     *
     * @param value the value (may be null)
     * @return the integer value, or null for null inputs
     * @throws ShapeMismatchException for containers, booleans, fractions,
     *         non-finite values, and non-numeric strings
     */
    static java.math.BigInteger coerceBigInteger(JqValue value) {
        if (value == null || value instanceof JqNull) return null;
        if (value.isContainer()) throw mismatch(JqValue.Type.NUMBER, "BigInteger", value);
        if (value instanceof JqNumber n) {
            if (n.isNaN() || n.isInfinite()) {
                throw mismatch(JqValue.Type.NUMBER, "BigInteger", value);
            }
            // Long-backed: BigInteger.valueOf(long) is exactly what
            // decimalValue().toBigIntegerExact() computes, without the
            // BigDecimal materialization.
            if (n.isLongBacked()) return java.math.BigInteger.valueOf(n.longValue());
            BigDecimal decimal = n.decimalValue();
            if (Math.abs((long) decimal.scale()) > MAX_SAFE_NUMBER_SCALE) {
                throw mismatch(JqValue.Type.NUMBER, "BigInteger", value);
            }
            try {
                return decimal.toBigIntegerExact();
            } catch (ArithmeticException e) {
                throw mismatch(JqValue.Type.NUMBER, "BigInteger", value);
            }
        }
        if (value instanceof JqString s) {
            try {
                return new java.math.BigInteger(s.stringValue().trim());
            } catch (NumberFormatException e) {
                throw mismatch(JqValue.Type.NUMBER, "BigInteger", value);
            }
        }
        throw mismatch(JqValue.Type.NUMBER, "BigInteger", value);
    }

    /**
     * {@code UUID} coercion from its canonical string form: strings parse
     * (trimmed), anything else (numbers, booleans, containers) is a shape
     * mismatch; nulls stay null. Shared by {@link #convert} and the
     * generated-code helper so both paths agree.
     *
     * @param value the value (may be null)
     * @return the UUID, or null for null inputs
     * @throws ShapeMismatchException for non-string scalars and malformed text
     */
    static java.util.UUID coerceUuid(JqValue value) {
        if (value == null || value instanceof JqNull) return null;
        if (value.isContainer()) throw mismatch(JqValue.Type.STRING, "UUID", value);
        if (value instanceof JqString s) {
            try {
                return java.util.UUID.fromString(s.stringValue().trim());
            } catch (IllegalArgumentException e) {
                throw mismatch(JqValue.Type.STRING, "UUID", value);
            }
        }
        throw mismatch(JqValue.Type.STRING, "UUID", value);
    }

    /**
     * {@code URI} coercion from its string form (relative references bind,
     * like Jackson): strings parse (trimmed), anything else is a shape
     * mismatch; nulls stay null. Shared by {@link #convert} and the
     * generated-code helper so both paths agree.
     *
     * @param value the value (may be null)
     * @return the URI, or null for null inputs
     * @throws ShapeMismatchException for non-string scalars and malformed text
     */
    static java.net.URI coerceUri(JqValue value) {
        if (value == null || value instanceof JqNull) return null;
        if (value.isContainer()) throw mismatch(JqValue.Type.STRING, "URI", value);
        if (value instanceof JqString s) {
            try {
                return new java.net.URI(s.stringValue().trim());
            } catch (java.net.URISyntaxException e) {
                throw mismatch(JqValue.Type.STRING, "URI", value);
            }
        }
        throw mismatch(JqValue.Type.STRING, "URI", value);
    }

    /**
     * {@code URL} coercion from its string form (absolute URLs only —
     * relative references are shape mismatches, like Jackson): strings
     * parse (trimmed), anything else is a shape mismatch; nulls stay null.
     * Shared by {@link #convert} and the generated-code helper so both
     * paths agree.
     *
     * @param value the value (may be null)
     * @return the URL, or null for null inputs
     * @throws ShapeMismatchException for non-string scalars and malformed text
     */
    static java.net.URL coerceUrl(JqValue value) {
        if (value == null || value instanceof JqNull) return null;
        if (value.isContainer()) throw mismatch(JqValue.Type.STRING, "URL", value);
        if (value instanceof JqString s) {
            try {
                return new java.net.URI(s.stringValue().trim()).toURL();
            } catch (java.net.URISyntaxException | java.net.MalformedURLException
                    | IllegalArgumentException e) {
                throw mismatch(JqValue.Type.STRING, "URL", value);
            }
        }
        throw mismatch(JqValue.Type.STRING, "URL", value);
    }

    /**
     * {@code Instant} coercion: ISO-8601 strings parse, JSON numbers bind as
     * epoch seconds (fractions carry nanos); anything else (booleans,
     * non-finite numbers, containers, unparseable text) is a shape mismatch;
     * nulls stay null. Shared by {@link #convert} and the generated-code
     * helper so both paths agree.
     *
     * @param value the value (may be null)
     * @return the instant, or null for null inputs
     * @throws ShapeMismatchException for unparseable or unrepresentable values
     */
    static java.time.Instant coerceInstant(JqValue value) {
        if (value == null || value instanceof JqNull) return null;
        if (value.isContainer()) throw mismatch(JqValue.Type.STRING, "Instant", value);
        if (value instanceof JqString s) {
            try {
                return java.time.Instant.parse(s.stringValue().trim());
            } catch (java.time.format.DateTimeParseException e) {
                throw mismatch(JqValue.Type.STRING, "Instant", value);
            }
        }
        if (value instanceof JqNumber n) {
            // Long-backed: exactly epochToInstant(BigDecimal.valueOf(v))
            // without the BigDecimal (seconds = v, nanos = 0).
            if (n.isLongBacked()) return java.time.Instant.ofEpochSecond(n.longValue());
            if (n.isNaN() || n.isInfinite()) throw mismatch(JqValue.Type.NUMBER, "Instant", value);
            try {
                return epochToInstant(n.decimalValue());
            } catch (ArithmeticException e) {
                throw mismatch(JqValue.Type.NUMBER, "Instant", value);
            }
        }
        throw mismatch(JqValue.Type.STRING, "Instant", value);
    }

    /**
     * Split epoch seconds (integral or fractional) into an {@code Instant}.
     * Sub-nanosecond fractions are unrepresentable and fail via
     * {@code intValueExact}; magnitudes beyond {@code long} fail via
     * {@code longValueExact} — both surface as shape mismatches at callers.
     */
    private static java.time.Instant epochToInstant(BigDecimal decimal) {
        requireSafeScale(decimal);
        long seconds = decimal.setScale(0, java.math.RoundingMode.FLOOR).longValueExact();
        int nanos = decimal.subtract(BigDecimal.valueOf(seconds)).movePointRight(9).intValueExact();
        return java.time.Instant.ofEpochSecond(seconds, nanos);
    }

    /** Exact int extraction for Jackson JSR-310 timestamp array elements. */
    private static int timestampInt(JqValue elem, String target, JqValue whole) {
        if (elem instanceof JqNumber n && !n.isNaN() && !n.isInfinite()) {
            try {
                if (n.isLongBacked()) return Math.toIntExact(n.longValue());
                return n.decimalValue().intValueExact();
            } catch (ArithmeticException e) {
                throw mismatch(JqValue.Type.NUMBER, target, whole);
            }
        }
        throw mismatch(JqValue.Type.NUMBER, target, whole);
    }

    /**
     * {@code LocalDate} coercion from ISO strings ({@code 2026-10-14}) or
     * Jackson JSR-310 timestamp arrays ({@code [2026, 10, 14]}); nulls stay
     * null. Shared by {@link #convert} and the generated-code helper.
     */
    static java.time.LocalDate coerceLocalDate(JqValue value) {
        return coerceLocalDate(value, false);
    }

    static java.time.LocalDate coerceLocalDate(JqValue value, boolean allowTimestampArray) {
        if (value == null || value instanceof JqNull) return null;
        if (allowTimestampArray && value instanceof JqArray arr && arr.size() == 3) {
            try {
                return java.time.LocalDate.of(
                        timestampInt(arr.get(0), "LocalDate", value),
                        timestampInt(arr.get(1), "LocalDate", value),
                        timestampInt(arr.get(2), "LocalDate", value));
            } catch (java.time.DateTimeException e) {
                throw mismatch(JqValue.Type.ARRAY, "LocalDate", value);
            }
        }
        if (value.isContainer()) throw mismatch(JqValue.Type.STRING, "LocalDate", value);
        if (value instanceof JqString s) {
            try {
                return java.time.LocalDate.parse(s.stringValue().trim());
            } catch (java.time.format.DateTimeParseException e) {
                throw mismatch(JqValue.Type.STRING, "LocalDate", value);
            }
        }
        throw mismatch(JqValue.Type.STRING, "LocalDate", value);
    }

    /**
     * {@code LocalTime} coercion from ISO strings or (under
     * {@code writeDatesAsTimestamps}) Jackson JSR-310 timestamp arrays
     * ({@code [h, m, (s), (ns)]}); nulls stay null.
     * Shared by {@link #convert} and the generated-code helper.
     */
    static java.time.LocalTime coerceLocalTime(JqValue value) {
        return coerceLocalTime(value, false);
    }

    static java.time.LocalTime coerceLocalTime(JqValue value, boolean allowTimestampArray) {
        if (value == null || value instanceof JqNull) return null;
        if (allowTimestampArray && value instanceof JqArray arr && arr.size() >= 2 && arr.size() <= 4) {
            try {
                int h = timestampInt(arr.get(0), "LocalTime", value);
                int m = timestampInt(arr.get(1), "LocalTime", value);
                int sec = arr.size() >= 3 ? timestampInt(arr.get(2), "LocalTime", value) : 0;
                int nano = arr.size() == 4 ? timestampInt(arr.get(3), "LocalTime", value) : 0;
                return java.time.LocalTime.of(h, m, sec, nano);
            } catch (java.time.DateTimeException e) {
                throw mismatch(JqValue.Type.ARRAY, "LocalTime", value);
            }
        }
        if (value.isContainer()) throw mismatch(JqValue.Type.STRING, "LocalTime", value);
        if (value instanceof JqString s) {
            try {
                return java.time.LocalTime.parse(s.stringValue().trim());
            } catch (java.time.format.DateTimeParseException e) {
                throw mismatch(JqValue.Type.STRING, "LocalTime", value);
            }
        }
        throw mismatch(JqValue.Type.STRING, "LocalTime", value);
    }

    /**
     * {@code LocalDateTime} coercion from ISO strings or (under
     * {@code writeDatesAsTimestamps}) Jackson JSR-310 timestamp arrays
     * ({@code [y, mo, d, h, m, (s), (ns)]}); nulls stay null.
     * Shared by {@link #convert} and the generated-code helper.
     */
    static java.time.LocalDateTime coerceLocalDateTime(JqValue value) {
        return coerceLocalDateTime(value, false);
    }

    static java.time.LocalDateTime coerceLocalDateTime(JqValue value, boolean allowTimestampArray) {
        if (value == null || value instanceof JqNull) return null;
        if (allowTimestampArray && value instanceof JqArray arr && arr.size() >= 5 && arr.size() <= 7) {
            try {
                int y = timestampInt(arr.get(0), "LocalDateTime", value);
                int mo = timestampInt(arr.get(1), "LocalDateTime", value);
                int d = timestampInt(arr.get(2), "LocalDateTime", value);
                int h = timestampInt(arr.get(3), "LocalDateTime", value);
                int mi = timestampInt(arr.get(4), "LocalDateTime", value);
                int sec = arr.size() >= 6 ? timestampInt(arr.get(5), "LocalDateTime", value) : 0;
                int nano = arr.size() == 7 ? timestampInt(arr.get(6), "LocalDateTime", value) : 0;
                return java.time.LocalDateTime.of(y, mo, d, h, mi, sec, nano);
            } catch (java.time.DateTimeException e) {
                throw mismatch(JqValue.Type.ARRAY, "LocalDateTime", value);
            }
        }
        if (value.isContainer()) throw mismatch(JqValue.Type.STRING, "LocalDateTime", value);
        if (value instanceof JqString s) {
            try {
                return java.time.LocalDateTime.parse(s.stringValue().trim());
            } catch (java.time.format.DateTimeParseException e) {
                throw mismatch(JqValue.Type.STRING, "LocalDateTime", value);
            }
        }
        throw mismatch(JqValue.Type.STRING, "LocalDateTime", value);
    }

    /**
     * {@code OffsetDateTime} coercion: ISO strings parse, numbers bind as
     * epoch seconds at UTC; nulls stay null. Shared by {@link #convert} and
     * the generated-code helper.
     */
    static java.time.OffsetDateTime coerceOffsetDateTime(JqValue value) {
        return coerceOffsetDateTime(value, java.time.ZoneOffset.UTC);
    }

    static java.time.OffsetDateTime coerceOffsetDateTime(JqValue value, java.time.ZoneId zone) {
        if (value == null || value instanceof JqNull) return null;
        if (value.isContainer()) throw mismatch(JqValue.Type.STRING, "OffsetDateTime", value);
        if (value instanceof JqString s) {
            try {
                return java.time.OffsetDateTime.parse(s.stringValue().trim());
            } catch (java.time.format.DateTimeParseException e) {
                throw mismatch(JqValue.Type.STRING, "OffsetDateTime", value);
            }
        }
        if (value instanceof JqNumber n) {
            if (n.isNaN() || n.isInfinite()) throw mismatch(JqValue.Type.NUMBER, "OffsetDateTime", value);
            java.time.ZoneId effective = zone != null ? zone : java.time.ZoneOffset.UTC;
            // Long-backed: seconds = v, nanos = 0 (see coerceInstant).
            if (n.isLongBacked()) {
                return java.time.Instant.ofEpochSecond(n.longValue()).atZone(effective).toOffsetDateTime();
            }
            try {
                return epochToInstant(n.decimalValue()).atZone(effective).toOffsetDateTime();
            } catch (ArithmeticException e) {
                throw mismatch(JqValue.Type.NUMBER, "OffsetDateTime", value);
            }
        }
        throw mismatch(JqValue.Type.STRING, "OffsetDateTime", value);
    }

    /**
     * {@code ZonedDateTime} coercion: ISO strings parse, numbers bind as
     * epoch seconds at UTC; nulls stay null. Shared by {@link #convert} and
     * the generated-code helper.
     */
    static java.time.ZonedDateTime coerceZonedDateTime(JqValue value) {
        return coerceZonedDateTime(value, java.time.ZoneOffset.UTC);
    }

    static java.time.ZonedDateTime coerceZonedDateTime(JqValue value, java.time.ZoneId zone) {
        if (value == null || value instanceof JqNull) return null;
        if (value.isContainer()) throw mismatch(JqValue.Type.STRING, "ZonedDateTime", value);
        if (value instanceof JqString s) {
            try {
                return java.time.ZonedDateTime.parse(s.stringValue().trim());
            } catch (java.time.format.DateTimeParseException e) {
                throw mismatch(JqValue.Type.STRING, "ZonedDateTime", value);
            }
        }
        if (value instanceof JqNumber n) {
            if (n.isNaN() || n.isInfinite()) throw mismatch(JqValue.Type.NUMBER, "ZonedDateTime", value);
            java.time.ZoneId effective = zone != null ? zone : java.time.ZoneOffset.UTC;
            // Long-backed: seconds = v, nanos = 0 (see coerceInstant).
            if (n.isLongBacked()) {
                return java.time.Instant.ofEpochSecond(n.longValue()).atZone(effective);
            }
            try {
                return epochToInstant(n.decimalValue()).atZone(effective);
            } catch (ArithmeticException e) {
                throw mismatch(JqValue.Type.NUMBER, "ZonedDateTime", value);
            }
        }
        throw mismatch(JqValue.Type.STRING, "ZonedDateTime", value);
    }

    /**
     * {@code Duration} coercion: ISO strings parse ({@code PT1H30M}),
     * numbers bind as seconds (fractions carry nanos); nulls stay null.
     * Shared by {@link #convert} and the generated-code helper.
     */
    static java.time.Duration coerceDuration(JqValue value) {
        if (value == null || value instanceof JqNull) return null;
        if (value.isContainer()) throw mismatch(JqValue.Type.STRING, "Duration", value);
        if (value instanceof JqString s) {
            try {
                return java.time.Duration.parse(s.stringValue().trim());
            } catch (java.time.format.DateTimeParseException e) {
                throw mismatch(JqValue.Type.STRING, "Duration", value);
            }
        }
        if (value instanceof JqNumber n) {
            if (n.isNaN() || n.isInfinite()) throw mismatch(JqValue.Type.NUMBER, "Duration", value);
            // Long-backed: seconds = v, nanos = 0 — exactly what the
            // BigDecimal split computes, without the BigDecimal.
            if (n.isLongBacked()) return java.time.Duration.ofSeconds(n.longValue());
            try {
                BigDecimal decimal = n.decimalValue();
                requireSafeScale(decimal);
                long seconds = decimal.setScale(0, java.math.RoundingMode.DOWN).longValueExact();
                int nanos = decimal.subtract(BigDecimal.valueOf(seconds)).movePointRight(9).intValueExact();
                return java.time.Duration.ofSeconds(seconds, nanos);
            } catch (ArithmeticException e) {
                throw mismatch(JqValue.Type.NUMBER, "Duration", value);
            }
        }
        throw mismatch(JqValue.Type.STRING, "Duration", value);
    }

    /**
     * {@code Period} coercion from ISO strings ({@code P1Y2M3D}); numbers
     * are meaningless for calendar periods and mismatch; nulls stay null.
     * Shared by {@link #convert} and the generated-code helper.
     */
    static java.time.Period coercePeriod(JqValue value) {
        if (value == null || value instanceof JqNull) return null;
        if (value.isContainer()) throw mismatch(JqValue.Type.STRING, "Period", value);
        if (value instanceof JqString s) {
            try {
                return java.time.Period.parse(s.stringValue().trim());
            } catch (java.time.format.DateTimeParseException e) {
                throw mismatch(JqValue.Type.STRING, "Period", value);
            }
        }
        throw mismatch(JqValue.Type.STRING, "Period", value);
    }

    /**
     * {@code Year} coercion: ISO strings parse ({@code 2026}), whole numbers
     * bind as proleptic years (fractions, out-of-range values, and
     * non-finite numbers mismatch); nulls stay null. Shared by
     * {@link #convert} and the generated-code helper so both paths agree.
     */
    static java.time.Year coerceYear(JqValue value) {
        if (value == null || value instanceof JqNull) return null;
        if (value.isContainer()) throw mismatch(JqValue.Type.STRING, "Year", value);
        if (value instanceof JqString s) {
            try {
                return java.time.Year.parse(s.stringValue().trim());
            } catch (java.time.DateTimeException e) {
                throw mismatch(JqValue.Type.STRING, "Year", value);
            }
        }
        if (value instanceof JqNumber n) {
            if (n.isNaN() || n.isInfinite()) throw mismatch(JqValue.Type.NUMBER, "Year", value);
            // Long-backed: Math.toIntExact mirrors decimalValue().intValueExact()
            // (both throw ArithmeticException outside int range).
            if (n.isLongBacked()) {
                try {
                    return java.time.Year.of(Math.toIntExact(n.longValue()));
                } catch (ArithmeticException | java.time.DateTimeException e) {
                    throw mismatch(JqValue.Type.NUMBER, "Year", value);
                }
            }
            try {
                return java.time.Year.of(n.decimalValue().intValueExact());
            } catch (ArithmeticException | java.time.DateTimeException e) {
                throw mismatch(JqValue.Type.NUMBER, "Year", value);
            }
        }
        throw mismatch(JqValue.Type.STRING, "Year", value);
    }

    /**
     * {@code YearMonth} coercion from ISO strings ({@code 2026-10});
     * numbers are meaningless for calendar types and mismatch; nulls stay
     * null. Shared by {@link #convert} and the generated-code helper.
     */
    static java.time.YearMonth coerceYearMonth(JqValue value) {
        return coerceYearMonth(value, false);
    }

    static java.time.YearMonth coerceYearMonth(JqValue value, boolean allowTimestampArray) {
        if (value == null || value instanceof JqNull) return null;
        if (allowTimestampArray && value instanceof JqArray arr && arr.size() == 2) {
            try {
                return java.time.YearMonth.of(
                        timestampInt(arr.get(0), "YearMonth", value),
                        timestampInt(arr.get(1), "YearMonth", value));
            } catch (java.time.DateTimeException e) {
                throw mismatch(JqValue.Type.ARRAY, "YearMonth", value);
            }
        }
        if (value.isContainer()) throw mismatch(JqValue.Type.STRING, "YearMonth", value);
        if (value instanceof JqString s) {
            try {
                return java.time.YearMonth.parse(s.stringValue().trim());
            } catch (java.time.DateTimeException e) {
                throw mismatch(JqValue.Type.STRING, "YearMonth", value);
            }
        }
        throw mismatch(JqValue.Type.STRING, "YearMonth", value);
    }

    /**
     * {@code MonthDay} coercion from ISO strings ({@code --10-14}) or (under
     * {@code writeDatesAsTimestamps}) Jackson timestamp arrays
     * ({@code [10, 14]}); nulls stay null.
     * Shared by {@link #convert} and the generated-code helper.
     */
    static java.time.MonthDay coerceMonthDay(JqValue value) {
        return coerceMonthDay(value, false);
    }

    static java.time.MonthDay coerceMonthDay(JqValue value, boolean allowTimestampArray) {
        if (value == null || value instanceof JqNull) return null;
        if (allowTimestampArray && value instanceof JqArray arr && arr.size() == 2) {
            try {
                return java.time.MonthDay.of(
                        timestampInt(arr.get(0), "MonthDay", value),
                        timestampInt(arr.get(1), "MonthDay", value));
            } catch (java.time.DateTimeException e) {
                throw mismatch(JqValue.Type.ARRAY, "MonthDay", value);
            }
        }
        if (value.isContainer()) throw mismatch(JqValue.Type.STRING, "MonthDay", value);
        if (value instanceof JqString s) {
            try {
                return java.time.MonthDay.parse(s.stringValue().trim());
            } catch (java.time.DateTimeException e) {
                throw mismatch(JqValue.Type.STRING, "MonthDay", value);
            }
        }
        throw mismatch(JqValue.Type.STRING, "MonthDay", value);
    }

    /**
     * {@code OffsetTime} coercion from ISO strings
     * ({@code 12:34:56+02:00}) or (under {@code writeDatesAsTimestamps})
     * Jackson timestamp arrays ({@code [h, m, (s), (ns), "+02:00"]}); nulls
     * stay null. Shared by {@link #convert} and the generated-code helper.
     */
    static java.time.OffsetTime coerceOffsetTime(JqValue value) {
        return coerceOffsetTime(value, false);
    }

    static java.time.OffsetTime coerceOffsetTime(JqValue value, boolean allowTimestampArray) {
        if (value == null || value instanceof JqNull) return null;
        if (allowTimestampArray && value instanceof JqArray arr && arr.size() >= 3 && arr.size() <= 5
                && arr.get(arr.size() - 1) instanceof JqString offStr) {
            try {
                int h = timestampInt(arr.get(0), "OffsetTime", value);
                int m = timestampInt(arr.get(1), "OffsetTime", value);
                int sec = arr.size() >= 4 ? timestampInt(arr.get(2), "OffsetTime", value) : 0;
                int nano = arr.size() == 5 ? timestampInt(arr.get(3), "OffsetTime", value) : 0;
                return java.time.OffsetTime.of(h, m, sec, nano,
                        java.time.ZoneOffset.of(offStr.stringValue().trim()));
            } catch (java.time.DateTimeException e) {
                throw mismatch(JqValue.Type.ARRAY, "OffsetTime", value);
            }
        }
        if (value.isContainer()) throw mismatch(JqValue.Type.STRING, "OffsetTime", value);
        if (value instanceof JqString s) {
            try {
                return java.time.OffsetTime.parse(s.stringValue().trim());
            } catch (java.time.DateTimeException e) {
                throw mismatch(JqValue.Type.STRING, "OffsetTime", value);
            }
        }
        throw mismatch(JqValue.Type.STRING, "OffsetTime", value);
    }

    /**
     * {@code ZoneId} coercion from region, offset, or {@code Z} text
     * ({@code Europe/Oslo}); anything else mismatches; nulls stay null.
     * Shared by {@link #convert} and the generated-code helper.
     */
    static java.time.ZoneId coerceZoneId(JqValue value) {
        if (value == null || value instanceof JqNull) return null;
        if (value.isContainer()) throw mismatch(JqValue.Type.STRING, "ZoneId", value);
        if (value instanceof JqString s) {
            try {
                return java.time.ZoneId.of(s.stringValue().trim());
            } catch (java.time.DateTimeException e) {
                throw mismatch(JqValue.Type.STRING, "ZoneId", value);
            }
        }
        throw mismatch(JqValue.Type.STRING, "ZoneId", value);
    }

    /**
     * {@code ZoneOffset} coercion from offset text ({@code +02:00},
     * {@code Z}); anything else mismatches; nulls stay null. Shared by
     * {@link #convert} and the generated-code helper.
     */
    static java.time.ZoneOffset coerceZoneOffset(JqValue value) {
        if (value == null || value instanceof JqNull) return null;
        if (value.isContainer()) throw mismatch(JqValue.Type.STRING, "ZoneOffset", value);
        if (value instanceof JqString s) {
            try {
                return java.time.ZoneOffset.of(s.stringValue().trim());
            } catch (java.time.DateTimeException e) {
                throw mismatch(JqValue.Type.STRING, "ZoneOffset", value);
            }
        }
        throw mismatch(JqValue.Type.STRING, "ZoneOffset", value);
    }

    /** Short human-readable description of a JqValue (strings truncated). */
    private static String describe(JqValue value) {
        if (value == null || value instanceof JqNull) return "null";
        if (value instanceof JqString s) {
            String text = s.stringValue();
            if (text.length() > 40) text = text.substring(0, 37) + "...";
            return "String \"" + text + "\"";
        }
        if (value instanceof JqNumber) return "number";
        if (value instanceof JqBoolean) return "boolean";
        if (value instanceof JqArray) return "array";
        if (value instanceof JqObject) return "object";
        return value.getClass().getSimpleName();
    }

    /** Target description for List mismatches, e.g. {@code List<ToolRef>}. */
    private static String listTarget(Class<?> targetType, Type genericType) {
        Type elementType = extractTypeArgument(genericType, 0);
        return "List<" + rawClass(elementType).getSimpleName() + ">";
    }

    /** Target description for Set mismatches, e.g. {@code Set<String>}. */
    private static String setTarget(Class<?> targetType, Type genericType) {
        Type elementType = extractTypeArgument(genericType, 0);
        return "Set<" + rawClass(elementType).getSimpleName() + ">";
    }

    /**
     * Mutable set matching the declared implementation: {@code HashSet} stays
     * one, sorted sets order naturally, {@code EnumSet} uses its compact
     * representation (and rejects non-enum element types fail-fast).
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static java.util.Set<Object> newSetFor(Class<?> targetType, Class<?> elementClass, int size) {
        if (targetType == EnumSet.class) {
            if (!elementClass.isEnum()) {
                throw new JqMapperException("EnumSet requires an enum element type, not "
                        + elementClass.getName());
            }
            return (java.util.Set<Object>) (java.util.Set<?>) EnumSet.noneOf((Class) elementClass);
        }
        if (targetType == TreeSet.class || targetType == SortedSet.class
                || targetType == java.util.NavigableSet.class) return new TreeSet<>();
        if (targetType == HashSet.class) return new HashSet<>(size * 4 / 3 + 1);
        if (!targetType.isInterface() && !java.lang.reflect.Modifier.isAbstract(targetType.getModifiers())
                && targetType != Set.class && targetType != LinkedHashSet.class) {
            // Custom Set implementation: bind through its no-arg constructor.
            Object custom = newNoArg(targetType);
            if (custom instanceof java.util.Set<?> s) {
                @SuppressWarnings("unchecked")
                java.util.Set<Object> typed = (java.util.Set<Object>) s;
                return typed;
            }
        }
        return new LinkedHashSet<>(size * 4 / 3 + 1);
    }

    /**
     * Mutable list matching the declared type: {@code LinkedList} stays one,
     * queues/deques use {@code ArrayDeque}, everything else an
     * {@code ArrayList} (covers {@code List}, {@code Collection},
     * {@code Iterable}, and custom {@code List} implementations by
     * interface — the constructor adapts, same leniency as before).
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static java.util.Collection<Object> newListFor(Class<?> targetType, int size) {
        if (targetType == java.util.LinkedList.class) return new java.util.LinkedList<>();
        if (targetType == java.util.PriorityQueue.class) return new java.util.PriorityQueue<>(Math.max(size, 1));
        if (targetType == java.util.Queue.class || targetType == java.util.Deque.class
                || targetType == java.util.ArrayDeque.class
                || (java.util.Queue.class.isAssignableFrom(targetType)
                    && !List.class.isAssignableFrom(targetType))) {
            return new java.util.ArrayDeque<>(Math.max(size, 1));
        }
        if (!targetType.isInterface() && !java.lang.reflect.Modifier.isAbstract(targetType.getModifiers())
                && targetType != List.class && targetType != ArrayList.class
                && targetType != java.util.Collection.class && targetType != Iterable.class) {
            // Custom List implementation (Vector, Stack, CopyOnWriteArrayList, ...):
            // bind through its no-arg constructor, ArrayList as fallback.
            Object custom = newNoArg(targetType);
            if (custom instanceof java.util.Collection<?> c) return (java.util.Collection<Object>) c;
        }
        return new ArrayList<>(size);
    }

    /**
     * Mutable map matching the declared type: sorted maps order naturally,
     * {@code EnumMap} uses its compact representation (and rejects non-enum
     * key types fail-fast, like {@code EnumSet}), everything else a
     * {@code LinkedHashMap} (insertion order, matching JSON document order).
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Map<Object, Object> newMapFor(Class<?> targetType, Class<?> keyClass, int size) {
        if (targetType == EnumMap.class) {
            if (!keyClass.isEnum()) {
                throw new JqMapperException("EnumMap requires an enum key type, not "
                        + keyClass.getName());
            }
            return (Map<Object, Object>) (Map<?, ?>) new EnumMap((Class) keyClass);
        }
        if (targetType == java.util.TreeMap.class || targetType == java.util.SortedMap.class
                || targetType == java.util.NavigableMap.class) {
            return new java.util.TreeMap<>();
        }
        if (!targetType.isInterface() && !java.lang.reflect.Modifier.isAbstract(targetType.getModifiers())
                && targetType != Map.class && targetType != LinkedHashMap.class && targetType != HashMap.class) {
            // Custom Map implementation (ConcurrentHashMap, ...): bind through
            // its no-arg constructor, LinkedHashMap as fallback.
            Object custom = newNoArg(targetType);
            if (custom instanceof Map<?, ?> m) {
                return (Map<Object, Object>) m;
            }
        }
        return new LinkedHashMap<>(size * 4 / 3 + 1);
    }

    /**
     * Best-effort no-arg instantiation for custom collection/map
     * implementations. Returns null when unavailable (callers fall back to
     * the interface default).
     */
    private static Object newNoArg(Class<?> targetType) {
        try {
            var ctor = targetType.getDeclaredConstructor();
            ctor.setAccessible(true);
            return ctor.newInstance();
        } catch (ReflectiveOperationException | SecurityException e) {
            return null;
        }
    }
    /** Target description for Map mismatches, e.g. {@code Map<Integer, Integer>}. */
    private static String mapTarget(Class<?> targetType, Type genericType) {
        Type keyType = extractTypeArgument(genericType, 0);
        Type valueType = extractTypeArgument(genericType, 1);
        return "Map<" + rawClass(keyType).getSimpleName() + ", "
                + rawClass(valueType).getSimpleName() + ">";
    }

    /**
     * Wire form of a map key (issue #284): JSON object keys are strings, so
     * enum keys render through the same wire-name resolution as enum values
     * — compiled binding, {@code @JsonValue} accessor, then
     * {@code @JqName}/{@code @JsonProperty} names, else the constant name —
     * and every other key type renders via its string form.
     */
    public static String mapWireKey(Object key, JqMapper mapper) {
        // Registered converters also own map-key rendering (issue #288):
        // the key's wire form is the converter's JqValue rendered as a
        // string, like the enum path below.
        if (mapper != null && mapper.hasRegisteredConverters()) {
            ValueConverter<?> registered = mapper.registeredConverter(key.getClass());
            if (registered != null) {
                JqValue wire = ((ValueConverter) registered).toJqValue(key, mapper);
                return wire instanceof JqString s ? s.stringValue() : wire.toJsonString();
            }
        }
        if (key instanceof Enum<?> constant) {
            JqValue wire = toJqValue(constant, mapper);
            return wire instanceof JqString s ? s.stringValue() : wire.toJsonString();
        }
        if (key == null) return "null";
        // Wire-scalar keys (issue #289 review): date millis, Base64 bytes,
        // locale tags, and the other string-coded types render through
        // TypeConverter's wire form so map keys round-trip.
        // Runtime subclasses (ZoneInfo, HeapByteBuffer, non-Gregorian
        // Calendar) don't hit the exact == resolveKind checks, so the
        // mapped base types route through toJqValue via instanceof —
        // after the WIRE_SCALAR_KINDS check for exact classes.
        if (WIRE_SCALAR_KINDS.contains(resolveKind(key.getClass(), key.getClass()))
                || key instanceof java.util.TimeZone
                || key instanceof java.nio.ByteBuffer
                || key instanceof java.util.Calendar) {
            JqValue wire = toJqValue(key, mapper);
            return wire instanceof JqString s ? s.stringValue() : wire.toJsonString();
        }
        if (mapper != null && mapper.hasBridgeTypeConverters()
                && !key.getClass().isArray() && !isJdkClass(key.getClass())) {
            ValueConverter<?> bridged = mapper.bridgeTypeConverterFor(key.getClass());
            if (bridged != null && bridged.supportsSerialization()) {
                JqValue wire = ((ValueConverter) bridged).toJqValue(key, mapper);
                return wire instanceof JqString s ? s.stringValue() : wire.toJsonString();
            }
        }
        return String.valueOf(key);
    }

    /** Pre-computed (wireKey, value) pair for ORDER_MAP_ENTRIES_BY_KEYS (#294). */
    record WireEntry(String key, Object value) {}

    /**
     * Collect map entries with their wire key computed once per entry and
     * sorted lexicographically by wire key (avoids O(N log N) redundant
     * {@link #mapWireKey} calls during sorting).
     */
    static List<WireEntry> sortedMapEntries(Map<?, ?> map, JqMapper mapper) {
        List<WireEntry> out = new ArrayList<>(map.size());
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            out.add(new WireEntry(mapWireKey(entry.getKey(), mapper), entry.getValue()));
        }
        out.sort(java.util.Comparator.comparing(WireEntry::key));
        return out;
    }

    /** Epoch seconds as integer long (nano == 0) or fractional BigDecimal (Jackson JSR-310). */
    private static JqNumber epochSecondsNumber(long epochSecond, int nano) {
        if (nano == 0) return JqNumber.of(epochSecond);
        BigDecimal bd = BigDecimal.valueOf(epochSecond)
                .add(BigDecimal.valueOf(nano, 9))
                .stripTrailingZeros();
        return JqNumber.of(bd);
    }

    /** LocalTime as Jackson JSR-310 numeric array: [h, m], [h, m, s], or [h, m, s, ns]. */
    private static JqArray localTimeArray(java.time.LocalTime t) {
        if (t.getNano() != 0) {
            return JqArray.ofTrusted(new JqValue[]{
                    JqNumber.of(t.getHour()), JqNumber.of(t.getMinute()),
                    JqNumber.of(t.getSecond()), JqNumber.of(t.getNano())});
        }
        if (t.getSecond() != 0) {
            return JqArray.ofTrusted(new JqValue[]{
                    JqNumber.of(t.getHour()), JqNumber.of(t.getMinute()),
                    JqNumber.of(t.getSecond())});
        }
        return JqArray.ofTrusted(new JqValue[]{
                JqNumber.of(t.getHour()), JqNumber.of(t.getMinute())});
    }

    /** LocalDateTime as Jackson JSR-310 numeric array: [y, mo, d, h, m(, s(, ns))]. */
    private static JqArray localDateTimeArray(java.time.LocalDateTime dt) {
        if (dt.getNano() != 0) {
            return JqArray.ofTrusted(new JqValue[]{
                    JqNumber.of(dt.getYear()), JqNumber.of(dt.getMonthValue()),
                    JqNumber.of(dt.getDayOfMonth()), JqNumber.of(dt.getHour()),
                    JqNumber.of(dt.getMinute()), JqNumber.of(dt.getSecond()),
                    JqNumber.of(dt.getNano())});
        }
        if (dt.getSecond() != 0) {
            return JqArray.ofTrusted(new JqValue[]{
                    JqNumber.of(dt.getYear()), JqNumber.of(dt.getMonthValue()),
                    JqNumber.of(dt.getDayOfMonth()), JqNumber.of(dt.getHour()),
                    JqNumber.of(dt.getMinute()), JqNumber.of(dt.getSecond())});
        }
        return JqArray.ofTrusted(new JqValue[]{
                JqNumber.of(dt.getYear()), JqNumber.of(dt.getMonthValue()),
                JqNumber.of(dt.getDayOfMonth()), JqNumber.of(dt.getHour()),
                JqNumber.of(dt.getMinute())});
    }

    /** OffsetTime as Jackson JSR-310 array: [h, m(, s(, ns)), offset]. */
    private static JqArray offsetTimeArray(java.time.OffsetTime ot) {
        JqString off = JqString.of(ot.getOffset().toString());
        if (ot.getNano() != 0) {
            return JqArray.ofTrusted(new JqValue[]{
                    JqNumber.of(ot.getHour()), JqNumber.of(ot.getMinute()),
                    JqNumber.of(ot.getSecond()), JqNumber.of(ot.getNano()), off});
        }
        if (ot.getSecond() != 0) {
            return JqArray.ofTrusted(new JqValue[]{
                    JqNumber.of(ot.getHour()), JqNumber.of(ot.getMinute()),
                    JqNumber.of(ot.getSecond()), off});
        }
        return JqArray.ofTrusted(new JqValue[]{
                JqNumber.of(ot.getHour()), JqNumber.of(ot.getMinute()), off});
    }

    /**
     * Convert a Java value to a JqValue (serialization direction).
     * Public so that generated mapping classes can call this for complex types
     * (List, Map, Optional, Enum, nested records).
     *
     * @param value  the Java value to convert (may be null)
     * @param mapper the mapper for nested record conversions
     * @return the corresponding JqValue
     */
    public static JqValue toJqValue(Object value, JqMapper mapper) {
        if (value == null) return JqNull.NULL;
        if (value instanceof JqValue jv) return jv;
        // Registered converters (issue #288) render by the value's runtime
        // class before built-ins, so registration can replace even the
        // default scalar handling of a type. Field/element conversions and
        // map-key rendering all pass through this dispatch.
        if (mapper != null && mapper.hasRegisteredConverters()) {
            ValueConverter<?> registered = mapper.registeredConverter(value.getClass());
            if (registered != null) {
                return ((ValueConverter) registered).toJqValue(value, mapper);
            }
        }
        if (mapper != null && mapper.bridgeConvertsBuiltinTypes()) {
            ValueConverter<?> bridged = mapper.bridgeTypeConverterFor(value.getClass());
            if (bridged != null && bridged.supportsSerialization()) {
                return ((ValueConverter) bridged).toJqValue(value, mapper);
            }
        }
        if (value instanceof String s) return JqString.of(s);
        // BigInteger before Number: the generic Number path narrows via
        // longValue() and would silently truncate huge magnitudes.
        if (value instanceof java.math.BigInteger bi) return JqNumber.of(new BigDecimal(bi));
        // Atomics are Numbers but must be read before the generic Number
        // narrowing: a single .get() snapshot, not doubleValue/longValue.
        if (value instanceof java.util.concurrent.atomic.AtomicInteger atomic) {
            return JqNumber.of(atomic.get());
        }
        if (value instanceof java.util.concurrent.atomic.AtomicLong atomic) {
            return JqNumber.of(atomic.get());
        }
        if (mapper != null && mapper.preserveFloatingDecimal()) {
            if (value instanceof BigDecimal bd) {
                return JqNumber.ofWire(bd, bd.toString());
            }
            if (value instanceof Double d) {
                if (!Double.isFinite(d)) return JqNull.NULL;
                String text = Double.toString(d);
                return JqNumber.ofWire(new BigDecimal(text), text);
            }
            if (value instanceof Float f) {
                if (!Float.isFinite(f)) return JqNull.NULL;
                String text = new BigDecimal(Float.toString(f)).toString();
                return JqNumber.ofWire(new BigDecimal(text), text);
            }
        }
        if (value instanceof Number n) return JqNumber.of(n);
        if (value instanceof Boolean b) return JqBoolean.of(b);
        if (value instanceof Character c) return JqString.of(String.valueOf(c));
        if (mapper != null && mapper.hasBridgeTypeConverters()
                && !mapper.bridgeConvertsBuiltinTypes()
                && !value.getClass().isArray() && !isJdkClass(value.getClass())) {
            ValueConverter<?> bridged = mapper.bridgeTypeConverterFor(value.getClass());
            if (bridged != null && bridged.supportsSerialization()) {
                return ((ValueConverter) bridged).toJqValue(value, mapper);
            }
        }
        if (value instanceof java.util.UUID u) return JqString.of(u.toString());
        boolean asTimestamps = mapper != null && mapper.isWriteDatesAsTimestamps();
        if (value instanceof java.time.Instant i) {
            return asTimestamps ? epochSecondsNumber(i.getEpochSecond(), i.getNano())
                    : JqString.of(i.toString());
        }
        if (value instanceof java.time.LocalDate d) {
            return asTimestamps ? JqArray.ofTrusted(new JqValue[]{
                    JqNumber.of(d.getYear()), JqNumber.of(d.getMonthValue()), JqNumber.of(d.getDayOfMonth())})
                    : JqString.of(d.toString());
        }
        if (value instanceof java.time.LocalTime t) {
            return asTimestamps ? localTimeArray(t) : JqString.of(t.toString());
        }
        if (value instanceof java.time.LocalDateTime dt) {
            return asTimestamps ? localDateTimeArray(dt) : JqString.of(dt.toString());
        }
        if (value instanceof java.time.OffsetDateTime odt) {
            return asTimestamps ? epochSecondsNumber(odt.toEpochSecond(), odt.getNano())
                    : JqString.of(odt.toString());
        }
        if (value instanceof java.time.ZonedDateTime zdt) {
            return asTimestamps ? epochSecondsNumber(zdt.toEpochSecond(), zdt.getNano())
                    : JqString.of(zdt.toString());
        }
        if (value instanceof java.time.Duration dur) return JqString.of(dur.toString());
        if (value instanceof java.time.Period p) return JqString.of(p.toString());
        if (value instanceof java.time.Year y) {
            return asTimestamps ? JqNumber.of(y.getValue()) : JqString.of(y.toString());
        }
        if (value instanceof java.time.YearMonth ym) {
            return asTimestamps ? JqArray.ofTrusted(new JqValue[]{
                    JqNumber.of(ym.getYear()), JqNumber.of(ym.getMonthValue())})
                    : JqString.of(ym.toString());
        }
        if (value instanceof java.time.MonthDay md) {
            return asTimestamps ? JqArray.ofTrusted(new JqValue[]{
                    JqNumber.of(md.getMonthValue()), JqNumber.of(md.getDayOfMonth())})
                    : JqString.of(md.toString());
        }
        if (value instanceof java.time.OffsetTime ot) {
            return asTimestamps ? offsetTimeArray(ot) : JqString.of(ot.toString());
        }
        if (value instanceof java.time.ZoneOffset zo) return JqString.of(zo.toString());
        if (value instanceof java.time.ZoneId z) return JqString.of(z.toString());
        if (value instanceof java.util.concurrent.atomic.AtomicReference<?> atomic) {
            return atomic.get() == null ? JqNull.NULL : childToJqValue(atomic.get(), mapper);
        }
        if (value instanceof java.nio.ByteBuffer buffer) {
            java.nio.ByteBuffer duplicate = buffer.duplicate();
            byte[] remaining = new byte[duplicate.remaining()];
            duplicate.get(remaining);
            return JqString.of(java.util.Base64.getEncoder().encodeToString(remaining));
        }
        if (value instanceof java.util.BitSet bits) {
            JqValue[] indices = new JqValue[bits.cardinality()];
            int out = 0;
            for (int i = bits.nextSetBit(0); i >= 0; i = bits.nextSetBit(i + 1)) {
                indices[out++] = JqNumber.of(i);
            }
            return JqArray.ofTrusted(indices);
        }
        if (value instanceof java.nio.file.Path path) return JqString.of(path.toString());
        if (value instanceof java.io.File file) return JqString.of(file.getPath());
        if (value instanceof java.util.Locale locale) return JqString.of(locale.toString());
        if (value instanceof java.util.Currency currency) return JqString.of(currency.getCurrencyCode());
        if (value instanceof java.util.TimeZone tz) return JqString.of(tz.getID());
        if (value instanceof java.net.InetAddress address) {
            return JqString.of(address.getHostAddress());
        }
        if (value instanceof java.net.InetSocketAddress socket) {
            String host = socket.getHostString();
            if (host.indexOf(':') >= 0) host = "[" + host + "]";
            return JqString.of(host + ":" + socket.getPort());
        }
        if (value instanceof java.util.regex.Pattern pattern) return JqString.of(pattern.toString());
        if (value instanceof Class<?> clazz) return JqString.of(clazz.getName());
        if (value instanceof java.net.URL url) return JqString.of(url.toString());
        if (value instanceof java.net.URI uri) return JqString.of(uri.toString());
        // Standard JDK types (issue #289), mirroring jackson-databind +
        // jdk8/jsr310 module wire forms.
        if (value instanceof byte[] bytes) {
            return JqString.of(java.util.Base64.getEncoder().encodeToString(bytes));
        }
        if (value instanceof char[] chars) {
            return JqString.of(String.valueOf(chars));
        }
        if (value instanceof java.util.Date date) {
            if (value instanceof java.sql.Date sql) {
                return asTimestamps ? JqNumber.of(sql.getTime()) : JqString.of(sql.toString());
            }
            if (value instanceof java.sql.Time time) {
                return asTimestamps ? JqNumber.of(time.getTime()) : JqString.of(time.toString());
            }
            return JqNumber.of(date.getTime());
        }
        if (value instanceof java.util.Calendar calendar) {
            return JqNumber.of(calendar.getTimeInMillis());
        }
        if (value instanceof java.util.OptionalInt opt) {
            return opt.isPresent() ? JqNumber.of(opt.getAsInt()) : JqNull.NULL;
        }
        if (value instanceof java.util.OptionalLong opt) {
            return opt.isPresent() ? JqNumber.of(opt.getAsLong()) : JqNull.NULL;
        }
        if (value instanceof java.util.OptionalDouble opt) {
            return opt.isPresent() ? JqNumber.of(opt.getAsDouble()) : JqNull.NULL;
        }
        if (value instanceof java.util.concurrent.atomic.AtomicBoolean atomic) {
            return JqBoolean.of(atomic.get());
        }
        if (value instanceof Optional<?> opt) {
            return opt.map(v -> childToJqValue(v, mapper)).orElse(JqNull.NULL);
        }
        // Records and @JqMapped types serialize through their mappings even
        // when they also implement Collection/Iterable (issue #284 review):
        // routesThroughMapping checks these first for toJson, so toJqValue
        // must agree — a record implementing Iterable<T> is an object with
        // an iterability side-channel, not an array.
        if (value.getClass().isRecord()) {
            return mapper.toJqValue(value);
        }
        if (value.getClass().isAnnotationPresent(JqMapped.class)) {
            return mapper.toJqValue(value);
        }
        if (value instanceof java.util.Collection<?> collection) {
            // Every Collection serializes as a JSON array (issue #284):
            // List and Set always did, but Queue/Deque/ArrayDeque and custom
            // Collection implementations fell through to the structural
            // path and emitted toString() text like "[a, b]".
            JqValue[] elements = new JqValue[collection.size()];
            int i = 0;
            if (mapper != null && mapper.detectsCircularReferences()) {
                for (Object element : collection) {
                    elements[i++] = mapper.toJqValue(element);
                }
            } else {
                for (Object element : collection) {
                    elements[i++] = toJqValue(element, mapper);
                }
            }
            return JqArray.ofTrusted(elements);
        }
        if (value instanceof Iterable<?> iterable) {
            // Non-Collection iterables (streams' cousins, custom iterators):
            // same array shape as Jackson — reached only for values that
            // are nothing BUT iterable (records handled above).
            java.util.List<JqValue> elements = new ArrayList<>();
            if (mapper != null && mapper.detectsCircularReferences()) {
                for (Object element : iterable) {
                    elements.add(mapper.toJqValue(element));
                }
            } else {
                for (Object element : iterable) {
                    elements.add(toJqValue(element, mapper));
                }
            }
            return JqArray.ofTrusted(elements.toArray(new JqValue[0]));
        }
        if (value.getClass().isArray()) {
            int len = java.lang.reflect.Array.getLength(value);
            JqValue[] elements = new JqValue[len];
            if (mapper != null && mapper.detectsCircularReferences()) {
                for (int i = 0; i < len; i++) {
                    elements[i] = mapper.toJqValue(java.lang.reflect.Array.get(value, i));
                }
            } else {
                for (int i = 0; i < len; i++) {
                    elements[i] = toJqValue(java.lang.reflect.Array.get(value, i), mapper);
                }
            }
            return JqArray.ofTrusted(elements);
        }
        if (value instanceof Map<?, ?> map) {
            var builder = JqObject.builder(map.size());
            boolean detectCycles = mapper != null && mapper.detectsCircularReferences();
            if (mapper != null && mapper.isOrderMapEntriesByKeys()) {
                for (WireEntry entry : sortedMapEntries(map, mapper)) {
                    builder.put(entry.key(), detectCycles
                            ? mapper.toJqValue(entry.value())
                            : toJqValue(entry.value(), mapper));
                }
            } else {
                for (var entry : map.entrySet()) {
                    builder.put(mapWireKey(entry.getKey(), mapper),
                            detectCycles ? mapper.toJqValue(entry.getValue())
                                    : toJqValue(entry.getValue(), mapper));
                }
            }
            return builder.build();
        }
        if (value.getClass().isEnum()) {
            @SuppressWarnings({"unchecked", "rawtypes"})
            EnumBinding compiled = mapper.compiledEnumBinding((Class) value.getClass());
            if (compiled != null) return compiled.write((Enum) value, mapper);
            JqValue wire = enumWireValue(value, mapper);
            if (wire != null) return wire;
            String wireName = enumWireName((Enum<?>) value, mapper);
            if (wireName != null) return JqString.of(wireName);
            return JqString.of(((Enum<?>) value).name());
        }
        if (isPojoLike(value.getClass()) && !isJdkClass(value.getClass())) {
            // Plain POJOs bind structurally, mirroring the deserialization
            // direction (issue #88.3). JDK types keep the lenient fallback below.
            return mapper.toJqValue(value);
        }
        if (value instanceof CharSequence cs) return JqString.of(cs.toString());
        return JqValues.fromJavaObject(value);
    }

    /** Recurse into a child value, routing through the mapper when cycles must be detected. */
    private static JqValue childToJqValue(Object value, JqMapper mapper) {
        if (mapper != null && mapper.detectsCircularReferences()) {
            return mapper.toJqValue(value);
        }
        return toJqValue(value, mapper);
    }

    /**
     * Per-class verdict cache for {@link #routesThroughMapping(Class)}:
     * avoids repeated {@code isAnnotationPresent} / {@code getAnnotation}
     * lookups on element 0 of every collection/map serialization while
     * keeping classloader unloading safe.
     */
    private static final ClassValue<Boolean> ROUTES_THROUGH_MAPPING = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> cls) {
            if (cls.getSuperclass() == java.lang.Record.class
                    || cls.isAnnotationPresent(JqMapped.class)) return Boolean.TRUE;
            return isPojoLike(cls) && !isJdkClass(cls);
        }
    };

    /**
     * True when {@link #toJqValue(Object, JqMapper)} routes this class through
     * the mapper's mapping dispatch (records, {@code @JqMapped} types, and
     * pojo-like non-JDK classes). Scalars, enums, collections, maps, arrays
     * and JDK classes render via the tree conversion instead — calling
     * {@code getMapping} on them would fail private-lookup creation.
     *
     * <p>Records are detected via the intrinsified {@code getSuperclass()}
     * compare rather than {@link Class#isRecord()}: on real records
     * {@code isRecord()} falls through to the native {@code isRecord0()}, a
     * ~10 ns JNI call per invocation that this predicate pays on every
     * serialization entry point.</p>
     */
    static boolean routesThroughMapping(Class<?> cls) {
        return ROUTES_THROUGH_MAPPING.get(cls);
    }

    /**
     * True for JDK platform classes, which keep lenient conversion instead of
     * structural binding (their internals are not meaningful bean properties).
     */
    /**
     * Cheap kinds/targets guard for whole-type bridge converters: primitives
     * and JDK built-ins cannot carry class-level annotations, so hot scalar
     * and container paths skip the bridge lookup map entirely.
     */
    private static boolean mayHaveBridgeTypeConverter(Class<?> type, Kind kind) {
        return kind.mayHaveBridgeConverter
                && type != null && !type.isPrimitive() && !type.isArray()
                && !isJdkClass(type);
    }

    static boolean isJdkClass(Class<?> type) {
        String name = type.getName();
        return name.startsWith("java.") || name.startsWith("jdk.") || name.startsWith("sun.");
    }

    /** Return the Java default value for a type. */
    static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == double.class) return 0.0;
        if (type == float.class) return 0.0f;
        if (type == boolean.class) return false;
        if (type == short.class) return (short) 0;
        if (type == byte.class) return (byte) 0;
        if (type == char.class) return '\0';
        return null;
    }

    /** Extract the i-th type argument from a ParameterizedType. */
    private static Type extractTypeArgument(Type genericType, int index) {
        if (genericType instanceof ParameterizedType pt) {
            Type[] args = pt.getActualTypeArguments();
            if (args.length > index) {
                Type arg = args[index];
                // Bounded wildcards bind as their bound (issue #283):
                // List<? extends Page<Order>> extracts Page<Order>, not a
                // wildcard that parameterized-target checks cannot see.
                if (arg instanceof java.lang.reflect.WildcardType wildcard) {
                    if (wildcard.getLowerBounds().length > 0) {
                        return wildcard.getLowerBounds()[0];
                    }
                    Type[] upper = wildcard.getUpperBounds();
                    if (upper.length > 0 && !(upper[0] == Object.class)) {
                        return upper[0];
                    }
                }
                return arg;
            }
        }
        return Object.class;
    }

    /** Get the raw Class from a Type. */
    static Class<?> rawClass(Type type) {
        if (type instanceof Class<?> c) return c;
        if (type instanceof ParameterizedType pt) return (Class<?>) pt.getRawType();
        if (type instanceof java.lang.reflect.WildcardType wildcard) {
            // Upper bound when bounded (List<? extends Order> binds Orders);
            // lower bound when super-bounded (List<? super Order> binds
            // Orders for deserialization, matching extractTypeArgument);
            // unbounded wildcards keep Object.
            if (wildcard.getLowerBounds().length > 0) {
                return rawClass(wildcard.getLowerBounds()[0]);
            }
            Type[] upper = wildcard.getUpperBounds();
            if (upper.length > 0 && !(upper[0] == Object.class)) return rawClass(upper[0]);
            return Object.class;
        }
        if (type instanceof java.lang.reflect.GenericArrayType array) {
            // T[] with T resolved (or any generic array): the raw form is
            // the component's raw class as an array class.
            Class<?> component = rawClass(array.getGenericComponentType());
            return component.arrayType();
        }
        return Object.class;
    }

    /**
     * Cached {@code @JsonValue}/{@code @JsonCreator}-equivalent handlers for an enum class.
     * Null members mean absent. Resolved once per (mapper, class) via
     * {@link JqMapper#enumHandlers(Class)}; discovery failures throw at first use.
     *
     * <p>Public for build tools (annotation processor, Quarkus augmentation)
     * that resolve the same description at build time to emit direct calls.
     * Application code should prefer {@link JqMapper} and {@link EnumBinding}.</p>
     *
     * @param valueAccessor zero-arg instance method whose result is the wire form (may be null)
     * @param creator       single-arg static factory or constructor (may be null)
     * @param creatorArgClass raw creator parameter class (null when no creator)
     * @param creatorArgType  generic creator parameter type (null when no creator)
     * @param wireNames     constant name to wire name from per-constant renames
     *                      (e.g. Jackson {@code @JsonProperty}; empty when none)
     * @param leniency      native {@code @JqEnum} policy (null when absent)
     * @param defaultConstant constant name bound for unknown wire values
     *                      (Jackson {@code @JsonEnumDefaultValue}; null when absent)
     */
    public record EnumHandlers(Method valueAccessor, Executable creator,
                        Class<?> creatorArgClass, Type creatorArgType,
                        java.util.Map<String, String> wireNames, EnumLeniency leniency,
                        String defaultConstant) {}

    /**
     * Native {@code @JqEnum} leniency policy (null when the annotation is
     * absent — strict behavior). The normalized map goes from normalized wire
     * name to constant name, built once at handler resolution.
     *
     * <p>Public alongside {@link TypeConverter.EnumHandlers} for build-time resolution.</p>
     */
    public record EnumLeniency(java.util.Set<JqEnum.Normalize> normalizations,
                        JqEnum.OnUnknown onUnknown,
                        java.util.Map<String, String> normalizedWire) {}

    /**
     * Resolve enum handlers from the mapper's bridges (native annotations are
     * always consulted first — currently no native equivalent exists, so this
     * is bridge-driven). Malformed signatures fail fast.
     *
     * <p>Public for build tools that must resolve the exact description the
     * runtime would compute, in order to emit direct calls instead of
     * reflective invocation.</p>
     *
     * @return the handlers, or empty when the class declares neither
     */
    public static java.util.Optional<EnumHandlers> resolveEnumHandlers(
            Class<?> type, List<io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge> bridges) {
        EnumLeniency leniency = resolveEnumLeniency(type, bridges);
        String defaultConstant = null;
        for (io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge bridge : bridges) {
            defaultConstant = bridge.resolveEnumDefaultConstant(type);
            if (defaultConstant != null) break;
        }
        Method accessor = null;
        Executable creator = null;
        for (io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge bridge : bridges) {
            if (accessor == null) {
                Method m = bridge.resolveJsonValueAccessor(type);
                if (m != null) {
                    validateValueAccessor(m, type);
                    accessor = m;
                }
            }
            // A present @JqEnum takes over deserialization: bridge creators
            // are ignored for that enum (serialization accessors still apply).
            // Enum creators stay single-arg (delegating): multi-arg bridge
            // creators are not enum-applicable and read as absent here.
            if (creator == null && leniency == null) {
                Executable e = bridge.resolveJsonCreator(type);
                if (e != null && e.getParameterCount() == 1) {
                    validateCreator(e, type);
                    creator = e;
                }
            }
            if (accessor != null && (creator != null || leniency != null)) break;
        }
        if (accessor == null && creator == null && leniency == null
                && defaultConstant == null) {
            java.util.Map<String, String> wireOnly =
                    resolveEnumWireNames(type, bridges);
            if (wireOnly.isEmpty()) return java.util.Optional.empty();
            return java.util.Optional.of(
                    new EnumHandlers(null, null, null, null, wireOnly, null, null));
        }
        Class<?> argClass = null;
        Type argType = null;
        if (creator != null) {
            argType = creator.getGenericParameterTypes()[0];
            argClass = rawClass(argType);
        }
        return java.util.Optional.of(new EnumHandlers(accessor, creator, argClass, argType,
                resolveEnumWireNames(type, bridges), leniency, defaultConstant));
    }

    /**
     * Native {@code @JqEnum} leniency for an enum type, or null when absent
     * (strict behavior preserved). Wire names come from the same
     * {@code @JqName}-first resolution as the strict path.
     */
    private static EnumLeniency resolveEnumLeniency(
            Class<?> type, List<io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge> bridges) {
        JqEnum spec = type.getAnnotation(JqEnum.class);
        if (spec == null) return null;
        java.util.Set<JqEnum.Normalize> normalizations = java.util.EnumSet.noneOf(JqEnum.Normalize.class);
        normalizations.addAll(java.util.List.of(spec.normalize()));
        java.util.Map<String, String> byWire = new java.util.LinkedHashMap<>();
        for (var entry : resolveEnumWireNames(type, bridges).entrySet()) {
            String key = normalizeWire(entry.getValue(), normalizations);
            String prev = byWire.putIfAbsent(key, entry.getKey());
            if (prev != null) {
                throw new JqMapperException("@JqEnum on " + type.getName() + ": '"
                        + prev + "' and '" + entry.getKey()
                        + "' normalize to the same wire name '" + key + "'");
            }
        }
        return new EnumLeniency(normalizations, spec.onUnknown(), byWire);
    }

    /**
     * Fold a wire value per the normalization flags (all ASCII-only and
     * locale-independent; no-ops avoid allocation when nothing changes).
     */
    static String normalizeWire(String wire, java.util.Set<JqEnum.Normalize> normalizations) {
        String result = wire;
        if (normalizations.contains(JqEnum.Normalize.TRIM)) result = result.strip();
        if (normalizations.contains(JqEnum.Normalize.LOWERCASE)) {
            StringBuilder folded = null;
            for (int i = 0; i < result.length(); i++) {
                char c = result.charAt(i);
                if (c >= 'A' && c <= 'Z') {
                    if (folded == null) {
                        folded = new StringBuilder(result.length());
                        folded.append(result, 0, i);
                    }
                    folded.append((char) (c + ('a' - 'A')));
                } else if (folded != null) {
                    folded.append(c);
                }
            }
            if (folded != null) result = folded.toString();
        }
        if (normalizations.contains(JqEnum.Normalize.SEPARATOR_FOLD) && result.indexOf('_') >= 0) {
            result = result.replace('_', '-');
        }
        return result;
    }

    /**
     * Per-constant wire names from rename annotations on the enum constants
     * (issue #95.1: Jackson {@code @JsonProperty("set-if-unset")} on constants,
     * resolved through bridges like any other field rename; issue #112: native
     * {@code @JqName} wins over bridges, like any other field rename).
     */
    private static java.util.Map<String, String> resolveEnumWireNames(
            Class<?> type, List<io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge> bridges) {
        java.util.Map<String, String> wireNames = new java.util.LinkedHashMap<>();
        for (Object constant : type.getEnumConstants()) {
            String name = ((Enum<?>) constant).name();
            java.lang.reflect.Field field;
            try {
                field = type.getField(name);
            } catch (NoSuchFieldException e) {
                continue;
            }
            JqName jqName = field.getAnnotation(JqName.class);
            if (jqName != null && !jqName.value().isEmpty()) {
                wireNames.put(name, jqName.value());
                continue;
            }
            for (io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge bridge : bridges) {
                String wire = bridge.resolveFieldName(field);
                if (wire != null && !wire.isEmpty()) {
                    wireNames.put(name, wire);
                    break;
                }
            }

        }
        return wireNames;
    }

    /** Fail fast on malformed value-accessor signatures (checked once per class). */
    private static void validateValueAccessor(Method m, Class<?> type) {
        if (java.lang.reflect.Modifier.isStatic(m.getModifiers()) || m.getParameterCount() != 0) {
            throw new JqMapperException("@JsonValue accessor must be a non-static no-arg method: "
                    + type.getName() + "#" + m.getName());
        }
        try {
            m.setAccessible(true);
        } catch (SecurityException se) {
            throw new JqMapperException("Cannot access @JsonValue accessor on " + type.getName(), se);
        }
    }

    /** Fail fast on malformed enum-creator signatures (checked once per class). */
    private static void validateCreator(Executable e, Class<?> type) {
        if (e.getParameterCount() != 1
                || (e instanceof Method m && !java.lang.reflect.Modifier.isStatic(m.getModifiers()))) {
            throw new JqMapperException("@JsonCreator must be a single-arg static factory or constructor: "
                    + type.getName() + "#" + e.getName());
        }
        try {
            e.setAccessible(true);
        } catch (SecurityException se) {
            throw new JqMapperException("Cannot access @JsonCreator on " + type.getName(), se);
        }
    }

    /** Invoke a creator factory with a converted scalar argument. Failures are fail-fast. */
    private static Object invokeCreator(EnumHandlers handlers, JqValue value,
                                        Class<?> targetType, JqMapper mapper) {
        Kind argKind = resolveKind(handlers.creatorArgClass(), handlers.creatorArgType());
        Object arg = convert(value, argKind, handlers.creatorArgClass(), handlers.creatorArgType(), mapper);
        try {
            if (handlers.creator() instanceof Constructor<?> c) return c.newInstance(arg);
            return ((Method) handlers.creator()).invoke(null, arg);
        } catch (ReflectiveOperationException | IllegalArgumentException e) {
            throw new JqMapperException("Failed to invoke @JsonCreator for " + targetType.getName(), e, true);
        }
    }

    /**
     * Per-constant wire name for an enum value, or null when it serializes
     * via {@code name()} (issue #95.1). {@code @JsonValue} accessors take
     * precedence (checked by the caller first).
     */
    private static String enumWireName(Enum<?> enumValue, JqMapper mapper) {
        return mapper.enumHandlers(enumValue.getClass())
                .map(h -> h.wireNames().get(enumValue.name()))
                .orElse(null);
    }

    /**
     * Compute an enum's wire form via its value accessor, converted to JSON.
     * Returns null when no accessor is present (caller falls back to {@code name()}).
     * A self-returning accessor (returns the enum itself) also falls back, avoiding recursion.
     */
    private static JqValue enumWireValue(Object enumValue, JqMapper mapper) {
        java.util.Optional<EnumHandlers> handlers = mapper.enumHandlers(enumValue.getClass());
        if (handlers.isEmpty() || handlers.get().valueAccessor() == null) return null;
        final Object result;
        try {
            result = handlers.get().valueAccessor().invoke(enumValue);
        } catch (ReflectiveOperationException e) {
            throw new JqMapperException("Failed to invoke @JsonValue accessor on "
                    + enumValue.getClass().getName(), e);
        }
        if (result == null || result == enumValue) return null;
        return toJqValue(result, mapper);
    }
}
