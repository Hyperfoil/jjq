package io.hyperfoil.tools.jjq.mapper;

import io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.CharOutput;
import io.hyperfoil.tools.jjq.value.JqDocument;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.JsonStreamReader;
import io.hyperfoil.tools.jjq.value.ParseOptions;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Zero-dependency data binding between {@link JqValue} and Java records.
 *
 * <p>Maps Java record components to jq queries — each field compiles to a
 * {@link io.hyperfoil.tools.jjq.JqProgram} that executes in ~3ns for simple
 * field access. Thread-safe: class metadata is cached and immutable.</p>
 *
 * <h2>Deserialization (JqValue to record)</h2>
 * <pre>{@code
 * record User(String name, int age) {}
 *
 * JqMapper mapper = JqMapper.create();
 * JqValue json = JqValues.parse("{\"name\":\"Alice\",\"age\":30}");
 * User user = mapper.fromJqValue(json, User.class);
 * // user.name() == "Alice", user.age() == 30
 * }</pre>
 *
 * <h2>Serialization (record to JqValue)</h2>
 * <pre>{@code
 * JqValue json = mapper.toJqValue(new User("Bob", 25));
 * // {"name":"Bob","age":25}
 * }</pre>
 *
 * <h2>Custom jq expressions</h2>
 * <pre>{@code
 * record PerfResult(
 *     @JqField(".autobench_workload.data[0].results") JqValue results,
 *     @JqField("[.pcp_time_series[] | .\"mem.util.used\"]") List<Double> memUsage,
 *     String user  // defaults to .user
 * ) {}
 *
 * PerfResult r = mapper.fromJqValue(uploadData, PerfResult.class);
 * }</pre>
 *
 * <h2>Nested records and collections</h2>
 * <pre>{@code
 * record Order(String id, List<Item> items) {}
 * record Item(String name, double price) {}
 *
 * Order order = mapper.fromJqValue(json, Order.class);
 * }</pre>
 *
 * <h2>Round-trip</h2>
 * <pre>{@code
 * User original = new User("Alice", 30);
 * JqValue json = mapper.toJqValue(original);
 * User restored = mapper.fromJqValue(json, User.class);
 * // original.equals(restored)
 * }</pre>
 *
 * @see JqField
 * @see JqIgnore
 */
public final class JqMapper {

    private final ConcurrentHashMap<Class<?>, LastHit> cache = new ConcurrentHashMap<>();
    // Two-entry memo for resolved mappings: repeated binds of one type
    // (record arrays, repeated config loads) skip the map lookup, and —
    // critically — parent/child alternation on nested records, which
    // thrashed the previous single slot on every lookup (measured 18% of
    // nested bind time in CHM.get). Each slot is one volatile read + ref
    // compare; hits never write. Misses demote once (B takes old A) and
    // deeper rotation falls through to the map, exactly as before. The
    // holder lives in the map, so misses publish without allocating; the
    // immutable holder publishes atomically, so races are benign (last
    // writer wins with an always-valid pair).
    private volatile LastHit lastHitA;
    private volatile LastHit lastHitB;

    /** Immutable (type, mapping) pair for {@link #lastHitA}. */
    private record LastHit(Class<?> type, Mapping<?> mapping) {}
    private final List<AnnotationBridge> bridges;
    private final boolean failOnUnknownProperties;
    /** WRAP_ROOT_VALUE: envelope every document writer output (issue #291). */
    private final boolean wrapRootValue;
    /** UNWRAP_ROOT_VALUE: require and strip the envelope on document readers. */
    private final boolean unwrapRootValue;
    /** INDENT_OUTPUT: document writers emit Jackson-style pretty JSON. */
    private final boolean prettyPrint;
    /** Strict-read parse options (null means {@link ParseOptions#defaults()}). */
    private final ParseOptions parseOptions;
    /** True when no custom strict options are configured (fast paths allowed). */
    private final boolean hasDefaultParseOptions;
    /**
     * True when direct readers, JqDocument and generated fast paths may run:
     * default strict options and no mapper-wide binding override that those
     * paths cannot express (issue #294).
     */
    private final boolean fastPathsAllowed;
    /**
     * True when reflective direct-read plans ({@link ReflectionDirectRead})
     * may run: independent of {@code generatedMappingsEnabled} and
     * serialization-only {@link MappingDefaults} overrides (such as JSON-B's
     * {@code NON_NULL} inclusion), since {@link ClassMapping} already bakes
     * effective naming strategies into its plan.
     */
    private final boolean reflectionDirectReadAllowed;
    private final boolean useRegisteredFastPaths;
    private final boolean directReadersAllowed;
    private final boolean acceptCaseInsensitiveProperties;
    private final boolean acceptCaseInsensitiveEnums;
    private final boolean readUnknownEnumValuesAsNull;
    private final boolean acceptSingleValueAsArray;
    private final boolean failOnNullForPrimitives;
    private final boolean orderMapEntriesByKeys;
    private final boolean writeDatesAsTimestamps;
    private final boolean failOnEmptyBeans;
    private final boolean generatedMappingsEnabled;
    private final boolean defaultViewInclusion;
    /** Active @JqView/@JsonView, or null for unfiltered mapping (#297). */
    private final Class<?> activeView;
    /** Root mapper for view-bound copies; null on the root itself. */
    private final JqMapper baseMapper;
    private final ConcurrentHashMap<Class<?>, JqMapper> viewMappers =
            new ConcurrentHashMap<>();
    /** Filtered copies keyed by filter identity and active view (issue #296). */
    private final ConcurrentHashMap<SecureKey, JqMapper> secureMappers =
            new ConcurrentHashMap<>();

    private record SecureKey(SecureFieldFilter filter, Class<?> view) {
    }
    private final MappingDefaults mappingDefaults;
    // Type-keyed global converters (issue #288): consulted before every
    // built-in kind and structural strategy on both binding directions.
    // Immutable after build; the has-converters flag below keeps the hot
    // conversion paths at one field read when no converter is registered.
    private final java.util.Map<Class<?>, ValueConverter<?>> registeredConverters;
    private final boolean hasRegisteredConverters;
    // Mix-in sources by target class (issue #288): metadata for classes
    // whose source you cannot annotate. Immutable after build.
    private final java.util.Map<Class<?>, Class<?>> mixins;
    private final boolean hasMixIns;
    /** Generated mappings registered on the builder, before poly/id wrapping. */
    private final List<GeneratedMapping<?>> registeredMappings;
    /** Pre-registered polymorphic families, retained for {@link #toBuilder()}. */
    private final java.util.Map<Class<?>, PolyConfig> polyFamilies;
    private final java.util.Map<Class<?>, KeyPolyConfig> keyFamilies;
    /** Serialization field filter, or null for unfiltered output (issue #296). */
    private final SecureFieldFilter secureFieldFilter;
    /** Cached bridge-declared whole-type converters (absent marker included). */
    private final ConcurrentHashMap<Class<?>, Object> bridgedTypeConverters =
            new ConcurrentHashMap<>();
    /** Type-argument-aware bridge converters for parameterized declared types. */
    private final ConcurrentHashMap<java.lang.reflect.Type, Object> bridgedParameterizedTypeConverters =
            new ConcurrentHashMap<>();
    /** Structural mappings used when a one-sided bridge converter declines a direction. */
    private final ConcurrentHashMap<Class<?>, Mapping<?>> unbridgedMappings =
            new ConcurrentHashMap<>();
    private final boolean hasBridgeTypeConverters;
    private final boolean bridgeConvertsBuiltinTypes;
    private final boolean preserveFloatingDecimal;
    private final boolean detectCircularReferences;
    private final int scalarOverrideMask;
    private final ThreadLocal<CycleStack> serializationStack;
    private static final Object NO_BRIDGE_TYPE_CONVERTER = new Object();
    private static final byte[] NULL_BYTES = {'n', 'u', 'l', 'l'};

    private static final int ELEM_FALLBACK = 0;
    private static final int ELEM_MAPPING = 1;
    private static final int ELEM_STRING = 2;
    private static final int ELEM_INT = 3;
    private static final int ELEM_LONG = 4;
    private static final int ELEM_BOOL = 5;
    private static final int ELEM_DOUBLE = 6;
    private static final int ELEM_FLOAT = 7;
    private static final int ELEM_SHORT = 8;
    private static final int ELEM_BYTE = 9;
    private static final int ELEM_COLLECTION = 10;
    private static final int ELEM_MAP = 11;
    private static final int ELEM_BIG_DECIMAL = 12;
    private static final int ELEM_BIG_INTEGER = 13;
    private static final int ELEM_UUID = 14;
    private static final int ELEM_INSTANT = 15;
    private static final int ELEM_LOCAL_DATE = 16;
    private static final int ELEM_LOCAL_TIME = 17;
    private static final int ELEM_LOCAL_DATE_TIME = 18;
    private static final int ELEM_OFFSET_DATE_TIME = 19;
    private static final int ELEM_ZONED_DATE_TIME = 20;
    private static final int ELEM_DURATION = 21;
    private static final int ELEM_BYTE_ARRAY = 22;
    private static final int ELEM_BYTE_BUFFER = 23;

    private static final int BIT_STRING = 1 << 0;
    private static final int BIT_INT = 1 << 1;
    private static final int BIT_LONG = 1 << 2;
    private static final int BIT_BOOL = 1 << 3;
    private static final int BIT_DOUBLE = 1 << 4;
    private static final int BIT_FLOAT = 1 << 5;
    private static final int BIT_SHORT = 1 << 6;
    private static final int BIT_BYTE = 1 << 7;
    private static final int BIT_BIG_DECIMAL = 1 << 8;
    private static final int BIT_BIG_INTEGER = 1 << 9;
    private static final int BIT_UUID = 1 << 10;
    private static final int BIT_INSTANT = 1 << 11;
    private static final int BIT_LOCAL_DATE = 1 << 12;
    private static final int BIT_LOCAL_TIME = 1 << 13;
    private static final int BIT_LOCAL_DATE_TIME = 1 << 14;
    private static final int BIT_OFFSET_DATE_TIME = 1 << 15;
    private static final int BIT_ZONED_DATE_TIME = 1 << 16;
    private static final int BIT_DURATION = 1 << 17;
    private static final int BIT_BYTE_ARRAY = 1 << 18;
    private static final int BIT_BYTE_BUFFER = 1 << 19;
    // Resolved @JsonValue/@JsonCreator handlers per enum class (empty = none present).
    private final ConcurrentHashMap<Class<?>, Optional<TypeConverter.EnumHandlers>> enumHandlers =
            new ConcurrentHashMap<>();
    // Compiled enum bindings per enum class (empty = reflective resolution).
    private final ConcurrentHashMap<Class<?>, EnumBinding<?>> compiledEnums = new ConcurrentHashMap<>();
    // Direct byte-to-record readers per bound type, registered at build time
    // (absent = existing strict parse-plus-map path). Populated once by the
    // builder; read-only afterwards.
    private final ConcurrentHashMap<Class<?>, DirectReader<?>> directReaders =
            new ConcurrentHashMap<>();
    /**
     * Direct readers for top-level {@code List<E>} documents, keyed by the
     * ELEMENT type (a raw {@code List.class} key could not distinguish
     * element readers). The reader returns an {@code ArrayList<E>}; only
     * {@code java.util.List}-declared targets consult it, so other
     * collection shapes keep the tree path's exact implementations.
     */
    private final ConcurrentHashMap<Class<?>, DirectReader<?>> directListReaders =
            new ConcurrentHashMap<>();
    /**
     * Direct readers for top-level {@code E[]} documents, keyed by the
     * element type like the list registry. The reader returns a
     * right-sized {@code E[]}; array-class targets consult it before the
     * generic route, and every fallback shape is identical.
     */
    private final ConcurrentHashMap<Class<?>, DirectReader<?>> directArrayReaders =
            new ConcurrentHashMap<>();

    private JqMapper(List<AnnotationBridge> bridges) {
        this(bridges, false, false, false, false, null,
                false, false, false, false, false, false, false, false, true, false, true,
                MappingDefaults.DEFAULTS,
                java.util.Map.of(), java.util.Map.of(),
                List.of(), java.util.Map.of(), java.util.Map.of());
    }

    private JqMapper(List<AnnotationBridge> bridges, boolean failOnUnknownProperties) {
        this(bridges, failOnUnknownProperties, false, false, false, null,
                false, false, false, false, false, false, false, false, true, false, true,
                MappingDefaults.DEFAULTS,
                java.util.Map.of(), java.util.Map.of(),
                List.of(), java.util.Map.of(), java.util.Map.of());
    }

    private JqMapper(List<AnnotationBridge> bridges, boolean failOnUnknownProperties,
            java.util.Map<Class<?>, ValueConverter<?>> registeredConverters) {
        this(bridges, failOnUnknownProperties, false, false, false, null,
                false, false, false, false, false, false, false, false, true, false, true,
                MappingDefaults.DEFAULTS,
                registeredConverters, java.util.Map.of(),
                List.of(), java.util.Map.of(), java.util.Map.of());
    }

    private JqMapper(List<AnnotationBridge> bridges, boolean failOnUnknownProperties,
            boolean wrapRootValue, boolean unwrapRootValue, boolean prettyPrint,
            ParseOptions parseOptions,
            boolean acceptCaseInsensitiveProperties,
            boolean acceptCaseInsensitiveEnums,
            boolean readUnknownEnumValuesAsNull,
            boolean acceptSingleValueAsArray,
            boolean failOnNullForPrimitives,
            boolean orderMapEntriesByKeys,
            boolean writeDatesAsTimestamps,
            boolean failOnEmptyBeans,
            boolean generatedMappingsEnabled,
            boolean useRegisteredFastPaths,
            boolean defaultViewInclusion,
            MappingDefaults mappingDefaults,
            java.util.Map<Class<?>, ValueConverter<?>> registeredConverters,
            java.util.Map<Class<?>, Class<?>> mixins,
            List<GeneratedMapping<?>> registeredMappings,
            java.util.Map<Class<?>, PolyConfig> polyFamilies,
            java.util.Map<Class<?>, KeyPolyConfig> keyFamilies) {
        this.bridges = bridges;
        this.failOnUnknownProperties = failOnUnknownProperties;
        this.wrapRootValue = wrapRootValue;
        this.unwrapRootValue = unwrapRootValue;
        this.prettyPrint = prettyPrint;
        this.parseOptions = parseOptions;
        this.hasDefaultParseOptions =
                parseOptions == null || parseOptions.equals(ParseOptions.defaults());
        this.acceptCaseInsensitiveProperties = acceptCaseInsensitiveProperties;
        this.acceptCaseInsensitiveEnums = acceptCaseInsensitiveEnums;
        this.readUnknownEnumValuesAsNull = readUnknownEnumValuesAsNull;
        this.acceptSingleValueAsArray = acceptSingleValueAsArray;
        this.failOnNullForPrimitives = failOnNullForPrimitives;
        this.orderMapEntriesByKeys = orderMapEntriesByKeys;
        this.writeDatesAsTimestamps = writeDatesAsTimestamps;
        this.failOnEmptyBeans = failOnEmptyBeans;
        this.generatedMappingsEnabled = generatedMappingsEnabled;
        this.useRegisteredFastPaths = useRegisteredFastPaths;
        this.defaultViewInclusion = defaultViewInclusion;
        this.activeView = null;
        this.baseMapper = null;
        this.mappingDefaults = mappingDefaults != null ? mappingDefaults : MappingDefaults.DEFAULTS;
        this.fastPathsAllowed = hasDefaultParseOptions
                && !acceptCaseInsensitiveProperties && !acceptCaseInsensitiveEnums
                && !readUnknownEnumValuesAsNull && !acceptSingleValueAsArray
                && !failOnNullForPrimitives && generatedMappingsEnabled
                && !this.mappingDefaults.hasOverrides();
        this.reflectionDirectReadAllowed = hasDefaultParseOptions
                && !acceptCaseInsensitiveProperties && !acceptCaseInsensitiveEnums
                && !readUnknownEnumValuesAsNull && !acceptSingleValueAsArray
                && !failOnNullForPrimitives
                && this.mappingDefaults.defaultTimeZone() == null;
        this.directReadersAllowed = this.fastPathsAllowed
                || (useRegisteredFastPaths && this.reflectionDirectReadAllowed);
        this.registeredConverters = registeredConverters;
        this.hasRegisteredConverters = !registeredConverters.isEmpty();
        this.bridgeConvertsBuiltinTypes = bridges != null
                && bridges.stream().anyMatch(AnnotationBridge::convertsBuiltinTypes);
        this.preserveFloatingDecimal = bridges != null
                && bridges.stream().anyMatch(AnnotationBridge::preserveFloatingDecimal);
        this.hasBridgeTypeConverters = this.bridgeConvertsBuiltinTypes
                || (bridges != null
                        && bridges.stream().anyMatch(AnnotationBridge::supportsTypeConverters));
        this.detectCircularReferences = bridges != null
                && bridges.stream().anyMatch(AnnotationBridge::detectCircularReferences);
        this.scalarOverrideMask = computeScalarOverrideMask();
        this.serializationStack = detectCircularReferences ? new ThreadLocal<>() : null;
        this.mixins = mixins;
        this.hasMixIns = !mixins.isEmpty();
        this.registeredMappings = List.copyOf(registeredMappings);
        this.polyFamilies = java.util.Map.copyOf(polyFamilies);
        this.keyFamilies = java.util.Map.copyOf(keyFamilies);
        this.secureFieldFilter = null;
    }

    /**
     * View-bound copy: shares immutable configuration and resolves mappings
     * in a private cache. Generated mappings that report
     * {@link GeneratedMapping#supportsViews()} are reused; direct readers and
     * other static bakes that cannot express {@code @JqView} filtering stay
     * disabled (issue #297).
     */
    private JqMapper(JqMapper base, Class<?> view, SecureFieldFilter filter) {
        this.bridges = base.bridges;
        this.failOnUnknownProperties = base.failOnUnknownProperties;
        this.wrapRootValue = base.wrapRootValue;
        this.unwrapRootValue = base.unwrapRootValue;
        this.prettyPrint = base.prettyPrint;
        this.parseOptions = base.parseOptions;
        this.hasDefaultParseOptions = base.hasDefaultParseOptions;
        this.fastPathsAllowed = false;
        this.reflectionDirectReadAllowed = false;
        this.useRegisteredFastPaths = false;
        this.directReadersAllowed = false;
        this.acceptCaseInsensitiveProperties = base.acceptCaseInsensitiveProperties;
        this.acceptCaseInsensitiveEnums = base.acceptCaseInsensitiveEnums;
        this.readUnknownEnumValuesAsNull = base.readUnknownEnumValuesAsNull;
        this.acceptSingleValueAsArray = base.acceptSingleValueAsArray;
        this.failOnNullForPrimitives = base.failOnNullForPrimitives;
        this.orderMapEntriesByKeys = base.orderMapEntriesByKeys;
        this.writeDatesAsTimestamps = base.writeDatesAsTimestamps;
        this.failOnEmptyBeans = base.failOnEmptyBeans;
        this.generatedMappingsEnabled = base.generatedMappingsEnabled;
        this.defaultViewInclusion = base.defaultViewInclusion;
        this.activeView = view;
        this.secureFieldFilter = filter;
        this.baseMapper = base.baseMapper != null ? base.baseMapper : base;
        this.mappingDefaults = base.mappingDefaults;
        this.registeredConverters = base.registeredConverters;
        this.hasRegisteredConverters = base.hasRegisteredConverters;
        this.hasBridgeTypeConverters = base.hasBridgeTypeConverters;
        this.bridgeConvertsBuiltinTypes = base.bridgeConvertsBuiltinTypes;
        this.preserveFloatingDecimal = base.preserveFloatingDecimal;
        this.detectCircularReferences = base.detectCircularReferences;
        this.scalarOverrideMask = base.scalarOverrideMask;
        this.serializationStack = base.serializationStack;
        this.mixins = base.mixins;
        this.hasMixIns = base.hasMixIns;
        this.registeredMappings = base.registeredMappings;
        this.polyFamilies = base.polyFamilies;
        this.keyFamilies = base.keyFamilies;
        this.enumHandlers.putAll(base.enumHandlers);
        this.compiledEnums.putAll(base.compiledEnums);
        // Registered polymorphic families (Builder.registerPoly/registerKeys,
        // including Quarkus native-image bakes) are not annotation-derived;
        // view/filter copies must reuse them or base dispatch fails.
        // Generated mappings that emit view guards are reused when no role
        // filter is active; older ones fall back to reflective ClassMapping.
        for (var entry : base.cache.entrySet()) {
            Mapping<?> mapping = entry.getValue().mapping();
            if (mapping instanceof GeneratedMapping<?> generated) {
                if ((filter == null || generated.supportsSecureFields())
                        && (view == null || generated.supportsViews())) {
                    this.cache.put(entry.getKey(), entry.getValue());
                }
            } else if (mapping instanceof PolyMapping
                    || mapping instanceof KeyPolyMapping) {
                this.cache.put(entry.getKey(), entry.getValue());
            }
        }
    }

    /**
     * A mapper bound to the given view class. The returned mapper filters
     * properties through {@code @JqView}/{@code @JsonView} and shares this
     * mapper's configuration. Generated mappings with view guards and
     * registered polymorphic families are reused; direct readers and other
     * static bakes that cannot express view filtering stay disabled.
     *
     * @param view the active view class, or null for the unfiltered root
     * @return the unfiltered root for null, otherwise a view-bound mapper
     *         (cached on the root)
     */
    public JqMapper withView(Class<?> view) {
        JqMapper root = baseMapper != null ? baseMapper : this;
        if (secureFieldFilter != null) {
            if (view == activeView) return this;
            return root.secureMappers.computeIfAbsent(
                    new SecureKey(secureFieldFilter, view),
                    key -> new JqMapper(root, view, secureFieldFilter));
        }
        if (view == null) return root;
        if (activeView == view) return this;
        return root.viewMappers.computeIfAbsent(view, v -> new JqMapper(root, v, null));
    }

    /**
     * A mapper that hides fields whose {@code @SecureField} roles do not
     * match the current request (issue #296). The returned mapper shares
     * this mapper's configuration but bypasses generated mappings and
     * direct readers, because their statically baked field lists cannot
     * express a per-request role filter. The filter runs for every nested
     * bean, not just the root object.
     *
     * @param filter the role filter, or null for this mapper
     * @return this mapper for null or the same filter, otherwise a filtered
     *         copy
     */
    public JqMapper withSecureFieldFilter(SecureFieldFilter filter) {
        if (filter == null) {
            if (secureFieldFilter == null) return this;
            JqMapper root = baseMapper != null ? baseMapper : this;
            return activeView != null ? root.withView(activeView) : root;
        }
        if (secureFieldFilter == filter) return this;
        JqMapper root = baseMapper != null ? baseMapper : this;
        SecureKey key = new SecureKey(filter, activeView);
        JqMapper existing = root.secureMappers.get(key);
        if (existing != null) return existing;
        JqMapper created = new JqMapper(root, activeView, filter);
        // Cap the cache so per-request lambda filters cannot leak memory.
        if (root.secureMappers.size() < 128) {
            JqMapper prev = root.secureMappers.putIfAbsent(key, created);
            return prev != null ? prev : created;
        }
        return created;
    }

    /**
     * Whether this mapper consults the given bridge type.
     *
     * @param bridgeType the bridge class
     * @return true when an instance is registered
     */
    public boolean hasBridge(Class<? extends AnnotationBridge> bridgeType) {
        for (AnnotationBridge bridge : bridges) {
            if (bridgeType.isInstance(bridge)) return true;
        }
        return false;
    }

    /**
     * The active secure-field filter, or null when all fields are emitted
     * (issue #296).
     *
     * @return the filter, or null
     */
    public SecureFieldFilter secureFieldFilter() {
        return secureFieldFilter;
    }

    /**
     * The active view class, or null when unfiltered (issue #297). Generated
     * mappings consult this for view fallbacks.
     *
     * @return the active view class, or null
     */
    public Class<?> activeView() {
        return activeView;
    }

    /**
     * Resolve the view declared by one annotation instance, native first
     * then registered bridges (issue #297). Used by REST integrations to
     * avoid reflecting on {@code @JsonView.value()}.
     *
     * @param annotation the annotation instance (may be null)
     * @return the first declared view class, or null
     */
    public Class<?> resolveView(java.lang.annotation.Annotation annotation) {
        if (annotation == null) return null;
        if (annotation instanceof JqView jqView) {
            return firstView(jqView.value());
        }
        for (AnnotationBridge bridge : bridges) {
            Class<?>[] views = bridge.resolveView(annotation);
            if (views != null) return firstView(views);
        }
        return null;
    }

    /**
     * Resolve the first view declared by any annotation in the array.
     *
     * @param annotations the annotations to scan (may be null)
     * @return the first declared view class, or null
     */
    public Class<?> resolveView(java.lang.annotation.Annotation[] annotations) {
        if (annotations == null) return null;
        // Native annotations win over bridges regardless of declaration order.
        for (java.lang.annotation.Annotation annotation : annotations) {
            if (annotation instanceof JqView jqView) {
                return firstView(jqView.value());
            }
        }
        for (java.lang.annotation.Annotation annotation : annotations) {
            for (AnnotationBridge bridge : bridges) {
                Class<?>[] views = bridge.resolveView(annotation);
                if (views != null) return firstView(views);
            }
        }
        return null;
    }

    private static Class<?> firstView(Class<?>[] views) {
        return views != null && views.length > 0 ? views[0] : null;
    }

    /** Whether generated direct readers and document fast paths are permitted. */
    boolean fastPathsAllowed() {
        return fastPathsAllowed;
    }

    /** True when a registered or bridge converter owns deserialization for {@code (declaredType, raw)}. */
    private boolean hasDeserTypeOverrideFor(Type declaredType, Class<?> raw) {
        if (hasRegisteredConverters && registeredConverters.containsKey(raw)) {
            return true;
        }
        if (!hasBridgeTypeConverters) return false;
        if (!bridgeConvertsBuiltinTypes && TypeConverter.isJdkClass(raw)) {
            return false;
        }
        ValueConverter<?> conv = bridgeTypeConverterFor(declaredType, raw);
        return conv != null && conv.supportsDeserialization();
    }

    /** Resolve a reflective direct-read mapping for an element class, or null when ineligible. */
    private ClassMapping<?> resolveReflectionDirectRead(Class<?> element) {
        if (!reflectionDirectReadAllowed || element.isPrimitive() || element.isArray()
                || element.isInterface() || element.isEnum()
                || !TypeConverter.routesThroughMapping(element)) {
            return null;
        }
        Mapping<?> mapping;
        try {
            mapping = getMapping(element);
        } catch (JqMapperException e) {
            return null;
        }
        return mapping instanceof ClassMapping<?> cm && cm.supportsDirectRead() ? cm : null;
    }

    /** Whether properties without an explicit view participate (issue #297). */
    boolean isDefaultViewInclusion() {
        return defaultViewInclusion;
    }

    /**
     * Whether deserialization fails on unrecognized JSON properties
     * (Jackson {@code FAIL_ON_UNKNOWN_PROPERTIES} parity, opt-in).
     * Disabled by default: unknown keys are ignored (forward compatibility)
     * or forwarded to an any-setter, which always wins over this flag.
     *
     * <p>Generated mappings consult this at runtime, so one flag covers
     * both reflection and codegen paths.</p>
     *
     * @return true when unknown properties fail binding
     */
    public boolean isFailOnUnknownProperties() {
        return failOnUnknownProperties;
    }

    /**
     * Whether document writers envelope their output under the root name
     * (Jackson {@code WRAP_ROOT_VALUE}, issue #291).
     *
     * @return true when root wrapping is enabled
     */
    public boolean isWrapRootValue() {
        return wrapRootValue;
    }

    /**
     * Whether document readers require and strip the root envelope
     * (Jackson {@code UNWRAP_ROOT_VALUE}, issue #291).
     *
     * @return true when root unwrapping is enabled
     */
    public boolean isUnwrapRootValue() {
        return unwrapRootValue;
    }

    /**
     * Whether document writers indent their output (Jackson
     * {@code INDENT_OUTPUT}, issue #294).
     *
     * @return true when Jackson-style pretty printing is enabled
     */
    public boolean isPrettyPrint() {
        return prettyPrint;
    }

    /**
     * Strict-read parse options (never null; defaults when unconfigured).
     *
     * @return the effective strict parse options
     */
    public ParseOptions strictParseOptions() {
        return parseOptions != null ? parseOptions : ParseOptions.defaults();
    }

    /** Case-insensitive property-name matching (issue #294). */
    public boolean isAcceptCaseInsensitiveProperties() {
        return acceptCaseInsensitiveProperties;
    }

    /** Case-insensitive enum wire matching (issue #294). */
    public boolean isAcceptCaseInsensitiveEnums() {
        return acceptCaseInsensitiveEnums;
    }

    /** Unknown enum wire values bind null (issue #294). */
    public boolean isReadUnknownEnumValuesAsNull() {
        return readUnknownEnumValuesAsNull;
    }

    /** Single values bind as one-element List/Set/array (issue #294). */
    public boolean isAcceptSingleValueAsArray() {
        return acceptSingleValueAsArray;
    }

    /** Explicit null for a primitive target fails (issue #294). */
    public boolean isFailOnNullForPrimitives() {
        return failOnNullForPrimitives;
    }

    /** Map entries serialize sorted by wire key (issue #294). */
    public boolean isOrderMapEntriesByKeys() {
        return orderMapEntriesByKeys;
    }

    /** Mapper-wide property naming strategy (issue #294). */
    public JqNaming.Strategy namingStrategy() {
        return mappingDefaults.namingStrategy() != null
                ? mappingDefaults.namingStrategy() : JqNaming.Strategy.IDENTITY;
    }

    /** Mapper-wide serialization inclusion default (issue #294). */
    public JqInclude.Include inclusion() {
        return mappingDefaults.inclusion() != null
                ? mappingDefaults.inclusion() : JqInclude.Include.ALWAYS;
    }

    /** Mapper-wide alphabetic property ordering default (issue #294). */
    public boolean isSortPropertiesAlphabetically() {
        return mappingDefaults.sortPropertiesAlphabetically();
    }

    /** Mapper-wide timezone default for {@code @JqFormat} / temporal binding (issue #294). */
    public java.time.ZoneId defaultTimeZone() {
        return mappingDefaults.defaultTimeZone() != null
                ? mappingDefaults.defaultTimeZone() : java.time.ZoneOffset.UTC;
    }

    /** True when a non-null mapper-wide default timezone was configured. */
    boolean hasCustomDefaultTimeZone() {
        return mappingDefaults.defaultTimeZone() != null;
    }

    /** Temporal values serialize as numeric timestamps (issue #294). */
    public boolean isWriteDatesAsTimestamps() {
        return writeDatesAsTimestamps;
    }

    /** Serializing a bean with no visible properties fails (issue #294). */
    public boolean isFailOnEmptyBeans() {
        return failOnEmptyBeans;
    }

    /** Introspection defaults threaded into ClassMapping / BindingSchema. */
    MappingDefaults mappingDefaults() {
        return mappingDefaults;
    }

    /** Whether any {@code Builder.registerConverter} entries are active (hot-path guard). */
    boolean hasRegisteredConverters() {
        return hasRegisteredConverters;
    }

    /**
     * The mapper-registered converter for {@code type}, or null when the
     * type keeps built-in handling. Exact-class keying (no assignability
     * walk, Jackson parity): registration is a deliberate per-type act.
     *
     * @param type the target type
     * @return the registered converter, or null
     */
    ValueConverter<?> registeredConverter(Class<?> type) {
        return registeredConverters.get(type);
    }

    /** Cheap guard: true when any bridge can supply whole-type converters. */
    boolean hasBridgeTypeConverters() {
        return hasBridgeTypeConverters;
    }

    /** Cheap guard: true when any bridge supplies type converters for built-in types. */
    boolean bridgeConvertsBuiltinTypes() {
        return bridgeConvertsBuiltinTypes;
    }

    /** True when floating-point values should preserve {@code .0} decimal spelling (JSON-B). */
    boolean preserveFloatingDecimal() {
        return preserveFloatingDecimal;
    }

    /** True when bridge configuration requires serialization cycle detection. */
    boolean detectsCircularReferences() {
        return detectCircularReferences;
    }

    /** True when any bridge requires public no-arg instantiation for {@code type}. */
    boolean requiresPublicConstruction(Class<?> type) {
        for (AnnotationBridge bridge : bridges) {
            if (bridge.requirePublicConstruction(type)) return true;
        }
        return false;
    }

    /** Cached bridge-declared whole-type converter for a target type, or null. */
    @SuppressWarnings("unchecked")
    ValueConverter<?> bridgeTypeConverterFor(Class<?> type) {
        Object cached = bridgedTypeConverters.get(type);
        if (cached == NO_BRIDGE_TYPE_CONVERTER) return null;
        if (cached != null) return (ValueConverter<?>) cached;
        ValueConverter<?> resolved = null;
        for (AnnotationBridge bridge : bridges) {
            resolved = bridge.resolveTypeConverter(type);
            if (resolved != null) break;
        }
        bridgedTypeConverters.put(type,
                resolved == null ? NO_BRIDGE_TYPE_CONVERTER : resolved);
        return resolved;
    }

    /**
     * Bridge converter lookup for a declared generic type. Parameterized
     * declared types consult the bridge's type-argument-aware hook so an
     * adapter for {@code List<String>} never matches {@code List<Integer>}.
     * Everything else keeps the exact-class fast path.
     */
    @SuppressWarnings("unchecked")
    ValueConverter<?> bridgeTypeConverterFor(java.lang.reflect.Type declaredType, Class<?> raw) {
        if (!(declaredType instanceof java.lang.reflect.ParameterizedType)) {
            return bridgeTypeConverterFor(raw);
        }
        Object cached = bridgedParameterizedTypeConverters.get(declaredType);
        if (cached == NO_BRIDGE_TYPE_CONVERTER) return null;
        if (cached != null) return (ValueConverter<?>) cached;
        ValueConverter<?> resolved = null;
        for (AnnotationBridge bridge : bridges) {
            resolved = bridge.resolveTypeConverter(declaredType);
            if (resolved != null) break;
        }
        bridgedParameterizedTypeConverters.put(declaredType,
                resolved == null ? NO_BRIDGE_TYPE_CONVERTER : resolved);
        return resolved;
    }

    /**
     * Structural mapping for {@code type}, ignoring any bridge-declared
     * whole-type converter. Used as the default-binding fallback of a
     * one-sided directional converter.
     */
    @SuppressWarnings("unchecked")
    <T> Mapping<T> mappingWithoutBridgeConverter(Class<T> type) {
        return (Mapping<T>) unbridgedMappings.computeIfAbsent(type,
                t -> createStructuralMapping((Class<Object>) t));
    }

    /**
     * Cached reflective {@link ClassMapping} fallback for generated mappings
     * that specialize hot serialization while delegating tree paths.
     */
    @SuppressWarnings("unchecked")
    <T> Mapping<T> reflectiveMapping(Class<T> type) {
        return (Mapping<T>) unbridgedMappings.computeIfAbsent(type, t -> {
            Class<Object> raw = (Class<Object>) t;
            Class<?> mixin = mixInFor(raw);
            PolySerInfo serInfo = PolyMapping.resolvePolyMember(raw, bridges);
            return raw.isRecord()
                    ? ClassMapping.forRecord(raw, mixin, bridges, serInfo, mappingDefaults)
                    : ClassMapping.forClass(raw, mixin, bridges, serInfo, mappingDefaults);
        });
    }

    /**
     * The registered mix-in source for {@code type}, or null. Exact-class
     * keying; the mix-in supplies metadata the target lacks (issue #288).
     *
     * @param type the target class
     * @return the mix-in class, or null
     */
    Class<?> mixInFor(Class<?> type) {
        return mixins.get(type);
    }

    /** Whether any {@code Builder.addMixIn} entries are active. */
    boolean hasMixIns() {
        return hasMixIns;
    }

    /**
     * The registered annotation bridges (jjq-native annotations are always
     * consulted first; bridges apply in registration order).
     *
     * @return the bridges for this mapper
     */
    List<AnnotationBridge> bridges() {
        return bridges;
    }

    /**
     * Cached {@code @JsonValue}/{@code @JsonCreator} handlers for an enum class.
     * Empty when the class declares neither. Reads through {@code get} first:
     * the per-value {@code computeIfAbsent} path allocates its function and
     * probes the table on every conversion, while hits settle for one
     * volatile read here. Same map, same values, same first-use failure.
     *
     * @param type the enum class
     * @return the resolved handlers, or empty
     */
    Optional<TypeConverter.EnumHandlers> enumHandlers(Class<?> type) {
        Optional<TypeConverter.EnumHandlers> handlers = enumHandlers.get(type);
        if (handlers == null) {
            handlers = enumHandlers.computeIfAbsent(type, t -> TypeConverter.resolveEnumHandlers(t, bridges));
        }
        return handlers;
    }

    /**
     * Compiled enum binding for a class, or {@code null} when none was
     * registered (reflective resolution applies). Consulted before
     * {@link #enumHandlers(Class)} on every enum conversion path, so direct
     * mapper calls, nested fields, and collections all reach it uniformly.
     *
     * @param type the enum class
     * @return the compiled binding, or {@code null}
     */
    @SuppressWarnings("unchecked")
    <E extends Enum<E>> EnumBinding<E> compiledEnumBinding(Class<E> type) {
        if (acceptCaseInsensitiveEnums || readUnknownEnumValuesAsNull) return null;
        return (EnumBinding<E>) compiledEnums.get(type);
    }

    /**
     * Create a new JqMapper with default settings.
     * Uses {@code Class.forName()} to discover generated mappings at runtime.
     * The mapper is thread-safe and should be reused across calls.
     *
     * <p>For GraalVM native-image or Quarkus native builds, use {@link #builder()}
     * to pre-register generated mappings without reflective discovery.</p>
     *
     * @return a new thread-safe JqMapper
     */
    public static JqMapper create() {
        var bridges = new ArrayList<AnnotationBridge>();
        for (AnnotationBridge bridge : ServiceLoader.load(AnnotationBridge.class)) {
            bridges.add(bridge);
        }
        return new JqMapper(bridges);
    }

    /**
     * Create a builder for constructing a JqMapper with pre-registered mappings.
     * Pre-registered mappings are used directly without {@code Class.forName()}
     * discovery, making the mapper compatible with GraalVM native-image and
     * Quarkus native builds.
     *
     * <p>Example:</p>
     * <pre>{@code
     * JqMapper mapper = JqMapper.builder()
     *     .register(new User_JqMapping())
     *     .register(new PerfSummary_JqMapping())
     *     .build();
     * }</pre>
     *
     * <p>With a generated registry:</p>
     * <pre>{@code
     * JqMapper.Builder builder = JqMapper.builder();
     * JqMappingRegistry.registerAll(builder);
     * JqMapper mapper = builder.build();
     * }</pre>
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * A builder seeded with this mapper's full configuration and
     * registrations (issue #296). Use it to derive a per-endpoint or
     * per-client variant without losing converters, mix-ins, polymorphic
     * families, generated mappings, or codec options.
     *
     * @return a builder pre-populated from this mapper
     */
    public Builder toBuilder() {
        return new Builder(this);
    }

    /**
     * Builder for constructing a {@link JqMapper} with pre-registered mappings.
     * The builder is not thread-safe — build the mapper once, then share it.
     */
    public static final class Builder {
        private final java.util.List<GeneratedMapping<?>> mappings = new java.util.ArrayList<>();
        private final java.util.List<AnnotationBridge> bridges = new java.util.ArrayList<>();
        private final java.util.List<EnumBinding<?>> enumBindings = new java.util.ArrayList<>();
        private final java.util.List<DirectReader<?>> directReaders = new java.util.ArrayList<>();
        private final java.util.List<ListReaderEntry> directListReaders = new java.util.ArrayList<>();
        private final java.util.List<ArrayReaderEntry> directArrayReaders = new java.util.ArrayList<>();

        /** Element type plus its list reader, for the keyed registration. */
        private record ListReaderEntry(Class<?> elementType, DirectReader<?> reader) {}

        /** Element type plus its array reader, for the keyed registration. */
        private record ArrayReaderEntry(Class<?> elementType, DirectReader<?> reader) {}
        private final java.util.Map<Class<?>, PolyConfig> polyFamilies = new java.util.LinkedHashMap<>();
        private final java.util.Map<Class<?>, KeyPolyConfig> keyFamilies = new java.util.LinkedHashMap<>();
        private final java.util.Map<Class<?>, ValueConverter<?>> registeredConverters =
                new java.util.LinkedHashMap<>();
        private final java.util.Map<Class<?>, Class<?>> mixins = new java.util.LinkedHashMap<>();
        private boolean failOnUnknownProperties;
        private boolean wrapRootValue;
        private boolean unwrapRootValue;
        private boolean prettyPrint;
        private ParseOptions parseOptions;
        private boolean acceptCaseInsensitiveProperties;
        private boolean acceptCaseInsensitiveEnums;
        private boolean readUnknownEnumValuesAsNull;
        private boolean acceptSingleValueAsArray;
        private boolean failOnNullForPrimitives;
        private boolean orderMapEntriesByKeys;
        private JqNaming.Strategy namingStrategy;
        private JqInclude.Include inclusion;
        private boolean sortPropertiesAlphabetically;
        private java.time.ZoneId defaultTimeZone;
        private boolean writeDatesAsTimestamps;
        private boolean failOnEmptyBeans;
        private boolean generatedMappingsEnabled = true;
        private boolean useRegisteredFastPaths;
        private boolean defaultViewInclusion = true;

        private Builder() {}

        /**
         * Copy everything a built mapper knows, so a per-endpoint or
         * per-client customization can derive from the application-wide
         * configuration instead of rebuilding it (issue #296).
         */
        private Builder(JqMapper source) {
            JqMapper mapper = source.baseMapper != null ? source.baseMapper : source;
            this.mappings.addAll(mapper.registeredMappings);
            this.bridges.addAll(mapper.bridges);
            this.enumBindings.addAll(mapper.compiledEnums.values());
            this.directReaders.addAll(mapper.directReaders.values());
            for (var entry : mapper.directListReaders.entrySet()) {
                this.directListReaders.add(new ListReaderEntry(entry.getKey(), entry.getValue()));
            }
            for (var entry : mapper.directArrayReaders.entrySet()) {
                this.directArrayReaders.add(new ArrayReaderEntry(entry.getKey(), entry.getValue()));
            }
            this.polyFamilies.putAll(mapper.polyFamilies);
            this.keyFamilies.putAll(mapper.keyFamilies);
            this.registeredConverters.putAll(mapper.registeredConverters);
            this.mixins.putAll(mapper.mixins);
            this.failOnUnknownProperties = mapper.failOnUnknownProperties;
            this.wrapRootValue = mapper.wrapRootValue;
            this.unwrapRootValue = mapper.unwrapRootValue;
            this.prettyPrint = mapper.prettyPrint;
            this.parseOptions = mapper.parseOptions;
            this.acceptCaseInsensitiveProperties = mapper.acceptCaseInsensitiveProperties;
            this.acceptCaseInsensitiveEnums = mapper.acceptCaseInsensitiveEnums;
            this.readUnknownEnumValuesAsNull = mapper.readUnknownEnumValuesAsNull;
            this.acceptSingleValueAsArray = mapper.acceptSingleValueAsArray;
            this.failOnNullForPrimitives = mapper.failOnNullForPrimitives;
            this.orderMapEntriesByKeys = mapper.orderMapEntriesByKeys;
            this.namingStrategy = mapper.mappingDefaults.namingStrategy();
            this.inclusion = mapper.mappingDefaults.inclusion();
            this.sortPropertiesAlphabetically = mapper.mappingDefaults.sortPropertiesAlphabetically();
            this.defaultTimeZone = mapper.mappingDefaults.defaultTimeZone();
            this.writeDatesAsTimestamps = mapper.writeDatesAsTimestamps;
            this.failOnEmptyBeans = mapper.failOnEmptyBeans;
            this.generatedMappingsEnabled = mapper.generatedMappingsEnabled;
            this.useRegisteredFastPaths = mapper.useRegisteredFastPaths;
            this.defaultViewInclusion = mapper.defaultViewInclusion;
        }

        /**
         * Register a global converter for {@code type} (issue #288): one
         * bidirectional codec for types you do not own, or shared value
         * objects, without per-field annotations.
         *
         * <p>Consulted on every binding path — field values on records and
         * POJOs, collection elements, {@code Optional} inners, map keys and
         * whole-type binds — before built-in kinds and structural binding,
         * on reflection and generated mappings alike (generated mappings
         * delegate nested values through the mapper). Precedence:
         * field-level {@code @JqConverter}/{@code @JqAdapter} win for the
         * annotated property; registration replaces built-in handling (a
         * custom converter for e.g. {@code YearMonth} overrides the default
         * ISO wire form). Map keys of type {@code T} render through the
         * same converter on serialization and parse from their wire form
         * on deserialization. Keying is exact-class; re-registration
         * replaces the previous converter. A mapping registered explicitly
         * via {@link #register} for the same type keeps its fast path —
         * annotate the type you own with {@code @JqConverter} per field
         * instead of registering globally.</p>
         *
         * @param type      the target type this converter handles
         * @param converter the bidirectional converter
         * @param <T>       the target type
         * @return this builder for chaining
         */
        public <T> Builder registerConverter(Class<T> type, ValueConverter<T> converter) {
            registeredConverters.put(
                    java.util.Objects.requireNonNull(type, "type"),
                    java.util.Objects.requireNonNull(converter, "converter"));
            return this;
        }

        /**
         * Attach a mix-in to {@code target} (issue #288): metadata for a
         * class whose source you cannot annotate — third-party types,
         * shared value objects. Resolution is target-first: the target's
         * own annotations always win; the mix-in supplies what the target
         * lacks, like Jackson's primary/secondary introspection.
         *
         * <p>Supported metadata: per-member (fields and record components)
         * — {@code @JqName}, {@code @JqIgnore}, {@code @JqField},
         * {@code @JqAccess}, {@code @JqInclude}, {@code @JqConverter},
         * {@code @JqRequired}, {@code @JqAlias} and the Jackson-bridge
         * equivalents ({@code @JsonProperty}, {@code @JsonIgnore},
         * {@code @JsonInclude}, {@code @JsonAlias}, {@code @JsonFormat},
         * access and required) placed on the mix-in's same-named fields or
         * conventional accessors; class-level — naming, inclusion and
         * {@code @JsonIgnoreProperties}; polymorphism — bridge
         * {@code @JsonTypeInfo}/{@code @JsonSubTypes} on the mix-in
         * configures the target family (native sealed families read the
         * real type's permits, so they cannot ride a mix-in; full
         * subtype-serialization membership for mixed-in families is a
         * follow-up — {@link #registerPoly} covers it today). Creator,
         * identity, ordering and any-accessor metadata is not mixed in.</p>
         *
         * @param target      the class to attach the mix-in to
         * @param mixinSource the class carrying the metadata
         * @return this builder for chaining
         */
        public Builder addMixIn(Class<?> target, Class<?> mixinSource) {
            mixins.put(
                    java.util.Objects.requireNonNull(target, "target"),
                    java.util.Objects.requireNonNull(mixinSource, "mixinSource"));
            return this;
        }

        /**
         * Register a reusable bundle of customizations (issue #288): the
         * module applies its registrations to this builder — converters,
         * mix-ins, poly families, enum bindings, direct readers. Modules
         * apply in registration order; later registrations follow the
         * builder's own precedence rules.
         *
         * @param module the module to apply
         * @return this builder for chaining
         */
        public Builder registerModule(JqModule module) {
            java.util.Objects.requireNonNull(module, "module").configure(this);
            return this;
        }

        /**
         * Register a compile-time generated mapping.
         * Pre-registered mappings take priority over {@code Class.forName()} discovery
         * and reflection-based {@link ClassMapping}.
         *
         * @param mapping the generated mapping to register
         * @return this builder for chaining
         */
        public Builder register(GeneratedMapping<?> mapping) {
            mappings.add(mapping);
            return this;
        }

        /**
         * Register a compile-time enum binding. Compiled bindings take
         * priority over reflective {@code @JsonValue}/{@code @JsonCreator}
         * resolution for the bound type on every conversion path.
         *
         * @param binding the compiled binding to register
         * @return this builder for chaining
         */
        public Builder registerEnum(EnumBinding<?> binding) {
            enumBindings.add(java.util.Objects.requireNonNull(binding, "binding"));
            return this;
        }

        /**
         * Register a build-time generated direct reader. A registered reader
         * is consulted by strict bytes-to-target entry points before the
         * tree-based path; unregistered types keep the existing behavior.
         * Registration never changes what the mapper accepts: readers fall
         * back to the generic path outside their canonical fast path.
         *
         * @param reader the generated reader to register
         * @return this builder for chaining
         */
        public Builder registerDirectReader(DirectReader<?> reader) {
            directReaders.add(java.util.Objects.requireNonNull(reader, "reader"));
            return this;
        }

        /**
         * Register a build-time generated reader for top-level
         * {@code List<elementType>} documents, keyed by the element type.
         * Consulted by {@link JqMapper#fromJsonStrict(byte[], Type)} for
         * {@code java.util.List}-declared targets before the tree path;
         * the same fallback contract as single-type readers applies.
         *
         * @param elementType the element type the reader decodes
         * @param reader      the generated list reader
         * @return this builder for chaining
         */
        public Builder registerDirectListReader(Class<?> elementType, DirectReader<?> reader) {
            directListReaders.add(new ListReaderEntry(
                    java.util.Objects.requireNonNull(elementType, "elementType"),
                    java.util.Objects.requireNonNull(reader, "reader")));
            return this;
        }

        /**
         * Register a build-time generated reader for top-level
         * {@code elementType[]} documents, keyed by the element type.
         * Consulted by {@link JqMapper#fromJsonStrict(byte[], Type)} for
         * array-class targets before the tree path; the same fallback
         * contract as single-type readers applies.
         *
         * @param elementType the element type the reader decodes
         * @param reader      the generated array reader
         * @return this builder for chaining
         */
        public Builder registerDirectArrayReader(Class<?> elementType, DirectReader<?> reader) {
            directArrayReaders.add(new ArrayReaderEntry(
                    java.util.Objects.requireNonNull(elementType, "elementType"),
                    java.util.Objects.requireNonNull(reader, "reader")));
            return this;
        }

        /**
         * Pre-register a discriminator family resolved at build time.
         * The base dispatches through the given configuration without
         * sealed permits reflection, which native images do not retain.
         *
         * @param base the family base type
         * @param config the pre-resolved family configuration
         * @return this builder for chaining
         */
        public Builder registerPoly(Class<?> base, PolyConfig config) {
            polyFamilies.put(
                    java.util.Objects.requireNonNull(base, "base"),
                    java.util.Objects.requireNonNull(config, "config"));
            return this;
        }

        /**
         * Pre-register a key-presence family resolved at build time.
         *
         * @param base the family base type
         * @param config the pre-resolved family configuration
         * @return this builder for chaining
         */
        public Builder registerKeys(Class<?> base, KeyPolyConfig config) {
            keyFamilies.put(
                    java.util.Objects.requireNonNull(base, "base"),
                    java.util.Objects.requireNonNull(config, "config"));
            return this;
        }
        /**
         * Register an annotation bridge for reading external framework annotations
         * (Jackson, JSON-B, etc.) as jjq-mapper configuration.
         *
         * <p>Bridges are consulted in registration order, after jjq-native annotations.
         * Multiple bridges can be registered; the first one that returns a non-null
         * value wins.</p>
         *
         * @param bridge the annotation bridge to register
         * @return this builder for chaining
         * @see AnnotationBridge
         */
        public Builder bridge(AnnotationBridge bridge) {
            bridges.add(bridge);
            return this;
        }

        /**
         * The number of annotation bridges registered so far; native
         * annotations are always consulted before bridges. Used by the
         * Quarkus producer to detect customizers that add a bridge at runtime
         * (issue #295).
         *
         * @return the registered bridge count
         */
        public int bridgeCount() {
            return bridges.size();
        }

        /**
         * Fail deserialization on unrecognized JSON properties instead of
         * ignoring them (Jackson {@code FAIL_ON_UNKNOWN_PROPERTIES} parity).
         * Disabled by default. Any-setters still consume unknown keys when
         * present; ignored properties never fail.
         *
         * @param fail true to fail on unknown properties
         * @return this builder for chaining
         */
        public Builder failOnUnknownProperties(boolean fail) {
            this.failOnUnknownProperties = fail;
            return this;
        }

        /**
         * Wrap every serialized document under its root name (Jackson
         * {@code WRAP_ROOT_VALUE} parity): {@code {"<rootName>": <value>}}.
         * The name comes from {@code @JqRootName} / bridge
         * {@code @JsonRootName}, falling back to the runtime class's simple
         * name. Applies to {@code toJson}/{@code toJsonBytes}; JSON
         * {@code null} stays bare. The tree conversion
         * ({@code toJqValue}) stays structural — it doubles as the nested
         * value dispatch.
         *
         * @param wrap true to envelope serialized documents
         * @return this builder for chaining
         */
        public Builder wrapRootValue(boolean wrap) {
            this.wrapRootValue = wrap;
            return this;
        }

        /**
         * Require and strip a root envelope on every deserialized document
         * (Jackson {@code UNWRAP_ROOT_VALUE} parity): the document must be
         * {@code {"<rootName>": <value>}} with exactly one property, and
         * the name must match (annotation or simple class name). Applies to
         * {@code fromJson}/{@code fromJsonStrict}; the tree API
         * ({@code fromJqValue}) stays structural.
         *
         * @param unwrap true to require and strip the root envelope
         * @return this builder for chaining
         */
        public Builder unwrapRootValue(boolean unwrap) {
            this.unwrapRootValue = unwrap;
            return this;
        }

        /**
         * Indent every serialized document with Jackson
         * {@code INDENT_OUTPUT} spacing (issue #294): two-space nesting,
         * {@code "key" : value} separators, flow arrays.
         *
         * @param pretty true to pretty-print document writers
         * @return this builder for chaining
         */
        public Builder prettyPrint(boolean pretty) {
            this.prettyPrint = pretty;
            return this;
        }

        /**
         * Parse options for every strict-read entry point (issue #294):
         * depth/BOM/NUL/duplicate/lone-surrogate policies. {@code null}
         * keeps {@link ParseOptions#defaults()}. Jackson's duplicate-key
         * leniency is {@code defaults().withDuplicatePolicy(KEEP_LAST)}.
         *
         * @param options the strict-read options, or null for defaults
         * @return this builder for chaining
         */
        public Builder parseOptions(ParseOptions options) {
            this.parseOptions = options;
            return this;
        }

        /**
         * Match JSON property names case-insensitively against mapped wire
         * names/aliases (Jackson ACCEPT_CASE_INSENSITIVE_PROPERTIES, #294).
         *
         * @param accept true to accept any case
         * @return this builder for chaining
         */
        public Builder acceptCaseInsensitiveProperties(boolean accept) {
            this.acceptCaseInsensitiveProperties = accept;
            return this;
        }

        /**
         * Match enum wire values case-insensitively (Jackson
         * ACCEPT_CASE_INSENSITIVE_ENUMS, #294).
         *
         * @param accept true to accept any case
         * @return this builder for chaining
         */
        public Builder acceptCaseInsensitiveEnums(boolean accept) {
            this.acceptCaseInsensitiveEnums = accept;
            return this;
        }

        /**
         * Bind unknown enum wire values as null instead of failing (Jackson
         * READ_UNKNOWN_ENUM_VALUES_AS_NULL, #294). Native @JqEnum policies
         * and @JsonEnumDefaultValue keep priority.
         *
         * @param asNull true to bind null for unknown values
         * @return this builder for chaining
         */
        public Builder readUnknownEnumValuesAsNull(boolean asNull) {
            this.readUnknownEnumValuesAsNull = asNull;
            return this;
        }

        /**
         * Accept a single scalar/object where a List/Set/array is declared
         * (Jackson ACCEPT_SINGLE_VALUE_AS_ARRAY, #294).
         *
         * @param accept true to wrap single values
         * @return this builder for chaining
         */
        public Builder acceptSingleValueAsArray(boolean accept) {
            this.acceptSingleValueAsArray = accept;
            return this;
        }

        /**
         * Reject explicit JSON null for primitive targets (Jackson
         * FAIL_ON_NULL_FOR_PRIMITIVES, #294). Absent keys still bind the
         * primitive default.
         *
         * @param fail true to fail on explicit null
         * @return this builder for chaining
         */
        public Builder failOnNullForPrimitives(boolean fail) {
            this.failOnNullForPrimitives = fail;
            return this;
        }

        /**
         * Serialize Map entries sorted by their wire key (Jackson
         * ORDER_MAP_ENTRIES_BY_KEYS, #294).
         *
         * @param order true to sort map entries
         * @return this builder for chaining
         */
        public Builder orderMapEntriesByKeys(boolean order) {
            this.orderMapEntriesByKeys = order;
            return this;
        }

        /**
         * Global property naming strategy applied to types without an
         * explicit {@code @JqNaming}, bridge, or mix-in naming declaration
         * (Jackson {@code setPropertyNamingStrategy}, #294).
         *
         * @param strategy the naming strategy (null or IDENTITY resets to default)
         * @return this builder for chaining
         */
        public Builder namingStrategy(JqNaming.Strategy strategy) {
            this.namingStrategy = strategy == JqNaming.Strategy.IDENTITY ? null : strategy;
            return this;
        }

        /**
         * Global serialization inclusion policy applied to types/fields
         * without an explicit {@code @JqInclude}, bridge, or mix-in inclusion
         * declaration (Jackson {@code setSerializationInclusion}, #294).
         *
         * @param inclusion the inclusion policy (null or ALWAYS resets to default)
         * @return this builder for chaining
         */
        public Builder inclusion(JqInclude.Include inclusion) {
            this.inclusion = inclusion == JqInclude.Include.ALWAYS ? null : inclusion;
            return this;
        }

        /**
         * Sort serialized bean/record properties alphabetically by wire name
         * unless an explicit {@code @JqOrder} / {@code @JsonPropertyOrder}
         * opts out (Jackson {@code SORT_PROPERTIES_ALPHABETICALLY}, #294).
         *
         * @param sort true to sort properties alphabetically
         * @return this builder for chaining
         */
        public Builder sortPropertiesAlphabetically(boolean sort) {
            this.sortPropertiesAlphabetically = sort;
            return this;
        }

        /**
         * Default timezone for {@code @JqFormat} / {@code @JsonFormat}
         * patterns that omit an explicit timezone, as well as epoch-based
         * {@code OffsetDateTime} / {@code ZonedDateTime} / {@code Calendar}
         * binding (Jackson {@code setTimeZone}, #294).
         *
         * @param zone the default zone (null resets to UTC)
         * @return this builder for chaining
         */
        public Builder defaultTimeZone(java.time.ZoneId zone) {
            this.defaultTimeZone = zone;
            return this;
        }

        /**
         * Serialize temporal values ({@code Instant}, {@code OffsetDateTime},
         * {@code ZonedDateTime}, {@code LocalDate}, {@code LocalTime},
         * {@code LocalDateTime}, {@code Year}, {@code YearMonth},
         * {@code MonthDay}, {@code OffsetTime}, {@code java.sql.Date},
         * {@code java.sql.Time}) as numeric timestamps / Jackson JSR-310
         * numeric arrays instead of ISO-8601 strings (Jackson
         * {@code WRITE_DATES_AS_TIMESTAMPS}, #294). Explicit {@code @JqFormat}
         * patterns keep priority.
         *
         * @param asTimestamps true to emit numeric timestamps
         * @return this builder for chaining
         */
        public Builder writeDatesAsTimestamps(boolean asTimestamps) {
            this.writeDatesAsTimestamps = asTimestamps;
            return this;
        }

        /**
         * Fail serialization when a bean/record exposes no serializable
         * properties, {@code @JqAnyGetter}, {@code @JsonValue}, or
         * polymorphic discriminator (Jackson {@code FAIL_ON_EMPTY_BEANS}, #294).
         *
         * @param fail true to fail on empty beans
         * @return this builder for chaining
         */
        public Builder failOnEmptyBeans(boolean fail) {
            this.failOnEmptyBeans = fail;
            return this;
        }

        /**
         * Enable or disable compile-time generated mappings, compiled enum
         * bindings, and direct readers (enabled by default). Disable when an
         * annotation bridge that the code generator cannot see is
         * registered: every bake captures annotation semantics at build
         * time, so the reflective path must own the type instead. Disabling
         * does not change accepted inputs or output, only the route.
         *
         * @param enabled true to use generated mappings/enum bindings/direct readers
         * @return this builder for chaining
         */
        public Builder generatedMappingsEnabled(boolean enabled) {
            this.generatedMappingsEnabled = enabled;
            return this;
        }

        /**
         * Permit explicitly registered {@link GeneratedMapping}s and
         * {@link DirectReader}s even when {@link #generatedMappingsEnabled} is
         * false or serialization defaults (such as JSON-B {@code NON_NULL})
         * are overridden. Automatic classpath discovery ({@code Class.forName})
         * stays governed by {@link #generatedMappingsEnabled}.
         *
         * @param enabled true to honor explicitly registered fast paths
         * @return this builder for chaining
         */
        public Builder useRegisteredFastPaths(boolean enabled) {
            this.useRegisteredFastPaths = enabled;
            return this;
        }

        /**
         * Whether properties without an explicit {@code @JqView}/{@code @JsonView}
         * participate when a view is active (Jackson
         * {@code DEFAULT_VIEW_INCLUSION}, enabled by default).
         *
         * @param include true to include unannotated properties
         * @return this builder for chaining
         */
        public Builder defaultViewInclusion(boolean include) {
            this.defaultViewInclusion = include;
            return this;
        }

        /**
         * Build the mapper with all registered mappings and bridges.
         * Types not pre-registered will still fall back to {@code Class.forName()}
         * discovery and reflection-based mapping.
         *
         * @return a new thread-safe JqMapper
         */
        public JqMapper build() {
            MappingDefaults defaults = (namingStrategy == null && inclusion == null
                    && !sortPropertiesAlphabetically && defaultTimeZone == null)
                    ? MappingDefaults.DEFAULTS
                    : new MappingDefaults(namingStrategy, inclusion,
                            sortPropertiesAlphabetically, defaultTimeZone);
            JqMapper mapper = new JqMapper(List.copyOf(bridges), failOnUnknownProperties,
                    wrapRootValue, unwrapRootValue, prettyPrint, parseOptions,
                    acceptCaseInsensitiveProperties, acceptCaseInsensitiveEnums,
                    readUnknownEnumValuesAsNull, acceptSingleValueAsArray,
                    failOnNullForPrimitives, orderMapEntriesByKeys,
                    writeDatesAsTimestamps, failOnEmptyBeans, generatedMappingsEnabled,
                    useRegisteredFastPaths, defaultViewInclusion, defaults,
                    java.util.Map.copyOf(registeredConverters), java.util.Map.copyOf(mixins),
                    java.util.List.copyOf(mappings),
                    java.util.Map.copyOf(polyFamilies), java.util.Map.copyOf(keyFamilies));
            if (mapper.generatedMappingsAllowed() || useRegisteredFastPaths) {
                for (var m : mappings) {
                    if (mapper.gatedType(m.type())) continue;
                    mapper.cache.put(m.type(), new LastHit(m.type(),
                            wrapId(wrapPoly(m, mapper.bridges), mapper.bridges)));
                }
                for (var b : enumBindings) {
                    if (mapper.gatedType(b.type())) continue;
                    mapper.compiledEnums.put(b.type(), b);
                }
            }
            for (var r : directReaders) {
                if (mapper.directReaders.putIfAbsent(r.type(), r) != null) {
                    throw new JqMapperException(
                            "Duplicate direct reader for " + r.type().getName());
                }
            }
            for (var e : directListReaders) {
                if (mapper.directListReaders.putIfAbsent(e.elementType(), e.reader()) != null) {
                    throw new JqMapperException(
                            "Duplicate direct list reader for " + e.elementType().getName());
                }
            }
            for (var e : directArrayReaders) {
                if (mapper.directArrayReaders.putIfAbsent(e.elementType(), e.reader()) != null) {
                    throw new JqMapperException(
                            "Duplicate direct array reader for " + e.elementType().getName());
                }
            }
            for (var family : polyFamilies.entrySet()) {
                if (mapper.gatedType(family.getKey())) continue;
                mapper.cache.put(family.getKey(), new LastHit(family.getKey(),
                        new PolyMapping<>(family.getKey(), family.getValue())));
            }
            for (var family : keyFamilies.entrySet()) {
                if (mapper.gatedType(family.getKey())) continue;
                mapper.cache.put(family.getKey(), new LastHit(family.getKey(),
                        new KeyPolyMapping<>(family.getKey(), family.getValue())));
            }
            return mapper;
        }

        /**
         * Wrap a pre-registered generated mapping for polymorphic family
         * membership (same rule as discovery-time wrapping, so both paths
         * agree regardless of registration order).
         */
        @SuppressWarnings({"unchecked", "rawtypes"})
        private static GeneratedMapping<?> wrapPoly(GeneratedMapping<?> mapping, List<AnnotationBridge> bridges) {
            PolySerInfo serInfo = PolyMapping.resolvePolyMember(mapping.type(), bridges);
            if (serInfo == null) return mapping;
            return new PolyGeneratedWrapper<>((GeneratedMapping<Object>) mapping, serInfo);
        }

        /**
         * Wrap a pre-registered generated mapping for identity binding
         * (same rule as discovery-time wrapping, so both paths agree
         * regardless of registration order).
         */
        @SuppressWarnings({"unchecked", "rawtypes"})
        private static GeneratedMapping<?> wrapId(GeneratedMapping<?> mapping, List<AnnotationBridge> bridges) {
            IdInfo idInfo = IdInfo.resolve(mapping.type(), bridges);
            if (idInfo == null) return mapping;
            return new IdGeneratedWrapper<>((GeneratedMapping<Object>) mapping, idInfo);
        }
    }

    /**
     * Deserialize a JqValue to a Java record.
     *
     * <p>Each record component is extracted from the input using a compiled jq
     * expression (default: {@code .fieldName}) and converted to the target Java type.
     * Missing fields receive their Java default value ({@code null} for reference types,
     * {@code 0} for numeric primitives, {@code false} for booleans).</p>
     *
     * @param value the JqValue to deserialize (typically a JqObject)
     * @param type  the target record class
     * @param <T>   the target type
     * @return a new instance of the record class with fields populated from the JqValue
     * @throws JqMapperException if mapping fails (type not a record, conversion error, etc.)
     */
    public <T> T fromJqValue(JqValue value, Class<T> type) {
        // Nested calls (collection elements, nested records) share the
        // ambient scope: skip the depth bookkeeping the owner already does.
        IdentityScope scope = IdentityScope.enterOwned();
        if (scope == null) return fromJqValueInner(value, type);
        try {
            return fromJqValueInner(value, type);
        } finally {
            scope.close();
        }
    }

    /**
     * Compile the immutable binding schema for a concrete type.
     *
     * <p>The schema describes wire names, required presence, conversions and
     * construction for the type under this mapper's bridge configuration. It
     * feeds build-time generation of direct byte-to-record readers (issue
     * #170); it never changes what the mapper accepts.</p>
     *
     * @param type the bound type
     * @param <T>  the target type
     * @return the immutable schema
     * @throws JqMapperException for invalid mapping configuration
     */
    public <T> BindingSchema bindingSchemaFor(Class<T> type) {
        return BindingSchema.forType(type, this);
    }

    /**
     * Compile the immutable binding schema for a possibly generic type.
     *
     * @param type the bound type (a {@code Class} or parameterized type)
     * @return the immutable schema
     * @throws JqMapperException for invalid mapping configuration
     */
    public BindingSchema bindingSchemaFor(Type type) {
        return BindingSchema.forType(type, this);
    }

    /**
     * Compile the immutable serialization schema for a concrete class under
     * this mapper's bridges and defaults.
     *
     * @param type the mapped class
     * @param <T>  the target type
     * @return the immutable serialization schema
     */
    public <T> SerializationSchema serializationSchemaFor(Class<T> type) {
        return SerializationSchema.forType(type, this);
    }

    /**
     * Look up the build-time generated direct reader for a type.
     *
     * @param type the bound type
     * @param <T>  the target type
     * @return the registered reader, or null when the type keeps the
     *         existing strict parse-plus-map path
     */
    @SuppressWarnings("unchecked")
    public <T> DirectReader<T> directReaderFor(Class<T> type) {
        if (!directReadersAllowed || type == null) return null;
        DirectReader<T> reader = (DirectReader<T>) directReaders.get(type);
        // Registry/mix-in gate (issues #288): registered-converter and
        // mixed-in types must not bind through a raw-bytes reader on any
        // path — the strict routes fall back to the tree, which resolves
        // ConverterMapping or the mix-in-aware ClassMapping.
        if (reader == null || gatedType(type)) return null;
        return reader;
    }

    /**
     * Whether a type must bypass raw direct readers: a registered
     * converter owns its wire form on every path, and a mix-in's metadata
     * is invisible to bakes-time readers (issue #288 review).
     */
    private boolean gatedType(Class<?> type) {
        return (hasRegisteredConverters && registeredConverters.containsKey(type))
                || (hasBridgeTypeConverters && bridgeTypeConverterFor(type) != null)
                || (hasMixIns && mixins.containsKey(type));
    }

    /**
     * Look up the build-time generated list reader for a {@code List<E>}
     * document by element type.
     *
     * @param elementType the element type
     * @param <E>         the element type
     * @return the registered list reader, or null when {@code List<E>}
     *         keeps the existing strict parse-plus-map path
     */
    @SuppressWarnings("unchecked")
    public <E> DirectReader<List<E>> directListReaderFor(Class<E> elementType) {
        if (!directReadersAllowed || elementType == null) return null;
        DirectReader<List<E>> reader = (DirectReader<List<E>>) directListReaders.get(elementType);
        if (reader == null || gatedType(elementType)) return null;
        return reader;
    }

    /**
     * Look up the build-time generated array reader for an {@code E[]}
     * document by element type.
     *
     * @param elementType the element type
     * @param <E>         the element type
     * @return the registered array reader, or null when {@code E[]}
     *         keeps the existing strict parse-plus-map path
     */
    @SuppressWarnings("unchecked")
    public <E> DirectReader<E[]> directArrayReaderFor(Class<E> elementType) {
        if (!directReadersAllowed || elementType == null) return null;
        DirectReader<E[]> reader = (DirectReader<E[]>) directArrayReaders.get(elementType);
        if (reader == null || gatedType(elementType)) return null;
        return reader;
    }

    /**
     * Resolve the effective direct reader for {@code type}: explicit builder /
     * Quarkus registration takes priority, followed by the compile-time
     * {@link GeneratedMapping#directReader()} emitted by
     * {@code jjq-mapper-processor}. Unmappable targets (JDK scalars and
     * friends) yield null instead of throwing, keeping the lookup
     * side-effect-free for callers that fall back to the generic route.
     */
    private static boolean isDirectTypeConverterClass(Class<?> type, TypeConverter.Kind kind) {
        return (kind != TypeConverter.Kind.RECORD && kind != TypeConverter.Kind.DEFAULT)
                || type == Object.class;
    }

    @SuppressWarnings("unchecked")
    <T> DirectReader<T> resolveDirectReader(Class<T> type) {
        if (!directReadersAllowed) return null;
        // Built-in scalar/JDK/collection kinds: no direct-reader attempt;
        // getMapping below would fail privateLookupIn for dates, strings, etc.
        if (isDirectTypeConverterClass(type, TypeConverter.resolveKind(type, type))) {
            return null;
        }
        // Gated lookup (issue #288 review): go through directReaderFor so
        // registered converters and mix-ins keep winning over explicit
        // reader registrations.
        DirectReader<T> registered = directReaderFor(type);
        if (registered != null) return registered;
        if (!fastPathsAllowed || type.isPrimitive() || type.isArray()
                || type.isInterface() || type.isEnum()
                || type == String.class || type == Object.class) {
            return null;
        }
        Mapping<T> mapping;
        try {
            mapping = getMapping(type);
        } catch (JqMapperException e) {
            return null;
        }
        if (mapping instanceof GeneratedMapping<T> gen) {
            return gen.directReader();
        }
        return null;
    }

    /**
     * Deserialize already-buffered JSON bytes strictly to a Java type,
     * consulting the registered {@link DirectReader}s first: single types
     * by class (exactly {@link #fromJsonStrict(byte[], Class)}),
     * {@code java.util.List<E>} targets by the element's list reader, and
     * {@code E[]} targets by the element's array reader. Anything without
     * a reader — or outside a reader's canonical fast path — takes the
     * generic strict parse-plus-bind route below, so accepted inputs and
     * error behavior are identical with or without readers. Other
     * parameterized types always take the generic route (their tree
     * binding builds the exact declared collection shape, which no
     * reader replaces).
     *
     * @param json the JSON bytes to parse and deserialize (may be empty)
     * @param type the target type ({@code Class}, {@code List<E>} or
     *             {@code E[]})
     * @param <T>  the target type
     * @return the bound value, or null for empty or JSON-null input
     * @throws IllegalArgumentException on malformed input (positions included)
     * @throws JqMapperException on binding failures (paths included)
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public <T> T fromJsonStrict(byte[] json, Type type) {
        if (unwrapRootValue) {
            if (json.length == 0) return (T) TypeConverter.missingValue(type);
            return fromUnwrapped(JqValues.parseStrict(json, strictParseOptions()), type);
        }
        if (type instanceof Class<?> raw && raw.isArray()) {
            Class<?> element = raw.getComponentType();
            if (json.length > 0 && !element.isPrimitive() && !hasDeserTypeOverrideFor(raw, raw)) {
                DirectReader<?> reader = directArrayReaderFor(element);
                if (reader != null) {
                    try {
                        return (T) reader.read(json, this);
                    } catch (DirectReadFallbackException e) {
                        if (e.hasPartialState()) {
                            return (T) completePartialArray(json, (Class) element, e, true);
                        }
                        // Fall through to the generic route.
                    }
                } else {
                    DirectReader<?> elemReader = resolveDirectReader(element);
                    if (elemReader != null) {
                        try {
                            return (T) DirectReader.readArray(json, (Class) element, (DirectReader) elemReader, this);
                        } catch (DirectReadFallbackException e) {
                            if (e.hasPartialState()) {
                                return (T) completePartialArray(json, (Class) element, e, true);
                            }
                            // Fall through to the generic route.
                        }
                    } else {
                        ClassMapping<?> elemMapping = resolveReflectionDirectRead(element);
                        if (elemMapping != null) {
                            try {
                                return (T) elemMapping.readDirectArray(json, 0, json.length,
                                        (Class) element, this);
                            } catch (DirectReadFallbackException e) {
                                if (e.hasPartialState()) {
                                    return (T) completePartialArray(json, (Class) element, e, true);
                                }
                                // Fall through to the generic route.
                            }
                        }
                    }
                }
            }
        }
        if (type instanceof Class<?> raw
                && !raw.isPrimitive() && !raw.isInterface()
                && TypeConverter.routesThroughMapping(raw)) {
            return (T) fromJsonStrict(json, (Class) raw);
        }
        if (type instanceof ParameterizedType parameterized
                && parameterized.getRawType() == java.util.List.class
                && parameterized.getActualTypeArguments().length == 1
                && parameterized.getActualTypeArguments()[0] instanceof Class<?> element) {
            if (json.length > 0 && !hasDeserTypeOverrideFor(parameterized, java.util.List.class)) {
                DirectReader<List<?>> reader = directListReaderFor((Class) element);
                if (reader != null) {
                    try {
                        return (T) reader.read(json, this);
                    } catch (DirectReadFallbackException e) {
                        if (e.hasPartialState()) {
                            return (T) completePartialList(json, (Class) element, e, true);
                        }
                        // Fall through to the generic route.
                    }
                } else {
                    DirectReader<?> elemReader = resolveDirectReader(element);
                    if (elemReader != null) {
                        try {
                            return (T) DirectReader.readList(json, (DirectReader) elemReader, this);
                        } catch (DirectReadFallbackException e) {
                            if (e.hasPartialState()) {
                                return (T) completePartialList(json, (Class) element, e, true);
                            }
                            // Fall through to the generic route.
                        }
                    } else {
                        ClassMapping<?> elemMapping = resolveReflectionDirectRead(element);
                        if (elemMapping != null) {
                            try {
                                return (T) elemMapping.readDirectList(json, this);
                            } catch (DirectReadFallbackException e) {
                                if (e.hasPartialState()) {
                                    return (T) completePartialList(json, (Class) element, e, true);
                                }
                                // Fall through to the generic route.
                            }
                        }
                    }
                }
            }
        }
        if (json.length == 0) return (T) TypeConverter.missingValue(type);
        JqValue value = JqValues.parseStrict(json, strictParseOptions());
        if (value instanceof JqNull) return (T) TypeConverter.missingValue(type);
        return fromJqValue(value, type);
    }

    /**
     * Finish a list direct read that fell back after constructing one or more
     * elements (or after a user constructor/setter threw): parse the full
     * document first (preserving syntax-before-binding precedence), then bind
     * only the remaining tail so earlier elements are never constructed twice
     * (issue #261).
     */
    @SuppressWarnings("unchecked")
    private <E> List<E> completePartialList(byte[] json, Class<E> elementType,
                                            DirectReadFallbackException fallback,
                                            boolean strict) {
        JqValue value = strict ? JqValues.parseStrict(json, strictParseOptions()) : JqValues.parse(json);
        if (value instanceof JqNull) return null;
        if (!(value instanceof io.hyperfoil.tools.jjq.value.JqArray arr)) {
            throw TypeConverter.mismatch(JqValue.Type.ARRAY,
                    "array for List<" + elementType.getSimpleName() + ">", value);
        }
        List<E> prefix = (List<E>) fallback.partialElements();
        int start = prefix != null ? prefix.size() : 0;
        JqMapperException failure = fallback.partialElementFailure();
        if (failure != null) {
            throw failure.prependPath(start);
        }
        List<E> list = prefix != null ? prefix : new java.util.ArrayList<>(arr.size());
        TypeConverter.Kind innerKind = TypeConverter.resolveKind(elementType, elementType);
        IdentityScope scope = IdentityScope.enterOwned();
        try {
            for (int i = start; i < arr.size(); i++) {
                try {
                    list.add((E) TypeConverter.convert(arr.get(i), innerKind, elementType, elementType, this));
                } catch (JqMapperException e) {
                    throw e.prependPath(i);
                }
            }
        } finally {
            if (scope != null) scope.close();
        }
        return list;
    }

    @SuppressWarnings("unchecked")
    private <E> E[] completePartialArray(byte[] json, Class<E> elementType,
                                         DirectReadFallbackException fallback,
                                         boolean strict) {
        List<E> list = completePartialList(json, elementType, fallback, strict);
        if (list == null) return null;
        E[] array = (E[]) java.lang.reflect.Array.newInstance(elementType, list.size());
        return list.toArray(array);
    }

    /**
     * Deserialize already-buffered JSON bytes strictly to a Java type,
     * consulting the registered {@link DirectReader} first (issue #174).
     *
     * <p>When a direct reader is registered for the type it decodes the
     * document without building a {@code JqValue} tree; anything outside
     * its canonical fast path falls back to the generic route below, so
     * accepted inputs and error behavior are identical with or without a
     * reader. Types without a reader — collections, maps, arrays,
     * polymorphic families and unaccelerated records — always take the
     * generic route: strict parse of the whole document, then bind.</p>
     *
     * <p>Strictness matches the REST contract and differs from the lenient
     * {@link #fromJson} overloads on purpose: trailing content, malformed
     * JSON, duplicate keys and binding failures all throw instead of
     * tolerating. Empty input and JSON null bind a {@code null} reference,
     * mirroring Jackson — except {@code Optional} targets, which bind
     * {@link java.util.Optional#empty()} (issue #296).</p>
     *
     * @param json the JSON bytes to parse and deserialize (may be empty)
     * @param type the target type
     * @param <T>  the target type
     * @return the bound value, null for empty/JSON-null references, or an
     *         empty optional for {@code Optional} targets
     * @throws IllegalArgumentException on malformed input (positions included)
     * @throws JqMapperException on binding failures (paths included)
     */
    public <T> T fromJsonStrict(byte[] json, Class<T> type) {
        if (json.length == 0) return (T) TypeConverter.missingValue(type);
        if (unwrapRootValue) return fromUnwrapped(JqValues.parseStrict(json, strictParseOptions()), type);
        // Explicit registration consults first and needs no mapping
        // resolution on a hit: registered readers may cover targets
        // getMapping cannot serve (classes without a no-arg constructor,
        // Native Image types without reflection metadata).
        // Wire scalars (issue #289): TypeConverter owns the wire form; parse
        // + convert directly, no mapping or reader resolution.
        if (type.isArray() && !type.getComponentType().isPrimitive()) {
            return fromJsonStrict(json, (Type) type);
        }
        TypeConverter.Kind scalarKind = TypeConverter.resolveKind(type, type);
        if (isDirectTypeConverterClass(type, scalarKind)) {
            return fromJqValue(JqValues.parseStrict(json, strictParseOptions()), type);
        }
        DirectReader<T> reader = directReaderFor(type);
        Mapping<T> mapping = null;
        if (reader == null) {
            // One mapping resolution serves the generated reader, the
            // reflection direct-read plan (#230) and the document-read
            // below. Enums and other non-mapping targets skip the rest
            // (enum binding runs in fromJqValue, and getMapping would fail
            // their no-constructor shape).
            mapping = type.isPrimitive() || type.isArray() || type.isInterface()
                    || type.isEnum() ? null : getMapping(type);
            if (fastPathsAllowed
                    && mapping instanceof GeneratedMapping<T> gen) {
                reader = gen.directReader();
            }
        }
        if (reader != null) {
            try {
                return reader.read(json, this);
            } catch (DirectReadFallbackException e) {
                if (e.partialElementFailure() != null) {
                    JqValues.parseStrict(json, strictParseOptions());
                    throw e.partialElementFailure();
                }
                // Fall through to the generic route: it reproduces today's
                // exact behavior for coercions, binding errors and syntax
                // errors alike (syntax first, since binding runs on a fully
                // parsed document there).
            }
        }
        return fromJsonStrictTail(json, type, mapping);
    }

    /**
     * Post-reader routes shared by the whole-array and slice entry points:
     * mapping resolution (when the reader attempt found none), the
     * reflection direct-read plan (#230), the document-read, and the tree
     * fallback. Slice entry points pass an owned slice copy so these
     * retaining routes never see a borrowed array — and never retry the
     * reader, preserving the whole-array route's single-invocation
     * contract on fallback.
     */
    private <T> T fromJsonStrictTail(byte[] json, Class<T> type, Mapping<T> mapping) {
        // A registered reader that fell back still owes the hooks below a
        // mapping resolution (the reflection plan and document-read apply).
        if (mapping == null && !type.isPrimitive() && !type.isArray()
                && !type.isInterface() && !type.isEnum()) {
            mapping = getMapping(type);
        }
        // Reflection direct read (issue #230): canonical documents decode
        // through the cursor without the JqValue tree; anything else falls
        // back to the routes below, which reproduce today's behavior.
        if (reflectionDirectReadAllowed
                && mapping instanceof ClassMapping<T> cm && cm.supportsDirectRead()) {
            try {
                return cm.readDirect(json, this);
            } catch (DirectReadFallbackException e) {
                if (e.partialElementFailure() != null) {
                    JqValues.parseStrict(json, strictParseOptions());
                    throw e.partialElementFailure();
                }
                // Fall through to the generic route below.
            }
        }
        return fromJsonStrictPostDirect(json, type, mapping);
    }

    private <T> T fromJsonStrictPostDirect(byte[] json, Class<T> type, Mapping<T> mapping) {
        // Sparse @JqField projection records: parse strictly into a zero-ref
        // JqDocument tape (SIMD-accelerated with jjq-vector) and extract fields
        // directly off the tape instead of building a full JqValue tree.
        if (fastPathsAllowed && !failOnUnknownProperties
                && mapping instanceof GeneratedMapping<T> gen
                && gen.supportsDocumentRead()) {
            JqDocument doc = JqValues.parseDocumentStrict(json, strictParseOptions());
            if (doc.type() == JqValue.Type.NULL) return null;
            T mapped = gen.fromDocument(doc, this);
            if (mapped != null) return mapped;
            return fromJqValue(doc.toJqValue(), type);
        }
        JqValue value = JqValues.parseStrict(json, strictParseOptions());
        if (value instanceof JqNull) return null;
        return fromJqValue(value, type);
    }

    /**
     * Slice variant of {@link #fromJsonStrict(byte[], Class)} (issue #270):
     * decodes the document in {@code json[offset, offset + length)}.
     *
     * <p>When a direct reader with positional decoding is available
     * (compile-time generated readers implement {@code readAt}), the slice
     * is decoded in place with <b>zero copy</b> — callers may pass a
     * borrowed buffer (e.g. a heap-backed Netty {@code ByteBuf}'s array),
     * since generated readers materialize every value and never retain the
     * input. Every other route — reader fallback, reflection plans,
     * document reads, tree parses — copies the slice once and takes the
     * existing whole-array path, because those routes retain the input
     * array (deferred strings, tape documents). Empty or whitespace-only
     * input binds null, mirroring the whole-array contract.</p>
     *
     * @param json   the buffer holding the document
     * @param offset the slice start
     * @param length the slice length
     * @param type   the target type
     * @param <T>    the target type
     * @return the bound value, or null for empty or JSON-null input
     * @throws IllegalArgumentException on malformed input (positions
     *         relative to the slice start, as
     *         {@link JqValues#parseStrict(byte[], int, int, ParseOptions)})
     * @throws JqMapperException on binding failures (paths included)
     */
    public <T> T fromJsonStrict(byte[] json, int offset, int length, Class<T> type) {
        java.util.Objects.requireNonNull(json, "json");
        java.util.Objects.checkFromIndexSize(offset, length, json.length);
        ParseOptions opts = strictParseOptions();
        if (opts.maxRecordSize() >= 0 && length > opts.maxRecordSize()) {
            JqValues.parseStrict(json, offset, length, opts);
        }
        if (length == 0) return (T) TypeConverter.missingValue(type);
        if (unwrapRootValue) {
            return fromUnwrapped(JqValues.parseStrict(copySlice(json, offset, length),
                    strictParseOptions()), type);
        }
        // Wire scalars (issue #289): same bypass as the whole-array route,
        // but only AFTER the bounds and empty-slice contracts above.
        if (type.isArray() && !type.getComponentType().isPrimitive()) {
            return fromJsonStrict(json, offset, length, (Type) type);
        }
        TypeConverter.Kind scalarKind = TypeConverter.resolveKind(type, type);
        if (isDirectTypeConverterClass(type, scalarKind)) {
            return fromJqValue(JqValues.parseStrict(copySlice(json, offset, length), strictParseOptions()), type);
        }
        // Mirror the whole-array route: registered reader first, then the
        // generated reader from an upfront mapping resolution.
        DirectReader<T> reader = directReaderFor(type);
        Mapping<T> mapping = null;
        if (reader == null) {
            mapping = type.isPrimitive() || type.isArray() || type.isInterface()
                    || type.isEnum() ? null : getMapping(type);
            if (fastPathsAllowed
                    && mapping instanceof GeneratedMapping<T> gen) {
                reader = gen.directReader();
            }
        }
        if (reader != null) {
            try {
                // Generated readers decode the slice in place with the same
                // framing as the whole-array read (end-of-input check ahead
                // of every required check and constructor, #260); custom
                // readers fall back to the default copy-and-delegate.
                return reader.read(json, offset, length, this);
            } catch (DirectReadFallbackException e) {
                if (e.partialElementFailure() != null) {
                    JqValues.parseStrict(json, offset, length, strictParseOptions());
                    throw e.partialElementFailure();
                }
                // Fall through to the post-reader routes below — no reader
                // retry, preserving the single-invocation contract.
            }
        }
        if (mapping == null && !type.isPrimitive() && !type.isArray()
                && !type.isInterface() && !type.isEnum()) {
            mapping = getMapping(type);
        }
        // Reflection direct read decodes slices zero-copy in place, avoiding
        // copySlice() completely on the canonical happy path.
        if (reflectionDirectReadAllowed
                && mapping instanceof ClassMapping<T> cm && cm.supportsDirectRead()) {
            try {
                return cm.readDirect(json, offset, length, this);
            } catch (DirectReadFallbackException e) {
                if (e.partialElementFailure() != null) {
                    JqValues.parseStrict(json, offset, length, strictParseOptions());
                    throw e.partialElementFailure();
                }
                // Fall through to the retaining routes below.
            }
        }
        return fromJsonStrictPostDirect(copySlice(json, offset, length), type, mapping);
    }

    /**
     * Slice variant of {@link #fromJsonStrict(byte[], Type)} (issue #270):
     * array and {@code List<E>} targets whose element reader supports
     * positional decoding run zero-copy over the slice (see
     * {@link #fromJsonStrict(byte[], int, int, Class)}); every other route
     * copies once and takes the existing whole-array path.
     *
     * @param json   the buffer holding the document
     * @param offset the slice start
     * @param length the slice length
     * @param type   the target type ({@code Class}, {@code List<E>} or
     *               {@code E[]})
     * @param <T>    the target type
     * @return the bound value, or null for empty or JSON-null input
     * @throws IllegalArgumentException on malformed input (positions included)
     * @throws JqMapperException on binding failures (paths included)
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public <T> T fromJsonStrict(byte[] json, int offset, int length, Type type) {
        java.util.Objects.requireNonNull(json, "json");
        java.util.Objects.checkFromIndexSize(offset, length, json.length);
        ParseOptions opts = strictParseOptions();
        if (opts.maxRecordSize() >= 0 && length > opts.maxRecordSize()) {
            JqValues.parseStrict(json, offset, length, opts);
        }
        if (length == 0) return (T) TypeConverter.missingValue(type);
        if (unwrapRootValue) {
            return fromUnwrapped(JqValues.parseStrict(copySlice(json, offset, length),
                    strictParseOptions()), type);
        }
        if (type instanceof Class<?> raw && raw.isArray()) {
            Class<?> element = raw.getComponentType();
            if (!element.isPrimitive() && !hasDeserTypeOverrideFor(raw, raw)) {
                DirectReader<?> reader = directArrayReaderFor(element);
                if (reader != null) {
                    try {
                        // Registered array readers (Quarkus generates these
                        // for every POST T[] endpoint) decode the slice
                        // natively; the default copies only when needed.
                        return (T) reader.read(json, offset, length, this);
                    } catch (DirectReadFallbackException e) {
                        if (e.hasPartialState()) {
                            return (T) completePartialArray(
                                    copySlice(json, offset, length), (Class) element, e, true);
                        }
                        // Fall through to the tree tail below — no retry.
                    }
                } else {
                    DirectReader<?> elemReader = resolveDirectReader(element);
                    if (elemReader != null) {
                        try {
                            return (T) DirectReader.readArray(json, offset, length,
                                    (Class) element, (DirectReader) elemReader, this);
                        } catch (DirectReadFallbackException e) {
                            if (e.hasPartialState()) {
                                return (T) completePartialArray(
                                        copySlice(json, offset, length), (Class) element, e, true);
                            }
                            // Fall through to the tree tail below.
                        }
                    } else {
                        ClassMapping<?> elemMapping = resolveReflectionDirectRead(element);
                        if (elemMapping != null) {
                            try {
                                return (T) elemMapping.readDirectArray(json, offset, length,
                                        (Class) element, this);
                            } catch (DirectReadFallbackException e) {
                                if (e.hasPartialState()) {
                                    return (T) completePartialArray(
                                            copySlice(json, offset, length), (Class) element, e, true);
                                }
                                // Fall through to the tree tail below.
                            }
                        }
                    }
                }
            }
        } else if (type instanceof ParameterizedType parameterized
                && parameterized.getRawType() == java.util.List.class
                && parameterized.getActualTypeArguments().length == 1
                && parameterized.getActualTypeArguments()[0] instanceof Class<?> element
                && !hasDeserTypeOverrideFor(parameterized, java.util.List.class)) {
            DirectReader<List<?>> reader = directListReaderFor((Class) element);
            if (reader != null) {
                try {
                    // Registered list readers (Quarkus generates these for
                    // every POST List<T> endpoint) decode the slice natively.
                    return (T) reader.read(json, offset, length, this);
                } catch (DirectReadFallbackException e) {
                    if (e.hasPartialState()) {
                        return (T) completePartialList(
                                copySlice(json, offset, length), (Class) element, e, true);
                    }
                    // Fall through to the tree tail below.
                }
            } else {
                DirectReader<?> elemReader = resolveDirectReader(element);
                if (elemReader != null) {
                    try {
                        return (T) DirectReader.readList(json, offset, length,
                                (DirectReader) elemReader, this);
                    } catch (DirectReadFallbackException e) {
                        if (e.hasPartialState()) {
                            return (T) completePartialList(
                                    copySlice(json, offset, length), (Class) element, e, true);
                        }
                        // Fall through to the tree tail below.
                    }
                } else {
                    ClassMapping<?> elemMapping = resolveReflectionDirectRead(element);
                    if (elemMapping != null) {
                        try {
                            return (T) elemMapping.readDirectList(json, offset, length, this);
                        } catch (DirectReadFallbackException e) {
                            if (e.hasPartialState()) {
                                return (T) completePartialList(
                                        copySlice(json, offset, length), (Class) element, e, true);
                            }
                            // Fall through to the tree tail below.
                        }
                    }
                }
            }
        } else if (type instanceof Class<?> raw
                && !raw.isPrimitive() && !raw.isInterface()
                && TypeConverter.routesThroughMapping(raw)) {
            return (T) fromJsonStrict(json, offset, length, (Class) raw);
        }
        // Tree tail on an owned slice copy (retaining route), mirroring the
        // whole-array Type route's final parse-and-bind without retrying
        // any reader.
        byte[] slice = copySlice(json, offset, length);
        JqValue value = JqValues.parseStrict(slice, strictParseOptions());
        if (value instanceof JqNull) return (T) TypeConverter.missingValue(type);
        return fromJqValue(value, type);
    }

    /** Owned copy of a byte slice, for routes that retain the input. */
    private static byte[] copySlice(byte[] json, int offset, int length) {
        return java.util.Arrays.copyOfRange(json, offset, offset + length);
    }

    @SuppressWarnings("unchecked")
    private <T> T fromJqValueInner(JqValue value, Class<T> type) {
        if (type.isEnum()) {
            // Enums have no mapping (no no-arg constructor): convert directly so
            // @JsonCreator creators and name-based binding work from any caller,
            // including generated code (issue #88.4).
            @SuppressWarnings("unchecked")
            T result = (T) TypeConverter.convert(value, TypeConverter.Kind.ENUM, type, type, this);
            return result;
        }
        // Concrete subclass of a generic superclass (issue #283): the
        // inherited fields' variables bind from the superclass declaration
        // (OrderPage extends Base<Order>). Entered only when the active
        // bindings are not already FOR this class — a caller that entered
        // parameterized bindings for it resolved the chain against actual
        // arguments, and a raw superchain enter would clobber them with
        // unresolved variables. Bindings for a different bean (an outer
        // generic context, e.g. inside a custom converter) do not block it.
        // Wire scalars (issue #289): byte[], char[], legacy dates, primitive
        // optionals, atomics, ByteBuffer, BitSet, and the string-coded value
        // types have no meaningful field mapping — TypeConverter owns their
        // wire forms. byte[] must especially not reach ArrayMapping (its wire
        // form is a Base64 string, not a JSON array).
        TypeConverter.Kind scalarKind = TypeConverter.resolveKind(type, type);
        if (isDirectTypeConverterClass(type, scalarKind)) {
            @SuppressWarnings("unchecked")
            T result = (T) TypeConverter.convert(value, scalarKind, type, type, this);
            return result;
        }
        if (TypeBindings.isActiveFor(type) || !TypeBindings.hasGenericSuperchain(type)) {
            return getMapping(type).fromJqValue(value, this);
        }
        TypeBindings token = TypeBindings.enterFor(type, type);
        try {
            return getMapping(type).fromJqValue(value, this);
        } finally {
            TypeBindings.leave(token);
        }
    }

    /**
     * Deserialize a JSON string to a Java record.
     * Routes through the byte path so registered {@link DirectReader}s and
     * the reflection direct-read plan apply (the parse copies to UTF-8
     * bytes either way — {@code parse(String)} always delegated to bytes).
     *
     * @param json the JSON string to parse and deserialize
     * @param type the target record class
     * @param <T>  the target type
     * @return a new instance of the record class
     */
    public <T> T fromJson(String json, Class<T> type) {
        return fromJson(json.getBytes(java.nio.charset.StandardCharsets.UTF_8), type);
    }

    /**
     * Deserialize JSON through the given view (issue #297).
     *
     * @param json the JSON document
     * @param type the target type
     * @param view the active view class, or null for unfiltered binding
     * @param <T>  the target type
     * @return the bound value
     */
    public <T> T fromJsonWithView(String json, Class<T> type, Class<?> view) {
        return withView(view).fromJson(json, type);
    }

    /**
     * Deserialize JSON bytes through the given view (issue #297).
     *
     * @param json the JSON bytes
     * @param type the target type
     * @param view the active view class, or null for unfiltered binding
     * @param <T>  the target type
     * @return the bound value
     */
    public <T> T fromJsonWithView(byte[] json, Class<T> type, Class<?> view) {
        return withView(view).fromJson(json, type);
    }

    /**
     * Deserialize JSON bytes through the given view with a generic type.
     *
     * @param json the JSON bytes
     * @param type the target type
     * @param view the active view class, or null for unfiltered binding
     * @param <T>  the target type
     * @return the bound value
     */
    public <T> T fromJsonWithView(byte[] json, Type type, Class<?> view) {
        return withView(view).fromJson(json, type);
    }

    /**
     * Deserialize a JSON string through the given view with a generic type.
     *
     * @param json the JSON document
     * @param type the target type
     * @param view the active view class, or null for unfiltered binding
     * @param <T>  the target type
     * @return the bound value
     */
    public <T> T fromJsonWithView(String json, Type type, Class<?> view) {
        return withView(view).fromJson(json, type);
    }

    /**
     * Deserialize a JSON byte array to a Java record.
     * Consults a registered {@link DirectReader} first (single-pass zero-tree
     * decoding on canonical JSON), falling back transparently to lenient
     * {@link JqValues#parse(byte[])} on any non-canonical or lenient input.
     *
     * @param json the JSON bytes to parse and deserialize
     * @param type the target record class
     * @param <T>  the target type
     * @return a new instance of the record class
     */
    public <T> T fromJson(byte[] json, Class<T> type) {
        if (json != null && json.length > 0) {
            if (unwrapRootValue) return fromUnwrapped(JqValues.parse(json), type);
            // Wire scalars (issue #289): no mapping or reader resolution.
            // fromJqValue routes through TypeConverter.convert with the
            // kind-specific wire form (Base64 byte[], ISO Date, raw-value
            // OptionalInt, ...).
            if (type.isArray() && !type.getComponentType().isPrimitive()) {
                return fromJson(json, (Type) type);
            }
            TypeConverter.Kind scalarKind = TypeConverter.resolveKind(type, type);
            if (isDirectTypeConverterClass(type, scalarKind)) {
                return fromJqValue(JqValues.parse(json), type);
            }
            // Explicit registration first, no mapping resolution on a hit
            // (see fromJsonStrict); one resolution otherwise serves the
            // generated reader, the reflection direct-read plan (#230) and
            // the document-read below.
            DirectReader<T> reader = directReaderFor(type);
            Mapping<T> mapping = null;
            if (reader == null) {
                mapping = type.isPrimitive() || type.isArray() || type.isInterface()
                        || type.isEnum() ? null : getMapping(type);
                if (fastPathsAllowed && mapping instanceof GeneratedMapping<T> gen) {
                    reader = gen.directReader();
                }
            }
            if (reader != null) {
                try {
                    return reader.read(json, this);
                } catch (DirectReadFallbackException e) {
                    if (e.partialElementFailure() != null) {
                        JqValues.parse(json);
                        throw e.partialElementFailure();
                    }
                    // Fall through to lenient parse + bind for lenient quirks.
                } catch (IllegalArgumentException e) {
                    // Fall through to lenient parse + bind for lenient quirks.
                }
            }
            // A registered reader that fell back still owes the hooks below
            // a mapping resolution (the reflection plan applies then).
            if (mapping == null && !type.isPrimitive() && !type.isArray()
                    && !type.isInterface() && !type.isEnum()) {
                mapping = getMapping(type);
            }
            // Reflection direct read (issue #230): same fallback contract —
            // non-canonical input re-runs the lenient route below.
            if (reflectionDirectReadAllowed
                && mapping instanceof ClassMapping<T> cm && cm.supportsDirectRead()) {
                try {
                    return cm.readDirect(json, this);
                } catch (DirectReadFallbackException e) {
                    if (e.partialElementFailure() != null) {
                        JqValues.parse(json);
                        throw e.partialElementFailure();
                    }
                    // Fall through to lenient parse + bind.
                } catch (IllegalArgumentException e) {
                    // Fall through to lenient parse + bind.
                }
            }
            if (fastPathsAllowed && !failOnUnknownProperties
                    && mapping instanceof GeneratedMapping<T> gen
                    && gen.supportsDocumentRead()) {
                T mapped = gen.fromJsonBytes(json, this);
                if (mapped != null) return mapped;
            }
        }
        return fromJqValue(JqValues.parse(json), type);
    }

    /**
     * Slice variant of {@link #fromJson(byte[], Class)}: decodes canonical
     * documents directly from {@code json[offset, offset + length)} without
     * copying the slice when a direct reader or reflection direct-read plan
     * handles the target, copying once only on tree fallback.
     *
     * @param json   the buffer holding the document
     * @param offset the slice start
     * @param length the slice length
     * @param type   the target class
     * @param <T>    the target type
     * @return the bound value
     */
    public <T> T fromJson(byte[] json, int offset, int length, Class<T> type) {
        java.util.Objects.requireNonNull(json, "json");
        java.util.Objects.checkFromIndexSize(offset, length, json.length);
        if (length == 0) return fromJqValue(JqValues.parse(new byte[0]), type);
        if (unwrapRootValue) {
            return fromUnwrapped(JqValues.parse(copySlice(json, offset, length)), type);
        }
        if (type.isArray() && !type.getComponentType().isPrimitive()) {
            return fromJson(json, offset, length, (Type) type);
        }
        TypeConverter.Kind scalarKind = TypeConverter.resolveKind(type, type);
        if (isDirectTypeConverterClass(type, scalarKind)) {
            return fromJqValue(JqValues.parse(copySlice(json, offset, length)), type);
        }
        DirectReader<T> reader = directReaderFor(type);
        Mapping<T> mapping = null;
        if (reader == null) {
            mapping = type.isPrimitive() || type.isArray() || type.isInterface()
                    || type.isEnum() ? null : getMapping(type);
            if (fastPathsAllowed && mapping instanceof GeneratedMapping<T> gen) {
                reader = gen.directReader();
            }
        }
        if (reader != null) {
            try {
                return reader.read(json, offset, length, this);
            } catch (DirectReadFallbackException e) {
                if (e.partialElementFailure() != null) {
                    JqValues.parse(copySlice(json, offset, length));
                    throw e.partialElementFailure();
                }
            } catch (IllegalArgumentException e) {
                // Fall through to lenient parse + bind.
            }
        }
        if (mapping == null && !type.isPrimitive() && !type.isArray()
                && !type.isInterface() && !type.isEnum()) {
            mapping = getMapping(type);
        }
        if (reflectionDirectReadAllowed
                && mapping instanceof ClassMapping<T> cm && cm.supportsDirectRead()) {
            try {
                return cm.readDirect(json, offset, length, this);
            } catch (DirectReadFallbackException e) {
                if (e.partialElementFailure() != null) {
                    JqValues.parse(copySlice(json, offset, length));
                    throw e.partialElementFailure();
                }
            } catch (IllegalArgumentException e) {
                // Fall through to lenient parse + bind.
            }
        }
        byte[] slice = copySlice(json, offset, length);
        if (fastPathsAllowed && !failOnUnknownProperties
                && mapping instanceof GeneratedMapping<T> gen
                && gen.supportsDocumentRead()) {
            T mapped = gen.fromJsonBytes(slice, this);
            if (mapped != null) return mapped;
        }
        return fromJqValue(JqValues.parse(slice), type);
    }

    /**
     * Deserialize a pre-parsed {@link JqDocument} into a Java type.
     *
     * <p>For {@code @JqMapped} records with compile-time on-demand
     * {@code @JqField} projections, evaluates each field directly against the
     * primitive {@code long[]} tape without materializing the full
     * {@link JqValue} tree. All other types fall back to
     * {@code fromJqValue(doc.toJqValue(), type)}.</p>
     *
     * @param doc  the tape-backed JSON document
     * @param type the target Java class
     * @param <T>  the target type
     * @return the deserialized instance, or {@code null} for JSON null
     */
    public <T> T fromDocument(JqDocument doc, Class<T> type) {
        if (doc == null || doc.type() == JqValue.Type.NULL) return null;
        if (unwrapRootValue) return fromUnwrapped(doc.toJqValue(), type);
        // Wire scalars (issue #289): no mapping resolution.
        if (isDirectTypeConverterClass(type, TypeConverter.resolveKind(type, type))) {
            return fromJqValue(doc.toJqValue(), type);
        }
        if (fastPathsAllowed && !failOnUnknownProperties
                && !type.isPrimitive() && !type.isArray()
                && !type.isInterface() && !type.isEnum()
                && getMapping(type) instanceof GeneratedMapping<T> gen
                && gen.supportsDocumentRead()) {
            T mapped = gen.fromDocument(doc, this);
            if (mapped != null) return mapped;
        }
        return fromJqValue(doc.toJqValue(), type);
    }

    /**
     * Stream NDJSON / concatenated JSON records from {@code in} directly into
     * typed Java objects in O(single-record) memory without calling
     * {@code readAllBytes()}. Closing the returned stream closes {@code in}.
     */
    public <T> java.util.stream.Stream<T> streamFromJson(java.io.InputStream in, Class<T> type) {
        return streamMapped(JqValues.stream(in), type, null, null);
    }

    /**
     * Strict variant of {@link #streamFromJson(java.io.InputStream, Class)}
     * with {@link #strictParseOptions()}. Closing the returned stream closes {@code in}.
     */
    public <T> java.util.stream.Stream<T> streamFromJsonStrict(java.io.InputStream in, Class<T> type) {
        return streamFromJsonStrict(in, type, strictParseOptions());
    }

    /**
     * Strict variant of {@link #streamFromJson(java.io.InputStream, Class)}
     * with explicit {@link ParseOptions}. Closing the returned stream closes {@code in}.
     */
    public <T> java.util.stream.Stream<T> streamFromJsonStrict(java.io.InputStream in, Class<T> type,
                                                               ParseOptions options) {
        java.util.Objects.requireNonNull(options, "options");
        return streamMapped(JqValues.streamStrict(in, options), type, options, null);
    }

    /**
     * Stream newline-delimited JSON (JSON Lines) records from {@code in} into
     * typed Java objects using lenient parsing. Blank lines are skipped.
     * Closing the returned stream closes {@code in}.
     */
    public <T> java.util.stream.Stream<T> streamLinesFromJson(java.io.InputStream in, Class<T> type) {
        return streamMapped(JqValues.streamLines(in), type, null, null);
    }

    /**
     * Lenient newline-delimited JSON stream with damaged-line recovery: lines
     * failing parsing are reported to {@code onError} with their 1-based line
     * number and skipped so subsequent lines continue cleanly.
     */
    public <T> java.util.stream.Stream<T> streamLinesFromJson(java.io.InputStream in, Class<T> type,
                                                              JsonStreamReader.LineErrorHandler onError) {
        java.util.Objects.requireNonNull(onError, "onError");
        return streamMapped(JqValues.streamLines(in), type, null, onError);
    }

    /**
     * Strictly stream newline-delimited JSON (JSON Lines) records from {@code in}
     * using {@link #strictParseOptions()}. Closing the returned stream closes {@code in}.
     */
    public <T> java.util.stream.Stream<T> streamLinesFromJsonStrict(java.io.InputStream in, Class<T> type) {
        return streamLinesFromJsonStrict(in, type, strictParseOptions());
    }

    /**
     * Strictly stream newline-delimited JSON (JSON Lines) records from {@code in}
     * with explicit {@link ParseOptions}. Closing the returned stream closes {@code in}.
     */
    public <T> java.util.stream.Stream<T> streamLinesFromJsonStrict(java.io.InputStream in, Class<T> type,
                                                                    ParseOptions options) {
        java.util.Objects.requireNonNull(options, "options");
        return streamMapped(JqValues.streamLinesStrict(in, options), type, options, null);
    }

    /**
     * Strictly stream newline-delimited JSON (JSON Lines) records using
     * {@link #strictParseOptions()}, reporting damaged lines to {@code onError}
     * and continuing with subsequent lines.
     */
    public <T> java.util.stream.Stream<T> streamLinesFromJsonStrict(java.io.InputStream in, Class<T> type,
                                                                    JsonStreamReader.LineErrorHandler onError) {
        return streamLinesFromJsonStrict(in, type, strictParseOptions(), onError);
    }

    /**
     * Strictly stream newline-delimited JSON (JSON Lines) records with explicit
     * {@link ParseOptions}, reporting damaged lines to {@code onError} and
     * continuing with subsequent lines.
     */
    public <T> java.util.stream.Stream<T> streamLinesFromJsonStrict(java.io.InputStream in, Class<T> type,
                                                                    ParseOptions options,
                                                                    JsonStreamReader.LineErrorHandler onError) {
        java.util.Objects.requireNonNull(options, "options");
        java.util.Objects.requireNonNull(onError, "onError");
        return streamMapped(JqValues.streamLinesStrict(in, options), type, options, onError);
    }

    /**
     * Stream elements of a single large top-level JSON array ({@code [...]})
     * directly into typed Java objects in O(single-element) memory without
     * buffering the full array. Closing the returned stream closes {@code in}.
     */
    public <T> java.util.stream.Stream<T> streamArrayFromJson(java.io.InputStream in, Class<T> type) {
        return streamMapped(JqValues.streamArray(in), type, null, null);
    }

    /**
     * Strict variant of {@link #streamArrayFromJson(java.io.InputStream, Class)}
     * with {@link #strictParseOptions()}. Closing the returned stream closes {@code in}.
     */
    public <T> java.util.stream.Stream<T> streamArrayFromJsonStrict(java.io.InputStream in, Class<T> type) {
        return streamArrayFromJsonStrict(in, type, strictParseOptions());
    }

    /**
     * Strict variant of {@link #streamArrayFromJson(java.io.InputStream, Class)}
     * with explicit {@link ParseOptions}. Closing the returned stream closes {@code in}.
     */
    public <T> java.util.stream.Stream<T> streamArrayFromJsonStrict(java.io.InputStream in, Class<T> type,
                                                                    ParseOptions options) {
        java.util.Objects.requireNonNull(options, "options");
        return streamMapped(JqValues.streamArrayStrict(in, options), type, options, null);
    }

    /**
     * Generic {@link Type} variant of {@link #streamFromJson(java.io.InputStream, Class)}
     * (issue #294). Closing the returned stream closes {@code in}.
     */
    public <T> java.util.stream.Stream<T> streamFromJson(java.io.InputStream in, Type type) {
        return streamMappedType(JqValues.stream(in), type, null, null);
    }

    /**
     * Strict generic {@link Type} variant of {@link #streamFromJson(java.io.InputStream, Type)}
     * using {@link #strictParseOptions()}. Closing the returned stream closes {@code in}.
     */
    public <T> java.util.stream.Stream<T> streamFromJsonStrict(java.io.InputStream in, Type type) {
        return streamFromJsonStrict(in, type, strictParseOptions());
    }

    /**
     * Strict generic {@link Type} variant of {@link #streamFromJson(java.io.InputStream, Type)}
     * with explicit {@link ParseOptions}. Closing the returned stream closes {@code in}.
     */
    public <T> java.util.stream.Stream<T> streamFromJsonStrict(java.io.InputStream in, Type type,
                                                               ParseOptions options) {
        java.util.Objects.requireNonNull(options, "options");
        return streamMappedType(JqValues.streamStrict(in, options), type, options, null);
    }

    /** Generic {@link Type} variant of {@link #streamLinesFromJson(java.io.InputStream, Class)}. */
    public <T> java.util.stream.Stream<T> streamLinesFromJson(java.io.InputStream in, Type type) {
        return streamMappedType(JqValues.streamLines(in), type, null, null);
    }

    /** Generic {@link Type} variant of {@link #streamLinesFromJson(java.io.InputStream, Class, JsonStreamReader.LineErrorHandler)}. */
    public <T> java.util.stream.Stream<T> streamLinesFromJson(java.io.InputStream in, Type type,
                                                              JsonStreamReader.LineErrorHandler onError) {
        java.util.Objects.requireNonNull(onError, "onError");
        return streamMappedType(JqValues.streamLines(in), type, null, onError);
    }

    /** Generic {@link Type} variant of {@link #streamLinesFromJsonStrict(java.io.InputStream, Class)}. */
    public <T> java.util.stream.Stream<T> streamLinesFromJsonStrict(java.io.InputStream in, Type type) {
        return streamLinesFromJsonStrict(in, type, strictParseOptions());
    }

    /** Generic {@link Type} variant of {@link #streamLinesFromJsonStrict(java.io.InputStream, Class, ParseOptions)}. */
    public <T> java.util.stream.Stream<T> streamLinesFromJsonStrict(java.io.InputStream in, Type type,
                                                                    ParseOptions options) {
        java.util.Objects.requireNonNull(options, "options");
        return streamMappedType(JqValues.streamLinesStrict(in, options), type, options, null);
    }

    /** Generic {@link Type} variant of {@link #streamLinesFromJsonStrict(java.io.InputStream, Class, JsonStreamReader.LineErrorHandler)}. */
    public <T> java.util.stream.Stream<T> streamLinesFromJsonStrict(java.io.InputStream in, Type type,
                                                                    JsonStreamReader.LineErrorHandler onError) {
        return streamLinesFromJsonStrict(in, type, strictParseOptions(), onError);
    }

    /** Generic {@link Type} variant of {@link #streamLinesFromJsonStrict(java.io.InputStream, Class, ParseOptions, JsonStreamReader.LineErrorHandler)}. */
    public <T> java.util.stream.Stream<T> streamLinesFromJsonStrict(java.io.InputStream in, Type type,
                                                                    ParseOptions options,
                                                                    JsonStreamReader.LineErrorHandler onError) {
        java.util.Objects.requireNonNull(options, "options");
        java.util.Objects.requireNonNull(onError, "onError");
        return streamMappedType(JqValues.streamLinesStrict(in, options), type, options, onError);
    }

    /**
     * Generic {@link Type} variant of {@link #streamArrayFromJson(java.io.InputStream, Class)}
     * (issue #294). Closing the returned stream closes {@code in}.
     */
    public <T> java.util.stream.Stream<T> streamArrayFromJson(java.io.InputStream in, Type type) {
        return streamMappedType(JqValues.streamArray(in), type, null, null);
    }

    /**
     * Strict generic {@link Type} variant of {@link #streamArrayFromJson(java.io.InputStream, Type)}
     * using {@link #strictParseOptions()}. Closing the returned stream closes {@code in}.
     */
    public <T> java.util.stream.Stream<T> streamArrayFromJsonStrict(java.io.InputStream in, Type type) {
        return streamArrayFromJsonStrict(in, type, strictParseOptions());
    }

    /**
     * Strict generic {@link Type} variant of {@link #streamArrayFromJson(java.io.InputStream, Type)}
     * with explicit {@link ParseOptions}. Closing the returned stream closes {@code in}.
     */
    public <T> java.util.stream.Stream<T> streamArrayFromJsonStrict(java.io.InputStream in, Type type,
                                                                    ParseOptions options) {
        java.util.Objects.requireNonNull(options, "options");
        return streamMappedType(JqValues.streamArrayStrict(in, options), type, options, null);
    }

    @SuppressWarnings("unchecked")
    private <T> java.util.stream.Stream<T> streamMappedType(JsonStreamReader reader, Type type,
                                                            ParseOptions strictOptions,
                                                            JsonStreamReader.LineErrorHandler onError) {
        java.util.Objects.requireNonNull(type, "type");
        if (type instanceof Class<?> cls) {
            return streamMapped(reader, (Class<T>) cls, strictOptions, onError);
        }
        ParseOptions recordOptions = strictOptions != null ? reader.recordOptions() : null;
        java.util.Iterator<T> it = new java.util.Iterator<>() {
            private boolean hasBuffered;
            private T buffered;
            private boolean done;

            @Override
            public boolean hasNext() {
                if (done) return false;
                if (hasBuffered) return true;
                while (true) {
                    IllegalArgumentException lineErr;
                    try {
                        byte[] raw = reader.nextRawBytes();
                        if (raw == null) {
                            done = true;
                            return false;
                        }
                        if (recordOptions == null) {
                            buffered = fromJson(raw, type);
                        } else {
                            JqValue v;
                            try {
                                v = JqValues.parseStrict(raw, recordOptions);
                            } catch (IllegalArgumentException e) {
                                throw reader.rebaseCurrentRecordError(e);
                            }
                            buffered = (v instanceof JqNull)
                                    ? (T) TypeConverter.missingValue(type)
                                    : fromJqValueDocument(v, type);
                        }
                        hasBuffered = true;
                        return true;
                    } catch (IllegalArgumentException e) {
                        if (onError == null) {
                            done = true;
                            throw e;
                        }
                        lineErr = e;
                    } catch (java.io.IOException e) {
                        done = true;
                        throw new java.io.UncheckedIOException(e);
                    }
                    onError.onError(reader.currentLineNumber(), lineErr);
                }
            }

            @Override
            public T next() {
                if (!hasNext()) throw new java.util.NoSuchElementException();
                T val = buffered;
                buffered = null;
                hasBuffered = false;
                return val;
            }
        };
        return java.util.stream.StreamSupport.stream(
                java.util.Spliterators.spliteratorUnknownSize(it, java.util.Spliterator.ORDERED), false)
                .onClose(() -> {
                    try {
                        reader.close();
                    } catch (java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                });
    }

    @SuppressWarnings("unchecked")
    private <T> java.util.stream.Stream<T> streamMapped(JsonStreamReader reader, Class<T> type,
                                                        ParseOptions strictOptions,
                                                        JsonStreamReader.LineErrorHandler onError) {
        java.util.Objects.requireNonNull(type, "type");
        ParseOptions recordOptions = strictOptions != null ? reader.recordOptions() : null;
        // Readers decode bytes without parse options and cannot strip root
        // envelopes: only non-unwrapping streams with default options use
        // them (resolveDirectReader still gates custom mapper options).
        boolean defaultStreamOptions = strictOptions == null
                || strictOptions.equals(ParseOptions.defaults());
        DirectReader<T> direct = !unwrapRootValue && defaultStreamOptions
                ? resolveDirectReader(type) : null;
        boolean directConverterNull = !unwrapRootValue
                && isDirectTypeConverterClass(type, TypeConverter.resolveKind(type, type));
        ClassMapping<T> reflectionDirect = null;
        if (direct == null && !unwrapRootValue && defaultStreamOptions && reflectionDirectReadAllowed
                && !directConverterNull && !type.isPrimitive() && !type.isArray()
                && !type.isInterface() && !type.isEnum()) {
            Mapping<T> m = null;
            try {
                m = getMapping(type);
            } catch (JqMapperException ignored) {
                // Unmappable target falls through to standard path.
            }
            if (m instanceof ClassMapping<T> cm && cm.supportsDirectRead()) {
                reflectionDirect = cm;
            }
        }
        final ClassMapping<T> cmDirect = reflectionDirect;
        java.util.Iterator<T> it = new java.util.Iterator<>() {
            private boolean hasBuffered;
            private T buffered;
            private boolean done;

            @Override
            public boolean hasNext() {
                if (done) return false;
                if (hasBuffered) return true;
                while (true) {
                    IllegalArgumentException lineErr;
                    try {
                        if (!reader.nextSlice()) {
                            done = true;
                            return false;
                        }
                        byte[] sliceBuf = reader.sliceBuffer();
                        int sliceOff = reader.sliceOffset();
                        int sliceLen = reader.sliceLength();
                        if (direct != null) {
                            try {
                                buffered = direct.read(sliceBuf, sliceOff, sliceLen, JqMapper.this);
                                hasBuffered = true;
                                return true;
                            } catch (DirectReadFallbackException e) {
                                if (e.partialElementFailure() != null) {
                                    if (recordOptions == null) {
                                        JqValues.parse(sliceBuf, sliceOff, sliceLen);
                                    } else {
                                        try {
                                            JqValues.parseStrict(sliceBuf, sliceOff, sliceLen, recordOptions);
                                        } catch (IllegalArgumentException parseErr) {
                                            throw reader.rebaseCurrentRecordError(parseErr);
                                        }
                                    }
                                    throw e.partialElementFailure();
                                }
                                // Fall through to standard path below.
                            } catch (IllegalArgumentException e) {
                                if (recordOptions != null) {
                                    throw reader.rebaseCurrentRecordError(e);
                                }
                                // Lenient quirk: fall through to lenient parse.
                            }
                        } else if (cmDirect != null) {
                            try {
                                buffered = cmDirect.readDirect(sliceBuf, sliceOff, sliceLen, JqMapper.this);
                                hasBuffered = true;
                                return true;
                            } catch (DirectReadFallbackException e) {
                                if (e.partialElementFailure() != null) {
                                    if (recordOptions == null) {
                                        JqValues.parse(sliceBuf, sliceOff, sliceLen);
                                    } else {
                                        try {
                                            JqValues.parseStrict(sliceBuf, sliceOff, sliceLen, recordOptions);
                                        } catch (IllegalArgumentException parseErr) {
                                            throw reader.rebaseCurrentRecordError(parseErr);
                                        }
                                    }
                                    throw e.partialElementFailure();
                                }
                                // Fall through to standard path below.
                            } catch (IllegalArgumentException e) {
                                if (recordOptions != null) {
                                    throw reader.rebaseCurrentRecordError(e);
                                }
                                // Lenient quirk: fall through to lenient parse.
                            }
                        }
                        byte[] raw = reader.copyCurrentSlice();
                        if (recordOptions == null) {
                            // Avoid re-invoking the same DirectReader / ClassMapping after it already fell back.
                            buffered = (direct != null || cmDirect != null)
                                    ? fromJqValue(JqValues.parse(raw), type)
                                    : fromJson(raw, type);
                        } else {
                            // Caller-supplied options win over the mapper's.
                            JqValue v;
                            try {
                                v = JqValues.parseStrict(raw, recordOptions);
                            } catch (IllegalArgumentException e) {
                                throw reader.rebaseCurrentRecordError(e);
                            }
                            if (v instanceof JqNull) {
                                buffered = directConverterNull
                                        ? fromJqValue(v, type)
                                        : (T) TypeConverter.missingValue(type);
                            } else {
                                buffered = fromJqValueDocument(v, type);
                            }
                        }
                        hasBuffered = true;
                        return true;
                    } catch (IllegalArgumentException e) {
                        if (onError == null) {
                            done = true;
                            throw e;
                        }
                        lineErr = e;
                    } catch (java.io.IOException e) {
                        done = true;
                        throw new java.io.UncheckedIOException(e);
                    }
                    onError.onError(reader.currentLineNumber(), lineErr);
                }
            }

            @Override
            public T next() {
                if (!hasNext()) throw new java.util.NoSuchElementException();
                T val = buffered;
                buffered = null;
                hasBuffered = false;
                return val;
            }
        };
        return java.util.stream.StreamSupport.stream(
                java.util.Spliterators.spliteratorUnknownSize(it, java.util.Spliterator.ORDERED), false)
                .onClose(() -> {
                    try {
                        reader.close();
                    } catch (java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                });
    }

    /**
     * Deserialize a JqValue using a generic type (e.g., {@code List<MyRecord>}).
     *
     * <p>Use this when the target type has generic parameters that a plain
     * {@code Class<T>} cannot express. For simple (non-generic) types, prefer
     * {@link #fromJqValue(JqValue, Class)}.</p>
     *
     * <pre>{@code
     * // Jackson equivalent: mapper.readValue(json, new TypeReference<List<Item>>(){})
     * Type listOfItems = new TypeToken<List<Item>>(){}.getType();
     * List<Item> items = mapper.fromJqValue(value, listOfItems);
     * }</pre>
     *
     * @param value the JqValue to deserialize
     * @param type  the target generic type
     * @param <T>   the target type
     * @return the deserialized value
     */
    @SuppressWarnings("unchecked")
    public <T> T fromJqValue(JqValue value, Type type) {
        IdentityScope scope = IdentityScope.enterOwned();
        if (scope == null) return fromJqValueInner(value, type);
        try {
            return fromJqValueInner(value, type);
        } finally {
            scope.close();
        }
    }

    @SuppressWarnings("unchecked")
    private <T> T fromJqValueInner(JqValue value, Type type) {
        Class<?> rawClass = TypeConverter.rawClass(type);
        return (T) TypeConverter.toJava(value, rawClass, type, this);
    }

    /**
     * Deserialize a JSON string using a generic type.
     * Routes through the byte path (see {@link #fromJson(String, Class)})
     * so list/array direct readers apply.
     *
     * @param json the JSON string to parse and deserialize
     * @param type the target generic type
     * @param <T>  the target type
     * @return the deserialized value
     * @see #fromJqValue(JqValue, Type)
     */
    public <T> T fromJson(String json, Type type) {
        return fromJson(json.getBytes(java.nio.charset.StandardCharsets.UTF_8), type);
    }

    /**
     * Deserialize a JSON byte array using a generic type.
     * Consults registered {@link DirectReader}s (single, list, or array) first
     * on canonical JSON, falling back transparently to lenient parsing.
     *
     * @param json the JSON bytes to parse and deserialize
     * @param type the target generic type
     * @param <T>  the target type
     * @return the deserialized value
     * @see #fromJqValue(JqValue, Type)
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public <T> T fromJson(byte[] json, Type type) {
        if (json != null && json.length > 0) {
            if (unwrapRootValue) return fromUnwrapped(JqValues.parse(json), type);
            if (type instanceof Class<?> cls) {
                if (cls.isArray()) {
                    Class<?> element = cls.getComponentType();
                    if (!element.isPrimitive() && !hasDeserTypeOverrideFor(cls, cls)) {
                        DirectReader<?> reader = directArrayReaderFor(element);
                        if (reader != null) {
                            try {
                                return (T) reader.read(json, this);
                            } catch (DirectReadFallbackException e) {
                                if (e.hasPartialState()) {
                                    return (T) completePartialArray(json, (Class) element, e, false);
                                }
                                // Fall through to lenient parse + bind.
                            } catch (IllegalArgumentException e) {
                                // Fall through to lenient parse + bind.
                            }
                        } else {
                            DirectReader<?> elemReader = resolveDirectReader(element);
                            if (elemReader != null) {
                                try {
                                    return (T) DirectReader.readArray(json, (Class) element, (DirectReader) elemReader, this);
                                } catch (DirectReadFallbackException e) {
                                    if (e.hasPartialState()) {
                                        return (T) completePartialArray(json, (Class) element, e, false);
                                    }
                                    // Fall through to lenient parse + bind.
                                } catch (IllegalArgumentException e) {
                                    // Fall through to lenient parse + bind.
                                }
                            } else {
                                ClassMapping<?> elemMapping = resolveReflectionDirectRead(element);
                                if (elemMapping != null) {
                                    try {
                                        return (T) elemMapping.readDirectArray(json, 0, json.length,
                                                (Class) element, this);
                                    } catch (DirectReadFallbackException e) {
                                        if (e.hasPartialState()) {
                                            return (T) completePartialArray(json, (Class) element, e, false);
                                        }
                                        // Fall through to lenient parse + bind.
                                    } catch (IllegalArgumentException e) {
                                        // Fall through to lenient parse + bind.
                                    }
                                }
                            }
                        }
                    }
                } else {
                    // Only mapping-routed classes take the Class overload
                    // (direct readers, reflection plan); scalars, enums and
                    // JDK types bind through the generic tail below, exactly
                    // as fromJqValue always did.
                    if (!cls.isPrimitive() && !cls.isInterface()
                            && TypeConverter.routesThroughMapping(cls)) {
                        return fromJson(json, (Class<T>) cls);
                    }
                }
            } else if (type instanceof ParameterizedType pt
                    && pt.getRawType() == List.class
                    && pt.getActualTypeArguments().length == 1
                    && pt.getActualTypeArguments()[0] instanceof Class<?> element
                    && !hasDeserTypeOverrideFor(pt, List.class)) {
                DirectReader<List<?>> reader = directListReaderFor((Class) element);
                if (reader != null) {
                    try {
                        return (T) reader.read(json, this);
                    } catch (DirectReadFallbackException e) {
                        if (e.hasPartialState()) {
                            return (T) completePartialList(json, (Class) element, e, false);
                        }
                        // Fall through to lenient parse + bind.
                    } catch (IllegalArgumentException e) {
                        // Fall through to lenient parse + bind.
                    }
                } else {
                    DirectReader<?> elemReader = resolveDirectReader(element);
                    if (elemReader != null) {
                        try {
                            return (T) DirectReader.readList(json, (DirectReader) elemReader, this);
                        } catch (DirectReadFallbackException e) {
                            if (e.hasPartialState()) {
                                return (T) completePartialList(json, (Class) element, e, false);
                            }
                            // Fall through to lenient parse + bind.
                        } catch (IllegalArgumentException e) {
                            // Fall through to lenient parse + bind.
                        }
                    } else {
                        ClassMapping<?> elemMapping = resolveReflectionDirectRead(element);
                        if (elemMapping != null) {
                            try {
                                return (T) elemMapping.readDirectList(json, this);
                            } catch (DirectReadFallbackException e) {
                                if (e.hasPartialState()) {
                                    return (T) completePartialList(json, (Class) element, e, false);
                                }
                                // Fall through to lenient parse + bind.
                            } catch (IllegalArgumentException e) {
                                // Fall through to lenient parse + bind.
                            }
                        }
                    }
                }
            }
        }
        return fromJqValue(JqValues.parse(json), type);
    }

    /**
     * Slice variant of {@link #fromJson(byte[], Type)}: decodes canonical
     * documents directly from {@code json[offset, offset + length)} without
     * copying the slice when a direct reader or reflection direct-read plan
     * handles the target ({@code Class}, {@code List<E>}, or {@code E[]}),
     * copying once only on tree fallback.
     *
     * @param json   the buffer holding the document
     * @param offset the slice start
     * @param length the slice length
     * @param type   the target type
     * @param <T>    the target type
     * @return the bound value
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public <T> T fromJson(byte[] json, int offset, int length, Type type) {
        java.util.Objects.requireNonNull(json, "json");
        java.util.Objects.checkFromIndexSize(offset, length, json.length);
        if (length == 0) return fromJqValue(JqValues.parse(new byte[0]), type);
        if (unwrapRootValue) {
            return fromUnwrapped(JqValues.parse(copySlice(json, offset, length)), type);
        }
        if (type instanceof Class<?> cls) {
            if (cls.isArray()) {
                Class<?> element = cls.getComponentType();
                if (!element.isPrimitive() && !hasDeserTypeOverrideFor(cls, cls)) {
                    DirectReader<?> reader = directArrayReaderFor(element);
                    if (reader != null) {
                        try {
                            return (T) reader.read(json, offset, length, this);
                        } catch (DirectReadFallbackException e) {
                            if (e.hasPartialState()) {
                                return (T) completePartialArray(
                                        copySlice(json, offset, length), (Class) element, e, false);
                            }
                        } catch (IllegalArgumentException e) {
                            // Fall through to lenient parse + bind.
                        }
                    } else {
                        DirectReader<?> elemReader = resolveDirectReader(element);
                        if (elemReader != null) {
                            try {
                                return (T) DirectReader.readArray(json, offset, length,
                                        (Class) element, (DirectReader) elemReader, this);
                            } catch (DirectReadFallbackException e) {
                                if (e.hasPartialState()) {
                                    return (T) completePartialArray(
                                            copySlice(json, offset, length), (Class) element, e, false);
                                }
                            } catch (IllegalArgumentException e) {
                                // Fall through to lenient parse + bind.
                            }
                        } else {
                            ClassMapping<?> elemMapping = resolveReflectionDirectRead(element);
                            if (elemMapping != null) {
                                try {
                                    return (T) elemMapping.readDirectArray(json, offset, length,
                                            (Class) element, this);
                                } catch (DirectReadFallbackException e) {
                                    if (e.hasPartialState()) {
                                        return (T) completePartialArray(
                                                copySlice(json, offset, length), (Class) element, e, false);
                                    }
                                } catch (IllegalArgumentException e) {
                                    // Fall through to lenient parse + bind.
                                }
                            }
                        }
                    }
                }
            } else if (!cls.isPrimitive() && !cls.isInterface()
                    && TypeConverter.routesThroughMapping(cls)) {
                return fromJson(json, offset, length, (Class<T>) cls);
            }
        } else if (type instanceof ParameterizedType pt
                && pt.getRawType() == List.class
                && pt.getActualTypeArguments().length == 1
                && pt.getActualTypeArguments()[0] instanceof Class<?> element
                && !hasDeserTypeOverrideFor(pt, List.class)) {
            DirectReader<List<?>> reader = directListReaderFor((Class) element);
            if (reader != null) {
                try {
                    return (T) reader.read(json, offset, length, this);
                } catch (DirectReadFallbackException e) {
                    if (e.hasPartialState()) {
                        return (T) completePartialList(
                                copySlice(json, offset, length), (Class) element, e, false);
                    }
                } catch (IllegalArgumentException e) {
                    // Fall through to lenient parse + bind.
                }
            } else {
                DirectReader<?> elemReader = resolveDirectReader(element);
                if (elemReader != null) {
                    try {
                        return (T) DirectReader.readList(json, offset, length,
                                (DirectReader) elemReader, this);
                    } catch (DirectReadFallbackException e) {
                        if (e.hasPartialState()) {
                            return (T) completePartialList(
                                    copySlice(json, offset, length), (Class) element, e, false);
                        }
                    } catch (IllegalArgumentException e) {
                        // Fall through to lenient parse + bind.
                    }
                } else {
                    ClassMapping<?> elemMapping = resolveReflectionDirectRead(element);
                    if (elemMapping != null) {
                        try {
                            return (T) elemMapping.readDirectList(json, offset, length, this);
                        } catch (DirectReadFallbackException e) {
                            if (e.hasPartialState()) {
                                return (T) completePartialList(
                                        copySlice(json, offset, length), (Class) element, e, false);
                            }
                        } catch (IllegalArgumentException e) {
                            // Fall through to lenient parse + bind.
                        }
                    }
                }
            }
        }
        return fromJqValue(JqValues.parse(copySlice(json, offset, length)), type);
    }

    /**
     * Serialize a Java record to a JqValue.
     *
     * <p>Each record component is read via its accessor method and converted
     * to a JqValue. The result is a JqObject with field names matching the
     * record component names.</p>
     *
     * @param value the record instance to serialize
     * @return a JqObject with fields populated from the record
     * @throws JqMapperException if serialization fails
     */
    /**
     * Compact per-thread serialization cycle stack: linear identity scan over an
     * 8-slot inline array for shallow object graphs (zero hashing, O(1) LIFO pop),
     * spilling lazily to an {@link java.util.IdentityHashMap} only past depth 8.
     */
    private static final class CycleStack {
        private static final int INLINE_CAPACITY = 8;
        private final Object[] active = new Object[INLINE_CAPACITY];
        private int depth;
        private java.util.IdentityHashMap<Object, Boolean> overflow;

        void push(Object value) {
            if (overflow == null) {
                int d = depth;
                Object[] arr = active;
                for (int i = 0; i < d; i++) {
                    if (arr[i] == value) {
                        throw new JqMapperException("Circular reference detected while serializing "
                                + value.getClass().getName());
                    }
                }
                if (d < INLINE_CAPACITY) {
                    arr[d] = value;
                    depth = d + 1;
                    return;
                }
                var map = new java.util.IdentityHashMap<Object, Boolean>(16);
                for (int i = 0; i < d; i++) {
                    map.put(arr[i], Boolean.TRUE);
                    arr[i] = null;
                }
                overflow = map;
            } else if (overflow.containsKey(value)) {
                throw new JqMapperException("Circular reference detected while serializing "
                        + value.getClass().getName());
            }
            overflow.put(value, Boolean.TRUE);
            depth++;
        }

        void pop(Object value) {
            if (overflow == null) {
                int d = depth - 1;
                if (d >= 0 && active[d] == value) {
                    active[d] = null;
                    depth = d;
                    return;
                }
                for (int i = d - 1; i >= 0; i--) {
                    if (active[i] == value) {
                        System.arraycopy(active, i + 1, active, i, d - i);
                        active[d] = null;
                        depth = d;
                        return;
                    }
                }
                return;
            }
            if (overflow.remove(value) != null && --depth == 0) {
                overflow = null;
            }
        }
    }

    private int computeScalarOverrideMask() {
        if (!hasRegisteredConverters && !bridgeConvertsBuiltinTypes) return 0;
        int mask = 0;
        if (hasTypeOverrideFor(String.class)) mask |= BIT_STRING;
        if (hasTypeOverrideFor(Integer.class)) mask |= BIT_INT;
        if (hasTypeOverrideFor(Long.class)) mask |= BIT_LONG;
        if (hasTypeOverrideFor(Boolean.class)) mask |= BIT_BOOL;
        if (hasTypeOverrideFor(Double.class)) mask |= BIT_DOUBLE;
        if (hasTypeOverrideFor(Float.class)) mask |= BIT_FLOAT;
        if (hasTypeOverrideFor(Short.class)) mask |= BIT_SHORT;
        if (hasTypeOverrideFor(Byte.class)) mask |= BIT_BYTE;
        if (hasTypeOverrideFor(java.math.BigDecimal.class)) mask |= BIT_BIG_DECIMAL;
        if (hasTypeOverrideFor(java.math.BigInteger.class)) mask |= BIT_BIG_INTEGER;
        if (hasTypeOverrideFor(java.util.UUID.class)) mask |= BIT_UUID;
        if (hasTypeOverrideFor(java.time.Instant.class)) mask |= BIT_INSTANT;
        if (hasTypeOverrideFor(java.time.LocalDate.class)) mask |= BIT_LOCAL_DATE;
        if (hasTypeOverrideFor(java.time.LocalTime.class)) mask |= BIT_LOCAL_TIME;
        if (hasTypeOverrideFor(java.time.LocalDateTime.class)) mask |= BIT_LOCAL_DATE_TIME;
        if (hasTypeOverrideFor(java.time.OffsetDateTime.class)) mask |= BIT_OFFSET_DATE_TIME;
        if (hasTypeOverrideFor(java.time.ZonedDateTime.class)) mask |= BIT_ZONED_DATE_TIME;
        if (hasTypeOverrideFor(java.time.Duration.class)) mask |= BIT_DURATION;
        if (hasTypeOverrideFor(byte[].class)) mask |= BIT_BYTE_ARRAY;
        if (hasTypeOverrideFor(java.nio.ByteBuffer.class)) mask |= BIT_BYTE_BUFFER;
        return mask;
    }

    boolean hasBigDecimalOverride() {
        return (scalarOverrideMask & BIT_BIG_DECIMAL) != 0;
    }

    boolean hasBigIntegerOverride() {
        return (scalarOverrideMask & BIT_BIG_INTEGER) != 0;
    }

    boolean hasByteArrayOverride() {
        return (scalarOverrideMask & BIT_BYTE_ARRAY) != 0;
    }

    boolean hasByteBufferOverride() {
        return (scalarOverrideMask & BIT_BYTE_BUFFER) != 0;
    }

    /**
     * True when a mapper-registered converter or bridge type converter owns
     * serialization for {@code cls}, so container/scalar streaming shortcuts
     * must defer to the converter path.
     */
    boolean hasTypeOverrideFor(Class<?> cls) {
        if (hasRegisteredConverters && registeredConverters.containsKey(cls)) {
            return true;
        }
        if (!hasBridgeTypeConverters) return false;
        if (!bridgeConvertsBuiltinTypes && TypeConverter.isJdkClass(cls)) {
            return false;
        }
        ValueConverter<?> conv = bridgeTypeConverterFor(cls);
        return conv != null && conv.supportsSerialization();
    }

    private int resolveScalarElemKind(Class<?> cls) {
        if (cls == String.class) return (scalarOverrideMask & BIT_STRING) == 0 ? ELEM_STRING : ELEM_FALLBACK;
        if (cls == Integer.class) return (scalarOverrideMask & BIT_INT) == 0 ? ELEM_INT : ELEM_FALLBACK;
        if (cls == Long.class) return (scalarOverrideMask & BIT_LONG) == 0 ? ELEM_LONG : ELEM_FALLBACK;
        if (cls == Boolean.class) return (scalarOverrideMask & BIT_BOOL) == 0 ? ELEM_BOOL : ELEM_FALLBACK;
        if (cls == Double.class) return (scalarOverrideMask & BIT_DOUBLE) == 0 ? ELEM_DOUBLE : ELEM_FALLBACK;
        if (cls == Float.class) return (scalarOverrideMask & BIT_FLOAT) == 0 ? ELEM_FLOAT : ELEM_FALLBACK;
        if (cls == Short.class) return (scalarOverrideMask & BIT_SHORT) == 0 ? ELEM_SHORT : ELEM_FALLBACK;
        if (cls == Byte.class) return (scalarOverrideMask & BIT_BYTE) == 0 ? ELEM_BYTE : ELEM_FALLBACK;
        if (cls == java.math.BigDecimal.class) return (scalarOverrideMask & BIT_BIG_DECIMAL) == 0 ? ELEM_BIG_DECIMAL : ELEM_FALLBACK;
        if (cls == java.math.BigInteger.class) return (scalarOverrideMask & BIT_BIG_INTEGER) == 0 ? ELEM_BIG_INTEGER : ELEM_FALLBACK;
        if (cls == java.util.UUID.class) return (scalarOverrideMask & BIT_UUID) == 0 ? ELEM_UUID : ELEM_FALLBACK;
        if (cls == java.time.Duration.class) return (scalarOverrideMask & BIT_DURATION) == 0 ? ELEM_DURATION : ELEM_FALLBACK;
        if (cls == byte[].class) return (scalarOverrideMask & BIT_BYTE_ARRAY) == 0 ? ELEM_BYTE_ARRAY : ELEM_FALLBACK;
        if (java.nio.ByteBuffer.class.isAssignableFrom(cls)) {
            return (scalarOverrideMask & BIT_BYTE_BUFFER) == 0 ? ELEM_BYTE_BUFFER : ELEM_FALLBACK;
        }
        if (!writeDatesAsTimestamps) {
            if (cls == java.time.Instant.class) return (scalarOverrideMask & BIT_INSTANT) == 0 ? ELEM_INSTANT : ELEM_FALLBACK;
            if (cls == java.time.LocalDate.class) return (scalarOverrideMask & BIT_LOCAL_DATE) == 0 ? ELEM_LOCAL_DATE : ELEM_FALLBACK;
            if (cls == java.time.LocalTime.class) return (scalarOverrideMask & BIT_LOCAL_TIME) == 0 ? ELEM_LOCAL_TIME : ELEM_FALLBACK;
            if (cls == java.time.LocalDateTime.class) return (scalarOverrideMask & BIT_LOCAL_DATE_TIME) == 0 ? ELEM_LOCAL_DATE_TIME : ELEM_FALLBACK;
            if (cls == java.time.OffsetDateTime.class) return (scalarOverrideMask & BIT_OFFSET_DATE_TIME) == 0 ? ELEM_OFFSET_DATE_TIME : ELEM_FALLBACK;
            if (cls == java.time.ZonedDateTime.class) return (scalarOverrideMask & BIT_ZONED_DATE_TIME) == 0 ? ELEM_ZONED_DATE_TIME : ELEM_FALLBACK;
        }
        return ELEM_FALLBACK;
    }

    private CycleStack serializationStack() {
        CycleStack stack = serializationStack.get();
        if (stack == null) {
            stack = new CycleStack();
            serializationStack.set(stack);
        }
        return stack;
    }

    @SuppressWarnings("unchecked")
    public JqValue toJqValue(Object value) {
        CycleStack stack = pushSerializationCycle(value);
        try {
            return toJqValueScoped(value);
        } finally {
            popSerializationCycle(value, stack);
        }
    }

    /**
     * Push a container/object serialization onto the per-thread cycle stack.
     * Returns null when cycle tracking is disabled or the value is scalar.
     */
    CycleStack pushSerializationCycle(Object value) {
        if (!detectCircularReferences || value == null || !tracksCycle(value)) return null;
        CycleStack stack = serializationStack();
        stack.push(value);
        return stack;
    }

    /** Pop a value previously pushed by {@link #pushSerializationCycle(Object)}. */
    void popSerializationCycle(Object value, CycleStack stack) {
        if (stack != null) stack.pop(value);
    }

    private static boolean tracksCycle(Object value) {
        return !(value instanceof String || value instanceof Number || value instanceof Boolean
                || value instanceof Character || value instanceof Enum<?>
                || value instanceof Class<?> || value instanceof JqValue);
    }

    @SuppressWarnings("unchecked")
    private JqValue toJqValueScoped(Object value) {
        IdentityScope scope = IdentityScope.enterOwned();
        if (scope == null) return toJqValueInner(value);
        try {
            return toJqValueInner(value);
        } finally {
            scope.close();
        }
    }

    @SuppressWarnings("unchecked")
    private JqValue toJqValueInner(Object value) {
        if (value == null) return io.hyperfoil.tools.jjq.value.JqNull.NULL;
        if (value.getClass().isEnum()) {
            // Enums have no mapping: convert directly so @JsonValue accessors
            // apply from any caller (issue #88.4).
            return TypeConverter.toJqValue(value, this);
        }
        if (value.getClass().isArray()) {
            // Arrays have no mapping (no no-arg constructor): convert directly.
            return TypeConverter.toJqValue(value, this);
        }
        // Scalars, collections and JDK values have no mappable structure
        // either: getMapping would fail private-lookup creation for them.
        if (!TypeConverter.routesThroughMapping(value.getClass())) {
            return TypeConverter.toJqValue(value, this);
        }
        Mapping<Object> mapping = (Mapping<Object>) getMapping(value.getClass());
        return mapping.toJqValue(value, this);
    }

    /**
     * Serialize {@code value} using a declared supertype (or parameterized
     * type) when supplied. A declared superclass restricts output to that
     * class's mapped properties (JSON-B {@code toJson(object, runtimeType)}).
     * Parameterized declared types consult type-argument-aware bridge
     * converters (for example a JSON-B adapter for {@code List<String>}).
     *
     * @param value       the value to serialize
     * @param declaredType the declared type, or null to use the runtime class
     * @return the JSON tree
     */
    @SuppressWarnings("unchecked")
    public JqValue toJqValue(Object value, java.lang.reflect.Type declaredType) {
        if (value == null || declaredType == null || declaredType == Object.class) {
            return toJqValue(value);
        }
        if (declaredType instanceof java.lang.reflect.ParameterizedType pt) {
            Class<?> raw = TypeConverter.rawClass(pt);
            if (raw != null) {
                ValueConverter<?> converter = bridgeTypeConverterFor(pt, raw);
                if (converter != null && converter.supportsSerialization()) {
                    CycleStack tracked = pushSerializationCycle(value);
                    try {
                        return ((ValueConverter<Object>) converter).toJqValue(value, this);
                    } finally {
                        popSerializationCycle(value, tracked);
                    }
                }
            }
            return toJqValue(value);
        }
        if (declaredType instanceof Class<?> raw && raw != Object.class
                && raw != value.getClass() && raw.isAssignableFrom(value.getClass())
                && !raw.isPrimitive() && !raw.isArray() && !raw.isInterface()
                && TypeConverter.routesThroughMapping(raw)) {
            CycleStack tracked = pushSerializationCycle(value);
            try {
                IdentityScope scope = IdentityScope.enterOwned();
                try {
                    Mapping<Object> mapping = (Mapping<Object>) getMapping(raw);
                    return mapping.toJqValue(value, this);
                } finally {
                    if (scope != null) scope.close();
                }
            } finally {
                popSerializationCycle(value, tracked);
            }
        }
        return toJqValue(value);
    }

    /**
     * Render a value as compact JSON using a declared supertype/parameterized
     * type when supplied.
     *
     * @param value        the value to serialize
     * @param declaredType the declared type, or null for the runtime class
     * @return the compact JSON document
     */
    public String toJson(Object value, java.lang.reflect.Type declaredType) {
        if (declaredType == null || declaredType == Object.class || value == null
                || (declaredType instanceof Class<?> cls && cls == value.getClass())) {
            return toJson(value);
        }
        if (declaredType instanceof ParameterizedType pt) {
            Class<?> raw = TypeConverter.rawClass(pt);
            ValueConverter<?> conv = raw != null && hasBridgeTypeConverters
                    ? bridgeTypeConverterFor(pt, raw) : null;
            if (conv == null || !conv.supportsSerialization()) {
                return toJson(value);
            }
        }
        JqValue tree = toJqValue(value, declaredType);
        StringBuilder sb = JqValues.acquireSerializerBuffer();
        String json;
        try {
            tree.appendTo(sb);
            json = JqValues.releaseSerializerBuffer(sb);
        } catch (Throwable t) {
            JqValues.discardSerializerBuffer(sb);
            throw t;
        }
        if (wrapRootValue) json = wrapRoot(value.getClass(), json);
        return prettyPrint ? prettyJson(json) : json;
    }

    /**
     * Render a value as UTF-8 JSON bytes using a declared supertype or
     * parameterized type when supplied.
     *
     * @param value        the value to serialize
     * @param declaredType the declared type, or null for the runtime class
     * @return the UTF-8 JSON bytes
     */
    public byte[] toJsonBytes(Object value, java.lang.reflect.Type declaredType) {
        if (declaredType == null || declaredType == Object.class || value == null
                || (declaredType instanceof Class<?> cls && cls == value.getClass())) {
            return toJsonBytes(value);
        }
        if (declaredType instanceof ParameterizedType pt) {
            Class<?> raw = TypeConverter.rawClass(pt);
            ValueConverter<?> conv = raw != null && hasBridgeTypeConverters
                    ? bridgeTypeConverterFor(pt, raw) : null;
            if (conv == null || !conv.supportsSerialization()) {
                return toJsonBytes(value);
            }
        }
        if (prettyPrint) {
            return toJson(value, declaredType).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }
        JqValue tree = toJqValue(value, declaredType);
        ByteOutput out = JqValues.acquireByteBuffer();
        try {
            if (wrapRootValue) {
                out.writeByte('{');
                out.writeJsonString(rootNameFor(value.getClass()));
                out.writeByte(':');
                tree.appendToBytes(out);
                out.writeByte('}');
            } else {
                tree.appendToBytes(out);
            }
            return JqValues.releaseByteBuffer(out);
        } catch (Throwable t) {
            JqValues.discardByteBuffer(out);
            throw t;
        }
    }

    /**
     * Serialize a Java record to a JSON string.
     * Uses direct-to-JSON serialization when a generated mapping provides
     * {@code appendJson}, bypassing intermediate JqValue tree construction.
     * Native buffered writers opt in explicitly; existing StringBuilder
     * writers retain their dispatch.
     *
     * @param value the record instance to serialize
     * @return the compact JSON string representation
     */
    @SuppressWarnings("unchecked")
    public String toJson(Object value) {
        if (value == null) return "null";
        String json = toCompactJson(value);
        if (wrapRootValue) json = wrapRoot(value.getClass(), json);
        return prettyPrint ? prettyJson(json) : json;
    }

    /**
     * Serialize a value through the given view (issue #297).
     *
     * @param value the value to serialize
     * @param view  the active view class, or null for unfiltered output
     * @return the JSON document
     */
    public String toJsonWithView(Object value, Class<?> view) {
        return withView(view).toJson(value);
    }

    /**
     * Serialize a value to UTF-8 JSON through the given view (issue #297).
     *
     * @param value the value to serialize
     * @param view  the active view class, or null for unfiltered output
     * @return the JSON bytes
     */
    public byte[] toJsonBytesWithView(Object value, Class<?> view) {
        return withView(view).toJsonBytes(value);
    }

    /**
     * Convert a value to its {@link JqValue} tree through the given view.
     *
     * @param value the value to convert
     * @param view  the active view class, or null for unfiltered output
     * @return the JSON tree
     */
    public JqValue toJqValueWithView(Object value, Class<?> view) {
        return withView(view).toJqValue(value);
    }

    /**
     * Serialize a compact document, honoring the root envelope but ignoring
     * the mapper's pretty-print setting (line-delimited formats need one
     * line per item, issue #296).
     *
     * @param value the value to serialize
     * @return the compact JSON document
     */
    public String toCompactJsonDocument(Object value) {
        if (value == null) return "null";
        String json = toCompactJson(value);
        return wrapRootValue ? wrapRoot(value.getClass(), json) : json;
    }

    /**
     * UTF-8 bytes of {@link #toCompactJsonDocument(Object)}.
     *
     * @param value the value to serialize
     * @return the compact UTF-8 JSON bytes
     */
    public byte[] toCompactJsonBytes(Object value) {
        return toCompactJsonDocument(value)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /** Compact document without the root envelope or pretty formatting. */
    private String toCompactJson(Object value) {
        CycleStack tracked = pushSerializationCycle(value);
        try {
            IdentityScope scope = IdentityScope.enterOwned();
            if (scope == null) return toJsonInner(value);
            try {
                return toJsonInner(value);
            } finally {
                scope.close();
            }
        } finally {
            popSerializationCycle(value, tracked);
        }
    }

    /**
     * Pretty-print a serialized document with Jackson-style spacing. The
     * compact output is re-parsed so the same JqValue formatting rules
     * apply (keys are already unique by construction).
     */
    private static String prettyJson(String compact) {
        return JqValues.toPrettyJsonString(JqValues.parse(compact),
                io.hyperfoil.tools.jjq.value.PrettyPrintOptions.JACKSON);
    }

    /** Scope-owned body of {@link #toJson(Object)}. */
    @SuppressWarnings("unchecked")
    private String toJsonInner(Object value) {
        Class<?> cls = value.getClass();
        // Arrays, scalars, enums and collections have no mappable structure:
        // stream collections/maps directly when unoverridden; render others via tree.
        if (cls.isArray() || !TypeConverter.routesThroughMapping(cls)) {
            StringBuilder sb = JqValues.acquireSerializerBuffer();
            try {
                if (value instanceof java.util.Collection<?> c && !hasTypeOverrideFor(cls)) {
                    appendJsonArrayInner(c, sb);
                } else if (value instanceof java.util.Map<?, ?> m && !hasTypeOverrideFor(cls)) {
                    appendJsonMapInner(m, sb);
                } else {
                    TypeConverter.toJqValue(value, this).appendTo(sb);
                }
            } catch (Throwable t) {
                JqValues.discardSerializerBuffer(sb);
                throw t;
            }
            return JqValues.releaseSerializerBuffer(sb);
        }
        Mapping<Object> mapping = (Mapping<Object>) getMapping(cls);
        if (usesBufferedJsonWriter(mapping)) {
            try (CharOutput out = CharOutput.acquire()) {
                mapping.appendJson(value, out, this);
                return out.toString();
            }
        }
        StringBuilder sb = JqValues.acquireSerializerBuffer();
        try {
            mapping.appendJson(value, sb, this);
        } catch (Throwable t) {
            JqValues.discardSerializerBuffer(sb);
            throw t;
        }
        return JqValues.releaseSerializerBuffer(sb);
    }

    private static boolean usesBufferedJsonWriter(Mapping<?> mapping) {
        return mapping instanceof GeneratedMapping<?> generated && generated.usesBufferedJsonWriter();
    }

    /**
     * Run a batch of mapper operations under one object-identity scope, so
     * repeated instances across the batch deduplicate exactly as they would
     * inside a single tree conversion — for example serializing a response
     * collection element by element shares one {@code @JqId} scope instead
     * of each element starting fresh. Re-entering an already-active scope is
     * safe: the ambient scope covers the action.
     *
     * @param action the operations to run under one scope
     */
    public void runInIdentityScope(Runnable action) {
        IdentityScope scope = IdentityScope.enterOwned();
        if (scope == null) {
            action.run();
            return;
        }
        try {
            action.run();
        } finally {
            scope.close();
        }
    }

    /**
     * Append a JSON array serialization of a collection directly to a byte
     * buffer — the REST-list shape ({@code List<Hero>} and friends), issue #220.
     *
     * <p>One identity scope covers the whole collection (elements share the
     * {@code @JqId} dedup a single tree conversion would apply) and a local
     * {@code (class, mapping)} memo carries across the loop, so a
     * homogeneous collection resolves its mapping exactly once instead of
     * paying {@code ThreadLocal} lookup plus the adaptive mapping cache's
     * volatile traffic per element. Element dispatch mirrors {@code
     * TypeConverter.toJqValue} endpoint by endpoint: {@code JqValue}
     * passes through, enums render by wire name through the tree, null
     * renders {@code null}, arrays and anything else the mapper declines
     * fall back to the per-element path with identical output.</p>
     *
     * @param collection the elements to serialize (null renders {@code []})
     * @param out        the target byte buffer
     */
    public void appendJsonArrayBytes(java.util.Collection<?> collection, ByteOutput out) {
        CycleStack tracked = pushSerializationCycle(collection);
        try {
            IdentityScope scope = IdentityScope.enterOwned();
            if (scope == null) {
                appendJsonArrayBytesInner(collection, out);
                return;
            }
            try {
                appendJsonArrayBytesInner(collection, out);
            } finally {
                scope.close();
            }
        } finally {
            popSerializationCycle(collection, tracked);
        }
    }

    private int resolveElemKind(Class<?> cls) {
        int scalar = resolveScalarElemKind(cls);
        if (scalar != ELEM_FALLBACK) return scalar;
        if (TypeConverter.routesThroughMapping(cls)) return ELEM_MAPPING;
        if (java.util.Collection.class.isAssignableFrom(cls) && !hasTypeOverrideFor(cls)) {
            return ELEM_COLLECTION;
        }
        if (java.util.Map.class.isAssignableFrom(cls) && !hasTypeOverrideFor(cls)) {
            return ELEM_MAP;
        }
        return ELEM_FALLBACK;
    }

    private void writeElemBytes(Object element, int elemKind, Mapping<Object> mapping,
            ByteOutput out, CycleStack cycleStack) {
        switch (elemKind) {
            case ELEM_MAPPING -> {
                if (cycleStack != null && !mapping.isFlatScalar()) {
                    cycleStack.push(element);
                    try {
                        mapping.appendJsonBytes(element, out, this);
                    } finally {
                        cycleStack.pop(element);
                    }
                } else {
                    mapping.appendJsonBytes(element, out, this);
                }
            }
            case ELEM_STRING -> JqValues.appendJsonString(out, (String) element);
            case ELEM_INT -> out.writeLong((Integer) element);
            case ELEM_LONG -> out.writeLong((Long) element);
            case ELEM_BOOL -> {
                if ((Boolean) element) out.writeTrue();
                else out.writeFalse();
            }
            case ELEM_DOUBLE -> {
                if (preserveFloatingDecimal) out.writeJavaDouble((Double) element);
                else out.writeDouble((Double) element);
            }
            case ELEM_FLOAT -> {
                if (preserveFloatingDecimal) out.writeJavaFloat((Float) element);
                else out.writeDouble(((Float) element).doubleValue());
            }
            case ELEM_SHORT -> out.writeLong((Short) element);
            case ELEM_BYTE -> out.writeLong((Byte) element);
            case ELEM_BIG_DECIMAL -> {
                if (preserveFloatingDecimal) out.writeJavaBigDecimal((java.math.BigDecimal) element);
                else out.writeBigDecimal((java.math.BigDecimal) element);
            }
            case ELEM_BIG_INTEGER -> out.writeBigInteger((java.math.BigInteger) element);
            case ELEM_UUID -> out.writeUuid((java.util.UUID) element);
            case ELEM_INSTANT -> out.writeInstant((java.time.Instant) element);
            case ELEM_LOCAL_DATE -> out.writeLocalDate((java.time.LocalDate) element);
            case ELEM_LOCAL_TIME -> out.writeLocalTime((java.time.LocalTime) element);
            case ELEM_LOCAL_DATE_TIME -> out.writeLocalDateTime((java.time.LocalDateTime) element);
            case ELEM_OFFSET_DATE_TIME -> out.writeOffsetDateTime((java.time.OffsetDateTime) element);
            case ELEM_ZONED_DATE_TIME -> out.writeZonedDateTime((java.time.ZonedDateTime) element);
            case ELEM_DURATION -> out.writeDuration((java.time.Duration) element);
            case ELEM_BYTE_ARRAY -> out.writeBase64((byte[]) element);
            case ELEM_BYTE_BUFFER -> out.writeBase64((java.nio.ByteBuffer) element);
            case ELEM_COLLECTION -> appendJsonArrayBytes((java.util.Collection<?>) element, out);
            case ELEM_MAP -> appendJsonMapBytes((java.util.Map<?, ?>) element, out);
            default -> TypeConverter.toJqValue(element, this).appendToBytes(out);
        }
    }

    private void writeElemSb(Object element, int elemKind, Mapping<Object> mapping,
            StringBuilder sb, CycleStack cycleStack) {
        switch (elemKind) {
            case ELEM_MAPPING -> {
                if (cycleStack != null && !mapping.isFlatScalar()) {
                    cycleStack.push(element);
                    try {
                        mapping.appendJson(element, sb, this);
                    } finally {
                        cycleStack.pop(element);
                    }
                } else {
                    mapping.appendJson(element, sb, this);
                }
            }
            case ELEM_STRING -> JqValues.appendJsonString(sb, (String) element);
            case ELEM_INT -> sb.append((int) (Integer) element);
            case ELEM_LONG -> sb.append((long) (Long) element);
            case ELEM_BOOL -> sb.append((boolean) (Boolean) element);
            case ELEM_DOUBLE -> {
                if (preserveFloatingDecimal) JqValues.appendJavaDouble(sb, (Double) element);
                else JqValues.appendJsonDouble(sb, (Double) element);
            }
            case ELEM_FLOAT -> {
                if (preserveFloatingDecimal) JqValues.appendJavaFloat(sb, (Float) element);
                else JqValues.appendJsonDouble(sb, ((Float) element).doubleValue());
            }
            case ELEM_SHORT -> sb.append((short) (Short) element);
            case ELEM_BYTE -> sb.append((byte) (Byte) element);
            case ELEM_BIG_DECIMAL -> {
                if (preserveFloatingDecimal) sb.append(element.toString());
                else JqValues.appendJsonDecimal(sb, (java.math.BigDecimal) element);
            }
            case ELEM_BIG_INTEGER -> sb.append(element.toString());
            case ELEM_COLLECTION -> appendJsonArray((java.util.Collection<?>) element, sb);
            case ELEM_MAP -> appendJsonMap((java.util.Map<?, ?>) element, sb);
            default -> TypeConverter.toJqValue(element, this).appendTo(sb);
        }
    }

    private void writeElemChars(Object element, int elemKind, Mapping<Object> mapping,
            CharOutput out, CycleStack cycleStack) {
        switch (elemKind) {
            case ELEM_MAPPING -> {
                if (cycleStack != null && !mapping.isFlatScalar()) {
                    cycleStack.push(element);
                    try {
                        mapping.appendJson(element, out, this);
                    } finally {
                        cycleStack.pop(element);
                    }
                } else {
                    mapping.appendJson(element, out, this);
                }
            }
            case ELEM_STRING -> out.appendJsonString((String) element);
            case ELEM_INT -> out.append((int) (Integer) element);
            case ELEM_LONG -> out.append((long) (Long) element);
            case ELEM_BOOL -> out.append((boolean) (Boolean) element);
            case ELEM_DOUBLE -> {
                if (preserveFloatingDecimal) TypeConverter.toJqValue(element, this).appendTo(out);
                else out.appendDouble((Double) element);
            }
            case ELEM_FLOAT -> {
                if (preserveFloatingDecimal) TypeConverter.toJqValue(element, this).appendTo(out);
                else out.appendDouble(((Float) element).doubleValue());
            }
            case ELEM_SHORT -> out.append((int) (Short) element);
            case ELEM_BYTE -> out.append((int) (Byte) element);
            case ELEM_BIG_DECIMAL -> {
                if (preserveFloatingDecimal) out.append(element.toString());
                else JqValues.appendJsonDecimal(out, (java.math.BigDecimal) element);
            }
            case ELEM_BIG_INTEGER -> out.append(element.toString());
            case ELEM_COLLECTION -> appendJsonArray((java.util.Collection<?>) element, out);
            case ELEM_MAP -> appendJsonMap((java.util.Map<?, ?>) element, out);
            default -> TypeConverter.toJqValue(element, this).appendTo(out);
        }
    }

    @SuppressWarnings("unchecked")
    private void appendJsonArrayBytesInner(java.util.Collection<?> collection, ByteOutput out) {
        out.writeByte('[');
        if (collection == null) {
            out.writeByte(']');
            return;
        }
        CycleStack cycleStack = detectCircularReferences ? serializationStack() : null;
        Class<?> elementClass = null;
        Mapping<Object> mapping = null;
        int elemKind = ELEM_FALLBACK;
        if (collection instanceof java.util.List<?> list && collection instanceof java.util.RandomAccess) {
            for (int i = 0, n = list.size(); i < n; i++) {
                if (i > 0) out.writeByte(',');
                Object element = list.get(i);
                if (element == null) {
                    out.writeNull();
                    continue;
                }
                if (element instanceof JqValue jv) {
                    JqValues.appendJqValue(out, jv);
                    continue;
                }
                Class<?> cls = element.getClass();
                if (cls != elementClass) {
                    if (cls.isEnum()) {
                        TypeConverter.toJqValue(element, this).appendToBytes(out);
                        continue;
                    }
                    if (cls.isArray()) {
                        appendJsonBytes(element, out);
                        continue;
                    }
                    elementClass = cls;
                    elemKind = resolveElemKind(cls);
                    mapping = elemKind == ELEM_MAPPING ? (Mapping<Object>) getMapping(cls) : null;
                }
                writeElemBytes(element, elemKind, mapping, out, cycleStack);
            }
        } else {
            boolean first = true;
            for (Object element : collection) {
                if (!first) out.writeByte(',');
                first = false;
                if (element == null) {
                    out.writeNull();
                    continue;
                }
                if (element instanceof JqValue jv) {
                    JqValues.appendJqValue(out, jv);
                    continue;
                }
                Class<?> cls = element.getClass();
                if (cls != elementClass) {
                    if (cls.isEnum()) {
                        TypeConverter.toJqValue(element, this).appendToBytes(out);
                        continue;
                    }
                    if (cls.isArray()) {
                        appendJsonBytes(element, out);
                        continue;
                    }
                    elementClass = cls;
                    elemKind = resolveElemKind(cls);
                    mapping = elemKind == ELEM_MAPPING ? (Mapping<Object>) getMapping(cls) : null;
                }
                writeElemBytes(element, elemKind, mapping, out, cycleStack);
            }
        }
        out.writeByte(']');
    }

    void appendJsonArray(java.util.Collection<?> collection, StringBuilder sb) {
        CycleStack tracked = pushSerializationCycle(collection);
        try {
            IdentityScope scope = IdentityScope.enterOwned();
            if (scope == null) {
                appendJsonArrayInner(collection, sb);
                return;
            }
            try {
                appendJsonArrayInner(collection, sb);
            } finally {
                scope.close();
            }
        } finally {
            popSerializationCycle(collection, tracked);
        }
    }

    @SuppressWarnings("unchecked")
    private void appendJsonArrayInner(java.util.Collection<?> collection, StringBuilder sb) {
        sb.append('[');
        if (collection == null) {
            sb.append(']');
            return;
        }
        CycleStack cycleStack = detectCircularReferences ? serializationStack() : null;
        Class<?> elementClass = null;
        Mapping<Object> mapping = null;
        int elemKind = ELEM_FALLBACK;
        if (collection instanceof java.util.List<?> list && collection instanceof java.util.RandomAccess) {
            for (int i = 0, n = list.size(); i < n; i++) {
                if (i > 0) sb.append(',');
                Object element = list.get(i);
                if (element == null) {
                    sb.append("null");
                    continue;
                }
                if (element instanceof JqValue jv) {
                    jv.appendTo(sb);
                    continue;
                }
                Class<?> cls = element.getClass();
                if (cls != elementClass) {
                    if (cls.isEnum()) {
                        TypeConverter.toJqValue(element, this).appendTo(sb);
                        continue;
                    }
                    if (cls.isArray()) {
                        appendJson(element, sb);
                        continue;
                    }
                    elementClass = cls;
                    elemKind = resolveElemKind(cls);
                    mapping = elemKind == ELEM_MAPPING ? (Mapping<Object>) getMapping(cls) : null;
                }
                writeElemSb(element, elemKind, mapping, sb, cycleStack);
            }
        } else {
            boolean first = true;
            for (Object element : collection) {
                if (!first) sb.append(',');
                first = false;
                if (element == null) {
                    sb.append("null");
                    continue;
                }
                if (element instanceof JqValue jv) {
                    jv.appendTo(sb);
                    continue;
                }
                Class<?> cls = element.getClass();
                if (cls != elementClass) {
                    if (cls.isEnum()) {
                        TypeConverter.toJqValue(element, this).appendTo(sb);
                        continue;
                    }
                    if (cls.isArray()) {
                        appendJson(element, sb);
                        continue;
                    }
                    elementClass = cls;
                    elemKind = resolveElemKind(cls);
                    mapping = elemKind == ELEM_MAPPING ? (Mapping<Object>) getMapping(cls) : null;
                }
                writeElemSb(element, elemKind, mapping, sb, cycleStack);
            }
        }
        sb.append(']');
    }

    void appendJsonMap(java.util.Map<?, ?> map, StringBuilder sb) {
        CycleStack tracked = pushSerializationCycle(map);
        try {
            IdentityScope scope = IdentityScope.enterOwned();
            if (scope == null) {
                appendJsonMapInner(map, sb);
                return;
            }
            try {
                appendJsonMapInner(map, sb);
            } finally {
                scope.close();
            }
        } finally {
            popSerializationCycle(map, tracked);
        }
    }

    @SuppressWarnings("unchecked")
    private void appendJsonMapInner(java.util.Map<?, ?> map, StringBuilder sb) {
        sb.append('{');
        if (map == null) {
            sb.append('}');
            return;
        }
        CycleStack cycleStack = detectCircularReferences ? serializationStack() : null;
        boolean first = true;
        Class<?> valueClass = null;
        Mapping<Object> mapping = null;
        int elemKind = ELEM_FALLBACK;
        if (orderMapEntriesByKeys) {
            for (TypeConverter.WireEntry entry : TypeConverter.sortedMapEntries(map, this)) {
                if (!first) sb.append(',');
                first = false;
                JqValues.appendJsonString(sb, entry.key());
                sb.append(':');
                Object value = entry.value();
                if (value == null) {
                    sb.append("null");
                    continue;
                }
                if (value instanceof JqValue jv) {
                    jv.appendTo(sb);
                    continue;
                }
                Class<?> cls = value.getClass();
                if (cls != valueClass) {
                    if (cls.isEnum()) {
                        TypeConverter.toJqValue(value, this).appendTo(sb);
                        continue;
                    }
                    if (cls.isArray()) {
                        appendJson(value, sb);
                        continue;
                    }
                    valueClass = cls;
                    elemKind = resolveElemKind(cls);
                    mapping = elemKind == ELEM_MAPPING ? (Mapping<Object>) getMapping(cls) : null;
                }
                writeElemSb(value, elemKind, mapping, sb, cycleStack);
            }
            sb.append('}');
            return;
        }
        for (var entry : map.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            JqValues.appendJsonString(sb, TypeConverter.mapWireKey(entry.getKey(), this));
            sb.append(':');
            Object value = entry.getValue();
            if (value == null) {
                sb.append("null");
                continue;
            }
            if (value instanceof JqValue jv) {
                jv.appendTo(sb);
                continue;
            }
            Class<?> cls = value.getClass();
            if (cls != valueClass) {
                if (cls.isEnum()) {
                    TypeConverter.toJqValue(value, this).appendTo(sb);
                    continue;
                }
                if (cls.isArray()) {
                    appendJson(value, sb);
                    continue;
                }
                valueClass = cls;
                elemKind = resolveElemKind(cls);
                mapping = elemKind == ELEM_MAPPING ? (Mapping<Object>) getMapping(cls) : null;
            }
            writeElemSb(value, elemKind, mapping, sb, cycleStack);
        }
        sb.append('}');
    }

    /**
     * Append a JSON object serialization of a map directly to a byte buffer
     * with stringified keys in iteration order, one identity scope for the
     * whole map, and a local {@code (valueClass, mapping)} memo across
     * entries — the map twin of {@link #appendJsonArrayBytes(
     * java.util.Collection, ByteOutput)}.
     *
     * @param map the entries to serialize (null renders {@code {}})
     * @param out the target byte buffer
     */
    public void appendJsonMapBytes(java.util.Map<?, ?> map, ByteOutput out) {
        CycleStack tracked = pushSerializationCycle(map);
        try {
            IdentityScope scope = IdentityScope.enterOwned();
            if (scope == null) {
                appendJsonMapBytesInner(map, out);
                return;
            }
            try {
                appendJsonMapBytesInner(map, out);
            } finally {
                scope.close();
            }
        } finally {
            popSerializationCycle(map, tracked);
        }
    }

    @SuppressWarnings("unchecked")
    private void appendJsonMapBytesInner(java.util.Map<?, ?> map, ByteOutput out) {
        out.writeByte('{');
        if (map == null) {
            out.writeByte('}');
            return;
        }
        CycleStack cycleStack = detectCircularReferences ? serializationStack() : null;
        boolean first = true;
        Class<?> valueClass = null;
        Mapping<Object> mapping = null;
        int elemKind = ELEM_FALLBACK;
        if (orderMapEntriesByKeys) {
            for (TypeConverter.WireEntry entry : TypeConverter.sortedMapEntries(map, this)) {
                if (!first) out.writeByte(',');
                first = false;
                JqValues.appendJsonString(out, entry.key());
                out.writeByte(':');
                Object value = entry.value();
                if (value == null) {
                    out.writeNull();
                    continue;
                }
                if (value instanceof JqValue jv) {
                    JqValues.appendJqValue(out, jv);
                    continue;
                }
                Class<?> cls = value.getClass();
                if (cls != valueClass) {
                    if (cls.isEnum()) {
                        TypeConverter.toJqValue(value, this).appendToBytes(out);
                        continue;
                    }
                    if (cls.isArray()) {
                        appendJsonBytes(value, out);
                        continue;
                    }
                    valueClass = cls;
                    elemKind = resolveElemKind(cls);
                    mapping = elemKind == ELEM_MAPPING ? (Mapping<Object>) getMapping(cls) : null;
                }
                writeElemBytes(value, elemKind, mapping, out, cycleStack);
            }
            out.writeByte('}');
            return;
        }
        for (var entry : map.entrySet()) {
            if (!first) out.writeByte(',');
            first = false;
            JqValues.appendJsonString(out, TypeConverter.mapWireKey(entry.getKey(), this));
            out.writeByte(':');
            Object value = entry.getValue();
            if (value == null) {
                out.writeNull();
                continue;
            }
            if (value instanceof JqValue jv) {
                JqValues.appendJqValue(out, jv);
                continue;
            }
            Class<?> cls = value.getClass();
            if (cls != valueClass) {
                if (cls.isEnum()) {
                    TypeConverter.toJqValue(value, this).appendToBytes(out);
                    continue;
                }
                if (cls.isArray()) {
                    appendJsonBytes(value, out);
                    continue;
                }
                valueClass = cls;
                elemKind = resolveElemKind(cls);
                mapping = elemKind == ELEM_MAPPING ? (Mapping<Object>) getMapping(cls) : null;
            }
            writeElemBytes(value, elemKind, mapping, out, cycleStack);
        }
        out.writeByte('}');
    }

    /**
     * Append a JSON array serialization of an object array directly to a
     * byte buffer — the array twin of {@link #appendJsonArrayBytes(
     * java.util.Collection, ByteOutput)} with the same scope, memo, and
     * dispatch semantics.
     *
     * @param array the elements to serialize (null renders {@code []})
     * @param out   the target byte buffer
     */
    public void appendJsonArrayBytes(Object[] array, ByteOutput out) {
        CycleStack tracked = pushSerializationCycle(array);
        try {
            IdentityScope scope = IdentityScope.enterOwned();
            if (scope == null) {
                appendJsonArrayBytesInner(array, out);
                return;
            }
            try {
                appendJsonArrayBytesInner(array, out);
            } finally {
                scope.close();
            }
        } finally {
            popSerializationCycle(array, tracked);
        }
    }

    @SuppressWarnings("unchecked")
    private void appendJsonArrayBytesInner(Object[] array, ByteOutput out) {
        out.writeByte('[');
        if (array == null) {
            out.writeByte(']');
            return;
        }
        CycleStack cycleStack = detectCircularReferences ? serializationStack() : null;
        Class<?> elementClass = null;
        Mapping<Object> mapping = null;
        int elemKind = ELEM_FALLBACK;
        for (int i = 0; i < array.length; i++) {
            Object element = array[i];
            if (i > 0) out.writeByte(',');
            if (element == null) {
                out.writeNull();
                continue;
            }
            if (element instanceof JqValue jv) {
                JqValues.appendJqValue(out, jv);
                continue;
            }
            Class<?> cls = element.getClass();
            if (cls != elementClass) {
                if (cls.isEnum()) {
                    TypeConverter.toJqValue(element, this).appendToBytes(out);
                    continue;
                }
                if (cls.isArray()) {
                    appendJsonBytes(element, out);
                    continue;
                }
                elementClass = cls;
                elemKind = resolveElemKind(cls);
                mapping = elemKind == ELEM_MAPPING ? (Mapping<Object>) getMapping(cls) : null;
            }
            writeElemBytes(element, elemKind, mapping, out, cycleStack);
        }
        out.writeByte(']');
    }

    /**
     * Append a JSON array serialization of a collection directly to a char
     * buffer — the char twin of {@link #appendJsonArrayBytes(
     * java.util.Collection, ByteOutput)}, with the same one identity scope,
     * local {@code (class, mapping)} memo, and element dispatch (issue
     * #273: Hibernate JSON columns serialize to a {@code String}, so the
     * byte twin would pay a UTF-8 encode plus {@code new String(...)}
     * decode round trip).
     *
     * @param collection the elements to serialize (null renders {@code []})
     * @param out        the target char buffer
     */
    public void appendJsonArray(java.util.Collection<?> collection, CharOutput out) {
        CycleStack tracked = pushSerializationCycle(collection);
        try {
            IdentityScope scope = IdentityScope.enterOwned();
            if (scope == null) {
                appendJsonArrayInner(collection, out);
                return;
            }
            try {
                appendJsonArrayInner(collection, out);
            } finally {
                scope.close();
            }
        } finally {
            popSerializationCycle(collection, tracked);
        }
    }

    @SuppressWarnings("unchecked")
    private void appendJsonArrayInner(java.util.Collection<?> collection, CharOutput out) {
        out.append('[');
        if (collection == null) {
            out.append(']');
            return;
        }
        CycleStack cycleStack = detectCircularReferences ? serializationStack() : null;
        Class<?> elementClass = null;
        Mapping<Object> mapping = null;
        int elemKind = ELEM_FALLBACK;
        if (collection instanceof java.util.List<?> list && collection instanceof java.util.RandomAccess) {
            for (int i = 0, n = list.size(); i < n; i++) {
                if (i > 0) out.append(',');
                Object element = list.get(i);
                if (element == null) {
                    out.append("null");
                    continue;
                }
                if (element instanceof JqValue jv) {
                    out.appendValue(jv);
                    continue;
                }
                Class<?> cls = element.getClass();
                if (cls != elementClass) {
                    if (cls.isEnum()) {
                        TypeConverter.toJqValue(element, this).appendTo(out);
                        continue;
                    }
                    if (cls.isArray()) {
                        appendJson(element, out);
                        continue;
                    }
                    elementClass = cls;
                    elemKind = resolveElemKind(cls);
                    mapping = elemKind == ELEM_MAPPING ? (Mapping<Object>) getMapping(cls) : null;
                }
                writeElemChars(element, elemKind, mapping, out, cycleStack);
            }
        } else {
            boolean first = true;
            for (Object element : collection) {
                if (!first) out.append(',');
                first = false;
                if (element == null) {
                    out.append("null");
                    continue;
                }
                if (element instanceof JqValue jv) {
                    out.appendValue(jv);
                    continue;
                }
                Class<?> cls = element.getClass();
                if (cls != elementClass) {
                    if (cls.isEnum()) {
                        TypeConverter.toJqValue(element, this).appendTo(out);
                        continue;
                    }
                    if (cls.isArray()) {
                        appendJson(element, out);
                        continue;
                    }
                    elementClass = cls;
                    elemKind = resolveElemKind(cls);
                    mapping = elemKind == ELEM_MAPPING ? (Mapping<Object>) getMapping(cls) : null;
                }
                writeElemChars(element, elemKind, mapping, out, cycleStack);
            }
        }
        out.append(']');
    }

    /**
     * Append a JSON object serialization of a map directly to a char buffer
     * with stringified keys in iteration order — the char twin of
     * {@link #appendJsonMapBytes(java.util.Map, ByteOutput)} with the same
     * scope, memo, and dispatch semantics.
     *
     * @param map the entries to serialize (null renders {@code {}})
     * @param out the target char buffer
     */
    public void appendJsonMap(java.util.Map<?, ?> map, CharOutput out) {
        CycleStack tracked = pushSerializationCycle(map);
        try {
            IdentityScope scope = IdentityScope.enterOwned();
            if (scope == null) {
                appendJsonMapInner(map, out);
                return;
            }
            try {
                appendJsonMapInner(map, out);
            } finally {
                scope.close();
            }
        } finally {
            popSerializationCycle(map, tracked);
        }
    }

    @SuppressWarnings("unchecked")
    private void appendJsonMapInner(java.util.Map<?, ?> map, CharOutput out) {
        out.append('{');
        if (map == null) {
            out.append('}');
            return;
        }
        CycleStack cycleStack = detectCircularReferences ? serializationStack() : null;
        boolean first = true;
        Class<?> valueClass = null;
        Mapping<Object> mapping = null;
        int elemKind = ELEM_FALLBACK;
        if (orderMapEntriesByKeys) {
            for (TypeConverter.WireEntry entry : TypeConverter.sortedMapEntries(map, this)) {
                if (!first) out.append(',');
                first = false;
                out.appendJsonString(entry.key());
                out.append(':');
                Object value = entry.value();
                if (value == null) {
                    out.append("null");
                    continue;
                }
                if (value instanceof JqValue jv) {
                    out.appendValue(jv);
                    continue;
                }
                Class<?> cls = value.getClass();
                if (cls != valueClass) {
                    if (cls.isEnum()) {
                        TypeConverter.toJqValue(value, this).appendTo(out);
                        continue;
                    }
                    if (cls.isArray()) {
                        appendJson(value, out);
                        continue;
                    }
                    valueClass = cls;
                    elemKind = resolveElemKind(cls);
                    mapping = elemKind == ELEM_MAPPING ? (Mapping<Object>) getMapping(cls) : null;
                }
                writeElemChars(value, elemKind, mapping, out, cycleStack);
            }
            out.append('}');
            return;
        }
        for (var entry : map.entrySet()) {
            if (!first) out.append(',');
            first = false;
            out.appendJsonString(TypeConverter.mapWireKey(entry.getKey(), this));
            out.append(':');
            Object value = entry.getValue();
            if (value == null) {
                out.append("null");
                continue;
            }
            if (value instanceof JqValue jv) {
                out.appendValue(jv);
                continue;
            }
            Class<?> cls = value.getClass();
            if (cls != valueClass) {
                if (cls.isEnum()) {
                    TypeConverter.toJqValue(value, this).appendTo(out);
                    continue;
                }
                if (cls.isArray()) {
                    appendJson(value, out);
                    continue;
                }
                valueClass = cls;
                elemKind = resolveElemKind(cls);
                mapping = elemKind == ELEM_MAPPING ? (Mapping<Object>) getMapping(cls) : null;
            }
            writeElemChars(value, elemKind, mapping, out, cycleStack);
        }
        out.append('}');
    }

    /**
     * Append a JSON array serialization of an object array directly to a
     * char buffer — the char twin of {@link #appendJsonArrayBytes(Object[],
     * ByteOutput)} with the same scope, memo, and dispatch semantics.
     *
     * @param array the elements to serialize (null renders {@code []})
     * @param out   the target char buffer
     */
    public void appendJsonArray(Object[] array, CharOutput out) {
        CycleStack tracked = pushSerializationCycle(array);
        try {
            IdentityScope scope = IdentityScope.enterOwned();
            if (scope == null) {
                appendJsonArrayInner(array, out);
                return;
            }
            try {
                appendJsonArrayInner(array, out);
            } finally {
                scope.close();
            }
        } finally {
            popSerializationCycle(array, tracked);
        }
    }

    @SuppressWarnings("unchecked")
    private void appendJsonArrayInner(Object[] array, CharOutput out) {
        out.append('[');
        if (array == null) {
            out.append(']');
            return;
        }
        CycleStack cycleStack = detectCircularReferences ? serializationStack() : null;
        Class<?> elementClass = null;
        Mapping<Object> mapping = null;
        int elemKind = ELEM_FALLBACK;
        for (int i = 0; i < array.length; i++) {
            Object element = array[i];
            if (i > 0) out.append(',');
            if (element == null) {
                out.append("null");
                continue;
            }
            if (element instanceof JqValue jv) {
                out.appendValue(jv);
                continue;
            }
            Class<?> cls = element.getClass();
            if (cls != elementClass) {
                if (cls.isEnum()) {
                    TypeConverter.toJqValue(element, this).appendTo(out);
                    continue;
                }
                if (cls.isArray()) {
                    appendJson(element, out);
                    continue;
                }
                elementClass = cls;
                elemKind = resolveElemKind(cls);
                mapping = elemKind == ELEM_MAPPING ? (Mapping<Object>) getMapping(cls) : null;
            }
            writeElemChars(element, elemKind, mapping, out, cycleStack);
        }
        out.append(']');
    }

    /**
     * Serialize a Java object directly to a {@link java.io.Writer} via a pooled
     * segmented {@link CharOutput}, writing {@code char[]} chunks without
     * constructing an intermediate {@link String}. Never closes or flushes the
     * caller's writer.
     *
     * @param value  the object to serialize (may be null)
     * @param writer the destination writer
     * @throws java.io.IOException if writing fails
     */
    public void writeJson(Object value, java.io.Writer writer) throws java.io.IOException {
        java.util.Objects.requireNonNull(writer, "writer");
        IdentityScope scope = IdentityScope.enterOwned();
        if (scope == null) {
            writeJsonInner(value, writer);
            return;
        }
        try {
            writeJsonInner(value, writer);
        } finally {
            scope.close();
        }
    }

    private void writeJsonInner(Object value, java.io.Writer writer) throws java.io.IOException {
        if (prettyPrint) {
            // Reuse the document writer so the envelope and formatting match
            // toJson/toJsonBytes (issue #294 review).
            writer.write(toJson(value));
            return;
        }
        try (CharOutput out = CharOutput.acquire()) {
            if (wrapRootValue && value != null) {
                out.append('{');
                out.appendJsonString(rootNameFor(value.getClass()));
                out.append(':');
                appendJson(value, out);
                out.append('}');
            } else {
                appendJson(value, out);
            }
            out.writeTo(writer);
        }
    }

    /**
     * Serialize a Java object directly to a {@link java.io.Writer} using a
     * declared supertype or parameterized type when supplied, streaming via a
     * pooled {@link CharOutput} without allocating an intermediate {@link String}.
     * Never closes or flushes the caller's writer.
     *
     * @param value        the object to serialize (may be null)
     * @param declaredType the declared type, or null for the runtime class
     * @param writer       the destination writer
     * @throws java.io.IOException if writing fails
     */
    public void writeJson(Object value, java.lang.reflect.Type declaredType,
                          java.io.Writer writer) throws java.io.IOException {
        java.util.Objects.requireNonNull(writer, "writer");
        if (declaredType == null || declaredType == Object.class || value == null
                || (declaredType instanceof Class<?> cls && cls == value.getClass())) {
            writeJson(value, writer);
            return;
        }
        if (declaredType instanceof ParameterizedType pt) {
            Class<?> raw = TypeConverter.rawClass(pt);
            ValueConverter<?> conv = raw != null && hasBridgeTypeConverters
                    ? bridgeTypeConverterFor(pt, raw) : null;
            if (conv == null || !conv.supportsSerialization()) {
                writeJson(value, writer);
                return;
            }
        }
        if (prettyPrint) {
            writer.write(toJson(value, declaredType));
            return;
        }
        JqValue tree = toJqValue(value, declaredType);
        try (CharOutput out = CharOutput.acquire()) {
            if (wrapRootValue) {
                out.append('{');
                out.appendJsonString(rootNameFor(value.getClass()));
                out.append(':');
                tree.appendTo(out);
                out.append('}');
            } else {
                tree.appendTo(out);
            }
            out.writeTo(writer);
        }
    }

    /**
     * Append the JSON serialization of a Java object directly to a segmented
     * {@link CharOutput} buffer, bypassing intermediate {@link JqValue} tree
     * construction when possible and bridging legacy {@code StringBuilder}
     * writers transparently.
     *
     * @param value the object to serialize (may be null)
     * @param out   the target char buffer
     */
    @SuppressWarnings("unchecked")
    public void appendJson(Object value, CharOutput out) {
        CycleStack tracked = pushSerializationCycle(value);
        try {
            IdentityScope scope = IdentityScope.enterOwned();
            if (scope == null) {
                appendJsonInner(value, out);
                return;
            }
            try {
                appendJsonInner(value, out);
            } finally {
                scope.close();
            }
        } finally {
            popSerializationCycle(value, tracked);
        }
    }

    @SuppressWarnings("unchecked")
    private void appendJsonInner(Object value, CharOutput out) {
        if (value == null) out.append("null");
        else {
            Class<?> cls = value.getClass();
            // Arrays, scalars, enums and collections have no mappable
            // structure: stream collections/maps directly when unoverridden;
            // render others via tree.
            if (cls.isArray() || !TypeConverter.routesThroughMapping(cls)) {
                if (value instanceof java.util.Collection<?> c && !hasTypeOverrideFor(cls)) {
                    appendJsonArrayInner(c, out);
                    return;
                }
                if (value instanceof java.util.Map<?, ?> m && !hasTypeOverrideFor(cls)) {
                    appendJsonMapInner(m, out);
                    return;
                }
                TypeConverter.toJqValue(value, this).appendTo(out);
                return;
            }
            Mapping<Object> mapping = (Mapping<Object>) getMapping(cls);
            if (usesBufferedJsonWriter(mapping)) mapping.appendJson(value, out, this);
            else LegacyJsonOutput.append(mapping, value, out, this);
        }
    }

    /**
     * Strictly deserialize a JSON string (issue #294): routes through the
     * byte path so strict parse options, direct readers and root
     * unwrapping all apply.
     *
     * @param json the JSON text
     * @param type the target class
     * @param <T>  the target type
     * @return the bound value
     */
    public <T> T fromJsonStrict(String json, Class<T> type) {
        java.util.Objects.requireNonNull(json, "json");
        ParseOptions opts = strictParseOptions();
        if (opts.maxRecordSize() >= 0 && json.length() > opts.maxRecordSize()) {
            JqValues.parseStrict(json, opts);
        }
        byte[] bytes = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (hasUnpairedSurrogate(json, bytes)) {
            return bindStrictValue(JqValues.parseStrict(json, opts), type);
        }
        return fromJsonStrict(bytes, type);
    }

    /**
     * Strictly deserialize a JSON string with explicit per-call {@link ParseOptions}.
     *
     * @param json    the JSON text
     * @param type    the target class
     * @param options per-call strict parse options (non-null)
     * @param <T>     the target type
     * @return the bound value
     */
    public <T> T fromJsonStrict(String json, Class<T> type, ParseOptions options) {
        java.util.Objects.requireNonNull(json, "json");
        java.util.Objects.requireNonNull(options, "options");
        if (options.equals(strictParseOptions())) {
            return fromJsonStrict(json, type);
        }
        return bindStrictValue(JqValues.parseStrict(json, options), type);
    }

    /**
     * Strictly deserialize a JSON string with a generic target.
     *
     * @param json the JSON text
     * @param type the target type
     * @param <T>  the target type
     * @return the bound value
     */
    public <T> T fromJsonStrict(String json, Type type) {
        java.util.Objects.requireNonNull(json, "json");
        ParseOptions opts = strictParseOptions();
        if (opts.maxRecordSize() >= 0 && json.length() > opts.maxRecordSize()) {
            JqValues.parseStrict(json, opts);
        }
        byte[] bytes = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (hasUnpairedSurrogate(json, bytes)) {
            return bindStrictValue(JqValues.parseStrict(json, opts), type);
        }
        return fromJsonStrict(bytes, type);
    }

    /**
     * Strictly deserialize a JSON string with a generic target and explicit per-call {@link ParseOptions}.
     */
    public <T> T fromJsonStrict(String json, Type type, ParseOptions options) {
        java.util.Objects.requireNonNull(json, "json");
        java.util.Objects.requireNonNull(options, "options");
        if (options.equals(strictParseOptions())) {
            return fromJsonStrict(json, type);
        }
        return bindStrictValue(JqValues.parseStrict(json, options), type);
    }

    /** Strictly deserialize UTF-8 JSON bytes with explicit per-call {@link ParseOptions}. */
    public <T> T fromJsonStrict(byte[] json, Class<T> type, ParseOptions options) {
        java.util.Objects.requireNonNull(json, "json");
        java.util.Objects.requireNonNull(options, "options");
        if (options.equals(strictParseOptions())) {
            return fromJsonStrict(json, type);
        }
        return bindStrictValue(JqValues.parseStrict(json, options), type);
    }

    /** Strictly deserialize UTF-8 JSON bytes with a generic target and explicit per-call {@link ParseOptions}. */
    public <T> T fromJsonStrict(byte[] json, Type type, ParseOptions options) {
        java.util.Objects.requireNonNull(json, "json");
        java.util.Objects.requireNonNull(options, "options");
        if (options.equals(strictParseOptions())) {
            return fromJsonStrict(json, type);
        }
        return bindStrictValue(JqValues.parseStrict(json, options), type);
    }

    /** Strictly deserialize a UTF-8 JSON byte slice with explicit per-call {@link ParseOptions}. */
    public <T> T fromJsonStrict(byte[] json, int offset, int length, Class<T> type, ParseOptions options) {
        java.util.Objects.requireNonNull(json, "json");
        java.util.Objects.requireNonNull(options, "options");
        java.util.Objects.checkFromIndexSize(offset, length, json.length);
        if (options.equals(strictParseOptions())) {
            return fromJsonStrict(json, offset, length, type);
        }
        if (options.maxRecordSize() >= 0 && length > options.maxRecordSize()) {
            JqValues.parseStrict(json, offset, length, options);
        }
        return bindStrictValue(JqValues.parseStrict(copySlice(json, offset, length), options), type);
    }

    /** Strictly deserialize a UTF-8 JSON byte slice with a generic target and explicit per-call {@link ParseOptions}. */
    public <T> T fromJsonStrict(byte[] json, int offset, int length, Type type, ParseOptions options) {
        java.util.Objects.requireNonNull(json, "json");
        java.util.Objects.requireNonNull(options, "options");
        java.util.Objects.checkFromIndexSize(offset, length, json.length);
        if (options.equals(strictParseOptions())) {
            return fromJsonStrict(json, offset, length, type);
        }
        if (options.maxRecordSize() >= 0 && length > options.maxRecordSize()) {
            JqValues.parseStrict(json, offset, length, options);
        }
        return bindStrictValue(JqValues.parseStrict(copySlice(json, offset, length), options), type);
    }

    private static boolean hasUnpairedSurrogate(String json, byte[] utf8) {
        int qBytes = 0;
        for (byte b : utf8) {
            if (b == '?') qBytes++;
        }
        if (qBytes == 0) return false;
        int qChars = 0;
        int idx = json.indexOf('?');
        while (idx >= 0) {
            qChars++;
            idx = json.indexOf('?', idx + 1);
        }
        return qBytes != qChars;
    }

    /**
     * Leniently deserialize UTF-8 JSON from a {@link java.nio.ByteBuffer}. Reads
     * from {@code buf.position()} to {@code buf.limit()} and advances the position
     * to the limit. Writable heap-backed buffers decode zero-copy on direct paths.
     */
    public <T> T fromJson(java.nio.ByteBuffer buf, Class<T> type) {
        java.util.Objects.requireNonNull(buf, "buf");
        if (buf.hasArray() && !buf.isReadOnly()) {
            int pos = buf.position();
            int rem = buf.remaining();
            T result = fromJson(buf.array(), buf.arrayOffset() + pos, rem, type);
            buf.position(pos + rem);
            return result;
        }
        byte[] bytes = new byte[buf.remaining()];
        buf.get(bytes);
        return fromJson(bytes, type);
    }

    /** Generic {@link Type} variant of {@link #fromJson(java.nio.ByteBuffer, Class)}. */
    public <T> T fromJson(java.nio.ByteBuffer buf, Type type) {
        java.util.Objects.requireNonNull(buf, "buf");
        if (buf.hasArray() && !buf.isReadOnly()) {
            int pos = buf.position();
            int rem = buf.remaining();
            T result = fromJson(buf.array(), buf.arrayOffset() + pos, rem, type);
            buf.position(pos + rem);
            return result;
        }
        byte[] bytes = new byte[buf.remaining()];
        buf.get(bytes);
        return fromJson(bytes, type);
    }

    /**
     * Strictly deserialize UTF-8 JSON from a {@link java.nio.ByteBuffer} using
     * {@link #strictParseOptions()}. Reads from {@code buf.position()} to
     * {@code buf.limit()} and advances the position to the limit. Writable
     * heap-backed buffers decode zero-copy on direct paths.
     */
    public <T> T fromJsonStrict(java.nio.ByteBuffer buf, Class<T> type) {
        return fromJsonStrict(buf, type, strictParseOptions());
    }

    /** Strictly deserialize UTF-8 JSON from a {@link java.nio.ByteBuffer} with explicit {@link ParseOptions}. */
    public <T> T fromJsonStrict(java.nio.ByteBuffer buf, Class<T> type, ParseOptions options) {
        java.util.Objects.requireNonNull(buf, "buf");
        java.util.Objects.requireNonNull(options, "options");
        if (buf.hasArray() && !buf.isReadOnly()) {
            int pos = buf.position();
            int rem = buf.remaining();
            T result = fromJsonStrict(buf.array(), buf.arrayOffset() + pos, rem, type, options);
            buf.position(pos + rem);
            return result;
        }
        long maxRec = options.maxRecordSize();
        if (maxRec >= 0 && buf.remaining() > maxRec) {
            JqValues.parseStrict(buf, options);
        }
        byte[] bytes = new byte[buf.remaining()];
        buf.get(bytes);
        return fromJsonStrict(bytes, type, options);
    }

    /** Generic {@link Type} variant of {@link #fromJsonStrict(java.nio.ByteBuffer, Class)}. */
    public <T> T fromJsonStrict(java.nio.ByteBuffer buf, Type type) {
        return fromJsonStrict(buf, type, strictParseOptions());
    }

    /** Generic {@link Type} variant of {@link #fromJsonStrict(java.nio.ByteBuffer, Class, ParseOptions)}. */
    public <T> T fromJsonStrict(java.nio.ByteBuffer buf, Type type, ParseOptions options) {
        java.util.Objects.requireNonNull(buf, "buf");
        java.util.Objects.requireNonNull(options, "options");
        if (buf.hasArray() && !buf.isReadOnly()) {
            int pos = buf.position();
            int rem = buf.remaining();
            T result = fromJsonStrict(buf.array(), buf.arrayOffset() + pos, rem, type, options);
            buf.position(pos + rem);
            return result;
        }
        long maxRec = options.maxRecordSize();
        if (maxRec >= 0 && buf.remaining() > maxRec) {
            JqValues.parseStrict(buf, options);
        }
        byte[] bytes = new byte[buf.remaining()];
        buf.get(bytes);
        return fromJsonStrict(bytes, type, options);
    }

    @SuppressWarnings("unchecked")
    private <T> T bindStrictValue(JqValue value, Class<T> type) {
        if (unwrapRootValue) {
            return fromUnwrapped(value, type);
        }
        if (value instanceof JqNull) {
            TypeConverter.Kind scalarKind = TypeConverter.resolveKind(type, type);
            return isDirectTypeConverterClass(type, scalarKind)
                    ? fromJqValue(value, type)
                    : (T) TypeConverter.missingValue(type);
        }
        return fromJqValueDocument(value, type);
    }

    @SuppressWarnings("unchecked")
    private <T> T bindStrictValue(JqValue value, Type type) {
        if (type instanceof Class<?> cls) {
            return bindStrictValue(value, (Class<T>) cls);
        }
        if (unwrapRootValue) {
            return fromUnwrapped(value, type);
        }
        if (value instanceof JqNull) {
            return (T) TypeConverter.missingValue(type);
        }
        return fromJqValueDocument(value, type);
    }

    /**
     * Lenient InputStream read (issue #294). The stream is fully consumed
     * but never closed.
     *
     * <p><strong>Security:</strong> this overload buffers the entire input
     * ({@code readAllBytes()}/{@code StringBuilder}) with no size limit.
     * Bound the source upstream (HTTP body limit, file size check, or stream
     * the records with {@code streamFromJson*}) when it is untrusted.</p>
     *
     * @param in   the JSON source
     * @param type the target class
     * @param <T>  the target type
     * @return the bound value
     */
    public <T> T fromJson(java.io.InputStream in, Class<T> type) {
        return fromJson(readAll(in), type);
    }

    /**
     * Lenient InputStream read with a generic target.
     *
     * <p><strong>Security:</strong> this overload buffers the entire input
     * ({@code readAllBytes()}/{@code StringBuilder}) with no size limit.
     * Bound the source upstream (HTTP body limit, file size check, or stream
     * the records with {@code streamFromJson*}) when it is untrusted.</p>
     *
     * @param in   the JSON source
     * @param type the target type
     * @param <T>  the target type
     * @return the bound value
     */
    public <T> T fromJson(java.io.InputStream in, Type type) {
        return fromJson(readAll(in), type);
    }

    /**
     * Strict InputStream read (issue #294). The stream is fully consumed
     * but never closed.
     *
     * <p><strong>Security:</strong> by default {@link ParseOptions#maxRecordSize()}
     * is unlimited ({@code -1}), so this overload buffers the entire input
     * unless {@link ParseOptions#withMaxRecordSize(long)} is configured on the
     * mapper, the source is bounded upstream, or records are streamed with
     * {@code streamFromJsonStrict*}.</p>
     *
     * @param in   the JSON source
     * @param type the target class
     * @param <T>  the target type
     * @return the bound value
     */
    public <T> T fromJsonStrict(java.io.InputStream in, Class<T> type) {
        return fromJsonStrict(readAllStrict(in, strictParseOptions()), type);
    }

    /** Strictly deserialize JSON from an {@link java.io.InputStream} with explicit per-call {@link ParseOptions}. */
    public <T> T fromJsonStrict(java.io.InputStream in, Class<T> type, ParseOptions options) {
        java.util.Objects.requireNonNull(options, "options");
        return fromJsonStrict(readAllStrict(in, options), type, options);
    }

    /**
     * Strict InputStream read with a generic target.
     *
     * <p><strong>Security:</strong> by default {@link ParseOptions#maxRecordSize()}
     * is unlimited ({@code -1}), so this overload buffers the entire input
     * unless {@link ParseOptions#withMaxRecordSize(long)} is configured on the
     * mapper, the source is bounded upstream, or records are streamed with
     * {@code streamFromJsonStrict*}.</p>
     *
     * @param in   the JSON source
     * @param type the target type
     * @param <T>  the target type
     * @return the bound value
     */
    public <T> T fromJsonStrict(java.io.InputStream in, Type type) {
        return fromJsonStrict(readAllStrict(in, strictParseOptions()), type);
    }

    /** Strictly deserialize JSON from an {@link java.io.InputStream} with a generic target and explicit {@link ParseOptions}. */
    public <T> T fromJsonStrict(java.io.InputStream in, Type type, ParseOptions options) {
        java.util.Objects.requireNonNull(options, "options");
        return fromJsonStrict(readAllStrict(in, options), type, options);
    }

    /**
     * Lenient Reader read (issue #294). The reader is fully consumed but
     * never closed.
     *
     * <p><strong>Security:</strong> this overload buffers the entire input
     * ({@code readAllBytes()}/{@code StringBuilder}) with no size limit.
     * Bound the source upstream (HTTP body limit, file size check, or stream
     * the records with {@code streamFromJson*}) when it is untrusted.</p>
     *
     * @param reader the JSON source
     * @param type   the target class
     * @param <T>    the target type
     * @return the bound value
     */
    public <T> T fromJson(java.io.Reader reader, Class<T> type) {
        return fromJson(readAll(reader), type);
    }

    /**
     * Lenient Reader read with a generic target.
     *
     * <p><strong>Security:</strong> this overload buffers the entire input
     * ({@code readAllBytes()}/{@code StringBuilder}) with no size limit.
     * Bound the source upstream (HTTP body limit, file size check, or stream
     * the records with {@code streamFromJson*}) when it is untrusted.</p>
     *
     * @param reader the JSON source
     * @param type   the target type
     * @param <T>    the target type
     * @return the bound value
     */
    public <T> T fromJson(java.io.Reader reader, Type type) {
        return fromJson(readAll(reader), type);
    }

    /**
     * Strict Reader read (issue #294). The reader is fully consumed but
     * never closed.
     *
     * <p><strong>Security:</strong> by default {@link ParseOptions#maxRecordSize()}
     * is unlimited ({@code -1}), so this overload buffers the entire input
     * unless {@link ParseOptions#withMaxRecordSize(long)} is configured on the
     * mapper or the source is bounded upstream.</p>
     *
     * @param reader the JSON source
     * @param type   the target class
     * @param <T>    the target type
     * @return the bound value
     */
    public <T> T fromJsonStrict(java.io.Reader reader, Class<T> type) {
        return fromJsonStrict(readAllStrict(reader, strictParseOptions()), type);
    }

    /** Strictly deserialize JSON from a {@link java.io.Reader} with explicit per-call {@link ParseOptions}. */
    public <T> T fromJsonStrict(java.io.Reader reader, Class<T> type, ParseOptions options) {
        java.util.Objects.requireNonNull(options, "options");
        return fromJsonStrict(readAllStrict(reader, options), type, options);
    }

    /**
     * Strict Reader read with a generic target.
     *
     * <p><strong>Security:</strong> by default {@link ParseOptions#maxRecordSize()}
     * is unlimited ({@code -1}), so this overload buffers the entire input
     * unless {@link ParseOptions#withMaxRecordSize(long)} is configured on the
     * mapper or the source is bounded upstream.</p>
     *
     * @param reader the JSON source
     * @param type   the target type
     * @param <T>    the target type
     * @return the bound value
     */
    public <T> T fromJsonStrict(java.io.Reader reader, Type type) {
        return fromJsonStrict(readAllStrict(reader, strictParseOptions()), type);
    }

    /** Strictly deserialize JSON from a {@link java.io.Reader} with a generic target and explicit {@link ParseOptions}. */
    public <T> T fromJsonStrict(java.io.Reader reader, Type type, ParseOptions options) {
        java.util.Objects.requireNonNull(options, "options");
        return fromJsonStrict(readAllStrict(reader, options), type, options);
    }

    private static byte[] readAllStrict(java.io.InputStream in, ParseOptions opts) {
        java.util.Objects.requireNonNull(in, "in");
        try {
            return JqValues.readBoundedStream(in, opts.maxRecordSize());
        } catch (java.io.IOException e) {
            throw new JqMapperException("Cannot read JSON input stream", e);
        }
    }

    private static String readAllStrict(java.io.Reader reader, ParseOptions opts) {
        java.util.Objects.requireNonNull(reader, "reader");
        long maxRec = opts.maxRecordSize();
        if (maxRec < 0) {
            return readAll(reader);
        }
        try {
            var out = new StringBuilder(256);
            char[] buf = new char[4096];
            int n;
            while ((n = reader.read(buf)) >= 0) {
                if (n > maxRec - out.length()) {
                    // Every UTF-16 char encodes to >= 1 UTF-8 byte; fail fast without buffering more.
                    out.append(buf, 0, (int) Math.min(n, (maxRec - out.length()) + 1));
                    JqValues.parseStrict(out.toString(), opts);
                }
                out.append(buf, 0, n);
            }
            return out.toString();
        } catch (java.io.IOException e) {
            throw new JqMapperException("Cannot read JSON reader", e);
        }
    }

    private static byte[] readAll(java.io.InputStream in) {
        java.util.Objects.requireNonNull(in, "in");
        try {
            return in.readAllBytes();
        } catch (java.io.IOException e) {
            throw new JqMapperException("Cannot read JSON input stream", e);
        }
    }

    private static String readAll(java.io.Reader reader) {
        java.util.Objects.requireNonNull(reader, "reader");
        try {
            var out = new StringBuilder(256);
            char[] buf = new char[4096];
            int n;
            while ((n = reader.read(buf)) >= 0) out.append(buf, 0, n);
            return out.toString();
        } catch (java.io.IOException e) {
            throw new JqMapperException("Cannot read JSON reader", e);
        }
    }

    /**
     * Serialize a value to a JSON OutputStream (issue #294): UTF-8
     * document bytes honoring wrapRootValue/prettyPrint. The stream is
     * flushed but never closed.
     *
     * @param value the value to serialize
     * @param out   the destination stream
     * @throws java.io.IOException if writing fails
     */
    public void writeJson(Object value, java.io.OutputStream out) throws java.io.IOException {
        java.util.Objects.requireNonNull(out, "out");
        if (value == null) {
            out.write(NULL_BYTES);
            out.flush();
            return;
        }
        if (prettyPrint) {
            out.write(toJson(value).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.flush();
            return;
        }
        ByteOutput buf = JqValues.acquireByteBuffer();
        try {
            if (wrapRootValue) {
                buf.writeByte('{');
                buf.writeJsonString(rootNameFor(value.getClass()));
                buf.writeByte(':');
                appendJsonBytes(value, buf);
                buf.writeByte('}');
            } else {
                appendJsonBytes(value, buf);
            }
        } catch (Throwable t) {
            JqValues.discardByteBuffer(buf);
            throw t;
        }
        JqValues.writeByteBuffer(buf, out);
        out.flush();
    }

    /**
     * Serialize a value to a JSON OutputStream using a declared supertype or
     * parameterized type when supplied. The stream is flushed but never closed.
     *
     * @param value        the value to serialize
     * @param declaredType the declared type, or null for the runtime class
     * @param out          the destination stream
     * @throws java.io.IOException if writing fails
     */
    public void writeJson(Object value, java.lang.reflect.Type declaredType,
            java.io.OutputStream out) throws java.io.IOException {
        java.util.Objects.requireNonNull(out, "out");
        if (declaredType == null || declaredType == Object.class || value == null
                || (declaredType instanceof Class<?> cls && cls == value.getClass())) {
            writeJson(value, out);
            return;
        }
        if (declaredType instanceof ParameterizedType pt) {
            Class<?> raw = TypeConverter.rawClass(pt);
            ValueConverter<?> conv = raw != null && hasBridgeTypeConverters
                    ? bridgeTypeConverterFor(pt, raw) : null;
            if (conv == null || !conv.supportsSerialization()) {
                writeJson(value, out);
                return;
            }
        }
        if (prettyPrint) {
            out.write(toJson(value, declaredType)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.flush();
            return;
        }
        JqValue tree = toJqValue(value, declaredType);
        ByteOutput buf = JqValues.acquireByteBuffer();
        try {
            if (wrapRootValue) {
                buf.writeByte('{');
                buf.writeJsonString(rootNameFor(value.getClass()));
                buf.writeByte(':');
                tree.appendToBytes(buf);
                buf.writeByte('}');
            } else {
                tree.appendToBytes(buf);
            }
        } catch (Throwable t) {
            JqValues.discardByteBuffer(buf);
            throw t;
        }
        JqValues.writeByteBuffer(buf, out);
        out.flush();
    }

    /**
     * Convert a value between Java types through the mapper (issue #294):
     * {@code convertValue(bean, Record.class)} binds the bean's JSON form
     * to the target. Honors custom converters and bridge metadata on both
     * sides; the tree is structural (no root envelope).
     *
     * @param fromValue the source value (may be null)
     * @param type      the target class
     * @param <T>       the target type
     * @return the converted value, or null
     */
    @SuppressWarnings("unchecked")
    public <T> T convertValue(Object fromValue, Class<T> type) {
        if (fromValue == null) return null;
        return fromJqValue(toJqValue(fromValue), type);
    }

    /**
     * Convert a value between Java types with a generic target.
     *
     * @param fromValue the source value (may be null)
     * @param type      the target type
     * @param <T>       the target type
     * @return the converted value, or null
     */
    @SuppressWarnings("unchecked")
    public <T> T convertValue(Object fromValue, Type type) {
        if (fromValue == null) return null;
        return fromJqValue(toJqValue(fromValue), type);
    }

    // ---- TypeToken<T> convenience overloads ----

    /** Deserialize a JqValue using a {@link TypeToken} (e.g. {@code new TypeToken<List<Item>>(){}}). */
    public <T> T fromJqValue(JqValue value, TypeToken<T> typeToken) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return fromJqValue(value, typeToken.getType());
    }

    /** Deserialize a JSON string using a {@link TypeToken}. */
    public <T> T fromJson(String json, TypeToken<T> typeToken) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return fromJson(json, typeToken.getType());
    }

    /** Deserialize JSON bytes using a {@link TypeToken}. */
    public <T> T fromJson(byte[] json, TypeToken<T> typeToken) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return fromJson(json, typeToken.getType());
    }

    /** Deserialize a JSON byte slice using a {@link TypeToken}. */
    public <T> T fromJson(byte[] json, int offset, int length, TypeToken<T> typeToken) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return fromJson(json, offset, length, typeToken.getType());
    }

    /** Deserialize JSON from an InputStream using a {@link TypeToken}. */
    public <T> T fromJson(java.io.InputStream in, TypeToken<T> typeToken) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return fromJson(in, typeToken.getType());
    }

    /** Deserialize JSON from a Reader using a {@link TypeToken}. */
    public <T> T fromJson(java.io.Reader reader, TypeToken<T> typeToken) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return fromJson(reader, typeToken.getType());
    }

    /** Deserialize JSON from a {@link java.nio.ByteBuffer} using a {@link TypeToken}. */
    public <T> T fromJson(java.nio.ByteBuffer buf, TypeToken<T> typeToken) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return fromJson(buf, typeToken.getType());
    }

    /** Strictly deserialize a JSON string using a {@link TypeToken}. */
    public <T> T fromJsonStrict(String json, TypeToken<T> typeToken) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return fromJsonStrict(json, typeToken.getType());
    }

    /** Strictly deserialize a JSON string using a {@link TypeToken} and explicit {@link ParseOptions}. */
    public <T> T fromJsonStrict(String json, TypeToken<T> typeToken, ParseOptions options) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return fromJsonStrict(json, typeToken.getType(), options);
    }

    /** Strictly deserialize JSON bytes using a {@link TypeToken}. */
    public <T> T fromJsonStrict(byte[] json, TypeToken<T> typeToken) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return fromJsonStrict(json, typeToken.getType());
    }

    /** Strictly deserialize JSON bytes using a {@link TypeToken} and explicit {@link ParseOptions}. */
    public <T> T fromJsonStrict(byte[] json, TypeToken<T> typeToken, ParseOptions options) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return fromJsonStrict(json, typeToken.getType(), options);
    }

    /** Strictly deserialize a JSON byte slice using a {@link TypeToken}. */
    public <T> T fromJsonStrict(byte[] json, int offset, int length, TypeToken<T> typeToken) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return fromJsonStrict(json, offset, length, typeToken.getType());
    }

    /** Strictly deserialize a JSON byte slice using a {@link TypeToken} and explicit {@link ParseOptions}. */
    public <T> T fromJsonStrict(byte[] json, int offset, int length, TypeToken<T> typeToken, ParseOptions options) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return fromJsonStrict(json, offset, length, typeToken.getType(), options);
    }

    /** Strictly deserialize JSON from a {@link java.nio.ByteBuffer} using a {@link TypeToken}. */
    public <T> T fromJsonStrict(java.nio.ByteBuffer buf, TypeToken<T> typeToken) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return fromJsonStrict(buf, typeToken.getType());
    }

    /** Strictly deserialize JSON from a {@link java.nio.ByteBuffer} using a {@link TypeToken} and explicit {@link ParseOptions}. */
    public <T> T fromJsonStrict(java.nio.ByteBuffer buf, TypeToken<T> typeToken, ParseOptions options) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return fromJsonStrict(buf, typeToken.getType(), options);
    }

    /** Strictly deserialize JSON from an InputStream using a {@link TypeToken}. */
    public <T> T fromJsonStrict(java.io.InputStream in, TypeToken<T> typeToken) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return fromJsonStrict(in, typeToken.getType());
    }

    /** Strictly deserialize JSON from an InputStream using a {@link TypeToken} and explicit {@link ParseOptions}. */
    public <T> T fromJsonStrict(java.io.InputStream in, TypeToken<T> typeToken, ParseOptions options) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return fromJsonStrict(in, typeToken.getType(), options);
    }

    /** Strictly deserialize JSON from a Reader using a {@link TypeToken}. */
    public <T> T fromJsonStrict(java.io.Reader reader, TypeToken<T> typeToken) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return fromJsonStrict(reader, typeToken.getType());
    }

    /** Strictly deserialize JSON from a Reader using a {@link TypeToken} and explicit {@link ParseOptions}. */
    public <T> T fromJsonStrict(java.io.Reader reader, TypeToken<T> typeToken, ParseOptions options) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return fromJsonStrict(reader, typeToken.getType(), options);
    }

    /** Convert a value to a generic target type described by a {@link TypeToken}. */
    public <T> T convertValue(Object fromValue, TypeToken<T> typeToken) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return convertValue(fromValue, typeToken.getType());
    }

    /** Stream NDJSON / concatenated JSON records from {@code in} using a {@link TypeToken}. */
    public <T> java.util.stream.Stream<T> streamFromJson(java.io.InputStream in, TypeToken<T> typeToken) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return streamFromJson(in, typeToken.getType());
    }

    /** Strictly stream NDJSON / concatenated JSON records from {@code in} using a {@link TypeToken}. */
    public <T> java.util.stream.Stream<T> streamFromJsonStrict(java.io.InputStream in, TypeToken<T> typeToken) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return streamFromJsonStrict(in, typeToken.getType());
    }

    /** Strictly stream NDJSON records from {@code in} using a {@link TypeToken} and explicit {@link ParseOptions}. */
    public <T> java.util.stream.Stream<T> streamFromJsonStrict(java.io.InputStream in, TypeToken<T> typeToken,
                                                               ParseOptions options) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return streamFromJsonStrict(in, typeToken.getType(), options);
    }

    /** Stream JSON Lines records from {@code in} using a {@link TypeToken}. */
    public <T> java.util.stream.Stream<T> streamLinesFromJson(java.io.InputStream in, TypeToken<T> typeToken) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return streamLinesFromJson(in, typeToken.getType());
    }

    /** Stream JSON Lines records from {@code in} using a {@link TypeToken} with damaged-line recovery. */
    public <T> java.util.stream.Stream<T> streamLinesFromJson(java.io.InputStream in, TypeToken<T> typeToken,
                                                              JsonStreamReader.LineErrorHandler onError) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return streamLinesFromJson(in, typeToken.getType(), onError);
    }

    /** Strictly stream JSON Lines records from {@code in} using a {@link TypeToken}. */
    public <T> java.util.stream.Stream<T> streamLinesFromJsonStrict(java.io.InputStream in, TypeToken<T> typeToken) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return streamLinesFromJsonStrict(in, typeToken.getType());
    }

    /** Strictly stream JSON Lines records using a {@link TypeToken} and explicit {@link ParseOptions}. */
    public <T> java.util.stream.Stream<T> streamLinesFromJsonStrict(java.io.InputStream in, TypeToken<T> typeToken,
                                                                    ParseOptions options) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return streamLinesFromJsonStrict(in, typeToken.getType(), options);
    }

    /** Strictly stream JSON Lines records using a {@link TypeToken} with damaged-line recovery. */
    public <T> java.util.stream.Stream<T> streamLinesFromJsonStrict(java.io.InputStream in, TypeToken<T> typeToken,
                                                                    JsonStreamReader.LineErrorHandler onError) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return streamLinesFromJsonStrict(in, typeToken.getType(), onError);
    }

    /** Strictly stream JSON Lines records using a {@link TypeToken}, explicit {@link ParseOptions}, and damaged-line recovery. */
    public <T> java.util.stream.Stream<T> streamLinesFromJsonStrict(java.io.InputStream in, TypeToken<T> typeToken,
                                                                    ParseOptions options,
                                                                    JsonStreamReader.LineErrorHandler onError) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return streamLinesFromJsonStrict(in, typeToken.getType(), options, onError);
    }

    /** Stream elements of a top-level JSON array from {@code in} using a {@link TypeToken}. */
    public <T> java.util.stream.Stream<T> streamArrayFromJson(java.io.InputStream in, TypeToken<T> typeToken) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return streamArrayFromJson(in, typeToken.getType());
    }

    /** Strictly stream elements of a top-level JSON array from {@code in} using a {@link TypeToken}. */
    public <T> java.util.stream.Stream<T> streamArrayFromJsonStrict(java.io.InputStream in, TypeToken<T> typeToken) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return streamArrayFromJsonStrict(in, typeToken.getType());
    }

    /** Strictly stream elements of a top-level JSON array using a {@link TypeToken} and explicit {@link ParseOptions}. */
    public <T> java.util.stream.Stream<T> streamArrayFromJsonStrict(java.io.InputStream in, TypeToken<T> typeToken,
                                                                    ParseOptions options) {
        java.util.Objects.requireNonNull(typeToken, "typeToken");
        return streamArrayFromJsonStrict(in, typeToken.getType(), options);
    }

    /**
     * Serialize a value to Jackson-style pretty-printed JSON, independent
     * of the mapper's {@code prettyPrint} switch (issue #294).
     *
     * @param value the value to serialize
     * @return the indented JSON document
     */
    public String toPrettyJson(Object value) {
        return toPrettyJson(value, io.hyperfoil.tools.jjq.value.PrettyPrintOptions.JACKSON);
    }

    /**
     * Serialize a value with the given pretty-print options.
     *
     * @param value   the value to serialize
     * @param options the formatting options
     * @return the formatted JSON document
     */
    public String toPrettyJson(Object value,
            io.hyperfoil.tools.jjq.value.PrettyPrintOptions options) {
        java.util.Objects.requireNonNull(options, "options");
        if (value == null) return "null";
        // Format the compact document once (never the already-pretty
        // mapper output) and keep the root envelope when configured.
        String compact = toCompactJson(value);
        if (wrapRootValue) compact = wrapRoot(value.getClass(), compact);
        return JqValues.toPrettyJsonString(JqValues.parse(compact), options);
    }

    /**
     * Serialize a Java record to a UTF-8 JSON byte array.
     * Uses direct-to-bytes serialization when a generated mapping provides
     * {@code appendJsonBytes}, bypassing intermediate JqValue tree construction.
     *
     * @param value the record instance to serialize
     * @return the UTF-8 encoded JSON byte array
     */
    public byte[] toJsonBytes(Object value) {
        if (value == null) return new byte[]{'n', 'u', 'l', 'l'};
        if (prettyPrint) return toJson(value).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        ByteOutput out = JqValues.acquireByteBuffer();
        try {
            if (wrapRootValue) {
                // Envelope and body in one buffer (no second copy).
                out.writeByte('{');
                out.writeJsonString(rootNameFor(value.getClass()));
                out.writeByte(':');
                appendJsonBytes(value, out);
                out.writeByte('}');
            } else {
                appendJsonBytes(value, out);
            }
            return JqValues.releaseByteBuffer(out);
        } catch (Throwable t) {
            JqValues.discardByteBuffer(out);
            throw t;
        }
    }

    /**
     * The envelope name for a class: native {@code @JqRootName} first,
     * then bridges, then the simple class name (Jackson parity).
     */
    private String rootNameFor(Class<?> type) {
        // Jackson resolves class annotations through the superclass chain
        // (annotation introspection, not @Inherited) and mix-ins supply
        // what the target lacks (issue #291 review).
        for (Class<?> level = type; level != null && level != Object.class;
                level = level.getSuperclass()) {
            JqRootName nativeName = level.getAnnotation(JqRootName.class);
            if (nativeName != null && !nativeName.value().isEmpty()) return nativeName.value();
        }
        for (AnnotationBridge bridge : bridges) {
            String name = bridge.resolveRootName(type);
            if (name != null && !name.isEmpty()) return name;
        }
        // Mix-ins supply what the target lacks, native first then bridges.
        Class<?> mixin = mixInFor(type);
        if (mixin != null) {
            JqRootName mixinNative = mixin.getAnnotation(JqRootName.class);
            if (mixinNative != null && !mixinNative.value().isEmpty()) return mixinNative.value();
            for (AnnotationBridge bridge : bridges) {
                String name = bridge.resolveRootName(mixin);
                if (name != null && !name.isEmpty()) return name;
            }
        }
        String simple = type.getSimpleName();
        return simple.isEmpty() ? type.getName() : simple;
    }

    /** WRAP_ROOT_VALUE under the runtime type's root name (String writer). */
    private String wrapRoot(Class<?> runtimeType, String json) {
        StringBuilder sb = new StringBuilder(json.length() + 16);
        sb.append('{');
        JqValues.appendJsonString(sb, rootNameFor(runtimeType));
        sb.append(':').append(json).append('}');
        return sb.toString();
    }

    /**
     * Bind a whole parsed document, honoring {@code unwrapRootValue}.
     * Integrations that parse to a {@code JqValue} themselves (Jakarta /
     * Quarkus REST readers) call this instead of {@code fromJqValue} so the
     * envelope is validated and stripped exactly like the direct readers.
     *
     * @param value the parsed document (may be null)
     * @param type  the target type
     * @param <T>   the target type
     * @return the bound value, or null for JSON null
     */
    @SuppressWarnings("unchecked")
    public <T> T fromJqValueDocument(JqValue value, Type type) {
        if (!unwrapRootValue) return fromJqValue(value, type);
        return fromUnwrapped(value, type);
    }

    /**
     * UNWRAP_ROOT_VALUE: validate the single-property envelope against the
     * target's root name and bind the inner value. JSON null stays null;
     * anything but a single-property object fails (Jackson parity).
     */
    @SuppressWarnings("unchecked")
    private <T> T fromUnwrapped(JqValue document, Type type) {
        Class<?> raw = TypeConverter.rawClass(type);
        JqValue inner = unwrapEnvelope(document, raw);
        if (inner == null || inner instanceof JqNull) {
            return (T) TypeConverter.missingValue(type);
        }
        return (T) fromJqValue(inner, type);
    }

    /** Validate and strip a WRAP_ROOT_VALUE envelope (null-safe). */
    private JqValue unwrapEnvelope(JqValue document, Class<?> raw) {
        if (document == null || document instanceof JqNull) return document;
        if (!(document instanceof io.hyperfoil.tools.jjq.value.JqObject envelope)
                || envelope.size() != 1) {
            throw new JqMapperException("Root unwrapping expects a single-property JSON"
                    + " object for " + raw.getSimpleName() + ", got "
                    + (document instanceof io.hyperfoil.tools.jjq.value.JqObject obj
                            ? obj.size() + " properties"
                            : document.type().name().toLowerCase(java.util.Locale.ROOT)));
        }
        String actual = envelope.keyAt(0);
        String expected = rootNameFor(raw);
        if (!expected.equals(actual)) {
            throw new JqMapperException("Root name '" + actual + "' does not match expected ('"
                    + expected + "') for " + raw.getSimpleName());
        }
        return envelope.valueAt(0);
    }

    /** Reflection mapping cache for updateValue (concrete mutable POJOs). */
    private final java.util.concurrent.ConcurrentHashMap<Class<?>, ClassMapping<?>> updateMappings =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Merge JSON fields into an existing mutable POJO (issue #294): keys
     * present in the document overwrite, absent keys keep their current
     * values (HTTP PATCH). Lenient parse; JSON null returns null.
     *
     * <p><strong>Security:</strong> this is a mass-assignment surface. Every
     * writable property the mapping exposes is assignable from the document,
     * including fields a create-only DTO might not expect. Use strict parsing
     * ({@link #updateValueStrict(Object, byte[])}), {@code @JqIgnore},
     * {@code READ_ONLY}/{@code WRITE_ONLY}, views, and
     * {@code @SecureField} to constrain the writable set; never pass an
     * unvalidated request body to a privileged target.</p>
     *
     * @param target the instance to update (must be non-null)
     * @param json   the incoming JSON document
     * @param <T>    the target type
     * @return the updated instance
     */
    public <T> T updateValue(T target, byte[] json) {
        return updateJqValue(target, JqValues.parse(json));
    }

    /**
     * String variant of {@link #updateValue(Object, byte[])}.
     *
     * @param target the instance to update
     * @param json   the incoming JSON text
     * @param <T>    the target type
     * @return the updated instance
     */
    public <T> T updateValue(T target, String json) {
        return updateValue(target, json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * Strict variant of {@link #updateValue(Object, byte[])}: honors
     * {@code Builder.parseOptions} and {@code unwrapRootValue}.
     *
     * @param target the instance to update
     * @param json   the incoming JSON document
     * @param <T>    the target type
     * @return the updated instance
     */
    public <T> T updateValueStrict(T target, byte[] json) {
        return updateJqValue(target, JqValues.parseStrict(json, strictParseOptions()));
    }

    /**
     * String variant of {@link #updateValueStrict(Object, byte[])}.
     *
     * @param target the instance to update
     * @param json   the incoming JSON text
     * @param <T>    the target type
     * @return the updated instance
     */
    public <T> T updateValueStrict(T target, String json) {
        return updateValueStrict(target, json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * Merge an already-parsed JSON value into an existing mutable POJO.
     * Records, builders, creators and converter-owned types cannot be
     * updated in place and fail fast; the root envelope is honored when
     * {@code unwrapRootValue} is enabled.
     *
     * @param target the instance to update (must be non-null)
     * @param value  the parsed document
     * @param <T>    the target type
     * @return the updated instance, or null for JSON null
     */
    @SuppressWarnings("unchecked")
    public <T> T updateJqValue(T target, JqValue value) {
        if (target == null) {
            throw new JqMapperException("updateValue needs a non-null target instance");
        }
        Class<T> type = (Class<T>) target.getClass();
        if (type.isRecord()) {
            throw new JqMapperException("updateValue on " + type.getName()
                    + " is not supported: the type constructs through its"
                    + " canonical record constructor");
        }
        if (type.isArray() || type.isEnum() || type.isPrimitive()
                || !TypeConverter.routesThroughMapping(type)) {
            throw new JqMapperException("updateValue on " + type.getName()
                    + " is not supported: only mutable POJOs can be updated");
        }
        if (registeredConverter(type) != null) {
            throw new JqMapperException("updateValue on " + type.getName()
                    + " is not supported: a registered converter owns the wire form");
        }
        if (unwrapRootValue) value = unwrapEnvelope(value, type);
        JqValue inner = value;
        IdentityScope scope = IdentityScope.enterOwned();
        if (scope == null) return updateBound(target, type, inner);
        try {
            return updateBound(target, type, inner);
        } finally {
            scope.close();
        }
    }

    /** TypeBindings-aware wrapper around {@link #updateBound}. */
    private <T> T updateBound(T target, Class<T> type, JqValue value) {
        if (!TypeBindings.isActiveFor(type) && TypeBindings.hasGenericSuperchain(type)) {
            TypeBindings token = TypeBindings.enterFor(type, type);
            try {
                return updateBoundTyped(target, type, value);
            } finally {
                TypeBindings.leave(token);
            }
        }
        return updateBoundTyped(target, type, value);
    }

    /** Resolve the mapping and merge (identity scope + bindings active). */
    @SuppressWarnings("unchecked")
    private <T> T updateBoundTyped(T target, Class<T> type, JqValue value) {
        ClassMapping<T> mapping;
        Mapping<T> existing;
        try {
            existing = (Mapping<T>) getMapping(type);
        } catch (JqMapperException e) {
            existing = null;
        }
        if (existing instanceof ClassMapping<T> cm) {
            mapping = cm;
        } else {
            mapping = (ClassMapping<T>) updateMappings.computeIfAbsent(type,
                    t -> ClassMapping.forClass((Class) t, mixInFor((Class) t), bridges,
                            PolyMapping.resolvePolyMember((Class) t, bridges), mappingDefaults));
        }
        return mapping.updateFromJqValue(target, value, this);
    }

    /**
     * Append the JSON serialization of a Java object directly to a StringBuilder,
     * bypassing intermediate JqValue tree construction when possible.
     *
     * <p>Generated and reflection-based mappings write field values directly
     * to the StringBuilder; only mappings that cannot (identity, any-getter,
     * polymorphic shapes) build a JqValue tree.</p>
     *
     * @param value the object to serialize (may be null)
     * @param sb    the target StringBuilder
     */
    @SuppressWarnings("unchecked")
    public void appendJson(Object value, StringBuilder sb) {
        CycleStack tracked = pushSerializationCycle(value);
        try {
            IdentityScope scope = IdentityScope.enterOwned();
            if (scope == null) {
                appendJsonInner(value, sb);
                return;
            }
            try {
                appendJsonInner(value, sb);
            } finally {
                scope.close();
            }
        } finally {
            popSerializationCycle(value, tracked);
        }
    }

    @SuppressWarnings("unchecked")
    private void appendJsonInner(Object value, StringBuilder sb) {
        if (value == null) { sb.append("null"); return; }
        Class<?> cls = value.getClass();
        // Arrays, scalars, enums and collections have no mappable structure:
        // stream collections/maps directly when unoverridden; render others via tree.
        if (cls.isArray() || !TypeConverter.routesThroughMapping(cls)) {
            if (value instanceof java.util.Collection<?> c && !hasTypeOverrideFor(cls)) {
                appendJsonArrayInner(c, sb);
                return;
            }
            if (value instanceof java.util.Map<?, ?> m && !hasTypeOverrideFor(cls)) {
                appendJsonMapInner(m, sb);
                return;
            }
            TypeConverter.toJqValue(value, this).appendTo(sb);
            return;
        }
        Mapping<Object> mapping = (Mapping<Object>) getMapping(cls);
        mapping.appendJson(value, sb, this);
    }

    /**
     * Append the JSON serialization of a Java object directly to a byte buffer,
     * bypassing intermediate JqValue tree construction when possible.
     *
     * <p>Generated mappings write field values directly as UTF-8 bytes.
     * Reflection-based mappings fall back to building a JqValue tree and calling
     * {@code appendToBytes}.</p>
     *
     * @param value the object to serialize (may be null)
     * @param out   the target byte buffer
     */
    @SuppressWarnings("unchecked")
    public void appendJsonBytes(Object value, ByteOutput out) {
        CycleStack tracked = pushSerializationCycle(value);
        try {
            IdentityScope scope = IdentityScope.enterOwned();
            if (scope == null) {
                appendJsonBytesInner(value, out);
                return;
            }
            try {
                appendJsonBytesInner(value, out);
            } finally {
                scope.close();
            }
        } finally {
            popSerializationCycle(value, tracked);
        }
    }

    @SuppressWarnings("unchecked")
    private void appendJsonBytesInner(Object value, ByteOutput out) {
        if (value == null) { out.writeNull(); return; }
        Class<?> cls = value.getClass();
        // Arrays, scalars, enums and collections have no mappable structure:
        // stream collections/maps directly when unoverridden; render others via tree.
        if (cls.isArray() || !TypeConverter.routesThroughMapping(cls)) {
            if (value instanceof java.util.Collection<?> c && !hasTypeOverrideFor(cls)) {
                appendJsonArrayBytesInner(c, out);
                return;
            }
            if (value instanceof java.util.Map<?, ?> m && !hasTypeOverrideFor(cls)) {
                appendJsonMapBytesInner(m, out);
                return;
            }
            if (value instanceof java.math.BigDecimal bd && (scalarOverrideMask & BIT_BIG_DECIMAL) == 0) {
                if (preserveFloatingDecimal) out.writeJavaBigDecimal(bd);
                else out.writeBigDecimal(bd);
                return;
            }
            if (value instanceof java.math.BigInteger bi && (scalarOverrideMask & BIT_BIG_INTEGER) == 0) {
                out.writeBigInteger(bi);
                return;
            }
            if (value instanceof java.util.UUID u && (scalarOverrideMask & BIT_UUID) == 0) {
                out.writeUuid(u);
                return;
            }
            if (value instanceof java.time.Duration dur && (scalarOverrideMask & BIT_DURATION) == 0) {
                out.writeDuration(dur);
                return;
            }
            if (value instanceof byte[] bytes && (scalarOverrideMask & BIT_BYTE_ARRAY) == 0) {
                out.writeBase64(bytes);
                return;
            }
            if (value instanceof java.nio.ByteBuffer bb && (scalarOverrideMask & BIT_BYTE_BUFFER) == 0) {
                out.writeBase64(bb);
                return;
            }
            if (!writeDatesAsTimestamps) {
                if (value instanceof java.time.Instant inst && (scalarOverrideMask & BIT_INSTANT) == 0) {
                    out.writeInstant(inst);
                    return;
                }
                if (value instanceof java.time.LocalDate ld && (scalarOverrideMask & BIT_LOCAL_DATE) == 0) {
                    out.writeLocalDate(ld);
                    return;
                }
                if (value instanceof java.time.LocalTime lt && (scalarOverrideMask & BIT_LOCAL_TIME) == 0) {
                    out.writeLocalTime(lt);
                    return;
                }
                if (value instanceof java.time.LocalDateTime ldt && (scalarOverrideMask & BIT_LOCAL_DATE_TIME) == 0) {
                    out.writeLocalDateTime(ldt);
                    return;
                }
                if (value instanceof java.time.OffsetDateTime odt && (scalarOverrideMask & BIT_OFFSET_DATE_TIME) == 0) {
                    out.writeOffsetDateTime(odt);
                    return;
                }
                if (value instanceof java.time.ZonedDateTime zdt && (scalarOverrideMask & BIT_ZONED_DATE_TIME) == 0) {
                    out.writeZonedDateTime(zdt);
                    return;
                }
            }
            TypeConverter.toJqValue(value, this).appendToBytes(out);
            return;
        }
        Mapping<Object> mapping = (Mapping<Object>) getMapping(cls);
        mapping.appendJsonBytes(value, out, this);
    }

    @SuppressWarnings("unchecked")
    <T> Mapping<T> getMapping(Class<T> type) {
        LastHit hit = lastHitA;
        if (hit != null && hit.type() == type) return (Mapping<T>) hit.mapping();
        hit = lastHitB;
        if (hit != null && hit.type() == type) return (Mapping<T>) hit.mapping();
        LastHit resolved = cache.get(type);
        if (resolved == null) {
            resolved = cache.computeIfAbsent(type, t -> new LastHit(t, createMapping(t)));
        }
        // Always publish: adaptivity (phase changes re-cache in one miss) beats
        // the alternative — fill-once sticks with setup order and can miss
        // forever (measured: worse than baseline). Strict alternation pays one
        // volatile write per op; every repeating shape wins.
        lastHitB = lastHitA;
        lastHitA = resolved;
        return (Mapping<T>) resolved.mapping();
    }

    /**
     * Whether a pre-registered family mapping exists for the type: a peek,
     * never a creation. Nested positions (collection elements, fields)
     * consult this first so native images dispatch through baked tables
     * instead of sealed permits reflection, which they do not retain.
     *
     * @param type the base class to inspect
     * @return true when a registered {@code PolyMapping}/{@code KeyPolyMapping} is cached
     */
    boolean hasFamilyMapping(Class<?> type) {
        LastHit hit = lastHitA;
        if (hit != null && hit.type() == type) {
            return hit.mapping() instanceof PolyMapping || hit.mapping() instanceof KeyPolyMapping;
        }
        hit = lastHitB;
        if (hit != null && hit.type() == type) {
            return hit.mapping() instanceof PolyMapping || hit.mapping() instanceof KeyPolyMapping;
        }
        LastHit resolved = cache.get(type);
        return resolved != null
                && (resolved.mapping() instanceof PolyMapping || resolved.mapping() instanceof KeyPolyMapping);
    }

    private <T> Mapping<T> createMapping(Class<T> type) {
        // Arrays have no no-arg constructor: neither reflection field mapping
        // nor generated mappings apply (privateLookupIn rejects array classes).
        if (type.isArray()) return new ArrayMapping<>(type);
        // Mapper-registered converters (issue #288) take priority over every
        // structural strategy — polymorphic, generated, or reflective — for
        // types the application registered explicitly. Field-level and
        // collection-element conversions consult the registry inside
        // TypeConverter; this branch covers the whole-type entry points
        // (fromJson/fromJqValue/toJqValue/appendJson dispatch through
        // getMapping, so they all resolve here once, cached in the mapping
        // cache like any other mapping).
        ValueConverter<?> registered = registeredConverters.get(type);
        if (registered != null) {
            return new ConverterMapping<>(type, registered);
        }
        // Bridge-declared whole-type adapter (e.g. class/package-level JSON-B
        // @JsonbTypeAdapter): explicit mapper registrations win above.
        ValueConverter<?> bridgedType = bridgeTypeConverterFor(type);
        if (bridgedType != null) {
            if (bridgedType.supportsSerialization() && bridgedType.supportsDeserialization()) {
                return new ConverterMapping<>(type, bridgedType);
            }
            return new ConverterMapping<>(type, bridgedType, true);
        }
        return createStructuralMapping(type);
    }

    @SuppressWarnings("unchecked")
    private <T> Mapping<T> createStructuralMapping(Class<T> type) {
        Class<?> mixin = mixInFor(type);
        // Polymorphic families dispatch before anything else: a @JqType (or
        // bridge-declared) base and a @JqKeys base never bind directly.
        // Both annotations on one type fail fast (resolved inside).
        KeyPolyConfig keys = KeyPolyMapping.resolveKeyConfig(type);
        if (keys != null) return new KeyPolyMapping<>(type, keys);
        PolyConfig poly = PolyMapping.resolvePolyConfig(type, bridges);
        if (poly == null && mixin != null) {
            // Mix-in-declared family (issue #288): bridge annotations on the
            // mix-in (@JsonTypeInfo/@JsonSubTypes with concrete subtype
            // rows) configure the target family. Native @JqType/@JqKeys
            // families read the real type's sealed permits — they cannot
            // ride a mix-in (registerPoly covers programmatic families and
            // full subtype-serialization membership).
            poly = PolyMapping.resolveBridgePolyConfig(mixin, bridges);
        }
        if (poly != null) return new PolyMapping<>(type, poly);
        if (type.isInterface() || java.lang.reflect.Modifier.isAbstract(type.getModifiers())) {
            Class<?> impl = null;
            for (AnnotationBridge bridge : bridges) {
                impl = bridge.resolveDeserializeAs(type);
                if (impl == null && mixin != null) impl = bridge.resolveDeserializeAs(mixin);
                if (impl != null && impl != type && type.isAssignableFrom(impl)) break;
                impl = null;
            }
            if (impl != null) {
                final Class<?> targetImpl = impl;
                ValueConverter<T> asConv = new ValueConverter<>() {
                    @Override
                    public T fromJqValue(JqValue value) {
                        throw new UnsupportedOperationException("requires mapper");
                    }

                    @Override
                    public T fromJqValue(JqValue value, JqMapper mapper) {
                        return (T) mapper.fromJqValue(value, targetImpl);
                    }

                    @Override
                    public JqValue toJqValue(T value) {
                        throw new UnsupportedOperationException("requires mapper");
                    }

                    @Override
                    public JqValue toJqValue(T value, JqMapper mapper) {
                        return TypeConverter.toJqValue(value, mapper);
                    }
                };
                return new ConverterMapping<>(type, asConv);
            }
        }
        PolySerInfo serInfo = PolyMapping.resolvePolyMember(type, bridges);
        IdInfo idInfo = IdInfo.resolve(type, bridges);
        if (idInfo != null && (type.isInterface()
                || java.lang.reflect.Modifier.isAbstract(type.getModifiers()))) {
            // Identity needs instances: interfaces and abstract types can
            // never bind, with or without an id property.
            throw new JqMapperException("@JqId on " + type.getName()
                    + " needs a concrete type — identity binds instances, not interfaces");
        }
        // Try generated mapping first (from jjq-mapper-processor)
        // Identity POJOs skip codegen: true deserialization cycles need
        // mid-construction registration (before field binding), which only the
        // reflection path does — the wrapper registers after the delegate
        // returns, so generated POJOs support DAGs only. Records are immutable
        // (no true cycles possible), so they keep the generated fast path.
        // Mix-ins take priority over by-declaration generated mappings
        // (issue #288 review): a mapping discovered by naming convention
        // has no knowledge of the mix-in and would silently diverge from
        // the registered intent. Explicit Builder.register entries keep
        // their priority — deliberate registrations win over mix-ins.
        GeneratedMapping<T> generated = (activeView != null && idInfo != null
                || idInfo != null && !type.isRecord()
                || mixin != null || !generatedMappingsAllowed())
                ? null : loadGenerated(type);
        if (generated != null && activeView != null && !generated.supportsViews()) {
            generated = null;
        }
        // A role filter is a per-request projection: older generated classes
        // cannot express it and must fall back to reflective ClassMapping.
        if (generated != null && secureFieldFilter != null && !generated.supportsSecureFields()) {
            generated = null;
        }
        if (generated != null) {
            Mapping<T> mapping = serInfo == null ? generated
                    : new PolyGeneratedWrapper<>(generated, serInfo);
            if (idInfo != null && mapping instanceof GeneratedMapping<T> gen) {
                return new IdGeneratedWrapper<>(gen, idInfo);
            }
            return mapping;
        }
        // Fall back to reflection-based mapping
        if (type.isRecord()) {
            return ClassMapping.forRecord(type, mixin, bridges, serInfo, mappingDefaults);
        }
        return ClassMapping.forClass(type, mixin, bridges, serInfo, mappingDefaults);
    }

    /** Binding/serialization flags that generated mappings cannot express (#294). */
    private boolean generatedMappingsAllowed() {
        return generatedMappingsEnabled
                && !acceptCaseInsensitiveProperties && !failOnNullForPrimitives
                && !orderMapEntriesByKeys && !writeDatesAsTimestamps
                && !failOnEmptyBeans && !mappingDefaults.hasOverrides();
    }

    /**
     * Try to load a compile-time generated mapping class via naming convention.
     * Returns null if no generated class exists (processor not used or not on classpath).
     */
    @SuppressWarnings("unchecked")
    private <T> GeneratedMapping<T> loadGenerated(Class<T> type) {
        // For nested classes, Class.getName() uses '$' (e.g., "pkg.Outer$Inner")
        // but the generated class uses '_' (e.g., "pkg.Outer_Inner_JqMapping")
        String baseName = type.getName().replace('$', '_');
        String generatedName = baseName + "_JqMapping";
        try {
            Class<?> cls = Class.forName(generatedName, true, type.getClassLoader());
            return (GeneratedMapping<T>) cls.getDeclaredConstructor().newInstance();
        } catch (ClassNotFoundException e) {
            return null; // no generated mapping — use reflection
        } catch (ReflectiveOperationException e) {
            throw new JqMapperException("Failed to instantiate generated mapping for " + type.getName(), e);
        }
    }
}
