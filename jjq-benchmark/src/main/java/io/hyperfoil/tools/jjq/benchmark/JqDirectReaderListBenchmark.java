package io.hyperfoil.tools.jjq.benchmark;

import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import io.hyperfoil.tools.jjq.mapper.BindingSchema;
import io.hyperfoil.tools.jjq.mapper.DirectReader;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.quarkus.deployment.JjqProcessor;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.quarkus.gizmo2.ClassOutput;

/**
 * Top-level {@code List<T>} direct-reader benchmark (issue #7 scope):
 * batch request bodies — the REST shape a 100-item ingestion POST pays —
 * decoded element-by-element through the generated list reader versus
 * the strict-parse-and-bind tree path.
 *
 * <p>Self-generating like the POJO benchmark: the tree rows are
 * unchanged code in every build, so the direct-vs-tree comparison
 * within this benchmark is the gate; the record/POJO benchmarks cover
 * cross-build single-element regressions from the readAt addition.</p>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 4, time = 1)
@Fork(value = 3, jvmArgs = {"-Xmx2g", "-Xms2g"})
@State(Scope.Benchmark)
public class JqDirectReaderListBenchmark {

    @JqMapped
    public record Flat5(String name, int age, long score, boolean active, Integer optAge) {}

    @JqMapped
    public record Flat20(String s00, int i01, long l02, boolean b03, Integer e04,
            String s05, int i06, long l07, boolean b08, Long e09,
            String s10, int i11, long l12, boolean b13, Boolean e14,
            String s15, int i16, long l17, boolean b18, String s19) {}

    /** Which fixture the current iteration decodes. */
    @Param({"flat5", "flat20"})
    public String fixture;

    /** Number of array elements in the document. */
    @Param({"1", "10", "100"})
    public int elements;

    /** ordered: canonical fields; unknown: one element carries an unknown key (fallback). */
    @Param({"ordered", "reordered", "unknown"})
    public String shape;

    private byte[] document;
    private Class<?> elementType;
    private java.lang.reflect.Type listType;
    private DirectReader<?> listReader;
    private JqMapper treeMapper;
    private JqMapper dispatchMapper;

    private String element(int idx) {
        if (fixture.equals("flat5")) {
            String ordered = String.format(
                    "{\"name\":\"u%03d\",\"age\":%d,\"score\":%d,\"active\":%b,\"optAge\":%d}",
                    idx, idx % 80, idx * 100L, idx % 2 == 0, idx);
            return switch (shape) {
                case "ordered" -> ordered;
                case "reordered" -> String.format(
                        "{\"optAge\":%d,\"active\":%b,\"score\":%d,\"age\":%d,\"name\":\"u%03d\"}",
                        idx, idx % 2 == 0, idx * 100L, idx % 80, idx);
                default -> ordered.replaceFirst("\\{", "{\"zz\":1,");
            };
        }
        String ordered = String.format(
                "{\"s00\":\"u%03d\",\"i01\":%d,\"l02\":%d,\"b03\":%b,\"e04\":%d,"
                        + "\"s05\":\"e\",\"i06\":6,\"l07\":7,\"b08\":false,\"e09\":9,"
                        + "\"s10\":\"j\",\"i11\":11,\"l12\":12,\"b13\":true,\"e14\":null,"
                        + "\"s15\":\"o\",\"i16\":16,\"l17\":17,\"b18\":false,\"s19\":\"s\"}",
                idx, idx % 900, idx * 10L, idx % 2 == 0, idx % 50);
        return switch (shape) {
            case "ordered" -> ordered;
            case "reordered" -> String.format(
                    "{\"s19\":\"s\",\"b18\":false,\"l17\":17,\"i16\":16,\"s15\":\"o\",\"e14\":null,"
                            + "\"b13\":true,\"l12\":12,\"i11\":11,\"s10\":\"j\",\"e09\":9,\"b08\":false,"
                            + "\"l07\":7,\"i06\":6,\"s05\":\"e\",\"e04\":%d,\"b03\":%b,\"l02\":%d,"
                            + "\"i01\":%d,\"s00\":\"u%03d\"}",
                    idx % 50, idx % 2 == 0, idx * 10L, idx % 900, idx);
            default -> ordered.replaceFirst("\\{", "{\"zz\":1,");
        };
    }

    @Setup
    public void setup() throws Throwable {
        StringBuilder sb = new StringBuilder(elements * 160);
        sb.append('[');
        for (int i = 0; i < elements; i++) {
            if (i > 0) sb.append(',');
            sb.append(element(i));
        }
        sb.append(']');
        document = sb.toString().getBytes(StandardCharsets.UTF_8);

        elementType = fixture.equals("flat5") ? Flat5.class : Flat20.class;
        listType = listTypeOf(elementType);

        treeMapper = JqMapper.create();
        treeMapper.fromJqValue(JqValues.parseStrict(document), listType); // warm mapping

        BindingSchema schema = treeMapper.bindingSchemaFor(elementType);
        if (!schema.eligibleForDirectReader()) {
            throw new IllegalStateException("fixture lost eligibility");
        }
        Map<String, byte[]> classes = new LinkedHashMap<>();
        ClassOutput output = classes::put;
        JjqProcessor.generateDirectReader(output, elementType, schema);
        String elementBinary = JjqProcessor.directReaderClassNameFor(elementType.getName());
        JjqProcessor.generateDirectListReader(output, elementType, elementBinary);
        // The list reader references the element reader: define in order.
        Class<?> elementClass = null;
        Class<?> listClass = null;
        for (Map.Entry<String, byte[]> e : classes.entrySet()) {
            Class<?> defined = MethodHandles.privateLookupIn(
                    JqDirectReaderListBenchmark.class, MethodHandles.lookup())
                    .defineClass(e.getValue());
            if (e.getKey().equals(elementBinary)) elementClass = defined;
            else listClass = defined;
        }
        listReader = (DirectReader<?>) listClass.getDeclaredConstructor().newInstance();
        if (!listReader.type().equals(List.class)) {
            throw new IllegalStateException("list reader serves " + listReader.type());
        }
        // The dispatch mapper registers the list reader keyed by element.
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        io.hyperfoil.tools.jjq.mapper.JqMapper.Builder builder = JqMapper.builder()
                .registerDirectListReader(elementType, listReader);
        dispatchMapper = builder.build();

        // Route pinning: canonical shapes complete through the reader
        // (unknown falls back), and the value equals the tree's.
        Object direct;
        try {
            direct = listReader.read(document, dispatchMapper);
        } catch (io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException e) {
            if (!shape.equals("unknown")) throw new IllegalStateException(
                    "shape " + shape + " fell back");
            direct = null;
        }
        if (!shape.equals("unknown")) {
            Object tree = treeMapper.fromJqValue(JqValues.parseStrict(document), listType);
            assertEqualsLists(direct, tree);
        }
    }

    private static void assertEqualsLists(Object a, Object b) {
        List<?> la = (List<?>) a;
        List<?> lb = (List<?>) b;
        if (la.size() != lb.size() || !la.equals(lb)) {
            throw new IllegalStateException("direct/tree mismatch: " + la.size() + " vs " + lb.size());
        }
    }

    private static java.lang.reflect.Type listTypeOf(Class<?> element) throws Exception {
        for (java.lang.reflect.Field f : JqDirectReaderListBenchmark.class.getDeclaredFields()) {
            if (f.getGenericType() instanceof java.lang.reflect.ParameterizedType pt
                    && pt.getActualTypeArguments()[0] == element) {
                return null; // no static holder for these fixtures
            }
        }
        // Build a token for List<element>.
        return new java.lang.reflect.ParameterizedType() {
            @Override
            public java.lang.reflect.Type[] getActualTypeArguments() { return new java.lang.reflect.Type[]{element}; }
            @Override
            public java.lang.reflect.Type getRawType() { return List.class; }
            @Override
            public java.lang.reflect.Type getOwnerType() { return null; }
        };
    }

    /** The tree path: strict parse of the whole document, then bind. */
    @Benchmark
    @SuppressWarnings({"unchecked", "rawtypes"})
    public Object baselineParseMap() {
        return treeMapper.fromJqValue(JqValues.parseStrict(document), listType);
    }

    /** Control: strict parse alone, for decomposing parse vs bind cost. */
    @Benchmark
    public JqValue baselineParseOnly() {
        return JqValues.parseStrict(document);
    }

    /** Candidate: generated list reader, element-by-element, no tree. */
    @Benchmark
    public Object directListRead() {
        return listReader.read(document, dispatchMapper);
    }

    /** REST path: dispatch through the Type entry (reader + fallback). */
    @Benchmark
    @SuppressWarnings({"unchecked", "rawtypes"})
    public Object strictTypeDispatch() {
        return dispatchMapper.fromJsonStrict(document, listType);
    }
}
