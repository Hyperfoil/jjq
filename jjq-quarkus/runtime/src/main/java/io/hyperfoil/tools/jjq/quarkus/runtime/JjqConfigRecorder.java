package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.quarkus.runtime.RuntimeValue;
import io.quarkus.runtime.annotations.Recorder;

/**
 * Records the augmentation-resolved extension mode for runtime providers
 * (issue #282). The mode is fixed at build time, so static init keeps the
 * value constant in JVM and native-image runs.
 */
@Recorder
public class JjqConfigRecorder {

    /**
     * Create the singleton mode bean with the value resolved during
     * augmentation.
     *
     * @param enabled whether REST replacement mode is active
     * @return the recorded bean value
     */
    public RuntimeValue<JjqRestReplacementMode> restReplacementMode(boolean enabled) {
        return new RuntimeValue<>(new JjqRestReplacementMode(enabled));
    }
}
