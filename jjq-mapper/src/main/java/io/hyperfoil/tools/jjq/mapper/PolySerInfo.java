package io.hyperfoil.tools.jjq.mapper;

import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.util.ArrayList;
import java.util.List;

/**
 * Serialization half of polymorphic family membership: the discriminator
 * property plus this type's wire value for one polymorphic ancestor, or a
 * chain of them from base-most to most-derived (JSON-B chained
 * {@code @JsonbTypeInfo}). Carried by subtype mappings so serialization
 * injects the discriminators with no per-call lookup.
 */
final class PolySerInfo {

    /** One discriminator/wire-value pair. */
    record Entry(String discriminator, String wireValue) {}

    private final List<Entry> entries;
    private final boolean discriminatorFirst;

    /** Single-entry constructor retained for native families and generated code. */
    PolySerInfo(String discriminator, String wireValue) {
        this(List.of(new Entry(discriminator, wireValue)), false);
    }

    PolySerInfo(List<Entry> entries) {
        this(entries, false);
    }

    /**
     * @param entries            discriminator entries, base-most first
     * @param discriminatorFirst true for JSON-B type-info chains (injected
     *                           before properties), false for the native and
     *                           Jackson-compatible append-last behavior
     */
    PolySerInfo(List<Entry> entries, boolean discriminatorFirst) {
        if (entries == null || entries.isEmpty()) {
            throw new IllegalArgumentException("poly entries must not be empty");
        }
        this.entries = List.copyOf(entries);
        this.discriminatorFirst = discriminatorFirst;
    }

    /** Whether discriminators serialize before mapped properties. */
    boolean discriminatorFirst() { return discriminatorFirst; }

    /** Primary discriminator (first entry in a chain). */
    String discriminator() { return entries.get(0).discriminator(); }

    /** Primary wire value (first entry in a chain). */
    String wireValue() { return entries.get(0).wireValue(); }

    /** All discriminator entries, base-most first. */
    List<Entry> entries() { return entries; }

    /** True when this member carries a discriminator chain. */
    boolean isChain() { return entries.size() > 1; }

    /**
     * Inject the discriminators into a serialized tree, in chain order,
     * before mapped fields for JSON-B compatibility (generated/native
     * single-entry paths still place it according to their own emitter).
     *
     * @param tree the subtype mapping output (must be a {@link JqObject})
     * @return the tree plus discriminators
     */
    JqValue inject(JqValue tree) {
        if (!(tree instanceof JqObject obj)) {
            throw new JqMapperException("Polymorphic serialization of " + wireValue()
                    + " produced " + (tree == null ? "null" : tree.type().jqName())
                    + ", not an object — cannot inject '" + discriminator() + "'");
        }
        var builder = JqObject.builder(obj.size() + entries.size());
        if (discriminatorFirst) {
            for (Entry e : entries) {
                builder.put(e.discriminator(), JqString.of(e.wireValue()));
            }
        }
        obj.forEach((k, v) -> {
            if (discriminatorFirst && entries.stream().anyMatch(e -> e.discriminator().equals(k))) return;
            builder.putUnchecked(k, v);
        });
        if (!discriminatorFirst) {
            for (Entry e : entries) {
                builder.put(e.discriminator(), JqString.of(e.wireValue()));
            }
        }
        return builder.build();
    }
}
