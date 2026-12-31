package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class Utf8Test {

    @Test
    void validInputs() {
        assertEquals(-1, Utf8.validate(new byte[0], 0, 0));
        assertValid("hello");
        assertValid("caf\u00e9"); // 2-byte
        assertValid("\u20ac100"); // 3-byte
        assertValid("\uD83D\uDE00"); // 4-byte astral
        assertValid("a\u00e9b\u20acc\uD83D\uDE00d");
    }

    @Test
    void loneContinuationAndLeadBytes() {
        assertEquals(1, Utf8.validate(new byte[]{'a', (byte) 0x80}, 0, 2));
        assertEquals(0, Utf8.validate(new byte[]{(byte) 0xC0, (byte) 0xAF}, 0, 2)); // overlong /
        assertEquals(0, Utf8.validate(new byte[]{(byte) 0xC1, (byte) 0xBF}, 0, 2)); // overlong
        assertEquals(0, Utf8.validate(new byte[]{(byte) 0xF5, (byte) 0x80}, 0, 2)); // above max
        assertEquals(0, Utf8.validate(new byte[]{(byte) 0xFF}, 0, 1));
        assertEquals(0, Utf8.validate(new byte[]{(byte) 0xFE}, 0, 1));
    }

    @Test
    void truncatedSequencesReportLeadByte() {
        assertEquals(1, Utf8.validate(new byte[]{'a', (byte) 0xC3}, 0, 2));
        assertEquals(0, Utf8.validate(new byte[]{(byte) 0xE2, (byte) 0x82}, 0, 2));
        assertEquals(0, Utf8.validate(new byte[]{(byte) 0xF0, (byte) 0x9F, (byte) 0x98}, 0, 3));
    }

    @Test
    void overlongThreeByte() {
        assertEquals(0, Utf8.validate(new byte[]{(byte) 0xE0, (byte) 0x80, (byte) 0xAF}, 0, 3));
        assertEquals(-1, Utf8.validate(new byte[]{(byte) 0xE0, (byte) 0xA0, (byte) 0x80}, 0, 3));
    }

    @Test
    void surrogatesRejected() {
        assertEquals(0, Utf8.validate(new byte[]{(byte) 0xED, (byte) 0xA0, (byte) 0x80}, 0, 3)); // D800
        assertEquals(-1, Utf8.validate(new byte[]{(byte) 0xED, (byte) 0x9F, (byte) 0xBF}, 0, 3)); // D7FF ok
    }

    @Test
    void aboveMaximumRejected() {
        assertEquals(0, Utf8.validate(new byte[]{(byte) 0xF4, (byte) 0x90, (byte) 0x80, (byte) 0x80}, 0, 4));
        assertEquals(-1, Utf8.validate(new byte[]{(byte) 0xF4, (byte) 0x8F, (byte) 0xBF, (byte) 0xBF}, 0, 4)); // 10FFFF ok
    }

    @Test
    void badContinuation() {
        assertEquals(0, Utf8.validate(new byte[]{(byte) 0xC3, (byte) 0x28}, 0, 2));
    }

    @Test
    void offsetAndLengthHonored() {
        byte[] bytes = "a\u00e9".getBytes(StandardCharsets.UTF_8); // [a, C3, A9]
        assertEquals(-1, Utf8.validate(bytes, 0, 1));
        assertEquals(-1, Utf8.validate(bytes, 0, 3));
        assertEquals(1, Utf8.validate(bytes, 1, 1)); // truncated C3
        byte[] bad = {(byte) 0x80};
        assertEquals(-1, Utf8.validate(new byte[]{'a', (byte) 0x80}, 0, 1)); // outside range
        assertEquals(0, Utf8.validate(bad, 0, 1));
    }

    @Test
    void wordBoundariesKeepOffsets() {
        // Multibyte sequences straddling 8-byte lanes, invalid leads at
        // every lane offset, and truncated tails: the word skip must never
        // move or mask an error offset.
        StringBuilder prefix = new StringBuilder();
        for (int i = 0; i < 100; i++) prefix.append('x');
        String twoByte = "\u00e9"; // C3 A9
        String threeByte = "\u20ac"; // E2 82 AC
        String fourByte = "\uD83D\uDE00"; // F0 9F 98 80
        assertEquals(-1, Utf8.validate((prefix + twoByte + "yyyyyyyy" + threeByte
                + "zzzzzzzz" + fourByte + "0123456789").getBytes(StandardCharsets.UTF_8), 0, 135));
        for (int lane = 0; lane < 8; lane++) {
            byte[] bytes = new byte[64];
            java.util.Arrays.fill(bytes, (byte) 'a');
            bytes[lane] = (byte) 0x80; // lone continuation
            assertEquals(lane, Utf8.validate(bytes, 0, 64), "lane " + lane);
        }
        for (int i = 56; i < 64; i++) {
            byte[] truncated = new byte[64];
            java.util.Arrays.fill(truncated, (byte) 'a');
            truncated[i] = (byte) 0xE2; // 3-byte lead with no continuations
            assertEquals(i, Utf8.validate(truncated, 0, 64), "truncated at " + i);
        }
        byte[] overlong = new byte[72];
        java.util.Arrays.fill(overlong, (byte) 'a');
        overlong[63] = (byte) 0xC0;
        overlong[64] = (byte) 0xAF;
        assertEquals(63, Utf8.validate(overlong, 0, 72));
    }

    @Test
    void bulkReentryKeepsOffsets() {
        // Issue #160: complete 2/3/4-byte sequences starting at every lane
        // offset exercise the bulk re-entry loop; a malformed lead after
        // several sequences must still report its exact offset.
        for (String ch : new String[]{"\u00e9", "\u20ac", "\uD83D\uDE00"}) {
            byte[] enc = ch.getBytes(StandardCharsets.UTF_8);
            for (int at = 60; at < 76; at++) {
                byte[] bytes = new byte[at + enc.length + 20];
                java.util.Arrays.fill(bytes, (byte) 'q');
                System.arraycopy(enc, 0, bytes, at, enc.length);
                assertEquals(-1, Utf8.validate(bytes, 0, bytes.length), ch + " at " + at);
            }
        }
        String doc = "x".repeat(100) + "\u00e9" + "y".repeat(100) + "\u20ac"
                + "z".repeat(100) + "\uD83D\uDE00" + "w".repeat(100);
        byte[] good = doc.getBytes(StandardCharsets.UTF_8);
        assertEquals(-1, Utf8.validate(good, 0, good.length));
        byte[] bad = good.clone();
        bad[250] = (byte) 0x80; // lone continuation past several sequences
        assertEquals(250, Utf8.validate(bad, 0, bad.length));
        bad = good.clone();
        bad[bad.length - 1] = (byte) 0xC3; // truncated tail past re-entries
        assertEquals(bad.length - 1, Utf8.validate(bad, 0, bad.length));
    }

    @Test
    void sharedSequenceHelperContract() {
        // Issue #190: the package-private sequence helper shared by Utf8
        // and StructuralIndexer returns the offset just past a valid
        // sequence, or -1 when malformed. Both callers translate -1 into
        // their own error form (lead offset vs exception) without
        // re-encoding the rules.
        byte[] two = {(byte) 0xC3, (byte) 0xA9};
        assertEquals(2, Utf8.sequenceEnd(two, 0, 2));
        byte[] three = {(byte) 0xE2, (byte) 0x82, (byte) 0xAC};
        assertEquals(3, Utf8.sequenceEnd(three, 0, 3));
        byte[] four = {(byte) 0xF0, (byte) 0x9F, (byte) 0x98, (byte) 0x80};
        assertEquals(4, Utf8.sequenceEnd(four, 0, 4));
        // Malformed of every class reports -1; the caller owns the offset.
        assertEquals(-1, Utf8.sequenceEnd(new byte[]{(byte) 0x80}, 0, 1));
        assertEquals(-1, Utf8.sequenceEnd(new byte[]{(byte) 0xC0, (byte) 0xAF}, 0, 2));
        assertEquals(-1, Utf8.sequenceEnd(new byte[]{(byte) 0xC3, (byte) 0x28}, 0, 2));
        assertEquals(-1, Utf8.sequenceEnd(new byte[]{(byte) 0xE0, (byte) 0x80, (byte) 0xAF}, 0, 3));
        assertEquals(-1, Utf8.sequenceEnd(new byte[]{(byte) 0xED, (byte) 0xA0, (byte) 0x80}, 0, 3));
        assertEquals(-1, Utf8.sequenceEnd(new byte[]{(byte) 0xF4, (byte) 0x90, (byte) 0x80, (byte) 0x80}, 0, 4));
        assertEquals(-1, Utf8.sequenceEnd(new byte[]{(byte) 0xF5}, 0, 1));
        // Truncated sequences report -1 regardless of how many bytes remain.
        assertEquals(-1, Utf8.sequenceEnd(new byte[]{(byte) 0xE2, (byte) 0x82}, 0, 2));
        assertEquals(-1, Utf8.sequenceEnd(new byte[]{(byte) 0xF0, (byte) 0x9F, (byte) 0x98}, 0, 3));
        // Mid-buffer starts work: end offsets are absolute.
        byte[] buf = {'a', (byte) 0xE2, (byte) 0x82, (byte) 0xAC, 'b'};
        assertEquals(4, Utf8.sequenceEnd(buf, 1, 5));
    }

    private static void assertValid(String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        assertEquals(-1, Utf8.validate(bytes, 0, bytes.length), s);
    }

    @Test
    void everyLeadByteAtEveryMod16Offset() {
        // Issue #193: lead classification must not depend on word alignment.
        // Every possible first byte, placed at every offset modulo 16 in an
        // otherwise-ASCII buffer. ASCII bytes are valid; anything else alone
        // is malformed at exactly its own offset.
        for (int value = 0; value < 256; value++) {
            for (int at = 0; at < 16; at++) {
                // 80 bytes so the 8-byte word skip engages; the probe sits
                // at every lane offset modulo 16.
                byte[] bytes = new byte[80];
                java.util.Arrays.fill(bytes, (byte) 'a');
                bytes[at] = (byte) value;
                int expected = value < 0x80 ? -1 : at;
                assertEquals(expected, Utf8.validate(bytes, 0, bytes.length),
                        String.format("byte 0x%02X at %d", value, at));
            }
        }
    }

    @Test
    void sequencesCrossingSixteenByteBoundaries() {
        // Valid 2/3/4-byte sequences starting at every offset across 8- and
        // 16-byte boundaries, plus truncated variants reporting the lead.
        String[] chars = {"\u00e9", "\u20ac", "\uD83D\uDE00"};
        for (String ch : chars) {
            byte[] enc = ch.getBytes(StandardCharsets.UTF_8);
            for (int at = 0; at < 24; at++) {
                // 96 bytes so the word skip engages and the sequence crosses
                // 8- and 16-byte boundaries at every residue.
                byte[] bytes = new byte[96];
                java.util.Arrays.fill(bytes, (byte) 'q');
                System.arraycopy(enc, 0, bytes, at, enc.length);
                assertEquals(-1, Utf8.validate(bytes, 0, bytes.length),
                        ch + " at " + at);
                // Truncate the sequence by one byte: the lead offset reports.
                byte[] cut = java.util.Arrays.copyOf(bytes, at + enc.length - 1);
                assertEquals(at, Utf8.validate(cut, 0, cut.length),
                        "truncated " + ch + " at " + at);
            }
        }
    }

    @Test
    void nonzeroOffsetRanges() {
        // Ranges starting mid-buffer: a complete sequence at a nonzero
        // offset validates; a range starting on a continuation byte of an
        // otherwise-valid sequence reports that byte.
        byte[] bytes = ("ab\u00e9cd\u20acef").getBytes(StandardCharsets.UTF_8);
        assertEquals(-1, Utf8.validate(bytes, 2, bytes.length - 2));
        assertEquals(-1, Utf8.validate(bytes, 0, bytes.length));
        // bytes[3] is the A9 continuation of C3 A9 ("\u00e9" starts at 2).
        assertEquals(3, Utf8.validate(bytes, 3, bytes.length - 3));
        // Single-byte range on a lead reports truncation at the lead.
        assertEquals(2, Utf8.validate(bytes, 2, 1));
        // Range ending exactly at a sequence end is valid.
        assertEquals(-1, Utf8.validate(bytes, 0, 4));
    }

    @Test
    void secondByteBoundaryValues() {
        // Each special second-byte rule pinned on both sides of its edge.
        // E0: second byte must be >= A0 (else overlong).
        assertEquals(0, Utf8.validate(new byte[]{(byte) 0xE0, (byte) 0x9F, (byte) 0xBF}, 0, 3));
        assertEquals(-1, Utf8.validate(new byte[]{(byte) 0xE0, (byte) 0xA0, (byte) 0x80}, 0, 3));
        // ED: second byte must be <= 9F (else surrogate).
        assertEquals(-1, Utf8.validate(new byte[]{(byte) 0xED, (byte) 0x9F, (byte) 0xBF}, 0, 3)); // D7FF
        assertEquals(0, Utf8.validate(new byte[]{(byte) 0xED, (byte) 0xA0, (byte) 0x80}, 0, 3)); // D800
        assertEquals(0, Utf8.validate(new byte[]{(byte) 0xED, (byte) 0xBF, (byte) 0xBF}, 0, 3)); // DFFF
        // F0: second byte must be >= 90 (else overlong).
        assertEquals(0, Utf8.validate(new byte[]{(byte) 0xF0, (byte) 0x8F, (byte) 0xBF, (byte) 0xBF}, 0, 4));
        assertEquals(-1, Utf8.validate(new byte[]{(byte) 0xF0, (byte) 0x90, (byte) 0x80, (byte) 0x80}, 0, 4));
        // F4: second byte must be <= 8F (else above U+10FFFF).
        assertEquals(-1, Utf8.validate(new byte[]{(byte) 0xF4, (byte) 0x8F, (byte) 0xBF, (byte) 0xBF}, 0, 4));
        assertEquals(0, Utf8.validate(new byte[]{(byte) 0xF4, (byte) 0x90, (byte) 0x80, (byte) 0x80}, 0, 4));
        // C2..DF always need exactly one continuation.
        assertEquals(-1, Utf8.validate(new byte[]{(byte) 0xC2, (byte) 0x80}, 0, 2));
        assertEquals(-1, Utf8.validate(new byte[]{(byte) 0xDF, (byte) 0xBF}, 0, 2));
        assertEquals(0, Utf8.validate(new byte[]{(byte) 0xDF, (byte) 0xC0}, 0, 2));
    }

    @Test
    void bulkTailAndAlignmentBoundaries() {
        // Every length 64..140 exercises every residue mod 32 and mod 8 (0..7 tail bytes),
        // both at offset 0 and with non-zero offset flanked by invalid/NUL sentinels.
        for (int len = 64; len <= 140; len++) {
            byte[] buf = new byte[len + 10];
            java.util.Arrays.fill(buf, (byte) 'a');
            buf[4] = (byte) 0xFF;
            buf[5 + len] = (byte) 0xFF;
            assertEquals(-1, Utf8.validate(buf, 5, len), "validate slice len=" + len);
            assertEquals(-1, Utf8.validateNoNul(buf, 5, len), "validateNoNul slice len=" + len);

            buf[4] = 0;
            buf[5 + len] = 0;
            assertEquals(-1, Utf8.validateNoNul(buf, 5, len), "validateNoNul NUL sentinels len=" + len);

            // Corrupt the very first byte and each of the final 8 tail bytes.
            for (int badOff : new int[]{0, len - 8, len - 4, len - 1}) {
                byte[] bad = new byte[len + 10];
                java.util.Arrays.fill(bad, (byte) 'a');
                bad[5 + badOff] = (byte) 0x80;
                assertEquals(5 + badOff, Utf8.validate(bad, 5, len),
                        "validate bad at " + badOff + " len=" + len);
                assertEquals(5 + badOff, Utf8.validateNoNul(bad, 5, len),
                        "validateNoNul bad at " + badOff + " len=" + len);
            }
        }
    }

    @Test
    void denseAlternatingAndMixedUnicodeValidation() {
        String[] inputs = {
                "\u00e9".repeat(80),                       // dense 2-byte
                "\u65e5\u672c\u8a9e".repeat(40),           // dense 3-byte CJK
                "\uD83D\uDE00".repeat(40),                 // dense 4-byte emoji
                "a\u00e9".repeat(60),                      // alternating 1 ASCII + 2-byte
                ("x".repeat(40) + "\u20ac" + "y".repeat(35) + "\uD83D\uDE00").repeat(4) + "tail123"
        };
        for (String s : inputs) {
            byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
            assertTrue(bytes.length >= 64);
            assertEquals(-1, Utf8.validate(bytes, 0, bytes.length));
            assertEquals(-1, Utf8.validateNoNul(bytes, 0, bytes.length));

            // Single corrupt byte at start, middle, and final byte.
            for (int pos : new int[]{0, bytes.length / 2, bytes.length - 1}) {
                byte[] bad = bytes.clone();
                bad[pos] = (byte) 0xFF;
                int expected = pos;
                // Replacing a continuation byte invalidates the sequence starting at its lead byte.
                while (expected > 0 && Utf8.isContinuation(bytes[expected])) expected--;
                assertEquals(expected, Utf8.validate(bad, 0, bad.length));
                assertEquals(expected, Utf8.validateNoNul(bad, 0, bad.length));
            }
        }
    }

    @Test
    void validateNoNulPrecedenceAcrossMixedAndTailPaths() {
        // 1. NUL at start, 32-byte boundary, 64-byte boundary, and very last byte.
        int len = 100;
        for (int nulPos : new int[]{0, 31, 32, 63, 64, 92, 99}) {
            byte[] b = new byte[len];
            java.util.Arrays.fill(b, (byte) 'k');
            b[nulPos] = 0;
            assertEquals(-(nulPos + 2), Utf8.validateNoNul(b, 0, len), "nulPos=" + nulPos);
            // A second later NUL must still report the first NUL.
            if (nulPos + 5 < len) {
                b[nulPos + 5] = 0;
                assertEquals(-(nulPos + 2), Utf8.validateNoNul(b, 0, len), "two NULs first=" + nulPos);
            }
        }
        // 2. NUL in prefix followed by malformed UTF-8 -> malformed UTF-8 takes precedence.
        byte[] nulThenBad = new byte[100];
        java.util.Arrays.fill(nulThenBad, (byte) 'k');
        nulThenBad[10] = 0;
        nulThenBad[85] = (byte) 0xFE;
        assertEquals(85, Utf8.validateNoNul(nulThenBad, 0, nulThenBad.length));

        // 3. Valid UTF-8 before NUL (enters validateNoNulMixed), alone and with later malformed UTF-8.
        byte[] utf8ThenNul = ("a".repeat(20) + "\u65e5\u672c" + "b".repeat(20) + "\0" + "c".repeat(40))
                .getBytes(StandardCharsets.UTF_8);
        int nulIdx = 20 + 6 + 20;
        assertEquals(-(nulIdx + 2), Utf8.validateNoNul(utf8ThenNul, 0, utf8ThenNul.length));

        byte[] utf8NulBad = utf8ThenNul.clone();
        utf8NulBad[utf8NulBad.length - 3] = (byte) 0x80;
        assertEquals(utf8NulBad.length - 3, Utf8.validateNoNul(utf8NulBad, 0, utf8NulBad.length));

        // 4. Malformed UTF-8 before NUL -> reports malformed UTF-8.
        byte[] badThenNul = utf8ThenNul.clone();
        badThenNul[20] = (byte) 0xFF;
        assertEquals(20, Utf8.validateNoNul(badThenNul, 0, badThenNul.length));
    }

    @Test
    void validateNoNulCheckPrintableBoundariesAndPrecedence() {
        // Pure printable ASCII across small (<64) and bulk (>=64) lengths, with/without outer JSON ws
        for (int len : new int[]{0, 1, 7, 8, 31, 32, 63, 64, 65, 95, 96, 103, 104, 200}) {
            byte[] plain = "a".repeat(len).getBytes(StandardCharsets.US_ASCII);
            assertEquals(Utf8.VALID_PRINTABLE_ASCII,
                    Utf8.validateNoNulCheckPrintable(plain, 0, plain.length), "plain len=" + len);

            byte[] wrapped = ("\n\t " + "a".repeat(len) + "\r\n").getBytes(StandardCharsets.US_ASCII);
            assertEquals(Utf8.VALID_PRINTABLE_ASCII,
                    Utf8.validateNoNulCheckPrintable(wrapped, 0, wrapped.length), "wrapped len=" + len);
        }

        // Control bytes (0x01, 0x09, 0x0A, 0x1F) inside interior -> valid (-1), NOT printable
        for (int ctrl : new int[]{0x01, 0x09, 0x0A, 0x1F}) {
            for (int len : new int[]{20, 120}) {
                for (int pos : new int[]{1, len / 2, len - 2}) {
                    byte[] b = new byte[len];
                    java.util.Arrays.fill(b, (byte) 'x');
                    b[pos] = (byte) ctrl;
                    assertEquals(-1, Utf8.validateNoNulCheckPrintable(b, 0, len),
                            "ctrl=" + ctrl + " len=" + len + " pos=" + pos);
                }
            }
        }

        // Valid UTF-8 inside interior -> valid (-1), NOT printable
        byte[] utf8Large = ("a".repeat(80) + "café 日本語 😀" + "b".repeat(40))
                .getBytes(StandardCharsets.UTF_8);
        assertEquals(-1, Utf8.validateNoNulCheckPrintable(utf8Large, 0, utf8Large.length));

        // Leading/trailing NUL and interior NUL -> exact -(offset + 2), never trimmed as whitespace
        byte[] leadNul = ("\0" + "a".repeat(80)).getBytes(StandardCharsets.US_ASCII);
        assertEquals(-2, Utf8.validateNoNulCheckPrintable(leadNul, 0, leadNul.length));
        byte[] trailNul = ("a".repeat(80) + "\0").getBytes(StandardCharsets.US_ASCII);
        assertEquals(-(80 + 2), Utf8.validateNoNulCheckPrintable(trailNul, 0, trailNul.length));

        // UTF-8-before-NUL precedence preserved when NUL precedes malformed UTF-8
        byte[] nulThenBad = new byte[120];
        java.util.Arrays.fill(nulThenBad, (byte) 'k');
        nulThenBad[40] = 0;
        nulThenBad[100] = (byte) 0xFF;
        assertEquals(100, Utf8.validateNoNulCheckPrintable(nulThenBad, 0, nulThenBad.length));

        // Non-zero slice offset flanked by invalid/NUL sentinels
        byte[] slice = new byte[110];
        java.util.Arrays.fill(slice, (byte) 'z');
        slice[0] = 0;
        slice[1] = (byte) 0xFF;
        slice[108] = 0;
        slice[109] = (byte) 0xFE;
        assertEquals(Utf8.VALID_PRINTABLE_ASCII, Utf8.validateNoNulCheckPrintable(slice, 5, 100));
        assertEquals(Utf8.VALID_PRINTABLE_ASCII, Utf8.validateCheckPrintable(slice, 5, 100));
        slice[70] = 0;
        assertEquals(-(70 + 2), Utf8.validateNoNulCheckPrintable(slice, 5, 100));
        assertEquals(-1, Utf8.validateCheckPrintable(slice, 5, 100));
        slice[80] = (byte) 0xFF;
        assertEquals(80, Utf8.validateCheckPrintable(slice, 5, 100));
    }

    @Test
    void mixedUtf8AllByteClassesAndNulPrecedence() {
        // Exhaustive check of signed-byte isContinuation across all 256 byte values
        for (int b = 0; b < 256; b++) {
            assertEquals((b & 0xC0) == 0x80, Utf8.isContinuation((byte) b), "byte 0x" + Integer.toHexString(b));
        }
        // Valid mixed runs with ASCII gaps of length 0..40 between 2/3/4-byte sequences
        for (int gap = 0; gap <= 40; gap++) {
            String s = "a".repeat(70) + "\u00e9\u6771\uD83D\uDE80" + "x".repeat(gap)
                    + "\u0800\uD7FF\uE000\uFFFF\uD800\uDC00\uDBFF\uDFFF" + "y".repeat(gap);
            byte[] data = s.getBytes(StandardCharsets.UTF_8);
            assertEquals(-1, Utf8.validate(data, 0, data.length), "validate gap=" + gap);
            assertEquals(-1, Utf8.validateCheckPrintable(data, 0, data.length), "checkPrintable gap=" + gap);
            assertEquals(-1, Utf8.validateNoNul(data, 0, data.length), "noNul gap=" + gap);
            assertEquals(-1, Utf8.validateNoNulCheckPrintable(data, 0, data.length), "noNulCheck gap=" + gap);
        }
        // Malformed UTF-8 boundary sequences after a valid multi-byte prefix (inside validateMixed / validateNoNulMixed)
        byte[] prefix = ("a".repeat(70) + "\u6771\u00e9" + "bc").getBytes(StandardCharsets.UTF_8);
        byte[][] badSeqs = {
                {(byte) 0x80},
                {(byte) 0xC1, (byte) 0xBF},
                {(byte) 0xC2},
                {(byte) 0xC2, (byte) 0x41},
                {(byte) 0xE0, (byte) 0x9F, (byte) 0x80},
                {(byte) 0xED, (byte) 0xA0, (byte) 0x80},
                {(byte) 0xE2, (byte) 0x82},
                {(byte) 0xE2, (byte) 0x82, (byte) 0x41},
                {(byte) 0xF0, (byte) 0x8F, (byte) 0x80, (byte) 0x80},
                {(byte) 0xF4, (byte) 0x90, (byte) 0x80, (byte) 0x80},
                {(byte) 0xF0, (byte) 0x9F, (byte) 0x98},
                {(byte) 0xF0, (byte) 0x9F, (byte) 0x98, (byte) 0x41},
                {(byte) 0xF5, (byte) 0x80, (byte) 0x80, (byte) 0x80},
                {(byte) 0xFF}
        };
        for (byte[] seq : badSeqs) {
            byte[] buf = new byte[prefix.length + seq.length];
            System.arraycopy(prefix, 0, buf, 0, prefix.length);
            System.arraycopy(seq, 0, buf, prefix.length, seq.length);
            assertEquals(prefix.length, Utf8.validate(buf, 0, buf.length));
            assertEquals(prefix.length, Utf8.validateCheckPrintable(buf, 0, buf.length));
            assertEquals(prefix.length, Utf8.validateNoNul(buf, 0, buf.length));
            assertEquals(prefix.length, Utf8.validateNoNulCheckPrintable(buf, 0, buf.length));
        }
        // NUL immediately after multi-byte UTF-8 and NUL before malformed UTF-8 in validateNoNulMixed
        byte[] utf8ThenNul = ("a".repeat(70) + "\u6771\0" + "ok").getBytes(StandardCharsets.UTF_8);
        int nulIdx = 73;
        assertEquals(-(nulIdx + 2), Utf8.validateNoNul(utf8ThenNul, 0, utf8ThenNul.length));
        assertEquals(-(nulIdx + 2), Utf8.validateNoNulCheckPrintable(utf8ThenNul, 0, utf8ThenNul.length));
        utf8ThenNul[utf8ThenNul.length - 1] = (byte) 0xFF;
        assertEquals(utf8ThenNul.length - 1, Utf8.validateNoNul(utf8ThenNul, 0, utf8ThenNul.length));
        assertEquals(utf8ThenNul.length - 1, Utf8.validateNoNulCheckPrintable(utf8ThenNul, 0, utf8ThenNul.length));
    }
}
