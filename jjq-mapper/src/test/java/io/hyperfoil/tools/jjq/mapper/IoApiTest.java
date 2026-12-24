package io.hyperfoil.tools.jjq.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.value.ParseOptions;

/**
 * I/O and conversion overloads (issue #294): strict String/InputStream/
 * Reader reads, OutputStream writes, convertValue, and builder-level
 * ParseOptions (duplicate-key leniency).
 */
class IoApiTest {

    public record Point(String name, int x) {}

    private final JqMapper mapper = JqMapper.builder().build();

    @Test
    void strictStringOverloads() {
        assertEquals(new Point("Bob", 1), mapper.fromJsonStrict("{\"name\":\"Bob\",\"x\":1}", Point.class));
        assertEquals(new Point("Bob", 1), mapper.fromJsonStrict(
                "{\"name\":\"Bob\",\"x\":1}", (java.lang.reflect.Type) Point.class));
    }

    @Test
    void streamAndReaderOverloads() {
        byte[] doc = "{\"name\":\"Bob\",\"x\":1}".getBytes(StandardCharsets.UTF_8);
        assertEquals(new Point("Bob", 1), mapper.fromJson(new ByteArrayInputStream(doc), Point.class));
        assertEquals(new Point("Bob", 1), mapper.fromJsonStrict(new ByteArrayInputStream(doc), Point.class));
        assertEquals(new Point("Bob", 1), mapper.fromJson(
                new StringReader("{\"name\":\"Bob\",\"x\":1}"), Point.class));
        assertEquals(new Point("Bob", 1), mapper.fromJsonStrict(
                new StringReader("{\"name\":\"Bob\",\"x\":1}"), Point.class));
        assertEquals(List.of(new Point("Bob", 1)), mapper.fromJson(
                new ByteArrayInputStream("[{\"name\":\"Bob\",\"x\":1}]".getBytes(StandardCharsets.UTF_8)),
                new TypeRef<List<Point>>() {}.type()));
    }

    @Test
    void outputStreamWritesDocuments() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        mapper.writeJson(new Point("Bob", 1), out);
        assertEquals("{\"name\":\"Bob\",\"x\":1}", out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void outputStreamHonorsPrettyAndEnvelope() throws Exception {
        JqMapper pretty = JqMapper.builder().prettyPrint(true).wrapRootValue(true).build();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        pretty.writeJson(new Point("Bob", 1), out);
        assertEquals(pretty.toJson(new Point("Bob", 1)), out.toString(StandardCharsets.UTF_8));
        assertTrue(out.toString(StandardCharsets.UTF_8).startsWith("{\n  \"Point\" : {"));
    }

    @Test
    void parseOptionsKeepLastBindsLaterDuplicate() {
        JqMapper keepLast = JqMapper.builder()
                .parseOptions(ParseOptions.defaults()
                        .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST))
                .build();
        assertEquals(new Point("Bob", 2),
                keepLast.fromJsonStrict("{\"name\":\"Bob\",\"x\":1,\"x\":2}", Point.class));
        // Default policy keeps rejecting duplicates on strict reads.
        assertThrows(IllegalArgumentException.class,
                () -> mapper.fromJsonStrict("{\"name\":\"Bob\",\"x\":1,\"x\":2}", Point.class));
    }

    public record Inner(String s) {}
    public record Outer(Inner inner) {}
    public record Elem(String v) {}

    @Test
    void customParseOptionsGateDirectPaths() {
        JqMapper strict = JqMapper.builder()
                .parseOptions(ParseOptions.defaults().withMaxDepth(1))
                .build();
        // Direct-readable record: the reflection plan must not bypass the
        // depth limit (issue #294 review).
        assertThrows(IllegalArgumentException.class,
                () -> strict.fromJsonStrict("{\"inner\":{\"s\":\"x\"}}", Outer.class));
        assertEquals(new Outer(new Inner("x")),
                mapper.fromJsonStrict("{\"inner\":{\"s\":\"x\"}}", Outer.class));

        // Registered list readers are gated the same way.
        DirectReader<Elem> reader = new DirectReader<>() {
            @Override
            public Class<Elem> type() { return Elem.class; }

            @Override
            public Elem read(byte[] json, JqMapper m) { return new Elem("x"); }
        };
        JqMapper registered = JqMapper.builder()
                .parseOptions(ParseOptions.defaults().withMaxDepth(1))
                .registerDirectListReader(Elem.class, reader)
                .build();
        assertThrows(IllegalArgumentException.class, () -> registered.fromJsonStrict(
                "[{\"v\":\"x\"}]", new TypeRef<List<Elem>>() {}.type()));
    }

    @Test
    void convertValueClassAndType() {
        Map<String, Object> source = Map.of("name", "Bob", "x", 1);
        assertEquals(new Point("Bob", 1), mapper.convertValue(source, Point.class));
        assertEquals(List.of(new Point("Bob", 1)), mapper.convertValue(
                List.of(Map.of("name", "Bob", "x", 1)),
                new TypeRef<List<Point>>() {}.type()));
        assertNull(mapper.convertValue(null, Point.class));
    }

    @Test
    void streamGenericTypeOverloads() {
        java.lang.reflect.Type listOfPoints = new TypeRef<List<Point>>() {}.type();
        java.lang.reflect.Type mapOfInts = new TypeRef<Map<String, Integer>>() {}.type();

        // NDJSON of List<Point> (lenient)
        String ndjson = "[{\"name\":\"a\",\"x\":1}]\n[{\"name\":\"b\",\"x\":2}]\n";
        boolean[] closed = {false};
        ByteArrayInputStream in = new ByteArrayInputStream(ndjson.getBytes(StandardCharsets.UTF_8)) {
            @Override
            public void close() throws java.io.IOException {
                closed[0] = true;
                super.close();
            }
        };
        List<List<Point>> streamed;
        try (var s = mapper.<List<Point>>streamFromJson(in, listOfPoints)) {
            streamed = s.toList();
        }
        assertTrue(closed[0]);
        assertEquals(List.of(List.of(new Point("a", 1)), List.of(new Point("b", 2))), streamed);

        // Strict NDJSON of Map<String, Integer> with custom ParseOptions (KEEP_LAST)
        String strictNdjson = "{\"a\":1,\"a\":2}\n{\"b\":3}\n";
        ParseOptions keepLast = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        try (var s = mapper.<Map<String, Integer>>streamFromJsonStrict(
                new ByteArrayInputStream(strictNdjson.getBytes(StandardCharsets.UTF_8)),
                mapOfInts, keepLast)) {
            assertEquals(List.of(Map.of("a", 2), Map.of("b", 3)), s.toList());
        }
        // Default strict rejects duplicates on generic Type streams.
        assertThrows(IllegalArgumentException.class, () -> {
            try (var s = mapper.<Map<String, Integer>>streamFromJsonStrict(
                    new ByteArrayInputStream(strictNdjson.getBytes(StandardCharsets.UTF_8)),
                    mapOfInts)) {
                s.toList();
            }
        });

        // Top-level JSON array of Map<String, Integer> (lenient & strict)
        String arrJson = "[{\"a\":1},{\"b\":2}]";
        try (var s = mapper.<Map<String, Integer>>streamArrayFromJson(
                new ByteArrayInputStream(arrJson.getBytes(StandardCharsets.UTF_8)),
                mapOfInts)) {
            assertEquals(List.of(Map.of("a", 1), Map.of("b", 2)), s.toList());
        }
        try (var s = mapper.<Map<String, Integer>>streamArrayFromJsonStrict(
                new ByteArrayInputStream(arrJson.getBytes(StandardCharsets.UTF_8)),
                mapOfInts)) {
            assertEquals(List.of(Map.of("a", 1), Map.of("b", 2)), s.toList());
        }
        // Raw Class passed as Type delegates to streamMapped cleanly.
        try (var s = mapper.<Point>streamArrayFromJsonStrict(
                new ByteArrayInputStream("[{\"name\":\"a\",\"x\":1}]".getBytes(StandardCharsets.UTF_8)),
                (java.lang.reflect.Type) Point.class)) {
            assertEquals(List.of(new Point("a", 1)), s.toList());
        }
    }

    @Test
    void strictStreamsRebaseErrorsPreserveOptionalsEnforceDepthAndSingleDirectRead() {
        // Record-level parse error on line 3 rebases to stream-absolute line 3 (Class and Type)
        String badNdjson = "{\"name\":\"a\",\"x\":1}\n{\"name\":\"b\",\"x\":2}\n{\"name\":\"c\",\"x\":bad}\n";
        io.hyperfoil.tools.jjq.value.JsonParseException classErr = assertThrows(
                io.hyperfoil.tools.jjq.value.JsonParseException.class, () -> {
                    try (var s = mapper.streamFromJsonStrict(
                            new ByteArrayInputStream(badNdjson.getBytes(StandardCharsets.UTF_8)), Point.class)) {
                        s.toList();
                    }
                });
        assertEquals(3, classErr.line());
        assertEquals(17, classErr.column());

        java.lang.reflect.Type mapOfObj = new TypeRef<Map<String, Object>>() {}.type();
        io.hyperfoil.tools.jjq.value.JsonParseException typeErr = assertThrows(
                io.hyperfoil.tools.jjq.value.JsonParseException.class, () -> {
                    try (var s = mapper.<Map<String, Object>>streamFromJsonStrict(
                            new ByteArrayInputStream(badNdjson.getBytes(StandardCharsets.UTF_8)), mapOfObj)) {
                        s.toList();
                    }
                });
        assertEquals(3, typeErr.line());
        assertEquals(17, typeErr.column());

        // Null records in strict streams match fromJsonStrict (Optional.empty / OptionalInt.empty / JqNull / null)
        byte[] nullStream = "null\n\"hi\"\n".getBytes(StandardCharsets.UTF_8);
        java.lang.reflect.Type optStr = new TypeRef<java.util.Optional<String>>() {}.type();
        try (var s = mapper.<java.util.Optional<String>>streamFromJsonStrict(
                new ByteArrayInputStream(nullStream), optStr)) {
            assertEquals(List.of(java.util.Optional.empty(), java.util.Optional.of("hi")), s.toList());
        }
        try (var s = mapper.streamFromJsonStrict(
                new ByteArrayInputStream("null\n7\n".getBytes(StandardCharsets.UTF_8)),
                java.util.OptionalInt.class)) {
            assertEquals(List.of(java.util.OptionalInt.empty(), java.util.OptionalInt.of(7)), s.toList());
        }
        try (var s = mapper.streamFromJsonStrict(
                new ByteArrayInputStream("null\n1\n".getBytes(StandardCharsets.UTF_8)),
                io.hyperfoil.tools.jjq.value.JqValue.class)) {
            assertEquals(java.util.Arrays.asList(
                    mapper.fromJsonStrict("null", io.hyperfoil.tools.jjq.value.JqValue.class),
                    io.hyperfoil.tools.jjq.value.JqNumber.of(1)), s.toList());
        }
        try (var s = mapper.streamArrayFromJsonStrict(
                new ByteArrayInputStream("[null,{\"name\":\"a\",\"x\":1}]".getBytes(StandardCharsets.UTF_8)),
                Point.class)) {
            assertEquals(java.util.Arrays.asList(null, new Point("a", 1)), s.toList());
        }

        // Top-level array stream enforces exact maxDepth (counting the enclosing '[')
        ParseOptions depth1 = ParseOptions.defaults().withMaxDepth(1);
        assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class, () -> {
            try (var s = mapper.streamArrayFromJsonStrict(
                    new ByteArrayInputStream("[{\"name\":\"a\",\"x\":1}]".getBytes(StandardCharsets.UTF_8)),
                    Point.class, depth1)) {
                s.toList();
            }
        });
        try (var s = mapper.streamArrayFromJsonStrict(
                new ByteArrayInputStream("[1,2]".getBytes(StandardCharsets.UTF_8)),
                Integer.class, depth1)) {
            assertEquals(List.of(1, 2), s.toList());
        }

        // Mid-stream BOM is rejected (no phantom null record)
        byte[] bomMid = new byte[12];
        System.arraycopy("1\n".getBytes(StandardCharsets.UTF_8), 0, bomMid, 0, 2);
        bomMid[2] = (byte) 0xEF;
        bomMid[3] = (byte) 0xBB;
        bomMid[4] = (byte) 0xBF;
        System.arraycopy("2\n     ".getBytes(StandardCharsets.UTF_8), 0, bomMid, 5, 7);
        assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class, () -> {
            try (var s = mapper.streamFromJsonStrict(new ByteArrayInputStream(bomMid), Integer.class)) {
                s.toList();
            }
        });

        // Lenient stream fallback must not invoke the same DirectReader twice per record,
        // and strict partialElementFailure re-validation rebases syntax errors.
        int[] calls = {0};
        DirectReader<Elem> fallbackReader = new DirectReader<>() {
            @Override
            public Class<Elem> type() { return Elem.class; }

            @Override
            public Elem read(byte[] json, JqMapper m) {
                calls[0]++;
                if (new String(json, StandardCharsets.UTF_8).contains("BAD")) {
                    throw DirectReadFallbackException.partial(null, new JqMapperException("bind boom"));
                }
                throw DirectReadFallbackException.INSTANCE;
            }
        };
        JqMapper custom = JqMapper.builder().registerDirectReader(fallbackReader).build();
        try (var s = custom.streamFromJson(
                new ByteArrayInputStream("{\"v\":\"a\"}\n{\"v\":\"b\"}\n".getBytes(StandardCharsets.UTF_8)),
                Elem.class)) {
            assertEquals(List.of(new Elem("a"), new Elem("b")), s.toList());
        }
        assertEquals(2, calls[0], "DirectReader should run at most once per lenient record");

        String partialErrDoc = "{\"v\":\"ok\"}\n{\"v\":\"BAD\",}\n";
        io.hyperfoil.tools.jjq.value.JsonParseException rebasedPartial = assertThrows(
                io.hyperfoil.tools.jjq.value.JsonParseException.class, () -> {
                    try (var s = custom.streamFromJsonStrict(
                            new ByteArrayInputStream(partialErrDoc.getBytes(StandardCharsets.UTF_8)),
                            Elem.class)) {
                        s.toList();
                    }
                });
        assertEquals(2, rebasedPartial.line());
    }

    public record CyclicNode(CyclicNode next) {}

    @Test
    void cyclicRecordEnforcesMaxDepthWithoutStackOverflow() {
        JqMapper shallow = JqMapper.builder()
                .parseOptions(ParseOptions.defaults().withMaxDepth(4))
                .build();
        String ok = "{\"next\":{\"next\":{\"next\":{\"next\":null}}}}";
        org.junit.jupiter.api.Assertions.assertNotNull(shallow.fromJsonStrict(ok, CyclicNode.class));

        String tooDeep = "{\"next\":".repeat(5) + "null" + "}".repeat(5);
        assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class,
                () -> shallow.fromJsonStrict(tooDeep, CyclicNode.class));

        // Even default maxDepth (1000) stops deep cyclic payloads before StackOverflowError
        String veryDeep = "{\"next\":".repeat(1_050) + "null" + "}".repeat(1_050);
        assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class,
                () -> mapper.fromJsonStrict(veryDeep, CyclicNode.class));

        // Zero-copy slice fromJsonStrict on reflection-direct-read record with surrounding garbage
        byte[] padded = "XXXX{\"name\":\"slice\",\"x\":99}YYYY".getBytes(StandardCharsets.UTF_8);
        assertEquals(new Point("slice", 99), mapper.fromJsonStrict(padded, 4, padded.length - 8, Point.class));
        // Reflection-direct-read zero-copy streaming over many records
        StringBuilder nd = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            nd.append("{\"name\":\"p").append(i).append("\",\"x\":").append(i).append("}\n");
        }
        try (var s = mapper.streamFromJsonStrict(
                new ByteArrayInputStream(nd.toString().getBytes(StandardCharsets.UTF_8)), Point.class)) {
            List<Point> pts = s.toList();
            assertEquals(200, pts.size());
            assertEquals(new Point("p0", 0), pts.get(0));
            assertEquals(new Point("p199", 199), pts.get(199));
        }
    }

    /** Minimal TypeReference-alike. */
    private abstract static class TypeRef<T> {
        java.lang.reflect.Type type() {
            return ((java.lang.reflect.ParameterizedType) getClass().getGenericSuperclass())
                    .getActualTypeArguments()[0];
        }
    }
}
