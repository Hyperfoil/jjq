package io.hyperfoil.tools.jjq.jakarta;

/**
 * Lazy tape-backed variant of {@link JqValueJavaType} (issue #329).
 *
 * <p>Deserializes loaded {@code byte[]} and {@code String} column payloads via
 * {@link io.hyperfoil.tools.jjq.value.JqValues#parseDocument(byte[])} and
 * {@link io.hyperfoil.tools.jjq.value.JqDocument#toLazyJqValue()}, avoiding eager
 * per-node Java object allocation for untouched subtrees while preserving identical
 * {@link io.hyperfoil.tools.jjq.value.JqValue} query, equality, and serialization
 * semantics.</p>
 *
 * <p>Use directly with Hibernate's {@code @JavaType} annotation (or prefer
 * {@link JqValueColumn @JqValueColumn(lazy = true)} for BYTEA columns):</p>
 * <pre>{@code
 * @Column(columnDefinition = "BYTEA")
 * @JdbcType(JqValueJdbcType.class)
 * @JavaType(JqValueLazyJavaType.class)
 * @Mutability(Immutability.class)
 * public JqValue data;
 * }</pre>
 *
 * @see JqValueJavaType
 * @see JqValueColumn
 */
public class JqValueLazyJavaType extends JqValueJavaType {

    /** Shared singleton instance. */
    public static final JqValueLazyJavaType INSTANCE = new JqValueLazyJavaType();

    /** Creates a new lazy JqValueJavaType. */
    public JqValueLazyJavaType() {
        super(true);
    }
}
