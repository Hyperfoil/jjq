package io.hyperfoil.tools.jjq.mapper;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Immutable build-time description of how one Java type binds JSON.
 *
 * <p>A binding schema is compiled once per resolved Java type plus mapper
 * configuration and drives generated typed readers (issue #170) with their
 * binding checks. It is not a JSON Schema document and must not become a
 * separate per-request validation pass: the generated reader fuses parsing
 * with these checks instead of interpreting a schema tree per request.</p>
 *
 * <p>Metadata mapping (no new binding rules are introduced here):</p>
 * <ul>
 *   <li>Wire names, aliases and required presence come from {@code FieldMapping}
 *       and {@code TypeConverter.checkRequired} ({@code @JqName},
 *       {@code @JqNaming}, {@code @JqAlias}, {@code @JqRequired} plus bridges).</li>
 *   <li>Conversion kinds come from {@code TypeConverter.resolveKind}; the
 *       schema records the kind but never narrows accepted input. A
 *       {@code String} field still accepts numbers and booleans through the
 *       existing lenient coercions; a fast path that cannot represent a
 *       coercion must fall back to the tree-based binding.</li>
 *   <li>Missing-value behavior mirrors {@code TypeConverter.convert}:
 *       required fields fail, primitives bind their JVM default, references
 *       bind null ({@code Optional} binds empty).</li>
 *   <li>Explicit JSON null counts as present for {@code @JqRequired}, matching
 *       {@code JqObject.has} (which reports present keys regardless of value).</li>
 *   <li>Alias precedence is input-order independent: the primary wire name
 *       wins, then aliases in declaration order, mirroring
 *       {@code FieldMapping.extract}.</li>
 *   <li>Unknown-key handling mirrors the mapper: any-setter types forward,
 *       otherwise the mapper-wide {@code failOnUnknownProperties} flag decides.</li>
 * </ul>
 *
 * <p>Invalid mapping configuration (conflicting annotations, unbound
 * required markers, missing constructors) throws {@link JqMapperException}
 * during compilation, exactly as building the mapper would. Unsupported but
 * valid mappings instead compile to a non-eligible schema with explicit
 * fallback reasons.</p>
 *
 * <p>Instances carry no request state and are safe to share across threads and
 * endpoints. Raw {@code Class} identity alone is insufficient for resolved
 * generics or differing bridge policies, so the schema also records the
 * generic type and the bridge class names it was compiled against.</p>
 */
public final class BindingSchema {

    /** How the bound type is constructed. */
    public enum Construction {
        /** Record canonical constructor. */
        RECORD,
        /** POJO no-arg constructor plus setters or field access. */
        POJO,
        /** Property creator binding object documents by parameter name. */
        PROPERTY_CREATOR,
        /** Delegating creator binding whole scalar documents. */
        DELEGATING_CREATOR,
        /** Builder taking over construction. */
        BUILDER,
        /** Polymorphic families, arrays, enums and other non-object bindings. */
        UNSUPPORTED
    }

    /** What happens to unrecognized input keys. */
    public enum UnknownPolicy {
        /** Unknown keys are ignored (default mapper configuration). */
        IGNORE_UNKNOWN,
        /** Unknown keys fail when the mapper enables strict checking. */
        FAIL_ON_UNKNOWN,
        /** Unknown keys are forwarded to the any-setter. */
        FORWARD_TO_ANY_SETTER
    }

    /** What binds when a non-required field is absent from the input. */
    public enum MissingPolicy {
        /** Absence fails binding (required fields). */
        FAIL,
        /** Absence binds null ({@code Optional} binds empty). */
        BIND_NULL,
        /** Absence binds the JVM default (primitive fields). */
        BIND_PRIMITIVE_DEFAULT
    }

    /**
     * Binding descriptor for a single field.
     *
     * @param javaName        the Java component or property name
     * @param wireName        the primary JSON key
     * @param aliases         alternative accepted JSON keys, in priority order
     * @param javaType        the raw Java type
     * @param genericType     the generic type (carries element arguments)
     * @param kind            the pre-resolved conversion kind
     * @param primitive       true for JVM primitive targets (null cannot bind)
     * @param required        true when the key must be present
     * @param missingPolicy   what binds when a non-required field is absent
     * @param usesProgram     true for {@code @JqField} expression extraction
     * @param hasConverter    true for a custom {@code @JqConverter}/{@code @JqAdapter}
     * @param hasFormatter    true for a {@code @JqFormat} temporal formatter
     * @param stringShaped    true when numbers/booleans serialize quoted
     * @param ignored         true when excluded from binding entirely
     * @param skipDeserialize true when excluded from deserialization
     * @param constructorIndex canonical constructor position (-1 for POJOs)
     */
    public record Field(String javaName, String wireName, List<String> aliases,
                        Class<?> javaType, Type genericType, TypeConverter.Kind kind,
                        boolean primitive, boolean required, MissingPolicy missingPolicy,
                        boolean usesProgram, boolean hasConverter, boolean hasFormatter,
                        boolean stringShaped, boolean ignored, boolean skipDeserialize,
                        int constructorIndex) {
        /** Compact constructor defensively copies the alias list. */
        public Field {
            aliases = List.copyOf(aliases);
        }
    }

    private final Class<?> targetType;
    private final Type genericType;
    private final List<String> bridgeClassNames;
    private final List<Field> fields;
    private final Set<String> required;
    private final Set<String> knownKeys;
    private final Construction construction;
    private final UnknownPolicy unknownPolicy;
    private final boolean eligibleForDirectReader;
    private final List<String> ineligibilityReasons;
    /**
     * Wire names of every handled enum type this schema's reader decodes
     * (fields, collection elements and Optional inners), mapped constant
     * name to wire name in declaration order. Empty when no eligible field
     * references a wire-named enum; enums carrying leniency or creators
     * stay ineligible and never appear here.
     */
    private final java.util.Map<Class<?>, java.util.Map<String, String>> enumWireNames;
    private final boolean bindDocumentOrder;

    private BindingSchema(Class<?> targetType, Type genericType, List<String> bridgeClassNames,
                          List<Field> fields, Set<String> required, Set<String> knownKeys,
                          Construction construction, UnknownPolicy unknownPolicy,
                          List<String> ineligibilityReasons,
                          java.util.Map<Class<?>, java.util.Map<String, String>> enumWireNames,
                          boolean bindDocumentOrder) {
        this.targetType = targetType;
        this.genericType = genericType;
        this.bridgeClassNames = List.copyOf(bridgeClassNames);
        this.fields = List.copyOf(fields);
        // Declaration order is load-bearing: the generated reader reports
        // the first missing required field, exactly like checkRequired.
        this.required = java.util.Collections.unmodifiableSet(new LinkedHashSet<>(required));
        this.knownKeys = Set.copyOf(knownKeys);
        this.construction = construction;
        this.unknownPolicy = unknownPolicy;
        this.eligibleForDirectReader = ineligibilityReasons.isEmpty();
        this.ineligibilityReasons = List.copyOf(ineligibilityReasons);
        this.enumWireNames = java.util.Collections.unmodifiableMap(
                new java.util.LinkedHashMap<>(enumWireNames));
        this.bindDocumentOrder = bindDocumentOrder;
    }

    /**
     * Compile the binding schema for a concrete type.
     *
     * @param type   the bound type
     * @param mapper the mapper supplying bridges and the unknown-key policy
     * @return the immutable schema
     * @throws JqMapperException for invalid mapping configuration
     */
    public static BindingSchema forType(Class<?> type, JqMapper mapper) {
        return forType((Type) type, mapper);
    }

    /**
     * Compile the binding schema for a possibly generic type.
     *
     * @param type   the bound type (a {@code Class} or parameterized type)
     * @param mapper the mapper supplying bridges and the unknown-key policy
     * @return the immutable schema
     * @throws JqMapperException for invalid mapping configuration
     */
    public static BindingSchema forType(Type type, JqMapper mapper) {
        return compile(type, mapper);
    }

    /** The bound Java type. */
    public Class<?> targetType() { return targetType; }

    /** The generic type (equal to the target when non-generic). */
    public Type genericType() { return genericType; }

    /** Bridge implementation class names this schema was compiled against. */
    public List<String> bridgeClassNames() { return bridgeClassNames; }

    /** Bound fields in binding order. */
    public List<Field> fields() { return fields; }

    /** Required wire names in declaration order. */
    public Set<String> required() { return required; }

    /** Every non-program lookup key (primary names plus aliases). */
    public Set<String> knownKeys() { return knownKeys; }

    /** How the bound type is constructed. */
    public Construction construction() { return construction; }

    /** What happens to unrecognized input keys. */
    public UnknownPolicy unknownPolicy() { return unknownPolicy; }

    /**
     * How a generated reader writes one flat-POJO field: exactly one of
     * the setter method or the reflect field is non-null. Resolution
     * mirrors the tree path's write mechanism exactly — a public
     * non-final field is written as a raw field store even when a
     * public setter exists, and a public setter is used only when the
     * field is non-public or final — so the direct route and the
     * fallback can never disagree. Members a colocated generated class
     * cannot invoke without accessibility workarounds (private
     * anything, final fields without setters) stay on the reflective
     * path.
     *
     * @param raw       the POJO class
     * @param javaName  the field's Java name
     * @param fieldType the field's erased type
     * @return the write, or null when no accessible setter or field exists
     */
    public static PojoWrite resolvePojoWrite(Class<?> raw, String javaName, Class<?> fieldType) {
        return resolvePojoWrite(raw, javaName, fieldType, false);
    }

    /**
     * Resolve the direct POJO field write with optional setter preference
     * (JSON-B §3.7.1 prefers a public setter over a public field when both
     * exist). Walks superclasses for inherited backing fields and verifies
     * direct package/public accessibility from a colocated generated reader.
     *
     * @param raw          the POJO class
     * @param javaName     the field's Java name
     * @param fieldType    the field's erased type
     * @param preferSetter true to prefer a public setter over a public field
     * @return the write, or null when no accessible setter or field exists
     */
    public static PojoWrite resolvePojoWrite(Class<?> raw, String javaName, Class<?> fieldType,
            boolean preferSetter) {
        java.lang.reflect.Field f = null;
        for (Class<?> c = raw; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                java.lang.reflect.Field declared = c.getDeclaredField(javaName);
                if (declared.getType() == fieldType && !Modifier.isStatic(declared.getModifiers())) {
                    f = declared;
                    break;
                }
            } catch (NoSuchFieldException ignored) {
                // check superclass or setter-only property
            }
        }
        boolean publicField = f != null && Modifier.isPublic(f.getModifiers())
                && (Modifier.isPublic(f.getDeclaringClass().getModifiers())
                        || f.getDeclaringClass().getPackageName().equals(raw.getPackageName()));
        boolean samePkgField = f != null && !Modifier.isPrivate(f.getModifiers())
                && f.getDeclaringClass().getPackageName().equals(raw.getPackageName());
        boolean finalField = f != null && Modifier.isFinal(f.getModifiers());
        if (preferSetter || finalField || !publicField) {
            // The tree path binds through the public setter here (its
            // findSetter is public-only), so the reader must too.
            String setterName = "set" + Character.toUpperCase(javaName.charAt(0))
                    + javaName.substring(1);
            for (Method m : raw.getMethods()) {
                if (m.getName().equals(setterName) && m.getParameterCount() == 1
                        && m.getParameterTypes()[0] == fieldType
                        && !Modifier.isStatic(m.getModifiers()) && !m.isBridge()) {
                    return new PojoWrite(m, null);
                }
            }
        }
        if (f != null && !finalField && (publicField || samePkgField)) {
            // Raw field store: same field the tree path's handle writes.
            return new PojoWrite(null, f);
        }
        return null;
    }

    /** One flat-POJO field write: a setter invoke or a direct field store. */
    public record PojoWrite(Method setter, java.lang.reflect.Field field) {

        /** Sole non-null member check, asserted at generation time. */
        public PojoWrite {
            assert (setter == null) != (field == null) : "exactly one of setter or field";
        }
    }

    /**
     * Why a flat POJO cannot take a direct reader, or null when it can:
     * the class and its no-arg constructor must be invocable from the
     * colocated generated reader (public or package-visible, never
     * private), and every deserialization field must resolve to an
     * accessible {@link PojoWrite}.
     */
    private static String pojoDirectReaderBlocker(Class<?> raw, ClassMapping<?> mapping) {
        if (Modifier.isPrivate(raw.getModifiers())) {
            return "private class uses the reflective path";
        }
        Constructor<?> noArg;
        try {
            noArg = raw.getDeclaredConstructor();
        } catch (NoSuchMethodException e) {
            return "no no-arg constructor";
        }
        if (Modifier.isPrivate(noArg.getModifiers())) {
            return "private no-arg constructor";
        }
        for (FieldMapping field : mapping.deserFields()) {
            if (field.isIgnored() || field.skipDeserialize()) continue;
            if (resolvePojoWrite(raw, field.name(), field.type(), mapping.bindDocumentOrder()) == null) {
                return "field '" + field.name() + "' has no package-visible setter or field";
            }
        }
        return null;
    }

    /** Whether the MVP direct byte-to-record reader may serve this type. */
    public boolean eligibleForDirectReader() { return eligibleForDirectReader; }

    /** Whether POJO setters must run in JSON document key order (JSON-B parity). */
    public boolean bindDocumentOrder() { return bindDocumentOrder; }

    /** Why the direct reader must fall back (empty when eligible). */
    public List<String> ineligibilityReasons() { return ineligibilityReasons; }

    /**
     * Wire names of handled enum types this schema's reader decodes, keyed
     * by enum type (constant name to wire name, declaration order). The
     * reader bakes a wire-name-first, constant-name-second lookup from
     * this table — exactly the tree path's handler order.
     *
     * @return the wire tables (empty when no eligible field uses one)
     */
    public java.util.Map<Class<?>, java.util.Map<String, String>> enumWireNames() {
        return enumWireNames;
    }

    /**
     * Look up a field by primary wire name, Java name, then alias.
     *
     * @param wireName the name to look up
     * @return the field, or null when no field accepts that name
     */
    public Field field(String wireName) {
        for (Field field : fields) {
            if (field.wireName().equals(wireName) || field.javaName().equals(wireName)) return field;
        }
        for (Field field : fields) {
            if (field.aliases().contains(wireName)) return field;
        }
        return null;
    }

    /** Conversion kinds the direct reader decodes inline. */
    public static boolean isDirectScalar(TypeConverter.Kind kind) {
        return switch (kind) {
            case STRING, INT, LONG, BOOLEAN, DOUBLE, FLOAT,
                 SHORT, BYTE, CHAR,
                 BIG_DECIMAL, BIG_INTEGER, UUID,
                 INSTANT, LOCAL_DATE, LOCAL_TIME, LOCAL_DATE_TIME,
                 OFFSET_DATE_TIME, ZONED_DATE_TIME, DURATION,
                 BYTE_ARRAY, BYTE_BUFFER -> true;
            default -> false;
        };
    }

    /** True when the declaration is a single-dimensional primitive array ({@code int[]}, etc.). */
    public static boolean isPrimitiveArray(TypeConverter.Kind kind, Class<?> javaType) {
        if (kind != TypeConverter.Kind.ARRAY) return false;
        Class<?> component = javaType.getComponentType();
        return component != null && component.isPrimitive();
    }

    /**
     * Value class of a direct-reader-supported {@code Map<String, V>} field, or null
     * when unsupported. Supports {@code Map}, {@code LinkedHashMap}, and {@code HashMap}
     * with {@code String} keys and a single raw value class.
     */
    public static Class<?> mapValueClass(Field field) {
        return mapValueClass(field.kind(), field.javaType(), field.genericType());
    }

    /** Lower-level form shared by {@code Map} fields and {@code Optional<Map<String, V>>} inners. */
    public static Class<?> mapValueClass(TypeConverter.Kind kind, Class<?> javaType, Type genericType) {
        if (kind != TypeConverter.Kind.MAP) return null;
        boolean supported = javaType == java.util.Map.class
                || javaType == java.util.LinkedHashMap.class
                || javaType == java.util.HashMap.class;
        if (!supported) return null;
        if (!(genericType instanceof java.lang.reflect.ParameterizedType parameterized)
                || parameterized.getActualTypeArguments().length != 2
                || parameterized.getActualTypeArguments()[0] != String.class
                || !(parameterized.getActualTypeArguments()[1] instanceof Class<?> valueClass)) {
            return null;
        }
        return valueClass;
    }

    /**
     * Element class of a direct-reader-supported collection field, or null
     * when the field is not a supported collection. Shared by schema
     * eligibility and reader emission so the two can never disagree about
     * which fields decode element-wise.
     *
     * <p>Supported declarations are exactly those whose tree-path
     * construction a colocated reader can express with one constructor:
     * {@code List}/{@code ArrayList}/{@code Collection}/{@code Iterable}
     * (all bind to {@code ArrayList}), {@code Set}/{@code LinkedHashSet}/
     * {@code HashSet}, and reference-component arrays ({@code T[]}, via a
     * typed toArray on a cached template — primitive components cannot
     * cross an {@code Object[]} boundary and stay on the tree path).
     * Queue/Deque/LinkedList/ArrayDeque, sorted and enum sets, custom
     * implementations, maps and wildcards keep the tree path.</p>
     *
     * @param field the bound field
     * @return the single element (or array component) class, or null when
     *         the declaration is unsupported, generic-free, wildcarded,
     *         multi-parameter or nested-collection-typed
     */
    public static Class<?> collectionElementClass(Field field) {
        return collectionElementClass(field.kind(), field.javaType(), field.genericType());
    }

    /**
     * Element class of a direct-reader-supported collection type, or null
     * when unsupported — the lower-level form shared by collection fields
     * and {@code Optional<X>} inners.
     *
     * @param kind        the collection kind (LIST, SET or ARRAY)
     * @param javaType    the declared raw type
     * @param genericType the declared generic type (carries the element)
     * @return the element (or array component) class, or null
     */
    public static Class<?> collectionElementClass(TypeConverter.Kind kind, Class<?> javaType,
            Type genericType) {
        if (kind == TypeConverter.Kind.ARRAY) {
            Class<?> component = javaType.getComponentType();
            if (component == null || component.isPrimitive() || component.isArray()) return null;
            return component;
        }
        if (kind != TypeConverter.Kind.LIST && kind != TypeConverter.Kind.SET) return null;
        boolean supported = kind == TypeConverter.Kind.LIST
                ? javaType == java.util.List.class || javaType == java.util.ArrayList.class
                        || javaType == java.util.Collection.class || javaType == Iterable.class
                : javaType == java.util.Set.class || javaType == java.util.LinkedHashSet.class
                        || javaType == java.util.HashSet.class;
        if (!supported) return null;
        if (!(genericType instanceof java.lang.reflect.ParameterizedType parameterized)
                || parameterized.getActualTypeArguments().length != 1
                || !(parameterized.getActualTypeArguments()[0] instanceof Class<?> element)) {
            return null;
        }
        return element;
    }

    /**
     * The single type argument of an {@code Optional} field, or null when
     * the field is not Optional or carries no single type argument (raw
     * {@code Optional}, wildcards). Array arguments return the array
     * class; parameterized collection arguments return the parameterized
     * type for further element resolution.
     *
     * @param field the bound field
     * @return the inner type, or null
     */
    public static Type optionalInnerType(Field field) {
        if (field.kind() != TypeConverter.Kind.OPTIONAL) return null;
        if (!(field.genericType() instanceof java.lang.reflect.ParameterizedType parameterized)
                || parameterized.getActualTypeArguments().length != 1) {
            return null;
        }
        return parameterized.getActualTypeArguments()[0];
    }

    private static BindingSchema compile(Type type, JqMapper mapper) {
        return compile(type, mapper, new LinkedHashSet<>());
    }

    /**
     * Recursive core. {@code inProgress} carries the ancestor types whose
     * compile is still on the stack, so a RECORD field that recurses —
     * directly or transitively — disqualifies that field instead of
     * recursing forever: a direct reader for a cyclic type could not be
     * constructed (its nested reader fields would instantiate each other
     * without end). Nested eligibility is otherwise transitive: a field
     * counts as direct-readable only when the nested type's own schema is
     * fully eligible.
     */
    private static BindingSchema compile(Type type, JqMapper mapper, Set<Class<?>> inProgress) {
        Class<?> raw = TypeConverter.rawClass(type);
        List<String> bridges = mapper.bridges().stream()
                .map(bridge -> bridge.getClass().getName()).toList();

        if (raw.isArray()) {
            return unsupported(raw, type, bridges, mapper,
                    "Java array '" + raw.getSimpleName() + "' has no object binding");
        }
        if (mapper.registeredConverter(raw) != null) {
            return unsupported(raw, type, bridges, mapper,
                    "'" + raw.getSimpleName() + "' uses a registered converter");
        }
        if (mapper.hasBridgeTypeConverters() && mapper.bridgeTypeConverterFor(raw) != null) {
            return unsupported(raw, type, bridges, mapper,
                    "'" + raw.getSimpleName() + "' uses a bridge type converter");
        }
        if (raw.isEnum()) {
            return unsupported(raw, type, bridges, mapper,
                    "enum '" + raw.getSimpleName() + "' binds as a scalar, not an object");
        }
        if (io.hyperfoil.tools.jjq.value.JqValue.class.isAssignableFrom(raw)) {
            return unsupported(raw, type, bridges, mapper,
                    "'" + raw.getSimpleName() + "' is a JqValue scalar passthrough");
        }
        if (KeyPolyMapping.resolveKeyConfig(raw) != null
                || PolyMapping.resolvePolyConfig(raw, mapper.bridges()) != null) {
            return unsupported(raw, type, bridges, mapper,
                    "'" + raw.getSimpleName() + "' is a polymorphic family base");
        }

        // Reflective introspection is the semantic source of truth: it runs
        // the same FieldMapping/TypeConverter/creator/builder/id resolution
        // the tree-based binding uses, so generated readers compiled from
        // this schema cannot drift from runtime behavior. Invalid mapping
        // configuration throws here, preserving existing failure behavior.
        PolySerInfo member = PolyMapping.resolvePolyMember(raw, mapper.bridges());
        ClassMapping<?> mapping = raw.isRecord()
                ? ClassMapping.forRecord(raw, mapper.mixInFor(raw), mapper.bridges(), member,
                        mapper.mappingDefaults())
                : ClassMapping.forClass(raw, mapper.mixInFor(raw), mapper.bridges(), member,
                        mapper.mappingDefaults());

        List<String> reasons = new ArrayList<>();
        if (member != null) {
            reasons.add("polymorphic member of family (discriminator '"
                    + member.discriminator() + "')");
        }
        if (mapping.idInfo() != null) {
            reasons.add("identity binding on property '" + mapping.idInfo().property() + "'");
        }
        if (mapping.hasAnySetter()) {
            reasons.add("any-setter forwards unknown keys");
        }
        if (mapping.hasUnwrappedFields()) {
            // Generated direct readers cannot gather affixed keys into the
            // nested object (issue #291).
            reasons.add("unwrapped property flattens into the enclosing object");
        }
        if (mapping.hasReferenceLinks()) {
            // Generated direct readers bypass BackReferenceContext, so
            // back-pointers would stay null (issue #291 review).
            reasons.add("reference-linked property graph "
                    + "(@JsonManagedReference/@JsonBackReference)");
        }
        if (mapping.hasBridgeVisibility()) {
            reasons.add("bridge visibility strategy controls property access");
        }

        Construction construction;
        if (mapping.builder() != null) {
            construction = Construction.BUILDER;
            reasons.add("builder '" + mapping.builder().label() + "' takes over construction");
        } else if (mapping.creator() != null && mapping.creator().delegating()) {
            construction = Construction.DELEGATING_CREATOR;
            reasons.add("delegating creator '" + mapping.creator().label()
                    + "' binds whole scalars");
        } else if (mapping.creator() != null) {
            construction = Construction.PROPERTY_CREATOR;
            reasons.add("property creator '" + mapping.creator().label()
                    + "' binds by parameter name");
        } else {
            construction = raw.isRecord() ? Construction.RECORD : Construction.POJO;
            if (!raw.isRecord()) {
                // Flat POJOs (#4): a colocated reader constructs after
                // full validation via the no-arg constructor and
                // per-field writes; anything not cleanly writable keeps
                // the reflective path.
                String blocker = pojoDirectReaderBlocker(raw, mapping);
                if (blocker != null) {
                    reasons.add("POJO construction not direct-reader eligible: " + blocker);
                }
            }
        }

        List<Field> fields = new ArrayList<>();
        Set<String> required = new LinkedHashSet<>();
        Set<String> known = new LinkedHashSet<>();
        // Wire tables for handled enums referenced by eligible fields,
        // elements or Optional inners (recorded by enumDirectReadable).
        java.util.Map<Class<?>, java.util.Map<String, String>> enumWires = new java.util.LinkedHashMap<>();
        for (FieldMapping field : mapping.deserFields()) {
            if (field.isIgnored() || field.skipDeserialize()) continue;
            if (field.isGeneric()) {
                // Type-variable declarations bind through the TypeBindings
                // context (issue #283 review): a bounded T (T extends Item)
                // erases to a concrete raw class that direct-read paths
                // would happily bind — wrongly, dropping the argument.
                reasons.add("field '" + field.name()
                        + "' has a type-variable declaration (generic bean)");
                continue;
            }
            boolean isRequired = mapping.required().contains(field.jsonName());
            MissingPolicy missing = isRequired ? MissingPolicy.FAIL
                    : field.type().isPrimitive() ? MissingPolicy.BIND_PRIMITIVE_DEFAULT
                    : MissingPolicy.BIND_NULL;
            List<String> aliases = field.aliases() == null ? List.of() : List.of(field.aliases());
            Field schemaField = new Field(field.name(), field.jsonName(), aliases, field.type(),
                    field.genericType(), field.conversionKind(), field.type().isPrimitive(),
                    isRequired, missing, field.usesProgram(), field.hasCustomConverter(),
                    field.hasFormatter(), field.isStringShaped(), field.isIgnored(),
                    field.skipDeserialize(), field.constructorIndex());
            fields.add(schemaField);
            if (!field.usesProgram()) {
                known.add(field.jsonName());
                known.addAll(aliases);
                if (io.hyperfoil.tools.jjq.value.JqValues.cleanUtf8Key(field.jsonName()) == null) {
                    reasons.add("field '" + field.name()
                            + "' has wire name that cannot match raw UTF-8 bytes");
                }
                for (String alias : aliases) {
                    if (io.hyperfoil.tools.jjq.value.JqValues.cleanUtf8Key(alias) == null) {
                        reasons.add("field '" + field.name()
                                + "' has alias that cannot match raw UTF-8 bytes");
                    }
                }
            }
            if (isRequired) required.add(field.jsonName());
            if (!field.usesProgram() && !field.hasCustomConverter() && !field.hasFormatter()
                    && !field.isStringShaped() && !isDirectScalar(field.conversionKind())) {
                TypeConverter.Kind kind = field.conversionKind();
                if (kind == TypeConverter.Kind.ENUM && field.type().isEnum()
                        && enumDirectReadable(field.type(), mapper, enumWires)) {
                    // Plain or wire-named enum: the tree path's no-creator
                    // branch is wire-name-first then Enum.valueOf on the
                    // constant name, which the reader's cursor decode
                    // reproduces (wire tables recorded in enumWireNames).
                    // Enums carrying leniency (@JqEnum) or creators keep
                    // the nested-kind reason below.
                } else if (kind == TypeConverter.Kind.RECORD) {
                    Class<?> nestedRaw = field.type();
                    if (nestedRaw == raw || inProgress.contains(nestedRaw)) {
                        reasons.add("field '" + field.jsonName() + "' recurses into "
                                + nestedRaw.getSimpleName() + " (nested cycle)");
                    } else {
                        Set<Class<?>> deeper = new LinkedHashSet<>(inProgress);
                        deeper.add(raw);
                        try {
                            BindingSchema nested = compile(nestedRaw, mapper, deeper);
                            if (!nested.eligibleForDirectReader()) {
                                reasons.add("field '" + field.jsonName() + "' has nested kind "
                                        + "RECORD (" + nestedRaw.getSimpleName()
                                        + " is not direct-reader eligible)");
                            }
                        } catch (JqMapperException e) {
                            // Invalid nested mapping configuration: keep
                            // this schema compilable and the type on the
                            // tree path (the nested type's own first-use
                            // failure stands).
                            reasons.add("field '" + field.jsonName() + "' has nested kind RECORD ("
                                    + nestedRaw.getSimpleName() + " cannot compile: "
                                    + e.getMessage() + ")");
                        }
                    }
                } else if (kind == TypeConverter.Kind.LIST || kind == TypeConverter.Kind.SET
                        || kind == TypeConverter.Kind.ARRAY) {
                    if (isPrimitiveArray(kind, field.type())) {
                        // Single-dimensional primitive arrays decode via DirectReader.read*Array.
                    } else {
                        Class<?> element = collectionElementClass(schemaField);
                        if (element == null) {
                            reasons.add("field '" + field.jsonName() + "' has nested kind "
                                    + kind + " (unsupported collection declaration)");
                        } else {
                            checkElementDirectReadable(element, raw, field.jsonName(),
                                    "nested kind " + kind, mapper, inProgress, enumWires, reasons);
                        }
                    }
                } else if (kind == TypeConverter.Kind.MAP) {
                    Class<?> valueClass = mapValueClass(schemaField);
                    if (valueClass == null) {
                        reasons.add("field '" + field.jsonName() + "' has nested kind MAP"
                                + " (unsupported map declaration)");
                    } else {
                        checkElementDirectReadable(valueClass, raw, field.jsonName(),
                                "nested kind MAP", mapper, inProgress, enumWires, reasons);
                    }
                } else if (kind == TypeConverter.Kind.OPTIONAL) {
                    Type innerType = optionalInnerType(schemaField);
                    if (innerType == null) {
                        reasons.add("field '" + field.jsonName() + "' has kind OPTIONAL"
                                + " (no single class type argument)");
                    } else {
                        Class<?> innerClass = TypeConverter.rawClass(innerType);
                        TypeConverter.Kind innerKind =
                                TypeConverter.resolveKind(innerClass, innerType);
                        if (isDirectScalar(innerKind)) {
                            // Scalar inner: same decode as scalar fields.
                        } else if (innerKind == TypeConverter.Kind.ENUM && innerClass.isEnum()
                                && enumDirectReadable(innerClass, mapper, enumWires)) {
                            // Plain or wire-named enum inner.
                        } else if (innerKind == TypeConverter.Kind.RECORD) {
                            checkNestedRecordDirectReadable(innerClass, raw, field.jsonName(),
                                    "kind OPTIONAL", mapper, inProgress, reasons);
                        } else if (innerKind == TypeConverter.Kind.LIST
                                || innerKind == TypeConverter.Kind.SET
                                || innerKind == TypeConverter.Kind.ARRAY) {
                            if (isPrimitiveArray(innerKind, innerClass)) {
                                // Primitive array inside Optional.
                            } else {
                                Class<?> element = collectionElementClass(
                                        innerKind, innerClass, innerType);
                                if (element == null) {
                                    reasons.add("field '" + field.jsonName() + "' has kind OPTIONAL"
                                            + " (unsupported collection declaration)");
                                } else {
                                    checkElementDirectReadable(element, raw, field.jsonName(),
                                            "kind OPTIONAL", mapper, inProgress, enumWires, reasons);
                                }
                            }
                        } else if (innerKind == TypeConverter.Kind.MAP) {
                            Class<?> valueClass = mapValueClass(innerKind, innerClass, innerType);
                            if (valueClass == null) {
                                reasons.add("field '" + field.jsonName() + "' has kind OPTIONAL"
                                        + " (unsupported map declaration)");
                            } else {
                                checkElementDirectReadable(valueClass, raw, field.jsonName(),
                                        "kind OPTIONAL", mapper, inProgress, enumWires, reasons);
                            }
                        } else {
                            reasons.add("field '" + field.jsonName() + "' has kind OPTIONAL ("
                                    + innerClass.getSimpleName() + " is not direct-readable)");
                        }
                    }
                } else {
                    reasons.add("field '" + field.jsonName() + "' has nested kind "
                            + kind + " (not a direct-reader scalar)");
                }
            }
            if (field.usesProgram()) {
                reasons.add("field '" + field.name()
                        + "' uses @JqField program extraction");
            }
            if (field.hasCustomConverter()) {
                reasons.add("field '" + field.jsonName() + "' uses a custom converter");
            }
            if (field.hasFormatter() || field.isStringShaped()) {
                reasons.add("field '" + field.jsonName() + "' uses @JqFormat shaping");
            }
        }

        // A type-level unknown opt-out (issue #285 review — Jackson
        // @JsonIgnoreProperties(ignoreUnknown = true)) downgrades strict to
        // ignore for this schema's consumers too, not just the tree path.
        Class<?> mixIn = mapper.mixInFor(raw);
        boolean typeIgnoresUnknown = mapper.bridges().stream()
                .anyMatch(b -> b.ignoresUnknownProperties(raw))
                || (mixIn != null && mapper.bridges().stream()
                        .anyMatch(b -> b.ignoresUnknownProperties(mixIn)));
        UnknownPolicy unknown = mapping.hasAnySetter() ? UnknownPolicy.FORWARD_TO_ANY_SETTER
                : mapper.isFailOnUnknownProperties() && !typeIgnoresUnknown
                        ? UnknownPolicy.FAIL_ON_UNKNOWN
                : UnknownPolicy.IGNORE_UNKNOWN;
        return new BindingSchema(raw, type, bridges, fields, required, known,
                construction, unknown, reasons, enumWires, mapping.bindDocumentOrder());
    }

    /**
     * Whether an enum type's deserialization is expressible in a colocated
     * reader: plain (no handlers), wire-named (the table is recorded in
     * {@code wires} for the reader to bake), or accessor-only (accessors
     * shape serialization; deserialization stays plain constant-name
     * lookup). Enums carrying leniency ({@code @JqEnum} normalization) or
     * creators run user-directed logic the reader cannot express and stay
     * on the tree path.
     */
    private static boolean enumDirectReadable(Class<?> enumType, JqMapper mapper,
            java.util.Map<Class<?>, java.util.Map<String, String>> wires) {
        java.util.Optional<TypeConverter.EnumHandlers> handlers = mapper.enumHandlers(enumType);
        if (handlers.isEmpty()) return true;
        TypeConverter.EnumHandlers h = handlers.get();
        // @JsonValue accessor (issue #290 review): the reverse
        // lookup invokes the accessor per constant — Quarkus direct readers
        // cannot express that without reflection, so @JsonValue enums keep
        // the tree path.
        if (h.creator() != null || h.leniency() != null
                || h.valueAccessor() != null
                || h.defaultConstant() != null) return false;
        java.util.Map<String, String> wireNames = h.wireNames();
        if (wireNames != null && !wireNames.isEmpty()) {
            wires.put(enumType, wireNames);
        }
        return true;
    }

    private static void checkElementDirectReadable(Class<?> element, Class<?> ownerRaw,
                                                   String jsonName, String contextLabel,
                                                   JqMapper mapper, Set<Class<?>> inProgress,
                                                   java.util.Map<Class<?>, java.util.Map<String, String>> enumWires,
                                                   List<String> reasons) {
        TypeConverter.Kind elementKind = TypeConverter.resolveKind(element, element);
        if (isDirectScalar(elementKind)) {
            return;
        }
        if (elementKind == TypeConverter.Kind.ENUM && element.isEnum()
                && enumDirectReadable(element, mapper, enumWires)) {
            return;
        }
        if (elementKind == TypeConverter.Kind.RECORD) {
            checkNestedRecordDirectReadable(element, ownerRaw, jsonName, contextLabel,
                    mapper, inProgress, reasons);
            return;
        }
        reasons.add("field '" + jsonName + "' has " + contextLabel + " (element "
                + element.getSimpleName() + " is not direct-readable)");
    }

    private static void checkNestedRecordDirectReadable(Class<?> nestedRaw, Class<?> ownerRaw,
                                                        String jsonName, String contextLabel,
                                                        JqMapper mapper, Set<Class<?>> inProgress,
                                                        List<String> reasons) {
        if (nestedRaw == ownerRaw || inProgress.contains(nestedRaw)) {
            reasons.add("field '" + jsonName + "' recurses into "
                    + nestedRaw.getSimpleName() + " (nested cycle)");
            return;
        }
        Set<Class<?>> deeper = new LinkedHashSet<>(inProgress);
        deeper.add(ownerRaw);
        try {
            BindingSchema nested = compile(nestedRaw, mapper, deeper);
            if (!nested.eligibleForDirectReader()) {
                reasons.add("field '" + jsonName + "' has " + contextLabel + " ("
                        + nestedRaw.getSimpleName() + " is not direct-reader eligible)");
            }
        } catch (JqMapperException e) {
            reasons.add("field '" + jsonName + "' has " + contextLabel + " ("
                    + nestedRaw.getSimpleName() + " cannot compile: " + e.getMessage() + ")");
        }
    }

    private static BindingSchema unsupported(Class<?> raw, Type type, List<String> bridges,
                                             JqMapper mapper, String reason) {
        UnknownPolicy unknown = mapper.isFailOnUnknownProperties()
                ? UnknownPolicy.FAIL_ON_UNKNOWN : UnknownPolicy.IGNORE_UNKNOWN;
        return new BindingSchema(raw, type, bridges, List.of(), Set.of(), Set.of(),
                Construction.UNSUPPORTED, unknown, List.of(reason), java.util.Map.of(), false);
    }
}
