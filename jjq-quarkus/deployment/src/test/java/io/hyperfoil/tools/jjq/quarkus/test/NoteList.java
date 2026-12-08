package io.hyperfoil.tools.jjq.quarkus.test;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import java.util.List;

/**
 * Hibernate fixture: a homogeneous {@code List<Greeting>} field mapped as a
 * JSON column — binds through the mapper's collection path on both read
 * (parameterized generic type) and write (runtime collection class), the
 * shapes issue #273 optimized.
 */
@Entity
public class NoteList {

    @Id
    @GeneratedValue
    public Long id;

    @JdbcTypeCode(SqlTypes.JSON)
    public List<Greeting> greetings;
}
