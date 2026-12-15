package io.hyperfoil.tools.jjq.yaml;

/**
 * Thrown when YAML parsing fails policy checks: duplicate mapping keys in
 * strict mode, excessive nesting depth, or excessive alias expansion.
 *
 * <p>Carries the offending key name (for duplicate-key errors) and 1-based
 * line number so callers can render friendly diagnostics; limit errors have a
 * {@code null} {@link #key()}.</p>
 */
public class JqYamlException extends RuntimeException {

    private final String key;
    private final int line;

    public JqYamlException(String key, int line) {
        super("found duplicate key \"" + key + "\" at line " + line);
        this.key = key;
        this.line = line;
    }

    private JqYamlException(String message, int line, String key) {
        super(message);
        this.key = key;
        this.line = line;
    }

    static JqYamlException depthLimit(int maxDepth, int line) {
        return new JqYamlException("YAML nesting depth exceeds maximum "
                + maxDepth + " at line " + line, line, null);
    }

    static JqYamlException aliasLimit(int maxAliasExpansion, int line) {
        return new JqYamlException("YAML alias expansion limit "
                + maxAliasExpansion + " exceeded at line " + line, line, null);
    }

    /** The duplicated mapping key, or null for non-duplicate-key errors. */
    public String key() { return key; }

    /** The 1-based line number of the failure. */
    public int line() { return line; }
}
