package io.hyperfoil.tools.jjq.mapper;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.BitSet;
import java.util.Calendar;
import java.util.Currency;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.jjq.mapper.ShapeMismatchException;
import io.hyperfoil.tools.jjq.mapper.TypeConverter.Kind;

/**
 * Standard JDK type support (issue #289): legacy date/time, primitive
 * optionals, Builder Base64 byte[], char[], atomics, ByteBuffer, BitSet and
 * the string-coded value types serialize and deserialize like
 * jackson-databind + jdk8 + jsr310 modules.
 */
class StandardJdkTypesTest {

    @Test
    void byteArraysSerializeBase64AndDeserializeBothForms() {
        JqMapper mapper = JqMapper.create();
        byte[] payload = {65, 66, 67, 68};
        assertEquals("\"" + Base64.getEncoder().encodeToString(payload) + "\"",
                TypeConverter.toJqValue(payload, mapper).toJsonString());
        // Round trip
        assertArrayEquals(payload, mapper.fromJqValue(
                TypeConverter.toJqValue(payload, mapper), byte[].class));
        // Legacy number array form still accepted on input (pre-#289).
        assertArrayEquals(payload, mapper.fromJqValue(
                io.hyperfoil.tools.jjq.value.JqValues.parse("[65,66,67,68]"), byte[].class));
        // Empty
        assertArrayEquals(new byte[0], mapper.fromJqValue(
                io.hyperfoil.tools.jjq.value.JqValues.parse("\"\""), byte[].class));
    }

    @Test
    void byteArraysRoundTripThroughRecords() {
        record Blob(String id, byte[] data) {}
        JqMapper mapper = JqMapper.create();
        Blob out = mapper.fromJson(
                "{\"id\":\"x\",\"data\":\"" + Base64.getEncoder().encodeToString(new byte[]{9, 8, 7}) + "\"}",
                Blob.class);
        assertArrayEquals(new byte[]{9, 8, 7}, out.data()); 
        // toJson emits Base64 string, not number array.
        assertTrue(mapper.toJson(out).contains("data\":\"CQgH"), mapper.toJson(out));
    }

    @Test
    void charArraysSerializeAsString() {
        JqMapper mapper = JqMapper.create();
        char[] letters = {'a', 'b', 'c'};
        assertEquals("\"abc\"", TypeConverter.toJqValue(letters, mapper).toJsonString());
        assertArrayEquals(letters, mapper.fromJqValue(
                TypeConverter.toJqValue(letters, mapper), char[].class));
    }

    @Test
    void utilDateEpochMillisRoundTrip() {
        JqMapper mapper = JqMapper.create();
        java.util.Date now = new java.util.Date(1234567890123L);
        assertEquals("1234567890123", TypeConverter.toJqValue(now, mapper).toJsonString());
        assertEquals(now, mapper.fromJqValue(
                TypeConverter.toJqValue(now, mapper), java.util.Date.class));
        // ISO Instant string also accepted on input.
        assertEquals(java.util.Date.from(java.time.Instant.parse("2026-03-05T10:00:00Z")),
                mapper.fromJson("\"2026-03-05T10:00:00Z\"", java.util.Date.class));
        // And on the strict route: wire scalars bypass the strict reader
        // and mapping resolution entirely.
        assertEquals(now, mapper.fromJsonStrict("1234567890123"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8), java.util.Date.class));
    }

    @Test
    void sqlDateAndTimeUseStringWireForms() {
        JqMapper mapper = JqMapper.create();
        java.sql.Date date = java.sql.Date.valueOf("2026-03-05");
        java.sql.Time time = java.sql.Time.valueOf("10:30:00");
        assertEquals("\"2026-03-05\"", TypeConverter.toJqValue(date, mapper).toJsonString());
        assertEquals("\"10:30:00\"", TypeConverter.toJqValue(time, mapper).toJsonString());
        assertEquals(date, mapper.fromJson("\"2026-03-05\"", java.sql.Date.class));
        assertEquals(time, mapper.fromJson("\"10:30:00\"", java.sql.Time.class));
        // Epoch millis accepted (timezone-dependent, just verify parse works).
        assertNotNull(mapper.fromJson("1772457600000", java.sql.Date.class));
    }

    @Test
    void timestampAndCalendar() {
        JqMapper mapper = JqMapper.create();
        java.sql.Timestamp ts = java.sql.Timestamp.from(java.time.Instant.parse("2026-01-01T00:00:00Z"));
        assertEquals(ts, mapper.fromJson("1767225600000", java.sql.Timestamp.class));
        Calendar cal = new GregorianCalendar(TimeZone.getTimeZone("UTC"));
        cal.setTimeInMillis(1772457600000L);
        assertEquals("1772457600000", TypeConverter.toJqValue(cal, mapper).toJsonString());
        Calendar bound = mapper.fromJson("1772457600000", GregorianCalendar.class);
        assertInstanceOf(GregorianCalendar.class, bound);
        assertEquals(1772457600000L, bound.getTimeInMillis());
    }

    @Test
    void primitiveOptionalsRawValueSerialization() {
        JqMapper mapper = JqMapper.create();
        assertEquals("42", TypeConverter.toJqValue(OptionalInt.of(42), mapper).toJsonString());
        assertEquals("null", TypeConverter.toJqValue(OptionalInt.empty(), mapper).toJsonString());
        assertEquals("99", TypeConverter.toJqValue(OptionalLong.of(99), mapper).toJsonString());
        assertEquals("1.5", TypeConverter.toJqValue(OptionalDouble.of(1.5), mapper).toJsonString());

        OptionalInt oi = mapper.fromJson("42", OptionalInt.class);
        assertEquals(42, oi.getAsInt());
        assertTrue(mapper.fromJson("null", OptionalInt.class).isEmpty());
        OptionalLong ol = mapper.fromJson("99", OptionalLong.class);
        assertEquals(99, ol.getAsLong());
        OptionalDouble od = mapper.fromJson("1.5", OptionalDouble.class);
        assertEquals(1.5, od.getAsDouble());
    }

    @Test
    void atomicsSerializeCurrentValue() {
        JqMapper mapper = JqMapper.create();
        assertEquals("true", TypeConverter.toJqValue(new AtomicBoolean(true), mapper).toJsonString());
        assertEquals("7", TypeConverter.toJqValue(new AtomicInteger(7), mapper).toJsonString());
        assertEquals("8", TypeConverter.toJqValue(new AtomicLong(8), mapper).toJsonString());
        assertEquals("\"str\"", TypeConverter.toJqValue(new AtomicReference<>("str"), mapper).toJsonString());
        assertEquals("null", TypeConverter.toJqValue(new AtomicReference<>(null), mapper).toJsonString());

        AtomicReference<String> bound = mapper.fromJson("\"hello\"", AtomicReference.class);
        assertEquals("hello", bound.get());
    }

    @Test
    void atomicsRoundTripThroughRecords() {
        record Atomics(AtomicBoolean flag, AtomicInteger count, AtomicLong total,
                AtomicReference<java.util.List<String>> items) {}
        JqMapper mapper = JqMapper.create();
        String json = "{\"flag\":true,\"count\":5,\"total\":10,\"items\":[\"a\",\"b\"]}";
        Atomics out = mapper.fromJson(json, Atomics.class);
        assertTrue(out.flag().get());
        assertEquals(5, out.count().get());
        assertEquals(10, out.total().get());
        assertEquals(Arrays.asList("a", "b"), out.items().get());
        assertEquals(json, mapper.toJson(out));
    }

    @Test
    void byteBufferBase64RemainingBytes() {
        JqMapper mapper = JqMapper.create();
        ByteBuffer buffer = ByteBuffer.wrap(new byte[]{1, 2, 3});
        buffer.get(); // advance position: only [2,3] remain
        assertEquals("\"AgM=\"", TypeConverter.toJqValue(buffer, mapper).toJsonString());
        ByteBuffer bound = mapper.fromJson("\"AgM=\"", ByteBuffer.class);
        assertEquals(2, bound.remaining());
        assertEquals(2, bound.get());
        assertEquals(3, bound.get());
    }

    @Test
    void bitSetAsArrayOfSetBits() {
        JqMapper mapper = JqMapper.create();
        BitSet bits = new BitSet();
        bits.set(2);
        bits.set(5);
        bits.set(9);
        assertEquals("[2,5,9]", TypeConverter.toJqValue(bits, mapper).toJsonString());
        BitSet restored = mapper.fromJson("[2,5,9]", BitSet.class);
        assertEquals(bits, restored);
    }

    @Test
    void pathFileLocaleCurrencyTimeZonePattern() {
        JqMapper mapper = JqMapper.create();
        // Path
        Path path = java.nio.file.Paths.get("/tmp/data");
        assertEquals("\"/tmp/data\"", TypeConverter.toJqValue(path, mapper).toJsonString());
        assertEquals(path, mapper.fromJson("\"/tmp/data\"", Path.class));
        // File
        java.io.File file = new java.io.File("/tmp/out");
        assertEquals("\"/tmp/out\"", TypeConverter.toJqValue(file, mapper).toJsonString());
        assertEquals(file, mapper.fromJson("\"/tmp/out\"", java.io.File.class));
    }

    @Test
    void localeLegacyAndBcp47Forms() {
        JqMapper mapper = JqMapper.create();
        assertEquals("\"en_US\"", TypeConverter.toJqValue(Locale.US, mapper).toJsonString());
        assertEquals(Locale.US, mapper.fromJson("\"en_US\"", Locale.class));
        assertEquals(new Locale("en"), mapper.fromJson("\"en\"", Locale.class));
        assertEquals(Locale.forLanguageTag("en-US"), mapper.fromJson("\"en-US\"", Locale.class));
        assertEquals(Locale.forLanguageTag("pt-BR"), mapper.fromJson("\"pt-BR\"", Locale.class));
    }

    @Test
    void currencyTimeZonePatternClass() {
        JqMapper mapper = JqMapper.create();
        // Currency
        assertEquals("\"USD\"", TypeConverter.toJqValue(Currency.getInstance("USD"), mapper).toJsonString());
        assertEquals(Currency.getInstance("USD"), mapper.fromJson("\"USD\"", Currency.class));
        // TimeZone
        assertEquals("\"UTC\"", TypeConverter.toJqValue(TimeZone.getTimeZone("UTC"), mapper).toJsonString());
        assertEquals(TimeZone.getTimeZone("UTC"), mapper.fromJson("\"UTC\"", TimeZone.class));
        // Pattern
        Pattern pattern = Pattern.compile("^\\d+$");
        assertEquals("\"^\\\\d+$\"", TypeConverter.toJqValue(pattern, mapper).toJsonString());
        assertEquals("^\\d+$", mapper.fromJson("\"^\\\\d+$\"", Pattern.class).pattern());
        // Class
        assertEquals("\"java.lang.String\"", TypeConverter.toJqValue(String.class, mapper).toJsonString());
        assertEquals(String.class, mapper.fromJson("\"java.lang.String\"", Class.class));
    }

    @Test
    void stringCharSequenceVariants() {
        JqMapper mapper = JqMapper.create();
        // StringBuilder / StringBuffer serialize as strings
        assertEquals("\"abcd\"", TypeConverter.toJqValue(new StringBuilder("abcd"), mapper).toJsonString());
        assertEquals("\"abcd\"", TypeConverter.toJqValue(new StringBuffer("abcd"), mapper).toJsonString());
        // CharSequence (declared type: String on wire)
        assertEquals("\"cs\"", TypeConverter.toJqValue((CharSequence) "cs", mapper).toJsonString());
        // Deser into StringBuilder and StringBuffer
        StringBuilder sb = mapper.fromJson("\"hello\"", StringBuilder.class);
        assertEquals("hello", sb.toString());
        StringBuffer sbuf = mapper.fromJson("\"world\"", StringBuffer.class);
        assertEquals("world", sbuf.toString());
    }

    @Test
    void internetAddresses() {
        JqMapper mapper = JqMapper.create();
        InetAddress loopback = InetAddress.getLoopbackAddress();
        assertEquals("\"127.0.0.1\"", TypeConverter.toJqValue(loopback, mapper).toJsonString());
        InetAddress bound = mapper.fromJson("\"127.0.0.1\"", InetAddress.class);
        assertEquals("127.0.0.1", bound.getHostAddress());
        assertInstanceOf(java.net.Inet4Address.class, mapper.fromJson("\"192.168.1.1\"", java.net.Inet4Address.class));
        // InetSocketAddress
        InetSocketAddress socket = InetSocketAddress.createUnresolved("example.com", 8080);
        String encoded = TypeConverter.toJqValue(socket, mapper).toJsonString();
        assertTrue(encoded.contains(":8080"), encoded);
        InetSocketAddress restored = mapper.fromJson(
                "\"localhost:1234\"", InetSocketAddress.class);
        assertEquals(1234, restored.getPort());
        assertTrue(restored.isUnresolved(), "deserialization must not resolve DNS");
        // Bracketed IPv6 form
        InetSocketAddress v6 = new InetSocketAddress("::1", 80);
        String v6Encoded = TypeConverter.toJqValue(v6, mapper).toJsonString();
        assertTrue(v6Encoded.startsWith("\"["), v6Encoded);
        InetSocketAddress v6Restored = mapper.fromJson("\"[::1]:80\"", InetSocketAddress.class);
        assertEquals(80, v6Restored.getPort());
        assertTrue(v6Restored.isUnresolved());
    }

    @Test
    void inetAddressRejectsHostnamesWithoutDnsLookup() {
        JqMapper mapper = JqMapper.create();
        // IP literals keep working.
        assertEquals("192.168.1.1", mapper.fromJson("\"192.168.1.1\"",
                InetAddress.class).getHostAddress());
        assertEquals("0.0.0.0", mapper.fromJson("\"0.0.0.0\"",
                InetAddress.class).getHostAddress());
        assertInstanceOf(java.net.Inet6Address.class,
                mapper.fromJson("\"::1\"", InetAddress.class));
        assertInstanceOf(java.net.Inet6Address.class,
                mapper.fromJson("\"[::1]\"", InetAddress.class));
        // Hostnames and host:port-looking strings are rejected before any DNS
        // query is attempted, including the JDK colon/leading-zero bypasses.
        for (String host : new String[]{"example.invalid", "zzz.attacker.com:",
                "evil.example.com:80", "010.0.0.1", "0177.0.0.1", "127.0.0.999"}) {
            JqMapperException e = assertThrows(JqMapperException.class,
                    () -> mapper.fromJson("\"" + host + "\"", InetAddress.class),
                    host);
            assertTrue(e.getMessage().contains("IP literals only")
                    || e.getMessage().contains("Malformed IPv4"), e.getMessage());
        }
    }

    @Test
    void optionalsAbsentAndPresentInRecords() {
        record WithOpt(OptionalInt score, OptionalDouble ratio, OptionalLong limit) {}
        JqMapper mapper = JqMapper.create();
        WithOpt full = mapper.fromJson("{\"score\":90,\"ratio\":0.5,\"limit\":100}", WithOpt.class);
        assertEquals(OptionalInt.of(90), full.score());
        assertEquals(OptionalDouble.of(0.5), full.ratio());
        assertEquals(OptionalLong.of(100), full.limit());
        assertEquals("{\"score\":90,\"ratio\":0.5,\"limit\":100}", mapper.toJson(full));
        WithOpt empty = mapper.fromJson("{\"score\":null,\"ratio\":null}", WithOpt.class);
        assertTrue(empty.score().isEmpty());
        assertTrue(empty.ratio().isEmpty());
        assertTrue(empty.limit().isEmpty()); // absent key: convert(null) = empty
    }

    @Test
    void mapKeysForNewTypes() {
        JqMapper mapper = JqMapper.create();
        record Dated(java.util.Map<java.util.Date, String> tags) {}
        // Date as map key: epoch-millis wire key on both directions.
        Dated out = mapper.fromJson("{\"tags\":{\"0\":\"origin\"}}", Dated.class);
        assertEquals("origin", out.tags().get(new java.util.Date(0)));
        // Serialization round-trips the epoch-millis key.
        String json = mapper.toJson(out);
        assertTrue(json.contains("\"0\""), json);
    }

    // ---- Round-1 review regression tests (#289 review fix - 06ec00ee pins) ----

    @Test
    void strictBase64ThrowsOnGarbage() {
        JqMapper mapper = JqMapper.create();
        // getMimeDecoder() silently ignored these; getDecoder() throws.
        assertThrows(ShapeMismatchException.class,
                () -> mapper.fromJson("\"!!!\"", byte[].class));
        assertThrows(ShapeMismatchException.class,
                () -> mapper.fromJson("\"QUJD???\"", byte[].class));
        // Legitimate line-broken MIME still accepted.
        assertArrayEquals(new byte[]{'A'}, mapper.fromJson(
                "\"QQ==\\r\\n\"", byte[].class));
    }

    @Test
    void charArrayRejectsNonString() {
        JqMapper mapper = JqMapper.create();
        // JqTypeError used to leak from stringValue() on numbers.
        assertThrows(ShapeMismatchException.class,
                () -> mapper.fromJson("123", char[].class));
        assertThrows(ShapeMismatchException.class,
                () -> mapper.fromJson("[1,2,3]", char[].class));
    }

    @Test
    void stringValueRejectsNonString() {
        JqMapper mapper = JqMapper.create();
        assertThrows(ShapeMismatchException.class,
                () -> mapper.fromJson("42", Pattern.class));
        assertThrows(ShapeMismatchException.class,
                () -> mapper.fromJson("true", Locale.class));
    }

    @Test
    void invalidTemporalStringsThrowJqMapperException() {
        JqMapper mapper = JqMapper.create();
        assertThrows(JqMapperException.class,
                () -> mapper.fromJson("\"abcd\"", java.util.Date.class));
        assertThrows(JqMapperException.class,
                () -> mapper.fromJson("\"not-a-date\"", java.sql.Date.class));
        assertThrows(JqMapperException.class,
                () -> mapper.fromJson("\"xx:yy:zz\"", java.sql.Time.class));
        assertThrows(JqMapperException.class,
                () -> mapper.fromJson("\"garbage\"", Calendar.class));
    }

    @Test
    void bitSetRejectsNegativeIndices() {
        JqMapper mapper = JqMapper.create();
        assertThrows(JqMapperException.class,
                () -> mapper.fromJson("[-1,5]", BitSet.class));
        assertThrows(JqMapperException.class,
                () -> mapper.fromJson("[2,-3]", BitSet.class));
    }

    @Test
    void bitSetRejectsOversizedIndices() {
        JqMapper mapper = JqMapper.create();
        // Integer.MAX_VALUE would allocate ~256 MB; the safe cap rejects it.
        assertThrows(JqMapperException.class,
                () -> mapper.fromJson("[" + Integer.MAX_VALUE + "]", BitSet.class));
        assertThrows(JqMapperException.class,
                () -> mapper.fromJson("[" + (TypeConverter.MAX_BITSET_INDEX + 1) + "]",
                        BitSet.class));
        BitSet largest = mapper.fromJson("[" + TypeConverter.MAX_BITSET_INDEX + "]",
                BitSet.class);
        assertTrue(largest.get(TypeConverter.MAX_BITSET_INDEX));
    }

    @Test
    void fromJsonStrictSliceAndFromDocumentHandleWireScalars() {
        JqMapper mapper = JqMapper.create();
        byte[] json = "1234567890123".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        java.util.Date sliced = mapper.fromJsonStrict(json, 3, json.length - 3,
                java.util.Date.class);
        assertEquals(4567890123L, sliced.getTime());
        // Bounds contract intact (issue #289 review fix 1).
        assertThrows(IndexOutOfBoundsException.class,
                () -> mapper.fromJsonStrict(json, 0, json.length + 1, java.util.Date.class));
        // Empty slice: empty optionals, null references (#296).
        assertEquals(OptionalInt.empty(),
                mapper.fromJsonStrict(new byte[0], 0, 0, OptionalInt.class));
        assertNull(mapper.fromJsonStrict(new byte[0], 0, 0, java.util.Date.class));
        // fromDocument routes wire scalars correctly.
        var doc = io.hyperfoil.tools.jjq.value.JqValues.parseDocument(json);
        java.util.Date dated = mapper.fromDocument(doc, java.util.Date.class);
        assertEquals(1234567890123L, dated.getTime());
    }

    @Test
    void classForNameRoundTripsPrimitives() {
        JqMapper mapper = JqMapper.create();
        assertEquals(int.class, mapper.fromJson("\"int\"", Class.class));
        assertEquals(boolean.class, mapper.fromJson("\"boolean\"", Class.class));
        assertEquals(byte.class, mapper.fromJson("\"byte\"", Class.class));
        assertEquals(long.class, mapper.fromJson("\"long\"", Class.class));
        assertEquals(void.class, mapper.fromJson("\"void\"", Class.class));
        assertEquals(String.class, mapper.fromJson("\"java.lang.String\"", Class.class));
    }

    @Test
    void timeZoneAndByteBufferMapKeysSerializeByWireForm() {
        JqMapper mapper = JqMapper.create();
        // TimeZone.getTimeZone returns sun.util.calendar.ZoneInfo — a
        // runtime subclass that exact == resolveKind misses (factor 2).
        record WithTz(java.util.Map<java.util.TimeZone, String> zones) {}
        WithTz out = mapper.fromJson(
                "{\"zones\":{\"UTC\":\"prime\"}}", WithTz.class);
        assertEquals("prime", out.zones().get(TimeZone.getTimeZone("UTC")));
        String json = mapper.toJson(out);
        assertTrue(json.contains("\"UTC\":\"prime\""), json);
    }

    @Test
    void byteBufferMapKeyUsesBase64WireForm() {
        JqMapper mapper = JqMapper.create();
        record WithBuf(java.util.Map<java.nio.ByteBuffer, String> bufs) {}
        WithBuf out = mapper.fromJson(
                "{\"bufs\":{\"AQID\":\"digest\"}}", WithBuf.class);
        String json = mapper.toJson(out);
        assertTrue(json.contains("\"AQID\":\"digest\""), json);
    }

    @Test
    void mockInetSocketAddressAndInetAddressAsMapKey() {
        JqMapper mapper = JqMapper.create();
        record WithAddr(java.util.Map<java.net.InetAddress, String> hosts) {}
        WithAddr out = mapper.fromJson(
                "{\"hosts\":{\"127.0.0.1\":\"loopback\"}}", WithAddr.class);
        String json = mapper.toJson(out);
        assertTrue(json.contains("\"127.0.0.1\":\"loopback\""),
                "wire form: " + json);
    }

    @Test
    void resolveKindCoversAllNewTypes() {
        assertEquals(Kind.BYTE_ARRAY, TypeConverter.resolveKind(byte[].class, byte[].class));
        assertEquals(Kind.CHAR_ARRAY, TypeConverter.resolveKind(char[].class, char[].class));
        assertEquals(Kind.UTIL_DATE, TypeConverter.resolveKind(java.util.Date.class, null));
        assertEquals(Kind.UTIL_DATE, TypeConverter.resolveKind(java.sql.Timestamp.class, null));
        assertEquals(Kind.SQL_DATE, TypeConverter.resolveKind(java.sql.Date.class, null));
        assertEquals(Kind.SQL_TIME, TypeConverter.resolveKind(java.sql.Time.class, null));
        assertEquals(Kind.CALENDAR, TypeConverter.resolveKind(java.util.Calendar.class, null));
        assertEquals(Kind.CALENDAR, TypeConverter.resolveKind(java.util.GregorianCalendar.class, null));
        assertEquals(Kind.OPT_INT, TypeConverter.resolveKind(OptionalInt.class, null));
        assertEquals(Kind.OPT_LONG, TypeConverter.resolveKind(OptionalLong.class, null));
        assertEquals(Kind.OPT_DOUBLE, TypeConverter.resolveKind(OptionalDouble.class, null));
        assertEquals(Kind.ATOMIC_BOOLEAN, TypeConverter.resolveKind(AtomicBoolean.class, null));
        assertEquals(Kind.ATOMIC_INT, TypeConverter.resolveKind(AtomicInteger.class, null));
        assertEquals(Kind.ATOMIC_LONG, TypeConverter.resolveKind(AtomicLong.class, null));
        assertEquals(Kind.ATOMIC_REFERENCE, TypeConverter.resolveKind(AtomicReference.class, null));
        assertEquals(Kind.BYTE_BUFFER, TypeConverter.resolveKind(ByteBuffer.class, null));
        assertEquals(Kind.BIT_SET, TypeConverter.resolveKind(BitSet.class, null));
        assertEquals(Kind.STRING_VALUE, TypeConverter.resolveKind(Path.class, null));
        assertEquals(Kind.STRING_VALUE, TypeConverter.resolveKind(java.io.File.class, null));
        assertEquals(Kind.STRING_VALUE, TypeConverter.resolveKind(Locale.class, null));
        assertEquals(Kind.STRING_VALUE, TypeConverter.resolveKind(Currency.class, null));
        assertEquals(Kind.STRING_VALUE, TypeConverter.resolveKind(TimeZone.class, null));
        assertEquals(Kind.STRING_VALUE, TypeConverter.resolveKind(InetAddress.class, null));
        assertEquals(Kind.STRING_VALUE, TypeConverter.resolveKind(InetSocketAddress.class, null));
        assertEquals(Kind.STRING_VALUE, TypeConverter.resolveKind(Pattern.class, null));
        assertEquals(Kind.STRING_VALUE, TypeConverter.resolveKind(Class.class, null));
        assertEquals(Kind.STRING_VALUE, TypeConverter.resolveKind(StringBuilder.class, null));
    }

    @Test
    void endToEndRecordWithEveryCategory() {
        record Everything(
                java.util.Date created,
                java.util.OptionalInt version,
                byte[] digest,
                java.util.concurrent.atomic.AtomicLong counter,
                java.util.Locale locale,
                java.util.regex.Pattern regex,
                java.nio.file.Path tempDir,
                java.util.BitSet permissions) {}
        JqMapper mapper = JqMapper.create();
        java.util.Date now = new java.util.Date();
        Everything original = new Everything(
                now, OptionalInt.of(3), new byte[]{1, 2, 3},
                new AtomicLong(42), Locale.US,
                Pattern.compile("\\w+"), Path.of("/opt"), bitsetOf(0, 4));
        assertEquals(now, original.created());
        String json = mapper.toJson(original);
        assertNotNull(json);
        Everything restored = mapper.fromJson(json, Everything.class);
        assertEquals(original.created(), restored.created());
        assertEquals(OptionalInt.of(3), restored.version());
        assertArrayEquals(new byte[]{1, 2, 3}, restored.digest());
        assertEquals(42, restored.counter().get());
        assertEquals(Locale.US, restored.locale());
        assertEquals("\\w+", restored.regex().pattern());
        assertEquals(0, original.tempDir().compareTo(restored.tempDir()));
        assertEquals(bitsetOf(0, 4), restored.permissions());
    }

    private static BitSet bitsetOf(int... bits) {
        BitSet bs = new BitSet();
        for (int b : bits) bs.set(b);
        return bs;
    }
}
