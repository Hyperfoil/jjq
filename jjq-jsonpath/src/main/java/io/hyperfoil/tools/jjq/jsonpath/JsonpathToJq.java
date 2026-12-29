package io.hyperfoil.tools.jjq.jsonpath;

import io.hyperfoil.tools.jjq.JqProgram;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Converts PostgreSQL SQL/JSON path expressions to jq expressions.
 *
 * <p>Supports both <b>strict</b> and <b>lax</b> modes:</p>
 * <ul>
 *   <li><b>Strict</b>: direct translation — {@code $.a.b.c} → {@code .a.b.c}.
 *       Fails when a dot-access encounters an array (matches jq semantics).</li>
 *   <li><b>Lax</b> (PostgreSQL default): auto-unwraps arrays at intermediate
 *       dot-access segments. {@code $.a.b.c} → conditional unwrap at each level,
 *       so it works regardless of whether intermediate values are arrays or objects.</li>
 * </ul>
 *
 * <p>Usage:</p>
 * <pre>{@code
 * // Convert to jq string
 * String jq = JsonpathToJq.convert("$.results[*] ?(@.name == \"x\")");
 * // ".results[]? | select(.name == \"x\")"
 *
 * // Convert and compile (validated at conversion time)
 * JqProgram program = JsonpathToJq.compile("$.a.b.c", Mode.LAX);
 * JqValue result = program.apply(data);
 * }</pre>
 */
public final class JsonpathToJq {

    /** SQL/JSON path evaluation mode. */
    public enum Mode {
        /** Direct translation — dot-access on arrays fails (matches jq semantics). */
        STRICT,
        /** PostgreSQL default — auto-unwraps arrays at intermediate dot-access segments. */
        LAX
    }

    private JsonpathToJq() {}

    /**
     * Reject absurdly nested paths before translation: each dot or bracket
     * level becomes jq nesting that the compiler walks recursively. Counts
     * dots outside brackets/quotes plus maximum bracket depth; anything at
     * or past the cap fails clean instead of overflowing the stack.
     */
    private static void rejectDeepPaths(String trimmed) {
        int dots = 0;
        int depth = 0;
        int maxDepth = 0;
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (inSingle) {
                if (c == '\'') inSingle = false;
            } else if (inDouble) {
                if (c == '\\' && i + 1 < trimmed.length()) {
                    i++; // skip escaped character inside double-quoted string
                } else if (c == '"') {
                    inDouble = false;
                }
            } else if (c == '\'') {
                inSingle = true;
            } else if (c == '"') {
                inDouble = true;
            } else if (c == '[' || c == '(') {
                depth++;
                if (depth > maxDepth) maxDepth = depth;
            } else if (c == ']' || c == ')') {
                if (depth > 0) depth--;
            } else if (c == '.') {
                // Counted at any bracket depth: dots inside filters and
                // arguments nest the generated expression just the same.
                dots++;
            }
        }
        if (dots + maxDepth >= MAX_PATH_DEPTH) {
            throw new IllegalArgumentException(
                    "JSON path nesting past " + MAX_PATH_DEPTH + " is not supported");
        }
    }

    /**
     * Convert a SQL/JSON path expression to jq using lax mode (PostgreSQL default).
     *
     * @param jsonpath the SQL/JSON path expression (e.g., {@code $.a.b.c})
     * @return the equivalent jq expression
     */
    public static String convert(String jsonpath) {
        return convert(jsonpath, Mode.LAX);
    }

    /**
     * Maximum path nesting accepted for conversion. Deeper paths would
     * generate jq nesting that overflows the compiler's stack
     * (StackOverflowError, unrecoverable); 250 is 50x past the deepest
     * path in the PostgreSQL regression corpus.
     */
    private static final int MAX_PATH_DEPTH = 250;

    /**
     * Convert a SQL/JSON path expression to jq using the tokenizing parser.
     * This is the new implementation that replaces the string-replacement approach.
     *
     * @param jsonpath the SQL/JSON path expression
     * @param mode strict or lax evaluation mode
     * @return the equivalent jq expression
     * @throws IllegalArgumentException on pathological nesting or invalid input
     */
    public static String convertTokenized(String jsonpath, Mode mode) {
        if (jsonpath == null || jsonpath.isEmpty()) return ".";
        String trimmed = jsonpath.trim();
        if (trimmed.isEmpty()) return ".";
        rejectDeepPaths(trimmed);

        // Detect mode from expression prefix
        if (trimmed.startsWith("strict ")) {
            mode = Mode.STRICT;
            trimmed = trimmed.substring(7).trim();
        } else if (trimmed.startsWith("lax ")) {
            mode = Mode.LAX;
            trimmed = trimmed.substring(4).trim();
        }

        var tokens = new JsonpathLexer(trimmed).tokenize();
        return new JsonpathTranslator(tokens, mode).translate();
    }

    /**
     * Convert a SQL/JSON path expression to jq with the specified mode.
     * Delegates to the tokenizing parser (issue #72).
     *
     * @param jsonpath the SQL/JSON path expression
     * @param mode strict or lax evaluation mode
     * @return the equivalent jq expression
     */
    public static String convert(String jsonpath, Mode mode) {
        // Delegate to tokenizing parser (issue #72)
        return convertTokenized(jsonpath, mode);
    }

    /**
     * Names of {@code $variables} referenced by a path expression, in first-use
     * order. The jq translation carries the same names, so callers bind them
     * through {@code Environment#setVariable} before applying the program.
     * Quoted literals never contribute names (the lexer does not emit
     * variables inside strings); a bare {@code $} root is not a variable.
     *
     * @param jsonpath the SQL/JSON path expression
     * @return referenced variable names, possibly empty
     * @throws IllegalArgumentException on pathological nesting or invalid input
     */
    public static java.util.Set<String> variablesUsed(String jsonpath) {
        String trimmed = jsonpath == null ? "" : jsonpath.trim();
        // Same mode-prefix strip as convertTokenized: a leading keyword is
        // not part of the path.
        if (trimmed.startsWith("strict ")) trimmed = trimmed.substring(7).trim();
        else if (trimmed.startsWith("lax ")) trimmed = trimmed.substring(4).trim();
        var names = new java.util.LinkedHashSet<String>();
        for (var token : new JsonpathLexer(trimmed).tokenize()) {
            if (token.is(JsonpathTokenType.NAMED_VARIABLE)) names.add(token.value());
        }
        return java.util.Set.copyOf(names);
    }

    /**
     * Convert a SQL/JSON path to jq and wrap in {@code [...]} to collect all
     * matches into an array — equivalent to PostgreSQL's {@code jsonb_path_query_array()}.
     * Uses lax mode (PostgreSQL default).
     *
     * @param jsonpath the SQL/JSON path expression
     * @return jq expression that produces an array of all matches
     */
    public static String convertArray(String jsonpath) {
        return convertArray(jsonpath, Mode.LAX);
    }

    /**
     * Convert a SQL/JSON path to jq and wrap in {@code [...]} to collect all
     * matches into an array — equivalent to PostgreSQL's {@code jsonb_path_query_array()}.
     *
     * @param jsonpath the SQL/JSON path expression
     * @param mode strict or lax evaluation mode
     * @return jq expression that produces an array of all matches
     */
    public static String convertArray(String jsonpath, Mode mode) {
        String jq = convert(jsonpath, mode);
        if (jq.contains("[]?")) {
            // Has iterators — [...] naturally produces [] when no matches
            return "[" + jq + "]";
        } else {
            // Scalar path — omit null (missing paths) while preserving false,
            // unlike `// empty` which drops both null and false (issue #366).
            return "[" + jq + " | select(. != null)]";
        }
    }

    /**
     * Convert a SQL/JSON path to jq and compile to a validated {@link JqProgram}.
     * Invalid conversions are caught at conversion time rather than at evaluation time.
     * Uses lax mode (PostgreSQL default).
     *
     * @param jsonpath the SQL/JSON path expression
     * @return a compiled jq program ready for execution
     * @throws IllegalArgumentException if the converted jq expression is invalid
     */
    public static JqProgram compile(String jsonpath) {
        return compile(jsonpath, Mode.LAX);
    }

    /**
     * Convert a SQL/JSON path to jq and compile to a validated {@link JqProgram}.
     *
     * @param jsonpath the SQL/JSON path expression
     * @param mode strict or lax evaluation mode
     * @return a compiled jq program ready for execution
     * @throws IllegalArgumentException if the converted jq expression is invalid
     */
    public static JqProgram compile(String jsonpath, Mode mode) {
        String jq = convert(jsonpath, mode);
        try {
            return JqProgram.compile(jq);
        } catch (Exception e) {
            throw new IllegalArgumentException(
                    "Cannot compile jsonpath '" + jsonpath + "' (converted to jq: '" + jq + "'): " + e.getMessage(), e);
        }
    }

    /**
     * Apply lax auto-wrapping for bracket access on scalars.
     * PostgreSQL lax mode auto-wraps non-array values in a single-element array
     * before applying bracket access. For example:
     * <ul>
     *   <li>{@code lax $[0]} on scalar {@code 1} → wraps as {@code [1]}, then {@code [0]} → {@code 1}</li>
     *   <li>{@code lax $[*]} on scalar {@code 1} → wraps as {@code [1]}, then {@code [*]} → {@code 1}</li>
     * </ul>
     */
    /** Package-private for use by {@link JsonpathTranslator}. */
    static String applyLaxAutoWrapStatic(String jq) {
        return applyLaxAutoWrap(jq);
    }

    /** Package-private for use by {@link JsonpathTranslator}. */
    static String applyLaxErrorSuppressionStatic(String jq) {
        return applyLaxErrorSuppression(jq);
    }

    private static String applyLaxAutoWrap(String jq) {
        // Handle root-level bracket access: .[N], .[N,M], .[N:M], .[]?
        // These need auto-wrapping when the input is not an array.
        if (jq.startsWith(".[]?")) {
            // $[*] on scalar → return the scalar itself (auto-wrap + iterate = identity)
            String rest = jq.substring(4); // everything after .[]?
            if (rest.isEmpty()) {
                jq = "(if type == \"array\" then .[]? else . end)";
            } else {
                // rest may start with . (field access) or | (pipe) — connect properly
                String elseExpr = rest.startsWith(".") ? rest : "." + rest;
                jq = "(if type == \"array\" then .[]?" + rest + " else " + elseExpr + " end)";
            }
        } else if (jq.startsWith(".[") && !isQuotedKeyBracket(jq, 1)) {
            // .[0], .[0,1], .[0:11] — numeric/slice array subscript (not quoted key .["k"],
            // issue #362); find the closing bracket and auto-wrap non-array roots.
            int closeBracket = findClosingBracket(jq, 1);
            if (closeBracket > 0) {
                String bracketExpr = jq.substring(1, closeBracket + 1); // [N] or [N:M] or [N,M]
                String rest = jq.substring(closeBracket + 1);
                // Optional ? after bracket
                if (rest.startsWith("?")) rest = rest.substring(1);
                jq = "(if type == \"array\" then ." + bracketExpr + rest + " else [.]" + bracketExpr + rest + " end)";
            }
        }
        return jq;
    }

    /**
     * True when {@code s.charAt(openBracketPos)} is {@code '['} starting a
     * quoted object-key lookup such as {@code ["key"]}, as opposed to an array
     * subscript ({@code [0]}, {@code [-1]}, {@code [0:3]}, {@code []}).
     */
    private static boolean isQuotedKeyBracket(String s, int openBracketPos) {
        if (openBracketPos < 0 || openBracketPos >= s.length() || s.charAt(openBracketPos) != '[') {
            return false;
        }
        int j = openBracketPos + 1;
        while (j < s.length() && Character.isWhitespace(s.charAt(j))) {
            j++;
        }
        return j < s.length() && s.charAt(j) == '"';
    }

    /** Find the closing bracket matching the one at position {@code openPos}. */
    private static int findClosingBracket(String s, int openPos) {
        int depth = 0;
        boolean inQuotes = false;
        for (int i = openPos; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inQuotes) {
                if (c == '\\' && i + 1 < s.length()) {
                    i++;
                } else if (c == '"') {
                    inQuotes = false;
                }
            } else if (c == '"') {
                inQuotes = true;
            } else if (c == '[') {
                depth++;
            } else if (c == ']') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    /**
     * Apply lax error suppression. PostgreSQL lax mode silently produces empty results
     * for type mismatches (e.g., .field on a number, [0] on a scalar).
     * <p>
     * Uses jq's {@code ?} (optional/try) operator on individual field access and bracket
     * operations to suppress errors per-element rather than wrapping the entire expression
     * in try-catch (which would discard successful results from multi-output expressions
     * when any single element fails).
     */
    private static String applyLaxErrorSuppression(String jq) {
        // Add ? to .field access that doesn't already have it
        // Matches .identifier NOT followed by ? or ( or [
        // Uses word boundary: letter/digit/underscore after the dot
        StringBuilder sb = new StringBuilder();
        int i = 0;
        boolean inQuote = false;
        boolean inParens = false;
        int parenDepth = 0;
        while (i < jq.length()) {
            char c = jq.charAt(i);
            if (c == '"') {
                inQuote = !inQuote;
                sb.append(c);
                i++;
            } else if (inQuote) {
                if (c == '\\' && i + 1 < jq.length()) {
                    sb.append(c);
                    sb.append(jq.charAt(i + 1));
                    i += 2;
                } else {
                    sb.append(c);
                    i++;
                }
            } else if (c == '(' ) {
                parenDepth++;
                sb.append(c);
                i++;
            } else if (c == ')') {
                parenDepth--;
                sb.append(c);
                i++;
            } else if (c == '.' && i + 1 < jq.length() && isQuotedKeyBracket(jq, i + 1)) {
                // .["key"] — quoted object key access; suppress errors like .field? (issue #362)
                int close = findClosingBracket(jq, i + 1);
                if (close > i + 1) {
                    sb.append(jq, i, close + 1);
                    i = close + 1;
                    if (i < jq.length() && jq.charAt(i) == '?') {
                        sb.append('?');
                        i++;
                    } else {
                        sb.append('?');
                    }
                } else {
                    sb.append(c);
                    i++;
                }
            } else if (c == '.' && i + 1 < jq.length()
                    && (Character.isLetter(jq.charAt(i + 1)) || jq.charAt(i + 1) == '_')) {
                // .field — find the end of the bare jq identifier (never includes '-')
                int start = i;
                i++; // skip the dot
                while (i < jq.length() && (Character.isLetterOrDigit(jq.charAt(i)) || jq.charAt(i) == '_')) {
                    i++;
                }
                String fieldAccess = jq.substring(start, i);
                sb.append(fieldAccess);
                // Add ? if not already present and not inside if/then/else/end keywords
                if (i < jq.length() && jq.charAt(i) == '?') {
                    sb.append('?');
                    i++; // skip existing ?
                } else if (!fieldAccess.equals(".end") && !fieldAccess.equals(".else")
                        && !fieldAccess.equals(".then") && !fieldAccess.equals(".if")) {
                    sb.append('?');
                }
            } else {
                sb.append(c);
                i++;
            }
        }
        return sb.toString();
    }

    // ========================================================================
    //  Lax mode: automatic array unwrapping at dot-access segments
    // ========================================================================

    /**
     * Convert key chains (sequences of 2+ dot-access segments) to lax-mode
     * jq that conditionally unwraps arrays at each intermediate segment.
     * <p>
     * {@code .a.b.c} becomes:
     * {@code if (.a | type) == "array" then .a[] else .a end | if (.b | type) == "array" then .b[] else .b end | .c}
     */
    static String convertToLaxChains(String input) {
        if (input == null || input.isEmpty()) return input;
        List<Range> ranges = findKeyChains(input);
        if (ranges.isEmpty()) return input;

        StringBuilder sb = new StringBuilder();
        int prevIdx = 0;
        int parenDepth = 0;
        boolean inQuote = false;
        char quoteChar = ' ';
        for (Range r : ranges) {
            if (r.start > prevIdx) {
                for (int i = prevIdx; i < r.start; i++) {
                    char c = input.charAt(i);
                    if (inQuote) {
                        if (c == '\\' && i + 1 < r.start) {
                            i++;
                        } else if (c == quoteChar) {
                            inQuote = false;
                        }
                    } else if (c == '"' || c == '\'') {
                        inQuote = true;
                        quoteChar = c;
                    } else if (c == '(') {
                        parenDepth++;
                    } else if (c == ')') {
                        if (parenDepth > 0) parenDepth--;
                    }
                }
                sb.append(input, prevIdx, r.start);
            }
            List<String> keys = splitNotInQuotes(input.substring(r.start, r.end), ".");
            // Insert a pipe separator only when following a pipeline stage terminator
            // (e.g. `[]?.a.b`, `[0].a.b`, `select(...).a.b`), never after expression
            // operators/keywords like `and`, `or`, `==`, or `try`.
            char prevNonSpace = 0;
            if (!sb.isEmpty()) {
                int lastNonSpace = sb.length() - 1;
                while (lastNonSpace >= 0 && sb.charAt(lastNonSpace) == ' ') lastNonSpace--;
                if (lastNonSpace >= 0) {
                    prevNonSpace = sb.charAt(lastNonSpace);
                }
            }
            boolean afterStage = prevNonSpace == ']' || prevNonSpace == '?' || prevNonSpace == ')';
            if (afterStage) {
                if (sb.charAt(sb.length() - 1) != ' ') sb.append(' ');
                sb.append("| ");
            }
            // Parenthesize lax chains inside parenthesized expressions (e.g. select(...))
            // or after operators/keywords so the chain's internal `|` cannot bind looser
            // than surrounding `and`, `or`, `==`, or `//` (issue #361).
            boolean wrapParens = !afterStage && (parenDepth > 0
                    || (prevNonSpace != 0 && prevNonSpace != '|' && prevNonSpace != '('));
            if (wrapParens) {
                sb.append('(');
            }
            // All keys except the last get conditional unwrapping
            for (int idx = 0; idx < keys.size() - 1; idx++) {
                String key = keys.get(idx);
                sb.append("if (.").append(key).append(" | type) == \"array\" then .").append(key)
                        .append("[] else .").append(key).append(" end | ");
            }
            sb.append(".").append(keys.get(keys.size() - 1));
            if (wrapParens) {
                sb.append(')');
            }
            prevIdx = r.end;
        }
        if (prevIdx < input.length()) {
            sb.append(input, prevIdx, input.length());
        }
        return sb.toString();
    }

    /**
     * Find sequences of 2+ dot-access segments in the expression.
     * A "key chain" is a contiguous sequence like {@code .a.b.c} (3 segments).
     * Handles quoted keys (e.g., {@code ."special.key".value}).
     */
    static List<Range> findKeyChains(String input) {
        return findKeyChains(input, 0);
    }

    static List<Range> findKeyChains(String input, int start) {
        if (input == null || start >= input.length()) return Collections.emptyList();
        start = Math.max(0, start);

        List<Range> result = new ArrayList<>();
        boolean inQuote = false;
        boolean inChain = false;
        int keyCount = 0;
        int chainStart = -1;
        char quoteChar = ' ';

        for (int i = start; i < input.length(); i++) {
            char c = input.charAt(i);
            if (inQuote) {
                if (c == '\\' && i + 1 < input.length()) {
                    i++;
                } else if (quoteChar == c) {
                    inQuote = false;
                }
            } else {
                if (c == '"' || c == '\'') {
                    inQuote = true;
                    quoteChar = c;
                } else if (c == '.') {
                    if (i + 1 < input.length() && input.charAt(i + 1) == '[') {
                        if (isQuotedKeyBracket(input, i + 1)) {
                            int close = findClosingBracket(input, i + 1);
                            if (close > i + 1) {
                                if (!inChain) {
                                    chainStart = i;
                                    inChain = true;
                                    keyCount = 1;
                                } else {
                                    keyCount++;
                                }
                                i = close;
                                continue;
                            }
                        }
                        // Non-quoted bracket access (.[0], .[]?, .[0:2]) is an array
                        // subscript, not a key segment — close any preceding chain.
                        if (inChain) {
                            if (keyCount > 1) {
                                result.add(new Range(chainStart, i));
                            }
                            inChain = false;
                            keyCount = 0;
                        }
                    } else if (!inChain) {
                        chainStart = i;
                        inChain = true;
                        keyCount = 1;
                    } else {
                        keyCount++;
                    }
                } else if (" \t|?[=!><()+*/%,]".indexOf(c) >= 0) {
                    if (inChain) {
                        if (keyCount > 1) {
                            result.add(new Range(chainStart, i));
                        }
                        inChain = false;
                        keyCount = 0;
                    }
                }
            }
        }
        if (inChain && keyCount > 1) {
            result.add(new Range(chainStart, input.length()));
        }
        return result;
    }

    /**
     * Split a string at the given delimiter, respecting quoted segments.
     */
    static List<String> splitNotInQuotes(String input, String split) {
        boolean inQuote = false;
        char quoteChar = ' ';
        List<String> result = new ArrayList<>();
        int startIdx = 0;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (inQuote) {
                if (c == '\\' && i + 1 < input.length()) {
                    i++;
                } else if (quoteChar == c) {
                    inQuote = false;
                }
            } else {
                if (c == '"' || c == '\'') {
                    inQuote = true;
                    quoteChar = c;
                } else if (input.startsWith(split, i)) {
                    if (startIdx > 0) {
                        result.add(input.substring(startIdx, i));
                    }
                    i += split.length() - 1;
                    startIdx = i + 1;
                }
            }
        }
        if (startIdx > 0 && startIdx < input.length()) {
            result.add(input.substring(startIdx));
        }
        return result;
    }

    // ========================================================================
    //  Helpers
    // ========================================================================

    /**
     * Replace occurrences of target with replacement only when outside quoted strings.
     */
    static String replaceOutsideQuotes(String input, String target, String replacement) {
        StringBuilder result = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < input.length(); i++) {
            if (input.charAt(i) == '"' && (i == 0 || input.charAt(i - 1) != '\\')) {
                inQuotes = !inQuotes;
                result.append(input.charAt(i));
            } else if (!inQuotes && input.startsWith(target, i)) {
                result.append(replacement);
                i += target.length() - 1;
            } else {
                result.append(input.charAt(i));
            }
        }
        return result.toString();
    }

    /** A range [start, end) in a string. */
    record Range(int start, int end) {}

}
