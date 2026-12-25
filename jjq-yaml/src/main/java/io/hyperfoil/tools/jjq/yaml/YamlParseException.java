package io.hyperfoil.tools.jjq.yaml;

/**
 * Syntax errors from the native YAML parser: message plus 1-based line number.
 * Unchecked, mirroring SnakeYAML's unchecked failures on malformed input.
 */
public class YamlParseException extends RuntimeException {

    private final int line;
    private final String safeReason;

    public YamlParseException(String message, int line) {
        this(message, message, line);
    }

    YamlParseException(String message, String safeReason, int line) {
        super(message + " at line " + line);
        this.line = line;
        this.safeReason = safeReason != null ? safeReason : "YAML parse error";
    }

    /** The 1-based line number where parsing failed. */
    public int line() { return line; }

    /**
     * Log-safe diagnostic summary that omits anchor names, tag handles, and
     * escaped characters quoted from the input YAML document, mirroring
     * {@code JsonParseException.safeMessage()}.
     */
    public String safeMessage() {
        return line > 0 ? safeReason + " at line " + line : safeReason;
    }
}
