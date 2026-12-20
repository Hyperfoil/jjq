package io.hyperfoil.tools.jjq.quarkus.runtime;

import static io.quarkus.runtime.annotations.ConfigPhase.BUILD_AND_RUN_TIME_FIXED;

import java.util.Optional;

import io.hyperfoil.tools.jjq.mapper.JqInclude;
import io.hyperfoil.tools.jjq.mapper.JqNaming;
import io.hyperfoil.tools.jjq.value.ParseOptions;
import io.quarkus.runtime.annotations.ConfigRoot;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;

/**
 * Build-time configuration for the {@code jjq-quarkus} extension.
 *
 * <p>Fixed at build time because the CDI mapper is constructed once during
 * static initialization; a runtime change could not take effect without a
 * rebuild (same constraint as {@code quarkus-jackson} mapper settings).</p>
 */
@ConfigRoot(phase = BUILD_AND_RUN_TIME_FIXED)
@ConfigMapping(prefix = "quarkus.jjq")
public interface JjqBuildTimeConfig {

    /**
     * Fail request binding on unrecognized JSON properties instead of
     * ignoring them (Jackson {@code FAIL_ON_UNKNOWN_PROPERTIES} parity).
     * Disabled by default: unknown keys are ignored for forward
     * compatibility. Applied once when the CDI mapper is created — zero
     * per-request cost.
     */
    @WithDefault("false")
    boolean failOnUnknownProperties();

    /**
     * Generate direct byte-to-record readers for eligible flat
     * {@code @JqMapped} request records (issue #170). Enabled by default:
     * readers decode canonical request bodies without a {@code JqValue}
     * tree (plus the #215 positional-dispatch hint and double/float
     * support), and inputs outside their canonical fast path fall back to
     * the strict parse-plus-map path, so enabling the flag never changes
     * accepted inputs or error behavior. Set {@code false} to generate no
     * reader classes at all and keep request handling exactly on the
     * strict parse-plus-map path.
     */
    @WithDefault("true")
    boolean directReaders();

    /**
     * Mapper-wide default serialization inclusion applied to properties
     * without an explicit {@code @JqInclude} / {@code @JsonInclude}
     * declaration (Jackson {@code setSerializationInclusion} parity,
     * issue #295).
     */
    @WithDefault("always")
    JqInclude.Include serializationInclusion();

    /**
     * Mapper-wide property naming strategy applied to types without an
     * explicit {@code @JqNaming} / {@code @JsonNaming} declaration
     * (Jackson {@code PropertyNamingStrategies} parity, issue #295).
     */
    @WithDefault("identity")
    JqNaming.Strategy propertyNamingStrategy();

    /**
     * Default timezone for temporal binding without an explicit
     * {@code @JqFormat} timezone, and for epoch-based
     * {@code OffsetDateTime}/{@code ZonedDateTime}/{@code Calendar}
     * values (Jackson {@code TimeZone} parity, issue #295). Unset means
     * UTC.
     */
    Optional<String> timezone();

    /**
     * Serialize temporal values as numeric timestamps / Jackson JSR-310
     * arrays instead of ISO-8601 strings (Jackson
     * {@code WRITE_DATES_AS_TIMESTAMPS} parity, issue #295). Explicit
     * {@code @JqFormat} patterns keep priority.
     */
    @WithDefault("false")
    boolean writeDatesAsTimestamps();

    /**
     * Pretty-print serialized JSON documents (Jackson
     * {@code SerializationFeature.INDENT_OUTPUT} parity, issue #295).
     * Indentation is fixed at two spaces; there is no configurable width.
     */
    @WithDefault("false")
    boolean prettyPrint();

    /**
     * Accept enum wire values and constant names in any case (Jackson
     * {@code ACCEPT_CASE_INSENSITIVE_ENUMS} parity, issue #295).
     */
    @WithDefault("false")
    boolean acceptCaseInsensitiveEnums();

    /**
     * Match JSON property names case-insensitively during deserialization
     * (Jackson {@code ACCEPT_CASE_INSENSITIVE_PROPERTIES} parity).
     */
    @WithDefault("false")
    boolean acceptCaseInsensitiveProperties();

    /**
     * Bind unrecognized enum values as {@code null} instead of failing
     * (Jackson {@code READ_UNKNOWN_ENUM_VALUES_AS_NULL} parity).
     */
    @WithDefault("false")
    boolean readUnknownEnumValuesAsNull();

    /**
     * Wrap a single JSON scalar or object in a 1-element list/set/array when
     * the target is a collection or array (Jackson
     * {@code ACCEPT_SINGLE_VALUE_AS_ARRAY} parity).
     */
    @WithDefault("false")
    boolean acceptSingleValueAsArray();

    /**
     * Sort map entries lexicographically by wire key on serialization
     * (Jackson {@code ORDER_MAP_ENTRIES_BY_KEYS} parity).
     */
    @WithDefault("false")
    boolean orderMapEntriesByKeys();

    /**
     * Sort bean and record properties alphabetically by wire name on
     * serialization unless an explicit order annotation is present (Jackson
     * {@code SORT_PROPERTIES_ALPHABETICALLY} parity).
     */
    @WithDefault("false")
    boolean sortPropertiesAlphabetically();

    /**
     * Wrap serialized root values in a single-entry object keyed by the type's
     * root name ({@code @JqRootName} / {@code @JsonRootName} or simple class
     * name; Jackson {@code WRAP_ROOT_VALUE} parity).
     */
    @WithDefault("false")
    boolean wrapRootValue();

    /**
     * Unwrap a single-entry root envelope on deserialization (Jackson
     * {@code UNWRAP_ROOT_VALUE} parity).
     */
    @WithDefault("false")
    boolean unwrapRootValue();

    /**
     * Fail binding when a JSON {@code null} targets a primitive property
     * (Jackson {@code FAIL_ON_NULL_FOR_PRIMITIVES} parity, issue #295).
     */
    @WithDefault("false")
    boolean failOnNullForPrimitives();

    /**
     * Fail serialization when a bean/record exposes no serializable
     * properties (Jackson {@code FAIL_ON_EMPTY_BEANS} parity, issue #295).
     */
    @WithDefault("false")
    boolean failOnEmptyBeans();

    /**
     * Whether properties without an explicit {@code @JqView}/{@code @JsonView}
     * participate when an endpoint activates a view (Jackson
     * {@code DEFAULT_VIEW_INCLUSION}, enabled by default; issue #297).
     */
    @WithDefault("true")
    boolean defaultViewInclusion();

    /**
     * What strict REST parsing does with duplicate object keys (Jackson's
     * default is last-wins). The default here stays {@code reject} to keep
     * the direct-reader fast paths enabled; {@code keep-last} matches
     * Jackson. Any non-default policy ({@code keep-last} or
     * {@code trust-unique}) disables those fast paths for correctness
     * (issue #295).
     */
    @WithDefault("reject")
    ParseOptions.DuplicatePolicy duplicateKeyPolicy();

    /**
     * Act as a drop-in JSON REST replacement (server and client) for plain,
     * Jackson-annotated, and JSON-B-annotated models without requiring
     * {@code @JqMapped} (issues #266, #282).
     *
     * <p>Enabled by default when jjq is the only JSON REST engine on the
     * classpath. When another JSON REST engine is present (in practice the
     * JSON-B variants; Jackson cannot coexist with this extension), the
     * default flips to {@code false} so that engine keeps serving its
     * models, and applications opt in explicitly. An explicit {@code true}
     * or {@code false} always wins.</p>
     *
     * <p>When enabled, REST readers and writers claim JSON model types
     * (excluding standard JAX-RS/JDK carriers, Vert.x JSON types, JSON-P
     * types, and {@code HttpProblem}), build-time discovery generates
     * direct readers for eligible server request and client response models
     * without {@code @JqMapped}, and discovered REST models are registered
     * for reflection.</p>
     */
    Optional<Boolean> restReplacement();

    /** Hibernate ORM persistence settings for {@code JqValue} columns. */
    HibernateConfig hibernate();

    /** Build-time Hibernate ORM integration settings. */
    interface HibernateConfig {

        /**
         * Parse loaded Hibernate {@code JqValue} columns lazily via
         * {@link io.hyperfoil.tools.jjq.value.JqValues#parseDocument(byte[])}
         * and {@link io.hyperfoil.tools.jjq.value.JqDocument#toLazyJqValue()}
         * instead of building an eager {@code JqValue} object graph up front
         * (issue #329).
         *
         * <p>Disabled by default. When enabled, applies to all
         * {@code @JqValueColumn}, {@code @JavaType(JqValueJavaType.class)}, and
         * JSON {@code JqValue} columns without needing per-column
         * {@code @JqValueColumn(lazy = true)}.</p>
         */
        @WithDefault("false")
        boolean lazyParse();
    }
}
