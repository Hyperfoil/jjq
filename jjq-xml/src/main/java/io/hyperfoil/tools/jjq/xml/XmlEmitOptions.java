package io.hyperfoil.tools.jjq.xml;

/**
 * Emission options for {@link JqXml}.
 *
 * @param indentWidth    spaces per indentation level ({@code 0} for compact output,
 *                       {@code 1..10} for pretty-printed output)
 * @param xmlDeclaration when true, emit {@code <?xml version="1.0" encoding="UTF-8"?>}
 *                       before the root element
 * @see JqXml#toXml(io.hyperfoil.tools.jjq.value.JqValue, XmlEmitOptions)
 */
public record XmlEmitOptions(int indentWidth, boolean xmlDeclaration) {

    /** Default: compact output with no XML declaration. */
    public static final XmlEmitOptions DEFAULT = new XmlEmitOptions(0, false);

    /** Pretty-printed with 2-space indentation and no XML declaration. */
    public static final XmlEmitOptions PRETTY = new XmlEmitOptions(2, false);

    public XmlEmitOptions {
        if (indentWidth < 0 || indentWidth > 10) {
            throw new IllegalArgumentException("indentWidth must be between 0 and 10, got " + indentWidth);
        }
    }

    /** Return options with the requested indentation width (0 = compact, 1..10 = pretty). */
    public XmlEmitOptions withIndentWidth(int indentWidth) {
        return new XmlEmitOptions(indentWidth, xmlDeclaration);
    }

    /** Return options with the XML declaration enabled or disabled. */
    public XmlEmitOptions withXmlDeclaration(boolean xmlDeclaration) {
        return new XmlEmitOptions(indentWidth, xmlDeclaration);
    }
}
