package io.hyperfoil.tools.jjq.value;

import java.nio.charset.StandardCharsets;

/**
 * Immutable JSON string value. Supports two internal representations:
 * <ul>
 *   <li><b>Eager</b> (via {@code of(String)}): the Java String is available immediately.</li>
 *   <li><b>Deferred from bytes</b> (via {@code deferredBytes(byte[], ...)}): holds a reference
 *       to the original UTF-8 byte array with start/end offsets.</li>
 * </ul>
 * In deferred mode, the Java String is materialized lazily on first
 * {@link #stringValue()} call. Serialization via {@link #appendToBytes} copies
 * clean source bytes directly (zero-copy) without constructing a {@code String}.
 */
public final class JqString implements JqValue {
    private static final long serialVersionUID = 1L;
    /** Shared singleton for the empty JSON string {@code ""}. */
    public static final JqString EMPTY;
    static {
        EMPTY = new JqString("", null, 0, 0, (byte) 0);
        EMPTY.cleanMemo = 1;
    }
    // Eager: value is set, source is null
    // Deferred: value is null (until materialized), source is byte[]
    private volatile String value;
    private final byte[] source;      // UTF-8 source bytes, or null when eager
    private final int start;          // content start offset (after opening ")
    private final int end;            // content end offset (before closing ")
    private final byte hasEscapes; // bit flags: FLAG_HAS_ESCAPES | FLAG_LONE_REPLACE
    // Memoized output-cleanliness: 0 = unknown, 1 = needs no JSON escaping,
    // 2 = needs escaping. Computed once via needsEscaping on first output of
    // a materialized value, then skips the rescan on every later serialize.
    // Fits existing field padding (object stays 32 bytes). Benign races:
    // idempotent verdicts, worst case a repeated scan.
    private byte cleanMemo;

    /** {@code hasEscapes} bit meaning a backslash escape is present. */
    private static final byte FLAG_HAS_ESCAPES = 1;
    /** {@code hasEscapes} bit: lone surrogate escapes decode as U+FFFD. */
    private static final byte FLAG_LONE_REPLACE = 2;

    private JqString(String value, byte[] source, int start, int end, boolean hasEscapes) {
        this.value = value;
        this.source = source;
        this.start = start;
        this.end = end;
        this.hasEscapes = (byte) (hasEscapes ? FLAG_HAS_ESCAPES : 0);
    }

    private JqString(String value, byte[] source, int start, int end, byte flags) {
        this.value = value;
        this.source = source;
        this.start = start;
        this.end = end;
        this.hasEscapes = flags;
    }

    /** Create an eager JqString with the value already materialized. */
    public static JqString of(String value) {
        if (value != null && value.isEmpty()) return EMPTY;
        return new JqString(value, null, 0, 0, false);
    }

    /**
     * Create a deferred JqString that references a region of a UTF-8 byte array.
     * The Java String is materialized lazily on first access.
     *
     * <p><b>Retention contract:</b> the caller must keep {@code source} reachable
     * (and unmodified over {@code [start, end)}) for as long as the returned
     * {@code JqString} is reachable — typically by holding the parse input
     * buffer alongside the parsed tree. Strings whose range needs processing
     * ({@code hasEscapes}) still decode lazily, but callers that cannot uphold
     * YAML-style escapes (e.g. single-quote doubling) must materialize eagerly
     * instead of passing {@code true}.</p>
     *
     * @param source     source buffer (retained, see contract above)
     * @param start      content start offset (after any opening quote)
     * @param end        content end offset (before any closing quote)
     * @param hasEscapes whether the range contains backslash escapes
     * @return a lazily-decoding string value
     */
    public static JqString deferredBytes(byte[] source, int start, int end, boolean hasEscapes) {
        if (start == end) return EMPTY;
        return new JqString(null, source, start, end, hasEscapes);
    }

    /**
     * Same as {@link #deferredBytes(byte[], int, int, boolean)} but with an
     * explicit lone-surrogate policy: when {@code loneReplace} is set,
     * materialization decodes unpaired surrogate escapes as U+FFFD
     * (ParseOptions.LoneSurrogatePolicy.REPLACE). Stored in a second
     * {@code hasEscapes} bit, so object size is unchanged.
     */
    public static JqString deferredBytes(byte[] source, int start, int end, boolean hasEscapes,
                                         boolean loneReplace) {
        if (start == end) return EMPTY;
        return new JqString(null, source, start, end,
                (byte) ((hasEscapes ? FLAG_HAS_ESCAPES : 0) | (loneReplace ? FLAG_LONE_REPLACE : 0)));
    }

    @Override
    public Type type() { return Type.STRING; }

    @Override
    public String stringValue() {
        String v = value;
        if (v == null) {
            v = materialize();
            value = v;
        }
        return v;
    }

    private String materialize() {
        byte[] bytes = source;
        if (bytes != null) {
            if ((hasEscapes & FLAG_HAS_ESCAPES) != 0) {
                return unescapeJsonBytes(bytes, start, end, (hasEscapes & FLAG_LONE_REPLACE) != 0);
            }
            return new String(bytes, start, end - start, StandardCharsets.UTF_8);
        }
        throw new IllegalStateException("Deferred JqString with no source");
    }

    /** Decode an escape-bearing UTF-8 JSON byte slice directly when eligible, else via String. */
    static String unescapeJsonBytes(byte[] bytes, int start, int end, boolean loneReplace) {
        if (end - start > 4 * SHORT_SCAN_MAX) {
            String decoded = tryUnescapeJsonBytes(bytes, start, end, loneReplace);
            if (decoded != null) return decoded;
        }
        String raw = new String(bytes, start, end - start, StandardCharsets.UTF_8);
        return unescapeJson(raw, 0, raw.length(), loneReplace);
    }

    /** Reuse admitted storage; unsupported input keeps the original byte/String path. */
    private static String tryUnescapeJsonBytes(byte[] bytes, int start, int end, boolean loneReplace) {
        int length = end - start;
        // Conservative byte bounds preserve the UTF-16 tiny/oversized policy
        // without a counting pass or extra storage. Even four bytes per unit
        // cannot put an attempted range on the tiny path.
        if (length <= 4 * SHORT_SCAN_MAX || length > MAX_SCRATCH_CHARS
                || start < 0 || end > bytes.length) return null;
        // Virtual threads avoid per-VT ThreadLocal char[] retention; keep the
        // existing byte/String fallback on VTs.
        if (Thread.currentThread().isVirtual()) return null;
        char[] chars = SCAN_SCRATCH.get();
        if (chars == null || chars.length == 0) return null;
        int pos = start;
        int written = 0;
        int rawUnits = 0;
        while (pos < end) {
            if (written == chars.length) return null;
            int b = bytes[pos++] & 0xFF;
            rawUnits++;
            int code;
            if (b == '\\') {
                if (pos == end) return null;
                rawUnits++;
                switch (bytes[pos++]) {
                    case '"' -> { chars[written++] = '"'; continue; }
                    case '\\' -> { chars[written++] = '\\'; continue; }
                    case '/' -> { chars[written++] = '/'; continue; }
                    case 'b' -> { chars[written++] = '\b'; continue; }
                    case 'f' -> { chars[written++] = '\f'; continue; }
                    case 'n' -> { chars[written++] = '\n'; continue; }
                    case 'r' -> { chars[written++] = '\r'; continue; }
                    case 't' -> { chars[written++] = '\t'; continue; }
                    case 'u' -> {
                        long escape = decodeUnicodeEscape(bytes, pos, end, loneReplace);
                        if (escape < 0) return null;
                        int sourceUnits = (int) (escape >>> 32);
                        pos += sourceUnits;
                        rawUnits += sourceUnits;
                        code = (int) escape;
                    }
                    default -> { return null; }
                }
            } else if (b < 0x80) {
                chars[written++] = (char) b;
                continue;
            } else {
                int from = pos - 1;
                int next = Utf8.sequenceEnd(bytes, from, end);
                if (next < 0) return null;
                code = utf8CodePoint(bytes, from, next);
                rawUnits += Character.charCount(code) - 1;
                pos = next;
            }
            if (code >= 0x10000) {
                if (written + 1 == chars.length) return null;
                chars[written++] = Character.highSurrogate(code);
                chars[written++] = Character.lowSurrogate(code);
            } else {
                chars[written++] = (char) code;
            }
        }
        // A shorter decoded result must not skip the existing raw-size growth
        // contract. Cold admission and all growth stay on the original path.
        return rawUnits <= chars.length ? new String(chars, 0, written) : null;
    }

    /** The sequence bounds have already been checked by Utf8.sequenceEnd. */
    private static int utf8CodePoint(byte[] bytes, int from, int end) {
        int b = bytes[from] & 0xFF;
        return switch (end - from) {
            case 2 -> (b & 0x1F) << 6 | bytes[from + 1] & 0x3F;
            case 3 -> (b & 0x0F) << 12 | (bytes[from + 1] & 0x3F) << 6 | bytes[from + 2] & 0x3F;
            default -> (b & 7) << 18 | (bytes[from + 1] & 0x3F) << 12
                    | (bytes[from + 2] & 0x3F) << 6 | bytes[from + 3] & 0x3F;
        };
    }

    /** High word: source units after 'u'; low word: code point. No per-escape object. */
    private static long decodeUnicodeEscape(byte[] bytes, int pos, int end, boolean loneReplace) {
        int code = asciiHex4(bytes, pos, end);
        if (code < 0) return -1;
        int units = 4;
        if (code >= 0xD800 && code <= 0xDBFF && end - pos >= 6
                && bytes[pos + 4] == '\\' && bytes[pos + 5] == 'u') {
            int low = asciiHex4(bytes, pos + 6, end);
            if (low < 0) return -1;
            if (low >= 0xDC00 && low <= 0xDFFF) {
                code = Character.toCodePoint((char) code, (char) low);
                units = 10;
            }
        }
        if (units == 4 && loneReplace && code >= 0xD800 && code <= 0xDFFF) code = 0xFFFD;
        return (long) units << 32 | code;
    }

    private static int asciiHex4(byte[] bytes, int pos, int end) {
        return HexNibbles.hex4(bytes, pos, end);
    }

    /** Record a cleanliness verdict from an escape run (cold path). */
    private byte memoClean(boolean escaped) {
        byte m = escaped ? (byte) 2 : (byte) 1;
        cleanMemo = m;
        return m;
    }

    /**
     * Process JSON escape sequences in a source range, producing the unescaped Java String.
     * Handles standard JSON escape sequences including unicode escapes.
     */
    static String unescapeJson(String source, int start, int end) {
        return unescapeJson(source, start, end, false);
    }

    /** Policy-aware variant: unpaired surrogate escapes decode as U+FFFD when {@code loneReplace}. */
    static String unescapeJson(String source, int start, int end, boolean loneReplace) {
        int length = end - start;
        if (length == 0) return "";
        if (length <= SHORT_SCAN_MAX || length > MAX_SCRATCH_CHARS
                || Thread.currentThread().isVirtual()) {
            return unescapeJsonFallback(source, start, end, loneReplace);
        }
        char[] chars = SCAN_SCRATCH.get();
        if (chars == null) {
            // Admit only after prior string work on this thread. A one-off
            // decode records a marker, not a potentially large char array.
            SCAN_SCRATCH.set(SCRATCH_SEEN);
            return unescapeJsonFallback(source, start, end, loneReplace);
        }
        if (chars.length < length) {
            int capacity = Math.max(length, Math.min(MAX_SCRATCH_CHARS, chars.length * 2));
            SCAN_SCRATCH.set(chars = new char[capacity]);
        }
        return unescapeJsonChars(source, start, end, loneReplace, chars);
    }

    /** Borrowed storage cannot escape; String copies the decoded result. */
    private static String unescapeJsonChars(String source, int start, int end, boolean loneReplace, char[] chars) {
        source.getChars(start, end, chars, 0);
        int written = 0;
        int pos = start;
        while (pos < end) {
            char c = chars[pos - start];
            if (c == '\\' && pos + 1 < end) {
                pos++;
                char esc = chars[pos - start];
                switch (esc) {
                    case '"', '\\', '/' -> chars[written++] = esc;
                    case 'b' -> chars[written++] = '\b';
                    case 'f' -> chars[written++] = '\f';
                    case 'n' -> chars[written++] = '\n';
                    case 'r' -> chars[written++] = '\r';
                    case 't' -> chars[written++] = '\t';
                    case 'u' -> {
                        // Keep the original parser and offsets for malformed
                        // Unicode, including its exception class and message.
                        int cp = Integer.parseInt(source, pos + 1, pos + 5, 16);
                        boolean paired = false;
                        if (cp >= 0xD800 && cp <= 0xDBFF && pos + 7 < end
                                && chars[pos + 5 - start] == '\\'
                                && chars[pos + 6 - start] == 'u') {
                            int low = Integer.parseInt(source, pos + 7, pos + 11, 16);
                            paired = low >= 0xDC00 && low <= 0xDFFF;
                            if (paired) {
                                chars[written++] = (char) cp;
                                chars[written++] = (char) low;
                                pos += 10;
                            }
                        }
                        if (!paired) {
                            if (cp >= 0xD800 && cp <= 0xDFFF && loneReplace) cp = 0xFFFD;
                            chars[written++] = (char) cp;
                            pos += 4;
                        }
                    }
                    default -> chars[written++] = esc;
                }
            } else {
                chars[written++] = c;
            }
            pos++;
        }
        return new String(chars, 0, written);
    }

    /** Original decoder for tiny, one-off, and oversized strings. */
    private static String unescapeJsonFallback(String source, int start, int end, boolean loneReplace) {
        var sb = new StringBuilder(end - start);
        int pos = start;
        while (pos < end) {
            char c = source.charAt(pos);
            if (c == '\\' && pos + 1 < end) {
                pos++;
                char esc = source.charAt(pos);
                switch (esc) {
                    case '"', '\\', '/' -> sb.append(esc);
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        int cp = Integer.parseInt(source, pos + 1, pos + 5, 16);
                        boolean paired = false;
                        if (cp >= 0xD800 && cp <= 0xDBFF && pos + 7 < end
                                && source.charAt(pos + 5) == '\\'
                                && source.charAt(pos + 6) == 'u') {
                            int low = Integer.parseInt(source, pos + 7, pos + 11, 16);
                            paired = low >= 0xDC00 && low <= 0xDFFF;
                            if (paired) {
                                sb.append((char) cp);
                                sb.append((char) low);
                                pos += 10; // consume both escapes
                            }
                        }
                        if (!paired) {
                            if (cp >= 0xD800 && cp <= 0xDFFF && loneReplace) cp = 0xFFFD;
                            sb.append((char) cp);
                            pos += 4;
                        }
                    }
                    default -> sb.append(esc);
                }
            } else {
                sb.append(c);
            }
            pos++;
        }
        return sb.toString();
    }

    /**
     * Append the JSON-escaped form of a string to the given StringBuilder.
     * Does not include surrounding quotes.
     * <p>
     * Uses a fast path: scans for characters that need escaping and appends
     * clean segments in bulk via {@code sb.append(s, start, end)}, only
     * falling back to per-character handling at escape points.
     *
     * @return true when any escape sequence was emitted (lets callers fuse
     *         the cleanliness memo into the escape run instead of
     *         pre-scanning with a pollution-exposed charAt loop)
     */
    /**
     * Escape a string for JSON output, appending the result to the StringBuilder.
     * Characters below 0x20, {@code "}, and {@code \} are escaped.
     */
    public static boolean escapeJson(String s, StringBuilder sb) {
        final int len = s.length();
        int start = 0; // start of current clean segment
        boolean escaped = false;
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c >= 0x20 && c != '"' && c != '\\') continue; // common case: no escaping needed
            escaped = true;
            // Flush the clean segment before this character
            if (i > start) sb.append(s, start, i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    // Control character below 0x20
                    sb.append("\\u00");
                    sb.append(Character.forDigit((c >> 4) & 0xF, 16));
                    sb.append(Character.forDigit(c & 0xF, 16));
                }
            }
            start = i + 1;
        }
        // Flush remaining clean segment
        if (start < len) sb.append(s, start, len);
        return escaped;
    }

    /** Uppercase hex digits for {@code \\uXXXX} escapes. */
    private static final char[] HEX_DIGITS = "0123456789ABCDEF".toCharArray();

    /**
     * Escape a string with an explicit policy.
     *
     * @param s      the string content (without surrounding quotes)
     * @param sb     the buffer to append the escaped content to
     * @param policy {@code STANDARD} behaves exactly like {@link #escapeJson(String, StringBuilder)};
     *               {@code STRICT} additionally emits every other
     *               {@link Character#isISOControl} character (DEL, C1) plus
     *               U+2028–U+202E and U+2066–U+2069 as uppercase
     *               {@code \\uXXXX}, keeping short escapes ({@code \n} etc.).
     *               Lone surrogates and supplementary characters pass through
     *               in both policies.
     */
    public static void escapeJson(String s, StringBuilder sb, PrettyPrintOptions.Escaping policy) {
        if (policy == PrettyPrintOptions.Escaping.STANDARD) {
            escapeJson(s, sb);
            return;
        }
        final int len = s.length();
        int start = 0; // start of current clean segment
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (!needsStrictEscape(c)) continue; // common case: no escaping needed
            // Flush the clean segment before this character
            if (i > start) sb.append(s, start, i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    sb.append("\\u");
                    sb.append(HEX_DIGITS[(c >> 12) & 0xF]);
                    sb.append(HEX_DIGITS[(c >> 8) & 0xF]);
                    sb.append(HEX_DIGITS[(c >> 4) & 0xF]);
                    sb.append(HEX_DIGITS[c & 0xF]);
                }
            }
            start = i + 1;
        }
        // Flush remaining clean segment
        if (start < len) sb.append(s, start, len);
    }

    /** True when {@code STRICT} escaping must escape the character. */
    private static boolean needsStrictEscape(char c) {
        if (c == '"' || c == '\\') return true;
        if (Character.isISOControl(c)) return true;
        if (c >= 0x2028 && c <= 0x202E) return true;
        return c >= 0x2066 && c <= 0x2069;
    }

    /**
     * Format a string for jq error messages: uses JSON-style escaping for
     * control characters, matching jq's error message convention.
     */
    public static String formatForError(String s) {
        var sb = new StringBuilder();
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append("\\u00");
                        sb.append(Character.forDigit((c >> 4) & 0xF, 16));
                        sb.append(Character.forDigit(c & 0xF, 16));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    @Override
    public String toJsonString() {
        String v = value;
        if (v != null && !needsEscaping(v)) {
            return "\"" + v + "\"";
        }
        return JqValues.serialize(this);
    }

    /**
     * Length at or below which scans use a plain charAt loop: pollution
     * damage on a short scan is bounded to a few ns, below any copy-first
     * fixed cost (ThreadLocal lookup plus getChars call). Measured
     * crossover on Temurin (JqEscapeBenchmark clean/primed A/B).
     */
    private static final int SHORT_SCAN_MAX = 64;

    /** Chunk size for the immune scan tier: bounds wasted copy on early exit. */
    private static final int SCAN_CHUNK = 256;

    private static final int MAX_SCRATCH_CHARS = 8192;
    private static final char[] SCRATCH_SEEN = new char[0];

    /**
     * Shared scan/decode scratch. Scans need one 256-char chunk. Repeated
     * eligible decodes grow storage geometrically, capped at 8K chars.
     * Tiny decoding never consults this pool; first eligible decoding
     * records only SCRATCH_SEEN. No eager per-thread char allocation.
     */
    private static final ThreadLocal<char[]> SCAN_SCRATCH = new ThreadLocal<>();

    /** Bounded striped pool for virtual-thread scan chunks (never pins per-VT ThreadLocal). */
    private static final HybridPool<char[]> VIRTUAL_SCAN_SCRATCH =
            new HybridPool<>(() -> new char[SCAN_CHUNK], a -> a.length == SCAN_CHUNK);

    private static char[] scanScratch() {
        char[] scratch = SCAN_SCRATCH.get();
        if (scratch == null || scratch.length < SCAN_CHUNK) {
            SCAN_SCRATCH.set(scratch = new char[SCAN_CHUNK]);
        }
        return scratch;
    }

    /**
     * Check if a string contains any characters that require JSON escaping.
     * Short strings scan inline; longer ones scan windowed {@code getChars}
     * chunks, immune to process-wide charAt profile pollution (paper
     * "Escaping JSON one lane at a time").
     */
    public static boolean needsEscaping(String s) {
        final int len = s.length();
        if (len <= SHORT_SCAN_MAX) {
            for (int i = 0; i < len; i++) {
                char c = s.charAt(i);
                if (c < 0x20 || c == '"' || c == '\\') return true;
            }
            return false;
        }
        boolean virtual = Thread.currentThread().isVirtual();
        char[] scratch = virtual ? VIRTUAL_SCAN_SCRATCH.acquire() : scanScratch();
        try {
            int off = 0;
            while (off < len) {
                int wEnd = Math.min(off + SCAN_CHUNK, len);
                s.getChars(off, wEnd, scratch, 0);
                for (int i = 0; i < wEnd - off; i++) {
                    char c = scratch[i];
                    if (c < 0x20 || c == '"' || c == '\\') return true;
                }
                off = wEnd;
            }
            return false;
        } finally {
            if (virtual) {
                VIRTUAL_SCAN_SCRATCH.release(scratch);
            }
        }
    }

    /**
     * Escape a string for embedding in a JSON string literal.
     * Convenience method for benchmark setup — returns the escaped content
     * without surrounding quotes.
     */
    public static String escapeForBenchmark(String s) {
        if (!needsEscaping(s)) return s;
        StringBuilder sb = new StringBuilder(s.length() + 16);
        escapeJson(s, sb);
        return sb.toString();
    }

    @Override
    public void appendTo(StringBuilder sb) {
        sb.append('"');
        String v = value;
        if (v != null) {
            // Materialized (eager or already accessed deferred): skip the
            // rescan when a previous output proved the value clean.
            // Otherwise the escape run below reports the verdict and fuses
            // it into the memo — no separate pre-scan.
            byte m = cleanMemo;
            if (m == 1) sb.append(v);
            else if (m == 2) escapeJson(v, sb);
            else memoClean(escapeJson(v, sb));
        } else if (source != null) {
            if ((hasEscapes & FLAG_HAS_ESCAPES) == 0) {
                // Deferred from bytes, no escapes -- materialize once, then append
                sb.append(stringValue());
            } else {
                // Deferred with escapes -- must materialize first, then re-escape
                // (cannot write source directly since re-escaping may differ, e.g. \/ -> /)
                escapeJson(stringValue(), sb);
            }
        }
        sb.append('"');
    }

    @Override
    public void appendTo(CharOutput out) {
        out.append('"');
        String v = value;
        if (v != null) {
            byte memo = cleanMemo;
            if (memo == 1) out.append(v);
            else if (memo == 2) out.escapeJson(v);
            else memoClean(out.escapeJson(v));
        } else if (source != null) {
            if ((hasEscapes & FLAG_HAS_ESCAPES) == 0) out.append(stringValue());
            else out.escapeJson(stringValue());
        }
        out.append('"');
    }

    /**
     * Append the unescaped UTF-8 string content (without surrounding JSON
     * quotes) to {@code out}. Deferred clean byte slices are validated and
     * copied directly without materializing a Java String; escaped, eager, or
     * invalid-UTF-8 strings materialize and encode through {@link #stringValue()}.
     */
    public void appendRawToBytes(BytOutput out) {
        String v = value;
        if (v != null) {
            out.writeUTF8(v);
            return;
        }
        byte[] src = source;
        if (src != null && (hasEscapes & FLAG_HAS_ESCAPES) == 0) {
            int len = end - start;
            if (len == 0) return;
            if (Utf8.validate(src, start, len) < 0) {
                out.writeBytes(src, start, len);
                return;
            }
        }
        out.writeUTF8(stringValue());
    }

    @Override
    public void appendToBytes(BytOutput out) {
        out.writeByte('"');
        String v = value;
        if (v != null) {
            // Materialized — encode directly when a previous output proved
            // the value clean, else escape (same memo as appendTo).
            // Otherwise the escape run below reports the verdict and fuses
            // it into the memo — no separate pre-scan.
            byte m = cleanMemo;
            if (m == 1) out.writeUTF8(v);
            else if (m == 2) out.escapeJsonToBytes(v);
            else memoClean(out.escapeJsonToBytes(v));
        } else if (source != null) {
            if ((hasEscapes & FLAG_HAS_ESCAPES) == 0) {
                // Deferred from bytes, no escapes — ZERO-COPY: raw byte copy
                // Source bytes are already valid UTF-8 JSON content (no escape sequences).
                // This is the key optimization: for the parse→query→serialize round-trip,
                // most strings are never touched by jq filters, so their original bytes
                // can be copied directly to the output without ever constructing a Java String.
                out.writeBytes(source, start, end - start);
            } else {
                // Deferred with escapes — materialize first, then re-escape to bytes
                out.escapeJsonToBytes(stringValue());
            }
        }
        out.writeByte('"');
    }

    /**
     * O(1) allocation-free estimate of this string's serialized JSON byte length
     * (including quotes) for serialization buffer pre-sizing (issue #331).
     */
    int estimatedSerializedBytes() {
        String v = value;
        if (v != null) {
            return v.length() + 2;
        }
        return source != null ? (end - start) + 2 : 2;
    }

    @Override
    public String toString() { return toJsonString(); }

    @Override
    public boolean equals(Object o) {
        return o instanceof JqString s && stringValue().equals(s.stringValue());
    }

    @Override
    public int hashCode() { return stringValue().hashCode(); }

    /**
     * Serialization proxy: materializes the deferred string before serialization.
     * This avoids serializing the entire source buffer (e.g., a 14MB JSON input)
     * for each deferred JqString — only the materialized String is written.
     */
    private Object writeReplace() {
        return new SerializedForm(stringValue());
    }

    private static class SerializedForm implements java.io.Serializable {
        private static final long serialVersionUID = 1L;
        private final String value;
        SerializedForm(String v) { this.value = v; }
        private Object readResolve() { return JqString.of(value); }
    }
}
