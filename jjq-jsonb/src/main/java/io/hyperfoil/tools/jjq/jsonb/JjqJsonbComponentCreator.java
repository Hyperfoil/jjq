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
     * Return the container-managed instance for {@code type}, or
     * {@code null} when the type is not available as a managed component.
     *
     * @param type the requested component class
     * @param <T>  component type
     * @return the managed instance, or null
     */
    <T> T getOrCreateComponent(Class<T> type);
}
