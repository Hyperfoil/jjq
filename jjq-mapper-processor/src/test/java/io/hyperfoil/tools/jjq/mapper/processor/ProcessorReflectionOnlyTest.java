package io.hyperfoil.tools.jjq.mapper.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.jackson.JacksonAnnotationBridge;

/**
 * Processor fallback for markers the code generator does not model yet
 * (issue #291): a {@code @JqMapped} type with {@code @JqRawValue} /
 * {@code @JsonRawValue} must NOT get a generated mapping (a generator that
 * ignored the marker would quote the pre-serialized fragment). The type
 * stays fully functional through the reflection path.
 */
class ProcessorReflectionOnlyTest {

    @TempDir
    Path dir;

    private URLClassLoader compile(String className, String source) throws Exception {
        return compile(new String[] { className }, new String[] { source });
    }

    private URLClassLoader compile(String[] classNames, String[] sources) throws Exception {
        Path out = Files.createTempDirectory(dir, "jjq-reflect-");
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
                java.util.List.of("-d", out.toString(),
                        "-classpath", System.getProperty("java.class.path")),
                null, units);
        task.setProcessors(java.util.List.of(new JqMapperProcessor()));
        assertTrue(task.call(), diagnostics.getDiagnostics().toString());
        return new URLClassLoader(new java.net.URL[] { out.toUri().toURL() },
                ProcessorReflectionOnlyTest.class.getClassLoader());
    }

    @Test
    void nativeRawValueStaysOnReflectionPath() throws Exception {
        URLClassLoader loader = compile("fixture.RawFixture", """
                package fixture;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqRawValue;
                @JqMapped
                public record RawFixture(@JqRawValue String payload, String name) {}
                """);
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("fixture.RawFixture_JqMapping", false, loader),
                "generated mapping must not be produced for @JqRawValue");
        Class<?> type = loader.loadClass("fixture.RawFixture");
        Object instance = type.getDeclaredConstructor(String.class, String.class)
                .newInstance("{\"a\":1}", "n");
        assertEquals("{\"payload\":{\"a\":1},\"name\":\"n\"}",
                JqMapper.builder().build().toJson(instance));
    }

    @Test
    void nativeUnwrappedStaysOnReflectionPath() throws Exception {
        URLClassLoader loader = compile("fixture.UnwrappedFixture", """
                package fixture;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqUnwrapped;
                @JqMapped
                public record UnwrappedFixture(String name, @JqUnwrapped Inner inner) {
                    public record Inner(String city) {}
                }
                """);
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("fixture.UnwrappedFixture_JqMapping", false, loader),
                "generated mapping must not be produced for @JqUnwrapped");
        Class<?> innerType = loader.loadClass("fixture.UnwrappedFixture$Inner");
        Object inner = innerType.getDeclaredConstructor(String.class).newInstance("Prague");
        Class<?> type = loader.loadClass("fixture.UnwrappedFixture");
        Object instance = type.getDeclaredConstructor(String.class, innerType)
                .newInstance("n", inner);
        assertEquals("{\"name\":\"n\",\"city\":\"Prague\"}",
                JqMapper.builder().build().toJson(instance));
    }

    @Test
    void jacksonUnwrappedStaysOnReflectionPath() throws Exception {
        URLClassLoader loader = compile("fixture.JacksonUnwrappedFixture", """
                package fixture;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import com.fasterxml.jackson.annotation.JsonUnwrapped;
                @JqMapped
                public record JacksonUnwrappedFixture(
                        String name, @JsonUnwrapped Inner inner) {
                    public record Inner(String city) {}
                }
                """);
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("fixture.JacksonUnwrappedFixture_JqMapping", false, loader),
                "generated mapping must not be produced for @JsonUnwrapped");
        Class<?> innerType = loader.loadClass("fixture.JacksonUnwrappedFixture$Inner");
        Object inner = innerType.getDeclaredConstructor(String.class).newInstance("Prague");
        Class<?> type = loader.loadClass("fixture.JacksonUnwrappedFixture");
        Object instance = type.getDeclaredConstructor(String.class, innerType)
                .newInstance("n", inner);
        JqMapper mapper = JqMapper.builder().bridge(new JacksonAnnotationBridge()).build();
        assertEquals("{\"name\":\"n\",\"city\":\"Prague\"}", mapper.toJson(instance));
    }

    @Test
    void inheritedRawValueStaysOnReflectionPath() throws Exception {
        URLClassLoader loader = compile(
                new String[] { "fixture.RawBase", "fixture.RawChild" },
                new String[] {
                        """
                        package fixture;
                        public class RawBase {
                            @io.hyperfoil.tools.jjq.mapper.JqRawValue
                            public String payload;
                        }
                        """,
                        """
                        package fixture;
                        @io.hyperfoil.tools.jjq.mapper.JqMapped
                        public class RawChild extends fixture.RawBase {
                            public String name;
                        }
                        """ });
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("fixture.RawChild_JqMapping", false, loader),
                "superclass markers must disqualify generation");
    }

    @Test
    void creatorParameterUnwrappedStaysOnReflectionPath() throws Exception {
        URLClassLoader loader = compile("fixture.ParamFixture", """
                package fixture;
                import io.hyperfoil.tools.jjq.mapper.*;
                @JqMapped
                public class ParamFixture {
                    public final String name;
                    public final Inner inner;

                    @JqCreator
                    public ParamFixture(@JqName("name") String name,
                            @JqName("inner") @JqUnwrapped Inner inner) {
                        this.name = name;
                        this.inner = inner;
                    }

                    public static class Inner {
                        public String city;
                        public Inner() {}
                    }
                }
                """);
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("fixture.ParamFixture_JqMapping", false, loader),
                "creator-parameter markers must disqualify generation");
    }

    @Test
    void managedReferenceStaysOnReflectionPath() throws Exception {
        URLClassLoader loader = compile("fixture.RefFixture", """
                package fixture;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import com.fasterxml.jackson.annotation.JsonBackReference;
                @JqMapped
                public class RefFixture {
                    public String name;
                    @JsonBackReference
                    public RefFixture parent;
                    public RefFixture() {}
                }
                """);
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("fixture.RefFixture_JqMapping", false, loader),
                "reference markers must disqualify generation");
    }

    @Test
    void jacksonRawValueStaysOnReflectionPath() throws Exception {
        URLClassLoader loader = compile("fixture.JacksonRawFixture", """
                package fixture;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import com.fasterxml.jackson.annotation.JsonRawValue;
                @JqMapped
                public record JacksonRawFixture(@JsonRawValue String payload, String name) {}
                """);
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("fixture.JacksonRawFixture_JqMapping", false, loader),
                "generated mapping must not be produced for @JsonRawValue");
        Class<?> type = loader.loadClass("fixture.JacksonRawFixture");
        Object instance = type.getDeclaredConstructor(String.class, String.class)
                .newInstance("[1,2]", "n");
        JqMapper mapper = JqMapper.builder().bridge(new JacksonAnnotationBridge()).build();
        assertEquals("{\"payload\":[1,2],\"name\":\"n\"}", mapper.toJson(instance));
    }

    @Test
    void jsonValueAndAutoDetectFieldVisibilityNoneStayOnReflectionPath() throws Exception {
        URLClassLoader valLoader = compile("fixture.JsonValueFixture", """
                package fixture;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import com.fasterxml.jackson.annotation.JsonValue;
                @JqMapped
                public record JsonValueFixture(String raw) {
                    @JsonValue
                    public String asValue() { return "V:" + raw; }
                }
                """);
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("fixture.JsonValueFixture_JqMapping", false, valLoader),
                "generated mapping must not be produced for @JsonValue");

        URLClassLoader visLoader = compile("fixture.FieldVisNoneFixture", """
                package fixture;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import com.fasterxml.jackson.annotation.JsonAutoDetect;
                @JqMapped
                @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.NONE)
                public class FieldVisNoneFixture {
                    public String secret = "nope";
                    private String ok = "yes";
                    public FieldVisNoneFixture() {}
                    public String getOk() { return ok; }
                    public void setOk(String ok) { this.ok = ok; }
                }
                """);
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("fixture.FieldVisNoneFixture_JqMapping", false, visLoader),
                "generated mapping must not be produced for @JsonAutoDetect(fieldVisibility = NONE)");
    }

    @Test
    void generatedMappingHonorsJsonIgnorePropertiesIgnoreUnknown() throws Exception {
        URLClassLoader loader = compile("fixture.IgnoreUnknownRecord", """
                package fixture;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
                @JqMapped
                @JsonIgnoreProperties(ignoreUnknown = true)
                public record IgnoreUnknownRecord(String name) {}
                """);
        Class<?> mappingClass = Class.forName("fixture.IgnoreUnknownRecord_JqMapping", true, loader);
        Class<?> recordClass = loader.loadClass("fixture.IgnoreUnknownRecord");
        var mapping = (io.hyperfoil.tools.jjq.mapper.GeneratedMapping<?>)
                mappingClass.getDeclaredConstructor().newInstance();
        JqMapper strictMapper = JqMapper.builder()
                .bridge(new JacksonAnnotationBridge())
                .failOnUnknownProperties(true)
                .register(mapping)
                .build();
        Object parsed = strictMapper.fromJsonStrict("{\"name\":\"ok\",\"extra\":123}", recordClass);
        assertEquals("ok", recordClass.getMethod("name").invoke(parsed));
    }
}
