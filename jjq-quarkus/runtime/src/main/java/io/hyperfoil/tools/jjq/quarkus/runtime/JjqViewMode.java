package io.hyperfoil.tools.jjq.quarkus.runtime;

/**
 * Augmentation-resolved flag: whether the application declares any
 * {@code @JqView}/{@code @JsonView} annotation (or a custom bridge/customizer
 * that could introduce view annotations). Applications without views skip the
 * per-request view cache lookup completely.
 */
public final class JjqViewMode {

    private final boolean enabled;

    JjqViewMode(boolean enabled) {
        this.enabled = enabled;
    }

    /** Whether view resolution may apply to any endpoint in the application. */
    public boolean enabled() {
        return enabled;
    }
}
