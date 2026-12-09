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

    /** Issue #277: a 24-constant wire-named enum, past the equals-chain scale. */
    public enum BigWireStatus {
        @JqName("st-open") S00, @JqName("st-pending") S01, @JqName("st-held") S02,
        @JqName("st-billed") S03, @JqName("st-paid") S04, @JqName("st-void") S05,
        @JqName("st-refund") S06, @JqName("st-review") S07, @JqName("st-armed") S08,
        @JqName("st-blocked") S09, @JqName("st-trial") S10, @JqName("st-expired") S11,
        @JqName("st-grace") S12, @JqName("st-paused") S13, @JqName("st-frozen") S14,
        @JqName("st-merged") S15, @JqName("st-split") S16, @JqName("st-clone") S17,
        @JqName("st-archived") S18, @JqName("st-deleted") S19, @JqName("st-shadow") S20,
        @JqName("st-legacy") S21, @JqName("st-beta") S22, @JqName("st-alpha") S23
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

    @JqMapped
    public record BigWireEnumDoc(String name, BigWireStatus status, List<BigWireStatus> trail) {}

    @JqMapped
    public record ExtendedDoc(java.util.UUID id, java.math.BigDecimal amount,
                              java.time.Instant createdAt, java.time.LocalDate day,
                              int[] buckets, Map<String, String> labels,
                              Map<String, Integer> counts) {}

    /** Issue #278: map-dominated row — one String-valued map, 16 entries. */
    @JqMapped
    public record MapHeavyDoc(Map<String, String> fields) {}

    @JqMapped
    public record MapNestedDoc(String name, Map<String, Inner> items) {}

    /** Which fixture the current iteration decodes. */
    @Param({"enum", "alias", "nested", "optional", "wireEnum", "wireEnumBig", "extended",
            "mapNested", "mapHeavy"})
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
            case "wireEnumBig" -> "{\"name\":\"u042\",\"status\":\"st-expired\","
                    + "\"trail\":[\"st-alpha\",\"st-open\",\"st-grace\",\"st-void\","
                    + "\"st-archived\",\"st-pending\",\"st-frozen\",\"st-paid\"]}";
            case "extended" -> "{\"id\":\"550e8400-e29b-41d4-a716-446655440000\","
                    + "\"amount\":12345.67,\"createdAt\":\"2026-12-03T18:30:00Z\","
                    + "\"day\":\"2026-12-03\",\"buckets\":[1,2,3,4,5],"
                    + "\"labels\":{\"env\":\"prod\",\"region\":\"eu-west\"},"
                    + "\"counts\":{\"a\":1,\"b\":22,\"c\":333,\"d\":4444}}";
            case "mapNested" -> "{\"name\":\"u042\",\"items\":{"
                    + "\"k1\":{\"a\":\"x\",\"b\":1},\"k2\":{\"a\":\"y\",\"b\":2},"
                    + "\"k3\":{\"a\":\"z\",\"b\":3}}}";
            case "mapHeavy" -> "{\"fields\":{"
                    + "\"f00\":\"v00\",\"f01\":\"v01\",\"f02\":\"v02\",\"f03\":\"v03\","
                    + "\"f04\":\"v04\",\"f05\":\"v05\",\"f06\":\"v06\",\"f07\":\"v07\","
                    + "\"f08\":\"v08\",\"f09\":\"v09\",\"f10\":\"v10\",\"f11\":\"v11\","
                    + "\"f12\":\"v12\",\"f13\":\"v13\",\"f14\":\"v14\",\"f15\":\"v15\"}}";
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
                case "wireEnumBig" -> "{\"trail\":[\"st-paid\",\"st-frozen\",\"st-pending\","
                        + "\"st-archived\",\"st-void\",\"st-grace\",\"st-open\",\"st-alpha\"],"
                        + "\"name\":\"u042\",\"status\":\"st-alpha\"}";
                case "extended" -> "{\"labels\":{\"region\":\"eu-west\",\"env\":\"prod\"},"
                        + "\"counts\":{\"d\":4444,\"c\":333,\"b\":22,\"a\":1},"
                        + "\"buckets\":[1,2,3,4,5],\"day\":\"2026-12-03\","
                        + "\"createdAt\":\"2026-12-03T18:30:00Z\",\"amount\":12345.67,"
                        + "\"id\":\"550e8400-e29b-41d4-a716-446655440000\"}";
                case "mapNested" -> "{\"items\":{\"k3\":{\"b\":3,\"a\":\"z\"},"
                        + "\"k2\":{\"b\":2,\"a\":\"y\"},\"k1\":{\"b\":1,\"a\":\"x\"}},\"name\":\"u042\"}";
                case "mapHeavy" -> "{\"fields\":{"
                        + "\"f15\":\"v15\",\"f14\":\"v14\",\"f13\":\"v13\",\"f12\":\"v12\","
                        + "\"f11\":\"v11\",\"f10\":\"v10\",\"f09\":\"v09\",\"f08\":\"v08\","
                        + "\"f07\":\"v07\",\"f06\":\"v06\",\"f05\":\"v05\",\"f04\":\"v04\","
                        + "\"f03\":\"v03\",\"f02\":\"v02\",\"f01\":\"v01\",\"f00\":\"v00\"}}";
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
            case "wireEnumBig" -> BigWireEnumDoc.class;
            case "extended" -> ExtendedDoc.class;
            case "mapNested" -> MapNestedDoc.class;
            case "mapHeavy" -> MapHeavyDoc.class;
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
        if (docType == MapNestedDoc.class) {
            JjqProcessor.generateDirectReader((name, data) -> classes.put(name, data),
                    Inner.class, treeMapper.bindingSchemaFor(Inner.class));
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
        if (!shape.equals("unknown") && !treeMapper.toJson(direct).equals(treeMapper.toJson(tree))) {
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
