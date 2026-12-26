package io.hyperfoil.tools.jjq.value;

import io.hyperfoil.tools.jjq.JqProgram;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Resource limits on {@link ParseOptions}: {@code maxStringLength},
 * {@code maxKeyLength}, and {@code maxRecordSize} across every strict parser,
 * tape parser, validator, cursor, chunk reader, and streaming reader.
 */
class ResourceLimitTest {

    private static final ParseOptions DEFAULTS = ParseOptions.defaults();
    private static final ParseOptions TRUST_UNIQUE =
            DEFAULTS.withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void optionsDefaultsGettersValidationAndEquality() {
        assertEquals(20_000_000, DEFAULTS.maxStringLength());
        assertEquals(50_000, DEFAULTS.maxKeyLength());
        assertEquals(-1L, DEFAULTS.maxRecordSize());

        assertSame(DEFAULTS, DEFAULTS.withMaxStringLength(20_000_000));
        assertSame(DEFAULTS, DEFAULTS.withMaxKeyLength(50_000));
        assertSame(DEFAULTS, DEFAULTS.withMaxRecordSize(-1L));

        ParseOptions custom = DEFAULTS
                .withMaxStringLength(128)
                .withMaxKeyLength(32)
                .withMaxRecordSize(4096);
        assertEquals(128, custom.maxStringLength());
        assertEquals(32, custom.maxKeyLength());
        assertEquals(4096L, custom.maxRecordSize());
        assertEquals(0, DEFAULTS.withMaxStringLength(0).maxStringLength());
        assertEquals(0, DEFAULTS.withMaxKeyLength(0).maxKeyLength());
        assertEquals(1L, DEFAULTS.withMaxRecordSize(1L).maxRecordSize());

        assertThrows(IllegalArgumentException.class, () -> DEFAULTS.withMaxStringLength(-1));
        assertThrows(IllegalArgumentException.class, () -> DEFAULTS.withMaxKeyLength(-1));
        assertThrows(IllegalArgumentException.class, () -> DEFAULTS.withMaxRecordSize(0));
        assertThrows(IllegalArgumentException.class, () -> DEFAULTS.withMaxRecordSize(-2));

        ParseOptions rebuilt = custom
                .withMaxStringLength(20_000_000)
                .withMaxKeyLength(50_000)
                .withMaxRecordSize(-1L);
        assertNotSame(DEFAULTS, rebuilt);
        assertEquals(DEFAULTS, rebuilt);
        assertEquals(DEFAULTS.hashCode(), rebuilt.hashCode());
        assertNotEquals(DEFAULTS, custom);
    }

    @Test
    void maxStringLengthCleanEscapedAndUtf8AcrossAllParsers() {
        ParseOptions opts5 = DEFAULTS.withMaxStringLength(5);
        ParseOptions opts5Trust = TRUST_UNIQUE.withMaxStringLength(5);
        ParseOptions opts5Replace = opts5.withLoneSurrogatePolicy(ParseOptions.LoneSurrogatePolicy.REPLACE);

        // Exact limit passes across all parsers (clean, escaped whose raw > 5 but decoded == 5,
        // 2-byte UTF-8, 4-byte surrogate pair + 1 ASCII = 5 decoded UTF-8 bytes)
        String[] allowed = {
                "\"\"",
                "\"abcde\"",
                "\"a\\nb\\tc\"",                // raw 7, decoded 5
                "\"\\u0041\\u0042\\u0043\\u0044\\u0045\"", // raw 30, decoded 5
                "\"\\u00e9\\u00e9a\"",           // 2 + 2 + 1 = 5 UTF-8 bytes
                "\"\\uD83D\\uDE00a\"",           // 4 + 1 = 5 UTF-8 bytes
                "\"caf\\u00e9\"",                // 3 + 2 = 5 UTF-8 bytes
                "{\"longKeyExceedingFive\":\"abcde\"}", // maxKeyLength is separate!
                "[\"abcde\",\"a\\nb\\tc\"]"
        };
        for (String doc : allowed) {
            byte[] b = utf8(doc);
            assertNotNull(JqValues.parseStrict(doc, opts5), doc);
            assertNotNull(JqValues.parseStrict(b, opts5), doc);
            assertNotNull(JqValues.parseDocumentStrict(doc, opts5), doc);
            assertNotNull(JqValues.parseDocumentStrict(b, opts5), doc);
            assertNotNull(JqValues.parseDocumentStrict(b, opts5Trust), doc);
            assertTrue(JqValues.strictValidate(b, 0, b.length, opts5), doc);
            assertTrue(JqValues.strictValidate(b, 0, b.length, opts5Trust), doc);
            assertChunkAccepts(b, opts5);
            assertChunkAccepts(b, opts5Trust);
            assertChunkAcceptsOneByteAtATime(b, opts5);
        }

        // Lone surrogate under REPLACE decodes as U+FFFD (3 UTF-8 bytes): 3 + 2 = 5 passes, 3 + 3 = 6 fails
        byte[] loneOk = utf8("\"\\uD800ab\"");
        assertNotNull(JqValues.parseStrict(loneOk, opts5Replace));
        assertNotNull(JqValues.parseDocumentStrict(loneOk, opts5Replace));
        assertChunkAccepts(loneOk, opts5Replace);
        assertChunkAcceptsOneByteAtATime(loneOk, opts5Replace);

        byte[] loneTooLong = utf8("\"\\uD800abc\"");
        assertThrows(JsonParseException.class, () -> JqValues.parseStrict(loneTooLong, opts5Replace));
        assertThrows(JsonParseException.class, () -> JqValues.parseDocumentStrict(loneTooLong, opts5Replace));
        assertChunkRejects(loneTooLong, opts5Replace, "String length exceeds maximum");
        assertChunkRejectsOneByteAtATime(loneTooLong, opts5Replace, "String length exceeds maximum");

        // Limit + 1 fails across all parsers
        String[] rejected = {
                "\"abcdef\"",
                "\"a\\nb\\tcd\"",              // raw 8, decoded 6
                "\"\\u0041\\u0042\\u0043\\u0044\\u0045\\u0046\"", // decoded 6
                "\"\\uD83D\\uDE00ab\"",          // 4 + 2 = 6 UTF-8 bytes
                "\"\\u20AC\\u20AC\"",            // 3 + 3 = 6 UTF-8 bytes
                "{\"k\":\"abcdef\"}",
                "[\"ok\",\"abcdef\"]"
        };
        for (String doc : rejected) {
            byte[] b = utf8(doc);
            JsonParseException e1 = assertThrows(JsonParseException.class,
                    () -> JqValues.parseStrict(doc, opts5), doc);
            assertEquals("String length exceeds maximum", e1.reason());
            assertFalse(e1.safeMessage().contains("abcdef"));

            assertThrows(JsonParseException.class, () -> JqValues.parseStrict(b, opts5), doc);
            assertThrows(JsonParseException.class, () -> JqValues.parseDocumentStrict(doc, opts5), doc);
            assertThrows(JsonParseException.class, () -> JqValues.parseDocumentStrict(b, opts5), doc);
            assertThrows(JsonParseException.class, () -> JqValues.parseDocumentStrict(b, opts5Trust), doc);
            assertFalse(JqValues.strictValidate(b, 0, b.length, opts5), doc);
            assertFalse(JqValues.strictValidate(b, 0, b.length, opts5Trust), doc);
            assertThrows(JsonParseException.class,
                    () -> JqProgram.compile(".").applyStrict(b, opts5), doc);
            assertChunkRejects(b, opts5, "String length exceeds maximum");
            assertChunkRejects(b, opts5Trust, "String length exceeds maximum");
            assertChunkRejectsOneByteAtATime(b, opts5, "String length exceeds maximum");
        }

        // maxStringLength = 0 permits only ""
        ParseOptions opts0 = DEFAULTS.withMaxStringLength(0);
        assertEquals(JqString.of(""), JqValues.parseStrict("\"\"", opts0));
        assertThrows(JsonParseException.class, () -> JqValues.parseStrict("\"a\"", opts0));
        assertChunkAccepts(utf8("\"\""), opts0);
        assertChunkRejects(utf8("\"a\""), opts0, "String length exceeds maximum");
    }

    @Test
    void maxKeyLengthCleanEscapedCompiledKeysAndCursor() {
        ParseOptions opts4 = DEFAULTS.withMaxKeyLength(4);
        ParseOptions opts4Trust = TRUST_UNIQUE.withMaxKeyLength(4);

        // Exact limit passes (including escaped key whose raw > 4 but decoded == 4,
        // and long string value unaffected by maxKeyLength!)
        String[] allowed = {
                "{\"\":1}",
                "{\"abcd\":\"this string value is much longer than four bytes\"}",
                "{\"a\\nb\\t\":1}",              // raw 6, decoded 4
                "{\"\\u0041\\u0042\\u0043\\u0044\":1}", // decoded 4
                "{\"\\uD83D\\uDE00\":1}"          // 4 UTF-8 bytes
        };
        for (String doc : allowed) {
            byte[] b = utf8(doc);
            assertNotNull(JqValues.parseStrict(doc, opts4), doc);
            assertNotNull(JqValues.parseStrict(b, opts4), doc);
            assertNotNull(JqValues.parseDocumentStrict(b, opts4), doc);
            assertNotNull(JqValues.parseDocumentStrict(b, opts4Trust), doc);
            if (!doc.contains("\\")) {
                assertTrue(JqValues.strictValidate(b, 0, b.length, opts4), doc);
            }
            assertTrue(JqValues.strictValidate(b, 0, b.length, opts4Trust), doc);
            assertNotNull(JqProgram.compile(".").applyStrict(b, opts4), doc);
            assertChunkAccepts(b, opts4);
            assertChunkAccepts(b, opts4Trust);
            assertChunkAcceptsOneByteAtATime(b, opts4);
        }

        // Limit + 1 fails across all parsers and key-inspection modes
        String[] rejected = {
                "{\"abcde\":1}",
                "{\"a\\nb\\tc\":1}",             // raw 7, decoded 5
                "{\"\\u0041\\u0042\\u0043\\u0044\\u0045\":1}", // decoded 5
                "{\"ok\":{\"abcde\":1}}",
                "{\"abcdefghij\":1}"             // > 8 bytes (long-key SWAR path)
        };
        for (String doc : rejected) {
            byte[] b = utf8(doc);
            JsonParseException e1 = assertThrows(JsonParseException.class,
                    () -> JqValues.parseStrict(b, opts4), doc);
            assertEquals("Object key length exceeds maximum", e1.reason());
            assertFalse(e1.safeMessage().contains("abcde"));

            assertThrows(JsonParseException.class, () -> JqValues.parseDocumentStrict(b, opts4), doc);
            assertThrows(JsonParseException.class, () -> JqValues.parseDocumentStrict(b, opts4Trust), doc);
            assertFalse(JqValues.strictValidate(b, 0, b.length, opts4), doc);
            assertFalse(JqValues.strictValidate(b, 0, b.length, opts4Trust), doc);
            assertThrows(JsonParseException.class,
                    () -> JqProgram.compile(".ok").applyStrict(b, opts4), doc);
            assertChunkRejects(b, opts4, "Object key length exceeds maximum");
            assertChunkRejects(b, opts4Trust, "Object key length exceeds maximum");
            assertChunkRejectsOneByteAtATime(b, opts4, "Object key length exceeds maximum");
        }

        // CompiledKeys must not bypass maxKeyLength via KeyShape fast path
        CompiledKeys schema = CompiledKeys.of("longkey", "ok");
        byte[] schemaDoc = utf8("{\"longkey\":1,\"ok\":2}");
        assertThrows(JsonParseException.class, () -> JqValues.parseStrict(schemaDoc, opts4, schema));

        // JsonChunkReader with inspectKeysAt == false under TRUST_UNIQUE (STATE_KEY_SKIP path)
        byte[] longKeyDoc = utf8("{\"abcdefghij\":1}");
        JsonChunkReader skipReader = JsonChunkReader.strictValidator(opts4Trust);
        JsonParseException skipErr = assertThrows(JsonParseException.class, () -> {
            skipReader.feed(longKeyDoc);
            skipReader.end();
        });
        assertEquals("Object key length exceeds maximum", skipErr.reason());

        // JqCursor enforces maxKeyLength & maxStringLength
        byte[] cursorDoc = utf8("{\"abcde\":\"123456\"}");
        JqValues.JqCursor keyCursor = JqValues.strictCursor(cursorDoc, opts4);
        assertTrue(keyCursor.beginDocument());
        assertTrue(keyCursor.beginObject());
        assertTrue(keyCursor.nextField());
        byte[][] known = {utf8("abcde")};
        int[] hashes = {JqValues.hashFieldName(known[0], 0, known[0].length)};
        assertEquals(JqValues.JqCursor.FALLBACK_FIELD, keyCursor.fieldIndexHashed(known, hashes));
        assertEquals(-1, keyCursor.fieldIndex(known));
        assertThrows(JsonParseException.class, keyCursor::readObjectKey);

        JqValues.JqCursor strCursor = JqValues.strictCursor(utf8("\"123456\""),
                DEFAULTS.withMaxStringLength(5));
        assertTrue(strCursor.beginDocument());
        assertThrows(JsonParseException.class, strCursor::readString);

        // JqCursor skipUnknownField enforces maxStringLength and maxKeyLength inside skipped values
        JqValues.JqCursor skipCursor = JqValues.strictCursor(
                utf8("{\"extra\":\"123456\",\"a\":1}"), DEFAULTS.withMaxStringLength(5));
        assertTrue(skipCursor.beginDocument());
        assertTrue(skipCursor.beginObject());
        assertTrue(skipCursor.nextField());
        byte[][] onlyA = {utf8("a")};
        int[] onlyAH = {JqValues.hashFieldName(onlyA[0], 0, onlyA[0].length)};
        assertEquals(JqValues.JqCursor.UNKNOWN_FIELD, skipCursor.fieldIndexHashed(onlyA, onlyAH));
        assertFalse(skipCursor.skipUnknownField());
    }

    @Test
    void maxRecordSizeWholeDocumentAndInputStreamFailFast() throws Exception {
        ParseOptions opts16 = DEFAULTS.withMaxRecordSize(16);

        // Exact 16-byte record passes everywhere
        String exact = "{\"a\":\"12345678\"}";
        assertEquals(16, utf8(exact).length);
        assertNotNull(JqValues.parseStrict(exact, opts16));
        assertNotNull(JqValues.parseStrict(utf8(exact), opts16));
        assertNotNull(JqValues.parseStrict(new ByteArrayInputStream(utf8(exact)), opts16));
        assertNotNull(JqValues.parseDocumentStrict(exact, opts16));
        assertNotNull(JqValues.parseDocumentStrict(utf8(exact), opts16));
        assertNotNull(JqValues.parseDocumentStrict(new ByteArrayInputStream(utf8(exact)), opts16));
        assertTrue(JqValues.strictValidate(utf8(exact), 0, 16, opts16));
        assertChunkAccepts(utf8(exact), opts16);
        assertChunkAcceptsOneByteAtATime(utf8(exact), opts16);

        // 17-byte record fails everywhere
        String tooBig = "{\"a\":\"123456789\"}";
        assertEquals(17, utf8(tooBig).length);
        JsonParseException e = assertThrows(JsonParseException.class,
                () -> JqValues.parseStrict(utf8(tooBig), opts16));
        assertEquals("Record size exceeds maximum", e.reason());
        assertEquals("record size within the configured limit", e.expected());
        assertThrows(JsonParseException.class, () -> JqValues.parseStrict(tooBig, opts16));
        assertThrows(JsonParseException.class, () -> JqValues.parseDocumentStrict(tooBig, opts16));
        assertThrows(JsonParseException.class, () -> JqValues.parseDocumentStrict(utf8(tooBig), opts16));
        assertThrows(JsonParseException.class, () -> JqValues.strictCursor(utf8(tooBig), opts16));
        assertFalse(JqValues.strictValidate(utf8(tooBig), 0, 17, opts16));
        assertThrows(JsonParseException.class,
                () -> JqProgram.compile(".a").applyStrict(utf8(tooBig), opts16));
        assertChunkRejects(utf8(tooBig), opts16, "Record size exceeds maximum");
        assertChunkRejectsOneByteAtATime(utf8(tooBig), opts16, "Record size exceeds maximum");

        // Multi-byte UTF-8 String whose char length <= 16 but UTF-8 byte length > 16 fails
        String multiByte = "\"" + "\u00e9".repeat(8) + "\""; // 10 chars, 18 UTF-8 bytes
        assertEquals(10, multiByte.length());
        assertEquals(18, utf8(multiByte).length);
        assertThrows(JsonParseException.class, () -> JqValues.parseStrict(multiByte, opts16));
        assertThrows(JsonParseException.class, () -> JqValues.parseDocumentStrict(multiByte, opts16));

        // InputStream fail-fast: never drains an infinite stream past maxRecordSize + 1
        AtomicLong bytesRead = new AtomicLong();
        InputStream infinite = new InfiniteByteStream((byte) 'a', bytesRead);
        JsonParseException streamErr = assertThrows(JsonParseException.class,
                () -> JqValues.parseStrict(infinite, DEFAULTS.withMaxRecordSize(100)));
        assertEquals("Record size exceeds maximum", streamErr.reason());
        assertTrue(bytesRead.get() <= 101,
                "must fail fast without draining stream, read " + bytesRead.get());

        bytesRead.set(0);
        InputStream infiniteDoc = new InfiniteByteStream((byte) 'a', bytesRead);
        assertThrows(JsonParseException.class,
                () -> JqValues.parseDocumentStrict(infiniteDoc, DEFAULTS.withMaxRecordSize(100)));
        assertTrue(bytesRead.get() <= 101,
                "parseDocumentStrict(InputStream) read " + bytesRead.get());
    }

    @Test
    void maxRecordSizeStreamingNdjsonArrayAndLinesWithRecovery() throws Exception {
        ParseOptions opts16 = DEFAULTS.withMaxRecordSize(16);

        // NDJSON: multiple small records totaling > 16 bytes succeed when each record <= 16
        String ndjsonOk = "{\"a\":1}\n{\"a\":2}\n{\"a\":3}\n{\"a\":4}\n";
        assertTrue(utf8(ndjsonOk).length > 16);
        try (JsonStreamReader r = JqValues.streamStrict(new ByteArrayInputStream(utf8(ndjsonOk)), opts16)) {
            assertEquals(4, r.values().count());
        }

        // NDJSON: one record > 16 bytes fails
        String ndjsonBad = "{\"a\":1}\n{\"a\":\"0123456789\"}\n{\"a\":3}\n";
        try (JsonStreamReader r = JqValues.streamStrict(new ByteArrayInputStream(utf8(ndjsonBad)), opts16)) {
            assertNotNull(r.nextValue());
            JsonParseException err = assertThrows(JsonParseException.class, r::nextValue);
            assertEquals("Record size exceeds maximum", err.reason());
            assertEquals(2, err.line());
        }

        // Array stream: total array > 16 bytes succeeds when each element <= 16
        String arrOk = "[{\"a\":1},{\"a\":2},{\"a\":3},{\"a\":4}]";
        try (JsonStreamReader r = JqValues.streamArrayStrict(new ByteArrayInputStream(utf8(arrOk)), opts16)) {
            assertEquals(4, r.values().count());
        }

        // Array stream: oversized element fails
        String arrBad = "[{\"a\":1},{\"a\":\"0123456789\"}]";
        try (JsonStreamReader r = JqValues.streamArrayStrict(new ByteArrayInputStream(utf8(arrBad)), opts16)) {
            assertNotNull(r.nextValue());
            JsonParseException err = assertThrows(JsonParseException.class, r::nextValue);
            assertEquals("Record size exceeds maximum", err.reason());
        }

        // JSON Lines with LineErrorHandler recovery: oversized line (both within buffer and
        // spanning refills) is skipped in O(1) memory and subsequent lines parse cleanly!
        String lines = "{\"a\":1}\r\n"
                + "{\"big\":\"" + "x".repeat(200_000) + "\"}\n"
                + "{\"a\":\"12345678\"}\r\n"   // exact 16 bytes + CRLF -> valid!
                + "{\"a\":3}\n";
        List<Long> badLines = new ArrayList<>();
        List<JqValue> good = new ArrayList<>();
        try (JsonStreamReader r = new JsonStreamReader(
                new ByteArrayInputStream(utf8(lines)), opts16, JsonStreamReader.MODE_LINES, 16)) {
            r.values((lineNum, err) -> {
                badLines.add(lineNum);
                assertInstanceOf(JsonParseException.class, err);
                assertEquals("Record size exceeds maximum", ((JsonParseException) err).reason());
            }).forEach(good::add);
        }
        assertEquals(List.of(2L), badLines);
        assertEquals(3, good.size());
        assertEquals("{\"a\":1}", good.get(0).toJsonString());
        assertEquals("{\"a\":\"12345678\"}", good.get(1).toJsonString());
        assertEquals("{\"a\":3}", good.get(2).toJsonString());

        // Unclosed infinite JSON container in NDJSON stream fails fast without unbounded buffer growth
        AtomicLong streamRead = new AtomicLong();
        InputStream unclosed = new InputStream() {
            boolean first = true;

            @Override
            public int read() {
                streamRead.incrementAndGet();
                if (first) {
                    first = false;
                    return '{';
                }
                return '"';
            }

            @Override
            public int read(byte[] b, int off, int len) {
                int n = Math.min(len, 1024);
                for (int i = 0; i < n; i++) {
                    if (first) {
                        first = false;
                        b[off + i] = '{';
                    } else {
                        b[off + i] = 'a';
                    }
                }
                streamRead.addAndGet(n);
                return n;
            }
        };
        try (JsonStreamReader r = new JsonStreamReader(
                unclosed, DEFAULTS.withMaxRecordSize(1024), JsonStreamReader.MODE_VALUES, 256)) {
            JsonParseException err = assertThrows(JsonParseException.class, r::nextValue);
            assertEquals("Record size exceeds maximum", err.reason());
        }
        assertTrue(streamRead.get() <= 4096, "read too much from unclosed stream: " + streamRead.get());

        // JqProgram.applyStreamStrictToBytes enforces maxRecordSize on composable fast path too
        JqProgram prog = JqProgram.compile(".a");
        ByteOutput out = new ByteOutput(64);
        prog.applyStreamStrictToBytes(new ByteArrayInputStream(utf8(ndjsonOk)), opts16, out);
        assertEquals("1\n2\n3\n4", new String(out.toByteArray(), StandardCharsets.UTF_8));

        ByteOutput outBad = new ByteOutput(64);
        JsonParseException progErr = assertThrows(JsonParseException.class,
                () -> prog.applyStreamStrictToBytes(new ByteArrayInputStream(utf8(ndjsonBad)), opts16, outBad));
        assertEquals("Record size exceeds maximum", progErr.reason());
    }

    private static void assertChunkAccepts(byte[] bytes, ParseOptions opts) {
        JsonChunkReader r = JsonChunkReader.strict(opts, new JsonChunkReader.Handler() {});
        r.feed(bytes);
        r.end();
    }

    private static void assertChunkAcceptsOneByteAtATime(byte[] bytes, ParseOptions opts) {
        JsonChunkReader r = JsonChunkReader.strict(opts, new JsonChunkReader.Handler() {});
        for (int i = 0; i < bytes.length; i++) {
            r.feed(bytes, i, 1);
        }
        r.end();
    }

    private static void assertChunkRejects(byte[] bytes, ParseOptions opts, String expectedReason) {
        JsonChunkReader r = JsonChunkReader.strict(opts, new JsonChunkReader.Handler() {});
        JsonParseException e = assertThrows(JsonParseException.class, () -> {
            r.feed(bytes);
            r.end();
        });
        assertEquals(expectedReason, e.reason());
    }

    private static void assertChunkRejectsOneByteAtATime(byte[] bytes, ParseOptions opts, String expectedReason) {
        JsonChunkReader r = JsonChunkReader.strict(opts, new JsonChunkReader.Handler() {});
        JsonParseException e = assertThrows(JsonParseException.class, () -> {
            for (int i = 0; i < bytes.length; i++) {
                r.feed(bytes, i, 1);
            }
            r.end();
        });
        assertEquals(expectedReason, e.reason());
    }

    private static final class InfiniteByteStream extends InputStream {
        private final byte fill;
        private final AtomicLong readCount;

        InfiniteByteStream(byte fill, AtomicLong readCount) {
            this.fill = fill;
            this.readCount = readCount;
        }

        @Override
        public int read() {
            readCount.incrementAndGet();
            return fill & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = Math.min(len, 1024);
            java.util.Arrays.fill(b, off, off + n, fill);
            readCount.addAndGet(n);
            return n;
        }
    }
}
