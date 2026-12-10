package io.hyperfoil.tools.jjq.mapper;

/**
 * Reusable bundle of mapper customizations (issue #288): converters,
 * mix-ins, polymorphic families, enum bindings, direct readers — anything
 * {@link JqMapper.Builder} accepts. Libraries and shared code expose a
 * module; applications register it once:
 *
 * <pre>{@code
 * public final class MoneyModule implements JqModule {
 *     @Override
 *     public void configure(JqMapper.Builder builder) {
 *         builder.registerConverter(Money.class, new MoneyConverter())
 *                .addMixIn(ExternalPojo.class, ExternalPojoMixin.class)
 *                .registerPoly(Shape.class, ShapeFamily.config());
 *     }
 * }
 *
 * JqMapper mapper = JqMapper.builder()
 *         .registerModule(new MoneyModule())
 *         .build();
 * }</pre>
 *
 * <p>Registration order is caller-controlled: modules apply in
 * {@code registerModule} order, and later registrations follow the
 * builder's own precedence rules (for example, a re-registered converter
 * replaces an earlier one).</p>
 */
public interface JqModule {

    /** Module identity for diagnostics. */
    default String name() {
        return getClass().getName();
    }

    /**
     * Apply this module's registrations.
     *
     * @param builder the builder to configure
     */
    void configure(JqMapper.Builder builder);
}
