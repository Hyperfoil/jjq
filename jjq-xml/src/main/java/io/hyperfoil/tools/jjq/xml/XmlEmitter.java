package io.hyperfoil.tools.jjq.xml;

import io.hyperfoil.tools.jjq.value.BytOutput;
import io.hyperfoil.tools.jjq.value.HybridPool;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqBoolean;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;

/**
 * {@link JqValue} to XML emission (issues #169, #321).
 *
 * <p>Inverse of the parser mapping for the common subset: {@code @}-prefixed
 * keys become attributes (including retained {@code @xmlns} declarations),
 * {@code #text} becomes character content, other keys become child elements,
 * and arrays become repeated elements. Mixed content emits attributes, then
 * text, then children — deterministic, but order across text and children is
 * not preserved. No XML declaration is written.</p>
 */
final class XmlEmitter {

    private static final int MAX_RETAINED_SB_CAP = 1024 * 1024;
    private static final int VALIDATED_CACHE_DEPTHS = 16;

    private static final HybridPool<StringBuilder> SB_POOL =
            new HybridPool<>(() -> new StringBuilder(1024), sb -> sb.capacity() <= MAX_RETAINED_SB_CAP);

    private static final HybridPool<JqObject[]> VALIDATED_POOL =
            new HybridPool<>(() -> new JqObject[VALIDATED_CACHE_DEPTHS * 2], arr -> true);

    private static final boolean[] ASCII_NAME_START = new boolean[128];
    private static final boolean[] ASCII_NAME_CHAR = new boolean[128];

    private static final byte[] ESC_AMP = {'&', 'a', 'm', 'p', ';'};
    private static final byte[] ESC_LT = {'&', 'l', 't', ';'};
    private static final byte[] ESC_GT = {'&', 'g', 't', ';'};
    private static final byte[] ESC_QUOT = {'&', 'q', 'u', 'o', 't', ';'};
    private static final byte[] CLOSE_SELF = {'/', '>'};
    private static final byte[] CLOSE_OPEN = {'<', '/'};
    private static final byte[] ATTR_EQ_QUOTE = {'=', '"'};

    static {
        ASCII_NAME_START[':'] = true;
        ASCII_NAME_START['_'] = true;
        for (int c = 'A'; c <= 'Z'; c++) ASCII_NAME_START[c] = true;
        for (int c = 'a'; c <= 'z'; c++) ASCII_NAME_START[c] = true;
        System.arraycopy(ASCII_NAME_START, 0, ASCII_NAME_CHAR, 0, 128);
        ASCII_NAME_CHAR['-'] = true;
        ASCII_NAME_CHAR['.'] = true;
        for (int c = '0'; c <= '9'; c++) ASCII_NAME_CHAR[c] = true;
    }

    private XmlEmitter() {}

    static String toXml(JqValue value) {
        if (!(value instanceof JqObject root) || root.size() != 1) {
            throw new JqXmlException("XML needs a single root element object");
        }
        int estimate = value.estimatedSizeInBytes();
        if (estimate > MAX_RETAINED_SB_CAP) {
            StringBuilder sb = new StringBuilder(estimate + (estimate >>> 3));
            JqObject[] validated = VALIDATED_POOL.acquireExclusive();
            try {
                appendElement(sb, root.keyAt(0), root.valueAt(0), validated, 0);
                return sb.toString();
            } finally {
                Arrays.fill(validated, null);
                VALIDATED_POOL.releaseExclusive(validated);
            }
        }
        StringBuilder sb = SB_POOL.acquireExclusive();
        JqObject[] validated = VALIDATED_POOL.acquireExclusive();
        try {
            sb.setLength(0);
            if (estimate > 1 && estimate > sb.capacity()) {
                sb.ensureCapacity(Math.min(MAX_RETAINED_SB_CAP, estimate + (estimate >>> 3)));
            }
            appendElement(sb, root.keyAt(0), root.valueAt(0), validated, 0);
            return sb.toString();
        } finally {
            Arrays.fill(validated, null);
            VALIDATED_POOL.releaseExclusive(validated);
            SB_POOL.releaseExclusive(sb);
        }
    }

    static byte[] toXmlBytes(JqValue value) {
        if (!(value instanceof JqObject root) || root.size() != 1) {
            throw new JqXmlException("XML needs a single root element object");
        }
        BytOutput out = JqValues.acquireByteBufferFor(value.estimatedSizeInBytes());
        JqObject[] validated = VALIDATED_POOL.acquireExclusive();
        boolean ok = false;
        try {
            appendElementBytes(out, root.keyAt(0), root.valueAt(0), validated, 0);
            ok = true;
            return JqValues.releaseByteBuffer(out);
        } finally {
            Arrays.fill(validated, null);
            VALIDATED_POOL.releaseExclusive(validated);
            if (!ok) JqValues.discardByteBuffer(out);
        }
    }

    static void toXml(JqValue value, OutputStream os) throws IOException {
        if (!(value instanceof JqObject root) || root.size() != 1) {
            throw new JqXmlException("XML needs a single root element object");
        }
        BytOutput out = JqValues.acquireByteBufferFor(value.estimatedSizeInBytes());
        JqObject[] validated = VALIDATED_POOL.acquireExclusive();
        boolean written = false;
        try {
            appendElementBytes(out, root.keyAt(0), root.valueAt(0), validated, 0);
            written = true;
            JqValues.writeByteBuffer(out, os);
        } finally {
            Arrays.fill(validated, null);
            VALIDATED_POOL.releaseExclusive(validated);
            if (!written) JqValues.discardByteBuffer(out);
        }
    }

    static void toXml(JqValue value, BytOutput out) {
        if (!(value instanceof JqObject root) || root.size() != 1) {
            throw new JqXmlException("XML needs a single root element object");
        }
        JqObject[] validated = VALIDATED_POOL.acquireExclusive();
        try {
            appendElementBytes(out, root.keyAt(0), root.valueAt(0), validated, 0);
        } finally {
            Arrays.fill(validated, null);
            VALIDATED_POOL.releaseExclusive(validated);
        }
    }

    // ========================================================================
    //  StringBuilder emission
    // ========================================================================

    private static void appendElement(StringBuilder sb, String name, JqValue value,
                                      JqObject[] validated, int depth) {
        requireXmlName(name, 0, "element");
        appendElementValidated(sb, name, value, validated, depth);
    }

    private static void appendElementValidated(StringBuilder sb, String name, JqValue value,
                                               JqObject[] validated, int depth) {
        switch (value) {
            case JqNull ignored -> sb.append('<').append(name).append("/>");
            case JqString s -> {
                sb.append('<').append(name).append('>');
                escapeText(sb, s.stringValue());
                sb.append("</").append(name).append('>');
            }
            case JqNumber n -> {
                sb.append('<').append(name).append('>');
                n.appendTo(sb);
                sb.append("</").append(name).append('>');
            }
            case JqBoolean b -> sb.append('<').append(name).append('>')
                    .append(b.booleanValue() ? "true" : "false")
                    .append("</").append(name).append('>');
            case JqArray arr -> {
                for (int i = 0, n = arr.size(); i < n; i++) {
                    appendElementValidated(sb, name, arr.getElement(i), validated, depth);
                }
            }
            case JqObject obj -> appendObject(sb, name, obj, validated, depth);
        }
    }

    private static void appendObject(StringBuilder sb, String name, JqObject obj,
                                     JqObject[] validated, int depth) {
        sb.append('<').append(name);
        int size = obj.size();
        boolean keysValid = isKeysValidated(validated, depth, obj);
        int firstBody = -1;
        boolean attrsAfterBody = false;
        for (int i = 0; i < size; i++) {
            String key = obj.keyAt(i);
            JqValue field = obj.valueAt(i);
            if (isAttribute(key, field)) {
                if (!keysValid) requireXmlName(key, 1, "attribute");
                if (firstBody >= 0) attrsAfterBody = true;
                sb.append(' ').append(key, 1, key.length()).append("=\"");
                escapeAttribute(sb, field.stringValue());
                sb.append('"');
            } else if (firstBody < 0) {
                firstBody = i;
            }
        }
        if (firstBody < 0) {
            sb.append("/>");
            if (!keysValid) recordKeysValidated(validated, depth, obj);
            return;
        }
        sb.append('>');
        int nextDepth = depth + 1;
        for (int i = firstBody; i < size; i++) {
            String key = obj.keyAt(i);
            JqValue field = obj.valueAt(i);
            if (attrsAfterBody && isAttribute(key, field)) continue;
            if (!key.isEmpty()) {
                char c0 = key.charAt(0);
                if (c0 == '#' && key.equals("#text")) {
                    if (!field.isString()) {
                        throw new JqXmlException("Non-scalar #text for <" + name + ">");
                    }
                    escapeText(sb, field.stringValue());
                    continue;
                }
                if (c0 == '@') {
                    throw new JqXmlException("Key \"" + key + "\" is not representable in XML");
                }
            }
            if (!keysValid) requireXmlName(key, 0, "element");
            if (field instanceof JqArray arr) {
                for (int j = 0, n = arr.size(); j < n; j++) {
                    appendElementValidated(sb, key, arr.getElement(j), validated, nextDepth);
                }
            } else {
                appendElementValidated(sb, key, field, validated, nextDepth);
            }
        }
        sb.append("</").append(name).append('>');
        if (!keysValid) recordKeysValidated(validated, depth, obj);
    }

    // ========================================================================
    //  BytOutput direct UTF-8 emission (zero intermediate String)
    // ========================================================================

    private static void appendElementBytes(BytOutput out, String name, JqValue value,
                                           JqObject[] validated, int depth) {
        requireXmlName(name, 0, "element");
        appendElementValidatedBytes(out, name, value, validated, depth);
    }

    private static void appendElementValidatedBytes(BytOutput out, String name, JqValue value,
                                                    JqObject[] validated, int depth) {
        switch (value) {
            case JqNull ignored -> {
                out.writeByte('<');
                out.writeUTF8(name);
                out.writeBytes(CLOSE_SELF);
            }
            case JqString s -> {
                out.writeByte('<');
                out.writeUTF8(name);
                out.writeByte('>');
                escapeTextBytes(out, s.stringValue());
                out.writeBytes(CLOSE_OPEN);
                out.writeUTF8(name);
                out.writeByte('>');
            }
            case JqNumber n -> {
                out.writeByte('<');
                out.writeUTF8(name);
                out.writeByte('>');
                n.appendToBytes(out);
                out.writeBytes(CLOSE_OPEN);
                out.writeUTF8(name);
                out.writeByte('>');
            }
            case JqBoolean b -> {
                out.writeByte('<');
                out.writeUTF8(name);
                out.writeByte('>');
                if (b.booleanValue()) out.writeTrue();
                else out.writeFalse();
                out.writeBytes(CLOSE_OPEN);
                out.writeUTF8(name);
                out.writeByte('>');
            }
            case JqArray arr -> {
                for (int i = 0, n = arr.size(); i < n; i++) {
                    appendElementValidatedBytes(out, name, arr.getElement(i), validated, depth);
                }
            }
            case JqObject obj -> appendObjectBytes(out, name, obj, validated, depth);
        }
    }

    private static void appendObjectBytes(BytOutput out, String name, JqObject obj,
                                          JqObject[] validated, int depth) {
        out.writeByte('<');
        out.writeUTF8(name);
        int size = obj.size();
        boolean keysValid = isKeysValidated(validated, depth, obj);
        int firstBody = -1;
        boolean attrsAfterBody = false;
        for (int i = 0; i < size; i++) {
            String key = obj.keyAt(i);
            JqValue field = obj.valueAt(i);
            if (isAttribute(key, field)) {
                if (!keysValid) requireXmlName(key, 1, "attribute");
                if (firstBody >= 0) attrsAfterBody = true;
                out.writeByte(' ');
                writeUtf8Range(out, key, 1, key.length());
                out.writeBytes(ATTR_EQ_QUOTE);
                escapeAttributeBytes(out, field.stringValue());
                out.writeByte('"');
            } else if (firstBody < 0) {
                firstBody = i;
            }
        }
        if (firstBody < 0) {
            out.writeBytes(CLOSE_SELF);
            if (!keysValid) recordKeysValidated(validated, depth, obj);
            return;
        }
        out.writeByte('>');
        int nextDepth = depth + 1;
        for (int i = firstBody; i < size; i++) {
            String key = obj.keyAt(i);
            JqValue field = obj.valueAt(i);
            if (attrsAfterBody && isAttribute(key, field)) continue;
            if (!key.isEmpty()) {
                char c0 = key.charAt(0);
                if (c0 == '#' && key.equals("#text")) {
                    if (!field.isString()) {
                        throw new JqXmlException("Non-scalar #text for <" + name + ">");
                    }
                    escapeTextBytes(out, field.stringValue());
                    continue;
                }
                if (c0 == '@') {
                    throw new JqXmlException("Key \"" + key + "\" is not representable in XML");
                }
            }
            if (!keysValid) requireXmlName(key, 0, "element");
            if (field instanceof JqArray arr) {
                for (int j = 0, n = arr.size(); j < n; j++) {
                    appendElementValidatedBytes(out, key, arr.getElement(j), validated, nextDepth);
                }
            } else {
                appendElementValidatedBytes(out, key, field, validated, nextDepth);
            }
        }
        out.writeBytes(CLOSE_OPEN);
        out.writeUTF8(name);
        out.writeByte('>');
        if (!keysValid) recordKeysValidated(validated, depth, obj);
    }

    private static boolean isKeysValidated(JqObject[] validated, int depth, JqObject obj) {
        if (depth >= VALIDATED_CACHE_DEPTHS) return false;
        int base = depth << 1;
        JqObject v0 = validated[base];
        if (v0 != null && obj.sharesKeysWith(v0)) return true;
        JqObject v1 = validated[base + 1];
        return v1 != null && obj.sharesKeysWith(v1);
    }

    private static void recordKeysValidated(JqObject[] validated, int depth, JqObject obj) {
        if (depth >= VALIDATED_CACHE_DEPTHS) return;
        int base = depth << 1;
        if (validated[base] == null) {
            validated[base] = obj;
        } else {
            validated[base + 1] = validated[base];
            validated[base] = obj;
        }
    }

    private static void escapeTextBytes(BytOutput out, String text) {
        int len = text.length();
        int last = 0;
        for (int i = 0; i < len; i++) {
            byte[] esc;
            switch (text.charAt(i)) {
                case '&' -> esc = ESC_AMP;
                case '<' -> esc = ESC_LT;
                case '>' -> esc = ESC_GT;
                default -> { continue; }
            }
            if (i > last) writeUtf8Range(out, text, last, i);
            out.writeBytes(esc);
            last = i + 1;
        }
        if (last == 0) {
            out.writeUTF8(text);
        } else if (last < len) {
            writeUtf8Range(out, text, last, len);
        }
    }

    private static void escapeAttributeBytes(BytOutput out, String value) {
        int len = value.length();
        int last = 0;
        for (int i = 0; i < len; i++) {
            byte[] esc;
            switch (value.charAt(i)) {
                case '&' -> esc = ESC_AMP;
                case '<' -> esc = ESC_LT;
                case '>' -> esc = ESC_GT;
                case '"' -> esc = ESC_QUOT;
                default -> { continue; }
            }
            if (i > last) writeUtf8Range(out, value, last, i);
            out.writeBytes(esc);
            last = i + 1;
        }
        if (last == 0) {
            out.writeUTF8(value);
        } else if (last < len) {
            writeUtf8Range(out, value, last, len);
        }
    }

    /** Write {@code s[start..end)} as UTF-8 into {@code out} without allocating a substring. */
    private static void writeUtf8Range(BytOutput out, String s, int start, int end) {
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                out.writeByte(c);
            } else if (c < 0x800) {
                out.writeByte(0xC0 | (c >> 6));
                out.writeByte(0x80 | (c & 0x3F));
            } else if (Character.isHighSurrogate(c) && i + 1 < end
                    && Character.isLowSurrogate(s.charAt(i + 1))) {
                int cp = Character.toCodePoint(c, s.charAt(++i));
                out.writeByte(0xF0 | (cp >> 18));
                out.writeByte(0x80 | ((cp >> 12) & 0x3F));
                out.writeByte(0x80 | ((cp >> 6) & 0x3F));
                out.writeByte(0x80 | (cp & 0x3F));
            } else {
                out.writeByte(0xE0 | (c >> 12));
                out.writeByte(0x80 | ((c >> 6) & 0x3F));
                out.writeByte(0x80 | (c & 0x3F));
            }
        }
    }

    // ========================================================================
    //  XML Name validation & StringBuilder escaping
    // ========================================================================

    /**
     * Validate an XML 1.0 Name production ({@code NameStartChar (NameChar)*})
     * starting at {@code start} in {@code name}. XML names cannot be escaped
     * or quoted, so rejecting invalid names is the only safe emission behavior.
     */
    private static void requireXmlName(String name, int start, String kind) {
        if (name == null || start >= name.length()) {
            throw invalidName(name, start, kind);
        }
        int len = name.length();
        char c0 = name.charAt(start);
        int i;
        if (c0 < 128) {
            if (!ASCII_NAME_START[c0]) throw invalidName(name, start, kind);
            i = start + 1;
        } else {
            int cp = name.codePointAt(start);
            if (!isNameStartChar(cp)) throw invalidName(name, start, kind);
            i = start + Character.charCount(cp);
        }
        while (i < len) {
            char c = name.charAt(i);
            if (c < 128) {
                if (!ASCII_NAME_CHAR[c]) throw invalidName(name, start, kind);
                i++;
            } else {
                int cp = name.codePointAt(i);
                if (!isNameChar(cp)) throw invalidName(name, start, kind);
                i += Character.charCount(cp);
            }
        }
    }

    private static JqXmlException invalidName(String name, int start, String kind) {
        String display = (name == null || start == 0) ? name : name.substring(start);
        return new JqXmlException("Invalid XML " + kind + " name: \"" + display + "\"");
    }

    private static boolean isNameStartChar(int c) {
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

    private static boolean isNameChar(int c) {
        return isNameStartChar(c)
                || c == '-'
                || c == '.'
                || (c >= '0' && c <= '9')
                || c == 0xB7
                || (c >= 0x0300 && c <= 0x036F)
                || (c >= 0x203F && c <= 0x2040);
    }

    private static boolean isAttribute(String key, JqValue field) {
        return key.length() > 1 && key.charAt(0) == '@' && field.isString();
    }

    private static void escapeText(StringBuilder sb, String text) {
        int len = text.length();
        int last = 0;
        for (int i = 0; i < len; i++) {
            String esc;
            switch (text.charAt(i)) {
                case '&' -> esc = "&amp;";
                case '<' -> esc = "&lt;";
                case '>' -> esc = "&gt;";
                default -> { continue; }
            }
            if (i > last) sb.append(text, last, i);
            sb.append(esc);
            last = i + 1;
        }
        if (last == 0) {
            sb.append(text);
        } else if (last < len) {
            sb.append(text, last, len);
        }
    }

    private static void escapeAttribute(StringBuilder sb, String value) {
        int len = value.length();
        int last = 0;
        for (int i = 0; i < len; i++) {
            String esc;
            switch (value.charAt(i)) {
                case '&' -> esc = "&amp;";
                case '<' -> esc = "&lt;";
                case '>' -> esc = "&gt;";
                case '"' -> esc = "&quot;";
                default -> { continue; }
            }
            if (i > last) sb.append(value, last, i);
            sb.append(esc);
            last = i + 1;
        }
        if (last == 0) {
            sb.append(value);
        } else if (last < len) {
            sb.append(value, last, len);
        }
    }
}
