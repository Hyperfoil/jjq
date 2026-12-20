package io.hyperfoil.tools.jjq.quarkus.test;

import io.hyperfoil.tools.jjq.jakarta.JqValueColumn;
import io.hyperfoil.tools.jjq.jakarta.JqValueJdbcType;
import io.hyperfoil.tools.jjq.jakarta.JqValueLazyJavaType;
import io.hyperfoil.tools.jjq.value.JqValue;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import org.hibernate.annotations.JavaType;
import org.hibernate.annotations.JdbcType;
import org.hibernate.annotations.Mutability;
import org.hibernate.type.descriptor.java.Immutability;

/**
 * Hibernate fixture exercising binary {@code @JqValueColumn} (default eager),
 * {@code @JqValueColumn(lazy = true)}, and explicit
 * {@code @JavaType(JqValueLazyJavaType.class)} columns (issue #329).
 */
@Entity
public class NoteBinary {

    @Id
    @GeneratedValue
    public Long id;

    @JqValueColumn
    @Column(columnDefinition = "VARBINARY(4096)")
    public JqValue eagerData;

    @JqValueColumn(lazy = true)
    @Column(columnDefinition = "VARBINARY(4096)")
    public JqValue lazyData;

    @JdbcType(JqValueJdbcType.class)
    @JavaType(JqValueLazyJavaType.class)
    @Mutability(Immutability.class)
    @Column(columnDefinition = "VARBINARY(4096)")
    public JqValue explicitLazyData;
}
