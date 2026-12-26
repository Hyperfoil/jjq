package io.hyperfoil.tools.jjq.quarkus.deployment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.jboss.jandex.Index;
import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.mapper.BindingSchema;
import io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException;
import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapperException;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.JsonParseException;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;

/**
 * Bytecode generation tests for direct byte-to-record readers (issue #173).
 *
 * <p>Generated readers are loaded into the test runtime package (the same
 * colocation the augmentation uses) and driven through the cursor protocol
 * exactly as #174 will: canonical inputs must construct through the
 * specialized route, everything else must fall back with today's behavior
 * intact. Differential oracle is strict parse plus the annotation-processor
 * generated mapping, so both sides share the same binding rules.
 */
class DirectReaderGenerationTest {

    @JqMapped
    record FlatOrder(String name, int age, long score, boolean active, Integer optAge) {}

    @JqMapped
    record FlatDoubles(String name, double score, Double boxed, float ratio, Float boxedRatio) {}

    @JqMapped
    record Renamed(@io.hyperfoil.tools.jjq.mapper.JqName("user_name") String userName, int age) {}

    @JqMapped
    record Required(@io.hyperfoil.tools.jjq.mapper.JqRequired String name,
            @io.hyperfoil.tools.jjq.mapper.JqRequired int age) {}

    @JqMapped
    record Watched(String name) {
        static int constructions;

        Watched {
            constructions++;
        }
    }

    @JqMapped
    record Point(int x, int y) {}

    @JqMapped
    record Nested(Point point, String label) {}

    @JqMapped
    record WithAlias(@io.hyperfoil.tools.jjq.mapper.JqAlias("n") String name) {}

    /** Self-referential record: nested readers could not be constructed. */
    record SelfRef(String name, SelfRef next) {}

    /** Sorted map declarations keep the tree path (Map<String, V> is eligible, #227). */
    record ListField(java.util.TreeMap<String, Point> xs) {}

    /** Queue construction is not expressible in a colocated reader. */
    record QueueField(java.util.Queue<Point> q) {}

    /** Multi-dimensional arrays keep the tree path (1D primitive arrays are eligible, #227). */
    record PrimitiveArray(int[][] numbers) {}

    /** @JqEnum leniency (even with defaults) keeps enums on the tree path. */
    @io.hyperfoil.tools.jjq.mapper.JqEnum
    enum Lenient { A, B }

    record WithLenientEnum(Lenient e) {}

    @JqMapped
    record WithProgram(@io.hyperfoil.tools.jjq.mapper.JqField(".a") String a) {}

    @JqMapped
    record Delegated(String value) {
        @io.hyperfoil.tools.jjq.mapper.JqCreator
        public static Delegated parse(String value) {
            return new Delegated(value);
        }
    }

    private record Hidden(String a) {}

    static class Pojo {
        public String name;
    }

    @JqMapped
    record Wide20(String s00, int i01, long l02, boolean b03, Integer s04,
            String s05, int i06, long l07, boolean b08, Long s09,
            String s10, int i11, long l12, boolean b13, Boolean s14,
            String s15, int i16, long l17, boolean b18, String s19) {}

    /** Eligible wide fixture exercising the grouped reader shape (>32 fields). */
    @JqMapped
    record Wide40(String f00, int f01, long f02, boolean f03, Integer f04,
            String f05, int f06, long f07, boolean f08, Integer f09,
            String f10, int f11, long f12, boolean f13, Integer f14,
            String f15, int f16, long f17, boolean f18, Integer f19,
            String f20, int f21, long f22, boolean f23, Integer f24,
            String f25, int f26, long f27, boolean f28, Integer f29,
            String f30, int f31, long f32, boolean f33, Integer f34,
            String f35, int f36, long f37, boolean f38, Integer f39) {}

    @JqMapped
    record Wide65(int f00, int f01, int f02, int f03, int f04, int f05, int f06, int f07,
            int f08, int f09, int f10, int f11, int f12, int f13, int f14, int f15,
            int f16, int f17, int f18, int f19, int f20, int f21, int f22, int f23,
            int f24, int f25, int f26, int f27, int f28, int f29, int f30, int f31,
            int f32, int f33, int f34, int f35, int f36, int f37, int f38, int f39,
            int f40, int f41, int f42, int f43, int f44, int f45, int f46, int f47,
            int f48, int f49, int f50, int f51, int f52, int f53, int f54, int f55,
            int f56, int f57, int f58, int f59, int f60, int f61, int f62, int f63,
            int f64) {}

    static class Endpoints {
        @POST
        public String create(FlatOrder in) {
            return "ok";
        }

        @PUT
        public String update(Renamed in) {
            return "ok";
        }

        @PATCH
        public String patch(Nested in, String extra) {
            return "ok";
        }

        @GET
        public String get() {
            return "ok";
        }

        public String helper(FlatOrder in) {
            return "ok";
        }
    }

    private final JqMapper oracle = JqMapper.create();

    private static final Map<Class<?>, DirectReader<?>> READERS = new LinkedHashMap<>();

    static DirectReader<?> loadReader(Class<?> type) throws Throwable {
        DirectReader<?> cached = READERS.get(type);
        if (cached != null) return cached;
        BindingSchema schema = JqMapper.create().bindingSchemaFor(type);
        assertTrue(schema.eligibleForDirectReader(), schema.ineligibilityReasons().toString());
        Map<String, byte[]> classes = new LinkedHashMap<>();
        JjqProcessor.generateDirectReader((name, data) -> classes.put(name, data), type, schema);
        String readerBinary = JjqProcessor.directReaderClassNameFor(type.getName());
        assertEquals(List.of(readerBinary.replace('.', '/') + ".class"), List.copyOf(classes.keySet()));
        byte[] bytes = classes.values().iterator().next();
        Class<?> readerClass = MethodhandlesLookupHolder.lookup()
                .defineClass(bytes);
        assertEquals(readerBinary, readerClass.getName());
        Object reader = readerClass.getDeclaredConstructor().newInstance();
        assertTrue(reader instanceof DirectReader);
        assertEquals(type, ((DirectReader<?>) reader).type());
        READERS.put(type, (DirectReader<?>) reader);
        return (DirectReader<?>) reader;
    }

    /** Defines generated classes in the test runtime package (production colocation). */
    static final class MethodhandlesLookupHolder {
        static java.lang.invoke.MethodHandles.Lookup lookup() throws IllegalAccessException {
            return MethodHandles.privateLookupIn(DirectReaderGenerationTest.class,
                    MethodHandles.lookup());
        }
    }

    /** Read-or-fallback driver mirroring the #174 dispatch (default mapper config). */
    record Outcome(Object value, boolean fellBack) {}

    Outcome drive(DirectReader<?> reader, String doc) {
        byte[] bytes = doc.getBytes(StandardCharsets.UTF_8);
        try {
            @SuppressWarnings("unchecked")
            Object result = ((DirectReader<Object>) reader).read(bytes, oracle);
            return new Outcome(result, false);
        } catch (DirectReadFallbackException e) {
            try {
                return new Outcome(oracle.fromJqValue(JqValues.parseStrict(bytes), reader.type()), true);
            } catch (RuntimeException ex) {
                return new Outcome(ex.getClass().getName() + ": " + ex.getMessage(), true);
            }
        }
    }

    /**
     * Curated canonical inputs must complete through the specialized route:
     * a fallback here fails the test (this is what keeps the suite from
     * silently measuring the existing path).
     */
    Object readDirect(DirectReader<?> reader, String doc) {
        Outcome outcome = drive(reader, doc);
        assertFalse(outcome.fellBack(), "specialized route fell back for " + doc);
        return outcome.value();
    }

    /**
     * Non-canonical inputs must fall back (never complete, never throw
     * anything but the fallback signal or an oracle-identical error).
     */
    Outcome assertFallback(DirectReader<?> reader, String doc) {
        Outcome outcome = drive(reader, doc);
        assertTrue(outcome.fellBack(), "specialized route completed for " + doc);
        return outcome;
    }

    Object readOrFallback(DirectReader<?> reader, String doc) {
        return drive(reader, doc).value();
    }

    @Test
    void generatedMappingOracleIsStrong() throws Throwable {
        // The annotation processor must have emitted real mappings for the
        // fixtures, or the differential oracle silently weakens to reflection.
        assertNotNull(Class.forName(
                JjqProcessor.mappingClassNameFor(FlatOrder.class.getName())));
    }

    @Test
    void flatRecordCompletesOrderedAndReordered() throws Throwable {
        DirectReader<?> reader = loadReader(FlatOrder.class);
        assertEquals(new FlatOrder("ann", 30, 100L, true, 7),
                readDirect(reader, "{\"name\":\"ann\",\"age\":30,\"score\":100,\"active\":true,\"optAge\":7}"));
        assertEquals(new FlatOrder("ann", 30, 100L, true, 7),
                readDirect(reader, "{\"optAge\":7,\"active\":true,\"score\":100,\"age\":30,\"name\":\"ann\"}"));
        assertEquals(new FlatOrder("a", 0, 0L, false, null),
                readDirect(reader, "{\"name\":\"a\"}"));
        assertEquals(new FlatOrder(null, 0, 0L, false, null),
                readDirect(reader, "{}"));
    }

    @Test
    void doubleFieldsCompleteAndMatchOracle() throws Throwable {
        DirectReader<?> reader = loadReader(FlatDoubles.class);
        assertEquals(new FlatDoubles("ann", 98.5, 1.5, 0.25f, 0.75f),
                readDirect(reader, "{\"name\":\"ann\",\"score\":98.5,\"boxed\":1.5,"
                        + "\"ratio\":0.25,\"boxedRatio\":0.75}"));
        // Integer-lexed tokens, exponent forms and negative zero bind exactly
        // like the oracle (bit-identical doubles).
        assertEquals(new FlatDoubles("a", 30.0, null, 0.0f, null),
                readDirect(reader, "{\"name\":\"a\",\"score\":30,\"ratio\":0}"));
        assertEquals(new FlatDoubles("a", 1500.0, 0.0015, -0.0f, null),
                readDirect(reader, "{\"name\":\"a\",\"score\":1.5e3,\"boxed\":1.5e-3,"
                        + "\"ratio\":-0.0}"));
        assertEquals(new FlatDoubles("a", -0.0, null, 0.5f, null),
                readDirect(reader, "{\"name\":\"a\",\"score\":-0,\"ratio\":0.5}"));
        // 16 total digits and 19-digit integers fall back; the oracle binds them.
        Outcome sixteen = assertFallback(reader,
                "{\"name\":\"a\",\"score\":1.234567890123456}");
        assertEquals(new FlatDoubles("a", 1.234567890123456, null, 0.0f, null), sixteen.value());
        Outcome nineteen = assertFallback(reader,
                "{\"name\":\"a\",\"score\":1234567890123456789}");
        assertEquals(new FlatDoubles("a", (double) 1234567890123456789L, null, 0.0f, null),
                nineteen.value());
        // String-for-number coercion and non-canonical grammar fall back.
        assertFallback(reader, "{\"name\":\"a\",\"score\":\"98.5\"}");
        assertFallback(reader, "{\"name\":\"a\",\"score\":01.5}");
        assertFallback(reader, "{\"name\":\"a\",\"score\":1.}");
    }

    @Test
    void nullsAndDefaultsMatchBinding() throws Throwable {
        DirectReader<?> reader = loadReader(FlatOrder.class);
        assertEquals(new FlatOrder(null, 5, 0L, false, null),
                readDirect(reader, "{\"name\":null,\"age\":5,\"score\":null,\"active\":null}"));
    }

    /** Wide eligible fixture takes the grouped shape and matches the oracle. */
    static String wide40Doc(boolean reversed, boolean partial) {
        StringBuilder sb = new StringBuilder("{");
        java.util.List<Integer> order = new java.util.ArrayList<>();
        for (int i = 0; i < 40; i++) order.add(i);
        if (reversed) java.util.Collections.reverse(order);
        if (partial) order.subList(3, order.size()).clear();
        boolean first = true;
        for (int i : order) {
            if (!first) sb.append(",");
            first = false;
            sb.append("\"f").append(String.format("%02d", i)).append("\":");
            sb.append(switch (i % 5) {
                case 0 -> "\"v" + i + "\"";
                case 1 -> Integer.toString(i);
                case 2 -> Long.toString(i * 1000L);
                case 3 -> (i % 2 == 0) ? "true" : "false";
                default -> Integer.toString(i);
            });
        }
        return sb.append("}").toString();
    }

    @Test
    void wideReaderSplitsIntoHelpers() throws Throwable {
        BindingSchema schema = JqMapper.create().bindingSchemaFor(Wide40.class);
        assertTrue(schema.eligibleForDirectReader(), schema.ineligibilityReasons().toString());
        Map<String, byte[]> classes = new LinkedHashMap<>();
        JjqProcessor.generateDirectReader((name, data) -> classes.put(name, data),
                Wide40.class, schema);
        String pool = new String(classes.values().iterator().next(), StandardCharsets.ISO_8859_1);
        assertTrue(pool.contains("readF0"), "wide reader should split field helpers");
        assertTrue(pool.contains("readF39"), "wide reader should split field helpers");
        // Wide key sets dispatch through the cursor's slot table.
        assertTrue(pool.contains("fieldIndexTable"), "wide reader should use the table dispatch");
        assertTrue(pool.contains("buildKeySlots"), "wide reader should build the slot table");
        // (issue #274) grouped helpers receive the dispatch site's hoisted
        // peek: the ValueKind parameter pins the colon/peek hoist against
        // regressions (a per-helper re-emission would drop the parameter).
        DirectReader<?> wide = loadReader(Wide40.class);
        assertNotNull(wide.getClass().getDeclaredMethod("readF0",
                JqValues.JqCursor.class, JqValues.JqCursor.ValueKind.class),
                "readF0 must take (JqCursor, ValueKind) — the hoisted peek");
        // Small readers keep the single-method shape AND the linear
        // dispatch (emission stays byte-identical below the threshold).
        BindingSchema small = JqMapper.create().bindingSchemaFor(FlatOrder.class);
        Map<String, byte[]> smallClasses = new LinkedHashMap<>();
        JjqProcessor.generateDirectReader((name, data) -> smallClasses.put(name, data),
                FlatOrder.class, small);
        String smallPool = new String(smallClasses.values().iterator().next(),
                StandardCharsets.ISO_8859_1);
        assertFalse(smallPool.contains("readF0"), "small readers must stay single-method");
        assertFalse(smallPool.contains("fieldIndexTable"), "small readers keep the linear dispatch");
        assertFalse(smallPool.contains("buildKeySlots"), "small readers build no slot table");
    }

    @Test
    void wideReaderCompletesLikeOracle() throws Throwable {
        DirectReader<?> reader = loadReader(Wide40.class);
        for (String doc : List.of(wide40Doc(false, false), wide40Doc(true, false),
                wide40Doc(false, true))) {
            Object expected = oracle.fromJqValue(
                    JqValues.parseStrict(doc.getBytes(StandardCharsets.UTF_8)), Wide40.class);
            assertEquals(expected, readDirect(reader, doc));
        }
        String withUnknown = wide40Doc(false, false).replace("}", ",\"zz\":1}");
        Object expectedUnknown = oracle.fromJqValue(
                JqValues.parseStrict(withUnknown.getBytes(StandardCharsets.UTF_8)), Wide40.class);
        assertEquals(expectedUnknown, readDirect(reader, withUnknown));
        assertFallback(reader, wide40Doc(false, false).replace("}", ",\"zz\":1,\"zz\":2}"));
        assertFallback(reader, "{\"f00\":\"a\",\"f00\":\"b\"}");
    }

    @Test
    void renamesBindByWireName() throws Throwable {
        DirectReader<?> reader = loadReader(Renamed.class);
        assertEquals(new Renamed("ann", 3),
                readDirect(reader, "{\"user_name\":\"ann\",\"age\":3}"));
        // The Java name alone is an unknown key: ignored directly by the default
        // mapper, leaving the renamed field at its default value.
        assertEquals(new Renamed(null, 3),
                readDirect(reader, "{\"userName\":\"ann\",\"age\":3}"));
    }

    @Test
    void requiredReportsFirstMissingExactly() throws Throwable {
        DirectReader<?> reader = loadReader(Required.class);
        assertEquals(new Required("a", 1), readDirect(reader, "{\"name\":\"a\",\"age\":1}"));
        // The reader reports with the reflection naming convention
        // (Class.getSimpleName); top-level DTOs agree under every convention.
        JqMapperException e = assertThrows(JqMapperException.class,
                () -> readDirect(reader, "{\"age\":1}"));
        assertEquals("Missing required field \"name\" for Required at '$.name'", e.getMessage());
        assertEquals(List.of("name"), e.pathSegments());
    }

    @Test
    void syntaxErrorsWinOverBindingErrors() throws Throwable {
        DirectReader<?> reader = loadReader(Required.class);
        // Missing required field plus trailing garbage: the reader must fall
        // back (never report the binding error), and the existing path
        // reports the syntax error first — exactly as without the reader.
        Object oracleError;
        try {
            oracle.fromJqValue(JqValues.parseStrict(bytes("{} trailing")), Required.class);
            oracleError = null;
        } catch (RuntimeException ex) {
            oracleError = ex.getClass().getName() + ": " + ex.getMessage();
        }
        assertNotNull(oracleError);
        Outcome outcome = assertFallback(reader, "{} trailing");
        assertEquals(oracleError, outcome.value());
    }

    static byte[] bytes(String doc) {
        return doc.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void constructorNeverRunsBeforeValidation() throws Throwable {
        DirectReader<?> reader = loadReader(Watched.class);
        Watched.constructions = 0;
        Object first = readOrFallback(reader, "{\"name\":\"a\"}");
        assertEquals(1, Watched.constructions);
        assertEquals("a", ((Watched) first).name());
        Watched.constructions = 0;
        // Coercion fallback: the constructor must not run before the retry.
        Object second = readOrFallback(reader, "{\"name\":42}");
        assertEquals(1, Watched.constructions);
        assertEquals("42", ((Watched) second).name());
        Watched.constructions = 0;
        Outcome malformed = assertFallback(reader, "{\"name\":");
        assertEquals(0, Watched.constructions);
        assertTrue(((String) malformed.value()).startsWith(
                JsonParseException.class.getName()), (String) malformed.value());
    }

    @Test
    void canonicalValuesCompleteThroughTheSpecializedRoute() throws Throwable {
        DirectReader<?> reader = loadReader(FlatOrder.class);
        assertEquals(new FlatOrder("\u00e9\ud83d\ude00", -1, -9223372036854775808L, true, null),
                readDirect(reader,
                        "{\"name\":\"\\u00e9\\ud83d\\ude00\",\"age\":-1,\"score\":-9223372036854775808,\"active\":true}"));
        assertEquals(new FlatOrder("a", 2147483647, 9223372036854775807L, false, null),
                readDirect(reader,
                        "{\"name\":\"a\",\"age\":2147483647,\"score\":9223372036854775807,\"active\":false}"));
        assertEquals(new FlatOrder("a", 1, 2L, false, null),
                readDirect(reader, "{\"name\":\"a\",\"age\":1,\"score\":2}"));
    }

    @Test
    void coercionsAndUnknownsFallBackWithIdenticalOutcomes() throws Throwable {
        DirectReader<?> reader = loadReader(FlatOrder.class);
        // Each entry: the reader must fall back, and the fallback outcome
        // must equal the oracle outcome (strict parse plus the generated
        // mapping), whether that is a bound value or an error rendering.
        String[] docs = {
            "{\"name\":42,\"age\":1,\"score\":2,\"active\":false}",
            "{\"name\":\"a\",\"age\":\"42\",\"score\":2,\"active\":false}",
            "{\"name\":\"a\",\"age\":1,\"score\":2,\"active\":1}",
            "{\"name\":\"a\",\"age\":1.5,\"score\":2,\"active\":false}",
            "{\"name\":\"a\",\"age\":1,\"score\":2,\"active\":false,\"extra\":1,\"extra\":2}",
            "{\"name\":\"a\",\"age\":[1],\"score\":2,\"active\":false}",
            "{\"name\":\"a\",\"age\":{\"n\":1},\"score\":2,\"active\":false}",
            "{\"name\":\"a\",\"age\":1,\"score\":2,\"active\":false,\"age\":3}",
            "{\"name\":\"a\",\"age\":2147483648,\"score\":2,\"active\":false}",
            "{\"name\":\"a\",\"age\":1,\"score\":9223372036854775808,\"active\":false}",
            "{\"name\":\"a\",\"age\":007,\"score\":2,\"active\":false}",
            "{\"name\":\"a\",\"age\":1,\"score\":2,\"active\":tru}",
            "{\"name\":\"a\" \"age\":1}",
            "{\"name\":\"a\",}",
            "{,\"name\":\"a\"}",
            "{\"name\":\"a\"} trailing",
            "{\"n\\u0061me\":\"a\"}",
            "[]",
            "{\"name\":\"unterminated}",
        };
        for (String doc : docs) {
            Object expected;
            try {
                expected = oracle.fromJqValue(JqValues.parseStrict(bytes(doc)), FlatOrder.class);
            } catch (RuntimeException e) {
                expected = e.getClass().getName() + ": " + e.getMessage();
            }
            Outcome outcome = assertFallback(reader, doc);
            assertEquals(expected, outcome.value(), "fallback outcome mismatch for " + doc);
        }
    }

    @Test
    void strictUnknownPolicyFallsBackIdentically() throws Throwable {
        JqMapper strict = JqMapper.builder().failOnUnknownProperties(true).build();
        BindingSchema schema = strict.bindingSchemaFor(FlatOrder.class);
        assertTrue(schema.eligibleForDirectReader());
        DirectReader<?> reader = loadReader(FlatOrder.class);
        // Under default IGNORE_UNKNOWN, unknown fields (including nested objects/arrays) skip directly.
        assertEquals(new FlatOrder("a", 1, 2L, false, null),
                readDirect(reader, "{\"name\":\"a\",\"bogus\":{\"x\":[1,true,null,\"s\"]},\"age\":1,\"score\":2,\"active\":false}"));
        // Under FAIL_ON_UNKNOWN, the reader falls back so the strict mapper reports the unknown key.
        assertThrows(DirectReadFallbackException.class,
                () -> reader.read(bytes("{\"name\":\"a\",\"bogus\":1}"), strict));
        JqMapperException e = assertThrows(JqMapperException.class, () -> strict.fromJqValue(
                JqValues.parseStrict(bytes("{\"name\":\"a\",\"bogus\":1}")), FlatOrder.class));
        assertTrue(e.getMessage().contains("\"bogus\""), e.getMessage());
    }

    @Test
    void unsupportedShapesKeepTheExistingPath() {
        // Nested eligible records and aliased fields ARE eligible now
        // (DirectReaderNestedTest / DirectReaderAliasTest); these are the
        // shapes that still keep the reflective path.
        assertSkip(SelfRef.class, "recurses");
        assertSkip(ListField.class, "nested kind MAP");
        assertSkip(QueueField.class, "unsupported collection declaration");
        assertSkip(PrimitiveArray.class, "unsupported collection declaration");
        assertSkip(WithLenientEnum.class, "nested kind ENUM");
        assertSkip(WithProgram.class, "@JqField");
        assertSkip(Delegated.class, "creator");
        assertSkip(DirectReaderPojoTest.PrivateCtorPojo.class, "no-arg");
        assertSkip(DirectReaderPojoTest.ReadOnlyPojo.class, "no package-visible setter");
        assertSkip(Hidden.class, "private");
        assertSkip(Wide65.class, "64");
    }

    static void assertSkip(Class<?> type, String fragment) {
        BindingSchema schema = JqMapper.create().bindingSchemaFor(type);
        Map<String, byte[]> classes = new LinkedHashMap<>();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JjqProcessor.generateDirectReader((name, data) -> classes.put(name, data),
                        type, schema),
                type.getSimpleName());
        assertTrue(e.getMessage().contains(fragment),
                type.getSimpleName() + ": " + e.getMessage());
        assertTrue(classes.isEmpty(), type.getSimpleName());
    }

    @Test
    void requestBodyDiscoveryFindsMutatingParams() throws Exception {
        var index = Index.of(Endpoints.class);
        var mapped = java.util.Set.of(FlatOrder.class.getName(), Renamed.class.getName(),
                Nested.class.getName());
        var found = JjqProcessor.requestClassNames(index, mapped).bodies();
        assertEquals(java.util.Set.of(FlatOrder.class.getName(), Renamed.class.getName(),
                Nested.class.getName()), found);
    }

    @Test
    void generatedReaderUsesNoReflection() throws Throwable {
        // FlatOrder covers the value readers; Required covers the
        // required-field failure construction.
        for (Class<?> type : List.of(FlatOrder.class, Required.class)) {
            BindingSchema schema = JqMapper.create().bindingSchemaFor(type);
            Map<String, byte[]> classes = new LinkedHashMap<>();
            JjqProcessor.generateDirectReader((name, data) -> classes.put(name, data),
                    type, schema);
            String pool = new String(classes.values().iterator().next(), StandardCharsets.ISO_8859_1);
            for (String expected : List.of(
                    "DirectReader", "JqCursor", "strictCursor", "fieldIndexHashed",
                    "keyHashes", "DirectReadFallbackException", "readString", "readInt")) {
                assertTrue(pool.contains(expected),
                        type.getSimpleName() + ": emitted class should reference " + expected);
            }
            if (type == FlatOrder.class) {
                String flatPool = new String(classes.values().iterator().next(),
                        StandardCharsets.ISO_8859_1);
                assertTrue(flatPool.contains("readLong"), "long fields need readLong");
                assertTrue(flatPool.contains("readBoolean"), "boolean fields need readBoolean");
            }
            for (String banned : List.of(
                    "forName",
                    "getDeclaredConstructor",
                    "newInstance",
                    "getAnnotation",
                    "MethodHandle",
                    "invokeWithArguments")) {
                assertFalse(pool.contains(banned),
                        type.getSimpleName() + ": emitted class must not reference " + banned);
            }
        }
        assertRequiredMessage();
    }

    static void assertRequiredMessage() {
        BindingSchema schema = JqMapper.create().bindingSchemaFor(Required.class);
        Map<String, byte[]> classes = new LinkedHashMap<>();
        JjqProcessor.generateDirectReader((name, data) -> classes.put(name, data),
                Required.class, schema);
        String pool = new String(classes.values().iterator().next(), StandardCharsets.ISO_8859_1);
        assertTrue(pool.contains("Missing required field"), "required check must be emitted");
    }

    @Test
    void generatedSizesStayBounded() throws Throwable {
        assertBounded(FlatOrder.class, 6 * 1024);
        assertBounded(Wide20.class, 16 * 1024);
    }

    static void assertBounded(Class<?> type, int max) throws Throwable {
        BindingSchema schema = JqMapper.create().bindingSchemaFor(type);
        assertTrue(schema.eligibleForDirectReader(), type.getSimpleName());
        Map<String, byte[]> classes = new LinkedHashMap<>();
        JjqProcessor.generateDirectReader((name, data) -> classes.put(name, data), type, schema);
        int size = classes.values().iterator().next().length;
        assertTrue(size < max, type.getSimpleName() + " reader is " + size + " bytes (limit " + max + ")");
    }

    /** Inert domain annotation: binding must never interpret or enforce it. */
    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    @java.lang.annotation.Target({java.lang.annotation.ElementType.RECORD_COMPONENT,
            java.lang.annotation.ElementType.FIELD})
    @interface WireNote {
        String value();
    }

    @JqMapped
    record Annotated(@WireNote("n") String name, @WireNote("a") int age) {}

    @Test
    void unknownAnnotationsStayInvisible() throws Throwable {
        DirectReader<?> reader = loadReader(Annotated.class);
        assertEquals(new Annotated("a", 1), readDirect(reader, "{\"name\":\"a\",\"age\":1}"));
        Outcome fallback = assertFallback(reader, "{\"name\":42,\"age\":1}");
        assertEquals(new Annotated("42", 1), fallback.value());
    }

    /** Uniform error rendering for outcome comparison. */
    static String formatError(RuntimeException e) {
        return e.getClass().getName() + ": " + e.getMessage();
    }

    /** Oracle outcome captured single-threaded for the concurrency corpus. */
    record Pinned(boolean completed, Object value, String thrown) {}

    /**
     * Raw reader outcome with uniformly formatted errors (no assertions):
     * completion carries the value, fallback replays the oracle outcome,
     * and only {@code IllegalArgumentException} may escape the reader
     * itself (its shared strict sites). Fully deterministic per document.
     */
    Pinned capture(DirectReader<?> reader, byte[] doc) {
        try {
            @SuppressWarnings("unchecked")
            Object result = ((DirectReader<Object>) reader).read(doc, oracle);
            return new Pinned(true, result, null);
        } catch (DirectReadFallbackException e) {
            try {
                Object result = oracle.fromJqValue(JqValues.parseStrict(doc), reader.type());
                return new Pinned(false, result, null);
            } catch (RuntimeException ex) {
                return new Pinned(false, null, formatError(ex));
            }
        } catch (IllegalArgumentException e) {
            return new Pinned(false, null, formatError(e));
        } catch (RuntimeException e) {
            throw new AssertionError("reader escaped the error contract", e);
        }
    }

    @Test
    void sharedReaderSurvivesConcurrentRequests() throws Throwable {
        DirectReader<?> reader = loadReader(FlatOrder.class);
        String[] corpus = {
            "{\"name\":\"ann\",\"age\":30,\"score\":100,\"active\":true,\"optAge\":7}",
            "{\"optAge\":7,\"active\":true,\"score\":100,\"age\":30,\"name\":\"ann\"}",
            "{\"name\":\"a\"}",
            "{}",
            "{\"name\":null,\"age\":5,\"score\":null,\"active\":null}",
            "{\"name\":42,\"age\":1,\"score\":2,\"active\":false}",
            "{\"name\":\"a\",\"age\":1,\"score\":2,\"active\":false,\"extra\":1}",
            "{\"name\":\"a\",\"age\":1,\"score\":2,\"active\":false,\"age\":3}",
            "{\"name\":\"a\",\"age\":1,\"score\":2,\"active\":tru}",
            "{\"name\":\"a\"} trailing",
            "{\"n\\u0061me\":\"a\"}",
        };
        List<Pinned> expected = new ArrayList<>();
        for (String doc : corpus) {
            expected.add(capture(reader, doc.getBytes(StandardCharsets.UTF_8)));
        }
        int threads = 8;
        int rounds = 400;
        var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    for (int r = 0; r < rounds; r++) {
                        for (int i = 0; i < corpus.length; i++) {
                            Pinned want = expected.get(i);
                            Pinned got = capture(reader, corpus[i].getBytes(StandardCharsets.UTF_8));
                            assertEquals(want, got, "divergence for " + corpus[i]);
                        }
                    }
                    return null;
                }));
            }
            for (var future : futures) future.get(120, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    static byte[] mutate(byte[] base, byte[] alphabet, java.util.Random rng) {
        int op = rng.nextInt(5);
        return switch (op) {
            case 0 -> {
                if (base.length == 0) yield base;
                byte[] doc = base.clone();
                doc[rng.nextInt(doc.length)] = (byte) rng.nextInt(256);
                yield doc;
            }
            case 1 -> {
                int cut = rng.nextInt(base.length + 1);
                byte[] doc = new byte[cut];
                System.arraycopy(base, 0, doc, 0, cut);
                yield doc;
            }
            case 2 -> {
                if (base.length == 0) yield base;
                int at = rng.nextInt(base.length);
                int len = Math.min(rng.nextInt(4), base.length - at);
                byte[] doc = new byte[base.length - len];
                System.arraycopy(base, 0, doc, 0, at);
                System.arraycopy(base, at + len, doc, at, base.length - at - len);
                yield doc;
            }
            case 3 -> {
                int at = rng.nextInt(base.length + 1);
                int len = 1 + rng.nextInt(3);
                byte[] doc = new byte[base.length + len];
                System.arraycopy(base, 0, doc, 0, at);
                for (int j = 0; j < len; j++) doc[at + j] = alphabet[rng.nextInt(alphabet.length)];
                System.arraycopy(base, at, doc, at + len, base.length - at);
                yield doc;
            }
            default -> {
                if (base.length == 0) yield base;
                int at = rng.nextInt(base.length);
                int len = Math.min(1 + rng.nextInt(4), base.length - at);
                byte[] doc = new byte[base.length + len];
                System.arraycopy(base, 0, doc, 0, at + len);
                System.arraycopy(base, at, doc, at, len);
                System.arraycopy(base, at + len, doc, at + len, base.length - at - len);
                yield doc;
            }
        };
    }

    @Test
    void fuzzKeepsReaderOracleAgreement() throws Throwable {
        DirectReader<?> reader = loadReader(FlatOrder.class);
        String[] seeds = {
            "{\"name\":\"ann\",\"age\":30,\"score\":-100,\"active\":true,\"optAge\":null}",
            "{\"name\":\"\\u00e9\\ud83d\\ude00\",\"optAge\":7}",
        };
        byte[] alphabet = "{}[]\",: \t\n0123456789.eE+-truefalsn\"\\u".getBytes(StandardCharsets.US_ASCII);
        java.util.Random rng = new java.util.Random(0x175);
        for (String seed : seeds) {
            byte[] base = seed.getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i < 1500; i++) {
                byte[] doc = mutate(base, alphabet, rng);
                // Independent oracle outcome through the canonical path.
                boolean oracleOk = true;
                Object oracleValue = null;
                String oracleError = null;
                try {
                    oracleValue = oracle.fromJqValue(JqValues.parseStrict(doc), FlatOrder.class);
                } catch (RuntimeException e) {
                    oracleOk = false;
                    oracleError = formatError(e);
                }
                Pinned got = capture(reader, doc);
                if (got.completed()) {
                    assertTrue(oracleOk, "completed but oracle threw <" + oracleError + ">");
                    assertEquals(oracleValue, got.value());
                } else if (got.thrown() != null) {
                    assertFalse(oracleOk, "threw but oracle succeeded");
                    assertEquals(oracleError, got.thrown());
                } else {
                    // Fallback replays the oracle outcome by construction.
                    assertTrue(oracleOk, "fallback value without oracle success");
                    assertEquals(oracleValue, got.value());
                }
            }
        }
    }

    static int rejectingCalls;

    @JqMapped
    public record Rejecting(int x) {
        public Rejecting {
            rejectingCalls++;
            throw new IllegalStateException("rejected");
        }
    }

    @Test
    void constructorFailureWrapsInJqMapperExceptionWithoutRetrying() throws Throwable {
        // Issue #260: Quarkus build-time DirectReader must wrap constructor
        // failures in JqMapperException (never leaking raw IllegalStateException
        // and never triggering fallback retry).
        @SuppressWarnings("unchecked")
        DirectReader<Rejecting> reader = (DirectReader<Rejecting>) loadReader(Rejecting.class);
        JqMapper withReader = JqMapper.builder().registerDirectReader(reader).build();
        byte[] doc = bytes("{\"x\":1}");

        rejectingCalls = 0;
        JqMapperException directEx = assertThrows(JqMapperException.class,
                () -> reader.read(doc, withReader));
        assertEquals(IllegalStateException.class, directEx.getCause().getClass());
        assertEquals("rejected", directEx.getCause().getMessage());
        assertEquals(1, rejectingCalls);

        rejectingCalls = 0;
        JqMapperException strictEx = assertThrows(JqMapperException.class,
                () -> withReader.fromJsonStrict(doc, Rejecting.class));
        assertEquals(IllegalStateException.class, strictEx.getCause().getClass());
        assertEquals(1, rejectingCalls);

        rejectingCalls = 0;
        JqMapperException lenientEx = assertThrows(JqMapperException.class,
                () -> withReader.fromJson(doc, Rejecting.class));
        assertEquals(IllegalStateException.class, lenientEx.getCause().getClass());
        assertEquals(1, rejectingCalls);
    }
}
