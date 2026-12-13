package io.hyperfoil.tools.jjq.jakarta;

import java.lang.annotation.Annotation;

import io.hyperfoil.tools.jjq.mapper.JqMapper;

/**
 * Extracts the active view from JAX-RS/Quarkus REST annotations (issue
 * #297).
 *
 * <p>Resolution goes through {@link JqMapper#resolveView(Annotation)} so
 * native {@code @JqView} and bridge-provided annotations (Jackson
 * {@code @JsonView}) are read with direct interface calls. This class has
 * no Jackson dependency and performs no reflection.</p>
 */
public final class ViewSupport {

    private ViewSupport() {
    }

    /**
     * The first view declared by the annotations, or null.
     *
     * @param annotations the endpoint/parameter annotations (may be null)
     * @param mapper      the mapper carrying the bridge registry
     * @return the active view class, or null
     */
    public static Class<?> viewFrom(Annotation[] annotations, JqMapper mapper) {
        return mapper != null ? mapper.resolveView(annotations) : null;
    }
}
