package io.hyperfoil.tools.jjq.quarkus.test;

import io.hyperfoil.tools.jjq.mapper.JqMapped;

/** Shape variant. */
@JqMapped
public record Circle(double radius) implements Shape {
}
