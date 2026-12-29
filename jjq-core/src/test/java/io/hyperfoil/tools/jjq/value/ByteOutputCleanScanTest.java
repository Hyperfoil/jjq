package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Correctness pin for the pure-core clean-ASCII scan (issue #312): the
 * 4-chars-per-long SWAR path must agree with the table/oracle path at every
 * threshold, lane, tail, and scratch-window boundary for both
 * {@link ByteOutput#writeJsonString(String)} and
 * {@link ByteOutput#escapeJsonToBytes(String)}.
 */
class ByteOutputCleanScanTest {

    /** Must match the scratch window in {@link ByteOutput}. */
    private static final int SCRATCH = 8192;
    /** Must match CLEAN_SWAR_MIN in {@link ByteOutput}. */
    private static final int SWAR_MIN = 32;

    /** Independent oracle for one string body (same rules as JsonEscapeExhaustiveTest). */
    private static byte[] oracleBody(String s) {
        var out = new ByteArrayOutputStream(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> { out.write('\\'); out.write('"'); }
                case '\\' -> { out.write('\\'); out.write('\\'); }
                case '\b' -> { out.write('\\'); out.write('b'); }
                case '\f' -> { out.write('\\'); out.write('f'); }
                case '\n' -> { out.write('\\'); out.write('n'); }
                case '\r' -> { out.write('\\'); out.write('r'); }
                case '\t' -> { out.write('\\'); out.write('t'); }
                default -> {
                    if (c < 0x20) {
                        out.write('\\');
                        out.write('u');
                        out.write('0');
                        out.write('0');
                        out.write(Character.forDigit((c >> 4) & 0xF, 16));
                        out.write(Character.forDigit(c & 0xF, 16));
                    } else if (Character.isHighSurrogate(c) && i + 1 < s.length()
                            && Character.isLowSurrogate(s.charAt(i + 1))) {
                        int cp = Character.toCodePoint(c, s.charAt(++i));
                        out.write(0xF0 | (cp >> 18));
                        out.write(0x80 | ((cp >> 12) & 0x3F));
                        out.write(0x80 | ((cp >> 6) & 0x3F));
                        out.write(0x80 | (cp & 0x3F));
                    } else if (Character.isSurrogate(c)) {
                        // Unpaired surrogate: Java's UTF-8 encoder writes '?'.
                        out.write('?');
                    } else if (c < 0x80) {
                        out.write(c);
                    } else if (c < 0x800) {
                        out.write(0xC0 | (c >> 6));
                        out.write(0x80 | (c & 0x3F));
                    } else {
                        out.write(0xE0 | (c >> 12));
                        out.write(0x80 | ((c >> 6) & 0x3F));
                        out.write(0x80 | (c & 0x3F));
                    }
                }
            }
        }
        return out.toByteArray();
    }

    private static byte[] quoted(String s) {
        var out = new ByteOutput(Math.max(16, s.length() * 3 + 14));
        out.writeJsonString(s);
        return out.toByteArray();
    }

    private static byte[] escapedBody(String s) {
        var out = new ByteOutput(Math.max(16, s.length() * 3 + 12));
        out.escapeJsonToBytes(s);
        return out.toByteArray();
    }

    private static byte[] expectedQuoted(byte[] body) {
        byte[] expected = new byte[body.length + 2];
        expected[0] = '"';
        System.arraycopy(body, 0, expected, 1, body.length);
        expected[expected.length - 1] = '"';
        return expected;
    }

    private static void assertMatchesOracle(String s) {
        byte[] body = oracleBody(s);
        assertArrayEquals(body, escapedBody(s),
                () -> "escapeJsonToBytes mismatch at length " + s.length());
        assertArrayEquals(expectedQuoted(body), quoted(s),
                () -> "writeJsonString mismatch at length " + s.length());
    }

    @Test
    void everyCharInEverySwarLaneMatchesOracle() {
        final int len = SWAR_MIN + 4; // SWAR loop runs, leaving a 4-char tail
        char[] chars = new char[len];
        Arrays.fill(chars, 'a');
        for (int cp = 0; cp <= 0xFFFF; cp++) {
            final int code = cp;
            final char c = (char) code;
            byte[] one = oracleBody(String.valueOf(c));
            for (int lane = 0; lane < 4; lane++) {
                final int laneIdx = lane;
                chars[laneIdx] = c;
                String s = new String(chars);
                byte[] expectedBody = new byte[laneIdx + one.length + (len - laneIdx - 1)];
                Arrays.fill(expectedBody, 0, laneIdx, (byte) 'a');
                System.arraycopy(one, 0, expectedBody, laneIdx, one.length);
                Arrays.fill(expectedBody, laneIdx + one.length, expectedBody.length, (byte) 'a');
                assertArrayEquals(expectedBody, escapedBody(s),
                        () -> "escape mismatch at U+" + Integer.toHexString(code) + " lane=" + laneIdx);
                assertArrayEquals(expectedQuoted(expectedBody), quoted(s),
                        () -> "quoted mismatch at U+" + Integer.toHexString(code) + " lane=" + laneIdx);
                chars[laneIdx] = 'a';
            }
        }
    }

    @Test
    void everyCharInEveryNativeSwarCharsLaneMatchesOracle() {
        // Exhaustively verify the Native Image char[]-packed SWAR path across all
        // 65,536 UTF-16 chars in every lane of a 4-char word (issue #359).
        final int len = 24;
        char[] chars = new char[len];
        Arrays.fill(chars, 'a');
        // Clean word with non-zero starting offset and odd tail lengths
        assertEquals(24, ByteOutput.scanCleanAsciiSwarChars(chars, 0, 24));
        assertEquals(20, ByteOutput.scanCleanAsciiSwarChars(chars, 0, 23));
        assertEquals(21, ByteOutput.scanCleanAsciiSwarChars(chars, 1, 23));
        assertEquals(2, ByteOutput.scanCleanAsciiSwarChars(chars, 2, 5));

        for (int cp = 0; cp <= 0xFFFF; cp++) {
            final int code = cp;
            final char c = (char) code;
            boolean clean = c >= 0x20 && c < 0x80 && c != '"' && c != '\\';
            for (int lane = 0; lane < 4; lane++) {
                final int laneIdx = lane;
                chars[4 + laneIdx] = c;
                int expected = clean ? len : 4;
                assertEquals(expected, ByteOutput.scanCleanAsciiSwarChars(chars, 0, len),
                        () -> "scanCleanAsciiSwarChars mismatch at U+" + Integer.toHexString(code) + " lane=" + laneIdx);
                chars[4 + laneIdx] = 'a';
            }
        }
    }

    @Test
    void swarThresholdAndTailLengthsMatchOracle() {
        for (int len = 0; len <= 144; len++) {
            String clean = "a".repeat(len);
            assertEquals("\"" + clean + "\"",
                    new String(quoted(clean), StandardCharsets.UTF_8), "clean quoted len=" + len);
            assertEquals(clean,
                    new String(escapedBody(clean), StandardCharsets.UTF_8), "clean body len=" + len);
        }
    }

    @Test
    void dirtyCharsAroundSwarWordsAndScratchWindowsMatchOracle() {
        int[] lengths = {
                SWAR_MIN - 1, SWAR_MIN, SWAR_MIN + 1, SWAR_MIN + 2, SWAR_MIN + 3,
                SWAR_MIN + 4, SWAR_MIN + 5, SWAR_MIN + 16,
                127, 128, 129, 132,
                SCRATCH - 1, SCRATCH, SCRATCH + 1,
                SCRATCH + SWAR_MIN, SCRATCH + SWAR_MIN + 3,
                2 * SCRATCH, 2 * SCRATCH + SWAR_MIN + 3,
        };
        char[] dirty = {'"', '\\', '\u0000', '\n', '\u007f', '\u0080', '\u4e16'};
        for (int len : lengths) {
            for (int pos : new int[]{0, 1, 2, 3, 4, len / 2, len - 5, len - 4, len - 2, len - 1}) {
                if (pos < 0 || pos >= len) continue;
                for (char c : dirty) {
                    char[] chars = new char[len];
                    Arrays.fill(chars, 'a');
                    chars[pos] = c;
                    assertMatchesOracle(new String(chars));
                }
            }
        }
    }

    @Test
    void longCleanAndEscapedStringsWithExactSizedBuffers() {
        String clean = "b".repeat(SCRATCH + SWAR_MIN + 17);
        var tight = new ByteOutput(clean.length());
        tight.writeJsonString(clean);
        assertEquals("\"" + clean + "\"",
                new String(tight.toByteArray(), StandardCharsets.UTF_8));

        String escaped = "c".repeat(237) + "\"" + "d".repeat(SCRATCH + SWAR_MIN - 237);
        assertMatchesOracle(escaped);

        String pairAtWindow = "a".repeat(SCRATCH - 1) + "\uD83D\uDE00" + "z".repeat(SWAR_MIN);
        assertMatchesOracle(pairAtWindow);
        assertTrue(escapedBody(pairAtWindow).length > SCRATCH);
    }

    @Test
    void nativeImagePropertiesInitializesStatelessClassesAndKeepsDupHashSeedRuntime() throws Exception {
        String resource = "META-INF/native-image/io.hyperfoil.tools/jjq-core/native-image.properties";
        ClassLoader cl = ByteOutput.class.getClassLoader();
        try (InputStream in = cl.getResourceAsStream(resource)) {
            assertNotNull(in, "Missing " + resource + " on classpath");
            Properties props = new Properties();
            props.load(in);
            String args = props.getProperty("Args");
            assertNotNull(args, "Args property missing in " + resource);

            java.util.Set<String> buildTime = new java.util.LinkedHashSet<>();
            java.util.Set<String> runTime = new java.util.LinkedHashSet<>();
            for (String token : args.trim().split("\\s+")) {
                if (token.startsWith("--initialize-at-build-time=")) {
                    for (String cls : token.substring("--initialize-at-build-time=".length()).split(",")) {
                        if (!cls.isEmpty()) buildTime.add(cls);
                    }
                } else if (token.startsWith("--initialize-at-run-time=")) {
                    for (String cls : token.substring("--initialize-at-run-time=".length()).split(",")) {
                        if (!cls.isEmpty()) runTime.add(cls);
                    }
                }
            }

            assertTrue(buildTime.contains(ByteOutput.class.getName()),
                    "Expected build-time init for ByteOutput, got: " + buildTime);
            assertTrue(buildTime.contains(SwarUtil.class.getName()),
                    "Expected build-time init for SwarUtil, got: " + buildTime);
            assertTrue(buildTime.contains(JqDocument.class.getName()),
                    "Expected build-time init for JqDocument, got: " + buildTime);
            assertTrue(buildTime.contains(TapeParser.class.getName()),
                    "Expected build-time init for TapeParser, got: " + buildTime);
            assertTrue(buildTime.contains(StrictByteValidator.class.getName()),
                    "Expected build-time init for StrictByteValidator, got: " + buildTime);
            assertTrue(buildTime.contains(JsonByteSkipper.class.getName()),
                    "Expected build-time init for JsonByteSkipper, got: " + buildTime);
            assertTrue(buildTime.contains(FloatDecimalBytes.class.getName()),
                    "Expected build-time init for FloatDecimalBytes, got: " + buildTime);
            assertTrue(buildTime.contains(DoubleParseBytes.class.getName()),
                    "Expected build-time init for DoubleParseBytes, got: " + buildTime);
            assertTrue(buildTime.contains(TemporalUuidBytes.class.getName()),
                    "Expected build-time init for TemporalUuidBytes, got: " + buildTime);
            assertTrue(buildTime.contains(BigNumberBytes.class.getName()),
                    "Expected build-time init for BigNumberBytes, got: " + buildTime);
            assertTrue(buildTime.contains(Base64Bytes.class.getName()),
                    "Expected build-time init for Base64Bytes, got: " + buildTime);

            String seedClass = JqValues.DupHashSeed.class.getName();
            assertTrue(runTime.contains(seedClass),
                    "Expected runtime init for " + seedClass + ", got: " + runTime);
            assertFalse(buildTime.contains(seedClass),
                    seedClass + " must not be build-time initialized");
            assertFalse(buildTime.contains(JqValues.class.getName()),
                    "JqValues should not be build-time initialized in standalone native images");

            // Every referenced class must resolve on the classpath (catches renames/typos)
            for (String cls : buildTime) {
                assertNotNull(Class.forName(cls, false, cl), "Missing build-time class: " + cls);
            }
            for (String cls : runTime) {
                assertNotNull(Class.forName(cls, false, cl), "Missing runtime class: " + cls);
            }

            assertEquals(1L, JqValues.DupHashSeed.SEED & 1L, "DupHashSeed.SEED must be odd");
        }
    }

    @Test
    void controlExpandedFirstWindowLeavesRoomForCleanSecondWindow() {
        // The first 8192-char window expands 6x to 49152 bytes, nearly the
        // initial len*3+14 reservation (49166); the second clean window (8192)
        // must reserve its own room before String.getBytes instead of relying
        // on the first window's slack.
        String s = "\u0001".repeat(SCRATCH) + "a".repeat(SCRATCH);
        assertMatchesOracle(s);
        var tight = new ByteOutput(s.length() * 3 + 14);
        tight.writeJsonString(s);
        byte[] body = oracleBody(s);
        assertArrayEquals(expectedQuoted(body), tight.toByteArray());
    }
}
