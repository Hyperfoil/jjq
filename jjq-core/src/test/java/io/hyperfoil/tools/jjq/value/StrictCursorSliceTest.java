package io.hyperfoil.tools.jjq.value;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Offset-slice strict cursor pins (issue #270): decoding a document living
 * inside a larger buffer via {@link JqValues#strictCursor(byte[], int, int)}
 * must behave identically to decoding an owned copy — including whitespace,
 * BOM handling, error positions relative to the slice start, and the
 * generated-reader protocol (beginDocument from the slice start).
 */
class StrictCursorSliceTest {

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** Drive a field loop over the slice cursor and return the bound name. */
    private static String readNameAt(byte[] buf, int offset, int length) {
        JqValues.JqCursor c = JqValues.strictCursor(buf, offset, length);
        if (!c.beginDocument()) return null;
        if (!c.beginObject()) return "NOT_OBJECT";
        byte[][] known = {utf8("name")};
        int[] hashes = {JqValues.hashFieldName(known[0], 0, 4)};
        String name = null;
        while (c.nextField()) {
            int idx = c.fieldIndexHashed(known, hashes);
            if (idx == JqValues.JqCursor.UNKNOWN_FIELD) {
                if (!c.skipUnknownField()) return "FALLBACK";
                continue;
            }
            if (idx < 0) return "FALLBACK";
            if (!c.expectColon()) return "FALLBACK";
            if (!c.readString().equals("v")) return "FALLBACK";
            name = "v";
        }
        if (!c.endInput()) return "TRAILING";
        return name;
    }

    @Test
    void sliceCursorMatchesOwnedCopyAcrossOffsetsAndPadding() {
        String[] docs = {
                "{\"name\":\"v\"}",
                "  {\"name\":\"v\"}  ",
                "\r\n\t{\"name\":\"v\"}\n",
                "{\"other\":1,\"name\":\"v\"}",
                "{\"name\":\"v\",\"x\":[1,{\"y\":\"z\"}]}",
                "{\"esc\":\"a\\\"b\\\\c\\nd\",\"name\":\"v\"}",
                " \"na\\u006de\":\"v\"",
        };
        // Padding around the slice both directions, plus slice at array start/end.
        for (String doc : docs) {
            byte[] owned = utf8(doc);
            String expected = readNameAt(owned, 0, owned.length);
            for (int pad : new int[]{0, 1, 7, 64, 255}) {
                byte[] buf = new byte[owned.length + 2 * pad];
                java.util.Arrays.fill(buf, (byte) 'x');
                System.arraycopy(owned, 0, buf, pad, owned.length);
                assertEquals(expected, readNameAt(buf, pad, owned.length),
                        "pad=" + pad + " doc=" + doc);
            }
        }
    }

    @Test
    void sliceCursorEmptyAndWhitespaceOnly() {
        byte[] buf = utf8("xx   xx");
        assertFalse(JqValues.strictCursor(buf, 2, 3).beginDocument(), "ws-only slice");
        assertFalse(JqValues.strictCursor(buf, 2, 0).beginDocument(), "empty slice");
        // Slice cursor over exactly the document with leading ws inside the slice
        // "zz  " (4) + {"a":1} (7) = 11 bytes; slice [2, 11) = "  {\"a\":1}"
        byte[] buf2 = utf8("zz  {\"a\":1}");
        JqValues.JqCursor c = JqValues.strictCursor(buf2, 2, 9);
        assertTrue(c.beginDocument());
        assertTrue(c.beginObject());
        assertTrue(c.nextField());
        byte[][] known = {utf8("a")};
        int[] hashes = {JqValues.hashFieldName(known[0], 0, 1)};
        assertEquals(0, c.fieldIndexHashed(known, hashes));
        assertTrue(c.expectColon());
        assertTrue(c.readInt());
        assertFalse(c.nextField());
        assertTrue(c.endInput());
    }

    @Test
    void sliceCursorBomHandlingAndRejectPosition() {
        // BOM inside the slice is stripped (default STRIP policy)
        byte[] buf = utf8("q" + "﻿" + "{\"a\":1}");
        byte[] bomDoc = utf8("﻿" + "{\"a\":1}");
        System.arraycopy(bomDoc, 0, buf, 1, bomDoc.length);
        JqValues.JqCursor c = JqValues.strictCursor(buf, 1, bomDoc.length);
        assertTrue(c.beginDocument());
        assertTrue(c.beginObject());
        assertTrue(c.nextField());

        // BOM REJECT policy reports a position relative to the slice start
        java.nio.charset.StandardCharsets.UTF_8.name();
        byte[] padded = utf8("  xx﻿{\"a\":1}");
        // Place the BOM doc at offset 2 within a buffer whose bytes 0-1 are junk
        byte[] bomOnly = utf8("﻿{\"a\":1}");
        byte[] big = utf8("junk");
        byte[] buf2 = new byte[4 + bomOnly.length];
        System.arraycopy(big, 0, buf2, 0, 4);
        System.arraycopy(bomOnly, 0, buf2, 4, bomOnly.length);
        JqValues.JqCursor reject = JqValues.strictCursor(buf2, 4, bomOnly.length,
                ParseOptions.defaults().withBomPolicy(ParseOptions.BomPolicy.REJECT));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, reject::beginDocument);
        assertTrue(e.getMessage().contains("at line 1, column 1"),
                "slice-relative BOM position: " + e.getMessage());
    }

    @Test
    void sliceCursorErrorPositionsAreSliceRelative() {
        // Malformed doc inside a padded buffer: the reported position must
        // match the same doc parsed as an owned copy.
        String bad = "{\"name\":}";
        byte[] owned = utf8(bad);
        byte[] buf = new byte[owned.length + 32];
        java.util.Arrays.fill(buf, (byte) ' ');
        System.arraycopy(owned, 0, buf, 32, owned.length);

        String ownedError = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(owned)).getMessage();
        // Slice-parse the padded buffer the same way parseStrict would
        String sliceError = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(buf, 32, owned.length, ParseOptions.defaults()))
                .getMessage();
        assertEquals(ownedError, sliceError);
    }

    @Test
    void sliceCursorDuplicateDetectionWithinSlice() {
        // Duplicate keys inside a slice: strict parse of the slice window must
        // fail identically to the same document parsed as an owned copy.
        String dup = "{\"a\":1,\"a\":2}";
        byte[] owned = utf8(dup);
        byte[] buf = new byte[owned.length + 4];
        java.util.Arrays.fill(buf, (byte) 'q');
        System.arraycopy(owned, 0, buf, 4, owned.length);

        String ownedError = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(owned)).getMessage();
        String sliceError = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(buf, 4, owned.length, ParseOptions.defaults()))
                .getMessage();
        assertEquals(ownedError, sliceError, "duplicate-key error parity through the slice");
    }
}
