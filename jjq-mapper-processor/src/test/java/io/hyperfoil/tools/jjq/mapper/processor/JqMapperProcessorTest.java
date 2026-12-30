package io.hyperfoil.tools.jjq.mapper.processor;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapperException;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.ShapeMismatchException;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.JqValue;
import org.junit.jupiter.api.Test;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class JqMapperProcessorTest {

    @Test
    void generatedDefaultOutputKeepsOuterJsonDuringReentrantGetter() throws Exception {
        String source = """
                package test;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqMapper;
                @JqMapped
                public record DefaultReentrantMessage(String text) {
                    public String text() {
                        JqMapper.create().toJson(new Inner("nested"));
                        return text;
                    }
                    public record Inner(String value) {}
                }
                """;
        Class<?> type = compileAndLoad("test.DefaultReentrantMessage", source);
        Object value = type.getDeclaredConstructor(String.class).newInstance("outer");
        JqMapper mapper = JqMapper.create();
        assertEquals("{\"text\":\"outer\"}", mapper.toJson(value));
    }

    @Test
    void generatedPojoDefaultKeepsOuterJsonDuringReentrantGetter() throws Exception {
        String source = """
                package test;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqMapper;
                @JqMapped
                public class DefaultReentrantBean {
                    private String text;
                    public DefaultReentrantBean() {}
                    public String getText() {
                        JqMapper.create().toJson(new Inner("nested"));
                        return text;
                    }
                    public void setText(String text) { this.text = text; }
                    public record Inner(String value) {}
                }
                """;
        Class<?> type = compileAndLoad("test.DefaultReentrantBean", source);
        Object value = type.getDeclaredConstructor().newInstance();
        type.getMethod("setText", String.class).invoke(value, "outer");
        assertEquals("{\"text\":\"outer\"}", JqMapper.create().toJson(value));
    }

    @Test
    void generatedTreeValuesRetainLegacyWriters() throws Exception {
        String source = """
                package test;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqAnyGetter;
                import io.hyperfoil.tools.jjq.value.JqValue;
                import java.math.BigDecimal;
                public class TreeModels {
                    @JqMapped public record TreeRecord(JqValue value) {}
                    @JqMapped public record DecimalRecord(BigDecimal value) {}
                    public record UnmappedChild(String name) {}
                    @JqMapped public record LegacyContainer(UnmappedChild value) {}
                    @JqMapped public record ExtrasRecord(String name) {
                        @JqAnyGetter public java.util.Map<String, JqValue> extras() {
                            return java.util.Map.of("score", io.hyperfoil.tools.jjq.value.JqNumber.of(1.25));
                        }
                    }
                    @JqMapped public static class TreeBean {
                        private JqValue value;
                        public TreeBean() {}
                        public JqValue getValue() { return value; }
                        public void setValue(JqValue value) { this.value = value; }
                    }
                    @JqMapped public static class LegacyBean {
                        private UnmappedChild value;
                        public LegacyBean() {}
                        public UnmappedChild getValue() { return value; }
                        public void setValue(UnmappedChild value) { this.value = value; }
                    }
                }
                """;
        Class<?> models = compileAndLoad("test.TreeModels", source);
        ClassLoader loader = models.getClassLoader();
        JqValue tree = JqValues.parse("[1.25,-0,1e30]");
        Class<?> record = Class.forName("test.TreeModels$TreeRecord", true, loader);
        Class<?> decimal = Class.forName("test.TreeModels$DecimalRecord", true, loader);
        Class<?> bean = Class.forName("test.TreeModels$TreeBean", true, loader);
        Class<?> extras = Class.forName("test.TreeModels$ExtrasRecord", true, loader);
        Class<?> child = Class.forName("test.TreeModels$UnmappedChild", true, loader);
        Object childValue = child.getDeclaredConstructor(String.class).newInstance("leaf");
        Class<?> legacyContainer = Class.forName("test.TreeModels$LegacyContainer", true, loader);
        Class<?> legacyBean = Class.forName("test.TreeModels$LegacyBean", true, loader);
        Object legacyBeanValue = legacyBean.getDeclaredConstructor().newInstance();
        legacyBean.getMethod("setValue", child).invoke(legacyBeanValue, childValue);
        Object beanValue = bean.getDeclaredConstructor().newInstance();
        bean.getMethod("setValue", JqValue.class).invoke(beanValue, tree);
        Object[] bufferedValues = {record.getDeclaredConstructor(JqValue.class).newInstance(tree),
                decimal.getDeclaredConstructor(java.math.BigDecimal.class)
                        .newInstance(new java.math.BigDecimal("12345678901234567890.12500")), beanValue};
        Object[] legacyValues = {extras.getDeclaredConstructor(String.class).newInstance("extra"),
                legacyContainer.getDeclaredConstructor(child).newInstance(childValue), legacyBeanValue};
        JqMapper mapper = JqMapper.create();
        for (Object value : bufferedValues) {
            Class<?> type = value.getClass();
            Class<?> mapping = Class.forName(type.getName().replace('$', '_') + "_JqMapping", true, loader);
            mapping.getDeclaredMethod("appendJson", type,
                    io.hyperfoil.tools.jjq.value.CharOutput.class, JqMapper.class);
            StringBuilder reference = new StringBuilder();
            mapper.appendJson(value, reference);
            assertEquals(reference.toString(), mapper.toJson(value));
            var sw = new java.io.StringWriter();
            mapper.writeJson(value, sw);
            assertEquals(reference.toString(), sw.toString());
        }
        for (Object value : legacyValues) {
            Class<?> type = value.getClass();
            Class<?> mapping = Class.forName(type.getName().replace('$', '_') + "_JqMapping", true, loader);
            assertThrows(NoSuchMethodException.class, () -> mapping.getDeclaredMethod("appendJson", type,
                    io.hyperfoil.tools.jjq.value.CharOutput.class, JqMapper.class), type.getName());
            StringBuilder reference = new StringBuilder();
            mapper.appendJson(value, reference);
            assertEquals(reference.toString(), mapper.toJson(value));
            var sw = new java.io.StringWriter();
            mapper.writeJson(value, sw);
            assertEquals(reference.toString(), sw.toString());
        }
    }

    @Test
    void generatedBufferedOutputKeepsOuterJsonDuringReentrantGetter() throws Exception {
        String source = """
                package test;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqMapper;
                @JqMapped
                public record ReentrantMessage(String text) {
                    public String text() {
                        JqMapper.create().toJson(new Inner("nested"));
                        return text;
                    }
                    public record Inner(String value) {}
                }
                """;
        Class<?> type = compileAndLoad("test.ReentrantMessage", source);
        Object value = type.getDeclaredConstructor(String.class).newInstance("outer");
        JqMapper mapper = JqMapper.create();
        String retained = mapper.toJson(value);
        assertEquals("{\"text\":\"outer\"}", retained);
        assertEquals(retained, mapper.toJson(value));
        var sw = new java.io.StringWriter();
        mapper.writeJson(value, sw);
        assertEquals("{\"text\":\"outer\"}", sw.toString());
    }

    @Test
    void generatedBufferedOutputHasItsOwnEmitterAndMatchesExistingOutput() throws Exception {
        String source = """
                package test;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                @JqMapped
                public record BufferedMessage(String text, int code, double score) {}
                """;
        Class<?> type = compileAndLoad("test.BufferedMessage", source);
        Class<?> mapping = Class.forName("test.BufferedMessage_JqMapping", true, type.getClassLoader());
        // getDeclaredMethod rejects a silent inherited tree fallback.
        mapping.getDeclaredMethod("appendJson", type,
                io.hyperfoil.tools.jjq.value.CharOutput.class, JqMapper.class);
        JqMapper mapper = JqMapper.create();
        var constructor = type.getDeclaredConstructor(String.class, int.class, double.class);
        for (String text : new String[]{null, "clean", "\"\\\n\u0000\u00E9\u4E2D\uD83D\uDE00",
                "x".repeat(8191) + "\uD83D\uDE00\"", "x".repeat(8192) + "\\"}) {
            Object value = constructor.newInstance(text, -42, -0.0);
            StringBuilder reference = new StringBuilder();
            mapper.appendJson(value, reference);
            assertEquals(reference.toString(), mapper.toJson(value));
            java.io.StringWriter writer = new java.io.StringWriter();
            mapper.writeJson(value, writer);
            assertEquals(reference.toString(), writer.toString());
        }
    }

    /**
     * Compile a record source with the processor, load the generated mapping,
     * and verify it works end-to-end.
     */
    @Test
    void generatesMapping_simpleRecord() throws Exception {
        String source = """
                package test;
                
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                
                @JqMapped
                public record SimpleUser(String name, int age, boolean active) {}
                """;

        Class<?> recordClass = compileAndLoad("test.SimpleUser", source);
        Class<?> mappingClass = Class.forName("test.SimpleUser_JqMapping", true, recordClass.getClassLoader());

        assertNotNull(mappingClass);
        assertTrue(io.hyperfoil.tools.jjq.mapper.GeneratedMapping.class.isAssignableFrom(mappingClass));
    }

    @Test
    void generatedMapping_deserializes() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record Person(String name, int age) {}
                """;

        Class<?> recordClass = compileAndLoad("test.Person", source);

        // Use JqMapper which should discover the generated mapping
        JqMapper mapper = JqMapper.create();
        JqValue json = JqValues.parse("{\"name\":\"Alice\",\"age\":30}");

        Object result = mapper.fromJqValue(json, recordClass);
        assertNotNull(result);

        // Verify field values via reflection (since we can't cast to a compile-time type)
        var nameMethod = recordClass.getMethod("name");
        var ageMethod = recordClass.getMethod("age");
        assertEquals("Alice", nameMethod.invoke(result));
        assertEquals(30, ageMethod.invoke(result));
    }

    // ---- Type-use annotations must not leak into generated code ----

    @Test
    void typeUseAnnotations_doNotLeakIntoGeneratedCode() throws Exception {
        // Mirrors bean-validation-annotated domain records (e.g. h5m's
        // @Pattern(regexp=...) name): TypeMirror.toString() carries the
        // annotations, which is invalid Java where the generator emits
        // declared types, casts, and .class literals.
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.lang.annotation.*;
                import java.util.List;

                @Target(ElementType.TYPE_USE)
                @Retention(RetentionPolicy.RUNTIME)
                @interface Pattern {
                    String regexp();
                    String message() default "";
                }

                @Target(ElementType.TYPE_USE)
                @Retention(RetentionPolicy.RUNTIME)
                @interface NotEmpty {
                }

                @JqMapped
                public record ValidatedFolder(
                        @Pattern(regexp = "^(?![hH]5[mM]\\\\.).*$", message = "reserved") String name,
                        List<@NotEmpty String> labels,
                        Long count,
                        int age) {}
                """;

        Class<?> recordClass = compileAndLoad("test.ValidatedFolder", source);
        JqMapper mapper = JqMapper.create();
        Object result = mapper.fromJqValue(
                JqValues.parse("{\"name\":\"x\",\"labels\":[\"a\"],\"count\":3,\"age\":4}"), recordClass);
        assertEquals("x", recordClass.getMethod("name").invoke(result));
        assertEquals(List.of("a"), recordClass.getMethod("labels").invoke(result));
        assertEquals(3L, recordClass.getMethod("count").invoke(result));
        assertEquals(4, recordClass.getMethod("age").invoke(result));

        // Boxed absence binds null on the generated path too; primitives keep zero.
        Object sparse = mapper.fromJqValue(JqValues.parse("{\"name\":\"x\"}"), recordClass);
        assertNull(recordClass.getMethod("count").invoke(sparse));
        assertEquals(0, recordClass.getMethod("age").invoke(sparse));
    }

    @Test
    void typeUseAnnotations_onCreatorParamsBind() throws Exception {
        // Property-based creators read parameter types for extraction: an
        // annotated parameter must resolve like its plain type.
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqCreator;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqName;
                import java.lang.annotation.*;

                @Target(ElementType.TYPE_USE)
                @Retention(RetentionPolicy.RUNTIME)
                @interface NotEmpty {
                }

                @JqMapped
                public record VUser(@NotEmpty String name, int age) {
                    @JqCreator
                    public static VUser create(@NotEmpty @JqName("user_name") String name,
                                               @JqName("age") int age) {
                        return new VUser(name, age);
                    }
                }
                """;

        Class<?> recordClass = compileAndLoad("test.VUser", source);
        JqMapper mapper = JqMapper.create();
        Object u = mapper.fromJqValue(
                JqValues.parse("{\"user_name\":\"Ann\",\"age\":3}"), recordClass);
        assertEquals("Ann", recordClass.getMethod("name").invoke(u));
        assertEquals(3, recordClass.getMethod("age").invoke(u));
    }

    @Test
    void typeUseAnnotations_onAnySetterParamsBind() throws Exception {
        // Any-setter recognition compares parameter types: annotated
        // parameters must still match (String, JqValue|Object).
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqAnySetter;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.value.JqValue;
                import java.lang.annotation.*;
                import java.util.Map;
                import java.util.LinkedHashMap;

                @Target(ElementType.TYPE_USE)
                @Retention(RetentionPolicy.RUNTIME)
                @interface NotEmpty {
                }

                @JqMapped
                public class Bag {
                    private String name;
                    private final Map<String, JqValue> extras = new LinkedHashMap<>();

                    public Bag() {}

                    public String getName() { return name; }
                    public void setName(String name) { this.name = name; }
                    public Map<String, JqValue> getExtras() { return extras; }

                    @JqAnySetter
                    public void setExtra(@NotEmpty String key, JqValue value) { extras.put(key, value); }
                }
                """;

        Class<?> cls = compileAndLoad("test.Bag", source);
        JqMapper mapper = JqMapper.create();
        Object bag = mapper.fromJqValue(JqValues.parse("{\"name\":\"t\",\"zzz\":42}"), cls);
        assertEquals("t", cls.getMethod("getName").invoke(bag));
        @SuppressWarnings("unchecked")
        Map<String, JqValue> extras =
                (Map<String, JqValue>) cls.getMethod("getExtras").invoke(bag);
        assertEquals(42L, extras.get("zzz").longValue());
    }

    // ---- Scalar-for-object shape gate, generated path (issue #128.3) ----

    @Test
    void generatedPojo_scalarInputThrows() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.List;

                @JqMapped
                public class Widget {
                    private List<String> domains = List.of();
                    public List<String> getDomains() { return domains; }
                    public void setDomains(List<String> domains) { this.domains = domains; }
                }
                """;

        Class<?> cls = compileAndLoad("test.Widget", source);
        JqMapper mapper = JqMapper.create();
        JqValue bad = JqValues.parse("\"x\"");
        ShapeMismatchException e = assertThrows(ShapeMismatchException.class,
                () -> mapper.fromJqValue(bad, cls));
        assertEquals(io.hyperfoil.tools.jjq.value.JqValue.Type.OBJECT, e.expected());
        assertEquals(io.hyperfoil.tools.jjq.value.JqValue.Type.STRING, e.actual());
    }

    @Test
    void generatedRecord_scalarInputThrows() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record Box(String name) {}
                """;

        Class<?> cls = compileAndLoad("test.Box", source);
        JqMapper mapper = JqMapper.create();
        JqValue bad = JqValues.parse("\"x\"");
        assertThrows(ShapeMismatchException.class, () -> mapper.fromJqValue(bad, cls));
    }

    @Test
    void generatedMapping_jqFieldProgramStaysLenient() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqField;

                @JqMapped
                public record Pick(@JqField(".name") String name) {}
                """;

        Class<?> cls = compileAndLoad("test.Pick", source);
        JqMapper mapper = JqMapper.create();
        Object result = mapper.fromJqValue(JqValues.parse("{\"name\":\"Alice\"}"), cls);
        assertEquals("Alice", cls.getMethod("name").invoke(result));
    }

    @Test
    void generatedMapping_numericStringCoercion() throws Exception {
        // End-to-end proof that swapped numeric emissions bind like reflection (#135)
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record Nums(int i, double d) {}
                """;

        Class<?> cls = compileAndLoad("test.Nums", source);
        JqMapper mapper = JqMapper.create();
        Object result = mapper.fromJqValue(JqValues.parse("{\"i\":\"42\",\"d\":\"4.5\"}"), cls);
        assertEquals(42, cls.getMethod("i").invoke(result));
        assertEquals(4.5, (double) cls.getMethod("d").invoke(result));
        assertThrows(ShapeMismatchException.class,
                () -> mapper.fromJqValue(JqValues.parse("{\"i\":\"x\",\"d\":0}"), cls));
    }

    @Test
    void generatedMapping_serializes() throws Exception {
        String source = """
                package test;
                
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                
                @JqMapped
                public record Item(String name, double price) {}
                """;

        Class<?> recordClass = compileAndLoad("test.Item", source);

        // Create an instance via reflection
        var ctor = recordClass.getDeclaredConstructor(String.class, double.class);
        Object item = ctor.newInstance("Widget", 9.99);

        JqMapper mapper = JqMapper.create();
        JqValue json = mapper.toJqValue(item);

        assertEquals("Widget", json.getField("name").stringValue());
        assertEquals(9.99, json.getField("price").doubleValue(), 0.001);
    }

    @Test
    void generatedMapping_roundTrip() throws Exception {
        String source = """
                package test;
                
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                
                @JqMapped
                public record Config(String host, int port, boolean ssl) {}
                """;

        Class<?> recordClass = compileAndLoad("test.Config", source);
        JqMapper mapper = JqMapper.create();

        // Deserialize
        JqValue json = JqValues.parse("{\"host\":\"localhost\",\"port\":8080,\"ssl\":true}");
        Object config = mapper.fromJqValue(json, recordClass);

        // Serialize back
        JqValue serialized = mapper.toJqValue(config);
        assertEquals("localhost", serialized.getField("host").stringValue());
        assertEquals(8080L, serialized.getField("port").longValue());
        assertTrue(serialized.getField("ssl").booleanValue());

        // Deserialize again and compare
        Object config2 = mapper.fromJqValue(serialized, recordClass);
        assertEquals(config, config2);
    }

    @Test
    void pojoClassCompiles() throws Exception {
        String source = """
                package test;
                
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                
                @JqMapped
                public class SimplePojo {
                    public String name;
                    public int age;
                    
                    public SimplePojo() {}
                }
                """;

        // Should succeed — POJOs with @JqMapped are supported
        Path outDir = Files.createTempDirectory("jjq-proc-test");
        boolean success = compileSource("test.SimplePojo", source, outDir);
        assertTrue(success, "Compilation should succeed for @JqMapped on a class");
        deleteDir(outDir);
    }

    @Test
    void errorOnInterface() throws Exception {
        String source = """
                package test;
                
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                
                @JqMapped
                public interface NotAClassOrRecord {
                    String name();
                }
                """;

        // Should fail — interfaces are not supported
        Path outDir = Files.createTempDirectory("jjq-proc-test");
        boolean success = compileSource("test.NotAClassOrRecord", source, outDir);
        assertFalse(success, "Compilation should fail for @JqMapped on an interface");
        deleteDir(outDir);
    }

    @Test
    void generatedMapping_charTypes() throws Exception {
        String source = """
                package test;
                
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                
                @JqMapped
                public record CharRecord(String name, char initial, Character grade) {}
                """;

        Class<?> recordClass = compileAndLoad("test.CharRecord", source);
        JqMapper mapper = JqMapper.create();

        // Deserialize
        JqValue json = JqValues.parse("{\"name\":\"Alice\",\"initial\":\"A\",\"grade\":\"B\"}");
        Object r = mapper.fromJqValue(json, recordClass);
        assertEquals("Alice", recordClass.getMethod("name").invoke(r));
        assertEquals('A', recordClass.getMethod("initial").invoke(r));
        assertEquals('B', recordClass.getMethod("grade").invoke(r));

        // Serialize round-trip
        JqValue serialized = mapper.toJqValue(r);
        assertEquals("A", serialized.getField("initial").stringValue());
        assertEquals("B", serialized.getField("grade").stringValue());

        // Round-trip
        Object restored = mapper.fromJqValue(serialized, recordClass);
        assertEquals(r, restored);
    }

    @Test
    void generatedMapping_optionalScalars() throws Exception {
        String source = """
                package test;
                
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.Optional;
                
                @JqMapped
                public record OptRecord(Optional<Integer> count, Optional<Double> ratio, Optional<Boolean> flag) {}
                """;

        Class<?> recordClass = compileAndLoad("test.OptRecord", source);
        JqMapper mapper = JqMapper.create();

        // Present values
        JqValue json = JqValues.parse("{\"count\":42,\"ratio\":3.14,\"flag\":true}");
        Object r = mapper.fromJqValue(json, recordClass);
        assertEquals(java.util.Optional.of(42), recordClass.getMethod("count").invoke(r));
        assertTrue(((java.util.Optional<?>) recordClass.getMethod("flag").invoke(r)).isPresent());

        // Empty values
        JqValue empty = JqValues.parse("{}");
        Object r2 = mapper.fromJqValue(empty, recordClass);
        assertEquals(java.util.Optional.empty(), recordClass.getMethod("count").invoke(r2));
    }

    @Test
    void generatedMapping_pojoAbsentKeysKeepDefaults() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class DefaultedPojo {
                    public String strategy = "SET";
                    public int retries = 3;

                    public DefaultedPojo() {}
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.DefaultedPojo", source);
        JqMapper mapper = JqMapper.create();

        // Absent keys keep field initializers
        JqValue partial = JqValues.parse("{}");
        Object p = mapper.fromJqValue(partial, pojoClass);
        assertEquals("SET", pojoClass.getField("strategy").get(p));
        assertEquals(3, pojoClass.getField("retries").get(p));

        // Explicit null still writes null; present values still written
        JqValue withNull = JqValues.parse("{\"strategy\":null,\"retries\":7}");
        Object p2 = mapper.fromJqValue(withNull, pojoClass);
        assertNull(pojoClass.getField("strategy").get(p2));
        assertEquals(7, pojoClass.getField("retries").get(p2));
    }

    @Test
    void generatedMapping_arrayForStringHasPath() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record WithType(String type) {}
                """;

        Class<?> cls = compileAndLoad("test.WithType", source);
        JqMapper mapper = JqMapper.create();

        JqValue bad = JqValues.parse("{\"type\":[\"kvm\"]}");
        io.hyperfoil.tools.jjq.mapper.JqMapperException e = assertThrows(
                io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJqValue(bad, cls));
        assertTrue(e.getMessage().contains("type"), e.getMessage());

        // Scalar coercion still works in generated code
        JqValue num = JqValues.parse("{\"type\":42}");
        Object ok = mapper.fromJqValue(num, cls);
        assertEquals("42", cls.getMethod("type").invoke(ok));
    }

    @Test
    void generatedMapping_anySetterRoundTrip() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqAnyGetter;
                import io.hyperfoil.tools.jjq.mapper.JqAnySetter;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.value.JqValue;
                import java.util.LinkedHashMap;
                import java.util.Map;

                @JqMapped
                public class ExtrasPojo {
                    public String name;
                    private final Map<String, JqValue> extras = new LinkedHashMap<>();

                    public ExtrasPojo() {}

                    @JqAnySetter
                    public void setExtra(String key, JqValue value) { extras.put(key, value); }

                    @JqAnyGetter
                    public Map<String, JqValue> getExtras() { return extras; }
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.ExtrasPojo", source);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"name\":\"t\",\"mystery\":{\"a\":1}}");
        Object p = mapper.fromJqValue(json, pojoClass);
        assertEquals("t", pojoClass.getField("name").get(p));
        Object extras = pojoClass.getMethod("getExtras").invoke(p);
        assertEquals(1L, ((JqValue) ((java.util.Map<?, ?>) extras).get("mystery")).getField("a").longValue());

        // Round-trip through toJson (uses the appendJson fallback with any-getter)
        String out = mapper.toJson(p);
        assertTrue(out.contains("\"testProxyTool\"") || out.contains("\"mystery\""), out);
        // No double emission: the any-getter backing field is not a bean property (issue #88.1)
        assertFalse(out.contains("\"extras\""), out);
        Object p2 = mapper.fromJqValue(JqValues.parse(out), pojoClass);
        assertEquals("t", pojoClass.getField("name").get(p2));
    }

    @Test
    void generatedMapping_jsonValueEnum() throws Exception {
        // Proves the generated path honors @JsonValue/@JsonCreator via the
        // runtime TypeConverter (no codegen support needed)
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonCreator;
                import com.fasterxml.jackson.annotation.JsonValue;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record WithAuth(String name, AuthType auth) {
                    public enum AuthType {
                        API_KEY, OAUTH;

                        @JsonValue
                        public String toWire() {
                            return name().toLowerCase().replace('_', '-');
                        }

                        @JsonCreator
                        public static AuthType fromWire(String wire) {
                            for (AuthType t : values()) {
                                if (t.toWire().equals(wire)) return t;
                            }
                            throw new IllegalArgumentException("unknown: " + wire);
                        }
                    }
                }
                """;

        Class<?> cls = compileAndLoad("test.WithAuth", source);
        Class<?> authType = Class.forName("test.WithAuth$AuthType", true, cls.getClassLoader());
        // NOTE: generated mapping wins only with the processor; the Jackson bridge
        // must be registered explicitly here (no ServiceLoader in this configuration)
        JqMapper mapper = JqMapper.builder()
                .bridge(new io.hyperfoil.tools.jjq.mapper.jackson.JacksonAnnotationBridge())
                .build();

        Object apiKey = Enum.valueOf((Class<Enum>) authType, "API_KEY");
        Object instance = cls.getDeclaredConstructor(String.class, authType).newInstance("t", apiKey);
        assertEquals("api-key", mapper.toJqValue(instance).getField("auth").stringValue());

        JqValue back = JqValues.parse("{\"name\":\"t\",\"auth\":\"api-key\"}");
        Object restored = mapper.fromJqValue(back, cls);
        assertEquals(apiKey, cls.getMethod("auth").invoke(restored));
    }

    @Test
    void generatedMapping_accessWriteOnlyReadOnly() throws Exception {
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonProperty;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class AccessPojo {
                    public String name;
                    @JsonProperty(value = "secret", access = JsonProperty.Access.WRITE_ONLY)
                    public String secret;
                    @JsonProperty(value = "id", access = JsonProperty.Access.READ_ONLY)
                    public String id;

                    public AccessPojo() {}
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.AccessPojo", source);
        JqMapper mapper = JqMapper.create();

        // WRITE_ONLY bound on deser, READ_ONLY left default
        JqValue json = JqValues.parse("{\"name\":\"t\",\"secret\":\"s\",\"id\":\"1\"}");
        Object p = mapper.fromJqValue(json, pojoClass);
        assertEquals("t", pojoClass.getField("name").get(p));
        assertEquals("s", pojoClass.getField("secret").get(p));
        assertNull(pojoClass.getField("id").get(p));

        // WRITE_ONLY skipped on ser; READ_ONLY (null here) still emitted as key
        Object p2 = pojoClass.getDeclaredConstructor().newInstance();
        pojoClass.getField("id").set(p2, "1");
        String out = mapper.toJqValue(p2).toJsonString();
        assertFalse(out.contains("secret"), out);
        assertTrue(out.contains("\"id\":\"1\""), out);
    }

    @Test
    void generatedMapping_autoDetectNoneReadsField() throws Exception {
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonAutoDetect;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY,
                        getterVisibility = JsonAutoDetect.Visibility.NONE,
                        isGetterVisibility = JsonAutoDetect.Visibility.NONE)
                public class FieldsOnly {
                    public boolean useVertex;

                    public FieldsOnly() {}

                    public boolean isUseVertex() {
                        throw new AssertionError("derived getter must not be bound");
                    }
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.FieldsOnly", source);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"useVertex\":true}");
        Object p = mapper.fromJqValue(json, pojoClass);
        assertEquals(true, pojoClass.getField("useVertex").get(p));
        // Ser reads the stored field directly (no throw)
        assertTrue(mapper.toJqValue(p).toJsonString().contains("\"useVertex\":true"));
    }

    @Test
    void generatedMapping_shapeMismatchHasPath() throws Exception {
        String toolSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record Tool(String name) {}
                """;
        String bundleSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.List;

                @JqMapped
                public record Bundle(String id, List<Tool> tools) {}
                """;

        // Compile both records in one round so each sees the other
        java.net.URLClassLoader loader = compileSources(
                new String[]{"test.Tool", "test.Bundle"},
                new String[]{toolSource, bundleSource});
        Class<?> bundleClass = Class.forName("test.Bundle", true, loader);
        JqMapper mapper = JqMapper.create();

        // Scalar element fails fast with the element path, not a corrupt list
        JqValue bad = JqValues.parse("{\"id\":\"b\",\"tools\":[{\"name\":\"ok\"},\"oops\"]}");
        io.hyperfoil.tools.jjq.mapper.JqMapperException e = assertThrows(
                io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJqValue(bad, bundleClass));
        String msg = e.getMessage();
        assertTrue(msg.contains("tools"), msg);
        assertTrue(msg.contains("[1]"), msg);
        assertTrue(e instanceof io.hyperfoil.tools.jjq.mapper.ShapeMismatchException);
        io.hyperfoil.tools.jjq.mapper.ShapeMismatchException se =
                (io.hyperfoil.tools.jjq.mapper.ShapeMismatchException) e;
        assertEquals(JqValue.Type.OBJECT, se.expected());
        assertEquals(JqValue.Type.STRING, se.actual());
        assertEquals("$.tools[1]", se.path());

        // Scalar for the list itself fails with the field path
        JqValue scalarList = JqValues.parse("{\"id\":\"b\",\"tools\":\"oops\"}");
        io.hyperfoil.tools.jjq.mapper.JqMapperException e2 = assertThrows(
                io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJqValue(scalarList, bundleClass));
        assertTrue(e2.getMessage().contains("tools"), e2.getMessage());

        // Well-shaped input still binds
        JqValue good = JqValues.parse("{\"id\":\"b\",\"tools\":[{\"name\":\"ok\"}]}");
        Object b = mapper.fromJqValue(good, bundleClass);
        assertEquals("b", bundleClass.getMethod("id").invoke(b));
    }

    @Test
    void generatedMapping_appendJson() throws Exception {
        String source = """
                package test;
                
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                
                @JqMapped
                public record Config(String host, int port, boolean ssl) {}
                """;

        Class<?> recordClass = compileAndLoad("test.Config", source);
        JqMapper mapper = JqMapper.create();

        // Create instance via reflection
        var ctor = recordClass.getDeclaredConstructor(String.class, int.class, boolean.class);
        Object config = ctor.newInstance("localhost", 8080, true);

        // toJson (uses appendJson internally) should match toJqValue().toJsonString()
        String viaToJson = mapper.toJson(config);
        String viaJqValue = mapper.toJqValue(config).toJsonString();
        assertEquals(viaJqValue, viaToJson,
                "Generated appendJson should produce same output as toJqValue path");
    }

    @Test
    void generatedMapping_appendJson_withStringsNeedingEscape() throws Exception {
        String source = """
                package test;
                
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                
                @JqMapped
                public record Message(String text, int code) {}
                """;

        Class<?> recordClass = compileAndLoad("test.Message", source);
        JqMapper mapper = JqMapper.create();

        var ctor = recordClass.getDeclaredConstructor(String.class, int.class);
        // String with characters that need JSON escaping
        Object msg = ctor.newInstance("hello \"world\"\nnewline\\backslash", 42);

        String viaToJson = mapper.toJson(msg);
        String viaJqValue = mapper.toJqValue(msg).toJsonString();
        assertEquals(viaJqValue, viaToJson);
        assertTrue(viaToJson.contains("\\\"world\\\""), "Should contain escaped quotes: " + viaToJson);
        assertTrue(viaToJson.contains("\\n"), "Should contain escaped newline: " + viaToJson);
    }

    @Test
    void generatedMapping_appendJson_doubleFormatting() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record Doubles(double score, Double ratio, float factor, Float multiplier) {}
                """;

        Class<?> recordClass = compileAndLoad("test.Doubles", source);
        JqMapper mapper = JqMapper.create();

        var ctor = recordClass.getDeclaredConstructor(double.class, Double.class, float.class, Float.class);
        Object r = ctor.newInstance(3.0, 2.5, 1.5f, 0.5f);

        String viaToJson = mapper.toJson(r);
        String viaJqValue = mapper.toJqValue(r).toJsonString();
        assertEquals(viaJqValue, viaToJson);
    }

    @Test
    void generatedMapping_appendJson_bigDecimalFormatting() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.math.BigDecimal;

                @JqMapped
                public record Amounts(BigDecimal plain, BigDecimal sci, BigDecimal integral) {}
                """;

        Class<?> recordClass = compileAndLoad("test.Amounts", source);
        JqMapper mapper = JqMapper.create();

        var ctor = recordClass.getDeclaredConstructor(
                java.math.BigDecimal.class, java.math.BigDecimal.class, java.math.BigDecimal.class);
        Object r = ctor.newInstance(
                new java.math.BigDecimal("3.14"), new java.math.BigDecimal("1E+3"), new java.math.BigDecimal("100"));

        String viaToJson = mapper.toJson(r);
        String viaJqValue = mapper.toJqValue(r).toJsonString();
        assertEquals(viaJqValue, viaToJson);
    }

    @Test
    void generatedMapping_appendJsonBytes_matchesTree() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record Config(String host, int port, boolean ssl) {}
                """;

        Class<?> recordClass = compileAndLoad("test.Config", source);
        JqMapper mapper = JqMapper.create();

        var ctor = recordClass.getDeclaredConstructor(String.class, int.class, boolean.class);
        Object config = ctor.newInstance("localhost", 8080, true);

        byte[] viaDirect = mapper.toJsonBytes(config);
        byte[] viaTree = io.hyperfoil.tools.jjq.value.JqValues.serializeToBytes(mapper.toJqValue(config));
        assertArrayEquals(viaTree, viaDirect);
    }

    @Test
    void generatedMapping_jdkValueTypes_roundTrip() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.math.BigInteger;
                import java.util.UUID;
                import java.net.URI;
                import java.net.URL;

                @JqMapped
                public record Ids(BigInteger n, UUID id, URI uri, URL url) {}
                """;

        Class<?> recordClass = compileAndLoad("test.Ids", source);
        JqMapper mapper = JqMapper.create();

        var ctor = recordClass.getDeclaredConstructor(
                java.math.BigInteger.class, java.util.UUID.class, java.net.URI.class, java.net.URL.class);
        java.util.UUID uuid = java.util.UUID.randomUUID();
        Object original = ctor.newInstance(
                new java.math.BigInteger("12345678901234567890123"),
                uuid,
                new java.net.URI("https://example.com/a"),
                new java.net.URI("https://example.com/b").toURL());

        // Tree, String, and bytes paths agree (covers all 5 record codegen sites)
        String viaToJson = mapper.toJson(original);
        String viaJqValue = mapper.toJqValue(original).toJsonString();
        assertEquals(viaJqValue, viaToJson);
        assertArrayEquals(JqValues.serializeToBytes(mapper.toJqValue(original)), mapper.toJsonBytes(original));

        // Deser binds through the generated extraction (record + Optional-inner sites)
        Object back = mapper.fromJqValue(mapper.toJqValue(original), recordClass);
        assertEquals(original, back);

        // Nulls stay null on every path (boxed/reference ternary rule)
        Object withNulls = ctor.newInstance(null, null, null, null);
        String nullJson = mapper.toJson(withNulls);
        assertEquals("{\"n\":null,\"id\":null,\"uri\":null,\"url\":null}", nullJson);
        assertEquals(withNulls, mapper.fromJqValue(mapper.toJqValue(withNulls), recordClass));
    }

    @Test
    void generatedMapping_arraysAndCollections_roundTrip() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.LinkedList;
                import java.util.TreeMap;

                @JqMapped
                public record Containers(String[] names, int[] counts, LinkedList<String> items,
                        TreeMap<String, Integer> index, java.util.List<String> tags) {}
                """;

        Class<?> recordClass = compileAndLoad("test.Containers", source);
        JqMapper mapper = JqMapper.create();

        var ctor = recordClass.getDeclaredConstructor(String[].class, int[].class,
                java.util.LinkedList.class, java.util.TreeMap.class, java.util.List.class);
        Object original = ctor.newInstance(new String[]{"a", "b"}, new int[]{1, 2},
                new java.util.LinkedList<>(java.util.List.of("x")),
                new java.util.TreeMap<>(java.util.Map.of("k", 1)), java.util.List.of("t"));

        // Tree, String, and bytes paths agree (array/collection fields fall
        // back to TypeConverter on the fast paths — same output shape)
        String viaToJson = mapper.toJson(original);
        String viaJqValue = mapper.toJqValue(original).toJsonString();
        assertEquals(viaJqValue, viaToJson);
        assertArrayEquals(JqValues.serializeToBytes(mapper.toJqValue(original)), mapper.toJsonBytes(original));

        // Deser delegates whole fields to the reflection path via Class literals
        Object back = mapper.fromJqValue(mapper.toJqValue(original), recordClass);
        assertEquals(mapper.toJqValue(original).toJsonString(), mapper.toJqValue(back).toJsonString());

        // Nulls: arrays and collections stay null on ser and deser
        // (issue #155 Jackson parity — no empty defaults).
        Object withNulls = ctor.newInstance(null, null, null, null, null);
        String nullJson = mapper.toJson(withNulls);
        assertEquals("{\"names\":null,\"counts\":null,\"items\":null,\"index\":null,\"tags\":null}", nullJson);
    }

    @Test
    void generatedMapping_nullCollectionsBindNull() throws Exception {
        // Issue #155: explicit nulls and absent keys bind null on the
        // generated path too — List via _toList, Set/Map via the mapper.
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.List;
                import java.util.Map;
                import java.util.Set;

                @JqMapped
                public record Colls(List<String> tags, Set<String> flags, Map<String, Integer> scores) {}
                """;

        Class<?> recordClass = compileAndLoad("test.Colls", source);
        JqMapper mapper = JqMapper.create();

        Object nulled = mapper.fromJqValue(
                JqValues.parse("{\"tags\":null,\"flags\":null,\"scores\":null}"), recordClass);
        assertNull(recordClass.getMethod("tags").invoke(nulled));
        assertNull(recordClass.getMethod("flags").invoke(nulled));
        assertNull(recordClass.getMethod("scores").invoke(nulled));

        Object absent = mapper.fromJqValue(JqValues.parse("{}"), recordClass);
        assertNull(recordClass.getMethod("tags").invoke(absent));
        assertNull(recordClass.getMethod("flags").invoke(absent));
        assertNull(recordClass.getMethod("scores").invoke(absent));

        // Present values still bind (typed, not just non-null).
        Object full = mapper.fromJqValue(
                JqValues.parse("{\"tags\":[\"a\"],\"flags\":[\"f\"],\"scores\":{\"k\":1}}"), recordClass);
        assertEquals(List.of("a"), recordClass.getMethod("tags").invoke(full));
        assertEquals(java.util.Set.of("f"), recordClass.getMethod("flags").invoke(full));
        assertEquals(Map.of("k", 1), recordClass.getMethod("scores").invoke(full));
    }

    @Test
    void generatedMapping_timeTypes_roundTrip() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.time.Instant;
                import java.time.LocalDate;
                import java.time.LocalDateTime;
                import java.time.Duration;

                @JqMapped
                public record Times(Instant at, LocalDate day, LocalDateTime stamp, Duration ttl) {}
                """;

        Class<?> recordClass = compileAndLoad("test.Times", source);
        JqMapper mapper = JqMapper.create();

        var ctor = recordClass.getDeclaredConstructor(
                java.time.Instant.class, java.time.LocalDate.class,
                java.time.LocalDateTime.class, java.time.Duration.class);
        Object original = ctor.newInstance(java.time.Instant.parse("2026-09-05T12:00:00Z"),
                java.time.LocalDate.parse("2026-10-14"),
                java.time.LocalDateTime.parse("2026-10-14T12:34:56"),
                java.time.Duration.parse("PT1H30M"));

        // Tree, String, and bytes paths agree (time fields serialize via toString)
        String viaToJson = mapper.toJson(original);
        String viaJqValue = mapper.toJqValue(original).toJsonString();
        assertEquals(viaJqValue, viaToJson);
        assertArrayEquals(JqValues.serializeToBytes(mapper.toJqValue(original)), mapper.toJsonBytes(original));

        // Deser binds through the generated checked helpers (ISO + epoch)
        Object back = mapper.fromJqValue(mapper.toJqValue(original), recordClass);
        assertEquals(original, back);
        Object fromEpoch = mapper.fromJqValue(
                JqValues.parse("{\"at\":0,\"day\":\"2026-10-14\","
                        + "\"stamp\":\"2026-10-14T12:34:56\",\"ttl\":90}"), recordClass);
        assertEquals(java.time.Instant.EPOCH, recordClass.getMethod("at").invoke(fromEpoch));

        // Nulls stay null on every path
        Object withNulls = ctor.newInstance(null, null, null, null);
        assertEquals("{\"at\":null,\"day\":null,\"stamp\":null,\"ttl\":null}", mapper.toJson(withNulls));
        assertEquals(withNulls, mapper.fromJqValue(mapper.toJqValue(withNulls), recordClass));
    }

    @Test
    void generatedMapping_formatRecord() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqFormat;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.time.LocalDate;

                @JqMapped
                public record FDay(@JqFormat(pattern = "dd/MM/yyyy") LocalDate day,
                                   LocalDate plain) {}
                """;

        Class<?> recordClass = compileAndLoad("test.FDay", source);
        JqMapper mapper = JqMapper.create();

        Object r = mapper.fromJqValue(
                JqValues.parse("{\"day\":\"14/10/2026\",\"plain\":\"2026-10-14\"}"), recordClass);
        assertEquals(java.time.LocalDate.parse("2026-10-14"), recordClass.getMethod("day").invoke(r));
        assertEquals("{\"day\":\"14/10/2026\",\"plain\":\"2026-10-14\"}",
                mapper.toJqValue(r).toJsonString());
        assertEquals(mapper.toJqValue(r).toJsonString(), mapper.toJson(r));
        assertArrayEquals(JqValues.serializeToBytes(mapper.toJqValue(r)), mapper.toJsonBytes(r));
        // Unparseable fails as shape mismatch, not DateTimeParseException
        io.hyperfoil.tools.jjq.mapper.JqMapperException e = assertThrows(
                io.hyperfoil.tools.jjq.mapper.JqMapperException.class, () ->
                        mapper.fromJqValue(JqValues.parse("{\"day\":\"yesterday\"}"), recordClass));
        assertTrue(e instanceof io.hyperfoil.tools.jjq.mapper.ShapeMismatchException, e.getClass().getName());
    }

    @Test
    void generatedMapping_formatInvalidFailsFast() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqFormat;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.time.LocalDate;

                @JqMapped
                public record FBad(@JqFormat(pattern = "not-a-pattern[[[") LocalDate day) {}
                """;

        com.google.testing.compile.Compilation compilation =
                com.google.testing.compile.Compiler.javac()
                        .withProcessors(new JqMapperProcessor())
                        .compile(com.google.testing.compile.JavaFileObjects.forSourceString(
                                "test.FBad", source));
        com.google.testing.compile.CompilationSubject.assertThat(compilation).failed();
    }

    @Test
    void generatedMapping_formatPojo() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqFormat;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.time.LocalDateTime;

                @JqMapped
                public class FPojo {
                    @JqFormat(pattern = "yyyy-MM-dd HH:mm:ss")
                    public LocalDateTime stamp;

                    public FPojo() {}
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.FPojo", source);
        JqMapper mapper = JqMapper.create();

        Object p = mapper.fromJqValue(
                JqValues.parse("{\"stamp\":\"2026-10-14 12:34:56\"}"), pojoClass);
        assertEquals(java.time.LocalDateTime.parse("2026-10-14T12:34:56"),
                pojoClass.getField("stamp").get(p));
        assertEquals("{\"stamp\":\"2026-10-14 12:34:56\"}",
                mapper.toJqValue(p).toJsonString());
        assertEquals(mapper.toJqValue(p).toJsonString(), mapper.toJson(p));
        assertArrayEquals(JqValues.serializeToBytes(mapper.toJqValue(p)), mapper.toJsonBytes(p));
    }

    @Test
    void generatedMapping_numberShapeRecord() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqFormat;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record SNum(@JqFormat(shape = JqFormat.Shape.STRING) int i,
                                   @JqFormat(shape = JqFormat.Shape.STRING) double d,
                                   @JqFormat(shape = JqFormat.Shape.STRING) boolean flag,
                                   int plain) {}
                """;

        Class<?> recordClass = compileAndLoad("test.SNum", source);
        JqMapper mapper = JqMapper.create();
        Object r = mapper.fromJqValue(
                JqValues.parse("{\"i\":\"42\",\"d\":\"4.5\",\"flag\":\"true\",\"plain\":1}"), recordClass);
        assertEquals(42, recordClass.getMethod("i").invoke(r));
        // Bare numbers bind too (shape is ser-side)
        Object b = mapper.fromJqValue(
                JqValues.parse("{\"i\":42,\"d\":4.5,\"flag\":true,\"plain\":1}"), recordClass);
        assertEquals(r, b);
        assertEquals("{\"i\":\"42\",\"d\":\"4.5\",\"flag\":\"true\",\"plain\":1}",
                mapper.toJqValue(r).toJsonString());
        assertEquals(mapper.toJqValue(r).toJsonString(), mapper.toJson(r));
        assertArrayEquals(JqValues.serializeToBytes(mapper.toJqValue(r)), mapper.toJsonBytes(r));
    }

    @Test
    void generatedMapping_phaseCRecord() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.time.MonthDay;
                import java.time.OffsetTime;
                import java.time.Year;
                import java.time.YearMonth;
                import java.time.ZoneId;
                import java.time.ZoneOffset;

                @JqMapped
                public record CTime(Year year, YearMonth ym, MonthDay md,
                                    OffsetTime ot, ZoneId zone, ZoneOffset offset) {}
                """;

        Class<?> recordClass = compileAndLoad("test.CTime", source);
        JqMapper mapper = JqMapper.create();
        String json = "{\"year\":\"2026\",\"ym\":\"2026-10\",\"md\":\"--10-14\","
                + "\"ot\":\"12:34:56+02:00\",\"zone\":\"Europe/Oslo\",\"offset\":\"+02:00\"}";
        Object r = mapper.fromJqValue(JqValues.parse(json), recordClass);
        assertEquals(java.time.Year.of(2026), recordClass.getMethod("year").invoke(r));
        assertEquals(java.time.YearMonth.of(2026, 10), recordClass.getMethod("ym").invoke(r));
        assertEquals(json, mapper.toJqValue(r).toJsonString());
        assertEquals(mapper.toJqValue(r).toJsonString(), mapper.toJson(r));
        assertArrayEquals(JqValues.serializeToBytes(mapper.toJqValue(r)), mapper.toJsonBytes(r));
        assertEquals(r, mapper.fromJqValue(mapper.toJqValue(r), recordClass));
    }

    @Test
    void generatedMapping_numberShapeInvalidFailsFast() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqFormat;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record SBad(@JqFormat(shape = JqFormat.Shape.NUMBER) boolean flag) {}
                """;

        com.google.testing.compile.Compilation compilation =
                com.google.testing.compile.Compiler.javac()
                        .withProcessors(new JqMapperProcessor())
                        .compile(com.google.testing.compile.JavaFileObjects.forSourceString(
                                "test.SBad", source));
        com.google.testing.compile.CompilationSubject.assertThat(compilation).failed();
    }

    @Test
    void generatedMapping_aliasAndOrder() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqAlias;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqOrder;

                @JqMapped
                @JqOrder({"id", "name"})
                public record Aliased(@JqAlias({"host_name", "hostname"}) String name,
                                      String id, int age) {}
                """;

        Class<?> recordClass = compileAndLoad("test.Aliased", source);
        JqMapper mapper = JqMapper.create();

        // Every name binds; serialization uses the primary in order
        for (String key : new String[]{"name", "host_name", "hostname"}) {
            Object r = mapper.fromJqValue(
                    JqValues.parse("{\"" + key + "\":\"x\",\"id\":\"1\",\"age\":3}"), recordClass);
            assertEquals("x", recordClass.getMethod("name").invoke(r));
        }
        Object full = mapper.fromJqValue(
                JqValues.parse("{\"name\":\"x\",\"id\":\"1\",\"age\":3}"), recordClass);
        assertEquals("{\"id\":\"1\",\"name\":\"x\",\"age\":3}",
                mapper.toJqValue(full).toJsonString());
        assertEquals(mapper.toJqValue(full).toJsonString(), mapper.toJson(full));
        assertArrayEquals(JqValues.serializeToBytes(mapper.toJqValue(full)), mapper.toJsonBytes(full));
    }

    @Test
    void generatedMapping_aliasPojo() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqAlias;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class AliasPojo {
                    @JqAlias("nm")
                    public String name;
                    public int age;

                    public AliasPojo() {}
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.AliasPojo", source);
        JqMapper mapper = JqMapper.create();

        Object a = mapper.fromJqValue(JqValues.parse("{\"nm\":\"x\",\"age\":1}"), pojoClass);
        assertEquals("x", pojoClass.getField("name").get(a));
        Object b = mapper.fromJqValue(JqValues.parse("{\"name\":\"y\",\"age\":2}"), pojoClass);
        assertEquals("y", pojoClass.getField("name").get(b));
        // Explicit null through an alias still writes
        Object n = mapper.fromJqValue(JqValues.parse("{\"nm\":null,\"age\":1}"), pojoClass);
        assertNull(pojoClass.getField("name").get(n));
        assertEquals("{\"name\":\"y\",\"age\":2}", mapper.toJqValue(b).toJsonString());
    }

    @Test
    void generatedMapping_strictRecordRejectsUnknown() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record StrictPoint(int x, int y) {}
                """;

        Class<?> recordClass = compileAndLoad("test.StrictPoint", source);
        JqMapper strict = JqMapper.builder().failOnUnknownProperties(true).build();

        io.hyperfoil.tools.jjq.mapper.JqMapperException e = assertThrows(
                io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> strict.fromJqValue(JqValues.parse("{\"x\":1,\"y\":2,\"z\":3}"), recordClass));
        assertTrue(e.getMessage().contains("\"z\""), e.getMessage());

        // Known keys bind (positional fast path unaffected when lenient,
        // strict scan passes on fallthrough)
        Object ok = strict.fromJqValue(JqValues.parse("{\"y\":2,\"x\":1}"), recordClass);
        assertEquals(1, recordClass.getMethod("x").invoke(ok));

        // Default mapper stays lenient against the same generated code
        Object lenient = JqMapper.create().fromJqValue(
                JqValues.parse("{\"x\":1,\"y\":2,\"z\":3}"), recordClass);
        assertEquals(1, recordClass.getMethod("x").invoke(lenient));
    }

    @Test
    void generatedMapping_strictPojoRejectsUnknown() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class StrictPojo {
                    public String name;
                    public int age;

                    public StrictPojo() {}
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.StrictPojo", source);
        JqMapper strict = JqMapper.builder().failOnUnknownProperties(true).build();

        io.hyperfoil.tools.jjq.mapper.JqMapperException e = assertThrows(
                io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> strict.fromJqValue(
                        JqValues.parse("{\"name\":\"a\",\"age\":1,\"zzz\":true}"), pojoClass));
        assertTrue(e.getMessage().contains("\"zzz\""), e.getMessage());

        Object ok = strict.fromJqValue(JqValues.parse("{\"name\":\"a\",\"age\":1}"), pojoClass);
        assertEquals("a", pojoClass.getField("name").get(ok));
    }

    @Test
    void generatedMapping_creatorDelegatingRecord() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqCreator;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record Tag(String value) {
                    @JqCreator
                    public static Tag parse(String value) {
                        if (value == null || value.isEmpty()) throw new IllegalArgumentException("empty");
                        return new Tag(value);
                    }
                }
                """;

        Class<?> recordClass = compileAndLoad("test.Tag", source);
        JqMapper mapper = JqMapper.create();

        Object tag = mapper.fromJqValue(JqValues.parse("\"abc\""), recordClass);
        assertEquals("abc", recordClass.getMethod("value").invoke(tag));
        // Objects mismatch (creator owns binding); nulls stay lenient
        assertThrows(io.hyperfoil.tools.jjq.mapper.ShapeMismatchException.class, () ->
                mapper.fromJqValue(JqValues.parse("{\"value\":\"abc\"}"), recordClass));
        assertNull(mapper.fromJqValue(
                io.hyperfoil.tools.jjq.value.JqNull.NULL, recordClass));
        // Ser still uses accessors; tree/String/bytes agree
        assertEquals("{\"value\":\"abc\"}", mapper.toJqValue(tag).toJsonString());
        assertEquals(mapper.toJqValue(tag).toJsonString(), mapper.toJson(tag));
        assertArrayEquals(JqValues.serializeToBytes(mapper.toJqValue(tag)), mapper.toJsonBytes(tag));
    }

    @Test
    void generatedMapping_creatorPropertiesRecord() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqCreator;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqName;

                @JqMapped
                public record VUser(String name, int age) {
                    @JqCreator
                    public static VUser create(@JqName("user_name") String name,
                                               @JqName("age") int age) {
                        if (age < 0) throw new IllegalArgumentException("negative");
                        return new VUser(name, age);
                    }
                }
                """;

        Class<?> recordClass = compileAndLoad("test.VUser", source);
        JqMapper mapper = JqMapper.create();

        Object u = mapper.fromJqValue(
                JqValues.parse("{\"user_name\":\"Ann\",\"age\":3}"), recordClass);
        assertEquals("Ann", recordClass.getMethod("name").invoke(u));
        assertEquals(3, recordClass.getMethod("age").invoke(u));
        // Reordered keys fall through positional to the slow path
        Object r = mapper.fromJqValue(
                JqValues.parse("{\"age\":4,\"user_name\":\"Bo\"}"), recordClass);
        assertEquals("Bo", recordClass.getMethod("name").invoke(r));
        // Creator validation runs; missing params stay lenient
        assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class, () ->
                mapper.fromJqValue(JqValues.parse("{\"user_name\":\"Cy\",\"age\":-1}"), recordClass));
        Object d = mapper.fromJqValue(JqValues.parse("{\"user_name\":\"De\"}"), recordClass);
        assertEquals(0, recordClass.getMethod("age").invoke(d));
        // Ser uses accessors under component names
        assertEquals("{\"name\":\"Ann\",\"age\":3}", mapper.toJqValue(u).toJsonString());
    }

    @Test
    void generatedMapping_creatorPojo() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqCreator;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqName;

                @JqMapped
                public class CPojo {
                    public final String first;
                    public final String last;
                    public String nickname;

                    @JqCreator
                    public CPojo(@JqName("first") String first, @JqName("last") String last) {
                        this.first = first;
                        this.last = last;
                    }

                    public String getNickname() { return nickname; }
                    public void setNickname(String nickname) { this.nickname = nickname; }
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.CPojo", source);
        JqMapper mapper = JqMapper.create();

        Object p = mapper.fromJqValue(
                JqValues.parse("{\"first\":\"A\",\"last\":\"B\",\"nickname\":\"Al\"}"), pojoClass);
        assertEquals("A", pojoClass.getField("first").get(p));
        assertEquals("B", pojoClass.getField("last").get(p));
        assertEquals("Al", pojoClass.getField("nickname").get(p));
        // Ser covers creator-built and setter-bound fields alike
        String json = mapper.toJqValue(p).toJsonString();
        assertTrue(json.contains("\"first\":\"A\""), json);
        assertTrue(json.contains("\"nickname\":\"Al\""), json);
    }

    @Test
    void generatedMapping_builderPojo() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqBuilder;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                @JqBuilder(value = BUser.BUserBuilder.class, factory = "builder", prefix = "")
                public class BUser {
                    final String name;
                    final int age;

                    private BUser(String name, int age) { this.name = name; this.age = age; }

                    public String getName() { return name; }
                    public int getAge() { return age; }

                    public static BUserBuilder builder() { return new BUserBuilder(); }

                    public static class BUserBuilder {
                        private String name;
                        private int age = 18;

                        public BUserBuilder name(String name) { this.name = name; return this; }
                        public BUserBuilder age(int age) { this.age = age; return this; }

                        public BUser build() { return new BUser(name, age); }
                    }
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.BUser", source);
        JqMapper mapper = JqMapper.create();

        Object u = mapper.fromJqValue(
                JqValues.parse("{\"name\":\"Ann\",\"age\":3}"), pojoClass);
        assertEquals("Ann", pojoClass.getMethod("getName").invoke(u));
        assertEquals(3, pojoClass.getMethod("getAge").invoke(u));
        // Builder defaults survive missing keys
        Object d = mapper.fromJqValue(JqValues.parse("{\"name\":\"Bo\"}"), pojoClass);
        assertEquals(18, pojoClass.getMethod("getAge").invoke(d));
        // Ser uses getters; tree/String/bytes agree
        assertEquals("{\"name\":\"Ann\",\"age\":3}", mapper.toJqValue(u).toJsonString());
        assertEquals(mapper.toJqValue(u).toJsonString(), mapper.toJson(u));
        assertArrayEquals(JqValues.serializeToBytes(mapper.toJqValue(u)), mapper.toJsonBytes(u));
        // Mismatches carry paths
        io.hyperfoil.tools.jjq.mapper.JqMapperException e = assertThrows(
                io.hyperfoil.tools.jjq.mapper.JqMapperException.class, () ->
                        mapper.fromJqValue(JqValues.parse("{\"name\":\"Ann\",\"age\":\"old\"}"), pojoClass));
        assertTrue(e.getMessage().contains("age"), e.getMessage());
    }

    @Test
    void generatedMapping_requiredRecord() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqRequired;

                @JqMapped
                public record ReqPoint(@JqRequired int x, int y) {}
                """;

        Class<?> recordClass = compileAndLoad("test.ReqPoint", source);
        JqMapper mapper = JqMapper.create();

        io.hyperfoil.tools.jjq.mapper.JqMapperException e = assertThrows(
                io.hyperfoil.tools.jjq.mapper.JqMapperException.class, () ->
                        mapper.fromJqValue(JqValues.parse("{\"y\":2}"), recordClass));
        assertTrue(e.getMessage().contains("\"x\""), e.getMessage());
        Object ok = mapper.fromJqValue(JqValues.parse("{\"x\":1,\"y\":2}"), recordClass);
        assertEquals(1, recordClass.getMethod("x").invoke(ok));
        // Explicit null counts as present
        Object n = mapper.fromJqValue(JqValues.parse("{\"x\":null,\"y\":2}"), recordClass);
        assertEquals(0, recordClass.getMethod("x").invoke(n));
    }

    @Test
    void generatedMapping_requiredProgramFailsFast() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqField;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqRequired;

                @JqMapped
                public record ReqProg(@JqRequired @JqField(".a.b") String deep, String other) {}
                """;

        com.google.testing.compile.Compilation compilation =
                com.google.testing.compile.Compiler.javac()
                        .withProcessors(new io.hyperfoil.tools.jjq.mapper.processor.JqMapperProcessor())
                        .compile(com.google.testing.compile.JavaFileObjects.forSourceString(
                                "test.ReqProg", source));
        com.google.testing.compile.CompilationSubject.assertThat(compilation).failed();
        com.google.testing.compile.CompilationSubject.assertThat(compilation)
                .hadErrorContaining("direct lookup");
    }

    @Test
    void generatedMapping_requiredCreatorParam() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqCreator;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqName;
                import io.hyperfoil.tools.jjq.mapper.JqRequired;

                @JqMapped
                public record ReqCreate(String name, int age) {
                    @JqCreator
                    public static ReqCreate create(@JqName("user_name") @JqRequired String name,
                                                   @JqName("age") int age) {
                        return new ReqCreate(name, age);
                    }
                }
                """;

        Class<?> recordClass = compileAndLoad("test.ReqCreate", source);
        JqMapper mapper = JqMapper.create();

        io.hyperfoil.tools.jjq.mapper.JqMapperException e = assertThrows(
                io.hyperfoil.tools.jjq.mapper.JqMapperException.class, () ->
                        mapper.fromJqValue(JqValues.parse("{\"age\":3}"), recordClass));
        assertTrue(e.getMessage().contains("user_name"), e.getMessage());
        Object ok = mapper.fromJqValue(
                JqValues.parse("{\"user_name\":\"Ann\",\"age\":3}"), recordClass);
        assertEquals("Ann", recordClass.getMethod("name").invoke(ok));
    }

    @Test
    void generatedMapping_appendJsonBytes_doubleAndDecimal() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.math.BigDecimal;

                @JqMapped
                public record Metrics(double score, Double ratio, BigDecimal amount) {}
                """;

        Class<?> recordClass = compileAndLoad("test.Metrics", source);
        JqMapper mapper = JqMapper.create();

        var ctor = recordClass.getDeclaredConstructor(double.class, Double.class, java.math.BigDecimal.class);
        Object r = ctor.newInstance(3.0, 2.5, new java.math.BigDecimal("3.00"));

        byte[] viaDirect = mapper.toJsonBytes(r);
        byte[] viaTree = io.hyperfoil.tools.jjq.value.JqValues.serializeToBytes(mapper.toJqValue(r));
        assertArrayEquals(viaTree, viaDirect);
    }

    @Test
    void generatedMapping_appendJsonBytes_nullableBoxed() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record Nulled(String name, Integer count, Long big, Boolean flag, Character grade) {}
                """;

        Class<?> recordClass = compileAndLoad("test.Nulled", source);
        JqMapper mapper = JqMapper.create();

        var ctor = recordClass.getDeclaredConstructor(
                String.class, Integer.class, Long.class, Boolean.class, Character.class);
        Object r = ctor.newInstance(null, null, null, null, null);

        byte[] viaDirect = mapper.toJsonBytes(r);
        byte[] viaTree = io.hyperfoil.tools.jjq.value.JqValues.serializeToBytes(mapper.toJqValue(r));
        assertArrayEquals(viaTree, viaDirect);
        assertEquals("{\"name\":null,\"count\":null,\"big\":null,\"flag\":null,\"grade\":null}",
                new String(viaDirect, java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void generatedMapping_appendJson_nullableBoxed() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.math.BigDecimal;

                @JqMapped
                public record Nullable(String name, Integer count, Long big, Double ratio,
                                       Float multiplier, Boolean flag, Short sh, Byte by,
                                       Character grade, BigDecimal amount) {}
                """;

        Class<?> recordClass = compileAndLoad("test.Nullable", source);
        JqMapper mapper = JqMapper.create();

        var ctor = recordClass.getDeclaredConstructor(String.class, Integer.class, Long.class,
                Double.class, Float.class, Boolean.class, Short.class, Byte.class,
                Character.class, java.math.BigDecimal.class);
        Object r = ctor.newInstance(null, null, null, null, null, null, null, null, null, null);

        // Must not throw — generated toJqValue must handle null boxed fields
        JqValue tree = mapper.toJqValue(r);
        for (String field : new String[]{"name", "count", "big", "ratio", "multiplier",
                "flag", "sh", "by", "grade", "amount"}) {
            assertTrue(tree.getField(field).isNull(), "Field " + field + " should be JSON null");
        }

        String viaToJson = mapper.toJson(r);
        String viaJqValue = tree.toJsonString();
        assertEquals(viaJqValue, viaToJson);
    }

    @Test
    void generatedMapping_nestedRecordRecursion() throws Exception {
        String addressSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record Address(String city, String zip) {}
                """;
        String personSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record Person(String name, Address address) {}
                """;

        // Compile both records in one round so each sees the other
        URLClassLoader loader = compileSources(
                new String[]{"test.Address", "test.Person"},
                new String[]{addressSource, personSource});
        Class<?> personClass = Class.forName("test.Person", true, loader);
        Class<?> addressClass = Class.forName("test.Address", true, loader);

        JqMapper mapper = JqMapper.create();

        Object address = addressClass.getDeclaredConstructor(String.class, String.class)
                .newInstance("NYC", "10001");
        Object person = personClass.getDeclaredConstructor(String.class, addressClass)
                .newInstance("Alice", address);

        // String path
        assertEquals(mapper.toJqValue(person).toJsonString(), mapper.toJson(person));
        // Bytes path
        assertArrayEquals(
                io.hyperfoil.tools.jjq.value.JqValues.serializeToBytes(mapper.toJqValue(person)),
                mapper.toJsonBytes(person));

        // Null nested record — both paths must render JSON null
        Object noAddress = personClass.getDeclaredConstructor(String.class, addressClass)
                .newInstance("Bob", null);
        assertEquals(mapper.toJqValue(noAddress).toJsonString(), mapper.toJson(noAddress));
        assertArrayEquals(
                io.hyperfoil.tools.jjq.value.JqValues.serializeToBytes(mapper.toJqValue(noAddress)),
                mapper.toJsonBytes(noAddress));
        assertTrue(mapper.toJson(noAddress).contains("\"address\":null"));
    }

    // ---- Nested @JqMapped POJO fields bypass the tree (bytes path) ----

    private static final String NEST_POJO_ADDRESS = """
            package test;

            import io.hyperfoil.tools.jjq.mapper.JqMapped;

            @JqMapped
            public class NestAddress {
                private String city;
                private String zip;
                public String getCity() { return city; }
                public void setCity(String city) { this.city = city; }
                public String getZip() { return zip; }
                public void setZip(String zip) { this.zip = zip; }
            }
            """;

    private static final String NEST_POJO_EMPLOYEE = """
            package test;

            import io.hyperfoil.tools.jjq.mapper.JqMapped;

            @JqMapped
            public class NestEmployee {
                private String name;
                private NestAddress address;
                public String getName() { return name; }
                public void setName(String name) { this.name = name; }
                public NestAddress getAddress() { return address; }
                public void setAddress(NestAddress address) { this.address = address; }
            }
            """;

    private static final String NEST_POJO_TEAM = """
            package test;

            import io.hyperfoil.tools.jjq.mapper.JqMapped;

            @JqMapped
            public record NestTeam(String name, NestAddress lead) {}
            """;

    private URLClassLoader compileNestPojo() throws Exception {
        return compileSources(
                new String[]{"test.NestAddress", "test.NestEmployee", "test.NestTeam"},
                new String[]{NEST_POJO_ADDRESS, NEST_POJO_EMPLOYEE, NEST_POJO_TEAM});
    }

    private static Object newNestAddress(ClassLoader loader, String city, String zip) throws Exception {
        Class<?> addressClass = Class.forName("test.NestAddress", true, loader);
        Object address = addressClass.getDeclaredConstructor().newInstance();
        addressClass.getMethod("setCity", String.class).invoke(address, city);
        addressClass.getMethod("setZip", String.class).invoke(address, zip);
        return address;
    }

    /** Bytecode of one generated method, via javap, for structural assertions. */
    private static String generatedMethod(byte[] mappingBytes, String method) throws Exception {
        Path tmp = Files.createTempFile("jjq-mapping", ".class");
        try {
            Files.write(tmp, mappingBytes);
            String javap = Path.of(System.getProperty("java.home"), "bin", "javap").toString();
            Process proc = new ProcessBuilder(javap, "-c", "-p", tmp.toString())
                    .redirectErrorStream(true).start();
            String out = new String(proc.getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(0, proc.waitFor(), "javap failed: " + out);
            int start = out.indexOf(" " + method + "(");
            assertTrue(start >= 0, method + " should be emitted:\n" + out);
            int end = out.indexOf("\n  public ", start + 1);
            if (end < 0) end = out.indexOf("\n  protected ", start + 1);
            if (end < 0) end = out.indexOf("\n  private ", start + 1);
            return end < 0 ? out.substring(start) : out.substring(start, end);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static byte[] mappingBytes(ClassLoader loader, String mapping) throws Exception {
        String resource = "test/" + mapping + "_JqMapping.class";
        try (var in = loader.getResourceAsStream(resource)) {
            assertNotNull(in, "generated mapping should be emitted: " + resource);
            return in.readAllBytes();
        }
    }

    @Test
    void generatedPojo_nestedMappedPojoAvoidsTree() throws Exception {
        URLClassLoader loader = compileNestPojo();
        String code = generatedMethod(mappingBytes(loader, "NestEmployee"), "appendJsonBytes");
        assertTrue(code.contains("JqMapper.appendJsonBytes"),
                "nested @JqMapped POJO should serialize via mapper.appendJsonBytes:\n" + code);
        assertFalse(code.contains("TypeConverter.toJqValue"),
                "nested @JqMapped POJO must not route through the JqValue tree:\n" + code);
    }

    @Test
    void generatedRecord_nestedMappedPojoAvoidsTree() throws Exception {
        URLClassLoader loader = compileNestPojo();
        String code = generatedMethod(mappingBytes(loader, "NestTeam"), "appendJsonBytes");
        assertTrue(code.contains("JqMapper.appendJsonBytes"),
                "nested @JqMapped POJO should serialize via mapper.appendJsonBytes:\n" + code);
        assertFalse(code.contains("TypeConverter.toJqValue"),
                "nested @JqMapped POJO must not route through the JqValue tree:\n" + code);
    }

    @Test
    void generatedPojo_nestedMappedPojoMatchesTree() throws Exception {
        URLClassLoader loader = compileNestPojo();
        Class<?> employeeClass = Class.forName("test.NestEmployee", true, loader);
        Class<?> addressClass = Class.forName("test.NestAddress", true, loader);
        JqMapper mapper = JqMapper.create();

        Object employee = employeeClass.getDeclaredConstructor().newInstance();
        employeeClass.getMethod("setName", String.class).invoke(employee, "Alice");
        employeeClass.getMethod("setAddress", addressClass)
                .invoke(employee, newNestAddress(loader, "NYC", "10001"));

        assertEquals(mapper.toJqValue(employee).toJsonString(), mapper.toJson(employee));
        assertArrayEquals(
                io.hyperfoil.tools.jjq.value.JqValues.serializeToBytes(mapper.toJqValue(employee)),
                mapper.toJsonBytes(employee));

        // Null nested POJO renders JSON null on every path
        Object noAddress = employeeClass.getDeclaredConstructor().newInstance();
        employeeClass.getMethod("setName", String.class).invoke(noAddress, "Bob");
        assertEquals(mapper.toJqValue(noAddress).toJsonString(), mapper.toJson(noAddress));
        assertArrayEquals(
                io.hyperfoil.tools.jjq.value.JqValues.serializeToBytes(mapper.toJqValue(noAddress)),
                mapper.toJsonBytes(noAddress));
        assertTrue(mapper.toJson(noAddress).contains("\"address\":null"));
    }

    @Test
    void generatedRecord_nestedMappedPojoMatchesTree() throws Exception {
        URLClassLoader loader = compileNestPojo();
        Class<?> teamClass = Class.forName("test.NestTeam", true, loader);
        Class<?> addressClass = Class.forName("test.NestAddress", true, loader);
        JqMapper mapper = JqMapper.create();

        Object team = teamClass.getDeclaredConstructor(String.class, addressClass)
                .newInstance("A", newNestAddress(loader, "NYC", "10001"));
        assertEquals(mapper.toJqValue(team).toJsonString(), mapper.toJson(team));
        assertArrayEquals(
                io.hyperfoil.tools.jjq.value.JqValues.serializeToBytes(mapper.toJqValue(team)),
                mapper.toJsonBytes(team));

        Object noLead = teamClass.getDeclaredConstructor(String.class, addressClass)
                .newInstance("B", null);
        assertArrayEquals(
                io.hyperfoil.tools.jjq.value.JqValues.serializeToBytes(mapper.toJqValue(noLead)),
                mapper.toJsonBytes(noLead));
        assertTrue(mapper.toJson(noLead).contains("\"lead\":null"));
    }

    // ---- Boxed numerics bind explicit null as null (Jackson parity) ----

    private static final String BOXED_POJO = """
            package test;

            import io.hyperfoil.tools.jjq.mapper.JqMapped;

            @JqMapped
            public class BoxedPojo {
                private Long id;
                private Integer level;
                private Double ratio;
                private Boolean active;
                private String name;
                private int count;
                private boolean flag;
                public Long getId() { return id; }
                public void setId(Long id) { this.id = id; }
                public Integer getLevel() { return level; }
                public void setLevel(Integer level) { this.level = level; }
                public Double getRatio() { return ratio; }
                public void setRatio(Double ratio) { this.ratio = ratio; }
                public Boolean getActive() { return active; }
                public void setActive(Boolean active) { this.active = active; }
                public String getName() { return name; }
                public void setName(String name) { this.name = name; }
                public int getCount() { return count; }
                public void setCount(int count) { this.count = count; }
                public boolean isFlag() { return flag; }
                public void setFlag(boolean flag) { this.flag = flag; }
            }
            """;

    private static final String BOXED_RECORD = """
            package test;

            import io.hyperfoil.tools.jjq.mapper.JqMapped;

            @JqMapped
            public record BoxedRecord(Long id, Integer level, Double ratio,
                                      Boolean active, String name, int count, boolean flag) {}
            """;

    private static final String BOXED_PLAIN = """
            package test;

            public class BoxedPlain {
                private Long id;
                private Integer level;
                private Double ratio;
                private Boolean active;
                private String name;
                private int count;
                private boolean flag;
                public Long getId() { return id; }
                public void setId(Long id) { this.id = id; }
                public Integer getLevel() { return level; }
                public void setLevel(Integer level) { this.level = level; }
                public Double getRatio() { return ratio; }
                public void setRatio(Double ratio) { this.ratio = ratio; }
                public Boolean getActive() { return active; }
                public void setActive(Boolean active) { this.active = active; }
                public String getName() { return name; }
                public void setName(String name) { this.name = name; }
                public int getCount() { return count; }
                public void setCount(int count) { this.count = count; }
                public boolean isFlag() { return flag; }
                public void setFlag(boolean flag) { this.flag = flag; }
            }
            """;

    private URLClassLoader compileBoxed() throws Exception {
        return compileSources(
                new String[]{"test.BoxedPojo", "test.BoxedRecord", "test.BoxedPlain"},
                new String[]{BOXED_POJO, BOXED_RECORD, BOXED_PLAIN});
    }

    @Test
    void generatedPojo_boxedExplicitNullBindsNull() throws Exception {
        URLClassLoader loader = compileBoxed();
        Class<?> pojoClass = Class.forName("test.BoxedPojo", true, loader);
        Class<?> recordClass = Class.forName("test.BoxedRecord", true, loader);
        Class<?> plainClass = Class.forName("test.BoxedPlain", true, loader);
        JqMapper mapper = JqMapper.create();

        JqValue nulls = JqValues.parse(
                "{\"id\":null,\"level\":null,\"ratio\":null,\"active\":null,\"name\":null}");
        for (Class<?> type : new Class<?>[]{pojoClass, plainClass}) {
            Object bound = mapper.fromJqValue(nulls, type);
            assertNull(type.getMethod("getId").invoke(bound), type + " explicit null id");
            assertNull(type.getMethod("getLevel").invoke(bound), type + " explicit null level");
            assertNull(type.getMethod("getRatio").invoke(bound), type + " explicit null ratio");
            assertNull(type.getMethod("getActive").invoke(bound), type + " explicit null active");
            assertNull(type.getMethod("getName").invoke(bound), type + " explicit null name");
        }
        Object recordBound = mapper.fromJqValue(nulls, recordClass);
        assertNull(recordClass.getMethod("id").invoke(recordBound), "record explicit null id");
        assertNull(recordClass.getMethod("level").invoke(recordBound), "record explicit null level");
        assertNull(recordClass.getMethod("ratio").invoke(recordBound), "record explicit null ratio");
        assertNull(recordClass.getMethod("active").invoke(recordBound), "record explicit null active");
        assertNull(recordClass.getMethod("name").invoke(recordBound), "record explicit null name");

        // Absent boxed keys bind null on every path as well
        JqValue empty = JqValues.parse("{}");
        for (Class<?> type : new Class<?>[]{pojoClass, plainClass}) {
            Object bound = mapper.fromJqValue(empty, type);
            assertNull(type.getMethod("getId").invoke(bound), type + " absent id");
            assertNull(type.getMethod("getLevel").invoke(bound), type + " absent level");
        }
        Object recordEmpty = mapper.fromJqValue(empty, recordClass);
        assertNull(recordClass.getMethod("id").invoke(recordEmpty), "record absent id");
        assertNull(recordClass.getMethod("level").invoke(recordEmpty), "record absent level");

        // Primitives keep zero-defaults; real values still convert
        Object pojo = mapper.fromJqValue(JqValues.parse(
                "{\"id\":7,\"level\":3,\"ratio\":1.5,\"active\":true,\"name\":\"x\","
                        + "\"count\":9,\"flag\":true}"), pojoClass);
        assertEquals(7L, pojoClass.getMethod("getId").invoke(pojo));
        assertEquals(3, pojoClass.getMethod("getLevel").invoke(pojo));
        assertEquals(1.5, pojoClass.getMethod("getRatio").invoke(pojo));
        assertEquals(Boolean.TRUE, pojoClass.getMethod("getActive").invoke(pojo));
        assertEquals(9, pojoClass.getMethod("getCount").invoke(pojo));
        assertEquals(true, pojoClass.getMethod("isFlag").invoke(pojo));

        Object zeroed = mapper.fromJqValue(
                JqValues.parse("{\"count\":null,\"flag\":null}"), pojoClass);
        assertEquals(0, pojoClass.getMethod("getCount").invoke(zeroed));
        assertEquals(false, pojoClass.getMethod("isFlag").invoke(zeroed));
    }

    // ---- Getter-placed @JsonInclude (openapi-generator style) ----

    private static final String INCL_POJO = """
            package test;

            import io.hyperfoil.tools.jjq.mapper.JqMapped;

            @JqMapped
            public class InclPojo {
                private String name;
                private String otherName;
                public String getName() { return name; }
                public void setName(String name) { this.name = name; }
                @com.fasterxml.jackson.annotation.JsonInclude(
                    com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                public String getOtherName() { return otherName; }
                public void setOtherName(String otherName) { this.otherName = otherName; }
            }
            """;

    private static final String INCL_RECORD = """
            package test;

            import io.hyperfoil.tools.jjq.mapper.JqMapped;

            @JqMapped
            public record InclRecord(String name, String otherName) {
                @com.fasterxml.jackson.annotation.JsonInclude(
                    com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                @Override
                public String otherName() { return otherName; }
            }
            """;

    @Test
    void generatedPojo_getterJsonIncludeOmitsNulls() throws Exception {
        URLClassLoader loader = compileSources(
                new String[]{"test.InclPojo", "test.InclRecord"},
                new String[]{INCL_POJO, INCL_RECORD});
        Class<?> pojoClass = Class.forName("test.InclPojo", true, loader);
        Class<?> recordClass = Class.forName("test.InclRecord", true, loader);
        JqMapper mapper = JqMapper.create();

        Object pojo = pojoClass.getDeclaredConstructor().newInstance();
        pojoClass.getMethod("setName", String.class).invoke(pojo, "x");
        String pojoJson = mapper.toJson(pojo);
        assertTrue(pojoJson.contains("\"name\":\"x\""), pojoJson);
        assertFalse(pojoJson.contains("otherName"), pojoJson);

        Object record = recordClass.getDeclaredConstructor(String.class, String.class)
                .newInstance("x", null);
        String recordJson = mapper.toJson(record);
        assertTrue(recordJson.contains("\"name\":\"x\""), recordJson);
        assertFalse(recordJson.contains("otherName"), recordJson);

        // Reflective path agrees (bridge honors accessors at runtime)
        Class<?> plainPojo = compileAndLoad("test.PlainInclPojo",
                INCL_POJO.replace("class InclPojo", "class PlainInclPojo")
                        .replace("@JqMapped\n            public class", "public class"));
        Object plain = plainPojo.getDeclaredConstructor().newInstance();
        plainPojo.getMethod("setName", String.class).invoke(plain, "x");
        assertEquals(mapper.toJqValue(plain).toJsonString(), mapper.toJson(pojo));
    }

    // ---- Precomputed key constants + exotic wire names ----

    @Test
    void generatedMapping_emitsStaticKeyConstants() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record Keyed(String firstName, int age) {}
                """;
        Class<?> recordClass = compileAndLoad("test.Keyed", source);
        byte[] mappingBytes;
        try (var in = recordClass.getClassLoader()
                .getResourceAsStream("test/Keyed_JqMapping.class")) {
            assertNotNull(in, "generated mapping should be emitted");
            mappingBytes = in.readAllBytes();
        }
        String javap = javapOf(mappingBytes);
        assertTrue(javap.contains("static final java.lang.String KEY_"),
                "quoted key String constants should be emitted:\n" + javap);
        assertTrue(javap.contains("static final byte[] KEYB_"),
                "quoted key byte constants should be emitted:\n" + javap);
    }

    @Test
    void generatedMapping_packedKeyWritesCoverAllLengthTiers() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqName;

                @JqMapped
                public record KeyLengths(
                        @JqName("a") String one,
                        @JqName("abcd") String two,
                        @JqName("abcde") String three,
                        @JqName("abcdefghijkl") String four,
                        @JqName("abcdefghijklm") String five,
                        @JqName("abcdefghijklmn") String six,
                        @JqName("x\\\"y\\\\z") String seven,
                        @JqName("café") String eight) {}
                """;
        Path outDir = Files.createTempDirectory("jjq-packed-keys");
        try {
            assertTrue(compileSource("test.KeyLengths", source, outDir));
            String generated = Files.readString(outDir.resolve("test/KeyLengths_JqMapping.java"));
            assertTrue(generated.contains("private static final int KEYB_ONE_0"), generated);
            assertTrue(generated.contains("private static final int KEYB_TWO_1"), generated);
            assertTrue(generated.contains("private static final long KEYB_THREE_0"), generated);
            assertTrue(generated.contains("private static final long KEYB_FOUR_1"), generated);
            assertTrue(generated.contains("private static final int KEYFB_ONE_0"), generated);
            assertTrue(generated.contains("private static final int KEYFB_ONE_1"), generated);
            assertTrue(generated.contains("_out.writeKey4(KEYFB_ONE_0, KEYFB_ONE_1, 5);"), generated);
            assertTrue(generated.contains("private static final long KEYFB_TWO_0"), generated);
            assertTrue(generated.contains("_out.writeKey8(KEYFB_TWO_0);"), generated);
            assertTrue(generated.contains("_out.writeKey8(KEYFB_THREE_0, KEYFB_THREE_1, 9);"), generated);
            assertTrue(generated.contains("_out.writeKey8(KEYFB_FOUR_0, KEYFB_FOUR_1, 16);"), generated);
            assertTrue(generated.contains("_out.writeKey(KEYFB_FIVE);"), generated);
            assertTrue(generated.contains("_out.writeKey(KEYFB_SIX);"), generated);
            assertTrue(generated.contains("private static final long KEYFB_SEVEN_0"), generated);
            assertTrue(generated.contains("_out.writeKey8(KEYFB_SEVEN_0, KEYFB_SEVEN_1, 11);"), generated);
            assertTrue(generated.contains("private static final long KEYFB_EIGHT_0"), generated);
            assertTrue(generated.contains("_out.writeKey8(KEYFB_EIGHT_0, KEYFB_EIGHT_1, 9);"), generated);

            try (var loader = new URLClassLoader(new URL[]{outDir.toUri().toURL()},
                    this.getClass().getClassLoader())) {
                Class<?> cls = Class.forName("test.KeyLengths", true, loader);
                var ctor = cls.getDeclaredConstructor(String.class, String.class, String.class,
                        String.class, String.class, String.class, String.class, String.class);
                Object value = ctor.newInstance("1", "2", "3", "4", "5", "6", "7", "8");
                JqMapper mapper = JqMapper.create();
                byte[] direct = mapper.toJsonBytes(value);
                assertEquals(mapper.toJqValue(value).toJsonString(),
                        new String(direct, java.nio.charset.StandardCharsets.UTF_8));
                assertEquals(value, mapper.fromJqValue(io.hyperfoil.tools.jjq.value.JqValues.parse(direct), cls));
            }
        } finally {
            deleteDir(outDir);
        }
    }

    private static String javapOf(byte[] classBytes) throws Exception {
        Path tmp = Files.createTempFile("jjq-mapping", ".class");
        try {
            Files.write(tmp, classBytes);
            String javap = Path.of(System.getProperty("java.home"), "bin", "javap").toString();
            Process proc = new ProcessBuilder(javap, "-p", tmp.toString())
                    .redirectErrorStream(true).start();
            String out = new String(proc.getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(0, proc.waitFor(), "javap failed: " + out);
            return out;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Test
    void generatedMapping_exoticWireNameSerializesCorrectly() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqName;

                @JqMapped
                public record Weird(@JqName("a\\"b\\\\c") String v) {}
                """;
        Class<?> recordClass = compileAndLoad("test.Weird", source);
        JqMapper mapper = JqMapper.create();
        Object instance = recordClass.getDeclaredConstructor(String.class).newInstance("x");

        // Both output paths must agree on the correctly escaped form
        String viaString = mapper.toJson(instance);
        byte[] viaBytes = mapper.toJsonBytes(instance);
        assertEquals(viaString,
                new String(viaBytes, java.nio.charset.StandardCharsets.UTF_8));
        // ... and the output must actually parse back to the same value
        JqValue tree = JqValues.parse(viaBytes);
        assertEquals("x", tree.getField("a\"b\\c").stringValue());
        Object back = mapper.fromJqValue(tree, recordClass);
        assertEquals(instance, back);
    }

    static volatile long serBlackhole;

    @Test
    void generatedPojo_directBytesAllocateLessThanTree() throws Exception {
        var mx = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory
                .getThreadMXBean();
        org.junit.jupiter.api.Assumptions.assumeTrue(
                mx.isThreadAllocatedMemorySupported() && mx.isThreadAllocatedMemoryEnabled());
        URLClassLoader loader = compileNestPojo();
        Class<?> employeeClass = Class.forName("test.NestEmployee", true, loader);
        Class<?> addressClass = Class.forName("test.NestAddress", true, loader);
        JqMapper mapper = JqMapper.create();

        Object employee = employeeClass.getDeclaredConstructor().newInstance();
        employeeClass.getMethod("setName", String.class).invoke(employee, "Alice");
        employeeClass.getMethod("setAddress", addressClass)
                .invoke(employee, newNestAddress(loader, "NYC", "10001"));

        for (int i = 0; i < 5_000; i++) {
            byte[] b = mapper.toJsonBytes(employee);
            serBlackhole += b.length + b[0];
            serBlackhole += io.hyperfoil.tools.jjq.value.JqValues
                    .serializeToBytes(mapper.toJqValue(employee)).length;
        }
        long id = Thread.currentThread().getId();
        long directStart = mx.getThreadAllocatedBytes(id);
        for (int i = 0; i < 20_000; i++) {
            byte[] b = mapper.toJsonBytes(employee);
            serBlackhole += b.length + b[0];
        }
        long directBytes = mx.getThreadAllocatedBytes(id) - directStart;
        long treeStart = mx.getThreadAllocatedBytes(id);
        for (int i = 0; i < 20_000; i++) {
            byte[] b = io.hyperfoil.tools.jjq.value.JqValues
                    .serializeToBytes(mapper.toJqValue(employee));
            serBlackhole += b.length + b[0];
        }
        long treeBytes = mx.getThreadAllocatedBytes(id) - treeStart;
        assertTrue(directBytes * 2 < treeBytes,
                "direct " + directBytes / 20_000 + " B/op vs tree "
                        + treeBytes / 20_000 + " B/op");
    }

    @Test
    void generatedMapping_threeLevelNesting() throws Exception {
        String l3Source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record L3(String value) {}
                """;
        String l2Source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record L2(String name, L3 inner) {}
                """;
        String l1Source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record L1(String id, L2 nested) {}
                """;

        URLClassLoader loader = compileSources(
                new String[]{"test.L3", "test.L2", "test.L1"},
                new String[]{l3Source, l2Source, l1Source});
        Class<?> l1 = Class.forName("test.L1", true, loader);
        Class<?> l2 = Class.forName("test.L2", true, loader);
        Class<?> l3 = Class.forName("test.L3", true, loader);

        JqMapper mapper = JqMapper.create();
        Object leaf = l3.getDeclaredConstructor(String.class).newInstance("deep");
        Object mid = l2.getDeclaredConstructor(String.class, l3).newInstance("mid", leaf);
        Object root = l1.getDeclaredConstructor(String.class, l2).newInstance("root", mid);

        assertEquals(mapper.toJqValue(root).toJsonString(), mapper.toJson(root));
        assertArrayEquals(
                io.hyperfoil.tools.jjq.value.JqValues.serializeToBytes(mapper.toJqValue(root)),
                mapper.toJsonBytes(root));
    }

    @Test
    void generatedMapping_enumFieldUsesFallback() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record WithStatus(String name, Status status) {
                    public enum Status { ACTIVE, INACTIVE }
                }
                """;

        Class<?> recordClass = compileAndLoad("test.WithStatus", source);
        Class<?> statusClass = Class.forName("test.WithStatus$Status", true,
                recordClass.getClassLoader());
        JqMapper mapper = JqMapper.create();

        Object active = statusClass.getEnumConstants()[0];
        Object r = recordClass.getDeclaredConstructor(String.class, statusClass)
                .newInstance("Alice", active);

        // Enum must serialize via TypeConverter (name string), not mapper recursion
        assertEquals(mapper.toJqValue(r).toJsonString(), mapper.toJson(r));
        assertTrue(mapper.toJson(r).contains("\"status\":\"ACTIVE\""));
        assertArrayEquals(
                io.hyperfoil.tools.jjq.value.JqValues.serializeToBytes(mapper.toJqValue(r)),
                mapper.toJsonBytes(r));
    }

    @Test
    void generatedMapping_sameRoundConverterResolves() throws Exception {
        // Issue #100: converter compiled in the same round has no Class object yet —
        // reading annotation.value() directly throws MirroredTypeException.
        String converterSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.ValueConverter;
                import io.hyperfoil.tools.jjq.value.JqString;
                import io.hyperfoil.tools.jjq.value.JqValue;

                public class UpperConverter implements ValueConverter<String> {
                    @Override
                    public String fromJqValue(JqValue value) {
                        return value.isNull() ? null : value.stringValue().toUpperCase();
                    }

                    @Override
                    public JqValue toJqValue(String value) {
                        return value == null ? io.hyperfoil.tools.jjq.value.JqNull.NULL : JqString.of(value.toLowerCase());
                    }
                }
                """;
        String recordSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqConverter;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record WithConv(@JqConverter(UpperConverter.class) String name) {}
                """;

        URLClassLoader loader = compileSources(
                new String[]{"test.UpperConverter", "test.WithConv"},
                new String[]{converterSource, recordSource});
        Class<?> recordClass = Class.forName("test.WithConv", true, loader);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"name\":\"hello\"}");
        Object r = mapper.fromJqValue(json, recordClass);
        assertEquals("HELLO", recordClass.getMethod("name").invoke(r));

        JqValue back = mapper.toJqValue(r);
        assertEquals("hello", back.getField("name").stringValue());
    }

    @Test
    void generatedMapping_sameRoundConverterResolvesPojo() throws Exception {
        String converterSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.ValueConverter;
                import io.hyperfoil.tools.jjq.value.JqString;
                import io.hyperfoil.tools.jjq.value.JqValue;

                public class LowerConverter implements ValueConverter<String> {
                    @Override
                    public String fromJqValue(JqValue value) {
                        return value.isNull() ? null : value.stringValue().toLowerCase();
                    }

                    @Override
                    public JqValue toJqValue(String value) {
                        return value == null ? io.hyperfoil.tools.jjq.value.JqNull.NULL : JqString.of(value.toUpperCase());
                    }
                }
                """;
        String pojoSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqConverter;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class ConvPojo {
                    @JqConverter(LowerConverter.class)
                    public String name;

                    public ConvPojo() {}
                }
                """;

        URLClassLoader loader = compileSources(
                new String[]{"test.LowerConverter", "test.ConvPojo"},
                new String[]{converterSource, pojoSource});
        Class<?> pojoClass = Class.forName("test.ConvPojo", true, loader);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"name\":\"HELLO\"}");
        Object p = mapper.fromJqValue(json, pojoClass);
        assertEquals("hello", pojoClass.getField("name").get(p));
    }

    @Test
    void generatedMapping_genericCollectionsPojo() throws Exception {
        // Issue #101: generic fields emitted illegal `Map<K,V>.class` literals.
        // The POJO path had no List/Map branches at all (every generic hit the
        // `typeName.class` default); the record Map branch compiled but dropped
        // value types (null genericType -> untyped values).
        String toolSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record Tool(String name) {}
                """;
        String pojoSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.List;
                import java.util.Map;

                @JqMapped
                public class Bundle {
                    public List<String> tags;
                    public Map<String, Tool> tools;

                    public Bundle() {}
                }
                """;

        URLClassLoader loader = compileSources(
                new String[]{"test.Tool", "test.Bundle"},
                new String[]{toolSource, pojoSource});
        Class<?> bundleClass = Class.forName("test.Bundle", true, loader);
        Class<?> toolClass = Class.forName("test.Tool", true, loader);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse(
                "{\"tags\":[\"a\",\"b\"],\"tools\":{\"hammer\":{\"name\":\"hammer\"}}}");
        Object b = mapper.fromJqValue(json, bundleClass);
        assertEquals(java.util.List.of("a", "b"), bundleClass.getField("tags").get(b));
        Object tools = bundleClass.getField("tools").get(b);
        assertInstanceOf(java.util.Map.class, tools);
        // Map values must bind as Tool records, not untyped maps (issue #101)
        Object hammer = ((java.util.Map<?, ?>) tools).get("hammer");
        assertEquals(toolClass, hammer.getClass());
        assertEquals("hammer", toolClass.getMethod("name").invoke(hammer));

        // Serialization round-trips through the same typed values
        JqValue back = mapper.toJqValue(b);
        assertEquals("a", back.getField("tags").getElement(0).stringValue());
        assertEquals("hammer", back.getField("tools").getField("hammer").getField("name").stringValue());
    }

    @Test
    void generatedMapping_genericMapRecordBindsTypedValues() throws Exception {
        String toolSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record Tool(String name) {}
                """;
        String bundleSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.Map;

                @JqMapped
                public record MapBundle(String id, Map<String, Tool> tools) {}
                """;

        URLClassLoader loader = compileSources(
                new String[]{"test.Tool", "test.MapBundle"},
                new String[]{toolSource, bundleSource});
        Class<?> bundleClass = Class.forName("test.MapBundle", true, loader);
        Class<?> toolClass = Class.forName("test.Tool", true, loader);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"id\":\"b\",\"tools\":{\"hammer\":{\"name\":\"hammer\"}}}");
        Object b = mapper.fromJqValue(json, bundleClass);
        Object tools = bundleClass.getMethod("tools").invoke(b);
        Object hammer = ((java.util.Map<?, ?>) tools).get("hammer");
        assertEquals(toolClass, hammer.getClass());
        assertEquals("hammer", toolClass.getMethod("name").invoke(hammer));
    }

    @Test
    void generatedMapping_setFieldRoundTrip() throws Exception {
        // Issue #102: Set fields previously fell to the untyped DEFAULT
        // fallback (and the old codegen couldn't even name the type).
        // Generated mappings get runtime Set support for free via TypeToken.
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.Set;

                @JqMapped
                public record WithTags(String name, Set<String> tags) {}
                """;

        Class<?> recordClass = compileAndLoad("test.WithTags", source);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"name\":\"t\",\"tags\":[\"b\",\"a\",\"b\"]}");
        Object r = mapper.fromJqValue(json, recordClass);
        assertEquals(java.util.Set.of("b", "a"), recordClass.getMethod("tags").invoke(r));

        JqValue back = mapper.toJqValue(r);
        assertInstanceOf(io.hyperfoil.tools.jjq.value.JqArray.class, back.getField("tags"));
        assertEquals(2, ((io.hyperfoil.tools.jjq.value.JqArray) back.getField("tags")).size());
        assertEquals(r, mapper.fromJqValue(back, recordClass));
    }

    @Test
    void generatedMapping_jsonPropertyRenameBinds() throws Exception {
        // Issue #103: codegen ignored bridge renames — the program and has()
        // guard used the Java name, so wire-named fields silently bound defaults.
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonProperty;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.List;

                @JqMapped
                public class RenamedPojo {
                    @JsonProperty("host-paths")
                    public List<String> hostPaths;

                    public RenamedPojo() {}
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.RenamedPojo", source);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"host-paths\":[\"/a\",\"/b\"]}");
        Object p = mapper.fromJqValue(json, pojoClass);
        assertEquals(List.of("/a", "/b"), pojoClass.getField("hostPaths").get(p));

        // Serialization emits the wire name, not the Java name
        String out = mapper.toJqValue(p).toJsonString();
        assertTrue(out.contains("\"host-paths\""), out);
        assertFalse(out.contains("hostPaths"), out);

        Object roundTripped = mapper.fromJqValue(JqValues.parse(out), pojoClass);
        assertEquals(List.of("/a", "/b"), pojoClass.getField("hostPaths").get(roundTripped));
    }

    @Test
    void generatedMapping_jsonPropertyRenameBindsRecord() throws Exception {
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonProperty;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.List;

                @JqMapped
                public record RenamedRecord(@JsonProperty("host-paths") List<String> hostPaths) {}
                """;

        Class<?> recordClass = compileAndLoad("test.RenamedRecord", source);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"host-paths\":[\"/a\"]}");
        Object r = mapper.fromJqValue(json, recordClass);
        assertEquals(List.of("/a"), recordClass.getMethod("hostPaths").invoke(r));

        String out = mapper.toJqValue(r).toJsonString();
        assertTrue(out.contains("\"host-paths\""), out);
        assertFalse(out.contains("hostPaths"), out);
    }

    @Test
    void generatedMapping_jsonbPropertyRenameBinds() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import jakarta.json.bind.annotation.JsonbProperty;

                @JqMapped
                public class JsonbRenamed {
                    @JsonbProperty("repo-paths")
                    public java.util.List<String> repoPaths;

                    public JsonbRenamed() {}
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.JsonbRenamed", source);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"repo-paths\":[\"/r\"]}");
        Object p = mapper.fromJqValue(json, pojoClass);
        assertEquals(List.of("/r"), pojoClass.getField("repoPaths").get(p));

        String out = mapper.toJqValue(p).toJsonString();
        assertTrue(out.contains("\"repo-paths\""), out);
        assertFalse(out.contains("repoPaths"), out);
    }

    @Test
    void generatedMapping_getterSuppressedStillSerializes() throws Exception {
        // Issue #104: with getters suppressed the generated serializers emitted
        // empty containers, while deser (via setters) worked. Mirrors the
        // reflection fallback ladder: suppressed/absent getter -> field read.
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonAutoDetect;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY,
                        getterVisibility = JsonAutoDetect.Visibility.NONE,
                        isGetterVisibility = JsonAutoDetect.Visibility.NONE)
                public class SuppressedPojo {
                    private String endpoint;
                    private int retries;
                    private boolean enabled;

                    public SuppressedPojo() {}

                    public void setEndpoint(String endpoint) { this.endpoint = endpoint; }
                    public void setRetries(int retries) { this.retries = retries; }
                    public void setEnabled(boolean enabled) { this.enabled = enabled; }
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.SuppressedPojo", source);
        JqMapper mapper = JqMapper.create();

        var endpointField = pojoClass.getDeclaredField("endpoint");
        endpointField.setAccessible(true);
        JqValue json = JqValues.parse("{\"endpoint\":\"https://x\",\"retries\":3,\"enabled\":true}");
        Object p = mapper.fromJqValue(json, pojoClass);
        assertEquals("https://x", endpointField.get(p));

        // Serialization must emit every field, not an empty container
        String out = mapper.toJqValue(p).toJsonString();
        assertTrue(out.contains("\"endpoint\":\"https://x\""), out);
        assertTrue(out.contains("\"retries\":3"), out);
        assertTrue(out.contains("\"enabled\":true"), out);

        Object roundTripped = mapper.fromJqValue(JqValues.parse(out), pojoClass);
        assertEquals("https://x", endpointField.get(roundTripped));
    }

    @Test
    void generatedMapping_privateFieldWithoutAccessorsDropsLikeJackson() throws Exception {
        // Runtime #95.2 Jackson parity (issue #286 review): a non-public
        // field with neither a public getter nor a public setter and no
        // explicit opt-in (no @JqField, no bridge rename) is not a property
        // on either face — ClassMapping.forClass skips it and the parity
        // gate mirrors that; binding it through a reflection handle would
        // diverge from reflection. The opt-in below keeps the handle path
        // covered: a bridge rename makes the field bind both directions.
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonProperty;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class NoAccessors {
                    private String secret = "default";
                    @JsonProperty("opted")
                    private String opted = "default";

                    public NoAccessors() {}
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.NoAccessors", source);
        JqMapper mapper = JqMapper.create();

        var secretField = pojoClass.getDeclaredField("secret");
        secretField.setAccessible(true);
        var optedField = pojoClass.getDeclaredField("opted");
        optedField.setAccessible(true);
        Object p = mapper.fromJqValue(
                JqValues.parse("{\"secret\":\"s3cr3t\",\"opted\":\"picked\"}"), pojoClass);
        // No accessors and no opt-in: dropped, never bound.
        assertEquals("default", secretField.get(p));
        // The bridge rename opts the field in: bound both ways via the
        // reflection handle, like the runtime's setAccessible fallback.
        assertEquals("picked", optedField.get(p));

        String out = mapper.toJqValue(p).toJsonString();
        assertFalse(out.contains("\"secret\""), out);
        assertTrue(out.contains("\"opted\":\"picked\""), out);
    }

    @Test
    void generatedMapping_bridgeAnyGetterSuppressesBackingField() throws Exception {
        // Issue #105: bridge method-form @JsonAnyGetter/@JsonAnySetter were
        // invisible to the processor — the any-getter was hijacked as a bean
        // getter (double emission) and the write fallback referenced an
        // undeclared F_ constant (fatal). Mirrors the reflection path (#87/#88.1).
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonAnyGetter;
                import com.fasterxml.jackson.annotation.JsonAnySetter;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.value.JqValue;
                import java.util.LinkedHashMap;
                import java.util.Map;

                @JqMapped
                public class BridgeExtras {
                    public String name;
                    private Map<String, JqValue> extras = new LinkedHashMap<>();

                    public BridgeExtras() {}

                    @JsonAnySetter
                    public void setExtra(String key, JqValue value) { extras.put(key, value); }

                    @JsonAnyGetter
                    public Map<String, JqValue> getExtras() { return extras; }
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.BridgeExtras", source);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"name\":\"t\",\"mystery\":{\"a\":1}}");
        Object p = mapper.fromJqValue(json, pojoClass);
        assertEquals("t", pojoClass.getField("name").get(p));

        // Flattened entries present, backing field never emitted (no double emission)
        String out = mapper.toJson(p);
        assertTrue(out.contains("\"mystery\""), out);
        assertFalse(out.contains("\"extras\""), out);

        Object roundTripped = mapper.fromJqValue(JqValues.parse(out), pojoClass);
        assertEquals("t", pojoClass.getField("name").get(roundTripped));
    }

    @Test
    void generatedMapping_bridgeAnyGetterSuppressesRecordComponent() throws Exception {
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonAnyGetter;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.value.JqValue;
                import java.util.Map;

                @JqMapped
                public record BridgeRec(String name, Map<String, JqValue> extras) {
                    @JsonAnyGetter
                    public Map<String, JqValue> getExtras() { return extras; }
                }
                """;

        Class<?> recordClass = compileAndLoad("test.BridgeRec", source);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"name\":\"t\",\"k\":1}");
        Object r = mapper.fromJqValue(json, recordClass);
        assertEquals("t", recordClass.getMethod("name").invoke(r));

        String out = mapper.toJqValue(r).toJsonString();
        assertTrue(out.contains("\"name\":\"t\""), out);
        assertFalse(out.contains("\"extras\""), out);
    }

    @Test
    void generatedMapping_objectFieldBindsPlainValues() throws Exception {
        // Issue #106: Object fields were bound via mapper introspection of
        // java.lang.Object (module-closure fatal). The reflection path uses
        // toJavaObject() — generated code must do the same.
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class UntypedPojo {
                    public Object artifactCache;

                    public UntypedPojo() {}
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.UntypedPojo", source);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"artifactCache\":{\"size\":10,\"tags\":[\"a\"]}}");
        Object p = mapper.fromJqValue(json, pojoClass);
        Object cache = pojoClass.getField("artifactCache").get(p);
        assertInstanceOf(java.util.Map.class, cache);
        assertEquals(10L, ((java.util.Map<?, ?>) cache).get("size"));

        // Round-trips verbatim
        JqValue back = mapper.toJqValue(p);
        assertEquals(10L, back.getField("artifactCache").getField("size").longValue());
        Object roundTripped = mapper.fromJqValue(back, pojoClass);
        assertEquals(cache, pojoClass.getField("artifactCache").get(roundTripped));
    }

    @Test
    void generatedMapping_objectFieldBindsPlainValuesRecord() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record UntypedRecord(String name, Object payload) {}
                """;

        Class<?> recordClass = compileAndLoad("test.UntypedRecord", source);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"name\":\"t\",\"payload\":{\"k\":[1,2]}}");
        Object r = mapper.fromJqValue(json, recordClass);
        assertEquals("t", recordClass.getMethod("name").invoke(r));
        Object payload = recordClass.getMethod("payload").invoke(r);
        assertInstanceOf(java.util.Map.class, payload);

        JqValue back = mapper.toJqValue(r);
        assertEquals("t", back.getField("name").stringValue());
        assertInstanceOf(io.hyperfoil.tools.jjq.value.JqObject.class,
                back.getField("payload"));
    }

    @Test
    void generatedMapping_inheritedAnySetterForwards() throws Exception {
        // Issue #107.1: the runtime finds any-methods via getMethods()
        // (inherited included); the processor only scanned declared methods,
        // so an inherited any-setter silently dropped unknown keys.
        String baseSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqAnyGetter;
                import io.hyperfoil.tools.jjq.mapper.JqAnySetter;
                import io.hyperfoil.tools.jjq.value.JqValue;
                import java.util.LinkedHashMap;
                import java.util.Map;

                public class ExtrasBase {
                    private final Map<String, JqValue> extras = new LinkedHashMap<>();

                    @JqAnySetter
                    public void setExtra(String key, JqValue value) { extras.put(key, value); }

                    @JqAnyGetter
                    public Map<String, JqValue> getExtras() { return extras; }
                }
                """;
        String subSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class ChildPojo extends ExtrasBase {
                    public String name;

                    public ChildPojo() {}
                }
                """;

        URLClassLoader loader = compileSources(
                new String[]{"test.ExtrasBase", "test.ChildPojo"},
                new String[]{baseSource, subSource});
        Class<?> pojoClass = Class.forName("test.ChildPojo", true, loader);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"name\":\"t\",\"mystery\":{\"a\":1}}");
        Object p = mapper.fromJqValue(json, pojoClass);
        assertEquals("t", pojoClass.getField("name").get(p));

        String out = mapper.toJson(p);
        assertTrue(out.contains("\"mystery\""), out);
        assertFalse(out.contains("\"extras\""), out);
    }

    @Test
    void generatedMapping_inheritedBridgeAnyMethods() throws Exception {
        // The exact isx shape: Jackson method-form marks inherited from a base.
        String baseSource = """
                package test;

                import com.fasterxml.jackson.annotation.JsonAnyGetter;
                import com.fasterxml.jackson.annotation.JsonAnySetter;
                import io.hyperfoil.tools.jjq.value.JqValue;
                import java.util.LinkedHashMap;
                import java.util.Map;

                public class JacksonExtrasBase {
                    private final Map<String, JqValue> extras = new LinkedHashMap<>();

                    @JsonAnySetter
                    public void setExtra(String key, JqValue value) { extras.put(key, value); }

                    @JsonAnyGetter
                    public Map<String, JqValue> getExtras() { return extras; }
                }
                """;
        String subSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class JacksonChild extends JacksonExtrasBase {
                    public String name;

                    public JacksonChild() {}
                }
                """;

        URLClassLoader loader = compileSources(
                new String[]{"test.JacksonExtrasBase", "test.JacksonChild"},
                new String[]{baseSource, subSource});
        Class<?> pojoClass = Class.forName("test.JacksonChild", true, loader);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"name\":\"t\",\"mystery\":{\"a\":1}}");
        Object p = mapper.fromJqValue(json, pojoClass);
        assertEquals("t", pojoClass.getField("name").get(p));

        String out = mapper.toJson(p);
        assertTrue(out.contains("\"mystery\""), out);
        assertFalse(out.contains("\"extras\""), out);
    }

    @Test
    void generatedMapping_disabledBridgeAnyMethodsDoNotRun() throws Exception {
        // Issue #257: @JsonAnyGetter(enabled = false) and @JsonAnySetter(enabled = false)
        // must be ignored by @JqMapped generated mappings.
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonAnyGetter;
                import com.fasterxml.jackson.annotation.JsonAnySetter;
                import io.hyperfoil.tools.jjq.mapper.JqIgnore;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.LinkedHashMap;
                import java.util.Map;

                @JqMapped
                public class DisabledBridgeAny {
                    public String name = "n";
                    @JqIgnore
                    public final Map<String, Object> captured = new LinkedHashMap<>();

                    public DisabledBridgeAny() {}

                    @JsonAnySetter(enabled = false)
                    public void put(String key, Object value) { captured.put(key, value); }

                    @JsonAnyGetter(enabled = false)
                    public Map<String, Object> extras() { return Map.of("k", "v"); }
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.DisabledBridgeAny", source);
        JqMapper mapper = JqMapper.create();

        Object fresh = pojoClass.getDeclaredConstructor().newInstance();
        assertEquals("{\"name\":\"n\"}", mapper.toJson(fresh));
        assertEquals("{\"name\":\"n\"}", mapper.toJqValue(fresh).toJsonString());

        String json = "{\"name\":\"n\",\"k\":\"v\"}";
        Object fromTree = mapper.fromJqValue(JqValues.parse(json), pojoClass);
        assertEquals("n", pojoClass.getField("name").get(fromTree));
        assertTrue(((Map<?, ?>) pojoClass.getField("captured").get(fromTree)).isEmpty());

        Object fromStr = mapper.fromJson(json, pojoClass);
        assertEquals("n", pojoClass.getField("name").get(fromStr));
        assertTrue(((Map<?, ?>) pojoClass.getField("captured").get(fromStr)).isEmpty());

        JqMapper strict = JqMapper.builder().failOnUnknownProperties(true).build();
        assertThrows(JqMapperException.class, () -> strict.fromJson(json, pojoClass));
    }

    @Test
    void generatedMapping_disabledBridgeAnyGetterOnBeanGetterEmitsProperty() throws Exception {
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonAnyGetter;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.LinkedHashMap;
                import java.util.Map;

                @JqMapped
                public class DisabledBeanGetterAny {
                    public String name = "n";
                    private final Map<String, Object> extras = new LinkedHashMap<>(Map.of("k", "v"));

                    public DisabledBeanGetterAny() {}

                    @JsonAnyGetter(enabled = false)
                    public Map<String, Object> getExtras() { return extras; }
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.DisabledBeanGetterAny", source);
        JqMapper mapper = JqMapper.create();
        Object fresh = pojoClass.getDeclaredConstructor().newInstance();
        assertEquals("{\"name\":\"n\",\"extras\":{\"k\":\"v\"}}", mapper.toJson(fresh));
        assertEquals("{\"name\":\"n\",\"extras\":{\"k\":\"v\"}}", mapper.toJqValue(fresh).toJsonString());
    }

    @Test
    void generatedMapping_explicitEnabledBridgeAnyMethodsStillRun() throws Exception {
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonAnyGetter;
                import com.fasterxml.jackson.annotation.JsonAnySetter;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.value.JqValue;
                import java.util.LinkedHashMap;
                import java.util.Map;

                @JqMapped
                public class ExplicitEnabledBridgeAny {
                    public String name;
                    private final Map<String, JqValue> extras = new LinkedHashMap<>();

                    public ExplicitEnabledBridgeAny() {}

                    @JsonAnySetter(enabled = true)
                    public void setExtra(String key, JqValue value) { extras.put(key, value); }

                    @JsonAnyGetter(enabled = true)
                    public Map<String, JqValue> getExtras() { return extras; }
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.ExplicitEnabledBridgeAny", source);
        JqMapper mapper = JqMapper.create();

        Object p = mapper.fromJson("{\"name\":\"n\",\"k\":\"v\"}", pojoClass);
        assertEquals("{\"name\":\"n\",\"k\":\"v\"}", mapper.toJson(p));
    }

    @Test
    void generatedMapping_subclassOverrideDisablesInheritedBridgeAnyMethods() throws Exception {
        String baseSource = """
                package test;

                import com.fasterxml.jackson.annotation.JsonAnyGetter;
                import com.fasterxml.jackson.annotation.JsonAnySetter;
                import io.hyperfoil.tools.jjq.value.JqValue;
                import java.util.LinkedHashMap;
                import java.util.Map;

                public class InheritedBridgeBase {
                    public transient final Map<String, JqValue> captured = new LinkedHashMap<>();

                    @JsonAnySetter
                    public void put(String key, JqValue value) { captured.put(key, value); }

                    @JsonAnyGetter
                    public Map<String, Object> extras() { return Map.of("k", "v"); }
                }
                """;
        String subSource = """
                package test;

                import com.fasterxml.jackson.annotation.JsonAnyGetter;
                import com.fasterxml.jackson.annotation.JsonAnySetter;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.value.JqValue;
                import java.util.Map;

                @JqMapped
                public class DisabledOverrideChild extends InheritedBridgeBase {
                    public String name = "n";

                    public DisabledOverrideChild() {}

                    @Override
                    @JsonAnySetter(enabled = false)
                    public void put(String key, JqValue value) { super.put(key, value); }

                    @Override
                    @JsonAnyGetter(enabled = false)
                    public Map<String, Object> extras() { return super.extras(); }
                }
                """;

        URLClassLoader loader = compileSources(
                new String[]{"test.InheritedBridgeBase", "test.DisabledOverrideChild"},
                new String[]{baseSource, subSource});
        Class<?> pojoClass = Class.forName("test.DisabledOverrideChild", true, loader);
        JqMapper mapper = JqMapper.create();

        Object fresh = pojoClass.getDeclaredConstructor().newInstance();
        assertEquals("{\"name\":\"n\"}", mapper.toJson(fresh));

        Object read = mapper.fromJson("{\"name\":\"n\",\"k\":\"v\"}", pojoClass);
        assertEquals("n", pojoClass.getField("name").get(read));
        assertTrue(((Map<?, ?>) pojoClass.getField("captured").get(read)).isEmpty());

        JqMapper strict = JqMapper.builder().failOnUnknownProperties(true).build();
        assertThrows(JqMapperException.class,
                () -> strict.fromJson("{\"name\":\"n\",\"k\":\"v\"}", pojoClass));
    }

    @Test
    void generatedMapping_disabledAnyMethodSkipsValidationAndAllowsActiveSibling() throws Exception {
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonAnyGetter;
                import com.fasterxml.jackson.annotation.JsonAnySetter;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.Map;

                @JqMapped
                public class DisabledPlusActiveAny {
                    public String name = "n";

                    public DisabledPlusActiveAny() {}

                    @JsonAnySetter(enabled = false)
                    public String invalidSetterSignature(int x) { return String.valueOf(x); }

                    @JsonAnyGetter(enabled = false)
                    public String invalidGetterSignature() { return "ignored"; }

                    @JsonAnyGetter
                    public Map<String, Object> activeExtras() { return Map.of("on", 2); }
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.DisabledPlusActiveAny", source);
        JqMapper mapper = JqMapper.create();
        Object fresh = pojoClass.getDeclaredConstructor().newInstance();
        assertEquals("{\"name\":\"n\",\"on\":2}", mapper.toJson(fresh));
    }

    @Test
    void generatedMapping_jsonIgnorePropertiesUndeclaredNotForwardedToAnySetter() throws Exception {
        // Issue #258: @JsonIgnoreProperties("secret") must suppress undeclared
        // "secret" from @JsonAnySetter on @JqMapped POJOs.
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonAnySetter;
                import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.LinkedHashMap;
                import java.util.Map;

                @JqMapped
                @JsonIgnoreProperties("secret")
                public class IgnoredUndeclaredPojo {
                    public String name;
                    final Map<String, Object> extras = new LinkedHashMap<>();

                    public IgnoredUndeclaredPojo() {}

                    @JsonAnySetter
                    public void put(String k, Object v) { extras.put(k, v); }

                    public Map<String, Object> extrasMap() { return extras; }
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.IgnoredUndeclaredPojo", source);
        JqMapper mapper = JqMapper.create();
        String json = "{\"name\":\"n\",\"secret\":1,\"k\":\"v\"}";

        Object fromTree = mapper.fromJqValue(JqValues.parse(json), pojoClass);
        assertEquals("n", pojoClass.getField("name").get(fromTree));
        assertEquals(Map.of("k", "v"), pojoClass.getMethod("extrasMap").invoke(fromTree));

        Object fromStr = mapper.fromJson(json, pojoClass);
        assertEquals("n", pojoClass.getField("name").get(fromStr));
        assertEquals(Map.of("k", "v"), pojoClass.getMethod("extrasMap").invoke(fromStr));
    }

    @Test
    void generatedMapping_jsonIgnorePropertiesMixedDeclaredDuplicateAndInherited() throws Exception {
        // Overlapping declared + undeclared + duplicate names must deduplicate
        // safely in _ANY_KNOWN (Set.of) and work across inheritance.
        String baseSource = """
                package test;

                import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

                @JsonIgnoreProperties("parentSecret")
                public class IgnoredBase {
                }
                """;
        String subSource = """
                package test;

                import com.fasterxml.jackson.annotation.JsonAnySetter;
                import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.LinkedHashMap;
                import java.util.Map;

                @JqMapped
                @JsonIgnoreProperties({"hidden", "secret", "secret"})
                public class IgnoredSub extends IgnoredBase {
                    public String name;
                    public String hidden;
                    final Map<String, Object> extras = new LinkedHashMap<>();

                    public IgnoredSub() {}

                    @JsonAnySetter
                    public void put(String k, Object v) { extras.put(k, v); }

                    public Map<String, Object> extrasMap() { return extras; }
                }
                """;

        URLClassLoader loader = compileSources(
                new String[]{"test.IgnoredBase", "test.IgnoredSub"},
                new String[]{baseSource, subSource});
        Class<?> pojoClass = Class.forName("test.IgnoredSub", true, loader);
        JqMapper mapper = JqMapper.create();

        String json = "{\"name\":\"n\",\"hidden\":\"x\",\"secret\":1,\"parentSecret\":2,\"k\":\"v\"}";
        Object p = mapper.fromJson(json, pojoClass);
        assertEquals("n", pojoClass.getField("name").get(p));
        assertNull(pojoClass.getField("hidden").get(p));
        assertEquals(Map.of("k", "v"), pojoClass.getMethod("extrasMap").invoke(p));
        // extras: package-private, final, accessorless — not a property on
        // either face (#95.2 parity, issue #286 review).
        assertEquals("{\"name\":\"n\"}", mapper.toJson(p));
    }

    @Test
    void generatedMapping_jsonIgnorePropertiesAllowSettersForwardsToAnySetter() throws Exception {
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonAnySetter;
                import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.LinkedHashMap;
                import java.util.Map;

                @JqMapped
                @JsonIgnoreProperties(value = "secret", allowSetters = true)
                public class AllowSettersAnyPojo {
                    public String name;
                    final Map<String, Object> extras = new LinkedHashMap<>();

                    public AllowSettersAnyPojo() {}

                    @JsonAnySetter
                    public void put(String k, Object v) { extras.put(k, v); }

                    public Map<String, Object> extrasMap() { return extras; }
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.AllowSettersAnyPojo", source);
        JqMapper mapper = JqMapper.create();
        Object p = mapper.fromJson("{\"name\":\"n\",\"secret\":1,\"k\":\"v\"}", pojoClass);
        Map<?, ?> extras = (Map<?, ?>) pojoClass.getMethod("extrasMap").invoke(p);
        assertEquals(2, extras.size(), extras.toString());
        assertEquals(1L, extras.get("secret"));
        assertEquals("v", extras.get("k"));
    }

    @Test
    void generatedMapping_jsonIgnorePropertiesUndeclaredOnRecordAndStrictMode() throws Exception {
        String recordWithAny = """
                package test;

                import com.fasterxml.jackson.annotation.JsonAnySetter;
                import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
                import io.hyperfoil.tools.jjq.mapper.JqIgnore;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.LinkedHashMap;
                import java.util.Map;

                @JqMapped
                @JsonIgnoreProperties("secret")
                public record IgnoredRecordAny(String name, @JqIgnore Map<String, Object> extras) {
                    public IgnoredRecordAny(String name, Map<String, Object> extras) {
                        this.name = name;
                        this.extras = extras != null ? extras : new LinkedHashMap<>();
                    }

                    @JsonAnySetter
                    public void put(String k, Object v) { extras.put(k, v); }
                }
                """;
        String strictRecord = """
                package test;

                import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                @JsonIgnoreProperties("secret")
                public record StrictIgnoredRecord(String name) {}
                """;
        String strictPojo = """
                package test;

                import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                @JsonIgnoreProperties("secret")
                public class StrictIgnoredPojo {
                    public String name;
                    public StrictIgnoredPojo() {}
                }
                """;

        URLClassLoader loader = compileSources(
                new String[]{"test.IgnoredRecordAny", "test.StrictIgnoredRecord", "test.StrictIgnoredPojo"},
                new String[]{recordWithAny, strictRecord, strictPojo});
        Class<?> recAnyClass = Class.forName("test.IgnoredRecordAny", true, loader);
        Class<?> strictRecClass = Class.forName("test.StrictIgnoredRecord", true, loader);
        Class<?> strictPojoClass = Class.forName("test.StrictIgnoredPojo", true, loader);

        JqMapper mapper = JqMapper.create();
        Object r = mapper.fromJson("{\"name\":\"n\",\"secret\":1,\"k\":\"v\"}", recAnyClass);
        assertEquals("n", recAnyClass.getMethod("name").invoke(r));
        assertEquals(Map.of("k", "v"), recAnyClass.getMethod("extras").invoke(r));

        JqMapper strict = JqMapper.builder().failOnUnknownProperties(true).build();
        Object sr = strict.fromJson("{\"name\":\"n\",\"secret\":1}", strictRecClass);
        assertEquals("n", strictRecClass.getMethod("name").invoke(sr));
        assertThrows(JqMapperException.class,
                () -> strict.fromJson("{\"name\":\"n\",\"secret\":1,\"bad\":2}", strictRecClass));

        Object sp = strict.fromJson("{\"name\":\"n\",\"secret\":1}", strictPojoClass);
        assertEquals("n", strictPojoClass.getField("name").get(sp));
        assertThrows(JqMapperException.class,
                () -> strict.fromJson("{\"name\":\"n\",\"secret\":1,\"bad\":2}", strictPojoClass));
    }

    @Test
    void generatedMapping_jsonIgnoreOnRecordComponent() throws Exception {
        // Issue #259: @JsonIgnore on a record component must skip both deser and ser
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonIgnore;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record IgnoredComponent(String name, @JsonIgnore String hidden, @JsonIgnore int count) {}
                """;

        Class<?> recClass = compileAndLoad("test.IgnoredComponent", source);
        JqMapper mapper = JqMapper.create();
        String json = "{\"name\":\"n\",\"hidden\":\"h\",\"count\":7}";

        Object fromTree = mapper.fromJqValue(JqValues.parse(json), recClass);
        assertEquals("n", recClass.getMethod("name").invoke(fromTree));
        assertNull(recClass.getMethod("hidden").invoke(fromTree));
        assertEquals(0, recClass.getMethod("count").invoke(fromTree));

        // DirectReader path
        Object fromStr = mapper.fromJson(json, recClass);
        assertEquals("n", recClass.getMethod("name").invoke(fromStr));
        assertNull(recClass.getMethod("hidden").invoke(fromStr));
        assertEquals(0, recClass.getMethod("count").invoke(fromStr));

        // Positional fast path (only non-ignored key present)
        Object pos = mapper.fromJqValue(JqValues.parse("{\"name\":\"n\"}"), recClass);
        assertEquals("n", recClass.getMethod("name").invoke(pos));
        assertNull(recClass.getMethod("hidden").invoke(pos));
        assertEquals(0, recClass.getMethod("count").invoke(pos));

        // Serialization omits ignored components across all emitters
        Object instance = recClass.getDeclaredConstructor(String.class, String.class, int.class)
                .newInstance("n", "h", 7);
        assertEquals("{\"name\":\"n\"}", mapper.toJson(instance));
        assertEquals("{\"name\":\"n\"}", new String(mapper.toJsonBytes(instance),
                java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("{\"name\":\"n\"}", mapper.toJqValue(instance).toJsonString());

        // Strict mode allows ignored component keys and rejects truly unknown ones
        JqMapper strict = JqMapper.builder().failOnUnknownProperties(true).build();
        Object strictRead = strict.fromJson(json, recClass);
        assertEquals("n", recClass.getMethod("name").invoke(strictRead));
        assertNull(recClass.getMethod("hidden").invoke(strictRead));
        assertThrows(JqMapperException.class,
                () -> strict.fromJson("{\"name\":\"n\",\"bad\":1}", recClass));
    }

    @Test
    void generatedMapping_jsonIgnoreOnPojoFields() throws Exception {
        // Issue #259: @JsonIgnore on POJO fields (public & private with accessors)
        String anyPojoSource = """
                package test;

                import com.fasterxml.jackson.annotation.JsonAnySetter;
                import com.fasterxml.jackson.annotation.JsonIgnore;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.LinkedHashMap;
                import java.util.Map;

                @JqMapped
                public class IgnoredFieldAnyPojo {
                    public String name;
                    @JsonIgnore
                    public String hidden = "init";
                    @JsonIgnore
                    private String secret = "keep";
                    final Map<String, Object> extras = new LinkedHashMap<>();

                    public IgnoredFieldAnyPojo() {}

                    public String getSecret() { return secret; }
                    public void setSecret(String secret) { this.secret = secret; }

                    @JsonAnySetter
                    public void put(String k, Object v) { extras.put(k, v); }

                    public Map<String, Object> extrasMap() { return extras; }
                }
                """;
        String strictPojoSource = """
                package test;

                import com.fasterxml.jackson.annotation.JsonIgnore;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class IgnoredFieldStrictPojo {
                    public String name;
                    @JsonIgnore
                    public String hidden = "init";

                    public IgnoredFieldStrictPojo() {}
                }
                """;

        URLClassLoader loader = compileSources(
                new String[]{"test.IgnoredFieldAnyPojo", "test.IgnoredFieldStrictPojo"},
                new String[]{anyPojoSource, strictPojoSource});
        Class<?> anyPojoClass = Class.forName("test.IgnoredFieldAnyPojo", true, loader);
        Class<?> strictPojoClass = Class.forName("test.IgnoredFieldStrictPojo", true, loader);

        JqMapper mapper = JqMapper.create();
        String json = "{\"name\":\"n\",\"hidden\":\"x\",\"secret\":\"y\",\"k\":\"v\"}";
        Object p = mapper.fromJqValue(JqValues.parse(json), anyPojoClass);
        assertEquals("n", anyPojoClass.getField("name").get(p));
        assertEquals("init", anyPojoClass.getField("hidden").get(p));
        assertEquals("keep", anyPojoClass.getMethod("getSecret").invoke(p));
        assertEquals(Map.of("k", "v"), anyPojoClass.getMethod("extrasMap").invoke(p));
        // The package-private final extras field has no accessors and no
        // opt-in: runtime #95.2 parity (issue #286 review) drops it from
        // serialization too — only the any-setter map keeps the data.
        assertEquals("{\"name\":\"n\"}", mapper.toJson(p));
        assertEquals("{\"name\":\"n\"}", new String(mapper.toJsonBytes(p),
                java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("{\"name\":\"n\"}", mapper.toJqValue(p).toJsonString());

        // DirectReader + strict mode on POJO without any-setter
        Object direct = mapper.fromJson("{\"name\":\"n\",\"hidden\":\"x\"}", strictPojoClass);
        assertEquals("n", strictPojoClass.getField("name").get(direct));
        assertEquals("init", strictPojoClass.getField("hidden").get(direct));
        assertEquals("{\"name\":\"n\"}", mapper.toJson(direct));

        JqMapper strict = JqMapper.builder().failOnUnknownProperties(true).build();
        Object sp = strict.fromJson("{\"name\":\"n\",\"hidden\":\"x\"}", strictPojoClass);
        assertEquals("n", strictPojoClass.getField("name").get(sp));
        assertEquals("init", strictPojoClass.getField("hidden").get(sp));
        assertThrows(JqMapperException.class,
                () -> strict.fromJson("{\"name\":\"n\",\"bad\":1}", strictPojoClass));
    }

    @Test
    void generatedMapping_jsonIgnoreFalseDoesNotIgnore() throws Exception {
        String recSource = """
                package test;

                import com.fasterxml.jackson.annotation.JsonIgnore;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record NotIgnoredRec(String name, @JsonIgnore(false) String visible) {}
                """;
        String pojoSource = """
                package test;

                import com.fasterxml.jackson.annotation.JsonIgnore;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class NotIgnoredPojo {
                    public String name;
                    @JsonIgnore(false)
                    public String visible;

                    public NotIgnoredPojo() {}
                }
                """;

        URLClassLoader loader = compileSources(
                new String[]{"test.NotIgnoredRec", "test.NotIgnoredPojo"},
                new String[]{recSource, pojoSource});
        Class<?> recClass = Class.forName("test.NotIgnoredRec", true, loader);
        Class<?> pojoClass = Class.forName("test.NotIgnoredPojo", true, loader);

        JqMapper mapper = JqMapper.create();
        String json = "{\"name\":\"n\",\"visible\":\"v\"}";

        Object r = mapper.fromJson(json, recClass);
        assertEquals("v", recClass.getMethod("visible").invoke(r));
        assertEquals(json, mapper.toJson(r));

        Object p = mapper.fromJson(json, pojoClass);
        assertEquals("v", pojoClass.getField("visible").get(p));
        assertEquals(json, mapper.toJson(p));
    }

    @Test
    void generatedMapping_jsonIncludeNonEmptyOmits() throws Exception {
        // Issue #107.2: bridged @JsonInclude was never resolved, so all three
        // serializers emitted every field unconditionally.
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonInclude;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class IncludePojo {
                    public String name;
                    @JsonInclude(JsonInclude.Include.NON_EMPTY)
                    public String email;
                    @JsonInclude(JsonInclude.Include.NON_NULL)
                    public String phone;

                    public IncludePojo() {}
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.IncludePojo", source);
        JqMapper mapper = JqMapper.create();

        Object p = pojoClass.getDeclaredConstructor().newInstance();
        pojoClass.getField("name").set(p, "t");
        pojoClass.getField("email").set(p, "");
        // phone stays null

        String treeOut = mapper.toJqValue(p).toJsonString();
        assertTrue(treeOut.contains("\"name\":\"t\""), treeOut);
        assertFalse(treeOut.contains("email"), treeOut);
        assertFalse(treeOut.contains("phone"), treeOut);

        String jsonOut = mapper.toJson(p);
        assertFalse(jsonOut.contains("email"), jsonOut);
        assertFalse(jsonOut.contains("phone"), jsonOut);

        String bytesOut = new String(mapper.toJsonBytes(p), java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(bytesOut.contains("email"), bytesOut);
        assertFalse(bytesOut.contains("phone"), bytesOut);
    }

    @Test
    void generatedMapping_jsonIncludeNonNullOmitsRecord() throws Exception {
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonInclude;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record IncludeRecord(String name,
                        @JsonInclude(JsonInclude.Include.NON_NULL) String nick) {}
                """;

        Class<?> recordClass = compileAndLoad("test.IncludeRecord", source);
        JqMapper mapper = JqMapper.create();

        Object r = recordClass.getDeclaredConstructor(String.class, String.class)
                .newInstance("t", null);
        String out = mapper.toJqValue(r).toJsonString();
        assertTrue(out.contains("\"name\":\"t\""), out);
        assertFalse(out.contains("nick"), out);
        assertEquals(out, mapper.toJson(r));
    }

    @Test
    void generatedMapping_nonEmptyPrivateFieldCompiles() throws Exception {
        // Issue #108: NON_EMPTY guards emitted `!cast-expr.isEmpty()` — the `!`
        // negated the cast instead of the test. Only triggers when the read
        // expression is a cast (private field reflection fallback).
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonInclude;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class NonEmptyPrivate {
                    @JsonInclude(JsonInclude.Include.NON_EMPTY)
                    private String apiKey;

                    public NonEmptyPrivate() {}

                    public void setApiKey(String apiKey) { this.apiKey = apiKey; }
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.NonEmptyPrivate", source);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"apiKey\":\"k123\"}");
        Object p = mapper.fromJqValue(json, pojoClass);
        var field = pojoClass.getDeclaredField("apiKey");
        field.setAccessible(true);
        assertEquals("k123", field.get(p));

        String out = mapper.toJqValue(p).toJsonString();
        assertTrue(out.contains("\"apiKey\":\"k123\""), out);

        Object empty = pojoClass.getDeclaredConstructor().newInstance();
        field.set(empty, "");
        assertEquals("{}", mapper.toJqValue(empty).toJsonString());
    }

    @Test
    void generatedMapping_primitiveInclusionGuards() throws Exception {
        // Issue #109: guards compared primitives to null (uncompilable); parity
        // with shouldInclude means primitives are unconditional under
        // NON_NULL/NON_EMPTY (boxed values are never null/empty).
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonInclude;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                @JsonInclude(JsonInclude.Include.NON_EMPTY)
                public class PrimitiveInclusion {
                    public boolean licenseConsent;
                    public int retries;
                    public double ratio;
                    public String name;

                    public PrimitiveInclusion() {}
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.PrimitiveInclusion", source);
        JqMapper mapper = JqMapper.create();

        Object p = pojoClass.getDeclaredConstructor().newInstance();
        pojoClass.getField("name").set(p, "t");
        String out = mapper.toJqValue(p).toJsonString();
        assertTrue(out.contains("\"name\":\"t\""), out);
        assertTrue(out.contains("\"licenseConsent\":false"), out);
        assertTrue(out.contains("\"retries\":0"), out);

        Object on = pojoClass.getDeclaredConstructor().newInstance();
        pojoClass.getField("licenseConsent").setBoolean(on, true);
        pojoClass.getField("retries").setInt(on, 3);
        pojoClass.getField("name").set(on, "t");
        String onTree = mapper.toJqValue(on).toJsonString();
        assertTrue(onTree.contains("\"licenseConsent\":true"), onTree);
        assertTrue(onTree.contains("\"retries\":3"), onTree);
        assertEquals(onTree, mapper.toJson(on));
        assertEquals(onTree, new String(mapper.toJsonBytes(on),
                java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void generatedMapping_primitiveInclusionGuardsRecord() throws Exception {
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonInclude;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                @JsonInclude(JsonInclude.Include.NON_EMPTY)
                public record PrimRec(boolean flag, int count, String name) {}
                """;

        Class<?> recordClass = compileAndLoad("test.PrimRec", source);
        JqMapper mapper = JqMapper.create();

        Object r = recordClass.getDeclaredConstructor(boolean.class, int.class, String.class)
                .newInstance(false, 0, "t");
        String out = mapper.toJqValue(r).toJsonString();
        assertTrue(out.contains("\"name\":\"t\""), out);
        assertTrue(out.contains("\"flag\":false"), out);
        assertTrue(out.contains("\"count\":0"), out);
        assertEquals(out, mapper.toJson(r));
    }

    @Test
    void converterWithoutNoArgCtor_failsWithNamedError() {
        // Issue #110: a converter that cannot be constructed must fail the
        // build with a named error, not a raw javac error in generated code.
        javax.tools.JavaFileObject converter = com.google.testing.compile.JavaFileObjects
                .forSourceString("test.ArgConverter", """
                        package test;

                        import io.hyperfoil.tools.jjq.mapper.ValueConverter;
                        import io.hyperfoil.tools.jjq.value.JqString;
                        import io.hyperfoil.tools.jjq.value.JqValue;

                        public class ArgConverter implements ValueConverter<String> {
                            public ArgConverter(String arg) {}

                            @Override
                            public String fromJqValue(JqValue value) { return "x"; }

                            @Override
                            public JqValue toJqValue(String value) { return JqString.of(value); }
                        }
                        """);
        javax.tools.JavaFileObject record = com.google.testing.compile.JavaFileObjects
                .forSourceString("test.WithArgConv", """
                        package test;

                        import io.hyperfoil.tools.jjq.mapper.JqConverter;
                        import io.hyperfoil.tools.jjq.mapper.JqMapped;

                        @JqMapped
                        public record WithArgConv(@JqConverter(ArgConverter.class) String name) {}
                        """);
        com.google.testing.compile.Compilation compilation = com.google.testing.compile.Compiler.javac()
                .withProcessors(new JqMapperProcessor())
                .compile(converter, record);
        com.google.testing.compile.CompilationSubject.assertThat(compilation).failed();
        com.google.testing.compile.CompilationSubject.assertThat(compilation)
                .hadErrorContaining(
                    "Converter test.ArgConverter must have an accessible no-arg constructor");
    }

    @Test
    void abstractConverter_failsWithNamedError() {
        javax.tools.JavaFileObject converter = com.google.testing.compile.JavaFileObjects
                .forSourceString("test.AbstractConverter", """
                        package test;

                        import io.hyperfoil.tools.jjq.mapper.ValueConverter;
                        import io.hyperfoil.tools.jjq.value.JqValue;

                        public abstract class AbstractConverter implements ValueConverter<String> {
                            @Override
                            public String fromJqValue(JqValue value) { return "x"; }
                        }
                        """);
        javax.tools.JavaFileObject record = com.google.testing.compile.JavaFileObjects
                .forSourceString("test.WithAbstractConv", """
                        package test;

                        import io.hyperfoil.tools.jjq.mapper.JqConverter;
                        import io.hyperfoil.tools.jjq.mapper.JqMapped;

                        @JqMapped
                        public record WithAbstractConv(@JqConverter(AbstractConverter.class) String name) {}
                        """);
        com.google.testing.compile.Compilation compilation = com.google.testing.compile.Compiler.javac()
                .withProcessors(new JqMapperProcessor())
                .compile(converter, record);
        com.google.testing.compile.CompilationSubject.assertThat(compilation).failed();
        com.google.testing.compile.CompilationSubject.assertThat(compilation)
                .hadErrorContaining("Converter test.AbstractConverter must be a concrete class");
    }

    @Test
    void generatedMapping_jqNameBinds() throws Exception {
        // Issue #111: native wire names end to end (no bridge needed).
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqName;
                import java.util.List;

                @JqMapped
                public record NamedRecord(@JqName("host-paths") List<String> hostPaths, String name) {}
                """;

        Class<?> recordClass = compileAndLoad("test.NamedRecord", source);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"host-paths\":[\"/a\"],\"name\":\"t\"}");
        Object r = mapper.fromJqValue(json, recordClass);
        assertEquals(List.of("/a"), recordClass.getMethod("hostPaths").invoke(r));

        String out = mapper.toJqValue(r).toJsonString();
        assertTrue(out.contains("\"host-paths\":[\"/a\"]"), out);
        assertFalse(out.contains("hostPaths"), out);

        Object roundTripped = mapper.fromJqValue(JqValues.parse(out), recordClass);
        assertEquals(r, roundTripped);
    }

    @Test
    void generatedMapping_jqNameBindsPojo() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqName;
                import java.util.List;

                @JqMapped
                public class NamedPojo {
                    @JqName("host-paths")
                    public List<String> hostPaths;

                    public NamedPojo() {}
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.NamedPojo", source);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"host-paths\":[\"/a\",\"/b\"]}");
        Object p = mapper.fromJqValue(json, pojoClass);
        assertEquals(List.of("/a", "/b"), pojoClass.getField("hostPaths").get(p));

        String out = mapper.toJqValue(p).toJsonString();
        assertTrue(out.contains("\"host-paths\""), out);
        assertFalse(out.contains("hostPaths"), out);
    }

    @Test
    void generatedMapping_jqNamePrivateFieldsWithoutAccessorsOptIn() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqName;

                @JqMapped
                public class NamedPrivate {
                    @JqName("host-routes")
                    private Object hostRoutes;
                    @JqName("label")
                    private String label;
                    @JqName("")
                    private String implicit = "init";
                    @JqName("with-accessors")
                    private Object withAccessors;
                    private String secret = "default";

                    public NamedPrivate() {}

                    public Object getWithAccessors() { return withAccessors; }
                    public void setWithAccessors(Object v) { withAccessors = v; }
                    Object hostRoutes() { return hostRoutes; }
                    String label() { return label; }
                    String implicit() { return implicit; }
                }
                """;
        Class<?> pojoClass = compileAndLoad("test.NamedPrivate", source);
        var hostRoutes = pojoClass.getDeclaredField("hostRoutes");
        hostRoutes.setAccessible(true);
        var label = pojoClass.getDeclaredField("label");
        label.setAccessible(true);
        var implicit = pojoClass.getDeclaredField("implicit");
        implicit.setAccessible(true);
        var withAccessors = pojoClass.getDeclaredField("withAccessors");
        withAccessors.setAccessible(true);
        var secret = pojoClass.getDeclaredField("secret");
        secret.setAccessible(true);

        JqMapper generated = JqMapper.create();
        JqMapper reflection = JqMapper.builder().generatedMappingsEnabled(false).build();
        for (JqMapper mapper : List.of(generated, reflection)) {
            String json = "{\"host-routes\":{\"a\":1},\"label\":\"x\","
                    + "\"implicit\":\"changed\",\"with-accessors\":[1],"
                    + "\"secret\":\"leaked\"}";
            Object p = mapper.fromJqValue(JqValues.parse(json), pojoClass);
            assertEquals(Map.of("a", 1L), hostRoutes.get(p));
            assertEquals("x", label.get(p));
            assertEquals("changed", implicit.get(p));
            assertEquals(List.of(1L), withAccessors.get(p));
            assertEquals("default", secret.get(p));
            String out = mapper.toJqValue(p).toJsonString();
            assertTrue(out.contains("\"host-routes\":{\"a\":1}"), out);
            assertTrue(out.contains("\"label\":\"x\""), out);
            assertTrue(out.contains("\"implicit\":\"changed\""), out);
            assertTrue(out.contains("\"with-accessors\":[1]"), out);
            assertFalse(out.contains("secret"), out);
        }
    }

    @Test
    void generatedMapping_jqNameConflictsWithJqField() throws Exception {
        javax.tools.JavaFileObject source = com.google.testing.compile.JavaFileObjects
                .forSourceString("test.Conflicting", """
                        package test;

                        import io.hyperfoil.tools.jjq.mapper.JqField;
                        import io.hyperfoil.tools.jjq.mapper.JqMapped;
                        import io.hyperfoil.tools.jjq.mapper.JqName;

                        @JqMapped
                        public record Conflicting(@JqField(".custom") @JqName("other") String name) {}
                        """);
        com.google.testing.compile.Compilation compilation = com.google.testing.compile.Compiler.javac()
                .withProcessors(new JqMapperProcessor())
                .compile(source);
        com.google.testing.compile.CompilationSubject.assertThat(compilation).failed();
        com.google.testing.compile.CompilationSubject.assertThat(compilation)
                .hadErrorContaining("@JqName and @JqField conflict");
    }

    @Test
    void generatedMapping_jqNameEnumConstants() throws Exception {
        // Issue #112: enum fields delegate to the runtime wire-name lookup,
        // so no codegen change is needed — this pins that end to end.
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqName;

                @JqMapped
                public record WithAccount(String name, AccountType account) {
                    public enum AccountType {
                        @JqName("api-key") API_KEY,
                        OAUTH
                    }
                }
                """;

        Class<?> recordClass = compileAndLoad("test.WithAccount", source);
        Class<?> accountType = Class.forName("test.WithAccount$AccountType", true,
                recordClass.getClassLoader());
        JqMapper mapper = JqMapper.create();

        @SuppressWarnings({"unchecked", "rawtypes"})
        Object apiKey = Enum.valueOf((Class<Enum>) accountType, "API_KEY");
        Object r = recordClass.getDeclaredConstructor(String.class, accountType)
                .newInstance("t", apiKey);
        String out = mapper.toJqValue(r).toJsonString();
        assertTrue(out.contains("\"account\":\"api-key\""), out);

        Object back = mapper.fromJqValue(JqValues.parse("{\"name\":\"t\",\"account\":\"api-key\"}"),
                recordClass);
        assertEquals(apiKey, recordClass.getMethod("account").invoke(back));
    }

    @Test
    void generatedMapping_writeOnlySkipsSerialization() throws Exception {
        // Issue #113: native direction control end to end.
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqAccess;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqName;

                @JqMapped
                public record LegacyRecord(
                        @JqAccess(JqAccess.Access.WRITE_ONLY) @JqName("host-path") String hostPath,
                        String name) {}
                """;

        Class<?> recordClass = compileAndLoad("test.LegacyRecord", source);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"host-path\":\"/old\",\"name\":\"t\"}");
        Object r = mapper.fromJqValue(json, recordClass);
        assertEquals("/old", recordClass.getMethod("hostPath").invoke(r));

        String out = mapper.toJqValue(r).toJsonString();
        assertFalse(out.contains("host-path"), out);
        assertTrue(out.contains("\"name\":\"t\""), out);
        assertEquals(out, mapper.toJson(r));
    }

    @Test
    void generatedMapping_readOnlySkipsDeserialization() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqAccess;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class ReadOnlyPojo {
                    @JqAccess(JqAccess.Access.READ_ONLY)
                    public String computed;
                    public String name;

                    public ReadOnlyPojo() {}
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.ReadOnlyPojo", source);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"computed\":\"x\",\"name\":\"t\"}");
        Object p = mapper.fromJqValue(json, pojoClass);
        assertNull(pojoClass.getField("computed").get(p));
        assertEquals("t", pojoClass.getField("name").get(p));

        pojoClass.getField("computed").set(p, "c");
        String out = mapper.toJqValue(p).toJsonString();
        assertTrue(out.contains("\"computed\":\"c\""), out);
    }

    @Test
    void generatedMapping_nativeAccessBeatsBridge() throws Exception {
        // Native @JqAccess wins over @JsonProperty(access): bridge says
        // WRITE_ONLY (skip ser) but native READ_ONLY applies (skip deser).
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonProperty;
                import io.hyperfoil.tools.jjq.mapper.JqAccess;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class AccessPriority {
                    @JqAccess(JqAccess.Access.READ_ONLY)
                    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
                    public String field;

                    public AccessPriority() {}
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.AccessPriority", source);
        JqMapper mapper = JqMapper.create();

        Object p = mapper.fromJqValue(JqValues.parse("{\"field\":\"x\"}"), pojoClass);
        assertNull(pojoClass.getField("field").get(p));

        pojoClass.getField("field").set(p, "c");
        assertTrue(mapper.toJqValue(p).toJsonString().contains("\"field\":\"c\""));
    }

    @Test
    void generatedMapping_nativeVisibilitySuppressesGetters() throws Exception {
        // Issue #114: native "bind fields, ignore getters" end to end. The
        // throwing getters prove binding never touches them.
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqVisibility;

                @JqMapped
                @JqVisibility(getters = JqVisibility.Visibility.NONE,
                        isGetters = JqVisibility.Visibility.NONE)
                public class NativeFieldsOnly {
                    private String apiKey;
                    private boolean active;

                    public NativeFieldsOnly() {}

                    public void setApiKey(String apiKey) { this.apiKey = apiKey; }
                    public void setActive(boolean active) { this.active = active; }

                    public String getApiKey() {
                        throw new AssertionError("smart getter must not be bound");
                    }

                    public boolean isActive() {
                        throw new AssertionError("smart is-getter must not be bound");
                    }
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.NativeFieldsOnly", source);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"apiKey\":\"k\",\"active\":true}");
        Object p = mapper.fromJqValue(json, pojoClass);
        String out = mapper.toJqValue(p).toJsonString();
        assertTrue(out.contains("\"apiKey\":\"k\""), out);
        assertTrue(out.contains("\"active\":true"), out);
        assertEquals(out, mapper.toJson(p));
    }

    @Test
    void generatedMapping_bridgeNoneStillSuppressesWithNativeAny() throws Exception {
        // Composition: native ANY (default) leaves the bridge NONE effective.
        String source = """
                package test;

                import com.fasterxml.jackson.annotation.JsonAutoDetect;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY,
                        getterVisibility = JsonAutoDetect.Visibility.NONE,
                        isGetterVisibility = JsonAutoDetect.Visibility.NONE)
                public class BridgeStillSuppresses {
                    private String apiKey;

                    public BridgeStillSuppresses() {}

                    public void setApiKey(String apiKey) { this.apiKey = apiKey; }

                    public String getApiKey() {
                        throw new AssertionError("suppressed getter must not be bound");
                    }
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.BridgeStillSuppresses", source);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"apiKey\":\"k\"}");
        Object p = mapper.fromJqValue(json, pojoClass);
        assertTrue(mapper.toJqValue(p).toJsonString().contains("\"apiKey\":\"k\""));
    }

    @Test
    void generatedMapping_nonDefaultBoxed() throws Exception {
        // Boxed ""/0/false must be excluded like the reflection path
        // (FieldMapping.shouldInclude), not just nulls.
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqInclude;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.math.BigDecimal;

                @JqMapped
                @JqInclude(JqInclude.Include.NON_DEFAULT)
                public record BoxedDefaults(String name, Integer count, Boolean flag,
                        Double ratio, Character grade, BigDecimal amount) {}
                """;

        Class<?> recordClass = compileAndLoad("test.BoxedDefaults", source);
        JqMapper mapper = JqMapper.create();

        var ctor = recordClass.getDeclaredConstructor(String.class, Integer.class, Boolean.class,
                Double.class, Character.class, java.math.BigDecimal.class);
        Object defaults = ctor.newInstance("", 0, false, 0.0, '\0', java.math.BigDecimal.ZERO);
        assertEquals("{}", mapper.toJqValue(defaults).toJsonString());

        Object present = ctor.newInstance("t", 3, true, 2.5, 'A', java.math.BigDecimal.TEN);
        String out = mapper.toJqValue(present).toJsonString();
        for (String key : new String[]{"name", "count", "flag", "ratio", "grade", "amount"}) {
            assertTrue(out.contains("\"" + key + "\""), out);
        }
        assertEquals(out, mapper.toJson(present));
    }

    @Test
    void generatedMapping_nonDefaultBoxedPojo() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqInclude;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                @JqInclude(JqInclude.Include.NON_DEFAULT)
                public class BoxedPojo {
                    public String name;
                    public Integer count;
                    public Boolean flag;

                    public BoxedPojo() {}
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.BoxedPojo", source);
        JqMapper mapper = JqMapper.create();

        Object p = pojoClass.getDeclaredConstructor().newInstance();
        pojoClass.getField("name").set(p, "");
        pojoClass.getField("count").set(p, 0);
        pojoClass.getField("flag").set(p, false);
        assertEquals("{}", mapper.toJqValue(p).toJsonString());

        pojoClass.getField("count").set(p, 7);
        String out = mapper.toJqValue(p).toJsonString();
        assertTrue(out.contains("\"count\":7"), out);
        assertFalse(out.contains("\"name\""), out);
        assertFalse(out.contains("\"flag\""), out);
        assertEquals(out, mapper.toJson(p));
        assertEquals(out, new String(mapper.toJsonBytes(p),
                java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void generatedMapping_interfaceDefaultAnyMethods() throws Exception {
        // Interface default any-methods resolve like inherited ones
        // (first mark per role wins).
        String ifaceSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqAnyGetter;
                import io.hyperfoil.tools.jjq.mapper.JqAnySetter;
                import io.hyperfoil.tools.jjq.value.JqValue;
                import java.util.Map;

                public interface ExtrasIface {
                    @JqAnySetter
                    default void setExtra(String key, JqValue value) { extrasMap().put(key, value); }

                    @JqAnyGetter
                    default Map<String, JqValue> getExtras() { return extrasMap(); }

                    Map<String, JqValue> extrasMap();
                }
                """;
        String implSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.value.JqValue;
                import java.util.LinkedHashMap;
                import java.util.Map;

                @JqMapped
                public class IfaceImpl implements ExtrasIface {
                    public String name;
                    private final Map<String, JqValue> extras = new LinkedHashMap<>();

                    public IfaceImpl() {}

                    @Override
                    public Map<String, JqValue> extrasMap() { return extras; }
                }
                """;

        URLClassLoader loader = compileSources(
                new String[]{"test.ExtrasIface", "test.IfaceImpl"},
                new String[]{ifaceSource, implSource});
        Class<?> pojoClass = Class.forName("test.IfaceImpl", true, loader);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"name\":\"t\",\"mystery\":{\"a\":1}}");
        Object p = mapper.fromJqValue(json, pojoClass);
        assertEquals("t", pojoClass.getField("name").get(p));

        String out = mapper.toJson(p);
        assertTrue(out.contains("\"mystery\""), out);
        assertFalse(out.contains("\"extras\""), out);
    }

    @Test
    void generatedMapping_interfaceDefaultBridgeAnyMethods() throws Exception {
        String ifaceSource = """
                package test;

                import com.fasterxml.jackson.annotation.JsonAnyGetter;
                import com.fasterxml.jackson.annotation.JsonAnySetter;
                import io.hyperfoil.tools.jjq.value.JqValue;
                import java.util.Map;

                public interface JacksonExtrasIface {
                    @JsonAnySetter
                    default void setExtra(String key, JqValue value) { extrasMap().put(key, value); }

                    @JsonAnyGetter
                    default Map<String, JqValue> getExtras() { return extrasMap(); }

                    Map<String, JqValue> extrasMap();
                }
                """;
        String implSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.value.JqValue;
                import java.util.LinkedHashMap;
                import java.util.Map;

                @JqMapped
                public class JacksonIfaceImpl implements JacksonExtrasIface {
                    public String name;
                    private final Map<String, JqValue> extras = new LinkedHashMap<>();

                    public JacksonIfaceImpl() {}

                    @Override
                    public Map<String, JqValue> extrasMap() { return extras; }
                }
                """;

        URLClassLoader loader = compileSources(
                new String[]{"test.JacksonExtrasIface", "test.JacksonIfaceImpl"},
                new String[]{ifaceSource, implSource});
        Class<?> pojoClass = Class.forName("test.JacksonIfaceImpl", true, loader);
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"name\":\"t\",\"mystery\":{\"a\":1}}");
        Object p = mapper.fromJqValue(json, pojoClass);
        assertEquals("t", pojoClass.getField("name").get(p));

        String out = mapper.toJson(p);
        assertTrue(out.contains("\"mystery\""), out);
        assertFalse(out.contains("\"extras\""), out);
    }

    @Test
    void generatedMapping_sortedAndEnumSets() throws Exception {
        // Sorted/enum sets flow through the TypeToken path with no codegen change.
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.EnumSet;
                import java.util.SortedSet;

                @JqMapped
                public record SortedRec(SortedSet<String> tags, EnumSet<Level> levels) {
                    public enum Level { LOW, HIGH }
                }
                """;

        Class<?> recordClass = compileAndLoad("test.SortedRec", source);
        Class<?> levelClass = Class.forName("test.SortedRec$Level", true,
                recordClass.getClassLoader());
        JqMapper mapper = JqMapper.create();

        JqValue json = JqValues.parse("{\"tags\":[\"b\",\"a\",\"b\"],\"levels\":[\"HIGH\",\"LOW\"]}");
        Object r = mapper.fromJqValue(json, recordClass);
        assertEquals(java.util.List.of("a", "b"),
                new java.util.ArrayList<>((java.util.Set<?>) recordClass.getMethod("tags").invoke(r)));

        Object back = mapper.fromJqValue(mapper.toJqValue(r), recordClass);
        assertEquals(r, back);
    }

    @Test
    void generatedMapping_adapterEnumCase() throws Exception {
        // Issue #120: the delegate-only shape — no converter class, no
        // JqValue coupling (from-String + instance-String-to).
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqAdapter;
                import io.hyperfoil.tools.jjq.mapper.JqAdapter;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record WithAccount(String name,
                        @JqAdapter(from = "fromWire", to = "wireName") AccountType account) {
                    public enum AccountType {
                        API_KEY, OAUTH;

                        public static AccountType fromWire(String wire) {
                            for (AccountType t : values()) {
                                if (t.wireName().equals(wire)) return t;
                            }
                            throw new IllegalArgumentException("unknown: " + wire);
                        }

                        public String wireName() {
                            return name().toLowerCase().replace('_', '-');
                        }
                    }
                }
                """;

        Class<?> recordClass = compileAndLoad("test.WithAccount", source);
        Class<?> accountType = Class.forName("test.WithAccount$AccountType", true,
                recordClass.getClassLoader());
        JqMapper mapper = JqMapper.create();

        @SuppressWarnings({"unchecked", "rawtypes"})
        Object apiKey = Enum.valueOf((Class<Enum>) accountType, "API_KEY");
        Object r = recordClass.getDeclaredConstructor(String.class, accountType)
                .newInstance("t", apiKey);
        String out = mapper.toJqValue(r).toJsonString();
        assertTrue(out.contains("\"account\":\"api-key\""), out);
        assertEquals(out, mapper.toJson(r));

        Object back = mapper.fromJqValue(JqValues.parse("{\"name\":\"t\",\"account\":\"oauth\"}"),
                recordClass);
        assertEquals("OAUTH", recordClass.getMethod("account").invoke(back).toString());
    }

    @Test
    void generatedMapping_adapterStaticCalls() throws Exception {
        // from-JqValue + static to-JqValue emission shapes.
        String boxSource = """
                package test;

                import io.hyperfoil.tools.jjq.value.JqString;
                import io.hyperfoil.tools.jjq.value.JqValue;

                public class Box {
                    public final String v;

                    public Box(String v) { this.v = v; }

                    public static Box fromJson(JqValue jv) {
                        return new Box(jv.asText("?"));
                    }

                    public static JqValue toJson(Box box) {
                        return JqString.of(box.v);
                    }
                }
                """;
        String recordSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqAdapter;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record StaticAdapted(@JqAdapter(from = "fromJson", to = "toJson") Box box) {}
                """;

        URLClassLoader loader = compileSources(
                new String[]{"test.Box", "test.StaticAdapted"},
                new String[]{boxSource, recordSource});
        Class<?> recordClass = Class.forName("test.StaticAdapted", true, loader);
        Class<?> boxClass = Class.forName("test.Box", true, loader);
        JqMapper mapper = JqMapper.create();

        Object box = boxClass.getDeclaredConstructor(String.class).newInstance("x");
        Object r = recordClass.getDeclaredConstructor(boxClass).newInstance(box);
        String out = mapper.toJqValue(r).toJsonString();
        assertTrue(out.contains("\"box\":\"x\""), out);
        assertEquals(out, mapper.toJson(r));

        Object back = mapper.fromJqValue(JqValues.parse("{\"box\":\"y\"}"), recordClass);
        Object backBox = recordClass.getMethod("box").invoke(back);
        assertEquals("y", boxClass.getDeclaredField("v").get(backBox));
    }

    @Test
    void generatedMapping_adapterUnknownMethodFails() throws Exception {
        javax.tools.JavaFileObject source = com.google.testing.compile.JavaFileObjects
                .forSourceString("test.BadAdapter", """
                        package test;

                        import io.hyperfoil.tools.jjq.mapper.JqAdapter;
                        import io.hyperfoil.tools.jjq.mapper.JqMapped;

                        @JqMapped
                        public record BadAdapter(@JqAdapter(from = "nope", to = "nope") String f) {}
                        """);
        com.google.testing.compile.Compilation compilation = com.google.testing.compile.Compiler.javac()
                .withProcessors(new JqMapperProcessor())
                .compile(source);
        com.google.testing.compile.CompilationSubject.assertThat(compilation).failed();
        com.google.testing.compile.CompilationSubject.assertThat(compilation)
                .hadErrorContaining("no suitable static 'nope'");
    }

    @Test
    void generatedMapping_adapterConflictsWithConverter() throws Exception {
        javax.tools.JavaFileObject converter = com.google.testing.compile.JavaFileObjects
                .forSourceString("test.PassConv", """
                        package test;

                        import io.hyperfoil.tools.jjq.mapper.ValueConverter;
                        import io.hyperfoil.tools.jjq.value.JqString;
                        import io.hyperfoil.tools.jjq.value.JqValue;

                        public class PassConv implements ValueConverter<String> {
                            @Override
                            public String fromJqValue(JqValue value) { return value.stringValue(); }

                            @Override
                            public JqValue toJqValue(String value) { return JqString.of(value); }
                        }
                        """);
        javax.tools.JavaFileObject record = com.google.testing.compile.JavaFileObjects
                .forSourceString("test.Conflicting", """
                        package test;

                        import io.hyperfoil.tools.jjq.mapper.JqAdapter;
                        import io.hyperfoil.tools.jjq.mapper.JqConverter;
                        import io.hyperfoil.tools.jjq.mapper.JqMapped;

                        @JqMapped
                        public record Conflicting(
                                @JqAdapter(from = "a", to = "b") @JqConverter(PassConv.class) String f) {}
                        """);
        com.google.testing.compile.Compilation compilation = com.google.testing.compile.Compiler.javac()
                .withProcessors(new JqMapperProcessor())
                .compile(converter, record);
        com.google.testing.compile.CompilationSubject.assertThat(compilation).failed();
        com.google.testing.compile.CompilationSubject.assertThat(compilation)
                .hadErrorContaining("conflict");
    }

    @Test
    void generatedMapping_lenientEnumBindsNull() throws Exception {
        // Issue #121: enum leniency needs no codegen — the record delegates
        // to the runtime lookup. Pins that end to end.
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqEnum;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqName;

                @JqMapped
                public record WithLenient(String name, Kind kind) {
                    @JqEnum(normalize = {JqEnum.Normalize.LOWERCASE},
                            onUnknown = JqEnum.OnUnknown.NULL)
                    public enum Kind {
                        @JqName("fast") FAST,
                        SLOW
                    }
                }
                """;

        Class<?> recordClass = compileAndLoad("test.WithLenient", source);
        Class<?> kindClass = Class.forName("test.WithLenient$Kind", true,
                recordClass.getClassLoader());
        JqMapper mapper = JqMapper.create();

        Object typo = mapper.fromJqValue(JqValues.parse("{\"name\":\"t\",\"kind\":\"typo\"}"),
                recordClass);
        assertNull(recordClass.getMethod("kind").invoke(typo));

        Object fast = mapper.fromJqValue(JqValues.parse("{\"name\":\"t\",\"kind\":\"FAST\"}"),
                recordClass);
        Object fastConstant = Enum.valueOf((Class<Enum>) kindClass, "FAST");
        assertEquals(fastConstant, recordClass.getMethod("kind").invoke(fast));

        String out = mapper.toJqValue(fast).toJsonString();
        assertTrue(out.contains("\"kind\":\"fast\""), out);
    }

    @Test
    void generatedMapping_sharedConverterInstance() throws Exception {
        // Issue #116: fields sharing a converter class share one instance.
        String converterSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.ValueConverter;
                import io.hyperfoil.tools.jjq.value.JqString;
                import io.hyperfoil.tools.jjq.value.JqValue;

                public class UpperConverter implements ValueConverter<String> {
                    @Override
                    public String fromJqValue(JqValue value) {
                        return value.isNull() ? null : value.stringValue().toUpperCase();
                    }

                    @Override
                    public JqValue toJqValue(String value) {
                        return value == null ? io.hyperfoil.tools.jjq.value.JqNull.NULL : JqString.of(value.toLowerCase());
                    }
                }
                """;
        String recordSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqConverter;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record TwoStrings(@JqConverter(UpperConverter.class) String first,
                        @JqConverter(UpperConverter.class) String second) {}
                """;

        URLClassLoader loader = compileSources(
                new String[]{"test.UpperConverter", "test.TwoStrings"},
                new String[]{converterSource, recordSource});
        Class<?> recordClass = Class.forName("test.TwoStrings", true, loader);
        Class<?> mappingClass = Class.forName("test.TwoStrings_JqMapping", true, loader);

        long instances = java.util.Arrays.stream(mappingClass.getDeclaredFields())
                .filter(f -> io.hyperfoil.tools.jjq.mapper.ValueConverter.class
                        .isAssignableFrom(f.getType()))
                .count();
        assertEquals(1, instances);

        JqMapper mapper = JqMapper.create();
        JqValue json = JqValues.parse("{\"first\":\"a\",\"second\":\"b\"}");
        Object r = mapper.fromJqValue(json, recordClass);
        assertEquals("A", recordClass.getMethod("first").invoke(r));
        assertEquals("B", recordClass.getMethod("second").invoke(r));
        JqValue back = mapper.toJqValue(r);
        assertEquals("a", back.getField("first").stringValue());
        assertEquals("b", back.getField("second").stringValue());
    }

    @Test
    void generatedMapping_sharedConverterInstancePojo() throws Exception {
        String converterSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.ValueConverter;
                import io.hyperfoil.tools.jjq.value.JqString;
                import io.hyperfoil.tools.jjq.value.JqValue;

                public class LowerConverter implements ValueConverter<String> {
                    @Override
                    public String fromJqValue(JqValue value) {
                        return value.isNull() ? null : value.stringValue().toLowerCase();
                    }

                    @Override
                    public JqValue toJqValue(String value) {
                        return value == null ? io.hyperfoil.tools.jjq.value.JqNull.NULL : JqString.of(value.toUpperCase());
                    }
                }
                """;
        String pojoSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqConverter;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class TwoFields {
                    @JqConverter(LowerConverter.class)
                    public String first;
                    @JqConverter(LowerConverter.class)
                    public String second;

                    public TwoFields() {}
                }
                """;

        URLClassLoader loader = compileSources(
                new String[]{"test.LowerConverter", "test.TwoFields"},
                new String[]{converterSource, pojoSource});
        Class<?> pojoClass = Class.forName("test.TwoFields", true, loader);
        Class<?> mappingClass = Class.forName("test.TwoFields_JqMapping", true, loader);

        long instances = java.util.Arrays.stream(mappingClass.getDeclaredFields())
                .filter(f -> io.hyperfoil.tools.jjq.mapper.ValueConverter.class
                        .isAssignableFrom(f.getType()))
                .count();
        assertEquals(1, instances);

        JqMapper mapper = JqMapper.create();
        Object p = mapper.fromJqValue(JqValues.parse("{\"first\":\"A\",\"second\":\"B\"}"), pojoClass);
        assertEquals("a", pojoClass.getField("first").get(p));
        assertEquals("b", pojoClass.getField("second").get(p));
    }

    @Test
    void generatedMapping_guardedReadsEvaluateOncePojo() throws Exception {
        // Issue #115: inclusion guards evaluated the read 3x (null check,
        // emptiness check, value). A local per guarded field reads once.
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqInclude;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class CountingPojo {
                    public static int reads;
                    @JqInclude(JqInclude.Include.NON_EMPTY)
                    private String name;

                    public CountingPojo() {}

                    public void setName(String name) { this.name = name; }

                    public String getName() { reads++; return name; }
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.CountingPojo", source);
        JqMapper mapper = JqMapper.create();

        Object p = pojoClass.getDeclaredConstructor().newInstance();
        pojoClass.getMethod("setName", String.class).invoke(p, "hello");

        pojoClass.getField("reads").setInt(null, 0);
        String out = mapper.toJqValue(p).toJsonString();
        assertTrue(out.contains("\"name\":\"hello\""), out);
        assertEquals(1, pojoClass.getField("reads").getInt(null));

        pojoClass.getField("reads").setInt(null, 0);
        assertEquals(out, mapper.toJson(p));
        assertEquals(1, pojoClass.getField("reads").getInt(null));

        pojoClass.getField("reads").setInt(null, 0);
        assertEquals(out, new String(mapper.toJsonBytes(p),
                java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(1, pojoClass.getField("reads").getInt(null));
    }

    @Test
    void generatedMapping_guardedReadsEvaluateOnceRecord() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqInclude;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                @JqInclude(JqInclude.Include.NON_EMPTY)
                public record CountingRec(String name) {
                    public static int reads;

                    public String name() { reads++; return this.name; }
                }
                """;

        Class<?> recordClass = compileAndLoad("test.CountingRec", source);
        JqMapper mapper = JqMapper.create();

        Object r = recordClass.getDeclaredConstructor(String.class).newInstance("hello");
        var reads = recordClass.getField("reads");

        reads.setInt(null, 0);
        String out = mapper.toJqValue(r).toJsonString();
        assertTrue(out.contains("\"name\":\"hello\""), out);
        assertEquals(1, reads.getInt(null));

        reads.setInt(null, 0);
        assertEquals(out, mapper.toJson(r));
        assertEquals(1, reads.getInt(null));
    }

    @Test
    void generatedMapping_positionalPathAttributesFailures() throws Exception {
        // Positional fast path must attribute conversion failures exactly:
        // a shape mismatch in the second field reports its path, not a bare error.
        String toolSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record Tool(String name) {}
                """;
        String bundleSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.List;

                @JqMapped
                public record Bundle(String id, List<Tool> tools) {}
                """;

        URLClassLoader loader = compileSources(
                new String[]{"test.Tool", "test.Bundle"},
                new String[]{toolSource, bundleSource});
        Class<?> bundleClass = Class.forName("test.Bundle", true, loader);
        JqMapper mapper = JqMapper.create();

        // Ordered document takes the positional path; element failure keeps its path
        JqValue bad = JqValues.parse("{\"id\":\"b\",\"tools\":[{\"name\":\"ok\"},\"oops\"]}");
        io.hyperfoil.tools.jjq.mapper.JqMapperException e = assertThrows(
                io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJqValue(bad, bundleClass));
        assertTrue(e.getMessage().contains("tools"), e.getMessage());
        assertTrue(e.getMessage().contains("[1]"), e.getMessage());
        assertTrue(e instanceof io.hyperfoil.tools.jjq.mapper.ShapeMismatchException);
        assertEquals("$.tools[1]",
                ((io.hyperfoil.tools.jjq.mapper.ShapeMismatchException) e).path());
    }

    @Test
    void generatedMapping_positionalFallbackMatchesSlowPath() throws Exception {
        // Out-of-order, extra, missing, and explicit-null documents must bind
        // identically whether or not the positional guard matches.
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record Triple(String a, int b, boolean c) {}
                """;

        Class<?> recordClass = compileAndLoad("test.Triple", source);
        JqMapper mapper = JqMapper.create();
        var ctor = recordClass.getDeclaredConstructor(String.class, int.class, boolean.class);

        Object ordered = mapper.fromJqValue(
                JqValues.parse("{\"a\":\"x\",\"b\":2,\"c\":true}"), recordClass);
        assertEquals(ctor.newInstance("x", 2, true), ordered);

        // Out-of-order takes the fallback with the same result
        Object shuffled = mapper.fromJqValue(
                JqValues.parse("{\"c\":true,\"a\":\"x\",\"b\":2}"), recordClass);
        assertEquals(ordered, shuffled);

        // Extra keys are ignored with the same result
        Object extra = mapper.fromJqValue(
                JqValues.parse("{\"a\":\"x\",\"b\":2,\"c\":true,\"z\":9}"), recordClass);
        assertEquals(ordered, extra);

        // Missing keys default identically
        Object missing = mapper.fromJqValue(JqValues.parse("{\"a\":\"x\"}"), recordClass);
        assertEquals(ctor.newInstance("x", 0, false), missing);

        // Explicit nulls still bind as null/defaults identically
        Object nulled = mapper.fromJqValue(
                JqValues.parse("{\"a\":null,\"b\":2,\"c\":true}"), recordClass);
        assertEquals(ctor.newInstance(null, 2, true), nulled);
    }

    @Test
    void generatedMapping_positionalPathAttributesFailuresPojo() throws Exception {
        // Positional fast path must attribute conversion failures exactly.
        String toolSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record Tool(String name) {}
                """;
        String bundleSource = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.List;

                @JqMapped
                public class ToolBundle {
                    public String id;
                    public List<Tool> tools;

                    public ToolBundle() {}
                }
                """;

        URLClassLoader loader = compileSources(
                new String[]{"test.Tool", "test.ToolBundle"},
                new String[]{toolSource, bundleSource});
        Class<?> bundleClass = Class.forName("test.ToolBundle", true, loader);
        JqMapper mapper = JqMapper.create();

        JqValue bad = JqValues.parse("{\"id\":\"b\",\"tools\":[{\"name\":\"ok\"},\"oops\"]}");
        io.hyperfoil.tools.jjq.mapper.JqMapperException e = assertThrows(
                io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJqValue(bad, bundleClass));
        assertTrue(e.getMessage().contains("tools"), e.getMessage());
        assertTrue(e.getMessage().contains("[1]"), e.getMessage());
        assertEquals("$.tools[1]",
                ((io.hyperfoil.tools.jjq.mapper.ShapeMismatchException) e).path());
    }

    @Test
    void generatedMapping_positionalFallbackMatchesSlowPathPojo() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class PosPojo {
                    public String a;
                    public int b = 7;
                    public boolean c;
                    private String priv;

                    public PosPojo() {}
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.PosPojo", source);
        JqMapper mapper = JqMapper.create();
        var privField = pojoClass.getDeclaredField("priv");
        privField.setAccessible(true);

        // priv: private, accessorless, not opted in — runtime #95.2 parity
        // (issue #286 review) drops it on both faces, so it never binds.
        JqValue orderedJson = JqValues.parse("{\"a\":\"x\",\"b\":2,\"c\":true,\"priv\":\"s\"}");
        Object ordered = mapper.fromJqValue(orderedJson, pojoClass);
        assertEquals("x", pojoClass.getField("a").get(ordered));
        assertEquals(2, pojoClass.getField("b").get(ordered));
        assertEquals(true, pojoClass.getField("c").get(ordered));
        assertNull(privField.get(ordered));

        // Out-of-order takes the fallback with the same result
        Object shuffled = mapper.fromJqValue(
                JqValues.parse("{\"priv\":\"s\",\"c\":true,\"a\":\"x\",\"b\":2}"), pojoClass);
        assertEquals("x", pojoClass.getField("a").get(shuffled));
        assertEquals(2, pojoClass.getField("b").get(shuffled));
        assertEquals(true, pojoClass.getField("c").get(shuffled));
        assertNull(privField.get(shuffled));

        // Extra keys are ignored with the same result
        Object extra = mapper.fromJqValue(
                JqValues.parse("{\"a\":\"x\",\"b\":2,\"c\":true,\"priv\":\"s\",\"z\":9}"), pojoClass);
        assertNull(privField.get(extra));

        // Absent keys keep initializers; explicit nulls still write
        Object missing = mapper.fromJqValue(JqValues.parse("{\"a\":\"x\"}"), pojoClass);
        assertEquals(7, pojoClass.getField("b").get(missing));
        assertEquals(false, pojoClass.getField("c").get(missing));
        assertNull(privField.get(missing));

        Object nulled = mapper.fromJqValue(
                JqValues.parse("{\"a\":null,\"b\":2,\"c\":true,\"priv\":null}"), pojoClass);
        assertNull(pojoClass.getField("a").get(nulled));
        assertNull(privField.get(nulled));
    }

    @Test
    void generatedMapping_positionalSkipsAnySetterForwarding() throws Exception {
        // Exact-key docs take the fast path: no unknown keys exist, so the
        // forward is correctly skipped; unknown keys still forward via fallback.
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqAnyGetter;
                import io.hyperfoil.tools.jjq.mapper.JqAnySetter;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.value.JqValue;
                import java.util.LinkedHashMap;
                import java.util.Map;

                @JqMapped
                public class PosExtras {
                    public String name;
                    private final Map<String, JqValue> extras = new LinkedHashMap<>();

                    public PosExtras() {}

                    @JqAnySetter
                    public void setExtra(String key, JqValue value) { extras.put(key, value); }

                    @JqAnyGetter
                    public Map<String, JqValue> getExtras() { return extras; }
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.PosExtras", source);
        JqMapper mapper = JqMapper.create();

        Object exact = mapper.fromJqValue(JqValues.parse("{\"name\":\"t\"}"), pojoClass);
        assertEquals("t", pojoClass.getField("name").get(exact));
        Object extras = pojoClass.getMethod("getExtras").invoke(exact);
        assertTrue(((java.util.Map<?, ?>) extras).isEmpty());

        Object withUnknown = mapper.fromJqValue(
                JqValues.parse("{\"name\":\"t\",\"mystery\":{\"a\":1}}"), pojoClass);
        Object extras2 = pojoClass.getMethod("getExtras").invoke(withUnknown);
        assertEquals(1L, ((JqValue) ((java.util.Map<?, ?>) extras2).get("mystery"))
                .getField("a").longValue());

        String out = mapper.toJson(withUnknown);
        assertTrue(out.contains("\"mystery\""), out);
        assertFalse(out.contains("\"extras\""), out);
    }

    @Test
    void recordCreatorParameterViewsAreUsedForDeserialization() throws Exception {
        String source = """
                package test;
                import io.hyperfoil.tools.jjq.mapper.JqCreator;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqName;
                import io.hyperfoil.tools.jjq.mapper.JqView;
                @JqMapped
                public record RecordCreator(
                        @JqView(Public.class) String name,
                        String secret) {
                    @JqCreator
                    public RecordCreator(
                            @JqName("name") @JqView(Internal.class) String name,
                            @JqName("secret") @JqView(Public.class) String secret) {
                        this.name = name;
                        this.secret = secret;
                    }
                    public interface Public {}
                    public interface Internal {}
                }
                """;
        Class<?> type = compileAndLoad("test.RecordCreator", source);
        Class<?> mappingClass = Class.forName("test.RecordCreator_JqMapping", true,
                type.getClassLoader());
        var mapping = (io.hyperfoil.tools.jjq.mapper.GeneratedMapping<?>) mappingClass
                .getDeclaredConstructor().newInstance();
        JqMapper mapper = JqMapper.builder().register(mapping).build();
        Class<?> publicView = Class.forName("test.RecordCreator$Public", true,
                type.getClassLoader());
        Object value = mapper.fromJsonWithView("{\"name\":\"n\",\"secret\":\"s\"}",
                type, publicView);
        assertNull(type.getMethod("name").invoke(value),
                "creator parameter Internal view must exclude name");
        assertEquals("s", type.getMethod("secret").invoke(value));
    }

    @Test
    void creatorParameterViewsDoNotCollideWithPropertyViews() throws Exception {
        String source = """
                package test;
                import io.hyperfoil.tools.jjq.mapper.JqCreator;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqName;
                import io.hyperfoil.tools.jjq.mapper.JqRequired;
                import io.hyperfoil.tools.jjq.mapper.JqView;
                @JqMapped
                public class CreatorCollision {
                    @JqView(Public.class) public String name;
                    @JqView(Internal.class) public String secret;
                    @JqCreator
                    public CreatorCollision(
                            @JqName("name") @JqRequired @JqView(Internal.class) String name,
                            @JqName("secret") @JqView(Public.class) String secret) {
                        this.name = name;
                        this.secret = secret;
                    }
                    public interface Public {}
                    public interface Internal {}
                }
                """;
        Class<?> type = compileAndLoad("test.CreatorCollision", source);
        Class<?> mappingClass = Class.forName("test.CreatorCollision_JqMapping", true,
                type.getClassLoader());
        var mapping = (io.hyperfoil.tools.jjq.mapper.GeneratedMapping<?>) mappingClass
                .getDeclaredConstructor().newInstance();
        JqMapper mapper = JqMapper.builder().register(mapping).build();
        Class<?> publicView = Class.forName("test.CreatorCollision$Public", true,
                type.getClassLoader());
        Object value = mapper.fromJsonWithView("{\"secret\":\"s\"}", type, publicView);
        assertNull(type.getField("name").get(value), "creator parameter view must win");
        assertEquals("s", type.getField("secret").get(value));
    }

    @Test
    void generatedBuilderPojoWithViewCompiles() throws Exception {
        String source = """
                package test;
                import io.hyperfoil.tools.jjq.mapper.JqBuilder;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqView;
                @JqMapped
                @JqBuilder(value = BView.B.class, factory = "builder", prefix = "")
                public class BView {
                    @JqView(Public.class) public String name;
                    public interface Public {}
                    public static B builder() { return new B(); }
                    public static class B {
                        String name;
                        public B name(String name) { this.name = name; return this; }
                        public BView build() { BView v = new BView(); v.name = name; return v; }
                    }
                }
                """;
        Class<?> type = compileAndLoad("test.BView", source);
        Class<?> mappingClass = Class.forName("test.BView_JqMapping", true, type.getClassLoader());
        Object mapping = mappingClass.getDeclaredConstructor().newInstance();
        assertEquals(false, mappingClass.getMethod("supportsViews").invoke(mapping),
                "builder mappings keep the reflective view fallback");
    }

    @Test
    void inaccessibleViewFallsBackToReflection() throws Exception {
        String source = """
                package test;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqView;
                @JqMapped
                public record SecretView(@JqView(Secret.class) String value) {
                    private interface Secret {}
                }
                """;
        Class<?> type = compileAndLoad("test.SecretView", source);
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("test.SecretView_JqMapping", true, type.getClassLoader()));
    }

    @Test
    void nativeViewWinsOverJsonViewInGeneratedCode() throws Exception {
        String source = """
                package test;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqView;
                import com.fasterxml.jackson.annotation.JsonView;
                @JqMapped
                public record BothViews(
                        @JsonView(Internal.class) @JqView(Public.class) String value) {
                    public interface Public {}
                    public interface Internal {}
                }
                """;
        Class<?> type = compileAndLoad("test.BothViews", source);
        Class<?> mappingClass = Class.forName("test.BothViews_JqMapping", true, type.getClassLoader());
        var mapping = (io.hyperfoil.tools.jjq.mapper.GeneratedMapping<?>) mappingClass
                .getDeclaredConstructor().newInstance();
        JqMapper mapper = JqMapper.builder()
                .bridge(new io.hyperfoil.tools.jjq.mapper.jackson.JacksonAnnotationBridge())
                .register(mapping)
                .build();
        Class<?> publicView = Class.forName("test.BothViews$Public", true, type.getClassLoader());
        Class<?> internalView = Class.forName("test.BothViews$Internal", true, type.getClassLoader());
        Object value = mapper.fromJsonWithView("{\"value\":\"x\"}", type, publicView);
        assertEquals("{\"value\":\"x\"}", mapper.toJsonWithView(value, publicView));
        Object hidden = mapper.fromJsonWithView("{\"value\":\"x\"}", type, internalView);
        assertEquals("{}", mapper.toJsonWithView(hidden, internalView));
    }

    @Test
    void generatedPojoSupportsViews() throws Exception {
        String source = """
                package test;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqView;
                import com.fasterxml.jackson.annotation.JsonView;
                @JqMapped
                public class ViewedPojo {
                    @JqView(Public.class) public String name;
                    @JsonView(Internal.class) public String secret;
                    public String plain;
                    public interface Public {}
                    public interface Internal extends Public {}
                }
                """;
        Class<?> type = compileAndLoad("test.ViewedPojo", source);
        Class<?> mappingClass = Class.forName("test.ViewedPojo_JqMapping", true, type.getClassLoader());
        var mapping = (io.hyperfoil.tools.jjq.mapper.GeneratedMapping<?>) mappingClass
                .getDeclaredConstructor().newInstance();
        assertTrue(mapping.supportsViews(), "generated POJO mapping must emit view guards");
        JqMapper mapper = JqMapper.builder()
                .bridge(new io.hyperfoil.tools.jjq.mapper.jackson.JacksonAnnotationBridge())
                .register(mapping)
                .build();
        Class<?> publicView = Class.forName("test.ViewedPojo$Public", true, type.getClassLoader());
        String json = "{\"name\":\"n\",\"secret\":\"s\",\"plain\":\"p\"}";
        Object value = mapper.fromJsonWithView(json, type, publicView);
        assertEquals("{\"name\":\"n\",\"plain\":\"p\"}",
                mapper.toJsonWithView(value, publicView));
    }

    @Test
    void generatedMappingSupportsViews() throws Exception {
        String source = """
                package test;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqView;
                import io.hyperfoil.tools.jjq.mapper.JqRequired;
                import com.fasterxml.jackson.annotation.JsonView;
                @JqMapped
                public record Viewed(
                        @JqView(Public.class) @JqRequired String name,
                        @JsonView(Internal.class) String secret,
                        String plain,
                        @JqView({}) String hidden) {
                    public interface Public {}
                    public interface Internal extends Public {}
                }
                """;
        Class<?> type = compileAndLoad("test.Viewed", source);
        Class<?> mappingClass = Class.forName("test.Viewed_JqMapping", true, type.getClassLoader());
        var mapping = (io.hyperfoil.tools.jjq.mapper.GeneratedMapping<?>) mappingClass
                .getDeclaredConstructor().newInstance();
        assertTrue(mapping.supportsViews(), "generated mapping must emit view guards");
        JqMapper mapper = JqMapper.builder()
                .bridge(new io.hyperfoil.tools.jjq.mapper.jackson.JacksonAnnotationBridge())
                .register(mapping)
                .build();
        Class<?> publicView = Class.forName("test.Viewed$Public", true, type.getClassLoader());
        Class<?> internalView = Class.forName("test.Viewed$Internal", true, type.getClassLoader());

        String json = "{\"name\":\"n\",\"secret\":\"s\",\"plain\":\"p\",\"hidden\":\"h\"}";
        Object value = mapper.fromJsonWithView(json, type, publicView);
        assertEquals("{\"name\":\"n\",\"plain\":\"p\"}",
                mapper.toJsonWithView(value, publicView));
        assertEquals("{\"name\":\"n\",\"plain\":\"p\"}",
                new String(mapper.toJsonBytesWithView(value, publicView),
                        java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("{\"name\":\"n\",\"plain\":\"p\"}",
                mapper.toJqValueWithView(value, publicView).toJsonString());
        Object internal = mapper.fromJsonWithView(json, type, internalView);
        assertEquals("{\"name\":\"n\",\"secret\":\"s\",\"plain\":\"p\"}",
                mapper.toJsonWithView(internal, internalView));

        JqMapper strict = JqMapper.builder()
                .bridge(new io.hyperfoil.tools.jjq.mapper.jackson.JacksonAnnotationBridge())
                .register(mapping)
                .defaultViewInclusion(false)
                .build();
        Object strictValue = strict.fromJsonWithView(json, type, publicView);
        assertEquals("{\"name\":\"n\"}", strict.toJsonWithView(strictValue, publicView));
    }

    // ========================================================================
    //  Helpers
    // ========================================================================

    static Class<?> compileAndLoad(String className, String source) throws Exception {
        Path outDir = Files.createTempDirectory("jjq-proc-test");
        boolean success = compileSource(className, source, outDir);
        assertTrue(success, "Compilation failed");

        URLClassLoader loader = new URLClassLoader(
                new URL[]{outDir.toUri().toURL()},
                JqMapperProcessorTest.class.getClassLoader()
        );
        Class<?> cls = Class.forName(className, true, loader);
        return cls;
    }

    /** Compile several sources in one round (so nested types see each other) and return a loader. */
    static URLClassLoader compileSources(String[] classNames, String[] sources) throws Exception {
        Path outDir = Files.createTempDirectory("jjq-proc-test");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("No Java compiler available — run tests with a JDK, not a JRE");
        }
        var files = new java.util.ArrayList<JavaFileObject>();
        for (int i = 0; i < classNames.length; i++) {
            files.add(new InMemorySource(classNames[i], sources[i]));
        }
        String classpath = System.getProperty("java.class.path");
        var diagnostics = new javax.tools.DiagnosticCollector<JavaFileObject>();
        var task = compiler.getTask(null, null, diagnostics,
                List.of("-d", outDir.toString(), "-classpath", classpath), null, files);
        task.setProcessors(List.of(new JqMapperProcessor()));
        boolean success = task.call();
        if (!success) {
            for (var d : diagnostics.getDiagnostics()) {
                System.err.println(d.getKind() + ": " + d.getMessage(null));
            }
        }
        assertTrue(success, "Compilation failed");
        return new URLClassLoader(
                new URL[]{outDir.toUri().toURL()},
                JqMapperProcessorTest.class.getClassLoader());
    }

    private static boolean compileSource(String className, String source, Path outDir) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("No Java compiler available — run tests with a JDK, not a JRE");
        }

        JavaFileObject sourceFile = new InMemorySource(className, source);

        // Build classpath from current classpath
        String classpath = System.getProperty("java.class.path");

        var diagnostics = new javax.tools.DiagnosticCollector<JavaFileObject>();
        var task = compiler.getTask(
                null, // default writer
                null, // default file manager
                diagnostics, // capture diagnostics
                List.of("-d", outDir.toString(), "-classpath", classpath),
                null, // no annotation classes to process
                List.of(sourceFile)
        );

        // Set the annotation processor explicitly
        task.setProcessors(List.of(new JqMapperProcessor()));

        boolean success = task.call();
        if (!success) {
            for (var d : diagnostics.getDiagnostics()) {
                System.err.println(d.getKind() + ": " + d.getMessage(null));
            }
        }
        return success;
    }

    @Test
    void containerSerializationMatchesTree() throws Exception {
        String source = """
                package test;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                public class CollectionModels {
                    public enum Kind { ALPHA, BETA }
                    public record UnmappedChild(String name) {}
                    @JqMapped public record Child(String name, int age) {}
                    @JqMapped public record ContainerRecord(
                            java.util.List<String> strings,
                            java.util.List<Long> longs,
                            java.util.List<Double> doubles,
                            java.util.List<Boolean> booleans,
                            java.util.List<java.math.BigDecimal> decimals,
                            java.util.List<Child> children,
                            java.util.List<Kind> enums,
                            java.util.List<UnmappedChild> pojos,
                            java.util.List<java.util.List<String>> nested,
                            java.util.Set<String> set,
                            java.util.Map<String, Long> map,
                            java.util.Optional<String> opt) {}
                    @JqMapped public record DirectContainers(
                            java.util.List<String> strings,
                            java.util.List<Long> longs,
                            java.util.Map<String, Long> map,
                            java.util.Optional<Child> opt,
                            java.util.List<Child> children) {}
                }
                """;
        Class<?> models = compileAndLoad("test.CollectionModels", source);
        ClassLoader loader = models.getClassLoader();
        Class<?> container = Class.forName("test.CollectionModels$ContainerRecord", true, loader);
        Class<?> direct = Class.forName("test.CollectionModels$DirectContainers", true, loader);
        Class<?> child = Class.forName("test.CollectionModels$Child", true, loader);
        Class<?> unmapped = Class.forName("test.CollectionModels$UnmappedChild", true, loader);
        Class<?> kind = Class.forName("test.CollectionModels$Kind", true, loader);

        var childCtor = child.getDeclaredConstructor(String.class, int.class);
        Object childA = childCtor.newInstance("a", 1);
        Object childB = childCtor.newInstance("b", 2);
        Object unmappedChild = unmapped.getDeclaredConstructor(String.class).newInstance("u");
        Object[] enumConstants = kind.getEnumConstants();

        var containerCtor = container.getDeclaredConstructor(
                java.util.List.class, java.util.List.class, java.util.List.class, java.util.List.class,
                java.util.List.class, java.util.List.class, java.util.List.class, java.util.List.class,
                java.util.List.class, java.util.Set.class, java.util.Map.class, java.util.Optional.class);
        // Full instance: null elements in every list kind, null map values.
        Object full = containerCtor.newInstance(
                java.util.Arrays.asList("a", null, "b\"c"),
                java.util.Arrays.asList(1732627200000123L, null, 42L),
                java.util.Arrays.asList(9.99, null, -0.0),
                java.util.Arrays.asList(true, null, false),
                java.util.Arrays.asList(new java.math.BigDecimal("12345678901234567890.12500"), null),
                java.util.Arrays.asList(childA, null, childB),
                java.util.Arrays.asList(enumConstants[0], null, enumConstants[1]),
                java.util.Arrays.asList(unmappedChild, null),
                java.util.Arrays.asList(java.util.List.of("x", "y"), null, java.util.List.of()),
                new java.util.LinkedHashSet<>(java.util.Arrays.asList("s1", "s2")),
                linkedMap("k1", 1L, "k2", null),
                java.util.Optional.of("opt"));
        Object nulls = containerCtor.newInstance(null, null, null, null, null, null,
                null, null, null, null, null, null);
        Object empties = containerCtor.newInstance(
                java.util.List.of(), java.util.List.of(), java.util.List.of(), java.util.List.of(),
                java.util.List.of(), java.util.List.of(), java.util.List.of(), java.util.List.of(),
                java.util.List.of(), java.util.Set.of(), java.util.Map.of(), java.util.Optional.empty());

        var directCtor = direct.getDeclaredConstructor(java.util.List.class, java.util.List.class,
                java.util.Map.class, java.util.Optional.class, java.util.List.class);
        Object directEmpty = directCtor.newInstance(
                java.util.Arrays.asList("a", null), java.util.Arrays.asList(1L, null),
                linkedMap("k", 2L), java.util.Optional.empty(), java.util.Arrays.asList(childA, null));
        Object directPresent = directCtor.newInstance(
                java.util.List.of(), java.util.List.of(), java.util.Map.of(),
                java.util.Optional.of(childB), java.util.List.of());

        JqMapper mapper = JqMapper.create();
        for (Object value : new Object[]{full, nulls, empties, directEmpty, directPresent}) {
            String label = value.getClass().getSimpleName();
            String tree = mapper.toJqValue(value).toJsonString();
            assertEquals(tree, mapper.toJson(value), "toJson " + label);
            var sw = new java.io.StringWriter();
            mapper.writeJson(value, sw);
            assertEquals(tree, sw.toString(), "writeJson " + label);
            assertEquals(tree, new String(mapper.toJsonBytes(value), java.nio.charset.StandardCharsets.UTF_8),
                    "bytes " + label);
        }
    }

    @Test
    void commaFusionDeduplicatesConstantsAndSkipsDeadSep() throws Exception {
        // 1. Plain record (no inclusion): reuses KEYF_/KEYFB_ in Body too — no KEYC_/KEYCB_.
        Path plainDir = Files.createTempDirectory("jjq-fusion-plain");
        try {
            assertTrue(compileSource("test.PlainFusion", """
                    package test;
                    import io.hyperfoil.tools.jjq.mapper.JqMapped;
                    @JqMapped
                    public record PlainFusion(String name, int level) {}
                    """, plainDir));
            String plainSrc = Files.readString(plainDir.resolve("test/PlainFusion_JqMapping.java"));
            assertFalse(plainSrc.contains("KEYC_"), "plain model must not duplicate KEYF_ as KEYC_");
            assertFalse(plainSrc.contains("KEYCB_"), "plain model must not duplicate KEYFB_ as KEYCB_");
            assertFalse(plainSrc.contains("boolean _sep"), "plain model needs no _sep variable");
        } finally {
            deleteDir(plainDir);
        }

        // 2. Inclusion record with unconditional first field: fuses '{' into KEYF_/KEYFB_
        //    and drops boolean _sep completely.
        Path firstUncondDir = Files.createTempDirectory("jjq-fusion-first");
        try {
            assertTrue(compileSource("test.FirstUncond", """
                    package test;
                    import io.hyperfoil.tools.jjq.mapper.JqInclude;
                    import io.hyperfoil.tools.jjq.mapper.JqMapped;
                    @JqMapped
                    public record FirstUncond(String name,
                                              @JqInclude(JqInclude.Include.NON_NULL) String nick,
                                              @JqInclude(JqInclude.Include.NON_NULL) String bio) {}
                    """, firstUncondDir));
            String src = Files.readString(firstUncondDir.resolve("test/FirstUncond_JqMapping.java"));
            assertTrue(src.contains("KEYF_NAME"), "unconditional first field should emit KEYF_");
            assertTrue(src.contains("KEYFB_NAME"), "unconditional first field should emit KEYFB_");
            assertTrue(src.contains("KEYCB_NICK"), "later fields should use KEYCB_");
            assertFalse(src.contains("boolean _sep"), "unconditional first field needs no _sep");

            try (var loader = new URLClassLoader(new URL[]{firstUncondDir.toUri().toURL()},
                    this.getClass().getClassLoader())) {
                Class<?> cls = Class.forName("test.FirstUncond", true, loader);
                var ctor = cls.getDeclaredConstructor(String.class, String.class, String.class);
                JqMapper mapper = JqMapper.create();
                for (Object v : new Object[]{
                        ctor.newInstance("Ada", null, null),
                        ctor.newInstance("Ada", "Lovelace", null),
                        ctor.newInstance("Ada", null, "math"),
                        ctor.newInstance("Ada", "Lovelace", "math")}) {
                    String tree = mapper.toJqValue(v).toJsonString();
                    assertEquals(tree, mapper.toJson(v));
                    var sw = new java.io.StringWriter();
                    mapper.writeJson(v, sw);
                    assertEquals(tree, sw.toString());
                    assertEquals(tree, new String(mapper.toJsonBytes(v), java.nio.charset.StandardCharsets.UTF_8));
                }
            }
        } finally {
            deleteDir(firstUncondDir);
        }

        // 3. Hero-shaped inclusion POJO (conditional first field, then unconditional second):
        //    no dead if (_sep) on field 1, comma-fused KEYCB_ after field 2.
        Path heroDir = Files.createTempDirectory("jjq-fusion-hero");
        try {
            assertTrue(compileSource("test.HeroLike", """
                    package test;
                    import io.hyperfoil.tools.jjq.mapper.JqInclude;
                    import io.hyperfoil.tools.jjq.mapper.JqMapped;
                    @JqMapped
                    public class HeroLike {
                        @JqInclude(JqInclude.Include.NON_NULL) private Long id;
                        private String name;
                        @JqInclude(JqInclude.Include.NON_NULL) private String otherName;
                        private Integer level;
                        public HeroLike() {}
                        public Long getId() { return id; }
                        public void setId(Long id) { this.id = id; }
                        public String getName() { return name; }
                        public void setName(String name) { this.name = name; }
                        public String getOtherName() { return otherName; }
                        public void setOtherName(String otherName) { this.otherName = otherName; }
                        public Integer getLevel() { return level; }
                        public void setLevel(Integer level) { this.level = level; }
                    }
                    """, heroDir));
            String src = Files.readString(heroDir.resolve("test/HeroLike_JqMapping.java"));
            assertTrue(src.contains("KEYCB_OTHERNAME"));
            assertTrue(src.contains("KEYCB_LEVEL"));
            // Field 1 (id) must not test if (_sep) since _sep is statically false
            assertFalse(src.contains("if (_f_id != null) {\n            if (_sep)"),
                    "first conditional field should not check if (_sep)");
            try (var loader = new URLClassLoader(new URL[]{heroDir.toUri().toURL()},
                    this.getClass().getClassLoader())) {
                Class<?> cls = Class.forName("test.HeroLike", true, loader);
                JqMapper mapper = JqMapper.create();
                for (Long id : new Long[]{null, 1L}) {
                    for (String other : new String[]{null, "Alt"}) {
                        Object h = cls.getDeclaredConstructor().newInstance();
                        cls.getMethod("setId", Long.class).invoke(h, id);
                        cls.getMethod("setName", String.class).invoke(h, "Hero");
                        cls.getMethod("setOtherName", String.class).invoke(h, other);
                        cls.getMethod("setLevel", Integer.class).invoke(h, 5);
                        String tree = mapper.toJqValue(h).toJsonString();
                        assertEquals(tree, mapper.toJson(h));
                        var sw = new java.io.StringWriter();
                        mapper.writeJson(h, sw);
                        assertEquals(tree, sw.toString());
                        assertEquals(tree, new String(mapper.toJsonBytes(h), java.nio.charset.StandardCharsets.UTF_8));
                    }
                }
            }
        } finally {
            deleteDir(heroDir);
        }
    }

    @Test
    void generatedTreeBinding_wrapsConstructorBuilderAnySetterAndCreatorFailures() throws Exception {
        // Issue #263: generated tree binding must wrap user constructor,
        // builder, any-setter, creator, and setter failures in JqMapperException
        // with full path attribution, matching reflection ClassMapping parity.
        String rejectingRecSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record Rejecting(int x) {
                    public Rejecting {
                        throw new IllegalStateException("rejected");
                    }
                }
                """;
        String sparseRecSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqField;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record SparseRejecting(@JqField(".a.x") int x) {
                    public SparseRejecting {
                        throw new IllegalStateException("sparse rejected");
                    }
                }
                """;
        String badBuilderFactorySrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqBuilder;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                @JqBuilder(value = BadBuilderFactory.B.class, factory = "builder", prefix = "")
                public class BadBuilderFactory {
                    final int x;
                    private BadBuilderFactory(int x) { this.x = x; }
                    public int getX() { return x; }
                    public static B builder() { throw new IllegalStateException("factory boom"); }
                    public static class B {
                        int x;
                        public B x(int x) { this.x = x; return this; }
                        public BadBuilderFactory build() { return new BadBuilderFactory(x); }
                    }
                }
                """;
        String badBuilderSetterSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqBuilder;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                @JqBuilder(value = BadBuilderSetter.B.class, factory = "builder", prefix = "")
                public class BadBuilderSetter {
                    final int x;
                    private BadBuilderSetter(int x) { this.x = x; }
                    public int getX() { return x; }
                    public static B builder() { return new B(); }
                    public static class B {
                        int x;
                        public B x(int x) { throw new IllegalStateException("binder boom"); }
                        public BadBuilderSetter build() { return new BadBuilderSetter(x); }
                    }
                }
                """;
        String badAnySetterRecSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqAnySetter;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.value.JqValue;

                @JqMapped
                public record BadAnyRec(int x) {
                    @JqAnySetter
                    public void put(String k, JqValue v) {
                        throw new IllegalStateException("any rec boom: " + k);
                    }
                }
                """;
        String badAnySetterPojoSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqAnySetter;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.value.JqValue;

                @JqMapped
                public class BadAnyPojo {
                    public int x;
                    public BadAnyPojo() {}
                    @JqAnySetter
                    public void put(String k, JqValue v) {
                        throw new IllegalStateException("any pojo boom: " + k);
                    }
                }
                """;
        String checkedDelegatingCreatorSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqCreator;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.io.IOException;

                @JqMapped
                public record CheckedCreator(String value) {
                    @JqCreator
                    public static CheckedCreator of(String value) throws IOException {
                        throw new IOException("checked boom");
                    }
                }
                """;
        String pojoCreatorSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqCreator;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqName;

                @JqMapped
                public class PropCreatorPojo {
                    private final int x;
                    @JqCreator
                    public PropCreatorPojo(@JqName("x") int x) { this.x = x; }
                    public int getX() { return x; }
                }
                """;
        String jqFieldPojoSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqField;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class JqFieldSetterPojo {
                    @JqField(".a.x")
                    private int x;
                    public JqFieldSetterPojo() {}
                    public int getX() { return x; }
                    public void setX(int x) {
                        if (x < 0) throw new IllegalStateException("neg x");
                        this.x = x;
                    }
                }
                """;

        URLClassLoader loader = compileSources(
                new String[]{
                        "test.Rejecting", "test.SparseRejecting",
                        "test.BadBuilderFactory", "test.BadBuilderSetter",
                        "test.BadAnyRec", "test.BadAnyPojo",
                        "test.CheckedCreator", "test.PropCreatorPojo",
                        "test.JqFieldSetterPojo"
                },
                new String[]{
                        rejectingRecSrc, sparseRecSrc,
                        badBuilderFactorySrc, badBuilderSetterSrc,
                        badAnySetterRecSrc, badAnySetterPojoSrc,
                        checkedDelegatingCreatorSrc, pojoCreatorSrc,
                        jqFieldPojoSrc
                });

        Class<?> rejectingCls = Class.forName("test.Rejecting", true, loader);
        Class<?> sparseCls = Class.forName("test.SparseRejecting", true, loader);
        Class<?> badFactoryCls = Class.forName("test.BadBuilderFactory", true, loader);
        Class<?> badSetterCls = Class.forName("test.BadBuilderSetter", true, loader);
        Class<?> badAnyRecCls = Class.forName("test.BadAnyRec", true, loader);
        Class<?> badAnyPojoCls = Class.forName("test.BadAnyPojo", true, loader);
        Class<?> checkedCreatorCls = Class.forName("test.CheckedCreator", true, loader);
        Class<?> propCreatorCls = Class.forName("test.PropCreatorPojo", true, loader);
        Class<?> jqFieldPojoCls = Class.forName("test.JqFieldSetterPojo", true, loader);

        JqMapper mapper = JqMapper.create();

        // 1. Exact issue #263 repro: positional fast path, slow path, and strict bytes
        var ePos = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse("{\"x\":1}"), rejectingCls));
        assertInstanceOf(IllegalStateException.class, ePos.getCause());
        assertEquals("rejected", ePos.getCause().getMessage());

        var eSlow = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse("{\"x\":1,\"extra\":2}"), rejectingCls));
        assertInstanceOf(IllegalStateException.class, eSlow.getCause());

        var eStrict = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJsonStrict("{\"x\":1}".getBytes(java.nio.charset.StandardCharsets.UTF_8), rejectingCls));
        assertInstanceOf(IllegalStateException.class, eStrict.getCause());

        // 2. Sparse @JqField projection record: fromJqValue, fromDocument, fromJsonStrict, fromJson
        byte[] sparseBytes = "{\"a\":{\"x\":1}}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var eSp1 = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse(sparseBytes), sparseCls));
        assertInstanceOf(IllegalStateException.class, eSp1.getCause());
        var eSp2 = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromDocument(JqValues.parseDocument(sparseBytes), sparseCls));
        assertInstanceOf(IllegalStateException.class, eSp2.getCause());
        var eSp3 = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJsonStrict(sparseBytes, sparseCls));
        assertInstanceOf(IllegalStateException.class, eSp3.getCause());
        var eSp4 = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJson(sparseBytes, sparseCls));
        assertInstanceOf(IllegalStateException.class, eSp4.getCause());

        // 3. Builder factory throwing wraps in JqMapperException
        var eFac = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse("{\"x\":1}"), badFactoryCls));
        assertInstanceOf(IllegalStateException.class, eFac.getCause());
        assertEquals("factory boom", eFac.getCause().getMessage());

        // 4. Builder binder throwing wraps in JqMapperException with field path $.x
        var eBind = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse("{\"x\":1}"), badSetterCls));
        assertInstanceOf(IllegalStateException.class, eBind.getCause());
        assertEquals("binder boom", eBind.getCause().getMessage());
        assertTrue(eBind.getMessage().contains("$.x"), eBind.getMessage());

        // 5. @JqAnySetter throwing wraps in JqMapperException on both records and POJOs
        var eAnyRec = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse("{\"x\":1,\"extra\":2}"), badAnyRecCls));
        assertInstanceOf(IllegalStateException.class, eAnyRec.getCause());
        assertEquals("any rec boom: extra", eAnyRec.getCause().getMessage());

        var eAnyPojo = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse("{\"x\":1,\"extra\":2}"), badAnyPojoCls));
        assertInstanceOf(IllegalStateException.class, eAnyPojo.getCause());
        assertEquals("any pojo boom: extra", eAnyPojo.getCause().getMessage());

        // 6. Delegating @JqCreator throwing checked IOException compiles and wraps cleanly
        var eChecked = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse("\"hi\""), checkedCreatorCls));
        assertInstanceOf(java.io.IOException.class, eChecked.getCause());
        assertEquals("checked boom", eChecked.getCause().getMessage());

        // 7. Property @JqCreator on POJO attributes extraction failure to $.x
        var ePropCtor = assertThrows(io.hyperfoil.tools.jjq.mapper.ShapeMismatchException.class,
                () -> mapper.fromJqValue(JqValues.parse("{\"x\":{}}"), propCreatorCls));
        assertEquals("$.x", ePropCtor.path());

        // 8. @JqField POJO setter: extraction mismatch stays ShapeMismatchException at $.x,
        //    while throwing setter wraps in JqMapperException caused by IllegalStateException
        var eFieldShape = assertThrows(io.hyperfoil.tools.jjq.mapper.ShapeMismatchException.class,
                () -> mapper.fromJqValue(JqValues.parse("{\"a\":{\"x\":{}}}"), jqFieldPojoCls));
        assertEquals("$.x", eFieldShape.path());

        var eFieldSetter = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse("{\"a\":{\"x\":-1}}"), jqFieldPojoCls));
        assertInstanceOf(IllegalStateException.class, eFieldSetter.getCause());
        assertEquals("neg x", eFieldSetter.getCause().getMessage());
    }

    @Test
    void generatedMapping_throwingCreatorCalledOnceAndPojoCreatorsOrderCorrectly() throws Exception {
        // Issue #264: generated binding must invoke a throwing @JqCreator
        // exactly once across positional/slow/list/nested paths, POJO
        // @JqCreator must check unknown/required before invoking, and
        // POJO delegating @JqCreator must compile and bind cleanly.
        String madeSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqCreator;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqName;

                @JqMapped
                public record Made(int x, int y) {
                    public static int calls;
                    @JqCreator
                    public static Made of(@JqName("x") int x, @JqName("y") int y) {
                        calls++;
                        throw new IllegalStateException("creator");
                    }
                }
                """;
        String madeHolderSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record MadeHolder(Made m) {}
                """;
        String pojoCreatorSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqCreator;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqName;
                import io.hyperfoil.tools.jjq.mapper.JqRequired;

                @JqMapped
                public class StrictCreatorPojo {
                    public static int calls;
                    private final int x;
                    private final int y;

                    @JqCreator
                    public StrictCreatorPojo(@JqRequired @JqName("x") int x, @JqName("y") int y) {
                        calls++;
                        throw new IllegalStateException("pojo creator");
                    }

                    public int getX() { return x; }
                    public int getY() { return y; }
                }
                """;
        String pojoDelegatingSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqCreator;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class DelegatingPojo {
                    public static int calls;
                    private final String value;

                    private DelegatingPojo(String value) { this.value = value; }

                    public String getValue() { return value; }

                    @JqCreator
                    public static DelegatingPojo of(String raw) {
                        calls++;
                        if ("boom".equals(raw)) throw new IllegalStateException("delegating boom");
                        return new DelegatingPojo(raw);
                    }
                }
                """;

        URLClassLoader loader = compileSources(
                new String[]{"test.Made", "test.MadeHolder", "test.StrictCreatorPojo", "test.DelegatingPojo"},
                new String[]{madeSrc, madeHolderSrc, pojoCreatorSrc, pojoDelegatingSrc});

        Class<?> madeCls = Class.forName("test.Made", true, loader);
        Class<?> holderCls = Class.forName("test.MadeHolder", true, loader);
        Class<?> strictPojoCls = Class.forName("test.StrictCreatorPojo", true, loader);
        Class<?> delegatingPojoCls = Class.forName("test.DelegatingPojo", true, loader);

        JqMapper mapper = JqMapper.create();
        JqMapper strictMapper = JqMapper.builder().failOnUnknownProperties(true).build();
        byte[] madeBytes = "{\"x\":1,\"y\":2}".getBytes(java.nio.charset.StandardCharsets.UTF_8);

        // 1. Exact issue #264 repro (ordered positional fast path)
        madeCls.getField("calls").setInt(null, 0);
        var ePos = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse("{\"x\":1,\"y\":2}"), madeCls));
        assertEquals("Failed to invoke @JqCreator for Made", ePos.getMessage());
        assertInstanceOf(IllegalStateException.class, ePos.getCause());
        assertEquals("creator", ePos.getCause().getMessage());
        assertEquals(1, madeCls.getField("calls").getInt(null));

        // Reordered (slow path), fromJsonStrict, fromJson
        madeCls.getField("calls").setInt(null, 0);
        var eSlow = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse("{\"y\":2,\"x\":1}"), madeCls));
        assertInstanceOf(IllegalStateException.class, eSlow.getCause());
        assertEquals(1, madeCls.getField("calls").getInt(null));

        madeCls.getField("calls").setInt(null, 0);
        var eStrict = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJsonStrict(madeBytes, madeCls));
        assertInstanceOf(IllegalStateException.class, eStrict.getCause());
        assertEquals(1, madeCls.getField("calls").getInt(null));

        madeCls.getField("calls").setInt(null, 0);
        var eLenient = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJson(madeBytes, madeCls));
        assertInstanceOf(IllegalStateException.class, eLenient.getCause());
        assertEquals(1, madeCls.getField("calls").getInt(null));

        // List<Made> and nested MadeHolder(Made)
        java.lang.reflect.Type listOfMade = new java.lang.reflect.ParameterizedType() {
            @Override public java.lang.reflect.Type[] getActualTypeArguments() { return new java.lang.reflect.Type[]{madeCls}; }
            @Override public java.lang.reflect.Type getRawType() { return java.util.List.class; }
            @Override public java.lang.reflect.Type getOwnerType() { return null; }
        };
        madeCls.getField("calls").setInt(null, 0);
        var eList = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJsonStrict("[null,{\"x\":1,\"y\":2}]".getBytes(java.nio.charset.StandardCharsets.UTF_8), listOfMade));
        assertInstanceOf(IllegalStateException.class, eList.getCause());
        assertTrue(eList.getMessage().contains("$[1]"), eList.getMessage());
        assertEquals(1, madeCls.getField("calls").getInt(null));

        byte[] holderBytes = "{\"m\":{\"x\":1,\"y\":2}}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        madeCls.getField("calls").setInt(null, 0);
        var eHoldStrict = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJsonStrict(holderBytes, holderCls));
        assertInstanceOf(IllegalStateException.class, eHoldStrict.getCause());
        assertTrue(eHoldStrict.getMessage().contains("$.m"), eHoldStrict.getMessage());
        assertEquals(1, madeCls.getField("calls").getInt(null));

        madeCls.getField("calls").setInt(null, 0);
        var eHoldTree = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse(holderBytes), holderCls));
        assertInstanceOf(IllegalStateException.class, eHoldTree.getCause());
        assertTrue(eHoldTree.getMessage().contains("$.m"), eHoldTree.getMessage());
        assertEquals(1, madeCls.getField("calls").getInt(null));

        // 2. POJO property @JqCreator: unknown/required checks run BEFORE creator invocation
        strictPojoCls.getField("calls").setInt(null, 0);
        assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> strictMapper.fromJqValue(JqValues.parse("{\"x\":1,\"y\":2,\"unknown\":3}"), strictPojoCls));
        assertEquals(0, strictPojoCls.getField("calls").getInt(null));

        strictPojoCls.getField("calls").setInt(null, 0);
        var eMissingReq = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse("{\"y\":2}"), strictPojoCls));
        assertTrue(eMissingReq.getMessage().contains("$.x"), eMissingReq.getMessage());
        assertEquals(0, strictPojoCls.getField("calls").getInt(null));

        strictPojoCls.getField("calls").setInt(null, 0);
        var ePojoCreator = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse("{\"x\":1,\"y\":2}"), strictPojoCls));
        assertInstanceOf(IllegalStateException.class, ePojoCreator.getCause());
        assertEquals(1, strictPojoCls.getField("calls").getInt(null));

        // 3. POJO delegating @JqCreator compiles, binds scalars, rejects objects, wraps failures once
        delegatingPojoCls.getField("calls").setInt(null, 0);
        Object ok = mapper.fromJqValue(JqValues.parse("\"hello\""), delegatingPojoCls);
        assertEquals("hello", delegatingPojoCls.getMethod("getValue").invoke(ok));
        assertEquals(1, delegatingPojoCls.getField("calls").getInt(null));

        assertThrows(io.hyperfoil.tools.jjq.mapper.ShapeMismatchException.class,
                () -> mapper.fromJqValue(JqValues.parse("{\"value\":\"hello\"}"), delegatingPojoCls));

        delegatingPojoCls.getField("calls").setInt(null, 0);
        var eDel = assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse("\"boom\""), delegatingPojoCls));
        assertInstanceOf(IllegalStateException.class, eDel.getCause());
        assertEquals("delegating boom", eDel.getCause().getMessage());
        assertEquals(1, delegatingPojoCls.getField("calls").getInt(null));
    }

    @Test
    void generatedMapping_getterOnlyPrivateFieldCompilesAndBindsLikeReflection() throws Exception {
        // Issue #265: a POJO with a private non-final getter-only field must
        // declare its F_ reflection handle for writeField in both positional
        // and slow paths, while final/read-only/creator-bound fields skip it.
        String getterPlainSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class GetterPlain {
                    public String name;
                    private String hidden = "initial";
                    public String getHidden() { return hidden; }
                }
                """;
        String getterPrimitiveSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class GetterPrimitive {
                    public String name;
                    private int count = 5;
                    public int getCount() { return count; }
                }
                """;
        String getterReadOnlySrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqAccess;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class GetterReadOnly {
                    public String name;
                    private final String constant = "fixed";
                    @JqAccess(JqAccess.Access.READ_ONLY)
                    private String computed = "ro";
                    public String getConstant() { return constant; }
                    public String getComputed() { return computed; }
                }
                """;
        String creatorGetterOnlySrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqCreator;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqName;

                @JqMapped
                public class CreatorGetterOnly {
                    private String hidden = "init";
                    private String extra = "initExtra";

                    @JqCreator
                    public CreatorGetterOnly(@JqName("hidden") String hidden) {
                        this.hidden = hidden;
                    }

                    public String getHidden() { return hidden; }
                    public String getExtra() { return extra; }
                }
                """;

        URLClassLoader loader = compileSources(
                new String[]{
                        "test.GetterPlain", "test.GetterPrimitive",
                        "test.GetterReadOnly", "test.CreatorGetterOnly"
                },
                new String[]{
                        getterPlainSrc, getterPrimitiveSrc,
                        getterReadOnlySrc, creatorGetterOnlySrc
                });

        Class<?> plainCls = Class.forName("test.GetterPlain", true, loader);
        Class<?> primCls = Class.forName("test.GetterPrimitive", true, loader);
        Class<?> roCls = Class.forName("test.GetterReadOnly", true, loader);
        Class<?> creatorCls = Class.forName("test.CreatorGetterOnly", true, loader);

        // Verify F_ handles are declared only where actually needed
        Class<?> roMapping = Class.forName("test.GetterReadOnly_JqMapping", true, loader);
        assertThrows(NoSuchFieldException.class, () -> roMapping.getDeclaredField("F_CONSTANT"));
        assertThrows(NoSuchFieldException.class, () -> roMapping.getDeclaredField("F_COMPUTED"));

        Class<?> creatorMapping = Class.forName("test.CreatorGetterOnly_JqMapping", true, loader);
        assertThrows(NoSuchFieldException.class, () -> creatorMapping.getDeclaredField("F_HIDDEN"));
        assertNotNull(creatorMapping.getDeclaredField("F_EXTRA"));

        JqMapper mapper = JqMapper.create();

        // 1. Exact issue #265 repro: ordered (positional fast path) + out-of-order + absent (slow path)
        Object pOrdered = mapper.fromJqValue(
                JqValues.parse("{\"name\":\"ann\",\"hidden\":\"updated\"}"), plainCls);
        assertEquals("ann", plainCls.getField("name").get(pOrdered));
        assertEquals("updated", plainCls.getMethod("getHidden").invoke(pOrdered));
        assertEquals("{\"name\":\"ann\",\"hidden\":\"updated\"}", mapper.toJson(pOrdered));

        Object pReordered = mapper.fromJqValue(
                JqValues.parse("{\"hidden\":\"reordered\",\"name\":\"bob\"}"), plainCls);
        assertEquals("bob", plainCls.getField("name").get(pReordered));
        assertEquals("reordered", plainCls.getMethod("getHidden").invoke(pReordered));

        Object pAbsent = mapper.fromJqValue(JqValues.parse("{\"name\":\"carl\"}"), plainCls);
        assertEquals("carl", plainCls.getField("name").get(pAbsent));
        assertEquals("initial", plainCls.getMethod("getHidden").invoke(pAbsent));

        Object pStrict = mapper.fromJsonStrict(
                "{\"name\":\"dan\",\"hidden\":\"strict\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                plainCls);
        assertEquals("dan", plainCls.getField("name").get(pStrict));
        assertEquals("strict", plainCls.getMethod("getHidden").invoke(pStrict));

        // 2. Primitive private getter-only field (auto-unboxes through writeField)
        Object prim = mapper.fromJqValue(
                JqValues.parse("{\"name\":\"p\",\"count\":42}"), primCls);
        assertEquals("p", primCls.getField("name").get(prim));
        assertEquals(42, primCls.getMethod("getCount").invoke(prim));
        assertEquals("{\"name\":\"p\",\"count\":42}", mapper.toJson(prim));

        // 3. Final & READ_ONLY getter-only fields keep their defaults on deser and serialize
        Object ro = mapper.fromJqValue(
                JqValues.parse("{\"name\":\"r\",\"constant\":\"x\",\"computed\":\"y\"}"), roCls);
        assertEquals("r", roCls.getField("name").get(ro));
        assertEquals("fixed", roCls.getMethod("getConstant").invoke(ro));
        assertEquals("ro", roCls.getMethod("getComputed").invoke(ro));

        // 4. Creator-bound getter-only field + non-creator getter-only field
        Object cr = mapper.fromJqValue(
                JqValues.parse("{\"hidden\":\"fromCtor\",\"extra\":\"fromField\"}"), creatorCls);
        assertEquals("fromCtor", creatorCls.getMethod("getHidden").invoke(cr));
        assertEquals("fromField", creatorCls.getMethod("getExtra").invoke(cr));
    }

    @Test
    void generatedMapping_typedAnySetterCompilesBindsAndReportsPaths() throws Exception {
        // Issue #266: typed @JqAnySetter / @JsonAnySetter void put(String, T)
        String itemSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record AnyItem(String name, int count) {}
                """;
        String pojoItemAnySrc = """
                package test;

                import com.fasterxml.jackson.annotation.JsonAnyGetter;
                import com.fasterxml.jackson.annotation.JsonAnySetter;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.LinkedHashMap;
                import java.util.Map;

                @JqMapped
                public class TypedAnyPojo {
                    public String id;
                    private final Map<String, AnyItem> items = new LinkedHashMap<>();

                    public TypedAnyPojo() {}

                    @JsonAnySetter
                    public void put(String key, AnyItem value) { items.put(key, value); }

                    @JsonAnyGetter
                    public Map<String, AnyItem> items() { return items; }
                }
                """;
        String pojoListAnySrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqAnyGetter;
                import io.hyperfoil.tools.jjq.mapper.JqAnySetter;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.LinkedHashMap;
                import java.util.List;
                import java.util.Map;

                @JqMapped
                public class TypedListAnyPojo {
                    public String id;
                    private final Map<String, List<AnyItem>> groups = new LinkedHashMap<>();

                    public TypedListAnyPojo() {}

                    @JqAnySetter
                    public void put(String key, List<AnyItem> value) { groups.put(key, value); }

                    @JqAnyGetter
                    public Map<String, List<AnyItem>> groups() { return groups; }
                }
                """;
        String recIntAnySrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqAnySetter;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.LinkedHashMap;
                import java.util.Map;

                @JqMapped
                public record TypedIntAnyRec(String id) {
                    public static final Map<String, Integer> captured = new LinkedHashMap<>();
                    @JqAnySetter
                    public void put(String key, int value) { captured.put(key, value); }
                }
                """;

        URLClassLoader loader = compileSources(
                new String[]{"test.AnyItem", "test.TypedAnyPojo", "test.TypedListAnyPojo", "test.TypedIntAnyRec"},
                new String[]{itemSrc, pojoItemAnySrc, pojoListAnySrc, recIntAnySrc});

        Class<?> itemCls = Class.forName("test.AnyItem", true, loader);
        Class<?> pojoCls = Class.forName("test.TypedAnyPojo", true, loader);
        Class<?> listPojoCls = Class.forName("test.TypedListAnyPojo", true, loader);
        Class<?> recCls = Class.forName("test.TypedIntAnyRec", true, loader);
        Object expectedItem = itemCls.getDeclaredConstructor(String.class, int.class).newInstance("x", 1);

        JqMapper mapper = JqMapper.create();

        // 1. Typed POJO any-setter with nested record + null + round-trip + mismatch path
        Object p = mapper.fromJqValue(
                JqValues.parse("{\"id\":\"g1\",\"a\":{\"name\":\"x\",\"count\":1},\"b\":null}"),
                pojoCls);
        assertEquals("g1", pojoCls.getField("id").get(p));
        @SuppressWarnings("unchecked")
        var items = (java.util.Map<String, Object>) pojoCls.getMethod("items").invoke(p);
        assertEquals(expectedItem, items.get("a"));
        assertTrue(items.containsKey("b"));
        assertNull(items.get("b"));
        assertEquals("{\"id\":\"g1\",\"a\":{\"name\":\"x\",\"count\":1},\"b\":null}", mapper.toJson(p));

        var bad = assertThrows(io.hyperfoil.tools.jjq.mapper.ShapeMismatchException.class,
                () -> mapper.fromJqValue(JqValues.parse("{\"id\":\"g1\",\"bad\":\"oops\"}"), pojoCls));
        assertEquals("$.bad", bad.path());

        // 2. Typed POJO any-setter with generic List<AnyItem>
        Object lp = mapper.fromJqValue(
                JqValues.parse("{\"id\":\"g2\",\"k\":[{\"name\":\"x\",\"count\":1}]}"),
                listPojoCls);
        @SuppressWarnings("unchecked")
        var groups = (java.util.Map<String, java.util.List<Object>>) listPojoCls.getMethod("groups").invoke(lp);
        assertEquals(java.util.List.of(expectedItem), groups.get("k"));

        var badElem = assertThrows(io.hyperfoil.tools.jjq.mapper.ShapeMismatchException.class,
                () -> mapper.fromJqValue(JqValues.parse("{\"id\":\"g2\",\"k\":[{\"name\":\"x\",\"count\":{}}]}"),
                        listPojoCls));
        assertEquals("$.k[0].count", badElem.path());

        // 3. Typed record any-setter with primitive int
        @SuppressWarnings("unchecked")
        var captured = (java.util.Map<String, Integer>) recCls.getField("captured").get(null);
        captured.clear();
        Object r = mapper.fromJqValue(JqValues.parse("{\"id\":\"r1\",\"n\":7,\"z\":null}"), recCls);
        assertEquals("r1", recCls.getMethod("id").invoke(r));
        assertEquals(7, captured.get("n"));
        assertEquals(0, captured.get("z"));
    }

    @Test
    void generatedMapping_jsonbTransientAccessorSplit() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import jakarta.json.bind.annotation.JsonbTransient;

                @JqMapped
                public class JsonbTransientPojo {
                    private String getterHidden;
                    private String setterHidden = "init";

                    public JsonbTransientPojo() {}

                    @JsonbTransient
                    public String getGetterHidden() { return getterHidden; }
                    public void setGetterHidden(String value) { this.getterHidden = value; }

                    public String getSetterHidden() { return setterHidden; }
                    @JsonbTransient
                    public void setSetterHidden(String value) { this.setterHidden = value; }
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.JsonbTransientPojo", source);
        JqMapper mapper = JqMapper.create();
        Object p = mapper.fromJqValue(JqValues.parse(
                "{\"getterHidden\":\"a\",\"setterHidden\":\"b\"}"), pojoClass);
        assertEquals("a", pojoClass.getMethod("getGetterHidden").invoke(p));
        assertEquals("init", pojoClass.getMethod("getSetterHidden").invoke(p));
        String out = mapper.toJqValue(p).toJsonString();
        assertEquals("{\"setterHidden\":\"init\"}", out);
    }

    @Test
    void generatedMapping_jsonbTransientRecordFieldIgnored() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import jakarta.json.bind.annotation.JsonbTransient;

                @JqMapped
                public record JsonbTransientRecord(String name, @JsonbTransient String secret) {}
                """;

        Class<?> recordClass = compileAndLoad("test.JsonbTransientRecord", source);
        JqMapper mapper = JqMapper.create();
        Object r = mapper.fromJqValue(JqValues.parse(
                "{\"name\":\"n\",\"secret\":\"s\"}"), recordClass);
        assertEquals("n", recordClass.getMethod("name").invoke(r));
        assertNull(recordClass.getMethod("secret").invoke(r));
        assertEquals("{\"name\":\"n\"}", mapper.toJqValue(r).toJsonString());
    }

    @Test
    void generatedMapping_jsonbNillableClassAndField() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import jakarta.json.bind.annotation.JsonbNillable;
                import jakarta.json.bind.annotation.JsonbProperty;

                @JqMapped
                @JsonbNillable(false)
                public record JsonbNillableRecord(
                        @JsonbProperty(nillable = true) String included,
                        @JsonbProperty("renamed") String renamed,
                        @JsonbNillable(true) String marked) {}
                """;

        Class<?> recordClass = compileAndLoad("test.JsonbNillableRecord", source);
        JqMapper mapper = JqMapper.create();
        Object r = recordClass.getConstructor(String.class, String.class, String.class)
                .newInstance(null, null, null);
        assertEquals("{\"included\":null,\"marked\":null}", mapper.toJqValue(r).toJsonString());
    }

    @Test
    void generatedMapping_jsonbPropertyOrderAndRename() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import jakarta.json.bind.annotation.JsonbProperty;
                import jakarta.json.bind.annotation.JsonbPropertyOrder;

                @JqMapped
                @JsonbPropertyOrder({"name", "id"})
                public record JsonbOrdered(String id, @JsonbProperty("user_name") String name, int age) {}
                """;

        Class<?> recordClass = compileAndLoad("test.JsonbOrdered", source);
        JqMapper mapper = JqMapper.create();
        Object r = recordClass.getConstructor(String.class, String.class, int.class)
                .newInstance("1", "Ann", 3);
        assertEquals("{\"user_name\":\"Ann\",\"id\":\"1\",\"age\":3}",
                mapper.toJqValue(r).toJsonString());
    }

    @Test
    void generatedMapping_jsonbDateFormatFieldAccessorClassAndPackage() throws Exception {
        String datepkg = """
                @jakarta.json.bind.annotation.JsonbDateFormat("dd/MM/yyyy")
                package datepkg;
                """;
        String source = """
                package datepkg;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import jakarta.json.bind.annotation.JsonbDateFormat;
                import java.time.LocalDate;

                @JqMapped
                public class JsonbDated {
                    private LocalDate accessorDay;
                    @JsonbDateFormat("yyyy/MM/dd")
                    public LocalDate fieldDay;

                    public JsonbDated() {}

                    @JsonbDateFormat("dd.MM.yyyy")
                    public LocalDate getAccessorDay() { return accessorDay; }
                    public void setAccessorDay(LocalDate value) { this.accessorDay = value; }
                }
                """;
        URLClassLoader loader = compileSources(
                new String[]{"datepkg.package-info", "datepkg.JsonbDated"},
                new String[]{datepkg, source});
        Class<?> pojoClass = Class.forName("datepkg.JsonbDated", true, loader);
        JqMapper mapper = JqMapper.create();
        Object p = mapper.fromJqValue(JqValues.parse(
                "{\"accessorDay\":\"14.10.2026\",\"fieldDay\":\"2026/10/14\"}"), pojoClass);
        assertEquals(java.time.LocalDate.of(2026, 10, 14),
                pojoClass.getMethod("getAccessorDay").invoke(p));
        assertEquals("{\"accessorDay\":\"14.10.2026\",\"fieldDay\":\"2026/10/14\"}",
                mapper.toJqValue(p).toJsonString());
    }

    @Test
    void generatedMapping_jsonbDateFormatTimeInMillisFailsCompile() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import jakarta.json.bind.annotation.JsonbDateFormat;
                import java.time.LocalDate;

                @JqMapped
                public record BadJsonbDate(
                        @JsonbDateFormat(JsonbDateFormat.TIME_IN_MILLIS) LocalDate day) {}
                """;
        com.google.testing.compile.Compilation compilation =
                com.google.testing.compile.Compiler.javac()
                        .withProcessors(new JqMapperProcessor())
                        .compile(com.google.testing.compile.JavaFileObjects.forSourceString(
                                "test.BadJsonbDate", source));
        com.google.testing.compile.CompilationSubject.assertThat(compilation).failed();
    }

    @Test
    void generatedMapping_jsonbTypeInfoSubtypeRoundTrip() throws Exception {
        String base = """
                package test;

                import jakarta.json.bind.annotation.JsonbSubtype;
                import jakarta.json.bind.annotation.JsonbTypeInfo;

                @JsonbTypeInfo(key = "kind", value = {
                        @JsonbSubtype(alias = "one", type = JsonbPolyOne.class),
                        @JsonbSubtype(alias = "two", type = JsonbPolyTwo.class)
                })
                public interface JsonbPoly {}
                """;
        String one = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                @JqMapped
                public record JsonbPolyOne(String value) implements JsonbPoly {}
                """;
        String two = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                @JqMapped
                public record JsonbPolyTwo(int count) implements JsonbPoly {}
                """;
        URLClassLoader loader = compileSources(
                new String[]{"test.JsonbPoly", "test.JsonbPolyOne", "test.JsonbPolyTwo"},
                new String[]{base, one, two});
        Class<?> poly = Class.forName("test.JsonbPoly", true, loader);
        JqMapper mapper = JqMapper.create();
        Object value = mapper.fromJqValue(
                JqValues.parse("{\"kind\":\"one\",\"value\":\"x\"}"), poly);
        assertEquals("x", value.getClass().getMethod("value").invoke(value));
        String out = mapper.toJqValue(value).toJsonString();
        assertTrue(out.contains("\"kind\":\"one\""), out);
        assertTrue(out.contains("\"value\":\"x\""), out);
    }

    @Test
    void generatedMapping_jsonbTypeAdapterFieldUsesGeneratedConverter() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import jakarta.json.bind.adapter.JsonbAdapter;
                import jakarta.json.bind.annotation.JsonbTypeAdapter;

                @JqMapped
                public record JsonbAdapted(@JsonbTypeAdapter(IntTextAdapter.class) int value) {
                    public static class IntTextAdapter implements JsonbAdapter<Integer, String> {
                        @Override public String adaptToJson(Integer v) { return "v=" + v; }
                        @Override public Integer adaptFromJson(String text) {
                            return Integer.parseInt(text.substring(2));
                        }
                    }
                }
                """;

        Class<?> recordClass = compileAndLoad("test.JsonbAdapted", source);
        JqMapper mapper = JqMapper.create();
        Object r = mapper.fromJqValue(JqValues.parse("{\"value\":\"v=7\"}"), recordClass);
        assertEquals(7, recordClass.getMethod("value").invoke(r));
        assertEquals("{\"value\":\"v=7\"}", mapper.toJqValue(r).toJsonString());
    }

    @Test
    void generatedMapping_jsonbNumberFormatFieldUsesGeneratedConverter() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import jakarta.json.bind.annotation.JsonbNumberFormat;
                import java.math.BigDecimal;

                @JqMapped
                public record JsonbFormattedNumber(
                        @JsonbNumberFormat(value = "#0.00", locale = "de-DE") BigDecimal amount) {}
                """;

        Class<?> recordClass = compileAndLoad("test.JsonbFormattedNumber", source);
        JqMapper mapper = JqMapper.create();
        Object r = mapper.fromJqValue(
                JqValues.parse("{\"amount\":\"1234,50\"}"), recordClass);
        assertEquals(new java.math.BigDecimal("1234.50"),
                recordClass.getMethod("amount").invoke(r));
        assertEquals("{\"amount\":\"1234,50\"}", mapper.toJqValue(r).toJsonString());
    }

    @Test
    void generatedMapping_jsonbVisibilityFallsBackToReflectionBridge() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import jakarta.json.bind.annotation.JsonbVisibility;
                import jakarta.json.bind.config.PropertyVisibilityStrategy;
                import java.lang.reflect.Field;
                import java.lang.reflect.Method;

                @JqMapped
                @JsonbVisibility(JsonbVisibilityPojo.FieldsOnly.class)
                public class JsonbVisibilityPojo {
                    private String value = "field";
                    public JsonbVisibilityPojo() {}
                    public String getValue() { return "getter:" + value; }
                    public void setValue(String v) { this.value = "setter:" + v; }

                    public static class FieldsOnly implements PropertyVisibilityStrategy {
                        @Override public boolean isVisible(Field field) { return true; }
                        @Override public boolean isVisible(Method method) { return false; }
                    }
                }
                """;

        Class<?> pojoClass = compileAndLoad("test.JsonbVisibilityPojo", source);
        JqMapper mapper = JqMapper.create();
        Object p = mapper.fromJqValue(JqValues.parse("{\"value\":\"next\"}"), pojoClass);
        assertEquals("getter:next", pojoClass.getMethod("getValue").invoke(p));
        assertEquals("{\"value\":\"next\"}", mapper.toJqValue(p).toJsonString());
    }

    @Test
    void generatedMapping_jsonbPackageNillableDateFormatAndNumberFormat() throws Exception {
        String pkgInfo = """
                @jakarta.json.bind.annotation.JsonbNillable(false)
                @jakarta.json.bind.annotation.JsonbDateFormat("dd/MM/yyyy")
                @jakarta.json.bind.annotation.JsonbNumberFormat("#0.00")
                package pkgmeta;
                """;
        String recordSrc = """
                package pkgmeta;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.math.BigDecimal;
                import java.time.LocalDate;

                @JqMapped
                public record PkgMeta(LocalDate day, BigDecimal amount, String absent, String label) {}
                """;
        URLClassLoader loader = compileSources(
                new String[]{"pkgmeta.package-info", "pkgmeta.PkgMeta"},
                new String[]{pkgInfo, recordSrc});
        Class<?> recordClass = Class.forName("pkgmeta.PkgMeta", true, loader);
        JqMapper mapper = JqMapper.create();
        Object r = recordClass.getConstructor(java.time.LocalDate.class,
                java.math.BigDecimal.class, String.class, String.class)
                .newInstance(java.time.LocalDate.of(2026, 10, 14),
                        new java.math.BigDecimal("12.3"), null, "x");
        String out = mapper.toJqValue(r).toJsonString();
        assertEquals("{\"day\":\"14/10/2026\",\"amount\":\"12.30\",\"label\":\"x\"}", out);
        Object back = mapper.fromJqValue(JqValues.parse(out), recordClass);
        assertEquals(java.time.LocalDate.of(2026, 10, 14), recordClass.getMethod("day").invoke(back));
        assertEquals(new java.math.BigDecimal("12.30"), recordClass.getMethod("amount").invoke(back));
    }

    @Test
    void generatedMapping_jsonbTypeLevelAdapterOnNestedField() throws Exception {
        String value = """
                package test;

                import jakarta.json.bind.adapter.JsonbAdapter;
                import jakarta.json.bind.annotation.JsonbTypeAdapter;

                @JsonbTypeAdapter(MoneyTypeAdapter.class)
                public record MoneyType(int cents) {}
                """;
        String adapter = """
                package test;

                import jakarta.json.bind.adapter.JsonbAdapter;

                public class MoneyTypeAdapter implements JsonbAdapter<MoneyType, String> {
                    @Override public String adaptToJson(MoneyType value) { return value.cents() + "c"; }
                    @Override public MoneyType adaptFromJson(String text) {
                        return new MoneyType(Integer.parseInt(text.substring(0, text.length() - 1)));
                    }
                }
                """;
        String holder = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record AdapterHolder(MoneyType price) {}
                """;
        URLClassLoader loader = compileSources(
                new String[]{"test.MoneyType", "test.MoneyTypeAdapter", "test.AdapterHolder"},
                new String[]{value, adapter, holder});
        Class<?> holderClass = Class.forName("test.AdapterHolder", true, loader);
        Class<?> moneyClass = Class.forName("test.MoneyType", true, loader);
        Object money = moneyClass.getConstructor(int.class).newInstance(9);
        Object holderObj = holderClass.getConstructor(moneyClass).newInstance(money);
        JqMapper mapper = JqMapper.create();
        assertEquals("{\"price\":\"9c\"}", mapper.toJqValue(holderObj).toJsonString());
        Object back = mapper.fromJqValue(JqValues.parse("{\"price\":\"9c\"}"), holderClass);
        assertEquals(9, moneyClass.getMethod("cents").invoke(
                holderClass.getMethod("price").invoke(back)));
    }

    @Test
    void generatedMapping_bareJsonbPropertyOptsPrivateFieldIn() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import jakarta.json.bind.annotation.JsonbProperty;

                @JqMapped
                public class BareJsonbProperty {
                    private String secret = "hidden";
                    @JsonbProperty
                    private String value;

                    public BareJsonbProperty() {}
                }
                """;
        Class<?> pojoClass = compileAndLoad("test.BareJsonbProperty", source);
        JqMapper mapper = JqMapper.create();
        Object p = mapper.fromJqValue(JqValues.parse("{\"value\":\"bound\"}"), pojoClass);
        var field = pojoClass.getDeclaredField("value");
        field.setAccessible(true);
        assertEquals("bound", field.get(p));
        String out = mapper.toJqValue(p).toJsonString();
        assertEquals("{\"value\":\"bound\"}", out);
        assertFalse(out.contains("secret"), out);
    }

    @Test
    void generatedMapping_jsonbPropertyRenameKeepsNillableAndDefaultInclusion() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import jakarta.json.bind.annotation.JsonbNillable;
                import jakarta.json.bind.annotation.JsonbProperty;

                @JqMapped
                @JsonbNillable(true)
                public record RenamedNillable(@JsonbProperty("full_name") String name) {}
                """;
        String plain = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import jakarta.json.bind.annotation.JsonbProperty;

                @JqMapped
                public record RenamedDefault(@JsonbProperty("full_name") String name) {}
                """;
        URLClassLoader loader = compileSources(
                new String[]{"test.RenamedNillable", "test.RenamedDefault"},
                new String[]{source, plain});
        Class<?> withNillable = Class.forName("test.RenamedNillable", true, loader);
        Class<?> defaulted = Class.forName("test.RenamedDefault", true, loader);
        JqMapper mapper = JqMapper.create();
        assertEquals("{\"full_name\":null}", mapper.toJqValue(
                withNillable.getConstructor(String.class).newInstance((Object) null)).toJsonString());
        assertEquals("{\"full_name\":null}", mapper.toJqValue(
                defaulted.getConstructor(String.class).newInstance((Object) null)).toJsonString());
    }

    @Test
    void generatedMapping_jsonbDateOnNumberFailsCompile() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import jakarta.json.bind.annotation.JsonbDateFormat;

                @JqMapped
                public record JsonbDateOnInt(@JsonbDateFormat("yyyy") int day) {}
                """;
        com.google.testing.compile.Compilation compilation =
                com.google.testing.compile.Compiler.javac()
                        .withProcessors(new JqMapperProcessor())
                        .compile(com.google.testing.compile.JavaFileObjects.forSourceString(
                                "test.JsonbDateOnInt", source));
        com.google.testing.compile.CompilationSubject.assertThat(compilation).failed();
        com.google.testing.compile.CompilationSubject.assertThat(compilation)
                .hadErrorContaining("patterns need a date/time type");
    }

    @Test
    void generatedMapping_jsonbSupertypeAdapterOnSubtypeField() throws Exception {
        String shape = """
                package test;
                public interface AdapterShape {}
                """;
        String circle = """
                package test;
                public record AdapterCircle(String radius) implements AdapterShape {}
                """;
        String adapter = """
                package test;

                import jakarta.json.bind.adapter.JsonbAdapter;

                public class AdapterShapeText implements JsonbAdapter<AdapterShape, String> {
                    @Override public String adaptToJson(AdapterShape value) {
                        return "circle:" + ((AdapterCircle) value).radius();
                    }
                    @Override public AdapterShape adaptFromJson(String text) {
                        return new AdapterCircle(text.substring(7));
                    }
                }
                """;
        String holder = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import jakarta.json.bind.annotation.JsonbTypeAdapter;

                @JqMapped
                public record AdapterHolder(@JsonbTypeAdapter(AdapterShapeText.class)
                                            AdapterCircle shape) {}
                """;
        URLClassLoader loader = compileSources(
                new String[]{"test.AdapterShape", "test.AdapterCircle",
                        "test.AdapterShapeText", "test.AdapterHolder"},
                new String[]{shape, circle, adapter, holder});
        Class<?> holderClass = Class.forName("test.AdapterHolder", true, loader);
        Class<?> circleClass = Class.forName("test.AdapterCircle", true, loader);
        Object circleObj = circleClass.getConstructor(String.class).newInstance("2");
        Object holderObj = holderClass.getConstructor(circleClass).newInstance(circleObj);
        JqMapper mapper = JqMapper.create();
        assertEquals("{\"shape\":\"circle:2\"}", mapper.toJqValue(holderObj).toJsonString());
        Object back = mapper.fromJqValue(
                JqValues.parse("{\"shape\":\"circle:2\"}"), holderClass);
        assertEquals("2", circleClass.getMethod("radius").invoke(
                holderClass.getMethod("shape").invoke(back)));
    }

    @Test
    void generatedMapping_jsonbSubtypeAdapterOnSupertypeFieldFailsCompile() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import jakarta.json.bind.adapter.JsonbAdapter;
                import jakarta.json.bind.annotation.JsonbTypeAdapter;

                public record BadAdapterHolder(
                        @JsonbTypeAdapter(CircleOnlyAdapter.class) AdapterShape shape) {}

                interface AdapterShape {}
                record AdapterCircle(String radius) implements AdapterShape {}
                class CircleOnlyAdapter implements JsonbAdapter<AdapterCircle, String> {
                    @Override public String adaptToJson(AdapterCircle v) { return v.radius(); }
                    @Override public AdapterCircle adaptFromJson(String s) { return new AdapterCircle(s); }
                }
                """;
        String source2 = source.replace("public record BadAdapterHolder",
                "@JqMapped public record BadAdapterHolder");
        com.google.testing.compile.Compilation compilation =
                com.google.testing.compile.Compiler.javac()
                        .withProcessors(new JqMapperProcessor())
                        .compile(com.google.testing.compile.JavaFileObjects.forSourceString(
                                "test.BadAdapterHolder", source2));
        com.google.testing.compile.CompilationSubject.assertThat(compilation).failed();
    }

    @Test
    void generatedMapping_jsonbUnresolvedGenericAdapterFailsCompile() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import jakarta.json.bind.adapter.JsonbAdapter;
                import jakarta.json.bind.annotation.JsonbTypeAdapter;

                @JqMapped
                public record GenericAdapterHolder(
                        @JsonbTypeAdapter(GenericAdapter.class) String value) {}

                class GenericAdapter<T> implements JsonbAdapter<T, String> {
                    @Override public String adaptToJson(T v) { return String.valueOf(v); }
                    @Override public T adaptFromJson(String s) { return null; }
                }
                """;
        com.google.testing.compile.Compilation compilation =
                com.google.testing.compile.Compiler.javac()
                        .withProcessors(new JqMapperProcessor())
                        .compile(com.google.testing.compile.JavaFileObjects.forSourceString(
                                "test.GenericAdapterHolder", source));
        com.google.testing.compile.CompilationSubject.assertThat(compilation).failed();
        com.google.testing.compile.CompilationSubject.assertThat(compilation)
                .hadErrorContaining("must declare concrete JsonbAdapter");
    }

    @Test
    void generatedMapping_jsonbIgnoredFieldSkipsBridgeConverterHelper() throws Exception {
        String source = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import jakarta.json.bind.adapter.JsonbAdapter;
                import jakarta.json.bind.annotation.JsonbTransient;
                import jakarta.json.bind.annotation.JsonbTypeAdapter;

                @JqMapped
                public record IgnoredAdapterField(
                        String kept,
                        @JsonbTransient @JsonbTypeAdapter(BadAdapter.class) String broken) {}

                class BadAdapter implements JsonbAdapter<String, String> {
                    public BadAdapter(String required) {}
                    @Override public String adaptToJson(String v) { return v; }
                    @Override public String adaptFromJson(String s) { return s; }
                }
                """;
        Class<?> recordClass = compileAndLoad("test.IgnoredAdapterField", source);
        JqMapper mapper = JqMapper.create();
        Object r = mapper.fromJqValue(
                JqValues.parse("{\"kept\":\"k\",\"broken\":\"b\"}"), recordClass);
        assertEquals("k", recordClass.getMethod("kept").invoke(r));
        assertNull(recordClass.getMethod("broken").invoke(r));
        assertEquals("{\"kept\":\"k\"}", mapper.toJqValue(r).toJsonString());
    }

    @Test
    void generatedMapping_jsonbDefaultPackageHelperCompiles() throws Exception {
        String source = """
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import jakarta.json.bind.annotation.JsonbNumberFormat;
                import java.math.BigDecimal;

                @JqMapped
                public record DefaultPkgFormatted(@JsonbNumberFormat("#0.00") BigDecimal amount) {}
                """;
        URLClassLoader loader = compileSources(
                new String[]{"DefaultPkgFormatted"}, new String[]{source});
        Class<?> recordClass = Class.forName("DefaultPkgFormatted", true, loader);
        JqMapper mapper = JqMapper.create();
        Object r = recordClass.getConstructor(java.math.BigDecimal.class)
                .newInstance(new java.math.BigDecimal("12.3"));
        assertEquals("{\"amount\":\"12.30\"}", mapper.toJqValue(r).toJsonString());
    }

    @Test
    void generatedMapping_jsonbClassLevelAdapterGeneratesMapping() throws Exception {
        String boxed = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import jakarta.json.bind.annotation.JsonbTypeAdapter;

                @JqMapped
                @JsonbTypeAdapter(BoxedAdapter.class)
                public record BoxedValue(int cents) {}
                """;
        String adapter = """
                package test;

                import jakarta.json.bind.adapter.JsonbAdapter;

                public class BoxedAdapter implements JsonbAdapter<BoxedValue, String> {
                    @Override public String adaptToJson(BoxedValue value) {
                        return value.cents() + "c";
                    }
                    @Override public BoxedValue adaptFromJson(String text) {
                        return new BoxedValue(Integer.parseInt(
                                text.substring(0, text.length() - 1)));
                    }
                }
                """;
        URLClassLoader loader = compileSources(
                new String[]{"test.BoxedValue", "test.BoxedAdapter"},
                new String[]{boxed, adapter});
        Class<?> boxedClass = Class.forName("test.BoxedValue", true, loader);
        Class<?> mappingClass = Class.forName("test.BoxedValue_JqMapping", true, loader);
        Object mapping = mappingClass.getDeclaredConstructor().newInstance();
        JqMapper mapper = JqMapper.builder()
                .register((io.hyperfoil.tools.jjq.mapper.GeneratedMapping<?>) mapping)
                .build();
        Object value = mapper.fromJqValue(JqValues.parse("\"7c\""), boxedClass);
        assertEquals(7, boxedClass.getMethod("cents").invoke(value));
        assertEquals("\"7c\"", mapper.toJqValue(value).toJsonString());
    }

    private static java.util.Map<String, Long> linkedMap(Object... kv) {
        var m = new java.util.LinkedHashMap<String, Long>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], (Long) kv[i + 1]);
        }
        return m;
    }

    private static class InMemorySource extends SimpleJavaFileObject {
        private final String source;

        InMemorySource(String className, String source) {
            super(URI.create("string:///" + className.replace('.', '/') + Kind.SOURCE.extension), Kind.SOURCE);
            this.source = source;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return source;
        }
    }

    private static void deleteDir(Path dir) throws IOException {
        if (Files.exists(dir)) {
            Files.walk(dir)
                    .sorted(java.util.Comparator.reverseOrder())
                    .map(Path::toFile)
                    .forEach(File::delete);
        }
    }
}
