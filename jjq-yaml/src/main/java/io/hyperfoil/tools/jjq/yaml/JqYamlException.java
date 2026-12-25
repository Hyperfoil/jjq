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
    private final String safeReason;

    public JqYamlException(String key, int line) {
        super("found duplicate key \"" + key + "\" at line " + line);
        this.key = key;
        this.line = line;
        this.safeReason = "Duplicate key";
    }

    private JqYamlException(String message, String safeReason, int line, String key) {
        super(message);
        this.key = key;
        this.line = line;
        this.safeReason = safeReason;
    }

    static JqYamlException depthLimit(int maxDepth, int line) {
        String reason = "YAML nesting depth exceeds maximum " + maxDepth;
        return new JqYamlException(reason + " at line " + line, reason, line, null);
    }

    static JqYamlException aliasLimit(int maxAliasExpansion, int line) {
        String reason = "YAML alias expansion limit " + maxAliasExpansion + " exceeded";
        return new JqYamlException(reason + " at line " + line, reason, line, null);
    }

    /** The duplicated mapping key, or null for non-duplicate-key errors. */
    public String key() { return key; }

    /** The 1-based line number of the failure. */
    public int line() { return line; }

    /**
     * Log-safe diagnostic summary that never includes key names or text from
     * the input YAML document, mirroring {@code JsonParseException.safeMessage()}.
     */
    public String safeMessage() {
        return line > 0 ? safeReason + " at line " + line : safeReason;
    }
}
