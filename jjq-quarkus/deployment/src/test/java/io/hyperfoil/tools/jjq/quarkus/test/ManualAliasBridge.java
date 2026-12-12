package io.hyperfoil.tools.jjq.quarkus.test;

import java.lang.reflect.AnnotatedElement;
import java.util.Set;

import io.hyperfoil.tools.jjq.mapper.JqInclude;
import io.hyperfoil.tools.jjq.mapper.JqNaming;
import io.hyperfoil.tools.jjq.mapper.spi.AnnotationBridge;

/**
 * Bridge instance added programmatically by a customizer (issue #295); it is
 * neither a CDI bean nor a ServiceLoader provider.
 */
public class ManualAliasBridge implements AnnotationBridge {

    @Override
    public java.util.Set<String> annotationNames() {
        return Set.of(Alias.class.getName());
    }

    @Override
    public String resolveFieldName(AnnotatedElement element) {
        Alias alias = element.getAnnotation(Alias.class);
        return alias == null ? null : alias.value();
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
