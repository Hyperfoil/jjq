package io.hyperfoil.tools.jjq.mapper;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.util.List;

/**
 * Union {@link AnnotatedElement} over one target member and the mix-in
 * members carrying its metadata (issue #288), built per property by
 * {@code ClassMapping}. Annotation lookups scan the element list in
 * order — the target member, then the mix-in field and conventional
 * accessors — so the target wins and the mix-in supplements, exactly like
 * Jackson mix-ins. Structural reflection (field access, accessor
 * invocation) always stays on the raw target member; only annotation
 * reads flow through this view.
 *
 * @see MixedProperty
 */
final class MixedElement implements AnnotatedElement,
        io.hyperfoil.tools.jjq.mapper.spi.MixedProperty {

    private final List<AnnotatedElement> elements;

    private MixedElement(List<AnnotatedElement> elements) {
        this.elements = elements;
    }

    /**
     * Wrap {@code target} with optional mix-in members; the target alone
     * when the mix-in carries no same-named members (the common case — no
     * wrapper allocation).
     *
     * @param target the target member
     * @param mixin  the mix-in members, null or empty when absent
     * @return the union element, or the bare target
     */
    static AnnotatedElement of(AnnotatedElement target, List<AnnotatedElement> mixin) {
        if (mixin == null || mixin.isEmpty()) return target;
        var all = new java.util.ArrayList<AnnotatedElement>(1 + mixin.size());
        all.add(target);
        all.addAll(mixin);
        return new MixedElement(List.copyOf(all));
    }

    @Override
    public List<AnnotatedElement> propertyElements() {
        return elements;
    }

    @Override
    public <T extends Annotation> T getAnnotation(Class<T> annotationType) {
        for (AnnotatedElement element : elements) {
            T annotation = element.getAnnotation(annotationType);
            if (annotation != null) return annotation;
        }
        return null;
    }

    @Override
    public boolean isAnnotationPresent(Class<? extends Annotation> annotationType) {
        return getAnnotation(annotationType) != null;
    }

    @Override
    public Annotation[] getAnnotations() {
        var out = new java.util.ArrayList<Annotation>();
        for (AnnotatedElement element : elements) {
            for (Annotation annotation : element.getAnnotations()) {
                out.add(annotation);
            }
        }
        return out.toArray(new Annotation[0]);
    }

    @Override
    public Annotation[] getDeclaredAnnotations() {
        return getAnnotations();
    }
}
