package io.hyperfoil.tools.jjq.mapper.spi;

/**
 * Prefix/suffix configuration for {@code @JsonUnwrapped}-style flattening
 * (issue #291): a property's JSON object members are written into the
 * enclosing object with the prefix/suffix applied to each key, and gathered
 * back on deserialization.
 *
 * @param prefix text prepended to every flattened key (empty for none)
 * @param suffix text appended to every flattened key (empty for none)
 */
public record UnwrappedSpec(String prefix, String suffix) {

    /** Normalize nulls to empty strings (annotation defaults). */
    public UnwrappedSpec {
        prefix = prefix == null ? "" : prefix;
        suffix = suffix == null ? "" : suffix;
    }
}
