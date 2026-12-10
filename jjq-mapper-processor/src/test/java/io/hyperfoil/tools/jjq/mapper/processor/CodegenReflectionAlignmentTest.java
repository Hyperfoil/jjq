package io.hyperfoil.tools.jjq.mapper.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.mapper.GeneratedMapping;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.jackson.JacksonAnnotationBridge;
import io.hyperfoil.tools.jjq.value.JqValues;

/**
 * Differential alignment of processor-generated mappings with the runtime
 * {@code ClassMapping} + {@code JacksonAnnotationBridge} path (issue #286):
 * each fixture compiles TWICE — once with the processor (generated face)
 * and once without it (reflection face). The twin-compile split is load
 * bearing: {@code JqMapper.fromJson} consults by-declaration DirectReader
 * discovery (#281) against the target type's own classloader, so a
 * reflection face run off the processor-compiled classes would silently
 * consume the generated mapping and the differential would compare the
 * generated code with itself. Both faces must serialize identically and
 * bind identical values from identical documents. Databind annotations
 * absent from this module's classpath are supplied as stub units in the
 * fixture compile; the runtime bridge reads them by simple name and the
 * processor by suffix, so stubs exercise both faces.
 */
class CodegenReflectionAlignmentTest {

    private interface MapperLike {
        String toJson(Object instance) throws Exception;

        Object fromJson(String json) throws Exception;
    }

    private record Faces(Class<?> genType, Class<?> refType,
                         MapperLike generated, MapperLike reflection) {
        void assertRoundTripEqual(String json, String... getters) throws Exception {
            Object fromGen = generated.fromJson(json);
            assertNotNull(fromGen, "generated face returned null for " + json);
            Object fromRef = reflection.fromJson(json);
            assertNotNull(fromRef, "reflection face returned null for " + json);
            for (String getter : getters) {
                Method gm = genType.getMethod(getter);
                Method rm = refType.getMethod(getter);
                assertEquals(rm.invoke(fromRef), gm.invoke(fromGen),
                        getter + " differs between generated and reflection binding");
            }
            assertEquals(reflection.toJson(fromRef), generated.toJson(fromGen),
                    "serialization differs between generated and reflection");
        }

        void assertBothReject(String json) {
            Exception genEx = null;
            Exception refEx = null;
            try {
                generated.fromJson(json);
            } catch (Exception e) {
                genEx = e;
            }
            try {
                reflection.fromJson(json);
            } catch (Exception e) {
                refEx = e;
            }
            assertNotNull(genEx, "generated accepted a doc both faces must reject: " + json);
            assertNotNull(refEx, "reflection accepted a doc both faces must reject: " + json);
        }
    }

    @SuppressWarnings("unchecked")
    private static Faces faces(URLClassLoader genLoader, URLClassLoader refLoader,
            String className, String mappingName) throws Exception {
        Class<?> genType = Class.forName(className, false, genLoader);
        Class<?> refType = Class.forName(className, false, refLoader);
        Class<? extends GeneratedMapping<?>> mappingClass =
                (Class<? extends GeneratedMapping<?>>) Class.forName(mappingName, false, genLoader);
        GeneratedMapping<?> mapping = mappingClass.getDeclaredConstructor().newInstance();
        // Lenient about unknown keys on both faces (the JqMapper default):
        // fixture documents intentionally carry keys neither path binds
        // (transient fields, deserialization-skipped names).
        JqMapper reflectionMapper = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge()).build();

        MapperLike generated = new MapperLike() {
            @Override
            @SuppressWarnings("unchecked")
            public String toJson(Object instance) {
                return ((GeneratedMapping<Object>) mapping)
                        .toJqValue(instance, reflectionMapper).toJsonString();
            }

            @Override
            @SuppressWarnings("unchecked")
            public Object fromJson(String json) {
                GeneratedMapping<Object> m = (GeneratedMapping<Object>) mapping;
                // The mapper's own generated route: DirectReader single pass
                // first, tree parsing on fallback.
                var reader = m.directReader();
                if (reader != null) {
                    try {
                        return reader.read(json.getBytes(
                                java.nio.charset.StandardCharsets.UTF_8), reflectionMapper);
                    } catch (io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException fallback) {
                        // fall through to the tree
                    }
                }
                return m.fromJqValue(JqValues.parse(json), reflectionMapper);
            }
        };
        MapperLike reflection = new MapperLike() {
            @Override
            public String toJson(Object instance) {
                return reflectionMapper.toJson(instance);
            }

            @Override
            public Object fromJson(String json) {
                return reflectionMapper.fromJson(json, refType);
            }
        };
        return new Faces(genType, refType, generated, reflection);
    }

    private static URLClassLoader compile(String className, String source) throws Exception {
        return compile(new String[] { className }, new String[] { source }, true);
    }

    private static URLClassLoader compile(String[] classNames, String[] sources) throws Exception {
        return compile(classNames, sources, true);
    }

    private static URLClassLoader compilePlain(String className, String source) throws Exception {
        return compile(new String[] { className }, new String[] { source }, false);
    }

    private static URLClassLoader compilePlain(String[] classNames, String[] sources) throws Exception {
        return compile(classNames, sources, false);
    }

    /** Multi-unit fixture compile (annotation stubs alongside the fixture). */
    private static URLClassLoader compile(String[] classNames, String[] sources, boolean processor)
            throws Exception {
        Path outDir = Files.createTempDirectory("jjq-align");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        var units = new java.util.ArrayList<JavaFileObject>();
        for (int i = 0; i < classNames.length; i++) {
            String className = classNames[i];
            String source = sources[i];
            units.add(new javax.tools.SimpleJavaFileObject(
                    java.net.URI.create("string:///" + className.replace('.', '/') + ".java"),
                    JavaFileObject.Kind.SOURCE) {
                @Override
                public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                    return source;
                }
            });
        }
        var diagnostics = new javax.tools.DiagnosticCollector<JavaFileObject>();
        var task = compiler.getTask(null, null, diagnostics,
                java.util.List.of("-d", outDir.toString(),
                        "-classpath", System.getProperty("java.class.path")),
                null, units);
        if (processor) {
            task.setProcessors(java.util.List.of(new JqMapperProcessor()));
        }
        assertTrue(task.call(), "fixture must compile: " + diagnostics.getDiagnostics());
        return new URLClassLoader(new java.net.URL[] { outDir.toUri().toURL() },
                CodegenReflectionAlignmentTest.class.getClassLoader());
    }

    // ------------------------------------------------------------------
    // Points 1 + 2: superclass fields, shadowing, transient skip on POJOs
    // ------------------------------------------------------------------

    private static final String SUPER_SOURCE = """
            package align;
            import io.hyperfoil.tools.jjq.mapper.JqMapped;
            public class SuperModels {
                public static class Base {
                    public String inherited;
                    public String shadowed;
                    public transient String scratch;
                    public String getInherited() { return inherited; }
                    public String getScratch() { return scratch; }
                }
                @JqMapped
                public static class Derived extends Base {
                    public String own;
                    public String shadowed;
                    public String getOwn() { return own; }
                    public String getShadowedSub() { return shadowed; }
                }
            }
            """;

    @Test
    void superclassFieldsAndTransientSkipAlign() throws Exception {
        try (URLClassLoader gen = compile("align.SuperModels", SUPER_SOURCE);
                URLClassLoader ref = compilePlain("align.SuperModels", SUPER_SOURCE)) {
            Faces faces = faces(gen, ref, "align.SuperModels$Derived",
                    "align.SuperModels_Derived_JqMapping");
            // Inherited fields bind and serialize identically; a subclass
            // field shadows the superclass one (subclass-first walk, exactly
            // like ClassMapping.forClass's seenFieldNames — the subclass-side
            // getter sees the bound value, never the shadowed base field);
            // transient never binds on either path.
            faces.assertRoundTripEqual(
                    "{\"inherited\":\"base\",\"own\":\"sub\",\"shadowed\":\"winner\","
                            + "\"scratch\":\"dropped\"}",
                    "getInherited", "getOwn", "getShadowedSub", "getScratch");
        }
    }

    // ------------------------------------------------------------------
    // Point 3: @JsonAlias on records (backing-field attachment)
    // ------------------------------------------------------------------

    private static final String ALIAS_SOURCE = """
            package align;
            import io.hyperfoil.tools.jjq.mapper.JqMapped;
            import com.fasterxml.jackson.annotation.JsonAlias;
            @JqMapped
            public record AliasRecord(@JsonAlias({"labelAlias"}) String label, int count) {}
            """;

    @Test
    void recordJsonAliasAligns() throws Exception {
        try (URLClassLoader gen = compile("align.AliasRecord", ALIAS_SOURCE);
                URLClassLoader ref = compilePlain("align.AliasRecord", ALIAS_SOURCE)) {
            Faces faces = faces(gen, ref, "align.AliasRecord", "align.AliasRecord_JqMapping");
            // Primary key binds identically.
            faces.assertRoundTripEqual("{\"label\":\"x\",\"count\":1}", "label");
            // The alias key binds through the backing-field annotation on
            // both paths (pre-fix the processor missed it entirely).
            faces.assertRoundTripEqual("{\"labelAlias\":\"x\",\"count\":1}", "label");
        }
    }

    // ------------------------------------------------------------------
    // Point 5: accessor-placed annotations on POJOs
    // ------------------------------------------------------------------

    private static final String ACCESSOR_SOURCE = """
            package align;
            import io.hyperfoil.tools.jjq.mapper.JqMapped;
            import com.fasterxml.jackson.annotation.JsonAlias;
            import com.fasterxml.jackson.annotation.JsonFormat;
            import com.fasterxml.jackson.annotation.JsonProperty;
            @JqMapped
            public class AccessorPojo {
                private String name;
                private int age;
                private int pin;
                private String secret;
                private java.time.LocalDate day;
                public String getName() { return name; }
                @JsonProperty("renamed-getter")
                @JsonAlias({"nameAlias"})
                public void setName(String name) { this.name = name; }
                @JsonProperty(value = "age-access", required = true)
                public int getAge() { return age; }
                public void setAge(int age) { this.age = age; }
                @JsonProperty("pin-access")
                @JsonFormat(shape = JsonFormat.Shape.STRING)
                public void setPin(int pin) { this.pin = pin; }
                public int getPin() { return pin; }
                @JsonProperty(value = "secret", access = JsonProperty.Access.WRITE_ONLY)
                public void setSecret(String secret) { this.secret = secret; }
                public String getSecret() { return secret; }
                @JsonProperty("day-access")
                @JsonFormat(pattern = "yyyy/MM/dd")
                public void setDay(java.time.LocalDate day) { this.day = day; }
                public java.time.LocalDate getDay() { return day; }
            }
            """;

    @Test
    void accessorPlacedJsonPropertyAligns() throws Exception {
        try (URLClassLoader gen = compile("align.AccessorPojo", ACCESSOR_SOURCE);
                URLClassLoader ref = compilePlain("align.AccessorPojo", ACCESSOR_SOURCE)) {
            Faces faces = faces(gen, ref, "align.AccessorPojo",
                    "align.AccessorPojo_JqMapping");
            // Every accessor-placed annotation kind merges field-then-getter-
            // then-setter (mirror of the runtime selfThenAccessors order):
            // setter rename + alias, getter rename + required, setter shape
            // STRING, setter WRITE_ONLY access, setter date pattern. The
            // WRITE_ONLY pin never serializes; the STRING pin serializes
            // quoted; the pattern binds and re-emits yyyy/MM/dd.
            faces.assertRoundTripEqual(
                    "{\"renamed-getter\":\"n\",\"age-access\":42,"
                            + "\"pin-access\":\"777\",\"secret\":\"s\","
                            + "\"day-access\":\"2026/12/10\"}",
                    "getName", "getAge", "getPin", "getSecret", "getDay");
            // The setter-placed alias binds identically.
            faces.assertRoundTripEqual(
                    "{\"nameAlias\":\"n\",\"age-access\":42,"
                            + "\"pin-access\":\"777\",\"secret\":\"s\","
                            + "\"day-access\":\"2026/12/10\"}",
                    "getName", "getAge", "getPin", "getSecret", "getDay");
            // Getter-placed required=true: a missing age-access fails
            // binding on both faces.
            faces.assertBothReject(
                    "{\"renamed-getter\":\"n\",\"pin-access\":\"777\","
                            + "\"secret\":\"s\",\"day-access\":\"2026/12/10\"}");
        }
    }

    // ------------------------------------------------------------------
    // Point 4: @JsonNaming strategy
    // ------------------------------------------------------------------

    private static final String JSON_NAMING_STUB = """
            package tools.jackson.databind.annotation;
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
            public @interface JsonNaming {
                Class<?> value();
            }
            """;

    private static final String NAMING_STRATEGIES_STUB = """
            package tools.jackson.databind;
            public class PropertyNamingStrategies {
                public static class SnakeCaseStrategy { }
            }
            """;

    private static final String NAMING_SOURCE = """
            package align;
            import io.hyperfoil.tools.jjq.mapper.JqMapped;
            import tools.jackson.databind.annotation.JsonNaming;
            import tools.jackson.databind.PropertyNamingStrategies;
            @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
            @JqMapped
            public class SnakeDto {
                public String firstName;
                public int accountBalance;
                public String getFirstName() { return firstName; }
                public int getAccountBalance() { return accountBalance; }
            }
            """;

    @Test
    void jsonNamingStrategyAligns() throws Exception {
        try (URLClassLoader gen = compile(
                new String[] {
                        "tools.jackson.databind.annotation.JsonNaming",
                        "tools.jackson.databind.PropertyNamingStrategies",
                        "align.SnakeDto" },
                new String[] { JSON_NAMING_STUB, NAMING_STRATEGIES_STUB, NAMING_SOURCE });
                URLClassLoader ref = compilePlain(
                new String[] {
                        "tools.jackson.databind.annotation.JsonNaming",
                        "tools.jackson.databind.PropertyNamingStrategies",
                        "align.SnakeDto" },
                new String[] { JSON_NAMING_STUB, NAMING_STRATEGIES_STUB, NAMING_SOURCE })) {
            Faces faces = faces(gen, ref, "align.SnakeDto", "align.SnakeDto_JqMapping");
            // Snake_case wire names apply on both faces for binding and
            // serialization (pre-fix the processor ignored @JsonNaming).
            faces.assertRoundTripEqual(
                    "{\"first_name\":\"ann\",\"account_balance\":5}",
                    "getFirstName", "getAccountBalance");
        }
    }

    // ------------------------------------------------------------------
    // Point 6: @JsonDeserialize without builder codegens normally
    // ------------------------------------------------------------------

    private static final String JSON_DESERIALIZE_STUB = """
            package tools.jackson.databind.annotation;
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
            public @interface JsonDeserialize {
                Class<?> builder() default Void.class;
            }
            """;

    private static final String BARE_SOURCE = """
            package align;
            import io.hyperfoil.tools.jjq.mapper.JqMapped;
            import tools.jackson.databind.annotation.JsonDeserialize;
            @JsonDeserialize
            @JqMapped
            public record PlainRecord(String name, int count) {}
            """;

    @Test
    void bareJsonDeserializeCodegensNormally() throws Exception {
        try (URLClassLoader gen = compile(
                new String[] {
                        "tools.jackson.databind.annotation.JsonDeserialize",
                        "align.PlainRecord" },
                new String[] { JSON_DESERIALIZE_STUB, BARE_SOURCE });
                URLClassLoader ref = compilePlain(
                new String[] {
                        "tools.jackson.databind.annotation.JsonDeserialize",
                        "align.PlainRecord" },
                new String[] { JSON_DESERIALIZE_STUB, BARE_SOURCE })) {
            Faces faces = faces(gen, ref, "align.PlainRecord",
                    "align.PlainRecord_JqMapping");
            // A bare @JsonDeserialize is not a builder marker: codegen
            // proceeds normally and the reflection face agrees (pre-fix the
            // processor aborted codegen with a compile error).
            faces.assertRoundTripEqual("{\"name\":\"n\",\"count\":2}", "name");
        }
    }

    // ------------------------------------------------------------------
    // Point 7: @JsonIgnoreProperties allowGetters/allowSetters residuals
    // ------------------------------------------------------------------

    private static final String DIRECTIONAL_SOURCE = """
            package align;
            import io.hyperfoil.tools.jjq.mapper.JqMapped;
            import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
            public class DirectionalModels {
                @JqMapped
                @JsonIgnoreProperties(value = {"skippedOnly"}, allowGetters = true)
                public static class DeserOnly {
                    public String kept;
                    public String skippedOnly;
                    public String getKept() { return kept; }
                    public String getSkippedOnly() { return skippedOnly; }
                    public void setKept(String kept) { this.kept = kept; }
                    public void setSkippedOnly(String skippedOnly) { this.skippedOnly = skippedOnly; }
                }
                @JqMapped
                @JsonIgnoreProperties(value = {"serOnly"}, allowSetters = true)
                public static class SerOnly {
                    public String kept;
                    public String serOnly;
                    public String getKept() { return kept; }
                    public String getSerOnly() { return serOnly; }
                    public void setKept(String kept) { this.kept = kept; }
                    public void setSerOnly(String serOnly) { this.serOnly = serOnly; }
                }
                @JqMapped
                @JsonIgnoreProperties(value = {"rcSerOnly"}, allowSetters = true)
                public record SerOnlyRecord(String kept, String rcSerOnly) {}
            }
            """;

    @Test
    void directionalJsonIgnorePropertiesAlign() throws Exception {
        try (URLClassLoader gen = compile("align.DirectionalModels", DIRECTIONAL_SOURCE);
                URLClassLoader ref = compilePlain("align.DirectionalModels", DIRECTIONAL_SOURCE)) {
            // allowGetters waives only the ser direction: "skippedOnly"
            // deserialization is skipped on both paths while serialization
            // still emits the property (null here).
            Faces deserOnly = faces(gen, ref, "align.DirectionalModels$DeserOnly",
                    "align.DirectionalModels_DeserOnly_JqMapping");
            deserOnly.assertRoundTripEqual(
                    "{\"kept\":\"a\",\"skippedOnly\":\"dropped\"}",
                    "getKept", "getSkippedOnly");
            // allowSetters waives only the deser direction: "serOnly" binds
            // on both paths but never serializes.
            Faces serOnly = faces(gen, ref, "align.DirectionalModels$SerOnly",
                    "align.DirectionalModels_SerOnly_JqMapping");
            serOnly.assertRoundTripEqual(
                    "{\"kept\":\"a\",\"serOnly\":\"kept-in\"}",
                    "getKept", "getSerOnly");
            // Same ser-side residual on a record (the runtime applies
            // ClassLevelIgnore votes to record components too).
            Faces record = faces(gen, ref, "align.DirectionalModels$SerOnlyRecord",
                    "align.DirectionalModels_SerOnlyRecord_JqMapping");
            record.assertRoundTripEqual(
                    "{\"kept\":\"a\",\"rcSerOnly\":\"bound\"}",
                    "kept", "rcSerOnly");
        }
    }
}
