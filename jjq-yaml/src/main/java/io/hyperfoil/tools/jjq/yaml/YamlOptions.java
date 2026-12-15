package io.hyperfoil.tools.jjq.yaml;

/**
 * Parse options for {@link JqYaml}.
 *
 * <p>Defaults are lenient (matching Jackson's defaults): duplicate mapping
 * keys are last-wins, silently. Use {@link #STRICT} for
 * {@code STRICT_DUPLICATE_DETECTION}-equivalent behavior, which rejects
 * duplicate keys with a {@link JqYamlException} naming the offending key.</p>
 *
 * <p>All modes enforce a nesting depth limit ({@link #maxDepth()}, default
 * 500) and an alias-expansion budget ({@link #maxAliasExpansion()}, default
 * 50 collection nodes), rejecting hostile deeply nested or "billion laughs"
 * YAML documents with {@link JqYamlException}.</p>
 *
 * @param allowDuplicateKeys when false, duplicate mapping keys fail parsing
 * @param maxDepth maximum nesting depth for block/flow collections (at least 1)
 * @param maxAliasExpansion maximum expanded collection nodes reached through
 *                           YAML aliases (at least 0; 0 forbids collection aliases)
 * @see JqYaml#parse(String, YamlOptions)
 */
public record YamlOptions(boolean allowDuplicateKeys, int maxDepth, int maxAliasExpansion) {

    /** Safe default nesting depth below the JVM stack-overflow threshold. */
    public static final int DEFAULT_MAX_DEPTH = 500;
    /** SnakeYAML-style default alias-expansion budget for collection nodes. */
    public static final int DEFAULT_MAX_ALIAS_EXPANSION = 50;
    /** Alias for {@link #DEFAULT_MAX_ALIAS_EXPANSION}. */
    public static final int DEFAULT_MAX_ALIASES = DEFAULT_MAX_ALIAS_EXPANSION;
    /** Alias for {@link #DEFAULT_MAX_ALIAS_EXPANSION}. */
    public static final int DEFAULT_MAX_ALIASES_FOR_COLLECTIONS = DEFAULT_MAX_ALIAS_EXPANSION;

    /** Lenient defaults: duplicate keys are last-wins. */
    public static final YamlOptions LENIENT = new YamlOptions(true,
            DEFAULT_MAX_DEPTH, DEFAULT_MAX_ALIAS_EXPANSION);

    /** Strict mode: duplicate mapping keys fail with {@link JqYamlException}. */
    public static final YamlOptions STRICT = new YamlOptions(false,
            DEFAULT_MAX_DEPTH, DEFAULT_MAX_ALIAS_EXPANSION);

    /** Default options (lenient). */
    public static YamlOptions defaults() {
        return LENIENT;
    }

    public YamlOptions {
        if (maxDepth < 1) {
            throw new IllegalArgumentException("maxDepth must be >= 1, got " + maxDepth);
        }
        if (maxAliasExpansion < 0) {
            throw new IllegalArgumentException(
                    "maxAliasExpansion must be >= 0, got " + maxAliasExpansion);
        }
    }

    /** Backwards-compatible constructor using the default depth/alias limits. */
    public YamlOptions(boolean allowDuplicateKeys) {
        this(allowDuplicateKeys, DEFAULT_MAX_DEPTH, DEFAULT_MAX_ALIAS_EXPANSION);
    }

    /** Backwards-compatible constructor using the default alias limit. */
    public YamlOptions(boolean allowDuplicateKeys, int maxDepth) {
        this(allowDuplicateKeys, maxDepth, DEFAULT_MAX_ALIAS_EXPANSION);
    }

    /** Alias accessor for {@link #maxAliasExpansion()}. */
    public int maxAliases() {
        return maxAliasExpansion;
    }

    /** Alias accessor for {@link #maxAliasExpansion()}. */
    public int maxAliasesForCollections() {
        return maxAliasExpansion;
    }

    public YamlOptions withAllowDuplicateKeys(boolean allowDuplicateKeys) {
        if (allowDuplicateKeys == this.allowDuplicateKeys) return this;
        return new YamlOptions(allowDuplicateKeys, maxDepth, maxAliasExpansion);
    }

    public YamlOptions withMaxDepth(int maxDepth) {
        if (maxDepth == this.maxDepth) return this;
        return new YamlOptions(allowDuplicateKeys, maxDepth, maxAliasExpansion);
    }

    public YamlOptions withMaxAliasExpansion(int maxAliasExpansion) {
        if (maxAliasExpansion == this.maxAliasExpansion) return this;
        return new YamlOptions(allowDuplicateKeys, maxDepth, maxAliasExpansion);
    }

    /** Alias for {@link #withMaxAliasExpansion(int)}. */
    public YamlOptions withMaxAliases(int maxAliasExpansion) {
        return withMaxAliasExpansion(maxAliasExpansion);
    }

    /** Alias for {@link #withMaxAliasExpansion(int)}. */
    public YamlOptions withMaxAliasesForCollections(int maxAliasExpansion) {
        return withMaxAliasExpansion(maxAliasExpansion);
    }
}
