package io.hyperfoil.tools.jjq.quarkus;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.Type;
import java.util.function.BiFunction;

import io.hyperfoil.tools.jjq.mapper.JqMapper;

/**
 * Customizes request-body deserialization for one REST resource method or
 * class (issue #296), mirroring Quarkus REST Jackson's
 * {@code @CustomDeserialization}.
 *
 * <p>The function receives the effective application mapper (after any
 * {@link jakarta.ws.rs.ext.ContextResolver} lookup) and the endpoint's
 * generic parameter type, and returns the mapper to use for this body. Use
 * {@link JqMapper#toBuilder()} to derive from the global configuration.</p>
 *
 * <p>The function class must have a public no-arg constructor. One instance
 * is created per annotated method and reused, so it should be stateless
 * after construction.</p>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface CustomDeserialization {

    /**
     * Function building the mapper for the annotated endpoint.
     *
     * @return the customizer class
     */
    Class<? extends BiFunction<JqMapper, Type, JqMapper>> value();
}
