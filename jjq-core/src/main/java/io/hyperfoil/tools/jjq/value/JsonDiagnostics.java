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
    /** Maximum number of characters/bytes shown for a quoted duplicate key in error messages. */
    static final int MAX_DUPLICATE_KEY_CHARS = 64;

    /** Format a bounded duplicate-key error prefix (safe against 50 KB key amplification in messages). */
    static String formatDuplicateKey(String key) {
        int limit = Math.min(key.length(), MAX_DUPLICATE_KEY_CHARS);
        // Never split a UTF-16 surrogate pair at the truncation boundary
        if (limit < key.length() && limit > 0 && Character.isHighSurrogate(key.charAt(limit - 1))) {
            limit--;
        }
        StringBuilder sb = new StringBuilder(limit + 24);
        sb.append("Duplicate key \"");
        for (int i = 0; i < limit; i++) {
            char c = key.charAt(i);
            if (c == '\\' || c == '"') sb.append('\\');
            sb.append(c);
        }
        if (limit < key.length()) sb.append("...");
        sb.append('"');
        return sb.toString();
    }

    /** UTF-8-safe bounded duplicate-key formatter for raw UTF-8 byte slices. */
    static String formatDuplicateKeyUtf8(byte[] utf8, int off, int len) {
        int cut = Math.min(len, MAX_DUPLICATE_KEY_CHARS);
        if (cut < len) {
            // Step back off UTF-8 continuation bytes (10xxxxxx) so we never split a code point
            while (cut > 0 && (utf8[off + cut] & 0xC0) == 0x80) {
                cut--;
            }
        }
        String decoded = new String(utf8, off, cut, java.nio.charset.StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(decoded.length() + 24);
        sb.append("Duplicate key \"");
        for (int i = 0; i < decoded.length(); i++) {
            char c = decoded.charAt(i);
            if (c == '\\' || c == '"') sb.append('\\');
            sb.append(c);
        }
        if (cut < len) sb.append("...");
        sb.append('"');
        return sb.toString();
    }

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
     * Build a positioned parse error ({@link JsonParseException}). Public so
     * streaming wrappers outside this package can share the exact message
     * format and coordinate scan.
     */
    public static IllegalArgumentException error(byte[] data, int base, int end, int pos,
                                                  String message, String expected,
                                                  Position basePosition) {
        Position position = positionAt(data, base, end, pos, basePosition);
        StringBuilder sb = new StringBuilder(message.length() + 80);
        sb.append(message)
                .append(" at line ").append(position.line())
                .append(", column ").append(position.column());
        if (expected != null) {
            sb.append(": expected ").append(expected).append(" but found ");
            appendFoundToken(sb, data, end, pos);
        }
        return new JsonParseException(sb.toString(), position.line(), position.column(),
                -1L, sanitizeReason(message), expected, null);
    }

    static Position positionAt(byte[] data, int base, int end, int pos, Position basePosition) {
        int len = data == null ? 0 : data.length;
        int scanStart = Math.max(0, Math.min(base, len));
        int limit = Math.max(scanStart, Math.min(end, len));
        int stop = Math.max(scanStart, Math.min(pos, limit));
        return advance(data, scanStart, stop, basePosition);
    }

    /** Strip any document-derived text (escape char, key name, number metrics) from a reason. */
    static String sanitizeReason(String message) {
        if (message == null) return "Invalid JSON";
        if (message.startsWith("Invalid escape ")) return "Invalid escape";
        if (message.startsWith("Duplicate key ")) return "Duplicate key";
        if (message.startsWith("Number token length ")) return "Number token length exceeds maximum";
        if (message.startsWith("Number scale ")) return "Number scale exceeds maximum";
        if (message.startsWith("String length ")) return "String length exceeds maximum";
        if (message.startsWith("Object key length ")) return "Object key length exceeds maximum";
        if (message.startsWith("Record size ")) return "Record size exceeds maximum";
        return message;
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
        Position position = positionAt(data, base, end, pos, basePosition);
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
        if (i >= limit) return new Position(line, column, afterCr);

        int scanStart = i;
        if (afterCr) {
            afterCr = false;
            if (data[i] == '\n') {
                i++;
                scanStart = i;
                if (i >= limit) return new Position(line, column, false);
            }
        }

        // '\n' and '\r' cannot occur inside a multi-byte UTF-8 sequence, so
        // line-break scanning does not need UTF-8 decoding. Handle LF, CR, and
        // CRLF (including pairs split across 8/32-byte word boundaries) directly
        // in SWAR without dropping to scalar on CR-bearing inputs.
        int tailStart = scanStart;
        boolean hasBreak = false;
        while (i + 32 <= limit) {
            long w0 = SwarUtil.loadLong(data, i);
            long w1 = SwarUtil.loadLong(data, i + 8);
            long w2 = SwarUtil.loadLong(data, i + 16);
            long w3 = SwarUtil.loadLong(data, i + 24);
            long cr0 = SwarUtil.applyPattern(w0, SwarUtil.CR_PATTERN);
            long cr1 = SwarUtil.applyPattern(w1, SwarUtil.CR_PATTERN);
            long cr2 = SwarUtil.applyPattern(w2, SwarUtil.CR_PATTERN);
            long cr3 = SwarUtil.applyPattern(w3, SwarUtil.CR_PATTERN);
            long lf0 = SwarUtil.applyPattern(w0, SwarUtil.NEWLINE_PATTERN);
            long lf1 = SwarUtil.applyPattern(w1, SwarUtil.NEWLINE_PATTERN);
            long lf2 = SwarUtil.applyPattern(w2, SwarUtil.NEWLINE_PATTERN);
            long lf3 = SwarUtil.applyPattern(w3, SwarUtil.NEWLINE_PATTERN);
            long all0 = cr0 | lf0;
            long all1 = cr1 | lf1;
            long all2 = cr2 | lf2;
            long all3 = cr3 | lf3;
            if ((all0 | all1 | all2 | all3) != 0) {
                hasBreak = true;
                if (all0 != 0) {
                    long prevCr = (cr0 << 8) | (afterCr ? 0x80L : 0L);
                    line += Long.bitCount(cr0 | (lf0 & ~prevCr));
                    tailStart = i + lastMatchIndex(all0) + 1;
                }
                afterCr = cr0 < 0;
                if (all1 != 0) {
                    long prevCr = (cr1 << 8) | (afterCr ? 0x80L : 0L);
                    line += Long.bitCount(cr1 | (lf1 & ~prevCr));
                    tailStart = i + 8 + lastMatchIndex(all1) + 1;
                }
                afterCr = cr1 < 0;
                if (all2 != 0) {
                    long prevCr = (cr2 << 8) | (afterCr ? 0x80L : 0L);
                    line += Long.bitCount(cr2 | (lf2 & ~prevCr));
                    tailStart = i + 16 + lastMatchIndex(all2) + 1;
                }
                afterCr = cr2 < 0;
                if (all3 != 0) {
                    long prevCr = (cr3 << 8) | (afterCr ? 0x80L : 0L);
                    line += Long.bitCount(cr3 | (lf3 & ~prevCr));
                    tailStart = i + 24 + lastMatchIndex(all3) + 1;
                }
                afterCr = cr3 < 0;
            } else {
                afterCr = false;
            }
            i += 32;
        }
        while (i + 8 <= limit) {
            long word = SwarUtil.loadLong(data, i);
            long cr = SwarUtil.applyPattern(word, SwarUtil.CR_PATTERN);
            long lf = SwarUtil.applyPattern(word, SwarUtil.NEWLINE_PATTERN);
            long all = cr | lf;
            if (all != 0) {
                hasBreak = true;
                long prevCr = (cr << 8) | (afterCr ? 0x80L : 0L);
                line += Long.bitCount(cr | (lf & ~prevCr));
                tailStart = i + lastMatchIndex(all) + 1;
            }
            afterCr = cr < 0;
            i += 8;
        }
        while (i < limit) {
            int b = data[i] & 0xFF;
            if (afterCr) {
                afterCr = false;
                if (b == '\n') {
                    tailStart = i + 1;
                    i++;
                    continue;
                }
            }
            if (b == '\n') {
                line++;
                hasBreak = true;
                tailStart = i + 1;
                i++;
            } else if (b == '\r') {
                line++;
                hasBreak = true;
                tailStart = i + 1;
                afterCr = true;
                i++;
            } else {
                i++;
            }
        }

        int finalColumn = hasBreak
                ? 1 + countCodePoints(data, tailStart, limit)
                : column + countCodePoints(data, scanStart, limit);
        return new Position(line, finalColumn, afterCr);
    }

    private static int lastMatchIndex(long hits) {
        return (63 - Long.numberOfLeadingZeros(hits)) >>> 3;
    }

    /** Count UTF-8 code points in a newline-free range (8-byte ASCII fast path). */
    private static int countCodePoints(byte[] data, int i, int end) {
        int count = 0;
        while (i + 8 <= end) {
            long word = SwarUtil.loadLong(data, i);
            if ((word & 0x8080808080808080L) != 0) break;
            count += 8;
            i += 8;
        }
        while (i < end) {
            int b = data[i] & 0xFF;
            if (b < 0x80) {
                count++;
                i++;
            } else {
                int next = Utf8.sequenceEnd(data, i, end);
                if (next > i && next <= end) {
                    count++;
                    i = next;
                } else {
                    count++;
                    i++;
                }
            }
        }
        return count;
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
        if (error instanceof JsonParseException jpe) {
            return new JsonParseException(rebased, line, column, -1L,
                    jpe.reason(), jpe.expected(), jpe);
        }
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
        if (message.startsWith("Expected '\"'")
                || message.startsWith("Expected object key or '}'")) return message.endsWith("'}'") ? "'\"' or '}'" : "'\"'";
        if (message.startsWith("Expected object key")) return "'\"'";
        if (message.startsWith("Unterminated array")) return "']'";
        if (message.startsWith("Unterminated object")) return "'}'";
        if (message.startsWith("Unterminated string")) return "'\"'";
        if (message.startsWith("Unterminated escape")
                || message.startsWith("Invalid escape character")) return "a valid escape character";
        if (message.startsWith("Incomplete unicode escape")
                || message.startsWith("Invalid hex digit")
                || message.startsWith("Invalid \\u escape")
                || message.startsWith("Invalid unicode escape")) return "four hexadecimal digits";
        if (message.startsWith("Unpaired surrogate escape")
                || message.startsWith("Unpaired high surrogate")
                || message.startsWith("Unpaired low surrogate")) return "a paired surrogate escape";
        if (message.startsWith("Invalid escape")) return "a valid escape sequence";
        if (message.startsWith("Invalid literal")) return "a JSON literal";
        if (message.startsWith("Invalid number")
                || message.startsWith("Invalid JSON number")
                || message.startsWith("Leading zero in JSON number")
                || message.startsWith("Incomplete JSON number")
                || message.startsWith("Expected digit after decimal point")
                || message.startsWith("Expected exponent digit")
                || message.startsWith("Number token length")
                || message.startsWith("Number scale")) return "a valid JSON number";
        if (message.startsWith("NaN is not valid JSON")
                || message.startsWith("Infinity is not valid JSON")) return "a valid JSON value";
        if (message.startsWith("Unexpected end of input")
                || message.startsWith("Unexpected token")) return "a JSON value";
        if (message.startsWith("Invalid JSON value")) return "a JSON value";
        if (message.startsWith("Exceeds depth limit")) return "nesting depth within the configured limit";
        if (message.startsWith("String length ")) return "string length within the configured limit";
        if (message.startsWith("Object key length ")) return "object key length within the configured limit";
        if (message.startsWith("Record size ")) return "record size within the configured limit";
        if (message.startsWith("Single-quoted")) return "'\"'";
        if (message.startsWith("Unexpected trailing")
                || message.startsWith("Trailing content")) return "end of input";
        if (message.startsWith("Invalid UTF-8")) return "valid UTF-8";
        if (message.startsWith("NUL byte") || message.startsWith("NUL character")) return "no raw NUL character";
        return null;
    }
}
