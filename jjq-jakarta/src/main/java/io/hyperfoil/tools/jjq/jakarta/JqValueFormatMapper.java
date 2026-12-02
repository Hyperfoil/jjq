package io.hyperfoil.tools.jjq.jakarta;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.BytOutput;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.hibernate.type.descriptor.WrapperOptions;
import org.hibernate.type.descriptor.java.JavaType;
import org.hibernate.type.format.FormatMapper;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;

/**
 * Hibernate {@link FormatMapper} that uses jjq's built-in parser and serializer
 * for JSON column serialization/deserialization.
 *
 * <p>Replaces Jackson-based FormatMappers, eliminating Jackson from the persistence
 * path. Uses {@link JqValues#parse(String)} for reading {@link JqValue} columns
 * and {@link JqValue#toJsonString()} for writing them. When constructed with a
 * {@link JqMapper}, also binds {@code @JqMapped} records/POJOs and homogeneous
 * collections, maps, and arrays of {@code @JqMapped} types directly.</p>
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

    /** Creates a new JqValueFormatMapper supporting {@link JqValue} and {@link String} columns. */
    public JqValueFormatMapper() {
        this(null);
    }

    /**
     * Creates a new JqValueFormatMapper that also binds {@code @JqMapped} types
     * (and homogeneous collections/maps/arrays of them) through the given mapper.
     *
     * @param mapper the {@link JqMapper} for {@code @JqMapped} JSON columns (may be null)
     */
    public JqValueFormatMapper(JqMapper mapper) {
        this.mapper = mapper;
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
            JqValue parsed = JqValues.parse(charSequence.toString());
            if (target.isInstance(parsed)) {
                return target.cast(parsed);
            }
            throw new org.hibernate.HibernateException(
                    "JqValueFormatMapper cannot bind JSON to " + target.getName()
                            + ": parsed " + parsed.getClass().getSimpleName());
        }
        if (mapper != null) {
            if (CollectionSupport.isDirectlyMappable(target)) {
                return mapper.fromJson(charSequence.toString(), target);
            }
            Type generic = javaType.getJavaType();
            if (CollectionSupport.bindsThroughMapper(generic)) {
                return (T) mapper.fromJson(charSequence.toString(), generic);
            }
        }
        // Unmapped types fail fast instead of guessing a conversion.
        throw new org.hibernate.HibernateException(
                "JqValueFormatMapper cannot bind JSON to " + target.getName()
                        + ": map the column as JqValue, String, or a @JqMapped type");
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
        if (mapper != null) {
            Class<?> runtimeType = value.getClass();
            if (CollectionSupport.isDirectlyMappable(runtimeType)) {
                return mapper.toJson(value);
            }
            Type generic = javaType != null ? javaType.getJavaType() : runtimeType;
            if (CollectionSupport.bindsThroughMapper(generic)) {
                BytOutput out = JqValues.acquireByteBuffer();
                try {
                    JqMappedMessageBodyWriter.serializeBody(mapper, value, runtimeType, out);
                    return new String(out.rawBytes(), 0, out.size(), StandardCharsets.UTF_8);
                } finally {
                    JqValues.discardByteBuffer(out);
                }
            }
        }
        throw new org.hibernate.HibernateException(
                "JqValueFormatMapper cannot write " + value.getClass().getName() + " as JSON");
    }
}
