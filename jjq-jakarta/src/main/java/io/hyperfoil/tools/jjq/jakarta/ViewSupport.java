package io.hyperfoil.tools.jjq.jakarta;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;

import io.hyperfoil.tools.jjq.mapper.JqView;

/**
 * Extracts the active view from JAX-RS/Quarkus REST annotations (issue
 * #297).
 *
 * <p>Both the native {@link JqView} and Jackson's
 * {@code com.fasterxml.jackson.annotation.JsonView} are recognized without
 * a compile-time Jackson dependency. When an annotation declares several
 * view classes, the first one is used (the common single-view case).</p>
 */
public final class ViewSupport {

    private static final String JSON_VIEW =
            "com.fasterxml.jackson.annotation.JsonView";

    private ViewSupport() {
    }

    /**
     * The first view declared by the annotations, or null.
     *
     * @param annotations the endpoint/parameter annotations (may be null)
     * @return the active view class, or null
     */
    public static Class<?> viewFrom(Annotation[] annotations) {
        if (annotations == null) {
            return null;
        }
        for (Annotation annotation : annotations) {
            Class<?> view = viewFrom(annotation);
            if (view != null) {
                return view;
            }
        }
        return null;
    }

    /**
     * The first view declared by one annotation, or null.
     *
     * @param annotation the annotation to inspect (may be null)
     * @return the active view class, or null
     */
    public static Class<?> viewFrom(Annotation annotation) {
        if (annotation instanceof JqView jqView) {
            return first(jqView.value());
        }
        if (annotation != null && annotation.annotationType().getName().equals(JSON_VIEW)) {
            return first(jsonViewValue(annotation));
        }
        return null;
    }

    private static Class<?> first(Class<?>[] views) {
        return views != null && views.length > 0 ? views[0] : null;
    }

    private static Class<?>[] jsonViewValue(Annotation annotation) {
        try {
            Method value = annotation.annotationType().getMethod("value");
            return (Class<?>[]) value.invoke(annotation);
        } catch (ReflectiveOperationException e) {
            throw new IllegalArgumentException("Cannot read @JsonView value from "
                    + annotation.annotationType().getName(), e);
        }
    }
}
