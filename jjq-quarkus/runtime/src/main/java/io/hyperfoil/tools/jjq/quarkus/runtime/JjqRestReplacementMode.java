package io.hyperfoil.tools.jjq.quarkus.runtime;

/**
 * Augmentation-resolved {@code quarkus.jjq.rest-replacement} mode
 * (issue #282).
 *
 * <p>Resolved once during augmentation — an explicit configuration value
 * wins; when unset, replacement stays on only if no other JSON REST engine
 * is present — and recorded as a singleton bean, so runtime providers never
 * scan dependencies and every provider observes the same decision.</p>
 */
public final class JjqRestReplacementMode {

    private final boolean enabled;

    JjqRestReplacementMode(boolean enabled) {
        this.enabled = enabled;
    }

    /** Whether REST replacement mode is active for this application. */
    public boolean enabled() {
        return enabled;
    }
}
