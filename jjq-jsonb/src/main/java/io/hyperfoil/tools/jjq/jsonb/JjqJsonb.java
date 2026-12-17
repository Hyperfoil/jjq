package io.hyperfoil.tools.jjq.jsonb;

import io.hyperfoil.tools.jjq.mapper.JqInclude;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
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
import java.lang.reflect.Type;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;

/**
 * Jakarta JSON-B 3.0 implementation backed by {@link JqMapper}.
 */
public final class JjqJsonb implements Jsonb {

    private final JqMapper mapper;
    private final JjqJsonbBridge bridge;
    private final JsonbConfig config;
    private final Charset charset;
    private final boolean strictIJSON;
    private final boolean formatting;

    JjqJsonb(JsonbConfig config, JsonProvider provider) {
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
        this.mapper = builder.build();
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

    private static String typeName(Type type) {
        return type instanceof Class<?> c ? c.getName() : String.valueOf(type);
    }

    private String serialize(Object object) {
        return serialize(object, null);
    }

    private String serialize(Object object, Type runtimeType) {
        try {
            if (strictIJSON) {
                JqValue tree = runtimeType == null
                        ? mapper.toJqValue(object) : mapper.toJqValue(object, runtimeType);
                if (!(tree instanceof JqObject) && !(tree instanceof JqArray)) {
                    throw new JsonbException("Strict I-JSON restricts top-level JSON texts "
                            + "to objects and arrays");
                }
                if (formatting) {
                    return JqValues.toPrettyJsonString(tree, PrettyPrintOptions.JACKSON);
                }
                return tree.toJsonString();
            }
            if (formatting) {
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
        try {
            writer.write(serialize(object, null));
            writer.flush();
        } catch (IOException e) {
            throw failure("write JSON writer", e);
        }
    }

    @Override
    public void toJson(Object object, Type runtimeType, Writer writer) throws JsonbException {
        Objects.requireNonNull(writer, "writer");
        try {
            writer.write(toJson(object, runtimeType));
            writer.flush();
        } catch (IOException e) {
            throw failure("write JSON writer", e);
        }
    }

    @Override
    public void toJson(Object object, OutputStream stream) throws JsonbException {
        Objects.requireNonNull(stream, "stream");
        writeToStream(object, null, stream);
    }

    @Override
    public void toJson(Object object, Type runtimeType, OutputStream stream) throws JsonbException {
        Objects.requireNonNull(stream, "stream");
        writeToStream(object, runtimeType, stream);
    }

    @Override
    public void close() {
        bridge.close();
    }
}
