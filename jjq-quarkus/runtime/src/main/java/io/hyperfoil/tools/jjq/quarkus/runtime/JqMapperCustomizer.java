package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.mapper.JqMapper;

/**
 * CDI hook for customizing the application-wide {@link JqMapper} built by
 * this extension (issue #295).
 *
 * <p>Implementations are CDI beans and are invoked once, before
 * {@link JqMapper.Builder#build()}, in descending {@link #priority()}
 * order — the same convention as Quarkus Jackson's
 * {@code ObjectMapperCustomizer}. Because the mapper is {@code @Singleton}
 * and produced at static init, customizers run once per application, never
 * per request.</p>
 *
 * <pre>{@code
 * @Singleton
 * public class PrettyMapper implements JqMapperCustomizer {
 *     @Override
 *     public void customize(JqMapper.Builder builder) {
 *         builder.prettyPrint(true);
 *     }
 * }
 * }</pre>
 *
 * <p>Configuration from {@code quarkus.jjq.*} is applied before
 * customizers, so a customizer can override a configured value. A
 * customizer that throws fails application startup.</p>
 *
 * <p>Customizers only apply to the extension-provided mapper: when the
 * application supplies its own {@code @Produces @Singleton JqMapper} bean,
 * that bean replaces the default producer and customizers are not
 * invoked.</p>
 *
 * @see JjqMapperCustomizers
 */
public interface JqMapperCustomizer extends Comparable<JqMapperCustomizer> {

    /**
     * Customize the mapper builder.
     *
     * @param builder the builder that will produce the application mapper
     */
    void customize(JqMapper.Builder builder);

    /**
     * Priority used to order customizers; higher values run first.
     *
     * @return the priority (default 0)
     */
    default int priority() {
        return 0;
    }

    /**
     * Orders customizers by descending priority (higher first), matching
     * Quarkus Jackson's {@code ObjectMapperCustomizer}.
     *
     * @param other the customizer to compare with
     * @return a negative value when this customizer runs first
     */
    @Override
    default int compareTo(JqMapperCustomizer other) {
        return Integer.compare(other.priority(), priority());
    }
}
