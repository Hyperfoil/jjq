package io.hyperfoil.tools.jjq.jsonb;

import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqBoolean;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import jakarta.json.JsonValue;
import jakarta.json.bind.JsonbException;
import jakarta.json.stream.JsonGenerator;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Minimal {@link JsonGenerator} collecting writes into a jjq {@link JqValue}
 * tree, used to run JSON-B {@code JsonbSerializer} implementations without a
 * JSON-P runtime dependency.
 */
final class TreeJsonGenerator implements JsonGenerator {

    private enum Kind { ROOT, OBJECT, ARRAY }

    private static final class Frame {
        final Kind kind;
        final JqObject.Builder object;
        final List<JqValue> array;
        String pendingKey;
        JqValue root;

        Frame(Kind kind, JqObject.Builder object, List<JqValue> array) {
            this.kind = kind;
            this.object = object;
            this.array = array;
        }
    }

    private final Deque<Frame> stack = new ArrayDeque<>();

    TreeJsonGenerator() {
        stack.push(new Frame(Kind.ROOT, null, null));
    }

    private void writeValue(JqValue value) {
        Frame frame = stack.peek();
        if (frame == null) throw new JsonbException("JSON generator has no active frame");
        if (value == null) value = JqNull.NULL;
        switch (frame.kind) {
            case ROOT -> frame.root = value;
            case ARRAY -> frame.array.add(value);
            case OBJECT -> {
                if (frame.pendingKey == null) {
                    throw new JsonbException("JSON generator write value without key in object");
                }
                frame.object.put(frame.pendingKey, value);
                frame.pendingKey = null;
            }
        }
    }

    private void writeKeyed(String key, JqValue value) {
        Frame frame = stack.peek();
        if (frame == null) throw new JsonbException("JSON generator has no active frame");
        if (value == null) value = JqNull.NULL;
        if (frame.kind == Kind.OBJECT) {
            frame.object.put(key, value);
        } else if (frame.kind == Kind.ARRAY) {
            frame.array.add(value);
        } else {
            frame.root = value;
        }
    }

    void writeJqValue(JqValue value) {
        writeValue(value);
    }

    void writeJqValue(String key, JqValue value) {
        writeKeyed(key, value);
    }

    JqValue toJqValue() {
        if (stack.size() != 1) {
            throw new JsonbException("JSON generator is not finished (unclosed "
                    + (stack.size() - 1) + " containers)");
        }
        Frame root = stack.peek();
        return root.root == null ? JqNull.NULL : root.root;
    }

    private static JqNumber number(double value) {
        if (!Double.isFinite(value)) return null;
        String text = Double.toString(value);
        return JqNumber.ofWire(new BigDecimal(text), text);
    }

    private static JqNumber number(BigDecimal value) {
        return JqNumber.ofWire(value, value.toString());
    }

    @Override
    public JsonGenerator writeStartObject() {
        stack.push(new Frame(Kind.OBJECT, JqObject.builder(), null));
        return this;
    }

    @Override
    public JsonGenerator writeStartObject(String key) {
        writeKey(key);
        return writeStartObject();
    }

    @Override
    public JsonGenerator writeKey(String key) {
        Frame frame = stack.peek();
        if (frame == null || frame.kind != Kind.OBJECT) {
            throw new JsonbException("JSON generator writeKey outside object");
        }
        frame.pendingKey = key;
        return this;
    }

    @Override
    public JsonGenerator writeStartArray() {
        stack.push(new Frame(Kind.ARRAY, null, new ArrayList<>()));
        return this;
    }

    @Override
    public JsonGenerator writeStartArray(String key) {
        writeKey(key);
        return writeStartArray();
    }

    @Override
    public JsonGenerator write(String name, JsonValue value) {
        writeKeyed(name, JsonpValues.toJqValue(value));
        return this;
    }

    @Override
    public JsonGenerator write(String name, String value) {
        writeKeyed(name, value == null ? JqNull.NULL : JqString.of(value));
        return this;
    }

    @Override
    public JsonGenerator write(String name, BigInteger value) {
        writeKeyed(name, value == null ? JqNull.NULL
                : JqNumber.ofWire(new BigDecimal(value), value.toString()));
        return this;
    }

    @Override
    public JsonGenerator write(String name, BigDecimal value) {
        writeKeyed(name, value == null ? JqNull.NULL : number(value));
        return this;
    }

    @Override
    public JsonGenerator write(String name, int value) {
        writeKeyed(name, JqNumber.of(value));
        return this;
    }

    @Override
    public JsonGenerator write(String name, long value) {
        writeKeyed(name, JqNumber.of(value));
        return this;
    }

    @Override
    public JsonGenerator write(String name, double value) {
        JqNumber n = number(value);
        writeKeyed(name, n == null ? JqNull.NULL : n);
        return this;
    }

    @Override
    public JsonGenerator write(String name, boolean value) {
        writeKeyed(name, JqBoolean.of(value));
        return this;
    }

    @Override
    public JsonGenerator writeNull(String name) {
        writeKeyed(name, JqNull.NULL);
        return this;
    }

    @Override
    public JsonGenerator writeEnd() {
        if (stack.size() <= 1) {
            throw new JsonbException("JSON generator writeEnd without matching start");
        }
        Frame finished = stack.pop();
        if (finished.kind == Kind.OBJECT) {
            if (finished.pendingKey != null) {
                throw new JsonbException("JSON generator object ended with pending key '"
                        + finished.pendingKey + "'");
            }
            writeValue(finished.object.build());
        } else {
            writeValue(JqArray.of(finished.array));
        }
        return this;
    }

    @Override
    public JsonGenerator write(JsonValue value) {
        writeValue(JsonpValues.toJqValue(value));
        return this;
    }

    @Override
    public JsonGenerator write(String value) {
        writeValue(value == null ? JqNull.NULL : JqString.of(value));
        return this;
    }

    @Override
    public JsonGenerator write(BigDecimal value) {
        writeValue(value == null ? JqNull.NULL : number(value));
        return this;
    }

    @Override
    public JsonGenerator write(BigInteger value) {
        writeValue(value == null ? JqNull.NULL
                : JqNumber.ofWire(new BigDecimal(value), value.toString()));
        return this;
    }

    @Override
    public JsonGenerator write(int value) {
        writeValue(JqNumber.of(value));
        return this;
    }

    @Override
    public JsonGenerator write(long value) {
        writeValue(JqNumber.of(value));
        return this;
    }

    @Override
    public JsonGenerator write(double value) {
        JqNumber n = number(value);
        writeValue(n == null ? JqNull.NULL : n);
        return this;
    }

    @Override
    public JsonGenerator write(boolean value) {
        writeValue(JqBoolean.of(value));
        return this;
    }

    @Override
    public JsonGenerator writeNull() {
        writeValue(JqNull.NULL);
        return this;
    }

    @Override
    public void close() {}

    @Override
    public void flush() {}
}
