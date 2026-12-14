package io.hyperfoil.tools.jjq.quarkus.test;

import io.hyperfoil.tools.jjq.mapper.JqType;

/** OpenAPI fixture: native polymorphic family (#299). */
@JqType(discriminator = "kind")
public sealed interface Shape permits Circle, Square {
}
