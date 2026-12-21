package io.hyperfoil.tools.jjq.value;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Objects;

/**
 * Growable byte buffer for direct UTF-8 JSON serialization.
 * Used by {@link JqValue#appendToBytes(BytOutput)} to serialize JSON
 * directly to bytes without intermediate String/StringBuilder allocation.
 *
 * <p>Public so generated mapping classes can emit JSON bytes directly.
 * Obtain an instance via {@link JqValues#acquireByteBuffer()} and release it
 * with {@link JqValues#releaseByteBuffer(BytOutput)} or
 * {@link JqValues#writeByteBuffer(BytOutput, java.io.OutputStream)}.</p>
 */
public final class BytOutput {

    private static final byte[] EMPTY_BYTES = new byte[0];

    /** VarHandle for writing a 2-byte ASCII digit pair into {@code buf} in a single store. */
    private static final VarHandle SHORT_NATIVE =
            MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.nativeOrder());

    /** Big-endian views for packed constant-key writes (issue #312). */
    private static final VarHandle INT_BE =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);
    private static final VarHandle LONG_BE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);

    /** Native-order views for copying constant-key bytes without byte swaps. */
    private static final VarHandle INT_NATIVE_VIEW =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.nativeOrder());
    private static final VarHandle LONG_NATIVE_VIEW =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.nativeOrder());

    /** Native-order 64-bit load layout for the pure-core char[] clean-ASCII SWAR scan. */
    private static final ValueLayout.OfLong LONG_NATIVE =
            ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.nativeOrder());

    /**
     * SWAR constants for four UTF-16 chars per 64-bit word. A lane is clean
     * (0x20..0x7f excluding {@code "} and {@code \}) when the OR of the word
     * and the two biased subtractions leaves no bit in {@link #CLEAN_HIGH_BITS}.
     * The two subtractions fold the vector dirty-lane tests
     * {@code ((c ^ 2) - 0x21) < 0x5f} and {@code c != '\\'} into one
     * 4-lane word without per-lane branches.
     */
    private static final long CLEAN_HIGH_BITS = 0xFF80_FF80_FF80_FF80L;
    private static final long CLEAN_QUOTE_XOR = 0x0002_0002_0002_0002L;
    private static final long CLEAN_QUOTE_SUB = 0x0021_0021_0021_0021L;
    private static final long CLEAN_BACKSLASH_XOR = 0x005C_005C_005C_005CL;
    private static final long CLEAN_BACKSLASH_SUB = 0x0001_0001_0001_0001L;
    private static final int CLEAN_SWAR_MIN = 128;

    /** Two-digit ASCII pairs {@code "00".."99"} packed in native byte order for single-store emission. */
    private static final short[] LONG_DIGIT_PAIRS = new short[100];
    static {
        boolean le = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
        for (int i = 0; i < 100; i++) {
            int d0 = '0' + (i / 10);
            int d1 = '0' + (i % 10);
            LONG_DIGIT_PAIRS[i] = (short) (le ? (d0 | (d1 << 8)) : ((d0 << 8) | d1));
        }
    }

    /**
     * Retained scratch for getChars-based string encoding (issue #157):
     * 8K chars (16 KB) per buffer, so retention stays bounded no matter
     * how large any single string is. Longer strings encode in windows;
     * windows never split a surrogate pair (back off one char).
     */
    private static final int CHAR_SCRATCH_SIZE = 8192;

    /**
     * Length at or below which ASCII writes use a plain charAt loop:
     * pollution damage on a short copy is bounded below the getChars
     * fixed cost (same crossover argument as JqString.SHORT_SCAN_MAX).
     */
    private static final int SHORT_WRITE_MAX = 64;

    byte[] buf;
    int pos;
    private char[] charScratch;
    private MemorySegment charSegment;
    private final boolean parkOnFirstGrow;
    byte[] overflowHead;
    int overflowHeadLen;

    // Serialization-scoped shared-keys prefix cache (issue #327): eliminates repeated
    // per-field JSON_KEY_SLOTS lookups when homogeneous JqObjects share String[] keys.
    // 1-hit promotion avoids any allocation on single-object documents; cleared on reset().
    // Invariant: hotKeys != null implies hotKeys.length is the object size for hotPrefixes.
    String[] hotKeys;
    KeyPrefixes hotPrefixes;
    private KeyPrefixRing keyPrefixRing;

    /**
     * Contiguous pre-formatted byte prefixes for a shared {@code String[] keys} schema:
     * {@code bytes} packs {@code {"k0":,"k1":...,"kN":} linearly and {@code ends[i]}
     * gives the exclusive end offset of key {@code i}.
     */
    static final class KeyPrefixes {
        final byte[] bytes;
        final int[] ends;

        KeyPrefixes(byte[] bytes, int[] ends) {
            this.bytes = bytes;
            this.ends = ends;
        }
    }

    private static final class KeyPrefixRing {
        private static final int CAP = 16;
        final String[][] keys = new String[CAP][];
        final int[] sizes = new int[CAP];
        final KeyPrefixes[] prefixes = new KeyPrefixes[CAP];
        int used;
        int next;
    }

    public BytOutput(int initialCapacity) {
        this.buf = new byte[initialCapacity];
        this.parkOnFirstGrow = false;
    }

    /** Create a BytOutput backed by the given buffer. Used for pre-sized serialization. */
    public BytOutput(byte[] buffer) {
        this.buf = buffer;
        this.parkOnFirstGrow = false;
    }

    private BytOutput(byte[] buffer, boolean parkOnFirstGrow) {
        this.buf = buffer;
        this.parkOnFirstGrow = parkOnFirstGrow;
    }

    /**
     * Create a pre-sized BytOutput targeting an exact-fit {@link #toByteArray()}
     * return. If the estimate fits exactly, {@code toByteArray()} returns the
     * primary buffer with zero copy. If a slight expansion or speculative write
     * reservation overflows the primary buffer, the first {@link #grow(int)}
     * parks the filled primary buffer and spills the tail into a small secondary
     * buffer instead of doubling 2x and copying twice.
     */
    static BytOutput forExactSize(int capacity) {
        return new BytOutput(new byte[capacity], true);
    }

    public void reset() {
        pos = 0;
        overflowHead = null;
        overflowHeadLen = 0;
        hotKeys = null;
        hotPrefixes = null;
        keyPrefixRing = null;
    }

    /**
     * Reset a pooled buffer and lazily restore a default backing array if a
     * previous oversized zero-copy handoff detached {@code buf} via
     * {@link #detachBuffer()}.
     */
    void resetPooled(int defaultCapacity) {
        if (buf.length == 0) {
            buf = new byte[defaultCapacity];
        }
        reset();
    }

    /**
     * Swap the backing array for a caller-owned target while keeping retained
     * scratches ({@code charScratch}, {@code numberScratch}) warm; returns the
     * previous backing array for {@link #restoreBuffer(byte[])}.
     */
    byte[] swapBuffer(byte[] target) {
        byte[] prev = this.buf;
        this.buf = target;
        reset();
        return prev;
    }

    /** Restore a previously swapped backing array and clear per-call caches. */
    void restoreBuffer(byte[] prev) {
        this.buf = prev;
        reset();
    }

    /**
     * Detach an oversized backing array handed off zero-copy to a caller,
     * replacing {@code buf} with a zero-length sentinel so this
     * {@code BytOutput} (and its warm {@code charScratch}/{@code numberScratch})
     * stays pooled without allocating an eager replacement buffer.
     */
    void detachBuffer() {
        this.buf = EMPTY_BYTES;
        reset();
    }

    /** Promote the first-seen {@code hotKeys} array on its second sighting. */
    KeyPrefixes promoteHotKeys(String[] keys, int size) {
        KeyPrefixes built = buildKeyPrefixes(keys, size);
        this.hotPrefixes = built;
        KeyPrefixRing ring = this.keyPrefixRing;
        if (ring != null) {
            int n = ring.used;
            String[][] rk = ring.keys;
            for (int i = 0; i < n; i++) {
                if (rk[i] == keys && ring.sizes[i] == size) {
                    ring.prefixes[i] = built;
                    break;
                }
            }
        }
        return built;
    }

    /**
     * Look up or promote pre-formatted byte prefixes for a shared {@code String[] keys}
     * array (issue #327). Called only when the inline {@code hotKeys} fast path misses.
     */
    KeyPrefixes lookupKeyPrefixes(String[] keys, int size) {
        KeyPrefixRing ring = this.keyPrefixRing;
        if (ring == null) {
            ring = new KeyPrefixRing();
            String[] hot = this.hotKeys;
            if (hot != null) {
                ring.keys[0] = hot;
                ring.sizes[0] = hot.length;
                ring.prefixes[0] = this.hotPrefixes;
                ring.keys[1] = keys;
                ring.sizes[1] = size;
                ring.used = 2;
                ring.next = 2;
            } else {
                ring.keys[0] = keys;
                ring.sizes[0] = size;
                ring.used = 1;
                ring.next = 1;
            }
            this.keyPrefixRing = ring;
            return null;
        }
        int n = ring.used;
        String[][] rk = ring.keys;
        for (int i = 0; i < n; i++) {
            if (rk[i] == keys && ring.sizes[i] == size) {
                KeyPrefixes p = ring.prefixes[i];
                if (p == null) {
                    p = buildKeyPrefixes(keys, size);
                    ring.prefixes[i] = p;
                }
                if (keys.length == size) {
                    this.hotKeys = keys;
                    this.hotPrefixes = p;
                }
                return p;
            }
        }
        int slot = ring.next;
        rk[slot] = keys;
        ring.sizes[slot] = size;
        ring.prefixes[slot] = null;
        if (n < KeyPrefixRing.CAP) {
            ring.used = n + 1;
        }
        ring.next = (slot + 1) & (KeyPrefixRing.CAP - 1);
        return null;
    }

    private static KeyPrefixes buildKeyPrefixes(String[] keys, int size) {
        int[] ends = new int[size];
        BytOutput tmp = new BytOutput(Math.max(64, size * 16));
        for (int i = 0; i < size; i++) {
            if (i == 0) {
                tmp.writeByte('{');
                byte[] kb = JqValues.internedJsonKeyBytes(keys[0]);
                if (kb != null) {
                    tmp.writeBytes(kb);
                } else {
                    tmp.writeByte('"');
                    tmp.escapeJsonToBytes(keys[0]);
                    tmp.writeByte('"');
                    tmp.writeByte(':');
                }
            } else {
                byte[] kb = JqValues.internedCommaJsonKeyBytes(keys[i]);
                if (kb != null) {
                    tmp.writeBytes(kb);
                } else {
                    tmp.writeByte(',');
                    tmp.writeByte('"');
                    tmp.escapeJsonToBytes(keys[i]);
                    tmp.writeByte('"');
                    tmp.writeByte(':');
                }
            }
            ends[i] = tmp.pos;
        }
        return new KeyPrefixes(tmp.buf, ends);
    }

    // --- Primitive writes ---

    public void writeByte(int b) {
        ensureCapacity(1);
        buf[pos++] = (byte) b;
    }

    public void writeBytes(byte[] src, int off, int len) {
        ensureCapacity(len);
        System.arraycopy(src, off, buf, pos, len);
        pos += len;
    }

    public void writeBytes(byte[] src) {
        writeBytes(src, 0, src.length);
    }

    // Constant-key writes (issue #312) avoid the dual-loop System.arraycopy
    // shape C2 emits for byte[] sources whose aliasing with buf is unknown.
    // Generated mappings pass packed big-endian int/long constants and call
    // the fixed-width overloads below; unusual key lengths use writeKey(byte[]).

    /** Write a 4-byte constant key prefix from one packed big-endian int. */
    public void writeKey4(int value) {
        ensureCapacity(4);
        INT_BE.set(buf, pos, value);
        pos += 4;
    }

    /**
     * Write a 4..8-byte constant key with two overlapping big-endian int
     * stores (generated mappings use 5..7-byte lengths).
     */
    public void writeKey4(int first, int last, int len) {
        if (len < 4 || len > 8) {
            throw new IllegalArgumentException("Key length must be 4..8: " + len);
        }
        ensureCapacity(len);
        int p = pos;
        INT_BE.set(buf, p, first);
        INT_BE.set(buf, p + len - 4, last);
        pos = p + len;
    }

    /** Write an 8-byte constant key prefix from one packed big-endian long. */
    public void writeKey8(long value) {
        ensureCapacity(8);
        LONG_BE.set(buf, pos, value);
        pos += 8;
    }

    /**
     * Write an 8..16-byte constant key with two overlapping big-endian long
     * stores (generated mappings use 9..16-byte lengths).
     */
    public void writeKey8(long first, long last, int len) {
        if (len < 8 || len > 16) {
            throw new IllegalArgumentException("Key length must be 8..16: " + len);
        }
        ensureCapacity(len);
        int p = pos;
        LONG_BE.set(buf, p, first);
        LONG_BE.set(buf, p + len - 8, last);
        pos = p + len;
    }

    /**
     * Write a precomputed constant JSON key prefix of any length: a quoted
     * name and trailing colon, optionally preceded by <code>{</code> or
     * <code>,</code>. Keys of 4..16 bytes use overlapping native-order
     * {@code int}/{@code long} {@link VarHandle} views; other lengths fall
     * back to an array copy.
     */
    public void writeKey(byte[] key) {
        writeKeySlice(key, 0, key.length);
    }

    /**
     * Copy {@code len} bytes from {@code src[srcOff..)} to {@code dst[dstOff..)},
     * handling all slices up to 16 bytes with loop-free overlapping native-order
     * loads/stores and delegating larger slices to {@code System.arraycopy}.
     */
    private static void copySlice(byte[] src, int srcOff, byte[] dst, int dstOff, int len) {
        if (len <= 16) {
            if (len >= 8) {
                long first = (long) LONG_NATIVE_VIEW.get(src, srcOff);
                long last = (long) LONG_NATIVE_VIEW.get(src, srcOff + len - 8);
                LONG_NATIVE_VIEW.set(dst, dstOff, first);
                LONG_NATIVE_VIEW.set(dst, dstOff + len - 8, last);
            } else if (len >= 4) {
                int first = (int) INT_NATIVE_VIEW.get(src, srcOff);
                int last = (int) INT_NATIVE_VIEW.get(src, srcOff + len - 4);
                INT_NATIVE_VIEW.set(dst, dstOff, first);
                INT_NATIVE_VIEW.set(dst, dstOff + len - 4, last);
            } else if (len >= 2) {
                short first = (short) SHORT_NATIVE.get(src, srcOff);
                byte last = src[srcOff + len - 1];
                SHORT_NATIVE.set(dst, dstOff, first);
                dst[dstOff + len - 1] = last;
            } else if (len == 1) {
                dst[dstOff] = src[srcOff];
            }
        } else {
            System.arraycopy(src, srcOff, dst, dstOff, len);
        }
    }

    /** Write two ASCII bytes (e.g. {@code "{}"} or {@code "[]"}) with a single capacity check. */
    void writeTwoBytes(int a, int b) {
        ensureCapacity(2);
        int p = pos;
        byte[] dst = buf;
        dst[p] = (byte) a;
        dst[p + 1] = (byte) b;
        pos = p + 2;
    }

    /**
     * Write a slice of pre-formatted JSON key bytes, using overlapping native-order
     * {@code short}/{@code int}/{@code long} {@link VarHandle} views for slices up to 16 bytes.
     */
    void writeKeySlice(byte[] src, int off, int len) {
        ensureCapacity(len);
        int p = pos;
        copySlice(src, off, buf, p, len);
        pos = p + len;
    }

    /**
     * Write an already-quoted clean JSON key slice ({@code "key"}) followed by
     * {@code ':'}, optionally preceded by {@code ','}, with a single capacity
     * check and overlapping {@link VarHandle} views for slices up to 16 bytes.
     */
    void writeQuotedKey(byte[] src, int off, int len, boolean comma) {
        ensureCapacity(len + 2);
        int p = pos;
        byte[] dst = buf;
        if (comma) dst[p++] = ',';
        copySlice(src, off, dst, p, len);
        p += len;
        dst[p++] = ':';
        pos = p;
    }

    /**
     * Write raw clean UTF-8 string bytes wrapped in JSON double quotes
     * ({@code "src[off..off+len)"}) with a single capacity check and one
     * {@code buf}/{@code pos} round-trip (issue #336).
     */
    void writeQuotedBytes(byte[] src, int off, int len) {
        ensureCapacity(len + 2);
        int p = pos;
        byte[] dst = buf;
        dst[p++] = '"';
        if (len > 0) {
            System.arraycopy(src, off, dst, p, len);
            p += len;
        }
        dst[p++] = '"';
        pos = p;
    }

    public void writeNull() {
        ensureCapacity(4);
        int p = pos;
        INT_BE.set(buf, p, SwarUtil.NULL_INT);
        pos = p + 4;
    }

    public void writeTrue() {
        ensureCapacity(4);
        int p = pos;
        INT_BE.set(buf, p, SwarUtil.TRUE_INT);
        pos = p + 4;
    }

    public void writeFalse() {
        ensureCapacity(5);
        int p = pos;
        byte[] dst = buf;
        dst[p] = 'f';
        INT_BE.set(dst, p + 1, SwarUtil.ALSE_INT);
        pos = p + 5;
    }

    // --- ASCII string write (field names, number formatting) ---

    public void writeAsciiString(String s) {
        int len = s.length();
        ensureCapacity(len);
        if (len <= SHORT_WRITE_MAX) {
            for (int i = 0; i < len; i++) {
                buf[pos++] = (byte) s.charAt(i);
            }
            return;
        }
        // getChars copy instead of a charAt loop: charAt carries a
        // coder-profile branch that any UTF-16 charAt in the process
        // poisons for every call site (paper "Escaping JSON one lane at
        // a time", profile pollution). Callers pass ASCII-only content.
        char[] scratch = charScratch();
        byte[] dst = buf;
        int p = pos;
        int off = 0;
        while (off < len) {
            int wEnd = Math.min(off + CHAR_SCRATCH_SIZE, len);
            s.getChars(off, wEnd, scratch, 0);
            for (int i = 0; i < wEnd - off; i++) {
                dst[p++] = (byte) scratch[i];
            }
            off = wEnd;
        }
        pos = p;
    }

    /**
     * Write a double in jq's plain notation for common values.
     * Integral values serialize without a decimal point (3.0 becomes "3").
     * Non-finite values (NaN, ±Infinity) render as the JSON literal
     * {@code null}, matching {@link JqNumber} tree serialization.
     */
    public void writeDouble(double d) {
        if (!Double.isFinite(d)) {
            writeNull();
            return;
        }
        if (Double.doubleToRawLongBits(d) == Long.MIN_VALUE) {
            writeAsciiString("-0");
            return;
        }
        long asLong = (long) d;
        if ((double) asLong == d) {
            writeLong(asLong);
        } else if ((d > 1e-3 && d < 1e15) || (d < -1e-3 && d > -1e15)) {
            writeFractionalDouble(d);
        } else {
            writeAsciiString(java.math.BigDecimal.valueOf(d).stripTrailingZeros().toPlainString());
        }
    }

    /**
     * Write a double using Java's standard decimal spelling ({@link Double#toString(double)},
     * preserving {@code .0} on whole numbers for JSON-B parity) without allocating a String.
     * Non-finite values render as {@code null}.
     *
     * @param d the double to write
     */
    public void writeJavaDouble(double d) {
        if (!Double.isFinite(d)) {
            writeNull();
            return;
        }
        writeFractionalDouble(d);
    }

    /**
     * Write a float using JSON-B's decimal spelling ({@link Float#toString(float)} for
     * non-scientific values, matching {@code new BigDecimal(Float.toString(f)).toString()}
     * without allocating on the common path). Non-finite values render as {@code null}.
     *
     * @param f the float to write
     */
    public void writeJavaFloat(float f) {
        if (!Float.isFinite(f)) {
            writeNull();
            return;
        }
        float abs = Math.abs(f);
        if (f == 0f || (abs >= 1e-3f && abs < 1e7f)) {
            StringBuilder number = numberScratch;
            if (number == null) {
                numberScratch = number = new StringBuilder(32);
            }
            number.setLength(0);
            number.append(f);
            int length = number.length();
            ensureCapacity(length);
            byte[] dst = buf;
            int p = pos;
            for (int i = 0; i < length; i++) {
                dst[p++] = (byte) number.charAt(i);
            }
            pos = p;
        } else {
            writeAsciiString(new java.math.BigDecimal(Float.toString(f)).toString());
        }
    }

    /** Retained builder for fractional-double text (lazily created). */
    private StringBuilder numberScratch;

    /**
     * Fractional doubles without a per-value String allocation — the
     * CharOutput lesson: the builder's {@code append(double)} formats
     * digits directly into its internal array (the same DoubleToDecimal
     * run Double.toString uses), and the short charAt copy mirrors
     * {@link #writeAsciiString}'s loop for values under 64 chars.
     */
    private void writeFractionalDouble(double d) {
        StringBuilder number = numberScratch;
        if (number == null) {
            numberScratch = number = new StringBuilder(32);
        }
        number.setLength(0);
        number.append(d);
        int length = number.length();
        ensureCapacity(length);
        byte[] dst = buf;
        int p = pos;
        for (int i = 0; i < length; i++) {
            dst[p++] = (byte) number.charAt(i);
        }
        pos = p;
    }

    // --- Long to ASCII digits ---

    public void writeLong(long v) {
        boolean neg = false;
        if (v <= 0) {
            if (v == 0) {
                writeByte('0');
                return;
            }
            if (v == Long.MIN_VALUE) {
                writeAsciiString("-9223372036854775808");
                return;
            }
            neg = true;
            v = -v;
        }
        int digits = longDigitCount(v);
        int total = neg ? digits + 1 : digits;
        ensureCapacity(total);
        int start = pos;
        int end = start + total;
        pos = end;
        byte[] b = buf;
        Objects.checkFromIndexSize(start, total, b.length);
        if (neg) {
            b[start] = '-';
        }
        // Paired emission, backward: one division by 100 and one 16-bit store per two digits.
        // Long arithmetic throughout — an int cast would overflow past
        // ~2^31, and the pair remainder past ~10^11.
        while (v >= 100) {
            long q = v / 100;
            int r = (int) (v - q * 100);
            end -= 2;
            SHORT_NATIVE.set(b, end, LONG_DIGIT_PAIRS[r]);
            v = q;
        }
        if (v >= 10) {
            end -= 2;
            SHORT_NATIVE.set(b, end, LONG_DIGIT_PAIRS[(int) v]);
        } else {
            b[end - 1] = (byte) ('0' + v);
        }
    }

    /**
     * Digit count for a positive long via binary descent: at most four
     * constant divisions (multiply-shift after JIT), zero for values
     * below 100. Does not modify the argument.
     */
    static int longDigitCount(long v) {
        int digits = 1;
        if (v >= 100_000_000_000_000L) { v /= 100_000_000_000_000L; digits += 14; }
        if (v >= 100_000_000L)         { v /= 100_000_000L;         digits += 8; }
        if (v >= 10_000L)              { v /= 10_000L;              digits += 4; }
        if (v >= 100L)                 { v /= 100L;                 digits += 2; }
        if (v >= 10L)                  {                             digits += 1; }
        return digits;
    }

    // --- UTF-8 encoding ---

    /**
     * Encode a Java String as UTF-8 bytes (raw, no JSON escaping).
     * Used for number formatting and other non-string contexts.
     * Copies through the bounded scratch via {@code getChars} like the
     * escape path (issue #162 experiment): same pollution immunity,
     * same window discipline for surrogate pairs.
     */
    public void writeUTF8(String s) {
        int len = s.length();
        ensureCapacity(len * 3); // worst case UTF-8
        char[] scratch = charScratch();
        int off = 0;
        while (off < len) {
            int wEnd = Math.min(off + CHAR_SCRATCH_SIZE, len);
            if (wEnd < len && Character.isHighSurrogate(s.charAt(wEnd - 1))) {
                wEnd--; // never split a surrogate pair across windows
            }
            s.getChars(off, wEnd, scratch, 0);
            // Hand-inlined segment encode with locals (issue #162): the
            // shared helper must stay callable from the escape path, but
            // inlining it here regressed mixed strings while forbidding
            // the inline won everywhere. Local buffer/position copies;
            // buf already sized above and scratch never aliases it.
            byte[] dst = buf;
            int p = pos;
            for (int i = 0; i < wEnd - off; i++) {
                char c = scratch[i];
                if (c < 0x80) {
                    dst[p++] = (byte) c;
                } else if (c < 0x800) {
                    dst[p++] = (byte) (0xC0 | (c >> 6));
                    dst[p++] = (byte) (0x80 | (c & 0x3F));
                } else if (Character.isHighSurrogate(c) && i + 1 < wEnd - off
                        && Character.isLowSurrogate(scratch[i + 1])) {
                    char low = scratch[++i];
                    int cp = Character.toCodePoint(c, low);
                    dst[p++] = (byte) (0xF0 | (cp >> 18));
                    dst[p++] = (byte) (0x80 | ((cp >> 12) & 0x3F));
                    dst[p++] = (byte) (0x80 | ((cp >> 6) & 0x3F));
                    dst[p++] = (byte) (0x80 | (cp & 0x3F));
                } else if (Character.isSurrogate(c)) {
                    // Unpaired surrogate: Java's UTF-8 encoder replaces it with '?'.
                    dst[p++] = '?';
                } else {
                    dst[p++] = (byte) (0xE0 | (c >> 12));
                    dst[p++] = (byte) (0x80 | ((c >> 6) & 0x3F));
                    dst[p++] = (byte) (0x80 | (c & 0x3F));
                }
            }
            pos = p;
            off = wEnd;
        }
    }

    /**
     * Write a JSON-escaped string value as UTF-8 bytes (with surrounding quotes).
     * Handles escaping of control characters, backslash, and double quote.
     *
     * <p>Fuses the quote reservation and clean-ASCII scan directly here instead
     * of delegating to {@link #escapeJsonToBytes(String)} for two reasons:
     * (1) computes {@code s.length()} and reserves {@code len * 3 + 14} once
     * (and reads {@code buf}/{@code pos} only after {@code getChars} so nothing
     * stays live across the intrinsic), and (2) keeps this method above C2's
     * {@code FreqInlineSize} (325 B) so generated {@code *_JqMapping.appendJsonBytes}
     * methods do not inline one full escape loop per String field, which caused
     * register spilling and prevented hoisting {@code CLEAN_ASCII_ID} and vector
     * constants out of the scan loop (issue #219, #224, #225).</p>
     */
    @SuppressWarnings("deprecation")
    public void writeJsonString(String s) {
        final int len = s.length();
        ensureCapacity(len * 3 + 14); // worst clean-path reservation + 2 quotes
        if (len <= CHAR_SCRATCH_SIZE) {
            char[] scratch = charScratch();
            s.getChars(0, len, scratch, 0);
            byte[] dst = buf; // read after getChars so dst & p stay in GPRs
            int p = pos;
            dst[p++] = '"';
            int i = 0;
            if (len < ESCAPE_CHAR_MIN_LEN) {
                // Below 16 chars, fuse the clean-ASCII store into the scan loop
                // instead of calling String.getBytes (which invokes an
                // arraycopy stub on JDK < 27 Zen 4, JDK-8376794).
                i = writeShortAscii(scratch, len, dst, p);
                p += i;
            } else {
                if (ESCAPE_KERNEL_PRESENT) {
                    long res = escapeCharsVector(scratch, len, dst, p);
                    if (res >= 0L) {
                        i = (int) res;
                        p += i;
                        if (i == len) {
                            dst[p++] = '"';
                            pos = p;
                            return;
                        }
                    } else {
                        finishVectorEscapedQuoted(scratch, len, p, res);
                        return;
                    }
                }
                // [start, i) is all < 0x80, so getBytes' low-byte copy is exact.
                // Call String.getBytes directly (no wrapper) so C2 sees this
                // method's own Tier-3 MDO count when deciding to inline it.
                final int start = i;
                i = scanCleanAscii(scratch, start, len);
                if (i > start) {
                    s.getBytes(start, i, dst, p);
                    p += i - start;
                }
            }
            if (i == len) {
                dst[p++] = '"';
                pos = p;
                return;
            }
            pos = p;
            if (escapeWindow(scratch, i, len)) {
                writeByte('"');
            } else {
                buf[pos++] = '"';
            }
            return;
        }
        buf[pos++] = '"';
        char[] scratch = charScratch();
        boolean escaped = false;
        int off = 0;
        while (off < len) {
            int wEnd = Math.min(off + CHAR_SCRATCH_SIZE, len);
            if (wEnd < len && Character.isHighSurrogate(s.charAt(wEnd - 1))) {
                wEnd--; // never split a surrogate pair across windows
            }
            int wLen = wEnd - off;
            s.getChars(off, wEnd, scratch, 0);
            int i = 0;
            if (ESCAPE_KERNEL_PRESENT && wLen >= ESCAPE_CHAR_MIN_LEN) {
                ensureCapacity(wLen + 12);
                long res = escapeCharsVector(scratch, wLen, buf, pos);
                if (res >= 0L) {
                    i = (int) res;
                    pos += i;
                } else {
                    i = (int) ((res >>> 31) & 0x7FFF_FFFFL);
                    pos += (int) (res & 0x7FFF_FFFFL);
                    escaped |= (res & (1L << 62)) != 0L;
                }
            }
            if (i < wLen) {
                if (!ESCAPE_KERNEL_PRESENT || !ESCAPE_KERNEL.isEnabled()) {
                    int clean = scanCleanAscii(scratch, 0, wLen);
                    if (clean > 0) {
                        ensureCapacity(clean);
                        s.getBytes(off, off + clean, buf, pos);
                        pos += clean;
                    }
                    if (clean < wLen) {
                        escaped |= escapeWindow(scratch, clean, wLen);
                    }
                } else {
                    escaped |= escapeWindow(scratch, i, wLen);
                }
            }
            off = wEnd;
        }
        if (escaped) {
            writeByte('"');
        } else {
            buf[pos++] = '"';
        }
    }

    /**
     * JSON-escape a string and write as UTF-8 bytes (without quotes).
     * Copies the string through a bounded scratch buffer with
     * {@code getChars} (an intrinsic, no per-call-site coder profile) and
     * runs the segment scan/encode over the array (issue #157 experiment).
     * Unpaired surrogates encode as {@code '?'} (matching Java's UTF-8
     * encoder and {@link #writeUTF8}), matching valid-pair and
     * window-boundary behavior.
     *
     * @return true when any escape sequence was emitted (lets callers fuse
     *         the cleanliness memo into the escape run instead of
     *         pre-scanning with a pollution-exposed charAt loop)
     */
    @SuppressWarnings("deprecation")
    public boolean escapeJsonToBytes(String s) {
        final int len = s.length();
        ensureCapacity(len * 3 + 12); // worst case: all escaped + UTF-8 expansion
        boolean escaped = false;
        if (len <= CHAR_SCRATCH_SIZE) {
            char[] scratch = charScratch();
            s.getChars(0, len, scratch, 0);
            byte[] dst = buf; // capture after ensureCapacity, which may replace it
            int p = pos;
            int i = 0;
            if (len < ESCAPE_CHAR_MIN_LEN) {
                // Below 16 chars, fuse the clean-ASCII store into the scan loop
                // instead of calling String.getBytes (which invokes an
                // arraycopy stub on JDK < 27 Zen 4, JDK-8376794).
                i = writeShortAscii(scratch, len, dst, p);
                p += i;
            } else {
                if (ESCAPE_KERNEL_PRESENT) {
                    long res = escapeCharsVector(scratch, len, dst, p);
                    if (res >= 0L) {
                        i = (int) res;
                        p += i;
                        if (i == len) {
                            pos = p;
                            return false;
                        }
                    } else {
                        return finishVectorEscapedBody(scratch, len, p, res);
                    }
                }
                // [start, i) is all < 0x80, so getBytes' low-byte copy is exact.
                final int start = i;
                i = scanCleanAscii(scratch, start, len);
                if (i > start) {
                    s.getBytes(start, i, dst, p);
                    p += i - start;
                }
            }
            pos = p;
            if (i == len) {
                return false;
            }
            return escapeWindow(scratch, i, len);
        }
        char[] scratch = charScratch();
        int off = 0;
        while (off < len) {
            int wEnd = Math.min(off + CHAR_SCRATCH_SIZE, len);
            if (wEnd < len && Character.isHighSurrogate(s.charAt(wEnd - 1))) {
                wEnd--; // never split a surrogate pair across windows
            }
            int wLen = wEnd - off;
            s.getChars(off, wEnd, scratch, 0);
            int i = 0;
            if (ESCAPE_KERNEL_PRESENT && wLen >= ESCAPE_CHAR_MIN_LEN) {
                ensureCapacity(wLen + 12);
                long res = escapeCharsVector(scratch, wLen, buf, pos);
                if (res >= 0L) {
                    i = (int) res;
                    pos += i;
                } else {
                    i = (int) ((res >>> 31) & 0x7FFF_FFFFL);
                    pos += (int) (res & 0x7FFF_FFFFL);
                    escaped |= (res & (1L << 62)) != 0L;
                }
            }
            if (i < wLen) {
                if (!ESCAPE_KERNEL_PRESENT || !ESCAPE_KERNEL.isEnabled()) {
                    int clean = scanCleanAscii(scratch, 0, wLen);
                    if (clean > 0) {
                        ensureCapacity(clean);
                        s.getBytes(off, off + clean, buf, pos);
                        pos += clean;
                    }
                    if (clean < wLen) {
                        escaped |= escapeWindow(scratch, clean, wLen);
                    }
                } else {
                    escaped |= escapeWindow(scratch, i, wLen);
                }
            }
            off = wEnd;
        }
        return escaped;
    }

    /**
     * Optional vector escape-copy kernel (jjq-vector), discovered once.
     * Null when the module is absent — the fused scalar loop below then
     * runs unchanged, keeping jjq-core dependency-free.
     */
    private static final JsonEscapeCopyKernel ESCAPE_KERNEL = loadEscapeKernel();

    /**
     * Compile-time constant when no implementation is present: C2 folds
     * the whole dispatch block away, so the module-absent path compiles
     * exactly like the pre-SPI code (a never-taken branch would still
     * perturb the compilation of short-string-heavy workloads).
     */
    private static final boolean ESCAPE_KERNEL_PRESENT = ESCAPE_KERNEL != null;

    private static JsonEscapeCopyKernel loadEscapeKernel() {
        try {
            var it = java.util.ServiceLoader.load(JsonEscapeCopyKernel.class).iterator();
            return it.hasNext() ? it.next() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Shortest value routed to the zero-allocation char-scratch vector
     * scanner ({@link JsonEscapeCopyKernel#escapeChars}): kicks in at
     * 16 chars (one 256-bit ShortVector) and serves all lengths including
     * multi-window strings without heap allocation.
     */
    private static final int ESCAPE_CHAR_MIN_LEN = 16;

    /**
     * 512-byte identity table for the clean-ASCII scan (#225): entry {@code i}
     * holds {@code (char) i} for clean printable ASCII and {@code (char) (i ^ 1)}
     * otherwise. Indexing with {@code c & 0xFF} eliminates the array bounds
     * check, and comparing against the full {@code char c} rejects every
     * {@code c >= 0x100} in the same compare.
     */
    private static final char[] CLEAN_ASCII_ID = new char[256];
    static {
        for (int c = 0; c < 256; c++) {
            boolean clean = c >= 0x20 && c < 0x80 && c != '"' && c != '\\';
            CLEAN_ASCII_ID[c] = (char) (clean ? c : c ^ 1);
        }
    }

    /**
     * Scan clean printable ASCII chars starting at {@code i}. Short and medium
     * strings use the tiny table loop; strings at least {@link #CLEAN_SWAR_MIN}
     * chars long first take the 4-chars-per-long SWAR scan, then finish any
     * tail (or locate the first bad char of the failing 4-char word) with the
     * table loop.
     */
    private int scanCleanAscii(char[] scratch, int i, int len) {
        if (len - i >= CLEAN_SWAR_MIN) {
            i = scanCleanAsciiSwar(i, len, charSegment);
        }
        return scanCleanAsciiTable(scratch, i, len);
    }

    /**
     * Tiny table scan kept below C2's MaxInlineSize so the short-string and
     * tail paths do not add loop bytecode to {@link #writeJsonString}.
     */
    private static int scanCleanAsciiTable(char[] scratch, int i, int len) {
        for (; i < len; i++) {
            char c = scratch[i];
            if (CLEAN_ASCII_ID[c & 0xFF] != c) {
                break;
            }
        }
        return i;
    }

    /**
     * 64-bit SWAR clean-ASCII scan over 4 UTF-16 chars per iteration. Stops at
     * the start of the first 4-char word containing a non-clean char; the
     * caller's table loop finds the exact first bad char.
     */
    private static int scanCleanAsciiSwar(int i, int len, MemorySegment segment) {
        int limit = len - 4;
        while (i <= limit) {
            long w = segment.get(LONG_NATIVE, (long) i << 1);
            long bad = w
                    | ((w ^ CLEAN_QUOTE_XOR) - CLEAN_QUOTE_SUB)
                    | ((w ^ CLEAN_BACKSLASH_XOR) - CLEAN_BACKSLASH_SUB);
            if ((bad & CLEAN_HIGH_BITS) != 0L) {
                break;
            }
            i += 4;
        }
        return i;
    }

    /**
     * Fused scan-and-store for short (&lt; 16 char) ASCII strings. Kept small
     * (&le; MaxInlineSize) so C2 inlines it into {@link #writeJsonString}
     * without adding fast-path backedges that trigger premature Tier-4 promotion.
     */
    private static int writeShortAscii(char[] scratch, int len, byte[] dst, int dstOff) {
        int i = 0;
        for (; i < len; i++) {
            char c = scratch[i];
            if (CLEAN_ASCII_ID[c & 0xFF] != c) {
                break;
            }
            dst[dstOff + i] = (byte) c;
        }
        return i;
    }

    /** Out-of-line wrapper keeping writeJsonString / escapeJsonToBytes bytecode clean. */
    private static long escapeCharsVector(char[] scratch, int len, byte[] dst, int dstOff) {
        JsonEscapeCopyKernel kernel = ESCAPE_KERNEL;
        if (!kernel.isEnabled()) {
            return 0L;
        }
        return kernel.escapeChars(scratch, 0, len, dst, dstOff);
    }

    /** Cold completion for negative (escaped / non-ASCII) results from {@link #escapeCharsVector}. */
    private void finishVectorEscapedQuoted(char[] scratch, int len, int p, long res) {
        int i = (int) ((res >>> 31) & 0x7FFF_FFFFL);
        pos = p + (int) (res & 0x7FFF_FFFFL);
        boolean vecEscaped = (res & (1L << 62)) != 0L;
        if (i < len) {
            vecEscaped |= escapeWindow(scratch, i, len);
        }
        if (vecEscaped) {
            writeByte('"'); // control escapes expand up to 6x and may fill buf
        } else {
            buf[pos++] = '"';
        }
    }

    /** Cold completion for negative (escaped / non-ASCII) results from {@link #escapeCharsVector}. */
    private boolean finishVectorEscapedBody(char[] scratch, int len, int p, long res) {
        int i = (int) ((res >>> 31) & 0x7FFF_FFFFL);
        pos = p + (int) (res & 0x7FFF_FFFFL);
        boolean vecEscaped = (res & (1L << 62)) != 0L;
        if (i < len) {
            vecEscaped |= escapeWindow(scratch, i, len);
        }
        return vecEscaped;
    }

    /** Lazily-created bounded scratch (retained with the buffer). */
    private char[] charScratch() {
        char[] c = charScratch;
        if (c == null) {
            charScratch = c = new char[CHAR_SCRATCH_SIZE];
            charSegment = MemorySegment.ofArray(c);
        }
        return c;
    }

    /**
     * Segment-based escape scan over a scratch window: scans for the next
     * escape character without writing, then bulk-flushes the clean segment.
     * Called with a nonzero start after the fused clean-ASCII prefix in
     * {@link #escapeJsonToBytes} breaks at the first character needing
     * this path, and with zero for every window of a long string.
     *
     * @return true when any escape sequence was emitted in this window
     */
    private boolean escapeWindow(char[] a, int start, int end) {
        int segStart = start;
        boolean escaped = false;

        for (int i = start; i < end; i++) {
            char c = a[i];
            if (c >= 0x20 && c != '"' && c != '\\') continue; // scan — no writes

            escaped = true;
            // Found escape character — flush clean segment before it
            if (i > segStart) {
                writeSegmentChars(a, segStart, i);
            }
            // Emit escape sequence
            ensureCapacity(6);
            switch (c) {
                case '"'  -> { buf[pos++] = '\\'; buf[pos++] = '"'; }
                case '\\' -> { buf[pos++] = '\\'; buf[pos++] = '\\'; }
                case '\b' -> { buf[pos++] = '\\'; buf[pos++] = 'b'; }
                case '\f' -> { buf[pos++] = '\\'; buf[pos++] = 'f'; }
                case '\n' -> { buf[pos++] = '\\'; buf[pos++] = 'n'; }
                case '\r' -> { buf[pos++] = '\\'; buf[pos++] = 'r'; }
                case '\t' -> { buf[pos++] = '\\'; buf[pos++] = 't'; }
                default -> {
                    // Control character: \\u00XX
                    buf[pos++] = '\\';
                    buf[pos++] = 'u';
                    buf[pos++] = '0';
                    buf[pos++] = '0';
                    buf[pos++] = (byte) Character.forDigit((c >> 4) & 0xF, 16);
                    buf[pos++] = (byte) Character.forDigit(c & 0xF, 16);
                }
            }
            segStart = i + 1;
        }
        // Flush remaining clean segment
        if (segStart < end) {
            writeSegmentChars(a, segStart, end);
        }
        return escaped;
    }

    /**
     * Bulk-write a clean scratch segment (no escape characters) as UTF-8.
     * Most JSON string values are ASCII, so the inner loop is a simple byte cast.
     */
    private void writeSegmentChars(char[] a, int start, int end) {
        int segLen = end - start;
        ensureCapacity(segLen * 3); // worst case UTF-8
        // Local buffer/position copies: every buf[pos++] is two field
        // accesses in bytecode, and this loop is almost all stores.
        // Capture buf after ensureCapacity, which may replace the array.
        byte[] dst = buf;
        int p = pos;
        for (int i = start; i < end; i++) {
            char c = a[i];
            if (c < 0x80) {
                dst[p++] = (byte) c;
            } else if (c < 0x800) {
                dst[p++] = (byte) (0xC0 | (c >> 6));
                dst[p++] = (byte) (0x80 | (c & 0x3F));
            } else if (Character.isHighSurrogate(c) && i + 1 < end
                    && Character.isLowSurrogate(a[i + 1])) {
                char low = a[++i];
                int cp = Character.toCodePoint(c, low);
                dst[p++] = (byte) (0xF0 | (cp >> 18));
                dst[p++] = (byte) (0x80 | ((cp >> 12) & 0x3F));
                dst[p++] = (byte) (0x80 | ((cp >> 6) & 0x3F));
                dst[p++] = (byte) (0x80 | (cp & 0x3F));
            } else if (Character.isSurrogate(c)) {
                // Unpaired surrogate: Java's UTF-8 encoder writes '?'.
                dst[p++] = '?';
            } else {
                dst[p++] = (byte) (0xE0 | (c >> 12));
                dst[p++] = (byte) (0x80 | ((c >> 6) & 0x3F));
                dst[p++] = (byte) (0x80 | (c & 0x3F));
            }
        }
        pos = p;
    }

    /** Number of bytes currently written to this buffer. */
    public int size() {
        return overflowHeadLen + pos;
    }

    /**
     * Live backing array; valid in {@code [0, size())} only until the next
     * write, {@link #reset()}, or buffer release. Intended for zero-copy
     * transport adapters that copy synchronously into a direct buffer.
     */
    public byte[] rawBytes() {
        if (overflowHead != null) {
            byte[] merged = toByteArray();
            buf = merged;
            pos = merged.length;
            overflowHead = null;
            overflowHeadLen = 0;
        }
        return buf;
    }

    public byte[] toByteArray() {
        if (overflowHead != null) {
            // Arrays.copyOf lets C2 elide zero-initialization of the primary prefix;
            // the subsequent arraycopy overwrites [overflowHeadLen, total).
            byte[] result = Arrays.copyOf(overflowHead, overflowHeadLen + pos);
            System.arraycopy(buf, 0, result, overflowHeadLen, pos);
            return result;
        }
        return (parkOnFirstGrow && pos == buf.length) ? buf : Arrays.copyOf(buf, pos);
    }

    /** Ensure room for at least {@code needed} additional bytes at the current position. */
    private void ensureCapacity(int needed) {
        if (pos + needed > buf.length) {
            grow(needed);
        }
    }

    /**
     * Reserve capacity for a fresh serialization on a just-reset buffer
     * ({@code pos == 0}, issue #272): when the backing array is too small,
     * replace it with an exact-size allocation. Unlike {@link #grow(int)},
     * this never doubles past a pool retention cap and copies no dead
     * bytes — the old contents are stale after {@link #reset()}.
     */
    void reserveReset(int capacity) {
        if (buf.length < capacity) {
            buf = new byte[capacity];
        }
    }

    /**
     * True when this buffer may re-enter {@link JqValues}' pool: exact-size
     * buffers (whose {@link #grow} parks the primary array and swaps in a
     * small spill buffer) and any buffer holding a parked overflow head
     * must be discarded, never retained — a parked buffer passes a plain
     * length check on its spill buffer while holding the multi-MB primary
     * array, and its park-on-grow behavior would silently truncate the
     * direct {@code buf}/{@code pos} release paths.
     */
    boolean poolCompatible() {
        return !parkOnFirstGrow && overflowHead == null;
    }

    /** True when a {@link #grow} parked the primary array and the tail lives in the spill buffer. */
    boolean isParked() {
        return overflowHead != null;
    }

    /**
     * Drain parked contents to the stream head-first without merging:
     * {@code overflowHead[0, overflowHeadLen)} then {@code buf[0, pos)}.
     */
    void writeParkedTo(java.io.OutputStream os) throws java.io.IOException {
        os.write(overflowHead, 0, overflowHeadLen);
        os.write(buf, 0, pos);
    }

    /** Out-of-line cold path so ensureCapacity stays under C2's MaxInlineSize (35 bytes). */
    void grow(int needed) {
        if (parkOnFirstGrow && overflowHead == null && pos > 0) {
            // Park the filled primary buffer without copying it into a 2x array;
            // spill the tail into a small secondary buffer and assemble once in toByteArray().
            overflowHead = buf;
            overflowHeadLen = pos;
            int minTail = needed < Integer.MAX_VALUE - 16 ? needed + 16 : needed;
            int slack = Math.max(256, buf.length >>> 8);
            buf = new byte[Math.max(minTail, slack)];
            pos = 0;
            return;
        }
        buf = Arrays.copyOf(buf, Math.max(buf.length * 2, pos + needed));
    }
}
