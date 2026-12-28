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
        GeneratedMapping<?> qMap = loadMapping(loader, "drtest.QueryRec");
        assertNull(qMap.directReader());
        assertTrue(qMap.supportsDocumentRead(), "@JqField(\".a.b\") record must emit sparse document/bytes reader");
        assertNull(loadMapping(loader, "drtest.WithMap").directReader());
        assertFalse(loadMapping(loader, "drtest.WithMap").supportsDocumentRead());
    }

    @Test
    void sparseJqFieldRecordExtractsFromBytesAndDocumentWithParity() throws Exception {
        // <= 4 fields: direct on-demand BytePathPlan per field on fromJson(byte[])
        String summarySrc = """
                package drtest;
                import io.hyperfoil.tools.jjq.mapper.JqField;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                @JqMapped
                public record UploadSummary(
                        @JqField(".user") String user,
                        @JqField(".rhivos_config.kernel") String kernel,
                        @JqField(".autobench_workload.data[0].pcp_time_series | length") int samples,
                        @JqField(".autobench_workload.data[0].pcp_time_series | map(.\\"mem.util.used\\") | max") String maxMem) {}
                """;
        // >= 5 fields: single JqDocument tape parse on fromJson(byte[])
        String wideSummarySrc = """
                package drtest;
                import io.hyperfoil.tools.jjq.mapper.JqField;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                @JqMapped
                public record WideSummary(
                        @JqField(".user") String user,
                        @JqField(".uuid") String uuid,
                        @JqField(".rhivos_config.kernel") String kernel,
                        @JqField(".rhivos_config.architecture") String arch,
                        @JqField(".autobench_workload.data[0].pcp_time_series | length") int samples) {}
                """;
        // Non-BytePathPlan @JqField must decline supportsDocumentRead cleanly
        String unsupportedSrc = """
                package drtest;
                import io.hyperfoil.tools.jjq.mapper.JqField;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                @JqMapped
                public record Computed(@JqField(".a + .b") int sum) {}
                """;

        URLClassLoader loader = compile(
                new String[]{"drtest.UploadSummary", "drtest.WideSummary", "drtest.Computed"},
                new String[]{summarySrc, wideSummarySrc, unsupportedSrc});
        Class<?> sumCls = Class.forName("drtest.UploadSummary", true, loader);
        Class<?> wideCls = Class.forName("drtest.WideSummary", true, loader);
        Class<?> compCls = Class.forName("drtest.Computed", true, loader);

        assertTrue(loadMapping(loader, "drtest.UploadSummary").supportsDocumentRead());
        assertTrue(loadMapping(loader, "drtest.WideSummary").supportsDocumentRead());
        assertFalse(loadMapping(loader, "drtest.Computed").supportsDocumentRead());

        JqMapper mapper = JqMapper.create();
        Path prod = Path.of("../jjq-benchmark/src/main/resources/benchmark-data/production-upload-14mb.json");
        byte[] prodBytes = Files.exists(prod)
                ? Files.readAllBytes(prod)
                : utf8("{\"user\":\"u\",\"uuid\":\"id\",\"rhivos_config\":{\"kernel\":\"6.1\",\"architecture\":\"x86_64\"},"
                        + "\"autobench_workload\":{\"data\":[{\"pcp_time_series\":[{\"mem.util.used\":\"10\"},{\"mem.util.used\":\"99\"}]}]}}");
        var tree = JqValues.parse(prodBytes);
        var doc = JqValues.parseDocument(prodBytes);

        for (Class<?> cls : new Class<?>[]{sumCls, wideCls}) {
            Object expected = mapper.fromJqValue(tree, cls);
            assertEquals(expected, mapper.fromJson(prodBytes, cls), "fromJson(byte[]) parity: " + cls.getSimpleName());
            assertEquals(expected, mapper.fromJsonStrict(prodBytes, cls), "fromJsonStrict parity: " + cls.getSimpleName());
            assertEquals(expected, mapper.fromDocument(doc, cls), "fromDocument parity: " + cls.getSimpleName());
        }

        // Null input parity
        assertNull(mapper.fromJsonStrict(utf8("null"), sumCls));
        assertNull(mapper.fromDocument(JqValues.parseDocument("null"), sumCls));
        // Non-BytePathPlan @JqField still works transparently via tree fallback
        assertEquals(3, compCls.getMethod("sum").invoke(mapper.fromJson(utf8("{\"a\":1,\"b\":2}"), compCls)));
    }

    @Test
    void mapperStreamFromJsonAndArrayStreamWorkWithDirectReaders() throws Exception {
        String recSrc = """
                package drtest;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                @JqMapped
                public record Metric(long ts, double cpu, int mem, int iops, double lat, int err) {}
                """;
        URLClassLoader loader = compile(new String[]{"drtest.Metric"}, new String[]{recSrc});
        Class<?> metricCls = Class.forName("drtest.Metric", true, loader);
        JqMapper mapper = JqMapper.create();

        // NDJSON streaming
        byte[] ndjson = utf8("{\"ts\":1,\"cpu\":10.5,\"mem\":64,\"iops\":100,\"lat\":0.5,\"err\":0}\n"
                + "{\"ts\":2,\"cpu\":20.5,\"mem\":128,\"iops\":200,\"lat\":1.0,\"err\":1}\n");
        var closed = new java.util.concurrent.atomic.AtomicBoolean();
        java.io.InputStream tracked = new java.io.ByteArrayInputStream(ndjson) {
            @Override public void close() throws IOException { closed.set(true); super.close(); }
        };
        List<?> ndList;
        try (var s = mapper.streamFromJsonStrict(tracked, metricCls)) {
            ndList = s.toList();
        }
        assertTrue(closed.get(), "closing Stream<T> must close underlying InputStream");
        assertEquals(2, ndList.size());
        assertEquals(200, metricCls.getMethod("iops").invoke(ndList.get(1)));

        // Top-level JSON array streaming on numbers-1mb.json (14,355 objects!)
        Path nums = Path.of("../jjq-benchmark/src/main/resources/benchmark-data/numbers-1mb.json");
        if (Files.exists(nums)) {
            long count;
            long sumIops;
            try (var s = mapper.streamArrayFromJsonStrict(Files.newInputStream(nums), metricCls)) {
                List<?> all = s.toList();
                count = all.size();
                sumIops = 0;
                var mIops = metricCls.getMethod("iops");
                for (Object m : all) sumIops += (int) mIops.invoke(m);
            }
            assertEquals(14_355, count);
            assertTrue(sumIops > 0);
        }
    }

    @Test
    void extendedValueScalarsMapsAndPrimitiveArraysUseDirectReader() throws Exception {
        String tagSrc = """
                package drtest;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                @JqMapped
                public record Tag(String k, int weight) {}
                """;
        String eventSrc = """
                package drtest;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.math.BigDecimal;
                import java.math.BigInteger;
                import java.time.*;
                import java.util.*;
                @JqMapped
                public record Event(
                        UUID id,
                        BigDecimal amount,
                        BigInteger seq,
                        Instant createdAt,
                        LocalDate day,
                        LocalTime clock,
                        LocalDateTime localTs,
                        OffsetDateTime offsetTs,
                        ZonedDateTime zonedTs,
                        Duration ttl,
                        short code,
                        byte level,
                        char flag,
                        int[] buckets,
                        long[] offsets,
                        double[] samples,
                        boolean[] mask,
                        Map<String, String> labels,
                        Map<String, Tag> tags,
                        Optional<BigDecimal> discount,
                        Optional<Map<String, Integer>> counts,
                        Optional<int[]> optBuckets
                ) {}
                """;
        URLClassLoader loader = compile(
                new String[]{"drtest.Tag", "drtest.Event"},
                new String[]{tagSrc, eventSrc});

        GeneratedMapping<?> eventMapping = loadMapping(loader, "drtest.Event");
        DirectReader<?> dr = eventMapping.directReader();
        assertNotNull(dr, "Event must emit inline DirectReader");

        Class<?> eventCls = Class.forName("drtest.Event", true, loader);
        JqMapper mapper = JqMapper.create();

        String json = """
                {
                  "id": "550e8400-e29b-41d4-a716-446655440000",
                  "amount": 12345.67,
                  "seq": 9007199254740993,
                  "createdAt": "2026-12-03T18:30:00Z",
                  "day": "2026-12-03",
                  "clock": "18:30:15",
                  "localTs": "2026-12-03T18:30:15",
                  "offsetTs": "2026-12-03T18:30:15+02:00",
                  "zonedTs": "2026-12-03T18:30:15+01:00[Europe/Oslo]",
                  "ttl": "PT5M30S",
                  "code": 32000,
                  "level": -5,
                  "flag": "A",
                  "buckets": [1, 2, null, 4],
                  "offsets": [],
                  "samples": [0.5, 1.25],
                  "mask": [true, false, true],
                  "labels": {"env": "prod", "nullable": null},
                  "tags": {"t1": {"k": "cpu", "weight": 7}, "t2": null},
                  "discount": 100,
                  "counts": {"a": 1, "b": 2},
                  "optBuckets": [9, 8]
                }
                """;
        byte[] bytes = utf8(json);

        // Route pin: calling DirectReader.read directly MUST succeed (no fallback!)
        Object direct = dr.read(bytes, mapper);
        // Oracle parity against strict tree path (via serialized JSON since record.toString prints array hashes)
        Object tree = mapper.fromJqValue(JqValues.parseStrict(bytes), eventCls);
        assertEquals(mapper.toJson(tree), mapper.toJson(direct));
        assertEquals(new java.math.BigDecimal("12345.67"), eventCls.getMethod("amount").invoke(direct));
        assertEquals(new java.math.BigInteger("9007199254740993"), eventCls.getMethod("seq").invoke(direct));
        assertArrayEquals(new int[]{1, 2, 0, 4}, (int[]) eventCls.getMethod("buckets").invoke(direct));
        assertArrayEquals(new long[0], (long[]) eventCls.getMethod("offsets").invoke(direct));
        assertArrayEquals(new double[]{0.5, 1.25}, (double[]) eventCls.getMethod("samples").invoke(direct));
        assertArrayEquals(new boolean[]{true, false, true}, (boolean[]) eventCls.getMethod("mask").invoke(direct));
        assertEquals(java.util.Optional.of(java.math.BigDecimal.valueOf(100L)),
                eventCls.getMethod("discount").invoke(direct));

        // Epoch-seconds integer for Instant/OffsetDateTime/ZonedDateTime/Duration also completes directly
        String epochJson = """
                {
                  "createdAt": 1733250600,
                  "offsetTs": 1733250600,
                  "zonedTs": 1733250600,
                  "ttl": 90,
                  "labels": {},
                  "tags": {}
                }
                """;
        Object epochDirect = dr.read(utf8(epochJson), mapper);
        Object epochTree = mapper.fromJqValue(JqValues.parseStrict(utf8(epochJson)), eventCls);
        assertEquals(mapper.toJson(epochTree), mapper.toJson(epochDirect));

        // Duplicate key inside Map<String, String> MUST fall back so strict mode rejects it
        byte[] dupMap = utf8("{\"labels\":{\"a\":\"1\",\"a\":\"2\"}}");
        assertThrows(io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.class,
                () -> dr.read(dupMap, mapper));
        assertThrows(IllegalArgumentException.class, () -> mapper.fromJsonStrict(dupMap, eventCls));

        // Duplicate key where first value is null MUST also fall back
        byte[] dupNullMap = utf8("{\"labels\":{\"a\":null,\"a\":\"2\"}}");
        assertThrows(io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.class,
                () -> dr.read(dupNullMap, mapper));
        assertThrows(IllegalArgumentException.class, () -> mapper.fromJsonStrict(dupNullMap, eventCls));

        // Null-second and null-null duplicates too (issue #278: the codegen's
        // size-delta check must catch every shape single-put)
        for (String dup : new String[] {
                "{\"labels\":{\"a\":\"2\",\"a\":null}}",
                "{\"labels\":{\"a\":null,\"a\":null}}",
                "{\"counts\":{\"x\":3,\"x\":4}}",
        }) {
            byte[] dupBytes = utf8(dup);
            assertThrows(io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.class,
                    () -> dr.read(dupBytes, mapper), dup);
            assertThrows(IllegalArgumentException.class, () -> mapper.fromJsonStrict(dupBytes, eventCls), dup);
        }
        // Record-valued maps keep the pre-decode containsKey guard
        byte[] dupTags = utf8("{\"tags\":{\"t\":{\"k\":\"cpu\",\"weight\":7},"
                + "\"t\":{\"k\":\"io\",\"weight\":1}}}");
        assertThrows(io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.class,
                () -> dr.read(dupTags, mapper));

        // Quoted BigDecimal / fractional epoch / invalid UUID fall back cleanly and match tree path
        byte[] quotedBd = utf8("{\"amount\":\"99.950\",\"createdAt\":1733250600.5}");
        assertThrows(io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.class,
                () -> dr.read(quotedBd, mapper));
        Object fallbackResult = mapper.fromJsonStrict(quotedBd, eventCls);
        Object fallbackTree = mapper.fromJqValue(JqValues.parseStrict(quotedBd), eventCls);
        assertEquals(fallbackTree.toString(), fallbackResult.toString());

        // Issue #256: unclosed nested arrays & missing separators in @JqMapped generated DirectReader
        String[] malformed = {
                "{\"buckets\":[1}",
                "{\"buckets\":[1,2}",
                "{\"buckets\":[1 2]}",
                "{\"optBuckets\":[9}",
                "{\"labels\":{\"a\":\"1\" \"b\":\"2\"}}",
                "{\"labels\":{\"a\":\"1\"]}"
        };
        for (String bad : malformed) {
            byte[] badBytes = utf8(bad);
            assertThrows(io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException.class,
                    () -> dr.read(badBytes, mapper),
                    "generated DirectReader must fall back on: " + bad);
            IllegalArgumentException oracle = assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseStrict(badBytes));
            IllegalArgumentException actual = assertThrows(IllegalArgumentException.class,
                    () -> mapper.fromJsonStrict(badBytes, eventCls),
                    "fromJsonStrict(@JqMapped) must reject: " + bad);
            assertEquals(oracle.getMessage(), actual.getMessage(), "parity for: " + bad);
        }
    }

    @Test
    void generatedDirectReaderAndMappingWrapConstructorAndSetterFailuresWithoutRetrying() throws Exception {
        // Issue #260: @JqMapped direct readers and tree mappings must wrap
        // constructor/creator/setter failures in JqMapperException with calls == 1.
        String recSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record RejectingRec(int x) {
                    public static int calls;
                    public RejectingRec {
                        calls++;
                        throw new IllegalStateException("rejected");
                    }
                }
                """;
        String iaeRecSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record RejectingIaeRec(int x) {
                    public static int calls;
                    public RejectingIaeRec {
                        calls++;
                        throw new IllegalArgumentException("bad x");
                    }
                }
                """;
        String creatorRecSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqCreator;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqName;

                @JqMapped
                public record RejectingCreatorRec(String name, int age) {
                    public static int calls;
                    @JqCreator
                    public static RejectingCreatorRec create(@JqName("name") String name, @JqName("age") int age) {
                        calls++;
                        throw new IllegalStateException("creator rejected");
                    }
                }
                """;
        String pojoCtorSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class RejectingCtorPojo {
                    public static int calls;
                    public int x;

                    public RejectingCtorPojo() {
                        calls++;
                        throw new IllegalStateException("ctor rejected");
                    }
                }
                """;
        String pojoSetterSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class RejectingSetterPojo {
                    public static int ctorCalls;
                    public static int setterCalls;
                    private int x;

                    public RejectingSetterPojo() { ctorCalls++; }
                    public int getX() { return x; }
                    public void setX(int x) {
                        setterCalls++;
                        throw new IllegalStateException("setter rejected");
                    }
                }
                """;

        URLClassLoader loader = compile(
                new String[]{"test.RejectingRec", "test.RejectingIaeRec", "test.RejectingCreatorRec",
                        "test.RejectingCtorPojo", "test.RejectingSetterPojo"},
                new String[]{recSrc, iaeRecSrc, creatorRecSrc, pojoCtorSrc, pojoSetterSrc});
        Class<?> recCls = Class.forName("test.RejectingRec", true, loader);
        Class<?> iaeRecCls = Class.forName("test.RejectingIaeRec", true, loader);
        Class<?> creatorCls = Class.forName("test.RejectingCreatorRec", true, loader);
        Class<?> pojoCtorCls = Class.forName("test.RejectingCtorPojo", true, loader);
        Class<?> pojoSetterCls = Class.forName("test.RejectingSetterPojo", true, loader);

        GeneratedMapping<?> recMap = loadMapping(loader, "test.RejectingRec");
        GeneratedMapping<?> iaeMap = loadMapping(loader, "test.RejectingIaeRec");
        GeneratedMapping<?> creatorMap = loadMapping(loader, "test.RejectingCreatorRec");
        GeneratedMapping<?> pojoCtorMap = loadMapping(loader, "test.RejectingCtorPojo");
        GeneratedMapping<?> pojoSetterMap = loadMapping(loader, "test.RejectingSetterPojo");
        assertNotNull(recMap.directReader());
        assertNotNull(pojoCtorMap.directReader());
        assertNotNull(pojoSetterMap.directReader());

        JqMapper mapper = JqMapper.builder()
                .register(recMap)
                .register(iaeMap)
                .register(creatorMap)
                .register(pojoCtorMap)
                .register(pojoSetterMap)
                .build();

        byte[] json = utf8("{\"x\":1}");
        byte[] extraJson = utf8("{\"x\":1,\"extra\":2}");

        // 1. Record rejecting with IllegalStateException across all routes
        recCls.getField("calls").setInt(null, 0);
        JqMapperException e1 = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(json, recCls));
        assertInstanceOf(IllegalStateException.class, e1.getCause());
        assertEquals(1, recCls.getField("calls").getInt(null));

        recCls.getField("calls").setInt(null, 0);
        JqMapperException e2 = assertThrows(JqMapperException.class,
                () -> mapper.fromJson(json, recCls));
        assertInstanceOf(IllegalStateException.class, e2.getCause());
        assertEquals(1, recCls.getField("calls").getInt(null));

        // Positional fast path in fromJqValue
        recCls.getField("calls").setInt(null, 0);
        JqMapperException e3 = assertThrows(JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse(json), recCls));
        assertInstanceOf(IllegalStateException.class, e3.getCause());
        assertEquals(1, recCls.getField("calls").getInt(null));

        // Slow path in fromJqValue
        recCls.getField("calls").setInt(null, 0);
        JqMapperException e4 = assertThrows(JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse(extraJson), recCls));
        assertInstanceOf(IllegalStateException.class, e4.getCause());
        assertEquals(1, recCls.getField("calls").getInt(null));

        // 2. Record rejecting with IllegalArgumentException (must not retry in fromJson)
        iaeRecCls.getField("calls").setInt(null, 0);
        JqMapperException iaeEx = assertThrows(JqMapperException.class,
                () -> mapper.fromJson(json, iaeRecCls));
        assertInstanceOf(IllegalArgumentException.class, iaeEx.getCause());
        assertEquals(1, iaeRecCls.getField("calls").getInt(null));

        // 3. @JqCreator record positional fast path must not fall through and retry
        creatorCls.getField("calls").setInt(null, 0);
        JqMapperException c1 = assertThrows(JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse("{\"name\":\"a\",\"age\":1}"), creatorCls));
        assertInstanceOf(IllegalStateException.class, c1.getCause());
        assertEquals(1, creatorCls.getField("calls").getInt(null));

        creatorCls.getField("calls").setInt(null, 0);
        JqMapperException c2 = assertThrows(JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse("{\"age\":1,\"name\":\"a\"}"), creatorCls));
        assertInstanceOf(IllegalStateException.class, c2.getCause());
        assertEquals(1, creatorCls.getField("calls").getInt(null));

        // 4. POJO rejecting in no-arg constructor across DirectReader and fromJqValue
        pojoCtorCls.getField("calls").setInt(null, 0);
        JqMapperException pc1 = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(json, pojoCtorCls));
        assertInstanceOf(IllegalStateException.class, pc1.getCause());
        assertEquals(1, pojoCtorCls.getField("calls").getInt(null));

        pojoCtorCls.getField("calls").setInt(null, 0);
        JqMapperException pc2 = assertThrows(JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse(json), pojoCtorCls));
        assertInstanceOf(IllegalStateException.class, pc2.getCause());
        assertEquals(1, pojoCtorCls.getField("calls").getInt(null));

        // 5. POJO rejecting in setter across DirectReader and fromJqValue (positional + slow)
        pojoSetterCls.getField("ctorCalls").setInt(null, 0);
        pojoSetterCls.getField("setterCalls").setInt(null, 0);
        JqMapperException ps1 = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(json, pojoSetterCls));
        assertInstanceOf(IllegalStateException.class, ps1.getCause());
        assertEquals(1, pojoSetterCls.getField("ctorCalls").getInt(null));
        assertEquals(1, pojoSetterCls.getField("setterCalls").getInt(null));

        pojoSetterCls.getField("ctorCalls").setInt(null, 0);
        pojoSetterCls.getField("setterCalls").setInt(null, 0);
        JqMapperException ps2 = assertThrows(JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse(json), pojoSetterCls));
        assertInstanceOf(IllegalStateException.class, ps2.getCause());
        assertEquals(1, pojoSetterCls.getField("ctorCalls").getInt(null));
        assertEquals(1, pojoSetterCls.getField("setterCalls").getInt(null));

        pojoSetterCls.getField("ctorCalls").setInt(null, 0);
        pojoSetterCls.getField("setterCalls").setInt(null, 0);
        JqMapperException ps3 = assertThrows(JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse(extraJson), pojoSetterCls));
        assertInstanceOf(IllegalStateException.class, ps3.getCause());
        assertEquals(1, pojoSetterCls.getField("ctorCalls").getInt(null));
        assertEquals(1, pojoSetterCls.getField("setterCalls").getInt(null));
    }

    @Test
    void listAndArrayFallbackDoNotReconstructEarlierElements() throws Exception {
        // Issue #261: falling back on element k must not reconstruct elements 0..k-1
        String countedSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record Counted(int x) {
                    public static int calls;
                    public Counted {
                        calls++;
                        if (x < 0) throw new IllegalStateException("negative: " + x);
                    }
                }
                """;

        URLClassLoader loader = compile(new String[]{"test.Counted"}, new String[]{countedSrc});
        Class<?> countedCls = Class.forName("test.Counted", true, loader);
        GeneratedMapping<?> mapping = loadMapping(loader, "test.Counted");
        assertNotNull(mapping.directReader());

        JqMapper mapper = JqMapper.builder().register(mapping).build();
        Type listType = listOf(countedCls);
        Class<?> arrayType = countedCls.arrayType();

        // 1. Exact issue #261 repro: escaped key on element 1
        byte[] escaped = utf8("[{\"x\":1},{\"\\u0078\":2}]");
        countedCls.getField("calls").setInt(null, 0);
        List<?> strictList = mapper.fromJsonStrict(escaped, listType);
        assertEquals(2, strictList.size());
        assertEquals(1, countedCls.getMethod("x").invoke(strictList.get(0)));
        assertEquals(2, countedCls.getMethod("x").invoke(strictList.get(1)));
        assertEquals(2, countedCls.getField("calls").getInt(null));

        // 2. Top-level array strict
        countedCls.getField("calls").setInt(null, 0);
        Object[] strictArr = (Object[]) mapper.fromJsonStrict(escaped, arrayType);
        assertEquals(2, strictArr.length);
        assertEquals(1, countedCls.getMethod("x").invoke(strictArr[0]));
        assertEquals(2, countedCls.getMethod("x").invoke(strictArr[1]));
        assertEquals(2, countedCls.getField("calls").getInt(null));

        // 3. Lenient fromJson with escaped key and scalar coercion on element 1
        countedCls.getField("calls").setInt(null, 0);
        List<?> lenientList = mapper.fromJson(utf8("[{\"x\":1},{\"x\":\"2\"}]"), listType);
        assertEquals(2, lenientList.size());
        assertEquals(1, countedCls.getMethod("x").invoke(lenientList.get(0)));
        assertEquals(2, countedCls.getMethod("x").invoke(lenientList.get(1)));
        assertEquals(2, countedCls.getField("calls").getInt(null));

        countedCls.getField("calls").setInt(null, 0);
        Object[] lenientArr = (Object[]) mapper.fromJson(escaped, arrayType);
        assertEquals(2, lenientArr.length);
        assertEquals(1, countedCls.getMethod("x").invoke(lenientArr[0]));
        assertEquals(2, countedCls.getMethod("x").invoke(lenientArr[1]));
        assertEquals(2, countedCls.getField("calls").getInt(null));

        // 4. Binding error on element 1 keeps indexed path and calls == 1
        countedCls.getField("calls").setInt(null, 0);
        JqMapperException mismatch = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(utf8("[{\"x\":1},{\"x\":{}}]"), listType));
        assertTrue(mismatch.getMessage().contains("$[1].x"), mismatch.getMessage());
        assertEquals(1, countedCls.getField("calls").getInt(null));

        // 5. Syntax error after element 0 throws IllegalArgumentException without re-running constructors
        countedCls.getField("calls").setInt(null, 0);
        assertThrows(IllegalArgumentException.class,
                () -> mapper.fromJsonStrict(utf8("[{\"x\":1},{\"x\":2"), listType));
        assertEquals(1, countedCls.getField("calls").getInt(null));

        countedCls.getField("calls").setInt(null, 0);
        assertThrows(IllegalArgumentException.class,
                () -> mapper.fromJsonStrict(utf8("[{\"x\":1},{\"x\":2}"), listType));
        assertEquals(2, countedCls.getField("calls").getInt(null));

        countedCls.getField("calls").setInt(null, 0);
        assertThrows(IllegalArgumentException.class,
                () -> mapper.fromJsonStrict(utf8("[{\"x\":1}] trailing"), listType));
        assertEquals(1, countedCls.getField("calls").getInt(null));

        // 6. Constructor failure on element 1 wraps with $[1] and calls == 2 (no retry)
        countedCls.getField("calls").setInt(null, 0);
        JqMapperException ctorFail = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(utf8("[{\"x\":1},{\"x\":-1}]"), listType));
        assertInstanceOf(IllegalStateException.class, ctorFail.getCause());
        assertTrue(ctorFail.getMessage().contains("$[1]"), ctorFail.getMessage());
        assertEquals(2, countedCls.getField("calls").getInt(null));

        // 7. Syntax error AFTER element 1's failing constructor preserves syntax-before-binding
        countedCls.getField("calls").setInt(null, 0);
        assertThrows(IllegalArgumentException.class,
                () -> mapper.fromJsonStrict(utf8("[{\"x\":1},{\"x\":-1},]"), listType));
        assertEquals(2, countedCls.getField("calls").getInt(null));
    }

    @Test
    void rejectingElementAndNestedContainersDoNotRetryOrLosePath() throws Exception {
        // Issue #262: list binding and nested containers must wrap throwing
        // constructors/setters with their full path and never retry them.
        String rejectingSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record Rejecting(int x) {
                    public static int calls;
                    public Rejecting {
                        calls++;
                        throw new IllegalStateException("rejected");
                    }
                }
                """;

        String okSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record OkElem(int x) {
                    public static int calls;
                    public OkElem {
                        calls++;
                    }
                }
                """;

        String rejectingPojoSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class RejectingPojo {
                    public static int ctorCalls;
                    public static int setterCalls;
                    private int x;
                    public RejectingPojo() { ctorCalls++; }
                    public int getX() { return x; }
                    public void setX(int x) {
                        setterCalls++;
                        throw new IllegalStateException("setter rejected");
                    }
                }
                """;

        String wrapperSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.List;

                @JqMapped
                public record Wrapper(List<Rejecting> items) {}
                """;

        String holderSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record Holder(Rejecting r) {}
                """;

        String mapHolderSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.util.Map;

                @JqMapped
                public record MapHolder(Map<String, Rejecting> m) {}
                """;

        String holderPojoSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public class HolderPojo {
                    public Rejecting r;
                }
                """;

        String pairSrc = """
                package test;

                import io.hyperfoil.tools.jjq.mapper.JqMapped;

                @JqMapped
                public record Pair(OkElem a, Rejecting b) {}
                """;

        URLClassLoader loader = compile(
                new String[]{
                        "test.Rejecting", "test.OkElem", "test.RejectingPojo",
                        "test.Wrapper", "test.Holder", "test.MapHolder",
                        "test.HolderPojo", "test.Pair"
                },
                new String[]{
                        rejectingSrc, okSrc, rejectingPojoSrc,
                        wrapperSrc, holderSrc, mapHolderSrc,
                        holderPojoSrc, pairSrc
                });

        Class<?> rejectingCls = Class.forName("test.Rejecting", true, loader);
        Class<?> okCls = Class.forName("test.OkElem", true, loader);
        Class<?> rejectingPojoCls = Class.forName("test.RejectingPojo", true, loader);
        Class<?> wrapperCls = Class.forName("test.Wrapper", true, loader);
        Class<?> holderCls = Class.forName("test.Holder", true, loader);
        Class<?> mapHolderCls = Class.forName("test.MapHolder", true, loader);
        Class<?> holderPojoCls = Class.forName("test.HolderPojo", true, loader);
        Class<?> pairCls = Class.forName("test.Pair", true, loader);

        JqMapper mapper = JqMapper.builder()
                .register(loadMapping(loader, "test.Rejecting"))
                .register(loadMapping(loader, "test.OkElem"))
                .register(loadMapping(loader, "test.RejectingPojo"))
                .register(loadMapping(loader, "test.Wrapper"))
                .register(loadMapping(loader, "test.Holder"))
                .register(loadMapping(loader, "test.MapHolder"))
                .register(loadMapping(loader, "test.HolderPojo"))
                .register(loadMapping(loader, "test.Pair"))
                .build();

        Type listType = listOf(rejectingCls);
        Class<?> arrayType = rejectingCls.arrayType();

        // 1. Exact issue #262 repro: [null,{"x":1}] strict & lenient, List & array
        byte[] nullThenReject = utf8("[null,{\"x\":1}]");
        rejectingCls.getField("calls").setInt(null, 0);
        JqMapperException e1 = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(nullThenReject, listType));
        assertInstanceOf(IllegalStateException.class, e1.getCause());
        assertTrue(e1.getMessage().contains("$[1]"), e1.getMessage());
        assertEquals(1, rejectingCls.getField("calls").getInt(null));

        rejectingCls.getField("calls").setInt(null, 0);
        JqMapperException e1Arr = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(nullThenReject, arrayType));
        assertInstanceOf(IllegalStateException.class, e1Arr.getCause());
        assertTrue(e1Arr.getMessage().contains("$[1]"), e1Arr.getMessage());
        assertEquals(1, rejectingCls.getField("calls").getInt(null));

        rejectingCls.getField("calls").setInt(null, 0);
        JqMapperException e1Lenient = assertThrows(JqMapperException.class,
                () -> mapper.fromJson(nullThenReject, listType));
        assertInstanceOf(IllegalStateException.class, e1Lenient.getCause());
        assertTrue(e1Lenient.getMessage().contains("$[1]"), e1Lenient.getMessage());
        assertEquals(1, rejectingCls.getField("calls").getInt(null));

        // 2. Element 0 rejects ([{\"x\":1}]), escaped key fallback ([null,{\"\\u0078\":1}]), trailing syntax error
        rejectingCls.getField("calls").setInt(null, 0);
        JqMapperException e0 = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(utf8("[{\"x\":1}]"), listType));
        assertInstanceOf(IllegalStateException.class, e0.getCause());
        assertTrue(e0.getMessage().contains("$[0]"), e0.getMessage());
        assertEquals(1, rejectingCls.getField("calls").getInt(null));

        rejectingCls.getField("calls").setInt(null, 0);
        JqMapperException eEsc = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(utf8("[null,{\"\\u0078\":1}]"), listType));
        assertInstanceOf(IllegalStateException.class, eEsc.getCause());
        assertTrue(eEsc.getMessage().contains("$[1]"), eEsc.getMessage());
        assertEquals(1, rejectingCls.getField("calls").getInt(null));

        rejectingCls.getField("calls").setInt(null, 0);
        assertThrows(IllegalArgumentException.class,
                () -> mapper.fromJsonStrict(utf8("[null,{\"x\":1},]"), listType));
        assertEquals(1, rejectingCls.getField("calls").getInt(null));

        // 3. POJO setter throwing in List<RejectingPojo>
        rejectingPojoCls.getField("ctorCalls").setInt(null, 0);
        rejectingPojoCls.getField("setterCalls").setInt(null, 0);
        JqMapperException ePojo = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(nullThenReject, listOf(rejectingPojoCls)));
        assertInstanceOf(IllegalStateException.class, ePojo.getCause());
        assertTrue(ePojo.getMessage().contains("$[1]"), ePojo.getMessage());
        assertEquals(1, rejectingPojoCls.getField("ctorCalls").getInt(null));
        assertEquals(1, rejectingPojoCls.getField("setterCalls").getInt(null));

        // 4. Nested list field: Wrapper(List<Rejecting> items) via DirectReader, fromJson, and fromJqValue positional path
        byte[] wrapperJson = utf8("{\"items\":[null,{\"x\":1}]}");
        rejectingCls.getField("calls").setInt(null, 0);
        JqMapperException eWrapDirect = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(wrapperJson, wrapperCls));
        assertInstanceOf(IllegalStateException.class, eWrapDirect.getCause());
        assertTrue(eWrapDirect.getMessage().contains("$.items[1]"), eWrapDirect.getMessage());
        assertEquals(1, rejectingCls.getField("calls").getInt(null));

        rejectingCls.getField("calls").setInt(null, 0);
        JqMapperException eWrapLenient = assertThrows(JqMapperException.class,
                () -> mapper.fromJson(wrapperJson, wrapperCls));
        assertInstanceOf(IllegalStateException.class, eWrapLenient.getCause());
        assertTrue(eWrapLenient.getMessage().contains("$.items[1]"), eWrapLenient.getMessage());
        assertEquals(1, rejectingCls.getField("calls").getInt(null));

        rejectingCls.getField("calls").setInt(null, 0);
        JqMapperException eWrapPos = assertThrows(JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse(wrapperJson), wrapperCls));
        assertInstanceOf(IllegalStateException.class, eWrapPos.getCause());
        assertTrue(eWrapPos.getMessage().contains("$.items[1]"), eWrapPos.getMessage());
        assertEquals(1, rejectingCls.getField("calls").getInt(null));

        rejectingCls.getField("calls").setInt(null, 0);
        assertThrows(IllegalArgumentException.class,
                () -> mapper.fromJsonStrict(utf8("{\"items\":[null,{\"x\":1},]}"), wrapperCls));
        assertEquals(1, rejectingCls.getField("calls").getInt(null));

        // 5. Multi-level List<Wrapper> on [null,{"items":[null,{"x":1}]}]
        rejectingCls.getField("calls").setInt(null, 0);
        JqMapperException eListWrap = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(utf8("[null,{\"items\":[null,{\"x\":1}]}]"), listOf(wrapperCls)));
        assertInstanceOf(IllegalStateException.class, eListWrap.getCause());
        assertTrue(eListWrap.getMessage().contains("$[1].items[1]"), eListWrap.getMessage());
        assertEquals(1, rejectingCls.getField("calls").getInt(null));

        // 6. Nested object field & Map field & POJO positional fast path
        byte[] holderJson = utf8("{\"r\":{\"x\":1}}");
        rejectingCls.getField("calls").setInt(null, 0);
        JqMapperException eHoldDirect = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(holderJson, holderCls));
        assertInstanceOf(IllegalStateException.class, eHoldDirect.getCause());
        assertTrue(eHoldDirect.getMessage().contains("$.r"), eHoldDirect.getMessage());
        assertEquals(1, rejectingCls.getField("calls").getInt(null));

        rejectingCls.getField("calls").setInt(null, 0);
        JqMapperException eHoldPos = assertThrows(JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse(holderJson), holderCls));
        assertInstanceOf(IllegalStateException.class, eHoldPos.getCause());
        assertTrue(eHoldPos.getMessage().contains("$.r"), eHoldPos.getMessage());
        assertEquals(1, rejectingCls.getField("calls").getInt(null));

        rejectingCls.getField("calls").setInt(null, 0);
        JqMapperException eHoldPojoDirect = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(holderJson, holderPojoCls));
        assertInstanceOf(IllegalStateException.class, eHoldPojoDirect.getCause());
        assertTrue(eHoldPojoDirect.getMessage().contains("$.r"), eHoldPojoDirect.getMessage());
        assertEquals(1, rejectingCls.getField("calls").getInt(null));

        rejectingCls.getField("calls").setInt(null, 0);
        JqMapperException eHoldPojoPos = assertThrows(JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse(holderJson), holderPojoCls));
        assertInstanceOf(IllegalStateException.class, eHoldPojoPos.getCause());
        assertTrue(eHoldPojoPos.getMessage().contains("$.r"), eHoldPojoPos.getMessage());
        assertEquals(1, rejectingCls.getField("calls").getInt(null));

        byte[] mapJson = utf8("{\"m\":{\"k\":{\"x\":1}}}");
        rejectingCls.getField("calls").setInt(null, 0);
        JqMapperException eMapDirect = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(mapJson, mapHolderCls));
        assertInstanceOf(IllegalStateException.class, eMapDirect.getCause());
        assertTrue(eMapDirect.getMessage().contains("$.m.k"), eMapDirect.getMessage());
        assertEquals(1, rejectingCls.getField("calls").getInt(null));

        rejectingCls.getField("calls").setInt(null, 0);
        JqMapperException eMapPos = assertThrows(JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse(mapJson), mapHolderCls));
        assertInstanceOf(IllegalStateException.class, eMapPos.getCause());
        assertTrue(eMapPos.getMessage().contains("$.m.k"), eMapPos.getMessage());
        assertEquals(1, rejectingCls.getField("calls").getInt(null));

        // 7. Sibling field a is not reconstructed when field b throws (DirectReader & positional fast path)
        byte[] pairJson = utf8("{\"a\":{\"x\":1},\"b\":{\"x\":2}}");
        okCls.getField("calls").setInt(null, 0);
        rejectingCls.getField("calls").setInt(null, 0);
        JqMapperException ePairDirect = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(pairJson, pairCls));
        assertInstanceOf(IllegalStateException.class, ePairDirect.getCause());
        assertTrue(ePairDirect.getMessage().contains("$.b"), ePairDirect.getMessage());
        assertEquals(1, okCls.getField("calls").getInt(null));
        assertEquals(1, rejectingCls.getField("calls").getInt(null));

        okCls.getField("calls").setInt(null, 0);
        rejectingCls.getField("calls").setInt(null, 0);
        JqMapperException ePairPos = assertThrows(JqMapperException.class,
                () -> mapper.fromJqValue(JqValues.parse(pairJson), pairCls));
        assertInstanceOf(IllegalStateException.class, ePairPos.getCause());
        assertTrue(ePairPos.getMessage().contains("$.b"), ePairPos.getMessage());
        assertEquals(1, okCls.getField("calls").getInt(null));
        assertEquals(1, rejectingCls.getField("calls").getInt(null));
    }

    @Test
    void unpairedSurrogateWireKeyDeclinesGeneratedDirectReader() throws Exception {
        String src = """
                package drtest;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import io.hyperfoil.tools.jjq.mapper.JqName;
                @JqMapped
                public record SurrogateKey(@JqName("\\uD800-k") int v) {}
                """;
        URLClassLoader loader = compile(new String[]{"drtest.SurrogateKey"}, new String[]{src});
        Class<?> cls = Class.forName("drtest.SurrogateKey", true, loader);
        GeneratedMapping<?> mapping = loadMapping(loader, "drtest.SurrogateKey");
        assertNull(mapping.directReader(),
                "unpaired-surrogate wire key must decline inline DirectReader");

        JqMapper mapper = JqMapper.builder().register(mapping).build();
        Object qmark = mapper.fromJsonStrict(utf8("{\"?-k\":42}"), cls);
        assertEquals(0, cls.getMethod("v").invoke(qmark));
        Object escaped = mapper.fromJson(utf8("{\"\\uD800-k\":42}"), cls);
        assertEquals(42, cls.getMethod("v").invoke(escaped));
    }

    @Test
    void temporalAndUuidDirectReadAndByteSerializeRoundTrip() throws Exception {
        String recSrc = """
                package drtest;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.time.*;
                import java.util.List;
                import java.util.UUID;
                @JqMapped
                public record TemporalRec(
                        UUID id,
                        Instant createdAt,
                        LocalDate day,
                        LocalTime time,
                        LocalDateTime localDateTime,
                        OffsetDateTime offsetDateTime,
                        ZonedDateTime zonedDateTime,
                        Duration duration,
                        List<UUID> ids,
                        List<Instant> marks) {}
                """;
        String pojoSrc = """
                package drtest;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.time.*;
                import java.util.UUID;
                @JqMapped
                public class TemporalPojo {
                    private UUID id;
                    private Instant createdAt;
                    private LocalDate day;
                    private LocalTime time;
                    private LocalDateTime localDateTime;
                    private OffsetDateTime offsetDateTime;
                    private ZonedDateTime zonedDateTime;
                    private Duration duration;
                    public TemporalPojo() {}
                    public UUID getId() { return id; }
                    public void setId(UUID id) { this.id = id; }
                    public Instant getCreatedAt() { return createdAt; }
                    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
                    public LocalDate getDay() { return day; }
                    public void setDay(LocalDate day) { this.day = day; }
                    public LocalTime getTime() { return time; }
                    public void setTime(LocalTime time) { this.time = time; }
                    public LocalDateTime getLocalDateTime() { return localDateTime; }
                    public void setLocalDateTime(LocalDateTime localDateTime) { this.localDateTime = localDateTime; }
                    public OffsetDateTime getOffsetDateTime() { return offsetDateTime; }
                    public void setOffsetDateTime(OffsetDateTime offsetDateTime) { this.offsetDateTime = offsetDateTime; }
                    public ZonedDateTime getZonedDateTime() { return zonedDateTime; }
                    public void setZonedDateTime(ZonedDateTime zonedDateTime) { this.zonedDateTime = zonedDateTime; }
                    public Duration getDuration() { return duration; }
                    public void setDuration(Duration duration) { this.duration = duration; }
                }
                """;
        URLClassLoader loader = compile(
                new String[]{"drtest.TemporalRec", "drtest.TemporalPojo"},
                new String[]{recSrc, pojoSrc});
        Class<?> recCls = Class.forName("drtest.TemporalRec", true, loader);
        Class<?> pojoCls = Class.forName("drtest.TemporalPojo", true, loader);
        GeneratedMapping<?> recMap = loadMapping(loader, "drtest.TemporalRec");
        GeneratedMapping<?> pojoMap = loadMapping(loader, "drtest.TemporalPojo");
        assertNotNull(recMap.directReader());
        assertNotNull(pojoMap.directReader());

        JqMapper mapper = JqMapper.builder().register(recMap).register(pojoMap).build();
        java.util.UUID id = java.util.UUID.fromString("550e8400-e29b-41d4-a716-446655440000");
        java.time.Instant inst = java.time.Instant.parse("2026-12-28T14:30:05.123456Z");
        java.time.LocalDate ld = java.time.LocalDate.of(2026, 12, 28);
        java.time.LocalTime lt = java.time.LocalTime.of(14, 30);
        java.time.LocalDateTime ldt = java.time.LocalDateTime.of(2026, 12, 28, 14, 30, 5, 100_000_000);
        java.time.OffsetDateTime odt = java.time.OffsetDateTime.of(2026, 12, 28, 14, 30, 0, 0, java.time.ZoneOffset.ofHours(2));
        java.time.ZonedDateTime zdt = java.time.ZonedDateTime.of(2026, 12, 28, 14, 30, 5, 1, java.time.ZoneId.of("Europe/Oslo"));
        java.time.Duration dur = java.time.Duration.ofSeconds(-61, 500_000_000);

        Object rec = recCls.getDeclaredConstructors()[0].newInstance(
                id, inst, ld, lt, ldt, odt, zdt, dur, List.of(id), List.of(inst, java.time.Instant.EPOCH));
        byte[] recBytes = mapper.toJsonBytes(rec);
        assertEquals(mapper.toJson(rec), new String(recBytes, StandardCharsets.UTF_8));
        assertEquals(rec, mapper.fromJsonStrict(recBytes, recCls));

        // Null record fields
        Object nullRec = recCls.getDeclaredConstructors()[0].newInstance(
                null, null, null, null, null, null, null, null, null, null);
        byte[] nullRecBytes = mapper.toJsonBytes(nullRec);
        assertEquals(mapper.toJson(nullRec), new String(nullRecBytes, StandardCharsets.UTF_8));
        assertEquals(nullRec, mapper.fromJsonStrict(nullRecBytes, recCls));

        // POJO round-trip
        Object pojo = pojoCls.getDeclaredConstructor().newInstance();
        pojoCls.getMethod("setId", java.util.UUID.class).invoke(pojo, id);
        pojoCls.getMethod("setCreatedAt", java.time.Instant.class).invoke(pojo, inst);
        pojoCls.getMethod("setDay", java.time.LocalDate.class).invoke(pojo, ld);
        pojoCls.getMethod("setTime", java.time.LocalTime.class).invoke(pojo, lt);
        pojoCls.getMethod("setLocalDateTime", java.time.LocalDateTime.class).invoke(pojo, ldt);
        pojoCls.getMethod("setOffsetDateTime", java.time.OffsetDateTime.class).invoke(pojo, odt);
        pojoCls.getMethod("setZonedDateTime", java.time.ZonedDateTime.class).invoke(pojo, zdt);
        pojoCls.getMethod("setDuration", java.time.Duration.class).invoke(pojo, dur);
        byte[] pojoBytes = mapper.toJsonBytes(pojo);
        assertEquals(mapper.toJson(pojo), new String(pojoBytes, StandardCharsets.UTF_8));
        Object decodedPojo = mapper.fromJsonStrict(pojoBytes, pojoCls);
        assertEquals(id, pojoCls.getMethod("getId").invoke(decodedPojo));
        assertEquals(inst, pojoCls.getMethod("getCreatedAt").invoke(decodedPojo));
        assertEquals(zdt, pojoCls.getMethod("getZonedDateTime").invoke(decodedPojo));
        assertEquals(dur, pojoCls.getMethod("getDuration").invoke(decodedPojo));
    }

    @Test
    void base64DirectReadAndByteSerializeRoundTrip() throws Exception {
        String recSrc = """
                package drtest;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.nio.ByteBuffer;
                import java.util.List;
                import java.util.Optional;
                @JqMapped
                public record BinaryRec(
                        byte[] payload,
                        ByteBuffer buffer,
                        List<byte[]> chunks,
                        Optional<byte[]> optPayload) {}
                """;
        String pojoSrc = """
                package drtest;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                import java.nio.ByteBuffer;
                @JqMapped
                public class BinaryPojo {
                    private byte[] payload;
                    private ByteBuffer buffer;
                    public BinaryPojo() {}
                    public byte[] getPayload() { return payload; }
                    public void setPayload(byte[] payload) { this.payload = payload; }
                    public ByteBuffer getBuffer() { return buffer; }
                    public void setBuffer(ByteBuffer buffer) { this.buffer = buffer; }
                }
                """;
        URLClassLoader loader = compile(
                new String[]{"drtest.BinaryRec", "drtest.BinaryPojo"},
                new String[]{recSrc, pojoSrc});
        Class<?> recCls = Class.forName("drtest.BinaryRec", true, loader);
        Class<?> pojoCls = Class.forName("drtest.BinaryPojo", true, loader);
        GeneratedMapping<?> recMap = loadMapping(loader, "drtest.BinaryRec");
        GeneratedMapping<?> pojoMap = loadMapping(loader, "drtest.BinaryPojo");
        DirectReader<?> recDr = recMap.directReader();
        DirectReader<?> pojoDr = pojoMap.directReader();
        assertNotNull(recDr, "BinaryRec must emit DirectReader");
        assertNotNull(pojoDr, "BinaryPojo must emit DirectReader");

        JqMapper mapper = JqMapper.builder().register(recMap).register(pojoMap).build();
        byte[] data = new byte[100];
        for (int i = 0; i < data.length; i++) data[i] = (byte) (i * 31 - 128);
        java.nio.ByteBuffer directBuf = java.nio.ByteBuffer.allocateDirect(5);
        directBuf.put(new byte[]{10, 20, 30, 40, 50}).flip();

        Object rec = recCls.getDeclaredConstructors()[0].newInstance(
                data, directBuf, List.of(new byte[0], new byte[]{1, 2, 3}), Optional.of(new byte[]{9, 8}));
        byte[] recBytes = mapper.toJsonBytes(rec);
        assertEquals(mapper.toJson(rec), new String(recBytes, StandardCharsets.UTF_8));
        assertEquals(0, directBuf.position(), "direct ByteBuffer position must not move on serialize");
        assertEquals(5, directBuf.limit());

        // DirectReader completes directly (no fallback!)
        Object decodedRec = recDr.read(recBytes, mapper);
        assertArrayEquals(data, (byte[]) recCls.getMethod("payload").invoke(decodedRec));
        assertEquals(java.nio.ByteBuffer.wrap(new byte[]{10, 20, 30, 40, 50}),
                recCls.getMethod("buffer").invoke(decodedRec));
        @SuppressWarnings("unchecked")
        List<byte[]> decodedChunks = (List<byte[]>) recCls.getMethod("chunks").invoke(decodedRec);
        assertEquals(2, decodedChunks.size());
        assertArrayEquals(new byte[0], decodedChunks.get(0));
        assertArrayEquals(new byte[]{1, 2, 3}, decodedChunks.get(1));
        @SuppressWarnings("unchecked")
        Optional<byte[]> decodedOpt = (Optional<byte[]>) recCls.getMethod("optPayload").invoke(decodedRec);
        assertArrayEquals(new byte[]{9, 8}, decodedOpt.orElseThrow());

        // Null & empty fields
        Object nullRec = recCls.getDeclaredConstructors()[0].newInstance(
                null, null, null, Optional.empty());
        byte[] nullRecBytes = mapper.toJsonBytes(nullRec);
        assertEquals(mapper.toJson(nullRec), new String(nullRecBytes, StandardCharsets.UTF_8));
        Object decodedNullRec = recDr.read(nullRecBytes, mapper);
        assertNull(recCls.getMethod("payload").invoke(decodedNullRec));
        assertNull(recCls.getMethod("buffer").invoke(decodedNullRec));

        // Legacy JSON number array and CR/LF Base64 trigger DirectReadFallbackException and bind via tree
        byte[] legacyJson = utf8("{\"payload\":[65,66,67,68],\"buffer\":\"SGVs\\nbG8=\"}");
        assertThrows(DirectReadFallbackException.class, () -> recDr.read(legacyJson, mapper));
        Object fallbackRec = mapper.fromJsonStrict(legacyJson, recCls);
        assertArrayEquals("ABCD".getBytes(StandardCharsets.UTF_8),
                (byte[]) recCls.getMethod("payload").invoke(fallbackRec));
        assertEquals(java.nio.ByteBuffer.wrap("Hello".getBytes(StandardCharsets.UTF_8)),
                recCls.getMethod("buffer").invoke(fallbackRec));

        // POJO round-trip via DirectReader & byte serializer
        Object pojo = pojoCls.getDeclaredConstructor().newInstance();
        pojoCls.getMethod("setPayload", byte[].class).invoke(pojo, data);
        pojoCls.getMethod("setBuffer", java.nio.ByteBuffer.class).invoke(pojo, directBuf);
        byte[] pojoBytes = mapper.toJsonBytes(pojo);
        assertEquals(mapper.toJson(pojo), new String(pojoBytes, StandardCharsets.UTF_8));
        Object decodedPojo = pojoDr.read(pojoBytes, mapper);
        assertArrayEquals(data, (byte[]) pojoCls.getMethod("getPayload").invoke(decodedPojo));
        assertEquals(java.nio.ByteBuffer.wrap(new byte[]{10, 20, 30, 40, 50}),
                pojoCls.getMethod("getBuffer").invoke(decodedPojo));
    }

    @Test
    void directReaderHandles16To17DigitDoublesAndScientificNotationWithoutFallback() throws Exception {
        String recSrc = """
                package drtest;
                import io.hyperfoil.tools.jjq.mapper.JqMapped;
                @JqMapped
                public record SciMetrics(
                        double pi,
                        double frac17,
                        double tiny,
                        double avogadro,
                        double minSubnormal,
                        double negZero,
                        float single,
                        double[] series) {}
                """;
        URLClassLoader loader = compile(new String[]{"drtest.SciMetrics"}, new String[]{recSrc});
        Class<?> cls = Class.forName("drtest.SciMetrics", true, loader);
        GeneratedMapping<?> mapping = loadMapping(loader, "drtest.SciMetrics");
        DirectReader<?> dr = mapping.directReader();
        assertNotNull(dr, "SciMetrics must emit DirectReader");

        JqMapper mapper = JqMapper.create();
        byte[] json = utf8("{\"pi\":3.141592653589793,"
                + "\"frac17\":0.12345678901234567,"
                + "\"tiny\":1.5e-25,"
                + "\"avogadro\":6.02214076e23,"
                + "\"minSubnormal\":4.9e-324,"
                + "\"negZero\":-0.0,"
                + "\"single\":1.2345678901234567e-10,"
                + "\"series\":[1.7976931348623157e308,2.2250738585072014e-308,1e23,9007199254740993.0]}");

        // Route pin: DirectReader.read must succeed directly without throwing DirectReadFallbackException!
        Object direct = dr.read(json, mapper);
        Object tree = mapper.fromJqValue(JqValues.parseStrict(json), cls);

        for (String m : new String[]{"pi", "frac17", "tiny", "avogadro", "minSubnormal", "negZero"}) {
            double exp = (double) cls.getMethod(m).invoke(tree);
            double act = (double) cls.getMethod(m).invoke(direct);
            assertEquals(Double.doubleToRawLongBits(exp), Double.doubleToRawLongBits(act), "field " + m);
        }
        assertEquals(Float.floatToRawIntBits((float) cls.getMethod("single").invoke(tree)),
                Float.floatToRawIntBits((float) cls.getMethod("single").invoke(direct)));
        double[] expSeries = (double[]) cls.getMethod("series").invoke(tree);
        double[] actSeries = (double[]) cls.getMethod("series").invoke(direct);
        assertEquals(expSeries.length, actSeries.length);
        for (int i = 0; i < expSeries.length; i++) {
            assertEquals(Double.doubleToRawLongBits(expSeries[i]), Double.doubleToRawLongBits(actSeries[i]),
                    "series[" + i + "]");
        }
    }
}
