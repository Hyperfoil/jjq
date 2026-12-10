package io.hyperfoil.tools.jjq.mapper.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.annotation.JsonProperty;

import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.jackson.JacksonAnnotationBridge;

/**
 * Mix-ins take priority over by-declaration generated mappings and
 * registered direct readers (issue #288 review): a convention-discovered
 * {@code _JqMapping} or a bakes-time reader has no knowledge of the mix-in
 * and would silently diverge from the registered intent.
 */
class MapperMixInPrecedenceTest {

    @TempDir
    Path genDir;

    public static abstract class PricedMixin {
        @JsonProperty("price-label")
        private String label;
    }

    private static final String PRICED_SOURCE = """
            package gen;
            import io.hyperfoil.tools.jjq.mapper.JqMapped;
            @JqMapped
            public record Priced(String label, int amount) {}
            """;

    /** A reader that must never run: the mix-in gate keeps it out. */
    static final class ExplodingReader implements DirectReader<Object> {
        private final Class<?> type;

        ExplodingReader(Class<?> type) {
            this.type = type;
        }

        @Override
        @SuppressWarnings("unchecked")
        public Class<Object> type() {
            return (Class<Object>) type;
        }

        @Override
        public Object read(byte[] json, JqMapper mapper) {
            throw new AssertionError("direct reader must not run for mixed-in types");
        }

        @Override
        public Object read(byte[] json, int offset, int length, JqMapper mapper) {
            throw new AssertionError("direct reader must not run for mixed-in types");
        }

        @Override
        public Object readAt(io.hyperfoil.tools.jjq.value.JqValues.JqCursor c, JqMapper m) {
            throw new AssertionError("direct reader must not run for mixed-in types");
        }
    }

    @Test
    void mixinBeatsGeneratedMapping() throws Exception {
        try (URLClassLoader loader = compile()) {
            Class<?> priced = Class.forName("gen.Priced", false, loader);
            JqMapper mapper = JqMapper.builder()
                    .bridge(new JacksonAnnotationBridge())
                    .addMixIn(priced, PricedMixin.class)
                    .build();
            // The by-declaration generated mapping binds the default wire
            // names; the mix-in rename must win instead.
            Object bound = mapper.fromJson(
                    "{\"price-label\":\"x\",\"amount\":3}", priced);
            assertEquals("x", priced.getMethod("label").invoke(bound));
            assertEquals(3, priced.getMethod("amount").invoke(bound));
            assertEquals("{\"price-label\":\"x\",\"amount\":3}", mapper.toJson(bound));
        }
    }

    @Test
    void mixinGatesRegisteredDirectReader() throws Exception {
        try (URLClassLoader loader = compile()) {
            Class<?> priced = Class.forName("gen.Priced", false, loader);
            JqMapper mapper = JqMapper.builder()
                    .bridge(new JacksonAnnotationBridge())
                    .addMixIn(priced, PricedMixin.class)
                    .registerDirectReader(new ExplodingReader(priced))
                    .build();
            // The raw reader registered for the type must not run: the
            // mix-in routes binding through the mix-in-aware tree path.
            Object bound = mapper.fromJson(
                    "{\"price-label\":\"x\",\"amount\":3}"
                            .getBytes(StandardCharsets.UTF_8), priced);
            assertEquals("x", priced.getMethod("label").invoke(bound));
        }
    }

    private URLClassLoader compile() throws Exception {
        Path outDir = Files.createTempDirectory(genDir, "jjq-mixin-");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        var unit = new javax.tools.SimpleJavaFileObject(
                java.net.URI.create("string:///gen/Priced.java"),
                JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return PRICED_SOURCE;
            }
        };
        var diagnostics = new javax.tools.DiagnosticCollector<JavaFileObject>();
        var task = compiler.getTask(null, null, diagnostics,
                java.util.List.of("-d", outDir.toString(),
                        "-classpath", System.getProperty("java.class.path")),
                null, java.util.List.of(unit));
        task.setProcessors(java.util.List.of(new JqMapperProcessor()));
        assertTrue(task.call(), "fixture must compile: " + diagnostics.getDiagnostics());
        return new URLClassLoader(new java.net.URL[] { outDir.toUri().toURL() },
                MapperMixInPrecedenceTest.class.getClassLoader());
    }
}
