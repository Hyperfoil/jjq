package io.hyperfoil.tools.jjq.jsonb;

import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqBoolean;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import jakarta.json.JsonValue;
import jakarta.json.bind.JsonbException;
import jakarta.json.spi.JsonProvider;
import jakarta.json.stream.JsonLocation;
import jakarta.json.stream.JsonParser;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Minimal {@link JsonParser} over a jjq {@link JqValue} tree, used to run
 * JSON-B {@code JsonbDeserializer} implementations without a JSON-P runtime
 * dependency.
 */
final class TreeJsonParser implements JsonParser {

    private static final JsonLocation LOCATION = new JsonLocation() {
        @Override public long getLineNumber() { return 1; }
        @Override public long getColumnNumber() { return 1; }
        @Override public long getStreamOffset() { return 0; }
    };

    private record Token(Event event, JqValue node, String key) {}

    private final List<Token> tokens = new ArrayList<>();
    private final List<Integer> matchingEnd = new ArrayList<>();
    private final Supplier<JsonProvider> providerSupplier;
    private int index = -1;
    private Event currentEvent;

    TreeJsonParser(JqValue root, Supplier<JsonProvider> providerSupplier) {
        this.providerSupplier = providerSupplier;
        flatten(root);
    }

    private void flatten(JqValue value) {
        if (value == null) {
            tokens.add(new Token(Event.VALUE_NULL, io.hyperfoil.tools.jjq.value.JqNull.NULL, null));
            matchingEnd.add(-1);
            return;
        }
        if (value instanceof JqObject object) {
            int start = tokens.size();
            tokens.add(new Token(Event.START_OBJECT, object, null));
            matchingEnd.add(-1);
            for (int i = 0; i < object.size(); i++) {
                String key = object.keyAt(i);
                tokens.add(new Token(Event.KEY_NAME, JqString.of(key), key));
                matchingEnd.add(-1);
                flatten(object.valueAt(i));
            }
            int end = tokens.size();
            tokens.add(new Token(Event.END_OBJECT, object, null));
            matchingEnd.add(-1);
            matchingEnd.set(start, end);
        } else if (value instanceof JqArray array) {
            int start = tokens.size();
            tokens.add(new Token(Event.START_ARRAY, array, null));
            matchingEnd.add(-1);
            for (JqValue element : array) flatten(element);
            int end = tokens.size();
            tokens.add(new Token(Event.END_ARRAY, array, null));
            matchingEnd.add(-1);
            matchingEnd.set(start, end);
        } else if (value instanceof JqNumber number) {
            tokens.add(new Token(Event.VALUE_NUMBER, number, null));
            matchingEnd.add(-1);
        } else if (value instanceof JqBoolean bool) {
            tokens.add(new Token(bool.booleanValue() ? Event.VALUE_TRUE : Event.VALUE_FALSE, bool, null));
            matchingEnd.add(-1);
        } else if (value instanceof JqString string) {
            tokens.add(new Token(Event.VALUE_STRING, string, null));
            matchingEnd.add(-1);
        } else {
            tokens.add(new Token(Event.VALUE_NULL, value, null));
            matchingEnd.add(-1);
        }
    }

    @Override
    public boolean hasNext() {
        return index + 1 < tokens.size();
    }

    @Override
    public Event next() {
        if (!hasNext()) throw new NoSuchElementException("No more JSON parser events");
        index++;
        currentEvent = tokens.get(index).event();
        return currentEvent;
    }

    @Override
    public Event currentEvent() {
        return currentEvent;
    }

    Event peekCurrent() {
        return index >= 0 && index < tokens.size() ? tokens.get(index).event() : null;
    }

    JqValue currentNode() {
        return index >= 0 && index < tokens.size() ? tokens.get(index).node() : null;
    }

    int currentIndex() { return index; }

    int currentMatchingEnd() {
        return index >= 0 && index < tokens.size() ? matchingEnd.get(index) : -1;
    }

    void jumpTo(int newIndex) {
        index = newIndex;
        currentEvent = index >= 0 && index < tokens.size() ? tokens.get(index).event() : null;
    }

    @Override
    public String getString() {
        if (index < 0 || index >= tokens.size()) {
            throw new IllegalStateException("No current parser event");
        }
        Token t = tokens.get(index);
        if (t.event() == Event.KEY_NAME) return t.key();
        if (t.node() instanceof JqString s) return s.stringValue();
        if (t.node() instanceof JqNumber n) return n.toJsonString();
        throw new IllegalStateException("Current event has no string: " + t.event());
    }

    @Override
    public boolean isIntegralNumber() {
        JqValue n = currentNode();
        return n instanceof JqNumber num && num.isIntegral();
    }

    @Override
    public int getInt() {
        JqNumber n = requireNumber();
        return n.intValue();
    }

    @Override
    public long getLong() {
        return requireNumber().longValue();
    }

    @Override
    public BigDecimal getBigDecimal() {
        return requireNumber().decimalValue();
    }

    private JqNumber requireNumber() {
        JqValue n = currentNode();
        if (!(n instanceof JqNumber num)) {
            throw new IllegalStateException("Current event is not a number");
        }
        return num;
    }

    @Override
    public JsonLocation getLocation() {
        return LOCATION;
    }

    @Override
    public JsonObject getObject() {
        if (currentEvent != Event.START_OBJECT) {
            throw new IllegalStateException("getObject() requires START_OBJECT, was "
                    + currentEvent);
        }
        JqValue node = currentNode();
        int end = currentMatchingEnd();
        JsonObject object = (JsonObject) JsonpValues.toJsonValue(node, providerSupplier.get());
        jumpTo(end);
        return object;
    }

    @Override
    public JsonValue getValue() {
        if (currentEvent == Event.START_OBJECT || currentEvent == Event.START_ARRAY) {
            JqValue node = currentNode();
            int end = currentMatchingEnd();
            JsonValue value = JsonpValues.toJsonValue(node, providerSupplier.get());
            jumpTo(end);
            return value;
        }
        if (currentEvent == null || currentEvent == Event.KEY_NAME
                || currentEvent == Event.END_OBJECT || currentEvent == Event.END_ARRAY) {
            throw new IllegalStateException("getValue() requires a value event, was "
                    + currentEvent);
        }
        return JsonpValues.toJsonValue(currentNode(), providerSupplier.get());
    }

    @Override
    public JsonArray getArray() {
        if (currentEvent != Event.START_ARRAY) {
            throw new IllegalStateException("getArray() requires START_ARRAY, was "
                    + currentEvent);
        }
        JqValue node = currentNode();
        int end = currentMatchingEnd();
        JsonArray array = (JsonArray) JsonpValues.toJsonValue(node, providerSupplier.get());
        jumpTo(end);
        return array;
    }

    @Override
    public Stream<Map.Entry<String, JsonValue>> getObjectStream() {
        return getObject().entrySet().stream();
    }

    @Override
    public Stream<JsonValue> getArrayStream() {
        return getArray().stream();
    }

    @Override
    public Stream<JsonValue> getValueStream() {
        if (isInsideContainer()) {
            throw new IllegalStateException("getValueStream() cannot be called inside an object or array");
        }
        if (currentEvent == null && hasNext()) {
            next();
        }
        if (currentEvent == null) {
            return Stream.empty();
        }
        return Stream.of(getValue());
    }

    @Override
    public void skipObject() {
        if (currentEvent == Event.START_OBJECT) {
            jumpTo(currentMatchingEnd());
            return;
        }
        int enclosingEnd = findEnclosingEnd(Event.START_OBJECT);
        if (enclosingEnd >= 0) {
            jumpTo(enclosingEnd);
        }
    }

    @Override
    public void skipArray() {
        if (currentEvent == Event.START_ARRAY) {
            jumpTo(currentMatchingEnd());
            return;
        }
        int enclosingEnd = findEnclosingEnd(Event.START_ARRAY);
        if (enclosingEnd >= 0) {
            jumpTo(enclosingEnd);
        }
    }

    private boolean isInsideContainer() {
        for (int i = index - 1; i >= 0; i--) {
            if (matchingEnd.get(i) > index) {
                return true;
            }
        }
        return false;
    }

    private int findEnclosingEnd(Event startEvent) {
        for (int i = index - 1; i >= 0; i--) {
            int end = matchingEnd.get(i);
            if (end > index) {
                return tokens.get(i).event() == startEvent ? end : -1;
            }
        }
        return -1;
    }

    @Override
    public void close() {}
}
