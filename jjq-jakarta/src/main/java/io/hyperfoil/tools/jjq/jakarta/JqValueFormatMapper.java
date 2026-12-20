package io.hyperfoil.tools.jjq.jakarta;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.TypeConverter;
import io.hyperfoil.tools.jjq.value.CharOutput;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.hibernate.type.descriptor.WrapperOptions;
import org.hibernate.type.descriptor.java.JavaType;
import org.hibernate.type.format.FormatMapper;

/**
 * Hibernate {@link FormatMapper} that uses jjq's built-in parser and serializer
 * for JSON column serialization/deserialization.
 *
 * <p>Replaces Jackson-based FormatMappers, eliminating Jackson from the persistence
 * path. Uses {@link JqValues#parse(String)} for reading {@link JqValue} columns
 * and {@link JqValue#toJsonString()} for writing them. When constructed with a
 * {@link JqMapper}, also binds {@code @JqMapped} records/POJOs and homogeneous
 * collections, maps, and arrays of {@code @JqMapped} types directly. With
 * {@code restReplacement} enabled, the mapper's full REST dispatch is used
 * instead, so plain records/POJOs, scalar/nested collections, arbitrary maps,
 * generic wrappers, UUIDs, and temporal values all bind as JSON.</p>
 *
 * <p>Collection-binding verdicts are cached per {@link JavaType} descriptor
 * (issue #273): Hibernate passes the same descriptor instance on every column
 * access, so the steady-state check is an identity hit instead of a
 * {@code ParameterizedType} walk. Collection/map/array columns serialize
 * straight to chars ({@link CharOutput}) — no UTF-8 byte encode plus
 * {@code new String(...)} decode round trip.</p>
 *
 * <p>Hibernate 7/8's {@code supportsSourceType}/{@code supportsTargetType}/
 * {@code readFromSource}/{@code writeToTarget} streaming hooks are only used
 * by the Oracle OSON JDBC types with Jackson {@code JsonParser}/
 * {@code JsonGenerator} sources; jjq has no such parser/generator types, so
 * the defaults (no streaming source/target) are intentional and Hibernate
 * uses the standard {@link CharSequence} path, exactly like its JSON-B
 * format mapper.</p>
 *
 * <p>This class has no framework-specific annotations. Register it with your framework:</p>
 * <ul>
 *   <li><b>Quarkus:</b> Provided automatically by {@code jjq-quarkus} ({@code JjqFormatMapper})</li>
 *   <li><b>Spring:</b> Register as a {@code @Bean}</li>
 *   <li><b>Plain Hibernate:</b> Set via {@code hibernate.type.json_format_mapper} property</li>
 * </ul>
 */
public class JqValueFormatMapper implements FormatMapper {

    private final JqMapper mapper;
    private final boolean restReplacement;

    /**
     * Collection-binding verdicts keyed by {@link JavaType} identity (issue
     * #273). Instance-scoped like the #271 REST verdict caches on the
     * {@code @Singleton} providers: the table holds strong identity
     * references without eviction, so it must live and die with one mapper
     * lifecycle — a static cache would keep pinning descriptors of closed
     * factories and, once restarts (Quarkus dev-mode reloads, test suites,
     * multiple persistence units) had shown 64 distinct instances, would
     * sit permanently at its cap and silently disable caching for every
     * later factory.
     */
    private final JavaTypeVerdictCache bindsThroughMapper = new JavaTypeVerdictCache();

    /** Creates a new JqValueFormatMapper supporting {@link JqValue} and {@link String} columns. */
    public JqValueFormatMapper() {
        this(null, false);
    }

    /**
     * Creates a new JqValueFormatMapper that also binds {@code @JqMapped} types
     * (and homogeneous collections/maps/arrays of them) through the given mapper.
     *
     * @param mapper the {@link JqMapper} for {@code @JqMapped} JSON columns (may be null)
     */
    public JqValueFormatMapper(JqMapper mapper) {
        this(mapper, false);
    }

    /**
     * Creates a mapper that either keeps the strict {@code @JqMapped} scope
     * or uses the full REST replacement dispatch for arbitrary JSON shapes.
     *
     * @param mapper          the mapper for JSON columns (may be null)
     * @param restReplacement true to accept plain POJOs, scalar/nested
     *                        collections, arbitrary maps, generic wrappers,
     *                        UUIDs, and temporal values
     */
    public JqValueFormatMapper(JqMapper mapper, boolean restReplacement) {
        this.mapper = mapper;
        this.restReplacement = restReplacement;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T fromString(CharSequence charSequence, JavaType<T> javaType,
                             WrapperOptions wrapperOptions) {
        if (charSequence == null) {
            return null;
        }
        Class<T> target = javaType.getJavaTypeClass();
        // A JSON column read as String yields its raw JSON text (native
        // queries select jsonb aggregates as String and re-parse them).
        if (target == String.class) {
            return target.cast(charSequence.toString());
        }
        if (JqValue.class.isAssignableFrom(target)) {
            boolean lazy = (javaType instanceof JqValueJavaType jvt && jvt.resolveLazy(wrapperOptions))
                    || JqValueJavaType.isLazyEnabled(wrapperOptions);
            JqValue parsed = lazy
                    ? JqValues.parseDocument(charSequence.toString()).toLazyJqValue()
                    : JqValues.parse(charSequence.toString());
            if (target.isInstance(parsed)) {
                return target.cast(parsed);
            }
            throw new org.hibernate.HibernateException(
                    "JqValueFormatMapper cannot bind JSON to " + target.getName()
                            + ": parsed " + parsed.getClass().getSimpleName());
        }
        if (mapper != null && restReplacement) {
            return mapper.fromJson(charSequence.toString(), javaType.getJavaType());
        }
        if (mapper != null) {
            if (CollectionSupport.isDirectlyMappable(target)) {
                return mapper.fromJson(charSequence.toString(), target);
            }
            if (bindsThroughMapper.bindsThroughMapper(javaType)) {
                return (T) mapper.fromJson(charSequence.toString(), javaType.getJavaType());
            }
        }
        // Unmapped types fail fast instead of guessing a conversion.
        throw new org.hibernate.HibernateException(
                "JqValueFormatMapper cannot bind JSON to " + target.getName()
                        + ": map the column as JqValue, String, or a @JqMapped type"
                        + " (or enable rest-replacement for arbitrary JSON shapes)");
    }

    @Override
    public <T> String toString(T value, JavaType<T> javaType,
                                WrapperOptions wrapperOptions) {
        if (value == null) {
            return null;
        }
        // Mirror fromString: a String column carries raw JSON text, JqValue
        // serializes canonically, and @JqMapped types serialize through JqMapper.
        if (value instanceof String text) {
            return text;
        }
        if (value instanceof JqValue json) {
            return json.toJsonString();
        }
        if (mapper != null && restReplacement) {
            // Keep the #273 zero-tree char path for container columns;
            // scalar/POJO values still use the document serializer.
            if (value instanceof java.util.Collection<?>
                    || value instanceof java.util.Map<?, ?>
                    || value instanceof Object[]) {
                return serializeMapped(value);
            }
            return mapper.toJson(value);
        }
        if (mapper != null) {
            Class<?> runtimeType = value.getClass();
            if (CollectionSupport.isDirectlyMappable(runtimeType)) {
                return mapper.toJson(value);
            }
            if (javaType == null
                    ? CollectionSupport.bindsThroughMapper(runtimeType)
                    : bindsThroughMapper.bindsThroughMapper(javaType)) {
                return serializeMapped(value);
            }
        }
        throw new org.hibernate.HibernateException(
                "JqValueFormatMapper cannot write " + value.getClass().getName()
                        + " as JSON (or enable rest-replacement for arbitrary JSON shapes)");
    }

    /**
     * Serialize a collection/map/array column straight to chars (issue
     * #273): the byte path would serialize to UTF-8 and immediately decode
     * back with {@code new String(...)}, so the char twin of the REST
     * dispatch removes the whole round trip.
     */
    private String serializeMapped(Object value) {
        if (mapper.isWrapRootValue() || mapper.isPrettyPrint()) {
            // Root envelopes are document-level (review nit): collection and
            // map columns must match the directly-mappable path's toJson.
            return mapper.toJson(value);
        }
        try (CharOutput out = CharOutput.acquire()) {
            if (value instanceof java.util.Collection<?> collection) {
                mapper.appendJsonArray(collection, out);
            } else if (value instanceof java.util.Map<?, ?> map) {
                mapper.appendJsonMap(map, out);
            } else if (value instanceof Object[] array) {
                mapper.appendJsonArray(array, out);
            } else {
                // Defensive parity with the REST dispatch: anything else
                // serializes through the tree under one identity scope.
                mapper.runInIdentityScope(() ->
                        TypeConverter.toJqValue(value, mapper).appendTo(out));
            }
            return out.toString();
        }
    }
}
