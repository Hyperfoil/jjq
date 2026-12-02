package io.hyperfoil.tools.jjq.quarkus.test;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;

/**
 * Hibernate fixture: a {@code @JqMapped} record field mapped directly as a
 * JSON column without Jackson or a custom {@code JavaType}.
 */
@Entity
public class NoteMapped {

    @Id
    @GeneratedValue
    public Long id;

    @JdbcTypeCode(SqlTypes.JSON)
    public Greeting greeting;
}
