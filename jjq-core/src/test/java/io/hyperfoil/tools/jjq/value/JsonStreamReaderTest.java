package io.hyperfoil.tools.jjq.value;

import io.hyperfoil.tools.jjq.evaluator.JqException;
import io.hyperfoil.tools.jjq.JqProgram;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class JsonStreamReaderTest {

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** InputStream that yields at most {@code maxChunk} bytes per read (and optionally 0 once). */
    private static final class ChunkedInputStream extends InputStream {
        private final byte[] data;
        private final int maxChunk;
        private final boolean injectZeroReads;
        private int pos;
        private int reads;
        boolean closed;

        ChunkedInputStream(byte[] data, int maxChunk, boolean injectZeroReads) {
            this.data = data;
            this.maxChunk = maxChunk;
            this.injectZeroReads = injectZeroReads;
        }

        @Override
        public int read() {
            return pos < data.length ? (data[pos++] & 0xFF) : -1;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (pos >= data.length) return -1;
            if (injectZeroReads && (++reads % 5 == 0)) return 0;
            int n = Math.min(Math.min(len, maxChunk), data.length - pos);
            System.arraycopy(data, pos, b, off, n);
            pos += n;
            return n;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    @Test
    void ndjsonAndConcatenatedValuesAcrossChunkSizesAndTinyBuffer() throws Exception {
        String stream = """
                {"id":1,"text":"hello \\"world\\" \\\\ end","emoji":"😀café"}
                {"id":2,"nested":{"a":[1,2,3],"b":"x".repeat}}
                [10,20,30]
                "standalone \\"quoted\\" string"
                -123.45e+6
                true false null
                {"back":1}{"to":2}[3][4]"a""b"
                """.replace("\"x\".repeat", "\"" + "x".repeat(120) + "\"");
        byte[] bytes = utf8(stream);
        List<JqValue> expected = JqValues.parseAll(bytes);
        assertEquals(14, expected.size());

        // Test 1-byte, 3-byte, 7-byte, and full chunks with tiny 16-byte initial buffer
        for (int chunk : new int[]{1, 3, 7, 13, bytes.length}) {
            var in = new ChunkedInputStream(bytes, chunk, chunk == 3);
            List<JqValue> actualValues = new ArrayList<>();
            try (var reader = new JsonStreamReader(in, null, false, 16)) {
                JqValue v;
                while ((v = reader.nextValue()) != null) {
                    actualValues.add(v);
                }
            }
            assertTrue(in.closed);
            assertEquals(expected, actualValues, "nextValue mismatch at chunk=" + chunk);
            // Verify deferred strings in early records were NOT corrupted by later refills
            assertEquals("hello \"world\" \\ end", actualValues.get(0).getField("text").stringValue());
            assertEquals("😀café", actualValues.get(0).getField("emoji").stringValue());

            // nextDocument + Stream<JqDocument> parity
            try (var reader = new JsonStreamReader(new ChunkedInputStream(bytes, chunk, false), null, false, 16)) {
                List<JqValue> docVals = reader.documents().map(JqDocument::toJqValue).toList();
                assertEquals(expected, docVals, "documents mismatch at chunk=" + chunk);
            }
        }

        // parseAll(InputStream) convenience does not close caller's stream
        var keepOpen = new ChunkedInputStream(bytes, 5, false);
        assertEquals(expected, JqValues.parseAll(keepOpen));
        assertFalse(keepOpen.closed);
    }

    @Test
    void emptyAndWhitespaceOnlyStreamsYieldZeroValues() throws Exception {
        for (String s : new String[]{"", "   \n\t\r  ", "\uFEFF", "\uFEFF   \n"}) {
            try (var r = JqValues.stream(new ByteArrayInputStream(utf8(s)))) {
                assertNull(r.nextValue());
                assertNull(r.nextDocument());
                assertNull(r.nextRawBytes());
            }
            try (var r = JqValues.streamStrict(new ByteArrayInputStream(utf8(s)))) {
                assertNull(r.nextValue());
            }
        }
    }

    @Test
    void bomPolicyHonoredAcrossOneByteReads() throws Exception {
        byte[] withBom = utf8("\uFEFF{\"a\":1}\n{\"a\":2}\n");
        ParseOptions strip = ParseOptions.defaults().withBomPolicy(ParseOptions.BomPolicy.STRIP);
        ParseOptions reject = ParseOptions.defaults().withBomPolicy(ParseOptions.BomPolicy.REJECT);

        try (var r = JqValues.streamStrict(new ChunkedInputStream(withBom, 1, false), strip)) {
            assertEquals(1L, r.nextValue().getField("a").longValue());
            assertEquals(2L, r.nextValue().getField("a").longValue());
            assertNull(r.nextValue());
        }

        try (var r = JqValues.streamStrict(new ChunkedInputStream(withBom, 1, false), reject)) {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, r::nextValue);
            assertTrue(ex.getMessage().contains("BOM"), ex.getMessage());
        }
    }

    @Test
    void strictOptionsAndMalformedStreamsFailCleanly() throws Exception {
        ParseOptions def = ParseOptions.defaults();
        ParseOptions keepLast = def.withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);

        // Duplicate key rejected under REJECT, collapsed under KEEP_LAST
        byte[] dup = utf8("{\"a\":1,\"a\":2}\n");
        try (var r = JqValues.streamStrict(new ByteArrayInputStream(dup), def)) {
            assertThrows(IllegalArgumentException.class, r::nextValue);
        }
        try (var r = JqValues.streamStrict(new ByteArrayInputStream(dup), keepLast)) {
            assertEquals(2L, r.nextValue().getField("a").longValue());
            assertNull(r.nextValue());
        }

        // maxDepth enforced during framing
        ParseOptions shallow = def.withMaxDepth(2);
        byte[] deep = utf8("{\"a\":{\"b\":{\"c\":1}}}");
        try (var r = JqValues.streamStrict(new ByteArrayInputStream(deep), shallow)) {
            assertThrows(IllegalArgumentException.class, r::nextValue);
        }

        // Unterminated container, unterminated string, and unexpected delimiters (issue #182)
        String[] bad = {"{\"a\":1", "\"unterminated", ":", "}", "]", ","};
        for (String s : bad) {
            try (var r = JqValues.stream(new ByteArrayInputStream(utf8(s)))) {
                assertThrows(IllegalArgumentException.class, r::nextValue, "Must fail: " + s);
            }
        }
    }

    @Test
    void topLevelArrayStreamingMatchesFullParseAcrossChunks() throws Exception {
        String json = " [ {\"id\":1,\"s\":\"a\\\"b\"}, [1,2], \"hi\", -4.5, true, false, null ] ";
        byte[] bytes = utf8(json);
        JqArray expected = (JqArray) JqValues.parseStrict(bytes);

        for (int chunk : new int[]{1, 4, 17, bytes.length}) {
            try (var r = new JsonStreamReader(new ChunkedInputStream(bytes, chunk, false),
                    ParseOptions.defaults(), true, 16)) {
                List<JqValue> elems = r.values().toList();
                assertEquals(expected.arrayValue(), elems, "array stream mismatch at chunk=" + chunk);
            }
        }

        // Empty array
        try (var r = JqValues.streamArrayStrict(new ByteArrayInputStream(utf8("  [  ]  ")))) {
            assertNull(r.nextValue());
        }

        // Strict rejects trailing comma and trailing garbage; lenient allows trailing comma
        byte[] trailingComma = utf8("[1, 2, ]");
        try (var r = JqValues.streamArrayStrict(new ByteArrayInputStream(trailingComma))) {
            assertEquals(1L, r.nextValue().longValue());
            assertEquals(2L, r.nextValue().longValue());
            assertThrows(IllegalArgumentException.class, r::nextValue);
        }
        try (var r = JqValues.streamArray(new ByteArrayInputStream(trailingComma))) {
            assertEquals(List.of(JqNumber.of(1), JqNumber.of(2)), r.values().toList());
        }

        byte[] trailingGarbage = utf8("[1] junk");
        try (var r = JqValues.streamArrayStrict(new ByteArrayInputStream(trailingGarbage))) {
            assertEquals(1L, r.nextValue().longValue());
            assertThrows(IllegalArgumentException.class, r::nextValue);
        }

        byte[] unterminated = utf8("[1, 2");
        try (var r = JqValues.streamArrayStrict(new ByteArrayInputStream(unterminated))) {
            assertEquals(1L, r.nextValue().longValue());
            assertEquals(2L, r.nextValue().longValue());
            assertThrows(IllegalArgumentException.class, r::nextValue);
        }

        try (var r = JqValues.streamArray(new ByteArrayInputStream(utf8("{\"not\":\"array\"}")))) {
            assertThrows(IllegalArgumentException.class, r::nextValue);
        }
    }

    @Test
    void forEachSliceAndStreamAutoClose() throws Exception {
        byte[] bytes = utf8("{\"k\":1}\n{\"k\":2}\n{\"k\":3}\n");
        var in = new ChunkedInputStream(bytes, 4, false);
        List<String> slices = new ArrayList<>();
        try (var r = new JsonStreamReader(in, null, false, 16)) {
            r.forEachSlice((buf, off, len) -> slices.add(new String(buf, off, len, StandardCharsets.UTF_8)));
        }
        assertTrue(in.closed);
        assertEquals(List.of("{\"k\":1}", "{\"k\":2}", "{\"k\":3}"), slices);

        // Stream.close() closes underlying InputStream
        AtomicBoolean closedFlag = new AtomicBoolean();
        InputStream tracked = new ByteArrayInputStream(bytes) {
            @Override
            public void close() throws IOException {
                closedFlag.set(true);
                super.close();
            }
        };
        try (var s = JqValues.stream(tracked).values()) {
            assertEquals(3, s.count());
        }
        assertTrue(closedFlag.get());
    }

    @Test
    void jqProgramApplyStreamAndArrayStream() throws Exception {
        String ndjson = """
                {"id":1,"name":"alice","tags":["a","b"],"ok":true}
                {"id":2,"name":"bob","tags":["c"],"ok":false}
                {"id":3,"name":"carol","tags":[],"ok":true}
                """;
        byte[] ndBytes = utf8(ndjson);

        // On-demand BytePathPlan shape over stream
        List<JqValue> names = new ArrayList<>();
        JqProgram.compile(".name").applyStream(new ChunkedInputStream(ndBytes, 7, false), names::add);
        assertEquals(List.of(JqString.of("alice"), JqString.of("bob"), JqString.of("carol")), names);

        // Strict TRUST_UNIQUE on-demand shape over stream
        ParseOptions tu = ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        List<JqValue> proj = new ArrayList<>();
        JqProgram.compile("{id, name}").applyStreamStrict(new ChunkedInputStream(ndBytes, 9, false), tu, proj::add);
        assertEquals(3, proj.size());
        assertEquals("{\"id\":2,\"name\":\"bob\"}", proj.get(1).toJsonString());

        // Multi-output VM query over stream (0, 1, or many outputs per record)
        List<JqValue> tags = new ArrayList<>();
        JqProgram.compile(".tags[]").applyStream(new ByteArrayInputStream(ndBytes), tags::add);
        assertEquals(List.of(JqString.of("a"), JqString.of("b"), JqString.of("c")), tags);

        // Select filtering per record
        List<JqValue> okIds = new ArrayList<>();
        JqProgram.compile("select(.ok) | .id").applyStreamStrict(
                new ByteArrayInputStream(ndBytes), ParseOptions.defaults(), okIds::add);
        assertEquals(List.of(JqNumber.of(1), JqNumber.of(3)), okIds);

        // Top-level JSON array streaming with JqProgram
        byte[] arrBytes = utf8("[{\"id\":10,\"v\":1},{\"id\":20,\"v\":2},{\"id\":30,\"v\":3}]");
        List<JqValue> ids = new ArrayList<>();
        JqProgram.compile(".id").applyArrayStream(new ChunkedInputStream(arrBytes, 5, false), ids::add);
        assertEquals(List.of(JqNumber.of(10), JqNumber.of(20), JqNumber.of(30)), ids);

        List<JqValue> strictIds = new ArrayList<>();
        JqProgram.compile(".id").applyArrayStreamStrict(new ChunkedInputStream(arrBytes, 5, false), tu, strictIds::add);
        assertEquals(ids, strictIds);
    }

    @Test
    void benchmarkArrayFixturesStreamElementByElementWithParity() throws Exception {
        Path bd = Path.of("../jjq-benchmark/src/main/resources/benchmark-data");
        for (String name : new String[]{"numbers-1mb.json", "strings-1mb.json"}) {
            Path p = bd.resolve(name);
            if (!Files.exists(p)) continue;
            byte[] bytes = Files.readAllBytes(p);
            JqArray expected = (JqArray) JqValues.parse(bytes);
            List<JqValue> streamed = new ArrayList<>(expected.size());
            try (var r = JqValues.streamArray(Files.newInputStream(p))) {
                JqValue v;
                while ((v = r.nextValue()) != null) streamed.add(v);
            }
            assertEquals(expected.size(), streamed.size(), "size mismatch: " + name);
            assertEquals(expected.get(0), streamed.get(0), "first mismatch: " + name);
            assertEquals(expected.get(expected.size() - 1), streamed.get(streamed.size() - 1), "last mismatch: " + name);
        }
    }

    @Test
    void reusesSchemaAndPromotesKeyShapesAcrossStreamRecords() throws Exception {
        // 1. Homogeneous NDJSON (lenient + strict REJECT/KEEP_LAST) promotes 1 KeyShape
        StringBuilder homog = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            homog.append("{\"id\":").append(i)
                 .append(",\"name\":\"user-").append(i)
                 .append("\",\"active\":true,\"score\":").append(i * 1.5)
                 .append(",\"k5\":1,\"k6\":2,\"k7\":3,\"k8\":4,\"k9\":5,\"k10\":6}\n");
        }
        byte[] homogBytes = utf8(homog.toString());
        List<JqValue> expected = JqValues.parseAll(homogBytes);

        try (var r = JqValues.stream(new ByteArrayInputStream(homogBytes))) {
            List<JqValue> actual = new ArrayList<>();
            JqValue v;
            while ((v = r.nextValue()) != null) actual.add(v);
            assertEquals(expected, actual);
            assertEquals(1, r.promotedShapeCount(), "lenient NDJSON must promote KeyShape across records");
            // Source length recorded per record for cache weighing / pre-sized serialization
            assertEquals(expected.get(0).estimatedSizeInBytes(), actual.get(0).estimatedSizeInBytes());
        }

        for (ParseOptions opts : new ParseOptions[]{
                ParseOptions.defaults(),
                ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST),
                ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE)
        }) {
            try (var r = JqValues.streamStrict(new ByteArrayInputStream(homogBytes), opts)) {
                List<JqValue> actual = new ArrayList<>();
                JqValue v;
                while ((v = r.nextValue()) != null) actual.add(v);
                assertEquals(expected, actual);
                assertEquals(1, r.promotedShapeCount(), "strict NDJSON must promote KeyShape: " + opts.duplicatePolicy());
            }
        }

        // 2. Multi-schema polymorphic NDJSON (shared key 0 "type", varying arities + shared 2-key prefix)
        StringBuilder multi = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            int k = i % 4;
            if (k == 0) multi.append("{\"type\":\"a\",\"x\":").append(i).append(",\"y\":1}\n");
            else if (k == 1) multi.append("{\"type\":\"b\",\"p\":1,\"q\":2,\"r\":3,\"s\":4,\"t\":").append(i).append("}\n");
            else if (k == 2) multi.append("{\"type\":\"c\",\"z\":").append(i).append("}\n");
            else multi.append("{\"type\":\"a\",\"x\":").append(i).append(",\"alt\":true,\"extra\":\"v\"}\n");
        }
        byte[] multiBytes = utf8(multi.toString());
        List<JqValue> multiExpected = JqValues.parseAll(multiBytes);
        try (var r = JqValues.stream(new ByteArrayInputStream(multiBytes))) {
            List<JqValue> actual = r.values().toList();
            assertEquals(multiExpected, actual);
            assertEquals(4, r.promotedShapeCount(), "polymorphic NDJSON must promote all 4 shapes");
        }
        try (var r = JqValues.streamStrict(new ByteArrayInputStream(multiBytes), ParseOptions.defaults())) {
            List<JqValue> actual = r.values().toList();
            assertEquals(multiExpected, actual);
            assertEquals(4, r.promotedShapeCount(), "strict polymorphic NDJSON must promote all 4 shapes");
        }
        // Duplicate key on a promoted polymorphic branch must still be caught in strict REJECT
        byte[] polyDup = utf8(multi + "{\"type\":\"b\",\"p\":1,\"p\":2}\n");
        try (var r = JqValues.streamStrict(new ByteArrayInputStream(polyDup), ParseOptions.defaults())) {
            for (int i = 0; i < 20; i++) assertNotNull(r.nextValue());
            assertThrows(IllegalArgumentException.class, r::nextValue);
        }

        // 3. Top-level array streaming promotes KeyShape across elements
        StringBuilder arr = new StringBuilder("[");
        for (int i = 0; i < 8; i++) {
            if (i > 0) arr.append(',');
            arr.append("{\"id\":").append(i).append(",\"label\":\"item-").append(i).append("\"}");
        }
        arr.append(']');
        try (var r = JqValues.streamArrayStrict(new ByteArrayInputStream(utf8(arr.toString())))) {
            int count = 0;
            while (r.nextValue() != null) count++;
            assertEquals(8, count);
            assertEquals(1, r.promotedShapeCount(), "array stream must promote KeyShape across elements");
        }
    }

    @Test
    void deferredStringsRemainIsolatedAfterRefillsAndClose() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            sb.append("{\"id\":").append(i)
              .append(",\"clean\":\"").append("payload-").append(i).append("-").append("x".repeat(40))
              .append("\",\"esc\":\"line\\n").append(i).append("\\\"quoted\\\"\\\\end\"}\n");
        }
        byte[] bytes = utf8(sb.toString());
        List<JqValue> retained = new ArrayList<>();
        // Force frequent buffer compaction and growth with tiny 16-byte buffer + 5-byte chunks
        try (var r = new JsonStreamReader(new ChunkedInputStream(bytes, 5, true), null, false, 16)) {
            JqValue v;
            while ((v = r.nextValue()) != null) {
                retained.add(v);
            }
            assertEquals(1, r.promotedShapeCount());
        }
        // Materialize deferred strings ONLY after reader is fully drained and closed
        assertEquals(20, retained.size());
        for (int i = 0; i < 20; i++) {
            JqValue v = retained.get(i);
            assertEquals(i, v.getField("id").longValue());
            assertEquals("payload-" + i + "-" + "x".repeat(40), v.getField("clean").stringValue());
            assertEquals("line\n" + i + "\"quoted\"\\end", v.getField("esc").stringValue());
        }
    }

    @Test
    void strictChecksHoldAfterKeyShapePromotion() throws Exception {
        // Promote KeyShape on 5 valid records, then feed duplicate key / invalid UTF-8 / lone surrogate
        String valid5 = "{\"a\":1,\"b\":2}\n".repeat(5);

        byte[] dupAfterPromote = utf8(valid5 + "{\"a\":1,\"a\":2}\n");
        try (var r = JqValues.streamStrict(new ByteArrayInputStream(dupAfterPromote), ParseOptions.defaults())) {
            for (int i = 0; i < 5; i++) assertNotNull(r.nextValue());
            assertEquals(1, r.promotedShapeCount());
            assertThrows(IllegalArgumentException.class, r::nextValue, "duplicate key must still fail after promotion");
        }
        ParseOptions keepLast = ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        try (var r = JqValues.streamStrict(new ByteArrayInputStream(dupAfterPromote), keepLast)) {
            for (int i = 0; i < 5; i++) assertNotNull(r.nextValue());
            assertEquals(1, r.promotedShapeCount());
            JqValue last = r.nextValue();
            assertEquals(2L, last.getField("a").longValue());
            assertNull(r.nextValue());
        }

        // LoneSurrogatePolicy.REPLACE must stay active after promotion (values and keys)
        ParseOptions replace = ParseOptions.defaults()
                .withLoneSurrogatePolicy(ParseOptions.LoneSurrogatePolicy.REPLACE);
        byte[] loneAfterPromote = utf8(valid5 + "{\"a\":\"\\uD800\",\"b\":2}\n{\"\\uD83D\":1,\"b\":2}\n");
        try (var r = JqValues.streamStrict(new ByteArrayInputStream(loneAfterPromote), replace)) {
            for (int i = 0; i < 5; i++) assertNotNull(r.nextValue());
            assertEquals(1, r.promotedShapeCount());
            JqValue loneVal = r.nextValue();
            assertEquals("\uFFFD", loneVal.getField("a").stringValue());
            JqValue loneKey = r.nextValue();
            assertEquals(1L, loneKey.getField("\uFFFD").longValue());
            assertEquals(2L, loneKey.getField("b").longValue());
        }

        // Trailing garbage on a framed scalar must fail strict parse after promotion
        byte[] badScalarAfterPromote = utf8(valid5 + "123abc\n");
        try (var r = JqValues.streamStrict(new ByteArrayInputStream(badScalarAfterPromote), ParseOptions.defaults())) {
            for (int i = 0; i < 5; i++) assertNotNull(r.nextValue());
            assertThrows(IllegalArgumentException.class, r::nextValue);
        }
    }

    @Test
    void escapeAndSwarWordBoundaryFramingAcrossChunkSizes() throws Exception {
        // Place \" and \\" across every modulo-8 offset in both containers and standalone strings
        StringBuilder sb = new StringBuilder();
        for (int pad = 0; pad <= 10; pad++) {
            String p = "a".repeat(pad);
            sb.append("{\"k\":\"").append(p).append("\\\"}\\\"\",\"e\":\"").append(p).append("\\\\\"}\n");
            sb.append('"').append(p).append("\\\"mid\\\\\"").append('\n');
        }
        sb.append("1234567890 true false null -0.5e2\n");
        byte[] bytes = utf8(sb.toString());
        List<JqValue> expected = JqValues.parseAll(bytes);

        for (int chunk : new int[]{1, 2, 3, 7, 8, 9, 16, bytes.length}) {
            try (var r = new JsonStreamReader(new ChunkedInputStream(bytes, chunk, false),
                    ParseOptions.defaults(), false, 16)) {
                List<JqValue> actual = r.values().toList();
                assertEquals(expected, actual, "escape framing mismatch at chunk=" + chunk);
            }
        }
    }

    @Test
    void jqProgramIdentityStreamUsesReusedReader() throws Exception {
        String ndjson = "{\"id\":1,\"k\":\"a\"}\n".repeat(6);
        byte[] bytes = utf8(ndjson);
        List<JqValue> expected = JqValues.parseAll(bytes);

        List<JqValue> lenientOut = new ArrayList<>();
        JqProgram.compile(".").applyStream(new ByteArrayInputStream(bytes), lenientOut::add);
        assertEquals(expected, lenientOut);

        List<JqValue> strictOut = new ArrayList<>();
        JqProgram.compile(".").applyStreamStrict(
                new ByteArrayInputStream(bytes), ParseOptions.defaults(), strictOut::add);
        assertEquals(expected, strictOut);
    }

    @Test
    void streamLinesStrictRecoversFromTornLineAndReportsLineNumbers() throws Exception {
        // Exact reproducer from issue #345
        String log = "{\"n\":1}\n{\"n\":2,\"s\":\"cut he\n{\"n\":3}\n{\"n\":4}\n";
        byte[] bytes = utf8(log);

        // nextValue() recovery + currentLineNumber()
        try (var reader = JqValues.streamLinesStrict(new ByteArrayInputStream(bytes))) {
            assertEquals(0L, reader.currentLineNumber());
            assertEquals(1L, reader.nextValue().getField("n").longValue());
            assertEquals(1L, reader.currentLineNumber());

            IllegalArgumentException err = assertThrows(IllegalArgumentException.class, reader::nextValue);
            assertEquals(2L, reader.currentLineNumber());
            assertTrue(err.getMessage().contains("at line 2,"), err.getMessage());

            assertEquals(3L, reader.nextValue().getField("n").longValue());
            assertEquals(3L, reader.currentLineNumber());
            assertEquals(4L, reader.nextValue().getField("n").longValue());
            assertEquals(4L, reader.currentLineNumber());
            assertNull(reader.nextValue());
        }

        // nextDocument() recovery
        try (var reader = JqValues.streamLinesStrict(new ByteArrayInputStream(bytes))) {
            assertEquals(1L, reader.nextDocument().toJqValue().getField("n").longValue());
            IllegalArgumentException err = assertThrows(IllegalArgumentException.class, reader::nextDocument);
            assertEquals(2L, reader.currentLineNumber());
            assertTrue(err.getMessage().contains("at line 2,"), err.getMessage());
            assertEquals(3L, reader.nextDocument().toJqValue().getField("n").longValue());
            assertEquals(4L, reader.nextDocument().toJqValue().getField("n").longValue());
            assertNull(reader.nextDocument());
        }

        // Stream<JqValue> and Stream<JqDocument> with LineErrorHandler
        List<Long> valErrLines = new ArrayList<>();
        try (var reader = JqValues.streamLinesStrict(new ByteArrayInputStream(bytes))) {
            List<Long> ids = reader.values((line, e) -> {
                assertTrue(e.getMessage().contains("at line " + line + ","), e.getMessage());
                valErrLines.add(line);
            }).map(v -> v.getField("n").longValue()).toList();
            assertEquals(List.of(1L, 3L, 4L), ids);
            assertEquals(List.of(2L), valErrLines);
        }

        List<Long> docErrLines = new ArrayList<>();
        try (var reader = JqValues.streamLinesStrict(new ByteArrayInputStream(bytes))) {
            List<Long> ids = reader.documents((line, e) -> docErrLines.add(line))
                    .map(d -> d.toJqValue().getField("n").longValue()).toList();
            assertEquals(List.of(1L, 3L, 4L), ids);
            assertEquals(List.of(2L), docErrLines);
        }
    }

    @Test
    void streamLinesStrictHandlesAllFailureKindsBlankLinesCrlfAndChunkSplits() throws Exception {
        // Line numbers:
        // 1: {"n":1}
        // 2: (blank)
        // 3:   \t\r  (whitespace-only CRLF)
        // 4:   {"n":oops}   -> column 8
        // 5: {"n":2,"a":1,"a":2}  (duplicate key)
        // 6: {"a":1}{"b":2}  (two JSON values on one line -> trailing content)
        // 7: {"n":3}\r\n  (CRLF valid)
        // 8: [1,2   (torn array)
        // 9: }      (stray closing brace)
        // 10: {"n":4,"pad":"xxx..."} (long line exceeding 16B initial buffer)
        // 11: {"n":5} (no trailing newline at EOF)
        String longVal = "x".repeat(80);
        String log = "{\"n\":1}\n"
                + "\n"
                + "   \t\r\n"
                + "  {\"n\":oops}\n"
                + "{\"n\":2,\"a\":1,\"a\":2}\n"
                + "{\"a\":1}{\"b\":2}\n"
                + "{\"n\":3}\r\n"
                + "[1,2\n"
                + "}\n"
                + "{\"n\":4,\"pad\":\"" + longVal + "\"}\n"
                + "{\"n\":5}";
        byte[] bytes = utf8(log);

        for (int chunk : new int[]{1, 2, 3, 7, 13, bytes.length}) {
            List<Long> okIds = new ArrayList<>();
            List<Long> errLines = new ArrayList<>();
            List<String> errMsgs = new ArrayList<>();
            try (var reader = new JsonStreamReader(
                    new ChunkedInputStream(bytes, chunk, chunk == 3),
                    ParseOptions.defaults(), JsonStreamReader.MODE_LINES, 16)) {
                while (true) {
                    try {
                        JqValue v = reader.nextValue();
                        if (v == null) break;
                        okIds.add(v.getField("n").longValue());
                    } catch (IllegalArgumentException e) {
                        errLines.add(reader.currentLineNumber());
                        errMsgs.add(e.getMessage());
                    }
                }
            }
            assertEquals(List.of(1L, 3L, 4L, 5L), okIds, "okIds chunk=" + chunk);
            assertEquals(List.of(4L, 5L, 6L, 8L, 9L), errLines, "errLines chunk=" + chunk);
            assertTrue(errMsgs.get(0).contains("at line 4, column 8"), errMsgs.get(0));
            assertTrue(errMsgs.get(1).contains("at line 5,"), errMsgs.get(1));
            assertTrue(errMsgs.get(2).contains("at line 6, column 8"), errMsgs.get(2));
            assertTrue(errMsgs.get(3).contains("at line 8,"), errMsgs.get(3));
            assertTrue(errMsgs.get(4).contains("at line 9, column 1"), errMsgs.get(4));
        }

        // Invalid UTF-8, NUL policy, maxDepth, and torn EOF without trailing newline
        byte[] rawMixed = concat(
                utf8("{\"n\":1}\n"),
                new byte[]{'{', '"', 's', '"', ':', '"', (byte) 0xFF, '"', '}', '\n'},
                new byte[]{'{', '"', 's', '"', ':', '"', 0x00, '"', '}', '\n'},
                utf8("{\"a\":{\"b\":{\"c\":1}}}\n"),
                utf8("{\"n\":9}\n"),
                utf8("{\"n\":10,\"s\":\"eof-cut"));
        ParseOptions strictOpts = ParseOptions.defaults()
                .withNulPolicy(ParseOptions.NulPolicy.REJECT)
                .withMaxDepth(2);
        List<Long> good = new ArrayList<>();
        List<Long> bad = new ArrayList<>();
        try (var reader = JqValues.streamLinesStrict(new ByteArrayInputStream(rawMixed), strictOpts)) {
            reader.values((line, e) -> {
                assertTrue(e.getMessage().contains("at line " + line + ","), e.getMessage());
                bad.add(line);
            }).forEach(v -> good.add(v.getField("n").longValue()));
        }
        assertEquals(List.of(1L, 9L), good);
        assertEquals(List.of(2L, 3L, 4L, 6L), bad);
    }

    @Test
    void streamLinesBomEmptyAndKeyShapeReuseAfterError() throws Exception {
        // Empty / blank-only inputs
        for (String empty : new String[]{"", "\n\n", "  \t\r\n \r", "\uFEFF", "\uFEFF  \n"}) {
            try (var r = JqValues.streamLinesStrict(new ByteArrayInputStream(utf8(empty)))) {
                assertNull(r.nextValue());
                assertEquals(0L, r.currentLineNumber());
            }
            try (var r = JqValues.streamLines(new ByteArrayInputStream(utf8(empty)))) {
                assertNull(r.nextValue());
                assertEquals(0L, r.currentLineNumber());
            }
        }

        // BOM STRIP across 1-byte chunks (both inline and BOM-only line 1)
        byte[] bomInline = utf8("\uFEFF{\"n\":1}\n{\"n\":2}\n");
        try (var r = JqValues.streamLinesStrict(new ChunkedInputStream(bomInline, 1, false))) {
            assertEquals(1L, r.nextValue().getField("n").longValue());
            assertEquals(1L, r.currentLineNumber());
            assertEquals(2L, r.nextValue().getField("n").longValue());
            assertEquals(2L, r.currentLineNumber());
            assertNull(r.nextValue());
        }
        byte[] bomOwnLine = utf8("\uFEFF\n{\"n\":2}\n");
        try (var r = JqValues.streamLinesStrict(new ChunkedInputStream(bomOwnLine, 1, false))) {
            assertEquals(2L, r.nextValue().getField("n").longValue());
            assertEquals(2L, r.currentLineNumber());
            assertNull(r.nextValue());
        }

        // BOM REJECT consumes line 1 and continues cleanly on line 2 across all APIs
        ParseOptions rejectBom = ParseOptions.defaults().withBomPolicy(ParseOptions.BomPolicy.REJECT);
        try (var r = JqValues.streamLinesStrict(new ChunkedInputStream(bomInline, 1, false), rejectBom)) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, r::nextValue);
            assertEquals(1L, r.currentLineNumber());
            assertTrue(e.getMessage().contains("BOM") && e.getMessage().contains("at line 1, column 1"),
                    e.getMessage());
            assertEquals(2L, r.nextValue().getField("n").longValue());
            assertEquals(2L, r.currentLineNumber());
            assertNull(r.nextValue());
        }

        // KeyShape promotion followed by mid-nested-object torn line keeps reader state intact
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            sb.append("{\"id\":").append(i).append(",\"msg\":\"ok-").append(i).append("\"}\n");
        }
        sb.append("{\"id\":6,\"nested\":{\"a\":1,\"b\":\"torn\n");
        for (int i = 7; i < 10; i++) {
            sb.append("{\"id\":").append(i).append(",\"msg\":\"ok-").append(i).append("\"}\n");
        }
        List<Long> ids = new ArrayList<>();
        List<Long> errs = new ArrayList<>();
        try (var r = JqValues.streamLinesStrict(new ByteArrayInputStream(utf8(sb.toString())))) {
            while (true) {
                try {
                    JqValue v = r.nextValue();
                    if (v == null) break;
                    ids.add(v.getField("id").longValue());
                } catch (IllegalArgumentException e) {
                    errs.add(r.currentLineNumber());
                }
            }
            assertTrue(r.promotedShapeCount() >= 1);
        }
        assertEquals(List.of(0L, 1L, 2L, 3L, 4L, 5L, 7L, 8L, 9L), ids);
        assertEquals(List.of(7L), errs);

        // Non-line-delimited readers reject LineErrorHandler recovery upfront
        try (var r = JqValues.streamStrict(new ByteArrayInputStream(utf8("{\"a\":1}\n")))) {
            assertThrows(IllegalStateException.class, () -> r.values((l, e) -> {}));
            assertThrows(IllegalStateException.class, () -> r.documents((l, e) -> {}));
            assertThrows(IllegalStateException.class, () -> r.forEachSlice((d, o, len) -> {}, (l, e) -> {}));
        }
    }

    @Test
    void jqProgramApplyLineStreamAndToBytesWithErrorCallback() throws Exception {
        // Damaged line 1, valid line 2, torn line 3, duplicate-key line 4, valid line 5
        String log = "{\"n\":bad}\n"
                + "{\"n\":2,\"k\":\"two\"}\n"
                + "{\"n\":3,\"k\":\"cut he\n"
                + "{\"n\":4,\"k\":\"a\",\"k\":\"b\"}\n"
                + "{\"n\":5,\"k\":\"five\"}\n";
        byte[] bytes = utf8(log);
        ParseOptions strictReject = ParseOptions.defaults();
        ParseOptions strictTrust = strictReject.withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        ParseOptions strictKeepLast = strictReject.withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);

        // Test identity, single-walk path, composable projection, and VM-only programs
        for (String filter : new String[]{".", ".n", "{n, k}", ".n + 10"}) {
            JqProgram prog = JqProgram.compile(filter);

            // applyLineStreamStrict with REJECT: lines 1, 3, 4 fail; lines 2, 5 emit
            List<JqValue> outVals = new ArrayList<>();
            List<Long> errLines = new ArrayList<>();
            prog.applyLineStreamStrict(new ByteArrayInputStream(bytes), strictReject, outVals::add, (line, e) -> {
                assertTrue(e.getMessage().contains("at line " + line + ","), e.getMessage());
                errLines.add(line);
            });
            assertEquals(2, outVals.size(), "filter=" + filter);
            assertEquals(List.of(1L, 3L, 4L), errLines, "filter=" + filter);

            // applyLineStreamStrictToBytes with REJECT: exact byte output with no leading \n
            ByteOutput outBytes = new ByteOutput(64);
            List<Long> byteErrLines = new ArrayList<>();
            prog.applyLineStreamStrictToBytes(new ByteArrayInputStream(bytes), strictReject, outBytes,
                    (line, e) -> {
                        assertTrue(e.getMessage().contains("at line " + line + ","), e.getMessage());
                        byteErrLines.add(line);
                    });
            assertEquals(List.of(1L, 3L, 4L), byteErrLines, "bytes filter=" + filter);
            String expectedBytes = outVals.get(0).toJsonString() + "\n" + outVals.get(1).toJsonString();
            assertEquals(expectedBytes, new String(outBytes.toByteArray(), StandardCharsets.UTF_8),
                    "bytes match filter=" + filter);

            // Fail-fast overload without callback stops on line 1
            IllegalArgumentException ff = assertThrows(IllegalArgumentException.class,
                    () -> prog.applyLineStreamStrict(new ByteArrayInputStream(bytes), strictReject, v -> {}));
            assertTrue(ff.getMessage().contains("at line 1,"), ff.getMessage());
            IllegalArgumentException ffBytes = assertThrows(IllegalArgumentException.class,
                    () -> prog.applyLineStreamStrictToBytes(
                            new ByteArrayInputStream(bytes), strictReject, new ByteOutput(64)));
            assertTrue(ffBytes.getMessage().contains("at line 1,"), ffBytes.getMessage());
        }

        // TRUST_UNIQUE and KEEP_LAST accept line 4 (duplicate key) while still skipping lines 1 & 3
        JqProgram proj = JqProgram.compile("{n, k}");
        for (ParseOptions opts : new ParseOptions[]{strictTrust, strictKeepLast}) {
            List<JqValue> vals = new ArrayList<>();
            List<Long> errs = new ArrayList<>();
            proj.applyLineStreamStrict(new ByteArrayInputStream(bytes), opts, vals::add, (l, e) -> errs.add(l));
            assertEquals(3, vals.size());
            assertEquals(List.of(1L, 3L), errs);

            ByteOutput out = new ByteOutput(64);
            List<Long> bErrs = new ArrayList<>();
            proj.applyLineStreamStrictToBytes(new ByteArrayInputStream(bytes), opts, out, (l, e) -> bErrs.add(l));
            assertEquals(List.of(1L, 3L), bErrs);
            assertEquals(3, new String(out.toByteArray(), StandardCharsets.UTF_8).split("\n").length);
        }

        // BOM REJECT in applyLineStreamStrict and applyLineStreamStrictToBytes skips line 1 and emits line 2
        byte[] bomLines = utf8("\uFEFF{\"n\":1}\n{\"n\":2}\n");
        ParseOptions rejectBom = strictReject.withBomPolicy(ParseOptions.BomPolicy.REJECT);
        List<Long> bomOut = new ArrayList<>();
        List<Long> bomErrs = new ArrayList<>();
        JqProgram.compile(".n").applyLineStreamStrict(new ByteArrayInputStream(bomLines), rejectBom,
                v -> bomOut.add(v.longValue()), (l, e) -> bomErrs.add(l));
        assertEquals(List.of(2L), bomOut);
        assertEquals(List.of(1L), bomErrs);

        ByteOutput bomBytesOut = new ByteOutput(32);
        List<Long> bomBytesErrs = new ArrayList<>();
        JqProgram.compile(".n").applyLineStreamStrictToBytes(new ByteArrayInputStream(bomLines), rejectBom,
                bomBytesOut, (l, e) -> bomBytesErrs.add(l));
        assertEquals("2", new String(bomBytesOut.toByteArray(), StandardCharsets.UTF_8));
        assertEquals(List.of(1L), bomBytesErrs);

        // Throwing from onError aborts immediately (does not process later lines)
        List<Long> seenBeforeAbort = new ArrayList<>();
        IllegalArgumentException aborted = assertThrows(IllegalArgumentException.class,
                () -> JqProgram.compile(".n").applyLineStreamStrict(
                        new ByteArrayInputStream(utf8("{\"n\":1}\n{\"n\":cut\n{\"n\":3}\n")),
                        strictReject,
                        v -> seenBeforeAbort.add(v.longValue()),
                        (l, e) -> { throw e; }));
        assertEquals(List.of(1L), seenBeforeAbort);
        assertTrue(aborted.getMessage().contains("at line 2,"), aborted.getMessage());

        // User IllegalArgumentException from output consumer is NOT routed to onError
        AtomicBoolean errCalled = new AtomicBoolean();
        IllegalArgumentException userErr = assertThrows(IllegalArgumentException.class,
                () -> JqProgram.compile(".n").applyLineStreamStrict(
                        new ByteArrayInputStream(utf8("{\"n\":1}\n{\"n\":2}\n")),
                        strictReject,
                        v -> { throw new IllegalArgumentException("caller boom"); },
                        (l, e) -> errCalled.set(true)));
        assertEquals("caller boom", userErr.getMessage());
        assertFalse(errCalled.get());

        // JqException from filter execution is NOT routed to onError
        AtomicBoolean jqErrCalled = new AtomicBoolean();
        assertThrows(JqException.class,
                () -> JqProgram.compile("error(\"bad val\")").applyLineStreamStrict(
                        new ByteArrayInputStream(utf8("{\"n\":1}\n")),
                        strictReject,
                        v -> {},
                        (l, e) -> jqErrCalled.set(true)));
        assertFalse(jqErrCalled.get());

        // Lenient applyLineStream and applyLineStreamToBytes
        byte[] lenientLines = utf8("\n{\"n\":1}\r\n\n{\"n\":2}\n");
        List<Long> lenVals = new ArrayList<>();
        JqProgram.compile(".n").applyLineStream(new ByteArrayInputStream(lenientLines),
                v -> lenVals.add(v.longValue()), (l, e) -> fail("unexpected error: " + e));
        assertEquals(List.of(1L, 2L), lenVals);

        ByteOutput lenBytes = new ByteOutput(32);
        JqProgram.compile(".n").applyLineStreamToBytes(new ByteArrayInputStream(lenientLines),
                lenBytes, (l, e) -> fail("unexpected error: " + e));
        assertEquals("1\n2", new String(lenBytes.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test
    void midStreamBomRejectedAndArrayStreamEnforcesExactMaxDepth() throws Exception {
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

        // Leading BOM still strips cleanly under default BomPolicy.STRIP
        byte[] leadBom = concat(bom, utf8("{\"a\":1}\n{\"a\":2}\n"));
        try (var reader = JqValues.streamStrict(new ByteArrayInputStream(leadBom))) {
            assertEquals(1L, reader.nextValue().getField("a").longValue());
            assertEquals(2L, reader.nextValue().getField("a").longValue());
            assertNull(reader.nextValue());
        }

        // Mid-stream BOM must throw (never strip into phantom JqNull.NULL)
        byte[] midBomDoc = concat(utf8("{\"a\":1}\n"), bom, utf8("{\"a\":2}\n"));
        try (var reader = JqValues.streamStrict(new ByteArrayInputStream(midBomDoc))) {
            assertEquals(1L, reader.nextValue().getField("a").longValue());
            assertThrows(JsonParseException.class, reader::nextValue);
        }
        byte[] midBomOnly = concat(utf8("{\"a\":1}\n"), bom);
        try (var reader = JqValues.streamStrict(new ByteArrayInputStream(midBomOnly))) {
            assertEquals(1L, reader.nextValue().getField("a").longValue());
            assertThrows(JsonParseException.class, reader::nextValue);
        }
        byte[] midBomArray = concat(utf8("[1,"), bom, utf8("2]"));
        try (var reader = JqValues.streamArrayStrict(new ByteArrayInputStream(midBomArray))) {
            assertEquals(1L, reader.nextValue().longValue());
            assertThrows(JsonParseException.class, reader::nextValue);
        }
        try (var reader = JqValues.streamLinesStrict(new ByteArrayInputStream(midBomDoc))) {
            assertEquals(1L, reader.nextValue().getField("a").longValue());
            assertThrows(JsonParseException.class, reader::nextValue);
        }
        assertThrows(JsonParseException.class, () ->
                JqProgram.compile(".a").applyStreamStrict(
                        new ByteArrayInputStream(midBomDoc), ParseOptions.defaults(), v -> {}));
        assertThrows(JsonParseException.class, () ->
                JqProgram.compile(".a").applyStreamStrictToBytes(
                        new ByteArrayInputStream(midBomDoc), ParseOptions.defaults(), new ByteOutput(32)));
        assertThrows(JsonParseException.class, () ->
                JqProgram.compile(".a").applyLineStreamStrict(
                        new ByteArrayInputStream(midBomDoc), ParseOptions.defaults(), v -> {}));
        assertThrows(JsonParseException.class, () ->
                JqProgram.compile(".a").applyLineStreamStrictToBytes(
                        new ByteArrayInputStream(midBomDoc), ParseOptions.defaults(), new ByteOutput(32)));

        // Top-level array stream counts the enclosing '[' toward maxDepth
        ParseOptions depth1 = ParseOptions.defaults().withMaxDepth(1);
        try (var reader = JqValues.streamArrayStrict(
                new ByteArrayInputStream(utf8("[1, \"a\", true, null]")), depth1)) {
            assertEquals(4, reader.values().count());
        }
        for (String tooDeep1 : new String[]{"[{}]", "[[]]"}) {
            assertThrows(JsonParseException.class, () -> {
                try (var reader = JqValues.streamArrayStrict(
                        new ByteArrayInputStream(utf8(tooDeep1)), depth1)) {
                    reader.nextValue();
                }
            }, tooDeep1);
        }

        ParseOptions depth2 = ParseOptions.defaults().withMaxDepth(2);
        try (var reader = JqValues.streamArrayStrict(
                new ByteArrayInputStream(utf8("[{\"a\":1}, [2]]")), depth2)) {
            assertEquals(2, reader.values().count());
        }
        for (String tooDeep2 : new String[]{"[{\"a\":{\"b\":1}}]", "[[[]]]"}) {
            assertThrows(JsonParseException.class, () -> {
                try (var reader = JqValues.streamArrayStrict(
                        new ByteArrayInputStream(utf8(tooDeep2)), depth2)) {
                    reader.nextValue();
                }
            }, tooDeep2);
        }

        // Pull-based zero-copy nextSlice() across values, array, and lines modes
        byte[] multi = utf8("{\"a\":1}\n{\"a\":2}\n{\"a\":3}\n");
        try (var reader = JqValues.streamStrict(new ByteArrayInputStream(multi))) {
            List<String> seen = new ArrayList<>();
            while (reader.nextSlice()) {
                seen.add(new String(reader.sliceBuffer(), reader.sliceOffset(),
                        reader.sliceLength(), StandardCharsets.UTF_8));
                assertArrayEquals(
                        seen.get(seen.size() - 1).getBytes(StandardCharsets.UTF_8),
                        reader.copyCurrentSlice());
            }
            assertEquals(List.of("{\"a\":1}", "{\"a\":2}", "{\"a\":3}"), seen);
        }
        try (var reader = JqValues.streamLinesStrict(new ByteArrayInputStream(multi))) {
            int count = 0;
            while (reader.nextSlice()) {
                count++;
                assertEquals(count, reader.currentLineNumber());
                assertEquals("{\"a\":" + count + "}",
                        new String(reader.sliceBuffer(), reader.sliceOffset(),
                                reader.sliceLength(), StandardCharsets.UTF_8));
            }
            assertEquals(3, count);
        }
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        byte[] out = new byte[total];
        int pos = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, pos, p.length);
            pos += p.length;
        }
        return out;
    }
}
