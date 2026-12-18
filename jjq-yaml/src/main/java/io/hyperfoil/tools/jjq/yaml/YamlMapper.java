package io.hyperfoil.tools.jjq.yaml;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.Utf8;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Checked-exception databind facade over YAML parsing and {@link JqMapper}.
 *
 * <p>Combines {@link JqYaml} parsing, {@link JqMapper} binding, and YAML
 * emission behind an {@code IOException} contract: parse and bind failures
 * (unchecked {@code JqYamlException}/{@code JqMapperException}) are wrapped
 * with the cause chain preserved, so callers can unwrap causes for friendly
 * error rendering. I/O failures pass through untouched.</p>
 *
 * <p>Binding failures whose path resolves in the source additionally carry
 * the 1-based source line ({@code ... at line 3}), located from the failure
 * path; unlocatable shapes (aliases, flow spanning lines, quoted keys)
 * omit the suffix rather than guess.</p>
 *
 * <pre>{@code
 * YamlMapper mapper = new YamlMapper(JqMapper.create());
 * SpawnConfig config = mapper.readValue(configFile, SpawnConfig.class);
 * mapper.writeValue(configFile, config);
 * }</pre>
 *
 * <p>Requires {@code jjq-mapper} on the classpath. The instance holds the
 * mapper and options and is thread-safe.</p>
 */
public final class YamlMapper {

    private final JqMapper mapper;
    private final YamlOptions options;
    private final YamlEmitOptions emitOptions;

    /**
     * Create a facade with lenient parse options (duplicate keys last-wins,
     * mirroring {@link JqYaml#fromYaml} defaults).
     *
     * @param mapper the mapper for binding values
     */
    public YamlMapper(JqMapper mapper) {
        this(mapper, YamlOptions.LENIENT, YamlEmitOptions.DEFAULT);
    }

    /**
     * Create a facade with explicit parse options (e.g. {@link YamlOptions#STRICT}
     * to reject duplicate mapping keys).
     *
     * @param mapper  the mapper for binding values
     * @param options parse options (null means lenient)
     */
    public YamlMapper(JqMapper mapper, YamlOptions options) {
        this(mapper, options, YamlEmitOptions.DEFAULT);
    }

    /**
     * Create a facade with explicit parse and emit options.
     *
     * @param mapper      the mapper for binding values
     * @param options     parse options (null means lenient)
     * @param emitOptions emit options (null means {@link YamlEmitOptions#DEFAULT})
     */
    public YamlMapper(JqMapper mapper, YamlOptions options, YamlEmitOptions emitOptions) {
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.options = options != null ? options : YamlOptions.LENIENT;
        this.emitOptions = emitOptions != null ? emitOptions : YamlEmitOptions.DEFAULT;
    }

    /**
     * Parse YAML and bind to a Java type.
     *
     * @param yaml the YAML document
     * @param type the target class
     * @param <T>  the target type
     * @return the bound value
     * @throws IOException wrapping any parse or bind failure (cause preserved)
     */
    public <T> T readValue(String yaml, Class<T> type) throws IOException {
        try {
            return mapper.fromJqValue(JqYaml.parse(yaml, options), type);
        } catch (RuntimeException e) {
            throw readFailure(type.getName(), yaml, e);
        }
    }

    /**
     * Parse YAML and bind using a generic type (e.g. {@code List<Item>} via
     * {@code new TypeToken<List<Item>>(){}.getType()}).
     *
     * @param yaml the YAML document
     * @param type the target generic type
     * @param <T>  the target type
     * @return the bound value
     * @throws IOException wrapping any parse or bind failure (cause preserved)
     */
    public <T> T readValue(String yaml, Type type) throws IOException {
        try {
            return mapper.fromJqValue(JqYaml.parse(yaml, options), type);
        } catch (RuntimeException e) {
            throw readFailure(type.getTypeName(), yaml, e);
        }
    }

    /**
     * Parse UTF-8 YAML bytes and bind to a Java type without decoding an
     * intermediate {@code String} on the success path.
     *
     * @param bytes UTF-8 encoded YAML bytes
     * @param type  the target class
     * @param <T>   the target type
     * @return the bound value
     * @throws IOException on invalid UTF-8 or wrapping any parse/bind failure
     */
    public <T> T readValue(byte[] bytes, Class<T> type) throws IOException {
        return readBytes(bytes, "YAML input", type);
    }

    /**
     * Parse UTF-8 YAML bytes and bind using a generic type without decoding an
     * intermediate {@code String} on the success path.
     *
     * @param bytes UTF-8 encoded YAML bytes
     * @param type  the target generic type
     * @param <T>   the target type
     * @return the bound value
     * @throws IOException on invalid UTF-8 or wrapping any parse/bind failure
     */
    public <T> T readValue(byte[] bytes, Type type) throws IOException {
        return readBytes(bytes, "YAML input", type);
    }

    /**
     * Read a YAML file and bind to a Java type. File I/O failures pass
     * through unwrapped; only parse/bind failures are wrapped.
     *
     * @param file the YAML file to read (UTF-8)
     * @param type the target class
     * @param <T>  the target type
     * @return the bound value
     * @throws IOException on I/O failure, or wrapping parse/bind failures
     */
    public <T> T readValue(Path file, Class<T> type) throws IOException {
        return readBytes(readFileBytes(file), "YAML file " + file, type);
    }

    /**
     * Read a YAML file and bind using a generic type.
     *
     * @param file the YAML file to read (UTF-8)
     * @param type the target generic type
     * @param <T>  the target type
     * @return the bound value
     * @throws IOException on I/O failure, or wrapping parse/bind failures
     */
    public <T> T readValue(Path file, Type type) throws IOException {
        return readBytes(readFileBytes(file), "YAML file " + file, type);
    }

    /**
     * Read YAML from a stream and bind to a Java type.
     *
     * @param in   the stream to read fully (UTF-8)
     * @param type the target class
     * @param <T>  the target type
     * @return the bound value
     * @throws IOException on I/O failure, or wrapping parse/bind failures
     */
    public <T> T readValue(InputStream in, Class<T> type) throws IOException {
        return readBytes(in.readAllBytes(), "YAML input", type);
    }

    /**
     * Read YAML from a stream and bind using a generic type.
     *
     * @param in   the stream to read fully (UTF-8)
     * @param type the target generic type
     * @param <T>  the target type
     * @return the bound value
     * @throws IOException on I/O failure, or wrapping parse/bind failures
     */
    public <T> T readValue(InputStream in, Type type) throws IOException {
        return readBytes(in.readAllBytes(), "YAML input", type);
    }

    /**
     * Read YAML from a character Reader and bind to a Java type.
     *
     * @param reader the reader to read fully (not closed)
     * @param type   the target class
     * @param <T>    the target type
     * @return the bound value
     * @throws IOException on I/O failure, or wrapping parse/bind failures
     */
    public <T> T readValue(Reader reader, Class<T> type) throws IOException {
        return readValue(readAllChars(reader), type);
    }

    /**
     * Read YAML from a character Reader and bind using a generic type.
     *
     * @param reader the reader to read fully (not closed)
     * @param type   the target generic type
     * @param <T>    the target type
     * @return the bound value
     * @throws IOException on I/O failure, or wrapping parse/bind failures
     */
    public <T> T readValue(Reader reader, Type type) throws IOException {
        return readValue(readAllChars(reader), type);
    }

    /**
     * Serialize a Java value to a YAML string ({@code toJqValue} plus
     * emission). String building cannot fail, so nothing is thrown.
     *
     * @param value the value to serialize (may be a {@link JqValue} already)
     * @return the YAML document
     */
    public String writeValueAsString(Object value) {
        JqValue tree = value instanceof JqValue jv ? jv : mapper.toJqValue(value);
        return JqYaml.toYaml(tree, emitOptions);
    }

    /**
     * Serialize a Java value directly to UTF-8 YAML bytes without constructing
     * an intermediate {@code String}.
     *
     * @param value the value to serialize (may be a {@link JqValue} already)
     * @return UTF-8 encoded YAML bytes
     */
    public byte[] writeValueAsBytes(Object value) {
        JqValue tree = value instanceof JqValue jv ? jv : mapper.toJqValue(value);
        return JqYaml.toYamlBytes(tree, emitOptions);
    }

    /**
     * Serialize a Java value to a YAML file (UTF-8).
     *
     * @param file  the file to write
     * @param value the value to serialize
     * @throws IOException if writing fails
     */
    public void writeValue(Path file, Object value) throws IOException {
        Files.write(file, writeValueAsBytes(value));
    }

    /**
     * Serialize a Java value as UTF-8 YAML directly to an OutputStream.
     *
     * @param out   the output stream to write to (not closed)
     * @param value the value to serialize
     * @throws IOException if writing fails
     */
    public void writeValue(OutputStream out, Object value) throws IOException {
        JqValue tree = value instanceof JqValue jv ? jv : mapper.toJqValue(value);
        JqYaml.toYaml(tree, out, emitOptions);
    }

    /**
     * Serialize a Java value as YAML to a Writer.
     *
     * @param writer the writer to write to (not closed)
     * @param value  the value to serialize
     * @throws IOException if writing fails
     */
    public void writeValue(Writer writer, Object value) throws IOException {
        writer.write(writeValueAsString(value));
    }

    private <T> T readBytes(byte[] bytes, String what, Class<T> type) throws IOException {
        validateUtf8(bytes, what);
        try {
            return mapper.fromJqValue(YamlParser.parse(bytes, 0, bytes.length, options), type);
        } catch (RuntimeException e) {
            throw readFailure(type.getName(), new String(bytes, StandardCharsets.UTF_8), e);
        }
    }

    private <T> T readBytes(byte[] bytes, String what, Type type) throws IOException {
        validateUtf8(bytes, what);
        try {
            return mapper.fromJqValue(YamlParser.parse(bytes, 0, bytes.length, options), type);
        } catch (RuntimeException e) {
            throw readFailure(type.getTypeName(), new String(bytes, StandardCharsets.UTF_8), e);
        }
    }

    private static IOException readFailure(String target, String yaml, RuntimeException e) {
        String message = "Failed to bind YAML as " + target + ": " + e.getMessage();
        // Point at the offending line when the failure path resolves in the
        // source (best-effort; span infrastructure is tracked in #130).
        Throwable t = e;
        while (t != null) {
            if (t instanceof io.hyperfoil.tools.jjq.mapper.JqMapperException m
                    && (!m.pathSegments().isEmpty()
                        || t instanceof io.hyperfoil.tools.jjq.mapper.ShapeMismatchException)) {
                int line = YamlPathLocator.locate(yaml, m.pathSegments());
                if (line > 0) message += " at line " + line;
                break;
            }
            t = t.getCause();
        }
        return new IOException(message, e);
    }

    private static byte[] readFileBytes(Path file) throws IOException {
        try {
            return Files.readAllBytes(file);
        } catch (IOException e) {
            throw new IOException("Failed to read YAML file " + file + ": " + e.getMessage(), e);
        }
    }

    private static String readAllChars(Reader reader) throws IOException {
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[8192];
        int n;
        while ((n = reader.read(buf)) != -1) sb.append(buf, 0, n);
        return sb.toString();
    }

    /**
     * Strict UTF-8 validation: malformed input throws naming the line instead
     * of silently replacing (issue #131).
     */
    private static void validateUtf8(byte[] bytes, String what) throws IOException {
        int bad = Utf8.validate(bytes, 0, bytes.length);
        if (bad < 0) return;
        int line = 1;
        for (int i = 0; i < bad; i++) {
            if (bytes[i] == '\n') line++;
        }
        throw new IOException("Failed to read " + what + ": Invalid UTF-8 at line " + line);
    }
}
