package io.hyperfoil.tools.jjq.mapper;

import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end mapper tests for byte-direct Base64 serialization and
 * {@link DirectReader} / {@link ReflectionDirectRead} deserialization of
 * {@code byte[]} and {@link ByteBuffer} fields (issue #354).
 */
class Base64MapperRoundTripTest {

    public record BinaryRecord(String id, byte[] payload, ByteBuffer buffer) {}

    @Test
    void reflectionDirectReadAndByteSerializeRoundTrip() {
        JqMapper mapper = JqMapper.create();
        byte[] payload = new byte[80];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i * 7);
        ByteBuffer directBuf = ByteBuffer.allocateDirect(10);
        for (int i = 0; i < 10; i++) directBuf.put((byte) (i + 10));
        directBuf.position(2).limit(8); // remaining: [12, 13, 14, 15, 16, 17]

        BinaryRecord rec = new BinaryRecord("b1", payload, directBuf);
        byte[] jsonBytes = mapper.toJsonBytes(rec);
        String json = new String(jsonBytes, StandardCharsets.UTF_8);
        assertEquals(mapper.toJson(rec), json);
        assertEquals(2, directBuf.position(), "ByteBuffer position must not mutate");
        assertEquals(8, directBuf.limit(), "ByteBuffer limit must not mutate");

        BinaryRecord decoded = mapper.fromJsonStrict(jsonBytes, BinaryRecord.class);
        assertEquals("b1", decoded.id());
        assertArrayEquals(payload, decoded.payload());
        byte[] decodedBuf = new byte[decoded.buffer().remaining()];
        decoded.buffer().get(decodedBuf);
        assertArrayEquals(new byte[]{12, 13, 14, 15, 16, 17}, decodedBuf);

        // Empty and null fields
        BinaryRecord empty = new BinaryRecord("b2", new byte[0], ByteBuffer.allocate(0));
        byte[] emptyBytes = mapper.toJsonBytes(empty);
        assertEquals("{\"id\":\"b2\",\"payload\":\"\",\"buffer\":\"\"}",
                new String(emptyBytes, StandardCharsets.UTF_8));
        BinaryRecord decodedEmpty = mapper.fromJsonStrict(emptyBytes, BinaryRecord.class);
        assertArrayEquals(new byte[0], decodedEmpty.payload());
        assertEquals(0, decodedEmpty.buffer().remaining());

        BinaryRecord nulls = new BinaryRecord("b3", null, null);
        byte[] nullBytes = mapper.toJsonBytes(nulls);
        assertEquals("{\"id\":\"b3\",\"payload\":null,\"buffer\":null}",
                new String(nullBytes, StandardCharsets.UTF_8));
        BinaryRecord decodedNulls = mapper.fromJsonStrict(nullBytes, BinaryRecord.class);
        assertNull(decodedNulls.payload());
        assertNull(decodedNulls.buffer());

        // Top-level and collection byte fast paths
        assertEquals("\"" + Base64.getEncoder().encodeToString(payload) + "\"",
                new String(mapper.toJsonBytes(payload), StandardCharsets.UTF_8));
        assertEquals(mapper.toJson(List.of(payload, new byte[0])),
                new String(mapper.toJsonBytes(List.of(payload, new byte[0])), StandardCharsets.UTF_8));
        assertEquals(mapper.toJson(Map.of("k", directBuf)),
                new String(mapper.toJsonBytes(Map.of("k", directBuf)), StandardCharsets.UTF_8));
    }

    @Test
    void legacyNumberArrayLineBrokenBase64AndInvalidInputsFallbackCleanly() {
        JqMapper mapper = JqMapper.create();

        // Legacy JSON number array for byte[] falls back cleanly
        byte[] legacyJson = "{\"id\":\"legacy\",\"payload\":[65,66,67,68],\"buffer\":\"AQID\"}"
                .getBytes(StandardCharsets.UTF_8);
        BinaryRecord legacy = mapper.fromJsonStrict(legacyJson, BinaryRecord.class);
        assertArrayEquals(new byte[]{65, 66, 67, 68}, legacy.payload());
        byte[] bufBytes = new byte[legacy.buffer().remaining()];
        legacy.buffer().get(bufBytes);
        assertArrayEquals(new byte[]{1, 2, 3}, bufBytes);

        // CR/LF line-broken Base64 falls back cleanly
        byte[] mimeJson = "{\"id\":\"mime\",\"payload\":\"QUJD\\r\\nRA==\",\"buffer\":\"AQ\\nID\"}"
                .getBytes(StandardCharsets.UTF_8);
        BinaryRecord mime = mapper.fromJsonStrict(mimeJson, BinaryRecord.class);
        assertArrayEquals(new byte[]{65, 66, 67, 68}, mime.payload());
        byte[] mimeBuf = new byte[mime.buffer().remaining()];
        mime.buffer().get(mimeBuf);
        assertArrayEquals(new byte[]{1, 2, 3}, mimeBuf);

        // Invalid Base64 characters and malformed padding reject with JqMapperException
        byte[] badChars = "{\"id\":\"bad\",\"payload\":\"not!valid!base64\",\"buffer\":\"\"}"
                .getBytes(StandardCharsets.UTF_8);
        assertThrows(JqMapperException.class, () -> mapper.fromJsonStrict(badChars, BinaryRecord.class));

        byte[] badPad = "{\"id\":\"badpad\",\"payload\":\"A===\",\"buffer\":\"\"}"
                .getBytes(StandardCharsets.UTF_8);
        assertThrows(JqMapperException.class, () -> mapper.fromJsonStrict(badPad, BinaryRecord.class));

        // Registered custom converter overrides byte[] direct writer
        JqMapper custom = JqMapper.builder()
                .registerConverter(byte[].class, new ValueConverter<>() {
                    @Override
                    public byte[] fromJqValue(JqValue value) {
                        return ((JqString) value).stringValue().getBytes(StandardCharsets.UTF_8);
                    }

                    @Override
                    public JqValue toJqValue(byte[] value) {
                        return JqString.of("hex:" + value.length);
                    }
                })
                .build();
        assertEquals("\"hex:3\"", new String(custom.toJsonBytes(new byte[]{1, 2, 3}), StandardCharsets.UTF_8));
        assertTrue(new String(custom.toJsonBytes(List.of(new byte[]{1, 2})), StandardCharsets.UTF_8)
                .contains("\"hex:2\""));
    }
}
