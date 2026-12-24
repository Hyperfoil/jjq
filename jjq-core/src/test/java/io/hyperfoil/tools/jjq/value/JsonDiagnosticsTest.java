package io.hyperfoil.tools.jjq.value;

import io.hyperfoil.tools.jjq.JqProgram;
import io.hyperfoil.tools.jjq.evaluator.JqException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted cold-path parse diagnostics tests (issue #316): exact 1-based
 * line/code-point column, expected/offending token, capped snippets, and
 * stream/fromjson/CLI-style message propagation.
 */
class JsonDiagnosticsTest {

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static IllegalArgumentException strictFail(String json) {
        return assertThrows(IllegalArgumentException.class, () -> JqValues.parseStrict(utf8(json)));
    }

    private static IllegalArgumentException tapeStrictFail(String json) {
        return assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseDocumentStrict(utf8(json)));
    }

    @Test
    void multilineAndUtf8ColumnsUseCodePoints() {
        IllegalArgumentException multiline = strictFail("[\n  \"é😀\",\n  @\n]");
        assertTrue(multiline.getMessage().contains("at line 3, column 3"), multiline.getMessage());
        assertTrue(multiline.getMessage().contains("expected a valid JSON number"), multiline.getMessage());
        assertTrue(multiline.getMessage().contains("found '@'"), multiline.getMessage());

        IllegalArgumentException multi = strictFail("{\n  \"a\": [1, 2}\n}");
        assertTrue(multi.getMessage().contains("at line 2, column 13"), multi.getMessage());
        assertTrue(multi.getMessage().contains("expected ',' or ']'"), multi.getMessage());
        assertTrue(multi.getMessage().contains("found '}'"), multi.getMessage());

        // é + 😀 are 1 code point each; byte columns would be 4 larger.
        IllegalArgumentException utf8 = strictFail("{\"a\":\"é😀\", \"x\": }");
        assertTrue(utf8.getMessage().contains("at line 1, column 17"), utf8.getMessage());
        assertTrue(utf8.getMessage().contains("found '}'"), utf8.getMessage());

        IllegalArgumentException literal = strictFail("{\"café\": 1,\n \"x\": tru\n}");
        assertTrue(literal.getMessage().contains("at line 2, column 7"), literal.getMessage());
        assertTrue(literal.getMessage().contains("expected 'true'"), literal.getMessage());
        assertTrue(literal.getMessage().contains("found 'tru'"), literal.getMessage());
    }

    @Test
    void truncatedTrailingAndHugeInputsAreAccurateAndCapped() {
        IllegalArgumentException array = strictFail("[1, 2");
        assertEquals("Unterminated array at line 1, column 6: expected ']' but found end of input",
                array.getMessage());

        IllegalArgumentException string = strictFail("\"unterminated");
        assertEquals("Unterminated string at line 1, column 14: expected '\"' but found end of input",
                string.getMessage());

        IllegalArgumentException trailing = strictFail("{}\n trailing");
        assertEquals("Unexpected trailing content after JSON value at line 2, column 2: "
                + "expected end of input but found 'trailing'", trailing.getMessage());

        IllegalArgumentException crlf = strictFail("{}\r\n  extra");
        assertTrue(crlf.getMessage().contains("at line 2, column 3"), crlf.getMessage());
        assertTrue(crlf.getMessage().contains("found 'extra'"), crlf.getMessage());

        // Huge single-line input: exact column, constant-size token snippet.
        String huge = "[" + "1,".repeat(50_000) + "@";
        IllegalArgumentException big = strictFail(huge);
        assertTrue(big.getMessage().contains("at line 1, column 100002"), big.getMessage());
        assertTrue(big.getMessage().contains("found '@'"), big.getMessage());
        assertTrue(big.getMessage().length() < 200, "message length=" + big.getMessage().length());

        String hugeToken = "x".repeat(10_000);
        IllegalArgumentException capped = strictFail(hugeToken);
        assertTrue(capped.getMessage().contains("found 'xxxxxxxxxxxxxxxxxxxxxxxx...'"),
                capped.getMessage());
        assertTrue(capped.getMessage().length() < 200, "message length=" + capped.getMessage().length());
        assertFalse(capped.getMessage().contains("x".repeat(100)), "token snippet not capped");
    }

    @Test
    void invalidEscapesNumbersAndLiteralsDescribeExpectedAndFound() {
        assertTrue(strictFail("\"bad\\q\"").getMessage()
                .equals("Invalid escape '\\q' at line 1, column 6: "
                        + "expected a valid escape sequence but found 'q'"));
        assertTrue(strictFail("{\"a\":\"\\uZZZZ\"}").getMessage()
                .contains("at line 1, column 9: expected four hexadecimal digits but found 'ZZZZ'"));
        assertTrue(strictFail("{\"a\":\"\\uD800\"}").getMessage()
                .contains("at line 1, column 8: expected a paired surrogate escape but found 'uD800'"));
        assertTrue(strictFail("01").getMessage()
                .equals("Invalid number at line 1, column 2: "
                        + "expected a valid JSON number but found '1'"));
        assertTrue(strictFail("1.").getMessage()
                .equals("Invalid number at line 1, column 3: "
                        + "expected a valid JSON number but found end of input"));
        assertTrue(strictFail("[-]").getMessage().contains("at line 1, column 3"));
        assertTrue(strictFail("tru").getMessage()
                .equals("Invalid literal at line 1, column 1: expected 'true' but found 'tru'"));
        assertTrue(strictFail("[1,]").getMessage()
                .contains("at line 1, column 4: expected a valid JSON number but found ']'"));
        assertTrue(strictFail("{\"a\":1,}").getMessage()
                .contains("at line 1, column 8: expected '\"' but found '}'"));
    }

    @Test
    void strictAndDocumentStrictReportIdenticalDiagnostics() {
        String[] docs = {
                "[1,2}", "{\"a\":1]", "{\"a\":\"\\uZZZZ\"}", "{\"a\":\"\\uD800\"}",
                "{\"a\":1,\"a\":2}", "[\n  \"é😀\",\n  @\n]", "{\"a\":1}\n trailing",
                "01", "1.", "[1,]", "{\"a\":1,}", "{\"a\":\":"};
        for (String doc : docs) {
            IllegalArgumentException tree = strictFail(doc);
            IllegalArgumentException tape = tapeStrictFail(doc);
            assertEquals(tree.getMessage(), tape.getMessage(), "diagnostic mismatch for: " + doc);
        }
    }

    @Test
    void lenientByteParsersAlsoReportPositionsAndTokens() {
        IllegalArgumentException lenientString = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parse(utf8("\"unterminated")));
        assertTrue(lenientString.getMessage().contains("at line 1, column 14"), lenientString.getMessage());
        assertTrue(lenientString.getMessage().contains("expected '\"' but found end of input"),
                lenientString.getMessage());

        IllegalArgumentException tapeString = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseDocument(utf8("\"unterminated")));
        assertTrue(tapeString.getMessage().contains("at line 1, column 14"), tapeString.getMessage());

        IllegalArgumentException singleQuote = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parse("['x']"));
        assertTrue(singleQuote.getMessage().contains("Single-quoted"), singleQuote.getMessage());
        assertTrue(singleQuote.getMessage().contains("at line 1, column 2"), singleQuote.getMessage());
        assertTrue(singleQuote.getMessage().contains("expected '\"'"), singleQuote.getMessage());
        assertTrue(singleQuote.getMessage().contains("found '\\''"), singleQuote.getMessage());

        IllegalArgumentException objectKey = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parse("{\n  \"a\":1,\n}"));
        assertTrue(objectKey.getMessage().contains("at line 3, column 1"), objectKey.getMessage());
        assertTrue(objectKey.getMessage().contains("found '}'"), objectKey.getMessage());
    }

    @Test
    void policyErrorsAndSliceRelativePositions() {
        ParseOptions rejectBom = ParseOptions.defaults()
                .withBomPolicy(ParseOptions.BomPolicy.REJECT);
        byte[] bom = utf8("\uFEFF[]");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(bom, rejectBom));
        assertTrue(e.getMessage().contains("Byte-order mark (BOM) rejected"), e.getMessage());
        assertTrue(e.getMessage().contains("at line 1, column 1"), e.getMessage());

        byte[] sliced = utf8("xx{\n  \"a\": 1,\n  \"b\": }\n");
        IllegalArgumentException slice = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(sliced, 2, sliced.length - 2, ParseOptions.defaults()));
        assertTrue(slice.getMessage().contains("at line 3, column 8"), slice.getMessage());
        assertTrue(slice.getMessage().contains("found '}'"), slice.getMessage());

        byte[] badUtf8 = utf8("{\n  \"é\": \"");
        byte[] bad = new byte[badUtf8.length + 1];
        System.arraycopy(badUtf8, 0, bad, 0, badUtf8.length);
        bad[badUtf8.length] = (byte) 0xFF;
        IllegalArgumentException utf = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(bad));
        assertTrue(utf.getMessage().contains("Invalid UTF-8"), utf.getMessage());
        assertTrue(utf.getMessage().contains("at line 2, column 9"), utf.getMessage());
        assertTrue(utf.getMessage().contains("found 0xFF"), utf.getMessage());

        byte[] nul = utf8("{\n  \"a\": 1,\n  \"b\": \"x\u0000y\"\n}");
        IllegalArgumentException nulErr = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(nul, ParseOptions.defaults()
                        .withNulPolicy(ParseOptions.NulPolicy.REJECT)));
        assertTrue(nulErr.getMessage().contains("NUL byte rejected"), nulErr.getMessage());
        assertTrue(nulErr.getMessage().contains("at line 3, column 10"), nulErr.getMessage());
        assertTrue(nulErr.getMessage().contains("found 0x00"), nulErr.getMessage());
    }

    @Test
    void parseAllAndStreamingDiagnosticsCarryLineAndColumn() throws Exception {
        IllegalArgumentException noProgress = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseAll(utf8(":")));
        assertEquals("Invalid JSON value at line 1, column 1: expected a JSON value but found ':'",
                noProgress.getMessage());

        try (var reader = JqValues.streamStrict(new ByteArrayInputStream(utf8("{\"a\":1}\n:")))) {
            assertEquals(1, reader.nextValue().getField("a").intValue());
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, reader::nextValue);
            assertTrue(e.getMessage().contains("at line 2, column 1"), e.getMessage());
            assertTrue(e.getMessage().contains("expected a JSON value"), e.getMessage());
            assertTrue(e.getMessage().contains("found ':'"), e.getMessage());
        }

        // Small sliding buffer forces compaction between records; positions stay absolute.
        String lines = "{\"id\":0}\n{\"id\":1}\n:";
        try (var reader = new JsonStreamReader(new ByteArrayInputStream(utf8(lines)),
                ParseOptions.defaults(), false, 16)) {
            assertNotNull(reader.nextValue());
            assertNotNull(reader.nextValue());
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, reader::nextValue);
            assertTrue(e.getMessage().contains("at line 3, column 1"), e.getMessage());
            assertTrue(e.getMessage().contains("found ':'"), e.getMessage());
        }

        try (var reader = JqValues.stream(new ByteArrayInputStream(utf8("{\"a\":1")))) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, reader::nextValue);
            assertTrue(e.getMessage().contains("Unterminated JSON container"), e.getMessage());
            assertTrue(e.getMessage().contains("at line 1, column 7"), e.getMessage());
            assertTrue(e.getMessage().contains("found end of input"), e.getMessage());
        }
    }

    @Test
    void loneSurrogateInEscapedKeyDiagnosticsMatchBetweenTreeAndTape() {
        ParseOptions reject = ParseOptions.defaults();
        ParseOptions replace = reject.withLoneSurrogatePolicy(ParseOptions.LoneSurrogatePolicy.REPLACE);

        // Default REJECT: tree and tape report the exact same column and message on an escaped key.
        byte[] doc = utf8("{\"\\uD800\\u0041\":1}");
        IllegalArgumentException tree = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(doc, reject));
        IllegalArgumentException tape = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseDocumentStrict(doc, reject));
        assertEquals(tree.getMessage(), tape.getMessage());
        assertTrue(tree.getMessage().contains("at line 1, column 4"), tree.getMessage());
        assertTrue(tree.getMessage().contains("Unpaired surrogate"), tree.getMessage());

        // REPLACE accepts the key as U+FFFD + 'A', and reports matching Duplicate key diagnostics
        // when two lone-surrogate escapes (or a lone surrogate and U+FFFD) collide.
        JqValue treeVal = JqValues.parseStrict(doc, replace);
        JqValue tapeVal = JqValues.parseDocumentStrict(doc, replace).toJqValue();
        assertEquals(treeVal, tapeVal);
        assertEquals(JqNumber.of(1), treeVal.getField("\uFFFDA"));

        for (String dupJson : new String[]{
                "{\"\\uD83D\":1,\"\\uD83E\":2}",
                "{\"\\uD83D\":1,\"\\uFFFD\":2}"}) {
            byte[] dup = utf8(dupJson);
            IllegalArgumentException treeDup = assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseStrict(dup, replace));
            IllegalArgumentException tapeDup = assertThrows(IllegalArgumentException.class,
                    () -> JqValues.parseDocumentStrict(dup, replace));
            assertEquals(treeDup.getMessage(), tapeDup.getMessage());
            assertTrue(treeDup.getMessage().contains("Duplicate key \"\uFFFD\""), treeDup.getMessage());
        }
    }

    @Test
    void streamReaderPositionsStayAbsoluteAcrossCrlfAndInvalidUtf8Splits() throws Exception {
        byte[] crlf = utf8("{\"id\":12345678}\r\n:");
        for (int bufSize : new int[]{16, 64}) {
            try (var reader = new JsonStreamReader(new ByteArrayInputStream(crlf),
                    ParseOptions.defaults(), false, bufSize)) {
                assertEquals(12345678, reader.nextValue().getField("id").intValue());
                IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                        reader::nextValue);
                assertTrue(e.getMessage().contains("at line 2, column 1"),
                        "buf=" + bufSize + ": " + e.getMessage());
                assertTrue(e.getMessage().contains("found ':'"), e.getMessage());
            }
        }

        // Orphan continuation bytes count as one column each, matching
        // JsonDiagnostics stepping, even when the previous buffer is discarded.
        byte[] invalidUtf8 = new byte[17];
        invalidUtf8[0] = '"';
        for (int i = 1; i <= 13; i++) invalidUtf8[i] = 'a';
        invalidUtf8[14] = (byte) 0x80;
        invalidUtf8[15] = '"';
        invalidUtf8[16] = ':';
        for (int bufSize : new int[]{16, 64}) {
            try (var reader = new JsonStreamReader(new ByteArrayInputStream(invalidUtf8),
                    null, false, bufSize)) {
                assertNotNull(reader.nextValue());
                IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                        reader::nextValue);
                assertTrue(e.getMessage().contains("at line 1, column 17"),
                        "buf=" + bufSize + ": " + e.getMessage());
                assertTrue(e.getMessage().contains("found ':'"), e.getMessage());
            }
        }
    }

    @Test
    void streamRecordBodyErrorsUseStreamAbsoluteCoordinates() throws Exception {
        String body = "{\"a\":1}\n{\"a\":2}\n{\"a\":01}\n";
        for (int bufSize : new int[]{16, JsonStreamReader.DEFAULT_BUFFER_SIZE}) {
            try (var reader = new JsonStreamReader(new ByteArrayInputStream(utf8(body)),
                    ParseOptions.defaults(), false, bufSize)) {
                assertNotNull(reader.nextValue());
                assertNotNull(reader.nextValue());
                IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                        reader::nextValue);
                assertTrue(e.getMessage().contains("at line 3, column 7"),
                        "buf=" + bufSize + ": " + e.getMessage());
                assertTrue(e.getMessage().contains("expected a valid JSON number"), e.getMessage());
                assertTrue(e.getMessage().contains("found '1'"), e.getMessage());
            }
            try (var reader = new JsonStreamReader(new ByteArrayInputStream(utf8(body)),
                    ParseOptions.defaults(), false, bufSize)) {
                assertNotNull(reader.nextDocument());
                assertNotNull(reader.nextDocument());
                IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                        reader::nextDocument);
                assertTrue(e.getMessage().contains("at line 3, column 7"),
                        "buf=" + bufSize + ": " + e.getMessage());
            }
        }

        // Record starting on line 2: local line 3 maps to stream line 4.
        String multi = "{\"a\":1}\n{\n  \"é\": 1,\n  \"x\": 01\n}\n";
        try (var reader = JqValues.streamStrict(new ByteArrayInputStream(utf8(multi)))) {
            assertNotNull(reader.nextValue());
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    reader::nextValue);
            assertTrue(e.getMessage().contains("at line 4, column 9"), e.getMessage());
            assertTrue(e.getMessage().contains("found '1'"), e.getMessage());
        }
    }

    private static JsonDiagnostics.Position referenceAdvance(byte[] data, int from, int to,
                                                              JsonDiagnostics.Position start) {
        int len = data == null ? 0 : data.length;
        int i = Math.max(0, Math.min(from, len));
        int limit = Math.max(i, Math.min(to, len));
        int line = start.line();
        int column = start.column();
        boolean afterCr = start.afterCr();
        while (i < limit) {
            int b = data[i] & 0xFF;
            if (afterCr) {
                afterCr = false;
                if (b == '\n') {
                    i++;
                    continue;
                }
            }
            if (b == '\n') {
                line++;
                column = 1;
                i++;
            } else if (b == '\r') {
                line++;
                column = 1;
                afterCr = true;
                i++;
            } else if (b < 0x80) {
                column++;
                i++;
            } else {
                int next = Utf8.sequenceEnd(data, i, limit);
                if (next > i && next <= limit) {
                    column++;
                    i = next;
                } else {
                    column++;
                    i++;
                }
            }
        }
        return new JsonDiagnostics.Position(line, column, afterCr);
    }

    @Test
    void swarAdvanceMatchesScalarReference() {
        Random rnd = new Random(316);
        byte[] alphabet = {
                '\n', '\r', 'a', '{', '}', ':', ',', ' ', '0', '1',
                (byte) 0xC3, (byte) 0xA9, (byte) 0xE2, (byte) 0x82, (byte) 0xAC,
                (byte) 0xF0, (byte) 0x9F, (byte) 0x98, (byte) 0x80, (byte) 0x80, (byte) 0xFF
        };
        for (int t = 0; t < 5_000; t++) {
            int n = rnd.nextInt(160);
            byte[] data = new byte[n];
            for (int i = 0; i < n; i++) data[i] = alphabet[rnd.nextInt(alphabet.length)];
            int from = rnd.nextInt(n + 5) - 2;
            int to = rnd.nextInt(n + 5) - 2;
            JsonDiagnostics.Position start = new JsonDiagnostics.Position(
                    1 + rnd.nextInt(5), 1 + rnd.nextInt(10), rnd.nextBoolean());
            assertEquals(referenceAdvance(data, from, to, start),
                    JsonDiagnostics.advance(data, from, to, start),
                    "advance mismatch at case " + t);
        }
        // Exhaustive CRLF/CR/LF boundary checks across every 8/32-byte lane
        // (including split CR/LF pairs, consecutive CRs, and CR followed by a
        // break-free word before an LF in the next word).
        String[] boundaryCases = {
                "a".repeat(7) + "\r\n" + "b".repeat(30),
                "a".repeat(15) + "\r\n" + "b".repeat(30),
                "a".repeat(23) + "\r\n" + "b".repeat(30),
                "a".repeat(31) + "\r\n" + "b".repeat(30),
                "a".repeat(31) + "\r\n" + "b".repeat(31) + "\r\n",
                "a".repeat(31) + "\r" + "b".repeat(32) + "\n" + "c".repeat(10),
                "a".repeat(7) + "\r" + "b".repeat(8) + "\n" + "c".repeat(20),
                "a".repeat(31) + "\r\r\n" + "b".repeat(33),
                "\r\n".repeat(40),
                "\r".repeat(45),
                "a".repeat(39) + "\r\n" + "b".repeat(5),
                "a".repeat(31) + "\r",
                "a".repeat(39) + "\r"
        };
        for (String s : boundaryCases) {
            byte[] b = utf8(s);
            for (boolean afterCr : new boolean[]{false, true}) {
                JsonDiagnostics.Position start = new JsonDiagnostics.Position(3, 7, afterCr);
                assertEquals(referenceAdvance(b, 0, b.length, start),
                        JsonDiagnostics.advance(b, 0, b.length, start),
                        "boundary mismatch (afterCr=" + afterCr + ") for len=" + b.length);
            }
        }
    }

    @Test
    void fromJsonJqExceptionPreservesDiagnostics() {
        JqProgram fromjson = JqProgram.compile("fromjson");
        JqException e = assertThrows(JqException.class,
                () -> fromjson.apply(JqString.of("{\n  \"a\": }")));
        assertTrue(e.getMessage().contains("at line 2, column 8"), e.getMessage());
        assertTrue(e.getMessage().contains("expected a valid JSON number"), e.getMessage());
        assertTrue(e.getMessage().contains("found '}'"), e.getMessage());
    }

    @Test
    void jsonParseExceptionExposesStructuredFieldsWithoutQuotingInput() throws Exception {
        // Exact reproducer from issue #347: getMessage() still quotes token, structured fields never do
        byte[] secretDoc = utf8("{\"token\": sk-secret-abc123}");
        JsonParseException e = assertThrows(JsonParseException.class,
                () -> JqValues.parseStrict(secretDoc));
        assertTrue(e.getMessage().contains("'sk-secret-abc123'"), e.getMessage());
        assertEquals(1, e.line());
        assertEquals(11, e.column());
        assertEquals(-1L, e.byteOffset());
        assertEquals("Invalid number", e.reason());
        assertEquals("a valid JSON number", e.expected());
        assertEquals("Invalid number at line 1, column 11: expected a valid JSON number", e.safeMessage());
        assertFalse(e.safeMessage().contains("sk-secret"), e.safeMessage());

        // Same on parseDocumentStrict(byte[]) and parseStrict(String)
        JsonParseException tapeErr = assertThrows(JsonParseException.class,
                () -> JqValues.parseDocumentStrict(secretDoc));
        assertEquals(1, tapeErr.line());
        assertEquals(11, tapeErr.column());
        assertEquals("Invalid number", tapeErr.reason());
        assertEquals("a valid JSON number", tapeErr.expected());
        assertFalse(tapeErr.safeMessage().contains("sk-secret"));

        JsonParseException strErr = assertThrows(JsonParseException.class,
                () -> JqValues.parseStrict("{\"token\": sk-secret-abc123}"));
        assertEquals(1, strErr.line());
        assertEquals(11, strErr.column());
        assertEquals("Invalid number", strErr.reason());
        assertFalse(strErr.safeMessage().contains("sk-secret"));

        // Invalid escape: getMessage() keeps '\Z', reason() and safeMessage() omit 'Z'
        byte[] badEsc = utf8("{\"k\":\"\\Z\"}");
        for (JsonParseException escErr : new JsonParseException[]{
                assertThrows(JsonParseException.class, () -> JqValues.parseStrict(badEsc)),
                assertThrows(JsonParseException.class, () -> JqValues.parseDocumentStrict(badEsc))}) {
            assertTrue(escErr.getMessage().contains("\\Z"), escErr.getMessage());
            assertEquals("Invalid escape", escErr.reason());
            assertEquals("a valid escape sequence", escErr.expected());
            assertEquals(1, escErr.line());
            assertEquals(8, escErr.column());
            assertFalse(escErr.reason().contains("Z"), escErr.reason());
            assertFalse(escErr.safeMessage().contains("Z"), escErr.safeMessage());
        }

        // Duplicate key: getMessage() names the key, reason() and safeMessage() never leak it
        byte[] dupSecret = utf8("{\"sk-secret-key\":1,\n  \"sk-secret-key\":2}");
        for (JsonParseException dupErr : new JsonParseException[]{
                assertThrows(JsonParseException.class, () -> JqValues.parseStrict(dupSecret)),
                assertThrows(JsonParseException.class, () -> JqValues.parseDocumentStrict(dupSecret))}) {
            assertTrue(dupErr.getMessage().contains("sk-secret-key"), dupErr.getMessage());
            assertEquals("Duplicate key", dupErr.reason());
            assertNull(dupErr.expected());
            assertEquals(2, dupErr.line());
            assertEquals(3, dupErr.column());
            assertEquals("Duplicate key at line 2, column 3", dupErr.safeMessage());
            assertFalse(dupErr.safeMessage().contains("sk-secret-key"), dupErr.safeMessage());
        }

        // Number token length and scale limits sanitize numeric details in reason()
        ParseOptions numOpts = ParseOptions.defaults().withMaxNumberLength(4).withMaxNumberScale(2);
        JsonParseException lenErr = assertThrows(JsonParseException.class,
                () -> JqValues.parseStrict(utf8("123456789"), numOpts));
        assertEquals("Number token length exceeds maximum", lenErr.reason());
        assertEquals("a valid JSON number", lenErr.expected());
        assertFalse(lenErr.safeMessage().contains("123456789"));

        JsonParseException scaleErr = assertThrows(JsonParseException.class,
                () -> JqValues.parseStrict(utf8("1e99"), numOpts));
        assertEquals("Number scale exceeds maximum", scaleErr.reason());
        assertFalse(scaleErr.safeMessage().contains("99"));

        // NUL character rejected on String entry points (tree & tape) throws JsonParseException
        ParseOptions rejectNul = ParseOptions.defaults().withNulPolicy(ParseOptions.NulPolicy.REJECT);
        for (JsonParseException nulErr : new JsonParseException[]{
                assertThrows(JsonParseException.class,
                        () -> JqValues.parseStrict("{\n  \"a\":\"x\u0000y\"}", rejectNul)),
                assertThrows(JsonParseException.class,
                        () -> JqValues.parseDocumentStrict("{\n  \"a\":\"x\u0000y\"}", rejectNul))}) {
            assertEquals(2, nulErr.line());
            assertEquals(9, nulErr.column());
            assertEquals("NUL character rejected", nulErr.reason());
            assertEquals("no raw NUL character", nulErr.expected());
            assertEquals("NUL character rejected at line 2, column 9: expected no raw NUL character",
                    nulErr.safeMessage());
        }

        // Stream rebasing (streamStrict and streamLinesStrict) preserves JsonParseException + rebased coords
        byte[] streamInput = utf8("{\"ok\":1}\n{\"token\": sk-secret-line2}\n{\"ok\":3}\n");
        try (var reader = JqValues.streamLinesStrict(new ByteArrayInputStream(streamInput))) {
            assertNotNull(reader.nextValue());
            JsonParseException line2Err = assertThrows(JsonParseException.class, reader::nextValue);
            assertEquals(2, line2Err.line());
            assertEquals(11, line2Err.column());
            assertEquals("Invalid number", line2Err.reason());
            assertEquals("a valid JSON number", line2Err.expected());
            assertEquals("Invalid number at line 2, column 11: expected a valid JSON number",
                    line2Err.safeMessage());
            assertFalse(line2Err.safeMessage().contains("sk-secret-line2"));
            assertEquals(3L, reader.nextValue().getField("ok").longValue());
        }

        // JsonChunkReader throws JsonParseException with byteOffset() and redacted duplicate key
        var chunkReader = JsonChunkReader.strictValidator(ParseOptions.defaults());
        JsonParseException chunkDup = assertThrows(JsonParseException.class,
                () -> chunkReader.feed(utf8("{\"sk-secret-key\":1,\"sk-secret-key\":2}")));
        assertEquals(-1, chunkDup.line());
        assertEquals(-1, chunkDup.column());
        assertTrue(chunkDup.byteOffset() > 0);
        assertEquals("Duplicate key", chunkDup.reason());
        assertNull(chunkDup.expected());
        assertTrue(chunkDup.safeMessage().startsWith("Duplicate key at byte offset "));
        assertFalse(chunkDup.safeMessage().contains("sk-secret-key"));
    }

    @Test
    void parseStrictStringSurrogatesAndKeepLastWideObject() {
        String highOnly = "{\n  \"a\":\"x" + '\uD800' + "y\"}";
        String lowOnly = "{\"a\":\"" + '\uDC00' + "\"}";
        String trailingHigh = "{\"a\":\"ok" + '\uD83D' + "\"}";
        String mixedQmarkAndBad = "{\"a\":\"what? " + '\uD800' + " \uD83D\uDE00 ?\"}";
        String validAstralWithQmark = "{\"a\":\"\uD83D\uDE00?ok?\"}";

        // Default LoneSurrogatePolicy.REJECT rejects unpaired UTF-16 surrogates on String APIs (never '?')
        for (String bad : new String[]{highOnly, lowOnly, trailingHigh, mixedQmarkAndBad}) {
            JsonParseException treeErr = assertThrows(JsonParseException.class,
                    () -> JqValues.parseStrict(bad));
            JsonParseException tapeErr = assertThrows(JsonParseException.class,
                    () -> JqValues.parseDocumentStrict(bad));
            assertEquals("Unpaired surrogate character", treeErr.reason());
            assertEquals("Unpaired surrogate character", tapeErr.reason());
            assertTrue(treeErr.line() >= 1 && treeErr.column() >= 1);
            assertEquals(treeErr.line(), tapeErr.line());
            assertEquals(treeErr.column(), tapeErr.column());
        }
        JsonParseException line2Err = assertThrows(JsonParseException.class,
                () -> JqValues.parseStrict(highOnly));
        assertEquals(2, line2Err.line());
        assertEquals(9, line2Err.column());

        // LoneSurrogatePolicy.REPLACE replaces unpaired surrogates with U+FFFD (never '?')
        ParseOptions replace = ParseOptions.defaults()
                .withLoneSurrogatePolicy(ParseOptions.LoneSurrogatePolicy.REPLACE);
        assertEquals("x\uFFFDy", JqValues.parseStrict(highOnly, replace).getField("a").stringValue());
        assertEquals("x\uFFFDy", JqValues.parseDocumentStrict(highOnly, replace)
                .toJqValue().getField("a").stringValue());
        assertEquals("\uFFFD", JqValues.parseStrict(lowOnly, replace).getField("a").stringValue());
        assertEquals("ok\uFFFD", JqValues.parseStrict(trailingHigh, replace).getField("a").stringValue());
        assertEquals("what? \uFFFD \uD83D\uDE00 ?",
                JqValues.parseStrict(mixedQmarkAndBad, replace).getField("a").stringValue());
        assertEquals("what? \uFFFD \uD83D\uDE00 ?",
                JqValues.parseDocumentStrict(mixedQmarkAndBad, replace).toJqValue().getField("a").stringValue());
        assertEquals("\uD83D\uDE00?ok?", JqValues.parseStrict(validAstralWithQmark).getField("a").stringValue());
        assertEquals("\uD83D\uDE00?ok?", JqValues.parseDocumentStrict(validAstralWithQmark)
                .toJqValue().getField("a").stringValue());

        // DuplicatePolicy.KEEP_LAST on wide object (> 32 keys, open-addressed dup table path)
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < 64; i++) {
            if (i > 0) sb.append(',');
            sb.append("\"k").append(i).append("\":").append(i);
        }
        sb.append(",\"k0\":1000,\"k31\":1031,\"k63\":1063,\"k0\":2000}");
        ParseOptions keepLast = ParseOptions.defaults()
                .withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);
        JqObject obj = (JqObject) JqValues.parseStrict(sb.toString(), keepLast);
        assertEquals(64, obj.size());
        assertEquals("k0", obj.keyAt(0));
        assertEquals(2000L, obj.get("k0").longValue());
        assertEquals(1031L, obj.get("k31").longValue());
        assertEquals(1063L, obj.get("k63").longValue());
        assertEquals(15L, obj.get("k15").longValue());

        // Oversized keys (> 256 bytes) and unterminated keys are never pinned into static INTERN_SLOTS
        String longKey = "oversized_key_" + "z".repeat(512);
        byte[] longKeyBytes = utf8(longKey);
        JqObject longObj = (JqObject) JqValues.parseStrict(utf8("{\"" + longKey + "\":1}"));
        assertEquals(1L, longObj.get(longKey).longValue());
        assertNull(JqValues.probeFieldName(longKeyBytes, 0, longKeyBytes.length),
                "keys > 256 bytes must not be pinned in static INTERN_SLOTS");

        String untermKey = "unterminated_unique_key_938471";
        byte[] untermKeyBytes = utf8(untermKey);
        assertThrows(JsonParseException.class,
                () -> JqValues.parseStrict(utf8("{\"" + untermKey)));
        assertNull(JqValues.probeFieldName(untermKeyBytes, 0, untermKeyBytes.length),
                "unterminated keys must not be pinned in static INTERN_SLOTS");
    }
}
