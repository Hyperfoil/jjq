package io.hyperfoil.tools.jjq.mapper.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import org.junit.jupiter.api.io.TempDir;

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
 * generated code with itself. Both faces must serialize identically (tree
 * AND buffered appendJson) and bind identical values from identical
 * documents. Databind annotations absent from this module's classpath are
 * supplied as stub units in the fixture compile; the runtime bridge reads
 * them by simple name and the processor by suffix, so stubs exercise both
 * faces.
 */
class CodegenReflectionAlignmentTest {

    @TempDir
    Path alignDir;

    private interface MapperLike {
        String toJson(Object instance) throws Exception;

        /** Generated face only: the buffered appendJson fast path. */
        String toJsonDirect(Object instance) throws Exception;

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
            String direct = generated.toJsonDirect(fromGen);
            assertEquals(generated.toJson(fromGen), direct,
                    "generated appendJson disagrees with its own tree form");
            assertEquals(reflection.toJson(fromRef), direct,
                    "serialization differs between generated and reflection");
        }

        /** Field-value pin: assert declared fields (no getters needed). */
        void assertFieldsBind(String json, String... fieldNames) throws Exception {
            Object fromGen = generated.fromJson(json);
            Object fromRef = reflection.fromJson(json);
            for (String fieldName : fieldNames) {
                assertEquals(fieldOf(refType, fromRef, fieldName),
                        fieldOf(genType, fromGen, fieldName),
                        fieldName + " differs between generated and reflection binding");
            }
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

        void assertBothAccept(String json) throws Exception {
            assertNotNull(generated.fromJson(json),
                    "generated rejected a doc both faces accept: " + json);
            assertNotNull(reflection.fromJson(json),
                    "reflection rejected a doc both faces accept: " + json);
        }

        private static Object fieldOf(Class<?> type, Object instance, String name)
                throws Exception {
            for (Class<?> level = type; level != null; level = level.getSuperclass()) {
                try {
                    java.lang.reflect.Field f = level.getDeclaredField(name);
                    f.setAccessible(true);
                    return f.get(instance);
                } catch (NoSuchFieldException e) {
                    // walk up
                }
            }
            throw new NoSuchFieldException(name + " on " + type.getName());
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
            public String toJsonDirect(Object instance) {
                StringBuilder sb = new StringBuilder();
                ((GeneratedMapping<Object>) mapping).appendJson(instance, sb, reflectionMapper);
                return sb.toString();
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
            public String toJsonDirect(Object instance) {
                return toJson(instance);
            }

            @Override
            public Object fromJson(String json) {
                return reflectionMapper.fromJson(json, refType);
            }
        };
        return new Faces(genType, refType, generated, reflection);
    }

    // ------------------------------------------------------------------
    // Fixture compile harness (twin-compile; @TempDir cleans up)
    // ------------------------------------------------------------------

    private record CompileRun(boolean ok, String diagnostics, Path outDir) {}

    private static CompileRun compileRun(Path base, String[] classNames, String[] sources,
            boolean processor) throws Exception {
        Path outDir = Files.createTempDirectory(base, "jjq-align-");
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
        boolean ok = task.call();
        String diags = diagnostics.getDiagnostics().stream()
                .map(Object::toString)
                .collect(java.util.stream.Collectors.joining("\n"));
        return new CompileRun(ok, diags, outDir);
    }

    private static URLClassLoader loader(Path outDir) throws Exception {
        return new URLClassLoader(new java.net.URL[] { outDir.toUri().toURL() },
                CodegenReflectionAlignmentTest.class.getClassLoader());
    }

    private static URLClassLoader compile(Path base, String className, String source)
            throws Exception {
        return compile(base, new String[] { className }, new String[] { source }, true);
    }

    private static URLClassLoader compile(Path base, String[] classNames, String[] sources)
            throws Exception {
        return compile(base, classNames, sources, true);
    }

    private static URLClassLoader compilePlain(Path base, String className, String source)
            throws Exception {
        return compile(base, new String[] { className }, new String[] { source }, false);
    }

    private static URLClassLoader compilePlain(Path base, String[] classNames, String[] sources)
            throws Exception {
        return compile(base, classNames, sources, false);
    }

    private static URLClassLoader compile(Path base, String[] classNames, String[] sources,
            boolean processor) throws Exception {
        CompileRun run = compileRun(base, classNames, sources, processor);
        assertTrue(run.ok(), "fixture must compile: " + run.diagnostics());
        return loader(run.outDir());
    }

    // ------------------------------------------------------------------
    // Points 1 + 2 (+ review B1a/B2): superclass fields, shadowing,
    // transient skip, inherited private fields, bad accessor shapes
    // ------------------------------------------------------------------

    private static final String SUPER_SOURCE = """
            package align;
            import io.hyperfoil.tools.jjq.mapper.JqMapped;
            import com.fasterxml.jackson.annotation.JsonProperty;
            public class SuperModels {
                public static class Base {
                    public String inherited;
                    public String shadowed;
                    public transient String scratch;
                    private String sealed;
                    private String trouble;
                    private String hidden;
                    public String getInherited() { return inherited; }
                    public String getScratch() { return scratch; }
                    public String getTrouble(int idx) { return "bad-" + idx; }
                    @JsonProperty("trouble-access")
                    public String getTrouble() { return trouble; }
                    private String getHidden() { return hidden; }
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
        try (URLClassLoader gen = compile(alignDir, "align.SuperModels", SUPER_SOURCE);
                URLClassLoader ref = compilePlain(alignDir, "align.SuperModels", SUPER_SOURCE)) {
            Faces faces = faces(gen, ref, "align.SuperModels$Derived",
                    "align.SuperModels_Derived_JqMapping");
            // Inherited fields bind and serialize identically. The no-accessor
            // private fields (sealed, hidden) are NOT properties on either
            // face — runtime #95.2 Jackson parity drops a non-public field
            // with neither a public accessor pair nor an explicit opt-in
            // (pre-fix the processor crashed mapping init with
            // NoSuchFieldException, or emitted instance.getHidden() calls
            // that cannot compile). The private trouble field stays a
            // property through its public getter: renamed via the annotated
            // 0-arg overload (pre-fix the wrong-arity getTrouble(int)
            // shadowed it), written through the F_ walk on the superclass.
            // A subclass field shadows the superclass one; transient never
            // binds.
            String doc = "{\"inherited\":\"base\",\"own\":\"sub\",\"shadowed\":\"winner\","
                    + "\"scratch\":\"dropped\",\"sealed\":\"s\",\"trouble-access\":\"t\","
                    + "\"hidden\":\"h\"}";
            faces.assertRoundTripEqual(doc,
                    "getInherited", "getOwn", "getShadowedSub", "getScratch");
            faces.assertFieldsBind(doc, "sealed", "trouble", "hidden", "inherited", "shadowed");
        }
    }

    // ------------------------------------------------------------------
    // Review B1b: cross-package protected/package-private superclass fields
    // ------------------------------------------------------------------

    private static final String ALIEN_SOURCE = """
            package crosspkg;
            public class AlienBase {
                protected String guarded;
                protected String guardedSetter;
                public void setGuardedSetter(String guardedSetter) {
                    this.guardedSetter = guardedSetter;
                }
            }
            """;

    private static final String CROSS_SOURCE = """
            package align;
            import io.hyperfoil.tools.jjq.mapper.JqMapped;
            import crosspkg.AlienBase;
            @JqMapped
            public class CrossDerived extends AlienBase {
                public String own;
                public String getOwn() { return own; }
            }
            """;

    @Test
    void crossPackageInheritedFieldsBind() throws Exception {
        try (URLClassLoader gen = compile(alignDir,
                new String[] { "crosspkg.AlienBase", "align.CrossDerived" },
                new String[] { ALIEN_SOURCE, CROSS_SOURCE });
                URLClassLoader ref = compilePlain(alignDir,
                new String[] { "crosspkg.AlienBase", "align.CrossDerived" },
                new String[] { ALIEN_SOURCE, CROSS_SOURCE })) {
            Faces faces = faces(gen, ref, "align.CrossDerived",
                    "align.CrossDerived_JqMapping");
            // A protected superclass field across packages with no public
            // accessor is not a property on either face (#95.2 parity —
            // pre-fix the generated mapping emitted instance.guarded writes
            // that cannot compile; the mapping is not a subclass of
            // AlienBase). With a public setter the field binds on both
            // faces: the generated writes through the setter and READS
            // through the cross-package reflection-handle walk, exactly
            // like the runtime's lookupFor(declaringClass) read.
            String doc = "{\"guarded\":\"g\",\"guardedSetter\":\"gs\",\"own\":\"o\"}";
            faces.assertRoundTripEqual(doc, "getOwn");
            faces.assertFieldsBind(doc, "guarded", "guardedSetter");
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
        try (URLClassLoader gen = compile(alignDir, "align.AliasRecord", ALIAS_SOURCE);
                URLClassLoader ref = compilePlain(alignDir, "align.AliasRecord", ALIAS_SOURCE)) {
            Faces faces = faces(gen, ref, "align.AliasRecord", "align.AliasRecord_JqMapping");
            // Primary key binds identically.
            faces.assertRoundTripEqual("{\"label\":\"x\",\"count\":1}", "label");
            // The alias key binds through the backing-field annotation on
            // both paths (pre-fix the processor missed it entirely).
            faces.assertRoundTripEqual("{\"labelAlias\":\"x\",\"count\":1}", "label");
        }
    }

    // ------------------------------------------------------------------
    // Point 5 (+ review B3/AUTO): accessor-placed annotations on POJOs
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
                private String autoAcl;
                public String open;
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
                @JsonProperty(value = "auto-access", access = JsonProperty.Access.AUTO)
                public String getAutoAcl() { return autoAcl; }
                @JsonProperty(value = "auto-access", access = JsonProperty.Access.WRITE_ONLY)
                public void setAutoAcl(String autoAcl) { this.autoAcl = autoAcl; }
                @JsonProperty(value = "open-access", required = true)
                public String getOpen() { return open; }
            }
            """;

    @Test
    void accessorPlacedJsonPropertyAligns() throws Exception {
        try (URLClassLoader gen = compile(alignDir, "align.AccessorPojo", ACCESSOR_SOURCE);
                URLClassLoader ref = compilePlain(alignDir, "align.AccessorPojo", ACCESSOR_SOURCE)) {
            Faces faces = faces(gen, ref, "align.AccessorPojo",
                    "align.AccessorPojo_JqMapping");
            // Every accessor-placed annotation kind merges field-then-getter-
            // then-setter (mirror of the runtime selfThenAccessors order):
            // setter rename + alias, getter rename + required, setter shape
            // STRING, setter WRITE_ONLY access, setter date pattern. Also:
            // getter-placed rename + required apply even on a PUBLIC field
            // (pre-fix the merge was skipped there), and an explicit
            // Access.AUTO is not a verdict — the setter's WRITE_ONLY still
            // suppresses serialization.
            String doc = "{\"renamed-getter\":\"n\",\"age-access\":42,"
                    + "\"pin-access\":\"777\",\"secret\":\"s\","
                    + "\"day-access\":\"2026/12/10\",\"auto-access\":\"w\","
                    + "\"open-access\":\"v\"}";
            faces.assertRoundTripEqual(doc,
                    "getName", "getAge", "getPin", "getSecret", "getDay",
                    "getAutoAcl", "getOpen");
            // The setter-placed alias binds identically.
            faces.assertRoundTripEqual(
                    "{\"nameAlias\":\"n\",\"age-access\":42,"
                            + "\"pin-access\":\"777\",\"secret\":\"s\","
                            + "\"day-access\":\"2026/12/10\",\"auto-access\":\"w\","
                            + "\"open-access\":\"v\"}",
                    "getName", "getAge", "getPin", "getSecret", "getDay",
                    "getAutoAcl", "getOpen");
            // Getter-placed required=true: a missing age-access fails
            // binding on both faces.
            faces.assertBothReject(
                    "{\"renamed-getter\":\"n\",\"pin-access\":\"777\",\"secret\":\"s\","
                            + "\"day-access\":\"2026/12/10\",\"auto-access\":\"w\","
                            + "\"open-access\":\"v\"}");
            // ... and the same on a public field: a missing open-access
            // fails on both faces.
            faces.assertBothReject(
                    "{\"renamed-getter\":\"n\",\"age-access\":42,\"pin-access\":\"777\","
                            + "\"secret\":\"s\",\"day-access\":\"2026/12/10\",\"auto-access\":\"w\"}");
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
        try (URLClassLoader gen = compile(alignDir,
                new String[] {
                        "tools.jackson.databind.annotation.JsonNaming",
                        "tools.jackson.databind.PropertyNamingStrategies",
                        "align.SnakeDto" },
                new String[] { JSON_NAMING_STUB, NAMING_STRATEGIES_STUB, NAMING_SOURCE });
                URLClassLoader ref = compilePlain(alignDir,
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
    // Point 6 (+ review B5): @JsonDeserialize builder handling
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
        try (URLClassLoader gen = compile(alignDir,
                new String[] {
                        "tools.jackson.databind.annotation.JsonDeserialize",
                        "align.PlainRecord" },
                new String[] { JSON_DESERIALIZE_STUB, BARE_SOURCE });
                URLClassLoader ref = compilePlain(alignDir,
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

    private static final String VOID_BUILDER_SOURCE = """
            package align;
            import io.hyperfoil.tools.jjq.mapper.JqMapped;
            import tools.jackson.databind.annotation.JsonDeserialize;
            @JsonDeserialize(builder = Void.class)
            @JqMapped
            public class VoidBuilderPojo {
                public String val;
                public String getVal() { return val; }
                public void setVal(String val) { this.val = val; }
            }
            """;

    @Test
    void explicitVoidBuilderCodegensNormally() throws Exception {
        try (URLClassLoader gen = compile(alignDir,
                new String[] {
                        "tools.jackson.databind.annotation.JsonDeserialize",
                        "align.VoidBuilderPojo" },
                new String[] { JSON_DESERIALIZE_STUB, VOID_BUILDER_SOURCE });
                URLClassLoader ref = compilePlain(alignDir,
                new String[] {
                        "tools.jackson.databind.annotation.JsonDeserialize",
                        "align.VoidBuilderPojo" },
                new String[] { JSON_DESERIALIZE_STUB, VOID_BUILDER_SOURCE })) {
            // Explicit builder=Void is the none-sentinel, matching the
            // runtime bridge's Void check (pre-fix the processor emitted a
            // fatal "Builder java.lang.Void needs a no-arg constructor").
            Faces faces = faces(gen, ref, "align.VoidBuilderPojo",
                    "align.VoidBuilderPojo_JqMapping");
            faces.assertRoundTripEqual("{\"val\":\"v\"}", "getVal");
        }
    }

    // ------------------------------------------------------------------
    // Point 7 (+ review B6): @JsonIgnoreProperties allowGetters/Setters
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
        try (URLClassLoader gen = compile(alignDir, "align.DirectionalModels", DIRECTIONAL_SOURCE);
                URLClassLoader ref = compilePlain(alignDir, "align.DirectionalModels",
                        DIRECTIONAL_SOURCE)) {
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

    private static final String SPLIT_SOURCE = """
            package align;
            import io.hyperfoil.tools.jjq.mapper.JqMapped;
            import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
            import com.fasterxml.jackson.annotation.JsonProperty;
            public class SplitModels {
                @JsonIgnoreProperties(value = {"splitOnly"}, allowGetters = true)
                public static class BaseSplit {
                    public String kept;
                    @JsonProperty(value = "splitOnly", required = true)
                    public String splitOnly;
                    public String getKept() { return kept; }
                    public String getSplitOnly() { return splitOnly; }
                }
                @JqMapped
                @JsonIgnoreProperties(value = {"splitOnly"}, allowSetters = true)
                public static class ChildSplit extends BaseSplit {
                }
            }
            """;

    @Test
    void splitIgnoreAcrossHierarchyDropsName() throws Exception {
        try (URLClassLoader gen = compile(alignDir, "align.SplitModels", SPLIT_SOURCE);
                URLClassLoader ref = compilePlain(alignDir, "align.SplitModels", SPLIT_SOURCE)) {
            // One annotation waives splitOnly into the deser set (base,
            // allowGetters), another into the ser set (child, allowSetters):
            // the intersection drops the name entirely, like the runtime's
            // per-bridge ClassLevelIgnore vote (pre-fix the processor's
            // both-direction admission was per-annotation, so the property
            // stayed bound).
            Faces faces = faces(gen, ref, "align.SplitModels$ChildSplit",
                    "align.SplitModels_ChildSplit_JqMapping");
            faces.assertRoundTripEqual(
                    "{\"kept\":\"k\",\"splitOnly\":\"x\"}",
                    "getKept", "getSplitOnly");
            // The full drop also eats the explicit required pin: a missing
            // splitOnly binds fine on both faces (pre-fix the processor
            // kept the required pin on the not-fully-ignored property, so
            // the generated face threw on absence while reflection
            // accepted).
            faces.assertBothAccept("{\"kept\":\"k\"}");
        }
    }

    // ------------------------------------------------------------------
    // Review B4: invalid accessor pattern bails out of codegen
    // ------------------------------------------------------------------

    private static final String BAD_PATTERN_SOURCE = """
            package align;
            import io.hyperfoil.tools.jjq.mapper.JqMapped;
            import com.fasterxml.jackson.annotation.JsonFormat;
            @JqMapped
            public class BadPattern {
                private String note;
                public String getNote() { return note; }
                @JsonFormat(pattern = "yyyy-MM-dd")
                public void setNote(String note) { this.note = note; }
            }
            """;

    @Test
    void invalidAccessorPatternBailsCodegen() throws Exception {
        CompileRun run = compileRun(alignDir,
                new String[] { "align.BadPattern" },
                new String[] { BAD_PATTERN_SOURCE }, true);
        assertFalse(run.ok(), "invalid @JsonFormat(pattern) on a setter must fail codegen");
        assertTrue(run.diagnostics().contains("patterns need a date/time type"),
                "expected the pattern diagnostic, got: " + run.diagnostics());
    }
}
