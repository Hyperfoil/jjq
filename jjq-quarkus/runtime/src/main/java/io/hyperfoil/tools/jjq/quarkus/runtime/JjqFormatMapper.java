package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.JqValueFormatMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.quarkus.hibernate.orm.JsonFormat;
import io.quarkus.hibernate.orm.PersistenceUnitExtension;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * Hibernate {@link org.hibernate.type.format.FormatMapper} for jjq, wired as the
 * default JSON format mapper when the {@code jjq-quarkus} extension is used
 * without Jackson on the classpath.
 *
 * <p>Injects the CDI-managed {@link JqMapper} singleton so
 * {@code @JdbcTypeCode(SqlTypes.JSON)} columns bind {@code @JqMapped}
 * records/POJOs (and homogeneous collections/maps/arrays of them) directly
 * alongside {@code JqValue} and {@code String} columns. In REST replacement
 * mode the mapper's full dispatch also accepts plain records/POJOs, scalar
 * and nested collections, arbitrary maps, generic wrappers, UUIDs, and
 * temporal values.</p>
 *
 * <p>{@code @Singleton} (like every jjq provider in this extension) instead
 * of {@code @ApplicationScoped}: a pseudo-scoped bean is injected and looked
 * up directly, so every JSON-column read and write calls the mapper without
 * ArC {@code ClientProxy} indirection (issue #273).</p>
 */
@Singleton
@PersistenceUnitExtension
@JsonFormat
public class JjqFormatMapper extends JqValueFormatMapper {

    /**
     * Creates a new JjqFormatMapper backed by the application's shared mapper.
     *
     * @param mapper the CDI-managed {@link JqMapper}
     * @param mode   the augmentation-resolved REST replacement mode
     */
    @Inject
    public JjqFormatMapper(JqMapper mapper, JjqRestReplacementMode mode) {
        super(mapper, mode.enabled());
    }
}
