package io.hyperfoil.tools.jjq.quarkus.test;

import com.fasterxml.jackson.annotation.JsonView;

import io.hyperfoil.tools.jjq.mapper.JqMapped;

/** View-filtered REST fixture (issue #297). */
@JqMapped
public record ViewedGreeting(
        @JsonView(Views.Public.class) String name,
        @JsonView(Views.Internal.class) String secret,
        String plain) {
}
