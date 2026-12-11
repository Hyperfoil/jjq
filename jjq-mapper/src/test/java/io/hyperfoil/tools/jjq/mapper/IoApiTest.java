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

    /** Minimal TypeReference-alike. */
    private abstract static class TypeRef<T> {
        java.lang.reflect.Type type() {
            return ((java.lang.reflect.ParameterizedType) getClass().getGenericSuperclass())
                    .getActualTypeArguments()[0];
        }
    }
}
