package io.hyperfoil.tools.jjq.mapper.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.ValueConverter;
import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;

/**
 * Generated mappings consult mapper-registered converters (issue #288)
 * through their existing runtime delegates: nested custom-typed fields and
 * generic collection elements bind via {@code mapper.fromJqValue} /
 * {@code TypeConverter}, so a mapper-level
 * {@code Builder.registerConverter} applies to codegen exactly as to
 * reflection — with zero build-time knowledge of the registry.
 */
class MapperConverterRegistrationDelegationTest {

    @TempDir
    Path genDir;

    private static final String MONEY_SOURCE = """
            package gen;
            public class Money {
                final String currency; final long minorUnits;
                public Money(String c, long u) { currency = c; minorUnits = u; }
                public static Money parse(String w) {
                    int i = w.indexOf(':');
                    return new Money(w.substring(0, i), Long.parseLong(w.substring(i + 1)));
                }
                public String wire() { return currency + ":" + minorUnits; }
                public boolean equals(Object o) {
                    return o instanceof Money m && m.currency.equals(currency) && m.minorUnits == minorUnits;
                }
                public int hashCode() { return currency.hashCode() * 31 + Long.hashCode(minorUnits); }
                public String toString() { return "Money[" + wire() + "]"; }
            }
            """;

    private static final String ORDER_SOURCE = """
            package gen;
            import io.hyperfoil.tools.jjq.mapper.JqMapped;
            import java.util.List;
            @JqMapped
            public record Order(String id, List<Money> items, Money total) {}
            """;

    @Test
    void generatedMappingDelegatesThroughRegistry() throws Exception {
        try (URLClassLoader loader = compile(new String[] { "gen.Money", "gen.Order" },
                new String[] { MONEY_SOURCE, ORDER_SOURCE })) {
            Class<?> order = Class.forName("gen.Order", false, loader);
            Class<?> money = Class.forName("gen.Money", false, loader);
            JqMapper mapper = mapperWithConverter(money);

            String json = "{\"id\":\"o1\",\"items\":[\"EUR:1\",\"EUR:2\"],\"total\":\"EUR:9\"}";
            Object bound = mapper.fromJson(json, order);
            assertEquals("o1", order.getMethod("id").invoke(bound));
            assertEquals("Money[EUR:9]", String.valueOf(order.getMethod("total").invoke(bound)));
            assertEquals("[Money[EUR:1], Money[EUR:2]]",
                    String.valueOf(order.getMethod("items").invoke(bound)));
            assertEquals(json, mapper.toJson(bound));
            assertEquals(json, new String(mapper.toJsonBytes(bound), StandardCharsets.UTF_8));
        }
    }

    @SuppressWarnings("unchecked")
    private static JqMapper mapperWithConverter(Class<?> moneyType) throws Exception {
        Method parse = moneyType.getMethod("parse", String.class);
        Method wire = moneyType.getMethod("wire");
        return JqMapper.builder().registerConverter((Class<Object>) moneyType,
                new ValueConverter<Object>() {
                    @Override
                    public Object fromJqValue(JqValue value) {
                        if (value == null || value instanceof JqNull) return null;
                        try {
                            return parse.invoke(null, value.stringValue());
                        } catch (ReflectiveOperationException e) {
                            throw new IllegalStateException(e);
                        }
                    }

                    @Override
                    public JqValue toJqValue(Object value) {
                        if (value == null) return JqNull.NULL;
                        try {
                            return JqString.of((String) wire.invoke(value));
                        } catch (ReflectiveOperationException e) {
                            throw new IllegalStateException(e);
                        }
                    }
                }).build();
    }

    private URLClassLoader compile(String[] classNames, String[] sources) throws Exception {
        Path outDir = Files.createTempDirectory(genDir, "jjq-converter-");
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
        task.setProcessors(java.util.List.of(new JqMapperProcessor()));
        assertTrue(task.call(), "fixture must compile: " + diagnostics.getDiagnostics());
        return new URLClassLoader(new java.net.URL[] { outDir.toUri().toURL() },
                MapperConverterRegistrationDelegationTest.class.getClassLoader());
    }
}
