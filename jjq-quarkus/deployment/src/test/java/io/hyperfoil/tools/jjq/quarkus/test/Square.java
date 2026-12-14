package io.hyperfoil.tools.jjq.quarkus.test;

import io.hyperfoil.tools.jjq.mapper.JqMapped;

/** Shape variant. */
@JqMapped
public record Square(double side) implements Shape {
}
