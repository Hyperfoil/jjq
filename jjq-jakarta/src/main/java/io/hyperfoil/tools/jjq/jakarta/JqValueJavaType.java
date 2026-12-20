package io.hyperfoil.tools.jjq.jakarta;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.engine.spi.SharedSessionContractImplementor;
import org.hibernate.type.descriptor.WrapperOptions;
import org.hibernate.type.descriptor.java.AbstractClassJavaType;
import org.hibernate.type.descriptor.java.ImmutableMutabilityPlan;

import java.util.Map;

/**
 * Hibernate {@link org.hibernate.type.descriptor.java.JavaType} descriptor for {@link JqValue}.
 *
 * <p>Tells Hibernate how to handle JqValue instances: equality, hashing, String conversion,
 * and conversion to/from JDBC types ({@code byte[]}, {@code String}).</p>
 *
 * <p>Uses {@link ImmutableMutabilityPlan} — JqValue instances are immutable, so Hibernate
 * skips deep-copy for second-level cache and dirty checking.</p>
 *
 * <p>By default, loaded payloads are parsed eagerly via {@link JqValues#parse(byte[])}.
 * For large multi-MB documents where callers inspect only a subset of fields or
 * re-persist unmodified payloads, opt into lazy tape-backed parsing
 * ({@link JqValues#parseDocument(byte[])} + {@link io.hyperfoil.tools.jjq.value.JqDocument#toLazyJqValue()})
 * via any of:</p>
 * <ul>
 *   <li>Per column with {@code @JqValueColumn(lazy = true)}</li>
 *   <li>Per column with {@code @JavaType(JqValueLazyJavaType.class)}</li>
 *   <li>Per persistence unit via Hibernate property {@value #LAZY_PARSE_PROPERTY} {@code = true}</li>
 *   <li>In Quarkus via build-time property {@code quarkus.jjq.hibernate.lazy-parse=true}</li>
 * </ul>
 *
 * <p>Usage in entity classes:</p>
 * <pre>{@code
 * @Column(columnDefinition = "BYTEA")
 * @JdbcType(JqValueJdbcType.class)
 * @JavaType(JqValueJavaType.class)
 * @Mutability(Immutability.class)
 * public JqValue data;
 * }</pre>
 *
 * @see JqValueLazyJavaType
 * @see JqValueColumn
 * @see JqValueJdbcType
 */
public class JqValueJavaType extends AbstractClassJavaType<JqValue> {

    /**
     * Hibernate configuration property ({@code "jjq.hibernate.lazy-parse"}) to opt into
     * lazy {@link io.hyperfoil.tools.jjq.value.JqDocument} parsing across all
     * {@link JqValueJavaType}-mapped columns in a {@code SessionFactory}.
     */
    public static final String LAZY_PARSE_PROPERTY = "jjq.hibernate.lazy-parse";

    /** Shared singleton instance (eager parsing by default). */
    public static final JqValueJavaType INSTANCE = new JqValueJavaType();

    private static volatile boolean defaultLazy;

    private final boolean lazy;

    /** Creates a new JqValueJavaType using eager parsing by default. */
    public JqValueJavaType() {
        this(false);
    }

    /**
     * Creates a new JqValueJavaType with explicit lazy-parsing control.
     *
     * @param lazy {@code true} to deserialize payloads lazily via
     *             {@link JqValues#parseDocument(byte[])} +
     *             {@link io.hyperfoil.tools.jjq.value.JqDocument#toLazyJqValue()}
     */
    @SuppressWarnings("unchecked")
    public JqValueJavaType(boolean lazy) {
        super(JqValue.class, ImmutableMutabilityPlan.instance());
        this.lazy = lazy;
    }

    /**
     * Whether this descriptor instance explicitly parses lazily.
     *
     * @return {@code true} when lazy parsing is enabled on this descriptor
     */
    public boolean isLazy() {
        return lazy;
    }

    /**
     * Set the process-wide default lazy-parsing mode used by non-lazy
     * {@link JqValueJavaType} instances when no per-column override is set.
     * Intended for framework integrations (such as Quarkus build-time
     * {@code quarkus.jjq.hibernate.lazy-parse}).
     *
     * @param lazy {@code true} to enable lazy parsing by default
     */
    public static void setDefaultLazy(boolean lazy) {
        defaultLazy = lazy;
    }

    /**
     * Current process-wide default lazy-parsing setting.
     *
     * @return {@code true} if global default lazy parsing is enabled
     */
    public static boolean isDefaultLazy() {
        return defaultLazy;
    }

    @Override
    public JqValue fromString(CharSequence string) {
        if (string == null) return null;
        return (lazy || defaultLazy)
                ? JqValues.parseDocument(string.toString()).toLazyJqValue()
                : JqValues.parse(string.toString());
    }

    @Override
    public String toString(JqValue value) {
        if (value == null) return null;
        return value.toJsonString();
    }

    @Override
    @SuppressWarnings("unchecked")
    public <X> X unwrap(JqValue value, Class<X> type, WrapperOptions options) {
        if (value == null) return null;
        if (JqValue.class.isAssignableFrom(type)) return (X) value;
        if (byte[].class.isAssignableFrom(type)) return (X) JqValues.serializeToBytes(value);
        if (String.class.isAssignableFrom(type)) return (X) value.toJsonString();
        throw unknownUnwrap(type);
    }

    @Override
    public <X> JqValue wrap(X value, WrapperOptions options) {
        if (value == null) return null;
        if (value instanceof JqValue jv) return jv;
        if (value instanceof byte[] bytes) {
            return resolveLazy(options)
                    ? JqValues.parseDocument(bytes).toLazyJqValue()
                    : JqValues.parse(bytes);
        }
        if (value instanceof String s) {
            return resolveLazy(options)
                    ? JqValues.parseDocument(s).toLazyJqValue()
                    : JqValues.parse(s);
        }
        throw unknownWrap(value.getClass());
    }

    boolean resolveLazy(WrapperOptions options) {
        return lazy || isLazyEnabled(options);
    }

    static boolean isLazyEnabled(WrapperOptions options) {
        if (defaultLazy) return true;
        if (options == null) return false;
        SharedSessionContractImplementor session = options.getSession();
        if (session == null) return false;
        SessionFactoryImplementor factory = session.getSessionFactory();
        if (factory == null) return false;
        Map<String, Object> properties = factory.getProperties();
        return properties != null && parseBooleanSetting(properties.get(LAZY_PARSE_PROPERTY));
    }

    static boolean parseBooleanSetting(Object value) {
        if (value instanceof Boolean b) return b;
        if (value instanceof String s) return Boolean.parseBoolean(s.trim());
        return false;
    }
}
