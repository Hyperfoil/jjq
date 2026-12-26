package io.hyperfoil.tools.jjq.mapper;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Direct-vs-tree parity pins for reflection serialization (#228): every
 * fixture serializes without generated mappings (JqMapper.create() falls
 * back to {@code ClassMapping}), and the direct {@code toJson} /
 * {@code toJsonBytes} output must be byte-identical to the tree path's
 * {@code toJqValue} + render on both the String and bytes routes.
 */
class ReflectionDirectSerParityTest {

    private final JqMapper mapper = JqMapper.create();

    private void assertParity(Object value) {
        String tree = mapper.toJqValue(value).toJsonString();
        assertEquals(tree, mapper.toJson(value), "String route: " + value.getClass().getSimpleName());
        var out = new io.hyperfoil.tools.jjq.value.ByteOutput(64);
        mapper.toJqValue(value).appendToBytes(out);
        String treeBytes = new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(treeBytes, new String(mapper.toJsonBytes(value),
                java.nio.charset.StandardCharsets.UTF_8), "bytes route: " + value.getClass().getSimpleName());
    }

    // ------------------------------------------------------------------
    // Non-finite and extreme doubles / floats (the #228 review bug)
    // ------------------------------------------------------------------

    record NonFiniteDoubles(Double nan, Double posInf, Double negInf,
                            double primNan, double primInf) {}

    record ExtremeDoubles(Double tiny, Double huge, Double negTiny, Double negZero) {}

    @Test
    void nonFiniteDoublesRenderNullLikeTree() {
        assertParity(new NonFiniteDoubles(Double.NaN, Double.POSITIVE_INFINITY,
                Double.NEGATIVE_INFINITY, Float.NaN, Float.POSITIVE_INFINITY));
        assertParity(new NonFiniteDoubles(null, null, null, 0.0, 0.0));
    }

    @Test
    void extremeAndSignedZeroDoublesMatchTree() {
        assertParity(new ExtremeDoubles(1e-5, 1e20, -1e-5, -0.0));
        assertParity(new ExtremeDoubles(Double.MIN_VALUE, Double.MAX_VALUE,
                -Double.MAX_VALUE, 0.0));
    }

    // ------------------------------------------------------------------
    // Inclusion strategies, ignored / WRITE_ONLY fields, @JqOrder
    // ------------------------------------------------------------------

    static class InclusionPojo {
        @JqInclude(JqInclude.Include.NON_NULL)
        public String name;
        @JqInclude(JqInclude.Include.NON_EMPTY)
        public java.util.List<String> tags;
        @JqInclude(JqInclude.Include.NON_DEFAULT)
        public Integer count;
        @JqIgnore
        public String secret;
        @JqAccess(JqAccess.Access.WRITE_ONLY)
        public String writeOnly;
        public String plain;
    }

    @Test
    void inclusionStrategiesMatchTree() {
        InclusionPojo pojo = new InclusionPojo();
        pojo.name = null;
        pojo.tags = new ArrayList<>();
        pojo.count = 0;
        pojo.secret = "hidden";
        pojo.writeOnly = "ignored-on-ser";
        pojo.plain = "visible";
        assertParity(pojo);

        pojo.name = "kept";
        pojo.tags = List.of("a");
        pojo.count = 7;
        assertParity(pojo);
    }

    @JqOrder({"zeta", "alpha", "mid"})
    record OrderedFields(String alpha, String mid, String zeta) {}

    @Test
    void jqOrderMatchesTree() {
        assertParity(new OrderedFields("a", "m", "z"));
    }

    // ------------------------------------------------------------------
    // Escaped wire names, @JqName, null fields, temporaries
    // ------------------------------------------------------------------

    record EscapedKeys(@JqName("quo\"te") String a,
                       @JqName("back\\slash") String b,
                       @JqName("new\nline") String c,
                       @JqName("ctl\u0001") String d) {}

    @Test
    void escapedAndControlWireNamesMatchTree() {
        assertParity(new EscapedKeys("1", "2", "3", "4"));
        assertParity(new EscapedKeys(null, null, null, null));
    }

    record TemporalScalars(java.time.Instant i, java.time.LocalDate d,
                           java.time.LocalDateTime dt, java.time.OffsetDateTime odt,
                           java.util.UUID u, java.math.BigDecimal bd) {}

    @Test
    void temporalAndValueScalarsMatchTree() {
        assertParity(new TemporalScalars(
                java.time.Instant.parse("2026-12-04T10:15:30Z"),
                java.time.LocalDate.of(2026, 12, 4),
                java.time.LocalDateTime.of(2026, 12, 4, 10, 15, 30),
                java.time.OffsetDateTime.parse("2026-12-04T10:15:30+02:00"),
                java.util.UUID.fromString("550e8400-e29b-41d4-a716-446655440000"),
                new java.math.BigDecimal("12345.670")));
        assertParity(new TemporalScalars(null, null, null, null, null, null));
    }

    // ------------------------------------------------------------------
    // Nested records, collections, maps, Optional — the delegated kinds
    // ------------------------------------------------------------------

    record InnerPoint(int x, int y) {}

    record NestedCollections(InnerPoint point, List<InnerPoint> points,
                             Map<String, InnerPoint> named,
                             java.util.Optional<InnerPoint> maybe,
                             java.util.Optional<String> maybeName,
                             String[] labels) {}

    @Test
    void nestedRecordsCollectionsMapsAndOptionalMatchTree() {
        Map<String, InnerPoint> named = new LinkedHashMap<>();
        named.put("a", new InnerPoint(1, 2));
        named.put("b", null);
        assertParity(new NestedCollections(
                new InnerPoint(3, 4),
                java.util.Arrays.asList(new InnerPoint(5, 6), null, new InnerPoint(7, 8)),
                named,
                java.util.Optional.of(new InnerPoint(9, 10)),
                java.util.Optional.empty(),
                new String[]{"x", "y"}));
        assertParity(new NestedCollections(null, null, null,
                java.util.Optional.empty(), null, null));
        assertParity(new NestedCollections(null, List.of(), Map.of(),
                java.util.Optional.empty(), java.util.Optional.of("name"), new String[0]));
    }

    // ------------------------------------------------------------------
    // Queue / Iterable / nested POJO / Optional<POJO> — review round 2
    // ------------------------------------------------------------------

    record OddCollections(java.util.Queue<InnerPoint> queue,
                           java.util.Collection<String> coll) {}

    @Test
    void queuesAndNonListCollectionsMatchTreeOnBothRoutes() {
        // Queues and non-List/Set Collections (ArrayDeque) are stringified by
        // the tree's fromJavaObject fallback; the direct route must agree.
        java.util.Queue<InnerPoint> queue = new java.util.ArrayDeque<>();
        queue.add(new InnerPoint(1, 2));
        queue.add(new InnerPoint(3, 4));
        java.util.Collection<String> deque = new java.util.ArrayDeque<>(List.of("q", "r"));
        assertParity(new OddCollections(queue, deque));
        assertParity(new OddCollections(new java.util.ArrayDeque<>(),
                new java.util.ArrayDeque<>()));
    }

    /** Nested plain POJO (Kind.DEFAULT, not a record). */
    static class AddressPojo {
        public String city;
        public String zip;
        AddressPojo() {}
        AddressPojo(String city, String zip) { this.city = city; this.zip = zip; }
    }

    record WithNestedPojo(String name, AddressPojo address,
                           java.util.Optional<AddressPojo> maybeAddress) {}

    @Test
    void nestedPlainPojosAndOptionalPojosMatchTree() {
        AddressPojo address = new AddressPojo("SF", "94105");
        assertParity(new WithNestedPojo("Alice", address, java.util.Optional.of(address)));
        assertParity(new WithNestedPojo("Bob", null, java.util.Optional.empty()));
        assertParity(new WithNestedPojo("Carol", null, null));
    }

    @Test
    void topLevelScalarsAndCollectionsWorkOnAllEntryPoints() throws Exception {
        // All four entry points must agree for values without mappable
        // structure (previously toJson / writeJson threw on scalars).
        for (Object value : new Object[]{"hello", 42, 3.5, true, null}) {
            String expected = value == null ? "null" : mapper.toJqValue(value).toJsonString();
            assertEquals(expected, mapper.toJson(value), "toJson: " + value);
            assertEquals(expected, new String(mapper.toJsonBytes(value),
                    java.nio.charset.StandardCharsets.UTF_8), "toJsonBytes: " + value);
            var sw = new java.io.StringWriter();
            mapper.writeJson(value, sw);
            assertEquals(expected, sw.toString(), "writeJson: " + value);
        }
        List<Integer> list = List.of(1, 2, 3);
        assertEquals("[1,2,3]", mapper.toJson(list));
        assertEquals("[1,2,3]", new String(mapper.toJsonBytes(list),
                java.nio.charset.StandardCharsets.UTF_8));
        var swList = new java.io.StringWriter();
        mapper.writeJson(list, swList);
        assertEquals("[1,2,3]", swList.toString());
        Map<String, Integer> map = Map.of("a", 1);
        assertEquals("{\"a\":1}", mapper.toJson(map));
    }

    @Test
    void emptyAndAllIgnoredClassesRenderEmptyObject() {
        record Empty() {}
        assertParity(new Empty());
        record AllIgnored(@JqIgnore String a, @JqIgnore String b) {}
        assertParity(new AllIgnored("x", "y"));
    }

    // ------------------------------------------------------------------
    // JqValue-typed fields (Kind.JQ_VALUE falls to the delegated default)
    // ------------------------------------------------------------------

    record WithJqValueField(String name, io.hyperfoil.tools.jjq.value.JqValue extra) {}

    @Test
    void jqValueFieldsMatchTree() {
        assertParity(new WithJqValueField("a",
                io.hyperfoil.tools.jjq.value.JqValues.parse("{\"k\":[1,2]}")));
        assertParity(new WithJqValueField("b", null));
    }

    // ------------------------------------------------------------------
    // Tree-path-only shapes keep exact output (identity, any-getter, poly)
    // ------------------------------------------------------------------

    @Test
    void identityAnyGetterAndPolyKeepTreePath() {
        // @JqId: repeats render as stored id references — same tree machinery.
        @JqId("id")
        record IdNode(String id, String name) {}
        record Holder(IdNode a, IdNode aAgain) {}
        IdNode node = new IdNode("x", "ex");
        assertParity(node);
        assertParity(new Holder(node, node));

        // @JqAnyGetter: catch-all entries win collisions — tree path only.
        // (Static nested class: local classes carry a synthetic outer-this
        // constructor parameter, which breaks no-arg construction.)
        assertParity(new WithExtras());
    }

    static class WithExtras {
        public String mapped = "m";
        @JqAnyGetter
        public Map<String, Object> extras() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("mapped", "extra-wins");
            out.put("other", 42);
            return out;
        }
    }
}
