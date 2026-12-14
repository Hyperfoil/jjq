package io.hyperfoil.tools.jjq.quarkus;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Disables {@link SecureField} filtering for a resource method or for every
 * method of a resource class (issue #296). A method-level
 * {@link EnableSecureSerialization} overrides a class-level disable.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface DisableSecureSerialization {
}
