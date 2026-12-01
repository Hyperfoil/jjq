package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class JsonStringUnescapeTest {
    @Test
    void everyEscapedUtf16UnitKeepsItsPolicy() {
        String padding = "x".repeat(80);
        // Admit and size the decoder workspace before the padded corpus.
        for (int i = 0; i < 2; i++) {
            String prime = padding + "\\n";
            assertEquals(padding + "\n", JqString.unescapeJson(prime, 0, prime.length(), false));
        }
        for (int code = 0; code <= 0xFFFF; code++) {
            String hex = Integer.toHexString(code);
            String escaped = "\\u" + "0".repeat(4 - hex.length()) + hex;
            String source = "prefix" + escaped + "suffix";
            String literal = String.valueOf((char) code);
            assertEquals(literal, JqString.unescapeJson(source, 6, 12, false), "unit " + code);
            String replaced = Character.isSurrogate((char) code) ? "\uFFFD" : literal;
            assertEquals(replaced, JqString.unescapeJson(source, 6, 12, true), "replace " + code);
            String padded = padding + escaped;
            assertEquals(padding + literal, JqString.unescapeJson(padded, 0, padded.length(), false),
                    "workspace unit " + code);
            assertEquals(padding + replaced, JqString.unescapeJson(padded, 0, padded.length(), true),
                    "workspace replacement " + code);
        }
    }

    @Test
    void allEscapesRangesAndByteSourcesAgree() {
        String raw = "first\\\"\\\\\\/\\b\\f\\n\\r\\t\\u0041last";
        String expected = "first\"\\/\b\f\n\r\tAlast";
        String source = "prefix" + raw + "suffix";
        assertEquals(expected, JqString.unescapeJson(source, 6, 6 + raw.length(), false));
        byte[] bytes = source.getBytes(StandardCharsets.UTF_8);
        assertEquals(expected, JqString.deferredBytes(bytes, 6, 6 + raw.length(), true).stringValue());
        assertEquals("", JqString.unescapeJson("prefixsuffix", 6, 6, false));
        assertSame(JqString.EMPTY, JqString.deferredBytes(bytes, 6, 6, false));
        assertSame(JqString.EMPTY, JqString.of(""));
        // These lenient inputs deliberately preserve today's tolerance.
        assertEquals("q", JqString.unescapeJson("\\q", 0, 2, false));
        assertEquals("\\", JqString.unescapeJson("\\", 0, 1, false));
    }

    @Test
    void pairsAndLoneSurrogatesKeepNeighboringText() {
        String[] raw = {"\\uD83D\\uDE00", "\\uD83D\\u0041", "\\uDC00x", "\\uD83Dx"};
        String[] preserved = {"\uD83D\uDE00", "\uD83DA", "\uDC00x", "\uD83Dx"};
        String[] replaced = {"\uD83D\uDE00", "\uFFFDA", "\uFFFDx", "\uFFFDx"};
        for (int i = 0; i < raw.length; i++) {
            for (String prefix : new String[]{"", "x".repeat(80)}) {
                String input = prefix + raw[i];
                byte[] inputBytes = input.getBytes(StandardCharsets.UTF_8);
                assertEquals(prefix + preserved[i], JqString.deferredBytes(inputBytes, 0, inputBytes.length, true).stringValue());
                assertEquals(prefix + replaced[i], JqString.deferredBytes(inputBytes, 0, inputBytes.length, true, true).stringValue());
            }
        }
    }

    @Test
    void longAndShortResultsDoNotAliasReusableStorage() {
        String otherRaw = "other\\t".repeat(64);
        String other = "other\t".repeat(64);
        for (int length : new int[]{0, 1, 63, 64, 255, 256, 8191, 8192, 8193, 16385}) {
            String prefix = "\u00E9\u4E2D".repeat(length);
            String raw = prefix + "\\n\\uD83D\\uDE00";
            String expected = prefix + "\n\uD83D\uDE00";
            String first = JqString.unescapeJson(raw, 0, raw.length(), false);
            assertEquals(expected, first);
            assertEquals(other, JqString.unescapeJson(otherRaw, 0, otherRaw.length(), false));
            assertEquals(expected, first);
        }
    }

    @Test
    void malformedUnicodeStillFailsLazilyAndStrictInputStillRejects() {
        for (String raw : new String[]{"\\uZZZZ", "\\u12x4"}) {
            byte[] rawBytes = raw.getBytes(StandardCharsets.UTF_8);
            JqString deferred = JqString.deferredBytes(rawBytes, 0, rawBytes.length, true);
            assertThrows(NumberFormatException.class, deferred::stringValue);
            assertThrows(IllegalArgumentException.class, () -> JqValues.parseStrict("\"" + raw + "\""));
        }
        assertThrows(IllegalArgumentException.class, () -> JqValues.parseStrict("\"\\uD83D\""));
        assertThrows(IllegalArgumentException.class, () -> JqValues.parseStrict("\"\\uDC00\""));
        var replace = ParseOptions.defaults()
                .withLoneSurrogatePolicy(ParseOptions.LoneSurrogatePolicy.REPLACE);
        assertEquals("\uFFFD", JqValues.parseStrict("\"\\uD83D\"", replace).stringValue());
    }
}
