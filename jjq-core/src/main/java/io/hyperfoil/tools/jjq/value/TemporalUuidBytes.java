package io.hyperfoil.tools.jjq.value;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.UUID;

/**
 * Zero-allocation byte-direct ISO-8601 {@code java.time.*} and {@link UUID}
 * parsers and serializers (issue #353).
 *
 * <p>Readers operate directly on {@link JqValues.JsonByteReader}'s UTF-8
 * {@code byte[]} using SWAR hex/digit decoding, Hinnant civil-calendar math,
 * pre-cached quarter-hour {@link ZoneOffset}s, and a lock-free byte-keyed
 * {@link ZoneId} cache. On any non-canonical, whitespace-padded, escaped,
 * malformed, or over-{@code maxStringLength} input, readers return {@code null}
 * without advancing {@code r.pos} so callers fall back cleanly to the JDK
 * parser with identical semantics and diagnostics.</p>
 *
 * <p>Writers format directly into {@link ByteOutput#buf} including enclosing
 * JSON double quotes with a single exact-length {@link ByteOutput#ensureCapacity}
 * call (preserving zero-copy exact-fit {@link ByteOutput#forExactSize}), zero
 * intermediate {@link String} or {@code DateTimeFormatter} allocations, and
 * 100% byte-identical parity with JDK {@code toString()}.</p>
 */
final class TemporalUuidBytes {

    private static final VarHandle SHORT_LE =
            MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT_BE =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);
    private static final VarHandle LONG_LE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG_BE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);

    /** Two-digit ASCII pairs {@code "00".."99"} packed in little-endian order for {@link #SHORT_LE}. */
    private static final short[] DIGIT_PAIRS_LE = new short[100];
    static {
        for (int i = 0; i < 100; i++) {
            DIGIT_PAIRS_LE[i] = (short) (('0' + (i / 10)) | (('0' + (i % 10)) << 8));
        }
    }

    /** Days per month for non-leap years (1-indexed). */
    private static final byte[] MONTH_DAYS = {0, 31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31};

    /** Scaling factors from {@code len} fractional digits (1..9) to nanoseconds. */
    private static final int[] NANO_SCALES = {
            0, 100_000_000, 10_000_000, 1_000_000, 100_000, 10_000, 1_000, 100, 10, 1
    };

    /**
     * Pre-cached {@link ZoneOffset} instances for every 15-minute increment in
     * {@code [-18:00, +18:00]} (145 entries, indexed by {@code totalSeconds / 900 + 72}),
     * avoiding {@code ConcurrentHashMap.get(Integer.valueOf(...))} boxing on offset parsing.
     */
    private static final ZoneOffset[] QUARTER_HOUR_OFFSETS = new ZoneOffset[145];
    static {
        for (int q = -72; q <= 72; q++) {
            QUARTER_HOUR_OFFSETS[q + 72] = ZoneOffset.ofTotalSeconds(q * 900);
        }
    }

    /** Upper exclusive epochSecond bound for 4-digit non-negative years ({@code 1970-01-01..9999-12-31}). */
    private static final long YEAR_10000_EPOCH_SEC = 253_402_300_800L;

    /** Lock-free byte-slice -> ZoneId cache (immutable entries, single atomic array store). */
    private static final int ZONE_CACHE_SIZE = 256;
    private static final int ZONE_CACHE_MASK = ZONE_CACHE_SIZE - 1;
    private static final ZoneIdEntry[] ZONE_CACHE = new ZoneIdEntry[ZONE_CACHE_SIZE];

    private record ZoneIdEntry(byte[] utf8, int hash, ZoneId zone) {}

    private TemporalUuidBytes() {}

    // ========================================================================
    //  Direct byte[] readers (zero String allocation on canonical inputs)
    // ========================================================================

    /**
     * Parse a canonical quoted 36-char UUID ({@code "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx"},
     * lower or upper case hex) directly from {@code r.data}. Returns {@code null}
     * without advancing {@code r.pos} on any non-canonical/malformed/over-limit input.
     */
    static UUID readUuid(JqValues.JsonByteReader r) {
        byte[] d = r.data;
        int p = r.pos;
        if (p + 38 > r.end || d[p] != '"' || d[p + 37] != '"') {
            return null;
        }
        if (r.maxStringLength >= 0 && 36 > r.maxStringLength) {
            return null;
        }
        int s = p + 1;
        if (((d[s + 8] ^ '-') | (d[s + 13] ^ '-') | (d[s + 18] ^ '-') | (d[s + 23] ^ '-')) != 0) {
            return null;
        }
        long w0 = (long) LONG_BE.get(d, s);
        long w1 = (((long) (int) INT_BE.get(d, s + 9)) << 32)
                | ((int) INT_BE.get(d, s + 14) & 0xFFFF_FFFFL);
        long w2 = (((long) (int) INT_BE.get(d, s + 19)) << 32)
                | ((int) INT_BE.get(d, s + 24) & 0xFFFF_FFFFL);
        long w3 = (long) LONG_BE.get(d, s + 28);
        long invalid = invalidHexMask(w0) | invalidHexMask(w1) | invalidHexMask(w2) | invalidHexMask(w3);
        if (invalid != 0L) {
            return null;
        }
        long msb = (packHex8(w0) << 32) | packHex8(w1);
        long lsb = (packHex8(w2) << 32) | packHex8(w3);
        r.pos = p + 38;
        return new UUID(msb, lsb);
    }

    /**
     * Parse a canonical quoted ISO-8601 {@link LocalDate} ({@code "YYYY-MM-DD"})
     * directly from {@code r.data}.
     */
    static LocalDate readLocalDate(JqValues.JsonByteReader r) {
        byte[] d = r.data;
        int p = r.pos;
        if (p + 12 > r.end || d[p] != '"' || d[p + 11] != '"') {
            return null;
        }
        if (r.maxStringLength >= 0 && 10 > r.maxStringLength) {
            return null;
        }
        int date = parseDate10(d, p + 1);
        if (date < 0) {
            return null;
        }
        r.pos = p + 12;
        return LocalDate.of(date >>> 9, (date >>> 5) & 0xF, date & 0x1F);
    }

    /**
     * Parse a canonical quoted ISO-8601 {@link LocalTime}
     * ({@code "HH:MM"}, {@code "HH:MM:SS"}, or {@code "HH:MM:SS.f..."}) directly
     * from {@code r.data}.
     */
    static LocalTime readLocalTime(JqValues.JsonByteReader r) {
        byte[] d = r.data;
        int p = r.pos;
        int end = r.end;
        if (p + 7 > end || d[p] != '"') {
            return null;
        }
        int start = p + 1;
        int time;
        int q;
        int nanos = 0;
        if (start + 8 <= end && d[start + 5] == ':') {
            time = parseTime8(d, start);
            if (time < 0) {
                return null;
            }
            q = start + 8;
            if (q < end && d[q] == '.') {
                long np = parseNanos(d, q + 1, end);
                if (np < 0L) {
                    return null;
                }
                nanos = (int) np;
                q = (int) (np >>> 32);
            }
        } else {
            time = parseTime5(d, start);
            if (time < 0) {
                return null;
            }
            q = start + 5;
        }
        if (q >= end || d[q] != '"') {
            return null;
        }
        if (r.maxStringLength >= 0 && (q - start) > r.maxStringLength) {
            return null;
        }
        r.pos = q + 1;
        return LocalTime.of(time >>> 12, (time >>> 6) & 0x3F, time & 0x3F, nanos);
    }

    /**
     * Parse a canonical quoted ISO-8601 {@link LocalDateTime}
     * ({@code "YYYY-MM-DDTHH:MM[:SS[.f...]]"}) directly from {@code r.data}.
     */
    static LocalDateTime readLocalDateTime(JqValues.JsonByteReader r) {
        byte[] d = r.data;
        int p = r.pos;
        int end = r.end;
        if (p + 18 > end || d[p] != '"') {
            return null;
        }
        int start = p + 1;
        if ((d[start + 10] | 0x20) != 't') {
            return null;
        }
        int date = parseDate10(d, start);
        if (date < 0) {
            return null;
        }
        int tStart = start + 11;
        int time;
        int q;
        int nanos = 0;
        if (tStart + 8 <= end && d[tStart + 5] == ':') {
            time = parseTime8(d, tStart);
            if (time < 0) {
                return null;
            }
            q = tStart + 8;
            if (q < end && d[q] == '.') {
                long np = parseNanos(d, q + 1, end);
                if (np < 0L) {
                    return null;
                }
                nanos = (int) np;
                q = (int) (np >>> 32);
            }
        } else {
            time = parseTime5(d, tStart);
            if (time < 0) {
                return null;
            }
            q = tStart + 5;
        }
        if (q >= end || d[q] != '"') {
            return null;
        }
        if (r.maxStringLength >= 0 && (q - start) > r.maxStringLength) {
            return null;
        }
        r.pos = q + 1;
        return LocalDateTime.of(
                date >>> 9, (date >>> 5) & 0xF, date & 0x1F,
                time >>> 12, (time >>> 6) & 0x3F, time & 0x3F, nanos);
    }

    /**
     * Parse a canonical quoted ISO-8601 {@link Instant}
     * ({@code "YYYY-MM-DDTHH:MM:SS[.f...](Z|±HH:MM[:SS])"}) directly from {@code r.data},
     * using direct Gregorian {@link #epochDay} arithmetic with no temporary {@link LocalDate}.
     */
    static Instant readInstant(JqValues.JsonByteReader r) {
        byte[] d = r.data;
        int p = r.pos;
        int end = r.end;
        if (p + 22 > end || d[p] != '"') {
            return null;
        }
        int start = p + 1;
        if ((d[start + 10] | 0x20) != 't') {
            return null;
        }
        int date = parseDate10(d, start);
        if (date < 0) {
            return null;
        }
        int time = parseTime8(d, start + 11);
        if (time < 0) {
            return null;
        }
        int q = start + 19;
        int nanos = 0;
        if (q < end && d[q] == '.') {
            long np = parseNanos(d, q + 1, end);
            if (np < 0L) {
                return null;
            }
            nanos = (int) np;
            q = (int) (np >>> 32);
        }
        int offsetSecs;
        if (q < end && (d[q] == 'Z' || d[q] == 'z')) {
            offsetSecs = 0;
            q++;
        } else {
            long op = parseOffset(d, q, end);
            if (op < 0L) {
                return null;
            }
            offsetSecs = (int) op;
            q = (int) (op >>> 32);
        }
        if (q >= end || d[q] != '"') {
            return null;
        }
        if (r.maxStringLength >= 0 && (q - start) > r.maxStringLength) {
            return null;
        }
        long days = epochDay(date >>> 9, (date >>> 5) & 0xF, date & 0x1F);
        int h = time >>> 12;
        int mi = (time >>> 6) & 0x3F;
        int sec = time & 0x3F;
        long epochSec = days * 86_400L + h * 3_600L + mi * 60L + sec - offsetSecs;
        r.pos = q + 1;
        return Instant.ofEpochSecond(epochSec, nanos);
    }

    /**
     * Parse a canonical quoted ISO-8601 {@link OffsetDateTime}
     * ({@code "YYYY-MM-DDTHH:MM[:SS[.f...]](Z|±HH:MM[:SS])"}) directly from {@code r.data}.
     */
    static OffsetDateTime readOffsetDateTime(JqValues.JsonByteReader r) {
        byte[] d = r.data;
        int p = r.pos;
        int end = r.end;
        if (p + 19 > end || d[p] != '"') {
            return null;
        }
        int start = p + 1;
        if ((d[start + 10] | 0x20) != 't') {
            return null;
        }
        int date = parseDate10(d, start);
        if (date < 0) {
            return null;
        }
        int tStart = start + 11;
        int time;
        int q;
        int nanos = 0;
        if (tStart + 8 <= end && d[tStart + 5] == ':') {
            time = parseTime8(d, tStart);
            if (time < 0) {
                return null;
            }
            q = tStart + 8;
            if (q < end && d[q] == '.') {
                long np = parseNanos(d, q + 1, end);
                if (np < 0L) {
                    return null;
                }
                nanos = (int) np;
                q = (int) (np >>> 32);
            }
        } else {
            time = parseTime5(d, tStart);
            if (time < 0) {
                return null;
            }
            q = tStart + 5;
        }
        long op = parseOffset(d, q, end);
        if (op < 0L) {
            return null;
        }
        int offsetSecs = (int) op;
        q = (int) (op >>> 32);
        if (q >= end || d[q] != '"') {
            return null;
        }
        if (r.maxStringLength >= 0 && (q - start) > r.maxStringLength) {
            return null;
        }
        r.pos = q + 1;
        return OffsetDateTime.of(
                date >>> 9, (date >>> 5) & 0xF, date & 0x1F,
                time >>> 12, (time >>> 6) & 0x3F, time & 0x3F, nanos,
                zoneOffsetOf(offsetSecs));
    }

    /**
     * Parse a canonical quoted ISO-8601 {@link ZonedDateTime}
     * ({@code "YYYY-MM-DDTHH:MM[:SS[.f...]](Z|±HH:MM[:SS])([ZoneId])?"}) directly
     * from {@code r.data}.
     */
    static ZonedDateTime readZonedDateTime(JqValues.JsonByteReader r) {
        byte[] d = r.data;
        int p = r.pos;
        int end = r.end;
        if (p + 19 > end || d[p] != '"') {
            return null;
        }
        int start = p + 1;
        if ((d[start + 10] | 0x20) != 't') {
            return null;
        }
        int date = parseDate10(d, start);
        if (date < 0) {
            return null;
        }
        int tStart = start + 11;
        int time;
        int q;
        int nanos = 0;
        if (tStart + 8 <= end && d[tStart + 5] == ':') {
            time = parseTime8(d, tStart);
            if (time < 0) {
                return null;
            }
            q = tStart + 8;
            if (q < end && d[q] == '.') {
                long np = parseNanos(d, q + 1, end);
                if (np < 0L) {
                    return null;
                }
                nanos = (int) np;
                q = (int) (np >>> 32);
            }
        } else {
            time = parseTime5(d, tStart);
            if (time < 0) {
                return null;
            }
            q = tStart + 5;
        }
        long op = parseOffset(d, q, end);
        if (op < 0L) {
            return null;
        }
        int offsetSecs = (int) op;
        q = (int) (op >>> 32);
        if (q >= end) {
            return null;
        }
        if (d[q] == '"') {
            if (r.maxStringLength >= 0 && (q - start) > r.maxStringLength) {
                return null;
            }
            r.pos = q + 1;
            return ZonedDateTime.of(
                    date >>> 9, (date >>> 5) & 0xF, date & 0x1F,
                    time >>> 12, (time >>> 6) & 0x3F, time & 0x3F, nanos,
                    zoneOffsetOf(offsetSecs));
        }
        if (d[q] != '[') {
            return null;
        }
        int zStart = q + 1;
        int zEnd = zStart;
        int hash = 0x811C9DC5;
        while (zEnd < end) {
            byte b = d[zEnd];
            if (b == ']') {
                break;
            }
            if (b < 0x21 || b > 0x7E || b == '"' || b == '\\') {
                return null;
            }
            hash = (hash ^ b) * 0x01000193;
            zEnd++;
        }
        if (zEnd == zStart || zEnd + 1 >= end || d[zEnd] != ']' || d[zEnd + 1] != '"') {
            return null;
        }
        if (r.maxStringLength >= 0 && (zEnd + 1 - start) > r.maxStringLength) {
            return null;
        }
        ZoneId zone = lookupZoneId(d, zStart, zEnd, hash);
        if (zone == null) {
            return null;
        }
        long days = epochDay(date >>> 9, (date >>> 5) & 0xF, date & 0x1F);
        int h = time >>> 12;
        int mi = (time >>> 6) & 0x3F;
        int sec = time & 0x3F;
        long epochSec = days * 86_400L + h * 3_600L + mi * 60L + sec - offsetSecs;
        r.pos = zEnd + 2;
        return ZonedDateTime.ofInstant(Instant.ofEpochSecond(epochSec, nanos), zone);
    }

    /**
     * Parse a canonical quoted ISO-8601 {@link Duration}
     * ({@code "[-+]?P([-+]?[0-9]+D)?(T([-+]?[0-9]+H)?([-+]?[0-9]+M)?([-+]?[0-9]+([.,][0-9]{1,9})?S)?)?"})
     * directly from {@code r.data}.
     */
    static Duration readDuration(JqValues.JsonByteReader r) {
        byte[] d = r.data;
        int p = r.pos;
        int end = r.end;
        if (p + 4 > end || d[p] != '"') {
            return null;
        }
        int start = p + 1;
        int q = start;
        boolean negAll = false;
        byte c = d[q];
        if (c == '-') {
            negAll = true;
            if (++q >= end) return null;
            c = d[q];
        } else if (c == '+') {
            if (++q >= end) return null;
            c = d[q];
        }
        if ((c | 0x20) != 'p') {
            return null;
        }
        if (++q >= end) {
            return null;
        }
        long totalSecs = 0L;
        int totalNanos = 0;
        boolean hasAny = false;
        boolean sawT = false;
        boolean hasTimeComp = false;
        int stage = 0; // 0=start(D/T), 1=after T(H/M/S), 2=after H(M/S), 3=after M(S), 4=after S
        while (q < end && d[q] != '"') {
            c = d[q];
            if ((c | 0x20) == 't') {
                if (sawT) return null;
                sawT = true;
                stage = 1;
                q++;
                continue;
            }
            if (stage == 4) {
                return null;
            }
            boolean negComp = false;
            if (c == '-') {
                negComp = true;
                if (++q >= end) return null;
            } else if (c == '+') {
                if (++q >= end) return null;
            }
            int numStart = q;
            long val = 0L;
            while (q < end) {
                int digit = d[q] - '0';
                if (Integer.compareUnsigned(digit, 9) > 0) break;
                if (val > 922_337_203_685_477_580L
                        || (val == 922_337_203_685_477_580L && digit > (negComp ? 8 : 7))) {
                    return null;
                }
                val = val * 10L + digit;
                q++;
            }
            if (q == numStart || q >= end) {
                return null;
            }
            byte unit = d[q];
            int fracNanos = 0;
            if (unit == '.' || unit == ',') {
                if (!sawT) return null;
                long np = parseNanos(d, q + 1, end);
                if (np < 0L) return null;
                fracNanos = (int) np;
                q = (int) (np >>> 32);
                if (q >= end || (d[q] | 0x20) != 's') {
                    return null;
                }
                unit = 's';
            }
            int lower = unit | 0x20;
            q++;
            long signedVal = negComp ? -val : val;
            long deltaSecs;
            if (lower == 'd') {
                if (sawT || stage != 0) return null;
                if (signedVal > Long.MAX_VALUE / 86_400L || signedVal < Long.MIN_VALUE / 86_400L) {
                    return null;
                }
                deltaSecs = signedVal * 86_400L;
                stage = 1; // Only T (or closing quote) may follow D
            } else if (lower == 'h') {
                if (!sawT || stage > 1) return null;
                if (signedVal > Long.MAX_VALUE / 3_600L || signedVal < Long.MIN_VALUE / 3_600L) {
                    return null;
                }
                deltaSecs = signedVal * 3_600L;
                stage = 2;
                hasTimeComp = true;
            } else if (lower == 'm') {
                if (!sawT || stage > 2) return null;
                if (signedVal > Long.MAX_VALUE / 60L || signedVal < Long.MIN_VALUE / 60L) {
                    return null;
                }
                deltaSecs = signedVal * 60L;
                stage = 3;
                hasTimeComp = true;
            } else if (lower == 's') {
                if (!sawT || stage > 3) return null;
                deltaSecs = signedVal;
                totalNanos = negComp ? -fracNanos : fracNanos;
                stage = 4;
                hasTimeComp = true;
            } else {
                return null;
            }
            long sum = totalSecs + deltaSecs;
            // Signed overflow check without throwing ArithmeticException
            if (((totalSecs ^ sum) & (deltaSecs ^ sum)) < 0L) {
                return null;
            }
            totalSecs = sum;
            hasAny = true;
        }
        if (q >= end || d[q] != '"' || !hasAny || (sawT && !hasTimeComp)) {
            return null;
        }
        if (r.maxStringLength >= 0 && (q - start) > r.maxStringLength) {
            return null;
        }
        if (negAll) {
            if (totalSecs == Long.MIN_VALUE && totalNanos == 0) {
                return null;
            }
            if (totalSecs == Long.MIN_VALUE) {
                // -(Long.MIN_VALUE + totalNanos) only valid if totalNanos > 0
                if (totalNanos < 0) return null;
                // Wait: let Duration.ofSeconds(totalSecs, totalNanos).negated() handle boundary or fallback
                return null;
            }
            totalSecs = -totalSecs;
            totalNanos = -totalNanos;
        }
        // Guard against Duration.ofSeconds(Long.MIN_VALUE, negativeNanos) / Long.MAX_VALUE overflow
        if ((totalSecs == Long.MIN_VALUE && totalNanos < 0)
                || (totalSecs == Long.MAX_VALUE && totalNanos >= 1_000_000_000)) {
            return null;
        }
        r.pos = q + 1;
        return Duration.ofSeconds(totalSecs, totalNanos);
    }

    // ========================================================================
    //  Direct byte[] writers (zero String allocation, exact toString() parity)
    // ========================================================================

    /**
     * Write a quoted {@link UUID} ({@code "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx"})
     * directly into {@code out} via branchless SWAR nibble-to-ASCII conversion
     * and 5 big-endian 8-byte stores (zero table loads, zero byte stores).
     */
    static void writeUuid(ByteOutput out, UUID value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        out.ensureCapacity(38);
        byte[] b = out.buf;
        int p = out.pos;
        long msb = value.getMostSignificantBits();
        long lsb = value.getLeastSignificantBits();
        long h0 = hex8((int) (msb >>> 32));
        long h1 = hex8((int) msb);
        long h2 = hex8((int) (lsb >>> 32));
        long h3 = hex8((int) lsb);
        LONG_BE.set(b, p, (0x22L << 56) | (h0 >>> 8));
        LONG_BE.set(b, p + 8, (h0 << 56) | (0x2DL << 48)
                | ((h1 >>> 32) << 16) | (0x2DL << 8) | ((h1 >>> 24) & 0xFFL));
        LONG_BE.set(b, p + 16, ((h1 & 0x00FF_FFFFL) << 40) | (0x2DL << 32) | (h2 >>> 32));
        LONG_BE.set(b, p + 24, (0x2DL << 56) | ((h2 & 0xFFFF_FFFFL) << 24) | (h3 >>> 40));
        LONG_BE.set(b, p + 30, (h3 << 8) | 0x22L);
        out.pos = p + 38;
    }

    /**
     * Write a quoted ISO-8601 {@link LocalDate} directly into {@code out},
     * matching {@link LocalDate#toString()} byte-for-byte.
     */
    static void writeLocalDate(ByteOutput out, LocalDate value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        int y = value.getYear();
        int m = value.getMonthValue();
        int day = value.getDayOfMonth();
        int total = 2 + yearLen(y) + 6;
        out.ensureCapacity(total);
        byte[] b = out.buf;
        int p = out.pos;
        b[p++] = '"';
        p = writeDateAt(b, p, y, m, day);
        b[p++] = '"';
        out.pos = p;
    }

    /**
     * Write a quoted ISO-8601 {@link LocalTime} directly into {@code out},
     * matching {@link LocalTime#toString()} byte-for-byte (omitting {@code :ss}
     * when {@code second == 0 && nano == 0}, emitting 3/6/9-digit nanos).
     */
    static void writeLocalTime(ByteOutput out, LocalTime value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        int h = value.getHour();
        int mi = value.getMinute();
        int sec = value.getSecond();
        int nano = value.getNano();
        int total = 2 + timeLen(sec, nano, false);
        out.ensureCapacity(total);
        byte[] b = out.buf;
        int p = out.pos;
        b[p++] = '"';
        p = writeTimeAt(b, p, h, mi, sec, nano, false);
        b[p++] = '"';
        out.pos = p;
    }

    /**
     * Write a quoted ISO-8601 {@link LocalDateTime} directly into {@code out},
     * matching {@link LocalDateTime#toString()} byte-for-byte.
     */
    static void writeLocalDateTime(ByteOutput out, LocalDateTime value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        int y = value.getYear();
        int m = value.getMonthValue();
        int day = value.getDayOfMonth();
        int h = value.getHour();
        int mi = value.getMinute();
        int sec = value.getSecond();
        int nano = value.getNano();
        int total = 2 + yearLen(y) + 7 + timeLen(sec, nano, false);
        out.ensureCapacity(total);
        byte[] b = out.buf;
        int p = out.pos;
        b[p++] = '"';
        p = writeDateAt(b, p, y, m, day);
        b[p++] = 'T';
        p = writeTimeAt(b, p, h, mi, sec, nano, false);
        b[p++] = '"';
        out.pos = p;
    }

    /**
     * Write a quoted ISO-8601 {@link Instant} directly into {@code out},
     * matching {@link Instant#toString()} byte-for-byte (always including
     * {@code :ss}, 3/6/9-digit nanos, trailing {@code Z}, and signed 5+-digit
     * years for {@code Instant.MIN}/{@code Instant.MAX}).
     */
    static void writeInstant(ByteOutput out, Instant value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        long epochSec = value.getEpochSecond();
        int nano = value.getNano();
        if (epochSec >= 0L && epochSec < YEAR_10000_EPOCH_SEC) {
            // Fast 32-bit int path for years 1970..9999 (zero 64-bit idiv).
            // 86400 = 675 << 7, and (253_402_300_800L >>> 7) < Integer.MAX_VALUE.
            int epochDay = (int) (epochSec >>> 7) / 675;
            int secsOfDay = (int) (epochSec - epochDay * 86_400L);
            int z = epochDay + 719_468;
            int era = z / 146_097;
            int doe = z - era * 146_097;
            int yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365;
            int y = yoe + era * 400;
            int doy = doe - (365 * yoe + (yoe >>> 2) - yoe / 100);
            int mp = (5 * doy + 2) / 153;
            int day = doy - (153 * mp + 2) / 5 + 1;
            int month = mp < 10 ? mp + 3 : mp - 9;
            if (month <= 2) {
                y++;
            }
            int hour = secsOfDay / 3_600;
            int rem = secsOfDay - hour * 3_600;
            int minute = rem / 60;
            int second = rem - minute * 60;
            int total = 22 + nanoLen(nano);
            out.ensureCapacity(total);
            byte[] b = out.buf;
            int p = out.pos;
            b[p++] = '"';
            p = writeDate4At(b, p, y, month, day);
            b[p++] = 'T';
            p = writeTimeAt(b, p, hour, minute, second, nano, true);
            b[p++] = 'Z';
            b[p++] = '"';
            out.pos = p;
            return;
        }
        writeInstantExtended(out, epochSec, nano);
    }

    private static void writeInstantExtended(ByteOutput out, long epochSec, int nano) {
        long epochDay = Math.floorDiv(epochSec, 86_400L);
        int secsOfDay = Math.floorMod(epochSec, 86_400);
        long z = epochDay + 719_468L;
        long era = (z >= 0L ? z : z - 146_096L) / 146_097L;
        int doe = (int) (z - era * 146_097L);
        int yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365;
        int y = (int) (yoe + era * 400L);
        int doy = doe - (365 * yoe + (yoe >>> 2) - yoe / 100);
        int mp = (5 * doy + 2) / 153;
        int day = doy - (153 * mp + 2) / 5 + 1;
        int month = mp < 10 ? mp + 3 : mp - 9;
        if (month <= 2) {
            y++;
        }
        int hour = secsOfDay / 3_600;
        int rem = secsOfDay - hour * 3_600;
        int minute = rem / 60;
        int second = rem - minute * 60;
        int total = 2 + yearLen(y) + 16 + nanoLen(nano);
        out.ensureCapacity(total);
        byte[] b = out.buf;
        int p = out.pos;
        b[p++] = '"';
        p = writeDateAt(b, p, y, month, day);
        b[p++] = 'T';
        p = writeTimeAt(b, p, hour, minute, second, nano, true);
        b[p++] = 'Z';
        b[p++] = '"';
        out.pos = p;
    }

    /**
     * Write a quoted ISO-8601 {@link OffsetDateTime} directly into {@code out},
     * matching {@link OffsetDateTime#toString()} byte-for-byte.
     */
    static void writeOffsetDateTime(ByteOutput out, OffsetDateTime value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        int y = value.getYear();
        int m = value.getMonthValue();
        int day = value.getDayOfMonth();
        int h = value.getHour();
        int mi = value.getMinute();
        int sec = value.getSecond();
        int nano = value.getNano();
        int offsetSecs = value.getOffset().getTotalSeconds();
        int total = 2 + yearLen(y) + 7 + timeLen(sec, nano, false) + offsetLen(offsetSecs);
        out.ensureCapacity(total);
        byte[] b = out.buf;
        int p = out.pos;
        b[p++] = '"';
        p = writeDateAt(b, p, y, m, day);
        b[p++] = 'T';
        p = writeTimeAt(b, p, h, mi, sec, nano, false);
        p = writeOffsetAt(b, p, offsetSecs);
        b[p++] = '"';
        out.pos = p;
    }

    /**
     * Write a quoted ISO-8601 {@link ZonedDateTime} directly into {@code out},
     * matching {@link ZonedDateTime#toString()} byte-for-byte.
     */
    static void writeZonedDateTime(ByteOutput out, ZonedDateTime value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        int y = value.getYear();
        int m = value.getMonthValue();
        int day = value.getDayOfMonth();
        int h = value.getHour();
        int mi = value.getMinute();
        int sec = value.getSecond();
        int nano = value.getNano();
        ZoneOffset offset = value.getOffset();
        ZoneId zone = value.getZone();
        int offsetSecs = offset.getTotalSeconds();
        String zoneId = (offset != zone) ? zone.getId() : null;
        int zoneLen = zoneId != null ? zoneId.length() + 2 : 0;
        int total = 2 + yearLen(y) + 7 + timeLen(sec, nano, false) + offsetLen(offsetSecs) + zoneLen;
        out.ensureCapacity(total);
        byte[] b = out.buf;
        int p = out.pos;
        b[p++] = '"';
        p = writeDateAt(b, p, y, m, day);
        b[p++] = 'T';
        p = writeTimeAt(b, p, h, mi, sec, nano, false);
        p = writeOffsetAt(b, p, offsetSecs);
        if (zoneId != null) {
            b[p++] = '[';
            int len = zoneId.length();
            for (int i = 0; i < len; i++) {
                b[p++] = (byte) zoneId.charAt(i);
            }
            b[p++] = ']';
        }
        b[p++] = '"';
        out.pos = p;
    }

    /**
     * Write a quoted ISO-8601 {@link Duration} directly into {@code out},
     * matching {@link Duration#toString()} byte-for-byte (including negative
     * sub-second {@code PT-0.5S}, {@code PT-1M-0.5S}, full trailing-zero
     * stripping, and {@code Long.MIN_VALUE} seconds).
     */
    static void writeDuration(ByteOutput out, Duration value) {
        if (value == null) {
            out.writeNull();
            return;
        }
        long seconds = value.getSeconds();
        int nanos = value.getNano();
        if (seconds == 0L && nanos == 0) {
            out.ensureCapacity(6);
            byte[] b = out.buf;
            int p = out.pos;
            b[p] = '"';
            b[p + 1] = 'P';
            b[p + 2] = 'T';
            b[p + 3] = '0';
            b[p + 4] = 'S';
            b[p + 5] = '"';
            out.pos = p + 6;
            return;
        }
        boolean negSubSec = seconds < 0L && nanos > 0;
        long effectiveSecs = negSubSec ? seconds + 1L : seconds;
        long hours = effectiveSecs / 3_600L;
        int rem = (int) (effectiveSecs - hours * 3_600L);
        int minutes = rem / 60;
        int secs = rem - minutes * 60;
        boolean emitSecs = secs != 0 || nanos != 0 || (hours == 0L && minutes == 0);
        int frac = 0;
        int fracDigits = 0;
        if (nanos > 0) {
            frac = seconds < 0L ? 1_000_000_000 - nanos : nanos;
            fracDigits = 9;
            int q1000 = frac / 1_000;
            if (frac == q1000 * 1_000) {
                frac = q1000;
                fracDigits = 6;
                q1000 = frac / 1_000;
                if (frac == q1000 * 1_000) {
                    frac = q1000;
                    fracDigits = 3;
                }
            }
            while (fracDigits > 1) {
                int q10 = frac / 10;
                if (frac != q10 * 10) {
                    break;
                }
                frac = q10;
                fracDigits--;
            }
        }
        int total = 4; // '"' + 'P' + 'T' + '"'
        if (hours != 0L) {
            total += signedLongLen(hours) + 1;
        }
        if (minutes != 0) {
            total += signedIntLen(minutes) + 1;
        }
        if (emitSecs) {
            if (negSubSec && secs == 0) {
                total += 2; // "-0"
            } else {
                total += signedIntLen(secs);
            }
            if (fracDigits > 0) {
                total += 1 + fracDigits;
            }
            total += 1; // 'S'
        }
        out.ensureCapacity(total);
        byte[] b = out.buf;
        int p = out.pos;
        b[p++] = '"';
        b[p++] = 'P';
        b[p++] = 'T';
        if (hours != 0L) {
            p = writeSignedLongAt(b, p, hours);
            b[p++] = 'H';
        }
        if (minutes != 0) {
            p = writeSignedIntAt(b, p, minutes);
            b[p++] = 'M';
        }
        if (emitSecs) {
            if (negSubSec && secs == 0) {
                b[p++] = '-';
                b[p++] = '0';
            } else {
                p = writeSignedIntAt(b, p, secs);
            }
            if (fracDigits > 0) {
                b[p++] = '.';
                int end = p + fracDigits;
                int cur = end;
                int v = frac;
                while (v >= 100) {
                    int q = v / 100;
                    cur -= 2;
                    SHORT_LE.set(b, cur, DIGIT_PAIRS_LE[v - q * 100]);
                    v = q;
                }
                if (v >= 10) {
                    cur -= 2;
                    SHORT_LE.set(b, cur, DIGIT_PAIRS_LE[v]);
                } else {
                    b[--cur] = (byte) ('0' + v);
                }
                while (cur > p) {
                    b[--cur] = '0';
                }
                p = end;
            }
            b[p++] = 'S';
        }
        b[p++] = '"';
        out.pos = p;
    }

    // ========================================================================
    //  Internal SWAR & formatting primitives
    // ========================================================================

    /**
     * Return a non-zero mask if any byte in {@code w} is not an ASCII hex digit
     * ({@code '0'..'9'}, {@code 'A'..'F'}, {@code 'a'..'f'}). Zero cross-lane
     * borrows across all {@code 2^64} inputs.
     */
    private static long invalidHexMask(long w) {
        long nonAscii = w & 0x8080_8080_8080_8080L;
        long w7 = w & 0x7F7F_7F7F_7F7F_7F7FL;
        long h = 0x8080_8080_8080_8080L;
        long isDigit = ((w7 | h) - 0x3030_3030_3030_3030L)
                & ((0x3939_3939_3939_3939L | h) - w7);
        long wl = w7 | 0x2020_2020_2020_2020L;
        long isAlpha = ((wl | h) - 0x6161_6161_6161_6161L)
                & ((0x6666_6666_6666_6666L | h) - wl);
        return nonAscii | (~(isDigit | isAlpha) & h);
    }

    /**
     * Pack 8 validated ASCII hex bytes (big-endian in {@code w}) into a 32-bit
     * unsigned value in the low 32 bits of the returned {@code long}.
     */
    private static long packHex8(long w) {
        long n = (w & 0x0F0F_0F0F_0F0F_0F0FL) + (((w & 0x4040_4040_4040_4040L) >>> 6) * 9L);
        n = ((n & 0x0F00_0F00_0F00_0F00L) >>> 4) | (n & 0x000F_000F_000F_000FL);
        n = ((n & 0x00FF_0000_00FF_0000L) >>> 8) | (n & 0x0000_00FF_0000_00FFL);
        return ((n >>> 16) | n) & 0xFFFF_FFFFL;
    }

    /**
     * Convert 8 nibbles of a 32-bit {@code int} into 8 lowercase ASCII hex bytes
     * packed in big-endian order inside a {@code long} (zero memory lookups).
     */
    private static long hex8(int x) {
        long v = x & 0xFFFF_FFFFL;
        long t = ((v & 0xFFFF_0000L) << 16) | (v & 0x0000_FFFFL);
        t = ((t & 0x0000_FF00_0000_FF00L) << 8) | (t & 0x0000_00FF_0000_00FFL);
        t = ((t & 0x00F0_00F0_00F0_00F0L) << 4) | (t & 0x000F_000F_000F_000FL);
        long m = (t + 0x0606_0606_0606_0606L) & 0x1010_1010_1010_1010L;
        return t + 0x3030_3030_3030_3030L + ((m >>> 4) * 0x27L);
    }

    /**
     * Parse 10-byte {@code YYYY-MM-DD} at {@code d[off..off+9]} using a single
     * 8-byte SWAR digit check. Returns {@code (year << 9) | (month << 5) | day},
     * or {@code -1} on invalid syntax or out-of-range calendar date.
     */
    private static int parseDate10(byte[] d, int off) {
        long w = (long) LONG_LE.get(d, off);
        if ((w & 0xFF00_00FF_0000_0000L) != 0x2D00_002D_0000_0000L) {
            return -1;
        }
        int d2 = (short) SHORT_LE.get(d, off + 8) & 0xFFFF;
        long wd = (w & 0x00FF_FF00_FFFF_FFFFL)
                | ((long) (d2 & 0xFF) << 32)
                | ((long) (d2 & 0xFF00) << 48);
        if (!SwarUtil.isEightDigits(wd)) {
            return -1;
        }
        long sub = wd - 0x3030_3030_3030_3030L;
        int y = (int) (sub & 0xFF) * 1_000
                + (int) ((sub >>> 8) & 0xFF) * 100
                + (int) ((sub >>> 16) & 0xFF) * 10
                + (int) ((sub >>> 24) & 0xFF);
        int m = (int) ((sub >>> 40) & 0xFF) * 10 + (int) ((sub >>> 48) & 0xFF);
        int day = (int) ((sub >>> 32) & 0xFF) * 10 + (int) (sub >>> 56);
        if (m < 1 || m > 12 || day < 1 || day > maxDayOfMonth(y, m)) {
            return -1;
        }
        return (y << 9) | (m << 5) | day;
    }

    /**
     * Parse 8-byte {@code HH:MM:SS} at {@code d[off..off+7]} using a single
     * 8-byte SWAR digit check. Returns {@code (h << 12) | (mi << 6) | sec}, or {@code -1}.
     */
    private static int parseTime8(byte[] d, int off) {
        long w = (long) LONG_LE.get(d, off);
        if ((w & 0x0000_FF00_00FF_0000L) != 0x0000_3A00_003A_0000L) {
            return -1;
        }
        long wd = (w & 0xFFFF_00FF_FF00_FFFFL) | 0x0000_3000_0030_0000L;
        if (!SwarUtil.isEightDigits(wd)) {
            return -1;
        }
        long sub = wd - 0x3030_3030_3030_3030L;
        int h = (int) (sub & 0xFF) * 10 + (int) ((sub >>> 8) & 0xFF);
        int mi = (int) ((sub >>> 24) & 0xFF) * 10 + (int) ((sub >>> 32) & 0xFF);
        int sec = (int) ((sub >>> 48) & 0xFF) * 10 + (int) (sub >>> 56);
        if (h > 23 || mi > 59 || sec > 59) {
            return -1;
        }
        return (h << 12) | (mi << 6) | sec;
    }

    /** Parse 5-byte {@code HH:MM} at {@code d[off..off+4]}. Returns {@code (h << 12) | (mi << 6)}, or {@code -1}. */
    private static int parseTime5(byte[] d, int off) {
        if (d[off + 2] != ':') {
            return -1;
        }
        int h = parse2Digits(d, off);
        int mi = parse2Digits(d, off + 3);
        if ((h | mi) < 0 || h > 23 || mi > 59) {
            return -1;
        }
        return (h << 12) | (mi << 6);
    }

    private static int parse2Digits(byte[] d, int off) {
        int d0 = d[off] - '0';
        int d1 = d[off + 1] - '0';
        if (Integer.compareUnsigned(d0, 9) > 0 || Integer.compareUnsigned(d1, 9) > 0) {
            return -1;
        }
        return d0 * 10 + d1;
    }

    /**
     * Parse 1..9 fractional second digits starting at {@code off}.
     * Returns {@code ((long) endPos << 32) | nanos}, or {@code -1L} if 0 or >9 digits.
     */
    private static long parseNanos(byte[] d, int off, int end) {
        // Common 9-digit (nanos) fast path via 8-digit SWAR + 9th digit
        if (off + 9 <= end && (off + 9 == end || Integer.compareUnsigned(d[off + 9] - '0', 9) > 0)) {
            long w = (long) LONG_LE.get(d, off);
            int d8 = d[off + 8] - '0';
            if (SwarUtil.isEightDigits(w) && Integer.compareUnsigned(d8, 9) <= 0) {
                int nanos = SwarUtil.parseEightDigits(w) * 10 + d8;
                return ((long) (off + 9) << 32) | nanos;
            }
        }
        // Common 3-digit (millis) fast path
        if (off + 3 <= end && (off + 3 == end || Integer.compareUnsigned(d[off + 3] - '0', 9) > 0)) {
            int d0 = d[off] - '0';
            int d1 = d[off + 1] - '0';
            int d2 = d[off + 2] - '0';
            if (Integer.compareUnsigned(d0, 9) <= 0
                    && Integer.compareUnsigned(d1, 9) <= 0
                    && Integer.compareUnsigned(d2, 9) <= 0) {
                int nanos = (d0 * 100 + d1 * 10 + d2) * 1_000_000;
                return ((long) (off + 3) << 32) | nanos;
            }
        }
        // Common 6-digit (micros) fast path
        if (off + 6 <= end && (off + 6 == end || Integer.compareUnsigned(d[off + 6] - '0', 9) > 0)) {
            int a = parse2Digits(d, off);
            int b = parse2Digits(d, off + 2);
            int c = parse2Digits(d, off + 4);
            if ((a | b | c) >= 0) {
                int nanos = (a * 10_000 + b * 100 + c) * 1_000;
                return ((long) (off + 6) << 32) | nanos;
            }
        }
        int p = off;
        int limit = Math.min(end, off + 9);
        int val = 0;
        while (p < limit) {
            int digit = d[p] - '0';
            if (Integer.compareUnsigned(digit, 9) > 0) {
                break;
            }
            val = val * 10 + digit;
            p++;
        }
        int len = p - off;
        if (len == 0 || (p < end && Integer.compareUnsigned(d[p] - '0', 9) <= 0)) {
            return -1L;
        }
        return ((long) p << 32) | (val * NANO_SCALES[len]);
    }

    /**
     * Parse an ISO-8601 offset ({@code Z}, {@code z}, {@code ±HH:MM}, or {@code ±HH:MM:SS}).
     * Returns {@code ((long) nextPos << 32) | (totalSecs & 0xFFFF_FFFFL)}, or {@code -1L}.
     */
    private static long parseOffset(byte[] d, int p, int end) {
        if (p >= end) {
            return -1L;
        }
        byte c = d[p];
        if (c == 'Z' || c == 'z') {
            return (long) (p + 1) << 32;
        }
        if ((c != '+' && c != '-') || p + 6 > end || d[p + 3] != ':') {
            return -1L;
        }
        int oh = parse2Digits(d, p + 1);
        int om = parse2Digits(d, p + 4);
        if ((oh | om) < 0 || oh > 18 || om > 59) {
            return -1L;
        }
        int next = p + 6;
        int os = 0;
        if (next + 3 <= end && d[next] == ':') {
            os = parse2Digits(d, next + 1);
            if (os < 0 || os > 59) {
                return -1L;
            }
            next += 3;
        }
        int absSecs = oh * 3_600 + om * 60 + os;
        if (absSecs > 64_800) {
            return -1L;
        }
        int totalSecs = (c == '-') ? -absSecs : absSecs;
        return ((long) next << 32) | (totalSecs & 0xFFFF_FFFFL);
    }

    private static ZoneOffset zoneOffsetOf(int totalSecs) {
        if (totalSecs == 0) {
            return ZoneOffset.UTC;
        }
        int q = totalSecs / 900;
        if (q * 900 == totalSecs) {
            return QUARTER_HOUR_OFFSETS[q + 72];
        }
        return ZoneOffset.ofTotalSeconds(totalSecs);
    }

    private static ZoneId lookupZoneId(byte[] d, int start, int end, int hash) {
        int len = end - start;
        if (len > 64) {
            return null;
        }
        int base = (hash ^ (hash >>> 16)) & ZONE_CACHE_MASK;
        int emptySlot = -1;
        for (int probe = 0; probe < 4; probe++) {
            int slot = (base + probe) & ZONE_CACHE_MASK;
            ZoneIdEntry e = ZONE_CACHE[slot];
            if (e == null) {
                if (emptySlot < 0) emptySlot = slot;
                break;
            }
            if (e.hash == hash && e.utf8.length == len
                    && Arrays.equals(d, start, end, e.utf8, 0, len)) {
                return e.zone;
            }
        }
        String name = new String(d, start, len, StandardCharsets.ISO_8859_1);
        ZoneId z;
        try {
            z = ZoneId.of(name);
        } catch (DateTimeException ex) {
            return null;
        }
        int target = emptySlot >= 0 ? emptySlot : base;
        ZONE_CACHE[target] = new ZoneIdEntry(Arrays.copyOfRange(d, start, end), hash, z);
        return z;
    }

    private static int maxDayOfMonth(int year, int month) {
        if (month == 2) {
            return ((year & 3) == 0 && (year % 100 != 0 || year % 400 == 0)) ? 29 : 28;
        }
        return MONTH_DAYS[month];
    }

    /** Hinnant proleptic Gregorian {@code (year, month, day) -> epochDay} (zero allocation). */
    static long epochDay(int y, int m, int d) {
        int yr = m <= 2 ? y - 1 : y;
        int era = (yr >= 0 ? yr : yr - 399) / 400;
        int yoe = yr - era * 400;
        int doy = (153 * (m + (m > 2 ? -3 : 9)) + 2) / 5 + d - 1;
        int doe = yoe * 365 + (yoe >>> 2) - yoe / 100 + doy;
        return era * 146_097L + doe - 719_468L;
    }

    private static int yearLen(int y) {
        if (y >= 0 && y <= 9_999) {
            return 4;
        }
        if (y < 0 && y >= -9_999) {
            return 5;
        }
        int abs = y < 0 ? -y : y;
        return 1 + positiveIntLen(abs);
    }

    private static int timeLen(int sec, int nano, boolean alwaysSeconds) {
        if (!alwaysSeconds && sec == 0 && nano == 0) {
            return 5;
        }
        return 8 + nanoLen(nano);
    }

    private static int nanoLen(int nano) {
        if (nano == 0) {
            return 0;
        }
        if (nano % 1_000_000 == 0) {
            return 4;
        }
        if (nano % 1_000 == 0) {
            return 7;
        }
        return 10;
    }

    private static int offsetLen(int totalSecs) {
        if (totalSecs == 0) {
            return 1;
        }
        return (totalSecs % 60 == 0) ? 6 : 9;
    }

    private static int writeDate4At(byte[] b, int p, int y, int m, int day) {
        int hi = y / 100;
        SHORT_LE.set(b, p, DIGIT_PAIRS_LE[hi]);
        SHORT_LE.set(b, p + 2, DIGIT_PAIRS_LE[y - hi * 100]);
        b[p + 4] = '-';
        SHORT_LE.set(b, p + 5, DIGIT_PAIRS_LE[m]);
        b[p + 7] = '-';
        SHORT_LE.set(b, p + 8, DIGIT_PAIRS_LE[day]);
        return p + 10;
    }

    private static int writeDateAt(byte[] b, int p, int y, int m, int day) {
        if (y >= 0 && y <= 9_999) {
            return writeDate4At(b, p, y, m, day);
        }
        if (y < 0) {
            b[p++] = '-';
            int abs = -y;
            if (abs <= 9_999) {
                int hi = abs / 100;
                SHORT_LE.set(b, p, DIGIT_PAIRS_LE[hi]);
                SHORT_LE.set(b, p + 2, DIGIT_PAIRS_LE[abs - hi * 100]);
                p += 4;
            } else {
                p = writePositiveIntAt(b, p, abs);
            }
        } else {
            b[p++] = '+';
            p = writePositiveIntAt(b, p, y);
        }
        b[p] = '-';
        SHORT_LE.set(b, p + 1, DIGIT_PAIRS_LE[m]);
        b[p + 3] = '-';
        SHORT_LE.set(b, p + 4, DIGIT_PAIRS_LE[day]);
        return p + 6;
    }

    private static int writeTimeAt(byte[] b, int p, int h, int mi, int sec, int nano, boolean alwaysSeconds) {
        SHORT_LE.set(b, p, DIGIT_PAIRS_LE[h]);
        b[p + 2] = ':';
        SHORT_LE.set(b, p + 3, DIGIT_PAIRS_LE[mi]);
        p += 5;
        if (alwaysSeconds || sec != 0 || nano != 0) {
            b[p] = ':';
            SHORT_LE.set(b, p + 1, DIGIT_PAIRS_LE[sec]);
            p += 3;
            if (nano != 0) {
                b[p++] = '.';
                int hi = nano / 1_000_000;
                int rem = nano - hi * 1_000_000;
                write3DigitsAt(b, p, hi);
                p += 3;
                if (rem != 0) {
                    int mid = rem / 1_000;
                    int lo = rem - mid * 1_000;
                    write3DigitsAt(b, p, mid);
                    p += 3;
                    if (lo != 0) {
                        write3DigitsAt(b, p, lo);
                        p += 3;
                    }
                }
            }
        }
        return p;
    }

    private static void write3DigitsAt(byte[] b, int p, int v) {
        int q = v / 100;
        b[p] = (byte) ('0' + q);
        SHORT_LE.set(b, p + 1, DIGIT_PAIRS_LE[v - q * 100]);
    }

    private static int writeOffsetAt(byte[] b, int p, int totalSecs) {
        if (totalSecs == 0) {
            b[p] = 'Z';
            return p + 1;
        }
        int abs;
        if (totalSecs < 0) {
            b[p++] = '-';
            abs = -totalSecs;
        } else {
            b[p++] = '+';
            abs = totalSecs;
        }
        int oh = abs / 3_600;
        int rem = abs - oh * 3_600;
        int om = rem / 60;
        int os = rem - om * 60;
        SHORT_LE.set(b, p, DIGIT_PAIRS_LE[oh]);
        b[p + 2] = ':';
        SHORT_LE.set(b, p + 3, DIGIT_PAIRS_LE[om]);
        p += 5;
        if (os != 0) {
            b[p] = ':';
            SHORT_LE.set(b, p + 1, DIGIT_PAIRS_LE[os]);
            p += 3;
        }
        return p;
    }

    private static int positiveIntLen(int v) {
        if (v < 10) return 1;
        if (v < 100) return 2;
        if (v < 1_000) return 3;
        if (v < 10_000) return 4;
        if (v < 100_000) return 5;
        if (v < 1_000_000) return 6;
        if (v < 10_000_000) return 7;
        if (v < 100_000_000) return 8;
        if (v < 1_000_000_000) return 9;
        return 10;
    }

    private static int signedIntLen(int v) {
        if (v < 0) {
            return 1 + positiveIntLen(-v);
        }
        return positiveIntLen(v);
    }

    private static int signedLongLen(long v) {
        if (v < 0L) {
            return 1 + ByteOutput.longDigitCount(-v);
        }
        return ByteOutput.longDigitCount(v);
    }

    private static int writePositiveIntAt(byte[] b, int p, int v) {
        int len = positiveIntLen(v);
        int end = p + len;
        int cur = end;
        while (v >= 100) {
            int q = v / 100;
            cur -= 2;
            SHORT_LE.set(b, cur, DIGIT_PAIRS_LE[v - q * 100]);
            v = q;
        }
        if (v >= 10) {
            cur -= 2;
            SHORT_LE.set(b, cur, DIGIT_PAIRS_LE[v]);
        } else {
            b[cur - 1] = (byte) ('0' + v);
        }
        return end;
    }

    private static int writeSignedIntAt(byte[] b, int p, int v) {
        if (v < 0) {
            b[p++] = '-';
            v = -v;
        }
        return writePositiveIntAt(b, p, v);
    }

    private static int writeSignedLongAt(byte[] b, int p, long v) {
        if (v < 0L) {
            b[p++] = '-';
            v = -v;
        }
        int len = ByteOutput.longDigitCount(v);
        int end = p + len;
        int cur = end;
        while (v >= 100L) {
            long q = v / 100L;
            cur -= 2;
            SHORT_LE.set(b, cur, DIGIT_PAIRS_LE[(int) (v - q * 100L)]);
            v = q;
        }
        if (v >= 10L) {
            cur -= 2;
            SHORT_LE.set(b, cur, DIGIT_PAIRS_LE[(int) v]);
        } else {
            b[cur - 1] = (byte) ('0' + v);
        }
        return end;
    }
}
