package io.hyperfoil.tools.jjq.quarkus;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Enables {@link SecureField} filtering for a resource method, overriding a
 * class-level {@link DisableSecureSerialization} (issue #296).
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface EnableSecureSerialization {
}
