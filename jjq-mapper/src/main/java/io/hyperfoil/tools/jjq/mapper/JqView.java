package io.hyperfoil.tools.jjq.mapper;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Jackson {@code @JsonView} equivalent: restricts a property to the given
 * view classes.
 *
 * <p>A property is bound when the mapper's active view is the same class as
 * or a subtype of one of the declared views ({@link Class#isAssignableFrom}).
 * Properties without {@code @JqView} follow the mapper's
 * {@code defaultViewInclusion} setting (enabled by default, matching
 * Jackson's {@code DEFAULT_VIEW_INCLUSION}).</p>
 *
 * <p>Declare views as marker classes:</p>
 * <pre>{@code
 * public interface Views {
 *     interface Public {}
 *     interface Internal extends Public {}
 * }
 *
 * record User(@JqView(Views.Public.class) String name,
 *             @JqView(Views.Internal.class) String email) {}
 * }</pre>
 *
 * <p>The mapper enters a view through
 * {@link JqMapper#withView(Class)} or the view-scoped entry points such as
 * {@link JqMapper#toJsonWithView(Object, Class)}.</p>
 *
 * @see JqMapper#withView(Class)
 */
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.RECORD_COMPONENT,
        ElementType.PARAMETER})
@Retention(RetentionPolicy.RUNTIME)
public @interface JqView {

    /**
     * The view classes this property belongs to.
     *
     * @return the view marker classes
     */
    Class<?>[] value();
}
