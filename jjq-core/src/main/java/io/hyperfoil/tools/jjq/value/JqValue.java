package io.hyperfoil.tools.jjq.value;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public sealed interface JqValue extends Comparable<JqValue>, Serializable
        permits JqNull, JqBoolean, JqNumber, JqString, JqArray, JqObject {

    enum Type {
        NULL, BOOLEAN, NUMBER, STRING, ARRAY, OBJECT;

        public String jqName() {
            return name().toLowerCase();
        }
    }

    Type type();

    default boolean isTruthy() {
        return this != JqNull.NULL && this != JqBoolean.FALSE;
    }

    default boolean isNull() { return this instanceof JqNull; }
    default boolean isBoolean() { return this instanceof JqBoolean; }
    default boolean isNumber() { return this instanceof JqNumber; }
    default boolean isString() { return this instanceof JqString; }
    default boolean isArray() { return this instanceof JqArray; }
    default boolean isObject() { return this instanceof JqObject; }
    /**
     * True for arrays and objects (composite types that contain other values).
     * @return {@code true} if this value is an array or object
     */
    default boolean isContainer() { return isArray() || isObject(); }
    /**
     * True for null, boolean, number, and string (leaf types).
     * @return {@code true} if this value is a scalar type
     */
    default boolean isScalar() { return !isContainer(); }
    /**
     * True for integral numbers (backed by long). False for non-numbers and floating-point.
     * @return {@code true} if this value is an integral number
     */
    default boolean isIntegralNumber() { return this instanceof JqNumber n && n.isIntegral(); }
    /**
     * True for floating-point numbers. False for non-numbers and integral numbers.
     * @return {@code true} if this value is a floating-point number
     */
    default boolean isFloatingPointNumber() { return this instanceof JqNumber n && !n.isIntegral(); }

    default boolean booleanValue() { throw new JqTypeError("Cannot get boolean from " + type()); }
    default long longValue() { throw new JqTypeError("Cannot get number from " + type()); }
    default BigDecimal decimalValue() { throw new JqTypeError("Cannot get number from " + type()); }
    default double doubleValue() { throw new JqTypeError("Cannot get number from " + type()); }
    default String stringValue() { throw new JqTypeError("Cannot get string from " + type()); }
    default List<JqValue> arrayValue() { throw new JqTypeError("Cannot get array from " + type()); }
    default Map<String, JqValue> objectValue() { throw new JqTypeError("Cannot get object from " + type()); }

    // Safe accessors with defaults — avoid instanceof checks and JqTypeError for optional access

    /**
     * Return the string value, or the default if this is not a string.
     * @param defaultValue the value to return if this is not a string
     * @return the string value, or {@code defaultValue}
     */
    default String asString(String defaultValue) {
        return isString() ? stringValue() : defaultValue;
    }

    /**
     * Return the long value, or the default if this is not a number.
     * @param defaultValue the value to return if this is not a number
     * @return the long value, or {@code defaultValue}
     */
    default long asLong(long defaultValue) {
        return isNumber() ? longValue() : defaultValue;
    }

    /**
     * Return the int value (narrowed from long), or the default if this is not a number.
     * @param defaultValue the value to return if this is not a number
     * @return the int value, or {@code defaultValue}
     */
    default int asInt(int defaultValue) {
        return isNumber() ? (int) longValue() : defaultValue;
    }

    /**
     * Return the double value, or the default if this is not a number.
     * @param defaultValue the value to return if this is not a number
     * @return the double value, or {@code defaultValue}
     */
    default double asDouble(double defaultValue) {
        return isNumber() ? doubleValue() : defaultValue;
    }

    /**
     * Return the boolean value, or the default if this is not a boolean.
     * @param defaultValue the value to return if this is not a boolean
     * @return the boolean value, or {@code defaultValue}
     */
    default boolean asBoolean(boolean defaultValue) {
        return isBoolean() ? booleanValue() : defaultValue;
    }

    // Coercing extractors — try to extract a numeric value from numbers or numeric strings

    /**
     * Try to extract a double from this value. Returns the double for numbers,
     * tries to parse {@code stringValue()} for strings, returns {@code null} otherwise.
     * Useful for data that may arrive as either a JSON number or a quoted numeric string.
     * @return the extracted double, or {@code null} if extraction fails
     */
    default Double tryDouble() {
        if (this instanceof JqNumber n) return n.doubleValue();
        if (this instanceof JqString s) {
            try { return Double.parseDouble(s.stringValue()); }
            catch (NumberFormatException e) { return null; }
        }
        return null;
    }

    /**
     * Try to extract a long from this value. Returns the long for numbers
     * (truncating non-integral values, e.g. 3.14 becomes 3), tries to parse
     * {@code stringValue()} for strings, returns {@code null} otherwise.
     * Useful for data that may arrive as either a JSON number or a quoted numeric string.
     * @return the extracted long, or {@code null} if extraction fails
     */
    default Long tryLong() {
        if (this instanceof JqNumber n) return n.longValue();
        if (this instanceof JqString s) {
            try { return Long.parseLong(s.stringValue()); }
            catch (NumberFormatException e) { return null; }
        }
        return null;
    }

    /**
     * Try to extract an int from this value. Returns the int for numbers
     * (truncating non-integral values and narrowing from long), tries to parse
     * {@code stringValue()} for strings, returns {@code null} otherwise.
     * Useful for data that may arrive as either a JSON number or a quoted numeric string.
     * @return the extracted int, or {@code null} if extraction fails
     */
    default Integer tryInt() {
        if (this instanceof JqNumber n) return (int) n.longValue();
        if (this instanceof JqString s) {
            try { return Integer.parseInt(s.stringValue()); }
            catch (NumberFormatException e) { return null; }
        }
        return null;
    }

    /**
     * Return the string representation: {@code stringValue()} for strings,
     * {@code null} for null, {@code toJsonString()} for all other types.
     * Useful for display, logging, and string extraction without requiring
     * the caller to check the type.
     * @return the string representation, or {@code null} for null values
     */
    default String asText() {
        return switch (this) {
            case JqString s -> s.stringValue();
            case JqNull ignored -> null;
            default -> toJsonString();
        };
    }

    /**
     * The original source text of this scalar, when it differs from the
     * typed rendering. The YAML parser attaches it to numbers and booleans
     * whose source form does not round-trip (e.g. {@code 0022}, {@code 3.10},
     * {@code yes}), so data binding to {@code String} can preserve what was
     * written instead of the resolved rendering ({@code "18"}, {@code "3.1"},
     * {@code "true"}). Null when absent: canonical scalars and every
     * JSON-sourced value carry no source text. Serialization, equality, and
     * queries always use the typed value and ignore this.
     *
     * @return the source text, or {@code null} when absent
     */
    default String sourceText() { return null; }

    /**
     * Return the int value, narrowing from long.
     * @return the int value
     * @throws JqTypeError if this value is not a number
     */
    default int intValue() {
        return (int) longValue();
    }

    /**
     * Return true if this value is empty: empty array, empty object, empty string, or null.
     * Numbers and booleans are never empty.
     * @return {@code true} if this value is empty
     */
    default boolean isEmpty() {
        return switch (this) {
            case JqNull ignored -> true;
            case JqArray a -> a.size() == 0;
            case JqObject o -> o.size() == 0;
            case JqString s -> s.stringValue().isEmpty();
            default -> false;
        };
    }

    /**
     * Return the array elements, or an empty list if this is not an array.
     * @return the array elements, or an empty list
     */
    default List<JqValue> asList() {
        return isArray() ? arrayValue() : List.of();
    }

    /**
     * Return the object entries, or an empty map if this is not an object.
     * @return the object entries, or an empty map
     */
    default Map<String, JqValue> asMap() {
        return isObject() ? objectValue() : Map.of();
    }

    // ========================================================================
    //  Recursive Java type bridge
    // ========================================================================

    /**
     * Recursively convert this JqValue to plain Java types.
     * <ul>
     *   <li>{@link JqNull} → {@code null}</li>
     *   <li>{@link JqBoolean} → {@link Boolean}</li>
     *   <li>{@link JqNumber} → {@link Long} (if integral) or {@link Double}</li>
     *   <li>{@link JqString} → {@link String}</li>
     *   <li>{@link JqArray} → {@link java.util.ArrayList}{@code <Object>} (recursively converted)</li>
     *   <li>{@link JqObject} → {@link java.util.LinkedHashMap}{@code <String, Object>} (recursively converted, insertion order preserved)</li>
     * </ul>
     *
     * <p>Unlike {@link #objectValue()} and {@link #arrayValue()} which return one-level-deep
     * {@code JqValue}-typed collections, this method is fully recursive — the returned
     * structure contains only standard Java types.</p>
     *
     * @return the recursively unwrapped Java representation, or {@code null} for {@link JqNull}
     */
    default Object toJavaObject() {
        return switch (this) {
            case JqNull ignored -> null;
            case JqBoolean b -> b.booleanValue();
            case JqNumber n when n.isNegativeZero() -> (Object) n.doubleValue();
            case JqNumber n -> n.isIntegral() ? n.integralValueExact() : n.doubleValue();
            case JqString s -> s.stringValue();
            case JqArray a -> {
                var list = new java.util.ArrayList<>(a.size());
                for (JqValue element : a) {
                    list.add(element.toJavaObject());
                }
                yield list;
            }
            case JqObject o -> {
                // Size the table for the known entry count: the default
                // constructor allocates a 16-slot table on first put even
                // for a single key (HashMap resizes lazily from threshold 0),
                // and grows it again past 12 entries.
                int size = o.size();
                var map = new java.util.LinkedHashMap<String, Object>((int) (size / 0.75f) + 1);
                o.forEach((key, val) -> map.put(key, val.toJavaObject()));
                yield map;
            }
        };
    }

    // ========================================================================
    //  Convenience methods for object/array manipulation
    // ========================================================================

    /**
     * Get a field value from an object. Returns {@link JqNull#NULL} for missing keys
     * and for non-object values (enables fluent navigation chains).
     *
     * <p>This method is defined on {@link JqValue} (not just {@link JqObject}) so it can
     * be called on any value without an {@code instanceof} check. Non-object values
     * silently return {@link JqNull#NULL} instead of throwing, enabling fluent chaining:</p>
     * <pre>{@code
     * // Safe chaining — never throws, even if "user" is not an object
     * String name = data.getField("user").getField("name").asString("unknown");
     *
     * // Jackson-compatible alias: path() behaves identically to getField()
     * String name = data.path("user").path("name").asString("unknown");
     * }</pre>
     *
     * <p><b>When to use this vs {@link JqObject#get(String)}:</b></p>
     * <ul>
     *   <li>Use {@code getField()} when the value's type is unknown or you want null-safe
     *       chaining across multiple levels. This is the common case in application code.</li>
     *   <li>Use {@link JqObject#get(String)} when you already have a {@code JqObject} reference
     *       and want to avoid the {@code instanceof} check (marginal performance benefit in
     *       tight loops).</li>
     * </ul>
     *
     * <p>Both methods return {@link JqNull#NULL} for missing keys — they never return
     * Java {@code null}.</p>
     *
     * @param key the field name to look up
     * @return the field value, or {@link JqNull#NULL} if missing or not an object
     */
    default JqValue getField(String key) {
        if (this instanceof JqObject obj) return obj.get(key);
        return JqNull.NULL;
    }

    /**
     * Null-safe field navigation — alias for {@link #getField(String)}.
     *
     * <p>Provided for Jackson migration compatibility. Behaves identically to
     * {@code getField()}: returns the field value if this is an object and the key
     * exists, {@link JqNull#NULL} otherwise. Enables fluent chaining:</p>
     * <pre>{@code
     * // Jackson:  node.path("metadata").path("name").asText("")
     * // jjq:      value.path("metadata").path("name").asString("")
     * }</pre>
     *
     * <p>Note: jjq collapses Jackson's {@code MissingNode} and {@code NullNode}
     * into {@link JqNull#NULL}. Use {@link #tryGet(String)} when you need to
     * distinguish "key absent" from "key present with null value".</p>
     *
     * @param key the field name to look up
     * @return the field value, or {@link JqNull#NULL} if missing or not an object
     * @see #getField(String)
     */
    default JqValue path(String key) {
        return getField(key);
    }

    /**
     * Check whether this value represents a missing/absent node.
     *
     * <p>Provided for Jackson migration compatibility. In Jackson, {@code isMissingNode()}
     * returns true for the sentinel {@code MissingNode} returned by {@code path()} when
     * a key doesn't exist. In jjq, absent keys return {@link JqNull#NULL}, so this
     * method returns {@code true} for null values.</p>
     *
     * <p>Use {@link #tryGet(String)} when you need to distinguish between a truly
     * absent key and a key present with JSON null.</p>
     *
     * @return {@code true} if this value is null (absent or explicitly null)
     */
    default boolean isMissingNode() {
        return isNull();
    }

    /**
     * Return the string value, or the default if this is not a string or is null.
     *
     * <p>Provided for Jackson migration compatibility. Equivalent to Jackson's
     * {@code JsonNode.asText(defaultValue)}. Differs from {@link #asText()} which
     * returns {@code toJsonString()} for non-string types; this method returns
     * the default instead.</p>
     *
     * @param defaultValue the value to return if this is not a string
     * @return the string value, or {@code defaultValue}
     */
    default String asText(String defaultValue) {
        return isString() ? stringValue() : defaultValue;
    }

    /**
     * Return display text with Jackson-compatible container handling: null
     * yields the default, containers yield {@code ""} (Jackson's
     * {@code asText()} behavior), everything else follows {@link #asText()}.
     * Total: never throws and never returns null for a non-null default.
     *
     * @param defaultValue the value for null inputs
     * @return the display text, {@code ""} for containers, or {@code defaultValue}
     */
    default String asDisplayText(String defaultValue) {
        if (isNull()) return defaultValue;
        if (isContainer()) return "";
        return asText();
    }

    /**
     * Return a field's text with Jackson-compatible container handling:
     * missing or null fields yield the default, containers yield {@code ""}
     * (Jackson's {@code asText()} behavior), everything else follows
     * {@link #asText(String)}.
     *
     * <p>The container rule applies to the <em>field value</em>: calling this
     * on a non-object receiver still yields the default, since {@link #path}
     * on it returns null.</p>
     *
     * @param field        the field name to read
     * @param defaultValue the value for missing/null/non-string scalars
     * @return the field text, {@code ""} for containers, or {@code defaultValue}
     */
    default String pathText(String field, String defaultValue) {
        JqValue node = path(field);
        if (node.isContainer()) return "";
        return node.asText(defaultValue);
    }

    /**
     * Return a field's boolean, or the default unless the field holds a real
     * boolean (missing, null, and non-boolean values all yield the default).
     *
     * @param field        the field name to read
     * @param defaultValue the value for missing/null/non-boolean fields
     * @return the field value, or {@code defaultValue}
     */
    default boolean pathBoolean(String field, boolean defaultValue) {
        return path(field).asBoolean(defaultValue);
    }

    /**
     * Return a field's long (via {@link #asLong(long)}), or the default when
     * the field is missing, null, or not a number.
     *
     * @param field        the field name to read
     * @param defaultValue the value for missing/null/non-number fields
     * @return the field value, or {@code defaultValue}
     */
    default long pathLong(String field, long defaultValue) {
        return path(field).asLong(defaultValue);
    }

    /**
     * Return a field's int, narrowed like {@link #asInt(int)}, or the default
     * when the field is missing, null, or not a number.
     *
     * @param field        the field name to read
     * @param defaultValue the value for missing/null/non-number fields
     * @return the field value, or {@code defaultValue}
     */
    default int pathInt(String field, int defaultValue) {
        return path(field).asInt(defaultValue);
    }

    /**
     * Returns a new object with the field added or replaced.
     * If the key already exists, the value is replaced at its current position.
     *
     * @param key the field name
     * @param value the value to set
     * @return a new object with the field added or replaced
     * @throws JqTypeError if this value is not an object
     */
    default JqValue withField(String key, JqValue value) {
        if (this instanceof JqObject obj) return obj.with(key, value);
        throw new JqTypeError("Cannot set field on " + type().jqName());
    }

    /**
     * Get an element from an array. Supports negative indexing ({@code -1} = last).
     * Returns {@link JqNull#NULL} for non-array values (enables fluent navigation chains).
     * @param index the array index (supports negative indexing)
     * @return the element at the given index, or {@link JqNull#NULL}
     */
    default JqValue getElement(int index) {
        if (this instanceof JqArray arr) return arr.get(index);
        return JqNull.NULL;
    }

    /**
     * Returns a new array with the element at the given index replaced.
     * Supports negative indexing ({@code -1} = last).
     *
     * @param index the array index (supports negative indexing)
     * @param value the replacement value
     * @return a new array with the element replaced
     * @throws JqTypeError if this value is not an array
     * @throws IndexOutOfBoundsException if the resolved index is out of range
     */
    default JqValue withElement(int index, JqValue value) {
        if (this instanceof JqArray arr) return arr.with(index, value);
        throw new JqTypeError("Cannot set element on " + type().jqName());
    }

    /**
     * Get a field value from an object if the field exists, returning an {@link java.util.Optional}.
     * Returns an empty Optional if the key is missing or this is not an object.
     * Returns {@code Optional.of(value)} if the key exists — including
     * {@code Optional.of(JqNull.NULL)} when the key is present with a JSON null value.
     *
     * <p>This distinguishes between a missing key and a key with a null value,
     * which is not possible with {@link #getField(String)} (both return {@link JqNull#NULL}).
     * Aligns with the JDK 28 {@code jdk.incubator.json.JsonValue.tryGet(String)} convention.</p>
     *
     * <p>Use this when you need to distinguish "key absent" from "key present with null value",
     * or when you want to use {@code Optional} combinators:</p>
     * <pre>{@code
     * // Extract a string if the field exists, null otherwise
     * String filter = config.tryGet("filter").map(v -> v.asString(null)).orElse(null);
     *
     * // Execute logic only if the field is present
     * data.tryGet("callback").ifPresent(cb -> handleCallback(cb));
     *
     * // Provide a default JqValue for missing fields
     * JqValue timeout = config.tryGet("timeout").orElse(JqNumber.of(30));
     * }</pre>
     *
     * @param key the field name to look up
     * @return an Optional containing the field value, or empty if the key is missing or
     *         this is not an object
     * @see #getField(String)
     */
    default Optional<JqValue> tryGet(String key) {
        if (this instanceof JqObject obj) return obj.tryGet(key);
        return Optional.empty();
    }

    /**
     * Check if this object contains a field with the given key.
     * Returns {@code false} for non-object values.
     * @param key the field name to check
     * @return {@code true} if this object contains the given key
     */
    default boolean has(String key) {
        return this instanceof JqObject obj && obj.has(key);
    }

    /**
     * Check if this array contains an element at the given index.
     * Supports negative indexing. Returns {@code false} for non-array values.
     * @param index the array index to check (supports negative indexing)
     * @return {@code true} if this array contains an element at the given index
     */
    default boolean has(int index) {
        return this instanceof JqArray arr && arr.has(index);
    }

    /**
     * Navigate a JSON Pointer path (RFC 6901). Tokens are separated by {@code /}.
     * Array elements are accessed by numeric tokens. Returns {@link JqNull#NULL}
     * for missing paths or type mismatches (null-safe).
     *
     * <p>Supports RFC 6901 escape sequences: {@code ~0} for {@code ~}, {@code ~1} for {@code /}.</p>
     *
     * <p>Examples:</p>
     * <pre>{@code
     * data.at("/users/0/name")           // equivalent to data.getField("users").getElement(0).getField("name")
     * data.at("/config/database~1pool")  // field name containing "/" → "database/pool"
     * }</pre>
     *
     * @param pointer a JSON Pointer string starting with {@code /}, or empty string for this value
     * @return the value at the pointer path, or {@link JqNull#NULL} if not found
     */
    default JqValue at(String pointer) {
        if (pointer == null || pointer.isEmpty()) return this;
        JqValue current = this;
        int start = pointer.charAt(0) == '/' ? 1 : 0;
        while (start <= pointer.length()) {
            int end = pointer.indexOf('/', start);
            if (end < 0) end = pointer.length();
            String token = pointer.substring(start, end);
            // Unescape RFC 6901: ~1 → /, ~0 → ~ (order matters per spec)
            if (token.indexOf('~') >= 0) {
                token = token.replace("~1", "/").replace("~0", "~");
            }
            if (current instanceof JqArray arr) {
                try {
                    current = arr.get(Integer.parseInt(token));
                } catch (NumberFormatException e) {
                    return JqNull.NULL;
                }
            } else {
                current = current.getField(token);
            }
            if (current instanceof JqNull) return JqNull.NULL;
            start = end + 1;
        }
        return current;
    }

    /**
     * Get a required field value from an object. Like {@link #getField(String)} but
     * throws {@link JqTypeError} if the field is missing or this is not an object.
     *
     * @param key the field name to look up
     * @return the field value
     * @throws JqTypeError if the field is missing, the value is null, or this is not an object
     */
    default JqValue required(String key) {
        JqValue val = getField(key);
        if (val instanceof JqNull) {
            throw new JqTypeError("Required field '" + key + "' is missing or null");
        }
        return val;
    }

    /**
     * Get a required element from an array. Like {@link #getElement(int)} but
     * throws {@link JqTypeError} if the index is out of bounds or this is not an array.
     *
     * @param index the array index (supports negative indexing)
     * @return the element at the given index
     * @throws JqTypeError if the index is out of bounds or this is not an array
     */
    default JqValue required(int index) {
        if (this instanceof JqArray arr) {
            if (!arr.has(index)) {
                throw new JqTypeError("Required index " + index + " is out of bounds (size: " + arr.size() + ")");
            }
            return arr.get(index);
        }
        throw new JqTypeError("Cannot index " + type().jqName() + " with number");
    }

    default int length() {
        return switch (this) {
            case JqNull ignored -> 0;
            case JqBoolean ignored -> throw new JqTypeError("boolean has no length");
            case JqNumber ignored -> throw new JqTypeError("number has no length");
            case JqString s -> s.stringValue().length();
            case JqArray a -> a.size();
            case JqObject o -> o.size();
        };
    }

    /**
     * Container size with Jackson {@code JsonNode.size()} semantics: objects
     * and arrays count their entries, everything else is 0. Total — never
     * throws, unlike {@link #length()} (which measures strings and rejects
     * booleans and numbers).
     *
     * @return the entry count for containers, 0 otherwise
     */
    default int size() {
        return 0;
    }

    private static BigDecimal boundedArithmeticDecimal(JqNumber n) {
        BigDecimal value = n.decimalValue();
        if (Math.abs((long) value.scale()) > ParseOptions.DEFAULT_MAX_NUMBER_SCALE) {
            throw new JqTypeError("Number scale " + value.scale()
                    + " exceeds safe arithmetic limit " + ParseOptions.DEFAULT_MAX_NUMBER_SCALE);
        }
        return value;
    }

    default JqValue add(JqValue other) {
        if (other instanceof JqNull) return this;
        return switch (this) {
            case JqNull ignored -> other;
            case JqNumber n when other instanceof JqNumber m -> {
                if (n.isLongBacked() && m.isLongBacked()) {
                    try {
                        yield JqNumber.of(Math.addExact(n.longValue(), m.longValue()));
                    } catch (ArithmeticException ignored) {
                        // Fall through to BigDecimal on 64-bit overflow
                    }
                }
                if (n.isNaN() || n.isInfinite() || m.isNaN() || m.isInfinite()) {
                    yield JqNumber.of(n.doubleValue() + m.doubleValue());
                }
                yield JqNumber.of(boundedArithmeticDecimal(n).add(boundedArithmeticDecimal(m)));
            }
            case JqNumber ignored -> throw arithTypeError(this, other, "added");
            case JqString s -> JqString.of(s.stringValue() + other.stringValue());
            case JqArray a -> {
                var list = new java.util.ArrayList<>(a.arrayValue());
                list.addAll(other.arrayValue());
                yield JqArray.of(list);
            }
            case JqObject o -> o.merge((JqObject) other);
            default -> throw arithTypeError(this, other, "added");
        };
    }

    default JqValue subtract(JqValue other) {
        // null - null = 0 in jq
        if (this instanceof JqNull && other instanceof JqNull) return JqNumber.of(0);
        return switch (this) {
            case JqNumber n when other instanceof JqNumber m -> {
                if (n.isLongBacked() && m.isLongBacked()) {
                    try {
                        yield JqNumber.of(Math.subtractExact(n.longValue(), m.longValue()));
                    } catch (ArithmeticException ignored) {
                        // Fall through to BigDecimal on 64-bit overflow
                    }
                }
                if (n.isNaN() || n.isInfinite() || m.isNaN() || m.isInfinite()) {
                    yield JqNumber.of(n.doubleValue() - m.doubleValue());
                }
                yield JqNumber.of(boundedArithmeticDecimal(n).subtract(boundedArithmeticDecimal(m)));
            }
            case JqNumber n -> JqNumber.of(n.decimalValue().subtract(other.decimalValue()));
            case JqArray a -> {
                var toRemove = other.arrayValue();
                var list = new java.util.ArrayList<>(a.arrayValue());
                list.removeAll(toRemove);
                yield JqArray.of(list);
            }
            default -> throw arithTypeError(this, other, "subtracted");
        };
    }

    default JqValue multiply(JqValue other) {
        if (this instanceof JqNull || other instanceof JqNull) {
            return JqNull.NULL;
        }
        if (this instanceof JqNumber n && other instanceof JqNumber m) {
            if (n.isLongBacked() && m.isLongBacked()) {
                try {
                    return JqNumber.of(Math.multiplyExact(n.longValue(), m.longValue()));
                } catch (ArithmeticException ignored) {
                    // Fall through to BigDecimal on 64-bit overflow
                }
            }
            if (n.isNaN() || n.isInfinite() || m.isNaN() || m.isInfinite()) {
                return JqNumber.of(n.doubleValue() * m.doubleValue());
            }
            return JqNumber.of(n.decimalValue().multiply(m.decimalValue()));
        }
        if (this instanceof JqObject o1 && other instanceof JqObject o2) {
            return o1.deepMerge(o2);
        }
        if (this instanceof JqString s && other instanceof JqNumber n) {
            return repeatString(s, n);
        }
        if (this instanceof JqNumber n && other instanceof JqString s) {
            return repeatString(s, n);
        }
        if (this instanceof JqString s && other instanceof JqObject) {
            throw new JqTypeError("Cannot multiply string and object");
        }
        throw new JqTypeError("Cannot multiply " + type() + " and " + other.type());
    }

    /**
     * Maximum recursion depth for deep merge and comparison operations.
     * @hidden
     */
    static final int MAX_MERGE_DEPTH = 10000;

    // Deep merge implementation moved to JqObject.deepMerge()

    private static JqValue repeatString(JqString s, JqNumber n) {
        double d = n.doubleValue();
        if (Double.isNaN(d)) return JqNull.NULL;
        int count = (int) Math.floor(d);
        if (count < 0) return JqNull.NULL;
        if (count == 0) return JqString.EMPTY;
        long resultLen = (long) s.stringValue().length() * count;
        if (resultLen > 100_000_000) {
            throw new JqTypeError("Repeat string result too long");
        }
        return JqString.of(s.stringValue().repeat(count));
    }

    default JqValue divide(JqValue other) {
        if (this instanceof JqNumber n && other instanceof JqNumber m) {
            if (m.isIntegral() && m.longValue() == 0) {
                throw divisionByZero(n);
            }
            if (n.isNaN() || n.isInfinite() || m.isNaN() || m.isInfinite()) {
                // IEEE semantics via doubles: inf/2=inf, 1/inf=0, nan propagates
                // (BigDecimal cannot represent these; decimal fallback would lie).
                double d = m.doubleValue();
                if (d == 0.0) throw divisionByZero(n);
                return JqNumber.of(n.doubleValue() / d);
            }
            return JqNumber.of(n.decimalValue().divide(m.decimalValue(), java.math.MathContext.DECIMAL128));
        }
        if (this instanceof JqString s && other instanceof JqString sep) {
            var parts = s.stringValue().split(java.util.regex.Pattern.quote(sep.stringValue()), -1);
            var list = new java.util.ArrayList<JqValue>(parts.length);
            for (String p : parts) list.add(JqString.of(p));
            return JqArray.of(list);
        }
        throw new JqTypeError("Cannot divide " + type() + " by " + other.type());
    }

    default JqValue modulo(JqValue other) {
        if (this instanceof JqNumber n && other instanceof JqNumber m) {
            double a = n.doubleValue();
            double b = m.doubleValue();
            // Handle nan/infinite with IEEE 754 semantics
            if (Double.isNaN(a) || Double.isNaN(b)) {
                return JqNumber.of(Double.NaN);
            }
            if (b == 0.0) {
                throw moduloByZero(n, m);
            }
            if (Double.isInfinite(a) && Double.isInfinite(b)) {
                // jq converts to long long: inf→LLONG_MAX, -inf→LLONG_MIN, then does integer %
                long la = a > 0 ? Long.MAX_VALUE : Long.MIN_VALUE;
                long lb = b > 0 ? Long.MAX_VALUE : Long.MIN_VALUE;
                return JqNumber.of(la % lb);
            }
            if (Double.isInfinite(a)) {
                // inf % finite = 0 in jq (converts inf to LLONG_MAX/MIN, % finite ≈ 0)
                return JqNumber.of(0);
            }
            if (Double.isInfinite(b)) {
                // finite % inf = the finite value in jq
                return JqNumber.of(a % b);
            }
            if (n.isIntegral() && m.isIntegral()) {
                return JqNumber.of(n.longValue() % m.longValue());
            }
            return JqNumber.of(a % b);
        }
        throw new JqTypeError("Cannot modulo " + type() + " by " + other.type());
    }

    default JqValue negate() {
        if (this instanceof JqNumber n) {
            if (n.isNaN() || n.isInfinite()) return JqNumber.of(-n.doubleValue());
            return JqNumber.of(n.decimalValue().negate());
        }
        throw negateTypeError(this);
    }

    @Override
    default int compareTo(JqValue other) {
        if (this instanceof JqString a && other instanceof JqString b) {
            return a.stringValue().compareTo(b.stringValue());
        }
        if (this instanceof JqNumber a && other instanceof JqNumber b
                && a.isLongBacked() && b.isLongBacked()) {
            return Long.compare(a.longValue(), b.longValue());
        }
        return compareToDepth(this, other, 0);
    }

    private static int typeRank(JqValue v) {
        if (v instanceof JqNumber) return Type.NUMBER.ordinal();
        if (v instanceof JqString) return Type.STRING.ordinal();
        if (v instanceof JqObject) return Type.OBJECT.ordinal();
        if (v instanceof JqArray) return Type.ARRAY.ordinal();
        if (v instanceof JqBoolean) return Type.BOOLEAN.ordinal();
        if (v instanceof JqNull) return Type.NULL.ordinal();
        throw new NullPointerException();
    }

    private static int compareNumbers(JqNumber n, JqNumber m) {
        // Signed zero compares equal to any zero (jq numeric order).
        if ((n.isNegativeZero() || m.isNegativeZero())
                && n.doubleValue() == 0.0 && m.doubleValue() == 0.0) {
            return 0;
        }
        if (n.isNaN() || n.isInfinite() || m.isNaN() || m.isInfinite()) {
            return Double.compare(n.doubleValue(), m.doubleValue());
        }
        if (n.isLongBacked() && m.isLongBacked()) {
            return Long.compare(n.longValue(), m.longValue());
        }
        // Fast path: compare via doubles when no BigDecimal is involved
        if (!n.isLongBacked() && !m.isLongBacked()) {
            return Double.compare(n.doubleValue(), m.doubleValue());
        }
        return n.decimalValue().compareTo(m.decimalValue());
    }

    /**
     * Depth-limited comparison of two JqValues.
     * @param a the left-hand value
     * @param b the right-hand value
     * @param depth the current recursion depth
     * @return a negative integer, zero, or a positive integer as {@code a} is less than, equal to, or greater than {@code b}
     * @hidden
     */
    static int compareToDepth(JqValue a, JqValue b, int depth) {
        // Iterative descent for linear chains (single-element arrays, single-key objects)
        while (true) {
            if (depth > MAX_MERGE_DEPTH) {
                throw new JqTypeError("Comparison too deep");
            }
            switch (a) {
                case JqNull ignored -> {
                    return b instanceof JqNull ? 0 : Type.NULL.ordinal() - typeRank(b);
                }
                case JqBoolean ab -> {
                    if (b instanceof JqBoolean bb) return Boolean.compare(ab.booleanValue(), bb.booleanValue());
                    return Type.BOOLEAN.ordinal() - typeRank(b);
                }
                case JqNumber n -> {
                    if (b instanceof JqNumber m) return compareNumbers(n, m);
                    return Type.NUMBER.ordinal() - typeRank(b);
                }
                case JqString s -> {
                    if (b instanceof JqString bs) return s.stringValue().compareTo(bs.stringValue());
                    return Type.STRING.ordinal() - typeRank(b);
                }
                case JqArray arr -> {
                    if (!(b instanceof JqArray other)) {
                        return Type.ARRAY.ordinal() - typeRank(b);
                    }
                    int thisSize = arr.size();
                    int otherSize = other.size();
                    int minSize = Math.min(thisSize, otherSize);
                    if (minSize == 0) return Integer.compare(thisSize, otherSize);
                    // Compare all but the last element recursively
                    for (int i = 0; i < minSize - 1; i++) {
                        int cmp = compareToDepth(arr.elementAt(i), other.elementAt(i), depth + 1);
                        if (cmp != 0) return cmp;
                    }
                    // Tail-iterate on the last element
                    if (thisSize != otherSize) {
                        int cmp = compareToDepth(arr.elementAt(minSize - 1), other.elementAt(minSize - 1), depth + 1);
                        if (cmp != 0) return cmp;
                        return Integer.compare(thisSize, otherSize);
                    }
                    a = arr.elementAt(minSize - 1);
                    b = other.elementAt(minSize - 1);
                    depth++;
                    continue; // iterate instead of recurse
                }
                case JqObject obj -> {
                    if (!(b instanceof JqObject otherObj)) {
                        return Type.OBJECT.ordinal() - typeRank(b);
                    }
                    int sizeCmp = Integer.compare(obj.size(), otherObj.size());
                    if (sizeCmp != 0) return sizeCmp;
                    String[] thisKeys = obj.sortedKeys();
                    String[] otherKeys = otherObj.sortedKeys();
                    for (int i = 0; i < thisKeys.length; i++) {
                        int keyCmp = thisKeys[i].compareTo(otherKeys[i]);
                        if (keyCmp != 0) return keyCmp;
                    }
                    if (thisKeys.length == 0) return 0;
                    // Compare values using JqObject.get() directly — uses hash index
                    // for objects > 32 keys, unlike objectValue().get() which always
                    // does linear scan via ArrayBackedMap.
                    for (int i = 0; i < thisKeys.length - 1; i++) {
                        int valCmp = compareToDepth(obj.get(thisKeys[i]), otherObj.get(otherKeys[i]), depth + 1);
                        if (valCmp != 0) return valCmp;
                    }
                    // Tail-iterate on the last value
                    a = obj.get(thisKeys[thisKeys.length - 1]);
                    b = otherObj.get(otherKeys[otherKeys.length - 1]);
                    depth++;
                    continue; // iterate instead of recurse
                }
            }
        }
    }

    String toJsonString();

    /**
     * Append the JSON representation of this value to the given StringBuilder.
     * This is the low-level serialization primitive -- {@link #toJsonString()} is
     * a convenience wrapper that uses a thread-local buffer internally.
     * <p>
     * For nested structures (arrays, objects), this method calls {@code appendTo}
     * recursively on child values, writing everything into the single shared buffer
     * without creating intermediate StringBuilders.
     *
     * @param sb the StringBuilder to append to
     */
      void appendTo(StringBuilder sb);

    /**
     * Serialize this value directly to a segmented {@link CharOutput} buffer.
     *
     * @param out the CharOutput to append to
     */
    default void appendTo(CharOutput out) {
        out.appendValue(this);
    }

    /**
     * Serialize this value directly to a UTF-8 byte buffer.
     * This is the byte-oriented counterpart to {@link #appendTo(StringBuilder)}.
     * <p>
     * Optimizations vs the char-based path:
     * <ul>
     *   <li>Deferred-bytes {@link JqString} values copy raw source bytes (zero encoding)</li>
     *   <li>{@link JqObject} writes pre-computed interned key bytes directly</li>
     *   <li>No intermediate {@code String} or {@code StringBuilder} allocation</li>
     * </ul>
     *
     * @param out the byte output buffer to write to
     */
    void appendToBytes(ByteOutput out);

    /**
     * Estimated size in bytes of the source this value was parsed from.
     * Returns the source byte length for values created by {@link JqValues#parse(byte[])}
     * or the source string length (char count, approximating byte count for ASCII JSON)
     * for values created by {@link JqValues#parse(String)}.
     *
     * <p>Returns {@code 1} for programmatically constructed values, deserialized values,
     * or scalar root values. This is safe for direct use as a Caffeine cache weight
     * (which requires positive values).</p>
     *
     * <p>O(1) — no tree walking, no serialization. Designed for cache weighers.</p>
     *
     * @return the estimated size in bytes
     */
    default int estimatedSizeInBytes() { return 1; }

    // ========================================================================
    //  Error factory methods — extracted from arithmetic to reduce bytecode
    //  size of hot default methods (issue #61).
    // ========================================================================

    private static JqTypeError arithTypeError(JqValue left, JqValue right, String verb) {
        return new JqTypeError(left.type().jqName() + " (" + truncateForError(left.toJsonString()) + ") and "
                + right.type().jqName() + " (" + truncateForError(right.toJsonString()) + ") cannot be " + verb);
    }

    private static JqTypeError divisionByZero(JqNumber n) {
        return new JqTypeError("number (" + n.toJsonString() + ") and number (0) cannot be divided because the divisor is zero");
    }

    private static JqTypeError moduloByZero(JqNumber n, JqNumber m) {
        return new JqTypeError("number (" + n.toJsonString() + ") and number (" + m.toJsonString()
                + ") cannot be divided (remainder) because the divisor is zero");
    }

    private static JqTypeError negateTypeError(JqValue val) {
        return new JqTypeError(val.type().jqName() + " (" + truncateForError(val.toJsonString()) + ") cannot be negated");
    }

    /** Truncate value string for error messages (jq uses 25 chars + "...") */
    private static String truncateForError(String jsonStr) {
        // jq truncation: if the full JSON representation exceeds 30 UTF-8 bytes,
        // truncate content to fit in 24 UTF-8 bytes and append "..." (or "...\"" for strings).
        byte[] fullBytes = jsonStr.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (fullBytes.length < 30) return jsonStr;

        if (jsonStr.startsWith("\"") && jsonStr.endsWith("\"")) {
            // String value — truncate inner content to fit in 24 UTF-8 bytes
            String inner = jsonStr.substring(1, jsonStr.length() - 1);
            // Build truncated content codepoint by codepoint
            var sb = new StringBuilder();
            int byteCount = 0;
            for (int i = 0; i < inner.length(); ) {
                int cp = inner.codePointAt(i);
                int cpBytes = Character.toString(cp).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                if (byteCount + cpBytes > 24) break;
                sb.appendCodePoint(cp);
                byteCount += cpBytes;
                i += Character.charCount(cp);
            }
            return "\"" + sb + "...\"";
        }
        // Non-string: truncate to fit in 26 UTF-8 bytes (26 + "..." = 29 total)
        var sb = new StringBuilder();
        int byteCount = 0;
        for (int i = 0; i < jsonStr.length(); ) {
            int cp = jsonStr.codePointAt(i);
            int cpBytes = Character.toString(cp).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (byteCount + cpBytes > 26) break;
            sb.appendCodePoint(cp);
            byteCount += cpBytes;
            i += Character.charCount(cp);
        }
        return sb + "...";
    }
}
