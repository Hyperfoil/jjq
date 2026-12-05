package io.hyperfoil.tools.jjq.mapper;

import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MapFieldKeyTest {

    record Holder(Map<String, Integer> m) {}

    private static final JqMapper MAPPER = JqMapper.create();

    private static Map<String, Integer> decode(String json) {
        ClassMapping<Holder> mapping = (ClassMapping<Holder>) MAPPER.getMapping(Holder.class);
        return mapping.readDirect(json.getBytes(StandardCharsets.UTF_8), MAPPER).m();
    }

    private static String onlyKey(Map<String, Integer> map) {
        return map.keySet().iterator().next();
    }

    @ParameterizedTest
    @ValueSource(strings = {"k", "k0000001", "a-key-longer-than-two-words"})
    void repeatedMapFieldKeysAreTheSameString(String key) {
        String json = "{\"m\":{\"" + key + "\":1}}";
        Map<String, Integer> first = decode(json);
        assertEquals(Map.of(key, 1), first);
        assertSame(onlyKey(first), onlyKey(decode(json)));
    }

    @Test
    void anEscapedKeyIsTheSameStringAsItsPlainForm() {
        Map<String, Integer> escaped = decode("{\"m\":{\"esc\\u0061ped\":1}}");
        assertEquals(Map.of("escaped", 1), escaped);
        assertSame(onlyKey(decode("{\"m\":{\"escaped\":1}}")), onlyKey(escaped));
    }

    @Test
    void aKeyWithoutItsClosingQuoteIsNotReturned() {
        JqValues.JqCursor cursor = JqValues.strictCursor("{\"unterminated".getBytes(StandardCharsets.UTF_8));
        assertTrue(cursor.beginDocument());
        assertTrue(cursor.beginObject());
        assertTrue(cursor.nextField());
        assertNull(cursor.readObjectKey());
    }

    @Test
    void aKeyWithoutItsOpeningQuoteIsNotReturned() {
        JqValues.JqCursor cursor = JqValues.strictCursor("{unquoted\":1}".getBytes(StandardCharsets.UTF_8));
        assertTrue(cursor.beginDocument());
        assertTrue(cursor.beginObject());
        assertTrue(cursor.nextField());
        assertNull(cursor.readObjectKey());
    }
}
