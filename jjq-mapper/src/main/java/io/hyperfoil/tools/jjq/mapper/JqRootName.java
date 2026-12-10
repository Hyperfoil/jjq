package io.hyperfoil.tools.jjq.mapper;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The envelope name for root wrapping/unwrapping: when the mapper is built
 * with {@code wrapRootValue(true)} or {@code unwrapRootValue(true)}, the
 * document is {@code {"<name>": <value>}} instead of the bare value.
 *
 * <pre>{@code
 * @JqRootName("user")
 * public record User(String name) {}
 *
 * JqMapper mapper = JqMapper.builder().wrapRootValue(true).build();
 * mapper.toJson(new User("Bob"));   // {"user":{"name":"Bob"}}
 * }</pre>
 *
 * <p>Without this annotation the simple class name is used (Jackson
 * parity). Root wrapping applies to the JSON document writers
 * ({@code toJson}, {@code toJsonBytes}) and unwrapping to the JSON readers
 * ({@code fromJson}, {@code fromJsonStrict}); the tree APIs stay
 * structural — {@code toJqValue}/{@code fromJqValue} neither wrap nor
 * unwrap, matching their role as nested-value dispatch.</p>
 *
 * <p>Jackson equivalent: {@code @JsonRootName} plus
 * {@code WRAP_ROOT_VALUE}/{@code UNWRAP_ROOT_VALUE}.</p>
 *
 * @see JqMapped
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface JqRootName {
    /**
     * The envelope key for the wrapped document.
     *
     * @return the root name
     */
    String value();
}
