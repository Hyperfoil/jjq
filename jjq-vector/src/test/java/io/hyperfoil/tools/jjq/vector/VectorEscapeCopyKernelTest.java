package io.hyperfoil.tools.jjq.vector;

import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JsonEscapeCopyKernel;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;
import java.util.ServiceLoader;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Differential pin for the vector escape-copy kernel (#1B): every shape
 * must agree byte-for-byte with a scalar oracle mirroring the byte-level
 * scanner in {@code ByteOutput.escapeWindowBytes}, plus an end-to-end run
 * through {@link ByteOutput} itself with the kernel discovered via
 * ServiceLoader (jjq-vector's test classpath carries the registration).
 */
class VectorEscapeCopyKernelTest {

    private static final byte POISON = (byte) 0xAB;

    private final VectorEscapeCopyKernel kernel = new VectorEscapeCopyKernel();

    /** Scalar oracle mirroring ByteOutput's byte-level scanner exactly. */
    private static int oracleCopy(byte[] a, int start, int end) {
        for (int i = start; i < end; i++) {
            if (a[i] == '?') return -1; // encode unverifiable: same rule
        }
        int i = start;
        for (; i < end; i++) {
            int b = a[i] & 0xFF;
            if (b < 0x20 || b == '"' || b == '\\') break;
        }
        return i - start;
    }

    private void assertKernelMatchesOracle(byte[] a, int start, int end) {
        int expCount = oracleCopy(a, start, end);
        if (expCount < 0) {
            byte[] actual = new byte[end - start + 8];
            Arrays.fill(actual, POISON);
            assertEquals(-1, kernel.copyCleanUtf8(a, start, end, actual, 3, false),
                    () -> "expected unverifiable ('?' present), len=" + (end - start));
            // Whatever was written before the 0x3F must be a verbatim
            // prefix of the input — the caller discards it by not
            // advancing, so garbage past a correct prefix is a bug.
            for (int k = 0; k < actual.length; k++) {
                if (actual[k] != POISON) {
                    assertEquals(a[start + k - 3], actual[k],
                            "written byte is not the verbatim input prefix");
                }
            }
            return;
        }
        byte[] expected = new byte[end - start + 8];
        byte[] actual = new byte[end - start + 8];
        Arrays.fill(expected, POISON);
        Arrays.fill(actual, POISON);
        int expIdx = 0;
        for (int i = start; i < start + expCount; i++) {
            expected[3 + expIdx++] = a[i];
        }
        int actCount = kernel.copyCleanUtf8(a, start, end, actual, 3, false);
        assertEquals(expCount, actCount, () -> "count mismatch, len=" + (end - start));
        assertArrayEquals(expected, actual, () -> "bytes mismatch (or over-write past count), len=" + (end - start));
    }

    // ------------------------------------------------------------------
    // Route pinning
    // ------------------------------------------------------------------

    @Test
    void serviceLoaderDiscoversKernel() {
        var it = ServiceLoader.load(JsonEscapeCopyKernel.class).iterator();
        assertTrue(it.hasNext(), "jjq-vector service registration missing");
        assertTrue(it.next() instanceof VectorEscapeCopyKernel);
    }

    @Test
    void byteOutputDiscoversTheKernel() throws Exception {
        // ByteOutput loads the kernel once at class-init; the test classpath
        // carries jjq-vector's registration, so the dispatch must find it.
        Field field = ByteOutput.class.getDeclaredField("ESCAPE_KERNEL");
        field.setAccessible(true);
        Object loaded = field.get(null);
        assertTrue(loaded instanceof VectorEscapeCopyKernel,
                "ByteOutput.ESCAPE_KERNEL should resolve to the vector kernel on this classpath");
    }

    @Test
    void kernelIsEnabledOnVectorHardware() {
        assumeTrue(VectorKernels.isSupported());
        assertTrue(kernel.isEnabled());
    }


    /** escapeUtf16 result: (bytes written, escaped). */
    record Utf16Outcome(int written, boolean escaped) {}

    private void assertEscapeUtf16MatchesOracle(String s) {
        // Build UTF-16LE manually: getBytes(UTF_16LE) replaces lone
        // surrogates with U+FFFD, and the kernel's contract covers the
        // faithful encoding (ByteOutput gates surrogate strings away from
        // this route in production).
        byte[] utf16 = new byte[s.length() * 2];
        for (int i = 0; i < s.length(); i++) {
            utf16[2 * i] = (byte) s.charAt(i);
            utf16[2 * i + 1] = (byte) (s.charAt(i) >> 8);
        }
        byte[] actual = new byte[utf16.length * 3 + 16];
        java.util.Arrays.fill(actual, POISON);
        int ret = kernel.escapeUtf16(utf16, 0, utf16.length, actual, 3);
        int written = ret >= 0 ? ret : -ret - 1;
        boolean escaped = ret < 0;
        byte[] expected = oracleEscape(s.toCharArray(), 0, s.length());
        assertEquals(expected.length, written, () -> "length mismatch for " + describe(s));
        assertTrue(escaped == expectEscaped(s), () -> "escaped flag mismatch for " + describe(s));
        for (int i = 0; i < written; i++) {
            final int idx = i;
            assertEquals(expected[i], actual[3 + idx], () -> "byte " + idx + " mismatch for " + describe(s));
        }
        for (int i = 3 + written; i < actual.length; i++) {
            assertEquals(POISON, actual[i], () -> "over-write past result for " + describe(s));
        }
    }

    private static boolean expectEscaped(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == '"' || c == '\\') {
                return true;
            }
        }
        return false;
    }

    private static String describe(String s) {
        return "len=" + s.length() + " head=" + s.substring(0, Math.min(24, s.length()))
                .replace("\\", "\\\\").replace("\n", "\\n");
    }

    // ------------------------------------------------------------------
    // Differential: break positions and lane edges
    // ------------------------------------------------------------------

    @Test
    void slowByteAtEveryPosition() {
        // Every slow byte class planted at every index of a 160-byte
        // clean window (ASCII plus multi-byte UTF-8): crosses 16/32/64-
        // lane boundaries at every residue.
        byte[] slowBytes = {'"', '\\', '\n', '\r', '\t', '\b', '\f', 0x01, 0x1F, 0x00};
        for (byte slow : slowBytes) {
            for (int at = 0; at < 160; at++) {
                byte[] a = cleanBytes(160);
                a[at] = slow;
                assertKernelMatchesOracle(a, 0, 160);
            }
        }
    }

    @Test
    void questionMarkAtEveryPositionReturnsUnverifiable() {
        // A '?' anywhere — before or after the first slow byte, in the
        // break vector, or in the tail — must report -1 untrusted:
        // getBytes(UTF_8) cannot be told apart from a replaced lone
        // surrogate.
        for (int at = 0; at < 160; at++) {
            byte[] a = cleanBytes(160);
            a[at] = '?';
            assertKernelMatchesOracle(a, 0, 160);
        }
        for (int at = 0; at < 160; at++) {
            byte[] a = cleanBytes(160);
            a[at] = '"';
            a[(at + 80) % 160] = '?'; // question mark past the break
            assertKernelMatchesOracle(a, 0, 160);
        }
        for (int at = 155; at < 160; at++) { // inside the masked tail
            byte[] a = cleanBytes(160);
            a[at] = '?';
            assertKernelMatchesOracle(a, 0, 160);
        }
    }

    @Test
    void trustedModeTreatsQuestionMarksAsClean() {
        // After the caller verifies the encode lossless, '?' is a
        // genuine question mark: the kernel copies through it.
        for (int at = 0; at < 160; at += 7) {
            byte[] a = cleanBytes(160);
            a[at] = '?';
            byte[] expected = new byte[168];
            byte[] actual = new byte[168];
            java.util.Arrays.fill(expected, POISON);
            java.util.Arrays.fill(actual, POISON);
            System.arraycopy(a, 0, expected, 3, 160);
            int copied = kernel.copyCleanUtf8(a, 0, 160, actual, 3, true);
            assertEquals(160, copied, "trusted clean run copies everything");
            assertArrayEquals(expected, actual);
        }
    }

    @Test
    void cleanRunsOfEveryLength() {
        for (int len = 0; len <= 200; len++) {
            assertKernelMatchesOracle(cleanBytes(len), 0, len);
        }
        for (int len = 0; len <= 200; len++) {
            assertKernelMatchesOracle(cleanBytes(len + 10), 5, len + 5);
        }
    }

    @Test
    void everyByteClassifiesLikeTheOracle() {
        // All 256 byte values at a position inside the second vector:
        // a mis-classified lane (e.g. unsigned-vs-signed confusion on
        // the 0x20 boundary or multi-byte leads) shows up here.
        for (int b = 0; b <= 0xFF; b++) {
            byte[] a = cleanBytes(96);
            a[33] = (byte) b;
            assertKernelMatchesOracle(a, 0, 96);
        }
    }

    @Test
    void randomFuzz() {
        Random rnd = new Random(20718);
        for (int i = 0; i < 10_000; i++) {
            int len = 1 + rnd.nextInt(300);
            byte[] a = new byte[len];
            for (int j = 0; j < len; j++) {
                int pick = rnd.nextInt(100);
                if (pick < 65) a[j] = (byte) (' ' + rnd.nextInt(95)); // ASCII
                else if (pick < 72) a[j] = (byte) rnd.nextInt(0x20);   // controls
                else if (pick < 80) a[j] = (byte) (0x80 + rnd.nextInt(0x80)); // multi-byte payload
                else if (pick < 85) a[j] = '"';
                else if (pick < 88) a[j] = '\\';
                else if (pick < 91) a[j] = '?';                        // unverifiable
                else a[j] = (byte) (0xC0 + rnd.nextInt(0x40));         // lead bytes
            }
            assertKernelMatchesOracle(a, 0, len);
        }
    }


    @Test
    void escapeUtf16EveryCharValue() {
        for (int cp = 0; cp <= 0xFFFF; cp++) {
            StringBuilder sb = new StringBuilder("abcdefgh");
            sb.append((char) cp);
            sb.append("ijklmnop");
            assertEscapeUtf16MatchesOracle(sb.toString());
        }
    }

    @Test
    void escapeUtf16BoundaryPairs() {
        // Valid and lone surrogates at every position of a 96-char window
        // crossing 32-char vector boundaries at every residue.
        String[] pairShapes = {"\uD83D\uDE00", "\uD83D", "\uDC00", "\uD83D\u0041", "\u0041\uDC00"};
        for (String shape : pairShapes) {
            for (int at = 0; at < 96; at++) {
                assertEscapeUtf16MatchesOracle("x".repeat(at) + shape + "y".repeat(96 - at));
            }
        }
    }

    @Test
    void escapeUtf16DenseDirtyVectors() {
        // Every vector dirty: CJK/escapes throughout, tails of every length.
        for (int len = 64; len <= 160; len++) {
            assertEscapeUtf16MatchesOracle("\u4e2d\u6587".repeat(len / 2 + 1).substring(0, len));
            assertEscapeUtf16MatchesOracle("\n".repeat(len));
            assertEscapeUtf16MatchesOracle(("\\" + "\n").repeat(len / 2));
        }
    }

    @Test
    void escapeUtf16CleanAsciiEveryLength() {
        for (int len = 64; len <= 160; len++) {
            assertEscapeUtf16MatchesOracle("a".repeat(len));
        }
    }

    @Test
    void escapeUtf16RandomFuzz() {
        Random rnd = new Random(20721);
        for (int i = 0; i < 20_000; i++) {
            int len = 1 + rnd.nextInt(200);
            StringBuilder sb = new StringBuilder(len);
            while (sb.length() < len) {
                int pick = rnd.nextInt(100);
                if (pick < 55) {
                    char c = (char) (' ' + rnd.nextInt(95));
                    if (c == '"' || c == '\\' || c == '?') c = 'a';
                    sb.append(c);
                } else if (pick < 65) {
                    sb.append((char) rnd.nextInt(0x20));
                } else if (pick < 75) {
                    sb.append((char) (0x80 + rnd.nextInt(0x80)));
                } else if (pick < 90) {
                    sb.append((char) (0x100 + rnd.nextInt(0xF000)));
                } else if (pick < 95) {
                    sb.append("\uD83D\uDE00");
                } else {
                    sb.append(rnd.nextBoolean() ? "\uD83D" : "\uDC00");
                }
            }
            assertEscapeUtf16MatchesOracle(sb.substring(0, Math.min(len, sb.length())));
        }
    }

    @Test
    void escapeUtf16EmptyAndShort() {
        assertEscapeUtf16MatchesOracle("");
        assertEscapeUtf16MatchesOracle("a");
        assertEscapeUtf16MatchesOracle("\uD83D\uDE00".repeat(40));
    }

    // ------------------------------------------------------------------
    // Zero-allocation ShortVector.fromCharArray clean-prefix copy
    // ------------------------------------------------------------------

    @Test
    void copyCleanCharsEveryCharValueAtEveryLane() {
        char[] scratch = new char[64];
        byte[] dst = new byte[80];
        for (int cp = 0; cp <= 0xFFFF; cp++) {
            final int code = cp;
            char ch = (char) cp;
            boolean clean = ch >= 0x20 && ch < 0x80 && ch != '"' && ch != '\\';
            // Place at lane 0, lane 15 (end of 256-bit), lane 31 (end of 512-bit), lane 47 (512+256 tail)
            for (int pos : new int[] {0, 15, 31, 47}) {
                java.util.Arrays.fill(scratch, 'a');
                scratch[pos] = ch;
                int copied = kernel.copyCleanChars(scratch, 0, 48, dst, 4);
                if (clean) {
                    assertEquals(48, copied, () -> "clean char U+" + Integer.toHexString(code) + " at " + pos);
                    assertEquals((byte) ch, dst[4 + pos]);
                } else {
                    assertTrue(copied <= pos, () -> "dirty char U+" + Integer.toHexString(code)
                            + " at " + pos + " must stop at or before pos, got " + copied);
                    for (int k = 0; k < copied; k++) {
                        assertEquals((byte) 'a', dst[4 + k]);
                    }
                }
            }
        }
    }

    @Test
    void copyCleanCharsAllLengthsAndOffsets() {
        for (int len = 0; len <= 100; len++) {
            char[] scratch = new char[len + 4];
            for (int i = 0; i < len; i++) {
                scratch[i + 2] = (char) (' ' + (i % 90));
                if (scratch[i + 2] == '"' || scratch[i + 2] == '\\') scratch[i + 2] = 'z';
            }
            byte[] dst = new byte[len + 16];
            int copied = kernel.copyCleanChars(scratch, 2, 2 + len, dst, 3);
            assertTrue(copied >= 0 && copied <= len);
            // Every copied byte matches verbatim
            for (int i = 0; i < copied; i++) {
                assertEquals((byte) scratch[2 + i], dst[3 + i], "len=" + len + " i=" + i);
            }
            // Tail not copied is < 16 chars
            assertTrue(len - copied < 16, "len=" + len + " copied=" + copied);
        }
    }

    @Test
    void escapeJsonToBytesShortVectorRangeEndToEnd() throws Exception {
        byteOutputDiscoversTheKernel();
        // Covers 16..63 chars (ShortVector char-scratch path in ByteOutput)
        String[] cases = {
                "Hero 100 alternative name",           // 25 chars
                "https://example.com/hero-100.jpg",    // 32 chars
                "Power set 100 for benchmarking",      // 30 chars
                "a".repeat(16),
                "a".repeat(15) + "\"",
                "a".repeat(16) + "\"",
                "a".repeat(31) + "\\",
                "a".repeat(32) + "\n",
                "a".repeat(20) + "é" + "b".repeat(20),
                "a".repeat(20) + "\u4E2D\u6587" + "b".repeat(10),
                "a".repeat(20) + "\uD83D\uDE00" + "b".repeat(10),
                "a".repeat(20) + "\uD83D" + "b".repeat(10), // lone surrogate
                "a".repeat(63),
        };
        for (String s : cases) {
            ByteOutput out = new ByteOutput(64);
            out.writeJsonString(s);
            byte[] actual = out.toByteArray();
            StringBuilder sb = new StringBuilder("\"");
            io.hyperfoil.tools.jjq.value.JqString.escapeJson(s, sb);
            sb.append('"');
            // Compare via independent oracle for lone-surrogate fidelity
            ByteOutput scalarCheck = new ByteOutput(64);
            System.setProperty("jjq.vector.enabled", "false");
            VectorKernels.refreshEnabled();
            try {
                scalarCheck.writeJsonString(s);
            } finally {
                System.clearProperty("jjq.vector.enabled");
                VectorKernels.refreshEnabled();
            }
            assertArrayEquals(scalarCheck.toByteArray(), actual, () -> "mismatch on: " + s);
        }
    }
    @Test
    void disabledKernelMultiWindowMatchesEnabledOutput() throws Exception {
        byteOutputDiscoversTheKernel();
        String[] cases = {
                "a".repeat(12000),
                "a".repeat(237) + "\"" + "b".repeat(12000),
                "a".repeat(8192) + "\u0001\u0001\u0001\u0001" + "c".repeat(4000),
                "é".repeat(10000),
                "x".repeat(8191) + "\uD83D\uDE00" + "y".repeat(5000),
        };
        for (String s : cases) {
            ByteOutput enabled = new ByteOutput(64);
            enabled.writeJsonString(s);
            byte[] enabledQuoted = enabled.toByteArray();
            ByteOutput enabledBody = new ByteOutput(64);
            enabledBody.escapeJsonToBytes(s);
            byte[] enabledBodyBytes = enabledBody.toByteArray();

            System.setProperty("jjq.vector.enabled", "false");
            VectorKernels.refreshEnabled();
            try {
                ByteOutput disabled = new ByteOutput(64);
                disabled.writeJsonString(s);
                assertArrayEquals(enabledQuoted, disabled.toByteArray(),
                        () -> "quoted mismatch at length " + s.length());
                ByteOutput disabledBody = new ByteOutput(64);
                disabledBody.escapeJsonToBytes(s);
                assertArrayEquals(enabledBodyBytes, disabledBody.toByteArray(),
                        () -> "body mismatch at length " + s.length());
            } finally {
                System.clearProperty("jjq.vector.enabled");
                VectorKernels.refreshEnabled();
            }
        }
    }

    // ------------------------------------------------------------------
    // End-to-end through ByteOutput with the kernel on the classpath
    // ------------------------------------------------------------------

    @Test
    void escapeJsonToBytesMatchesOracleEndToEnd() throws Exception {
        byteOutputDiscoversTheKernel();
        String[] values = {
                "x".repeat(64), // at the dispatch cutoff
                "x".repeat(65),
                "x".repeat(2048),
                "x".repeat(8192), // exactly one scratch window
                "x".repeat(8193), // first multi-window value
                "x".repeat(20000), // several windows
                "x".repeat(100) + "\"" + "y".repeat(100),
                "x".repeat(100) + "\n" + "y".repeat(100),
                "x".repeat(8300) + "\"" + "y".repeat(200), // break past the first window
                "é".repeat(200), // non-ASCII from the start
                "x".repeat(200) + "\u4E2D\u6587" + "y".repeat(200),
                "x".repeat(100) + "\uD83D\uDE00" + "y".repeat(100), // surrogate pair
                "x".repeat(100) + "\uD83D" + "y".repeat(100), // lone surrogate: malformed, char route
                "\uD83D\uDE00".repeat(100), // all supplementary
                "x".repeat(100) + "\uDE00" + "y".repeat(100), // lone low surrogate
                "",
                "short",
                "quote\"in\"the\"middle of a longer string value for the kernel path",
        };
        for (String s : values) {
            ByteOutput out = new ByteOutput(64);
            out.escapeJsonToBytes(s);
            assertArrayEquals(oracleEscape(s.toCharArray(), 0, s.length()),
                    out.toByteArray(), () -> "end-to-end mismatch, len=" + s.length());
        }
    }

    @Test
    void escapeCharsExhaustivePoisonTightCapacityAndFuzz() {
        // 1. Poison-guard + oracle parity for every single char value 0..0xFFFF at lanes 0, 15, 31, 32, 63
        char[] scratch = new char[68];
        byte[] dst = new byte[68 * 6 + 16];
        for (int cp = 0; cp <= 0xFFFF; cp++) {
            final int code = cp;
            char ch = (char) cp;
            for (int pos : new int[] {0, 15, 31, 32, 63}) {
                Arrays.fill(scratch, 'a');
                scratch[pos] = ch;
                Arrays.fill(dst, POISON);
                long res = kernel.escapeChars(scratch, 0, 64, dst, 4);
                int consumed = res >= 0L ? (int) res : (int) ((res >>> 31) & 0x7FFF_FFFFL);
                int written = res >= 0L ? (int) res : (int) (res & 0x7FFF_FFFFL);
                boolean escaped = res < 0L && (res & (1L << 62)) != 0L;
                assertTrue(consumed >= 0 && consumed <= 64);
                assertTrue(written >= 0 && 4 + written <= dst.length);
                // Poison untouched before dstOff and after dstOff + written
                for (int k = 0; k < 4; k++) {
                    assertEquals(POISON, dst[k], () -> "overwrote before dstOff for U+" + Integer.toHexString(code));
                }
                for (int k = 4 + written; k < dst.length; k++) {
                    assertEquals(POISON, dst[k], () -> "overwrote past written for U+" + Integer.toHexString(code));
                }
                byte[] expectedPrefix = oracleEscape(scratch, 0, consumed);
                assertArrayEquals(expectedPrefix, Arrays.copyOfRange(dst, 4, 4 + written),
                        () -> "prefix mismatch for U+" + Integer.toHexString(code) + " at " + pos);
                boolean expectedEscaped = ch < 0x20 || ch == '"' || ch == '\\';
                if (consumed > pos) {
                    assertEquals(expectedEscaped, escaped,
                            () -> "escaped flag mismatch for U+" + Integer.toHexString(code));
                }
            }
        }

        // 2. Tight dst capacity: 100% control chars (6x expansion) must stop cleanly without AIOOBE
        String allCtrl = "\u0001".repeat(200);
        char[] ctrlChars = allCtrl.toCharArray();
        byte[] tightDst = new byte[120];
        Arrays.fill(tightDst, POISON);
        long tightRes = kernel.escapeChars(ctrlChars, 0, ctrlChars.length, tightDst, 0);
        int tConsumed = tightRes >= 0L ? (int) tightRes : (int) ((tightRes >>> 31) & 0x7FFF_FFFFL);
        int tWritten = tightRes >= 0L ? (int) tightRes : (int) (tightRes & 0x7FFF_FFFFL);
        assertTrue(tConsumed <= 200 && tWritten <= tightDst.length);
        assertArrayEquals(oracleEscape(ctrlChars, 0, tConsumed), Arrays.copyOf(tightDst, tWritten));

        // End-to-end ByteOutput on 100% control chars + surrogate pairs on 32/8192 boundaries
        String[] edgeStrings = {
                allCtrl,
                "\u0000".repeat(9000), // multi-window 6x expansion
                "a".repeat(31) + "\uD83D\uDE00" + "b".repeat(40), // surrogate pair crossing 32-char boundary
                "a".repeat(63) + "\uD83D\uDE00" + "b".repeat(40), // surrogate pair crossing 64-char boundary
                "a".repeat(8191) + "\uD83D\uDE00" + "b".repeat(40), // surrogate pair crossing 8192 window boundary
                "a".repeat(31) + "\uD83D" + "b".repeat(40), // lone high at boundary
                "a".repeat(50) + "?" + "b".repeat(50) + "\"" + "c".repeat(50), // '?' + escape
                "a".repeat(100) + "é" + "b".repeat(100) + "\"" + "c".repeat(100), // sparse non-ASCII + escape
        };
        for (String s : edgeStrings) {
            byte[] expectedBody = oracleEscape(s.toCharArray(), 0, s.length());
            ByteOutput out1 = new ByteOutput(32);
            out1.escapeJsonToBytes(s);
            assertArrayEquals(expectedBody, out1.toByteArray(), "escapeJsonToBytes len=" + s.length());

            ByteOutput out2 = new ByteOutput(32);
            out2.writeJsonString(s);
            byte[] expectedQuoted = new byte[expectedBody.length + 2];
            expectedQuoted[0] = '"';
            System.arraycopy(expectedBody, 0, expectedQuoted, 1, expectedBody.length);
            expectedQuoted[expectedQuoted.length - 1] = '"';
            assertArrayEquals(expectedQuoted, out2.toByteArray(), "writeJsonString len=" + s.length());
        }

        // 3. 2,000-case randomized differential fuzz (clean, sparse/dense escapes, mixed UTF-16, surrogates)
        Random rnd = new Random(20261203L);
        char[] pool = {'a', 'b', 'Z', ' ', '?', '"', '\\', '\n', '\r', '\t', '\b', '\f',
                '\u0000', '\u0007', '\u001F', '\u007F', '\u00e9', '\u4E2D', '\uD83D', '\uDE00'};
        for (int trial = 0; trial < 2000; trial++) {
            int len = switch (trial % 5) {
                case 0 -> rnd.nextInt(40);
                case 1 -> 32 + rnd.nextInt(128);
                case 2 -> 256 + rnd.nextInt(1024);
                case 3 -> 8180 + rnd.nextInt(40); // around 8192 window edge
                default -> 64 + rnd.nextInt(512);
            };
            int dirtyProb = switch (trial % 4) {
                case 0 -> 0;   // clean
                case 1 -> 2;   // 2% sparse
                case 2 -> 15;  // 15% dense
                default -> 45; // 45% heavy mixed
            };
            StringBuilder sb = new StringBuilder(len);
            for (int k = 0; k < len; k++) {
                if (rnd.nextInt(100) < dirtyProb) {
                    char c = pool[rnd.nextInt(pool.length)];
                    sb.append(c);
                    if (c == '\uD83D' && rnd.nextBoolean() && k + 1 < len) {
                        sb.append('\uDE00');
                        k++;
                    }
                } else {
                    sb.append((char) ('a' + rnd.nextInt(26)));
                }
            }
            String s = sb.toString();
            byte[] expectedBody = oracleEscape(s.toCharArray(), 0, s.length());
            ByteOutput o = new ByteOutput(32);
            boolean esc = o.escapeJsonToBytes(s);
            assertArrayEquals(expectedBody, o.toByteArray(), "fuzz trial=" + trial + " len=" + len);
            boolean expEsc = false;
            for (int k = 0; k < s.length(); k++) {
                char c = s.charAt(k);
                if (c < 0x20 || c == '"' || c == '\\') {
                    expEsc = true;
                    break;
                }
            }
            assertEquals(expEsc, esc, "fuzz escaped flag trial=" + trial);

            ByteOutput oq = new ByteOutput(32);
            oq.writeJsonString(s);
            byte[] quoted = oq.toByteArray();
            assertEquals('"', quoted[0]);
            assertEquals('"', quoted[quoted.length - 1]);
            assertArrayEquals(expectedBody, Arrays.copyOfRange(quoted, 1, quoted.length - 1),
                    "fuzz writeJsonString trial=" + trial);
        }
    }

    /**
     * Hand-rolled JSON string-body oracle over UTF-16 code units —
     * the same shape as the exhaustive test in jjq-core: escapes for
     * the slow set, '?' for lone surrogates, 4-byte form for pairs.
     */
    private static byte[] oracleEscape(char[] a, int start, int end) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(end - start + 8);
        for (int i = start; i < end; i++) {
            char c = a[i];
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
                    } else if (Character.isHighSurrogate(c) && i + 1 < end
                            && Character.isLowSurrogate(a[i + 1])) {
                        int cp = Character.toCodePoint(c, a[++i]);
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

    /** Clean UTF-8 bytes: printable ASCII and whole multi-byte sequences. */
    private static byte[] cleanBytes(int len) {
        byte[] a = new byte[len];
        Random rnd = new Random(20719);
        String pool = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789 .,-_é中";
        byte[] encoded = pool.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < len; i++) {
            a[i] = encoded[rnd.nextInt(encoded.length)];
        }
        return a;
    }
}
