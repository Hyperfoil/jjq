package io.hyperfoil.tools.jjq.xml;

/**
 * Thrown when XML parsing or emission fails.
 *
 * <p>Carries the 1-based line and column from the parser location when
 * known ({@code -1} otherwise, e.g. emission errors).</p>
 */
public class JqXmlException extends RuntimeException {

    private final int line;
    private final int column;
    private final String safeReason;

    public JqXmlException(String message, int line, int column) {
        this(message, message, line, column, null);
    }

    public JqXmlException(String message, int line, int column, Throwable cause) {
        this(message, message, line, column, cause);
    }

    public JqXmlException(String message) {
        this(message, message, -1, -1, null);
    }

    public JqXmlException(String message, Throwable cause) {
        this(message, message, -1, -1, cause);
    }

    JqXmlException(String message, String safeReason) {
        this(message, safeReason, -1, -1, null);
    }

    JqXmlException(String message, String safeReason, int line, int column, Throwable cause) {
        super(line > 0 ? message + " at line " + line + ", column " + column : message, cause);
        this.line = line;
        this.column = column;
        this.safeReason = safeReason != null ? safeReason : "XML error";
    }

    /** The 1-based line number of the failure, or -1 when unknown. */
    public int line() { return line; }

    /** The 1-based column number of the failure, or -1 when unknown. */
    public int column() { return column; }

    /**
     * Log-safe diagnostic summary that omits tag names, attribute/key names,
     * namespace prefixes, encodings, and character data from the XML document,
     * mirroring {@code JsonParseException.safeMessage()}.
     */
    public String safeMessage() {
        return line > 0 ? safeReason + " at line " + line + ", column " + column : safeReason;
    }
}
