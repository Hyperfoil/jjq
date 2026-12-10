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
        Path out = Files.createTempDirectory(dir, "jjq-reflect-");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        var unit = new javax.tools.SimpleJavaFileObject(
                java.net.URI.create("string:///" + className.replace('.', '/') + ".java"),
                JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return source;
            }
        };
        var diagnostics = new javax.tools.DiagnosticCollector<JavaFileObject>();
        var task = compiler.getTask(null, null, diagnostics,
                java.util.List.of("-d", out.toString(),
                        "-classpath", System.getProperty("java.class.path")),
                null, java.util.List.of(unit));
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
}
