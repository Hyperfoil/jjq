package io.hyperfoil.tools.jjq.vector;

import io.hyperfoil.tools.jjq.JqProgram;
import io.hyperfoil.tools.jjq.value.ByteOutput;
import io.hyperfoil.tools.jjq.value.JqDocument;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.jjq.value.JsonParseException;
import io.hyperfoil.tools.jjq.value.ParseOptions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.SplittableRandom;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exhaustive tests for {@link VectorMinifyKernel} (512-bit AVX-512 {@code vpcompressb}
 * and 256-bit AVX2), {@link SimdStructuralValidator#validateCanonical},
 * {@link JqDocument} minify serialization, and {@link JqProgram} identity
 * passthrough parity.
 */
class VectorMinifyKernelTest {

    private static final ParseOptions DEF = ParseOptions.defaults();
    private static final ParseOptions TU = DEF.withDuplicatePolicy(ParseOptions.DuplicatePolicy.TRUST_UNIQUE);
    private static final ParseOptions KEEP_LAST = DEF.withDuplicatePolicy(ParseOptions.DuplicatePolicy.KEEP_LAST);

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String str(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    private static <T> T withVectorDisabled(Supplier<T> action) {
        String prev = System.getProperty("jjq.vector.enabled");
        System.setProperty("jjq.vector.enabled", "false");
        VectorKernels.refreshEnabled();
        try {
            return action.get();
        } finally {
            if (prev == null) System.clearProperty("jjq.vector.enabled");
            else System.setProperty("jjq.vector.enabled", prev);
            VectorKernels.refreshEnabled();
        }
    }

    private static void assertMinifyMatchesBothWidths(byte[] input) {
        byte[] scalarExpected = withVectorDisabled(() -> JqValues.minify(input));
        assertArrayEquals(scalarExpected, JqValues.minify(input), "SPI minify mismatch");

        for (int width : new int[]{512, 256}) {
            byte[] dst = new byte[input.length + 16];
            Arrays.fill(dst, (byte) 'Q');
            int n = VectorMinifyKernel.minifyWithWidth(input, 0, input.length, dst, 8, width);
            assertEquals(scalarExpected.length, n, "width=" + width + " length mismatch");
            assertArrayEquals(scalarExpected, Arrays.copyOfRange(dst, 8, 8 + n),
                    "width=" + width + " content mismatch");
            for (int i = 0; i < 8; i++) assertEquals((byte) 'Q', dst[i]);
            for (int i = 8 + input.length; i < dst.length; i++) assertEquals((byte) 'Q', dst[i]);

            // In-place compaction at same offset and shifted-left offset
            byte[] inPlace = new byte[input.length + 12];
            System.arraycopy(input, 0, inPlace, 6, input.length);
            int nSame = VectorMinifyKernel.minifyWithWidth(inPlace, 6, input.length, inPlace, 6, width);
            assertEquals(scalarExpected.length, nSame, "width=" + width + " in-place same");
            assertArrayEquals(scalarExpected, Arrays.copyOfRange(inPlace, 6, 6 + nSame));

            byte[] inPlaceLeft = new byte[input.length + 12];
            System.arraycopy(input, 0, inPlaceLeft, 6, input.length);
            int nLeft = VectorMinifyKernel.minifyWithWidth(inPlaceLeft, 6, input.length, inPlaceLeft, 2, width);
            assertEquals(scalarExpected.length, nLeft, "width=" + width + " in-place left");
            assertArrayEquals(scalarExpected, Arrays.copyOfRange(inPlaceLeft, 2, 2 + nLeft));
        }
    }

    @Test
    void serviceDiscoveryAndToggle() {
        assertTrue(JqValues.hasActiveMinifyKernel(), "VectorMinifyKernel must be discovered on classpath");
        assertFalse(withVectorDisabled(JqValues::hasActiveMinifyKernel), "Toggle must disable kernel");
    }

    @Test
    void blockBoundaryLengthAndBackslashSweeps() {
        // Length sweep 0..256 B covering sub-block, exact 32/64/128/192/256 boundaries
        for (int pad = 0; pad <= 220; pad++) {
            String doc = "{\n  \"pad\": \"" + "a".repeat(pad) + "\",\n  \"ws\": \" x \\t y \",\n  \"n\": 1\n}";
            assertMinifyMatchesBothWidths(utf8(doc));
        }

        // Backslash runs straddling 32-byte and 64-byte boundaries
        for (int pad : new int[]{24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 56, 57, 58, 59, 60, 61, 62, 63, 64, 65}) {
            for (int bs = 1; bs <= 9; bs++) {
                String slashes = "\\".repeat(bs);
                String val = (bs % 2 == 1)
                        ? "x".repeat(pad) + slashes + "\"  keep  "
                        : "x".repeat(pad) + slashes + "  keep  ";
                String doc = " { \"k\" : \"" + val + "\" , \"v\" : [ 1 , 2 , 3 ] } ";
                assertMinifyMatchesBothWidths(utf8(doc));
            }
        }

        // Already-compact multi-block documents (zero whitespace branch in minify512/minify256)
        StringBuilder compact = new StringBuilder("{");
        for (int i = 0; i < 40; i++) {
            if (i > 0) compact.append(',');
            compact.append("\"k").append(i).append("\":\"value_").append(i).append("_with spaces\"");
        }
        compact.append('}');
        assertMinifyMatchesBothWidths(utf8(compact.toString()));
    }

    @Test
    void unterminatedStringsRejectedAtBothWidths() {
        for (int pad : new int[]{0, 10, 31, 32, 62, 63, 64, 65, 127, 128}) {
            for (String suffix : new String[]{"", "\\", "\\\"", "\\\\\\\""}) {
                byte[] bad = utf8("{\"a\":\"" + "x".repeat(pad) + suffix);
                assertThrows(JsonParseException.class, () -> JqValues.minify(bad));
                for (int width : new int[]{512, 256}) {
                    byte[] dst = new byte[bad.length];
                    assertEquals(-1, VectorMinifyKernel.minifyWithWidth(bad, 0, bad.length, dst, 0, width),
                            "width=" + width + " pad=" + pad + " suffix=" + suffix);
                }
            }
        }
    }

    @Test
    void validateCanonicalParityAtBothWidths() {
        String[] canonical = {
                "{}",
                "[]",
                "null",
                "true",
                "false",
                "\"\"",
                "\"hello\\n\\t\\r\\b\\f\\\"\\\\world\"",
                "\"héllo 🌍 日本語\"",
                "0",
                "-0",
                "123456789012345678901",
                "-123456789012345678901",
                "1234567.89012345",
                "12345678.12345678",
                "0.0001",
                "{\n  \"a\": 1,\n  \"b\": [true, false, null, -0, 3.14159, \"line1\\nline2\"],\n  \"c\": \"x".repeat(1) + "\"\n}",
                // Crosses 4 KiB chunk boundary
                "{\n  \"big\": \"" + "a".repeat(4200) + "\",\n  \"id\": 123456789012345678,\n  \"ok\": true\n}"
        };
        for (String doc : canonical) {
            byte[] raw = utf8(doc);
            byte[] expected = JqValues.serializeToBytes(JqValues.parseStrict(raw, TU));
            for (int width : new int[]{512, 256}) {
                assertTrue(SimdStructuralValidator.validateCanonicalWithWidth(
                                raw, 0, raw.length, 1000, 1000, 10000, 20_000_000, 50_000, width),
                        "Expected canonical=true at width=" + width + " for: " + doc);
            }
            assertArrayEquals(expected, JqValues.minify(raw), "Canonical minify must match parseStrict: " + doc);
            assertArrayEquals(expected, JqProgram.compile(".").applyStrictToBytes(raw, TU));
        }

        String[] nonCanonical = {
                "10.0",
                "0.0",
                "-0.0",
                "1e5",
                "1E-5",
                "11593532.088347",
                "1000000000000000000000",
                "0.000000000000000000001",
                "{\"n\": 10.0}",
                "[1, 2, 10.0]",
                "{\"a\": 11593532.088347}",
                "{\"s\": \"a\\/b\"}",
                "{\"s\": \"\\u0041\"}",
                "{\"s\": \"\\uD83D\\uDE80\"}",
                "{\"k\\/\": 1}",
                "{\"k\\u0041\": 1}",
                "{\"rawCtrl\": \"a\u0001b\"}",
                "{\"rawNul\": \"a\0b\"}",
                // Raw control char inside string in middle block (> 64 B) and tail block
                "{\"pad\": \"" + "a".repeat(70) + "\u0007" + "b".repeat(70) + "\"}",
                "{\"pad\": \"" + "a".repeat(130) + "\u0000\"}",
                // Invalid JSON / invalid UTF-8
                "{\"a\": 01}",
                "{} trailing",
                "{\"a\": [1,]}",
                "\"unterminated"
        };
        for (String doc : nonCanonical) {
            byte[] raw = utf8(doc);
            for (int width : new int[]{512, 256}) {
                assertFalse(SimdStructuralValidator.validateCanonicalWithWidth(
                                raw, 0, raw.length, 1000, 1000, 10000, 20_000_000, 50_000, width),
                        "Expected canonical=false at width=" + width + " for: " + doc);
            }
        }

        // Invalid UTF-8 bytes inside string must fail canonical validation
        byte[] badUtf8 = new byte[]{'"', 'a', (byte) 0xFF, 'b', '"'};
        for (int width : new int[]{512, 256}) {
            assertFalse(SimdStructuralValidator.validateCanonicalWithWidth(
                    badUtf8, 0, badUtf8.length, 1000, 1000, 10000, 20_000_000, 50_000, width));
        }

        // Resource limits enforced by validateCanonical
        byte[] deep = utf8("[[[1]]]");
        assertFalse(SimdStructuralValidator.validateCanonicalWithWidth(deep, 0, deep.length, 2, 1000, 10000, 20_000_000, 50_000, 512));
        assertTrue(SimdStructuralValidator.validateCanonicalWithWidth(deep, 0, deep.length, 3, 1000, 10000, 20_000_000, 50_000, 512));
        byte[] longNum = utf8("{\"n\": 123456}");
        assertFalse(SimdStructuralValidator.validateCanonicalWithWidth(longNum, 0, longNum.length, 100, 5, 10000, 20_000_000, 50_000, 512));
        byte[] longStr = utf8("{\"k\": \"abcdef\"}");
        assertFalse(SimdStructuralValidator.validateCanonicalWithWidth(longStr, 0, longStr.length, 100, 1000, 10000, 5, 50_000, 512));
        byte[] longKey = utf8("{\"abcdef\": 1}");
        assertFalse(SimdStructuralValidator.validateCanonicalWithWidth(longKey, 0, longKey.length, 100, 1000, 10000, 20_000_000, 5, 512));
    }

    @Test
    void realFixturesDocumentAndIdentityParity() throws IOException {
        Path benchData = Path.of("../jjq-benchmark/src/main/resources/benchmark-data");
        if (!Files.isDirectory(benchData)) {
            benchData = Path.of("jjq-benchmark/src/main/resources/benchmark-data");
        }
        String[] names = {"twitter.json", "schema-run.json", "flat-10kb.json", "wide-10kb.json", "nested-10kb.json", "numbers-10kb.json"};
        JqProgram id = JqProgram.compile(".");
        int tested = 0;
        for (String name : names) {
            Path p = benchData.resolve(name);
            if (!Files.exists(p)) continue;
            tested++;
            byte[] raw = Files.readAllBytes(p);
            assertMinifyMatchesBothWidths(raw);

            byte[] expected = withVectorDisabled(() -> JqValues.serializeToBytes(JqValues.parseStrict(raw, TU)));
            JqDocument doc = JqValues.parseDocumentStrict(raw, TU);
            assertArrayEquals(expected, doc.toJsonBytes(), "doc.toJsonBytes: " + name);
            assertEquals(str(expected), doc.toJsonString(), "doc.toJsonString: " + name);

            ByteOutput bo = new ByteOutput(Math.max(64, raw.length));
            doc.appendToBytes(bo);
            assertArrayEquals(expected, bo.toByteArray(), "doc.appendToBytes: " + name);

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            doc.writeTo(baos);
            assertArrayEquals(expected, baos.toByteArray(), "doc.writeTo: " + name);

            JqValue lazy = doc.toLazyJqValue();
            assertArrayEquals(expected, JqValues.serializeToBytes(lazy), "lazy serializeToBytes: " + name);
            JqValues.SerializedBytes sb = JqValues.serializeToByteOutput(lazy);
            assertArrayEquals(expected, Arrays.copyOf(sb.data(), sb.length()), "lazy serializeToByteOutput: " + name);

            assertArrayEquals(expected, id.applyStrictToBytes(raw, TU), "applyStrictToBytes(TU): " + name);
            assertArrayEquals(expected, id.applyStrictToBytes(raw, DEF), "applyStrictToBytes(DEF): " + name);
            assertArrayEquals(expected, id.applyToBytes(raw), "applyToBytes: " + name);
        }
        assertTrue(tested >= 5, "Expected to test real benchmark fixtures, tested=" + tested);
    }

    @Test
    void differentialFuzz5000Rounds() {
        SplittableRandom rng = new SplittableRandom(0x378_3_CAFEBABEL);
        JqProgram id = JqProgram.compile(".");
        for (int round = 0; round < 5000; round++) {
            String json = genRandomJson(rng, 0, rng.nextBoolean());
            byte[] raw = utf8(json);

            // 1. Vector minify (512 & 256) matches scalar minify
            assertMinifyMatchesBothWidths(raw);

            // 2. If validateCanonical accepts (at 512 or 256), raw minify MUST equal strict parse + serialize
            byte[] expectedTu = withVectorDisabled(() -> JqValues.serializeToBytes(JqValues.parseStrict(raw, TU)));
            boolean c512 = SimdStructuralValidator.validateCanonicalWithWidth(
                    raw, 0, raw.length, 1000, 1000, 10000, 20_000_000, 50_000, 512);
            boolean c256 = SimdStructuralValidator.validateCanonicalWithWidth(
                    raw, 0, raw.length, 1000, 1000, 10000, 20_000_000, 50_000, 256);
            assertEquals(c512, c256, "512 vs 256 canonical disagreement on round " + round + ": " + json);
            if (c512) {
                assertArrayEquals(expectedTu, JqValues.minify(raw),
                        "Soundness violation on round " + round + ": " + json);
            }

            // 3. JqDocument & JqProgram identity passthrough match scalar parseStrict
            JqDocument doc = JqValues.parseDocumentStrict(raw, TU);
            assertArrayEquals(expectedTu, doc.toJsonBytes(), "doc.toJsonBytes round " + round + ": " + json);
            assertArrayEquals(expectedTu, JqValues.serializeToBytes(doc.toLazyJqValue()),
                    "lazy round " + round + ": " + json);
            assertArrayEquals(expectedTu, id.applyStrictToBytes(raw, TU),
                    "applyStrictToBytes(TU) round " + round + ": " + json);
            assertArrayEquals(expectedTu, id.applyToBytes(raw),
                    "applyToBytes round " + round + ": " + json);

            byte[] expectedKeepLast = withVectorDisabled(() -> JqValues.serializeToBytes(JqValues.parseStrict(raw, KEEP_LAST)));
            assertArrayEquals(expectedKeepLast, id.applyStrictToBytes(raw, KEEP_LAST),
                    "applyStrictToBytes(KEEP_LAST) round " + round + ": " + json);
        }
    }

    private static String genRandomJson(SplittableRandom rng, int depth, boolean canonicalBiased) {
        if (depth >= 4) return genScalar(rng, canonicalBiased);
        int kind = rng.nextInt(depth == 0 ? 2 : 5);
        String ws = rng.nextBoolean() ? " " : (rng.nextBoolean() ? "\n  " : "");
        if (kind == 0) {
            int n = rng.nextInt(depth == 0 ? 12 : 5);
            StringBuilder sb = new StringBuilder("{").append(ws);
            for (int i = 0; i < n; i++) {
                if (i > 0) sb.append(',').append(ws);
                String key = (i > 0 && !canonicalBiased && rng.nextInt(10) == 0)
                        ? "k0" : genKey(rng, i, canonicalBiased);
                sb.append('"').append(key).append('"').append(ws).append(':').append(ws)
                        .append(genRandomJson(rng, depth + 1, canonicalBiased));
            }
            sb.append(ws).append('}');
            return sb.toString();
        }
        if (kind == 1) {
            int n = rng.nextInt(depth == 0 ? 14 : 5);
            StringBuilder sb = new StringBuilder("[").append(ws);
            for (int i = 0; i < n; i++) {
                if (i > 0) sb.append(',').append(ws);
                sb.append(genRandomJson(rng, depth + 1, canonicalBiased));
            }
            sb.append(ws).append(']');
            return sb.toString();
        }
        return genScalar(rng, canonicalBiased);
    }

    private static String genKey(SplittableRandom rng, int idx, boolean canonicalBiased) {
        int pick = rng.nextInt(canonicalBiased ? 6 : 10);
        return switch (pick) {
            case 0 -> "k" + idx;
            case 1 -> "field_name_" + idx;
            case 2 -> "k\\n" + idx;
            case 3 -> "k\\\"" + idx;
            case 4 -> "é" + idx;
            case 5 -> "k_" + "x".repeat(rng.nextInt(25)) + idx;
            case 6 -> "k\\/" + idx;
            case 7 -> "k\\u0041" + idx;
            default -> "k" + idx;
        };
    }

    private static String genScalar(SplittableRandom rng, boolean canonicalBiased) {
        int pick = rng.nextInt(canonicalBiased ? 10 : 18);
        return switch (pick) {
            case 0 -> "null";
            case 1 -> "true";
            case 2 -> "false";
            case 3 -> Integer.toString(rng.nextInt(-100000, 100000));
            case 4 -> Long.toString(rng.nextLong(-1_000_000_000_000_000_000L, 1_000_000_000_000_000_000L));
            case 5 -> "-0";
            case 6 -> (rng.nextBoolean() ? "-" : "") + rng.nextInt(0, 999999) + "." + (rng.nextInt(1, 9999) * 10 + rng.nextInt(1, 10));
            case 7 -> "\"hello " + "x".repeat(rng.nextInt(40)) + " world\"";
            case 8 -> "\"esc\\n\\t\\r\\\"\\\\end\"";
            case 9 -> "\"utf8 héllo 🌍 日本語\"";
            case 10 -> "10.0";
            case 11 -> "-0.0";
            case 12 -> "1e5";
            case 13 -> "11593532.088347";
            case 14 -> "1000000000000000000000";
            case 15 -> "\"slash\\/u\\u0041\\uD83D\\uDE80\"";
            case 16 -> "\"raw\u0001ctrl\"";
            default -> "0.0001";
        };
    }
}
