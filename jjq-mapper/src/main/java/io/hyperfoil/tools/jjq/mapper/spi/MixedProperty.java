package io.hyperfoil.tools.jjq.mapper.spi;

import java.lang.reflect.AnnotatedElement;
import java.util.List;

/**
 * A property view combining a target member with its mix-in counterparts
 * (issue #288), the bridge-facing contract for mix-in resolution.
 * Bridges flatten {@link #propertyElements()} into their
 * annotation scans: the target member first, then the mix-in members, so
 * the target's own metadata always wins and the mix-in supplies what the
 * target lacks — Jackson's primary/secondary introspection semantics.
 */
public interface MixedProperty {

    /**
     * Property elements in precedence order: the target member (field,
     * accessor method, or record component), then the mix-in members that
     * may carry its metadata (field and conventional accessors).
     *
     * @return ordered elements, never empty
     */
    List<AnnotatedElement> propertyElements();
}
