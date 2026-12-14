package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.util.Arrays;

/** Method-id keys shared by build-time registries and runtime providers. */
public final class JjqEndpointKeys {

    private JjqEndpointKeys() {
    }

    /**
     * Build the same key Quarkus REST uses for
     * {@code ResteasyReactiveResourceInfo.getMethodId()} and the client
     * method cache.
     *
     * @param declaringClass the declaring class name
     * @param methodName     the method name
     * @param parameterTypes binary parameter class names
     * @return the endpoint key
     */
    public static String methodId(String declaringClass, String methodName,
            String... parameterTypes) {
        return declaringClass + '#' + methodName + '(' + Arrays.toString(parameterTypes) + ')';
    }
}
