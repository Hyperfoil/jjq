package io.hyperfoil.tools.jjq.mapper;

import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.ParseOptions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Strict bytes-to-target dispatch (issue #174): registered readers serve
 * canonical inputs without a tree parse, everything else reproduces the
 * generic path exactly, and the lenient overloads keep their contract.
 */
class JqMapperStrictTest {

    record Flat(String name, int age) {}

    /** Stub reader with scripted outcomes and invocation tracking. */
    static final class StubReader implements DirectReader<Flat> {
        int invocations;
        boolean fallBack;

        @Override
        public Class<Flat> type() {
            return Flat.class;
        }

        @Override
        public Flat read(byte[] json, JqMapper mapper) {
            invocations++;
            if (fallBack) throw new DirectReadFallbackException();
            return new Flat("direct", 1);
        }
    }

    static byte[] bytes(String doc) {
        return doc.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void registeredReaderServesCanonicalInput() {
        StubReader stub = new StubReader();
        JqMapper mapper = JqMapper.builder().registerDirectReader(stub).build();
        assertEquals(new Flat("direct", 1),
                mapper.fromJsonStrict(bytes("{\"name\":\"x\",\"age\":2}"), Flat.class));
        assertEquals(1, stub.invocations);
    }

    @Test
    void fallbackReproducesTheGenericPath() {
        StubReader stub = new StubReader();
        stub.fallBack = true;
        JqMapper mapper = JqMapper.builder().registerDirectReader(stub).build();
        assertEquals(new Flat("a", 2), mapper.fromJsonStrict(bytes("{\"name\":\"a\",\"age\":2}"), Flat.class));
        assertEquals(1, stub.invocations);
        // Coercions bind through the fallback exactly as without a reader.
        assertEquals(new Flat("42", 2),
                mapper.fromJsonStrict(bytes("{\"name\":42,\"age\":2}"), Flat.class));
        assertEquals(new Flat("a", 0),
                mapper.fromJsonStrict(bytes("{\"name\":\"a\"}"), Flat.class));
    }

    @Test
    void nonDefaultParseOptionsBypassDirectReaders() {
        ParseOptions options = ParseOptions.defaults().withMaxDepth(1);
        StubReader stub = new StubReader();
        JqMapper mapper = JqMapper.builder().registerDirectReader(stub)
                .parseOptions(options).build();
        assertThrows(IllegalArgumentException.class, () -> mapper.fromJsonStrict(
                bytes("{\"name\":{\"nested\":1},\"age\":2}"), Flat.class));
        assertEquals(0, stub.invocations, "direct reader must not bypass maxDepth");
    }

    @Test
    void nonDefaultParseOptionsHonorBomNulDuplicateAndSurrogatePolicies() {
        StubReader bomReader = new StubReader();
        JqMapper bom = JqMapper.builder().registerDirectReader(bomReader)
                .parseOptions(ParseOptions.defaults()
                        .withBomPolicy(ParseOptions.BomPolicy.REJECT))
                .build();
        assertThrows(IllegalArgumentException.class, () -> bom.fromJsonStrict(
                bytes("\uFEFF{\"name\":\"a\",\"age\":1}"), Flat.class));
        assertEquals(0, bomReader.invocations);

        StubReader nulReader = new StubReader();
        JqMapper nul = JqMapper.builder().registerDirectReader(nulReader)
                .parseOptions(ParseOptions.defaults()
                        .withNulPolicy(ParseOptions.NulPolicy.REJECT))
                .build();
        assertThrows(IllegalArgumentException.class, () -> nul.fromJsonStrict(
                bytes("{\"name\":\"a\0b\",\"age\":1}"), Flat.class));
        assertEquals(0, nulReader.invocations);

        StubReader duplicateReader = new StubReader();
        JqMapper duplicate = JqMapper.builder().registerDirectReader(duplicateReader)
                .parseOptions(ParseOptions.defaults()
                        .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST))
                .build();
        assertEquals(new Flat("b", 1), duplicate.fromJsonStrict(
                bytes("{\"name\":\"a\",\"name\":\"b\",\"age\":1}"), Flat.class));
        assertEquals(0, duplicateReader.invocations);

        StubReader surrogateReader = new StubReader();
        JqMapper surrogate = JqMapper.builder().registerDirectReader(surrogateReader)
                .parseOptions(ParseOptions.defaults()
                        .withLoneSurrogatePolicy(ParseOptions.LoneSurrogatePolicy.REPLACE))
                .build();
        assertEquals(new Flat("\uFFFD", 1), surrogate.fromJsonStrict(
                bytes("{\"name\":\"\\uD800\",\"age\":1}"), Flat.class));
        assertEquals(0, surrogateReader.invocations);
    }

    @Test
    void nonDefaultParseOptionsBypassListDirectReaders() {
        java.util.concurrent.atomic.AtomicInteger calls =
                new java.util.concurrent.atomic.AtomicInteger();
        DirectReader<java.util.List<Flat>> reader = new DirectReader<>() {
            @Override
            public Class<java.util.List<Flat>> type() {
                throw new UnsupportedOperationException();
            }

            @Override
            public java.util.List<Flat> read(byte[] json, JqMapper mapper) {
                calls.incrementAndGet();
                return java.util.List.of(new Flat("direct", 1));
            }
        };
        JqMapper mapper = JqMapper.builder()
                .registerDirectListReader(Flat.class, reader)
                .parseOptions(ParseOptions.defaults().withMaxDepth(1))
                .build();
        assertThrows(IllegalArgumentException.class, () -> mapper.fromJsonStrict(
                bytes("[{\"name\":{\"nested\":1},\"age\":2}]"),
                new TypeToken<java.util.List<Flat>>() {}.getType()));
        assertEquals(0, calls.get(), "list direct reader must honor parse options");
    }

    @Test
    void unregisteredTypesTakeTheGenericPath() {
        JqMapper mapper = JqMapper.create();
        assertEquals(new Flat("a", 2), mapper.fromJsonStrict(bytes("{\"name\":\"a\",\"age\":2}"), Flat.class));
    }

    @Test
    void emptyAndNullBindNull() {
        JqMapper mapper = JqMapper.create();
        assertNull(mapper.fromJsonStrict(new byte[0], Flat.class));
        assertNull(mapper.fromJsonStrict(bytes("null"), Flat.class));
        assertNull(mapper.fromJsonStrict(bytes("  null  "), Flat.class));
    }

    @Test
    void strictRejectsWhatLenientTolerates() {
        JqMapper mapper = JqMapper.create();
        String doc = "{\"name\":\"a\",\"age\":1} trailing";
        // Lenient fromJson keeps its accepted-input contract (unchanged).
        assertEquals(new Flat("a", 1), mapper.fromJson(doc, Flat.class));
        // Strict rejects trailing content, malformed JSON and duplicates.
        assertThrows(IllegalArgumentException.class, () -> mapper.fromJsonStrict(bytes(doc), Flat.class));
        assertThrows(IllegalArgumentException.class,
                () -> mapper.fromJsonStrict(bytes("{bad"), Flat.class));
        assertThrows(IllegalArgumentException.class, () -> mapper.fromJsonStrict(
                bytes("{\"name\":\"a\",\"name\":\"b\",\"age\":1}"), Flat.class));
        // Binding failures keep their error class and paths.
        JqMapperException e = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(bytes("{\"name\":{},\"age\":1}"), Flat.class));
        assertEquals("$.name", e.path());
    }

    @Test
    void unknownKeysFollowMapperPolicy() {
        String doc = "{\"name\":\"a\",\"age\":1,\"bogus\":2}";
        assertEquals(new Flat("a", 1), JqMapper.create().fromJsonStrict(bytes(doc), Flat.class));
        JqMapper strict = JqMapper.builder().failOnUnknownProperties(true).build();
        JqMapperException e = assertThrows(JqMapperException.class,
                () -> strict.fromJsonStrict(bytes(doc), Flat.class));
        assertTrue(e.getMessage().contains("\"bogus\""), e.getMessage());
    }

    @Test
    void defaultStrictDepthRejectsDeepPayloadsBeforeBinding() {
        String deep = "[".repeat(1_001) + "]".repeat(1_001);
        assertThrows(IllegalArgumentException.class,
                () -> JqMapper.create().fromJsonStrict(bytes(deep),
                        java.util.Date.class));
    }

    @Test
    void defaultStrictDepthAppliesWhileSkippingUnknownFields() {
        String deep = "{\"name\":\"a\",\"age\":1,\"unknown\":"
                + "[".repeat(1_001) + "]".repeat(1_001) + "}";
        assertThrows(IllegalArgumentException.class,
                () -> JqMapper.create().fromJsonStrict(bytes(deep), Flat.class));
    }

    @Test
    void readerErrorsKeepTheirClassification() {
        // A reader-thrown binding error stays a binding error (never a parse error).
        DirectReader<Flat> failing = new DirectReader<>() {
            @Override
            public Class<Flat> type() {
                return Flat.class;
            }

            @Override
            public Flat read(byte[] json, JqMapper mapper) {
                throw new JqMapperException("Missing required field \"name\" for Flat").prependPath("name");
            }
        };
        JqMapper mapper = JqMapper.builder().registerDirectReader(failing).build();
        JqMapperException e = assertThrows(JqMapperException.class,
                () -> mapper.fromJsonStrict(bytes("{\"age\":1}"), Flat.class));
        assertEquals("$.name", e.path());
        // A reader-detected syntax error stays a parse error.
        DirectReader<Flat> syntax = new DirectReader<>() {
            @Override
            public Class<Flat> type() {
                return Flat.class;
            }

            @Override
            public Flat read(byte[] json, JqMapper mapper) {
                JqValues.parseStrict(json);
                throw new DirectReadFallbackException();
            }
        };
        JqMapper mapper2 = JqMapper.builder().registerDirectReader(syntax).build();
        assertThrows(IllegalArgumentException.class,
                () -> mapper2.fromJsonStrict(bytes("{bad"), Flat.class));
    }

    @Test
    void lenientFromJsonBytesConsultsDirectReaderAndFallsBackOnQuirks() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        DirectReader<Flat> reader = new DirectReader<>() {
            @Override
            public Class<Flat> type() {
                return Flat.class;
            }

            @Override
            public Flat read(byte[] json, JqMapper mapper) {
                calls.incrementAndGet();
                // Succeed on canonical input, throw IllegalArgumentException on lenient quirks
                if (new String(json, StandardCharsets.UTF_8).contains("trailing")) {
                    throw new IllegalArgumentException("trailing content");
                }
                return new Flat("direct", 7);
            }
        };
        JqMapper mapper = JqMapper.builder().registerDirectReader(reader).build();
        assertEquals(new Flat("direct", 7), mapper.fromJson(bytes("{\"name\":\"a\",\"age\":1}"), Flat.class));
        assertEquals(1, calls.get());
        // Generic Type overload also consults DirectReader
        assertEquals(new Flat("direct", 7),
                mapper.fromJson(bytes("{\"name\":\"a\",\"age\":1}"), (java.lang.reflect.Type) Flat.class));
        assertEquals(2, calls.get());
        // Lenient quirk falls back cleanly to lenient JqValues.parse
        assertEquals(new Flat("a", 1), mapper.fromJson(bytes("{\"name\":\"a\",\"age\":1} trailing"), Flat.class));
        assertEquals(3, calls.get());
    }

    // ---- Unclosed nested containers & missing separators (issue #256) ----

    record Shell(int[] values) {}
    record LongShell(long[] values) {}
    record DoubleShell(double[] values) {}
    record FloatShell(float[] values) {}
    record BooleanShell(boolean[] values) {}
    record ShortShell(short[] values) {}
    record ByteShell(byte[] values) {}
    record CharShell(char[] values) {}
    record ListShell(java.util.List<Integer> values) {}
    record SetShell(java.util.Set<String> values) {}
    record StringArrayShell(String[] values) {}
    record NestedListShell(java.util.List<java.util.List<Integer>> values) {}
    record MapShell(java.util.Map<String, Integer> values) {}

    static final java.util.concurrent.atomic.AtomicInteger GUARDED_CTOR_CALLS =
            new java.util.concurrent.atomic.AtomicInteger();

    record GuardedInner(int[] values, @JqRequired int req) {
        GuardedInner {
            GUARDED_CTOR_CALLS.incrementAndGet();
        }
    }
    record GuardedOuter(GuardedInner inner) {}

    record MissingCommaInner(int x, int y) {
        MissingCommaInner {
            GUARDED_CTOR_CALLS.incrementAndGet();
        }
    }
    record MissingCommaOuter(MissingCommaInner inner) {}

    private static void assertStrictSyntaxParity(JqMapper mapper, Class<?> type, String json) {
        byte[] raw = bytes(json);
        IllegalArgumentException oracle = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(raw), "parseStrict oracle must reject: " + json);
        IllegalArgumentException actual = assertThrows(IllegalArgumentException.class,
                () -> mapper.fromJsonStrict(raw, type),
                "fromJsonStrict(" + type.getSimpleName() + ") must reject: " + json);
        assertEquals(oracle.getMessage(), actual.getMessage(),
                "error message parity for " + type.getSimpleName() + " on " + json);
    }

    @Test
    void fromJsonStrictRejectsUnclosedNestedArraysAndObjects() {
        JqMapper mapper = JqMapper.create();

        // Exact issue #256 reproducer
        assertStrictSyntaxParity(mapper, Shell.class, "{\"values\":[1}");
        assertStrictSyntaxParity(mapper, Shell.class, "{\"values\":[1,2}");
        assertStrictSyntaxParity(mapper, Shell.class, "{\"values\":[null}");
        assertStrictSyntaxParity(mapper, Shell.class, "{\"values\":[1 2]}");
        assertStrictSyntaxParity(mapper, Shell.class, "{\"values\":[1,]}");
        assertStrictSyntaxParity(mapper, Shell.class, "{\"values\":[}");

        // All other primitive array types
        assertStrictSyntaxParity(mapper, LongShell.class, "{\"values\":[1}");
        assertStrictSyntaxParity(mapper, DoubleShell.class, "{\"values\":[1.5}");
        assertStrictSyntaxParity(mapper, FloatShell.class, "{\"values\":[1.5}");
        assertStrictSyntaxParity(mapper, BooleanShell.class, "{\"values\":[true}");
        assertStrictSyntaxParity(mapper, ShortShell.class, "{\"values\":[1}");
        assertStrictSyntaxParity(mapper, ByteShell.class, "{\"values\":[1}");
        assertStrictSyntaxParity(mapper, CharShell.class, "{\"values\":[\"a\"}");

        // Collections, object arrays, nested arrays, maps
        assertStrictSyntaxParity(mapper, ListShell.class, "{\"values\":[1}");
        assertStrictSyntaxParity(mapper, ListShell.class, "{\"values\":[1 2]}");
        assertStrictSyntaxParity(mapper, SetShell.class, "{\"values\":[\"a\"}");
        assertStrictSyntaxParity(mapper, StringArrayShell.class, "{\"values\":[\"a\"}");
        assertStrictSyntaxParity(mapper, NestedListShell.class, "{\"values\":[[1]}");
        assertStrictSyntaxParity(mapper, NestedListShell.class, "{\"values\":[[]}");
        assertStrictSyntaxParity(mapper, NestedListShell.class, "{\"values\":[[1}");
        assertStrictSyntaxParity(mapper, NestedListShell.class, "{\"values\":[[1] [2]]}");
        assertStrictSyntaxParity(mapper, MapShell.class, "{\"values\":{\"a\":1 \"b\":2}}");
        assertStrictSyntaxParity(mapper, MapShell.class, "{\"values\":{\"a\":1]}");

        // Top-level array / List containing an object with an unclosed nested array
        byte[] topArray = bytes("[{\"values\":[1}]");
        IllegalArgumentException oracleArr = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(topArray));
        IllegalArgumentException actualArr = assertThrows(IllegalArgumentException.class,
                () -> mapper.fromJsonStrict(topArray, Shell[].class));
        assertEquals(oracleArr.getMessage(), actualArr.getMessage());
        IllegalArgumentException actualList = assertThrows(IllegalArgumentException.class,
                () -> mapper.fromJsonStrict(topArray, new TypeToken<java.util.List<Shell>>() {}.getType()));
        assertEquals(oracleArr.getMessage(), actualList.getMessage());

        // Syntax errors inside nested records must throw IllegalArgumentException BEFORE
        // running nested constructors or @JqRequired checks
        GUARDED_CTOR_CALLS.set(0);
        assertStrictSyntaxParity(mapper, GuardedOuter.class, "{\"inner\":{\"values\":[1}}");
        assertStrictSyntaxParity(mapper, MissingCommaOuter.class, "{\"inner\":{\"x\":1 \"y\":2}}");
        assertEquals(0, GUARDED_CTOR_CALLS.get(),
                "nested constructors must not run on syntax-invalid documents");
    }

    @Test
    void strictResourceLimitsApplyAcrossBytesInputStreamReaderAndStreams() {
        ParseOptions strictLimits = ParseOptions.defaults()
                .withMaxStringLength(5)
                .withMaxKeyLength(4)
                .withMaxRecordSize(32);
        JqMapper mapper = JqMapper.builder().parseOptions(strictLimits).build();

        // Within all limits
        assertEquals(new Flat("alice", 30),
                mapper.fromJsonStrict("{\"name\":\"alice\",\"age\":30}", Flat.class));
        assertEquals(new Flat("alice", 30),
                mapper.fromJsonStrict(new java.io.ByteArrayInputStream(
                        bytes("{\"name\":\"alice\",\"age\":30}")), Flat.class));
        assertEquals(new Flat("alice", 30),
                mapper.fromJsonStrict(new java.io.StringReader(
                        "{\"name\":\"alice\",\"age\":30}"), Flat.class));

        // maxStringLength violation
        assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class,
                () -> mapper.fromJsonStrict(bytes("{\"name\":\"abcdef\",\"age\":1}"), Flat.class));

        // maxKeyLength violation (unknown key > 4 bytes)
        assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class,
                () -> mapper.fromJsonStrict(bytes("{\"extra\":1,\"age\":1}"), Flat.class));

        // maxRecordSize violation on InputStream fails fast without draining stream
        var readBytes = new java.util.concurrent.atomic.AtomicInteger();
        java.io.InputStream hugeStream = new java.io.InputStream() {
            @Override
            public int read() {
                readBytes.incrementAndGet();
                return ' ';
            }

            @Override
            public int read(byte[] b, int off, int len) {
                int n = Math.min(len, 64);
                java.util.Arrays.fill(b, off, off + n, (byte) ' ');
                readBytes.addAndGet(n);
                return n;
            }
        };
        assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class,
                () -> mapper.fromJsonStrict(hugeStream, Flat.class));
        assertTrue(readBytes.get() <= 33, "InputStream should fail fast, read " + readBytes.get());

        // maxRecordSize violation on Reader fails fast without draining reader
        var readChars = new java.util.concurrent.atomic.AtomicInteger();
        java.io.Reader hugeReader = new java.io.Reader() {
            @Override
            public int read(char[] cbuf, int off, int len) {
                int n = Math.min(len, 64);
                java.util.Arrays.fill(cbuf, off, off + n, ' ');
                readChars.addAndGet(n);
                return n;
            }

            @Override
            public void close() {}
        };
        assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class,
                () -> mapper.fromJsonStrict(hugeReader, Flat.class));
        assertTrue(readChars.get() <= 64, "Reader should fail fast, read " + readChars.get());

        // Streaming enforces maxRecordSize per record while total stream exceeds 32 bytes
        String ndjson = "{\"name\":\"ann\",\"age\":1}\n{\"name\":\"bob\",\"age\":2}\n{\"name\":\"cal\",\"age\":3}\n";
        assertTrue(bytes(ndjson).length > 32);
        try (var s = mapper.streamFromJsonStrict(
                new java.io.ByteArrayInputStream(bytes(ndjson)), Flat.class)) {
            assertEquals(3, s.count());
        }
        String ndjsonTooBig = "{\"name\":\"ann\",\"age\":1}\n{\"name\":\"ann\",\"age\":123456789012345}\n";
        try (var s = mapper.streamFromJsonStrict(
                new java.io.ByteArrayInputStream(bytes(ndjsonTooBig)), Flat.class)) {
            assertThrows(io.hyperfoil.tools.jjq.value.JsonParseException.class, s::toList);
        }
    }
}
