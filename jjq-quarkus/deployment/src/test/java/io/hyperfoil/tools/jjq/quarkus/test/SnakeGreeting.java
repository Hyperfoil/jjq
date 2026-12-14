package io.hyperfoil.tools.jjq.quarkus.test;

import io.hyperfoil.tools.jjq.mapper.JqMapped;

/** Vert.x codec fixture: proves the CDI mapper's naming config is used. */
@JqMapped
public record SnakeGreeting(String someValue) {
}
