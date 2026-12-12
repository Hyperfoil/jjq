package io.hyperfoil.tools.jjq.quarkus.test;

import io.hyperfoil.tools.jjq.mapper.JqMapped;

/**
 * {@code @JqMapped} type using the custom {@link Alias} annotation: the
 * generated mapping cannot see the bridge, so the extension must prefer the
 * reflective path (issue #295).
 */
@JqMapped
public record AliasedMapped(@Alias("mapped_wire") String value) {
}
