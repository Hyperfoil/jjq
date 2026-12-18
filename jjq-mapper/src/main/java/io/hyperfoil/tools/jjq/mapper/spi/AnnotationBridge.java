package io.hyperfoil.tools.jjq.mapper.spi;

import io.hyperfoil.tools.jjq.mapper.JqInclude;
import io.hyperfoil.tools.jjq.mapper.JqNaming;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;

/**
 * Service provider interface for bridging external annotation frameworks
 * (Jackson, JSON-B, etc.) into jjq-mapper's annotation system.
 *
 * <p>Implementations read framework-specific annotations from fields and classes,
 * translating them into jjq-mapper concepts. Multiple bridges can be registered;
 * they are consulted in registration order after jjq-native annotations.</p>
 *
 * <h2>Priority order</h2>
 * <ol>
 *   <li>jjq-native annotations ({@code @JqField}, {@code @JqIgnore}, etc.) — always win</li>
 *   <li>Bridge annotations — consulted in registration order</li>
 *   <li>Defaults — Java field name, no ignoring, ALWAYS inclusion</li>
 * </ol>
 *
 * <h2>Registration</h2>
 * <p>Bridges can be registered explicitly via the builder:</p>
 * <pre>{@code
 * JqMapper mapper = JqMapper.builder()
 *     .bridge(new JacksonAnnotationBridge())
 *     .build();
 * }</pre>
 *
 * <p>Or discovered automatically via {@link java.util.ServiceLoader} when using
 * {@link io.hyperfoil.tools.jjq.mapper.JqMapper#create()}.</p>
 *
 * <h2>Implementation requirements</h2>
 * <ul>
 *   <li>Must have a public no-arg constructor (for ServiceLoader discovery)</li>
 *   <li>Must be thread-safe (called during class introspection, which is cached)</li>
 *   <li>Should return {@code null} from resolution methods when the bridge's
 *       annotations are not present — this allows the next bridge or default to take over</li>
 * </ul>
 *
 * @see io.hyperfoil.tools.jjq.mapper.JqMapper.Builder#bridge(AnnotationBridge)
 */
public interface AnnotationBridge {

    /**
     * Annotation types (dotted binary names) this bridge reads anywhere —
     * class, method, field, parameter, or record-component targets. Used
     * by build-time pre-filtering to skip classes that cannot carry bridge
     * metadata without classloading them (issue #279).
     *
     * <p>The default implementation returns an empty set: an unknown
     * annotation set disables pre-filtering while this bridge is active
     * (every candidate is inspected reflectively, exactly as before).
     * Bridges with a static annotation surface override this with their
     * <b>full</b> set — a superset is safe (it only widens the filter);
     * a missing name is not (it could skip a bindable class).</p>
     *
     * @return the dotted annotation names this bridge can read, or empty
     *         when the set is unknown
     */
    default java.util.Set<String> annotationNames() {
        return java.util.Set.of();
    }

    /**
     * Serialization-direction counterpart of
     * {@link #resolveIgnoredProperties(Class)} (issue #285 review): the
     * class-level names ignored on serialization. Resolved on the MAPPED
     * type (the subclass), never on the field's declaring class, so
     * subclass annotations cover inherited fields.
     *
     * <p>The default returns the deser set — bridges without directional
     * class-level annotations ignore symmetrically.</p>
     *
     * @param type the class being mapped
     * @return the serialization-ignored property names
     */
    default java.util.Set<String> resolveIgnoredOnSerialize(Class<?> type) {
        return resolveIgnoredProperties(type);
    }

    /**
     * Whether the type opts out of strict unknown-key rejection (issue
     * #285 — Jackson {@code @JsonIgnoreProperties(ignoreUnknown = true)}):
     * unknown input keys are skipped for this type even when the mapper
     * runs with {@code failOnUnknownProperties(true)}.
     *
     * <p>The default implementation returns {@code false} (strict applies).</p>
     *
     * @param type the class to inspect
     * @return true when unknown keys must never fail binding for this type
     */
    default boolean ignoresUnknownProperties(Class<?> type) {
        return false;
    }

    /**
     * Explicit delegating-vs-properties intent for a bridge-resolved
     * creator (issue #285 — Jackson {@code @JsonCreator(mode = ...)}):
     * the mapper still infers the default (single unnamed parameter
     * delegates) when the bridge has no explicit mode.
     *
     * <p>The default implementation returns empty (infer).</p>
     *
     * @param creator the executable {@link #resolveJsonCreator} returned
     * @return {@link java.util.Optional#empty() Optional.empty()} when the
     *         mode is unspecified; {@code Optional.of(true)} for explicit
     *         delegating; {@code Optional.of(false)} for explicit properties
     */
    default java.util.Optional<Boolean> explicitCreatorDelegation(
            java.lang.reflect.Executable creator) {
        return java.util.Optional.empty();
    }

    /**
     * Resolve the view classes declared on a property (Jackson
     * {@code @JsonView} equivalent, issue #297).
     *
     * <p>The default implementation returns {@code null} (no view
     * metadata). Bridges return an empty array only when the annotation is
     * present but declares no views (rare), which still counts as an
     * explicit declaration for the default-view-inclusion policy.</p>
     *
     * @param element the field, record component, accessor or parameter
     * @return the declared view classes, or {@code null} when absent
     */
    default Class<?>[] resolveViews(AnnotatedElement element) {
        return null;
    }

    /**
     * Resolve the view classes carried by a single annotation instance
     * (issue #297): lets REST providers extract a framework annotation
     * without reflecting on its {@code value()} method.
     *
     * <p>The default implementation returns {@code null} (not this
     * bridge's annotation).</p>
     *
     * @param annotation the annotation instance to inspect
     * @return the declared view classes, or {@code null} when unrelated
     */
    default Class<?>[] resolveView(Annotation annotation) {
        return null;
    }

    /**
     * Resolve the roles guarding a property (issue #296): a REST integration
     * reads its {@code @SecureField} equivalent through this hook, and the
     * mapper hides the property when the caller has none of the roles.
     *
     * <p>The default implementation returns {@code null} (no role
     * metadata).</p>
     *
     * @param element the field, record component, accessor or parameter
     * @return the allowed roles, or {@code null} when absent
     */
    default String[] resolveSecureRoles(AnnotatedElement element) {
        return null;
    }

    /**
     * Resolve a field name override from this bridge's annotations.
     *
     * @param element the field or record component to inspect
     * @return the overridden JSON field name, or {@code null} if no annotation is present
     */
    String resolveFieldName(AnnotatedElement element);

    /**
     * Check whether this element should be ignored (excluded from mapping).
     *
     * @param element the field or record component to inspect
     * @return {@code true} if the element should be ignored, {@code false} if not,
     *         or the bridge's annotation is not present
     */
    boolean isIgnored(AnnotatedElement element);

    /**
     * Class-level ignored property names (e.g. Jackson
     * {@code @JsonIgnoreProperties({"a", "b"})}), including names that do
     * not correspond to any declared Java field on the type.
     *
     * <p>Listed names are suppressed from any-setter forwarding and strict
     * unknown-property rejection (Jackson parity). The default
     * implementation returns an empty set.</p>
     *
     * @param type the class to inspect
     * @return the ignored property names for deserialization, or empty when none
     */
    default java.util.Set<String> resolveIgnoredProperties(Class<?> type) {
        return java.util.Set.of();
    }

    /**
     * Resolve an inclusion strategy override from this bridge's annotations.
     *
     * @param element the field, record component, or class to inspect
     * @return the inclusion strategy, or {@code null} if no annotation is present
     */
    JqInclude.Include resolveInclusion(AnnotatedElement element);

    /**
     * Resolve a naming strategy override from this bridge's annotations.
     *
     * @param type the class to inspect
     * @return the naming strategy, or {@code null} if no annotation is present
     */
    JqNaming.Strategy resolveNaming(Class<?> type);

    /**
     * Resolve an any-setter method (unknown-key capture, Jackson's
     * {@code @JsonAnySetter} equivalent) declared on the class.
     *
     * <p>The default implementation returns {@code null} (not supported);
     * bridges override it when their annotations are present. Native
     * {@link io.hyperfoil.tools.jjq.mapper.JqAnySetter} is always checked first.</p>
     *
     * @param type the class to inspect
     * @return the annotated method, or {@code null} if not present
     */
    default java.lang.reflect.Method resolveAnySetter(Class<?> type) {
        return null;
    }

    /**
     * Resolve an any-getter method (extra-field emission, Jackson's
     * {@code @JsonAnyGetter} equivalent) declared on the class.
     *
     * <p>The default implementation returns {@code null} (not supported);
     * bridges override it when their annotations are present. Native
     * {@link io.hyperfoil.tools.jjq.mapper.JqAnyGetter} is always checked first.</p>
     *
     * @param type the class to inspect
     * @return the annotated method, or {@code null} if not present
     */
    default java.lang.reflect.Method resolveAnyGetter(Class<?> type) {
        return null;
    }

    /**
     * Resolve a {@code @JsonValue}-equivalent zero-arg accessor used as the
     * serialized form of an enum (or other scalar type).
     *
     * <p>The default implementation returns {@code null} (not supported);
     * bridges override it when their annotations are present.</p>
     *
     * @param type the class to inspect
     * @return the annotated method, or {@code null} if not present
     */
    default java.lang.reflect.Method resolveJsonValueAccessor(Class<?> type) {
        return null;
    }

    /**
     * The enum constant marked as the fallback for unknown wire values
     * (issue #292): Jackson's {@code @JsonEnumDefaultValue}. Applied when a
     * string does not match any wire name, constant name, or lenient
     * normalization.
     *
     * <p>The default implementation returns {@code null} (no fallback —
     * unknown values fail).</p>
     *
     * @param enumType the enum class
     * @return the constant name, or null
     */
    default String resolveEnumDefaultConstant(Class<?> enumType) {
        return null;
    }

    /**
     * Whether this element is excluded from serialization
     * (Jackson's {@code @JsonProperty(access = WRITE_ONLY)} equivalent).
     *
     * <p>The default implementation returns {@code false} (no exclusion).</p>
     *
     * @param element the field or record component to inspect
     * @return {@code true} if the element must not be serialized
     */
    default boolean skipOnSerialize(AnnotatedElement element) {
        return false;
    }

    /**
     * Whether this element is excluded from deserialization
     * (Jackson's {@code @JsonProperty(access = READ_ONLY)} equivalent).
     *
     * <p>The default implementation returns {@code false} (no exclusion).</p>
     *
     * @param element the field or record component to inspect
     * @return {@code true} if the element must not be deserialized
     */
    default boolean skipOnDeserialize(AnnotatedElement element) {
        return false;
    }

    /**
     * Whether {@code getX()} getters are bound as property readers for the class
     * (Jackson's {@code @JsonAutoDetect(getterVisibility)} equivalent).
     * When false, field reads fall back to direct field access.
     *
     * <p>The default implementation returns {@code true} (bind getters).</p>
     *
     * @param type the class to inspect
     * @return {@code false} to suppress {@code getX()} binding
     */
    default boolean includeGetters(Class<?> type) {
        return true;
    }

    /**
     * Whether {@code isX()} getters are bound as property readers for the class
     * (Jackson's {@code @JsonAutoDetect(isGetterVisibility)} equivalent).
     * When false, field reads fall back to direct field access.
     *
     * <p>The default implementation returns {@code true} (bind getters).</p>
     *
     * @param type the class to inspect
     * @return {@code false} to suppress {@code isX()} binding
     */
    default boolean includeIsGetters(Class<?> type) {
        return true;
    }


    /**
     * Whether a NON-PUBLIC field with the given modifiers is auto-detected
     * for the class, per-field (issue #290). {@code NON_PRIVATE} reads
     * package-private and protected but not private; {@code ANY} reads all.
     *
     * <p>The default implementation returns {@code false}.</p>
     *
     * @param type the class declaring the field visibility effective at
     * @param modifiers the field's {@link java.lang.reflect.Modifier} bits
     * @return {@code true} to detect the field
     */
    default boolean includeField(Class<?> type, int modifiers) {
        return false;
    }

    /**
     * Whether public fields are auto-detected for the class
     * (Jackson's {@code @JsonAutoDetect(fieldVisibility = Visibility.NONE)}
     * returns {@code false} so public fields are not auto-bound without
     * getters/setters or explicit annotations).
     *
     * <p>The default implementation returns {@code true}.</p>
     *
     * @param type the mapped class
     * @return {@code false} to suppress public-field auto-detection
     */
    default boolean includePublicFields(Class<?> type) {
        return true;
    }

    /**
     * An explicitly annotated getter or setter method (Jackson's
     * {@code @JsonGetter} / {@code @JsonSetter}).
     *
     * @param propertyName the wire/property name declared or derived from the method
     * @param explicitName whether an explicit non-empty wire name was declared
     * @param method       the annotated method
     * @param isGetter     true for a getter (0-arg), false for a setter (1-arg)
     */
    record CustomAccessor(String propertyName, boolean explicitName,
                          java.lang.reflect.Method method, boolean isGetter) {}

    /**
     * Resolve explicitly annotated getter/setter methods declared on {@code type}
     * (e.g. Jackson {@code @JsonGetter} and {@code @JsonSetter}).
     *
     * @param type the mapped class
     * @return custom accessors, or empty when none
     */
    default java.util.List<CustomAccessor> resolveCustomAccessors(Class<?> type) {
        return java.util.List.of();
    }

    /**
     * Resolve a {@code Map}-typed field annotated as an any-setter (Jackson
     * {@code @JsonAnySetter} on a field).
     *
     * @param type the class to inspect
     * @return the annotated field, or {@code null} if not present
     */
    default java.lang.reflect.Field resolveAnySetterField(Class<?> type) {
        return null;
    }

    /**
     * Resolve a {@code Map}-typed field annotated as an any-getter (Jackson
     * {@code @JsonAnyGetter} on a field).
     *
     * @param type the class to inspect
     * @return the annotated field, or {@code null} if not present
     */
    default java.lang.reflect.Field resolveAnyGetterField(Class<?> type) {
        return null;
    }

    /**
     * Resolve a concrete target type override for deserialization
     * (Jackson {@code @JsonDeserialize(as = ...)}). Applies to classes,
     * fields, record components, accessors, and creator parameters.
     *
     * @param element the class or property element to inspect
     * @return the concrete implementation class, or {@code null} when absent
     */
    default Class<?> resolveDeserializeAs(AnnotatedElement element) {
        return null;
    }

    /**
     * Resolve a concrete element/value type override for collection, map,
     * array, or optional deserialization (Jackson
     * {@code @JsonDeserialize(contentAs = ...)}).
     *
     * @param element the property element to inspect
     * @return the concrete content class, or {@code null} when absent
     */
    default Class<?> resolveDeserializeContentAs(AnnotatedElement element) {
        return null;
    }

    /**
     * Whether the element carries an explicit property annotation (bare
     * {@code @JsonProperty} without a name override, or equivalent).
     * Consulted at the #95.2 visibility gate for non-public accessorless
     * fields: an explicit annotation opts the field into detection without
     * changing its wire name.
     *
     * <p>The default implementation returns {@code false}.</p>
     *
     * @param element the annotated element (field or record component)
     * @return {@code true} when explicitly annotated as a property
     */
    default boolean isExplicitProperty(AnnotatedElement element) {
        return false;
    }

    /**
     * Whether the element is marked for raw-value serialization (issue
     * #291): a {@code String}/{@code CharSequence} property whose content
     * is already JSON and must be written verbatim, without quoting or
     * escaping. Serialization only — deserialization binds normally.
     *
     * <p>The default implementation returns {@code false}.</p>
     *
     * @param element the annotated element (field, accessor or component)
     * @return {@code true} to emit the string content as raw JSON
     */
    default boolean isRawValue(AnnotatedElement element) {
        return false;
    }

    /**
     * The reference-name for a {@code @JsonManagedReference}-annotated
     * element (issue #291): the forward direction of a bidirectional
     * parent-child graph. When present, an instance of the enclosing type
     * pushes itself onto the back-reference context while its properties
     * are bound, so nested children can auto-link. Name-based per-field
     * matching is not applied yet — the lookup is by compatible type.
     *
     * <p>The default implementation returns {@code null} (not a managed
     * reference).</p>
     *
     * @param element the field or accessor carrying the annotation
     * @return the reference name (default "defaultReference"), or null
     */
    default String resolveManagedReferenceName(AnnotatedElement element) {
        return null;
    }

    /**
     * The envelope name for root wrapping/unwrapping on this class (issue
     * #291): Jackson's {@code @JsonRootName}. Consulted only when the
     * mapper is configured with {@code wrapRootValue}/{@code
     * unwrapRootValue}; the simple class name is the fallback.
     *
     * <p>The default implementation returns {@code null} (no declared
     * root name).</p>
     *
     * @param type the class to inspect
     * @return the root name, or null
     */
    default String resolveRootName(Class<?> type) {
        return null;
    }

    /**
     * The flattening configuration for a {@code @JsonUnwrapped}-annotated
     * element (issue #291): the property's JSON object members are written
     * into the enclosing object with the affixes applied, and gathered back
     * on deserialization.
     *
     * <p>The default implementation returns {@code null} (not unwrapped).</p>
     *
     * @param element the field, record component, accessor or parameter
     * @return the prefix/suffix configuration, or null
     */
    default io.hyperfoil.tools.jjq.mapper.spi.UnwrappedSpec resolveUnwrapped(
            AnnotatedElement element) {
        return null;
    }

    /**
     * The reference-name for a {@code @JsonBackReference}-annotated
     * element (issue #291): the back direction of a bidirectional
     * parent-child graph. When present during deserialization, the field
     * receives the nearest enclosing parent of a compatible type — never
     * a value from JSON (the wire skips it). The reference name is
     * advisory until name-based matching lands.
     *
     * <p>The default implementation returns {@code null} (not a back
     * reference).</p>
     *
     * @param element the field or accessor carrying the annotation
     * @return the reference name (default "defaultReference"), or null
     */
    default String resolveBackReferenceName(AnnotatedElement element) {
        return null;
    }

    /**
     * Resolve a {@code @JsonCreator}-equivalent factory (static method or
     * constructor) for the type. Single-argument executables delegate
     * scalars; multi-argument executables bind properties by parameter
     * name (see {@code CreatorSpec}). Enum consumers accept single-arg
     * executables only.
     *
     * <p>The default implementation returns {@code null} (not supported);
     * bridges override it when their annotations are present.</p>
     *
     * @param type the class to inspect
     * @return the annotated factory, or {@code null} if not present
     */
    default java.lang.reflect.Executable resolveJsonCreator(Class<?> type) {
        return null;
    }

    /**
     * Resolve framework-declared polymorphism for a base type (e.g. Jackson
     * {@code @JsonTypeInfo}). Only called when no native {@link io.hyperfoil.tools.jjq.mapper.JqType} is
     * present — native wins.
     *
     * <p>The default implementation returns {@code null} (not supported);
     * bridges override it when their annotations are present. Returning
     * {@code null} for incomplete or unsupported combinations (missing
     * subtypes, non-property inclusion) leaves today's behavior unchanged.</p>
     *
     * @param type the base class to inspect
     * @return the polymorphism configuration, or {@code null} if not present
     */
    default io.hyperfoil.tools.jjq.mapper.PolyConfig resolvePolymorphism(Class<?> type) {
        return null;
    }

    /**
     * Identity property for a concrete type (e.g. Jackson
     * {@code @JsonIdentityInfo} with a property generator): the JSON
     * property keying instances, or null when unconfigured. Only called
     * for types without a native {@link io.hyperfoil.tools.jjq.mapper.JqId} — native wins.
     *
     * <p>The default implementation returns {@code null} (standalone
     * binding); bridges override it when their annotations are present.
     * Non-property identity schemes should also return {@code null}
     * (out of scope, keeps today's behavior).</p>
     *
     * @param type the class to inspect
     * @return the id property name, or {@code null} if not present
     */
    default String resolveIdentity(Class<?> type) {
        return null;
    }

    /**
     * Wire shape for a field (e.g. Jackson {@code @JsonFormat(shape)}):
     * {@code STRING} quotes numbers and booleans on serialization,
     * {@code NUMBER} is the default form. Only called when no native
     * {@link io.hyperfoil.tools.jjq.mapper.JqFormat} shape is present — native wins.
     *
     * <p>The default implementation returns {@code null} (no opinion —
     * the default wire form); bridges override it when their annotations
     * are present. Shapes with no wire effect map to
     * {@link io.hyperfoil.tools.jjq.mapper.JqFormat.Shape#ANY}.</p>
     *
     * @param element the field or record component to inspect
     * @return the wire shape, or {@code null} if not present
     */
    default io.hyperfoil.tools.jjq.mapper.JqFormat.Shape resolveShape(AnnotatedElement element) {
        return null;
    }

    /**
     * Alternative accepted JSON keys for a property ({@code @JsonAlias}
     * equivalent). Empty when none are declared — bridges override it when
     * their annotations are present.
     *
     * <p>The default implementation returns an empty list (no aliases);
     * bridges override it when their annotations are present.</p>
     *
     * @param element the field or component to inspect
     * @return the alias wire names, or empty when none
     */
    default java.util.List<String> resolveAliases(AnnotatedElement element) {
        return java.util.List.of();
    }

    /**
     * Explicit serialization order for a type ({@code @JsonPropertyOrder}
     * equivalent): listed wire names first, then the remainder.
     *
     * <p>The default implementation returns {@code null} (declaration
     * order); bridges override it when their annotations are present.</p>
     *
     * @param type the class to inspect
     * @return the order spec, or {@code null} for declaration order
     */
    default io.hyperfoil.tools.jjq.mapper.JqOrder.Spec resolveOrder(Class<?> type) {
        return null;
    }

    /**
     * Custom string format for a date/time property
     * ({@code @JsonFormat} equivalent): pattern plus locale and zone.
     * Only called for date/time target types; anything else keeps default
     * handling regardless of what this returns.
     *
     * <p>The default implementation returns {@code null} (ISO default);
     * bridges override it when their annotations are present.</p>
     *
     * @param element the field or component to inspect
     * @return the format spec, or {@code null} for the default form
     */
    default io.hyperfoil.tools.jjq.mapper.JqFormat.Spec resolveFormat(AnnotatedElement element) {
        return null;
    }

    /**
     * Property-level custom converter declared by this bridge (e.g. JSON-B
     * {@code @JsonbTypeAdapter} on a field/accessor). Consulted only when no
     * native {@code @JqAdapter}/{@code @JqConverter} is present.
     *
     * @param element the field, record component, accessor or creator parameter
     * @return the converter, or null when absent
     */
    default io.hyperfoil.tools.jjq.mapper.ValueConverter<?> resolveConverter(
            AnnotatedElement element) {
        return null;
    }

    /**
     * Whole-type custom converter declared by this bridge (e.g. class- or
     * package-level JSON-B {@code @JsonbTypeAdapter}). Consulted when no
     * explicit mapper-registered converter exists for the type.
     *
     * @param type the target type
     * @return the converter, or null when absent
     */
    default io.hyperfoil.tools.jjq.mapper.ValueConverter<?> resolveTypeConverter(Class<?> type) {
        return null;
    }

    /**
     * Type-argument-aware whole-type converter lookup. Defaults to the raw
     * class lookup so existing bridges keep their behavior; bridges that
     * match parameterized originals (e.g. JSON-B {@code JsonbAdapter<List<String>, ?>})
     * override this to reject incompatible type arguments.
     *
     * @param type the declared generic type
     * @return the converter, or null when absent
     */
    default io.hyperfoil.tools.jjq.mapper.ValueConverter<?> resolveTypeConverter(
            java.lang.reflect.Type type) {
        if (type == null) return null;
        if (type instanceof Class<?> cls) return resolveTypeConverter(cls);
        if (type instanceof java.lang.reflect.ParameterizedType pt
                && pt.getRawType() instanceof Class<?> raw) {
            return resolveTypeConverter(raw);
        }
        return null;
    }

    /**
     * Whether this bridge can provide whole-type converters through
     * {@link #resolveTypeConverter(Class)}. Mappers use this cheap flag to
     * skip per-value bridge converter lookups on hot conversion paths when
     * no such bridge is registered.
     *
     * @return true when {@code resolveTypeConverter} may return a converter
     */
    default boolean supportsTypeConverters() {
        return false;
    }

    /**
     * Whether this bridge supplies type converters for built-in scalar/JDK
     * kinds (date, calendar, timezone, byte[], numbers, JSON-P values, ...).
     * Bridges whose {@link #resolveTypeConverter(Class)} participates in
     * built-in conversion override this so mapper hot-path kind switches do
     * not skip them.
     *
     * @return true when bridge converters replace built-in scalar handling
     */
    default boolean convertsBuiltinTypes() {
        return false;
    }

    /**
     * Whether floating-point ({@code double}/{@code float}) serialization
     * should use Java's standard decimal spelling (preserving {@code .0} on
     * integral values such as {@code 3.0}, per JSON-B) instead of jq's
     * integer-folded spelling ({@code 3}).
     *
     * @return true to preserve {@code .0} on finite floats and doubles
     */
    default boolean preserveFloatingDecimal() {
        return false;
    }

    /**
     * Whether POJO deserialization should invoke setters in JSON document
     * key order rather than reflection field order (JSON-B spec ordering).
     *
     * @param type the mapped POJO type
     * @return true to bind present properties in document order
     */
    default boolean bindInDocumentOrder(Class<?> type) {
        return false;
    }

    /**
     * Whether constructing {@code type} must use a public no-arg constructor
     * (JSON-B default instantiation rules) and reject interfaces/abstract
     * types without a polymorphic mapping.
     *
     * @param type the target type
     * @return true to enforce public construction
     */
    default boolean requirePublicConstruction(Class<?> type) {
        return false;
    }

    /**
     * Whether all non-delegating creator parameters are implicitly required
     * (JSON-B {@code JsonbConfig.withCreatorParametersRequired(true)}).
     *
     * @return true to require every creator parameter
     */
    default boolean requireAllCreatorParameters() {
        return false;
    }

    /**
     * Whether duplicate wire property names must be rejected at mapping time
     * (JSON-B property uniqueness rule).
     *
     * @return true to reject duplicate serialized property names
     */
    default boolean rejectDuplicatePropertyNames() {
        return false;
    }

    /**
     * Whether to discover properties backed solely by public accessor methods
     * with no matching field (JSON-B accessor-only properties).
     *
     * @return true to synthesize accessor-only field mappings
     */
    default boolean discoverAccessorProperties() {
        return false;
    }

    /**
     * Whether JSON-B style chained polymorphic type-info annotations along a
     * single superclass/interface lineage are supported and unrelated
     * polymorphic ancestors are rejected.
     *
     * @return true to resolve full type-info chains
     */
    default boolean supportsTypeInfoChain() {
        return false;
    }

    /**
     * Whether this bridge requires circular-reference detection during
     * serialization (JSON-B spec: fail with a clear exception instead of
     * overflowing the stack on self-referential object graphs).
     *
     * @return true to detect serialization cycles
     */
    default boolean detectCircularReferences() {
        return false;
    }

    /**
     * Metadata passed to a bridge-supplied property comparator: the Java
     * property name, final wire name, and inheritance depth (0 = mapped
     * class, 1 = superclass, ...).
     */
    record PropertyOrderKey(String javaName, String jsonName, int declaringDepth) {}

    /**
     * Mapper-level serialization property ordering when the type has no
     * explicit native or bridge {@code @JqOrder}/{@code @JsonPropertyOrder}
     * annotation. Null keeps the mapper's existing declaration/alphabetical
     * ordering.
     *
     * @param type the mapped type
     * @return comparator over property keys, or null for no bridge ordering
     */
    default java.util.Comparator<PropertyOrderKey> propertyOrder(Class<?> type) {
        return null;
    }

    /**
     * Whether a bridge visibility strategy governs the mapped type. Used by
     * direct-reader eligibility to keep strategy-driven access on the
     * reflective path.
     *
     * @param type the mapped type
     * @return true when visibility is controlled by a bridge strategy
     */
    default boolean hasVisibilityStrategy(Class<?> type) {
        return false;
    }

    /**
     * Numeric format specification declared by this bridge (e.g. JSON-B
     * {@code @JsonbNumberFormat}). Only consulted for numeric properties.
     *
     * @param element the field, record component, accessor or parameter
     * @return the format spec, or null when absent
     */
    default NumberFormatSpec resolveNumberFormat(AnnotatedElement element) {
        return null;
    }

    /**
     * Per-field visibility override for a mapped type (e.g. JSON-B
     * {@code @JsonbVisibility} with a {@code PropertyVisibilityStrategy}).
     * Null means no opinion; true forces the field visible, false hides it.
     *
     * @param mappedType the class being mapped
     * @param field      the field, record component or mixed element
     * @return the visibility verdict, or null when unconfigured
     */
    default Boolean resolveFieldVisibility(Class<?> mappedType, AnnotatedElement field) {
        return null;
    }

    /**
     * Per-method visibility override for a mapped type (e.g. JSON-B
     * {@code @JsonbVisibility}). Null means no opinion.
     *
     * @param mappedType the class being mapped
     * @param method     the getter/setter method
     * @return the visibility verdict, or null when unconfigured
     */
    default Boolean resolveMethodVisibility(Class<?> mappedType, AnnotatedElement method) {
        return null;
    }

    /**
     * Whether the element marks a required property (fail on absence).
     * Only called for direct lookups; program lookups fail fast instead.
     *
     * <p>The default implementation returns {@code false} (not required);
     * bridges override it when their annotations are present (e.g. Jackson
     * {@code @JsonProperty(required = true)}).</p>
     *
     * @param element the field, component, or creator parameter to inspect
     * @return true when the property must be present
     */
    default boolean isRequired(AnnotatedElement element) {
        return false;
    }

    /**
     * Normalized builder declaration: which class builds, how to obtain it,
     * which method prefix binds properties, and which method terminates.
     *
     * @param builderClass the builder class
     * @param factory      static no-arg factory on the value type, or empty
     *                     for the builder no-arg constructor
     * @param prefix       builder method prefix ({@code "with"} matches
     *                     {@code withName(...)}; empty matches {@code name(...)})
     * @param build        terminal no-arg build method name
     */
    record BuilderDecl(Class<?> builderClass, String factory, String prefix, String build) {}

    /**
     * Resolve framework-declared builder binding for a value type (e.g.
     * Jackson {@code @JsonDeserialize(builder)} with {@code @JsonPOJOBuilder}).
     * Only called when no native {@link io.hyperfoil.tools.jjq.mapper.JqBuilder} is present — native wins.
     *
     * <p>The default implementation returns {@code null} (not supported);
     * bridges override it when their annotations are present. Returning
     * {@code null} for incomplete combinations keeps today's behavior.</p>
     *
     * @param type the value class to inspect
     * @return the builder declaration, or {@code null} if not present
     */
    default BuilderDecl resolveBuilder(Class<?> type) {
        return null;
    }
}
