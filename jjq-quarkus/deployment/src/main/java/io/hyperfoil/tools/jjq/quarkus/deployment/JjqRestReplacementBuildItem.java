package io.hyperfoil.tools.jjq.quarkus.deployment;

import io.quarkus.builder.item.SimpleBuildItem;

/**
 * Augmentation-resolved {@code quarkus.jjq.rest-replacement} mode
 * (issue #282): an explicit configuration value wins; when unset,
 * replacement stays on only if jjq is the sole JSON REST engine.
 *
 * <p>Produced once so every build step and the recorded runtime bean
 * observe the same decision instead of re-reading configuration or
 * scanning dependencies.</p>
 */
public final class JjqRestReplacementBuildItem extends SimpleBuildItem {

    private final boolean enabled;

    public JjqRestReplacementBuildItem(boolean enabled) {
        this.enabled = enabled;
    }

    /** Whether REST replacement mode is active for this application. */
    public boolean enabled() {
        return enabled;
    }
}
