package io.hyperfoil.tools.jjq.quarkus.test;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;

/** Typed XML column fixture for the optional @XmlFormat mapper (#298). */
@Entity
public class NoteXml {

    @Id
    @GeneratedValue
    public Long id;

    @JdbcTypeCode(SqlTypes.SQLXML)
    public PlainPayload payload;
}
