package io.hyperfoil.tools.jjq.benchmark;

import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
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
import io.hyperfoil.tools.jjq.mapper.JqAlias;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqName;
import io.hyperfoil.tools.jjq.quarkus.deployment.JjqProcessor;
import io.hyperfoil.tools.jjq.value.JqValues;

/**
 * Feature-extension benchmark for direct readers (issue #7 remaining
 * scope): plain-enum fields, aliased fields and nested eligible types —
 * the three eligibility classes this change adds — decoded through their
 * generated readers versus the strict-parse-and-bind tree path.
 *
 * <p>Self-generating like the POJO/list benchmarks: the tree rows are
 * unchanged code in every build, so the direct-versus-tree comparison
 * within this benchmark is the gate; the record/POJO benchmarks cover
 * cross-build single-element regressions from the shared emission
 * changes.</p>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 4, time = 1)
@Fork(value = 3, jvmArgs = {"-Xmx2g", "-Xms2g"})
@State(Scope.Benchmark)
public class JqDirectReaderFeatureBenchmark {

    public enum Status { ACTIVE, INACTIVE, PENDING }

    public enum Tier { BASIC, PRO, ENTERPRISE }

    public enum WireStatus {
        @JqName("active-status") ACTIVE,
        @JqName("idle-status") IDLE
    }

    @JqMapped
    public record EnumDoc(String name, Status status, Tier tier, int qty) {}

    @JqMapped
    public record AliasDoc(@JqAlias({"full_name", "fn"}) String name,
                           @JqAlias("yrs") int age, long score, boolean active) {}

    @JqMapped
    public record Inner(String a, int b) {}

    @JqMapped
    public record Inner2(String c, long d) {}

    @JqMapped
    public record NestedDoc(String name, Inner inner, Inner2 other, boolean active) {}

    @JqMapped
    public record InnerOpt(String a, int b) {}

    @JqMapped
    public record OptionalDoc(String name, Optional<InnerOpt> inner, Optional<Integer> age) {}

    @JqMapped
    public record WireEnumDoc(String name, WireStatus status, List<WireStatus> history) {}

    /** Which fixture the current iteration decodes. */
    @Param({"enum", "alias", "nested", "optional", "wireEnum"})
    public String fixture;

    /** ordered: canonical keys; reordered: shuffled; unknown: one unknown key (fallback). */
    @Param({"ordered", "reordered", "unknown"})
    public String shape;

    private byte[] document;
    private Class<?> docType;
    private DirectReader<?> reader;
    private JqMapper treeMapper;

    private String doc() {
        String base = switch (fixture) {
            case "enum" -> "{\"name\":\"u042\",\"status\":\"ACTIVE\",\"tier\":\"PRO\",\"qty\":17}";
            case "alias" -> "{\"name\":\"u042\",\"age\":41,\"score\":4100,\"active\":true}";
            case "optional" -> "{\"name\":\"u042\",\"inner\":{\"a\":\"x\",\"b\":7},\"age\":41}";
            case "wireEnum" -> "{\"name\":\"u042\",\"status\":\"active-status\","
                    + "\"history\":[\"idle-status\",\"active-status\"]}";
            default -> "{\"name\":\"u042\",\"inner\":{\"a\":\"x\",\"b\":7},"
                    + "\"other\":{\"c\":\"y\",\"d\":91},\"active\":true}";
        };
        return switch (shape) {
            case "ordered" -> base;
            case "reordered" -> switch (fixture) {
                case "enum" -> "{\"qty\":17,\"tier\":\"PRO\",\"status\":\"ACTIVE\",\"name\":\"u042\"}";
                case "alias" -> "{\"active\":true,\"score\":4100,\"yrs\":41,\"full_name\":\"u042\"}";
                case "optional" -> "{\"age\":41,\"inner\":{\"b\":7,\"a\":\"x\"},\"name\":\"u042\"}";
                case "wireEnum" -> "{\"history\":[\"active-status\",\"idle-status\"],"
                        + "\"name\":\"u042\",\"status\":\"idle-status\"}";
                default -> "{\"active\":true,\"other\":{\"d\":91,\"c\":\"y\"},"
                        + "\"inner\":{\"b\":7,\"a\":\"x\"},\"name\":\"u042\"}";
            };
            // One unknown key: the reader falls back (the tree's unknown-key
            // policy then applies — ignore under the default config).
            default -> base.replaceFirst("\\{", "{\"zz\":1,");
        };
    }

    @Setup
    public void setup() throws Throwable {
        document = doc().getBytes(StandardCharsets.UTF_8);
        docType = switch (fixture) {
            case "enum" -> EnumDoc.class;
            case "alias" -> AliasDoc.class;
            case "optional" -> OptionalDoc.class;
            case "wireEnum" -> WireEnumDoc.class;
            default -> NestedDoc.class;
        };
        treeMapper = JqMapper.create();
        // Warm the mapping and pin the tree's own outcome for the document.
        Object tree = treeMapper.fromJqValue(JqValues.parseStrict(document), docType);

        BindingSchema schema = treeMapper.bindingSchemaFor(docType);
        if (!schema.eligibleForDirectReader()) {
            throw new IllegalStateException("fixture lost eligibility: "
                    + schema.ineligibilityReasons());
        }
        // Self-generating: nested helpers first (the parent reader
        // instantiates them in its constructor), then the document reader.
        Map<String, byte[]> classes = new LinkedHashMap<>();
        if (docType == NestedDoc.class) {
            for (Class<?> helper : List.of(Inner.class, Inner2.class)) {
                JjqProcessor.generateDirectReader((name, data) -> classes.put(name, data),
                        helper, treeMapper.bindingSchemaFor(helper));
            }
        }
        if (docType == OptionalDoc.class) {
            JjqProcessor.generateDirectReader((name, data) -> classes.put(name, data),
                    InnerOpt.class, treeMapper.bindingSchemaFor(InnerOpt.class));
        }
        JjqProcessor.generateDirectReader((name, data) -> classes.put(name, data),
                docType, schema);
        String docBinary = JjqProcessor.directReaderClassNameFor(docType.getName());
        Class<?> readerClass = null;
        MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(
                JqDirectReaderFeatureBenchmark.class, MethodHandles.lookup());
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

    /** Candidate: generated reader for the feature fixture, no tree. */
    @Benchmark
    public Object directRead() {
        return reader.read(document, treeMapper);
    }
}
