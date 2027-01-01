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
    private final byte hasEscapes; // bit flags: FLAG_HAS_ESCAPES | FLAG_LONE_REPLACE | FLAG_CANONICAL_ESCAPES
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
    /**
     * {@code hasEscapes} bit: source bytes are proven valid UTF-8, free of raw
     * {@code < 0x20} control bytes, and contain only canonical single-char JSON
     * escapes ({@code \" \\ \b \f \n \r \t}), so JSON serialization may copy
     * {@code source[start..end)} verbatim without decode/re-escape (issue #378 #4).
     */
    private static final byte FLAG_CANONICAL_ESCAPES = 4;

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

    /**
     * Deferred byte-backed string whose escape sequences were already verified
     * canonical ({@code \" \\ \b \f \n \r \t}), valid UTF-8, and free of raw
     * {@code < 0x20} control bytes during tape parsing (issue #378 #4).
     */
    static JqString deferredCanonicalEscapedBytes(byte[] source, int start, int end, boolean loneReplace) {
        if (start == end) return EMPTY;
        return new JqString(null, source, start, end,
                (byte) (FLAG_HAS_ESCAPES | FLAG_CANONICAL_ESCAPES | (loneReplace ? FLAG_LONE_REPLACE : 0)));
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

    /**
     * Returns true if this string starts with {@code prefix}, checking clean
     * deferred UTF-8 bytes directly for ASCII prefixes without materializing a
     * Java {@code String}.
     */
    public boolean startsWith(String prefix) {
        String v = value;
        if (v != null) {
            return v.startsWith(prefix);
        }
        byte[] src = source;
        if (src != null && (hasEscapes & FLAG_HAS_ESCAPES) == 0) {
            int plen = prefix.length();
            if (plen == 0) return true;
            if (end - start < plen) return false;
            int s = start;
            for (int i = 0; i < plen; i++) {
                char c = prefix.charAt(i);
                if (c >= 0x80) {
                    return stringValue().startsWith(prefix);
                }
                if (src[s + i] != (byte) c) {
                    return false;
                }
            }
            return true;
        }
        return stringValue().startsWith(prefix);
    }

    /**
     * Returns true if this string ends with {@code suffix}, checking clean
     * deferred UTF-8 bytes directly for ASCII suffixes without materializing a
     * Java {@code String}.
     */
    public boolean endsWith(String suffix) {
        String v = value;
        if (v != null) {
            return v.endsWith(suffix);
        }
        byte[] src = source;
        if (src != null && (hasEscapes & FLAG_HAS_ESCAPES) == 0) {
            int slen = suffix.length();
            if (slen == 0) return true;
            int offset = end - slen;
            if (offset < start) return false;
            for (int i = slen - 1; i >= 0; i--) {
                char c = suffix.charAt(i);
                if (c >= 0x80) {
                    return stringValue().endsWith(suffix);
                }
                if (src[offset + i] != (byte) c) {
                    return false;
                }
            }
            return true;
        }
        return stringValue().endsWith(suffix);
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
        // Every JSON byte produces <= 1 decoded char and <= 1 raw UTF-16 unit, so
        // chars.length >= length guarantees both written <= chars.length and
        // rawUnits <= chars.length without per-byte bounds or rawUnits tracking.
        // Inputs exceeding chars.length return null to preserve raw-size growth.
        if (chars == null || chars.length < length) return null;
        int written = unescapeJsonBytesLoop(bytes, start, end, loneReplace, chars);
        return written >= 0 ? new String(chars, 0, written) : null;
    }

    /**
     * Call-free decode loop of {@link #tryUnescapeJsonBytes}: separated from
     * ThreadLocal lookup and String construction so C2 keeps hot loop state in
     * registers without stack spills or RCE tail-loop bloat.
     */
    private static int unescapeJsonBytesLoop(byte[] bytes, int start, int end, boolean loneReplace, char[] chars) {
        java.util.Objects.checkFromToIndex(start, end, bytes.length);
        final int swarLim = end - 8;
        int pos = start;
        int written = 0;
        while (pos < end) {
            byte b = bytes[pos];
            if (b >= 0 && b != '\\') {
                // Fast clean-ASCII run: only enter SWAR after confirming a clean ASCII byte
                // so consecutive multi-byte UTF-8 or dense escapes skip SWAR setup completely.
                if (pos <= swarLim) {
                    cleanRun: {
                        while (pos <= swarLim) {
                            long w = SwarUtil.loadLong(bytes, pos);
                            long mask = (w | ((w ^ 0x5C5C5C5C5C5C5C5CL) - 0x0101010101010101L))
                                    & 0x8080808080808080L;
                            if (mask != 0L) {
                                int clean = Long.numberOfTrailingZeros(mask) >>> 3;
                                if (clean != 0) {
                                    int dst = written;
                                    if ((clean & 4) != 0) {
                                        int lo = (int) w;
                                        chars[dst]     = (char) (lo & 0xFF);
                                        chars[dst + 1] = (char) ((lo >>> 8) & 0xFF);
                                        chars[dst + 2] = (char) ((lo >>> 16) & 0xFF);
                                        chars[dst + 3] = (char) (lo >>> 24);
                                        dst += 4;
                                        w >>>= 32;
                                    }
                                    if ((clean & 2) != 0) {
                                        chars[dst]     = (char) (w & 0xFF);
                                        chars[dst + 1] = (char) ((w >>> 8) & 0xFF);
                                        dst += 2;
                                        w >>>= 16;
                                    }
                                    if ((clean & 1) != 0) {
                                        chars[dst++] = (char) (w & 0xFF);
                                        w >>>= 8;
                                    }
                                    written = dst;
                                    pos += clean;
                                }
                                b = (byte) w;
                                break cleanRun;
                            }
                            int dst = written;
                            int lo = (int) w;
                            chars[dst]     = (char) (lo & 0xFF);
                            chars[dst + 1] = (char) ((lo >>> 8) & 0xFF);
                            chars[dst + 2] = (char) ((lo >>> 16) & 0xFF);
                            chars[dst + 3] = (char) (lo >>> 24);
                            int hi = (int) (w >>> 32);
                            chars[dst + 4] = (char) (hi & 0xFF);
                            chars[dst + 5] = (char) ((hi >>> 8) & 0xFF);
                            chars[dst + 6] = (char) ((hi >>> 16) & 0xFF);
                            chars[dst + 7] = (char) (hi >>> 24);
                            written = dst + 8;
                            pos += 8;
                        }
                        continue;
                    }
                } else {
                    chars[written++] = (char) b;
                    pos++;
                    continue;
                }
            }
            if (b == '\\') {
                do {
                    pos++;
                    if (pos == end) return -1;
                    byte esc = bytes[pos++];
                    switch (esc) {
                        case '"', '\\', '/' -> chars[written++] = (char) esc;
                        case 'b' -> chars[written++] = '\b';
                        case 'f' -> chars[written++] = '\f';
                        case 'n' -> chars[written++] = '\n';
                        case 'r' -> chars[written++] = '\r';
                        case 't' -> chars[written++] = '\t';
                        case 'u' -> {
                            long escape = decodeUnicodeEscape(bytes, pos, end, loneReplace);
                            if (escape < 0) return -1;
                            pos += (int) (escape >>> 32);
                            int code = (int) escape;
                            if (code >= 0x10000) {
                                chars[written++] = Character.highSurrogate(code);
                                chars[written++] = Character.lowSurrogate(code);
                            } else {
                                chars[written++] = (char) code;
                            }
                        }
                        default -> { return -1; }
                    }
                } while (pos < end && bytes[pos] == '\\');
            } else {
                // Fused UTF-8 validation + decode loop: reads each continuation byte once
                // and stays tight across consecutive multi-byte characters.
                do {
                    if (b < -62) return -1;
                    if (b < -32) {
                        if (pos + 1 >= end) return -1;
                        byte b1 = bytes[pos + 1];
                        if (b1 >= -64) return -1;
                        chars[written++] = (char) (((b & 0x1F) << 6) | (b1 & 0x3F));
                        pos += 2;
                    } else if (b < -16) {
                        if (pos + 2 >= end) return -1;
                        byte b1 = bytes[pos + 1];
                        byte b2 = bytes[pos + 2];
                        if (b1 >= -64 || b2 >= -64
                                || (b == (byte) 0xE0 && b1 < -96)
                                || (b == (byte) 0xED && b1 >= -96)) {
                            return -1;
                        }
                        chars[written++] = (char) (((b & 0x0F) << 12) | ((b1 & 0x3F) << 6) | (b2 & 0x3F));
                        pos += 3;
                    } else if (b <= -12) {
                        if (pos + 3 >= end) return -1;
                        byte b1 = bytes[pos + 1];
                        byte b2 = bytes[pos + 2];
                        byte b3 = bytes[pos + 3];
                        if (b1 >= -64 || b2 >= -64 || b3 >= -64
                                || (b == (byte) 0xF0 && b1 < -112)
                                || (b == (byte) 0xF4 && b1 >= -112)) {
                            return -1;
                        }
                        int code = ((b & 0x07) << 18) | ((b1 & 0x3F) << 12)
                                | ((b2 & 0x3F) << 6) | (b3 & 0x3F);
                        chars[written++] = Character.highSurrogate(code);
                        chars[written++] = Character.lowSurrogate(code);
                        pos += 4;
                    } else {
                        return -1;
                    }
                } while (pos < end && (b = bytes[pos]) < 0);
            }
        }
        return written;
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
        int len = end - start;
        source.getChars(start, end, chars, 0);
        int pos = 0;
        while (pos < len && chars[pos] != '\\') {
            pos++;
        }
        if (pos == len) {
            return new String(chars, 0, len);
        }
        int written = pos;
        while (pos < len) {
            for (; pos < len; pos++) {
                char c = chars[pos];
                if (c == '\\') break;
                chars[written++] = c;
            }
            if (pos >= len) break;
            pos++; // skip '\\'
            if (pos >= len) {
                chars[written++] = '\\';
                break;
            }
            char esc = chars[pos++];
            switch (esc) {
                case '"', '\\', '/' -> chars[written++] = esc;
                case 'b' -> chars[written++] = '\b';
                case 'f' -> chars[written++] = '\f';
                case 'n' -> chars[written++] = '\n';
                case 'r' -> chars[written++] = '\r';
                case 't' -> chars[written++] = '\t';
                case 'u' -> {
                    long res = decodeUnicodeEscapeChars(source, start, len, pos, loneReplace, chars, written);
                    pos = (int) (res >>> 32);
                    written = (int) res;
                }
                default -> chars[written++] = esc;
            }
        }
        return new String(chars, 0, written);
    }

    /** Cold Unicode-escape decoder kept out-of-line from {@link #unescapeJsonChars} to prevent loop spills. */
    private static long decodeUnicodeEscapeChars(String source, int start, int len, int pos,
                                                 boolean loneReplace, char[] chars, int written) {
        // Keep the original parser and offsets for malformed Unicode, including exception class/message.
        int cp = Integer.parseInt(source, start + pos, start + pos + 4, 16);
        boolean paired = false;
        if (cp >= 0xD800 && cp <= 0xDBFF && pos + 6 < len
                && chars[pos + 4] == '\\' && chars[pos + 5] == 'u') {
            int low = Integer.parseInt(source, start + pos + 6, start + pos + 10, 16);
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
        return ((long) pos << 32) | (written & 0xFFFF_FFFFL);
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
            } else if ((hasEscapes & FLAG_CANONICAL_ESCAPES) != 0) {
                // Deferred with canonical escapes -- source slice is already canonical JSON
                sb.append(new String(source, start, end - start, StandardCharsets.UTF_8));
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
            else if ((hasEscapes & FLAG_CANONICAL_ESCAPES) != 0) {
                out.append(new String(source, start, end - start, StandardCharsets.UTF_8));
            } else out.escapeJson(stringValue());
        }
        out.append('"');
    }

    /**
     * Append the unescaped UTF-8 string content (without surrounding JSON
     * quotes) to {@code out}. Deferred clean byte slices are validated and
     * copied directly without materializing a Java String; escaped, eager, or
     * invalid-UTF-8 strings materialize and encode through {@link #stringValue()}.
     */
    public void appendRawToBytes(ByteOutput out) {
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
    public void appendToBytes(ByteOutput out) {
        String v = value;
        if (v == null) {
            byte[] src = source;
            if (src != null) {
                if ((hasEscapes & FLAG_HAS_ESCAPES) == 0 || (hasEscapes & FLAG_CANONICAL_ESCAPES) != 0) {
                    // Deferred from bytes, clean or canonical escapes — fused quote + raw byte copy (#336, #378)
                    out.writeQuotedBytes(src, start, end - start);
                    return;
                }
                // Deferred with non-canonical escapes — materialize first, then re-escape to bytes
                out.writeJsonString(stringValue());
                return;
            }
            out.writeTwoBytes('"', '"');
            return;
        }
        if (v.isEmpty()) {
            out.writeTwoBytes('"', '"');
            return;
        }
        // Materialized — encode directly when a previous output proved
        // the value clean, else escape (same memo as appendTo).
        byte m = cleanMemo;
        if (m == 1) {
            out.writeByte('"');
            out.writeUTF8(v);
            out.writeByte('"');
        } else if (m == 2) {
            out.writeJsonString(v);
        } else {
            out.writeByte('"');
            memoClean(out.escapeJsonToBytes(v));
            out.writeByte('"');
        }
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
