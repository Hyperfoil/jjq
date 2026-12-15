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

    private XmlEmitter() {}

    static String toXml(JqValue value) {
        if (!(value instanceof JqObject root) || root.size() != 1) {
            throw new JqXmlException("XML needs a single root element object");
        }
        StringBuilder sb = new StringBuilder();
        appendElement(sb, root.keyAt(0), root.valueAt(0));
        return sb.toString();
    }

    private static void appendElement(StringBuilder sb, String name, JqValue value) {
        requireXmlName(name, "element");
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
            case JqNumber n -> appendScalarText(sb, name, n.toJsonString());
            case JqBoolean b -> appendScalarText(sb, name, b.toJsonString());
            case JqArray arr -> {
                for (int i = 0; i < arr.size(); i++) {
                    appendElementValidated(sb, name, arr.getElement(i));
                }
            }
            case JqObject obj -> appendObject(sb, name, obj);
        }
    }

    private static void appendScalarText(StringBuilder sb, String name, String text) {
        sb.append('<').append(name).append('>');
        escapeText(sb, text);
        sb.append("</").append(name).append('>');
    }

    private static void appendObject(StringBuilder sb, String name, JqObject obj) {
        sb.append('<').append(name);
        for (int i = 0; i < obj.size(); i++) {
            String key = obj.keyAt(i);
            JqValue field = obj.valueAt(i);
            if (isAttribute(key, field)) {
                String attrName = key.substring(1);
                requireXmlName(attrName, "attribute");
                sb.append(' ').append(attrName).append("=\"");
                escapeAttribute(sb, field.stringValue());
                sb.append('"');
            }
        }
        boolean hasBody = false;
        for (int i = 0; i < obj.size(); i++) {
            String key = obj.keyAt(i);
            JqValue field = obj.valueAt(i);
            if (isAttribute(key, field)) continue;
            if (key.equals("#text")) {
                if (!field.isString()) {
                    throw new JqXmlException("Non-scalar #text for <" + name + ">");
                }
                hasBody = true;
                continue;
            }
            if (key.startsWith("@")) {
                throw new JqXmlException("Key \"" + key + "\" is not representable in XML");
            }
            requireXmlName(key, "element");
            hasBody = true;
        }
        if (!hasBody) {
            sb.append("/>");
            return;
        }
        sb.append('>');
        for (int i = 0; i < obj.size(); i++) {
            String key = obj.keyAt(i);
            JqValue field = obj.valueAt(i);
            if (isAttribute(key, field)) continue;
            if (key.equals("#text")) {
                escapeText(sb, field.stringValue());
            } else if (field instanceof JqArray arr) {
                // key was validated in the pass above; avoid re-validating it
                // for every element of a repeated child array.
                for (int j = 0; j < arr.size(); j++) {
                    appendElementValidated(sb, key, arr.getElement(j));
                }
            } else {
                appendElementValidated(sb, key, field);
            }
        }
        sb.append("</").append(name).append('>');
    }

    /**
     * Validate an XML 1.0 Name production ({@code NameStartChar (NameChar)*}).
     * XML names cannot be escaped or quoted, so rejecting invalid names is the
     * only safe emission behavior.
     */
    private static void requireXmlName(String name, String kind) {
        if (name == null || name.isEmpty()) {
            throw new JqXmlException("Invalid XML " + kind + " name: \"" + name + "\"");
        }
        int i = 0;
        int cp = name.codePointAt(0);
        if (!isNameStartChar(cp)) {
            throw new JqXmlException("Invalid XML " + kind + " name: \"" + name + "\"");
        }
        i += Character.charCount(cp);
        while (i < name.length()) {
            cp = name.codePointAt(i);
            if (!isNameChar(cp)) {
                throw new JqXmlException("Invalid XML " + kind + " name: \"" + name + "\"");
            }
            i += Character.charCount(cp);
        }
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
        return key.startsWith("@") && key.length() > 1 && field.isString();
    }

    private static void escapeText(StringBuilder sb, String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                default -> sb.append(c);
            }
        }
    }

    private static void escapeAttribute(StringBuilder sb, String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                default -> sb.append(c);
            }
        }
    }
}
