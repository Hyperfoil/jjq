package io.hyperfoil.tools.jjq.quarkus.runtime;

/**
 * Augmentation-resolved flag: whether the application declares any
 * {@code @SecureField} property (issue #296). Applications without one skip
 * the per-request filtered-mapper path entirely, keeping generated mappings
 * and direct serialization.
 */
public final class JjqSecureSerializationMode {

    private final boolean enabled;

    JjqSecureSerializationMode(boolean enabled) {
        this.enabled = enabled;
    }

    /** Whether any {@code @SecureField} is present in the application. */
    public boolean enabled() {
        return enabled;
    }
}
