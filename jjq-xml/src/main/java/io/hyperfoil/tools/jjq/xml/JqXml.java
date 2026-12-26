package io.hyperfoil.tools.jjq.xml;

import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;

/**
 * XML parsing, querying support, and emission for {@link JqValue} trees
 * (issues #169, #321): jq over XML through an xq-compatible data projection.
 *
 * <h2>Mapping</h2>
 * <ul>
 *   <li>attributes become {@code @}-prefixed keys ({@code <a x="1"/>} to
 *       {@code {"a":{"@x":"1"}}}), including retained {@code @xmlns}
 *       declarations so prefixed documents stay valid;</li>
 *   <li>character content becomes {@code #text}, dropped when it is only
 *       whitespace between child elements;</li>
 *   <li>repeated sibling elements collapse to arrays;</li>
 *   <li>empty elements ({@code <a/>}, {@code <a></a>}, whitespace-only)
 *       become {@code null};</li>
 *   <li>element and attribute names keep their prefixes
 *       ({@code <p:item>} to {@code "p:item"}); namespace URIs are not
 *       representable beyond the retained declarations;</li>
 *   <li>comments and processing instructions are dropped; mixed content
 *       concatenates text in document order (children first, then
 *       {@code #text}: order across text and child elements is not
 *       preserved).</li>
 * </ul>
 *
 * <h2>Limits</h2>
 * <p>DOCTYPE declarations and entity references are rejected (XXE
 * hardening). Documents must have a single root element. Text and
 * attributes are strings unless {@link XmlOptions#COERCE_NUMBERS} is
 * passed, which lifts JSON-number-shaped strings to numbers
 * ({@code 001} stays a string).</p>
 *
 * @see XmlOptions
 */
public final class JqXml {

    private JqXml() {}

    /**
     * Parse a single XML document into a {@code JqValue}.
     *
     * @param xml the XML document
     * @return the parsed value, or {@code JqNull.NULL} for empty input
     * @throws JqXmlException on malformed XML, DOCTYPE/entity use,
     *         multiple roots, or nesting past 10,000
     */
    public static JqValue parse(String xml) {
        return parse(xml, XmlOptions.DEFAULT);
    }

    /**
     * Parse a single XML document with explicit options.
     *
     * @param xml     the XML document
     * @param options parse options ({@link XmlOptions#COERCE_NUMBERS}
     *                lifts JSON-number-shaped strings to numbers)
     * @return the parsed value, or {@code JqNull.NULL} for empty input
     * @throws JqXmlException on malformed XML, DOCTYPE/entity use,
     *         multiple roots, or nesting past 10,000
     */
    public static JqValue parse(String xml, XmlOptions options) {
        return XmlParser.parse(xml, options);
    }

    /**
     * Parse a single XML document from raw bytes (UTF-8 fast path; honors
     * BOM and XML encoding declarations).
     *
     * <p>The returned tree may retain references to {@code bytes} through
     * deferred strings until they are materialized; callers reusing or pooling
     * the array must not mutate it until after the parsed value is consumed.</p>
     *
     * @param bytes XML bytes
     * @return the parsed value, or {@code JqNull.NULL} for empty input
     * @throws JqXmlException on malformed XML, invalid UTF-8, DOCTYPE/entity use,
     *         multiple roots, or nesting past 10,000
     */
    public static JqValue parse(byte[] bytes) {
        return parse(bytes, 0, bytes.length, XmlOptions.DEFAULT);
    }

    /**
     * Parse a single XML document from raw bytes with explicit options.
     *
     * <p>The returned tree may retain references to {@code bytes} through
     * deferred strings until they are materialized; callers reusing or pooling
     * the array must not mutate it until after the parsed value is consumed.</p>
     *
     * @param bytes   XML bytes
     * @param options parse options
     * @return the parsed value, or {@code JqNull.NULL} for empty input
     * @throws JqXmlException on malformed XML, invalid UTF-8, DOCTYPE/entity use,
     *         multiple roots, or nesting past 10,000
     */
    public static JqValue parse(byte[] bytes, XmlOptions options) {
        return parse(bytes, 0, bytes.length, options);
    }

    /**
     * Parse a single XML document from a slice of a byte array (UTF-8 fast path;
     * honors BOM and XML encoding declarations).
     *
     * <p>The returned tree may retain references to {@code bytes} through
     * deferred strings until they are materialized; callers reusing or pooling
     * the array must not mutate it until after the parsed value is consumed.</p>
     *
     * @param bytes  XML bytes
     * @param offset start offset (inclusive)
     * @param length byte length
     * @return the parsed value, or {@code JqNull.NULL} for empty input
     * @throws IndexOutOfBoundsException if {@code offset}/{@code length} exceed {@code bytes}
     * @throws JqXmlException on malformed XML, invalid UTF-8, DOCTYPE/entity use,
     *         multiple roots, or nesting past 10,000
     */
    public static JqValue parse(byte[] bytes, int offset, int length) {
        return parse(bytes, offset, length, XmlOptions.DEFAULT);
    }

    /**
     * Parse a single XML document from a slice of a byte array with explicit options.
     *
     * <p>The returned tree may retain references to {@code bytes} through
     * deferred strings until they are materialized; callers reusing or pooling
     * the array must not mutate it until after the parsed value is consumed.</p>
     *
     * @param bytes   XML bytes
     * @param offset  start offset (inclusive)
     * @param length  byte length
     * @param options parse options
     * @return the parsed value, or {@code JqNull.NULL} for empty input
     * @throws IndexOutOfBoundsException if {@code offset}/{@code length} exceed {@code bytes}
     * @throws JqXmlException on malformed XML, invalid UTF-8, DOCTYPE/entity use,
     *         multiple roots, or nesting past 10,000
     */
    public static JqValue parse(byte[] bytes, int offset, int length, XmlOptions options) {
        return XmlParser.parse(bytes, offset, length, options);
    }

    /**
     * Parse a single XML document from an InputStream (encoding follows
     * the XML declaration or defaults).
     *
     * @param in the stream to read XML from (not closed)
     * @return the parsed value, or {@code JqNull.NULL} for empty input
     * @throws JqXmlException on malformed XML, DOCTYPE/entity use,
     *         multiple roots, or nesting past 10,000
     */
    public static JqValue parse(InputStream in) {
        return parse(in, XmlOptions.DEFAULT);
    }

    /**
     * Parse a single XML document from an InputStream with explicit options.
     *
     * @param in      the stream to read XML from (not closed)
     * @param options parse options
     * @return the parsed value, or {@code JqNull.NULL} for empty input
     * @throws JqXmlException on malformed XML, DOCTYPE/entity use,
     *         multiple roots, or nesting past 10,000
     */
    public static JqValue parse(InputStream in, XmlOptions options) {
        return XmlParser.parse(in, options);
    }

    /**
     * Parse a single XML document from a character Reader.
     *
     * @param reader the reader to read XML from (not closed)
     * @return the parsed value, or {@code JqNull.NULL} for empty input
     * @throws JqXmlException on malformed XML, DOCTYPE/entity use,
     *         multiple roots, or nesting past {@link XmlOptions#DEFAULT_MAX_DEPTH}
     */
    public static JqValue parse(Reader reader) {
        return parse(reader, XmlOptions.DEFAULT);
    }

    /**
     * Parse a single XML document from a character Reader with explicit options.
     *
     * @param reader  the reader to read XML from (not closed)
     * @param options parse options
     * @return the parsed value, or {@code JqNull.NULL} for empty input
     * @throws JqXmlException on malformed XML, DOCTYPE/entity use,
     *         multiple roots, or nesting past {@code options.maxDepth()}
     */
    public static JqValue parse(Reader reader, XmlOptions options) {
        return XmlParser.parse(reader, options);
    }

    /**
     * Render a {@code JqValue} as compact XML.
     *
     * @param value a single-root-element object ({@code {"a": ...}})
     * @return the XML document (no XML declaration)
     * @throws JqXmlException when the value has no single root element,
     *         holds keys that are not attributes, {@code #text}, or child
     *         elements, or contains an invalid XML element/attribute name
     */
    public static String toXml(JqValue value) {
        return XmlEmitter.toXml(value, XmlEmitOptions.DEFAULT);
    }

    /**
     * Render a {@code JqValue} as XML with explicit formatting options.
     *
     * @param value   a single-root-element object ({@code {"a": ...}})
     * @param options indentation and XML declaration options
     * @return the XML document
     * @throws JqXmlException when the value has no single root element,
     *         holds keys that are not attributes, {@code #text}, or child
     *         elements, or contains an invalid XML element/attribute name or character
     */
    public static String toXml(JqValue value, XmlEmitOptions options) {
        return XmlEmitter.toXml(value, options);
    }

    /**
     * Render a {@code JqValue} directly as compact UTF-8 XML bytes without building
     * an intermediate {@code String}.
     *
     * @param value a single-root-element object ({@code {"a": ...}})
     * @return UTF-8 encoded XML bytes (no XML declaration)
     * @throws JqXmlException when the value has no single root element,
     *         holds keys that are not attributes, {@code #text}, or child
     *         elements, or contains an invalid XML element/attribute name
     */
    public static byte[] toXmlBytes(JqValue value) {
        return XmlEmitter.toXmlBytes(value, XmlEmitOptions.DEFAULT);
    }

    /**
     * Render a {@code JqValue} directly as UTF-8 XML bytes with explicit formatting options.
     *
     * @param value   a single-root-element object ({@code {"a": ...}})
     * @param options indentation and XML declaration options
     * @return UTF-8 encoded XML bytes
     * @throws JqXmlException when the value has no single root element,
     *         holds keys that are not attributes, {@code #text}, or child
     *         elements, or contains an invalid XML element/attribute name or character
     */
    public static byte[] toXmlBytes(JqValue value, XmlEmitOptions options) {
        return XmlEmitter.toXmlBytes(value, options);
    }

    /**
     * Render a {@code JqValue} as XML directly to an output stream (UTF-8)
     * via a pooled byte buffer without constructing an intermediate {@code String}.
     *
     * @param value a single-root-element object
     * @param out   the stream to write to (not closed)
     * @throws JqXmlException when the value has no single root element,
     *         holds keys that are not attributes, {@code #text}, or child
     *         elements, or contains an invalid XML element/attribute name
     * @throws IOException on write failure
     */
    public static void toXml(JqValue value, OutputStream out) throws IOException {
        XmlEmitter.toXml(value, out, XmlEmitOptions.DEFAULT);
    }

    /**
     * Render a {@code JqValue} as XML directly to an output stream (UTF-8)
     * with explicit formatting options.
     *
     * @param value   a single-root-element object
     * @param out     the stream to write to (not closed)
     * @param options indentation and XML declaration options
     * @throws JqXmlException when the value has no single root element,
     *         holds keys that are not attributes, {@code #text}, or child
     *         elements, or contains an invalid XML element/attribute name or character
     * @throws IOException on write failure
     */
    public static void toXml(JqValue value, OutputStream out, XmlEmitOptions options) throws IOException {
        XmlEmitter.toXml(value, out, options);
    }

    /**
     * Render a {@code JqValue} as compact XML to a character Writer.
     *
     * @param value  a single-root-element object
     * @param writer the writer to write to (not closed)
     * @throws JqXmlException when the value cannot be represented as XML
     * @throws IOException on write failure
     */
    public static void toXml(JqValue value, Writer writer) throws IOException {
        XmlEmitter.toXml(value, writer, XmlEmitOptions.DEFAULT);
    }

    /**
     * Render a {@code JqValue} as XML to a character Writer with explicit formatting options.
     *
     * @param value   a single-root-element object
     * @param writer  the writer to write to (not closed)
     * @param options indentation and XML declaration options
     * @throws JqXmlException when the value cannot be represented as XML
     * @throws IOException on write failure
     */
    public static void toXml(JqValue value, Writer writer, XmlEmitOptions options) throws IOException {
        XmlEmitter.toXml(value, writer, options);
    }

    /**
     * Append a {@code JqValue} as compact UTF-8 XML directly into a {@link ByteOutput}.
     *
     * @param value a single-root-element object
     * @param out   the destination byte buffer
     * @throws JqXmlException when the value has no single root element,
     *         holds keys that are not attributes, {@code #text}, or child
     *         elements, or contains an invalid XML element/attribute name
     */
    public static void toXml(JqValue value, ByteOutput out) {
        XmlEmitter.toXml(value, out, XmlEmitOptions.DEFAULT);
    }

    /**
     * Append a {@code JqValue} as UTF-8 XML directly into a {@link ByteOutput}
     * with explicit formatting options.
     *
     * @param value   a single-root-element object
     * @param out     the destination byte buffer
     * @param options indentation and XML declaration options
     * @throws JqXmlException when the value has no single root element,
     *         holds keys that are not attributes, {@code #text}, or child
     *         elements, or contains an invalid XML element/attribute name or character
     */
    public static void toXml(JqValue value, ByteOutput out, XmlEmitOptions options) {
        XmlEmitter.toXml(value, out, options);
    }
}
