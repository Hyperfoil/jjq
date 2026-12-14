package io.hyperfoil.tools.jjq.mapper;

/**
 * Decides whether a property guarded by {@code @SecureField} participates in
 * serialization (issue #296). REST integrations bind this to the current
 * request's security context; outside such an integration no filter is
 * installed and guarded properties serialize normally.
 *
 * <p>The filter is consulted for every nested bean, so a guarded property is
 * hidden at any depth. Implementations must be thread-safe if the mapper is
 * shared: the Quarkus integration reads a request-scoped holder.</p>
 *
 * @see JqMapper#withSecureFieldFilter(SecureFieldFilter)
 */
@FunctionalInterface
public interface SecureFieldFilter {

    /**
     * Whether a guarded property is visible to the current caller.
     *
     * @param rolesAllowed the roles that may see the property
     * @return true when at least one role matches
     */
    boolean include(String[] rolesAllowed);
}
