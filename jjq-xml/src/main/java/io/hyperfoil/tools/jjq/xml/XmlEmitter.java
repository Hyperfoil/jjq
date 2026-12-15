package io.hyperfoil.tools.jjq.xml;

import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqBoolean;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;

/**
 * {@link JqValue} to XML emission (issue #169).
 *
 * <p>Inverse of the parser mapping for the common subset: {@code @}-prefixed
 * keys become attributes (including retained {@code @xmlns} declarations),
 * {@code #text} becomes character content, other keys become child elements,
 * and arrays become repeated elements. Mixed content emits attributes, then
 * text, then children — deterministic, but order across text and children is
 * not preserved. No XML declaration is written.</p>
 */
final class XmlEmitter {

    private static final boolean[] ASCII_NAME_START = new boolean[128];
    private static final boolean[] ASCII_NAME_CHAR = new boolean[128];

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
        StringBuilder sb = new StringBuilder(256);
        appendElement(sb, root.keyAt(0), root.valueAt(0));
        return sb.toString();
    }

    private static void appendElement(StringBuilder sb, String name, JqValue value) {
        requireXmlName(name, 0, "element");
        appendElementValidated(sb, name, value);
    }

    private static void appendElementValidated(StringBuilder sb, String name, JqValue value) {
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
                for (int i = 0; i < arr.size(); i++) {
                    appendElementValidated(sb, name, arr.getElement(i));
                }
            }
            case JqObject obj -> appendObject(sb, name, obj);
        }
    }

    private static void appendObject(StringBuilder sb, String name, JqObject obj) {
        sb.append('<').append(name);
        int size = obj.size();
        int firstBody = -1;
        for (int i = 0; i < size; i++) {
            String key = obj.keyAt(i);
            JqValue field = obj.valueAt(i);
            if (isAttribute(key, field)) {
                requireXmlName(key, 1, "attribute");
                sb.append(' ').append(key, 1, key.length()).append("=\"");
                escapeAttribute(sb, field.stringValue());
                sb.append('"');
            } else if (firstBody < 0) {
                firstBody = i;
            }
        }
        if (firstBody < 0) {
            sb.append("/>");
            return;
        }
        sb.append('>');
        for (int i = firstBody; i < size; i++) {
            String key = obj.keyAt(i);
            JqValue field = obj.valueAt(i);
            if (isAttribute(key, field)) continue;
            if (key.equals("#text")) {
                if (!field.isString()) {
                    throw new JqXmlException("Non-scalar #text for <" + name + ">");
                }
                escapeText(sb, field.stringValue());
            } else if (key.startsWith("@")) {
                throw new JqXmlException("Key \"" + key + "\" is not representable in XML");
            } else {
                requireXmlName(key, 0, "element");
                if (field instanceof JqArray arr) {
                    for (int j = 0; j < arr.size(); j++) {
                        appendElementValidated(sb, key, arr.getElement(j));
                    }
                } else {
                    appendElementValidated(sb, key, field);
                }
            }
        }
        sb.append("</").append(name).append('>');
    }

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
