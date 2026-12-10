package io.hyperfoil.tools.jjq.mapper;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Flatten a nested object property into the enclosing JSON object instead
 * of nesting it under its own key: shared value objects (audit, address,
 * metadata) read and write as if their properties belonged to the parent.
 *
 * <pre>{@code
 * record Address(String city, String zip) {}
 *
 * @JqMapped
 * record Customer(String name, @JqUnwrapped Address address) {}
 * }</pre>
 *
 * <p>{@code new Customer("Bob", new Address("Prague", "11000"))} writes
 * {@code {"name":"Bob","city":"Prague","zip":"11000"}} and binds the same
 * document back. {@code prefix}/{@code suffix} wrap every flattened key
 * ({@code prefix="addr_"} → {@code "addr_city"}); {@code enabled=false}
 * restores the normal nested-property form.</p>
 *
 * <p>Deserialization claims keys that (a) are not enclosing properties and
 * (b) match the prefix/suffix, strips the affixes and binds the nested
 * object from them — including creating an empty instance when no key
 * matches (Jackson parity). A null nested value writes nothing.
 * Serialization requires the property to render as a JSON object.</p>
 *
 * <p>Jackson equivalent: {@code @JsonUnwrapped} (same semantics).</p>
 *
 * @see JqMapped
 */
@Target({ElementType.RECORD_COMPONENT, ElementType.FIELD, ElementType.PARAMETER})
@Retention(RetentionPolicy.RUNTIME)
public @interface JqUnwrapped {
    /**
     * Text prepended to every flattened key.
     *
     * @return the prefix (empty for none)
     */
    String prefix() default "";

    /**
     * Text appended to every flattened key.
     *
     * @return the suffix (empty for none)
     */
    String suffix() default "";

    /**
     * Whether to flatten. {@code false} keeps the normal nested property
     * form (Jackson parity).
     *
     * @return true to flatten
     */
    boolean enabled() default true;
}
