package io.hyperfoil.tools.jjq.benchmark;

import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import io.hyperfoil.tools.jjq.value.JqValues;

/**
 * Collection-field benchmark for direct readers (issue #7 remaining
 * scope): List-typed fields with nested-record or scalar elements — the
 * {@code {"items":[{...},{...}]}} REST shape — decoded element-by-element
 * through the generated reader versus the strict-parse-and-bind tree
 * path.
 *
 * <p>Self-generating like the feature/list benchmarks: the tree rows are
 * unchanged code in every build, so the direct-versus-tree comparison
 * within this benchmark is the gate; the record/POJO/feature benchmarks
 * cover cross-build regressions from the shared emission changes.</p>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 4, time = 1)
@Fork(value = 3, jvmArgs = {"-Xmx2g", "-Xms2g"})
@State(Scope.Benchmark)
public class JqDirectReaderCollectionFieldBenchmark {

    @JqMapped
    public record Item(String id, int quantity, boolean active) {}

    @JqMapped
    public record NestedListDoc(String name, List<Item> items, boolean active) {}

    @JqMapped
    public record ScalarListDoc(String name, List<Integer> counts, List<String> tags,
                                boolean active) {}

    /** Which fixture the current iteration decodes. */
    @Param({"nestedList", "scalarList"})
    public String fixture;

    /** Number of elements in the collection field. */
    @Param({"1", "10", "100"})
    public int elements;

    /** ordered: canonical keys; reordered: shuffled outer keys; unknown: fallback. */
    @Param({"ordered", "reordered", "unknown"})
    public String shape;

    private byte[] document;
    private Class<?> docType;
    private DirectReader<?> reader;
    private JqMapper treeMapper;

    private String doc() {
        StringBuilder inner = new StringBuilder();
        for (int i = 0; i < elements; i++) {
            if (i > 0) inner.append(',');
            if (fixture.equals("nestedList")) {
                inner.append(String.format("{\"id\":\"i%03d\",\"quantity\":%d,\"active\":%b}",
                        i, i % 90, i % 2 == 0));
            } else {
                inner.append(String.format("%d", i % 900));
            }
        }
        String base = fixture.equals("nestedList")
                ? "{\"name\":\"order\",\"items\":[" + inner + "],\"active\":true}"
                : "{\"name\":\"order\",\"counts\":[" + inner + "],"
                        + "\"tags\":[\"a\",\"b\",\"c\"],\"active\":true}";
        return switch (shape) {
            case "ordered" -> base;
            case "reordered" -> fixture.equals("nestedList")
                    ? "{\"active\":true,\"items\":[" + inner + "],\"name\":\"order\"}"
                    : "{\"tags\":[\"a\",\"b\",\"c\"],\"active\":true,\"counts\":[" + inner
                            + "],\"name\":\"order\"}";
            // One unknown key: the reader falls back (the tree's unknown-key
            // policy then applies — ignore under the default config).
            default -> base.replaceFirst("\\{", "{\"zz\":1,");
        };
    }

    @Setup
    public void setup() throws Throwable {
        document = doc().getBytes(StandardCharsets.UTF_8);
        docType = fixture.equals("nestedList") ? NestedListDoc.class : ScalarListDoc.class;
        treeMapper = JqMapper.create();
        Object tree = treeMapper.fromJqValue(JqValues.parseStrict(document), docType);

        BindingSchema schema = treeMapper.bindingSchemaFor(docType);
        if (!schema.eligibleForDirectReader()) {
            throw new IllegalStateException("fixture lost eligibility: "
                    + schema.ineligibilityReasons());
        }
        Map<String, byte[]> classes = new LinkedHashMap<>();
        if (docType == NestedListDoc.class) {
            // Element helper first: the parent reader instantiates it.
            JjqProcessor.generateDirectReader((name, data) -> classes.put(name, data),
                    Item.class, treeMapper.bindingSchemaFor(Item.class));
        }
        JjqProcessor.generateDirectReader((name, data) -> classes.put(name, data),
                docType, schema);
        String docBinary = JjqProcessor.directReaderClassNameFor(docType.getName());
        Class<?> readerClass = null;
        MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(
                JqDirectReaderCollectionFieldBenchmark.class, MethodHandles.lookup());
        for (Map.Entry<String, byte[]> e : classes.entrySet()) {
            Class<?> defined = lookup.defineClass(e.getValue());
            if (defined.getName().equals(docBinary)) {
                readerClass = defined;
            }
        }
        reader = (DirectReader<?>) readerClass.getDeclaredConstructor().newInstance();

        // Route pinning: canonical and reordered shapes complete through the
        // reader and equal the tree's value; unknown falls back.
        Object direct;
        try {
            direct = reader.read(document, treeMapper);
        } catch (io.hyperfoil.tools.jjq.mapper.DirectReadFallbackException e) {
            if (!shape.equals("unknown")) {
                throw new IllegalStateException("shape " + shape + " fell back");
            }
            direct = null;
        }
        if (!shape.equals("unknown") && !direct.equals(tree)) {
            throw new IllegalStateException("direct/tree mismatch: " + direct + " vs " + tree);
        }
    }

    /** The tree path: strict parse of the whole document, then bind. */
    @Benchmark
    public Object baselineParseMap() {
        return treeMapper.fromJqValue(JqValues.parseStrict(document), docType);
    }

    /** Candidate: generated reader decoding the collection field inline. */
    @Benchmark
    public Object directRead() {
        return reader.read(document, treeMapper);
    }
}
