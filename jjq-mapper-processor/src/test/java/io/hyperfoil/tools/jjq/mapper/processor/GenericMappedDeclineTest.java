package io.hyperfoil.tools.jjq.mapper.processor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import javax.tools.JavaCompiler;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;

/**
 * Generic {@code @JqMapped} declarations (issue #283): the processor
 * declines them with a note instead of emitting uncompilable raw
 * {@code GeneratedMapping<T>} code with unresolvable type-variable
 * references — the runtime reflection path binds them per call through
 * the {@code TypeBindings} context.
 */
class GenericMappedDeclineTest {

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void genericMappedRecordCompilesWithoutGeneratedMapping() throws Exception {
        String source = """
                package gtest;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                public class Holder {
                    @JqMapped
                    public record Box<T>(T value, String name) {}
                }
                """;
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        Path outDir = Files.createTempDirectory("jjq-generic-decline");
        var unit = new javax.tools.SimpleJavaFileObject(
                java.net.URI.create("string:///gtest/Holder.java"),
                javax.tools.JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return source;
            }
        };
        var diagnostics = new javax.tools.DiagnosticCollector<javax.tools.JavaFileObject>();
        var fm = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8);
        var task = compiler.getTask(null, fm, diagnostics,
                java.util.List.of("-d", outDir.toString(), "-cp", System.getProperty("java.class.path")),
                null, java.util.List.of(unit));
        task.setProcessors(java.util.List.of(new JqMapperProcessor()));
        assertTrue(task.call(), "generic @JqMapped must compile (declined, not broken): "
                + diagnostics.getDiagnostics());
        boolean anyMapping = false;
        try (var walk = Files.walk(outDir)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                if (p.getFileName().toString().contains("_JqMapping")) {
                    anyMapping = true;
                }
            }
        }
        assertFalse(anyMapping, "no mapping may be generated for a generic declaration");
        // The note names the path.
        boolean noted = diagnostics.getDiagnostics().stream()
                .anyMatch(d -> d.getKind() == javax.tools.Diagnostic.Kind.NOTE
                        && d.getMessage(null).contains("reflection path"));
        assertTrue(noted, "a NOTE explains the reflection-path decision");
        // The class itself loads (runtime path takes over).
        try (URLClassLoader loader = new URLClassLoader(
                new java.net.URL[] { outDir.toUri().toURL() },
                GenericMappedDeclineTest.class.getClassLoader())) {
            Class<?> box = Class.forName("gtest.Holder$Box", false, loader);
            assertTrue(box.isRecord());
        }
    }
}
