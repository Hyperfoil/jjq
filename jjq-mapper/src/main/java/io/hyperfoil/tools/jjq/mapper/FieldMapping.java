package io.hyperfoil.tools.jjq.mapper;

import io.hyperfoil.tools.jjq.JqProgram;
import io.hyperfoil.tools.jjq.value.*;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Type;

/**
 * Mapping metadata for a single record component / class field.
 * Holds the extraction strategy, the pre-resolved conversion kind,
 * and the MethodHandle for reading field values (serialization).
 *
 * <p>Instances are created once per field during class introspection and
 * cached in the parent {@link ClassMapping}.</p>
 *
 * <p>Two performance optimizations over naive dispatch:</p>
 * <ul>
 *   <li><b>Direct field access</b>: for simple {@code .fieldName} expressions (no
 *       {@code @JqField}), extracts via {@code JqObject.get(name)} directly instead
 *       of going through {@code JqProgram.apply()}. Avoids program shape detection
 *       and ThreadLocal VM lookup.</li>
 *   <li><b>Pre-resolved conversion kind</b>: the target type is resolved to an enum
 *       constant at introspection time. Conversion uses a single switch on the enum
 *       instead of a long if/else chain — no lambda classes, no anonymous inner classes,
 *       faster JIT warmup.</li>
 * </ul>
 */
final class FieldMapping {

    private final String name;            // Java field/component name
    private final String jsonName;        // JSON key for serialization (may differ from name due to @JqNaming)
    private final String directFieldName; // non-null for direct JqObject.get() extraction (no @JqField)
    private final JqProgram program;      // non-null for @JqField expressions
    private final Class<?> type;          // target Java type
    private final Type genericType;       // generic type (for List<T>, Map<String, V>, etc.)
    private final MethodHandle getter;    // reads the field value from an instance (for serialization)
    private final MethodHandle setter;    // writes the field value on an instance (POJO deserialization), null for records
    private final int constructorIndex;   // index in the canonical constructor parameter list (-1 for POJOs)
    private final boolean ignored;        // true if @JqIgnore is present
    private final boolean skipSerialize;  // true if excluded from serialization (WRITE_ONLY)
    private final boolean skipDeserialize; // true if excluded from deserialization (READ_ONLY)
    private final JqInclude.Include inclusion; // serialization inclusion strategy
    private final TypeConverter.Kind conversionKind; // pre-resolved conversion strategy
    private final boolean mayBeOptional; // true when runtime value could be Optional* (fast NON_NULL check)
    private final boolean generic; // declared type carries type variables (generic bean field, issue #283)
    private final ValueConverter<?> customConverter; // custom converter (from @JqConverter), null if none
    private final java.time.format.DateTimeFormatter formatter; // custom string format (from @JqFormat), null if none
    private final boolean stringShaped; // quote numbers/booleans on ser (from @JqFormat shape, validated at creation)
    private final String[] aliases; // alternative accepted keys on deser (null when none)
    private final boolean rawValue; // emit CharSequence content verbatim as JSON (ser only)
    private final io.hyperfoil.tools.jjq.mapper.spi.UnwrappedSpec unwrapped; // flatten config (#291)
    private final Class<?>[] views; // @JqView / @JsonView markers, null when undeclared (#297)
    private final String[] secureRoles; // @SecureField roles, null when unguarded (#296)
    private final int hierarchyDepth; // 0 = mapped class, 1 = superclass, ...

    /** Constructor for record components (positional constructor, no setter). */
    FieldMapping(String name, String directFieldName, JqProgram program,
                 Class<?> type, Type genericType,
                 MethodHandle getter, int constructorIndex, boolean ignored) {
        this(name, name, directFieldName, program, type, genericType, getter, null, constructorIndex, ignored, JqInclude.Include.ALWAYS, null, false, false, null, null, false, false, null, null, null);
    }

    /** Full constructor with all options. */
    FieldMapping(String name, String jsonName, String directFieldName, JqProgram program,
                 Class<?> type, Type genericType,
                 MethodHandle getter, MethodHandle setter, int constructorIndex,
                 boolean ignored, JqInclude.Include inclusion, ValueConverter<?> customConverter,
                 boolean skipSerialize, boolean skipDeserialize, String[] aliases,
                 java.time.format.DateTimeFormatter formatter, boolean stringShaped,
                 boolean rawValue,
                 io.hyperfoil.tools.jjq.mapper.spi.UnwrappedSpec unwrapped,
                 Class<?>[] views, String[] secureRoles) {
        this(name, jsonName, directFieldName, program, type, genericType, getter, setter,
                constructorIndex, ignored, inclusion, customConverter, skipSerialize,
                skipDeserialize, aliases, formatter, stringShaped, rawValue, unwrapped,
                views, secureRoles, 0);
    }

    /** Full constructor carrying inheritance depth for bridge ordering. */
    FieldMapping(String name, String jsonName, String directFieldName, JqProgram program,
                 Class<?> type, Type genericType,
                 MethodHandle getter, MethodHandle setter, int constructorIndex,
                 boolean ignored, JqInclude.Include inclusion, ValueConverter<?> customConverter,
                 boolean skipSerialize, boolean skipDeserialize, String[] aliases,
                 java.time.format.DateTimeFormatter formatter, boolean stringShaped,
                 boolean rawValue,
                 io.hyperfoil.tools.jjq.mapper.spi.UnwrappedSpec unwrapped,
                 Class<?>[] views, String[] secureRoles, int hierarchyDepth) {
        this.hierarchyDepth = hierarchyDepth;
        this.name = name;
        this.jsonName = jsonName.intern();
        this.directFieldName = directFieldName != null ? directFieldName.intern() : null;
        this.program = program;
        this.type = type;
        this.genericType = genericType;
        this.getter = getter;
        this.setter = setter;
        this.constructorIndex = constructorIndex;
        this.ignored = ignored;
        this.skipSerialize = skipSerialize;
        this.skipDeserialize = skipDeserialize;
        this.inclusion = inclusion;
        this.customConverter = customConverter;
        this.formatter = formatter;
        this.stringShaped = stringShaped;
        if (aliases != null) {
            aliases = aliases.clone();
            for (int i = 0; i < aliases.length; i++) aliases[i] = aliases[i].intern();
        }
        this.aliases = aliases;
        this.rawValue = rawValue;
        this.unwrapped = unwrapped;
        // Empty means an explicit annotation with no views: it stays
        // distinct from null (unannotated) for default-view inclusion.
        this.views = views != null ? views.clone() : null;
        this.secureRoles = secureRoles != null ? secureRoles.clone() : null;
        this.conversionKind = ignored ? TypeConverter.Kind.DEFAULT
                                     : TypeConverter.resolveKind(type, genericType);
        this.mayBeOptional = type == Object.class
                || type == java.util.Optional.class
                || type == java.util.OptionalInt.class
                || type == java.util.OptionalLong.class
                || type == java.util.OptionalDouble.class;
        this.generic = !ignored && carriesTypeVariable(genericType);
    }

    /** Whether the declared type mentions a {@link java.lang.reflect.TypeVariable} anywhere. */
    private static boolean carriesTypeVariable(Type type) {
        if (type instanceof java.lang.reflect.TypeVariable<?>) return true;
        if (type instanceof java.lang.reflect.ParameterizedType pt) {
            for (Type argument : pt.getActualTypeArguments()) {
                if (carriesTypeVariable(argument)) return true;
            }
            return false;
        }
        if (type instanceof java.lang.reflect.GenericArrayType array) {
            return carriesTypeVariable(array.getGenericComponentType());
        }
        if (type instanceof java.lang.reflect.WildcardType wildcard) {
            for (Type bound : wildcard.getUpperBounds()) {
                if (carriesTypeVariable(bound)) return true;
            }
            for (Type bound : wildcard.getLowerBounds()) {
                if (carriesTypeVariable(bound)) return true;
            }
        }
        return false;
    }

    /** Extract the field value from a JqValue (deserialization only). */
    JqValue extract(JqValue input) {
        if (ignored || skipDeserialize) return null;
        if (directFieldName != null) {
            // Direct field access, bypassing JqProgram entirely. The name is
            // interned at mapping creation, so identity lookup applies.
            if (input instanceof JqObject obj) {
                if (aliases == null) return obj.get(directFieldName);
                // Aliases: first present wins (explicit null counts as
                // present); the primary stays the serialization name.
                var hit = obj.tryGet(directFieldName);
                if (hit.isPresent()) return hit.get();
                for (String alias : aliases) {
                    hit = obj.tryGet(alias);
                    if (hit.isPresent()) return hit.get();
                }
                return JqNull.NULL;
            }
            return JqNull.NULL;
        }
        return program.apply(input);
    }

    /**
     * True when the input carries this field under its primary name or any
     * alias (explicit null counts as present — it still writes). Mirrors
     * {@link #extract}'s lookup exactly; only direct field lookups can
     * prove absence.
     */
    boolean isPresent(JqValue input) {
        if (!(input instanceof JqObject obj)) return false;
        if (directFieldName == null) return true; // programs: presence unprovable
        if (obj.tryGet(directFieldName).isPresent()) return true;
        if (aliases != null) {
            for (String alias : aliases) {
                if (obj.tryGet(alias).isPresent()) return true;
            }
        }
        return false;
    }

    /** Convert the extracted JqValue to the target Java type. */
    @SuppressWarnings("unchecked")
    Object convert(JqValue extracted, JqMapper mapper) {
        if (customConverter != null && customConverter.supportsDeserialization()) {
            return customConverter.fromJqValue(extracted, mapper);
        }
        if (formatter != null) {
            return TypeConverter.convertTemporal(extracted, type, formatter);
        }
        // Generic bean fields (issue #283): when the enclosing bean was bound
        // through a parameterized target (Page<Order> via TypeToken), the
        // declared variables resolve now — List<T> becomes List<Order>, T
        // becomes Order — and the kind/raw class re-derive from the resolved
        // type. Non-generic binds never take this path (zero overhead), and
        // raw-class bean binds resolve nothing (erasure leniency, Jackson
        // parity).
        if (generic) {
            Type resolved = TypeBindings.resolveActive(genericType);
            if (resolved != genericType) {
                Class<?> resolvedClass = TypeConverter.rawClass(resolved);
                return TypeConverter.convert(extracted,
                        TypeConverter.resolveKind(resolvedClass, resolved),
                        resolvedClass, resolved, mapper);
            }
        }
        return TypeConverter.convert(extracted, conversionKind, type, genericType, mapper);
    }

    /** Read the field value from a Java object instance (for serialization). */
    Object readValue(Object instance) {
        try {
            return getter.invoke(instance);
        } catch (Throwable e) {
            throw new JqMapperException("Failed to read field '" + name + "' from " + instance.getClass().getName(), e);
        }
    }

    /** Write a field value on a POJO instance (via setter or direct field access). */
    void writeValue(Object instance, Object value) {
        if (setter == null) throw new JqMapperException("No setter for field '" + name + "'");
        try {
            setter.invoke(instance, value);
        } catch (Throwable e) {
            throw DirectReader.writeFailed(name, instance.getClass(), e);
        }
    }

    /**
     * Check whether a serialized value should be included based on the inclusion strategy.
     * @param value the Java value read from the field (may be null)
     * @return true if the value should be included in the serialized output
     */
    private static boolean isAbsentOptional(Object value) {
        if (value instanceof java.util.Optional<?> opt) return opt.isEmpty();
        if (value instanceof java.util.OptionalInt opt) return opt.isEmpty();
        if (value instanceof java.util.OptionalLong opt) return opt.isEmpty();
        if (value instanceof java.util.OptionalDouble opt) return opt.isEmpty();
        return false;
    }

    private static boolean isAbsentValue(Object value) {
        if (isAbsentOptional(value)) return true;
        return value instanceof java.util.concurrent.atomic.AtomicReference<?> ref && ref.get() == null;
    }

    boolean shouldInclude(Object value) {
        return switch (inclusion) {
            case ALWAYS -> true;
            case NON_NULL -> value != null && (!mayBeOptional || !isAbsentOptional(value));
            case NON_ABSENT -> value != null && !isAbsentValue(value);
            case NON_EMPTY -> {
                if (value == null) yield false;
                if (isAbsentValue(value)) yield false;
                if (value instanceof String s && s.isEmpty()) yield false;
                if (value instanceof java.util.Collection<?> c && c.isEmpty()) yield false;
                if (value instanceof java.util.Map<?, ?> m && m.isEmpty()) yield false;
                yield true;
            }
            case NON_DEFAULT -> {
                if (value == null) yield false;
                if (value instanceof Number n && n.doubleValue() == 0.0) yield false;
                if (value instanceof Boolean b && !b) yield false;
                if (value instanceof Character c && c == '\0') yield false;
                if (value instanceof String s && s.isEmpty()) yield false;
                yield true;
            }
        };
    }

    /** Convert a Java value to JqValue for serialization, using custom converter if present. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    JqValue toJqValue(Object value, JqMapper mapper) {
        if (rawValue && value instanceof CharSequence raw) {
            // Tree conversion parses the fragment (the tree cannot hold raw
            // text); the JSON writers emit the original text verbatim.
            return JqValues.parse(raw.toString());
        }
        if (customConverter != null && customConverter.supportsSerialization()) {
            return ((ValueConverter) customConverter).toJqValue(value, mapper);
        }
        if (formatter != null && value != null) {
            return JqString.of(formatter.format((java.time.temporal.TemporalAccessor) value));
        }
        if (stringShaped && value != null) {
            return TypeConverter.toQuotedString(value, mapper);
        }
        return TypeConverter.toJqValue(value, mapper);
    }

    boolean hasCustomConverter() { return customConverter != null; }
    boolean hasSerializingCustomConverter() {
        return customConverter != null && customConverter.supportsSerialization();
    }
    boolean hasSetter() { return setter != null; }
    /** True when CharSequence content serializes verbatim as raw JSON. */
    boolean isRawValue() { return rawValue; }
    /** Flattening configuration ({@code @JqUnwrapped}), or null. */
    io.hyperfoil.tools.jjq.mapper.spi.UnwrappedSpec unwrapped() { return unwrapped; }

    /** Declared view classes, or null when unannotated (defensive copy). */
    Class<?>[] views() {
        return views != null ? views.clone() : null;
    }

    /** Copy carrying the given inheritance depth for bridge ordering. */
    FieldMapping withHierarchyDepth(int depth) {
        if (depth == hierarchyDepth) return this;
        return new FieldMapping(name, jsonName, directFieldName, program, type, genericType,
                getter, setter, constructorIndex, ignored, inclusion, customConverter,
                skipSerialize, skipDeserialize, aliases, formatter, stringShaped, rawValue,
                unwrapped, views, secureRoles, depth);
    }

    int hierarchyDepth() { return hierarchyDepth; }

    /** Copy carrying the given view markers (creator metadata merge). */
    FieldMapping withViews(Class<?>[] newViews) {
        return new FieldMapping(name, jsonName, directFieldName, program, type, genericType,
                getter, setter, constructorIndex, ignored, inclusion, customConverter,
                skipSerialize, skipDeserialize, aliases, formatter, stringShaped, rawValue,
                unwrapped, newViews, secureRoles);
    }

    /**
     * Whether this property is bound under the given view.
     *
     * @param activeView the active view class, or null for no view filtering
     * @param defaultViewInclusion whether properties without {@code @JqView}
     *                             are included when a view is active
     * @return true when the property participates
     */
    boolean visibleFor(Class<?> activeView, boolean defaultViewInclusion) {
        if (activeView == null) return true;
        if (views == null) return defaultViewInclusion;
        for (Class<?> view : views) {
            if (view.isAssignableFrom(activeView)) return true;
        }
        return false;
    }

    /**
     * Whether this property participates under the mapper's active view and
     * secure-field filter (issue #296). Deserialization keeps using
     * {@link #visibleFor(Class, boolean)} — role filtering only applies when
     * serializing a response.
     *
     * @param mapper the active mapper
     * @return true when the property is visible
     */
    boolean visibleFor(JqMapper mapper) {
        if (!visibleFor(mapper.activeView(), mapper.isDefaultViewInclusion())) {
            return false;
        }
        // Null means unguarded; an explicit empty roles array must fail
        // closed and consult the filter (which denies everyone).
        if (secureRoles == null) {
            return true;
        }
        var filter = mapper.secureFieldFilter();
        return filter == null || filter.include(secureRoles);
    }

    /** Copy carrying the given flattening configuration (creator metadata merge). */
    FieldMapping withUnwrapped(io.hyperfoil.tools.jjq.mapper.spi.UnwrappedSpec spec) {
        return new FieldMapping(name, jsonName, directFieldName, program, type, genericType,
                getter, setter, constructorIndex, ignored, inclusion, customConverter,
                skipSerialize, skipDeserialize, aliases, formatter, stringShaped, rawValue,
                spec, views, secureRoles);
    }
    boolean skipSerialize() { return skipSerialize; }
    boolean skipDeserialize() { return skipDeserialize; }
    /** Alternative accepted keys on deserialization (null when none). */
    String[] aliases() { return aliases; }
    JqInclude.Include inclusion() { return inclusion; }
    String name() { return name; }
    /** The JSON key name for serialization (may differ from name() due to @JqNaming). */
    String jsonName() { return jsonName; }
    Class<?> type() { return type; }
    Type genericType() { return genericType; }
    int constructorIndex() { return constructorIndex; }
    boolean isIgnored() { return ignored; }
    /** True if this field uses a JqProgram (from @JqField), false if direct field name. */
    boolean usesProgram() { return program != null; }
    /** Pre-resolved conversion strategy for this field's target type. */
    TypeConverter.Kind conversionKind() { return conversionKind; }
    /** True when a {@code @JqFormat} formatter handles this field. */
    boolean hasFormatter() { return formatter != null; }
    /** True when numbers/booleans serialize quoted (from {@code @JqFormat} shape). */
    boolean isStringShaped() { return stringShaped; }

    /**
     * Whether the declared type carries a type variable (issue #283): the
     * field's binding depends on the enclosing bean's parameterized target,
     * so direct-read paths (ReflectionDirectRead, BindingSchema readers)
     * must decline it — only ClassMapping with the TypeBindings context
     * resolves it.
     */
    boolean isGeneric() { return generic; }
}
