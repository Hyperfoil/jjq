package io.hyperfoil.tools.jjq.yaml;

import io.hyperfoil.tools.jjq.value.*;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Parses YAML into jjq {@link JqValue} trees, enabling jq queries over YAML documents.
 *
 * <p>Parses with the native dependency-free byte parser ({@link YamlParser})
 * and emits block-style YAML ({@link YamlEmitter}). Supports single and
 * multi-document YAML streams.</p>
 *
 * <h2>Example</h2>
 * <pre>{@code
 * JqValue config = JqYaml.parse(Files.readString(Path.of("config.yaml")));
 * String version = JqProgram.compile(".java.version").apply(config).stringValue();
 * }</pre>
 *
 * <h2>Multi-document YAML</h2>
 * <pre>{@code
 * // Kubernetes manifests with --- separators
 * List<JqValue> docs = JqYaml.parseAll(yamlString);
 *
 * // Or as a JqArray for jq queries across all documents
 * JqArray all = JqYaml.parseAllAsArray(yamlString);
 * List<JqValue> names = JqProgram.compile(".[].metadata.name").applyAll(all);
 * }</pre>
 *
 * @see io.hyperfoil.tools.jjq.value.JqValues#parse(String)
 */
public final class JqYaml {

    private JqYaml() {}

    /**
     * Parse a single YAML document into a JqValue.
     * If the input contains multiple documents, only the first is returned.
     *
     * @param yaml the YAML string to parse
     * @return the parsed JqValue, or {@link JqNull#NULL} for empty/null documents
     */
    public static JqValue parse(String yaml) {
        return parse(yaml, YamlOptions.LENIENT);
    }

    /**
     * Parse a single YAML document with explicit options.
     *
     * @param yaml    the YAML string to parse
     * @param options parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @return the parsed JqValue, or {@link JqNull#NULL} for empty/null documents
     * @throws JqYamlException on duplicate mapping keys in strict mode
     */
    public static JqValue parse(String yaml, YamlOptions options) {
        byte[] bytes = yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return YamlParser.parse(bytes, 0, bytes.length, options);
    }

    /**
     * Parse a single YAML document with custom tag constructors.
     *
     * @param yaml         the YAML string to parse
     * @param constructors handlers for explicitly tagged nodes
     *                     ({@link YamlTagConstructors#EMPTY} keeps historical behavior)
     * @return the parsed JqValue, or {@link JqNull#NULL} for empty/null documents
     */
    public static JqValue parse(String yaml, YamlTagConstructors constructors) {
        return parse(yaml, YamlOptions.LENIENT, constructors);
    }

    /**
     * Parse a single YAML document with explicit options and custom tags.
     *
     * @param yaml         the YAML string to parse
     * @param options      parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @param constructors handlers for explicitly tagged nodes
     * @return the parsed JqValue, or {@link JqNull#NULL} for empty/null documents
     * @throws JqYamlException on duplicate mapping keys in strict mode
     */
    public static JqValue parse(String yaml, YamlOptions options, YamlTagConstructors constructors) {
        byte[] bytes = yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return YamlParser.parse(bytes, 0, bytes.length, options, constructors);
    }

    /**
     * Parse a single YAML document from UTF-8 bytes.
     *
     * <p>The returned tree may retain references to {@code bytes} through
     * deferred strings until they are materialized; callers reusing or pooling
     * the array must not mutate it until after the parsed value is consumed.</p>
     *
     * @param bytes UTF-8 encoded YAML bytes
     * @return the parsed JqValue, or {@link JqNull#NULL} for empty/null documents
     * @throws IllegalArgumentException on malformed UTF-8
     */
    public static JqValue parse(byte[] bytes) {
        return parse(bytes, 0, bytes.length, YamlOptions.LENIENT, YamlTagConstructors.EMPTY);
    }

    /**
     * Parse a single YAML document from UTF-8 bytes with explicit options.
     *
     * @param bytes   UTF-8 encoded YAML bytes (retained for deferred strings; do not mutate)
     * @param options parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @return the parsed JqValue, or {@link JqNull#NULL} for empty/null documents
     * @throws JqYamlException          on duplicate mapping keys in strict mode
     * @throws IllegalArgumentException on malformed UTF-8
     */
    public static JqValue parse(byte[] bytes, YamlOptions options) {
        return parse(bytes, 0, bytes.length, options, YamlTagConstructors.EMPTY);
    }

    /**
     * Parse a single YAML document from UTF-8 bytes with custom tag constructors.
     *
     * @param bytes        UTF-8 encoded YAML bytes (retained for deferred strings; do not mutate)
     * @param constructors handlers for explicitly tagged nodes
     * @return the parsed JqValue, or {@link JqNull#NULL} for empty/null documents
     * @throws IllegalArgumentException on malformed UTF-8
     */
    public static JqValue parse(byte[] bytes, YamlTagConstructors constructors) {
        return parse(bytes, 0, bytes.length, YamlOptions.LENIENT, constructors);
    }

    /**
     * Parse a single YAML document from UTF-8 bytes with explicit options and custom tag constructors.
     *
     * @param bytes        UTF-8 encoded YAML bytes (retained for deferred strings; do not mutate)
     * @param options      parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @param constructors handlers for explicitly tagged nodes
     * @return the parsed JqValue, or {@link JqNull#NULL} for empty/null documents
     * @throws JqYamlException          on duplicate mapping keys in strict mode
     * @throws IllegalArgumentException on malformed UTF-8
     */
    public static JqValue parse(byte[] bytes, YamlOptions options, YamlTagConstructors constructors) {
        return parse(bytes, 0, bytes.length, options, constructors);
    }

    /**
     * Parse a single YAML document from a region of a UTF-8 byte array.
     *
     * <p>The returned tree may retain references to {@code bytes} through
     * deferred strings until they are materialized; callers reusing or pooling
     * the array must not mutate it until after the parsed value is consumed.</p>
     *
     * @param bytes  UTF-8 encoded YAML bytes
     * @param offset start offset (inclusive)
     * @param length byte length
     * @return the parsed JqValue, or {@link JqNull#NULL} for empty/null documents
     * @throws IndexOutOfBoundsException if {@code offset}/{@code length} exceed {@code bytes}
     * @throws IllegalArgumentException  on malformed UTF-8
     */
    public static JqValue parse(byte[] bytes, int offset, int length) {
        return parse(bytes, offset, length, YamlOptions.LENIENT, YamlTagConstructors.EMPTY);
    }

    /**
     * Parse a single YAML document from a region of a UTF-8 byte array with explicit options.
     *
     * @param bytes   UTF-8 encoded YAML bytes (retained for deferred strings; do not mutate)
     * @param offset  start offset (inclusive)
     * @param length  byte length
     * @param options parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @return the parsed JqValue, or {@link JqNull#NULL} for empty/null documents
     * @throws IndexOutOfBoundsException if {@code offset}/{@code length} exceed {@code bytes}
     * @throws JqYamlException           on duplicate mapping keys in strict mode
     * @throws IllegalArgumentException  on malformed UTF-8
     */
    public static JqValue parse(byte[] bytes, int offset, int length, YamlOptions options) {
        return parse(bytes, offset, length, options, YamlTagConstructors.EMPTY);
    }

    /**
     * Parse a single YAML document from a region of a UTF-8 byte array with explicit
     * options and custom tag constructors.
     *
     * @param bytes        UTF-8 encoded YAML bytes (retained for deferred strings; do not mutate)
     * @param offset       start offset (inclusive)
     * @param length       byte length
     * @param options      parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @param constructors handlers for explicitly tagged nodes
     * @return the parsed JqValue, or {@link JqNull#NULL} for empty/null documents
     * @throws IndexOutOfBoundsException if {@code offset}/{@code length} exceed {@code bytes}
     * @throws JqYamlException           on duplicate mapping keys in strict mode
     * @throws IllegalArgumentException  on malformed UTF-8
     */
    public static JqValue parse(byte[] bytes, int offset, int length, YamlOptions options,
                                YamlTagConstructors constructors) {
        java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
        requireValidUtf8(bytes, offset, length);
        return YamlParser.parse(bytes, offset, length, options, constructors);
    }

    /**
     * Parse a single YAML document from an InputStream.
     *
     * @param in the InputStream to read YAML from
     * @return the parsed JqValue, or {@link JqNull#NULL} for empty/null documents
     */
    public static JqValue parse(InputStream in) {
        return parse(in, YamlOptions.LENIENT);
    }

    /**
     * Parse a single YAML document from an InputStream with explicit options.
     *
     * @param in      the InputStream to read YAML from
     * @param options parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @return the parsed JqValue, or {@link JqNull#NULL} for empty/null documents
     * @throws JqYamlException on duplicate mapping keys in strict mode
     */
    public static JqValue parse(InputStream in, YamlOptions options) {
        return parse(in, options, YamlTagConstructors.EMPTY);
    }

    /**
     * Parse a single YAML document from an InputStream with custom tags.
     *
     * @param in           the InputStream to read YAML from
     * @param constructors handlers for explicitly tagged nodes
     * @return the parsed JqValue, or {@link JqNull#NULL} for empty/null documents
     */
    public static JqValue parse(InputStream in, YamlTagConstructors constructors) {
        return parse(in, YamlOptions.LENIENT, constructors);
    }

    /**
     * Parse a single YAML document from an InputStream with explicit
     * options and custom tags.
     *
     * @param in           the InputStream to read YAML from
     * @param options      parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @param constructors handlers for explicitly tagged nodes
     * @return the parsed JqValue, or {@link JqNull#NULL} for empty/null documents
     * @throws JqYamlException on duplicate mapping keys in strict mode
     */
    public static JqValue parse(InputStream in, YamlOptions options, YamlTagConstructors constructors) {
        try {
            byte[] bytes = in.readAllBytes();
            requireValidUtf8(bytes);
            return YamlParser.parse(bytes, 0, bytes.length, options, constructors);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /**
     * Parse a single YAML document from a Reader.
     *
     * @param reader the Reader to read YAML from
     * @return the parsed JqValue, or {@link JqNull#NULL} for empty/null documents
     */
    public static JqValue parse(Reader reader) {
        return parse(reader, YamlOptions.LENIENT);
    }

    /**
     * Parse a single YAML document from a Reader with explicit options.
     *
     * @param reader  the Reader to read YAML from
     * @param options parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @return the parsed JqValue, or {@link JqNull#NULL} for empty/null documents
     * @throws JqYamlException on duplicate mapping keys in strict mode
     */
    public static JqValue parse(Reader reader, YamlOptions options) {
        try {
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[8192];
            int n;
            while ((n = reader.read(buf)) != -1) sb.append(buf, 0, n);
            return parse(sb.toString(), options);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /**
     * Parse all YAML documents from a multi-document stream ({@code ---} separated).
     * Returns a list of JqValues, one per document.
     *
     * @param yaml the YAML string containing one or more documents
     * @return list of parsed JqValues (empty list for empty input)
     */
    public static List<JqValue> parseAll(String yaml) {
        return parseAll(yaml, YamlOptions.LENIENT);
    }

    /**
     * Parse all YAML documents from a multi-document stream with explicit options.
     *
     * @param yaml    the YAML string containing one or more documents
     * @param options parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @return list of parsed JqValues (empty list for empty input)
     * @throws JqYamlException on duplicate mapping keys in strict mode
     */
    public static List<JqValue> parseAll(String yaml, YamlOptions options) {
        return parseAll(yaml, options, YamlTagConstructors.EMPTY);
    }

    /**
     * Parse all YAML documents from a multi-document stream with custom tags.
     *
     * @param yaml         the YAML string containing one or more documents
     * @param constructors handlers for explicitly tagged nodes
     * @return list of parsed JqValues (empty list for empty input)
     */
    public static List<JqValue> parseAll(String yaml, YamlTagConstructors constructors) {
        return parseAll(yaml, YamlOptions.LENIENT, constructors);
    }

    /**
     * Parse all YAML documents from a multi-document stream with explicit
     * options and custom tags.
     *
     * @param yaml         the YAML string containing one or more documents
     * @param options      parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @param constructors handlers for explicitly tagged nodes
     * @return list of parsed JqValues (empty list for empty input)
     * @throws JqYamlException on duplicate mapping keys in strict mode
     */
    public static List<JqValue> parseAll(String yaml, YamlOptions options, YamlTagConstructors constructors) {
        byte[] bytes = yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return YamlParser.parseAll(bytes, 0, bytes.length, options, constructors);
    }

    /**
     * Parse all YAML documents from UTF-8 bytes ({@code ---} separated).
     *
     * @param bytes UTF-8 encoded YAML bytes (retained for deferred strings; do not mutate)
     * @return list of parsed JqValues (empty list for empty input)
     * @throws IllegalArgumentException on malformed UTF-8
     */
    public static List<JqValue> parseAll(byte[] bytes) {
        return parseAll(bytes, 0, bytes.length, YamlOptions.LENIENT, YamlTagConstructors.EMPTY);
    }

    /**
     * Parse all YAML documents from UTF-8 bytes with explicit options.
     *
     * @param bytes   UTF-8 encoded YAML bytes (retained for deferred strings; do not mutate)
     * @param options parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @return list of parsed JqValues (empty list for empty input)
     * @throws JqYamlException          on duplicate mapping keys in strict mode
     * @throws IllegalArgumentException on malformed UTF-8
     */
    public static List<JqValue> parseAll(byte[] bytes, YamlOptions options) {
        return parseAll(bytes, 0, bytes.length, options, YamlTagConstructors.EMPTY);
    }

    /**
     * Parse all YAML documents from UTF-8 bytes with custom tag constructors.
     *
     * @param bytes        UTF-8 encoded YAML bytes (retained for deferred strings; do not mutate)
     * @param constructors handlers for explicitly tagged nodes
     * @return list of parsed JqValues (empty list for empty input)
     * @throws IllegalArgumentException on malformed UTF-8
     */
    public static List<JqValue> parseAll(byte[] bytes, YamlTagConstructors constructors) {
        return parseAll(bytes, 0, bytes.length, YamlOptions.LENIENT, constructors);
    }

    /**
     * Parse all YAML documents from UTF-8 bytes with explicit options and custom tag constructors.
     *
     * @param bytes        UTF-8 encoded YAML bytes (retained for deferred strings; do not mutate)
     * @param options      parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @param constructors handlers for explicitly tagged nodes
     * @return list of parsed JqValues (empty list for empty input)
     * @throws JqYamlException          on duplicate mapping keys in strict mode
     * @throws IllegalArgumentException on malformed UTF-8
     */
    public static List<JqValue> parseAll(byte[] bytes, YamlOptions options, YamlTagConstructors constructors) {
        return parseAll(bytes, 0, bytes.length, options, constructors);
    }

    /**
     * Parse all YAML documents from a region of a UTF-8 byte array.
     *
     * @param bytes  UTF-8 encoded YAML bytes (retained for deferred strings; do not mutate)
     * @param offset start offset (inclusive)
     * @param length byte length
     * @return list of parsed JqValues (empty list for empty input)
     * @throws IndexOutOfBoundsException if {@code offset}/{@code length} exceed {@code bytes}
     * @throws IllegalArgumentException  on malformed UTF-8
     */
    public static List<JqValue> parseAll(byte[] bytes, int offset, int length) {
        return parseAll(bytes, offset, length, YamlOptions.LENIENT, YamlTagConstructors.EMPTY);
    }

    /**
     * Parse all YAML documents from a region of a UTF-8 byte array with explicit options.
     *
     * @param bytes   UTF-8 encoded YAML bytes (retained for deferred strings; do not mutate)
     * @param offset  start offset (inclusive)
     * @param length  byte length
     * @param options parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @return list of parsed JqValues (empty list for empty input)
     * @throws IndexOutOfBoundsException if {@code offset}/{@code length} exceed {@code bytes}
     * @throws JqYamlException           on duplicate mapping keys in strict mode
     * @throws IllegalArgumentException  on malformed UTF-8
     */
    public static List<JqValue> parseAll(byte[] bytes, int offset, int length, YamlOptions options) {
        return parseAll(bytes, offset, length, options, YamlTagConstructors.EMPTY);
    }

    /**
     * Parse all YAML documents from a region of a UTF-8 byte array with explicit options
     * and custom tag constructors.
     *
     * @param bytes        UTF-8 encoded YAML bytes (retained for deferred strings; do not mutate)
     * @param offset       start offset (inclusive)
     * @param length       byte length
     * @param options      parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @param constructors handlers for explicitly tagged nodes
     * @return list of parsed JqValues (empty list for empty input)
     * @throws IndexOutOfBoundsException if {@code offset}/{@code length} exceed {@code bytes}
     * @throws JqYamlException           on duplicate mapping keys in strict mode
     * @throws IllegalArgumentException  on malformed UTF-8
     */
    public static List<JqValue> parseAll(byte[] bytes, int offset, int length, YamlOptions options,
                                         YamlTagConstructors constructors) {
        java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
        requireValidUtf8(bytes, offset, length);
        return YamlParser.parseAll(bytes, offset, length, options, constructors);
    }

    /**
     * Parse all YAML documents from an InputStream.
     *
     * @param in the InputStream to read YAML from
     * @return list of parsed JqValues (empty list for empty input)
     */
    public static List<JqValue> parseAll(InputStream in) {
        return parseAll(in, YamlOptions.LENIENT);
    }

    /**
     * Parse all YAML documents from an InputStream with explicit options.
     *
     * @param in      the InputStream to read YAML from
     * @param options parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @return list of parsed JqValues (empty list for empty input)
     * @throws JqYamlException on duplicate mapping keys in strict mode
     */
    public static List<JqValue> parseAll(InputStream in, YamlOptions options) {
        try {
            byte[] bytes = in.readAllBytes();
            requireValidUtf8(bytes);
            return YamlParser.parseAll(bytes, 0, bytes.length, options);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /**
     * Parse all YAML documents from a multi-document stream as a {@link JqArray}.
     * Enables jq queries across all documents, e.g.,
     * {@code JqProgram.compile(".[].metadata.name").applyAll(array)}.
     *
     * @param yaml the YAML string containing one or more documents
     * @return a JqArray containing one element per document
     */
    public static JqArray parseAllAsArray(String yaml) {
        return JqArray.ofTrusted(parseAll(yaml));
    }

    /**
     * Parse all YAML documents from a multi-document stream as a {@link JqArray},
     * with explicit options.
     *
     * @param yaml    the YAML string containing one or more documents
     * @param options parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @return a JqArray containing one element per document
     * @throws JqYamlException on duplicate mapping keys in strict mode
     */
    public static JqArray parseAllAsArray(String yaml, YamlOptions options) {
        return JqArray.ofTrusted(parseAll(yaml, options));
    }

    /**
     * Parse all YAML documents from UTF-8 bytes as a {@link JqArray}.
     *
     * @param bytes UTF-8 encoded YAML bytes (retained for deferred strings; do not mutate)
     * @return a JqArray containing one element per document
     * @throws IllegalArgumentException on malformed UTF-8
     */
    public static JqArray parseAllAsArray(byte[] bytes) {
        return JqArray.ofTrusted(parseAll(bytes));
    }

    /**
     * Parse all YAML documents from UTF-8 bytes as a {@link JqArray}, with explicit options.
     *
     * @param bytes   UTF-8 encoded YAML bytes (retained for deferred strings; do not mutate)
     * @param options parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @return a JqArray containing one element per document
     * @throws JqYamlException          on duplicate mapping keys in strict mode
     * @throws IllegalArgumentException on malformed UTF-8
     */
    public static JqArray parseAllAsArray(byte[] bytes, YamlOptions options) {
        return JqArray.ofTrusted(parseAll(bytes, options));
    }

    /**
     * Parse all YAML documents from an InputStream as a {@link JqArray}.
     *
     * @param in the InputStream to read YAML from
     * @return a JqArray containing one element per document
     */
    public static JqArray parseAllAsArray(InputStream in) {
        return JqArray.ofTrusted(parseAll(in));
    }

    /**
     * Parse all YAML documents from an InputStream as a {@link JqArray},
     * with explicit options.
     *
     * @param in      the InputStream to read YAML from
     * @param options parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @return a JqArray containing one element per document
     * @throws JqYamlException on duplicate mapping keys in strict mode
     */
    public static JqArray parseAllAsArray(InputStream in, YamlOptions options) {
        return JqArray.ofTrusted(parseAll(in, options));
    }

    /**
     * Serialize a JqValue to a YAML string using block style.
     *
     * @param value the JqValue to serialize
     * @return the YAML string
     */
    public static String toYaml(JqValue value) {
        return toYaml(value, YamlEmitOptions.DEFAULT);
    }

    /**
     * Serialize a JqValue to a YAML string with explicit emitter options.
     *
     * @param value   the JqValue to serialize
     * @param options indent width and block/flow styles
     *                  ({@link YamlEmitOptions#DEFAULT} matches {@link #toYaml(JqValue)})
     * @return the YAML string
     */
    public static String toYaml(JqValue value, YamlEmitOptions options) {
        return YamlEmitter.emit(value, options);
    }

    /**
     * Serialize a JqValue directly to UTF-8 YAML bytes without constructing an
     * intermediate {@code String}.
     *
     * @param value the JqValue to serialize
     * @return UTF-8 encoded YAML bytes
     */
    public static byte[] toYamlBytes(JqValue value) {
        return toYamlBytes(value, YamlEmitOptions.DEFAULT);
    }

    /**
     * Serialize a JqValue directly to UTF-8 YAML bytes with explicit emitter options.
     *
     * @param value   the JqValue to serialize
     * @param options indent width and block/flow styles
     * @return UTF-8 encoded YAML bytes
     */
    public static byte[] toYamlBytes(JqValue value, YamlEmitOptions options) {
        return YamlEmitter.emitBytes(value, options);
    }

    /**
     * Append a JqValue as UTF-8 YAML directly into a {@link ByteOutput}.
     *
     * @param value the JqValue to serialize
     * @param out   the destination byte buffer
     */
    public static void toYaml(JqValue value, ByteOutput out) {
        toYaml(value, out, YamlEmitOptions.DEFAULT);
    }

    /**
     * Append a JqValue as UTF-8 YAML directly into a {@link ByteOutput} with
     * explicit emitter options.
     *
     * @param value   the JqValue to serialize
     * @param out     the destination byte buffer
     * @param options indent width and block/flow styles
     */
    public static void toYaml(JqValue value, ByteOutput out, YamlEmitOptions options) {
        YamlEmitter.emit(value, out, options);
    }

    /**
     * Serialize a JqValue to YAML, writing directly to the given OutputStream (UTF-8)
     * via a pooled byte buffer without constructing an intermediate {@code String}.
     *
     * @param value the JqValue to serialize
     * @param out   the OutputStream to write YAML to
     * @throws IOException if writing fails
     */
    public static void toYaml(JqValue value, OutputStream out) throws IOException {
        toYaml(value, out, YamlEmitOptions.DEFAULT);
    }

    /**
     * Serialize a JqValue to YAML with explicit emitter options,
     * writing directly to the given OutputStream (UTF-8).
     *
     * @param value   the JqValue to serialize
     * @param out     the OutputStream to write YAML to
     * @param options indent width and block/flow styles
     * @throws IOException if writing fails
     */
    public static void toYaml(JqValue value, OutputStream out, YamlEmitOptions options) throws IOException {
        YamlEmitter.emit(value, out, options);
    }

    /**
     * Serialize a JqValue to YAML, writing to the given Writer.
     *
     * @param value  the JqValue to serialize
     * @param writer the Writer to write YAML to
     */
    public static void toYaml(JqValue value, Writer writer) {
        toYaml(value, writer, YamlEmitOptions.DEFAULT);
    }

    /**
     * Serialize a JqValue to YAML with explicit emitter options,
     * writing to the given Writer.
     *
     * @param value   the JqValue to serialize
     * @param writer  the Writer to write YAML to
     * @param options indent width and block/flow styles
     */
    public static void toYaml(JqValue value, Writer writer, YamlEmitOptions options) {
        try {
            writer.write(YamlEmitter.emit(value, options));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Serialize multiple YAML documents separated by {@code ---}.
     *
     * @param documents the documents to serialize
     * @return multi-document YAML string (empty string if {@code documents} is empty)
     */
    public static String toYamlAll(List<JqValue> documents) {
        return toYamlAll(documents, YamlEmitOptions.DEFAULT);
    }

    /**
     * Serialize multiple YAML documents separated by {@code ---} with explicit emitter options.
     *
     * @param documents the documents to serialize
     * @param options   indent width and block/flow styles
     * @return multi-document YAML string (empty string if {@code documents} is empty)
     */
    public static String toYamlAll(List<JqValue> documents, YamlEmitOptions options) {
        return YamlEmitter.emitAll(documents, options);
    }

    /**
     * Serialize multiple YAML documents separated by {@code ---} to UTF-8 bytes.
     *
     * @param documents the documents to serialize
     * @return UTF-8 encoded multi-document YAML bytes
     */
    public static byte[] toYamlAllBytes(List<JqValue> documents) {
        return toYamlAllBytes(documents, YamlEmitOptions.DEFAULT);
    }

    /**
     * Serialize multiple YAML documents separated by {@code ---} to UTF-8 bytes with explicit options.
     *
     * @param documents the documents to serialize
     * @param options   indent width and block/flow styles
     * @return UTF-8 encoded multi-document YAML bytes
     */
    public static byte[] toYamlAllBytes(List<JqValue> documents, YamlEmitOptions options) {
        return YamlEmitter.emitAllBytes(documents, options);
    }

    /**
     * Serialize multiple YAML documents separated by {@code ---} directly to an OutputStream (UTF-8).
     *
     * @param documents the documents to serialize
     * @param out       the OutputStream to write to
     * @throws IOException if writing fails
     */
    public static void toYamlAll(List<JqValue> documents, OutputStream out) throws IOException {
        toYamlAll(documents, out, YamlEmitOptions.DEFAULT);
    }

    /**
     * Serialize multiple YAML documents separated by {@code ---} directly to an OutputStream (UTF-8)
     * with explicit emitter options.
     *
     * @param documents the documents to serialize
     * @param out       the OutputStream to write to
     * @param options   indent width and block/flow styles
     * @throws IOException if writing fails
     */
    public static void toYamlAll(List<JqValue> documents, OutputStream out, YamlEmitOptions options) throws IOException {
        YamlEmitter.emitAll(documents, out, options);
    }

    /**
     * Serialize multiple YAML documents separated by {@code ---} to a Writer.
     *
     * @param documents the documents to serialize
     * @param writer    the Writer to write to
     */
    public static void toYamlAll(List<JqValue> documents, Writer writer) {
        toYamlAll(documents, writer, YamlEmitOptions.DEFAULT);
    }

    /**
     * Serialize multiple YAML documents separated by {@code ---} to a Writer with explicit emitter options.
     *
     * @param documents the documents to serialize
     * @param writer    the Writer to write to
     * @param options   indent width and block/flow styles
     */
    public static void toYamlAll(List<JqValue> documents, Writer writer, YamlEmitOptions options) {
        try {
            writer.write(YamlEmitter.emitAll(documents, options));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ========================================================================
    //  YAML → Java object mapping (requires jjq-mapper on the classpath)
    // ========================================================================

    /**
     * Parse YAML and map to a Java record or POJO.
     * Combines {@link #parse(String)} with {@link io.hyperfoil.tools.jjq.mapper.JqMapper#fromJqValue}.
     *
     * <p>Requires {@code jjq-mapper} on the classpath. The mapper uses
     * {@code @JqField}, {@code @JqIgnore}, and annotation bridges
     * ({@code @JsonProperty}, {@code @JsonbProperty}) for field mapping.</p>
     *
     * <pre>{@code
     * SpawnConfig config = JqYaml.fromYaml(yamlString, mapper, SpawnConfig.class);
     * }</pre>
     *
     * @param yaml   the YAML string to parse
     * @param mapper the JqMapper to use for deserialization
     * @param type   the target class
     * @param <T>    the target type
     * @return a new instance populated from the YAML
     */
    public static <T> T fromYaml(String yaml, io.hyperfoil.tools.jjq.mapper.JqMapper mapper, Class<T> type) {
        return fromYaml(yaml, mapper, type, YamlOptions.LENIENT);
    }

    /**
     * Parse YAML and map to a Java record or POJO, with explicit options.
     *
     * @param yaml    the YAML string to parse
     * @param mapper  the JqMapper to use for deserialization
     * @param type    the target class
     * @param options parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @param <T>     the target type
     * @return a new instance populated from the YAML
     * @throws JqYamlException on duplicate mapping keys in strict mode
     */
    public static <T> T fromYaml(String yaml, io.hyperfoil.tools.jjq.mapper.JqMapper mapper, Class<T> type,
                                 YamlOptions options) {
        return mapper.fromJqValue(parse(yaml, options), type);
    }

    /**
     * Parse YAML from UTF-8 bytes and map to a Java record or POJO.
     *
     * @param bytes  UTF-8 encoded YAML bytes
     * @param mapper the JqMapper to use for deserialization
     * @param type   the target class
     * @param <T>    the target type
     * @return a new instance populated from the YAML
     */
    public static <T> T fromYaml(byte[] bytes, io.hyperfoil.tools.jjq.mapper.JqMapper mapper, Class<T> type) {
        return fromYaml(bytes, mapper, type, YamlOptions.LENIENT);
    }

    /**
     * Parse YAML from UTF-8 bytes and map to a Java record or POJO, with explicit options.
     *
     * @param bytes   UTF-8 encoded YAML bytes
     * @param mapper  the JqMapper to use for deserialization
     * @param type    the target class
     * @param options parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @param <T>     the target type
     * @return a new instance populated from the YAML
     * @throws JqYamlException on duplicate mapping keys in strict mode
     */
    public static <T> T fromYaml(byte[] bytes, io.hyperfoil.tools.jjq.mapper.JqMapper mapper, Class<T> type,
                                 YamlOptions options) {
        return mapper.fromJqValue(parse(bytes, options), type);
    }

    /**
     * Parse YAML from an InputStream and map to a Java record or POJO.
     *
     * @param in     the InputStream to read YAML from
     * @param mapper the JqMapper to use for deserialization
     * @param type   the target class
     * @param <T>    the target type
     * @return a new instance populated from the YAML
     */
    public static <T> T fromYaml(InputStream in, io.hyperfoil.tools.jjq.mapper.JqMapper mapper, Class<T> type) {
        return fromYaml(in, mapper, type, YamlOptions.LENIENT);
    }

    /**
     * Parse YAML from an InputStream and map to a Java record or POJO, with explicit options.
     *
     * @param in      the InputStream to read YAML from
     * @param mapper  the JqMapper to use for deserialization
     * @param type    the target class
     * @param options parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @param <T>     the target type
     * @return a new instance populated from the YAML
     * @throws JqYamlException on duplicate mapping keys in strict mode
     */
    public static <T> T fromYaml(InputStream in, io.hyperfoil.tools.jjq.mapper.JqMapper mapper, Class<T> type,
                                 YamlOptions options) {
        return mapper.fromJqValue(parse(in, options), type);
    }

    /**
     * Parse YAML and map using a generic type (e.g., {@code List<Item>}).
     *
     * <pre>{@code
     * Type listOfItems = new TypeToken<List<Item>>(){}.getType();
     * List<Item> items = JqYaml.fromYaml(yamlString, mapper, listOfItems);
     * }</pre>
     *
     * @param yaml   the YAML string to parse
     * @param mapper the JqMapper to use for deserialization
     * @param type   the target generic type
     * @param <T>    the target type
     * @return the deserialized value
     */
    public static <T> T fromYaml(String yaml, io.hyperfoil.tools.jjq.mapper.JqMapper mapper, java.lang.reflect.Type type) {
        return fromYaml(yaml, mapper, type, YamlOptions.LENIENT);
    }

    /**
     * Parse YAML and map using a generic type, with explicit options.
     *
     * @param yaml    the YAML string to parse
     * @param mapper  the JqMapper to use for deserialization
     * @param type    the target generic type
     * @param options parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @param <T>     the target type
     * @return the deserialized value
     * @throws JqYamlException on duplicate mapping keys in strict mode
     */
    public static <T> T fromYaml(String yaml, io.hyperfoil.tools.jjq.mapper.JqMapper mapper, java.lang.reflect.Type type,
                                 YamlOptions options) {
        return mapper.fromJqValue(parse(yaml, options), type);
    }

    /**
     * Parse YAML from UTF-8 bytes and map using a generic type.
     *
     * @param bytes  UTF-8 encoded YAML bytes
     * @param mapper the JqMapper to use for deserialization
     * @param type   the target generic type
     * @param <T>    the target type
     * @return the deserialized value
     */
    public static <T> T fromYaml(byte[] bytes, io.hyperfoil.tools.jjq.mapper.JqMapper mapper, java.lang.reflect.Type type) {
        return fromYaml(bytes, mapper, type, YamlOptions.LENIENT);
    }

    /**
     * Parse YAML from UTF-8 bytes and map using a generic type, with explicit options.
     *
     * @param bytes   UTF-8 encoded YAML bytes
     * @param mapper  the JqMapper to use for deserialization
     * @param type    the target generic type
     * @param options parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @param <T>     the target type
     * @return the deserialized value
     * @throws JqYamlException on duplicate mapping keys in strict mode
     */
    public static <T> T fromYaml(byte[] bytes, io.hyperfoil.tools.jjq.mapper.JqMapper mapper, java.lang.reflect.Type type,
                                 YamlOptions options) {
        return mapper.fromJqValue(parse(bytes, options), type);
    }

    /**
     * Parse YAML from an InputStream and map using a generic type.
     *
     * @param in     the InputStream to read YAML from
     * @param mapper the JqMapper to use for deserialization
     * @param type   the target generic type
     * @param <T>    the target type
     * @return the deserialized value
     */
    public static <T> T fromYaml(InputStream in, io.hyperfoil.tools.jjq.mapper.JqMapper mapper, java.lang.reflect.Type type) {
        return fromYaml(in, mapper, type, YamlOptions.LENIENT);
    }

    /**
     * Parse YAML from an InputStream and map using a generic type, with explicit options.
     *
     * @param in      the InputStream to read YAML from
     * @param mapper  the JqMapper to use for deserialization
     * @param type    the target generic type
     * @param options parse options ({@link YamlOptions#STRICT} rejects duplicate keys)
     * @param <T>     the target type
     * @return the deserialized value
     * @throws JqYamlException on duplicate mapping keys in strict mode
     */
    public static <T> T fromYaml(InputStream in, io.hyperfoil.tools.jjq.mapper.JqMapper mapper, java.lang.reflect.Type type,
                                 YamlOptions options) {
        return mapper.fromJqValue(parse(in, options), type);
    }

    /**
     * Reject malformed UTF-8 in stream input with a line number instead of
     * silently replacing (issue #131). Byte-based entries validate; the
     * parser itself keeps accepting already-decoded text untouched.
     *
     * @param bytes the raw input bytes
     * @throws IllegalArgumentException naming the line on malformed input
     */
    private static void requireValidUtf8(byte[] bytes) {
        requireValidUtf8(bytes, 0, bytes.length);
    }

    private static void requireValidUtf8(byte[] bytes, int offset, int length) {
        int bad = Utf8.validate(bytes, offset, length);
        if (bad < 0) return;
        int line = 1;
        for (int i = offset; i < bad; i++) {
            if (bytes[i] == '\n') line++;
        }
        throw new IllegalArgumentException("Invalid UTF-8 at line " + line);
    }
}
