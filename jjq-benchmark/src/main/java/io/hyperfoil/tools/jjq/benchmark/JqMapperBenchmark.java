package io.hyperfoil.tools.jjq.benchmark;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.openjdk.jmh.annotations.*;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Compares jjq-mapper vs Jackson ObjectMapper for record data binding.
 *
 * <p>Tests three scenarios:</p>
 * <ul>
 *   <li><b>Simple record</b> — 5 scalar fields</li>
 *   <li><b>Nested record</b> — record with a sub-record</li>
 *   <li><b>Record with list</b> — record containing a List of records</li>
 * </ul>
 *
 * <p>Each scenario measures deserialization (JSON string → record) and
 * serialization (record → JSON string). For jjq-mapper, also measures
 * the pre-parsed path (JqValue → record) which is the h5m use case.</p>
 *
 * <h3>Running</h3>
 * <pre>
 * mvn package -pl jjq-core,jjq-jackson,jjq-fastjson2,jjq-mapper,jjq-benchmark -DskipTests -Pbenchmark
 * java -jar jjq-benchmark/target/jjq-benchmark-*.jar JqMapperBenchmark
 *
 * # With allocation profiling
 * java -jar jjq-benchmark/target/jjq-benchmark-*.jar JqMapperBenchmark -prof gc
 * </pre>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 3, jvmArgs = {"-Xmx2g", "-Xms2g"})
@State(Scope.Benchmark)
public class JqMapperBenchmark {

    // ========================================================================
    //  Record types used in benchmarks
    // ========================================================================

    public record SimpleRecord(String name, int age, double score, boolean active, String email) {}

    public record Address(String city, String zip, String country) {}
    public record PersonRecord(String name, int age, Address address) {}

    public record Item(String name, double price, int quantity) {}
    public record OrderRecord(String id, String customer, List<Item> items) {}

    /**
     * Large-integer fixture (reflection twin of
     * {@link BenchmarkRecords.GenIdsRecord}): values outside the
     * {@code JqNumber} [-128, 1023] value cache.
     */
    public record IdsRecord(long id, long timestamp, int count, String tag) {}

    /**
     * Generic-container fixture (reflection twin of
     * {@link BenchmarkRecords.GenGenericRecord}).
     */
    public record GenericRecord(java.util.Map<String, Long> counts,
            java.util.Optional<Long> opt, java.util.List<String> tags) {}

    /** Collection-kind fixture (reflection twin of {@link BenchmarkRecords.GenCollectionsRecord}). */
    public record CollectionsRecord(java.util.List<String> tags,
            java.util.List<Long> numbers, java.util.Map<String, Long> counts,
            java.util.Optional<String> nickname) {}

    // ========================================================================
    //  Benchmark state
    // ========================================================================

    // JSON strings
    private String simpleJson;
    private String nestedJson;
    private String listJson;

    // JSON byte arrays (for jjq byte parser)
    private byte[] simpleJsonBytes;
    private byte[] nestedJsonBytes;
    private byte[] listJsonBytes;

    // Large-integer fixtures (values outside the JqNumber value cache)
    private String idsJson;
    private byte[] idsJsonBytes;
    /** Padding prefix/suffix around idsJsonBytes for slice benchmarks (#270). */
    private static final int PAD = 64;
    private byte[] paddedIdsBytes;
    private byte[] idsReorderedJsonBytes;
    private JqValue idsJqValue;

    // Generic-container fixtures (Map / Optional / List fields)
    private String genericJson;
    private byte[] genericJsonBytes;
    private JqValue genericJqValue;

    // Collection serialization fixtures (list-of-records, scalar lists, map, optional)
    private BenchmarkRecords.GenOrderRecord genOrderRecord;
    private BenchmarkRecords.GenCollectionsRecord genCollectionsRecord;
    private CollectionsRecord collectionsRecord;
    private BenchmarkRecords.GenEnumsRecord genEnumsRecord;
    private BenchmarkRecords.EnumsRecord enumsRecord;
    private BenchmarkRecords.GenDrawing genDrawing;
    private BenchmarkRecords.Drawing drawing;
    /** REST-list fixture (issue #220/#221): 100 heroes-shaped elements. */
    private List<BenchmarkRecords.GenHero> heroList;
    /**
     * The real rest-heroes payload: the 100 heroes seeded by
     * quarkus-super-heroes (deploy/db-init/initialize-tables.sql), ~81 KB
     * of JSON per response, powers averaging ~600 chars.
     */
    private List<BenchmarkRecords.GenHero> heroListReal;
    private String collectionsJson;
    private byte[] collectionsJsonBytes;

    // REST request-read fixtures (buffered InputStream, the Vertx shape)
    private io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyReader restReader;

    /**
     * Buffered stream whose {@code read(byte[],int,int)} stays out of
     * inline budgets, so the JDK {@code readAllBytes} scratch cannot be
     * escape-analyzed — the allocation shape of real request streams
     * (VertxInputStream), which ByteArrayInputStream hides.
     */
    static final class OpaqueReadStream extends java.io.InputStream {
        private final java.io.InputStream in;
        OpaqueReadStream(java.io.InputStream in) { this.in = in; }

        @Override
        public int read() throws java.io.IOException {
            return in.read();
        }

        @Override
        public int read(byte[] b, int off, int len) throws java.io.IOException {
            int s = 0;
            for (int i = 0; i < 64; i++) {
                s += (b.hashCode() >>> i) ^ off ^ len ^ (in.hashCode() >>> 1);
            }
            if (s == Integer.MIN_VALUE) throw new java.io.IOException("unreachable");
            return in.read(b, off, len);
        }

        @Override
        public int available() throws java.io.IOException {
            return in.available();
        }
    }

    // Pre-parsed JqValue (for jjq pre-parsed path)
    private JqValue simpleJqValue;
    private JqValue nestedJqValue;
    private JqValue listJqValue;

    // Pre-parsed Jackson JsonNode (for Jackson pre-parsed path)
    private JsonNode simpleJsonNode;
    private JsonNode nestedJsonNode;
    private JsonNode listJsonNode;

    // Record instances (for serialization benchmarks)
    private SimpleRecord simpleRecord;
    private PersonRecord personRecord;
    private OrderRecord orderRecord;

    // Mappers (created once, reused)
    private JqMapper jqMapper;
    private ObjectMapper jacksonMapper;

    @Setup
    public void setup() throws IOException {
        jqMapper = JqMapper.create();
        jacksonMapper = new ObjectMapper();

        // Fail loudly when codegen output is absent (stale build trap).
        assertGeneratedMappingsPresent();

        // Simple record JSON
        simpleJson = "{\"name\":\"Alice\",\"age\":30,\"score\":98.5,\"active\":true,\"email\":\"alice@example.com\"}";
        simpleJsonBytes = simpleJson.getBytes();

        // Nested record JSON
        nestedJson = "{\"name\":\"Alice\",\"age\":30,\"address\":{\"city\":\"New York\",\"zip\":\"10001\",\"country\":\"US\"}}";
        nestedJsonBytes = nestedJson.getBytes();

        // Record with list JSON (3 items)
        listJson = """
                {"id":"order-42","customer":"Alice","items":[
                    {"name":"Widget","price":9.99,"quantity":3},
                    {"name":"Gadget","price":24.99,"quantity":1},
                    {"name":"Doohickey","price":4.50,"quantity":10}
                ]}""";
        listJsonBytes = listJson.getBytes();

        // Large integers: every value outside [-128, 1023], so a fresh
        // parse yields long-backed numbers whose first integral
        // conversion would allocate (BigDecimal path) without a
        // long-backed fast path.
        idsJson = "{\"id\":1732627200000123,\"timestamp\":9223372036854775,"
                + "\"count\":2000000000,\"tag\":\"ann\"}";
        idsJsonBytes = idsJson.getBytes();
        paddedIdsBytes = new byte[idsJsonBytes.length + 2 * PAD];
        java.util.Arrays.fill(paddedIdsBytes, (byte) 'x');
        System.arraycopy(idsJsonBytes, 0, paddedIdsBytes, PAD, idsJsonBytes.length);
        // Same document with reversed key order: the positional fast
        // path fails on the first key, forcing the generated slow path.
        idsReorderedJsonBytes = ("{\"tag\":\"ann\",\"count\":2000000000,"
                + "\"timestamp\":9223372036854775,\"id\":1732627200000123}").getBytes();
        idsJqValue = JqValues.parse(idsJsonBytes);

        genericJson = "{\"counts\":{\"a\":1732627200000123,\"b\":42},"
                + "\"opt\":2000000000,\"tags\":[\"x\",\"y\",\"z\"]}";
        genericJsonBytes = genericJson.getBytes();
        genericJqValue = JqValues.parse(genericJsonBytes);

        // Collection fixtures: the generated serializers route these through
        // the tree fallback today (TypeConverter.toJqValue per field).
        genOrderRecord = new BenchmarkRecords.GenOrderRecord("order-42", "Alice", List.of(
                new BenchmarkRecords.Item("Widget", 9.99, 3),
                new BenchmarkRecords.Item("Gadget", 24.99, 1),
                new BenchmarkRecords.Item("Doohickey", 4.50, 10)));
        genCollectionsRecord = new BenchmarkRecords.GenCollectionsRecord(
                List.of("alpha", "beta", "gamma"),
                java.util.List.of(1732627200000123L, 42L),
                java.util.Map.of("a", 1732627200000123L, "b", 42L),
                java.util.Optional.of("ann"));
        genEnumsRecord = new BenchmarkRecords.GenEnumsRecord("ann",
                BenchmarkRecords.GenColor.RED,
                BenchmarkRecords.GenTier.PRO,
                List.of(BenchmarkRecords.GenColor.RED, BenchmarkRecords.GenColor.GREEN),
                List.of(BenchmarkRecords.GenTier.BASIC, BenchmarkRecords.GenTier.PRO));
        enumsRecord = new BenchmarkRecords.EnumsRecord("ann",
                BenchmarkRecords.GenColor.RED,
                BenchmarkRecords.GenTier.PRO,
                List.of(BenchmarkRecords.GenColor.RED, BenchmarkRecords.GenColor.GREEN),
                List.of(BenchmarkRecords.GenTier.BASIC, BenchmarkRecords.GenTier.PRO));
        genDrawing = new BenchmarkRecords.GenDrawing("sketch", List.of(
                new BenchmarkRecords.GenCircle(1.5, "c"),
                new BenchmarkRecords.GenSquare(2.0, "s")));
        // REST-list fixture: the same shape and values the rest-heroes
        // benchmark serves (100 heroes, 4 NON_NULL fields + name/level
        // unconditional) so the A/B rows measure the deployed shape.
        heroList = new java.util.ArrayList<>(100);
        for (int i = 1; i <= 100; i++) {
            heroList.add(new BenchmarkRecords.GenHero(
                    (long) i,
                    "Hero " + i,
                    "Hero " + i + " alternative name",
                    (i % 20) + 1,
                    "https://example.com/hero-" + i + ".jpg",
                    "Power set " + i + " for benchmarking"));
        }
        heroListReal = loadRestHeroes();
        drawing = new BenchmarkRecords.Drawing("sketch", List.of(
                new BenchmarkRecords.Circle(1.5, "c"),
                new BenchmarkRecords.Square(2.0, "s")));
        collectionsRecord = new CollectionsRecord(
                List.of("alpha", "beta", "gamma"),
                java.util.List.of(1732627200000123L, 42L),
                java.util.Map.of("a", 1732627200000123L, "b", 42L),
                java.util.Optional.of("ann"));
        collectionsJson = "{\"tags\":[\"alpha\",\"beta\",\"gamma\"],"
                + "\"numbers\":[1732627200000123,42],"
                + "\"counts\":{\"a\":1732627200000123,\"b\":42},"
                + "\"nickname\":\"ann\"}";
        collectionsJsonBytes = collectionsJson.getBytes();

        // Pre-parse for the pre-parsed benchmarks
        simpleJqValue = JqValues.parse(simpleJsonBytes);
        nestedJqValue = JqValues.parse(nestedJsonBytes);
        listJqValue = JqValues.parse(listJsonBytes);

        simpleJsonNode = jacksonMapper.readTree(simpleJson);
        nestedJsonNode = jacksonMapper.readTree(nestedJson);
        listJsonNode = jacksonMapper.readTree(listJson);

        // Record instances for serialization
        simpleRecord = new SimpleRecord("Alice", 30, 98.5, true, "alice@example.com");
        personRecord = new PersonRecord("Alice", 30, new Address("New York", "10001", "US"));
        orderRecord = new OrderRecord("order-42", "Alice", List.of(
                new Item("Widget", 9.99, 3),
                new Item("Gadget", 24.99, 1),
                new Item("Doohickey", 4.50, 10)
        ));

        // Warmup the mapper caches (class introspection happens on first call)
        jqMapper.fromJqValue(simpleJqValue, SimpleRecord.class);
        jqMapper.fromJqValue(nestedJqValue, PersonRecord.class);
        jqMapper.fromJqValue(listJqValue, OrderRecord.class);
        jqMapper.fromJqValue(idsJqValue, IdsRecord.class);
        jqMapper.fromJqValue(idsJqValue, BenchmarkRecords.GenIdsRecord.class);
        jqMapper.fromJqValue(JqValues.parse(idsReorderedJsonBytes), BenchmarkRecords.GenIdsRecord.class);
        jqMapper.fromJqValue(genericJqValue, GenericRecord.class);
        jqMapper.fromJqValue(genericJqValue, BenchmarkRecords.GenGenericRecord.class);
        jqMapper.fromJqValue(JqValues.parse(collectionsJsonBytes), BenchmarkRecords.GenCollectionsRecord.class);
        jqMapper.fromJqValue(JqValues.parse(collectionsJsonBytes), CollectionsRecord.class);
        jqMapper.fromJqValue(listJqValue, BenchmarkRecords.GenOrderRecord.class);
        // Warm the serialization paths for the collection fixtures.
        jqMapper.toJson(genOrderRecord);
        jqMapper.toJsonBytes(genOrderRecord);
        jqMapper.toJson(genCollectionsRecord);
        jqMapper.toJsonBytes(genCollectionsRecord);
        jqMapper.toJson(collectionsRecord);
        restReader = new io.hyperfoil.tools.jjq.jakarta.JqMappedMessageBodyReader(jqMapper);
        restReader.readFrom((Class<Object>) (Class<?>) BenchmarkRecords.SimpleRecord.class,
                BenchmarkRecords.SimpleRecord.class,
                null, null, null, new java.io.ByteArrayInputStream(simpleJsonBytes));

        // Generated mapping record instances (for serialization benchmarks)
        genSimpleRecord = new BenchmarkRecords.SimpleRecord("Alice", 30, 98.5, true, "alice@example.com");
        genPersonRecord = new BenchmarkRecords.PersonRecord("Alice", 30,
                new BenchmarkRecords.Address("New York", "10001", "US"));

        // Warmup generated mapping caches
        jqMapper.fromJqValue(simpleJqValue, BenchmarkRecords.SimpleRecord.class);
        jqMapper.fromJqValue(nestedJqValue, BenchmarkRecords.PersonRecord.class);

        // POJO instances (for serialization benchmarks)
        simplePojo = new BenchmarkRecords.SimplePojo();
        simplePojo.setName("Alice");
        simplePojo.setAge(30);
        simplePojo.setScore(98.5);
        simplePojo.setActive(true);
        simplePojo.setEmail("alice@example.com");

        // Warmup POJO mapping cache
        jqMapper.fromJqValue(simpleJqValue, BenchmarkRecords.SimplePojo.class);

        // Nested POJO instances (nested values previously took the tree path)
        pojoPerson = new BenchmarkRecords.PojoPerson();
        pojoPerson.setName("Alice");
        pojoPerson.setAge(30);
        BenchmarkRecords.PojoAddress pojoAddress = new BenchmarkRecords.PojoAddress();
        pojoAddress.setCity("New York");
        pojoAddress.setZip("10001");
        pojoAddress.setCountry("US");
        pojoPerson.setAddress(pojoAddress);

        // Warmup nested POJO mapping cache
        jqMapper.toJsonBytes(pojoPerson);
    }

    /**
     * Loud precondition (#207 phase 0): every generated_* row must measure
     * the generated mapping, never the reflective fallback. Missing
     * {@code _JqMapping} classes (stale incremental build, processor off)
     * used to fail silently into reflection; now setup fails loudly.
     */
    private static void assertGeneratedMappingsPresent() {
        for (Class<?> c : new Class<?>[]{
                BenchmarkRecords.SimpleRecord.class, BenchmarkRecords.PersonRecord.class,
                BenchmarkRecords.Address.class, BenchmarkRecords.Item.class,
                BenchmarkRecords.OrderRecord.class, BenchmarkRecords.SimplePojo.class,
                BenchmarkRecords.PojoPerson.class, BenchmarkRecords.PojoAddress.class,
                BenchmarkRecords.GenIdsRecord.class, BenchmarkRecords.GenGenericRecord.class,
                BenchmarkRecords.GenOrderRecord.class, BenchmarkRecords.GenCollectionsRecord.class,
                BenchmarkRecords.GenEnumsRecord.class, BenchmarkRecords.GenDrawing.class,
                BenchmarkRecords.GenCircle.class, BenchmarkRecords.GenSquare.class}) {
            String generatedName = c.getName().replace('$', '_') + "_JqMapping";
            try {
                Class.forName(generatedName, true, c.getClassLoader());
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException(
                        "Missing generated mapping " + generatedName
                                + " — rebuild with the annotation processor", e);
            }
        }
    }

    // ========================================================================
    //  Deserialization: JSON String → Record
    // ========================================================================

    @Benchmark
    public SimpleRecord deser_simple_jjq_fromString() {
        return jqMapper.fromJson(simpleJson, SimpleRecord.class);
    }

    @Benchmark
    public SimpleRecord deser_simple_jackson_fromString() throws JacksonException {
        return jacksonMapper.readValue(simpleJson, SimpleRecord.class);
    }

    @Benchmark
    public PersonRecord deser_nested_jjq_fromString() {
        return jqMapper.fromJson(nestedJson, PersonRecord.class);
    }

    @Benchmark
    public PersonRecord deser_nested_jackson_fromString() throws JacksonException {
        return jacksonMapper.readValue(nestedJson, PersonRecord.class);
    }

    @Benchmark
    public OrderRecord deser_list_jjq_fromString() {
        return jqMapper.fromJson(listJson, OrderRecord.class);
    }

    @Benchmark
    public OrderRecord deser_list_jackson_fromString() throws JacksonException {
        return jacksonMapper.readValue(listJson, OrderRecord.class);
    }

    // ========================================================================
    //  Deserialization: JSON byte[] → Record
    // ========================================================================

    @Benchmark
    public SimpleRecord deser_simple_jjq_fromBytes() {
        return jqMapper.fromJson(simpleJsonBytes, SimpleRecord.class);
    }

    @Benchmark
    public SimpleRecord deser_simple_jackson_fromBytes() throws IOException {
        return jacksonMapper.readValue(simpleJsonBytes, SimpleRecord.class);
    }

    @Benchmark
    public PersonRecord deser_nested_jjq_fromBytes() {
        return jqMapper.fromJson(nestedJsonBytes, PersonRecord.class);
    }

    @Benchmark
    public PersonRecord deser_nested_jackson_fromBytes() throws IOException {
        return jacksonMapper.readValue(nestedJsonBytes, PersonRecord.class);
    }

    @Benchmark
    public OrderRecord deser_list_jjq_fromBytes() {
        return jqMapper.fromJson(listJsonBytes, OrderRecord.class);
    }

    @Benchmark
    public OrderRecord deser_list_jackson_fromBytes() throws IOException {
        return jacksonMapper.readValue(listJsonBytes, OrderRecord.class);
    }

    // ========================================================================
    //  Deserialization: Pre-parsed → Record (jjq's sweet spot)
    // ========================================================================

    @Benchmark
    public SimpleRecord deser_simple_jjq_preParsed() {
        return jqMapper.fromJqValue(simpleJqValue, SimpleRecord.class);
    }

    @Benchmark
    public SimpleRecord deser_simple_jackson_preParsed() throws JacksonException {
        return jacksonMapper.treeToValue(simpleJsonNode, SimpleRecord.class);
    }

    @Benchmark
    public PersonRecord deser_nested_jjq_preParsed() {
        return jqMapper.fromJqValue(nestedJqValue, PersonRecord.class);
    }

    @Benchmark
    public PersonRecord deser_nested_jackson_preParsed() throws JacksonException {
        return jacksonMapper.treeToValue(nestedJsonNode, PersonRecord.class);
    }

    @Benchmark
    public OrderRecord deser_list_jjq_preParsed() {
        return jqMapper.fromJqValue(listJqValue, OrderRecord.class);
    }

    @Benchmark
    public OrderRecord deser_list_jackson_preParsed() throws JacksonException {
        return jacksonMapper.treeToValue(listJsonNode, OrderRecord.class);
    }

    // ========================================================================
    //  Deserialization: large integers (values outside the JqNumber cache)
    // ========================================================================

    /** Fresh parse per op: every integral bind converts a new long-backed number. */
    @Benchmark
    public IdsRecord deser_ids_jjq_fromBytes() {
        return jqMapper.fromJson(idsJsonBytes, IdsRecord.class);
    }

    /** Control: steady state on a stable tree (cachedDecimal absorbs the cost). */
    @Benchmark
    public IdsRecord deser_ids_jjq_preParsed() {
        return jqMapper.fromJqValue(idsJqValue, IdsRecord.class);
    }

    /** Fresh parse per op through the generated mapping. */
    @Benchmark
    public BenchmarkRecords.GenIdsRecord deser_ids_jjq_generated_fromBytes() {
        return jqMapper.fromJson(idsJsonBytes, BenchmarkRecords.GenIdsRecord.class);
    }

    /**
     * Zero-copy slice decode (issue #270): the same generated-reader path
     * driven from a padded buffer via
     * {@code fromJsonStrict(bytes, offset, length, type)} — the shape the
     * Quarkus reader serves for heap-buffered Vert.x request bodies.
     */
    @Benchmark
    public BenchmarkRecords.GenIdsRecord deser_ids_jjq_generated_fromBytesSlice() {
        return jqMapper.fromJsonStrict(paddedIdsBytes, PAD, idsJsonBytes.length,
                BenchmarkRecords.GenIdsRecord.class);
    }

    /** Control: steady state on a stable tree through the generated mapping. */
    @Benchmark
    public BenchmarkRecords.GenIdsRecord deser_ids_jjq_generated_preParsed() {
        return jqMapper.fromJqValue(idsJqValue, BenchmarkRecords.GenIdsRecord.class);
    }

    /** Reordered keys defeat the positional fast path, measuring the generated slow path. */
    @Benchmark
    public BenchmarkRecords.GenIdsRecord deser_ids_jjq_generated_fromBytesReordered() {
        return jqMapper.fromJson(idsReorderedJsonBytes, BenchmarkRecords.GenIdsRecord.class);
    }

    // ========================================================================
    //  Deserialization: generic containers (Map / Optional / List fields)
    // ========================================================================

    /** Reflection path: per-element conversion through TypeConverter (control). */
    @Benchmark
    public GenericRecord deser_generic_jjq_fromBytes() {
        return jqMapper.fromJson(genericJsonBytes, GenericRecord.class);
    }

    /** Generated path: Map/Optional fields bind through per-call TypeToken capture today. */
    @Benchmark
    public BenchmarkRecords.GenGenericRecord deser_generic_jjq_generated_fromBytes() {
        return jqMapper.fromJson(genericJsonBytes, BenchmarkRecords.GenGenericRecord.class);
    }

    /** Generated path on a stable tree (TypeToken cost is per call, so this still pays it). */
    @Benchmark
    public BenchmarkRecords.GenGenericRecord deser_generic_jjq_generated_preParsed() {
        return jqMapper.fromJqValue(genericJqValue, BenchmarkRecords.GenGenericRecord.class);
    }

    // ========================================================================
    //  Serialization: collections (list of records, scalar lists, map, optional)
    // ========================================================================

    /** Generated: nested-record list (tree fallback today). */
    @Benchmark
    public String ser_order_jjq_generated() {
        return jqMapper.toJson(genOrderRecord);
    }

    @Benchmark
    public byte[] ser_order_jjq_generated_bytes() {
        return jqMapper.toJsonBytes(genOrderRecord);
    }

    /** Generated: scalar lists, map and optional (tree fallback today). */
    @Benchmark
    public String ser_collections_jjq_generated() {
        return jqMapper.toJson(genCollectionsRecord);
    }

    @Benchmark
    public byte[] ser_collections_jjq_generated_bytes() {
        return jqMapper.toJsonBytes(genCollectionsRecord);
    }

    /** Reflection control for the collections shape (unchanged code path). */
    @Benchmark
    public String ser_collections_jjq() {
        return jqMapper.toJson(collectionsRecord);
    }

    // ========================================================================
    //  Serialization: REST-list shape (issue #220 / #221)
    //  A 100-element homogeneous list of a heroes-shaped generated mapping:
    //  per-element control (the pre-#220 writer shape: one identity-scope
    //  entry and one mapping resolution per element) against the array
    //  fast path, both into the thread-local ByteOutput.
    // ========================================================================

    /** Control: per-element appendJsonBytes, the pre-#220 writer shape. */
    @Benchmark
    public byte[] ser_heroList_jjq_perElement() {
        ByteOutput out = JqValues.acquireByteBuffer();
        out.writeByte('[');
        boolean first = true;
        for (var hero : heroList) {
            if (!first) out.writeByte(',');
            first = false;
            jqMapper.appendJsonBytes(hero, out);
        }
        out.writeByte(']');
        return JqValues.releaseByteBuffer(out);
    }

    /** Issue #220: one scope + one mapping resolution for the whole list. */
    @Benchmark
    public byte[] ser_heroList_jjq_arrayFast() {
        ByteOutput out = JqValues.acquireByteBuffer();
        jqMapper.appendJsonArrayBytes(heroList, out);
        return JqValues.releaseByteBuffer(out);
    }

    /** The real rest-heroes GET /api/heroes payload (~81 KB) through the array fast path. */
    @Benchmark
    public byte[] ser_heroListReal_jjq_arrayFast() {
        ByteOutput out = JqValues.acquireByteBuffer();
        jqMapper.appendJsonArrayBytes(heroListReal, out);
        return JqValues.releaseByteBuffer(out);
    }

    /** Loads the 100 seeded rest-heroes rows (tab-separated, '#' comments). */
    static List<BenchmarkRecords.GenHero> loadRestHeroes() throws IOException {
        var in = JqMapperBenchmark.class.getResourceAsStream("/rest-heroes-100.tsv");
        if (in == null) {
            throw new IOException("rest-heroes-100.tsv not on the classpath");
        }
        var heroes = new java.util.ArrayList<BenchmarkRecords.GenHero>(100);
        try (var r = new java.io.BufferedReader(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8))) {
            for (String line; (line = r.readLine()) != null; ) {
                if (line.startsWith("#")) continue;
                String[] f = line.split("\t", -1);
                heroes.add(new BenchmarkRecords.GenHero(Long.parseLong(f[0]), f[1], f[2],
                        Integer.parseInt(f[3]), f[4], f[5]));
            }
        }
        return heroes;
    }

    /** Generated: baked enum wire names (plain + @JqName, fields + elements). */
    @Benchmark
    public String ser_enums_jjq_generated() {
        return jqMapper.toJson(genEnumsRecord);
    }

    @Benchmark
    public byte[] ser_enums_jjq_generated_bytes() {
        return jqMapper.toJsonBytes(genEnumsRecord);
    }

    /** Reflection control for the enum shape (runtime wire resolution). */
    @Benchmark
    public String ser_enums_jjq() {
        return jqMapper.toJson(enumsRecord);
    }

    /** Generated: polymorphic members streamed with the discriminator last. */
    @Benchmark
    public String ser_poly_jjq_generated() {
        return jqMapper.toJson(genDrawing);
    }

    @Benchmark
    public byte[] ser_poly_jjq_generated_bytes() {
        return jqMapper.toJsonBytes(genDrawing);
    }

    /** Reflection control for the poly shape (tree injection). */
    @Benchmark
    public String ser_poly_jjq() {
        return jqMapper.toJson(drawing);
    }

    /** Deser control (wave 2 changes serialization only). */
    @Benchmark
    public BenchmarkRecords.GenCollectionsRecord deser_collections_jjq_generated_fromBytes() {
        return jqMapper.fromJson(collectionsJsonBytes, BenchmarkRecords.GenCollectionsRecord.class);
    }

    /** Reflection twin: Map/List/Optional fields through the direct-read plan (#230). */
    @Benchmark
    public CollectionsRecord deser_collections_jjq_fromBytes() {
        return jqMapper.fromJson(collectionsJsonBytes, CollectionsRecord.class);
    }

    // ========================================================================
    //  REST request reads (buffered InputStream — the Vertx request shape)
    // ========================================================================

    /**
     * Request-body read through the JAX-RS reader with a fully-buffered
     * stream (content available upfront, as Vertx delivers it): measures
     * the body-reading strategy plus strict bind for a small request DTO.
     */
    @Benchmark
    public BenchmarkRecords.SimpleRecord rest_read_simple_fromStream() throws Exception {
        return (BenchmarkRecords.SimpleRecord) restReader.readFrom(
                (Class<Object>) (Class<?>) BenchmarkRecords.SimpleRecord.class,
                BenchmarkRecords.SimpleRecord.class,
                null, null, null, new java.io.ByteArrayInputStream(simpleJsonBytes));
    }

    /**
     * Same read through a stream whose read method cannot be inlined —
     * the real-request allocation shape: the JDK readAllBytes scratch
     * escapes instead of being escape-analyzed away.
     */
    @Benchmark
    public BenchmarkRecords.SimpleRecord rest_read_simple_opaqueStream() throws Exception {
        return (BenchmarkRecords.SimpleRecord) restReader.readFrom(
                (Class<Object>) (Class<?>) BenchmarkRecords.SimpleRecord.class,
                BenchmarkRecords.SimpleRecord.class,
                null, null, null, new OpaqueReadStream(new java.io.ByteArrayInputStream(simpleJsonBytes)));
    }

    // ========================================================================
    //  Serialization: Record → JSON String
    // ========================================================================

    @Benchmark
    public String ser_simple_jjq() {
        return jqMapper.toJson(simpleRecord);
    }

    @Benchmark
    public String ser_simple_jackson() throws JacksonException {
        return jacksonMapper.writeValueAsString(simpleRecord);
    }

    @Benchmark
    public String ser_nested_jjq() {
        return jqMapper.toJson(personRecord);
    }

    @Benchmark
    public String ser_nested_jackson() throws JacksonException {
        return jacksonMapper.writeValueAsString(personRecord);
    }

    @Benchmark
    public String ser_list_jjq() {
        return jqMapper.toJson(orderRecord);
    }

    @Benchmark
    public String ser_list_jackson() throws JacksonException {
        return jacksonMapper.writeValueAsString(orderRecord);
    }

    // ========================================================================
    //  Serialization: Record → byte[]
    // ========================================================================

    @Benchmark
    public byte[] ser_simple_jjq_bytes() {
        return jqMapper.toJsonBytes(simpleRecord);
    }

    @Benchmark
    public byte[] ser_simple_jackson_bytes() throws JacksonException {
        return jacksonMapper.writeValueAsBytes(simpleRecord);
    }

    @Benchmark
    public byte[] ser_nested_jjq_bytes() {
        return jqMapper.toJsonBytes(personRecord);
    }

    @Benchmark
    public byte[] ser_nested_jackson_bytes() throws JacksonException {
        return jacksonMapper.writeValueAsBytes(personRecord);
    }

    // ========================================================================
    //  Generated mapping benchmarks (uses @JqMapped records from BenchmarkRecords)
    //  These records have compile-time generated _JqMapping classes.
    // ========================================================================

    // Generated-mapping state
    private BenchmarkRecords.SimpleRecord genSimpleRecord;
    private BenchmarkRecords.PersonRecord genPersonRecord;

    // Note: setup for generated records is in the main setup() method below
    // We reuse simpleJqValue/nestedJqValue since the JSON shape is the same

    @Benchmark
    public BenchmarkRecords.SimpleRecord deser_simple_jjq_generated_preParsed() {
        return jqMapper.fromJqValue(simpleJqValue, BenchmarkRecords.SimpleRecord.class);
    }

    @Benchmark
    public BenchmarkRecords.PersonRecord deser_nested_jjq_generated_preParsed() {
        return jqMapper.fromJqValue(nestedJqValue, BenchmarkRecords.PersonRecord.class);
    }

    @Benchmark
    public String ser_simple_jjq_generated() {
        return jqMapper.toJson(genSimpleRecord);
    }

    @Benchmark
    public String ser_nested_jjq_generated() {
        return jqMapper.toJson(genPersonRecord);
    }

    @Benchmark
    public byte[] ser_simple_jjq_generated_bytes() {
        return jqMapper.toJsonBytes(genSimpleRecord);
    }

    @Benchmark
    public byte[] ser_nested_jjq_generated_bytes() {
        return jqMapper.toJsonBytes(genPersonRecord);
    }

    @Benchmark
    public byte[] ser_simple_pojo_generated_bytes() {
        return jqMapper.toJsonBytes(simplePojo);
    }

    // ========================================================================
    //  POJO mapping benchmarks (uses @JqMapped SimplePojo from BenchmarkRecords)
    //  Compares POJO mapping performance vs records and Jackson.
    // ========================================================================

    private BenchmarkRecords.SimplePojo simplePojo;

    // Nested POJO state (nested @JqMapped POJO values serialize tree-free)
    private BenchmarkRecords.PojoPerson pojoPerson;

    @Benchmark
    public byte[] ser_nestedPojo_jjq_generated_bytes() {
        return jqMapper.toJsonBytes(pojoPerson);
    }

    @Benchmark
    public byte[] ser_nestedPojo_jackson_bytes() throws JacksonException {
        return jacksonMapper.writeValueAsBytes(pojoPerson);
    }

    @Benchmark
    public String ser_nestedPojo_jjq_generated() {
        return jqMapper.toJson(pojoPerson);
    }

    @Benchmark
    public String ser_nestedPojo_jackson() throws JacksonException {
        return jacksonMapper.writeValueAsString(pojoPerson);
    }

    @Benchmark
    public BenchmarkRecords.SimplePojo deser_simple_pojo_generated_preParsed() {
        return jqMapper.fromJqValue(simpleJqValue, BenchmarkRecords.SimplePojo.class);
    }

    @Benchmark
    public BenchmarkRecords.SimplePojo deser_simple_pojo_fromBytes() {
        return jqMapper.fromJson(simpleJsonBytes, BenchmarkRecords.SimplePojo.class);
    }

    @Benchmark
    public String ser_simple_pojo_generated() {
        return jqMapper.toJson(simplePojo);
    }
}
