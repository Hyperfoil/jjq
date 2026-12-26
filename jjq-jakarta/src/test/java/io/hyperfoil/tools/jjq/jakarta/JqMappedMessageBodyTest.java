package io.hyperfoil.tools.jjq.jakarta;

import io.hyperfoil.tools.jjq.mapper.JqField;
import io.hyperfoil.tools.jjq.mapper.JqIgnore;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqType;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class JqMappedMessageBodyTest {

    private final JqMappedMessageBodyReader reader = new JqMappedMessageBodyReader();
    private final JqMappedMessageBodyWriter writer = new JqMappedMessageBodyWriter();

    private static JqMapper writerMapper() {
        return JqMapper.create();
    }

    // ---- Test records ----

    @JqMapped
    record SimpleUser(String name, int age, boolean active) {}

    @io.hyperfoil.tools.jjq.mapper.JqId
    @JqMapped
    record IdUser(String id, String name) {}

    @JqMapped
    record WithJqField(
            String user,
            @JqField(".config.timeout") int timeout
    ) {}

    @JqMapped
    record WithIgnored(
            String name,
            @JqIgnore String secret
    ) {}

    interface PublicView {}

    interface InternalView extends PublicView {}

    @JqMapped
    record Viewed(@io.hyperfoil.tools.jjq.mapper.JqView(PublicView.class) String name,
                  @io.hyperfoil.tools.jjq.mapper.JqView(InternalView.class) String secret) {}

    @io.hyperfoil.tools.jjq.mapper.JqView(PublicView.class)
    static void publicEndpoint() {}

    private static Annotation[] publicViewAnnotations() throws Exception {
        return JqMappedMessageBodyTest.class.getDeclaredMethod("publicEndpoint")
                .getAnnotations();
    }

    // Non-annotated record — should NOT be handled
    record PlainRecord(String name) {}

    // ---- isReadable / isWriteable ----

    @Test
    void isReadable_jqMappedRecord() {
        assertTrue(reader.isReadable(SimpleUser.class, SimpleUser.class, null, null));
    }

    @Test
    void isReadable_nonAnnotatedRecord() {
        assertFalse(reader.isReadable(PlainRecord.class, PlainRecord.class, null, null));
    }

    @Test
    void isReadable_plainClass() {
        assertFalse(reader.isReadable(String.class, String.class, null, null));
    }

    // ---- Collection matrix anchors for the build-time report mirror (#198) ----

    java.util.List<SimpleUser> userListField;
    java.util.List<String> stringListField;
    java.util.Map<String, SimpleUser> userMapField;
    java.util.Map<String, Integer> intMapField;
    java.util.List rawListField;
    SimpleUser[] userArrayField;

    private static java.lang.reflect.Type genericType(String field) throws Exception {
        return JqMappedMessageBodyTest.class.getDeclaredField(field).getGenericType();
    }

    @Test
    void isReadable_collectionMatrix() throws Exception {
        assertTrue(reader.isReadable(java.util.List.class, genericType("userListField"), null, null));
        assertFalse(reader.isReadable(java.util.List.class, genericType("stringListField"), null, null));
        assertTrue(reader.isReadable(java.util.Map.class, genericType("userMapField"), null, null));
        assertFalse(reader.isReadable(java.util.Map.class, genericType("intMapField"), null, null));
        assertFalse(reader.isReadable(java.util.List.class, genericType("rawListField"), null, null));
        assertTrue(reader.isReadable(SimpleUser[].class, genericType("userArrayField"), null, null));
    }

    @Test
    void isWriteable_collectionMatrix() throws Exception {
        assertTrue(writer.isWriteable(java.util.List.class, genericType("userListField"), null, null));
        assertFalse(writer.isWriteable(java.util.Map.class, genericType("intMapField"), null, null));
    }

    @Test
    void isWriteable_jqMappedRecord() {
        assertTrue(writer.isWriteable(SimpleUser.class, SimpleUser.class, null, null));
    }

    @Test
    void isWriteable_nonAnnotatedRecord() {
        assertFalse(writer.isWriteable(PlainRecord.class, PlainRecord.class, null, null));
    }

    @io.hyperfoil.tools.jjq.mapper.JqType(discriminator = "method",
            existingProperty = true, mappings = {
                    @io.hyperfoil.tools.jjq.mapper.JqSubtype(value = "A", type = PolyA.class),
                    @io.hyperfoil.tools.jjq.mapper.JqSubtype(value = "B", type = PolyB.class)
            })
    sealed interface PolyFamily permits PolyA, PolyB {}

    record PolyA(String method, String a) implements PolyFamily {}

    record PolyB(String method, String b) implements PolyFamily {}

    @io.hyperfoil.tools.jjq.mapper.JqKeys(value = {
            @io.hyperfoil.tools.jjq.mapper.JqKey(value = "a", type = KeyA.class)
    }, defaultSubtype = KeyB.class)
    sealed interface KeyFamily permits KeyA, KeyB {}

    record KeyA(int a) implements KeyFamily {}

    record KeyB(int b) implements KeyFamily {}

    @Test
    void isReadable_polyFamilies() {
        assertTrue(reader.isReadable(PolyFamily.class, PolyFamily.class, null, null));
        assertTrue(reader.isReadable(KeyFamily.class, KeyFamily.class, null, null));
    }

    @Test
    void isWriteable_polyFamilies() {
        assertTrue(writer.isWriteable(PolyFamily.class, PolyFamily.class, null, null));
        assertTrue(writer.isWriteable(KeyFamily.class, KeyFamily.class, null, null));
    }

    @Test
    void readFrom_polyFamilyDispatches() throws IOException {
        Object result = readJson("{\"method\":\"B\",\"b\":\"x\"}", PolyFamily.class);
        assertEquals(new PolyB("B", "x"), result);
        Object keys = readJson("{\"a\":1}", KeyFamily.class);
        assertEquals(new KeyA(1), keys);
    }

    // ---- Read (deserialize) ----

    @Test
    void readFrom_simpleRecord() throws IOException {
        String json = "{\"name\":\"Alice\",\"age\":30,\"active\":true}";
        Object result = readJson(json, SimpleUser.class);
        assertInstanceOf(SimpleUser.class, result);
        SimpleUser user = (SimpleUser) result;
        assertEquals("Alice", user.name());
        assertEquals(30, user.age());
        assertTrue(user.active());
    }

    @Test
    void readFrom_withJqField() throws IOException {
        String json = "{\"user\":\"Alice\",\"config\":{\"timeout\":30}}";
        Object result = readJson(json, WithJqField.class);
        assertInstanceOf(WithJqField.class, result);
        WithJqField wf = (WithJqField) result;
        assertEquals("Alice", wf.user());
        assertEquals(30, wf.timeout());
    }

    @Test
    void readFrom_withIgnored() throws IOException {
        String json = "{\"name\":\"Alice\",\"secret\":\"password123\"}";
        Object result = readJson(json, WithIgnored.class);
        assertInstanceOf(WithIgnored.class, result);
        WithIgnored wi = (WithIgnored) result;
        assertEquals("Alice", wi.name());
        assertNull(wi.secret());
    }

    @Test
    void readFrom_emptyStream() throws IOException {
        Object result = readJson("", SimpleUser.class);
        assertNull(result);
    }

    @Test
    void readFrom_nullLiteral_returnsNull() throws IOException {
        assertNull(readJson("null", SimpleUser.class));
    }

    @Test
    void readFrom_malformedJson_isBadRequest() {
        JqBadRequestException e = assertThrows(JqBadRequestException.class,
                () -> readJson("{bad", SimpleUser.class));
        assertEquals(400, e.status());
        assertFalse(e.getMessage().isBlank());
    }

    @Test
    void readFrom_trailingContent_isBadRequest() {
        assertThrows(JqBadRequestException.class,
                () -> readJson("{\"name\":\"Alice\",\"age\":30,\"active\":true} trailing", SimpleUser.class));
    }

    @Test
    void readFrom_duplicateKeys_isBadRequest() {
        assertThrows(JqBadRequestException.class,
                () -> readJson("{\"name\":\"Alice\",\"name\":\"Bob\",\"age\":30,\"active\":true}", SimpleUser.class));
    }

    @Test
    void readFrom_shapeMismatch_isBadRequest() {
        assertThrows(JqBadRequestException.class, () -> readJson("[1,2,3]", SimpleUser.class));
    }

    @Test
    void readFrom_unknownField_ignoredByDefault() throws IOException {
        Object result = readJson(
                "{\"name\":\"Alice\",\"age\":30,\"active\":true,\"nickname\":\"Al\"}", SimpleUser.class);
        assertEquals(new SimpleUser("Alice", 30, true), result);
    }

    @Test
    void readFrom_unknownField_strictMapper_isBadRequest() {
        var strictReader = new JqMappedMessageBodyReader(
                JqMapper.builder().failOnUnknownProperties(true).build());
        assertThrows(JqBadRequestException.class, () -> readJson(strictReader,
                "{\"name\":\"Alice\",\"age\":30,\"active\":true,\"nickname\":\"Al\"}", SimpleUser.class));
    }

    // ---- Write (serialize) ----

    @Test
    void writeTo_simpleRecord() throws IOException {
        SimpleUser user = new SimpleUser("Bob", 25, false);
        String json = writeJson(user);
        assertTrue(json.contains("\"name\":\"Bob\""));
        assertTrue(json.contains("\"age\":25"));
        assertTrue(json.contains("\"active\":false"));
    }

    @Test
    void writeTo_null() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writer.writeTo(null, SimpleUser.class, SimpleUser.class, null, null, null, out);
        assertEquals(0, out.size());
    }

    @Test
    void writeTo_withIgnored() throws IOException {
        WithIgnored wi = new WithIgnored("Alice", "password123");
        String json = writeJson(wi);
        assertTrue(json.contains("\"name\":\"Alice\""));
        // secret should not appear in output
        assertFalse(json.contains("password123"));
    }

    // ---- Round-trip ----

    @Test
    void roundTrip() throws IOException {
        SimpleUser original = new SimpleUser("Alice", 30, true);
        String json = writeJson(original);
        Object restored = readJson(json, SimpleUser.class);
        assertEquals(original, restored);
    }

    // ---- Collections of mapped types (issue #152) ----

    @JqType
    sealed interface Pet permits Cat, Dog {}

    record Cat(int lives) implements Pet {}

    record Dog(boolean good) implements Pet {}

    private static java.lang.reflect.Type listOfUsers() {
        return new io.hyperfoil.tools.jjq.mapper.TypeToken<java.util.List<SimpleUser>>() {}.getType();
    }

    private static java.lang.reflect.Type listOfIdUsers() {
        return new io.hyperfoil.tools.jjq.mapper.TypeToken<java.util.List<IdUser>>() {}.getType();
    }

    private static java.lang.reflect.Type setOfUsers() {
        return new io.hyperfoil.tools.jjq.mapper.TypeToken<java.util.Set<SimpleUser>>() {}.getType();
    }

    private static java.lang.reflect.Type mapOfUsers() {
        return new io.hyperfoil.tools.jjq.mapper.TypeToken<java.util.Map<String, SimpleUser>>() {}.getType();
    }

    private static java.lang.reflect.Type listOfPets() {
        return new io.hyperfoil.tools.jjq.mapper.TypeToken<java.util.List<Pet>>() {}.getType();
    }

    private static java.lang.reflect.Type listOfJqValues() {
        return new io.hyperfoil.tools.jjq.mapper.TypeToken<java.util.List<JqValue>>() {}.getType();
    }

    @Test
    void isReadable_collectionOfMapped() {
        assertTrue(reader.isReadable(java.util.List.class, listOfUsers(), null, null));
        assertTrue(reader.isReadable(java.util.Set.class, setOfUsers(), null, null));
        assertTrue(reader.isReadable(java.util.Map.class, mapOfUsers(), null, null));
        assertTrue(reader.isReadable(SimpleUser[].class, SimpleUser[].class, null, null));
        assertTrue(reader.isReadable(java.util.List.class, listOfPets(), null, null));
        assertTrue(reader.isReadable(java.util.List.class, listOfJqValues(), null, null));
    }

    @Test
    void isReadable_collectionOfScalarsDeclines() {
        java.lang.reflect.Type strings =
                new io.hyperfoil.tools.jjq.mapper.TypeToken<java.util.List<String>>() {}.getType();
        java.lang.reflect.Type stringMap =
                new io.hyperfoil.tools.jjq.mapper.TypeToken<java.util.Map<String, String>>() {}.getType();
        java.lang.reflect.Type nested =
                new io.hyperfoil.tools.jjq.mapper.TypeToken<java.util.List<java.util.List<SimpleUser>>>() {}.getType();
        java.lang.reflect.Type objectKeys =
                new io.hyperfoil.tools.jjq.mapper.TypeToken<java.util.Map<Object, SimpleUser>>() {}.getType();
        assertFalse(reader.isReadable(java.util.List.class, strings, null, null));
        assertFalse(reader.isReadable(java.util.Map.class, stringMap, null, null));
        assertFalse(reader.isReadable(java.util.List.class, nested, null, null));
        assertFalse(reader.isReadable(java.util.Map.class, objectKeys, null, null));
        assertFalse(reader.isReadable(java.util.List.class, java.util.List.class, null, null));
        assertFalse(reader.isReadable(String.class, String.class, null, null));
    }

    @Test
    void isWriteable_collectionOfMapped() {
        assertTrue(writer.isWriteable(java.util.List.class, listOfUsers(), null, null));
        assertTrue(writer.isWriteable(java.util.Map.class, mapOfUsers(), null, null));
        assertFalse(writer.isWriteable(java.util.List.class, java.util.List.class, null, null));
    }

    private static java.lang.reflect.Type futureOfUsers() {
        return new io.hyperfoil.tools.jjq.mapper.TypeToken<
                java.util.concurrent.CompletableFuture<java.util.List<SimpleUser>>>() {}.getType();
    }

    @Test
    void isWriteable_asyncWrapperOfMappedCollection() {
        // RESTEasy passes the declared Uni<...>/CompletionStage<...> return
        // type; the framework resolves the wrapper before writing, so the
        // writer must match the bound collection or a toString fallback wins.
        assertTrue(writer.isWriteable(java.util.List.class, futureOfUsers(), null, null));
    }

    @Test
    void readFrom_listRoundTrips() throws IOException {
        Object result = readGeneric(
                "[{\"name\":\"Alice\",\"age\":30,\"active\":true},{\"name\":\"Bob\",\"age\":25,\"active\":false}]",
                java.util.List.class, listOfUsers());
        assertEquals(java.util.List.of(
                new SimpleUser("Alice", 30, true),
                new SimpleUser("Bob", 25, false)), result);
    }

    @Test
    void readFrom_setAndMapRoundTrip() throws IOException {
        Object set = readGeneric("[{\"name\":\"Alice\",\"age\":30,\"active\":true}]",
                java.util.Set.class, setOfUsers());
        assertEquals(java.util.Set.of(new SimpleUser("Alice", 30, true)), set);
        Object map = readGeneric("{\"lead\":{\"name\":\"Alice\",\"age\":30,\"active\":true}}",
                java.util.Map.class, mapOfUsers());
        assertEquals(java.util.Map.of("lead", new SimpleUser("Alice", 30, true)), map);
    }

    @Test
    void readFrom_arrayRoundTrips() throws IOException {
        Object result = readGeneric("[{\"name\":\"Alice\",\"age\":30,\"active\":true}]",
                SimpleUser[].class, SimpleUser[].class);
        assertTrue(result instanceof SimpleUser[]);
        assertEquals(1, ((SimpleUser[]) result).length);
        assertEquals(new SimpleUser("Alice", 30, true), ((SimpleUser[]) result)[0]);
    }

    @Test
    void readFrom_familyListDispatchesPerElement() throws IOException {
        Object result = readGeneric(
                "[{\"type\":\"Cat\",\"lives\":9},{\"type\":\"Dog\",\"good\":true}]",
                java.util.List.class, listOfPets());
        assertEquals(java.util.List.of(new Cat(9), new Dog(true)), result);
    }

    @Test
    void readFrom_elementFailureCarriesIndexPath() {
        JqBadRequestException e = assertThrows(JqBadRequestException.class, () -> readGeneric(
                "[{\"name\":\"Alice\",\"age\":30,\"active\":true},{\"name\":\"Bob\",\"age\":{}}]",
                java.util.List.class, listOfUsers()));
        assertTrue(e.getMessage().contains("[1]"), e.getMessage());
        assertTrue(e.getMessage().contains("age"), e.getMessage());
    }

    @Test
    void readFrom_nullLiteralList_returnsNull() throws IOException {
        assertNull(readGeneric("null", java.util.List.class, listOfUsers()));
    }

    @Test
    void readFrom_emptyArray_bindsEmpty() throws IOException {
        assertEquals(java.util.List.of(), readGeneric("[]", java.util.List.class, listOfUsers()));
    }

    @Test
    void readFrom_strictUnknownInElement_isBadRequest() {
        var strictReader = new JqMappedMessageBodyReader(
                JqMapper.builder().failOnUnknownProperties(true).build());
        JqBadRequestException e = assertThrows(JqBadRequestException.class, () -> readGeneric(strictReader,
                "[{\"name\":\"Alice\",\"age\":30,\"active\":true,\"nickname\":\"Al\"}]",
                java.util.List.class, listOfUsers()));
        assertTrue(e.getMessage().contains("nickname"), e.getMessage());
    }

    @Test
    void writeTo_listRoundTrips() throws IOException {
        String json = writeGeneric(
                java.util.List.of(new SimpleUser("Alice", 30, true), new SimpleUser("Bob", 25, false)),
                java.util.List.class, listOfUsers());
        assertEquals(java.util.List.of(
                new SimpleUser("Alice", 30, true),
                new SimpleUser("Bob", 25, false)),
                readGeneric(json, java.util.List.class, listOfUsers()));
    }

    // ---- Collection shapes (issue #184 characterization) ----

    @Test
    void writeTo_homogeneousListExact() throws IOException {
        String json = writeGeneric(
                java.util.List.of(new SimpleUser("Alice", 30, true), new SimpleUser("Bob", 25, false)),
                java.util.List.class, listOfUsers());
        assertEquals("[{\"name\":\"Alice\",\"age\":30,\"active\":true},"
                + "{\"name\":\"Bob\",\"age\":25,\"active\":false}]", json);
    }

    @Test
    void writeTo_heterogeneousListExact() throws IOException {
        var mixed = new java.util.ArrayList<>();
        mixed.add(new SimpleUser("Alice", 30, true));
        mixed.add(null);
        mixed.add(new WithIgnored("Bob", "secret"));
        mixed.add(JqString.of("tail"));
        String json = writeGeneric(mixed, java.util.List.class, listOfUsers());
        assertEquals("[{\"name\":\"Alice\",\"age\":30,\"active\":true},null,"
                + "{\"name\":\"Bob\"},\"tail\"]", json);
    }

    @Test
    void writeTo_emptyList() throws IOException {
        assertEquals("[]", writeGeneric(java.util.List.of(),
                java.util.List.class, listOfUsers()));
    }

    @Test
    void writeTo_allNullList() throws IOException {
        assertEquals("[null,null]", writeGeneric(
                java.util.Arrays.asList(null, null),
                java.util.List.class, listOfUsers()));
    }

    @Test
    void writeTo_objectArrayExact() throws IOException {
        String json = writeGeneric(
                new SimpleUser[]{new SimpleUser("Alice", 30, true)},
                SimpleUser[].class, SimpleUser[].class);
        assertEquals("[{\"name\":\"Alice\",\"age\":30,\"active\":true}]", json);
    }

    @Test
    void writeTo_injectedDiscriminatorSurvivesList() throws IOException {
        String json = writeGeneric(java.util.List.of(new Cat(9), new Dog(true)),
                java.util.List.class, listOfPets());
        assertTrue(json.contains("\"type\":\"Cat\""), json);
        assertTrue(json.contains("\"type\":\"Dog\""), json);
        assertEquals(java.util.List.of(new Cat(9), new Dog(true)),
                readGeneric(json, java.util.List.class, listOfPets()));
    }

    @Test
    void writeTo_mapAndJqValueList() throws IOException {
        String map = writeGeneric(java.util.Map.of("lead", new SimpleUser("Alice", 30, true)),
                java.util.Map.class, mapOfUsers());
        assertTrue(map.contains("\"lead\""), map);
        String values = writeGeneric(java.util.List.of(JqValues.parse("{\"a\":1}")),
                java.util.List.class, listOfJqValues());
        assertEquals("[{\"a\":1}]", values);
    }

    // ---- Collections serialize element-wise without a tree ----

    /** Hand-written generated mapping: records invocations of the direct path. */
    static final class SpyUserMapping extends io.hyperfoil.tools.jjq.mapper.GeneratedMapping<SimpleUser> {
        int appendCalls;

        @Override
        public Class<SimpleUser> type() {
            return SimpleUser.class;
        }

        @Override
        public SimpleUser fromJqValue(JqValue value, JqMapper mapper) {
            throw new UnsupportedOperationException();
        }

        @Override
        public JqValue toJqValue(SimpleUser user, JqMapper mapper) {
            var builder = io.hyperfoil.tools.jjq.value.JqObject.builder(3);
            builder.put("name", io.hyperfoil.tools.jjq.value.JqString.of(user.name()));
            builder.put("age", io.hyperfoil.tools.jjq.value.JqNumber.of(user.age()));
            builder.put("active", io.hyperfoil.tools.jjq.value.JqBoolean.of(user.active()));
            return builder.build();
        }

        @Override
        public void appendJsonBytes(SimpleUser user,
                                    io.hyperfoil.tools.jjq.value.ByteOutput out,
                                    JqMapper mapper) {
            appendCalls++;
            out.writeByte('{');
            JqValues.appendJsonString(out, "name");
            out.writeByte(':');
            JqValues.appendJsonString(out, user.name());
            out.writeByte(',');
            JqValues.appendJsonString(out, "age");
            out.writeByte(':');
            out.writeLong(user.age());
            out.writeByte(',');
            JqValues.appendJsonString(out, "active");
            out.writeByte(':');
            if (user.active()) out.writeTrue(); else out.writeFalse();
            out.writeByte('}');
        }
    }

    private static JqMappedMessageBodyWriter writerWith(SpyUserMapping spy) {
        return new JqMappedMessageBodyWriter(JqMapper.builder().register(spy).build());
    }

    private String writeGeneric(JqMappedMessageBodyWriter writer, Object value,
                                Class<?> type, java.lang.reflect.Type genericType)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writer.writeTo(value, type, genericType, null, null, null, out);
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void writeTo_listDispatchesPerElement() throws IOException {
        SpyUserMapping spy = new SpyUserMapping();
        var users = java.util.List.of(
                new SimpleUser("Alice", 30, true),
                new SimpleUser("Bob", 25, false));
        String json = writeGeneric(writerWith(spy), users, java.util.List.class, listOfUsers());
        assertEquals(2, spy.appendCalls);
        assertEquals("[{\"name\":\"Alice\",\"age\":30,\"active\":true},"
                + "{\"name\":\"Bob\",\"age\":25,\"active\":false}]", json);
    }

    @Test
    void writeTo_collectionMatchesTreeExactly() throws IOException {
        var users = java.util.List.of(
                new SimpleUser("Alice", 30, true),
                new SimpleUser("Bob", 25, false));
        assertEquals(treeBytes(users), writeGeneric(users, java.util.List.class, listOfUsers()));
        assertEquals("[]", writeGeneric(java.util.List.of(), java.util.List.class, listOfUsers()));
        assertEquals(treeBytes(java.util.Map.of("lead", new SimpleUser("Alice", 30, true))),
                writeGeneric(java.util.Map.of("lead", new SimpleUser("Alice", 30, true)),
                        java.util.Map.class, mapOfUsers()));
        assertEquals(treeBytes(new SimpleUser[]{new SimpleUser("Alice", 30, true)}),
                writeGeneric(new SimpleUser[]{new SimpleUser("Alice", 30, true)},
                        SimpleUser[].class, SimpleUser[].class));
    }

    @Test
    void writeTo_idCollectionDedupsLikeTree() throws IOException {
        // A repeated @JqId instance in one response collection renders as
        // object plus id reference under one scope — the same dedup a single
        // tree conversion applies. Previously each element entered a fresh
        // scope and duplicated the full object.
        var alice = new IdUser("a1", "Alice");
        var list = java.util.Arrays.asList(alice, alice);
        var mapper = JqMapper.create();
        final String[] tree = new String[1];
        mapper.runInIdentityScope(() -> tree[0] = io.hyperfoil.tools.jjq.mapper.TypeConverter
                .toJqValue(list, mapper).toJsonString());
        assertEquals("[{\"id\":\"a1\",\"name\":\"Alice\"},\"a1\"]", tree[0]);
        assertEquals(tree[0], writeGeneric(new JqMappedMessageBodyWriter(mapper), list,
                java.util.List.class, listOfIdUsers()));
    }

    @Test
    void writeTo_collectionNullsMatchTreeExactly() throws IOException {
        var withNull = java.util.Arrays.asList(new SimpleUser("Alice", 30, true), null);
        assertEquals(treeBytes(withNull),
                writeGeneric(withNull, java.util.List.class, listOfUsers()));
        var nullValue = new java.util.LinkedHashMap<String, SimpleUser>();
        nullValue.put("lead", null);
        assertEquals(treeBytes(nullValue),
                writeGeneric(nullValue, java.util.Map.class, mapOfUsers()));
    }

    private String treeBytes(Object value) {
        return new String(io.hyperfoil.tools.jjq.value.JqValues.serializeToBytes(
                io.hyperfoil.tools.jjq.mapper.TypeConverter.toJqValue(value, JqMapper.create())),
                StandardCharsets.UTF_8);
    }

    // ---- Helpers ----

    private Object readJson(String json, Class<?> type) throws IOException {
        return readGeneric(json, type, type);
    }

    @SuppressWarnings("unchecked")
    private Object readJson(JqMappedMessageBodyReader reader, String json, Class<?> type) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        return reader.readFrom(
                (Class<Object>) type, type, null, null, null,
                new ByteArrayInputStream(bytes));
    }

    @SuppressWarnings("unchecked")
    private Object readGeneric(String json, Class<?> type, java.lang.reflect.Type genericType)
            throws IOException {
        return readGeneric(reader, json, type, genericType);
    }

    @SuppressWarnings("unchecked")
    private Object readGeneric(JqMappedMessageBodyReader reader, String json,
                               Class<?> type, java.lang.reflect.Type genericType) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        return reader.readFrom(
                (Class<Object>) type, genericType, null, null, null,
                new ByteArrayInputStream(bytes));
    }

    private String writeJson(Object value) throws IOException {
        return writeGeneric(value, value.getClass(), value.getClass());
    }

    private String writeGeneric(Object value, Class<?> type, java.lang.reflect.Type genericType)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writer.writeTo(value, type, genericType, null, null, null, out);
        return out.toString(StandardCharsets.UTF_8);
    }

    // ---- Strict dispatch through registered readers (issue #174) ----

    /** Stub reader with scripted outcomes and invocation tracking. */
    static final class StubReader implements io.hyperfoil.tools.jjq.mapper.DirectReader<SimpleUser> {
        int invocations;
        boolean fallBack;

        @Override
        public Class<SimpleUser> type() {
            return SimpleUser.class;
        }

        @Override
        public SimpleUser read(byte[] json, JqMapper mapper) {
            invocations++;
            if (fallBack) throw new io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException();
            return new SimpleUser("direct", 1, true);
        }
    }

    private static JqMappedMessageBodyReader readerWith(StubReader stub) {
        return new JqMappedMessageBodyReader(
                JqMapper.builder().registerDirectReader(stub).build());
    }

    @Test
    void readFrom_registeredReaderServesCanonicalInput() throws IOException {
        StubReader stub = new StubReader();
        Object result = readJson(readerWith(stub),
                "{\"name\":\"Alice\",\"age\":30,\"active\":true}", SimpleUser.class);
        assertEquals(new SimpleUser("direct", 1, true), result);
        assertEquals(1, stub.invocations);
    }

    @Test
    void readFrom_readerFallbackBindsExactly() throws IOException {
        StubReader stub = new StubReader();
        stub.fallBack = true;
        // Coercion binds through the fallback exactly as without a reader.
        Object result = readJson(readerWith(stub),
                "{\"name\":42,\"age\":30,\"active\":true}", SimpleUser.class);
        assertEquals(new SimpleUser("42", 30, true), result);
        assertEquals(1, stub.invocations);
    }

    @Test
    void readFrom_readerFallbackKeepsErrorClassification() throws IOException {
        StubReader stub = new StubReader();
        stub.fallBack = true;
        JqMappedMessageBodyReader withReader = readerWith(stub);
        // Parse errors stay parse errors (400 "Invalid JSON").
        JqBadRequestException parse = assertThrows(JqBadRequestException.class,
                () -> readJson(withReader, "{bad", SimpleUser.class));
        assertEquals(400, parse.status());
        // Binding errors stay binding errors.
        assertThrows(JqBadRequestException.class,
                () -> readJson(withReader, "{\"name\":{},\"age\":30,\"active\":true}", SimpleUser.class));
        // Empty and null bodies still bind null without consulting the reader
        // for empty input; JSON null consults it first, then binds null.
        assertNull(readJson(withReader, "", SimpleUser.class));
        assertNull(readJson(withReader, "null", SimpleUser.class));
        assertEquals(3, stub.invocations);
    }

    @Test
    void readFrom_collectionPathIgnoresElementReaders() throws IOException {
        // Element readers never serve the generic collection path (issue
        // #174 MVP): lists bind element-wise through the tree exactly as
        // without a reader.
        StubReader stub = new StubReader();
        Object result = readGeneric(readerWith(stub),
                "[{\"name\":\"Alice\",\"age\":30,\"active\":true}]",
                java.util.List.class, listOfUsers());
        assertEquals(java.util.List.of(new SimpleUser("Alice", 30, true)), result);
        assertEquals(0, stub.invocations);
    }

    // ---- isDirectlyMappable verdict cache (#269) ----

    /** Annotated custom collection subclass: must stay directly mappable through the cache. */
    @JqMapped
    static class MappedCollection extends java.util.AbstractList<SimpleUser> {
        private final java.util.List<SimpleUser> delegate = java.util.List.of();
        @Override public SimpleUser get(int index) { return delegate.get(index); }
        @Override public int size() { return delegate.size(); }
    }

    @Test
    void isDirectlyMappableVerdictsAreExactAndStable() {
        // Annotated shapes stay true — including the custom-collection
        // subclass the issue calls out as an exact-semantics case.
        assertTrue(CollectionSupport.isDirectlyMappable(SimpleUser.class));
        assertTrue(CollectionSupport.isDirectlyMappable(MappedCollection.class));
        assertTrue(CollectionSupport.isDirectlyMappable(PolyFamily.class));
        assertTrue(CollectionSupport.isDirectlyMappable(KeyFamily.class));
        // Unannotated runtime classes stay false across collection/map/scalar shapes.
        assertFalse(CollectionSupport.isDirectlyMappable(java.util.ArrayList.class));
        assertFalse(CollectionSupport.isDirectlyMappable(java.util.List.of().getClass()));
        assertFalse(CollectionSupport.isDirectlyMappable(java.util.HashMap.class));
        assertFalse(CollectionSupport.isDirectlyMappable(String.class));
        assertFalse(CollectionSupport.isDirectlyMappable(int.class));
        assertFalse(CollectionSupport.isDirectlyMappable(PlainRecord.class));
        // Repeated queries return the same verdict (cache stability).
        for (int i = 0; i < 10_000; i++) {
            assertTrue(CollectionSupport.isDirectlyMappable(SimpleUser.class));
            assertFalse(CollectionSupport.isDirectlyMappable(java.util.ArrayList.class));
        }
    }

    @Test
    void collectionElementRoutingStaysExact() {
        // bindsThroughMapper keeps accepting homogeneous mappable elements,
        // JqValue elements, and string-keyed maps; declining everything else.
        assertTrue(CollectionSupport.bindsThroughMapper(listOfUsers()));
        assertTrue(CollectionSupport.bindsThroughMapper(
                new java.lang.reflect.ParameterizedType() {
                    @Override public java.lang.reflect.Type[] getActualTypeArguments() {
                        return new java.lang.reflect.Type[]{JqValue.class};
                    }
                    @Override public java.lang.reflect.Type getRawType() { return java.util.List.class; }
                    @Override public java.lang.reflect.Type getOwnerType() { return null; }
                }));
        assertTrue(CollectionSupport.bindsThroughMapper(
                new java.lang.reflect.ParameterizedType() {
                    @Override public java.lang.reflect.Type[] getActualTypeArguments() {
                        return new java.lang.reflect.Type[]{String.class, SimpleUser.class};
                    }
                    @Override public java.lang.reflect.Type getRawType() { return java.util.Map.class; }
                    @Override public java.lang.reflect.Type getOwnerType() { return null; }
                }));
        assertFalse(CollectionSupport.bindsThroughMapper(
                new java.lang.reflect.ParameterizedType() {
                    @Override public java.lang.reflect.Type[] getActualTypeArguments() {
                        return new java.lang.reflect.Type[]{PlainRecord.class};
                    }
                    @Override public java.lang.reflect.Type getRawType() { return java.util.List.class; }
                    @Override public java.lang.reflect.Type getOwnerType() { return null; }
                }));
        assertFalse(CollectionSupport.bindsThroughMapper(
                new java.lang.reflect.ParameterizedType() {
                    @Override public java.lang.reflect.Type[] getActualTypeArguments() {
                        return new java.lang.reflect.Type[]{SimpleUser.class, SimpleUser.class};
                    }
                    @Override public java.lang.reflect.Type getRawType() { return java.util.Map.class; }
                    @Override public java.lang.reflect.Type getOwnerType() { return null; }
                }));
        // End-to-end dispatch verdicts through the cached path.
        assertTrue(JqMappedMessageBodyWriter.handlesType(SimpleUser.class, SimpleUser.class));
        assertTrue(JqMappedMessageBodyWriter.handlesType(java.util.ArrayList.class, listOfUsers()));
        assertTrue(JqMappedMessageBodyReader.dispatchMode(java.util.ArrayList.class, listOfUsers())
                == JqMappedMessageBodyReader.MODE_COLLECTION);
        assertFalse(JqMappedMessageBodyWriter.handlesType(PlainRecord.class, PlainRecord.class));
    }

    @Test
    void readFrom_iso88591Body() throws IOException {
        byte[] bytes = "{\"name\":\"café\",\"age\":1,\"active\":true}"
                .getBytes(StandardCharsets.ISO_8859_1);
        @SuppressWarnings("unchecked")
        Class<Object> target = (Class<Object>) (Class<?>) SimpleUser.class;
        SimpleUser user = (SimpleUser) reader.readFrom(target,
                SimpleUser.class, null,
                new jakarta.ws.rs.core.MediaType("application", "json",
                        java.util.Map.of("charset", "ISO-8859-1")),
                null, new ByteArrayInputStream(bytes));
        assertEquals("café", user.name());
        assertEquals(1, user.age());
    }

    @Test
    void writeTo_iso88591Body() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writer.writeTo(new SimpleUser("café", 1, true), SimpleUser.class,
                SimpleUser.class, null,
                new jakarta.ws.rs.core.MediaType("application", "json",
                        java.util.Map.of("charset", "ISO-8859-1")),
                null, out);
        String json = out.toString(StandardCharsets.ISO_8859_1);
        assertTrue(json.contains("\"café\""), json);
    }

    @Test
    void writeTo_methodViewFiltersProperties() throws Exception {
        assertEquals(PublicView.class,
                ViewSupport.viewFrom(publicViewAnnotations(), writerMapper()));
        assertEquals("{\"name\":\"ann\"}",
                writerMapper().withView(PublicView.class).toJson(new Viewed("ann", "s")));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writer.writeTo(new Viewed("ann", "s"), Viewed.class, Viewed.class,
                publicViewAnnotations(), null, null, out);
        String json = out.toString(StandardCharsets.UTF_8);
        assertTrue(json.contains("\"name\":\"ann\""), json);
        assertFalse(json.contains("secret"), json);
    }

    @Test
    void readFrom_methodViewFiltersProperties() throws Exception {
        @SuppressWarnings("unchecked")
        Class<Object> target = (Class<Object>) (Class<?>) Viewed.class;
        Viewed viewed = (Viewed) reader.readFrom(target, Viewed.class,
                publicViewAnnotations(), null, null, new ByteArrayInputStream(
                        "{\"name\":\"ann\",\"secret\":\"s\"}"
                                .getBytes(StandardCharsets.UTF_8)));
        assertEquals("ann", viewed.name());
        assertNull(viewed.secret());
    }

    @Test
    void readFrom_unsupportedCharsetIsBadRequest() {
        @SuppressWarnings("unchecked")
        Class<Object> target = (Class<Object>) (Class<?>) SimpleUser.class;
        assertThrows(JqBadRequestException.class, () -> reader.readFrom(
                target, SimpleUser.class, null,
                new jakarta.ws.rs.core.MediaType("application", "json",
                        java.util.Map.of("charset", "no-such-charset")),
                null, new ByteArrayInputStream(
                        "{\"name\":\"x\",\"age\":1,\"active\":true}"
                                .getBytes(StandardCharsets.UTF_8))));
    }


    @Test
    void readFrom_malformedNonUtf8IsBadRequest() {
        @SuppressWarnings("unchecked")
        Class<Object> target = (Class<Object>) (Class<?>) SimpleUser.class;
        assertThrows(JqBadRequestException.class, () -> reader.readFrom(
                target, SimpleUser.class, null,
                new jakarta.ws.rs.core.MediaType("application", "json",
                        java.util.Map.of("charset", "UTF-16")),
                null, new ByteArrayInputStream(new byte[] { 0x00 })));
    }

}
