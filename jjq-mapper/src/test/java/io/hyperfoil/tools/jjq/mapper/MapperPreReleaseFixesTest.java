package io.hyperfoil.tools.jjq.mapper;

import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class MapperPreReleaseFixesTest {

    record Item(String name, int qty) {}

    interface BaseView {}
    record ImplView(String name, int qty) implements BaseView {}

    @JqInclude(JqInclude.Include.NON_ABSENT)
    record AbsentHolder(
            String text,
            String nullable,
            List<String> emptyList,
            Optional<String> optEmpty,
            Optional<String> optPresent,
            OptionalInt optIntEmpty,
            AtomicReference<String> atomEmpty,
            AtomicReference<String> atomPresent
    ) {}

    public abstract static class MixInRename {
        @JqName("renamed") String name;
    }

    public static final class StubItemMapping extends GeneratedMapping<Item> {
        @Override public Class<Item> type() { return Item.class; }
        @Override public Item fromJqValue(JqValue value, JqMapper mapper) {
            return new Item("STUB:" + value.getField("name").stringValue(), 999);
        }
        @Override public JqValue toJqValue(Item instance, JqMapper mapper) {
            return JqObject.builder(1).put("stub", instance.name()).build();
        }
    }

    @Test
    void classOverloadsDeserializeScalarsContainersAndJdkTypes() {
        JqMapper mapper = JqMapper.create();
        assertEquals("hello", mapper.fromJson("\"hello\"", String.class));
        assertEquals("hello", mapper.fromJsonStrict("\"hello\"", String.class));
        assertEquals(42, mapper.fromJson("42", Integer.class));
        assertEquals(42, mapper.fromJsonStrict("42", Integer.class));
        assertEquals(42, mapper.fromJson("42", int.class));
        assertEquals(new BigDecimal("12.34"), mapper.fromJsonStrict("12.34", BigDecimal.class));
        assertEquals(LocalDate.of(2026, 12, 17), mapper.fromJsonStrict("\"2026-12-17\"", LocalDate.class));
        UUID id = UUID.randomUUID();
        assertEquals(id, mapper.fromJsonStrict("\"" + id + "\"", UUID.class));
        assertEquals(Map.of("a", 1L), mapper.fromJsonStrict("{\"a\":1}", Map.class));
        assertEquals(List.of(1L, 2L), mapper.fromJsonStrict("[1,2]", List.class));
        assertEquals(Map.of("x", true), mapper.fromJsonStrict("{\"x\":true}", Object.class));
        assertEquals("{\"x\":true}", mapper.fromJsonStrict("{\"x\":true}", JqValue.class).toJsonString());
        assertEquals("hello", mapper.fromDocument(JqValues.parseDocument("\"hello\""), String.class));
        assertArrayEquals(new String[]{"a", "b"}, mapper.fromJsonStrict("[\"a\",\"b\"]", String[].class));
    }

    @Test
    void typeTokenOverloadsWorkAcrossAllEntryPoints() {
        JqMapper mapper = JqMapper.create();
        TypeToken<List<Item>> listToken = new TypeToken<>() {};
        String json = "[{\"name\":\"apple\",\"qty\":3}]";
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);

        List<Item> expected = List.of(new Item("apple", 3));
        assertEquals(expected, mapper.fromJson(json, listToken));
        assertEquals(expected, mapper.fromJson(bytes, listToken));
        assertEquals(expected, mapper.fromJson(bytes, 0, bytes.length, listToken));
        assertEquals(expected, mapper.fromJson(new ByteArrayInputStream(bytes), listToken));
        assertEquals(expected, mapper.fromJson(new StringReader(json), listToken));
        assertEquals(expected, mapper.fromJsonStrict(json, listToken));
        assertEquals(expected, mapper.fromJsonStrict(bytes, listToken));
        assertEquals(expected, mapper.fromJsonStrict(bytes, 0, bytes.length, listToken));
        assertEquals(expected, mapper.fromJsonStrict(new ByteArrayInputStream(bytes), listToken));
        assertEquals(expected, mapper.fromJsonStrict(new StringReader(json), listToken));
        assertEquals(expected, mapper.fromJqValue(JqValues.parse(json), listToken));
        assertEquals(expected, mapper.convertValue(List.of(Map.of("name", "apple", "qty", 3)), listToken));

        byte[] ndjson = "[{\"name\":\"a\",\"qty\":1}]\n[{\"name\":\"b\",\"qty\":2}]\n".getBytes(StandardCharsets.UTF_8);
        try (var s = mapper.streamFromJsonStrict(new ByteArrayInputStream(ndjson), listToken)) {
            assertEquals(List.of(List.of(new Item("a", 1)), List.of(new Item("b", 2))), s.toList());
        }
    }

    @Test
    void registeredConverterAndMixInOverridePreRegisteredGeneratedMapping() {
        JqMapper withMixIn = JqMapper.builder()
                .register(new StubItemMapping())
                .addMixIn(Item.class, MixInRename.class)
                .build();
        assertEquals("{\"renamed\":\"x\",\"qty\":1}", withMixIn.toJson(new Item("x", 1)));
        assertEquals(new Item("x", 1), withMixIn.fromJson("{\"renamed\":\"x\",\"qty\":1}", Item.class));

        ValueConverter<Item> custom = new ValueConverter<>() {
            @Override public Item fromJqValue(JqValue value) {
                return new Item("CONV:" + value.stringValue(), 7);
            }
            @Override public JqValue toJqValue(Item value) {
                return JqString.of(value.name());
            }
        };
        JqMapper withConv = JqMapper.builder()
                .register(new StubItemMapping())
                .registerConverter(Item.class, custom)
                .build();
        assertEquals("\"pear\"", withConv.toJson(new Item("pear", 2)));
        assertEquals(new Item("CONV:pear", 7), withConv.fromJson("\"pear\"", Item.class));
    }

    @Test
    void polyFamilyRegisteredEvenWhenGeneratedMappingsDisabled() {
        PolyConfig poly = new PolyConfig("kind", Map.of("impl", ImplView.class), false);
        JqMapper mapper = JqMapper.builder()
                .generatedMappingsEnabled(false)
                .registerPoly(BaseView.class, poly)
                .build();
        BaseView parsed = mapper.fromJson("{\"kind\":\"impl\",\"name\":\"ok\",\"qty\":5}", BaseView.class);
        assertEquals(new ImplView("ok", 5), parsed);
    }

    @Test
    void containerDirectReaderDoesNotBypassContainerConverter() {
        ValueConverter<Item[]> arrConv = new ValueConverter<>() {
            @Override public Item[] fromJqValue(JqValue value) {
                return new Item[]{new Item("CUSTOM", value.size())};
            }
            @Override public JqValue toJqValue(Item[] value) {
                return JqNull.NULL;
            }
        };
        JqMapper mapper = JqMapper.builder()
                .registerConverter(Item[].class, arrConv)
                .build();
        Item[] items = mapper.fromJsonStrict("[{\"name\":\"a\",\"qty\":1},{\"name\":\"b\",\"qty\":2}]", Item[].class);
        assertEquals(1, items.length);
        assertEquals(new Item("CUSTOM", 2), items[0]);
    }

    @Test
    void declaredTypeSerializationHonorsWrapRootPrettyPrintAndWriter() throws Exception {
        JqMapper mapper = JqMapper.builder()
                .wrapRootValue(true)
                .prettyPrint(true)
                .build();
        ImplView v = new ImplView("a", 1);
        String asDeclared = mapper.toJson(v, BaseView.class);
        assertTrue(asDeclared.contains("\"ImplView\""), "expected wrapped root: " + asDeclared);
        assertTrue(asDeclared.contains("\n"), "expected pretty output: " + asDeclared);
        assertEquals(asDeclared, new String(mapper.toJsonBytes(v, BaseView.class), StandardCharsets.UTF_8));

        ByteArrayOutputStream os = new ByteArrayOutputStream();
        mapper.writeJson(v, BaseView.class, os);
        assertEquals(asDeclared, os.toString(StandardCharsets.UTF_8));

        StringWriter sw = new StringWriter();
        mapper.writeJson(v, BaseView.class, sw);
        assertEquals(asDeclared, sw.toString());

        // Compact writeJson(Object, Type, Writer) streams cleanly
        JqMapper compact = JqMapper.create();
        StringWriter csw = new StringWriter();
        compact.writeJson(v, BaseView.class, csw);
        assertEquals("{\"name\":\"a\",\"qty\":1}", csw.toString());
    }

    @Test
    void nonAbsentExcludesNullAndEmptyOptionalsWhileKeepingEmptyStringAndList() {
        JqMapper mapper = JqMapper.create();
        AbsentHolder h = new AbsentHolder(
                "",
                null,
                List.of(),
                Optional.empty(),
                Optional.of("hi"),
                OptionalInt.empty(),
                new AtomicReference<>(null),
                new AtomicReference<>("val")
        );
        String json = mapper.toJson(h);
        JqValue parsed = JqValues.parse(json);
        assertTrue(parsed.has("text"), "empty string retained under NON_ABSENT: " + json);
        assertTrue(parsed.has("emptyList"), "empty list retained under NON_ABSENT: " + json);
        assertFalse(parsed.has("nullable"), "null excluded: " + json);
        assertFalse(parsed.has("optEmpty"), "Optional.empty excluded: " + json);
        assertEquals("hi", parsed.getField("optPresent").stringValue());
        assertFalse(parsed.has("optIntEmpty"), "OptionalInt.empty excluded: " + json);
        assertFalse(parsed.has("atomEmpty"), "AtomicReference(null) excluded: " + json);
        assertEquals("val", parsed.getField("atomPresent").stringValue());
    }
}
