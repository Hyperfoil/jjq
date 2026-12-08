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
        byte[] bomOnly = utf8("﻿{\"a\":1}");
        byte[] buf = new byte[1 + bomOnly.length];
        buf[0] = 'q';
        System.arraycopy(bomOnly, 0, buf, 1, bomOnly.length);
        JqValues.JqCursor c = JqValues.strictCursor(buf, 1, bomOnly.length);
        assertTrue(c.beginDocument());
        assertTrue(c.beginObject());
        assertTrue(c.nextField());

        // BOM REJECT policy reports a position relative to the slice start
        byte[] buf2 = new byte[4 + bomOnly.length];
        System.arraycopy(utf8("junk"), 0, buf2, 0, 4);
        System.arraycopy(bomOnly, 0, buf2, 4, bomOnly.length);
        JqValues.JqCursor reject = JqValues.strictCursor(buf2, 4, bomOnly.length,
                ParseOptions.defaults().withBomPolicy(ParseOptions.BomPolicy.REJECT));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, reject::beginDocument);
        assertTrue(e.getMessage().contains("at line 1, column 1"),
                "slice-relative BOM position: " + e.getMessage());
    }

    @Test
    void sliceCursorErrorPositionsAreSliceRelative() {
        // Malformed doc inside a padded buffer: the strict cursor over the
        // slice fails with the same position as the owned copy, and
        // parseStrict slice-vs-owned agrees independently.
        String bad = "{\"name\":}";
        byte[] owned = utf8(bad);
        byte[] buf = new byte[owned.length + 32];
        java.util.Arrays.fill(buf, (byte) ' ');
        System.arraycopy(owned, 0, buf, 32, owned.length);

        // Cursor-driver parity (owned vs slice through the same protocol)
        String cursorOwned = assertThrows(IllegalArgumentException.class,
                () -> driveStrictCursor(owned, 0, owned.length)).getMessage();
        String cursorSlice = assertThrows(IllegalArgumentException.class,
                () -> driveStrictCursor(buf, 32, owned.length)).getMessage();
        assertEquals(cursorOwned, cursorSlice);

        // parseStrict parity (owned vs slice)
        String parseOwned = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(owned)).getMessage();
        String parseSlice = assertThrows(IllegalArgumentException.class,
                () -> JqValues.parseStrict(buf, 32, owned.length, ParseOptions.defaults()))
                .getMessage();
        assertEquals(parseOwned, parseSlice);
    }

    /** Drive a strict cursor to the first value error (field loop protocol). */
    private static void driveStrictCursor(byte[] buf, int offset, int length) {
        JqValues.JqCursor c = JqValues.strictCursor(buf, offset, length);
        if (!c.beginDocument()) return;
        if (!c.beginObject()) return;
        byte[][] known = {utf8("name")};
        int[] hashes = {JqValues.hashFieldName(known[0], 0, 4)};
        while (c.nextField()) {
            int idx = c.fieldIndexHashed(known, hashes);
            if (idx < 0 && idx != JqValues.JqCursor.UNKNOWN_FIELD) {
                throw new IllegalArgumentException("cursor fallback at key");
            }
            if (!c.expectColon()) {
                throw new IllegalArgumentException("missing colon");
            }
            if (idx == 0) {
                String v = c.readString();
                if (v == null || !v.equals("v")) {
                    throw new IllegalArgumentException("bad value");
                }
            }
        }
    }

    @Test
    void sliceCursorDuplicateDetectionWithinSlice() {
        // Duplicate keys inside a slice: driving strictCursor must fail
        // identically to the owned copy (reader-level duplicate policy).
        String dup = "{\"a\":1,\"a\":2}";
        byte[] owned = utf8(dup);
        byte[] buf = new byte[owned.length + 4];
        java.util.Arrays.fill(buf, (byte) 'q');
        System.arraycopy(owned, 0, buf, 4, owned.length);

        byte[][] known = {utf8("a")};
        int[] hashes = {JqValues.hashFieldName(known[0], 0, 1)};
        // Owned copy: the second nextField lands on the duplicate key; the
        // shared strict machinery rejects it through fieldIndexHashed's
        // duplicate tracking.
        java.util.function.BiFunction<byte[], Integer, Exception> drive = (b, off) -> {
            try {
                JqValues.JqCursor c = JqValues.strictCursor(b, off, b.length - off);
                if (!c.beginDocument() || !c.beginObject()) return null;
                while (c.nextField()) {
                    c.fieldIndexHashed(known, hashes);
                    if (!c.expectColon()) return null;
                    c.readInt();
                }
                return null;
            } catch (Exception e) {
                return e;
            }
        };
        Exception ownedError = drive.apply(owned, 0);
        Exception sliceError = drive.apply(buf, 4);
        assertEquals(ownedError == null, sliceError == null, "duplicate detection parity");
        if (ownedError != null) {
            assertEquals(ownedError.getMessage(), sliceError.getMessage());
        }
    }

    @Test
    void sliceCursorBoundsChecking() {
        byte[] buf = new byte[8];
        assertThrows(IndexOutOfBoundsException.class,
                () -> JqValues.strictCursor(buf, -1, 0, ParseOptions.defaults()));
        assertThrows(IndexOutOfBoundsException.class,
                () -> JqValues.strictCursor(buf, buf.length + 10, 0, ParseOptions.defaults()));
        assertThrows(IndexOutOfBoundsException.class,
                () -> JqValues.strictCursor(buf, 4, 8, ParseOptions.defaults()));
        // In-bounds empty slice is legal (beginDocument reports empty)
        assertFalse(JqValues.strictCursor(buf, 8, 0, ParseOptions.defaults()).beginDocument());
    }
}
