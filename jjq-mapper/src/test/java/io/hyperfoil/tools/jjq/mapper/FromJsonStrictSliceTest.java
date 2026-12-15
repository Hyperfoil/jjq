package io.hyperfoil.tools.jjq.mapper;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Slice overloads of {@code JqMapper.fromJsonStrict(byte[], int, int, ...)}
 * (issue #270): decoding a document inside a larger buffer must be
 * value-identical to decoding an owned copy — across generated-reader hits,
 * every fallback trigger, list/array targets, and error behavior.
 */
class FromJsonStrictSliceTest {

    private final JqMapper mapper = JqMapper.create();

    @JqMapped
    public record UserDto(String name, int age, boolean active) {}

    record PlainDto(String name, int age) {}

    @JqRootName("holder")
    public record JqValueEnvelope(String name, JqValue payload) {}

    private static byte[] padded(String doc, int pad) {
        byte[] owned = doc.getBytes(StandardCharsets.UTF_8);
        byte[] buf = new byte[owned.length + 2 * pad];
        java.util.Arrays.fill(buf, (byte) 'x');
        System.arraycopy(owned, 0, buf, pad, owned.length);
        return buf;
    }

    private static final int[] PADS = {0, 1, 7, 64, 255};

    @Test
    void sliceMatchesOwnedCopyForGeneratedReaderHits() {
        String[] docs = {
                "{\"name\":\"ann\",\"age\":30,\"active\":true}",
                "  {\"name\":\"bo\",\r\n\"age\":1,\"active\":false}  ",
                "{\"name\":\"x\\\"y\",\"age\":-3,\"active\":true}",
        };
        for (String doc : docs) {
            UserDto expected = mapper.fromJsonStrict(doc.getBytes(StandardCharsets.UTF_8), UserDto.class);
            for (int pad : PADS) {
                byte[] buf = padded(doc, pad);
                UserDto actual = mapper.fromJsonStrict(buf, pad,
                        doc.getBytes(StandardCharsets.UTF_8).length, UserDto.class);
                assertEquals(expected, actual, "pad=" + pad + " doc=" + doc);
            }
        }
    }

    @Test
    void sliceMatchesOwnedCopyForEveryFallbackTrigger() {
        // Unknown field, string-for-number coercion, duplicate key, trailing
        // content, malformed JSON, JSON null, scalar top level: each takes
        // the copy route from a slice and must reproduce whole-array results.
        String[] lenientOk = {
                "{\"name\":\"a\",\"age\":1,\"active\":true,\"extra\":9}",
                "{\"name\":\"a\",\"age\":\"7\",\"active\":true}",
        };
        for (String doc : lenientOk) {
            UserDto expected = mapper.fromJson(doc.getBytes(StandardCharsets.UTF_8), UserDto.class);
            for (int pad : PADS) {
                byte[] buf = padded(doc, pad);
                UserDto actual = mapper.fromJsonStrict(buf, pad,
                        doc.getBytes(StandardCharsets.UTF_8).length, UserDto.class);
                assertEquals(expected, actual, "lenient fallback pad=" + pad);
            }
        }
        String[] bad = {
                "{\"name\":\"a\",\"name\":\"b\",\"age\":1,\"active\":true}",
                "{\"name\":\"a\",\"age\":1,\"active\":true} trailing",
                "{\"name\":}",
                "{\"name\":\"a\",\"age\":1e999,\"active\":true}",
        };
        for (String doc : bad) {
            byte[] owned = doc.getBytes(StandardCharsets.UTF_8);
            Exception expected = assertThrows(Exception.class,
                    () -> mapper.fromJsonStrict(owned, UserDto.class));
            for (int pad : PADS) {
                byte[] buf = padded(doc, pad);
                Exception actual = assertThrows(Exception.class,
                        () -> mapper.fromJsonStrict(buf, pad, owned.length, UserDto.class));
                assertEquals(expected.getClass(), actual.getClass(), "class pad=" + pad + " doc=" + doc);
                assertEquals(expected.getMessage(), actual.getMessage(), "message pad=" + pad + " doc=" + doc);
            }
        }
    }

    @Test
    void sliceEmptyWhitespaceAndNullBodies() {
        byte[] buf = utf8Pad("   null   ");
        assertEquals(null, mapper.fromJsonStrict(buf, 3, 0, UserDto.class), "empty slice");
        assertEquals(null, mapper.fromJsonStrict(buf, 0, 3, UserDto.class), "ws-only slice");
        assertEquals(null, mapper.fromJsonStrict(buf, 3, 4, UserDto.class), "null slice");
        // ws-only and null on the whole-array route for comparison
        assertEquals(mapper.fromJsonStrict("   ".getBytes(StandardCharsets.UTF_8), UserDto.class),
                mapper.fromJsonStrict(buf, 0, 3, UserDto.class));
    }

    private static byte[] utf8Pad(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void sliceListAndArrayTargets() throws Exception {
        String doc = "[{\"name\":\"a\",\"age\":1,\"active\":true},{\"name\":\"b\",\"age\":2,\"active\":false}]";
        byte[] owned = doc.getBytes(StandardCharsets.UTF_8);
        Type listOfUsers = new ParameterizedType() {
            @Override public Type[] getActualTypeArguments() { return new Type[]{UserDto.class}; }
            @Override public Type getRawType() { return List.class; }
            @Override public Type getOwnerType() { return null; }
        };
        List<UserDto> expectedList = mapper.fromJsonStrict(owned, listOfUsers);
        UserDto[] expectedArray = mapper.fromJsonStrict(owned, UserDto[].class);
        for (int pad : PADS) {
            byte[] buf = padded(doc, pad);
            assertEquals(expectedList, mapper.fromJsonStrict(buf, pad, owned.length, listOfUsers),
                    "list pad=" + pad);
            assertArrayEquals(expectedArray, mapper.fromJsonStrict(buf, pad, owned.length, UserDto[].class),
                    "array pad=" + pad);
        }
        // Fallback inside a list (unknown field on element 2) reproduces the tree result
        String badDoc = "[{\"name\":\"a\",\"age\":1,\"active\":true},{\"name\":\"b\",\"age\":2,\"active\":true,\"x\":9}]";
        byte[] badOwned = badDoc.getBytes(StandardCharsets.UTF_8);
        List<UserDto> expectedFallback = mapper.fromJson(badOwned, listOfUsers);
        byte[] badBuf = padded(badDoc, 33);
        assertEquals(expectedFallback, mapper.fromJsonStrict(badBuf, 33, badOwned.length, listOfUsers));
    }

    @Test
    void sliceCustomReaderDefaultsToCopyAndDelegate() {
        // A registered reader that does NOT override the slice read gets the
        // interface default: copy the slice, delegate to read(byte[], mapper).
        int[] calls = new int[2]; // [0] = slice overload, [1] = whole-array read
        DirectReader<PlainDto> stub = new DirectReader<>() {
            @Override
            public Class<PlainDto> type() { return PlainDto.class; }

            @Override
            public PlainDto read(byte[] json, JqMapper m) {
                calls[1]++;
                return new PlainDto("stub", 42);
            }

            @Override
            public PlainDto read(byte[] json, int offset, int length, JqMapper m) {
                calls[0]++;
                return DirectReader.super.read(json, offset, length, m);
            }
        };
        JqMapper withStub = JqMapper.builder().registerDirectReader(stub).build();
        String doc = "{\"name\":\"k\",\"age\":5}";
        byte[] owned = doc.getBytes(StandardCharsets.UTF_8);
        assertEquals(new PlainDto("stub", 42), withStub.fromJsonStrict(owned, PlainDto.class));
        assertEquals(1, calls[1]);

        byte[] buf = padded(doc, 17);
        PlainDto actual = withStub.fromJsonStrict(buf, 17, owned.length, PlainDto.class);
        assertEquals(new PlainDto("stub", 42), actual);
        assertEquals(1, calls[0], "slice overload dispatched");
        assertEquals(2, calls[1], "default delegated to the whole-array read");

        // Whole-buffer slice (offset 0, full length) still dispatches the
        // 4-arg overload, but the default skips the copy (direct read call)
        withStub.fromJsonStrict(owned, 0, owned.length, PlainDto.class);
        assertEquals(2, calls[0], "slice overload dispatched again");
        assertEquals(3, calls[1], "default skipped the copy (one direct read call)");
    }

    /**
     * A minimal generated-reader stand-in mirroring the generated shape
     * exactly: a shared {@code readObject(cursor, checkEnd)} where the
     * end-of-input check (gated by {@code checkEnd}) runs BEFORE the
     * constructor invocation (#260) — {@code read} passes {@code true},
     * {@code readAt} (list elements, #261 partial-state design) passes
     * {@code false} and the list reader owns endInput at the array level.
     */
    private static final class ProtocolReader implements DirectReader<UserDto> {
        int constructorInvocations;

        @Override
        public Class<UserDto> type() { return UserDto.class; }

        @Override
        public UserDto read(byte[] json, JqMapper mapper) {
            return read(json, 0, json.length, mapper);
        }

        @Override
        public UserDto read(byte[] json, int offset, int length, JqMapper mapper) {
            JqValues.JqCursor c = JqValues.strictCursor(json, offset, length);
            if (!c.beginDocument()) throw DirectReadFallbackException.INSTANCE;
            return readObject(c, true);
        }

        @Override
        public UserDto readAt(JqValues.JqCursor c, JqMapper mapper) {
            return readObject(c, false);
        }

        private UserDto readObject(JqValues.JqCursor c, boolean checkEnd) {
            if (!c.beginObject()) throw DirectReadFallbackException.INSTANCE;
            byte[][] known = {"name".getBytes(StandardCharsets.UTF_8),
                    "age".getBytes(StandardCharsets.UTF_8),
                    "active".getBytes(StandardCharsets.UTF_8)};
            int[] hashes = new int[3];
            for (int i = 0; i < 3; i++) {
                hashes[i] = JqValues.hashFieldName(known[i], 0, known[i].length);
            }
            String name = null;
            long age = 0;
            boolean active = false;
            while (c.nextField()) {
                int idx = c.fieldIndexHashed(known, hashes);
                if (idx < 0) throw DirectReadFallbackException.INSTANCE;
                if (!c.expectColon()) throw DirectReadFallbackException.INSTANCE;
                switch (idx) {
                    case 0 -> name = c.readString();
                    case 1 -> {
                        if (!c.readLong()) throw DirectReadFallbackException.INSTANCE;
                        age = c.longValue();
                    }
                    default -> {
                        if (!c.readBoolean()) throw DirectReadFallbackException.INSTANCE;
                        active = c.booleanValue();
                    }
                }
            }
            // End-of-input check BEFORE construction on the document route:
            // user code never runs on syntactically invalid input (#260).
            if (checkEnd && !c.endInput()) throw DirectReadFallbackException.INSTANCE;
            constructorInvocations++;
            if (name == null) {
                throw new JqMapperException("Missing required field \"name\" for UserDto");
            }
            return new UserDto(name, (int) age, active);
        }
    }

    @Test
    void sliceReaderProtocolKeepsSyntaxBeforeBinding() {
        JqMapper withProtocol = JqMapper.builder().registerDirectReader(new ProtocolReader()).build();

        // 1. Valid document through the slice: constructor runs exactly once
        String good = "{\"name\":\"ann\",\"age\":30,\"active\":true}";
        byte[] goodOwned = good.getBytes(StandardCharsets.UTF_8);
        ProtocolReader counting = new ProtocolReader();
        JqMapper countingMapper = JqMapper.builder().registerDirectReader(counting).build();
        UserDto result = countingMapper.fromJsonStrict(padded(good, 8), 8, goodOwned.length, UserDto.class);
        assertEquals(new UserDto("ann", 30, true), result);
        assertEquals(1, counting.constructorInvocations);

        // 2. Trailing garbage: syntax error (IAE), constructor NEVER runs —
        // endInput precedes construction (#260 syntax-before-binding)
        String trailing = good + " trailing";
        byte[] trailingOwned = trailing.getBytes(StandardCharsets.UTF_8);
        ProtocolReader trailingReader = new ProtocolReader();
        JqMapper trailingMapper = JqMapper.builder().registerDirectReader(trailingReader).build();
        IllegalArgumentException syntaxError = assertThrows(IllegalArgumentException.class,
                () -> trailingMapper.fromJsonStrict(padded(trailing, 4), 4,
                        trailingOwned.length, UserDto.class));
        assertTrue(syntaxError.getMessage().contains("trailing"), syntaxError.getMessage());
        assertEquals(0, trailingReader.constructorInvocations,
                "constructor must not run before the end-of-input check");

        // 3. Missing required field + trailing garbage: still the syntax
        // error, not the binding error (whole-array parity)
        String missingAndTrailing = "{\"age\":30,\"active\":true} junk";
        byte[] mtOwned = missingAndTrailing.getBytes(StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class,
                () -> withProtocol.fromJsonStrict(padded(missingAndTrailing, 2), 2,
                        mtOwned.length, UserDto.class));

        // 4. Missing required field alone: the binding error surfaces
        // exactly as the whole-array route reports it
        String missing = "{\"age\":30,\"active\":true}";
        byte[] mOwned = missing.getBytes(StandardCharsets.UTF_8);
        JqMapperException wholeArrayError = assertThrows(JqMapperException.class,
                () -> withProtocol.fromJsonStrict(mOwned, UserDto.class));
        JqMapperException sliceError = assertThrows(JqMapperException.class,
                () -> withProtocol.fromJsonStrict(padded(missing, 6), 6, mOwned.length, UserDto.class));
        assertEquals(wholeArrayError.getMessage(), sliceError.getMessage());
    }

    @Test
    void sliceRegisteredListAndArrayReadersDecodeNatively() {
        // Registered list/array readers (the Quarkus POST List<T>/T[]
        // shape) take the zero-copy route: the slice overload dispatches
        // reader.read(json, offset, length, mapper), and the element reader
        // constructs each element through readAt (no tree fallback).
        ProtocolReader listElement = new ProtocolReader();
        JqMapper withList = JqMapper.builder()
                .registerDirectListReader(UserDto.class, DirectReader.listOf(listElement))
                .build();
        String doc = "[{\"name\":\"a\",\"age\":1,\"active\":true},{\"name\":\"b\",\"age\":2,\"active\":false}]";
        byte[] owned = doc.getBytes(StandardCharsets.UTF_8);
        Type listOfUsers = new ParameterizedType() {
            @Override public Type[] getActualTypeArguments() { return new Type[]{UserDto.class}; }
            @Override public Type getRawType() { return List.class; }
            @Override public Type getOwnerType() { return null; }
        };
        List<UserDto> expected = withList.fromJsonStrict(owned, listOfUsers);
        byte[] buf = padded(doc, 12);
        List<UserDto> actual = withList.fromJsonStrict(buf, 12, owned.length, listOfUsers);
        assertEquals(expected, actual);
        // 2 elements constructed per list decode (owned + slice) — the
        // readAt path served both, never the tree fallback.
        assertEquals(4, listElement.constructorInvocations,
                "both list decodes construct through readAt");

        ProtocolReader arrayElement = new ProtocolReader();
        JqMapper withArray = JqMapper.builder()
                .registerDirectArrayReader(UserDto.class,
                        DirectReader.arrayOf(UserDto.class, arrayElement))
                .build();
        // T[] endpoints reach the Type overload's array branch (the reader
        // registry is keyed by the ELEMENT type), so route through Type.
        Type userArrayType = UserDto[].class;
        UserDto[] expectedArray = withArray.fromJsonStrict(owned, userArrayType);
        UserDto[] actualArray = withArray.fromJsonStrict(buf, 12, owned.length, userArrayType);
        assertArrayEquals(expectedArray, actualArray);
        assertEquals(4, arrayElement.constructorInvocations,
                "both array decodes construct through readAt");
    }

    @Test
    void sliceCopiesBorrowedBytesForJqValueFields() {
        String body = "{\"name\":\"ann\",\"payload\":{\"msg\":\"hello\",\"arr\":[\"one\",\"two\"]}}";
        String wrapped = "{\"holder\":" + body + "}";
        JqMapper unwrapped = JqMapper.builder().unwrapRootValue(true).build();
        for (JqMapper m : new JqMapper[]{mapper, unwrapped}) {
            String doc = m == unwrapped ? wrapped : body;
            byte[] owned = doc.getBytes(StandardCharsets.UTF_8);
            for (boolean asType : new boolean[]{false, true}) {
                byte[] buf = padded(doc, 11);
                JqValueEnvelope bound = asType
                        ? m.fromJsonStrict(buf, 11, owned.length, (Type) JqValueEnvelope.class)
                        : m.fromJsonStrict(buf, 11, owned.length, JqValueEnvelope.class);
                // Simulate Netty recycling the borrowed heap buffer.
                java.util.Arrays.fill(buf, (byte) 'Z');
                assertEquals("ann", bound.name());
                JqValue payload = bound.payload();
                assertNotNull(payload);
                assertEquals("hello", payload.getField("msg").stringValue(),
                        "deferred string survived mutation");
                assertEquals("[\"one\",\"two\"]", payload.getField("arr").toJsonString(),
                        "nested deferred strings survived mutation");
            }
        }
    }

    @Test
    void sliceBoundsChecking() {
        byte[] buf = new byte[10];
        assertThrows(IndexOutOfBoundsException.class,
                () -> mapper.fromJsonStrict(buf, 8, 4, UserDto.class));
        assertThrows(IndexOutOfBoundsException.class,
                () -> mapper.fromJsonStrict(buf, -1, 4, UserDto.class));
        assertThrows(IndexOutOfBoundsException.class,
                () -> mapper.fromJsonStrict(buf, 0, 11, UserDto.class));
    }

    @Test
    void sliceReflectionPlanAndTreeRoute() {
        // PlainDto has no generated reader: the #230 reflection plan runs on
        // the copied slice through the whole-array route.
        String doc = "{\"name\":\"r\",\"age\":9}";
        byte[] owned = doc.getBytes(StandardCharsets.UTF_8);
        PlainDto expected = mapper.fromJsonStrict(owned, PlainDto.class);
        byte[] buf = padded(doc, 5);
        assertEquals(expected, mapper.fromJsonStrict(buf, 5, owned.length, PlainDto.class));
    }
}
