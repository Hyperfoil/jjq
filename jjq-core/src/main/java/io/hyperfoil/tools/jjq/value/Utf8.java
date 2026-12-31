package io.hyperfoil.tools.jjq.value;

import java.util.Objects;

/**
 * Strict UTF-8 validation for byte-based entry points.
 *
 * <p>Decoders ({@code new String(bytes, UTF_8)}) silently replace malformed
 * input with U+FFFD, corrupting user files without notice. Callers that must
 * fail loudly (strict JSON parsing, YAML stream/file loading) pre-validate
 * with {@link #validate} and report the byte offset; lenient paths skip
 * validation and keep replacement behavior.</p>
 */
public final class Utf8 {

    private Utf8() {}

    /**
     * Validate a byte range as UTF-8: ASCII, 2-byte, 3-byte (rejecting
     * overlongs and surrogates) and 4-byte (rejecting overlongs and
     * codepoints above U+10FFFF) sequences.
     *
     * @param bytes  the buffer
     * @param offset the first byte to check
     * @param length the number of bytes to check
     * @return -1 when valid, otherwise the offset of the first malformed
     *         sequence's lead byte (truncated sequences report their start)
     */
    public static int validate(byte[] bytes, int offset, int length) {
        int end = offset + length;
        // Tiny inputs stay on the original scalar path verbatim so its
        // compiled shape (and inline budget) does not change; larger inputs
        // use the bulk SWAR loop with tight non-ASCII runs so mixed Unicode
        // resumes 32-byte ASCII skipping without penalizing dense Unicode.
        if (length < 64) return validateScalar(bytes, offset, end);
        return validateBulk(bytes, offset, end);
    }

    /**
     * Sentinel returned by {@link #validateCheckPrintable} and
     * {@link #validateNoNulCheckPrintable} when the buffer is valid UTF-8
     * (and NUL-free for the no-NUL variant) and every byte in the
     * JSON-whitespace-trimmed interior is printable ASCII ({@code 0x20..0x7F}).
     */
    static final int VALID_PRINTABLE_ASCII = Integer.MIN_VALUE;

    /**
     * Validate a byte range as UTF-8 and detect raw NUL ({@code 0x00}) bytes
     * in a single SWAR pass. Preserves UTF-8-before-NUL error precedence:
     * returns {@code -1} when valid and NUL-free, {@code >= 0} for the offset
     * of the first malformed UTF-8 sequence, or {@code -(nulOffset + 2)}
     * ({@code <= -2}) when UTF-8 is valid but a NUL byte appears at
     * {@code nulOffset}.
     */
    static int validateNoNul(byte[] bytes, int offset, int length) {
        int end = offset + length;
        int i = offset;
        if (length >= 64) {
            Objects.checkFromToIndex(i, end, bytes.length);
            return validateNoNulFrom(bytes, i, end);
        }
        int firstNul = -1;
        while (i < end) {
            int b = bytes[i] & 0xFF;
            if (b < 0x80) {
                if (b == 0 && firstNul < 0) firstNul = i;
                i++;
                continue;
            }
            int next = sequenceEnd(bytes, i, end);
            if (next < 0) return i;
            i = next;
        }
        return firstNul < 0 ? -1 : -(firstNul + 2);
    }

    /**
     * Single-pass variant of {@link #validateNoNul} that also proves whether
     * the JSON-whitespace-trimmed interior is pure printable ASCII
     * ({@code 0x20..0x7F}), returning {@link #VALID_PRINTABLE_ASCII} when true,
     * {@code -1} when valid/NUL-free with control or non-ASCII bytes, or the
     * exact same error encodings as {@link #validateNoNul}. Resumes from the
     * first non-printable byte without re-scanning any prefix (#344).
     */
    static int validateNoNulCheckPrintable(byte[] bytes, int offset, int length) {
        int end = offset + length;
        int s = offset;
        while (s < end) {
            byte b = bytes[s];
            if (b != ' ' && b != '\n' && b != '\r' && b != '\t') break;
            s++;
        }
        int e = end;
        while (e > s) {
            byte b = bytes[e - 1];
            if (b != ' ' && b != '\n' && b != '\r' && b != '\t') break;
            e--;
        }
        int i = s;
        if (e - s >= 64) {
            Objects.checkFromToIndex(s, e, bytes.length);
            // Check the first 8 bytes before the 32B loop so pretty-printed
            // documents (leading "{\n  ...") exit immediately and the 32B loop's
            // break stays cold for C2 range-check hoisting and unrolling.
            long first = SwarUtil.loadLong(bytes, i);
            long firstBad = (first | (first - 0x2020_2020_2020_2020L)) & 0x8080_8080_8080_8080L;
            if (firstBad != 0) {
                i += Long.numberOfTrailingZeros(firstBad) >>> 3;
            } else {
                i += 8;
                int limit = e - 32;
                while (i <= limit) {
                    long w0 = SwarUtil.loadLong(bytes, i);
                    long w1 = SwarUtil.loadLong(bytes, i + 8);
                    long w2 = SwarUtil.loadLong(bytes, i + 16);
                    long w3 = SwarUtil.loadLong(bytes, i + 24);
                    long bad = ((w0 | (w0 - 0x2020_2020_2020_2020L))
                              | (w1 | (w1 - 0x2020_2020_2020_2020L)))
                             | ((w2 | (w2 - 0x2020_2020_2020_2020L))
                              | (w3 | (w3 - 0x2020_2020_2020_2020L)));
                    if ((bad & 0x8080_8080_8080_8080L) != 0) break;
                    i += 32;
                }
                int limit8 = e - 8;
                while (i <= limit8) {
                    long w = SwarUtil.loadLong(bytes, i);
                    long bad = (w | (w - 0x2020_2020_2020_2020L)) & 0x8080_8080_8080_8080L;
                    if (bad != 0) {
                        i += Long.numberOfTrailingZeros(bad) >>> 3;
                        break;
                    }
                    i += 8;
                }
                while (i < e && bytes[i] >= 0x20) {
                    i++;
                }
                if (i >= e) return VALID_PRINTABLE_ASCII;
            }
            return validateNoNulFrom(bytes, i, e);
        }
        boolean allPrintable = true;
        int firstNul = -1;
        while (i < e) {
            int b = bytes[i] & 0xFF;
            if (b < 0x80) {
                if (b < 0x20) {
                    allPrintable = false;
                    if (b == 0 && firstNul < 0) firstNul = i;
                }
                i++;
                continue;
            }
            allPrintable = false;
            int next = sequenceEnd(bytes, i, e);
            if (next < 0) return i;
            i = next;
        }
        if (firstNul >= 0) return -(firstNul + 2);
        return allPrintable ? VALID_PRINTABLE_ASCII : -1;
    }

    /**
     * Single-pass variant of {@link #validate} (allowing NUL bytes) that also
     * proves whether the JSON-whitespace-trimmed interior is pure printable
     * ASCII ({@code 0x20..0x7F}), returning {@link #VALID_PRINTABLE_ASCII} when
     * true, {@code -1} when valid with control or non-ASCII bytes, or the
     * offset of the first malformed UTF-8 sequence (#344).
     */
    static int validateCheckPrintable(byte[] bytes, int offset, int length) {
        int end = offset + length;
        int s = offset;
        while (s < end) {
            byte b = bytes[s];
            if (b != ' ' && b != '\n' && b != '\r' && b != '\t') break;
            s++;
        }
        int e = end;
        while (e > s) {
            byte b = bytes[e - 1];
            if (b != ' ' && b != '\n' && b != '\r' && b != '\t') break;
            e--;
        }
        int i = s;
        if (e - s >= 64) {
            Objects.checkFromToIndex(s, e, bytes.length);
            long first = SwarUtil.loadLong(bytes, i);
            long firstBad = (first | (first - 0x2020_2020_2020_2020L)) & 0x8080_8080_8080_8080L;
            if (firstBad != 0) {
                i += Long.numberOfTrailingZeros(firstBad) >>> 3;
            } else {
                i += 8;
                int limit = e - 32;
                while (i <= limit) {
                    long w0 = SwarUtil.loadLong(bytes, i);
                    long w1 = SwarUtil.loadLong(bytes, i + 8);
                    long w2 = SwarUtil.loadLong(bytes, i + 16);
                    long w3 = SwarUtil.loadLong(bytes, i + 24);
                    long bad = ((w0 | (w0 - 0x2020_2020_2020_2020L))
                              | (w1 | (w1 - 0x2020_2020_2020_2020L)))
                             | ((w2 | (w2 - 0x2020_2020_2020_2020L))
                              | (w3 | (w3 - 0x2020_2020_2020_2020L)));
                    if ((bad & 0x8080_8080_8080_8080L) != 0) break;
                    i += 32;
                }
                int limit8 = e - 8;
                while (i <= limit8) {
                    long w = SwarUtil.loadLong(bytes, i);
                    long bad = (w | (w - 0x2020_2020_2020_2020L)) & 0x8080_8080_8080_8080L;
                    if (bad != 0) {
                        i += Long.numberOfTrailingZeros(bad) >>> 3;
                        break;
                    }
                    i += 8;
                }
                while (i < e && bytes[i] >= 0x20) {
                    i++;
                }
                if (i >= e) return VALID_PRINTABLE_ASCII;
            }
            return validateBulk(bytes, i, e);
        }
        boolean allPrintable = true;
        while (i < e) {
            int b = bytes[i] & 0xFF;
            if (b < 0x80) {
                if (b < 0x20) allPrintable = false;
                i++;
                continue;
            }
            allPrintable = false;
            int next = sequenceEnd(bytes, i, e);
            if (next < 0) return i;
            i = next;
        }
        return allPrintable ? VALID_PRINTABLE_ASCII : -1;
    }

    private static int validateNoNulFrom(byte[] bytes, int i, int end) {
        Objects.checkFromToIndex(i, end, bytes.length);
        int limit = end - 32;
        while (i <= limit) {
            long w0 = SwarUtil.loadLong(bytes, i);
            long w1 = SwarUtil.loadLong(bytes, i + 8);
            long w2 = SwarUtil.loadLong(bytes, i + 16);
            long w3 = SwarUtil.loadLong(bytes, i + 24);
            long bad = ((w0 | (w0 - 0x0101010101010101L))
                      | (w1 | (w1 - 0x0101010101010101L)))
                     | ((w2 | (w2 - 0x0101010101010101L))
                      | (w3 | (w3 - 0x0101010101010101L)));
            if ((bad & 0x8080808080808080L) != 0) break;
            i += 32;
        }
        int limit8 = end - 8;
        while (i <= limit8) {
            long w = SwarUtil.loadLong(bytes, i);
            long bad = (w | (w - 0x0101010101010101L)) & 0x8080808080808080L;
            if (bad != 0) {
                i += Long.numberOfTrailingZeros(bad) >>> 3;
                break;
            }
            i += 8;
        }
        while (i < end && bytes[i] > 0) {
            i++;
        }
        if (i >= end) return -1;
        if (bytes[i] == 0) {
            int bad = validateBulk(bytes, i + 1, end);
            return bad >= 0 ? bad : -(i + 2);
        }
        return validateNoNulMixed(bytes, i, end);
    }

    /**
     * Mixed ASCII / multi-byte UTF-8 NUL-rejecting validator. Kept as a
     * self-contained method (> C2 FreqInlineSize) so it does not inline into
     * the pure-ASCII SWAR fast paths and spill their registers.
     */
    private static int validateNoNulMixed(byte[] bytes, int i, int end) {
        Objects.checkFromToIndex(i, end, bytes.length);
        if (i >= end) return -1;
        byte b = bytes[i];
        while (true) {
            while (b < 0) {
                if (b < -62) return i;
                if (b < -32) {
                    if (i + 1 >= end || bytes[i + 1] >= -64) return i;
                    i += 2;
                } else if (b < -16) {
                    if (i + 2 >= end) return i;
                    byte b1 = bytes[i + 1];
                    if (b1 >= -64 || bytes[i + 2] >= -64
                            || (b == (byte) 0xE0 && b1 < -96)
                            || (b == (byte) 0xED && b1 >= -96)) {
                        return i;
                    }
                    i += 3;
                } else if (b <= -12) {
                    if (i + 3 >= end) return i;
                    byte b1 = bytes[i + 1];
                    if (b1 >= -64 || bytes[i + 2] >= -64 || bytes[i + 3] >= -64
                            || (b == (byte) 0xF0 && b1 < -112)
                            || (b == (byte) 0xF4 && b1 >= -112)) {
                        return i;
                    }
                    i += 4;
                } else {
                    return i;
                }
                if (i >= end) return -1;
                b = bytes[i];
            }
            if (b == 0) {
                int bad = validateBulk(bytes, i + 1, end);
                return bad >= 0 ? bad : -(i + 2);
            }
            i++;
            int limit8 = end - 8;
            if (i <= limit8) {
                long w = SwarUtil.loadLong(bytes, i);
                long bad = (w | (w - 0x0101010101010101L)) & 0x8080808080808080L;
                if (bad != 0) {
                    i += Long.numberOfTrailingZeros(bad) >>> 3;
                } else {
                    i += 8;
                    int limit = end - 32;
                    while (i <= limit) {
                        long w0 = SwarUtil.loadLong(bytes, i);
                        long w1 = SwarUtil.loadLong(bytes, i + 8);
                        long w2 = SwarUtil.loadLong(bytes, i + 16);
                        long w3 = SwarUtil.loadLong(bytes, i + 24);
                        long b4 = ((w0 | (w0 - 0x0101010101010101L))
                                 | (w1 | (w1 - 0x0101010101010101L)))
                                | ((w2 | (w2 - 0x0101010101010101L))
                                 | (w3 | (w3 - 0x0101010101010101L)));
                        if ((b4 & 0x8080808080808080L) != 0) break;
                        i += 32;
                    }
                    while (i <= limit8) {
                        long w8 = SwarUtil.loadLong(bytes, i);
                        long b8 = (w8 | (w8 - 0x0101010101010101L)) & 0x8080808080808080L;
                        if (b8 != 0) {
                            i += Long.numberOfTrailingZeros(b8) >>> 3;
                            break;
                        }
                        i += 8;
                    }
                    while (i < end && bytes[i] > 0) {
                        i++;
                    }
                }
            } else {
                while (i < end && bytes[i] > 0) {
                    i++;
                }
            }
            if (i >= end) return -1;
            b = bytes[i];
        }
    }

    private static int validateBulk(byte[] bytes, int i, int end) {
        // Explicit bounds proof + precomputed limit lets C2 hoist VarHandle
        // range checks, strip-mine the safepoint poll, and unroll the 32B loop.
        Objects.checkFromToIndex(i, end, bytes.length);
        int limit = end - 32;
        while (i <= limit) {
            long w = (SwarUtil.loadLong(bytes, i) | SwarUtil.loadLong(bytes, i + 8))
                    | (SwarUtil.loadLong(bytes, i + 16) | SwarUtil.loadLong(bytes, i + 24));
            if (!SwarUtil.isAscii8(w)) break;
            i += 32;
        }
        int limit8 = end - 8;
        while (i <= limit8) {
            long w = SwarUtil.loadLong(bytes, i);
            long na = w & 0x8080_8080_8080_8080L;
            if (na != 0) {
                i += Long.numberOfTrailingZeros(na) >>> 3;
                break;
            }
            i += 8;
        }
        while (i < end && bytes[i] >= 0) {
            i++;
        }
        if (i >= end) return -1;
        return validateMixed(bytes, i, end);
    }

    /**
     * Mixed ASCII / multi-byte UTF-8 validator. Kept as a self-contained method
     * (> C2 FreqInlineSize) so it compiles with dedicated registers and does not
     * inline into {@link #validateCheckPrintable} or {@link #validateBulk}.
     */
    private static int validateMixed(byte[] bytes, int i, int end) {
        Objects.checkFromToIndex(i, end, bytes.length);
        if (i >= end) return -1;
        byte b = bytes[i];
        while (true) {
            // Dedicated non-ASCII loop keeps SWAR limits and masks out of
            // registers while validating runs of multi-byte UTF-8 sequences.
            while (b < 0) {
                if (b < -62) return i;
                if (b < -32) {
                    if (i + 1 >= end || bytes[i + 1] >= -64) return i;
                    i += 2;
                } else if (b < -16) {
                    if (i + 2 >= end) return i;
                    byte b1 = bytes[i + 1];
                    if (b1 >= -64 || bytes[i + 2] >= -64
                            || (b == (byte) 0xE0 && b1 < -96)
                            || (b == (byte) 0xED && b1 >= -96)) {
                        return i;
                    }
                    i += 3;
                } else if (b <= -12) {
                    if (i + 3 >= end) return i;
                    byte b1 = bytes[i + 1];
                    if (b1 >= -64 || bytes[i + 2] >= -64 || bytes[i + 3] >= -64
                            || (b == (byte) 0xF0 && b1 < -112)
                            || (b == (byte) 0xF4 && b1 >= -112)) {
                        return i;
                    }
                    i += 4;
                } else {
                    return i;
                }
                if (i >= end) return -1;
                b = bytes[i];
            }
            // b >= 0: skip ASCII run without reloading bytes[i]
            i++;
            int limit8 = end - 8;
            if (i <= limit8) {
                long w = SwarUtil.loadLong(bytes, i);
                long na = w & 0x8080_8080_8080_8080L;
                if (na != 0) {
                    i += Long.numberOfTrailingZeros(na) >>> 3;
                } else {
                    i += 8;
                    int limit = end - 32;
                    while (i <= limit) {
                        long w4 = (SwarUtil.loadLong(bytes, i) | SwarUtil.loadLong(bytes, i + 8))
                                | (SwarUtil.loadLong(bytes, i + 16) | SwarUtil.loadLong(bytes, i + 24));
                        if (!SwarUtil.isAscii8(w4)) break;
                        i += 32;
                    }
                    while (i <= limit8) {
                        long w8 = SwarUtil.loadLong(bytes, i);
                        long na8 = w8 & 0x8080_8080_8080_8080L;
                        if (na8 != 0) {
                            i += Long.numberOfTrailingZeros(na8) >>> 3;
                            break;
                        }
                        i += 8;
                    }
                    while (i < end && bytes[i] >= 0) {
                        i++;
                    }
                }
            } else {
                while (i < end && bytes[i] >= 0) {
                    i++;
                }
            }
            if (i >= end) return -1;
            b = bytes[i];
        }
    }

    /**
     * Validate a byte range as UTF-8: ASCII, 2-byte, 3-byte (rejecting
     * overlongs and surrogates) and 4-byte (rejecting overlongs and
     * codepoints above U+10FFFF) sequences.
     *
     * @param bytes the buffer
     * @param i     the first byte to check
     * @param end   one past the last byte to check
     * @return -1 when valid, otherwise the offset of the first malformed
     *         sequence's lead byte (truncated sequences report their start)
     */
    private static int validateScalar(byte[] bytes, int i, int end) {
        while (i < end) {
            int b = bytes[i] & 0xFF;
            if (b < 0x80) {
                i++;
                continue;
            }
            int next = sequenceEnd(bytes, i, end);
            if (next < 0) return i;
            i = next;
        }
        return -1;
    }

    /**
     * Validate the single UTF-8 sequence starting at {@code i} and return
     * the offset just past it, or -1 when malformed. Shared with
     * {@code StructuralIndexer} and the jjq-vector strict kernel (issue
     * #211) so the sequence rules exist in exactly one place; each caller
     * translates -1 into its own error form. Truncated sequences report
     * -1 and the caller reports {@code i} as the lead offset.
     *
     * @param bytes the buffer
     * @param i     the sequence lead byte
     * @param end   one past the last byte of the range
     * @return the offset past the sequence, or -1 when malformed
     */
    public static int sequenceEnd(byte[] bytes, int i, int end) {
        byte b = bytes[i];
        if (b < -62) return -1; // continuation byte or overlong C0/C1
        if (b < -32) {
            // 2-byte (C2..DF): one continuation expected
            if (i + 1 >= end || bytes[i + 1] >= -64) return -1;
            return i + 2;
        } else if (b < -16) {
            // 3-byte (E0..EF): two continuations; E0 needs second >= A0 (-96),
            // ED needs second <= 9F (< -96)
            if (i + 2 >= end) return -1;
            byte b1 = bytes[i + 1];
            if (b1 >= -64 || bytes[i + 2] >= -64
                    || (b == (byte) 0xE0 && b1 < -96)
                    || (b == (byte) 0xED && b1 >= -96)) {
                return -1;
            }
            return i + 3;
        } else if (b <= -12) {
            // 4-byte (F0..F4): three continuations; F0 needs second >= 90 (-112),
            // F4 needs second <= 8F (< -112)
            if (i + 3 >= end) return -1;
            byte b1 = bytes[i + 1];
            if (b1 >= -64 || bytes[i + 2] >= -64 || bytes[i + 3] >= -64
                    || (b == (byte) 0xF0 && b1 < -112)
                    || (b == (byte) 0xF4 && b1 >= -112)) {
                return -1;
            }
            return i + 4;
        } else {
            return -1; // ASCII (00..7F) or F5..FF can never start a multi-byte sequence
        }
    }

    static boolean isContinuation(byte b) {
        return b < -64;
    }

    /**
     * Expected total length (2, 3, or 4) of a valid multi-byte UTF-8 sequence
     * starting with {@code lead}, or {@code -1} if {@code lead} is not a valid
     * multi-byte lead byte.
     */
    static int expectedSequenceLength(byte lead) {
        int b = lead & 0xFF;
        if (b < 0xC2 || b > 0xF4) return -1;
        if (b < 0xE0) return 2;
        if (b < 0xF0) return 3;
        return 4;
    }

    /**
     * Return {@code true} iff {@code bytes[pos..end)} (1–3 bytes) is a valid
     * incomplete prefix of a multi-byte UTF-8 sequence that could be completed
     * by additional continuation bytes in a subsequent chunk (#346).
     */
    static boolean isTruncatedPrefix(byte[] bytes, int pos, int end) {
        int rem = end - pos;
        if (rem <= 0 || rem >= 4) return false;
        int b0 = bytes[pos] & 0xFF;
        if (b0 < 0xC2 || b0 > 0xF4) return false;
        if (b0 < 0xE0) {
            return rem == 1;
        }
        if (b0 < 0xF0) {
            if (rem == 1) return true;
            if (rem == 2) {
                int b1 = bytes[pos + 1] & 0xFF;
                return isContinuation(bytes[pos + 1])
                        && !(b0 == 0xE0 && b1 < 0xA0)
                        && !(b0 == 0xED && b1 > 0x9F);
            }
            return false;
        }
        // 4-byte lead (F0..F4)
        if (rem == 1) return true;
        int b1 = bytes[pos + 1] & 0xFF;
        if (!isContinuation(bytes[pos + 1])
                || (b0 == 0xF0 && b1 < 0x90)
                || (b0 == 0xF4 && b1 > 0x8F)) {
            return false;
        }
        return rem == 2 || isContinuation(bytes[pos + 2]);
    }
}
