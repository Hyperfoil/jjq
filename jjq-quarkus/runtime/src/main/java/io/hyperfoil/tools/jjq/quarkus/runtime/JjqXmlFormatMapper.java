package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.lang.reflect.Type;

import org.hibernate.type.descriptor.WrapperOptions;
import org.hibernate.type.descriptor.java.JavaType;
import org.hibernate.type.format.FormatMapper;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.xml.JqXml;
import io.quarkus.hibernate.orm.PersistenceUnitExtension;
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
 * under a single root element named after the Java type. Collections and
 * arrays use a repeated {@code <item>} wrapper so empty and single-element
 * values stay valid XML. XML has no strict {@code @JqMapped}-only scope, so
 * this mapper deliberately ignores {@code quarkus.jjq.rest-replacement}.</p>
 *
 * <p>Caveat: the {@code jjq-xml} projection represents an empty element
 * ({@code <name></name>}) as JSON {@code null}, not {@code ""}.</p>
 */
@XmlFormat
@PersistenceUnitExtension
public final class JjqXmlFormatMapper implements FormatMapper {

    private final JqMapper mapper;
    /** XML has no array container: a single child binds as a one-element list. */
    private final JqMapper xmlMapper;

    /**
     * Creates the XML format mapper backed by the application's shared mapper.
     *
     * @param mapper the CDI-managed {@link JqMapper}
     */
    @Inject
    public JjqXmlFormatMapper(JqMapper mapper) {
        this.mapper = mapper;
        this.xmlMapper = mapper != null
                ? mapper.toBuilder().acceptSingleValueAsArray(true).build() : null;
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
        if (xmlMapper == null) {
            throw new org.hibernate.HibernateException(
                    "JjqXmlFormatMapper cannot bind typed XML without a JqMapper");
        }
        Type type = javaType.getJavaType();
        JqValue payload = unwrapRoot(tree);
        boolean collection = isCollectionLike(javaType);
        if (collection) {
            payload = unwrapItemContainer(payload);
            if (payload instanceof io.hyperfoil.tools.jjq.value.JqNull) {
                payload = JqArray.EMPTY;
            }
        }
        return (T) xmlMapper.fromJqValue(payload, type);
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
        String rootName = rootName(javaType);
        if (tree instanceof JqArray) {
            // XML requires a single root; wrap elements as repeated <item>
            // children so collections/arrays and empty lists stay valid.
            JqValue items = JqObject.builder(1).putUnchecked("item", tree).build();
            tree = items;
        }
        JqObject root = JqObject.builder(1)
                .putUnchecked(rootName, tree)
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

    /** Top-level collections are emitted under a repeated &lt;item&gt; wrapper. */
    private static JqValue unwrapItemContainer(JqValue tree) {
        if (tree instanceof JqObject object && object.size() == 1
                && "item".equals(object.keyAt(0))) {
            return object.valueAt(0);
        }
        return tree;
    }

    private static boolean isCollectionLike(JavaType<?> javaType) {
        Class<?> type = javaType != null ? javaType.getJavaTypeClass() : null;
        if (type == null || type == byte[].class || type == char[].class) {
            // byte[]/char[] have JSON string wire forms, not element arrays.
            return false;
        }
        return type.isArray() || java.util.Collection.class.isAssignableFrom(type);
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
