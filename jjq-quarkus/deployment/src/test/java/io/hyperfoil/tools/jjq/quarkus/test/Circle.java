package io.hyperfoil.tools.jjq.quarkus.test;

import java.util.BitSet;
import java.util.Map;

import io.hyperfoil.tools.jjq.mapper.JqMapped;

/** Shape variant; its schema is synthesized because no endpoint returns it. */
@JqMapped
public record Circle(double radius, Map<String, String> labels, Point center,
        BitSet bits) implements Shape {
}
