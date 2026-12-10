package io.hyperfoil.tools.jjq.mapper.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicInteger;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.hyperfoil.tools.jjq.mapper.JqMapper;

/**
 * Generated mappings delegate the new JDK value types (issue #289) to the
 * runtime mapper — Date fields, primitive optionals, byte[] Base64, atomics,
 * and all the string-coded value types bind through
 * {@code mapper.fromJqValue} in the generated code, which routes into
 * TypeConverter.convert with the correct wire form.
 */
class JdkTypeDelegationTest {

    @TempDir
    Path genDir;

    private static final String SOURCE = """
            package gen;
            import io.hyperfoil.tools.jjq.mapper.JqMapped;
            import java.util.OptionalInt;
            import java.util.concurrent.atomic.AtomicInteger;
            import java.nio.file.Path;
            import java.util.List;
            @JqMapped
            public record JdkTypes(
                    java.util.Date created,
                    OptionalInt version,
                    byte[] digest,
                    AtomicInteger hits,
                    Path location,
                    java.util.Locale locale,
                    List<java.util.Date> timestamps) {}
            """;

    @Test
    void generatedMappingDelegatesJdkValueTypes() throws Exception {
        Path outDir = Files.createTempDirectory(genDir, "jjq-jdk-");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        var unit = new javax.tools.SimpleJavaFileObject(
                java.net.URI.create("string:///gen/JdkTypes.java"),
                JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return SOURCE;
            }
        };
        var diagnostics = new javax.tools.DiagnosticCollector<JavaFileObject>();
        var task = compiler.getTask(null, null, diagnostics,
                java.util.List.of("-d", outDir.toString(),
                        "-classpath", System.getProperty("java.class.path")),
                null, java.util.List.of(unit));
        task.setProcessors(java.util.List.of(new JqMapperProcessor()));
        assertTrue(task.call(), "fixture must compile: " + diagnostics.getDiagnostics());
        try (URLClassLoader loader = new URLClassLoader(
                new java.net.URL[] { outDir.toUri().toURL() },
                JdkTypeDelegationTest.class.getClassLoader())) {
            Class<?> record = Class.forName("gen.JdkTypes", false, loader);
            JqMapper mapper = JqMapper.create();
            long epoch = 1772457600000L;
            String digest64 = "\"" + Base64.getEncoder().encodeToString(new byte[]{1, 2, 3}) + "\"";
            String json = "{\"created\":" + epoch + ",\"version\":2,\"digest\":" + digest64
                    + ",\"hits\":7,\"location\":\"/opt\",\"locale\":\"en_US\""
                    + ",\"timestamps\":[" + epoch + "," + (epoch + 1000) + "]}";
            Object bound = mapper.fromJson(json, record);
            java.util.Date created = (java.util.Date) record.getMethod("created").invoke(bound);
            assertEquals(epoch, created.getTime());
            assertEquals(OptionalInt.of(2), record.getMethod("version").invoke(bound));
            java.util.Base64.Decoder dec = java.util.Base64.getDecoder();
            assertTrue(java.util.Arrays.equals(new byte[]{1, 2, 3},
                    (byte[]) record.getMethod("digest").invoke(bound)));
            AtomicInteger hits = (AtomicInteger) record.getMethod("hits").invoke(bound);
            assertEquals(7, hits.get());
            assertEquals("/opt", record.getMethod("location").invoke(bound).toString());
            assertEquals(java.util.Locale.US, record.getMethod("locale").invoke(bound));
            @SuppressWarnings("unchecked")
            List<java.util.Date> timestamps = (List<java.util.Date>)
                    record.getMethod("timestamps").invoke(bound);
            assertEquals(2, timestamps.size());
            assertEquals(epoch, timestamps.get(0).getTime());
        }
    }
}
