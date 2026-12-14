package io.hyperfoil.tools.jjq.quarkus;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Guards a serialized property behind one or more roles (issue #296),
 * mirroring Quarkus REST Jackson's {@code @SecureField}.
 *
 * <p>Properties carrying this annotation are omitted from responses when
 * the current request's {@link jakarta.ws.rs.core.SecurityContext} matches
 * none of {@link #rolesAllowed()}. The check applies to every nested bean,
 * and only to serialization: request bodies still bind the property
 * normally.</p>
 *
 * <p>{@link DisableSecureSerialization} on a resource method or class turns
 * the filter off; {@link EnableSecureSerialization} turns it back on for a
 * method under a disabled class.</p>
 *
 * @see EnableSecureSerialization
 * @see DisableSecureSerialization
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.FIELD, ElementType.RECORD_COMPONENT})
public @interface SecureField {

    /**
     * Roles permitted to see the property. The property is visible when the
     * caller has at least one of them.
     *
     * @return the allowed roles
     */
    String[] rolesAllowed();
}
