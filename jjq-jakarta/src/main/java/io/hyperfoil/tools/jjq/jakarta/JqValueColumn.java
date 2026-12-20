package io.hyperfoil.tools.jjq.jakarta;

import org.hibernate.annotations.AttributeBinderType;
import org.hibernate.annotations.JdbcType;
import org.hibernate.annotations.JavaType;
import org.hibernate.annotations.Mutability;
import org.hibernate.type.descriptor.java.Immutability;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Composite annotation for declaring a {@link io.hyperfoil.tools.jjq.value.JqValue}
 * column with Hibernate BYTEA persistence.
 *
 * <p>Combines the Hibernate annotations normally required on a JqValue entity field:</p>
 * <ul>
 *   <li>{@code @JdbcType(JqValueJdbcType.class)} — binary JDBC I/O</li>
 *   <li>{@code @JavaType(JqValueJavaType.class)} — type descriptor with wrap/unwrap</li>
 *   <li>{@code @Mutability(Immutability.class)} — JqValue is immutable, skip deep-copy</li>
 *   <li>{@code @AttributeBinderType(binder = JqValueColumnBinder.class)} — applies {@link #lazy()}</li>
 * </ul>
 *
 * <p>Usage:</p>
 * <pre>{@code
 * @Entity
 * public class MyEntity {
 *     @JqValueColumn
 *     @Column(columnDefinition = "BYTEA")
 *     public JqValue data;
 *
 *     // Opt into lazy tape-backed parsing for large multi-MB documents:
 *     @JqValueColumn(lazy = true)
 *     @Column(columnDefinition = "BYTEA")
 *     public JqValue largePayload;
 * }
 * }</pre>
 *
 * <p>Note: {@code @Column(columnDefinition = "BYTEA")} is still needed separately
 * because column definitions are database-specific and cannot be defaulted safely.</p>
 *
 * @see JqValueJdbcType
 * @see JqValueJavaType
 * @see JqValueLazyJavaType
 */
@Target({ElementType.FIELD, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@JdbcType(JqValueJdbcType.class)
@JavaType(JqValueJavaType.class)
@Mutability(Immutability.class)
@AttributeBinderType(binder = JqValueColumnBinder.class)
public @interface JqValueColumn {

    /**
     * When {@code true}, parse loaded {@code byte[]} payloads lazily via
     * {@link io.hyperfoil.tools.jjq.value.JqValues#parseDocument(byte[])} and
     * {@link io.hyperfoil.tools.jjq.value.JqDocument#toLazyJqValue()} instead of
     * eagerly building the full {@link io.hyperfoil.tools.jjq.value.JqValue}
     * object graph up front (issue #329).
     *
     * <p>Returned containers are standard immutable {@code JqObject}/{@code JqArray}
     * instances backed by a flat primitive {@code long[]} tape, preserving identical
     * query, equality, and serialization behavior while avoiding GC graph allocation
     * for untouched subtrees.</p>
     *
     * @return {@code true} to enable lazy tape-backed deserialization
     */
    boolean lazy() default false;
}
