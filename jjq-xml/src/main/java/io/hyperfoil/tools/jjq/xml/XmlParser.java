package io.hyperfoil.tools.jjq.xml;

import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.Utf8;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * Native byte-based XML 1.0 parser producing {@link JqValue} trees directly
 * (issue #321).
 *
 * <p>Implements the hardened, DTD-free, custom-entity-free XML 1.0 subset
 * with zero {@code java.xml} / Xerces runtime overhead: UTF-8 fast path over
 * {@code byte[]}, deferred {@link JqString#deferredBytes} for escape-free text
 * and attribute values, byte-level field-name interning, depth-indexed
 * speculative schema key sharing, flat reusable element frames, and direct
 * byte-level numeric coercion.</p>
 */
final class XmlParser {

    /** Linear-scan threshold for distinct child element names inside a single frame. */
    private static final int KID_HASH_THRESHOLD = 16;

    /**
     * Text-byte classification table:
     * 0 = JSON-clean non-whitespace byte (ASCII printable except {@code < & ] " \}, or UTF-8 except 0xEF)
     * 1 = JSON-clean space ({@code ' '})
     * 2 = XML whitespace requiring JSON escaping ({@code '\t'}, {@code '\n'})
     * 3 = non-whitespace ASCII requiring JSON escaping ({@code '"'}, {@code '\\'})
     * 4 = special XML stop ({@code '<'}, {@code '&'}, {@code '\r'}, {@code ']'}, 0xEF, or illegal control)
     */
    private static final byte[] TEXT_CLASS = new byte[256];

    /**
     * Attribute-value byte classification table (for quote-delimited values):
     * 0 = JSON-clean ordinary byte (ASCII printable except {@code " ' \ & <}, or UTF-8 except 0xEF)
     * 1 = special stop ({@code '"'}, {@code '\''}, {@code '\\'}, {@code '&'}, {@code '<'},
     *     whitespace needing normalization {@code \t \n \r}, illegal control, or 0xEF)
     */
    private static final byte[] ATTR_CLASS = new byte[256];

    /**
     * XML 1.0 Name byte classification table:
     * 0 = ASCII NameStartChar excluding ':' ({@code A-Z _ a-z})
     * 1 = ASCII NameChar only ({@code - . 0-9})
     * 2 = colon ({@code ':'})
     * 3 = multi-byte UTF-8 lead byte ({@code >= 0xC0})
     * 4 = non-name byte / delimiter
     */
    private static final byte[] NAME_CLASS = new byte[256];

    private static final double[] POW10 = {
        1e0, 1e1, 1e2, 1e3, 1e4, 1e5, 1e6, 1e7,
        1e8, 1e9, 1e10, 1e11, 1e12, 1e13, 1e14, 1e15
    };

    static {
        // TEXT_CLASS
        Arrays.fill(TEXT_CLASS, (byte) 4);
        for (int b = 0x20; b <= 0x7F; b++) TEXT_CLASS[b] = 0;
        for (int b = 0x80; b <= 0xFF; b++) TEXT_CLASS[b] = 0;
        TEXT_CLASS[' '] = 1;
        TEXT_CLASS['\t'] = 2;
        TEXT_CLASS['\n'] = 2;
        TEXT_CLASS['"'] = 3;
        TEXT_CLASS['\\'] = 3;
        TEXT_CLASS['<'] = 4;
        TEXT_CLASS['&'] = 4;
        TEXT_CLASS['\r'] = 4;
        TEXT_CLASS[']'] = 4;
        TEXT_CLASS[0xEF] = 4; // possible U+FFFE / U+FFFF

        // ATTR_CLASS
        Arrays.fill(ATTR_CLASS, (byte) 1);
        for (int b = 0x20; b <= 0x7F; b++) ATTR_CLASS[b] = 0;
        for (int b = 0x80; b <= 0xFF; b++) ATTR_CLASS[b] = 0;
        ATTR_CLASS['"'] = 1;
        ATTR_CLASS['\''] = 1;
        ATTR_CLASS['\\'] = 1;
        ATTR_CLASS['&'] = 1;
        ATTR_CLASS['<'] = 1;
        ATTR_CLASS[0xEF] = 1;

        // NAME_CLASS
        Arrays.fill(NAME_CLASS, (byte) 4);
        NAME_CLASS['_'] = 0;
        for (int b = 'A'; b <= 'Z'; b++) NAME_CLASS[b] = 0;
        for (int b = 'a'; b <= 'z'; b++) NAME_CLASS[b] = 0;
        NAME_CLASS['-'] = 1;
        NAME_CLASS['.'] = 1;
        for (int b = '0'; b <= '9'; b++) NAME_CLASS[b] = 1;
        NAME_CLASS[':'] = 2;
        for (int b = 0xC0; b <= 0xF7; b++) NAME_CLASS[b] = 3;
    }

    private final byte[] d;
    private final int docStart;
    private final int end;
    private final boolean coerceNumbers;
    private final int maxDepth;
    private int pos;

    // Reusable scratch buffer for unescaping / attribute key prefixing (`@` + name)
    private byte[] scratch = new byte[64];
    private byte[] attrKeyBuf;

    // Reusable per-depth frames
    private Frame[] stack = new Frame[16];
    private int depth;

    // State for the element currently opening (attributes write directly into stack[depth])
    private int openNsCount;
    private boolean openSpecMatched;

    // Lazy namespace prefix stack (only allocated when xmlns:prefix is declared or checked)
    private String[] nsPrefixes;
    private int nsStackSize;

    // Pending prefixes on the current opening tag to validate after all attributes are parsed
    private String[] pendingPrefixes;
    private int[] pendingPrefixPos;
    private int pendingPrefixCount;

    private XmlParser(byte[] data, int start, int end, XmlOptions options) {
        this.d = data;
        this.docStart = start;
        this.pos = start;
        this.end = end;
        this.coerceNumbers = options != null && options.coerceNumbers();
        this.maxDepth = options != null ? options.maxDepth() : XmlOptions.DEFAULT_MAX_DEPTH;
    }

    // ========================================================================
    //  Entry points
    // ========================================================================

    static JqValue parse(String xml, XmlOptions options) {
        Objects.requireNonNull(xml, "xml");
        int start = (!xml.isEmpty() && xml.charAt(0) == '\uFEFF') ? 1 : 0;
        if (start > 0) xml = xml.substring(start);
        if (xml.isBlank()) return JqNull.NULL;
        byte[] utf8 = xml.getBytes(StandardCharsets.UTF_8);
        return parseUtf8(utf8, 0, utf8.length, options, true);
    }

    static JqValue parse(Reader reader, XmlOptions options) {
        Objects.requireNonNull(reader, "reader");
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[8192];
        try {
            int n;
            while ((n = reader.read(buf)) != -1) sb.append(buf, 0, n);
        } catch (IOException e) {
            throw new JqXmlException("Invalid XML: " + e.getMessage(), "I/O error reading XML", -1, -1, e);
        }
        return parse(sb.toString(), options);
    }

    static JqValue parse(InputStream in, XmlOptions options) {
        Objects.requireNonNull(in, "in");
        byte[] bytes;
        try {
            bytes = in.readAllBytes();
        } catch (IOException e) {
            throw new JqXmlException("Invalid XML: " + e.getMessage(), "I/O error reading XML", -1, -1, e);
        }
        return parse(bytes, 0, bytes.length, options);
    }

    static JqValue parse(byte[] bytes, int offset, int length, XmlOptions options) {
        Objects.requireNonNull(bytes, "bytes");
        Objects.checkFromIndexSize(offset, length, bytes.length);
        if (length == 0) return JqNull.NULL;
        return parseRawBytes(bytes, offset, offset + length, options);
    }

    /**
     * Detect BOM / non-UTF-8 encoding declaration on raw byte inputs, transcode
     * only when non-UTF-8, otherwise validate UTF-8 in place with zero copy.
     */
    private static JqValue parseRawBytes(byte[] bytes, int start, int end, XmlOptions options) {
        int len = end - start;
        // 1. Check BOMs and non-BOM UTF-16/UTF-32 signatures
        if (len >= 3 && bytes[start] == (byte) 0xEF && bytes[start + 1] == (byte) 0xBB
                && bytes[start + 2] == (byte) 0xBF) {
            start += 3;
            len -= 3;
            if (len == 0) return JqNull.NULL;
        } else if (len >= 4) {
            int b0 = bytes[start] & 0xFF;
            int b1 = bytes[start + 1] & 0xFF;
            int b2 = bytes[start + 2] & 0xFF;
            int b3 = bytes[start + 3] & 0xFF;
            Charset detected = null;
            int bomSkip = 0;
            if (b0 == 0x00 && b1 == 0x00 && b2 == 0xFE && b3 == 0xFF) {
                detected = Charset.forName("UTF-32BE");
                bomSkip = 4;
            } else if (b0 == 0xFF && b1 == 0xFE && b2 == 0x00 && b3 == 0x00) {
                detected = Charset.forName("UTF-32LE");
                bomSkip = 4;
            } else if (b0 == 0xFE && b1 == 0xFF) {
                detected = StandardCharsets.UTF_16BE;
                bomSkip = 2;
            } else if (b0 == 0xFF && b1 == 0xFE) {
                detected = StandardCharsets.UTF_16LE;
                bomSkip = 2;
            } else if (b0 == 0x00 && b1 == '<' && b2 == 0x00) {
                detected = StandardCharsets.UTF_16BE;
            } else if (b0 == '<' && b1 == 0x00 && b3 == 0x00) {
                detected = StandardCharsets.UTF_16LE;
            }
            if (detected != null) {
                String decoded = new String(bytes, start + bomSkip, len - bomSkip, detected);
                if (decoded.isBlank()) return JqNull.NULL;
                byte[] utf8 = decoded.getBytes(StandardCharsets.UTF_8);
                return parseUtf8(utf8, 0, utf8.length, options, true);
            }
        } else if (len >= 2) {
            int b0 = bytes[start] & 0xFF;
            int b1 = bytes[start + 1] & 0xFF;
            if (b0 == 0xFE && b1 == 0xFF) {
                return len == 2 ? JqNull.NULL : decodeAndParse(bytes, start + 2, len - 2, StandardCharsets.UTF_16BE, options);
            } else if (b0 == 0xFF && b1 == 0xFE) {
                return len == 2 ? JqNull.NULL : decodeAndParse(bytes, start + 2, len - 2, StandardCharsets.UTF_16LE, options);
            }
        }

        // 2. Check optional XML declaration encoding before UTF-8 validation
        if (len >= 5 && bytes[start] == '<' && bytes[start + 1] == '?'
                && bytes[start + 2] == 'x' && bytes[start + 3] == 'm' && bytes[start + 4] == 'l'
                && (len == 5 || isXmlWs(bytes[start + 5]))) {
            String declaredEnc = peekXmlDeclEncoding(bytes, start, end);
            if (declaredEnc != null && !isUtf8OrAscii(declaredEnc)) {
                Charset cs;
                try {
                    cs = Charset.forName(declaredEnc);
                } catch (Exception e) {
                    throw new JqXmlException("Unsupported XML encoding: " + declaredEnc,
                            "Unsupported XML encoding", 1, 1, null);
                }
                return decodeAndParse(bytes, start, len, cs, options);
            }
        }

        // 3. UTF-8 fast path (zero copy)
        int badUtf8 = Utf8.validate(bytes, start, len);
        if (badUtf8 >= 0) {
            throw errorAt(bytes, start, badUtf8, "Invalid UTF-8 byte sequence");
        }
        return parseUtf8(bytes, start, end, options, false);
    }

    private static JqValue decodeAndParse(byte[] bytes, int start, int len, Charset cs, XmlOptions options) {
        String decoded = new String(bytes, start, len, cs);
        if (decoded.isBlank()) return JqNull.NULL;
        byte[] utf8 = decoded.getBytes(StandardCharsets.UTF_8);
        return parseUtf8(utf8, 0, utf8.length, options, true);
    }

    private static boolean isUtf8OrAscii(String enc) {
        return enc.equalsIgnoreCase("UTF-8") || enc.equalsIgnoreCase("UTF8")
                || enc.equalsIgnoreCase("US-ASCII") || enc.equalsIgnoreCase("ASCII");
    }

    /**
     * Quick scan of the initial {@code <?xml ... ?>} declaration (strictly ASCII bytes)
     * to extract any {@code encoding="..."} value before UTF-8 validation runs.
     */
    private static String peekXmlDeclEncoding(byte[] b, int start, int end) {
        int limit = Math.min(end, start + 256);
        int p = start + 5;
        int close = -1;
        for (int i = p; i + 1 < limit; i++) {
            if (b[i] == '?' && b[i + 1] == '>') {
                close = i;
                break;
            }
        }
        if (close < 0) return null;
        while (p < close) {
            while (p < close && isXmlWs(b[p])) p++;
            if (p + 8 >= close) break;
            if (b[p] == 'e' && b[p + 1] == 'n' && b[p + 2] == 'c' && b[p + 3] == 'o'
                    && b[p + 4] == 'd' && b[p + 5] == 'i' && b[p + 6] == 'n' && b[p + 7] == 'g') {
                int q = p + 8;
                while (q < close && isXmlWs(b[q])) q++;
                if (q < close && b[q] == '=') {
                    q++;
                    while (q < close && isXmlWs(b[q])) q++;
                    if (q < close && (b[q] == '"' || b[q] == '\'')) {
                        byte quote = b[q++];
                        int vs = q;
                        while (q < close && b[q] != quote) q++;
                        if (q < close) {
                            return new String(b, vs, q - vs, StandardCharsets.ISO_8859_1);
                        }
                    }
                }
            }
            // Skip attribute name/value
            while (p < close && !isXmlWs(b[p]) && b[p] != '"' && b[p] != '\'') p++;
            if (p < close && (b[p] == '"' || b[p] == '\'')) {
                byte quote = b[p++];
                while (p < close && b[p] != quote) p++;
                if (p < close) p++;
            }
        }
        return null;
    }

    private static JqValue parseUtf8(byte[] data, int start, int end, XmlOptions options, boolean alreadyValidated) {
        XmlParser parser = new XmlParser(data, start, end, options);
        return parser.parseDocument();
    }

    // ========================================================================
    //  Document driver (prolog -> root -> epilog)
    // ========================================================================

    private JqValue parseDocument() {
        byte[] d = this.d;
        int end = this.end;

        // Optional XML declaration (valid only at byte 0 of document, before any whitespace)
        boolean sawPrologMarkup = false;
        if (pos + 5 <= end && d[pos] == '<' && d[pos + 1] == '?'
                && d[pos + 2] == 'x' && d[pos + 3] == 'm' && d[pos + 4] == 'l'
                && (pos + 5 == end || isXmlWs(d[pos + 5]))) {
            parseXmlDeclaration();
            sawPrologMarkup = true;
        }

        // Prolog: whitespace, comments, PIs; reject DOCTYPE and stray character data
        while (pos < end) {
            skipXmlWs();
            if (pos >= end) {
                if (sawPrologMarkup) {
                    throw error("Premature end of file", pos);
                }
                return JqNull.NULL;
            }
            if (d[pos] != '<') {
                throw error("Content is not allowed in prolog", pos);
            }
            if (pos + 1 >= end) {
                throw error("Unexpected end of XML", pos);
            }
            byte next = d[pos + 1];
            if (next == '?') {
                skipPI();
                sawPrologMarkup = true;
            } else if (next == '!') {
                if (pos + 3 < end && d[pos + 2] == '-' && d[pos + 3] == '-') {
                    skipComment();
                    sawPrologMarkup = true;
                } else if (startsWith(pos, "<!DOCTYPE")) {
                    throw error("DOCTYPE is not supported", pos);
                } else {
                    throw error("Invalid markup in prolog", pos);
                }
            } else if (next == '/') {
                throw error("Unbalanced end tag", pos);
            } else {
                // Start of root element
                break;
            }
        }
        if (pos >= end) {
            return sawPrologMarkup ? throwPrematureEof() : JqNull.NULL;
        }

        // Parse root element and its entire subtree iteratively
        JqValue root = parseRootElement();

        // Epilog: only whitespace, comments, PIs allowed
        while (pos < end) {
            skipXmlWs();
            if (pos >= end) break;
            if (d[pos] != '<') {
                throw error("Content is not allowed in trailing section", pos);
            }
            if (pos + 1 >= end) {
                throw error("Unexpected end of XML", pos);
            }
            byte next = d[pos + 1];
            if (next == '?') {
                skipPI();
            } else if (next == '!') {
                if (pos + 3 < end && d[pos + 2] == '-' && d[pos + 3] == '-') {
                    skipComment();
                } else if (startsWith(pos, "<!DOCTYPE")) {
                    throw error("DOCTYPE is not supported", pos);
                } else {
                    throw error("Invalid markup in trailing section", pos);
                }
            } else if (next == '/') {
                throw error("Unbalanced end tag", pos);
            } else {
                throw error("Multiple root elements", pos);
            }
        }
        return root;
    }

    private JqValue throwPrematureEof() {
        throw error("Premature end of file", pos);
    }

    // ========================================================================
    //  Iterative element & content loop
    // ========================================================================

    private JqValue parseRootElement() {
        JqValue rootResult = parseStartTag(null);
        if (rootResult != null) {
            // Root was self-closing or leaf-fast-pathed
            return rootResult;
        }
        return parseContentLoop();
    }

    private JqValue parseContentLoop() {
        byte[] d = this.d;
        int end = this.end;
        byte[] textClass = TEXT_CLASS;

        while (depth > 0) {
            Frame top = stack[depth - 1];
            int p = pos;
            if (p >= end) {
                throw error("Unclosed element <" + top.name + ">", "Unclosed element", p);
            }
            byte b = d[p];
            if (b != '<') {
                // Fast scan of character data until '<' or special XML byte
                int runStart = p;
                if (!top.hasNonWs) {
                    while (p < end) {
                        byte c = d[p];
                        if (c == ' ') {
                            p++;
                        } else if (c == '\n' || c == '\t') {
                            top.jsonClean = false;
                            p++;
                        } else {
                            break;
                        }
                    }
                    if (p < end) {
                        int tc = textClass[d[p] & 0xFF];
                        if (tc == 0) {
                            top.hasNonWs = true;
                            p++;
                        } else if (tc == 3) {
                            top.hasNonWs = true;
                            top.jsonClean = false;
                            p++;
                        }
                    }
                }
                if (top.hasNonWs) {
                    while (p < end) {
                        while (p < end && textClass[d[p] & 0xFF] <= 1) p++;
                        if (p < end && textClass[d[p] & 0xFF] <= 3) {
                            top.jsonClean = false;
                            p++;
                        } else {
                            break;
                        }
                    }
                }
                if (p > runStart) {
                    top.appendSlice(d, runStart, p);
                }
                pos = p;
                if (p < end && d[p] != '<') {
                    parseSpecialText(top);
                }
                continue;
            }

            // At '<'
            if (p + 1 >= end) {
                throw error("Unexpected end of XML", p);
            }
            byte next = d[p + 1];
            if (next == '/') {
                // Closing tag </name>
                int closeStart = p + 2;
                int openLen = top.nameEnd - top.nameStart;
                int closeEnd = closeStart + openLen;
                if (closeEnd > end
                        || !Arrays.equals(d, top.nameStart, top.nameEnd, d, closeStart, closeEnd)) {
                    throw error("Mismatched end tag", closeStart);
                }
                pos = closeEnd;
                skipXmlWs();
                if (pos >= end || d[pos] != '>') {
                    throw error("Expected '>' in end tag", pos);
                }
                pos++;
                // Pop frame and materialize element value
                depth--;
                nsStackSize = top.nsMark;
                JqValue built = buildFrame(top);
                if (depth == 0) {
                    return JqObject.of(top.name, built);
                }
                stack[depth - 1].addKid(top.name, built);
            } else if (next == '!') {
                if (p + 3 < end && d[p + 2] == '-' && d[p + 3] == '-') {
                    skipComment();
                } else if (startsWith(p, "<![CDATA[")) {
                    parseCdata(top);
                } else if (startsWith(p, "<!DOCTYPE")) {
                    throw error("DOCTYPE is not supported", p);
                } else {
                    throw error("Invalid markup", p);
                }
            } else if (next == '?') {
                skipPI();
            } else {
                // Opening child element
                parseStartTag(top);
            }
        }
        throw error("Unexpected end of XML", pos);
    }

    /**
     * Parse an opening tag starting at {@code '<'}.
     *
     * <p>Handles three fast paths without pushing a {@link Frame}:
     * <ol>
     *   <li>Self-closing empty tag {@code <a/>} -> {@code JqNull.NULL}</li>
     *   <li>Self-closing tag with attributes {@code <a k="v"/>} -> {@code JqObject}</li>
     *   <li>Attribute-free leaf element {@code <a>plain text</a>} or {@code <a>  </a>} ->
     *       deferred {@code JqString} / coerced {@code JqNumber} / {@code JqNull.NULL}</li>
     * </ol>
     * For nested/escaped/mixed elements, pushes a {@link Frame} onto {@link #stack}
     * and returns {@code null} (caller continues {@link #parseContentLoop()}).
     * For the root element ({@code parent == null}), returns the wrapped root
     * {@link JqObject} if completed inline, or {@code null} if a frame was pushed.</p>
     */
    private JqValue parseStartTag(Frame parent) {
        byte[] d = this.d;
        int end = this.end;
        int tagStart = pos;
        if (depth >= maxDepth) {
            throw error("XML nesting past " + maxDepth, tagStart);
        }

        int nameStart = tagStart + 1;
        int colonPos = scanName(nameStart);
        int nameEnd = pos;
        int nameLen = nameEnd - nameStart;
        if (nameLen == 0) {
            throw error("Expected element name", nameStart);
        }

        int nsMark = nsStackSize;
        pendingPrefixCount = 0;
        if (colonPos >= 0) {
            validateQNameParts(nameStart, colonPos, nameEnd, true);
            recordPendingPrefix(nameStart, colonPos);
        }

        // Fast check: no attributes (<tag> or <tag/>)
        int p = pos;
        if (p < end && d[p] == '>') {
            pos = p + 1;
            if (pendingPrefixCount > 0) {
                validatePendingPrefixes();
            }
            return finishNoAttrOpenTag(parent, nameStart, nameEnd, nsMark);
        }
        if (p + 1 < end && d[p] == '/' && d[p + 1] == '>') {
            pos = p + 2;
            if (pendingPrefixCount > 0) {
                validatePendingPrefixes();
            }
            String elemName = resolveChildName(parent, nameStart, nameEnd);
            if (parent == null) {
                return JqObject.of(elemName, JqNull.NULL);
            }
            parent.addKid(elemName, JqNull.NULL);
            return null;
        }

        // Parse attributes directly into targetFrame (avoids copying on push)
        String elemName = resolveChildName(parent, nameStart, nameEnd);
        Frame targetFrame = ensureFrame(depth);
        String[] specKeys = targetFrame.prevKeysFor(elemName);
        targetFrame.clearAttrs();
        openNsCount = 0;
        openSpecMatched = specKeys != null;

        boolean selfClosing = false;
        while (true) {
            int wsStart = pos;
            skipXmlWs();
            if (pos >= end) {
                throw error("Unclosed start tag", tagStart);
            }
            byte ch = d[pos];
            if (ch == '>') {
                pos++;
                break;
            }
            if (ch == '/') {
                if (pos + 1 >= end || d[pos + 1] != '>') {
                    throw error("Expected '>' after '/' in self-closing tag", pos);
                }
                pos += 2;
                selfClosing = true;
                break;
            }
            if (pos == wsStart) {
                throw error("Expected whitespace before attribute", pos);
            }
            parseAttribute(targetFrame, specKeys);
        }

        if (pendingPrefixCount > 0) {
            validatePendingPrefixes();
        }

        int attrCount = targetFrame.attrCount;
        if (selfClosing) {
            JqValue built;
            if (attrCount == 0) {
                built = JqNull.NULL;
            } else {
                built = buildAttrOnlyObject(targetFrame, elemName, specKeys);
            }
            targetFrame.clearAttrs();
            nsStackSize = nsMark;
            if (parent == null) {
                return JqObject.of(elemName, built);
            }
            parent.addKid(elemName, built);
            return null;
        }

        if (attrCount == 0) {
            return finishNoAttrOpenTag(parent, nameStart, nameEnd, nsMark);
        }

        // Push frame (attributes are already populated in targetFrame)
        targetFrame.resetKeepAttrs(elemName, nameStart, nameEnd, nsMark);
        depth++;
        return null;
    }

    /**
     * Handle an attribute-free opening tag {@code <name>} (just past {@code '>'}):
     * tries the zero-Frame leaf fast path ({@code <name>plain text</name>} or
     * {@code <name>  </name>}) before falling back to pushing a {@link Frame}.
     */
    private JqValue finishNoAttrOpenTag(Frame parent, int nameStart, int nameEnd, int nsMark) {
        byte[] d = this.d;
        int end = this.end;
        byte[] textClass = TEXT_CLASS;
        int p = pos;
        int textStart = p;

        // Scan leading clean whitespace + body in tight loops
        boolean jsonClean = true;
        boolean hasNonWs = false;
        while (p < end) {
            byte c = d[p];
            if (c == ' ') {
                p++;
            } else if (c == '\n' || c == '\t') {
                jsonClean = false;
                p++;
            } else {
                break;
            }
        }
        if (p < end) {
            int tc = textClass[d[p] & 0xFF];
            if (tc == 0) {
                hasNonWs = true;
                p++;
            } else if (tc == 3) {
                hasNonWs = true;
                jsonClean = false;
                p++;
            }
        }
        if (hasNonWs) {
            while (p < end) {
                while (p < end && textClass[d[p] & 0xFF] <= 1) p++;
                if (p < end && textClass[d[p] & 0xFF] <= 3) {
                    jsonClean = false;
                    p++;
                } else {
                    break;
                }
            }
        }

        // Check if immediately followed by matching </name>
        if (p + 2 < end && d[p] == '<' && d[p + 1] == '/') {
            int closeStart = p + 2;
            int nameLen = nameEnd - nameStart;
            int closeEnd = closeStart + nameLen;
            if (closeEnd < end && Arrays.equals(d, nameStart, nameEnd, d, closeStart, closeEnd)) {
                int q = closeEnd;
                while (q < end && isXmlWs(d[q])) q++;
                if (q < end && d[q] == '>') {
                    // Leaf fast path hit! No Frame push/pop, no StringBuilder.
                    pos = q + 1;
                    nsStackSize = nsMark;
                    JqValue leaf;
                    if (!hasNonWs) {
                        leaf = JqNull.NULL;
                    } else if (!coerceNumbers) {
                        leaf = jsonClean ? JqString.deferredBytes(d, textStart, p, false)
                                : JqString.of(new String(d, textStart, p - textStart, StandardCharsets.UTF_8));
                    } else {
                        leaf = parseScalarBytes(d, textStart, p, jsonClean);
                    }
                    String elemName = resolveChildName(parent, nameStart, nameEnd);
                    if (parent == null) {
                        return JqObject.of(elemName, leaf);
                    }
                    parent.addKid(elemName, leaf);
                    return null;
                }
            }
        }

        // Fallback: push Frame with any already-scanned text prefix
        String elemName = resolveChildName(parent, nameStart, nameEnd);
        Frame frame = ensureFrame(depth);
        frame.reset(elemName, nameStart, nameEnd, nsMark);
        if (p > textStart) {
            frame.appendSlice(d, textStart, p);
            frame.hasNonWs = hasNonWs;
            frame.jsonClean = jsonClean;
        }
        pos = p;
        depth++;
        return null;
    }

    // ========================================================================
    //  Attributes & Namespaces
    // ========================================================================

    private void parseAttribute(Frame frame, String[] specKeys) {
        byte[] d = this.d;
        int end = this.end;
        int attrStart = pos;
        int colonPos = scanName(attrStart);
        int attrEnd = pos;
        int attrLen = attrEnd - attrStart;
        if (attrLen == 0) {
            throw error("Expected attribute name", attrStart);
        }

        skipXmlWs();
        if (pos >= end || d[pos] != '=') {
            throw error("Expected '=' after attribute name", pos);
        }
        pos++;
        skipXmlWs();
        if (pos >= end || (d[pos] != '"' && d[pos] != '\'')) {
            throw error("Expected quoted attribute value", pos);
        }
        byte quote = d[pos++];

        // Check for xmlns / xmlns:prefix declaration
        boolean isXmlnsDefault = false;
        boolean isXmlnsPrefixed = false;
        if (colonPos < 0) {
            isXmlnsDefault = attrLen == 5 && d[attrStart] == 'x' && d[attrStart + 1] == 'm'
                    && d[attrStart + 2] == 'l' && d[attrStart + 3] == 'n' && d[attrStart + 4] == 's';
        } else {
            validateQNameParts(attrStart, colonPos, attrEnd, false);
            int prefLen = colonPos - attrStart;
            if (prefLen == 5 && d[attrStart] == 'x' && d[attrStart + 1] == 'm'
                    && d[attrStart + 2] == 'l' && d[attrStart + 3] == 'n' && d[attrStart + 4] == 's') {
                isXmlnsPrefixed = true;
            } else {
                recordPendingPrefix(attrStart, colonPos);
            }
        }

        boolean isNs = isXmlnsDefault || isXmlnsPrefixed;

        // Parse attribute value (fast path: clean byte slice -> deferred JqString / coerced JqNumber)
        int valStart = pos;
        byte[] attrClass = ATTR_CLASS;
        int p = pos;
        while (p < end && attrClass[d[p] & 0xFF] == 0) p++;

        JqValue val;
        if (p < end && d[p] == quote) {
            // Fast path: no escapes, no whitespace normalization needed
            pos = p + 1;
            if (isNs) {
                if (isXmlnsPrefixed && p == valStart) {
                    throw error("Empty namespace URI for prefix binding", valStart);
                }
                val = p == valStart ? JqString.EMPTY : JqString.deferredBytes(d, valStart, p, false);
            } else if (!coerceNumbers) {
                val = p == valStart ? JqString.EMPTY : JqString.deferredBytes(d, valStart, p, false);
            } else {
                val = parseScalarBytes(d, valStart, p, true);
            }
        } else {
            // Slow path: entity refs, quote of opposite kind, or whitespace normalization
            int decodedLen = parseAttributeValueSlow(valStart, p, quote);
            if (isNs) {
                if (isXmlnsPrefixed && decodedLen == 0) {
                    throw error("Empty namespace URI for prefix binding", valStart);
                }
                val = decodedLen == 0 ? JqString.EMPTY
                        : JqString.of(new String(scratch, 0, decodedLen, StandardCharsets.UTF_8));
            } else if (!coerceNumbers) {
                val = decodedLen == 0 ? JqString.EMPTY
                        : JqString.of(new String(scratch, 0, decodedLen, StandardCharsets.UTF_8));
            } else {
                val = parseScalarBytes(scratch, 0, decodedLen, false);
            }
        }

        // Handle namespace registration & key resolution
        int curCount = frame.attrCount;
        String key;
        boolean matchedSpec = false;
        if (isXmlnsDefault) {
            key = "@xmlns";
            if (openSpecMatched && openNsCount < specKeys.length && specKeys[openNsCount] == key && openNsCount == curCount) {
                matchedSpec = true;
            }
        } else if (isXmlnsPrefixed) {
            int pStart = colonPos + 1;
            int pLen = attrEnd - pStart;
            if ((pLen == 5 && d[pStart] == 'x' && d[pStart + 1] == 'm' && d[pStart + 2] == 'l'
                    && d[pStart + 3] == 'n' && d[pStart + 4] == 's')
                    || (pLen == 3 && d[pStart] == 'x' && d[pStart + 1] == 'm' && d[pStart + 2] == 'l')) {
                String uri = val.stringValue();
                if (!(pLen == 3 && "http://www.w3.org/XML/1998/namespace".equals(uri))) {
                    throw error("Reserved namespace prefix", pStart);
                }
            }
            pushNsPrefix(JqValues.internFieldName(d, pStart, attrEnd));
            if (openSpecMatched && openNsCount == curCount && openNsCount < specKeys.length) {
                String cand = specKeys[openNsCount];
                if (cand.length() == attrLen + 1 && cand.charAt(0) == '@'
                        && matchesAsciiBytes(cand, 1, d, attrStart, attrLen)) {
                    key = cand;
                    matchedSpec = true;
                } else {
                    key = internAttrBytes(attrStart, attrLen);
                }
            } else {
                key = internAttrBytes(attrStart, attrLen);
            }
        } else {
            if (openSpecMatched && curCount < specKeys.length) {
                String cand = specKeys[curCount];
                if (cand.length() == attrLen + 1 && cand.charAt(0) == '@'
                        && matchesAsciiBytes(cand, 1, d, attrStart, attrLen)) {
                    key = cand;
                    matchedSpec = true;
                } else {
                    key = internAttrBytes(attrStart, attrLen);
                }
            } else {
                key = internAttrBytes(attrStart, attrLen);
            }
        }

        if (!matchedSpec) {
            openSpecMatched = false;
            // Duplicate attribute check (skipped when every attr matches a previously validated schema).
            // Linear scan for <= ATTR_HASH_THRESHOLD attrs; promoted open-addressed hash set beyond.
            if (!frame.checkAndRecordAttr(key, curCount)) {
                throw error("Duplicate attribute: " + key.substring(1), "Duplicate attribute", attrStart);
            }
        }

        // Store directly into frame (keep @xmlns* before regular @* attrs for StAX order parity)
        frame.ensureAttrCapacity(curCount + 1);
        String[] aKeys = frame.attrKeys;
        JqValue[] aVals = frame.attrVals;
        if (isNs && openNsCount < curCount) {
            int shift = curCount - openNsCount;
            System.arraycopy(aKeys, openNsCount, aKeys, openNsCount + 1, shift);
            System.arraycopy(aVals, openNsCount, aVals, openNsCount + 1, shift);
            aKeys[openNsCount] = key;
            aVals[openNsCount] = val;
            openNsCount++;
            frame.attrCount = curCount + 1;
        } else {
            aKeys[curCount] = key;
            aVals[curCount] = val;
            frame.attrCount = curCount + 1;
            if (isNs) openNsCount++;
        }
    }

    private int parseAttributeValueSlow(int valStart, int p, byte quote) {
        byte[] d = this.d;
        int end = this.end;
        int out = 0;
        if (p > valStart) {
            out = appendScratch(out, d, valStart, p - valStart);
        }
        while (p < end) {
            byte b = d[p];
            if (b == quote) {
                pos = p + 1;
                return out;
            }
            if (b == '<') {
                throw error("'<' is not allowed in attribute value", p);
            }
            if (b == '&') {
                pos = p;
                out = decodeReferenceIntoScratch(out);
                p = pos;
                continue;
            }
            if (b == '\r') {
                out = appendScratchByte(out, (byte) ' ');
                p++;
                if (p < end && d[p] == '\n') p++;
                continue;
            }
            if (b == '\n' || b == '\t') {
                out = appendScratchByte(out, (byte) ' ');
                p++;
                continue;
            }
            if ((b & 0xFF) < 0x20) {
                throw error("Illegal XML control character", p);
            }
            if (b == (byte) 0xEF) {
                checkNonCharacterEf(p);
            }
            // Copy clean run
            int runStart = p++;
            while (p < end) {
                byte c = d[p];
                if (c == quote || c == '&' || c == '<' || c == '\t' || c == '\n' || c == '\r'
                        || (c & 0xFF) < 0x20 || c == (byte) 0xEF) {
                    break;
                }
                p++;
            }
            out = appendScratch(out, d, runStart, p - runStart);
        }
        throw error("Unterminated attribute value", valStart);
    }

    // ========================================================================
    //  Special text (escapes, \r normalization, ]]>, illegal chars) & CDATA
    // ========================================================================

    private void parseSpecialText(Frame top) {
        byte[] d = this.d;
        int end = this.end;
        int p = pos;
        while (p < end) {
            byte b = d[p];
            if (b == '<') {
                pos = p;
                return;
            }
            if (b == '&') {
                pos = p;
                int len = decodeReferenceIntoScratch(0);
                p = pos;
                top.appendBytes(d, scratch, 0, len);
                if (!top.hasNonWs) {
                    for (int i = 0; i < len; i++) {
                        if (!isXmlWs(scratch[i])) {
                            top.hasNonWs = true;
                            break;
                        }
                    }
                }
                continue;
            }
            if (b == '\r') {
                top.appendByte(d, (byte) '\n');
                p++;
                if (p < end && d[p] == '\n') p++;
                continue;
            }
            if (b == ']') {
                if (p + 2 < end && d[p + 1] == ']' && d[p + 2] == '>') {
                    throw error("']]>' is not allowed in character data", p);
                }
                top.appendByte(d, (byte) ']');
                top.hasNonWs = true;
                p++;
                continue;
            }
            if ((b & 0xFF) < 0x20 && b != '\t' && b != '\n') {
                throw error("Illegal XML control character", p);
            }
            if (b == (byte) 0xEF) {
                checkNonCharacterEf(p);
                top.appendSlice(d, p, p + 3);
                top.hasNonWs = true;
                p += 3;
                continue;
            }
            // Normal text run back on fast loop
            int runStart = p;
            byte[] textClass = TEXT_CLASS;
            if (!top.hasNonWs) {
                while (p < end) {
                    int tc = textClass[d[p] & 0xFF];
                    if (tc == 1) {
                        p++;
                    } else if (tc == 2) {
                        top.jsonClean = false;
                        p++;
                    } else if (tc == 0) {
                        top.hasNonWs = true;
                        p++;
                        break;
                    } else if (tc == 3) {
                        top.hasNonWs = true;
                        top.jsonClean = false;
                        p++;
                        break;
                    } else {
                        break;
                    }
                }
            }
            if (top.hasNonWs) {
                while (p < end) {
                    int tc = textClass[d[p] & 0xFF];
                    if (tc <= 1) {
                        p++;
                    } else if (tc <= 3) {
                        top.jsonClean = false;
                        p++;
                    } else {
                        break;
                    }
                }
            }
            if (p > runStart) {
                top.appendSlice(d, runStart, p);
            }
        }
        pos = p;
    }

    private void parseCdata(Frame top) {
        byte[] d = this.d;
        int end = this.end;
        int startPos = pos;
        int p = pos + 9; // past "<![CDATA["
        int runStart = p;
        while (p < end) {
            byte b = d[p];
            if (b == ']' && p + 2 < end && d[p + 1] == ']' && d[p + 2] == '>') {
                if (p > runStart) {
                    top.appendSlice(d, runStart, p);
                }
                pos = p + 3;
                return;
            }
            if (b == '\r') {
                if (p > runStart) {
                    top.appendSlice(d, runStart, p);
                }
                top.appendByte(d, (byte) '\n');
                p++;
                if (p < end && d[p] == '\n') p++;
                runStart = p;
                continue;
            }
            if ((b & 0xFF) < 0x20) {
                if (b != '\t' && b != '\n') {
                    throw error("Illegal XML control character in CDATA", p);
                }
                top.jsonClean = false;
            } else if (b != ' ') {
                if (b == '"' || b == '\\') {
                    top.jsonClean = false;
                } else if (b == (byte) 0xEF) {
                    checkNonCharacterEf(p);
                }
                top.hasNonWs = true;
            }
            p++;
        }
        throw error("Unterminated CDATA section", startPos);
    }

    /**
     * Decode a predefined or numeric character reference starting at {@code d[pos] == '&'}
     * into {@link #scratch} starting at {@code out}, returning the new length.
     */
    private int decodeReferenceIntoScratch(int out) {
        byte[] d = this.d;
        int end = this.end;
        int refStart = pos;
        int p = pos + 1;
        if (p >= end) {
            throw error("Unterminated entity reference", refStart);
        }
        byte c = d[p];
        if (c == '#') {
            p++;
            if (p >= end) {
                throw error("Unterminated character reference", refStart);
            }
            int cp = 0;
            if (d[p] == 'x') {
                p++;
                int digits = 0;
                while (p < end && d[p] != ';') {
                    int hex = hexDigit(d[p]);
                    if (hex < 0) {
                        throw error("Invalid hex character reference", p);
                    }
                    cp = (cp << 4) | hex;
                    if (cp > 0x10FFFF) {
                        throw error("Character reference out of range", refStart);
                    }
                    digits++;
                    p++;
                }
                if (digits == 0 || p >= end) {
                    throw error("Invalid character reference", refStart);
                }
            } else {
                int digits = 0;
                while (p < end && d[p] != ';') {
                    int dig = d[p] - '0';
                    if (dig < 0 || dig > 9) {
                        throw error("Invalid decimal character reference", p);
                    }
                    cp = cp * 10 + dig;
                    if (cp > 0x10FFFF) {
                        throw error("Character reference out of range", refStart);
                    }
                    digits++;
                    p++;
                }
                if (digits == 0 || p >= end) {
                    throw error("Invalid character reference", refStart);
                }
            }
            if (!isValidXmlChar(cp)) {
                throw error("Illegal XML character reference", refStart);
            }
            pos = p + 1;
            return appendUtf8CodePoint(out, cp);
        }

        // Predefined entities: &amp; &lt; &gt; &quot; &apos;
        if (c == 'a') {
            if (p + 3 < end && d[p + 1] == 'm' && d[p + 2] == 'p' && d[p + 3] == ';') {
                pos = p + 4;
                return appendScratchByte(out, (byte) '&');
            }
            if (p + 4 < end && d[p + 1] == 'p' && d[p + 2] == 'o' && d[p + 3] == 's' && d[p + 4] == ';') {
                pos = p + 5;
                return appendScratchByte(out, (byte) '\'');
            }
        } else if (c == 'l') {
            if (p + 2 < end && d[p + 1] == 't' && d[p + 2] == ';') {
                pos = p + 3;
                return appendScratchByte(out, (byte) '<');
            }
        } else if (c == 'g') {
            if (p + 2 < end && d[p + 1] == 't' && d[p + 2] == ';') {
                pos = p + 3;
                return appendScratchByte(out, (byte) '>');
            }
        } else if (c == 'q') {
            if (p + 4 < end && d[p + 1] == 'u' && d[p + 2] == 'o' && d[p + 3] == 't' && d[p + 4] == ';') {
                pos = p + 5;
                return appendScratchByte(out, (byte) '"');
            }
        }

        // Verify syntax before rejecting as unsupported entity reference
        int nameEnd = scanName(p);
        if (pos == p || pos >= end || d[pos] != ';') {
            throw error("Invalid entity reference", refStart);
        }
        throw error("Entity references are not supported", refStart);
    }

    // ========================================================================
    //  XML declaration, comments, and processing instructions
    // ========================================================================

    private void parseXmlDeclaration() {
        byte[] d = this.d;
        int end = this.end;
        int declStart = pos;
        pos += 5; // past "<?xml"
        int wsStart = pos;
        skipXmlWs();
        if (pos == wsStart) {
            throw error("Expected whitespace in XML declaration", pos);
        }
        // Required: version="1.0" or "1.1"
        if (!startsWith(pos, "version")) {
            throw error("Expected 'version' in XML declaration", pos);
        }
        pos += 7;
        String ver = parseXmlDeclValue();
        if (!"1.0".equals(ver) && !"1.1".equals(ver)) {
            throw error("Unsupported XML version: " + ver, "Unsupported XML version", declStart);
        }

        // Optional: encoding="..."
        wsStart = pos;
        skipXmlWs();
        if (pos < end && d[pos] == 'e' && startsWith(pos, "encoding")) {
            if (pos == wsStart) throw error("Expected whitespace before encoding", pos);
            pos += 8;
            String enc = parseXmlDeclValue();
            if (enc.isEmpty() || !isValidEncodingName(enc)) {
                throw error("Invalid encoding name: " + enc, "Invalid encoding name", pos);
            }
            wsStart = pos;
            skipXmlWs();
        }

        // Optional: standalone="yes"|"no"
        if (pos < end && d[pos] == 's' && startsWith(pos, "standalone")) {
            if (pos == wsStart) throw error("Expected whitespace before standalone", pos);
            pos += 10;
            String sa = parseXmlDeclValue();
            if (!"yes".equals(sa) && !"no".equals(sa)) {
                throw error("Invalid standalone value: " + sa, "Invalid standalone value", pos);
            }
            skipXmlWs();
        }

        if (pos + 1 >= end || d[pos] != '?' || d[pos + 1] != '>') {
            throw error("Expected '?>' at end of XML declaration", pos);
        }
        pos += 2;
    }

    private String parseXmlDeclValue() {
        skipXmlWs();
        if (pos >= end || d[pos] != '=') {
            throw error("Expected '=' in XML declaration", pos);
        }
        pos++;
        skipXmlWs();
        if (pos >= end || (d[pos] != '"' && d[pos] != '\'')) {
            throw error("Expected quoted value in XML declaration", pos);
        }
        byte quote = d[pos++];
        int vs = pos;
        while (pos < end && d[pos] != quote) {
            int b = d[pos] & 0xFF;
            if (b < 0x20 || b >= 0x80) {
                throw error("Invalid character in XML declaration", pos);
            }
            pos++;
        }
        if (pos >= end) {
            throw error("Unterminated XML declaration value", vs);
        }
        String val = new String(d, vs, pos - vs, StandardCharsets.ISO_8859_1);
        pos++;
        return val;
    }

    private static boolean isValidEncodingName(String enc) {
        char c0 = enc.charAt(0);
        if (!((c0 >= 'A' && c0 <= 'Z') || (c0 >= 'a' && c0 <= 'z'))) return false;
        for (int i = 1; i < enc.length(); i++) {
            char c = enc.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-';
            if (!ok) return false;
        }
        return true;
    }

    private void skipComment() {
        byte[] d = this.d;
        int end = this.end;
        int startPos = pos;
        int p = pos + 4; // past "<!--"
        while (p < end) {
            byte b = d[p];
            if (b == '-' && p + 1 < end && d[p + 1] == '-') {
                if (p + 2 < end && d[p + 2] == '>') {
                    pos = p + 3;
                    return;
                }
                throw error("'--' is not allowed inside XML comments", p);
            }
            if ((b & 0xFF) < 0x20 && b != '\t' && b != '\n' && b != '\r') {
                throw error("Illegal XML control character in comment", p);
            }
            if (b == (byte) 0xEF) {
                checkNonCharacterEf(p);
            }
            p++;
        }
        throw error("Unterminated XML comment", startPos);
    }

    private void skipPI() {
        byte[] d = this.d;
        int end = this.end;
        int startPos = pos;
        int targetStart = pos + 2;
        int colonPos = scanName(targetStart);
        int targetEnd = pos;
        int targetLen = targetEnd - targetStart;
        if (targetLen == 0) {
            throw error("Expected processing instruction target", targetStart);
        }
        if (colonPos >= 0) {
            throw error("':' is not allowed in processing instruction target", colonPos);
        }
        if (targetLen == 3
                && (d[targetStart] == 'x' || d[targetStart] == 'X')
                && (d[targetStart + 1] == 'm' || d[targetStart + 1] == 'M')
                && (d[targetStart + 2] == 'l' || d[targetStart + 2] == 'L')) {
            throw error("Processing instruction target cannot be 'xml'", targetStart);
        }
        if (pos + 1 < end && d[pos] == '?' && d[pos + 1] == '>') {
            pos += 2;
            return;
        }
        if (pos >= end || !isXmlWs(d[pos])) {
            throw error("Expected whitespace or '?>' after PI target", pos);
        }
        int p = pos + 1;
        while (p < end) {
            byte b = d[p];
            if (b == '?' && p + 1 < end && d[p + 1] == '>') {
                pos = p + 2;
                return;
            }
            if ((b & 0xFF) < 0x20 && b != '\t' && b != '\n' && b != '\r') {
                throw error("Illegal XML control character in PI", p);
            }
            if (b == (byte) 0xEF) {
                checkNonCharacterEf(p);
            }
            p++;
        }
        throw error("Unterminated processing instruction", startPos);
    }

    // ========================================================================
    //  XML Name scanning & speculative key resolution
    // ========================================================================

    /**
     * Scan an XML 1.0 Name starting at {@code start}, advancing {@link #pos}
     * to the end of the name. Returns the byte offset of the first {@code ':'}
     * or {@code -1} if none.
     */
    private int scanName(int start) {
        byte[] d = this.d;
        int end = this.end;
        int p = start;
        if (p >= end) {
            pos = start;
            return -1;
        }
        byte[] nc = NAME_CLASS;
        int cls = nc[d[p] & 0xFF];
        if (cls == 0) {
            p++;
            while (p < end && nc[d[p] & 0xFF] <= 1) p++;
            if (p >= end || nc[d[p] & 0xFF] == 4) {
                // Fast exit: clean unprefixed ASCII name
                pos = p;
                return -1;
            }
        } else if (cls == 2) {
            // Leading ':' (QName check will reject, but scan full name)
            pos = scanNameSlow(start, p + 1, p);
            return p;
        } else if (cls == 3) {
            int cp = decodeUtf8At(p);
            if (!isXmlNameStartChar(cp)) {
                pos = start;
                return -1;
            }
            p += utf8Len(d[p]);
            if (p < end) {
                while (p < end && nc[d[p] & 0xFF] <= 1) p++;
                if (p >= end || nc[d[p] & 0xFF] == 4) {
                    pos = p;
                    return -1;
                }
            } else {
                pos = p;
                return -1;
            }
        } else {
            pos = start;
            return -1;
        }
        // Hit ':' or multi-byte UTF-8 continuation
        int colonPos = -1;
        if (nc[d[p] & 0xFF] == 2) {
            colonPos = p++;
            if (p < end && nc[d[p] & 0xFF] == 0) {
                p++;
                while (p < end && nc[d[p] & 0xFF] <= 1) p++;
                if (p >= end || nc[d[p] & 0xFF] == 4) {
                    // Fast exit: clean prefixed ASCII name (e.g. ns:step)
                    pos = p;
                    return colonPos;
                }
            }
        }
        pos = scanNameSlow(start, p, colonPos);
        return colonPos >= 0 ? colonPos : findColon(start, pos);
    }

    private int scanNameSlow(int start, int p, int colonPos) {
        byte[] d = this.d;
        int end = this.end;
        byte[] nc = NAME_CLASS;
        while (p < end) {
            int c = nc[d[p] & 0xFF];
            if (c <= 1) {
                p++;
            } else if (c == 2) {
                if (colonPos >= 0) {
                    throw error("Multiple ':' in XML name", p);
                }
                colonPos = p++;
            } else if (c == 3) {
                int cp = decodeUtf8At(p);
                if (!isXmlNameChar(cp)) break;
                p += utf8Len(d[p]);
            } else {
                break;
            }
        }
        return p;
    }

    private int findColon(int start, int end) {
        byte[] d = this.d;
        for (int i = start; i < end; i++) {
            if (d[i] == ':') return i;
        }
        return -1;
    }

    private void validateQNameParts(int start, int colonPos, int end, boolean isElement) {
        if (colonPos == start || colonPos + 1 >= end) {
            throw error("Invalid QName", start);
        }
        // Check the character immediately after ':' is a valid NameStartChar
        byte after = d[colonPos + 1];
        int cls = NAME_CLASS[after & 0xFF];
        if (cls == 0) {
            // Valid ASCII NameStartChar
        } else if (cls == 3) {
            if (!isXmlNameStartChar(decodeUtf8At(colonPos + 1))) {
                throw error("Invalid QName local name start", colonPos + 1);
            }
        } else {
            throw error("Invalid QName local name start", colonPos + 1);
        }
        if (isElement && colonPos - start == 5
                && d[start] == 'x' && d[start + 1] == 'm' && d[start + 2] == 'l'
                && d[start + 3] == 'n' && d[start + 4] == 's') {
            throw error("Element cannot use 'xmlns' prefix", start);
        }
    }

    private void recordPendingPrefix(int start, int colonPos) {
        int len = colonPos - start;
        if (len == 3 && d[start] == 'x' && d[start + 1] == 'm' && d[start + 2] == 'l') {
            return; // implicitly bound
        }
        // Fast path: already bound in an ancestor scope (no interning, no deferred validation)
        String[] bound = nsPrefixes;
        for (int j = nsStackSize - 1; j >= 0; j--) {
            if (matchesAsciiBytes(bound[j], 0, d, start, len)) {
                return;
            }
        }
        String prefix = JqValues.internFieldName(d, start, colonPos);
        if (pendingPrefixes == null) {
            pendingPrefixes = new String[4];
            pendingPrefixPos = new int[4];
        } else if (pendingPrefixCount == pendingPrefixes.length) {
            pendingPrefixes = Arrays.copyOf(pendingPrefixes, pendingPrefixes.length * 2);
            pendingPrefixPos = Arrays.copyOf(pendingPrefixPos, pendingPrefixPos.length * 2);
        }
        pendingPrefixes[pendingPrefixCount] = prefix;
        pendingPrefixPos[pendingPrefixCount] = start;
        pendingPrefixCount++;
    }

    private void pushNsPrefix(String prefix) {
        if (nsPrefixes == null) {
            nsPrefixes = new String[8];
        } else if (nsStackSize == nsPrefixes.length) {
            nsPrefixes = Arrays.copyOf(nsPrefixes, nsPrefixes.length * 2);
        }
        nsPrefixes[nsStackSize++] = prefix;
    }

    private void validatePendingPrefixes() {
        for (int i = 0; i < pendingPrefixCount; i++) {
            String pref = pendingPrefixes[i];
            boolean found = false;
            for (int j = nsStackSize - 1; j >= 0; j--) {
                String bound = nsPrefixes[j];
                if (bound == pref || bound.equals(pref)) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                throw error("Unbound namespace prefix: " + pref, "Unbound namespace prefix", pendingPrefixPos[i]);
            }
        }
    }

    /**
     * Resolve an element name with speculative matching against:
     * 1) the parent's most recently added child key (repeated sibling elements),
     * 2) the parent's depth-indexed {@code prevKeys} at the expected slot (repeated record schemas),
     * falling back to byte-level {@link JqValues#internFieldName(byte[], int, int)}.
     */
    private String resolveChildName(Frame parent, int start, int end) {
        if (parent != null) {
            int kc = parent.kidCount;
            if (kc > 0) {
                String lastKid = parent.kidKeys[kc - 1];
                if (matchesAsciiBytes(lastKid, 0, d, start, end - start)) {
                    return lastKid;
                }
            }
            String[] prev = parent.activePrevKeys;
            if (prev != null) {
                int expected = parent.attrCount + kc;
                if (expected < prev.length) {
                    String cand = prev[expected];
                    if (matchesAsciiBytes(cand, 0, d, start, end - start)) {
                        return cand;
                    }
                }
            }
        }
        return JqValues.internFieldName(d, start, end);
    }

    private String internAttrBytes(int start, int len) {
        byte[] buf = this.attrKeyBuf;
        if (buf == null || buf.length < len + 1) {
            buf = new byte[Math.max(64, len + 1)];
            buf[0] = '@';
            this.attrKeyBuf = buf;
        }
        System.arraycopy(d, start, buf, 1, len);
        return JqValues.internFieldName(buf, 0, len + 1);
    }

    private static boolean matchesAsciiBytes(String s, int sOff, byte[] b, int bOff, int len) {
        if (s.length() - sOff != len) return false;
        for (int i = 0; i < len; i++) {
            int bv = b[bOff + i];
            if (bv < 0 || s.charAt(sOff + i) != bv) return false;
        }
        return true;
    }

    // ========================================================================
    //  Object materialization with depth-indexed key sharing
    // ========================================================================

    private JqValue buildAttrOnlyObject(Frame frame, String elemName, String[] specKeys) {
        int total = frame.attrCount;
        JqValue[] values = new JqValue[total];
        System.arraycopy(frame.attrVals, 0, values, 0, total);
        if (openSpecMatched && specKeys != null && specKeys.length == total) {
            return JqObject.ofArrays(specKeys, values, total);
        }
        String[] prev = specKeys;
        if (prev != null && prev.length == total) {
            boolean match = true;
            String[] aKeys = frame.attrKeys;
            for (int i = 0; i < total; i++) {
                if (prev[i] != aKeys[i]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return JqObject.ofArrays(prev, values, total);
            }
        }
        String[] keys = Arrays.copyOf(frame.attrKeys, total);
        frame.recordPrevKeys(elemName, keys);
        return JqObject.ofArrays(keys, values, total);
    }

    private JqValue buildFrame(Frame frame) {
        int attrCount = frame.attrCount;
        int kidCount = frame.kidCount;
        if (kidCount == 0 && attrCount == 0) {
            return frame.hasNonWs ? frameTextValue(frame) : JqNull.NULL;
        }
        int total = attrCount + kidCount + (frame.hasNonWs ? 1 : 0);
        String[] prev = frame.activePrevKeys;
        String[] keys = (prev != null && prev.length == total) ? null : new String[total];
        JqValue[] values = new JqValue[total];
        int idx = 0;
        if (attrCount > 0) {
            String[] aKeys = frame.attrKeys;
            JqValue[] aVals = frame.attrVals;
            for (int i = 0; i < attrCount; i++) {
                String k = aKeys[i];
                if (keys == null && prev[idx] != k) {
                    keys = new String[total];
                    System.arraycopy(prev, 0, keys, 0, idx);
                }
                if (keys != null) keys[idx] = k;
                values[idx++] = aVals[i];
            }
        }
        if (kidCount > 0) {
            String[] kKeys = frame.kidKeys;
            Object[] kVals = frame.kidVals;
            for (int i = 0; i < kidCount; i++) {
                String k = kKeys[i];
                if (keys == null && prev[idx] != k) {
                    keys = new String[total];
                    System.arraycopy(prev, 0, keys, 0, idx);
                }
                if (keys != null) keys[idx] = k;
                Object v = kVals[i];
                values[idx++] = v instanceof JqArray.ArrayBuilder ab ? ab.build() : (JqValue) v;
            }
        }
        if (frame.hasNonWs) {
            String k = "#text";
            if (keys == null && prev[idx] != k) {
                keys = new String[total];
                System.arraycopy(prev, 0, keys, 0, idx);
            }
            if (keys != null) keys[idx] = k;
            values[idx++] = frameTextValue(frame);
        }
        if (keys == null) {
            return JqObject.ofArrays(prev, values, total);
        }
        frame.recordPrevKeys(frame.name, keys);
        return JqObject.ofArrays(keys, values, total);
    }

    private JqValue frameTextValue(Frame frame) {
        if (frame.textMode == 1) {
            if (!coerceNumbers) {
                return frame.jsonClean
                        ? JqString.deferredBytes(d, frame.textSliceStart, frame.textSliceEnd, false)
                        : JqString.of(new String(d, frame.textSliceStart,
                                frame.textSliceEnd - frame.textSliceStart, StandardCharsets.UTF_8));
            }
            return parseScalarBytes(d, frame.textSliceStart, frame.textSliceEnd, frame.jsonClean);
        }
        if (!coerceNumbers) {
            return JqString.of(new String(frame.textBuf, 0, frame.textLen, StandardCharsets.UTF_8));
        }
        return parseScalarBytes(frame.textBuf, 0, frame.textLen, false);
    }

    // ========================================================================
    //  Byte-level COERCE_NUMBERS scalar parsing
    // ========================================================================

    /**
     * Parse a scalar byte slice as a JSON-shaped number if valid, otherwise as
     * a {@link JqString} (deferred when {@code allowDeferred} is true, i.e.
     * backed by the immutable input array {@link #d}).
     */
    private static JqValue parseScalarBytes(byte[] buf, int start, int end, boolean allowDeferred) {
        int len = end - start;
        if (len == 0) return JqString.EMPTY;
        byte b0 = buf[start];
        if ((b0 < '0' || b0 > '9') && b0 != '-') {
            return allowDeferred ? JqString.deferredBytes(buf, start, end, false)
                    : JqString.of(new String(buf, start, len, StandardCharsets.UTF_8));
        }

        boolean neg = b0 == '-';
        int i = neg ? start + 1 : start;
        if (i >= end) {
            return allowDeferred ? JqString.deferredBytes(buf, start, end, false)
                    : JqString.of(new String(buf, start, len, StandardCharsets.UTF_8));
        }

        int intStart = i;
        long acc = 0;
        int sigDigits = 0;
        boolean overflow = false;

        byte firstDigit = buf[i];
        if (firstDigit < '0' || firstDigit > '9') {
            return allowDeferred ? JqString.deferredBytes(buf, start, end, false)
                    : JqString.of(new String(buf, start, len, StandardCharsets.UTF_8));
        }
        if (firstDigit == '0') {
            i++;
            if (i < end && buf[i] >= '0' && buf[i] <= '9') {
                // Leading zero (e.g. "001") stays a string
                return allowDeferred ? JqString.deferredBytes(buf, start, end, false)
                        : JqString.of(new String(buf, start, len, StandardCharsets.UTF_8));
            }
        } else {
            while (i < end) {
                int dig = buf[i] - '0';
                if (dig < 0 || dig > 9) break;
                if (sigDigits < 18) {
                    acc = acc * 10 + dig;
                } else if (sigDigits == 18) {
                    long limit = neg ? Long.MIN_VALUE : -Long.MAX_VALUE;
                    long negAcc = -acc;
                    if (negAcc < limit / 10 || (negAcc == limit / 10 && -dig < limit % 10)) {
                        overflow = true;
                    } else {
                        acc = -(negAcc * 10 - dig);
                    }
                } else {
                    overflow = true;
                }
                sigDigits++;
                i++;
            }
        }

        // Pure integer fast path
        if (i == end) {
            if (overflow) {
                if (len > 1_000) {
                    return allowDeferred ? JqString.deferredBytes(buf, start, end, false)
                            : JqString.of(new String(buf, start, len, StandardCharsets.UTF_8));
                }
                return JqNumber.of(new BigDecimal(new String(buf, start, len, StandardCharsets.ISO_8859_1)));
            }
            if (sigDigits == 19 && neg && acc == Long.MIN_VALUE) {
                return JqNumber.of(Long.MIN_VALUE);
            }
            return JqNumber.of(neg ? -acc : acc);
        }

        boolean frac = false;
        int fracDigits = 0;
        if (buf[i] == '.') {
            int f = i + 1;
            int fStart = f;
            while (f < end) {
                int dig = buf[f] - '0';
                if (dig < 0 || dig > 9) break;
                if (sigDigits > 0 || dig != 0) {
                    if (sigDigits < 16) {
                        acc = acc * 10 + dig;
                    }
                    sigDigits++;
                }
                fracDigits++;
                f++;
            }
            if (f == fStart) {
                return allowDeferred ? JqString.deferredBytes(buf, start, end, false)
                        : JqString.of(new String(buf, start, len, StandardCharsets.UTF_8));
            }
            frac = true;
            i = f;
        }

        boolean exp = false;
        if (i < end && (buf[i] == 'e' || buf[i] == 'E')) {
            int e = i + 1;
            if (e < end && (buf[e] == '-' || buf[e] == '+')) e++;
            int dStart = e;
            while (e < end && buf[e] >= '0' && buf[e] <= '9') e++;
            if (e == dStart) {
                return allowDeferred ? JqString.deferredBytes(buf, start, end, false)
                        : JqString.of(new String(buf, start, len, StandardCharsets.UTF_8));
            }
            exp = true;
            i = e;
        }

        if (i != end) {
            return allowDeferred ? JqString.deferredBytes(buf, start, end, false)
                    : JqString.of(new String(buf, start, len, StandardCharsets.UTF_8));
        }

        // Exact IEEE-754 decimal fast path (both acc and 10^fracDigits exact in 53-bit double)
        if (frac && !exp && sigDigits <= 15 && fracDigits <= 15) {
            double dv = (double) acc / POW10[fracDigits];
            return JqNumber.of(neg ? -dv : dv);
        }
        String raw = new String(buf, start, len, StandardCharsets.ISO_8859_1);
        double dv = Double.parseDouble(raw);
        if (Double.isInfinite(dv)) {
            if (exceedsSafeDecimalBounds(raw)) {
                return allowDeferred ? JqString.deferredBytes(buf, start, end, false)
                        : JqString.of(raw);
            }
            try {
                return JqNumber.of(new BigDecimal(raw));
            } catch (NumberFormatException e) {
                return allowDeferred ? JqString.deferredBytes(buf, start, end, false)
                        : JqString.of(raw);
            }
        }
        return JqNumber.of(dv);
    }

    private static boolean exceedsSafeDecimalBounds(String raw) {
        int len = raw.length();
        if (len > 1_000) return true;
        int eIdx = raw.indexOf('e');
        if (eIdx < 0) eIdx = raw.indexOf('E');
        if (eIdx >= 0) {
            int p = eIdx + 1;
            if (p < len && (raw.charAt(p) == '+' || raw.charAt(p) == '-')) p++;
            while (p + 1 < len && raw.charAt(p) == '0') p++;
            if (len - p > 5) return true;
            long exp = 0;
            for (int i = p; i < len; i++) {
                int d = raw.charAt(i) - '0';
                if (d < 0 || d > 9) return true;
                exp = exp * 10 + d;
            }
            if (exp > 10_000) return true;
        }
        return false;
    }

    // ========================================================================
    //  Helpers
    // ========================================================================

    private Frame ensureFrame(int idx) {
        if (idx >= stack.length) {
            stack = Arrays.copyOf(stack, Math.min(stack.length * 2, maxDepth));
        }
        Frame f = stack[idx];
        if (f == null) {
            f = new Frame();
            stack[idx] = f;
        }
        return f;
    }

    private void skipXmlWs() {
        byte[] d = this.d;
        int end = this.end;
        int p = pos;
        while (p < end && isXmlWs(d[p])) p++;
        pos = p;
    }

    private static boolean isXmlWs(byte b) {
        return b == ' ' || b == '\n' || b == '\r' || b == '\t';
    }

    private boolean startsWith(int offset, String ascii) {
        int len = ascii.length();
        if (offset + len > end) return false;
        for (int i = 0; i < len; i++) {
            if (d[offset + i] != (byte) ascii.charAt(i)) return false;
        }
        return true;
    }

    private void checkNonCharacterEf(int p) {
        if (p + 2 < end && d[p + 1] == (byte) 0xBF
                && (d[p + 2] == (byte) 0xBE || d[p + 2] == (byte) 0xBF)) {
            throw error("Illegal XML character (U+FFFE/U+FFFF)", p);
        }
    }

    private int decodeUtf8At(int p) {
        byte[] d = this.d;
        int b0 = d[p] & 0xFF;
        if (b0 < 0xE0) {
            return ((b0 & 0x1F) << 6) | (d[p + 1] & 0x3F);
        }
        if (b0 < 0xF0) {
            return ((b0 & 0x0F) << 12) | ((d[p + 1] & 0x3F) << 6) | (d[p + 2] & 0x3F);
        }
        return ((b0 & 0x07) << 18) | ((d[p + 1] & 0x3F) << 12)
                | ((d[p + 2] & 0x3F) << 6) | (d[p + 3] & 0x3F);
    }

    private static int utf8Len(byte lead) {
        int b = lead & 0xFF;
        if (b < 0xE0) return 2;
        if (b < 0xF0) return 3;
        return 4;
    }

    private static boolean isValidXmlChar(int cp) {
        return cp == 0x9 || cp == 0xA || cp == 0xD
                || (cp >= 0x20 && cp <= 0xD7FF)
                || (cp >= 0xE000 && cp <= 0xFFFD)
                || (cp >= 0x10000 && cp <= 0x10FFFF);
    }

    private static boolean isXmlNameStartChar(int c) {
        return c == ':'
                || (c >= 'A' && c <= 'Z')
                || c == '_'
                || (c >= 'a' && c <= 'z')
                || (c >= 0xC0 && c <= 0xD6)
                || (c >= 0xD8 && c <= 0xF6)
                || (c >= 0xF8 && c <= 0x2FF)
                || (c >= 0x370 && c <= 0x37D)
                || (c >= 0x37F && c <= 0x1FFF)
                || (c >= 0x200C && c <= 0x200D)
                || (c >= 0x2070 && c <= 0x218F)
                || (c >= 0x2C00 && c <= 0x2FEF)
                || (c >= 0x3001 && c <= 0xD7FF)
                || (c >= 0xF900 && c <= 0xFDCF)
                || (c >= 0xFDF0 && c <= 0xFFFD)
                || (c >= 0x10000 && c <= 0xEFFFF);
    }

    private static boolean isXmlNameChar(int c) {
        return isXmlNameStartChar(c)
                || c == '-'
                || c == '.'
                || (c >= '0' && c <= '9')
                || c == 0xB7
                || (c >= 0x0300 && c <= 0x036F)
                || (c >= 0x203F && c <= 0x2040);
    }

    private static int hexDigit(byte b) {
        if (b >= '0' && b <= '9') return b - '0';
        if (b >= 'a' && b <= 'f') return b - 'a' + 10;
        if (b >= 'A' && b <= 'F') return b - 'A' + 10;
        return -1;
    }

    private int appendScratchByte(int out, byte b) {
        if (out >= scratch.length) {
            scratch = Arrays.copyOf(scratch, scratch.length * 2);
        }
        scratch[out] = b;
        return out + 1;
    }

    private int appendScratch(int out, byte[] src, int off, int len) {
        if (out + len > scratch.length) {
            int cap = scratch.length;
            while (cap < out + len) cap *= 2;
            scratch = Arrays.copyOf(scratch, cap);
        }
        System.arraycopy(src, off, scratch, out, len);
        return out + len;
    }

    private int appendUtf8CodePoint(int out, int cp) {
        if (cp < 0x80) {
            return appendScratchByte(out, (byte) cp);
        }
        if (cp < 0x800) {
            if (out + 2 > scratch.length) scratch = Arrays.copyOf(scratch, Math.max(scratch.length * 2, out + 2));
            scratch[out] = (byte) (0xC0 | (cp >> 6));
            scratch[out + 1] = (byte) (0x80 | (cp & 0x3F));
            return out + 2;
        }
        if (cp < 0x10000) {
            if (out + 3 > scratch.length) scratch = Arrays.copyOf(scratch, Math.max(scratch.length * 2, out + 3));
            scratch[out] = (byte) (0xE0 | (cp >> 12));
            scratch[out + 1] = (byte) (0x80 | ((cp >> 6) & 0x3F));
            scratch[out + 2] = (byte) (0x80 | (cp & 0x3F));
            return out + 3;
        }
        if (out + 4 > scratch.length) scratch = Arrays.copyOf(scratch, Math.max(scratch.length * 2, out + 4));
        scratch[out] = (byte) (0xF0 | (cp >> 18));
        scratch[out + 1] = (byte) (0x80 | ((cp >> 12) & 0x3F));
        scratch[out + 2] = (byte) (0x80 | ((cp >> 6) & 0x3F));
        scratch[out + 3] = (byte) (0x80 | (cp & 0x3F));
        return out + 4;
    }

    private JqXmlException error(String message, int errorPos) {
        return errorAt(d, docStart, errorPos, message, message);
    }

    private JqXmlException error(String message, String safeReason, int errorPos) {
        return errorAt(d, docStart, errorPos, message, safeReason);
    }

    private static JqXmlException errorAt(byte[] d, int docStart, int errorPos, String message) {
        return errorAt(d, docStart, errorPos, message, message);
    }

    private static JqXmlException errorAt(byte[] d, int docStart, int errorPos,
                                          String message, String safeReason) {
        int line = 1;
        int col = 1;
        int limit = Math.min(errorPos, d.length);
        for (int i = docStart; i < limit; i++) {
            byte b = d[i];
            if (b == '\r') {
                line++;
                col = 1;
                if (i + 1 < limit && d[i + 1] == '\n') i++;
            } else if (b == '\n') {
                line++;
                col = 1;
            } else if ((b & 0xC0) != 0x80) {
                // Count UTF-8 characters (skip continuation bytes)
                col++;
            }
        }
        return new JqXmlException(message, safeReason, line, col, null);
    }

    // ========================================================================
    //  Flat reusable element Frame (no LinkedHashMap, no Entry churn)
    // ========================================================================

    private static final class Frame {
        String name;
        int nameStart;
        int nameEnd;
        int nsMark;

        // Depth-indexed 2-slot schema cache keyed by element name: handles
        // alternating sibling object types at the same depth (e.g. <meta> + <steps>)
        String prevName0;
        String[] prevKeys0;
        String prevName1;
        String[] prevKeys1;
        String[] activePrevKeys;

        // Flat attribute arrays
        String[] attrKeys;
        JqValue[] attrVals;
        int attrCount;
        // Optional open-addressed hash set when attrCount >= ATTR_HASH_THRESHOLD
        private static final int ATTR_HASH_THRESHOLD = 16;
        private static final int ATTR_HASH_SEED = new java.util.Random().nextInt();
        String[] attrHashKeys;
        int attrHashSize;
        boolean attrHashActive;

        // Flat child arrays (kidVals holds JqValue or JqArray.ArrayBuilder)
        String[] kidKeys;
        Object[] kidVals;
        int kidCount;
        // Optional open-addressed hash table when kidCount > KID_HASH_THRESHOLD
        int[] kidHash;
        boolean kidHashActive;

        // Text accumulation: 0 = empty, 1 = single clean slice in d, 2 = buffered in textBuf
        int textMode;
        int textSliceStart;
        int textSliceEnd;
        byte[] textBuf;
        int textLen;
        boolean hasNonWs;
        boolean jsonClean;

        String[] prevKeysFor(String elemName) {
            if (prevName0 == elemName) return prevKeys0;
            if (prevName1 == elemName) return prevKeys1;
            return null;
        }

        void recordPrevKeys(String elemName, String[] keys) {
            if (prevName0 == elemName || prevName0 == null) {
                prevName0 = elemName;
                prevKeys0 = keys;
            } else if (prevName1 == elemName || prevName1 == null) {
                prevName1 = elemName;
                prevKeys1 = keys;
            } else {
                // Shift slot 0 -> slot 1, insert new at slot 0
                prevName1 = prevName0;
                prevKeys1 = prevKeys0;
                prevName0 = elemName;
                prevKeys0 = keys;
            }
        }

        void clearAttrs() {
            this.attrCount = 0;
            this.attrHashActive = false;
            this.attrHashSize = 0;
        }

        void reset(String name, int nameStart, int nameEnd, int nsMark) {
            clearAttrs();
            resetKeepAttrs(name, nameStart, nameEnd, nsMark);
        }

        /**
         * Check whether {@code key} duplicates an existing attribute in {@code attrKeys[0..curCount-1]}
         * and record it in the promoted hash set once {@code curCount >= ATTR_HASH_THRESHOLD}.
         * Returns {@code true} if unique, {@code false} if duplicate.
         */
        boolean checkAndRecordAttr(String key, int curCount) {
            if (!attrHashActive) {
                if (curCount < ATTR_HASH_THRESHOLD) {
                    String[] aKeys = this.attrKeys;
                    for (int i = 0; i < curCount; i++) {
                        String existing = aKeys[i];
                        if (existing == key || existing.equals(key)) return false;
                    }
                    return true;
                }
                buildAttrHash(curCount);
            }
            return insertAttrHash(key);
        }

        private void buildAttrHash(int count) {
            int cap = 64;
            while (cap < count * 2) cap <<= 1;
            String[] table = this.attrHashKeys;
            if (table == null || table.length < cap) {
                table = new String[cap];
                this.attrHashKeys = table;
            } else {
                Arrays.fill(table, null);
            }
            int mask = table.length - 1;
            String[] aKeys = this.attrKeys;
            for (int i = 0; i < count; i++) {
                String k = aKeys[i];
                int slot = attrMix(k) & mask;
                while (table[slot] != null) slot = (slot + 1) & mask;
                table[slot] = k;
            }
            this.attrHashSize = count;
            this.attrHashActive = true;
        }

        private boolean insertAttrHash(String key) {
            String[] table = this.attrHashKeys;
            if ((attrHashSize + 1) * 4 >= table.length * 3) {
                String[] grown = new String[table.length << 1];
                int gMask = grown.length - 1;
                for (String existing : table) {
                    if (existing != null) {
                        int s = attrMix(existing) & gMask;
                        while (grown[s] != null) s = (s + 1) & gMask;
                        grown[s] = existing;
                    }
                }
                table = grown;
                this.attrHashKeys = grown;
            }
            int mask = table.length - 1;
            int slot = attrMix(key) & mask;
            while (true) {
                String existing = table[slot];
                if (existing == null) {
                    table[slot] = key;
                    attrHashSize++;
                    return true;
                }
                if (existing == key || existing.equals(key)) {
                    return false;
                }
                slot = (slot + 1) & mask;
            }
        }

        private static int attrMix(String key) {
            int h = key.hashCode() ^ ATTR_HASH_SEED;
            h ^= h >>> 16;
            h *= 0x7FEB352D;
            h ^= h >>> 15;
            return h;
        }

        void resetKeepAttrs(String name, int nameStart, int nameEnd, int nsMark) {
            this.name = name;
            this.nameStart = nameStart;
            this.nameEnd = nameEnd;
            this.nsMark = nsMark;
            this.activePrevKeys = prevKeysFor(name);
            this.kidCount = 0;
            this.kidHashActive = false;
            this.textMode = 0;
            this.textLen = 0;
            this.hasNonWs = false;
            this.jsonClean = true;
        }

        void ensureAttrCapacity(int needed) {
            if (attrKeys == null) {
                int cap = Math.max(8, needed);
                attrKeys = new String[cap];
                attrVals = new JqValue[cap];
            } else if (attrKeys.length < needed) {
                int cap = Math.max(attrKeys.length * 2, needed);
                attrKeys = Arrays.copyOf(attrKeys, cap);
                attrVals = Arrays.copyOf(attrVals, cap);
            }
        }

        void addKid(String key, JqValue child) {
            int kc = kidCount;
            if (kc == 0) {
                if (kidKeys == null) {
                    kidKeys = new String[8];
                    kidVals = new Object[8];
                }
                kidKeys[0] = key;
                kidVals[0] = child;
                kidCount = 1;
                return;
            }
            // Fast path: matches the most recently added child (repeated siblings like <item>)
            int last = kc - 1;
            String lastKey = kidKeys[last];
            if (lastKey == key || lastKey.equals(key)) {
                appendRepeated(last, child);
                return;
            }
            // Lookup existing key (linear == / equals scan for small elements, hash index beyond)
            int idx;
            if (kidHashActive) {
                idx = findKidHash(key);
            } else {
                idx = -1;
                for (int i = 0; i < last; i++) {
                    String k = kidKeys[i];
                    if (k == key || k.equals(key)) {
                        idx = i;
                        break;
                    }
                }
            }
            if (idx >= 0) {
                appendRepeated(idx, child);
                return;
            }
            // Append new distinct child key
            if (kc == kidKeys.length) {
                int nextCap = kidKeys.length * 2;
                kidKeys = Arrays.copyOf(kidKeys, nextCap);
                kidVals = Arrays.copyOf(kidVals, nextCap);
            }
            kidKeys[kc] = key;
            kidVals[kc] = child;
            kidCount = kc + 1;
            if (kidHashActive) {
                insertKidHash(key, kc);
            } else if (kidCount > KID_HASH_THRESHOLD) {
                buildKidHash();
            }
        }

        private void appendRepeated(int idx, JqValue child) {
            Object existing = kidVals[idx];
            if (existing instanceof JqArray.ArrayBuilder ab) {
                ab.add(child);
            } else {
                JqArray.ArrayBuilder ab = JqArray.arrayBuilder(4);
                ab.add((JqValue) existing);
                ab.add(child);
                kidVals[idx] = ab;
            }
        }

        private void buildKidHash() {
            int cap = 64;
            while (cap < kidCount * 2) cap <<= 1;
            if (kidHash == null || kidHash.length < cap) {
                kidHash = new int[cap];
            }
            Arrays.fill(kidHash, -1);
            int mask = kidHash.length - 1;
            for (int i = 0; i < kidCount; i++) {
                int slot = kidKeys[i].hashCode() & mask;
                while (kidHash[slot] >= 0) slot = (slot + 1) & mask;
                kidHash[slot] = i;
            }
            kidHashActive = true;
        }

        private int findKidHash(String key) {
            int[] table = kidHash;
            int mask = table.length - 1;
            int slot = key.hashCode() & mask;
            while (true) {
                int idx = table[slot];
                if (idx < 0) return -1;
                String k = kidKeys[idx];
                if (k == key || k.equals(key)) return idx;
                slot = (slot + 1) & mask;
            }
        }

        private void insertKidHash(String key, int idx) {
            if (kidCount * 2 > kidHash.length) {
                buildKidHash();
                return;
            }
            int mask = kidHash.length - 1;
            int slot = key.hashCode() & mask;
            while (kidHash[slot] >= 0) slot = (slot + 1) & mask;
            kidHash[slot] = idx;
        }

        void appendSlice(byte[] d, int s, int e) {
            int len = e - s;
            if (len <= 0) return;
            if (textMode == 0) {
                textSliceStart = s;
                textSliceEnd = e;
                textMode = 1;
                return;
            }
            if (textMode == 1) {
                promoteSlice(d);
            }
            ensureTextBuf(textLen + len);
            System.arraycopy(d, s, textBuf, textLen, len);
            textLen += len;
        }

        void appendBytes(byte[] d, byte[] src, int off, int len) {
            if (len <= 0) return;
            if (textMode == 1) {
                promoteSlice(d);
            } else if (textMode == 0) {
                textMode = 2;
            }
            ensureTextBuf(textLen + len);
            System.arraycopy(src, off, textBuf, textLen, len);
            textLen += len;
        }

        void appendByte(byte[] d, byte b) {
            if (textMode == 1) {
                promoteSlice(d);
            } else if (textMode == 0) {
                textMode = 2;
            }
            ensureTextBuf(textLen + 1);
            textBuf[textLen++] = b;
        }

        private void promoteSlice(byte[] d) {
            int sliceLen = textSliceEnd - textSliceStart;
            ensureTextBuf(sliceLen);
            System.arraycopy(d, textSliceStart, textBuf, 0, sliceLen);
            textLen = sliceLen;
            textMode = 2;
        }

        private void ensureTextBuf(int needed) {
            if (textBuf == null) {
                textBuf = new byte[Math.max(64, needed)];
            } else if (textBuf.length < needed) {
                int cap = textBuf.length;
                while (cap < needed) cap *= 2;
                textBuf = Arrays.copyOf(textBuf, cap);
            }
        }
    }
}
