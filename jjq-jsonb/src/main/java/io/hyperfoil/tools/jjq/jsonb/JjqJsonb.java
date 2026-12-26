package io.hyperfoil.tools.jjq.jsonb;

import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.GeneratedMapping;
import io.hyperfoil.tools.jjq.mapper.JqInclude;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.ParseOptions;
import io.hyperfoil.tools.jjq.value.PrettyPrintOptions;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbConfig;
import jakarta.json.bind.JsonbException;
import jakarta.json.spi.JsonProvider;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Jakarta JSON-B 3.0 implementation backed by {@link JqMapper}.
 */
public final class JjqJsonb implements Jsonb {

    private static final ParseOptions KEEP_LAST_PARSE_OPTIONS =
            ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);

    private final JqMapper mapper;
    private final JjqJsonbBridge bridge;
    private final JsonbConfig config;
    private final Charset charset;
    private final boolean strictIJSON;
    private final boolean formatting;
    private final List<String> fastPathDisableReasons;
    private final int activeGeneratedMappingCount;
    private final int activeDirectReaderCount;
    private final int activeDirectListReaderCount;
    private final int activeDirectArrayReaderCount;

    JjqJsonb(JsonbConfig config, JsonProvider provider) {
        this(config, provider, List.of(), List.of(), Map.of(), Map.of());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    JjqJsonb(JsonbConfig config, JsonProvider provider,
             List<GeneratedMapping<?>> generatedMappings,
             List<DirectReader<?>> directReaders,
             Map<Class<?>, DirectReader<?>> directListReaders,
             Map<Class<?>, DirectReader<?>> directArrayReaders) {
        this.config = config != null ? config : new JsonbConfig();
        Map<String, Object> properties = this.config.getAsMap();
        Object encoding = properties.get(JsonbConfig.ENCODING);
        this.charset = encoding instanceof String name
                ? Charset.forName(name) : StandardCharsets.UTF_8;
        this.strictIJSON = Boolean.TRUE.equals(properties.get(JsonbConfig.STRICT_IJSON));
        this.formatting = Boolean.TRUE.equals(properties.get(JsonbConfig.FORMATTING));
        this.bridge = new JjqJsonbBridge(this.config, provider);

        JqMapper.Builder builder = JqMapper.builder()
                .bridge(this.bridge)
                .generatedMappingsEnabled(false);

        boolean nullValues = booleanProperty(properties, JsonbConfig.NULL_VALUES, false);
        builder.inclusion(nullValues ? JqInclude.Include.ALWAYS : JqInclude.Include.NON_NULL);
        builder.sortPropertiesAlphabetically(false);
        if (bridge.isCaseInsensitiveNaming()) {
            builder.acceptCaseInsensitiveProperties(true);
        }
        if (Boolean.TRUE.equals(properties.get("jsonb.fail-on-unknown-properties"))) {
            builder.failOnUnknownProperties(true);
        }
        this.fastPathDisableReasons = bridge.generatedFastPathDisableReasons(nullValues);
        int mappingCount = 0;
        int readerCount = 0;
        int listReaderCount = 0;
        int arrayReaderCount = 0;
        if (this.fastPathDisableReasons.isEmpty()) {
            for (GeneratedMapping<?> mapping : generatedMappings) {
                if (bridge.resolveTypeConverter(mapping.type()) == null) {
                    builder.register(mapping);
                    mappingCount++;
                }
            }
            for (DirectReader<?> reader : directReaders) {
                if (bridge.resolveTypeConverter(reader.type()) == null) {
                    builder.registerDirectReader(reader);
                    readerCount++;
                }
            }
            for (Map.Entry<Class<?>, DirectReader<?>> entry : directListReaders.entrySet()) {
                if (bridge.resolveTypeConverter(entry.getKey()) == null) {
                    builder.registerDirectListReader((Class) entry.getKey(), (DirectReader) entry.getValue());
                    listReaderCount++;
                }
            }
            for (Map.Entry<Class<?>, DirectReader<?>> entry : directArrayReaders.entrySet()) {
                if (bridge.resolveTypeConverter(entry.getKey()) == null) {
                    builder.registerDirectArrayReader((Class) entry.getKey(), (DirectReader) entry.getValue());
                    arrayReaderCount++;
                }
            }
            if (mappingCount > 0 || readerCount > 0 || listReaderCount > 0 || arrayReaderCount > 0) {
                builder.useRegisteredFastPaths(true);
            }
        }
        this.activeGeneratedMappingCount = mappingCount;
        this.activeDirectReaderCount = readerCount;
        this.activeDirectListReaderCount = listReaderCount;
        this.activeDirectArrayReaderCount = arrayReaderCount;
        this.mapper = builder.build();
    }

    /**
     * Reasons why build-time generated JSON-B mappings and direct readers were
     * bypassed for this instance's {@link JsonbConfig}, or an empty list when
     * the configuration is compatible with generated fast paths.
     *
     * @return immutable list of disable reasons (empty if compatible)
     */
    public List<String> generatedFastPathDisableReasons() {
        return fastPathDisableReasons;
    }

    /**
     * Number of build-time generated JSON-B mappings actively registered on this
     * instance (0 if none were supplied or fast paths were disabled by config).
     *
     * @return active generated mapping count
     */
    public int activeGeneratedMappingCount() {
        return activeGeneratedMappingCount;
    }

    /**
     * Number of build-time generated single-object direct readers actively
     * registered on this instance.
     *
     * @return active direct reader count
     */
    public int activeDirectReaderCount() {
        return activeDirectReaderCount;
    }

    /**
     * Number of build-time generated {@code List<E>} direct readers actively
     * registered on this instance.
     *
     * @return active direct list reader count
     */
    public int activeDirectListReaderCount() {
        return activeDirectListReaderCount;
    }

    /**
     * Number of build-time generated {@code E[]} direct readers actively
     * registered on this instance.
     *
     * @return active direct array reader count
     */
    public int activeDirectArrayReaderCount() {
        return activeDirectArrayReaderCount;
    }

    private static boolean booleanProperty(Map<String, Object> properties, String name, boolean defaultValue) {
        Object value = properties.get(name);
        return value instanceof Boolean b ? b : defaultValue;
    }

    private JsonbException failure(String action, Throwable error) {
        if (error instanceof JsonbException jsonbException) return jsonbException;
        String message = error.getMessage();
        return new JsonbException("JSON-B failed to " + action
                + (message != null ? ": " + message : ""), error);
    }

    private <T> T fromJsonBytes(byte[] bytes, Type type, Charset charset) {
        try {
            if (StandardCharsets.UTF_8.equals(charset)) {
                return mapper.fromJson(bytes, type);
            }
            return mapper.fromJson(new String(bytes, charset), type);
        } catch (RuntimeException e) {
            throw failure("deserialize " + typeName(type), e);
        }
    }

    /**
     * Deserialize JSON bytes from a buffer slice into {@code runtimeType},
     * decoding borrowed slices zero-copy when a direct reader or reflective
     * direct-read plan serves the target. Intended for zero-copy server
     * transports such as Vert.x/Quarkus REST.
     *
     * @param bytes       the buffer containing JSON bytes
     * @param offset      the slice start offset
     * @param length      the slice length in bytes
     * @param runtimeType the target Java type
     * @param borrowed    true when {@code bytes} is owned by the caller/transport
     * @param <T>         the target type
     * @return the bound value, or {@code null} for empty input
     * @throws JsonbException if deserialization fails
     */
    public <T> T fromJsonBytes(byte[] bytes, int offset, int length, Type runtimeType,
            boolean borrowed) throws JsonbException {
        return fromJsonBytes(bytes, offset, length, runtimeType, this.charset, borrowed);
    }

    /**
     * Deserialize JSON bytes from a buffer slice using an explicit transport
     * charset (for example an HTTP {@code Content-Type} charset parameter),
     * avoiding double decoding when {@code JsonbConfig} specifies a different
     * default encoding.
     *
     * @param bytes        the buffer containing JSON bytes
     * @param offset       the slice start offset
     * @param length       the slice length in bytes
     * @param runtimeType  the target Java type
     * @param inputCharset the charset of {@code bytes}, or {@code null} for this instance's configured charset
     * @param borrowed     true when {@code bytes} is owned by the caller/transport
     * @param <T>          the target type
     * @return the bound value, or {@code null} for empty input
     * @throws JsonbException if deserialization fails
     */
    public <T> T fromJsonBytes(byte[] bytes, int offset, int length, Type runtimeType,
            Charset inputCharset, boolean borrowed) throws JsonbException {
        Objects.requireNonNull(bytes, "bytes");
        Objects.requireNonNull(runtimeType, "runtimeType");
        if (length == 0) return null;
        Charset effectiveCharset = inputCharset != null ? inputCharset : this.charset;
        byte[] utf8 = bytes;
        int off = offset;
        int len = length;
        boolean utf8Borrowed = borrowed;
        if (!StandardCharsets.UTF_8.equals(effectiveCharset)) {
            utf8 = new String(bytes, offset, length, effectiveCharset).getBytes(StandardCharsets.UTF_8);
            off = 0;
            len = utf8.length;
            utf8Borrowed = false;
        }
        try {
            if (!utf8Borrowed && off == 0 && len == utf8.length) {
                return mapper.fromJsonStrict(utf8, runtimeType);
            }
            return mapper.fromJsonStrict(utf8, off, len, runtimeType);
        } catch (IllegalArgumentException e) {
            if (e.getMessage() != null && e.getMessage().startsWith("Duplicate key \"")) {
                try {
                    return mapper.fromJqValue(
                            JqValues.parseStrict(utf8, off, len, KEEP_LAST_PARSE_OPTIONS),
                            runtimeType);
                } catch (RuntimeException retryError) {
                    throw failure("deserialize " + typeName(runtimeType), retryError);
                }
            }
            throw failure("deserialize " + typeName(runtimeType), e);
        } catch (RuntimeException e) {
            throw failure("deserialize " + typeName(runtimeType), e);
        }
    }

    /**
     * Serialize {@code object} directly into a {@link ByteOutput} buffer,
     * bypassing intermediate {@code byte[]} and {@link OutputStream} wrappers
     * on the common UTF-8 path. Intended for zero-copy server transports such
     * as Vert.x/Quarkus REST.
     *
     * @param object the value to serialize (may be null)
     * @param out    the target byte buffer
     * @throws JsonbException if serialization fails
     */
    public void writeToBuffer(Object object, ByteOutput out) throws JsonbException {
        writeToBuffer(object, null, out);
    }

    /**
     * Serialize {@code object} with an optional declared {@code runtimeType}
     * directly into a {@link ByteOutput} buffer.
     *
     * @param object      the value to serialize (may be null)
     * @param runtimeType the declared type, or null for the runtime class
     * @param out         the target byte buffer
     * @throws JsonbException if serialization fails
     */
    public void writeToBuffer(Object object, Type runtimeType, ByteOutput out) throws JsonbException {
        writeToBuffer(object, runtimeType, out, this.charset, false);
    }

    /**
     * Serialize {@code object} with an optional declared {@code runtimeType}
     * directly into a {@link ByteOutput} buffer, honoring an explicit transport
     * charset and compact override (for line-delimited media types such as
     * NDJSON where pretty-printing would corrupt framing).
     *
     * @param object        the value to serialize (may be null)
     * @param runtimeType   the declared type, or null for the runtime class
     * @param out           the target byte buffer
     * @param outputCharset the output charset, or {@code null} for this instance's configured charset
     * @param compact       true to suppress pretty-printing even when {@code JsonbConfig.withFormatting(true)}
     * @throws JsonbException if serialization fails
     */
    public void writeToBuffer(Object object, Type runtimeType, ByteOutput out,
            Charset outputCharset, boolean compact) throws JsonbException {
        Objects.requireNonNull(out, "out");
        Charset effectiveCharset = outputCharset != null ? outputCharset : this.charset;
        boolean effectiveFormatting = formatting && !compact;
        if (!strictIJSON && !effectiveFormatting && StandardCharsets.UTF_8.equals(effectiveCharset)) {
            try {
                if (object == null) {
                    out.writeNull();
                    return;
                }
                if (runtimeType == null || runtimeType == Object.class
                        || (runtimeType instanceof Class<?> cls && cls == object.getClass())) {
                    mapper.appendJsonBytes(object, out);
                    return;
                }
                if (runtimeType instanceof ParameterizedType pt) {
                    if (bridge.resolveTypeConverter(pt) == null) {
                        mapper.appendJsonBytes(object, out);
                        return;
                    }
                }
                mapper.toJqValue(object, runtimeType).appendToBytes(out);
                return;
            } catch (JsonbException e) {
                throw e;
            } catch (RuntimeException e) {
                throw failure("serialize object", e);
            }
        }
        out.writeBytes(serialize(object, runtimeType, effectiveFormatting).getBytes(effectiveCharset));
    }

    private static String typeName(Type type) {
        return type instanceof Class<?> c ? c.getName() : String.valueOf(type);
    }

    private String serialize(Object object) {
        return serialize(object, null, formatting);
    }

    private String serialize(Object object, Type runtimeType) {
        return serialize(object, runtimeType, formatting);
    }

    private String serialize(Object object, Type runtimeType, boolean pretty) {
        try {
            if (strictIJSON) {
                JqValue tree = runtimeType == null
                        ? mapper.toJqValue(object) : mapper.toJqValue(object, runtimeType);
                if (!(tree instanceof JqObject) && !(tree instanceof JqArray)) {
                    throw new JsonbException("Strict I-JSON restricts top-level JSON texts "
                            + "to objects and arrays");
                }
                if (pretty) {
                    return JqValues.toPrettyJsonString(tree, PrettyPrintOptions.JACKSON);
                }
                return tree.toJsonString();
            }
            if (pretty) {
                JqValue tree = runtimeType == null
                        ? mapper.toJqValue(object) : mapper.toJqValue(object, runtimeType);
                return JqValues.toPrettyJsonString(tree, PrettyPrintOptions.JACKSON);
            }
            return runtimeType == null ? mapper.toJson(object) : mapper.toJson(object, runtimeType);
        } catch (JsonbException e) {
            throw e;
        } catch (RuntimeException e) {
            throw failure("serialize object", e);
        }
    }

    private void writeToStream(Object object, Type runtimeType, OutputStream stream) {
        if (!strictIJSON && !formatting && StandardCharsets.UTF_8.equals(charset)) {
            try {
                if (runtimeType == null) {
                    mapper.writeJson(object, stream);
                } else {
                    mapper.writeJson(object, runtimeType, stream);
                }
                return;
            } catch (IOException e) {
                throw failure("write JSON stream", e);
            } catch (RuntimeException e) {
                throw failure("serialize object", e);
            }
        }
        try {
            stream.write(serialize(object, runtimeType).getBytes(charset));
            stream.flush();
        } catch (IOException e) {
            throw failure("write JSON stream", e);
        }
    }

    @Override
    public <T> T fromJson(String json, Class<T> type) throws JsonbException {
        return fromJson(json, (Type) type);
    }

    @Override
    public <T> T fromJson(String json, Type runtimeType) throws JsonbException {
        Objects.requireNonNull(json, "json");
        Objects.requireNonNull(runtimeType, "runtimeType");
        try {
            return mapper.fromJson(json, runtimeType);
        } catch (RuntimeException e) {
            throw failure("deserialize " + typeName(runtimeType), e);
        }
    }

    @Override
    public <T> T fromJson(Reader reader, Class<T> type) throws JsonbException {
        return fromJson(reader, (Type) type);
    }

    @Override
    public <T> T fromJson(Reader reader, Type runtimeType) throws JsonbException {
        Objects.requireNonNull(reader, "reader");
        Objects.requireNonNull(runtimeType, "runtimeType");
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[4096];
        try {
            int n;
            while ((n = reader.read(buf)) >= 0) sb.append(buf, 0, n);
        } catch (IOException e) {
            throw failure("read JSON reader for " + typeName(runtimeType), e);
        }
        return fromJson(sb.toString(), runtimeType);
    }

    @Override
    public <T> T fromJson(InputStream stream, Class<T> type) throws JsonbException {
        return fromJson(stream, (Type) type);
    }

    @Override
    public <T> T fromJson(InputStream stream, Type runtimeType) throws JsonbException {
        Objects.requireNonNull(stream, "stream");
        Objects.requireNonNull(runtimeType, "runtimeType");
        try {
            return fromJsonBytes(stream.readAllBytes(), runtimeType, charset);
        } catch (IOException e) {
            throw failure("read JSON stream for " + typeName(runtimeType), e);
        }
    }

    @Override
    public String toJson(Object object) throws JsonbException {
        return serialize(object, null);
    }

    @Override
    public String toJson(Object object, Type runtimeType) throws JsonbException {
        Objects.requireNonNull(runtimeType, "runtimeType");
        return serialize(object, runtimeType);
    }

    @Override
    public void toJson(Object object, Writer writer) throws JsonbException {
        Objects.requireNonNull(writer, "writer");
        writeToWriter(object, null, writer);
    }

    @Override
    public void toJson(Object object, Type runtimeType, Writer writer) throws JsonbException {
        Objects.requireNonNull(runtimeType, "runtimeType");
        Objects.requireNonNull(writer, "writer");
        writeToWriter(object, runtimeType, writer);
    }

    private void writeToWriter(Object object, Type runtimeType, Writer writer) {
        try {
            if (!strictIJSON && !formatting) {
                if (runtimeType == null) {
                    mapper.writeJson(object, writer);
                } else {
                    mapper.writeJson(object, runtimeType, writer);
                }
            } else {
                writer.write(serialize(object, runtimeType));
            }
            writer.flush();
        } catch (IOException e) {
            throw failure("write JSON writer", e);
        } catch (JsonbException e) {
            throw e;
        } catch (RuntimeException e) {
            throw failure("serialize object", e);
        }
    }

    @Override
    public void toJson(Object object, OutputStream stream) throws JsonbException {
        Objects.requireNonNull(stream, "stream");
        writeToStream(object, null, stream);
    }

    @Override
    public void toJson(Object object, Type runtimeType, OutputStream stream) throws JsonbException {
        Objects.requireNonNull(runtimeType, "runtimeType");
        Objects.requireNonNull(stream, "stream");
        writeToStream(object, runtimeType, stream);
    }

    @Override
    public void close() {
        bridge.close();
    }
}
