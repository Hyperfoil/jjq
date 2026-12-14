package io.hyperfoil.tools.jjq.quarkus.test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;

/** Arbitrary JSONB column shapes accepted by REST replacement mode (#298). */
@Entity
public class NoteReplacement {

    @Id
    @GeneratedValue
    public Long id;

    @JdbcTypeCode(SqlTypes.JSON)
    public PlainPayload plain;

    @JdbcTypeCode(SqlTypes.JSON)
    public Map<String, Object> metadata;

    @JdbcTypeCode(SqlTypes.JSON)
    public List<String> tags;

    @JdbcTypeCode(SqlTypes.JSON)
    public int[] numbers;

    @JdbcTypeCode(SqlTypes.JSON)
    public UUID uuid;

    @JdbcTypeCode(SqlTypes.JSON)
    public Animal animal;
}
