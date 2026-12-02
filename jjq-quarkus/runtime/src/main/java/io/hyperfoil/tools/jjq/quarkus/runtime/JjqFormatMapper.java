package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.JqValueFormatMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.quarkus.hibernate.orm.JsonFormat;
import io.quarkus.hibernate.orm.PersistenceUnitExtension;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Hibernate {@link org.hibernate.type.format.FormatMapper} for jjq, wired as the
 * default JSON format mapper when the {@code jjq-quarkus} extension is used
 * without Jackson on the classpath.
 *
 * <p>Injects the CDI-managed {@link JqMapper} singleton so
 * {@code @JdbcTypeCode(SqlTypes.JSON)} columns bind {@code @JqMapped}
 * records/POJOs (and homogeneous collections/maps/arrays of them) directly
 * alongside {@code JqValue} and {@code String} columns.</p>
 */
@ApplicationScoped
@PersistenceUnitExtension
@JsonFormat
public class JjqFormatMapper extends JqValueFormatMapper {

    /** No-arg constructor for CDI proxy generation. */
    public JjqFormatMapper() {}

    /**
     * Creates a new JjqFormatMapper backed by the application's shared mapper.
     *
     * @param mapper the CDI-managed {@link JqMapper}
     */
    @Inject
    public JjqFormatMapper(JqMapper mapper) {
        super(mapper);
    }
}
