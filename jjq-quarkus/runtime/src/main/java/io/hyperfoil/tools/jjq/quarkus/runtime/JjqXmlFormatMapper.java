package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.lang.reflect.Type;

import org.hibernate.type.descriptor.WrapperOptions;
import org.hibernate.type.descriptor.java.JavaType;
import org.hibernate.type.format.FormatMapper;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.xml.JqXml;
import io.quarkus.hibernate.orm.XmlFormat;
import jakarta.inject.Inject;

/**
 * Hibernate XML {@link FormatMapper} backed by {@code jjq-xml} (issue #298).
 * Registered as a {@code @XmlFormat} bean only when {@code jjq-xml} is an
 * application dependency, so applications without XML support never load
 * this class.
 *
 * <p>String columns carry raw XML; {@link JqValue} columns use the XML tree
 * projection; typed columns convert through the shared {@link JqMapper}
 * under a single root element named after the Java type.</p>
 */
@XmlFormat
public final class JjqXmlFormatMapper implements FormatMapper {

    private final JqMapper mapper;

    /**
     * Creates the XML format mapper backed by the application's shared mapper.
     *
     * @param mapper the CDI-managed {@link JqMapper}
     */
    @Inject
    public JjqXmlFormatMapper(JqMapper mapper) {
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
        if (target == String.class) {
            return target.cast(charSequence.toString());
        }
        JqValue tree = JqXml.parse(charSequence.toString());
        if (JqValue.class.isAssignableFrom(target)) {
            if (target.isInstance(tree)) {
                return target.cast(tree);
            }
            throw new org.hibernate.HibernateException(
                    "JjqXmlFormatMapper cannot bind XML to " + target.getName()
                            + ": parsed " + tree.getClass().getSimpleName());
        }
        if (mapper == null) {
            throw new org.hibernate.HibernateException(
                    "JjqXmlFormatMapper cannot bind typed XML without a JqMapper");
        }
        Type type = javaType.getJavaType();
        return (T) mapper.fromJqValue(unwrapRoot(tree), type);
    }

    @Override
    public <T> String toString(T value, JavaType<T> javaType,
            WrapperOptions wrapperOptions) {
        if (value == null) {
            return null;
        }
        if (value instanceof String text) {
            return text;
        }
        if (value instanceof JqValue tree) {
            return JqXml.toXml(tree);
        }
        if (mapper == null) {
            throw new org.hibernate.HibernateException(
                    "JjqXmlFormatMapper cannot write typed XML without a JqMapper");
        }
        JqValue tree = mapper.toJqValue(value);
        JqObject root = JqObject.builder(1)
                .putUnchecked(rootName(javaType), tree)
                .build();
        return JqXml.toXml(root);
    }

    /** XML parsing adds a root wrapper; typed binding expects the payload. */
    private static JqValue unwrapRoot(JqValue tree) {
        if (tree instanceof JqObject object && object.size() == 1) {
            return object.valueAt(0);
        }
        return tree;
    }

    private static String rootName(JavaType<?> javaType) {
        String name = javaType != null && javaType.getJavaTypeClass() != null
                ? javaType.getJavaTypeClass().getSimpleName() : "";
        if (name.isEmpty()) return "value";
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean valid = i == 0
                    ? Character.isLetter(c) || c == '_'
                    : Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.';
            if (!valid) return "value";
        }
        return name;
    }
}
