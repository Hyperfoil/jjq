package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class JsonChunkReaderTest {

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static void feedChunked(JsonChunkReader reader, byte[] data, int chunkSize,
                                    boolean intersperseEmpty) {
        if (intersperseEmpty) reader.feed(new byte[0], 0, 0);
        for (int off = 0; off < data.length; off += chunkSize) {
            int len = Math.min(chunkSize, data.length - off);
            // Offset into a padded buffer so non-zero offsets are exercised too
            byte[] slice = new byte[len + 4];
            System.arraycopy(data, off, slice, 2, len);
            reader.feed(slice, 2, len);
            if (intersperseEmpty) reader.feed(slice, 2, 0);
        }
        reader.end();
    }

    private static List<String> recordEvents(byte[] data, ParseOptions opts, int chunkSize,
                                             boolean intersperseEmpty) {
        List<String> events = new ArrayList<>();
        var reader = JsonChunkReader.strict(opts, new JsonChunkReader.Handler() {
            @Override
            public void startObject(int depth) {
                events.add("{" + depth);
            }

            @Override
            public void endObject(int depth) {
                events.add("}" + depth);
            }

            @Override
            public void startArray(int depth) {
                events.add("[" + depth);
            }

            @Override
            public void endArray(int depth) {
                events.add("]" + depth);
            }

            @Override
            public void key(int depth, String name) {
                events.add("k" + depth + ":" + name);
            }
        });
        feedChunked(reader, data, chunkSize, intersperseEmpty);
        return events;
    }

    @Test
    void issue346ProxyAllowlistExampleAndRefusal() {
        Set<String> allowed = Set.of("contents", "tools");
        List<String> seen = new ArrayList<>();
        var reader = JsonChunkReader.strict(ParseOptions.defaults(), new JsonChunkReader.Handler() {
            @Override
            public void key(int depth, String name) {
                if (depth == 1 && !allowed.contains(name)) {
                    throw new IllegalArgumentException("Disallowed field: " + name);
                }
                if (depth == 1) seen.add(name);
            }
        });
        for (String chunk : new String[]{"{\"contents\":[\"a lo", "ng text\"],\"too", "ls\":[]}"}) {
            reader.feed(utf8(chunk));
        }
        reader.end();
        assertEquals(List.of("contents", "tools"), seen);

        // Disallowed field aborts immediately mid-stream and marks reader failed
        reader.reset();
        reader.feed(utf8("{\"contents\":[],\"forb"));
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> reader.feed(utf8("idden\":1}")));
        assertEquals("Disallowed field: forbidden", refused.getMessage());
        assertThrows(IllegalStateException.class, () -> reader.feed(utf8(" ")));
        assertThrows(IllegalStateException.class, reader::end);

        // reset() allows full reuse after failure
        reader.reset();
        seen.clear();
        reader.feed(utf8("{\"tools\":[{\"name\":\"search\"}]}"));
        reader.end();
        assertEquals(List.of("tools"), seen);
    }

    @Test
    void arbitraryChunkSplitsProduceIdenticalEventsAcrossPolicies() {
        String json = "  {\n"
                + "  \"\": null,\n"
                + "  \"bools\": [true, false, null],\n"
                + "  \"nums\": [0, -0, 123, -45.67, 1e0, 1.25E+4, -0.005e-2],\n"
                + "  \"esc_key\\n\\t\\\"\\\\\\/\\b\\f\\r\\u0041\\uD83D\\uDE00\": \"val\\nwith\\tescapes\\u00e9\\uD83D\\uDE00\",\n"
                + "  \"utf8_café_日本語_😀\": \"long prose " + "paragraph\\n".repeat(40) + "\",\n"
                + "  \"nested\": [{\"a\": {}, \"b\": []}, {\"a\": 1, \"b\": \"clean " + "x".repeat(120) + "\"}]\n"
                + "}  ";
        byte[] bytes = utf8(json);
        ParseOptions reject = ParseOptions.defaults();
        ParseOptions trust = reject.withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);

        List<String> expected = List.of(
                "{1",
                "k1:",
                "k1:bools", "[2", "]2",
                "k1:nums", "[2", "]2",
                "k1:esc_key\n\t\"\\/\b\f\rA\uD83D\uDE00",
                "k1:utf8_café_日本語_😀",
                "k1:nested", "[2",
                "{3", "k3:a", "{4", "}4", "k3:b", "[4", "]4", "}3",
                "{3", "k3:a", "k3:b", "}3",
                "]2",
                "}1"
        );

        for (ParseOptions opts : new ParseOptions[]{reject, trust}) {
            for (int chunk : new int[]{1, 2, 3, 5, 7, 13, 64, bytes.length}) {
                List<String> actual = recordEvents(bytes, opts, chunk, chunk <= 3);
                assertEquals(expected, actual, "opts=" + opts.duplicatePolicy() + " chunk=" + chunk);
            }
        }
    }

    @Test
    void surrogatePairsAndLoneSurrogatesAcrossOneByteSplits() {
        ParseOptions reject = ParseOptions.defaults();
        ParseOptions replace = reject.withLoneSurrogatePolicy(ParseOptions.LoneSurrogatePolicy.REPLACE);

        // Valid surrogate pair in both key and value
        byte[] validPair = utf8("{\"\\uD83D\\uDE00\":\"\\uD83D\\uDE00\"}");
        for (int chunk : new int[]{1, 2, 3, validPair.length}) {
            assertEquals(List.of("{1", "k1:😀", "}1"), recordEvents(validPair, reject, chunk, false));
            assertEquals(List.of("{1", "k1:😀", "}1"), recordEvents(validPair, replace, chunk, false));
        }

        // Unpaired high & low surrogates, chained high + valid pair, high + \n
        String[][] cases = {
                {"{\"\\uD800\":\"\\uD800\"}", "\uFFFD"},
                {"{\"\\uD800a\":\"\\uD800a\"}", "\uFFFDa"},
                {"{\"\\uD800\\n\":\"\\uD800\\n\"}", "\uFFFD\n"},
                {"{\"\\uD800\\u0041\":\"\\uD800\\u0041\"}", "\uFFFDA"},
                {"{\"\\uD800\\uD83D\\uDE00\":\"\\uD800\\uD83D\\uDE00\"}", "\uFFFD😀"},
                {"{\"\\uDC00\":\"\\uDC00\"}", "\uFFFD"}
        };
        for (String[] tc : cases) {
            byte[] b = utf8(tc[0]);
            for (int chunk : new int[]{1, 2, 5, b.length}) {
                assertThrows(IllegalArgumentException.class,
                        () -> recordEvents(b, reject, chunk, false),
                        "REJECT should fail: " + tc[0] + " chunk=" + chunk);
                assertEquals(List.of("{1", "k1:" + tc[1], "}1"),
                        recordEvents(b, replace, chunk, false),
                        "REPLACE mismatch: " + tc[0] + " chunk=" + chunk);
            }
        }

        // Invalid hex after high surrogate fails under BOTH REJECT and REPLACE
        byte[] badHexAfterHigh = utf8("{\"a\":\"\\uD800\\uZZZZ\"}");
        for (ParseOptions opts : new ParseOptions[]{reject, replace}) {
            for (int chunk : new int[]{1, 3, badHexAfterHigh.length}) {
                assertThrows(IllegalArgumentException.class,
                        () -> feedChunked(JsonChunkReader.strictValidator(opts), badHexAfterHigh, chunk, false));
            }
        }
    }

    @Test
    void bomNulDepthAndNumberLimitsAcrossOneByteSplits() {
        ParseOptions stripBom = ParseOptions.defaults();
        ParseOptions rejectBom = stripBom.withBomPolicy(ParseOptions.BomPolicy.REJECT);

        byte[] bomDoc = utf8("\uFEFF{\"a\":1}");
        byte[] wsBomDoc = utf8("  \uFEFF{\"a\":1}");
        for (int chunk : new int[]{1, 2, 3, bomDoc.length}) {
            assertEquals(List.of("{1", "k1:a", "}1"), recordEvents(bomDoc, stripBom, chunk, false));
            assertEquals(List.of("{1", "k1:a", "}1"), recordEvents(wsBomDoc, stripBom, chunk, false));
            assertThrows(IllegalArgumentException.class,
                    () -> recordEvents(bomDoc, rejectBom, chunk, false));
            assertThrows(IllegalArgumentException.class,
                    () -> recordEvents(wsBomDoc, rejectBom, chunk, false));
        }
        // Double BOM and BOM-only fail
        assertThrows(IllegalArgumentException.class,
                () -> feedChunked(JsonChunkReader.strictValidator(stripBom), utf8("\uFEFF\uFEFF{}"), 1, false));
        assertThrows(IllegalArgumentException.class,
                () -> feedChunked(JsonChunkReader.strictValidator(stripBom), utf8("\uFEFF"), 1, false));

        // NUL policy + UTF-8-before-NUL precedence across a split multi-byte UTF-8 sequence
        ParseOptions rejectNul = ParseOptions.defaults().withNulPolicy(ParseOptions.NulPolicy.REJECT);
        byte[] withNul = new byte[]{'{', '"', 'a', '"', ':', '"', 0x00, '"', '}'};
        feedChunked(JsonChunkReader.strictValidator(ParseOptions.defaults()), withNul, 1, false);
        for (int chunk : new int[]{1, 3, withNul.length}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> feedChunked(JsonChunkReader.strictValidator(rejectNul), withNul, chunk, false));
            assertTrue(e.getMessage().contains("NUL"), e.getMessage());
        }

        // Chunk 1 has NUL + truncated 4-byte emoji lead; chunk 2 completes emoji -> NUL rejected
        byte[] nulThenEmoji = new byte[]{
                '{', '"', 'a', '"', ':', '"', 0x00, (byte) 0xF0, (byte) 0x9F, (byte) 0x98, (byte) 0x80, '"', '}'};
        var nulReader = JsonChunkReader.strictValidator(rejectNul);
        nulReader.feed(nulThenEmoji, 0, 8); // ends right on 0xF0 lead
        nulReader.feed(nulThenEmoji, 8, 1); // 0x9F
        nulReader.feed(nulThenEmoji, 9, 1); // 0x98
        IllegalArgumentException nulAfterUtf8 = assertThrows(IllegalArgumentException.class,
                () -> nulReader.feed(nulThenEmoji, 10, 3));
        assertTrue(nulAfterUtf8.getMessage().contains("NUL"), nulAfterUtf8.getMessage());

        // Chunk 1 has NUL + truncated 4-byte lead; chunk 2 has INVALID continuation -> UTF-8 error wins
        var precReader = JsonChunkReader.strictValidator(rejectNul);
        precReader.feed(nulThenEmoji, 0, 8);
        IllegalArgumentException utf8Wins = assertThrows(IllegalArgumentException.class,
                () -> precReader.feed(new byte[]{0x20, '"', '}'}));
        assertTrue(utf8Wins.getMessage().contains("UTF-8"), utf8Wins.getMessage());

        // Deep nesting > 64 exercises multi-word containerStack; maxDepth + 1 fails
        int deep = 70;
        byte[] nestedArr = utf8("[".repeat(deep) + "1" + "]".repeat(deep));
        feedChunked(JsonChunkReader.strictValidator(ParseOptions.defaults().withMaxDepth(deep)), nestedArr, 3, false);
        assertThrows(IllegalArgumentException.class, () ->
                feedChunked(JsonChunkReader.strictValidator(ParseOptions.defaults().withMaxDepth(deep - 1)),
                        nestedArr, 3, false));

        byte[] nestedObj = utf8("{\"a\":".repeat(deep) + "1" + "}".repeat(deep));
        feedChunked(JsonChunkReader.strictValidator(ParseOptions.defaults().withMaxDepth(deep)), nestedObj, 3, false);
        assertThrows(IllegalArgumentException.class, () ->
                feedChunked(JsonChunkReader.strictValidator(ParseOptions.defaults().withMaxDepth(deep - 1)),
                        nestedObj, 3, false));

        // Number length and scale limits across 1-byte chunks
        ParseOptions numOpts = ParseOptions.defaults().withMaxNumberLength(6).withMaxNumberScale(3);
        feedChunked(JsonChunkReader.strictValidator(numOpts), utf8("123456"), 1, false);
        feedChunked(JsonChunkReader.strictValidator(numOpts), utf8("0.001"), 1, false);
        feedChunked(JsonChunkReader.strictValidator(numOpts), utf8("1e3"), 1, false);
        assertThrows(IllegalArgumentException.class,
                () -> feedChunked(JsonChunkReader.strictValidator(numOpts), utf8("1234567"), 1, false));
        assertThrows(IllegalArgumentException.class,
                () -> feedChunked(JsonChunkReader.strictValidator(numOpts), utf8("0.0001"), 1, false));
        assertThrows(IllegalArgumentException.class,
                () -> feedChunked(JsonChunkReader.strictValidator(numOpts), utf8("1e4"), 1, false));
        assertThrows(IllegalArgumentException.class,
                () -> feedChunked(JsonChunkReader.strictValidator(numOpts), utf8("1e-4"), 1, false));
        assertThrows(IllegalArgumentException.class,
                () -> feedChunked(JsonChunkReader.strictValidator(ParseOptions.defaults()),
                        utf8("1e9999999999999999"), 1, false));
    }

    @Test
    void duplicateKeyPolicyRejectTrustUniqueAndKeepLast() {
        ParseOptions reject = ParseOptions.defaults();
        ParseOptions trust = reject.withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
        ParseOptions keepLast = reject.withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);

        // KEEP_LAST rejected upfront
        assertThrows(IllegalArgumentException.class, () -> JsonChunkReader.strictValidator(keepLast));

        // Small object duplicate (unescaped, escaped spelling, empty key, and REPLACE surrogate collision)
        for (String dup : new String[]{
                "{\"a\":1,\"b\":2,\"a\":3}",
                "{\"a\":1,\"\\u0061\":2}",
                "{\"\":1,\"\":2}"}) {
            byte[] b = utf8(dup);
            for (int chunk : new int[]{1, 4, b.length}) {
                IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                        () -> feedChunked(JsonChunkReader.strictValidator(reject), b, chunk, false),
                        "should reject dup=" + dup + " chunk=" + chunk);
                assertTrue(e.getMessage().contains("Duplicate key"), e.getMessage());
                // TRUST_UNIQUE accepts
                feedChunked(JsonChunkReader.strictValidator(trust), b, chunk, false);
            }
        }

        // LoneSurrogatePolicy.REPLACE duplicate collision (\uD800 == \uFFFD)
        ParseOptions replaceReject = reject.withLoneSurrogatePolicy(ParseOptions.LoneSurrogatePolicy.REPLACE);
        assertThrows(IllegalArgumentException.class, () ->
                feedChunked(JsonChunkReader.strictValidator(replaceReject),
                        utf8("{\"\\uD800\":1,\"\\uFFFD\":2}"), 2, false));

        // Wide object (>12 keys, triggers open-addressed table promotion + growth)
        StringBuilder wide = new StringBuilder("{");
        for (int i = 0; i < 60; i++) {
            if (i > 0) wide.append(',');
            wide.append("\"key_").append(String.format("%04d", i)).append("\":").append(i);
        }
        String wideValid = wide + "}";
        String wideDup = wide + ",\"key_0037\":99}";
        for (int chunk : new int[]{1, 17, wideValid.length()}) {
            feedChunked(JsonChunkReader.strictValidator(reject), utf8(wideValid), chunk, false);
            assertThrows(IllegalArgumentException.class,
                    () -> feedChunked(JsonChunkReader.strictValidator(reject), utf8(wideDup), chunk, false));
        }

        // Nested and sibling wide objects share key names legally and rewind cleanly
        String siblings = "[" + wideValid + "," + wideValid + ",{\"sub\":" + wideValid + ",\"k0\":1}]";
        feedChunked(JsonChunkReader.strictValidator(reject), utf8(siblings), 19, false);

        // inspectKeysAt(depth) == false still enforces REJECT without calling keyBytes
        AtomicInteger keyCallbacks = new AtomicInteger();
        var reader = JsonChunkReader.strict(reject, new JsonChunkReader.Handler() {
            @Override
            public boolean inspectKeysAt(int depth) {
                return depth == 1;
            }

            @Override
            public void keyBytes(int depth, byte[] utf8, int offset, int length) {
                keyCallbacks.incrementAndGet();
            }
        });
        assertThrows(IllegalArgumentException.class, () -> {
            reader.feed(utf8("{\"outer\":{\"x\":1,\"x\":2}}"));
            reader.end();
        });
        assertEquals(1, keyCallbacks.get()); // only "outer" at depth 1 delivered before depth 2 failed
    }

    @Test
    void malformedAndIncompleteInputsRejectedAcrossChunkSizes() {
        String[] bad = {
                "", "   \n\t  ",
                "{", "[", "\"unterminated", "\"bad\\x\"", "\"bad\\u123\"", "\"bad\\u123g\"",
                "{\"a\":1", "{\"a\":1,}", "{\"a\" 1}", "{1:2}", "{,\"a\":1}",
                "[1,2", "[1,]", "[,1]",
                "tru", "trux", "fals", "nul", "truefalse", "true 1",
                "-", "01", "-01", "1.", "1.e2", "1e", "1e+", "1e-", "123abc",
                "{} {}", "[] []", "\"a\"\"b\"", "}", "]", ":", ","
        };
        for (String s : bad) {
            byte[] b = utf8(s);
            for (int chunk : new int[]{1, 3, Math.max(1, b.length)}) {
                assertThrows(IllegalArgumentException.class,
                        () -> feedChunked(JsonChunkReader.strictValidator(ParseOptions.defaults()), b, chunk, false),
                        "should fail on input=" + Arrays.toString(b) + " chunk=" + chunk);
            }
        }

        // Invalid UTF-8 sequences (overlong, surrogate codepoint, >U+10FFFF, orphan continuation, truncated at EOF)
        byte[][] badUtf8 = {
                new byte[]{'\"', (byte) 0x80, '\"'},
                new byte[]{'\"', (byte) 0xC0, (byte) 0xAF, '\"'},
                new byte[]{'\"', (byte) 0xE0, (byte) 0x80, (byte) 0xAF, '\"'},
                new byte[]{'\"', (byte) 0xED, (byte) 0xA0, (byte) 0x80, '\"'},
                new byte[]{'\"', (byte) 0xF4, (byte) 0x90, (byte) 0x80, (byte) 0x80, '\"'},
                new byte[]{'\"', (byte) 0xFF, '\"'},
                new byte[]{'\"', (byte) 0xC3},
                new byte[]{'\"', (byte) 0xE2, (byte) 0x82},
                new byte[]{'\"', (byte) 0xF0, (byte) 0x9F, (byte) 0x98}
        };
        for (byte[] b : badUtf8) {
            for (int chunk : new int[]{1, 2, b.length}) {
                assertThrows(IllegalArgumentException.class,
                        () -> feedChunked(JsonChunkReader.strictValidator(ParseOptions.defaults()), b, chunk, false),
                        "should fail UTF-8 " + Arrays.toString(b) + " chunk=" + chunk);
            }
        }
    }

    @Test
    void keyBytesHookAvoidsStringDecodingAndEndGuardPreventsDoubleUse() {
        List<String> keys = new ArrayList<>();
        var reader = JsonChunkReader.strict(
                ParseOptions.defaults().withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE),
                new JsonChunkReader.Handler() {
                    @Override
                    public boolean inspectKeysAt(int depth) {
                        return depth == 1;
                    }

                    @Override
                    public void keyBytes(int depth, byte[] utf8, int offset, int length) {
                        keys.add(new String(utf8, offset, length, StandardCharsets.UTF_8));
                    }

                    @Override
                    public void key(int depth, String name) {
                        fail("keyBytes override should bypass key(int, String)");
                    }
                });
        feedChunked(reader, utf8("{\"contents\":[{\"role\":\"user\",\"parts\":[{\"text\":\"hi\"}]}],\"tools\":[]}"),
                7, false);
        assertEquals(List.of("contents", "tools"), keys);

        // Calling feed or end after end() fails until reset()
        assertThrows(IllegalStateException.class, () -> reader.feed(utf8("{}")));
        assertThrows(IllegalStateException.class, reader::end);

        reader.reset();
        keys.clear();
        reader.feed(utf8("{\"ok\":true}"));
        reader.end();
        assertEquals(List.of("ok"), keys);
    }

    @Test
    void growCapacityDoesNotInfiniteLoopPastOneGigabyte() {
        int maxArr = Integer.MAX_VALUE - 8;
        assertEquals(maxArr, JsonChunkReader.growCapacity(1 << 29, (1 << 30) + 123));
        assertEquals(maxArr, JsonChunkReader.growCapacity(1 << 30, maxArr));
        assertThrows(IllegalStateException.class, () -> JsonChunkReader.growCapacity(1024, -1));
        assertThrows(IllegalStateException.class, () -> JsonChunkReader.growCapacity(1024, Integer.MAX_VALUE));
    }
}
