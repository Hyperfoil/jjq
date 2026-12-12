package io.hyperfoil.tools.jjq.quarkus.test;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.quarkus.runtime.JqMapperCustomizer;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/** Lower-priority customizer; records its position. */
@Singleton
public class LowPriorityCustomizer implements JqMapperCustomizer {

    private final OrderRecorder recorder;

    /**
     * Creates the customizer.
     *
     * @param recorder shared invocation-order recorder
     */
    @Inject
    public LowPriorityCustomizer(OrderRecorder recorder) {
        this.recorder = recorder;
    }

    @Override
    public void customize(JqMapper.Builder builder) {
        recorder.record("low");
    }

    @Override
    public int priority() {
        return 1;
    }
}
