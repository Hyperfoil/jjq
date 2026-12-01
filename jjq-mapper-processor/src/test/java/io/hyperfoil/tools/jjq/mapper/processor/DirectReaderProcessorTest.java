package io.hyperfoil.tools.jjq.mapper.processor;

import io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException;
import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.GeneratedMapping;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapperException;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies compile-time {@link DirectReader} generation inside {@code *_JqMapping}
 * by {@code jjq-mapper-processor} for both records and POJOs (outside Quarkus).
 */
class DirectReaderProcessorTest {

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static URLClassLoader compile(String[] names, String[] sources) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        Path outDir = Files.createTempDirectory("jjq-dr-proc-test");
        var units = new java.util.ArrayList<JavaFileObject>(names.length);
        for (int i = 0; i < names.length; i++) {
            String n = names[i];
            String src = sources[i];
            units.add(new SimpleJavaFileObject(
                    URI.create("string:///" + n.replace('.', '/') + ".java"),
                    JavaFileObject.Kind.SOURCE) {
                @Override
                public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                    return src;
                }
            });
        }
        var diagnostics = new javax.tools.DiagnosticCollector<JavaFileObject>();
        var fm = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8);
        var opts = List.of("-d", outDir.toString(), "-cp", System.getProperty("java.class.path"));
        var task = compiler.getTask(null, fm, diagnostics, opts, null, units);
        task.setProcessors(List.of(new JqMapperProcessor()));
        boolean ok = task.call();
        if (!ok) {
            StringBuilder sb = new StringBuilder("Compilation failed:\n");
            for (var d : diagnostics.getDiagnostics()) sb.append(d).append('\n');
            fail(sb.toString());
        }
        return new URLClassLoader(new URL[]{outDir.toUri().toURL()},
                DirectReaderProcessorTest.class.getClassLoader());
    }

    private static GeneratedMapping<?> loadMapping(URLClassLoader loader, String fqn) throws Exception {
        Class<?> cls = Class.forName(fqn.replace('$', '_') + "_JqMapping", true, loader);
        return (GeneratedMapping<?>) cls.getDeclaredConstructor().newInstance();
    }

    private static ParameterizedType listOf(Class<?> elem) {
        return new ParameterizedType() {
            @Override public Type[] getActualTypeArguments() { return new Type[]{elem}; }
            @Override public Type getRawType() { return List.class; }
            @Override public Type getOwnerType() { return null; }
        };
    }

    @Test
    void richRecordEmitsDirectReaderAndMatchesTreeAcrossAllFeatures() throws Exception {
        String innerSrc = """
                package drtest;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                @JqMapped
                public record Item(String key, int qty) {}
                """;
        String colorSrc = """
                package drtest;
                import io.hyperfoil.tools.jjq.mapper.JqName;
                public enum Color {
                    @JqName("crimson") RED,
                    GREEN
                }
                """;
        String outerSrc = """
                package drtest;
                import io.hyperfoil.tools.jjq.mapper.*;
                import java.util.List;
                import java.util.Optional;
                import java.util.Set;
                @JqMapped
                public record Order(
                        @JqRequired String id,
                        @JqAlias("timestamp") long ts,
                        double total,
                        float tax,
                        boolean paid,
                        Color color,
                        Optional<String> note,
                        Item main,
                        List<Item> items,
                        Set<String> tags,
                        String[] codes,
                        @JqIgnore String transientInfo) {}
                """;

        URLClassLoader loader = compile(
                new String[]{"drtest.Color", "drtest.Item", "drtest.Order"},
                new String[]{colorSrc, innerSrc, outerSrc});
        Class<?> orderCls = Class.forName("drtest.Order", true, loader);
        GeneratedMapping<?> mapping = loadMapping(loader, "drtest.Order");
        DirectReader<?> dr = mapping.directReader();
        assertNotNull(dr, "Eligible record must emit DirectReader");

        JqMapper mapper = JqMapper.create();
        JqMapper strictUnknown = JqMapper.builder().failOnUnknownProperties(true).build();

        String json = "{\"id\":\"o-1\",\"timestamp\":1700000000,\"total\":99.5,\"tax\":7.25,"
                + "\"paid\":true,\"color\":\"crimson\",\"note\":\"fast\","
                + "\"main\":{\"key\":\"k0\",\"qty\":2},"
                + "\"items\":[{\"key\":\"k1\",\"qty\":1},{\"key\":\"k2\",\"qty\":3}],"
                + "\"tags\":[\"a\",\"b\"],\"codes\":[\"c1\",\"c2\"],"
                + "\"extra\":{\"ignored\":[1,2,3]}}";
        byte[] bytes = utf8(json);

        // DirectReader completes directly (no fallback!) and matches tree binding
        Object direct = dr.read(bytes, mapper);
        Object viaTree = mapper.fromJqValue(JqValues.parseStrict(bytes), orderCls);
        assertEquals(mapper.toJson(viaTree), mapper.toJson(direct));
        assertEquals("o-1", orderCls.getMethod("id").invoke(direct));
        assertEquals(1700000000L, orderCls.getMethod("ts").invoke(direct));
        assertEquals(Optional.of("fast"), orderCls.getMethod("note").invoke(direct));
        assertEquals(Set.of("a", "b"), orderCls.getMethod("tags").invoke(direct));
        assertArrayEquals(new String[]{"c1", "c2"}, (String[]) orderCls.getMethod("codes").invoke(direct));
        assertNull(orderCls.getMethod("transientInfo").invoke(direct));

        // Both fromJsonStrict and lenient fromJson use DirectReader automatically
        assertEquals(mapper.toJson(direct), mapper.toJson(mapper.fromJsonStrict(bytes, orderCls)));
        assertEquals(mapper.toJson(direct), mapper.toJson(mapper.fromJson(bytes, orderCls)));

        // List<Order> and Order[] also decode directly via elemReader
        byte[] arrBytes = utf8("[" + json + ",{\"id\":\"o-2\",\"note\":null}]");
        List<?> list = mapper.fromJsonStrict(arrBytes, listOf(orderCls));
        assertEquals(2, list.size());
        assertEquals("o-2", orderCls.getMethod("id").invoke(list.get(1)));
        assertEquals(Optional.empty(), orderCls.getMethod("note").invoke(list.get(1)));

        Class<?> orderArrCls = java.lang.reflect.Array.newInstance(orderCls, 0).getClass();
        Object[] arr = (Object[]) mapper.fromJsonStrict(arrBytes, orderArrCls);
        assertEquals(2, arr.length);

        // Missing @JqRequired throws exact JqMapperException
        JqMapperException reqEx = assertThrows(JqMapperException.class,
                () -> dr.read(utf8("{\"ts\":1}"), mapper));
        assertEquals("Missing required field \"id\" for Order at '$.id'", reqEx.getMessage());

        // failOnUnknownProperties = true falls back cleanly and mapper rejects unknown key
        assertThrows(DirectReadFallbackException.class, () -> dr.read(bytes, strictUnknown));
        assertThrows(JqMapperException.class, () -> strictUnknown.fromJsonStrict(bytes, orderCls));

        // Duplicate key and duplicate unknown key fall back cleanly
        assertThrows(DirectReadFallbackException.class,
                () -> dr.read(utf8("{\"id\":\"1\",\"id\":\"2\"}"), mapper));
        assertThrows(DirectReadFallbackException.class,
                () -> dr.read(utf8("{\"id\":\"1\",\"u\":1,\"u\":2}"), mapper));
        assertThrows(IllegalArgumentException.class,
                () -> mapper.fromJsonStrict(utf8("{\"id\":\"1\",\"u\":1,\"u\":2}"), orderCls));
    }

    @Test
    void pojoDirectReaderPreservesInitializersAndWideTableWorks() throws Exception {
        String pojoSrc = """
                package drtest;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                @JqMapped
                public class WidePojo {
                    private String f0 = "init0";
                    public int f1 = 42;
                    private long f2;
                    private boolean f3;
                    private double f4;
                    private String f5;
                    private String f6;
                    private String f7;
                    private String f8;
                    private String f9;
                    private String f10;
                    private String f11;
                    public WidePojo() {}
                    public String getF0() { return f0; }
                    public void setF0(String v) { this.f0 = v; }
                    public long getF2() { return f2; }
                    public void setF2(long v) { this.f2 = v; }
                    public boolean isF3() { return f3; }
                    public void setF3(boolean v) { this.f3 = v; }
                    public double getF4() { return f4; }
                    public void setF4(double v) { this.f4 = v; }
                    public String getF5() { return f5; }
                    public void setF5(String v) { this.f5 = v; }
                    public String getF6() { return f6; }
                    public void setF6(String v) { this.f6 = v; }
                    public String getF7() { return f7; }
                    public void setF7(String v) { this.f7 = v; }
                    public String getF8() { return f8; }
                    public void setF8(String v) { this.f8 = v; }
                    public String getF9() { return f9; }
                    public void setF9(String v) { this.f9 = v; }
                    public String getF10() { return f10; }
                    public void setF10(String v) { this.f10 = v; }
                    public String getF11() { return f11; }
                    public void setF11(String v) { this.f11 = v; }
                }
                """;
        URLClassLoader loader = compile(new String[]{"drtest.WidePojo"}, new String[]{pojoSrc});
        Class<?> pojoCls = Class.forName("drtest.WidePojo", true, loader);
        GeneratedMapping<?> mapping = loadMapping(loader, "drtest.WidePojo");
        DirectReader<?> dr = mapping.directReader();
        assertNotNull(dr, "Wide POJO (>10 fields) must emit slot-table DirectReader");

        JqMapper mapper = JqMapper.create();
        // Absent f0 & f1 keep field initializers; explicit f2, f11, unknown skipped
        Object p = dr.read(utf8("{\"f11\":\"end\",\"f2\":99,\"extra\":true}"), mapper);
        assertEquals("init0", pojoCls.getMethod("getF0").invoke(p));
        assertEquals(42, pojoCls.getField("f1").getInt(p));
        assertEquals(99L, pojoCls.getMethod("getF2").invoke(p));
        assertEquals("end", pojoCls.getMethod("getF11").invoke(p));

        // Explicit null overwrites field initializer
        Object pNull = dr.read(utf8("{\"f0\":null,\"f1\":0}"), mapper);
        assertNull(pojoCls.getMethod("getF0").invoke(pNull));
        assertEquals(0, pojoCls.getField("f1").getInt(pNull));
    }

    @Test
    void ineligibleTypesKeepNullDirectReader() throws Exception {
        String jqFieldSrc = """
                package drtest;
                import io.hyperfoil.tools.jjq.mapper.JqField;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                @JqMapped
                public record QueryRec(@JqField(".a.b") String val) {}
                """;
        String mapSrc = """
                package drtest;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.Map;
                @JqMapped
                public record WithMap(String name, Map<String, Object> attrs) {}
                """;
        URLClassLoader loader = compile(
                new String[]{"drtest.QueryRec", "drtest.WithMap"},
                new String[]{jqFieldSrc, mapSrc});
        assertNull(loadMapping(loader, "drtest.QueryRec").directReader());
        assertNull(loadMapping(loader, "drtest.WithMap").directReader());
    }
}
