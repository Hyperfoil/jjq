package io.hyperfoil.tools.jjq.mapper;

import io.hyperfoil.tools.jjq.JqProgram;
import io.hyperfoil.tools.jjq.value.*;

import io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Cached mapping metadata for a single Java class (record).
 * Created once per class on first use and cached in {@link JqMapper}.
 *
 * <p>For records, introspects {@link RecordComponent}s to discover field names,
 * types, and annotations. Compiles a {@link JqProgram} per field for extraction
 * and caches {@link MethodHandle}s for the accessor methods and canonical
 * constructor.</p>
 *
 * <p>Fast path: when the input JqObject has the same number of fields as the
 * record and all field names match (no @JqField overrides, no @JqIgnore),
 * uses a single-pass {@code forEach} iteration over the object's parallel
 * arrays instead of N separate {@code get()} lookups. This eliminates per-field
 * linear scan or hash lookup overhead.</p>
 */
final class ClassMapping<T> implements Mapping<T> {

    private final Class<T> type;
    private final FieldMapping[] fields;
    private final MethodHandle constructor; // canonical constructor MethodHandle
    /** Precomputed whether a no-arg constructor is public/protected (bridge rule). */
    private final boolean publicNoArgConstructor;
    /** Precomputed whether any bridge requires public no-arg construction. */
    private final boolean requirePublicConstruction;
    // Pre-cached spreader: accepts Object[] and spreads to positional args.
    // Avoids per-call asSpreader/MethodType allocation in invokeWithArguments.
    private final MethodHandle spreadConstructor;
    // Fast-path: name→index map for single-pass forEach extraction.
    // Non-null only when all fields use direct field names (no @JqField, no @JqIgnore).
    private final Map<String, Integer> nameToIndex;
    private final boolean useForEachFastPath;
    // Unknown-key capture / extra-field emission (null when no any-setter/getter present).
    // Gated checks keep the zero-cost profile for classes without them.
    private final AnyHandlers anyHandlers;
    // Polymorphic family membership for serialization: injects the discriminator
    // (null for standalone types — one predictable branch, no per-call lookup).
    private final PolySerInfo polySer;
    // Deserialization creator (null for canonical construction). Property
    // creators bind deserFields like canonical fields; delegating creators
    // take the scalar branch in fromJqValue.
    private final CreatorSpec creator;
    // Builder binding (null unless configured). POJO-only: records with a
    // builder fail fast at mapping creation.
    private final BuilderSpec builder;
    // Fields bound on deserialization: creator params when a property creator
    // is present, else the component/property fields. Serialization always
    // uses {@link #fields}.
    private final FieldMapping[] deserFields;
    // Every non-program lookup key (including ignored ones, which never fail):
    // the failOnUnknownProperties scan set. Built once; scanned only when strict.
    private final Set<String> knownKeys;
    // Required wire names in declaration order (absent keys fail binding).
    // Empty for the common case — enforcement no-ops without scanning.
    private final Set<String> required;
    // Object identity (null for standalone binding): dedup plus reference
    // resolution on deser, id emission on ser. One predictable branch.
    private final IdInfo idInfo;
    /**
     * @JsonValue accessor for non-enum POJOs/records (issue #290): when
     * present, the ENTIRE type serializes as the one value instead of the
     * structural object. Mirrors Jackson's {@code @JsonValue} — ser-only;
     * deserialization keeps the structural path (Jackson needs @JsonCreator
     * for reverse unwrapping).
     */
    private final MethodHandle valueAccessor;
    /**
     * Fields marked as back-references (Jackson @JsonBackReference, issue
     * #291): never serialized, never deserialized from JSON; after
     * construction, set to the nearest enclosing parent via
     * BackReferenceContext. Empty for types without the annotation and
     * for records (immutable: back-refs require a setter).
     */
    private final FieldMapping[] backRefFields;
    /** True when any field carries @JsonManagedReference: conditional push. */
    private final boolean hasManagedRefs;
    /** Fields that flatten into the enclosing object (@JqUnwrapped, #291). */
    private final FieldMapping[] unwrappedFields;
    /**
     * Enclosing property names (wire names + aliases, ignored included):
     * keys reserved to enclosing properties, never claimed by an unwrapped
     * field (Jackson gives known properties priority).
     */
    private final Set<String> unwrappedReserved;
    /**
     * Enclosing serialized wire names when unwrapped properties exist:
     * flattened entries never overwrite an enclosing property and never
     * duplicate a key (issue #291 review).
     */
    private final Set<String> enclosingSerKeys;
    /** The unwrapped properties' own declaration names (never document keys). */
    private final Set<String> unwrappedSelfNames;
    /** Lazily resolved key-claim structure for the unwrapped properties. */
    private volatile UnwrappedTarget[] unwrappedTargets;
    /** Lazily built lowercase wire-name to canonical-name map (#294). */
    private volatile Map<String, String> caseInsensitiveNames;
    // The bound id field for pre-registration (null when the id property
    // is not a bound field — tree-based fallback then applies).
    private final FieldMapping idField;
    // Direct serialization (issue #228): stream fields straight to the
    // output without building the intermediate JqObject tree. Eligibility
    // is computed once at construction — types with @JqId, @JqAnyGetter or
    // polymorphic membership keep the tree path (their wire shape depends
    // on identity scope / catch-all entries / discriminator injection the
    // direct loop cannot express cheaply).
    private final boolean directSerializeEligible;
    private final boolean flatScalar;
    /** Jackson @JsonIgnoreProperties(ignoreUnknown = true) per type
     *  (issue #285): strict mode never fails this type's unknown keys. */
    private final boolean ignoresUnknown;
    /** True when a bridge visibility strategy controls this type's accessors. */
    private final boolean bridgeVisibility;
    /** True when bridge metadata requires binding setters in JSON key order. */
    private final boolean bindDocumentOrder;
    /** True when a bridge owns built-in type conversion (JSON-B provider). */
    private final boolean bridgeBuiltinConverters;
    /** True when the type has no serializable properties, any-getter, @JsonValue or discriminator (#294). */
    private final boolean emptyBean;
    /** Serialized (non-ignored, non-skipSerialize) fields in emission order. */
    private final FieldMapping[] serFields;
    /** Pre-encoded {@code "key":} byte constants per serialized field, null when ineligible. */
    private final byte[][] keyBytes;
    /** Pre-encoded {@code "key":} char constants per serialized field, null when ineligible. */
    private final String[] keyChars;
    /**
     * Pre-encoded fused {@code '{"k0":'} byte constants per field when every
     * serialized field is {@code Include.ALWAYS} (one buffer write per field,
     * no separator branch); null otherwise.
     */
    private final byte[][] keyBytesFused;
    /** Char twin of {@link #keyBytesFused}. */
    private final String[] keyCharsFused;
    /**
     * Direct reflection deserialization plan (issue #230): decodes canonical
     * JSON through {@link JqValues.JqCursor} without the {@code JqValue}
     * tree. Null when the mapping needs machinery the cursor cannot express
     * (builders, delegating creators, identity, any-setters, polymorphic
     * membership, program fields, aliases, per-field converters) — the tree
     * path then serves the type unchanged.
     */
    private final ReflectionDirectRead directRead;

    /**
     * Cached any-setter/any-getter handles plus the known-field names used to
     * recognize unknown keys. Null when the class declares neither.
     */
    private record AnyHandlers(MethodHandle setter, Class<?> setterValueClass,
                               Type setterValueType, TypeConverter.Kind setterValueKind,
                               MethodHandle getter, boolean getterReturnsMap,
                               java.util.Set<String> knownNames) {}

    private ClassMapping(Class<T> type, FieldMapping[] fields, MethodHandle constructor,
                         MethodHandle spreadConstructor,
                         Map<String, Integer> nameToIndex, boolean useForEachFastPath,
                         AnyHandlers anyHandlers, PolySerInfo polySer,
                         CreatorSpec creator, FieldMapping[] deserFields, BuilderSpec builder,
                         Set<String> required, IdInfo idInfo, Set<String> classIgnored,
                         List<AnnotationBridge> bridges, boolean mixinIgnoresUnknown,
                         MethodHandle valueAccessor, FieldMapping[] backRefFields,
                         boolean hasManagedRefs) {
        this.ignoresUnknown = mixinIgnoresUnknown
                || (bridges != null && bridges.stream().anyMatch(b -> b.ignoresUnknownProperties(type)));
        this.bridgeVisibility = bridges != null
                && bridges.stream().anyMatch(b -> b.hasVisibilityStrategy(type));
        this.bindDocumentOrder = bridges != null
                && bridges.stream().anyMatch(b -> b.bindInDocumentOrder(type));
        this.bridgeBuiltinConverters = bridges != null
                && bridges.stream().anyMatch(b -> b.convertsBuiltinTypes());
        this.type = type;
        this.fields = fields;
        this.constructor = constructor;
        boolean visibleNoArg = false;
        for (Constructor<?> c : type.getDeclaredConstructors()) {
            if (c.getParameterCount() == 0) {
                int mods = c.getModifiers();
                visibleNoArg = Modifier.isPublic(mods) || Modifier.isProtected(mods);
                break;
            }
        }
        this.publicNoArgConstructor = visibleNoArg;
        boolean requirePublic = false;
        if (bridges != null) {
            for (AnnotationBridge bridge : bridges) {
                if (bridge.requirePublicConstruction(type)) {
                    requirePublic = true;
                    break;
                }
            }
        }
        this.requirePublicConstruction = requirePublic;
        this.spreadConstructor = spreadConstructor;
        this.nameToIndex = nameToIndex;
        // Positional fast path cannot gather affixed unwrapped keys.
        this.useForEachFastPath = useForEachFastPath && !hasUnwrappedDeser(deserFields);
        this.anyHandlers = anyHandlers;
        this.polySer = polySer;
        this.creator = creator;
        this.deserFields = deserFields;
        this.builder = builder;
        this.required = required;
        this.idField = idFieldFor(idInfo, fields);
        this.idInfo = idInfo;
        this.valueAccessor = valueAccessor;
        this.backRefFields = backRefFields;
        this.hasManagedRefs = hasManagedRefs;
        boolean hasSer = valueAccessor != null || polySer != null
                || (anyHandlers != null && anyHandlers.getter() != null);
        if (!hasSer) {
            for (FieldMapping field : fields) {
                if (!field.isIgnored() && !field.skipSerialize()) {
                    hasSer = true;
                    break;
                }
            }
        }
        this.emptyBean = !hasSer;
        this.directSerializeEligible = computeDirectSerializeEligible();
        boolean flat = directSerializeEligible && valueAccessor == null;
        if (directSerializeEligible) {
            java.util.List<FieldMapping> ser = new ArrayList<>(fields.length);
            boolean allAlways = true;
            for (FieldMapping field : fields) {
                if (field.isIgnored() || field.skipSerialize()) continue;
                ser.add(field);
                if (field.inclusion() != JqInclude.Include.ALWAYS) allAlways = false;
                if (flat && (field.hasSerializingCustomConverter() || !isFlatScalarKind(field.conversionKind()))) {
                    flat = false;
                }
            }
            this.serFields = ser.toArray(new FieldMapping[0]);
            this.flatScalar = flat;
            int n = serFields.length;
            this.keyBytes = new byte[n][];
            this.keyChars = new String[n];
            for (int i = 0; i < n; i++) {
                this.keyBytes[i] = GeneratedMapping.jsonKeyBytes(serFields[i].jsonName());
                this.keyChars[i] = GeneratedMapping.jsonKey(serFields[i].jsonName());
            }
            if (allAlways && n > 0) {
                this.keyBytesFused = new byte[n][];
                this.keyCharsFused = new String[n];
                this.keyBytesFused[0] = GeneratedMapping.jsonKeyPrefixedBytes(
                        serFields[0].jsonName(), '{');
                this.keyCharsFused[0] = GeneratedMapping.jsonKeyPrefixed(
                        serFields[0].jsonName(), '{');
                for (int i = 1; i < n; i++) {
                    this.keyBytesFused[i] = GeneratedMapping.jsonKeyPrefixedBytes(
                            serFields[i].jsonName(), ',');
                    this.keyCharsFused[i] = GeneratedMapping.jsonKeyPrefixed(
                            serFields[i].jsonName(), ',');
                }
            } else {
                this.keyBytesFused = null;
                this.keyCharsFused = null;
            }
        } else {
            this.serFields = fields;
            this.flatScalar = false;
            this.keyBytes = null;
            this.keyChars = null;
            this.keyBytesFused = null;
            this.keyCharsFused = null;
        }
        Set<String> known = new HashSet<>();
        for (FieldMapping field : deserFields) {
            if (field.usesProgram()) continue;
            known.add(field.jsonName());
            if (field.aliases() != null) {
                java.util.Collections.addAll(known, field.aliases());
            }
        }
        known.addAll(classIgnored);
        this.knownKeys = known;
        // Unwrapped gathering (issue #291): the properties whose members
        // join the enclosing object, and the enclosing names that keep
        // priority over affix claims. An unwrapped property has no key of
        // its own, so its declaration name is not a recognized document
        // property (Jackson parity).
        java.util.List<FieldMapping> unwrapped = null;
        Set<String> seenUnwrapped = null;
        Set<String> selfNames = null;
        for (FieldMapping field : deserFields) {
            if (field.unwrapped() != null && !field.isIgnored() && !field.skipDeserialize()) {
                if (unwrapped == null) {
                    unwrapped = new ArrayList<>();
                    seenUnwrapped = new HashSet<>();
                    selfNames = new HashSet<>();
                }
                // A creator param and its property field can carry the same
                // unwrapped marker: gather the property once (review).
                if (seenUnwrapped.add(field.jsonName())) {
                    unwrapped.add(field);
                    selfNames.add(field.jsonName());
                    if (field.aliases() != null) {
                        java.util.Collections.addAll(selfNames, field.aliases());
                    }
                }
            }
        }
        this.unwrappedFields = unwrapped != null
                ? unwrapped.toArray(new FieldMapping[0]) : new FieldMapping[0];
        this.unwrappedSelfNames = selfNames;
        if (unwrappedFields.length == 0) {
            this.unwrappedReserved = null;
        } else {
            for (FieldMapping field : unwrappedFields) {
                known.remove(field.jsonName());
                if (field.aliases() != null) {
                    for (String alias : field.aliases()) known.remove(alias);
                }
            }
            this.unwrappedReserved = new HashSet<>(known);
        }
        // Serialization collision safety is independent of the deser gather
        // set: a READ_ONLY unwrapped field flattens but never gathers, so
        // enclosingSerKeys must exist whenever any unwrapped SER field does
        // (review finding 1).
        if (hasUnwrappedSer(fields)) {
            Set<String> enclosing = new HashSet<>();
            for (FieldMapping field : fields) {
                if (!field.isIgnored() && !field.skipSerialize() && field.unwrapped() == null) {
                    enclosing.add(field.jsonName());
                }
            }
            this.enclosingSerKeys = enclosing;
        } else {
            this.enclosingSerKeys = null;
        }
        // Direct-read plan (#230): POJOs construct through the no-arg
        // constructor (creators and builders bind in phases the plan cannot
        // express); records and property creators bind positionally through
        // the spreader (delegating creators bind whole scalars instead).
        // Any-setters capture unknown keys, so they disqualify; a lone
        // any-getter only affects serialization and stays eligible.
        boolean pojoPath = spreadConstructor == null;
        boolean bridgeConvertedField = false;
        if (bridgeBuiltinConverters) {
            for (FieldMapping field : deserFields) {
                if (field.isIgnored() || field.skipDeserialize()) continue;
                if (hasBridgeConverter(field.genericType() != null
                        ? field.genericType() : field.type(), field.type(), bridges)) {
                    bridgeConvertedField = true;
                    break;
                }
            }
        }
        boolean directReadEligible = !bridgeConvertedField
                && (!requirePublicConstruction || publicNoArgConstructor)
                && (anyHandlers == null || anyHandlers.setter() == null)
                && idInfo == null && builder == null && polySer == null
                && backRefFields.length == 0 && !hasManagedRefs
                && unwrappedFields.length == 0
                && (pojoPath
                        ? creator == null && constructor != null
                        : creator == null || !creator.delegating());
        // ignoresUnknown (computed above from the same bridges) doubles as
        // the direct-read plan's unknown-key opt-out (round-2 review: no
        // recomputation).
        this.directRead = directReadEligible
                ? ReflectionDirectRead.create(type, deserFields, pojoPath,
                        spreadConstructor, constructor, required, ignoresUnknown,
                        bindDocumentOrder, creator != null ? creator.label() : null)
                : null;
    }

    /** Fields bound on deserialization, in binding order. */
    FieldMapping[] deserFields() { return deserFields.clone(); }
    /** Required wire names in declaration order (absent keys fail binding). */

    /** True when this mapping carries a reflection direct-read plan (#230). */
    boolean supportsDirectRead() { return directRead != null; }

    /**
     * Direct-read one canonical document into the target type (issue #230).
     *
     * @throws DirectReadFallbackException to run the tree path instead
     */
    @SuppressWarnings("unchecked")
    T readDirect(byte[] json, JqMapper mapper) {
        return (T) directRead.read(json, mapper);
    }

    /** Slice variant of {@link #readDirect(byte[], JqMapper)}. */
    @SuppressWarnings("unchecked")
    T readDirect(byte[] json, int offset, int length, JqMapper mapper) {
        return (T) directRead.read(json, offset, length, mapper);
    }

    @Override
    public boolean isFlatScalar() {
        return flatScalar;
    }

    static boolean isFlatScalarKind(TypeConverter.Kind kind) {
        return switch (kind) {
            case STRING, INT, LONG, SHORT, BYTE, DOUBLE, FLOAT, BOOLEAN, CHAR,
                 BIG_DECIMAL, BIG_INTEGER, UUID, URI, URL,
                 BYTE_ARRAY, BYTE_BUFFER,
                 INSTANT, LOCAL_DATE, LOCAL_TIME, LOCAL_DATE_TIME,
                 OFFSET_DATE_TIME, ZONED_DATE_TIME, DURATION, PERIOD,
                 YEAR, YEAR_MONTH, MONTH_DAY, OFFSET_TIME, ZONE_ID, ZONE_OFFSET -> true;
            default -> false;
        };
    }

    boolean bindDocumentOrder() { return bindDocumentOrder; }
    FieldMapping[] serFields() { return serFields.clone(); }
    boolean isDirectSerializeEligible() { return directSerializeEligible; }
    boolean hasValueAccessor() { return valueAccessor != null; }
    boolean isEmptyBean() { return emptyBean; }

    /** Direct-read a top-level JSON array of this mapped type into a {@link List}. */
    List<Object> readDirectList(byte[] json, JqMapper mapper) {
        return directRead.readList(json, mapper);
    }

    /** Slice variant of {@link #readDirectList(byte[], JqMapper)}. */
    List<Object> readDirectList(byte[] json, int offset, int length, JqMapper mapper) {
        return directRead.readList(json, offset, length, mapper);
    }

    /** Direct-read a top-level JSON array of this mapped type into a typed array. */
    <E> E[] readDirectArray(byte[] json, int offset, int length, Class<E> componentType,
            JqMapper mapper) {
        return directRead.readArray(json, offset, length, componentType, mapper);
    }

    /** Decode a nested object at the cursor through this mapping's plan. */
    Object directReadObjectAt(JqValues.JqCursor cursor, JqMapper mapper, int depth) {
        return directRead.readObjectAt(cursor, mapper, false, depth);
    }
    Set<String> required() { return required; }
    /** Every non-program lookup key (primary names plus aliases). */
    Set<String> knownKeys() { return knownKeys; }
    /** Deserialization creator (null for canonical construction). */
    CreatorSpec creator() { return creator; }
    /** Builder binding (null unless configured). */
    BuilderSpec builder() { return builder; }
    /** Polymorphic family membership for serialization (null for standalone types). */
    PolySerInfo polySer() { return polySer; }
    /** True when unknown keys are forwarded to an any-setter instead of failing. */
    boolean hasAnySetter() { return anyHandlers != null && anyHandlers.setter() != null; }

    /**
     * True when this mapping participates in @JsonManagedReference /
     * @JsonBackReference linking (issue #291): generated direct readers
     * never push/pop the back-reference context, so such types must stay
     * on the reflective tree path.
     */
    boolean hasReferenceLinks() { return backRefFields.length > 0 || hasManagedRefs; }

    /**
     * True when this mapping flattens an unwrapped property (issue #291):
     * generated direct readers/writers cannot gather or emit affixed keys,
     * so the type stays on the tree path.
     */
    boolean hasUnwrappedFields() { return unwrappedFields.length > 0; }

    /**
     * True when a bridge visibility strategy (JSON-B {@code @JsonbVisibility})
     * controls field/method visibility for this type: direct readers cannot
     * bake that access choice and stay on the reflective tree path.
     */
    boolean hasBridgeVisibility() { return bridgeVisibility; }

    /**
     * Create a ClassMapping by introspecting a record class.
     *
     * @throws JqMapperException if the class is not a record or introspection fails
     */
    static <T> ClassMapping<T> forRecord(Class<T> type, Class<?> mixin, List<AnnotationBridge> bridges, PolySerInfo polySer) {
        return forRecord(type, mixin, bridges, polySer, MappingDefaults.DEFAULTS);
    }

    @SuppressWarnings("unchecked")
    static <T> ClassMapping<T> forRecord(Class<T> type, Class<?> mixin, List<AnnotationBridge> bridges,
                                         PolySerInfo polySer, MappingDefaults defaults) {
        if (!type.isRecord()) {
            throw new JqMapperException("Only record types are supported: " + type.getName());
        }
        MappingDefaults effectiveDefaults = defaults != null ? defaults : MappingDefaults.DEFAULTS;

        RecordComponent[] components = type.getRecordComponents();
        if (components == null) {
            throw new JqMapperException("Cannot introspect record components of " + type.getName()
                    + " (GraalVM native-image requires reflection registration)");
        }

        FieldMapping[] fields = new FieldMapping[components.length];
        Class<?>[] ctorParamTypes = new Class<?>[components.length];
        MethodHandles.Lookup lookup;
        try {
            lookup = MethodHandles.privateLookupIn(type, MethodHandles.lookup());
        } catch (IllegalAccessException e) {
            throw new JqMapperException("Cannot create private lookup for " + type.getName(), e);
        }

        // Resolve class-level annotations (issue #288 review order): the
        // target's own metadata first — native, then bridge — in full,
        // then the mix-in's, native then bridge, so a mix-in's native
        // annotation can never beat the target's own bridge annotation.
        // Nullable resolution lets explicit @JqInclude(ALWAYS) /
        // @JqNaming(IDENTITY) win over mapper-wide defaults (#294).
        JqInclude.Include declaredInclusion = resolveDeclaredInclusion(type);
        JqNaming.Strategy declaredNaming = resolveDeclaredNaming(type);
        for (AnnotationBridge bridge : bridges) {
            if (declaredInclusion == null) {
                JqInclude.Include bridgeInclusion = bridge.resolveInclusion(type);
                if (bridgeInclusion != null) declaredInclusion = bridgeInclusion;
            }
            if (declaredNaming == null) {
                JqNaming.Strategy bridgeNaming = bridge.resolveNaming(type);
                if (bridgeNaming != null) declaredNaming = bridgeNaming;
            }
        }
        if (mixin != null) {
            if (declaredInclusion == null) {
                JqInclude mixinInclude = mixin.getAnnotation(JqInclude.class);
                if (mixinInclude != null) {
                    declaredInclusion = mixinInclude.value();
                } else {
                    for (AnnotationBridge bridge : bridges) {
                        JqInclude.Include bridgeInclusion = bridge.resolveInclusion(mixin);
                        if (bridgeInclusion != null) { declaredInclusion = bridgeInclusion; break; }
                    }
                }
            }
            if (declaredNaming == null) {
                JqNaming mixinNaming = mixin.getAnnotation(JqNaming.class);
                if (mixinNaming != null) {
                    declaredNaming = mixinNaming.value();
                } else {
                    for (AnnotationBridge bridge : bridges) {
                        JqNaming.Strategy bridgeNaming = bridge.resolveNaming(mixin);
                        if (bridgeNaming != null) { declaredNaming = bridgeNaming; break; }
                    }
                }
            }
        }
        JqInclude.Include classInclusion = effectiveDefaults.effectiveInclusion(declaredInclusion);
        JqNaming.Strategy namingStrategy = effectiveDefaults.effectiveNaming(declaredNaming);

        // Any-setter/getter methods first: any-getter-backed properties are
        // suppressed entirely (issue #88.1, Jackson parity)
        Method[] anyMethods = resolveAnyMethods(type, bridges);
        Method anyGetter = anyMethods[1];
        Set<String> classIgnored = mixedClassIgnored(type, mixin, bridges);
        List<ClassLevelIgnore> classLevelIgnores = resolveClassLevelIgnores(type, mixin, bridges);

        // Required wire names in declaration order (absent keys fail binding).
        Set<String> required = new java.util.LinkedHashSet<>();

        for (int i = 0; i < components.length; i++) {
            RecordComponent rc = components[i];
            String name = rc.getName();
            Class<?> fieldType = rc.getType();
            Type genericType = rc.getGenericType();
            ctorParamTypes[i] = fieldType;
            // Mix-in metadata (issue #288): annotation reads scan the target
            // member first, then the same-named mix-in members; structural
            // reflection (components, accessors) stays on the raw member.
            java.lang.reflect.AnnotatedElement meta =
                    MixedElement.of(rc, mixInMembersFor(mixin, name, fieldType));

            // Check for @JqIgnore, then bridge isIgnored
            boolean ignored = meta.isAnnotationPresent(JqIgnore.class);
            if (!ignored) {
                for (AnnotationBridge bridge : bridges) {
                    if (bridge.isIgnored(meta)) { ignored = true; break; }
                }
            }
            // Bridge visibility strategy (JSON-B @JsonbVisibility) applies to
            // record components through the backing field and accessor method.
            if (!ignored) {
                boolean visibilityPresent = false;
                boolean fieldVisible = false;
                for (AnnotationBridge bridge : bridges) {
                    Boolean verdict = bridge.resolveFieldVisibility(type, meta);
                    if (verdict != null) {
                        visibilityPresent = true;
                        fieldVisible = verdict;
                        break;
                    }
                }
                if (visibilityPresent) {
                    boolean methodVisible = false;
                    for (AnnotationBridge bridge : bridges) {
                        Boolean verdict = bridge.resolveMethodVisibility(type, rc.getAccessor());
                        if (verdict != null) {
                            methodVisible = verdict;
                            break;
                        }
                    }
                    if (!fieldVisible && !methodVisible) ignored = true;
                }
            }
            // Class-level ignore sets resolved on the MAPPED type (issue
            // #285 review): a name ignored in BOTH directions of one
            // bridge is fully excluded; a one-direction residual rides the
            // skip hooks below. Keyed on `type`, so subclass annotations
            // cover superclass-declared components/fields.
            boolean classSkipSer = false;
            boolean classSkipDeser = false;
            for (ClassLevelIgnore classLevel : classLevelIgnores) {
                boolean deserIgnored = classLevel.deser().contains(name);
                boolean serIgnored = classLevel.ser().contains(name);
                if (deserIgnored && serIgnored) {
                    ignored = true;
                    break;
                }
                if (serIgnored && !deserIgnored) classSkipSer = true;
                if (deserIgnored && !serIgnored) classSkipDeser = true;
            }
            // Any-getter-backed components are suppressed entirely (issue #88.1)
            if (!ignored && isAnyGetterBacked(name, rc.getAccessor(), anyGetter)) ignored = true;

            // Apply naming strategy to get the JSON name
            String jsonName = namingStrategy.transform(name);

            // Determine extraction strategy:
            // 1. @JqField: compile the jq expression (@JqName conflicts: fail fast)
            // 2. @JqName: explicit wire name with direct lookup
            // 3. Bridge resolveFieldName: use as JSON name
            // 4. Default: use naming-transformed name
            String directFieldName;
            JqProgram program;
            JqField jqFieldAnnotation = meta.getAnnotation(JqField.class);
            JqName jqNameAnnotation = meta.getAnnotation(JqName.class);
            if (!ignored && jqFieldAnnotation != null && hasWireName(jqNameAnnotation)) {
                throw new JqMapperException("@JqName and @JqField conflict on '" + name
                        + "' of " + type.getName() + ": rename the key or query it, not both");
            }
            String[] aliases = !ignored ? resolveAliases(meta, bridges) : null;
            if (aliases != null && jqFieldAnnotation != null) {
                throw new JqMapperException("@JqAlias and @JqField conflict on '" + name
                        + "' of " + type.getName() + ": programs do not read keys");
            }
            if (!ignored && jqFieldAnnotation != null) {
                directFieldName = null;
                program = JqProgram.compile(jqFieldAnnotation.value());
                jsonName = name; // @JqField overrides naming strategy
            } else if (!ignored && hasWireName(jqNameAnnotation)) {
                // Explicit rename wins over naming strategy and bridges
                jsonName = jqNameAnnotation.value();
                directFieldName = jsonName;
                program = null;
            } else if (!ignored) {
                // Check bridges for field name override
                String bridgeName = resolveBridgeFieldName(meta, bridges);
                if (bridgeName != null) {
                    jsonName = bridgeName;
                }
                directFieldName = jsonName;
                program = null;
            } else {
                directFieldName = jsonName;
                program = null;
            }
            // Canonicalize for the JqObject identity fast path: same content,
            // shared instance with parsed docs and compiled programs
            jsonName = JqValues.internFieldName(jsonName);
            if (directFieldName != null) directFieldName = jsonName;

            // Resolve field-level @JqInclude, then bridge inclusion
            JqInclude fieldInclude = meta.getAnnotation(JqInclude.class);
            JqInclude.Include inclusion = fieldInclude != null ? fieldInclude.value() : classInclusion;
            if (fieldInclude == null) {
                for (AnnotationBridge bridge : bridges) {
                    JqInclude.Include bridgeInclusion = bridge.resolveInclusion(meta);
                    if (bridgeInclusion != null) { inclusion = bridgeInclusion; break; }
                }
            }

            // Create MethodHandle for the accessor method (e.g., record.name())
            MethodHandle getter;
            try {
                getter = lookup.unreflect(rc.getAccessor());
            } catch (IllegalAccessException e) {
                throw new JqMapperException("Cannot access record component accessor: " + name, e);
            }

            // Required markers collect here; program combinations are
            // validated after creator resolution (a property creator makes
            // component combos moot, delegating makes required moot).
            if (!ignored && TypeConverter.isRequired(meta, bridges)) {
                required.add(jsonName);
            }

            // Resolve native @JqAdapter/@JqConverter first, then bridge converters
            ValueConverter<?> converter = resolveFieldConverter(meta, fieldType, genericType, type, name, bridges);

            // Raw-value serialization (issue #291): String/CharSequence
            // content is already JSON and emits verbatim.
            boolean rawValue = !ignored && resolveRawValue(meta, bridges);
            // View restriction (issue #297): native @JqView, then bridges.
            Class<?>[] views = !ignored ? resolveViews(meta, bridges) : null;
            // Role restriction (issue #296): @SecureField, then bridges.
            // Record accessors may carry the annotation instead of the
            // component, so consult both.
            String[] secureRoles = !ignored
                    ? resolveSecureRoles(meta, rc.getAccessor(), bridges) : null;
            // Unwrapped flattening (issue #291): the property's members join
            // the enclosing object with the configured affixes.
            io.hyperfoil.tools.jjq.mapper.spi.UnwrappedSpec unwrapped =
                    !ignored ? resolveUnwrapped(meta, bridges) : null;

            // Directional exclusion: native @JqAccess first, then bridges
            // (e.g. Jackson WRITE_ONLY/READ_ONLY). Native wins (issue #113).
            JqAccess jqAccess = meta.getAnnotation(JqAccess.class);
            boolean skipSer = classSkipSer
                    || (jqAccess != null && jqAccess.value() == JqAccess.Access.WRITE_ONLY);
            boolean skipDeser = classSkipDeser
                    || (jqAccess != null && jqAccess.value() == JqAccess.Access.READ_ONLY);
            for (AnnotationBridge bridge : bridges) {
                if (!skipSer && bridge.skipOnSerialize(meta)) skipSer = true;
                if (!skipDeser && bridge.skipOnDeserialize(meta)) skipDeser = true;
            }

            fields[i] = new FieldMapping(name, jsonName, directFieldName, program, fieldType, genericType,
                    getter, null, i, ignored, inclusion, converter, skipSer, skipDeser, aliases,
                    (ignored || converter != null) ? null : resolveFormatter(fieldType, meta,
                            "'" + name + "' of " + type.getName(), bridges,
                            effectiveDefaults.defaultTimeZone()),
                    ignored ? false : resolveShape(fieldType, meta,
                            "'" + name + "' of " + type.getName(), bridges),
                    rawValue, unwrapped, views, secureRoles);
        }

        // Find and cache the canonical constructor + pre-cached spreader
        MethodHandle ctor;
        MethodHandle spread;
        try {
            Constructor<T> javaConstructor = type.getDeclaredConstructor(ctorParamTypes);
            javaConstructor.setAccessible(true);
            ctor = lookup.unreflectConstructor(javaConstructor);
            spread = ctor.asSpreader(Object[].class, components.length);
        } catch (NoSuchMethodException | IllegalAccessException e) {
            throw new JqMapperException("Cannot find canonical constructor for record " + type.getName(), e);
        }

        // Deserialization creator takes over construction when present
        // (property creators bind their params like canonical fields;
        // delegating creators are handled as a scalar branch in fromJqValue).
        CreatorSpec creator = CreatorSpec.resolve(type, bridges);
        // Serialization order: explicit wires first (unknown names fail
        // fast), tail by declaration or alphabetically. Name-based binding
        // (including positional index maps below) derives from this order.
        fields = orderFields(type, fields, bridges, effectiveDefaults.sortPropertiesAlphabetically());
        validateDuplicatePropertyNames(type, fields, bridges);
        // Creator params inherit @JqUnwrapped markers placed on the record
        // components (Jackson style) before binding is derived (review).
        if (creator != null && !creator.delegating()) {
            FieldMapping[] mergedParams = mergeUnwrappedMetadata(creator.params(), fields);
            FieldMapping[] viewMerged = mergeViewMetadata(mergedParams, fields);
            if (viewMerged != creator.params()) {
                creator = new CreatorSpec(creator.spreader(), viewMerged, false,
                        creator.label(), creator.required());
            }
        }
        FieldMapping[] deser = (creator != null && !creator.delegating()) ? creator.params() : fields;
        MethodHandle useSpread = (creator != null && !creator.delegating()) ? creator.spreader() : spread;
        if (creator != null && !creator.delegating()) {
            // Property creators bind by parameter name: required follows the
            // params, and component markers apply only where the creator
            // actually binds that wire (anything else is a moot trap).
            java.util.Set<String> paramWires = new java.util.HashSet<>();
            for (FieldMapping param : creator.params()) paramWires.add(param.jsonName());
            for (String wire : required) {
                if (!paramWires.contains(wire)) {
                    throw new JqMapperException("@JqRequired on '" + wire + "' of "
                            + type.getName() + " is never bound: the @JqCreator creator"
                            + " binds other wires (mark the creator parameter instead)");
                }
            }
            required = creator.required();
        } else if (creator != null) {
            // Delegating creators bind whole scalars: any component marker
            // is never bound — fail fast instead of silently dropping it.
            if (!required.isEmpty()) {
                throw new JqMapperException("@JqRequired on '" + required.iterator().next()
                        + "' of " + type.getName() + " is never bound: the @JqCreator creator"
                        + " binds whole scalars (mark nothing — scalars are always present)");
            }
            required = Set.of();
        } else {
            // Canonical binding: programs cannot prove presence.
            for (FieldMapping field : fields) {
                if (!field.isIgnored() && field.usesProgram() && required.contains(field.jsonName())) {
                    throw new JqMapperException("@JqRequired on '" + field.name() + "' of "
                            + type.getName()
                            + ": required needs a direct lookup (@JqField programs cannot prove presence)");
                }
            }
        }

        // Build fast-path name→index map if all fields use direct field names
        // (no @JqField overrides, no @JqIgnore)
        boolean canUseFastPath = true;
        Map<String, Integer> nameMap = new HashMap<>(deser.length);
        for (int i = 0; i < deser.length; i++) {
            if (deser[i].isIgnored() || deser[i].usesProgram() || deser[i].skipDeserialize()) {
                canUseFastPath = false;
                break;
            }
            nameMap.put(deser[i].jsonName(), i);
            if (deser[i].aliases() != null) {
                for (String alias : deser[i].aliases()) nameMap.putIfAbsent(alias, i);
            }
        }

        if (polySer != null) {
            for (FieldMapping field : deser) {
                if (field.isIgnored()) continue;
                for (PolySerInfo.Entry entry : polySer.entries()) {
                    if (field.jsonName().equals(entry.discriminator())) {
                        throw new JqMapperException("Field '" + field.jsonName() + "' of " + type.getName()
                                + " collides with the polymorphic discriminator '"
                                + entry.discriminator() + "': rename the field");
                    }
                }
            }
        }

        // Builders are POJO-only: records already construct canonically
        // (or through a creator, resolved above).
        if (type.isAnnotationPresent(JqBuilder.class)) {
            throw new JqMapperException("@JqBuilder on " + type.getName()
                    + " needs a POJO — records construct through their canonical"
                    + " constructor or a @JqCreator creator");
        }
        for (AnnotationBridge bridge : bridges) {
            if (bridge.resolveBuilder(type) != null) {
                throw new JqMapperException("Builder configuration on record " + type.getName()
                        + " needs a POJO — records construct through their canonical"
                        + " constructor or a @JqCreator creator");
            }
        }

        return new ClassMapping<>(type, fields, ctor, useSpread,
                canUseFastPath ? nameMap : null, canUseFastPath,
                resolveAnyHandlers(type, fields, anyMethods[0], anyMethods[1], null, null,
                        classIgnored, c -> lookup), polySer,
                creator, deser, null, required, IdInfo.resolve(type, bridges), classIgnored, bridges,
                mixin != null && bridges.stream().anyMatch(b -> b.ignoresUnknownProperties(mixin)),
                resolveValueAccessor(type, bridges, lookup),
                new FieldMapping[0], false); // records: immutable, no back-refs
    }

    /**
     * Create a ClassMapping by introspecting a POJO class (non-record).
     * Uses no-arg constructor + setter methods (or direct public field access) for deserialization,
     * and getter methods (or direct public field access) for serialization.
     *
     * <p>Property discovery priority for each field:</p>
     * <ol>
     *   <li>Public field — direct read/write, no getter/setter needed</li>
     *   <li>Getter/setter methods — {@code getFieldName()}/{@code setFieldName(Type)},
     *       with {@code isFieldName()} for booleans</li>
     *   <li>{@code setAccessible(true)} — last resort for private fields without accessors</li>
     * </ol>
     *
     * <p>Only declared fields are discovered (no superclass inheritance in v1).</p>
     *
     * @throws JqMapperException if the class has no no-arg constructor or introspection fails
     */
    static <T> ClassMapping<T> forClass(Class<T> type, Class<?> mixin, List<AnnotationBridge> bridges, PolySerInfo polySer) {
        return forClass(type, mixin, bridges, polySer, MappingDefaults.DEFAULTS);
    }

    @SuppressWarnings("unchecked")
    static <T> ClassMapping<T> forClass(Class<T> type, Class<?> mixin, List<AnnotationBridge> bridges,
                                        PolySerInfo polySer, MappingDefaults defaults) {
        MappingDefaults effectiveDefaults = defaults != null ? defaults : MappingDefaults.DEFAULTS;
        Map<Class<?>, MethodHandles.Lookup> lookups = new HashMap<>();
        java.util.function.Function<Class<?>, MethodHandles.Lookup> lookupFor = c ->
                lookups.computeIfAbsent(c, k -> {
                    try {
                        return MethodHandles.privateLookupIn(k, MethodHandles.lookup());
                    } catch (IllegalAccessException e) {
                        throw new JqMapperException("Cannot create private lookup for " + k.getName(), e);
                    }
                });
        MethodHandles.Lookup lookup = lookupFor.apply(type);

        // Find no-arg constructor (optional when a creator or builder takes
        // over construction; the requirement is enforced after both resolve).
        CreatorSpec creator = CreatorSpec.resolve(type, bridges);
        MethodHandle ctor = null;
        boolean noArgMissing = false;
        try {
            Constructor<T> noArgCtor = type.getDeclaredConstructor();
            noArgCtor.setAccessible(true);
            ctor = lookup.unreflectConstructor(noArgCtor);
        } catch (NoSuchMethodException e) {
            noArgMissing = true;
        } catch (IllegalAccessException e) {
            throw new JqMapperException("Cannot access no-arg constructor of " + type.getName(), e);
        }

        // Resolve class-level annotations (issue #288 review order): the
        // target's own metadata first — native, then bridge — in full,
        // then the mix-in's, native then bridge, so a mix-in's native
        // annotation can never beat the target's own bridge annotation.
        // Nullable resolution lets explicit @JqInclude(ALWAYS) /
        // @JqNaming(IDENTITY) win over mapper-wide defaults (#294).
        JqInclude.Include declaredInclusion = resolveDeclaredInclusion(type);
        JqNaming.Strategy declaredNaming = resolveDeclaredNaming(type);
        for (AnnotationBridge bridge : bridges) {
            if (declaredInclusion == null) {
                JqInclude.Include bridgeInclusion = bridge.resolveInclusion(type);
                if (bridgeInclusion != null) declaredInclusion = bridgeInclusion;
            }
            if (declaredNaming == null) {
                JqNaming.Strategy bridgeNaming = bridge.resolveNaming(type);
                if (bridgeNaming != null) declaredNaming = bridgeNaming;
            }
        }
        if (mixin != null) {
            if (declaredInclusion == null) {
                JqInclude mixinInclude = mixin.getAnnotation(JqInclude.class);
                if (mixinInclude != null) {
                    declaredInclusion = mixinInclude.value();
                } else {
                    for (AnnotationBridge bridge : bridges) {
                        JqInclude.Include bridgeInclusion = bridge.resolveInclusion(mixin);
                        if (bridgeInclusion != null) { declaredInclusion = bridgeInclusion; break; }
                    }
                }
            }
            if (declaredNaming == null) {
                JqNaming mixinNaming = mixin.getAnnotation(JqNaming.class);
                if (mixinNaming != null) {
                    declaredNaming = mixinNaming.value();
                } else {
                    for (AnnotationBridge bridge : bridges) {
                        JqNaming.Strategy bridgeNaming = bridge.resolveNaming(mixin);
                        if (bridgeNaming != null) { declaredNaming = bridgeNaming; break; }
                    }
                }
            }
        }
        JqInclude.Include classInclusion = effectiveDefaults.effectiveInclusion(declaredInclusion);
        JqNaming.Strategy namingStrategy = effectiveDefaults.effectiveNaming(declaredNaming);

        // Any-setter/getter methods and Map fields first: any-getter-backed
        // properties are suppressed entirely (issue #88.1, Jackson parity)
        Method[] anyMethods = resolveAnyMethods(type, bridges);
        Method anyGetter = anyMethods[1];
        Field anySetterField = anyMethods[0] == null ? resolveAnySetterField(type, bridges) : null;
        Field anyGetterField = anyGetter == null ? resolveAnyGetterField(type, bridges) : null;
        Set<String> classIgnored = mixedClassIgnored(type, mixin, bridges);
        List<ClassLevelIgnore> classLevelIgnores = resolveClassLevelIgnores(type, mixin, bridges);

        // Getter & public-field visibility per class: native @JqVisibility NONE
        // suppresses unconditionally; bridges still apply under native ANY (issue #114)
        JqVisibility visibility = inheritedAnnotation(type, JqVisibility.class);
        boolean useGetters = visibility == null
                || visibility.getters() == JqVisibility.Visibility.ANY;
        boolean useIsGetters = visibility == null
                || visibility.isGetters() == JqVisibility.Visibility.ANY;
        boolean usePublicFields = true;
        for (AnnotationBridge bridge : bridges) {
            if (useGetters && !bridge.includeGetters(type)) useGetters = false;
            if (useIsGetters && !bridge.includeIsGetters(type)) useIsGetters = false;
            if (usePublicFields && !bridge.includePublicFields(type)) usePublicFields = false;
        }
        List<AnnotationBridge.CustomAccessor> customAccessors = new ArrayList<>();
        for (AnnotationBridge bridge : bridges) {
            List<AnnotationBridge.CustomAccessor> resolved = bridge.resolveCustomAccessors(type);
            if (resolved != null && !resolved.isEmpty()) customAccessors.addAll(resolved);
        }
        java.util.Set<Method> consumedCustomAccessors = customAccessors.isEmpty()
                ? null : new java.util.HashSet<>();

        // Discover fields along the superclass chain (subclass first; a
        // subclass field shadows an inherited one of the same name).
        // Declared-only per level, skip static/synthetic/transient.
        var fieldMappings = new ArrayList<FieldMapping>();
        var seenFieldNames = new java.util.HashSet<String>();
        // Required wire names in declaration order (absent keys fail binding).
        Set<String> required = new java.util.LinkedHashSet<>();
        // Reference links (@JsonManagedReference/@JsonBackReference, issue
        // #291 review): resolved per-field on `meta` inside the loop —
        // mix-in aware, and both private managed- and back-ref fields are
        // opted past the #95.2 gate. No post-hoc re-scan of raw Fields.
        java.util.List<FieldMapping> backRefs = null;
        boolean managedRefSeen = false;
        java.util.Set<String> allDeclaredFieldNames = new java.util.HashSet<>();
        for (Class<?> level = type; level != null && level != Object.class; level = level.getSuperclass()) {
            for (Field f : level.getDeclaredFields()) {
                if (!f.isSynthetic()) allDeclaredFieldNames.add(f.getName());
            }
        }
        int fieldDepth = 0;
        for (Class<?> level = type; level != null && level != Object.class; level = level.getSuperclass(), fieldDepth++) {
        for (Field field : level.getDeclaredFields()) {
            int mods = field.getModifiers();
            if (Modifier.isStatic(mods) || field.isSynthetic() || Modifier.isTransient(mods)) continue;
            if (!seenFieldNames.add(field.getName())) continue; // shadowed by subclass

            String name = field.getName();
            Class<?> fieldType = field.getType();
            Type genericType = field.getGenericType();
            // Mix-in metadata (issue #288): annotation reads scan the target
            // member first, then the same-named mix-in members; structural
            // reflection (handles, modifiers) stays on the raw member.
            java.lang.reflect.AnnotatedElement meta =
                    MixedElement.of(field, mixInMembersFor(mixin, name, fieldType));

            // Apply naming strategy
            String jsonName = namingStrategy.transform(name);

            // Check annotations: jjq-native first, then bridges
            boolean ignored = meta.isAnnotationPresent(JqIgnore.class);
            if (!ignored) {
                for (AnnotationBridge bridge : bridges) {
                    if (bridge.isIgnored(meta)) { ignored = true; break; }
                }
            }
            // Class-level ignore sets resolved on the MAPPED type (issue
            // #285 review — the per-element hooks cannot see subclass
            // annotations for superclass-declared fields): a name ignored
            // in BOTH directions of one bridge is fully excluded; a
            // one-direction residual rides the skip hooks below.
            boolean classSkipSer = false;
            boolean classSkipDeser = false;
            for (ClassLevelIgnore classLevel : classLevelIgnores) {
                boolean deserIgnored = classLevel.deser().contains(name);
                boolean serIgnored = classLevel.ser().contains(name);
                if (deserIgnored && serIgnored) {
                    ignored = true;
                    break;
                }
                if (serIgnored && !deserIgnored) classSkipSer = true;
                if (deserIgnored && !serIgnored) classSkipDeser = true;
            }
            // Any-getter-backed properties are suppressed entirely (issue #88.1).
            // Public fields use direct access (no getter method): the implied
            // property-name rule covers them; method getters match by identity.
            if (!ignored && anyGetter != null) {
                Method gm = Modifier.isPublic(mods) ? null : findGetterMethod(type, name, fieldType);
                if (isAnyGetterBacked(name, gm, anyGetter)) ignored = true;
            }
            if (!ignored && anyGetterField != null && field.equals(anyGetterField)) {
                ignored = true;
            }
            if (!ignored && anySetterField != null && field.equals(anySetterField)) {
                classSkipDeser = true;
            }
            String directFieldName;
            JqProgram program;
            JqField jqFieldAnnotation = meta.getAnnotation(JqField.class);
            JqName jqNameAnnotation = meta.getAnnotation(JqName.class);
            if (!ignored && jqFieldAnnotation != null && hasWireName(jqNameAnnotation)) {
                throw new JqMapperException("@JqName and @JqField conflict on '" + name
                        + "' of " + type.getName() + ": rename the key or query it, not both");
            }
            String[] aliases = !ignored ? resolveAliases(meta, bridges) : null;
            if (aliases != null && jqFieldAnnotation != null) {
                throw new JqMapperException("@JqAlias and @JqField conflict on '" + name
                        + "' of " + type.getName() + ": programs do not read keys");
            }
            if (!ignored && jqFieldAnnotation != null) {
                directFieldName = null;
                program = JqProgram.compile(jqFieldAnnotation.value());
                jsonName = name; // @JqField overrides naming strategy
            } else if (!ignored && hasWireName(jqNameAnnotation)) {
                // Explicit rename wins over naming strategy and bridges
                jsonName = jqNameAnnotation.value();
                directFieldName = jsonName;
                program = null;
            } else if (!ignored) {
                // Check bridges for field name override
                String bridgeName = resolveBridgeFieldName(meta, bridges);
                if (bridgeName != null) {
                    jsonName = bridgeName;
                }
                directFieldName = jsonName;
                program = null;
            } else {
                directFieldName = jsonName;
                program = null;
            }
            // Canonicalize for the JqObject identity fast path: same content,
            // shared instance with parsed docs and compiled programs
            jsonName = JqValues.internFieldName(jsonName);
            if (directFieldName != null) directFieldName = jsonName;

            // Resolve getter and setter using priority: public field → getter/setter → setAccessible
            MethodHandle getter = null;
            MethodHandle setter = null;
            boolean isPublic = Modifier.isPublic(mods);
            boolean hasCustomAccessor = false;

            if (isPublic && usePublicFields) {
                // Public field — direct access
                try {
                    MethodHandles.Lookup fieldLookup = lookupFor.apply(field.getDeclaringClass());
                    getter = fieldLookup.unreflectGetter(field);
                    if (!Modifier.isFinal(mods)) {
                        setter = fieldLookup.unreflectSetter(field);
                    }
                } catch (IllegalAccessException e) {
                    throw new JqMapperException("Cannot access public field " + name, e);
                }
            }

            // Explicitly annotated @JsonGetter / @JsonSetter matching this field
            if (!customAccessors.isEmpty()) {
                for (AnnotationBridge.CustomAccessor ca : customAccessors) {
                    if (!ca.propertyName().equals(name) && !ca.propertyName().equals(jsonName)) continue;
                    try {
                        ca.method().setAccessible(true);
                        MethodHandle mh = lookupFor.apply(ca.method().getDeclaringClass()).unreflect(ca.method());
                        if (ca.isGetter() && ca.method().getReturnType() != void.class) {
                            getter = mh;
                            hasCustomAccessor = true;
                            consumedCustomAccessors.add(ca.method());
                        } else if (!ca.isGetter() && ca.method().getParameterCount() == 1) {
                            setter = mh;
                            hasCustomAccessor = true;
                            consumedCustomAccessors.add(ca.method());
                        }
                    } catch (IllegalAccessException e) {
                        throw new JqMapperException("Cannot access custom accessor "
                                + ca.method().getName() + " on " + type.getName(), e);
                    }
                }
            }

            // Try getter/setter methods
            if (getter == null) {
                getter = findGetter(type, name, fieldType, lookup, useGetters, useIsGetters);
            }
            if (setter == null && !Modifier.isFinal(mods)) {
                setter = findSetter(type, name, fieldType, lookup);
            }

            // Bridge visibility strategy (e.g. JSON-B @JsonbVisibility):
            // decides per-field/per-method visibility instead of the default
            // modifier-based selection above. Unconfigured bridges return
            // null and leave the existing behavior untouched.
            boolean bridgeVisibilityPresent = false;
            boolean bridgeFieldVisible = false;
            boolean bridgeGetterVisible = false;
            boolean bridgeSetterVisible = false;
            boolean visibilitySkipSer = false;
            boolean visibilitySkipDeser = false;
            for (AnnotationBridge bridge : bridges) {
                Boolean verdict = bridge.resolveFieldVisibility(type, meta);
                if (verdict != null) {
                    bridgeFieldVisible = verdict;
                    bridgeVisibilityPresent = true;
                    break;
                }
            }
            if (bridgeVisibilityPresent) {
                Method strategyGetter = (useGetters || useIsGetters)
                        ? findDeclaredGetter(type, name, fieldType, useGetters, useIsGetters)
                        : null;
                Method strategySetter = findDeclaredSetter(type, name, fieldType);
                if (strategyGetter != null) {
                    for (AnnotationBridge bridge : bridges) {
                        Boolean verdict = bridge.resolveMethodVisibility(type, strategyGetter);
                        if (verdict != null) {
                            bridgeGetterVisible = verdict;
                            break;
                        }
                    }
                }
                if (strategySetter != null) {
                    for (AnnotationBridge bridge : bridges) {
                        Boolean verdict = bridge.resolveMethodVisibility(type, strategySetter);
                        if (verdict != null) {
                            bridgeSetterVisible = verdict;
                            break;
                        }
                    }
                }
                getter = null;
                setter = null;
                if (bridgeGetterVisible && strategyGetter != null) {
                    try {
                        getter = lookupFor.apply(strategyGetter.getDeclaringClass())
                                .unreflect(strategyGetter);
                    } catch (IllegalAccessException e) {
                        throw new JqMapperException("Cannot access getter for field '" + name
                                + "' on " + type.getName(), e);
                    }
                } else if (bridgeFieldVisible) {
                    try {
                        field.setAccessible(true);
                        getter = lookupFor.apply(field.getDeclaringClass()).unreflectGetter(field);
                    } catch (Exception e) {
                        throw new JqMapperException("Cannot access field '" + name + "' on "
                                + type.getName(), e);
                    }
                }
                if (bridgeSetterVisible && strategySetter != null) {
                    try {
                        setter = lookupFor.apply(strategySetter.getDeclaringClass())
                                .unreflect(strategySetter);
                    } catch (IllegalAccessException e) {
                        throw new JqMapperException("Cannot access setter for field '" + name
                                + "' on " + type.getName(), e);
                    }
                } else if (bridgeFieldVisible && !Modifier.isFinal(mods)) {
                    try {
                        field.setAccessible(true);
                        setter = lookupFor.apply(field.getDeclaringClass()).unreflectSetter(field);
                    } catch (Exception e) {
                        // Setter is optional — field may be read-only for serialization
                    }
                }
                if (getter == null) visibilitySkipSer = true;
                if (setter == null) visibilitySkipDeser = true;
                if (getter == null && setter == null) continue;
            }

            // Last resort: setAccessible on the field itself, unless Jackson
            // parity applies (issue #95.2): a non-public field with neither a
            // getter nor a setter method is not a property unless explicitly
            // named (@JqField, @JqName, or a bridge rename such as
            // @JsonProperty — including bare @JsonProperty, which returns the
            // field name as its "rename"). Setter-backed fields stay bound
            // (explicit field-visibility configs rely on them). The @JsonAutoDetect
            // fieldVisibility = ANY/NON_PRIVATE gate (issue #290)
            // opts all fields into detection regardless of accessors.
            // Per-field visibility check (issue #290 review, finding 2):
            // the bridge receives the field's modifiers so NON_PRIVATE
            // correctly rejects private while accepting package/protected.
            boolean fieldAutoDetected = false;
            for (AnnotationBridge bridge : bridges) {
                if (bridge.includeField(type, mods)) { fieldAutoDetected = true; break; }
            }
            // Explicit property annotation (bare @JsonProperty) without a
            // rename (issue #290 review, finding 1): opts the field in
            // without changing the wire name.
            boolean explicitlyAnnotated = false;
            for (AnnotationBridge bridge : bridges) {
                if (bridge.isExplicitProperty(meta)) { explicitlyAnnotated = true; break; }
            }
            // Raw-value serialization (issue #291): an explicit marker like
            // bare @JsonProperty, so it also opts an accessorless private
            // field past the gate.
            boolean rawValue = resolveRawValue(meta, bridges);
            // Unwrapped flattening (issue #291): the property's members join
            // the enclosing object with the configured affixes.
            io.hyperfoil.tools.jjq.mapper.spi.UnwrappedSpec unwrapped =
                    resolveUnwrapped(meta, bridges);
            // @JsonBackReference/@JsonManagedReference opt the field past
            // the gate (issue #291 review): a private reference field without
            // public accessors is a detectable, linkable property. Resolved
            // once on `meta` so mix-ins participate.
            String backRefName = null;
            String managedRefName = null;
            for (AnnotationBridge bridge : bridges) {
                if (backRefName == null) backRefName = bridge.resolveBackReferenceName(meta);
                if (managedRefName == null) managedRefName = bridge.resolveManagedReferenceName(meta);
                if (backRefName != null && managedRefName != null) break;
            }
            boolean fieldExplicit = jqFieldAnnotation != null || jqNameAnnotation != null
                    || resolveBridgeFieldName(meta, bridges) != null
                    || explicitlyAnnotated || rawValue || unwrapped != null
                    || backRefName != null || managedRefName != null;
            if (!(isPublic && usePublicFields) && !fieldAutoDetected && getter == null && setter == null
                    && !fieldExplicit) {
                continue;
            }
            boolean allowDirectFieldFallback = !bridgeVisibilityPresent
                    ? (usePublicFields || fieldAutoDetected || fieldExplicit)
                    : bridgeFieldVisible;
            if (getter == null && allowDirectFieldFallback) {
                try {
                    field.setAccessible(true);
                    getter = lookupFor.apply(field.getDeclaringClass()).unreflectGetter(field);
                } catch (Exception e) {
                    throw new JqMapperException("Cannot access field '" + name + "' on " + type.getName()
                            + ". Add a public getter, make the field public, or use --add-opens.", e);
                }
            }
            if (setter == null && !Modifier.isFinal(mods) && allowDirectFieldFallback) {
                try {
                    field.setAccessible(true);
                    setter = lookupFor.apply(field.getDeclaringClass()).unreflectSetter(field);
                } catch (Exception e) {
                    // Setter is optional — field may be read-only for serialization
                }
            }
            if (!usePublicFields && !hasCustomAccessor && !fieldExplicit && !fieldAutoDetected) {
                if (getter == null) visibilitySkipSer = true;
                if (setter == null) visibilitySkipDeser = true;
            }

            // Resolve field-level @JqInclude, then bridge inclusion
            JqInclude fieldInclude = meta.getAnnotation(JqInclude.class);
            JqInclude.Include inclusion = fieldInclude != null ? fieldInclude.value() : classInclusion;
            if (fieldInclude == null) {
                for (AnnotationBridge bridge : bridges) {
                    JqInclude.Include bridgeInclusion = bridge.resolveInclusion(meta);
                    if (bridgeInclusion != null) { inclusion = bridgeInclusion; break; }
                }
            }

            // View restriction (issue #297): native @JqView, then bridges.
            Class<?>[] views = !ignored ? resolveViews(meta, bridges) : null;
            // Role restriction (issue #296): @SecureField, then bridges.
            // Getters may carry the annotation instead of the field.
            String[] secureRoles = !ignored
                    ? resolveSecureRoles(meta, findGetterMethod(type, name, fieldType), bridges)
                    : null;

            // Resolve native @JqAdapter/@JqConverter first, then bridge converters
            ValueConverter<?> converter = resolveFieldConverter(meta, fieldType, genericType, type, name, bridges);

            // Directional exclusion: native @JqAccess first, then bridges.
            // Native wins (issue #113).
            JqAccess fieldAccess = meta.getAnnotation(JqAccess.class);
            boolean skipSer = classSkipSer || visibilitySkipSer
                    || (fieldAccess != null && fieldAccess.value() == JqAccess.Access.WRITE_ONLY);
            boolean skipDeser = classSkipDeser || visibilitySkipDeser
                    || (fieldAccess != null && fieldAccess.value() == JqAccess.Access.READ_ONLY);
            for (AnnotationBridge bridge : bridges) {
                if (!skipSer && bridge.skipOnSerialize(meta)) skipSer = true;
                if (!skipDeser && bridge.skipOnDeserialize(meta)) skipDeser = true;
            }

            FieldMapping fm = new FieldMapping(name, jsonName, directFieldName, program,
                    fieldType, genericType, getter, setter, -1, ignored, inclusion, converter, skipSer, skipDeser, aliases,
                    (ignored || converter != null) ? null : resolveFormatter(fieldType, meta,
                            "'" + name + "' of " + type.getName(), bridges,
                            effectiveDefaults.defaultTimeZone()),
                    ignored ? false : resolveShape(fieldType, meta,
                            "'" + name + "' of " + type.getName(), bridges),
                    rawValue, unwrapped, views, secureRoles, fieldDepth);
            fieldMappings.add(fm);
            // Back-refs link after construction; a final (setterless) field
            // cannot receive the parent, so it stays an ordinary skipped field.
            if (backRefName != null && !ignored && fm.hasSetter()) {
                if (backRefs == null) backRefs = new ArrayList<>();
                backRefs.add(fm);
            }
            if (managedRefName != null && !ignored) managedRefSeen = true;
            // Required markers collect here; program combinations are
            // validated after creator resolution below (mirrors forRecord).
            if (!ignored && TypeConverter.isRequired(meta, bridges)) {
                required.add(jsonName);
            }
        }
        }

        // Accessor-only properties (JSON-B: public getter/setter pairs with
        // no corresponding field). Activated by a bridge opt-in so existing
        // mapper semantics stay unchanged.
        boolean discoverAccessors = false;
        if (bridges != null) {
            for (AnnotationBridge bridge : bridges) {
                if (bridge.discoverAccessorProperties()) { discoverAccessors = true; break; }
            }
        }
        if (discoverAccessors) {
            java.util.Map<String, Method> getters = new java.util.LinkedHashMap<>();
            java.util.Map<String, Method> setters = new java.util.LinkedHashMap<>();
            for (Method m : type.getMethods()) {
                if (m.isSynthetic() || m.isBridge() || Modifier.isStatic(m.getModifiers())
                        || m.getDeclaringClass() == Object.class) continue;
                String mn = m.getName();
                if (mn.startsWith("get") && mn.length() > 3 && m.getParameterCount() == 0
                        && m.getReturnType() != void.class) {
                    String prop = decapitalizeBean(mn.substring(3));
                    getters.putIfAbsent(prop, m);
                } else if (mn.startsWith("is") && mn.length() > 2 && m.getParameterCount() == 0
                        && (m.getReturnType() == boolean.class || m.getReturnType() == Boolean.class)) {
                    String prop = decapitalizeBean(mn.substring(2));
                    getters.putIfAbsent(prop, m);
                } else if (mn.startsWith("set") && mn.length() > 3 && m.getParameterCount() == 1) {
                    String prop = decapitalizeBean(mn.substring(3));
                    setters.putIfAbsent(prop, m);
                }
            }
            java.util.Set<String> props = new java.util.LinkedHashSet<>(getters.keySet());
            props.addAll(setters.keySet());
            for (String prop : props) {
                if (allDeclaredFieldNames.contains(prop)) continue;
                boolean exists = false;
                for (FieldMapping existing : fieldMappings) {
                    if (existing.name().equals(prop)) { exists = true; break; }
                }
                if (exists) continue;
                Method getterM = getters.get(prop);
                Method setterM = setters.get(prop);
                if (getterM != null) {
                    Boolean verdict = null;
                    for (AnnotationBridge bridge : bridges) {
                        verdict = bridge.resolveMethodVisibility(type, getterM);
                        if (verdict != null) break;
                    }
                    if (Boolean.FALSE.equals(verdict)) getterM = null;
                }
                if (setterM != null) {
                    Boolean verdict = null;
                    for (AnnotationBridge bridge : bridges) {
                        verdict = bridge.resolveMethodVisibility(type, setterM);
                        if (verdict != null) break;
                    }
                    if (Boolean.FALSE.equals(verdict)) setterM = null;
                }
                if (getterM == null && setterM == null) continue;
                Class<?> propType = getterM != null ? getterM.getReturnType()
                        : setterM.getParameterTypes()[0];
                Type genericType = getterM != null ? getterM.getGenericReturnType()
                        : setterM.getGenericParameterTypes()[0];
                if (getterM != null && setterM != null
                        && !setterM.getParameterTypes()[0].equals(propType)
                        && !boxedType(setterM.getParameterTypes()[0]).equals(boxedType(propType))) {
                    // Mismatched accessor pair: keep the getter's type and
                    // skip the incompatible setter instead of binding with
                    // mismatched signatures.
                    setterM = null;
                }
                AnnotatedElement meta;
                if (getterM != null && setterM != null) {
                    meta = MixedElement.of(getterM, List.of(setterM));
                } else {
                    meta = getterM != null ? getterM : setterM;
                }
                String jsonName = namingStrategy.transform(prop);
                String bridgeName = resolveBridgeFieldName(meta, bridges);
                if (bridgeName != null && !bridgeName.isEmpty()) jsonName = bridgeName;
                else if (namingStrategy == JqNaming.Strategy.IDENTITY) {
                    // Bridge-provided custom naming strategies report via
                    // resolveFieldName even without a transform enum.
                    String resolved = null;
                    for (AnnotationBridge bridge : bridges) {
                        resolved = bridge.resolveFieldName(meta);
                        if (resolved != null) break;
                    }
                    if (resolved != null) jsonName = resolved;
                }
                if (setterM != null) {
                    FieldMapping fm = createSyntheticAccessorMapping(type, prop, jsonName, propType,
                            genericType, getterM, setterM, meta, classInclusion, bridges, lookupFor,
                            effectiveDefaults);
                    if (fm != null) fieldMappings.add(fm);
                } else {
                    FieldMapping fm = createSyntheticAccessorMapping(type, prop, jsonName, propType,
                            genericType, getterM, null, meta, classInclusion, bridges, lookupFor,
                            effectiveDefaults);
                    if (fm != null) fieldMappings.add(fm);
                }
            }
        }

        // Standalone @JsonGetter / @JsonSetter properties not backed by a matching field
        if (!customAccessors.isEmpty()) {
            java.util.Map<String, Method> customGetters = new java.util.LinkedHashMap<>();
            java.util.Map<String, Method> customSetters = new java.util.LinkedHashMap<>();
            java.util.Map<String, Boolean> customExplicit = new java.util.HashMap<>();
            for (AnnotationBridge.CustomAccessor ca : customAccessors) {
                if (consumedCustomAccessors.contains(ca.method())) continue;
                String prop = ca.propertyName();
                if (ca.isGetter()) customGetters.putIfAbsent(prop, ca.method());
                else customSetters.putIfAbsent(prop, ca.method());
                if (ca.explicitName()) customExplicit.put(prop, Boolean.TRUE);
            }
            java.util.Set<String> customProps = new java.util.LinkedHashSet<>(customGetters.keySet());
            customProps.addAll(customSetters.keySet());
            for (String prop : customProps) {
                Method getterM = customGetters.get(prop);
                Method setterM = customSetters.get(prop);
                if (getterM == null && setterM == null) continue;
                Class<?> propType = getterM != null ? getterM.getReturnType()
                        : setterM.getParameterTypes()[0];
                Type genericType = getterM != null ? getterM.getGenericReturnType()
                        : setterM.getGenericParameterTypes()[0];
                if (getterM != null && setterM != null
                        && !setterM.getParameterTypes()[0].equals(propType)
                        && !boxedType(setterM.getParameterTypes()[0]).equals(boxedType(propType))) {
                    setterM = null;
                }
                AnnotatedElement meta = (getterM != null && setterM != null)
                        ? MixedElement.of(getterM, List.of(setterM))
                        : (getterM != null ? getterM : setterM);
                String jsonName = Boolean.TRUE.equals(customExplicit.get(prop))
                        ? prop : namingStrategy.transform(prop);
                FieldMapping fm = createSyntheticAccessorMapping(type, prop, jsonName, propType,
                        genericType, getterM, setterM, meta, classInclusion, bridges, lookupFor,
                        effectiveDefaults);
                if (fm != null) fieldMappings.add(fm);
            }
        }

        FieldMapping[] fields = fieldMappings.toArray(new FieldMapping[0]);
        // Serialization order (same rule as records; binding stays name-based).
        fields = orderFields(type, fields, bridges, effectiveDefaults.sortPropertiesAlphabetically());
        validateDuplicatePropertyNames(type, fields, bridges);

        // Builder binding takes over construction when configured (native
        // @JqBuilder or bridge pair); at most one construction strategy with
        // a creator, and a fallback setter path needs its no-arg constructor.
        BuilderSpec builder = BuilderSpec.resolve(type, fields, bridges);
        if (creator != null && builder != null) {
            throw new JqMapperException(type.getName()
                    + " declares both a creator and a builder: pick one construction strategy");
        }
        if (creator != null && !creator.delegating()) {
            // Property creators bind by parameter name: required follows the
            // params, and field markers apply only where the creator actually
            // binds that wire (anything else is a moot trap).
            java.util.Set<String> paramWires = new java.util.HashSet<>();
            for (FieldMapping param : creator.params()) paramWires.add(param.jsonName());
            for (String wire : required) {
                if (!paramWires.contains(wire)) {
                    throw new JqMapperException("@JqRequired on '" + wire + "' of "
                            + type.getName() + " is never bound: the @JqCreator creator"
                            + " binds other wires (mark the creator parameter instead)");
                }
            }
            required = creator.required();
        } else if (creator != null) {
            // Delegating creators bind whole scalars: any field marker is
            // never bound — fail fast instead of silently dropping it.
            if (!required.isEmpty()) {
                throw new JqMapperException("@JqRequired on '" + required.iterator().next()
                        + "' of " + type.getName() + " is never bound: the @JqCreator creator"
                        + " binds whole scalars (mark nothing — scalars are always present)");
            }
            required = Set.of();
        } else {
            // Canonical binding: programs cannot prove presence.
            for (FieldMapping field : fields) {
                if (!field.isIgnored() && field.usesProgram() && required.contains(field.jsonName())) {
                    throw new JqMapperException("@JqRequired on '" + field.name() + "' of "
                            + type.getName()
                            + ": required needs a direct lookup (@JqField programs cannot prove presence)");
                }
            }
        }

        // Build fast-path name→index map (same logic as records)
        boolean canUseFastPath = true;
        Map<String, Integer> nameMap = new HashMap<>(fields.length);
        for (int i = 0; i < fields.length; i++) {
            if (fields[i].isIgnored() || fields[i].usesProgram() || fields[i].skipDeserialize()) {
                canUseFastPath = false;
                break;
            }
            nameMap.put(fields[i].jsonName(), i);
            if (fields[i].aliases() != null) {
                for (String alias : fields[i].aliases()) nameMap.putIfAbsent(alias, i);
            }
        }

        // Creator params inherit @JqUnwrapped markers placed on the fields
        // (Jackson style) before binding is derived (review).
        if (creator != null && !creator.delegating()) {
            FieldMapping[] mergedParams = mergeUnwrappedMetadata(creator.params(), fields);
            FieldMapping[] viewMerged = mergeViewMetadata(mergedParams, fields);
            if (viewMerged != creator.params()) {
                creator = new CreatorSpec(creator.spreader(), viewMerged, false,
                        creator.label(), creator.required());
            }
        }
        // Known keys for the strict scan: property fields plus creator
        // params (a creator-only name still binds, so it must not fail).
        FieldMapping[] deser;
        if (creator != null && !creator.delegating()) {
            deser = new FieldMapping[creator.params().length + fields.length];
            System.arraycopy(creator.params(), 0, deser, 0, creator.params().length);
            System.arraycopy(fields, 0, deser, creator.params().length, fields.length);
        } else {
            deser = fields;
        }

        if (polySer != null) {
            for (FieldMapping field : deser) {
                if (field.isIgnored()) continue;
                for (PolySerInfo.Entry entry : polySer.entries()) {
                    if (field.jsonName().equals(entry.discriminator())) {
                        throw new JqMapperException("Field '" + field.jsonName() + "' of " + type.getName()
                                + " collides with the polymorphic discriminator '"
                                + entry.discriminator() + "': rename the field");
                    }
                }
            }
        }

        return new ClassMapping<>(type, fields, ctor, null,
                canUseFastPath ? nameMap : null, canUseFastPath,
                resolveAnyHandlers(type, fields, anyMethods[0], anyMethods[1], anySetterField,
                        anyGetterField, classIgnored, lookupFor), polySer,
                creator, deser, builder, required, IdInfo.resolve(type, bridges), classIgnored, bridges,
                mixin != null && bridges.stream().anyMatch(b -> b.ignoresUnknownProperties(mixin)),
                resolveValueAccessor(type, bridges, lookup),
                backRefs != null ? backRefs.toArray(new FieldMapping[0])
                        : new FieldMapping[0],
                managedRefSeen);
    }

    /** True when a serialized property flattens into the enclosing object. */
    private static boolean hasUnwrappedSer(FieldMapping[] fields) {
        for (FieldMapping field : fields) {
            if (field.unwrapped() != null && !field.isIgnored() && !field.skipSerialize()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Propagate @JqUnwrapped from the property field/component to a
     * same-wired creator parameter (Jackson places the annotation on the
     * member; the parameter binds the gathered object — review finding 4).
     */
    private static FieldMapping[] mergeUnwrappedMetadata(FieldMapping[] deser,
            FieldMapping[] fields) {
        FieldMapping[] merged = null;
        for (int i = 0; i < deser.length; i++) {
            if (deser[i].unwrapped() != null) continue;
            for (FieldMapping field : fields) {
                if (field.unwrapped() != null
                        && field.jsonName().equals(deser[i].jsonName())) {
                    if (merged == null) merged = deser.clone();
                    merged[i] = merged[i].withUnwrapped(field.unwrapped());
                    break;
                }
            }
        }
        return merged != null ? merged : deser;
    }

    /**
     * Propagate view markers from the property field/component to a
     * same-wired creator parameter when the parameter has no explicit
     * {@code @JqView}/{@code @JsonView} of its own (issue #297 review).
     */
    private static FieldMapping[] mergeViewMetadata(FieldMapping[] deser,
            FieldMapping[] fields) {
        FieldMapping[] merged = null;
        for (int i = 0; i < deser.length; i++) {
            if (deser[i].views() != null) continue;
            for (FieldMapping field : fields) {
                Class<?>[] views = field.views();
                if (views != null && field.jsonName().equals(deser[i].jsonName())) {
                    if (merged == null) merged = deser.clone();
                    merged[i] = merged[i].withViews(views);
                    break;
                }
            }
        }
        return merged != null ? merged : deser;
    }

    /** True when a deserialized property flattens into the enclosing object. */
    private static boolean hasUnwrappedDeser(FieldMapping[] fields) {
        for (FieldMapping field : fields) {
            if (field.unwrapped() != null && !field.isIgnored() && !field.skipDeserialize()) {
                return true;
            }
        }
        return false;
    }

    /** Unwrapped flattening: native {@code @JqUnwrapped} first, then bridges. */
    private static io.hyperfoil.tools.jjq.mapper.spi.UnwrappedSpec resolveUnwrapped(
            AnnotatedElement meta, List<AnnotationBridge> bridges) {
        JqUnwrapped nativeUnwrapped = meta.getAnnotation(JqUnwrapped.class);
        if (nativeUnwrapped != null) {
            return nativeUnwrapped.enabled()
                    ? new io.hyperfoil.tools.jjq.mapper.spi.UnwrappedSpec(
                            nativeUnwrapped.prefix(), nativeUnwrapped.suffix())
                    : null;
        }
        for (AnnotationBridge bridge : bridges) {
            io.hyperfoil.tools.jjq.mapper.spi.UnwrappedSpec spec =
                    bridge.resolveUnwrapped(meta);
            if (spec != null) return spec;
        }
        return null;
    }

    /** View restriction: native {@code @JqView} first, then bridges. */
    private static Class<?>[] resolveViews(AnnotatedElement meta,
            List<AnnotationBridge> bridges) {
        JqView nativeView = meta.getAnnotation(JqView.class);
        if (nativeView != null) return nativeView.value();
        for (AnnotationBridge bridge : bridges) {
            Class<?>[] views = bridge.resolveViews(meta);
            if (views != null) return views;
        }
        return null;
    }

    /** Role restriction: {@code @SecureField} via bridges (issue #296). */
    private static String[] resolveSecureRoles(AnnotatedElement meta,
            AnnotatedElement accessor, List<AnnotationBridge> bridges) {
        for (AnnotationBridge bridge : bridges) {
            String[] roles = bridge.resolveSecureRoles(meta);
            if (roles == null && accessor != null) {
                roles = bridge.resolveSecureRoles(accessor);
            }
            if (roles != null) return roles;
        }
        return null;
    }

    /** Raw-value marker: native {@code @JqRawValue} first, then bridges. */
    private static boolean resolveRawValue(AnnotatedElement meta, List<AnnotationBridge> bridges) {
        if (meta.isAnnotationPresent(JqRawValue.class)) return true;
        for (AnnotationBridge bridge : bridges) {
            if (bridge.isRawValue(meta)) return true;
        }
        return false;
    }

    /** Find a getter method for a field: getFieldName() or isFieldName() for booleans. Returns the Method (unreflect at site). */
    private static Method findGetterMethod(Class<?> type, String fieldName, Class<?> fieldType) {
        String capitalized = Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
        String[] candidates = (fieldType == boolean.class || fieldType == Boolean.class)
                ? new String[]{"get" + capitalized, "is" + capitalized}
                : new String[]{"get" + capitalized};
        for (String methodName : candidates) {
            try {
                return type.getMethod(methodName);
            } catch (NoSuchMethodException ignored) {
                // try next candidate
            }
        }
        return null;
    }

    /** Find a getter method for a field: getFieldName() or isFieldName() for booleans. */
    private static MethodHandle findGetter(Class<?> type, String fieldName, Class<?> fieldType,
                                            MethodHandles.Lookup lookup,
                                            boolean useGet, boolean useIs) {
        String capitalized = Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
        java.util.List<String> candidates = new java.util.ArrayList<>(2);
        if (useGet) candidates.add("get" + capitalized);
        if (useIs && (fieldType == boolean.class || fieldType == Boolean.class)) {
            candidates.add("is" + capitalized);
        }
        for (String methodName : candidates) {
            try {
                return lookup.unreflect(type.getMethod(methodName));
            } catch (NoSuchMethodException | IllegalAccessException ignored) {
                // try next candidate
            }
        }
        return null;
    }

    /** Find a setter method: setFieldName(Type). */
    private static MethodHandle findSetter(Class<?> type, String fieldName, Class<?> fieldType,
                                            MethodHandles.Lookup lookup) {
        String methodName = "set" + Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
        try {
            Method m = type.getMethod(methodName, fieldType);
            return lookup.unreflect(m);
        } catch (NoSuchMethodException | IllegalAccessException ignored) {
            return null;
        }
    }

    /** Declared getter candidate anywhere on the hierarchy (for visibility strategies). */
    private static Method findDeclaredGetter(Class<?> type, String fieldName, Class<?> fieldType,
                                             boolean useGet, boolean useIs) {
        String capitalized = Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
        java.util.List<String> candidates = new java.util.ArrayList<>(2);
        if (useGet) candidates.add("get" + capitalized);
        if (useIs && (fieldType == boolean.class || fieldType == Boolean.class)) {
            candidates.add("is" + capitalized);
        }
        if (candidates.isEmpty()) return null;
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            for (Method method : level.getDeclaredMethods()) {
                if (method.isSynthetic() || method.isBridge()
                        || Modifier.isStatic(method.getModifiers())) continue;
                if (method.getParameterCount() == 0
                        && method.getReturnType() != void.class
                        && candidates.contains(method.getName())) {
                    return method;
                }
            }
        }
        return null;
    }

    /** Declared setter candidate anywhere on the hierarchy (for visibility strategies). */
    private static Method findDeclaredSetter(Class<?> type, String fieldName, Class<?> fieldType) {
        String methodName = "set" + Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
        Method fallback = null;
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            for (Method method : level.getDeclaredMethods()) {
                if (method.isSynthetic() || method.isBridge()
                        || Modifier.isStatic(method.getModifiers())) continue;
                if (method.getParameterCount() != 1 || !method.getName().equals(methodName)) continue;
                Class<?> param = method.getParameterTypes()[0];
                if (param.equals(fieldType)) return method;
                if (fallback == null) fallback = method;
            }
        }
        return fallback;
    }

    /**
     * Deserialize a JqValue into an instance of this class.
     *
     * <p>For records: uses positional canonical constructor with optional
     * forEach fast path when all fields are direct field names.</p>
     *
     * <p>For POJOs: creates instance via no-arg constructor, then sets
     * each field via setter method or direct field access.</p>
     */
    @SuppressWarnings("unchecked")
    @Override
    /**
     * Deserialize with object-identity support: repeated full objects
     * deduplicate, scalar ids resolve to bound instances. Types without
     * identity skip straight to the plain path (one predictable branch).
     */
    public T fromJqValue(JqValue value, JqMapper mapper) {
        if (mapper.isAcceptCaseInsensitiveProperties() && value instanceof JqObject obj) {
            value = renameCaseInsensitive(obj);
        }
        if (idInfo == null) return fromJqValuePlain(value, mapper);
        Object known = IdBindings.lookupDeser(value, idInfo, type.getSimpleName());
        if (known != null) return (T) known;
        T bound = fromJqValuePlain(value, mapper);
        IdBindings.registerDeser(value, idInfo, bound);
        return bound;
    }

    /** Lowercase wire-name/alias map for case-insensitive property matching. */
    private Map<String, String> caseInsensitiveNames() {
        Map<String, String> names = caseInsensitiveNames;
        if (names != null) return names;
        Map<String, String> built = new HashMap<>();
        // Known keys cover deser fields, aliases, creator params, ignored
        // names and exclude program/unwrapped names (#294 review).
        for (String name : knownKeys) {
            built.putIfAbsent(name.toLowerCase(java.util.Locale.ROOT), name);
        }
        if (idInfo != null) {
            built.putIfAbsent(idInfo.property().toLowerCase(java.util.Locale.ROOT),
                    idInfo.property());
        }
        caseInsensitiveNames = built;
        return built;
    }

    /** Rewrite incoming keys to their canonical wire names (#294). */
    private JqObject renameCaseInsensitive(JqObject obj) {
        Map<String, String> names = caseInsensitiveNames();
        JqObject.Builder builder = JqObject.builder(obj.size());
        for (int i = 0; i < obj.size(); i++) {
            String key = obj.keyAt(i);
            String canonical = names.get(key.toLowerCase(java.util.Locale.ROOT));
            // put (not putUnchecked): distinct spellings may collapse.
            builder.put(canonical != null ? canonical : key, obj.valueAt(i));
        }
        return builder.build();
    }

    private T fromJqValuePlain(JqValue value, JqMapper mapper) {
        // POJO path: no-arg constructor + setters. Empty non-record mappings
        // (all fields invisible, issue #95.2) also construct this way.
        if ((fields.length > 0 && fields[0].constructorIndex() < 0)
                || (fields.length == 0 && !type.isRecord())) {
            return fromJqValuePojo(value, mapper);
        }

        // Delegating creator takes over binding (Jackson parity): scalars
        // convert to the argument; objects are shape mismatches even when
        // they match the component shape (else creator validation would be
        // bypassable). Null stays lenient like the convert-level rule.
        // No path prepending: the whole document is the argument.
        if (creator != null && creator.delegating()) {
            if (value == null || value instanceof JqNull) return null;
            if (value instanceof JqObject) {
                throw TypeConverter.mismatch(JqValue.Type.OBJECT,
                        "object for " + type.getSimpleName(), value);
            }
            Object[] args = new Object[1];
            args[0] = creator.params()[0].convert(value, mapper);
            return invokeCreator(creator, args);
        }

        // Records and @JqMapped POJOs bind from objects (null stays lenient).
        // Scalar/array documents with only direct field lookups are shape mismatches;
        // @JqField programs may legitimately extract from any shape, so those stay lenient.
        if (value != null && !(value instanceof JqNull) && !(value instanceof JqObject) && allDirectFields()) {
            throw TypeConverter.mismatch(JqValue.Type.OBJECT, "object for " + type.getSimpleName(), value);
        }
        // Unwrapped gathering (issue #291): claim affixed keys before the
        // strict scan and per-field extraction.
        java.util.Map<FieldMapping, JqObject> unwrappedValues = null;
        Set<String> claimedKeys = null;
        if (unwrappedFields.length > 0 && value instanceof JqObject unwrappedSource) {
            claimedKeys = new HashSet<>();
            unwrappedValues = extractUnwrapped(unwrappedSource, claimedKeys, mapper);
        }

        // Record path: positional constructor (or property creator).
        // Fast path: single-pass iteration over the object's entries.
        if (useForEachFastPath && mapper.activeView() == null
                && !mapper.isFailOnNullForPrimitives()
                && value instanceof JqObject obj && obj.size() == deserFields.length) {
            Object[] args = forEachExtract(obj, mapper, deserFields);
            if (args != null) {
                TypeConverter.checkRequired(obj, requiredFor(mapper), type.getSimpleName());
                T created = invokeCreatorOrConstruct(args);
                applyAnySetter(created, obj, mapper, null);
                return created;
            }
            // Fall through to per-field extraction if names didn't match
        }

        // Opt-in strict: unknown keys fail (any-setter classes forward them
        // instead — checked inside). The fast path above only succeeds when
        // every key matched, so reaching here is the only fallthrough cost.
        if (mapper.isFailOnUnknownProperties() && !ignoresUnknown
                && value instanceof JqObject strictObj
                && (anyHandlers == null || anyHandlers.setter() == null)) {
            failOnUnknown(strictObj, claimedKeys);
        }
        // Required properties fail before extraction (no partial work).
        TypeConverter.checkRequired(value, requiredFor(mapper), type.getSimpleName());

        // Standard record path: per-field extraction via get() or JqProgram
        Class<?> view = mapper.activeView();
        boolean defaultViewInclusion = mapper.isDefaultViewInclusion();
        Object[] args = new Object[deserFields.length];
        for (int i = 0; i < deserFields.length; i++) {
            FieldMapping field = deserFields[i];
            if (view != null && !field.visibleFor(view, defaultViewInclusion)) {
                args[field.constructorIndex()] = defaultValue(field.type());
                continue;
            }
            try {
                JqValue extracted = extractField(field, value, unwrappedValues, mapper);
                args[field.constructorIndex()] = field.convert(extracted, mapper);
            } catch (JqMapperException e) {
                throw e.prependPath(field.jsonName());
            }
        }
        T created = invokeCreatorOrConstruct(args);
        applyAnySetter(created, value, mapper, claimedKeys);
        return created;
    }

    /**
     * Invoke the property creator (or the canonical constructor) with
     * extracted arguments. Creator-thrown failures wrap with the creator
     * kind; pass-through keeps paths built inside intact.
     */
    @SuppressWarnings("unchecked")
    private T invokeCreatorOrConstruct(Object[] args) {
        try {
            return (T) spreadConstructor.invoke(args);
        } catch (JqMapperException e) {
            // Creator bodies throw domain failures with their own paths;
            // canonical constructors keep the historical wrap.
            if (creator != null) throw e;
            throw new JqMapperException("Failed to construct " + type.getName(), e);
        } catch (Throwable e) {
            if (creator != null) {
                throw new JqMapperException("Failed to invoke " + creator.label()
                        + " for " + type.getName(), e);
            }
            throw new JqMapperException("Failed to construct " + type.getName(), e);
        }
    }

    /**
     * Invoke a delegating creator with its single converted argument.
     */
    @SuppressWarnings("unchecked")
    private T invokeCreator(CreatorSpec spec, Object[] args) {
        try {
            return (T) spec.spreader().invoke(args);
        } catch (JqMapperException e) {
            throw e;
        } catch (Throwable e) {
            throw new JqMapperException("Failed to invoke " + spec.label()
                    + " for " + type.getName(), e);
        }
    }

    @Override
    public IdInfo idInfo() {
        return idInfo;
    }

    /**
     * The bound field carrying the id property, for pre-registration before
     * child binding (true cycles terminate). Null when the id is not a bound
     * field — tree-based emission then applies (DAGs work, true cycles keep
     * today's termination).
     */
    private static FieldMapping idFieldFor(IdInfo idInfo, FieldMapping[] fields) {
        if (idInfo == null) return null;
        for (FieldMapping field : fields) {
            if (field.jsonName().equals(idInfo.property())) return field;
        }
        return null;
    }

    /**
     * Required wire names visible under the active view (issue #297): an
     * excluded required property must not fail binding.
     */
    private Set<String> requiredFor(JqMapper mapper) {
        Class<?> view = mapper.activeView();
        if (view == null) return required;
        boolean defaultViewInclusion = mapper.isDefaultViewInclusion();
        // Creator required names come from creator params only; an
        // unannotated same-wire field must not re-add an excluded param.
        FieldMapping[] source = creator != null && !creator.delegating()
                ? creator.params() : fields;
        Set<String> filtered = new HashSet<>();
        for (FieldMapping field : source) {
            if (field.visibleFor(view, defaultViewInclusion)
                    && required.contains(field.jsonName())) {
                filtered.add(field.jsonName());
            }
        }
        return filtered;
    }

    /** Java default for a constructor/creator slot excluded by a view. */
    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == char.class) return '\0';
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        return 0d;
    }

    /** True when every mapped field uses a direct name lookup (no @JqField programs). */
    private boolean allDirectFields() {
        for (FieldMapping field : fields) {
            if (!field.isIgnored() && field.usesProgram()) return false;
        }
        return true;
    }

    /**
     * Fail on the first unrecognized input key (opt-in strict mode).
     * Ignored properties never fail (Jackson parity); any-setter classes
     * never reach here (their unknowns are forwarded, not failed).
     */
    private void failOnUnknown(JqObject obj, Set<String> claimedKeys) {
        for (int i = 0; i < obj.size(); i++) {
            String key = obj.keyAt(i);
            if (claimedKeys != null && claimedKeys.contains(key)) continue;
            if (!knownKeys.contains(key)) {
                throw new JqMapperException("Unrecognized field \"" + key + "\" for "
                        + type.getSimpleName()).prependPath(key);
            }
        }
    }

    /**
     * Discover any-setter/any-getter methods (native annotations first, then bridges)
     * and unreflect them. Returns null when neither is present.
     */
    /**
     * Discover any-setter/any-getter methods (native annotations first, then bridges).
     * Returns {@code {setter, getter}} with nulls for absent methods.
     */
    private static Method[] resolveAnyMethods(Class<?> type, List<AnnotationBridge> bridges) {
        Method setterMethod = null;
        for (Method m : type.getMethods()) {
            if (m.isAnnotationPresent(JqAnySetter.class)) {
                validateAnySetter(m, type);
                setterMethod = m;
                break;
            }
        }
        if (setterMethod == null) {
            for (AnnotationBridge bridge : bridges) {
                Method m = bridge.resolveAnySetter(type);
                if (m != null) {
                    validateAnySetter(m, type);
                    setterMethod = m;
                    break;
                }
            }
        }
        Method getterMethod = null;
        for (Method m : type.getMethods()) {
            if (m.isAnnotationPresent(JqAnyGetter.class)) {
                validateAnyGetter(m, type);
                getterMethod = m;
                break;
            }
        }
        if (getterMethod == null) {
            for (AnnotationBridge bridge : bridges) {
                Method m = bridge.resolveAnyGetter(type);
                if (m != null) {
                    validateAnyGetter(m, type);
                    getterMethod = m;
                    break;
                }
            }
        }
        return new Method[]{setterMethod, getterMethod};
    }

    /**
     * True when a property is backed by the any-getter method (issue #88.1):
     * the resolved getter is the any-getter itself, or the field name matches
     * the any-getter's implied property (covers direct field access, which has
     * no getter method). Such properties are suppressed entirely (Jackson parity).
     */
    private static boolean isAnyGetterBacked(String fieldName, Method getterMethod, Method anyGetter) {
        if (anyGetter == null) return false;
        if (getterMethod != null && getterMethod.equals(anyGetter)) return true;
        String propName = anyGetterPropertyName(anyGetter.getName());
        return fieldName.equals(propName != null ? propName : anyGetter.getName());
    }

    /** Implied property name of an any-getter: strip get/is prefix, decapitalize. Null when no prefix. */
    private static String anyGetterPropertyName(String methodName) {
        String stripped = null;
        if (methodName.startsWith("get") && methodName.length() > 3) {
            stripped = methodName.substring(3);
        } else if (methodName.startsWith("is") && methodName.length() > 2) {
            stripped = methodName.substring(2);
        }
        if (stripped == null || stripped.isEmpty()) return null;
        return Character.toLowerCase(stripped.charAt(0)) + stripped.substring(1);
    }

    /**
     * Class-level ignore sets resolved on the MAPPED type per bridge
     * (issue #285 review): the deser set (also used for known-key and
     * any-setter suppression) and the ser set, kept per bridge so the
     * both-direction admission test reads one bridge's own pair.
     */
    private record ClassLevelIgnore(Set<String> deser, Set<String> ser) {}

    /**
     * Resolve the @JsonValue accessor for a POJO/record type (issue #290):
     * the first bridge providing one wins. Returns a MethodHandle for
     * 0-arg invocation on instances, or null for structural serialization.
     */
    private static MethodHandle resolveValueAccessor(Class<?> type,
            List<AnnotationBridge> bridges, MethodHandles.Lookup lookup) {
        for (AnnotationBridge bridge : bridges) {
            Method accessor = bridge.resolveJsonValueAccessor(type);
            if (accessor == null) continue;
            try {
                accessor.setAccessible(true);
                // Declaring-class lookup (issue #290 review, finding 5):
                // inherited private @JsonValue methods need private
                // access in the declaring class, not the subclass.
                MethodHandles.Lookup effective = accessor.getDeclaringClass() == type
                        ? lookup
                        : MethodHandles.privateLookupIn(
                                accessor.getDeclaringClass(), MethodHandles.lookup());
                return effective.unreflect(accessor);
            } catch (IllegalAccessException e) {
                throw new JqMapperException(
                        "Cannot access @JsonValue accessor " + accessor.getName()
                        + " on " + type.getName(), e);
            }
        }
        return null;
    }


    /** Invoke the @JsonValue accessor or throw. Shared by all ser routes. */
    private Object valueOf(T instance) {
        try {
            return valueAccessor.invoke(instance);
        } catch (Throwable t) {
            throw new JqMapperException(
                    "@JsonValue accessor failed on " + type.getName(), t);
        }
    }
    private static List<ClassLevelIgnore> resolveClassLevelIgnores(Class<?> type, Class<?> mixin,
            List<AnnotationBridge> bridges) {
        List<ClassLevelIgnore> perBridge = new ArrayList<>(bridges.size());
        for (AnnotationBridge bridge : bridges) {
            Set<String> deser = bridge.resolveIgnoredProperties(type);
            Set<String> ser = bridge.resolveIgnoredOnSerialize(type);
            if (mixin != null) {
                // Mix-in (issue #288): same-bridge vote with the mixed-in
                // annotations unioned in — the whole hierarchy annotates one
                // vote, preserving the both-direction intersection.
                deser = unionIgnores(deser, bridge.resolveIgnoredProperties(mixin));
                ser = unionIgnores(ser, bridge.resolveIgnoredOnSerialize(mixin));
            }
            if ((deser == null || deser.isEmpty()) && (ser == null || ser.isEmpty())) continue;
            perBridge.add(new ClassLevelIgnore(
                    deser == null ? Set.of() : deser, ser == null ? Set.of() : ser));
        }
        return perBridge;
    }

    /** Null-tolerant set union for mixed-in ignore sets. */
    private static Set<String> unionIgnores(Set<String> primary, Set<String> secondary) {
        if (secondary == null || secondary.isEmpty()) return primary;
        if (primary == null || primary.isEmpty()) return secondary;
        var out = new java.util.LinkedHashSet<>(primary);
        out.addAll(secondary);
        return java.util.Collections.unmodifiableSet(out);
    }

    /** Class-ignored union across target and mix-in (issue #288). */
    private static Set<String> mixedClassIgnored(Class<?> type, Class<?> mixin,
            List<AnnotationBridge> bridges) {
        Set<String> target = resolveClassIgnoredProperties(type, bridges);
        if (mixin == null) return target;
        Set<String> mixedIn = resolveClassIgnoredProperties(mixin, bridges);
        if (mixedIn.isEmpty() || target.containsAll(mixedIn)) return target;
        var out = new java.util.LinkedHashSet<>(target);
        out.addAll(mixedIn);
        return java.util.Collections.unmodifiableSet(out);
    }

    /**
     * Same-named mix-in members (issue #288, review-hardened): the mix-in's
     * field and conventional accessors that may carry metadata for the
     * target property, walking superclass chains AND interface closures
     * (interface mix-ins extend interface mix-ins; class mix-ins implement
     * them), accepting record-component-style accessors (a 0-arg method
     * named like the property), with {@code isX} restricted to
     * boolean/Boolean properties. Deterministic order: fields first, then
     * 0-arg reads, then setters — never the JVM's arbitrary
     * getDeclaredMethods order. Null when no mix-in is registered.
     */
    static List<java.lang.reflect.AnnotatedElement> mixInMembersFor(Class<?> mixin, String name,
            Class<?> fieldType) {
        if (mixin == null) return null;
        String cap = Character.toUpperCase(name.charAt(0)) + name.substring(1);
        // Every mix-in-adjacent class: superclass chain plus interface
        // closure, breadth-first from the declared mix-in.
        var levels = new java.util.LinkedHashSet<Class<?>>();
        for (Class<?> c = mixin; c != null && c != Object.class; c = c.getSuperclass()) {
            levels.add(c);
        }
        var interfaceQueue = new java.util.ArrayDeque<Class<?>>();
        java.util.Collections.addAll(interfaceQueue, mixin.getInterfaces());
        while (!interfaceQueue.isEmpty()) {
            Class<?> iface = interfaceQueue.poll();
            if (!levels.add(iface)) continue;
            java.util.Collections.addAll(interfaceQueue, iface.getInterfaces());
        }
        List<java.lang.reflect.AnnotatedElement> out = new ArrayList<>();
        var seen = new java.util.HashSet<java.lang.reflect.AnnotatedElement>();
        // Fields first: the highest-precedence mix-in carriers.
        for (Class<?> level : levels) {
            try {
                Field f = level.getDeclaredField(name);
                if (seen.add(f)) out.add(f);
            } catch (NoSuchFieldException e) {
                // no field at this level
            }
        }
        String getter = "get" + cap;
        String isGetter = "is" + cap;
        String setter = "set" + cap;
        boolean booleanish = fieldType == boolean.class || fieldType == Boolean.class;
        // Then 0-arg reads — including record-component-style name().
        for (Class<?> level : levels) {
            for (Method m : level.getDeclaredMethods()) {
                if (java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
                if (m.getParameterCount() != 0) continue;
                String mn = m.getName();
                if (mn.equals(getter) || mn.equals(name)
                        || (booleanish && mn.equals(isGetter))) {
                    if (seen.add(m)) out.add(m);
                }
            }
        }
        // Then setters, deterministically after reads.
        for (Class<?> level : levels) {
            for (Method m : level.getDeclaredMethods()) {
                if (java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
                if (m.getParameterCount() == 1 && m.getName().equals(setter)) {
                    if (seen.add(m)) out.add(m);
                }
            }
        }
        return out;
    }

    private static Set<String> resolveClassIgnoredProperties(Class<?> type, List<AnnotationBridge> bridges) {
        Set<String> merged = null;
        for (AnnotationBridge bridge : bridges) {
            Set<String> names = bridge.resolveIgnoredProperties(type);
            if (names != null && !names.isEmpty()) {
                if (merged == null) merged = new java.util.LinkedHashSet<>();
                merged.addAll(names);
            }
        }
        return merged != null ? merged : Set.of();
    }

    private static final MethodHandle PUT_ANY_FIELD_MH;
    static {
        try {
            PUT_ANY_FIELD_MH = MethodHandles.lookup().findStatic(ClassMapping.class, "putAnyField",
                    java.lang.invoke.MethodType.methodType(void.class, MethodHandle.class,
                            MethodHandle.class, String.class, Object.class, String.class, Object.class));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void putAnyField(MethodHandle mapGetter, MethodHandle mapSetter, String fieldName,
                                    Object instance, String key, Object value) throws Throwable {
        Map map = (Map) mapGetter.invoke(instance);
        if (map == null) {
            if (mapSetter == null) {
                throw new JqMapperException("Final any-setter map field '" + fieldName + "' is null");
            }
            map = new java.util.LinkedHashMap<>();
            mapSetter.invoke(instance, map);
        }
        map.put(key, value);
    }

    private static Field resolveAnySetterField(Class<?> type, List<AnnotationBridge> bridges) {
        for (AnnotationBridge bridge : bridges) {
            Field f = bridge.resolveAnySetterField(type);
            if (f != null) {
                if (Modifier.isStatic(f.getModifiers()) || !Map.class.isAssignableFrom(f.getType())) {
                    throw new JqMapperException("Any-setter field must be a non-static Map: "
                            + type.getName() + "#" + f.getName());
                }
                return f;
            }
        }
        return null;
    }

    private static Field resolveAnyGetterField(Class<?> type, List<AnnotationBridge> bridges) {
        for (AnnotationBridge bridge : bridges) {
            Field f = bridge.resolveAnyGetterField(type);
            if (f != null) {
                if (Modifier.isStatic(f.getModifiers())
                        || (!Map.class.isAssignableFrom(f.getType())
                            && !JqObject.class.isAssignableFrom(f.getType()))) {
                    throw new JqMapperException("Any-getter field must be a non-static Map or JqObject: "
                            + type.getName() + "#" + f.getName());
                }
                return f;
            }
        }
        return null;
    }

    private static AnyHandlers resolveAnyHandlers(Class<?> type, FieldMapping[] fields,
                                                  Method setterMethod, Method getterMethod,
                                                  Field setterField, Field getterField,
                                                  Set<String> classIgnored,
                                                  java.util.function.Function<Class<?>, MethodHandles.Lookup> lookupFor) {
        if (setterMethod == null && getterMethod == null
                && setterField == null && getterField == null) return null;
        MethodHandle setter = null;
        Class<?> setterValueClass = null;
        Type setterValueType = null;
        TypeConverter.Kind setterValueKind = null;
        java.util.Set<String> knownNames = null;
        if (setterMethod != null) {
            try {
                setterMethod.setAccessible(true);
                setter = lookupFor.apply(setterMethod.getDeclaringClass()).unreflect(setterMethod);
            } catch (IllegalAccessException e) {
                throw new JqMapperException("Cannot access any-setter " + setterMethod.getName()
                        + " on " + type.getName(), e);
            }
            setterValueClass = setterMethod.getParameterTypes()[1];
            setterValueType = setterMethod.getGenericParameterTypes()[1];
            setterValueKind = TypeConverter.resolveKind(setterValueClass, setterValueType);
        } else if (setterField != null) {
            try {
                setterField.setAccessible(true);
                MethodHandles.Lookup fieldLookup = lookupFor.apply(setterField.getDeclaringClass());
                MethodHandle mapGetter = fieldLookup.unreflectGetter(setterField);
                MethodHandle mapSetter = Modifier.isFinal(setterField.getModifiers())
                        ? null : fieldLookup.unreflectSetter(setterField);
                setter = MethodHandles.insertArguments(PUT_ANY_FIELD_MH, 0,
                        mapGetter, mapSetter, setterField.getName());
            } catch (IllegalAccessException e) {
                throw new JqMapperException("Cannot access any-setter field " + setterField.getName()
                        + " on " + type.getName(), e);
            }
            Type genericMap = setterField.getGenericType();
            if (genericMap instanceof java.lang.reflect.ParameterizedType pt
                    && pt.getActualTypeArguments().length == 2) {
                setterValueType = pt.getActualTypeArguments()[1];
                setterValueClass = TypeConverter.rawClass(setterValueType);
            } else {
                setterValueType = Object.class;
                setterValueClass = Object.class;
            }
            setterValueKind = TypeConverter.resolveKind(setterValueClass, setterValueType);
        }
        if (setter != null) {
            knownNames = new java.util.HashSet<>();
            for (FieldMapping field : fields) {
                if (field.usesProgram()) continue;
                knownNames.add(field.jsonName());
                if (field.aliases() != null) {
                    java.util.Collections.addAll(knownNames, field.aliases());
                }
            }
            knownNames.addAll(classIgnored);
        }
        MethodHandle getter = null;
        boolean getterReturnsMap = false;
        if (getterMethod != null) {
            try {
                getterMethod.setAccessible(true);
                getter = lookupFor.apply(getterMethod.getDeclaringClass()).unreflect(getterMethod);
            } catch (IllegalAccessException e) {
                throw new JqMapperException("Cannot access any-getter " + getterMethod.getName()
                        + " on " + type.getName(), e);
            }
            getterReturnsMap = Map.class.isAssignableFrom(getterMethod.getReturnType());
        } else if (getterField != null) {
            try {
                getterField.setAccessible(true);
                getter = lookupFor.apply(getterField.getDeclaringClass()).unreflectGetter(getterField);
            } catch (IllegalAccessException e) {
                throw new JqMapperException("Cannot access any-getter field " + getterField.getName()
                        + " on " + type.getName(), e);
            }
            getterReturnsMap = Map.class.isAssignableFrom(getterField.getType());
        }
        return new AnyHandlers(setter, setterValueClass, setterValueType, setterValueKind,
                getter, getterReturnsMap, knownNames);
    }

    /** Fail fast on malformed any-setter signatures (checked once at introspection). */
    private static void validateAnySetter(Method m, Class<?> type) {
        Class<?>[] params = m.getParameterTypes();
        if (Modifier.isStatic(m.getModifiers()) || params.length != 2 || params[0] != String.class
                || m.getReturnType() != void.class) {
            throw new JqMapperException("Any-setter must be a non-static void (String, T) method: "
                    + type.getName() + "#" + m.getName());
        }
    }

    /** Fail fast on malformed any-getter signatures (checked once at introspection). */
    private static void validateAnyGetter(Method m, Class<?> type) {
        if (Modifier.isStatic(m.getModifiers()) || m.getParameterCount() != 0) {
            throw new JqMapperException("Any-getter must be a non-static no-arg method: "
                    + type.getName() + "#" + m.getName());
        }
        Class<?> rt = m.getReturnType();
        if (!Map.class.isAssignableFrom(rt) && !JqObject.class.isAssignableFrom(rt)) {
            throw new JqMapperException("Any-getter must return Map<String, ?> or JqObject: "
                    + type.getName() + "#" + m.getName());
        }
    }

    /** Forward unknown input keys to the any-setter. No-op without one (zero-cost gate). */
    @SuppressWarnings("unchecked")
    private void applyAnySetter(T instance, JqValue value, JqMapper mapper,
            Set<String> skipKeys) {
        if (anyHandlers == null || anyHandlers.setter() == null || !(value instanceof JqObject obj)) return;
        // Generic any-setter value types resolve active bindings (issue
        // #283 reviews): a T-typed setter on a generic POJO binds the
        // parameterized target's argument. Resolved BEFORE the Object.class
        // fast path — an erased T arrives as Object.class and must not
        // short-circuit to the structural toJavaObject — and the kind/raw
        // class re-derive from the resolved type like FieldMapping does.
        Type resolvedValueType = TypeBindings.resolveActive(anyHandlers.setterValueType());
        boolean resolved = resolvedValueType != anyHandlers.setterValueType();
        Class<?> valClass = resolved
                ? TypeConverter.rawClass(resolvedValueType) : anyHandlers.setterValueClass();
        TypeConverter.Kind valKind = resolved
                ? TypeConverter.resolveKind(valClass, resolvedValueType)
                : anyHandlers.setterValueKind();
        for (int i = 0; i < obj.size(); i++) {
            String key = obj.keyAt(i);
            if (skipKeys != null && skipKeys.contains(key)) continue;
            // An unwrapped property has no key of its own: forward the
            // declaration name instead of swallowing it (review).
            if (anyHandlers.knownNames().contains(key)
                    && (unwrappedSelfNames == null || !unwrappedSelfNames.contains(key))) {
                continue;
            }
            JqValue v = obj.valueAt(i);
            Object converted;
            if (valClass == JqValue.class) {
                converted = v;
            } else if (valClass == Object.class) {
                converted = v.toJavaObject();
            } else {
                try {
                    converted = TypeConverter.convert(v, valKind, valClass, resolvedValueType, mapper);
                } catch (JqMapperException e) {
                    throw e.prependPath(key);
                }
            }
            try {
                anyHandlers.setter().invoke(instance, key, converted);
            } catch (Throwable e) {
                throw new JqMapperException("Failed to apply any-setter for key '" + key
                        + "' on " + type.getName(), e);
            }
        }
    }

    /** Emit any-getter entries after mapped fields. No-op without one (zero-cost gate). */
    private void emitAnyGetter(JqObject.Builder builder, T instance, JqMapper mapper) {
        if (anyHandlers == null || anyHandlers.getter() == null) return;
        Object extras;
        try {
            extras = anyHandlers.getter().invoke(instance);
        } catch (Throwable e) {
            throw new JqMapperException("Failed to apply any-getter on " + type.getName(), e);
        }
        if (extras instanceof JqObject jo) {
            jo.forEach(builder::put);
        } else if (extras instanceof Map<?, ?> map) {
            if (mapper.isOrderMapEntriesByKeys()) {
                for (TypeConverter.WireEntry entry : TypeConverter.sortedMapEntries(map, mapper)) {
                    builder.put(entry.key(), TypeConverter.toJqValue(entry.value(), mapper));
                }
            } else {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    // toJqValue passes JqValue through and maps null to JqNull
                    builder.put(TypeConverter.mapWireKey(entry.getKey(), mapper),
                            TypeConverter.toJqValue(entry.getValue(), mapper));
                }
            }
        }
    }

    /**
     * Resolved key-claim structure for one @JqUnwrapped property (issue
     * #291 review): the nested type's accepted wire names plus its own
     * nested unwrapped targets, so an unprefixed sibling never steals keys
     * that belong to another unwrapped property.
     */
    private static final class UnwrappedTarget {
        private static final UnwrappedTarget[] NONE = new UnwrappedTarget[0];

        final io.hyperfoil.tools.jjq.mapper.spi.UnwrappedSpec spec;
        /** Wire names bound directly; null = open (Map / any-setter). */
        final Set<String> known;
        final UnwrappedTarget[] nested;

        UnwrappedTarget(io.hyperfoil.tools.jjq.mapper.spi.UnwrappedSpec spec,
                Set<String> known, UnwrappedTarget[] nested) {
            this.spec = spec;
            this.known = known;
            this.nested = nested;
        }

        static UnwrappedTarget open(io.hyperfoil.tools.jjq.mapper.spi.UnwrappedSpec spec) {
            return new UnwrappedTarget(spec, null, NONE);
        }

        boolean open() { return known == null; }

        /**
         * True when a CLOSED target (this one or a nested one) declares the
         * key. Open targets answer false here, so a nested Map never steals
         * a key a later closed sibling owns (review finding 2a).
         */
        boolean acceptsClosed(String key) {
            if (known != null && known.contains(key)) return true;
            for (UnwrappedTarget target : nested) {
                if (!matches(key, target.spec)) continue;
                if (target.acceptsClosed(strip(key, target.spec))) return true;
            }
            return false;
        }

        /** True when this target or one of its nested targets is open for the key. */
        boolean acceptsOpen(String key) {
            for (UnwrappedTarget target : nested) {
                if (!matches(key, target.spec)) continue;
                if (target.open() || target.acceptsOpen(strip(key, target.spec))) return true;
            }
            return false;
        }

        static boolean matches(String key, io.hyperfoil.tools.jjq.mapper.spi.UnwrappedSpec spec) {
            int from = spec.prefix().length();
            int to = key.length() - spec.suffix().length();
            return to >= from && key.startsWith(spec.prefix()) && key.endsWith(spec.suffix());
        }

        static String strip(String key, io.hyperfoil.tools.jjq.mapper.spi.UnwrappedSpec spec) {
            return key.substring(spec.prefix().length(), key.length() - spec.suffix().length());
        }
    }

    /** Lazily resolve the key-claim structure (nested mappings are per-mapper). */
    private UnwrappedTarget[] unwrappedTargets(JqMapper mapper) {
        if (mapper.activeView() != null) {
            FieldMapping[] visible = visibleUnwrappedFields(mapper);
            UnwrappedTarget[] targets = new UnwrappedTarget[visible.length];
            for (int i = 0; i < visible.length; i++) {
                targets[i] = unwrappedTargetFor(visible[i], mapper, new HashSet<>());
            }
            return targets;
        }
        UnwrappedTarget[] targets = unwrappedTargets;
        if (targets != null) return targets;
        synchronized (this) {
            targets = unwrappedTargets;
            if (targets == null) {
                targets = new UnwrappedTarget[unwrappedFields.length];
                for (int i = 0; i < unwrappedFields.length; i++) {
                    targets[i] = unwrappedTargetFor(unwrappedFields[i], mapper, new HashSet<>());
                }
                unwrappedTargets = targets;
            }
            return targets;
        }
    }

    /** Unwrapped fields visible under the mapper's view and role filter. */
    private FieldMapping[] visibleUnwrappedFields(JqMapper mapper) {
        java.util.List<FieldMapping> visible = new java.util.ArrayList<>(unwrappedFields.length);
        for (FieldMapping field : unwrappedFields) {
            if (field.visibleFor(mapper)) visible.add(field);
        }
        return visible.toArray(new FieldMapping[0]);
    }

    /** Resolve one unwrapped property's claim structure, recursing through its own unwrapped fields. */
    private static UnwrappedTarget unwrappedTargetFor(FieldMapping field, JqMapper mapper,
            Set<Class<?>> visiting) {
        var spec = field.unwrapped();
        if (field.isGeneric() || field.hasCustomConverter()) {
            // Bounded type variables resolve per active binding, and field
            // converters own the whole wire shape: keys are not
            // introspectable (review finding 2c).
            return UnwrappedTarget.open(spec);
        }
        Class<?> raw = TypeConverter.rawClass(field.genericType());
        if (raw == Object.class || Map.class.isAssignableFrom(raw)
                || io.hyperfoil.tools.jjq.value.JqValue.class.isAssignableFrom(raw)) {
            return UnwrappedTarget.open(spec);
        }
        if (!visiting.add(raw)) {
            // Unwrapped cycle: open so keys are never silently dropped.
            return UnwrappedTarget.open(spec);
        }
        try {
            Mapping<?> mapping;
            try {
                mapping = mapper.getMapping(raw);
            } catch (JqMapperException e) {
                // No structural mapping (or invalid configuration): the
                // converter/creator owns the shape — open.
                return UnwrappedTarget.open(spec);
            }
            if (mapper.registeredConverter(raw) != null) {
                return UnwrappedTarget.open(spec);
            }
            if (mapping instanceof ClassMapping<?> cm) {
                if (cm.hasAnySetter()) return UnwrappedTarget.open(spec);
                for (FieldMapping f : cm.fields) {
                    if (!f.isIgnored() && f.usesProgram()) {
                        // @JqField programs read arbitrary keys: open.
                        return UnwrappedTarget.open(spec);
                    }
                }
                UnwrappedTarget[] nested = UnwrappedTarget.NONE;
                if (cm.unwrappedFields.length > 0) {
                    nested = new UnwrappedTarget[cm.unwrappedFields.length];
                    for (int i = 0; i < nested.length; i++) {
                        nested[i] = unwrappedTargetFor(cm.unwrappedFields[i], mapper, visiting);
                    }
                }
                return new UnwrappedTarget(spec, cm.knownKeys, nested);
            }
            if (mapping instanceof GeneratedMapping<?> gen) {
                Set<String> known = gen.knownWireNames();
                return new UnwrappedTarget(spec, known, UnwrappedTarget.NONE);
            }
            if (mapping instanceof PolyMapping<?> || mapping instanceof KeyPolyMapping<?>
                    || mapping instanceof ConverterMapping<?>) {
                // Polymorphic/converter wire forms accept arbitrary member
                // sets (review finding 2b).
                return UnwrappedTarget.open(spec);
            }
            // Arrays/primitives can never flatten; claim nothing so sibling
            // unwrapped properties keep their keys.
            return new UnwrappedTarget(spec, Set.of(), UnwrappedTarget.NONE);
        } finally {
            visiting.remove(raw);
        }
    }

    /**
     * Gather keys claimed by @JqUnwrapped fields (issue #291): enclosing
     * names always keep priority; a closed target claims a key only when the
     * stripped key is one of its wire names (recursively through its own
     * unwrapped fields); open targets (Map / any-setter / program fields)
     * share the leftovers. Every unwrapped field gets an entry — an empty
     * object when nothing matched — so deserialization always constructs
     * the nested value (Jackson parity).
     */
    private java.util.Map<FieldMapping, JqObject> extractUnwrapped(JqObject source,
            Set<String> claimed, JqMapper mapper) {
        UnwrappedTarget[] targets = unwrappedTargets(mapper);
        FieldMapping[] eligible = mapper.activeView() != null
                ? visibleUnwrappedFields(mapper) : unwrappedFields;
        var builders = new java.util.LinkedHashMap<FieldMapping, JqObject.Builder>();
        for (FieldMapping field : eligible) {
            builders.put(field, JqObject.builder());
        }
        for (int i = 0; i < source.size(); i++) {
            String key = source.keyAt(i);
            if (unwrappedReserved.contains(key)) continue;
            int match = -1;
            // Closed targets first: a key a declared nested property owns is
            // never stolen by an open sibling, even a deeply nested one
            // (review finding 2a).
            for (int t = 0; t < targets.length; t++) {
                UnwrappedTarget target = targets[t];
                if (UnwrappedTarget.matches(key, target.spec)
                        && target.acceptsClosed(UnwrappedTarget.strip(key, target.spec))) {
                    match = t;
                    break;
                }
            }
            if (match < 0) {
                for (int t = 0; t < targets.length; t++) {
                    UnwrappedTarget target = targets[t];
                    if (UnwrappedTarget.matches(key, target.spec)
                            && (target.open()
                                    || target.acceptsOpen(UnwrappedTarget.strip(key, target.spec)))) {
                        match = t;
                        break;
                    }
                }
            }
            if (match < 0) continue;
            var target = targets[match];
            builders.get(unwrappedFields[match]).putUnchecked(
                    UnwrappedTarget.strip(key, target.spec), source.valueAt(i));
            claimed.add(key);
        }
        var out = new java.util.LinkedHashMap<FieldMapping, JqObject>();
        for (var entry : builders.entrySet()) out.put(entry.getKey(), entry.getValue().build());
        return out;
    }

    /** Extraction for one field: gathered object for unwrapped, normal lookup otherwise. */
    private static JqValue extractField(FieldMapping field, JqValue value,
            java.util.Map<FieldMapping, JqObject> unwrappedValues, JqMapper mapper) {
        JqValue extracted;
        if (field.unwrapped() != null && !field.isIgnored() && !field.skipDeserialize()) {
            extracted = unwrappedValues == null ? emptyObject() : unwrappedValues.get(field);
        } else {
            extracted = field.extract(value);
        }
        if (mapper.isFailOnNullForPrimitives() && field.type().isPrimitive()
                && (extracted == null || extracted instanceof JqNull)
                && (field.usesProgram() || field.isPresent(value))) {
            // Explicit null only: absent keys still bind the primitive
            // default (Jackson FAIL_ON_NULL_FOR_PRIMITIVES).
            throw new JqMapperException("Cannot bind null to primitive field '"
                    + field.jsonName() + "'");
        }
        return extracted;
    }

    /** Empty object for unwrapped properties with no matching document keys. */
    private static JqObject emptyObject() {
        return JqObject.builder().build();
    }

    /**
     * Flatten one @JqUnwrapped property into the enclosing object: each
     * member key gains the configured prefix/suffix. Null writes nothing; a
     * property that does not render as an object is a mapping error.
     */
    private void appendUnwrapped(JqObject.Builder builder, FieldMapping field, Object value,
            JqMapper mapper) {
        if (value == null) return;
        // Field converters/formatters still own the nested wire form.
        JqValue nested = field.toJqValue(value, mapper);
        if (nested instanceof JqNull) return;
        if (!(nested instanceof JqObject object)) {
            throw new JqMapperException("@JqUnwrapped field '" + field.name() + "' of "
                    + type.getName() + " must serialize to a JSON object, got "
                    + nested.type().name().toLowerCase(java.util.Locale.ROOT));
        }
        var spec = field.unwrapped();
        object.forEach((key, entry) -> {
            String flattened = spec.prefix() + key + spec.suffix();
            // Enclosing properties win collisions; put() keeps the unique-key
            // invariant when two unwrapped properties collide (review).
            if (enclosingSerKeys != null && enclosingSerKeys.contains(flattened)) return;
            builder.put(flattened, entry);
        });
    }

    /**
     * Builder deserialization: instantiate the builder, invoke one binder
     * per bound property (absent keys keep builder defaults, explicit nulls
     * still write — same leniency as the setter path), then the terminal
     * build method. Chained binders thread the builder through; void binders
     * mutate in place.
     */
    @SuppressWarnings("unchecked")
    private T fromJqValueBuilder(JqValue value, JqMapper mapper,
            java.util.Map<FieldMapping, JqObject> unwrappedValues, Set<String> claimedKeys) {
        Object current;
        try {
            // Uniform shape: factories and constructors both answer Object
            // (one tiny argument-array per built object — cold path).
            current = builder.newBuilder().invokeWithArguments();
        } catch (Throwable e) {
            throw new JqMapperException("Failed to create builder for " + type.getName(), e);
        }
        Class<?> view = mapper.activeView();
        boolean defaultViewInclusion = mapper.isDefaultViewInclusion();
        for (int i = 0; i < fields.length; i++) {
            FieldMapping field = fields[i];
            if (field.isIgnored() || field.skipDeserialize()) continue;
            if (view != null && !field.visibleFor(view, defaultViewInclusion)) continue;
            if (builder.binders()[i] == null) continue;
            // Absent keys leave builder defaults in place (same leniency as
            // the setter path); @JqField programs keep write-always semantics.
            if (field.unwrapped() == null
                    && value != null && !field.usesProgram() && !field.isPresent(value)) continue;
            Object converted;
            try {
                JqValue extracted = extractField(field, value, unwrappedValues, mapper);
                converted = field.convert(extracted, mapper);
            } catch (JqMapperException e) {
                throw e.prependPath(field.jsonName());
            }
            try {
                if (builder.voidBinder()[i]) {
                    builder.binders()[i].invoke(current, converted);
                } else {
                    current = builder.binders()[i].invoke(current, converted);
                }
            } catch (JqMapperException e) {
                throw e.prependPath(field.jsonName());
            } catch (Throwable e) {
                throw new JqMapperException("Failed to invoke builder method for '"
                        + field.jsonName() + "' on " + type.getName(), e)
                        .prependPath(field.jsonName());
            }
        }
        try {
            T instance = (T) builder.build().invoke(current);
            applyAnySetter(instance, value, mapper, claimedKeys);
            return instance;
        } catch (JqMapperException e) {
            throw e;
        } catch (Throwable e) {
            throw new JqMapperException("Failed to invoke " + builder.label()
                    + " build method for " + type.getName(), e);
        }
    }

    /** POJO deserialization: no-arg constructor + setter calls. */
    @SuppressWarnings("unchecked")
    private T fromJqValuePojo(JqValue value, JqMapper mapper) {
        // Delegating creator takes over binding (Jackson parity): scalars
        // convert to the argument; objects mismatch even when setters could
        // bind them (else creator validation would be bypassable). Null stays
        // lenient. No path prepending: the whole document is the argument.
        if (creator != null && creator.delegating()) {
            if (value == null || value instanceof JqNull) return null;
            if (value instanceof JqObject) {
                throw TypeConverter.mismatch(JqValue.Type.OBJECT,
                        "object for " + type.getSimpleName(), value);
            }
            Object[] args = new Object[1];
            args[0] = creator.params()[0].convert(value, mapper);
            return invokeCreator(creator, args);
        }
        // Scalar/array documents with only direct field lookups are shape mismatches
        // (same rule as the record path above; @JqField programs stay lenient).
        if (value != null && !(value instanceof JqNull) && !(value instanceof JqObject) && allDirectFields()) {
            throw TypeConverter.mismatch(JqValue.Type.OBJECT, "object for " + type.getSimpleName(), value);
        }
        // Unwrapped gathering (issue #291): claim affixed keys before the
        // strict scan, creator binding and per-field extraction.
        java.util.Map<FieldMapping, JqObject> unwrappedValues = null;
        Set<String> claimedKeys = null;
        if (unwrappedFields.length > 0 && value instanceof JqObject unwrappedSource) {
            claimedKeys = new HashSet<>();
            unwrappedValues = extractUnwrapped(unwrappedSource, claimedKeys, mapper);
        }
        // Opt-in strict: unknown keys fail before binding (any-setter classes
        // forward them instead — checked inside).
        if (mapper.isFailOnUnknownProperties() && !ignoresUnknown
                && value instanceof JqObject strictObj
                && (anyHandlers == null || anyHandlers.setter() == null)) {
            failOnUnknown(strictObj, claimedKeys);
        }
        // Required properties fail before construction (no partial work).
        TypeConverter.checkRequired(value, requiredFor(mapper), type.getSimpleName());
        if (builder != null) {
            return fromJqValueBuilder(value, mapper, unwrappedValues, claimedKeys);
        }
        T instance;
        Set<String> creatorCovered = null;
        if (creator != null && !creator.delegating()) {
            // Property creator constructs; setters bind the rest.
            Class<?> view = mapper.activeView();
            boolean defaultViewInclusion = mapper.isDefaultViewInclusion();
            Object[] args = new Object[creator.params().length];
            for (int i = 0; i < creator.params().length; i++) {
                FieldMapping param = creator.params()[i];
                if (view != null && !param.visibleFor(view, defaultViewInclusion)) {
                    args[param.constructorIndex()] = defaultValue(param.type());
                    continue;
                }
                try {
                    JqValue extracted = extractField(param, value, unwrappedValues, mapper);
                    args[param.constructorIndex()] = param.convert(extracted, mapper);
                } catch (JqMapperException e) {
                    throw e.prependPath(param.jsonName());
                }
            }
            instance = invokeCreator(creator, args);
            creatorCovered = new java.util.HashSet<>();
            for (FieldMapping param : creator.params()) creatorCovered.add(param.jsonName());
        } else {
            if (constructor == null) {
                throw new JqMapperException("POJO " + type.getName() + " requires a no-arg constructor"
                        + " (or a @JqCreator/@JsonCreator creator, or a @JqBuilder builder)");
            }
            if (!publicNoArgConstructor && requirePublicConstruction) {
                throw new JqMapperException("POJO " + type.getName()
                        + " requires a public no-arg constructor");
            }
            try {
                instance = (T) constructor.invoke();
            } catch (Throwable e) {
                throw new JqMapperException("Failed to construct " + type.getName(), e);
            }
            if (idInfo != null) {
                // Register before field binding so nested back-references
                // (true cycles) resolve to this instance under construction.
                // The id was validated at entry; this only records.
                IdBindings.registerDeser(value, idInfo, instance);
            }
        }
        // Back-reference linking (issue #291): assign the nearest
        // enclosing parent to fields whose @JsonBackReference suppressed
        // both wire directions. Push this instance so nested children
        // can link back to it.
        // Back-ref linking: type-checked assignment only (#291 review).
        if (backRefFields.length > 0) {
            for (FieldMapping backRef : backRefFields) {
                Object parent = BackReferenceContext.findCompatible(backRef.type());
                if (parent != null) {
                    backRef.writeValue(instance, parent);
                }
            }
        }
        // Conditional push: only types with @JsonManagedReference fields
        // pay the ThreadLocal cost (review finding 5).
        if (hasManagedRefs) BackReferenceContext.push(instance);
        try {
            Class<?> view = mapper.activeView();
            boolean defaultViewInclusion = mapper.isDefaultViewInclusion();
            FieldMapping[] bindFields = bindDocumentOrder && value instanceof JqObject obj
                    ? orderFieldsByDocument(fields, obj, nameToIndex) : fields;
            for (FieldMapping field : bindFields) {
                if (field.isIgnored() || field.skipDeserialize() || !field.hasSetter()) continue;
                if (view != null && !field.visibleFor(view, defaultViewInclusion)) continue;
                // Creator-bound properties are already set (JSON parity: the
                // creator owns them, setters bind the rest).
                if (creatorCovered != null && creatorCovered.contains(field.jsonName())) continue;
            // Absent keys leave field initializers / constructor defaults in place
            // (Jackson-compatible). Only direct field lookups can prove absence;
            // @JqField program expressions keep write-always semantics.
            // Explicit nulls are still written. Absent means missing under every
            // accepted key (primary and aliases). Unwrapped properties are
            // always bound (the nested object exists even with no keys).
            if (field.unwrapped() == null
                    && value != null && !field.usesProgram() && !field.isPresent(value)) continue;
            Object converted;
            try {
                JqValue extracted = extractField(field, value, unwrappedValues, mapper);
                converted = field.convert(extracted, mapper);
            } catch (JqMapperException e) {
                throw e.prependPath(field.jsonName());
            }
            field.writeValue(instance, converted);
        }
        applyAnySetter(instance, value, mapper, claimedKeys);
        } finally {
            if (hasManagedRefs) BackReferenceContext.pop();
        }
        return instance;
    }

    /**
     * Merge a JSON object into an existing POJO instance (issue #294):
     * fields present in the document are bound, absent ones keep their
     * current values. Required markers are ignored (PATCH semantics);
     * unknown keys follow the mapper's strict/any-setter policy and
     * unwrapped properties are only touched when a matching key exists.
     * Records, builders and creators cannot write an existing instance
     * and fail fast.
     */
    @SuppressWarnings("unchecked")
    T updateFromJqValue(T instance, JqValue value, JqMapper mapper) {
        // Unsupported construction strategies fail fast before any document
        // inspection, so null PATCH documents behave consistently.
        if (type.isRecord() || builder != null || creator != null) {
            throw new JqMapperException("updateValue on " + type.getName()
                    + " is not supported: the type constructs through "
                    + (type.isRecord() ? "its canonical record constructor"
                            : builder != null ? "a builder" : "a creator"));
        }
        if (value == null || value instanceof JqNull) return null;
        if (!(value instanceof JqObject obj)) {
            throw TypeConverter.mismatch(JqValue.Type.OBJECT,
                    "object for " + type.getSimpleName(), value);
        }
        if (mapper.isAcceptCaseInsensitiveProperties()) {
            obj = renameCaseInsensitive(obj);
            value = obj;
        }
        if (idInfo != null) {
            // Register the existing instance before binding so nested
            // references resolve even when the PATCH omits the id.
            IdBindings.registerDeser(value, idInfo, instance);
            if (idField != null) {
                Object javaId = idField.readValue(instance);
                if (javaId != null) {
                    JqValue idValue = idField.toJqValue(javaId, mapper);
                    if (IdBindings.isScalarId(idValue)) {
                        idInfo.registerDeser(idValue, instance, IdentityScope.current());
                        idInfo.registerSer(instance, idValue, IdentityScope.current());
                    }
                }
            }
        }
        java.util.Map<FieldMapping, JqObject> unwrappedValues = null;
        Set<String> claimedKeys = null;
        if (unwrappedFields.length > 0) {
            claimedKeys = new HashSet<>();
            unwrappedValues = extractUnwrapped(obj, claimedKeys, mapper);
        }
        if (mapper.isFailOnUnknownProperties() && !ignoresUnknown
                && (anyHandlers == null || anyHandlers.setter() == null)) {
            failOnUnknown(obj, claimedKeys);
        }
        if (hasManagedRefs) BackReferenceContext.push(instance);
        try {
            Class<?> view = mapper.activeView();
            boolean defaultViewInclusion = mapper.isDefaultViewInclusion();
            for (FieldMapping field : fields) {
                if (field.isIgnored() || field.skipDeserialize() || !field.hasSetter()) continue;
                if (view != null && !field.visibleFor(view, defaultViewInclusion)) continue;
                Object converted;
                try {
                    JqValue extracted;
                    if (field.unwrapped() != null) {
                        JqObject gathered = unwrappedValues == null ? null : unwrappedValues.get(field);
                        // PATCH: no matching key keeps the existing nested value.
                        if (gathered == null || gathered.size() == 0) continue;
                        extracted = gathered;
                    } else {
                        if (!field.usesProgram() && !field.isPresent(value)) continue;
                        extracted = extractField(field, value, null, mapper);
                    }
                    converted = field.convert(extracted, mapper);
                } catch (JqMapperException e) {
                    throw e.prependPath(field.jsonName());
                }
                field.writeValue(instance, converted);
            }
            applyAnySetter(instance, value, mapper, claimedKeys);
        } finally {
            if (hasManagedRefs) BackReferenceContext.pop();
        }
        return instance;
    }

    /**
     * Serialize a Java object instance to a JqValue.
     */
    /**
     * Serialize with object-identity support: repeats render as the stored
     * id value. Types without identity skip straight to the tree.
     */
    @Override
    public JqValue toJqValue(T instance, JqMapper mapper) {
        if (emptyBean && mapper.isFailOnEmptyBeans()) {
            throw emptyBeanError();
        }
        if (valueAccessor != null) {
            Object value = valueOf(instance);
            if (value != instance) {
                return TypeConverter.toJqValue(value, mapper);
            }
            // Self-returning accessor: fall through to structural serialization.
        }
        if (idInfo == null) return toJqValueTree(instance, mapper);
        JqValue ref = IdBindings.lookupSer(instance, idInfo);
        if (ref != null) return ref;
        if (idField != null && idField.visibleFor(mapper)) {
            // Pre-register before child binding so true cycles terminate:
            // nested repeats hit the registration above instead of rebuilding.
            Object javaId = idField.readValue(instance);
            if (javaId != null) {
                JqValue idValue = idField.toJqValue(javaId, mapper);
                if (IdBindings.isScalarId(idValue)) {
                    idInfo.registerSer(instance, idValue, IdentityScope.current());
                }
            }
        }
        return IdBindings.registerSer(instance, idInfo, toJqValueTree(instance, mapper),
                type.getSimpleName());
    }

    private JqValue toJqValueTree(T instance, JqMapper mapper) {
        var builder = JqObject.builder(polySer != null ? fields.length + polySer.entries().size() : fields.length);
        if (polySer != null && polySer.discriminatorFirst()) {
            for (PolySerInfo.Entry entry : polySer.entries()) {
                builder.put(entry.discriminator(), JqString.of(entry.wireValue()));
            }
        }
        for (FieldMapping field : fields) {
            if (field.isIgnored() || field.skipSerialize()) continue;
            if (!field.visibleFor(mapper)) continue;
            Object value = field.readValue(instance);
            if (!field.shouldInclude(value)) continue;
            if (field.unwrapped() != null) {
                appendUnwrapped(builder, field, value, mapper);
                continue;
            }
            // putUnchecked: mapper jsonNames are unique per class by construction
            builder.putUnchecked(field.jsonName(), field.toJqValue(value, mapper));
        }
        // Extra catch-all entries after mapped fields (extras win on collision)
        emitAnyGetter(builder, instance, mapper);
        if (polySer != null && !polySer.discriminatorFirst()) {
            for (PolySerInfo.Entry entry : polySer.entries()) {
                builder.put(entry.discriminator(), JqString.of(entry.wireValue()));
            }
        }
        return builder.build();
    }

    // ------------------------------------------------------------------
    // Direct serialization (issue #228): see the field declarations above.
    // ------------------------------------------------------------------

    private boolean computeDirectSerializeEligible() {
        // Identity and polymorphism need scope/discriminator machinery; any-getter
        // entries append after mapped fields and win collisions — tree path only.
        // Bridge converters are handled per field in appendFieldJson* (custom
        // converter fallback / bridgeTypeConverterFor checks) rather than
        // disabling direct streaming for the whole class.
        return idInfo == null && polySer == null
                && (anyHandlers == null || anyHandlers.getter() == null)
                && !hasUnwrappedSer(fields);
    }

    /** True when a bridge supplies a whole-type converter for the type or its type arguments. */
    private static boolean hasBridgeConverter(Type type, Class<?> raw,
            List<AnnotationBridge> bridges) {
        if (raw == null || bridges == null || bridges.isEmpty()) return false;
        for (AnnotationBridge bridge : bridges) {
            if (bridge.resolveTypeConverter(raw) != null) return true;
            if (type != null && type != raw && bridge.resolveTypeConverter(type) != null) return true;
        }
        if (type instanceof java.lang.reflect.ParameterizedType pt) {
            for (Type arg : pt.getActualTypeArguments()) {
                Class<?> argClass = TypeConverter.rawClass(arg);
                if (hasBridgeConverter(arg, argClass, bridges)) return true;
            }
        } else if (raw.isArray()) {
            Class<?> component = raw.getComponentType();
            if (hasBridgeConverter(component, component, bridges)) return true;
        }
        return false;
    }

    private void appendFieldJsonBytes(ByteOutput out, JqMapper mapper, FieldMapping field, Object value) {
        if (field.isRawValue() && (value == null || value instanceof CharSequence)) {
            // Raw JSON fragment (issue #291): verbatim bytes, no quoting.
            // Empty content writes nothing after the key (Jackson parity).
            if (value == null) out.writeNull();
            else out.writeUTF8(value.toString());
            return;
        }
        if (field.hasSerializingCustomConverter() || (field.hasFormatter() && value != null)
                || field.isStringShaped() || field.conversionKind() == TypeConverter.Kind.ENUM
                || (mapper.hasRegisteredConverters()
                        && mapper.registeredConverter(field.type()) != null)
                || (field.isGeneric() && mapper.hasBridgeTypeConverters()
                        && mapper.bridgeTypeConverterFor(field.type()) != null)) {
            // Converter / formatter / shaped / enum wire machinery: the tree
            // path's per-value dispatch is the single source of truth.
            field.toJqValue(value, mapper).appendToBytes(out);
            return;
        }
        switch (field.conversionKind()) {
            case STRING -> JqValues.appendJsonString(out, (String) value);
            case BOOLEAN -> {
                if (value == null) out.writeNull();
                else if ((Boolean) value) out.writeTrue();
                else out.writeFalse();
            }
            case INT, SHORT, BYTE -> {
                if (value == null) out.writeNull();
                else if (value instanceof Integer v) out.writeInt(v);
                else out.writeInt(((Number) value).intValue());
            }
            case LONG -> {
                if (value == null) out.writeNull();
                else out.writeLong(((Number) value).longValue());
            }
            case DOUBLE -> {
                if (value == null) out.writeNull();
                else if (mapper.preserveFloatingDecimal()) out.writeJavaDouble(((Number) value).doubleValue());
                else out.writeDouble(((Number) value).doubleValue());
            }
            case FLOAT -> {
                if (value == null) out.writeNull();
                else if (mapper.preserveFloatingDecimal()) out.writeJavaFloat(((Number) value).floatValue());
                else out.writeDouble(((Number) value).doubleValue());
            }
            case INSTANT -> {
                if (value == null) out.writeNull();
                else if (mapper.isWriteDatesAsTimestamps()) field.toJqValue(value, mapper).appendToBytes(out);
                else out.writeInstant((java.time.Instant) value);
            }
            case LOCAL_DATE -> {
                if (value == null) out.writeNull();
                else if (mapper.isWriteDatesAsTimestamps()) field.toJqValue(value, mapper).appendToBytes(out);
                else out.writeLocalDate((java.time.LocalDate) value);
            }
            case LOCAL_TIME -> {
                if (value == null) out.writeNull();
                else if (mapper.isWriteDatesAsTimestamps()) field.toJqValue(value, mapper).appendToBytes(out);
                else out.writeLocalTime((java.time.LocalTime) value);
            }
            case LOCAL_DATE_TIME -> {
                if (value == null) out.writeNull();
                else if (mapper.isWriteDatesAsTimestamps()) field.toJqValue(value, mapper).appendToBytes(out);
                else out.writeLocalDateTime((java.time.LocalDateTime) value);
            }
            case OFFSET_DATE_TIME -> {
                if (value == null) out.writeNull();
                else if (mapper.isWriteDatesAsTimestamps()) field.toJqValue(value, mapper).appendToBytes(out);
                else out.writeOffsetDateTime((java.time.OffsetDateTime) value);
            }
            case ZONED_DATE_TIME -> {
                if (value == null) out.writeNull();
                else if (mapper.isWriteDatesAsTimestamps()) field.toJqValue(value, mapper).appendToBytes(out);
                else out.writeZonedDateTime((java.time.ZonedDateTime) value);
            }
            case YEAR, YEAR_MONTH, MONTH_DAY, OFFSET_TIME -> {
                if (value == null) out.writeNull();
                else if (mapper.isWriteDatesAsTimestamps()) {
                    field.toJqValue(value, mapper).appendToBytes(out);
                } else {
                    JqValues.appendJsonString(out, value.toString());
                }
            }
            case UUID -> out.writeUuid((java.util.UUID) value);
            case DURATION -> out.writeDuration((java.time.Duration) value);
            case PERIOD, ZONE_ID, ZONE_OFFSET,
                 URI, URL, CHAR -> {
                if (value == null) out.writeNull();
                else JqValues.appendJsonString(out, value.toString());
            }
            // Nested records and plain POJOs stream through the mapper's
            // mapping dispatch (recursing into the nested type's own direct
            // loop; non-mappable DEFAULT values route through TypeConverter).
            case RECORD, DEFAULT ->
                mapper.appendJsonBytes(value, out);
            case LIST, SET -> {
                if (value == null) out.writeNull();
                // Every Collection streams element-wise (issue #284 review:
                // queues/deques included, matching TypeConverter.toJqValue's
                // unified Collection check); non-Collection iterables reach
                // toJqValue's Iterable branch through the tree below.
                else if (value instanceof java.util.Collection<?> collection) {
                    mapper.appendJsonArrayBytes(collection, out);
                } else {
                    TypeConverter.toJqValue(value, mapper).appendToBytes(out);
                }
            }
            case MAP -> {
                if (value == null) out.writeNull();
                else mapper.appendJsonMapBytes((java.util.Map<?, ?>) value, out);
            }
            case OPTIONAL -> {
                if (value == null) out.writeNull();
                else {
                    var opt = (java.util.Optional<?>) value;
                    if (opt.isPresent()) mapper.appendJsonBytes(opt.get(), out);
                    else out.writeNull();
                }
            }
            case BIG_DECIMAL -> {
                if (value == null) out.writeNull();
                else if (mapper.hasBigDecimalOverride()) TypeConverter.toJqValue(value, mapper).appendToBytes(out);
                else if (mapper.preserveFloatingDecimal()) out.writeJavaBigDecimal((java.math.BigDecimal) value);
                else out.writeBigDecimal((java.math.BigDecimal) value);
            }
            case BIG_INTEGER -> {
                if (value == null) out.writeNull();
                else if (mapper.hasBigIntegerOverride()) TypeConverter.toJqValue(value, mapper).appendToBytes(out);
                else out.writeBigInteger((java.math.BigInteger) value);
            }
            case BYTE_ARRAY -> {
                if (value == null) out.writeNull();
                else if (mapper.hasByteArrayOverride()) field.toJqValue(value, mapper).appendToBytes(out);
                else out.writeBase64((byte[]) value);
            }
            case BYTE_BUFFER -> {
                if (value == null) out.writeNull();
                else if (mapper.hasByteBufferOverride()) field.toJqValue(value, mapper).appendToBytes(out);
                else out.writeBase64((java.nio.ByteBuffer) value);
            }
            case ARRAY ->
                TypeConverter.toJqValue(value, mapper).appendToBytes(out);
            default -> field.toJqValue(value, mapper).appendToBytes(out);
        }
    }

    private void appendFieldJson(StringBuilder sb, JqMapper mapper, FieldMapping field, Object value) {
        if (field.isRawValue() && (value == null || value instanceof CharSequence)) {
            // Raw JSON fragment (issue #291): verbatim characters, no quoting.
            if (value == null) sb.append("null");
            else sb.append(value);
            return;
        }
        if (field.hasSerializingCustomConverter() || (field.hasFormatter() && value != null)
                || field.isStringShaped() || field.conversionKind() == TypeConverter.Kind.ENUM
                || (mapper.hasRegisteredConverters()
                        && mapper.registeredConverter(field.type()) != null)
                || (field.isGeneric() && mapper.hasBridgeTypeConverters()
                        && mapper.bridgeTypeConverterFor(field.type()) != null)) {
            field.toJqValue(value, mapper).appendTo(sb);
            return;
        }
        switch (field.conversionKind()) {
            case STRING -> JqValues.appendJsonString(sb, (String) value);
            case BOOLEAN -> {
                if (value == null) sb.append("null");
                else sb.append((Boolean) value);
            }
            case INT, LONG, SHORT, BYTE -> {
                if (value == null) sb.append("null");
                else if (value instanceof Integer v) sb.append((int) v);
                else sb.append(((Number) value).longValue());
            }
            case DOUBLE -> {
                if (value == null) sb.append("null");
                else if (mapper.preserveFloatingDecimal()) JqValues.appendJavaDouble(sb, ((Number) value).doubleValue());
                else JqValues.appendJsonDouble(sb, ((Number) value).doubleValue());
            }
            case FLOAT -> {
                if (value == null) sb.append("null");
                else if (mapper.preserveFloatingDecimal()) JqValues.appendJavaFloat(sb, ((Number) value).floatValue());
                else JqValues.appendJsonDouble(sb, ((Number) value).doubleValue());
            }
            case INSTANT, LOCAL_DATE, LOCAL_TIME, LOCAL_DATE_TIME,
                 OFFSET_DATE_TIME, ZONED_DATE_TIME, YEAR, YEAR_MONTH,
                 MONTH_DAY, OFFSET_TIME -> {
                if (value == null) sb.append("null");
                else if (mapper.isWriteDatesAsTimestamps()) {
                    field.toJqValue(value, mapper).appendTo(sb);
                } else {
                    JqValues.appendJsonString(sb, value.toString());
                }
            }
            case UUID, DURATION, PERIOD, ZONE_ID, ZONE_OFFSET,
                 URI, URL, CHAR -> {
                if (value == null) sb.append("null");
                else JqValues.appendJsonString(sb, value.toString());
            }
            case RECORD, DEFAULT ->
                mapper.appendJson(value, sb);
            case LIST, SET -> {
                if (value == null) sb.append("null");
                else if (value instanceof java.util.Collection<?> collection) {
                    mapper.appendJsonArray(collection, sb);
                } else {
                    TypeConverter.toJqValue(value, mapper).appendTo(sb);
                }
            }
            case MAP -> {
                if (value == null) sb.append("null");
                else mapper.appendJsonMap((java.util.Map<?, ?>) value, sb);
            }
            case OPTIONAL -> {
                if (value == null) sb.append("null");
                else {
                    var opt = (java.util.Optional<?>) value;
                    if (opt.isPresent()) mapper.appendJson(opt.get(), sb);
                    else sb.append("null");
                }
            }
            case BIG_DECIMAL -> {
                if (value == null) sb.append("null");
                else if (mapper.hasBigDecimalOverride()) TypeConverter.toJqValue(value, mapper).appendTo(sb);
                else if (mapper.preserveFloatingDecimal()) sb.append(value.toString());
                else JqValues.appendJsonDecimal(sb, (java.math.BigDecimal) value);
            }
            case BIG_INTEGER -> {
                if (value == null) sb.append("null");
                else if (mapper.hasBigIntegerOverride()) TypeConverter.toJqValue(value, mapper).appendTo(sb);
                else sb.append(value.toString());
            }
            case ARRAY ->
                TypeConverter.toJqValue(value, mapper).appendTo(sb);
            default -> field.toJqValue(value, mapper).appendTo(sb);
        }
    }

    @Override
    public void appendJsonBytes(T instance, ByteOutput out, JqMapper mapper) {
        if (emptyBean && mapper.isFailOnEmptyBeans()) {
            throw emptyBeanError();
        }
        if (valueAccessor != null) {
            Object value = valueOf(instance);
            if (value != instance) {
                TypeConverter.toJqValue(value, mapper).appendToBytes(out);
                return;
            }
            // Self-returning: fall through to structural serialization.
        }
        if (!directSerializeEligible) {
            toJqValue(instance, mapper).appendToBytes(out);
            return;
        }
        if (keyBytesFused != null && mapper.activeView() == null
                && mapper.secureFieldFilter() == null) {
            // All fields ALWAYS-included: one fused constant per field.
            FieldMapping[] fs = serFields;
            int n = fs.length;
            for (int i = 0; i < n; i++) {
                out.writeBytes(keyBytesFused[i]);
                appendFieldJsonBytes(out, mapper, fs[i], fs[i].readValue(instance));
            }
            out.writeByte('}');
            return;
        }
        out.writeByte('{');
        boolean sep = false;
        boolean checkVisibility = mapper.activeView() != null || mapper.secureFieldFilter() != null;
        FieldMapping[] fs = serFields;
        byte[][] kb = keyBytes;
        for (int i = 0; i < fs.length; i++) {
            FieldMapping field = fs[i];
            if (checkVisibility && !field.visibleFor(mapper)) continue;
            Object value = field.readValue(instance);
            if (!field.shouldInclude(value)) continue;
            if (sep) out.writeByte(',');
            sep = true;
            out.writeBytes(kb[i]);
            appendFieldJsonBytes(out, mapper, field, value);
        }
        out.writeByte('}');
    }

    @Override
    public void appendJson(T instance, StringBuilder sb, JqMapper mapper) {
        if (emptyBean && mapper.isFailOnEmptyBeans()) {
            throw emptyBeanError();
        }
        if (valueAccessor != null) {
            Object value = valueOf(instance);
            if (value != instance) {
                TypeConverter.toJqValue(value, mapper).appendTo(sb);
                return;
            }
            // Self-returning: fall through to structural serialization.
        }
        if (!directSerializeEligible) {
            toJqValue(instance, mapper).appendTo(sb);
            return;
        }
        if (keyCharsFused != null && mapper.activeView() == null
                && mapper.secureFieldFilter() == null) {
            FieldMapping[] fs = serFields;
            int n = fs.length;
            for (int i = 0; i < n; i++) {
                sb.append(keyCharsFused[i]);
                appendFieldJson(sb, mapper, fs[i], fs[i].readValue(instance));
            }
            sb.append('}');
            return;
        }
        sb.append('{');
        boolean sep = false;
        boolean checkVisibility = mapper.activeView() != null || mapper.secureFieldFilter() != null;
        FieldMapping[] fs = serFields;
        String[] kc = keyChars;
        for (int i = 0; i < fs.length; i++) {
            FieldMapping field = fs[i];
            if (checkVisibility && !field.visibleFor(mapper)) continue;
            Object value = field.readValue(instance);
            if (!field.shouldInclude(value)) continue;
            if (sep) sb.append(',');
            sep = true;
            sb.append(kc[i]);
            appendFieldJson(sb, mapper, field, value);
        }
        sb.append('}');
    }

    /**
     * Single-pass extraction using indexed access over parallel arrays.
     * Returns the populated args array, or null if any key didn't match a field name.
     * Zero allocation beyond the args array itself — no Iterator, no Map.Entry, no AbstractSet.
     *
     * <p>Uses a positional-first heuristic: checks if the key at position i matches
     * the field at position i (common for in-order JSON). If yes, avoids the HashMap
     * lookup entirely. Falls back to HashMap for out-of-order keys.</p>
     */
    private Object[] forEachExtract(JqObject obj, JqMapper mapper, FieldMapping[] bound) {
        // Args align by constructor position, not array position: @JqOrder
        // may reorder fields for serialization while construction stays
        // canonical (identical when unordered — constructor positions always
        // densely cover 0..n-1 here, so the array is exactly sized).
        Object[] args = new Object[bound.length];
        int n = obj.size();
        for (int i = 0; i < n; i++) {
            String key = obj.keyAt(i);
            // Positional-first: if key matches the field at position i, use it directly.
            // String identity check first (interned keys), then equals fallback.
            int idx;
            if (key == bound[i].jsonName() || key.equals(bound[i].jsonName())) {
                idx = i;
            } else {
                Integer mapped = nameToIndex.get(key);
                if (mapped == null) return null; // unknown key — fall back to standard path
                idx = mapped;
            }
            args[bound[idx].constructorIndex()] = convertIndexed(bound[idx], obj.valueAt(i), mapper);
        }
        return args;
    }

    /** Convert one fast-path value, attributing failures to the matched field. */
    private static Object convertIndexed(FieldMapping field, JqValue extracted, JqMapper mapper) {
        try {
            return field.convert(extracted, mapper);
        } catch (JqMapperException e) {
            throw e.prependPath(field.jsonName());
        }
    }

    private static FieldMapping[] orderFieldsByDocument(FieldMapping[] fields, JqObject obj,
            Map<String, Integer> nameToIndex) {
        // Allocation-free fast path: when document keys already arrive in
        // field-index order, binding fields in declaration order visits the
        // present setters in the same sequence (absent fields are skipped).
        if (nameToIndex != null) {
            int last = -1;
            boolean ordered = true;
            for (int i = 0; i < obj.size(); i++) {
                Integer idx = nameToIndex.get(obj.keyAt(i));
                if (idx == null) continue; // unknown key: never bound
                if (idx <= last) {
                    ordered = false;
                    break;
                }
                last = idx;
            }
            if (ordered) return fields;
        }
        FieldMapping[] ordered = new FieldMapping[fields.length];
        boolean[] used = new boolean[fields.length];
        int count = 0;
        for (int i = 0; i < obj.size(); i++) {
            String key = obj.keyAt(i);
            for (int j = 0; j < fields.length; j++) {
                if (used[j]) continue;
                FieldMapping field = fields[j];
                if (!field.jsonName().equals(key)) {
                    String[] aliases = field.aliases();
                    boolean aliasHit = false;
                    if (aliases != null) {
                        for (String alias : aliases) {
                            if (alias.equals(key)) { aliasHit = true; break; }
                        }
                    }
                    if (!aliasHit) continue;
                }
                ordered[count++] = field;
                used[j] = true;
                break;
            }
        }
        for (int j = 0; j < fields.length; j++) {
            if (!used[j]) ordered[count++] = fields[j];
        }
        return ordered;
    }

    private static String decapitalizeBean(String name) {
        if (name.isEmpty()) return name;
        if (name.length() > 1 && Character.isUpperCase(name.charAt(0))
                && Character.isUpperCase(name.charAt(1))) return name;
        return Character.toLowerCase(name.charAt(0)) + name.substring(1);
    }

    private static Class<?> boxedType(Class<?> t) {
        if (!t.isPrimitive()) return t;
        if (t == boolean.class) return Boolean.class;
        if (t == byte.class) return Byte.class;
        if (t == short.class) return Short.class;
        if (t == int.class) return Integer.class;
        if (t == long.class) return Long.class;
        if (t == float.class) return Float.class;
        if (t == double.class) return Double.class;
        if (t == char.class) return Character.class;
        return t;
    }

    private static FieldMapping createSyntheticAccessorMapping(Class<?> type, String propName,
            String jsonName, Class<?> propType, java.lang.reflect.Type genericType,
            Method getterM, Method setterM, AnnotatedElement meta,
            JqInclude.Include classInclusion, List<AnnotationBridge> bridges,
            java.util.function.Function<Class<?>, MethodHandles.Lookup> lookupFor,
            MappingDefaults effectiveDefaults) {
        MethodHandle getter = null;
        MethodHandle setter = null;
        try {
            if (getterM != null) {
                getterM.setAccessible(true);
                getter = lookupFor.apply(getterM.getDeclaringClass()).unreflect(getterM);
            }
            if (setterM != null) {
                setterM.setAccessible(true);
                setter = lookupFor.apply(setterM.getDeclaringClass()).unreflect(setterM);
            }
        } catch (IllegalAccessException e) {
            throw new JqMapperException("Cannot access synthetic accessor property '"
                    + propName + "' on " + type.getName(), e);
        }
        boolean skipSer = getter == null;
        boolean skipDeser = setter == null;
        for (AnnotationBridge bridge : bridges) {
            if (bridge.skipOnSerialize(meta)) skipSer = true;
            if (bridge.skipOnDeserialize(meta)) skipDeser = true;
        }
        boolean ignored = false;
        for (AnnotationBridge bridge : bridges) {
            if (bridge.isIgnored(meta)) { ignored = true; break; }
        }
        JqInclude.Include inclusion = classInclusion;
        for (AnnotationBridge bridge : bridges) {
            JqInclude.Include bridgeInclusion = bridge.resolveInclusion(meta);
            if (bridgeInclusion != null) { inclusion = bridgeInclusion; break; }
        }
        ValueConverter<?> converter = resolveFieldConverter(meta, propType, genericType, type,
                propName, bridges);
        String[] aliases = resolveAliases(meta, bridges);
        Class<?>[] views = resolveViews(meta, bridges);
        String[] secureRoles = resolveSecureRoles(meta, getterM, bridges);
        String directName = JqValues.internFieldName(jsonName);
        int depth = 0;
        Class<?> declaring = getterM != null ? getterM.getDeclaringClass()
                : (setterM != null ? setterM.getDeclaringClass() : type);
        for (Class<?> c = type; c != null && c != declaring; c = c.getSuperclass()) depth++;
        return new FieldMapping(propName, directName, directName, null,
                propType, genericType, getter, setter, -1, ignored, inclusion, converter,
                skipSer, skipDeser, aliases,
                (ignored || converter != null) ? null
                        : resolveFormatter(propType, meta, "'" + propName + "' of " + type.getName(),
                                bridges, effectiveDefaults.defaultTimeZone()),
                ignored ? false : resolveShape(propType, meta, "'" + propName + "' of " + type.getName(),
                        bridges),
                false, null, views, secureRoles, depth);
    }

    private static void validateDuplicatePropertyNames(Class<?> type, FieldMapping[] fields,
            List<AnnotationBridge> bridges) {
        boolean reject = false;
        if (bridges != null) {
            for (AnnotationBridge bridge : bridges) {
                if (bridge.rejectDuplicatePropertyNames()) { reject = true; break; }
            }
        }
        if (!reject) return;
        java.util.Map<String, FieldMapping> seen = new java.util.HashMap<>();
        for (FieldMapping field : fields) {
            if (field.isIgnored()) continue;
            FieldMapping previous = seen.putIfAbsent(field.jsonName(), field);
            if (previous != null && previous != field) {
                throw new JqMapperException("Duplicate JSON property name '" + field.jsonName()
                        + "' on " + type.getName() + " (properties '"
                        + previous.name() + "' and '" + field.name() + "')");
            }
        }
    }

    private JqMapperException emptyBeanError() {
        return new JqMapperException("No serializable properties found for " + type.getName()
                + " (disable failOnEmptyBeans to serialize as {})");
    }

    /**
     * Order fields for serialization: explicit wire names first (in listed
     * order, unknown names fail fast), then the tail in declaration order
     * (or wire-name order when alphabetic). Returns the same array when no
     * order is configured. Deserialization is unaffected (name-based).
     */
    private static FieldMapping[] orderFields(Class<?> type, FieldMapping[] fields,
                                              List<AnnotationBridge> bridges,
                                              boolean defaultAlphabetic) {
        JqOrder.Spec spec = null;
        JqOrder nativeAnn = inheritedAnnotation(type, JqOrder.class);
        if (nativeAnn != null) {
            spec = new JqOrder.Spec(List.of(nativeAnn.value()), nativeAnn.alphabetic());
        } else {
            for (AnnotationBridge bridge : bridges) {
                spec = bridge.resolveOrder(type);
                if (spec != null) break;
            }
        }
        if (spec == null) {
            for (AnnotationBridge bridge : bridges) {
                java.util.Comparator<AnnotationBridge.PropertyOrderKey> cmp =
                        bridge.propertyOrder(type);
                if (cmp == null) continue;
                AnnotationBridge.PropertyOrderKey[] keys =
                        new AnnotationBridge.PropertyOrderKey[fields.length];
                Integer[] idx = new Integer[fields.length];
                for (int i = 0; i < fields.length; i++) {
                    keys[i] = new AnnotationBridge.PropertyOrderKey(
                            fields[i].name(), fields[i].jsonName(), fields[i].hierarchyDepth());
                    idx[i] = i;
                }
                java.util.Arrays.sort(idx, (a, b) -> {
                    int c = cmp.compare(keys[a], keys[b]);
                    return c != 0 ? c : Integer.compare(a, b);
                });
                FieldMapping[] sorted = new FieldMapping[fields.length];
                for (int i = 0; i < idx.length; i++) sorted[i] = fields[idx[i]];
                return sorted;
            }
            if (!defaultAlphabetic) return fields;
            FieldMapping[] sorted = fields.clone();
            java.util.Arrays.sort(sorted, (a, b) -> a.jsonName().compareTo(b.jsonName()));
            return sorted;
        }
        Set<String> known = new HashSet<>();
        for (FieldMapping field : fields) known.add(field.jsonName());
        for (String name : spec.explicit()) {
            if (!known.contains(name)) {
                throw new JqMapperException("@JqOrder on " + type.getName()
                        + ": unknown wire name '" + name + "'");
            }
        }
        Map<String, Integer> rank = new HashMap<>();
        for (int i = 0; i < spec.explicit().size(); i++) {
            rank.putIfAbsent(spec.explicit().get(i), i);
        }
        // Explicit @JqOrder(alphabetic = false) with no explicit list opts out
        // of mapper-wide sorting; an explicit list keeps its prefix order and
        // sorts any unlisted tail when either the annotation or mapper asks.
        boolean tailAlphabetic = spec.explicit().isEmpty()
                ? spec.alphabetic()
                : (spec.alphabetic() || defaultAlphabetic);
        FieldMapping[] sorted = fields.clone();
        java.util.Arrays.sort(sorted, (a, b) -> {
            Integer ra = rank.get(a.jsonName());
            Integer rb = rank.get(b.jsonName());
            if (ra != null && rb != null) return Integer.compare(ra, rb);
            if (ra != null) return -1;
            if (rb != null) return 1;
            if (tailAlphabetic) return a.jsonName().compareTo(b.jsonName());
            return 0;
        });
        return sorted;
    }

    /**
     * Resolve a custom string format for a date/time field (native
     * {@code @JqFormat} first, then bridges). Null when default ISO handling
     * applies. Fails fast on invalid patterns/zones and on non-temporal
     * targets (durations stay ISO, numbers keep their own rules) — except
     * bridged number/boolean patterns, which are moot (Jackson ignores
     * {@code DecimalFormat} patterns on serialization) and ignored.
     */
    private static java.time.format.DateTimeFormatter resolveFormatter(
            Class<?> fieldType, AnnotatedElement element, String fieldDesc,
            List<AnnotationBridge> bridges, java.time.ZoneId defaultTimeZone) {
        String pattern = null;
        String timezone = "";
        String locale = "";
        boolean fromNative = false;
        JqFormat nativeAnn = element.getAnnotation(JqFormat.class);
        if (nativeAnn != null && !nativeAnn.pattern().isEmpty()) {
            pattern = nativeAnn.pattern();
            timezone = nativeAnn.timezone();
            locale = nativeAnn.locale();
            fromNative = true;
        } else {
            for (AnnotationBridge bridge : bridges) {
                JqFormat.Spec spec = bridge.resolveFormat(element);
                if (spec != null && !spec.pattern().isEmpty()) {
                    pattern = spec.pattern();
                    timezone = spec.timezone();
                    locale = spec.locale();
                    break;
                }
            }
        }
        if (pattern == null) return null;
        if (fieldType == java.util.Optional.class) {
            throw new JqMapperException("@JqFormat on '" + fieldDesc
                    + "': not supported on Optional (bind the temporal type directly)");
        }
        if (!TypeConverter.isTemporalDate(fieldType)) {
            if (!fromNative && (TypeConverter.isNumberType(fieldType)
                    || TypeConverter.isBooleanType(fieldType))) {
                // Moot: Jackson ignores DecimalFormat patterns on numbers
                // and booleans (verified on databind 2.18) — deserialization
                // coerces through the normal scalar rules either way.
                return null;
            }
            throw new JqMapperException("@JqFormat on '" + fieldDesc
                    + "': patterns need a date/time type (Instant, LocalDate/Time/DateTime,"
                    + " OffsetDateTime, ZonedDateTime)");
        }
        try {
            return TypeConverter.formatterFor(pattern, timezone, locale, defaultTimeZone);
        } catch (IllegalArgumentException | java.time.DateTimeException e) {
            throw new JqMapperException("@JqFormat on '" + fieldDesc
                    + "': invalid pattern or zone (" + e.getMessage() + ")", e);
        }
    }

    /**
     * Whether a field serializes numbers/booleans quoted (string wire
     * shape): native {@code @JqFormat(shape)} first, then bridges. True
     * only for numbers and booleans with {@code STRING} — everything else
     * already renders as a string (no-op) or keeps the default form.
     * Deserialization needs no flag (quoted and bare forms bind alike).
     * Fails fast on explicit numeric wire requests with no numeric form
     * (booleans, date/time types, enums) and on shapes over
     * {@code Optional}.
     */
    private static boolean resolveShape(Class<?> fieldType, AnnotatedElement element,
                                        String fieldDesc, List<AnnotationBridge> bridges) {
        JqFormat.Shape shape = JqFormat.Shape.ANY;
        JqFormat nativeAnn = element.getAnnotation(JqFormat.class);
        if (nativeAnn != null && nativeAnn.shape() != JqFormat.Shape.ANY) {
            shape = nativeAnn.shape();
        } else {
            for (AnnotationBridge bridge : bridges) {
                JqFormat.Shape bridged = bridge.resolveShape(element);
                if (bridged != null && bridged != JqFormat.Shape.ANY) {
                    shape = bridged;
                    break;
                }
            }
        }
        if (shape == JqFormat.Shape.ANY) return false;
        if (fieldType == java.util.Optional.class) {
            throw new JqMapperException("@JqFormat on '" + fieldDesc
                    + "': shape " + shape + " is not supported on Optional"
                    + " (bind the inner type directly)");
        }
        if (shape == JqFormat.Shape.STRING) {
            return TypeConverter.isNumberType(fieldType) || TypeConverter.isBooleanType(fieldType);
        }
        // NUMBER is the default form: no-op on numbers, strings, and
        // characters; anything else has no numeric rendering.
        if (TypeConverter.isNumberType(fieldType) || fieldType == String.class
                || fieldType == char.class || fieldType == Character.class) {
            return false;
        }
        if (TypeConverter.isBooleanType(fieldType)) {
            throw new JqMapperException("@JqFormat on '" + fieldDesc
                    + "': shape NUMBER would render booleans as 0/1 —"
                    + " booleans stay booleans (jq wins on conflict)");
        }
        if (TypeConverter.isTemporalDate(fieldType)) {
            throw new JqMapperException("@JqFormat on '" + fieldDesc
                    + "': shape NUMBER would render timestamps —"
                    + " string forms only (epoch output is out of scope)");
        }
        if (fieldType.isEnum()) {
            throw new JqMapperException("@JqFormat on '" + fieldDesc
                    + "': shape NUMBER would render enum ordinals —"
                    + " enums serialize by name (ordinals are out of scope)");
        }
        // Containers, records, and POJOs have no numeric form either —
        // the marker is harmless, so it stays a no-op.
        return false;
    }

    /** Consult bridges for a field name override. Returns null if no bridge provides one. */
    private static String resolveBridgeFieldName(AnnotatedElement element, List<AnnotationBridge> bridges) {
        for (AnnotationBridge bridge : bridges) {
            String name = bridge.resolveFieldName(element);
            if (name != null) return name;
        }
        return null;
    }

    /**
     * Alternative accepted keys for a field (native {@code @JqAlias} first,
     * then bridges in order). Null when none are declared. Empty entries
     * are dropped; duplicates are harmless (first present wins either way).
     */
    private static String[] resolveAliases(AnnotatedElement element, List<AnnotationBridge> bridges) {
        List<String> aliases = null;
        JqAlias nativeAnn = element.getAnnotation(JqAlias.class);
        if (nativeAnn != null) {
            for (String alias : nativeAnn.value()) {
                if (!alias.isEmpty()) {
                    if (aliases == null) aliases = new ArrayList<>();
                    aliases.add(alias);
                }
            }
        }
        for (AnnotationBridge bridge : bridges) {
            for (String alias : bridge.resolveAliases(element)) {
                if (!alias.isEmpty()) {
                    if (aliases == null) aliases = new ArrayList<>();
                    aliases.add(alias);
                }
            }
        }
        return aliases == null ? null : aliases.toArray(new String[0]);
    }

    /** True when a @JqName carries a non-empty wire name (empty means "no rename"). */
    private static boolean hasWireName(JqName annotation) {
        return annotation != null && !annotation.value().isEmpty();
    }

    /**
     * Nearest annotation in the superclass chain (issue #290): Jackson
     * inherits class-level mapping annotations from superclasses. Does not
     * walk interfaces — Jackson's AnnotatedClass handles them too, but
     * abstract base classes are the common pattern; interface support can
     * follow when needed.
     */
    static <A extends java.lang.annotation.Annotation> A inheritedAnnotation(
            Class<?> type, Class<A> annotationType) {
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            A ann = level.getAnnotation(annotationType);
            if (ann != null) return ann;
        }
        return null;
    }

    /** Resolve explicit class-level @JqInclude, or null when unannotated. */
    private static JqInclude.Include resolveDeclaredInclusion(Class<?> type) {
        JqInclude classInclude = inheritedAnnotation(type, JqInclude.class);
        return classInclude != null ? classInclude.value() : null;
    }

    /** Resolve explicit class-level @JqNaming, or null when unannotated. */
    private static JqNaming.Strategy resolveDeclaredNaming(Class<?> type) {
        JqNaming naming = inheritedAnnotation(type, JqNaming.class);
        return naming != null ? naming.value() : null;
    }

    /** Instantiate a ValueConverter from a @JqConverter annotation. Returns null if no annotation. */
    private static ValueConverter<?> resolveConverter(JqConverter annotation) {
        if (annotation == null) return null;
        try {
            return annotation.value().getDeclaredConstructor().newInstance();
        } catch (Exception e) {
            throw new JqMapperException("Failed to instantiate converter: " + annotation.value().getName(), e);
        }
    }

    /**
     * Resolve a field converter: native {@code @JqAdapter}/{@code @JqConverter}
     * first, then bridge-provided adapters (JSON-B {@code @JsonbTypeAdapter})
     * and numeric formats (JSON-B {@code @JsonbNumberFormat}).
     */
    private static ValueConverter<?> resolveFieldConverter(AnnotatedElement meta, Class<?> fieldType,
            Class<?> mappedType, String fieldName, List<AnnotationBridge> bridges) {
        return resolveFieldConverter(meta, fieldType, null, mappedType, fieldName, bridges);
    }

    private static ValueConverter<?> resolveFieldConverter(AnnotatedElement meta, Class<?> fieldType,
            java.lang.reflect.Type genericType, Class<?> mappedType, String fieldName,
            List<AnnotationBridge> bridges) {
        ValueConverter<?> converter = resolveAdapter(meta, fieldType, mappedType, fieldName);
        if (converter == null) {
            converter = resolveConverter(meta.getAnnotation(JqConverter.class));
        }
        if (converter != null) return converter;
        for (AnnotationBridge bridge : bridges) {
            converter = bridge.resolveConverter(meta);
            if (converter != null) return converter;
        }
        boolean genericField = genericType instanceof java.lang.reflect.TypeVariable<?>
                || genericType instanceof java.lang.reflect.WildcardType;
        if (!genericField) {
            for (AnnotationBridge bridge : bridges) {
                converter = bridge.resolveTypeConverter(genericType != null ? genericType : fieldType);
                if (converter != null) return converter;
            }
        }
        for (AnnotationBridge bridge : bridges) {
            io.hyperfoil.tools.jjq.mapper.spi.NumberFormatSpec spec =
                    bridge.resolveNumberFormat(meta);
            if (spec == null) continue;
            if (!TypeConverter.isNumberType(fieldType)) {
                throw new JqMapperException("@JsonbNumberFormat on '" + fieldName
                        + "' of " + mappedType.getName() + ": patterns need a numeric type");
            }
            return new NumberFormatConverter(fieldType, spec.pattern(), spec.locale());
        }
        return resolveDeserializeAsConverter(meta, fieldType, genericType, bridges);
    }

    /**
     * Deserialize-only converter for bridge {@code @JsonDeserialize(as, contentAs)}
     * overrides. Serialization keeps normal runtime-type dispatch.
     */
    static ValueConverter<?> resolveDeserializeAsConverter(AnnotatedElement meta, Class<?> fieldType,
                                                           Type genericType, List<AnnotationBridge> bridges) {
        if (bridges == null || bridges.isEmpty()) return null;
        Class<?> deserAs = null;
        Class<?> contentAs = null;
        for (AnnotationBridge bridge : bridges) {
            if (deserAs == null) deserAs = bridge.resolveDeserializeAs(meta);
            if (contentAs == null) contentAs = bridge.resolveDeserializeContentAs(meta);
            if (deserAs != null && contentAs != null) break;
        }
        if (deserAs == null && contentAs == null) return null;

        Class<?> targetRaw = (deserAs != null && fieldType.isAssignableFrom(deserAs)) ? deserAs : fieldType;
        Type targetGeneric = genericType != null ? genericType : targetRaw;
        if (contentAs != null) {
            if (targetRaw.isArray()) {
                targetRaw = java.lang.reflect.Array.newInstance(contentAs, 0).getClass();
                targetGeneric = targetRaw;
            } else if (Map.class.isAssignableFrom(targetRaw)) {
                Type keyType = String.class;
                if (genericType instanceof java.lang.reflect.ParameterizedType pt
                        && pt.getActualTypeArguments().length == 2) {
                    keyType = pt.getActualTypeArguments()[0];
                }
                targetGeneric = new SyntheticParameterizedType(targetRaw, new Type[]{keyType, contentAs});
            } else if (java.util.Collection.class.isAssignableFrom(targetRaw)
                    || targetRaw == java.util.Optional.class
                    || targetRaw == java.util.concurrent.atomic.AtomicReference.class) {
                targetGeneric = new SyntheticParameterizedType(targetRaw, new Type[]{contentAs});
            }
        } else if (deserAs != null) {
            if (genericType instanceof java.lang.reflect.ParameterizedType pt
                    && targetRaw.getTypeParameters().length == pt.getActualTypeArguments().length) {
                targetGeneric = new SyntheticParameterizedType(targetRaw, pt.getActualTypeArguments());
            } else {
                targetGeneric = targetRaw;
            }
        }
        if (targetRaw == fieldType && targetGeneric.equals(genericType != null ? genericType : fieldType)) {
            return null;
        }
        final Class<?> finalRaw = targetRaw;
        final Type finalGeneric = targetGeneric;
        return new ValueConverter<Object>() {
            @Override
            public boolean supportsSerialization() {
                return false;
            }

            @Override
            public Object fromJqValue(JqValue value) {
                throw new UnsupportedOperationException("requires mapper");
            }

            @Override
            public Object fromJqValue(JqValue value, JqMapper mapper) {
                return TypeConverter.toJava(value, finalRaw, finalGeneric, mapper);
            }

            @Override
            public JqValue toJqValue(Object value) {
                throw new UnsupportedOperationException("deserialize-only");
            }
        };
    }

    private record SyntheticParameterizedType(Class<?> rawType, Type[] args)
            implements java.lang.reflect.ParameterizedType {
        @Override public Type[] getActualTypeArguments() { return args.clone(); }
        @Override public Type getRawType() { return rawType; }
        @Override public Type getOwnerType() { return rawType.getEnclosingClass(); }
    }

    /**
     * Build a {@code ValueConverter} from a {@code @JqAdapter} annotation by
     * resolving static policy methods on the field's declared type (issue
     * #120). Returns null when no annotation is present. Method handles are
     * resolved once here; binding invokes them without reflective lookup.
     *
     * @param element   the annotated record component or field
     * @param fieldType the declared field type (policy methods resolve against it)
     * @param mappedType the mapped record/class (for package-access rules and errors)
     * @param fieldName the field name (for errors)
     */
    private static ValueConverter<?> resolveAdapter(java.lang.reflect.AnnotatedElement element,
            Class<?> fieldType, Class<?> mappedType, String fieldName) {
        JqAdapter adapter = element.getAnnotation(JqAdapter.class);
        if (adapter == null) return null;
        String where = "'" + fieldName + "' of " + mappedType.getName();
        if (element.getAnnotation(JqConverter.class) != null) {
            throw new JqMapperException("@JqAdapter and @JqConverter conflict on " + where
                    + ": delegate statically or convert, not both");
        }
        if (adapter.from().isEmpty() || adapter.to().isEmpty()) {
            throw new JqMapperException("@JqAdapter on " + where
                    + " must name both from and to methods");
        }
        if (fieldType.isPrimitive() || fieldType.isInterface() || fieldType.isAnnotation()) {
            throw new JqMapperException("@JqAdapter on " + where
                    + " needs a reference-typed field of a concrete class, record, or enum"
                    + " (adapter methods resolve against " + fieldType.getName()
                    + "); use @JqConverter for other shapes");
        }
        String ownerPackage = fieldType.getPackageName();
        String mappedPackage = mappedType.getPackageName();
        boolean samePackage = ownerPackage.equals(mappedPackage);

        Method fromJq = null, fromString = null, toInstance = null, toStatic = null;
        for (Method m : fieldType.getDeclaredMethods()) {
            if (m.isSynthetic() || m.isBridge()) continue;
            if (m.getName().equals(adapter.from())
                    && Modifier.isStatic(m.getModifiers())
                    && m.getParameterCount() == 1
                    && m.getReturnType() != void.class) {
                Class<?> param = m.getParameterTypes()[0];
                if (param == JqValue.class && fromJq == null) fromJq = m;
                else if (param == String.class && fromString == null) fromString = m;
            }
            if (m.getName().equals(adapter.to())) {
                if (!Modifier.isStatic(m.getModifiers()) && m.getParameterCount() == 0
                        && m.getReturnType() != void.class && toInstance == null) {
                    toInstance = m;
                } else if (Modifier.isStatic(m.getModifiers()) && m.getParameterCount() == 1
                        && toStatic == null) {
                    toStatic = m;
                }
            }
        }
        if (fromJq == null && fromString == null) {
            throw new JqMapperException("@JqAdapter on " + where + ": no suitable static '"
                    + adapter.from() + "' on " + fieldType.getName()
                    + " (static (JqValue)->T or (String)->T)");
        }
        Method from = fromJq != null ? fromJq : fromString;
        boolean fromTakesString = fromJq == null;
        if (!boxed(fieldType).isAssignableFrom(boxed(from.getReturnType()))) {
            throw new JqMapperException("@JqAdapter on " + where + ": '" + adapter.from()
                    + "' returns " + from.getReturnType().getName()
                    + ", not assignable to " + fieldType.getName());
        }
        Method to = toInstance != null ? toInstance : toStatic;
        if (to == null) {
            throw new JqMapperException("@JqAdapter on " + where + ": no suitable '"
                    + adapter.to() + "' on " + fieldType.getName()
                    + " (instance ()->JqValue/String or static (T)->JqValue/String)");
        }
        boolean toIsStatic = to == toStatic;
        boolean toReturnsString;
        Class<?> toReturn = to.getReturnType();
        if (toReturn == String.class) {
            toReturnsString = true;
        } else if (JqValue.class.isAssignableFrom(toReturn)) {
            toReturnsString = false;
        } else {
            throw new JqMapperException("@JqAdapter on " + where + ": '" + adapter.to()
                    + "' must return JqValue or String, not " + toReturn.getName());
        }
        if (toIsStatic && !boxed(to.getParameterTypes()[0]).isAssignableFrom(boxed(fieldType))) {
            throw new JqMapperException("@JqAdapter on " + where + ": '" + adapter.to()
                    + "' takes " + to.getParameterTypes()[0].getName()
                    + ", not assignable from " + fieldType.getName());
        }
        for (Method m : new Method[]{from, to}) {
            if (!isAccessibleFrom(m.getModifiers(), samePackage)) {
                throw new JqMapperException("@JqAdapter on " + where + ": '" + m.getName()
                        + "' must be public"
                        + (samePackage ? "" : " (or non-private in " + mappedPackage + ")"));
            }
        }
        final MethodHandle fromHandle;
        final MethodHandle toHandle;
        try {
            MethodHandles.Lookup ownerLookup =
                    MethodHandles.privateLookupIn(fieldType, MethodHandles.lookup());
            fromHandle = ownerLookup.unreflect(from).asType(fromTakesString
                    ? java.lang.invoke.MethodType.methodType(Object.class, String.class)
                    : java.lang.invoke.MethodType.methodType(Object.class, JqValue.class));
            toHandle = ownerLookup.unreflect(to).asType(
                    java.lang.invoke.MethodType.methodType(Object.class, Object.class));
        } catch (IllegalAccessException | java.lang.invoke.WrongMethodTypeException e) {
            throw new JqMapperException("@JqAdapter on " + where + ": cannot access adapter methods", e);
        }
        final String fieldDesc = fieldType.getSimpleName();
        return new ValueConverter<Object>() {
            @Override
            @SuppressWarnings("unchecked")
            public Object fromJqValue(JqValue value) {
                if (value == null || value instanceof JqNull) return null;
                try {
                    if (fromTakesString) {
                        String text;
                        if (value instanceof JqString s) {
                            text = s.stringValue();
                        } else if (!value.isContainer()) {
                            text = value.asText();
                        } else {
                            throw TypeConverter.mismatch(JqValue.Type.STRING,
                                    "text for " + fieldDesc, value);
                        }
                        return fromHandle.invokeExact((String) text);
                    }
                    return fromHandle.invokeExact((JqValue) value);
                } catch (JqMapperException e) {
                    throw e;
                } catch (Throwable t) {
                    throw new JqMapperException("Failed to invoke adapter from method", t);
                }
            }

            @Override
            @SuppressWarnings("unchecked")
            public JqValue toJqValue(Object value) {
                if (value == null) return JqNull.NULL;
                try {
                    Object out = toHandle.invokeExact((Object) value);
                    if (out == null) return JqNull.NULL;
                    if (toReturnsString) return JqString.of((String) out);
                    return (JqValue) out;
                } catch (JqMapperException e) {
                    throw e;
                } catch (Throwable t) {
                    throw new JqMapperException("Failed to invoke adapter to method", t);
                }
            }
        };
    }

    /** Boxed equivalent (primitives map to wrappers, references pass through). */
    private static Class<?> boxed(Class<?> type) {
        if (!type.isPrimitive()) return type;
        if (type == boolean.class) return Boolean.class;
        if (type == byte.class) return Byte.class;
        if (type == short.class) return Short.class;
        if (type == int.class) return Integer.class;
        if (type == long.class) return Long.class;
        if (type == float.class) return Float.class;
        if (type == double.class) return Double.class;
        if (type == char.class) return Character.class;
        return type;
    }

    /** Public, or non-private within the same package. */
    private static boolean isAccessibleFrom(int modifiers, boolean samePackage) {
        if (Modifier.isPublic(modifiers)) return true;
        if (Modifier.isPrivate(modifiers)) return false;
        return samePackage;
    }

    Class<T> type() { return type; }
    FieldMapping[] fields() { return fields; }
}
