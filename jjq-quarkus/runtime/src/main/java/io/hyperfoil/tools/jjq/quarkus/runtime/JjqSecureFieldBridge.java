package io.hyperfoil.tools.jjq.quarkus.runtime;

import java.lang.reflect.AnnotatedElement;
import java.util.Set;

import io.hyperfoil.tools.jjq.mapper.JqInclude;
import io.hyperfoil.tools.jjq.mapper.JqNaming;
import io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge;
import io.hyperfoil.tools.jjq.mapper.spi.MixedProperty;
import io.hyperfoil.tools.jjq.quarkus.SecureField;

/**
 * Teaches the mapper to read {@link SecureField} role metadata (issue #296).
 * Registered by the generated Quarkus producer as a built-in bridge; it
 * contributes no other mapping semantics.
 */
public final class JjqSecureFieldBridge implements AnnotationBridge {

    @Override
    public Set<String> annotationNames() {
        return Set.of(SecureField.class.getName());
    }

    @Override
    public String[] resolveSecureRoles(AnnotatedElement element) {
        SecureField field = find(element);
        return field != null ? field.rolesAllowed() : null;
    }

    private static SecureField find(AnnotatedElement element) {
        if (element instanceof MixedProperty mixed) {
            for (AnnotatedElement candidate : mixed.propertyElements()) {
                SecureField field = candidate.getAnnotation(SecureField.class);
                if (field != null) return field;
            }
            return null;
        }
        return element.getAnnotation(SecureField.class);
    }

    @Override
    public String resolveFieldName(AnnotatedElement element) {
        return null;
    }

    @Override
    public boolean isIgnored(AnnotatedElement element) {
        return false;
    }

    @Override
    public JqInclude.Include resolveInclusion(AnnotatedElement element) {
        return null;
    }

    @Override
    public JqNaming.Strategy resolveNaming(Class<?> type) {
        return null;
    }
}
