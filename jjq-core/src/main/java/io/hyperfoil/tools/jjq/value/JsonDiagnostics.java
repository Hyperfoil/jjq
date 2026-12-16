package io.hyperfoil.tools.jjq.value;

/**
 * Cold-path parse error diagnostics (issue #316).
 *
 * <p>The hot parsers and SIMD/SWAR validators deliberately track no line or
 * column state. This helper is called only while constructing an exception
 * that is already being thrown: it rescans the document prefix to compute the
 * 1-based line and UTF-8 code-point column of {@code pos}, and describes the
 * expected/offending token. Token snippets are capped so diagnostics on huge
 * single-line inputs stay constant-size.</p>
 */
public final class JsonDiagnostics {

    /** Maximum number of ASCII bytes shown for an offending token. */
    static final int MAX_TOKEN_BYTES = 24;

    /**
     * 1-based line and UTF-8 code-point column at a byte offset, plus whether
     * the previous consumed byte was a lone {@code '\r'} (so an immediately
     * following {@code '\n'} belongs to the same CRLF line break and must not
     * advance the line again).
     */
    public record Position(int line, int column, boolean afterCr) {
        /** The start of a document. */
        public static final Position START = new Position(1, 1, false);
    }

    private JsonDiagnostics() {}

    static IllegalArgumentException error(byte[] data, int base, int end, int pos, String message) {
        return error(data, base, end, pos, message, expectedFor(message));
    }

    static IllegalArgumentException error(byte[] data, int base, int end, int pos,
                                          String message, String expected) {
        return error(data, base, end, pos, message, expected, Position.START);
    }

    static IllegalArgumentException error(byte[] data, int base, int end, int pos,
                                          String message, String expected,
                                          int baseLine, int baseColumn) {
        return error(data, base, end, pos, message, expected,
                new Position(baseLine, baseColumn, false));
    }

    /**
     * Build a positioned parse error. Public so streaming wrappers outside
     * this package can share the exact message format and coordinate scan.
     */
    public static IllegalArgumentException error(byte[] data, int base, int end, int pos,
                                                  String message, String expected,
                                                  Position basePosition) {
        StringBuilder sb = new StringBuilder(message.length() + 80);
        sb.append(message);
        appendPosition(sb, data, base, end, pos, basePosition);
        if (expected != null) {
            sb.append(": expected ").append(expected).append(" but found ");
            appendFoundToken(sb, data, end, pos);
        }
        return new IllegalArgumentException(sb.toString());
    }

    /** Append {@code " at line L, column C"} using 1-based code-point columns. */
    static void appendPosition(StringBuilder sb, byte[] data, int base, int end, int pos) {
        appendPosition(sb, data, base, end, pos, Position.START);
    }

    static void appendPosition(StringBuilder sb, byte[] data, int base, int end, int pos,
                               int baseLine, int baseColumn) {
        appendPosition(sb, data, base, end, pos,
                new Position(baseLine, baseColumn, false));
    }

    static void appendPosition(StringBuilder sb, byte[] data, int base, int end, int pos,
                               Position basePosition) {
        int len = data == null ? 0 : data.length;
        int scanStart = Math.max(0, Math.min(base, len));
        int limit = Math.max(scanStart, Math.min(end, len));
        int stop = Math.max(scanStart, Math.min(pos, limit));
        Position position = advance(data, scanStart, stop, basePosition);
        sb.append(" at line ").append(position.line())
                .append(", column ").append(position.column());
    }

    /**
     * Advance a position over {@code data[from, to)} using the shared newline
     * (LF, CR, CRLF including a split CR/LF pair) and UTF-8 code-point
     * stepping rules. Public so streaming readers and the byte streaming fast
     * path track absolute positions identically.
     */
    public static Position advance(byte[] data, int from, int to, Position start) {
        int len = data == null ? 0 : data.length;
        int i = Math.max(0, Math.min(from, len));
        int limit = Math.max(i, Math.min(to, len));
        Position base = start == null ? Position.START : start;
        int line = base.line();
        int column = base.column();
        boolean afterCr = base.afterCr();
        while (i < limit) {
            int b = data[i] & 0xFF;
            if (afterCr) {
                afterCr = false;
                if (b == '\n') {
                    i++;
                    continue;
                }
            }
            if (b == '\n') {
                line++;
                column = 1;
                i++;
            } else if (b == '\r') {
                line++;
                column = 1;
                afterCr = true;
                i++;
            } else if (b < 0x80) {
                column++;
                i++;
            } else {
                int next = Utf8.sequenceEnd(data, i, limit);
                if (next > i && next <= limit) {
                    column++;
                    i = next;
                } else {
                    column++;
                    i++;
                }
            }
        }
        return new Position(line, column, afterCr);
    }

    /**
     * Re-express a record-relative diagnostic message with stream-absolute
     * coordinates. The local line/column in the message is relative to
     * {@code recordStart}; messages without this helper's position suffix are
     * returned unchanged.
     */
    public static IllegalArgumentException rebase(IllegalArgumentException error,
                                                   Position recordStart) {
        if (error == null || recordStart == null) return error;
        String message = error.getMessage();
        if (message == null) return error;
        int marker = message.lastIndexOf(" at line ");
        if (marker < 0) return error;
        int p = marker + " at line ".length();
        int lineStart = p;
        while (p < message.length() && isDigit(message.charAt(p))) p++;
        if (p == lineStart || p >= message.length() || message.charAt(p) != ',') return error;
        int localLine;
        try {
            localLine = Integer.parseInt(message.substring(lineStart, p));
        } catch (NumberFormatException ignored) {
            return error;
        }
        p++;
        if (!message.startsWith(" column ", p)) return error;
        p += " column ".length();
        int colStart = p;
        while (p < message.length() && isDigit(message.charAt(p))) p++;
        if (p == colStart) return error;
        int localColumn;
        try {
            localColumn = Integer.parseInt(message.substring(colStart, p));
        } catch (NumberFormatException ignored) {
            return error;
        }
        if (p < message.length() && message.charAt(p) != ':') return error;
        int line = recordStart.line() + localLine - 1;
        int column = localLine == 1
                ? recordStart.column() + localColumn - 1
                : localColumn;
        String rebased = message.substring(0, marker)
                + " at line " + line + ", column " + column
                + message.substring(p);
        return new IllegalArgumentException(rebased, error);
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    /** Append a display form of the token starting at {@code pos}. */
    static void appendFoundToken(StringBuilder sb, byte[] data, int end, int pos) {
        if (data == null || pos < 0 || pos >= end || pos >= data.length) {
            sb.append("end of input");
            return;
        }
        int b = data[pos] & 0xFF;
        if (b < 0x20 || b == 0x7F) {
            appendHexByte(sb, b);
            return;
        }
        if (b >= 0x80) {
            int next = Utf8.sequenceEnd(data, pos, Math.min(end, data.length));
            if (next > pos && next - pos <= 4) {
                int cp = decodeCodePoint(data, pos, next);
                if (cp >= 0) {
                    sb.append('\'').appendCodePoint(cp).append('\'');
                    return;
                }
            }
            appendHexByte(sb, b);
            return;
        }
        if (!isTokenByte(b)) {
            appendQuotedChar(sb, (char) b);
            return;
        }
        int limit = Math.min(Math.min(end, data.length), pos + MAX_TOKEN_BYTES);
        int p = pos;
        while (p < limit && isTokenByte(data[p] & 0xFF)) p++;
        sb.append('\'');
        for (int i = pos; i < p; i++) {
            char c = (char) (data[i] & 0xFF);
            if (c == '\'' || c == '\\') sb.append('\\');
            sb.append(c);
        }
        if (p < Math.min(end, data.length) && isTokenByte(data[p] & 0xFF)) {
            sb.append("...");
        }
        sb.append('\'');
    }

    private static boolean isTokenByte(int b) {
        if (b <= 0x20 || b == 0x7F) return false;
        return switch (b) {
            case '{', '}', '[', ']', ',', ':', '"', '\'' -> false;
            default -> b < 0x80;
        };
    }

    private static void appendQuotedChar(StringBuilder sb, char c) {
        sb.append('\'');
        if (c == '\'' || c == '\\') sb.append('\\');
        sb.append(c).append('\'');
    }

    private static void appendHexByte(StringBuilder sb, int b) {
        sb.append("0x");
        sb.append(Character.toUpperCase(Character.forDigit((b >>> 4) & 0xF, 16)));
        sb.append(Character.toUpperCase(Character.forDigit(b & 0xF, 16)));
    }

    private static int decodeCodePoint(byte[] data, int start, int end) {
        int b0 = data[start] & 0xFF;
        int len = end - start;
        if (len == 2 && b0 >= 0xC2 && b0 <= 0xDF) {
            return ((b0 & 0x1F) << 6) | (data[start + 1] & 0x3F);
        }
        if (len == 3 && b0 >= 0xE0 && b0 <= 0xEF) {
            int cp = ((b0 & 0x0F) << 12)
                    | ((data[start + 1] & 0x3F) << 6)
                    | (data[start + 2] & 0x3F);
            return cp >= 0x800 && !(cp >= 0xD800 && cp <= 0xDFFF) ? cp : -1;
        }
        if (len == 4 && b0 >= 0xF0 && b0 <= 0xF4) {
            int cp = ((b0 & 0x07) << 18)
                    | ((data[start + 1] & 0x3F) << 12)
                    | ((data[start + 2] & 0x3F) << 6)
                    | (data[start + 3] & 0x3F);
            return cp >= 0x10000 && cp <= 0x10FFFF ? cp : -1;
        }
        return -1;
    }

    /** Expected-token wording for the parser's standard error messages. */
    static String expectedFor(String message) {
        if (message.startsWith("Expected ',' or ']'")) return "',' or ']'";
        if (message.startsWith("Expected ',' or '}'")) return "',' or '}'";
        if (message.startsWith("Expected ':'")) return "':'";
        if (message.startsWith("Expected '\"'")) return "'\"'";
        if (message.startsWith("Unterminated array")) return "']'";
        if (message.startsWith("Unterminated object")) return "'}'";
        if (message.startsWith("Unterminated string")) return "'\"'";
        if (message.startsWith("Unterminated escape")) return "a valid escape character";
        if (message.startsWith("Incomplete unicode escape")
                || message.startsWith("Invalid hex digit")
                || message.startsWith("Invalid \\u escape")) return "four hexadecimal digits";
        if (message.startsWith("Unpaired surrogate escape")) return "a paired surrogate escape";
        if (message.startsWith("Invalid escape")) return "a valid escape sequence";
        if (message.startsWith("Invalid literal")) return "a JSON literal";
        if (message.startsWith("Invalid number")
                || message.startsWith("Number token length")
                || message.startsWith("Number scale")) return "a valid JSON number";
        if (message.startsWith("NaN is not valid JSON")
                || message.startsWith("Infinity is not valid JSON")) return "a valid JSON value";
        if (message.startsWith("Unexpected end of input")) return "a JSON value";
        if (message.startsWith("Invalid JSON value")) return "a JSON value";
        if (message.startsWith("Exceeds depth limit")) return "nesting depth within the configured limit";
        if (message.startsWith("Single-quoted")) return "'\"'";
        if (message.startsWith("Unexpected trailing")
                || message.startsWith("Trailing content")) return "end of input";
        if (message.startsWith("Invalid UTF-8")) return "valid UTF-8";
        if (message.startsWith("NUL byte") || message.startsWith("NUL character")) return "no raw NUL character";
        return null;
    }
}
