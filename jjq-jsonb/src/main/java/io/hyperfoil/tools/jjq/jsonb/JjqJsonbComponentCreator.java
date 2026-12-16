package io.hyperfoil.tools.jjq.jsonb;

/**
 * Service-provider hook allowing an integration (e.g. Quarkus/ArC) to
 * supply CDI-managed JSON-B component instances ({@code JsonbAdapter},
 * {@code JsonbSerializer}, {@code JsonbDeserializer}, visibility
 * strategies, creators) instead of reflective construction.
 *
 * <p>Implementations are discovered through {@link java.util.ServiceLoader}
 * and consulted before the built-in reflective fallback. Returning
 * {@code null} means "not available; use the fallback".</p>
 */
public interface JjqJsonbComponentCreator {

    /**
     * Handle to a container-managed component instance whose {@link #close()}
     * releases any associated CDI creational context when the owning
     * {@code Jsonb} instance is closed.
     *
     * @param <T> component type
     */
    interface ComponentHandle<T> extends AutoCloseable {

        /**
         * Return the managed component instance.
         *
         * @return the non-null component instance
         */
        T instance();

        /** Release container resources held for this component, if any. */
        @Override
        default void close() {
        }
    }

    /**
     * Return the container-managed instance for {@code type}, or
     * {@code null} when the type is not available as a managed component.
     *
     * @param type the requested component class
     * @param <T>  component type
     * @return the managed instance, or null
     */
    <T> T getOrCreateComponent(Class<T> type);

    /**
     * Return a managed component handle for {@code type}, or {@code null}
     * when the type is not available as a managed component. Callers invoke
     * {@link ComponentHandle#close()} when the owning {@code Jsonb} closes.
     *
     * @param type the requested component class
     * @param <T>  component type
     * @return a handle to the managed component, or null
     */
    default <T> ComponentHandle<T> createComponent(Class<T> type) {
        T instance = getOrCreateComponent(type);
        return instance != null ? () -> instance : null;
    }
}
