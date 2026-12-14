package io.hyperfoil.tools.jjq.quarkus.test;

/** Plain record used as a JSON column in REST replacement mode (#298). */
public record PlainPayload(String name, int value) {
}
