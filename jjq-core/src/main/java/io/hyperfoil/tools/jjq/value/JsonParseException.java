package io.hyperfoil.tools.jjq.value;

import java.util.Objects;

/**
 * Structured JSON parse error thrown by jjq's JSON parsers and validators
 * (issue #347).
 *
 * <p>Extends {@link IllegalArgumentException} for full compatibility with
 * callers that catch {@code IllegalArgumentException}. While
 * {@link #getMessage()} retains the human-friendly diagnostic format (which
 * may quote up to 24 bytes of the offending input token, an invalid escape
 * character, or a duplicate key name), the structured accessors
 * ({@link #line()}, {@link #column()}, {@link #byteOffset()},
 * {@link #reason()}, {@link #expected()}, and {@link #safeMessage()})
 * <strong>never</strong> include text, characters, or keys from the input
 * document—making them safe to write to logs or return to callers when parsing
 * payloads that may contain credentials or other sensitive data.</p>
 *
 * <pre>{@code
 * try {
 *     JqValues.parseStrict(payload);
 * } catch (JsonParseException e) {
 *     log.warn("Invalid JSON: {}", e.safeMessage());
 *     // or assemble your own format from e.reason(), e.line(), e.column(), e.expected()
 * }
 * }</pre>
 */
public class JsonParseException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    private final int line;
    private final int column;
    private final long byteOffset;
    private final String reason;
    private final String expected;

    JsonParseException(String message, int line, int column, long byteOffset,
                       String reason, String expected, Throwable cause) {
        super(message, cause);
        this.line = line;
        this.column = column;
        this.byteOffset = byteOffset;
        this.reason = Objects.requireNonNull(reason, "reason");
        this.expected = expected;
    }

    /**
     * 1-based line number where the error occurred, or {@code -1} when line
     * tracking is not active (for example in {@link JsonChunkReader}, which
     * reports {@link #byteOffset()} instead).
     */
    public int line() {
        return line;
    }

    /**
     * 1-based UTF-8 code-point column where the error occurred, or {@code -1}
     * when line/column tracking is not active.
     */
    public int column() {
        return column;
    }

    /**
     * 0-based byte offset in the input stream when tracked (for example in
     * {@link JsonChunkReader}), or {@code -1} when only {@link #line()} and
     * {@link #column()} are reported.
     */
    public long byteOffset() {
        return byteOffset;
    }

    /**
     * Static diagnostic reason (for example {@code "Invalid number"},
     * {@code "Invalid escape"}, or {@code "Duplicate key"}). Guaranteed never
     * to include bytes, characters, or key names from the input document.
     */
    public String reason() {
        return reason;
    }

    /**
     * Static description of what the parser expected (for example
     * {@code "a valid JSON number"} or {@code "',' or '}'"}), or {@code null}
     * when no expected token applies. Never includes text from the input.
     */
    public String expected() {
        return expected;
    }

    /**
     * Log-safe diagnostic summary assembled solely from {@link #reason()},
     * {@link #line()}/{@link #column()} (or {@link #byteOffset()}), and
     * {@link #expected()}. Guaranteed never to include text from the input
     * document.
     */
    public String safeMessage() {
        StringBuilder sb = new StringBuilder(reason.length() + 48);
        sb.append(reason);
        if (line > 0 && column > 0) {
            sb.append(" at line ").append(line).append(", column ").append(column);
        } else if (byteOffset >= 0) {
            sb.append(" at byte offset ").append(byteOffset);
        }
        if (expected != null) {
            sb.append(": expected ").append(expected);
        }
        return sb.toString();
    }
}
