package io.hyperfoil.tools.jjq.quarkus.test;

/** Plain record whose wire name comes from a custom CDI bridge. */
public record AliasedBean(@Alias("wire_name") String value) {
}
