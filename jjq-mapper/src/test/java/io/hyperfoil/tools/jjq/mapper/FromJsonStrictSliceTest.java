package io.hyperfoil.tools.jjq.mapper;

import org.junit.jupiter.api.Test;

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
    void sliceCustomReaderWithoutPositionalDecodingCopies() {
        // A registered reader that does NOT override readAt must still bind
        // correctly through the copy route (UOE -> whole-array read).
        DirectReader<PlainDto> stub = new DirectReader<>() {
            @Override
            public Class<PlainDto> type() { return PlainDto.class; }

            @Override
            public PlainDto read(byte[] json, JqMapper m) {
                // Fixed decode: real readers decode the bytes; a delegating
                // stub would self-recurse through resolveDirectReader.
                return new PlainDto("stub", 42);
            }
        };
        JqMapper withStub = JqMapper.builder().registerDirectReader(stub).build();
        String doc = "{\"name\":\"k\",\"age\":5}";
        byte[] owned = doc.getBytes(StandardCharsets.UTF_8);
        PlainDto expected = withStub.fromJsonStrict(owned, PlainDto.class);
        assertEquals(new PlainDto("stub", 42), expected);
        byte[] buf = padded(doc, 17);
        // readAt default throws UnsupportedOperationException -> copy route
        PlainDto actual = withStub.fromJsonStrict(buf, 17, owned.length, PlainDto.class);
        assertEquals(expected, actual, "UOE fallback binds via the whole-array route");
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
