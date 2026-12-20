package io.hyperfoil.tools.jjq.quarkus.runtime;

import io.hyperfoil.tools.jjq.jakarta.JqValueJavaType;
import io.quarkus.runtime.annotations.Recorder;

/**
 * Records build-time Hibernate ORM configuration for {@code JqValue} columns
 * (issue #329).
 *
 * <p>Kept separate from {@link JjqConfigRecorder} so applications without
 * {@code quarkus-hibernate-orm} on the classpath never load Hibernate-dependent
 * descriptors such as {@link JqValueJavaType}.</p>
 */
@Recorder
public class JjqHibernateRecorder {

    /**
     * Configure process-wide default lazy {@code JqDocument} parsing for
     * Hibernate {@link JqValueJavaType} columns during static initialization.
     *
     * @param lazyParse {@code true} to enable lazy tape-backed parsing by default
     */
    public void configureLazyParse(boolean lazyParse) {
        JqValueJavaType.setDefaultLazy(lazyParse);
    }
}
